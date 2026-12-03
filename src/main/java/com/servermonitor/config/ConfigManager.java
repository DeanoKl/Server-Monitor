package com.servermonitor.config;

import com.servermonitor.discord.NotificationRoute;
import com.servermonitor.filesystem.FileCategory;
import com.servermonitor.filesystem.PathFilter;
import com.servermonitor.security.Severity;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Loads, validates, and persists config.yml. The typed {@link MonitorConfig}
 * is immutable so asynchronous workers can safely keep a reference across a
 * reload.
 */
public final class ConfigManager {
    private static final String PLACEHOLDER_URL = "YOUR_WEBHOOK_URL";

    private final JavaPlugin plugin;
    private final Object saveLock = new Object();
    private volatile MonitorConfig config;

    public ConfigManager(JavaPlugin plugin) {
        this.plugin = plugin;
    }

    public void load() {
        plugin.saveDefaultConfig();
        plugin.reloadConfig();
        FileConfiguration yaml = plugin.getConfig();
        this.config = parse(yaml);
    }

    public MonitorConfig config() {
        return config;
    }

    /**
     * Adds a normalized path prefix to ignore.paths and saves config.yml.
     * Intended to be called from an asynchronous command worker.
     */
    public void addIgnoredPath(String relativePath) {
        String normalized = PathFilter.normalizeRelativePattern(relativePath);
        if (normalized.isBlank()) {
            throw new IllegalArgumentException("Path must not be empty");
        }
        synchronized (saveLock) {
            FileConfiguration yaml = plugin.getConfig();
            List<String> paths = new ArrayList<>(yaml.getStringList("ignore.paths"));
            boolean exists = paths.stream()
                    .map(PathFilter::normalizeRelativePattern)
                    .anyMatch(normalized::equals);
            if (!exists) {
                paths.add(normalized);
                yaml.set("ignore.paths", paths);
                plugin.saveConfig();
                this.config = parse(yaml);
            }
        }
    }

    public PathFilter createPathFilter(Path root) {
        MonitorConfig snapshot = config;
        return new PathFilter(root, snapshot.ignore().paths(), snapshot.ignore().extensions());
    }

    public String urlFor(NotificationRoute route) {
        String url = config.discord().urlFor(route);
        if (url == null || url.isBlank() || url.equalsIgnoreCase(PLACEHOLDER_URL)) {
            return null;
        }
        return url.trim();
    }

    public boolean hasAnyWebhook() {
        for (NotificationRoute route : NotificationRoute.values()) {
            if (urlFor(route) != null) {
                return true;
            }
        }
        return false;
    }

    private MonitorConfig parse(FileConfiguration yaml) {
        String serverName = text(yaml, "server-name", "Survival Server");
        MonitorConfig.Discord discord = parseDiscord(yaml.getConfigurationSection("discord"));
        MonitorConfig.Monitoring monitoring = parseMonitoring(yaml.getConfigurationSection("monitoring"));
        MonitorConfig.Notifications notifications = parseNotifications(yaml.getConfigurationSection("notifications"));
        MonitorConfig.Performance performance = parsePerformance(yaml.getConfigurationSection("performance"));
        MonitorConfig.Ignore ignore = parseIgnore(yaml.getConfigurationSection("ignore"));
        MonitorConfig.Security security = parseSecurity(yaml.getConfigurationSection("security"));
        return new MonitorConfig(serverName, discord, monitoring, notifications, performance, ignore, security);
    }

