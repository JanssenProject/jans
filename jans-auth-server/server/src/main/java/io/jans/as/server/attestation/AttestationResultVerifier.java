/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.attestation;

import java.text.ParseException;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;

import org.apache.commons.lang3.StringUtils;
import org.json.JSONException;
import org.json.JSONObject;
import org.slf4j.Logger;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSVerifier;
import com.nimbusds.jose.crypto.factories.DefaultJWSVerifierFactory;
import com.nimbusds.jose.jwk.AsymmetricJWK;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

import io.jans.as.model.attestation.AttestationReason;
import io.jans.as.model.configuration.AppConfiguration;
import io.jans.as.model.configuration.AttestationVerifierProfile;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Verifies a platform verifier result JWT (or, for {@code local} profiles, the attester-signed EAT) under a
 * server-configured verifier profile: algorithm allowlist, signature against the profile JWKS only, {@code iss} in the
 * profile issuers, {@code exp} / {@code nbf} with clock skew. Script-supplied keys are never used.
 */
@ApplicationScoped
public class AttestationResultVerifier {

    public static final List<String> DEFAULT_ALGORITHMS = Collections.unmodifiableList(Arrays.asList(
            "RS256", "RS384", "RS512", "ES256", "ES384", "ES512", "PS256", "PS384", "PS512"));

    @Inject
    private Logger log;

    @Inject
    private AppConfiguration appConfiguration;

    @Inject
    private VerifierJwksService verifierJwksService;

    public AttestationVerifierProfile findProfile(String kind) {
        if (StringUtils.isBlank(kind)) {
            return null;
        }
        for (AttestationVerifierProfile profile : appConfiguration.getAttestationVerifierProfiles()) {
            if (kind.equals(profile.getKind())) {
                return profile;
            }
        }
        return null;
    }

    /**
     * @throws VerifierUnavailableException the profile JWKS cannot be obtained (no verdict implied)
     */
    public VerifiedResult verify(AttestationVerifierProfile profile, String jwt, long nowMillis) {
        if (profile == null) {
            return VerifiedResult.invalid(AttestationReason.UNTRUSTED_VERIFIER, "No verifier profile");
        }
        if (StringUtils.isBlank(profile.getJwksUri())) {
            return VerifiedResult.invalid(AttestationReason.UNTRUSTED_VERIFIER,
                    "Profile '" + profile.getKind() + "' has no jwksUri; its evidence needs a verifier adapter that is not available");
        }
        if (StringUtils.isBlank(jwt)) {
            return VerifiedResult.invalid(AttestationReason.UNTRUSTED_VERIFIER, "No verifier result");
        }

        final SignedJWT signedJwt;
        final JWTClaimsSet claimsSet;
        final JSONObject claims;
        try {
            signedJwt = SignedJWT.parse(jwt);
            claimsSet = signedJwt.getJWTClaimsSet();
            claims = new JSONObject(signedJwt.getPayload().toString());
        } catch (ParseException | JSONException e) {
            return VerifiedResult.invalid(AttestationReason.UNTRUSTED_VERIFIER, "Verifier result is not a signed JWT");
        }

        final JWSAlgorithm alg = signedJwt.getHeader().getAlgorithm();
        final List<String> allowed = profile.getAllowedAlgs().isEmpty() ? DEFAULT_ALGORITHMS : profile.getAllowedAlgs();
        if (alg == null || !allowed.contains(alg.getName()) || !DEFAULT_ALGORITHMS.contains(alg.getName())) {
            return VerifiedResult.invalid(AttestationReason.UNTRUSTED_VERIFIER, "Verifier result algorithm is not allowed: " + alg);
        }

        final JWKSet jwks = verifierJwksService.getJwks(profile.getJwksUri());
        if (jwks == null) {
            throw new VerifierUnavailableException("Verifier JWKS is not available for profile " + profile.getKind());
        }
        if (!verifySignature(signedJwt, jwks)) {
            return VerifiedResult.invalid(AttestationReason.UNTRUSTED_VERIFIER, "Verifier result signature does not verify under the profile JWKS");
        }

        final String issuer = claimsSet.getIssuer();
        if (issuer == null || !profile.getIssuers().contains(issuer)) {
            return VerifiedResult.invalid(AttestationReason.UNTRUSTED_VERIFIER, "Verifier result issuer is not allowed: " + issuer);
        }

        final long skewMillis = appConfiguration.getAttestationClockSkewSeconds() * 1000L;
        final Date exp = claimsSet.getExpirationTime();
        if (exp != null && nowMillis > exp.getTime() + skewMillis) {
            return VerifiedResult.invalid(AttestationReason.EVIDENCE_EXPIRED, "Verifier result is expired");
        }
        final Date nbf = claimsSet.getNotBeforeTime();
        if (nbf != null && nowMillis + skewMillis < nbf.getTime()) {
            return VerifiedResult.invalid(AttestationReason.EVIDENCE_EXPIRED, "Verifier result is not yet valid");
        }

        return VerifiedResult.valid(claims, issuer);
    }

    /**
     * Signature-only check of {@code jwt} against {@code jwksUri} (script diagnostics). Not a binding decision.
     */
    public boolean verifySignatureOnly(String jwt, String jwksUri) {
        try {
            SignedJWT signedJwt = SignedJWT.parse(jwt);
            JWSAlgorithm alg = signedJwt.getHeader().getAlgorithm();
            if (alg == null || !DEFAULT_ALGORITHMS.contains(alg.getName())) {
                return false;
            }
            JWKSet jwks = verifierJwksService.getJwks(jwksUri);
            return jwks != null && verifySignature(signedJwt, jwks);
        } catch (ParseException e) {
            return false;
        }
    }

    private boolean verifySignature(SignedJWT signedJwt, JWKSet jwks) {
        final String kid = signedJwt.getHeader().getKeyID();
        final DefaultJWSVerifierFactory factory = new DefaultJWSVerifierFactory();
        for (JWK jwk : jwks.getKeys()) {
            if (kid != null && !kid.equals(jwk.getKeyID())) {
                continue;
            }
            if (!(jwk instanceof AsymmetricJWK) || jwk.isPrivate()) {
                continue;
            }
            try {
                JWSVerifier verifier = factory.createJWSVerifier(signedJwt.getHeader(), ((AsymmetricJWK) jwk).toPublicKey());
                if (signedJwt.verify(verifier)) {
                    return true;
                }
            } catch (JOSEException | RuntimeException e) {
                log.trace("Verifier result key {} did not verify: {}", jwk.getKeyID(), e.getMessage());
            }
        }
        return false;
    }

    public void setAppConfiguration(AppConfiguration appConfiguration) {
        this.appConfiguration = appConfiguration;
    }

    public void setVerifierJwksService(VerifierJwksService verifierJwksService) {
        this.verifierJwksService = verifierJwksService;
    }

    public void setLog(Logger log) {
        this.log = log;
    }
}
