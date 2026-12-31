package io.jans.as.server.service.trace;

import io.jans.as.common.model.common.User;
import io.jans.as.model.jwt.Jwt;
import io.jans.as.model.trace.AuthTraceService;
import io.jans.as.model.trace.ExecutionStartedTraceData;
import io.jans.as.server.util.TokenHashUtil;
import io.jans.as.model.trace.IdJagTraceData;
import io.jans.as.model.trace.AuthenticationTraceData;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.Logger;

import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AuthTraceHooksTest {

    @Mock
    private Logger log;

    @Mock
    private Instance<AuthTraceService> traceServices;

    @Mock
    private AuthTraceService service;

    @InjectMocks
    private AuthTraceHooks hooks;

    @Test
    void withoutImplementation_doesNothing() {
        when(traceServices.isResolvable()).thenReturn(false);
        AtomicBoolean supplierCalled = new AtomicBoolean();

        assertFalse(hooks.isEnabled());
        assertNull(hooks.prepareAuthentication(new HashMap<>(), new Date()));
        hooks.onAuthenticated(() -> {
            supplierCalled.set(true);
            return new AuthenticationTraceData();
        });
        assertEquals(Collections.emptyMap(), hooks.beforeIdJagAccessToken("jti"));

        assertFalse(supplierCalled.get());
        verify(traceServices, never()).get();
    }

    @Test
    void disabled_doesNotComputeData() {
        enable(false);
        AtomicBoolean supplierCalled = new AtomicBoolean();

        hooks.onAuthenticated(() -> {
            supplierCalled.set(true);
            return new AuthenticationTraceData();
        });

        assertFalse(supplierCalled.get());
        verify(service, never()).onAuthenticated(any());
    }

    @Test
    void enabled_passesData() {
        enable(true);
        AuthenticationTraceData data = new AuthenticationTraceData().setRecordId("r1");
        Map<String, String> attributes = new HashMap<>();
        Date authTime = new Date();
        when(service.prepareAuthentication(attributes, authTime)).thenReturn("r1");

        assertEquals("r1", hooks.prepareAuthentication(attributes, authTime));
        hooks.onAuthenticated(() -> data);

        verify(service).onAuthenticated(data);
    }

    @Test
    void producerFailure_neverReachesCaller() {
        enable(true);
        when(service.prepareAuthentication(any(), any())).thenThrow(new IllegalStateException("boom"));
        doThrow(new NoClassDefFoundError("missing")).when(service).onAuthenticated(any());
        when(service.beforeIdJagAccessToken(anyString())).thenThrow(new IllegalStateException("boom"));

        assertNull(hooks.prepareAuthentication(new HashMap<>(), new Date()));
        hooks.onAuthenticated(AuthenticationTraceData::new);
        assertEquals(Collections.emptyMap(), hooks.beforeIdJagAccessToken("jti"));
    }

    @Test
    void supplierFailure_neverReachesCaller() {
        enable(true);
        Supplier<AuthenticationTraceData> failing = () -> {
            throw new IllegalStateException("lookup failed");
        };

        hooks.onAuthenticated(failing);

        verify(service, never()).onAuthenticated(any());
    }

    @Test
    void isEnabledFailure_meansDisabled() {
        when(traceServices.isResolvable()).thenReturn(true);
        when(traceServices.get()).thenReturn(service);
        when(service.isEnabled()).thenThrow(new IllegalStateException("boom"));

        assertFalse(hooks.isEnabled());
    }

    @Test
    void ambiguousImplementations_disableEmission() {
        when(traceServices.isResolvable()).thenReturn(false);
        when(traceServices.isAmbiguous()).thenReturn(true);

        assertFalse(hooks.isEnabled());
        assertFalse(hooks.isEnabled());

        verify(log).warn(anyString());
    }

    @Test
    void enabled_returnsProducerMap() {
        enable(true);
        Map<String, String> values = Collections.singletonMap("trace_execution_id", "t1");
        when(service.beforeIdJagAccessToken("jti")).thenReturn(values);

        assertSame(values, hooks.beforeIdJagAccessToken("jti"));
        assertTrue(hooks.isEnabled());
    }

    @Test
    void idJagCacheFailureDoesNotReachExchange() {
        enable(true);
        IdJagTraceData data = new IdJagTraceData();
        doThrow(new IllegalStateException("cache unavailable")).when(service).onIdJagIssued(data);
        hooks.onIdJagIssued(() -> null);
        hooks.onIdJagIssued(() -> data);
        verify(service).onIdJagIssued(data);
        verify(service, never()).onIdJagIssued(null);
    }

    @Test
    void blankAccountIdentifierCannotBecomeAFingerprint() {
        User user = new User();
        user.setAttribute("inum", "  ");
        assertNull(AuthTraceHooks.userFingerprint(user));
    }

    @Test
    void validatedHookSkipsAbsentOrDisabledProducer() {
        Jwt jwt = new Jwt();
        assertTrue(hooks.beforeIdJagAccessToken(jwt, "compact", new User(), "client").isEmpty());
        enable(false);
        assertTrue(hooks.beforeIdJagAccessToken(jwt, "compact", new User(), "client").isEmpty());
        verify(service, never()).beforeIdJagAccessToken(any(), any(), any(), any(), any());
    }

    @Test
    void legacyOrFailingProducerDoesNotReserveScriptFields() {
        enable(true);
        when(service.managesIdJagAccessToken("op")).thenCallRealMethod().thenThrow(new IllegalStateException());
        assertFalse(hooks.managesIdJagAccessToken("op"));
        assertFalse(hooks.managesIdJagAccessToken("op"));
    }

    @Test
    void validatedHookNeverFallsBackToJtiOnly() {
        enable(true);
        Jwt jwt = new Jwt();
        jwt.getClaims().setClaim("iss", "op");
        jwt.getClaims().setClaim("jti", "j");
        User user = new User();
        user.setAttribute("inum", "internal-A");
        String digest = TokenHashUtil.traceFingerprint("exact.compact.value");
        Map<String, String> pair = Map.of("trace_execution_id", "id", "execution_authority", "op");
        when(service.beforeIdJagAccessToken("op", "j", digest, TokenHashUtil.traceFingerprint("internal-A"), "client")).thenCallRealMethod()
                .thenReturn(pair).thenThrow(new IllegalStateException("cache unavailable"));
        assertTrue(hooks.beforeIdJagAccessToken(jwt, "exact.compact.value", user, "client").isEmpty());
        assertEquals(pair, hooks.beforeIdJagAccessToken(jwt, "exact.compact.value", user, "client"));
        assertTrue(hooks.beforeIdJagAccessToken(jwt, "exact.compact.value", user, "client").isEmpty());
        verify(service, never()).beforeIdJagAccessToken(anyString());
        verify(service, never()).beforeIdJagAccessToken(any(), any(), any());
    }

    @Test
    void executionIsLazyAndCleanupRunsEvenWhenDisabled() {
        enable(false);
        hooks.afterIdJagAccessToken(() -> { throw new AssertionError("disabled"); });
        doThrow(new IllegalStateException("unavailable")).when(service).clearIdJagAccessToken();
        hooks.clearIdJagAccessToken();
        verify(service).clearIdJagAccessToken();
        verify(service, never()).afterIdJagAccessToken(any());
    }

    @Test
    void legacyProducerNeverReceivesSkippedIssuanceAsAnEvent() {
        enable(true);
        Map<String, String> pair = Map.of("trace_execution_id", "id", "execution_authority", "op");
        ExecutionStartedTraceData.SkipReason reason = ExecutionStartedTraceData.SkipReason.STORED_TOKEN_MISMATCH;
        doCallRealMethod().when(service).onIdJagAccessTokenSkipped(pair, reason);
        hooks.afterIdJagAccessToken(() -> ExecutionStartedTraceData.skipped(pair, reason));
        verify(service).onIdJagAccessTokenSkipped(pair, reason);
        verify(service, never()).afterIdJagAccessToken(any());
        verifyNoMoreInteractions(log);
    }

    @Test
    void skipFailureDoesNotExposeProducerExceptionOrRetryEmission() {
        enable(true);
        Map<String, String> pair = Map.of("trace_execution_id", "id", "execution_authority", "op");
        ExecutionStartedTraceData.SkipReason reason = ExecutionStartedTraceData.SkipReason.INVALID_TOKEN_CLAIMS;
        doThrow(new IllegalStateException("private-test-jti")).when(service).onIdJagAccessTokenSkipped(pair, reason);
        hooks.afterIdJagAccessToken(() -> ExecutionStartedTraceData.skipped(pair, reason));
        verify(service).onIdJagAccessTokenSkipped(pair, reason);
        verify(service, never()).afterIdJagAccessToken(any());
        verify(log).error("TRACE producer failed to emit an execution record");
        verifyNoMoreInteractions(log);
    }

    @Test
    void skipsIncompleteIssuanceAndIsolatesProducerFailure() {
        enable(true);
        hooks.afterIdJagAccessToken(() -> null);
        verify(service, never()).afterIdJagAccessToken(any());
        ExecutionStartedTraceData data = new ExecutionStartedTraceData();
        doThrow(new IllegalStateException("unavailable")).when(service).afterIdJagAccessToken(data);
        hooks.afterIdJagAccessToken(() -> data);
        verify(service).afterIdJagAccessToken(data);
    }

    @Test
    void bindingFailureLogsNeitherExceptionTextNorCredentials() {
        enable(true);
        IllegalStateException failure = new IllegalStateException("cache entry containing credentials");
        hooks.onAuthenticated(() -> { throw failure; });
        hooks.onIdTokenIssued(() -> { throw failure; });
        hooks.onIdJagIssued(() -> { throw failure; });
        verify(log).error("TRACE producer failed to emit an authentication record");
        verify(log).error("TRACE producer failed to bind an id_token");
        verify(log).error("TRACE producer failed to bind an ID-JAG");
        verifyNoMoreInteractions(log);
    }

    private void enable(boolean enabled) {
        when(traceServices.isResolvable()).thenReturn(true);
        when(traceServices.get()).thenReturn(service);
        when(service.isEnabled()).thenReturn(enabled);
    }
}
