/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.attestation;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotEquals;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;
import static org.testng.Assert.expectThrows;
import static org.testng.Assert.fail;

import java.security.KeyPair;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;

import org.json.JSONObject;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import io.jans.as.common.model.registration.Client;
import io.jans.as.model.attestation.AttestationErrorResponseType;
import io.jans.as.model.attestation.AttestationReason;
import io.jans.as.model.attestation.AttestationStatus;
import io.jans.as.model.attestation.ChallengeState;
import io.jans.as.model.exception.InvalidJwtException;
import io.jans.as.persistence.model.attestation.AttestationAssessment;
import io.jans.as.persistence.model.attestation.AttestationChallenge;
import io.jans.as.persistence.model.attestation.KeyAttestationState;
import io.jans.as.persistence.model.attestation.KeyGeneration;
import io.jans.as.server.auth.DpopService;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;

public class AttestationServiceTest {

    private static final String CLIENT_ID = "agent-client-1";
    private static final String DPOP = "dpop-proof";

    private AttestationTestFixture f;
    private KeyPair agentKey;
    private String jkt;

    @BeforeMethod
    public void setUp() throws Exception {
        f = new AttestationTestFixture();
        agentKey = TpmTestSupport.ecKeyPair();
        jkt = TpmTestSupport.jkt(agentKey.getPublic());

        Client client = new Client();
        client.setClientId(CLIENT_ID);
        when(f.clientService.getClient(CLIENT_ID)).thenReturn(client);
        when(f.clientKeyResolver.thumbprints(any())).thenReturn(new HashSet<>(Collections.singletonList(jkt)));
        when(f.dpopService.validateDpopForRequest(eq(DPOP), eq("POST"), anyString())).thenReturn(jkt);
    }

    @Test
    public void createChallenge_preEnrollment_persistsPendingKeyBoundChallenge() {
        JSONObject response = f.service.createChallenge(f.challengeRequest(agentKey.getPublic(), null), null);

        String challengeId = response.getString("challenge_id");
        AttestationChallenge challenge = f.challenge(challengeId);
        assertEquals(challenge.getState(), ChallengeState.PENDING.getValue());
        assertEquals(challenge.getJkt(), jkt);
        assertNull(challenge.getClientId());
        assertEquals(challenge.getAttributes().getPurpose(), "enroll");
        assertEquals(response.getString("nonce"), challenge.getAttributes().getNonce());
        assertTrue(AttestationUtil.decodeBase64(response.getString("nonce")).length >= 16);
        assertEquals(response.getLong("expires_in"), 300L);
        assertEquals(response.getJSONArray("evidence_formats_supported").length(), 3);
    }

    @Test
    public void createChallenge_nonceIsUniquePerChallenge() {
        JSONObject first = f.service.createChallenge(f.challengeRequest(agentKey.getPublic(), null), null);
        JSONObject second = f.service.createChallenge(f.challengeRequest(agentKey.getPublic(), null), null);

        assertNotEquals(first.getString("nonce"), second.getString("nonce"));
        assertNotEquals(first.getString("challenge_id"), second.getString("challenge_id"));
    }

    @Test
    public void createChallenge_appraisalGenerationIsStrictlyMonotonicPerKey() {
        String a = f.service.createChallenge(f.challengeRequest(agentKey.getPublic(), null), null).getString("challenge_id");
        String b = f.service.createChallenge(f.challengeRequest(agentKey.getPublic(), null), null).getString("challenge_id");

        assertTrue(f.challenge(b).getAttributes().getAppraisalGeneration() > f.challenge(a).getAttributes().getAppraisalGeneration());
    }

    @Test
    public void createChallenge_withClient_defaultsToIssuePurpose() {
        JSONObject response = f.service.createChallenge(f.challengeRequest(agentKey.getPublic(), CLIENT_ID), null);

        AttestationChallenge challenge = f.challenge(response.getString("challenge_id"));
        assertEquals(challenge.getClientId(), CLIENT_ID);
        assertEquals(challenge.getAttributes().getPurpose(), "issue");
    }

    @Test
    public void createChallenge_acceptsThumbprintString() {
        JSONObject response = f.service.createChallenge(new JSONObject().put("attested_key", jkt), null);

        assertEquals(f.challenge(response.getString("challenge_id")).getJkt(), jkt);
    }

    @Test
    public void createChallenge_keyNotRegisteredForClient_isRejected() {
        when(f.clientKeyResolver.thumbprints(any())).thenReturn(Collections.emptySet());

        AttestationException e = expectThrows(AttestationException.class,
                () -> f.service.createChallenge(f.challengeRequest(agentKey.getPublic(), CLIENT_ID), null));

        assertEquals(e.getType(), AttestationErrorResponseType.KEY_NOT_REGISTERED);
    }

    @Test
    public void createChallenge_unknownClient_isInvalidClient() {
        AttestationException e = expectThrows(AttestationException.class,
                () -> f.service.createChallenge(f.challengeRequest(agentKey.getPublic(), "nobody"), null));

        assertEquals(e.getType(), AttestationErrorResponseType.INVALID_CLIENT);
    }

    @Test
    public void createChallenge_invalidPurpose_isInvalidRequest() {
        AttestationException e = expectThrows(AttestationException.class,
                () -> f.service.createChallenge(f.challengeRequest(agentKey.getPublic(), null).put("purpose", "admin"), null));

        assertEquals(e.getType(), AttestationErrorResponseType.INVALID_REQUEST);
    }

    @Test
    public void createChallenge_privateJwk_isInvalidRequest() throws Exception {
        JSONObject privateJwk = new JSONObject(f.attester.getKey().toJSONObject());

        AttestationException e = expectThrows(AttestationException.class,
                () -> f.service.createChallenge(new JSONObject().put("attested_key", privateJwk), null));

        assertEquals(e.getType(), AttestationErrorResponseType.INVALID_REQUEST);
    }

