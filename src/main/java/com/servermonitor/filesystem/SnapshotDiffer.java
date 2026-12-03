package com.servermonitor.filesystem;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Compares two snapshots. Renames are only inferred when filesystem identity
 * (fileKey) matches, or when a file's SHA-256, size and modification time all
 * match. This avoids guessing an actor and avoids false rename reports when
 * the evidence is insufficient.
 */
public final class SnapshotDiffer {
    private final Path root;
    private final FileCategorizer categorizer;

    public SnapshotDiffer(Path root, FileCategorizer categorizer) {
        this.root = root.toAbsolutePath().normalize();
        this.categorizer = categorizer;
    }

    public DiffResult diff(Map<Path, FileSnapshot> previous, Map<Path, FileSnapshot> current) {
        Objects.requireNonNull(previous, "previous");
        Objects.requireNonNull(current, "current");
        List<FileChangeEvent> events = new ArrayList<>();
        Set<Path> removed = new LinkedHashSet<>();
        Set<Path> added = new LinkedHashSet<>();
        Set<Path> typeChanged = new LinkedHashSet<>();

        for (Path path : previous.keySet()) {
            if (!current.containsKey(path)) {
                removed.add(path);
            }
        }
        for (Path path : current.keySet()) {
            if (!previous.containsKey(path)) {
                added.add(path);
            }
        }
        // A file replaced by a directory (or vice versa) is a real deletion
        // and creation, not a metadata-only modification. Forcing both sides
        // into the diff makes the replacement visible; rename matching below
        // must not pair either side with an unrelated file or directory.
        for (Map.Entry<Path, FileSnapshot> entry : previous.entrySet()) {
            FileSnapshot now = current.get(entry.getKey());
            if (now != null && entry.getValue().directory() != now.directory()) {
                removed.add(entry.getKey());
                added.add(entry.getKey());
                typeChanged.add(entry.getKey());
            }
        }

        Map<Path, FileSnapshot> removedMap = new LinkedHashMap<>();
        for (Path path : removed) {
            removedMap.put(path, previous.get(path));
        }
        Map<Path, FileSnapshot> addedMap = new LinkedHashMap<>();
        for (Path path : added) {
            addedMap.put(path, current.get(path));
        }

        List<Path> deletedPrefixes = new ArrayList<>();

        // 1. Directory renames. Matching identity is the only safe signal.
        Map<Path, FileSnapshot> removedDirCandidates = topLevelDirectories(removedMap);
        Map<Path, FileSnapshot> addedDirCandidates = topLevelDirectories(addedMap);
        Map<String, List<Path>> removedDirsByKey = groupByFileKey(removedDirCandidates, true);
        Map<String, List<Path>> addedDirsByKey = groupByFileKey(addedDirCandidates, true);
        for (Map.Entry<String, List<Path>> entry : removedDirsByKey.entrySet()) {
            List<Path> addedPaths = addedDirsByKey.get(entry.getKey());
            if (addedPaths == null) {
                continue;
            }
            for (Path oldPath : entry.getValue()) {
                if (!removedMap.containsKey(oldPath)) {
                    continue;
                }
                Path newPath = firstAvailable(addedPaths, addedMap);
                if (newPath == null || !addedMap.containsKey(newPath)) {
                    continue;
                }
                if (!removedMap.containsKey(oldPath)) {
                    continue;
                }
                if (typeChanged.contains(oldPath) || typeChanged.contains(newPath)
                        || underAny(oldPath, deletedPrefixes) || underAny(newPath, deletedPrefixes)) {
                    continue;
                }
                int affected = countUnder(previous, oldPath);
                removedMap.remove(oldPath);
                addedMap.remove(newPath);
                removed.remove(oldPath);
                added.remove(newPath);
                deletedPrefixes.add(oldPath);
                // Suppress descendant add/remove noise; the current snapshot is
                // authoritative for all paths after the rename is applied.
                removeUnder(removedMap, oldPath);
                removeUnder(addedMap, newPath);
                events.add(FileChangeEvent.builder(ChangeType.DIRECTORY_RENAMED, newPath)
                        .oldPath(oldPath)
                        .directory(true)
                        .category(categorizer.categoryOf(newPath))
                        .timestamp(Instant.now())
                        .affectedEntries(affected)
                        .build());
            }
        }

        // 1b. Directory renames on filesystems without a stable fileKey.
        // Only an exact descendant tree signature is accepted (relative names,
        // file sizes, modification times and hashes where available). A copied
        // tree with identical contents is indistinguishable from a rename, so
        // this is deliberately reported as a rename rather than a deletion
        // followed by a creation.
        Map<String, List<Path>> removedDirsByTree = groupByTreeSignature(removedMap, removedDirCandidates.keySet());
        Map<String, List<Path>> addedDirsByTree = groupByTreeSignature(addedMap, addedDirCandidates.keySet());
        for (Map.Entry<String, List<Path>> entry : removedDirsByTree.entrySet()) {
            List<Path> addedPaths = addedDirsByTree.get(entry.getKey());
            if (addedPaths == null) {
                continue;
            }
            for (Path oldPath : entry.getValue()) {
                if (!removedMap.containsKey(oldPath)) {
                    continue;
                }
                Path newPath = firstAvailable(addedPaths, addedMap);
                if (newPath == null || !addedMap.containsKey(newPath)) {
                    continue;
                }
                if (typeChanged.contains(oldPath) || typeChanged.contains(newPath)
                        || underAny(oldPath, deletedPrefixes) || underAny(newPath, deletedPrefixes)) {
                    continue;
                }
                int affected = countUnder(previous, oldPath);
                if (affected <= 0) {
                    continue;
                }
                removedMap.remove(oldPath);
                addedMap.remove(newPath);
                removed.remove(oldPath);
                added.remove(newPath);
                deletedPrefixes.add(oldPath);
                removeUnder(removedMap, oldPath);
                removeUnder(addedMap, newPath);
                events.add(FileChangeEvent.builder(ChangeType.DIRECTORY_RENAMED, newPath)
                        .oldPath(oldPath)
                        .directory(true)
                        .category(categorizer.categoryOf(newPath))
                        .timestamp(Instant.now())
                        .affectedEntries(affected)
                        .build());
            }
        }

        // 2. File renames by inode/fileKey.
        Map<String, List<Path>> removedFilesByKey = groupByFileKey(removedMap, false);
        Map<String, List<Path>> addedFilesByKey = groupByFileKey(addedMap, false);
        for (Map.Entry<String, List<Path>> entry : removedFilesByKey.entrySet()) {
            List<Path> addedPaths = addedFilesByKey.get(entry.getKey());
            if (addedPaths == null) {
                continue;
            }
            for (Path oldPath : entry.getValue()) {
                if (!removedMap.containsKey(oldPath)) {
                    continue;
                }
                Path newPath = firstAvailable(addedPaths, addedMap);
                if (newPath == null || !addedMap.containsKey(newPath)) {
                    continue;
                }
                if (typeChanged.contains(oldPath) || typeChanged.contains(newPath)) {
                    continue;
                }
                removedMap.remove(oldPath);
                addedMap.remove(newPath);
                removed.remove(oldPath);
                added.remove(newPath);
                events.add(renameEvent(previous.get(oldPath), current.get(newPath), oldPath, newPath));
            }
        }

        // 3. Conservative hash fallback for filesystems that do not expose a
        // stable fileKey. All three signals must match.
        Map<HashSignature, List<Path>> removedByHash = groupByHash(removedMap, false);
        Map<HashSignature, List<Path>> addedByHash = groupByHash(addedMap, false);
        for (Map.Entry<HashSignature, List<Path>> entry : removedByHash.entrySet()) {
            List<Path> addedPaths = addedByHash.get(entry.getKey());
            if (addedPaths == null) {
                continue;
            }
            for (Path oldPath : entry.getValue()) {
                if (!removedMap.containsKey(oldPath)) {
                    continue;
                }
                Path newPath = firstAvailable(addedPaths, addedMap);
                if (newPath == null || !addedMap.containsKey(newPath)) {
                    continue;
                }
                if (typeChanged.contains(oldPath) || typeChanged.contains(newPath)) {
                    continue;
                }
                removedMap.remove(oldPath);
                addedMap.remove(newPath);
                removed.remove(oldPath);
                added.remove(newPath);
                events.add(renameEvent(previous.get(oldPath), current.get(newPath), oldPath, newPath));
            }
        }

        // 4. Deletions. Emit one event for a deleted directory tree and skip
        // its descendants, keeping the Discord feed readable during large
        // directory removals.
        List<Path> remainingRemoved = new ArrayList<>(removedMap.keySet());
        remainingRemoved.sort(Comparator.comparingInt(Path::getNameCount));
        for (Path path : remainingRemoved) {
            if (!removedMap.containsKey(path) || underAny(path, deletedPrefixes)) {
                continue;
            }
            FileSnapshot old = removedMap.get(path);
            if (old == null) {
                continue;
            }
            if (old.directory()) {
                int affected = countUnder(previous, path);
                deletedPrefixes.add(path);
                removeUnder(removedMap, path);
                events.add(FileChangeEvent.builder(ChangeType.DIRECTORY_DELETED, path)
                        .directory(true)
                        .category(categorizer.categoryOf(path))
                        .timestamp(Instant.now())
                        .affectedEntries(affected)
                        .build());
            } else {
                removedMap.remove(path);
                events.add(FileChangeEvent.builder(ChangeType.FILE_DELETED, path)
                        .directory(false)
                        .category(categorizer.categoryOf(path))
                        .timestamp(Instant.now())
                        .sizeBefore(old.size())
                        .hashBefore(old.sha256())
                        .fileModifiedAt(old.lastModifiedMillis())
                        .extension(FileCategorizer.extension(path))
                        .build());
            }
        }

        // 5. Additions.
        List<Path> remainingAdded = new ArrayList<>(addedMap.keySet());
        remainingAdded.sort(Comparator.comparingInt(Path::getNameCount));
        for (Path path : remainingAdded) {
            FileSnapshot now = addedMap.get(path);
            if (now == null) {
                continue;
            }
            if (now.directory()) {
                events.add(FileChangeEvent.builder(ChangeType.DIRECTORY_CREATED, path)
                        .directory(true)
                        .category(categorizer.categoryOf(path))
                        .timestamp(Instant.now())
                        .build());
            } else {
                events.add(FileChangeEvent.builder(ChangeType.FILE_CREATED, path)
                        .directory(false)
                        .category(categorizer.categoryOf(path))
                        .timestamp(Instant.now())
                        .sizeAfter(now.size())
                        .hashAfter(now.sha256())
                        .fileModifiedAt(now.lastModifiedMillis())
                        .extension(FileCategorizer.extension(path))
                        .build());
            }
        }

        // 6. Content/metadata modifications.
        for (Map.Entry<Path, FileSnapshot> entry : current.entrySet()) {
            FileSnapshot now = entry.getValue();
            FileSnapshot before = previous.get(entry.getKey());
            if (before == null || now.directory() || before.directory()) {
                continue;
            }
            boolean changed = before.size() != now.size()
                    || before.lastModifiedMillis() != now.lastModifiedMillis()
                    || !Objects.equals(before.fileKey(), now.fileKey())
                    || (before.sha256() != null && now.sha256() != null
                        && !before.sha256().equals(now.sha256()));
            if (!changed) {
                continue;
            }
            events.add(FileChangeEvent.builder(ChangeType.FILE_MODIFIED, entry.getKey())
                    .directory(false)
                    .category(categorizer.categoryOf(entry.getKey()))
                    .timestamp(Instant.now())
                    .sizeBefore(before.size())
                    .sizeAfter(now.size())
                    .hashBefore(before.sha256())
                    .hashAfter(now.sha256())
                    .fileModifiedAt(now.lastModifiedMillis())
                    .extension(FileCategorizer.extension(entry.getKey()))
                    .build());
        }

        int created = 0;
        int modified = 0;
        int deleted = 0;
        int renamed = 0;
        int dirs = 0;
        for (FileChangeEvent event : events) {
            switch (event.type()) {
                case FILE_CREATED -> created++;
                case FILE_MODIFIED -> modified++;
                case FILE_DELETED -> deleted++;
                case FILE_RENAMED -> renamed++;
                default -> dirs++;
            }
        }
        return new DiffResult(List.copyOf(events), created, modified, deleted, renamed, dirs);
    }

