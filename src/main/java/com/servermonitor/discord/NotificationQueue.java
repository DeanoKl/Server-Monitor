package com.servermonitor.discord;

import com.servermonitor.config.ConfigManager;
import com.servermonitor.config.MonitorConfig;
import com.servermonitor.security.Severity;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Bounded, asynchronous notification pipeline:
 * <ul>
 *   <li>critical/high events are dispatched immediately,</li>
 *   <li>normal filesystem events are batched after the configured window,</li>
 *   <li>large bursts collapse into a summary to avoid Discord flooding,</li>
 *   <li>failed retryable payloads are spooled to disk for later replay.</li>
 * </ul>
 * Normal and critical events use separate single-threaded dispatch lanes; the
 * HTTP client itself uses the configured number of network threads.
 */
public final class NotificationQueue {
    private final ConfigManager configManager;
    private final DiscordWebhook webhook;
    private final EmbedBuilder embedBuilder;
    private final SpoolStore spoolStore;
    private final Logger logger;

    private final Object lock = new Object();
    private final ArrayDeque<WebhookEvent> normal = new ArrayDeque<>();
    private final ArrayDeque<WebhookEvent> critical = new ArrayDeque<>();
    private final Map<String, Long> recentDedupe = new HashMap<>();

    private final ScheduledExecutorService scheduler;
    private final ExecutorService dispatcher;
    private final ExecutorService criticalDispatcher;
    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicBoolean stopping = new AtomicBoolean();
    private final AtomicBoolean criticalScheduled = new AtomicBoolean();
    private final AtomicBoolean normalScheduled = new AtomicBoolean();
    private final AtomicBoolean replayScheduled = new AtomicBoolean();

    private final AtomicLong sentEvents = new AtomicLong();
    private final AtomicLong failedEvents = new AtomicLong();
    private final AtomicLong spooledEvents = new AtomicLong();
    private final AtomicLong replayedPayloads = new AtomicLong();
    private final AtomicLong droppedEvents = new AtomicLong();
    private final AtomicLong summarizedBursts = new AtomicLong();
    private final AtomicLong skippedEvents = new AtomicLong();
    private final AtomicLong lastQueueWarningNanos = new AtomicLong();
    private volatile String lastResult = "not started";
    private volatile long startedAtMillis = 0L;

