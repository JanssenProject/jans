/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.ws.rs.trace;

import static io.jans.lock.service.util.LogEscaper.escapeLog;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.apache.commons.io.IOUtils;
import org.apache.commons.io.input.BoundedInputStream;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.jans.as.model.error.DefaultErrorResponse;
import io.jans.core.cedarling.model.AuditActionType;
import io.jans.core.cedarling.model.AuditLogEntry;
import io.jans.lock.model.config.AppConfiguration;
import io.jans.lock.model.error.ErrorResponseFactory;
import io.jans.lock.model.error.TraceErrorResponseType;
import io.jans.lock.model.trace.api.TraceAcceptanceResponse;
import io.jans.lock.model.trace.api.TraceBulkIngestionResponse;
import io.jans.lock.model.trace.api.TraceBulkResultEntry;
import io.jans.lock.model.trace.api.TraceErrorResponse;
import io.jans.lock.model.trace.api.TraceExecutionItemResponse;
import io.jans.lock.model.trace.api.TraceExecutionPageResponse;
import io.jans.lock.model.trace.api.TraceExecutionResponse;
import io.jans.lock.model.trace.api.TraceFindingResponse;
import io.jans.lock.model.trace.api.TraceIdentityResponse;
import io.jans.lock.model.trace.api.TraceIngestionResponse;
import io.jans.lock.model.trace.api.TraceInvocationItemResponse;
import io.jans.lock.model.trace.api.TraceInvocationPageResponse;
import io.jans.lock.model.trace.api.TraceLinkResponse;
import io.jans.lock.model.trace.api.TraceRecordExportResponse;
import io.jans.lock.model.trace.api.TraceRecordRef;
import io.jans.lock.model.trace.api.TraceRecordResponse;
import io.jans.lock.model.trace.api.TraceRecordSearchResponse;
import io.jans.lock.model.trace.api.TraceRetentionResponse;
import io.jans.lock.model.trace.api.TraceVerificationResponse;
import io.jans.lock.model.trace.config.TraceConfiguration;
import io.jans.lock.service.app.audit.ApplicationAuditLogger;
import io.jans.lock.trace.crypto.TraceTime;
import io.jans.lock.service.trace.error.TraceErrors;
import io.jans.lock.service.trace.error.TraceStorageException;
import io.jans.lock.service.trace.error.TraceValidationException;
import io.jans.lock.service.trace.identity.EvidenceDomainResolver;
import io.jans.lock.service.trace.identity.SubmitterIdentity;
import io.jans.lock.service.trace.identity.SubmitterIdentityService;
import io.jans.lock.service.trace.identity.TraceRequestContext;
import io.jans.lock.service.trace.ingest.AcceptanceResult;
import io.jans.lock.service.trace.ingest.BatchElement;
import io.jans.lock.service.trace.ingest.BatchOutcome;
import io.jans.lock.service.trace.ingest.TraceIngestionService;
import io.jans.lock.service.trace.investigate.ExecutionItem;
import io.jans.lock.service.trace.investigate.InvestigationPage;
import io.jans.lock.service.trace.investigate.InvocationItem;
import io.jans.lock.service.trace.investigate.LinkReason;
import io.jans.lock.service.trace.investigate.LinkStatus;
import io.jans.lock.service.trace.investigate.RecordRef;
import io.jans.lock.service.trace.investigate.TraceFinding;
import io.jans.lock.service.trace.investigate.TraceInvestigationService;
import io.jans.lock.service.trace.investigate.TraceLink;
import io.jans.lock.service.trace.investigate.TraceRecordView;
import io.jans.lock.service.trace.model.IndexPosition;
import io.jans.lock.service.trace.model.IngestionFlags;
import io.jans.lock.service.trace.model.PolicyRecordQuery;
import io.jans.lock.service.trace.model.ReceiptEntry;
import io.jans.lock.service.trace.model.RecordIdentity;
import io.jans.lock.service.trace.model.StoredTraceRecord;
import io.jans.lock.service.trace.model.VerificationResult;
import io.jans.lock.service.trace.retrieve.HumanIdentityRestriction;
import io.jans.lock.service.trace.retrieve.TraceRetrievalService;
import io.jans.lock.service.trace.store.TraceKeys;
import io.jans.lock.service.ws.rs.base.BaseResource;
import io.jans.lock.util.ServerUtil;
import io.jans.net.InetAddressUtility;
import jakarta.enterprise.context.Dependent;
import jakarta.inject.Inject;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.SecurityContext;

/**
 * REST implementation for {@code POST /audit/trace} (design §11.1) and for
 * {@code GET /audit/trace/records/{record_id}} / {@code GET /audit/trace/executions/{trace_execution_id}}
 * (design §11.2, §11.3) and the record search {@code GET /audit/trace/records}: resolve the submitting client and its evidence domain,
 * hand the raw body to {@link TraceIngestionService} for
 * verification/correlation/receipt-allocation/storage or read via {@link TraceRetrievalService},
 * and map the outcome to the §11.1/§11.2/§11.3 response shapes. Every
 * {@link RuntimeException} raised by the TRACE packages is translated to the structured error body
 * by {@link TraceErrors#toWebApplicationException}.
 *
 * @author Yuriy Movchan
 */
@Dependent
public class TraceRestWebServiceImpl extends BaseResource implements TraceRestWebService {

	private static final String REASON_TRACE_DISABLED = "trace_disabled";

	private static final String REASON_NOT_ARRAY = "not_array";

	private static final String REASON_EMPTY_BULK_RECORDS = "empty_bulk_records";

	private static final String REASON_MAX_BULK_RECORDS_EXCEEDED = "max_bulk_records_exceeded";

	private static final String REASON_BULK_BODY_TOO_LARGE = "bulk_body_too_large";

	private static final String REASON_BULK_MIXED_PRODUCERS = "bulk_mixed_producers";

	private static final String FIELD_PRODUCER = "producer";

	private static final String FIELD_RECORD_ID = "record_id";

	private static final int STATUS_MULTI_STATUS = 207;

	private static final String REASON_UNREADABLE_BODY = "unreadable_body";

	private static final String REASON_MALFORMED_UTF8 = "malformed_utf8";

	private static final String REASON_MALFORMED_JSON = "malformed_json";

	private static final String REASON_TRAILING_CONTENT = "trailing_content";

