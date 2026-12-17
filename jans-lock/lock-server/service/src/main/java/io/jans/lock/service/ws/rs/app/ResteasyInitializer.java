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

package io.jans.lock.service.ws.rs.app;

import java.util.HashSet;
import java.util.Set;

import org.jboss.resteasy.plugins.interceptors.GZIPDecodingInterceptor;
import org.jboss.resteasy.plugins.interceptors.GZIPEncodingInterceptor;

import io.jans.lock.service.filter.AuthorizationProcessingFilter;
import io.jans.lock.service.filter.CedarlingAuthorizationProcessingFilter;
import io.jans.lock.service.filter.GzipResponseFilter;
import io.jans.lock.service.ws.rs.ConfigurationRestWebService;
import io.jans.lock.service.ws.rs.GovOpsTraceConfigurationRestWebService;
import io.jans.lock.service.ws.rs.audit.AuditRestWebServiceImpl;
import io.jans.lock.service.ws.rs.policy.PolicyRestWebServiceImpl;
import io.jans.lock.service.ws.rs.stat.StatRestWebServiceImpl;
import io.jans.lock.service.ws.rs.trace.TraceAdminRestWebServiceImpl;
import io.jans.lock.service.ws.rs.trace.TraceRestWebServiceImpl;
import io.jans.lock.util.ApiAccessConstants;
import io.jans.lock.util.Constants;
import io.swagger.v3.oas.annotations.OpenAPIDefinition;
import io.swagger.v3.oas.annotations.enums.SecuritySchemeType;
import io.swagger.v3.oas.annotations.info.Contact;
import io.swagger.v3.oas.annotations.info.Info;
import io.swagger.v3.oas.annotations.info.License;
import io.swagger.v3.oas.annotations.security.OAuthFlow;
import io.swagger.v3.oas.annotations.security.OAuthFlows;
import io.swagger.v3.oas.annotations.security.OAuthScope;
import io.swagger.v3.oas.annotations.security.SecurityScheme;
import io.swagger.v3.oas.annotations.servers.Server;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.ws.rs.ApplicationPath;
import jakarta.ws.rs.core.Application;

/**
 * Integration with Resteasy
 * 
 * @author Yuriy Movchan Date: 06/06/2024
 */
@ApplicationPath(Constants.BASE_PATH)
@OpenAPIDefinition(info = @Info(title = "Jans Lock API", contact =
@Contact(name = "Contact", url = "https://github.com/JanssenProject/jans/discussions"),

        license = @License(name = "License", url = "https://github" +
                ".com/JanssenProject/jans/blob/main/LICENSE"),

        version = "OAS Version"),

        tags = { @Tag(name = "Lock - Server Configuration"), @Tag(name = "Lock - Stat"), @Tag(name = "Lock - Audit Health"),
                @Tag(name = "Lock - Audit Log"), @Tag(name = "Lock - Audit Telemetry"),
                @Tag(name = "Lock - Audit Trace"), @Tag(name = "Lock - Audit Trace Admin"),
        },

        servers = { @Server(url = "https://jans.local.io", description = "The Jans server") })

@SecurityScheme(name = "oauth2", type = SecuritySchemeType.OAUTH2, flows = @OAuthFlows(clientCredentials = @OAuthFlow(tokenUrl = "https://{op-hostname}/.../token", scopes = {
        @OAuthScope(name = ApiAccessConstants.LOCK_POLICY_READ_ACCESS, description = "View policy related information"),
        @OAuthScope(name = ApiAccessConstants.LOCK_HEALTH_WRITE_ACCESS, description = "Write audit health entries"),
        @OAuthScope(name = ApiAccessConstants.LOCK_LOG_WRITE_ACCESS, description = "Write audit log entries"),
        @OAuthScope(name = ApiAccessConstants.LOCK_TELEMETRY_WRITE_ACCESS, description = "Write telemetry health entries"),
        @OAuthScope(name = ApiAccessConstants.LOCK_STAT_READ_ACCESS, description = "View stat related information"),
        @OAuthScope(name = ApiAccessConstants.LOCK_TRACE_WRITE_ACCESS, description = "Permission to submit TRACE evidence records"),
        @OAuthScope(name = ApiAccessConstants.LOCK_TRACE_READ_ACCESS, description = "Permission to read TRACE records and executions"),
        @OAuthScope(name = ApiAccessConstants.LOCK_TRACE_ADMIN_ACCESS, description = "Permission to manage TRACE producer keys and chains"),
        @OAuthScope(name = ApiAccessConstants.LOCK_TRACE_INVESTIGATE_ACCESS, description = "Permission to run TRACE investigation queries over executions and invocations"),
        @OAuthScope(name = ApiAccessConstants.LOCK_TRACE_EXPORT_ACCESS, description = "Permission to export all TRACE records of the client's evidence domain")
        }

)))
public class ResteasyInitializer extends Application {

	@Override
	public Set<Class<?>> getClasses() {
		HashSet<Class<?>> classes = new HashSet<Class<?>>();
        classes.add(GzipResponseFilter.class);
        classes.add(GZIPEncodingInterceptor.class);
        classes.add(GZIPDecodingInterceptor.class);

		classes.add(ConfigurationRestWebService.class);
        classes.add(GovOpsTraceConfigurationRestWebService.class);

		classes.add(AuditRestWebServiceImpl.class);
		classes.add(PolicyRestWebServiceImpl.class);
		classes.add(StatRestWebServiceImpl.class);
		classes.add(TraceRestWebServiceImpl.class);
		classes.add(TraceAdminRestWebServiceImpl.class);

		classes.add(CedarlingAuthorizationProcessingFilter.class);
		classes.add(AuthorizationProcessingFilter.class);

		return classes;
	}

}

