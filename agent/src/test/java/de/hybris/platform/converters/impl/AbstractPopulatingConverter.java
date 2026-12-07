/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package de.hybris.platform.converters.impl;

import java.util.List;

/** Test stand-in: the SAP Commerce converter adds its populators list and, at startup, drops duplicates from it. */
public class AbstractPopulatingConverter<SOURCE, TARGET> extends AbstractConverter<SOURCE, TARGET>
        implements de.hybris.platform.converters.PopulatorList<SOURCE, TARGET> {
    private List<Object> populators;
    @Override public void setPopulators(List<Object> populators) { this.populators = populators; }
    @Override public List<Object> getPopulators() { return populators; }
    // SAP Commerce uses the jakarta annotation; the Spring 5 test classpath has the javax one, which the guard treats alike.
    @javax.annotation.PostConstruct public void removePopulatorsDuplicates() {
        if (populators != null) populators = new java.util.ArrayList<>(new java.util.LinkedHashSet<>(populators));
    }
}
