package io.jans.as.server.auth;

import io.jans.as.model.configuration.AppConfiguration;
import io.jans.as.model.crypto.AbstractCryptoProvider;
import io.jans.as.model.crypto.signature.SignatureAlgorithm;
import io.jans.as.model.error.ErrorResponseFactory;
import io.jans.as.model.jwt.DPoPJwtPayloadParam;
import io.jans.as.model.jwt.Jwt;
import io.jans.as.model.jwt.JwtType;
import io.jans.as.model.util.Base64Util;
import io.jans.as.server.audit.ApplicationAuditLogger;
import io.jans.service.CacheService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.WebApplicationException;
import org.apache.commons.lang3.StringUtils;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.json.JSONObject;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.testng.MockitoTestNGListener;
import org.slf4j.Logger;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Listeners;
import org.testng.annotations.Test;

import java.security.KeyPairGenerator;
import java.security.Security;
import java.security.interfaces.RSAPublicKey;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.jans.as.model.exception.InvalidJwtException;
import io.jans.util.security.SecurityProviderUtility;

import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.testng.Assert.expectThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;

/**
 * @author Yuriy Z
 */
@Listeners(MockitoTestNGListener.class)
public class DpopServiceTest {

    private static final String BASE_ENDPOINT = "https://as.example.org/jans-auth/restv1";
    private static final String TOKEN_PATH = "/jans-auth/restv1/token";
    private static final String TOKEN_ENDPOINT = BASE_ENDPOINT + "/token";
    private static final String MTLS_HOST = "https://mtls.as.example.org";
    private static final String MTLS_TOKEN_ENDPOINT = MTLS_HOST + TOKEN_PATH;

    private static final String ATTESTATION_URI = "https://op.example.org/jans-auth/restv1/attestation";

    @InjectMocks
    private DpopService dpopService;

    @Mock
    private Logger log;

    @Mock
    private AppConfiguration appConfiguration;

    @Mock
    private CacheService cacheService;

    @Mock
    private AbstractCryptoProvider cryptoProvider;

    @Mock
    private ErrorResponseFactory errorResponseFactory;

    @Mock
    private ApplicationAuditLogger applicationAuditLogger;

    @BeforeClass
    public void registerBouncyCastle() {
        SecurityProviderUtility.installBCProvider();
    }

    @Test
    public void validateDpopNonce_whenUseDpopNonceIsFalse_shouldSkipValidation() {
        when(appConfiguration.getDpopUseNonce()).thenReturn(false);

        dpopService.validateDpopNonce(null);
        dpopService.validateDpopNonce("");
    }

    @Test(expectedExceptions = WebApplicationException.class)
    public void validateDpopNonce_whenUseDpopNonceIsTrueAndNoNonce_shouldFail() {
        when(appConfiguration.getDpopUseNonce()).thenReturn(true);

        dpopService.validateDpopNonce(null);
    }

    @Test
    public void validateDpopNonce_whenUseDpopNonceIsTrueAndHasValidNonce_shouldPass() {
        when(appConfiguration.getDpopUseNonce()).thenReturn(true);

        final String nonce = UUID.randomUUID().toString();
        when(cacheService.get("dpop_nonce_" + nonce)).thenReturn(nonce);

        dpopService.validateDpopNonce(nonce);
    }

    @Test
    public void validateDpopNonce_whenUseDpopNonceIsTrueAndHasInvalidNonce_shouldFail() {
        when(appConfiguration.getDpopUseNonce()).thenReturn(true);

        try {
            dpopService.validateDpopNonce("fake");
        } catch (WebApplicationException e) {
            final String newNonce = e.getResponse().getHeaderString(DpopService.DPOP_NONCE);
            assertTrue(StringUtils.isNotBlank(newNonce));
            return;
        }

        fail("No error with DPoP-Nonce header.");
    }

    @Test
    public void validateDpopThumprint_whenExistingDpopThumprintIsMissedAndConfIsFalse_shouldBeValid() {
        when(appConfiguration.getDpopJktForceForAuthorizationCode()).thenReturn(false);

        dpopService.validateDpopThumprint(null, "any");
    }

