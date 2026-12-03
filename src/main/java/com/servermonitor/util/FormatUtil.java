package com.servermonitor.util;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * Small formatting helpers shared by embeds and commands.
 */
public final class FormatUtil {
    private static final DateTimeFormatter TIMESTAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(ZoneId.systemDefault());

    private FormatUtil() {
    }

    public static String bytes(Long value) {
        if (value == null) {
            return "—";
        }
        long bytes = Math.max(0L, value);
        if (bytes < 1024L) {
            return bytes + " B";
        }
        double kib = bytes / 1024.0;
        if (kib < 1024.0) {
            return String.format(Locale.ROOT, "%.1f KiB", kib);
        }
        double mib = kib / 1024.0;
        if (mib < 1024.0) {
            return String.format(Locale.ROOT, "%.2f MiB", mib);
        }
        return String.format(Locale.ROOT, "%.2f GiB", mib / 1024.0);
    }

    public static String timestamp(Instant instant) {
        return instant == null ? "—" : TIMESTAMP.format(instant);
    }

    public static String iso(Instant instant) {
        return instant == null ? "—" : DateTimeFormatter.ISO_INSTANT.format(instant);
    }

    public static String hash(String value) {
        return value == null || value.isBlank() ? "—" : value;
    }

    public static String duration(long millis) {
        if (millis < 1000L) {
            return millis + " ms";
        }
        long seconds = millis / 1000L;
        if (seconds < 60L) {
            return seconds + " s";
        }
        long minutes = seconds / 60L;
        long remainder = seconds % 60L;
        return minutes + " min " + remainder + " s";
    }
}
