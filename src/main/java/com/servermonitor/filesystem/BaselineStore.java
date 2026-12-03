package com.servermonitor.filesystem;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Compact gzip baseline. It stores metadata and optional hashes only; it never
 * stores webhook URLs or file contents. Baseline corruption is non-fatal: the
 * next full scan simply becomes the new baseline.
 */
public final class BaselineStore {
    private static final int MAGIC = 0x534D4F4E; // SMON
    private static final int VERSION = 1;
    private static final long MAX_ENTRIES = 1_000_000L;
    private static final long MAX_BASELINE_BYTES = 256L * 1024L * 1024L;
    private static final int MAX_PATH_CHARS = 10_000;
    private static final int MAX_KEY_CHARS = 4096;

    private final Path root;
    private final Path file;
    private final Logger logger;

    public BaselineStore(Path root, Path file, Logger logger) {
        this.root = root.toAbsolutePath().normalize();
        this.file = file.toAbsolutePath().normalize();
        this.logger = logger;
    }

    public Optional<Map<Path, FileSnapshot>> load() {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return Optional.empty();
        }
        try {
            if (Files.size(file) > MAX_BASELINE_BYTES) {
                logger.warning("Ignoring oversized ServerMonitor baseline file.");
                return Optional.empty();
            }
        } catch (IOException e) {
            logger.log(Level.WARNING, "Unable to inspect ServerMonitor baseline: " + e.getMessage());
            return Optional.empty();
        }
        try (InputStream compressed = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS);
             InputStream raw = new BoundedInputStream(new GZIPInputStream(compressed), MAX_BASELINE_BYTES);
             DataInputStream input = new DataInputStream(new BufferedInputStream(raw))) {
            if (input.readInt() != MAGIC || input.readInt() != VERSION) {
                logger.warning("Ignoring incompatible ServerMonitor baseline file.");
                return Optional.empty();
            }
            long count = input.readLong();
            if (count < 0 || count > MAX_ENTRIES) {
                logger.warning("Ignoring oversized ServerMonitor baseline file.");
                return Optional.empty();
            }
            Map<Path, FileSnapshot> snapshot = new LinkedHashMap<>((int) Math.min(count + 16, 250_000));
            for (long i = 0; i < count; i++) {
                boolean directory = input.readBoolean();
                String relative = input.readUTF();
                long size = input.readLong();
                long modified = input.readLong();
                String fileKey = input.readUTF();
                String hash = input.readUTF();
                if (relative.length() > MAX_PATH_CHARS
                        || fileKey.length() > MAX_KEY_CHARS || hash.length() > MAX_KEY_CHARS) {
                    logger.warning("Ignoring malformed ServerMonitor baseline file.");
                    return Optional.empty();
                }
                Path path = relative.isEmpty() ? root : root.resolve(relative).normalize();
                if (!path.startsWith(root)) {
                    continue;
                }
                snapshot.put(path, new FileSnapshot(path, directory, size, modified,
                        fileKey.isEmpty() ? null : fileKey,
                        hash.isEmpty() ? null : hash));
            }
            return Optional.of(Map.copyOf(snapshot));
        } catch (EOFException e) {
            logger.log(Level.WARNING, "ServerMonitor baseline was truncated; starting a fresh baseline.");
        } catch (IOException | RuntimeException e) {
            logger.log(Level.WARNING, "Unable to read ServerMonitor baseline: " + e.getMessage());
        }
        return Optional.empty();
    }

    public synchronized boolean save(Map<Path, FileSnapshot> snapshot) {
        Path parent = file.getParent();
        Path temp = null;
        try {
            if (parent != null) {
                Files.createDirectories(parent);
            }
            temp = Files.createTempFile(parent, "baseline-", ".tmp");
            try (OutputStream raw = Files.newOutputStream(temp);
                 DataOutputStream output = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(raw)))) {
                output.writeInt(MAGIC);
                output.writeInt(VERSION);
                long count = 0L;
                for (FileSnapshot entry : snapshot.values()) {
                    if (!entry.path().startsWith(root)) {
                        continue;
                    }
                    String relative = entry.path().equals(root) ? "" : root.relativize(entry.path()).toString();
                    if (relative.length() <= MAX_PATH_CHARS) {
                        count++;
                    }
                }
                if (count > MAX_ENTRIES) {
                    logger.warning("ServerMonitor baseline has more than " + MAX_ENTRIES
                            + " entries; refusing to write an unreadable baseline. Raise performance.max-files only after reviewing memory use.");
                    return false;
                }
                output.writeLong(count);
                for (FileSnapshot entry : snapshot.values()) {
                    if (!entry.path().startsWith(root)) {
                        continue;
                    }
                    String relative = entry.path().equals(root) ? "" : root.relativize(entry.path()).toString();
                    if (relative.length() > MAX_PATH_CHARS) {
                        continue;
                    }
                    output.writeBoolean(entry.directory());
                    output.writeUTF(relative);
                    output.writeLong(entry.size());
                    output.writeLong(entry.lastModifiedMillis());
                    output.writeUTF(entry.fileKey() == null ? "" : entry.fileKey());
                    output.writeUTF(entry.sha256() == null ? "" : entry.sha256());
                }
            }
            if (!replace(temp, file)) {
                return false;
            }
            temp = null;
            return true;
        } catch (IOException e) {
            logger.log(Level.WARNING, "Unable to save ServerMonitor baseline: " + e.getMessage());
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

    private static final class BoundedInputStream extends FilterInputStream {
        private final long limit;
        private long read;

        private BoundedInputStream(InputStream in, long limit) {
            super(in);
            this.limit = limit;
        }

        @Override
        public int read() throws IOException {
            int value = super.read();
            if (value >= 0 && ++read > limit) {
                throw new IOException("Baseline exceeds the uncompressed size limit");
            }
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int count = super.read(buffer, offset, length);
            if (count > 0) {
                read += count;
                if (read > limit) {
                    throw new IOException("Baseline exceeds the uncompressed size limit");
                }
            }
            return count;
        }
    }

    private static boolean replace(Path temp, Path target) {
        try {
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            return true;
        } catch (IOException atomicFailure) {
            // Some Windows filesystems expose ATOMIC_MOVE but cannot replace an
            // existing target atomically. Fall back to a normal replacement.
            try {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
                return true;
            } catch (IOException ignored) {
                return false;
            }
        }
    }
}
