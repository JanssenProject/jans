/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.agama.engine;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;

import io.jans.orm.PersistenceEntryManager;

public final class AgamaTestSupport {

    private AgamaTestSupport() {
    }

    public static PersistenceEntryManager entryManager(InvocationHandler handler) {
        return (PersistenceEntryManager) Proxy.newProxyInstance(PersistenceEntryManager.class.getClassLoader(),
                new Class<?>[] { PersistenceEntryManager.class }, handler);
    }

    public static void inject(Object target, String name, Object value) throws ReflectiveOperationException {
        var field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
