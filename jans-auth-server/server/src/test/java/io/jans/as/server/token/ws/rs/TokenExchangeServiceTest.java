package io.jans.as.server.token.ws.rs;

import io.jans.as.common.model.registration.Client;
import io.jans.as.common.model.session.SessionId;
import io.jans.as.common.service.AttributeService;
import io.jans.as.model.common.GrantType;
import io.jans.as.model.configuration.AppConfiguration;
import io.jans.as.model.error.ErrorResponseFactory;
import io.jans.as.model.jwt.Jwt;
import io.jans.as.model.jwt.JwtType;
import io.jans.as.model.trace.IdJagTraceData;
import io.jans.as.server.audit.ApplicationAuditLogger;
import io.jans.as.server.authorize.ws.rs.AuthzDetailsService;
import io.jans.as.server.model.audit.OAuth2AuditLog;
import io.jans.as.server.model.common.AccessToken;
import io.jans.as.server.model.common.AuthorizationGrantList;
import io.jans.as.server.model.common.ExecutionContext;
import io.jans.as.server.model.common.TokenExchangeGrant;
import io.jans.as.server.service.SessionIdService;
import io.jans.as.server.service.external.ExternalIdentityAssertionService;
import io.jans.as.server.service.external.ExternalTokenExchangeService;
import io.jans.as.server.service.external.ExternalUpdateTokenService;
import io.jans.as.server.service.trace.AuthTraceHooks;
import io.jans.model.custom.script.type.token.ScriptTokenExchangeControl;
import jakarta.servlet.http.HttpServletRequest;
import org.apache.commons.lang3.StringUtils;
import org.json.JSONObject;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.testng.MockitoTestNGListener;
import org.slf4j.Logger;
import org.testng.annotations.Listeners;
import org.testng.annotations.Test;

import java.util.function.Supplier;

import static io.jans.as.model.config.Constants.*;
import static io.jans.as.server.util.TestUtil.assertEmpty;
import static io.jans.as.server.util.TestUtil.assertNotEmpty;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.testng.Assert.*;

/**
 * @author Yuriy Z
 */
@Listeners(MockitoTestNGListener.class)
public class TokenExchangeServiceTest {

    @Mock
    private Logger log;

    @Mock
    private AppConfiguration appConfiguration;

    @Mock
    private SessionIdService sessionIdService;

    @Mock
    private TokenRestWebServiceValidator tokenRestWebServiceValidator;

    @Mock
    private AuthorizationGrantList authorizationGrantList;

    @Mock
    private ExternalUpdateTokenService externalUpdateTokenService;

    @Mock
    private TokenCreatorService tokenCreatorService;

    @Mock
    private AttributeService attributeService;

    @Mock
    private AuthzDetailsService authzDetailsService;

    @Mock
    private ExternalTokenExchangeService externalTokenExchangeService;

    @Mock
    private ApplicationAuditLogger applicationAuditLogger;

    @Mock
    private ErrorResponseFactory errorResponseFactory;

    @Mock
    private AuthTraceHooks traceHooks;

    @Mock
    private IdJagService idJagService;

    @Mock
    private ExternalIdentityAssertionService scripts;

    @Captor
    private ArgumentCaptor<Supplier<IdJagTraceData>> supplier;

    private static final String ISSUER = "https://op.example";

    private Jwt assertion() {
        Jwt jwt = new Jwt();
        jwt.getHeader().setType(JwtType.OAUTH_ID_JAG);
        jwt.getClaims().load(new JSONObject().put("iss", ISSUER).put("sub", "pairwise").put("client_id", "client")
                .put("jti", "grant").put("exp", 1900000000).put("auth_time", 1700000000));
        jwt.setEncodedSignature("c2ln");
        return jwt;
    }

