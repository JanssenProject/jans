/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2025, Janssen Project
 */
package io.jans.as.server.service;

import io.jans.as.model.crypto.AbstractCryptoProvider;
import io.jans.as.model.jwk.Algorithm;
import io.jans.as.server.model.config.ConfigurationFactory;
import io.jans.service.cdi.util.CdiUtil;
import org.json.JSONObject;
import org.mockito.MockedStatic;
import org.testng.annotations.Test;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.testng.Assert.assertSame;

public class ServerCryptoProviderTest {

    @Test
    public void generateKey_whenKeyLengthNotSpecified_shouldDelegateWithDefaultRsaKeyLength() throws Exception {
        AbstractCryptoProvider delegate = mock(AbstractCryptoProvider.class);
        JSONObject generated = new JSONObject();
        Long expiration = System.currentTimeMillis() + 60 * 60 * 1000L;
        when(delegate.generateKey(Algorithm.RS256, expiration, 3072)).thenReturn(generated);

        try (MockedStatic<CdiUtil> cdiUtil = mockStatic(CdiUtil.class)) {
            cdiUtil.when(() -> CdiUtil.bean(ConfigurationFactory.class)).thenReturn(mock(ConfigurationFactory.class));

            ServerCryptoProvider provider = new ServerCryptoProvider(delegate);
            JSONObject result = provider.generateKey(Algorithm.RS256, expiration);

            assertSame(result, generated);
            verify(delegate).generateKey(Algorithm.RS256, expiration, AbstractCryptoProvider.DEFAULT_RSA_KEY_LENGTH);
        }
    }
}
