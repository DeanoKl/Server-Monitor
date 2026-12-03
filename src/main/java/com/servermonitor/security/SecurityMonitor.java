package com.servermonitor.security;

import com.servermonitor.config.ConfigManager;
import com.servermonitor.config.MonitorConfig;
import com.servermonitor.discord.NotificationRoute;
import com.servermonitor.discord.WebhookEvent;
import com.servermonitor.filesystem.ChangeType;
import com.servermonitor.filesystem.FileCategorizer;
import com.servermonitor.filesystem.FileCategory;
import com.servermonitor.filesystem.FileChangeEvent;
import com.servermonitor.plugin.PluginMetadataResolver;
import com.servermonitor.util.FormatUtil;

import java.nio.file.Path;
import java.util.Locale;
import java.util.logging.Logger;

/**
 * Classifies filesystem changes for security relevance. It never guesses an
 * actor: native filesystem notifications do not carry reliable player or
 * plugin attribution.
 */
public final class SecurityMonitor {
    private final ConfigManager configManager;
    private final FileCategorizer categorizer;
    private final PluginMetadataResolver pluginResolver;
    private final Logger logger;

    public SecurityMonitor(ConfigManager configManager, FileCategorizer categorizer,
                           PluginMetadataResolver pluginResolver, Logger logger) {
        this.configManager = configManager;
        this.categorizer = categorizer;
        this.pluginResolver = pluginResolver;
        this.logger = logger;
    }

