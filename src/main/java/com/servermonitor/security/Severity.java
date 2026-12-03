package com.servermonitor.security;

import java.util.Locale;

/**
 * Severity levels used by security classification and Discord embeds.
 */
public enum Severity {
    INFO,
    WARNING,
    HIGH,
    CRITICAL;

    public static Severity parse(String value, Severity fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            return fallback;
        }
    }

    public boolean atLeast(Severity other) {
        return ordinal() >= other.ordinal();
    }
}
