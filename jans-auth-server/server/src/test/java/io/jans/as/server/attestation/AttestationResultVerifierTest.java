/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.attestation;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertSame;
import static org.testng.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;

import org.json.JSONObject;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.testng.MockitoTestNGListener;
import org.slf4j.Logger;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Listeners;
import org.testng.annotations.Test;

import io.jans.as.model.attestation.AttestationReason;
import io.jans.as.model.configuration.AppConfiguration;
import io.jans.as.model.configuration.AttestationVerifierProfile;

@Listeners(MockitoTestNGListener.class)
public class AttestationResultVerifierTest {

    private static final String ISSUER = "https://verifier.example.org";
    private static final String JWKS_URI = ISSUER + "/certs";

    @InjectMocks
    private AttestationResultVerifier verifier;

    @Mock
    private Logger log;

    @Mock
    private AppConfiguration appConfiguration;

    @Mock
    private VerifierJwksService verifierJwksService;

    private final TestJwtSigner signer = new TestJwtSigner("v1");
    private AttestationVerifierProfile profile;

    @BeforeMethod
    public void setUp() {
        profile = new AttestationVerifierProfile();
        profile.setKind("azure-maa");
        profile.setJwksUri(JWKS_URI);
        profile.setIssuers(Collections.singletonList(ISSUER));
        lenient().when(appConfiguration.getAttestationClockSkewSeconds()).thenReturn(60);
        lenient().when(appConfiguration.getAttestationVerifierProfiles()).thenReturn(Arrays.asList(profile));
        lenient().when(verifierJwksService.getJwks(JWKS_URI)).thenReturn(signer.publicJwks());
    }

    @Test
    public void verify_validResult_returnsClaims() {
        VerifiedResult result = verifier.verify(profile, signer.sign(claims()), now());

        assertTrue(result.isValid(), result.toString());
        assertEquals(result.getClaims().getString("nonce"), "n-1");
        assertEquals(result.getIssuer(), ISSUER);
    }

    @Test
    public void findProfile_byVerifierKind() {
        assertSame(verifier.findProfile("azure-maa"), profile);
        assertNull(verifier.findProfile("unknown"));
        assertNull(verifier.findProfile(null));
    }

    @Test
    public void verify_signedByKeyNotInProfileJwks_isUntrustedVerifier() {
        TestJwtSigner rogue = new TestJwtSigner("v1");

        VerifiedResult result = verifier.verify(profile, rogue.sign(claims()), now());

        assertFalse(result.isValid());
        assertEquals(result.getReason(), AttestationReason.UNTRUSTED_VERIFIER);
    }

    @Test
    public void verify_issuerNotAllowed_isUntrustedVerifier() {
        VerifiedResult result = verifier.verify(profile, signer.sign(claims().put("iss", "https://evil.example.org")), now());

        assertEquals(result.getReason(), AttestationReason.UNTRUSTED_VERIFIER);
    }

    @Test
    public void verify_missingIssuer_isUntrustedVerifier() {
        JSONObject claims = claims();
        claims.remove("iss");

        assertEquals(verifier.verify(profile, signer.sign(claims), now()).getReason(), AttestationReason.UNTRUSTED_VERIFIER);
    }

    @Test
    public void verify_expiredBeyondSkew_isEvidenceExpired() {
        VerifiedResult result = verifier.verify(profile, signer.sign(claims().put("exp", now() / 1000 - 120)), now());

        assertEquals(result.getReason(), AttestationReason.EVIDENCE_EXPIRED);
    }

    @Test
    public void verify_expiredWithinSkew_isValid() {
        assertTrue(verifier.verify(profile, signer.sign(claims().put("exp", now() / 1000 - 30)), now()).isValid());
    }

    @Test
    public void verify_notYetValid_isEvidenceExpired() {
        VerifiedResult result = verifier.verify(profile, signer.sign(claims().put("nbf", now() / 1000 + 600)), now());

        assertEquals(result.getReason(), AttestationReason.EVIDENCE_EXPIRED);
    }

    @Test
    public void verify_algNone_isRejected() {
        VerifiedResult result = verifier.verify(profile, TestJwtSigner.unsigned(claims()), now());

        assertFalse(result.isValid());
        assertEquals(result.getReason(), AttestationReason.UNTRUSTED_VERIFIER);
    }

    @Test
    public void verify_hmacAlgorithm_isRejected() {
        VerifiedResult result = verifier.verify(profile, TestJwtSigner.signHs256(claims(), new byte[32]), now());

        assertFalse(result.isValid());
        assertEquals(result.getReason(), AttestationReason.UNTRUSTED_VERIFIER);
    }

    @Test
    public void verify_algorithmOutsideProfileAllowlist_isRejected() {
        profile.setAllowedAlgs(Collections.singletonList("RS256"));

        assertFalse(verifier.verify(profile, signer.sign(claims()), now()).isValid());
    }

    @Test
    public void verify_notAJwt_isUntrustedVerifier() {
        assertEquals(verifier.verify(profile, "not-a-jwt", now()).getReason(), AttestationReason.UNTRUSTED_VERIFIER);
        assertEquals(verifier.verify(profile, null, now()).getReason(), AttestationReason.UNTRUSTED_VERIFIER);
    }

    @Test
    public void verify_withoutProfile_isUntrustedVerifier() {
        assertEquals(verifier.verify(null, signer.sign(claims()), now()).getReason(), AttestationReason.UNTRUSTED_VERIFIER);
    }

    @Test
    public void verify_profileWithoutJwksUri_needsAdapterAndIsUntrusted() {
        profile.setJwksUri(null);
        profile.setTrustAnchor("aws-nitro-attestation-pki-root");

        assertEquals(verifier.verify(profile, signer.sign(claims()), now()).getReason(), AttestationReason.UNTRUSTED_VERIFIER);
    }

    @Test(expectedExceptions = VerifierUnavailableException.class)
    public void verify_whenProfileJwksUnavailable_throwsVerifierUnavailable() {
        when(verifierJwksService.getJwks(JWKS_URI)).thenReturn(null);

        verifier.verify(profile, signer.sign(claims()), now());
    }

    @Test
    public void verify_scriptCannotSubstituteKeys_onlyProfileJwksIsUsed() {
        TestJwtSigner scriptKey = new TestJwtSigner("script");
        lenient().when(verifierJwksService.getJwks(anyString())).thenReturn(signer.publicJwks());

        assertFalse(verifier.verify(profile, scriptKey.sign(claims()), now()).isValid());
    }

    @Test
    public void verifySignatureOnly_checksSignatureAgainstGivenJwks() {
        assertTrue(verifier.verifySignatureOnly(signer.sign(claims()), JWKS_URI));
        assertFalse(verifier.verifySignatureOnly(new TestJwtSigner("x").sign(claims()), JWKS_URI));
        assertFalse(verifier.verifySignatureOnly("garbage", JWKS_URI));
    }

    private static JSONObject claims() {
        long now = now() / 1000;
        return new JSONObject().put("iss", ISSUER).put("iat", now).put("exp", now + 300).put("nonce", "n-1");
    }

    private static long now() {
        return System.currentTimeMillis();
    }
}
