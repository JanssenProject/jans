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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.MockitoAnnotations;
import org.slf4j.Logger;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.jans.core.cedarling.model.AuditActionType;
import io.jans.core.cedarling.model.AuditLogEntry;
import io.jans.core.cedarling.service.security.api.ProtectedCedarlingApi;
import io.jans.lock.model.config.AppConfiguration;
import io.jans.lock.model.error.ErrorResponseFactory;
import io.jans.lock.model.error.TraceErrorResponseType;
import io.jans.lock.model.trace.api.TraceRecordExportResponse;
import io.jans.lock.model.trace.api.TraceRecordResponse;
import io.jans.lock.model.trace.config.TraceConfiguration;
import io.jans.lock.service.BaseLockServiceTest;
import io.jans.lock.service.app.audit.ApplicationAuditLogger;
import io.jans.lock.service.trace.TraceConstants;
import io.jans.lock.service.trace.error.TraceValidationException;
import io.jans.lock.service.trace.identity.EvidenceDomainResolver;
import io.jans.lock.service.trace.identity.SubmitterIdentity;
import io.jans.lock.service.trace.identity.SubmitterIdentityService;
import io.jans.lock.service.trace.identity.TraceRequestContext;
import io.jans.lock.service.trace.model.IndexPosition;
import io.jans.lock.service.trace.retrieve.TraceRetrievalService;
import io.jans.lock.service.trace.testkit.TraceRecordBuilder;
import io.jans.lock.service.trace.testkit.TraceTestHarness;
import io.jans.lock.util.ApiAccessConstants;
import io.jans.service.security.api.ProtectedApi;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;

/**
 * REST-level tests of {@code GET /audit/trace/export}, over records stored through
 * {@link TraceTestHarness}. Identity and domain services are mocked to return fixed contexts.
 */
class TraceExportRestTest extends BaseLockServiceTest {

	private static final String CLIENT_ID = "2200.abcd";

	private static final String DOMAIN = "domain-1";

	private static final String OTHER_DOMAIN = "domain-2";

	private static final String PRODUCER = "exporter-1";

	private static final String KID = "exporter-key";

	private static final List<String> KINDS = List.copyOf(TraceConstants.EVENT_KINDS);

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

	@Mock
	private Logger log;

	private TraceTestHarness harness;

	private TraceRestWebServiceImpl impl;

	private TraceConfiguration traceConfiguration;

	private final Map<String, KeyPair> keys = new LinkedHashMap<>();

	private int chainCounter;

	@BeforeEach
	void setUp() {
		MockitoAnnotations.openMocks(this);

		harness = new TraceTestHarness();
		TraceRetrievalService retrievalService = new TraceRetrievalService();
		setField(retrievalService, "traceStore", harness.traceStore());

		impl = new TraceRestWebServiceImpl();
		setField(impl, "log", log);
		setField(impl, "appConfiguration", appConfiguration);
		setField(impl, "errorResponseFactory", errorResponseFactory);
		setField(impl, "submitterIdentityService", submitterIdentityService);
		setField(impl, "evidenceDomainResolver", evidenceDomainResolver);
		setField(impl, "retrievalService", retrievalService);
		setField(impl, "applicationAuditLogger", applicationAuditLogger);

		traceConfiguration = new TraceConfiguration();
		traceConfiguration.setEnabled(true);
		lenient().when(appConfiguration.getTraceConfiguration()).thenReturn(traceConfiguration);
		lenient().when(submitterIdentityService.resolve(any())).thenReturn(
				new SubmitterIdentity(CLIENT_ID, true, Set.of(ApiAccessConstants.LOCK_TRACE_READ_ACCESS, ApiAccessConstants.LOCK_TRACE_INVESTIGATE_ACCESS)));
		lenient().when(errorResponseFactory.traceException(any(TraceErrorResponseType.class), anyString()))
				.thenAnswer(inv -> toWebApplicationException(inv.getArgument(0), inv.getArgument(1)));
		lenient().when(errorResponseFactory.traceException(any(TraceErrorResponseType.class), anyString(), any()))
				.thenAnswer(inv -> toWebApplicationException(inv.getArgument(0), inv.getArgument(1)));

		boundToDomain(DOMAIN);
		registerProducer(DOMAIN);
		registerProducer(OTHER_DOMAIN);
	}

