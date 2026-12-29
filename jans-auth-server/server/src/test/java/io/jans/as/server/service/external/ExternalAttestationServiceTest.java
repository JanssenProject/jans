/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.service.external;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertSame;
import static org.testng.Assert.assertTrue;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

import org.json.JSONObject;
import org.slf4j.LoggerFactory;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import io.jans.as.model.configuration.AppConfiguration;
import io.jans.as.server.attestation.VerifierUnavailableException;
import io.jans.as.server.service.external.context.AttestationContext;
import io.jans.model.SimpleCustomProperty;
import io.jans.model.custom.script.conf.CustomScriptConfiguration;
import io.jans.model.custom.script.model.CustomScript;
import io.jans.model.custom.script.type.attestation.AttestationType;
import io.jans.service.custom.script.CustomScriptManager;

public class ExternalAttestationServiceTest {

    private ExternalAttestationService service;
    private AppConfiguration appConfiguration;
    private CustomScriptManager customScriptManager;
    private CustomScriptConfiguration eatScript;
    private CustomScriptConfiguration azureScript;
    private AttestationType eatType;
    private AttestationContext context;

    @BeforeMethod
    public void setUp() throws Exception {
        service = new ExternalAttestationService();
        appConfiguration = new AppConfiguration();
        customScriptManager = mock(CustomScriptManager.class);
        eatType = mock(AttestationType.class);
        eatScript = script("eat_script", 20, "eat+jwt", eatType);
        azureScript = script("azure_script", 10, "azure-cvm-sev-snp+json, tpm2-quote+json", mock(AttestationType.class));
        context = mock(AttestationContext.class);

        Map<String, CustomScriptConfiguration> byName = new HashMap<>();
        byName.put("eat_script", eatScript);
        byName.put("azure_script", azureScript);
        set("log", LoggerFactory.getLogger(ExternalAttestationServiceTest.class));
        set("appConfiguration", appConfiguration);
        set("customScriptManager", customScriptManager);
        set("customScriptConfigurations", Arrays.asList(eatScript, azureScript));
        set("customScriptConfigurationsNameMap", byName);
    }

    @Test
    public void findScriptForFormat_picksScriptListingTheFormat() {
        assertSame(service.findScriptForFormat("eat+jwt"), eatScript);
        assertSame(service.findScriptForFormat("tpm2-quote+json"), azureScript);
    }

    @Test
    public void findScriptForFormat_unknownOrBlankFormat_returnsNull() {
        assertNull(service.findScriptForFormat("gcp-confidential-space+jwt"));
        assertNull(service.findScriptForFormat(null));
    }

    @Test
    public void findScriptForFormat_triesScriptsInLevelOrder() {
        CustomScriptConfiguration lowLevelEat = script("low_eat", 1, "eat+jwt", mock(AttestationType.class));
        set("customScriptConfigurations", Arrays.asList(eatScript, lowLevelEat));

        assertSame(service.findScriptForFormat("eat+jwt"), lowLevelEat);
    }

    @Test
    public void findScriptForFormat_pinnedScriptIsUsedOnlyForItsFormats() {
        appConfiguration.setAttestationScriptName("azure_script");

        assertSame(service.findScriptForFormat("azure-cvm-sev-snp+json"), azureScript);
        assertNull(service.findScriptForFormat("eat+jwt"));
    }

    @Test
    public void executeVerifyEvidence_true_isAppraised() {
        when(eatType.verifyEvidence(context)).thenReturn(true);

        assertEquals(service.executeVerifyEvidence(eatScript, context), ExternalAttestationService.VerifyOutcome.APPRAISED);
    }

    @Test
    public void executeVerifyEvidence_false_isRejected() {
        when(eatType.verifyEvidence(context)).thenReturn(false);

        assertEquals(service.executeVerifyEvidence(eatScript, context), ExternalAttestationService.VerifyOutcome.REJECTED);
    }

    @Test
    public void executeVerifyEvidence_verifierUnavailable_isNoVerdict() {
        when(eatType.verifyEvidence(context)).thenThrow(new VerifierUnavailableException("timeout"));

        assertEquals(service.executeVerifyEvidence(eatScript, context), ExternalAttestationService.VerifyOutcome.VERIFIER_UNAVAILABLE);
    }

    @Test
    public void executeVerifyEvidence_scriptSwallowedVerifierFailure_isStillVerifierUnavailable() {
        when(eatType.verifyEvidence(context)).thenReturn(false);
        when(context.isVerifierUnavailable()).thenReturn(true);

        assertEquals(service.executeVerifyEvidence(eatScript, context), ExternalAttestationService.VerifyOutcome.VERIFIER_UNAVAILABLE);
    }

    @Test
    public void executeVerifyEvidence_scriptError_isRecordedAndNoVerdict() {
        when(eatType.verifyEvidence(context)).thenThrow(new IllegalStateException("bug"));

        assertEquals(service.executeVerifyEvidence(eatScript, context), ExternalAttestationService.VerifyOutcome.SCRIPT_ERROR);
        verify(customScriptManager).saveScriptError(any(), any());
    }

    @Test
    public void executeCreateChallenge_withoutScriptAllows_andErrorRefuses() {
        assertTrue(service.executeCreateChallenge(null, context));

        when(eatType.createChallenge(context)).thenThrow(new IllegalStateException("bug"));
        assertFalse(service.executeCreateChallenge(eatScript, context));
    }

    @Test
    public void executeModifyResponse_scriptErrorDoesNotFailTheResponse() {
        doThrow(new IllegalStateException("bug")).when(eatType).modifyResponse(any(), any());

        service.executeModifyResponse(eatScript, new JSONObject(), context);

        verify(customScriptManager).saveScriptError(any(), any());
    }

    private static CustomScriptConfiguration script(String name, int level, String formats, AttestationType type) {
        CustomScriptConfiguration script = mock(CustomScriptConfiguration.class);
        Map<String, SimpleCustomProperty> attributes = new HashMap<>();
        attributes.put("formats", new SimpleCustomProperty("formats", formats));
        lenient().when(script.getName()).thenReturn(name);
        lenient().when(script.getLevel()).thenReturn(level);
        lenient().when(script.getConfigurationAttributes()).thenReturn(attributes);
        lenient().when(script.getExternalType()).thenReturn(type);
        lenient().when(script.getCustomScript()).thenReturn(new CustomScript());
        return script;
    }

    private void set(String fieldName, Object value) {
        for (Class<?> type = service.getClass(); type != null; type = type.getSuperclass()) {
            try {
                Field field = type.getDeclaredField(fieldName);
                field.setAccessible(true);
                field.set(service, value);
                return;
            } catch (NoSuchFieldException e) {
                // superclass
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
        }
        throw new IllegalArgumentException(fieldName);
    }
}
