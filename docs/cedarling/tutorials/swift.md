---
tags:
  - cedarling
  - swift
  - ios
  - getting-started
---

# Getting Started with Cedarling Swift

- [Installation](#installation)
- [Usage](#usage)

## Installation

### Prerequisites

- Xcode 14 or later
- iOS 14+ deployment target

### Using pre-built release assets

The recommended way to use Cedarling in an iOS app is via the pre-built XCFramework published with each Janssen release. This avoids having to install Rust or build the native library yourself.

Go to the [Janssen releases page](https://github.com/JanssenProject/jans/releases) and download the following two files for your target version:

| File | Purpose |
|---|---|
| `cedarling_uniffi-ios-{version}.zip` | XCFramework containing Cedarling compiled for device and simulator |
| `cedarling_uniffi.swift` | UniFFI-generated Swift source that exposes the Rust API |

Unzip `cedarling_uniffi-ios-{version}.zip` to get `Cedarling.xcframework`.

> For the latest stable version see the [Janssen releases page](https://github.com/JanssenProject/jans/releases).

---

#### Add to Xcode (manual)

1. Open your project in Xcode and click the **project name** at the top of the file navigator.
2. Select your **app target** under *Targets* and open the **General** tab.
3. Scroll down to **Frameworks, Libraries, and Embedded Content**.
4. Drag `Cedarling.xcframework` into the list and set the embed option to **Do Not Embed** (it is a static library — embedding will cause a codesigning error).
5. Drag `cedarling_uniffi.swift` into your source group, ensuring **Add to target** is checked.
6. Press **⌘B** to verify the build.

---

### Building from Source

Refer to the [iOS build guide](../developer/mobile-apps/cedarling-ios.md#manually-built-ios-assets) for steps to build the XCFramework from source using Rust and Xcode.

---

## Usage

### Initialization

Initialize Cedarling with a JSON bootstrap configuration before making any authorization calls.

```swift
import CedarlingFFI

/*
 * In a production environment, the bootstrap configuration should not be hardcoded.
 * Instead, load it dynamically from environment variables, a remote URL,
 * or a bundled configuration file.
 */
let bootstrapJson = """
{
    "CEDARLING_APPLICATION_NAME":      "MyApp",
    "CEDARLING_LOG_LEVEL":             "INFO",
    "CEDARLING_LOG_TYPE":              "std_out",
    "CEDARLING_POLICY_STORE_LOCAL_FN": "/path/to/policy-store.cjar"
}
"""

guard let adapter = try? CedarlingAdapter(config: bootstrapJson) else {
    print("Unable to initialize Cedarling")
    return
}
```

Or with explicit error handling:

```swift
do {
    let adapter = try CedarlingAdapter(config: bootstrapJson)
} catch let error as CedarlingException {
    print("Unable to initialize Cedarling: \(error.message)")
} catch {
    print("Unable to initialize Cedarling: \(error)")
}
```

---

### Policy Store Sources

Swift bindings support all native policy store source types. See [Cedarling Properties](../reference/cedarling-properties.md) for the full list of configuration options and [Policy Store Formats](../reference/cedarling-policy-store.md#policy-store-formats) for format details.

**Example configurations:**

```swift
// Load from a directory
let bootstrapJson = """
{
    "CEDARLING_APPLICATION_NAME":      "MyApp",
    "CEDARLING_POLICY_STORE_LOCAL_FN": "/path/to/policy-store/"
}
"""

// Load from a local .cjar archive (Cedar Archive)
let bootstrapJson = """
{
    "CEDARLING_APPLICATION_NAME":      "MyApp",
    "CEDARLING_POLICY_STORE_LOCAL_FN": "/path/to/policy-store.cjar"
}
"""

// Load from a remote .cjar archive (Cedar Archive)
let bootstrapJson = """
{
    "CEDARLING_APPLICATION_NAME": "MyApp",
    "CEDARLING_POLICY_STORE_URI": "https://example.com/policy-store.cjar"
}
"""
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

Tokens are provided as a `[String: String]` dictionary with token type as key and its JWT value:

```swift
let tokens: [String: String] = [
    "Jans::Access_token":   "<access_token_jwt>",
    "Jans::id_token":       "<id_token_jwt>",
    "Jans::Userinfo_token": "<userinfo_token_jwt>"
]
```

**2. Define the resource**

```swift
let resource = """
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
"""
```

**3. Define the action**

```swift
let action = #"Jans::Action::"Read""#
```

**4. Define context (optional)**

```swift
let context = "{}"
```

**5. Authorize**

```swift
do {
    let result = try adapter.authorizeMultiIssuer(
        tokens: tokens,
        action: action,
        resource: resource,
        context: context
    )

    if result.decision {
        print("Access granted")
    } else {
        print("Access denied")
    }
} catch {
    print("Authorization error: \(error)")
}
```

See [Multi-Issuer Authorization](../reference/cedarling-multi-issuer.md) for more details.

---

#### `authorize`

To pass the principal directly, use `authorize`. The principal is an optional `EntityData`. Pass `nil` for no principal.

**1. Define the resource**

This represents the _resource_ that the action will be performed on, such as a protected API endpoint or file.

```swift
let resource = """
{
    "cedar_entity_mapping": {
        "entity_type": "Jans::Issue",
        "id": "admin_ui_id"
    },
    "name": "App Name",
    "permission": "view_clients"
}
"""
```

**2. Define the action**

An _action_ represents what the principal is trying to do to the resource — for example, read, write, or delete.

```swift
let action = #"Jans::Action::"Update""#
```

**3. Define context**

The _context_ represents additional data that may affect the authorization decision.

```swift
let context = "{}"
```

**4. Define the principal (optional)**

```swift
let principalJson = """
{
    "cedar_entity_mapping": {
        "entity_type": "Jans::Workload",
        "id": "workload_123"
    },
    "client_id": "my_client"
}
"""

let principal = EntityData.fromJson(principalJson)
```

**5. Authorize**

```swift
do {
    let result = try adapter.authorize(
        principal: principal,
        action: action,
        resource: resource,
        context: context
    )

    if result.decision {
        print("Access granted")
    } else {
        print("Access denied")
    }
} catch {
    print("Authorization error: \(error)")
}
```

---

#### Custom policies

To add policies to one request (say, the rules of one tenant), compile them once and pass the handle in `customPolicies`. The `authorize`, `authorizeBatch`, `authorizeMultiIssuer` and `authorizeMultiIssuerBatch` methods of `Cedarling` accept it.

```swift
// Keep the handle and reuse it across requests.
let policies = try CustomPolicies.compile(setId: "tenant-42", policyText: policyText)

let cedarling = try Cedarling.loadFromJson(config: bootstrapJson)
let result = try cedarling.authorize(
    principal: EntityData.fromJson(jsonString: principalJson),
    action: action,
    resource: EntityData.fromJson(jsonString: resource),
    context: JsonValue(value: "{}"),
    customPolicies: policies
)
```

Compile at startup and when a tenant's text changes, not per request. If compiling fails, do not continue without the tenant's policies: a `forbid` in them would not apply.

Compiling throws a `CompileCustomPoliciesError`. Each kind of error is a case of the enum, such as `.Parse(errorMsg:)` or `.DuplicatePolicyId(id:)`.

See [Custom policies per request](../reference/cedarling-authz.md#custom-policies-per-request) for the rules.

---

### Logging

Retrieve logs using the `popLogs` function and related helpers.

```swift
// Get all logs and clear the buffer
let logs: [String] = adapter.popLogs()

// Get all log IDs (does not clear the buffer)
let logIds: [String] = adapter.logIds

// Get a specific log entry by ID
if let firstId = logIds.first {
    let logEntry: String = adapter.getLogById(id: firstId)
    print(logEntry)
}

// Get logs filtered by tag (e.g., "System")
let systemLogs: [String] = adapter.getLogsByTag(tag: "System")
```

> To use the log functions, set the bootstrap properties, **CEDARLING_LOG_TYPE** to **memory** and configure **CEDARLING_LOG_TTL** with an appropriate value (in seconds). See the [Log behavior](https://docs.jans.io/nightly/cedarling/reference/cedarling-properties/#optional-properties) documentation to learn about other log-related bootstrap properties.

---

## See Also

- [Using Pre-Built iOS Release Assets](../developer/mobile-apps/cedarling-ios.md#using-pre-built-ios-release-assets)
- [Cedarling TBAC quickstart](../quick-start/cedarling-quick-start.md#implement-rbac-using-signed-tokens-tbac)
- [Cedarling `authorize` quickstart](../quick-start/cedarling-quick-start.md#implement-rbac-using-authorize)
