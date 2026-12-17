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

### Monitoring

TRACE delivery has no metrics. Watch the FIDO Server log for these messages:

| Message | Level | Meaning |
|---|---|---|
| `TRACE record accepted by Lock` | `DEBUG` | The record was delivered. |
| `TRACE record <record_id> not delivered to Lock, outcome <outcome>` | `ERROR` | The record is lost, and Lock will show a coverage gap in the chain. The outcome is `REJECTED`, `EXHAUSTED` or `NOT_CONFIGURED`. |
| `Lock rejected TRACE record, status: <status>` | `WARN` | Lock refused the record and it is not retried. |
| `TRACE record not delivered after 5 attempts, last failure: <failure>` | `WARN` | All attempts failed. |
| `TRACE record dropped: the delivery queue is full or the emitter is shut down; dropped so far <count>` | `ERROR` | The record was never signed, so there is no coverage gap. The count starts again at 0 when the server restarts. |
| `Failed to build or sign a TRACE record, record not sent` | `ERROR` | Usually a problem with the keystore, the key alias or the chain state file. The log entry includes the exception. |
| `Failed to obtain Lock TRACE access token` | `ERROR` | The token endpoint refused the client credentials or the scope. |

One thread sends the records, in order, so a record that is being retried delays the ones behind it. Up to 1000
records can wait. If Lock is unreachable for long enough to fill the queue, new records are dropped.

### Troubleshooting

| Symptom | Likely cause | What to do |
|---|---|---|
| Nothing is sent and nothing is logged | `fido2TraceEnabled` is `false`, or the ceremonies have no session (logged at `DEBUG`) | Enable the property, and send `session_id` in the options request. |
| `fido2TraceProducerId is required` | The producer ID is empty | Set `fido2TraceProducerId`. |
| `fido2TraceEndpoint is not configured` or `is not usable` | The endpoint is empty or does not use `https` | Set it to `https://<lock host>/jans-lock/api/v1/audit/trace`. |
| Status `401` on every attempt | Lock does not accept the token | Check that Lock trusts the issuer that the FIDO Server uses. |
| Status `403` | The client has no `trace.write` scope, is not bound to an evidence domain (`client_not_bound`), or may not submit for this producer (`producer_not_allowed`) | Grant the scope to `lockAuditClientId`, then add the client and the producer ID to `clientDomainBindings` on Lock. See [Lock TRACE configuration](../lock/trace.md#configuration). |
| Status `400` | Lock refused the content of the record. The FIDO Server logs only the status | See [Current limits](#current-limits) and the causes in the Lock [Error catalog](../lock/trace.md#error-catalog). |
| Accepted, with `late_flag` set | The record reached Lock more than `latenessThresholdSeconds` after it was signed | Check for retries, and compare the clocks. A late record is still stored. |

### Current limits

- Records do not contain the `kid` member that Lock requires, so Lock rejects them with `400 invalid_assertion` even
  after it supports the `FIDO_CEREMONY` event kind.
- Records are sent one at a time. Bulk and batched delivery are not implemented.
