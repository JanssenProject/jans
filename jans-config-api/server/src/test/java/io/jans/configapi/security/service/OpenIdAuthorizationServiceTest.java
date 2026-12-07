/*
 * Janssen Project software is available under the MIT License (2008).
 * See http://opensource.org/licenses/MIT for full text.
 * Copyright (c) 2020, Janssen Project
 */

package io.jans.configapi.security.service;

import io.jans.as.model.common.IntrospectionResponse;
import io.jans.configapi.core.util.ProtectionScopeType;
import io.jans.configapi.util.AuthUtil;

import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.HttpHeaders;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import org.mockito.Mockito;
import org.slf4j.Logger;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class OpenIdAuthorizationServiceTest {

    private static final String STATS_READ = "https://jans.io/oauth/config/stats.readonly";
    private static final String JANS_STAT = "jans_stat";
    private static final String CLIENT_ID = "1800.test";

    private OpenIdAuthorizationService service;
    private AuthUtil authUtil;
    private OpenIdService openIdService;
    private ResourceInfo resourceInfo;

    @BeforeMethod
    public void setUp() throws Exception {
        authUtil = Mockito.mock(AuthUtil.class);
        openIdService = Mockito.mock(OpenIdService.class);
        resourceInfo = Mockito.mock(ResourceInfo.class);

        service = new OpenIdAuthorizationService();
        service.logger = Mockito.mock(Logger.class);
        service.authUtil = authUtil;
        service.openIdService = openIdService;

        Map<ProtectionScopeType, List<String>> scopes = new EnumMap<>(ProtectionScopeType.class);
        scopes.put(ProtectionScopeType.SCOPE, new ArrayList<>(List.of(STATS_READ, JANS_STAT)));
        when(authUtil.getRequestedScopes(resourceInfo)).thenReturn(scopes);
        when(authUtil.getAllScopeList(scopes)).thenReturn(new ArrayList<>(List.of(STATS_READ, JANS_STAT)));
        when(authUtil.findMissingScopes(eq(scopes), anyList())).thenReturn(new ArrayList<>(List.of(JANS_STAT)));
        when(authUtil.getAuthSpecificScopeRequired(resourceInfo)).thenReturn(new ArrayList<>(List.of(JANS_STAT)));
        when(authUtil.isEqualCollection(anyList(), anyList()))
                .thenAnswer(i -> new HashSet<>(i.<Collection<?>>getArgument(0))
                        .equals(new HashSet<>(i.<Collection<?>>getArgument(1))));
        when(authUtil.validateScope(anyList(), anyList()))
                .thenAnswer(i -> i.<List<String>>getArgument(0).containsAll(i.getArgument(1)));
        when(authUtil.getClientId()).thenReturn(CLIENT_ID);
        when(authUtil.getIssuer()).thenReturn("https://example.org");
        when(openIdService.requestAccessToken(eq(CLIENT_ID), anyList())).thenReturn("minted");
    }

    @Test
    public void remintRequestsOnlyAuthSpecificScope() throws Exception {
        introspectionReturns(List.of(JANS_STAT));

        String token = invokeValidateScope(List.of(STATS_READ));

        Assert.assertEquals(token, "Bearer minted");
        verify(openIdService).requestAccessToken(CLIENT_ID, List.of(JANS_STAT));
    }

    @Test
    public void remintWithoutAuthSpecificScopeIsRejected() throws Exception {
        introspectionReturns(List.of("openid"));

        try {
            invokeValidateScope(List.of(STATS_READ));
            Assert.fail("expected 401");
        } catch (WebApplicationException e) {
            Assert.assertEquals(e.getResponse().getStatus(), 401);
        }
    }

    private void introspectionReturns(List<String> scopes) throws Exception {
        IntrospectionResponse response = new IntrospectionResponse();
        response.setScope(scopes);
        when(openIdService.getIntrospectionResponse(anyString(), anyString(), any())).thenReturn(response);
    }

    private String invokeValidateScope(List<String> tokenScopes) throws Exception {
        Method m = OpenIdAuthorizationService.class.getDeclaredMethod("validateScope", String.class, List.class,
                ResourceInfo.class, String.class, HttpHeaders.class);
        m.setAccessible(true);
        try {
            return (String) m.invoke(service, "Bearer caller", tokenScopes, resourceInfo, "",
                    Mockito.mock(HttpHeaders.class));
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof WebApplicationException) {
                throw (WebApplicationException) e.getCause();
            }
            throw e;
        }
    }
}
