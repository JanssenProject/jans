/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.attestation.ws.rs;

import java.nio.charset.StandardCharsets;

import org.json.JSONException;
import org.json.JSONObject;
import org.slf4j.Logger;

import io.jans.as.model.attestation.AttestationConstants;
import io.jans.as.model.attestation.AttestationErrorResponseType;
import io.jans.as.model.common.FeatureFlagType;
import io.jans.as.model.configuration.AppConfiguration;
import io.jans.as.model.error.ErrorResponseFactory;
import io.jans.as.persistence.model.attestation.AttestationChallenge;
import io.jans.as.server.attestation.AttestationException;
import io.jans.as.server.attestation.AttestationOutcome;
import io.jans.as.server.attestation.AttestationService;
import io.jans.as.server.audit.ApplicationAuditLogger;
import io.jans.as.server.auth.DpopService;
import io.jans.as.server.model.audit.Action;
import io.jans.as.server.model.audit.OAuth2AuditLog;
import io.jans.as.server.model.common.ExecutionContext;
import io.jans.as.server.util.ServerUtil;
import jakarta.inject.Inject;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

/**
 * Attestation endpoint (hardware-anchored agent identity):
 * {@code POST /attestation/challenge} issues a single-use, key-bound nonce;
 * {@code POST /attestation} appraises the evidence and returns the verdict (200 for every verdict,
 * 503 {@code verifier_unavailable} when no verdict could be produced).
 */
@Path("/attestation")
public class AttestationRestWebServiceImpl {

    static final int MAX_CHALLENGE_REQUEST_BYTES = 16 * 1024;
    private static final int JSON_OVERHEAD_BYTES = 16 * 1024;

    @Inject
    private Logger log;

    @Inject
    private AppConfiguration appConfiguration;

    @Inject
    private ErrorResponseFactory errorResponseFactory;

    @Inject
    private AttestationService attestationService;

    @Inject
    private ApplicationAuditLogger applicationAuditLogger;

    @POST
    @Path("/challenge")
    @Produces({MediaType.APPLICATION_JSON})
    public Response challenge(String requestBody, @Context HttpServletRequest httpRequest, @Context HttpServletResponse httpResponse) {
        OAuth2AuditLog auditLog = new OAuth2AuditLog(ServerUtil.getIpAddress(httpRequest), Action.ATTESTATION_CHALLENGE);
        try {
            validateAvailable();
            JSONObject request = parse(requestBody, MAX_CHALLENGE_REQUEST_BYTES);
            auditLog.setClientId(request.optString(AttestationConstants.CLIENT_ID, null));

            JSONObject response = attestationService.createChallenge(request, ExecutionContext.of(httpRequest, httpResponse));
            auditLog.setSuccess(true);
            return json(Response.Status.OK.getStatusCode(), response);
        } catch (AttestationException e) {
            return error(e);
        } catch (WebApplicationException e) {
            throw e;
        } catch (Exception e) {
            log.error("Failed to create attestation challenge", e);
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR).build();
        } finally {
            applicationAuditLogger.sendMessage(auditLog);
        }
    }

    @POST
    @Produces({MediaType.APPLICATION_JSON})
    public Response attest(String requestBody, @Context HttpServletRequest httpRequest, @Context HttpServletResponse httpResponse) {
        OAuth2AuditLog auditLog = new OAuth2AuditLog(ServerUtil.getIpAddress(httpRequest), Action.ATTESTATION);
        try {
            validateAvailable();
            JSONObject request = parse(requestBody, appConfiguration.getAttestationMaxEvidenceBytes() + JSON_OVERHEAD_BYTES);
            auditLog.setClientId(request.optString(AttestationConstants.CLIENT_ID, null));

            Object evidence = request.opt(AttestationConstants.EVIDENCE);
            if (evidence != null && evidence.toString().getBytes(StandardCharsets.UTF_8).length > appConfiguration.getAttestationMaxEvidenceBytes()) {
                throw AttestationException.badRequest(AttestationErrorResponseType.EVIDENCE_TOO_LARGE, "evidence exceeds the maximum size");
            }

            AttestationOutcome outcome = attestationService.attest(request, httpRequest.getHeader(DpopService.DPOP),
                    ExecutionContext.of(httpRequest, httpResponse));
            auditLog.setSuccess(outcome.getStatus() == Response.Status.OK.getStatusCode());
            return json(outcome.getStatus(), outcome.getBody());
        } catch (AttestationException e) {
            return error(e);
        } catch (WebApplicationException e) {
            throw e;
        } catch (Exception e) {
            log.error("Failed to process attestation", e);
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR).build();
        } finally {
            applicationAuditLogger.sendMessage(auditLog);
        }
    }

    private void validateAvailable() {
        errorResponseFactory.validateFeatureEnabled(FeatureFlagType.ATTESTATION);
        if (!attestationService.isAvailable()) {
            log.error("Attestation endpoint requires SQL persistence (transactions and row locks)");
            throw new AttestationException(Response.Status.SERVICE_UNAVAILABLE.getStatusCode(), AttestationErrorResponseType.INVALID_REQUEST,
                    "The attestation endpoint is not available on this persistence backend");
        }
    }

    private JSONObject parse(String body, int maxBytes) {
        if (body == null || body.isEmpty()) {
            throw AttestationException.badRequest(AttestationErrorResponseType.INVALID_REQUEST, "Request body is empty");
        }
        if (body.length() > maxBytes || body.getBytes(StandardCharsets.UTF_8).length > maxBytes) {
            throw AttestationException.badRequest(AttestationErrorResponseType.EVIDENCE_TOO_LARGE, "Request body exceeds the maximum size");
        }
        try {
            return new JSONObject(body);
        } catch (JSONException e) {
            throw AttestationException.badRequest(AttestationErrorResponseType.INVALID_REQUEST, "Request body is not a JSON object");
        }
    }

    private Response error(AttestationException e) {
        JSONObject body = new JSONObject(errorResponseFactory.errorAsJson(e.getType(), null));
        body.put("error_description", e.getMessage());
        if (e.getReason() != null) {
            body.put(AttestationConstants.REASON, e.getReason());
        }
        AttestationChallenge fresh = e.getFreshChallenge();
        if (fresh != null) {
            JSONObject challenge = attestationService.challengeJson(fresh);
            for (String key : challenge.keySet()) {
                body.put(key, challenge.get(key));
            }
        }
        return json(e.getStatus(), body);
    }

    private static Response json(int status, JSONObject body) {
        return Response.status(status)
                .type(MediaType.APPLICATION_JSON_TYPE)
                .entity(body.toString())
                .cacheControl(ServerUtil.cacheControl(true, false))
                .header(DpopService.PRAGMA, DpopService.NO_CACHE)
                .build();
    }
}
