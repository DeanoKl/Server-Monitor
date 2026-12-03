package com.servermonitor.discord;

/**
 * Routes let operators send security, activity, and filesystem traffic to
 * separate Discord webhooks while retaining one shared bounded queue.
 */
public enum NotificationRoute {
    DEFAULT("default"),
    SECURITY("security"),
    ACTIVITY("activity"),
    FILESYSTEM("filesystem");

    private final String key;

    NotificationRoute(String key) {
        this.key = key;
    }

    public String key() {
        return key;
    }
}
