package com.servermonitor.activity;

import com.servermonitor.config.ConfigManager;
import com.servermonitor.config.MonitorConfig;
import com.servermonitor.discord.NotificationRoute;
import com.servermonitor.discord.WebhookEvent;
import com.servermonitor.filesystem.FileCategorizer;
import com.servermonitor.plugin.PluginMetadataResolver;
import com.servermonitor.security.Severity;
import com.servermonitor.util.FormatUtil;
import io.papermc.paper.event.server.WhitelistStateUpdateEvent;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.EntityPlaceEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerGameModeChangeEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.event.server.ServerCommandEvent;
import org.bukkit.event.world.WorldInitEvent;
import org.bukkit.event.world.WorldLoadEvent;
import org.bukkit.event.world.WorldSaveEvent;
import org.bukkit.event.world.WorldUnloadEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Converts Bukkit/Paper activity events into Discord-ready events. High-volume
 * events are counted and summarized; player attribution is used only where the
 * event itself supplies a reliable player. Console/plugin actions are labeled
 * by their event source, never guessed.
 */
public final class ServerActivityListener implements Listener {
    private static final Set<String> HIGH_RISK_COMMANDS = Set.of(
            "op", "deop", "whitelist", "ban", "ban-ip", "pardon", "pardon-ip",
            "kick", "permission", "permissions", "perms", "lp", "luckperms",
            "reload", "stop", "restart"
    );
    private static final Set<String> SENSITIVE_COMMANDS = Set.of(
            "gamemode", "give", "summon", "setblock", "fill", "clone", "tp", "teleport",
            "worldborder", "difficulty", "gamerule", "plugin", "save-all"
    );

    private final JavaPlugin plugin;
    private final ConfigManager configManager;
    private final FileCategorizer categorizer;
    private final PluginMetadataResolver pluginResolver;
    private final Consumer<WebhookEvent> publisher;
    private final Map<String, Counter> counters = new HashMap<>();
    private BukkitTask summaryTask;

    public ServerActivityListener(JavaPlugin plugin, ConfigManager configManager,
                                  FileCategorizer categorizer, PluginMetadataResolver pluginResolver,
                                  Consumer<WebhookEvent> publisher) {
        this.plugin = plugin;
        this.configManager = configManager;
        this.categorizer = categorizer;
        this.pluginResolver = pluginResolver;
        this.publisher = publisher;
    }

    public void register() {
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        scheduleSummary();
    }

    public void reschedule() {
        if (Bukkit.isPrimaryThread()) {
            scheduleSummary();
        } else {
            plugin.getServer().getScheduler().runTask(plugin, this::scheduleSummary);
        }
    }

    private void scheduleSummary() {
        if (summaryTask != null) {
            summaryTask.cancel();
            summaryTask = null;
        }
        int seconds = configManager.config().monitoring().activitySummaryIntervalSeconds();
        summaryTask = plugin.getServer().getScheduler().runTaskTimerAsynchronously(
                plugin, this::flushSummary, seconds * 20L, seconds * 20L);
    }

    public void shutdown() {
        if (summaryTask != null) {
            summaryTask.cancel();
            summaryTask = null;
        }
        HandlerList.unregisterAll(this);
        flushSummary();
    }

    private boolean activityEnabled(boolean specific) {
        MonitorConfig config = configManager.config();
        return config.monitoring().serverActivity()
                && config.notifications().playerActivity()
                && specific;
    }

    private boolean pluginActivityEnabled() {
        MonitorConfig config = configManager.config();
        return config.monitoring().serverActivity()
                && config.notifications().pluginChanges()
                && config.notifications().activity().pluginEnableDisable();
    }

