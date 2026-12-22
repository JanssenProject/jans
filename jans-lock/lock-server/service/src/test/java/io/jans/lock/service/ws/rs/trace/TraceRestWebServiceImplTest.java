/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.ws.rs.trace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.slf4j.LoggerFactory;

import io.jans.as.model.error.DefaultErrorResponse;
import io.jans.as.model.error.IErrorType;
import io.jans.core.cedarling.service.security.api.ProtectedCedarlingApi;
import io.jans.lock.model.config.AppConfiguration;
import io.jans.lock.model.error.ErrorResponseFactory;
import io.jans.lock.model.error.TraceErrorResponseType;
import io.jans.lock.model.trace.api.TraceAcceptanceResponse;
import io.jans.lock.model.trace.api.TraceBulkIngestionResponse;
import io.jans.lock.model.trace.api.TraceBulkResultEntry;
import io.jans.lock.model.trace.config.TraceConfiguration;
import io.jans.lock.service.BaseLockServiceTest;
import io.jans.lock.service.app.audit.ApplicationAuditLogger;
import io.jans.lock.service.trace.error.TraceConflictException;
import io.jans.lock.service.trace.error.TraceStorageException;
import io.jans.lock.service.trace.error.TraceValidationException;
import io.jans.lock.service.trace.identity.EvidenceDomainResolver;
import io.jans.lock.service.trace.identity.SubmitterIdentity;
import io.jans.lock.service.trace.identity.SubmitterIdentityService;
import io.jans.lock.service.trace.identity.TraceRequestContext;
import io.jans.lock.service.trace.ingest.AcceptanceResult;
import io.jans.lock.service.trace.ingest.TraceIngestionService;
import io.jans.lock.service.trace.model.ChainIdentity;
import io.jans.lock.service.trace.model.ChainPosition;
import io.jans.lock.service.trace.model.ExecutionIdentity;
import io.jans.lock.service.trace.model.IngestionFlags;
import io.jans.lock.service.trace.model.RecordIdentity;
import io.jans.lock.service.trace.model.ReceiptEntry;
import io.jans.lock.service.trace.model.StoredTraceRecord;
import io.jans.lock.service.trace.model.VerificationResult;
import io.jans.lock.service.trace.retrieve.TraceRetrievalService;
import io.jans.lock.util.ApiAccessConstants;
import io.jans.service.security.api.ProtectedApi;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.CacheControl;
import jakarta.ws.rs.core.Response;

/**
 * Tests for {@link TraceRestWebServiceImpl} the 202 happy
 * path and idempotent-replay path, the {@code record_conflict}/{@code client_not_bound}/validation/
 * {@code storage_failure}/disabled-feature error paths, the audit-logger call on every outcome, and
 * a fixture check of the interface's protection annotations.
 */
class TraceRestWebServiceImplTest extends BaseLockServiceTest {

	private static final String DOMAIN = "domain-1";

	private static final String CLIENT_ID = "2200.abcd";

	@Mock
	private AppConfiguration appConfiguration;

	@Mock
	private ErrorResponseFactory errorResponseFactory;

	@Mock
	private SubmitterIdentityService submitterIdentityService;

	@Mock
	private EvidenceDomainResolver evidenceDomainResolver;

	@Mock
	private TraceIngestionService ingestionService;

	@Mock
	private ApplicationAuditLogger applicationAuditLogger;

	@Mock
	private TraceRetrievalService retrievalService;

	@Mock
	private HttpServletRequest httpServletRequest;

	private TraceConfiguration traceConfiguration;

	private TraceRequestContext context;

	private TraceRestWebServiceImpl impl;

	@BeforeEach
	void setUp() {
		MockitoAnnotations.openMocks(this);

		impl = new TraceRestWebServiceImpl();
		setField(impl, "log", LoggerFactory.getLogger(TraceRestWebServiceImpl.class));
		setField(impl, "appConfiguration", appConfiguration);
		setField(impl, "errorResponseFactory", errorResponseFactory);
		setField(impl, "submitterIdentityService", submitterIdentityService);
		setField(impl, "evidenceDomainResolver", evidenceDomainResolver);
		setField(impl, "ingestionService", ingestionService);
		setField(impl, "retrievalService", retrievalService);
		setField(impl, "applicationAuditLogger", applicationAuditLogger);

		traceConfiguration = new TraceConfiguration();
		traceConfiguration.setEnabled(true);
		lenient().when(appConfiguration.getTraceConfiguration()).thenReturn(traceConfiguration);

		SubmitterIdentity identity = new SubmitterIdentity(CLIENT_ID, true,
				java.util.Set.of(ApiAccessConstants.LOCK_TRACE_READ_ACCESS, ApiAccessConstants.LOCK_TRACE_INVESTIGATE_ACCESS));
		lenient().when(submitterIdentityService.resolve(any())).thenReturn(identity);

		context = new TraceRequestContext(CLIENT_ID, DOMAIN, List.of("*"), 5000L, "node-1");
		lenient().when(evidenceDomainResolver.resolve(identity)).thenReturn(context);

		lenient().when(errorResponseFactory.traceException(any(TraceErrorResponseType.class), org.mockito.ArgumentMatchers.anyString()))
				.thenAnswer(inv -> toWebApplicationException(inv.getArgument(0), inv.getArgument(1)));
		lenient().when(errorResponseFactory.traceException(any(TraceErrorResponseType.class), org.mockito.ArgumentMatchers.anyString(), any()))
				.thenAnswer(inv -> toWebApplicationException(inv.getArgument(0), inv.getArgument(1)));
		lenient().when(errorResponseFactory.buildErrorResponse(any(IErrorType.class), org.mockito.ArgumentMatchers.anyString()))
				.thenAnswer(inv -> toErrorResponseBody(inv.getArgument(0), inv.getArgument(1)));
	}

