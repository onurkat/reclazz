/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package de.hybris.platform.converters.impl;

import de.hybris.platform.converters.PopulatorList;
import org.springframework.beans.factory.config.BeanPostProcessor;

/** Test stand-in: like the SAP Commerce processor it names PopulatorList and keeps no bean. */
public class ModifyPopulatorListBeanPostProcessor implements BeanPostProcessor {
    @Override public Object postProcessAfterInitialization(Object bean, String name) {
        if (bean instanceof PopulatorList<?, ?> list && list.getPopulators() == null) list.setPopulators(new java.util.ArrayList<>());
        return bean;
    }
}