	private static WebApplicationException toWebApplicationException(TraceErrorResponseType type, String reason) {
		Map<String, String> body = new LinkedHashMap<>();
		body.put("error", type.getParameter());
		body.put("reason", reason);
		return new WebApplicationException(Response.status(type.httpStatus()).entity(body).build());
	}

	private void boundToDomain(String domainId) {
		TraceRequestContext context = new TraceRequestContext(CLIENT_ID, domainId, List.of("*"), 5000L, "node-1");
		when(evidenceDomainResolver.resolve(any())).thenReturn(context);
	}

	// -- fixtures -----------------------------------------------------------------------------------

	private void registerProducer(String domain) {
		keys.put(domain, harness.registerKey(domain, PRODUCER, KID, KINDS));
	}

	private static TraceRecordBuilder builderOf(String kind) {
		switch (kind) {
		case TraceConstants.EVENT_KIND_AUTHORIZATION_DECISION:
			return TraceRecordBuilder.authorizationDecision();
		case TraceConstants.EVENT_KIND_CAPABILITY_INVOKED:
			return TraceRecordBuilder.capabilityInvoked();
		case TraceConstants.EVENT_KIND_RUNTIME_EFFECT:
			return TraceRecordBuilder.runtimeEffect();
		case TraceConstants.EVENT_KIND_AUTHENTICATION_EVENT:
			return TraceRecordBuilder.authenticationEvent();
		case TraceConstants.EVENT_KIND_EXECUTION_STARTED:
			return TraceRecordBuilder.executionStarted();
		case TraceConstants.EVENT_KIND_FIDO_CEREMONY:
			return TraceRecordBuilder.fidoCeremony();
		default:
			throw new IllegalArgumentException("No builder for event kind " + kind);
		}
	}

	private String ingest(String domain, String kind) {
		String recordId = TraceRecordBuilder.freshRecordId();
		String chain = "chain-" + (++chainCounter);
		harness.registerChain(domain, PRODUCER, "instance-1", chain);
		String json = builderOf(kind).producer(PRODUCER).kid(KID).producerInstanceId("instance-1")
				.producerChainId(chain).genesis().recordId(recordId).sign(keys.get(domain).getPrivate());
		assertTrue(harness.ingest(json, harness.ctx(domain)).isAccepted());
		return recordId;
	}

	private List<String> ingestKinds(String domain, int count) {
		List<String> ids = new ArrayList<>();
		for (int i = 0; i < count; i++) {
			ids.add(ingest(domain, KINDS.get(i % KINDS.size())));
		}
		return ids;
	}

	private TraceRecordExportResponse export(String cursor, int count) {
		Response response = impl.exportRecords(cursor, count);
		assertEquals(200, response.getStatus());
		return (TraceRecordExportResponse) response.getEntity();
	}

	private static List<String> recordIds(TraceRecordExportResponse page) {
		return page.getRecords().stream().map(TraceRecordResponse::getRecordId).collect(Collectors.toList());
	}

	private static String assertError(Runnable call, int status, String expectedError, String expectedReason) {
		WebApplicationException ex = assertThrows(WebApplicationException.class, call::run);
		assertEquals(status, ex.getResponse().getStatus());
		Map<?, ?> body = (Map<?, ?>) ex.getResponse().getEntity();
		assertEquals(expectedError, body.get("error"));
		assertEquals(expectedReason, body.get("reason"));
		return String.valueOf(body.get("reason"));
	}

	private List<String> infoLines() {
		return Mockito.mockingDetails(log).getInvocations().stream()
				.filter(inv -> inv.getMethod().getName().equals("info"))
				.map(inv -> Arrays.stream(inv.getRawArguments())
						.flatMap(arg -> arg instanceof Object[] ? Arrays.stream((Object[]) arg) : Stream.of(arg))
						.map(String::valueOf).collect(Collectors.joining(" | ")))
				.collect(Collectors.toList());
	}

