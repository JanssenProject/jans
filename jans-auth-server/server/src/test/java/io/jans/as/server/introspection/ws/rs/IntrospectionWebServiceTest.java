package io.jans.as.server.introspection.ws.rs;

import io.jans.as.common.model.common.User;
import io.jans.as.common.model.registration.Client;
import io.jans.as.model.config.Constants;
import io.jans.as.model.configuration.AppConfiguration;
import io.jans.as.model.crypto.AbstractCryptoProvider;
import io.jans.as.model.crypto.AuthCryptoProvider;
import io.jans.as.model.crypto.signature.SignatureAlgorithm;
import io.jans.as.model.error.ErrorResponseFactory;
import io.jans.as.model.jwe.JweDecrypterImpl;
import io.jans.as.model.jwt.Jwt;
import io.jans.as.server.model.common.AccessToken;
import io.jans.as.server.model.common.AuthorizationGrant;
import io.jans.as.server.model.common.AuthorizationGrantList;
import io.jans.as.server.model.common.AuthorizationGrantType;
import io.jans.as.server.model.common.JwtBearerGrant;
import io.jans.as.server.model.common.TxToken;
import io.jans.as.server.model.config.ConfigurationFactory;
import io.jans.as.server.service.ClientService;
import io.jans.as.server.service.IntrospectionService;
import io.jans.as.server.service.SectorIdentifierService;
import io.jans.as.server.service.external.ExternalIntrospectionService;
import io.jans.as.server.service.external.context.ExternalIntrospectionContext;
import io.jans.as.server.service.token.TokenService;
import io.jans.as.server.util.TokenHashUtil;
import io.jans.model.token.TokenEntity;
import io.jans.model.token.TokenType;
import io.jans.service.cdi.util.CdiUtil;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.Logger;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@TestInstance(TestInstance.Lifecycle.PER_METHOD)
class IntrospectionWebServiceTest {

    private static final String OP = "https://op.example";
    private static final String HEADER = "Bearer caller";
    private static final String TOKEN = "opaque-access-token";
    private static final String ID = "trace_execution_id";
    private static final String AUTHORITY = "execution_authority";
    private static final Map<String, String> PAIR = Map.of(ID, "execution", AUTHORITY, OP);

    @Mock Logger log;
    @Mock AppConfiguration configuration;
    @Mock ErrorResponseFactory errors;
    @Mock TokenService tokens;
    @Mock AuthorizationGrant caller;
    @Mock AuthorizationGrantList grants;
    @Mock ClientService clients;
    @Mock SectorIdentifierService subjects;
    @Mock ExternalIntrospectionService scripts;
    @Mock IntrospectionService responses;
    @InjectMocks IntrospectionService signing;
    @InjectMocks IntrospectionWebService endpoint;
    @InjectMocks JwtBearerGrant target;

    private final Client client = new Client();

    private void authorize() {
        AccessToken credential = new AccessToken(60);
        when(tokens.getBearerAuthorizationGrant(HEADER)).thenReturn(caller);
        when(tokens.getBearerToken(HEADER)).thenReturn("caller");
        when(tokens.getToken(HEADER)).thenReturn("caller");
        when(caller.getAccessToken("caller")).thenReturn(credential);
    }

    private void stored(Map<String, String> attributes, boolean expired) {
        client.setClientId("client");
        target.init(new User(), client);
        target.setScopes(Set.of("read"));
        TokenEntity entity = new TokenEntity();
        entity.setTokenTypeEnum(TokenType.ACCESS_TOKEN);
        entity.setGrantType(AuthorizationGrantType.JWT_BEARER.getParamName());
        entity.setTokenCode(TokenHashUtil.hash(TOKEN));
        entity.getAttributes().getAttributes().putAll(attributes);
        target.setTokenEntity(entity);
        target.setAccessTokens(List.of(new AccessToken(entity.getTokenCode(), new Date(0),
                new Date(System.currentTimeMillis() + (expired ? -60000 : 60000)))));
        when(configuration.getIssuer()).thenReturn(OP);
        when(grants.getAuthorizationGrantByAccessToken(TOKEN)).thenReturn(target);
    }

    private JSONObject introspect() {
        Response result = endpoint.introspectPost(HEADER, null, TOKEN, null, null, null, null);
        assertEquals(200, result.getStatus());
        return new JSONObject((String) result.getEntity());
    }

    private void storedExecution(boolean expired) {
        stored(PAIR, expired);
        target.getTokenEntity().getAttributes().setTraceExecutionId(PAIR.get(ID));
    }

    private static void assertPair(JSONObject json) {
        assertTrue(json.getBoolean("active"));
        PAIR.forEach((key, value) -> assertEquals(value, json.getString(key)));
    }

    private static void assertNoPair(JSONObject json) {
        assertFalse(json.has(ID));
        assertFalse(json.has(AUTHORITY));
    }

    @Test
    void legacyJwtBearerAttributesAreNotTrustedEvenWithLocalAuthority() {
        authorize();
        stored(PAIR, false);
        target.getTokenEntity().getAttributes().getAttributes().put("traceExecutionId", PAIR.get(ID));
        assertNoPair(introspect());
    }

