---
tags:
  - cedarling
  - golang
  - getting-started
---

# Getting Started with Cedarling Go Bindings

Go bindings for the Jans Cedarling authorization engine, providing policy-based access control.

## Installation

### Build with dynamic linking

1. Download the appropriate pre-built binary for your platform from the Jans releases page or build it from source as
   described above.

2. Specify linker flags in your main.go file to link against the Cedarling library.

    ```go
    // #cgo LDFLAGS: -L. -lcedarling_go
    import "C"
    ```

    And make sure that the Cedarling library files are located in the same directory as your main package.

3. Use `go get` to fetch the Cedarling Go package from the same commit as the Cedarling library

    ```sh
    go get github.com/JanssenProject/jans/jans-cedarling/bindings/cedarling_go@<commit>
    ```

    Replace `<commit>` according to the source of the library:

    - **Release:** the commit SHA shown next to the tag on the
      [Jans releases page](https://github.com/JanssenProject/jans/releases). Go does not resolve the release tag
      (for example `@v2.7.1`) for this module.
    - **Nightly release:** `nightly`.
    - **Built from source:** the output of `git rev-parse HEAD` in your clone. The commit must be available on GitHub.

    If the package and the library come from different commits, the build can fail with an `undefined reference`
    error, or the application can fail to start with an `undefined symbol` error. When you upgrade, replace both.

4. Build your Go application

    ```sh
    go build .
    ```

5. Run the application

    - **Windows**

        - Place the Rust artifacts (`cedarling_go.dll` and `cedarling_go.lib`) alongside the Go binary.
        - Windows searches libraries in directories below in the
          following order
            1. The directory containing your Go executable (recommended location)
            2. Windows system directories (e.g., `C:\Windows\System32`)
            3. The `PATH` environment variable directories

    - **Linux**

        Add the library directory that contains `libcedarling_go.so` to the
        `LD_LIBRARY_PATH` environment variable

        ```sh
        export LD_LIBRARY_PATH=$(pwd):$LD_LIBRARY_PATH
        ```

    - **macOS**

        Add the library directory that contains `libcedarling_go.dylib` to the
        `LD_LIBRARY_PATH` environment variable

        ```sh
        export DYLD_LIBRARY_PATH=$(pwd):$DYLD_LIBRARY_PATH
        ```

### Build from Source

Follow these instructions to build from source.

#### Prerequisites

- Go 1.20+
- Rust tool-chain

#### Steps to build from source

1. Build the Rust library

    Clone the Janssen repository:

    ```sh
    git clone --depth 1 https://github.com/JanssenProject/jans.git
    ```

    We use `--depth 1` to avoid cloning unnecessary history and minimalize the download size.

    Navigate to the Cedarling Go bindings directory:

    ```sh
    cd jans/jans-cedarling/bindings/cedarling_go
    ```

    ```sh
    cargo build --release -p cedarling_go
    ```

2. Copy the built artifacts to your application directory

    ```sh
    # Windows
    cp target/release/cedarling_go.dll .
    cp target/release/cedarling_go.dll.lib cedarling_go.lib

    # Linux
    cp target/release/libcedarling_go.so .

    # macOS
    cp target/release/libcedarling_go.dylib .
    ```

    or use scripts provided in the repository to automate this process:

    ```sh
    sh build_and_copy_artifacts.sh
    ```

    Run go test to ensure everything is working correctly:

    ```sh
    go test .
    ```

## Usage

### Initialization

```go
import "github.com/JanssenProject/jans/jans-cedarling/bindings/cedarling_go"

// Example configuration (populate dynamically in production)
config := map[string]any{
    "CEDARLING_APPLICATION_NAME":      "MyApp",
    "CEDARLING_LOG_LEVEL":             "INFO",
    "CEDARLING_LOG_TYPE":              "std_out",
    "CEDARLING_POLICY_STORE_LOCAL_FN": "/path/to/policy-store.cjar",
}

instance, err := cedarling_go.NewCedarling(config)
if err != nil {
    panic(err)
}
```

### Policy Store Sources

Go bindings support all native policy store source types. See [Cedarling Properties](../reference/cedarling-properties.md) for the full list of configuration options.

**Example configurations:**

```go
// Load from a directory
config := map[string]any{
    "CEDARLING_APPLICATION_NAME":      "MyApp",
    "CEDARLING_POLICY_STORE_LOCAL_FN": "/path/to/policy-store/",
    // ... other config
}

// Load from a local .cjar archive (Cedar Archive)
config := map[string]any{
    "CEDARLING_APPLICATION_NAME":      "MyApp",
    "CEDARLING_POLICY_STORE_LOCAL_FN": "/path/to/policy-store.cjar",
    // ... other config
}

// Load from a remote .cjar archive (Cedar Archive)
config := map[string]any{
    "CEDARLING_APPLICATION_NAME":   "MyApp",
    "CEDARLING_POLICY_STORE_URI":   "https://example.com/policy-store.cjar",
    // ... other config
}
```

See [Policy Store Formats](../reference/cedarling-policy-store.md#policy-store-formats) for more details.

### Authorization

Cedarling provides two authorization methods. Both return an allow or deny decision for an action on a resource in a context. They differ in where the identity data comes from:

- [**Token-based authorization**](#token-based-authorization-multi-issuer): the app passes JSON Web Tokens (JWTs). The Cedarling validates them and maps them to Cedar entities under `context.tokens`.
- [**`authorize`**](#authorize): the app passes the principal directly, for example a user from its own login or a workload or service without a token.

#### Token-based authorization (multi-issuer)

Use `AuthorizeMultiIssuer` with JWTs. Cedarling maps token data to Cedar entities based on the token types declared in the policy store's [`trusted-issuers.json`](../reference/cedarling-policy-store.md#trusted-issuersjson). Cedarling does not build a principal entity. Policies read each token from `context.tokens.{issuer}_{token_type}`.

**1. Create tokens with explicit type mappings:**

```go
tokens := []cedarling_go.TokenInput{
    {Mapping: "Jans::Access_token", Payload: "your.jwt.token"},
    {Mapping: "Jans::Id_token", Payload: "your.id.token"},
    {Mapping: "Acme::DolphinToken", Payload: "your.custom.token"}, // Custom token type
}
```

**2. Define the resource:**

```go
resource := cedarling_go.EntityData{
    CedarMapping: cedarling_go.CedarEntityMapping{
        EntityType: "Jans::Document",
        ID:         "doc_123",
    },
    Payload: map[string]any{
        "owner":          "alice@example.com",
        "classification": "confidential",
    },
}
```

**3. Build the request:**

```go
request := cedarling_go.AuthorizeMultiIssuerRequest{
    Tokens:   tokens,
    Action:   `Jans::Action::"Read"`,
    Resource: resource,
    Context: map[string]any{
        "ip_address": "54.9.21.201",
        "time":       time.Now().Unix(),
    },
}
```

**4. Authorize:**

```go
result, err := instance.AuthorizeMultiIssuer(request)
if err != nil {
    fmt.Printf("Authorization failed: %v\n", err)
    return
}

if result.Decision {
    fmt.Println("Access granted")
    fmt.Printf("Request ID: %s\n", result.RequestID)
    fmt.Printf("Cedar decision: %s\n", result.Response.Decision().ToString())
    if len(result.Response.Reason()) > 0 {
        fmt.Printf("Policies used: %v\n", result.Response.Reason())
    }
    if len(result.Response.Errors()) > 0 {
        fmt.Printf("Errors: %v\n", result.Response.Errors())
    }
} else {
    fmt.Println("Access denied")
}
```

**Policy example:**

```cedar
// Require token from specific issuer with claim
permit(
  principal,
  action == Jans::Action::"Read",
  resource in Jans::Document
) when {
  context has tokens.acme_access_token &&
  context.tokens.acme_access_token.hasTag("scope") &&
  context.tokens.acme_access_token.getTag("scope").contains("read:documents")
};

// Require tokens from multiple issuers
permit(
  principal,
  action == Trade::Action::"Vote",
  resource in Trade::Election
) when {
  context has tokens.trade_association_access_token &&
  context.tokens.trade_association_access_token.hasTag("member_status") &&
  context.tokens.trade_association_access_token.getTag("member_status").contains("Corporate Member") &&
  context has tokens.company_access_token &&
  context.tokens.company_access_token.hasTag("employee_id")
};
```

See [Multi-Issuer Authorization](../reference/cedarling-multi-issuer.md) for more details.

#### `authorize`

With `Authorize`, you pass a Principal directly. Use it when the app authenticates the principal itself, or when the principal is a workload or service without a token. The principal is optional: set it to `nil` to process the request with partial evaluation.

**1. Define the principal:**

```go
principal := &cedarling_go.EntityData{
    CedarMapping: cedarling_go.CedarEntityMapping{
        EntityType: "Jans::User",
        ID:         "random_id",
    },
    Payload: map[string]any{
        "role":    []string{"admin"},
        "country": "US",
        "sub":     "random_sub",
    },
}
```

**2. Build the request:**

```go
request := cedarling_go.RequestUnsigned{
    Principal: principal,
    Action:    `Jans::Action::"Update"`,
    Resource:  resource, // From previous example
}
```

**3. Run the authorization request:**

```go
result, err := instance.Authorize(request)
if err != nil {
    // Handle error
}
if result.Decision {
   fmt.Println("Access granted")
} else {
    fmt.Println("Access denied")
}
```

#### Batch Authorization

Each entry in `Results` is a `BatchItemUnsignedResult` — `IsOk()` reports whether Cedar reached a decision; `.Ok` and `.Err` are pointer-nullable to the `AuthorizeResult` / `BatchItemError`. Positional mapping to `Items[i]` is preserved for both branches; the shared `BatchID` (UUIDv7) is stamped on every per-item decision-log entry.

```go
request := cedarling_go.BatchAuthorizeUnsignedRequest{
    Principal: principal,
    Items: []cedarling_go.BatchItem{
        {Resource: doc1Resource, Action: `Jans::Action::"View"`},
        {Resource: doc2Resource, Action: `Jans::Action::"View"`},
    },
}

response, err := instance.AuthorizeBatch(request)
if err != nil {
    // Batch-level failure: validation, principal parse, engine unavailable.
    return
}

fmt.Println("batch_id:", response.BatchID)
for i, r := range response.Results {
    if r.IsOk() {
        decision := "deny"
        if r.Ok.Decision {
            decision = "allow"
        }
        fmt.Printf("item %d: %s\n", i, decision)
    } else {
        fmt.Printf("item %d: build error: %s at index %d\n",
            i, r.Err.Variant, r.Err.ItemIndex)
    }
}
```

For multi-issuer, use `cedarling_go.BatchAuthorizeMultiIssuerRequest{ Tokens: tokens, Items: items }` and call `AuthorizeMultiIssuerBatch`; each `Results[i]` is a `BatchItemMultiIssuerResult` with the same `IsOk()` / `Ok` / `Err` shape. `BatchItem.Context` is optional and serializes as `{}` when omitted. See [Batch Authorization](../reference/cedarling-authz.md#batch-authorization) for the request / response shape, failure model, and `BatchItemError` variant list.

#### Custom policies

To add policies to one request (say, the rules of one tenant), compile them once and set `CustomPolicies` on the request. The unsigned and multi-issuer requests and their batch forms have the field. A handle works with every instance.

```go
policies, err := cedarling_go.CompileCustomPolicies("tenant-42", policyText)
if err != nil {
    return fmt.Errorf("tenant-42 has invalid policies: %w", err)
}

// Keep the handle and reuse it across requests and goroutines.
result, err := instance.Authorize(cedarling_go.RequestUnsigned{
    Principal:      &principal,
    Action:         action,
    Resource:       resource,
    CustomPolicies: policies,
})
```

Compile at startup and when a tenant's text changes, not per request. Other goroutines run while a set compiles. If compiling fails, do not continue without the tenant's policies: a `forbid` in them would not apply.

The error is a `*CompileCustomPoliciesError`. Get it with `errors.As`. Its `Kind` specifies the problem, such as `CustomPoliciesParse`, and `SetID` or `PolicyID` has the rejected id.

The garbage collector frees a handle that nothing uses. To free one earlier, call `Close()`. A request with a closed handle fails with an error.

See [Custom policies per request](../reference/cedarling-authz.md#custom-policies-per-request) for the rules.

### Logging

Retrieve logs stored in memory:

```go
// Get all logs and clear the buffer
logs := instance.PopLogs()

// Get a specific log by ID
log := instance.GetLogById("log123")

// Get logs by tag (e.g., "info")
logs := instance.GetLogsByTag("info")
```

## Defined API

Auto-generated documentation is available on [pkg.go.dev](https://pkg.go.dev/github.com/JanssenProject/jans/jans-cedarling/bindings/cedarling_go).

## See Also

- [Multi-Issuer Authorization Details](../reference/cedarling-authz.md)
- [Policy Store Configuration](../reference/cedarling-policy-store.md)
