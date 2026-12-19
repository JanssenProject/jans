---
tags:
  - administration
  - fido2
  - passkeys
  - audit
  - trace
---

# TRACE Producer

The TRACE producer makes jans-fido2 emit one record for each passkey registration and assertion outcome
that has a session, to the Lock Server. Each record is signed and hash-chained. The chain lets a reader detect a
gap or an altered record between records it has seen. It cannot by itself show that the newest records are
missing: detecting tail loss needs an independently trusted checkpoint or an expected chain head. This page
covers the configuration properties and what a record contains.

!!! note "Lock dependency"
    The producer's key must be registered on Lock with `FIDO_CEREMONY` in its `authorized_event_kinds`. The
    current Lock Server does not define that event kind, so the key cannot be registered for it and Lock does not
    accept the records. Until Lock adds support, setting `fido2TraceEnabled` to `true` builds, signs and sends
    records, but none are stored on Lock.

## Configuration

All properties are set in the `fido2Configuration` object, the same place as the Lock audit properties in
[FIDO2 Configuration Parameters](fido2-server-properties-config.md#fido2-configuration-object-fido2configuration).

| Property | Type | Default | Description |
|---|---|---|---|
| `fido2TraceEnabled` | Boolean | `false` | Master switch. When `false`, nothing is emitted. |
| `fido2TraceProducerId` | String | none | Stable producer ID. Required when `fido2TraceEnabled` is `true`; records are not sent without it. Changing it may need new Lock producer authorization. |
| `fido2TraceChainGenesis` | String | `first_observed` | Not used by the server yet. `pre_registered` if Lock knows each node's chain genesis in advance, otherwise `first_observed`. |
| `fido2TraceIncludeCredentialIdHash` | Boolean | `false` | Include `credential_id_hash`, a hash of the credential ID, rather than the raw credential ID. |
| `fido2TraceIncludeAttestationDetail` | Boolean | `false` | Registration records only. Include `attestation_format`, `aaguid` and `mds_status`, the MDS lookup outcome (not a trust verdict). `mds_status` is omitted when no lookup ran. Assertion records never include these fields. |
| `fido2TraceEndpoint` | String | none | Lock Server ingestion endpoint, `/jans-lock/api/v1/audit/trace` on your Lock host. Required, must use `https`, and not discovered. |
| `fido2TraceKeyStorePath` | String | — | Path to a BCFKS keystore file that holds the Ed25519 producer signing key. The key stays in the file and is never stored in configuration. |
| `fido2TraceKeyAlias` | String | — | Alias of the Ed25519 signing key inside `fido2TraceKeyStorePath`. |
| `fido2TraceKeyStorePassword` | String | — | Keystore password, encrypted at rest like other client secrets. |

The TRACE properties are separate from the `lockAudit*` properties. Enabling one does not enable the other.

The client that sends records uses the `trace.write` scope, requested when the FIDO Server registers as a client
through the SSA-to-DCR client-credentials flow.

## What a record contains

Each record is a `FIDO_CEREMONY` event. It records that a passkey ceremony happened and how it ended. It does not
record an allow or deny judgement.

| Member | Value |
|---|---|
| `record_id` | Producer-generated UUID. Unique per record. |
| `producer` | Equal to `producer_chain.producer_id`. |
| `producer_chain.producer_id` | The stable producer ID (`fido2TraceProducerId`). |
| `producer_chain.producer_instance_id` | Currently the same value as `producer_chain.producer_id`. |
| `trace.eat_profile` | Always `tag:jans.io,2026:trace-v1`. |
| `trace.event_kind` | Always `FIDO_CEREMONY`. |
| `trace.signed_at` | Epoch seconds at which the record was built. |
| `trace.session_id` | Required. The session the ceremony belongs to. |
| `trace.session_issuer` | Required. The issuer of that session: `https`, or `http` for `localhost` only. |
| `trace.event.ceremony_type` | `REGISTRATION` or `ASSERTION`. |
| `trace.event.ceremony_outcome` | `SUCCESS`, `FAILURE`, or `ABANDONED`. `ABANDONED` is currently reported for assertions only. |
| `trace.event.authenticator_attachment` | Optional. `platform` or `cross-platform`. Omitted when it is not known. |
| `trace.event.credential_id_hash` | Optional. `sha256:` followed by the lowercase hex SHA-256 of the raw credential ID. Present only when `fido2TraceIncludeCredentialIdHash` is `true` and the credential ID is known. |
| `trace.event.attestation_format` | Optional, registrations only, when `fido2TraceIncludeAttestationDetail` is `true`. The attestation format, for example `packed` or `none`. |
| `trace.event.aaguid` | Optional, registrations only, when `fido2TraceIncludeAttestationDetail` is `true`. The authenticator AAGUID. |
| `trace.event.mds_status` | Optional, registrations only, when `fido2TraceIncludeAttestationDetail` is `true`. `verified`, `not_in_mds`, `unavailable` or `disabled`. Omitted when no MDS lookup ran. |

The producer adds the chain fields (`producer_chain.producer_chain_id`, `sequence_number`, `prev_record_hash`,
and `chain_link` on the first record) and the `signature` when it signs the record. See [Chains](#chains) and
[Signing](#signing).

Records never contain a policy decision, a policy invocation, a username, a raw credential ID, key material, or a
raw attestation. A ceremony with no session does not produce a record.

### Example: successful assertion

The unsigned record as built by the producer, without the optional members:

```json
{
  "record_id" : "7f3c2a10-9b4e-4d8a-8f1e-2c5d6e7f8a90",
  "producer" : "fido2-prod-1",
  "producer_chain" : {
    "producer_id" : "fido2-prod-1",
    "producer_instance_id" : "fido2-prod-1"
  },
  "trace" : {
    "eat_profile" : "tag:jans.io,2026:trace-v1",
    "event_kind" : "FIDO_CEREMONY",
    "signed_at" : 1795168800,
    "session_id" : "sess-8d21",
    "session_issuer" : "https://op.example.org",
    "event" : {
      "ceremony_type" : "ASSERTION",
      "ceremony_outcome" : "SUCCESS"
    }
  }
}
```

### Example: failed registration

```json
{
  "record_id" : "b2e9d4c1-3a7f-4e6b-9c8d-1f0a2b3c4d5e",
  "producer" : "fido2-prod-1",
  "producer_chain" : {
    "producer_id" : "fido2-prod-1",
    "producer_instance_id" : "fido2-prod-1"
  },
  "trace" : {
    "eat_profile" : "tag:jans.io,2026:trace-v1",
    "event_kind" : "FIDO_CEREMONY",
    "signed_at" : 1795168800,
    "session_id" : "sess-8d22",
    "session_issuer" : "https://op.example.org",
    "event" : {
      "ceremony_type" : "REGISTRATION",
      "ceremony_outcome" : "FAILURE"
    }
  }
}
```

## Chains

Each FIDO Server node keeps its own chain, provided it has its own state file (see [Clusters](#clusters)). A chain
is a sequence of signed records that share one `producer_chain_id`. Each record carries:

- `producer_chain.producer_chain_id`: the chain the record belongs to.
- `producer_chain.sequence_number`: the position in the chain. The first record is `1`, and each record after it is
  one higher.
- `producer_chain.prev_record_hash`: the hash of the previous record in the same chain. The first record has the
  all-zero sentinel, `sha256:` followed by 64 zeros.
- `producer_chain.chain_link` (genesis only): an object with `prev_producer_chain_id`, which names the chain this one
  follows after a restart. Only the first record of a chain can carry it.

### Hash input

`prev_record_hash` is `sha256:` followed by the lowercase hex SHA-256 of the RFC 8785 (JCS) canonical form of the
previous record, including its `signature`. Hash the signed record, not the unsigned one. This is the same digest
Lock calls `content_digest`, so a producer and Lock compute the same value for each record.

### Restart

On startup a node resumes its existing chain when the saved state is usable: it was saved under the same
`fido2TraceProducerId` and holds a chain id, a next sequence number of at least 1, and a well-formed previous hash.
The node then continues with the next sequence number and the saved previous hash.

When the state is missing, malformed, or was saved under a different producer ID, the node starts a new chain:

- It gets a new `producer_chain_id`, and its first record has `sequence_number` 1 and the zero sentinel.
- If the previous chain id for this producer ID is still known, the genesis record carries `chain_link` pointing to it.
  If it is not known, for example after the state file is corrupted, the new genesis has no `chain_link`.

```mermaid
flowchart LR
    subgraph A["Chain A (before restart)"]
        A1["seq 1, genesis"] --> A2["seq 2"] --> A3["seq 3"]
    end
    subgraph B["Chain B (after state is lost)"]
        B1["seq 1, genesis<br/>chain_link: prev_producer_chain_id = A"] --> B2["seq 2"]
    end
    A3 -. "restart without usable state" .-> B1
```

Lock checks only the shape of `chain_link`, and only on a genesis record. It does not check the link against chain A.
The link is therefore a claim in the signed record, not something Lock has verified.

### Clusters

Each node has its own chain, so N nodes produce N independent chains. Lock verifies each chain on its own: gaps,
broken `prev_record_hash` links, and conflicting records at the same position (equivocation) are reported per chain.

Each node needs its own state file, so do not put the keystore directory on storage that nodes share, and do not
copy one node's state file to another node. The state file is matched by producer ID only: two nodes with the same
`fido2TraceProducerId` that use the same state, shared or copied, continue the same chain and produce records with
the same sequence numbers, which Lock reports as equivocation.

### Where state lives and what a crash loses

The producer keeps its chain state in `trace-chain-state.json`, in the same directory as `fido2TraceKeyStorePath`.
The server needs write access to that directory. The file is written atomically: the producer writes a temporary
file, flushes it to disk, and renames it over the old one. It writes the next state before it returns a signed
record, so:

- A crash before the state is written loses nothing that was sent. The next start reissues the same sequence number.
- A crash after the state is written but before the record is sent leaves a gap in the sequence. Lock reports the gap
  with `coverage_gap_flag`, and the chain continues after it.
- A lost or corrupt state file starts a new chain. Records already sent on the old chain remain valid.
- A state file that exists but cannot be read, for example because of its permissions, is left untouched. No record
  is sent until it can be read.

### Interaction with chain genesis

The registration mode is set on Lock. The FIDO Server does not use `fido2TraceChainGenesis` yet, so changing it has
no effect.

- With `FIRST_OBSERVED`, a new chain starts with a genesis record that Lock accepts and registers.
- With `PRE_REGISTERED`, the default on Lock, Lock must know the new chain before its first record is accepted. A restart that opens a new
  chain therefore needs that chain registered first. See
  [Register a producer chain](../lock/trace.md#register-a-producer-chain).

See [Chain registration modes](../lock/trace.md#chain-registration-modes) for how Lock treats genesis records.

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

Every record carries a signed `kid` member that tells Lock which registered key to use. Its value is
`fido2TraceKeyAlias`, so register the key with that exact value as `kid`. With any other `kid`, Lock rejects the
records with `400 unknown_producer_key`.

Register the result with `{"kty": "OKP", "crv": "Ed25519", "x": "<output>"}` as described in
[Register a key](../lock/trace.md#register-a-key). Lock does not yet define the `FIDO_CEREMONY` event kind, so
registration with that kind cannot succeed until Lock adds it.

### Rotating the signing key

Lock accepts a new key only under a new `kid`, and it never changes a registered key. To rotate:

1. Create a new key with a new alias, in the same keystore file or in a new one. The alias must be new, because it is
   the `kid`.
2. Register its public key on Lock with the new alias as `kid`, as described in [Register a key](../lock/trace.md#register-a-key).
3. Set `fido2TraceKeyAlias` to the new alias, and `fido2TraceKeyStorePath` if the keystore file changed.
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
