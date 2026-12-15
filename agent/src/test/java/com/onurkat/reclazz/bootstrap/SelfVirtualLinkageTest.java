/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.bootstrap;

import org.junit.jupiter.api.Test;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.MutableCallSite;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SelfVirtualLinkageTest {
    static class Owner {
        MethodHandle body;
        String value() throws Throwable { return (String) body.invokeExact(this); }
    }

    private static MethodHandle constant(String text, Class<?>... args) {
        return MethodHandles.dropArguments(MethodHandles.constant(String.class, text), 0, args);
    }

    @Test void heldCallerObservesDeletionAndAddedDescriptor() throws Throwable {
        var lookup=MethodHandles.privateLookupIn(Owner.class, MethodHandles.lookup());
        var name=Owner.class.getName().replace('.', '/');
        var table=DispatchTable.getOrCreate(Owner.class);
        var receiver=new Owner();
        String oldHash=InjectedNames.descHash("()Ljava/lang/String;");
        String newHash=InjectedNames.descHash("(I)Ljava/lang/String;");
        String oldKey=InjectedNames.siteKey("value",oldHash);
        String newKey=InjectedNames.siteKey("value",newHash);
        receiver.body=table.getOrCreateMethodSite(oldKey,new MutableCallSite(constant("old",Owner.class))).dynamicInvoker();
        var old=ReclazzBootstrap.bootstrapSelfVirtual(lookup,"value",receiver.body.type(),name,oldHash).dynamicInvoker();
        assertEquals("old",(String)old.invokeExact(receiver));
        var removed=MethodHandles.dropArguments(MethodHandles.throwException(String.class,NoSuchMethodError.class)
                .bindTo(new NoSuchMethodError("value()")),0,Owner.class);
        var replacement=constant("edited",Owner.class,int.class);
        table.retarget(Map.of(oldKey,removed,newKey,replacement));
        var added=ReclazzBootstrap.bootstrapSelfVirtual(lookup,"value",replacement.type(),name,newHash).dynamicInvoker();
        assertThrows(NoSuchMethodError.class,()->{String unused=(String)old.invokeExact(receiver);});
        assertEquals("edited",(String)added.invokeExact(receiver,2));
        table.retarget(Map.of(oldKey,constant("restored",Owner.class)));
        assertEquals("restored",(String)old.invokeExact(receiver));
    }
}
