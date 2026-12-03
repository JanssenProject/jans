/*
 * Janssen Project software is available under the MIT License (2008). See http://opensource.org/licenses/MIT for full text.
 *
 * Copyright (c) 2020, Janssen Project
 */

package io.jans.configapi.security.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import io.jans.as.model.exception.InvalidJwtException;
import io.jans.as.model.jwt.Jwt;
import io.jans.as.model.jwt.JwtClaimName;
import io.jans.configapi.core.util.Jackson;
import io.jans.configapi.core.util.ProtectionScopeType;
import io.jans.configapi.util.*;
import io.jans.as.model.common.IntrospectionResponse;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Alternative;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import java.io.Serializable;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.apache.commons.lang3.StringUtils;
import org.json.JSONObject;
import org.slf4j.Logger;

import static io.jans.as.model.util.Util.escapeLog;

@ApplicationScoped
@Named("openIdAuthorizationService")
@Alternative
@Priority(1)
public class OpenIdAuthorizationService extends AuthorizationService implements Serializable {

    private static final long serialVersionUID = 1L;
    private static final String AUTHENTICATION_SCHEME = "Bearer ";

    @Inject
    transient Logger logger;

    @Context
    transient HttpServletRequest request;

    @Context
    transient HttpServletResponse response;

    @Inject
    transient JwtUtil jwtUtil;

    @Inject
    OpenIdService openIdService;

    @Inject
    ExternalInterceptionService externalInterceptionService;

    public String processAuthorization(String token, String issuer, ResourceInfo resourceInfo, String method,
            String path, HttpHeaders httpHeaders) throws WebApplicationException {
        logger.info("oAuth  Authorization parameters , issuer:{}, resourceInfo:{}, method: {}, path: {} ", issuer,
                resourceInfo, method, path);

        if (StringUtils.isBlank(token)) {
            logger.info("Token is blank !!!");
            throw new WebApplicationException("Token is blank.", Response.status(Response.Status.UNAUTHORIZED).build());
        }

        // Validate issuer
        logger.info("Validate issuer");
        if (StringUtils.isNotBlank(issuer) && !authUtil.isValidIssuer(issuer)) {
            throw new WebApplicationException("Header Issuer is Invalid.",
                    Response.status(Response.Status.UNAUTHORIZED).build());
        }

        // Check the type of token simple, jwt, reference
        logger.info("Verify if JWT");
        String acccessToken = token.substring("Bearer".length()).trim();
        boolean isJwtToken = false;
        List<String> tokenScopes = null;
        try {
            isJwtToken = jwtUtil.isJwt(acccessToken);

            if (isJwtToken) {

                logger.info("Since token is JWT Validate it");
                Jwt jwt = jwtUtil.parse(acccessToken);
                if (isDpopBound(jwt)) {
                    logger.error("DPoP-bound token presented as Bearer token.");
                    throw new WebApplicationException("DPoP-bound token cannot be used as Bearer token.",
                            Response.status(Response.Status.UNAUTHORIZED).build());
                }
                tokenScopes = jwtUtil.validateToken(acccessToken);
                if (isJwtIntrospectionEnabled()) {
                    requireActive(introspect(token, acccessToken, issuer));
                }
                setAuthenticatedPrincipal(jwt.getClaims().getClaimAsString(JwtClaimName.SUBJECT_IDENTIFIER),
                        jwt.getClaims().getClaimAsString(JwtClaimName.CLIENT_ID));
            }
        } catch (InvalidJwtException exp) {
            throw new WebApplicationException("InvalidJwtException - Jwt Token is Invalid.",
                    Response.status(Response.Status.UNAUTHORIZED).build());
        } catch (JsonProcessingException ex) {
            logger.error("Error while parsing Jwt exception ", ex);
            throw new WebApplicationException("Jwt Token is Invalid - JsonProcessingException.",
                    Response.status(Response.Status.UNAUTHORIZED).build());
        }

        if (!isJwtToken) {
            logger.info("Non JWT Token Introspection");
            IntrospectionResponse introspectionResponse = introspect(token, acccessToken, issuer);
            requireActive(introspectionResponse);
            if (introspectionResponse.getCnf() != null
                    && introspectionResponse.getCnf().containsKey(JwtClaimName.JKT)) {
                logger.error("DPoP-bound token presented as Bearer token.");
                throw new WebApplicationException("DPoP-bound token cannot be used as Bearer token.",
                        Response.status(Response.Status.UNAUTHORIZED).build());
            }
            tokenScopes = introspectionResponse.getScope();
            setAuthenticatedPrincipal(introspectionResponse.getSubject(), introspectionResponse.getClientId());
        }

        // Validate Scopes
        acccessToken = validateScope(token, tokenScopes, resourceInfo, issuer, httpHeaders);

        boolean isAuthorized = externalAuthorization(token, issuer, method, path);
        logger.debug("Custom authorization - isAuthorized:{}", isAuthorized);
        if (!isAuthorized) {
            throw new WebApplicationException("Authorization denied by external script",
                    Response.status(Response.Status.UNAUTHORIZED).build());
        }

        return acccessToken;
    }

