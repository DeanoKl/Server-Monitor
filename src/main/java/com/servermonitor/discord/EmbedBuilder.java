package com.servermonitor.discord;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.servermonitor.config.ConfigManager;
import com.servermonitor.config.MonitorConfig;
import com.servermonitor.filesystem.ChangeType;
import com.servermonitor.security.Severity;

import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Builds Discord webhook payloads. Discord limits are enforced here rather
 * than relying on the API to reject an oversized request.
 */
public final class EmbedBuilder {
    private static final int MAX_EMBEDS_PER_REQUEST = 10;
    private static final int MAX_TITLE = 256;
    private static final int MAX_DESCRIPTION = 4096;
    private static final int MAX_FIELDS = 25;
    private static final int MAX_FIELD_NAME = 256;
    private static final int MAX_FIELD_VALUE = 1024;
    private static final int MAX_FOOTER = 2048;
    private static final int MAX_TOTAL_MESSAGE_CHARS = 5600;

    private final Gson gson;
    private final ConfigManager configManager;

    public EmbedBuilder(Gson gson, ConfigManager configManager) {
        this.gson = gson;
        this.configManager = configManager;
    }

    public String payload(List<WebhookEvent> events) {
        MonitorConfig config = configManager.config();
        JsonObject root = new JsonObject();
        if (!config.discord().username().isBlank()) {
            root.addProperty("username", truncate(config.discord().username(), 80));
        }
        if (!config.discord().avatarUrl().isBlank()) {
            root.addProperty("avatar_url", config.discord().avatarUrl());
        }
        JsonObject allowed = new JsonObject();
        allowed.add("parse", new JsonArray());
        root.add("allowed_mentions", allowed);

        JsonArray embeds = new JsonArray();
        int count = Math.min(events.size(), MAX_EMBEDS_PER_REQUEST);
        // Discord counts title, description, field names/values and footer
        // against a 6000-character budget for the whole message. Keep a
        // safety margin and give every embed an equal share of it.
        int budget = Math.max(280, MAX_TOTAL_MESSAGE_CHARS / Math.max(1, count));
        for (int i = 0; i < count; i++) {
            embeds.add(embed(events.get(i), config, budget));
        }
        root.add("embeds", embeds);
        return gson.toJson(root);
    }

    public String payload(WebhookEvent event) {
        return payload(List.of(event));
    }

    private JsonObject embed(WebhookEvent event, MonitorConfig config, int budget) {
        int limit = Math.max(220, budget);
        JsonObject embed = new JsonObject();
        String title = truncate(event.title(), MAX_TITLE);
        embed.addProperty("title", title);
        embed.addProperty("color", color(event, config));
        embed.addProperty("timestamp", DateTimeFormatter.ISO_INSTANT.format(
                event.timestamp() == null ? Instant.now() : event.timestamp()));
        int used = title.length();

        String footerText = event.footer();
        if (footerText == null || footerText.isBlank()) {
            footerText = config.serverName() + " • ServerMonitor";
        }
        // Reserve room for fields and the description; a long server name
        // must not consume the entire per-embed allowance.
        int footerRoom = Math.max(0, Math.min(MAX_FOOTER, limit - used - 80));
        footerText = truncate(footerText, footerRoom);
        if (!footerText.isBlank()) {
            JsonObject footerObject = new JsonObject();
            footerObject.addProperty("text", footerText);
            embed.add("footer", footerObject);
            used += footerText.length();
        }

        List<WebhookEvent.EmbedField> fields = event.fields();
        int fieldCount = Math.min(fields.size(), fields.size() > MAX_FIELDS ? MAX_FIELDS - 1 : MAX_FIELDS);
        JsonArray jsonFields = new JsonArray();
        for (int i = 0; i < fieldCount; i++) {
            WebhookEvent.EmbedField field = fields.get(i);
            String name = truncate(field.name(), MAX_FIELD_NAME);
            String value = truncate(field.value(), MAX_FIELD_VALUE);
            int cost = name.length() + Math.max(1, value.length());
            if (used + cost + 40 > limit) {
                break;
            }
            JsonObject json = new JsonObject();
            json.addProperty("name", name);
            json.addProperty("value", value.isBlank() ? "—" : value);
            json.addProperty("inline", field.inline());
            jsonFields.add(json);
            used += cost;
        }
        if (jsonFields.size() < fields.size() && jsonFields.size() < MAX_FIELDS) {
            String omitted = (fields.size() - jsonFields.size())
                    + " field(s) omitted to respect Discord embed limits.";
            int cost = "Additional details".length() + omitted.length();
            if (used + cost + 40 <= limit) {
                JsonObject more = new JsonObject();
                more.addProperty("name", "Additional details");
                more.addProperty("value", omitted);
                more.addProperty("inline", false);
                jsonFields.add(more);
                used += cost;
            }
        }
        embed.add("fields", jsonFields);

        String description = event.summary();
        if (description != null && !description.isBlank()) {
            int available = Math.max(0, limit - used - 40);
            if (available > 20) {
                description = truncate(description, Math.min(MAX_DESCRIPTION, available));
                if (!description.isBlank()) {
                    embed.addProperty("description", description);
                }
            }
        }
        return embed;
    }

