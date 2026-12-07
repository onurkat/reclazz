/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package de.hybris.platform.converters.impl;

import org.springframework.beans.factory.InitializingBean;

/** Test stand-in with the same initialization as the SAP Commerce class: a check, nothing kept. */
public abstract class AbstractConverter<SOURCE, TARGET> implements InitializingBean {
    private Class<TARGET> targetClass;
    public void setTargetClass(Class<TARGET> targetClass) { this.targetClass = targetClass; }
    public Class<TARGET> getTargetClass() { return targetClass; }
    @Override public void afterPropertiesSet() {
        if (targetClass == null) throw new IllegalStateException("targetClass or createTarget is required");
    }
}