    private String validateScope(String accessToken, List<String> tokenScopes, ResourceInfo resourceInfo, String issuer,
            HttpHeaders httpHeaders) throws WebApplicationException {
        if (logger.isInfoEnabled()) {
            logger.info("Validate scope, issuer: {}, User-inum:{}", escapeLog(issuer),
                    escapeLog(httpHeaders.getHeaderString("User-inum")));
        }
        try {
            // Get resource scope
            Map<ProtectionScopeType, List<String>> resourceScopesByType = getRequestedScopes(resourceInfo);
            List<String> resourceScopes = getAllScopeList(resourceScopesByType);
            logger.debug("Validate scope, resourceScopesByType: {}, resourceScopes: {}", resourceScopesByType,
                    resourceScopes);

            // If no scope required
            if (resourceScopes == null || resourceScopes.isEmpty()) {
                logger.info(" If no resource scopes required return original accessToken");
                return accessToken;
            }

            // find missing scopes
            List<String> missingScopes = authUtil.findMissingScopes(resourceScopesByType, tokenScopes);
            logger.info("missingScopes:{}", missingScopes);

            // Check if resource requires auth server specific scope
            List<String> authSpecificScope = getAuthSpecificScopeRequired(resourceInfo);
            logger.info(" resourceScopes:{}, authSpecificScope:{} ", resourceScopes, authSpecificScope);

            // If No auth scope required OR if token contains the authSpecificScope
            if ((authSpecificScope == null || authSpecificScope.isEmpty())) {
                logger.info("Validating token scopes as no authSpecificScope required");
                if ((missingScopes != null && !missingScopes.isEmpty())) {
                    logger.info("Insufficient scopes! Required scope:{} -  however token scopes:{}", resourceScopes,
                            tokenScopes);
                    throw new WebApplicationException("Insufficient scopes! , Required scope: " + resourceScopes
                            + ", token scopes: " + tokenScopes, Response.status(Response.Status.UNAUTHORIZED).build());
                }

                return accessToken;
            }

            // If only authSpecificScope missing then proceed with token creation else throw
            // error
            if (missingScopes != null && !missingScopes.isEmpty()
                    && !isEqualCollection(missingScopes, authSpecificScope)) {
                logger.error("Insufficient scopes!! Required scope:{}, , however token scopes:{} ", resourceScopes,
                        tokenScopes);
                throw new WebApplicationException("Insufficient scopes!! , Required scope: " + resourceScopes
                        + ", but token scopes: " + tokenScopes, Response.status(Response.Status.UNAUTHORIZED).build());
            }

            // If no scope is missing
            if (missingScopes == null || missingScopes.isEmpty()) {
                logger.info(" No missing scopes and hence returning original accessToken");

                return accessToken;
            }

            logger.info("Generating new token with authSpecificScope");
            // Caller's token already holds every other required scope; the config-api client is
            // granted only super and auth-specific scopes, so request and check just the latter.
            accessToken = openIdService.requestAccessToken(authUtil.getClientId(), authSpecificScope);

            // Introspect
            IntrospectionResponse introspectionResponse = openIdService
                    .getIntrospectionResponse(AUTHENTICATION_SCHEME + accessToken, accessToken, authUtil.getIssuer());

            // Validate Token Scope
            validateIntrospectionResponse(introspectionResponse, authSpecificScope);

            return AUTHENTICATION_SCHEME + accessToken;
        } catch (WebApplicationException we) {
            throw we;
        } catch (Exception ex) {
            throw new WebApplicationException("oAuth authorization error " + ex.getMessage(),
                    Response.status(Response.Status.INTERNAL_SERVER_ERROR).build());
        }
    }

