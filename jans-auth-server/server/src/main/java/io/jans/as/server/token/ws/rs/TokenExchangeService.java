package io.jans.as.server.token.ws.rs;

import io.jans.as.common.model.common.User;
import io.jans.as.common.model.registration.Client;
import io.jans.as.common.model.session.SessionId;
import io.jans.as.common.service.AttributeService;
import io.jans.as.model.authorize.AuthorizeResponseParam;
import io.jans.as.model.authzdetails.AuthzDetails;
import io.jans.as.model.common.GrantType;
import io.jans.as.model.common.ScopeConstants;
import io.jans.as.model.configuration.AppConfiguration;
import io.jans.as.model.error.ErrorResponseFactory;
import io.jans.as.model.exception.InvalidJwtException;
import io.jans.as.model.jwt.Jwt;
import io.jans.as.model.jwt.JwtClaimName;
import io.jans.as.model.jwt.JwtClaims;
import io.jans.as.model.jwt.JwtType;
import io.jans.as.model.token.JsonWebResponse;
import io.jans.as.model.token.TokenErrorResponseType;
import io.jans.as.model.trace.IdJagTraceData;
import io.jans.as.server.audit.ApplicationAuditLogger;
import io.jans.as.server.authorize.ws.rs.AuthzDetailsService;
import io.jans.as.server.model.audit.OAuth2AuditLog;
import io.jans.as.server.model.common.*;
import io.jans.as.server.model.token.HandleTokenFactory;
import io.jans.as.server.service.SessionIdService;
import io.jans.as.server.service.external.ExternalIdentityAssertionService;
import io.jans.as.server.service.external.ExternalTokenExchangeService;
import io.jans.as.server.service.external.ExternalUpdateTokenService;
import io.jans.as.server.service.external.context.ExternalUpdateTokenContext;
import io.jans.as.server.service.trace.AuthTraceHooks;
import io.jans.as.server.util.ServerUtil;
import io.jans.as.server.util.TokenHashUtil;
import io.jans.model.custom.script.type.token.ScriptTokenExchangeControl;
import io.jans.model.user.SimpleUser;
import jakarta.ejb.Stateless;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.apache.commons.lang3.ArrayUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.json.JSONException;
import org.json.JSONObject;
import org.slf4j.Logger;

import java.util.Date;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

import static com.google.common.base.Preconditions.checkNotNull;
import static io.jans.as.model.config.Constants.*;
import static org.apache.commons.lang3.BooleanUtils.isTrue;

/**
 * @author Yuriy Z
 */
@Stateless
@Named
public class TokenExchangeService {

    public static final String DEVICE_SECRET = "device_secret";

    @Inject
    private Logger log;

    @Inject
    private AppConfiguration appConfiguration;

    @Inject
    private SessionIdService sessionIdService;

    @Inject
    private TokenRestWebServiceValidator tokenRestWebServiceValidator;

    @Inject
    private AuthorizationGrantList authorizationGrantList;

    @Inject
    private ExternalUpdateTokenService externalUpdateTokenService;

    @Inject
    private TokenCreatorService tokenCreatorService;

    @Inject
    private AttributeService attributeService;

    @Inject
    private AuthzDetailsService authzDetailsService;

    @Inject
    private ExternalTokenExchangeService externalTokenExchangeService;

    @Inject
    private ExternalIdentityAssertionService externalIdentityAssertionService;

    @Inject
    private ApplicationAuditLogger applicationAuditLogger;

    @Inject
    private ErrorResponseFactory errorResponseFactory;

    @Inject
    private IdJagService idJagService;

    @Inject
    private AuthTraceHooks traceHooks;