    public Assessment assess(FileChangeEvent event) {
        MonitorConfig config = configManager.config();
        MonitorConfig.Security security = config.security();
        String relative = categorizer.relative(event.path());
        String lower = relative.toLowerCase(Locale.ROOT);
        String oldRelative = event.oldPath() == null ? null : categorizer.relative(event.oldPath());
        String oldLower = oldRelative == null ? null : oldRelative.toLowerCase(Locale.ROOT);
        FileCategory oldCategory = event.oldPath() == null ? null : categorizer.categoryOf(event.oldPath());
        Severity severity = event.type().isDeletion() ? Severity.WARNING : Severity.INFO;
        boolean securityRelated = false;
        boolean suspicious = false;
        String reason = null;
        String pluginName = null;
        String pluginVersion = null;
        String ownerPlugin = null;

        // A disabled dedicated monitor wins over a generic critical-file rule.
        // Otherwise removing e.g. server.properties from the individual toggle
        // would still produce a CRITICAL/HIGH alert through critical-files.
        if (suppressedByDisabledMonitor(event)) {
            return new Assessment(false, false, severity, NotificationRoute.FILESYSTEM,
                    null, null, null, null);
        }

        if (security.monitorOps() && (lower.equals("ops.json") || "ops.json".equals(oldLower))) {
            securityRelated = true;
            severity = max(severity, security.severity("ops-change", Severity.CRITICAL));
            reason = "Operator list changed (ops.json).";
        }
        if (security.monitorWhitelist() && (lower.equals("whitelist.json") || "whitelist.json".equals(oldLower))) {
            securityRelated = true;
            severity = max(severity, security.severity("whitelist-change", Severity.HIGH));
            reason = "Whitelist changed (whitelist.json).";
        }
        if (security.monitorBans() && (lower.equals("banned-players.json") || lower.equals("banned-ips.json")
                || "banned-players.json".equals(oldLower) || "banned-ips.json".equals(oldLower))) {
            securityRelated = true;
            severity = max(severity, security.severity("bans-change", Severity.HIGH));
            reason = "Ban list changed (" + event.fileName() + ").";
        }
        if (security.monitorServerProperties() && (lower.equals("server.properties") || "server.properties".equals(oldLower))) {
            securityRelated = true;
            severity = max(severity, security.severity("server-properties-change", Severity.HIGH));
            reason = "Server properties changed.";
        }
        if (security.monitorPermissions() && (lower.equals("permissions.yml") || lower.endsWith("/permissions.yml")
                || "permissions.yml".equals(oldLower) || (oldLower != null && oldLower.endsWith("/permissions.yml")))) {
            securityRelated = true;
            severity = max(severity, security.severity("permission-change", Severity.HIGH));
            reason = "Permissions configuration changed.";
        }

        boolean pluginJarChange = !event.directory()
                && (event.category() == FileCategory.PLUGIN || oldCategory == FileCategory.PLUGIN);
        boolean pluginTreeChange = (event.type() == ChangeType.DIRECTORY_DELETED
                || event.type() == ChangeType.DIRECTORY_RENAMED)
                && (isPluginTopLevel(relative) || (oldRelative != null && isPluginTopLevel(oldRelative)));
        if (security.monitorPluginJars() && (pluginJarChange || pluginTreeChange)) {
            securityRelated = true;
            Path metadataPath = event.category() == FileCategory.PLUGIN
                    ? event.path()
                    : event.oldPath() != null ? event.oldPath() : event.path();
            PluginMetadataResolver.PluginMetadata metadata = pluginResolver.resolve(
                    metadataPath, event.type().isDeletion() || event.type().isRename());
            if (metadata != null) {
                pluginName = metadata.name();
                pluginVersion = metadata.version();
            }
            PluginMetadataResolver.PluginMetadata oldMetadata = event.oldPath() != null
                    && oldCategory == FileCategory.PLUGIN
                    ? pluginResolver.resolve(event.oldPath(), true) : null;
            if (pluginTreeChange && !pluginJarChange) {
                severity = max(severity, security.severity("plugin-jar-deleted", Severity.HIGH));
                reason = "Plugin directory removed or moved.";
            } else if (event.type().isCreation()) {
                severity = max(severity, security.severity("plugin-jar-added", Severity.HIGH));
                reason = "Plugin JAR added.";
            } else if (event.type().isDeletion()) {
                severity = max(severity, security.severity("plugin-jar-deleted", Severity.HIGH));
                reason = "Plugin JAR removed.";
            } else if (event.type().isRename()) {
                severity = max(severity, security.severity("plugin-jar-modified", Severity.HIGH));
                reason = "Plugin JAR renamed or replaced.";
                boolean enabledNew = pluginName != null && pluginResolver.isEnabled(pluginName);
                boolean enabledOld = oldMetadata != null && pluginResolver.isEnabled(oldMetadata.name());
                if (enabledNew || enabledOld) {
                    suspicious = true;
                    severity = max(severity, security.severity("suspicious-jar", Severity.HIGH));
                    reason += " The plugin was enabled while its JAR was renamed; verify this update.";
                }
            } else {
                severity = max(severity, security.severity("plugin-jar-modified", Severity.HIGH));
                reason = "Plugin JAR modified.";
                if (pluginName != null && pluginResolver.isEnabled(pluginName)) {
                    suspicious = true;
                    severity = max(severity, security.severity("suspicious-jar", Severity.HIGH));
                    reason += " The plugin was enabled while its JAR changed; verify this update.";
                }
            }
        }

        if (security.monitorCriticalFiles() && (security.criticalFiles().contains(lower)
                || (oldLower != null && security.criticalFiles().contains(oldLower)))) {
            securityRelated = true;
            if (event.type().isDeletion()) {
                severity = max(severity, security.severity("critical-file-deleted", Severity.CRITICAL));
                reason = "Critical server file deleted.";
            } else {
                severity = max(severity, security.severity("critical-file-modified", Severity.HIGH));
                if (reason == null) {
                    reason = "Critical server file changed.";
                }
            }
        }

        boolean worldPath = event.category() == FileCategory.WORLD
                || oldCategory == FileCategory.WORLD
                || categorizer.isWorldPath(event.path())
                || (event.oldPath() != null && categorizer.isWorldPath(event.oldPath()));
        if (worldPath && (event.type() == ChangeType.DIRECTORY_DELETED
                    || event.type() == ChangeType.DIRECTORY_RENAMED
                    || (event.type() == ChangeType.FILE_DELETED && isWorldDataFile(lower))
                    || (event.type() == ChangeType.FILE_DELETED && oldLower != null && isWorldDataFile(oldLower))
                    || (event.type() == ChangeType.FILE_RENAMED && isWorldDataFile(lower))
                    || (event.type() == ChangeType.FILE_RENAMED && oldLower != null && isWorldDataFile(oldLower)))) {
            securityRelated = true;
            suspicious = true;
            severity = max(severity, security.severity("world-deletion", Severity.HIGH));
            reason = "Unexpected world data deletion.";
        }

        if (event.category() == FileCategory.PLUGIN_DATA) {
            ownerPlugin = pluginResolver.ownerPluginFolder(event.path());
        }
        if (!securityRelated) {
            if (event.category() == FileCategory.PLUGIN_DATA && event.type().isDeletion()) {
                severity = max(severity, Severity.WARNING);
            }
            if (event.category() == FileCategory.WORLD && event.type().isDeletion()) {
                severity = max(severity, Severity.WARNING);
            }
        }
        NotificationRoute route = securityRelated ? NotificationRoute.SECURITY : NotificationRoute.FILESYSTEM;
        return new Assessment(securityRelated, suspicious, severity, route, reason,
                pluginName, pluginVersion, ownerPlugin);
    }

