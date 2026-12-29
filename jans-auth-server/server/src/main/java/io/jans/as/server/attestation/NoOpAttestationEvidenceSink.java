/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.attestation;

import io.jans.as.persistence.model.attestation.AttestationAssessment;
import jakarta.enterprise.context.ApplicationScoped;

/**
 * Default evidence sink: TRACE emission is not enabled, nothing is staged.
 */
@ApplicationScoped
public class NoOpAttestationEvidenceSink implements AttestationEvidenceSink {

    @Override
    public String stage(String operationId, AttestationAssessment assessment) {
        return null;
    }
}
