/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.plugin

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.util.Computable

/** Synchronous read access on the calling thread across the supported platform builds. */
internal fun <T> runReadAction(action: Computable<T>): T =
    ApplicationManager.getApplication().runReadAction(action)
