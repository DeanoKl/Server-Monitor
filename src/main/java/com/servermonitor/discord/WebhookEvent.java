package com.servermonitor.discord;

import com.servermonitor.filesystem.FileCategory;
import com.servermonitor.security.Severity;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable, Discord-ready representation of a monitored event. Event creation
 * is deliberately cheap so Bukkit listeners can publish without performing I/O
 * on the server thread.
 */
public final class WebhookEvent {
    private static final int MAX_EVENT_TYPE = 64;
    private static final int MAX_TITLE = 256;
    private static final int MAX_ACTOR = 128;
    private static final int MAX_SOURCE = 256;
    private static final int MAX_FOOTER = 512;
    private static final int MAX_FIELD_NAME = 256;
    private static final int MAX_FIELD_VALUE = 1024;
    private static final int MAX_FIELDS = 25;
    private static final int MAX_TOTAL_FIELD_CHARS = 5_000;
    private static final int MAX_SUMMARY = 2048;

    public record EmbedField(String name, String value, boolean inline) {
        public EmbedField {
            name = name == null ? "" : name;
            value = value == null ? "" : value;
        }
    }

    private final String eventType;
    private final String title;
    private final Instant timestamp;
    private final Severity severity;
    private final NotificationRoute route;
    private final String actor;
    private final String source;
    private final FileCategory category;
    private final List<EmbedField> fields;
    private final String footer;
    private final boolean critical;
    private final String dedupeKey;
    private final String summary;

    private WebhookEvent(Builder builder) {
        this.eventType = limit(Objects.requireNonNullElse(builder.eventType, "EVENT"), MAX_EVENT_TYPE);
        this.title = limit(Objects.requireNonNullElse(builder.title, this.eventType.replace('_', ' ')), MAX_TITLE);
        this.timestamp = Objects.requireNonNullElseGet(builder.timestamp, Instant::now);
        this.severity = Objects.requireNonNullElse(builder.severity, Severity.INFO);
        this.route = Objects.requireNonNullElse(builder.route, NotificationRoute.DEFAULT);
        this.actor = limit(builder.actor, MAX_ACTOR);
        this.source = limit(Objects.requireNonNullElse(builder.source, "Server"), MAX_SOURCE);
        this.category = Objects.requireNonNullElse(builder.category, FileCategory.OTHER);
        this.fields = Collections.unmodifiableList(new ArrayList<>(builder.fields.values()));
        this.footer = limit(builder.footer, MAX_FOOTER);
        this.critical = builder.critical;
        this.dedupeKey = compactKey(builder.dedupeKey);
        this.summary = limit(builder.summary, MAX_SUMMARY);
    }

    public String eventType() {
        return eventType;
    }

    public String title() {
        return title;
    }

    public Instant timestamp() {
        return timestamp;
    }

    public Severity severity() {
        return severity;
    }

    public NotificationRoute route() {
        return route;
    }

    public String actor() {
        return actor;
    }

    public String source() {
        return source;
    }

    public FileCategory category() {
        return category;
    }

    public List<EmbedField> fields() {
        return fields;
    }

    public String footer() {
        return footer;
    }

    public boolean critical() {
        return critical;
    }

    public String dedupeKey() {
        return dedupeKey;
    }

    public String summary() {
        if (summary != null) {
            return summary;
        }
        StringBuilder builder = new StringBuilder(eventType);
        if (actor != null && !actor.isBlank()) {
            builder.append(" | ").append(actor);
        }
        for (EmbedField field : fields) {
            String name = field.name();
            if (name.equalsIgnoreCase("Path") || name.equalsIgnoreCase("File")
                    || name.equalsIgnoreCase("Event") || name.equalsIgnoreCase("Details")) {
                builder.append(" | ").append(field.value());
            }
        }
        return limit(builder.toString(), MAX_SUMMARY);
    }

    private static String limit(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    private static String compactKey(String value) {
        if (value == null || value.length() <= 256) {
            return value;
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return value.substring(0, 200) + ":" + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            return value.substring(0, 200) + ":" + value.hashCode() + ":" + value.length();
        }
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private String eventType;
        private String title;
        private Instant timestamp;
        private Severity severity;
        private NotificationRoute route;
        private String actor;
        private String source;
        private FileCategory category;
        private final Map<String, EmbedField> fields = new LinkedHashMap<>();
        private int fieldChars;
        private String footer;
        private boolean critical;
        private String dedupeKey;
        private String summary;

        public Builder eventType(String eventType) {
            this.eventType = eventType;
            return this;
        }

        public Builder title(String title) {
            this.title = title;
            return this;
        }

        public Builder timestamp(Instant timestamp) {
            this.timestamp = timestamp;
            return this;
        }

        public Builder severity(Severity severity) {
            this.severity = severity;
            return this;
        }

        public Builder route(NotificationRoute route) {
            this.route = route;
            return this;
        }

        public Builder actor(String actor) {
            this.actor = actor;
            return this;
        }

        public Builder source(String source) {
            this.source = source;
            return this;
        }

        public Builder category(FileCategory category) {
            this.category = category;
            return this;
        }

        public Builder field(String name, Object value, boolean inline) {
            if (name == null || name.isBlank()) {
                return this;
            }
            String safeName = limit(name, MAX_FIELD_NAME);
            EmbedField previous = this.fields.get(safeName);
            if (previous == null && this.fields.size() >= MAX_FIELDS) {
                return this;
            }
            int remaining = MAX_TOTAL_FIELD_CHARS - this.fieldChars;
            if (previous != null) {
                remaining += previous.name().length() + previous.value().length();
            }
            if (remaining <= safeName.length()) {
                return this;
            }
            String text = value == null ? "" : String.valueOf(value);
            text = limit(text, Math.min(MAX_FIELD_VALUE, remaining - safeName.length()));
            EmbedField field = new EmbedField(safeName, text, inline);
            this.fields.put(safeName, field);
            if (previous != null) {
                this.fieldChars -= previous.name().length() + previous.value().length();
            }
            this.fieldChars += field.name().length() + field.value().length();
            return this;
        }

        public Builder field(String name, Object value) {
            return field(name, value, false);
        }

        public Builder footer(String footer) {
            this.footer = footer;
            return this;
        }

        public Builder critical(boolean critical) {
            this.critical = critical;
            return this;
        }

        public Builder dedupeKey(String dedupeKey) {
            this.dedupeKey = dedupeKey;
            return this;
        }

        public Builder summary(String summary) {
            this.summary = summary;
            return this;
        }

        public WebhookEvent build() {
            return new WebhookEvent(this);
        }
    }
}