	private static final int MAX_RECORD_ID_LENGTH = 128;

	private static final int MAX_EXECUTION_ID_LENGTH = 255;

	private static final int MAX_SEARCH_FIELD_LENGTH = 255;

	private static final String REASON_MISSING_SEARCH_FILTER = "missing:producer_id_or_policy_store_id_or_bundle_hash";

	private static final int MIN_COUNT = 1;

	private static final int MAX_COUNT = 1000;

	private static final int DEFAULT_COUNT = 100;

	private static final long SECONDS_PER_DAY = 86400L;

	private static final ObjectMapper ASSERTION_MAPPER = new ObjectMapper();

	@Inject
	private Logger log;

	@Inject
	private AppConfiguration appConfiguration;

	@Inject
	private ErrorResponseFactory errorResponseFactory;

	@Inject
	private SubmitterIdentityService submitterIdentityService;

	@Inject
	private EvidenceDomainResolver evidenceDomainResolver;

	@Inject
	private TraceIngestionService ingestionService;

	@Inject
	private TraceRetrievalService retrievalService;

	@Inject
	private TraceInvestigationService investigationService;

	@Inject
	private HumanIdentityRestriction humanIdentityRestriction;

	@Inject
	private TraceKeys traceKeys;

	@Inject
	private ApplicationAuditLogger applicationAuditLogger;

	private Clock clock = Clock.systemUTC();

	void setClock(Clock clock) {
		this.clock = clock;
	}

	@Override
	public Response submitRecord(InputStream body, HttpServletRequest request, SecurityContext sec) {
		AuditLogEntry auditLogEntry = new AuditLogEntry(getClientIpAddress(), AuditActionType.TRACE_WRITE);

		Response response = null;
		try {
			log.debug("Submitting TRACE record");
			checkEnabled();

			SubmitterIdentity identity = submitterIdentityService.resolve(currentRequest());
			TraceRequestContext context = evidenceDomainResolver.resolve(identity);

			AcceptanceResult result = useBatchPath(appConfiguration.getTraceConfiguration())
					? ingestionService.ingestAsBatch(body, context)
					: ingestionService.ingest(body, context);

			response = Response.status(Response.Status.ACCEPTED)
					.cacheControl(ServerUtil.cacheControlWithNoStoreTransformAndPrivate())
					.header(ServerUtil.PRAGMA, ServerUtil.NO_CACHE).entity(toResponse(result)).build();
			return response;
		} catch (RuntimeException ex) {
			throw TraceErrors.toWebApplicationException(ex, errorResponseFactory);
		} finally {
			applicationAuditLogger.log(auditLogEntry, getResponseResult(response));
		}
	}

	@Override
	public Response submitBulkRecords(InputStream body, HttpServletRequest request, SecurityContext sec) {
		AuditLogEntry auditLogEntry = new AuditLogEntry(getClientIpAddress(), AuditActionType.TRACE_BULK_WRITE);

		Response response = null;
		try {
			log.debug("Submitting TRACE bulk records");
			checkEnabled();

			TraceConfiguration config = appConfiguration.getTraceConfiguration();
			SubmitterIdentity identity = submitterIdentityService.resolve(currentRequest());
			TraceRequestContext context = evidenceDomainResolver.resolve(identity);

			List<String> elements = splitBulkElements(body, config);
			List<ElementIdentifiers> identifiers = scanElementIdentifiers(elements, config);
			requireSingleProducer(identifiers);

			List<TraceBulkResultEntry> results;
			if (useBatchPath(config)) {
				results = ingestBatch(elements, identifiers, context);
			} else {
				results = new ArrayList<>(elements.size());
				for (int index = 0; index < elements.size(); index++) {
					results.add(ingestOne(index, elements.get(index), identifiers.get(index), context));
				}
			}

			TraceBulkIngestionResponse dto = new TraceBulkIngestionResponse();
			dto.setResults(results);

			response = Response.status(STATUS_MULTI_STATUS)
					.cacheControl(ServerUtil.cacheControlWithNoStoreTransformAndPrivate())
					.header(ServerUtil.PRAGMA, ServerUtil.NO_CACHE).entity(dto).build();
			return response;
		} catch (RuntimeException ex) {
			throw TraceErrors.toWebApplicationException(ex, errorResponseFactory);
		} finally {
			applicationAuditLogger.log(auditLogEntry, getResponseResult(response));
		}
	}

	@Override
	public Response getRecord(String recordId, String producerId) {
		AuditLogEntry auditLogEntry = newAuditLogEntry(AuditActionType.TRACE_RECORD_READ);

		Response response = null;
		try {
			if (log.isDebugEnabled()) {
				log.debug("Retrieving TRACE record, recordId: {}", escapeLog(recordId));
			}
			checkEnabled();
			requireMaxLength(recordId, MAX_RECORD_ID_LENGTH, FIELD_RECORD_ID);

			SubmitterIdentity identity = submitterIdentityService.resolve(currentRequest());
			TraceRequestContext context = evidenceDomainResolver.resolve(identity);
			StoredTraceRecord stored = retrievalService.findRecord(context.getEvidenceDomainId(), recordId, producerId);

			response = Response.ok(toRecordResponse(stored, retrievalService.findReceiptState(stored), mustRestrictHumanIdentity(identity))).cacheControl(ServerUtil.cacheControl(true))
					.header(ServerUtil.PRAGMA, ServerUtil.NO_CACHE).build();
			return response;
		} catch (RuntimeException ex) {
			throw TraceErrors.toWebApplicationException(ex, errorResponseFactory);
		} finally {
			applicationAuditLogger.log(auditLogEntry, getResponseResult(response));
		}
	}

