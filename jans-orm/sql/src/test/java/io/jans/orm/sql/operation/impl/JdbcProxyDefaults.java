/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.orm.sql.operation.impl;

import java.lang.reflect.Array;

/** The answer of a fake JDBC proxy to a method the test does not care about. */
final class JdbcProxyDefaults {

    private JdbcProxyDefaults() {
    }

    /** Returns 0 or false for a primitive type, so unboxing never fails; null for void and object types. */
    static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive() || type == void.class) {
            return null;
        }
        return Array.get(Array.newInstance(type, 1), 0);
    }
}
