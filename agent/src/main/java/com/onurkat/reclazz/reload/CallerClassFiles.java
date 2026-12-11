/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.reload;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import org.objectweb.asm.ClassReader;

/** Byte reads are shared by all interface checks in one save. No class or loader escapes the save. */
final class CallerClassFiles {
    private record Archive(Path path, long size, FileTime modified) { }
    private record ArchiveEntry(Archive archive, String name, long crc) { }
    private static final int MAX_ENTRIES = 32_768;
    private static final Map<ArchiveEntry, int[]> owners = new LinkedHashMap<>(256, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<ArchiveEntry, int[]> eldest) {
            return size() > MAX_ENTRIES;
        }
    };
    private final Map<Path, Archive> archives = new HashMap<>();
    private final Map<Path, byte[]> loose = new HashMap<>();
    private final Map<ArchiveEntry, byte[]> entries = new HashMap<>();
    private final int[] contracts;

    CallerClassFiles(Set<String> incoming) {
        contracts = incoming.stream().mapToInt(name -> name.replace('.', '/').hashCode()).toArray();
    }

    byte[] loose(Path file) throws IOException {
        // Loose compiler outputs can change without changing either mtime or size.
        // Read fresh at the start of the next save, including through output symlinks.
        Path actual = file.toRealPath();
        byte[] bytes = loose.get(actual);
        if (bytes == null) {
            bytes = Files.readAllBytes(actual);
            loose.put(actual, bytes);
        }
        return bytes;
    }

    byte[] archived(Path path, JarFile jar, JarEntry entry) throws IOException {
        Archive archive = archives.get(path);
        if (archive == null) {
            BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class);
            archive = new Archive(path, attrs.size(), attrs.lastModifiedTime());
            archives.put(path, archive);
        }
        ArchiveEntry key = new ArchiveEntry(archive, entry.getRealName(), entry.getCrc());
        if (entries.containsKey(key)) return entries.get(key);
        int[] known;
        synchronized (owners) { known = owners.get(key); }
        byte[] bytes = null;
        if (known == null || mayReferenceContract(known)) {
            try (var in = jar.getInputStream(entry)) { bytes = in.readAllBytes(); }
            if (known == null) {
                known = classNameHashes(bytes);
                if (known != null) {
                    synchronized (owners) { owners.put(key, known); }
                    if (!mayReferenceContract(known)) bytes = null;
                }
            }
        }
        entries.put(key, bytes);
        return bytes;
    }

    private boolean mayReferenceContract(int[] names) {
        for (int contract : contracts) if (Arrays.binarySearch(names, contract) >= 0) return true;
        return false;
    }

    // Method and handle owners have a CONSTANT_Class entry. Hash collisions take
    // the existing bytecode check; only a definite absence can skip it.
    private static int[] classNameHashes(byte[] bytes) {
        try {
            var reader = new ClassReader(bytes);
            int count = reader.getItemCount();
            int[] hashes = new int[count];
            char[] chars = new char[reader.getMaxStringLength()];
            int used = 0;
            for (int i = 1; i < count; i++) {
                int offset = reader.getItem(i);
                if (offset != 0 && reader.readByte(offset - 1) == 7)
                    hashes[used++] = reader.readUTF8(offset, chars).hashCode();
            }
            hashes = Arrays.copyOf(hashes, used);
            Arrays.sort(hashes);
            return hashes;
        } catch (RuntimeException unreadable) {
            // Let the existing scope check decide how to handle this byte stream.
            return null;
        }
    }
}
