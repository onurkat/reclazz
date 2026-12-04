/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.plugin.hybris

import com.onurkat.reclazz.serversetup.PropertyLayers
import java.nio.file.Path

/**
 * Which SAP Commerce properties file has the last word, and what a property
 * currently resolves to. The rules live in [PropertyLayers], shared with the
 * Java agent's `install` command so both write the same file.
 *
 * `HYBRIS_OPT_CONFIG_DIR` counts when IntelliJ IDEA was started with it, as the
 * server and the Java agent's `install` command honor it too.
 */
object HybrisPropertyFiles {

    const val RECLAZZ_PROPERTIES = PropertyLayers.RECLAZZ_PROPERTIES

    /** The optional config directory the environment names, which takes precedence over the property. */
    internal val optOverride: String? get() = System.getenv("HYBRIS_OPT_CONFIG_DIR")?.takeIf { it.isNotBlank() }

    fun optionalConfigDir(configDir: Path, createMissing: Boolean = true): Path? =
        PropertyLayers.optionalConfigDir(configDir, createMissing, optOverride)

    fun writesIntoUserFile(configDir: Path): Boolean = PropertyLayers.writesIntoUserFile(configDir, optOverride)

    fun targetFile(configDir: Path): Path = PropertyLayers.targetFile(configDir, optOverride)

    fun effectiveValue(platformHome: Path, configDir: Path, key: String, excludeManagedBlock: Boolean = true): String =
        PropertyLayers.effectiveValue(platformHome, configDir, key, excludeManagedBlock, optOverride)

    internal data class EffectiveProperty(val value: String, val file: Path)

    internal fun effectiveProperty(
        platformHome: Path, configDir: Path, key: String, excludeManagedBlock: Boolean = true
    ): EffectiveProperty? = PropertyLayers.effectiveProperty(platformHome, configDir, key, excludeManagedBlock, optOverride)
        ?.let { EffectiveProperty(it.value(), it.file()) }

    fun propertyFilesInLoadOrder(dir: Path): List<Path> = PropertyLayers.propertyFilesInLoadOrder(dir)

    fun readProperty(file: Path, key: String, excludeManagedBlock: Boolean = false): String? =
        PropertyLayers.readProperty(file, key, excludeManagedBlock)
}
