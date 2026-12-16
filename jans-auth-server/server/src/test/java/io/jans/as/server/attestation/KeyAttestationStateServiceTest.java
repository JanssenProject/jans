/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.attestation;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import io.jans.as.persistence.model.attestation.AttestationAssessment;
import io.jans.as.persistence.model.attestation.KeyAttestationState;

public class KeyAttestationStateServiceTest {

    private static final String CLIENT = "client-1";
    private static final String JKT = "jkt-1";

    private AttestationTestFixture f;
    private KeyAttestationStateService service;

    @BeforeMethod
    public void setUp() {
        f = new AttestationTestFixture();
        service = f.keyStateService;
    }

    @Test
    public void initialize_createsRowAtRevisionZeroAndIsIdempotent() {
        assertTrue(service.initialize(CLIENT, JKT, assessment("affirming", 1)));
        assertFalse(service.initialize(CLIENT, JKT, assessment("contraindicated", 2)));

        KeyAttestationState state = service.getKeyState(CLIENT, JKT);
        assertEquals(state.getRevision().longValue(), 0L);
        assertEquals(state.getStatus(), "affirming");
    }

    @Test
    public void oneRowPerClientAndKey() {
        service.initialize(CLIENT, JKT, assessment("affirming", 1));
        service.initialize(CLIENT, "jkt-2", assessment("affirming", 1));
        service.initialize("client-2", JKT, assessment("affirming", 1));

        assertEquals(f.db.all(KeyAttestationState.class).size(), 3);
    }

    @Test
    public void overwriteIfNewer_newerGenerationOverwritesInPlaceAndBumpsRevision() {
        service.initialize(CLIENT, JKT, assessment("affirming", 1));

        boolean written = f.store.inTransaction(() -> service.overwriteIfNewer(assessment("contraindicated", 2)));

        assertTrue(written);
        KeyAttestationState state = service.getKeyState(CLIENT, JKT);
        assertEquals(state.getStatus(), "contraindicated");
        assertEquals(state.getRevision().longValue(), 1L);
        assertEquals(state.getAttributes().getAppraisalGeneration(), 2L);
    }

    @Test
    public void overwriteIfNewer_olderOrEqualGenerationIsSkipped() {
        service.initialize(CLIENT, JKT, assessment("contraindicated", 5));

        assertFalse(f.store.inTransaction(() -> service.overwriteIfNewer(assessment("affirming", 4))));
        assertFalse(f.store.inTransaction(() -> service.overwriteIfNewer(assessment("affirming", 5))));

        assertEquals(service.getKeyState(CLIENT, JKT).getStatus(), "contraindicated");
        assertEquals(service.getKeyState(CLIENT, JKT).getRevision().longValue(), 0L);
    }

    @Test
    public void overwriteIfNewer_absentRowIsNotCreated() {
        assertFalse(f.store.inTransaction(() -> service.overwriteIfNewer(assessment("affirming", 1))));
        assertEquals(f.db.all(KeyAttestationState.class).size(), 0);
    }

    @Test(expectedExceptions = IllegalStateException.class)
    public void overwriteIfNewer_outsideTransaction_isRefused() {
        service.initialize(CLIENT, JKT, assessment("affirming", 1));
        service.overwriteIfNewer(assessment("contraindicated", 2));
    }

    @Test
    public void overwrite_resetsConsumption() {
        service.initialize(CLIENT, JKT, assessment("affirming", 1));
        assertTrue(service.compareAndConsume(CLIENT, JKT, 0L, "jti-1"));

        f.store.inTransaction(() -> service.overwriteIfNewer(assessment("affirming", 2)));

        assertFalse(service.getKeyState(CLIENT, JKT).getAttributes().isConsumed());
    }

    @Test
    public void isUsableForIssuance_affirmingFreshState() {
        assertTrue(service.isUsableForIssuance(seed("affirming", 0, 900), null));
    }

    @Test
    public void isUsableForIssuance_rejectsNoneContraindicatedAndMissing() {
        assertFalse(service.isUsableForIssuance(null, null));
        assertFalse(service.isUsableForIssuance(seed("contraindicated", 0, 900), null));
    }

    @Test
    public void isUsableForIssuance_warningOnlyWhenAccepted() {
        KeyAttestationState state = seed("warning", 0, 900);
        assertFalse(service.isUsableForIssuance(state, null));

        f.appConfiguration.setAttestationAcceptWarning(true);
        assertTrue(service.isUsableForIssuance(state, null));
    }

    @Test
    public void isUsableForIssuance_pastExpiresAtIsRejectedEvenInsideMaxAge() {
        f.appConfiguration.setAttestationMaxAgeForIssuanceSeconds(3600);
        KeyAttestationState state = seed("affirming", 0, 60);
        f.clock.advanceSeconds(61);

        assertFalse(service.isUsableForIssuance(state, null));
    }

