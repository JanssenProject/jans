/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.attestation;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;

import org.apache.commons.lang3.StringUtils;
import org.json.JSONObject;

import io.jans.as.model.attestation.AttestationReason;
import io.jans.as.model.attestation.AttestationStatus;
import io.jans.as.model.attestation.KeyBindingStrength;
import io.jans.as.model.configuration.AppConfiguration;
import io.jans.as.model.configuration.AttestationVerifierProfile;
import io.jans.as.server.attestation.tpm.TpmCertifyResult;
import io.jans.as.server.attestation.tpm.TpmCertifyVerifier;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Derives the binding verdict from signed material only (design §9.3a / §9.3b): verifier result valid under the
 * profile, freshness (nonce echoed in the result or in the {@code TPM2_Certify} {@code extraData}), attested key equal
 * to the challenge key, and key custody. Key custody is {@code certified} only when a key certification verifies and
 * its attestation key is bound to the appraised platform; {@code measured_guest} only when the measured-guest binding is
 * independently shown; otherwise {@code none} ({@code binding_unestablished}) and the verdict is
 * {@code contraindicated}. A failed AK binding is never relabelled {@code measured_guest} by default.
 */
@ApplicationScoped
public class CoreBindingEvaluator {

    public static final String KEY_CERTIFICATION = "key_certification";

    @Inject
    private AppConfiguration appConfiguration;

    private final TpmCertifyVerifier tpmCertifyVerifier = new TpmCertifyVerifier();
    private final AkBindingVerifier akBindingVerifier = new AkBindingVerifier();

