package com.servermonitor.discord;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.LinkOption;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Persists failed webhook payloads for later replay. Files contain only the
 * sanitized Discord payload plus the route name, never the webhook URL.
 */
public final class SpoolStore {
    private static final int MAX_SPOOL_BYTES = 256 * 1024;
    private static final int MAX_SCAN_ENTRIES = 50_000;

    private final Path directory;
    private volatile int maxFiles;
    private final Gson gson;
    private final Logger logger;

    public SpoolStore(Path directory, int maxFiles, Gson gson, Logger logger) {
        this.directory = directory.toAbsolutePath().normalize();
        this.maxFiles = maxFiles;
        this.gson = gson;
        this.logger = logger;
    }

    public void setMaxFiles(int maxFiles) {
        this.maxFiles = Math.max(0, maxFiles);
    }

    public synchronized boolean write(NotificationRoute route, String payload) {
        if (maxFiles <= 0) {
            return false;
        }
        Path temp = null;
        try {
            if (Files.isSymbolicLink(directory)) {
                return false;
            }
            Files.createDirectories(directory);
            if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
                    || Files.isSymbolicLink(directory)) {
                return false;
            }
            JsonObject wrapper = new JsonObject();
            wrapper.addProperty("route", route.name());
            wrapper.addProperty("createdAt", Instant.now().toEpochMilli());
            wrapper.add("payload", JsonParser.parseString(payload));
            String serialized = gson.toJson(wrapper);
            if (serialized.getBytes(StandardCharsets.UTF_8).length > MAX_SPOOL_BYTES) {
                logger.warning("Discarding a spooled Discord payload larger than the spool size limit.");
                return false;
            }
            String filename = "spool-" + System.currentTimeMillis() + "-"
                    + UUID.randomUUID().toString().substring(0, 8) + ".json";
            Path target = directory.resolve(filename);
            temp = directory.resolve(filename + ".tmp");
            Files.writeString(temp, serialized, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            temp = null;
            prune();
            return true;
        } catch (IOException | RuntimeException e) {
            logger.log(Level.WARNING, "Unable to spool a failed Discord payload: " + e.getMessage());
            return false;
        } finally {
            if (temp != null) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException ignored) {
                }
            }
        }
    }

    public synchronized List<Path> list(int limit) {
        List<Path> files = new ArrayList<>();
        if (Files.isSymbolicLink(directory)
                || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            return files;
        }
        int stopAt = Math.min(MAX_SCAN_ENTRIES, Math.max(1_000, maxFiles * 4));
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory, "spool-*.json")) {
            for (Path file : stream) {
                files.add(file);
                if (files.size() >= stopAt) {
                    break;
                }
            }
        } catch (IOException e) {
            logger.log(Level.FINE, "Unable to list spooled payloads: " + e.getMessage());
            return files;
        }
        files.sort(Comparator.comparingLong(SpoolStore::lastModified));
        if (files.size() > limit) {
            return new ArrayList<>(files.subList(0, Math.max(0, limit)));
        }
        return files;
    }

    public synchronized SpoolEntry read(Path file) {
        if (!owned(file) || Files.isSymbolicLink(directory)) {
            return null;
        }
        try {
            BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS);
            if (!attrs.isRegularFile() || attrs.size() > MAX_SPOOL_BYTES) {
                return null;
            }
            byte[] bytes;
            try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                bytes = input.readNBytes(MAX_SPOOL_BYTES + 1);
            }
            if (bytes.length > MAX_SPOOL_BYTES) {
                return null;
            }
            JsonObject wrapper = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8))
                    .getAsJsonObject();
            NotificationRoute route = NotificationRoute.valueOf(wrapper.get("route").getAsString());
            if (!wrapper.has("payload") || wrapper.get("payload").isJsonNull()) {
                return null;
            }
            String payload = gson.toJson(wrapper.get("payload"));
            if (payload.getBytes(StandardCharsets.UTF_8).length > MAX_SPOOL_BYTES) {
                return null;
            }
            return new SpoolEntry(route, payload);
        } catch (IOException | RuntimeException | StackOverflowError e) {
            logger.log(Level.FINE, "Unable to read a spooled payload: " + e.getMessage());
            return null;
        }
    }

    public synchronized void delete(Path file) {
        if (!owned(file)) {
            return;
        }
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            logger.log(Level.FINE, "Unable to delete a spooled payload: " + e.getMessage());
        }
    }

    public synchronized int count() {
        if (Files.isSymbolicLink(directory)
                || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            return 0;
        }
        int count = 0;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory, "spool-*.json")) {
            for (Path ignored : stream) {
                count++;
                if (count >= MAX_SCAN_ENTRIES) {
                    break;
                }
            }
        } catch (IOException ignored) {
        }
        return count;
    }

    private void prune() {
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory, "spool-*.json")) {
            for (Path file : stream) {
                files.add(file);
                if (files.size() >= MAX_SCAN_ENTRIES) {
                    break;
                }
            }
        } catch (IOException e) {
            return;
        }
        if (files.size() <= maxFiles) {
            return;
        }
        files.sort(Comparator.comparingLong(SpoolStore::lastModified));
        int remove = files.size() - maxFiles;
        for (int i = 0; i < remove; i++) {
            try {
                Files.deleteIfExists(files.get(i));
            } catch (IOException ignored) {
            }
        }
    }

    private boolean owned(Path file) {
        if (file == null) {
            return false;
        }
        Path normalized = file.toAbsolutePath().normalize();
        Path parent = normalized.getParent();
        if (parent == null || !parent.equals(directory)) {
            return false;
        }
        String name = normalized.getFileName() == null ? "" : normalized.getFileName().toString();
        return name.startsWith("spool-") && name.endsWith(".json");
    }

    private static long lastModified(Path file) {
        try {
            return Files.getLastModifiedTime(file, LinkOption.NOFOLLOW_LINKS).toMillis();
        } catch (IOException e) {
            return Long.MAX_VALUE;
        }
    }

    public record SpoolEntry(NotificationRoute route, String payload) {
    }
}
