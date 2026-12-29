package io.jans.as.server.authorize.ws.rs;

import com.google.common.collect.Lists;
import com.google.common.collect.Sets;
import io.jans.as.common.model.common.User;
import io.jans.as.common.model.registration.Client;
import io.jans.as.common.model.session.SessionId;
import io.jans.as.common.model.session.SessionIdState;
import io.jans.as.common.util.RedirectUri;
import io.jans.as.model.common.Prompt;
import io.jans.as.model.common.ResponseType;
import io.jans.as.model.common.ScopeConstants;
import io.jans.as.model.config.Constants;
import io.jans.as.model.configuration.AppConfiguration;
import io.jans.as.model.error.ErrorResponseFactory;
import io.jans.as.model.jwt.JwtClaimName;
import io.jans.as.server.audit.ApplicationAuditLogger;
import io.jans.as.server.ciba.CIBAPingCallbackService;
import io.jans.as.server.ciba.CIBAPushTokenDeliveryService;
import io.jans.as.server.model.authorize.ScopeChecker;
import io.jans.as.server.model.common.AuthorizationGrantList;
import io.jans.as.server.model.common.ExecutionContext;
import io.jans.as.server.model.config.ConfigurationFactory;
import io.jans.as.server.security.Identity;
import io.jans.as.server.service.*;
import io.jans.as.server.service.ciba.CibaRequestService;
import io.jans.as.server.service.external.ExternalCreateUserService;
import io.jans.as.server.service.external.ExternalPostAuthnService;
import io.jans.as.server.service.external.ExternalResourceOwnerPasswordCredentialsService;
import io.jans.as.server.service.external.ExternalUpdateTokenService;
import io.jans.as.server.service.external.context.ExternalResourceOwnerPasswordCredentialsContext;
import io.jans.model.custom.script.conf.CustomScriptConfiguration;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.HttpMethod;
import org.jboss.resteasy.spi.NoLogWebApplicationException;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.testng.MockitoTestNGListener;
import org.slf4j.Logger;
import org.testng.annotations.Listeners;
import org.testng.annotations.Test;

import io.jans.as.model.authorize.AuthorizeResponseParam;
import io.jans.as.model.common.ResponseMode;

import java.lang.reflect.Method;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.testng.Assert.*;

/**
 * @author Yuriy Z
 */
@Listeners(MockitoTestNGListener.class)
public class AuthorizeRestWebServiceImplTest {

    @InjectMocks
    private AuthorizeRestWebServiceImpl authorizeRestWebService;

    @Mock
    private Logger log;

    @Mock
    private ApplicationAuditLogger applicationAuditLogger;

    @Mock
    private ErrorResponseFactory errorResponseFactory;

    @Mock
    private AcrService acrService;

    @Mock
    private AuthorizationGrantList authorizationGrantList;

    @Mock
    private ClientService clientService;

    @Mock
    private UserService userService;

    @Mock
    private Identity identity;

    @Mock
    private AuthenticationFilterService authenticationFilterService;

    @Mock
    private SessionIdService sessionIdService;

    @Mock
    private CookieService cookieService;

    @Mock
    private ScopeChecker scopeChecker;

    @Mock
    private ClientAuthorizationsService clientAuthorizationsService;

    @Mock
    private RequestParameterService requestParameterService;

    @Mock
    private AppConfiguration appConfiguration;

    @Mock
    private ConfigurationFactory configurationFactory;

    @Mock
    private AuthorizeRestWebServiceValidator authorizeRestWebServiceValidator;

    @Mock
    private CIBAPushTokenDeliveryService cibaPushTokenDeliveryService;

    @Mock
    private CIBAPingCallbackService cibaPingCallbackService;

    @Mock
    private ExternalPostAuthnService externalPostAuthnService;

    @Mock
    private ExternalResourceOwnerPasswordCredentialsService externalResourceOwnerPasswordCredentialsService;

    @Mock
    private AuthenticationService authenticationService;

    @Mock
    private CibaRequestService cibaRequestService;

    @Mock
    private DeviceAuthorizationService deviceAuthorizationService;

    @Mock
    private AttributeService attributeService;

