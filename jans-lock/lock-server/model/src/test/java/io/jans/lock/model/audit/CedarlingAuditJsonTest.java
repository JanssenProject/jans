/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.model.audit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

class CedarlingAuditJsonTest {

	private final ObjectMapper mapper = new ObjectMapper();

	@Test
	void telemetryAcceptsCedarlingFieldsAndWritesCamelCase() throws Exception {
		String json = "{\"creation_date\":\"2026-12-29T07:26:43.626Z\",\"service\":\"QA telemetry test\","
				+ "\"node_name\":\"qa-test-node\",\"status\":\"running\",\"interval_secs\":60,"
				+ "\"policy_stats\":{\"qa-policy\":5},\"error_counters\":{},\"operational_stats\":{\"requests\":5}}";

		TelemetryEntry entry = mapper.readValue(json, TelemetryEntry.class);
		assertEquals(Instant.parse("2026-12-29T07:26:43.626Z"), entry.getCreationDate().toInstant());
		assertEquals("QA telemetry test", entry.getService());
		assertEquals("qa-test-node", entry.getNodeName());
		assertEquals("running", entry.getStatus());
		assertEquals(60L, entry.getIntervalSecs());
		assertEquals(Map.of("qa-policy", 5L), entry.getPolicyStats());
		assertEquals(Map.of(), entry.getErrorCounters());
		assertEquals(Map.of("requests", 5L), entry.getOperationalStats());
		assertRoundTrip(json, entry);
	}

	@Test
	@SuppressWarnings("unchecked")
	void storedTelemetryCountersSerializeInSearchResults() throws Exception {
		// The ORM reads each @JsonObject attribute using the raw setter parameter class.
		String json = "{\"policy1\":137,\"large\":3000000000,\"zero\":0}";
		TelemetryEntry entry = new TelemetryEntry();
		entry.setPolicyStats(mapper.readValue(json, Map.class));
		entry.setErrorCounters(mapper.readValue(json, Map.class));
		entry.setOperationalStats(mapper.readValue(json, Map.class));

		String response = mapper.writeValueAsString(List.of(entry, new TelemetryEntry()));
		JsonNode result = mapper.readTree(response).get(0);
		for (String field : List.of("policyStats", "errorCounters", "operationalStats")) {
			assertEquals(mapper.readTree(json), result.get(field));
		}
		Map<String, Long> expected = Map.of("policy1", 137L, "large", 3000000000L, "zero", 0L);
		assertEquals(expected, entry.getPolicyStats());
		assertEquals(expected, entry.getErrorCounters());
		assertEquals(expected, entry.getOperationalStats());
	}

	@Test
	void healthAcceptsCedarlingFieldsAndWritesCamelCase() throws Exception {
		String json = "{\"creation_date\":\"2026-12-29T07:26:43.626Z\",\"event_time\":\"2026-12-29T07:26:42Z\","
				+ "\"node_name\":\"qa-test-node\",\"engine_status\":{\"engine\":\"success\"}}";

		HealthEntry entry = mapper.readValue(json, HealthEntry.class);
		assertEquals(Instant.parse("2026-12-29T07:26:43.626Z"), entry.getCreationDate().toInstant());
		assertEquals(Instant.parse("2026-12-29T07:26:42Z"), entry.getEventTime().toInstant());
		assertEquals("qa-test-node", entry.getNodeName());
		assertEquals(Map.of("engine", "success"), entry.getEngineStatus());
		assertRoundTrip(json, entry);
	}

	private void assertRoundTrip(String json, Object entry) throws Exception {
		Object[] bulk = mapper.readValue("[" + json + "]", mapper.getTypeFactory().constructArrayType(entry.getClass()));
		assertEquals(entry, bulk[0]);
		JsonNode output = mapper.valueToTree(entry);
		output.fieldNames().forEachRemaining(name -> assertFalse(name.contains("_"), name));
		assertEquals(entry, mapper.treeToValue(output, entry.getClass()));
	}
}
