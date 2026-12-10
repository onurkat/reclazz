/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.watcher;

import java.nio.file.Path;

/**
 * Represents a file change event detected by the FileWatcher.
 */
public class ChangeEvent {

    public enum Type {
        CREATED,
        MODIFIED,
        DELETED
    }

    private final byte[] bytes;
    private final boolean firstClassDefinition;
    private final Path path;
    private final Type type;
    private final String moduleName;
    private final String sourceRoot; // "src", "web/src", "classes", "web/classes", "resources"

    public ChangeEvent(Path path, Type type, String moduleName, String sourceRoot) {
        this(path, type, moduleName, sourceRoot, null, false);
    }

    ChangeEvent(Path path, Type type, String moduleName, String sourceRoot, boolean firstClassDefinition) {
        this(path, type, moduleName, sourceRoot, null, firstClassDefinition);
    }

    private ChangeEvent(Path path, Type type, String moduleName, String sourceRoot,
                        byte[] bytes, boolean firstClassDefinition) {
        this.firstClassDefinition = firstClassDefinition;
        this.bytes = bytes == null ? null : bytes.clone();
        this.path = path;
        this.type = type;
        this.moduleName = moduleName;
        this.sourceRoot = sourceRoot;
    }

    public ChangeEvent withBytes(byte[] bytes) {
        return new ChangeEvent(path, type, moduleName, sourceRoot, bytes, firstClassDefinition);
    }
    public byte[] getBytes() { return bytes == null ? null : bytes.clone(); }

    public boolean isFirstClassDefinition() { return firstClassDefinition; }

    public Path getPath() { return path; }
    public Type getType() { return type; }
    public String getModuleName() { return moduleName; }
    public String getSourceRoot() { return sourceRoot; }
    @Override
    public String toString() {
        return type + " " + path + " [" + moduleName + "/" + sourceRoot + "]";
    }
}
