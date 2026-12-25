package io.jans.as.server.service;

import io.jans.as.common.model.session.SessionId;
import io.jans.as.common.model.session.SessionIdState;
import io.jans.as.model.configuration.AppConfiguration;
import io.jans.as.server.model.exception.InvalidSessionStateException;
import io.jans.as.server.service.external.ExternalApplicationSessionService;
import io.jans.as.server.service.trace.AuthenticationTraceSupport;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.Logger;

import java.util.HashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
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

    @Mock
    private AuthenticationTraceSupport authenticationTraceSupport;

    @Mock
    private Logger log;

    @Mock
    private ExternalApplicationSessionService externalApplicationSessionService;

    @Mock
    private AppConfiguration appConfiguration;

    @Spy
    @InjectMocks
    private SessionIdService sessionIdService;

    private final HttpServletRequest request = mock(HttpServletRequest.class);

    @BeforeEach
    void setUp() {
        lenient().doReturn(null).when(sessionIdService).getUser(any());
        lenient().doReturn(true).when(sessionIdService).updateSessionId(any(), anyBoolean(), anyBoolean(), anyBoolean());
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
            assertNotNull(prepared.getAuthenticationTime());
            return "r1";
        }).when(authenticationTraceSupport).prepare(any(SessionId.class));
        when(externalApplicationSessionService.isEnabled()).thenReturn(true);
        when(externalApplicationSessionService.executeExternalStartSessionMethods(request, session)).thenReturn(true);

        SessionId result = sessionIdService.setSessionIdStateAuthenticated(request, null, session, "uid=u1,ou=people");

        assertSame(session, result);
        InOrder order = inOrder(authenticationTraceSupport, sessionIdService, externalApplicationSessionService);
        order.verify(authenticationTraceSupport).prepare(session);
        order.verify(sessionIdService).updateSessionId(eq(session), anyBoolean(), anyBoolean(), anyBoolean());
        order.verify(externalApplicationSessionService).executeExternalStartSessionMethods(request, session);
        order.verify(authenticationTraceSupport).emit(session, "r1");
    }

    @Test
    void setSessionIdStateAuthenticated_sessionScriptRefusal_emitsNothing() {
        SessionId session = unauthenticatedSession();
        when(authenticationTraceSupport.prepare(any(SessionId.class))).thenReturn("r1");
        when(externalApplicationSessionService.isEnabled()).thenReturn(true);
        when(externalApplicationSessionService.executeExternalStartSessionMethods(request, session)).thenReturn(false);

        assertThrows(InvalidSessionStateException.class,
                () -> sessionIdService.setSessionIdStateAuthenticated(request, null, session, "uid=u1,ou=people"));

        verify(authenticationTraceSupport, never()).emit(any(), anyString());
    }

    @Test
    void setSessionIdStateAuthenticated_withoutSessionScripts_emits() {
        SessionId session = unauthenticatedSession();
        when(authenticationTraceSupport.prepare(any(SessionId.class))).thenReturn("r1");
        when(externalApplicationSessionService.isEnabled()).thenReturn(false);

        sessionIdService.setSessionIdStateAuthenticated(request, null, session, "uid=u1,ou=people");

        verify(authenticationTraceSupport).emit(session, "r1");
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
