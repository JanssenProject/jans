/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.trace;

import static org.testng.Assert.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.jans.as.model.trace.ExecutionStartedTraceData;
import io.jans.as.trace.producer.TraceRecordContent;

public class ExecutionStartedEventBuilderTest {

    private static final String ISSUER = "https://idp.example.org";
    private static final String DIGEST = "sha256:" + "0123456789abcdef".repeat(4);
    private ObjectNode binding;
    private ExecutionStartedTraceData data;

    @BeforeMethod
    public void setup() {
        binding = JsonNodeFactory.instance.objectNode().put("producer_id", "original").put("record_id", "parent")
                .put("session_id", "outside").put("subject", "alice").put("auth_time", 1700000000)
                .put("id_token_jti", "upstream").put("id_jag_digest", DIGEST);
        data = new ExecutionStartedTraceData().setClientId("agent").setAccessTokenIssuer(ISSUER)
                .setAccessTokenJti("issued").setExpirationEpochSeconds(1700000300)
                .setGrantedScopes(List.of("reports.read"));
    }

    private TraceRecordContent build(String issuer, String jti) {
        ExecutionPreparation request = new ExecutionPreparation();
        Map<String, String> pair = request.prepare(issuer, jti, binding, data.getClientId(), "jans-auth");
        data.setExecutionAttributes(pair);
        return ExecutionStartedEventBuilder.build(request.consume(pair), data, "jans-auth");
    }

    @Test
    public void lockBootstrapWithParentAndIssuedTokenIndex() {
        data.setResources(List.of("https://reports.example.org/reports"))
                .setAudiences(List.of("https://reports.example.org"))
                .setIdJag("raw-assertion").setAccessToken("raw-access").setScope("unapproved");
        TraceRecordContent record = build(ISSUER, "source");
        assertEquals(record.getEventKind(), "EXECUTION_STARTED");
        assertEquals(UUID.fromString(record.getRecordId()).version(), 4);
        ObjectNode trace = record.getTrace();
        assertEquals(trace.path("trace_execution_id").asText(), data.getExecutionAttributes().get("trace_execution_id"));
        assertEquals(trace.path("execution_authority").asText(), ISSUER);
        assertEquals(trace.path("session_id").asText(), "outside");
        assertEquals(trace.path("session_issuer").asText(), ISSUER);
        assertEquals(trace.at("/subject/workload_id").asText(), "agent");
        assertEquals(trace.at("/subject/human_sponsor/issuer").asText(), ISSUER);
        assertEquals(trace.at("/subject/human_sponsor/sub").asText(), "alice");
        assertEquals(record.getParentRecordIds().size(), 1);
        JsonNode parent = record.getParentRecordIds().get(0);
        assertEquals(parent.path("producer_id").asText(), "original");
        assertEquals(parent.path("record_id").asText(), "parent");
        assertEquals(parent.path("relationship_type").asText(), "authenticated_by");

        JsonNode bootstrap = trace.at("/event/bootstrap");
        assertEquals(bootstrap.path("source_token_fingerprint").asText(), DIGEST);
        checkRef(bootstrap.path("source_token_ref"), "id-jag", "source");
        checkRef(bootstrap.path("upstream_token_ref"), "id_token", "upstream");
        checkRef(bootstrap.path("issued_token_ref"), "access_token", "issued");
        assertEquals(trace.at("/event/tokens").size(), 1);
        assertEquals(trace.at("/event/tokens/0"), bootstrap.path("issued_token_ref"));
        JsonNode constraints = bootstrap.path("initial_capability_constraints");
        assertEquals(constraints.at("/capabilities/0").asText(), "reports.read");
        assertEquals(constraints.at("/resources/0").asText(), "https://reports.example.org/reports");
        assertEquals(constraints.at("/audiences/0").asText(), "https://reports.example.org");
        assertEquals(constraints.path("expiration").longValue(), 1700000300L);
        JsonNode context = bootstrap.path("exchange_context");
        assertEquals(context.path("grant_type").asText(), "urn:ietf:params:oauth:grant-type:jwt-bearer");
        assertEquals(context.path("requested_token_type").asText(), "urn:ietf:params:oauth:token-type:access_token");
        assertEquals(context.path("exchange_service_id").asText(), "jans-auth");
        for (String forbidden : List.of("decision", "invocation", "policy", "raw-", "unapproved")) {
            assertFalse(trace.toString().contains(forbidden));
        }
        assertNotEquals(build(ISSUER, "source").getRecordId(), record.getRecordId());
    }

