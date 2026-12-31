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

An authorization request contains the action, the resource, the context (optional for
`authorize_with_tokens`), and the identity data in one of two forms:

* With `authorize`, the app supplies the principal as entity data, or omits it. See
  [Authorization](#authorization-authorize).
* With `authorize_with_tokens`, the app passes tokens and no principal. The Cedarling
  validates each token and turns it into a Cedar entity under `context.tokens`, named after its
  trusted issuer and token type (for example `context.tokens.bar_access_token`). Policies read
  the caller's identity from these token entities. See
  [Multi-issuer authorization](#multi-issuer-authorization-authorize_with_tokens).

The resource becomes a Cedar entity too. Policies then compare principal attributes or token
claims with resource attributes. The diagram shows the token form: the access token lists the
customers the caller supports, and the policy allows the request because the ticket belongs to
one of them.

![Diagram showing Cedarling authorization flow: tokens and a resource become entities that a policy evaluates](../../assets/cedarling/cedarling-authz.png)

Policies can express RBAC conditions, ABAC conditions, or both. For example, a policy may allow
Admins to access a "private" Resource from the private network during business hours. "Admins" is
the role, read from a principal attribute or a token claim such as `role` or `memberOf`, and the
other conditions are ABAC.

## Which authorization method should I use?

Cedarling provides two authorization methods. Choose the one that fits your deployment:

| | `authorize_with_tokens` | `authorize` |
|---|---|---|
| **When to use** | Your app provides JWTs or custom non-JWT tokens for authorization | Your app has already established the principal's identity and provides entity data directly |
| **JWT validation** | Yes — signature and status validation; `exp`/`nbf` are checked when present and required when listed in `required_claims` | No — accepts raw entity data as-is |
| **Principal source** | No explicit principal. Validated tokens become entities in `context.tokens`. | Supplied by the app, or omitted for partial evaluation |
| **Typical scenarios** | Apps with OIDC/OAuth 2.0 IDPs, federation, API gateways | Workloads and agents whose identity the host system already established, service-to-service with upstream verification, custom auth flows |
| **Trust** | By default, Cedarling verifies token authenticity itself | Cedarling relies on the principal identity supplied by the calling app |

## Multi-issuer authorization (authorize_with_tokens)

The `authorize_with_tokens` method makes authorization decisions using tokens from one or more issuers. It supports JWTs and custom non-JWT tokens.

This method does **not** use a principal entity. Policies read identity data from token claims placed in the context. Each validated token becomes a Cedar entity accessible via `context.tokens.{issuer_name}_{token_type}`.

The OIDC [`id_token`](https://openid.net/specs/openid-connect-core-1_0.html#IDToken) JWT
represents a Person authentication event. The
[JWT access token](https://datatracker.ietf.org/doc/html/rfc9068) represents a Workload
authentication event. These tokens contain other contextual data. The `id_token` provides information about the user's identity, authentication time, and
authentication method. It can also contain other claims such as the user's roles. An OAuth 2.0 access token can tell you information about the Workload that obtained
the JWT and its extent of access as defined by the OAuth 2.0 Authorization Server (the values of the
[`scope` claim](https://datatracker.ietf.org/doc/html/rfc9068#section-2.2.3)). Domains often add
business-specific claims to the access token for policy evaluation.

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
   - `payload`: The JWT token string, or the raw payload of a [custom (non-JWT) token](#custom-tokens-without-jwts)

2. **Token Validation**: Cedarling selects the processing path based on the token's `mapping` in the policy store:
   - JWTs: Cedarling validates tokens according to the configured [JWT validation](./cedarling-jwt-validation.md) requirements.
   - Custom tokens: A registered `CustomTokenProcessor` validates the payload and returns claims for entity construction.

3. **Entity Creation**: Cedarling constructs a Cedar entity for each
   token that passes processing.

    - Cedarling stores metadata for each token in the attributes `token_type`,
      `jti`, `iss`, `exp`, and `validated_at`, where applicable.
    - For JWTs, `iss` references the issuer's `TrustedIssuer` entity.
      For custom tokens, `iss` is the lowercased issuer name as a string.
    - Cedarling stores JWT claims other than `iss`, `jti`, and `exp` as
      entity tags of type `Set<String>`.

    See [Token Entities](./cedarling-entities.md#token-entities)
    for attribute mapping and tag access.

4. **Context Building**: Valid tokens are organized into a `tokens` collection with predictable naming:
   - Field naming: `{issuer_name}_{token_type}`
   - Example: `context.tokens.acme_access_token`, `context.tokens.google_id_token`
   - The issuer name comes from the policy store entry that declares the mapping,
      not from the token's `iss` claim (see [Naming token fields](#token-collection-naming-convention)).

5. **Policy Evaluation**: Policies evaluate based on token entities in context without requiring a principal

### Request fields

| Field | Required | Meaning |
|---|---|---|
| `tokens` | yes | Array of `TokenInput` objects (`mapping`, `payload`). Must not be empty. |
| `resource` | yes | Resource entity, as `cedar_entity_mapping` plus attributes. |
| `action` | yes | Cedar action UID, for example `Jans::Action::"Read"`. |
| `context` | no | Accepts a JSON object or `null`. Cedarling uses an empty object if you omit the field or set it to `null`. Other values fail validation. |
| `options` | no | Per-call metadata such as the [TRACE context](#authorize-options-and-trace-context). |

Cedarling drops tokens whose `mapping` or `payload` is empty or consists entirely of whitespace.
When authorization returns a result, Cedarling reports these tokens as `invalid_input` in `dropped_tokens`.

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
let result = await cedarling.authorizeWithTokens(JSON.stringify(request));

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
- `request_id`: the identifier for retrieving decision logs from the memory logger.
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
Cedarling accepts every token.

Apps should inspect `dropped_tokens` regardless of the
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

**Step 1 — Issuer**: the entry's `issuer`, lowercased (e.g. `"Acme"` --> `acme`).

**Step 2 — Token Type Simplification**:

1. Take the `mapping` field from the `TokenInput` (e.g., `"Jans::Access_Token"`)
2. Split by the Cedar namespace separator `::` and take only the **last segment**
3. Convert to **lowercase**
4. Underscores within the token type name are preserved

**Step 3 — Combine** with `_`:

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

**Token validation failures**:

- Cedarling logs tokens that fail validation or entity construction and excludes them from further processing. Authorization continues with the remaining token entities.
- If no token passes validation, the call fails with `TokenValidationFailed`.
- If tokens pass validation but none produce a Cedar entity, the call fails with `NoValidTokens`.

**Dropped tokens and `forbid` policies**:

When Cedarling drops a token, policies that require its presence do not match, while policies that check for its absence can still match.
If you want to make the presence of a specific token mandatory for an access decision,
use a `forbid` policy to deny the request if that token is absent.

See [Token failures and `forbid` policies](./cedarling-multi-issuer.md#token-failures-and-forbid-policies)
for an example.

**Non-Deterministic Token Detection**:

- Only one token per mapping is used: the first accepted one
- Later tokens for the same mapping are dropped as `duplicate_token` and logged
- This prevents ambiguous policy evaluation

### Custom tokens without JWTs

Multi-issuer authorization supports custom tokens, such as opaque tokens and API
keys. This feature is available through the native Rust API and blocking client.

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
Cedarling does not automatically construct other principal entities. The resource is available through the Cedar `resource` variable and is
not automatically added to the context.
If Cedarling cannot populate a required entity reference, context construction fails with `MissingEntityId`.
Cedarling omits optional entity references when no matching entity exists.

**For `authorize_with_tokens`:**

All validated token entities are placed under the `context.tokens` namespace. Each token is accessible via `context.tokens.{issuer_name}_{token_type}`. Additionally:

- `context.tokens.total_token_count` — the number of validated tokens

**Both methods** also include:

- Any [default entities](./cedarling-policy-store.md#default-entities) defined in the policy store
- Any data pushed via the [Context Data API](../tutorials/cedarling-getting-started.md#context-data-api) under `context.data`. Cedarling adds the `data` key when pushed data exists. Policies should check `context has data` before accessing its fields. If the policy store has a schema, declare `data` as an optional context attribute of each action. Otherwise, request for that action fails after an app pushes data. See [Schema Requirements](./cedarling-interfaces.md#schema-requirements).

**Entity merging automatically resolves conflicts**, ensuring that default entities take precedence over request entities when UIDs match.

**Context merging:** Cedarling merges the request `context` with automatically generated context entries. Duplicate top-level keys cause a `BuildContextError::KeyConflict` error. Cedarling does not overwrite existing values.

The request `context` must not contain keys that Cedarling adds:

- `tokens` in multi-issuer authorization.
- `data` when pushed context data exists.
- Attributes populated with entity references from the schema in `authorize`.

**Without a schema:** `authorize` does not automatically add schema-based entity references to the context.
Multi-issuer authorization still adds token entity references under `context.tokens`, including `total_token_count`.

Both methods keep the request context and add `context.data` when pushed data exists.

### Example Policy

Below is an example policy schema that illustrates how entities are used:

```cedarschema
// Jans namespace: shared infrastructure types used across namespaces.
namespace Jans {
  type Url = {
    host: String,
    path: String,
    protocol: String
  };
}

// Acme namespace: trusted issuer and token entities.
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

// MyApp namespace: business entities and actions.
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

  // Placeholder principal type for multi-issuer authorization.
  entity Any;

  // Authorization with `authorize`.
  action "Update" appliesTo {
    principal: [User],
    resource: [Issue],
    context: {
      time: Long,
      user: User
    }
  };

  // Multi-issuer authorization.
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

- **`Jans`** — shared infrastructure types (`Url`) managed by Cedarling
- **`Acme`** — trusted issuer and token entities for a specific IDP. Token entities use `tags Set<String>` to enable claim-based access in policies (e.g., `hasTag("scope")`, `getTag("scope")`)
- **`MyApp`** - your app's business entities (`User`, `Issue`), principals, resources, and actions

Cross-namespace references use fully qualified names (for example, `Jans::Url`, `Acme::TrustedIssuer`, `Acme::Access_Token`). You can use the number of namespaces that suits your domain.

With this schema, Cedarling populates `context.user` when using `authorize` for the `Update` action and `context.tokens` when using `authorize_with_tokens` for the `View` action.

For both actions, the request context contains the `time` attribute:

```js
let context = {
  time: 1719266610,
};
```

## Authorization (`authorize`)

With `authorize`, the app supplies the principal and resource as entity data and the
required context as a JSON object, and the Cedarling evaluates them without token validation. Use `authorize` when:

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

The `principal` field uses `cedar_entity_mapping` to define its Cedar entity type and ID. When a schema is available, Cedarling ignores attributes that the schema does not declare. Missing required attributes cause an error.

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
- `response`: the Cedar authorization response. It contains the decision
  and policy IDs that determined it. It also includes policy evaluation errors.

See [Authz Result](./cedarling-interfaces.md#authz-result) for result
fields and diagnostic methods.

### Error handling

The call returns an error if Cedarling cannot construct the authorization
request or if the request fails validation.
Examples include:

- An invalid Cedar action UID.
- Failure to construct the principal or resource entity.
- Failure to construct the authorization context.
- Entities or requests that fail schema validation.

In Rust, these failures return an `AuthorizeError` instead of an
`AuthorizeResult`.

An authorization error differs from a Deny decision. Apps
must handle both outcomes without granting access.

For batch authorization errors, see [Failure Model](#failure-model).

### Optional principal and partial evaluation

The `principal` field is optional. When omitted, Cedarling uses Cedar's partial evaluator to evaluate the request against all policies.

- Policies whose scope and conditions do not depend on the principal can still resolve to `Allow` even without a principal.
- Policies that do depend on the principal produce _residuals_ — partially-evaluated expressions that cannot decide without the missing principal information.
- If partial evaluation cannot determine a concrete decision, Cedarling returns `Decision::Deny`. Both unresolved `permit` and
  `forbid` policies can prevent a concrete decision. Cedarling includes the residual policy IDs in the response diagnostics.

This is useful for evaluating purely context- or resource-driven policies, such as token-based decisions handed off by an upstream layer, without forcing the caller to synthesize a placeholder principal. `authorize_with_tokens` uses the same partial-evaluation path internally.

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
    custom_policies: None,
};
let result = cedarling.authorize(request).await?;
```

The corresponding schema action must declare a placeholder principal entity type in its `appliesTo` (Cedar rejects an empty `principal: []` list at schema parse time), and policies must not constrain the principal. See the [multi-issuer schema notes](./cedarling-multi-issuer.md#cedar-schema-for-multi-issuer-actions) for details — the same rules apply.

## Batch Authorization

Both authorization methods have a batch variant: `authorize_batch` and `authorize_with_tokens_batch`. Each runs one setup phase (principal build, or JWT + status-list validation) and then evaluates N `{resource, action, context}` items against that shared snapshot.

Use a batch when a caller needs to authorize a related set of requests as a unit — for example, deciding which N rows in a query result the current principal may see. Compared to N separate calls, the batch amortizes token validation and entity construction across every item.

Both batch variants capture pushed context data once and use the same snapshot for every item.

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

Each slot is `Ok(AuthorizeResult)` (Cedar reached a decision) or `Err(BatchItemError)` (Cedarling couldn't build the item). `results[i]` corresponds to `items[i]`, including `Err` slots. Each `Ok` result has its own `request_id`, distinct from the shared `batch_id`. Cedarling adds the `batch_id` (UUIDv7) to every per-item decision-log entry. Retrieve these entries via `LogStorage::get_logs_by_request_id(batch_id.to_string())`. Each binding represents the `Ok`/`Err` split using a structure idiomatic to its language. See [per-binding tutorials](../tutorials/).

### `BatchItemError` variants

| Variant slug | Meaning |
|---|---|
| `action_parse` | `action` didn't parse as a Cedar `EntityUid`. |
| `resource_build` | `resource` `EntityData` failed to build a Cedar entity. |
| `context_build` | Per-item `context` couldn't be built. |
| `principal_build` | Not returned by batch calls: a principal that fails to build fails the whole call (see [Failure Model](#failure-model)). |
| `schema_validation` | Assembled `Entities` failed schema validation. |
| `multi_issuer_entity` | Multi-issuer resource entity build failed. |
| `request_validation` | Cedar rejected the assembled request against the schema's `appliesTo`. |

Every variant carries a `message` (diagnostic, Cedar-authored — subject to change) and an `item_index` matching the failing item's position; result slots preserve positional correspondence with the items collection.

### Failure Model

| Kind | Effect |
|---|---|
| **Batch-level** | Returns an error for the entire call without a batch response. Examples include empty `items`, empty `tokens` in a multi-issuer batch, a non-object item `context`, no valid tokens in a multi-issuer batch, shared setup failures, and shared principal construction failures. |
| **Per-item** (any preceding variant except `principal_build`) | Cedarling returns `Err(BatchItemError)` at `results[i]`. Other items remain unaffected. |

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

Multi-issuer batch takes `tokens` in place of `principal`. See [Multi-issuer authorization](#multi-issuer-authorization-authorize_with_tokens) for the token contract.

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

## Custom policies per request

A multi-tenant host can pass extra policies with a request, without adding them to the shared policy store. Cedar decides as if they were part of the store for that request:

- any satisfied `forbid`, from the store or the custom set, gives Deny;
- otherwise any satisfied `permit`, from either, gives Allow;
- otherwise Deny.

The Rust API supports custom policies, but the language bindings do not. Every request type has an optional `custom_policies` field and a `with_custom_policies` builder. A batch applies one set to all its items. The field is not part of the JSON form of a request.

```rust
let policies = CustomPolicies::compile(
    "tenant-42",
    r#"
    @id("read-own-docs")
    permit(principal, action == Jans::Action::"Read", resource is Jans::Document)
    when { resource.owner == principal };
    "#,
)?;

let request = RequestUnsigned {
    principal: Some(user),
    action: "Jans::Action::\"Read\"".to_string(),
    resource: document,
    context: json!({}),
    options: AuthorizeOptions::default(),
    custom_policies: Some(policies.clone()),
};
let result = cedarling.authorize(request).await?;
```

### Compiling a set

`CustomPolicies::compile(set_id, policy_text)` takes Cedar policy text and returns a handle. Compiling parses the whole text, so do it outside the request path: at startup and when a tenant's text changes. Keep one handle per tenant and pass a clone with each request. Cloning does not copy the policies. A handle does not depend on a `Cedarling` instance: you can use one handle with different instances, and a policy store refresh does not affect it.

- `set_id` must consist of one or more alphanumerics, `_`, `-` or `:`.
- Each policy gets the id `{set_id}/{id}`, where `id` is its `@id("...")` annotation. An `id` follows the same character rule as `set_id` and must be unique in the set.
- Put `@id` on every policy. Without it Cedar numbers the policies by position (`policy0`, `policy1`). An edit to the text can then change the ids in results and logs.
- The text must contain at least one policy, and no templates.
- The expression depth of a policy must not exceed 24. See [Expression depth](#expression-depth).
- Policies are not checked against the schema. Cedar skips a policy that fails with an error and reports it in `diagnostics().errors()`, as for store policies.

Ids with `/` never match the ids of an archive (`.cjar`) or directory store. Legacy JSON and YAML stores accept any id, so avoid `/` there.

The [partial evaluation](#optional-principal-and-partial-evaluation) rules apply to both sets together when a request has no principal, as in every multi-issuer request. If Cedar cannot decide a `forbid` without the principal, the result is Deny even when a custom `permit` applies. Cedar evaluates conditions in order, and the principal in the policy scope comes first. If the left side of `&&` is false, Cedar skips the right side. A `forbid` with `when { resource.restricted && principal.guest }` does not block a request for an unrestricted resource. The reverse order blocks it, and so does `||` in place of `&&`.

The ids of custom policies appear in `diagnostics().reason()` and in the decision log. The `policy_stats` metrics do not list them. A decision counts once under `{set_id}/*` if at least one policy of the set determined it. These metrics have one entry per `set_id`, so keep the `set_id` of a tenant the same when its text changes. Look up the annotations of custom policies on the handle (`annotations_map`, `annotation_values`, `annotations_by_policy`). The methods of the same name on `Cedarling` do not return them.

The [decision log](./cedarling-logs.md#decision-log) identifies the custom set of each request. [TRACE records](./cedarling-trace.md) do not: their `bundle_hash` covers the policy store alone. A replay against that archive can give a different decision. Compare such records with the decision log.

### Expression depth

`CustomPolicies::compile` returns a `Parse` error for a policy with an expression depth above 24. The limit prevents a stack overflow, which would abort the host process. Parentheses, `if`, nested sets and records add depth, and so does each condition in a chain of `||` or `&&`. A chain of 15 simple conditions, such as `context.geo.country == "US"`, is within the limit. The longest allowed chain depends on the conditions and the rest of the policy.

To reduce the depth of a policy:

- Compare one attribute with many values through a set. The number of values does not add depth:

    ```cedar
    permit(principal, action, resource)
    when { ["US", "CA", "MX"].contains(resource.country) };
    ```

- Split a long `&&` chain into several `when` clauses. Cedar requires all of them to be true:

    ```cedar
    permit(principal, action, resource)
    when { resource.published && resource.reviewed }
    when { context.mfa && context.device_trusted };
    ```

- Split a long `||` chain into several policies with the same effect. One satisfied policy is enough:

    ```cedar
    @id("read-as-owner")
    permit(principal, action, resource)
    when { resource.owner == principal };

    @id("read-as-editor")
    permit(principal, action, resource)
    when { resource.editors.contains(principal) };
    ```

- Replace nested `if` expressions with separate policies, one for each case.

### Trust model

Cedarling does not limit what a custom `permit` may allow: `permit(principal, action, resource);` allows every request that no `forbid` stops. If tenants write their own policies, bound them with `forbid` policies in the store, because a store `forbid` always wins. This one keeps tenants apart:

```cedar
@id("tenant-isolation")
forbid(principal, action, resource)
unless {
  principal has tenant && resource has tenant && principal.tenant == resource.tenant
};
```

This example is for requests with a principal. Without one, as in every multi-issuer request, Cedar cannot decide this `forbid`, and Cedarling denies the request. For those requests, compare token claims in `context.tokens` with the resource instead.

Write such a `forbid` so that it cannot fail with an error, as the `has` checks do here: Cedar skips a policy that fails, and a skipped `forbid` denies nothing.

## Policy Introspection

Cedarling also provides methods to discover which policies are potentially applicable to a given authorization request **without executing authorization**. This is useful for:

- Showing operators which policies are relevant before authorization
- Supporting policy auditing and review workflows
- Debugging unexpected authorization outcomes by listing candidate policies

The policy introspection methods are:

- `get_matching_policies_unsigned(principal, actions, resources)`: for `authorize`. The `principal` parameter is optional (pass `None` or `null`). Without a principal, policies with a principal constraint do not match.
- `get_matching_policies_multi_issuer(tokens, actions, resources)`: for multi-issuer authorization. Cedarling validates the tokens first and returns an error if none is valid.

Both methods return a list of `PolicyMetadata` objects containing the
policy `id`, `effect` (permit or forbid), `annotations`, and `source` code.
They search only the policy store, not [custom policies](#custom-policies-per-request).

Cedarling matches the entity types of the principal and resources without
considering their IDs or attributes. The Rust and Python APIs provide
these methods.

**Important:** These methods perform scope-level filtering only (principal type, action, resource type). Policies with `when`/`unless` body conditions cannot be pre-evaluated without full context, so the returned set is a superset of truly applicable policies.

See the [Interfaces](./cedarling-interfaces.md#policy-introspection) reference for full API details and examples.

## Policy Annotation Lookup

After an authorization call, the policies that determined the decision are reported by ID in `result.response.diagnostics().reason()`. Cedarling can resolve the Cedar annotations (`@key("value")`) of those policies, for example `@redirect("/upgrade")` or `@tier("premium")` so applications can act on policy metadata without a second policy-store lookup:

- `annotations_map(policy_ids)` — merges annotations of the given policies into one map (lossy on duplicate keys across policies)
- `annotation_values(policy_ids, key)` — every value of one annotation key, duplicates preserved
- `annotations_by_policy(policy_ids)` — annotations grouped by policy ID, loss-free

Unknown policy IDs are silently skipped. Resolve annotations promptly after the authorization call; a concurrent policy-store refresh may swap the store, dropping IDs that no longer resolve.

See the [Interfaces](./cedarling-interfaces.md#annotation-lookup) reference for signatures and examples, and [Policy Annotation Patterns](../patterns/annotation-patterns.md) for worked scenarios: labeling what each policy checks, multi-step flows, step-up evidence, and the design constraints behind them.
