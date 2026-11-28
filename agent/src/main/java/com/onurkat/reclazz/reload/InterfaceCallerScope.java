/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.reload;

import com.onurkat.reclazz.transform.InterfaceOperationCalls.Route;
import com.onurkat.reclazz.transform.TransformContext;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.function.Predicate;
import java.util.jar.JarFile;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;

final class InterfaceCallerScope {
    private InterfaceCallerScope() { }

    static String check(Map<String, byte[]> incoming, Class<?>[] loaded, Class<?> contract,
                        List<Route> routes, TransformContext context, Predicate<String> excluded) throws Exception {
        return check(incoming, loaded, contract, routes, context, excluded, false);
    }

    static String check(Map<String, byte[]> incoming, Class<?>[] loaded, Class<?> contract,
                        List<Route> routes, TransformContext context, Predicate<String> excluded,
                        boolean established) throws Exception {
        String contractName = Type.getInternalName(contract);
        var examined = new HashSet<Path>();
        boolean seenCaller = false;
        for (var entry : incoming.entrySet()) {
            if (entry.getKey().equals(contract.getName())) continue;
            if (references(entry.getValue(), contractName, routes)) {
                boolean eligible = false;
                for (Class<?> type : loaded) if (type.getName().equals(entry.getKey())) {
                    if (type.getClassLoader() != contract.getClassLoader() || !context.isTransformed(type))
                        return "caller outside the watched implementation scope: " + type.getName();
                    eligible = true;
                }
                String name = entry.getKey().replace('.', '/');
                if (excluded.test(name)) return "excluded caller " + entry.getKey();
                if (!eligible) {
                    for (Path root : context.watchedOutputRoots()) {
                        Path file = root.resolve(name + ".class");
                        if (Files.isRegularFile(file) && Arrays.equals(Files.readAllBytes(file), entry.getValue())) {
                            eligible = true;
                            break;
                        }
                    }
                }
                seenCaller |= eligible;
            }
        }
        for (Path root : context.watchedOutputRoots()) {
            if (!Files.isDirectory(root)) continue;
            try (var stream = Files.walk(root)) {
                for (var it = stream.filter(path -> path.toString().endsWith(".class")).iterator(); it.hasNext();) {
                    Path file = it.next();
                    if (!examined.add(file.toRealPath())) continue;
                    String name = root.relativize(file).toString().replace(File.separatorChar, '/').replaceFirst("\\.class$", "");
                    if (incoming.containsKey(name.replace('/', '.'))) continue;
                    if (references(Files.readAllBytes(file), contractName, routes) && excluded.test(name))
                        return "excluded caller " + name.replace('/', '.');
                }
            }
        }
        var archives = new HashMap<Path, JarFile>();
        try {
            for (Class<?> type : loaded) {
                if (type.isArray() || type.isHidden() || type.getClassLoader() == null || type.isPrimitive()
                        || (context.isTransformed(type) && type.getClassLoader() == contract.getClassLoader())) continue;
                var source = type.getProtectionDomain().getCodeSource();
                if (source == null || source.getLocation() == null || !source.getLocation().getProtocol().equals("file")) continue;
                Path origin = Path.of(source.getLocation().toURI());
                String resource = Type.getInternalName(type) + ".class";
                byte[] bytes;
                if (Files.isDirectory(origin)) {
                    Path file = origin.resolve(resource);
                    if (!Files.isRegularFile(file)) continue;
                    bytes = Files.readAllBytes(file);
                } else {
                    if (!Files.isRegularFile(origin) || !origin.toString().endsWith(".jar")) continue;
                    JarFile jar = archives.get(origin);
                    if (jar == null) {
                        jar = new JarFile(origin.toFile(), false, JarFile.OPEN_READ, Runtime.version());
                        archives.put(origin, jar);
                    }
                    var entry = jar.getJarEntry(resource);
                    if (entry == null) continue;
                    try (var in = jar.getInputStream(entry)) { bytes = in.readAllBytes(); }
                }
                if (references(bytes, contractName, routes)) return "unwatched caller " + type.getName();
            }
        } finally {
            for (JarFile jar : archives.values()) jar.close();
        }
        return (seenCaller || established) ? null : "save the watched caller with the interface and implementation";
    }

    private static boolean references(byte[] bytes, String contract, List<Route> routes) {
        // Avoid building an instruction tree for classes without this interface in their constant pool.
        if (contract.chars().allMatch(ch -> ch > 0 && ch < 128)
                && !new String(bytes, java.nio.charset.StandardCharsets.ISO_8859_1).contains(contract)) return false;
        var node = new ClassNode();
        new ClassReader(bytes).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        boolean found = false;
        for (MethodNode method : node.methods) for (var op : method.instructions) {
            if (op instanceof MethodInsnNode call && call.owner.equals(contract)
                    && routes.stream().anyMatch(r -> r.method().equals(call.name) && r.descriptor().equals(call.desc))) {
                if (call.getOpcode() != Opcodes.INVOKEINTERFACE)
                    throw new IllegalArgumentException("unsupported invocation of new interface method");
                found = true;
            }
            if (op instanceof InvokeDynamicInsnNode indy) {
                for (Object argument : indy.bsmArgs) if (argument instanceof Handle h && matches(h, contract, routes))
                    throw new IllegalArgumentException("method reference to new interface operation");
            }
            if (op instanceof LdcInsnNode c && c.cst instanceof Handle h && matches(h, contract, routes))
                throw new IllegalArgumentException("method handle to new interface operation");
        }
        return found;
    }

    private static boolean matches(Handle h, String contract, List<Route> routes) {
        return h.getOwner().equals(contract) && routes.stream().anyMatch(r ->
                r.method().equals(h.getName()) && r.descriptor().equals(h.getDesc()));
    }
}
