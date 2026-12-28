/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.trace.producer;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.UUID;

import org.testng.annotations.Test;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.jans.lock.trace.crypto.bc.CanonicalHashes;
import io.jans.lock.trace.crypto.bc.Ed25519Verifier;
import io.jans.lock.trace.crypto.bc.JcsCanonicalizer;

/**
 * Records signed by this module verify with the code Lock uses (jans-core-trace-crypto-java), and the chain's
 * prev_record_hash equals Lock's content digest of the previous record.
 */
public class TraceLockVerificationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    public void signedRecordsVerifyWithLockCodeAndChainByLockDigest() throws Exception {
        KeyPair keyPair = TraceTestKeys.newKeyPair();
        Path dir = Files.createTempDirectory("auth-trace");
        TraceChainState chain = new TraceChainState(dir.resolve("trace-chain-state.json"), "jans-auth",
                new TraceSigner(keyPair.getPrivate()));
        Clock clock = Clock.fixed(Instant.parse("2026-12-25T10:00:00Z"), ZoneOffset.UTC);

        ObjectNode first = chain.signAndAdvance(TraceEnvelope.build(content("AUTHENTICATION_EVENT"), "jans-auth",
                "jans-auth", "auth-trace-1", clock));
        chain.acknowledgeGenesis();
        ObjectNode second = chain.signAndAdvance(TraceEnvelope.build(contentWithParent(first), "jans-auth",
                "jans-auth", "auth-trace-1", clock));

        Ed25519Verifier verifier = new Ed25519Verifier();
        for (ObjectNode record : new ObjectNode[] { first, second }) {
            ObjectNode parsed = (ObjectNode) MAPPER.readTree(record.toString());
            byte[] signed = JcsCanonicalizer.canonicalizeToUtf8(JcsCanonicalizer.withoutField(parsed, "signature"));
            byte[] signature = Base64.getUrlDecoder().decode(parsed.get("signature").asText());
            assertTrue(verifier.verify(keyPair.getPublic(), signed, signature));
            assertEquals(TraceCanonicalizer.canonicalString(parsed), JcsCanonicalizer.canonicalize(parsed));
        }

        assertEquals(first.path("producer_chain").path("sequence_number").asLong(), 1L);
        assertEquals(second.path("producer_chain").path("sequence_number").asLong(), 2L);
        assertEquals(second.path("producer_chain").path("prev_record_hash").asText(),
                CanonicalHashes.sha256PrefixedOfJcs(MAPPER.readTree(first.toString())));
        assertEquals(first.path("trace").path("signed_at").asLong(), 1798192800L);
        assertEquals(first.path("kid").asText(), "auth-trace-1");
        assertEquals(second.path("parent_record_ids").get(0).path("record_id").asText(),
                first.path("record_id").asText());
        TraceTestFiles.deleteRecursively(dir);
    }

    private static TraceRecordContent content(String eventKind) {
        ObjectNode trace = MAPPER.createObjectNode();
        trace.put("session_id", "sid-1");
        trace.put("session_issuer", "https://idp.example.org");
        ObjectNode subject = trace.putObject("subject").putObject("human_principal");
        subject.put("issuer", "https://idp.example.org");
        subject.put("sub", "7f3c9a");
        ObjectNode event = trace.putObject("event");
        event.put("outcome", "SUCCESS");
        event.put("auth_method", "passkey");
        event.putArray("amr").add("10");
        return new TraceRecordContent(eventKind, UUID.randomUUID().toString(), trace, null);
    }

    private static TraceRecordContent contentWithParent(ObjectNode parent) {
        TraceRecordContent base = content("EXECUTION_STARTED");
        ArrayNode parents = MAPPER.createArrayNode();
        ObjectNode ref = parents.addObject();
        ref.put("producer_id", "jans-auth");
        ref.put("record_id", parent.path("record_id").asText());
        ref.put("relationship_type", "authenticated_by");
        return new TraceRecordContent(base.getEventKind(), base.getRecordId(), base.getTrace(), parents);
    }
}
