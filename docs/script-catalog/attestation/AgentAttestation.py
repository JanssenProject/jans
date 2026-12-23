# Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
# Copyright (c) 2026, Janssen Project
#
# Reference attestation script for the attestation endpoint (/attestation/challenge, /attestation).
#
# The script decides POLICY only: it calls the platform verifier (delegated kinds), hands the verifier
# result to the server core, and applies the measurement / debug policy to the claims the core verified.
# Binding facts (verifier signature and issuer, nonce, attested key, TPM2_Certify chain) are always
# verified by the core against the server-configured attestationVerifierProfiles entry named by
# 'verifier_kind'; the final verdict is min(core, script), so this script can lower a verdict but never
# raise it.
#
# Configuration attributes:
#   formats                 comma separated evidence_format values handled, e.g. "eat+jwt"
#   verifier_kind           name of an attestationVerifierProfiles entry: local | azure-maa | intel-ta
#   verifier_url            platform verifier attestation URL (azure-maa, intel-ta); must be listed in the
#                           profile's verifierEndpoints
#   verifier_api_key        API key for verifiers that need one (intel-ta); never logged
#   verifier_timeout_ms     outbound call timeout, default 5000
#   allowed_measurements    comma separated allowlist; empty means "record, do not enforce" -> warning
#   policy_version          echoed into the verdict
#   require_debug_disabled  true | false (default true)

from io.jans.model.custom.script.type.attestation import AttestationType
from org.json import JSONObject



class Attestation(AttestationType):

    def __init__(self, currentTimeMillis):
        self.currentTimeMillis = currentTimeMillis

    def init(self, customScript, configurationAttributes):
        print "Attestation. Initializing ..."
        self.verifierKind = self.attribute(configurationAttributes, "verifier_kind", "local")
        self.verifierUrl = self.attribute(configurationAttributes, "verifier_url", None)
        self.verifierApiKey = self.attribute(configurationAttributes, "verifier_api_key", None)
        self.timeoutMs = int(self.attribute(configurationAttributes, "verifier_timeout_ms", "5000"))
        self.policyVersion = self.attribute(configurationAttributes, "policy_version", None)
        self.requireDebugDisabled = self.attribute(configurationAttributes, "require_debug_disabled", "true").lower() == "true"
        measurements = self.attribute(configurationAttributes, "allowed_measurements", "")
        self.allowedMeasurements = [m.strip() for m in measurements.split(",") if m.strip() != ""]
        print "Attestation. Initialized, verifier_kind: %s" % self.verifierKind
        return True

    def destroy(self, configurationAttributes):
        print "Attestation. Destroyed"
        return True

    def getApiVersion(self):
        return 11

    def createChallenge(self, context):
        return True

    def modifyChallengeResponse(self, responseAsJsonObject, context):
        return True

    def verifyEvidence(self, context):
        result = context.getResult()
        result.setPolicyVersion(self.policyVersion)

        if self.verifierKind == "azure-maa":
            if not self.callAzureAttestation(context):
                return False
        elif self.verifierKind == "intel-ta":
            if not self.callIntelTrustAuthority(context):
                return False
        # verifier_kind=local: the evidence itself (eat+jwt) is the result, verified by core
        # because the 'local' profile declares evidenceIsResult=true

        if not context.verifyResult():
            print "Attestation. Verifier result does not verify under the server profile"
            result.setStatus("contraindicated")
            result.addReason("untrusted_verifier")
            return True

        profile = context.getVerifierProfile()
        claims = context.getVerifiedResultClaims()
        measurement = self.claim(claims, profile.getMeasurementClaimPath() if profile.getMeasurementClaimPath() else "measurements")
        result.setMeasurement(measurement)
        result.setPlatform(profile.getPlatform())

        if self.requireDebugDisabled and profile.getDebugClaimPath():
            debuggable = self.claim(claims, profile.getDebugClaimPath())
            if debuggable is not None and str(debuggable).lower() == "true":
                result.setStatus("contraindicated")
                result.addReason("debug_enabled")
                return True

        if len(self.allowedMeasurements) == 0:
            result.setStatus("warning")
            result.addReason("measurement_policy_not_configured")
            return True

        if measurement in self.allowedMeasurements:
            result.setStatus("affirming")
        else:
            result.setStatus("contraindicated")
            result.addReason("measurement_not_allowed")
        return True

    def modifyResponse(self, responseAsJsonObject, context):
        return True

    def callAzureAttestation(self, context):
        # Azure Attestation SEV-SNP VM endpoint: the raw SNP report and the HCL runtime data (which carries
        # the vTPM AK). The verifier returns {"token": "<AttestationResultJWT>"}.
        evidence = context.getEvidenceJson()
        if evidence is None or self.verifierUrl is None:
            return False
        request = JSONObject()
        request.put("report", evidence.optString("snp_report"))
        runtimeData = JSONObject()
        runtimeData.put("data", evidence.optString("hcl_runtime_data"))
        runtimeData.put("dataType", "JSON")
        request.put("runtimeData", runtimeData)
        response = context.callVerifier(self.verifierUrl, request.toString(), context.newHeaders(), self.timeoutMs)
        if not response.isSuccess():
            print "Attestation. Azure Attestation rejected the evidence, status: %s" % response.getStatus()
            context.getResult().setStatus("contraindicated")
            context.getResult().addReason("untrusted_verifier")
            return True
        context.getResult().setVerifierResultJwt(JSONObject(response.getBody()).optString("token"))
        context.getResult().setVerifier(self.verifierUrl)
        return True

    def callIntelTrustAuthority(self, context):
        evidence = context.getEvidenceJson()
        if evidence is None or self.verifierUrl is None:
            return False
        headers = context.newHeaders()
        if self.verifierApiKey is not None:
            headers.put("x-api-key", self.verifierApiKey)
        response = context.callVerifier(self.verifierUrl, evidence.toString(), headers, self.timeoutMs)
        if not response.isSuccess():
            context.getResult().setStatus("contraindicated")
            context.getResult().addReason("untrusted_verifier")
            return True
        context.getResult().setVerifierResultJwt(JSONObject(response.getBody()).optString("token"))
        context.getResult().setVerifier(self.verifierUrl)
        return True

    def claim(self, claims, path):
        if claims is None or path is None:
            return None
        current = claims
        for segment in path.split("."):
            if current is None or not current.has(segment):
                return None
            current = current.opt(segment)
        if current is None:
            return None
        return str(current)

    def attribute(self, configurationAttributes, name, default):
        if configurationAttributes.containsKey(name):
            value = configurationAttributes.get(name).getValue2()
            if value is not None and value != "":
                return value
        return default