    @Test
    public void createChallenge_scriptRefuses_isInvalidRequestAndStoresNothing() {
        when(f.externalAttestationService.executeCreateChallenge(any(), any())).thenReturn(false);

        expectThrows(AttestationException.class, () -> f.service.createChallenge(f.challengeRequest(agentKey.getPublic(), null), null));

        assertEquals(f.db.size(), 0);
        assertNull(f.db.get(f.store.keyGenerationDn(jkt), KeyGeneration.class));
    }

    @Test
    public void attest_eatWithMatchingNonceAndKey_isAffirmingAndCompletesChallenge() {
        JSONObject challenge = newChallenge(null);

        AttestationOutcome outcome = attest(challenge, null, null);

        assertEquals(outcome.getStatus(), 200);
        JSONObject body = outcome.getBody();
        assertEquals(body.getString("status"), "affirming");
        assertEquals(body.getString("attested_jkt"), jkt);
        assertEquals(body.getString("key_binding_strength"), "measured_guest");
        assertFalse(body.getBoolean("key_binding_strength_provisional"));
        assertEquals(body.getString("platform"), "software-only");
        assertTrue(body.getString("attestation_id").startsWith("att_"));
        assertEquals(body.getLong("expires_at") - body.getLong("appraised_at"), 900L);
        assertEquals(f.challengeState(challenge.getString("challenge_id")), ChallengeState.COMPLETED);

        AttestationAssessment assessment = f.assessments().get(0);
        assertFalse(assessment.getAttributes().isSupersedesEligible());
        assertEquals(assessment.getAttributes().getChallengeId(), challenge.getString("challenge_id"));
        assertNotNull(assessment.getAttributes().getEvidenceDigest());
        assertNull(assessment.getAttributes().getEvidence());
    }

    @Test
    public void attest_secondSubmissionOfSameChallenge_isChallengeUsedWithFreshChallenge() {
        JSONObject challenge = newChallenge(null);
        attest(challenge, null, null);

        AttestationException e = expectThrows(AttestationException.class, () -> attest(challenge, null, null));

        assertEquals(e.getType(), AttestationErrorResponseType.INVALID_CHALLENGE);
        assertEquals(e.getReason(), AttestationReason.CHALLENGE_USED);
        assertNotNull(e.getFreshChallenge());
        assertEquals(e.getFreshChallenge().getJkt(), jkt);
        assertEquals(f.assessments().size(), 1);
    }

    @Test
    public void attest_unknownChallenge_isChallengeUnknownWithFreshChallenge() {
        AttestationException e = expectThrows(AttestationException.class,
                () -> f.service.attest(f.attestRequest("does-not-exist", "x.y.z", agentKey.getPublic(), null), null, null));

        assertEquals(e.getReason(), AttestationReason.CHALLENGE_UNKNOWN);
        assertNotNull(e.getFreshChallenge());
    }

    @Test
    public void attest_unknownChallengeForRegisteredClientKey_offersFreshIssueChallenge() {
        AttestationException e = expectThrows(AttestationException.class,
                () -> f.service.attest(f.attestRequest("does-not-exist", "x.y.z", agentKey.getPublic(), CLIENT_ID), null, null));

        AttestationChallenge fresh = e.getFreshChallenge();
        assertEquals(fresh.getClientId(), CLIENT_ID);
        assertEquals(fresh.getAttributes().getPurpose(), "issue");
        assertNotNull(f.challenge(fresh.getId()));
    }

    @Test
    public void attest_unknownChallengeRefusedByScript_offersNoChallengeAndStoresNothing() {
        when(f.externalAttestationService.executeCreateChallenge(any(), any())).thenReturn(false);

        AttestationException e = expectThrows(AttestationException.class,
                () -> f.service.attest(f.attestRequest("does-not-exist", "x.y.z", agentKey.getPublic(), null), null, null));

        assertEquals(e.getReason(), AttestationReason.CHALLENGE_UNKNOWN);
        assertNull(e.getFreshChallenge());
        assertEquals(f.db.size(), 0);
    }

    @Test
    public void attest_unknownChallengeForUnknownClient_offersNoChallengeAndStoresNothing() {
        AttestationException e = expectThrows(AttestationException.class,
                () -> f.service.attest(f.attestRequest("does-not-exist", "x.y.z", agentKey.getPublic(), "other-client"), null, null));

        assertNull(e.getFreshChallenge());
        assertEquals(f.db.size(), 0);
    }

    @Test
    public void attest_unknownChallengeForUnregisteredKey_offersNoChallengeAndStoresNothing() {
        when(f.clientKeyResolver.thumbprints(any())).thenReturn(Collections.emptySet());

        AttestationException e = expectThrows(AttestationException.class,
                () -> f.service.attest(f.attestRequest("does-not-exist", "x.y.z", agentKey.getPublic(), CLIENT_ID), null, null));

        assertNull(e.getFreshChallenge());
        assertEquals(f.db.size(), 0);
    }

    @Test
    public void attest_expiredChallenge_isChallengeExpiredAndStoresNoVerdict() {
        JSONObject challenge = newChallenge(null);
        f.clock.advanceSeconds(301);

        AttestationException e = expectThrows(AttestationException.class, () -> attest(challenge, null, null));

        assertEquals(e.getReason(), AttestationReason.CHALLENGE_EXPIRED);
        assertNotNull(e.getFreshChallenge());
        assertTrue(f.assessments().isEmpty());
    }

