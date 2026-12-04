/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.service.external.context;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;
import static org.testng.Assert.expectThrows;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

import org.json.JSONObject;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import io.jans.as.model.attestation.AttestationStatus;
import io.jans.as.model.configuration.AppConfiguration;
import io.jans.as.model.configuration.AttestationVerifierProfile;
import io.jans.as.server.attestation.AttestationResultVerifier;
import io.jans.as.server.attestation.VerifiedResult;
import io.jans.as.server.attestation.VerifierHttpClient;
import io.jans.as.server.attestation.VerifierUnavailableException;
import io.jans.as.server.model.common.ExecutionContext;
import io.jans.model.SimpleCustomProperty;
import io.jans.model.custom.script.conf.CustomScriptConfiguration;

public class AttestationContextTest {

    private static final String EAT = "eyJhbGciOiJFUzI1NiJ9.eyJhIjoxfQ.c2ln";

    private VerifierHttpClient httpClient;
    private AttestationResultVerifier resultVerifier;
    private CustomScriptConfiguration script;
    private AttestationVerifierProfile profile;

    @BeforeMethod
    public void setUp() {
        httpClient = mock(VerifierHttpClient.class);
        resultVerifier = mock(AttestationResultVerifier.class);
        script = mock(CustomScriptConfiguration.class);
        Map<String, SimpleCustomProperty> attributes = new HashMap<>();
        attributes.put("verifier_kind", new SimpleCustomProperty("verifier_kind", "local"));
        when(script.getConfigurationAttributes()).thenReturn(attributes);
        profile = new AttestationVerifierProfile();
        profile.setKind("local");
        when(resultVerifier.findProfile("local")).thenReturn(profile);
    }

    @Test
    public void scriptResult_exposesNoSetterForBindingFacts() {
        for (Method method : AttestationScriptResult.class.getMethods()) {
            String name = method.getName().toLowerCase(Locale.ROOT);
            if (name.startsWith("set") || name.startsWith("put") || name.startsWith("add")) {
                assertFalse(name.contains("jkt") || name.contains("jwk") || name.contains("nonce") || name.contains("certif")
                        || name.contains("binding") || name.contains("attestedkey"), "binding setter exposed: " + method.getName());
            }
        }
    }

    @Test
    public void scriptResult_rejectsUnknownStatus() {
        AttestationScriptResult result = new AttestationScriptResult();

        expectThrows(IllegalArgumentException.class, () -> result.setStatus("approved"));
        result.setStatus("warning");
        assertEquals(result.getStatus(), AttestationStatus.WARNING);
    }

    @Test
    public void verifiedClaims_areNullUntilCoreVerifiedTheResult() {
        AttestationContext context = context("eat+jwt", EAT);
        JSONObject claims = new JSONObject().put("measurement", "m1");
        when(resultVerifier.verify(any(), anyString(), anyLong())).thenReturn(VerifiedResult.valid(claims, "iss"));
        profile.setEvidenceIsResult(true);

        assertNull(context.getVerifiedResultClaims());
        assertTrue(context.verifyResult());
        assertEquals(context.getVerifiedResultClaims().getString("measurement"), "m1");
    }

    @Test
    public void verifiedClaims_areACopy() {
        AttestationContext context = context("eat+jwt", EAT);
        when(resultVerifier.verify(any(), anyString(), anyLong())).thenReturn(VerifiedResult.valid(new JSONObject().put("a", 1), "iss"));
        profile.setEvidenceIsResult(true);
        context.verifyResult();

        context.getVerifiedResultClaims().put("a", 2);

        assertEquals(context.getVerifiedResultClaims().getInt("a"), 1);
    }

    @Test
    public void verifyResult_invalidResultLeavesNoClaims() {
        AttestationContext context = context("eat+jwt", EAT);
        when(resultVerifier.verify(any(), any(), anyLong())).thenReturn(VerifiedResult.invalid("untrusted_verifier", "x"));

        assertFalse(context.verifyResult());
        assertNull(context.getVerifiedResultClaims());
    }

    @Test
    public void callVerifier_failureMarksVerifierUnavailable() {
        AttestationContext context = context("azure-cvm-sev-snp+json", "{}");
        when(httpClient.post(anyString(), any(), any(), anyInt())).thenThrow(new VerifierUnavailableException("timeout"));

        expectThrows(VerifierUnavailableException.class, () -> context.callVerifier("https://v.example.org/attest", "{}", null, 1000));
        assertTrue(context.isVerifierUnavailable());
        assertEquals(context.getVerifierUnavailableDetail(), "timeout");
    }

    @Test
    public void effectiveVerifierResult_prefersScriptResultThenEvidenceWhenProfileSaysSo() {
        AttestationContext context = context("eat+jwt", EAT);
        assertNull(context.getEffectiveVerifierResult());

        profile.setEvidenceIsResult(true);
        assertEquals(context.getEffectiveVerifierResult(), EAT);

        context.getResult().setVerifierResultJwt("script.result.jwt");
        assertEquals(context.getEffectiveVerifierResult(), "script.result.jwt");
    }

    @Test
    public void evidence_jsonFormatIsParsedAndJwtFormatIsKeptRaw() {
        AttestationContext json = context("azure-cvm-sev-snp+json", "{\"snp_report\":\"abc\"}");
        AttestationContext jwt = context("eat+jwt", EAT);

        assertEquals(json.getEvidenceJson().getString("snp_report"), "abc");
        assertNull(json.getEvidenceJwt());
        assertNull(jwt.getEvidenceJson());
        assertEquals(jwt.getEvidenceJwt(), EAT);
    }

    @Test
    public void verifierKindAndProfile_comeFromScriptConfiguration() {
        AttestationContext context = context("eat+jwt", EAT);

        assertEquals(context.getVerifierKind(), "local");
        assertNotNull(context.getVerifierProfile());
        assertEquals(context.getConfigurationAttribute("missing"), null);
    }

    private AttestationContext context(String format, String evidence) {
        AttestationContext.ChallengeView challenge = new AttestationContext.ChallengeView("c1", "nonce", "jkt", null, "enroll");
        return new AttestationContext(new ExecutionContext(), new AppConfiguration(), script, challenge, null, format, evidence,
                httpClient, resultVerifier, null);
    }
}
