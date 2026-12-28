/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.client.ws.rs.attestation;

import io.jans.as.client.AttestationClient;
import io.jans.as.client.AttestationRequest;
import io.jans.as.client.AttestationResponse;
import io.jans.as.client.BaseTest;
import io.jans.as.client.RegisterClient;
import io.jans.as.client.RegisterRequest;
import io.jans.as.client.RegisterResponse;
import io.jans.as.client.TestCryptoContext;
import io.jans.as.client.client.AssertBuilder;
import io.jans.as.model.crypto.AuthCryptoProvider;
import io.jans.as.model.crypto.signature.AsymmetricSignatureAlgorithm;
import io.jans.as.model.crypto.signature.EllipticEdvardsCurve;
import io.jans.as.model.crypto.signature.SignatureAlgorithm;
import io.jans.as.model.jwk.Algorithm;
import io.jans.as.model.jwk.JSONWebKey;
import io.jans.as.model.jwk.KeyType;
import io.jans.as.model.jwt.DPoP;
import io.jans.as.model.jwt.Jwt;
import io.jans.as.model.jwt.JwtType;
import io.jans.as.model.register.ApplicationType;
import io.jans.as.model.util.Base64Util;
import io.jans.as.model.util.StringUtils;
import jakarta.ws.rs.HttpMethod;
import org.json.JSONArray;
import org.json.JSONObject;
import org.testng.annotations.Parameters;
import org.testng.annotations.Test;

import java.security.SecureRandom;
import java.security.interfaces.ECPublicKey;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.UUID;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotEquals;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertTrue;

/**
 * Integration tests of the attestation endpoint ({@code POST /attestation/challenge} and {@code POST /attestation}).
 * <p>
 * <b>Prerequisites</b> on the target server:
 * <ul>
 *     <li>the {@code attestation} feature flag is enabled and the server runs on SQL persistence;</li>
 *     <li>{@code attestationEvidenceFormatsSupported} contains {@code eat+jwt};</li>
 *     <li>the reference attestation script ({@code AgentAttestation.py}) is enabled with {@code formats=eat+jwt} and
 *     {@code verifier_kind=local};</li>
 *     <li>{@code attestationVerifierProfiles} has a {@code local} profile (see {@code local-eat-profile.json}) with
 *     {@code jwksUri} set to the {@code clientJwksUri} test parameter and {@code issuers} containing
 *     {@link #ATTESTER_ISSUER}.</li>
 * </ul>
 * Only {@link #attest_withEvidenceFromTrustedAttester_shouldReturnVerdictBoundToKey} and
 * {@link #attest_withEvidenceForOtherNonce_shouldReturnContraindicatedNonceMismatch} depend on the profile trust
 * material: they sign the evidence with the static test keystore whose public keys are published at
 * {@code clientJwksUri}. The other tests depend only on the flag and the script.
 */
public class AttestationHttpTest extends BaseTest {

    public static final String ATTESTER_ISSUER = "https://attester.jans.io";

    private static final String EAT_JWT = "eat+jwt";
    private static final List<String> VERDICTS = Arrays.asList("affirming", "warning", "contraindicated");

    @Test
    public void discovery_shouldAdvertiseAttestationEndpoints() {
        showTitle("discovery_shouldAdvertiseAttestationEndpoints");

        assertNotNull(attestationEndpoint, "attestation_endpoint is not set in discovery");
        assertNotNull(attestationChallengeEndpoint, "attestation_challenge_endpoint is not set in discovery");
        assertTrue(attestationEndpoint.endsWith("/attestation"), attestationEndpoint);
        assertTrue(attestationChallengeEndpoint.endsWith("/attestation/challenge"), attestationChallengeEndpoint);
    }

    @Test
    public void challenge_withoutClient_shouldIssueNonceBoundToKey() throws Exception {
        showTitle("challenge_withoutClient_shouldIssueNonceBoundToKey");

        AttestationResponse response = requestChallenge(AttestationRequest.challenge(publicJwk(Algorithm.ES256), null, null));

        assertEquals(response.getStatus(), 200, response.getEntity());
        assertNotNull(response.getChallengeId());
        assertNotNull(response.getNonce());
        assertNotNull(response.getExpiresIn());
        assertTrue(response.getExpiresIn() > 0);
        assertTrue(response.getEvidenceFormatsSupported().contains(EAT_JWT), response.getEntity());
        assertNoStore(response);

        AttestationResponse second = requestChallenge(AttestationRequest.challenge(publicJwk(Algorithm.ES256), null, null));
        assertEquals(second.getStatus(), 200, second.getEntity());
        assertNotEquals(second.getChallengeId(), response.getChallengeId());
        assertNotEquals(second.getNonce(), response.getNonce());
    }