    @Test
    public void attest_challengeBeingProcessedElsewhere_isInProgressWithoutFreshChallenge() {
        JSONObject challenge = newChallenge(null);
        assertTrue(f.challengeService.claim(challenge.getString("challenge_id")).isClaimed());

        AttestationException e = expectThrows(AttestationException.class, () -> attest(challenge, null, null));

        assertEquals(e.getReason(), AttestationReason.CHALLENGE_IN_PROGRESS);
        assertNull(e.getFreshChallenge());
    }

    @Test
    public void attest_unsupportedFormat_isRejectedBeforeClaimingChallenge() {
        JSONObject challenge = newChallenge(null);
        JSONObject request = f.attestRequest(challenge.getString("challenge_id"), "x", agentKey.getPublic(), null)
                .put("evidence_format", "unknown+json");

        AttestationException e = expectThrows(AttestationException.class, () -> f.service.attest(request, null, null));

        assertEquals(e.getType(), AttestationErrorResponseType.UNSUPPORTED_EVIDENCE_FORMAT);
        assertEquals(f.challengeState(challenge.getString("challenge_id")), ChallengeState.PENDING);
    }

    @Test
    public void attest_noScriptForFormat_isUnsupportedFormat() {
        when(f.externalAttestationService.findScriptForFormat(anyString())).thenReturn(null);
        JSONObject challenge = newChallenge(null);

        AttestationException e = expectThrows(AttestationException.class, () -> attest(challenge, null, null));

        assertEquals(e.getType(), AttestationErrorResponseType.UNSUPPORTED_EVIDENCE_FORMAT);
    }

    @Test
    public void attest_clientIdDifferentFromChallenge_isInvalidRequestAndReleasesChallenge() {
        JSONObject challenge = newChallenge(null);

        AttestationException e = expectThrows(AttestationException.class, () -> attest(challenge, CLIENT_ID, null));

        assertEquals(e.getType(), AttestationErrorResponseType.INVALID_REQUEST);
        assertEquals(f.challengeState(challenge.getString("challenge_id")), ChallengeState.PENDING);
    }

    @Test
    public void attest_attestedKeyDifferentFromChallengeKey_isKeyMismatchLoggedAgainstThatKey() {
        JSONObject challenge = newChallenge(CLIENT_ID);
        f.seedKeyState(CLIENT_ID, jkt, "affirming", 0);
        KeyPair otherKey = TpmTestSupport.ecKeyPair();
        String otherJkt = TpmTestSupport.jkt(otherKey.getPublic());
        JSONObject request = f.attestRequest(challenge.getString("challenge_id"), f.eat(challenge.getString("nonce"), otherKey.getPublic()),
                otherKey.getPublic(), CLIENT_ID);

        AttestationOutcome outcome = f.service.attest(request, DPOP, null);

        assertEquals(outcome.getBody().getString("status"), "contraindicated");
        assertTrue(outcome.getBody().getJSONArray("reasons").toList().contains(AttestationReason.KEY_MISMATCH));
        assertEquals(outcome.getAssessment().getJkt(), otherJkt);
        assertFalse(outcome.isStateUpdated());
        assertEquals(f.keyState(CLIENT_ID, jkt).getStatus(), "affirming");
    }

    @Test
    public void attest_evidenceWithOtherNonce_isContraindicatedEvenWhenScriptSaysAffirming() {
        JSONObject challenge = newChallenge(null);
        String evidence = f.eat("some-other-nonce", agentKey.getPublic());

        AttestationOutcome outcome = f.service.attest(f.attestRequest(challenge.getString("challenge_id"), evidence, agentKey.getPublic(), null), null, null);

        assertEquals(outcome.getBody().getString("status"), "contraindicated");
        assertTrue(outcome.getBody().getJSONArray("reasons").toList().contains(AttestationReason.NONCE_MISMATCH));
        assertEquals(f.challengeState(challenge.getString("challenge_id")), ChallengeState.COMPLETED);
    }

    @Test
    public void attest_evidenceSignedByUntrustedAttester_isUntrustedVerifier() {
        JSONObject challenge = newChallenge(null);
        TestJwtSigner rogue = new TestJwtSigner("attester-1");
        String evidence = rogue.sign(new JSONObject(new String(java.util.Base64.getUrlDecoder()
                .decode(f.eat(challenge.getString("nonce"), agentKey.getPublic()).split("\\.")[1]))));

        AttestationOutcome outcome = f.service.attest(f.attestRequest(challenge.getString("challenge_id"), evidence, agentKey.getPublic(), null), null, null);

        assertEquals(outcome.getBody().getString("status"), "contraindicated");
        assertTrue(outcome.getBody().getJSONArray("reasons").toList().contains(AttestationReason.UNTRUSTED_VERIFIER));
    }

    @Test
    public void attest_scriptCanLowerButNotRaiseTheVerdict() {
        f.onVerifyEvidence(context -> {
            context.getResult().setStatus("warning");
            context.getResult().addReason(AttestationReason.MEASUREMENT_POLICY_NOT_CONFIGURED);
        });

        AttestationOutcome outcome = attest(newChallenge(null), null, null);

        assertEquals(outcome.getBody().getString("status"), "warning");
        assertTrue(outcome.getBody().getJSONArray("reasons").toList().contains(AttestationReason.MEASUREMENT_POLICY_NOT_CONFIGURED));
    }

    @Test
    public void attest_scriptReturnsFalse_isContraindicatedScriptRejected() {
        f.onVerifyEvidence(context -> {
            throw new AttestationTestFixture.ScriptRejects();
        });

        AttestationOutcome outcome = attest(newChallenge(null), null, null);

        assertEquals(outcome.getBody().getString("status"), "contraindicated");
        assertTrue(outcome.getBody().getJSONArray("reasons").toList().contains(AttestationReason.SCRIPT_REJECTED));
    }

