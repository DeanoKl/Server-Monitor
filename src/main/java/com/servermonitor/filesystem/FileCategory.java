package com.servermonitor.filesystem;

/**
 * Logical category of a monitored path. Categories drive notification filtering
 * and the default security classification.
 */
public enum FileCategory {
    SERVER("Server file"),
    CONFIGURATION("Configuration"),
    PLUGIN("Plugin JAR"),
    PLUGIN_DATA("Plugin data"),
    WORLD("World file"),
    PLAYER_DATA("Player data"),
    SECURITY("Security file"),
    LOG("Log file"),
    CACHE("Cache"),
    OTHER("Other");

    private final String display;

    FileCategory(String display) {
        this.display = display;
    }

    public String display() {
        return display;
    }

    public boolean isWorldLike() {
        return this == WORLD || this == PLAYER_DATA;
    }
}
