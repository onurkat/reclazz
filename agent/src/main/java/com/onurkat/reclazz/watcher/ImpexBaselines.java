/* Copyright 2026 Onur Kat; SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.watcher;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The bytes of each ImpEx file as last read or imported, kept as a hash. A save with the same bytes
 * is not imported again: re-running an ImpEx duplicates INSERT rows and rows of types without a
 * unique key, and overwrites data changed since. An import that fails forgets its file, so saving
 * the same bytes again after fixing the data retries it.
 */
public final class ImpexBaselines {
    private static final Map<Path, Long> HASHES = new ConcurrentHashMap<>();
    private ImpexBaselines() {}

    static void record(Path file, long hash) { if (hash != -1L) HASHES.put(key(file), hash); }
    static boolean matches(Path file, long hash) { Long known = HASHES.get(key(file)); return known != null && known == hash; }
    /** The file's last import did not go through: the next save of it is imported whatever its bytes. */
    public static void forget(Path file) { HASHES.remove(key(file)); }
    /** The file was imported with the bytes it has now. */
    public static void imported(Path file) { record(file, hash(file)); }
    static void clearForTests() { HASHES.clear(); }
    /** CRC32 of the file's bytes, or -1 when it cannot be read (the watcher's content hash). */
    static long hash(Path file) {
        try {
            java.util.zip.CRC32 crc = new java.util.zip.CRC32();
            crc.update(java.nio.file.Files.readAllBytes(file));
            return crc.getValue();
        } catch (java.io.IOException e) {
            return -1L;
        }
    }
    private static Path key(Path file) { return file.toAbsolutePath().normalize(); }
}
