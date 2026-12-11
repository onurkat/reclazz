/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.reload;

import com.onurkat.reclazz.transform.InterfaceOperationCalls.Route;
import com.onurkat.reclazz.transform.TransformContext;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

public class InterfaceCallerScopeTest {
    public interface Peer { int value(); }
    public static class Caller { public static int call(Peer peer) { return peer.value(); } }
    @TempDir Path dir;
    private static final String CLASS_FILE = Caller.class.getName().replace('.', '/') + ".class";

    private static byte[] callerBytes() throws Exception {
        try (var bytes = Caller.class.getResourceAsStream("/" + CLASS_FILE)) { return bytes.readAllBytes(); }
    }

    @Test void siblingDelegationKeepsTheUnwatchedCallerRefusalAcrossSaves() throws Exception {
        Path file = dir.resolve(CLASS_FILE);
        Files.createDirectories(file.getParent());
        byte[] bytes = callerBytes();
        Files.write(file, bytes);
        try (var sibling = new URLClassLoader(new URL[]{dir.toUri().toURL()}, ClassLoader.getPlatformClassLoader()) {
            @Override protected Class<?> findClass(String name) throws ClassNotFoundException {
                return name.equals(Peer.class.getName()) ? Peer.class : super.findClass(name);
            }
        }) {
            Class<?> caller = sibling.loadClass(Caller.class.getName());
            for (ClassLoader p = sibling; p != null; p = p.getParent()) assertNotSame(Peer.class.getClassLoader(), p);
            assertEquals(42, caller.getMethod("call", Peer.class).invoke(null, (Peer) () -> 42));
            var route = new Route(Peer.class.getName().replace('.', '/'), "value", "()I", null, null);
            var input = Map.of(Peer.class.getName(), bytes);
            for (int i = 0; i < 2; i++)
                assertEquals("unwatched caller " + caller.getName(), InterfaceCallerScope.check(input,
                        new Class<?>[]{caller}, Peer.class, List.of(route), new TransformContext(), n -> false,
                        true, new CallerClassFiles(input.keySet())));
        }
    }

    @Test void changedJarEntryAndLooseFileAreReadOnNextSave() throws Exception {
        byte[] withPeer = callerBytes();
        byte[] withoutPeer = new String(withPeer, StandardCharsets.ISO_8859_1)
                .replace("$Peer", "$Twin").getBytes(StandardCharsets.ISO_8859_1);
        assertFalse(java.util.Arrays.equals(withPeer, withoutPeer));
        Path archive = dir.resolve("callers.jar"), loose = dir.resolve("Caller.class");
        var contracts = Set.of(Peer.class.getName());
        var stamp = java.nio.file.attribute.FileTime.fromMillis(1000000000000L);
        for (byte[] bytes : List.of(withoutPeer, withPeer)) {
            try (var out = new JarOutputStream(Files.newOutputStream(archive))) {
                var entry = new JarEntry(CLASS_FILE);
                entry.setMethod(JarEntry.STORED);
                entry.setSize(bytes.length);
                var crc = new java.util.zip.CRC32(); crc.update(bytes); entry.setCrc(crc.getValue());
                entry.setTime(stamp.toMillis());
                out.putNextEntry(entry); out.write(bytes);
            }
            Files.write(loose, bytes);
            Files.setLastModifiedTime(archive, stamp); Files.setLastModifiedTime(loose, stamp);
            var files = new CallerClassFiles(contracts);
            assertArrayEquals(bytes, files.loose(loose));
            try (var jar = new JarFile(archive.toFile())) {
                if (bytes == withoutPeer) assertNull(files.archived(archive, jar, jar.getJarEntry(CLASS_FILE)));
                else assertArrayEquals(withPeer, files.archived(archive, jar, jar.getJarEntry(CLASS_FILE)));
            }
        }
    }
}
