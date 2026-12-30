/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.trace;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

import java.util.Date;
import java.util.HashMap;
import java.util.Map;

import org.testng.annotations.Test;

public class AuthenticationHistoryTest {

    @Test
    public void findRecordId_matchesSecondsNotMilliseconds() {
        Map<String, String> attributes = new HashMap<>();
        AuthenticationHistory.append(attributes, "r1", new Date(1_700_000_000_123L));

        assertEquals(AuthenticationHistory.findRecordId(attributes, new Date(1_700_000_000_999L)), "r1");
        assertNull(AuthenticationHistory.findRecordId(attributes, new Date(1_700_000_001_000L)));
    }

    @Test
    public void findRecordId_reauthenticationInSameSessionPointsToItsOwnRecord() {
        Map<String, String> attributes = new HashMap<>();
        AuthenticationHistory.append(attributes, "first", new Date(1_700_000_000_000L));
        AuthenticationHistory.append(attributes, "second", new Date(1_700_000_100_000L));

        assertEquals(AuthenticationHistory.findRecordId(attributes, new Date(1_700_000_000_000L)), "first");
        assertEquals(AuthenticationHistory.findRecordId(attributes, new Date(1_700_000_100_000L)), "second");
    }

    @Test
    public void findRecordId_sameSecondReturnsLatest() {
        Map<String, String> attributes = new HashMap<>();
        AuthenticationHistory.append(attributes, "first", new Date(1_700_000_000_100L));
        AuthenticationHistory.append(attributes, "second", new Date(1_700_000_000_900L));

        assertEquals(AuthenticationHistory.findRecordId(attributes, new Date(1_700_000_000_000L)), "second");
    }

    @Test
    public void append_keepsOnlyLastEntries() {
        Map<String, String> attributes = new HashMap<>();
        for (int i = 0; i < AuthenticationHistory.MAX_ENTRIES + 3; i++) {
            AuthenticationHistory.append(attributes, "r" + i, new Date(1_700_000_000_000L + i * 1000L));
        }

        assertNull(AuthenticationHistory.findRecordId(attributes, new Date(1_700_000_000_000L)));
        assertEquals(AuthenticationHistory.findRecordId(attributes, new Date(1_700_000_003_000L)), "r3");
        assertEquals(AuthenticationHistory.findRecordId(attributes, new Date(1_700_000_012_000L)), "r12");
    }

    @Test
    public void append_replacesCorruptHistory() {
        Map<String, String> attributes = new HashMap<>();
        attributes.put(AuthenticationHistory.ATTRIBUTE, "{not json");

        AuthenticationHistory.append(attributes, "r1", new Date(1_700_000_000_000L));

        assertTrue(attributes.get(AuthenticationHistory.ATTRIBUTE).startsWith("["));
        assertEquals(AuthenticationHistory.findRecordId(attributes, new Date(1_700_000_000_000L)), "r1");
    }

    @Test
    public void findRecordId_nullInputs() {
        assertNull(AuthenticationHistory.findRecordId(null, new Date()));
        assertNull(AuthenticationHistory.findRecordId(new HashMap<>(), null));
        assertNull(AuthenticationHistory.findRecordId(new HashMap<>(), new Date()));
    }
}
