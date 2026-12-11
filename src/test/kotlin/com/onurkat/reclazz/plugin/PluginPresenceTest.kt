/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.plugin

import com.intellij.ide.plugins.IdeaPluginDescriptor
import com.intellij.ide.plugins.cl.PluginAwareClassLoader
import com.intellij.openapi.extensions.PluginDescriptor
import com.intellij.openapi.extensions.PluginId
import java.lang.reflect.Proxy
import kotlin.test.assertNull
import kotlin.test.assertSame
import org.junit.jupiter.api.Test

class PluginPresenceTest {
    private val id = "com.example.fixture"
    private var metadata: PluginDescriptor? = null
    private val owner = stub(PluginAwareClassLoader::class.java) { name ->
        check(name == "getPluginDescriptor")
        metadata
    }
    private val loader = object : ClassLoader(), PluginAwareClassLoader by owner {}
    private var currentLoader: ClassLoader? = loader

    private fun <T> stub(type: Class<T>, read: (String) -> Any?): T =
        type.cast(Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, _ -> read(method.name) })

    private fun attach(): IdeaPluginDescriptor = stub(IdeaPluginDescriptor::class.java) { name ->
        when (name) {
            "toString" -> "fixture descriptor for $id"
            "getPluginId" -> PluginId.getId(id)
            "getPluginClassLoader" -> currentLoader
            else -> error("Unexpected descriptor access: $name")
        }
    }.also { metadata = it }

    @Test fun findsTheDescriptorOfTheRunningPlugin() {
        val descriptor = attach()
        assertSame(descriptor, PluginPresence.runningDescriptor(id, loader))
    }

    @Test fun requiresTheExactPluginId() {
        attach()
        assertNull(PluginPresence.runningDescriptor("com.example.other", loader))
    }

    @Test fun rejectsUnavailableMetadataOrAnUnrelatedLoader() {
        assertNull(PluginPresence.runningDescriptor(id, loader))
        metadata = stub(PluginDescriptor::class.java) { error("Unusable descriptor must not be queried") }
        assertNull(PluginPresence.runningDescriptor(id, loader))
        assertNull(PluginPresence.runningDescriptor(id, object : ClassLoader() {}))
    }

    @Test fun rejectsDetachedAndReplacedLoaders() {
        attach()
        currentLoader = null
        assertNull(PluginPresence.runningDescriptor(id, loader))
        currentLoader = object : ClassLoader() {}
        assertNull(PluginPresence.runningDescriptor(id, loader))
    }
}
