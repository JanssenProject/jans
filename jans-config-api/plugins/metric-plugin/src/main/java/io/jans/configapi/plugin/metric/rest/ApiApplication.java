/*
 * Janssen Project software is available under the MIT License (2008). See http://opensource.org/licenses/MIT for full text.
 *
 * Copyright (c) 2020, Janssen Project
 */

package io.jans.configapi.plugin.metric.rest;

import io.jans.configapi.exception.GlobalErrorHandler;
import io.jans.configapi.util.ApiAccessConstants;
import io.jans.configapi.plugin.metric.util.Constants;
import io.swagger.v3.oas.annotations.OpenAPIDefinition;
import io.swagger.v3.oas.annotations.enums.SecuritySchemeType;
import io.swagger.v3.oas.annotations.info.*;
import io.swagger.v3.oas.annotations.tags.*;
import io.swagger.v3.oas.annotations.security.*;
import io.swagger.v3.oas.annotations.servers.*;

import jakarta.ws.rs.ApplicationPath;
import jakarta.ws.rs.core.Application;
import java.util.HashSet;
import java.util.Set;

@ApplicationPath("/metric")
@OpenAPIDefinition(info = @Info(title = "Jans Config API - Metric", version = "1.0.0", contact = @Contact(name = "Gluu Support", url = "https://support.gluu.org", email = "support@gluu.org"),
        license = @License(name = "Apache 2.0", url = "https://github.com/JanssenProject/jans/blob/main/LICENSE")),
        tags = { @Tag(name = "Metric") },
        servers = { @Server(url = "https://jans.io/", description = "The Jans server") })
@SecurityScheme(name = "oauth2", type = SecuritySchemeType.OAUTH2, flows = @OAuthFlows(clientCredentials = @OAuthFlow(tokenUrl = "https://{op-hostname}/.../token", scopes = {
        @OAuthScope(name = Constants.METRIC_READ_ACCESS, description = "View metric related information"),
        @OAuthScope(name = ApiAccessConstants.SUPER_ADMIN_READ_ACCESS, description = "Super admin for viewing application resource information"), })))
public class ApiApplication extends Application {

    @Override
    public Set<Class<?>> getClasses() {
        HashSet<Class<?>> classes = new HashSet<>();

        classes.add(MetricResource.class);
        classes.add(MetricAggregationResource.class);

        // Maps ConstraintViolationException (missing @NotNull parameter) to 400 instead of RESTEasy's default 500
        classes.add(GlobalErrorHandler.class);

        return classes;
    }
}
