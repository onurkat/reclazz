/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.spring;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.MethodNode;
import static org.junit.jupiter.api.Assertions.*;

class AddedEndpointAdapterTest {
    private static MethodNode handler(String signature) {
        return new MethodNode(Opcodes.ACC_PUBLIC, "handle", "(Ljava/util/List;)Ljava/lang/String;", signature, null);
    }

    @Test void plainAndMethodGenericSignaturesAreKept() {
        assertNull(AddedEndpointAdapter.signature(handler(null)));
        String list = "(Ljava/util/List<Lapp/Item;>;)Ljava/lang/String;";
        assertEquals(list, AddedEndpointAdapter.signature(handler(list)));
        String own = "<T:Ljava/lang/Object;>(Ljava/util/List<TT;>;)Ljava/lang/String;";
        assertEquals(own, AddedEndpointAdapter.signature(handler(own)));
    }

    @Test void theControllersTypeVariableIsErasedOnTheStandIn() {
        assertNull(AddedEndpointAdapter.signature(handler("(Ljava/util/List<TE;>;)Ljava/lang/String;")));
        assertNull(AddedEndpointAdapter.signature(handler("<T:Ljava/lang/Object;>(Ljava/util/Map<TT;TE;>;)Ljava/lang/String;")));
    }
}
