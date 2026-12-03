package com.servermonitor.filesystem;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

class FileCategorizerTest {
    @TempDir
    Path root;

    @Test
    void classifiesSecurityPluginWorldAndDataPaths() {
        FileCategorizer categorizer = new FileCategorizer(root);
        categorizer.registerWorld("survival");

        assertEquals(FileCategory.SECURITY, categorizer.categoryOf(root.resolve("ops.json")));
        assertEquals(FileCategory.CONFIGURATION, categorizer.categoryOf(root.resolve("server.properties")));
        assertEquals(FileCategory.PLUGIN, categorizer.categoryOf(root.resolve("plugins/Essentials/Essentials.jar")));
        assertEquals(FileCategory.PLUGIN_DATA, categorizer.categoryOf(root.resolve("plugins/Essentials/config.yml")));
        assertEquals(FileCategory.WORLD, categorizer.categoryOf(root.resolve("survival/level.dat")));
        assertEquals(FileCategory.PLAYER_DATA, categorizer.categoryOf(root.resolve("survival/playerdata/abc.dat")));
        assertEquals(FileCategory.SERVER, categorizer.categoryOf(root.resolve("unknown.bin")));
    }

    @Test
    void extractsExtensionsConservatively() {
        assertEquals("jar", FileCategorizer.extension(root.resolve("a.jar")));
        assertEquals("", FileCategorizer.extension(root.resolve(".hidden")));
        assertEquals("", FileCategorizer.extension(root.resolve("noextension")));
    }
}
