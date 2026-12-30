/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 * Copyright (c) 2026, Janssen Project
 */
package io.jans.configapi.plugin.lock.rest;

import java.util.LinkedHashMap;
import java.util.Map;
import java.net.URI;
import java.net.URISyntaxException;

import org.apache.http.client.utils.URIBuilder;

import io.jans.configapi.core.rest.ProtectedApi;
import io.jans.configapi.plugin.lock.service.TraceProxyService;
import io.jans.configapi.plugin.lock.util.Constants;
import io.jans.configapi.service.auth.ConfigurationService;
import io.jans.lock.model.trace.api.*;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.inject.Inject;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriBuilder;

/** Read-only proxy to Lock; authorization and evidence-domain filtering remain enforced by Lock. */
@Path(Constants.TRACE)
@Produces(MediaType.APPLICATION_JSON)
public class TraceResource {

    @Inject
    ConfigurationService configurationService;

    @Inject
    TraceProxyService traceProxyService;

    @Operation(summary = "Retrieve one TRACE record", description = "Domain-scoped retrieval of a stored envelope by record identity", tags = {
            "Lock - Audit Trace" }, security = @SecurityRequirement(name = "oauth2", scopes = {
                    Constants.LOCK_TRACE_READ_ACCESS }))
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200", description = "Ok", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceRecordResponse.class))),
            @ApiResponse(responseCode = "400", description = "Bad Request", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))),
            @ApiResponse(responseCode = "401", description = "Missing, expired, revoked or invalid access token", headers = @Header(name = HttpHeaders.WWW_AUTHENTICATE, description = "Bearer challenge; error=\"invalid_token\" when a token was sent", schema = @Schema(type = "string"))),
            @ApiResponse(responseCode = "403", description = "Access token lacks a required scope (WWW-Authenticate: Bearer error=\"insufficient_scope\"), or the request is not allowed for the client", headers = @Header(name = HttpHeaders.WWW_AUTHENTICATE, description = "Bearer challenge with error=\"insufficient_scope\"", schema = @Schema(type = "string")), content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))),
            @ApiResponse(responseCode = "404", description = "Not Found", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))),
            @ApiResponse(responseCode = "409", description = "Conflict", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))),
            @ApiResponse(responseCode = "502", description = "Lock is unavailable, its response could not be read, or its response exceeded the proxy size limit"),
            @ApiResponse(responseCode = "500", description = "InternalServerError", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))), })
    @GET
    @Path("/records/{record_id}")
    @Produces(MediaType.APPLICATION_JSON)
    @ProtectedApi(scopes = { Constants.LOCK_TRACE_READ_ACCESS })
    public Response getRecord(@Parameter(description = "Authorization header forwarded to Lock") @HeaderParam("Authorization") String authorization,
            @PathParam("record_id") String recordId,
            @Parameter(description = "Disambiguate a bare record_id used by more than one producer") @QueryParam("producer_id") String producerId) {
        Map<String, String> parameters = new LinkedHashMap<>();
        parameters.put("producer_id", producerId);
        return proxy("records", recordId, authorization, parameters);
    }

    @Operation(summary = "Search TRACE records", description = "Supply at least one nonblank producer_id, policy_store_id, or bundle_hash. Lock combines all filters with AND within the caller's evidence domain before pagination. Results follow receipt sequence order.", tags = {
            "Lock - Audit Trace" }, security = @SecurityRequirement(name = "oauth2", scopes = {
                    Constants.LOCK_TRACE_READ_ACCESS }))
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200", description = "Ok", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceRecordSearchResponse.class))),
            @ApiResponse(responseCode = "400", description = "Bad Request", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))),
            @ApiResponse(responseCode = "401", description = "Missing, expired, revoked or invalid access token", headers = @Header(name = HttpHeaders.WWW_AUTHENTICATE, description = "Bearer challenge; error=\"invalid_token\" when a token was sent", schema = @Schema(type = "string"))),
            @ApiResponse(responseCode = "403", description = "Access token lacks a required scope (WWW-Authenticate: Bearer error=\"insufficient_scope\"), or the request is not allowed for the client", headers = @Header(name = HttpHeaders.WWW_AUTHENTICATE, description = "Bearer challenge with error=\"insufficient_scope\"", schema = @Schema(type = "string")), content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))),
            @ApiResponse(responseCode = "502", description = "Lock is unavailable, its response could not be read, or its response exceeded the proxy size limit"),
            @ApiResponse(responseCode = "500", description = "InternalServerError", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))), })
    @GET
    @Path("/records")
    @Produces(MediaType.APPLICATION_JSON)
    @ProtectedApi(scopes = { Constants.LOCK_TRACE_READ_ACCESS })
    public Response searchRecords(@Parameter(description = "Authorization header forwarded to Lock") @HeaderParam("Authorization") String authorization,
            @Parameter(description = "trace.policy.policy_store_id to match") @QueryParam("policy_store_id") String policyStoreId,
            @Parameter(description = "Additional filter on trace.policy.policy_store_version") @QueryParam("policy_store_version") String policyStoreVersion,
            @Parameter(description = "trace.policy.bundle_hash to match") @QueryParam("bundle_hash") String bundleHash,
            @Parameter(description = "Registered producer ID to match") @QueryParam("producer_id") String producerId,
            @Parameter(description = "Event kind to match, such as AUTHORIZATION_DECISION") @QueryParam("event_kind") String eventKind,
            @Parameter(description = "Earliest received_at, RFC 3339, inclusive") @QueryParam("received_from") String receivedFrom,
            @Parameter(description = "Latest received_at, RFC 3339, inclusive") @QueryParam("received_to") String receivedTo,
            @Parameter(description = "Paging offset") @QueryParam("start") @DefaultValue("0") int start,
            @Parameter(description = "Paging size, 1-1000") @QueryParam("count") @DefaultValue("100") int count) {
        Map<String, String> parameters = new LinkedHashMap<>();
        parameters.put("policy_store_id", policyStoreId);
        parameters.put("policy_store_version", policyStoreVersion);
        parameters.put("bundle_hash", bundleHash);
        parameters.put("producer_id", producerId);
        parameters.put("event_kind", eventKind);
        parameters.put("received_from", receivedFrom);
        parameters.put("received_to", receivedTo);
        parameters.put("start", Integer.toString(start));
        parameters.put("count", Integer.toString(count));
        return proxy("records", null, authorization, parameters);
    }

    @Operation(summary = "Retrieve one TRACE execution", description = "All direct records of an execution, ordered by receipt sequence", tags = {
            "Lock - Audit Trace" }, security = @SecurityRequirement(name = "oauth2", scopes = {
                    Constants.LOCK_TRACE_READ_ACCESS }))
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200", description = "Ok", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceExecutionResponse.class))),
            @ApiResponse(responseCode = "400", description = "Bad Request", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))),
            @ApiResponse(responseCode = "401", description = "Missing, expired, revoked or invalid access token", headers = @Header(name = HttpHeaders.WWW_AUTHENTICATE, description = "Bearer challenge; error=\"invalid_token\" when a token was sent", schema = @Schema(type = "string"))),
            @ApiResponse(responseCode = "403", description = "Access token lacks a required scope (WWW-Authenticate: Bearer error=\"insufficient_scope\"), or the request is not allowed for the client", headers = @Header(name = HttpHeaders.WWW_AUTHENTICATE, description = "Bearer challenge with error=\"insufficient_scope\"", schema = @Schema(type = "string")), content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))),
            @ApiResponse(responseCode = "404", description = "Not Found", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))),
            @ApiResponse(responseCode = "409", description = "Conflict", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))),
            @ApiResponse(responseCode = "502", description = "Lock is unavailable, its response could not be read, or its response exceeded the proxy size limit"),
            @ApiResponse(responseCode = "500", description = "InternalServerError", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))), })
    @GET
    @Path("/executions/{trace_execution_id}")
    @Produces(MediaType.APPLICATION_JSON)
    @ProtectedApi(scopes = { Constants.LOCK_TRACE_READ_ACCESS })
    public Response getExecution(@Parameter(description = "Authorization header forwarded to Lock") @HeaderParam("Authorization") String authorization,
            @PathParam("trace_execution_id") String traceExecutionId,
            @Parameter(description = "Disambiguate a bare trace_execution_id used by more than one authority") @QueryParam("execution_authority") String executionAuthority,
            @Parameter(description = "Paging offset") @QueryParam("start") @DefaultValue("0") int start,
            @Parameter(description = "Paging size, 1-1000") @QueryParam("count") @DefaultValue("100") int count) {
        Map<String, String> parameters = new LinkedHashMap<>();
        parameters.put("execution_authority", executionAuthority);
        parameters.put("start", Integer.toString(start));
        parameters.put("count", Integer.toString(count));
        return proxy("executions", traceExecutionId, authorization, parameters);
    }

    @Operation(summary = "Find TRACE executions started by a person", description = "Executions whose bootstrap record names the given human sponsor and whose signed_at lies in [from, to), ordered by time and record identity. Requires the trace.investigate scope", tags = {
            "Lock - Audit Trace" }, security = @SecurityRequirement(name = "oauth2", scopes = {
                    Constants.LOCK_TRACE_INVESTIGATE_ACCESS }))
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200", description = "Ok", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceExecutionPageResponse.class))),
            @ApiResponse(responseCode = "400", description = "Bad Request", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))),
            @ApiResponse(responseCode = "401", description = "Missing, expired, revoked or invalid access token", headers = @Header(name = HttpHeaders.WWW_AUTHENTICATE, description = "Bearer challenge; error=\"invalid_token\" when a token was sent", schema = @Schema(type = "string"))),
            @ApiResponse(responseCode = "403", description = "Access token lacks a required scope (WWW-Authenticate: Bearer error=\"insufficient_scope\"), or the request is not allowed for the client", headers = @Header(name = HttpHeaders.WWW_AUTHENTICATE, description = "Bearer challenge with error=\"insufficient_scope\"", schema = @Schema(type = "string")), content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))),
            @ApiResponse(responseCode = "502", description = "Lock is unavailable, its response could not be read, or its response exceeded the proxy size limit"),
            @ApiResponse(responseCode = "500", description = "InternalServerError", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))), })
    @GET
    @Path("/executions")
    @Produces(MediaType.APPLICATION_JSON)
    @ProtectedApi(scopes = { Constants.LOCK_TRACE_INVESTIGATE_ACCESS })
    public Response investigateExecutions(@Parameter(description = "Authorization header forwarded to Lock") @HeaderParam("Authorization") String authorization,
            @Parameter(description = "Issuer of the person identity", required = true) @QueryParam("person_issuer") String personIssuer,
            @Parameter(description = "Subject of the person identity", required = true) @QueryParam("person_sub") String personSub,
            @Parameter(description = "Start of the period, RFC 3339, inclusive", required = true) @QueryParam("from") String from,
            @Parameter(description = "End of the period, RFC 3339, exclusive", required = true) @QueryParam("to") String to,
            @Parameter(description = "Opaque cursor returned as next_cursor by the previous page") @QueryParam("cursor") String cursor,
            @Parameter(description = "Page size, at most traceConfiguration.investigationMaxPageSize (default 1000, never above 1000), default 100") @QueryParam("count") @DefaultValue("100") int count) {
        Map<String, String> parameters = new LinkedHashMap<>();
        parameters.put("person_issuer", personIssuer);
        parameters.put("person_sub", personSub);
        parameters.put("from", from);
        parameters.put("to", to);
        parameters.put("cursor", cursor);
        parameters.put("count", Integer.toString(count));
        return proxy("executions", null, authorization, parameters);
    }

    @Operation(summary = "Find TRACE invocations of a resource", description = "Capability invocations on the given resource whose signed_at lies in [from, to), with the status of the links to the decision, bootstrap and authentication records, ordered by time and record identity. Requires the trace.investigate scope", tags = {
            "Lock - Audit Trace" }, security = @SecurityRequirement(name = "oauth2", scopes = {
                    Constants.LOCK_TRACE_INVESTIGATE_ACCESS }))
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200", description = "Ok", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceInvocationPageResponse.class))),
            @ApiResponse(responseCode = "400", description = "Bad Request", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))),
            @ApiResponse(responseCode = "401", description = "Missing, expired, revoked or invalid access token", headers = @Header(name = HttpHeaders.WWW_AUTHENTICATE, description = "Bearer challenge; error=\"invalid_token\" when a token was sent", schema = @Schema(type = "string"))),
            @ApiResponse(responseCode = "403", description = "Access token lacks a required scope (WWW-Authenticate: Bearer error=\"insufficient_scope\"), or the request is not allowed for the client", headers = @Header(name = HttpHeaders.WWW_AUTHENTICATE, description = "Bearer challenge with error=\"insufficient_scope\"", schema = @Schema(type = "string")), content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))),
            @ApiResponse(responseCode = "502", description = "Lock is unavailable, its response could not be read, or its response exceeded the proxy size limit"),
            @ApiResponse(responseCode = "500", description = "InternalServerError", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = TraceErrorResponse.class))), })
    @GET
    @Path("/invocations")
    @Produces(MediaType.APPLICATION_JSON)
    @ProtectedApi(scopes = { Constants.LOCK_TRACE_INVESTIGATE_ACCESS })
    public Response investigateInvocations(@Parameter(description = "Authorization header forwarded to Lock") @HeaderParam("Authorization") String authorization,
            @Parameter(description = "Type of the resource", required = true) @QueryParam("resource_type") String resourceType,
            @Parameter(description = "Id of the resource", required = true) @QueryParam("resource_id") String resourceId,
            @Parameter(description = "Start of the period, RFC 3339, inclusive", required = true) @QueryParam("from") String from,
            @Parameter(description = "End of the period, RFC 3339, exclusive", required = true) @QueryParam("to") String to,
            @Parameter(description = "Opaque cursor returned as next_cursor by the previous page") @QueryParam("cursor") String cursor,
            @Parameter(description = "Page size, at most traceConfiguration.investigationMaxPageSize (default 1000, never above 1000), default 100") @QueryParam("count") @DefaultValue("100") int count) {
        Map<String, String> parameters = new LinkedHashMap<>();
        parameters.put("resource_type", resourceType);
        parameters.put("resource_id", resourceId);
        parameters.put("from", from);
        parameters.put("to", to);
        parameters.put("cursor", cursor);
        parameters.put("count", Integer.toString(count));
        return proxy("invocations", null, authorization, parameters);
    }

    private Response proxy(String collection, String identity, String authorization, Map<String, String> parameters) {
        UriBuilder uri = UriBuilder.fromUri(configurationService.find().getIssuer())
                .path("/jans-lock/api/v1/audit/trace").path(collection);
        if (identity != null) {
            uri.segment("{identity}");
        }
        URI endpoint = identity == null ? uri.build() : uri.build(identity);
        URIBuilder request = new URIBuilder(endpoint);
        parameters.forEach((name, value) -> {
            if (value != null) {
                request.addParameter(name, value);
            }
        });
        try {
            return traceProxyService.get(request.build(), authorization);
        } catch (URISyntaxException ex) {
            throw new IllegalStateException("Could not build Lock TRACE request URI", ex);
        }
    }
}