	@Override
	public Response searchRecords(String policyStoreId, String policyStoreVersion, String bundleHash,
			String producerId, String eventKind, String receivedFrom, String receivedTo, int start, int count) {
		AuditLogEntry auditLogEntry = newAuditLogEntry(AuditActionType.TRACE_RECORD_READ);

		Response response = null;
		try {
			if (log.isDebugEnabled()) {
				log.debug("Searching TRACE records, policyStoreId: {}, policyStoreVersion: {}, bundleHash: {}",
						escapeLog(policyStoreId), escapeLog(policyStoreVersion), escapeLog(bundleHash));
			}
			checkEnabled();
			checlStart(start);
			requireCountInRange(count);
			String storeId = blankToNull(policyStoreId);
			String version = blankToNull(policyStoreVersion);
			String hash = blankToNull(bundleHash);
			String producer = blankToNull(producerId);
			String kind = blankToNull(eventKind);
			if (producer == null && storeId == null && hash == null) {
				throw new TraceValidationException(TraceErrorResponseType.INVALID_REQUEST, REASON_MISSING_SEARCH_FILTER);
			}
			requireMaxLength(producer, MAX_SEARCH_FIELD_LENGTH, "producer_id");
			requireMaxLength(kind, MAX_SEARCH_FIELD_LENGTH, "event_kind");
			requireMaxLength(storeId, MAX_SEARCH_FIELD_LENGTH, "policy_store_id");
			requireMaxLength(version, MAX_SEARCH_FIELD_LENGTH, "policy_store_version");
			requireMaxLength(hash, MAX_SEARCH_FIELD_LENGTH, "bundle_hash");
			Long fromMs = parseTimestamp(receivedFrom, "received_from");
			Long toMs = parseTimestamp(receivedTo, "received_to");
			if (fromMs != null && toMs != null && fromMs > toMs) {
				throw new TraceValidationException(TraceErrorResponseType.INVALID_REQUEST, "invalid:received_to");
			}

			SubmitterIdentity identity = submitterIdentityService.resolve(currentRequest());
			TraceRequestContext context = evidenceDomainResolver.resolve(identity);
			List<StoredTraceRecord> records = retrievalService.findRecordsByPolicy(context.getEvidenceDomainId(),
					new PolicyRecordQuery(storeId, version, hash, producer, kind, fromMs, toMs), start, count);

			TraceRecordSearchResponse dto = new TraceRecordSearchResponse();
			dto.setRecords(toRecordResponses(records, mustRestrictHumanIdentity(identity)));
			response = Response.ok(dto).cacheControl(ServerUtil.cacheControl(true))
					.header(ServerUtil.PRAGMA, ServerUtil.NO_CACHE).build();
			return response;
		} catch (RuntimeException ex) {
			throw TraceErrors.toWebApplicationException(ex, errorResponseFactory);
		} finally {
			applicationAuditLogger.log(auditLogEntry, getResponseResult(response));
		}
	}

	private static String blankToNull(String value) {
		return StringUtils.isBlank(value) ? null : value;
	}

	private static Long parseTimestamp(String value, String fieldName) {
		if (StringUtils.isBlank(value)) {
			return null;
		}
		return parseInstant(value, fieldName).toEpochMilli();
	}

	private static Instant parseInstant(String value, String fieldName) {
		try {
			return OffsetDateTime.parse(value.trim()).toInstant();
		} catch (DateTimeParseException ex) {
			throw new TraceValidationException(TraceErrorResponseType.INVALID_REQUEST, "invalid:" + fieldName, ex);
		}
	}

	@Override
	public Response getExecution(String traceExecutionId, String executionAuthority, int start, int count) {
		AuditLogEntry auditLogEntry = newAuditLogEntry(AuditActionType.TRACE_EXECUTION_READ);

		Response response = null;
		try {
			if (log.isDebugEnabled()) {
				log.debug("Retrieving TRACE execution, traceExecutionId: {}", escapeLog(traceExecutionId));
			}
			checkEnabled();
			checlStart(start);
			requireMaxLength(traceExecutionId, MAX_EXECUTION_ID_LENGTH, "trace_execution_id");
			if (StringUtils.isNotBlank(executionAuthority)) {
				requireMaxLength(executionAuthority, MAX_EXECUTION_ID_LENGTH, "execution_authority");
			}
			requireCountInRange(count);
			SubmitterIdentity identity = submitterIdentityService.resolve(currentRequest());
			TraceRequestContext context = evidenceDomainResolver.resolve(identity);
			String domainId = context.getEvidenceDomainId();
			TraceRetrievalService.ExecutionResult result = retrievalService.getExecution(domainId, traceExecutionId,
					executionAuthority, start, count);

			response = Response
					.ok(toExecutionResponse(result.getExecutionAuthority(), traceExecutionId, result.getRecords(),
						mustRestrictHumanIdentity(identity)))
					.cacheControl(ServerUtil.cacheControl(true)).header(ServerUtil.PRAGMA, ServerUtil.NO_CACHE).build();
			return response;
		} catch (RuntimeException ex) {
			throw TraceErrors.toWebApplicationException(ex, errorResponseFactory);
		} finally {
			applicationAuditLogger.log(auditLogEntry, getResponseResult(response));
		}
	}

	@Override
	public Response investigateExecutions(String personIssuer, String personSub, String from, String to,
			String cursor, int count) {
		AuditLogEntry auditLogEntry = newAuditLogEntry(AuditActionType.TRACE_INVESTIGATE);

		Response response = null;
		String clientId = null;
		String personSubPseudonym = null;
		int resultCount = -1;
		try {
			checkEnabled();
			CallerLookup caller = lookupCaller();
			clientId = caller.clientIdOrNull();
			String issuer = requireText(personIssuer, "person_issuer");
			String sub = requireText(personSub, "person_sub");
			InvestigationWindow window = parseWindow(from, to, cursor, count);

			TraceRequestContext context = evidenceDomainResolver.resolve(caller.require());
			clientId = context.getClientId();
			personSubPseudonym = traceKeys.humanSubjectKey(context.getEvidenceDomainId(), issuer, sub);
			TraceExecutionPageResponse dto = new TraceExecutionPageResponse();
			if (window.isEmpty()) {
				dto.setItems(new ArrayList<>());
			} else {
				InvestigationPage<ExecutionItem> found = investigationService.findExecutionsByInitiator(
						context.getEvidenceDomainId(), issuer, sub, window.fromSec, window.toSecExclusive,
						window.after, window.count);
				dto.setItems(found.getItems().stream().map(this::toExecutionItem).collect(Collectors.toList()));
				dto.setNextCursor(nextCursor(found));
			}
			resultCount = dto.getItems().size();
			response = Response.ok(dto).cacheControl(ServerUtil.cacheControl(true))
					.header(ServerUtil.PRAGMA, ServerUtil.NO_CACHE).build();
			return response;
		} catch (RuntimeException ex) {
			throw TraceErrors.toWebApplicationException(ex, errorResponseFactory);
		} finally {
			log.info("TRACE investigation, endpoint: investigateExecutions, clientId: {}, person_issuer: {}, person_sub_pseudonym: {}, from: {}, to: {}, cursor: {}, count: {}, resultCount: {}",
					escapeLog(clientId), escapeLog(personIssuer), escapeLog(personSubPseudonym), escapeLog(from),
					escapeLog(to), escapeLog(cursor), count, resultCount);
			describeInvestigation(auditLogEntry, "investigateExecutions", clientId, from, to, cursor, count, resultCount)
					.addDetail("person_issuer", personIssuer).addDetail("person_sub_pseudonym", personSubPseudonym);
			applicationAuditLogger.log(auditLogEntry, getResponseResult(response));
		}
	}

