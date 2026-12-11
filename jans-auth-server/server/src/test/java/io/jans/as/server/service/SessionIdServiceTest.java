package io.jans.as.server.service;

import com.google.common.collect.Lists;
import com.google.common.collect.Sets;
import io.jans.as.common.model.session.SessionId;
import io.jans.as.common.service.common.UserService;
import io.jans.as.model.config.StaticConfiguration;
import io.jans.as.model.configuration.AppConfiguration;
import io.jans.as.model.util.JwtUtil;
import io.jans.as.server.audit.ApplicationAuditLogger;
import io.jans.as.server.security.Identity;
import io.jans.as.server.service.external.ExternalApplicationSessionService;
import io.jans.as.server.service.external.ExternalAuthenticationService;
import io.jans.as.server.service.stat.StatService;
import io.jans.orm.PersistenceEntryManager;
import io.jans.service.CacheService;
import io.jans.service.LocalCacheService;
import io.jans.util.security.SecurityProviderUtility;
import jakarta.faces.context.ExternalContext;
import jakarta.faces.context.FacesContext;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.testng.MockitoTestNGListener;
import org.slf4j.Logger;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Listeners;
import org.testng.annotations.Test;

import java.util.HashMap;
import java.util.Map;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNotEquals;
import static org.testng.Assert.assertTrue;
import static org.testng.AssertJUnit.assertFalse;

/**
 * @author Yuriy Z
 */
@Listeners(MockitoTestNGListener.class)
public class SessionIdServiceTest {

    private static final String OPBS = "11111111-2222-3333-4444-555555555555";
    private static final String SALT = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee";

    private static final String CLIENT_A = "client-a";
    private static final String REDIRECT_A = "https://rp-a.example.org/cb";
    private static final String ORIGIN_A = "https://rp-a.example.org";

    private static final String CLIENT_B = "client-b";
    private static final String REDIRECT_B = "https://rp-b.example.org:8443/cb";
    private static final String ORIGIN_B = "https://rp-b.example.org:8443";

    @InjectMocks
    private SessionIdService sessionIdService;

    @Mock
    private Logger log;

    @Mock
    private ExternalAuthenticationService externalAuthenticationService;

    @Mock
    private ExternalApplicationSessionService externalApplicationSessionService;

    @Mock
    private ApplicationAuditLogger applicationAuditLogger;

    @Mock
    private AppConfiguration appConfiguration;

    @Mock
    private FacesContext facesContext;

    @Mock
    private ExternalContext externalContext;

    @Mock
    private RequestParameterService requestParameterService;

    @Mock
    private UserService userService;

    @Mock
    private PersistenceEntryManager persistenceEntryManager;

    @Mock
    private StaticConfiguration staticConfiguration;

    @Mock
    private CookieService cookieService;

    @Mock
    private Identity identity;

    @Mock
    private LocalCacheService localCacheService;

    @Mock
    private CacheService cacheService;

    @Mock
    private StatService statService;

    @Mock
    private AttributeService attributeService;

    @BeforeClass
    public void installProvider() {
        SecurityProviderUtility.installBCProvider();
    }

    @Test
    public void isAgamaInSessionAndRequest_forAgama_shouldReturnTrue() {
        assertTrue(SessionIdService.isAgamaInSessionAndRequest("agama", Lists.newArrayList("agama_io.jans.agamaLab.main")));
        assertTrue(SessionIdService.isAgamaInSessionAndRequest("agama", Lists.newArrayList("agama")));
    }

    @Test
    public void isAgamaInSessionAndRequest_forBasic_shouldReturnFalse() {
        assertFalse(SessionIdService.isAgamaInSessionAndRequest("agama", Lists.newArrayList("basic")));
        assertFalse(SessionIdService.isAgamaInSessionAndRequest("basic", Lists.newArrayList("agama_io.jans.agamaLab.main")));
    }

    @Test
    public void hasAllScopes_whenSessionIsNull_shouldReturnFalse() {
        assertFalse(sessionIdService.hasAllScopes((SessionId) null, null));
    }

    @Test
    public void hasAllScopes_whenSessionHasNoScopeAttribute_shouldReturnFalse() {
        assertFalse(sessionIdService.hasAllScopes(new SessionId(), null));
    }

    @Test
    public void hasAllScopes_whenSessionHasNotAllScopes_shouldReturnFalse() {
        final SessionId sessionId = new SessionId();
        sessionId.getSessionAttributes().put("scope", "openid profile");

        assertFalse(sessionIdService.hasAllScopes(sessionId, Sets.newHashSet("email")));
        assertFalse(sessionIdService.hasAllScopes(sessionId, Sets.newHashSet("test")));
        assertFalse(sessionIdService.hasAllScopes(sessionId, Sets.newHashSet("file")));
    }

