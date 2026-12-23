/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.attestation;

import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

import java.security.KeyPair;
import java.util.Arrays;
import java.util.Collections;

import org.json.JSONObject;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.testng.MockitoTestNGListener;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Listeners;
import org.testng.annotations.Test;

import io.jans.as.model.attestation.AttestationReason;
import io.jans.as.model.attestation.AttestationStatus;
import io.jans.as.model.attestation.KeyBindingStrength;
import io.jans.as.model.configuration.AppConfiguration;
import io.jans.as.model.configuration.AttestationVerifierProfile;

@Listeners(MockitoTestNGListener.class)
public class CoreBindingEvaluatorTest {

    @InjectMocks
    private CoreBindingEvaluator evaluator;

    @Mock
    private AppConfiguration appConfiguration;

    private String nonce;
    private byte[] nonceBytes;

    @BeforeMethod
    public void setUp() {
        nonce = AttestationUtil.randomBase64Url(32);
        nonceBytes = AttestationUtil.decodeBase64(nonce);
        lenient().when(appConfiguration.getAttestationRejectExperimentalProfiles()).thenReturn(false);
    }

    @Test
    public void evaluate_eatWithEchoedNonceAndChallengeKey_isAffirmingMeasuredGuest() {
        KeyPair agentKey = TpmTestSupport.ecKeyPair();
        String jkt = TpmTestSupport.jkt(agentKey.getPublic());

        CoreBindingResult result = evaluator.evaluate(eatProfile(), valid(eatClaims(nonce, agentKey)), null, nonce, jkt);

        assertEquals(result.getStatus(), AttestationStatus.AFFIRMING, result.toString());
        assertEquals(result.getKeyBindingStrength(), KeyBindingStrength.MEASURED_GUEST);
        assertEquals(result.getAttestedJkt(), jkt);
        assertFalse(result.isKeyCertified());
    }

    @Test
    public void evaluate_eatWithOtherNonce_isNonceMismatch() {
        KeyPair agentKey = TpmTestSupport.ecKeyPair();

        CoreBindingResult result = evaluator.evaluate(eatProfile(), valid(eatClaims("other-nonce", agentKey)), null, nonce,
                TpmTestSupport.jkt(agentKey.getPublic()));

        assertContraindicated(result, AttestationReason.NONCE_MISMATCH);
    }

    @Test
    public void evaluate_eatNamingAnotherKey_isKeyMismatchAgainstThatKey() {
        KeyPair agentKey = TpmTestSupport.ecKeyPair();
        KeyPair otherKey = TpmTestSupport.ecKeyPair();

        CoreBindingResult result = evaluator.evaluate(eatProfile(), valid(eatClaims(nonce, otherKey)), null, nonce,
                TpmTestSupport.jkt(agentKey.getPublic()));

        assertContraindicated(result, AttestationReason.KEY_MISMATCH);
        assertEquals(result.getAttestedJkt(), TpmTestSupport.jkt(otherKey.getPublic()));
    }

    @Test
    public void evaluate_eatWithoutAnyFreshness_isNonceMismatch() {
        KeyPair agentKey = TpmTestSupport.ecKeyPair();
        JSONObject claims = eatClaims(nonce, agentKey);
        claims.remove("eat_nonce");

        CoreBindingResult result = evaluator.evaluate(eatProfile(), valid(claims), null, nonce, TpmTestSupport.jkt(agentKey.getPublic()));

        assertContraindicated(result, AttestationReason.NONCE_MISMATCH);
    }

    @Test
    public void evaluate_echoedNonceAsHexOfNonceBytes_isAccepted() {
        KeyPair agentKey = TpmTestSupport.ecKeyPair();
        JSONObject claims = eatClaims(MaaSimulator.hex(nonceBytes), agentKey);

        CoreBindingResult result = evaluator.evaluate(eatProfile(), valid(claims), null, nonce, TpmTestSupport.jkt(agentKey.getPublic()));

        assertEquals(result.getStatus(), AttestationStatus.AFFIRMING);
    }

    @Test
    public void evaluate_simulatedAzureWithCommittedAk_isAffirmingCertifiedAndProvisional() {
        MaaSimulator maa = new MaaSimulator();
        MaaSimulator.Scenario scenario = maa.scenario(nonceBytes);

        CoreBindingResult result = evaluator.evaluate(maa.profile(), valid(scenario.resultClaims()), scenario.evidence(), nonce, scenario.appJkt());

        assertEquals(result.getStatus(), AttestationStatus.AFFIRMING, result.toString());
        assertEquals(result.getKeyBindingStrength(), KeyBindingStrength.CERTIFIED);
        assertTrue(result.isKeyCertified());
        assertTrue(result.isProvisional());
        assertEquals(result.getAttestedJkt(), scenario.appJkt());
    }

