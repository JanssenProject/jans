/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.attestation.ws.rs;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;
import static org.testng.Assert.expectThrows;

import org.json.JSONObject;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.testng.MockitoTestNGListener;
import org.slf4j.Logger;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Listeners;
import org.testng.annotations.Test;

import io.jans.as.model.attestation.AttestationErrorResponseType;
import io.jans.as.model.attestation.AttestationReason;
import io.jans.as.model.common.FeatureFlagType;
import io.jans.as.model.configuration.AppConfiguration;
import io.jans.as.model.error.ErrorResponseFactory;
import io.jans.as.persistence.model.attestation.AttestationChallenge;
import io.jans.as.server.attestation.AttestationException;
import io.jans.as.server.attestation.AttestationOutcome;
import io.jans.as.server.attestation.AttestationService;
import io.jans.as.server.audit.ApplicationAuditLogger;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;

@Listeners(MockitoTestNGListener.class)
public class AttestationRestWebServiceImplTest {

    @InjectMocks
    private AttestationRestWebServiceImpl endpoint;

    @Mock
    private Logger log;

    @Mock
    private AppConfiguration appConfiguration;

    @Mock
    private ErrorResponseFactory errorResponseFactory;

    @Mock
    private AttestationService attestationService;

    @Mock
    private ApplicationAuditLogger applicationAuditLogger;

    @Mock
    private HttpServletRequest httpRequest;

    @Mock
    private HttpServletResponse httpResponse;

    @BeforeMethod
    public void setUp() {
        lenient().when(attestationService.isAvailable()).thenReturn(true);
        lenient().when(appConfiguration.getAttestationMaxEvidenceBytes()).thenReturn(100);
        lenient().when(errorResponseFactory.errorAsJson(any(AttestationErrorResponseType.class), isNull()))
                .thenAnswer(invocation -> new JSONObject().put("error", invocation.getArgument(0).toString()).toString());
    }

    @Test
    public void attest_whenFeatureDisabled_isRejectedBeforeAnyWork() {
        doThrow(new WebApplicationException(Response.status(403).build())).when(errorResponseFactory)
                .validateFeatureEnabled(FeatureFlagType.ATTESTATION);

        WebApplicationException e = expectThrows(WebApplicationException.class,
                () -> endpoint.attest("{}", httpRequest, httpResponse));

        assertEquals(e.getResponse().getStatus(), 403);
        verify(attestationService, never()).attest(any(), any(), any());
        verify(applicationAuditLogger).sendMessage(any());
    }

    @Test
    public void challenge_whenPersistenceHasNoTransactions_is503() {
        when(attestationService.isAvailable()).thenReturn(false);

        Response response = endpoint.challenge("{}", httpRequest, httpResponse);

        assertEquals(response.getStatus(), 503);
    }

    @Test
    public void challenge_returnsServiceResponseWithNoStore() {
        when(attestationService.createChallenge(any(), any())).thenReturn(new JSONObject().put("challenge_id", "c1").put("nonce", "n"));

        Response response = endpoint.challenge("{\"attested_key\":\"x\"}", httpRequest, httpResponse);

        assertEquals(response.getStatus(), 200);
        assertEquals(new JSONObject(response.getEntity().toString()).getString("challenge_id"), "c1");
        assertTrue(response.getHeaderString("Cache-Control").contains("no-store"));
    }

    @Test
    public void challenge_oversizedBody_isRejected() {
        String body = "{\"x\":\"" + new String(new char[20_000]).replace('\0', 'a') + "\"}";

        Response response = endpoint.challenge(body, httpRequest, httpResponse);

        assertEquals(response.getStatus(), 400);
        verify(attestationService, never()).createChallenge(any(), any());
    }

    @Test
    public void attest_nonJsonBody_isInvalidRequest() {
        Response response = endpoint.attest("not json", httpRequest, httpResponse);

        assertEquals(response.getStatus(), 400);
        assertEquals(json(response).getString("error"), "invalid_request");
    }

    @Test
    public void attest_evidenceAboveLimit_isEvidenceTooLarge() {
        String evidence = new String(new char[150]).replace('\0', 'e');

        Response response = endpoint.attest(new JSONObject().put("evidence", evidence).toString(), httpRequest, httpResponse);

        assertEquals(response.getStatus(), 400);
        assertEquals(json(response).getString("error"), "evidence_too_large");
        verify(attestationService, never()).attest(any(), any(), any());
    }

    @Test
    public void attest_negativeVerdict_is200WithVerdictBody() {
        when(attestationService.attest(any(), any(), any()))
                .thenReturn(new AttestationOutcome(200, new JSONObject().put("status", "contraindicated"), null, false));

        Response response = endpoint.attest("{\"evidence\":\"x\"}", httpRequest, httpResponse);

        assertEquals(response.getStatus(), 200);
        assertEquals(json(response).getString("status"), "contraindicated");
    }

    @Test
    public void attest_verifierUnavailable_is503() {
        when(attestationService.attest(any(), any(), any()))
                .thenReturn(new AttestationOutcome(503, new JSONObject().put("error", "verifier_unavailable"), null, false));

        assertEquals(endpoint.attest("{}", httpRequest, httpResponse).getStatus(), 503);
    }

    @Test
    public void attest_passesDpopHeaderToService() {
        lenient().when(httpRequest.getHeader("DPoP")).thenReturn("proof");
        when(attestationService.attest(any(), eq("proof"), any())).thenReturn(new AttestationOutcome(200, new JSONObject(), null, false));

        assertEquals(endpoint.attest("{}", httpRequest, httpResponse).getStatus(), 200);
    }

    @Test
    public void attest_invalidChallenge_carriesReasonAndFreshChallenge() {
        AttestationChallenge fresh = new AttestationChallenge();
        when(attestationService.challengeJson(fresh)).thenReturn(new JSONObject().put("challenge_id", "fresh").put("nonce", "n2"));
        when(attestationService.attest(any(), any(), any())).thenThrow(new AttestationException(400,
                AttestationErrorResponseType.INVALID_CHALLENGE, "used", AttestationReason.CHALLENGE_USED, fresh));

        JSONObject body = json(endpoint.attest("{}", httpRequest, httpResponse));

        assertEquals(body.getString("error"), "invalid_challenge");
        assertEquals(body.getString("reason"), AttestationReason.CHALLENGE_USED);
        assertEquals(body.getString("challenge_id"), "fresh");
        assertEquals(body.getString("nonce"), "n2");
    }

    @Test
    public void attest_challengeInProgress_hasNoFreshChallenge() {
        when(attestationService.attest(any(), any(), any())).thenThrow(new AttestationException(400,
                AttestationErrorResponseType.INVALID_CHALLENGE, "busy", AttestationReason.CHALLENGE_IN_PROGRESS, null));

        JSONObject body = json(endpoint.attest("{}", httpRequest, httpResponse));

        assertEquals(body.getString("reason"), AttestationReason.CHALLENGE_IN_PROGRESS);
        assertFalse(body.has("challenge_id"));
        assertFalse(body.has("nonce"));
    }

    @Test
    public void attest_unexpectedFailure_is500WithoutVerdict() {
        when(attestationService.attest(any(), any(), any())).thenThrow(new IllegalStateException("db down"));

        Response response = endpoint.attest("{}", httpRequest, httpResponse);

        assertEquals(response.getStatus(), 500);
        verify(applicationAuditLogger).sendMessage(any());
    }

    private static JSONObject json(Response response) {
        return new JSONObject(response.getEntity().toString());
    }
}
