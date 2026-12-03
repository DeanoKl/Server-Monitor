package com.servermonitor.filesystem;

import com.servermonitor.config.ConfigManager;
import com.servermonitor.discord.NotificationRoute;
import com.servermonitor.discord.WebhookEvent;
import com.servermonitor.security.Severity;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.logging.Logger;

/**
 * Collapses high-volume world region/player-data writes into periodic
 * summaries. Critical security-related world deletions bypass this service and
 * are published immediately by the caller.
 */
public final class WorldChangeAggregator {
    private final ConfigManager configManager;
    private final FileCategorizer categorizer;
    private final Consumer<WebhookEvent> publisher;
    private final Logger logger;
    private final ScheduledExecutorService scheduler;
    private final Object lock = new Object();
    private final Map<String, Integer> counts = new HashMap<>();
    private final List<String> samples = new ArrayList<>();
    private int total;
    private volatile boolean running;
    private ScheduledFuture<?> task;

    public WorldChangeAggregator(ConfigManager configManager, FileCategorizer categorizer,
                                 Consumer<WebhookEvent> publisher, Logger logger) {
        this.configManager = configManager;
        this.categorizer = categorizer;
        this.publisher = publisher;
        this.logger = logger;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "ServerMonitor-WorldSummary");
            thread.setDaemon(true);
            return thread;
        });
    }

    public void start() {
        running = true;
        refreshSettings();
    }

    public synchronized void refreshSettings() {
        if (task != null) {
            task.cancel(false);
            task = null;
        }
        if (!running) {
            return;
        }
        int seconds = Math.max(5, configManager.config().notifications().worldSummaryIntervalSeconds());
        task = scheduler.scheduleWithFixedDelay(this::flushSafely, seconds, seconds, TimeUnit.SECONDS);
    }

    public void offer(FileChangeEvent event) {
        synchronized (lock) {
            if (!running) {
                return;
            }
            total++;
            counts.merge(event.type().id(), 1, Integer::sum);
            if (samples.size() < 12) {
                String path = relative(event);
                if (!samples.contains(path)) {
                    samples.add(path);
                }
            }
        }
    }

    private String relative(FileChangeEvent event) {
        String path = categorizer.relative(event.path());
        return path.isBlank() ? "/" : path;
    }

    private void flushSafely() {
        try {
            flush();
        } catch (Throwable t) {
            logger.warning("Unable to build world change summary: " + t.getMessage());
        }
    }

    public void flush() {
        Map<String, Integer> countSnapshot;
        List<String> sampleSnapshot;
        int totalSnapshot;
        synchronized (lock) {
            if (total == 0) {
                return;
            }
            countSnapshot = new HashMap<>(counts);
            sampleSnapshot = new ArrayList<>(samples);
            totalSnapshot = total;
            counts.clear();
            samples.clear();
            total = 0;
        }
        StringBuilder countsText = new StringBuilder();
        countSnapshot.forEach((type, value) -> countsText.append(type).append(": ").append(value).append('\n'));
        StringBuilder sampleText = new StringBuilder();
        for (String sample : sampleSnapshot) {
            String bounded = sample.length() > 300 ? sample.substring(0, 297) + "..." : sample;
            sampleText.append("• ").append(bounded).append('\n');
        }
        WebhookEvent event = WebhookEvent.builder()
                .eventType("WORLD_SUMMARY")
                .title("World changes — " + totalSnapshot
                        + (totalSnapshot == 1 ? " event" : " events"))
                .timestamp(Instant.now())
                .severity(Severity.INFO)
                .route(NotificationRoute.FILESYSTEM)
                .source("Filesystem watcher")
                .actor(null)
                .footer(configManager.config().serverName() + " • world summary")
                .summary("")
                .field("Counts", countsText.toString().strip(), false)
                .field("Sample paths", sampleText.toString().strip(), false)
                .field("Actor", "Not attributed — native filesystem events do not identify the actor.", false)
                .build();
        publisher.accept(event);
    }

    public void stop() {
        running = false;
        synchronized (this) {
            if (task != null) {
                task.cancel(false);
                task = null;
            }
        }
        scheduler.shutdownNow();
        try {
            flush();
        } catch (Throwable t) {
            logger.fine("World summary flush during shutdown failed: " + t.getMessage());
        }
    }
}
