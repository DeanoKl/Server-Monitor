package com.servermonitor.filesystem;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Normalizes and applies ignore.paths / ignore.extensions. Matching is done on
 * portable '/'-separated relative paths. A non-glob path ignores that path and
 * everything below it, which makes directory exclusions predictable.
 */
public final class PathFilter {
    private static final boolean CASE_INSENSITIVE =
            System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

    private final Path root;
    private final List<Rule> rules;
    private final Set<String> extensions;

    public PathFilter(Path root, Collection<String> ignoredPaths, Collection<String> ignoredExtensions) {
        this.root = root.toAbsolutePath().normalize();
        Set<String> merged = new LinkedHashSet<>();
        if (ignoredPaths != null) {
            merged.addAll(ignoredPaths);
        }
        // Never register or hash our own volatile data. Keep config.yml and the
        // plugin JAR itself monitored, since those are meaningful changes.
        merged.add("plugins/ServerMonitor/cache");
        merged.add("plugins/ServerMonitor/spool");
        merged.add("plugins/ServerMonitor/tmp");
        merged.add("plugins/ServerMonitor/logs");
        merged.add("plugins/ServerMonitor/*.log");

        List<Rule> parsed = new ArrayList<>();
        for (String raw : merged) {
            String normalized = normalizeRelativePattern(raw);
            if (!normalized.isBlank()) {
                parsed.add(new Rule(normalized));
            }
        }
        this.rules = List.copyOf(parsed);

        Set<String> ext = new LinkedHashSet<>();
        if (ignoredExtensions != null) {
            for (String value : ignoredExtensions) {
                if (value == null || value.isBlank()) {
                    continue;
                }
                String normalized = value.trim().toLowerCase(Locale.ROOT);
                ext.add(normalized.startsWith(".") ? normalized : "." + normalized);
            }
        }
        this.extensions = Set.copyOf(ext);
    }

    public Path root() {
        return root;
    }

    public boolean isIgnored(Path absolutePath) {
        Path normalized = absolutePath.toAbsolutePath().normalize();
        if (!normalized.startsWith(root)) {
            return true;
        }
        Path relativePath = root.relativize(normalized);
        String relative = relativePath.toString().replace('\\', '/');
        if (relative.isBlank()) {
            return false;
        }
        if (relative.startsWith("../") || relative.equals("..")) {
            return true;
        }
        int dot = relative.lastIndexOf('.');
        int slash = relative.lastIndexOf('/');
        if (dot > slash && dot >= 0) {
            String extension = relative.substring(dot).toLowerCase(Locale.ROOT);
            if (extensions.contains(extension)) {
                return true;
            }
        }
        for (Rule rule : rules) {
            if (rule.matches(relative)) {
                return true;
            }
        }
        return false;
    }

    public boolean isIgnoredDirectory(Path absolutePath) {
        return isIgnored(absolutePath);
    }

    public static String normalizeRelativePattern(String value) {
        if (value == null) {
            return "";
        }
        String normalized = value.trim().replace('\\', '/');
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        normalized = normalized.replaceAll("/{2,}", "/");
        String[] parts = normalized.split("/");
        StringBuilder cleaned = new StringBuilder();
        for (String part : parts) {
            if (part.isEmpty() || part.equals(".")) {
                continue;
            }
            if (part.equals("..")) {
                return "";
            }
            if (cleaned.length() > 0) {
                cleaned.append('/');
            }
            cleaned.append(part);
        }
        return cleaned.toString();
    }

    private static final class Rule {
        private final String raw;
        private final Pattern glob;
        private final boolean plain;

        private Rule(String raw) {
            this.raw = raw;
            this.plain = !(raw.contains("*") || raw.contains("?"));
            this.glob = plain ? null : compileGlob(raw);
        }

        private boolean matches(String relative) {
            if (plain) {
                if (relative.equals(raw) || relative.startsWith(raw + "/")) {
                    return true;
                }
                return CASE_INSENSITIVE && (relative.equalsIgnoreCase(raw)
                        || relative.toLowerCase(Locale.ROOT).startsWith(raw.toLowerCase(Locale.ROOT) + "/"));
            }
            String[] parts = relative.split("/");
            StringBuilder candidate = new StringBuilder();
            if (glob.matcher(relative).matches()) {
                return true;
            }
            for (String part : parts) {
                if (candidate.length() > 0) {
                    candidate.append('/');
                }
                candidate.append(part);
                if (glob.matcher(candidate).matches()) {
                    return true;
                }
            }
            return false;
        }

        private static Pattern compileGlob(String glob) {
            StringBuilder regex = new StringBuilder();
            for (int i = 0; i < glob.length(); i++) {
                char c = glob.charAt(i);
                switch (c) {
                    case '*' -> {
                        if (i + 1 < glob.length() && glob.charAt(i + 1) == '*') {
                            if (i + 2 < glob.length() && glob.charAt(i + 2) == '/') {
                                // "**/" also matches zero directories.
                                regex.append("(?:.*/)?");
                                i += 2;
                            } else {
                                regex.append(".*");
                                i++;
                            }
                        } else {
                            regex.append("[^/]*");
                        }
                    }
                    case '?' -> regex.append("[^/]");
                    case '.', '(', ')', '+', '|', '^', '$', '@', '%', '{', '}', '[', ']', '\\' ->
                            regex.append('\\').append(c);
                    default -> regex.append(c);
                }
            }
            int flags = Pattern.UNICODE_CASE;
            if (CASE_INSENSITIVE) {
                flags |= Pattern.CASE_INSENSITIVE;
            }
            return Pattern.compile("^" + regex + "$", flags);
        }
    }
}
