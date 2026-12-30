/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.ws.rs.trace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.jans.lock.model.config.AppConfiguration;
import io.jans.lock.model.error.ErrorResponseFactory;
import io.jans.lock.model.trace.api.TraceExecutionResponse;
import io.jans.lock.model.trace.api.TraceRecordExportResponse;
import io.jans.lock.model.trace.api.TraceRecordResponse;
import io.jans.lock.model.trace.api.TraceRecordSearchResponse;
import io.jans.lock.model.trace.config.TraceConfiguration;
import io.jans.lock.service.BaseLockServiceTest;
import io.jans.lock.service.app.audit.ApplicationAuditLogger;
import io.jans.lock.service.trace.identity.EvidenceDomainResolver;
import io.jans.lock.service.trace.identity.SubmitterIdentity;
import io.jans.lock.service.trace.identity.SubmitterIdentityService;
import io.jans.lock.service.trace.identity.TraceRequestContext;
import io.jans.lock.service.trace.retrieve.HumanIdentityRestriction;
import io.jans.lock.service.trace.retrieve.TraceRetrievalService;
import io.jans.lock.service.trace.store.InMemoryTraceStore;
import io.jans.lock.service.trace.testkit.StoredTraceRecordFactory;
import io.jans.lock.service.trace.testkit.TraceTestCrypto;
import io.jans.lock.util.ApiAccessConstants;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.core.Response;

/**
 * Tests of {@code restrictHumanIdentityForReadonly} on the {@code trace.readonly} record, search and execution
 * responses, and of the export response it must not change.
 */
class TraceHumanIdentityRestrictionRestTest extends BaseLockServiceTest {

	private static final String CLIENT_ID = "2200.abcd";

	private static final String DOMAIN = "domain-a";

	private static final String EXEC_AUTHORITY = "spiffe://example.org/agent/planner";

	private static final String ISSUER = "https://idp.example.org";

	private static final String SUB = "person-4711";

	private static final String SPONSOR_SUB = "sponsor-0815";

	private static final String AUTHENTICATION_RAW = "{ \"trace\" : { \"subject\":{\"human_principal\":{\"issuer\":\""
			+ ISSUER + "\",\"sub\":\"" + SUB + "\"}} } }";

	private static final String BOOTSTRAP_RAW = "{\"trace\":{\"subject\":{\"workload_id\":\"w\",\"human_sponsor\":"
			+ "{\"issuer\":\"" + ISSUER + "\",\"sub\":\"" + SPONSOR_SUB + "\"}}}}";

	private static final String DECISION_RAW = "{ \"trace\" : { \"subject\":{\"workload_id\":\"w\"} } }";

	private static final String HASH_A = "sha256:" + "a".repeat(64);

	private static final ObjectMapper MAPPER = new ObjectMapper();

	@Mock
	private AppConfiguration appConfiguration;

	@Mock
	private ErrorResponseFactory errorResponseFactory;

	@Mock
	private SubmitterIdentityService submitterIdentityService;

	@Mock
	private EvidenceDomainResolver evidenceDomainResolver;

	@Mock
	private ApplicationAuditLogger applicationAuditLogger;

	@Mock
	private HttpServletRequest httpServletRequest;

	private TraceConfiguration traceConfiguration;

	private InMemoryTraceStore traceStore;

	private TraceRestWebServiceImpl impl;

	@BeforeEach
	void setUp() throws Exception {
		MockitoAnnotations.openMocks(this);

		traceStore = new InMemoryTraceStore();
		TraceRetrievalService retrievalService = new TraceRetrievalService();
		setField(retrievalService, "traceStore", traceStore);

		impl = new TraceRestWebServiceImpl();
		setField(impl, "log", LoggerFactory.getLogger(TraceRestWebServiceImpl.class));
		setField(impl, "appConfiguration", appConfiguration);
		setField(impl, "errorResponseFactory", errorResponseFactory);
		setField(impl, "submitterIdentityService", submitterIdentityService);
		setField(impl, "evidenceDomainResolver", evidenceDomainResolver);
		setField(impl, "retrievalService", retrievalService);
		setField(impl, "applicationAuditLogger", applicationAuditLogger);
		setField(impl, "humanIdentityRestriction", new HumanIdentityRestriction(TraceTestCrypto.traceKeys()));

		traceConfiguration = new TraceConfiguration();
		traceConfiguration.setEnabled(true);
		lenient().when(appConfiguration.getTraceConfiguration()).thenReturn(traceConfiguration);

		TraceRequestContext context = new TraceRequestContext(CLIENT_ID, DOMAIN, List.of("*"), 5000L, "node-1");
		lenient().when(evidenceDomainResolver.resolve(any())).thenReturn(context);

		traceStore.insertRecord(record("auth-record", 1, "AUTHENTICATION_EVENT", AUTHENTICATION_RAW)
				.withoutExecution().build());
		traceStore.insertRecord(execution(record("bootstrap-record", 2, "EXECUTION_STARTED", BOOTSTRAP_RAW)).build());
		traceStore.insertRecord(execution(record("decision-record", 3, "AUTHORIZATION_DECISION", DECISION_RAW)).build());
	}

