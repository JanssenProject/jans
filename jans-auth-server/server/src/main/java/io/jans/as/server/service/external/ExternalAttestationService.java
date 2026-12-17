/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.service.external;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

import org.apache.commons.lang3.StringUtils;
import org.json.JSONObject;

import io.jans.as.model.configuration.AppConfiguration;
import io.jans.as.server.attestation.VerifierUnavailableException;
import io.jans.as.server.service.external.context.AttestationContext;
import io.jans.model.SimpleCustomProperty;
import io.jans.model.custom.script.CustomScriptType;
import io.jans.model.custom.script.conf.CustomScriptConfiguration;
import io.jans.model.custom.script.type.attestation.AttestationType;
import io.jans.service.custom.script.ExternalScriptService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;

/**
 * Runs the {@code attestation} interception script. The script is selected by {@code attestationScriptName}; when that
 * is not set, enabled scripts are tried in {@code level} order until one lists the evidence format in its
 * {@code formats} attribute.
 */
@ApplicationScoped
public class ExternalAttestationService extends ExternalScriptService {

    public static final String FORMATS_ATTRIBUTE = "formats";

    private static final long serialVersionUID = -6231598744372615437L;

    @Inject
    private transient AppConfiguration appConfiguration;

    public ExternalAttestationService() {
        super(CustomScriptType.ATTESTATION);
    }

    /**
     * Outcome of {@code verifyEvidence}.
     */
    public enum VerifyOutcome {
        /** The script appraised the evidence (its policy verdict is on the context result). */
        APPRAISED,
        /** The script returned {@code false}: evidence rejected outright. */
        REJECTED,
        /** The platform verifier could not be reached: no verdict. */
        VERIFIER_UNAVAILABLE,
        /** The script failed: no verdict. */
        SCRIPT_ERROR
    }

    public CustomScriptConfiguration findScriptForFormat(String evidenceFormat) {
        if (StringUtils.isBlank(evidenceFormat)) {
            return null;
        }

        final String scriptName = appConfiguration.getAttestationScriptName();
        if (StringUtils.isNotBlank(scriptName)) {
            CustomScriptConfiguration pinned = getCustomScriptConfigurationByName(scriptName);
            if (pinned != null && handlesFormat(pinned, evidenceFormat)) {
                return pinned;
            }
            log.debug("Attestation script '{}' is not available or does not handle format '{}'", scriptName, evidenceFormat);
            return null;
        }

        final List<CustomScriptConfiguration> scripts = getCustomScriptConfigurations();
        if (scripts == null || scripts.isEmpty()) {
            return null;
        }
        List<CustomScriptConfiguration> ordered = new ArrayList<>(scripts);
        ordered.sort(Comparator.comparingInt(CustomScriptConfiguration::getLevel));
        for (CustomScriptConfiguration script : ordered) {
            if (handlesFormat(script, evidenceFormat)) {
                return script;
            }
        }
        return null;
    }

    static boolean handlesFormat(CustomScriptConfiguration script, String evidenceFormat) {
        if (script.getConfigurationAttributes() == null) {
            return false;
        }
        SimpleCustomProperty formats = script.getConfigurationAttributes().get(FORMATS_ATTRIBUTE);
        if (formats == null || StringUtils.isBlank(formats.getValue2())) {
            return false;
        }
        return Arrays.stream(formats.getValue2().split(",")).map(String::trim).anyMatch(evidenceFormat::equals);
    }

    /**
     * @return {@code false} when the script refuses the challenge request
     */
    public boolean executeCreateChallenge(CustomScriptConfiguration script, AttestationContext context) {
        if (script == null) {
            return true;
        }
        try {
            AttestationType type = (AttestationType) script.getExternalType();
            boolean result = type.createChallenge(context);
            context.throwWebApplicationExceptionIfSet();
            return result;
        } catch (WebApplicationException e) {
            throw e;
        } catch (Exception e) {
            log.error(e.getMessage(), e);
            saveScriptError(script.getCustomScript(), e);
            return false;
        }
    }

    public void executeModifyChallengeResponse(CustomScriptConfiguration script, JSONObject response, AttestationContext context) {
        if (script == null) {
            return;
        }
        try {
            AttestationType type = (AttestationType) script.getExternalType();
            type.modifyChallengeResponse(response, context);
            context.throwWebApplicationExceptionIfSet();
        } catch (WebApplicationException e) {
            throw e;
        } catch (Exception e) {
            log.error(e.getMessage(), e);
            saveScriptError(script.getCustomScript(), e);
        }
    }

    public VerifyOutcome executeVerifyEvidence(CustomScriptConfiguration script, AttestationContext context) {
        try {
            log.trace("Executing 'verifyEvidence', script: {}, format: {}", script.getName(), context.getEvidenceFormat());
            AttestationType type = (AttestationType) script.getExternalType();
            boolean result = type.verifyEvidence(context);
            if (context.isVerifierUnavailable()) {
                return VerifyOutcome.VERIFIER_UNAVAILABLE;
            }
            return result ? VerifyOutcome.APPRAISED : VerifyOutcome.REJECTED;
        } catch (VerifierUnavailableException e) {
            return VerifyOutcome.VERIFIER_UNAVAILABLE;
        } catch (Exception e) {
            if (context.isVerifierUnavailable()) {
                return VerifyOutcome.VERIFIER_UNAVAILABLE;
            }
            log.error(e.getMessage(), e);
            saveScriptError(script.getCustomScript(), e);
            return VerifyOutcome.SCRIPT_ERROR;
        }
    }

    public void executeModifyResponse(CustomScriptConfiguration script, JSONObject response, AttestationContext context) {
        if (script == null) {
            return;
        }
        try {
            AttestationType type = (AttestationType) script.getExternalType();
            type.modifyResponse(response, context);
        } catch (Exception e) {
            log.error(e.getMessage(), e);
            saveScriptError(script.getCustomScript(), e);
        }
    }
}
