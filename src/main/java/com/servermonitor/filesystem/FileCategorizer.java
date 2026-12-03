package com.servermonitor.filesystem;

import org.bukkit.Bukkit;
import org.bukkit.World;

import java.nio.file.Path;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Classifies a path into a monitoring category without reading file contents.
 * World names are maintained from loaded worlds and world lifecycle events.
 */
public final class FileCategorizer {
    private static final Set<String> SECURITY_FILES = Set.of(
            "ops.json",
            "whitelist.json",
            "banned-players.json",
            "banned-ips.json",
            "permissions.yml"
    );

    private static final Set<String> CONFIG_FILES = Set.of(
            "server.properties",
            "bukkit.yml",
            "spigot.yml",
            "paper.yml",
            "commands.yml",
            "help.yml",
            "eula.txt",
            "config/paper-global.yml",
            "config/paper-world-defaults.yml",
            "config/paper-global-legacy.yml",
            "config/paper-world-defaults-legacy.yml",
            "config/paper-global.yml.bak",
            "config/paper-world-defaults.yml.bak"
    );

    private static final Set<String> PLAYER_FILES = Set.of(
            "usercache.json",
            "usernamecache.json"
    );

    private final Path root;
    private final Set<String> worldNames = ConcurrentHashMap.newKeySet();

    public FileCategorizer(Path root) {
        this.root = root.toAbsolutePath().normalize();
        registerLoadedWorlds();
        registerWorld("world");
        registerWorld("world_nether");
        registerWorld("world_the_end");
    }

    public void registerLoadedWorlds() {
        try {
            for (World world : Bukkit.getWorlds()) {
                registerWorld(world.getName());
            }
        } catch (Throwable ignored) {
            // The Bukkit server may not have been initialized yet in tests.
        }
    }

    public void registerWorld(String name) {
        if (name != null && !name.isBlank()) {
            worldNames.add(name.toLowerCase(Locale.ROOT));
        }
    }

    public FileCategory categoryOf(Path absolutePath) {
        String relative = relative(absolutePath);
        if (relative.isBlank()) {
            return FileCategory.SERVER;
        }
        String lower = relative.toLowerCase(Locale.ROOT);
        String first = lower.contains("/") ? lower.substring(0, lower.indexOf('/')) : lower;

        if (lower.equals("ops.json") || lower.equals("whitelist.json")
                || lower.equals("banned-players.json") || lower.equals("banned-ips.json")
                || lower.equals("permissions.yml")) {
            return FileCategory.SECURITY;
        }
        if (CONFIG_FILES.contains(lower) || first.equals("config")) {
            return FileCategory.CONFIGURATION;
        }
        if (PLAYER_FILES.contains(first)) {
            return FileCategory.PLAYER_DATA;
        }
        if (first.equals("plugins")) {
            if (lower.endsWith(".jar")) {
                return FileCategory.PLUGIN;
            }
            return FileCategory.PLUGIN_DATA;
        }
        if (first.equals("logs")) {
            return FileCategory.LOG;
        }
        if (first.equals("cache")) {
            return FileCategory.CACHE;
        }
        if (worldNames.contains(first)) {
            if (lower.contains("/playerdata/") || lower.contains("/advancements/")
                    || lower.contains("/stats/")) {
                return FileCategory.PLAYER_DATA;
            }
            return FileCategory.WORLD;
        }
        return FileCategory.SERVER;
    }

    public boolean isWorldPath(Path absolutePath) {
        String first = firstSegment(absolutePath);
        return worldNames.contains(first.toLowerCase(Locale.ROOT));
    }

    public boolean isSecurityFile(Path absolutePath) {
        String relative = relative(absolutePath);
        String first = relative.contains("/") ? relative.substring(0, relative.indexOf('/')) : relative;
        return SECURITY_FILES.contains(first.toLowerCase(Locale.ROOT));
    }

    public boolean isKnownSecurityFile(String relative) {
        return SECURITY_FILES.contains(relative.toLowerCase(Locale.ROOT));
    }

    public String relative(Path absolutePath) {
        Path normalized = absolutePath.toAbsolutePath().normalize();
        if (!normalized.startsWith(root)) {
            return normalized.toString().replace('\\', '/');
        }
        return root.relativize(normalized).toString().replace('\\', '/');
    }

    public String firstSegment(Path absolutePath) {
        String relative = relative(absolutePath);
        int slash = relative.indexOf('/');
        return slash < 0 ? relative : relative.substring(0, slash);
    }

    public String pluginFolder(Path absolutePath) {
        String relative = relative(absolutePath);
        String[] parts = relative.split("/");
        if (parts.length >= 2 && parts[0].equalsIgnoreCase("plugins")) {
            return parts[1];
        }
        return null;
    }

    public static String extension(Path path) {
        Path name = path.getFileName();
        if (name == null) {
            return "";
        }
        String text = name.toString();
        int dot = text.lastIndexOf('.');
        if (dot <= 0 || dot == text.length() - 1) {
            return "";
        }
        return text.substring(dot + 1).toLowerCase(Locale.ROOT);
    }
}
