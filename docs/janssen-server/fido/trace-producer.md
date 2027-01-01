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
    The producer's key must be registered on Lock with `FIDO_CEREMONY` in its `authorized_event_kinds`. Lock
    rejects a record whose key is not authorized for that kind. See the
    [rules for `FIDO_CEREMONY`](../lock/trace.md#fido-ceremony-records).

## Configuration

All properties are set in the `fido2Configuration` object, the same place as the Lock audit properties in
[FIDO2 Configuration Parameters](fido2-server-properties-config.md#fido2-configuration-object-fido2configuration).

| Property | Type | Default | Description |
|---|---|---|---|
| `fido2TraceEnabled` | Boolean | `false` | Master switch. When `false`, nothing is emitted. |
| `fido2TraceProducerId` | String | none | Stable producer ID. Required when `fido2TraceEnabled` is `true`; records are not sent without it. Changing it may need new Lock producer authorization. |
| `fido2TraceChainGenesis` | String | `first_observed` | `first_observed`: the node creates its own chain. `pre_registered`: the node uses only a chain registered on Lock beforehand, and sends nothing without one. See [Register a chain in advance](#register-a-chain-in-advance). |
| `fido2TraceIncludeCredentialIdHash` | Boolean | `false` | Include `credential_id_hash`, a hash of the credential ID, rather than the raw credential ID. |
| `fido2TraceIncludeAttestationDetail` | Boolean | `false` | Registration records only. Include `attestation_format`, `aaguid` and `mds_status`, the MDS lookup outcome (not a trust verdict). `mds_status` is omitted when no lookup ran. Assertion records never include these fields. |
| `fido2TraceEndpoint` | String | none | Lock Server ingestion endpoint, `/jans-lock/api/v1/audit/trace` on your Lock host. Required, must use `https`, and not discovered. |
| `fido2TraceKeyStorePath` | String | — | Path to a BCFKS keystore file that holds the Ed25519 producer signing key. The key stays in the file and is never stored in configuration. |
| `fido2TraceKeyAlias` | String | — | Alias of the Ed25519 signing key inside `fido2TraceKeyStorePath`. |
| `fido2TraceKeyStorePassword` | String | — | Keystore password, encrypted. A plain value still works but logs a warning. See [Signing key](#signing-key). |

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

Each record is a `FIDO_CEREMONY` event. It records that a passkey ceremony happened and how it ended. It does not
record an allow or deny judgement.

| Member | Value |
|---|---|
| `record_id` | Producer-generated UUID. Unique per record. |
| `producer` | Equal to `producer_chain.producer_id`. |
| `kid` | The signing key alias, `fido2TraceKeyAlias`. Lock uses it to find the registered key. |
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
  "kid" : "trace-producer",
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
  "kid" : "trace-producer",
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

Lock's `chainRegistrationMode` and the server's `fido2TraceChainGenesis` must agree:

- `first_observed` on the server needs `FIRST_OBSERVED` on Lock. A new chain, including one opened after a restart
  without usable state, starts with a genesis record that Lock accepts and registers.
- `pre_registered` on the server works with `PRE_REGISTERED`, the default on Lock. The server never opens a chain by
  itself: after a restart without usable state it sends nothing until you register a new chain on Lock and write it to
  the state file. See [Register a chain in advance](#register-a-chain-in-advance).

See [Chain registration modes](../lock/trace.md#chain-registration-modes) for how Lock treats genesis records.

## Optional fields and privacy

Two members of `trace.event` describe the authenticator and the credential. Each is left out when its value is not
known.

### `authenticator_attachment`

The value is `platform` or `cross-platform`. Any other value is left out.

| Record | Source of the value |
|---|---|
| Registration, `SUCCESS` | The value the client reported. If it reported none: `platform` when the transports include `internal`, otherwise `cross-platform`. |
| Registration, `FAILURE` | Often the value requested in the registration options, because the response was rejected before its own value was read. Left out when the options requested none. |
| Assertion | The value stored when the credential was registered. Left out when the credential was not found. |
| `ABANDONED` | Left out. No credential was used. |

### `credential_id_hash`

This member is included only when `fido2TraceIncludeCredentialIdHash` is `true`. The default is `false`.

The value is `sha256:` followed by the lowercase hex SHA-256 digest of the raw credential ID. The raw ID is the bytes
that you get by decoding the base64url `id` that WebAuthn uses, not the base64url text. The hash has no salt. For a
credential ID of `Y3JlZC0x`, which decodes to `cred-1`:

```bash
printf 'cred-1' | sha256sum
# d9b90742146dc28626b7ac4ea88a3e2edfa2ad73830cf226e4b327375a13dcf1
```

It is left out of `ABANDONED` records, of assertions with an unknown credential, and of registrations rejected before
the credential ID was verified.

With both members present, `trace.event` looks like this:

```json
{
  "ceremony_type": "REGISTRATION",
  "ceremony_outcome": "SUCCESS",
  "authenticator_attachment": "platform",
  "credential_id_hash": "sha256:d9b90742146dc28626b7ac4ea88a3e2edfa2ad73830cf226e4b327375a13dcf1"
}
```

### Privacy

`credential_id_hash` is a pseudonym. It does not make the records anonymous:

- The same credential always has the same hash, so anyone who can read the records can link all ceremonies of one
  credential, also across sessions.
- Anyone who knows a credential ID can compute its hash and find its records. This includes the relying party and
  anyone with access to the FIDO2 registration entries.
- Records already stored on Lock keep the hash after you turn the property off. Include them in your data retention
  rules.

Turn the property on only if you need to link ceremonies of the same credential.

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
`fido2TraceKeyStorePassword` to the encrypted keystore password. The configuration API stores the value as submitted and
does not encrypt it, so encrypt it first. On a VM installation, run `/opt/jans/bin/encode.py -`, which prompts for the
password, and use its output.

Servers up to 2.7.1 do not decrypt this value and need the plain password. Upgrade every FIDO Server node before you
replace a plain password with the encrypted one. Until then the upgraded server accepts the plain password and logs
`fido2TraceKeyStorePassword is not encrypted`.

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
[Register a key](../lock/trace.md#register-a-key), with `"authorized_event_kinds": ["FIDO_CEREMONY"]`. The rules that
Lock applies to the records are in [FIDO ceremony records](../lock/trace.md#fido-ceremony-records).

### Register a chain in advance

!!! note "Server version"
    `pre_registered` needs a FIDO Server that includes
    [#16220](https://github.com/JanssenProject/jans/pull/16220). An older server ignores `fido2TraceChainGenesis`
    and behaves as with `first_observed`: it creates its own chain when the state file is missing or unusable.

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

## When a record is emitted

The server creates a record when it finishes verifying a registration or assertion that belongs to a session. The
session is the `session_id` sent in the options request that started the ceremony.

| Ceremony | Outcome | When |
|---|---|---|
| Registration | `SUCCESS` | The new credential was stored. |
| Registration | `FAILURE` | The server rejected the attestation response before the credential was stored. |
| Assertion | `SUCCESS` | The authentication was stored. |
| Assertion | `FAILURE` | The server rejected the assertion response before the authentication was stored. This includes a response that arrives after the ceremony expired or was already finished. |

The outcome follows what was stored, not what the client received. If a later step fails, for example a custom script
that runs after the credential was stored, the client gets an error but the record says `SUCCESS`.

`FAILURE` always means that the server rejected a response it received. A user who cancels, or an authenticator that
fails on the device, sends nothing to the server and does not produce a `FAILURE` record. See
[The outcomes of an authentication ceremony](passkey-telemetry.md#the-outcomes-of-an-authentication-ceremony).

### What does not produce a record

- A ceremony whose options request had no `session_id`.
- A response whose challenge is missing or matches no stored request, because the server then knows no session.
- A repeated response for a registration that already succeeded. Its session is cleared when it completes.
- A request for registration or assertion options, whether it succeeds or fails.
- Any ceremony while `fido2TraceEnabled` is `false` or `fido2TraceProducerId` is empty.

A record can also be created and then lost: see [Delivery](#delivery). For these reasons, a missing record does not
show that no ceremony took place.

### Effect on the ceremony

The ceremony does not wait for the record. Records are built, signed and sent on a separate thread, from a queue that
holds up to 1000 records. When the queue is full, the new record is dropped and an error is logged. A failure to
build, sign or send a record is logged and does not change the response to the client.

`trace.signed_at` is the time at which that thread built the record, so it can be later than the ceremony.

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
| Status `400` | Lock refused the content of the record. The FIDO Server logs only the status | See [Register the public key on Lock](#register-the-public-key-on-lock) and the causes in the Lock [Error catalog](../lock/trace.md#error-catalog). |
| Accepted, with `late_flag` set | The record reached Lock more than `latenessThresholdSeconds` after it was signed | Check for retries, and compare the clocks. A late record is still stored. |

### Current limits

- Records are sent one at a time. Bulk and batched delivery are not implemented.

## Abandoned ceremonies

An assertion that was started but never finished produces a record with `ceremony_outcome` `ABANDONED`. This happens
when the user cancels, closes the page or gives up, so that no response reaches the server.

A background sweep finds these ceremonies. The same sweep is described in
[The outcomes of an authentication ceremony](passkey-telemetry.md#the-outcomes-of-an-authentication-ceremony). It
emits a record when all of these are true:

- The ceremony is an assertion. Unfinished registrations are not reported.
- The ceremony was started for a named user. Usernameless ceremonies are offered on every login page load, so the
  server cannot tell an abandoned one from one that nobody used.
- The options request that started it had a `session_id`.
- `recordAbandonedAssertions` is `true`, which is the default.

An `ABANDONED` record does not contain `authenticator_attachment` or `credential_id_hash`, because no credential was
used.

### Timing

| Property | Default | Effect |
|---|---|---|
| `unfinishedRequestExpiration` | `120` | Seconds a ceremony stays open before it counts as abandoned. |
| `abandonedRequestSweepInterval` | `30` | Seconds between sweeps. Values below 1, or above half of `unfinishedRequestExpiration`, are replaced with half of `unfinishedRequestExpiration`. |
| `recordAbandonedAssertions` | `true` | Set to `false` to turn off the sweep, and with it these records. |

With the defaults, the record is created between 120 and about 150 seconds after the ceremony started.

`trace.signed_at` is the time at which the record was built after the sweep, not the time at which the user left. Lock
sets `late_flag` by comparing `signed_at` with the time it receives the record, so the wait for the sweep does not by
itself make an `ABANDONED` record late. See `latenessThresholdSeconds` in
[Lock TRACE configuration](../lock/trace.md#configuration).

### Clusters and repeated records

Nodes run the sweep independently. Any node can report a ceremony that another node started, so a node that stops does
not prevent the record. If two nodes sweep the same ceremony at the same moment, both emit a record, each with its own
`record_id` on its own chain. Treat `ABANDONED` records as at-least-once when you count them. With a single node, each
ceremony is reported once.

A response that arrives after the sweep is rejected. If the server can still find the ceremony by the response's
challenge, it also emits a `FAILURE` record. Rejecting the response does not remove the ceremony, so each such response
produces its own `FAILURE` record until the ceremony is removed. Its expiration is measured from when the ceremony
started, not from the sweep: it expires `abandonedRequestExpiration` (one day by default) after creation, and with some
persistence backends it stays until the cleaner removes it after that. A response that is rejected before the ceremony
is looked up produces no record, for example one without `id`, `rawId` or `response`, or with `clientDataJSON` that
cannot be parsed.