    @Test
    public void challenge_withoutAttestedKey_shouldReturnInvalidRequest() {
        showTitle("challenge_withoutAttestedKey_shouldReturnInvalidRequest");

        AttestationRequest request = new AttestationRequest();
        request.getBody().put("purpose", "enroll");
        AttestationResponse response = requestChallenge(request);

        assertError(response, 400, "invalid_request");
    }

    @Test
    public void challenge_withPrivateKeyMaterial_shouldReturnInvalidRequest() throws Exception {
        showTitle("challenge_withPrivateKeyMaterial_shouldReturnInvalidRequest");

        JSONObject jwk = publicJwk(Algorithm.ES256);
        jwk.put("d", Base64Util.base64urlencode(randomBytes(32)));
        AttestationResponse response = requestChallenge(AttestationRequest.challenge(jwk, null, null));

        assertError(response, 400, "invalid_request");
    }

    @Test
    public void challenge_withUnknownPurpose_shouldReturnInvalidRequest() throws Exception {
        showTitle("challenge_withUnknownPurpose_shouldReturnInvalidRequest");

        AttestationResponse response = requestChallenge(AttestationRequest.challenge(publicJwk(Algorithm.ES256), null, "renew"));

        assertError(response, 400, "invalid_request");
    }

    @Test
    public void challenge_withUnknownClient_shouldReturnInvalidClient() throws Exception {
        showTitle("challenge_withUnknownClient_shouldReturnInvalidClient");

        AttestationResponse response = requestChallenge(
                AttestationRequest.challenge(publicJwk(Algorithm.ES256), UUID.randomUUID().toString(), null));

        assertError(response, 400, "invalid_client");
    }

    @Parameters({"redirectUris", "sectorIdentifierUri"})
    @Test
    public void challenge_withKeyNotRegisteredForClient_shouldReturnKeyNotRegistered(
            final String redirectUris, final String sectorIdentifierUri) throws Exception {
        showTitle("challenge_withKeyNotRegisteredForClient_shouldReturnKeyNotRegistered");

        String clientId = registerClientWithKey(redirectUris, sectorIdentifierUri, publicJwk(Algorithm.ES256));

        AttestationResponse response = requestChallenge(AttestationRequest.challenge(publicJwk(Algorithm.ES384), clientId, null));

        assertError(response, 400, "key_not_registered");
    }

    @Parameters({"redirectUris", "sectorIdentifierUri"})
    @Test
    public void challenge_withKeyRegisteredForClient_shouldIssueChallenge(
            final String redirectUris, final String sectorIdentifierUri) throws Exception {
        showTitle("challenge_withKeyRegisteredForClient_shouldIssueChallenge");

        String clientId = registerClientWithKey(redirectUris, sectorIdentifierUri, publicJwk(Algorithm.ES256));

        AttestationResponse response = requestChallenge(AttestationRequest.challenge(publicJwk(Algorithm.ES256), clientId, "issue"));

        assertEquals(response.getStatus(), 200, response.getEntity());
        assertNotNull(response.getChallengeId());
        assertNotNull(response.getNonce());
    }

    @Test
    public void attest_withUnknownChallenge_shouldReturnInvalidChallengeWithFreshChallenge() throws Exception {
        showTitle("attest_withUnknownChallenge_shouldReturnInvalidChallengeWithFreshChallenge");

        JSONObject key = publicJwk(Algorithm.ES256);
        AttestationResponse response = submit(AttestationRequest.attest(
                "unknown-" + UUID.randomUUID(), EAT_JWT, "a.b.c", key, null));

        assertError(response, 400, "invalid_challenge");
        assertEquals(response.getReason(), "challenge_unknown");
        assertNotNull(response.getChallengeId(), "invalid_challenge must carry a fresh challenge");
        assertNotNull(response.getNonce());
    }

    @Test
    public void attest_withUnsupportedEvidenceFormat_shouldReturnUnsupportedEvidenceFormat() throws Exception {
        showTitle("attest_withUnsupportedEvidenceFormat_shouldReturnUnsupportedEvidenceFormat");

        JSONObject key = publicJwk(Algorithm.ES256);
        AttestationResponse challenge = requestChallenge(AttestationRequest.challenge(key, null, null));
        assertEquals(challenge.getStatus(), 200, challenge.getEntity());

        AttestationResponse response = submit(AttestationRequest.attest(
                challenge.getChallengeId(), "unknown-format+json", new JSONObject(), key, null));

        assertError(response, 400, "unsupported_evidence_format");
    }