    @Mock
    private ExternalUpdateTokenService externalUpdateTokenService;

    @Mock
    private AuthzRequestService authzRequestService;

    @Mock
    private HttpServletRequest servletRequest;

    @Mock
    private ExternalCreateUserService externalCreateUserService;

    @Test
    public void isSessionAuthnTimeOldForPromptLogin_whenSessionAuthnTimeIsNull_shouldReturnFalse() {
        SessionId sessionId = new SessionId();
        sessionId.setAuthenticationTime(null);

        when(appConfiguration.getSkipSessionAuthnTimeCheckDuringPromptLogin()).thenReturn(false);

        assertFalse(authorizeRestWebService.isSessionAuthnTimeOldForPromptLogin(sessionId));
    }

    @Test
    public void isSessionAuthnTimeOldForPromptLogin_whenSkipCheckIsTrueAndSessionAuthnTimeIsOld_shouldReturnFalse() {
        SessionId sessionId = new SessionId();
        sessionId.setAuthenticationTime(new Date(0));

        when(appConfiguration.getSkipSessionAuthnTimeCheckDuringPromptLogin()).thenReturn(true);

        assertFalse(authorizeRestWebService.isSessionAuthnTimeOldForPromptLogin(sessionId));
    }

    @Test
    public void isSessionAuthnTimeOldForPromptLogin_whenSkipCheckIsFalseAndSessionAuthnTimeIsOld_shouldReturnTrue() {
        SessionId sessionId = new SessionId();
        sessionId.setAuthenticationTime(new Date(0));

        when(appConfiguration.getSkipSessionAuthnTimeCheckDuringPromptLogin()).thenReturn(false);

        assertTrue(authorizeRestWebService.isSessionAuthnTimeOldForPromptLogin(sessionId));
    }

    @Test
    public void isSessionAuthnTimeOldForPromptLogin_whenSessionAuthnTimeIsValid_shouldReturnFalse() {
        SessionId sessionId = new SessionId();
        sessionId.setAuthenticationTime(new Date(new Date().getTime() - 10));

        when(appConfiguration.getSkipSessionAuthnTimeCheckDuringPromptLogin()).thenReturn(false);
        when(appConfiguration.getSessionAuthnTimeCheckDuringPromptLoginThresholdMs()).thenReturn(500);

        assertFalse(authorizeRestWebService.isSessionAuthnTimeOldForPromptLogin(sessionId));
    }

    @Test
    public void checkPromptCreate_whenDisabledPromptCreate_shouldNotThrowException() {
        AuthzRequest authzRequest = new AuthzRequest();
        authzRequest.setSessionId("some_id");
        authzRequest.addPrompt(Prompt.CREATE);

        when(appConfiguration.getDisablePromptCreate()).thenReturn(true);

        authorizeRestWebService.checkPromptCreate(authzRequest);
        assertEquals(authzRequest.getSessionId(), "some_id");
    }

    @Test(expectedExceptions = NoLogWebApplicationException.class)
    public void checkPromptCreate_whenEnabledPromptCreate_shouldNotThrowException() {
        AuthzRequest authzRequest = new AuthzRequest();
        authzRequest.setSessionId("some_id");
        authzRequest.addPrompt(Prompt.CREATE);

        final RedirectUri redirectUri = mock(RedirectUri.class);
        when(redirectUri.toString()).thenReturn("http://rp.com");

        authzRequest.setRedirectUriResponse(new RedirectUriResponse(redirectUri, "", mock(HttpServletRequest.class), mock(ErrorResponseFactory.class)));

        when(identity.getSessionId()).thenReturn(new SessionId());
        when(appConfiguration.getDisablePromptCreate()).thenReturn(false);
        when(appConfiguration.getIssuer()).thenReturn("http://as.com");
        when(servletRequest.getContextPath()).thenReturn("/path");

        authorizeRestWebService.checkPromptCreate(authzRequest);
    }

    @Test
    public void checkPromptLogin_whenDisablePromptLoginIsTrue_shouldNotClearSession() {
        AuthzRequest authzRequest = new AuthzRequest();
        authzRequest.setSessionId("some_id");
        authzRequest.addPrompt(Prompt.LOGIN);

        when(appConfiguration.getDisablePromptLogin()).thenReturn(true);

        authorizeRestWebService.checkPromptLogin(authzRequest);
        assertEquals(authzRequest.getSessionId(), "some_id");
    }

