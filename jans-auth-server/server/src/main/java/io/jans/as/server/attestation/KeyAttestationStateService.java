/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.attestation;

import java.time.Clock;
import java.util.ArrayList;

import org.slf4j.Logger;

import io.jans.as.model.attestation.AttestationStatus;
import io.jans.as.model.configuration.AppConfiguration;
import io.jans.as.persistence.model.attestation.AttestationAssessment;
import io.jans.as.persistence.model.attestation.KeyAttestationState;
import io.jans.as.persistence.model.attestation.KeyAttestationStateAttributes;
import io.jans.orm.exception.VersionMismatchException;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * The single authoritative attestation state per {@code (client_id, jkt)} (design §9.7, §10.4). {@code revision}
 * ({@code jansVersion}) orders writes; {@code appraisalGeneration} orders evidence, so an older appraisal never
 * overwrites a newer one even when it commits later.
 */
@ApplicationScoped
public class KeyAttestationStateService {

    @Inject
    private Logger log;

    @Inject
    private AppConfiguration appConfiguration;

    @Inject
    private AttestationStore store;

    private Clock clock = Clock.systemUTC();

    public KeyAttestationState getKeyState(String clientId, String jkt) {
        return store.findKeyState(clientId, jkt);
    }

    /**
     * Write-through of a supersession-eligible verdict (design §9.3c step 3). Must run inside the appraisal
     * transaction: the state row is locked, then overwritten only if the assessment's generation is strictly newer.
     * An absent row is left absent (the first state of a key is created by enrollment, not by appraisal).
     *
     * @return {@code true} when the state row was overwritten
     */
    public boolean overwriteIfNewer(AttestationAssessment assessment) {
        if (assessment.getClientId() == null) {
            return false;
        }
        KeyAttestationState state = store.findForUpdate(KeyAttestationState.class,
                store.keyStateDn(assessment.getClientId(), assessment.getJkt()));
        if (state == null) {
            log.debug("No attestation state for client {} key {}; appraisal recorded as evidence only", assessment.getClientId(), assessment.getJkt());
            return false;
        }
        Long generation = assessment.getAttributes().getAppraisalGeneration();
        if (generation == null || generation <= state.getAttributes().getAppraisalGeneration()) {
            log.debug("Appraisal generation {} is not newer than state generation {}; state unchanged", generation,
                    state.getAttributes().getAppraisalGeneration());
            return false;
        }
        apply(state, assessment);
        store.updateWithVersion(state);
        return true;
    }

    /**
     * Creates the first state of a key at revision 0 (enrollment, design §9.5 step 5). Idempotent: an existing row is
     * left unchanged.
     *
     * @return {@code true} when the row was created
     */
    public boolean initialize(String clientId, String jkt, AttestationAssessment assessment) {
        KeyAttestationState state = new KeyAttestationState();
        String dn = store.keyStateDn(clientId, jkt);
        state.setDn(dn);
        state.setId(AttestationStore.keyStateId(clientId, jkt));
        state.setClientId(clientId);
        state.setJkt(jkt);
        apply(state, assessment);
        return store.insertIfAbsent(state, dn, KeyAttestationState.class);
    }

    /**
     * Whether the state authorizes issuance now (design §10.4 gate).
     */
    public boolean isUsableForIssuance(KeyAttestationState state, Integer clientMaxAgeSeconds) {
        if (state == null) {
            return false;
        }
        AttestationStatus status = AttestationStatus.fromString(state.getStatus());
        if (status != AttestationStatus.AFFIRMING
                && !(status == AttestationStatus.WARNING && Boolean.TRUE.equals(appConfiguration.getAttestationAcceptWarning()))) {
            return false;
        }
        long now = clock.millis();
        KeyAttestationStateAttributes attributes = state.getAttributes();
        if (attributes.getExpiresAt() == null || attributes.getExpiresAt() <= now) {
            return false;
        }
        long maxAge = appConfiguration.getAttestationMaxAgeForIssuanceSeconds();
        if (clientMaxAgeSeconds != null && clientMaxAgeSeconds > 0) {
            maxAge = Math.min(maxAge, clientMaxAgeSeconds);
        }
        if (attributes.getAppraisedAt() == null || attributes.getAppraisedAt() < now - maxAge * 1000L) {
            return false;
        }
        return !(Boolean.TRUE.equals(appConfiguration.getAttestationRequireFreshPerIssuance()) && attributes.isConsumed());
    }

    /**
     * Issuance commit check without consumption: the row still exists at {@code revision}.
     */
    public boolean stillCurrent(String clientId, String jkt, long revision) {
        KeyAttestationState state = store.findKeyState(clientId, jkt);
        return state != null && state.getRevision() != null && state.getRevision() == revision;
    }

    /**
     * Consumes the state for exactly one issuance: compare-and-set on {@code revision} with {@code consumed = false}.
     */
    public boolean compareAndConsume(String clientId, String jkt, long revision, String svidJti) {
        KeyAttestationState state = store.findKeyState(clientId, jkt);
        if (state == null || state.getRevision() == null || state.getRevision() != revision || state.getAttributes().isConsumed()) {
            return false;
        }
        state.getAttributes().setConsumed(true);
        state.getAttributes().setConsumedByJti(svidJti);
        try {
            store.updateWithVersion(state);
            return true;
        } catch (VersionMismatchException e) {
            return false;
        }
    }

    private static void apply(KeyAttestationState state, AttestationAssessment assessment) {
        state.setStatus(assessment.getStatus());
        KeyAttestationStateAttributes attributes = state.getAttributes();
        attributes.setAppraisalGeneration(assessment.getAttributes().getAppraisalGeneration());
        attributes.setAppraisedAt(assessment.getAppraisedAt() != null ? assessment.getAppraisedAt().getTime() : null);
        attributes.setExpiresAt(assessment.getAttributes().getExpiresAt());
        attributes.setAssessmentId(assessment.getId());
        attributes.setConsumed(false);
        attributes.setConsumedByJti(null);
        attributes.setReasons(new ArrayList<>(assessment.getAttributes().getReasons()));
    }

    public void setClock(Clock clock) {
        this.clock = clock;
    }
}