    @Test
    public void attest_withEvidenceOverLimit_shouldReturnEvidenceTooLarge() throws Exception {
        showTitle("attest_withEvidenceOverLimit_shouldReturnEvidenceTooLarge");

        JSONObject key = publicJwk(Algorithm.ES256);
        AttestationResponse challenge = requestChallenge(AttestationRequest.challenge(key, null, null));
        assertEquals(challenge.getStatus(), 200, challenge.getEntity());

        char[] filler = new char[200_000];
        Arrays.fill(filler, 'a');
        AttestationResponse response = submit(AttestationRequest.attest(
                challenge.getChallengeId(), EAT_JWT, new String(filler), key, null));

        assertError(response, 400, "evidence_too_large");
    }

    @Test
    public void attest_withOtherKey_shouldReturnContraindicatedKeyMismatchAndConsumeChallenge() throws Exception {
        showTitle("attest_withOtherKey_shouldReturnContraindicatedKeyMismatchAndConsumeChallenge");

        JSONObject key = publicJwk(Algorithm.ES256);
        JSONObject otherKey = publicJwk(Algorithm.ES384);
        AttestationResponse challenge = requestChallenge(AttestationRequest.challenge(key, null, null));
        assertEquals(challenge.getStatus(), 200, challenge.getEntity());

        AttestationRequest request = AttestationRequest.attest(challenge.getChallengeId(), EAT_JWT,
                untrustedEat(challenge.getNonce(), otherKey), otherKey, null);
        AttestationResponse response = submit(request);

        assertEquals(response.getStatus(), 200, response.getEntity());
        assertEquals(response.getAttestationStatus(), "contraindicated");
        assertTrue(response.getReasons().contains("key_mismatch"), response.getEntity());
        assertEquals(response.getAttestedJkt(), thumbprint(Algorithm.ES384));
        assertNotNull(response.getAttestationId());
        assertNoStore(response);

        AttestationResponse replay = submit(request);

        assertError(replay, 400, "invalid_challenge");
        assertEquals(replay.getReason(), "challenge_used");
        assertNotNull(replay.getChallengeId(), "invalid_challenge must carry a fresh challenge");
        assertNotEquals(replay.getChallengeId(), challenge.getChallengeId());
    }

    @Test
    public void attest_withEvidenceFromUntrustedAttester_shouldReturnContraindicated() throws Exception {
        showTitle("attest_withEvidenceFromUntrustedAttester_shouldReturnContraindicated");

        JSONObject key = publicJwk(Algorithm.ES256);
        AttestationResponse challenge = requestChallenge(AttestationRequest.challenge(key, null, null));
        assertEquals(challenge.getStatus(), 200, challenge.getEntity());

        AttestationResponse response = submit(AttestationRequest.attest(challenge.getChallengeId(), EAT_JWT,
                untrustedEat(challenge.getNonce(), key), key, null));

        assertEquals(response.getStatus(), 200, response.getEntity());
        assertEquals(response.getAttestationStatus(), "contraindicated");
        assertTrue(response.getReasons().contains("untrusted_verifier"), response.getEntity());
        assertEquals(response.getKeyBindingStrength(), "none");
    }

    @Parameters({"redirectUris", "sectorIdentifierUri"})
    @Test
    public void attest_withClientIdNotMatchingChallenge_shouldReturnInvalidRequest(
            final String redirectUris, final String sectorIdentifierUri) throws Exception {
        showTitle("attest_withClientIdNotMatchingChallenge_shouldReturnInvalidRequest");

        JSONObject key = publicJwk(Algorithm.ES256);
        String clientId = registerClientWithKey(redirectUris, sectorIdentifierUri, key);
        AttestationResponse challenge = requestChallenge(AttestationRequest.challenge(key, null, null));
        assertEquals(challenge.getStatus(), 200, challenge.getEntity());

        AttestationResponse response = submit(AttestationRequest.attest(challenge.getChallengeId(), EAT_JWT,
                untrustedEat(challenge.getNonce(), key), key, clientId));

        assertError(response, 400, "invalid_request");
    }

