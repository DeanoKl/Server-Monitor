package com.servermonitor.filesystem;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Objects;

/**
 * One detected filesystem change. The watcher deliberately leaves the actor
 * unattributed: a native filesystem notification does not identify the player,
 * plugin, administrator, or external process that made the change.
 */
public final class FileChangeEvent {
    private final ChangeType type;
    private final Path path;
    private final Path oldPath;
    private final boolean directory;
    private final FileCategory category;
    private final Instant timestamp;
    private final Long sizeBefore;
    private final Long sizeAfter;
    private final String hashBefore;
    private final String hashAfter;
    private final long fileModifiedAt;
    private final String extension;
    private final int affectedEntries;
    private final String pluginName;
    private final String pluginVersion;

    private FileChangeEvent(Builder builder) {
        this.type = Objects.requireNonNull(builder.type, "type");
        this.path = Objects.requireNonNull(builder.path, "path").toAbsolutePath().normalize();
        this.oldPath = builder.oldPath == null ? null : builder.oldPath.toAbsolutePath().normalize();
        this.directory = builder.directory;
        this.category = Objects.requireNonNullElse(builder.category, FileCategory.OTHER);
        this.timestamp = Objects.requireNonNullElseGet(builder.timestamp, Instant::now);
        this.sizeBefore = builder.sizeBefore;
        this.sizeAfter = builder.sizeAfter;
        this.hashBefore = builder.hashBefore;
        this.hashAfter = builder.hashAfter;
        this.fileModifiedAt = builder.fileModifiedAt;
        this.extension = builder.extension == null ? "" : builder.extension;
        this.affectedEntries = Math.max(0, builder.affectedEntries);
        this.pluginName = builder.pluginName;
        this.pluginVersion = builder.pluginVersion;
    }

    public ChangeType type() {
        return type;
    }

    public Path path() {
        return path;
    }

    public Path oldPath() {
        return oldPath;
    }

    public boolean directory() {
        return directory;
    }

    public FileCategory category() {
        return category;
    }

    public Instant timestamp() {
        return timestamp;
    }

    public Long sizeBefore() {
        return sizeBefore;
    }

    public Long sizeAfter() {
        return sizeAfter;
    }

    public String hashBefore() {
        return hashBefore;
    }

    public String hashAfter() {
        return hashAfter;
    }

    public long fileModifiedAt() {
        return fileModifiedAt;
    }

    public String extension() {
        return extension;
    }

    public int affectedEntries() {
        return affectedEntries;
    }

    public String pluginName() {
        return pluginName;
    }

    public String pluginVersion() {
        return pluginVersion;
    }

    public String fileName() {
        Path name = path.getFileName();
        return name == null ? path.toString() : name.toString();
    }

    public String oldFileName() {
        if (oldPath == null) {
            return null;
        }
        Path name = oldPath.getFileName();
        return name == null ? oldPath.toString() : name.toString();
    }

    public String relativePath(Path root) {
        Path relative = root.relativize(path);
        return relative.toString().replace('\\', '/');
    }

    public String oldRelativePath(Path root) {
        if (oldPath == null) {
            return null;
        }
        return root.relativize(oldPath).toString().replace('\\', '/');
    }

    public static Builder builder(ChangeType type, Path path) {
        return new Builder(type, path);
    }

    public static final class Builder {
        private final ChangeType type;
        private final Path path;
        private Path oldPath;
        private boolean directory;
        private FileCategory category;
        private Instant timestamp;
        private Long sizeBefore;
        private Long sizeAfter;
        private String hashBefore;
        private String hashAfter;
        private long fileModifiedAt;
        private String extension;
        private int affectedEntries;
        private String pluginName;
        private String pluginVersion;

        private Builder(ChangeType type, Path path) {
            this.type = type;
            this.path = path;
        }

        public Builder oldPath(Path oldPath) {
            this.oldPath = oldPath;
            return this;
        }

        public Builder directory(boolean directory) {
            this.directory = directory;
            return this;
        }

        public Builder category(FileCategory category) {
            this.category = category;
            return this;
        }

        public Builder timestamp(Instant timestamp) {
            this.timestamp = timestamp;
            return this;
        }

        public Builder sizeBefore(Long sizeBefore) {
            this.sizeBefore = sizeBefore;
            return this;
        }

        public Builder sizeAfter(Long sizeAfter) {
            this.sizeAfter = sizeAfter;
            return this;
        }

        public Builder hashBefore(String hashBefore) {
            this.hashBefore = hashBefore;
            return this;
        }

        public Builder hashAfter(String hashAfter) {
            this.hashAfter = hashAfter;
            return this;
        }

        public Builder fileModifiedAt(long fileModifiedAt) {
            this.fileModifiedAt = fileModifiedAt;
            return this;
        }

        public Builder extension(String extension) {
            this.extension = extension;
            return this;
        }

        public Builder affectedEntries(int affectedEntries) {
            this.affectedEntries = affectedEntries;
            return this;
        }

        public Builder plugin(String pluginName, String pluginVersion) {
            this.pluginName = pluginName;
            this.pluginVersion = pluginVersion;
            return this;
        }

        public FileChangeEvent build() {
            return new FileChangeEvent(this);
        }
    }
}