    private JSONObject exchange(String type, String issuer, String compact, boolean accept, String returned) {
        ExecutionContext context = mock(ExecutionContext.class);
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(context.getHttpRequest()).thenReturn(request);
        when(request.getParameter("requested_token_type")).thenReturn(TOKEN_TYPE_ID_JAG);
        when(request.getParameter("subject_token_type")).thenReturn(type);
        when(request.getParameter("audience")).thenReturn(ISSUER);
        when(request.getParameter("subject_token")).thenReturn("subject");
        when(request.getParameter("resource")).thenReturn(null);
        when(request.getParameter("authorization_details")).thenReturn(null);
        Jwt upstream = new Jwt();
        upstream.getClaims().load(new JSONObject().put("iss", issuer).put("sub", "pairwise")
                .put("jti", "upstream").put("sid", "outside").put("auth_time", 1700000000));
        when(idJagService.validateSubjectToken("subject", type, context)).thenReturn(upstream);
        when(idJagService.issueWithIdentity(context, upstream, ISSUER, null, null, null))
                .thenReturn(new IdJagService.IssuedIdJag(compact, "grant", "client", null));
        when(idJagService.buildTokenExchangeResponse(compact)).thenCallRealMethod();
        when(scripts.externalModifyResponse(any(), eq(context))).thenAnswer(call -> {
            JSONObject response = call.getArgument(0);
            response.put("access_token", returned);
            return accept;
        });
        return tokenExchangeService.processTokenExchange(null, null, context);
    }

    @Test
    public void directExchangeToAccessTokenDoesNotStartAnExecution() {
        ExecutionContext context = new ExecutionContext();
        Client client = new Client();
        HttpServletRequest request = mock(HttpServletRequest.class);
        context.setClient(client);
        context.setHttpRequest(request);
        context.setAuditLog(mock(OAuth2AuditLog.class));
        when(request.getParameter("requested_token_type")).thenReturn(TOKEN_TYPE_ACCESS_TOKEN);
        when(externalTokenExchangeService.externalValidate(context))
                .thenReturn(ScriptTokenExchangeControl.ok().setSkipBuiltinValidation(true));
        TokenExchangeGrant grant = mock(TokenExchangeGrant.class);
        when(authorizationGrantList.createTokenExchangeGrant(any(), eq(client))).thenReturn(grant);
        AccessToken token = new AccessToken(300);
        when(grant.createAccessToken(context)).thenReturn(token);

        JSONObject response = tokenExchangeService.processTokenExchange("read", null, context);

        assertEquals(response.getString("issued_token_type"), TOKEN_TYPE_ACCESS_TOKEN);
        assertEquals(response.getString("access_token"), token.getCode());
        verifyNoInteractions(idJagService, traceHooks);
    }