    private static int color(WebhookEvent event, MonitorConfig config) {
        MonitorConfig.Colors colors = config.discord().colors();
        if (event.route() == NotificationRoute.ACTIVITY) {
            return colors.activity();
        }
        if (event.route() == NotificationRoute.SECURITY
                || event.severity() == Severity.HIGH || event.severity() == Severity.CRITICAL) {
            return colors.security();
        }
        String type = event.eventType().toUpperCase(Locale.ROOT);
        if (type.contains("CREATED")) {
            return colors.created();
        }
        if (type.contains("MODIFIED") || type.contains("SUMMARY")) {
            return colors.modified();
        }
        if (type.contains("DELETED")) {
            return colors.deleted();
        }
        if (type.contains("RENAMED")) {
            return colors.renamed();
        }
        return colors.modified();
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return "";
        }
        String text = value.strip();
        if (text.length() <= max) {
            return text;
        }
        if (max <= 3) {
            return text.substring(0, Math.max(0, max));
        }
        return text.substring(0, max - 3) + "...";
    }

    /**
     * Builds a compact summary for a burst of filesystem or activity events.
     * Sample paths are included, while counts preserve the full magnitude.
     */
    public WebhookEvent summarize(List<WebhookEvent> events, NotificationRoute route) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        List<String> samples = new ArrayList<>();
        Severity highest = Severity.INFO;
        for (WebhookEvent event : events) {
            counts.merge(event.eventType(), 1, Integer::sum);
            if (event.severity().ordinal() > highest.ordinal()) {
                highest = event.severity();
            }
            if (samples.size() < 12) {
                String path = firstPath(event);
                if (path != null && !path.isBlank() && !samples.contains(path)) {
                    samples.add(path);
                }
            }
        }
        StringBuilder countsText = new StringBuilder();
        counts.forEach((key, value) -> countsText.append(key).append(": ").append(value).append('\n'));
        StringBuilder sampleText = new StringBuilder();
        for (String sample : samples) {
            sampleText.append("• ").append(sample).append('\n');
        }
        if (events.size() > samples.size()) {
            sampleText.append("… and ").append(events.size() - samples.size()).append(" more");
        }
        boolean activity = route == NotificationRoute.ACTIVITY;
        boolean security = route == NotificationRoute.SECURITY;
        String label = activity ? "Activity" : security ? "Security" : "Filesystem";
        String eventType = activity ? "ACTIVITY_SUMMARY"
                : security ? "SECURITY_SUMMARY" : "FILESYSTEM_SUMMARY";
        String source = activity ? "Bukkit activity listener"
                : security ? "Security monitor" : "Filesystem watcher";
        WebhookEvent.Builder builder = WebhookEvent.builder()
                .eventType(eventType)
                .title(label + " summary — " + events.size() + " events")
                .timestamp(Instant.now())
                .severity(highest)
                .route(route)
                .source(source)
                .actor(null)
                .field("Counts", countsText.toString().strip(), false)
                .field("Sample paths", sampleText.toString().strip(), false)
                .field("Actor", activity
                        ? "Not attributed — summaries do not identify which player caused each event."
                        : "Not attributed — native filesystem notifications do not identify the actor", false)
                .footer(configManager.config().serverName() + " • summarized batch")
                .summary(events.size() + " " + label.toLowerCase(Locale.ROOT)
                        + " events were summarized to protect the Discord webhook.");
        return builder.build();
    }

    private static String firstPath(WebhookEvent event) {
        for (WebhookEvent.EmbedField field : event.fields()) {
            if (field.name().equalsIgnoreCase("Path") || field.name().equalsIgnoreCase("File")
                    || field.name().equalsIgnoreCase("Details")) {
                return field.value();
            }
        }
        return null;
    }
}
