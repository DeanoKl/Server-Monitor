package com.servermonitor.filesystem;

import com.servermonitor.config.ConfigManager;
import com.servermonitor.config.MonitorConfig;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Streaming SHA-256 service. Hashing never happens on the Bukkit main thread.
 */
public final class HashService {
    private static final int BUFFER_SIZE = 64 * 1024;

    private final ConfigManager configManager;
    private final Logger logger;
    private final AtomicLong hashesComputed = new AtomicLong();
    private final AtomicLong bytesHashed = new AtomicLong();
    private final AtomicLong failures = new AtomicLong();

    public HashService(ConfigManager configManager, Logger logger) {
        this.configManager = configManager;
        this.logger = logger;
    }

    public String hashIfAllowed(Path path, long size, FileCategory category, boolean criticalFile) {
        MonitorConfig.Performance performance = configManager.config().performance();
        if (!performance.shouldHash(size, category, criticalFile)) {
            return null;
        }
        return hash(path, size);
    }

    public String hash(Path path) {
        return hash(path, Long.MAX_VALUE);
    }

    private String hash(Path path, long expectedSize) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            long total = 0L;
            try (InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                byte[] buffer = new byte[BUFFER_SIZE];
                int read;
                while ((read = input.read(buffer)) >= 0) {
                    if (Thread.currentThread().isInterrupted()) {
                        return null;
                    }
                    if (read == 0) {
                        continue;
                    }
                    total += read;
                    if (total > expectedSize) {
                        // The file grew while being read; the snapshot is not
                        // internally consistent, so leave the hash unknown.
                        failures.incrementAndGet();
                        return null;
                    }
                    digest.update(buffer, 0, read);
                }
            }
            if (expectedSize != Long.MAX_VALUE && total != expectedSize) {
                // The file shrank during the read; do not publish a hash that
                // does not belong to the recorded size.
                failures.incrementAndGet();
                return null;
            }
            hashesComputed.incrementAndGet();
            bytesHashed.addAndGet(total);
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            failures.incrementAndGet();
            logger.log(Level.SEVERE, "SHA-256 is unavailable in this JVM", e);
            return null;
        } catch (IOException e) {
            failures.incrementAndGet();
            logger.log(Level.FINE, "Unable to hash " + path.getFileName() + ": " + e.getMessage());
            return null;
        }
    }

    public long hashesComputed() {
        return hashesComputed.get();
    }

    public long bytesHashed() {
        return bytesHashed.get();
    }

    public long failures() {
        return failures.get();
    }
}