	@Override
	public Response investigateInvocations(String resourceType, String resourceId, String from, String to,
			String cursor, int count) {
		AuditLogEntry auditLogEntry = newAuditLogEntry(AuditActionType.TRACE_INVESTIGATE);

		Response response = null;
		String clientId = null;
		int resultCount = -1;
		try {
			checkEnabled();
			CallerLookup caller = lookupCaller();
			clientId = caller.clientIdOrNull();
			String type = requireText(resourceType, "resource_type");
			String id = requireText(resourceId, "resource_id");
			InvestigationWindow window = parseWindow(from, to, cursor, count);

			TraceRequestContext context = evidenceDomainResolver.resolve(caller.require());
			clientId = context.getClientId();
			TraceInvocationPageResponse dto = new TraceInvocationPageResponse();
			if (window.isEmpty()) {
				dto.setItems(new ArrayList<>());
			} else {
				InvestigationPage<InvocationItem> found = investigationService.findInvocationsByResource(
						context.getEvidenceDomainId(), type, id, window.fromSec, window.toSecExclusive, window.after,
						window.count);
				dto.setItems(found.getItems().stream().map(this::toInvocationItem).collect(Collectors.toList()));
				dto.setNextCursor(nextCursor(found));
			}
			resultCount = dto.getItems().size();
			response = Response.ok(dto).cacheControl(ServerUtil.cacheControl(true))
					.header(ServerUtil.PRAGMA, ServerUtil.NO_CACHE).build();
			return response;
		} catch (RuntimeException ex) {
			throw TraceErrors.toWebApplicationException(ex, errorResponseFactory);
		} finally {
			log.info("TRACE investigation, endpoint: investigateInvocations, clientId: {}, resource_type: {}, resource_id: {}, from: {}, to: {}, cursor: {}, count: {}, resultCount: {}",
					escapeLog(clientId), escapeLog(resourceType), escapeLog(resourceId), escapeLog(from), escapeLog(to),
					escapeLog(cursor), count, resultCount);
			describeInvestigation(auditLogEntry, "investigateInvocations", clientId, from, to, cursor, count, resultCount)
					.addDetail("resource_type", resourceType).addDetail("resource_id", resourceId);
			applicationAuditLogger.log(auditLogEntry, getResponseResult(response));
		}
	}

	@Override
	public Response exportRecords(String cursor, int count) {
		AuditLogEntry auditLogEntry = newAuditLogEntry(AuditActionType.TRACE_RECORD_READ);

		Response response = null;
		String clientId = null;
		int resultCount = -1;
		boolean hasMore = false;
		try {
			checkEnabled();
			CallerLookup caller = lookupCaller();
			clientId = caller.clientIdOrNull();
			requireCountInRange(count);
			long afterSeq = ExportCursor.decode(cursor);

			TraceRequestContext context = evidenceDomainResolver.resolve(caller.require());
			clientId = context.getClientId();
			TraceRetrievalService.ExportPage page = retrievalService.exportRecords(context.getEvidenceDomainId(),
					afterSeq, count);
			List<StoredTraceRecord> records = page.getRecords();

			TraceRecordExportResponse dto = new TraceRecordExportResponse();
			dto.setRecords(toRecordResponses(records, false));
			dto.setHasMore(page.isHasMore());
			if (records.isEmpty()) {
				dto.setNextCursor(StringUtils.isBlank(cursor) ? null : cursor);
			} else {
				dto.setNextCursor(ExportCursor.encode(records.get(records.size() - 1).getReceipt().getReceiptSequence()));
			}
			resultCount = records.size();
			hasMore = page.isHasMore();
			response = Response.ok(dto).cacheControl(ServerUtil.cacheControl(true))
					.header(ServerUtil.PRAGMA, ServerUtil.NO_CACHE).build();
			return response;
		} catch (RuntimeException ex) {
			throw TraceErrors.toWebApplicationException(ex, errorResponseFactory);
		} finally {
			log.info("TRACE export, clientId: {}, cursor: {}, count: {}, resultCount: {}, hasMore: {}",
					escapeLog(clientId), escapeLog(cursor), count, resultCount, hasMore);
			applicationAuditLogger.log(auditLogEntry, getResponseResult(response));
		}
	}

	private static String requireText(String value, String fieldName) {
		if (StringUtils.isBlank(value)) {
			throw new TraceValidationException(TraceErrorResponseType.INVALID_REQUEST, "missing:" + fieldName);
		}
		return value;
	}

	/**
	 * Builds the search window. The lower bound is raised to the search retention horizon
	 * ({@code now - investigationSearchRetentionDays}); linked records are not limited by it. When the
	 * configured maximum page size is below the JAX-RS default of 100, an incoming count of 100 cannot be
	 * told from an omitted count and is lowered to the maximum.
	 */
	private InvestigationWindow parseWindow(String from, String to, String cursor, int count) {
		TraceConfiguration config = appConfiguration.getTraceConfiguration();
		int maxPageSize = config.getInvestigationMaxPageSize();
		int effectiveCount = count == DEFAULT_COUNT && maxPageSize < DEFAULT_COUNT ? maxPageSize : count;
		requireCountInRange(effectiveCount, maxPageSize);
		Instant fromAt = parseInstant(requireText(from, "from"), "from");
		Instant toAt = parseInstant(requireText(to, "to"), "to");
		if (!fromAt.isBefore(toAt)) {
			throw new TraceValidationException(TraceErrorResponseType.INVALID_REQUEST, "invalid:interval");
		}
		IndexPosition after = InvestigationCursor.decode(cursor);
		long horizonSec = Instant.now(clock).getEpochSecond()
				- config.getInvestigationSearchRetentionDays() * SECONDS_PER_DAY;
		long fromSec = Math.max(ceilSeconds(fromAt), horizonSec);
		return new InvestigationWindow(fromSec, ceilSeconds(toAt), after, effectiveCount);
	}

