/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.trace;

import java.util.Map;

import org.apache.commons.lang3.StringUtils;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.jans.as.model.trace.AuthenticationTraceData;
import io.jans.as.trace.producer.TraceRecordContent;

/**
 * Builds the content of a successful AUTHENTICATION_EVENT: session pair, human principal and the event payload.
 * The record has no execution pair: it is session-scoped.
 */
public final class AuthenticationEventBuilder {

    public static final String EVENT_KIND = "AUTHENTICATION_EVENT";
    static final String OUTCOME_SUCCESS = "SUCCESS";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private AuthenticationEventBuilder() {
    }

    /**
     * @return the record content, or null when a value that Lock requires is missing
     */
    public static TraceRecordContent build(AuthenticationTraceData data, String issuer, Map<String, String> authMethodMapping) {
        if (data == null || StringUtils.isAnyBlank(data.getRecordId(), data.getSessionId(), data.getSubject(), issuer)) {
            return null;
        }
        final String authMethod = authMethod(data.getAcr(), authMethodMapping);
        if (StringUtils.isBlank(authMethod)) {
            return null;
        }

        final ObjectNode trace = MAPPER.createObjectNode();
        trace.put("session_id", data.getSessionId());
        trace.put("session_issuer", issuer);

        final ObjectNode principal = trace.putObject("subject").putObject("human_principal");
        principal.put("issuer", issuer);
        principal.put("sub", data.getSubject());

        final ObjectNode event = trace.putObject("event");
        event.put("outcome", OUTCOME_SUCCESS);
        event.put("auth_method", authMethod);
        if (StringUtils.isNotBlank(data.getAcr())) {
            event.put("acr", data.getAcr());
        }
        if (data.getAmr() != null && !data.getAmr().isEmpty()) {
            final ArrayNode amr = event.putArray("amr");
            data.getAmr().stream().filter(StringUtils::isNotBlank).forEach(amr::add);
            if (amr.isEmpty()) {
                event.remove("amr");
            }
        }
        return new TraceRecordContent(EVENT_KIND, data.getRecordId(), trace, null);
    }

    static String authMethod(String acr, Map<String, String> authMethodMapping) {
        if (StringUtils.isBlank(acr)) {
            return null;
        }
        final String mapped = authMethodMapping != null ? authMethodMapping.get(acr) : null;
        return StringUtils.isNotBlank(mapped) ? mapped : acr;
    }
}