    @Test
    public void checkPromptLogin_whenDisablePromptLoginIsFalse_shouldClearSession() {
        AuthzRequest authzRequest = new AuthzRequest();
        authzRequest.setSessionId("some_id");
        authzRequest.addPrompt(Prompt.LOGIN);

        final RedirectUri redirectUri = mock(RedirectUri.class);
        when(redirectUri.toString()).thenReturn("http://rp.com");

        authzRequest.setRedirectUriResponse(new RedirectUriResponse(redirectUri, "", mock(HttpServletRequest.class), mock(ErrorResponseFactory.class)));

        SessionId active = new SessionId();
        active.setId("rotated");
        active.setState(SessionIdState.AUTHENTICATED);
        when(identity.getSessionId()).thenReturn(active);
        when(sessionIdService.getSessionId("rotated")).thenReturn(active);
        when(sessionIdService.updateSessionId(active)).thenReturn(true);
        when(appConfiguration.getDisablePromptLogin()).thenReturn(false);
        when(appConfiguration.getIssuer()).thenReturn("http://as.com");
        when(servletRequest.getContextPath()).thenReturn("/path");

        org.testng.Assert.expectThrows(NoLogWebApplicationException.class,
                () -> authorizeRestWebService.checkPromptLogin(authzRequest));
        verify(sessionIdService).updateSessionId(active);
        verify(sessionIdService, never()).getSessionId("some_id");
        assertNull(authzRequest.getSessionId());
    }

    @Test
    public void checkOfflineAccessScopes_whenOfflineAccessIsPresentAndConsentNot_shouldRemoveOfflineAccess() {
        final Set<String> scopes = Sets.newHashSet(ScopeConstants.OFFLINE_ACCESS);
        authorizeRestWebService.checkOfflineAccessScopes(Lists.newArrayList(ResponseType.CODE), Lists.newArrayList(), new Client(), scopes);
        assertTrue(scopes.isEmpty());
    }

    @Test
    public void checkOfflineAccessScopes_whenOfflineAccessIsPresentAndConsentNotButAllowedByClient_shouldNotRemoveOfflineAccess() {
        final Set<String> scopes = Sets.newHashSet(ScopeConstants.OFFLINE_ACCESS);
        final Client client = new Client();
        client.getAttributes().setAllowOfflineAccessWithoutConsent(true);

        authorizeRestWebService.checkOfflineAccessScopes(Lists.newArrayList(ResponseType.CODE), Lists.newArrayList(), client, scopes);
        assertEquals(scopes.iterator().next(), ScopeConstants.OFFLINE_ACCESS);
    }

    @Test
    public void checkOfflineAccessScopes_whenOfflineAccessIsPresentAndResponseTypeCodeAbsent_shouldRemoveOfflineAccess() {
        final Set<String> scopes = Sets.newHashSet(ScopeConstants.OFFLINE_ACCESS);

        authorizeRestWebService.checkOfflineAccessScopes(Lists.newArrayList(ResponseType.TOKEN), Lists.newArrayList(), new Client(), scopes);
        assertTrue(scopes.isEmpty());
    }

    @Test
    public void checkOfflineAccessScopes_whenOfflineAccessIsPresentAndResponseTypeCodeAbsent_shouldRemoveOfflineAccessOnly() {
        final Set<String> scopes = Sets.newHashSet("openid", ScopeConstants.OFFLINE_ACCESS);

        authorizeRestWebService.checkOfflineAccessScopes(Lists.newArrayList(ResponseType.TOKEN), Lists.newArrayList(), new Client(), scopes);
        assertEquals(scopes.iterator().next(), "openid");
    }

    @Test
    public void addResponseParameterIss_whenIssParameterSupportedAndNonJarmMode_shouldAddIss() throws Exception {
        when(appConfiguration.getAuthorizationResponseIssParameterSupported()).thenReturn(true);
        when(appConfiguration.getIssuer()).thenReturn("https://issuer.example.com");

        RedirectUri redirectUri = mock(RedirectUri.class);
        invokeAddResponseParameterIss(redirectUri, ResponseMode.QUERY);

        verify(redirectUri).addResponseParameter(AuthorizeResponseParam.ISS, "https://issuer.example.com");
    }