	private static long ceilSeconds(Instant instant) {
		return instant.getNano() == 0 ? instant.getEpochSecond() : instant.getEpochSecond() + 1;
	}

	private static String nextCursor(InvestigationPage<?> page) {
		return page.hasMore() ? InvestigationCursor.encode(page.getLast()) : null;
	}

	private static final class InvestigationWindow {

		private final long fromSec;

		private final long toSecExclusive;

		private final IndexPosition after;

		private final int count;

		private InvestigationWindow(long fromSec, long toSecExclusive, IndexPosition after, int count) {
			this.fromSec = fromSec;
			this.toSecExclusive = toSecExclusive;
			this.after = after;
			this.count = count;
		}

		private boolean isEmpty() {
			return fromSec >= toSecExclusive;
		}

	}

	private void checlStart(int start) {
		if (start < 0) {
			throw new TraceValidationException(TraceErrorResponseType.INVALID_REQUEST, "start_out_of_range");
		}
	}

	// -- request flow helpers --------------------------------------------------------------------

	private void checkEnabled() {
		if (!appConfiguration.getTraceConfiguration().isEnabled()) {
			throw new TraceValidationException(TraceErrorResponseType.INVALID_REQUEST, REASON_TRACE_DISABLED);
		}
	}

	private boolean useBatchPath(TraceConfiguration config) {
		return config.isBatchIngestEnabled() && ingestionService.isBatchIngestAvailable();
	}

	/**
	 * Resolves the caller once and keeps a failure instead of raising it: {@link CallerLookup#require()} raises it
	 * at the position where the lookup originally ran, so the order of errors is unchanged while the client ID
	 * stays available for the investigation log line.
	 */
	private CallerLookup lookupCaller() {
		try {
			return new CallerLookup(submitterIdentityService.resolve(currentRequest()), null);
		} catch (RuntimeException ex) {
			return new CallerLookup(null, ex);
		}
	}

	/**
	 * Tells whether the response to the caller must withhold human identities: the switch is on and the
	 * token of the caller holds neither {@code trace.investigate} nor {@code trace.admin}.
	 */
	private boolean mustRestrictHumanIdentity(SubmitterIdentity identity) {
		TraceConfiguration config = appConfiguration.getTraceConfiguration();
		if (!config.isRestrictHumanIdentityForReadonly()) {
			return false;
		}
		return HumanIdentityRestriction.appliesTo(config, identity.getScopes());
	}

	private static final class CallerLookup {

		private final SubmitterIdentity identity;

		private final RuntimeException failure;

		private CallerLookup(SubmitterIdentity identity, RuntimeException failure) {
			this.identity = identity;
			this.failure = failure;
		}

		private String clientIdOrNull() {
			return identity == null ? null : identity.getClientId();
		}

		private SubmitterIdentity require() {
			if (failure != null) {
				throw failure;
			}
			return identity;
		}
	}

	private void requireMaxLength(String value, int maxLength, String fieldName) {
		if (value != null && value.length() > maxLength) {
			throw new TraceValidationException(TraceErrorResponseType.INVALID_REQUEST, "too_long:" + fieldName);
		}
	}

	private void requireCountInRange(int count) {
		requireCountInRange(count, MAX_COUNT);
	}

	private void requireCountInRange(int count, int maxCount) {
		if (count < MIN_COUNT || count > maxCount) {
			throw new TraceValidationException(TraceErrorResponseType.INVALID_REQUEST, "count_out_of_range");
		}
	}

	/**
	 * Adds the request parameters and the result count of an investigation call to its audit entry. Only the
	 * count of the result is recorded, never its content, and a count of {@code -1} (call failed before a result
	 * existed) is left out.
	 */
	private AuditLogEntry describeInvestigation(AuditLogEntry entry, String endpoint, String clientId, String from,
			String to, String cursor, int count, int resultCount) {
		entry.addDetail("client_id", clientId).addDetail("endpoint", endpoint).addDetail("from", from)
				.addDetail("to", to).addDetail("cursor", cursor).addDetail("count", count);
		if (resultCount >= 0) {
			entry.addDetail("result_count", resultCount);
		}
		return entry;
	}

	private AuditLogEntry newAuditLogEntry(AuditActionType actionType) {
		return new AuditLogEntry(getClientIpAddress(), actionType);
	}

	private HttpServletRequest currentRequest() {
		return ServerUtil.isGrpcCall() ? null : getHttpRequest();
	}

	private String getClientIpAddress() {
		HttpServletRequest request = currentRequest();
		return request == null ? ServerUtil.getClientContextIpAddress() : InetAddressUtility.getIpAddress(request);
	}

	// -- bulk ingestion -----------------------------------------------------

	/**
	 * Verifies and ingests one array element, never throwing: a failure of {@code ingestionService}
	 * becomes a per-item {@code error} entry instead of aborting the batch (continue-on-error).
	 *
	 * @param elementRaw the element's exact source text, sliced by {@link #splitBulkElements}; fed
	 *                   to the same ingestion pipeline a standalone submission would use, so
	 *                   raw-evidence immutability and the digest and signature checks hold per item
	 * @param identifiers the identifiers pre-scanned from the element, echoed on a rejected entry
	 */
	private TraceBulkResultEntry ingestOne(int index, String elementRaw, ElementIdentifiers identifiers,
			TraceRequestContext context) {
		try {
			InputStream slice = new ByteArrayInputStream(elementRaw.getBytes(StandardCharsets.UTF_8));
			return acceptedEntry(index, ingestionService.ingest(slice, context));
		} catch (RuntimeException ex) {
			return rejectedEntry(index, identifiers, ex);
		}
	}