    @Test
    public void attest_scriptWithoutStatus_isNoneNoVerdict() {
        f.onVerifyEvidence(context -> { });

        AttestationOutcome outcome = attest(newChallenge(null), null, null);

        assertEquals(outcome.getStatus(), 503);
        assertTrue(outcome.getBody().getJSONArray("reasons").toList().contains(AttestationReason.NO_VERDICT));
    }

    @Test
    public void attest_verifierUnavailable_is503KeepsChallengeAndRecordsNoneAsEvidence() {
        JSONObject challenge = newChallenge(null);
        f.onVerifyEvidence(context -> {
            throw new VerifierUnavailableException("timeout");
        });

        AttestationOutcome outcome = attest(challenge, null, null);

        assertEquals(outcome.getStatus(), 503);
        assertEquals(outcome.getBody().getString("error"), "verifier_unavailable");
        AttestationChallenge stored = f.challenge(challenge.getString("challenge_id"));
        assertEquals(stored.getState(), ChallengeState.PENDING.getValue());
        assertEquals(stored.getAttributes().getRetryCount(), 1);
        assertEquals(stored.getAttributes().getNonce(), challenge.getString("nonce"));
        assertEquals(f.assessments().get(0).getStatus(), "none");
    }

    @Test
    public void attest_afterOutage_sameEvidenceCanBeResubmitted() {
        JSONObject challenge = newChallenge(null);
        String evidence = f.eat(challenge.getString("nonce"), agentKey.getPublic());
        f.onVerifyEvidence(context -> {
            throw new VerifierUnavailableException("timeout");
        });
        f.service.attest(f.attestRequest(challenge.getString("challenge_id"), evidence, agentKey.getPublic(), null), null, null);
        f.onVerifyEvidence(context -> context.getResult().setStatus("affirming"));

        AttestationOutcome outcome = f.service.attest(f.attestRequest(challenge.getString("challenge_id"), evidence, agentKey.getPublic(), null), null, null);

        assertEquals(outcome.getBody().getString("status"), "affirming");
    }

    @Test
    public void attest_eachOutageAttemptIsDistinctObservation() {
        JSONObject challenge = newChallenge(null);
        f.onVerifyEvidence(context -> {
            throw new VerifierUnavailableException("timeout");
        });

        attest(challenge, null, null);
        attest(challenge, null, null);

        List<AttestationAssessment> assessments = f.assessments();
        assertEquals(assessments.size(), 2);
        assertNotEquals(assessments.get(0).getId(), assessments.get(1).getId());
        assertNotEquals(assessments.get(0).getAttributes().getTraceOperationId(), assessments.get(1).getAttributes().getTraceOperationId());
        assertNotEquals(assessments.get(0).getAttributes().getLeaseEpoch(), assessments.get(1).getAttributes().getLeaseEpoch());
    }

    @Test
    public void attest_outagesBeyondRetryLimit_expireTheChallenge() {
        f.appConfiguration.setAttestationChallengeMaxRetries(2);
        JSONObject challenge = newChallenge(null);
        f.onVerifyEvidence(context -> {
            throw new VerifierUnavailableException("timeout");
        });

        attest(challenge, null, null);
        attest(challenge, null, null);
        attest(challenge, null, null);

        assertEquals(f.challengeState(challenge.getString("challenge_id")), ChallengeState.EXPIRED);
        AttestationException e = expectThrows(AttestationException.class, () -> attest(challenge, null, null));
        assertEquals(e.getReason(), AttestationReason.CHALLENGE_EXPIRED);
    }

    @Test
    public void attest_outageDoesNotTouchKeyState() {
        KeyAttestationState before = f.seedKeyState(CLIENT_ID, jkt, "affirming", 0);
        JSONObject challenge = newChallenge(CLIENT_ID);
        f.onVerifyEvidence(context -> {
            throw new VerifierUnavailableException("timeout");
        });

        attest(challenge, CLIENT_ID, DPOP);

        KeyAttestationState after = f.keyState(CLIENT_ID, jkt);
        assertEquals(after.getRevision(), before.getRevision());
        assertEquals(after.getStatus(), "affirming");
    }

    @Test
    public void attest_eligibleRejectionOverwritesAuthoritativeState() {
        KeyAttestationState before = f.seedKeyState(CLIENT_ID, jkt, "affirming", 0);
        f.onVerifyEvidence(context -> {
            context.getResult().setStatus("contraindicated");
            context.getResult().addReason(AttestationReason.MEASUREMENT_NOT_ALLOWED);
        });

        AttestationOutcome outcome = attest(newChallenge(CLIENT_ID), CLIENT_ID, DPOP);

        assertTrue(outcome.isStateUpdated());
        KeyAttestationState after = f.keyState(CLIENT_ID, jkt);
        assertEquals(after.getStatus(), "contraindicated");
        assertEquals(after.getRevision().longValue(), before.getRevision() + 1);
        assertEquals(after.getAttributes().getAssessmentId(), outcome.getAssessment().getId());
        assertTrue(outcome.getAssessment().getAttributes().isSupersedesEligible());
    }

    @Test
    public void attest_rejectionWithoutProofOfPossession_isEvidenceOnlyAndCannotDenyService() {
        f.seedKeyState(CLIENT_ID, jkt, "affirming", 0);
        f.onVerifyEvidence(context -> context.getResult().setStatus("contraindicated"));

        AttestationOutcome outcome = attest(newChallenge(CLIENT_ID), CLIENT_ID, null);

        assertEquals(outcome.getBody().getString("status"), "contraindicated");
        assertFalse(outcome.getAssessment().getAttributes().isSupersedesEligible());
        assertFalse(outcome.isStateUpdated());
        assertEquals(f.keyState(CLIENT_ID, jkt).getStatus(), "affirming");
    }

