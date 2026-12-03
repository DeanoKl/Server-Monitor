package com.servermonitor.filesystem;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PathFilterTest {
    @TempDir
    Path root;

    @Test
    void ignoresPrefixesGlobsAndExtensionsButNotUnrelatedFiles() {
        PathFilter filter = new PathFilter(root,
                List.of("logs/", "plugins/Test/*.jar", "private/", "world/region/"),
                Set.of(".lock", ".tmp"));

        assertTrue(filter.isIgnored(root.resolve("logs/latest.log")));
        assertTrue(filter.isIgnored(root.resolve("plugins/Test/Test.jar")));
        assertTrue(filter.isIgnored(root.resolve("private/notes.txt")));
        assertTrue(filter.isIgnored(root.resolve("world/region/r.0.0.mca")));
        assertTrue(filter.isIgnored(root.resolve("temporary.tmp")));
        assertTrue(filter.isIgnored(root.resolve("session.lock")));

        assertFalse(filter.isIgnored(root.resolve("plugins/Test/config.yml")));
        assertFalse(filter.isIgnored(root.resolve("world/level.dat")));
        assertFalse(filter.isIgnored(root.resolve("server.properties")));
    }

    @Test
    void alwaysExcludesItsOwnCacheAndSpoolDirectories() {
        PathFilter filter = new PathFilter(root, List.of(), Set.of());
        assertTrue(filter.isIgnored(root.resolve("plugins/ServerMonitor/cache/baseline.dat")));
        assertTrue(filter.isIgnored(root.resolve("plugins/ServerMonitor/spool/one.json")));
        assertFalse(filter.isIgnored(root.resolve("plugins/ServerMonitor/config.yml")));
    }
}
