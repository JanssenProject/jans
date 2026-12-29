/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.trace.producer;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.UUID;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;

/**
 * Per-node TRACE hash chain: producer_chain_id, sequence_number and prev_record_hash.
 *
 * <p>{@link #signAndAdvance(ObjectNode)} is the only way to move the chain. Under one lock it builds the
 * producer_chain member, signs the record, persists the next state, and only then returns the signed record.
 * Consequences:
 * <ul>
 * <li>A signer failure leaves the state unchanged.</li>
 * <li>A persistence failure releases no record, so the same sequence number is reissued after restart. A crash
 * after persistence can leave a gap for later records. A first-observed genesis is retained until Lock accepts it.</li>
 * </ul>
 *
 * <p>The first record of a chain has sequence_number 1 and the all-zero prev_record_hash. Lock rejects any other
 * genesis position. Restart resumes the saved chain when its state is usable. Otherwise it starts a new chain with
 * a new producer_chain_id and, if the previous chain id for this node is still known, a chain_link on its genesis.
 *
 * <p>Sequence numbers never exceed {@code 2^53 - 1}, the JSON safe-integer limit that Lock accepts. When a chain is
 * exhausted, the next record starts a new chain linked to it.
 *
 * <p>With pre-registered genesis this class never starts a chain: Lock would reject one it does not know. The operator
 * registers a chain on Lock and writes it to the state file. Without a usable state, or when the chain is exhausted,
 * it throws and leaves the file unchanged.
 *
 * <p>Single owner: one instance must own a given state file for its lifetime. Two live instances on the same file
 * can each resume the same snapshot and sign the same sequence numbers for different records. The class does not
 * take a file lock; {@link TraceEmitter} creates exactly one instance per state file.
 */
public final class TraceChainState {

    static final String ZERO_HASH = "sha256:" + "0".repeat(64);

    /** Largest sequence_number Lock accepts: 2^53 - 1. */
    static final long MAX_SEQUENCE = (1L << 53) - 1;

    private static final String PRODUCER_CHAIN = "producer_chain";
    private static final String PRODUCER_CHAIN_ID = "producer_chain_id";
    private static final String SEQUENCE_NUMBER = "sequence_number";
    private static final String PREV_RECORD_HASH = "prev_record_hash";
    private static final String CHAIN_LINK = "chain_link";
    private static final String PREV_PRODUCER_CHAIN_ID = "prev_producer_chain_id";
    private static final String SIGNATURE = "signature";
    private static final String NODE_ID = "node_id";
    private static final String NEXT_SEQUENCE = "next_sequence";
    private static final String CHAIN_LINK_PREVIOUS = "chain_link_previous";
    private static final String PENDING_GENESIS = "pending_genesis";

    private static final Pattern SHA256_PREFIXED = Pattern.compile("sha256:[0-9a-f]{64}");
    private static final ObjectMapper MAPPER = new ObjectMapper();
    /** Rejects concatenated snapshots: trailing content after the first JSON value is an error. */
    private static final ObjectMapper STATE_READER = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    /** Writes the state file. Replaceable in tests to simulate a failed or interrupted write. */
    interface StateWriter {
        void write(Path target, byte[] bytes) throws IOException;
    }

    private final TraceSigner signer;
    private final Path stateFile;
    private final String nodeId;
    private final StateWriter writer;
    private final boolean preRegistered;

    // Guarded by "this".
    private String chainId;
    private long nextSequence;
    private String prevRecordHash;
    private String chainLinkPrevious;
    private String pendingGenesis;
    private String pendingDestination;
    private String pendingKeyId;

    /**
     * @param stateFile file that holds the chain state for this node
     * @param nodeId node identifier, the producer instance id
     * @param signer Ed25519 TRACE signer
     */
    public TraceChainState(Path stateFile, String nodeId, TraceSigner signer) {
        this(stateFile, nodeId, signer, false);
    }

    /**
     * @param preRegistered true to use only a chain already in the state file, never a generated one
     * @throws IllegalStateException if preRegistered is true and the state file holds no usable chain for this node
     */
    public TraceChainState(Path stateFile, String nodeId, TraceSigner signer, boolean preRegistered) {
        this(stateFile, nodeId, signer, TraceChainState::writeAtomically, preRegistered);
    }

    TraceChainState(Path stateFile, String nodeId, TraceSigner signer, StateWriter writer) {
        this(stateFile, nodeId, signer, writer, false);
    }

    private TraceChainState(Path stateFile, String nodeId, TraceSigner signer, StateWriter writer,
            boolean preRegistered) {
        if (stateFile == null || nodeId == null || nodeId.isEmpty() || signer == null || writer == null) {
            throw new IllegalArgumentException("stateFile, nodeId, signer and writer are required");
        }
        this.stateFile = stateFile;
        this.nodeId = nodeId;
        this.signer = signer;
        this.writer = writer;
        this.preRegistered = preRegistered;
        load();
    }

