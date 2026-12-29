/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.configapi.service.auth;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

import java.util.Base64;
import java.util.Date;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.jans.ads.model.Deployment;
import io.jans.orm.PersistenceEntryManager;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.slf4j.Logger;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

public class AgamaDeploymentsServiceTest {

    @Mock
    private PersistenceEntryManager entryManager;
    @Mock
    private Logger logger;
    @InjectMocks
    private AgamaDeploymentsService service;

    @DataProvider
    public Object[][] storageModes() {
        return new Object[][] { { "sql", false }, { "sql", true }, { "ldap", false } };
    }

    @Test(dataProvider = "storageModes")
    public void storesUploadedArchiveForTheSelectedBackend(String backend, boolean redeploy) throws Exception {
        try (AutoCloseable mocks = MockitoAnnotations.openMocks(this)) {
            when(entryManager.getPersistenceType(anyString())).thenReturn(backend);
            if (redeploy) {
                Deployment existing = new Deployment();
                existing.setDn("jansId=existing,ou=deployments,ou=agama,o=jans");
                existing.setFinishedAt(new Date());
                existing.setAssets("b2xk");
                when(entryManager.find(anyString(), eq(Deployment.class), any(String[].class)))
                        .thenReturn(existing);
            }

            byte[] archive = { 0, (byte) 0xff, 1 };
            assertTrue(service.createDeploymentTask("project", archive, false));

            ArgumentCaptor<Deployment> captor = ArgumentCaptor.forClass(Deployment.class);
            if (redeploy) {
                verify(entryManager).merge(captor.capture());
            } else {
                verify(entryManager).persist(captor.capture());
            }
            Deployment deployment = captor.getValue();
            assertNull(deployment.getFinishedAt());
            if ("sql".equals(backend)) {
                assertEquals(deployment.getBinaryAssets(), archive);
                assertNull(deployment.getAssets());
                assertFalse(new ObjectMapper().valueToTree(deployment).has("binaryAssets"));
            } else {
                assertNull(deployment.getBinaryAssets());
                assertEquals(Base64.getDecoder().decode(deployment.getAssets()), archive);
            }
        }
    }
}