    @Test
    public void attest_invalidDpopProof_isNotSupersedesEligible() throws Exception {
        f.seedKeyState(CLIENT_ID, jkt, "affirming", 0);
        when(f.dpopService.validateDpopForRequest(eq("bad"), eq("POST"), anyString())).thenThrow(new InvalidJwtException("replayed jti"));
        f.onVerifyEvidence(context -> context.getResult().setStatus("contraindicated"));

        AttestationOutcome outcome = attest(newChallenge(CLIENT_ID), CLIENT_ID, "bad");

        assertFalse(outcome.getAssessment().getAttributes().isSupersedesEligible());
        assertEquals(f.keyState(CLIENT_ID, jkt).getStatus(), "affirming");
    }

    @Test
    public void attest_dpopProofOverAnotherKey_isNotSupersedesEligible() throws Exception {
        f.seedKeyState(CLIENT_ID, jkt, "affirming", 0);
        when(f.dpopService.validateDpopForRequest(eq("other"), eq("POST"), anyString())).thenReturn("some-other-jkt");
        f.onVerifyEvidence(context -> context.getResult().setStatus("contraindicated"));

        AttestationOutcome outcome = attest(newChallenge(CLIENT_ID), CLIENT_ID, "other");

        assertFalse(outcome.getAssessment().getAttributes().isSupersedesEligible());
    }

    @Test
    public void attest_dpopProofIsValidatedForPostToTheAttestationEndpoint() throws Exception {
        f.seedKeyState(CLIENT_ID, jkt, "affirming", 0);

        attest(newChallenge(CLIENT_ID), CLIENT_ID, DPOP);

        org.mockito.Mockito.verify(f.dpopService).validateDpopForRequest(DPOP, "POST", "https://op.example.org/jans-auth/restv1/attestation");
    }

    @Test
    public void attest_olderAffirmingCannotOverwriteNewerRejection() {
        JSONObject olderChallenge = newChallenge(CLIENT_ID);
        JSONObject newerChallenge = newChallenge(CLIENT_ID);
        long newerGeneration = f.challenge(newerChallenge.getString("challenge_id")).getAttributes().getAppraisalGeneration();
        f.seedKeyState(CLIENT_ID, jkt, "affirming", 0);

        f.onVerifyEvidence(context -> context.getResult().setStatus("contraindicated"));
        attest(newerChallenge, CLIENT_ID, DPOP);
        f.onVerifyEvidence(context -> context.getResult().setStatus("affirming"));
        AttestationOutcome stale = attest(olderChallenge, CLIENT_ID, DPOP);

        assertEquals(stale.getBody().getString("status"), "affirming");
        assertFalse(stale.isStateUpdated());
        KeyAttestationState state = f.keyState(CLIENT_ID, jkt);
        assertEquals(state.getStatus(), "contraindicated");
        assertEquals(state.getAttributes().getAppraisalGeneration(), newerGeneration);
    }

    @Test
    public void attest_newerAffirmingOverwritesOlderRejection() {
        f.seedKeyState(CLIENT_ID, jkt, "contraindicated", 0);

        AttestationOutcome outcome = attest(newChallenge(CLIENT_ID), CLIENT_ID, DPOP);

        assertTrue(outcome.isStateUpdated());
        assertEquals(f.keyState(CLIENT_ID, jkt).getStatus(), "affirming");
    }

    @Test
    public void attest_withoutEnrolledState_doesNotCreateState() {
        AttestationOutcome outcome = attest(newChallenge(CLIENT_ID), CLIENT_ID, DPOP);

        assertFalse(outcome.isStateUpdated());
        assertNull(f.keyState(CLIENT_ID, jkt));
    }

    @Test
    public void attest_workerFencedAfterLeaseRepairAndReclaim_commitsNothing() {
        JSONObject challenge = newChallenge(null);
        String challengeId = challenge.getString("challenge_id");
        f.onVerifyEvidence(context -> {
            f.clock.advanceSeconds(31);
            assertEquals(f.challengeService.repairExpiredLeases(), 1);
            assertTrue(f.challengeService.claim(challengeId).isClaimed());
            context.getResult().setStatus("affirming");
        });

        AttestationException e = expectThrows(AttestationException.class, () -> attest(challenge, null, null));

        assertEquals(e.getReason(), AttestationReason.CHALLENGE_IN_PROGRESS);
        assertTrue(f.assessments().isEmpty());
        assertEquals(f.challengeState(challengeId), ChallengeState.PROCESSING);
    }

    @Test
    public void attest_workerWithOwnExpiredLease_abortsEvenBeforeRepair() {
        JSONObject challenge = newChallenge(null);
        f.onVerifyEvidence(context -> {
            f.clock.advanceSeconds(31);
            context.getResult().setStatus("affirming");
        });

        AttestationException e = expectThrows(AttestationException.class, () -> attest(challenge, null, null));

        assertEquals(e.getReason(), AttestationReason.CHALLENGE_IN_PROGRESS);
        assertTrue(f.assessments().isEmpty());
    }

    @Test
    public void attest_challengeExpiringDuringVerifierCall_commitsNoVerdict() {
        f.appConfiguration.setAttestationProcessingLeaseSeconds(600);
        JSONObject challenge = newChallenge(null);
        f.onVerifyEvidence(context -> {
            f.clock.advanceSeconds(301);
            context.getResult().setStatus("affirming");
        });

        AttestationException e = expectThrows(AttestationException.class, () -> attest(challenge, null, null));

        assertEquals(e.getReason(), AttestationReason.CHALLENGE_EXPIRED);
        assertNotNull(e.getFreshChallenge());
        assertTrue(f.assessments().isEmpty());
    }

