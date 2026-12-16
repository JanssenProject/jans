/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.attestation;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.util.Arrays;
import java.util.Collections;

import org.json.JSONArray;
import org.json.JSONObject;

import io.jans.as.model.configuration.AttestationVerifierProfile;

/**
 * Simulated Azure Attestation (MAA) for an Azure confidential VM (SEV-SNP with vTPM). It plays the platform: a software
 * RSA attestation key (the vTPM AK), a decoy {@code HCLTransferKey} (an encryption key that also appears in the runtime
 * data), HCL runtime data whose SHA-256 is the SNP report data, a {@code TPM2_Certify} of the agent key, and a signed
 * MAA-shaped verifier result. Claim names mirror Microsoft's documented MAA SEV-SNP result.
 */
final class MaaSimulator {

    static final String ISSUER = "https://maa.simulator.example.org";
    static final String JWKS_URI = ISSUER + "/certs";
    static final String VERIFIER_ENDPOINT = ISSUER + "/attest/SevSnpVm";
    static final String FORMAT = "azure-cvm-sev-snp+json";
    static final String MEASUREMENT = "c9e4a1f0d2b3";

    final TestJwtSigner verifierSigner = new TestJwtSigner("maa-sim-1");
    final KeyPair ak = TpmTestSupport.rsaKeyPair();
    final KeyPair transferKey = TpmTestSupport.rsaKeyPair();

    AttestationVerifierProfile profile() {
        AttestationVerifierProfile profile = new AttestationVerifierProfile();
        profile.setKind("azure-maa");
        profile.setJwksUri(JWKS_URI);
        profile.setIssuers(Collections.singletonList(ISSUER));
        profile.setVerifierEndpoints(Collections.singletonList(ISSUER + "/attest"));
        profile.setEvidenceFormats(Collections.singletonList(FORMAT));
        profile.setMeasurementClaimPath("x-ms-sevsnpvm-launchmeasurement");
        profile.setDebugClaimPath("x-ms-sevsnpvm-is-debuggable");
        profile.setReportDataClaimPath("x-ms-sevsnpvm-reportdata");
        profile.setAkClaimPath("x-ms-runtime.keys");
        profile.setAkBindingMethods(Collections.singletonList(AttestationVerifierProfile.AK_BINDING_RUNTIME_DATA_COMMITMENT));
        profile.setPlatform("azure-cvm-sev-snp");
        profile.setKeyBindingStrength("certified");
        profile.setKeyBindingStrengthProvisional(true);
        profile.setAkBindingProven(false);
        profile.setMaturity(AttestationVerifierProfile.MATURITY_EXPERIMENTAL);
        return profile;
    }

    Scenario scenario(byte[] nonce) {
        return new Scenario(nonce);
    }

    /**
     * One attestation of the simulated VM. Fields can be altered to build must-fail vectors.
     */
    final class Scenario {
        final byte[] nonce;
        KeyPair appKey = TpmTestSupport.ecKeyPair();
        KeyPair certifySigner = ak;
        long certifySignerAttributes = TpmTestSupport.AK_ATTRIBUTES;
        long appKeyAttributes = TpmTestSupport.APP_KEY_ATTRIBUTES;
        byte[] certifyExtraData;
        boolean akInRuntimeData = true;
        boolean debuggable = false;
        String measurement = MEASUREMENT;
        byte[] reportDataOverride;
        long expiresInSeconds = 300;

        Scenario(byte[] nonce) {
            this.nonce = nonce;
            this.certifyExtraData = nonce;
        }

        String appJkt() {
            return TpmTestSupport.jkt(appKey.getPublic());
        }

        byte[] runtimeData() {
            JSONArray keys = new JSONArray();
            if (akInRuntimeData) {
                keys.put(new JSONObject(TpmTestSupport.jwk(ak.getPublic()).toJSONObject()).put("kid", "HCLAkPub").put("key_ops", new JSONArray().put("sign")));
            }
            keys.put(new JSONObject(TpmTestSupport.jwk(transferKey.getPublic()).toJSONObject()).put("kid", "HCLTransferKey")
                    .put("key_ops", new JSONArray().put("encrypt")));
            JSONObject runtime = new JSONObject()
                    .put("keys", keys)
                    .put("vm-configuration", new JSONObject().put("secure-boot", true).put("tpm-enabled", true));
            return runtime.toString().getBytes(StandardCharsets.UTF_8);
        }

        JSONObject evidence() {
            TpmTestSupport.Certification certification = TpmTestSupport.certify(certifyExtraData, appKey, appKeyAttributes,
                    certifySigner, certifySignerAttributes);
            return new JSONObject()
                    .put("snp_report", AttestationUtil.base64Url("simulated-snp-report".getBytes(StandardCharsets.UTF_8)))
                    .put("hcl_runtime_data", AttestationUtil.base64Url(runtimeData()))
                    .put("vcek_chain", AttestationUtil.base64Url("simulated-vcek-chain".getBytes(StandardCharsets.UTF_8)))
                    .put("key_certification", certification.toJson());
        }

        JSONObject resultClaims() {
            byte[] reportData = reportDataOverride != null ? reportDataOverride
                    : Arrays.copyOf(AttestationUtil.sha256(runtimeData()), 64);
            long now = System.currentTimeMillis() / 1000;
            return new JSONObject()
                    .put("iss", ISSUER)
                    .put("iat", now)
                    .put("nbf", now)
                    .put("exp", now + expiresInSeconds)
                    .put("x-ms-attestation-type", "sevsnpvm")
                    .put("x-ms-sevsnpvm-launchmeasurement", measurement)
                    .put("x-ms-sevsnpvm-is-debuggable", debuggable)
                    .put("x-ms-sevsnpvm-reportdata", hex(reportData))
                    .put("x-ms-runtime", new JSONObject(new String(runtimeData(), StandardCharsets.UTF_8)));
        }

        String resultJwt() {
            return verifierSigner.sign(resultClaims());
        }
    }

    static String hex(byte[] bytes) {
        StringBuilder builder = new StringBuilder();
        for (byte b : bytes) {
            builder.append(String.format("%02x", b));
        }
        return builder.toString();
    }
}