    @Test
    public void addResponseParameterIss_whenJarmResponseMode_shouldOmitIss() throws Exception {
        when(appConfiguration.getAuthorizationResponseIssParameterSupported()).thenReturn(true);

        RedirectUri redirectUri = mock(RedirectUri.class);
        invokeAddResponseParameterIss(redirectUri, ResponseMode.JWT);

        verify(redirectUri, never()).addResponseParameter(eq(AuthorizeResponseParam.ISS), any());
    }

    @Test
    public void addResponseParameterIss_whenIssParameterNotSupported_shouldOmitIss() throws Exception {
        when(appConfiguration.getAuthorizationResponseIssParameterSupported()).thenReturn(false);

        RedirectUri redirectUri = mock(RedirectUri.class);
        invokeAddResponseParameterIss(redirectUri, ResponseMode.QUERY);

        verify(redirectUri, never()).addResponseParameter(eq(AuthorizeResponseParam.ISS), any());
    }

    @Test
    public void validatePkceIfNeeded_whenDeviceUserCodePresent_shouldSkipPkceValidation() {
        AuthzRequest authzRequest = new AuthzRequest();
        Client client = new Client();

        authorizeRestWebService.validatePkceIfNeeded(authzRequest, client, "KPST-JWGW");

        verify(authorizeRestWebServiceValidator, never()).validatePkce(any(), any(), any(), any());
    }

    @Test
    public void validatePkceIfNeeded_whenNoDeviceUserCode_shouldValidatePkce() {
        AuthzRequest authzRequest = new AuthzRequest();
        authzRequest.setCodeChallenge("challenge");
        authzRequest.setCodeChallengeMethod("S256");
        Client client = new Client();

        authorizeRestWebService.validatePkceIfNeeded(authzRequest, client, null);

        verify(authorizeRestWebServiceValidator).validatePkce("challenge", "S256", authzRequest.getRedirectUriResponse(), client);
    }

    @Test
    public void ifUserIsNull_whenPromptNoneFilterSucceeds_resolvesAcrBeforeSessionCreation() throws Exception {
        String userDn = "uid=alice,ou=people";
        AuthzRequest authzRequest = new AuthzRequest();
        authzRequest.setPrompt("none");
        authzRequest.setHttpRequest(servletRequest);
        authzRequest.setHttpMethod(HttpMethod.POST);
        when(servletRequest.getParameterMap()).thenReturn(Map.of("client_id", new String[]{"client"}));
        when(authenticationFilterService.isEnabled()).thenReturn(true);
        Map<String, String> requestAttributes = Map.of("client_id", "client");
        when(authenticationFilterService.processAuthenticationFilters(requestAttributes)).thenReturn(userDn);
        when(requestParameterService.getAllowedParameters(requestAttributes)).thenReturn(new HashMap<>(requestAttributes));
        SessionId session = new SessionId();
        session.setUserDn(userDn);
        Map<String, String> sessionAttributes = Map.of("client_id", "client", Constants.PROMPT, "none",
                JwtClaimName.AUTHENTICATION_CONTEXT_CLASS_REFERENCE, AuthenticationFilterService.ACR);
        when(sessionIdService.generateAuthenticatedSessionId(servletRequest, userDn, sessionAttributes)).thenReturn(session);
        when(userService.getUserByDnSilently(userDn)).thenReturn(new User());

        Method method = AuthorizeRestWebServiceImpl.class.getDeclaredMethod("ifUserIsNull", AuthzRequest.class);
        method.setAccessible(true);
        method.invoke(authorizeRestWebService, authzRequest);

        verify(cookieService).createSessionIdCookie(session, servletRequest, null, false);
    }