    private MonitorConfig.Discord parseDiscord(ConfigurationSection section) {
        if (section == null) {
            section = empty();
        }
        MonitorConfig.Colors colors = new MonitorConfig.Colors(
                color(text(section, "colors.created", "#57F287"), 0x57F287),
                color(text(section, "colors.modified", "#FAA61A"), 0xFAA61A),
                color(text(section, "colors.deleted", "#ED4245"), 0xED4245),
                color(text(section, "colors.renamed", "#5865F2"), 0x5865F2),
                color(text(section, "colors.security", "#9B59B6"), 0x9B59B6),
                color(text(section, "colors.activity", "#00A8FC"), 0x00A8FC)
        );
        return new MonitorConfig.Discord(
                bool(section, "enabled", true),
                text(section, "webhook-url", PLACEHOLDER_URL),
                text(section, "security-webhook-url", ""),
                text(section, "activity-webhook-url", ""),
                text(section, "filesystem-webhook-url", ""),
                text(section, "username", "ServerMonitor"),
                text(section, "avatar-url", ""),
                clamp(intValue(section, "connect-timeout-seconds", 10), 1, 120),
                clamp(intValue(section, "request-timeout-seconds", 20), 1, 180),
                clamp(intValue(section, "max-retries", 3), 0, 10),
                clamp(longValue(section, "retry-base-delay-ms", 1000L), 100L, 60_000L),
                clamp(longValue(section, "min-send-interval-ms", 400L), 0L, 10_000L),
                clamp(longValue(section, "batch-window-ms", 3000L), 250L, 60_000L),
                clamp(intValue(section, "summarize-overflow-at", 100), 10, 10_000),
                clamp(intValue(section, "critical-queue-limit", 500), 10, 10_000),
                bool(section, "spool-failed", true),
                clamp(intValue(section, "max-spool-files", 5000), 0, 10_000),
                clamp(intValue(section, "spool-replay-interval-seconds", 30), 5, 3600),
                bool(section, "notify-startup", true),
                bool(section, "notify-shutdown", true),
                colors
        );
    }

    private MonitorConfig.Monitoring parseMonitoring(ConfigurationSection section) {
        if (section == null) {
            section = empty();
        }
        return new MonitorConfig.Monitoring(
                bool(section, "server-files", true),
                bool(section, "plugin-files", true),
                bool(section, "world-files", true),
                bool(section, "configuration-files", true),
                bool(section, "player-data", true),
                bool(section, "server-activity", true),
                bool(section, "initialize-baseline", true),
                bool(section, "persist-baseline", true),
                clamp(intValue(section, "baseline-save-interval-seconds", 300), 30, 86_400),
                clamp(intValue(section, "reconciliation-seconds", 300), 0, 86_400),
                clamp(intValue(section, "activity-summary-interval-seconds", 30), 5, 3600)
        );
    }

    private MonitorConfig.Notifications parseNotifications(ConfigurationSection section) {
        if (section == null) {
            section = empty();
        }
        ConfigurationSection activity = section.getConfigurationSection("activity");
        if (activity == null) {
            activity = empty();
        }
        MonitorConfig.Activity activitySettings = new MonitorConfig.Activity(
                bool(activity, "player-join-quit", true),
                bool(activity, "player-death", true),
                bool(activity, "block-place-break", true),
                bool(activity, "container-interactions", true),
                bool(activity, "entity-spawn", true),
                bool(activity, "entity-death", true),
                MonitorConfig.WorldFileMode.parse(text(activity, "entity-spawn-mode", "SUMMARY")),
                MonitorConfig.WorldFileMode.parse(text(activity, "entity-death-mode", "SUMMARY")),
                bool(activity, "world-load-unload", true),
                bool(activity, "world-changes", true),
                bool(activity, "plugin-enable-disable", true),
                bool(activity, "gamemode-change", true),
                bool(activity, "inventory-modifications", true),
                bool(activity, "sensitive-commands", true),
                bool(activity, "whitelist-changes", true),
                bool(activity, "include-player-ip", false)
        );
        return new MonitorConfig.Notifications(
                bool(section, "file-created", true),
                bool(section, "file-modified", true),
                bool(section, "file-deleted", true),
                bool(section, "file-renamed", true),
                bool(section, "directory-changes", true),
                bool(section, "player-activity", true),
                bool(section, "plugin-changes", true),
                bool(section, "security-events", true),
                MonitorConfig.WorldFileMode.parse(text(section, "world-files-mode", "SUMMARY")),
                clamp(intValue(section, "world-summary-interval-seconds", 20), 5, 3600),
                activitySettings
        );
    }

    private MonitorConfig.Performance parsePerformance(ConfigurationSection section) {
        if (section == null) {
            section = empty();
        }
        long maxHashMb = clamp(longValue(section, "max-hash-size-mb", 50L), 1L, 512L);
        return new MonitorConfig.Performance(
                clamp(intValue(section, "debounce-ms", 1000), 100, 60_000),
                clamp(intValue(section, "batch-size", 8), 1, 10),
                clamp(intValue(section, "queue-limit", 10_000), 100, 200_000),
                bool(section, "hash-large-files", false),
                maxHashMb * 1024L * 1024L,
                bool(section, "hash-world-files", false),
                clamp(intValue(section, "max-files", 250_000), 1000, 1_000_000),
                clamp(intValue(section, "max-pending-paths", 200_000), 1000, 2_000_000),
                clamp(intValue(section, "rename-grace-ms", 2500), 0, 30_000),
                clamp(intValue(section, "http-threads", 2), 1, 8)
        );
    }

