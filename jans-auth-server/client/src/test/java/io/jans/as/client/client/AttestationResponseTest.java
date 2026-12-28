/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.client.client;

import io.jans.as.client.AttestationResponse;
import org.json.JSONArray;
import org.json.JSONObject;
import org.testng.annotations.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

public class AttestationResponseTest {

    @Test
    public void injectDataFromJson_forChallenge_shouldReadChallengeMembers() {
        JSONObject json = new JSONObject()
                .put("challenge_id", "chl-1")
                .put("nonce", "bm9uY2U")
                .put("expires_in", 300)
                .put("evidence_formats_supported", new JSONArray().put("eat+jwt").put("tpm2-certify+json"));

        AttestationResponse response = parse(json.toString());

        assertEquals(response.getChallengeId(), "chl-1");
        assertEquals(response.getNonce(), "bm9uY2U");
        assertEquals(response.getExpiresIn(), Long.valueOf(300));
        assertEquals(response.getEvidenceFormatsSupported(), Arrays.asList("eat+jwt", "tpm2-certify+json"));
        assertNull(response.getAttestationStatus());
        assertNull(response.getError());
    }

    @Test
    public void injectDataFromJson_forVerdict_shouldReadVerdictMembers() {
        JSONObject json = new JSONObject()
                .put("attestation_id", "att_1")
                .put("status", "warning")
                .put("attested_jkt", "jkt-1")
                .put("platform", "software-only")
                .put("verifier", "https://op.example.org")
                .put("appraised_at", 1000L)
                .put("expires_at", 1900L)
                .put("key_binding_strength", "measured_guest")
                .put("reasons", new JSONArray().put("measurement_policy_not_configured"));

        AttestationResponse response = parse(json.toString());

        assertEquals(response.getAttestationId(), "att_1");
        assertEquals(response.getAttestationStatus(), "warning");
        assertEquals(response.getAttestedJkt(), "jkt-1");
        assertEquals(response.getPlatform(), "software-only");
        assertEquals(response.getVerifier(), "https://op.example.org");
        assertEquals(response.getAppraisedAt(), Long.valueOf(1000L));
        assertEquals(response.getExpiresAt(), Long.valueOf(1900L));
        assertEquals(response.getKeyBindingStrength(), "measured_guest");
        assertEquals(response.getReasons(), Collections.singletonList("measurement_policy_not_configured"));
        assertFalse(response.isKeyBindingStrengthProvisional());
        assertNull(response.getChallengeId());
    }

    @Test
    public void injectDataFromJson_forProvisionalVerdict_shouldReadProvisionalFlag() {
        JSONObject json = new JSONObject()
                .put("attestation_id", "att_2")
                .put("status", "affirming")
                .put("key_binding_strength", "certified")
                .put("key_binding_strength_provisional", true);

        AttestationResponse response = parse(json.toString());

        assertEquals(response.getKeyBindingStrength(), "certified");
        assertTrue(response.isKeyBindingStrengthProvisional());

        response.injectDataFromJson(new JSONObject().put("status", "affirming").toString());
        assertFalse(response.isKeyBindingStrengthProvisional());
    }

    @Test
    public void injectDataFromJson_forInvalidChallenge_shouldReadErrorAndFreshChallenge() {
        JSONObject json = new JSONObject()
                .put("error", "invalid_challenge")
                .put("error_description", "The challenge is used")
                .put("reason", "challenge_used")
                .put("challenge_id", "chl-2")
                .put("nonce", "bm9uY2Uy");

        AttestationResponse response = parse(json.toString());

        assertEquals(response.getError(), "invalid_challenge");
        assertEquals(response.getErrorDescription(), "The challenge is used");
        assertEquals(response.getReason(), "challenge_used");
        assertEquals(response.getChallengeId(), "chl-2");
        assertEquals(response.getNonce(), "bm9uY2Uy");
    }

    @Test
    public void injectDataFromJson_withBlankOrInvalidEntity_shouldLeaveFieldsEmpty() {
        AttestationResponse blank = parse("");
        AttestationResponse invalid = parse("not json");

        assertNull(blank.getJson());
        assertNull(invalid.getJson());
        assertNull(invalid.getError());
        assertTrue(invalid.getReasons().isEmpty());
        assertTrue(invalid.getEvidenceFormatsSupported().isEmpty());
    }

    @Test
    public void injectDataFromJson_withNullNumbers_shouldReturnNull() {
        AttestationResponse response = parse(new JSONObject().put("expires_in", JSONObject.NULL).toString());

        assertNull(response.getExpiresIn());
        assertNull(response.getAppraisedAt());
    }

    @Test
    public void injectDataFromJson_calledAgain_replacesArraysInsteadOfAccumulating() {
        AttestationResponse response = parse(new JSONObject()
                .put("reasons", new JSONArray().put("nonce_mismatch"))
                .put("evidence_formats_supported", new JSONArray().put("eat+jwt")).toString());

        response.injectDataFromJson(new JSONObject()
                .put("reasons", new JSONArray())
                .put("evidence_formats_supported", new JSONArray().put("eat+jwt")).toString());

        assertTrue(response.getReasons().isEmpty());
        assertEquals(response.getEvidenceFormatsSupported(), Collections.singletonList("eat+jwt"));
    }

    @Test
    public void injectDataFromJson_laterDocumentOmitsMembers_clearsThem() {
        AttestationResponse response = parse(new JSONObject()
                .put("status", "affirming")
                .put("reasons", new JSONArray().put("measurement_policy_not_configured")).toString());

        response.injectDataFromJson(new JSONObject().put("error", "invalid_request").toString());

        assertNull(response.getAttestationStatus());
        assertTrue(response.getReasons().isEmpty());
        assertEquals(response.getError(), "invalid_request");
        assertEquals(response.getJson().toString(), new JSONObject().put("error", "invalid_request").toString());
    }

    @Test
    public void injectDataFromJson_invalidEntityAfterValidOne_clearsEarlierData() {
        AttestationResponse response = parse(new JSONObject().put("status", "affirming").toString());

        response.injectDataFromJson("not json");

        assertNull(response.getAttestationStatus());
        assertNull(response.getJson());
    }

    private static AttestationResponse parse(String entity) {
        AttestationResponse response = new AttestationResponse(200);
        response.injectDataFromJson(entity);
        return response;
    }
}
