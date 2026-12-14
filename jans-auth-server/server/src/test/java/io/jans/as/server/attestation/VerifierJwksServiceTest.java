/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.attestation;

import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;

import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.testng.MockitoTestNGListener;
import org.slf4j.Logger;
import org.testng.annotations.Listeners;
import org.testng.annotations.Test;

import com.nimbusds.jose.jwk.JWKSet;

@Listeners(MockitoTestNGListener.class)
public class VerifierJwksServiceTest {

    private static final String URI = "https://verifier.example.org/certs";

    @InjectMocks
    private VerifierJwksService service;

    @Mock
    private Logger log;

    @Mock
    private VerifierHttpClient verifierHttpClient;

    private final TestJwtSigner signer = new TestJwtSigner("k1");

    @Test
    public void getJwks_fetchesOnceAndCaches() {
        when(verifierHttpClient.get(URI, VerifierHttpClient.DEFAULT_TIMEOUT_MS))
                .thenReturn(new VerifierHttpClient.VerifierResponse(200, signer.publicJwks().toString()));

        JWKSet first = service.getJwks(URI);
        JWKSet second = service.getJwks(URI);

        assertEquals(first.getKeys().size(), 1);
        assertEquals(second.getKeys().get(0).getKeyID(), "k1");
        verify(verifierHttpClient, times(1)).get(anyString(), anyInt());
    }

    @Test
    public void getJwks_neverReturnsPrivateKeyMaterial() {
        when(verifierHttpClient.get(URI, VerifierHttpClient.DEFAULT_TIMEOUT_MS))
                .thenReturn(new VerifierHttpClient.VerifierResponse(200, new JWKSet(signer.getKey()).toString(false)));

        assertFalse(service.getJwks(URI).getKeys().get(0).isPrivate());
    }

    @Test
    public void getJwks_failureWithoutCachedSet_returnsNull() {
        when(verifierHttpClient.get(URI, VerifierHttpClient.DEFAULT_TIMEOUT_MS)).thenThrow(new VerifierUnavailableException("down"));

        assertNull(service.getJwks(URI));
    }

    @Test
    public void getJwks_nonSuccessOrGarbage_returnsNull() {
        when(verifierHttpClient.get(URI, VerifierHttpClient.DEFAULT_TIMEOUT_MS))
                .thenReturn(new VerifierHttpClient.VerifierResponse(404, ""))
                .thenReturn(new VerifierHttpClient.VerifierResponse(200, "not json"));

        assertNull(service.getJwks(URI));
        service.clear();
        assertNull(service.getJwks(URI));
    }
}
