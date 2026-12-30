/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.ws.rs.trace;

import java.io.InputStream;

import io.jans.core.cedarling.service.security.api.ProtectedCedarlingApi;
import io.jans.lock.model.trace.api.TraceAcceptanceResponse;
import io.jans.lock.model.trace.api.TraceBulkIngestionResponse;
import io.jans.lock.model.trace.api.TraceErrorResponse;
import io.jans.lock.model.trace.api.TraceExecutionPageResponse;
import io.jans.lock.model.trace.api.TraceExecutionResponse;
import io.jans.lock.model.trace.api.TraceInvocationPageResponse;
import io.jans.lock.model.trace.api.TraceRecordExportResponse;
import io.jans.lock.model.trace.api.TraceRecordResponse;
import io.jans.lock.model.trace.api.TraceRecordSearchResponse;
import io.jans.lock.util.ApiAccessConstants;
import io.jans.service.security.api.ProtectedApi;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.SecurityContext;

/**
 * REST API for TRACE record ingestion and retrieval (design §11.1-§11.3). Write endpoints require the {@code trace.write} scope, read
 * endpoints the {@code trace.readonly} scope; the evidence domain is always derived from the
 * authenticated client's binding, never from the request body.
 *
 * @author Yuriy Movchan
 */
@Path("/audit/trace")
public interface TraceRestWebService {