	// -- paging -------------------------------------------------------------------------------------

	@Test
	void walk_countTwo_returnsEveryRecordOnceInReceiptOrder() {
		List<String> ingested = ingestKinds(DOMAIN, 7);

		List<String> seen = new ArrayList<>();
		List<Long> sequences = new ArrayList<>();
		List<Boolean> hasMore = new ArrayList<>();
		String cursor = null;
		int pages = 0;
		do {
			TraceRecordExportResponse page = export(cursor, 2);
			assertEquals("receipt_sequence", page.getOrdering());
			assertNotNull(page.getNextCursor());
			seen.addAll(recordIds(page));
			page.getRecords().forEach(r -> sequences.add(r.getIngestion().getReceiptSequence()));
			hasMore.add(page.isHasMore());
			cursor = page.isHasMore() ? page.getNextCursor() : null;
			pages++;
		} while (cursor != null && pages < 10);

		assertEquals(ingested, seen);
		assertEquals(sequences.stream().sorted().collect(Collectors.toList()), sequences);
		assertEquals(4, pages);
		assertEquals(Arrays.asList(true, true, true, false), hasMore);
	}

	@Test
	void walk_returnsEveryEventKind() {
		ingestKinds(DOMAIN, KINDS.size());

		TraceRecordExportResponse page = export(null, 100);

		Set<String> kinds = page.getRecords().stream()
				.map(r -> r.getAssertion().path("trace").path("event_kind").asText()).collect(Collectors.toSet());
		assertEquals(TraceConstants.EVENT_KINDS, kinds);
		assertFalse(page.isHasMore());
	}

	@Test
	void page_exactFit_hasNoMore() {
		ingestKinds(DOMAIN, 4);

		TraceRecordExportResponse page = export(null, 4);

		assertEquals(4, page.getRecords().size());
		assertFalse(page.isHasMore());
	}

	@Test
	void defaultCount_isHundredAndMaximumIsAccepted() {
		ingestKinds(DOMAIN, 3);

		assertEquals(3, export(null, 100).getRecords().size());
		assertEquals(3, export(null, 1000).getRecords().size());
		assertEquals(1, export(null, 1).getRecords().size());
	}

	@Test
	void records_carryTheSameEnvelopeAsGetRecord() throws Exception {
		String id = ingest(DOMAIN, TraceConstants.EVENT_KIND_RUNTIME_EFFECT);

		JsonNode exported = MAPPER.valueToTree(export(null, 10).getRecords().get(0));
		Response single = impl.getRecord(id, null);
		JsonNode direct = MAPPER.valueToTree(single.getEntity());

		assertEquals(direct, exported);
		assertEquals("COMMITTED", exported.path("ingestion").path("receipt_state").asText());
	}

	@Test
	void tombstone_isListedInReceiptOrderInTheSameEnvelopeAsGetRecord() throws Exception {
		List<String> ids = ingestKinds(DOMAIN, 3);
		harness.removeRecordContent(DOMAIN, ids.get(1), PRODUCER);

		TraceRecordExportResponse page = export(null, 10);

		assertEquals(ids, recordIds(page));
		JsonNode removed = MAPPER.valueToTree(page.getRecords().get(1));
		assertFalse(removed.has("assertion"));
		assertFalse(removed.has("assertion_raw"));
		assertEquals("removed", removed.path("retention").path("status").asText());
		assertEquals("retention", removed.path("retention").path("reason").asText());
		assertTrue(removed.path("retention").has("removed_at"));
		assertEquals("COMMITTED", removed.path("ingestion").path("receipt_state").asText());
		assertEquals(MAPPER.valueToTree(impl.getRecord(ids.get(1), null).getEntity()), removed);
		assertTrue(MAPPER.valueToTree(page.getRecords().get(0)).has("assertion_raw"));
		assertFalse(MAPPER.valueToTree(page.getRecords().get(2)).has("retention"));
	}

