package io.jans.as.server.auth;

import io.jans.as.model.configuration.AppConfiguration;
import io.jans.as.model.crypto.AbstractCryptoProvider;
import io.jans.as.model.crypto.signature.SignatureAlgorithm;
import io.jans.as.model.error.ErrorResponseFactory;
import io.jans.as.model.jwt.DPoPJwtPayloadParam;
import io.jans.as.model.jwt.Jwt;
import io.jans.as.model.jwt.JwtType;
import io.jans.as.server.audit.ApplicationAuditLogger;
import io.jans.service.CacheService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.WebApplicationException;
import org.apache.commons.lang3.StringUtils;
import org.json.JSONObject;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.testng.MockitoTestNGListener;
import org.slf4j.Logger;
import org.testng.annotations.Listeners;
import org.testng.annotations.Test;

import java.util.UUID;

import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

/**
 * @author Yuriy Z
 */
@Listeners(MockitoTestNGListener.class)
public class DpopServiceTest {

    private static final String BASE_ENDPOINT = "https://as.example.org/jans-auth/restv1";
    private static final String TOKEN_PATH = "/jans-auth/restv1/token";
    private static final String TOKEN_ENDPOINT = BASE_ENDPOINT + "/token";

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
    public void validateDpop_whenHtuDoesNotMatchRequest_shouldReturnFalseWithoutConsumingJti() {
        when(appConfiguration.getBaseEndpoint()).thenReturn(BASE_ENDPOINT);

        assertFalse(dpopService.validateDpop(dpop("POST", "https://attacker.example.org" + TOKEN_PATH), request("POST", TOKEN_PATH)));
        verify(cacheService, never()).put(anyInt(), anyString(), any());
    }

    @Test
    public void validateDpop_whenHtmDoesNotMatchRequest_shouldReturnFalseWithoutConsumingJti() {
        when(appConfiguration.getBaseEndpoint()).thenReturn(BASE_ENDPOINT);

        assertFalse(dpopService.validateDpop(dpop("GET", TOKEN_ENDPOINT), request("POST", TOKEN_PATH)));
        verify(cacheService, never()).put(anyInt(), anyString(), any());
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
}
