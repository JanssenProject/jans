/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 * Copyright (c) 2026, Janssen Project
 */
package io.jans.lock.service.ws.rs;

import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.annotation.WebServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;

/** Public discovery document for GovOps TRACE endpoints. */
@Path("/.well-known/govops-trace-configuration")
@WebServlet(urlPatterns = "/.well-known/govops-trace-configuration", loadOnStartup = 10)
public class GovOpsTraceWellKnownConfiguration extends WellKnownConfiguration {
    private static final long serialVersionUID = 1L;

    @Override
    protected ObjectNode getConfiguration() {
        return configurationService.getGovOpsTraceConfiguration();
    }

    @GET
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(operationId = "getGovOpsTraceConfiguration", summary = "Request GovOps TRACE discovery",
            description = "Request GovOps TRACE configuration", tags = { "Lock - Server Configuration" })
    @Override
    public void doGet(@Parameter(hidden = true) HttpServletRequest request,
            @Parameter(hidden = true) HttpServletResponse response) {
        super.doGet(request, response);
    }

    @Override
    public String getServletInfo() {
        return "GovOps TRACE Well Known Configuration Information";
    }
}
