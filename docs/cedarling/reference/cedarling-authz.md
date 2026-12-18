---
tags:
  - administration
  - lock
  - authorization / authz
  - Cedar
  - Cedarling
---

# Authorization Using Cedarling

The **Policy Store** contains the Cedar Policies, Cedar Schema, and optionally, a list of the
Trusted IDPs. The Cedarling loads its Policy Store during initialization from a local directory or
Cedar Archive (`.cjar`), from inline YAML, or as a `.cjar` fetched via HTTPS (see
[Policy Store Formats](./cedarling-policy-store.md#policy-store-formats)). In enterprise
deployments, the Cedarling can retrieve its Policy Store from a Jans Lock Server OAuth protected
endpoint.

Developers need to define Cedar Schema that makes sense for their application. For example, a
developer writing a customer support application might define an "Issue" Resource and Actions like
"Reply" or "Close". Once the schema is defined, developers can author policies to model the fine
grain access controls needed to implement the business rules of their application. The easiest way
to define schema and policies is to use the [AgamaLab](https://cloud.gluu.org/agama-lab) Policy
Designer. This is a free developer tool hosted by [Gluu](https://gluu.org).

![Diagram showing Cedarling authorization flow: tokens and a resource become entities that a policy evaluates](../../assets/cedarling/cedarling-authz.png)

The tokens, the Action, and the Resource are sent in the authz request, along with an optional
Context. The Cedarling validates each token and turns it into a Cedar entity under
`context.tokens`, named after its trusted issuer and token type (for example
`context.tokens.bar_access_token`). The Resource
becomes a Cedar entity too. Policies then compare token claims with resource attributes: in the
diagram, the access token lists the customers the caller supports, and the policy allows the
request because the ticket belongs to one of them. When the application has already authenticated
the caller, it can pass an asserted principal instead of tokens (see
[Unsigned Authorization](#unsigned-authorization-authorize)).

Policies can express RBAC conditions, ABAC conditions, or both. For example, a policy may allow
Admins to access a "private" Resource from the private network during business hours. "Admins" is
the role, read from a token claim such as `role` or `memberOf`, and the other conditions are ABAC.

The OIDC `id_token` JWT represents a Person authentication event. The access token JWT represents a
Workload authentication event. These tokens contain other interesting contextual data. The `id_token`
tells you who authenticated, when they authenticated, how they authenticated, and optionally other
claims like the User's roles. An OAuth access token can tell you information about the Workload that
obtained the JWT, its extent of access as defined by the OAuth Authorization Server (_i.e._ the
values of the `scope` claim), or other claims--domains frequently enhance the access token to
contain business specific data needed for policy evaluation.

## Which authorization method should I use?

Cedarling provides two authorization methods. Choose the one that fits your deployment:

| | `authorize_multi_issuer` | `authorize` |
|---|---|---|
| **When to use** | Your application provides JWTs or custom non-JWT tokens for authorization | Your application has already established the principal's identity and provides entity data directly |
| **Token validation** | Cedarling validates JWTs. A registered custom token processor validates custom payloads. | The calling application is responsible for validating authentication inputs. |
| **Principal source** | No explicit principal. Validated tokens become entities in `context.tokens`. | Supplied by the application, or omitted for partial evaluation |
| **Typical scenarios** | Production apps with OIDC/OAuth IDPs, federation, API gateways | Workloads and agents whose identity the host system already established, service-to-service with upstream verification, custom auth flows |
| **Security model** | Trusts claims from validated JWTs or registered custom token processors | Trusts entity data supplied by the calling application |
| **Recommended for** | Applications that require token-based authorization | Applications that establish identity and construct authorization inputs outside Cedarling |

## Multi-Issuer Authorization (authorize_multi_issuer) — Recommended

The `authorize_multi_issuer` method evaluates authorization requests using tokens
from multiple issuers. It supports JWTs and custom non-JWT tokens.

Cedarling evaluates policies using token entities in `context.tokens`, the requested action, resource and additional context. Policies for
multi-issuer authorization leave the principal unconstrained.

See [Cedar Schema for Multi-Issuer Actions](./cedarling-multi-issuer.md#cedar-schema-for-multi-issuer-actions)
for the action schema and principal requirements.

For JWTs, the token's `mapping` must match a token type declared in the policy store's [`trusted-issuers.json`](./cedarling-policy-store.md#trusted-issuersjson).
The JWT's `iss` claim must match the configured issuer. See [JWT Validation](./cedarling-jwt-validation.md#validation-requirements) for validation requirements.

### Key Features

| Feature                | Description                                             |
| ---------------------- | ------------------------------------------------------- |
| Token Sources          | Multiple issuers supported                              |
| Token Types            | Flexible with explicit mapping                          |
| Context Structure      | Individual token entities in `context.tokens`           |
| Use Case               | Federation, API gateways, multi-issuer apps             |
| Policy Context Access  | `context.tokens.{issuer}_{token_type}`                  |

### How It Works

1. **Token Input**: Developers provide an array of `TokenInput` objects, each containing:
    - `mapping`: The Cedar entity type (e.g., "Jans::Access_Token", "Acme::DolphinToken")
    - `payload`: The JWT token string, or the raw payload of a [custom (non-JWT) token](#custom-non-jwt-tokens)

2. **Token Validation**: Cedarling selects the processing path based on the token's `mapping` in the policy store:

    - JWTs: Cedarling validates tokens according to the configured [JWT validation](./cedarling-jwt-validation.md) requirements.
      Cedarling does not automatically validate the `aud` claim against an expected audience. Applications can enforce audience
      requirements through Cedar policies or application-level validation.
    - Custom tokens: A registered `CustomTokenProcessor` validates the payload and returns claims for entity construction.

    Tokens that fail validation are dropped.

3. **Entity Creation**: Cedarling constructs a Cedar entity for each
   successfully processed token.

    - Token metadata is stored in the attributes `token_type`, `jti`,
      `iss`, `exp` and `validated_at`, where applicable.
    - For JWTs, `iss` references the issuer's `TrustedIssuer` entity.
      For custom tokens, `iss` is the lowercased issuer name as a string.
    - JWT claims other than `iss`, `jti` and `exp` are stored as
      entity tags of type `Set<String>`.

    See [Token Entities](./cedarling-entities.md#token-entities)
    for attribute mapping and tag access.

4. **Context Building**: Valid tokens are organized into a `tokens` collection with predictable naming:
    - Field naming: `{issuer_name}_{token_type}`
    - Example: `context.tokens.acme_access_token`, `context.tokens.google_id_token`
    - The issuer name comes from the policy store entry that declares the mapping, not from the token's `iss` claim (see [Token Collection Naming Convention](#token-collection-naming-convention))

5. **Policy Evaluation**: Policies evaluate based on token entities in context without requiring a principal

### Request Fields

| Field | Required | Meaning |
|---|---|---|
| `tokens` | yes | Array of `TokenInput` objects (`mapping`, `payload`). Must not be empty. |
| `resource` | yes | Resource entity, as `cedar_entity_mapping` plus attributes. |
| `action` | yes | Cedar action UID, for example `Jans::Action::"Read"`. |
| `context` | no | JSON object. A value of another type fails the call. |
| `options` | no | Per-call metadata such as the [TRACE context](#authorize-options-and-trace-context). |

Cedarling drops tokens whose `mapping` or `payload` is empty or contains only whitespace. 
These tokens are reported as `invalid_input` in `dropped_tokens` when authorization returns a result.

### Example Usage

```js
const bootstrap_config = {...};
const cedarling = await init(bootstrap_config);

// Create tokens array with explicit mappings
let tokens = [
  {
    mapping: "Jans::Access_Token",
    payload: "eyJhbGciOiJIUzI1NiIs..."
  },
  {
    mapping: "Jans::Id_Token",
    payload: "eyJhbGciOiJFZERTQSIs..."
  },
  {
    mapping: "Acme::DolphinToken",
    payload: "ey1b6cfMef21084633a7..."
  }
];

// Create multi-issuer request
let request = {
  tokens: tokens,
  action: "Jans::Action::\"Read\"",
  resource: {
    cedar_entity_mapping: {
      entity_type: "Jans::Document",
      id: "doc-123"
    },
    owner: "alice@example.com",
    classification: "confidential"
  },
  context: {
    ip_address: "54.9.21.201",
    time: Date.now()
  }
};

// Execute authorization, the request is passed as a JSON string
let result = await cedarling.authorizeMultiIssuer(JSON.stringify(request));

// Check result — single decision (no per-principal breakdown)
if (result.decision) {
  console.log("Access allowed");
} else {
  console.log("Access denied");
}
```
### Result

The multi-issuer authorization result contains:

- `decision`: `true` for Allow and `false` for Deny.
- `request_id`: the identifier used to retrieve decision logs.
- `response`: the Cedar authorization response.
- `dropped_tokens`: tokens excluded from the authorization decision.

The following example shows the serialized Rust result:

```json
{
  "decision": true,
  "request_id": "...",
  "response": {
    "decision": "allow",
    "reason": ["policy1"],
    "errors": []
  },
  "dropped_tokens": [
    {
      "mapping": "Acme::DolphinToken",
      "index": 2,
      "reason": {
        "kind": "jwt_validation_failed",
        "message": "JWT validation failed"
      }
    }
  ]
}
```

The `index` is the zero-based position of the token in the request's
`tokens` array. The serialized Rust result omits `dropped_tokens` when
no tokens are dropped.

Applications should inspect `dropped_tokens` regardless of the
authorization decision.

See [Inspecting dropped tokens](./cedarling-multi-issuer.md#inspecting-dropped-tokens)
for drop reasons and binding-specific access methods.

### Policy Examples

Policies for multi-issuer authorization reference tokens directly in the context:

```cedar
// Policy checking token from specific issuer with claim
permit(
  principal,
  action == Jans::Action::"Read",
  resource in Jans::Document
) when {
  context has tokens.acme_access_token &&
  context.tokens.acme_access_token.hasTag("scope") &&
  context.tokens.acme_access_token.getTag("scope").contains("read:documents")
};

// Policy requiring tokens from multiple issuers
permit(
  principal,
  action == TradeAssociation::Action::"Vote",
  resource in TradeAssociation::Resource::"Elections"
) when {
  // Require token from trade association
  context has tokens.trade_association_access_token &&
  context.tokens.trade_association_access_token.hasTag("member_status") &&
  context.tokens.trade_association_access_token.getTag("member_status").contains("Corporate Member") &&
  // AND require token from company
  context has tokens.nexo_access_token &&
  context.tokens.nexo_access_token.hasTag("scope") &&
  context.tokens.nexo_access_token.getTag("scope").contains("trade_association_rep")
};

// Policy with custom token type
permit(
  principal,
  action == Acme::Action::"SwimWithDolphin",
  resource == Acme::Resource::"MiamiAcquarium"
) when {
  context has tokens.dolphin_dolphintoken &&
  context.tokens.dolphin_dolphintoken.hasTag("waiver") &&
  context.tokens.dolphin_dolphintoken.getTag("waiver").contains("signed")
};
```

### Token Collection Naming Convention

The Cedarling uses a deterministic algorithm to generate token collection field names. The final key is always **lowercase** and uses only **underscores** as separators, making it a valid Cedar identifier.

**Pattern**: `{issuer}_{token_type}`

The key is derived once, when the policy store loads, from the
`trusted-issuers.json` entry the token's `mapping` names. The token's `iss` claim
plays no part in it.

**Step 1: Issuer**: Convert the configured `issuer` name to lowercase (for example, `Acme` becomes `acme`). The issuer name
is also the namespace of the issuer's `TrustedIssuer` entity (`Acme::TrustedIssuer`).

See the `issuer` field in [`trusted-issuers.json`](./cedarling-policy-store.md#trusted-issuersjson) for issuer naming requirements.

**Step 2: Token Type Simplification**:

1. Take the `mapping` field from the `TokenInput` (e.g., `"Jans::Access_Token"`)
2. Split by the Cedar namespace separator `::` and take only the **last segment**
3. Convert to **lowercase**
4. Underscores within the token type name are preserved

**Step 3: Combine** with `_`:

```text
{lowercase_issuer}_{simplified_token_type}
```

**Examples**:

| Entry `issuer` | Token `mapping` | Resulting key |
|---|---|---|
| `"Acme"` | `Acme::Access_Token` | `acme_access_token` |
| `"Acme"` | `Acme::Id_Token` | `acme_id_token` |
| `"Dolphin"` | `Dolphin::Access_Token` | `dolphin_access_token` |
| `"Dolphin"` | `Acme::DolphinToken` | `dolphin_dolphintoken` |
| `"Microsoft"` | `Microsoft::Id_Token` | `microsoft_id_token` |

Each entity type belongs to one issuer, so a mapping names exactly one entry. A
mapping with no entry gets no key: the token is dropped. A store where two
token types derive the same key, or one derives `total_token_count`, does not
load.

Tokens are then accessible in Cedar policies as `context.tokens.{key}`, e.g.:

```cedar
context.tokens.acme_access_token.hasTag("scope")
```

### Error Handling

**Token Validation Failures**:

- Cedarling drops tokens that fail validation or entity construction.
- Authorization requires at least one successfully constructed token entity.
- If no token entity can be constructed, the call fails with `TokenValidationFailed`.

See [Inspecting dropped tokens](./cedarling-multi-issuer.md#inspecting-dropped-tokens)
for token drop reasons.

**Non-Deterministic Token Detection**:

- Only one token per mapping is used: the first accepted one
- Later tokens for the same mapping are dropped as `duplicate_token` and logged
- This prevents ambiguous policy evaluation

**Dropped tokens and `forbid` policies**:

A `forbid` policy that depends on a dropped token may fail to match.
If another policy permits the request, the authorization decision can
be Allow. When access requires a specific token, use a `forbid` policy
to deny the request if that token is absent.

See [Token failures and `forbid` policies](./cedarling-multi-issuer.md#token-failures-and-forbid-policies)
for an example.

### Custom (Non-JWT) Tokens

Multi-issuer authorization supports custom tokens, such as opaque tokens and API
keys, through the native Rust API and blocking client.

Cedarling routes tokens whose `mapping` matches a custom issuer configuration
to a registered `CustomTokenProcessor`. The processor validates the payload
and returns claims. Cedarling uses these claims to construct a token entity
under `context.tokens.{issuer}_{token_type}`.

See [Custom (Non-JWT) Token Processing](./cedarling-multi-issuer.md#custom-non-jwt-token-processing)
for issuer configuration, processor registration, timeout configuration, and
failure handling.

### Use Cases

1. **Federation Scenarios**: Applications accepting tokens from multiple identity providers
2. **API Gateways**: Validating tokens from various upstream services in a single authorization check
3. **Multi-Organization Access**: Requiring tokens from different organizations for collaborative workflows
4. **Capability-Based Authorization**: Decisions based on capabilities asserted by different issuers rather than single user identity
5. **Zero Trust Architectures**: Each token represents a verification from a different trust boundary

## Automatically Adding Entity References to the Context

Cedarling simplifies context creation by automatically including certain entities. This means you don't need to manually pass their references when using them in your policies. The entities that are auto-added depend on which authorization method you use.

**For `authorize`:**

Cedarling uses the requested action's context type in the Cedar schema to populate entity references that match the request principal's entity
type. For example, if the schema declares a `user` context attribute of type `User` and the request principal is a `User`, Cedarling populates
`context.user` with a reference to that principal.
Cedarling does not automatically construct additional principal entities. The resource is available through the Cedar `resource` variable and is
not automatically added to the context.
If a required entity reference cannot be populated, context construction fails.

**For `authorize_multi_issuer`:**

All validated token entities are placed under the `context.tokens` namespace. Each token is accessible via `context.tokens.{issuer_name}_{token_type}`. Additionally:

- `context.tokens.total_token_count` — the number of validated tokens

**Both methods** also include:

- Any [default entities](./cedarling-policy-store.md#default-entities) defined in the policy store
- Any data pushed via the [Context Data API](../tutorials/cedarling-getting-started.md#context-data-api) under `context.data`. The `data` key exists only while data is pushed, so policies check `context has data` first

When using the Context Data API with schema validation, define the `data` attribute in the action's context schema according to the
structure of the pushed data. Declare it optional if pushed data may be absent.

**Entity merging automatically resolves conflicts**, ensuring that default entities take precedence over request entities when UIDs match.

**Context merging:** Cedarling merges the request `context` with
automatically generated context entries. Duplicate top-level keys cause
a `KeyConflict` error. Cedarling does not overwrite existing values.

The request `context` must not contain keys that Cedarling adds:

- `tokens` in multi-issuer authorization.
- `data` when the Context Data API contains pushed data.
- Attributes populated with entity references from the schema in unsigned
  authorization.

**Without a schema:** In unsigned authorization, Cedarling does not automatically add schema-based entity references to the context.
Multi-issuer authorization still adds token entity references under `context.tokens`, including `total_token_count`.

Both methods retain the request context and add `context.data` when pushed data exists.

### Example Schema

Below is an example schema that illustrates how entities are used:

```cedarschema
// Jans namespace: shared infrastructure types used across namespaces.
namespace Jans {
  type Url = {
    host: String,
    path: String,
    protocol: String
  };
}

// Acme namespace: trusted issuer and token entities for the Acme IDP.
// Token entities use `tags Set<String>` for claim-based access in policies.
namespace Acme {
  entity TrustedIssuer = {
    issuer_entity_id: Jans::Url
  };

  entity Access_Token = {
    aud?: String,
    exp?: Long,
    iat?: Long,
    iss?: TrustedIssuer,
    jti?: String,
    scope?: Set<String>,
    token_type?: String,
    validated_at?: Long
  } tags Set<String>;

  entity Id_Token = {
    acr?: String,
    aud?: Set<String>,
    exp?: Long,
    iat?: Long,
    iss?: TrustedIssuer,
    jti?: String,
    sub?: String,
    role?: Set<String>,
    token_type?: String,
    validated_at?: Long
  } tags Set<String>;
}

// MyApp namespace: your business entities, principals, resources, and actions.
namespace MyApp {
  entity User = {
    country: String,
    email: String,
    sub: String,
    username: String
  };

  entity Issue = {
    country: String,
    org_id: String
  };

  // Placeholder principal type for multi-issuer actions. Cedarling never creates it.
  entity Any;

  // authorize: Cedarling fills `user` with the request principal.
  action "Update" appliesTo {
    principal: [User],
    resource: [Issue],
    context: {
      time: Long,
      user: User
    }
  };

  // authorize_multi_issuer: Cedarling fills `tokens` with the validated tokens.
  action "View" appliesTo {
    principal: [Any],
    resource: [Issue],
    context: {
      time: Long,
      tokens: {
        acme_access_token?: Acme::Access_Token,
        acme_id_token?: Acme::Id_Token,
        total_token_count: Long
      }
    }
  };
}
```

This example uses three namespaces to illustrate how they can be organized:

- **`Jans`**: shared infrastructure types (`Url`) managed by Cedarling
- **`Acme`**: trusted issuer and token entities for a specific IDP. Token entities use `tags Set<String>` to enable claim-based access in policies (e.g., `hasTag("scope")`, `getTag("scope")`)
- **`MyApp`**: your application's business entities (`User`, `Issue`), principals, resources, and actions

Cross-namespace references use fully qualified names (e.g., `Jans::Url`, `Acme::TrustedIssuer`, `Acme::Access_Token`). You can use as many namespaces as makes sense for your domain. See [Schema Requirements](./cedarling-multi-issuer.md#schema-requirements) for the token entity and `tokens` context requirements.

With this schema, Cedarling fills `context.user` for the `Update` action and `context.tokens` for the `View` action. The request supplies the remaining fields. For instance, to define the `time` in the context:

```js
let context = {
  time: 1719266610,
};
```

## Unsigned Authorization (authorize)

The `authorize` method allows making authorization decisions without JWT token verification. Use this when:

- Your application has already verified the principals through other means (for example, a host
  that assigns identities to the workloads or agents it runs)
- You need to make authorization decisions for non-token-based scenarios
- You're implementing custom authentication flows
- You're testing or prototyping without an IDP

Example usage:

```js
let input = {
  principal: {
    cedar_entity_mapping: {
      entity_type: "Jans::User",
      id: "user123"
    },
    email: "user@example.com"
  },
  action: "Jans::Action::\"View\"",
  resource: {
    cedar_entity_mapping: {
      entity_type: "Jans::Issue",
      id: "ticket-10101"
    },
    owner: "bob@acme.com",
    org_id: "Acme"
  },
  context: {
    ip_address: "54.9.21.201",
    network_type: "VPN",
    user_agent: "Chrome 125.0.6422.77 (Official Build) (arm64)",
    time: 1719266610
  }
};

// the request is passed as a JSON string
let result = await cedarling.authorize(JSON.stringify(input));
```

The `principal` and `resource` fields use `cedar_entity_mapping` to specify the Cedar entity type and ID. The remaining fields
provide the entity attribute values. Cedarling constructs entity attributes according to the Cedar schema when available. Without a schema, Cedarling infers attribute types from the supplied JSON values. See [Entity Mappings](./cedarling-entities.md#entitydata-structure) for attribute mapping and type conversion rules.

| Field | Required | Meaning |
|---|---|---|
| `principal` | no | Principal entity, as `cedar_entity_mapping` plus attributes. See [Optional principal and partial evaluation](#optional-principal-and-partial-evaluation). |
| `action` | yes | Cedar action UID, for example `Jans::Action::"View"`. |
| `resource` | yes | Resource entity, as `cedar_entity_mapping` plus attributes. |
| `context` | yes | JSON object. Pass `{}` when there is nothing to add. |
| `options` | no | Per-call metadata such as the [TRACE context](#authorize-options-and-trace-context). |

### Result

The following example shows the serialized Rust authorization result:

```json
{
  "decision": true,
  "request_id": "...",
  "response": {
    "decision": "allow",
    "reason": ["policy1"],
    "errors": []
  }
}
```

- `decision`: `true` for Allow and `false` for Deny.
- `request_id`: the identifier used to retrieve request logs when using
  the memory logger.
- `response`: the Cedar authorization response, including the decision,
  policy IDs that determined the decision, and policy evaluation errors.

See [Authz Result](./cedarling-interfaces.md#authz-result) for result
fields and diagnostic methods.

### Error Handling

The call returns an error instead of an authorization decision when
Cedarling cannot construct or validate the authorization request.
Examples include:

- An invalid Cedar action UID.
- Failure to construct the principal or resource entity.
- Failure to construct the authorization context.
- Failure to validate the entities or request against the schema.

An authorization error differs from a Deny decision. Applications
must handle both outcomes without granting access.

For batch authorization errors, see [Failure Model](#failure-model).

### Optional principal and partial evaluation

The `principal` field is optional. When omitted, Cedarling uses Cedar's partial evaluator with an unknown principal.

- Policies that do not depend on the principal can still contribute   to a concrete authorization decision.
- Policies that cannot be fully evaluated may produce residual   policies.
- If partial evaluation cannot determine a concrete decision,   Cedarling returns `Decision::Deny`. Both unresolved `permit` and
  `forbid` policies can prevent a concrete decision. In this case, the residual policy IDs are included in the response diagnostics.

This is useful for evaluating purely context- or resource-driven policies (for example, token-based decisions handed off by an upstream layer) without forcing the caller to synthesize a placeholder principal. The same partial-evaluation path is used internally by `authorize_multi_issuer`.

Example without a principal:

```js
let input = {
  // principal is omitted
  action: "Jans::Action::\"View\"",
  resource: {
    cedar_entity_mapping: {
      entity_type: "Jans::Issue",
      id: "ticket-10101"
    },
    owner: "bob@acme.com",
    org_id: "Acme"
  },
  context: {
    ip_address: "54.9.21.201",
    time: 1719266610
  }
};

// the request is passed as a JSON string
let result = await cedarling.authorize(JSON.stringify(input));
```

In Rust, pass `principal: None`:

```rust
let request = RequestUnsigned {
    principal: None,
    action: "Jans::Action::\"View\"".to_string(),
    resource: issue_entity,
    context: json!({ "ip_address": "54.9.21.201" }),
    options: AuthorizeOptions::default(),
};
let result = cedarling.authorize(request).await?;
```

The corresponding schema action must declare a placeholder principal entity type in its `appliesTo` (Cedar rejects an empty `principal: []` list at schema parse time), and policies must not constrain the principal. See the [multi-issuer schema notes](./cedarling-multi-issuer.md#cedar-schema-for-multi-issuer-actions) for details — the same rules apply.

## Batch Authorization

Both authorization methods have a batch variant: `authorize_batch` and `authorize_multi_issuer_batch`.
Unsigned batch authorization constructs the shared principal once, when supplied. Multi-issuer batch authorization processes the shared
tokens once and constructs their token entities.
Each item provides its own `resource`, `action` and `context`. All items use the shared principal or token entities and the same
snapshot of data pushed through the [Context Data API](../tutorials/cedarling-getting-started.md#context-data-api).

Use a batch when a caller needs to authorize a related set of requests as a unit — for example, deciding which N rows in a query result the current principal may see. Compared to N separate calls, the batch amortizes token validation and entity construction across every item.

### Request Shape

Both variants share a common `BatchItem`:

```json
{
  "resource": { "cedar_entity_mapping": { "entity_type": "Jans::Issue", "id": "doc-1" }, "org_id": "Acme" },
  "action": "Jans::Action::\"View\"",
  "context": {}
}
```

`context` is optional and defaults to `{}`. If any item contains a `context` value that is not a JSON object, batch validation fails
with `InvalidItemContext`, which identifies the invalid item's index. See [Failure Model](#failure-model).

`BatchAuthorizeUnsignedRequest`:

```json
{ "principal": { /* EntityData or null */ }, "items": [ /* BatchItem, ... */ ] }
```

`BatchAuthorizeMultiIssuerRequest`:

```json
{ "tokens": [ { "mapping": "Jans::Access_Token", "payload": "..." } ], "items": [ /* BatchItem, ... */ ] }
```

### Response Shape

```json
{
  "batch_id": "01945...uuidv7...",
  "results": [
    { "Ok":  { "decision": true,  "request_id": "...", "response": { ... } } },
    { "Err": { "variant": "action_parse", "message": "...", "item_index": 1 } },
    { "Ok":  { "decision": false, "request_id": "...", "response": { ... } } }
  ]
}
```

Each result is either `Ok(AuthorizeResult)`, containing an authorization decision, or `Err(BatchItemError)`, containing
an item-level error. The position of each result corresponds to the position of its request item.
Each `Ok` result has its own `request_id`. Decision logs for batch items include both the individual `request_id` and the
shared `batch_id`.
In multi-issuer batch authorization, each `Ok` result contains the same dropped token information.
See the [per-binding tutorials](../tutorials/) for binding-specific response formats and [Decision Log](./cedarling-logs.md#decision-log)
for log fields and retrieval.

### `BatchItemError` variants

| Variant slug | Meaning |
|---|---|
| `action_parse` | `action` didn't parse as a Cedar `EntityUid`. |
| `resource_build` | `resource` `EntityData` failed to build a Cedar entity. |
| `context_build` | Per-item `context` couldn't be built, for example because it contains a key that Cedarling adds. |
| `principal_build` | Principal entity construction error. In unsigned batch authorization, shared principal construction occurs before item evaluation. A failure at that stage fails the entire batch. |
| `schema_validation` | Assembled `Entities` failed schema validation. |
| `multi_issuer_entity` | Multi-issuer resource entity build failed. |
| `request_validation` | Cedar rejected the assembled request against the schema's `appliesTo`. |

Every variant carries a `message` (diagnostic, Cedar-authored — subject to change) and an `item_index` matching the failing item's position; result slots preserve positional correspondence with the items collection.

### Failure Model

| Kind | Effect |
|---|---|
| **Batch-level** | Returns an error for the entire call without a batch response. Examples include empty `items`, empty `tokens` in a multi-issuer batch, a non-object item `context`, no valid tokens in a multi-issuer batch, shared setup failures, and shared principal construction failures. |
| **Per-item** | Returns `Err(BatchItemError)` at the corresponding `results[i]` position. Examples include action parsing, resource construction, context construction, entity validation, and request validation failures during item evaluation. Other items continue to be evaluated. |

### Example

```js
// `request` is a JSON string matching the BatchAuthorizeUnsignedRequest schema
const request = JSON.stringify({
  principal: { cedar_entity_mapping: { entity_type: "Jans::User", id: "1" } },
  items: [{
    resource: { cedar_entity_mapping: { entity_type: "Jans::Issue", id: "2" } },
    action: "Jans::Action::\"Read\"",
    context: {}
  }]
});
const response = await cedarling.authorizeBatch(request);
console.log(response.batch_id);
response.results.forEach((r, i) => {
  if (r.is_ok) {
    console.log(i, r.unwrap().decision ? "allow" : "deny");
  } else {
    console.log(i, "error:", r.error.category);
  }
});
```

Multi-issuer batch takes `tokens` in place of `principal` — see [Multi-Issuer Authorization](#multi-issuer-authorization-authorize_multi_issuer-recommended) for the token contract.

## Authorize options and TRACE context

Every request type (`RequestUnsigned`, `AuthorizeMultiIssuerRequest`, `BatchAuthorizeUnsignedRequest`, `BatchAuthorizeMultiIssuerRequest`) has an optional `options` field. Options carry per-call metadata that is not a Cedar input: they never take part in policy evaluation, so the decision is the same with or without them. In a batch request, `options` applies to the whole call, not to individual items.

The only option today is `trace`, the TRACE execution context of the call. With TRACE enabled (see [Cedarling TRACE](./cedarling-trace.md)), Cedarling signs a TRACE record for each decision of a call that carries this context and sends it to Lock Server.

| Field | Required | Meaning |
|---|---|---|
| `execution_id` | yes | `trace_execution_id` issued by the execution initiator (gateway, PEP, host, agent runtime or scheduler) |
| `execution_authority` | yes | Authority that issued `execution_id`; always passed together with it |
| `workload_id` | yes | Stable id of the workload the decision is made for |
| `workload_instance_id` | no | Instance of the workload, when the host distinguishes instances |

Each value is at most 255 characters. A longer value means no record for the decision (`not_emitted_over_limit`).

The host passes already normalized values. Cedarling does not parse HTTP headers, tokens or baggage to find the context, and it never generates `execution_id` itself. A missing `trace`, or an empty required field, means the call has no execution context: no TRACE record is produced for that decision, and the decision is returned as usual. When TRACE is disabled, `options` has no effect at all.

```json
{
  "principal": { "cedar_entity_mapping": { "entity_type": "Jans::User", "id": "1" } },
  "action": "Jans::Action::\"Read\"",
  "resource": { "cedar_entity_mapping": { "entity_type": "Jans::Issue", "id": "2" } },
  "context": {},
  "options": {
    "trace": {
      "execution_id": "01J9Z3K4N6Q8R0S2T4V6W8X0Y2",
      "execution_authority": "https://gateway.example.com",
      "workload_id": "billing-service",
      "workload_instance_id": "billing-service-7f9c"
    }
  }
}
```

With TRACE enabled, the decision log entry of every decision says what happened to its record in `trace_record_status`. In a batch, each item has its own decision log entry and its own status. The field is absent when TRACE is disabled.

```json
{
    "log_kind": "Decision",
    "request_id": "019394db-f52b-7b06-88b8-a288670a32c2",
    "action": "Jans::Action::\"Read\"",
    "resource": "Jans::Issue::\"2\"",
    "decision": "ALLOW",
    "trace_record_status": "emitted"
}
```

`emitted` means the record was handed to the emitter, which sends it to Lock Server in the background; the record's `record_id` is the decision's `request_id`. A decision without a TRACE context logs `not_emitted_missing_context`. See [Record status and metrics](./cedarling-trace.md#record-status-and-metrics) for every status.

In Rust, attach options with `with_options`:

```rust
let request = request.with_options(AuthorizeOptions::with_trace(TraceContext::new(
    execution_id,
    execution_authority,
    workload_id,
)));
```

In Python, pass `options` to the request constructor:

```python
from cedarling_python import AuthorizeOptions, RequestUnsigned, TraceContext

options = AuthorizeOptions(trace=TraceContext(execution_id, execution_authority, workload_id))
request = RequestUnsigned(action=action, resource=resource, context={}, options=options)
```

In Kotlin and Swift, `options` is an optional last parameter of the authorize methods. In Java, use the `CedarlingAdapter.authorize*` overloads with a trailing `AuthorizeOptions` argument; Java code that calls the generated `Cedarling` class directly must pass the last argument itself, `null` for no options:

```java
AuthorizeOptions options = new AuthorizeOptions(
        new TraceContext(executionId, executionAuthority, workloadId, null));
AuthorizeResult result = adapter.authorize(principalJson, action, resource, context, options);
```

The WASM and C bindings take the request as JSON, so `options` is the member shown above. In Go, set the `Options` field of the request struct:

```go
request := cedarling_go.RequestUnsigned{
    Action:   action,
    Resource: resource,
    Options: &cedarling_go.AuthorizeOptions{Trace: &cedarling_go.TraceContext{
        ExecutionID:        executionID,
        ExecutionAuthority: executionAuthority,
        WorkloadID:         workloadID,
    }},
}
```

## Decision Logs

When logging is enabled, Cedarling records authorization decisions with the action, resource, decision and policy diagnostics.
Multi-issuer decision logs can include token information and `dropped_tokens` when tokens are dropped.

Batch decision logs include the shared `batch_id`. When TRACE is enabled, decision logs also include `trace_record_status`.

With the memory logger, use `get_logs_by_request_id` to retrieve log entries associated with the `request_id` returned by authorization.

See [Cedarling Audit Logs](./cedarling-logs.md#cedarling-audit-logs) for logging configuration, [Decision Log](./cedarling-logs.md#decision-log)
for log fields, and [Memory Log interface](./cedarling-logs.md#memory-log-interface) for log retrieval.

## Policy Introspection

Cedarling also provides methods to discover which policies are potentially applicable to a given authorization request **without executing authorization**. This is useful for:

- Showing operators which policies are relevant before authorization
- Supporting policy auditing and review workflows
- Debugging unexpected authorization outcomes by listing candidate policies

Two methods are available, corresponding to the two authorization methods:

- `get_matching_policies_unsigned(principal, actions, resources)`: for unsigned authorization. `principal` is optional (pass `None`/`null`). Without a principal, only policies that leave the principal unconstrained match.
- `get_matching_policies_multi_issuer(tokens, actions, resources)`: for multi-issuer authorization. Cedarling validates the tokens first and returns an error if none is valid.

Both return a list of `PolicyMetadata` objects containing the policy `id`, `effect` (permit or forbid), `annotations`, and `source` code. Cedarling matches the entity types of the principal and resources and ignores their IDs and attributes. These methods are available in the Rust and Python APIs only.

**Important:** These methods perform scope-level filtering only (principal type, action, resource type). Policies with `when`/`unless` body conditions cannot be pre-evaluated without full context, so the returned set is a superset of truly applicable policies.

See the [Interfaces](./cedarling-interfaces.md#policy-introspection) reference for full API details and examples.

## Policy Annotation Lookup

After an authorization call, the policies that determined the decision are reported by ID in `result.response.diagnostics().reason()`. Cedarling can resolve the Cedar annotations (`@key("value")`) of those policies, for example `@redirect("/upgrade")` or `@tier("premium")` so applications can act on policy metadata without a second policy-store lookup:

- `annotations_map(policy_ids)` — merges annotations of the given policies into one map (lossy on duplicate keys across policies)
- `annotation_values(policy_ids, key)` — every value of one annotation key, duplicates preserved
- `annotations_by_policy(policy_ids)` — annotations grouped by policy ID, loss-free

Unknown policy IDs are silently skipped. Resolve annotations promptly after the authorization call; a concurrent policy-store refresh may swap the store, dropping IDs that no longer resolve.

See the [Interfaces](./cedarling-interfaces.md#annotation-lookup) reference for signatures and examples, and [Policy Annotation Patterns](../patterns/annotation-patterns.md) for worked scenarios: labeling what each policy checks, multi-step flows, step-up evidence, and the design constraints behind them.