    private boolean securityEnabled() {
        MonitorConfig config = configManager.config();
        return config.monitoring().serverActivity() && config.notifications().securityEvents();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        MonitorConfig.Activity activity = configManager.config().notifications().activity();
        if (!activityEnabled(activity.playerJoinQuit())) {
            return;
        }
        Player player = event.getPlayer();
        WebhookEvent.Builder builder = base("PLAYER_JOIN", "Player joined — " + player.getName(),
                Severity.INFO, NotificationRoute.ACTIVITY, player.getName())
                .field("Player", player.getName(), true)
                .field("World", player.getWorld().getName(), true)
                .field("Location", location(player.getLocation()), false);
        if (activity.includePlayerIp() && player.getAddress() != null) {
            String address = player.getAddress().getAddress() == null
                    ? player.getAddress().getHostString()
                    : player.getAddress().getAddress().getHostAddress();
            builder.field("IP", address, true);
        }
        publish(builder.build());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        MonitorConfig.Activity activity = configManager.config().notifications().activity();
        if (!activityEnabled(activity.playerJoinQuit())) {
            return;
        }
        Player player = event.getPlayer();
        publish(base("PLAYER_QUIT", "Player left — " + player.getName(),
                Severity.INFO, NotificationRoute.ACTIVITY, player.getName())
                .field("Player", player.getName(), true)
                .field("World", player.getWorld().getName(), true)
                .field("Reason", event.getReason().name(), true)
                .build());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerDeath(PlayerDeathEvent event) {
        MonitorConfig.Activity activity = configManager.config().notifications().activity();
        if (!activityEnabled(activity.playerDeath())) {
            return;
        }
        Player player = event.getPlayer();
        EntityDamageEvent damage = player.getLastDamageCause();
        String cause = damage == null ? "unknown" : damage.getCause().name();
        publish(base("PLAYER_DEATH", "Player died — " + player.getName(),
                Severity.WARNING, NotificationRoute.ACTIVITY, player.getName())
                .field("Player", player.getName(), true)
                .field("Cause", cause, true)
                .field("World", player.getWorld().getName(), true)
                .field("Location", location(player.getLocation()), false)
                .build());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockPlace(BlockPlaceEvent event) {
        MonitorConfig.Activity activity = configManager.config().notifications().activity();
        if (!activityEnabled(activity.blockPlaceBreak())) {
            return;
        }
        Player player = event.getPlayer();
        addCounter("BLOCK_PLACE", player.getName() + " placed " + event.getBlockPlaced().getType()
                + " at " + location(event.getBlockPlaced().getLocation()), 1);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockBreak(BlockBreakEvent event) {
        MonitorConfig.Activity activity = configManager.config().notifications().activity();
        if (!activityEnabled(activity.blockPlaceBreak())) {
            return;
        }
        Player player = event.getPlayer();
        addCounter("BLOCK_BREAK", player.getName() + " broke " + event.getBlock().getType()
                + " at " + location(event.getBlock().getLocation()), 1);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onInventoryOpen(InventoryOpenEvent event) {
        MonitorConfig.Activity activity = configManager.config().notifications().activity();
        if (!activityEnabled(activity.containerInteractions())) {
            return;
        }
        if (!(event.getPlayer() instanceof Player player)) {
            return;
        }
        String type = event.getInventory().getType().name();
        if (type.equals("PLAYER") || type.equals("CRAFTING")) {
            return;
        }
        addCounter("CONTAINER_OPEN", player.getName() + " opened " + type
                + " at " + location(player.getLocation()), 1);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onInventoryClick(InventoryClickEvent event) {
        MonitorConfig.Activity activity = configManager.config().notifications().activity();
        if (!activityEnabled(activity.inventoryModifications())) {
            return;
        }
        if (!(event.getWhoClicked() instanceof Player player)) {
            return;
        }
        addCounter("INVENTORY_MODIFICATION", player.getName() + " modified "
                + event.getView().getTopInventory().getType().name() + " inventory", 1);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onInventoryDrag(InventoryDragEvent event) {
        MonitorConfig.Activity activity = configManager.config().notifications().activity();
        if (!activityEnabled(activity.inventoryModifications())) {
            return;
        }
        if (!(event.getWhoClicked() instanceof Player player)) {
            return;
        }
        addCounter("INVENTORY_MODIFICATION", player.getName() + " dragged items in "
                + event.getView().getTopInventory().getType().name() + " inventory", 1);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onCreatureSpawn(CreatureSpawnEvent event) {
        MonitorConfig.Activity activity = configManager.config().notifications().activity();
        if (!activityEnabled(activity.entitySpawn()) || event.getEntity() instanceof Player) {
            return;
        }
        String detail = event.getEntityType() + " spawned in " + event.getLocation().getWorld().getName()
                + " (" + event.getSpawnReason().name() + ") at " + location(event.getLocation());
        handleBurst("ENTITY_SPAWN", activity.entitySpawnMode(), detail, event.getEntityType());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntityDeath(EntityDeathEvent event) {
        if (event.getEntity() instanceof Player) {
            return;
        }
        MonitorConfig.Activity activity = configManager.config().notifications().activity();
        if (!activityEnabled(activity.entityDeath())) {
            return;
        }
        String detail = event.getEntityType() + " died in " + event.getEntity().getWorld().getName()
                + " at " + location(event.getEntity().getLocation());
        handleBurst("ENTITY_DEATH", activity.entityDeathMode(), detail, event.getEntityType());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityPlace(EntityPlaceEvent event) {
        MonitorConfig.Activity activity = configManager.config().notifications().activity();
        if (!activityEnabled(activity.entitySpawn())) {
            return;
        }
        Player player = event.getPlayer();
        if (player == null || event.getBlock() == null) {
            return;
        }
        addCounter("ENTITY_PLACED", player.getName() + " placed " + event.getEntityType()
                + " at " + location(event.getBlock().getLocation()), 1);
    }

    private void handleBurst(String type, MonitorConfig.WorldFileMode mode, String detail, EntityType entityType) {
        if (mode == MonitorConfig.WorldFileMode.INDIVIDUAL) {
            publish(base(type, type.replace('_', ' ') + " — " + entityType,
                    Severity.INFO, NotificationRoute.ACTIVITY, null)
                    .field("Entity", entityType.name(), true)
                    .field("Details", detail, false)
                    .build());
        } else if (mode == MonitorConfig.WorldFileMode.CRITICAL_ONLY) {
            if (isCriticalEntity(entityType)) {
                publish(base(type, type.replace('_', ' ') + " — " + entityType,
                        Severity.WARNING, NotificationRoute.ACTIVITY, null)
                        .field("Entity", entityType.name(), true)
                        .field("Details", detail, false)
                        .build());
            }
        } else {
            addCounter(type, detail, 1);
        }
    }

    private static boolean isCriticalEntity(EntityType type) {
        return type == EntityType.ENDER_DRAGON || type == EntityType.WITHER
                || type == EntityType.WARDEN || type == EntityType.ELDER_GUARDIAN;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldInit(WorldInitEvent event) {
        categorizer.registerWorld(event.getWorld().getName());
        MonitorConfig.Activity activity = configManager.config().notifications().activity();
        if (!activityEnabled(activity.worldLoadUnload())) {
            return;
        }
        publish(base("WORLD_INIT", "World initialized — " + event.getWorld().getName(),
                Severity.INFO, NotificationRoute.ACTIVITY, null)
                .field("World", event.getWorld().getName(), true)
                .field("Environment", event.getWorld().getEnvironment().name(), true)
                .build());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldLoad(WorldLoadEvent event) {
        categorizer.registerWorld(event.getWorld().getName());
        MonitorConfig.Activity activity = configManager.config().notifications().activity();
        if (!activityEnabled(activity.worldLoadUnload())) {
            return;
        }
        publish(base("WORLD_LOAD", "World loaded — " + event.getWorld().getName(),
                Severity.INFO, NotificationRoute.ACTIVITY, null)
                .field("World", event.getWorld().getName(), true)
                .field("Environment", event.getWorld().getEnvironment().name(), true)
                .build());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldUnload(WorldUnloadEvent event) {
        MonitorConfig.Activity activity = configManager.config().notifications().activity();
        if (!activityEnabled(activity.worldLoadUnload())) {
            return;
        }
        publish(base("WORLD_UNLOAD", "World unloading — " + event.getWorld().getName(),
                Severity.WARNING, NotificationRoute.ACTIVITY, null)
                .field("World", event.getWorld().getName(), true)
                .field("Environment", event.getWorld().getEnvironment().name(), true)
                .build());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldSave(WorldSaveEvent event) {
        MonitorConfig.Activity activity = configManager.config().notifications().activity();
        if (!activityEnabled(activity.worldChanges())) {
            return;
        }
        addCounter("WORLD_SAVE", event.getWorld().getName() + " saved", 1);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPluginEnable(PluginEnableEvent event) {
        pluginResolver.markEnabled(event.getPlugin().getName());
        if (!pluginActivityEnabled()) {
            return;
        }
        String name = event.getPlugin().getName();
        if (event.getPlugin() == plugin) {
            return;
        }
        String version = event.getPlugin().getPluginMeta().getVersion();
        publish(base("PLUGIN_ENABLE", "Plugin enabled — " + name,
                Severity.INFO, NotificationRoute.ACTIVITY, null)
                .field("Plugin", name, true)
                .field("Version", version, true)
                .field("Actor", "Not attributed — the event does not identify who enabled it.", false)
                .build());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPluginDisable(PluginDisableEvent event) {
        pluginResolver.markDisabled(event.getPlugin().getName());
        if (!pluginActivityEnabled()) {
            return;
        }
        String name = event.getPlugin().getName();
        if (event.getPlugin() == plugin) {
            return;
        }
        String version = event.getPlugin().getPluginMeta().getVersion();
        publish(base("PLUGIN_DISABLE", "Plugin disabled — " + name,
                Severity.WARNING, NotificationRoute.ACTIVITY, null)
                .field("Plugin", name, true)
                .field("Version", version, true)
                .field("Actor", "Not attributed — the event does not identify who disabled it.", false)
                .build());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onGameModeChange(PlayerGameModeChangeEvent event) {
        MonitorConfig.Activity activity = configManager.config().notifications().activity();
        if (!activityEnabled(activity.gamemodeChange())) {
            return;
        }
        Player player = event.getPlayer();
        // The event identifies the target player, not who issued the change
        // (console, command block, or another plugin). Do not guess an actor.
        publish(base("GAMEMODE_CHANGE", "Gamemode changed — " + player.getName(),
                Severity.WARNING, NotificationRoute.ACTIVITY, null)
                .field("Target player", player.getName(), true)
                .field("New gamemode", event.getNewGameMode().name(), true)
                .field("World", player.getWorld().getName(), true)
                .field("Actor", "Not attributed — the event does not identify the issuer.", false)
                .build());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerCommand(PlayerCommandPreprocessEvent event) {
        handleCommand(event.getPlayer().getName(), event.getMessage(), true);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onServerCommand(ServerCommandEvent event) {
        handleCommand(event.getSender().getName(), event.getCommand(), false);
    }

    private void handleCommand(String actor, String raw, boolean playerCommand) {
        MonitorConfig config = configManager.config();
        if (!config.monitoring().serverActivity()
                || !config.notifications().activity().sensitiveCommands()) {
            return;
        }
        if (raw == null || raw.isBlank()) {
            return;
        }
        String command = (raw.startsWith("/") ? raw.substring(1) : raw).trim();
        if (command.isEmpty()) {
            return;
        }
        String label = command.split("\\s+", 2)[0].toLowerCase(Locale.ROOT);
        if (label.contains(":")) {
            label = label.substring(label.indexOf(':') + 1);
        }
        boolean high = HIGH_RISK_COMMANDS.contains(label);
        boolean sensitive = high || SENSITIVE_COMMANDS.contains(label);
        if (!sensitive) {
            return;
        }
        Severity severity = high ? Severity.HIGH : Severity.WARNING;
        if (label.equals("op") || label.equals("deop")) {
            severity = Severity.CRITICAL;
        }
        NotificationRoute route = NotificationRoute.SECURITY;
        WebhookEvent.Builder builder = WebhookEvent.builder()
                .eventType("SENSITIVE_COMMAND")
                .title("Sensitive command — /" + label)
                .timestamp(Instant.now())
                .severity(severity)
                .route(route)
                .source(playerCommand ? "Player command" : "Console/server command")
                .actor(actor)
                .critical(severity.atLeast(Severity.HIGH))
                .footer(configManager.config().serverName() + " • activity")
                .summary("")
                .field("Command", truncate(command, 300), false)
                .field("Actor", actor, true)
                .field("Origin", playerCommand ? "Player" : "Console/command block", true)
                .field("Note", "Reported when the command was received; later cancellation is not inferred.", false);
        if (securityEnabled()) {
            publish(builder.build());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWhitelistToggle(com.destroystokyo.paper.event.server.WhitelistToggleEvent event) {
        if (!securityEnabled() || !configManager.config().notifications().activity().whitelistChanges()) {
            return;
        }
        publish(WebhookEvent.builder()
                .eventType("WHITELIST_TOGGLE")
                .title("Whitelist " + (event.isEnabled() ? "enabled" : "disabled"))
                .timestamp(Instant.now())
                .severity(Severity.HIGH)
                .route(NotificationRoute.SECURITY)
                .source("Paper whitelist event")
                .actor(null)
                .critical(true)
                .footer(configManager.config().serverName() + " • security")
                .summary("")
                .field("Whitelist", event.isEnabled() ? "Enabled" : "Disabled", true)
                .field("Actor", "Not attributed — the event does not identify the issuer.", false)
                .build());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWhitelistUpdate(WhitelistStateUpdateEvent event) {
        if (!securityEnabled() || !configManager.config().notifications().activity().whitelistChanges()) {
            return;
        }
        String playerName = event.getPlayer() == null ? null : event.getPlayer().getName();
        if (playerName == null && event.getPlayerProfile() != null) {
            playerName = event.getPlayerProfile().getName();
        }
        publish(WebhookEvent.builder()
                .eventType("WHITELIST_UPDATE")
                .title("Whitelist updated — " + (playerName == null ? "unknown player" : playerName))
                .timestamp(Instant.now())
                .severity(Severity.HIGH)
                .route(NotificationRoute.SECURITY)
                .source("Paper whitelist event")
                .actor(null)
                .critical(true)
                .footer(configManager.config().serverName() + " • security")
                .summary("")
                .field("Target player", playerName == null ? "Unknown" : playerName, true)
                .field("Status", event.getStatus().name(), true)
                .field("Actor", "Not attributed — the event does not identify the issuer.", false)
                .build());
    }

    private void addCounter(String type, String sample, int amount) {
        synchronized (counters) {
            Counter counter = counters.computeIfAbsent(type, ignored -> new Counter());
            counter.add(amount, sample);
        }
    }

    private void flushSummary() {
        List<Map.Entry<String, CounterSnapshot>> snapshot;
        synchronized (counters) {
            if (counters.isEmpty()) {
                return;
            }
            snapshot = new ArrayList<>(counters.size());
            for (Map.Entry<String, Counter> entry : counters.entrySet()) {
                snapshot.add(Map.entry(entry.getKey(), entry.getValue().snapshot()));
            }
            counters.clear();
        }
        int total = 0;
        StringBuilder counts = new StringBuilder();
        StringBuilder samples = new StringBuilder();
        for (Map.Entry<String, CounterSnapshot> entry : snapshot) {
            CounterSnapshot counter = entry.getValue();
            total += counter.count;
            counts.append(entry.getKey()).append(": ").append(counter.count).append('\n');
            for (String sample : counter.samples) {
                if (samples.length() < 2500) {
                    samples.append("• ").append(sample).append('\n');
                }
            }
        }
        if (total == 0) {
            return;
        }
        WebhookEvent.Builder builder = WebhookEvent.builder()
                .eventType("ACTIVITY_SUMMARY")
                .title("Activity summary — " + total + " events")
                .timestamp(Instant.now())
                .severity(Severity.INFO)
                .route(NotificationRoute.ACTIVITY)
                .source("Bukkit activity listener")
                .actor(null)
                .footer(configManager.config().serverName() + " • activity summary")
                .summary("")
                .field("Counts", counts.toString().strip(), false);
        if (!samples.isEmpty()) {
            builder.field("Samples", samples.toString().strip(), false);
        }
        builder.field("Attribution", "Player names appear only where the Bukkit event supplied them.", false);
        publish(builder.build());
    }

    private WebhookEvent.Builder base(String type, String title, Severity severity,
                                      NotificationRoute route, String actor) {
        return WebhookEvent.builder()
                .eventType(type)
                .title(title)
                .timestamp(Instant.now())
                .severity(severity)
                .route(route)
                .source("Bukkit activity listener")
                .actor(actor)
                .critical(severity.atLeast(Severity.HIGH))
                .footer(configManager.config().serverName() + " • activity")
                .summary("");
    }

    private void publish(WebhookEvent event) {
        try {
            publisher.accept(event);
        } catch (Throwable ignored) {
            // A monitoring failure must not interrupt the server's event bus.
        }
    }

    private static String location(Location location) {
        if (location == null || location.getWorld() == null) {
            return "unknown";
        }
        return location.getWorld().getName() + " " + location.getBlockX() + " "
                + location.getBlockY() + " " + location.getBlockZ();
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return "";
        }
        String text = value.strip();
        return text.length() <= max ? text : text.substring(0, Math.max(0, max - 3)) + "...";
    }

    private static final class Counter {
        private int count;
        private final List<String> samples = new ArrayList<>();

        private synchronized void add(int amount, String sample) {
            count += amount;
            if (sample != null && !sample.isBlank() && samples.size() < 8) {
                samples.add(sample);
            }
        }

        private synchronized CounterSnapshot snapshot() {
            return new CounterSnapshot(count, List.copyOf(samples));
        }
    }

    private record CounterSnapshot(int count, List<String> samples) {
    }
}
