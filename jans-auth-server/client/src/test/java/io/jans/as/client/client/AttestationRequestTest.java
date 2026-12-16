/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.client.client;

import io.jans.as.client.AttestationRequest;
import org.json.JSONObject;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

public class AttestationRequestTest {

    @Test
    public void challenge_withAllMembers_shouldBuildJsonBody() {
        JSONObject key = new JSONObject().put("kty", "EC").put("crv", "P-256").put("x", "x").put("y", "y");

        AttestationRequest request = AttestationRequest.challenge(key, "client-1", "issue");
        JSONObject body = new JSONObject(request.asJson());

        assertEquals(body.getJSONObject("attested_key").getString("crv"), "P-256");
        assertEquals(body.getString("client_id"), "client-1");
        assertEquals(body.getString("purpose"), "issue");
        assertEquals(request.getContentType(), "application/json");
    }

    @Test
    public void challenge_withoutOptionalMembers_shouldOmitThem() {
        AttestationRequest request = AttestationRequest.challenge(new JSONObject().put("kty", "EC"), null, null);
        JSONObject body = new JSONObject(request.asJson());

        assertTrue(body.has("attested_key"));
        assertFalse(body.has("client_id"));
        assertFalse(body.has("purpose"));
    }

    @Test
    public void attest_withJsonEvidence_shouldKeepEvidenceAsObject() {
        JSONObject evidence = new JSONObject().put("snp_report", "AAAA");

        AttestationRequest request = AttestationRequest.attest("chl-1", "azure-cvm-sev-snp+json", evidence,
                new JSONObject().put("kty", "EC"), null);
        JSONObject body = new JSONObject(request.asJson());

        assertEquals(body.getString("challenge_id"), "chl-1");
        assertEquals(body.getString("evidence_format"), "azure-cvm-sev-snp+json");
        assertEquals(body.getJSONObject("evidence").getString("snp_report"), "AAAA");
        assertFalse(body.has("client_id"));
    }

    @Test
    public void attest_withJwtEvidence_shouldSendEvidenceAsString() {
        AttestationRequest request = AttestationRequest.attest("chl-1", "eat+jwt", "a.b.c",
                new JSONObject().put("kty", "EC"), "client-1");
        JSONObject body = new JSONObject(request.asJson());

        assertEquals(body.getString("evidence"), "a.b.c");
        assertEquals(body.getString("client_id"), "client-1");
    }

    @Test
    public void getQueryString_shouldBeEmpty() {
        assertEquals(new AttestationRequest().getQueryString(), "");
    }
}