    @Test(expectedExceptions = WebApplicationException.class)
    public void validateDpopThumprint_whenExistingDpopThumprintIsMissedAndConfIsTrue_shouldRaiseException() {
        when(appConfiguration.getDpopJktForceForAuthorizationCode()).thenReturn(true);

        dpopService.validateDpopThumprint(null, "any");
    }

    @Test(expectedExceptions = WebApplicationException.class)
    public void validateDpopThumprint_whenExistingDpopThumprintDoesNotMatchToActual_shouldRaiseException() {
        when(appConfiguration.getDpopJktForceForAuthorizationCode()).thenReturn(true);

        dpopService.validateDpopThumprint("existing", "request");
    }

    @Test(expectedExceptions = WebApplicationException.class)
    public void validateDpopThumprint_whenExistingDpopThumprintDoesNotMatchToActualAndConfIsFalse_shouldRaiseException() {
        when(appConfiguration.getDpopJktForceForAuthorizationCode()).thenReturn(false);

        dpopService.validateDpopThumprint("existing", "request");
    }

    @Test
    public void validateDpopThumprint_whenExistingDpopThumprintMatchToActual_shouldPass() {
        dpopService.validateDpopThumprint("test", "test");
    }

    @Test
    public void validateDpopThumprintIsPresent_whenDpopIsPresent_shouldPass() {
        when(appConfiguration.getDpopJktForceForAuthorizationCode()).thenReturn(true);

        dpopService.validateDpopThumprintIsPresent("any", "state");
    }

    @Test(expectedExceptions = WebApplicationException.class)
    public void validateDpopThumprintIsPresent_whenDpopIsPresent_shouldRaiseException() {
        when(appConfiguration.getDpopJktForceForAuthorizationCode()).thenReturn(true);

        dpopService.validateDpopThumprintIsPresent(null, "state");
    }

    @Test
    public void validateDpopValuesCount_whenValueIsOne_shouldPass() {
        dpopService.validateDpopValuesCount(new String[]{"one"});
    }

    @Test
    public void validateDpopValuesCount_whenValueIsNull_shouldPass() {
        dpopService.validateDpopValuesCount((String[]) null);
    }

    @Test(expectedExceptions = WebApplicationException.class)
    public void validateDpopValuesCount_whenValuesAreTwo_shouldRaiseException() {
        dpopService.validateDpopValuesCount(new String[]{"one", "two"});
    }

    @Test
    public void isDpopProofForRequest_whenHtmAndHtuMatch_shouldReturnTrue() {
        assertTrue(DpopService.isDpopProofForRequest(dpop("POST", TOKEN_ENDPOINT), request("POST", TOKEN_PATH), BASE_ENDPOINT));
    }

    @Test
    public void isDpopProofForRequest_whenHtuHasExplicitDefaultPort_shouldReturnTrue() {
        assertTrue(DpopService.isDpopProofForRequest(dpop("POST", "https://as.example.org:443" + TOKEN_PATH), request("POST", TOKEN_PATH), BASE_ENDPOINT));
    }

    @Test
    public void isDpopProofForRequest_whenHtmDiffers_shouldReturnFalse() {
        assertFalse(DpopService.isDpopProofForRequest(dpop("GET", TOKEN_ENDPOINT), request("POST", TOKEN_PATH), BASE_ENDPOINT));
    }

    @Test
    public void isDpopProofForRequest_whenHtuPathDiffers_shouldReturnFalse() {
        assertFalse(DpopService.isDpopProofForRequest(dpop("POST", BASE_ENDPOINT + "/userinfo"), request("POST", TOKEN_PATH), BASE_ENDPOINT));
    }

    @Test
    public void isDpopProofForRequest_whenHtuHostDiffers_shouldReturnFalse() {
        assertFalse(DpopService.isDpopProofForRequest(dpop("POST", "https://attacker.example.org" + TOKEN_PATH), request("POST", TOKEN_PATH), BASE_ENDPOINT));
    }

    @Test
    public void isDpopProofForRequest_whenHtuSchemeDiffers_shouldReturnFalse() {
        assertFalse(DpopService.isDpopProofForRequest(dpop("POST", "http://as.example.org" + TOKEN_PATH), request("POST", TOKEN_PATH), BASE_ENDPOINT));
    }