    private void checkRef(JsonNode ref, String type, String jti) {
        assertEquals(ref.size(), 3);
        assertEquals(ref.path("issuer").asText(), ISSUER);
        assertEquals(ref.path("token_type").asText(), type);
        assertEquals(ref.path("jti").asText(), jti);
    }

    @Test
    public void fingerprintOnlyWhenJtiAbsent() {
        String digest = "sha256:" + "a".repeat(64);
        data.setAccessTokenFingerprint(digest);
        assertNull(build(ISSUER, "source"));
        data.setAccessTokenJti(null);
        JsonNode trace = build(ISSUER, "source").getTrace();
        JsonNode issued = trace.at("/event/bootstrap/issued_token_ref");
        assertFalse(issued.has("jti"));
        assertEquals(issued.path("fingerprint").asText(), digest);
        assertEquals(trace.at("/event/tokens/0"), issued);
        assertEquals(trace.at("/event/bootstrap/initial_capability_constraints").size(), 2);
        for (String invalid : new String[]{null, "raw", digest.toUpperCase(), digest + "a"}) {
            data.setAccessTokenFingerprint(invalid);
            assertNull(build(ISSUER, "source"));
        }
    }

    @Test
    public void lockLengthLimits() {
        String max = "x".repeat(255);
        String jti = max + "x";
        data.setClientId(max).setAccessTokenJti(jti);
        binding.put("subject", max).put("session_id", max).put("id_token_jti", jti);
        assertNotNull(build(ISSUER, jti));
        assertNull(build(ISSUER, jti + "x"));
        data.setAccessTokenJti(jti + "x");
        assertNull(build(ISSUER, jti));
        data.setAccessTokenJti(jti).setClientId(jti);
        assertNull(build(ISSUER, jti));
        data.setClientId(max);
        for (String key : List.of("session_id", "subject", "id_token_jti")) {
            JsonNode original = binding.get(key);
            binding.put(key, jti + "x");
            assertNull(build(ISSUER, jti));
            binding.set(key, original);
        }
        binding.putNull("subject");
        assertNull(build(ISSUER, jti));
    }

    @Test
    public void preparationChecksEachShortFieldBeforeReturningAPair() {
        String max = "x".repeat(255);
        String over = max + "x";
        String issuer = ISSUER + "/" + "x".repeat(254 - ISSUER.length());
        ExecutionPreparation request = new ExecutionPreparation();
        binding.put("session_id", max).put("subject", max).put("producer_id", max);
        Map<String, String> pair = request.prepare(issuer, "source", binding, max, max);
        assertEquals(pair.size(), 2);
        data.setClientId(max).setAccessTokenIssuer(issuer);
        assertNotNull(ExecutionStartedEventBuilder.build(request.consume(pair), data, max));
        for (String field : List.of("session_id", "subject", "producer_id")) {
            assertTrue(request.prepare(issuer, "source", binding.put(field, over), max, max).isEmpty(), field);
            binding.put(field, max);
        }
        assertTrue(request.prepare(issuer + "x", "source", binding, max, max).isEmpty());
        assertTrue(request.prepare("http://example.org", "source", binding, max, max).isEmpty());
        assertTrue(request.prepare(issuer, "source", binding, over, max).isEmpty());
        assertTrue(request.prepare(issuer, "source", binding, max, over).isEmpty());
    }

    @Test
    public void invalidIssuerOrGrant() {
        assertNull(build("https://other.example.org", "source"));
        for (String issuer : List.of("http://example.org", "bad uri", ISSUER + "/" + "x".repeat(255))) {
            data.setAccessTokenIssuer(issuer);
            assertNull(build(issuer, "source"));
        }
        data.setAccessTokenIssuer(ISSUER).setResources(List.of(" "));
        assertNull(build(ISSUER, "source"));
        data.setResources(null).setGrantedScopes(null);
        assertNull(build(ISSUER, "source"));
        data.setGrantedScopes(List.of()).setExpirationEpochSeconds(0);
        assertNull(build(ISSUER, "source"));
    }
}
