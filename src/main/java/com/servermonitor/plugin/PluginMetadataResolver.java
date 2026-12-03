package com.servermonitor.plugin;

import com.servermonitor.filesystem.FileCategorizer;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Resolves plugin JAR metadata without loading classes. Reads MANIFEST.MF,
 * plugin.yml, or paper-plugin.yml with strict size limits and caches by
 * size/modified time. Deleted JARs fall back to the last known metadata.
 */
public final class PluginMetadataResolver {
    private static final long MAX_DESCRIPTOR_BYTES = 256L * 1024L;
    private static final long MAX_JAR_BYTES = 256L * 1024L * 1024L;
    private static final long CACHE_TTL_NANOS = 10L * 60L * 1_000_000_000L;

    private final Path root;
    private final FileCategorizer categorizer;
    private final Logger logger;
    private final Map<Path, CachedMetadata> cache = new ConcurrentHashMap<>();
    private final Map<String, Boolean> enabledPlugins = new ConcurrentHashMap<>();

    public PluginMetadataResolver(Path root, FileCategorizer categorizer, Logger logger) {
        this.root = root.toAbsolutePath().normalize();
        this.categorizer = categorizer;
        this.logger = logger;
    }

    public PluginMetadata resolve(Path jar, boolean allowDeleted) {
        if (jar == null) {
            return null;
        }
        Path normalized = jar.toAbsolutePath().normalize();
        Path fileName = normalized.getFileName();
        if (fileName == null || !fileName.toString().toLowerCase(Locale.ROOT).endsWith(".jar")) {
            return null;
        }
        try {
            if (Files.isRegularFile(normalized, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                BasicFileAttributes attrs = Files.readAttributes(normalized, BasicFileAttributes.class,
                        java.nio.file.LinkOption.NOFOLLOW_LINKS);
                if (attrs.size() > MAX_JAR_BYTES) {
                    return fromFilename(normalized);
                }
                CachedMetadata cached = cache.get(normalized);
                if (cached != null && cached.size == attrs.size()
                        && cached.modified == attrs.lastModifiedTime().toMillis()
                        && System.nanoTime() - cached.readAtNanos < CACHE_TTL_NANOS) {
                    return cached.metadata;
                }
                PluginMetadata metadata = readMetadata(normalized);
                if (metadata == null) {
                    metadata = fromFilename(normalized);
                }
                if (metadata != null) {
                    if (cache.size() > 4096) {
                        cache.clear();
                    }
                    cache.put(normalized, new CachedMetadata(attrs.size(),
                            attrs.lastModifiedTime().toMillis(), System.nanoTime(), metadata));
                }
                return metadata;
            }
        } catch (IOException e) {
            logger.log(Level.FINE, "Unable to read plugin JAR metadata: " + e.getMessage());
        }
        if (allowDeleted) {
            CachedMetadata cached = cache.get(normalized);
            if (cached != null) {
                return cached.metadata;
            }
            return fromFilename(normalized);
        }
        return null;
    }

    private PluginMetadata readMetadata(Path jar) {
        try (JarFile archive = new JarFile(jar.toFile(), false)) {
            String name = null;
            String version = null;
            // The plugin descriptor is authoritative. Manifest titles are often
            // build-tool metadata and do not necessarily match the plugin name.
            Descriptor descriptor = readDescriptor(archive, "paper-plugin.yml");
            if (descriptor == null) {
                descriptor = readDescriptor(archive, "plugin.yml");
            }
            if (descriptor != null) {
                name = descriptor.name;
                version = "unknown".equals(descriptor.version) ? null : descriptor.version;
            }
            Manifest manifest = readManifest(archive);
            if (manifest != null) {
                Attributes attributes = manifest.getMainAttributes();
                if (name == null) {
                    name = clean(attributes.getValue("Implementation-Title"));
                }
                if (name == null) {
                    name = clean(attributes.getValue("Specification-Title"));
                }
                if (version == null) {
                    version = clean(attributes.getValue("Implementation-Version"));
                }
                if (version == null) {
                    version = clean(attributes.getValue("Specification-Version"));
                }
            }
            if (name == null) {
                return null;
            }
            if (version == null) {
                version = "unknown";
            }
            return new PluginMetadata(name, version, jar.getFileName().toString());
        } catch (IOException | SecurityException e) {
            logger.log(Level.FINE, "Unable to open plugin JAR: " + e.getMessage());
            return null;
        }
    }

    private static Manifest readManifest(JarFile archive) {
        JarEntry entry = archive.getJarEntry(JarFile.MANIFEST_NAME);
        if (entry == null || entry.isDirectory()
                || (entry.getSize() >= 0 && entry.getSize() > MAX_DESCRIPTOR_BYTES)) {
            return null;
        }
        try (InputStream input = archive.getInputStream(entry)) {
            byte[] bytes = input.readNBytes((int) MAX_DESCRIPTOR_BYTES + 1);
            if (bytes.length > MAX_DESCRIPTOR_BYTES) {
                return null;
            }
            return new Manifest(new ByteArrayInputStream(bytes));
        } catch (IOException e) {
            return null;
        }
    }

    private static Descriptor readDescriptor(JarFile archive, String entryName) {
        JarEntry entry = archive.getJarEntry(entryName);
        if (entry == null || entry.isDirectory() || entry.getSize() > MAX_DESCRIPTOR_BYTES) {
            return null;
        }
        String name = null;
        String version = null;
        try (InputStream input = archive.getInputStream(entry)) {
            // JarEntry#getSize can be -1 for a crafted archive. Enforce a hard
            // byte limit instead of trusting the declared uncompressed size.
            byte[] bytes = input.readNBytes((int) MAX_DESCRIPTOR_BYTES + 1);
            if (bytes.length > MAX_DESCRIPTOR_BYTES) {
                return null;
            }
            String text = new String(bytes, StandardCharsets.UTF_8);
            if (!text.isEmpty() && text.charAt(0) == '\uFEFF') {
                text = text.substring(1);
            }
            String[] lines = text.split("\\R", 2001);
            for (int index = 0; index < lines.length && index < 2000; index++) {
                String line = lines[index];
                if (line.startsWith("name:") && name == null) {
                    name = clean(unquote(line.substring(5).trim()));
                } else if (line.startsWith("version:") && version == null) {
                    version = clean(unquote(line.substring(8).trim()));
                }
                if (name != null && version != null) {
                    break;
                }
            }
        } catch (IOException e) {
            return null;
        }
        if (name == null) {
            return null;
        }
        return new Descriptor(name, version == null ? "unknown" : version);
    }

    private static String unquote(String value) {
        if (value.length() >= 2
                && ((value.charAt(0) == '"' && value.charAt(value.length() - 1) == '"')
                || (value.charAt(0) == '\'' && value.charAt(value.length() - 1) == '\''))) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }

    private static String clean(String value) {
        if (value == null) {
            return null;
        }
        String text = value.replaceAll("[\\r\\n\\t]", " ").strip();
        if (text.isBlank() || text.length() > 96) {
            return null;
        }
        return text;
    }

    public PluginMetadata fromFilename(Path jar) {
        String name = jar.getFileName().toString();
        if (name.toLowerCase(Locale.ROOT).endsWith(".jar")) {
            name = name.substring(0, name.length() - 4);
        }
        name = name.strip();
        if (name.isBlank()) {
            return null;
        }
        if (name.length() > 96) {
            name = name.substring(0, 96);
        }
        return new PluginMetadata(name, "unknown", jar.getFileName().toString());
    }

    public void markEnabled(String pluginName) {
        if (pluginName != null && !pluginName.isBlank()) {
            enabledPlugins.put(pluginName.toLowerCase(Locale.ROOT), Boolean.TRUE);
        }
    }

    public void markDisabled(String pluginName) {
        if (pluginName != null && !pluginName.isBlank()) {
            enabledPlugins.remove(pluginName.toLowerCase(Locale.ROOT));
        }
    }

    public boolean isEnabled(String pluginName) {
        return pluginName != null && enabledPlugins.containsKey(pluginName.toLowerCase(Locale.ROOT));
    }

    public String ownerPluginFolder(Path path) {
        String folder = categorizer.pluginFolder(path);
        if (folder == null) {
            return null;
        }
        for (CachedMetadata cached : cache.values()) {
            if (cached.metadata.name.equalsIgnoreCase(folder)) {
                return cached.metadata.name;
            }
        }
        return folder;
    }

    public record PluginMetadata(String name, String version, String jarName) {
    }

    private record Descriptor(String name, String version) {
    }

    private record CachedMetadata(long size, long modified, long readAtNanos, PluginMetadata metadata) {
    }
}