    @Test
    public void evaluate_azureProfileWithoutAkBindingMethod_isBindingUnestablishedNotMeasuredGuest() {
        MaaSimulator maa = new MaaSimulator();
        MaaSimulator.Scenario scenario = maa.scenario(nonceBytes);
        AttestationVerifierProfile profile = maa.profile();
        profile.setAkBindingMethods(Collections.emptyList());

        CoreBindingResult result = evaluator.evaluate(profile, valid(scenario.resultClaims()), scenario.evidence(), nonce, scenario.appJkt());

        assertContraindicated(result, AttestationReason.BINDING_UNESTABLISHED);
        assertEquals(result.getKeyBindingStrength(), KeyBindingStrength.NONE);
        assertTrue(result.isKeyCertified());
    }

    @Test
    public void evaluate_azureCertifySignedByHclTransferKey_isBindingUnestablished() {
        MaaSimulator maa = new MaaSimulator();
        MaaSimulator.Scenario scenario = maa.scenario(nonceBytes);
        scenario.certifySigner = maa.transferKey;
        scenario.certifySignerAttributes = TpmTestSupport.DECRYPT_KEY_ATTRIBUTES;

        CoreBindingResult result = evaluator.evaluate(maa.profile(), valid(scenario.resultClaims()), scenario.evidence(), nonce, scenario.appJkt());

        assertContraindicated(result, AttestationReason.BINDING_UNESTABLISHED);
    }

    @Test
    public void evaluate_azureAkNotInRuntimeData_isBindingUnestablished() {
        MaaSimulator maa = new MaaSimulator();
        MaaSimulator.Scenario scenario = maa.scenario(nonceBytes);
        scenario.akInRuntimeData = false;

        CoreBindingResult result = evaluator.evaluate(maa.profile(), valid(scenario.resultClaims()), scenario.evidence(), nonce, scenario.appJkt());

        assertContraindicated(result, AttestationReason.BINDING_UNESTABLISHED);
    }

    @Test
    public void evaluate_azureCertifyOverOtherNonce_isNonceMismatch() {
        MaaSimulator maa = new MaaSimulator();
        MaaSimulator.Scenario scenario = maa.scenario(nonceBytes);
        scenario.certifyExtraData = new byte[32];

        CoreBindingResult result = evaluator.evaluate(maa.profile(), valid(scenario.resultClaims()), scenario.evidence(), nonce, scenario.appJkt());

        assertContraindicated(result, AttestationReason.NONCE_MISMATCH);
    }

    @Test
    public void evaluate_azureCertifiesAnotherKey_isKeyMismatch() {
        MaaSimulator maa = new MaaSimulator();
        MaaSimulator.Scenario scenario = maa.scenario(nonceBytes);
        String challengeJkt = TpmTestSupport.jkt(TpmTestSupport.ecKeyPair().getPublic());

        CoreBindingResult result = evaluator.evaluate(maa.profile(), valid(scenario.resultClaims()), scenario.evidence(), nonce, challengeJkt);

        assertContraindicated(result, AttestationReason.KEY_MISMATCH);
        assertEquals(result.getAttestedJkt(), scenario.appJkt());
    }

    @Test
    public void evaluate_azureExportableAppKey_isKeyNotCertified() {
        MaaSimulator maa = new MaaSimulator();
        MaaSimulator.Scenario scenario = maa.scenario(nonceBytes);
        scenario.appKeyAttributes = TpmTestSupport.APP_KEY_ATTRIBUTES & ~io.jans.as.server.attestation.tpm.TpmConstants.ATTR_FIXED_TPM;

        CoreBindingResult result = evaluator.evaluate(maa.profile(), valid(scenario.resultClaims()), scenario.evidence(), nonce, scenario.appJkt());

        assertContraindicated(result, AttestationReason.KEY_NOT_CERTIFIED);
    }

    @Test
    public void evaluate_azureDebuggableVm_isDebugEnabled() {
        MaaSimulator maa = new MaaSimulator();
        MaaSimulator.Scenario scenario = maa.scenario(nonceBytes);
        scenario.debuggable = true;

        CoreBindingResult result = evaluator.evaluate(maa.profile(), valid(scenario.resultClaims()), scenario.evidence(), nonce, scenario.appJkt());

        assertContraindicated(result, AttestationReason.DEBUG_ENABLED);
    }

    @Test
    public void evaluate_profileDeclaringNone_grantsNoBinding() {
        MaaSimulator maa = new MaaSimulator();
        MaaSimulator.Scenario scenario = maa.scenario(nonceBytes);
        AttestationVerifierProfile profile = maa.profile();
        profile.setKeyBindingStrength("none");

        CoreBindingResult result = evaluator.evaluate(profile, valid(scenario.resultClaims()), scenario.evidence(), nonce, scenario.appJkt());

        assertContraindicated(result, AttestationReason.BINDING_UNESTABLISHED);
        assertEquals(result.getKeyBindingStrength(), KeyBindingStrength.NONE);
    }

    @Test
    public void evaluate_profileDeclaringMeasuredGuest_capsCertified() {
        MaaSimulator maa = new MaaSimulator();
        MaaSimulator.Scenario scenario = maa.scenario(nonceBytes);
        AttestationVerifierProfile profile = maa.profile();
        profile.setKeyBindingStrength("measured_guest");

        CoreBindingResult result = evaluator.evaluate(profile, valid(scenario.resultClaims()), scenario.evidence(), nonce, scenario.appJkt());

        assertEquals(result.getKeyBindingStrength(), KeyBindingStrength.MEASURED_GUEST);
    }

