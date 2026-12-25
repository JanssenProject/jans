/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.trace.producer;

import io.jans.as.model.common.FeatureFlagType;
import io.jans.as.model.configuration.AppConfiguration;

/**
 * The on/off rule for TRACE emission. Both the trace_emission feature flag and enabledTraceEmission must be on.
 * The flag alone is not enough: with an empty featureFlags list every flag counts as enabled.
 */
public final class TraceGate {

    private TraceGate() {
    }

    public static boolean isEnabled(AppConfiguration appConfiguration) {
        return appConfiguration != null
                && Boolean.TRUE.equals(appConfiguration.getEnabledTraceEmission())
                && appConfiguration.isFeatureEnabled(FeatureFlagType.TRACE_EMISSION);
    }
}
