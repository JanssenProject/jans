/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.core.cedarling.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

class AuditLogEntryTest {

	private final ObjectMapper mapper = new ObjectMapper().setSerializationInclusion(JsonInclude.Include.NON_NULL);

	@Test
	void entryWithoutDetails_keepsExistingJsonMembers() throws Exception {
		AuditLogEntry entry = new AuditLogEntry("10.0.0.1", AuditActionType.TRACE_WRITE);
		entry.setSuccess(true);

		JsonNode json = mapper.readTree(mapper.writeValueAsString(entry));

		assertNull(entry.getDetails());
		assertFalse(json.has("details"));
		assertEquals("10.0.0.1", json.get("ip").asText());
		assertEquals("TRACE_WRITE", json.get("action").asText());
		assertTrue(json.get("success").asBoolean());
		assertTrue(json.has("timestamp"));
	}

	@Test
	void details_areWrittenInInsertionOrderUnderOneMember() throws Exception {
		AuditLogEntry entry = new AuditLogEntry("10.0.0.1", AuditActionType.TRACE_INVESTIGATE)
				.addDetail("client_id", "c1").addDetail("endpoint", "executions").addDetail("count", 100);

		JsonNode details = mapper.readTree(mapper.writeValueAsString(entry)).get("details");

		ArrayList<String> names = new ArrayList<>();
		details.fieldNames().forEachRemaining(names::add);
		assertEquals(java.util.Arrays.asList("client_id", "endpoint", "count"), names);
		assertEquals(100, details.get("count").asInt());
	}

	@Test
	void nullValueAndNullName_areIgnored_andRepeatedNameReplaces() {
		AuditLogEntry entry = new AuditLogEntry("10.0.0.1", AuditActionType.TRACE_INVESTIGATE);

		entry.addDetail("a", null).addDetail(null, "x");
		assertNull(entry.getDetails());

		entry.addDetail("a", "1").addDetail("a", "2");
		assertEquals("2", entry.getDetails().get("a"));
		assertEquals(1, entry.getDetails().size());
	}

	@Test
	void details_areReadOnlyForCallers() {
		AuditLogEntry entry = new AuditLogEntry("10.0.0.1", AuditActionType.TRACE_INVESTIGATE).addDetail("a", "1");

		assertThrows(UnsupportedOperationException.class, () -> entry.getDetails().put("b", "2"));
	}
}
