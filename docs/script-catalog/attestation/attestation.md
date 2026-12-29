---
tags:
  - administration
  - developer
  - script-catalog
  - attestation
---

# Attestation Custom Script

The attestation script appraises hardware evidence (TPM / TEE) presented to the
[attestation endpoint](../../janssen-server/auth-server/endpoints/attestation.md). It is the only component of the
server that talks to a platform verifier, such as Azure Attestation or Intel Trust Authority.

The script makes **policy** decisions only. These checks are always done by the server core, against the
`attestationVerifierProfiles` entry that the script's `verifier_kind` specifies:

- the verifier result signature and issuer;
- the challenge nonce;
- the attested key;
- the `TPM2_Certify` key certification.

The final verdict is `min(core verdict, script verdict)`. A script can lower a verdict but never raise it. The script
result API has no setters for binding facts.

## When This Script Runs

| Method | Endpoint | When |
|--------|----------|------|
| `createChallenge` | `POST /attestation/challenge` | After the challenge is built and before it is stored. Return `False` to refuse the request; nothing is stored then. |
| `modifyChallengeResponse` | `POST /attestation/challenge` | Before the response is returned. |
| `verifyEvidence` | `POST /attestation` | After core validated the challenge and the attested key. Mandatory. |
| `modifyResponse` | `POST /attestation` | Before a verdict (HTTP 200) is returned. |

Script selection:

- If `attestationScriptName` is set, that script is used for the evidence formats it lists.
- Otherwise, enabled scripts are tried in `level` order until one lists the request's `evidence_format` in its
  `formats` attribute.

## Interface

The script implements
[AttestationType](https://github.com/JanssenProject/jans/blob/main/jans-core/script/src/main/java/io/jans/model/custom/script/type/attestation/AttestationType.java).
The Python class name must be `Attestation`.

| Method header | Description |
|:-----|:------|
| `def createChallenge(self, context)` | Optional hook. Return `False` to refuse the challenge request. |
| `def modifyChallengeResponse(self, responseAsJsonObject, context)` | Add or remove members of the challenge response (`org.json.JSONObject`). |
| `def verifyEvidence(self, context)` | Appraise the evidence and fill `context.getResult()`. Return `False` to reject the evidence outright (`contraindicated`, reason `script_rejected`). |
| `def modifyResponse(self, responseAsJsonObject, context)` | Add or remove members of the `/attestation` response. |

### `context` ([AttestationContext](https://github.com/JanssenProject/jans/blob/main/jans-auth-server/server/src/main/java/io/jans/as/server/service/external/context/AttestationContext.java))

| Member | Description |
|--------|-------------|
| `getChallenge()` | Read-only challenge: `getNonce()`, `getJkt()`, `getClientId()`, `getPurpose()` |
| `getClient()` | The client that `client_id` references, or `None` before enrollment |
| `getEvidenceFormat()`, `getEvidenceRaw()`, `getEvidenceJson()`, `getEvidenceJwt()` | The raw evidence |
| `callVerifier(url, body, headers, timeoutMs)` | POST to the platform verifier. Rules: HTTPS only; the destination must match a `verifierEndpoints` entry of a profile; redirects are not followed; the response size is bounded. Throws `VerifierUnavailableException`, which the endpoint answers with `503 verifier_unavailable` and keeps the challenge for a retry. |
| `newHeaders()` | An empty header map for `callVerifier` |
| `verifyResult()` | Hands `getResult().getVerifierResultJwt()` to core. If the profile sets `evidenceIsResult`, the evidence JWT is handed over instead. Core verifies it under the profile. Returns `True` when it is valid. |
| `getVerifiedResultClaims()` | A copy of the verified claims. `None` before a successful `verifyResult()`. |
| `getVerifierProfile()` | The profile that `verifier_kind` specifies |
| `thumbprint(jwkJson)`, `cacheGet(key)`, `cachePut(key, value, seconds)` | Helpers |
| `getResult()` | The script verdict. Setters: `setStatus("affirming" \| "warning" \| "contraindicated")`, `setVerifierResultJwt`, `setPlatform`, `setMeasurement`, `setPolicyVersion`, `setVerifier`, `addReason`, `setLifetimeSeconds` (can only shorten), `putClaim` |

## Configuration Attributes of the Reference Script

| Attribute | Description |
|-----------|-------------|
| `formats` | Comma-separated `evidence_format` values handled, for example `eat+jwt` or `azure-cvm-sev-snp+json` |
| `verifier_kind` | Name of an `attestationVerifierProfiles` entry: `local`, `azure-maa` or `intel-ta` |
| `verifier_url` | Platform verifier attestation URL (`azure-maa`, `intel-ta`). It must be in the profile's `verifierEndpoints`. |
| `verifier_api_key` | Credential for verifiers that need one (Intel Trust Authority). Never logged. |
| `verifier_timeout_ms` | Outbound call timeout, default `5000` |
| `allowed_measurements` | Comma-separated allowlist. Empty means "record, do not enforce", which gives `warning`. |
| `policy_version` | Echoed in the verdict |
| `require_debug_disabled` | `true` (default) refuses a debuggable platform |

## Sample Scripts

- [AgentAttestation.py](AgentAttestation.py): reference script. It supports `local` (`eat+jwt`, appraised
  in-process), `azure-maa` and `intel-ta`.
- [samples/local-eat-profile.json](samples/local-eat-profile.json): `attestationVerifierProfiles` entry for `eat+jwt`.
- [samples/azure-maa-profile.json](samples/azure-maa-profile.json): profile for a real Azure Attestation instance.
- [samples/azure-simulated-profile.json](samples/azure-simulated-profile.json): the same profile pointed at a
  simulated verifier, for testing without Azure.
- [samples/azure-cvm-agent.sh](samples/azure-cvm-agent.sh): agent-side helper that produces evidence on an Azure
  confidential VM with `tpm2-tools`.
