/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.trace.producer;

import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

import java.util.List;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.testng.annotations.Test;

import io.jans.as.model.common.FeatureFlagType;
import io.jans.as.model.configuration.AppConfiguration;

public class TraceGateTest {

    @Test
    public void bootstrapRequiresExplicitOptInAndDoesNotEnableEmission() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        assertFalse(mapper.readValue("{}", AppConfiguration.class).isTraceEmitTokenExchangeBootstrap());
        AppConfiguration disabled = mapper.readValue(
                "{\"traceEmitTokenExchangeBootstrap\":false,\"featureFlags\":[\"trace_emission\"]}", AppConfiguration.class);
        assertFalse(disabled.isTraceEmitTokenExchangeBootstrap());
        assertTrue(TraceGate.isEnabled(disabled));
        AppConfiguration enabled = mapper.readValue("{\"traceEmitTokenExchangeBootstrap\":true}", AppConfiguration.class);
        assertTrue(enabled.isTraceEmitTokenExchangeBootstrap());
        assertFalse(TraceGate.isEnabled(enabled));
    }

    @Test
    public void defaultConfigurationIsOff() {
        assertFalse(TraceGate.isEnabled(new AppConfiguration()));
    }

    @Test
    public void emptyFeatureFlagsAloneDoNotEnable() {
        AppConfiguration conf = new AppConfiguration();
        conf.setFeatureFlags(List.of());
        assertFalse(TraceGate.isEnabled(conf));
    }

    @Test
    public void otherFeatureFlagDoesNotEnableTrace() {
        AppConfiguration conf = new AppConfiguration();
        conf.setFeatureFlags(List.of("identity_assertion_authz_grant"));
        assertFalse(TraceGate.isEnabled(conf));
    }

    @Test
    public void unknownFeatureFlagDoesNotEnableTrace() {
        AppConfiguration conf = new AppConfiguration();
        conf.setFeatureFlags(List.of("unrecognized_flag"));
        assertFalse(TraceGate.isEnabled(conf));
    }

    @Test
    public void traceOnlyKeepsExistingFeatureDefaults() {
        AppConfiguration conf = new AppConfiguration();
        conf.setFeatureFlags(List.of("trace_emission"));
        assertTrue(TraceGate.isEnabled(conf));
        assertTrue(conf.isFeatureEnabled(FeatureFlagType.REGISTRATION));
        assertTrue(conf.isFeatureEnabled(FeatureFlagType.CIBA));

        conf.setFeatureFlags(List.of("trace_emission", "registration"));
        assertTrue(TraceGate.isEnabled(conf));
        assertTrue(conf.isFeatureEnabled(FeatureFlagType.REGISTRATION));
        assertFalse(conf.isFeatureEnabled(FeatureFlagType.CIBA));
    }

    @Test
    public void explicitFlagEnablesTrace() {
        AppConfiguration conf = new AppConfiguration();
        conf.setFeatureFlags(List.of("trace_emission"));
        assertTrue(TraceGate.isEnabled(conf));
    }

    @Test
    public void legacyPropertyIsIgnoredWhenLoadingConfiguration() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        AppConfiguration withoutFlag = mapper.readValue("{\"enabledTraceEmission\":true}", AppConfiguration.class);
        AppConfiguration withFlag = mapper.readValue(
                "{\"enabledTraceEmission\":false,\"featureFlags\":[\"trace_emission\"]}", AppConfiguration.class);

        assertFalse(TraceGate.isEnabled(withoutFlag));
        assertTrue(TraceGate.isEnabled(withFlag));
    }

    @Test
    public void nullConfigurationIsOff() {
        assertFalse(TraceGate.isEnabled(null));
    }
}