	private static StoredTraceRecordFactory record(String recordId, long sequence, String kind, String raw) {
		return StoredTraceRecordFactory.builder().domainId(DOMAIN).producerId("producer-1").recordId(recordId)
				.receiptSequence(sequence).eventKind(kind).assertionRaw(raw)
				.policy("store-1", "1.0.0", HASH_A)
				.contentDigest("sha256:" + String.format("%064d", sequence));
	}

	private static StoredTraceRecordFactory execution(StoredTraceRecordFactory factory) {
		return factory.executionAuthority(EXEC_AUTHORITY).traceExecutionId("exec-1");
	}

	private void caller(String... scopes) {
		lenient().when(submitterIdentityService.resolve(any()))
				.thenReturn(new SubmitterIdentity(CLIENT_ID, true, Set.of(scopes)));
	}

	private TraceRecordResponse getRecord(String recordId) {
		return (TraceRecordResponse) impl.getRecord(recordId, null).getEntity();
	}

	private List<TraceRecordResponse> search() {
		Response response = impl.searchRecords("store-1", null, null, null, null, null, null, 0, 100);
		return ((TraceRecordSearchResponse) response.getEntity()).getRecords();
	}

	private List<TraceRecordResponse> execution() {
		Response response = impl.getExecution("exec-1", EXEC_AUTHORITY, 0, 100);
		return ((TraceExecutionResponse) response.getEntity()).getRecords();
	}

	private static TraceRecordResponse byId(List<TraceRecordResponse> records, String recordId) {
		return records.stream().filter(r -> recordId.equals(r.getRecordId())).findFirst().orElseThrow();
	}

	private static void assertFull(TraceRecordResponse dto, String raw) {
		assertNull(dto.getRestricted());
		assertEquals(raw, dto.getAssertionRaw());
		assertNotNull(dto.getAssertion());
		assertNull(dto.getHumanPrincipal());
		assertNull(dto.getHumanSponsor());
	}

	private static void assertRestricted(TraceRecordResponse dto) throws Exception {
		assertEquals(Boolean.TRUE, dto.getRestricted());
		assertNull(dto.getAssertionRaw());
		assertNull(dto.getAssertion());
		assertNotNull(dto.getVerification());
		assertNotNull(dto.getIngestion());
		assertNotNull(dto.getContentDigest());
		String wire = MAPPER.writeValueAsString(dto);
		assertFalse(wire.contains(SUB), wire);
		assertFalse(wire.contains(SPONSOR_SUB), wire);
	}

	@Test
	void testSettingOff_ReadonlyOnlyCallerGetsFullRecords() throws Exception {
		traceConfiguration.setRestrictHumanIdentityForReadonly(false);
		caller(ApiAccessConstants.LOCK_TRACE_READ_ACCESS);

		assertFull(getRecord("auth-record"), AUTHENTICATION_RAW);
		assertFull(byId(search(), "bootstrap-record"), BOOTSTRAP_RAW);
		assertFull(byId(execution(), "bootstrap-record"), BOOTSTRAP_RAW);
		assertFalse(MAPPER.writeValueAsString(getRecord("auth-record")).contains("restricted"));
	}

	@Test
	void testDefaultConfiguration_ReadonlyOnlyCallerGetsRestrictedRecords() throws Exception {
		assertTrue(traceConfiguration.isRestrictHumanIdentityForReadonly());
		caller(ApiAccessConstants.LOCK_TRACE_READ_ACCESS);

		TraceRecordResponse dto = getRecord("auth-record");

		assertRestricted(dto);
		assertEquals(Boolean.TRUE, dto.getHumanPrincipal().getSubMasked());
		assertRestricted(byId(search(), "bootstrap-record"));
		assertRestricted(byId(execution(), "bootstrap-record"));
		assertFull(byId(search(), "decision-record"), DECISION_RAW);
	}