    @Test
    public void hasAllScopes_whenSessionHasAllScopes_shouldReturnTrue() {
        final SessionId sessionId = new SessionId();
        sessionId.getSessionAttributes().put("scope", "openid profile");

        assertTrue(sessionIdService.hasAllScopes(sessionId, Sets.newHashSet("openid", "profile")));
        assertTrue(sessionIdService.hasAllScopes(sessionId, Sets.newHashSet("profile")));
        assertTrue(sessionIdService.hasAllScopes(sessionId, Sets.newHashSet("openid")));
    }

    @Test
    public void computeSessionState_forClientThatCreatedSession_shouldReturnStoredSessionState() throws Exception {
        final SessionId session = sessionCreatedFor(CLIENT_A, REDIRECT_A, ORIGIN_A);

        assertEquals(sessionIdService.computeSessionState(session, CLIENT_A, REDIRECT_A), session.getSessionState());
    }

    @Test
    public void computeSessionState_forClientThatCreatedSessionWithOtherPath_shouldReturnStoredSessionState() throws Exception {
        final SessionId session = sessionCreatedFor(CLIENT_A, REDIRECT_A, ORIGIN_A);

        assertEquals(sessionIdService.computeSessionState(session, CLIENT_A, ORIGIN_A + "/other"), session.getSessionState());
    }

    @Test
    public void computeSessionState_forOtherClient_shouldReturnSessionStateOfThatClient() throws Exception {
        final SessionId session = sessionCreatedFor(CLIENT_A, REDIRECT_A, ORIGIN_A);

        final String sessionState = sessionIdService.computeSessionState(session, CLIENT_B, REDIRECT_B);

        assertNotEquals(sessionState, session.getSessionState());
        assertValidFor(sessionState, CLIENT_B, ORIGIN_B);
    }

    @Test
    public void computeSessionState_whenSessionAttributesOverwrittenByOtherClient_shouldNotReturnStoredSessionState() throws Exception {
        final SessionId session = sessionCreatedFor(CLIENT_A, REDIRECT_A, ORIGIN_A);
        session.getSessionAttributes().put("client_id", CLIENT_B);
        session.getSessionAttributes().put("redirect_uri", REDIRECT_B);

        final String sessionStateB = sessionIdService.computeSessionState(session, CLIENT_B, REDIRECT_B);
        assertNotEquals(sessionStateB, session.getSessionState());
        assertValidFor(sessionStateB, CLIENT_B, ORIGIN_B);

        assertEquals(sessionIdService.computeSessionState(session, CLIENT_A, REDIRECT_A), session.getSessionState());
    }

    @Test
    public void computeSessionState_whenStoredSessionStateIsBlank_shouldReturnFreshSessionState() throws Exception {
        final SessionId session = sessionCreatedFor(CLIENT_A, REDIRECT_A, ORIGIN_A);
        session.setSessionState(null);

        assertValidFor(sessionIdService.computeSessionState(session, CLIENT_A, REDIRECT_A), CLIENT_A, ORIGIN_A);
    }

    @Test
    public void computeSessionState_whenStoredSessionStateHasNoSalt_shouldReturnFreshSessionState() throws Exception {
        final SessionId session = sessionCreatedFor(CLIENT_A, REDIRECT_A, ORIGIN_A);
        session.setSessionState("malformed");

        final String sessionState = sessionIdService.computeSessionState(session, CLIENT_A, REDIRECT_A);

        assertNotEquals(sessionState, "malformed");
        assertValidFor(sessionState, CLIENT_A, ORIGIN_A);
    }

    private static SessionId sessionCreatedFor(String clientId, String redirectUri, String origin) throws Exception {
        final Map<String, String> attributes = new HashMap<>();
        attributes.put("client_id", clientId);
        attributes.put("redirect_uri", redirectUri);
        attributes.put(SessionId.OP_BROWSER_STATE, OPBS);

        final SessionId session = new SessionId();
        session.setSessionAttributes(attributes);
        session.setSessionState(hash(clientId, origin, SALT) + "." + SALT);
        return session;
    }

    private static void assertValidFor(String sessionState, String clientId, String origin) throws Exception {
        assertTrue(sessionState.contains("."), "session_state must contain salt: " + sessionState);
        final String salt = sessionState.substring(sessionState.lastIndexOf('.') + 1);
        assertEquals(sessionState, hash(clientId, origin, salt) + "." + salt);
    }

    private static String hash(String clientId, String origin, String salt) throws Exception {
        return JwtUtil.bytesToHex(JwtUtil.getMessageDigestSHA256(clientId + " " + origin + " " + OPBS + " " + salt));
    }
}
