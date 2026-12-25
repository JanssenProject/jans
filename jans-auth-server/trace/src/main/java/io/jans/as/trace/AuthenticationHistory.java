/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.trace;

import java.io.IOException;
import java.util.Date;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * History of the authentications of one session (AUTH-13), kept in the session attribute {@value #ATTRIBUTE} as a
 * JSON list of {@code {record_id, auth_time}}. {@code auth_time} is in seconds of the epoch, the unit of the
 * id_token claim.
 */
public final class AuthenticationHistory {

    public static final String ATTRIBUTE = "trace_auth_records";
    public static final int MAX_ENTRIES = 10;

    static final String RECORD_ID = "record_id";
    static final String AUTH_TIME = "auth_time";

    private static final Logger log = LoggerFactory.getLogger(AuthenticationHistory.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private AuthenticationHistory() {
    }

    public static long epochSeconds(Date date) {
        return Math.floorDiv(date.getTime(), 1000L);
    }

    /**
     * Appends one authentication and keeps only the last {@value #MAX_ENTRIES} entries.
     */
    public static void append(Map<String, String> sessionAttributes, String recordId, Date authenticationTime) {
        final ArrayNode entries = read(sessionAttributes);
        final ObjectNode entry = entries.addObject();
        entry.put(RECORD_ID, recordId);
        entry.put(AUTH_TIME, epochSeconds(authenticationTime));
        while (entries.size() > MAX_ENTRIES) {
            entries.remove(0);
        }
        sessionAttributes.put(ATTRIBUTE, entries.toString());
    }

    /**
     * @return the record_id of the last authentication with this {@code auth_time}, or null
     */
    public static String findRecordId(Map<String, String> sessionAttributes, Date authenticationTime) {
        if (sessionAttributes == null || authenticationTime == null) {
            return null;
        }
        final long authTime = epochSeconds(authenticationTime);
        final ArrayNode entries = read(sessionAttributes);
        for (int i = entries.size() - 1; i >= 0; i--) {
            final JsonNode entry = entries.get(i);
            if (entry.path(AUTH_TIME).canConvertToLong() && entry.path(AUTH_TIME).asLong() == authTime
                    && entry.path(RECORD_ID).isTextual()) {
                return entry.get(RECORD_ID).asText();
            }
        }
        return null;
    }

    private static ArrayNode read(Map<String, String> sessionAttributes) {
        final String value = sessionAttributes != null ? sessionAttributes.get(ATTRIBUTE) : null;
        if (value == null || value.isEmpty()) {
            return MAPPER.createArrayNode();
        }
        try {
            final JsonNode node = MAPPER.readTree(value);
            if (node != null && node.isArray()) {
                return (ArrayNode) node;
            }
        } catch (IOException e) {
            log.debug("Session attribute {} is not valid JSON, starting a new history", ATTRIBUTE, e);
        }
        log.warn("Session attribute {} is not a JSON list, starting a new history", ATTRIBUTE);
        return MAPPER.createArrayNode();
    }
}
