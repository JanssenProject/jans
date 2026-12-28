/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.attestation;

import org.slf4j.Logger;

import io.jans.as.persistence.model.attestation.AttestationAssessment;
import io.jans.as.persistence.model.attestation.AttestationChallenge;
import io.jans.as.persistence.model.attestation.KeyAttestationState;
import io.jans.as.persistence.model.attestation.KeyGeneration;
import io.jans.orm.exception.VersionMismatchException;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Allocates the strictly increasing per-key {@code appraisalGeneration} (design §9.3) by compare-and-set on a per-key
 * counter row. When the counter row is missing it is re-created above the highest generation seen on the key's
 * challenges, assessments and states, so a lost counter never goes backwards.
 */
@ApplicationScoped
public class KeyGenerationService {

    static final int MAX_ATTEMPTS = 50;
    private static final int MAX_BACKOFF_MILLIS = 20;

    @Inject
    private Logger log;

    @Inject
    private AttestationStore store;

    /**
     * Allocates the next appraisal generation of a key with a compare-and-set on its counter row.
     * <p>
     * Generations are unique while the counter row exists, and the server never deletes it. If the row is removed
     * outside the server, the counter restarts from the highest generation stored in challenges, assessments and key
     * states. A generation that was allocated but whose challenge was not stored yet can then be allocated again.
     */
    public long next(String jkt) {
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            KeyGeneration counter = store.findKeyGeneration(jkt);
            if (counter == null) {
                KeyGeneration created = new KeyGeneration();
                String dn = store.keyGenerationDn(jkt);
                created.setDn(dn);
                created.setId(AttestationStore.keyGenerationId(jkt));
                created.setJkt(jkt);
                long generation = recoverHighestGeneration(jkt) + 1;
                created.setGeneration(generation);
                if (store.insertIfAbsent(created, dn, KeyGeneration.class)) {
                    return generation;
                }
                continue;
            }

            long generation = counter.getGeneration() + 1;
            counter.setGeneration(generation);
            try {
                store.updateWithVersion(counter);
                return generation;
            } catch (VersionMismatchException e) {
                log.trace("Concurrent appraisal generation allocation for jkt {}, retrying", jkt);
                backoff(attempt);
            }
        }
        throw new IllegalStateException("Failed to allocate appraisal generation for key after " + MAX_ATTEMPTS + " attempts");
    }

    private static void backoff(int attempt) {
        long bound = Math.min(MAX_BACKOFF_MILLIS, 1L + attempt);
        try {
            Thread.sleep(java.util.concurrent.ThreadLocalRandom.current().nextLong(bound + 1));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while allocating appraisal generation", e);
        }
    }

    long recoverHighestGeneration(String jkt) {
        long highest = 0;
        for (AttestationChallenge challenge : store.findByJkt(store.challengesBaseDn(), AttestationChallenge.class, jkt)) {
            Long generation = challenge.getAttributes().getAppraisalGeneration();
            if (generation != null) {
                highest = Math.max(highest, generation);
            }
        }
        for (AttestationAssessment assessment : store.findByJkt(store.assessmentsBaseDn(), AttestationAssessment.class, jkt)) {
            Long generation = assessment.getAttributes().getAppraisalGeneration();
            if (generation != null) {
                highest = Math.max(highest, generation);
            }
        }
        for (KeyAttestationState state : store.findByJkt(store.keyStatesBaseDn(), KeyAttestationState.class, jkt)) {
            highest = Math.max(highest, state.getAttributes().getAppraisalGeneration());
        }
        return highest;
    }
}