    @Test
    public void isDpopProofForRequest_whenHtuIsMalformed_shouldReturnFalse() {
        assertFalse(DpopService.isDpopProofForRequest(dpop("POST", "https://as.example.org/ bad path"), request("POST", TOKEN_PATH), BASE_ENDPOINT));
    }

    @Test
    public void isDpopProofForRequest_whenHtuIsMissing_shouldReturnFalse() {
        assertFalse(DpopService.isDpopProofForRequest(dpop("POST", null), request("POST", TOKEN_PATH), BASE_ENDPOINT));
    }

    @Test
    public void isDpopProofForRequest_whenRequestIsNull_shouldReturnFalse() {
        assertFalse(DpopService.isDpopProofForRequest(dpop("POST", TOKEN_ENDPOINT), null, BASE_ENDPOINT));
    }

    @Test
    public void isDpopProofForRequest_whenBaseEndpointIsBlank_shouldReturnFalse() {
        assertFalse(DpopService.isDpopProofForRequest(dpop("POST", TOKEN_ENDPOINT), request("POST", TOKEN_PATH), ""));
    }

    @Test
    public void isDpopProofForRequest_whenHtuPathHasEncodedUnreservedChars_shouldReturnTrue() {
        assertTrue(DpopService.isDpopProofForRequest(dpop("POST", BASE_ENDPOINT + "/%74ok%65n"), request("POST", TOKEN_PATH), BASE_ENDPOINT));
    }

    @Test
    public void isDpopProofForRequest_whenRequestPathHasEncodedUnreservedChars_shouldReturnTrue() {
        assertTrue(DpopService.isDpopProofForRequest(dpop("POST", TOKEN_ENDPOINT), request("POST", "/jans-auth/restv1/%74oken"), BASE_ENDPOINT));
    }

    @Test
    public void isDpopProofForRequest_whenEncodedReservedCharsDifferOnlyInHexCase_shouldReturnTrue() {
        assertTrue(DpopService.isDpopProofForRequest(dpop("POST", BASE_ENDPOINT + "/a%2fb"), request("POST", "/jans-auth/restv1/a%2Fb"), BASE_ENDPOINT));
    }

    @Test
    public void isDpopProofForRequest_whenHtuPathHasEncodedSlash_shouldReturnFalse() {
        assertFalse(DpopService.isDpopProofForRequest(dpop("POST", "https://as.example.org/jans-auth/restv1%2Ftoken"), request("POST", TOKEN_PATH), BASE_ENDPOINT));
    }

    @Test
    public void isDpopProofForRequest_whenHtuHasQueryAndFragment_shouldIgnoreThem() {
        assertTrue(DpopService.isDpopProofForRequest(dpop("POST", TOKEN_ENDPOINT + "?x=1#frag"), request("POST", TOKEN_PATH), BASE_ENDPOINT));
    }

    @Test
    public void validateDpop_whenProofMatchesRequest_shouldReturnTrueAndConsumeJti() throws Exception {
        stubValidProofChecks();

        assertTrue(dpopService.validateDpop(validDpop("POST", TOKEN_ENDPOINT), request("POST", TOKEN_PATH)));
        verify(cacheService).putIfAbsent(anyInt(), anyString(), any());
    }

    @Test
    public void validateDpop_whenOnlyHtuDiffers_shouldReturnFalseBeforeReplayCache() throws Exception {
        stubValidProofChecks();

        assertFalse(dpopService.validateDpop(validDpop("POST", "https://attacker.example.org" + TOKEN_PATH), request("POST", TOKEN_PATH)));
        verify(cacheService, never()).get(anyString());
        verify(cacheService, never()).putIfAbsent(anyInt(), anyString(), any());
    }

    @Test
    public void validateDpop_whenOnlyHtmDiffers_shouldReturnFalseBeforeReplayCache() throws Exception {
        stubValidProofChecks();

        assertFalse(dpopService.validateDpop(validDpop("GET", TOKEN_ENDPOINT), request("POST", TOKEN_PATH)));
        verify(cacheService, never()).get(anyString());
        verify(cacheService, never()).putIfAbsent(anyInt(), anyString(), any());
    }

