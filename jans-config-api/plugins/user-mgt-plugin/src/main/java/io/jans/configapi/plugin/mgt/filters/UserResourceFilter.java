package io.jans.configapi.plugin.mgt.filters;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import static io.jans.as.model.util.Util.escapeLog;
import io.jans.as.model.common.IntrospectionResponse;
import io.jans.configapi.core.filter.BaseFilter;
import io.jans.configapi.core.util.ProtectionScopeType;
import io.jans.configapi.util.*;
import io.jans.configapi.plugin.mgt.util.Constants;
import jakarta.annotation.Priority;
import jakarta.inject.Inject;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.UriInfo;
import jakarta.ws.rs.ext.Provider;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.slf4j.Logger;

@Provider
@Priority(Priorities.AUTHORIZATION)
public class UserResourceFilter extends BaseFilter {

    protected static final String PATH = "/configuser";

    @Inject
    Logger log;

    @Context
    UriInfo info;

    @Context
    HttpServletRequest servletRequest;

    @Context
    private HttpHeaders httpHeaders;

    @Context
    private ResourceInfo resourceInfo;

    @Inject
    private AuthUtil authUtil;

    /**
     * Additional User Management requests by extracting a user details and
     * validating user-role-permission
     *
     * @param requestContext the JAX-RS request context whose headers may be
     *                       modified or whose request may be aborted
     */
    @Override
    public void filter(ContainerRequestContext requestContext) {
        try {
            log.error("======================== Inside UserResourceFilter filter... ========================");
            if (log.isInfoEnabled()) {
                log.info(" Inside UserResourceFilter filter - info.getPath():{}, PATH:{}, method:{}",
                        escapeLog(info.getPath()), PATH, escapeLog(requestContext.getMethod()));
            }

            if (info.getPath() == null || !info.getPath().contains(PATH)) {
                log.info(" Exiting as not User Management Endpoint!");
                return;
            }

            // Verify current UserRolePermission
            validateUserPermission(requestContext, resourceInfo);

        } catch (Exception ex) {
            Response.Status status = Response.Status.UNAUTHORIZED;
            if (ex instanceof WebApplicationException) {
                status = ((WebApplicationException) ex).getResponse().getStatusInfo().toEnum();
            }
            StringBuilder errMsg = new StringBuilder("UserResourceFilter - authorization failed for method:{")
                    .append(requestContext.getMethod()).append("}, path:{").append(info.getPath())
                    .append("}, errorMessage:{").append(ex.getMessage()).append("}");

            log.error(errMsg.toString());
            abortWithUnauthorized(requestContext, status, errMsg.toString());
        }
    }

    private void validateUserPermission(ContainerRequestContext requestContext, ResourceInfo resourceInfo) {

        log.info(
                " UserResourceFilter::validateUserRolePermission() - authUtil.isUserRolePermissionValidationEnabled():{} {}",
                authUtil.isUserRolePermissionValidationEnabled(), "");

        // If user-role-permission validation is not enabled return
        if (!authUtil.isUserRolePermissionValidationEnabled()) {
            log.debug(
                    " UserResourceFilter::validateUserRolePermission() - Skip validateUserRolePermission as authUtil.isUserRolePermissionValidationEnabled() not enabled");
            return;
        }

        Map<String, Object> dataMap = getIntrospectionResponse(requestContext);
        /*
         * log.error(" UserResourceFilter - token introspection done- jsonNode:{} ",
         * jsonNode); log.error(" UserResourceFilter - tokenScopes:{}",
         * introspectionResponse.getScope());
         * log.error(" UserResourceFilter - user_inum:{}",
         * authUtil.getJsonNodeKeyValue(introspectionResponse.getAuthorizationDetails(),
         * "user_inum")); log.error(" UserResourceFilter - user_role:{}",
         * authUtil.getJsonNodeKeyValue(introspectionResponse.getAuthorizationDetails(),
         * "user_role"));
         */
        // If user excluded from role-permission check then return
        if (isRolePermissionExemptClient(dataMap)) {
            log.info(" UserResourceFilter - Skip validateUserRolePermission as isRolePermissionExemptClient ");
            return;
        }

        // Find scopes as defined in resourceInfo
        Map<ProtectionScopeType, List<String>> resourceScopesByType = authUtil.getResourceScopesByType(resourceInfo);
        log.error("UserResourceFilter - resourceScopesByType:{}", resourceScopesByType);
        if (resourceScopesByType == null || resourceScopesByType.isEmpty()) {
            return;
        }

        List<String> resourceScopes = authUtil.getAllScopeList(resourceScopesByType);
        log.error("\n\n Get resourceScopesByType: {}, resourceScopes: {}", resourceScopesByType, resourceScopes);
        log.error("\n\n UserResourceFilter - resourceScopes:{}", resourceScopes);

        // Fetch current UserRolePermission of user
        log.error("\n\n\n UserResourceFilter - getUserInum(introspectionResponse):{}",
                getDataFromMap(dataMap, Constants.USER_INUM));
        List<String> userCurrentScopes = authUtil.getUserRolePermission(getDataFromMap(dataMap, Constants.USER_INUM));
        log.error("\n\n UserResourceFilter - userCurrentScopes:{}", userCurrentScopes);

        // For any missing scopes throw unauthorized error
        List<String> safeList = new ArrayList<>(userCurrentScopes);
        log.error("\n\n\n UserResourceFilter - resourceScopesByType:{}, safeList:{} {}", resourceScopesByType, safeList,
                "\n\n");
        List<String> missingScopes = authUtil.findMissingScopes(resourceScopesByType, safeList);
        log.error("\n\n\n UserResourceFilter - missingScopes:{} {}", missingScopes, "\n\n");
        if (missingScopes != null && !missingScopes.isEmpty()) {
            log.error("Insufficient scopes!!! for new token as well - Required scope:{}, userCurrentScopes:{}",
                    resourceScopes, userCurrentScopes);
            throw new WebApplicationException(
                    "Insufficient scopes!!! Required scope: " + resourceScopes + ", token scopes: " + missingScopes,
                    Response.status(Response.Status.UNAUTHORIZED).build());
        }

        // set data in request
        setDataInRequest(dataMap, resourceScopesByType);
    }

