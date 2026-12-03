package com.servermonitor.filesystem;

/**
 * The filesystem change types emitted by ServerMonitor.
 */
public enum ChangeType {
    FILE_CREATED("FILE_CREATED", "FILE CREATED", false),
    FILE_MODIFIED("FILE_MODIFIED", "FILE MODIFIED", false),
    FILE_DELETED("FILE_DELETED", "FILE DELETED", false),
    FILE_RENAMED("FILE_RENAMED", "FILE RENAMED", false),
    DIRECTORY_CREATED("DIRECTORY_CREATED", "DIRECTORY CREATED", true),
    DIRECTORY_DELETED("DIRECTORY_DELETED", "DIRECTORY DELETED", true),
    DIRECTORY_RENAMED("DIRECTORY_RENAMED", "DIRECTORY RENAMED", true);

    private final String id;
    private final String display;
    private final boolean directoryType;

    ChangeType(String id, String display, boolean directoryType) {
        this.id = id;
        this.display = display;
        this.directoryType = directoryType;
    }

    public String id() {
        return id;
    }

    public String display() {
        return display;
    }

    public boolean isDirectoryType() {
        return directoryType;
    }

    public boolean isRename() {
        return this == FILE_RENAMED || this == DIRECTORY_RENAMED;
    }

    public boolean isDeletion() {
        return this == FILE_DELETED || this == DIRECTORY_DELETED;
    }

    public boolean isCreation() {
        return this == FILE_CREATED || this == DIRECTORY_CREATED;
    }

    public boolean isModification() {
        return this == FILE_MODIFIED;
    }
}