    private FileChangeEvent renameEvent(FileSnapshot old, FileSnapshot now, Path oldPath, Path newPath) {
        return FileChangeEvent.builder(ChangeType.FILE_RENAMED, newPath)
                .oldPath(oldPath)
                .directory(false)
                .category(categorizer.categoryOf(newPath))
                .timestamp(Instant.now())
                .sizeBefore(old.size())
                .sizeAfter(now.size())
                .hashBefore(old.sha256())
                .hashAfter(now.sha256())
                .fileModifiedAt(now.lastModifiedMillis())
                .extension(FileCategorizer.extension(newPath))
                .build();
    }

    private Map<String, List<Path>> groupByFileKey(Map<Path, FileSnapshot> entries, boolean directories) {
        Map<String, List<Path>> grouped = new HashMap<>();
        for (Map.Entry<Path, FileSnapshot> entry : entries.entrySet()) {
            FileSnapshot snapshot = entry.getValue();
            if (snapshot == null || snapshot.directory() != directories || snapshot.fileKey() == null
                    || snapshot.fileKey().isBlank()) {
                continue;
            }
            grouped.computeIfAbsent(snapshot.fileKey(), ignored -> new ArrayList<>()).add(entry.getKey());
        }
        return grouped;
    }

    private Map<String, List<Path>> groupByTreeSignature(Map<Path, FileSnapshot> entries,
                                                          Set<Path> candidateRoots) {
        if (candidateRoots.isEmpty()) {
            return Map.of();
        }
        // Candidate roots are outermost removed/added directories, so they are
        // disjoint. Attach each descendant to its nearest candidate root only;
        // this keeps the signature construction linear in the number of
        // entries instead of building a component list for every ancestor.
        Map<Path, List<String>> components = new HashMap<>();
        for (Map.Entry<Path, FileSnapshot> entry : entries.entrySet()) {
            Path path = entry.getKey();
            FileSnapshot snapshot = entry.getValue();
            if (snapshot == null) {
                continue;
            }
            for (Path parent = path.getParent(); parent != null && parent.startsWith(root);
                 parent = parent.getParent()) {
                if (!candidateRoots.contains(parent)) {
                    continue;
                }
                String relative = parent.relativize(path).toString().replace('\\', '/');
                String component = snapshot.directory()
                        ? "D:" + relative
                        : "F:" + relative + ":" + snapshot.size() + ":"
                            + snapshot.lastModifiedMillis() + ":" + snapshot.sha256();
                components.computeIfAbsent(parent, ignored -> new ArrayList<>()).add(component);
                break;
            }
        }
        Map<String, List<Path>> grouped = new HashMap<>();
        for (Map.Entry<Path, List<String>> entry : components.entrySet()) {
            List<String> parts = entry.getValue();
            if (parts.isEmpty()) {
                continue;
            }
            parts.sort(String::compareTo);
            grouped.computeIfAbsent(String.join("\n", parts), ignored -> new ArrayList<>())
                    .add(entry.getKey());
        }
        return grouped;
    }