	@Test
	void tombstone_pageOfOnlyRemovedRecords_advancesTheCursor() {
		List<String> ids = ingestKinds(DOMAIN, 2);
		ids.forEach(id -> harness.removeRecordContent(DOMAIN, id, PRODUCER));

		TraceRecordExportResponse page = export(null, 10);

		assertEquals(ids, recordIds(page));
		assertFalse(page.isHasMore());
		assertNotNull(page.getNextCursor());
	}

	@Test
	void tailMode_storedCursorReturnsRecordsAddedLater() {
		List<String> first = ingestKinds(DOMAIN, 3);
		TraceRecordExportResponse page = export(null, 100);
		assertEquals(first, recordIds(page));

		TraceRecordExportResponse empty = export(page.getNextCursor(), 100);
		assertTrue(empty.getRecords().isEmpty());

		String later = ingest(DOMAIN, TraceConstants.EVENT_KIND_RUNTIME_EFFECT);
		TraceRecordExportResponse next = export(page.getNextCursor(), 100);

		assertEquals(List.of(later), recordIds(next));
		assertFalse(next.isHasMore());
	}

	@Test
	void emptyPage_echoesTheRequestCursor() {
		ingestKinds(DOMAIN, 2);
		String last = export(null, 100).getNextCursor();

		TraceRecordExportResponse empty = export(last, 100);

		assertTrue(empty.getRecords().isEmpty());
		assertFalse(empty.isHasMore());
		assertEquals(last, empty.getNextCursor());
	}

	@Test
	void emptyDomain_withoutCursor_hasNoNextCursor() {
		TraceRecordExportResponse page = export(null, 100);

		assertTrue(page.getRecords().isEmpty());
		assertFalse(page.isHasMore());
		assertNull(page.getNextCursor());
		JsonNode json = MAPPER.valueToTree(page);
		assertFalse(json.has("next_cursor"));
		assertEquals("receipt_sequence", json.path("ordering").asText());
		assertTrue(json.path("records").isArray());
		assertFalse(json.path("has_more").asBoolean(true));
	}

	@Test
	void emptyDomain_withCursor_echoesCursor() {
		String cursor = ExportCursor.encode(5L);

		TraceRecordExportResponse page = export(cursor, 10);

		assertTrue(page.getRecords().isEmpty());
		assertEquals(cursor, page.getNextCursor());
	}

	@Test
	void jsonFieldNames_matchTheDocumentedResponse() {
		ingestKinds(DOMAIN, 3);

		JsonNode json = MAPPER.valueToTree(export(null, 2));

		List<String> names = new ArrayList<>();
		json.fieldNames().forEachRemaining(names::add);
		assertEquals(Set.of("ordering", "records", "next_cursor", "has_more"), Set.copyOf(names));
		assertTrue(json.path("has_more").asBoolean());
	}

	// -- domain isolation ---------------------------------------------------------------------------

	@Test
	void otherDomainRecords_neverAppear() {
		List<String> mine = ingestKinds(DOMAIN, 3);
		List<String> theirs = ingestKinds(OTHER_DOMAIN, 3);

		List<String> seen = recordIds(export(null, 100));

		assertEquals(mine, seen);
		assertTrue(disjoint(seen, theirs));

		boundToDomain(OTHER_DOMAIN);
		assertEquals(theirs, recordIds(export(null, 100)));
	}

	private static boolean disjoint(List<String> a, List<String> b) {
		return java.util.Collections.disjoint(a, b);
	}

	// -- validation and error order -----------------------------------------------------------------

	@Test
	void count_outOfRange_isRejected() {
		assertError(() -> impl.exportRecords(null, 0), 400, "invalid_request", "count_out_of_range");
		assertError(() -> impl.exportRecords(null, -1), 400, "invalid_request", "count_out_of_range");
		assertError(() -> impl.exportRecords(null, 1001), 400, "invalid_request", "count_out_of_range");
	}

	@Test
	void investigationCursor_isRejected() {
		String investigation = InvestigationCursor.encode(new IndexPosition(1_700_000_000L, "a".repeat(64)));

		assertError(() -> impl.exportRecords(investigation, 10), 400, "invalid_request", "invalid:cursor");
	}

