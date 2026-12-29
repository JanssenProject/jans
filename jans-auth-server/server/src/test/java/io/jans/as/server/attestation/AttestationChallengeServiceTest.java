/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.attestation;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNotEquals;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import io.jans.as.model.attestation.AttestationPurpose;
import io.jans.as.model.attestation.AttestationReason;
import io.jans.as.model.attestation.ChallengeState;
import io.jans.as.persistence.model.attestation.AttestationChallenge;

public class AttestationChallengeServiceTest {

    private AttestationTestFixture f;
    private AttestationChallengeService service;

    @BeforeMethod
    public void setUp() {
        f = new AttestationTestFixture();
        service = f.challengeService;
    }

    @Test
    public void create_setsTtlNonceAndPendingState() {
        AttestationChallenge challenge = service.create("jkt", null, AttestationPurpose.ENROLL, 7);

        AttestationChallenge stored = f.challenge(challenge.getId());
        assertEquals(stored.getState(), "pending");
        assertEquals(stored.getAttributes().getExpiresAt().longValue(), f.clock.millis() + 300_000L);
        assertEquals(stored.getAttributes().getAppraisalGeneration().longValue(), 7L);
        assertTrue(stored.getExpirationDate().getTime() > stored.getAttributes().getExpiresAt());
        assertTrue(stored.isDeletable());
        assertEquals(service.expiresInSeconds(stored), 300L);
    }

    @Test
    public void newChallenge_buildsPendingChallengeWithoutStoringIt() {
        AttestationChallenge challenge = service.newChallenge("jkt", null, AttestationPurpose.ENROLL);

        assertEquals(challenge.getState(), "pending");
        assertNotNull(challenge.getAttributes().getNonce());
        assertNull(challenge.getAttributes().getAppraisalGeneration());
        assertNull(f.challenge(challenge.getId()));
    }

    @Test
    public void persist_builtChallenge_storesItWithGeneration() {
        AttestationChallenge challenge = service.newChallenge("jkt", null, AttestationPurpose.ENROLL);

        service.persist(challenge, 3);

        assertEquals(f.challenge(challenge.getId()).getAttributes().getAppraisalGeneration().longValue(), 3L);
    }

    @Test
    public void claim_pendingChallenge_movesToProcessingWithNewLeaseAndOperation() {
        AttestationChallenge challenge = service.create("jkt", null, AttestationPurpose.ENROLL, 1);

        ChallengeClaim claim = service.claim(challenge.getId());

        assertTrue(claim.isClaimed());
        AttestationChallenge stored = f.challenge(challenge.getId());
        assertEquals(stored.getState(), "processing");
        assertEquals(stored.getAttributes().getLeaseEpoch(), 1L);
        assertEquals(stored.getAttributes().getLeaseHolder(), AttestationChallengeService.NODE_ID);
        assertEquals(stored.getAttributes().getLeaseExpiresAt().longValue(), f.clock.millis() + 30_000L);
        assertTrue(stored.getAttributes().getOperationId() != null);
    }