    public void rotateDeviceSecretOnRefreshToken(HttpServletRequest httpRequest, AuthorizationGrant refreshGrant, String scope) {
        if (StringUtils.isBlank(scope) || !ArrayUtils.contains(StringUtils.split(scope), ScopeConstants.DEVICE_SSO)) {
            log.debug("Skip rotate device secret on refresh token. No device_sso scope.");
            return;
        }
        if (StringUtils.isBlank(refreshGrant.getSessionDn())) {
            return;
        }
        final SessionId sessionId = sessionIdService.getSessionByDn(refreshGrant.getSessionDn());
        if (sessionId == null) {
            return;
        }

        final String deviceSecret = httpRequest.getParameter(DEVICE_SECRET);

        // spec: rotate only if device_secret is not specified
        if (StringUtils.isBlank(deviceSecret)) {
            rotateDeviceSecret(sessionId, deviceSecret, true);
        }
    }

    public String rotateDeviceSecret(SessionId sessionId, String deviceSecret) {
        return rotateDeviceSecret(sessionId, deviceSecret, false);
    }

    public String rotateDeviceSecret(SessionId sessionId, String deviceSecret, boolean forceRotation) {
        if (BooleanUtils.isFalse(appConfiguration.getRotateDeviceSecret()) && !forceRotation) {
            return null;
        }

        return storeDeviceSecret(sessionId, deviceSecret);
    }

    private String storeDeviceSecret(SessionId sessionId, String previous) {
        synchronized (sessionId) {
            String secret = HandleTokenFactory.generateDeviceSecret();
            List<String> secrets = sessionId.getDeviceSecrets();
            boolean removed = previous != null && secrets.remove(previous);
            secrets.add(secret);
            boolean saved = false;
            try {
                saved = sessionIdService.updateSessionId(sessionId, false, true, true);
                return saved ? secret : null;
            } finally {
                if (!saved) {
                    secrets.remove(secret);
                    if (removed) {
                        secrets.add(previous);
                    }
                }
            }
        }
    }