    @Parameters({"redirectUris", "sectorIdentifierUri"})
    @Test
    public void attest_withClientAndDpopProofOverAttestedKey_shouldReturnVerdict(
            final String redirectUris, final String sectorIdentifierUri) throws Exception {
        showTitle("attest_withClientAndDpopProofOverAttestedKey_shouldReturnVerdict");

        JSONObject key = publicJwk(Algorithm.ES256);
        String clientId = registerClientWithKey(redirectUris, sectorIdentifierUri, key);
        AttestationResponse challenge = requestChallenge(AttestationRequest.challenge(key, clientId, "issue"));
        assertEquals(challenge.getStatus(), 200, challenge.getEntity());

        AttestationRequest request = AttestationRequest.attest(challenge.getChallengeId(), EAT_JWT,
                untrustedEat(challenge.getNonce(), key), key, clientId);
        request.setDpop(dpopProof(attestationEndpoint));
        AttestationResponse response = submit(request);

        assertEquals(response.getStatus(), 200, response.getEntity());
        assertTrue(VERDICTS.contains(response.getAttestationStatus()), response.getEntity());
        assertEquals(response.getAttestedJkt(), thumbprint(Algorithm.ES256));
    }

    @Parameters({"keyStoreFile", "keyStoreSecret", "dnName", "ES256_keyId"})
    @Test
    public void attest_withEvidenceFromTrustedAttester_shouldReturnVerdictBoundToKey(
            final String keyStoreFile, final String keyStoreSecret, final String dnName, final String attesterKeyId) throws Exception {
        showTitle("attest_withEvidenceFromTrustedAttester_shouldReturnVerdictBoundToKey");

        JSONObject key = publicJwk(Algorithm.ES256);
        AttestationResponse challenge = requestChallenge(AttestationRequest.challenge(key, null, null));
        assertEquals(challenge.getStatus(), 200, challenge.getEntity());

        AuthCryptoProvider attester = new AuthCryptoProvider(keyStoreFile, keyStoreSecret, dnName);
        String eat = signedEat(attester, attesterKeyId, challenge.getNonce(), key);
        AttestationResponse response = submit(AttestationRequest.attest(challenge.getChallengeId(), EAT_JWT, eat, key, null));

        assertEquals(response.getStatus(), 200, response.getEntity());
        assertTrue(Arrays.asList("affirming", "warning").contains(response.getAttestationStatus()), response.getEntity());
        assertEquals(response.getKeyBindingStrength(), "measured_guest");
        assertEquals(response.getAttestedJkt(), thumbprint(Algorithm.ES256));
        assertNotNull(response.getAppraisedAt());
        assertNotNull(response.getExpiresAt());
        assertTrue(response.getExpiresAt() > response.getAppraisedAt());
    }

    @Parameters({"keyStoreFile", "keyStoreSecret", "dnName", "ES256_keyId"})
    @Test
    public void attest_withEvidenceForOtherNonce_shouldReturnContraindicatedNonceMismatch(
            final String keyStoreFile, final String keyStoreSecret, final String dnName, final String attesterKeyId) throws Exception {
        showTitle("attest_withEvidenceForOtherNonce_shouldReturnContraindicatedNonceMismatch");

        JSONObject key = publicJwk(Algorithm.ES256);
        AttestationResponse challenge = requestChallenge(AttestationRequest.challenge(key, null, null));
        assertEquals(challenge.getStatus(), 200, challenge.getEntity());

        AuthCryptoProvider attester = new AuthCryptoProvider(keyStoreFile, keyStoreSecret, dnName);
        String eat = signedEat(attester, attesterKeyId, Base64Util.base64urlencode(randomBytes(32)), key);
        AttestationResponse response = submit(AttestationRequest.attest(challenge.getChallengeId(), EAT_JWT, eat, key, null));

        assertEquals(response.getStatus(), 200, response.getEntity());
        assertEquals(response.getAttestationStatus(), "contraindicated");
        assertTrue(response.getReasons().contains("nonce_mismatch"), response.getEntity());
    }

    private AttestationResponse requestChallenge(AttestationRequest request) {
        AttestationClient client = new AttestationClient(attestationChallengeEndpoint);
        AttestationResponse response = client.exec(request);
        showClient(client);
        assertNotNull(response, "No response from " + attestationChallengeEndpoint);
        return response;
    }

    private AttestationResponse submit(AttestationRequest request) {
        AttestationClient client = new AttestationClient(attestationEndpoint);
        AttestationResponse response = client.exec(request);
        showClient(client);
        assertNotNull(response, "No response from " + attestationEndpoint);
        return response;
    }