    public NotificationQueue(ConfigManager configManager, DiscordWebhook webhook,
                            EmbedBuilder embedBuilder, SpoolStore spoolStore, Logger logger) {
        this.configManager = configManager;
        this.webhook = webhook;
        this.embedBuilder = embedBuilder;
        this.spoolStore = spoolStore;
        this.logger = logger;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "ServerMonitor-NotifyScheduler");
            thread.setDaemon(true);
            return thread;
        });
        this.dispatcher = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "ServerMonitor-Discord");
            thread.setDaemon(true);
            return thread;
        });
        this.criticalDispatcher = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "ServerMonitor-DiscordCritical");
            thread.setDaemon(true);
            return thread;
        });
    }

    public void refreshSettings() {
        spoolStore.setMaxFiles(configManager.config().discord().maxSpoolFiles());
    }

    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        startedAtMillis = System.currentTimeMillis();
        scheduleReplay();
        logger.info("Discord notification pipeline started.");
    }

    public boolean enqueue(WebhookEvent event) {
        if (!running.get() || stopping.get()) {
            skippedEvents.incrementAndGet();
            return false;
        }
        MonitorConfig config = configManager.config();
        if (!config.discord().enabled() || configManager.urlFor(event.route()) == null) {
            skippedEvents.incrementAndGet();
            lastResult = "skipped (Discord disabled or no webhook configured)";
            return false;
        }
        boolean isCritical = event.critical() || event.severity().atLeast(Severity.HIGH);
        long now = System.nanoTime();
        synchronized (lock) {
            pruneDedupe(now);
            String dedupeKey = event.dedupeKey();
            if (dedupeKey != null && !dedupeKey.isBlank()) {
                Long expires = recentDedupe.get(dedupeKey);
                if (expires != null && expires > now) {
                    droppedEvents.incrementAndGet();
                    return false;
                }
                recentDedupe.put(dedupeKey, now + TimeUnit.SECONDS.toNanos(15));
            }
            ArrayDeque<WebhookEvent> queue = isCritical ? critical : normal;
            int limit = isCritical
                    ? config.discord().criticalQueueLimit()
                    : config.performance().queueLimit();
            if (queue.size() >= limit) {
                queue.pollFirst();
                droppedEvents.incrementAndGet();
                warnQueuePressure();
            }
            queue.addLast(event);
        }
        if (isCritical) {
            scheduleCritical();
        } else {
            scheduleNormal(config.discord().batchWindowMs());
        }
        return true;
    }

    private void warnQueuePressure() {
        long now = System.nanoTime();
        long previous = lastQueueWarningNanos.get();
        if (now - previous > TimeUnit.SECONDS.toNanos(10)) {
            lastQueueWarningNanos.set(now);
            logger.warning("Discord notification queue is full; oldest events are being dropped. "
                    + "Increase performance.queue-limit or reduce monitored noise.");
        }
    }

    private void pruneDedupe(long now) {
        if (recentDedupe.size() < 4096) {
            return;
        }
        recentDedupe.entrySet().removeIf(entry -> entry.getValue() <= now);
        if (recentDedupe.size() > 10000) {
            recentDedupe.clear();
        }
    }

    private void scheduleCritical() {
        if (!running.get() || !criticalScheduled.compareAndSet(false, true)) {
            return;
        }
        try {
            criticalDispatcher.execute(() -> {
                criticalScheduled.set(false);
                if (!running.get()) {
                    return;
                }
                try {
                    drainCritical();
                } catch (Throwable t) {
                    lastResult = "critical dispatch error";
                    logger.log(Level.WARNING, "Discord critical dispatch failed", t);
                } finally {
                    boolean more;
                    synchronized (lock) {
                        more = !critical.isEmpty();
                    }
                    if (more && running.get()) {
                        scheduleCritical();
                    }
                }
            });
        } catch (RuntimeException e) {
            criticalScheduled.set(false);
        }
    }

    private void scheduleNormal(long delayMillis) {
        if (!running.get() || !normalScheduled.compareAndSet(false, true)) {
            return;
        }
        try {
            scheduler.schedule(() -> {
                normalScheduled.set(false);
                if (!running.get()) {
                    return;
                }
                try {
                    dispatcher.execute(this::drainNormal);
                } catch (RuntimeException ignored) {
                    // Shutdown in progress.
                }
            }, Math.max(0L, delayMillis), TimeUnit.MILLISECONDS);
        } catch (RuntimeException e) {
            normalScheduled.set(false);
        }
    }

    private void drainCritical() {
        MonitorConfig config = configManager.config();
        List<WebhookEvent> batch;
        NotificationRoute route;
        synchronized (lock) {
            if (critical.isEmpty()) {
                return;
            }
            route = critical.peekFirst().route();
            batch = take(critical, route, Math.min(10, config.performance().batchSize()));
        }
        if (batch.isEmpty()) {
            return;
        }
        sendBatch(route, batch, batch.size());
    }

    private void drainNormal() {
        if (!running.get()) {
            return;
        }
        MonitorConfig config = configManager.config();
        List<WebhookEvent> batch;
        NotificationRoute route;
        boolean summarize;
        synchronized (lock) {
            if (normal.isEmpty()) {
                return;
            }
            route = normal.peekFirst().route();
            summarize = normal.size() > config.discord().summarizeOverflowAt();
            int max = summarize ? Integer.MAX_VALUE : Math.min(10, config.performance().batchSize());
            batch = take(normal, route, max);
        }
        if (batch.isEmpty()) {
            return;
        }
        if (summarize && batch.size() > 1) {
            try {
                WebhookEvent summary = embedBuilder.summarize(batch, route);
                summarizedBursts.incrementAndGet();
                sendBatch(route, List.of(summary), batch.size());
            } catch (Throwable t) {
                logger.log(Level.WARNING, "Unable to build a Discord burst summary; sending the batch individually", t);
                sendBatch(route, batch, batch.size());
            }
        } else {
            sendBatch(route, batch, batch.size());
        }
        boolean more;
        synchronized (lock) {
            more = !normal.isEmpty();
        }
        if (more) {
            scheduleNormal(500L);
        }
    }

    private static List<WebhookEvent> take(ArrayDeque<WebhookEvent> queue, NotificationRoute route, int max) {
        List<WebhookEvent> batch = new ArrayList<>(Math.min(max, 16));
        Iterator<WebhookEvent> iterator = queue.iterator();
        while (iterator.hasNext() && batch.size() < max) {
            WebhookEvent event = iterator.next();
            if (event.route() == route) {
                batch.add(event);
                iterator.remove();
            }
        }
        return batch;
    }

    private void sendBatch(NotificationRoute route, List<WebhookEvent> events, int logicalCount) {
        String payload;
        try {
            payload = embedBuilder.payload(events);
        } catch (Throwable t) {
            failedEvents.addAndGet(logicalCount);
            lastResult = "failed to build " + logicalCount + " event(s)";
            logger.log(Level.WARNING, "Unable to build a Discord payload", t);
            return;
        }
        DiscordWebhook.SendOutcome outcome;
        try {
            outcome = webhook.send(route, payload);
        } catch (Throwable t) {
            failedEvents.addAndGet(logicalCount);
            lastResult = "dispatch failed for " + logicalCount + " event(s) via " + route.key();
            logger.log(Level.WARNING, "Discord dispatch failed; the event batch could not be delivered", t);
            return;
        }
        if (outcome.success()) {
            sentEvents.addAndGet(logicalCount);
            lastResult = "delivered " + logicalCount + " event(s) via " + route.key();
            return;
        }
        failedEvents.addAndGet(logicalCount);
        lastResult = "failed " + logicalCount + " event(s) via " + route.key()
                + " (" + outcome.statusCode() + ")";
        if (outcome.retryable() && configManager.config().discord().spoolFailed()
                && configManager.config().discord().maxSpoolFiles() > 0) {
            if (spoolStore.write(route, payload)) {
                spooledEvents.addAndGet(logicalCount);
                lastResult += ", spooled";
            }
        }
    }

    public CompletableFuture<DiscordWebhook.SendOutcome> testWebhook() {
        CompletableFuture<DiscordWebhook.SendOutcome> result = new CompletableFuture<>();
        if (!running.get()) {
            result.completeExceptionally(new IllegalStateException("Notification pipeline is not running"));
            return result;
        }
        NotificationRoute testRoute = NotificationRoute.DEFAULT;
        for (NotificationRoute candidate : NotificationRoute.values()) {
            if (configManager.urlFor(candidate) != null) {
                testRoute = candidate;
                break;
            }
        }
        final NotificationRoute selectedRoute = testRoute;
        WebhookEvent event = WebhookEvent.builder()
                .eventType("TEST")
                .title("ServerMonitor test notification")
                .timestamp(Instant.now())
                .severity(Severity.INFO)
                .route(selectedRoute)
                .source("Command")
                .actor(null)
                .field("Status", "Webhook transport, embeds, retries, and rate limiting are operational.", false)
                .field("Origin", "Command request; no actor is inferred for this synthetic test.", false)
                .field("Server", configManager.config().serverName(), true)
                .field("Filesystem actor attribution", "Only reported when a player/plugin can be identified reliably.", false)
                .footer(configManager.config().serverName() + " • /servermonitor test")
                .build();
        try {
            dispatcher.execute(() -> {
                try {
                    String payload = embedBuilder.payload(event);
                    result.complete(webhook.send(selectedRoute, payload));
                } catch (Throwable t) {
                    result.completeExceptionally(t);
                }
            });
        } catch (RuntimeException e) {
            result.completeExceptionally(e);
        }
        return result;
    }

    private void scheduleReplay() {
        if (!running.get() || !replayScheduled.compareAndSet(false, true)) {
            return;
        }
        int seconds = Math.max(5, configManager.config().discord().spoolReplayIntervalSeconds());
        try {
            scheduler.schedule(() -> {
                replayScheduled.set(false);
                if (!running.get()) {
                    return;
                }
                try {
                    dispatcher.execute(() -> {
                        try {
                            replaySpool();
                        } finally {
                            scheduleReplay();
                        }
                    });
                } catch (RuntimeException ignored) {
                    scheduleReplay();
                }
            }, seconds, TimeUnit.SECONDS);
        } catch (RuntimeException e) {
            replayScheduled.set(false);
        }
    }

    private void replaySpool() {
        if (!running.get() || !configManager.config().discord().enabled()
                || !configManager.hasAnyWebhook()
                || !configManager.config().discord().spoolFailed()
                || configManager.config().discord().maxSpoolFiles() <= 0) {
            return;
        }
        List<Path> files = spoolStore.list(5);
        for (Path file : files) {
            SpoolStore.SpoolEntry entry = spoolStore.read(file);
            if (entry == null) {
                spoolStore.delete(file);
                continue;
            }
            DiscordWebhook.SendOutcome outcome = webhook.send(entry.route(), entry.payload());
            if (outcome.success()) {
                spoolStore.delete(file);
                replayedPayloads.incrementAndGet();
                lastResult = "replayed a spooled payload via " + entry.route().key();
            } else if (!outcome.retryable()) {
                spoolStore.delete(file);
                failedEvents.incrementAndGet();
                lastResult = "discarded an invalid spooled payload";
            } else {
                // Keep it for the next replay interval.
                break;
            }
        }
    }

    public Stats stats() {
        int normalSize;
        int criticalSize;
        synchronized (lock) {
            normalSize = normal.size();
            criticalSize = critical.size();
        }
        return new Stats(running.get(), normalSize, criticalSize, sentEvents.get(), failedEvents.get(),
                spooledEvents.get(), replayedPayloads.get(), droppedEvents.get(), skippedEvents.get(),
                summarizedBursts.get(), spoolStore.count(), lastResult, startedAtMillis);
    }

    /**
     * Best-effort drain used during shutdown. Unlike the normal scheduler this
     * ignores the batch window and sends whatever is already queued.
     */
    public void flushNow(Duration timeout) {
        if (!running.get()) {
            return;
        }
        Future<?> task;
        try {
            task = dispatcher.submit(this::drainAll);
        } catch (RuntimeException e) {
            return;
        }
        try {
            task.get(Math.max(500L, timeout.toMillis()), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            task.cancel(true);
            logger.fine("Shutdown notification flush exceeded its time budget.");
        } catch (Exception e) {
            logger.log(Level.FINE, "Shutdown notification flush ended: " + e.getMessage());
        }
    }

    private void drainAll() {
        while (running.get() && !Thread.currentThread().isInterrupted()) {
            List<WebhookEvent> batch;
            NotificationRoute route;
            synchronized (lock) {
                ArrayDeque<WebhookEvent> source = !critical.isEmpty() ? critical : normal;
                if (source.isEmpty()) {
                    return;
                }
                route = source.peekFirst().route();
                batch = take(source, route, Math.min(10, configManager.config().performance().batchSize()));
            }
            if (batch.isEmpty()) {
                return;
            }
            sendBatch(route, batch, batch.size());
        }
    }

    public void stop(Duration timeout) {
        if (!stopping.compareAndSet(false, true)) {
            return;
        }
        running.set(false);
        scheduler.shutdownNow();
        criticalDispatcher.shutdown();
        try {
            if (!criticalDispatcher.awaitTermination(Math.min(2000L, Math.max(500L, timeout.toMillis())),
                    TimeUnit.MILLISECONDS)) {
                criticalDispatcher.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            criticalDispatcher.shutdownNow();
        }
        Future<?> finalTask = null;
        try {
            finalTask = dispatcher.submit(this::spoolRemaining);
        } catch (RuntimeException ignored) {
            // Dispatcher already unavailable.
        }
        if (finalTask != null) {
            try {
                finalTask.get(Math.max(1000L, timeout.toMillis()), TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                logger.warning("Timed out while draining Discord notifications; spooling the remainder.");
                finalTask.cancel(true);
                spoolRemaining();
            } catch (Exception e) {
                logger.log(Level.FINE, "Discord shutdown flush ended: " + e.getMessage());
            }
        }
        dispatcher.shutdownNow();
        try {
            dispatcher.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        // Final safety net: a task cancelled above may have left events queued.
        spoolRemaining();
        webhook.close();
        logger.info("Discord notification pipeline stopped.");
    }

    private void spoolRemaining() {
        List<WebhookEvent> remaining = new ArrayList<>();
        synchronized (lock) {
            remaining.addAll(critical);
            remaining.addAll(normal);
            critical.clear();
            normal.clear();
        }
        if (remaining.isEmpty()) {
            return;
        }
        boolean spool = configManager.config().discord().spoolFailed()
                && configManager.config().discord().maxSpoolFiles() > 0;
        int spooled = 0;
        Map<NotificationRoute, List<WebhookEvent>> byRoute = new java.util.EnumMap<>(NotificationRoute.class);
        for (WebhookEvent event : remaining) {
            byRoute.computeIfAbsent(event.route(), ignored -> new ArrayList<>()).add(event);
        }
        for (Map.Entry<NotificationRoute, List<WebhookEvent>> entry : byRoute.entrySet()) {
            List<WebhookEvent> events = entry.getValue();
            for (int i = 0; i < events.size(); i += 10) {
                List<WebhookEvent> chunk = events.subList(i, Math.min(events.size(), i + 10));
                if (spool) {
                    try {
                        String payload = embedBuilder.payload(chunk);
                        if (spoolStore.write(entry.getKey(), payload)) {
                            spooled += chunk.size();
                        }
                    } catch (Throwable t) {
                        logger.log(Level.FINE, "Unable to spool a Discord batch during shutdown: " + t.getMessage());
                    }
                }
            }
        }
        spooledEvents.addAndGet(spooled);
        if (spooled > 0) {
            lastResult = "spooled " + spooled + " event(s) during shutdown";
            logger.info("Spooled " + spooled + " pending Discord event(s) for replay on next startup.");
        } else if (!remaining.isEmpty()) {
            lastResult = "dropped " + remaining.size() + " event(s) during shutdown";
            logger.warning("Discord spooling is disabled; " + remaining.size()
                    + " pending notification(s) were dropped during shutdown.");
        }
    }

    public record Stats(
            boolean running,
            int normalQueued,
            int criticalQueued,
            long sentEvents,
            long failedEvents,
            long spooledEvents,
            long replayedPayloads,
            long droppedEvents,
            long skippedEvents,
            long summarizedBursts,
            int spoolFiles,
            String lastResult,
            long startedAtMillis
    ) {
    }
}
