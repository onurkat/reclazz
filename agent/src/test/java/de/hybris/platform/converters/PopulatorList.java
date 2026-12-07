/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package de.hybris.platform.converters;

import java.util.List;

/** Test stand-in for the SAP Commerce contract converters implement. */
public interface PopulatorList<SOURCE, TARGET> {
    List<Object> getPopulators();
    void setPopulators(List<Object> populators);
}
