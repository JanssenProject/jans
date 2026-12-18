package io.jans.as.server.auth;

import io.jans.as.model.configuration.AppConfiguration;
import io.jans.as.model.crypto.AbstractCryptoProvider;
import io.jans.as.model.error.ErrorResponseFactory;
import io.jans.as.server.audit.ApplicationAuditLogger;
import io.jans.service.CacheService;
import jakarta.ws.rs.WebApplicationException;
import org.apache.commons.lang3.StringUtils;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.testng.MockitoTestNGListener;
import org.slf4j.Logger;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Listeners;
import org.testng.annotations.Test;

import java.util.UUID;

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
import static org.mockito.Mockito.when;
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

    private static final String ATTESTATION_URI = "https://op.example.org/jans-auth/restv1/attestation";

    @BeforeClass
    public void installSecurityProvider() {
        SecurityProviderUtility.installBCProvider();
    }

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
        when(cacheService.get("dpop_jti_used")).thenReturn(new Object());

        dpopService.validateDpopForRequest(proof(proofKey(), "POST", ATTESTATION_URI, nowSeconds(), "used"), "POST", ATTESTATION_URI);
    }

    @Test(expectedExceptions = InvalidJwtException.class)
    public void validateDpopForRequest_badSignature_isRejected() throws Exception {
        when(appConfiguration.getDpopTimeframe()).thenReturn(5);
        when(cryptoProvider.verifySignature(anyString(), anyString(), any(), any(), any(), any())).thenReturn(false);

        dpopService.validateDpopForRequest(proof(proofKey(), "POST", ATTESTATION_URI, nowSeconds(), "jti"), "POST", ATTESTATION_URI);
    }

    @Test(expectedExceptions = InvalidJwtException.class)
    public void validateDpopForRequest_requiredServerNonceMissing_isRejected() throws Exception {
        when(appConfiguration.getDpopTimeframe()).thenReturn(5);
        when(appConfiguration.getDpopJtiCacheTime()).thenReturn(60);
        when(appConfiguration.getDpopNonceCacheTime()).thenReturn(60);
        when(appConfiguration.getDpopUseNonce()).thenReturn(true);
        when(cryptoProvider.verifySignature(anyString(), anyString(), any(), any(), any(), any())).thenReturn(true);

        dpopService.validateDpopForRequest(proof(proofKey(), "POST", ATTESTATION_URI, nowSeconds(), "jti-n"), "POST", ATTESTATION_URI);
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
