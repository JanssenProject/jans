/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.trace.producer;

import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertThrows;
import static org.testng.Assert.expectThrows;

import org.testng.annotations.Test;

public class TraceUrlValidatorTest {

    @Test
    public void httpsAndLoopbackHttpAreAccepted() {
        TraceUrlValidator.requireSecure("https://lock.example.org/audit/trace", "audit.trace_endpoint");
        TraceUrlValidator.requireSecure("http://localhost:8080/audit/trace", "audit.trace_endpoint");
    }

    @Test
    public void remoteHttpIsRejectedWithoutEchoingCredentials() {
        IllegalArgumentException e = expectThrows(IllegalArgumentException.class,
                () -> TraceUrlValidator.requireSecure("http://user:secret@lock.example.org/audit/trace", "audit.trace_endpoint"));
        assertFalse(e.getMessage().contains("secret"));
    }

    @Test
    public void userInfoCannotFakeLoopback() {
        assertThrows(IllegalArgumentException.class,
                () -> TraceUrlValidator.requireSecure("http://localhost@lock.example.org/audit/trace", "audit.trace_endpoint"));
    }

    @Test
    public void nullIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> TraceUrlValidator.requireSecure(null, "audit.trace_endpoint"));
    }
}
