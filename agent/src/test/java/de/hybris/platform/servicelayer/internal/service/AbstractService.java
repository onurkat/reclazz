/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package de.hybris.platform.servicelayer.internal.service;

import org.springframework.beans.factory.InitializingBean;

/** Test stand-in with the same trivial initialization as the SAP Commerce class. */
public abstract class AbstractService implements InitializingBean {
    protected Object currentTenant;
    private Object tenant;
    public void setCurrentTenant(Object currentTenant) { this.currentTenant = currentTenant; }
    public Object getTenant() { return tenant; }
    @Override public void afterPropertiesSet() throws Exception {
        if (currentTenant != null) tenant = currentTenant;
    }
}
