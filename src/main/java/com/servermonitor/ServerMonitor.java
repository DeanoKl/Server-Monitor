package com.servermonitor;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.servermonitor.activity.ServerActivityListener;
import com.servermonitor.command.ServerMonitorCommand;
import com.servermonitor.config.ConfigManager;
import com.servermonitor.config.MonitorConfig;
import com.servermonitor.discord.DiscordWebhook;
import com.servermonitor.discord.EmbedBuilder;
import com.servermonitor.discord.NotificationQueue;
import com.servermonitor.discord.NotificationRoute;
import com.servermonitor.discord.SpoolStore;
import com.servermonitor.discord.WebhookEvent;
import com.servermonitor.filesystem.BaselineStore;
import com.servermonitor.filesystem.DirectoryScanner;
import com.servermonitor.filesystem.FileCategorizer;
import com.servermonitor.filesystem.FileCategory;
import com.servermonitor.filesystem.FileChangeEvent;
import com.servermonitor.filesystem.FileWatcher;
import com.servermonitor.filesystem.HashService;
import com.servermonitor.filesystem.SnapshotDiffer;
import com.servermonitor.filesystem.WorldChangeAggregator;
import com.servermonitor.history.HistoryStore;
import com.servermonitor.plugin.PluginMetadataResolver;
import com.servermonitor.security.SecurityMonitor;
import com.servermonitor.security.Severity;
import com.servermonitor.util.FormatUtil;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Main plugin lifecycle and the single hand-off point between filesystem
 * monitoring, Bukkit activity events, history, and Discord delivery.
 */
public final class ServerMonitor extends JavaPlugin {
    private final AtomicBoolean shuttingDown = new AtomicBoolean();
    private final Instant startedAt = Instant.now();

    private ConfigManager configManager;
    private Gson gson;
    private Path serverRoot;
    private FileCategorizer categorizer;
    private HashService hashService;
    private DirectoryScanner scanner;
    private BaselineStore baselineStore;
    private SnapshotDiffer differ;
    private FileWatcher fileWatcher;
    private PluginMetadataResolver pluginResolver;
    private SecurityMonitor securityMonitor;
    private DiscordWebhook webhook;
    private NotificationQueue notificationQueue;
    private HistoryStore historyStore;
    private WorldChangeAggregator worldChangeAggregator;
    private ServerActivityListener activityListener;
    private ServerMonitorCommand command;

    @Override
    public void onEnable() {
        // A plugin manager may re-enable the same instance; never inherit the
        // previous lifecycle's shutdown gate.
        shuttingDown.set(false);
        try {
            initialise();
        } catch (Throwable t) {
            getLogger().log(Level.SEVERE, "ServerMonitor failed to start", t);
            getServer().getPluginManager().disablePlugin(this);
        }
    }

    private void initialise() throws Exception {
        Path dataFolder = getDataFolder().toPath().toAbsolutePath().normalize();
        Files.createDirectories(dataFolder);
        Path pluginsFolder = dataFolder.getParent();
        Path root = pluginsFolder == null ? null : pluginsFolder.getParent();
        if (root == null || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("Unable to determine the server root from " + dataFolder);
        }
        this.serverRoot = root.toAbsolutePath().normalize();
        this.configManager = new ConfigManager(this);
        this.configManager.load();
        MonitorConfig config = this.configManager.config();
        this.gson = new GsonBuilder().disableHtmlEscaping().create();
        this.categorizer = new FileCategorizer(this.serverRoot);
        this.categorizer.registerLoadedWorlds();
        for (World world : Bukkit.getWorlds()) {
            this.categorizer.registerWorld(world.getName());
        }

        Path cacheDirectory = dataFolder.resolve("cache");
        Path spoolDirectory = dataFolder.resolve("spool");
        Files.createDirectories(cacheDirectory);
        Files.createDirectories(spoolDirectory);

        // History is available before any other component can publish, so
        // early failures and startup messages are not lost.
        this.historyStore = new HistoryStore(cacheDirectory.resolve("history"), 5000,
                10L * 1024L * 1024L, this.gson, getLogger());
        this.historyStore.start();
        this.pluginResolver = new PluginMetadataResolver(this.serverRoot, this.categorizer, getLogger());
        for (Plugin plugin : getServer().getPluginManager().getPlugins()) {
            if (plugin.isEnabled()) {
                this.pluginResolver.markEnabled(plugin.getName());
            }
        }

        this.securityMonitor = new SecurityMonitor(this.configManager, this.categorizer,
                this.pluginResolver, getLogger());
        this.hashService = new HashService(this.configManager, getLogger());
        this.scanner = new DirectoryScanner(this.serverRoot, this.configManager,
                this.categorizer, this.hashService, getLogger());
        this.baselineStore = new BaselineStore(this.serverRoot,
                cacheDirectory.resolve("baseline.dat"), getLogger());
        this.differ = new SnapshotDiffer(this.serverRoot, this.categorizer);

        this.webhook = new DiscordWebhook(this.configManager, getLogger());
        EmbedBuilder embedBuilder = new EmbedBuilder(this.gson, this.configManager);
        SpoolStore spoolStore = new SpoolStore(spoolDirectory,
                config.discord().maxSpoolFiles(), this.gson, getLogger());
        this.notificationQueue = new NotificationQueue(this.configManager, this.webhook,
                embedBuilder, spoolStore, getLogger());
        this.notificationQueue.start();

        this.worldChangeAggregator = new WorldChangeAggregator(this.configManager,
                this.categorizer, this::publishEvent, getLogger());
        this.worldChangeAggregator.start();
        this.fileWatcher = new FileWatcher(this.configManager, this.serverRoot,
                this.categorizer, this.scanner, this.baselineStore, this.differ,
                this::handleFileChange, getLogger());
        this.fileWatcher.start();

        this.activityListener = new ServerActivityListener(this, this.configManager,
                this.categorizer, this.pluginResolver, this::publishEvent);
        this.activityListener.register();

        this.command = new ServerMonitorCommand(this);
        PluginCommand pluginCommand = getCommand("servermonitor");
        if (pluginCommand == null) {
            getLogger().severe("Command 'servermonitor' is missing from plugin.yml");
        } else {
            pluginCommand.setExecutor(this.command);
            pluginCommand.setTabCompleter(this.command);
        }

        if (!this.configManager.hasAnyWebhook()) {
            getLogger().info("Discord notifications are not configured; set a webhook URL in config.yml to enable them.");
        }
        if (config.discord().notifyStartup()) {
            publishEvent(startupEvent());
        }
        getLogger().info("ServerMonitor enabled for server root " + this.serverRoot
                + " (webhook configured: " + (this.configManager.hasAnyWebhook() ? "yes" : "no") + ")");
    }