    public JSONObject processTokenExchange(String scope, Function<JsonWebResponse, Void> idTokenPreProcessing, ExecutionContext executionContext) {
        final HttpServletRequest httpRequest = executionContext.getHttpRequest();
        final Client client = executionContext.getClient();
        final OAuth2AuditLog auditLog = executionContext.getAuditLog();

        // Route ID-JAG token exchange before the device-SSO path
        final String requestedTokenType = httpRequest.getParameter("requested_token_type");
        if (TOKEN_TYPE_ID_JAG.equalsIgnoreCase(requestedTokenType)) {
            return processIdJagTokenExchange(scope, executionContext);
        }

        final ScriptTokenExchangeControl scriptControl = externalTokenExchangeService.externalValidate(executionContext);
        if (scriptControl == null || !scriptControl.isOk()) {
            final String msg = "Token exchange is rejected by token-exchange script.";
            log.debug(msg);
            throw new WebApplicationException(response(error(400, TokenErrorResponseType.INVALID_GRANT, msg), auditLog));
        }

        String rotatedDeviceSecret = null;
        SessionId sessionId = null;

        if (!scriptControl.isSkipBuiltinValidation()) {
            final String audience = httpRequest.getParameter("audience");
            final String subjectToken = httpRequest.getParameter("subject_token");
            final String subjectTokenType = httpRequest.getParameter("subject_token_type");
            final String deviceSecret = httpRequest.getParameter("actor_token");
            final String actorTokenType = httpRequest.getParameter("actor_token_type");

            tokenRestWebServiceValidator.validateAudience(audience, auditLog);
            tokenRestWebServiceValidator.validateSubjectTokenType(subjectTokenType, auditLog);
            tokenRestWebServiceValidator.validateActorTokenType(actorTokenType, auditLog);
            tokenRestWebServiceValidator.validateActorToken(deviceSecret, auditLog);

            sessionId = sessionIdService.getSessionByDeviceSecret(deviceSecret);
            tokenRestWebServiceValidator.validateSessionForTokenExchange(sessionId, deviceSecret, auditLog);
            checkNotNull(sessionId); // it checked by validator, added it only to relax static bugs checker
            validateSessionNotExpired(sessionId, auditLog);

            tokenRestWebServiceValidator.validateSubjectToken(deviceSecret, subjectToken, sessionId, auditLog);

            // successful device_secret exchange is session activity: keeps the idle timeout (checked above) meaningful for active native SSO use
            sessionId.setLastUsedAt(new Date());
            rotatedDeviceSecret = rotateDeviceSecret(sessionId, deviceSecret);
            if (rotatedDeviceSecret == null) {
                sessionIdService.updateSessionId(sessionId, true);
            }

            if (scriptControl.getUser() == null) {
                scriptControl.setUser(sessionIdService.getUser(sessionId));
            }
        }
        checkUserType(scriptControl.getUser(), executionContext);

        final User user = scriptControl.getUser() != null ? (User) scriptControl.getUser() : new User();
        TokenExchangeGrant tokenExchangeGrant = authorizationGrantList.createTokenExchangeGrant(user, client);
        tokenExchangeGrant.setSessionDn(sessionId != null ? sessionId.getDn() : null);

        executionContext.setGrant(tokenExchangeGrant);

        scope = tokenExchangeGrant.checkScopesPolicy(scope);
        AuthzDetails checkedAuthzDetails = authzDetailsService.checkAuthzDetailsAndSave(executionContext.getAuthzDetails(), tokenExchangeGrant);

        AccessToken accessToken = tokenExchangeGrant.createAccessToken(executionContext); // create token after scopes are checked

        IdToken idToken = null;
        if (isTrue(appConfiguration.getOpenidScopeBackwardCompatibility()) && tokenExchangeGrant.getScopes().contains(OPENID)) {
            boolean includeIdTokenClaims = Boolean.TRUE.equals(
                    appConfiguration.getLegacyIdTokenClaims());

            ExternalUpdateTokenContext context = new ExternalUpdateTokenContext(httpRequest, tokenExchangeGrant, client, appConfiguration, attributeService);

            executionContext.setIncludeIdTokenClaims(includeIdTokenClaims);
            executionContext.setPreProcessing(idTokenPreProcessing);
            executionContext.setPostProcessor(externalUpdateTokenService.buildModifyIdTokenProcessor(context));

            idToken = tokenExchangeGrant.createIdToken(
                    null, null, null, null, null, executionContext);
        }

        RefreshToken reToken = tokenCreatorService.createRefreshToken(executionContext, scope);

        executionContext.getAuditLog().updateOAuth2AuditLog(tokenExchangeGrant, true);

        JSONObject jsonObj = new JSONObject();
        try {
            TokenRestWebServiceImpl.fillJsonObject(jsonObj, accessToken, accessToken.getTokenType(), accessToken.getExpiresIn(), reToken, scope, idToken, checkedAuthzDetails);
            jsonObj.put("issued_token_type", TOKEN_TYPE_ACCESS_TOKEN);
            if (StringUtils.isNotBlank(rotatedDeviceSecret)) {
                jsonObj.put(DEVICE_SECRET, rotatedDeviceSecret);
            }
        } catch (JSONException e) {
            log.error(e.getMessage(), e);
        }

        JSONObject clone = new JSONObject(jsonObj.toString());
        if (externalTokenExchangeService.externalModifyResponse(jsonObj, executionContext)) {
            log.debug("Successfully run external token-exchange scripts.");
        } else {
            jsonObj = clone; // restore back original state (script may already changed jsonObj object)
            log.trace("Canceled changes made by external token-exchange script since method returned `false`.");
        }

        return jsonObj;
    }

