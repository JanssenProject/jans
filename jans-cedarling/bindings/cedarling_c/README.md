# Jans Cedarling C Bindings

C bindings for the Jans Cedarling authorization engine, providing policy-based access control through a native C API.

## Features

- Custom principal authorization (`cedarling_authorize`)
- Multi-issuer authorization (`cedarling_authorize_multi_issuer`)
- Comprehensive logging capabilities
- Flexible configuration via JSON
- Context Data API for pushing external data into policy evaluation context
- Thread-safe instance management

## Installation

### Building from Source

**Prerequisites:**

- C compiler (GCC, Clang, or MSVC)
- Rust toolchain


**1. Clone the repository:**

```sh
git clone --depth 1 https://github.com/JanssenProject/jans.git
cd jans/jans-cedarling/bindings/cedarling_c
```

**2. Build the Rust library** (also writes `target/include/cedarling_c.h` next to the crate’s `target/`):

```sh
cargo build --release -p cedarling_c
```

**3. Copy the built artifacts:**

```sh
# Linux
cp target/release/libcedarling_c.so .

# macOS
cp target/release/libcedarling_c.dylib .

# Windows
cp target/release/cedarling_c.dll .
cp target/release/cedarling_c.dll.lib cedarling_c.lib
```

### Linking

**Linux/macOS:**

```sh
gcc -o myapp myapp.c -L. -lcedarling_c -Wl,-rpath,.
```

**Windows (MSVC):**

```sh
cl myapp.c cedarling_c.lib
```

## Usage

### Result and error handling

Most functions return `0` on success and a non-zero `CedarlingErrorCode` on failure.

- **`CedarlingResult` / `CedarlingInstanceResult`:** Use the function’s return value plus `error_code` and `error_message` on the struct. The library does **not** mirror that text into `cedarling_get_last_error()` for those calls, so you should not need to free both. If the original message cannot be represented as a C string, a short fallback is used so `error_message` is still set on error.

- **Scalar / array outputs** (e.g. `CedarlingStringArray`, `bool`, counts): There is no `error_message` field; use the return code and, when set, `cedarling_get_last_error()` for a human-readable string (caller must `cedarling_free_string` it).

- **Validation** where the out-parameter cannot carry text (e.g. null `result` pointer): only `cedarling_get_last_error()` may be set.

### Initialization

```c
#include "cedarling_c.h"

// Initialize the library
cedarling_init();

// Create a new instance with configuration
const char* config = "{"
    "\"CEDARLING_APPLICATION_NAME\": \"MyApp\","
    "\"CEDARLING_LOG_LEVEL\": \"INFO\","
    "\"CEDARLING_LOG_TYPE\": \"std_out\","
    "\"CEDARLING_POLICY_STORE_LOCAL_FN\": \"/path/to/policy-store.yaml\""
"}";

CedarlingInstanceResult result;
int ret = cedarling_new(config, &result);
if (ret != 0) {
    printf("Error (code %d): %s\n", (int)result.error_code,
           result.error_message ? result.error_message : "(no message)");
    cedarling_free_instance_result(&result);
    return 1;
}

uint64_t instance_id = result.instance_id;
cedarling_free_instance_result(&result);
```

### Authorization (`authorize`)

Use `cedarling_authorize` when you have custom principals (not derived from JWTs):

```c
const char* request = "{"
    "\"principal\": {"
    "    \"cedar_entity_mapping\": {\"entity_type\": \"Jans::TestPrincipal1\", \"id\": \"user123\"},"
    "    \"is_ok\": true"
    "},"
    "\"action\": \"Jans::Action::\\\"UpdateForTestPrincipals\\\"\","
    "\"resource\": {"
    "    \"cedar_entity_mapping\": {\"entity_type\": \"Jans::Issue\", \"id\": \"random_id\"},"
    "    \"org_id\": \"some_long_id\","
    "    \"country\": \"US\""
    "},"
    "\"context\": {}"
"}";

CedarlingResult auth_result;
ret = cedarling_authorize(instance_id, request, &auth_result);

if (ret == 0) {
    printf("Authorization result: %s\n", (char*)auth_result.data);
} else {
    printf("Error (code %d): %s\n", (int)auth_result.error_code,
           auth_result.error_message ? auth_result.error_message : "(no message)");
}
cedarling_free_result(&auth_result);
```

### Multi-Issuer Authorization

Use `cedarling_authorize_multi_issuer` when working with JWTs from multiple issuers:

