package io.jans.as.server.service.trace;

import io.jans.as.common.model.common.User;
import io.jans.as.common.model.registration.Client;
import io.jans.as.common.model.session.SessionId;
import io.jans.as.common.model.session.SessionIdState;
import io.jans.as.model.configuration.AppConfiguration;
import io.jans.as.model.jwt.JwtClaimName;
import io.jans.as.model.token.JsonWebResponse;
import io.jans.as.model.trace.AuthenticationTraceData;
import io.jans.as.model.trace.IdTokenTraceData;
import io.jans.as.server.model.common.IAuthorizationGrant;
import io.jans.as.server.model.token.IdTokenFactory;
import io.jans.as.server.service.AcrService;
import io.jans.as.server.service.ClientService;
import io.jans.as.server.service.SessionIdService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;

import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;

/**
 * Collects the values of an AUTHENTICATION_EVENT and of binding 1 (id_token to authentication) from core objects and
 * passes them to the TRACE producer through {@link AuthTraceHooks}.
 * <p>
 * The event values are collected before the session is persisted. A record_id is assigned and written to the
 * session history only when the event can be built, so the history never points at a record that is not sent for
 * lack of data. Logins without an acr in the session (programmatic flows) produce no record.
 */
@ApplicationScoped
public class AuthenticationTraceSupport {

    public static final String AUTHENTICATION_RECORD_ID = "trace_auth_record_id";

    private static final String CLIENT_ID_ATTRIBUTE = "client_id";
    private static final String ACR_VALUES_ATTRIBUTE = "acr_values";
    private static final String SID_CLAIM = "sid";

    @Inject
    private Logger log;

    @Inject
    private AuthTraceHooks hooks;

    @Inject
    private SessionIdService sessionIdService;

    @Inject
    private ClientService clientService;

    @Inject
    private IdTokenFactory idTokenFactory;

    @Inject
    private AppConfiguration appConfiguration;

    /**
     * An authentication that got a record_id and waits for the external session scripts.
     */
    public static class PendingAuthentication {
        private final AuthenticationTraceData data;

        PendingAuthentication(AuthenticationTraceData data) {
            this.data = data;
        }

        AuthenticationTraceData getData() {
            return data;
        }
    }

    /**
     * Prepares the record of the authentication that just made the session authenticated. Call after the state,
     * user and authentication time are set and before the session is persisted.
     *
     * @return the pending record, or null when no record is produced
     */
    public PendingAuthentication prepare(SessionId session) {
        if (session == null || session.getState() != SessionIdState.AUTHENTICATED || StringUtils.isBlank(session.getUserDn())
                || session.getSessionAttributes() == null || session.getAuthenticationTime() == null) {
            return null;
        }
        final Map<String, String> attributes = session.getSessionAttributes();
        attributes.remove(AUTHENTICATION_RECORD_ID);
        if (!hooks.isEnabled()) {
            return null;
        }
        final AuthenticationTraceData data = authenticationData(session);
        if (data == null) {
            return null;
        }
        final String recordId = hooks.prepareAuthentication(attributes, session.getAuthenticationTime());
        if (StringUtils.isBlank(recordId)) {
            return null;
        }
        attributes.put(AUTHENTICATION_RECORD_ID, recordId);
        return new PendingAuthentication(data.setRecordId(recordId));
    }

    public static String getAuthenticationRecordId(SessionId session) {
        if (session == null || session.getState() != SessionIdState.AUTHENTICATED) {
            return null;
        }
        return session.getSessionAttributes().get(AUTHENTICATION_RECORD_ID);
    }

    /**
     * Same as {@link #prepare(SessionId)} for a session that is about to be created from these attributes.
     */
    public PendingAuthentication prepare(Map<String, String> sessionAttributes, Date authenticationTime, String userDn) {
        if (sessionAttributes == null || StringUtils.isBlank(userDn)) {
            return null;
        }
        final SessionId probe = new SessionId();
        probe.setUserDn(userDn);
        probe.setState(SessionIdState.AUTHENTICATED);
        probe.setAuthenticationTime(authenticationTime);
        probe.setSessionAttributes(sessionAttributes);
        return prepare(probe);
    }