    private void validateSessionNotExpired(SessionId sessionId, OAuth2AuditLog auditLog) {
        final boolean idleExpired = sessionId.getLastUsedAt() != null && !sessionIdService.isSessionValid(sessionId);
        final boolean expired = sessionId.getExpirationDate() != null && sessionId.getExpirationDate().before(new Date());
        if (idleExpired || expired) {
            final String msg = "Session found by device_secret (actor_token) is expired.";
            log.trace(msg);
            throw new WebApplicationException(response(error(400, TokenErrorResponseType.INVALID_GRANT, msg), auditLog));
        }
    }

    private void checkUserType(SimpleUser user, ExecutionContext context) {
        if (user == null) {
            return;
        }

        if (!(user instanceof User)) {
            final String msg = "Custom token-exchange script sets user which is not 'io.jans.as.common.model.common.User'. Please fix script.";
            log.error(msg);
            throw new WebApplicationException(response(error(500, TokenErrorResponseType.INVALID_GRANT, msg), context.getAuditLog()));
        }
    }

    /**
     * Handles token exchange requests where requested_token_type is id-jag.
     * Validates subject_token and issues a signed ID-JAG JWT.
     */
    private JSONObject processIdJagTokenExchange(String scope, ExecutionContext executionContext) {
        final HttpServletRequest httpRequest = executionContext.getHttpRequest();
        final OAuth2AuditLog auditLog = executionContext.getAuditLog();

        final String subjectToken = httpRequest.getParameter("subject_token");
        final String subjectTokenType = httpRequest.getParameter("subject_token_type");
        final String audience = httpRequest.getParameter("audience");
        final String resource = httpRequest.getParameter("resource");
        final String authzDetailsParam = httpRequest.getParameter("authorization_details");

        tokenRestWebServiceValidator.validateIdJagSubjectTokenType(subjectTokenType, auditLog);

        // §4.3.3: If authorization_details is present, it MUST be parsed as a JSON array
        if (StringUtils.isNotBlank(authzDetailsParam)) {
            try {
                new org.json.JSONArray(authzDetailsParam);
            } catch (JSONException e) {
                final String msg = "'authorization_details' must be a JSON array.";
                log.debug(msg, e);
                throw new WebApplicationException(response(error(400, TokenErrorResponseType.INVALID_REQUEST, msg), auditLog));
            }
        }

        final Jwt subjectJwt = idJagService.validateSubjectToken(subjectToken, subjectTokenType, executionContext);

        // §4.3.3: MUST include granted resource and authorization_details in the issued ID-JAG
        final IdJagService.IssuedIdJag issued = idJagService.issueWithIdentity(executionContext, subjectJwt,
                audience, scope, resource, authzDetailsParam);
        JSONObject response = idJagService.buildTokenExchangeResponse(issued.compact);
        final JSONObject responseClone = new JSONObject(response.toString());
        if (externalIdentityAssertionService.externalModifyResponse(response, executionContext)) {
            log.debug("Successfully ran identity-assertion script modifyResponse.");
        } else {
            response = responseClone;
            log.trace("Reverted ID-JAG response: identity-assertion script modifyResponse returned false.");
        }
        if (SUBJECT_TOKEN_TYPE_ID_TOKEN.equalsIgnoreCase(subjectTokenType) && subjectJwt != null
                && appConfiguration.isTraceEmitTokenExchangeBootstrap()
                && TOKEN_TYPE_ID_JAG.equals(response.opt("issued_token_type"))
                && issued.compact.equals(response.opt("access_token"))) {
            traceHooks.onIdJagIssued(() -> idJagTraceData(subjectJwt.getClaims(), issued));
        }
        return response;
    }

    private static String stringClaim(JwtClaims claims, String name) {
        Object value = claims.getClaim(name);
        return value instanceof String ? (String) value : null;
    }

