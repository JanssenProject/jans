package io.jans.as.server.service.trace;

import io.jans.as.model.trace.AuthTraceService;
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
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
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

    private void enable(boolean enabled) {
        when(traceServices.isResolvable()).thenReturn(true);
        when(traceServices.get()).thenReturn(service);
        when(service.isEnabled()).thenReturn(enabled);
    }
}
