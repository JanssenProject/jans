package io.jans.as.server.service.trace;

import io.jans.as.common.model.common.User;
import io.jans.as.common.model.registration.Client;
import io.jans.as.common.model.session.SessionId;
import io.jans.as.common.model.session.SessionIdState;
import io.jans.as.model.configuration.AppConfiguration;
import io.jans.as.model.token.JsonWebResponse;
import io.jans.as.model.trace.AuthenticationTraceData;
import io.jans.as.model.trace.IdTokenTraceData;
import io.jans.as.server.model.common.IAuthorizationGrant;
import io.jans.as.server.model.token.IdTokenFactory;
import io.jans.as.server.service.ClientService;
import io.jans.as.server.service.SessionIdService;
import io.jans.as.server.util.TokenHashUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.Logger;

import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AuthenticationTraceSupportTest {

    private static final String USER_DN = "uid=jdoe,ou=people";

    @Mock
    private Logger log;

    @Mock
    private AuthTraceHooks hooks;

    @Mock
    private SessionIdService sessionIdService;

    @Mock
    private ClientService clientService;

    @Mock
    private IdTokenFactory idTokenFactory;

    @Mock
    private AppConfiguration appConfiguration;

    @InjectMocks
    private AuthenticationTraceSupport support;

    @Test
    void prepare_collectsValuesThenAssignsRecordId() {
        SessionId session = session(USER_DN, SessionIdState.AUTHENTICATED);
        session.getSessionAttributes().put("acr", "basic");
        session.getSessionAttributes().put("client_id", "c1");
        when(appConfiguration.isTraceEmitTokenExchangeBootstrap()).thenReturn(true);
        Client client = new Client();
        when(hooks.isEnabled()).thenReturn(true);
        when(sessionIdService.getUser(session)).thenReturn(user());
        when(appConfiguration.getOpenidSubAttribute()).thenReturn("uid");
        when(clientService.getClient("c1")).thenReturn(client);
        when(idTokenFactory.getAmr("basic", client, session)).thenReturn(Arrays.asList("10"));
        when(hooks.prepareAuthentication(session.getSessionAttributes(), session.getAuthenticationTime())).thenReturn("r1");

        AuthenticationTraceSupport.PendingAuthentication pending = support.prepare(session);
        support.emit(session, pending);
        AuthenticationTraceData data = captureAuthentication();

        assertEquals("r1", data.getRecordId());
        assertEquals("r1", AuthenticationTraceSupport.getAuthenticationRecordId(session));
        assertEquals("outside-sid", data.getSessionId());
        assertEquals("jdoe", data.getSubject());
        assertEquals(TokenHashUtil.traceFingerprint("internal-A"), data.getUserFingerprint());
        assertEquals("basic", data.getAcr());
        assertEquals(Arrays.asList("10"), data.getAmr());
        assertEquals(session.getAuthenticationTime(), data.getAuthenticationTime());
    }

    @Test
    void unreadableAccountIdentifierKeepsAuthenticationIndependent() {
        SessionId session = session(USER_DN, SessionIdState.AUTHENTICATED);
        session.getSessionAttributes().put("acr", "basic");
        User user = mock(User.class);
        when(user.getUserId()).thenReturn("jdoe");
        when(user.getAttribute("inum")).thenThrow(new IllegalStateException("internal-A"));
        when(sessionIdService.getUser(session)).thenReturn(user);
        when(appConfiguration.isTraceEmitTokenExchangeBootstrap()).thenReturn(true);
        when(hooks.isEnabled()).thenReturn(true);
        when(hooks.prepareAuthentication(anyMap(), any())).thenReturn("r1");

        support.emit(session, support.prepare(session));

        AuthenticationTraceData data = captureAuthentication();
        assertEquals("jdoe", data.getSubject());
        assertNull(data.getUserFingerprint());
        verifyNoInteractions(log);
    }

    @Test
    void prepare_withoutAcr_assignsNoRecordId() {
        SessionId session = session(USER_DN, SessionIdState.AUTHENTICATED);
        session.getSessionAttributes().put(AuthenticationTraceSupport.AUTHENTICATION_RECORD_ID, "previous-record");
        when(hooks.isEnabled()).thenReturn(true);

        assertNull(support.prepare(session));

        assertNull(AuthenticationTraceSupport.getAuthenticationRecordId(session));
        verify(hooks, never()).prepareAuthentication(anyMap(), any());
    }

    @Test
    void prepare_withoutSubject_assignsNoRecordId() {
        SessionId session = session(USER_DN, SessionIdState.AUTHENTICATED);
        session.getSessionAttributes().put("acr_values", "basic");
        when(hooks.isEnabled()).thenReturn(true);
        when(sessionIdService.getUser(session)).thenReturn(null);

        assertNull(support.prepare(session));

        verify(hooks, never()).prepareAuthentication(anyMap(), any());
    }

    @Test
    void prepare_amrFailure_sendsRecordWithoutAmr() {
        SessionId session = session(USER_DN, SessionIdState.AUTHENTICATED);
        session.getSessionAttributes().put("acr", "agama_io.jans.flow-eyJ4IjoxfQ");
        when(hooks.isEnabled()).thenReturn(true);
        when(sessionIdService.getUser(session)).thenReturn(user());
        when(appConfiguration.getOpenidSubAttribute()).thenReturn("uid");
        when(idTokenFactory.getAmr(eq("agama_io.jans.flow"), any(), eq(session))).thenThrow(new IllegalStateException("script"));
        when(hooks.prepareAuthentication(anyMap(), any())).thenReturn("r1");

        AuthenticationTraceSupport.PendingAuthentication pending = support.prepare(session);

        assertNotNull(pending);
        assertEquals("agama_io.jans.flow", pending.getData().getAcr());
        assertEquals(Collections.emptyList(), pending.getData().getAmr());
    }

    @Test
    void prepare_umaUnauthenticatedOrDisabled_skipsProducer() {
        assertNull(support.prepare(session("", SessionIdState.AUTHENTICATED)));
        assertNull(support.prepare(session(USER_DN, SessionIdState.UNAUTHENTICATED)));
        assertNull(support.prepare(new HashMap<>(), new Date(), ""));
        assertNull(support.prepare(null));
        when(hooks.isEnabled()).thenReturn(false);
        assertNull(support.prepare(session(USER_DN, SessionIdState.AUTHENTICATED)));

        verify(hooks, never()).prepareAuthentication(anyMap(), any());
        verifyNoInteractions(sessionIdService, idTokenFactory);
    }

    @Test
    void prepare_newSessionAttributes_usesSameRules() {
        HashMap<String, String> attributes = new HashMap<>();
        attributes.put("acr", "basic");
        Date authTime = new Date();
        when(hooks.isEnabled()).thenReturn(true);
        when(sessionIdService.getUser(any())).thenReturn(user());
        when(appConfiguration.getOpenidSubAttribute()).thenReturn("uid");
        when(hooks.prepareAuthentication(attributes, authTime)).thenReturn("r1");

        AuthenticationTraceSupport.PendingAuthentication pending = support.prepare(attributes, authTime, USER_DN);

        assertEquals("r1", pending.getData().getRecordId());
    }

    @Test
    void emit_withoutPending_skipsProducer() {
        support.emit(session(USER_DN, SessionIdState.AUTHENTICATED), null);

        verifyNoInteractions(hooks);
    }

    @Test
    void subject_isPublicIdentifierWhateverTheClient() {
        SessionId session = session(USER_DN, SessionIdState.AUTHENTICATED);
        session.getSessionAttributes().put("acr", "basic");
        User user = user();
        user.setAttribute("inum", "inum-1");
        when(hooks.isEnabled()).thenReturn(true);
        when(sessionIdService.getUser(session)).thenReturn(user);
        when(appConfiguration.getOpenidSubAttribute()).thenReturn("inum");
        when(hooks.prepareAuthentication(anyMap(), any())).thenReturn("r1");

        assertEquals("inum-1", support.prepare(session).getData().getSubject());
    }

    @Test
    void onIdTokenIssued_readsFinalClaimsAndGrantRecord() {
        JsonWebResponse jwr = new JsonWebResponse();
        Date exp = new Date(System.currentTimeMillis() + 60_000L);
        jwr.getClaims().setClaim("sid", "outside-sid");
        jwr.getClaims().setClaim("jti", "jti-1");
        jwr.getClaims().setExpirationTime(exp);
        IAuthorizationGrant grant = mock(IAuthorizationGrant.class);
        Date authTime = new Date(1_700_000_000_000L);
        when(grant.getAuthenticationTime()).thenReturn(authTime);
        when(grant.getAuthenticationRecordId()).thenReturn("first-record");

        support.onIdTokenIssued(jwr, grant);
        IdTokenTraceData data = captureIdToken();

        assertEquals("jti-1", data.getJti());
        assertEquals("outside-sid", data.getSessionId());
        assertEquals(authTime, data.getAuthenticationTime());
        assertEquals(exp.getTime() / 1000, data.getExpirationTime().getTime() / 1000);
        assertNull(data.getSubject());
        verify(grant, never()).getUser();
        assertEquals("first-record", data.getRecordId());
        verifyNoInteractions(sessionIdService);
    }

    @Test
    void onIdTokenIssued_usesPublicGrantSubjectEvenWithPairwiseSub() {
        JsonWebResponse jwr = new JsonWebResponse();
        jwr.getClaims().setClaim("iss", "https://as.example.org");
        jwr.getClaims().setClaim("sub", "pairwise");
        jwr.getClaims().setClaim("sid", "outside-sid");
        jwr.getClaims().setClaim("jti", "jti-1");
        IAuthorizationGrant grant = mock(IAuthorizationGrant.class);
        User original = user();
        original.setAttribute("publicSub", "public-id");
        when(grant.getUser()).thenReturn(original);
        when(grant.getAuthenticationRecordId()).thenReturn("first-record");
        when(appConfiguration.isTraceEmitTokenExchangeBootstrap()).thenReturn(true);
        when(appConfiguration.getIssuer()).thenReturn("https://as.example.org");
        when(appConfiguration.getOpenidSubAttribute()).thenReturn("publicSub");

        support.onIdTokenIssued(jwr, grant);

        IdTokenTraceData data = captureIdToken();
        assertEquals("public-id", data.getSubject());
        assertEquals(TokenHashUtil.traceFingerprint("internal-A"), data.getUserFingerprint());
        verifyNoInteractions(sessionIdService);
    }

    @Test
    void onIdTokenIssued_withoutJti_givesNoData() {
        JsonWebResponse jwr = new JsonWebResponse();
        jwr.getClaims().setClaim("sid", "outside-sid");
        support.onIdTokenIssued(jwr, mock(IAuthorizationGrant.class));
        assertNull(captureIdToken());
    }

    @Test
    void onIdTokenIssued_withoutSidOrRecord_givesNoData() {
        JsonWebResponse jwr = new JsonWebResponse();
        jwr.getClaims().setClaim("jti", "jti-1");
        support.onIdTokenIssued(jwr, mock(IAuthorizationGrant.class));
        assertNull(captureIdToken());

        JsonWebResponse withSid = new JsonWebResponse();
        withSid.getClaims().setClaim("jti", "jti-2");
        withSid.getClaims().setClaim("sid", "sid-2");
        IAuthorizationGrant grant = mock(IAuthorizationGrant.class);
        support.onIdTokenIssued(withSid, grant);

        ArgumentCaptor<Supplier<IdTokenTraceData>> captor = idTokenCaptor();
        verify(hooks, org.mockito.Mockito.times(2)).onIdTokenIssued(captor.capture());
        assertNull(captor.getAllValues().get(1).get());
    }

    @Test
    void record_carriesNoInternalSessionId() {
        SessionId session = session(USER_DN, SessionIdState.AUTHENTICATED);
        session.setId("cookie-value");
        session.getSessionAttributes().put("acr", "basic");
        when(hooks.isEnabled()).thenReturn(true);
        when(sessionIdService.getUser(session)).thenReturn(user());
        when(appConfiguration.getOpenidSubAttribute()).thenReturn("uid");
        when(hooks.prepareAuthentication(anyMap(), any())).thenReturn("r1");

        support.emit(session, support.prepare(session));
        AuthenticationTraceData data = captureAuthentication();

        assertFalse(String.valueOf(data.getSessionId()).contains("cookie-value"));
        assertEquals("outside-sid", data.getSessionId());
    }

    @SuppressWarnings("unchecked")
    private static ArgumentCaptor<Supplier<IdTokenTraceData>> idTokenCaptor() {
        return ArgumentCaptor.forClass(Supplier.class);
    }

    @SuppressWarnings("unchecked")
    private AuthenticationTraceData captureAuthentication() {
        ArgumentCaptor<Supplier<AuthenticationTraceData>> captor = ArgumentCaptor.forClass(Supplier.class);
        verify(hooks).onAuthenticated(captor.capture());
        return captor.getValue().get();
    }

    private IdTokenTraceData captureIdToken() {
        ArgumentCaptor<Supplier<IdTokenTraceData>> captor = idTokenCaptor();
        verify(hooks).onIdTokenIssued(captor.capture());
        return captor.getValue().get();
    }

    private static User user() {
        User user = new User();
        user.setUserId("jdoe");
        user.setAttribute("inum", "internal-A");
        return user;
    }

    private static SessionId session(String userDn, SessionIdState state) {
        SessionId session = new SessionId();
        session.setUserDn(userDn);
        session.setState(state);
        session.setOutsideSid("outside-sid");
        session.setAuthenticationTime(new Date(1_700_000_000_000L));
        session.setSessionAttributes(new HashMap<>());
        return session;
    }
}
