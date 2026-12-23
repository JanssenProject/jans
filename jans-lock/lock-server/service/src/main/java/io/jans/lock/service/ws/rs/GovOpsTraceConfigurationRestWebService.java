/*
 * Copyright [2024] [Janssen Project]
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * 
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.jans.lock.service.ws.rs;

import com.fasterxml.jackson.databind.node.ObjectNode;

import io.jans.core.cedarling.model.AuditActionType;
import io.jans.core.cedarling.model.AuditLogEntry;
import io.jans.lock.model.core.LockApiError;
import io.jans.lock.service.app.audit.ApplicationAuditLogger;
import io.jans.lock.service.config.ConfigurationService;
import io.jans.lock.service.ws.rs.base.BaseResource;
import io.jans.net.InetAddressUtility;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import jakarta.enterprise.context.Dependent;
import jakarta.inject.Inject;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.Response.ResponseBuilder;

/**
 * GovOps TRACE discovery configuration
 *
 * @author Yuriy Movchan Date: 12/19/2018
 */
@Dependent
@Path("/govops-trace-configuration")
public class GovOpsTraceConfigurationRestWebService extends BaseResource {

	@Inject
	private ConfigurationService configurationService;

	@Inject
	private ApplicationAuditLogger applicationAuditLogger;

	@Operation(summary = "Request .well-known data", description = "Request GovOps TRACE configuration", tags = {
			"Lock - Server Configuration" })
	@ApiResponses(value = {
			@ApiResponse(responseCode = "200", description = "Ok", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = String.class, description = "ConfigurationFound"))),
			@ApiResponse(responseCode = "500", description = "InternalServerError", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = LockApiError.class, description = "InternalServerError"))), })

	@GET
	@Produces({ MediaType.APPLICATION_JSON })
	public Response getGovOpsTraceConfigurationRest(@Context HttpServletRequest request) {
		AuditLogEntry auditLogEntry = new AuditLogEntry(InetAddressUtility.getIpAddress(request),
				AuditActionType.CONFIGURATION_READ);

		boolean success = false;
		try {
			ObjectNode response = configurationService.getGovOpsTraceConfiguration();
			ResponseBuilder builder = Response.ok().entity(response.toString());

			success = true;
			return builder.build();
		} finally {
			applicationAuditLogger.log(auditLogEntry, success);
		}
	}

}
