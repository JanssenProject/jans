/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.orm.sql.operation.impl;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertTrue;

import java.util.Collections;

import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import io.jans.orm.sql.operation.impl.CircuitBreakerConnectionFactoryTest.LogEvent;
import io.jans.orm.sql.operation.impl.CircuitBreakerConnectionFactoryTest.RecordingLog;

/**
 * Checks how {@code connection.pool.circuit-breaker-enabled} is read: only an explicit false turns the
 * breaker off, and a value that is neither true nor false is reported once and keeps it on.
 */
public class SqlConnectionProviderCircuitBreakerSwitchTest {

    private static final String IGNORED_VALUE_MESSAGE = "Ignoring value '{}' of connection.pool.circuit-breaker-enabled: "
            + "expected true or false; the circuit breaker stays enabled";

    @DataProvider
    public Object[][] unrecognisedValues() {
        return new Object[][] { { "ture" }, { "yes" }, { " on " } };
    }

    @DataProvider
    public Object[][] acceptedAndDefaultValues() {
        return new Object[][] {
            { null, true }, { "", true }, { "  ", true }, { "true", true }, { " TRUE ", true },
            { "false", false }, { "FALSE ", false }
        };
    }

    @Test(dataProvider = "unrecognisedValues")
    public void parseCircuitBreakerEnabledKeepsBreakerOnAndWarnsOnceWithRawValueForUnrecognisedValue(String rawValue) {
        RecordingLog log = new RecordingLog();

        boolean enabled = SqlConnectionProvider.parseCircuitBreakerEnabled(rawValue, log.logger);

        assertTrue(enabled, "An unrecognised value must not turn the breaker off");
        assertEquals(log.events.size(), 1, "Exactly one log call expected, got: " + log.events);
        LogEvent warning = log.events.get(0);
        assertEquals(warning.level, "warn");
        assertEquals(warning.format, IGNORED_VALUE_MESSAGE);
        assertEquals(warning.arguments, Collections.singletonList(rawValue));
    }

    @Test(dataProvider = "acceptedAndDefaultValues")
    public void parseCircuitBreakerEnabledReturnsValueWithoutLoggingForAcceptedAndDefaultValues(String rawValue,
            boolean expectedEnabled) {
        RecordingLog log = new RecordingLog();

        boolean enabled = SqlConnectionProvider.parseCircuitBreakerEnabled(rawValue, log.logger);

        assertEquals(enabled, expectedEnabled);
        assertTrue(log.events.isEmpty(), "Nothing may be logged, got: " + log.events);
    }
}
