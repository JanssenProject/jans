/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.client;

import jakarta.ws.rs.HttpMethod;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.client.Invocation;
import org.apache.log4j.Logger;

import static io.jans.as.model.token.TokenRequestParam.DPOP;

/**
 * Client of the attestation endpoint. Use the {@code attestation_challenge_endpoint} URL for challenge requests and
 * the {@code attestation_endpoint} URL for evidence submission.
 */
public class AttestationClient extends BaseClient<AttestationRequest, AttestationResponse> {

    private static final Logger LOG = Logger.getLogger(AttestationClient.class);

    public AttestationClient(String url) {
        super(url);
    }

    @Override
    public String getHttpMethod() {
        return HttpMethod.POST;
    }

    public AttestationResponse exec(AttestationRequest request) {
        setRequest(request);
        return exec();
    }

    public AttestationResponse exec() {
        setResponse(null);
        initClient();

        Invocation.Builder clientRequest = webTarget.request();
        clientRequest.header("Content-Type", request.getContentType());

        try {
            if (request.getDpop() != null) {
                clientRequest.header(DPOP, request.getDpop().getEncodedJwt());
            }
            clientResponse = clientRequest.buildPost(Entity.json(request.asJson())).invoke();
            setResponse(new AttestationResponse(clientResponse));
        } catch (Exception e) {
            LOG.error(e.getMessage(), e);
        } finally {
            closeConnection();
        }

        return getResponse();
    }
}
