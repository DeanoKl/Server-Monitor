package com.servermonitor.filesystem;

import java.nio.file.Path;
import java.util.Objects;

/**
 * Compact metadata captured for a file or directory. Hashes are nullable:
 * world region files and very large files are not hashed by default.
 */
public record FileSnapshot(
        Path path,
        boolean directory,
        long size,
        long lastModifiedMillis,
        String fileKey,
        String sha256
) {
    public FileSnapshot {
        path = Objects.requireNonNull(path, "path").toAbsolutePath().normalize();
        size = Math.max(0L, size);
        lastModifiedMillis = Math.max(0L, lastModifiedMillis);
    }

    public FileSnapshot withPath(Path newPath) {
        return new FileSnapshot(newPath, directory, size, lastModifiedMillis, fileKey, sha256);
    }

    public String fileName() {
        Path name = path.getFileName();
        return name == null ? path.toString() : name.toString();
    }
}
