/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.orm.sql.operation.impl;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNull;

import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

public class JdbcProxyDefaultsTest {

    @DataProvider
    public Object[][] primitives() {
        return new Object[][] {
            { boolean.class, false }, { byte.class, (byte) 0 }, { short.class, (short) 0 }, { char.class, (char) 0 },
            { int.class, 0 }, { long.class, 0L }, { float.class, 0f }, { double.class, 0d }
        };
    }

    @Test(dataProvider = "primitives")
    public void primitiveTypesGetZeroOrFalse(Class<?> type, Object expected) {
        Object value = JdbcProxyDefaults.defaultValue(type);

        assertEquals(value, expected);
    }

    @DataProvider
    public Object[][] referenceTypes() {
        return new Object[][] { { void.class }, { String.class }, { int[].class }, { Object.class } };
    }

    @Test(dataProvider = "referenceTypes")
    public void voidAndReferenceTypesGetNull(Class<?> type) {
        Object value = JdbcProxyDefaults.defaultValue(type);

        assertNull(value);
    }
}