    private boolean isRolePermissionExemptClient(Map<String, Object> dataMap) {
        log.error("UserResourceFilter::isRolePermissionExemptClient() - dataMap:{}", dataMap);
        if (dataMap == null) {
            return false;
        }

        log.error(
                "UserResourceFilter::isRolePermissionExemptClient() - getExcludedClients:{}, getDataFromMap(dataMap, Constants.CLIENT_ID):{}",
                getExcludedClients(), getDataFromMap(dataMap, Constants.CLIENT_ID));

        if (!getExcludedClients().contains(getDataFromMap(dataMap, Constants.CLIENT_ID))) {
            return false;
        }

        log.error(
                "UserResourceFilter::isRolePermissionExemptClient() - Skipping user role-permission check for excluded client:{}",
                getDataFromMap(dataMap, Constants.CLIENT_ID));
        return true;
    }

    private List<String> getExcludedClients() {
        log.error("UserResourceFilter::getExcludedClients() - authUtil.getUserRolePermissionExcludedClients():{}",
                authUtil.getUserRolePermissionExcludedClients());
        List<String> excludedClients = authUtil.getUserRolePermissionExcludedClients();

        log.error("UserResourceFilter::getExcludedClients() - excludedClients:{}",
                authUtil.getUserRolePermissionExcludedClients());
        return excludedClients == null ? Collections.emptyList() : excludedClients;
    }

    private Map<String, Object> getIntrospectionResponse(ContainerRequestContext context) {
        log.error("UserResourceFilter::getIntrospectionResponse() -  context:{}", context);
        String authorizationHeader = getAuthorizationHeader(context);

        log.error("***** \n\n\n UserResourceFilter::getIntrospectionResponse() -  authorizationHeader:{}  {}",
                authorizationHeader, "******* \n\n\n");
        Map<String, Object> dataMap = null;
        try {
            dataMap = authUtil.introspectToken(authorizationHeader);
            log.error("***** \n\n\n dataMap:{} {}", dataMap, "\n\n\n");
        } catch (Exception ex) {
            log.error("Error while token Introspection", ex);
            throw new WebApplicationException("Error while token Introspection.",
                    Response.status(Response.Status.UNAUTHORIZED).build());
        }

        return dataMap;
    }

    private void setDataInRequest(Map<String, Object> dataMap,
            Map<ProtectionScopeType, List<String>> resourceScopesByType) {

        log.error("UserResourceFilter::setDataInRequest() - dataMap:{}, resourceScopesByType:{}", dataMap,
                resourceScopesByType);
        if (servletRequest == null || dataMap == null) {
            return;
        }

        String userInum = getDataFromMap(dataMap, Constants.USER_INUM);
        String clientId = getDataFromMap(dataMap, Constants.CLIENT_ID);
        String userRole = getDataFromMap(dataMap, Constants.USER_ROLE);
        List<String> introspectionTokenScopes = castToStringList(dataMap, Constants.SCOPE);
        List<String> resourceScopes = (resourceScopesByType == null) ? null
                : resourceScopesByType.get(ProtectionScopeType.SUPER);
        log.error(
                "UserResourceFilter::setDataInRequest() - userInum:{}, clientId:{}, userRole:{}, introspectionTokenScopes:{}, resourceScopesByType:{}, resourceScopes:{}",
                userInum, clientId, userRole, introspectionTokenScopes, resourceScopesByType, resourceScopes);

        servletRequest.setAttribute(Constants.USER_INUM, userInum);
        servletRequest.setAttribute(Constants.CLIENT_ID, clientId);
        servletRequest.setAttribute(Constants.USER_ROLE, userRole);
        servletRequest.setAttribute(Constants.TOKEN_SCOPES, introspectionTokenScopes);
        servletRequest.setAttribute(Constants.RESOURCE_SCOPES, resourceScopes);

    }

    private String getDataFromMap(Map<String, Object> dataMap, String key) {
        String userInum = null;
        if (dataMap == null) {
            return userInum;
        }

        return Objects.toString(dataMap.get(key));

    }

    public static List<String> castToStringList(Map<String, Object> dataMap, String key) {
        List<String> dataList = Collections.emptyList();
        if (dataMap == null) {
            return dataList;
        }

        Object obj = dataMap.get(key);
        if (obj instanceof List<?>) {
            return (List<String>) obj;
        }
        return Collections.emptyList(); // Or return null if preferred
    }

}