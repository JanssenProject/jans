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
| `fido2TraceChainGenesis` | String | `first_observed` | `first_observed`: the node creates its own chain. `pre_registered`: the node uses only a chain registered on Lock beforehand, and sends nothing without one. See [Register a chain in advance](#register-a-chain-in-advance). |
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

### Register a chain in advance

By default (`fido2TraceChainGenesis` is `first_observed`) a node creates its own chain, and Lock registers it from the
first record. That needs `chainRegistrationMode` `FIRST_OBSERVED` on Lock. Lock's own default is `PRE_REGISTERED`: it
rejects a record from a chain that an administrator has not registered.

With `fido2TraceChainGenesis` set to `pre_registered`, the FIDO Server never creates a chain. It uses only a chain that
you registered on Lock and wrote to the node's state file. Do this for each node, with a different chain ID for each:

1. Create the signing key and register it on Lock, as described above.
2. Choose a chain ID and register it on Lock. `$API` and `$TOKEN` are set as in
   [Registering producer keys and chains](../lock/trace.md#registering-producer-keys-and-chains); the token needs the
   `trace.admin` scope. `producer_id` and `producer_instance_id` are both the value of `fido2TraceProducerId`:

    ```bash
    curl -s -X POST "$API/admin/producer-chains" \
      -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
      -d '{
        "producer_id": "fido2-prod-1",
        "producer_instance_id": "fido2-prod-1",
        "producer_chain_id": "chain-fido2-prod-1-2026-01"
      }'
    ```

    Lock answers `201` with `"genesis_kind": "pre_registered_genesis"`.

3. On the node, write `trace-chain-state.json` in the same directory as `fido2TraceKeyStorePath`. `node_id` is the
   value of `fido2TraceProducerId`, and `prev_record_hash` is `sha256:` followed by 64 zeros:

    ```json
    {
      "node_id": "fido2-prod-1",
      "producer_chain_id": "chain-fido2-prod-1-2026-01",
      "next_sequence": 1,
      "prev_record_hash": "sha256:0000000000000000000000000000000000000000000000000000000000000000"
    }
    ```

    The server updates this file after each record, so its user needs write access to the file and the directory.

4. Set `fido2TraceChainGenesis` to `pre_registered`.

The first record is then the genesis of the registered chain, with `sequence_number` 1. A node that already has a
usable state file keeps its current chain when you change the mode.

!!! warning "Do not reuse a chain ID"
    Write the state file once for each chain, and do not edit it while the server is running. If you write it again
    with the same chain ID and `next_sequence` 1, the node signs different records at positions it has already used,
    and Lock flags them as equivocation.

| Situation | What happens | What to do |
|---|---|---|
| The state file is missing or malformed, or its `node_id` is not the configured producer ID | No record is sent, the file is left unchanged, and an error is logged for each ceremony. Ceremonies are not affected. | Register a new chain on Lock and write it to the state file. Sending starts with the next ceremony; no restart is needed. |
| The state file is lost after records were sent | Same as above. The server does not open a new chain by itself. | Register a chain with a new ID. To link it to the old one, add `"chain_link_previous": "<old chain ID>"` to the state file. |
| The chain in the state file is not registered on Lock | Lock rejects each record with `400 chain_not_registered`. Each one still uses a sequence number. | Register the chain on Lock. The records that were rejected show as a coverage gap. |
| `fido2TraceChainGenesis` is neither `first_observed` nor `pre_registered` | No record is sent and an error is logged. | Correct the value. |

To go back, set `fido2TraceChainGenesis` to `first_observed`. The node keeps its current chain. If it later needs a new
one, it creates it, and Lock accepts that chain only in `FIRST_OBSERVED` mode.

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