	@Test
	void garbageCursor_isRejected() {
		assertError(() -> impl.exportRecords("garbage", 10), 400, "invalid_request", "invalid:cursor");
	}

	@Test
	void traceDisabled_givesTheSameErrorAsOtherEndpoints_beforeParameterChecks() {
		traceConfiguration.setEnabled(false);

		assertError(() -> impl.exportRecords(null, 10), 400, "invalid_request", "trace_disabled");
		assertError(() -> impl.exportRecords("garbage", 0), 400, "invalid_request", "trace_disabled");
		assertError(() -> impl.searchRecords("store", null, null, null, null, null, null, 0, 10), 400, "invalid_request",
				"trace_disabled");
	}

	@Test
	void export_resolvesIdentityOnce() {
		ingestKinds(DOMAIN, 1);

		export(null, 100);

		verify(submitterIdentityService, times(1)).resolve(any());
	}

	@Test
	void export_unboundClient_resolvesIdentityOnce() {
		when(submitterIdentityService.resolve(any()))
				.thenThrow(new TraceValidationException(TraceErrorResponseType.CLIENT_NOT_BOUND, "no_authenticated_client"));

		assertThrows(WebApplicationException.class, () -> impl.exportRecords(null, 10));

		verify(submitterIdentityService, times(1)).resolve(any());
	}

	@Test
	void unboundClient_isForbidden_afterParameterChecks() {
		when(submitterIdentityService.resolve(any()))
				.thenThrow(new TraceValidationException(TraceErrorResponseType.CLIENT_NOT_BOUND, "no_authenticated_client"));

		WebApplicationException ex = assertThrows(WebApplicationException.class, () -> impl.exportRecords(null, 10));
		assertEquals(403, ex.getResponse().getStatus());
		assertEquals("client_not_bound", ((Map<?, ?>) ex.getResponse().getEntity()).get("error"));

		assertError(() -> impl.exportRecords(null, 0), 400, "invalid_request", "count_out_of_range");
		assertError(() -> impl.exportRecords("garbage", 10), 400, "invalid_request", "invalid:cursor");
	}

	@Test
	void unboundDomain_isForbidden() {
		when(evidenceDomainResolver.resolve(any()))
				.thenThrow(new TraceValidationException(TraceErrorResponseType.CLIENT_NOT_BOUND, "no_domain_binding"));

		WebApplicationException ex = assertThrows(WebApplicationException.class, () -> impl.exportRecords(null, 10));
		assertEquals(403, ex.getResponse().getStatus());
		assertEquals("client_not_bound", ((Map<?, ?>) ex.getResponse().getEntity()).get("error"));
	}

	// -- protection metadata ------------------------------------------------------------------------

	private static Method exportMethod() {
		return Arrays.stream(TraceRestWebService.class.getMethods()).filter(m -> m.getName().equals("exportRecords"))
				.findFirst().orElseThrow(() -> new AssertionError("no method exportRecords"));
	}

	@Test
	void scope_isOnlyTraceExport() {
		assertEquals("https://jans.io/oauth/lock/trace.export", ApiAccessConstants.LOCK_TRACE_EXPORT_ACCESS);
		ProtectedApi protectedApi = exportMethod().getAnnotation(ProtectedApi.class);
		assertNotNull(protectedApi);
		assertEquals(List.of(ApiAccessConstants.LOCK_TRACE_EXPORT_ACCESS), Arrays.asList(protectedApi.scopes()));
		assertEquals("", protectedApi.grpcMethodName());
		for (String other : Arrays.asList(ApiAccessConstants.LOCK_TRACE_READ_ACCESS,
				ApiAccessConstants.LOCK_TRACE_INVESTIGATE_ACCESS, ApiAccessConstants.LOCK_TRACE_ADMIN_ACCESS,
				ApiAccessConstants.LOCK_TRACE_WRITE_ACCESS)) {
			assertFalse(Arrays.asList(protectedApi.scopes()).contains(other), other);
		}
	}