    private MonitorConfig.Ignore parseIgnore(ConfigurationSection section) {
        if (section == null) {
            section = empty();
        }
        List<String> paths = section.getStringList("paths").stream()
                .map(PathFilter::normalizeRelativePattern)
                .filter(value -> !value.isBlank())
                .distinct()
                .toList();
        Set<String> extensions = new LinkedHashSet<>();
        for (String extension : section.getStringList("extensions")) {
            if (extension == null || extension.isBlank()) {
                continue;
            }
            String normalized = extension.trim().toLowerCase(Locale.ROOT);
            if (!normalized.startsWith(".")) {
                normalized = "." + normalized;
            }
            extensions.add(normalized);
        }
        return new MonitorConfig.Ignore(paths, Set.copyOf(extensions));
    }

    private MonitorConfig.Security parseSecurity(ConfigurationSection section) {
        if (section == null) {
            section = empty();
        }
        Map<String, Severity> severities = new LinkedHashMap<>();
        ConfigurationSection severitySection = section.getConfigurationSection("severity");
        if (severitySection != null) {
            for (String key : severitySection.getKeys(false)) {
                Severity parsed = Severity.parse(severitySection.getString(key), null);
                if (parsed != null) {
                    severities.put(key.toLowerCase(Locale.ROOT), parsed);
                }
            }
        }
        Set<String> criticalFiles = new LinkedHashSet<>();
        for (String value : section.getStringList("critical-files")) {
            if (value != null && !value.isBlank()) {
                String normalized = normalizeCritical(value);
                if (!normalized.isBlank()) {
                    criticalFiles.add(normalized);
                }
            }
        }
        if (criticalFiles.isEmpty() && !section.contains("critical-files")) {
            criticalFiles.addAll(List.of(
                    "ops.json", "whitelist.json", "banned-players.json", "banned-ips.json",
                    "server.properties", "bukkit.yml", "spigot.yml", "permissions.yml",
                    "commands.yml", "help.yml", "eula.txt", "config/paper-global.yml",
                    "config/paper-world-defaults.yml"
            ));
        }
        return new MonitorConfig.Security(
                bool(section, "monitor-ops", true),
                bool(section, "monitor-bans", true),
                bool(section, "monitor-whitelist", true),
                bool(section, "monitor-server-properties", true),
                bool(section, "monitor-plugin-jars", true),
                bool(section, "monitor-permissions", true),
                bool(section, "monitor-critical-files", true),
                Map.copyOf(severities),
                Set.copyOf(criticalFiles)
        );
    }

    private static String normalizeCritical(String value) {
        return PathFilter.normalizeRelativePattern(value).toLowerCase(Locale.ROOT);
    }

    private static ConfigurationSection empty() {
        return new org.bukkit.configuration.MemoryConfiguration();
    }

    private static String text(ConfigurationSection section, String key, String fallback) {
        String value = section.getString(key);
        return value == null ? fallback : value.trim();
    }

    private static boolean bool(ConfigurationSection section, String key, boolean fallback) {
        return section.getBoolean(key, fallback);
    }

    private static int intValue(ConfigurationSection section, String key, int fallback) {
        return section.getInt(key, fallback);
    }

    private static long longValue(ConfigurationSection section, String key, long fallback) {
        return section.getLong(key, fallback);
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static long clamp(long value, long min, long max) {
        return Math.max(min, Math.min(max, value));
    }

    private static int color(String value, int fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        String text = value.trim();
        try {
            if (text.startsWith("#")) {
                return Integer.parseInt(text.substring(1), 16) & 0xFFFFFF;
            }
            if (text.startsWith("0x") || text.startsWith("0X")) {
                return Integer.parseInt(text.substring(2), 16) & 0xFFFFFF;
            }
            return Integer.parseInt(text) & 0xFFFFFF;
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }
}
