package com.servermonitor.command;

import com.servermonitor.ServerMonitor;
import com.servermonitor.discord.DiscordWebhook;
import com.servermonitor.discord.NotificationQueue;
import com.servermonitor.filesystem.FileWatcher;
import com.servermonitor.filesystem.PathFilter;
import com.servermonitor.history.HistoryStore;
import com.servermonitor.util.FormatUtil;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletionException;

/**
 * /servermonitor command implementation. All slow work is dispatched to a
 * background thread; chat replies are scheduled back onto the main thread.
 */
public final class ServerMonitorCommand implements CommandExecutor, TabCompleter {
    private static final String ADMIN = "servermonitor.admin";
    private static final String RELOAD = "servermonitor.reload";
    private static final String SCAN = "servermonitor.scan";
    private static final String HISTORY = "servermonitor.history";

    private final ServerMonitor plugin;

    public ServerMonitorCommand(ServerMonitor plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 0) {
            return status(sender);
        }
        String sub = args[0].toLowerCase(Locale.ROOT);
        return switch (sub) {
            case "status" -> status(sender);
            case "reload" -> reload(sender);
            case "scan" -> scan(sender);
            case "history" -> history(sender, args);
            case "test" -> test(sender);
            case "ignore" -> ignore(sender, args);
            default -> {
                usage(sender);
                yield true;
            }
        };
    }

    private boolean status(CommandSender sender) {
        if (!require(sender, ADMIN)) {
            return true;
        }
        plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
            FileWatcher.Status watcher = plugin.fileWatcher().status();
            NotificationQueue.Stats queue = plugin.notifications().stats();
            int history = plugin.historyStore().size();
            List<String> lines = new ArrayList<>();
            lines.add("ServerMonitor status");
            lines.add("Watcher: " + watcher.state() + " | healthy=" + watcher.watchHealthy()
                    + " | baseline=" + watcher.baselineReady());
            lines.add("Root: " + watcher.root());
            lines.add("Tracked: " + watcher.trackedEntries() + " entries | pending=" + watcher.pendingPaths()
                    + " | pending deletions=" + watcher.pendingDeletions());
            lines.add("Filesystem events: " + watcher.eventsDetected() + " | watch events=" + watcher.watchEvents()
                    + " | overflows=" + watcher.overflows() + " | watch failures=" + watcher.watchFailures());
            lines.add("Scans: " + watcher.scansCompleted() + " | scan errors=" + watcher.scanErrors()
                    + " | debounce=" + watcher.debounceMs() + "ms | reconciliation="
                    + watcher.reconciliationSeconds() + "s");
            lines.add("Last event: " + safe(watcher.lastEvent()));
            lines.add("Last scan: " + safe(watcher.lastScan()));
            lines.add("Last error: " + safe(watcher.lastError()));
            lines.add("Discord: running=" + queue.running() + " | normal=" + queue.normalQueued()
                    + " | critical=" + queue.criticalQueued() + " | sent=" + queue.sentEvents()
                    + " | failed=" + queue.failedEvents() + " | spool=" + queue.spoolFiles()
                    + " | dropped=" + queue.droppedEvents());
            lines.add("Discord last result: " + safe(queue.lastResult()));
            lines.add("History: " + history + " in-memory records | webhook configured="
                    + (plugin.configManager().hasAnyWebhook() ? "yes" : "no"));
            reply(sender, lines);
        });
        return true;
    }

    private boolean reload(CommandSender sender) {
        if (!require(sender, RELOAD)) {
            return true;
        }
        try {
            plugin.reloadMonitor();
            sender.sendMessage("[ServerMonitor] Configuration reloaded; reconciliation requested.");
        } catch (Throwable t) {
            sender.sendMessage("[ServerMonitor] Reload failed: " + t.getMessage());
            plugin.getLogger().warning("Reload failed: " + t.getClass().getSimpleName() + ": " + t.getMessage());
        }
        return true;
    }

    private boolean scan(CommandSender sender) {
        if (!require(sender, SCAN)) {
            return true;
        }
        sender.sendMessage("[ServerMonitor] Starting a full filesystem scan in the background...");
        try {
            plugin.scanNow().whenComplete((report, error) -> plugin.runSync(() -> {
                if (error != null) {
                    Throwable cause = unwrap(error);
                    sender.sendMessage("[ServerMonitor] Scan failed: " + cause.getMessage());
                    return;
                }
                sender.sendMessage("[ServerMonitor] Scan complete: " + report.files() + " files, "
                        + report.directories() + " directories, " + report.ignored() + " ignored, "
                        + report.errors() + " errors, " + report.changes() + " changes in "
                        + report.durationMillis() + "ms (" + report.created() + " created, "
                        + report.modified() + " modified, " + report.deleted() + " deleted, "
                        + report.renamed() + " renamed, " + report.directoryChanges() + " directory changes).");
            }));
        } catch (Throwable t) {
            sender.sendMessage("[ServerMonitor] Scan could not be started: " + t.getMessage());
        }
        return true;
    }

    private boolean history(CommandSender sender, String[] args) {
        if (!require(sender, HISTORY)) {
            return true;
        }
        int limit = 10;
        if (args.length > 1) {
            try {
                limit = Math.max(1, Math.min(50, Integer.parseInt(args[1])));
            } catch (NumberFormatException e) {
                sender.sendMessage("[ServerMonitor] History count must be a number from 1 to 50.");
                return true;
            }
        }
        final int amount = limit;
        plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
            List<HistoryStore.HistoryRecord> records = plugin.historyStore().recent(amount);
            List<String> lines = new ArrayList<>();
            lines.add("ServerMonitor history — last " + records.size() + " event(s)");
            if (records.isEmpty()) {
                lines.add("No events recorded yet.");
            }
            for (HistoryStore.HistoryRecord record : records) {
                String path = record.path();
                String actor = record.actor() == null || record.actor().isBlank()
                        ? "not attributed" : record.actor();
                StringBuilder line = new StringBuilder();
                line.append('[').append(FormatUtil.timestamp(record.timestamp())).append("] ")
                        .append(record.severity()).append(' ').append(record.eventType())
                        .append(" — ").append(record.title());
                if (path != null && !path.isBlank()) {
                    line.append(" | ").append(path);
                }
                line.append(" | actor=").append(actor);
                lines.add(truncate(line.toString(), 400));
            }
            reply(sender, lines);
        });
        return true;
    }

    private boolean test(CommandSender sender) {
        if (!require(sender, ADMIN)) {
            return true;
        }
        if (!plugin.configManager().hasAnyWebhook()) {
            sender.sendMessage("[ServerMonitor] No webhook URL is configured. Set discord.webhook-url or a route-specific URL in config.yml, then /servermonitor reload.");
            return true;
        }
        sender.sendMessage("[ServerMonitor] Sending a Discord test notification...");
        plugin.notifications().testWebhook().whenComplete((outcome, error) -> plugin.runSync(() -> {
            if (error != null) {
                sender.sendMessage("[ServerMonitor] Test failed: " + unwrap(error).getMessage());
                return;
            }
            sender.sendMessage("[ServerMonitor] Test " + (outcome.success() ? "delivered" : "failed")
                    + " (HTTP " + outcome.statusCode() + ", attempts " + outcome.attempts() + "): "
                    + outcome.message());
        }));
        return true;
    }

    private boolean ignore(CommandSender sender, String[] args) {
        if (!require(sender, ADMIN)) {
            return true;
        }
        if (args.length < 2) {
            sender.sendMessage("[ServerMonitor] Usage: /servermonitor ignore <relative-path>");
            return true;
        }
        String raw = String.join(" ", java.util.Arrays.copyOfRange(args, 1, args.length)).trim();
        if (raw.length() >= 2 && ((raw.startsWith("\"") && raw.endsWith("\""))
                || (raw.startsWith("'") && raw.endsWith("'")))) {
            raw = raw.substring(1, raw.length() - 1).trim();
        }
        if (raw.startsWith("/") || raw.startsWith("\\") || raw.matches("^[A-Za-z]:.*")) {
            sender.sendMessage("[ServerMonitor] Ignore paths must be relative to the server root.");
            return true;
        }
        String normalized = PathFilter.normalizeRelativePattern(raw);
        if (normalized.isBlank() || normalized.startsWith("/") || normalized.contains(":..")) {
            sender.sendMessage("[ServerMonitor] That ignore path is not valid.");
            return true;
        }
        try {
            plugin.configManager().addIgnoredPath(normalized);
            plugin.fileWatcher().refreshSettings();
            sender.sendMessage("[ServerMonitor] Ignore rule added: " + normalized
                    + ". A reconciliation scan will apply it.");
        } catch (Throwable t) {
            sender.sendMessage("[ServerMonitor] Unable to add ignore rule: " + t.getMessage());
        }
        return true;
    }

    private void usage(CommandSender sender) {
        sender.sendMessage("[ServerMonitor] /servermonitor status | reload | scan | history [count] | test | ignore <path>");
    }

    private boolean require(CommandSender sender, String permission) {
        if (sender.hasPermission(permission) || sender.hasPermission(ADMIN)) {
            return true;
        }
        sender.sendMessage("[ServerMonitor] You do not have permission to do that.");
        return false;
    }

    private void reply(CommandSender sender, List<String> lines) {
        plugin.runSync(() -> {
            for (String line : lines) {
                sender.sendMessage(line);
            }
        });
    }

    private static String safe(String value) {
        return value == null || value.isBlank() ? "none" : truncate(value, 300);
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, Math.max(0, max - 3)) + "...";
    }

    private static Throwable unwrap(Throwable error) {
        Throwable current = error;
        while (current instanceof CompletionException && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) {
            List<String> options = new ArrayList<>();
            if (sender.hasPermission(ADMIN)) {
                options.add("status");
                options.add("test");
                options.add("ignore");
            }
            if (sender.hasPermission(RELOAD) || sender.hasPermission(ADMIN)) {
                options.add("reload");
            }
            if (sender.hasPermission(SCAN) || sender.hasPermission(ADMIN)) {
                options.add("scan");
            }
            if (sender.hasPermission(HISTORY) || sender.hasPermission(ADMIN)) {
                options.add("history");
            }
            String prefix = args[0].toLowerCase(Locale.ROOT);
            options.removeIf(option -> !option.startsWith(prefix));
            return options;
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("history")) {
            return List.of("5", "10", "25", "50");
        }
        return List.of();
    }
}
