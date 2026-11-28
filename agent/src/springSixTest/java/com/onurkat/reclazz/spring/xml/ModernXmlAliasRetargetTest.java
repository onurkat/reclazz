/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.spring.xml;

class ModernXmlAliasRetargetTest extends XmlAliasRetargetTest {
    public static class JakartaNamed implements Resources {
        @jakarta.annotation.Resource Value chosen;
        @jakarta.annotation.Resource(name="chosen") Value other;
        public Object implicit() { return chosen; }
        public Object explicit() { return other; }
    }
    @Override Class<?> resources() { return JakartaNamed.class; }
}
