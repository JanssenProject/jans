/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.attestation;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

import java.lang.reflect.Field;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.jans.as.model.attestation.ChallengeState;
import io.jans.as.model.configuration.AppConfiguration;
import io.jans.as.model.configuration.AttestationVerifierProfile;
import io.jans.as.persistence.model.attestation.AttestationAssessment;
import io.jans.as.persistence.model.attestation.AttestationChallenge;
import io.jans.as.persistence.model.attestation.KeyAttestationState;
import io.jans.as.server.auth.DpopService;
import io.jans.as.server.service.ClientService;
import io.jans.as.server.service.external.ExternalAttestationService;
import io.jans.as.server.service.external.context.AttestationContext;
import io.jans.model.SimpleCustomProperty;
import io.jans.model.custom.script.conf.CustomScriptConfiguration;
import io.jans.service.CacheService;

/**
 * Wires the real attestation services over {@link InMemoryEntryManager}. Only the edges are test doubles: the script
 * ({@link #onVerifyEvidence}), the verifier JWKS fetch, the verifier HTTP client, client lookup, client keys and DPoP.
 */
final class AttestationTestFixture {

    static final String LOCAL_KIND = "local";
    static final String EAT_FORMAT = "eat+jwt";

    final MutableClock clock = new MutableClock();
    final InMemoryEntryManager db = new InMemoryEntryManager();
    final AppConfiguration appConfiguration = new AppConfiguration();
    final TestJwtSigner attester = new TestJwtSigner("attester-1");

    final VerifierJwksService jwksService = mock(VerifierJwksService.class);
    final VerifierHttpClient verifierHttpClient = mock(VerifierHttpClient.class);
    final ExternalAttestationService externalAttestationService = mock(ExternalAttestationService.class);
    final ClientService clientService = mock(ClientService.class);
    final ClientKeyResolver clientKeyResolver = mock(ClientKeyResolver.class);
    final DpopService dpopService = mock(DpopService.class);
    final CacheService cacheService = mock(CacheService.class);
    final CustomScriptConfiguration script = mock(CustomScriptConfiguration.class);
    final Map<String, SimpleCustomProperty> scriptAttributes = new HashMap<>();

    final AttestationStore store = new AttestationStore();
    final AttestationChallengeService challengeService = new AttestationChallengeService();
    final KeyGenerationService keyGenerationService = new KeyGenerationService();
    final KeyAttestationStateService keyStateService = new KeyAttestationStateService();
    final AttestationResultVerifier resultVerifier = new AttestationResultVerifier();
    final CoreBindingEvaluator coreBindingEvaluator = new CoreBindingEvaluator();
    final AttestationService service = new AttestationService();

    AttestationEvidenceSink evidenceSink = new NoOpAttestationEvidenceSink();
    private volatile Consumer<AttestationContext> scriptBehavior = context -> { };

    AttestationTestFixture() {
        Logger log = LoggerFactory.getLogger(AttestationTestFixture.class);
        appConfiguration.setIssuer("https://op.example.org");
        appConfiguration.setBaseEndpoint("https://op.example.org/jans-auth/restv1");
        appConfiguration.setAttestationVerifierProfiles(new ArrayList<>(Collections.singletonList(localProfile())));

        set(store, "log", log);
        set(store, "entryManager", db.getMock());

        set(challengeService, "log", log);
        set(challengeService, "appConfiguration", appConfiguration);
        set(challengeService, "store", store);
        challengeService.setClock(clock);

        set(keyGenerationService, "log", log);
        set(keyGenerationService, "store", store);

        set(keyStateService, "log", log);
        set(keyStateService, "appConfiguration", appConfiguration);
        set(keyStateService, "store", store);
        keyStateService.setClock(clock);

        set(resultVerifier, "log", log);
        set(resultVerifier, "appConfiguration", appConfiguration);
        set(resultVerifier, "verifierJwksService", jwksService);
        set(coreBindingEvaluator, "appConfiguration", appConfiguration);

        set(service, "log", log);
        set(service, "appConfiguration", appConfiguration);
        set(service, "store", store);
        set(service, "challengeService", challengeService);
        set(service, "keyGenerationService", keyGenerationService);
        set(service, "keyStateService", keyStateService);
        set(service, "resultVerifier", resultVerifier);
        set(service, "coreBindingEvaluator", coreBindingEvaluator);
        set(service, "externalAttestationService", externalAttestationService);
        set(service, "verifierHttpClient", verifierHttpClient);
        set(service, "clientService", clientService);
        set(service, "clientKeyResolver", clientKeyResolver);
        set(service, "dpopService", dpopService);
        set(service, "cacheService", cacheService);
        set(service, "evidenceSink", (AttestationEvidenceSink) (operationId, assessment) -> evidenceSink.stage(operationId, assessment));
        service.setClock(clock);

        lenient().when(jwksService.getJwks(LocalProfile.JWKS_URI)).thenReturn(attester.publicJwks());
        scriptAttributes.put(AttestationContext.VERIFIER_KIND_ATTRIBUTE, new SimpleCustomProperty(AttestationContext.VERIFIER_KIND_ATTRIBUTE, LOCAL_KIND));
        lenient().when(script.getConfigurationAttributes()).thenReturn(scriptAttributes);
        lenient().when(script.getName()).thenReturn("attestation_test");
        lenient().when(externalAttestationService.findScriptForFormat(anyString())).thenReturn(script);
        lenient().when(externalAttestationService.executeCreateChallenge(any(), any())).thenReturn(true);
        lenient().when(externalAttestationService.executeVerifyEvidence(any(), any())).thenAnswer(invocation -> {
            AttestationContext context = invocation.getArgument(1);
            try {
                scriptBehavior.accept(context);
            } catch (VerifierUnavailableException e) {
                return ExternalAttestationService.VerifyOutcome.VERIFIER_UNAVAILABLE;
            } catch (ScriptRejects e) {
                return ExternalAttestationService.VerifyOutcome.REJECTED;
            } catch (RuntimeException e) {
                return ExternalAttestationService.VerifyOutcome.SCRIPT_ERROR;
            }
            return context.isVerifierUnavailable() ? ExternalAttestationService.VerifyOutcome.VERIFIER_UNAVAILABLE
                    : ExternalAttestationService.VerifyOutcome.APPRAISED;
        });
        lenient().doAnswer(invocation -> null).when(externalAttestationService).executeModifyResponse(any(), any(), any());
        onVerifyEvidence(context -> context.getResult().setStatus("affirming"));
    }

