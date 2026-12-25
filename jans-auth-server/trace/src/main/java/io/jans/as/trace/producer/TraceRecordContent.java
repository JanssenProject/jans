/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.trace.producer;

import java.util.Objects;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * The event-specific part of one record, built in the request thread from plain values. The envelope members
 * (producer, producer_chain, kid, trace.eat_profile, trace.event_kind, trace.signed_at) and the signature are added
 * on the delivery thread.
 */
public final class TraceRecordContent {

    private final String eventKind;
    private final String recordId;
    private final ObjectNode trace;
    private final ArrayNode parentRecordIds;

    /**
     * @param eventKind trace.event_kind
     * @param recordId record_id, a UUID
     * @param trace members of the trace object other than eat_profile, event_kind and signed_at
     * @param parentRecordIds parent_record_ids, or null when the record has no parents
     */
    public TraceRecordContent(String eventKind, String recordId, ObjectNode trace, ArrayNode parentRecordIds) {
        this.eventKind = requireNonBlank(eventKind, "eventKind");
        this.recordId = requireNonBlank(recordId, "recordId");
        this.trace = Objects.requireNonNull(trace, "trace").deepCopy();
        this.parentRecordIds = parentRecordIds == null ? null : parentRecordIds.deepCopy();
    }

    public String getEventKind() {
        return eventKind;
    }

    public String getRecordId() {
        return recordId;
    }

    public ObjectNode getTrace() {
        return trace.deepCopy();
    }

    public ArrayNode getParentRecordIds() {
        return parentRecordIds == null ? null : parentRecordIds.deepCopy();
    }

    private static String requireNonBlank(String value, String name) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException(name + " is required");
        }
        return value;
    }
}
