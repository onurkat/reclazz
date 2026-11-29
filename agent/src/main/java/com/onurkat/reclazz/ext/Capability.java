/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.ext;

/** Automatic platform operations, independent of discovery and generic reload. */
public enum Capability {
    CODEGEN, RUNNING_SYSTEM_UPDATE, IMPEX_IMPORT, IMPEX_VALIDATE, INTERCEPTOR_REFRESH,
    CONFIG_APPLY, LOCALIZATION_RELOAD, BACKOFFICE_RELOAD, SAP_MAPPER, PROCESS_RELOAD, SOLR_REINDEX
}
