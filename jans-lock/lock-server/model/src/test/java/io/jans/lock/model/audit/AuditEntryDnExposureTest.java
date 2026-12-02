/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.model.audit;

import static org.junit.jupiter.api.Assertions.assertFalse;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;

class AuditEntryDnExposureTest {

	private static final String DN = "inum=1,ou=audit,o=jans";
	private static final String BASE_DN = "ou=audit,o=jans";

	@Test
	void healthEntryJsonOmitsDnAndBaseDn() throws Exception {
		HealthEntry entry = new HealthEntry();
		entry.setDn(DN);
		entry.setBaseDn(BASE_DN);
		assertNoDnFields(new ObjectMapper().writeValueAsString(entry));
	}

	@Test
	void logEntryJsonOmitsDnAndBaseDn() throws Exception {
		LogEntry entry = new LogEntry();
		entry.setDn(DN);
		entry.setBaseDn(BASE_DN);
		assertNoDnFields(new ObjectMapper().writeValueAsString(entry));
	}

	@Test
	void telemetryEntryJsonOmitsDnAndBaseDn() throws Exception {
		TelemetryEntry entry = new TelemetryEntry();
		entry.setDn(DN);
		entry.setBaseDn(BASE_DN);
		assertNoDnFields(new ObjectMapper().writeValueAsString(entry));
	}

	private static void assertNoDnFields(String json) {
		assertFalse(json.contains("\"dn\""), json);
		assertFalse(json.contains("\"baseDn\""), json);
	}
}