	@Operation(summary = "Submit a TRACE evidence record", description = "Verify and ingest a single signed TRACE assertion", tags = {
			"Lock - Audit Trace" }, security = @SecurityRequirement(name = "oauth2", scopes = {
					ApiAccessConstants.LOCK_TRACE_WRITE_ACCESS }))
	@RequestBody(description = "TRACE assertion", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(type = "object")))
	@ApiResponses(value = {
			@ApiResponse(responseCode = "202", description = "Accepted", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceAcceptanceResponse.class))),
			@ApiResponse(responseCode = "400", description = "Bad Request", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))),
			@ApiResponse(responseCode = "401", description = "Missing, expired, revoked or invalid access token", headers = @Header(name = HttpHeaders.WWW_AUTHENTICATE, description = "Bearer challenge; error=\"invalid_token\" when a token was sent", schema = @Schema(type = "string"))),
			@ApiResponse(responseCode = "403", description = "Access token lacks a required scope (WWW-Authenticate: Bearer error=\"insufficient_scope\"), or the request is not allowed for the client", headers = @Header(name = HttpHeaders.WWW_AUTHENTICATE, description = "Bearer challenge with error=\"insufficient_scope\"", schema = @Schema(type = "string")), content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))),
			@ApiResponse(responseCode = "409", description = "Conflict", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))),
			@ApiResponse(responseCode = "500", description = "InternalServerError", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))), })
	@POST
	@Consumes(MediaType.APPLICATION_JSON)
	@Produces(MediaType.APPLICATION_JSON)
	@ProtectedApi(scopes = { ApiAccessConstants.LOCK_TRACE_WRITE_ACCESS }, grpcMethodName = "SubmitRecord")
	@ProtectedCedarlingApi(action = "Jans::Action::\"POST\"", resource = "Jans::HTTP_Request", id = "lock_audit_trace_write", path = "/audit/trace")
	Response submitRecord(InputStream body, @Context HttpServletRequest request, @Context SecurityContext sec);

	@Operation(summary = "Submit a batch of TRACE evidence records", description = "Verify and ingest a JSON array of signed TRACE assertions, continuing past per-item failures. One producer per batch", tags = {
			"Lock - Audit Trace" }, security = @SecurityRequirement(name = "oauth2", scopes = {
					ApiAccessConstants.LOCK_TRACE_WRITE_ACCESS }))
	@RequestBody(description = "JSON array of TRACE assertions", content = @Content(mediaType = MediaType.APPLICATION_JSON, array = @ArraySchema(schema = @Schema(type = "object"))))
	@ApiResponses(value = {
			@ApiResponse(responseCode = "207", description = "Multi-Status (per-item outcomes in the body)", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceBulkIngestionResponse.class))),
			@ApiResponse(responseCode = "400", description = "Bad Request", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))),
			@ApiResponse(responseCode = "401", description = "Missing, expired, revoked or invalid access token", headers = @Header(name = HttpHeaders.WWW_AUTHENTICATE, description = "Bearer challenge; error=\"invalid_token\" when a token was sent", schema = @Schema(type = "string"))),
			@ApiResponse(responseCode = "403", description = "Access token lacks a required scope (WWW-Authenticate: Bearer error=\"insufficient_scope\"), or the request is not allowed for the client", headers = @Header(name = HttpHeaders.WWW_AUTHENTICATE, description = "Bearer challenge with error=\"insufficient_scope\"", schema = @Schema(type = "string")), content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))),
			@ApiResponse(responseCode = "500", description = "InternalServerError", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))), })
	@POST
	@Path("/bulk")
	@Consumes(MediaType.APPLICATION_JSON)
	@Produces(MediaType.APPLICATION_JSON)
	@ProtectedApi(scopes = { ApiAccessConstants.LOCK_TRACE_WRITE_ACCESS }, grpcMethodName = "SubmitBulkRecords")
	@ProtectedCedarlingApi(action = "Jans::Action::\"POST\"", resource = "Jans::HTTP_Request", id = "lock_audit_trace_bulk_write", path = "/audit/trace/bulk")
	Response submitBulkRecords(InputStream body, @Context HttpServletRequest request, @Context SecurityContext sec);

	@Operation(summary = "Retrieve one TRACE record", description = "Domain-scoped retrieval of a stored envelope by record identity. A record whose content evidence retention removed is returned with status 200, without assertion and assertion_raw, with a retention member and with its content_digest, verification and ingestion", tags = {
			"Lock - Audit Trace" }, security = @SecurityRequirement(name = "oauth2", scopes = {
					ApiAccessConstants.LOCK_TRACE_READ_ACCESS }))
	@ApiResponses(value = {
			@ApiResponse(responseCode = "200", description = "Ok", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceRecordResponse.class))),
			@ApiResponse(responseCode = "400", description = "Bad Request", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))),
			@ApiResponse(responseCode = "401", description = "Missing, expired, revoked or invalid access token", headers = @Header(name = HttpHeaders.WWW_AUTHENTICATE, description = "Bearer challenge; error=\"invalid_token\" when a token was sent", schema = @Schema(type = "string"))),
			@ApiResponse(responseCode = "403", description = "Access token lacks a required scope (WWW-Authenticate: Bearer error=\"insufficient_scope\"), or the request is not allowed for the client", headers = @Header(name = HttpHeaders.WWW_AUTHENTICATE, description = "Bearer challenge with error=\"insufficient_scope\"", schema = @Schema(type = "string")), content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))),
			@ApiResponse(responseCode = "404", description = "Not Found", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))),
			@ApiResponse(responseCode = "409", description = "Conflict", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))),
			@ApiResponse(responseCode = "500", description = "InternalServerError", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))), })
	@GET
	@Path("/records/{record_id}")
	@Produces(MediaType.APPLICATION_JSON)
	@ProtectedApi(scopes = { ApiAccessConstants.LOCK_TRACE_READ_ACCESS }, grpcMethodName = "GetRecord")
	@ProtectedCedarlingApi(action = "Jans::Action::\"GET\"", resource = "Jans::HTTP_Request", id = "lock_audit_trace_record_read", path = "/audit/trace/records")
	Response getRecord(@PathParam("record_id") String recordId,
			@Parameter(description = "Disambiguate a bare record_id used by more than one producer") @QueryParam("producer_id") String producerId);

	@Operation(summary = "Search TRACE records", description = "Supply at least one nonblank producer_id, policy_store_id, or bundle_hash. Lock combines all filters with AND within the caller's evidence domain before pagination. Results follow receipt sequence order.", tags = {
			"Lock - Audit Trace" }, security = @SecurityRequirement(name = "oauth2", scopes = {
					ApiAccessConstants.LOCK_TRACE_READ_ACCESS }))
	@ApiResponses(value = {
			@ApiResponse(responseCode = "200", description = "Ok", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceRecordSearchResponse.class))),
			@ApiResponse(responseCode = "400", description = "Bad Request", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))),
			@ApiResponse(responseCode = "401", description = "Missing, expired, revoked or invalid access token", headers = @Header(name = HttpHeaders.WWW_AUTHENTICATE, description = "Bearer challenge; error=\"invalid_token\" when a token was sent", schema = @Schema(type = "string"))),
			@ApiResponse(responseCode = "403", description = "Access token lacks a required scope (WWW-Authenticate: Bearer error=\"insufficient_scope\"), or the request is not allowed for the client", headers = @Header(name = HttpHeaders.WWW_AUTHENTICATE, description = "Bearer challenge with error=\"insufficient_scope\"", schema = @Schema(type = "string")), content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))),
			@ApiResponse(responseCode = "500", description = "InternalServerError", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))), })
	@GET
	@Path("/records")
	@Produces(MediaType.APPLICATION_JSON)
	@ProtectedApi(scopes = { ApiAccessConstants.LOCK_TRACE_READ_ACCESS }, grpcMethodName = "SearchRecords")
	@ProtectedCedarlingApi(action = "Jans::Action::\"GET\"", resource = "Jans::HTTP_Request", id = "lock_audit_trace_record_read", path = "/audit/trace/records")
	Response searchRecords(
			@Parameter(description = "trace.policy.policy_store_id to match") @QueryParam("policy_store_id") String policyStoreId,
			@Parameter(description = "trace.policy.policy_store_version to match") @QueryParam("policy_store_version") String policyStoreVersion,
			@Parameter(description = "trace.policy.bundle_hash to match") @QueryParam("bundle_hash") String bundleHash,
			@Parameter(description = "Registered producer ID to match") @QueryParam("producer_id") String producerId,
			@Parameter(description = "Event kind to match, such as AUTHORIZATION_DECISION") @QueryParam("event_kind") String eventKind,
			@Parameter(description = "Earliest received_at, RFC 3339, inclusive") @QueryParam("received_from") String receivedFrom,
			@Parameter(description = "Latest received_at, RFC 3339, inclusive") @QueryParam("received_to") String receivedTo,
			@Parameter(description = "Paging offset") @QueryParam("start") @DefaultValue("0") int start,
			@Parameter(description = "Paging size, 1-1000") @QueryParam("count") @DefaultValue("100") int count);

	@Operation(summary = "Retrieve one TRACE execution", description = "All direct records of an execution, ordered by receipt sequence. A record whose content evidence retention removed is listed in the same envelope as a record retrieved by identity, without assertion and assertion_raw and with a retention member", tags = {
			"Lock - Audit Trace" }, security = @SecurityRequirement(name = "oauth2", scopes = {
					ApiAccessConstants.LOCK_TRACE_READ_ACCESS }))
	@ApiResponses(value = {
			@ApiResponse(responseCode = "200", description = "Ok", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceExecutionResponse.class))),
			@ApiResponse(responseCode = "400", description = "Bad Request", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))),
			@ApiResponse(responseCode = "401", description = "Missing, expired, revoked or invalid access token", headers = @Header(name = HttpHeaders.WWW_AUTHENTICATE, description = "Bearer challenge; error=\"invalid_token\" when a token was sent", schema = @Schema(type = "string"))),
			@ApiResponse(responseCode = "403", description = "Access token lacks a required scope (WWW-Authenticate: Bearer error=\"insufficient_scope\"), or the request is not allowed for the client", headers = @Header(name = HttpHeaders.WWW_AUTHENTICATE, description = "Bearer challenge with error=\"insufficient_scope\"", schema = @Schema(type = "string")), content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))),
			@ApiResponse(responseCode = "404", description = "Not Found", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))),
			@ApiResponse(responseCode = "409", description = "Conflict", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))),
			@ApiResponse(responseCode = "500", description = "InternalServerError", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))), })
	@GET
	@Path("/executions/{trace_execution_id}")
	@Produces(MediaType.APPLICATION_JSON)
	@ProtectedApi(scopes = { ApiAccessConstants.LOCK_TRACE_READ_ACCESS }, grpcMethodName = "GetExecution")
	@ProtectedCedarlingApi(action = "Jans::Action::\"GET\"", resource = "Jans::HTTP_Request", id = "lock_audit_trace_execution_read", path = "/audit/trace/executions")
	Response getExecution(@PathParam("trace_execution_id") String traceExecutionId,
			@Parameter(description = "Disambiguate a bare trace_execution_id used by more than one authority") @QueryParam("execution_authority") String executionAuthority,
			@Parameter(description = "Paging offset") @QueryParam("start") @DefaultValue("0") int start,
			@Parameter(description = "Paging size, 1-1000") @QueryParam("count") @DefaultValue("100") int count);

	@Operation(summary = "Find TRACE executions started by a person", description = "Executions whose bootstrap record names the given human sponsor and whose signed_at lies in [from, to), ordered by time and record identity. Requires the trace.investigate scope", tags = {
			"Lock - Audit Trace" }, security = @SecurityRequirement(name = "oauth2", scopes = {
					ApiAccessConstants.LOCK_TRACE_INVESTIGATE_ACCESS }))
	@ApiResponses(value = {
			@ApiResponse(responseCode = "200", description = "Ok", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceExecutionPageResponse.class))),
			@ApiResponse(responseCode = "400", description = "Bad Request", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))),
			@ApiResponse(responseCode = "401", description = "Missing, expired, revoked or invalid access token", headers = @Header(name = HttpHeaders.WWW_AUTHENTICATE, description = "Bearer challenge; error=\"invalid_token\" when a token was sent", schema = @Schema(type = "string"))),
			@ApiResponse(responseCode = "403", description = "Access token lacks a required scope (WWW-Authenticate: Bearer error=\"insufficient_scope\"), or the request is not allowed for the client", headers = @Header(name = HttpHeaders.WWW_AUTHENTICATE, description = "Bearer challenge with error=\"insufficient_scope\"", schema = @Schema(type = "string")), content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))),
			@ApiResponse(responseCode = "500", description = "InternalServerError", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))), })
	@GET
	@Path("/executions")
	@Produces(MediaType.APPLICATION_JSON)
	@ProtectedApi(scopes = { ApiAccessConstants.LOCK_TRACE_INVESTIGATE_ACCESS })
	@ProtectedCedarlingApi(action = "Jans::Action::\"GET\"", resource = "Jans::HTTP_Request", id = "lock_audit_trace_investigate", path = "/audit/trace/executions")
	Response investigateExecutions(
			@Parameter(description = "Issuer of the person identity", required = true) @QueryParam("person_issuer") String personIssuer,
			@Parameter(description = "Subject of the person identity", required = true) @QueryParam("person_sub") String personSub,
			@Parameter(description = "Start of the period, RFC 3339, inclusive", required = true) @QueryParam("from") String from,
			@Parameter(description = "End of the period, RFC 3339, exclusive", required = true) @QueryParam("to") String to,
			@Parameter(description = "Opaque cursor returned as next_cursor by the previous page") @QueryParam("cursor") String cursor,
			@Parameter(description = "Page size, at most traceConfiguration.investigationMaxPageSize (default 1000, never above 1000), default 100") @QueryParam("count") @DefaultValue("100") int count);

	@Operation(summary = "Find TRACE invocations of a resource", description = "Capability invocations on the given resource whose signed_at lies in [from, to), with the status of the links to the decision, bootstrap and authentication records, ordered by time and record identity. Requires the trace.investigate scope", tags = {
			"Lock - Audit Trace" }, security = @SecurityRequirement(name = "oauth2", scopes = {
					ApiAccessConstants.LOCK_TRACE_INVESTIGATE_ACCESS }))
	@ApiResponses(value = {
			@ApiResponse(responseCode = "200", description = "Ok", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceInvocationPageResponse.class))),
			@ApiResponse(responseCode = "400", description = "Bad Request", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))),
			@ApiResponse(responseCode = "401", description = "Missing, expired, revoked or invalid access token", headers = @Header(name = HttpHeaders.WWW_AUTHENTICATE, description = "Bearer challenge; error=\"invalid_token\" when a token was sent", schema = @Schema(type = "string"))),
			@ApiResponse(responseCode = "403", description = "Access token lacks a required scope (WWW-Authenticate: Bearer error=\"insufficient_scope\"), or the request is not allowed for the client", headers = @Header(name = HttpHeaders.WWW_AUTHENTICATE, description = "Bearer challenge with error=\"insufficient_scope\"", schema = @Schema(type = "string")), content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))),
			@ApiResponse(responseCode = "500", description = "InternalServerError", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))), })
	@GET
	@Path("/invocations")
	@Produces(MediaType.APPLICATION_JSON)
	@ProtectedApi(scopes = { ApiAccessConstants.LOCK_TRACE_INVESTIGATE_ACCESS })
	@ProtectedCedarlingApi(action = "Jans::Action::\"GET\"", resource = "Jans::HTTP_Request", id = "lock_audit_trace_investigate", path = "/audit/trace/invocations")
	Response investigateInvocations(
			@Parameter(description = "Type of the resource", required = true) @QueryParam("resource_type") String resourceType,
			@Parameter(description = "Id of the resource", required = true) @QueryParam("resource_id") String resourceId,
			@Parameter(description = "Start of the period, RFC 3339, inclusive", required = true) @QueryParam("from") String from,
			@Parameter(description = "End of the period, RFC 3339, exclusive", required = true) @QueryParam("to") String to,
			@Parameter(description = "Opaque cursor returned as next_cursor by the previous page") @QueryParam("cursor") String cursor,
			@Parameter(description = "Page size, at most traceConfiguration.investigationMaxPageSize (default 1000, never above 1000), default 100") @QueryParam("count") @DefaultValue("100") int count);

	@Operation(summary = "Export TRACE records of the evidence domain", description = "Pages through every record of the caller's evidence domain, of any event kind, in ascending receipt sequence. Returns only records below the first PENDING receipt, so a cursor never skips a record. A record whose content evidence retention removed is listed in its place, without assertion and assertion_raw and with a retention member. Requires the trace.export scope", tags = {
			"Lock - Audit Trace" }, security = @SecurityRequirement(name = "oauth2", scopes = {
					ApiAccessConstants.LOCK_TRACE_EXPORT_ACCESS }))
	@ApiResponses(value = {
			@ApiResponse(responseCode = "200", description = "Ok", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceRecordExportResponse.class))),
			@ApiResponse(responseCode = "400", description = "Bad Request", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))),
			@ApiResponse(responseCode = "401", description = "Missing, expired, revoked or invalid access token", headers = @Header(name = HttpHeaders.WWW_AUTHENTICATE, description = "Bearer challenge; error=\"invalid_token\" when a token was sent", schema = @Schema(type = "string"))),
			@ApiResponse(responseCode = "403", description = "Access token lacks a required scope (WWW-Authenticate: Bearer error=\"insufficient_scope\"), or the request is not allowed for the client", headers = @Header(name = HttpHeaders.WWW_AUTHENTICATE, description = "Bearer challenge with error=\"insufficient_scope\"", schema = @Schema(type = "string")), content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))),
			@ApiResponse(responseCode = "500", description = "InternalServerError", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))), })
	@GET
	@Path("/export")
	@Produces(MediaType.APPLICATION_JSON)
	@ProtectedApi(scopes = { ApiAccessConstants.LOCK_TRACE_EXPORT_ACCESS })
	@ProtectedCedarlingApi(action = "Jans::Action::\"GET\"", resource = "Jans::HTTP_Request", id = "lock_audit_trace_export", path = "/audit/trace/export")
	Response exportRecords(
			@Parameter(description = "Opaque cursor returned as next_cursor by the previous page; omit for the first page") @QueryParam("cursor") String cursor,
			@Parameter(description = "Page size, 1-1000, default 100") @QueryParam("count") @DefaultValue("100") int count);

}
