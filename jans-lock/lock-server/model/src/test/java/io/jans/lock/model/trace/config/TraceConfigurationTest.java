/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.model.trace.config;

import java.util.Collections;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.jans.lock.model.config.AppConfiguration;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for TraceConfiguration deserialization and default fallback.
 *
 * <p>Written against JUnit 5 rather than the repo's TestNG convention: this module's Surefire
 * setup (see {@code lock-server/pom.xml} surefire pluginManagement) pins the JUnit-Platform
 * provider and does not execute TestNG classes, so a TestNG version of this test would never run.
 *
 * @author Janssen Project
 */
class TraceConfigurationTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void testDeserialize_fullBlock_allValuesSet() throws Exception {
        String json = "{"
                + "\"traceConfiguration\": {"
                + "  \"enabled\": false,"
                + "  \"defaultEvidenceDomainId\": \"default\","
                + "  \"defaultAllowedProducerIds\": [\"prod-a\", \"prod-b\"],"
                + "  \"clientDomainBindings\": [ { \"clientId\": \"2200.abc\", \"evidenceDomainId\": \"default\", \"allowedProducerIds\": [\"*\"] } ],"
                + "  \"latenessThresholdSeconds\": 120,"
                + "  \"policyMismatchGraceSeconds\": 600,"
                + "  \"policyReleaseRetentionDays\": 7,"
                + "  \"maxFutureSkewSeconds\": 45,"
                + "  \"maxRequestBytes\": 1024,"
                + "  \"maxJsonDepth\": 4,"
                + "  \"maxStringLength\": 16,"
                + "  \"maxArrayLength\": 8,"
                + "  \"maxObjectMembers\": 8,"
                + "  \"receiptAllocationRetryLimit\": 3,"
                + "  \"receiptRepairIntervalSeconds\": 60,"
                + "  \"pendingReceiptTimeoutSeconds\": 30,"
                + "  \"maxBulkRecords\": 10,"
                + "  \"maxBulkRequestBytes\": 2048,"
                + "  \"cryptoProvider\": \"NATIVE\""
                + "}"
                + "}";

        AppConfiguration appConfiguration = mapper.readValue(json, AppConfiguration.class);
        TraceConfiguration traceConfiguration = appConfiguration.getTraceConfiguration();

        assertNotNull(traceConfiguration);
        assertFalse(traceConfiguration.isEnabled());
        assertEquals("default", traceConfiguration.getDefaultEvidenceDomainId());
        assertEquals(java.util.Arrays.asList("prod-a", "prod-b"), traceConfiguration.getDefaultAllowedProducerIds());
        assertEquals(1, traceConfiguration.getClientDomainBindings().size());

        TraceClientDomainBinding binding = traceConfiguration.getClientDomainBindings().get(0);
        assertEquals("2200.abc", binding.getClientId());
        assertEquals("default", binding.getEvidenceDomainId());
        assertEquals(Collections.singletonList("*"), binding.getAllowedProducerIds());

