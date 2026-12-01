---
tags:
  - administration
  - authorization / authz
  - Cedar
  - Cedarling
  - jwt
  - validation
---

# Cedarling JWT Validation

Cedarling performs JWT (JSON Web Token) validation as part of its authorization workflow. This process ensures that only tokens from trusted issuers, with valid signatures and required claims, are used to make policy decisions. Optional revocation and trust-mode checks add further assurance and control.

## Overview

Learn more about each part of the validation process:

- [Signature Validation](#jwt-signature-validation): Verifies the token's origin using trusted issuer keys.
- [Content Validation](#jwt-content-validation): Ensures required claims like `exp` or `client_id` are present.
- [Schema and Claims Compatibility](#schema-and-claims-compatibility): How Cedar schema must match JWT payload structure.
- [JWT Status Validation](#jwt-status-validation): Checks if a token has been revoked or suspended.
- [Local JWKS](#local-jwks): Using local key stores for testing.

**Key Configuration Properties:**

- `CEDARLING_JWT_SIG_VALIDATION`: Controls JWT signature validation
- `CEDARLING_JWT_STATUS_VALIDATION`: Controls JWT revocation checks  
- `CEDARLING_LOCAL_JWKS`: Local key store for testing

See the complete [bootstrap properties reference](./cedarling-properties.md) for all available configuration options.

## JWT Signature Validation

At startup, Cedarling fetches public keys from trusted identity providers (IDPs) defined in the [policy store](./cedarling-policy-store.md). These keys are used to validate the signature of incoming JWTs.

!!! note "Running without trusted issuers"
When `CEDARLING_JWT_SIG_VALIDATION` is enabled, if no trusted issuers (or local JWKS) are configured, Cedarling still starts and logs a **WARN** indicating that signed authorization is unavailable. Unsigned requests (`authorize_unsigned`) continue to work, but any attempt to validate signed JWTs fails with `SignedAuthzUnavailable` until at least one trusted issuer or JWKS is configured. When `CEDARLING_JWT_SIG_VALIDATION` is disabled, this warning does not appear as signature validation is not required.

### Configuration

To enable this feature, set the `CEDARLING_JWT_SIG_VALIDATION` bootstrap property to `enabled`. For development and testing purposes, you can set this property to `disabled` and submit an unsigned JWT, such as one generated from [jwt.io](https://jwt.io).

On initialization, Cedarling will fetch the latest public keys from the issuers specified in the Policy Store and cache them. The system uses the JWT `iss` claim to select the appropriate keys for validation.

### Example Policy Store

Cedarling only validates tokens whose type is declared in the policy store's [`trusted-issuers.json`](./cedarling-policy-store.md#trusted-issuersjson), and only from the issuer declared for that type. Other tokens are **dropped** and are not used for [entity creation](./cedarling-entities.md).

To allow an Access token like the one below to be used for authorization:

```json
{
  "iss": "https://test.issuer.com",
  "aud": "abc123",
  "client_id": "abc123",
  "exp": 4102444800
}
```

You **MUST** declare its token type in `trusted-issuers.json`, with a discovery URL whose issuer is the token's `iss` claim:

```json
{
  "Jans::Access_token": {
    "type": "jwt",
    "issuer": "MyIdp",
    "configuration_endpoints": {
      "configuration": "https://test.issuer.com/.well-known/openid-configuration"
    },
    "token_id": "jti",
    "required_claims": ["exp", "client_id"]
  }
}
```

### Validation Requirements

In summary, for a token to be validated by Cedarling, two conditions must be met:

1. The token must be provided under a `mapping` equal to an entity type declared in `trusted-issuers.json`.
2. Its `iss` (Issuer) claim must equal the expected `iss` of that entry: the `configuration` URL without `/.well-known/openid-configuration`, **path included**, or the explicit `iss` of the static form. The discovery document must declare the same issuer.

  ```js
  // Example authorizeMultiIssuer call
  const result = await cedarling.authorizeMultiIssuer(
    JSON.stringify({
      tokens: [
        { mapping: "Jans::Access_token", payload: "<access_token>" }, // will be validated
        { mapping: "Jans::Id_token", payload: "<id_token>" }, // dropped unless declared in trusted-issuers.json
      ],
      // ...
    }),
  );
  ```

## JWT Content Validation

Cedarling also supports validating the contents of a JWT by enforcing the presence of required claims. These requirements are defined per token type in the policy store's `trusted-issuers.json`.

### Required Claims

You can specify required claims in a token type's entry. If `exp` or `nbf` are included in `required_claims`, Cedarling will validate them according to [RFC 7519](https://datatracker.ietf.org/doc/html/rfc7519#section-4.1) (checking expiration and not-before timestamps against the current time).

```json
{
  "Jans::Access_token": {
    "type": "jwt",
    "issuer": "MyIdp",
    "configuration_endpoints": {
      "configuration": "https://test.issuer.com/.well-known/openid-configuration"
    },
    "required_claims": ["exp", "client_id"]
  }
}
```

The above configuration means that any `Jans::Access_token` must contain both the `exp` and `client_id` claims, or it will be dropped.

## Schema and Claims Compatibility

When building token entities, Cedarling maps JWT claims to Cedar entity attributes based on the Cedar schema. The schema must be compatible with the JWT payload structure, otherwise entity creation will fail.

### Behavior Rules

| Scenario | Behavior |
| --- | --- |
| Required schema attribute missing from JWT | **Error**: entity creation fails with `MissingClaims` |
| Optional schema attribute missing from JWT | Silently skipped, attribute is not added |
| JWT claim present but not defined in schema | Ignored as attribute; added as entity tag in multi-issuer flow |
| Type mismatch on required attribute | **Error**: entity creation fails with `TypeMismatchError` |
| Type mismatch on optional attribute | Silently skipped |
| No schema defined for entity type | All JWT claims are added as attributes |

### Optionality

If a JWT claim may or may not be present in the token payload, the corresponding Cedar schema attribute **must** be marked as optional (with `?`). Otherwise, Cedarling will return an error when the claim is absent.

For example, if the `name` claim is not always present in access tokens:

```cedarschema
// Correct: name is optional
namespace Acme {
  entity Access_token = {
    jti?: String,
    iss?: TrustedIssuer,
    exp?: Long,
    name?: String,
  };
};
```

```cedarschema
// Wrong: name is required but may be missing from JWT
namespace Acme {
  entity Access_token = {
    jti?: String,
    iss?: TrustedIssuer,
    exp?: Long,
    name: String,
  };
};
```

### Type Matching

Cedar schema types must match the JWT claim value types:

| Cedar Type | Expected JWT Value |
| --- | --- |
| `String` | JSON string |
| `Long` | JSON number |
| `Bool` | JSON boolean |
| `Set<T>` | JSON array of `T` |
| Record (`{ field: Type }`) | JSON object |
| Entity reference | Resolved from built entities |

## JWT Status Validation

Cedarling optionally supports JWT revocation checks by validating the status bit of a "Status Token" JWT, as proposed in the [OAuth Status Lists](https://datatracker.ietf.org/doc/draft-ietf-oauth-status-list/) draft.

This feature is toggled with the `CEDARLING_JWT_STATUS_VALIDATION` property. An issuer with a static JWKS, or without a `status_list_endpoint`, has no Status List, so its tokens that carry a `status` claim are rejected.

> ℹ️ **Use Case**
>
> Enforcing token revocation can help mitigate account takeover risks by allowing for near-instant invalidation of compromised tokens.

### Status List Refresh Cadence

By design, the refresh interval for the Status List JWT is driven by the `ttl` claim **inside the Status List JWT itself**, as defined by the IETF spec. Cedarling spawns a background task that re-fetches the list every `ttl` seconds.

The bootstrap property `CEDARLING_JWT_STATUS_LIST_REFRESH_INTERVAL_MAX` caps that interval, so the issuer can request a more frequent refresh, but never a less frequent one:

- The effective interval is `min(ttl, CEDARLING_JWT_STATUS_LIST_REFRESH_INTERVAL_MAX)`.
- Without a `ttl` claim, the max value is used, so the cache cannot go stale forever.
- If the list's `exp` comes sooner, Cedarling refreshes it at its `exp`. The list stays in use for 60 more seconds of clock-skew leeway, which covers the fetch and its retries.
- An issuer `ttl` below `5` seconds counts as `5` seconds.
- `0` or an unset variable means the default, `300` seconds.
- Non-zero values below `5` seconds are raised to `5` seconds.

If the Status List cannot be loaded at startup, the issuer still loads: Cedarling logs an error naming the issuer and the cause, rejects only the tokens that reference that list, and retries in the background the same way as after a failed refresh (below).

If a background refresh fails (network error, 5xx response, or an invalid status list body), Cedarling logs an error with the time of the next attempt. After a failure, Cedarling retries sooner than the refresh interval: after 5 seconds, then doubling the wait up to the refresh interval. A successful refresh restores the regular interval. Until a refresh succeeds:

- A cached list that has not reached its `exp` plus the leeway stays in use.
- A cached list without `exp`, or one past its `exp` plus the leeway, is dropped, and tokens that reference it are rejected until a refresh succeeds (**fail-closed**).

A revoked token is therefore never accepted based on an expired list, at the cost of temporarily denying valid tokens when the issuer's status endpoint stays unreachable after the list expires. Serving `exp` lets Cedarling ride out short outages of that endpoint.

### Status List JWT Requirements

Cedarling uses a Status List JWT only if it meets the [Status List Token](https://www.ietf.org/archive/id/draft-ietf-oauth-status-list-21.html#section-5.1) rules. Otherwise it refuses the list and rejects the tokens that reference it. The issuer must serve:

- the JOSE header `typ: statuslist+jwt`;
- a `sub` claim equal to the `status_list_endpoint` URL as the discovery document writes it, character for character, and an `iat` claim;
- an `iss` claim, when present, equal to the trusted issuer;
- optionally, but recommended, `exp` and `ttl` claims: they set how long Cedarling uses the list (see above).

The `uri` in a token's `status` claim must be that same URL, character for character. Otherwise Cedarling rejects the token and logs both URLs.

## JWT Validation Flow Diagram

JWTs (JSON Web Tokens) contain authorization information that the Cedarling uses to construct token entities in the `authorize_multi_issuer` flow. The Cedarling runs these checks on each JWT:

- **Claims**, such as `exp`: always checked.
- **Signature**: checked against the issuer's JWKS when `CEDARLING_JWT_SIG_VALIDATION` is enabled. When it is disabled, the JWT is decoded without verification.
- **Status**: checked against the issuer's Status List when `CEDARLING_JWT_STATUS_VALIDATION` is enabled and the issuer publishes a `status_list_endpoint`. Only the `VALID` status (`0x00`) passes. `INVALID`, `SUSPENDED`, application-specific and reserved values fail validation.

A token that fails any check is dropped. Cedarling logs the failure when the configured logger is enabled.

![Cedarling JWT validation flow diagram: signature, claims and status checks against the issuer's JWKS and Status List](../../assets/cedarling/cedarling-jwt-validation.png)

## Local JWKS

A local JWKS can be used by setting the `CEDARLING_LOCAL_JWKS` bootstrap property to a path to a local JSON file. When providing a local Json Web Key Store (JWKS), the file must follow the following schema:

```json
{
    "trusted_issuer_id": [ ... ],
    "another_trusted_issuer_id": [ ... ]
}
```

* Where keys are `Trusted Issuer IDs` assigned to each key store
* and the values contains the JSON Web Keys as defined in [RFC 7517](https://datatracker.ietf.org/doc/html/rfc7517).
* The `trusted_issuer_id` is used to tag a JWKS with a unique identifier and enables using multiple key stores.
