package io.jans.as.server.token.ws.rs;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.jans.as.common.model.common.User;
import io.jans.as.common.model.registration.Client;
import io.jans.as.model.configuration.AppConfiguration;
import io.jans.as.model.crypto.AbstractCryptoProvider;
import io.jans.as.model.crypto.AuthCryptoProvider;
import io.jans.as.model.crypto.signature.SignatureAlgorithm;
import io.jans.as.model.error.ErrorResponseFactory;
import io.jans.as.model.jwt.Jwt;
import io.jans.as.model.jwt.JwtClaims;
import io.jans.as.model.jwt.JwtType;
import io.jans.as.model.trace.AuthTraceService;
import io.jans.as.model.trace.ExecutionStartedTraceData;
import io.jans.as.server.audit.ApplicationAuditLogger;
import io.jans.as.server.auth.DpopService;
import io.jans.as.server.authorize.ws.rs.AuthzDetailsService;
import io.jans.as.server.introspection.ws.rs.IntrospectionWebService;
import io.jans.as.server.model.audit.OAuth2AuditLog;
import io.jans.as.server.model.authorize.ScopeChecker;
import io.jans.as.server.model.common.AccessToken;
import io.jans.as.server.model.common.AuthorizationGrantList;
import io.jans.as.server.model.common.ExecutionContext;
import io.jans.as.server.model.common.JwtBearerGrant;
import io.jans.as.server.model.common.RefreshToken;
import io.jans.as.server.model.config.ConfigurationFactory;
import io.jans.as.server.security.Identity;
import io.jans.as.server.service.ClientService;
import io.jans.as.server.service.GrantService;
import io.jans.as.server.service.IntrospectionService;
import io.jans.as.server.service.MetricService;
import io.jans.as.server.service.SectorIdentifierService;
import io.jans.as.server.service.SessionIdService;
import io.jans.as.server.service.UserService;
import io.jans.as.server.service.external.ExternalIntrospectionService;
import io.jans.as.server.service.external.ExternalUpdateTokenService;
import io.jans.as.server.service.external.context.ExternalUpdateTokenContext;
import io.jans.as.server.service.stat.StatService;
import io.jans.as.server.service.token.StatusListIndexService;
import io.jans.as.server.service.token.StatusListService;
import io.jans.as.server.service.token.TokenService;
import io.jans.as.server.service.trace.AuthTraceHooks;
import io.jans.as.server.service.trace.IdJagAccessTokenTrace;
import io.jans.as.server.util.TokenHashUtil;
import io.jans.as.trace.AuthTraceServiceImpl;
import io.jans.as.trace.AuthTraceServiceImpl.BootstrapSkip;
import io.jans.as.trace.ExecutionPreparation;
import io.jans.as.trace.TraceBindingStore;
import io.jans.as.trace.producer.TraceEmitter;
import io.jans.model.token.TokenAttributes;
import io.jans.model.token.TokenEntity;
import io.jans.service.CacheService;
import io.jans.service.cdi.util.CdiUtil;
import jakarta.enterprise.inject.Instance;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.SecurityContext;
import org.json.JSONException;
import org.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.Logger;

import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@TestInstance(TestInstance.Lifecycle.PER_METHOD)
class IdJagAccessTokenTraceTest {

    private static final String OP = "https://op.example";
    private static final String SECRET = "access-token-test-signing-secret";
    private static final String ASSERTION = "eyJhbGciOiJSUzI1NiJ9.eyJpc3MiOiJodHRwczovL29wLmV4YW1wbGUiLCJqdGkiOiJqIn0.AA";
    private static final Map<String, String> PAIR = Map.of("trace_execution_id", "execution", "execution_authority", OP);

    @Mock Logger log;
    @Mock IdJagValidatorService validator;
    @Mock UserService directory;
    @Mock IdJagIssuerJwksService issuerJwks;
    @Mock CacheService replayCache;
    @InjectMocks IdJagValidatorService realValidator;
    @Mock TraceBindingStore bindings;
    @Mock TraceEmitter emitter;
    @Spy ExecutionPreparation preparation;
    @InjectMocks AuthTraceServiceImpl trace;
    @Mock AuthorizationGrantList grants;
    @Mock AuthzDetailsService details;
    @Mock Instance<AuthTraceService> producers;
    @Mock AuthTraceService producer;
    @Mock AuthTraceHooks hooks;
    @InjectMocks AuthTraceHooks realHooks;
    @Mock AppConfiguration configuration;
    @Mock ConfigurationFactory factory;
    @Mock TokenCreatorService tokens;
    @Mock ClientService clients;
    @Mock GrantService persistence;
    @Mock ExternalUpdateTokenService scripts;
    @Mock ExternalIntrospectionService introspectionScripts;
    @Mock IntrospectionService introspectionService;
    @Mock TokenService tokenService;
    @InjectMocks IntrospectionWebService introspection;
    @Mock SectorIdentifierService subjects;
    @Mock MetricService metrics;
    @Mock StatService stats;
    @Mock ErrorResponseFactory errors;
    @Mock StatusListService statuses;
    @Mock StatusListIndexService indices;
    @Mock ScopeChecker scopes;
    @Mock Identity identity;
    @Mock TokenRestWebServiceValidator tokenValidator;
    @Mock SessionIdService sessions;
    @Mock DpopService dpop;
    @Mock TokenExchangeService exchange;
    @Mock ApplicationAuditLogger audit;
    @Mock MockedStatic<CdiUtil> cdi;
    @Spy AuthCryptoProvider crypto;
    @InjectMocks ExternalUpdateTokenService noScripts;
    @InjectMocks JwtBearerGrant grant;
    @InjectMocks JwtGrantService service;
    @InjectMocks TokenRestWebServiceImpl endpoint;
    @Captor ArgumentCaptor<Supplier<ExecutionStartedTraceData>> issued;