    /**
     * Applies notification policy after the watcher has performed cheap
     * category/type filtering. Security findings are never attributed to a
     * player or plugin by this method: filesystem notifications carry no
     * reliable actor information.
     */
    private void handleFileChange(FileChangeEvent event) {
        SecurityMonitor.Assessment assessment = securityMonitor.assess(event);
        WebhookEvent webhookEvent = securityMonitor.toWebhookEvent(event, assessment);
        MonitorConfig config = configManager.config();

        if (!config.categoryEnabled(event.category()) && !assessment.securityRelated()) {
            // The watcher admits security-sensitive candidates past routine
            // category switches. Drop candidates that turn out not to be
            // security-relevant.
            historyStore.record(webhookEvent);
            return;
        }
        boolean securityFilePath = event.category() == FileCategory.SECURITY
                || categorizer.isSecurityFile(event.path())
                || (event.oldPath() != null && categorizer.isSecurityFile(event.oldPath()))
                || securityMonitor.isManagedSecurityFile(event.path())
                || (event.oldPath() != null && securityMonitor.isManagedSecurityFile(event.oldPath()));
        if (securityFilePath && !assessment.securityRelated()) {
            // A disabled individual security monitor must suppress the alert
            // entirely, not downgrade it into a generic filesystem alert.
            historyStore.record(webhookEvent);
            return;
        }
        if (assessment.securityRelated() && !config.notifications().securityEvents()) {
            historyStore.record(webhookEvent);
            return;
        }
        if ((event.category() == FileCategory.PLUGIN || event.category() == FileCategory.PLUGIN_DATA)
                && !config.notifications().pluginChanges() && !assessment.securityRelated()) {
            historyStore.record(webhookEvent);
            return;
        }
        if (!config.notifications().enabledFor(event.type()) && !assessment.securityRelated()) {
            // Security-sensitive paths are admitted past the routine type
            // filter so they can be assessed; anything not actually security
            // relevant is still suppressed here.
            historyStore.record(webhookEvent);
            return;
        }

        if (event.category() == FileCategory.WORLD || categorizer.isWorldPath(event.path())
                || (event.oldPath() != null && categorizer.isWorldPath(event.oldPath()))) {
            MonitorConfig.WorldFileMode mode = config.notifications().worldFilesMode();
            if (mode == MonitorConfig.WorldFileMode.CRITICAL_ONLY) {
                if (assessment.severity().atLeast(Severity.HIGH)) {
                    publishEvent(webhookEvent);
                } else {
                    historyStore.record(webhookEvent);
                }
                return;
            }
            if (mode == MonitorConfig.WorldFileMode.SUMMARY) {
                if (assessment.securityRelated() && assessment.severity().atLeast(Severity.HIGH)) {
                    publishEvent(webhookEvent);
                } else {
                    historyStore.record(webhookEvent);
                    worldChangeAggregator.offer(event);
                }
                return;
            }
        }
        publishEvent(webhookEvent);
    }

    /**
     * Central publication path. History is recorded even when Discord is
     * disabled so operators can inspect recent changes locally.
     */
    public void publishEvent(WebhookEvent event) {
        if (event == null) {
            return;
        }
        if (historyStore != null) {
            historyStore.record(event);
        }
        if (notificationQueue != null) {
            notificationQueue.enqueue(event);
        }
    }

