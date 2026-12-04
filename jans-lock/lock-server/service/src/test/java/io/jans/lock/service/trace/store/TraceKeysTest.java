/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import io.jans.lock.service.trace.model.ChainIdentity;
import io.jans.lock.service.trace.model.ChainPosition;
import io.jans.lock.service.trace.model.ExecutionIdentity;
import io.jans.lock.service.trace.model.RecordIdentity;
import io.jans.lock.service.trace.model.TokenRef;
import io.jans.lock.service.trace.testkit.TraceTestCrypto;
import io.jans.lock.trace.crypto.TraceHashes;

/**
 * Tests for {@link TraceKeys}: the composite-key function. Not run under TestNG: Surefire in {@code lock-server} silently skips TestNG classes, so JUnit 5 is used.
 */
class TraceKeysTest {

	private static final String DOMAIN = "default";

	private final TraceKeys traceKeys = TraceTestCrypto.traceKeys();

	@Test
	void testRecordKey_matchesSha256OfJcsArray() {
		String expected = TraceHashes.sha256Hex(
				"[\"rec\",\"default\",\"producer-1\",\"record-1\"]".getBytes(StandardCharsets.UTF_8));

		assertEquals(expected, traceKeys.recordKey(new RecordIdentity(DOMAIN, "producer-1", "record-1")));
	}

	@Test
	void testRecordKey_isStable64Hex() {
		String key = traceKeys.recordKey(new RecordIdentity(DOMAIN, "producer-1", "record-1"));

		assertEquals(64, key.length());
		assertTrue(key.matches("^[0-9a-f]{64}$"));
		assertEquals(key, traceKeys.recordKey(new RecordIdentity(DOMAIN, "producer-1", "record-1")));
	}

	@Test
	void testRecordKey_differentComponents_differentKeys() {
		String a = traceKeys.recordKey(new RecordIdentity(DOMAIN, "producer-1", "record-1"));
		String b = traceKeys.recordKey(new RecordIdentity(DOMAIN, "producer-1", "record-2"));

		assertNotEquals(a, b);
	}

	@Test
	void testRecordKey_separatorInjection_noCollision() {
		// "a|b","c" vs "a","b|c" — the classic separator-collision probe. JCS array serialization
		// keeps element boundaries unambiguous regardless of what characters a component contains.
		String withPipeInFirst = traceKeys.recordKey(new RecordIdentity(DOMAIN, "a|b", "c"));
		String withPipeInSecond = traceKeys.recordKey(new RecordIdentity(DOMAIN, "a", "b|c"));

		assertNotEquals(withPipeInFirst, withPipeInSecond);
	}

	@Test
	void testTokenKey_jtiBranch_vs_fingerprintBranch_noCollision() {
		String jtiKey = traceKeys.tokenKey(DOMAIN, new TokenRef("issuer-1", "access_token", "x", null));
		String fpKey = traceKeys.tokenKey(DOMAIN, new TokenRef("issuer-1", "access_token", null, "x"));

		assertNotEquals(jtiKey, fpKey);
	}

	@Test
	void testTokenKey_ignoresTokenType() {
		String withTypeA = traceKeys.tokenKey(DOMAIN, new TokenRef("issuer-1", "access_token", "jti-1", null));
		String withTypeB = traceKeys.tokenKey(DOMAIN, new TokenRef("issuer-1", "refresh_token", "jti-1", null));

		assertEquals(withTypeA, withTypeB);
	}

	@Test
	void testChainPositionKey_sequenceNumberIsDecimalStringComponent() {
		ChainIdentity chain = new ChainIdentity(DOMAIN, "producer-1", "instance-1", "chain-1");
		String seq1 = traceKeys.chainPositionKey(new ChainPosition(chain, 1L));
		String seq2 = traceKeys.chainPositionKey(new ChainPosition(chain, 2L));
		String seq21 = traceKeys.chainPositionKey(new ChainPosition(chain, 21L));

		assertNotEquals(seq1, seq2);
		// "2" followed by "1" as a decimal string must not collide with the literal digit "21".
		assertNotEquals(seq2, seq21);
	}

	@Test
	void testReceiptKey_sequenceAsDecimalString_noNumberVsStringCollision() {
		String key = traceKeys.receiptKey(DOMAIN, 108422L);

		assertEquals(64, key.length());
		assertEquals(key, traceKeys.receiptKey(DOMAIN, 108422L));
	}

	@Test
	void testExecutionKey_vs_recordKey_typeConfusion_noCollision() {
		String execKey = traceKeys.executionKey(new ExecutionIdentity(DOMAIN, "a", "b"));
		String recKey = traceKeys.recordKey(new RecordIdentity(DOMAIN, "a", "b"));

		assertNotEquals(execKey, recKey);
	}

	@Test
	void testRecordDn_lengthWithinLimit_defaultBaseDn() {
		String baseDn = "ou=trace,ou=lock,o=jans";
		String key = traceKeys.recordKey(new RecordIdentity(DOMAIN, "producer-1", "record-1"));

		String recordDn = TraceKeys.recordDn(baseDn, key);
		String receiptDn = TraceKeys.receiptDn(baseDn, key);
		String chainDn = TraceKeys.chainDn(baseDn, key);
		String producerKeyDn = TraceKeys.producerKeyDn(baseDn, key);

		assertEquals("jansId=" + key + ",ou=records," + baseDn, recordDn);
		assertTrue(recordDn.length() <= 128, "record DN length " + recordDn.length());
		assertTrue(receiptDn.length() <= 128, "receipt DN length " + receiptDn.length());
		assertTrue(chainDn.length() <= 128, "chain DN length " + chainDn.length());
		assertTrue(producerKeyDn.length() <= 128, "producer key DN length " + producerKeyDn.length());
	}

	@Test
	void testIndexKeys_deterministicDistinctAndDomainScoped() {
		String session = traceKeys.sessionKey(DOMAIN, "a", "b");
		String initiator = traceKeys.initiatorKey(DOMAIN, "a", "b");
		String resource = traceKeys.resourceKey(DOMAIN, "a", "b");
		String token = traceKeys.tokenKey(DOMAIN, new TokenRef("a", "access_token", "b", null));

		assertEquals(session, traceKeys.sessionKey(DOMAIN, "a", "b"));
		assertEquals(initiator, traceKeys.initiatorKey(DOMAIN, "a", "b"));
		assertEquals(resource, traceKeys.resourceKey(DOMAIN, "a", "b"));
		assertTrue(session.matches("^[0-9a-f]{64}$"));
		assertEquals(4, new java.util.HashSet<>(java.util.Arrays.asList(session, initiator, resource, token)).size());
		assertNotEquals(session, traceKeys.sessionKey("other", "a", "b"));
		assertNotEquals(initiator, traceKeys.initiatorKey("other", "a", "b"));
		assertNotEquals(resource, traceKeys.resourceKey("other", "a", "b"));
		assertEquals(TraceHashes.sha256Hex("[\"sess\",\"default\",\"a\",\"b\"]".getBytes(StandardCharsets.UTF_8)),
				session);
	}

}