    private final Client client = new Client();
    private final User user = new User();
    private final ExecutionContext context = new ExecutionContext();

    @BeforeEach
    void setup() {
        client.setClientId("client");
        client.setAccessTokenAsJwt(true);
        context.setClient(client);
        context.setAuditLog(mock(OAuth2AuditLog.class));
        grant.init(user, client);
        when(grants.createJwtBearerGrant(any(), same(client))).thenReturn(grant);
        when(scopes.checkScopesPolicy(client, "read denied")).thenReturn(Set.of("read"));
        when(configuration.getAccessTokenLifetime()).thenReturn(300);
    }

    private void jwt() throws Exception {
        when(factory.getAppConfiguration()).thenReturn(configuration);
        jwtBeforeSigning();
    }

    private void jwtBeforeSigning() throws Exception {
        cdi.when(() -> CdiUtil.bean(AbstractCryptoProvider.class)).thenReturn(crypto);
        cdi.when(() -> CdiUtil.bean(ConfigurationFactory.class)).thenReturn(factory);
        when(configuration.getDefaultSignatureAlgorithm()).thenReturn("HS256");
        when(configuration.getIssuer()).thenReturn(OP);
        when(clients.decryptSecret(client.getClientSecret())).thenReturn(SECRET);
    }

    private void idJag(User resolved) {
        when(validator.isIdJag(any(Jwt.class))).thenReturn(true);
        when(validator.validateIdJag(any(), same(client), same(context))).thenReturn(resolved);
    }

    private void managedIdJag() {
        idJag(user);
        when(hooks.managesIdJagAccessToken(OP)).thenReturn(true);
    }

    private void prepared() throws Exception {
        jwt();
        managedIdJag();
        when(hooks.beforeIdJagAccessToken(any(Jwt.class), eq(ASSERTION), same(user), eq("client"))).thenReturn(PAIR);
    }

    private void withoutScripts() {
        when(scripts.modifyAccessToken(any(AccessToken.class), any())).thenAnswer(call ->
                noScripts.modifyAccessToken(call.getArgument(0), call.getArgument(1)));
    }

    private JSONObject redeem() throws Exception {
        return service.processJwtBearer(ASSERTION, "read denied", null, client, null, context);
    }

    private ExecutionStartedTraceData checkIssued(JSONObject json) throws Exception {
        Jwt signed = Jwt.parse(json.getString("access_token"));
        assertTrue(crypto.verifySignature(signed.getSigningInput(), signed.getEncodedSignature(), null, null, SECRET, SignatureAlgorithm.HS256));
        PAIR.forEach((key, value) -> assertEquals(value, signed.getClaims().getClaim(key)));
        return checkPersisted();
    }

    private ExecutionStartedTraceData checkPersisted() {
        TokenEntity saved = context.getAccessTokenEntity();
        verify(persistence).persist(saved);
        verify(hooks).afterIdJagAccessToken(issued.capture());
        verify(hooks).clearIdJagAccessToken();
        ExecutionStartedTraceData data = issued.getValue().get();
        assertNotNull(data);
        assertEquals(PAIR, data.getExecutionAttributes());
        assertEquals(PAIR, IdJagAccessTokenTrace.introspectionAttributes(saved, OP));
        assertEquals("client", data.getClientId());
        assertEquals(OP, data.getAccessTokenIssuer());
        assertNull(data.getAccessToken());
        assertNull(data.getIdJag());
        assertNull(data.getScope());
        return data;
    }

    @Test
    void noScriptsUsesGrantedScopesAndDoesNotPropagateToRefresh() throws Exception {
        prepared();
        withoutScripts();
        when(configuration.getIdJagIssueRefreshToken()).thenReturn(true);
        when(configuration.getRefreshTokenLifetime()).thenReturn(600);
        when(scripts.modifyRefreshToken(any(), any())).thenReturn(true);
        when(tokens.createRefreshToken(context, "read")).thenAnswer(call -> grant.createRefreshToken(context));
        JSONObject response = redeem();
        ExecutionStartedTraceData data = checkIssued(response);
        assertEquals(List.of("read"), data.getGrantedScopes());
        assertEquals(List.of("client"), data.getAudiences());
        assertEquals(context.getAccessTokenEntity().getReferenceId(), data.getAccessTokenJti());
        assertNull(data.getAccessTokenFingerprint());
        assertTrue(response.has("refresh_token"));
        assertTrue(context.getAttributes().isEmpty());
        assertTrue(context.getRefreshTokenEntity().getAttributes().getAttributes().isEmpty());
    }

