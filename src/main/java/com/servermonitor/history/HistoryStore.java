package com.servermonitor.history;

import com.google.gson.Gson;
import com.google.gson.JsonSyntaxException;
import com.servermonitor.discord.WebhookEvent;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Bounded in-memory history with a JSON-lines append log. Writes happen on a
 * dedicated daemon thread so Bukkit listeners never perform disk I/O.
 */
public final class HistoryStore {
    private final Path directory;
    private final Path file;
    private final int maxRecords;
    private final long maxFileBytes;
    private final Gson gson;
    private final Logger logger;
    private final Object lock = new Object();
    private final Deque<HistoryRecord> records = new ArrayDeque<>();
    private final BlockingQueue<HistoryRecord> writeQueue = new ArrayBlockingQueue<>(2048);
    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicLong written = new AtomicLong();
    private final AtomicLong droppedWrites = new AtomicLong();
    private Thread writerThread;

    public HistoryStore(Path directory, int maxRecords, long maxFileBytes, Gson gson, Logger logger) {
        this.directory = directory.toAbsolutePath().normalize();
        this.file = this.directory.resolve("history.jsonl");
        this.maxRecords = Math.max(100, maxRecords);
        this.maxFileBytes = Math.max(1L * 1024L * 1024L, maxFileBytes);
        this.gson = gson;
        this.logger = logger;
    }

    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        try {
            Files.createDirectories(directory);
            load();
        } catch (IOException e) {
            logger.log(Level.WARNING, "Unable to load ServerMonitor history: " + e.getMessage());
        }
        writerThread = new Thread(this::writeLoop, "ServerMonitor-History");
        writerThread.setDaemon(true);
        writerThread.start();
    }

    private void load() throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 20L * 1024L * 1024L) {
            return;
        }
        // Keep only the newest maxRecords entries while reading. The 20 MiB
        // file cap alone would still allow many millions of tiny lines to
        // consume memory before the final trim.
        Deque<HistoryRecord> loaded = new ArrayDeque<>();
        long readCap = 20L * 1024L * 1024L;
        try (InputStream raw = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS);
             InputStream bounded = new BoundedInputStream(raw, readCap);
             BufferedReader reader = new BufferedReader(new InputStreamReader(bounded, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank() || line.length() > 131_072) {
                    continue;
                }
                try {
                    HistoryRecord record = gson.fromJson(line, HistoryRecord.class);
                    if (valid(record)) {
                        loaded.addLast(record);
                        while (loaded.size() > maxRecords) {
                            loaded.removeFirst();
                        }
                    }
                } catch (RuntimeException | StackOverflowError ignored) {
                    // Skip a corrupt line rather than losing the remaining file.
                }
            }
        }
        synchronized (lock) {
            records.clear();
            records.addAll(loaded);
        }
    }

    public void record(WebhookEvent event) {
        if (!running.get()) {
            return;
        }
        HistoryRecord record = new HistoryRecord(
                event.timestamp() == null ? System.currentTimeMillis() : event.timestamp().toEpochMilli(),
                event.eventType(),
                event.title(),
                event.severity().name(),
                event.route().key(),
                event.actor(),
                event.source(),
                event.category().name(),
                event.summary(),
                List.copyOf(event.fields())
        );
        synchronized (lock) {
            records.addLast(record);
            while (records.size() > maxRecords) {
                records.removeFirst();
            }
        }
        if (!writeQueue.offer(record)) {
            droppedWrites.incrementAndGet();
        }
    }

    public List<HistoryRecord> recent(int limit) {
        int amount = Math.max(1, Math.min(limit, 500));
        List<HistoryRecord> result = new ArrayList<>(amount);
        synchronized (lock) {
            var iterator = records.descendingIterator();
            while (iterator.hasNext() && result.size() < amount) {
                result.add(iterator.next());
            }
        }
        return result;
    }

    public int size() {
        synchronized (lock) {
            return records.size();
        }
    }

    public long written() {
        return written.get();
    }

    public long droppedWrites() {
        return droppedWrites.get();
    }

    private void writeLoop() {
        BufferedWriter writer = null;
        long writtenBytes = 0L;
        try {
            Files.createDirectories(directory);
            writer = openWriter();
            writtenBytes = Files.size(file);
            while (running.get() || !writeQueue.isEmpty()) {
                HistoryRecord record = writeQueue.poll(1, TimeUnit.SECONDS);
                if (record == null) {
                    if (writer != null) {
                        writer.flush();
                    }
                    continue;
                }
                if (writtenBytes > maxFileBytes) {
                    writer.flush();
                    writer.close();
                    if (rotate()) {
                        writer = openWriter();
                    } else {
                        // The old file could not be moved (for example a
                        // transient lock). Truncate rather than grow without
                        // bound; losing the old history is preferable to an
                        // unbounded log.
                        writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8,
                                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                                LinkOption.NOFOLLOW_LINKS);
                    }
                    writtenBytes = 0L;
                }
                String line = gson.toJson(record);
                writer.write(line);
                writer.newLine();
                writtenBytes += line.getBytes(StandardCharsets.UTF_8).length
                        + System.lineSeparator().getBytes(StandardCharsets.UTF_8).length;
                written.incrementAndGet();
                if (writeQueue.isEmpty()) {
                    writer.flush();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            logger.log(Level.WARNING, "ServerMonitor history writer stopped: " + e.getMessage());
        } finally {
            if (writer != null) {
                try {
                    writer.flush();
                    writer.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static boolean valid(HistoryRecord record) {
        if (record == null || record.eventType() == null || record.title() == null
                || record.severity() == null || record.route() == null
                || record.source() == null
                || record.category() == null || record.summary() == null
                || record.fields() == null) {
            return false;
        }
        if (record.eventType().length() > 64 || record.title().length() > 256
                || record.severity().length() > 16 || record.route().length() > 32
                || (record.actor() != null && record.actor().length() > 128)
                || record.source().length() > 256
                || record.category().length() > 32 || record.summary().length() > 2048
                || record.fields().size() > 25) {
            return false;
        }
        int fieldChars = 0;
        for (WebhookEvent.EmbedField field : record.fields()) {
            if (field == null || field.name() == null || field.value() == null
                    || field.name().length() > 256 || field.value().length() > 1024) {
                return false;
            }
            fieldChars += field.name().length() + field.value().length();
            if (fieldChars > 6_000) {
                return false;
            }
        }
        return true;
    }

    private BufferedWriter openWriter() throws IOException {
        return Files.newBufferedWriter(file, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND,
                LinkOption.NOFOLLOW_LINKS);
    }

    private boolean rotate() {
        try {
            Path old = directory.resolve("history.jsonl.1");
            Files.move(file, old, StandardCopyOption.REPLACE_EXISTING);
            return true;
        } catch (IOException e) {
            logger.log(Level.FINE, "Unable to rotate ServerMonitor history: " + e.getMessage());
            return false;
        }
    }

    public void stop(Duration timeout) {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        if (writerThread != null) {
            try {
                writerThread.join(Math.max(1000L, timeout.toMillis()));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static final class BoundedInputStream extends FilterInputStream {
        private final long limit;
        private long read;

        private BoundedInputStream(InputStream input, long limit) {
            super(input);
            this.limit = limit;
        }

        @Override
        public int read() throws IOException {
            if (read >= limit) {
                return -1;
            }
            int value = super.read();
            if (value >= 0) {
                read++;
            }
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            long remaining = limit - read;
            if (remaining <= 0L) {
                return -1;
            }
            int allowed = (int) Math.min(length, remaining);
            int value = super.read(buffer, offset, allowed);
            if (value > 0) {
                read += value;
            }
            return value;
        }
    }

    public record HistoryRecord(
            long timestampMillis,
            String eventType,
            String title,
            String severity,
            String route,
            String actor,
            String source,
            String category,
            String summary,
            List<WebhookEvent.EmbedField> fields
    ) {
        public Instant timestamp() {
            return Instant.ofEpochMilli(timestampMillis);
        }

        public String path() {
            if (fields == null) {
                return "";
            }
            for (WebhookEvent.EmbedField field : fields) {
                if (field == null) {
                    continue;
                }
                if ("Path".equalsIgnoreCase(field.name()) || "File".equalsIgnoreCase(field.name())) {
                    return field.value();
                }
            }
            return "";
        }
    }
}