    /**
     * Queues the AUTHENTICATION_EVENT. Call only after the authentication is final, that is after the external
     * session scripts accepted it. The event is sent even when the session was not persisted (for example
     * prompt=none without sessionIdPersistOnPromptNone): the authentication took place, only binding 1 may then be
     * missing.
     */
    public void emit(SessionId session, PendingAuthentication pending) {
        if (pending == null || session == null) {
            return;
        }
        hooks.onAuthenticated(() -> pending.getData().setSessionId(session.getOutsideSid()));
    }

    /**
     * Stores binding 1 for an id_token whose claims are final.
     */
    public void onIdTokenIssued(JsonWebResponse jwr, IAuthorizationGrant grant) {
        if (jwr == null || grant == null) {
            return;
        }
        hooks.onIdTokenIssued(() -> idTokenData(jwr, grant));
    }

    private AuthenticationTraceData authenticationData(SessionId session) {
        try {
            final String acr = AcrService.removeParametersFromAgamaAcr(acrOf(session.getSessionAttributes()));
            if (StringUtils.isBlank(acr)) {
                log.debug("No acr in the authenticated session, no AUTHENTICATION_EVENT");
                return null;
            }
            final User user = sessionIdService.getUser(session);
            final String subject = subject(user);
            if (StringUtils.isBlank(subject)) {
                log.debug("No subject for the authenticated session, no AUTHENTICATION_EVENT");
                return null;
            }
            return new AuthenticationTraceData()
                    .setSubject(subject)
                    .setUserFingerprint(appConfiguration.isTraceEmitTokenExchangeBootstrap()
                            ? AuthTraceHooks.userFingerprint(user) : null)
                    .setAcr(acr)
                    .setAmr(amr(acr, session))
                    .setAuthenticationTime(session.getAuthenticationTime());
        } catch (RuntimeException e) {
            log.error("Failed to collect AUTHENTICATION_EVENT values", e);
            return null;
        }
    }

    private List<String> amr(String acr, SessionId session) {
        try {
            return idTokenFactory.getAmr(acr, clientOf(session), session);
        } catch (RuntimeException e) {
            log.warn("Failed to collect amr for AUTHENTICATION_EVENT, sending it without amr", e);
            return Collections.emptyList();
        }
    }

    private IdTokenTraceData idTokenData(JsonWebResponse jwr, IAuthorizationGrant grant) {
        final String sid = jwr.getClaims().getClaimAsString(SID_CLAIM);
        final String jti = jwr.getClaims().getClaimAsString(JwtClaimName.JWT_ID);
        if (StringUtils.isBlank(sid) || StringUtils.isBlank(jti)) {
            log.debug("id_token without sid or jti, binding 1 not stored");
            return null;
        }
        final String recordId = grant.getAuthenticationRecordId();
        if (StringUtils.isBlank(recordId)) {
            log.debug("No authentication record for id_token, binding 1 not stored");
            return null;
        }
        final IdTokenTraceData data = new IdTokenTraceData()
                .setJti(jti)
                .setSessionId(sid)
                .setAuthenticationTime(grant.getAuthenticationTime())
                .setRecordId(recordId)
                .setExpirationTime(jwr.getClaims().getClaimAsDate(JwtClaimName.EXPIRATION_TIME));
        if (appConfiguration.isTraceEmitTokenExchangeBootstrap()
                && StringUtils.equals(appConfiguration.getIssuer(), jwr.getClaims().getClaimAsString(JwtClaimName.ISSUER))) {
            final User user = grant.getUser();
            data.setSubject(subject(user)).setUserFingerprint(AuthTraceHooks.userFingerprint(user));
        }
        return data;
    }

    private static String acrOf(Map<String, String> attributes) {
        final String acr = attributes.get(JwtClaimName.AUTHENTICATION_CONTEXT_CLASS_REFERENCE);
        return StringUtils.isNotBlank(acr) ? acr : attributes.get(ACR_VALUES_ATTRIBUTE);
    }

    private Client clientOf(SessionId session) {
        final String clientId = session.getSessionAttributes().get(CLIENT_ID_ATTRIBUTE);
        return StringUtils.isNotBlank(clientId) ? clientService.getClient(clientId) : null;
    }

    /**
     * The public subject identifier, the same for every client, so records of one person correlate across clients.
     */
    private String subject(User user) {
        if (user == null) {
            return null;
        }
        final String openidSubAttribute = appConfiguration.getOpenidSubAttribute();
        if (StringUtils.isBlank(openidSubAttribute) || "uid".equalsIgnoreCase(openidSubAttribute)) {
            return user.getUserId();
        }
        return user.getAttribute(openidSubAttribute);
    }
}