	@Test
	void testDefaultConfiguration_InvestigateCallerGetsFullRecords() throws Exception {
		caller(ApiAccessConstants.LOCK_TRACE_READ_ACCESS, ApiAccessConstants.LOCK_TRACE_INVESTIGATE_ACCESS);

		assertFull(getRecord("auth-record"), AUTHENTICATION_RAW);
		assertFull(byId(search(), "bootstrap-record"), BOOTSTRAP_RAW);
	}

	@Test
	void testSettingOn_ReadonlyOnlyCaller_GetRecordIsRestrictedAndMasked() throws Exception {
		traceConfiguration.setRestrictHumanIdentityForReadonly(true);
		caller(ApiAccessConstants.LOCK_TRACE_READ_ACCESS);

		TraceRecordResponse dto = getRecord("auth-record");

		assertRestricted(dto);
		assertEquals(ISSUER, dto.getHumanPrincipal().getIssuer());
		assertEquals(Boolean.TRUE, dto.getHumanPrincipal().getSubMasked());
		assertTrue(dto.getHumanPrincipal().getSub().matches("[0-9a-f]{64}"));
	}

	@Test
	void testSettingOn_ReadonlyOnlyCaller_SearchAndExecutionAreRestricted() throws Exception {
		traceConfiguration.setRestrictHumanIdentityForReadonly(true);
		caller(ApiAccessConstants.LOCK_TRACE_READ_ACCESS);

		for (List<TraceRecordResponse> records : List.of(search(), execution())) {
			TraceRecordResponse bootstrap = byId(records, "bootstrap-record");
			assertRestricted(bootstrap);
			assertEquals(ISSUER, bootstrap.getHumanSponsor().getIssuer());
			assertEquals(Boolean.TRUE, bootstrap.getHumanSponsor().getSubMasked());
			assertNull(bootstrap.getHumanPrincipal());
			assertFull(byId(records, "decision-record"), DECISION_RAW);
		}
		assertEquals(2, execution().size());
	}

	@Test
	void testSettingOn_SamePersonGetsSamePseudonymInEveryResponse() throws Exception {
		traceConfiguration.setRestrictHumanIdentityForReadonly(true);
		caller(ApiAccessConstants.LOCK_TRACE_READ_ACCESS);

		String fromRecord = getRecord("bootstrap-record").getHumanSponsor().getSub();
		String fromSearch = byId(search(), "bootstrap-record").getHumanSponsor().getSub();
		String fromExecution = byId(execution(), "bootstrap-record").getHumanSponsor().getSub();

		assertEquals(fromRecord, fromSearch);
		assertEquals(fromRecord, fromExecution);
	}

	@Test
	void testSettingOn_InvestigateCallerGetsFullRecords() throws Exception {
		traceConfiguration.setRestrictHumanIdentityForReadonly(true);
		caller(ApiAccessConstants.LOCK_TRACE_READ_ACCESS, ApiAccessConstants.LOCK_TRACE_INVESTIGATE_ACCESS);

		assertFull(getRecord("auth-record"), AUTHENTICATION_RAW);
		assertFull(byId(search(), "bootstrap-record"), BOOTSTRAP_RAW);
		assertFull(byId(execution(), "bootstrap-record"), BOOTSTRAP_RAW);
	}

	@Test
	void testSettingOn_AdminCallerGetsFullRecords() throws Exception {
		traceConfiguration.setRestrictHumanIdentityForReadonly(true);
		caller(ApiAccessConstants.LOCK_TRACE_READ_ACCESS, ApiAccessConstants.LOCK_TRACE_ADMIN_ACCESS);

		assertFull(getRecord("auth-record"), AUTHENTICATION_RAW);
		assertFull(byId(search(), "bootstrap-record"), BOOTSTRAP_RAW);
		assertFull(byId(execution(), "bootstrap-record"), BOOTSTRAP_RAW);
	}

	@Test
	void testSettingOn_CallerWithoutKnownScopesIsRestricted() throws Exception {
		traceConfiguration.setRestrictHumanIdentityForReadonly(true);
		lenient().when(submitterIdentityService.resolve(any())).thenReturn(new SubmitterIdentity(CLIENT_ID, true));

		assertRestricted(getRecord("auth-record"));
	}

	@Test
	void testEachReadEndpoint_ResolvesIdentityOnce() throws Exception {
		traceConfiguration.setRestrictHumanIdentityForReadonly(true);
		caller(ApiAccessConstants.LOCK_TRACE_READ_ACCESS);

		getRecord("auth-record");
		verify(submitterIdentityService, times(1)).resolve(any());
		clearInvocations(submitterIdentityService);

		search();
		verify(submitterIdentityService, times(1)).resolve(any());
		clearInvocations(submitterIdentityService);

		execution();
		verify(submitterIdentityService, times(1)).resolve(any());
	}