    private WebhookEvent startupEvent() {
        String webhookState = configManager.hasAnyWebhook() ? "Configured" : "Not configured";
        return WebhookEvent.builder()
                .eventType("SERVER_STARTUP")
                .title("ServerMonitor started")
                .timestamp(Instant.now())
                .severity(Severity.INFO)
                .route(NotificationRoute.ACTIVITY)
                .source("ServerMonitor")
                .actor(null)
                .critical(false)
                .footer(configManager.config().serverName() + " • lifecycle")
                .summary("")
                .field("Server", configManager.config().serverName(), true)
                .field("Plugin version", getPluginMeta().getVersion(), true)
                .field("Server software", getServer().getName() + " " + getServer().getVersion(), false)
                .field("Java", System.getProperty("java.version", "unknown"), true)
                .field("Discord", webhookState, true)
                .field("Monitoring", "Filesystem watcher starting; baseline loading asynchronously.", false)
                .build();
    }

    private WebhookEvent shutdownEvent() {
        FileWatcher.Status status = fileWatcher == null ? null : fileWatcher.status();
        NotificationQueue.Stats queue = notificationQueue == null ? null : notificationQueue.stats();
        return WebhookEvent.builder()
                .eventType("SERVER_SHUTDOWN")
                .title("ServerMonitor shutting down")
                .timestamp(Instant.now())
                .severity(Severity.WARNING)
                .route(NotificationRoute.ACTIVITY)
                .source("ServerMonitor")
                .actor(null)
                .critical(false)
                .footer(configManager.config().serverName() + " • lifecycle")
                .summary("")
                .field("Server", configManager.config().serverName(), true)
                .field("Uptime", FormatUtil.duration(Duration.between(startedAt, Instant.now()).toMillis()), true)
                .field("Filesystem events", status == null ? "unknown" : Long.toString(status.eventsDetected()), true)
                .field("Discord sent", queue == null ? "unknown" : Long.toString(queue.sentEvents()), true)
                .field("Discord failures", queue == null ? "unknown" : Long.toString(queue.failedEvents()), true)
                .build();
    }

    @Override
    public void onDisable() {
        if (!shuttingDown.compareAndSet(false, true)) {
            return;
        }
        // Stop the watcher first so its final event flush still has a live
        // history store, world aggregator, and notification queue.
        shutdownStep("activity listener", () -> {
            if (activityListener != null) {
                activityListener.shutdown();
            }
        });
        shutdownStep("filesystem watcher", () -> {
            if (fileWatcher != null) {
                fileWatcher.stop(Duration.ofSeconds(6L));
            }
        });
        shutdownStep("world summary", () -> {
            if (worldChangeAggregator != null) {
                worldChangeAggregator.stop();
            }
        });
        shutdownStep("shutdown notification", () -> {
            if (configManager != null && configManager.config().discord().notifyShutdown()) {
                publishEvent(shutdownEvent());
            }
        });
        shutdownStep("history store", () -> {
            if (historyStore != null) {
                historyStore.stop(Duration.ofSeconds(2L));
            }
        });
        shutdownStep("Discord flush", () -> {
            if (notificationQueue != null) {
                notificationQueue.flushNow(Duration.ofSeconds(3L));
            }
        });
        shutdownStep("Discord queue", () -> {
            if (notificationQueue != null) {
                notificationQueue.stop(Duration.ofSeconds(5L));
            }
        });
        shutdownStep("webhook transport", () -> {
            if (webhook != null) {
                webhook.close();
            }
        });
        getLogger().info("ServerMonitor disabled");
    }

    private void shutdownStep(String name, Runnable action) {
        try {
            action.run();
        } catch (Throwable t) {
            getLogger().log(Level.WARNING, "Error during " + name + " shutdown", t);
        }
    }

    public void reloadMonitor() {
        configManager.load();
        fileWatcher.refreshSettings();
        worldChangeAggregator.refreshSettings();
        notificationQueue.refreshSettings();
        activityListener.reschedule();
        getLogger().info("ServerMonitor configuration reloaded");
    }

    public ConfigManager configManager() {
        return configManager;
    }

    public FileWatcher fileWatcher() {
        return fileWatcher;
    }

    public NotificationQueue notifications() {
        return notificationQueue;
    }

    public HistoryStore historyStore() {
        return historyStore;
    }

    public ServerMonitorCommand command() {
        return command;
    }

    public MonitorConfig config() {
        return configManager.config();
    }

    public Path serverRoot() {
        return serverRoot;
    }

    public CompletableFuture<FileWatcher.ScanReport> scanNow() {
        return fileWatcher.manualScan();
    }

    public void runSync(Runnable runnable) {
        if (isEnabled()) {
            try {
                getServer().getScheduler().runTask(this, runnable);
            } catch (IllegalStateException ignored) {
                // The scheduler is stopping; there is no safe thread for a reply.
            }
        }
    }
}