    @Test
    public void idJagBindsExactSignedBytesAfterFallback() throws Exception {
        when(appConfiguration.isTraceEmitTokenExchangeBootstrap()).thenReturn(true);
        when(appConfiguration.getIssuer()).thenReturn(ISSUER);
        String compact = assertion().toString();
        assertEquals(exchange(SUBJECT_TOKEN_TYPE_ID_TOKEN, ISSUER, compact, false, "other").get("access_token"), compact);
        verify(traceHooks).onIdJagIssued(supplier.capture());
        IdJagTraceData data = supplier.getValue().get();
        assertEquals(data.getIdTokenIssuer(), ISSUER);
        assertEquals(data.getIssuer(), ISSUER);
        assertEquals(data.getJti(), "grant");
        assertEquals(data.getIdTokenJti(), "upstream");
        assertEquals(data.getSessionId(), "outside");
        assertEquals(data.getAuthenticationTime().getTime(), 1700000000000L);
        assertEquals(data.getExpirationTime().getTime(), 1900000000000L);
        byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(compact.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(data.getDigest(), "sha256:" + org.apache.commons.codec.binary.Hex.encodeHexString(digest));
    }

    @Test
    public void acceptsUnchangedResponseButSkipsUnsignedAssertion() {
        when(appConfiguration.isTraceEmitTokenExchangeBootstrap()).thenReturn(true);
        when(appConfiguration.getIssuer()).thenReturn(ISSUER);
        String compact = assertion().toString();
        exchange(SUBJECT_TOKEN_TYPE_ID_TOKEN, ISSUER, compact, true, compact);
        String unsigned = compact.substring(0, compact.lastIndexOf('.') + 1);
        exchange(SUBJECT_TOKEN_TYPE_ID_TOKEN, ISSUER, unsigned, true, unsigned);
        verify(traceHooks, times(2)).onIdJagIssued(supplier.capture());
        assertNotNull(supplier.getAllValues().get(0).get());
        assertNull(supplier.getAllValues().get(1).get());
    }

    @Test
    public void skipsIdJagWhenBootstrapIsOff() {
        String compact = assertion().toString();
        exchange(SUBJECT_TOKEN_TYPE_ID_TOKEN, ISSUER, compact, true, compact);
        verifyNoInteractions(traceHooks);
    }

    @Test
    public void skipsReplacedResponseAndRefreshSubject() {
        when(appConfiguration.isTraceEmitTokenExchangeBootstrap()).thenReturn(true);
        String compact = assertion().toString();
        assertEquals(exchange(SUBJECT_TOKEN_TYPE_ID_TOKEN, ISSUER, compact, true, "other").get("access_token"), "other");
        exchange(SUBJECT_TOKEN_TYPE_REFRESH_TOKEN, ISSUER, compact, true, compact);
        verifyNoInteractions(traceHooks);
    }

    @Test
    public void skipsExternalIssuerAndIdentityOverridesWithoutChangingResponse() {
        when(appConfiguration.isTraceEmitTokenExchangeBootstrap()).thenReturn(true);
        when(appConfiguration.getIssuer()).thenReturn(ISSUER);
        String original = assertion().toString();
        exchange(SUBJECT_TOKEN_TYPE_ID_TOKEN, "external", original, true, original);
        String[] fields = {"iss", "sub", "client_id", "local_user_inum", "sid", "jti", "auth_time"};
        for (String field : fields) {
            Jwt changed = assertion();
            changed.getClaims().setClaim(field, "different");
            String compact = changed.toString();
            assertEquals(exchange(SUBJECT_TOKEN_TYPE_ID_TOKEN, ISSUER, compact, true, compact).get("access_token"), compact);
        }
        verify(traceHooks, times(fields.length + 1)).onIdJagIssued(supplier.capture());
        supplier.getAllValues().forEach(value -> assertNull(value.get()));
    }

    @InjectMocks
    private TokenExchangeService tokenExchangeService;

    @Test
    public void createNewDeviceSecret_whenScopeIsNull_shouldNotGenerateDeviceSecretAndShouldNotThrowNPE() {
        SessionId sessionId = new SessionId();
        Client client = new Client();
        client.setGrantTypes(new GrantType[]{GrantType.AUTHORIZATION_CODE, GrantType.TOKEN_EXCHANGE});

        String deviceSecret = tokenExchangeService.createNewDeviceSecret("sessionDn", client, null);

        assertEmpty(deviceSecret);
        assertTrue(sessionId.getDeviceSecrets().isEmpty());
    }

    @Test
    public void createNewDeviceSecret_whenScopeDeviceSSOIsNotPresent_shouldNotGenerateDeviceSecret() {
        SessionId sessionId = new SessionId();
        Client client = new Client();
        client.setGrantTypes(new GrantType[]{GrantType.AUTHORIZATION_CODE, GrantType.TOKEN_EXCHANGE});

        final String deviceSecret = tokenExchangeService.createNewDeviceSecret("sessionDn", client, "openid");

        assertEmpty(deviceSecret);
        assertTrue(sessionId.getDeviceSecrets().isEmpty());
    }

    @Test
    public void createNewDeviceSecret_whenScopeOnlyContainsDeviceSSOSubstring_shouldNotGenerateDeviceSecret() {
        Client client = new Client();
        client.setGrantTypes(new GrantType[]{GrantType.AUTHORIZATION_CODE, GrantType.TOKEN_EXCHANGE});

        assertEmpty(tokenExchangeService.createNewDeviceSecret("sessionDn", client, "openid my_device_sso"));
        verifyNoInteractions(sessionIdService);
    }

    @Test
    public void createNewDeviceSecret_whenTokenExchangeGrantIsNotPresent_shouldNotGenerateDeviceSecret() {
        SessionId sessionId = new SessionId();
        Client client = new Client();
        client.setGrantTypes(new GrantType[]{GrantType.AUTHORIZATION_CODE});

        final String deviceSecret = tokenExchangeService.createNewDeviceSecret("sessionDn", client, "openid device_sso");

        assertEmpty(deviceSecret);
        assertTrue(sessionId.getDeviceSecrets().isEmpty());
    }

    @Test
    public void createNewDeviceSecret_whenAllConditionsMet_shouldGenerateDeviceSecret() {
        SessionId sessionId = new SessionId();
        Client client = new Client();
        client.setGrantTypes(new GrantType[]{GrantType.AUTHORIZATION_CODE, GrantType.TOKEN_EXCHANGE});

        when(sessionIdService.getSessionByDn("sessionDn")).thenReturn(sessionId);

        when(sessionIdService.updateSessionId(sessionId, false, true, true)).thenReturn(true);
        final String deviceSecret = tokenExchangeService.createNewDeviceSecret("sessionDn", client, "openid device_sso");

        assertNotEmpty(deviceSecret);
        assertTrue(sessionId.getDeviceSecrets().contains(deviceSecret));
    }

    @Test
    public void failedSessionUpdateDoesNotIssueDeviceSecret() {
        SessionId session = new SessionId();
        Client client = new Client();
        client.setGrantTypes(new GrantType[]{GrantType.TOKEN_EXCHANGE});
        when(sessionIdService.getSessionByDn("sessionDn")).thenReturn(session);
        assertNull(tokenExchangeService.createNewDeviceSecret("sessionDn", client, "device_sso"));
        assertTrue(session.getDeviceSecrets().isEmpty());
        session.getDeviceSecrets().add("previous");
        assertNull(tokenExchangeService.rotateDeviceSecret(session, "previous", true));
        assertEquals(session.getDeviceSecrets().size(), 1);
        assertTrue(session.getDeviceSecrets().contains("previous"));
    }

    @Test
    public void rotateDeviceSecret_whenRotationIsDisabled_shouldNotRotateDeviceSecret() {
        when(appConfiguration.getRotateDeviceSecret()).thenReturn(false);

        SessionId sessionId = new SessionId();
        sessionId.getDeviceSecrets().add("a");

        final String newDeviceSecret = tokenExchangeService.rotateDeviceSecret(sessionId, "a");
        assertNull(newDeviceSecret);
        assertTrue(sessionId.getDeviceSecrets().contains("a"));
        assertEquals(sessionId.getDeviceSecrets().size(), 1);
    }

    @Test
    public void rotateDeviceSecret_whenRotationIsEnabled_shouldRotateDeviceSecret() {
        when(appConfiguration.getRotateDeviceSecret()).thenReturn(true);

        SessionId sessionId = new SessionId();
        sessionId.getDeviceSecrets().add("a");

        when(sessionIdService.updateSessionId(sessionId, false, true, true)).thenReturn(true);
        final String newDeviceSecret = tokenExchangeService.rotateDeviceSecret(sessionId, "a");
        assertTrue(StringUtils.isNotBlank(newDeviceSecret) && !"a".equals(sessionId.getDeviceSecrets().get(0)));
        assertFalse(sessionId.getDeviceSecrets().contains("a"));
        assertEquals(sessionId.getDeviceSecrets().size(), 1);
    }
}