    @Test
    public void isDpopProofForRequest_whenHtuUsesTrustedMtlsAlias_shouldReturnTrue() {
        assertTrue(DpopService.isDpopProofForRequest(dpop("POST", MTLS_TOKEN_ENDPOINT), request("POST", TOKEN_PATH), BASE_ENDPOINT, MTLS_TOKEN_ENDPOINT));
    }

    @Test
    public void isDpopProofForRequest_whenHtuUsesMtlsAliasThatIsNotTrusted_shouldReturnFalse() {
        assertFalse(DpopService.isDpopProofForRequest(dpop("POST", MTLS_TOKEN_ENDPOINT), request("POST", TOKEN_PATH), BASE_ENDPOINT, null));
    }

    @Test
    public void validateDpop_whenHtuUsesConfiguredMtlsTokenEndpoint_shouldReturnTrue() throws Exception {
        stubValidProofChecks();
        when(appConfiguration.getMtlsTokenEndpoint()).thenReturn(MTLS_TOKEN_ENDPOINT);

        assertTrue(dpopService.validateDpop(validDpop("POST", MTLS_TOKEN_ENDPOINT), request("POST", TOKEN_PATH)));
    }

    @Test
    public void validateDpop_whenHtuUsesConfiguredMtlsParEndpoint_shouldReturnTrue() throws Exception {
        stubValidProofChecks();
        when(appConfiguration.getMtlsParEndpoint()).thenReturn(MTLS_HOST + "/jans-auth/restv1/par");

        assertTrue(dpopService.validateDpop(validDpop("POST", MTLS_HOST + "/jans-auth/restv1/par"), request("POST", "/jans-auth/restv1/par")));
    }

    @Test
    public void validateDpop_whenHtuUsesMtlsHostButNoAliasIsConfigured_shouldReturnFalse() throws Exception {
        stubValidProofChecks();

        assertFalse(dpopService.validateDpop(validDpop("POST", MTLS_TOKEN_ENDPOINT), request("POST", TOKEN_PATH)));
        verify(cacheService, never()).putIfAbsent(anyInt(), anyString(), any());
    }

    private void stubValidProofChecks() throws Exception {
        lenient().when(appConfiguration.getBaseEndpoint()).thenReturn(BASE_ENDPOINT);
        lenient().when(appConfiguration.getDpopTimeframe()).thenReturn(60);
        lenient().when(appConfiguration.getDpopUseNonce()).thenReturn(false);
        lenient().when(cacheService.putIfAbsent(anyInt(), anyString(), any())).thenReturn(true);
        lenient().when(cryptoProvider.verifySignature(any(), any(), any(), any(), any(), any())).thenReturn(true);
    }

    private static Jwt validDpop(String htm, String htu) throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        RSAPublicKey publicKey = (RSAPublicKey) generator.generateKeyPair().getPublic();

