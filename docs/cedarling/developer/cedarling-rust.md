---
tags:
  - cedarling
  - rust
  - developer
  - documentation
---

# Cedarling Rust Developer Guide

## Including in the project

The Cedarling library is not yet uploaded to [crates.io](https://crates.io), so the only way to use it right now is by including it directly from the source in your project.

**1. Clone the Jans repository**

```bash
git clone https://github.com/JanssenProject/jans.git
cd jans/jans-cedarling/cedarling
```

**2. Add to your `Cargo.toml`**

```toml
[dependencies]
cedarling = { path = "path/to/jans/jans-cedarling/cedarling" }
serde = { version = "1.0", features = ["derive"] }
serde_json = "1.0"
tokio = { version = "1.0", features = ["full"] }
```

**3. Alternative: Using Git Dependency**

```toml
[dependencies]
cedarling = { git = "https://github.com/JanssenProject/jans", package = "cedarling" }
```

## Building

### Building Cedarling

To build an executable library for Cedarling, follow the instructions
[here](../tutorials/rust.md#building-from-source).

### Building Examples

The Cedarling project includes several examples that demonstrate different
use cases. Follow the steps below to build these examples.

### Building Examples

**1. Clone the repository**

```bash
git clone https://github.com/JanssenProject/jans.git
cd jans/jans-cedarling
```

**2. Build the library**

```bash
cargo build --release
```

**3. Run tests**

```bash
cargo test --workspace
```

**4. Generate documentation**

```bash
cargo doc -p cedarling --no-deps --open
```

**5. Build examples**

```bash
# Run the authorize example
cargo run -p cedarling --example authorize_unsigned

# Run multi-issuer profiling example
cargo run -p cedarling --example profiling_multi_issuer

# Stdout logging
cargo run -p cedarling --example log_init -- stdout

# Memory logging with TTL
cargo run -p cedarling --example log_init -- memory 3600

# Disable logging
cargo run -p cedarling --example log_init -- off

# Lock Server Integration
cargo run -p cedarling --example lock_integration
```

### Complete Example

Here's a complete example showing initialization, authorization, and logging:

```rust
use cedarling::*;
use std::collections::{HashMap, HashSet};
use jsonwebtoken::Algorithm;
use serde_json::json;

static POLICY_STORE_YAML: &str = include_str!("../../test_files/policy-store_ok.yaml");

#[tokio::main]
async fn main() -> Result<(), Box<dyn std::error::Error>> {
    // Initialize Cedarling
    let cedarling = Cedarling::new(&BootstrapConfig {
        application_name: "example_app".to_string(),
        log_config: LogConfig {
            log_type: LogTypeConfig::Memory(MemoryLogConfig {
                log_ttl: LogTtl::from_secs(3600), // 1 hour
                max_item_size: None,
                max_items: None,
            }),
            log_level: LogLevel::INFO,
        },
        policy_store_config: PolicyStoreConfig {
            source: PolicyStoreSource::Yaml(POLICY_STORE_YAML.to_string()),
        },
        jwt_config: JwtConfig {
            jwks: None,
            jwt_sig_validation: false,
            jwt_status_validation: false,
            signature_algorithms_supported: HashSet::new(),
        }.allow_all_algorithms(),
        authorization_config: AuthorizationConfig::default(),
        lock_config: None,
    }).await?;

    // Authorize with a principal that the application passes
    let principal = Some(EntityData {
        cedar_entity_mapping: CedarEntityMapping {
            entity_type: "Jans::User".to_string(),
            id: "test_user".to_string(),
        },
        attributes: HashMap::from_iter([
            ("email".to_string(), json!("admin@example.com")),
        ]),
    });

    let resource = EntityData {
        cedar_entity_mapping: CedarEntityMapping {
            entity_type: "Jans::Application".to_string(),
            id: "admin_panel".to_string(),
        },
        attributes: HashMap::from_iter([
            ("permission_level".to_string(), json!("admin")),
        ]),
    };

    let request = RequestUnsigned {
        principal,
        action: r#"Jans::Action::"Read""#.to_string(),
        resource,
        context: json!({}),
        options: AuthorizeOptions::default(),
        custom_policies: None,
    };

    let result = cedarling.authorize(request).await?;
    println!("Authorization result: {}", result.decision);

    // Retrieve logs
    let logs = cedarling.pop_logs();
    println!("Retrieved {} log entries", logs.len());

    Ok(())
}
```

## API Reference

The full API is auto-generated from the `cedarling` crate source on every
release: [Cedarling Rust API documentation](https://janssenproject.github.io/developer-docs/cedarling/cedarling/index.html).
The sections below are a narrative overview of the most-used types and methods.

### Core Types

- `Cedarling`

    The main struct for interacting with Cedarling.

    ```rust
    pub struct Cedarling {
        // Implementation details
    }
    ```

#### `BootstrapConfig`

Configuration for initializing Cedarling.

```rust
pub struct BootstrapConfig {
    pub application_name: String,
    pub log_config: LogConfig,
    pub policy_store_config: PolicyStoreConfig,
    pub jwt_config: JwtConfig,
    pub authorization_config: AuthorizationConfig,
    pub lock_config: Option<LockConfig>,
}
```

#### `RequestUnsigned`

Request for `authorize`, with the principal supplied by the app. The `principal` field is optional. When `principal` is `None`, Cedarling evaluates the request with Cedar's partial evaluator and fails closed on any residual policy that could otherwise permit the request.

```rust
pub struct RequestUnsigned {
    pub principal: Option<EntityData>,
    pub action: String,
    pub resource: EntityData,
    pub context: serde_json::Value,
    pub options: AuthorizeOptions,
    pub custom_policies: Option<CustomPolicies>,
}
```

`custom_policies` adds policies for this request only. See [Custom policies per request](../reference/cedarling-authz.md#custom-policies-per-request).

#### `EntityData`

Represents an entity in the authorization system.

```rust
pub struct EntityData {
    pub cedar_entity_mapping: CedarEntityMapping,
    pub attributes: HashMap<String, serde_json::Value>,
}
```

#### `CedarEntityMapping`

Represents the entity type and id mapping.

```rust
pub struct CedarEntityMapping {
    pub entity_type: String,
    pub id: String,
}
```

### Main Methods

#### `Cedarling::new()`

Initialize a new Cedarling instance.

```rust
pub async fn new(config: &BootstrapConfig) -> Result<Self, InitCedarlingError>
```

#### `authorize()`

Check authorization for a request where the app directly supplies an optional principal.

```rust
pub async fn authorize(&self, request: RequestUnsigned) -> Result<AuthorizeResult, AuthorizeError>
```

#### `authorize_with_tokens()`

Process a request using tokens from one or more issuers. Token processing follows the configured JWT validation and custom token processor settings.

```rust
pub async fn authorize_with_tokens(&self, request: AuthorizeMultiIssuerRequest) -> Result<MultiIssuerAuthorizeResult, AuthorizeError>
```

#### `authorize_with_tokens_batch()`

Process a shared token set once and check each item in input order. Batch-level failures return `AuthorizeError`. Per-item results distinguish Cedar decisions from `BatchItemError` failures.

```rust
pub async fn authorize_with_tokens_batch(&self, request: BatchAuthorizeMultiIssuerRequest) -> Result<BatchAuthorizeResponse<Result<MultiIssuerAuthorizeResult, BatchItemError>>, AuthorizeError>
```

The blocking client exposes both methods with the same request and response types.

#### `authorize_multi_issuer()`

`authorize_multi_issuer()` and `authorize_multi_issuer_batch()` delegate to `authorize_with_tokens()` and `authorize_with_tokens_batch()`. Version 2.8.0 deprecates the aliases for removal in 2.10.0. Replace the method calls without changing request or response types. Public language-binding methods keep their existing names.

#### `pop_logs()`

Retrieve and clear all logs.

```rust
pub fn pop_logs(&self) -> Vec<LogJson>
```

#### `get_log_ids()`

Get all available log IDs.

```rust
pub fn get_log_ids(&self) -> Vec<String>
```

#### `get_log_by_id()`

Get a specific log entry by ID.

```rust
pub fn get_log_by_id(&self, id: &str) -> Option<LogJson>
```

## Configuration

### Bootstrap Properties

Cedarling can be configured using bootstrap properties. See the [bootstrap properties documentation](../reference/cedarling-properties.md) for complete configuration options.

### Environment Variables

You can also configure Cedarling using environment variables:

```bash
export CEDARLING_APPLICATION_NAME="my_app"
export CEDARLING_LOG_TYPE="stdout"
export CEDARLING_LOG_LEVEL="INFO"
export CEDARLING_POLICY_STORE_LOCAL_FN="/path/to/policy-store.cjar"
```

### Configuration Loading

```rust
use cedarling::*;

// Load from environment variables
let config = BootstrapConfig::from_env();

// Load from JSON string
let config = BootstrapConfig::from_json(json_string)?;

// Load from file
let config = BootstrapConfig::from_file("config.json")?;
```



## Testing and Debugging

### Running Tests

```bash
# Run all tests
cargo test --workspace

# Run specific test
cargo test -p cedarling test_name

# Run tests with output
cargo test -- --nocapture
```

### Running Benchmarks

```bash
# Run all benchmarks
cargo bench -p cedarling

# Run specific benchmark
cargo bench -p cedarling benchmark_name
```

### Code Coverage

```bash
# Install coverage tool
cargo install cargo-llvm-cov

# Generate coverage report
cargo llvm-cov --html --open
```

### Profiling

```bash
# Run profiling example
cargo run --example profiling
```

### Debugging

Enable debug logging:

```rust
let config = BootstrapConfig {
    log_config: LogConfig {
        log_level: LogLevel::DEBUG,
        ..Default::default()
    },
    // ... other config
};
```

## See Also

- [Getting Started with Cedarling Rust](../tutorials/rust.md)
- [Cedarling TBAC quickstart](../quick-start/cedarling-quick-start.md#implement-rbac-using-signed-tokens-tbac)
- [Cedarling `authorize` quickstart](../quick-start/cedarling-quick-start.md#implement-rbac-using-authorize)
- [Cedarling Sidecar Tutorial](../sidecar/cedarling-sidecar-tutorial.md)
- [Cedarling Properties](../reference/cedarling-properties.md)