    /**
     * Signs the record and advances the chain. Adds or replaces producer_chain (producer_chain_id, sequence_number,
     * prev_record_hash, and chain_link on a genesis record when known) and signature. The caller's producer_id and
     * producer_instance_id are kept.
     *
     * @param unsigned unsigned record; it is not modified
     * @return a signed copy of the record
     * @throws IllegalStateException if signing or persisting fails; the chain does not advance
     */
    public synchronized ObjectNode signAndAdvance(ObjectNode unsigned) {
        return signAndAdvance(unsigned, null);
    }

    synchronized ObjectNode signAndAdvance(ObjectNode unsigned, String destination) {
        if (pendingGenesis != null) {
            throw new IllegalStateException("TRACE genesis is awaiting delivery");
        }
        if (nextSequence > MAX_SEQUENCE) {
            // Exhausted: the last record of the old chain was signed at MAX_SEQUENCE. Start a linked chain first.
            startChain(chainId);
        }
        ObjectNode signed = unsigned.deepCopy();
        signed.remove(SIGNATURE);
        ObjectNode chain = chainOf(signed);
        chain.put(PRODUCER_CHAIN_ID, chainId);
        chain.put(SEQUENCE_NUMBER, nextSequence);
        chain.put(PREV_RECORD_HASH, prevRecordHash);
        if (nextSequence == 1 && chainLinkPrevious != null) {
            chain.putObject(CHAIN_LINK).put(PREV_PRODUCER_CHAIN_ID, chainLinkPrevious);
        } else {
            chain.remove(CHAIN_LINK);
        }

        signed.put(SIGNATURE, signer.sign(signed));
        String digest = TraceHashes.sha256Prefixed(TraceCanonicalizer.canonicalBytes(signed));

        // Checkpoint the exact wire representation and the next sequence together.
        String genesis = nextSequence == 1 && !preRegistered ? signed.toString() : null;
        pendingDestination = destination;
        pendingKeyId = text(signed, TraceEnvelope.FIELD_KID);
        persist(chainId, nextSequence + 1, digest, null, genesis);
        pendingGenesis = genesis;
        nextSequence++;
        prevRecordHash = digest;
        chainLinkPrevious = null;
        return signed;
    }

    public synchronized String getPendingGenesis() {
        return pendingGenesis;
    }

    synchronized boolean matchesDestination(String destination) {
        return destination.equals(pendingDestination);
    }

    synchronized boolean recoverRejectedGenesis(String currentKeyId) {
        if (preRegistered || pendingGenesis == null || pendingKeyId == null || pendingKeyId.equals(currentKeyId)) {
            return false;
        }
        // Lock may never have registered the previous chain, so a link to it could be invalid.
        startChain(null);
        pendingGenesis = null;
        return true;
    }

    public synchronized void acknowledgeGenesis() {
        if (pendingGenesis != null) {
            persist(chainId, nextSequence, prevRecordHash, chainLinkPrevious, null);
            pendingGenesis = null;
        }
    }

    /** @return the current producer_chain_id (for tests and diagnostics) */
    public synchronized String getChainId() {
        return chainId;
    }

    /** @return the sequence number the next record will receive */
    public synchronized long getNextSequence() {
        return nextSequence;
    }

    /** Returns the producer_chain object of the record, creating it when absent or not an object. */
    private static ObjectNode chainOf(ObjectNode record) {
        JsonNode existing = record.get(PRODUCER_CHAIN);
        return existing instanceof ObjectNode ? (ObjectNode) existing : record.putObject(PRODUCER_CHAIN);
    }

    private void load() {
        JsonNode saved = readSaved();
        boolean sameNode = saved != null && nodeId.equals(text(saved, NODE_ID));
        if (sameNode && isUsable(saved)) {
            chainId = text(saved, PRODUCER_CHAIN_ID);
            nextSequence = saved.get(NEXT_SEQUENCE).asLong();
            prevRecordHash = text(saved, PREV_RECORD_HASH);
            chainLinkPrevious = validChainIdOrNull(text(saved, CHAIN_LINK_PREVIOUS));
            if (saved.has(PENDING_GENESIS)) {
                pendingGenesis = loadPendingGenesis(saved);
            }
            return;
        }
        // Unusable state: start a new chain. Link to the previous one only when it is still known for this node.
        startChain(sameNode ? validChainIdOrNull(text(saved, PRODUCER_CHAIN_ID)) : null);
    }

    /** Starts a new chain at sequence 1 and persists it before memory changes. */
    private void startChain(String previous) {
        if (preRegistered) {
            throw new IllegalStateException("TRACE chain genesis is pre_registered, but " + stateFile
                    + " holds no usable chain for producer " + nodeId
                    + "; register a chain on Lock and write it to that file");
        }
        String newChainId = "chain-" + UUID.randomUUID();
        persist(newChainId, 1, ZERO_HASH, previous, null);
        chainId = newChainId;
        nextSequence = 1;
        prevRecordHash = ZERO_HASH;
        chainLinkPrevious = previous;
    }

