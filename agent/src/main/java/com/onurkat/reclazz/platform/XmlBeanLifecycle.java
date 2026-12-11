/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.platform;

/** Optional platform registration around one XML singleton change, in its exact owner. */
@FunctionalInterface
public interface XmlBeanLifecycle {
    XmlBeanLifecycle NONE = (context, name, previous) -> (current, applied) -> { };

    /** Called before setters/destruction; previous is null for a new bean. */
    Pending before(Object context, String name, Object previous);

    /** Optional reversible registration held outside Spring by this bean's owner. */
    default Removal prepareRemoval(Object context, Object bean) throws Exception { return null; }

    interface Removal {
        boolean manages(Object receiver);
        void apply() throws Exception;
        void restore() throws Exception;
    }

    @FunctionalInterface
    interface Pending {
        /** Called once after all setters or recreation/restoration, including failure. */
        void complete(Object current, boolean applied);
        default boolean refreshed(Object receiver) { return false; }
    }
}