    private void validateIntrospectionResponse(IntrospectionResponse introspectionResponse,
            List<String> resourceScopes) {
        if (introspectionResponse == null) {
            throw new WebApplicationException("Token Introspection response not valid",
                    Response.status(Response.Status.INTERNAL_SERVER_ERROR).build());
        }

        // Validate Token Scope
        if (!validateScope(introspectionResponse.getScope(), resourceScopes)) {
            logger.error("Insufficient scopes!!! for new token as well - Required scope:{}, token scopes:{}",
                    resourceScopes, introspectionResponse.getScope());
            throw new WebApplicationException("Insufficient scopes!!! Required scope: " + resourceScopes
                    + ", token scopes: " + introspectionResponse.getScope(),
                    Response.status(Response.Status.UNAUTHORIZED).build());
        }

    }

    private IntrospectionResponse introspect(String token, String accessToken, String issuer) {
        try {
            return openIdService.getIntrospectionResponse(token, accessToken, issuer);
        } catch (JsonProcessingException ex) {
            logger.error("Error while token Introspection exception - ", ex);
            throw new WebApplicationException("IntrospectionResponse - Jwt Token is Invalid.",
                    Response.status(Response.Status.UNAUTHORIZED).build());
        }
    }

    private void requireActive(IntrospectionResponse introspectionResponse) {
        logger.trace("oAuth  Authorization introspectionResponse:{}", introspectionResponse);
        if (introspectionResponse == null || !introspectionResponse.isActive()) {
            logger.error("Token is Invalid.");
            throw new WebApplicationException("Token is Invalid.",
                    Response.status(Response.Status.UNAUTHORIZED).build());
        }
    }

    private boolean isJwtIntrospectionEnabled() {
        return this.configurationFactory.getApiAppConfiguration() != null
                && this.configurationFactory.getApiAppConfiguration().isJwtIntrospectionEnabled();
    }

    private boolean isDpopBound(Jwt jwt) {
        if (jwt == null || jwt.getClaims() == null || !jwt.getClaims().hasClaim(JwtClaimName.CNF)) {
            return false;
        }
        JSONObject cnf = jwt.getClaims().getClaimAsJSON(JwtClaimName.CNF);
        return cnf == null || cnf.has(JwtClaimName.JKT);
    }

    private boolean externalAuthorization(String token, String issuer, String method, String path) {
        logger.debug("External Authorization script params -  issuer:{}, method:{}, path:{} ", issuer, method, path);
        Map<String, Object> requestParameters = new HashMap<>();
        requestParameters.put("ISSUER", issuer);
        requestParameters.put("TOKEN", token);
        requestParameters.put("METHOD", method);
        requestParameters.put("PATH", path);
        JSONObject responseAsJsonObject = Jackson.createJSONObject(requestParameters);
        return externalInterceptionService.authorization(request, response,
                this.configurationFactory.getApiAppConfiguration(), requestParameters, responseAsJsonObject);
    }

}