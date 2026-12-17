/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.e2e;

/** An added {@code @Secured} endpoint, as SAP Commerce OCC controllers declare them, under modern method security. */
class ModernSecuredEndpointHttpReloadTest extends ModernAddedSecuredEndpointHttpReloadTest {
    @Override String rule() { return "@org.springframework.security.access.annotation.Secured(\"ROLE_ADMIN\")"; }
}
