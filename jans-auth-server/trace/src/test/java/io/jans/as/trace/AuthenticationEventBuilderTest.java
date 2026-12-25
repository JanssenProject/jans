/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.trace;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;

import java.util.Arrays;
import java.util.Collections;
import java.util.Date;

import org.testng.annotations.Test;

import com.fasterxml.jackson.databind.node.ObjectNode;

import io.jans.as.model.trace.AuthenticationTraceData;
import io.jans.as.trace.producer.TraceRecordContent;

public class AuthenticationEventBuilderTest {

    private static final String ISSUER = "https://as.example.org";

    private static AuthenticationTraceData data() {
        return new AuthenticationTraceData()
                .setRecordId("rec-1")
                .setSessionId("sid-1")
                .setSubject("sub-1")
                .setAcr("basic")
                .setAmr(Arrays.asList("10", "pwd"))
                .setAuthenticationTime(new Date());
    }

    @Test
    public void build_successRecordHasSessionPairPrincipalAndEvent() {
        TraceRecordContent content = AuthenticationEventBuilder.build(data(), ISSUER, Collections.singletonMap("basic", "password"));

        assertNotNull(content);
        assertEquals(content.getEventKind(), "AUTHENTICATION_EVENT");
        assertEquals(content.getRecordId(), "rec-1");
        assertNull(content.getParentRecordIds());

        ObjectNode trace = content.getTrace();
        assertEquals(trace.get("session_id").asText(), "sid-1");
        assertEquals(trace.get("session_issuer").asText(), ISSUER);
        assertFalse(trace.has("trace_execution_id"));
        assertFalse(trace.has("execution_authority"));
        assertEquals(trace.at("/subject/human_principal/issuer").asText(), ISSUER);
        assertEquals(trace.at("/subject/human_principal/sub").asText(), "sub-1");
        assertEquals(trace.at("/event/outcome").asText(), "SUCCESS");
        assertEquals(trace.at("/event/auth_method").asText(), "password");
        assertEquals(trace.at("/event/acr").asText(), "basic");
        assertEquals(trace.at("/event/amr").size(), 2);
        assertEquals(trace.at("/event/amr/1").asText(), "pwd");
    }

    @Test
    public void build_authMethodFallsBackToAcr() {
        TraceRecordContent content = AuthenticationEventBuilder.build(data(), ISSUER, null);

        assertEquals(content.getTrace().at("/event/auth_method").asText(), "basic");
    }

    @Test
    public void build_omitsEmptyAmr() {
        TraceRecordContent content = AuthenticationEventBuilder.build(data().setAmr(Collections.singletonList(" ")), ISSUER, null);

        assertFalse(content.getTrace().get("event").has("amr"));
    }

    @Test
    public void build_returnsNullWhenRequiredValueMissing() {
        assertNull(AuthenticationEventBuilder.build(null, ISSUER, null));
        assertNull(AuthenticationEventBuilder.build(data().setSubject(null), ISSUER, null));
        assertNull(AuthenticationEventBuilder.build(data().setSessionId(""), ISSUER, null));
        assertNull(AuthenticationEventBuilder.build(data().setAcr(null), ISSUER, null));
        assertNull(AuthenticationEventBuilder.build(data(), null, null));
    }
}
