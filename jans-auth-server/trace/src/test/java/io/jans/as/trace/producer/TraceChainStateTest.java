/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.trace.producer;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotEquals;
import static org.testng.Assert.assertThrows;
import static org.testng.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

public class TraceChainStateTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private TraceSigner signer;
    private Path stateFile;

    @BeforeMethod
    public void setUp() throws Exception {
        signer = new TraceSigner(TraceTestKeys.newKeyPair().getPrivate());
        stateFile = Files.createTempDirectory("auth-trace-chain").resolve("trace-chain-state.json");
    }

    @Test
    public void firstObservedStartsAtOneAndAdvances() {
        TraceChainState chain = new TraceChainState(stateFile, "jans-auth", signer);
        ObjectNode first = chain.signAndAdvance(record());
        chain.acknowledgeGenesis();
        ObjectNode second = chain.signAndAdvance(record());

        assertEquals(first.path("producer_chain").path("sequence_number").asLong(), 1L);
        assertEquals(first.path("producer_chain").path("prev_record_hash").asText(), TraceChainState.ZERO_HASH);
        assertEquals(second.path("producer_chain").path("sequence_number").asLong(), 2L);
        assertEquals(second.path("producer_chain").path("prev_record_hash").asText(),
                TraceHashes.sha256Prefixed(TraceCanonicalizer.canonicalBytes(first)));
        assertEquals(first.path("producer_chain").path("producer_chain_id").asText(), chain.getChainId());
        assertTrue(first.hasNonNull("signature"));
    }

    @Test
    public void restartResumesSavedChain() {
        TraceChainState chain = new TraceChainState(stateFile, "jans-auth", signer);
        ObjectNode first = chain.signAndAdvance(record());

        TraceChainState resumed = new TraceChainState(stateFile, "jans-auth", signer);
        assertEquals(resumed.getPendingGenesis(), first.toString());
        assertThrows(IllegalStateException.class, () -> resumed.signAndAdvance(record()));
        resumed.acknowledgeGenesis();
        ObjectNode second = resumed.signAndAdvance(record());

        assertEquals(resumed.getChainId(), chain.getChainId());
        assertEquals(second.path("producer_chain").path("sequence_number").asLong(), 2L);
        assertEquals(second.path("producer_chain").path("prev_record_hash").asText(),
                TraceHashes.sha256Prefixed(TraceCanonicalizer.canonicalBytes(first)));
    }

    @Test
    public void firstObservedNodesWithSeparateStateKeepIndependentPendingGenesis() {
        TraceChainState first = new TraceChainState(stateFile, "jans-auth", signer);
        Path secondFile = stateFile.resolveSibling("node-b-state.json");
        TraceChainState second = new TraceChainState(secondFile, "jans-auth", signer);
        String firstGenesis = first.signAndAdvance(record()).toString();
        String secondGenesis = second.signAndAdvance(record()).toString();

        assertNotEquals(first.getChainId(), second.getChainId());
        assertEquals(new TraceChainState(stateFile, "jans-auth", signer).getPendingGenesis(), firstGenesis);
        assertEquals(new TraceChainState(secondFile, "jans-auth", signer).getPendingGenesis(), secondGenesis);
    }

    @Test
    public void otherNodeStateStartsNewChain() {
        TraceChainState chain = new TraceChainState(stateFile, "jans-auth-a", signer);
        chain.signAndAdvance(record());

        TraceChainState other = new TraceChainState(stateFile, "jans-auth-b", signer);
        assertNotEquals(other.getChainId(), chain.getChainId());
        assertEquals(other.getNextSequence(), 1L);
    }

    @Test
    public void preRegisteredWithoutStateFails() {
        assertThrows(IllegalStateException.class, () -> new TraceChainState(stateFile, "jans-auth", signer, true));
        assertFalse(Files.exists(stateFile));
    }

    @Test
    public void preRegisteredUsesOperatorChain() throws Exception {
        String state = "{\"node_id\":\"jans-auth\",\"producer_chain_id\":\"chain-registered-1\",\"next_sequence\":1,"
                + "\"prev_record_hash\":\"" + TraceChainState.ZERO_HASH + "\"}";
        Files.write(stateFile, state.getBytes(StandardCharsets.UTF_8));

        TraceChainState chain = new TraceChainState(stateFile, "jans-auth", signer, true);
        ObjectNode first = chain.signAndAdvance(record());

        assertEquals(first.path("producer_chain").path("producer_chain_id").asText(), "chain-registered-1");
        assertEquals(first.path("producer_chain").path("sequence_number").asLong(), 1L);
        JsonNode saved = MAPPER.readTree(stateFile.toFile());
        assertEquals(saved.path("next_sequence").asLong(), 2L);
    }

    @AfterMethod
    public void cleanUp() throws Exception {
        TraceTestFiles.deleteRecursively(stateFile.getParent());
    }

    private static ObjectNode record() {
        ObjectNode record = MAPPER.createObjectNode();
        record.put("record_id", UUID.randomUUID().toString());
        record.put("producer", "jans-auth");
        ObjectNode chain = record.putObject("producer_chain");
        chain.put("producer_id", "jans-auth");
        chain.put("producer_instance_id", "jans-auth");
        record.putObject("trace").put("event_kind", "AUTHENTICATION_EVENT");
        return record;
    }
}