    /**
     * True when a path is one of the dedicated security files managed by an
     * individual security.monitor-* switch. Used by the notification layer to
     * avoid downgrading a deliberately suppressed security change into a
     * generic filesystem alert.
     */
    public boolean isManagedSecurityFile(Path path) {
        return managedSecurityMonitorEnabled(path) != null;
    }

    /**
     * True when every dedicated security file involved in the event belongs to
     * a monitor that is currently disabled. A rename between two files where
     * one monitor is enabled is intentionally not suppressed.
     */
    public boolean suppressedByDisabledMonitor(FileChangeEvent event) {
        boolean involved = false;
        boolean anyEnabled = false;
        Boolean current = managedSecurityMonitorEnabled(event.path());
        if (current != null) {
            involved = true;
            anyEnabled |= current;
        }
        if (event.oldPath() != null) {
            Boolean previous = managedSecurityMonitorEnabled(event.oldPath());
            if (previous != null) {
                involved = true;
                anyEnabled |= previous;
            }
        }
        return involved && !anyEnabled;
    }

    private Boolean managedSecurityMonitorEnabled(Path path) {
        MonitorConfig.Security security = configManager.config().security();
        String lower = categorizer.relative(path).toLowerCase(Locale.ROOT);
        if (lower.equals("ops.json")) {
            return security.monitorOps();
        }
        if (lower.equals("whitelist.json")) {
            return security.monitorWhitelist();
        }
        if (lower.equals("banned-players.json") || lower.equals("banned-ips.json")) {
            return security.monitorBans();
        }
        if (lower.equals("server.properties")) {
            return security.monitorServerProperties();
        }
        if (lower.equals("permissions.yml") || lower.endsWith("/permissions.yml")) {
            return security.monitorPermissions();
        }
        return null;
    }

    private static boolean isPluginTopLevel(String relative) {
        String[] parts = relative.replace('\\', '/').split("/");
        return parts.length >= 1 && parts.length <= 2 && parts[0].equalsIgnoreCase("plugins");
    }

    private static boolean isWorldDataFile(String lower) {
        // .dat_old files are ordinary save backups and are routinely replaced
        // or removed; treating their deletion as a HIGH security event would
        // generate a false alert on normal world saves. .lock files are
        // excluded by the default ignore filter.
        return lower.endsWith(".mca") || lower.endsWith(".dat")
                || lower.endsWith(".nbt");
    }