        assertEquals(120, traceConfiguration.getLatenessThresholdSeconds());
        assertEquals(600, traceConfiguration.getPolicyMismatchGraceSeconds());
        assertEquals(7, traceConfiguration.getPolicyReleaseRetentionDays());
        assertEquals(45, traceConfiguration.getMaxFutureSkewSeconds());
        assertEquals(1024, traceConfiguration.getMaxRequestBytes());
        assertEquals(4, traceConfiguration.getMaxJsonDepth());
        assertEquals(16, traceConfiguration.getMaxStringLength());
        assertEquals(8, traceConfiguration.getMaxArrayLength());
        assertEquals(8, traceConfiguration.getMaxObjectMembers());
        assertEquals(3, traceConfiguration.getReceiptAllocationRetryLimit());
        assertEquals(60, traceConfiguration.getReceiptRepairIntervalSeconds());
        assertEquals(30, traceConfiguration.getPendingReceiptTimeoutSeconds());
        assertEquals(10, traceConfiguration.getMaxBulkRecords());
        assertEquals(2048, traceConfiguration.getMaxBulkRequestBytes());
        assertEquals("NATIVE", traceConfiguration.getCryptoProvider());
    }

    @Test
    void testDeserialize_missingBlock_defaultsApplied() throws Exception {
        AppConfiguration appConfiguration = mapper.readValue("{}", AppConfiguration.class);

        TraceConfiguration traceConfiguration = appConfiguration.getTraceConfiguration();

        assertNotNull(traceConfiguration);
        assertTrue(traceConfiguration.isEnabled());
        assertNull(traceConfiguration.getDefaultEvidenceDomainId());
        assertTrue(traceConfiguration.getDefaultAllowedProducerIds().isEmpty());
        assertTrue(traceConfiguration.getClientDomainBindings().isEmpty());
        assertEquals(TraceConfiguration.DEFAULT_LATENESS_THRESHOLD_SECONDS, traceConfiguration.getLatenessThresholdSeconds());
        assertEquals(TraceConfiguration.DEFAULT_POLICY_MISMATCH_GRACE_SECONDS, traceConfiguration.getPolicyMismatchGraceSeconds());
        assertEquals(TraceConfiguration.DEFAULT_POLICY_RELEASE_RETENTION_DAYS, traceConfiguration.getPolicyReleaseRetentionDays());
        assertEquals(TraceConfiguration.DEFAULT_INVESTIGATION_SEARCH_RETENTION_DAYS, traceConfiguration.getInvestigationSearchRetentionDays());
        assertEquals(TraceConfiguration.DEFAULT_INVESTIGATION_MAX_PAGE_SIZE, traceConfiguration.getInvestigationMaxPageSize());
        assertEquals(TraceConfiguration.DEFAULT_MAX_FUTURE_SKEW_SECONDS, traceConfiguration.getMaxFutureSkewSeconds());
        assertEquals(TraceConfiguration.DEFAULT_MAX_REQUEST_BYTES, traceConfiguration.getMaxRequestBytes());
        assertEquals(TraceConfiguration.DEFAULT_MAX_JSON_DEPTH, traceConfiguration.getMaxJsonDepth());
        assertEquals(TraceConfiguration.DEFAULT_MAX_STRING_LENGTH, traceConfiguration.getMaxStringLength());
        assertEquals(TraceConfiguration.DEFAULT_MAX_ARRAY_LENGTH, traceConfiguration.getMaxArrayLength());
        assertEquals(TraceConfiguration.DEFAULT_MAX_OBJECT_MEMBERS, traceConfiguration.getMaxObjectMembers());
        assertEquals(TraceConfiguration.DEFAULT_RECEIPT_ALLOCATION_RETRY_LIMIT, traceConfiguration.getReceiptAllocationRetryLimit());
        assertEquals(TraceConfiguration.DEFAULT_RECEIPT_REPAIR_INTERVAL_SECONDS, traceConfiguration.getReceiptRepairIntervalSeconds());
        assertEquals(TraceConfiguration.DEFAULT_PENDING_RECEIPT_TIMEOUT_SECONDS, traceConfiguration.getPendingReceiptTimeoutSeconds());
        assertEquals(TraceConfiguration.DEFAULT_MAX_BULK_RECORDS, traceConfiguration.getMaxBulkRecords());
        assertEquals(TraceConfiguration.DEFAULT_MAX_BULK_REQUEST_BYTES, traceConfiguration.getMaxBulkRequestBytes());
        assertEquals("JAVA", traceConfiguration.getCryptoProvider());
    }

    @Test
    void testGetters_nonPositiveLimits_fallBackToDefaults() {
        TraceConfiguration traceConfiguration = new TraceConfiguration();

        traceConfiguration.setLatenessThresholdSeconds(0);
        traceConfiguration.setPolicyMismatchGraceSeconds(-1);
        traceConfiguration.setPolicyReleaseRetentionDays(0);
        traceConfiguration.setInvestigationSearchRetentionDays(-5);
        traceConfiguration.setInvestigationMaxPageSize(0);
        traceConfiguration.setMaxFutureSkewSeconds(0);
        traceConfiguration.setMaxRequestBytes(-1);
        traceConfiguration.setMaxJsonDepth(0);
        traceConfiguration.setMaxStringLength(-100);
        traceConfiguration.setMaxArrayLength(0);
        traceConfiguration.setMaxObjectMembers(-1);
        traceConfiguration.setReceiptAllocationRetryLimit(0);
        traceConfiguration.setReceiptRepairIntervalSeconds(-1);
        traceConfiguration.setPendingReceiptTimeoutSeconds(0);
        traceConfiguration.setMaxBulkRecords(-1);
        traceConfiguration.setMaxBulkRequestBytes(0);

        assertEquals(TraceConfiguration.DEFAULT_LATENESS_THRESHOLD_SECONDS, traceConfiguration.getLatenessThresholdSeconds());
        assertEquals(TraceConfiguration.DEFAULT_POLICY_MISMATCH_GRACE_SECONDS, traceConfiguration.getPolicyMismatchGraceSeconds());
        assertEquals(TraceConfiguration.DEFAULT_POLICY_RELEASE_RETENTION_DAYS, traceConfiguration.getPolicyReleaseRetentionDays());
        assertEquals(TraceConfiguration.DEFAULT_INVESTIGATION_SEARCH_RETENTION_DAYS, traceConfiguration.getInvestigationSearchRetentionDays());
        assertEquals(TraceConfiguration.DEFAULT_INVESTIGATION_MAX_PAGE_SIZE, traceConfiguration.getInvestigationMaxPageSize());
        assertEquals(TraceConfiguration.DEFAULT_MAX_FUTURE_SKEW_SECONDS, traceConfiguration.getMaxFutureSkewSeconds());
        assertEquals(TraceConfiguration.DEFAULT_MAX_REQUEST_BYTES, traceConfiguration.getMaxRequestBytes());
        assertEquals(TraceConfiguration.DEFAULT_MAX_JSON_DEPTH, traceConfiguration.getMaxJsonDepth());
        assertEquals(TraceConfiguration.DEFAULT_MAX_STRING_LENGTH, traceConfiguration.getMaxStringLength());
        assertEquals(TraceConfiguration.DEFAULT_MAX_ARRAY_LENGTH, traceConfiguration.getMaxArrayLength());
        assertEquals(TraceConfiguration.DEFAULT_MAX_OBJECT_MEMBERS, traceConfiguration.getMaxObjectMembers());
        assertEquals(TraceConfiguration.DEFAULT_RECEIPT_ALLOCATION_RETRY_LIMIT, traceConfiguration.getReceiptAllocationRetryLimit());
        assertEquals(TraceConfiguration.DEFAULT_RECEIPT_REPAIR_INTERVAL_SECONDS, traceConfiguration.getReceiptRepairIntervalSeconds());
        assertEquals(TraceConfiguration.DEFAULT_PENDING_RECEIPT_TIMEOUT_SECONDS, traceConfiguration.getPendingReceiptTimeoutSeconds());
        assertEquals(TraceConfiguration.DEFAULT_MAX_BULK_RECORDS, traceConfiguration.getMaxBulkRecords());
        assertEquals(TraceConfiguration.DEFAULT_MAX_BULK_REQUEST_BYTES, traceConfiguration.getMaxBulkRequestBytes());
    }

    @Test
    void testInvestigation_defaultsAndClamp() {
        TraceConfiguration traceConfiguration = new TraceConfiguration();
        assertEquals(90, traceConfiguration.getInvestigationSearchRetentionDays());
        assertEquals(1000, traceConfiguration.getInvestigationMaxPageSize());

        traceConfiguration.setInvestigationSearchRetentionDays(7);
        traceConfiguration.setInvestigationMaxPageSize(50);
        assertEquals(7, traceConfiguration.getInvestigationSearchRetentionDays());
        assertEquals(50, traceConfiguration.getInvestigationMaxPageSize());

        traceConfiguration.setInvestigationMaxPageSize(5000);
        assertEquals(1000, traceConfiguration.getInvestigationMaxPageSize());

        traceConfiguration.setInvestigationMaxPageSize(-1);
        assertEquals(1000, traceConfiguration.getInvestigationMaxPageSize());
    }

    @Test
    void testRestrictHumanIdentityForReadonly_defaultOnAndDeserialized() throws Exception {
        assertTrue(new TraceConfiguration().isRestrictHumanIdentityForReadonly());
        assertTrue(TraceConfiguration.DEFAULT_RESTRICT_HUMAN_IDENTITY_FOR_READONLY);

        AppConfiguration absent = mapper.readValue("{\"traceConfiguration\": {}}", AppConfiguration.class);
        assertTrue(absent.getTraceConfiguration().isRestrictHumanIdentityForReadonly());

        AppConfiguration noTrace = mapper.readValue("{\"traceConfiguration\": {\"investigationMaxPageSize\": 10}}",
                AppConfiguration.class);
        assertTrue(noTrace.getTraceConfiguration().isRestrictHumanIdentityForReadonly());

        AppConfiguration off = mapper.readValue(
                "{\"traceConfiguration\": {\"restrictHumanIdentityForReadonly\": false}}", AppConfiguration.class);
        assertFalse(off.getTraceConfiguration().isRestrictHumanIdentityForReadonly());
        assertTrue(off.getTraceConfiguration().toString().contains("restrictHumanIdentityForReadonly=false"));

        AppConfiguration on = mapper.readValue(
                "{\"traceConfiguration\": {\"restrictHumanIdentityForReadonly\": true}}", AppConfiguration.class);
        assertTrue(on.getTraceConfiguration().isRestrictHumanIdentityForReadonly());
        assertTrue(on.getTraceConfiguration().toString().contains("restrictHumanIdentityForReadonly=true"));

        String json = mapper.writeValueAsString(on.getTraceConfiguration());
        assertTrue(json.contains("\"restrictHumanIdentityForReadonly\":true"), json);

        String offJson = mapper.writeValueAsString(off.getTraceConfiguration());
        assertTrue(offJson.contains("\"restrictHumanIdentityForReadonly\":false"), offJson);
    }

    @Test
    void testEvidenceRetention_defaultIsDisabled() throws Exception {
        TraceConfiguration defaults = new TraceConfiguration();
        assertEquals(0, defaults.getEvidenceRetentionDays());
        assertEquals(0, defaults.getEvidenceRetentionTestSeconds());
        assertEquals(0, TraceConfiguration.DEFAULT_EVIDENCE_RETENTION_DAYS);

        AppConfiguration absent = mapper.readValue("{\"traceConfiguration\": {}}", AppConfiguration.class);
        assertEquals(0, absent.getTraceConfiguration().getEvidenceRetentionDays());
        assertEquals(0, absent.getTraceConfiguration().getEvidenceRetentionTestSeconds());
    }

    @Test
    void testEvidenceRetentionDays_nonPositiveStaysDisabled() {
        TraceConfiguration traceConfiguration = new TraceConfiguration();

        traceConfiguration.setEvidenceRetentionDays(-5);
        assertEquals(-5, traceConfiguration.getEvidenceRetentionDays());

        traceConfiguration.setEvidenceRetentionDays(0);
        assertEquals(0, traceConfiguration.getEvidenceRetentionDays());

        traceConfiguration.setEvidenceRetentionDays(400);
        assertEquals(400, traceConfiguration.getEvidenceRetentionDays());
    }

    @Test
    void testEvidenceRetentionTestSeconds_floorAndDisabled() {
        TraceConfiguration traceConfiguration = new TraceConfiguration();

        traceConfiguration.setEvidenceRetentionTestSeconds(-1);
        assertEquals(0, traceConfiguration.getEvidenceRetentionTestSeconds());

        traceConfiguration.setEvidenceRetentionTestSeconds(1);
        assertEquals(60, traceConfiguration.getEvidenceRetentionTestSeconds());

        traceConfiguration.setEvidenceRetentionTestSeconds(59);
        assertEquals(TraceConfiguration.MIN_EVIDENCE_RETENTION_TEST_SECONDS,
                traceConfiguration.getEvidenceRetentionTestSeconds());

        traceConfiguration.setEvidenceRetentionTestSeconds(120);
        assertEquals(120, traceConfiguration.getEvidenceRetentionTestSeconds());
    }

    @Test
    void testEvidenceRetention_deserializedAndInToString() throws Exception {
        AppConfiguration appConfiguration = mapper.readValue(
                "{\"traceConfiguration\": {\"evidenceRetentionDays\": 365, \"evidenceRetentionTestSeconds\": 120}}",
                AppConfiguration.class);
        TraceConfiguration traceConfiguration = appConfiguration.getTraceConfiguration();

        assertEquals(365, traceConfiguration.getEvidenceRetentionDays());
        assertEquals(120, traceConfiguration.getEvidenceRetentionTestSeconds());
        assertTrue(traceConfiguration.toString().contains("evidenceRetentionDays=365"));
        assertTrue(traceConfiguration.toString().contains("evidenceRetentionTestSeconds=120"));

        String json = mapper.writeValueAsString(traceConfiguration);
        assertTrue(json.contains("\"evidenceRetentionDays\":365"), json);
        assertTrue(json.contains("\"evidenceRetentionTestSeconds\":120"), json);
    }

    @Test
    void testRangeAllocation_deserializeDefaultsAndFallbacks() throws Exception {
        TraceConfiguration defaults = new TraceConfiguration();
        assertEquals(32, defaults.getRangeAllocationRetryLimit());
        assertEquals(5, defaults.getRangeAllocationBackoffMs());
        assertEquals(250, defaults.getRangeAllocationMaxBackoffMs());

        TraceConfiguration configured = mapper.readValue("{\"receiptAllocationRetryLimit\": 3,"
                + " \"rangeAllocationRetryLimit\": 12, \"rangeAllocationBackoffMs\": 0,"
                + " \"rangeAllocationMaxBackoffMs\": 40}", TraceConfiguration.class);
        assertEquals(3, configured.getReceiptAllocationRetryLimit());
        assertEquals(12, configured.getRangeAllocationRetryLimit());
        assertEquals(0, configured.getRangeAllocationBackoffMs(), "0 disables the backoff");
        assertEquals(40, configured.getRangeAllocationMaxBackoffMs());

        configured.setRangeAllocationRetryLimit(-1);
        configured.setRangeAllocationBackoffMs(-1);
        configured.setRangeAllocationMaxBackoffMs(0);
        assertEquals(TraceConfiguration.DEFAULT_RANGE_ALLOCATION_RETRY_LIMIT, configured.getRangeAllocationRetryLimit());
        assertEquals(TraceConfiguration.DEFAULT_RANGE_ALLOCATION_BACKOFF_MS, configured.getRangeAllocationBackoffMs());
        assertEquals(TraceConfiguration.DEFAULT_RANGE_ALLOCATION_MAX_BACKOFF_MS, configured.getRangeAllocationMaxBackoffMs());
        assertEquals(3, configured.getReceiptAllocationRetryLimit());
    }

    @Test
    void testGetMaxBulkRequestBytes_configuredAboveCeiling_clampsToHardMax() {
        TraceConfiguration traceConfiguration = new TraceConfiguration();
        traceConfiguration.setMaxBulkRequestBytes(TraceConfiguration.HARD_MAX_BULK_REQUEST_BYTES + 1_000_000);

        assertEquals(TraceConfiguration.HARD_MAX_BULK_REQUEST_BYTES, traceConfiguration.getMaxBulkRequestBytes());
    }

    @Test
    void testCryptoProvider_defaultIsJava() {
        assertEquals("JAVA", TraceConfiguration.DEFAULT_CRYPTO_PROVIDER);
        assertEquals("JAVA", new TraceConfiguration().getCryptoProvider());
    }

    @Test
    void testCryptoProvider_jacksonRoundTrip() throws Exception {
        TraceConfiguration traceConfiguration = new TraceConfiguration();
        traceConfiguration.setCryptoProvider("NATIVE");

        String json = mapper.writeValueAsString(traceConfiguration);
        TraceConfiguration restored = mapper.readValue(json, TraceConfiguration.class);

        assertTrue(json.contains("\"cryptoProvider\":\"NATIVE\""));
        assertEquals("NATIVE", restored.getCryptoProvider());
    }

    @Test
    void testCryptoProvider_nullOrBlank_fallsBackToDefault() {
        TraceConfiguration traceConfiguration = new TraceConfiguration();

        traceConfiguration.setCryptoProvider(null);
        assertEquals("JAVA", traceConfiguration.getCryptoProvider());

        traceConfiguration.setCryptoProvider("   ");
        assertEquals("JAVA", traceConfiguration.getCryptoProvider());
    }

}