        Jwt jwt = dpop(htm, htu);
        jwt.getHeader().setJwk(new JSONObject()
                .put("kty", "RSA")
                .put("n", Base64Util.base64urlencodeUnsignedBigInt(publicKey.getModulus()))
                .put("e", Base64Util.base64urlencodeUnsignedBigInt(publicKey.getPublicExponent())));
        jwt.getClaims().setClaim(DPoPJwtPayloadParam.IAT, System.currentTimeMillis() / 1000);
        return jwt;
    }

    private static Jwt dpop(String htm, String htu) {
        Jwt jwt = new Jwt();
        jwt.getHeader().setType(JwtType.DPOP_PLUS_JWT);
        jwt.getHeader().setAlgorithm(SignatureAlgorithm.RS256);
        jwt.getHeader().setJwk(new JSONObject().put("kty", "RSA"));
        jwt.getClaims().setClaim(DPoPJwtPayloadParam.HTM, htm);
        if (htu != null) {
            jwt.getClaims().setClaim(DPoPJwtPayloadParam.HTU, htu);
        }
        jwt.getClaims().setClaim(DPoPJwtPayloadParam.JTI, UUID.randomUUID().toString());
        return jwt;
    }

    private static HttpServletRequest request(String method, String requestUri) {
        HttpServletRequest request = mock(HttpServletRequest.class);
        lenient().when(request.getMethod()).thenReturn(method);
        lenient().when(request.getRequestURI()).thenReturn(requestUri);
        return request;
    }

    @Test
    public void validateDpopForRequest_validProof_returnsProofKeyThumbprint() throws Exception {
        ECKey key = proofKey();
        stubValidProofEnvironment();

        String thumbprint = dpopService.validateDpopForRequest(proof(key, "POST", ATTESTATION_URI, nowSeconds(), "jti-1"), "POST", ATTESTATION_URI);

        assertEquals(thumbprint, key.computeThumbprint().toString());
    }

    @Test
    public void validateDpopForRequest_ignoresQueryAndFragmentOfHtu() throws Exception {
        stubValidProofEnvironment();

        dpopService.validateDpopForRequest(proof(proofKey(), "POST", ATTESTATION_URI + "?a=b#f", nowSeconds(), "jti-2"), "POST", ATTESTATION_URI);
    }

    @Test(expectedExceptions = InvalidJwtException.class)
    public void validateDpopForRequest_wrongMethod_isRejected() throws Exception {
        dpopService.validateDpopForRequest(proof(proofKey(), "GET", ATTESTATION_URI, nowSeconds(), "jti"), "POST", ATTESTATION_URI);
    }

    @Test(expectedExceptions = InvalidJwtException.class)
    public void validateDpopForRequest_proofForAnotherEndpoint_isRejected() throws Exception {
        dpopService.validateDpopForRequest(proof(proofKey(), "POST", "https://op.example.org/jans-auth/restv1/token", nowSeconds(), "jti"),
                "POST", ATTESTATION_URI);
    }

    @Test(expectedExceptions = InvalidJwtException.class)
    public void validateDpopForRequest_staleIat_isRejected() throws Exception {
        when(appConfiguration.getDpopTimeframe()).thenReturn(5);

        dpopService.validateDpopForRequest(proof(proofKey(), "POST", ATTESTATION_URI, nowSeconds() - 600, "jti"), "POST", ATTESTATION_URI);
    }

    @Test(expectedExceptions = InvalidJwtException.class)
    public void validateDpopForRequest_iatInTheFuture_isRejected() throws Exception {
        when(appConfiguration.getDpopTimeframe()).thenReturn(5);

        dpopService.validateDpopForRequest(proof(proofKey(), "POST", ATTESTATION_URI, nowSeconds() + 600, "jti"), "POST", ATTESTATION_URI);
    }

    @Test(expectedExceptions = InvalidJwtException.class)
    public void validateDpopForRequest_replayedJti_isRejected() throws Exception {
        when(appConfiguration.getDpopTimeframe()).thenReturn(5);
        when(cryptoProvider.verifySignature(anyString(), anyString(), any(), any(), any(), any())).thenReturn(true);
        when(cacheService.putIfAbsent(anyInt(), eq("dpop_jti_used"), any())).thenReturn(false);

        dpopService.validateDpopForRequest(proof(proofKey(), "POST", ATTESTATION_URI, nowSeconds(), "used"), "POST", ATTESTATION_URI);
    }

    @Test(expectedExceptions = InvalidJwtException.class)
    public void validateDpopForRequest_badSignature_isRejected() throws Exception {
        when(appConfiguration.getDpopTimeframe()).thenReturn(5);
        when(cryptoProvider.verifySignature(anyString(), anyString(), any(), any(), any(), any())).thenReturn(false);

        dpopService.validateDpopForRequest(proof(proofKey(), "POST", ATTESTATION_URI, nowSeconds(), "jti"), "POST", ATTESTATION_URI);
    }

    @Test
    public void validateDpopForRequest_requiredServerNonceMissing_returnsNonceChallenge() throws Exception {
        when(appConfiguration.getDpopTimeframe()).thenReturn(5);
        when(appConfiguration.getDpopJtiCacheTime()).thenReturn(60);
        when(appConfiguration.getDpopNonceCacheTime()).thenReturn(60);
        when(appConfiguration.getDpopUseNonce()).thenReturn(true);
        when(cryptoProvider.verifySignature(anyString(), anyString(), any(), any(), any(), any())).thenReturn(true);
        when(cacheService.putIfAbsent(anyInt(), anyString(), any())).thenReturn(true);

        WebApplicationException thrown = expectThrows(WebApplicationException.class, () -> dpopService.validateDpopForRequest(
                proof(proofKey(), "POST", ATTESTATION_URI, nowSeconds(), "jti-n"), "POST", ATTESTATION_URI));

        assertEquals(thrown.getResponse().getStatus(), 400);
        assertTrue(StringUtils.isNotBlank(thrown.getResponse().getHeaderString(DpopService.DPOP_NONCE)));
    }

    @Test
    public void validateDpopForRequest_sameProofSubmittedConcurrently_exactlyOneSucceeds() throws Exception {
        stubValidProofEnvironment();
        Map<String, Object> cache = new ConcurrentHashMap<>();
        when(cacheService.putIfAbsent(anyInt(), anyString(), any()))
                .thenAnswer(invocation -> cache.putIfAbsent(invocation.getArgument(1), invocation.getArgument(2)) == null);
        String proof = proof(proofKey(), "POST", ATTESTATION_URI, nowSeconds(), "jti-concurrent");
        int callers = 8;
        ExecutorService executor = Executors.newFixedThreadPool(callers);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Boolean>> results = new ArrayList<>();
            for (int i = 0; i < callers; i++) {
                results.add(executor.submit(() -> {
                    start.await();
                    try {
                        dpopService.validateDpopForRequest(proof, "POST", ATTESTATION_URI);
                        return true;
                    } catch (InvalidJwtException e) {
                        return false;
                    }
                }));
            }
            start.countDown();

            int accepted = 0;
            for (Future<Boolean> result : results) {
                if (result.get()) {
                    accepted++;
                }
            }
            assertEquals(accepted, 1);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test(expectedExceptions = InvalidJwtException.class)
    public void validateDpopForRequest_absentProof_isRejected() throws Exception {
        dpopService.validateDpopForRequest(null, "POST", ATTESTATION_URI);
    }

    @Test
    public void htuMatches_comparesSchemeHostPortAndExactPath() {
        assertTrue(DpopService.htuMatches("https://OP.example.org/a/b?x=1", "https://op.example.org/a/b"));
        assertTrue(DpopService.htuMatches("https://op.example.org:443/a", "https://op.example.org/a"));
        assertFalse(DpopService.htuMatches("https://op.example.org/a/b/", "https://op.example.org/a/b"));
        assertFalse(DpopService.htuMatches("http://op.example.org/a", "https://op.example.org/a"));
        assertFalse(DpopService.htuMatches("https://op.example.org:8443/a", "https://op.example.org/a"));
        assertFalse(DpopService.htuMatches("https://evil.example.org/a", "https://op.example.org/a"));
        assertFalse(DpopService.htuMatches(null, "https://op.example.org/a"));
    }


    private void stubValidProofEnvironment() throws Exception {
        when(appConfiguration.getDpopTimeframe()).thenReturn(5);
        when(appConfiguration.getDpopJtiCacheTime()).thenReturn(60);
        when(appConfiguration.getDpopUseNonce()).thenReturn(false);
        when(cryptoProvider.verifySignature(anyString(), anyString(), any(), any(), any(), any())).thenReturn(true);
        lenient().when(cacheService.putIfAbsent(anyInt(), anyString(), any())).thenReturn(true);
    }

    private static ECKey proofKey() throws Exception {
        return new ECKeyGenerator(Curve.P_256).generate();
    }

    private static long nowSeconds() {
        return System.currentTimeMillis() / 1000;
    }

    private static String proof(ECKey key, String htm, String htu, long iat, String jti) throws Exception {
        JWSHeader header = new JWSHeader.Builder(JWSAlgorithm.ES256).type(new JOSEObjectType("dpop+jwt")).jwk(key.toPublicJWK()).build();
        JWTClaimsSet claims = new JWTClaimsSet.Builder().claim("htm", htm).claim("htu", htu).claim("iat", iat).jwtID(jti).build();
        SignedJWT jwt = new SignedJWT(header, claims);
        jwt.sign(new ECDSASigner(key));
        return jwt.serialize();
    }
}