    @Test
    public void attest_failureInsideAppraisalTransaction_rollsBackEveryWrite() {
        KeyAttestationState before = f.seedKeyState(CLIENT_ID, jkt, "affirming", 0);
        JSONObject challenge = newChallenge(CLIENT_ID);
        f.onVerifyEvidence(context -> context.getResult().setStatus("contraindicated"));
        f.db.setWriteHook((operation, entry) -> {
            if ("update".equals(operation) && entry instanceof AttestationChallenge
                    && ChallengeState.COMPLETED.getValue().equals(((AttestationChallenge) entry).getState())) {
                throw new IllegalStateException("crash before commit");
            }
        });

        expectThrows(IllegalStateException.class, () -> attest(challenge, CLIENT_ID, DPOP));

        assertTrue(f.assessments().isEmpty());
        KeyAttestationState after = f.keyState(CLIENT_ID, jkt);
        assertEquals(after.getStatus(), "affirming");
        assertEquals(after.getRevision(), before.getRevision());
        assertEquals(f.challengeState(challenge.getString("challenge_id")), ChallengeState.PROCESSING);
    }

    @Test
    public void attest_afterCrashBeforeCommit_freshSubmissionSucceedsUnderNewLeaseEpoch() {
        JSONObject challenge = newChallenge(null);
        String challengeId = challenge.getString("challenge_id");
        f.db.setWriteHook((operation, entry) -> {
            if ("persist".equals(operation) && entry instanceof AttestationAssessment) {
                throw new IllegalStateException("crash");
            }
        });
        expectThrows(IllegalStateException.class, () -> attest(challenge, null, null));
        f.db.setWriteHook((operation, entry) -> { });
        f.clock.advanceSeconds(31);
        f.challengeService.repairExpiredLeases();

        AttestationOutcome outcome = attest(challenge, null, null);

        assertEquals(outcome.getBody().getString("status"), "affirming");
        assertEquals(outcome.getAssessment().getAttributes().getLeaseEpoch().longValue(), 2L);
        assertEquals(f.challengeState(challengeId), ChallengeState.COMPLETED);
    }

    @Test
    public void attest_evidenceSinkRecordIdIsStoredAndReturned() {
        f.evidenceSink = (operationId, assessment) -> "rec_" + operationId;

        AttestationOutcome outcome = attest(newChallenge(null), null, null);

        String recordId = outcome.getBody().getString("trace_record_id");
        assertEquals(recordId, "rec_" + outcome.getAssessment().getAttributes().getTraceOperationId());
        assertEquals(f.assessments().get(0).getAttributes().getTraceRecordId(), recordId);
    }

    @Test
    public void attest_evidenceSinkFailure_rollsBackAppraisal() {
        f.evidenceSink = (operationId, assessment) -> {
            throw new IllegalStateException("outbox full");
        };
        JSONObject challenge = newChallenge(null);

        expectThrows(IllegalStateException.class, () -> attest(challenge, null, null));

        assertTrue(f.assessments().isEmpty());
    }

    @Test
    public void attest_scriptCanOnlyShortenAssessmentLifetime() {
        f.onVerifyEvidence(context -> {
            context.getResult().setStatus("affirming");
            context.getResult().setLifetimeSeconds(120);
        });
        JSONObject shortened = attest(newChallenge(null), null, null).getBody();

        f.onVerifyEvidence(context -> {
            context.getResult().setStatus("affirming");
            context.getResult().setLifetimeSeconds(99_999);
        });
        JSONObject capped = attest(newChallenge(null), null, null).getBody();

        assertEquals(shortened.getLong("expires_at") - shortened.getLong("appraised_at"), 120L);
        assertEquals(capped.getLong("expires_at") - capped.getLong("appraised_at"), 900L);
    }

    @Test
    public void attest_storesRawEvidenceOnlyWhenConfigured() {
        f.appConfiguration.setAttestationStoreEvidence(true);

        attest(newChallenge(null), null, null);

        assertNotNull(f.assessments().get(0).getAttributes().getEvidence());
    }

    @Test
    public void attest_profileNotCoveringFormat_isUntrustedVerifier() {
        f.appConfiguration.getAttestationVerifierProfiles().get(0).setEvidenceFormats(Collections.singletonList("tpm2-quote+json"));

        AttestationOutcome outcome = attest(newChallenge(null), null, null);

        assertEquals(outcome.getBody().getString("status"), "contraindicated");
        assertTrue(outcome.getBody().getJSONArray("reasons").toList().contains(AttestationReason.UNTRUSTED_VERIFIER));
    }

    @Test
    public void attest_scriptNamingUnknownProfile_isUntrustedVerifier() {
        f.scriptAttributes.put("verifier_kind", new io.jans.model.SimpleCustomProperty("verifier_kind", "nope"));

        AttestationOutcome outcome = attest(newChallenge(null), null, null);

        assertTrue(outcome.getBody().getJSONArray("reasons").toList().contains(AttestationReason.UNTRUSTED_VERIFIER));
    }