    void onVerifyEvidence(Consumer<AttestationContext> behavior) {
        this.scriptBehavior = behavior;
    }

    static AttestationVerifierProfile localProfile() {
        AttestationVerifierProfile profile = new AttestationVerifierProfile();
        profile.setKind(LOCAL_KIND);
        profile.setJwksUri(LocalProfile.JWKS_URI);
        profile.setIssuers(Collections.singletonList(LocalProfile.ISSUER));
        profile.setEvidenceFormats(Collections.singletonList(EAT_FORMAT));
        profile.setEvidenceIsResult(true);
        profile.setNonceClaimPath("eat_nonce");
        profile.setKeyClaimPath("cnf.jwk");
        profile.setPlatform("software-only");
        profile.setKeyBindingStrength("measured_guest");
        return profile;
    }

    /**
     * An EAT signed by the test attester naming {@code key} and echoing {@code nonce}.
     */
    String eat(String nonce, java.security.PublicKey key) {
        long now = clock.millis() / 1000;
        return attester.sign(new JSONObject()
                .put("iss", LocalProfile.ISSUER)
                .put("iat", now)
                .put("exp", now + 300)
                .put("eat_nonce", nonce)
                .put("measurements", "sha256:test")
                .put("cnf", new JSONObject().put("jwk", new JSONObject(TpmTestSupport.jwk(key).toJSONObject()))));
    }

    JSONObject challengeRequest(java.security.PublicKey key, String clientId) {
        JSONObject request = new JSONObject().put("attested_key", new JSONObject(TpmTestSupport.jwk(key).toJSONObject()));
        if (clientId != null) {
            request.put("client_id", clientId);
        }
        return request;
    }

    JSONObject attestRequest(String challengeId, String evidence, java.security.PublicKey key, String clientId) {
        JSONObject request = new JSONObject()
                .put("challenge_id", challengeId)
                .put("evidence", evidence)
                .put("evidence_format", EAT_FORMAT)
                .put("attested_key", new JSONObject(TpmTestSupport.jwk(key).toJSONObject()));
        if (clientId != null) {
            request.put("client_id", clientId);
        }
        return request;
    }

    AttestationChallenge challenge(String challengeId) {
        return db.get(store.challengeDn(challengeId), AttestationChallenge.class);
    }

    ChallengeState challengeState(String challengeId) {
        return ChallengeState.fromString(challenge(challengeId).getState());
    }

    List<AttestationAssessment> assessments() {
        return db.all(AttestationAssessment.class);
    }

    KeyAttestationState keyState(String clientId, String jkt) {
        return db.get(store.keyStateDn(clientId, jkt), KeyAttestationState.class);
    }

    /**
     * Seeds the authoritative state of {@code (clientId, jkt)} as an enrollment would.
     */
    KeyAttestationState seedKeyState(String clientId, String jkt, String status, long generation) {
        AttestationAssessment assessment = new AttestationAssessment();
        assessment.setId("att_seed_" + generation);
        assessment.setClientId(clientId);
        assessment.setJkt(jkt);
        assessment.setStatus(status);
        assessment.setAppraisedAt(new java.util.Date(clock.millis()));
        assessment.getAttributes().setAppraisalGeneration(generation);
        assessment.getAttributes().setExpiresAt(clock.millis() + 900_000L);
        keyStateService.initialize(clientId, jkt, assessment);
        return keyState(clientId, jkt);
    }

    static void set(Object target, String fieldName, Object value) {
        for (Class<?> type = target.getClass(); type != null; type = type.getSuperclass()) {
            try {
                Field field = type.getDeclaredField(fieldName);
                field.setAccessible(true);
                field.set(target, value);
                return;
            } catch (NoSuchFieldException e) {
                // look in the superclass
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
        }
        throw new IllegalArgumentException("No field " + fieldName + " on " + target.getClass());
    }

    /**
     * Thrown by a script behavior to make {@code verifyEvidence} return {@code false}.
     */
    static final class ScriptRejects extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    static final class LocalProfile {
        static final String ISSUER = "https://attester.example.org";
        static final String JWKS_URI = ISSUER + "/jwks";

        private LocalProfile() {
        }
    }

    /**
     * Clock that tests move forward explicitly.
     */
    static final class MutableClock extends Clock {
        private volatile long millis = System.currentTimeMillis();

        void advanceSeconds(long seconds) {
            millis += seconds * 1000L;
        }

        @Override
        public long millis() {
            return millis;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }
}