    public CoreBindingResult evaluate(AttestationVerifierProfile profile, VerifiedResult result, JSONObject evidence,
                                      String challengeNonce, String challengeJkt) {
        CoreBindingResult.Builder builder = CoreBindingResult.builder().status(AttestationStatus.CONTRAINDICATED);
        if (profile == null) {
            return builder.reason(AttestationReason.UNTRUSTED_VERIFIER).detail("No verifier profile").build();
        }
        if (result == null || !result.isValid()) {
            String reason = result != null ? result.getReason() : AttestationReason.UNTRUSTED_VERIFIER;
            return builder.reason(reason).detail(result != null ? result.getDetail() : null).build();
        }

        final JSONObject claims = result.getClaims();
        final byte[] nonceBytes = AttestationUtil.decodeBase64(challengeNonce);
        boolean fresh = false;

        if (StringUtils.isNotBlank(profile.getNonceClaimPath())) {
            String echoed = ClaimPathResolver.resolveString(claims, profile.getNonceClaimPath());
            if (echoed != null) {
                if (!nonceMatches(echoed, challengeNonce, nonceBytes)) {
                    return builder.reason(AttestationReason.NONCE_MISMATCH).detail("Echoed nonce does not equal the challenge nonce").build();
                }
                fresh = true;
            }
        }

        if (StringUtils.isNotBlank(profile.getDebugClaimPath())
                && Boolean.TRUE.equals(ClaimPathResolver.resolveBoolean(claims, profile.getDebugClaimPath()))) {
            return builder.reason(AttestationReason.DEBUG_ENABLED).detail("Platform is debuggable").build();
        }

        KeyBindingStrength strength = KeyBindingStrength.NONE;
        String attestedJkt = null;
        String bindingDetail = null;

        JSONObject keyCertification = evidence != null ? evidence.optJSONObject(KEY_CERTIFICATION) : null;
        if (keyCertification != null) {
            TpmCertifyResult certify = tpmCertifyVerifier.verify(
                    AttestationUtil.decodeBase64(keyCertification.optString("certify_info", null)),
                    AttestationUtil.decodeBase64(keyCertification.optString("signature", null)),
                    AttestationUtil.decodeBase64(keyCertification.optString("key_public", null)),
                    AttestationUtil.decodeBase64(keyCertification.optString("ak_public", null)),
                    nonceBytes, challengeJkt);
            if (!certify.isValid()) {
                builder.attestedJkt(certify.getCertifiedJkt());
                String reason = AttestationReason.INVALID_EVIDENCE.equals(certify.getReason())
                        ? AttestationReason.KEY_NOT_CERTIFIED : certify.getReason();
                return builder.reason(reason).detail(certify.getDetail()).build();
            }
            fresh = true;
            attestedJkt = certify.getCertifiedJkt();
            builder.keyCertified(true);

            AkBindingResult akBinding = akBindingVerifier.verify(profile, evidence, claims, certify.getAttestationKey());
            if (akBinding.isShown()) {
                strength = KeyBindingStrength.CERTIFIED;
            } else {
                bindingDetail = "Attestation key binding not shown: " + akBinding.getDetail();
            }
        }

        if (strength == KeyBindingStrength.NONE && StringUtils.isNotBlank(profile.getKeyClaimPath())) {
            JSONObject keyClaim = ClaimPathResolver.resolveObject(claims, profile.getKeyClaimPath());
            if (keyClaim != null) {
                String claimJkt;
                try {
                    claimJkt = AttestationUtil.thumbprint(keyClaim.toMap());
                } catch (IllegalArgumentException e) {
                    return builder.reason(AttestationReason.KEY_MISMATCH).detail("Attested key claim is not a public JWK").build();
                }
                if (!AttestationUtil.constantTimeEquals(claimJkt, challengeJkt)) {
                    return builder.attestedJkt(claimJkt).reason(AttestationReason.KEY_MISMATCH)
                            .detail("Key named by the verifier result is not the challenge key").build();
                }
                if (fresh) {
                    attestedJkt = claimJkt;
                    strength = KeyBindingStrength.MEASURED_GUEST;
                }
            }
        }

        if (strength == KeyBindingStrength.NONE && StringUtils.isNotBlank(profile.getReportDataClaimPath()) && nonceBytes != null
                && (evidence == null || !evidence.has(AkBindingVerifier.HCL_RUNTIME_DATA))) {
            byte[] reportData = AttestationUtil.decodeFlexible(ClaimPathResolver.resolveString(claims, profile.getReportDataClaimPath()));
            byte[] expected = measuredGuestReportData(nonceBytes, challengeJkt);
            if (reportData != null && reportData.length >= expected.length
                    && MessageDigest.isEqual(Arrays.copyOf(reportData, expected.length), expected)) {
                fresh = true;
                attestedJkt = challengeJkt;
                strength = KeyBindingStrength.MEASURED_GUEST;
            }
        }

        if (!fresh) {
            return builder.reason(AttestationReason.NONCE_MISMATCH).detail("Evidence does not prove freshness for this challenge").build();
        }
        if (strength == KeyBindingStrength.NONE) {
            return builder.attestedJkt(attestedJkt).reason(AttestationReason.BINDING_UNESTABLISHED)
                    .detail(bindingDetail != null ? bindingDetail : "Neither key certification nor measured-guest binding is shown").build();
        }

        KeyBindingStrength declared = KeyBindingStrength.fromString(profile.getKeyBindingStrength());
        if (declared == KeyBindingStrength.NONE) {
            return builder.attestedJkt(attestedJkt).reason(AttestationReason.BINDING_UNESTABLISHED)
                    .detail("Profile '" + profile.getKind() + "' grants no key binding strength").build();
        }
        if (declared == KeyBindingStrength.MEASURED_GUEST && strength == KeyBindingStrength.CERTIFIED) {
            strength = KeyBindingStrength.MEASURED_GUEST;
        }

        builder.attestedJkt(attestedJkt).keyBindingStrength(strength);
        if (profile.isExperimental() && Boolean.TRUE.equals(appConfiguration.getAttestationRejectExperimentalProfiles())) {
            return builder.reason(AttestationReason.EXPERIMENTAL_PROFILE_REFUSED)
                    .detail("Profile '" + profile.getKind() + "' is experimental").build();
        }

        boolean provisional = Boolean.TRUE.equals(profile.getKeyBindingStrengthProvisional())
                || (strength == KeyBindingStrength.CERTIFIED && profile.isExperimental() && !Boolean.TRUE.equals(profile.getAkBindingProven()));
        return builder.status(AttestationStatus.AFFIRMING).provisional(provisional).detail(bindingDetail).build();
    }

    /**
     * Report data of a measured guest that holds the attested key: {@code SHA-256(nonce || jkt)} where {@code nonce} is
     * the decoded challenge nonce and {@code jkt} the ASCII thumbprint.
     */
    public static byte[] measuredGuestReportData(byte[] nonceBytes, String jkt) {
        byte[] jktBytes = jkt.getBytes(StandardCharsets.US_ASCII);
        byte[] input = Arrays.copyOf(nonceBytes, nonceBytes.length + jktBytes.length);
        System.arraycopy(jktBytes, 0, input, nonceBytes.length, jktBytes.length);
        return AttestationUtil.sha256(input);
    }

    private static boolean nonceMatches(String echoed, String nonce, byte[] nonceBytes) {
        if (AttestationUtil.constantTimeEquals(echoed, nonce)) {
            return true;
        }
        byte[] decoded = AttestationUtil.decodeFlexible(echoed);
        return decoded != null && nonceBytes != null && MessageDigest.isEqual(decoded, nonceBytes);
    }
}