	/**
	 * Ingests all elements with one {@code ingestBatch} call and maps each outcome exactly as
	 * {@link #ingestOne} maps the result or failure of a single element. A failure of the call itself
	 * (the service reports per-element failures as outcomes) becomes the failure of every element.
	 */
	private List<TraceBulkResultEntry> ingestBatch(List<String> elements, List<ElementIdentifiers> identifiers,
			TraceRequestContext context) {
		List<BatchElement> batch = new ArrayList<>(elements.size());
		for (int index = 0; index < elements.size(); index++) {
			batch.add(new BatchElement(index, elements.get(index).getBytes(StandardCharsets.UTF_8)));
		}

		List<BatchOutcome> outcomes = null;
		RuntimeException failure = null;
		try {
			outcomes = ingestionService.ingestBatch(batch, context);
		} catch (RuntimeException ex) {
			failure = ex;
		}

		List<TraceBulkResultEntry> results = new ArrayList<>(elements.size());
		for (int index = 0; index < elements.size(); index++) {
			if (outcomes == null) {
				results.add(rejectedEntry(index, identifiers.get(index), failure));
			} else if (outcomes.get(index).isAccepted()) {
				results.add(acceptedEntry(index, outcomes.get(index).getResult()));
			} else {
				results.add(rejectedEntry(index, identifiers.get(index), outcomes.get(index).getError()));
			}
		}
		return results;
	}

	private TraceBulkResultEntry acceptedEntry(int index, AcceptanceResult result) {
		TraceBulkResultEntry entry = new TraceBulkResultEntry();
		entry.setIndex(index);
		entry.setAccepted(true);
		applyAcceptance(entry, toResponse(result));
		return entry;
	}

	private TraceBulkResultEntry rejectedEntry(int index, ElementIdentifiers identifiers, RuntimeException ex) {
		TraceBulkResultEntry entry = new TraceBulkResultEntry();
		entry.setIndex(index);
		entry.setAccepted(false);
		entry.setProducerId(identifiers.producer);
		entry.setRecordId(identifiers.recordId);
		entry.setError(toErrorDto(ex));
		return entry;
	}

	private void applyAcceptance(TraceBulkResultEntry entry, TraceAcceptanceResponse acceptance) {
		entry.setProducerId(acceptance.getProducerId());
		entry.setRecordId(acceptance.getRecordId());
		entry.setContentDigest(acceptance.getContentDigest());
		entry.setReceiptSequence(acceptance.getReceiptSequence());
		entry.setReceivedAt(acceptance.getReceivedAt());
		entry.setIdempotentReplay(acceptance.isIdempotentReplay());
		entry.setCoverageGapFlag(acceptance.isCoverageGapFlag());
		entry.setChainLinkFailureFlag(acceptance.isChainLinkFailureFlag());
		entry.setEquivocationFlag(acceptance.isEquivocationFlag());
		entry.setLateFlag(acceptance.isLateFlag());
		entry.setPolicyMismatchFlag(acceptance.isPolicyMismatchFlag());
		entry.setReservedMemberFlag(acceptance.isReservedMemberFlag());
		entry.setReservedMembers(acceptance.getReservedMembers());
	}

	/**
	 * Reads the top-level string {@code producer} and {@code record_id} of each element without
	 * building a tree or re-serializing it (the element text itself is never altered). The
	 * scan streams the element with the same nesting-depth, string-length and duplicate-key limits
	 * the single-record parser applies, and skips elements longer than {@code maxRequestBytes}
	 * characters (they fail on their own in the ingestion pipeline). An element that is not a JSON object, or
	 * that does not scan cleanly under those limits, yields no identifiers and fails individually.
	 */
	private List<ElementIdentifiers> scanElementIdentifiers(List<String> elements, TraceConfiguration config) {
		StreamReadConstraints constraints = StreamReadConstraints.builder().maxNestingDepth(config.getMaxJsonDepth())
				.maxStringLength(config.getMaxStringLength()).build();
		JsonFactory factory = JsonFactory.builder().streamReadConstraints(constraints).build();
		factory.enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);

