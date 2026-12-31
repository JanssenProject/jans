package io.jans.as.trace;

import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.enterprise.context.RequestScoped;

import java.util.Map;
import java.util.UUID;

/** CDI discards unconsumed evidence at the end of the request, including failed issuance. */
@RequestScoped
public class ExecutionPreparation {

    private Snapshot pending;

    synchronized Map<String, String> prepare(String issuer, String jti, ObjectNode binding, String clientId, String producerId) {
        if (!ExecutionStartedEventBuilder.validContext(issuer, jti, binding, clientId, producerId)) {
            pending = null;
            return Map.of();
        }
        pending = new Snapshot(issuer, jti, binding, clientId);
        return pending.pair;
    }

    synchronized Snapshot consume(Map<String, String> pair) {
        final Snapshot snapshot = pending;
        pending = null;
        return snapshot != null && snapshot.pair.equals(pair) ? snapshot : null;
    }

    static final class Snapshot {
        final Map<String, String> pair;
        final String clientId;
        final String idJagJti;
        final String digest;
        final String producerId;
        final String recordId;
        final String sessionId;
        final String subject;
        final long authTime;
        final String idTokenJti;

        // All three binding issuers have already been checked against execution_authority.
        private Snapshot(String issuer, String jti, ObjectNode binding, String clientId) {
            this.clientId = clientId;
            pair = Map.of("trace_execution_id", UUID.randomUUID().toString(), "execution_authority", issuer);
            idJagJti = jti;
            digest = binding.get("id_jag_digest").textValue();
            producerId = binding.get("producer_id").textValue();
            recordId = binding.get("record_id").textValue();
            sessionId = binding.get("session_id").textValue();
            subject = binding.get("subject").textValue();
            authTime = binding.get("auth_time").longValue();
            idTokenJti = binding.get("id_token_jti").textValue();
        }
    }
}