    @Test
    public void executeRopcIfRequired_whenScriptReusesSessionUser_returnsNoNewAuthentication() throws Exception {
        when(appConfiguration.getForceRopcInAuthorizationEndpoint()).thenReturn(true);
        when(externalResourceOwnerPasswordCredentialsService.isEnabled()).thenReturn(true);
        when(externalResourceOwnerPasswordCredentialsService.executeExternalAuthenticate(any())).thenReturn(true);

        assertNull(executeRopcIfRequired(new User()));
        verify(authenticationService, never()).incUserAuthenticationMetricIfNotReported(true);
    }

    @Test
    public void executeRopcIfRequired_whenScriptSetsSessionUser_returnsNewAuthentication() throws Exception {
        User user = new User();
        CustomScriptConfiguration authenticationScript = mock(CustomScriptConfiguration.class);
        when(appConfiguration.getForceRopcInAuthorizationEndpoint()).thenReturn(true);
        when(externalResourceOwnerPasswordCredentialsService.isEnabled()).thenReturn(true);
        when(externalResourceOwnerPasswordCredentialsService.executeExternalAuthenticate(any())).thenAnswer(invocation -> {
            ExternalResourceOwnerPasswordCredentialsContext context = invocation.getArgument(0);
            context.setScript(authenticationScript);
            context.setUser(user);
            return true;
        });

        ExternalResourceOwnerPasswordCredentialsContext result = executeRopcIfRequired(user);

        assertSame(result.getUser(), user);
        assertSame(result.getAuthenticationScript(), authenticationScript);
    }

    private ExternalResourceOwnerPasswordCredentialsContext executeRopcIfRequired(User user) throws Exception {
        Method method = AuthorizeRestWebServiceImpl.class.getDeclaredMethod(
                "executeRopcIfRequired", User.class, ExecutionContext.class);
        method.setAccessible(true);
        return (ExternalResourceOwnerPasswordCredentialsContext) method.invoke(authorizeRestWebService, user,
                new ExecutionContext());
    }

    @Test
    public void unauthenticateCurrentSession_usesRotatedIdInsteadOfRequestId() {
        AuthzRequest authzRequest = new AuthzRequest();
        authzRequest.setHttpRequest(servletRequest);
        authzRequest.setSessionId("old");
        SessionId active = new SessionId();
        active.setId("rotated");
        active.setState(SessionIdState.AUTHENTICATED);
        active.setUserDn("uid=alice,ou=people");
        active.setAuthenticationTime(new Date());
        when(sessionIdService.getSessionId("rotated")).thenReturn(active);
        when(sessionIdService.updateSessionId(active)).thenReturn(true);

        authorizeRestWebService.unauthenticateCurrentSession(authzRequest, active);

        assertEquals(active.getState(), SessionIdState.UNAUTHENTICATED);
        assertNull(active.getAuthenticationTime());
        assertNull(authzRequest.getSessionId());
        verify(sessionIdService).updateSessionId(active);
        verify(sessionIdService, never()).getSessionId("old");
    }

    @Test
    public void clearConsumedDeviceCode_clearsActiveSessionWhenOldCookieNoLongerResolves() {
        SessionId rotated = new SessionId();
        rotated.setId("rotated");

        authorizeRestWebService.clearConsumedDeviceCode(servletRequest, rotated, "device-code");

        verify(deviceAuthorizationService).removeUserCodeFromSession(rotated, "device-code");
    }

    @Test
    public void clearConsumedDeviceCode_clearsBothSessionsAfterAccountSwitch() {
        SessionId original = new SessionId();
        original.setId("original");
        SessionId active = new SessionId();
        active.setId("active");
        when(sessionIdService.getSessionId(servletRequest)).thenReturn(original);

        authorizeRestWebService.clearConsumedDeviceCode(servletRequest, active, "device-code");

        verify(deviceAuthorizationService).removeUserCodeFromSession(active, "device-code");
        verify(deviceAuthorizationService).removeUserCodeFromSession(original, "device-code");
    }

    private void invokeAddResponseParameterIss(RedirectUri redirectUri, ResponseMode responseMode) throws Exception {
        Method method = AuthorizeRestWebServiceImpl.class.getDeclaredMethod(
                "addResponseParameterIss", RedirectUri.class, ResponseMode.class);
        method.setAccessible(true);
        method.invoke(authorizeRestWebService, redirectUri, responseMode);
    }
}