	private static DefaultErrorResponse toErrorResponseBody(IErrorType type, String reason) {
		DefaultErrorResponse body = new DefaultErrorResponse();
		body.setType(type);
		body.setErrorDescription(type.getParameter());
		body.setReason(reason);
		return body;
	}

	private static WebApplicationException toWebApplicationException(TraceErrorResponseType type, String reason) {
		Map<String, String> body = new LinkedHashMap<>();
		body.put("error", type.getParameter());
		body.put("reason", reason);
		return new WebApplicationException(Response.status(type.httpStatus()).entity(body).build());
	}

	private static InputStream body() {
		return new ByteArrayInputStream("{}".getBytes(StandardCharsets.UTF_8));
	}

	private static InputStream body(String json) {
		return new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8));
	}

	private static String readAll(InputStream in) throws java.io.IOException {
		return new String(in.readAllBytes(), StandardCharsets.UTF_8);
	}

	private static StoredTraceRecord storedRecord(boolean late) {
		RecordIdentity identity = new RecordIdentity(DOMAIN, "cedarling-fleet-1", "record-1");
		VerificationResult verification = new VerificationResult(true, "kid-1", 5000L, "Ed25519");
		ReceiptEntry receipt = new ReceiptEntry(108422L, 5000L, "sha256:" + "0".repeat(64), "sha256:" + "1".repeat(64));
		IngestionFlags flags = new IngestionFlags(false, false, false, late);
		ExecutionIdentity execution = new ExecutionIdentity(DOMAIN, "spiffe://example.org/agent/planner", "exec-1");
		ChainIdentity chainIdentity = new ChainIdentity(DOMAIN, "cedarling-fleet-1", "instance-1", "chain-1");
		ChainPosition chainPosition = new ChainPosition(chainIdentity, 1L);
		return new StoredTraceRecord(identity, "{}", "sha256:" + "2".repeat(64), verification, receipt, flags,
				execution, chainPosition, "sha256:" + "0".repeat(64), List.of(), "AUTHORIZATION_DECISION",
				4000L, "node-1", 5000L, 0L);
	}

	// -- happy path -------------------------------------------------------------------------------

	@Test
	void testSubmitRecord_HappyPath_Returns202() {
		StoredTraceRecord stored = storedRecord(false);
		when(ingestionService.ingest(any(), org.mockito.ArgumentMatchers.eq(context)))
				.thenReturn(AcceptanceResult.fromStored(stored, false));

		Response response = impl.submitRecord(body(), httpServletRequest, null);

		assertEquals(202, response.getStatus());
		Object cacheControl = response.getMetadata().getFirst("Cache-Control");
		assertNotNull(cacheControl);
		assertTrue(((CacheControl) cacheControl).isNoStore());
		assertEquals("no-cache", response.getHeaderString("Pragma"));

		TraceAcceptanceResponse dto = (TraceAcceptanceResponse) response.getEntity();
		assertTrue(dto.isAccepted());
		assertEquals("cedarling-fleet-1", dto.getProducerId());
		assertEquals("record-1", dto.getRecordId());
		assertEquals(108422L, dto.getReceiptSequence());
		assertFalse(dto.isIdempotentReplay());
		assertFalse(dto.isLateFlag());

		verify(applicationAuditLogger).log(any(), org.mockito.ArgumentMatchers.eq(true));
	}

	@Test
	void testSubmitRecord_IdempotentReplay_Returns202WithReplayFlag() {
		StoredTraceRecord stored = storedRecord(false);
		when(ingestionService.ingest(any(), org.mockito.ArgumentMatchers.eq(context)))
				.thenReturn(AcceptanceResult.fromStored(stored, true));

		Response response = impl.submitRecord(body(), httpServletRequest, null);

		assertEquals(202, response.getStatus());
		TraceAcceptanceResponse dto = (TraceAcceptanceResponse) response.getEntity();
		assertTrue(dto.isIdempotentReplay());
		verify(applicationAuditLogger).log(any(), org.mockito.ArgumentMatchers.eq(true));
	}

	// -- error paths --------------------------------------------------------------------------------

	@Test
	void testSubmitRecord_RecordConflict_Returns409() {
		when(ingestionService.ingest(any(), any()))
				.thenThrow(new TraceConflictException(TraceErrorResponseType.RECORD_CONFLICT, "digest_mismatch"));

		InputStream requestBody = body();
		WebApplicationException ex = assertThrows(WebApplicationException.class,
				() -> impl.submitRecord(requestBody, httpServletRequest, null));

		assertEquals(409, ex.getResponse().getStatus());
		verify(applicationAuditLogger).log(any(), org.mockito.ArgumentMatchers.eq(false));
	}

	@Test
	void testSubmitRecord_ClientNotBound_Returns403() {
		when(evidenceDomainResolver.resolve(any()))
				.thenThrow(new TraceValidationException(TraceErrorResponseType.CLIENT_NOT_BOUND, "no_domain_binding"));

		InputStream requestBody = body();
		WebApplicationException ex = assertThrows(WebApplicationException.class,
				() -> impl.submitRecord(requestBody, httpServletRequest, null));

		assertEquals(403, ex.getResponse().getStatus());
		verify(applicationAuditLogger).log(any(), org.mockito.ArgumentMatchers.eq(false));
		verify(ingestionService, never()).ingest(any(), any());
	}

	@Test
	void testSubmitRecord_ValidationFailure_Returns400() {
		when(ingestionService.ingest(any(), any()))
				.thenThrow(new TraceValidationException(TraceErrorResponseType.INVALID_ASSERTION, "missing:trace.signed_at"));

		InputStream requestBody = body();
		WebApplicationException ex = assertThrows(WebApplicationException.class,
				() -> impl.submitRecord(requestBody, httpServletRequest, null));

		assertEquals(400, ex.getResponse().getStatus());
		verify(applicationAuditLogger).log(any(), org.mockito.ArgumentMatchers.eq(false));
	}

	@Test
	void testSubmitRecord_StorageFailure_Returns500() {
		when(ingestionService.ingest(any(), any()))
				.thenThrow(new TraceStorageException("receipt_allocation_retry_exhausted", "retries exhausted"));

		InputStream requestBody = body();
		WebApplicationException ex = assertThrows(WebApplicationException.class,
				() -> impl.submitRecord(requestBody, httpServletRequest, null));

		assertEquals(500, ex.getResponse().getStatus());
		verify(applicationAuditLogger).log(any(), org.mockito.ArgumentMatchers.eq(false));
	}

	@Test
	void testSubmitRecord_DisabledFeature_Returns400InvalidRequest() {
		traceConfiguration.setEnabled(false);

		InputStream requestBody = body();
		WebApplicationException ex = assertThrows(WebApplicationException.class,
				() -> impl.submitRecord(requestBody, httpServletRequest, null));

		assertEquals(400, ex.getResponse().getStatus());
		@SuppressWarnings("unchecked")
		Map<String, String> entity = (Map<String, String>) ex.getResponse().getEntity();
		assertEquals("invalid_request", entity.get("error"));
		assertEquals("trace_disabled", entity.get("reason"));
		verify(applicationAuditLogger).log(any(), org.mockito.ArgumentMatchers.eq(false));
		verify(submitterIdentityService, never()).resolve(any());
	}

	// -- submitBulkRecords -----------------------------------------------------

	@Test
	void testSubmitBulkRecords_AllAccepted_Returns207() {
		when(ingestionService.ingest(any(), eq(context)))
				.thenReturn(AcceptanceResult.fromStored(storedRecord(false), false));

		Response response = impl.submitBulkRecords(body("[{\"a\":1},{\"b\":2}]"), httpServletRequest, null);

		assertEquals(207, response.getStatus());
		TraceBulkIngestionResponse dto = (TraceBulkIngestionResponse) response.getEntity();
		assertEquals(2, dto.getResults().size());
		for (int i = 0; i < 2; i++) {
			TraceBulkResultEntry entry = dto.getResults().get(i);
			assertEquals(i, entry.getIndex());
			assertTrue(entry.isAccepted());
			assertEquals("record-1", entry.getRecordId());
			assertEquals(108422L, entry.getReceiptSequence());
		}
		verify(ingestionService, times(2)).ingest(any(), eq(context));
		verify(applicationAuditLogger).log(any(), eq(true));
	}

	@Test
	void testSubmitBulkRecords_Mixed_ReturnsPerItemOutcomes() {
		when(ingestionService.ingest(any(), eq(context))).thenAnswer(inv -> {
			InputStream slice = inv.getArgument(0);
			String text = readAll(slice);
			if (text.contains("good")) {
				return AcceptanceResult.fromStored(storedRecord(false), false);
			}
			throw new TraceValidationException(TraceErrorResponseType.INVALID_ASSERTION, "missing:trace.signed_at");
		});

		Response response = impl
				.submitBulkRecords(body("[{\"marker\":\"good\"},{\"marker\":\"bad\"}]"), httpServletRequest, null);

		assertEquals(207, response.getStatus());
		TraceBulkIngestionResponse dto = (TraceBulkIngestionResponse) response.getEntity();
		assertEquals(2, dto.getResults().size());

		TraceBulkResultEntry first = dto.getResults().get(0);
		assertTrue(first.isAccepted());
		assertEquals("record-1", first.getRecordId());

		TraceBulkResultEntry second = dto.getResults().get(1);
		assertFalse(second.isAccepted());
		assertNotNull(second.getError());
		assertEquals("invalid_assertion", second.getError().getError());

		verify(applicationAuditLogger).log(any(), eq(true));
	}

	// -- submitBulkRecords with traceConfiguration.batchIngestEnabled ----------

	private static final String BATCH_BODY = "[{\"producer\":\"p-1\",\"record_id\":\"r-good\",\"m\":\"good\"},"
			+ "{\"producer\":\"p-1\",\"record_id\":\"r-bad\",\"m\":\"bad\"},{\"m\":\"bad\"},7]";

	private static final TraceValidationException BAD_ELEMENT = new TraceValidationException(
			TraceErrorResponseType.INVALID_ASSERTION, "missing:trace.signed_at");

	private String bulkResponseJson(Response response) throws Exception {
		com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
		return mapper.writeValueAsString(response.getEntity());
	}

	private void stubSingleIngest() {
		when(ingestionService.ingest(any(), eq(context))).thenAnswer(inv -> {
			if (readAll(inv.getArgument(0)).contains("good")) {
				return AcceptanceResult.fromStored(storedRecord(false), false);
			}
			throw BAD_ELEMENT;
		});
	}

	private void stubBatchIngest() {
		when(ingestionService.isBatchIngestAvailable()).thenReturn(true);
		when(ingestionService.ingestBatch(any(), eq(context))).thenAnswer(inv -> {
			List<io.jans.lock.service.trace.ingest.BatchElement> elements = inv.getArgument(0);
			List<io.jans.lock.service.trace.ingest.BatchOutcome> outcomes = new java.util.ArrayList<>();
			for (io.jans.lock.service.trace.ingest.BatchElement element : elements) {
				if (readAll(element.openStream()).contains("good")) {
					outcomes.add(io.jans.lock.service.trace.ingest.BatchOutcome
							.accepted(AcceptanceResult.fromStored(storedRecord(false), false)));
				} else {
					outcomes.add(io.jans.lock.service.trace.ingest.BatchOutcome.failed(BAD_ELEMENT));
				}
			}
			return outcomes;
		});
	}

	@Test
	void testSubmitBulkRecords_BatchFlagOn_UsesIngestBatchOnceAndSameBody() throws Exception {
		stubSingleIngest();
		String loopBody = bulkResponseJson(impl.submitBulkRecords(body(BATCH_BODY), httpServletRequest, null));

		traceConfiguration.setBatchIngestEnabled(true);
		stubBatchIngest();
		Response response = impl.submitBulkRecords(body(BATCH_BODY), httpServletRequest, null);

		assertEquals(207, response.getStatus());
		assertEquals(loopBody, bulkResponseJson(response));
		verify(ingestionService, times(1)).ingestBatch(any(), eq(context));
		verify(ingestionService, times(4)).ingest(any(), eq(context));
		verify(applicationAuditLogger, times(2)).log(any(), eq(true));
	}

	@Test
	void testSubmitBulkRecords_BatchFlagOn_PassesRawBytesAndIndexOfEachElement() throws Exception {
		traceConfiguration.setBatchIngestEnabled(true);
		stubBatchIngest();
		String first = "{ \"producer\" : \"p-1\", \"m\":\"good\" }";
		String multibyte = "{ \"note\" : \"caf\u00e9 \u65e5\u672c\", \"m\":\"good\" }";

		impl.submitBulkRecords(body("[" + first + ",  " + multibyte + "]"), httpServletRequest, null);

		ArgumentCaptor<List<io.jans.lock.service.trace.ingest.BatchElement>> captor = ArgumentCaptor.forClass(List.class);
		verify(ingestionService).ingestBatch(captor.capture(), eq(context));
		List<io.jans.lock.service.trace.ingest.BatchElement> elements = captor.getValue();
		assertEquals(2, elements.size());
		assertEquals(0, elements.get(0).getIndex());
		assertEquals(1, elements.get(1).getIndex());
		assertEquals(first, readAll(elements.get(0).openStream()));
		assertEquals(multibyte, readAll(elements.get(1).openStream()));
	}

	@Test
	void testSubmitRecord_BatchFlagOnAndAvailable_UsesIngestAsBatch() {
		traceConfiguration.setBatchIngestEnabled(true);
		when(ingestionService.isBatchIngestAvailable()).thenReturn(true);
		when(ingestionService.ingestAsBatch(any(), eq(context)))
				.thenReturn(AcceptanceResult.fromStored(storedRecord(false), false));

		Response response = impl.submitRecord(body(), httpServletRequest, null);

		assertEquals(202, response.getStatus());
		verify(ingestionService).ingestAsBatch(any(), eq(context));
		verify(ingestionService, never()).ingest(any(), any());
	}

	@Test
	void testSubmitRecord_BatchFlagOnButUnavailable_UsesIngest() {
		traceConfiguration.setBatchIngestEnabled(true);
		when(ingestionService.isBatchIngestAvailable()).thenReturn(false);
		when(ingestionService.ingest(any(), eq(context)))
				.thenReturn(AcceptanceResult.fromStored(storedRecord(false), false));

		Response response = impl.submitRecord(body(), httpServletRequest, null);

		assertEquals(202, response.getStatus());
		verify(ingestionService, never()).ingestAsBatch(any(), any());
	}

	@Test
	void testSubmitRecord_BatchFlagOff_UsesIngest() {
		when(ingestionService.isBatchIngestAvailable()).thenReturn(true);
		when(ingestionService.ingest(any(), eq(context)))
				.thenReturn(AcceptanceResult.fromStored(storedRecord(false), false));

		impl.submitRecord(body(), httpServletRequest, null);

		verify(ingestionService, never()).ingestAsBatch(any(), any());
		verify(ingestionService).ingest(any(), eq(context));
	}

	@Test
	void testSubmitRecord_BatchPathFailure_MapsLikeSinglePath() {
		traceConfiguration.setBatchIngestEnabled(true);
		when(ingestionService.isBatchIngestAvailable()).thenReturn(true);
		when(ingestionService.ingestAsBatch(any(), eq(context))).thenThrow(
				new TraceConflictException(TraceErrorResponseType.RECORD_CONFLICT, "digest_mismatch"));

		WebApplicationException ex = assertThrows(WebApplicationException.class,
				() -> impl.submitRecord(body(), httpServletRequest, null));

		assertEquals(409, ex.getResponse().getStatus());
	}

	@Test
	void testSubmitBulkRecords_BatchFlagOffEvenIfStoreSupportsBatches_UsesLoop() {
		stubSingleIngest();
		when(ingestionService.isBatchIngestAvailable()).thenReturn(true);

		impl.submitBulkRecords(body(BATCH_BODY), httpServletRequest, null);

		verify(ingestionService, never()).ingestBatch(any(), any());
		verify(ingestionService, times(4)).ingest(any(), eq(context));
	}

	@Test
	void testSubmitBulkRecords_BatchFlagOnButBatchUnavailable_UsesLoop() {
		traceConfiguration.setBatchIngestEnabled(true);
		stubSingleIngest();
		when(ingestionService.isBatchIngestAvailable()).thenReturn(false);

		impl.submitBulkRecords(body(BATCH_BODY), httpServletRequest, null);

		verify(ingestionService, never()).ingestBatch(any(), any());
		verify(ingestionService, times(4)).ingest(any(), eq(context));
	}

	@Test
	void testSubmitBulkRecords_BatchFlagOn_RequestLevelFailuresUnchanged() {
		traceConfiguration.setBatchIngestEnabled(true);
		when(ingestionService.isBatchIngestAvailable()).thenReturn(true);

		InputStream mixed = body("[{\"producer\":\"p-1\"},{\"producer\":\"p-2\"}]");
		WebApplicationException mixedEx = assertThrows(WebApplicationException.class,
				() -> impl.submitBulkRecords(mixed, httpServletRequest, null));
		assertEquals(400, mixedEx.getResponse().getStatus());
		@SuppressWarnings("unchecked")
		Map<String, String> entity = (Map<String, String>) mixedEx.getResponse().getEntity();
		assertEquals("bulk_mixed_producers", entity.get("reason"));

		traceConfiguration.setMaxBulkRequestBytes(16);
		InputStream tooLarge = body("[{\"a\":\"this element alone is already longer than 16 bytes\"}]");
		WebApplicationException largeEx = assertThrows(WebApplicationException.class,
				() -> impl.submitBulkRecords(tooLarge, httpServletRequest, null));
		assertEquals(400, largeEx.getResponse().getStatus());

		traceConfiguration.setMaxBulkRequestBytes(TraceConfiguration.DEFAULT_MAX_BULK_REQUEST_BYTES);
		traceConfiguration.setMaxBulkRecords(1);
		InputStream tooMany = body("[{\"a\":1},{\"b\":2}]");
		WebApplicationException manyEx = assertThrows(WebApplicationException.class,
				() -> impl.submitBulkRecords(tooMany, httpServletRequest, null));
		assertEquals(400, manyEx.getResponse().getStatus());

		verify(ingestionService, never()).ingestBatch(any(), any());
		verify(ingestionService, never()).ingest(any(), any());
	}

	@Test
	void testSubmitBulkRecords_MixedProducers_Returns400BeforeAnyIngest() {
		InputStream requestBody = body("[{\"producer\":\"p-1\"},{\"producer\":\"p-2\"}]");
		WebApplicationException ex = assertThrows(WebApplicationException.class,
				() -> impl.submitBulkRecords(requestBody, httpServletRequest, null));

		assertEquals(400, ex.getResponse().getStatus());
		@SuppressWarnings("unchecked")
		Map<String, String> entity = (Map<String, String>) ex.getResponse().getEntity();
		assertEquals("invalid_request", entity.get("error"));
		assertEquals("bulk_mixed_producers", entity.get("reason"));
		verify(ingestionService, never()).ingest(any(), any());
		verify(applicationAuditLogger).log(any(), eq(false));
	}

	@Test
	void testSubmitBulkRecords_MixedProducersLateInBatch_NothingIngested() {
		InputStream requestBody = body("[{\"producer\":\"p-1\"},{\"producer\":\"p-1\"},"
						+ "{\"x\":{\"producer\":\"ignored\"},\"producer\":\"p-2\"}]");
		WebApplicationException ex = assertThrows(WebApplicationException.class,
				() -> impl.submitBulkRecords(requestBody, httpServletRequest, null));

		assertEquals(400, ex.getResponse().getStatus());
		verify(ingestionService, never()).ingest(any(), any());
	}

	@Test
	void testSubmitBulkRecords_SingleProducerPlusUnreadableElements_StillProcessed() {
		when(ingestionService.ingest(any(), eq(context))).thenThrow(
				new TraceValidationException(TraceErrorResponseType.INVALID_ASSERTION, "missing:trace.signed_at"));

		Response response = impl.submitBulkRecords(body("[{\"producer\":\"p-1\"},5,[1],{\"a\":1},"
				+ "{\"producer\":7},{\"producer\":\"p-1\"}]"), httpServletRequest, null);

		assertEquals(207, response.getStatus());
		TraceBulkIngestionResponse dto = (TraceBulkIngestionResponse) response.getEntity();
		assertEquals(6, dto.getResults().size());
		verify(ingestionService, times(6)).ingest(any(), eq(context));
	}

	@Test
	void testSubmitBulkRecords_NestedOrNonStringProducer_NotCounted() {
		when(ingestionService.ingest(any(), eq(context)))
				.thenReturn(AcceptanceResult.fromStored(storedRecord(false), false));

		Response response = impl.submitBulkRecords(body("[{\"producer\":\"p-1\"},{\"producer\":{\"producer\":\"p-2\"}},"
				+ "{\"producer\":null},{\"trace\":{\"producer\":\"p-3\"}}]"), httpServletRequest, null);

		assertEquals(207, response.getStatus());
		verify(ingestionService, times(4)).ingest(any(), eq(context));
	}

	@Test
	void testSubmitBulkRecords_ExactJsonMembers_AcceptedAndRejectedEntries() throws Exception {
		when(ingestionService.ingest(any(), eq(context))).thenAnswer(inv -> {
			String text = readAll(inv.getArgument(0));
			if (text.contains("good")) {
				return AcceptanceResult.fromStored(storedRecord(false), false);
			}
			throw new TraceValidationException(TraceErrorResponseType.INVALID_ASSERTION, "missing:trace.signed_at");
		});

		Response response = impl.submitBulkRecords(
				body("[{\"producer\":\"cedarling-fleet-1\",\"record_id\":\"r-good\",\"m\":\"good\"},"
						+ "{\"producer\":\"cedarling-fleet-1\",\"record_id\":\"r-bad\",\"m\":\"bad\"},"
						+ "{\"m\":\"bad\"},7]"),
				httpServletRequest, null);

		com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
		com.fasterxml.jackson.databind.JsonNode tree = mapper.readTree(mapper.writeValueAsString(response.getEntity()));
		com.fasterxml.jackson.databind.JsonNode results = tree.get("results");
		assertEquals(4, results.size());

		List<String> acceptedMembers = List.of("index", "accepted", "producer_id", "record_id", "content_digest",
				"receipt_sequence", "received_at", "idempotent_replay", "coverage_gap_flag",
				"chain_link_failure_flag", "equivocation_flag", "late_flag", "policy_mismatch_flag",
				"reserved_member_flag", "reserved_members");
		assertEquals(acceptedMembers, fieldNames(results.get(0)));
		assertEquals(0, results.get(0).get("index").intValue());
		assertTrue(results.get(0).get("accepted").booleanValue());
		assertEquals("cedarling-fleet-1", results.get(0).get("producer_id").textValue());
		assertEquals("record-1", results.get(0).get("record_id").textValue());
		assertEquals(108422L, results.get(0).get("receipt_sequence").longValue());
		assertFalse(results.get(0).get("idempotent_replay").booleanValue());

		assertEquals(List.of("index", "accepted", "producer_id", "record_id", "error"), fieldNames(results.get(1)));
		assertFalse(results.get(1).get("accepted").booleanValue());
		assertEquals("cedarling-fleet-1", results.get(1).get("producer_id").textValue());
		assertEquals("r-bad", results.get(1).get("record_id").textValue());
		assertEquals(List.of("error", "error_description", "reason"), fieldNames(results.get(1).get("error")));
		assertEquals("invalid_assertion", results.get(1).get("error").get("error").textValue());
		assertEquals("missing:trace.signed_at", results.get(1).get("error").get("reason").textValue());

		assertEquals(List.of("index", "accepted", "error"), fieldNames(results.get(2)));
		assertEquals(List.of("index", "accepted", "error"), fieldNames(results.get(3)));
	}

	private static List<String> fieldNames(com.fasterxml.jackson.databind.JsonNode node) {
		List<String> names = new java.util.ArrayList<>();
		node.fieldNames().forEachRemaining(names::add);
		return names;
	}

	@Test
	void testSubmitBulkRecords_RawTextSliceFidelity_PreservesExactSourceText() throws Exception {
		when(ingestionService.ingest(any(), eq(context)))
				.thenReturn(AcceptanceResult.fromStored(storedRecord(false), false));

		String first = "{\"a\":  1,\"b\":[1,2,3]}";
		String second = "{ \"nested\" : { \"x\" : \"y\" } }";
		impl.submitBulkRecords(body("[" + first + "," + second + "]"), httpServletRequest, null);

		ArgumentCaptor<InputStream> captor = ArgumentCaptor.forClass(InputStream.class);
		verify(ingestionService, times(2)).ingest(captor.capture(), eq(context));

		List<InputStream> slices = captor.getAllValues();
		assertEquals(first, readAll(slices.get(0)));
		assertEquals(second, readAll(slices.get(1)));
	}

	@Test
	void testSubmitBulkRecords_ScalarAndMultibyteElements_ForwardedWithExactSourceText() throws Exception {
		when(ingestionService.ingest(any(), eq(context)))
				.thenReturn(AcceptanceResult.fromStored(storedRecord(false), false));

		String scalar = "42";
		String multibyte = "{ \"note\" : \"caf\u00e9 \u65e5\u672c \uD83D\uDE00\" }";
		impl.submitBulkRecords(body("[" + scalar + ",  " + multibyte + "]"), httpServletRequest, null);

		ArgumentCaptor<InputStream> captor = ArgumentCaptor.forClass(InputStream.class);
		verify(ingestionService, times(2)).ingest(captor.capture(), eq(context));

		List<InputStream> slices = captor.getAllValues();
		assertEquals(scalar, readAll(slices.get(0)));
		assertEquals(multibyte, readAll(slices.get(1)));
	}

	@Test
	void testSubmitBulkRecords_EmptyArray_Returns400() {
		InputStream requestBody = body("[]");
		WebApplicationException ex = assertThrows(WebApplicationException.class,
				() -> impl.submitBulkRecords(requestBody, httpServletRequest, null));

		assertEquals(400, ex.getResponse().getStatus());
		verify(ingestionService, never()).ingest(any(), any());
		verify(applicationAuditLogger).log(any(), eq(false));
	}

	@Test
	void testSubmitBulkRecords_NotArray_Returns400() {
		InputStream requestBody = body("{}");
		WebApplicationException ex = assertThrows(WebApplicationException.class,
				() -> impl.submitBulkRecords(requestBody, httpServletRequest, null));

		assertEquals(400, ex.getResponse().getStatus());
		verify(ingestionService, never()).ingest(any(), any());
	}

	@Test
	void testSubmitBulkRecords_TooManyRecords_Returns400BeforeAnyIngest() {
		traceConfiguration.setMaxBulkRecords(1);

		InputStream requestBody = body("[{\"a\":1},{\"b\":2}]");
		WebApplicationException ex = assertThrows(WebApplicationException.class,
				() -> impl.submitBulkRecords(requestBody, httpServletRequest, null));

		assertEquals(400, ex.getResponse().getStatus());
		verify(ingestionService, never()).ingest(any(), any());
	}

	@Test
	void testSubmitBulkRecords_BodyExceedsMaxBulkRequestBytes_Returns400BeforeAnyIngest() {
		traceConfiguration.setMaxBulkRequestBytes(16);

		InputStream requestBody = body("[{\"a\":\"this element alone is already longer than 16 bytes\"}]");
		WebApplicationException ex = assertThrows(WebApplicationException.class,
				() -> impl.submitBulkRecords(requestBody, httpServletRequest, null));

		assertEquals(400, ex.getResponse().getStatus());
		verify(ingestionService, never()).ingest(any(), any());
		verify(applicationAuditLogger).log(any(), eq(false));
	}

	@Test
	void testSubmitBulkRecords_ClientNotBound_Returns403() {
		when(evidenceDomainResolver.resolve(any()))
				.thenThrow(new TraceValidationException(TraceErrorResponseType.CLIENT_NOT_BOUND, "no_domain_binding"));

		InputStream requestBody = body("[{\"a\":1}]");
		WebApplicationException ex = assertThrows(WebApplicationException.class,
				() -> impl.submitBulkRecords(requestBody, httpServletRequest, null));

		assertEquals(403, ex.getResponse().getStatus());
		verify(ingestionService, never()).ingest(any(), any());
		verify(applicationAuditLogger).log(any(), eq(false));
	}

	@Test
	void testSubmitBulkRecords_DisabledFeature_Returns400InvalidRequest() {
		traceConfiguration.setEnabled(false);

		InputStream requestBody = body("[{\"a\":1}]");
		WebApplicationException ex = assertThrows(WebApplicationException.class,
				() -> impl.submitBulkRecords(requestBody, httpServletRequest, null));

		assertEquals(400, ex.getResponse().getStatus());
		verify(submitterIdentityService, never()).resolve(any());
		verify(applicationAuditLogger).log(any(), eq(false));
	}

	// -- gRPC calls --------------------------------------------------------------------------------

	private void bindServletRequest(HttpServletRequest request) throws ReflectiveOperationException {
		java.lang.reflect.Field field = io.jans.lock.service.ws.rs.base.BaseResource.class.getDeclaredField("httpRequest");
		field.setAccessible(true);
		field.set(impl, request);
	}

	@Test
	void testGetRecord_GrpcCall_IgnoresServletRequestAndAuditsContextIp() throws Exception {
		bindServletRequest(httpServletRequest);
		when(retrievalService.findRecord(DOMAIN, "record-1", null)).thenReturn(storedRecord(false));

		io.grpc.Context.current().withValue(io.jans.lock.util.ServerUtil.CLIENT_IP_CONTEXT_KEY, "10.1.2.3")
				.run(() -> impl.getRecord("record-1", null));

		verify(submitterIdentityService, org.mockito.Mockito.atLeastOnce()).resolve(null);
		org.mockito.Mockito.verifyNoInteractions(httpServletRequest);
		org.mockito.ArgumentCaptor<io.jans.core.cedarling.model.AuditLogEntry> entry = org.mockito.ArgumentCaptor
				.forClass(io.jans.core.cedarling.model.AuditLogEntry.class);
		verify(applicationAuditLogger).log(entry.capture(), eq(true));
		assertEquals("10.1.2.3", entry.getValue().getIp());
	}

	@Test
	void testSubmitRecord_GrpcCall_ResolvesIdentityWithoutServletRequest() throws Exception {
		bindServletRequest(httpServletRequest);
		when(ingestionService.ingest(any(), org.mockito.ArgumentMatchers.eq(context)))
				.thenReturn(AcceptanceResult.fromStored(storedRecord(false), false));

		io.grpc.Context.current().withValue(io.jans.lock.util.ServerUtil.CLIENT_IP_CONTEXT_KEY, "10.1.2.3")
				.run(() -> impl.submitRecord(body(), null, null));

		verify(submitterIdentityService).resolve(null);
	}

	@Test
	void testGetRecord_RestCall_ResolvesIdentityFromServletRequest() throws Exception {
		bindServletRequest(httpServletRequest);
		when(retrievalService.findRecord(DOMAIN, "record-1", null)).thenReturn(storedRecord(false));

		impl.getRecord("record-1", null);

		verify(submitterIdentityService, org.mockito.Mockito.atLeastOnce()).resolve(httpServletRequest);
	}

	// -- annotation fixture check ------------------------

	@Test
	void testInterfaceMethod_CarriesBothProtectionAnnotationsWithMatchingIdAndPath() throws Exception {
		java.lang.reflect.Method method = TraceRestWebService.class.getDeclaredMethod("submitRecord",
				InputStream.class, HttpServletRequest.class, jakarta.ws.rs.core.SecurityContext.class);

		ProtectedApi protectedApi = method.getAnnotation(ProtectedApi.class);
		ProtectedCedarlingApi cedarlingApi = method.getAnnotation(ProtectedCedarlingApi.class);

		assertNotNull(protectedApi, "@ProtectedApi missing on submitRecord");
		assertNotNull(cedarlingApi, "@ProtectedCedarlingApi missing on submitRecord");

		assertEquals(1, protectedApi.scopes().length);
		assertEquals(ApiAccessConstants.LOCK_TRACE_WRITE_ACCESS, protectedApi.scopes()[0]);
		assertEquals("SubmitRecord", protectedApi.grpcMethodName());

		assertEquals("Jans::Action::\"POST\"", cedarlingApi.action());
		assertEquals("Jans::HTTP_Request", cedarlingApi.resource());
		assertEquals("lock_audit_trace_write", cedarlingApi.id());
		assertEquals("/audit/trace", cedarlingApi.path());
	}

	@Test
	void testInterfaceMethod_SubmitBulkRecords_CarriesBothProtectionAnnotationsWithMatchingIdAndPath()
			throws Exception {
		java.lang.reflect.Method method = TraceRestWebService.class.getDeclaredMethod("submitBulkRecords",
				InputStream.class, HttpServletRequest.class, jakarta.ws.rs.core.SecurityContext.class);

		ProtectedApi protectedApi = method.getAnnotation(ProtectedApi.class);
		ProtectedCedarlingApi cedarlingApi = method.getAnnotation(ProtectedCedarlingApi.class);

		assertNotNull(protectedApi, "@ProtectedApi missing on submitBulkRecords");
		assertNotNull(cedarlingApi, "@ProtectedCedarlingApi missing on submitBulkRecords");

		assertEquals(1, protectedApi.scopes().length);
		assertEquals(ApiAccessConstants.LOCK_TRACE_WRITE_ACCESS, protectedApi.scopes()[0]);
		assertEquals("SubmitBulkRecords", protectedApi.grpcMethodName());

		assertEquals("Jans::Action::\"POST\"", cedarlingApi.action());
		assertEquals("Jans::HTTP_Request", cedarlingApi.resource());
		assertEquals("lock_audit_trace_bulk_write", cedarlingApi.id());
		assertEquals("/audit/trace/bulk", cedarlingApi.path());
	}

}
