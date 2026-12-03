package com.servermonitor.filesystem;

import com.servermonitor.config.ConfigManager;
import com.servermonitor.config.MonitorConfig;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.FileVisitor;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Asynchronous recursive directory scanner. Files are only opened for hashing
 * when the configured size/category policy permits it.
 */
public final class DirectoryScanner {
    private final Path root;
    private final ConfigManager configManager;
    private final FileCategorizer categorizer;
    private final HashService hashService;
    private final Logger logger;

    public DirectoryScanner(Path root, ConfigManager configManager, FileCategorizer categorizer,
                            HashService hashService, Logger logger) {
        this.root = root.toAbsolutePath().normalize();
        this.configManager = configManager;
        this.categorizer = categorizer;
        this.hashService = hashService;
        this.logger = logger;
    }

    public Path root() {
        return root;
    }

    public ScanResult scan(PathFilter filter) {
        return walk(root, filter);
    }

    public ScanResult scanSubtree(Path subtree, PathFilter filter) {
        Path normalized = subtree.toAbsolutePath().normalize();
        if (!normalized.startsWith(root) || !Files.isDirectory(normalized, LinkOption.NOFOLLOW_LINKS)) {
            return new ScanResult(Map.of(), 0, 0, 0, 0, false, 0L);
        }
        return walk(normalized, filter);
    }

    public FileSnapshot snapshot(Path path, BasicFileAttributes attributes, PathFilter filter) {
        if (attributes == null || attributes.isSymbolicLink()) {
            return null;
        }
        if (attributes.isDirectory()) {
            return new FileSnapshot(path, true, 0L,
                    attributes.lastModifiedTime().toMillis(), fileKey(attributes), null);
        }
        if (!attributes.isRegularFile() || filter.isIgnored(path)) {
            return null;
        }
        MonitorConfig config = configManager.config();
        FileCategory category = categorizer.categoryOf(path);
        String relative = categorizer.relative(path).toLowerCase(java.util.Locale.ROOT);
        boolean critical = isCritical(config, relative, path);
        long size = attributes.size();
        long modified = attributes.lastModifiedTime().toMillis();
        String key = fileKey(attributes);
        String hash = hashService.hashIfAllowed(path, size, category, critical);

        // A file can be appended to while it is being hashed. Re-stat and retry
        // once so the stored size/hash/mtime describe one consistent version.
        if (hash != null) {
            try {
                BasicFileAttributes second = Files.readAttributes(path, BasicFileAttributes.class,
                        LinkOption.NOFOLLOW_LINKS);
                if (second.isSymbolicLink() || !second.isRegularFile()) {
                    return null;
                }
                if (second.size() != size || second.lastModifiedTime().toMillis() != modified) {
                    size = second.size();
                    modified = second.lastModifiedTime().toMillis();
                    key = fileKey(second);
                    hash = hashService.hashIfAllowed(path, size, category, critical);
                }
            } catch (IOException ignored) {
                // The file disappeared between reads; the watcher will report it.
            }
        }
        return new FileSnapshot(path, false, size, modified, key, hash);
    }

    private ScanResult walk(Path start, PathFilter filter) {
        Instant begin = Instant.now();
        MonitorConfig config = configManager.config();
        int maxFiles = config.performance().maxFiles();
        Map<Path, FileSnapshot> snapshot = new LinkedHashMap<>();
        AtomicInteger files = new AtomicInteger();
        AtomicInteger directories = new AtomicInteger();
        AtomicInteger ignored = new AtomicInteger();
        AtomicInteger errors = new AtomicInteger();
        AtomicBoolean limitReached = new AtomicBoolean();
        boolean truncated;

        FileVisitor<Path> visitor = new FileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                Path normalized = dir.toAbsolutePath().normalize();
                if (!normalized.equals(root) && filter.isIgnored(normalized)) {
                    ignored.incrementAndGet();
                    return FileVisitResult.SKIP_SUBTREE;
                }
                if (snapshot.size() >= maxFiles) {
                    limitReached.set(true);
                    return FileVisitResult.TERMINATE;
                }
                FileSnapshot entry = snapshot(normalized, attrs, filter);
                if (entry != null) {
                    snapshot.put(normalized, entry);
                    directories.incrementAndGet();
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                Path normalized = file.toAbsolutePath().normalize();
                if (attrs.isSymbolicLink() || !attrs.isRegularFile() || filter.isIgnored(normalized)) {
                    ignored.incrementAndGet();
                    return FileVisitResult.CONTINUE;
                }
                if (snapshot.size() >= maxFiles) {
                    limitReached.set(true);
                    return FileVisitResult.TERMINATE;
                }
                FileSnapshot entry = snapshot(normalized, attrs, filter);
                if (entry != null) {
                    snapshot.put(normalized, entry);
                    files.incrementAndGet();
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException exc) {
                if (exc instanceof NoSuchFileException) {
                    // The file was removed or moved while the scan was running;
                    // the deletion will be reflected by the snapshot naturally.
                    return FileVisitResult.CONTINUE;
                }
                errors.incrementAndGet();
                logger.log(Level.FINE, "Unable to inspect " + safeRelative(file) + ": " + exc.getMessage());
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException exc) {
                if (exc != null && !(exc instanceof NoSuchFileException)) {
                    errors.incrementAndGet();
                    logger.log(Level.FINE, "Unable to finish scanning " + safeRelative(dir) + ": " + exc.getMessage());
                }
                return FileVisitResult.CONTINUE;
            }
        };

        try {
            Files.walkFileTree(start, Set.of(), Integer.MAX_VALUE, visitor);
        } catch (IOException e) {
            errors.incrementAndGet();
            logger.log(Level.WARNING, "Directory scan failed for " + safeRelative(start) + ": " + e.getMessage());
        }
        truncated = limitReached.get();
        if (truncated) {
            logger.warning("Directory scan hit performance.max-files (" + maxFiles
                    + "). The snapshot was rejected to avoid false deletion alerts.");
        }
        return new ScanResult(Map.copyOf(snapshot), files.get(), directories.get(), ignored.get(),
                errors.get(), truncated, Duration.between(begin, Instant.now()).toMillis());
    }

    private boolean isCritical(MonitorConfig config, String relative, Path path) {
        if (config.security().monitorCriticalFiles()
                && config.security().criticalFiles().contains(relative)) {
            return true;
        }
        String name = path.getFileName() == null ? "" : path.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
        return name.equals("level.dat") || name.equals("level.dat_old");
    }

    private String safeRelative(Path path) {
        try {
            return root.relativize(path.toAbsolutePath().normalize()).toString().replace('\\', '/');
        } catch (IllegalArgumentException ignored) {
            return path.getFileName() == null ? "unknown" : path.getFileName().toString();
        }
    }

    private static String fileKey(BasicFileAttributes attrs) {
        Object key = attrs.fileKey();
        return key == null ? null : key.toString();
    }

    public record ScanResult(
            Map<Path, FileSnapshot> snapshot,
            int files,
            int directories,
            int ignored,
            int errors,
            boolean truncated,
            long durationMillis
    ) {
        public int entries() {
            return files + directories;
        }
    }
}