    @Test
    void overwritesOnlyReservedValuesAndReadsFinalSignedClaims() throws Exception {
        jwt();
        managedIdJag();
        Map<String, String> original = new HashMap<>(PAIR);
        when(hooks.beforeIdJagAccessToken(any(Jwt.class), eq(ASSERTION), same(user), eq("client"))).thenReturn(original);
        when(scripts.modifyAccessToken(any(AccessToken.class), any())).thenAnswer(call -> {
            ExternalUpdateTokenContext script = call.getArgument(1);
            JwtClaims claims = script.getClaims();
            assertTrue(script.getExecutionContext().copy().getAttributes().isEmpty());
            assertFalse(claims.hasClaim("trace_execution_id"));
            assertFalse(claims.hasClaim("execution_authority"));
            original.clear();
            claims.removeClaim("trace_execution_id");
            claims.setClaim("execution_authority", "wrong");
            script.putTokenAttribute("trace_execution_id", "wrong");
            script.getExecutionContext().getAttributes().remove("execution_authority");
            script.putTokenAttribute("custom", "stored");
            claims.setClaim("custom", "signed");
            script.overwriteAccessTokenScopes(call.getArgument(0), Set.of("limited"));
            claims.setClaim("jti", "edited");
            claims.setClaim("exp", 2100000000L);
            claims.setClaim("aud", List.of("api", "other"));
            claims.setClaim("resource", "https://api.example");
            return true;
        });
        JSONObject response = redeem();
        ExecutionStartedTraceData data = checkIssued(response);
        assertEquals("signed", Jwt.parse(response.getString("access_token")).getClaims().getClaim("custom"));
        assertEquals("stored", context.getAccessTokenEntity().getAttributes().getAttributes().get("custom"));
        assertEquals("limited", context.getAccessTokenEntity().getScope());
        assertEquals(List.of("limited"), data.getGrantedScopes());
        assertEquals("edited", data.getAccessTokenJti());
        assertEquals(2100000000L, data.getExpirationEpochSeconds());
        assertEquals(List.of("api", "other"), data.getAudiences());
        assertEquals(List.of("https://api.example"), data.getResources());
        verifyNoInteractions(tokens);
    }

