/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.trace.producer;

import io.jans.as.model.common.FeatureFlagType;
import io.jans.as.model.configuration.AppConfiguration;

/**
 * TRACE emission requires explicit opt-in via the trace_emission feature flag.
 */
public final class TraceGate {

    private TraceGate() {
    }

    public static boolean isEnabled(AppConfiguration appConfiguration) {
        return appConfiguration != null
                && FeatureFlagType.from(appConfiguration).contains(FeatureFlagType.TRACE_EMISSION);
    }
}
