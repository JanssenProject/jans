/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 * Copyright (c) 2026, Janssen Project
 */
package io.jans.configapi.plugin.lock.service;

import java.io.IOException;
import java.net.URI;
import java.util.HashMap;
import java.util.Map;

import org.apache.http.Header;
import org.apache.http.HttpResponse;
import org.apache.http.util.EntityUtils;

import io.jans.configapi.core.service.ConfigHttpService;
import io.jans.model.net.HttpServiceResponse;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

@ApplicationScoped
public class TraceProxyService {

    @Inject
    ConfigHttpService configHttpService;

    /** Forward credentials only to the configured Lock endpoint, without following redirects. */
    public Response get(URI uri, String authorization) {
        Map<String, String> headers = new HashMap<>();
        headers.put(HttpHeaders.ACCEPT, MediaType.APPLICATION_JSON);
        if (authorization != null) {
            headers.put(HttpHeaders.AUTHORIZATION, authorization);
        }
        HttpServiceResponse result = configHttpService.executeGetWithoutRedirects(uri.toASCIIString(), headers);
        if (result == null || result.getHttpResponse() == null) {
            return Response.status(Response.Status.BAD_GATEWAY).build();
        }
        HttpResponse upstream = result.getHttpResponse();
        try {
            Response.ResponseBuilder response = Response.status(upstream.getStatusLine().getStatusCode());
            // Preserve the original JSON bytes, including error bodies and pagination envelopes.
            if (upstream.getEntity() != null) {
                response.entity(EntityUtils.toByteArray(upstream.getEntity()));
            }
            for (String name : new String[] { HttpHeaders.CONTENT_TYPE, HttpHeaders.WWW_AUTHENTICATE,
                    HttpHeaders.RETRY_AFTER }) {
                for (Header header : upstream.getHeaders(name)) {
                    response.header(name, header.getValue());
                }
            }
            return response.build();
        } catch (IOException ex) {
            return Response.status(Response.Status.BAD_GATEWAY).build();
        } finally {
            EntityUtils.consumeQuietly(upstream.getEntity());
        }
    }
}
