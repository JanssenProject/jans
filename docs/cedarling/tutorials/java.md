---
tags:
  - cedarling
  - java
  - getting-started
---

# Getting Started with Cedarling Java

- [Installation](#installation)
- [Usage](#usage)

## Installation

### Using the package manager

**Prerequisites**

- Java Development Kit (JDK): version 11 or higher
- A GitHub Personal Access Token (PAT) with `read:packages` scope

GitHub Packages requires authentication even for public packages. Add your credentials to ~/.m2/settings.xml (outside the project — never commit this file). The <id> must match the repository <id> used in pom.xml:

```xml
<settings>
    <servers>
        <server>
            <id>jans</id>
            <username>YOUR_GITHUB_USERNAME</username>
            <password>YOUR_GITHUB_PAT</password>
        </server>
    </servers>
</settings>
```
Generate a PAT at GitHub → Settings → Developer settings → Personal access tokens and enable the read:packages scope.
Then add the following repository and dependency to your project's pom.xml:

```xml
<repositories>
    <repository>
        <id>jans</id>
        <name>Janssen project repository</name>
        <url>https://maven.pkg.github.com/JanssenProject/jans</url>
    </repository>
</repositories>
```

```xml
<dependency>
    <groupId>io.jans</groupId>
    <artifactId>cedarling-java</artifactId>
    <version>{version}</version>
</dependency>
```

> Replace `{version}` with the [latest stable Jans release version](https://github.com/JanssenProject/jans/releases), e.g 2.2.0.

### Building from Source

Refer to the following [guide](../developer/cedarling-kotlin.md#building-from-source) for steps to build the Java binding from source.

!!! info "Note"

    The Cedarling dependency available in the GitHub Maven Registry works only in a 
    Linux environment.

    Refer to the following [guide](../developer/cedarling-kotlin.md#building-from-source) for instructions on building the Java bindings to work 
    on macOS or Windows.

## Usage

### Initialization

We need to initialize Cedarling first.

```java

import uniffi.cedarling_uniffi.*;
import io.jans.cedarling.binding.wrapper.CedarlingAdapter;
...

/*
    * In a production environment, the bootstrap configuration should not be hardcoded.
    * Instead, it should be loaded dynamically from external sources such as environment variables,
    * configuration files, or a centralized configuration service.
    */
String bootstrapJsonStr = """
    {
    "CEDARLING_APPLICATION_NAME":   "MyApp",
    "CEDARLING_LOG_LEVEL":          "INFO",
    "CEDARLING_LOG_TYPE":           "std_out",
    "CEDARLING_POLICY_STORE_LOCAL_FN": "/path/to/policy-store.cjar"
}
""";

try {
    CedarlingAdapter adapter = new CedarlingAdapter();
    adapter.loadFromJson(bootstrapJsonStr);
} catch (CedarlingException e) {
    System.out.println("Unable to initialize Cedarling" + e.getMessage());
} catch (Exception e) {
    System.out.println("Unable to initialize Cedarling" + e.getMessage());
}

```

### Policy Store Sources

Java bindings support all native policy store source types. See [Cedarling Properties](../reference/cedarling-properties.md) for the full list of configuration options and [Policy Store Formats](../reference/cedarling-policy-store.md#policy-store-formats) for format details.

**Example configurations:**

```java
// Load from a directory
String bootstrapJsonStr = """
    {
        "CEDARLING_APPLICATION_NAME": "MyApp",
        "CEDARLING_POLICY_STORE_LOCAL_FN": "/path/to/policy-store/"
    }
    """;

// Load from a local .cjar archive (Cedar Archive)
String bootstrapJsonStr = """
    {
        "CEDARLING_APPLICATION_NAME": "MyApp",
        "CEDARLING_POLICY_STORE_LOCAL_FN": "/path/to/policy-store.cjar"
    }
    """;

// Load from a remote .cjar archive (Cedar Archive)
String bootstrapJsonStr = """
    {
        "CEDARLING_APPLICATION_NAME": "MyApp",
        "CEDARLING_POLICY_STORE_URI": "https://example.com/policy-store.cjar"
    }
    """;
```

See [Policy Store Formats](../reference/cedarling-policy-store.md#policy-store-formats) for more details.

### Authorization

Cedarling provides two authorization methods. Both return a decision for an action on a resource in a context. They differ in where the identity data comes from:

- [**Token-based authorization**](#token-based-authorization-multi-issuer): the app passes JSON Web Tokens (JWTs). The Cedarling validates them and maps them to Cedar entities under `context.tokens`.
- [**`authorize`**](#authorize): the app passes the principal directly, for example a user from its own login or a workload or service without a token.

#### Token-based authorization (multi-issuer)

For token-based authorization, use `authorizeMultiIssuer` which processes JWT tokens and maps them to Cedar entities based on the token types declared in your policy store's [`trusted-issuers.json`](../reference/cedarling-policy-store.md#trusted-issuersjson).

**1. Prepare tokens**

Tokens are provided as a Map<String, String> with token type as key and its JWT format as value:

```java
Map<String, String> tokens = new HashMap<>();
tokens.put("Jans::Access_token", "<access_token_jwt>");
tokens.put("Jans::id_token", "<id_token_jwt>");
tokens.put("Jans::Userinfo_token", "<userinfo_token_jwt>");
```

**2. Define the resource**

```java
String resourceString = """
    {
        "cedar_entity_mapping": {
            "entity_type": "Jans::Application", 
            "id": "app_id_001"
        },
        "name": "App Name",
        "url": {
            "host": "example.com",
            "path": "/admin-dashboard",
            "protocol": "https"
        }
    }
    """;
JSONObject resource = new JSONObject(resourceString);

```

**3. Define the action**

```java
String action = "Jans::Action::\"Read\"";
```

**4. Define Context (optional)**

```java
String contextString = "{}";
JSONObject context = new JSONObject(contextString);
```

**5. Authorize**

```java

MultiIssuerAuthorizeResult result = adapter.authorizeMultiIssuer(tokens, action, resource, context);

if(result.getDecision()) {
    System.out.println("Access granted");
} else {
        System.out.println("Access denied");
}
```

See [Multi-Issuer Authorization](../reference/cedarling-multi-issuer.md) for more details.

#### `authorize`

To pass the principal directly, use `authorize` (JSON principal string, or `null` for no principal) or `authorizeEntity` (optional `EntityData`).

**1. Define the resource:**

This represents the _resource_ that the action will be performed on, such as a protected API endpoint or file.

```java
JSONObject resource = new JSONObject();
resource.put("cedar_entity_mapping", new JSONObject()
    .put("entity_type", "Jans::Issue")
    .put("id", "admin_ui_id"));
resource.put("name", "App Name");
resource.put("permission", "view_clients");
```

**2. Define the action:**

An _action_ represents what the principal is trying to do to the resource. For example, read, write, or delete operations.

```java
String action = "Jans::Action::\"Update\"";
```

**3. Define Context**

The _context_ represents additional data that may affect the authorization decision.

```java
JSONObject context = new JSONObject();
```

**4. Define the principal (optional)**

```java
EntityData principal =
    EntityData.Companion.fromJson(new JSONObject()
        .put("cedar_entity_mapping", new JSONObject()
            .put("entity_type", "Jans::Workload")
            .put("id", "workload_123"))
        .put("client_id", "my_client")
        .toString());
// Or pass null to `authorizeEntity` / null principal JSON to `authorize`
// when using partial evaluation without a principal.
```

**5. Authorize**

```java
AuthorizeResult result = adapter.authorizeEntity(principal, action, resource, context);
if(result.getDecision()) {
    System.out.println("Access granted");
} else {
    System.out.println("Access denied");
}
```

#### Batch Authorization

Each entry in `getResults()` is a `BatchItemUnsignedOutcome` sealed subclass — `Success` when Cedar reached a decision, `Failed` otherwise. Positional mapping to `items[i]` is preserved for both branches; the shared `batch_id` (UUIDv7) is stamped on every per-item decision-log entry. `CedarlingAdapter` exposes static `isOk` / `unwrap` / `getError` helpers so JDK 11 callers don't need pattern-matching `instanceof`. Build items with `adapter.batchItemFromJson(resource, action, context)`:

```java
List<BatchItem> items = List.of(
    adapter.batchItemFromJson(doc1Resource, "Jans::Action::\"View\"", new JSONObject()),
    adapter.batchItemFromJson(doc2Resource, "Jans::Action::\"View\"", new JSONObject())
);

BatchAuthorizeUnsignedResponse response =
    adapter.authorizeBatchEntity(principal, items);

System.out.println("batch_id: " + response.getBatchId());
for (int i = 0; i < response.getResults().size(); i++) {
    BatchItemUnsignedOutcome r = response.getResults().get(i);
    if (CedarlingAdapter.isOk(r)) {
        AuthorizeResult ok = CedarlingAdapter.unwrap(r);
        System.out.println("item " + i + ": " + (ok.getDecision() ? "allow" : "deny"));
    } else {
        BatchItemError err = CedarlingAdapter.getError(r);
        System.out.println("item " + i + ": build error: "
                + err.getCategory() + " at index " + err.getItemIndex());
    }
}
```

For multi-issuer, call `adapter.authorizeMultiIssuerBatch(tokens, items)` — either `List<TokenInput>` or a `Map<String, String>` of mapping → JWT is accepted. Each `getResults().get(i)` is a `BatchItemMultiIssuerOutcome`; the same `CedarlingAdapter.isOk / unwrap / getError` helpers are overloaded for it. Pass `null` for `context` on `batchItemFromJson` to default to `{}`. See [Batch Authorization](../reference/cedarling-authz.md#batch-authorization) for the request / response shape, failure model, and `BatchItemError` variant list.

#### Custom policies

To add policies to one request (say, the rules of one tenant), compile them once and pass the handle as the last argument. Every `authorize*` method of the adapter has an overload for it after `options`, except the deprecated `authorizeUnsigned*` names.

```java
// Keep the handle and reuse it across requests.
CustomPolicies policies;
try {
    policies = CustomPolicies.Companion.compile("tenant-42", policyText);
} catch (CompileCustomPoliciesException.Parse e) {
    throw new IllegalStateException("tenant-42 has invalid policies: " + e.getErrorMsg(), e);
}

AuthorizeResult result =
    adapter.authorizeEntity(principal, action, resource, context, null, policies);
```

Compile at startup and when a tenant's text changes, not per request. If compiling fails, do not continue without the tenant's policies: a `forbid` in them would not apply.

Each kind of error has its own subclass of `CompileCustomPoliciesException`. `InvalidSetId` has the rejected id in `getSetId()`. `TemplateNotSupported`, `InvalidPolicyId` and `DuplicatePolicyId` have the policy id in `getId()`.

Do not call `close()` while a request on any thread uses the handle. You can also leave it to the garbage collector. The adapter throws `IllegalStateException` for a handle that is already closed. The generated `Cedarling` class does not check this, and a closed handle can crash the JVM.

See [Custom policies per request](../reference/cedarling-authz.md#custom-policies-per-request) for the rules.

### Logging

The logs could be retrieved using the `pop_logs` function.

```java
// Get all logs and clear the buffer
List<String> logEntrys = adapter.popLogs();
// Get a specific log by ID
List<String> logEntrys = adapter.getLogIds();
String logEntry = adapter.getLogById(logEntrys.get(0));
// Get logs by tag (e.g., "System")
adapter.getLogsByTag("System");
```

## Defined API

Defined APIs are listed in the [Cedarling Java API documentation](https://janssenproject.github.io/developer-docs/cedarling-java/cedarling-java/io.jans.cedarling.binding.wrapper/-cedarling-adapter/index.html).

## See Also

- [Cedarling TBAC quickstart](../quick-start/cedarling-quick-start.md#implement-rbac-using-signed-tokens-tbac)
- [Cedarling `authorize` quickstart](../quick-start/cedarling-quick-start.md#implement-rbac-using-authorize)
