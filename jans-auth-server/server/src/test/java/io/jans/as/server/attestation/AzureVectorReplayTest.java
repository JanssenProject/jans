/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.attestation;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.testng.Assert.assertEquals;

import java.io.IOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import org.json.JSONObject;
import org.slf4j.LoggerFactory;
import org.testng.SkipException;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.jwk.JWKSet;

import io.jans.as.model.configuration.AppConfiguration;
import io.jans.as.model.configuration.AttestationVerifierProfile;

/**
 * Replays captured Azure Attestation vectors (real confidential VM evidence and MAA results) through core's binding
 * checks. Vectors live in {@code src/test/resources/attestation/vectors/azure/*.json}; the format is described under
 * "Captured Azure vectors" in {@code docs/janssen-server/auth-server/endpoints/attestation.md}. Skipped when no vector is
 * present. Positive and must-fail vectors are what promote the Azure profile from {@code experimental} to {@code validated}.
 */
public class AzureVectorReplayTest {

    private static final String VECTOR_DIR = "attestation/vectors/azure";

    @Test(dataProvider = "vectors")
    public void replay_capturedVector_matchesExpectedVerdict(String name, JSONObject vector) throws Exception {
        if (vector == null) {
            throw new SkipException("No captured Azure attestation vectors in " + VECTOR_DIR);
        }
        AttestationVerifierProfile profile = new ObjectMapper().readValue(vector.getJSONObject("profile").toString(), AttestationVerifierProfile.class);
        AppConfiguration appConfiguration = new AppConfiguration();
        VerifierJwksService jwksService = mock(VerifierJwksService.class);
        when(jwksService.getJwks(anyString())).thenReturn(JWKSet.parse(vector.getJSONObject("verifier_jwks").toString()));

        AttestationResultVerifier resultVerifier = new AttestationResultVerifier();
        resultVerifier.setAppConfiguration(appConfiguration);
        resultVerifier.setVerifierJwksService(jwksService);
        resultVerifier.setLog(LoggerFactory.getLogger(AzureVectorReplayTest.class));
        CoreBindingEvaluator evaluator = new CoreBindingEvaluator();
        AttestationTestFixture.set(evaluator, "appConfiguration", appConfiguration);

        VerifiedResult verified = resultVerifier.verify(profile, vector.getString("verifier_result"), vector.getLong("appraised_at_millis"));
        CoreBindingResult result = evaluator.evaluate(profile, verified, vector.getJSONObject("evidence"),
                vector.getString("nonce"), vector.getString("attested_jkt"));

        assertEquals(result.getStatus().getValue(), vector.getString("expected_status"), name + ": " + result);
        assertEquals(result.getKeyBindingStrength().getValue(), vector.getString("expected_key_binding_strength"), name + ": " + result);
    }

    @DataProvider(name = "vectors")
    public Object[][] vectors() throws IOException, URISyntaxException {
        URL directory = getClass().getClassLoader().getResource(VECTOR_DIR);
        List<Object[]> vectors = new ArrayList<>();
        if (directory != null) {
            Path path = Paths.get(directory.toURI());
            try (DirectoryStream<Path> files = Files.newDirectoryStream(path, "*.json")) {
                for (Path file : files) {
                    vectors.add(new Object[]{file.getFileName().toString(),
                            new JSONObject(new String(Files.readAllBytes(file), StandardCharsets.UTF_8))});
                }
            }
        }
        if (vectors.isEmpty()) {
            vectors.add(new Object[]{"none", null});
        }
        return vectors.toArray(new Object[0][]);
    }
}
