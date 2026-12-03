package com.servermonitor.discord;

import com.servermonitor.config.ConfigManager;
import com.servermonitor.config.MonitorConfig;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Discord webhook transport. Webhook URLs are treated as secrets and are never
 * logged. Rate limits are respected per route, and transient failures are
 * retried with exponential backoff.
 */
public final class DiscordWebhook {
    private static final String USER_AGENT = "ServerMonitor/1.0 (Paper)";

    private final ConfigManager configManager;
    private final Logger logger;
    private final HttpClient client;
    private final java.util.concurrent.ExecutorService httpExecutor;
    // Discord rate limits apply to a webhook URL, not to the logical route.
    // Several routes may deliberately fall back to the primary URL, so both
    // serialization and pacing must be keyed by the resolved URL. The URL is
    // never logged or included in an outcome message.
    private final Map<String, Long> nextSendNanos = new ConcurrentHashMap<>();
    private final Map<String, Object> targetLocks = new ConcurrentHashMap<>();

    public DiscordWebhook(ConfigManager configManager, Logger logger) {
        this.configManager = configManager;
        this.logger = logger;
        MonitorConfig.Discord discord = configManager.config().discord();
        this.httpExecutor = java.util.concurrent.Executors.newFixedThreadPool(
                Math.max(1, configManager.config().performance().httpThreads()),
                runnable -> {
                    Thread thread = new Thread(runnable, "ServerMonitor-HTTP");
                    thread.setDaemon(true);
                    return thread;
                });
        this.client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(discord.connectTimeoutSeconds()))
                .followRedirects(HttpClient.Redirect.NEVER)
                .executor(httpExecutor)
                .build();
    }

    public SendOutcome send(NotificationRoute route, String payload) {
        if (!configManager.config().discord().enabled()) {
            return new SendOutcome(false, 0, false, 0, "Discord is disabled");
        }
        String url = configManager.urlFor(route);
        if (url == null) {
            return new SendOutcome(false, 0, false, 0, "No webhook configured for " + route.key());
        }
        Object lock = targetLocks.computeIfAbsent(url, ignored -> new Object());
        synchronized (lock) {
            return sendUnlocked(route, url, payload);
        }
    }

    private SendOutcome sendUnlocked(NotificationRoute route, String url, String payload) {
        MonitorConfig.Discord discord = configManager.config().discord();
        int maxAttempts = Math.max(1, discord.maxRetries() + 1);
        long minInterval = Math.max(0L, discord.minSendIntervalMs());
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            if (!awaitRateLimit(url, minInterval)) {
                return new SendOutcome(false, 0, true, attempt, "interrupted");
            }
            try {
                HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(discord.requestTimeoutSeconds()))
                        .header("Content-Type", "application/json; charset=utf-8")
                        .header("User-Agent", USER_AGENT)
                        .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                        .build();
                java.util.concurrent.CompletableFuture<HttpResponse<InputStream>> pending =
                        client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream());
                HttpResponse<InputStream> response;
                try {
                    response = pending.get(discord.requestTimeoutSeconds() + 2L, TimeUnit.SECONDS);
                } catch (TimeoutException e) {
                    pending.cancel(true);
                    throw e;
                } catch (InterruptedException e) {
                    pending.cancel(true);
                    throw e;
                }
                int status = response.statusCode();
                if (status >= 200 && status < 300) {
                    closeQuietly(response.body());
                    noteRateHeaders(url, response);
                    return new SendOutcome(true, status, false, attempt, "delivered");
                }
                // Never read a response body from a remote endpoint. A broken
                // or hostile endpoint could stall the dispatcher or return an
                // unbounded body. Discord sends the relevant retry hint in
                // headers, so the stream can be closed immediately.
                closeQuietly(response.body());
                String responseBody = "";
                if (status == 429) {
                    long retryAfterMs = retryAfterMillis(response, responseBody);
                    long retryAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(retryAfterMs);
                    nextSendNanos.merge(url, retryAt, (left, right) -> Math.max(left, right));
                    logger.warning("Discord rate limit on route '" + route.key() + "'; waiting "
                            + retryAfterMs + " ms before retrying.");
                    if (attempt == maxAttempts) {
                        return new SendOutcome(false, status, true, attempt, "rate limited");
                    }
                    if (!sleep(retryAfterMs)) {
                        return new SendOutcome(false, status, true, attempt, "interrupted");
                    }
                    continue;
                }
                noteRateHeaders(url, response);
                if (status >= 500 || status == 408 || status == 425) {
                    if (attempt == maxAttempts) {
                        return new SendOutcome(false, status, true, attempt, "Discord server error");
                    }
                    long delay = backoff(discord.retryBaseDelayMs(), attempt);
                    logger.warning("Discord HTTP " + status + " on route '" + route.key()
                            + "'; retrying in " + delay + " ms.");
                    if (!sleep(delay)) {
                        return new SendOutcome(false, status, true, attempt, "interrupted");
                    }
                    continue;
                }
                // 400/401/403/404 etc. are permanent configuration or payload
                // problems. Do not retry or reveal the webhook URL.
                // Discord error bodies are not logged: a misconfigured or
                // malicious endpoint could echo the webhook URL back.
                logger.warning("Discord rejected payload on route '" + route.key()
                        + "' with HTTP " + status + ".");
                return new SendOutcome(false, status, false, attempt, "Discord rejected payload");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return new SendOutcome(false, 0, true, attempt, "interrupted");
            } catch (TimeoutException | ExecutionException e) {
                if (attempt == maxAttempts) {
                    return new SendOutcome(false, 0, true, attempt, "request failed");
                }
                long delay = backoff(discord.retryBaseDelayMs(), attempt);
                logger.log(Level.FINE, "Discord request failed on route '" + route.key()
                        + "' (" + e.getClass().getSimpleName() + "); retrying in " + delay + " ms.");
                if (!sleep(delay)) {
                    return new SendOutcome(false, 0, true, attempt, "interrupted");
                }
            } catch (RuntimeException e) {
                // Invalid URL or TLS configuration. Never include the URL or its
                // embedded secret in logs; the exception type is sufficient.
                logger.warning("Discord request could not be created for route '" + route.key()
                        + "' (" + e.getClass().getSimpleName() + ").");
                return new SendOutcome(false, 0, false, attempt, "invalid webhook configuration");
            }
        }
        return new SendOutcome(false, 0, true, maxAttempts, "retry budget exhausted");
    }

    private boolean awaitRateLimit(String target, long minInterval) {
        long now = System.nanoTime();
        long next = nextSendNanos.getOrDefault(target, 0L);
        long waitNanos = Math.max(0L, next - now);
        long startNanos = now + waitNanos;
        // Reserve the next slot before sleeping. Reserving from the actual send
        // slot, not from the pre-sleep timestamp, keeps the configured spacing
        // between consecutive requests instead of allowing a burst after the
        // first wait.
        long intervalNanos = TimeUnit.MILLISECONDS.toNanos(Math.max(0L, minInterval));
        nextSendNanos.put(target, startNanos + intervalNanos);
        if (waitNanos > 0L) {
            return sleep(TimeUnit.NANOSECONDS.toMillis(waitNanos));
        }
        return !Thread.currentThread().isInterrupted();
    }

    private void noteRateHeaders(String target, HttpResponse<?> response) {
        try {
            String remaining = response.headers().firstValue("X-RateLimit-Remaining").orElse("");
            String resetAfter = response.headers().firstValue("X-RateLimit-Reset-After").orElse("");
            if ("0".equals(remaining) && !resetAfter.isBlank()) {
                double seconds = Double.parseDouble(resetAfter);
                if (seconds > 0) {
                    long delayMs = capRetryAfter((long) Math.ceil(seconds * 1000.0));
                    long resetAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(delayMs);
                    nextSendNanos.merge(target, resetAt, (left, right) -> Math.max(left, right));
                }
            }
        } catch (RuntimeException ignored) {
            // Headers are advisory.
        }
    }

    private long retryAfterMillis(HttpResponse<?> response, String body) {
        String header = response.headers().firstValue("Retry-After").orElse("");
        if (!header.isBlank()) {
            try {
                return capRetryAfter((long) (Double.parseDouble(header) * 1000.0));
            } catch (NumberFormatException ignored) {
            }
        }
        if (body != null && !body.isBlank()) {
            try {
                com.google.gson.JsonObject json = com.google.gson.JsonParser.parseString(body).getAsJsonObject();
                if (json.has("retry_after")) {
                    return capRetryAfter((long) (json.get("retry_after").getAsDouble() * 1000.0));
                }
            } catch (RuntimeException ignored) {
            }
        }
        return 1500L;
    }

    private static void closeQuietly(InputStream body) {
        if (body != null) {
            try {
                body.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static long capRetryAfter(long millis) {
        // A misconfigured or hostile endpoint must not be able to stall a
        // dispatcher thread for an arbitrary amount of time.
        return Math.max(100L, Math.min(300_000L, millis));
    }

    private static long backoff(long baseMs, int attempt) {
        long multiplier = 1L << Math.min(6, Math.max(0, attempt - 1));
        long delay = Math.multiplyExact(Math.max(100L, baseMs), multiplier);
        long jitter = ThreadLocalRandom.current().nextLong(Math.max(1L, delay / 4));
        return Math.min(60_000L, delay + jitter);
    }

    private static boolean sleep(long millis) {
        if (millis <= 0L) {
            return !Thread.currentThread().isInterrupted();
        }
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    public void close() {
        httpExecutor.shutdownNow();
    }

    public record SendOutcome(boolean success, int statusCode, boolean retryable, int attempts, String message) {
    }
}