    private IdJagTraceData idJagTraceData(JwtClaims upstream, IdJagService.IssuedIdJag issued) {
        final String issuer = appConfiguration.getIssuer();
        final String sub = stringClaim(upstream, JwtClaimName.SUBJECT_IDENTIFIER);
        final String sid = stringClaim(upstream, AuthorizeResponseParam.SID);
        final String jti = stringClaim(upstream, JwtClaimName.JWT_ID);
        final Date authTime = upstream.getClaimAsDate(JwtClaimName.AUTHENTICATION_TIME);
        if (StringUtils.isAnyBlank(issuer, sub, sid, jti, issued.originalClientId, issued.originalJti)
                || !issuer.equals(upstream.getClaim(JwtClaimName.ISSUER))
                || (upstream.hasClaim(JwtClaimName.AUTHENTICATION_TIME) && authTime == null)) {
            return null;
        }

        final Jwt signed;
        try {
            signed = Jwt.parse(issued.compact);
        } catch (InvalidJwtException e) {
            return null;
        }
        final JwtClaims claims = signed.getClaims();
        if (StringUtils.isBlank(signed.getEncodedSignature()) || signed.getHeader().getType() != JwtType.OAUTH_ID_JAG
                || !issuer.equals(claims.getClaim(JwtClaimName.ISSUER))
                || !issued.originalJti.equals(claims.getClaim(JwtClaimName.JWT_ID))
                || !issued.originalClientId.equals(claims.getClaim(JwtClaimName.CLIENT_ID))
                || !Objects.equals(issued.originalUserInum, claims.getClaim(IdJagValidatorService.LOCAL_USER_INUM_CLAIM))
                || !sub.equals(claims.getClaim(JwtClaimName.SUBJECT_IDENTIFIER))
                || (claims.hasClaim(AuthorizeResponseParam.SID) && !sid.equals(claims.getClaim(AuthorizeResponseParam.SID)))
                || (claims.hasClaim(JwtClaimName.AUTHENTICATION_TIME)
                    && (authTime == null || !authTime.equals(claims.getClaimAsDate(JwtClaimName.AUTHENTICATION_TIME))))) {
            return null;
        }
        return new IdJagTraceData().setIssuer(issuer).setJti(issued.originalJti)
                .setIdTokenIssuer(issuer).setIdTokenJti(jti).setSessionId(sid).setAuthenticationTime(authTime)
                .setExpirationTime(claims.getClaimAsDate(JwtClaimName.EXPIRATION_TIME))
                .setDigest(TokenHashUtil.traceFingerprint(issued.compact));
    }

    public String createNewDeviceSecret(String sessionDn, Client client, String scope) {
        if (StringUtils.isBlank(scope) || !ArrayUtils.contains(StringUtils.split(scope), ScopeConstants.DEVICE_SSO)) {
            log.debug("Skip device secret. No device_sso scope.");
            return null;
        }
        if (client == null || !ArrayUtils.contains(client.getGrantTypes(), GrantType.TOKEN_EXCHANGE)) {
            log.debug("Skip device secret. Scope has {} value but client does not have Token Exchange Grant Type enabled ('urn:ietf:params:oauth:grant-type:token-exchange')", ScopeConstants.DEVICE_SSO);
            return null;
        }

        try {
            final SessionId sessionId = sessionIdService.getSessionByDn(sessionDn);
            if (sessionId == null) {
                log.debug("Unable to find session by dn: {}", sessionDn);
                return null;
            }

            return storeDeviceSecret(sessionId, null);
        } catch (Exception e) {
            log.error("Failed to generate device_secret", e);
        }
        return null;
    }

    private Response response(Response.ResponseBuilder builder, OAuth2AuditLog oAuth2AuditLog) {
        builder.cacheControl(ServerUtil.cacheControl(true, false));
        builder.header("Pragma", "no-cache");

        applicationAuditLogger.sendMessage(oAuth2AuditLog);

        return builder.build();
    }

    public Response.ResponseBuilder error(int status, TokenErrorResponseType type, String reason) {
        return Response.status(status).type(MediaType.APPLICATION_JSON_TYPE).entity(errorResponseFactory.errorAsJson(type, reason));
    }
}