    @ParameterizedTest
    @EnumSource(value = AuthorizationGrantType.class, names = {"JWT_BEARER", "CLIENT_CREDENTIALS", "TX_TOKEN"})
    void unmanagedTokensKeepIntrospectionScriptFields(AuthorizationGrantType type) {
        authorize();
        stored(PAIR, false);
        TokenEntity entity = target.getTokenEntity();
        entity.setGrantType(type.getParamName());
        if (type == AuthorizationGrantType.TX_TOKEN) {
            entity.setTokenTypeEnum(TokenType.TX_TOKEN);
            target.setAccessTokens(List.of());
            target.setTxTokens(List.of(new TxToken(entity.getTokenCode(), new Date(), new Date(System.currentTimeMillis() + 60000))));
        }
        when(scripts.executeExternalModifyResponse(any(), any())).thenAnswer(call -> {
            call.<JSONObject>getArgument(0).put(ID, "operator").put(AUTHORITY, "operator-authority");
            return true;
        });
        JSONObject json = introspect();
        assertEquals("operator", json.getString(ID));
        assertEquals("operator-authority", json.getString(AUTHORITY));
    }

    @Test
    void authorizedActiveTokenShowsOnlyPersistedPairWithoutScripts() {
        authorize();
        storedExecution(false);
        target.getTokenEntity().getAttributes().getAttributes().put("internal", "private");
        JSONObject json = introspect();
        assertPair(json);
        assertEquals("read", json.getString("scope"));
        assertEquals("client", json.getString("aud"));
        assertFalse(json.has("internal"));
        assertFalse(json.has("traceExecutionId"));
        assertFalse(json.has("human_sponsor"));
        assertFalse(json.has("parent_record_ids"));
        assertFalse(json.has("fingerprint"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void scriptCannotReplaceSnapshotEvenWhenItChangesTheBackingMap(boolean accept) {
        authorize();
        storedExecution(false);
        when(scripts.executeExternalModifyResponse(any(), any())).thenAnswer(call -> {
            JSONObject json = call.getArgument(0);
            ExternalIntrospectionContext context = call.getArgument(1);
            assertEquals("execution", context.getTokenAttribute(ID));
            context.getGrantOfIntrospectionToken().getTokenEntity().getAttributes().getAttributes().clear();
            context.getGrantOfIntrospectionToken().getTokenEntity().getAttributes().setTraceExecutionId(null);
            json.put(ID, "substitute").put("custom", "edited");
            json.remove(AUTHORITY);
            return accept;
        });
        JSONObject json = introspect();
        assertPair(json);
        assertEquals(accept, json.has("custom"));
    }

    static Stream<Map<String, String>> missingOrInvalid() {
        return Stream.of(Map.of(), Map.of(ID, "partial"), Map.of(AUTHORITY, OP), Map.of(ID, "replaced", AUTHORITY, OP),
                Map.of(ID, " ", AUTHORITY, OP), Map.of(ID, "execution", AUTHORITY, "https://other.example"));
    }

    @ParameterizedTest
    @MethodSource("missingOrInvalid")
    void scriptCannotSupplyMissingOrInvalidPair(Map<String, String> attributes) {
        authorize();
        stored(attributes, false);
        target.getTokenEntity().getAttributes().setTraceExecutionId(PAIR.get(ID));
        when(scripts.executeExternalModifyResponse(any(), any())).thenAnswer(call -> {
            PAIR.forEach(call.<JSONObject>getArgument(0)::put);
            return true;
        });
        JSONObject json = introspect();
        assertTrue(json.getBoolean("active"));
        assertNoPair(json);
    }

    @Test
    void managedBindingMissRejectsLaterScriptPair() {
        authorize();
        stored(Map.of(), false);
        target.getTokenEntity().getAttributes().setTraceExecutionId("");
        when(scripts.executeExternalModifyResponse(any(), any())).thenAnswer(call -> {
            JSONObject json = call.getArgument(0);
            PAIR.forEach(json::put);
            json.put("custom", "kept");
            return true;
        });
        JSONObject json = introspect();
        assertNoPair(json);
        assertEquals("kept", json.getString("custom"));
    }

    @Test
    void unrelatedGrantDoesNotExposeReservedAttributes() {
        authorize();
        storedExecution(false);
        target.getTokenEntity().setGrantType(AuthorizationGrantType.CLIENT_CREDENTIALS.getParamName());
        assertNoPair(introspect());
    }

    @Test
    void unknownTokenIsInactive() {
        authorize();
        JSONObject json = introspect();
        assertFalse(json.getBoolean("active"));
        assertNoPair(json);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void expiredOrRevokedTokenHidesPairEvenIfScriptReactivatesIt(boolean expired) {
        authorize();
        storedExecution(expired);
        if (!expired) {
            target.getAccessToken(TOKEN).setRevoked(true);
        }
        JSONObject inactive = introspect();
        assertFalse(inactive.getBoolean("active"));
        assertNoPair(inactive);
        when(scripts.executeExternalModifyResponse(any(), any())).thenAnswer(call -> {
            call.<JSONObject>getArgument(0).put("active", true).put(ID, "forged");
            return true;
        });
        assertNoPair(introspect());
    }

    @Test
    void scriptMakingResponseInactiveSuppressesPair() {
        authorize();
        storedExecution(false);
        when(scripts.executeExternalModifyResponse(any(), any())).thenAnswer(call -> {
            call.<JSONObject>getArgument(0).put("active", false).put(AUTHORITY, OP);
            return true;
        });
        JSONObject json = introspect();
        assertFalse(json.getBoolean("active"));
        assertNoPair(json);
    }

    @Test
    void basicClientCanIntrospectItsOwnTokenWhenOwnershipIsRequired() {
        storedExecution(false);
        String credentials = Base64.getEncoder().encodeToString("client:secret".getBytes(StandardCharsets.UTF_8));
        String basic = "Basic " + credentials;
        when(tokens.isBasicAuthToken(basic)).thenReturn(true);
        when(tokens.getBasicToken(basic)).thenReturn(credentials);
        when(tokens.getToken(basic)).thenReturn(credentials);
        when(clients.authenticate("client", "secret")).thenReturn(true);
        when(configuration.getIntrospectionRestrictBasicAuthnToOwnTokens()).thenReturn(true);
        Response result = endpoint.introspectPost(basic, null, TOKEN, null, null, null, null);
        assertEquals(200, result.getStatus());
        assertPair(new JSONObject((String) result.getEntity()));
    }

    @Test
    void invalidCredentialsStopBeforeTokenLookup() {
        WebApplicationException error = assertThrows(WebApplicationException.class, this::introspect);
        assertEquals(401, error.getResponse().getStatus());
        verifyNoInteractions(grants, scripts);
    }

    @Test
    void insufficientScopeStopsBeforeTokenLookup() {
        authorize();
        when(configuration.getIntrospectionAccessTokenMustHaveUmaProtectionScope()).thenReturn(true);
        WebApplicationException error = assertThrows(WebApplicationException.class, this::introspect);
        assertEquals(401, error.getResponse().getStatus());
        verifyNoInteractions(grants, scripts);
    }

    @Test
    void skippingAuthorizationDoesNotDisclosePair() {
        when(configuration.getIntrospectionSkipAuthorization()).thenReturn(true);
        storedExecution(false);
        when(scripts.executeExternalModifyResponse(any(), any())).thenAnswer(call -> {
            PAIR.forEach(call.<JSONObject>getArgument(0)::put);
            return true;
        });
        JSONObject json = introspect();
        assertTrue(json.getBoolean("active"));
        assertNoPair(json);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void signedAndEncryptedResponsesContainPairInsideTokenIntrospection(boolean encrypt) throws Exception {
        authorize();
        storedExecution(false);
        String secret = "0123456789abcdef0123456789abcdef";
        String accept = Constants.APPLICATION_TOKEN_INTROSPECTION_JWT;
        if (encrypt) {
            client.getAttributes().setIntrospectionEncryptedResponseAlg("A256KW");
        }
        when(responses.isJwtResponse(null, accept)).thenReturn(true);
        when(responses.createResponseAsJwt(any(), same(target))).thenAnswer(call ->
                signing.createResponseAsJwt(call.getArgument(0), target));
        when(configuration.getDefaultSignatureAlgorithm()).thenReturn("HS256");
        when(clients.decryptSecret(client.getClientSecret())).thenReturn(secret);
        AuthCryptoProvider crypto = new AuthCryptoProvider();
        ConfigurationFactory factory = mock(ConfigurationFactory.class);
        when(factory.getAppConfiguration()).thenReturn(configuration);
        try (MockedStatic<CdiUtil> cdi = mockStatic(CdiUtil.class)) {
            cdi.when(() -> CdiUtil.bean(AbstractCryptoProvider.class)).thenReturn(crypto);
            cdi.when(() -> CdiUtil.bean(ConfigurationFactory.class)).thenReturn(factory);
            Response result = endpoint.introspectGet(HEADER, accept, TOKEN, null, null, null, null);
            assertEquals(200, result.getStatus());
            assertEquals(accept, result.getMediaType().toString());
            String encoded = (String) result.getEntity();
            Jwt signed = encrypt ? new JweDecrypterImpl(secret.getBytes(StandardCharsets.UTF_8))
                    .decrypt(encoded).getSignedJWTPayload() : Jwt.parse(encoded);
            assertTrue(crypto.verifySignature(signed.getSigningInput(), signed.getEncodedSignature(),
                    null, null, secret, SignatureAlgorithm.HS256));
            assertPair(signed.getClaims().getClaimAsJSON("token_introspection"));
            assertFalse(signed.getClaims().hasClaim(ID));
            assertFalse(signed.getClaims().hasClaim(AUTHORITY));
        }
    }
}