    @Test
    public void evaluate_experimentalProfileRefusedByConfiguration_isContraindicated() {
        when(appConfiguration.getAttestationRejectExperimentalProfiles()).thenReturn(true);
        MaaSimulator maa = new MaaSimulator();
        MaaSimulator.Scenario scenario = maa.scenario(nonceBytes);

        CoreBindingResult result = evaluator.evaluate(maa.profile(), valid(scenario.resultClaims()), scenario.evidence(), nonce, scenario.appJkt());

        assertContraindicated(result, AttestationReason.EXPERIMENTAL_PROFILE_REFUSED);
    }

    @Test
    public void evaluate_validatedProfileWithProvenBinding_isNotProvisional() {
        MaaSimulator maa = new MaaSimulator();
        MaaSimulator.Scenario scenario = maa.scenario(nonceBytes);
        AttestationVerifierProfile profile = maa.profile();
        profile.setMaturity(AttestationVerifierProfile.MATURITY_VALIDATED);
        profile.setKeyBindingStrengthProvisional(false);
        profile.setAkBindingProven(true);

        CoreBindingResult result = evaluator.evaluate(profile, valid(scenario.resultClaims()), scenario.evidence(), nonce, scenario.appJkt());

        assertEquals(result.getStatus(), AttestationStatus.AFFIRMING);
        assertFalse(result.isProvisional());
    }

    @Test
    public void evaluate_measuredGuestReportDataBindingNonceAndKey_isMeasuredGuest() {
        KeyPair agentKey = TpmTestSupport.ecKeyPair();
        String jkt = TpmTestSupport.jkt(agentKey.getPublic());
        JSONObject claims = new JSONObject().put("report_data", MaaSimulator.hex(Arrays.copyOf(CoreBindingEvaluator.measuredGuestReportData(nonceBytes, jkt), 64)));

        CoreBindingResult result = evaluator.evaluate(reportDataProfile(), valid(claims), null, nonce, jkt);

        assertEquals(result.getStatus(), AttestationStatus.AFFIRMING, result.toString());
        assertEquals(result.getKeyBindingStrength(), KeyBindingStrength.MEASURED_GUEST);
    }

    @Test
    public void evaluate_measuredGuestReportDataForOtherKey_isNotAffirming() {
        KeyPair agentKey = TpmTestSupport.ecKeyPair();
        String otherJkt = TpmTestSupport.jkt(TpmTestSupport.ecKeyPair().getPublic());
        JSONObject claims = new JSONObject().put("report_data",
                MaaSimulator.hex(CoreBindingEvaluator.measuredGuestReportData(nonceBytes, otherJkt)));

        CoreBindingResult result = evaluator.evaluate(reportDataProfile(), valid(claims), null, nonce, TpmTestSupport.jkt(agentKey.getPublic()));

        assertEquals(result.getStatus(), AttestationStatus.CONTRAINDICATED);
    }

    @Test
    public void evaluate_invalidVerifierResult_passesReasonThrough() {
        CoreBindingResult result = evaluator.evaluate(eatProfile(), VerifiedResult.invalid(AttestationReason.EVIDENCE_EXPIRED, "expired"),
                null, nonce, "jkt");

        assertContraindicated(result, AttestationReason.EVIDENCE_EXPIRED);
    }

    @Test
    public void evaluate_withoutProfile_isUntrustedVerifier() {
        assertContraindicated(evaluator.evaluate(null, valid(new JSONObject()), null, nonce, "jkt"), AttestationReason.UNTRUSTED_VERIFIER);
    }

    private static AttestationVerifierProfile eatProfile() {
        AttestationVerifierProfile profile = new AttestationVerifierProfile();
        profile.setKind("local");
        profile.setNonceClaimPath("eat_nonce");
        profile.setKeyClaimPath("cnf.jwk");
        profile.setPlatform("software-only");
        profile.setKeyBindingStrength("measured_guest");
        return profile;
    }

    private static AttestationVerifierProfile reportDataProfile() {
        AttestationVerifierProfile profile = new AttestationVerifierProfile();
        profile.setKind("gcp-cs");
        profile.setReportDataClaimPath("report_data");
        profile.setKeyBindingStrength("measured_guest");
        return profile;
    }

    private static JSONObject eatClaims(String eatNonce, KeyPair key) {
        return new JSONObject()
                .put("eat_nonce", eatNonce)
                .put("cnf", new JSONObject().put("jwk", new JSONObject(TpmTestSupport.jwk(key.getPublic()).toJSONObject())));
    }

    private static VerifiedResult valid(JSONObject claims) {
        return VerifiedResult.valid(claims, "https://verifier.example.org");
    }

    private static void assertContraindicated(CoreBindingResult result, String reason) {
        assertEquals(result.getStatus(), AttestationStatus.CONTRAINDICATED, result.toString());
        assertTrue(result.getReasons().contains(reason), result.toString());
    }
}
