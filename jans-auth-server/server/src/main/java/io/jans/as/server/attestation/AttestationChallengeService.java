/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.attestation;

import java.time.Clock;
import java.util.Date;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;

import io.jans.as.model.attestation.AttestationPurpose;
import io.jans.as.model.attestation.AttestationReason;
import io.jans.as.model.attestation.ChallengeState;
import io.jans.as.model.configuration.AppConfiguration;
import io.jans.as.persistence.model.attestation.AttestationChallenge;
import io.jans.as.persistence.model.attestation.AttestationChallengeAttributes;
import io.jans.orm.exception.VersionMismatchException;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Persistent challenge state machine (design §9.3c): {@code pending -> processing -> completed}, with
 * {@code processing -> pending} after infrastructure failures (bounded by {@code attestationChallengeMaxRetries})
 * and after an expired processing lease, and {@code expired} past {@code expires_at} or the retry limit. Every
 * transition is a compare-and-set on the entry version; the worker lease ({@code leaseEpoch}) fences a worker whose
 * lease expired or was taken over.
 */
@ApplicationScoped
public class AttestationChallengeService {

    public static final String NODE_ID = UUID.randomUUID().toString();
    static final long EXPIRED_ENTRY_RETENTION_MILLIS = 24L * 60 * 60 * 1000;
    static final int REPAIR_BATCH_SIZE = 500;

    @Inject
    private Logger log;

    @Inject
    private AppConfiguration appConfiguration;

    @Inject
    private AttestationStore store;

    private Clock clock = Clock.systemUTC();

    public AttestationChallenge create(String jkt, String clientId, AttestationPurpose purpose, long appraisalGeneration) {
        return persist(newChallenge(jkt, clientId, purpose), appraisalGeneration);
    }

    /**
     * Builds a pending challenge without storing it and without an appraisal generation.
     */
    public AttestationChallenge newChallenge(String jkt, String clientId, AttestationPurpose purpose) {
        long now = clock.millis();
        long expiresAt = now + appConfiguration.getAttestationChallengeLifetimeSeconds() * 1000L;

        AttestationChallenge challenge = new AttestationChallenge();
        challenge.setId(AttestationUtil.randomBase64Url(18));
        challenge.setDn(store.challengeDn(challenge.getId()));
        challenge.setClientId(clientId);
        challenge.setJkt(jkt);
        challenge.setState(ChallengeState.PENDING.getValue());
        challenge.setCreationDate(new Date(now));
        challenge.setExpirationDate(new Date(expiresAt + EXPIRED_ENTRY_RETENTION_MILLIS));
        challenge.setDeletable(true);

        AttestationChallengeAttributes attributes = challenge.getAttributes();
        attributes.setNonce(AttestationUtil.randomBase64Url(32));
        attributes.setPurpose(purpose.getValue());
        attributes.setExpiresAt(expiresAt);
        attributes.setRetryCount(0);
        attributes.setLeaseEpoch(0L);
        return challenge;
    }

    /**
     * Stores a challenge built by {@link #newChallenge} with its appraisal generation.
     */
    public AttestationChallenge persist(AttestationChallenge challenge, long appraisalGeneration) {
        challenge.getAttributes().setAppraisalGeneration(appraisalGeneration);
        store.persist(challenge);
        return challenge;
    }

    public AttestationChallenge find(String challengeId) {
        return store.findChallenge(challengeId);
    }

    /**
     * Claims the challenge for this worker: {@code pending -> processing} with a new lease epoch and operation id.
     */
    public ChallengeClaim claim(String challengeId) {
        AttestationChallenge challenge = store.findChallenge(challengeId);
        if (challenge == null) {
            return ChallengeClaim.of(ChallengeClaim.Outcome.UNKNOWN, null);
        }

        long now = clock.millis();
        ChallengeState state = ChallengeState.fromString(challenge.getState());
        if (state == ChallengeState.COMPLETED) {
            return ChallengeClaim.of(ChallengeClaim.Outcome.USED, challenge);
        }
        if (state == ChallengeState.EXPIRED || state == null || isExpired(challenge, now)) {
            return ChallengeClaim.of(ChallengeClaim.Outcome.EXPIRED, challenge);
        }

        AttestationChallengeAttributes attributes = challenge.getAttributes();
        if (state == ChallengeState.PROCESSING) {
            Long leaseExpiresAt = attributes.getLeaseExpiresAt();
            if (leaseExpiresAt != null && leaseExpiresAt > now) {
                return ChallengeClaim.of(ChallengeClaim.Outcome.IN_PROGRESS, challenge);
            }
            // abandoned lease: counts as an infrastructure retry
            int retries = attributes.getRetryCount() + 1;
            attributes.setRetryCount(retries);
            if (retries > appConfiguration.getAttestationChallengeMaxRetries()) {
                markExpired(challenge);
                return ChallengeClaim.of(ChallengeClaim.Outcome.EXPIRED, challenge);
            }
        }

        challenge.setState(ChallengeState.PROCESSING.getValue());
        attributes.setLeaseHolder(NODE_ID);
        attributes.setLeaseEpoch(attributes.getLeaseEpoch() + 1);
        attributes.setLeaseExpiresAt(now + appConfiguration.getAttestationProcessingLeaseSeconds() * 1000L);
        attributes.setOperationId(UUID.randomUUID().toString());
        try {
            store.updateWithVersion(challenge);
        } catch (VersionMismatchException e) {
            return ChallengeClaim.of(ChallengeClaim.Outcome.IN_PROGRESS, store.findChallenge(challengeId));
        }
        return ChallengeClaim.of(ChallengeClaim.Outcome.CLAIMED, challenge);
    }