    @Test
    public void claim_concurrentSubmissions_exactlyOneClaimsTheChallenge() throws Exception {
        AttestationChallenge challenge = service.create("jkt", null, AttestationPurpose.ENROLL, 1);
        int threads = 8;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        try {
            List<Future<ChallengeClaim>> results = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                results.add(executor.submit(() -> {
                    start.await(5, TimeUnit.SECONDS);
                    return service.claim(challenge.getId());
                }));
            }
            start.countDown();

            int claimed = 0;
            for (Future<ChallengeClaim> result : results) {
                ChallengeClaim claim = result.get(10, TimeUnit.SECONDS);
                if (claim.isClaimed()) {
                    claimed++;
                } else {
                    assertEquals(claim.getOutcome(), ChallengeClaim.Outcome.IN_PROGRESS);
                    assertTrue(!claim.getOutcome().offersFreshChallenge());
                }
            }
            assertEquals(claimed, 1);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void claim_unknownChallenge() {
        ChallengeClaim claim = service.claim("missing");

        assertEquals(claim.getOutcome(), ChallengeClaim.Outcome.UNKNOWN);
        assertTrue(claim.getOutcome().offersFreshChallenge());
    }

    @Test
    public void claim_completedChallenge_isUsed() {
        AttestationChallenge challenge = claimed();
        finishInTransaction(challenge, true);

        assertEquals(service.claim(challenge.getId()).getOutcome(), ChallengeClaim.Outcome.USED);
    }

    @Test
    public void claim_afterExpiresAt_isExpired() {
        AttestationChallenge challenge = service.create("jkt", null, AttestationPurpose.ENROLL, 1);
        f.clock.advanceSeconds(300);

        assertEquals(service.claim(challenge.getId()).getOutcome(), ChallengeClaim.Outcome.EXPIRED);
    }

    @Test
    public void claim_processingWithLiveLease_isInProgress() {
        AttestationChallenge challenge = claimed();

        assertEquals(service.claim(challenge.getId()).getOutcome(), ChallengeClaim.Outcome.IN_PROGRESS);
    }

    @Test
    public void claim_processingWithExpiredLease_isReclaimedAsRetryWithHigherEpoch() {
        AttestationChallenge challenge = claimed();
        f.clock.advanceSeconds(31);

        ChallengeClaim claim = service.claim(challenge.getId());

        assertTrue(claim.isClaimed());
        AttestationChallenge stored = f.challenge(challenge.getId());
        assertEquals(stored.getAttributes().getLeaseEpoch(), 2L);
        assertEquals(stored.getAttributes().getRetryCount(), 1);
    }

    @Test
    public void claim_eachAttemptGetsADistinctOperationId() {
        AttestationChallenge challenge = claimed();
        String first = f.challenge(challenge.getId()).getAttributes().getOperationId();
        f.clock.advanceSeconds(31);
        service.claim(challenge.getId());

        assertNotEquals(f.challenge(challenge.getId()).getAttributes().getOperationId(), first);
    }

    @Test
    public void release_returnsToPendingWithoutCountingRetry() {
        AttestationChallenge challenge = claimed();

        service.release(f.challenge(challenge.getId()));

        AttestationChallenge stored = f.challenge(challenge.getId());
        assertEquals(stored.getState(), "pending");
        assertEquals(stored.getAttributes().getRetryCount(), 0);
        assertNull(stored.getAttributes().getLeaseExpiresAt());
    }

    @Test
    public void finish_withVerdict_completes() {
        AttestationChallenge challenge = claimed();

        finishInTransaction(challenge, true);

        AttestationChallenge stored = f.challenge(challenge.getId());
        assertEquals(stored.getState(), "completed");
        assertEquals(stored.getAttributes().getCompletedAssessmentId(), "att_x");
    }

    @Test
    public void finish_withoutVerdict_returnsToPendingKeepingNonce() {
        AttestationChallenge challenge = claimed();
        String nonce = challenge.getAttributes().getNonce();

        finishInTransaction(challenge, false);

        AttestationChallenge stored = f.challenge(challenge.getId());
        assertEquals(stored.getState(), "pending");
        assertEquals(stored.getAttributes().getRetryCount(), 1);
        assertEquals(stored.getAttributes().getNonce(), nonce);
    }

    @Test
    public void fenceViolation_detectsForeignEpochExpiredLeaseExpiredChallengeAndWrongState() {
        AttestationChallenge challenge = claimed();
        AttestationChallenge stored = f.challenge(challenge.getId());
        long epoch = stored.getAttributes().getLeaseEpoch();

        assertNull(service.fenceViolation(stored, epoch));
        assertEquals(service.fenceViolation(stored, epoch + 1), AttestationReason.CHALLENGE_IN_PROGRESS);
        assertEquals(service.fenceViolation(null, epoch), AttestationReason.CHALLENGE_EXPIRED);

        f.clock.advanceSeconds(30);
        assertEquals(service.fenceViolation(stored, epoch), AttestationReason.CHALLENGE_IN_PROGRESS);

        f.clock.advanceSeconds(300);
        assertEquals(service.fenceViolation(stored, epoch), AttestationReason.CHALLENGE_EXPIRED);

        stored.setState(ChallengeState.COMPLETED.getValue());
        assertEquals(service.fenceViolation(stored, epoch), AttestationReason.CHALLENGE_IN_PROGRESS);
    }

    @Test
    public void repairExpiredLeases_returnsAbandonedChallengesToPending() {
        AttestationChallenge abandoned = claimed();
        AttestationChallenge live = claimed();
        f.clock.advanceSeconds(20);
        service.claim(live.getId());
        AttestationChallenge renewed = service.create("jkt", null, AttestationPurpose.ENROLL, 3);
        service.claim(renewed.getId());
        f.clock.advanceSeconds(11);

        int repaired = service.repairExpiredLeases();

        assertEquals(repaired, 2);
        assertEquals(f.challengeState(abandoned.getId()), ChallengeState.PENDING);
        assertEquals(f.challenge(abandoned.getId()).getAttributes().getRetryCount(), 1);
        assertEquals(f.challengeState(renewed.getId()), ChallengeState.PROCESSING);
    }

    @Test
    public void repairExpiredLeases_pastRetryLimitExpiresTheChallenge() {
        f.appConfiguration.setAttestationChallengeMaxRetries(1);
        AttestationChallenge challenge = claimed();
        f.clock.advanceSeconds(31);
        service.repairExpiredLeases();
        service.claim(challenge.getId());
        f.clock.advanceSeconds(31);

        service.repairExpiredLeases();

        assertEquals(f.challengeState(challenge.getId()), ChallengeState.EXPIRED);
    }

    @Test
    public void repairExpiredLeases_challengePastExpiresAtBecomesExpired() {
        AttestationChallenge challenge = claimed();
        f.clock.advanceSeconds(301);

        service.repairExpiredLeases();

        assertEquals(f.challengeState(challenge.getId()), ChallengeState.EXPIRED);
    }

    private AttestationChallenge claimed() {
        AttestationChallenge challenge = service.create("jkt", null, AttestationPurpose.ENROLL, 1);
        assertTrue(service.claim(challenge.getId()).isClaimed());
        return f.challenge(challenge.getId());
    }

    private void finishInTransaction(AttestationChallenge challenge, boolean verdict) {
        f.store.inTransaction(() -> {
            AttestationChallenge locked = f.store.findForUpdate(AttestationChallenge.class, challenge.getDn());
            service.finish(locked, verdict, "att_x");
            return null;
        });
    }
}
