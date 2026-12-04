/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.serversetup;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Works out which SAP Commerce properties file has the last word, and what a
 * property currently resolves to.
 *
 * SAP Commerce reads properties in a fixed order, each layer overriding the
 * previous one:
 *
 * <ol>
 *   <li>{@code bin/platform/project.properties} (and every extension's)</li>
 *   <li>{@code config/local.properties}</li>
 *   <li>every {@code NN-local.properties} in the optional config directory,
 *       sorted by name, when one is configured</li>
 * </ol>
 *
 * Writing to the wrong layer is silent: the value lands in the file, the
 * server ignores it, and nothing explains why. So Reclazz writes into the
 * LAST layer, and reads the effective value from the layers below before it
 * does. Shared by the IntelliJ plugin and the Java agent's {@code install}
 * command, so both pick the same file.
 */
public final class PropertyLayers {
    private PropertyLayers() {}

    /**
     * File Reclazz writes into. Files in the optional config directory are only
     * read when they match {@code <digits>-local.properties} (verified on a real
     * installation: {@code 00-reclazz.properties} was ignored), and the high
     * number makes it override the {@code 10-local.properties} most projects ship.
     */
    public static final String RECLAZZ_PROPERTIES = "95-local.properties";

    private static final Pattern OPTIONAL_PROPERTIES_NAME = Pattern.compile("\\d+-local\\.properties");

    /**
     * The optional config directory, when one is configured. {@code override}
     * is the {@code HYBRIS_OPT_CONFIG_DIR} environment value the server starts
     * with, which takes precedence over {@code hybris.optional.config.dir}; pass
     * null when it is not known. With {@code createMissing} a configured but
     * missing directory is created, which keeps Reclazz inside its own file
     * instead of the user's usually version-controlled local.properties.
     */
    public static Path optionalConfigDir(Path configDir, boolean createMissing, String override) {
        String raw = override;
        if (raw == null || raw.isBlank()) {
            Path localProperties = configDir.resolve("local.properties");
            if (!Files.isRegularFile(localProperties)) return null;
            raw = readProperty(localProperties, "hybris.optional.config.dir", false);
            if (raw == null) return null;
        }
        Path parent = configDir.getParent();
        String resolved = raw
                .replace("${HYBRIS_CONFIG_DIR}", configDir.toString())
                .replace("${HYBRIS_BIN_DIR}", parent == null ? "" : parent.resolve("bin").toString())
                .trim();
        if (resolved.isEmpty()) return null;
        Path dir = Path.of(resolved);
        if (Files.isDirectory(dir) || !createMissing) return dir;
        try {
            return Files.createDirectories(dir);
        } catch (Exception e) {
            return null;
        }
    }

    public static Path optionalConfigDir(Path configDir, boolean createMissing) {
        return optionalConfigDir(configDir, createMissing, null);
    }

    /** Where Reclazz writes: the optional directory when there is one, otherwise local.properties. */
    public static Path targetFile(Path configDir, String override) {
        Path optional = optionalConfigDir(configDir, true, override);
        return optional != null ? optional.resolve(RECLAZZ_PROPERTIES) : configDir.resolve("local.properties");
    }

    /** Same as {@link #targetFile} without creating a missing optional directory. */
    public static Path managedFile(Path configDir, String override) {
        Path optional = optionalConfigDir(configDir, false, override);
        return optional != null ? optional.resolve(RECLAZZ_PROPERTIES) : configDir.resolve("local.properties");
    }

    /** True when Reclazz would write into a file the user owns rather than its own. */
    public static boolean writesIntoUserFile(Path configDir, String override) {
        return !targetFile(configDir, override).getFileName().toString().equals(RECLAZZ_PROPERTIES);
    }

    /** A property's value and the file whose definition wins. */
    public record Effective(String value, Path file) {}

    /**
     * Value a property resolves to, optionally WITHOUT Reclazz's managed block,
     * so an install can append to what the user configured instead of erasing it.
     */
    public static Effective effectiveProperty(Path platformHome, Path configDir, String key,
                                              boolean excludeManagedBlock, String override) {
        Effective result = null;
        result = layer(result, platformHome.resolve("project.properties"), key, false);
        result = layer(result, configDir.resolve("local.properties"), key, excludeManagedBlock);
        Path optional = optionalConfigDir(configDir, false, override);
        if (optional != null) {
            for (Path file : propertyFilesInLoadOrder(optional)) {
                result = layer(result, file, key,
                        excludeManagedBlock && file.getFileName().toString().equals(RECLAZZ_PROPERTIES));
            }
        }
        return result;
    }

    public static String effectiveValue(Path platformHome, Path configDir, String key,
                                        boolean excludeManagedBlock, String override) {
        Effective effective = effectiveProperty(platformHome, configDir, key, excludeManagedBlock, override);
        return effective == null ? "" : effective.value();
    }

    private static Effective layer(Effective previous, Path file, String key, boolean excludeBlock) {
        String value = readProperty(file, key, excludeBlock);
        return value == null ? previous : new Effective(value.trim(), file);
    }

    /** Files SAP Commerce reads from the optional directory, in the order it reads them. */
    public static List<Path> propertyFilesInLoadOrder(Path dir) {
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(p -> OPTIONAL_PROPERTIES_NAME.matcher(p.getFileName().toString()).matches())
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
        } catch (Exception e) {
            return List.of();
        }
    }

    /**
     * Last uncommented definition of {@code key} in {@code file}, or null.
     * SAP Commerce property files are flat {@code key=value} lines; continuation
     * lines are not supported, and the values Reclazz touches never use them.
     */
    public static String readProperty(Path file, String key, boolean excludeManagedBlock) {
        if (!Files.isRegularFile(file)) return null;
        try {
            String content = Files.readString(file);
            if (excludeManagedBlock) content = AgentSetup.removeMarkerBlock(content);
            String result = null;
            for (String raw : content.split("\n", -1)) {
                String line = raw.trim();
                if (line.startsWith("#") || line.startsWith("!")) continue;
                if (line.startsWith(key + "=")) result = line.substring(key.length() + 1);
            }
            return result;
        } catch (Exception e) {
            return null;
        }
    }
}