    public WebhookEvent toWebhookEvent(FileChangeEvent event, Assessment assessment) {
        MonitorConfig config = configManager.config();
        String relative = categorizer.relative(event.path());
        String title = event.type().display() + " — " + event.fileName();
        WebhookEvent.Builder builder = WebhookEvent.builder()
                .eventType(event.type().id())
                .title(title)
                .timestamp(event.timestamp())
                .severity(assessment.severity())
                .route(assessment.route())
                .category(event.category())
                .actor(null)
                .source("Filesystem watcher")
                .critical(assessment.severity().atLeast(Severity.HIGH))
                .footer(config.serverName() + " • filesystem watcher")
                .summary("")
                .dedupeKey(dedupeKey(event, relative))
                .field("Event", event.type().display(), true)
                .field("Path", relative.isBlank() ? "/" : relative, false)
                .field("Change type", event.type().id(), true)
                .field("State", stateLabel(event.type()), true)
                .field("Category", categoryLabel(event.category()), true);

        if (event.oldPath() != null) {
            builder.field("Old path", categorizer.relative(event.oldPath()), false);
        }
        if (!event.extension().isBlank()) {
            builder.field("Extension", "." + event.extension(), true);
        }
        if (event.directory()) {
            builder.field("Type", "Directory", true);
            if (event.affectedEntries() > 0) {
                builder.field("Affected entries", event.affectedEntries(), true);
            }
        } else {
            builder.field("Size before", FormatUtil.bytes(event.sizeBefore()), true);
            builder.field("Size after", FormatUtil.bytes(event.sizeAfter()), true);
            if (event.hashBefore() != null || event.hashAfter() != null) {
                builder.field("SHA-256 before", FormatUtil.hash(event.hashBefore()), false);
                builder.field("SHA-256 after", FormatUtil.hash(event.hashAfter()), false);
            } else {
                builder.field("Hashing", "Not computed by the configured size/category policy.", false);
            }
        }
        if (event.fileModifiedAt() > 0L) {
            builder.field("File modified", FormatUtil.timestamp(java.time.Instant.ofEpochMilli(event.fileModifiedAt())), false);
        }
        if (assessment.pluginName() != null) {
            builder.field("Plugin", assessment.pluginName() + " " + assessment.pluginVersion(), false);
        }
        if (assessment.ownerPlugin() != null) {
            builder.field("Plugin data folder", assessment.ownerPlugin(), true);
        }
        if (assessment.securityRelated()) {
            builder.field("Severity", assessment.severity().name(), true);
            if (assessment.suspicious()) {
                builder.field("Suspicious", "Yes — verify this change.", true);
            }
            builder.field("Assessment", assessment.reason() == null ? "Security-relevant change." : assessment.reason(), false);
        }
        builder.field("Actor", "Not attributed — native filesystem events do not identify the responsible player or plugin.", false);
        return builder.build();
    }

    private static String dedupeKey(FileChangeEvent event, String relative) {
        String evidence = event.hashAfter() != null ? event.hashAfter()
                : event.hashBefore() != null ? event.hashBefore()
                : String.valueOf(event.fileModifiedAt());
        return "fs:" + event.type().id() + ":" + relative + ":" + evidence;
    }

    private static Severity max(Severity left, Severity right) {
        return left.ordinal() >= right.ordinal() ? left : right;
    }

    private static String stateLabel(ChangeType type) {
        return switch (type) {
            case FILE_CREATED, DIRECTORY_CREATED -> "Created";
            case FILE_MODIFIED -> "Modified";
            case FILE_DELETED, DIRECTORY_DELETED -> "Deleted";
            case FILE_RENAMED, DIRECTORY_RENAMED -> "Renamed";
        };
    }

    private static String categoryLabel(FileCategory category) {
        return switch (category) {
            case SERVER -> "Server";
            case CONFIGURATION -> "Configuration";
            case PLUGIN -> "Plugin";
            case PLUGIN_DATA -> "Plugin data";
            case WORLD -> "World";
            case PLAYER_DATA -> "Player data";
            case SECURITY -> "Security";
            case LOG -> "Log";
            case CACHE -> "Cache";
            case OTHER -> "Other";
        };
    }

    public PluginMetadataResolver pluginResolver() {
        return pluginResolver;
    }

    public void markPluginEnabled(String name) {
        pluginResolver.markEnabled(name);
    }

    public void markPluginDisabled(String name) {
        pluginResolver.markDisabled(name);
    }

    public record Assessment(
            boolean securityRelated,
            boolean suspicious,
            Severity severity,
            NotificationRoute route,
            String reason,
            String pluginName,
            String pluginVersion,
            String ownerPlugin
    ) {
    }
}