    /**
     * Rename candidates are restricted to the outermost removed/added
     * directories. This prevents a moved tree from also reporting every
     * subdirectory as a separate rename, while still allowing a nested
     * directory move when its parent was not removed.
     */
    private static Map<Path, FileSnapshot> topLevelDirectories(Map<Path, FileSnapshot> entries) {
        Map<Path, FileSnapshot> result = new LinkedHashMap<>();
        for (Map.Entry<Path, FileSnapshot> entry : entries.entrySet()) {
            if (entry.getValue() == null || !entry.getValue().directory()) {
                continue;
            }
            boolean nested = false;
            for (Path parent = entry.getKey().getParent(); parent != null; parent = parent.getParent()) {
                FileSnapshot parentSnapshot = entries.get(parent);
                if (parentSnapshot != null && parentSnapshot.directory()) {
                    nested = true;
                    break;
                }
            }
            if (!nested) {
                result.put(entry.getKey(), entry.getValue());
            }
        }
        return result;
    }

    private Map<HashSignature, List<Path>> groupByHash(Map<Path, FileSnapshot> entries, boolean directories) {
        Map<HashSignature, List<Path>> grouped = new HashMap<>();
        for (Map.Entry<Path, FileSnapshot> entry : entries.entrySet()) {
            FileSnapshot snapshot = entry.getValue();
            if (snapshot == null || snapshot.directory() != directories || snapshot.sha256() == null
                    || snapshot.sha256().isBlank()) {
                continue;
            }
            HashSignature signature = new HashSignature(snapshot.sha256(), snapshot.size(),
                    snapshot.lastModifiedMillis());
            grouped.computeIfAbsent(signature, ignored -> new ArrayList<>()).add(entry.getKey());
        }
        return grouped;
    }

    private static Path firstAvailable(List<Path> candidates, Map<Path, FileSnapshot> entries) {
        for (Path candidate : candidates) {
            if (entries.containsKey(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    private static void removeUnder(Map<Path, FileSnapshot> entries, Path prefix) {
        entries.keySet().removeIf(path -> path.startsWith(prefix) && !path.equals(prefix));
    }

    private static boolean underAny(Path path, List<Path> prefixes) {
        for (Path prefix : prefixes) {
            if (path.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private static int countUnder(Map<Path, FileSnapshot> entries, Path prefix) {
        int count = 0;
        for (Path path : entries.keySet()) {
            if (path.startsWith(prefix) && !path.equals(prefix)) {
                count++;
            }
        }
        return count;
    }

    private record HashSignature(String hash, long size, long modified) {
    }

    public record DiffResult(
            List<FileChangeEvent> events,
            int created,
            int modified,
            int deleted,
            int renamed,
            int directoryChanges
    ) {
        public int total() {
            return events.size();
        }
    }
}
