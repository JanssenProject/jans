package io.jans.as.server.token.ws.rs;

import io.jans.as.common.model.common.User;
import io.jans.as.common.model.registration.Client;
import io.jans.as.model.configuration.AppConfiguration;
import io.jans.as.model.jwt.Jwt;
import io.jans.as.server.authorize.ws.rs.AuthzDetailsService;
import io.jans.as.server.model.common.AuthorizationGrantList;
import io.jans.as.server.model.common.ExecutionContext;
import io.jans.as.server.model.common.JwtBearerGrant;
import io.jans.as.server.service.trace.AuthTraceHooks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.Logger;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class JwtGrantServiceTest {

    private static final String ASSERTION = "eyJhbGciOiJSUzI1NiJ9.eyJpc3MiOiJvcCIsImp0aSI6ImoifQ.AA";

    @Mock Logger log;
    @Mock AppConfiguration configuration;
    @Mock IdJagValidatorService validator;
    @Mock AuthorizationGrantList grants;
    @Mock AuthzDetailsService details;
    @Mock AuthTraceHooks hooks;
    @Mock Client client;
    @Mock ExecutionContext context;
    @Mock JwtBearerGrant grant;
    @InjectMocks JwtGrantService service;

    @Test
    void rejectedAssertionNeverPrepares() {
        when(validator.isIdJag(any(Jwt.class))).thenReturn(true);
        IllegalArgumentException replay = new IllegalArgumentException("replayed");
        when(validator.validateIdJag(any(), same(client), same(context))).thenThrow(replay);
        assertSame(replay, assertThrows(IllegalArgumentException.class,
                () -> service.processJwtBearer(ASSERTION, "read", null, client, null, context)));
        verifyNoInteractions(hooks, grants);
    }

    @Test
    void rejectedPermissionsNeverPrepare() {
        when(validator.isIdJag(any(Jwt.class))).thenReturn(true);
        when(validator.validateIdJag(any(), same(client), same(context))).thenReturn(new User());
        when(grants.createJwtBearerGrant(any(), same(client))).thenReturn(grant);
        when(details.checkAuthzDetailsAndSave(null, grant)).thenThrow(new IllegalArgumentException("denied"));
        assertThrows(IllegalArgumentException.class,
                () -> service.processJwtBearer(ASSERTION, "read", null, client, null, context));
        verifyNoInteractions(hooks);
    }

    @Test
    void preparesValidatedAssertionAfterPolicyAndBeforeTokenCreation() {
        when(client.isAccessTokenAsJwt()).thenReturn(true);
        when(client.getClientId()).thenReturn("client");
        User user = new User();
        when(validator.isIdJag(any(Jwt.class))).thenReturn(true);
        when(validator.validateIdJag(any(), same(client), same(context))).thenReturn(user);
        when(grants.createJwtBearerGrant(user, client)).thenReturn(grant);
        when(hooks.managesIdJagAccessToken("op")).thenReturn(true);
        IllegalStateException failure = new IllegalStateException("issuance failed");
        when(grant.createAccessToken(same(context), any())).thenThrow(failure);
        assertSame(failure, assertThrows(IllegalStateException.class,
                () -> service.processJwtBearer(ASSERTION, "read", null, client, null, context)));

        InOrder order = inOrder(validator, grant, details, hooks);
        org.mockito.ArgumentCaptor<Jwt> validated = org.mockito.ArgumentCaptor.forClass(Jwt.class);
        order.verify(validator).validateIdJag(validated.capture(), same(client), same(context));
        order.verify(grant).checkScopesPolicy("read");
        order.verify(details).checkAuthzDetailsAndSave(null, grant);
        order.verify(hooks).managesIdJagAccessToken("op");
        order.verify(hooks).beforeIdJagAccessToken(same(validated.getValue()), eq(ASSERTION), same(user), eq("client"));
        order.verify(grant).createAccessToken(same(context), any());
        order.verify(hooks).clearIdJagAccessToken();
        verifyNoMoreInteractions(hooks);
    }
}
