package io.jans.as.server.service;

import io.jans.as.common.model.session.SessionId;
import io.jans.as.common.model.session.SessionIdState;
import io.jans.as.model.config.BaseDnConfiguration;
import io.jans.as.model.config.StaticConfiguration;
import io.jans.as.common.model.common.User;
import io.jans.as.model.configuration.AppConfiguration;
import io.jans.as.model.jwt.JwtClaimName;
import io.jans.as.server.model.exception.InvalidSessionStateException;
import io.jans.as.server.service.external.ExternalApplicationSessionService;
import io.jans.as.server.service.trace.AuthenticationTraceSupport;
import io.jans.as.server.service.trace.AuthenticationTraceSupport.PendingAuthentication;
import io.jans.orm.exception.EntryPersistenceException;
import io.jans.orm.exception.operation.MissingEntrySearchException;
import io.jans.service.CacheService;
import io.jans.service.LocalCacheService;
import io.jans.service.cache.InMemoryCacheProvider;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import io.jans.util.security.SecurityProviderUtility;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.Logger;

import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doCallRealMethod;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SessionIdServiceTraceTest {

    private static final String USER_DN = "uid=jdoe,ou=people";

    @Mock
    private AuthenticationTraceSupport authenticationTraceSupport;

    @Mock
    private Logger log;

    @Mock
    private ExternalApplicationSessionService externalApplicationSessionService;

    @Mock
    private AppConfiguration appConfiguration;

    @Mock
    private StaticConfiguration staticConfiguration;

    @Mock
    private UserService userService;

    @Mock
    private CookieService cookieService;

    @Mock
    private io.jans.orm.PersistenceEntryManager persistenceEntryManager;

    @Mock
    private CacheService cacheService;

    @Mock
    private LocalCacheService localCacheService;

    @Spy
    @InjectMocks
    private SessionIdService sessionIdService;

    private final HttpServletRequest request = mock(HttpServletRequest.class);
    private final PendingAuthentication pending = mock(PendingAuthentication.class);

    @BeforeAll
    static void installProvider() {
        SecurityProviderUtility.installBCProvider(true);
    }

    @BeforeEach
    void setUp() {
        lenient().doReturn(null).when(sessionIdService).getUser(any());
        lenient().doReturn(true).when(sessionIdService).updateSessionId(any(), anyBoolean(), anyBoolean(), anyBoolean());
        lenient().doReturn(true).when(sessionIdService).persistSessionId(any(), anyBoolean());
        lenient().doReturn(true).when(sessionIdService).persistSessionId(any());
        lenient().doReturn(true).when(sessionIdService).remove(any(SessionId.class));
        lenient().doReturn(true).when(sessionIdService).reinitLogin(any(), anyBoolean());
        lenient().doNothing().when(sessionIdService).externalEvent(any());
        lenient().when(appConfiguration.getChangeSessionIdOnAuthentication()).thenReturn(false);
    }

    @Test
    void setSessionIdStateAuthenticated_preparesBeforePersistAndEmitsAfterSessionScripts() {
        SessionId session = unauthenticatedSession();
        doAnswer(invocation -> {
            SessionId prepared = invocation.getArgument(0);
            assertEquals(SessionIdState.AUTHENTICATED, prepared.getState());
            assertEquals(USER_DN, prepared.getUserDn());
            assertNotNull(prepared.getAuthenticationTime());
            return pending;
        }).when(authenticationTraceSupport).prepare(any(SessionId.class));
        when(externalApplicationSessionService.isEnabled()).thenReturn(true);
        when(externalApplicationSessionService.executeExternalStartSessionMethods(request, session)).thenReturn(true);

        SessionId result = sessionIdService.setSessionIdStateAuthenticated(request, null, session, USER_DN);

        assertSame(session, result);
        InOrder order = inOrder(authenticationTraceSupport, sessionIdService, externalApplicationSessionService);
        order.verify(authenticationTraceSupport).prepare(session);
        order.verify(sessionIdService).updateSessionId(eq(session), anyBoolean(), anyBoolean(), anyBoolean());
        order.verify(externalApplicationSessionService).executeExternalStartSessionMethods(request, session);
        order.verify(authenticationTraceSupport).emit(session, pending);
    }

    @Test
    void authenticateRopcSession_withRotationDisabledKeepsIdAndCapturesItsOwnAuthentication() {
        SessionId session = unauthenticatedSession();
        session.setState(SessionIdState.AUTHENTICATED);
        session.setUserDn(USER_DN);
        Date previousAuthentication = new Date(1);
        session.setAuthenticationTime(previousAuthentication);
        String sessionId = session.getId();
        User user = new User();
        user.setDn(USER_DN);
        when(authenticationTraceSupport.prepare(session)).thenAnswer(invocation -> {
            assertTrue(Thread.holdsLock(session));
            assertEquals("ropc-script", session.getSessionAttributes().get(JwtClaimName.AUTHENTICATION_CONTEXT_CLASS_REFERENCE));
            assertTrue(session.getAuthenticationTime().after(previousAuthentication));
            session.getSessionAttributes().put(AuthenticationTraceSupport.AUTHENTICATION_RECORD_ID, "ropc-record");
            return pending;
        });

        SessionIdService.SessionAuthentication authentication = sessionIdService.authenticateRopcSession(
                request, mock(HttpServletResponse.class), session, user, "ropc-script").getSecond();
        Date authenticationTime = session.getAuthenticationTime();

        session.setAuthenticationTime(new Date(authenticationTime.getTime() + 1));
        session.getSessionAttributes().put(AuthenticationTraceSupport.AUTHENTICATION_RECORD_ID, "later-record");

        assertEquals(sessionId, session.getId());
        assertEquals(authenticationTime, authentication.getAuthenticationTime());
        assertEquals("ropc-record", authentication.getRecordId());
        verify(authenticationTraceSupport).emit(session, pending);
    }

    @Test
    void authenticateRopcSession_rotatesEstablishedSessionWithoutRestartingIt() {
        SessionId original = unauthenticatedSession();
        original.setState(SessionIdState.AUTHENTICATED);
        Date oldAuthenticationTime = new Date(1);
        original.setAuthenticationTime(oldAuthenticationTime);
        User user = new User();
        user.setDn(USER_DN);
        HttpServletResponse response = mock(HttpServletResponse.class);
        original.setDn("sid=internal,ou=sessions,o=jans");
        when(appConfiguration.getSessionIdPersistInCache()).thenReturn(true);
        when(cacheService.removeIf(eq(original.getDn()), any())).thenReturn(Optional.of(true));
        stubRopcRotation();
        lenient().when(externalApplicationSessionService.isEnabled()).thenReturn(true);
        when(authenticationTraceSupport.prepare(any(SessionId.class))).thenReturn(pending);

        var result = sessionIdService.authenticateRopcSession(request, response, original, user, "ropc-script");
        SessionId replacement = result.getFirst();

        assertNotEquals(original.getId(), replacement.getId());
        assertEquals(oldAuthenticationTime, original.getAuthenticationTime());
        assertEquals(replacement.getDn(), result.getSecond().getSessionDn());
        assertTrue(result.getSecond().getAuthenticationTime().after(oldAuthenticationTime));
        assertTrue(original.isReplaced());
        InOrder order = inOrder(sessionIdService, cacheService, cookieService);
        order.verify(sessionIdService).persistSessionId(replacement, true);
        order.verify(cacheService).removeIf(eq(original.getDn()), any());
        order.verify(cookieService).createSessionIdCookie(replacement, request, response, false);
        verify(externalApplicationSessionService, never()).executeExternalStartSessionMethods(request, replacement);
        verify(authenticationTraceSupport).emit(replacement, pending);
        assertThrows(InvalidSessionStateException.class,
                () -> sessionIdService.authenticateRopcSession(request, response, original, user, "ropc-script"));
    }

    @Test
    void authenticateRopcSession_failedReplacementKeepsOriginalAndDoesNotSendCookie() {
        SessionId original = unauthenticatedSession();
        original.setState(SessionIdState.AUTHENTICATED);
        Date oldAuthenticationTime = new Date(1);
        original.setAuthenticationTime(oldAuthenticationTime);
        User user = new User();
        user.setDn(USER_DN);
        HttpServletResponse response = mock(HttpServletResponse.class);
        stubRopcRotation();
        doReturn(false).when(sessionIdService).persistSessionId(any(), eq(true));

        assertThrows(InvalidSessionStateException.class,
                () -> sessionIdService.authenticateRopcSession(request, response, original, user, "ropc-script"));

        assertEquals(oldAuthenticationTime, original.getAuthenticationTime());
        assertEquals(SessionIdState.AUTHENTICATED, original.getState());
        verify(sessionIdService, never()).remove(original);
        verify(cookieService, never()).createSessionIdCookie(any(), any(), any(), anyBoolean());
        verify(authenticationTraceSupport, never()).emit(any(), any());
    }

    @Test
    void failedCleanupInvalidatesReplacementBeforeRetry() {
        stubRopcRotation();
        SessionId original = unauthenticatedSession();
        User user = new User();
        user.setDn(USER_DN);
        doReturn(false, true).when(sessionIdService).remove(any(SessionId.class));
        assertThrows(InvalidSessionStateException.class, () -> sessionIdService.authenticateRopcSession(
                request, mock(HttpServletResponse.class), original, user, "ropc-script"));
        var replacement = org.mockito.ArgumentCaptor.forClass(SessionId.class);
        verify(sessionIdService).updateSessionId(replacement.capture(), eq(false), eq(true), eq(true));
        assertEquals(SessionIdState.UNAUTHENTICATED, replacement.getValue().getState());
        assertTrue(replacement.getValue().getUserDn().isEmpty());
        verify(sessionIdService, org.mockito.Mockito.times(2)).remove(replacement.getValue());
    }

    private SessionId cachedSession() {
        stubRopcRotation();
        when(appConfiguration.getSessionIdPersistInCache()).thenReturn(true);
        when(appConfiguration.getSessionIdLifetime()).thenReturn(3600);
        doCallRealMethod().when(sessionIdService).persistSessionId(any(), eq(true));
        lenient().doCallRealMethod().when(sessionIdService).remove(any(SessionId.class));
        SessionId original = unauthenticatedSession();
        original.setState(SessionIdState.AUTHENTICATED);
        original.setDn("sid=internal,ou=sessions,o=jans");
        original.setCreationDate(new Date());
        return original;
    }

    private void stubReplacementWrite() {
        doAnswer(call -> {
            SessionId replacement = call.getArgument(2);
            doReturn(replacement).when(cacheService).get(replacement.getDn());
            return null;
        }).when(cacheService).put(anyInt(), anyString(), any());
    }

    @Test
    void concurrentDeviceRotationPreservesTheNewCredentialAndRejectsStaleSuccessor() {
        SessionId original = cachedSession();
        original.getDeviceSecrets().add("previous");
        SessionId concurrent = org.apache.commons.lang3.SerializationUtils.clone(original);
        InMemoryCacheProvider cache = new InMemoryCacheProvider();
        cache.configure(null);
        cache.create();
        cache.put(3600, original.getDn(), concurrent);
        doAnswer(call -> {
            cache.put(3600, call.getArgument(1), call.getArgument(2));
            concurrent.getDeviceSecrets().clear();
            concurrent.getDeviceSecrets().add("rotated");
            assertTrue(cache.replace(3600, original.getDn(), concurrent));
            return null;
        }).when(cacheService).put(anyInt(), anyString(), any());
        when(cacheService.get(anyString())).thenAnswer(call -> cache.get(call.getArgument(0)));
        when(cacheService.removeIf(eq(original.getDn()), any())).thenAnswer(call ->
                cache.removeIf(original.getDn(), call.getArgument(1)));
        doAnswer(call -> {
            cache.remove(call.getArgument(0));
            return null;
        }).when(cacheService).remove(anyString());
        User user = new User();
        user.setDn(USER_DN);
        assertThrows(InvalidSessionStateException.class, () -> sessionIdService.authenticateRopcSession(
                request, mock(HttpServletResponse.class), original, user, "ropc-script"));
        assertSame(concurrent, cache.get(original.getDn()));
        assertEquals(java.util.List.of("rotated"), concurrent.getDeviceSecrets());
        verify(cookieService, never()).createSessionIdCookie(any(), any(), any(), anyBoolean());
    }

    @Test
    void unsupportedConditionalRemovalPreservesOriginal() {
        SessionId original = cachedSession();
        when(cacheService.removeIf(eq(original.getDn()), any())).thenReturn(Optional.empty());
        stubReplacementWrite();
        doReturn(true).when(sessionIdService).remove(any(SessionId.class));
        User user = new User();
        user.setDn(USER_DN);
        assertThrows(InvalidSessionStateException.class, () -> sessionIdService.authenticateRopcSession(
                request, mock(HttpServletResponse.class), original, user, "ropc-script"));
        verify(cacheService, never()).remove(original.getDn());
        verify(sessionIdService).remove(any(SessionId.class));
        verify(sessionIdService, never()).remove(original);
        assertFalse(original.isReplaced());
        verify(cookieService, never()).createSessionIdCookie(any(), any(), any(), anyBoolean());
    }

    @Test
    void rotationUsesBackendConditionalDeleteWithoutRequiringGeneralTransactions() {
        stubRopcRotation();
        SessionId original = unauthenticatedSession();
        original.setDn("sid=internal,ou=sessions,o=jans");
        original.setState(SessionIdState.AUTHENTICATED);
        original.getDeviceSecrets().add("current");
        when(persistenceEntryManager.removeIf(eq(original.getDn()), eq(SessionId.class), any()))
                .thenAnswer(call -> {
                    java.util.function.Predicate<SessionId> matches = call.getArgument(2);
                    assertTrue(matches.test(original));
                    SessionId changed = original.copyForRotation(original.getId(), original.getDn());
                    changed.getDeviceSecrets().add("new");
                    assertFalse(matches.test(changed));
                    return Optional.of(true);
                });

        User user = new User();
        user.setDn(USER_DN);
        HttpServletResponse response = mock(HttpServletResponse.class);
        SessionId active = sessionIdService.authenticateRopcSession(request, response, original, user, "ropc-script").getFirst();

        verify(persistenceEntryManager, never()).remove(original.getDn(), SessionId.class);
        verify(cookieService).createSessionIdCookie(active, request, response, false);
        assertTrue(original.isReplaced());
    }

    @Test
    void lostDeleteResponseWithConfirmedSqlMissCompletesRotation() {
        stubRopcRotation();
        SessionId original = unauthenticatedSession();
        original.setState(SessionIdState.AUTHENTICATED);
        String dn = "sid=internal,ou=sessions,o=jans";
        original.setDn(dn);
        when(persistenceEntryManager.removeIf(eq(dn), eq(SessionId.class), any()))
                .thenThrow(new EntryPersistenceException("response lost"));
        when(persistenceEntryManager.isEntryAbsent(SessionId.class, dn)).thenCallRealMethod();
        when(persistenceEntryManager.find(SessionId.class, dn))
                .thenThrow(new EntryPersistenceException(new MissingEntrySearchException("no row")));

        User user = new User();
        user.setDn(USER_DN);
        HttpServletResponse response = mock(HttpServletResponse.class);
        SessionId active = sessionIdService.authenticateRopcSession(request, response, original, user, "ropc-script").getFirst();

        assertTrue(original.isReplaced());
        verify(sessionIdService, never()).remove(active);
        verify(cookieService).createSessionIdCookie(active, request, response, false);
    }

    @Test
    void lostConditionalDeleteResponseChecksSharedStorageBeforeRollback() {
        SessionId original = cachedSession();
        stubReplacementWrite();
        when(cacheService.removeIf(eq(original.getDn()), any())).thenThrow(new IllegalStateException());
        when(cacheService.isAbsent(original.getDn())).thenReturn(true);
        User user = new User();
        user.setDn(USER_DN);
        HttpServletResponse response = mock(HttpServletResponse.class);
        SessionId active = sessionIdService.authenticateRopcSession(request, response, original, user, "ropc-script").getFirst();
        verify(cacheService).isAbsent(original.getDn());
        verify(cacheService, never()).remove(active.getDn());
        verify(cookieService).createSessionIdCookie(active, request, response, false);
    }

    @Test
    void indeterminateDeletionRetainsReplacementWithoutCookie() {
        SessionId original = cachedSession();
        stubReplacementWrite();
        when(cacheService.removeIf(eq(original.getDn()), any())).thenThrow(new IllegalStateException());
        when(cacheService.isAbsent(original.getDn())).thenThrow(new IllegalStateException());
        User user = new User();
        user.setDn(USER_DN);
        assertThrows(InvalidSessionStateException.class, () -> sessionIdService.authenticateRopcSession(
                request, mock(HttpServletResponse.class), original, user, "ropc-script"));
        verify(cacheService, never()).remove(anyString());
        verify(cookieService, never()).createSessionIdCookie(any(), any(), any(), anyBoolean());
    }

    @Test
    void silentCacheWriteFailureKeepsOriginal() {
        SessionId original = cachedSession();
        User user = new User();
        user.setDn(USER_DN);
        HttpServletResponse response = mock(HttpServletResponse.class);
        assertThrows(InvalidSessionStateException.class,
                () -> sessionIdService.authenticateRopcSession(request, response, original, user, "ropc-script"));
        verify(cacheService).put(anyInt(), anyString(), any(SessionId.class));
        verify(cacheService, never()).remove(original.getDn());
        verify(cookieService, never()).createSessionIdCookie(any(), any(), any(), anyBoolean());
        verify(authenticationTraceSupport, never()).emit(any(), any());
    }

    @Test
    void staleCopyCannotRecreateRetiredCacheEntry() {
        SessionId original = cachedSession();
        InMemoryCacheProvider cache = new InMemoryCacheProvider();
        cache.configure(null);
        cache.create();
        cache.put(3600, original.getDn(), original);
        when(cacheService.get(anyString())).thenAnswer(call -> cache.get(call.getArgument(0)));
        doAnswer(call -> {
            cache.put(call.getArgument(0), call.getArgument(1), call.getArgument(2));
            return null;
        }).when(cacheService).put(anyInt(), anyString(), any());
        when(cacheService.removeIf(eq(original.getDn()), any())).thenAnswer(call ->
                cache.removeIf(original.getDn(), call.getArgument(1)));
        when(cacheService.replace(anyInt(), anyString(), any())).thenAnswer(call ->
                cache.replace(call.getArgument(0), call.getArgument(1), call.getArgument(2)));
        doCallRealMethod().when(sessionIdService).updateSessionId(any(), anyBoolean(), anyBoolean(), anyBoolean());
        SessionId stale = org.apache.commons.lang3.SerializationUtils.clone(sessionIdService.getSessionByDn(original.getDn()));
        assertTrue(sessionIdService.updateSessionId(original, false, true, true));
        User user = new User();
        user.setDn(USER_DN);
        SessionId active = sessionIdService.authenticateRopcSession(request, mock(HttpServletResponse.class),
                original, user, "ropc-script").getFirst();

        assertFalse(sessionIdService.updateSessionId(stale, false, true, true));
        verify(cacheService).replace(anyInt(), eq(original.getDn()), org.mockito.ArgumentMatchers.same(stale));
        assertNull(sessionIdService.getSessionByDn(original.getDn()));
        assertSame(active, sessionIdService.getSessionByDn(active.getDn()));
    }

    private void stubRopcRotation() {
        when(appConfiguration.getChangeSessionIdOnAuthentication()).thenReturn(true);
        BaseDnConfiguration baseDn = new BaseDnConfiguration();
        baseDn.setSessions("ou=sessions,o=jans");
        when(staticConfiguration.getBaseDn()).thenReturn(baseDn);
    }

    @Test
    void setSessionIdStateAuthenticated_changedSessionId_historyIsInPersistedSession() {
        SessionId session = unauthenticatedSession();
        when(appConfiguration.getChangeSessionIdOnAuthentication()).thenReturn(true);
        BaseDnConfiguration baseDn = new BaseDnConfiguration();
        baseDn.setSessions("ou=sessions,o=jans");
        when(staticConfiguration.getBaseDn()).thenReturn(baseDn);
        doAnswer(invocation -> {
            SessionId prepared = invocation.<SessionId>getArgument(0);
            prepared.getSessionAttributes().put("trace_auth_records", "[{\"record_id\":\"r1\"}]");
            return pending;
        }).when(authenticationTraceSupport).prepare(any(SessionId.class));
        doAnswer(invocation -> {
            SessionId persisted = invocation.getArgument(0);
            assertEquals("[{\"record_id\":\"r1\"}]", persisted.getSessionAttributes().get("trace_auth_records"));
            return true;
        }).when(sessionIdService).persistSessionId(any(), eq(true));

        sessionIdService.setSessionIdStateAuthenticated(request, mock(HttpServletResponse.class), session, USER_DN);

        InOrder order = inOrder(authenticationTraceSupport, sessionIdService);
        order.verify(authenticationTraceSupport).prepare(session);
        order.verify(sessionIdService).remove(session);
        order.verify(sessionIdService).persistSessionId(session, true);
        order.verify(authenticationTraceSupport).emit(session, pending);
        assertEquals("outside", session.getOutsideSid());
    }

    @Test
    void setSessionIdStateAuthenticated_sessionScriptRefusal_emitsNothing() {
        SessionId session = unauthenticatedSession();
        when(authenticationTraceSupport.prepare(any(SessionId.class))).thenReturn(pending);
        when(externalApplicationSessionService.isEnabled()).thenReturn(true);
        when(externalApplicationSessionService.executeExternalStartSessionMethods(request, session)).thenReturn(false);

        assertThrows(InvalidSessionStateException.class,
                () -> sessionIdService.setSessionIdStateAuthenticated(request, null, session, USER_DN));

        verify(authenticationTraceSupport, never()).emit(any(), any());
    }

    @Test
    void setSessionIdStateAuthenticated_notPersisted_stillEmits() {
        SessionId session = unauthenticatedSession();
        when(authenticationTraceSupport.prepare(any(SessionId.class))).thenReturn(pending);
        doReturn(false).when(sessionIdService).updateSessionId(any(), anyBoolean(), anyBoolean(), anyBoolean());

        sessionIdService.setSessionIdStateAuthenticated(request, null, session, USER_DN);

        verify(authenticationTraceSupport).emit(session, pending);
    }

    @Test
    void setSessionIdStateAuthenticated_withoutSessionScripts_emits() {
        SessionId session = unauthenticatedSession();
        when(authenticationTraceSupport.prepare(any(SessionId.class))).thenReturn(pending);
        when(externalApplicationSessionService.isEnabled()).thenReturn(false);

        sessionIdService.setSessionIdStateAuthenticated(request, null, session, USER_DN);

        verify(authenticationTraceSupport).emit(session, pending);
    }

    @Test
    void generateAuthenticatedSessionId_preparesWithSessionAuthenticationTimeAndEmitsAfterScripts() {
        stubNewSession();
        Map<String, String> attributes = new HashMap<>();
        attributes.put("acr", "basic");
        when(authenticationTraceSupport.prepare(anyMap(), any(), eq(USER_DN))).thenReturn(pending);
        when(externalApplicationSessionService.isEnabled()).thenReturn(true);
        when(externalApplicationSessionService.executeExternalStartSessionMethods(eq(request), any())).thenReturn(true);

        SessionId session = sessionIdService.generateAuthenticatedSessionId(request, USER_DN, attributes);

        InOrder order = inOrder(authenticationTraceSupport, sessionIdService, externalApplicationSessionService);
        order.verify(authenticationTraceSupport).prepare(eq(attributes), eq(session.getAuthenticationTime()), eq(USER_DN));
        order.verify(sessionIdService).persistSessionId(session);
        order.verify(externalApplicationSessionService).executeExternalStartSessionMethods(request, session);
        order.verify(authenticationTraceSupport).emit(session, pending);
    }

    @Test
    void generateAuthenticatedSessionId_sessionScriptRefusal_emitsNothing() {
        stubNewSession();
        when(authenticationTraceSupport.prepare(anyMap(), any(), anyString())).thenReturn(pending);
        when(externalApplicationSessionService.isEnabled()).thenReturn(true);
        when(externalApplicationSessionService.executeExternalStartSessionMethods(eq(request), any())).thenReturn(false);

        assertThrows(InvalidSessionStateException.class,
                () -> sessionIdService.generateAuthenticatedSessionId(request, USER_DN, new HashMap<>()));

        verify(authenticationTraceSupport, never()).emit(any(), any());
    }

    @Test
    void generateAuthenticatedSessionId_notPersisted_stillEmits() {
        stubNewSession();
        when(authenticationTraceSupport.prepare(anyMap(), any(), anyString())).thenReturn(pending);
        doReturn(false).when(sessionIdService).persistSessionId(any());

        SessionId session = sessionIdService.generateAuthenticatedSessionId(request, USER_DN, new HashMap<>());

        assertNotNull(session);
        verify(authenticationTraceSupport).emit(session, pending);
    }

    private void stubNewSession() {
        BaseDnConfiguration baseDn = new BaseDnConfiguration();
        baseDn.setSessions("ou=sessions,o=jans");
        when(staticConfiguration.getBaseDn()).thenReturn(baseDn);
        lenient().when(appConfiguration.getIssuer()).thenReturn("https://as.example.org");
        lenient().when(appConfiguration.getSessionIdLifetime()).thenReturn(3600);
    }

    private static SessionId unauthenticatedSession() {
        SessionId session = new SessionId();
        session.setId("internal");
        session.setOutsideSid("outside");
        session.setState(SessionIdState.UNAUTHENTICATED);
        session.setSessionAttributes(new HashMap<>());
        return session;
    }
}
