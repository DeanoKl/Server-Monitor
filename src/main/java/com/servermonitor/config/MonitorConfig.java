package com.servermonitor.config;

import com.servermonitor.discord.NotificationRoute;
import com.servermonitor.filesystem.FileCategory;
import com.servermonitor.filesystem.ChangeType;
import com.servermonitor.security.Severity;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Immutable snapshot of config.yml. A reload replaces the instance atomically;
 * workers never observe partially parsed settings.
 */
public record MonitorConfig(
        String serverName,
        Discord discord,
        Monitoring monitoring,
        Notifications notifications,
        Performance performance,
        Ignore ignore,
        Security security
) {
    public enum WorldFileMode {
        SUMMARY,
        INDIVIDUAL,
        CRITICAL_ONLY;

        public static WorldFileMode parse(String value) {
            if (value == null) {
                return SUMMARY;
            }
            try {
                return valueOf(value.trim().toUpperCase(java.util.Locale.ROOT));
            } catch (IllegalArgumentException ignored) {
                return SUMMARY;
            }
        }
    }

    public record Discord(
            boolean enabled,
            String webhookUrl,
            String securityWebhookUrl,
            String activityWebhookUrl,
            String filesystemWebhookUrl,
            String username,
            String avatarUrl,
            int connectTimeoutSeconds,
            int requestTimeoutSeconds,
            int maxRetries,
            long retryBaseDelayMs,
            long minSendIntervalMs,
            long batchWindowMs,
            int summarizeOverflowAt,
            int criticalQueueLimit,
            boolean spoolFailed,
            int maxSpoolFiles,
            int spoolReplayIntervalSeconds,
            boolean notifyStartup,
            boolean notifyShutdown,
            Colors colors
    ) {
        public String urlFor(NotificationRoute route) {
            String url = switch (route) {
                case SECURITY -> securityWebhookUrl;
                case ACTIVITY -> activityWebhookUrl;
                case FILESYSTEM -> filesystemWebhookUrl;
                case DEFAULT -> webhookUrl;
            };
            if ((url == null || url.isBlank()) && route != NotificationRoute.DEFAULT) {
                url = webhookUrl;
            }
            return url;
        }
    }

    public record Monitoring(
            boolean serverFiles,
            boolean pluginFiles,
            boolean worldFiles,
            boolean configurationFiles,
            boolean playerData,
            boolean serverActivity,
            boolean initializeBaseline,
            boolean persistBaseline,
            int baselineSaveIntervalSeconds,
            int reconciliationSeconds,
            int activitySummaryIntervalSeconds
    ) {
    }

    public record Notifications(
            boolean fileCreated,
            boolean fileModified,
            boolean fileDeleted,
            boolean fileRenamed,
            boolean directoryChanges,
            boolean playerActivity,
            boolean pluginChanges,
            boolean securityEvents,
            WorldFileMode worldFilesMode,
            int worldSummaryIntervalSeconds,
            Activity activity
    ) {
        public boolean enabledFor(ChangeType type) {
            if (type.isDirectoryType()) {
                return directoryChanges;
            }
            return switch (type) {
                case FILE_CREATED -> fileCreated;
                case FILE_MODIFIED -> fileModified;
                case FILE_DELETED -> fileDeleted;
                case FILE_RENAMED -> fileRenamed;
                default -> false;
            };
        }
    }

    public record Activity(
            boolean playerJoinQuit,
            boolean playerDeath,
            boolean blockPlaceBreak,
            boolean containerInteractions,
            boolean entitySpawn,
            boolean entityDeath,
            WorldFileMode entitySpawnMode,
            WorldFileMode entityDeathMode,
            boolean worldLoadUnload,
            boolean worldChanges,
            boolean pluginEnableDisable,
            boolean gamemodeChange,
            boolean inventoryModifications,
            boolean sensitiveCommands,
            boolean whitelistChanges,
            boolean includePlayerIp
    ) {
    }

    public record Performance(
            int debounceMs,
            int batchSize,
            int queueLimit,
            boolean hashLargeFiles,
            long maxHashSizeBytes,
            boolean hashWorldFiles,
            int maxFiles,
            int maxPendingPaths,
            int renameGraceMs,
            int httpThreads
    ) {
        public boolean shouldHash(long size, FileCategory category, boolean criticalFile) {
            if (size < 0) {
                return false;
            }
            if (category.isWorldLike() && !hashWorldFiles && !criticalFile) {
                return false;
            }
            if (size <= maxHashSizeBytes) {
                return true;
            }
            // Large-file hashing is opt-in and has a hard safety cap to protect
            // the server's disk and the monitor's worker threads.
            return hashLargeFiles && size <= 512L * 1024L * 1024L;
        }
    }

    public record Ignore(List<String> paths, Set<String> extensions) {
    }

    public record Security(
            boolean monitorOps,
            boolean monitorBans,
            boolean monitorWhitelist,
            boolean monitorServerProperties,
            boolean monitorPluginJars,
            boolean monitorPermissions,
            boolean monitorCriticalFiles,
            Map<String, Severity> severities,
            Set<String> criticalFiles
    ) {
        public Severity severity(String key, Severity fallback) {
            return severities.getOrDefault(key, fallback);
        }
    }

    public record Colors(int created, int modified, int deleted, int renamed, int security, int activity) {
        public int forFileChange(ChangeType type) {
            return switch (type) {
                case FILE_CREATED, DIRECTORY_CREATED -> created;
                case FILE_MODIFIED -> modified;
                case FILE_DELETED, DIRECTORY_DELETED -> deleted;
                case FILE_RENAMED, DIRECTORY_RENAMED -> renamed;
            };
        }
    }

    public boolean categoryEnabled(FileCategory category) {
        return switch (category) {
            case SERVER, OTHER, LOG, CACHE -> monitoring.serverFiles();
            case CONFIGURATION -> monitoring.configurationFiles();
            // Security files are controlled by notifications.security-events
            // and the individual security.monitor-* toggles, not by the
            // ordinary configuration-file noise switch.
            case SECURITY -> true;
            case PLUGIN, PLUGIN_DATA -> monitoring.pluginFiles();
            case WORLD -> monitoring.worldFiles();
            case PLAYER_DATA -> monitoring.playerData();
        };
    }
}