```c
const char* request = "{"
    "\"tokens\": ["
    "    {\"mapping\": \"Jans::Access_token\", \"payload\": \"eyJhbGciOiJIUzI1NiIs...\"},"
    "    {\"mapping\": \"Jans::Id_token\", \"payload\": \"eyJhbGciOiJIUzI1NiIs...\"}"
    "],"
    "\"action\": \"Jans::Action::\\\"Update\\\"\","
    "\"resource\": {"
    "    \"cedar_entity_mapping\": {\"entity_type\": \"Jans::Issue\", \"id\": \"random_id\"},"
    "    \"org_id\": \"some_long_id\""
    "},"
    "\"context\": {}"
"}";

CedarlingResult auth_result;
ret = cedarling_authorize_multi_issuer(instance_id, request, &auth_result);

if (ret == 0) {
    printf("Authorization result: %s\n", (char*)auth_result.data);
} else {
    printf("Error (code %d): %s\n", (int)auth_result.error_code,
           auth_result.error_message ? auth_result.error_message : "(no message)");
}
cedarling_free_result(&auth_result);
```

### Custom Policies

Compile extra policies once and send them with the requests of one tenant. They decide together with the policy store:

```c
CedarlingCustomPoliciesResult compiled;
int ret = cedarling_custom_policies_compile("tenant-42", policy_text, &compiled);
if (ret != 0) {
    fprintf(stderr, "tenant-42 has invalid policies: %s\n", compiled.error_message);
    cedarling_free_custom_policies_result(&compiled);
    return 1;
}
uint64_t policies_id = compiled.custom_policies_id;
cedarling_free_custom_policies_result(&compiled);

CedarlingResult auth_result;
ret = cedarling_authorize_with_custom_policies(instance_id, policies_id, request, &auth_result);
cedarling_free_result(&auth_result);

// When the tenant's text changes or the tenant leaves:
cedarling_custom_policies_free(policies_id);
```

