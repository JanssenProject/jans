/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 * Copyright (c) 2026, Janssen Project
 */
package io.jans.configapi.plugin.lock.service;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.util.HashMap;
import java.util.Map;

import org.apache.http.Header;
import org.apache.http.HttpEntity;
import org.apache.http.HttpResponse;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import io.jans.configapi.core.service.ConfigHttpService;
import io.jans.model.net.HttpServiceResponse;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

@ApplicationScoped
public class TraceProxyService {

    private static final int DEFAULT_MAX_RESPONSE_BYTES = 32 * 1024 * 1024;

    @Inject
    ConfigHttpService configHttpService;

    @Inject
    @ConfigProperty(name = "lock.trace.proxy.max-response-bytes", defaultValue = "" + DEFAULT_MAX_RESPONSE_BYTES)
    int maxResponseBytes = DEFAULT_MAX_RESPONSE_BYTES;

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
            HttpEntity entity = upstream.getEntity();
            if (entity != null) {
                int limit = maxResponseBytes > 0 ? maxResponseBytes : DEFAULT_MAX_RESPONSE_BYTES;
                if (entity.getContentLength() > limit) {
                    return rejectResponse(result);
                }
                InputStream content = entity.getContent();
                byte[] body = content.readNBytes(limit);
                if (body.length == limit && content.read() != -1) {
                    return rejectResponse(result);
                }
                content.close();
                response.entity(body);
            }
            for (String name : new String[] { HttpHeaders.CONTENT_TYPE, HttpHeaders.WWW_AUTHENTICATE,
                    HttpHeaders.RETRY_AFTER, HttpHeaders.CACHE_CONTROL, "Pragma" }) {
                for (Header header : upstream.getHeaders(name)) {
                    response.header(name, header.getValue());
                }
            }
            return response.build();
        } catch (IOException ex) {
            return rejectResponse(result);
        }
    }

    private Response rejectResponse(HttpServiceResponse result) {
        // Abort instead of draining a response whose size is unknown.
        result.getHttpRequest().abort();
        return Response.status(Response.Status.BAD_GATEWAY).build();
    }
}
