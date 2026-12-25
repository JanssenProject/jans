/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.trace.producer;

import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.testng.annotations.Test;

import io.jans.as.model.configuration.AppConfiguration;

public class TraceGateTest {

    @Test
    public void defaultConfigurationIsOff() {
        assertFalse(TraceGate.isEnabled(new AppConfiguration()));
    }

    @Test
    public void emptyFeatureFlagsAloneDoNotEnable() {
        AppConfiguration conf = new AppConfiguration();
        conf.setFeatureFlags(new ArrayList<>());
        assertFalse(TraceGate.isEnabled(conf));
    }

    @Test
    public void switchWithoutFlagIsOff() {
        AppConfiguration conf = new AppConfiguration();
        conf.setFeatureFlags(new ArrayList<>(List.of("identity_assertion_authz_grant")));
        conf.setEnabledTraceEmission(true);
        assertFalse(TraceGate.isEnabled(conf));
    }

    @Test
    public void flagAndSwitchEnable() {
        AppConfiguration conf = new AppConfiguration();
        conf.setFeatureFlags(new ArrayList<>(List.of("trace_emission")));
        conf.setEnabledTraceEmission(true);
        assertTrue(TraceGate.isEnabled(conf));
    }

    @Test
    public void nullConfigurationIsOff() {
        assertFalse(TraceGate.isEnabled(null));
    }
}