    @Test
    public void attest_simulatedAzure_isAffirmingCertifiedWithVerifierResultDigest() {
        MaaSimulator maa = new MaaSimulator();
        configureAzure(maa);
        KeyPair[] appKey = new KeyPair[1];
        f.onVerifyEvidence(context -> azureScript(context));
        JSONObject challenge = newAzureChallenge(maa, appKey);
        MaaSimulator.Scenario scenario = maa.scenario(AttestationUtil.decodeBase64(challenge.getString("nonce")));
        scenario.appKey = appKey[0];
        when(f.verifierHttpClient.post(eq(MaaSimulator.VERIFIER_ENDPOINT), anyString(), any(), anyInt()))
                .thenReturn(new VerifierHttpClient.VerifierResponse(200, new JSONObject().put("token", scenario.resultJwt()).toString()));

        AttestationOutcome outcome = f.service.attest(azureRequest(challenge, scenario), null, null);

        JSONObject body = outcome.getBody();
        assertEquals(body.getString("status"), "affirming", body.toString());
        assertEquals(body.getString("key_binding_strength"), "certified");
        assertTrue(body.getBoolean("key_binding_strength_provisional"));
        assertEquals(body.getString("platform"), "azure-cvm-sev-snp");
        assertEquals(body.getString("measurement"), MaaSimulator.MEASUREMENT);
        assertTrue(body.getString("verifier_result_digest").startsWith("sha256:"));
        assertFalse(body.has("verifier_result"));
        assertTrue(outcome.getAssessment().getAttributes().getKeyCertified());
        assertTrue(outcome.getAssessment().getAttributes().getKeyBindingStrengthProvisional());
        assertNotNull(outcome.getAssessment().getAttributes().getVerifierResultJwt());
    }

    @Test
    public void attest_simulatedAzureWithEchoEnabled_returnsVerifierResult() {
        MaaSimulator maa = new MaaSimulator();
        configureAzure(maa);
        f.appConfiguration.setAttestationEchoVerifierResult(true);
        KeyPair[] appKey = new KeyPair[1];
        f.onVerifyEvidence(context -> azureScript(context));
        JSONObject challenge = newAzureChallenge(maa, appKey);
        MaaSimulator.Scenario scenario = maa.scenario(AttestationUtil.decodeBase64(challenge.getString("nonce")));
        scenario.appKey = appKey[0];
        when(f.verifierHttpClient.post(anyString(), anyString(), any(), anyInt()))
                .thenReturn(new VerifierHttpClient.VerifierResponse(200, new JSONObject().put("token", scenario.resultJwt()).toString()));

        JSONObject body = f.service.attest(azureRequest(challenge, scenario), null, null).getBody();

        assertTrue(body.has("verifier_result"));
    }

    @Test
    public void attest_simulatedAzureWithoutAkBindingMethod_isBindingUnestablished() {
        MaaSimulator maa = new MaaSimulator();
        configureAzure(maa);
        f.appConfiguration.getAttestationVerifierProfiles().get(1).setAkBindingMethods(Collections.emptyList());
        KeyPair[] appKey = new KeyPair[1];
        f.onVerifyEvidence(context -> azureScript(context));
        JSONObject challenge = newAzureChallenge(maa, appKey);
        MaaSimulator.Scenario scenario = maa.scenario(AttestationUtil.decodeBase64(challenge.getString("nonce")));
        scenario.appKey = appKey[0];
        when(f.verifierHttpClient.post(anyString(), anyString(), any(), anyInt()))
                .thenReturn(new VerifierHttpClient.VerifierResponse(200, new JSONObject().put("token", scenario.resultJwt()).toString()));

        JSONObject body = f.service.attest(azureRequest(challenge, scenario), null, null).getBody();

        assertEquals(body.getString("status"), "contraindicated");
        assertEquals(body.getString("key_binding_strength"), "none");
        assertTrue(body.getJSONArray("reasons").toList().contains(AttestationReason.BINDING_UNESTABLISHED));
    }

    @Test
    public void attest_simulatedAzureVerifierUnreachable_is503() {
        MaaSimulator maa = new MaaSimulator();
        configureAzure(maa);
        KeyPair[] appKey = new KeyPair[1];
        f.onVerifyEvidence(context -> azureScript(context));
        JSONObject challenge = newAzureChallenge(maa, appKey);
        MaaSimulator.Scenario scenario = maa.scenario(AttestationUtil.decodeBase64(challenge.getString("nonce")));
        scenario.appKey = appKey[0];
        when(f.verifierHttpClient.post(anyString(), anyString(), any(), anyInt())).thenThrow(new VerifierUnavailableException("connect timeout"));

        AttestationOutcome outcome = f.service.attest(azureRequest(challenge, scenario), null, null);

        assertEquals(outcome.getStatus(), 503);
        assertEquals(f.challengeState(challenge.getString("challenge_id")), ChallengeState.PENDING);
    }

    @Test
    public void isAvailable_reflectsTransactionSupport() {
        assertTrue(f.service.isAvailable());
        f.db.setTransactional(false);
        assertFalse(f.service.isAvailable());
    }

    @Test
    public void keyGeneration_recoversAboveHighestSeenGenerationWhenCounterIsLost() {
        newChallenge(null);
        newChallenge(null);
        String counterDn = f.store.keyGenerationDn(jkt);
        long last = f.db.get(counterDn, KeyGeneration.class).getGeneration();
        removeRow(counterDn);

        long next = f.keyGenerationService.next(jkt);

        assertTrue(next > last, next + " <= " + last);
    }

    @Test
    public void attest_dpopNonceRequired_returnsNonceChallengeAndKeepsChallengePending() throws Exception {
        f.seedKeyState(CLIENT_ID, jkt, "affirming", 0);
        WebApplicationException nonceChallenge = new WebApplicationException(
                Response.status(400).header(DpopService.DPOP_NONCE, "server-nonce").build());
        when(f.dpopService.validateDpopForRequest(eq("no-nonce"), eq("POST"), anyString())).thenThrow(nonceChallenge);
        JSONObject challenge = newChallenge(CLIENT_ID);

        WebApplicationException thrown = expectThrows(WebApplicationException.class, () -> attest(challenge, CLIENT_ID, "no-nonce"));

        assertEquals(thrown.getResponse().getHeaderString(DpopService.DPOP_NONCE), "server-nonce");
        assertEquals(f.challengeState(challenge.getString("challenge_id")), ChallengeState.PENDING);
        assertEquals(f.keyState(CLIENT_ID, jkt).getStatus(), "affirming");

        AttestationOutcome retry = attest(challenge, CLIENT_ID, DPOP);

        assertEquals(retry.getStatus(), 200);
        assertTrue(retry.isStateUpdated());
    }

