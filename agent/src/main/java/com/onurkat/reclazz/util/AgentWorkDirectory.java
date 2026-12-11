/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.util;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** An already-created, agent-owned directory must not add runtime files to a checkout. */
public final class AgentWorkDirectory {
    private AgentWorkDirectory() {}

    public static void ignoreContents(Path directory) throws IOException {
        try {
            Files.writeString(directory.resolve(".gitignore"), "*\n", StandardOpenOption.CREATE_NEW);
        } catch (FileAlreadyExistsException existing) {
            // Keep an owner's existing ignore rules, including during concurrent startup.
        }
    }
}