    /**
     * @return the saved state, or null when there is no file (absence) or its contents are malformed
     * @throws IllegalStateException when the file exists but cannot be read; the file is left untouched
     */
    private JsonNode readSaved() {
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(stateFile);
        } catch (NoSuchFileException e) {
            return null;
        } catch (IOException e) {
            throw new IllegalStateException("TRACE chain state could not be read; the file was left unchanged", e);
        }
        try {
            return STATE_READER.readTree(bytes);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static boolean isUsable(JsonNode saved) {
        String id = text(saved, PRODUCER_CHAIN_ID);
        JsonNode next = saved.get(NEXT_SEQUENCE);
        String prev = text(saved, PREV_RECORD_HASH);
        if (validChainIdOrNull(id) == null || !isValidSequence(next)) {
            return false;
        }
        if (prev == null || !SHA256_PREFIXED.matcher(prev).matches()) {
            return false;
        }
        // The zero hash is the prev_record_hash of a genesis record, and only of one.
        return (next.asLong() == 1) == ZERO_HASH.equals(prev);
    }

    /** A sequence is an integral JSON number in [1, MAX_SEQUENCE]. */
    private static boolean isValidSequence(JsonNode next) {
        return next != null && next.isIntegralNumber() && next.canConvertToLong()
                && next.asLong() >= 1 && next.asLong() <= MAX_SEQUENCE;
    }

    /** @return the id when it is non-empty and encodes as canonical JSON (no unpaired surrogate), otherwise null */
    private static String validChainIdOrNull(String id) {
        if (id == null || id.isEmpty()) {
            return null;
        }
        try {
            TraceCanonicalizer.canonicalBytes(TextNode.valueOf(id));
            return id;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isTextual() ? value.asText() : null;
    }

    private String loadPendingGenesis(JsonNode saved) {
        String wireRecord = text(saved, PENDING_GENESIS);
        try {
            JsonNode genesis = wireRecord != null ? STATE_READER.readTree(wireRecord) : null;
            if (genesis != null && genesis.isObject() && nextSequence == 2) {
                JsonNode chain = genesis.path(PRODUCER_CHAIN);
                if (chainId.equals(text(chain, PRODUCER_CHAIN_ID)) && chain.path(SEQUENCE_NUMBER).asLong() == 1
                        && ZERO_HASH.equals(text(chain, PREV_RECORD_HASH))
                        && prevRecordHash.equals(TraceHashes.sha256Prefixed(TraceCanonicalizer.canonicalBytes(genesis)))) {
                    pendingDestination = text(saved, "pending_destination");
                    pendingKeyId = text(genesis, TraceEnvelope.FIELD_KID);
                    return wireRecord;
                }
            }
        } catch (IOException | IllegalArgumentException e) {
            throw new IllegalStateException("Invalid pending TRACE genesis in the chain state", e);
        }
        throw new IllegalStateException("Pending TRACE genesis does not match the chain state");
    }

    private void persist(String chain, long next, String prev, String link, String genesis) {
        ObjectNode state = MAPPER.createObjectNode();
        state.put(NODE_ID, nodeId);
        state.put(PRODUCER_CHAIN_ID, chain);
        state.put(NEXT_SEQUENCE, next);
        state.put(PREV_RECORD_HASH, prev);
        if (link != null) {
            state.put(CHAIN_LINK_PREVIOUS, link);
        }
        if (genesis != null) {
            state.put(PENDING_GENESIS, genesis);
            if (pendingDestination != null) {
                state.put("pending_destination", pendingDestination);
            }
        }
        try {
            writer.write(stateFile, MAPPER.writeValueAsBytes(state));
        } catch (IOException e) {
            throw new IllegalStateException("TRACE chain state could not be persisted", e);
        }
    }

    static void writeAtomically(Path target, byte[] bytes) throws IOException {
        Path dir = target.toAbsolutePath().getParent();
        Files.createDirectories(dir);
        Path tmp = Files.createTempFile(dir, target.getFileName().toString(), ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(tmp, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
            // No non-atomic fallback: if the move is not atomic, the error propagates and the target is untouched.
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | RuntimeException e) {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException cleanupFailure) {
                e.addSuppressed(cleanupFailure);
            }
            throw e;
        }
        syncDirectory(dir);
    }

    /**
     * Best-effort: forces the directory entry so the rename survives power loss. Opening a directory for force is not
     * supported on Windows, so there this step is skipped and the stronger guarantee does not hold. The rename has
     * already happened when this runs, so a failure here is not reported.
     */
    private static void syncDirectory(Path dir) {
        try (FileChannel channel = FileChannel.open(dir, StandardOpenOption.READ)) {
            channel.force(true);
        } catch (IOException e) {
            // Not supported on this platform, or the directory could not be synced. Nothing to undo.
        }
    }
}