	@Test
	void otherTraceMethods_doNotAcceptTheExportScope() {
		for (Method m : TraceRestWebService.class.getMethods()) {
			ProtectedApi protectedApi = m.getAnnotation(ProtectedApi.class);
			if (protectedApi != null && !m.getName().equals("exportRecords")) {
				assertFalse(Arrays.asList(protectedApi.scopes()).contains(ApiAccessConstants.LOCK_TRACE_EXPORT_ACCESS),
						m.getName());
			}
		}
	}

	@Test
	void cedarAnnotation_usesTheExportIdAndPath() {
		ProtectedCedarlingApi cedar = exportMethod().getAnnotation(ProtectedCedarlingApi.class);
		assertNotNull(cedar);
		assertEquals("lock_audit_trace_export", cedar.id());
		assertEquals("/audit/trace/export", cedar.path());
		assertEquals("Jans::Action::\"GET\"", cedar.action());
		assertEquals("Jans::HTTP_Request", cedar.resource());
	}

	@Test
	void cedarPolicy_requiresOnlyTheExportScope() throws IOException {
		Path dir = Path.of("src/main/policy_store/policies/trace");
		Map<String, String> policyById = new LinkedHashMap<>();
		try (Stream<Path> files = Files.list(dir)) {
			for (Path file : files.filter(f -> f.toString().endsWith(".cedar")).collect(Collectors.toList())) {
				String text = Files.readString(file);
				java.util.regex.Matcher matcher = java.util.regex.Pattern.compile("@id\\(\"([^\"]+)\"\\)").matcher(text);
				while (matcher.find()) {
					policyById.put(matcher.group(1), text);
				}
			}
		}

		String policy = policyById.get("lock_audit_trace_export");
		assertNotNull(policy);
		assertTrue(policy.contains("resource == Jans::HTTP_Request::\"lock_audit_trace_export\""));
		assertTrue(policy.contains("scope.contains(\"" + ApiAccessConstants.LOCK_TRACE_EXPORT_ACCESS + "\")"));
		for (String other : Arrays.asList(ApiAccessConstants.LOCK_TRACE_READ_ACCESS,
				ApiAccessConstants.LOCK_TRACE_INVESTIGATE_ACCESS, ApiAccessConstants.LOCK_TRACE_ADMIN_ACCESS,
				ApiAccessConstants.LOCK_TRACE_WRITE_ACCESS)) {
			assertFalse(policy.contains(other), other);
		}
		policyById.forEach((id, text) -> {
			if (!id.equals("lock_audit_trace_export")) {
				assertFalse(text.contains(ApiAccessConstants.LOCK_TRACE_EXPORT_ACCESS), id);
			}
		});
	}

	// -- audit --------------------------------------------------------------------------------------

	@Test
	void audit_usesTraceRecordReadAndLogsOneLineWithoutRecordContent() {
		List<String> ids = ingestKinds(DOMAIN, 3);

		TraceRecordExportResponse page = export(null, 2);

		ArgumentCaptor<AuditLogEntry> entries = ArgumentCaptor.forClass(AuditLogEntry.class);
		verify(applicationAuditLogger, times(1)).log(entries.capture(), eq(true));
		assertEquals(AuditActionType.TRACE_RECORD_READ, entries.getValue().getAction());

		List<String> lines = infoLines();
		assertEquals(1, lines.size());
		String line = lines.get(0);
		assertTrue(line.contains("TRACE export"), line);
		assertTrue(line.contains(CLIENT_ID), line);
		assertTrue(line.endsWith("| 2 | 2 | true"), line);
		for (String id : ids) {
			assertFalse(line.contains(id), line);
		}
		assertTrue(page.isHasMore());
	}

	@Test
	void audit_rejectedCall_isAuditedOnceAsFailure() {
		assertError(() -> impl.exportRecords(null, 0), 400, "invalid_request", "count_out_of_range");

		ArgumentCaptor<AuditLogEntry> entries = ArgumentCaptor.forClass(AuditLogEntry.class);
		verify(applicationAuditLogger, times(1)).log(entries.capture(), eq(false));
		assertEquals(AuditActionType.TRACE_RECORD_READ, entries.getValue().getAction());
		assertEquals(1, infoLines().size());
	}

}
