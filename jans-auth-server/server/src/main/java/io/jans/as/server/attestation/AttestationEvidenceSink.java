/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.attestation;

import io.jans.as.persistence.model.attestation.AttestationAssessment;

/**
 * Stages the evidence record of an appraisal (the TRACE {@code CREDENTIAL_PROVISIONED} record) inside the appraisal
 * transaction (design §9.3c step 5). The default implementation stages nothing; TRACE emission plugs in here.
 */
public interface AttestationEvidenceSink {

    /**
     * Called inside the appraisal transaction. A failure rolls the whole appraisal back.
     *
     * @return the TRACE record id, or {@code null} when no record is emitted
     */
    String stage(String operationId, AttestationAssessment assessment);
}
