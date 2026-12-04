/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.fido2.service.audit.trace;

import java.nio.charset.StandardCharsets;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.DoubleNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.jans.lock.trace.crypto.bc.JcsCanonicalizer;
import io.jans.lock.trace.crypto.bc.JcsException;

/**
 * RFC 8785 canonical form for TRACE records, delegating to the shared jans-core {@link JcsCanonicalizer}.
 *
 * <p>Every number is normalised to a double first. TRACE has always printed integers above 2^53 with the
 * ECMAScript rounding, whereas the core canonicalizer keeps their exact digits, so this keeps the TRACE output
 * unchanged. Canonicalization failures are reported as {@link IllegalArgumentException}, as before.
 */
public final class TraceCanonicalizer {

    private TraceCanonicalizer() {
    }

    /**
     * @param node JSON value to canonicalize
     * @return the RFC 8785 canonical form as UTF-8 bytes
     * @throws IllegalArgumentException if the value holds a non-finite number, an unpaired surrogate or an
     *         unsupported node type
     */
    public static byte[] canonicalBytes(JsonNode node) {
        return canonicalString(node).getBytes(StandardCharsets.UTF_8);
    }

    public static String canonicalString(JsonNode node) {
        try {
            return JcsCanonicalizer.canonicalize(node == null ? NullNode.getInstance() : doubles(node));
        } catch (JcsException e) {
            throw new IllegalArgumentException(e.getMessage(), e);
        }
    }

    private static JsonNode doubles(JsonNode node) {
        if (node.isNumber()) {
            return DoubleNode.valueOf(node.doubleValue());
        }
        if (node.isObject()) {
            ObjectNode out = JsonNodeFactory.instance.objectNode();
            for (var member : node.properties()) {
                out.set(member.getKey(), doubles(member.getValue()));
            }
            return out;
        }
        if (node.isArray()) {
            ArrayNode out = JsonNodeFactory.instance.arrayNode();
            for (JsonNode element : node) {
                out.add(doubles(element));
            }
            return out;
        }
        return node;
    }
}
