package com.servermonitor.history;

import com.google.gson.Gson;
import com.servermonitor.discord.NotificationRoute;
import com.servermonitor.discord.WebhookEvent;
import com.servermonitor.filesystem.FileCategory;
import com.servermonitor.security.Severity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HistoryStoreTest {
    @TempDir
    Path root;

    @Test
    void persistsAndReloadsRecentRecords() {
        Gson gson = new Gson();
        HistoryStore store = new HistoryStore(root, 10, 1024 * 1024, gson, Logger.getLogger("test"));
        store.start();
        WebhookEvent event = WebhookEvent.builder()
                .eventType("FILE_CREATED")
                .title("File created — test.txt")
                .timestamp(Instant.now())
                .severity(Severity.INFO)
                .route(NotificationRoute.FILESYSTEM)
                .category(FileCategory.SERVER)
                .actor(null)
                .source("test")
                .field("Path", "test.txt", false)
                .build();
        store.record(event);
        store.stop(Duration.ofSeconds(5));
        assertEquals(1, store.written());

        HistoryStore reloaded = new HistoryStore(root, 10, 1024 * 1024, gson, Logger.getLogger("test"));
        reloaded.start();
        List<HistoryStore.HistoryRecord> records = reloaded.recent(10);
        assertEquals(1, records.size());
        assertEquals("test.txt", records.get(0).path());
        assertEquals("FILE_CREATED", records.get(0).eventType());
        reloaded.stop(Duration.ofSeconds(5));
    }

    @Test
    void boundsInMemoryHistory() {
        HistoryStore store = new HistoryStore(root, 100, 1024 * 1024, new Gson(), Logger.getLogger("test"));
        store.start();
        for (int i = 0; i < 150; i++) {
            store.record(WebhookEvent.builder()
                    .eventType("FILE_MODIFIED")
                    .title("File modified — " + i)
                    .timestamp(Instant.now())
                    .severity(Severity.INFO)
                    .route(NotificationRoute.FILESYSTEM)
                    .category(FileCategory.SERVER)
                    .source("test")
                    .build());
        }
        assertEquals(100, store.size());
        assertTrue(store.recent(100).get(0).title().endsWith("149"));
        store.stop(Duration.ofSeconds(5));
    }
}
