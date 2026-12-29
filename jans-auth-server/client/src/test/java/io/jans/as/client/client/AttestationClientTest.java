/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.client.client;

import io.jans.as.client.AttestationClient;
import io.jans.as.client.AttestationRequest;
import io.jans.as.client.AttestationResponse;
import org.json.JSONObject;
import org.testng.annotations.Test;

import static org.testng.Assert.assertNull;

public class AttestationClientTest {

    @Test
    public void exec_requestFailsAfterEarlierSuccess_doesNotReturnEarlierResponse() {
        AttestationClient client = new AttestationClient("http://127.0.0.1:1/jans-auth/restv1/attestation");
        AttestationResponse earlier = new AttestationResponse(200);
        earlier.injectDataFromJson(new JSONObject().put("status", "affirming").toString());
        client.setResponse(earlier);

        AttestationResponse response = client.exec(AttestationRequest.challenge(new JSONObject().put("kty", "EC"), null, null));

        assertNull(response);
        assertNull(client.getResponse());
    }
}