    @Test
    void missingJtiUsesExactFingerprintAndStringScope() throws Exception {
        prepared();
        when(scripts.modifyAccessToken(any(AccessToken.class), any())).thenAnswer(call -> {
            JwtClaims claims = call.<ExternalUpdateTokenContext>getArgument(1).getClaims();
            claims.removeClaim("jti");
            claims.setClaim("scope", "one two");
            return true;
        });
        JSONObject response = redeem();
        ExecutionStartedTraceData data = checkIssued(response);
        assertNull(data.getAccessTokenJti());
        assertEquals(TokenHashUtil.traceFingerprint(response.getString("access_token")), data.getAccessTokenFingerprint());
        assertEquals(List.of("one", "two"), data.getGrantedScopes());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void disabledProducerPreservesScriptFields(boolean jwt) throws Exception {
        scriptAddsExecutionFields(jwt);
        idJag(user);
        resolveProducer(false);
        assertScriptFields(redeem());
        verify(producer, never()).managesIdJagAccessToken(any());
    }

    private void resolveProducer(boolean enabled) {
        doAnswer(delegatesTo(realHooks)).when(hooks).managesIdJagAccessToken(OP);
        when(producers.isResolvable()).thenReturn(true);
        when(producers.get()).thenReturn(producer);
        when(producer.isEnabled()).thenReturn(enabled);
    }

    private void enableProducer() {
        resolveProducer(true);
        when(producer.managesIdJagAccessToken(OP)).thenReturn(true);
        doAnswer(delegatesTo(realHooks)).when(hooks).beforeIdJagAccessToken(any(Jwt.class), eq(ASSERTION), same(user), eq("client"));
        doAnswer(delegatesTo(realHooks)).when(hooks).clearIdJagAccessToken();
    }

    @Test
    void cacheFailureStillReturnsSignedTokenWithoutExecution() throws Exception {
        scriptAddsExecutionFields(true);
        idJag(user);
        enableProducer();
        when(producer.beforeIdJagAccessToken(OP, "j", TokenHashUtil.traceFingerprint(ASSERTION), null, "client"))
                .thenThrow(new IllegalStateException("cache unavailable"));
        JSONObject response = redeem();
        assertUntraced(response);
        Jwt signed = Jwt.parse(response.getString("access_token"));
        assertTrue(crypto.verifySignature(signed.getSigningInput(), signed.getEncodedSignature(), null, null, SECRET, SignatureAlgorithm.HS256));
        verify(producer).clearIdJagAccessToken();
        verify(producer, never()).afterIdJagAccessToken(any());
    }

    @Test
    void rejectedEmissionCannotRetractOpaqueTokenOrItsPair() throws Exception {
        client.setAccessTokenAsJwt(false);
        idJag(user);
        withoutScripts();
        enableProducer();
        when(configuration.getIssuer()).thenReturn(OP);
        when(producer.beforeIdJagAccessToken(anyString(), anyString(), anyString(), isNull(), eq("client"))).thenReturn(PAIR);
        doAnswer(delegatesTo(realHooks)).when(hooks).afterIdJagAccessToken(any());
        doThrow(new java.util.concurrent.RejectedExecutionException()).when(producer).afterIdJagAccessToken(any());
        JSONObject response = redeem();
        TokenEntity saved = context.getAccessTokenEntity();
        verify(persistence).persist(saved);
        assertEquals(TokenHashUtil.hash(response.getString("access_token")), saved.getTokenCode());
        assertEquals(PAIR, IdJagAccessTokenTrace.introspectionAttributes(saved, OP));
        verify(producer).afterIdJagAccessToken(any());
        verify(producer).clearIdJagAccessToken();
    }

    @Test
    void partialPairNeverReachesTheToken() throws Exception {
        scriptAddsExecutionFields(true);
        managedIdJag();
        when(hooks.beforeIdJagAccessToken(any(Jwt.class), eq(ASSERTION), same(user), eq("client")))
                .thenReturn(Map.of("trace_execution_id", "incomplete"));
        assertUntraced(redeem());
        noEmission();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void persistedPairMismatchIsCountedOnce(boolean jwt) throws Exception {
        doAnswer(call -> {
            call.<TokenEntity>getArgument(0).getAttributes().getAttributes().remove("execution_authority");
            return null;
        }).when(persistence).persist(any());
        scriptAddsExecutionFields(jwt);
        assertSingleSkip(jwt, BootstrapSkip.STORED_TOKEN_MISMATCH);
    }

    @ParameterizedTest
    @ValueSource(strings = {"exp", "aud", "resource"})
    void invalidSignedClaimsAreCountedOnce(String claim) throws Exception {
        jwt();
        when(scripts.modifyAccessToken(any(AccessToken.class), any())).thenAnswer(call -> {
            JwtClaims claims = call.<ExternalUpdateTokenContext>getArgument(1).getClaims();
            if ("exp".equals(claim)) {
                claims.removeClaim(claim);
            } else if ("aud".equals(claim)) {
                claims.setClaim(claim, 42);
            } else {
                claims.setClaim(claim, List.of(42));
            }
            return true;
        });
        assertSingleSkip(true, BootstrapSkip.INVALID_TOKEN_CLAIMS);
    }

    @Test
    void malformedAndUnsignedJwtReportOnlyThePreparedPairAndReason() throws Exception {
        prepared();
        withoutScripts();
        String signed = redeem().getString("access_token");
        TokenEntity saved = context.getAccessTokenEntity();
        IdJagAccessTokenTrace prepared = IdJagAccessTokenTrace.from(PAIR, "client", OP);
        for (String code : List.of("malformed", signed.substring(0, signed.lastIndexOf('.') + 1))) {
            saved.setTokenCode(TokenHashUtil.hash(code));
            ExecutionStartedTraceData skipped = prepared.issued(code, saved, true);
            assertEquals(ExecutionStartedTraceData.SkipReason.INVALID_TOKEN_CLAIMS, skipped.getSkipReason());
            assertEquals(PAIR, skipped.getExecutionAttributes());
            assertNull(skipped.getIdJag());
            assertNull(skipped.getAccessToken());
            assertNull(skipped.getAccessTokenJti());
            assertNull(skipped.getAccessTokenFingerprint());
            assertNull(skipped.getClientId());
        }
    }

    @Test
    void missingOpaqueScopeIsCountedOnce() throws Exception {
        doAnswer(call -> {
            call.<TokenEntity>getArgument(0).setScope(null);
            return null;
        }).when(persistence).persist(any());
        scriptAddsExecutionFields(false);
        assertSingleSkip(false, BootstrapSkip.INVALID_TOKEN_CLAIMS);
    }

    private void assertSingleSkip(boolean jwt, BootstrapSkip expected) throws Exception {
        doAnswer(delegatesTo(realHooks)).when(hooks).afterIdJagAccessToken(any());
        JSONObject response = redeemWithScript("pairwise", jwt);
        assertTrue(response.has("access_token"));
        verify(hooks).afterIdJagAccessToken(issued.capture());
        verify(hooks).clearIdJagAccessToken();
        verify(emitter, never()).emit(any());
        assertEquals(1, trace.skippedBootstraps(expected));
        assertEquals(1, Arrays.stream(BootstrapSkip.values()).mapToLong(trace::skippedBootstraps).sum());
        verify(log, never()).error("TRACE producer failed to emit an execution record");
    }

    @ParameterizedTest
    @CsvSource({"sub,true", "email,false", "aud_sub,true", "missing,false", "longSid,true", "longSid,false",
            "longSponsor,true", "longClient,false"})
    void invalidBootstrapStillIssuesTokenWithoutPair(String scenario, boolean jwt) throws Exception {
        JSONObject response = redeemWithBinding(scenario, jwt);
        BootstrapSkip reason = scenario.startsWith("long") ? BootstrapSkip.INVALID_GRANT : BootstrapSkip.USER_MISMATCH;
        assertEquals(1, trace.skippedBootstraps(reason));
        verify(emitter, never()).emit(any());
        TokenEntity saved = context.getAccessTokenEntity();
        assertEquals(Map.of("custom", "stored"), saved.getAttributes().getAttributes());
        if (jwt) {
            assertUntraced(response);
        }
        noEmission();
    }

    @ParameterizedTest
    @CsvSource({"pairwise,true", "localInum,false"})
    void sameLocalAccountCanRedeemPairwiseSubject(String scenario, boolean jwt) throws Exception {
        doAnswer(delegatesTo(realHooks)).when(hooks).afterIdJagAccessToken(any());
        when(emitter.emit(any())).thenReturn(true);
        JSONObject response = redeemWithBinding(scenario, jwt);
        TokenEntity saved = context.getAccessTokenEntity();
        Map<String, String> pair = IdJagAccessTokenTrace.introspectionAttributes(saved, OP);
        assertEquals(2, pair.size());
        assertNotEquals(PAIR, pair);
        verify(emitter).emit(argThat(event -> "alice".equals(event.getTrace().at("/subject/human_sponsor/sub").asText())));
        String attributes = new ObjectMapper().writeValueAsString(saved.getAttributes());
        if (jwt) {
            JwtClaims claims = Jwt.parse(response.getString("access_token")).getClaims();
            pair.forEach((key, value) -> assertEquals(value, claims.getClaim(key)));
            attributes += claims.toJsonObject().toString();
        }
        assertFalse(attributes.contains("internal-A"));
        assertFalse(attributes.contains(TokenHashUtil.traceFingerprint("internal-A")));
    }

    private JSONObject redeemWithBinding(String scenario, boolean jwt) throws Exception {
        scriptAddsExecutionFields(jwt);
        return redeemWithScript(scenario, jwt);
    }

    private JSONObject redeemWithScript(String scenario, boolean jwt) throws Exception {
        if (!jwt) {
            when(configuration.getIssuer()).thenReturn(OP);
        }
        if ("longClient".equals(scenario)) {
            client.setClientId("c".repeat(256));
        }
        Jwt jag = new Jwt();
        jag.getHeader().setType(JwtType.OAUTH_ID_JAG);
        jag.getHeader().setAlgorithm(SignatureAlgorithm.RS256);
        jag.getClaims().setIssuer(OP);
        jag.getClaims().setAudience(OP);
        jag.getClaims().setSubjectIdentifier("pairwise-A");
        jag.getClaims().setClaim("client_id", client.getClientId());
        jag.getClaims().setClaim("jti", "j");
        jag.getClaims().setExpirationTime(new Date(System.currentTimeMillis() + 60000));
        jag.setEncodedSignature("AA");
        user.setUserId("resolved");
        boolean matching = scenario.startsWith("long") || "pairwise".equals(scenario) || "localInum".equals(scenario);
        if (!"missing".equals(scenario)) {
            user.setAttribute("inum", matching ? "internal-A" : "internal-B");
        }
        switch (scenario) {
            case "pairwise":
                when(directory.getUserByAttribute("jansPPID", "pairwise-A")).thenReturn(user);
                break;
            case "localInum":
                jag.getClaims().setClaim("local_user_inum", "internal-A");
                when(directory.getDnForUser("pairwise-A")).thenReturn("inum=pairwise-A");
                when(directory.getDnForUser("internal-A")).thenReturn("inum=internal-A");
                when(directory.getUserByDnSilently("inum=pairwise-A")).thenReturn(null);
                when(directory.getUserByDnSilently("inum=internal-A")).thenReturn(user);
                break;
            case "email":
                when(directory.getUserByAttribute("jansPPID", "pairwise-A")).thenReturn(null);
                jag.getClaims().setClaim("email", "shared@example.org");
                when(directory.getUserByAttribute("mail", "shared@example.org")).thenReturn(user);
                break;
            case "aud_sub":
                when(directory.getUser("pairwise-A")).thenReturn(null);
                jag.getClaims().setClaim("aud_sub", "resource-user");
                when(directory.getUser("resource-user")).thenReturn(user);
                break;
            default:
                // A uid lookup wins even if a different local_user_inum was signed.
                jag.getClaims().setClaim("local_user_inum", "internal-A");
                when(directory.getUser("pairwise-A")).thenReturn(user);
        }
        String compact = jag.toString();
        doReturn(true).when(crypto).verifySignature(any(), any(), any(), any(), any(), eq(SignatureAlgorithm.RS256));
        when(validator.isIdJag(any())).thenCallRealMethod();
        doAnswer(delegatesTo(realValidator)).when(validator).validateIdJag(any(), same(client), same(context));

        when(configuration.isTraceEmitTokenExchangeBootstrap()).thenReturn(true);
        if (matching) {
            when(configuration.getTraceProducerId()).thenReturn("producer");
        }
        when(emitter.isReady()).thenReturn(true);
        when(bindings.getIdJagBinding(OP, "j")).thenReturn(new ObjectMapper().createObjectNode()
                .put("record_id", "login").put("producer_id", "producer").put("auth_time", 1700000000)
                .put("session_id", "longSid".equals(scenario) ? "x".repeat(256) : "sid").put("session_issuer", OP)
                .put("subject", "longSponsor".equals(scenario) ? "s".repeat(256) : "alice").put("subject_issuer", OP)
                .put("user_fingerprint", TokenHashUtil.traceFingerprint("internal-A"))
                .put("id_token_issuer", OP).put("id_token_jti", "upstream").put("id_jag_digest", TokenHashUtil.traceFingerprint(compact)));
        when(producers.isResolvable()).thenReturn(true);
        when(producers.get()).thenReturn(trace);
        doAnswer(delegatesTo(realHooks)).when(hooks).managesIdJagAccessToken(OP);
        doAnswer(delegatesTo(realHooks)).when(hooks).beforeIdJagAccessToken(any(), eq(compact), same(user), eq(client.getClientId()));
        doAnswer(delegatesTo(realHooks)).when(hooks).clearIdJagAccessToken();

        JSONObject response = service.processJwtBearer(compact, "read denied", null, client, null, context);
        verify(grants).createJwtBearerGrant(same(user), same(client));
        verify(bindings).getIdJagBinding(OP, "j");
        TokenEntity saved = context.getAccessTokenEntity();
        verify(persistence).persist(saved);
        assertEquals(TokenHashUtil.hash(response.getString("access_token")), saved.getTokenCode());
        return response;
    }

    @Test
    void unresolvedUserSkipsPreparation() throws Exception {
        scriptAddsExecutionFields(true);
        idJag(JwtGrantService.EMPTY_USER);
        when(hooks.managesIdJagAccessToken(OP)).thenReturn(true);
        assertUntraced(redeem());
        verify(hooks, never()).beforeIdJagAccessToken(any(), any(), any(), any());
    }

    private void preparedOpaque() {
        client.setAccessTokenAsJwt(false);
        managedIdJag();
        when(configuration.getIssuer()).thenReturn(OP);
        when(hooks.beforeIdJagAccessToken(any(Jwt.class), eq(ASSERTION), same(user), eq("client"))).thenReturn(PAIR);
    }

    @Test
    void opaqueTokenNeedsNoScriptAndRefreshCreatesNoNewExecution() throws Exception {
        preparedOpaque();
        withoutScripts();
        when(configuration.getIdJagIssueRefreshToken()).thenReturn(true);
        when(configuration.getRefreshTokenLifetime()).thenReturn(600);
        when(scripts.modifyRefreshToken(any(), any())).thenReturn(true);
        when(tokens.createRefreshToken(context, "read")).thenAnswer(call -> grant.createRefreshToken(context));

        JSONObject response = redeem();
        ExecutionStartedTraceData data = checkPersisted();
        assertEquals(TokenHashUtil.traceFingerprint(response.getString("access_token")), data.getAccessTokenFingerprint());
        assertNull(data.getAccessTokenJti());
        assertEquals(List.of("read"), data.getGrantedScopes());
        assertEquals(List.of("client"), data.getAudiences());
        assertEquals(PAIR, context.getAccessTokenEntity().getAttributes().getAttributes());
        assertTrue(context.getAttributes().isEmpty());

        String refresh = response.getString("refresh_token");
        TokenEntity savedRefresh = context.getRefreshTokenEntity();
        assertTrue(savedRefresh.getAttributes().getAttributes().isEmpty());
        assertNull(savedRefresh.getAttributes().getTraceExecutionId());
        grant.setTokenEntity(savedRefresh);
        grant.setRefreshTokens(List.of(new RefreshToken(savedRefresh.getTokenCode(),
                savedRefresh.getCreationDate(), savedRefresh.getExpirationDate())));
        when(tokenValidator.validateClient(isNull(), any())).thenReturn(client);
        when(grants.getAuthorizationGrantByRefreshToken("client", refresh)).thenReturn(grant);
        when(persistence.getGrantByCode(refresh)).thenReturn(savedRefresh);
        when(configuration.getSkipRefreshTokenDuringRefreshing()).thenReturn(true);
        clearInvocations(hooks, persistence);

        Response refreshed = endpoint.requestAccessToken("refresh_token", null, null, null, null, "read denied",
                null, null, refresh, "client", null, null, null, null, null, null, null, null, null,
                mock(HttpServletRequest.class), null, mock(SecurityContext.class));
        assertEquals(200, refreshed.getStatus());
        JSONObject json = new JSONObject((String) refreshed.getEntity());
        ArgumentCaptor<TokenEntity> saved = ArgumentCaptor.forClass(TokenEntity.class);
        verify(persistence).persist(saved.capture());
        assertEquals(TokenHashUtil.hash(json.getString("access_token")), saved.getValue().getTokenCode());
        assertTrue(saved.getValue().getAttributes().getAttributes().isEmpty());
        assertNull(saved.getValue().getAttributes().getTraceExecutionId());
        verifyNoInteractions(hooks);
    }

    @Test
    void opaqueFingerprintUsesExactFinalCodeAndPersistedGrantAfterScript() throws Exception {
        preparedOpaque();
        when(scripts.modifyAccessToken(any(AccessToken.class), any())).thenAnswer(call -> {
            AccessToken token = call.getArgument(0);
            ExternalUpdateTokenContext script = call.getArgument(1);
            assertNull(script.getJwt());
            assertTrue(script.getExecutionContext().getAttributes().isEmpty());
            token.setCode("opaque.Token.Final+/_-=");
            token.setJti("ignored");
            token.setExpirationDate(new Date(2100000000123L));
            script.putTokenAttribute("execution_authority", "wrong");
            script.putTokenAttribute("trace_execution_id", "wrong");
            script.putTokenAttribute("custom", "stored");
            script.overwriteAccessTokenScopes(token, Set.of("limited"));
            return true;
        });

        JSONObject response = redeem();
        assertEquals("opaque.Token.Final+/_-=", response.getString("access_token"));
        ExecutionStartedTraceData data = checkPersisted();
        assertNull(data.getAccessTokenJti());
        assertEquals("sha256:a65bc10dae4debd581c9b3bfe39bcf297f289294f670ebb641856411cdd9e80b", data.getAccessTokenFingerprint());
        assertEquals(2100000000L, data.getExpirationEpochSeconds());
        assertEquals(List.of("limited"), data.getGrantedScopes());
        assertEquals("stored", context.getAccessTokenEntity().getAttributes().getAttributes().get("custom"));
        assertEquals(3, context.getAccessTokenEntity().getAttributes().getAttributes().size());
    }

    @Test
    void opaqueFingerprintRequiresMatchingPersistedToken() throws Exception {
        preparedOpaque();
        withoutScripts();
        doAnswer(call -> {
            call.<TokenEntity>getArgument(0).setTokenCode("different");
            return null;
        }).when(persistence).persist(any());
        assertTrue(redeem().has("access_token"));
        verify(hooks).afterIdJagAccessToken(issued.capture());
        ExecutionStartedTraceData skipped = issued.getValue().get();
        assertEquals(ExecutionStartedTraceData.SkipReason.STORED_TOKEN_MISMATCH, skipped.getSkipReason());
        assertEquals(PAIR, skipped.getExecutionAttributes());
        assertNull(skipped.getAccessTokenFingerprint());
        verify(hooks).clearIdJagAccessToken();
    }

    private void scriptAddsExecutionFields(boolean jwt) throws Exception {
        client.setAccessTokenAsJwt(jwt);
        if (jwt) {
            jwt();
        }
        when(scripts.modifyAccessToken(any(AccessToken.class), any())).thenAnswer(call -> {
            ExternalUpdateTokenContext script = call.getArgument(1);
            PAIR.forEach(script::putTokenAttribute);
            if (jwt) {
                PAIR.forEach(script.getClaims()::setClaim);
            }
            script.putTokenAttribute("custom", "stored");
            return true;
        });
    }

    private void assertScriptFields(JSONObject response) throws Exception {
        TokenEntity saved = context.getAccessTokenEntity();
        verify(persistence).persist(saved);
        String code = response.getString("access_token");
        assertEquals(TokenHashUtil.hash(code), saved.getTokenCode());
        if (client.isAccessTokenAsJwt()) {
            Jwt signed = Jwt.parse(code);
            PAIR.forEach((key, value) -> assertEquals(value, signed.getClaims().getClaim(key)));
        }
        PAIR.forEach((key, value) -> assertEquals(value, saved.getAttributes().getAttributes().get(key)));
        assertEquals("stored", saved.getAttributes().getAttributes().get("custom"));
        assertNull(saved.getAttributes().getTraceExecutionId());
        assertFalse(new ObjectMapper().valueToTree(saved.getAttributes()).has("traceExecutionId"));
        assertTrue(IdJagAccessTokenTrace.introspectionAttributes(saved, OP).isEmpty());
        verify(hooks, never()).afterIdJagAccessToken(any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void absentPluginPreservesScriptFields(boolean jwt) throws Exception {
        scriptAddsExecutionFields(jwt);
        idJag(user);
        doAnswer(delegatesTo(realHooks)).when(hooks).managesIdJagAccessToken(OP);
        assertScriptFields(redeem());
        verify(producers).isResolvable();
        verify(producers, never()).get();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void disabledBootstrapPreservesScriptFields(boolean jwt) throws Exception {
        scriptAddsExecutionFields(jwt);
        idJag(user);
        resolveProducer(true);
        when(producer.managesIdJagAccessToken(OP)).thenReturn(false);
        assertScriptFields(redeem());
        verify(hooks, never()).beforeIdJagAccessToken(any(), any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void scriptCannotCreatePairOnBindingMiss(boolean jwt) throws Exception {
        scriptAddsExecutionFields(jwt);
        managedIdJag();
        JSONObject response = redeem();
        assertTrue(response.has("access_token"));
        if (jwt) {
            assertUntraced(response);
        }
        assertEquals(Map.of("custom", "stored"), context.getAccessTokenEntity().getAttributes().getAttributes());
        assertEquals("", reloadAttributes().getAttributes().getTraceExecutionId());
        noEmission();
    }

    private TokenEntity reloadAttributes() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        TokenEntity saved = context.getAccessTokenEntity();
        byte[] json = mapper.writeValueAsBytes(saved.getAttributes());
        saved.setAttributes(mapper.readValue(json, TokenAttributes.class));
        return saved;
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void storedPairSurvivesBootstrapDisablement(boolean jwt) throws Exception {
        scriptAddsExecutionFields(jwt);
        if (!jwt) {
            when(configuration.getIssuer()).thenReturn(OP);
        }
        idJag(user);
        resolveProducer(true);
        when(producer.managesIdJagAccessToken(OP)).thenReturn(true, false);
        when(hooks.beforeIdJagAccessToken(any(Jwt.class), eq(ASSERTION), same(user), eq("client"))).thenReturn(PAIR);
        String code = redeem().getString("access_token");
        assertFalse(hooks.managesIdJagAccessToken(OP));
        TokenEntity saved = reloadAttributes();
        assertTrue(IdJagAccessTokenTrace.introspectionAttributes(saved, "other").isEmpty());

        grant.setTokenEntity(saved);
        grant.setAccessTokens(List.of(new AccessToken(saved.getTokenCode(), saved.getCreationDate(), saved.getExpirationDate())));
        when(grants.getAuthorizationGrantByAccessToken(code)).thenReturn(grant);
        String header = "Bearer " + code;
        when(tokenService.getBearerAuthorizationGrant(header)).thenReturn(grant);
        when(tokenService.getBearerToken(header)).thenReturn(code);
        when(tokenService.getToken(header)).thenReturn(code);
        Response response = introspection.introspectPost(header, null, code, null, null, null, null);
        assertEquals(200, response.getStatus());
        JSONObject json = new JSONObject((String) response.getEntity());
        assertTrue(json.getBoolean("active"));
        PAIR.forEach((key, value) -> assertEquals(value, json.getString(key)));
        assertFalse(json.has("traceExecutionId"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void ordinaryJwtBearerStillChecksRefreshPolicyWithoutPreparing(boolean jwt) throws Exception {
        scriptAddsExecutionFields(jwt);
        if (!jwt) {
            when(configuration.getIssuer()).thenReturn(OP);
            when(clients.decryptSecret(client.getClientSecret())).thenReturn(SECRET);
        }
        Jwt assertion = new Jwt();
        assertion.getHeader().setAlgorithm(SignatureAlgorithm.HS256);
        assertion.getClaims().setIssuer(OP);
        assertion.getClaims().setAudience(OP);
        assertion.getClaims().setSubjectIdentifier("user");
        assertion.getClaims().setExpirationTime(new Date(System.currentTimeMillis() + 60000));
        assertion.setEncodedSignature(crypto.sign(assertion.getSigningInput(), null, SECRET, SignatureAlgorithm.HS256));
        assertScriptFields(service.processJwtBearer(assertion.toString(), "read denied", null, client, null, context));
        verify(tokens).createRefreshToken(context, "read");
        verifyNoInteractions(hooks);
    }

    private void assertUntraced(JSONObject response) throws Exception {
        Jwt jwt = Jwt.parse(response.getString("access_token"));
        PAIR.keySet().forEach(key -> {
            assertFalse(jwt.getClaims().hasClaim(key));
            assertFalse(context.getAccessTokenEntity().getAttributes().getAttributes().containsKey(key));
        });
        verify(hooks, never()).afterIdJagAccessToken(any());
    }

    private void noEmission() {
        verify(hooks, never()).afterIdJagAccessToken(any());
        verify(hooks).clearIdJagAccessToken();
    }

    @Test
    void vetoStopsBeforeSigning() throws Exception {
        jwtBeforeSigning();
        managedIdJag();
        when(hooks.beforeIdJagAccessToken(any(Jwt.class), eq(ASSERTION), same(user), eq("client"))).thenReturn(PAIR);
        assertThrows(WebApplicationException.class, this::redeem);
        verify(crypto, never()).sign(any(), any(), any(), any());
        verify(persistence, never()).persist(any());
        noEmission();
    }

    @Test
    void signingFailureDiscardsPreparation() throws Exception {
        prepared();
        withoutScripts();
        doThrow(new IllegalStateException("signing")).when(crypto).sign(any(), any(), any(), any());
        assertThrows(IllegalStateException.class, this::redeem);
        verify(persistence, never()).persist(any());
        noEmission();
    }

    @Test
    void persistenceFailureDiscardsPreparation() throws Exception {
        prepared();
        withoutScripts();
        doThrow(new IllegalStateException("persistence")).when(persistence).persist(any());
        assertThrows(IllegalStateException.class, this::redeem);
        noEmission();
    }

    @Test
    void jsonFailureAfterAddingAccessTokenSkipsEmission() throws Exception {
        prepared();
        withoutScripts();
        try (MockedStatic<TokenRestWebServiceImpl> ignored = mockStatic(TokenRestWebServiceImpl.class, call -> {
            call.callRealMethod();
            throw new JSONException("partial");
        })) {
            JSONObject partial = redeem();
            assertTrue(partial.has("access_token"));
            assertFalse(partial.has("issued_token_type"));
            noEmission();
        }
    }

    @Test
    void differentResponseTokenSkipsEmission() throws Exception {
        prepared();
        withoutScripts();
        try (MockedStatic<TokenRestWebServiceImpl> ignored = mockStatic(TokenRestWebServiceImpl.class, call -> {
            call.callRealMethod();
            call.<JSONObject>getArgument(0).put("access_token", "different");
            return null;
        })) {
            assertEquals("different", redeem().get("access_token"));
            noEmission();
        }
    }
}