    @Test
    public void attest_evidenceIsResultWithEvidenceStorageOff_storesDigestButNotTheEvidence() {
        JSONObject challenge = newChallenge(null);
        String evidence = f.eat(challenge.getString("nonce"), agentKey.getPublic());

        AttestationOutcome outcome = f.service.attest(f.attestRequest(challenge.getString("challenge_id"), evidence, agentKey.getPublic(), null), null, null);

        AttestationAssessment stored = f.db.get(outcome.getAssessment().getDn(), AttestationAssessment.class);
        assertEquals(stored.getAttributes().getVerifierResultDigest(), AttestationUtil.sha256Digest(evidence));
        assertNull(stored.getAttributes().getVerifierResultJwt());
        assertNull(stored.getAttributes().getEvidence());
    }

    @Test
    public void attest_evidenceIsResultWithEvidenceStorageOn_storesResultOfTheEvidence() {
        f.appConfiguration.setAttestationStoreEvidence(true);
        JSONObject challenge = newChallenge(null);
        String evidence = f.eat(challenge.getString("nonce"), agentKey.getPublic());

        AttestationOutcome outcome = f.service.attest(f.attestRequest(challenge.getString("challenge_id"), evidence, agentKey.getPublic(), null), null, null);

        assertEquals(outcome.getAssessment().getAttributes().getVerifierResultJwt(), evidence);
    }

    @Test
    public void attest_echoEnabledWithStorageDisabled_returnsVerifierResultWithoutStoringIt() {
        f.appConfiguration.setAttestationEchoVerifierResult(true);
        f.appConfiguration.setAttestationStoreVerifierResult(false);
        JSONObject challenge = newChallenge(null);
        String evidence = f.eat(challenge.getString("nonce"), agentKey.getPublic());

        AttestationOutcome outcome = f.service.attest(f.attestRequest(challenge.getString("challenge_id"), evidence, agentKey.getPublic(), null), null, null);

        assertEquals(outcome.getBody().getString("verifier_result"), evidence);
        assertNull(outcome.getAssessment().getAttributes().getVerifierResultJwt());
        assertNull(f.db.get(outcome.getAssessment().getDn(), AttestationAssessment.class).getAttributes().getVerifierResultJwt());
    }

    private JSONObject newChallenge(String clientId) {
        return f.service.createChallenge(f.challengeRequest(agentKey.getPublic(), clientId), null);
    }

    private AttestationOutcome attest(JSONObject challenge, String clientId, String dpop) {
        String evidence = f.eat(challenge.getString("nonce"), agentKey.getPublic());
        return f.service.attest(f.attestRequest(challenge.getString("challenge_id"), evidence, agentKey.getPublic(), clientId), dpop, null);
    }

    private void configureAzure(MaaSimulator maa) {
        f.appConfiguration.getAttestationVerifierProfiles().add(maa.profile());
        f.scriptAttributes.put("verifier_kind", new io.jans.model.SimpleCustomProperty("verifier_kind", "azure-maa"));
        when(f.jwksService.getJwks(MaaSimulator.JWKS_URI)).thenReturn(maa.verifierSigner.publicJwks());
    }

    private JSONObject newAzureChallenge(MaaSimulator maa, KeyPair[] appKeyHolder) {
        appKeyHolder[0] = TpmTestSupport.ecKeyPair();
        return f.service.createChallenge(f.challengeRequest(appKeyHolder[0].getPublic(), null), null);
    }

    private static JSONObject azureRequest(JSONObject challenge, MaaSimulator.Scenario scenario) {
        return new JSONObject()
                .put("challenge_id", challenge.getString("challenge_id"))
                .put("evidence", scenario.evidence())
                .put("evidence_format", MaaSimulator.FORMAT)
                .put("attested_key", new JSONObject(TpmTestSupport.jwk(scenario.appKey.getPublic()).toJSONObject()));
    }

    /**
     * What the reference script does for {@code verifier_kind=azure-maa}: forward the raw evidence, take the
     * verifier result, hand it to core, apply measurement policy on the verified claims.
     */
    private static void azureScript(io.jans.as.server.service.external.context.AttestationContext context) {
        JSONObject evidence = context.getEvidenceJson();
        VerifierHttpClient.VerifierResponse response = context.callVerifier(MaaSimulator.VERIFIER_ENDPOINT,
                new JSONObject().put("report", evidence.getString("snp_report")).put("runtimeData", evidence.getString("hcl_runtime_data")).toString(),
                context.newHeaders(), 5000);
        context.getResult().setVerifierResultJwt(new JSONObject(response.getBody()).getString("token"));
        if (!context.verifyResult()) {
            context.getResult().setStatus("contraindicated");
            return;
        }
        String measurement = context.getVerifiedResultClaims().getString("x-ms-sevsnpvm-launchmeasurement");
        context.getResult().setMeasurement(measurement);
        context.getResult().setPlatform("azure-cvm-sev-snp");
        context.getResult().setPolicyVersion("azure-policy-1");
        context.getResult().setVerifier(MaaSimulator.ISSUER);
        context.getResult().setStatus(Arrays.asList(MaaSimulator.MEASUREMENT).contains(measurement) ? "affirming" : "contraindicated");
    }

    private void removeRow(String dn) {
        try {
            java.lang.reflect.Field rows = InMemoryEntryManager.class.getDeclaredField("rows");
            rows.setAccessible(true);
            synchronized (f.db) {
                ((java.util.Map<?, ?>) rows.get(f.db)).remove(dn);
            }
        } catch (ReflectiveOperationException e) {
            fail(e.getMessage());
        }
    }
}
