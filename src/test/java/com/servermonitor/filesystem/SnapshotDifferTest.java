package com.servermonitor.filesystem;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SnapshotDifferTest {
    @TempDir
    Path root;

    private SnapshotDiffer differ() {
        return new SnapshotDiffer(root, new FileCategorizer(root));
    }

    @Test
    void detectsFileRenameByFileKey() {
        SnapshotDiffer differ = differ();
        Map<Path, FileSnapshot> before = new LinkedHashMap<>();
        Map<Path, FileSnapshot> after = new LinkedHashMap<>();
        Path oldFile = root.resolve("world/old.dat");
        Path newFile = root.resolve("world/new.dat");
        FileSnapshot snapshot = new FileSnapshot(oldFile, false, 10, 100, "key-1", "abc");
        before.put(oldFile, snapshot);
        after.put(newFile, snapshot.withPath(newFile));

        SnapshotDiffer.DiffResult result = differ.diff(before, after);

        assertEquals(1, result.events().size());
        assertEquals(ChangeType.FILE_RENAMED, result.events().get(0).type());
        assertEquals(oldFile, result.events().get(0).oldPath());
        assertEquals(newFile, result.events().get(0).path());
    }

    @Test
    void detectsDirectoryRenameAndSuppressesDescendantNoise() {
        SnapshotDiffer differ = differ();
        Map<Path, FileSnapshot> before = new LinkedHashMap<>();
        Map<Path, FileSnapshot> after = new LinkedHashMap<>();
        Path oldDir = root.resolve("world/old");
        Path newDir = root.resolve("world/new");
        Path oldChild = oldDir.resolve("region.mca");
        Path newChild = newDir.resolve("region.mca");
        before.put(oldDir, new FileSnapshot(oldDir, true, 0, 50, "dir-key", null));
        before.put(oldChild, new FileSnapshot(oldChild, false, 12, 50, "file-key", "hash"));
        after.put(newDir, new FileSnapshot(newDir, true, 0, 50, "dir-key", null));
        after.put(newChild, new FileSnapshot(newChild, false, 12, 50, "file-key", "hash"));

        SnapshotDiffer.DiffResult result = differ.diff(before, after);

        assertEquals(1, result.events().size());
        assertEquals(ChangeType.DIRECTORY_RENAMED, result.events().get(0).type());
        assertEquals(oldDir, result.events().get(0).oldPath());
        assertEquals(1, result.events().get(0).affectedEntries());
    }

    @Test
    void reportsModificationWhenOnlyContentHashChanges() {
        SnapshotDiffer differ = differ();
        Path file = root.resolve("server.properties");
        FileSnapshot before = new FileSnapshot(file, false, 10, 100, "same", "before");
        FileSnapshot after = new FileSnapshot(file, false, 10, 100, "same", "after");
        SnapshotDiffer.DiffResult result = differ.diff(Map.of(file, before), Map.of(file, after));
        assertEquals(1, result.events().size());
        assertEquals(ChangeType.FILE_MODIFIED, result.events().get(0).type());
        assertTrue(result.events().get(0).hashBefore().equals("before"));
        assertTrue(result.events().get(0).hashAfter().equals("after"));
    }
    @Test
    void detectsDirectoryRenameWithoutFileKeysUsingExactTreeSignature() {
        SnapshotDiffer differ = differ();
        java.util.Map<Path, FileSnapshot> before = new java.util.LinkedHashMap<>();
        java.util.Map<Path, FileSnapshot> after = new java.util.LinkedHashMap<>();
        Path oldDir = root.resolve("world/old");
        Path newDir = root.resolve("world/new");
        Path oldChild = oldDir.resolve("region.mca");
        Path newChild = newDir.resolve("region.mca");
        before.put(oldDir, new FileSnapshot(oldDir, true, 0, 50, null, null));
        before.put(oldChild, new FileSnapshot(oldChild, false, 12, 100, null, null));
        after.put(newDir, new FileSnapshot(newDir, true, 0, 60, null, null));
        after.put(newChild, new FileSnapshot(newChild, false, 12, 100, null, null));

        SnapshotDiffer.DiffResult result = differ.diff(before, after);

        assertEquals(1, result.events().size());
        assertEquals(ChangeType.DIRECTORY_RENAMED, result.events().get(0).type());
        assertEquals(oldDir, result.events().get(0).oldPath());
        assertEquals(newDir, result.events().get(0).path());
    }

    @Test
    void reportsOneRenameForWholeNestedTreeWithoutDuplicateChildRenames() {
        SnapshotDiffer differ = differ();
        java.util.Map<Path, FileSnapshot> before = new java.util.LinkedHashMap<>();
        java.util.Map<Path, FileSnapshot> after = new java.util.LinkedHashMap<>();
        Path oldRoot = root.resolve("plugins/old");
        Path newRoot = root.resolve("plugins/new");
        Path oldSub = oldRoot.resolve("data");
        Path newSub = newRoot.resolve("data");
        Path oldFile = oldSub.resolve("state.yml");
        Path newFile = newSub.resolve("state.yml");
        before.put(oldRoot, new FileSnapshot(oldRoot, true, 0, 50, null, null));
        before.put(oldSub, new FileSnapshot(oldSub, true, 0, 50, null, null));
        before.put(oldFile, new FileSnapshot(oldFile, false, 5, 50, null, "hash"));
        after.put(newRoot, new FileSnapshot(newRoot, true, 0, 60, null, null));
        after.put(newSub, new FileSnapshot(newSub, true, 0, 60, null, null));
        after.put(newFile, new FileSnapshot(newFile, false, 5, 50, null, "hash"));

        SnapshotDiffer.DiffResult result = differ.diff(before, after);

        assertEquals(1, result.events().size());
        assertEquals(ChangeType.DIRECTORY_RENAMED, result.events().get(0).type());
        assertEquals(oldRoot, result.events().get(0).oldPath());
        assertEquals(newRoot, result.events().get(0).path());
        assertEquals(2, result.events().get(0).affectedEntries());
    }

    @Test
    void reportsOneRenameForWholeNestedTreeByFileKey() {
        SnapshotDiffer differ = differ();
        java.util.Map<Path, FileSnapshot> before = new java.util.LinkedHashMap<>();
        java.util.Map<Path, FileSnapshot> after = new java.util.LinkedHashMap<>();
        Path oldRoot = root.resolve("plugins/old");
        Path newRoot = root.resolve("plugins/new");
        Path oldSub = oldRoot.resolve("data");
        Path newSub = newRoot.resolve("data");
        before.put(oldRoot, new FileSnapshot(oldRoot, true, 0, 50, "dir-root", null));
        before.put(oldSub, new FileSnapshot(oldSub, true, 0, 50, "dir-sub", null));
        after.put(newRoot, new FileSnapshot(newRoot, true, 0, 60, "dir-root", null));
        after.put(newSub, new FileSnapshot(newSub, true, 0, 60, "dir-sub", null));

        SnapshotDiffer.DiffResult result = differ.diff(before, after);

        assertEquals(1, result.events().size());
        assertEquals(ChangeType.DIRECTORY_RENAMED, result.events().get(0).type());
        assertEquals(oldRoot, result.events().get(0).oldPath());
        assertEquals(newRoot, result.events().get(0).path());
    }

    @Test
    void reportsFileReplacedByDirectoryAsDeletionAndCreation() {
        SnapshotDiffer differ = differ();
        Path path = root.resolve("plugins/Example/replaced");
        FileSnapshot file = new FileSnapshot(path, false, 10, 100, "old-file", "hash");
        FileSnapshot directory = new FileSnapshot(path, true, 0, 200, "new-dir", null);

        SnapshotDiffer.DiffResult result = differ.diff(Map.of(path, file), Map.of(path, directory));

        assertEquals(2, result.events().size());
        assertTrue(result.events().stream().anyMatch(e -> e.type() == ChangeType.FILE_DELETED));
        assertTrue(result.events().stream().anyMatch(e -> e.type() == ChangeType.DIRECTORY_CREATED));
        assertTrue(result.events().stream().noneMatch(e -> e.type().isRename()));
    }

    @Test
    void reportsDirectoryReplacedByFileAsOneDeletionAndCreation() {
        SnapshotDiffer differ = differ();
        Path path = root.resolve("plugins/Example/replaced");
        Path child = path.resolve("data.yml");
        Map<Path, FileSnapshot> before = new LinkedHashMap<>();
        before.put(path, new FileSnapshot(path, true, 0, 100, "old-dir", null));
        before.put(child, new FileSnapshot(child, false, 5, 100, "old-child", "hash"));
        FileSnapshot file = new FileSnapshot(path, false, 7, 200, "new-file", "newhash");

        SnapshotDiffer.DiffResult result = differ.diff(before, Map.of(path, file));

        assertEquals(2, result.events().size());
        assertTrue(result.events().stream().anyMatch(e -> e.type() == ChangeType.DIRECTORY_DELETED
                && e.affectedEntries() == 1));
        assertTrue(result.events().stream().anyMatch(e -> e.type() == ChangeType.FILE_CREATED));
        assertTrue(result.events().stream().noneMatch(e -> e.type() == ChangeType.FILE_DELETED));
    }

}