    @Test
    public void isUsableForIssuance_pastMaxAgeIsRejectedEvenBeforeExpiresAt() {
        KeyAttestationState state = seed("affirming", 0, 3600);
        f.clock.advanceSeconds(301);

        assertFalse(service.isUsableForIssuance(state, null));
    }

    @Test
    public void isUsableForIssuance_clientMaxAgeCanOnlyLowerTheBound() {
        KeyAttestationState state = seed("affirming", 0, 3600);
        f.clock.advanceSeconds(120);

        assertFalse(service.isUsableForIssuance(state, 60));
        assertTrue(service.isUsableForIssuance(state, 10_000));
    }

    @Test
    public void isUsableForIssuance_consumedStateRejectedOnlyInFreshPerIssuanceMode() {
        seed("affirming", 0, 900);
        service.compareAndConsume(CLIENT, JKT, 0L, "jti");
        KeyAttestationState consumed = service.getKeyState(CLIENT, JKT);

        assertTrue(service.isUsableForIssuance(consumed, null));
        f.appConfiguration.setAttestationRequireFreshPerIssuance(true);
        assertFalse(service.isUsableForIssuance(consumed, null));
    }

    @Test
    public void rejectionCommittedBeforeIssuanceCommit_failsTheIssuance() {
        seed("affirming", 1, 900);
        long readRevision = service.getKeyState(CLIENT, JKT).getRevision();

        f.store.inTransaction(() -> service.overwriteIfNewer(assessment("contraindicated", 2)));

        assertFalse(service.stillCurrent(CLIENT, JKT, readRevision));
        assertFalse(service.compareAndConsume(CLIENT, JKT, readRevision, "jti"));
    }

    @Test
    public void issuanceCommittedFirst_rejectionStillLandsOnNextRevision() {
        seed("affirming", 1, 900);
        long readRevision = service.getKeyState(CLIENT, JKT).getRevision();
        assertTrue(service.compareAndConsume(CLIENT, JKT, readRevision, "jti"));

        assertTrue(f.store.inTransaction(() -> service.overwriteIfNewer(assessment("contraindicated", 2))));

        KeyAttestationState state = service.getKeyState(CLIENT, JKT);
        assertEquals(state.getStatus(), "contraindicated");
        assertEquals(state.getRevision().longValue(), readRevision + 2);
    }

    @Test
    public void stillCurrent_isAReadCheckThatAllowsPluralInFlightIssuance() {
        seed("affirming", 1, 900);
        long revision = service.getKeyState(CLIENT, JKT).getRevision();

        assertTrue(service.stillCurrent(CLIENT, JKT, revision));
        assertTrue(service.stillCurrent(CLIENT, JKT, revision));
    }

    @Test
    public void compareAndConsume_concurrentIssuances_exactlyOneWins() throws Exception {
        seed("affirming", 1, 900);
        long revision = service.getKeyState(CLIENT, JKT).getRevision();
        int threads = 8;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        try {
            List<Future<Boolean>> results = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                String jti = "jti-" + i;
                Callable<Boolean> task = () -> {
                    start.await(5, TimeUnit.SECONDS);
                    return service.compareAndConsume(CLIENT, JKT, revision, jti);
                };
                results.add(executor.submit(task));
            }
            start.countDown();

            int winners = 0;
            for (Future<Boolean> result : results) {
                if (result.get(10, TimeUnit.SECONDS)) {
                    winners++;
                }
            }
            assertEquals(winners, 1);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void compareAndConsume_alreadyConsumed_fails() {
        seed("affirming", 1, 900);
        assertTrue(service.compareAndConsume(CLIENT, JKT, 0L, "jti-1"));

        assertFalse(service.compareAndConsume(CLIENT, JKT, 1L, "jti-2"));
    }

    private KeyAttestationState seed(String status, long generation, long lifetimeSeconds) {
        AttestationAssessment assessment = assessment(status, generation);
        assessment.getAttributes().setExpiresAt(f.clock.millis() + lifetimeSeconds * 1000L);
        service.initialize(CLIENT, JKT, assessment);
        return service.getKeyState(CLIENT, JKT);
    }

    private AttestationAssessment assessment(String status, long generation) {
        AttestationAssessment assessment = new AttestationAssessment();
        assessment.setId("att_" + status + "_" + generation);
        assessment.setClientId(CLIENT);
        assessment.setJkt(JKT);
        assessment.setStatus(status);
        assessment.setAppraisedAt(new Date(f.clock.millis()));
        assessment.getAttributes().setAppraisalGeneration(generation);
        assessment.getAttributes().setExpiresAt(f.clock.millis() + 900_000L);
        return assessment;
    }
}