	private void removeContent(String recordId) {
		io.jans.lock.service.trace.model.RecordIdentity identity = new io.jans.lock.service.trace.model.RecordIdentity(
				DOMAIN, "producer-1", recordId);
		long receivedAtMs = traceStore.findRecord(identity).orElseThrow().getReceipt().getReceivedAtMs();
		assertEquals(io.jans.lock.service.trace.model.RetentionOutcome.REMOVED, traceStore.removeRecordContent(
				io.jans.lock.service.trace.testkit.TraceTestCrypto.traceKeys().recordKey(identity), receivedAtMs + 1,
				receivedAtMs + 1));
	}

	private static void assertRemovedNotRestricted(TraceRecordResponse dto) throws Exception {
		assertNotNull(dto.getRetention());
		assertEquals("removed", dto.getRetention().getStatus());
		assertNull(dto.getRestricted());
		assertNull(dto.getAssertion());
		assertNull(dto.getAssertionRaw());
		assertNull(dto.getHumanPrincipal());
		assertNull(dto.getHumanSponsor());
		assertNotNull(dto.getContentDigest());
		assertNotNull(dto.getVerification());
		assertNotNull(dto.getIngestion());
		String wire = MAPPER.writeValueAsString(dto);
		assertFalse(wire.contains("restricted"), wire);
	}

	@Test
	void testSettingOn_ReadonlyOnlyCaller_TombstoneCarriesRetentionNotRestricted() throws Exception {
		traceConfiguration.setRestrictHumanIdentityForReadonly(true);
		caller(ApiAccessConstants.LOCK_TRACE_READ_ACCESS);
		removeContent("auth-record");
		removeContent("bootstrap-record");

		assertRemovedNotRestricted(getRecord("auth-record"));
		assertRemovedNotRestricted(byId(execution(), "bootstrap-record"));
		assertFull(byId(execution(), "decision-record"), DECISION_RAW);
		assertEquals(2, execution().size());
	}

	@Test
	void testSettingOn_InvestigateCaller_TombstoneCarriesRetention() throws Exception {
		traceConfiguration.setRestrictHumanIdentityForReadonly(true);
		caller(ApiAccessConstants.LOCK_TRACE_READ_ACCESS, ApiAccessConstants.LOCK_TRACE_INVESTIGATE_ACCESS);
		removeContent("auth-record");

		assertRemovedNotRestricted(getRecord("auth-record"));
	}

	@Test
	void testSettingOn_ExportOfTombstone_CarriesRetention() throws Exception {
		traceConfiguration.setRestrictHumanIdentityForReadonly(true);
		caller(ApiAccessConstants.LOCK_TRACE_EXPORT_ACCESS);
		removeContent("auth-record");
		TraceRetrievalService exporting = mock(TraceRetrievalService.class);
		when(exporting.exportRecords(DOMAIN, 0L, 100)).thenReturn(new TraceRetrievalService.ExportPage(
				traceStore.findRecordsByReceiptRange(DOMAIN, 0L, 10L, 10), false));
		setField(impl, "retrievalService", exporting);

		TraceRecordExportResponse dto = (TraceRecordExportResponse) impl.exportRecords(null, 100).getEntity();

		assertRemovedNotRestricted(byId(dto.getRecords(), "auth-record"));
		assertFull(byId(dto.getRecords(), "bootstrap-record"), BOOTSTRAP_RAW);
	}

	@Test
	void testSettingOn_ExportIsNotChanged() throws Exception {
		traceConfiguration.setRestrictHumanIdentityForReadonly(true);
		caller(ApiAccessConstants.LOCK_TRACE_EXPORT_ACCESS);
		TraceRetrievalService exporting = mock(TraceRetrievalService.class);
		when(exporting.exportRecords(DOMAIN, 0L, 100)).thenReturn(new TraceRetrievalService.ExportPage(
				traceStore.findRecordsByReceiptRange(DOMAIN, 0L, 10L, 10), false));
		setField(impl, "retrievalService", exporting);

		Response response = impl.exportRecords(null, 100);

		TraceRecordExportResponse dto = (TraceRecordExportResponse) response.getEntity();
		assertFull(byId(dto.getRecords(), "auth-record"), AUTHENTICATION_RAW);
		assertFull(byId(dto.getRecords(), "bootstrap-record"), BOOTSTRAP_RAW);
	}

}
