/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.fido2.service.audit.trace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.DoubleNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

class TraceCanonicalizerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static String fmt(double value) {
        return TraceCanonicalizer.canonicalString(DoubleNode.valueOf(value));
    }

    private static String canon(String json) throws Exception {
        return TraceCanonicalizer.canonicalString(MAPPER.readTree(json));
    }

    @Test
    void numbersFollowRfc8785Examples() {
        // Values from RFC 8785 section 3.2.2.3 and Appendix B
        assertEquals("0", fmt(0.0));
        assertEquals("0", fmt(-0.0));
        assertEquals("4.5", fmt(4.5));
        assertEquals("0.002", fmt(2e-3));
        assertEquals("0.000001", fmt(0.000001));
        assertEquals("1e-7", fmt(1e-7));
        assertEquals("1e+30", fmt(1e30));
        assertEquals("333333333.3333333", fmt(333333333.33333329));
        assertEquals("9007199254740992", fmt(9007199254740993.0));
        assertEquals("5e-324", fmt(Double.MIN_VALUE));
        assertEquals("1.7976931348623157e+308", fmt(Double.MAX_VALUE));
    }

    @Test
    void numbersInRecordsAreFormatted() throws Exception {
        assertEquals("{\"n\":1e+30}", canon("{\"n\":1E+30}"));
        assertEquals("{\"n\":9007199254740992}", canon("{\"n\":9007199254740993}"));
    }

    @Test
    void sortsMembersAndRemovesWhitespace() throws Exception {
        assertEquals("{\"a\":[true,null,\"x\"],\"b\":1}", canon("{ \"b\" : 1, \"a\" : [ true, null, \"x\" ] }"));
    }

    @Test
    void sortsNestedObjects() throws Exception {
        assertEquals("{\"o\":{\"a\":2,\"z\":1}}", canon("{\"o\":{\"z\":1,\"a\":2}}"));
    }

    @Test
    void escapesOnlyQuotesBackslashesAndControlCharacters() throws Exception {
        assertEquals("\"\\\"\\\\\\n\\r\\t\\b\\f\\u0001\\u001f/é\"",
                TraceCanonicalizer.canonicalString(MAPPER.getNodeFactory().textNode("\"\\\n\r\t\b\f\u0001\u001f/é")));
    }

    @Test
    void sortsByUtf16CodeUnits() throws Exception {
        // U+D83D (a surrogate) sorts before U+FF5E in UTF-16 code units, so the emoji key comes first
        assertEquals("{\"😀\":1,\"～\":2}", canon("{\"～\":2,\"😀\":1}"));
    }

    @Test
    void rejectsNonFiniteNumbers() {
        assertThrows(IllegalArgumentException.class, () -> fmt(Double.NaN));
        assertThrows(IllegalArgumentException.class, () -> fmt(Double.POSITIVE_INFINITY));
    }

    @Test
    void asymmetricPowerOfTwoUsesShortestRoundTripForm() {
        // 2^89: the lower neighbour at 16 digits does not round-trip, the upper one does (CodeRabbit regression)
        assertEquals("6.189700196426902e+26", fmt(Math.scalb(1.0, 89)));
    }

    @Test
    void rejectsUnpairedSurrogatesInValuesAndNames() {
        String lone = "\ud800";
        assertThrows(IllegalArgumentException.class,
                () -> TraceCanonicalizer.canonicalString(MAPPER.getNodeFactory().textNode(lone)));
        ObjectNode object = MAPPER.createObjectNode();
        object.put("\udc00", 1);
        assertThrows(IllegalArgumentException.class, () -> TraceCanonicalizer.canonicalString(object));
    }

    @Test
    void acceptsValidSurrogatePairs() {
        assertEquals("\"😀\"", TraceCanonicalizer.canonicalString(MAPPER.getNodeFactory().textNode("😀")));
    }
}