    private static void assertError(AttestationResponse response, int status, String error) {
        assertEquals(response.getStatus(), status, response.getEntity());
        assertEquals(response.getError(), error, response.getEntity());
        assertFalse(VERDICTS.contains(response.getAttestationStatus()), response.getEntity());
    }

    private static void assertNoStore(AttestationResponse response) {
        assertNotNull(response.getHeaders());
        Object cacheControl = response.getHeaders().getFirst("Cache-Control");
        assertNotNull(cacheControl, "Cache-Control header is missing");
        assertTrue(cacheControl.toString().contains("no-store"), cacheControl.toString());
    }

    private String registerClientWithKey(String redirectUris, String sectorIdentifierUri, JSONObject key) {
        RegisterRequest registerRequest = new RegisterRequest(ApplicationType.WEB, "attestation test",
                StringUtils.spaceSeparatedToList(redirectUris));
        registerRequest.setSectorIdentifierUri(sectorIdentifierUri);
        registerRequest.setJwks(new JSONObject().put("keys", new JSONArray().put(key)).toString());

        RegisterClient registerClient = new RegisterClient(registrationEndpoint);
        registerClient.setRequest(registerRequest);
        RegisterResponse registerResponse = registerClient.exec();

        showClient(registerClient);
        AssertBuilder.registerResponse(registerResponse).created().check();
        return registerResponse.getClientId();
    }

    private static JSONObject publicJwk(Algorithm algorithm) throws Exception {
        JSONWebKey jwk = ecJwk(algorithm);
        JSONObject json = new JSONObject();
        json.put("kty", "EC");
        json.put("crv", jwk.getCrv().getName());
        json.put("x", jwk.getX());
        json.put("y", jwk.getY());
        return json;
    }

    private static String thumbprint(Algorithm algorithm) throws Exception {
        return ecJwk(algorithm).getJwkThumbprint();
    }

    private static JSONWebKey ecJwk(Algorithm algorithm) throws Exception {
        TestCryptoContext cryptoContext = TestCryptoContext.getInstance();
        ECPublicKey publicKey = (ECPublicKey) cryptoContext.getCryptoProvider().getPublicKey(cryptoContext.getKeyId(algorithm));

        JSONWebKey jwk = new JSONWebKey();
        jwk.setKty(KeyType.EC);
        jwk.setX(Base64Util.base64urlencodeUnsignedBigInt(publicKey.getW().getAffineX()));
        jwk.setY(Base64Util.base64urlencodeUnsignedBigInt(publicKey.getW().getAffineY()));
        jwk.setCrv(algorithm == Algorithm.ES384 ? EllipticEdvardsCurve.P_384 : EllipticEdvardsCurve.P_256);
        return jwk;
    }

    private static DPoP dpopProof(String htu) throws Exception {
        TestCryptoContext cryptoContext = TestCryptoContext.getInstance();
        String keyId = cryptoContext.getKeyId(Algorithm.ES256);
        return new DPoP(AsymmetricSignatureAlgorithm.ES256, ecJwk(Algorithm.ES256), DPoP.generateJti(), HttpMethod.POST,
                htu, keyId, cryptoContext.getCryptoProvider());
    }

    private static String untrustedEat(String nonce, JSONObject key) throws Exception {
        TestCryptoContext cryptoContext = TestCryptoContext.getInstance();
        return signedEat(cryptoContext.getCryptoProvider(), cryptoContext.getKeyId(Algorithm.ES256), nonce, key);
    }

    private static String signedEat(AuthCryptoProvider cryptoProvider, String keyId, String nonce, JSONObject key) throws Exception {
        long now = System.currentTimeMillis();

        Jwt eat = new Jwt();
        eat.getHeader().setType(JwtType.JWT);
        eat.getHeader().setAlgorithm(SignatureAlgorithm.ES256);
        eat.getHeader().setKeyId(keyId);

        eat.getClaims().setIssuer(ATTESTER_ISSUER);
        eat.getClaims().setIssuedAt(new Date(now));
        eat.getClaims().setExpirationTime(new Date(now + 300_000L));
        eat.getClaims().setClaim("eat_nonce", nonce);
        eat.getClaims().setClaim("cnf", new JSONObject().put("jwk", key));
        eat.getClaims().setClaim("measurements", "sha256:integration-test");

        eat.setEncodedSignature(cryptoProvider.sign(eat.getSigningInput(), keyId, null, SignatureAlgorithm.ES256));
        return eat.toString();
    }

    private static byte[] randomBytes(int length) {
        byte[] bytes = new byte[length];
        new SecureRandom().nextBytes(bytes);
        return bytes;
    }
}