    /**
     * Returns a claimed challenge to {@code pending} without a verdict and without counting a retry (the request was
     * rejected before any appraisal). Losing the compare-and-set is ignored: someone else already moved it.
     */
    public void release(AttestationChallenge challenge) {
        challenge.setState(ChallengeState.PENDING.getValue());
        clearLease(challenge.getAttributes());
        try {
            store.updateWithVersion(challenge);
        } catch (VersionMismatchException e) {
            log.trace("Challenge {} moved concurrently while releasing it", challenge.getId());
        }
    }

    /**
     * Fence re-check of design §9.3c step 1, evaluated on the row-locked challenge inside the appraisal transaction.
     *
     * @return {@code null} when this worker may commit, otherwise the {@code invalid_challenge} reason
     */
    public String fenceViolation(AttestationChallenge locked, long leaseEpoch) {
        if (locked == null) {
            return AttestationReason.CHALLENGE_EXPIRED;
        }
        long now = clock.millis();
        if (ChallengeState.fromString(locked.getState()) != ChallengeState.PROCESSING) {
            return AttestationReason.CHALLENGE_IN_PROGRESS;
        }
        AttestationChallengeAttributes attributes = locked.getAttributes();
        if (attributes.getLeaseEpoch() != leaseEpoch) {
            return AttestationReason.CHALLENGE_IN_PROGRESS;
        }
        if (isExpired(locked, now)) {
            return AttestationReason.CHALLENGE_EXPIRED;
        }
        Long leaseExpiresAt = attributes.getLeaseExpiresAt();
        if (leaseExpiresAt == null || now >= leaseExpiresAt) {
            return AttestationReason.CHALLENGE_IN_PROGRESS;
        }
        return null;
    }

    /**
     * Moves the row-locked challenge to its post-appraisal state: {@code completed} after a verdict; after an outage
     * ({@code none}) back to {@code pending} with {@code retry_count++}, or {@code expired} past the retry limit. The
     * nonce and {@code expires_at} are kept so the same evidence can be resubmitted.
     */
    public void finish(AttestationChallenge locked, boolean verdict, String assessmentId) {
        AttestationChallengeAttributes attributes = locked.getAttributes();
        if (verdict) {
            locked.setState(ChallengeState.COMPLETED.getValue());
            attributes.setCompletedAssessmentId(assessmentId);
        } else {
            int retries = attributes.getRetryCount() + 1;
            attributes.setRetryCount(retries);
            locked.setState(retries > appConfiguration.getAttestationChallengeMaxRetries()
                    ? ChallengeState.EXPIRED.getValue() : ChallengeState.PENDING.getValue());
        }
        clearLease(attributes);
        store.updateWithVersion(locked);
    }

    /**
     * Returns challenges whose processing lease expired (the worker crashed) to {@code pending} with
     * {@code retry_count++}, or to {@code expired} past the retry limit or past {@code expires_at}.
     *
     * @return number of repaired challenges
     */
    public int repairExpiredLeases() {
        long now = clock.millis();
        List<AttestationChallenge> processing = store.findChallengesInState(ChallengeState.PROCESSING.getValue(), REPAIR_BATCH_SIZE);
        int repaired = 0;
        for (AttestationChallenge challenge : processing) {
            AttestationChallengeAttributes attributes = challenge.getAttributes();
            Long leaseExpiresAt = attributes.getLeaseExpiresAt();
            if (leaseExpiresAt != null && leaseExpiresAt > now) {
                continue;
            }
            int retries = attributes.getRetryCount() + 1;
            attributes.setRetryCount(retries);
            boolean expire = isExpired(challenge, now) || retries > appConfiguration.getAttestationChallengeMaxRetries();
            challenge.setState(expire ? ChallengeState.EXPIRED.getValue() : ChallengeState.PENDING.getValue());
            clearLease(attributes);
            try {
                store.updateWithVersion(challenge);
                repaired++;
            } catch (VersionMismatchException e) {
                log.trace("Challenge {} moved concurrently during lease repair", challenge.getId());
            }
        }
        return repaired;
    }

    public boolean isExpired(AttestationChallenge challenge, long now) {
        Long expiresAt = challenge.getAttributes().getExpiresAt();
        return expiresAt == null || now >= expiresAt;
    }

    public long expiresInSeconds(AttestationChallenge challenge) {
        Long expiresAt = challenge.getAttributes().getExpiresAt();
        return expiresAt == null ? 0 : Math.max(0, (expiresAt - clock.millis()) / 1000);
    }

    private void markExpired(AttestationChallenge challenge) {
        challenge.setState(ChallengeState.EXPIRED.getValue());
        clearLease(challenge.getAttributes());
        try {
            store.updateWithVersion(challenge);
        } catch (VersionMismatchException e) {
            log.trace("Challenge {} moved concurrently while expiring it", challenge.getId());
        }
    }

    private static void clearLease(AttestationChallengeAttributes attributes) {
        attributes.setLeaseHolder(null);
        attributes.setLeaseExpiresAt(null);
    }

    public Clock getClock() {
        return clock;
    }

    public void setClock(Clock clock) {
        this.clock = clock;
    }
}
