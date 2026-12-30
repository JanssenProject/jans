---
tags:
  - cedarling
  - kotlin
  - getting-started
---

# Getting Started with Cedarling Kotlin

- [Installation](#installation)
- [Usage](#usage)

## Installation

### Prerequisites

- Java Development Kit (JDK): version 11 or higher
- A Kotlin/Gradle project (Gradle Kotlin DSL recommended)
- A GitHub Personal Access Token (PAT) with `read:packages` scope

### Add the repository and dependency

GitHub Packages requires authentication even for public packages. Store your credentials in `~/.gradle/gradle.properties` (outside the project — never commit this file):

```properties
gpr.user=YOUR_GITHUB_USERNAME
gpr.token=YOUR_GITHUB_PAT
```

Then in your `build.gradle.kts`:

```kotlin
repositories {
    mavenCentral()
    maven {
        name = "jans"
        url = uri("https://maven.pkg.github.com/JanssenProject/jans")
        credentials {
            username = project.findProperty("gpr.user") as String?
                ?: System.getenv("GITHUB_USERNAME")
            password = project.findProperty("gpr.token") as String?
                ?: System.getenv("GITHUB_TOKEN")
        }
    }
}

dependencies {
    implementation(kotlin("stdlib"))
    implementation("io.jans:cedarling-java:2.2.0")
}
```

> Replace `2.2.0` with the [latest stable Jans release](https://github.com/JanssenProject/jans/releases).

After editing `build.gradle.kts`, click **Load Gradle Changes** in IntelliJ (or press the 🐘 elephant icon) to sync.

### Building from Source

The same Cedarling java binding dependency is used here. Refer to the following [guide](../developer/cedarling-kotlin.md#building-from-source) for steps to build the Java binding from source.

!!! info "Note"
    
    The Cedarling dependency available in the GitHub Maven Registry works only in a 
    Linux environment.

    Refer to the following [guide](../developer/cedarling-kotlin.md#building-from-source) for instructions on building the Java bindings to work 
    on macOS or Windows.

---

## Usage

### Initialization

Initialize Cedarling with a JSON bootstrap configuration before making any authorization calls.

```kotlin
import uniffi.cedarling_uniffi.*
import io.jans.cedarling.binding.wrapper.CedarlingAdapter

/*
 * In a production environment, the bootstrap configuration should not be hardcoded.
 * Instead, load it dynamically from environment variables, configuration files,
 * or a centralized configuration service.
 */
val bootstrapJson = """
    {
        "CEDARLING_APPLICATION_NAME":      "MyApp",
        "CEDARLING_LOG_LEVEL":             "INFO",
        "CEDARLING_LOG_TYPE":              "std_out",
        "CEDARLING_POLICY_STORE_LOCAL_FN": "/path/to/policy-store.cjar"
    }
""".trimIndent()

val adapter = try {
    CedarlingAdapter().also { it.loadFromJson(bootstrapJson) }
} catch (e: CedarlingException) {
    println("Unable to initialize Cedarling: ${e.message}")
    return
} catch (e: Exception) {
    println("Unable to initialize Cedarling: ${e.message}")
    return
}
```

---

### Policy Store Sources

Java bindings support all native policy store source types. See [Cedarling Properties](../reference/cedarling-properties.md) for the full list of configuration options and [Policy Store Formats](../reference/cedarling-policy-store.md#policy-store-formats) for format details.

**Example configurations:**

```kotlin
// Load from a directory
val bootstrapJson = """
    {
        "CEDARLING_APPLICATION_NAME":      "MyApp",
        "CEDARLING_POLICY_STORE_LOCAL_FN": "/path/to/policy-store/"
    }
""".trimIndent()

// Load from a local .cjar archive (Cedar Archive)
val bootstrapJson = """
    {
        "CEDARLING_APPLICATION_NAME":      "MyApp",
        "CEDARLING_POLICY_STORE_LOCAL_FN": "/path/to/policy-store.cjar"
    }
""".trimIndent()

// Load from a remote .cjar archive (Cedar Archive)
val bootstrapJson = """
    {
        "CEDARLING_APPLICATION_NAME": "MyApp",
        "CEDARLING_POLICY_STORE_URI": "https://example.com/policy-store.cjar"
    }
""".trimIndent()
```

See [Policy Store Formats](../reference/cedarling-policy-store.md#policy-store-formats) for more details.

---

### Authorization

Cedarling provides two authorization methods. Both return a decision for an action on a resource in a context. They differ in where the identity data comes from:

- [**Token-based authorization**](#token-based-authorization-multi-issuer): the app passes JSON Web Tokens (JWTs). The Cedarling validates them and maps them to Cedar entities under `context.tokens`.
- [**`authorize`**](#authorize): the app passes the principal directly, for example a user from its own login or a workload or service without a token.

---

#### Token-based authorization (multi-issuer)

For token-based authorization, use `authorizeMultiIssuer` which processes JWT tokens and maps them to Cedar entities based on the token types declared in your policy store's [`trusted-issuers.json`](../reference/cedarling-policy-store.md#trusted-issuersjson).

**1. Prepare tokens**

Tokens are provided as a `Map<String, String>` with the token type as key and its JWT value:

```kotlin
val tokens = mapOf(
    "Jans::Access_token"   to "<access_token_jwt>",
    "Jans::id_token"       to "<id_token_jwt>",
    "Jans::Userinfo_token" to "<userinfo_token_jwt>"
)
```

**2. Define the resource**

```kotlin
import org.json.JSONObject

val resource = JSONObject("""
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
""".trimIndent())
```

**3. Define the action**

```kotlin
val action = """Jans::Action::"Read""""
```

**4. Define context (optional)**

```kotlin
val context = JSONObject("{}")
```

**5. Authorize**

```kotlin
val result = adapter.authorizeMultiIssuer(tokens, action, resource, context)

if (result.decision) {
    println("Access granted")
} else {
    println("Access denied")
}
```

See [Multi-Issuer Authorization](../reference/cedarling-multi-issuer.md) for more details.

---

#### `authorize`

To pass the principal directly, use `authorize` (JSON principal string, or `null` for no principal) or `authorizeEntity` (optional `EntityData`).

**1. Define the resource**

This represents the _resource_ that the action will be performed on, such as a protected API endpoint or file.

```kotlin
val resource = JSONObject().apply {
    put("cedar_entity_mapping", JSONObject()
        .put("entity_type", "Jans::Issue")
        .put("id", "admin_ui_id"))
    put("name", "App Name")
    put("permission", "view_clients")
}
```

**2. Define the action**

An _action_ represents what the principal is trying to do to the resource — for example, read, write, or delete.

```kotlin
val action = """Jans::Action::"Update""""
```

**3. Define context**

The _context_ represents additional data that may affect the authorization decision.

```kotlin
val context = JSONObject()
```

**4. Define the principal (optional)**

```kotlin
val principal = EntityData.Companion.fromJson(
    JSONObject()
        .put("cedar_entity_mapping", JSONObject()
            .put("entity_type", "Jans::Workload")
            .put("id", "workload_123"))
        .put("client_id", "my_client")
        .toString()
)
// Pass null to authorizeEntity / null principal JSON to authorize
// for partial evaluation without a principal.
```

**5. Authorize**

```kotlin
val result = adapter.authorizeEntity(principal, action, resource, context)

if (result.decision) {
    println("Access granted")
} else {
    println("Access denied")
}
```

---

#### Batch Authorization

Each entry in `results` is a `BatchItemUnsignedOutcome` sealed class — pattern-match on `Success` / `Failed` to distinguish a Cedar decision from a build failure. Positional mapping to `items[i]` is preserved for both branches; the shared `batch_id` (UUIDv7) is stamped on every per-item decision-log entry.

Use `adapter.batchItemFromJson(resource, action, context)` to build items without importing UniFFI types, then call `authorizeBatch` (JSON principal, nullable) or `authorizeBatchEntity` (`EntityData` principal):

```kotlin
val items = listOf(
    adapter.batchItemFromJson(doc1Resource, """Jans::Action::"View"""", JSONObject()),
    adapter.batchItemFromJson(doc2Resource, """Jans::Action::"View"""", JSONObject()),
)

val response = adapter.authorizeBatch(principalJson, items)

println("batch_id: ${response.batchId}")
response.results.forEachIndexed { i, r ->
    when (r) {
        is BatchItemUnsignedOutcome.Success ->
            println("item $i: ${if (r.result.decision) "allow" else "deny"}")
        is BatchItemUnsignedOutcome.Failed ->
            println("item $i: build error: ${r.error.category} at index ${r.error.itemIndex}")
    }
}
```

For multi-issuer, call `adapter.authorizeMultiIssuerBatch(tokens, items)` (accepts either `List<TokenInput>` or a `Map<String, String>` of mapping → JWT); each `results[i]` is a `BatchItemMultiIssuerOutcome`. Pass `null` for `context` on `batchItemFromJson` to default to `{}`. See [Batch Authorization](../reference/cedarling-authz.md#batch-authorization) for the request / response shape, failure model, and `BatchItemError` variant list.

---

#### Custom policies

To add policies to one request (say, the rules of one tenant), compile them once and pass the handle as the last argument. Every `authorize*` method of the adapter has an overload for it after `options`, except the deprecated `authorizeUnsigned*` names.

```kotlin
// Keep the handle and reuse it across requests.
val policies = try {
    CustomPolicies.compile("tenant-42", policyText)
} catch (e: CompileCustomPoliciesException.Parse) {
    throw IllegalStateException("tenant-42 has invalid policies: ${e.errorMsg}", e)
}

val result = adapter.authorizeEntity(principal, action, resource, context, null, policies)
```

Compile at startup and when a tenant's text changes, not per request. If compiling fails, do not continue without the tenant's policies: a `forbid` in them would not apply.

Each kind of error has its own subclass of `CompileCustomPoliciesException`. `InvalidSetId` has the rejected id in `setId`. `TemplateNotSupported`, `InvalidPolicyId` and `DuplicatePolicyId` have the policy id in `id`.

If you call the generated `Cedarling` class directly, pass `customPolicies = policies` to `authorize`, `authorizeBatch`, `authorizeMultiIssuer` or `authorizeMultiIssuerBatch`.

Do not call `close()` while a request on any thread uses the handle. You can also leave it to the garbage collector. The adapter throws `IllegalStateException` for a handle that is already closed. The generated `Cedarling` class does not check this, and a closed handle can crash the process.

See [Custom policies per request](../reference/cedarling-authz.md#custom-policies-per-request) for the rules.

---

### Logging

Retrieve logs using the `popLogs` function and related helpers.

```kotlin
// Get all logs and clear the buffer
val logs: List<String> = adapter.popLogs()

// Get all log IDs
val logIds: List<String> = adapter.logIds

// Get a specific log entry by ID
val logEntry: String = adapter.getLogById(logIds.first())

// Get logs by tag (e.g., "System")
val systemLogs = adapter.getLogsByTag("System")
```

---

## Defined API

Defined APIs are listed in the [Cedarling Java API documentation](https://janssenproject.github.io/developer-docs/cedarling-java/cedarling-java/io.jans.cedarling.binding.wrapper/-cedarling-adapter/index.html).

## See Also

- [Cedarling TBAC quickstart](../quick-start/cedarling-quick-start.md#implement-rbac-using-signed-tokens-tbac)
- [Cedarling `authorize` quickstart](../quick-start/cedarling-quick-start.md#implement-rbac-using-authorize)
- [Getting Started with Cedarling Java](./java.md)