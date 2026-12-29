/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.trace.producer;

import java.time.Clock;
import java.util.Iterator;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Builds the unsigned record: envelope members around a {@link TraceRecordContent}. No I/O.
 * {@link TraceChainState#signAndAdvance(ObjectNode)} adds the chain position and the signature.
 */
public final class TraceEnvelope {

    /** trace.eat_profile required by Lock (TraceConstants.EAT_PROFILE). */
    public static final String EAT_PROFILE = "tag:jans.io,2026:trace-v1";

    static final String FIELD_RECORD_ID = "record_id";
    static final String FIELD_PRODUCER = "producer";
    static final String FIELD_KID = "kid";
    static final String FIELD_PRODUCER_CHAIN = "producer_chain";
    static final String FIELD_PRODUCER_ID = "producer_id";
    static final String FIELD_PRODUCER_INSTANCE_ID = "producer_instance_id";
    static final String FIELD_TRACE = "trace";
    static final String FIELD_EAT_PROFILE = "eat_profile";
    static final String FIELD_EVENT_KIND = "event_kind";
    static final String FIELD_SIGNED_AT = "signed_at";
    static final String FIELD_PARENT_RECORD_IDS = "parent_record_ids";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private TraceEnvelope() {
    }

    /**
     * @param producerId producer and producer_chain.producer_id
     * @param producerInstanceId producer_chain.producer_instance_id
     * @param kid alias of the signing key
     * @param clock source of trace.signed_at
     * @return the unsigned record
     */
    public static ObjectNode build(TraceRecordContent content, String producerId, String producerInstanceId,
            String kid, Clock clock) {
        ObjectNode record = MAPPER.createObjectNode();
        record.put(FIELD_RECORD_ID, content.getRecordId());
        record.put(FIELD_PRODUCER, producerId);
        record.put(FIELD_KID, kid);

        ObjectNode chain = record.putObject(FIELD_PRODUCER_CHAIN);
        chain.put(FIELD_PRODUCER_ID, producerId);
        chain.put(FIELD_PRODUCER_INSTANCE_ID, producerInstanceId);

        ObjectNode trace = record.putObject(FIELD_TRACE);
        Iterator<Map.Entry<String, JsonNode>> fields = content.getTrace().fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            trace.set(field.getKey(), field.getValue());
        }
        trace.put(FIELD_EAT_PROFILE, EAT_PROFILE);
        trace.put(FIELD_EVENT_KIND, content.getEventKind());
        trace.put(FIELD_SIGNED_AT, clock.instant().getEpochSecond());

        ArrayNode parents = content.getParentRecordIds();
        if (parents != null && !parents.isEmpty()) {
            record.set(FIELD_PARENT_RECORD_IDS, parents);
        }
        return record;
    }
}
