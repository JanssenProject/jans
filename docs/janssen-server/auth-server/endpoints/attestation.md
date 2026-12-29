---
tags:
- administration
- auth-server
- attestation
- endpoint
---

# Attestation Endpoint

The attestation endpoint appraises hardware evidence (TPM / TEE) for an agent key and records the verdict. It is the
first step of hardware-anchored agent identity:

1. An agent generates a non-exportable key `K` in its TPM or TEE.
1. The agent proves to Janssen Server that `K` lives in an approved platform.
1. Later steps, client registration and token issuance, rely on the stored verdict.

The endpoint follows the RATS roles of [RFC 9334](https://datatracker.ietf.org/doc/html/rfc9334):

- The hardware is the **attester**.
- Azure Attestation, Intel Trust Authority or the server itself is the **verifier**.
- Janssen Server is the **relying party**, and it stores an **assessment** of the evidence.

Verdicts use the EAR status vocabulary ([draft-ietf-rats-ar4si](https://datatracker.ietf.org/doc/draft-ietf-rats-ar4si/)).

The agent never talks to the platform verifier. Only the server does, from the
[attestation script](../../../script-catalog/attestation/attestation.md).

## Flow

```mermaid
sequenceDiagram
    autonumber
    participant TEE as TPM / TEE
    participant Agent as Agent
    participant AS as Janssen Server /attestation
    participant Script as attestation script
    participant Verifier as Platform verifier

    Agent->>AS: POST /attestation/challenge { attested_key: K.public }
    AS-->>Agent: { challenge_id, nonce, expires_in }
    Agent->>TEE: evidence over nonce + TPM2_Certify(K, qualifyingData = nonce)
    TEE-->>Agent: raw evidence
    Agent->>AS: POST /attestation { challenge_id, evidence, evidence_format, attested_key }
    AS->>Script: verifyEvidence(context)
    Script->>Verifier: raw evidence
    Verifier-->>Script: AttestationResultJWT
    Note over AS: core verifies the result under the server profile, the nonce,<br/>the attested key and the key certification; status = min(core, script)
    AS-->>Agent: { attestation_id, status, expires_at, ... }
```

The challenge is single use and bound to `K`. Evidence about another key, or over another nonce, is
`contraindicated`.

## Enabling the Endpoint

1. Enable the `attestation` [feature flag](../../reference/json/feature-flags/janssenauthserver-feature-flags.md).
1. Configure at least one entry in `attestationVerifierProfiles`. See the
   [samples](../../../script-catalog/attestation/samples/local-eat-profile.json).
1. Enable an attestation script whose `formats` attribute lists the evidence formats you accept. Set its
   `verifier_kind` to the profile `kind`.

The endpoint requires SQL persistence (MySQL or PostgreSQL), because each verdict is committed in one database
transaction. On other persistence backends the endpoint answers `503`.

## `POST /attestation/challenge`

Request (`application/json`):

| Member | Required | Description |
|--------|----------|-------------|
| `attested_key` | yes | Public JWK of `K`, or its RFC 7638 SHA-256 thumbprint. Private or symmetric keys are rejected. |
| `client_id` | no | Re-attestation of an existing client. The key must be one of the client's registered keys. |
| `purpose` | no | `enroll` (default without `client_id`) or `issue` (default with `client_id`) |

Response `200`:

```json
{
  "challenge_id": "Qm9vbGVhbi1jaGFsbGVuZ2U",
  "nonce": "qH3kZ9n8...",
  "expires_in": 300,
  "evidence_formats_supported": ["azure-cvm-sev-snp+json", "tpm2-quote+json", "eat+jwt"]
}
```

The nonce is 256 random bits, base64url. Errors (`400`): `invalid_request`, `invalid_client`, `key_not_registered`.

## `POST /attestation`

Request (`application/json`):

| Member | Required | Description |
|--------|----------|-------------|
| `challenge_id` | yes | From `/attestation/challenge`. It is consumed when a verdict is stored. |
| `evidence` | yes | Raw hardware evidence: a JSON object (`azure-cvm-sev-snp+json`, `tpm2-quote+json`) or a compact JWT (`eat+jwt`). Its size is limited by `attestationMaxEvidenceBytes`. |
| `evidence_format` | yes | One of `attestationEvidenceFormatsSupported` |
| `attested_key` | yes | Must have the same thumbprint as the challenge key |
| `client_id` | when the challenge has one | Must equal the challenge `client_id` |

Response `200` (for **every** verdict; the verdict is the payload):

```json
{
  "attestation_id": "att_7b1eZ...",
  "status": "affirming",
  "attested_jkt": "9XKt...",
  "platform": "azure-cvm-sev-snp",
  "measurement": "c9e4...",
  "policy_version": "agent-policy-1",
  "appraised_at": 1790000000,
  "expires_at": 1790000900,
  "verifier": "https://<instance>.attest.azure.net",
  "verifier_result_digest": "sha256:...",
  "key_binding_strength": "certified",
  "key_binding_strength_provisional": false,
  "reasons": []
}
```

| `status` | Meaning |
|----------|---------|
| `affirming` | Evidence verified, the key is bound to the hardware, and every policy check passed |
| `warning` | Evidence verified and the key is bound, but policy could not be fully applied (for example, no measurement allowlist is configured) |
| `contraindicated` | Evidence rejected. `reasons` carries stable codes: `nonce_mismatch`, `key_mismatch`, `key_not_certified`, `untrusted_verifier`, `measurement_not_allowed`, `debug_enabled`, `evidence_expired`, `binding_unestablished`, `experimental_profile_refused`, `script_rejected` |

`key_binding_strength` says how strongly the evidence proves that the private half of `K` lives in the hardware:

- `certified`: a hardware attestation key certified `K` as non-exportable (`TPM2_Certify`), and that attestation key
  is shown to belong to the appraised platform.
- `measured_guest`: a measured, trusted guest image reports that it holds `K`.
- `none`: key custody was not established. The verdict is then `contraindicated` with `binding_unestablished`. A
  failed attestation-key binding is never downgraded to `measured_guest` automatically.

`key_binding_strength_provisional` is `true` when the profile marks its key binding strength as provisional
(`keyBindingStrengthProvisional`), or when an experimental profile grants `certified` without a proven attestation-key
binding (`akBindingProven`). Treat a provisional `certified` as weaker than a validated one. Set
`attestationRejectExperimentalProfiles=true` to refuse verdicts from experimental profiles.

Errors:

- `400 invalid_challenge`, with `reason` set to `challenge_unknown`, `challenge_used`, `challenge_expired` or
  `challenge_in_progress`. For the other reasons the server tries to store a fresh challenge. If it is stored, the error
  also contains its `challenge_id`, `nonce` and `expires_in`, so the agent can retry in one round trip. Check for
  `challenge_id` before you retry with these values. For `challenge_unknown` the fresh challenge is created from the
  request's `attested_key` and `client_id`, and only if they pass the same checks as `POST /attestation/challenge`
  (known client, registered key, `createChallenge` script).
- `400 invalid_request`
- `400 unsupported_evidence_format`
- `400 evidence_too_large`
- `503 verifier_unavailable`: the connection to the platform verifier failed or timed out. The same applies when the
  verifier answers with a redirect, a `5xx` or a `429`. No verdict is implied. The challenge is kept, so the agent can
  resubmit the same evidence, up to `attestationChallengeMaxRetries` times. The outage is still recorded as an
  assessment with status `none`.

`500` is never used for a verdict.

## Proof of Possession and Who Can Change a Client's State

Each `(client_id, key)` has one authoritative attestation state. A verdict from a submission that includes a
`client_id` overwrites that state only when both of these are true:

- The request carries a valid `DPoP` proof (RFC 9449) signed by `K`, with `htm=POST` and
  `htu=<issuer>/jans-auth/restv1/attestation`.
- `K` is a registered key of the client.

Without that proof the verdict is stored as evidence only. A third party who knows a client's public identifiers
therefore cannot knock the agent offline with a forged negative verdict.

When `dpopUseNonce` is enabled and the proof has no server nonce, or a stale one, the endpoint returns `400` with
`use_dpop_nonce` or `use_new_dpop_nonce` and a fresh `DPoP-Nonce` header. The challenge stays `pending`, so the agent
can resubmit the same evidence with a new proof that contains the nonce.

Each challenge gets a per-key generation number when it is issued. The state keeps the verdict with the highest
generation, regardless of which request finishes first. A verifier outage (`none`) never changes the state.

A pre-enrollment attestation (no `client_id`) does not require client authentication. Enrollment, which uses the
`attestation_id`, is a separate step.

Token issuance does not read the attestation state yet. Until that integration exists,
`attestationMaxAgeForIssuanceSeconds`, `attestationRequireFreshPerIssuance` and `attestationAcceptWarning` have no
effect.

## Verifier Profiles

`attestationVerifierProfiles` holds the server-side trust anchors. The script specifies a profile with `verifier_kind`,
but cannot change it. Core verifies the verifier result only against the profile:

- signature with the profile `jwksUri`;
- algorithm on the allowlist (`RS*`, `ES*`, `PS*`);
- `iss` in the profile `issuers`;
- `exp` and `nbf`, allowing `attestationClockSkewSeconds` of clock skew.

Core reads binding facts only through the profile claim paths.

| Member | Description |
|--------|-------------|
| `kind` | Name used as the script `verifier_kind` |
| `jwksUri`, `issuers` | Trust anchor of the verifier result |
| `verifierEndpoints` | HTTPS URL prefixes the script may call. Every other destination is refused. Redirects are not followed. |
| `evidenceFormats` | Formats this profile can appraise |
| `evidenceIsResult` | The evidence itself is the signed result (`eat+jwt` appraised in-process) |
| `nonceClaimPath`, `keyClaimPath`, `measurementClaimPath`, `debugClaimPath`, `reportDataClaimPath` | Dotted claim paths in the verified result |
| `akBindingMethods` | How an attestation key is shown to belong to the platform: `ak_cert_chain` (AK certificate chains to `akCertTrustAnchors`) or `runtime_data_commitment` (the AK is committed in runtime data whose SHA-256 is the attested report data) |
| `keyBindingStrength` | Highest strength this profile can grant |
| `keyBindingStrengthProvisional` | Report affirming verdicts of this profile with `key_binding_strength_provisional: true` |
| `maturity` | `experimental` (default) or `validated`. Set `attestationRejectExperimentalProfiles=true` to refuse verdicts from experimental profiles. |

### Azure confidential VMs (SEV-SNP with vTPM)

The `azure-maa` profile ([sample](../../../script-catalog/attestation/samples/azure-maa-profile.json)) uses
`runtime_data_commitment`. Core accepts the attestation key (AK) only when all of these hold:

- The AK is the key that signed `TPM2_Certify` over `K`.
- The AK is a restricted signing key. This rules out encryption keys such as `HCLTransferKey`.
- The AK is listed in the HCL runtime data.
- The SHA-256 of that runtime data equals the SNP report data that Azure Attestation verified.

The AK is never selected by name or position in `x-ms-runtime.keys`. The profile ships `experimental` with
`akBindingProven=false`, until captured vectors from real hardware confirm the claim layout.

#### Trying it without Azure

The unit tests include an Azure Attestation simulator. It uses software keys for a vTPM AK, a decoy
`HCLTransferKey` and HCL runtime data, and it signs MAA-shaped results. The
[simulated profile](../../../script-catalog/attestation/samples/azure-simulated-profile.json) shows the configuration.

#### Trying it on an Azure confidential VM

1. Create an Azure Attestation provider. Put its `/certs` URL, issuer and `/attest` prefix into the
   [azure-maa profile](../../../script-catalog/attestation/samples/azure-maa-profile.json).
1. Configure the reference script with these attributes:
    - `formats=azure-cvm-sev-snp+json`
    - `verifier_kind=azure-maa`
    - `verifier_url=https://<instance>.attest.azure.net/attest/SevSnpVm?api-version=2022-08-01`
    - `allowed_measurements=<your launch measurements>`
1. On the VM, run [azure-cvm-agent.sh](../../../script-catalog/attestation/samples/azure-cvm-agent.sh). It creates `K`
   in the vTPM, reads the HCL report from the vTPM NV index, certifies `K` with the vTPM AK over the challenge
   nonce, and submits the evidence.
1. Save the exchange as a vector in `jans-auth-server/server/src/test/resources/attestation/vectors/azure/`.
   `AzureVectorReplayTest` replays it.

#### Captured Azure vectors

`AzureVectorReplayTest` replays every `*.json` file in
`jans-auth-server/server/src/test/resources/attestation/vectors/azure/` through the server core's binding checks.
The test is skipped while the folder holds no vectors. Each file is one vector:

```json
{
  "profile": { "...": "the attestationVerifierProfiles entry to verify under" },
  "verifier_jwks": { "keys": [ { "...": "MAA signing keys at capture time (from <instance>/certs)" } ] },
  "nonce": "<challenge nonce, base64url>",
  "attested_jkt": "<RFC 7638 thumbprint of the agent key>",
  "evidence": { "snp_report": "...", "hcl_runtime_data": "...", "key_certification": { "...": "..." } },
  "verifier_result": "<the AttestationResultJWT returned by MAA>",
  "appraised_at_millis": 1790000000000,
  "expected_status": "affirming",
  "expected_key_binding_strength": "certified"
}
```

Keep positive vectors and must-fail vectors side by side. The must-fail set should include at least:

- a wrong nonce;
- a forged attested key;
- a debuggable VM;
- a tampered AK signature;
- an expired result;
- a certify signed by `HCLTransferKey` or any other non-AK runtime key.

A vector file may carry platform identifiers. Review it before you commit it.

## What a Verdict Does and Does Not Prove

An `affirming`, `certified` verdict means: the private half of `K` was generated inside, and cannot be exported from,
hardware whose launch measurement the named verifier appraised at `appraised_at`.

It does **not** prove which process on that platform uses `K`, or that the agent code is intact.

## Configuration

| Property | Default | Description |
|----------|---------|-------------|
| `attestationChallengeLifetimeSeconds` | 300 | Challenge lifetime |
| `attestationAssessmentLifetimeSeconds` | 900 | Validity window of a verdict. A script may only shorten it. |
| `attestationMaxAgeForIssuanceSeconds` | 300 | Oldest verdict accepted for token issuance. Not enforced yet, see [Proof of Possession](#proof-of-possession-and-who-can-change-a-clients-state). |
| `attestationRequireFreshPerIssuance` | false | One verdict authorizes one issuance. Not enforced yet, see [Proof of Possession](#proof-of-possession-and-who-can-change-a-clients-state). |
| `attestationAcceptWarning` | false | Accept `warning` verdicts for issuance. Not enforced yet, see [Proof of Possession](#proof-of-possession-and-who-can-change-a-clients-state). |
| `attestationEvidenceFormatsSupported` | `azure-cvm-sev-snp+json`, `tpm2-quote+json`, `eat+jwt` | Accepted formats, advertised in discovery |
| `attestationMaxEvidenceBytes` | 65536 | Maximum size of the serialized `evidence` value. The whole request body may be up to this value plus 16 KiB. |
| `attestationStoreEvidence` | false | Store the raw evidence. Its digest is always stored. |
| `attestationStoreVerifierResult` | true | Store the verifier result JWT. When the evidence is the result (`evidenceIsResult`), it is stored only if `attestationStoreEvidence` is also true. Its digest is always stored. |
| `attestationEchoVerifierResult` | false | Return the verifier result JWT to the agent. Independent of `attestationStoreVerifierResult`. |
| `attestationScriptName` | - | Pin one attestation script |
| `attestationVerifierProfiles` | [] | Verifier trust anchors and claim paths |
| `attestationChallengeMaxRetries` | 3 | Resubmissions allowed after verifier outages |
| `attestationProcessingLeaseSeconds` | 30 | How long a node holds a challenge while appraising it |
| `attestationRetentionSeconds` | 31536000 | How long assessments are kept as evidence |
| `attestationRejectExperimentalProfiles` | false | Refuse verdicts from `experimental` profiles |
| `attestationClockSkewSeconds` | 60 | Clock skew allowed for verifier result times |
| `attestationVerifierMaxResponseSize` | 1048576 | Maximum verifier response size |
| `attestationVerifierCircuitBreakerThreshold` / `attestationVerifierCircuitBreakerOpenSeconds` | 5 / 30 | Circuit breaker per verifier host |
| `attestationChallengeRepairIntervalSeconds` | 30 | Interval of the timer that releases challenges abandoned by a crashed node |

Both endpoints are covered by the [rate limit](../../config-guide/auth-server-config/rate-limit.md) filter. Configure
rules for the paths `/jans-auth/restv1/attestation` and `/jans-auth/restv1/attestation/challenge`.

## Discovery

When the `attestation` feature flag is enabled, the OpenID configuration includes:

- `attestation_endpoint`
- `attestation_challenge_endpoint`
- `attestation_evidence_formats_supported`
