/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.trace;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

import org.apache.commons.lang3.StringUtils;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.jans.as.model.trace.ExecutionStartedTraceData;
import io.jans.as.trace.producer.TraceRecordContent;

final class ExecutionStartedEventBuilder {

    static final String EVENT_KIND = "EXECUTION_STARTED";
    private static final Pattern SHA256 = Pattern.compile("sha256:[0-9a-f]{64}");
    // Match Lock's rejection of compact JWS/JWE material in token references.
    private static final Pattern COMPACT_TOKEN = Pattern.compile(
            "[A-Za-z0-9_-]+\\.(?:[A-Za-z0-9_-]*\\.[A-Za-z0-9_-]+\\.)?[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+");
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;

    private ExecutionStartedEventBuilder() {
    }

    static boolean validContext(String issuer, String jti, ObjectNode binding, String clientId, String producerId) {
        return validIssuer(issuer) && shortString(clientId) && shortString(producerId)
                && shortString(binding.path("session_id").textValue()) && shortString(binding.path("subject").textValue())
                && shortString(binding.path("producer_id").textValue())
                && validJti(jti) && validJti(binding.path("id_token_jti").textValue());
    }

    static TraceRecordContent build(ExecutionPreparation.Snapshot snapshot, ExecutionStartedTraceData data,
                                    String producerId) {
        if (snapshot == null || data == null) {
            return null;
        }
        final String issuer = snapshot.pair.get("execution_authority");
        final String executionId = snapshot.pair.get("trace_execution_id");
        if (!issuer.equals(data.getAccessTokenIssuer()) || !snapshot.clientId.equals(data.getClientId())
                || !shortString(producerId) || data.getExpirationEpochSeconds() <= 0
                || data.getExpirationEpochSeconds() > 9_007_199_254_740_991L
                || data.getGrantedScopes() == null) {
            return null;
        }

        final String jti = data.getAccessTokenJti();
        final String fingerprint = data.getAccessTokenFingerprint();
        final ObjectNode issued = token(issuer, "access_token");
        if (jti != null && validJti(jti) && fingerprint == null) {
            issued.put("jti", jti);
        } else if (jti == null && validDigest(fingerprint)) {
            issued.put("fingerprint", fingerprint);
        } else {
            return null;
        }

        final ObjectNode trace = JSON.objectNode();
        trace.put("trace_execution_id", executionId).put("execution_authority", issuer);
        trace.put("session_id", snapshot.sessionId).put("session_issuer", issuer);
        trace.putObject("subject").put("workload_id", data.getClientId())
                .putObject("human_sponsor").put("issuer", issuer).put("sub", snapshot.subject);

        final ObjectNode event = trace.putObject("event");
        event.putArray("tokens").add(issued);
        final ObjectNode bootstrap = event.putObject("bootstrap");
        bootstrap.put("source_token_fingerprint", snapshot.digest);
        bootstrap.set("source_token_ref", token(issuer, "id-jag").put("jti", snapshot.idJagJti));
        bootstrap.set("upstream_token_ref", token(issuer, "id_token").put("jti", snapshot.idTokenJti));
        bootstrap.set("issued_token_ref", issued);
        final ObjectNode constraints = bootstrap.putObject("initial_capability_constraints");
        constraints.put("expiration", data.getExpirationEpochSeconds());
        if (!addValues(constraints, "capabilities", data.getGrantedScopes())
                || !addValues(constraints, "audiences", data.getAudiences())
                || !addValues(constraints, "resources", data.getResources())) {
            return null;
        }
        bootstrap.putObject("exchange_context")
                .put("grant_type", "urn:ietf:params:oauth:grant-type:jwt-bearer")
                .put("requested_token_type", "urn:ietf:params:oauth:token-type:access_token")
                .put("exchange_service_id", producerId);

        final ArrayNode parents = JSON.arrayNode();
        parents.addObject().put("producer_id", snapshot.producerId).put("record_id", snapshot.recordId)
                .put("relationship_type", "authenticated_by");
        return new TraceRecordContent(EVENT_KIND, UUID.randomUUID().toString(), trace, parents);
    }

    private static boolean addValues(ObjectNode constraints, String field, List<String> values) {
        if (values == null || values.isEmpty()) {
            return true;
        }
        if (values.stream().anyMatch(StringUtils::isBlank)) {
            return false;
        }
        values.forEach(constraints.putArray(field)::add);
        return true;
    }

    private static ObjectNode token(String issuer, String type) {
        return JSON.objectNode().put("issuer", issuer).put("token_type", type);
    }

    private static boolean shortString(String value) {
        return StringUtils.isNotBlank(value) && value.length() <= 255;
    }

    static boolean validJti(String value) {
        return StringUtils.isNotBlank(value) && value.length() <= 256 && !isCompactToken(value);
    }

    static boolean isCompactToken(String value) {
        return value.length() >= 20 && COMPACT_TOKEN.matcher(value).matches();
    }

    static boolean validDigest(String value) {
        return value != null && SHA256.matcher(value).matches();
    }

    private static boolean validIssuer(String issuer) {
        if (!shortString(issuer)) {
            return false;
        }
        try {
            URI uri = new URI(issuer);
            return uri.getHost() != null && ("https".equalsIgnoreCase(uri.getScheme())
                    || ("http".equalsIgnoreCase(uri.getScheme()) && "localhost".equalsIgnoreCase(uri.getHost())));
        } catch (URISyntaxException e) {
            return false;
        }
    }
}