See the [C tutorial](https://docs.jans.io/nightly/cedarling/tutorials/c/#custom-policies) for the error codes and the variants for batch and multi-issuer requests.

### Context Data API

The Context Data API allows you to push external data into the Cedarling evaluation context, making it available in Cedar policies through the `context.data` namespace.

#### Push Data

```c
const char* value = "{\"role\": [\"admin\", \"editor\"], \"level\": 5}";
CedarlingResult push_result;
ret = cedarling_context_push(instance_id, "user:123", value, 300, &push_result);
if (ret != 0) {
    printf("Error (code %d): %s\n", (int)push_result.error_code,
           push_result.error_message ? push_result.error_message : "(no message)");
}
cedarling_free_result(&push_result);
```

#### Get Data

Success returns JSON for the value, or the JSON literal `null` when the key is missing **or** when the stored value is JSON null—those cases look the same here. Use `cedarling_context_get_entry` if you need to distinguish them (e.g. presence via entry metadata).

```c
CedarlingResult get_result;
ret = cedarling_context_get(instance_id, "user:123", &get_result);
if (ret == 0) {
    printf("Value: %s\n", (char*)get_result.data);  // Returns JSON or "null"
}
cedarling_free_result(&get_result);
```

#### Get Data Entry (value and metadata)

Same as `cedarling_context_get` for success and missing keys (`data` is the JSON literal `null` when the key is absent), but the payload is a full entry object: `key`, `value`, `data_type`, `created_at`, `expires_at`, and `access_count` (RFC 3339 timestamps where applicable).

```c
CedarlingResult entry_result;
ret = cedarling_context_get_entry(instance_id, "user:123", &entry_result);
if (ret == 0 && entry_result.data != NULL) {
    printf("Entry: %s\n", (char*)entry_result.data);
}
cedarling_free_result(&entry_result);
```

#### Remove Data

```c
CedarlingResult remove_result;
ret = cedarling_context_remove(instance_id, "user:123", &remove_result);
if (ret == 0) {
    printf("Removed: %s\n", (char*)remove_result.data);  // {"removed": true/false}
}
cedarling_free_result(&remove_result);
```

#### Clear All Data

```c
CedarlingResult clear_result;
ret = cedarling_context_clear(instance_id, &clear_result);
cedarling_free_result(&clear_result);
```

#### List All Entries

```c
CedarlingResult list_result;
ret = cedarling_context_list(instance_id, &list_result);
if (ret == 0) {
    printf("Entries: %s\n", (char*)list_result.data);  // JSON array of entries
}
cedarling_free_result(&list_result);
```

#### Get Statistics

```c
CedarlingResult stats_result;
ret = cedarling_context_stats(instance_id, &stats_result);
if (ret == 0) {
    printf("Stats: %s\n", (char*)stats_result.data);
}
cedarling_free_result(&stats_result);
```

### Logging

Retrieve logs stored in memory:

```c
// Get all logs and clear the buffer
CedarlingStringArray logs;
ret = cedarling_pop_logs(instance_id, &logs);
for (size_t i = 0; i < logs.count; i++) {
    printf("Log: %s\n", logs.items[i]);
}
cedarling_free_string_array(&logs);

// Get log IDs
CedarlingStringArray log_ids;
ret = cedarling_get_log_ids(instance_id, &log_ids);
cedarling_free_string_array(&log_ids);

// Get logs by tag
ret = cedarling_get_logs_by_tag(instance_id, "authorization", &logs);
cedarling_free_string_array(&logs);

// Get logs by request ID
ret = cedarling_get_logs_by_request_id(instance_id, "req-123", &logs);
cedarling_free_string_array(&logs);
```

### Trusted Issuer Loading Info

When a policy store declares JWT issuers in `trusted-issuers.json`, you can inspect loading status. Issuers are identified by their `issuer` name in the policy store's `trusted-issuers.json`.

```c
bool loaded = false;
bool loaded_by_iss = false;
size_t total = 0;
size_t loaded_count = 0;

ret = cedarling_is_trusted_issuer_loaded_by_name(instance_id, "Acme", &loaded);
ret = cedarling_is_trusted_issuer_loaded_by_iss(
    instance_id,
    "https://issuer.example.org",
    &loaded_by_iss
);
ret = cedarling_total_issuers(instance_id, &total);
ret = cedarling_loaded_trusted_issuers_count(instance_id, &loaded_count);

CedarlingStringArray loaded_ids;
ret = cedarling_loaded_trusted_issuer_ids(instance_id, &loaded_ids);
if (ret == 0) {
    for (size_t i = 0; i < loaded_ids.count; i++) {
        printf("Loaded trusted issuer: %s\n", loaded_ids.items[i]);
    }
}
cedarling_free_string_array(&loaded_ids);

CedarlingStringArray failed_ids;
ret = cedarling_failed_trusted_issuer_ids(instance_id, &failed_ids);
if (ret == 0) {
    for (size_t i = 0; i < failed_ids.count; i++) {
        printf("Failed trusted issuer: %s\n", failed_ids.items[i]);
    }
}
cedarling_free_string_array(&failed_ids);
```

### Policy Store ID

Get the ID of the currently published policy store. On success `id` is NULL when the store carries no ID. The value is opaque and may change after a background refresh, so don't cache it.

```c
char* id = NULL;
ret = cedarling_get_policy_store_id(instance_id, &id);
if (ret == 0 && id != NULL) {
    printf("Policy store ID: %s\n", id);
}
cedarling_free_string(id);
```

### Cleanup

```c
// Shutdown the instance (also removes it from the registry)
cedarling_shutdown(instance_id);

// Global cleanup: shuts down and drops *all* remaining instances, then clears last-error on this thread
cedarling_cleanup();
```

### Error Handling

Use `cedarling_get_last_error()` for APIs that only return a code (and optional thread-local text), not for errors already returned in `CedarlingResult` / `CedarlingInstanceResult`.

```c
// Get the last error message (owned; caller must free)
char* error = cedarling_get_last_error();
if (error) {
    printf("Last error: %s\n", error);
    cedarling_free_string(error);
}

// Clear the last error
cedarling_clear_last_error();
```

## API Reference

### Instance Management

| Function | Description |
|----------|-------------|
| `cedarling_init()` | Initialize the library |
| `cedarling_new(config, result)` | Create a new instance from JSON config |
| `cedarling_new_with_env(config, result)` | Create instance with environment variable support |
| `cedarling_drop(instance_id)` | Drop an instance |
| `cedarling_shutdown(instance_id)` | Shutdown an instance |
| `cedarling_cleanup()` | Shut down all instances, free all custom policies and clear this thread’s last error |
| `cedarling_version()` | Get library version |

### Authorization

| Function | Description |
|----------|-------------|
| `cedarling_authorize(instance_id, request, result)` | Authorize with custom principals |
| `cedarling_authorize_multi_issuer(instance_id, request, result)` | Authorize with JWT tokens |
| `cedarling_authorize*_with_custom_policies(instance_id, custom_policies_id, request, result)` | The same calls, and their batch forms, with custom policies |

### Custom Policies

| Function | Description |
|----------|-------------|
| `cedarling_custom_policies_compile(set_id, policy_text, result)` | Compile Cedar policy text to an id |
| `cedarling_custom_policies_free(custom_policies_id)` | Free compiled policies |
| `cedarling_free_custom_policies_result(result)` | Free the strings of a compile result |

### Trusted Issuer Loading Info

| Function | Description |
|----------|-------------|
| `cedarling_is_trusted_issuer_loaded_by_name(instance_id, issuer_name, out_result)` | Check loaded status by issuer name |
| `cedarling_is_trusted_issuer_loaded_by_iss(instance_id, iss_claim, out_result)` | Check loaded status by issuer `iss` claim |
| `cedarling_total_issuers(instance_id, out_count)` | Get total number of discovered trusted issuers |
| `cedarling_loaded_trusted_issuers_count(instance_id, out_count)` | Get number of successfully loaded trusted issuers |
| `cedarling_loaded_trusted_issuer_ids(instance_id, result)` | Get names of successfully loaded trusted issuers |
| `cedarling_failed_trusted_issuer_ids(instance_id, result)` | Get names of trusted issuers that failed to load |

### Policy Store

| Function | Description |
|----------|-------------|
| `cedarling_get_policy_store_id(instance_id, out_id)` | Get the current policy store ID (`*out_id` is NULL when unset; free with `cedarling_free_string`) |

### Context Data API

| Function | Description |
|----------|-------------|
| `cedarling_context_push(instance_id, key, value, ttl_secs, result)` | Push data into context with optional TTL (`<=0` means default/no override) |
| `cedarling_context_get(instance_id, key, result)` | Get data by key |
| `cedarling_context_get_entry(instance_id, key, result)` | Get entry (value + metadata) by key |
| `cedarling_context_remove(instance_id, key, result)` | Remove data by key |
| `cedarling_context_clear(instance_id, result)` | Clear all data |
| `cedarling_context_list(instance_id, result)` | List all entries |
| `cedarling_context_stats(instance_id, result)` | Get store statistics |

### Logging

| Function | Description |
|----------|-------------|
| `cedarling_pop_logs(instance_id, result)` | Pop all logs |
| `cedarling_get_log_ids(instance_id, result)` | Get all log IDs |
| `cedarling_get_log_by_id(instance_id, log_id, result)` | Get log by ID |
| `cedarling_get_logs_by_tag(instance_id, tag, result)` | Get logs by tag |
| `cedarling_get_logs_by_request_id(instance_id, request_id, result)` | Get logs by request ID |
| `cedarling_get_logs_by_request_id_and_tag(instance_id, request_id, tag, result)` | Get logs by request ID and tag |

### Memory Management

| Function | Description |
|----------|-------------|
| `cedarling_free_string(str)` | Free a string |
| `cedarling_free_string_array(array)` | Free a string array |
| `cedarling_free_result(result)` | Free a result structure |
| `cedarling_free_instance_result(result)` | Free an instance result |

### Error Handling

| Function | Description |
|----------|-------------|
| `cedarling_get_last_error()` | Get last error message (caller must free with `cedarling_free_string`) |
| `cedarling_clear_last_error()` | Clear last error |

## Configuration

For complete configuration documentation, see [cedarling-properties.md](https://github.com/JanssenProject/jans/blob/main/docs/cedarling/reference/cedarling-properties.md).

### Example Configuration

```json
{
    "CEDARLING_APPLICATION_NAME": "MyApp",
    "CEDARLING_LOG_LEVEL": "INFO",
    "CEDARLING_LOG_TYPE": "std_out",
    "CEDARLING_POLICY_STORE_LOCAL_FN": "/path/to/policy-store.yaml",
    "CEDARLING_JWT_SIG_VALIDATION": "enabled",
    "CEDARLING_JWT_STATUS_VALIDATION": "disabled"
}
```

### Verifying the Policy Store Signature

Set these properties to load a `.cjar` only if its Sigstore bundle verifies for the expected signer. The bundle is read from the archive location plus `.sigstore.json` unless `CEDARLING_POLICY_STORE_SIGSTORE_BUNDLE_URI` is set:

```json
{
    "CEDARLING_POLICY_STORE_LOCAL_FN": "/path/to/policy-store.cjar",
    "CEDARLING_POLICY_STORE_SIGSTORE_MODE": "enforce",
    "CEDARLING_POLICY_STORE_SIGSTORE_CERT_IDENTITY": "asset-signer@prod-gluu-cloud-platform.iam.gserviceaccount.com",
    "CEDARLING_POLICY_STORE_SIGSTORE_CERT_OIDC_ISSUER": "https://accounts.google.com"
}
```

## Building for Production

- Set `CEDARLING_LOG_LEVEL` to `WARN` or `ERROR`
- Enable JWT validation for production deployments
- Use release builds (`cargo build --release`)