/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.e2e;

/** The same controller shapes under modern method security, as SAP Commerce 2211 OCC configures it. */
class ModernAddedSecuredEndpointHttpReloadTest extends AddedSecuredEndpointHttpReloadTest {
    @Override String security() {
        return "@org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity(securedEnabled=true,jsr250Enabled=true)";
    }
}
