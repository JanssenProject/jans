---
tags:
  - administration
  - fido2
  - passkeys
  - audit
  - trace
---

# TRACE Producer

The planned TRACE producer makes jans-fido2 emit one record for each passkey registration and assertion outcome
that has a session, to the Lock Server. Each record is signed and hash-chained. The chain lets a reader detect a
gap or an altered record between records it has seen. It cannot by itself show that the newest records are
missing: detecting tail loss needs an independently trusted checkpoint or an expected chain head. This page
covers the planned configuration properties and what a record contains.

!!! note "Status"
    This is planned behavior, not yet available. The properties are added in
    [#15680](https://github.com/JanssenProject/jans/pull/15680) and take effect only after that PR and the
    follow-up work tracked in [#15275](https://github.com/JanssenProject/jans/issues/15275) (record emission,
    signing, and transport) are merged. Until then, setting `fido2TraceEnabled` to `true` does not change behavior.

    **Lock dependency:** the producer's key must be registered on Lock with `FIDO_CEREMONY` in its
    `authorized_event_kinds`. The current Lock Server does not define that event kind, so delivery will fail
    until Lock adds support for it.

## Configuration

All properties are set in the `fido2Configuration` object, the same place as the Lock audit properties in
[FIDO2 Configuration Parameters](fido2-server-properties-config.md#fido2-configuration-object-fido2configuration).

| Property | Type | Default | Description |
|---|---|---|---|
| `fido2TraceEnabled` | Boolean | `false` | Planned. Master switch. When `false`, nothing is emitted. |
| `fido2TraceProducerId` | String | none | Stable producer ID. Required when `fido2TraceEnabled` is `true`; records are not sent without it. Changing it may need new Lock producer authorization. |
| `fido2TraceChainGenesis` | String | `first_observed` | Planned. `pre_registered` if Lock knows each node's chain genesis in advance, otherwise `first_observed`. |
| `fido2TraceIncludeCredentialIdHash` | Boolean | `false` | Include `credential_id_hash`, a hash of the credential ID, rather than the raw credential ID. |
| `fido2TraceIncludeAttestationDetail` | Boolean | `false` | Registration records only. Include `attestation_format`, `aaguid` and `mds_status`, the MDS lookup outcome (not a trust verdict). `mds_status` is omitted when no lookup ran. Assertion records never include these fields. |
| `fido2TraceEndpoint` | String | none | Planned. Lock Server ingestion endpoint, `/jans-lock/api/v1/audit/trace` on your Lock host. Required, must use `https`, and not discovered. |
| `fido2TraceKeyStorePath` | String | — | Planned. Path to a BCFKS keystore file that holds the Ed25519 producer signing key. The key stays in the file and is never stored in configuration. |
| `fido2TraceKeyAlias` | String | — | Planned. Alias of the Ed25519 signing key inside `fido2TraceKeyStorePath`. |
| `fido2TraceKeyStorePassword` | String | — | Planned. Keystore password, encrypted at rest like other client secrets. |

The TRACE properties are separate from the `lockAudit*` properties. Enabling one does not enable the other.

The client that sends records uses the `trace.write` scope, requested when the FIDO Server registers as a client
through the SSA-to-DCR client-credentials flow.

### Attestation detail

When `fido2TraceIncludeAttestationDetail` is `true`, registration records also carry these members in `trace.event`.
Each one is left out when its value is not known, for example when a registration fails before the value was read.

| Member | Value |
|---|---|
| `attestation_format` | The attestation statement format, for example `packed`, `tpm`, `fido-u2f` or `none`. |
| `aaguid` | The AAGUID of the authenticator model, in lowercase `8-4-4-4-12` form. An authenticator that does not disclose its model reports all zeros. |
| `mds_status` | The result of the FIDO Metadata Service (MDS) lookup. See the next table. |

| `mds_status` | Meaning |
|---|---|
| `verified` | The authenticator has an entry in the MDS data, and the entry passed the server's check. |
| `not_in_mds` | The MDS data has no entry for this authenticator. This is also the result when the MDS data is missing or expired. See [MDS health](trust-diagnostics.md#mds-health). |
| `unavailable` | The lookup failed for another reason, for example because the MDS data lists an unacceptable status for the authenticator, such as `REVOKED`. |
| `disabled` | MDS was not consulted, because `disableMetadataService` or `enterpriseAttestation` is `true`. |
| left out | No lookup ran, for example because the format is `none` or [`attestationMode`](trust-diagnostics.md#attestation-modes) is `disabled`. |

`mds_status` is the result of a lookup. It does not say whether the server trusted the attestation. In `monitor` mode
a registration can have the outcome `SUCCESS` with `not_in_mds` or `unavailable`. To find out why a lookup failed, see
[Trust Diagnostics](trust-diagnostics.md). For MDS setup, see [Vendor Metadata Service](vendor-metadata.md).

For example, `trace.event` for a `packed` attestation:

```json
{
  "ceremony_type": "REGISTRATION",
  "ceremony_outcome": "SUCCESS",
  "authenticator_attachment": "platform",
  "attestation_format": "packed",
  "aaguid": "adce0002-35bc-c60a-648b-0b25f1f05503",
  "mds_status": "verified"
}
```

These members add less than 200 bytes to a record, far below the default Lock limit of 262144 bytes
(`maxRequestBytes`). The raw attestation is never included.

## What a record contains

Each record is a `FIDO_CEREMONY` event.

- **Event kind:** `trace.event_kind` is `FIDO_CEREMONY`.
- **Ceremony:** `ceremony_type` is `REGISTRATION` or `ASSERTION`.
- **Outcome:** `ceremony_outcome` is `SUCCESS`, `FAILURE`, or `ABANDONED`.
- **Authenticator:** `authenticator_attachment` is `platform` or `cross-platform`.
- **Correlation:** `trace.session_id` is required. Ceremonies with no session do not emit a record by default.
- **Integrity:** `record_id`, `sequence_number`, `prev_record_hash`, and an Ed25519 `signature` over the
  RFC 8785 (JCS) canonical form of the record.

Records do not contain policy decisions, invocations, or capability IDs. TRACE records describe what happened
in a ceremony, and they do not affect how the ceremony is decided.

## Signing

A record is signed as follows:

1. Remove the `signature` member, if present, and take the rest of the record.
2. Serialize it with the JSON Canonicalization Scheme (RFC 8785): members sorted by UTF-16 code units, no
   insignificant whitespace, and numbers in the ECMAScript form, for example `1e+30` and `0.000001`.
3. Sign the UTF-8 bytes of that canonical form with Ed25519 (RFC 8032).
4. Store the 64-byte signature as base64url without padding, which is 86 characters.

Records that contain an unpaired surrogate, or a non-finite number such as NaN, are rejected rather than signed.
Hashes use the `sha256:` prefix followed by the lowercase hex digest.

The `prev_record_hash` of a record is the `content_digest` of the previous record. Lock computes that digest over
the complete previous record, including its `signature`. Hash the signed form, not the unsigned form, when you
set `prev_record_hash`. Otherwise Lock flags the link with `chain_link_failure_flag`.

## Signing key

The producer key is an Ed25519 key in a BCFKS keystore. Create one with a BouncyCastle provider jar. `keytool`
prompts for the keystore and key passwords, so do not pass them on the command line:

```bash
keytool -genkeypair -storetype BCFKS -keystore /etc/jans/conf/trace-producer.bcfks \
  -alias trace-producer -keyalg Ed25519 -dname "CN=jans-fido2-trace" -validity 3650 \
  -providerpath /path/to/bcprov-jdk18on.jar \
  -providerclass org.bouncycastle.jce.provider.BouncyCastleProvider
```

Then set `fido2TraceKeyStorePath` to the file, `fido2TraceKeyAlias` to `trace-producer`, and
`fido2TraceKeyStorePassword` to the keystore password. The password is encrypted when it is stored.

### Register the public key on Lock

Lock needs the public key as an Ed25519 JWK. Export the certificate that `keytool` created, then take the raw
32-byte key from its public key and encode it as base64url:

```bash
keytool -exportcert -storetype BCFKS -keystore /etc/jans/conf/trace-producer.bcfks -alias trace-producer \
  -providerpath /path/to/bcprov-jdk18on.jar \
  -providerclass org.bouncycastle.jce.provider.BouncyCastleProvider -file trace-producer.der
openssl x509 -inform DER -in trace-producer.der -pubkey -noout > trace-producer.pem
openssl pkey -pubin -in trace-producer.pem -outform DER | tail -c 32 | base64 | tr '+/' '-_' | tr -d '='
```

Register the result with `{"kty": "OKP", "crv": "Ed25519", "x": "<output>"}` as described in
[Register a key](../lock/trace.md#register-a-key). Lock does not yet define the `FIDO_CEREMONY` event kind, so
registration with that kind cannot succeed until Lock adds it.

### Rotating the signing key

Lock accepts a new key only under a new `kid`, and it never changes a registered key. To rotate:

1. Create a new key with a new alias, or in a new keystore file.
2. Register its public key on Lock under a new `kid`, as described in [Register a key](../lock/trace.md#register-a-key).
3. Set `fido2TraceKeyAlias` or `fido2TraceKeyStorePath` to the new key.
4. Revoke the old key on Lock once its records no longer need to be verified, as described in
   [Revoke a key](../lock/trace.md#revoke-a-key).
5. Decide whether the producer chain continues or starts a new one. See
   [Register a producer chain](../lock/trace.md#register-a-producer-chain) for when a new chain is needed.

!!! warning "FIPS builds"
    Ed25519 signs and verifies under the BC-FIPS 1.0.2.7 provider that the FIPS build uses. When BC-FIPS
    approved-only mode is enabled, Ed25519 is rejected. Janssen Server does not enable that mode, so TRACE signing works
    in the FIPS build but is not FIPS-approved. Do not describe TRACE signing as FIPS-approved until this changes.

!!! note "Lock compatibility"
    For integers above 2^53, RFC 8785 requires rounding to an IEEE double before serialization. The current Lock
    canonicalizer does not do this, so records with such integers fail verification on Lock. Tracked in
    [#15703](https://github.com/JanssenProject/jans/issues/15703).

## Delivery

Each record is sent to `fido2TraceEndpoint` with a `POST`. The body is the signed JSON, sent unchanged, so Lock
receives the same bytes on every attempt. The request carries a `trace.write` access token in the
`Authorization` header.

### Access token

The token is requested with the client-credentials grant from the issuer's token endpoint, using
`lockAuditClientId` and `lockAuditClientPassword`. That client must have the `trace.write` scope on Lock. Tokens
are cached per issuer and client, and a token is only used with the credentials it was issued for.

### Retry

Delivery follows the GovOps TRACE Collector API, section 10.3.

- Retried: network failures, HTTP `401`, HTTP `429`, HTTP `5xx`, and any response whose error body sets
  `"retryable": true`.
- A `401` also drops the cached access token, so the next attempt requests a new one.
- Not retried: any other `4xx`, and any response whose error body sets `"retryable": false`. A rejected record
  is not sent again.
- A record gets at most 5 attempts. Before retry *k* the producer waits a random time between 0 and
  `min(1 s × 2^(k-1), 5 min)`.
- A `Retry-After` header raises the wait to at least its value. A `Retry-After` longer than 5 min ends the
  delivery without waiting.

### Outcomes

A record is accepted, rejected, or not delivered after its attempts run out. The producer does not store a record
that was not delivered; the caller decides what happens to it. A reload of the configuration during delivery
stops the delivery, and nothing more is sent under the old settings.

### Current limits

- Records are sent one at a time. Bulk and batched delivery are not implemented.