		List<ElementIdentifiers> identifiers = new ArrayList<>(elements.size());
		for (String element : elements) {
			identifiers.add(element.length() > config.getMaxRequestBytes() ? ElementIdentifiers.NONE
					: scanElementIdentifiers(factory, element));
		}
		return identifiers;
	}

	private ElementIdentifiers scanElementIdentifiers(JsonFactory factory, String element) {
		String producer = null;
		String recordId = null;
		try (JsonParser parser = factory.createParser(element)) {
			if (parser.nextToken() != JsonToken.START_OBJECT) {
				return ElementIdentifiers.NONE;
			}
			while (parser.nextToken() == JsonToken.FIELD_NAME) {
				String name = parser.currentName();
				JsonToken value = parser.nextToken();
				if (value == JsonToken.VALUE_STRING && FIELD_PRODUCER.equals(name)) {
					producer = parser.getText();
				} else if (value == JsonToken.VALUE_STRING && FIELD_RECORD_ID.equals(name)) {
					recordId = parser.getText();
				} else {
					parser.skipChildren();
				}
			}
		} catch (IOException ex) {
			return ElementIdentifiers.NONE;
		}
		return new ElementIdentifiers(producer, recordId);
	}

	/**
	 * Rejects the whole request when the batch names more than one distinct top-level
	 * {@code producer} (design §11.2), before any element is ingested. Elements without a
	 * readable producer are not counted.
	 */
	private void requireSingleProducer(List<ElementIdentifiers> identifiers) {
		String first = null;
		for (ElementIdentifiers element : identifiers) {
			if (element.producer == null) {
				continue;
			}
			if (first == null) {
				first = element.producer;
			} else if (!first.equals(element.producer)) {
				throw new TraceValidationException(TraceErrorResponseType.INVALID_REQUEST,
						REASON_BULK_MIXED_PRODUCERS);
			}
		}
	}

	private static final class ElementIdentifiers {

		private static final ElementIdentifiers NONE = new ElementIdentifiers(null, null);

		private final String producer;

		private final String recordId;

		private ElementIdentifiers(String producer, String recordId) {
			this.producer = producer;
			this.recordId = recordId;
		}

	}

	private TraceErrorResponse toErrorDto(RuntimeException ex) {
		TraceErrors.Classification classification = TraceErrors.classify(ex);
		DefaultErrorResponse built = errorResponseFactory.buildErrorResponse(classification.getType(),
				classification.getReason());

		TraceErrorResponse dto = new TraceErrorResponse();
		dto.setError(built.getErrorCode());
		dto.setErrorDescription(built.getErrorDescription());
		dto.setReason(built.getReason());
		return dto;
	}

	/**
	 * Splits a {@code POST /audit/trace/bulk} body into the exact source text of each top-level
	 * array element, so every element can be re-fed verbatim to the
	 * single-record pipeline. Whole-request failures only: not an array, wrong element count, body
	 * too large, malformed JSON/UTF-8 &mdash; a structurally invalid individual element (e.g. not a
	 * JSON object) is left for {@link #ingestOne} to report as that item's own error.
	 */
	private List<String> splitBulkElements(InputStream body, TraceConfiguration config) {
		String rawText = readBoundedUtf8(body, config.getMaxBulkRequestBytes());

		JsonFactory factory = new JsonFactory();
		try (JsonParser parser = factory.createParser(rawText)) {
			if (parser.nextToken() != JsonToken.START_ARRAY) {
				throw new TraceValidationException(TraceErrorResponseType.INVALID_REQUEST, REASON_NOT_ARRAY);
			}

			List<String> elements = new ArrayList<>();
			JsonToken token;
			while ((token = parser.nextToken()) != null && token != JsonToken.END_ARRAY) {
				long startOffset = parser.currentTokenLocation().getCharOffset();
				parser.skipChildren();
				long endOffset = parser.currentLocation().getCharOffset();
				elements.add(rawText.substring((int) startOffset, (int) endOffset));

				if (elements.size() > config.getMaxBulkRecords()) {
					throw new TraceValidationException(TraceErrorResponseType.INVALID_REQUEST,
							REASON_MAX_BULK_RECORDS_EXCEEDED);
				}
			}
			if (token == null) {
				throw new TraceValidationException(TraceErrorResponseType.INVALID_REQUEST, REASON_MALFORMED_JSON);
			}
			if (elements.isEmpty()) {
				throw new TraceValidationException(TraceErrorResponseType.INVALID_REQUEST, REASON_EMPTY_BULK_RECORDS);
			}
			if (parser.nextToken() != null) {
				throw new TraceValidationException(TraceErrorResponseType.INVALID_REQUEST, REASON_TRAILING_CONTENT);
			}
			return elements;
		} catch (IOException ex) {
			throw new TraceValidationException(TraceErrorResponseType.INVALID_REQUEST, REASON_MALFORMED_JSON, ex);
		}
	}

	private String readBoundedUtf8(InputStream body, long maxBytes) {
		@SuppressWarnings("deprecation")
		BoundedInputStream bounded = new BoundedInputStream(body, maxBytes + 1);
		byte[] bytes;
		try {
			ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(maxBytes + 1, 1 << 16));
			IOUtils.copy(bounded, out);
			bytes = out.toByteArray();
		} catch (IOException ex) {
			throw new TraceValidationException(TraceErrorResponseType.INVALID_REQUEST, REASON_UNREADABLE_BODY, ex);
		}
		if (bytes.length > maxBytes) {
			throw new TraceValidationException(TraceErrorResponseType.INVALID_REQUEST, REASON_BULK_BODY_TOO_LARGE);
		}

		CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
				.onUnmappableCharacter(CodingErrorAction.REPORT);
		try {
			return decoder.decode(ByteBuffer.wrap(bytes)).toString();
		} catch (CharacterCodingException ex) {
			throw new TraceValidationException(TraceErrorResponseType.INVALID_REQUEST, REASON_MALFORMED_UTF8, ex);
		}
	}

	// -- DTO mapping ------------------------------------------------------------------------------

	private TraceAcceptanceResponse toResponse(AcceptanceResult result) {
		TraceAcceptanceResponse dto = new TraceAcceptanceResponse();
		dto.setAccepted(result.isAccepted());
		dto.setProducerId(result.getProducerId());
		dto.setRecordId(result.getRecordId());
		dto.setContentDigest(result.getContentDigest());
		dto.setReceiptSequence(result.getReceiptSequence());
		dto.setReceivedAt(TraceTime.formatMillis(result.getReceivedAtMs()));
		dto.setIdempotentReplay(result.isIdempotentReplay());
		dto.setCoverageGapFlag(result.isCoverageGapFlag());
		dto.setChainLinkFailureFlag(result.isChainLinkFailureFlag());
		dto.setEquivocationFlag(result.isEquivocationFlag());
		dto.setLateFlag(result.isLateFlag());
		dto.setPolicyMismatchFlag(result.isPolicyMismatchFlag());
		dto.setReservedMemberFlag(result.isReservedMemberFlag());
		dto.setReservedMembers(result.getReservedMembers());
		return dto;
	}

	private TraceExecutionResponse toExecutionResponse(String executionAuthority, String traceExecutionId,
			List<StoredTraceRecord> records, boolean restrictHumanIdentity) {
		TraceExecutionResponse dto = new TraceExecutionResponse();
		dto.setExecutionAuthority(executionAuthority);
		dto.setTraceExecutionId(traceExecutionId);
		dto.setRecords(toRecordResponses(records, restrictHumanIdentity));
		return dto;
	}

	private List<TraceRecordResponse> toRecordResponses(List<StoredTraceRecord> records,
			boolean restrictHumanIdentity) {
		Map<RecordIdentity, String> receiptStates = retrievalService.findReceiptStates(records);
		return records.stream().map(r -> toRecordResponse(r, receiptStates.get(r.getIdentity()), restrictHumanIdentity))
				.collect(Collectors.toList());
	}

	private TraceRecordResponse toRecordResponse(StoredTraceRecord stored, String receiptState,
			boolean restrictHumanIdentity) {
		TraceRecordResponse dto = new TraceRecordResponse();
		dto.setProducerId(stored.getIdentity().getProducerId());
		dto.setRecordId(stored.getIdentity().getRecordId());
		if (stored.isRemoved()) {
			dto.setContentDigest(stored.getContentDigest());
			dto.setVerification(toVerificationResponse(stored.getVerification()));
			dto.setIngestion(toIngestionResponse(stored.getReceipt(), stored.getFlags(), receiptState));
			dto.setRetention(toRetentionResponse(stored.getRemovedAtMs()));
			return dto;
		}
		JsonNode assertion = restrictHumanIdentity ? parseAssertionOrNull(stored.getAssertionRaw())
				: parseAssertion(stored.getAssertionRaw());
		dto.setAssertion(assertion);
		dto.setAssertionRaw(stored.getAssertionRaw());
		dto.setContentDigest(stored.getContentDigest());
		dto.setVerification(toVerificationResponse(stored.getVerification()));
		dto.setIngestion(toIngestionResponse(stored.getReceipt(), stored.getFlags(), receiptState));
		if (restrictHumanIdentity) {
			humanIdentityRestriction.restrict(dto, stored.getIdentity().getDomainId(), assertion);
		}
		return dto;
	}

	private static TraceRetentionResponse toRetentionResponse(long removedAtMs) {
		TraceRetentionResponse dto = new TraceRetentionResponse();
		dto.setStatus(LinkStatus.REMOVED.getWireValue());
		dto.setReason(LinkReason.RETENTION.getWireValue());
		dto.setRemovedAt(TraceTime.formatMillis(removedAtMs));
		return dto;
	}

	private TraceExecutionItemResponse toExecutionItem(ExecutionItem item) {
		TraceExecutionItemResponse dto = new TraceExecutionItemResponse();
		dto.setTraceExecutionId(item.getTraceExecutionId());
		dto.setExecutionAuthority(item.getExecutionAuthority());
		dto.setStartedAt(formatSeconds(item.getStartedAt()));
		dto.setWorkloadId(item.getWorkloadId());
		dto.setSessionId(item.getSessionId());
		dto.setSessionIssuer(item.getSessionIssuer());
		dto.setBootstrapRecord(toRecordRef(item.getBootstrapRef()));
		dto.setAuthentication(toLinkResponse(item.getAuthenticationLink()));
		return dto;
	}

	private TraceInvocationItemResponse toInvocationItem(InvocationItem item) {
		TraceInvocationItemResponse dto = new TraceInvocationItemResponse();
		dto.setInvocationRecord(toRecordRef(item.getInvocationRef()));
		dto.setInvokedAt(formatSeconds(item.getInvokedAt()));
		dto.setAction(item.getAction());
		dto.setOutcome(item.getOutcome());
		dto.setWorkloadId(item.getWorkloadId());
		dto.setTraceExecutionId(item.getTraceExecutionId());
		dto.setExecutionAuthority(item.getExecutionAuthority());
		dto.setInitiator(toIdentityResponse(item.getInitiator()));
		dto.setDecision(toLinkResponse(item.getDecisionLink()));
		dto.setBootstrap(toLinkResponse(item.getBootstrapLink()));
		dto.setAuthentication(toLinkResponse(item.getAuthenticationLink()));
		dto.setFindings(item.getFindings().stream().map(this::toFindingResponse).collect(Collectors.toList()));
		return dto;
	}

	private static String formatSeconds(long epochSeconds) {
		return TraceTime.formatMillis(epochSeconds * 1000L);
	}

	private static TraceRecordRef toRecordRef(RecordRef ref) {
		if (ref == null) {
			return null;
		}
		TraceRecordRef dto = new TraceRecordRef();
		dto.setProducerId(ref.getProducerId());
		dto.setRecordId(ref.getRecordId());
		return dto;
	}

	private static TraceLinkResponse toLinkResponse(TraceLink link) {
		TraceLinkResponse dto = new TraceLinkResponse();
		dto.setStatus(link.getStatus().getWireValue());
		dto.setReason(link.getReason() == null ? null : link.getReason().getWireValue());
		dto.setRecord(toRecordRef(link.getTargetRef()));
		return dto;
	}

	private TraceFindingResponse toFindingResponse(TraceFinding finding) {
		TraceFindingResponse dto = new TraceFindingResponse();
		dto.setLink(finding.getLink().getWireValue());
		dto.setStatus(finding.getStatus().getWireValue());
		dto.setReason(finding.getReason().getWireValue());
		return dto;
	}

	private static TraceIdentityResponse toIdentityResponse(TraceRecordView.HumanIdentity identity) {
		if (identity == null) {
			return null;
		}
		TraceIdentityResponse dto = new TraceIdentityResponse();
		dto.setIssuer(identity.getIssuer());
		dto.setSub(identity.getSub());
		return dto;
	}

	private TraceVerificationResponse toVerificationResponse(VerificationResult verification) {
		TraceVerificationResponse dto = new TraceVerificationResponse();
		dto.setSignatureValid(verification.isSignatureValid());
		dto.setKeyId(verification.getKeyId());
		dto.setVerifiedAt(TraceTime.formatMillis(verification.getVerifiedAtMs()));
		dto.setAlgorithm(verification.getAlgorithm());
		dto.setKeyThumbprint(verification.getKeyThumbprint());
		dto.setKeyAuthorized(verification.getKeyAuthorized());
		return dto;
	}

	private TraceIngestionResponse toIngestionResponse(ReceiptEntry receipt, IngestionFlags flags,
			String receiptState) {
		TraceIngestionResponse dto = new TraceIngestionResponse();
		dto.setReceiptSequence(receipt.getReceiptSequence());
		dto.setReceivedAt(TraceTime.formatMillis(receipt.getReceivedAtMs()));
		dto.setPrevReceiptHash(receipt.getPrevReceiptHash());
		dto.setReceiptHash(receipt.getReceiptHash());
		dto.setReceiptState(receiptState);
		dto.setCoverageGapFlag(flags.isCoverageGap());
		dto.setChainLinkFailureFlag(flags.isChainLinkFailure());
		dto.setEquivocationFlag(flags.isEquivocation());
		dto.setLateFlag(flags.isLate());
		dto.setPolicyMismatchFlag(flags.isPolicyMismatch());
		dto.setReservedMemberFlag(flags.isReservedMember());
		dto.setReservedMembers(flags.getReservedMembers());
		return dto;
	}

	private JsonNode parseAssertionOrNull(String assertionRaw) {
		try {
			return ASSERTION_MAPPER.readTree(assertionRaw);
		} catch (IOException ex) {
			return null;
		}
	}

	private JsonNode parseAssertion(String assertionRaw) {
		try {
			return ASSERTION_MAPPER.readTree(assertionRaw);
		} catch (IOException ex) {
			throw new TraceStorageException("assertion_parse_failure", "Stored assertion failed to re-parse", ex);
		}
	}

}
