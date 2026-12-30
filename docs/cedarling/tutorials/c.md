---
tags:
  - cedarling
  - c
  - getting-started
---

# Getting Started with Cedarling C Bindings

C bindings for the Jans Cedarling authorization engine, providing policy-based access control through a native C API.

## Installation

### Prerequisites

- C compiler (GCC, Clang, or MSVC)
- Rust toolchain

### Build from Source

1. Clone the Janssen repository:

    ```sh
    git clone --depth 1 https://github.com/JanssenProject/jans.git
    ```

2. Navigate to the Cedarling C bindings directory:

    ```sh
    cd jans/jans-cedarling/bindings/cedarling_c
    ```

3. Build the Rust library (this also generates `target/include/cedarling_c.h` under that crate’s `target/` directory):

    ```sh
    cargo build --release -p cedarling_c
    ```

4. Copy the built artifacts to your project:

    - **Linux**: `cp target/release/libcedarling_c.so .`
    - **macOS**: `cp target/release/libcedarling_c.dylib .`
    - **Windows**: `cp target/release/cedarling_c.dll .` and `cp target/release/cedarling_c.dll.lib cedarling_c.lib`

### Linking Your Application

**Linux/macOS:**

```sh
gcc -o myapp myapp.c -L. -lcedarling_c -Wl,-rpath,.
```

**Windows (MSVC):**

```sh
cl myapp.c cedarling_c.lib
```

**Runtime Notes:**

- **Linux**: Add the library directory to `LD_LIBRARY_PATH`:
  ```sh
  export LD_LIBRARY_PATH=$(pwd):$LD_LIBRARY_PATH
  ```

- **macOS**: Add the library directory to `DYLD_LIBRARY_PATH`:
  ```sh
  export DYLD_LIBRARY_PATH=$(pwd):$DYLD_LIBRARY_PATH
  ```

- **Windows**: Place `cedarling_c.dll` alongside your executable or in a directory in `PATH`.

## Configuration

Before performing authorization, you need to configure a Cedarling instance. Configuration is provided as a JSON string.

### Basic Configuration

```c
const char* config = "{"
    "\"CEDARLING_APPLICATION_NAME\": \"MyApp\","
    "\"CEDARLING_LOG_LEVEL\": \"INFO\","
    "\"CEDARLING_LOG_TYPE\": \"std_out\","
    "\"CEDARLING_POLICY_STORE_LOCAL_FN\": \"/path/to/policy-store.yaml\""
"}";
```

### Configuration Properties

| Property | Description |
|----------|-------------|
| `CEDARLING_APPLICATION_NAME` | Name of your application |
| `CEDARLING_LOG_LEVEL` | Logging level (DEBUG, INFO, WARN, ERROR) |
| `CEDARLING_LOG_TYPE` | Log output type (std_out, memory, off) |
| `CEDARLING_POLICY_STORE_LOCAL_FN` | Path to local policy store file |
| `CEDARLING_JWT_SIG_VALIDATION` | Enable/disable JWT signature validation |
| `CEDARLING_JWT_STATUS_VALIDATION` | Enable/disable JWT status validation |

For complete configuration documentation, see [Configuration Properties](../reference/cedarling-properties.md).

## Initialize Cedarling

```c
#include <stdio.h>
#include <stdint.h>
#include "cedarling_c.h"

int main() {
    // Initialize the library
    if (cedarling_init() != 0) {
        printf("Failed to initialize Cedarling library\n");
        return 1;
    }

    // Print version
    printf("Cedarling version: %s\n", cedarling_version());

    // Configuration JSON
    const char* config = "{"
        "\"CEDARLING_APPLICATION_NAME\": \"MyApp\","
        "\"CEDARLING_LOG_LEVEL\": \"INFO\","
        "\"CEDARLING_LOG_TYPE\": \"std_out\","
        "\"CEDARLING_POLICY_STORE_LOCAL_FN\": \"./policy-store.yaml\""
    "}";

    // Create a new instance
    CedarlingInstanceResult instance_result;
    int ret = cedarling_new(config, &instance_result);
    
    if (ret != 0) {
        printf("Failed to create instance: %s\n", instance_result.error_message);
        cedarling_free_instance_result(&instance_result);
        return 1;
    }

    uint64_t instance_id = instance_result.instance_id;
    printf("Instance created with ID: %llu\n", (unsigned long long)instance_id);
    cedarling_free_instance_result(&instance_result);

    // Use instance for authorization...

    // Cleanup
    cedarling_shutdown(instance_id);
    cedarling_drop(instance_id);
    // Shuts down all library-held instances and clears this thread's last error
    cedarling_cleanup();

    return 0;
}
```

## Authorization

Cedarling provides two authorization methods. Both return a decision for an action on a resource in a context. They differ in where the identity data comes from:

- [**Token-based authorization**](#token-based-authorization-multi-issuer): the app passes JSON Web Tokens (JWTs). The Cedarling validates them and maps them to Cedar entities under `context.tokens`.
- [**`authorize`**](#authorize): the app passes the principal directly, for example a user from its own login or a workload or service without a token.

### Token-based authorization (multi-issuer)

Use `cedarling_authorize_multi_issuer` with JWTs. Cedarling maps token data to Cedar entities based on the token types declared in the policy store's [`trusted-issuers.json`](../reference/cedarling-policy-store.md#trusted-issuersjson).

**1. Define the request JSON:**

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
```

**2. Authorize:**

```c
CedarlingResult auth_result;
int ret = cedarling_authorize_multi_issuer(instance_id, request, &auth_result);

if (ret == 0) {
    printf("Authorization result: %s\n", (char*)auth_result.data);
    // Parse JSON result to check decision
} else {
    printf("Authorization error: %s\n", auth_result.error_message);
}
cedarling_free_result(&auth_result);
```

See [Multi-Issuer Authorization](../reference/cedarling-multi-issuer.md) for more details.

### `authorize`

Use `cedarling_authorize` when you have custom principals (not derived from JWTs):

**1. Define the request JSON with principals:**

```c
const char* request = "{"
    "\"principals\": ["
    "    {"
    "        \"cedar_entity_mapping\": {\"entity_type\": \"Jans::TestPrincipal1\", \"id\": \"user123\"},"
    "        \"is_ok\": true"
    "    }"
    "],"
    "\"action\": \"Jans::Action::\\\"UpdateForTestPrincipals\\\"\","
    "\"resource\": {"
    "    \"cedar_entity_mapping\": {\"entity_type\": \"Jans::Issue\", \"id\": \"random_id\"},"
    "    \"org_id\": \"some_long_id\","
    "    \"country\": \"US\""
    "},"
    "\"context\": {}"
"}";
```

**2. Authorize:**

```c
CedarlingResult auth_result;
int ret = cedarling_authorize(instance_id, request, &auth_result);

if (ret == 0) {
    char* result_str = (char*)auth_result.data;
    printf("Authorization result: %s\n", result_str);
    
    // Check if decision is true
    if (strstr(result_str, "\"decision\":true") != NULL) {
        printf("Access granted\n");
    } else {
        printf("Access denied\n");
    }
} else {
    printf("Authorization error: %s\n", auth_result.error_message);
}
cedarling_free_result(&auth_result);
```

### Batch Authorization

The response body is a JSON string. Each `results[i]` is either `{"Ok": {decision, request_id, response}}` (Cedar reached a decision) or `{"Err": {"variant": "...", "message": "...", "item_index": i}}` (item failed to build). Positional mapping to `items[i]` is preserved for both branches; the shared `batch_id` (UUIDv7) is stamped on every per-item decision-log entry.

Request body: `{ "principal": {...} | null, "items": [ { "resource": ..., "action": "...", "context": {} }, ... ] }`.

```c
const char* request =
    "{"
    "  \"principal\": { \"cedar_entity_mapping\": { \"entity_type\": \"Jans::TestPrincipal1\", \"id\": \"u1\" }, \"is_ok\": true },"
    "  \"items\": ["
    "    { \"resource\": { \"cedar_entity_mapping\": { \"entity_type\": \"Jans::Issue\", \"id\": \"doc-1\" }, \"org_id\": \"acme\", \"country\": \"US\" },"
    "      \"action\": \"Jans::Action::\\\"UpdateForTestPrincipals\\\"\", \"context\": {} },"
    "    { \"resource\": { \"cedar_entity_mapping\": { \"entity_type\": \"Jans::Issue\", \"id\": \"doc-2\" }, \"org_id\": \"acme\", \"country\": \"US\" },"
    "      \"action\": \"Jans::Action::\\\"UpdateForTestPrincipals\\\"\", \"context\": {} }"
    "  ]"
    "}";

CedarlingResult batch_result;
int ret = cedarling_authorize_batch(instance_id, request, &batch_result);
if (ret == 0) {
    // batch_result.data is a JSON string. Feed it through your JSON parser to
    // switch on `"Ok"` / `"Err"` per item, e.g.:
    //   { "batch_id": "01945...",
    //     "results": [
    //       { "Ok":  { "decision": true, "request_id": "...", "response": {...} } },
    //       { "Err": { "variant": "action_parse", "message": "...", "item_index": 1 } }
    //     ] }
    printf("%s\n", (char*)batch_result.data);
} else {
    printf("Batch error: %s\n", batch_result.error_message);
}
cedarling_free_result(&batch_result);
```

For multi-issuer, the request body is `{ "tokens": [...], "items": [...] }` and the call is `cedarling_authorize_multi_issuer_batch`. Same response shape and lifecycle (`cedarling_free_result` when done). See [Batch Authorization](../reference/cedarling-authz.md#batch-authorization) for the request / response shape, failure model, and `BatchItemError` variant list.

### Custom policies

To add policies to one request (say, the rules of one tenant), compile them once and pass their id with each request. The id works with every instance.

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

These variants of the request functions take the id: `cedarling_authorize_with_custom_policies`, `cedarling_authorize_batch_with_custom_policies`, `cedarling_authorize_multi_issuer_with_custom_policies` and `cedarling_authorize_multi_issuer_batch_with_custom_policies`. An unknown or freed id fails the call with `CUSTOM_POLICIES_NOT_FOUND`. These functions ignore a `custom_policies` member in the request JSON, so pass the id as an argument.

Compile at startup and when a tenant's text changes, not per request. If compiling fails, do not continue without the tenant's policies: a `forbid` in them would not apply. Each kind of error has its own [code](#error-codes), and `rejected_id` holds the set id or policy id the error is about, or `NULL`.

Compiled policies stay in memory until you free them or call `cedarling_cleanup()`. You can free them while other threads run requests with them.

See [Custom policies per request](../reference/cedarling-authz.md#custom-policies-per-request) for the rules.

## Context Data API

The Context Data API allows you to push external data into the Cedarling evaluation context, making it available in Cedar policies through the `context.data` namespace.

### Push Data

Store data in the context for use in policy evaluation:

TTL is given in seconds; use `<= 0` when you do not want to override the store default.

```c
const char* value = "{\"role\": [\"admin\", \"editor\"], \"level\": 5}";
CedarlingResult push_result;
int ret = cedarling_context_push(instance_id, "user:123", value, 300, &push_result);
if (ret != 0) {
    printf("Error pushing data: %s\n", push_result.error_message);
}
cedarling_free_result(&push_result);
```

### Get Data

Retrieve stored data by key:

```c
CedarlingResult get_result;
int ret = cedarling_context_get(instance_id, "user:123", &get_result);
if (ret == 0) {
    char* value = (char*)get_result.data;
    if (strcmp(value, "null") != 0) {
        printf("Value: %s\n", value);
    } else {
        printf("Key not found\n");
    }
}
cedarling_free_result(&get_result);
```

### Remove Data

Remove a specific entry:

```c
CedarlingResult remove_result;
int ret = cedarling_context_remove(instance_id, "user:123", &remove_result);
if (ret == 0) {
    printf("Remove result: %s\n", (char*)remove_result.data);  // {"removed": true/false}
}
cedarling_free_result(&remove_result);
```

### Clear All Data

Remove all entries from the data store:

```c
CedarlingResult clear_result;
int ret = cedarling_context_clear(instance_id, &clear_result);
cedarling_free_result(&clear_result);
```

### List All Entries

List all entries with their metadata:

```c
CedarlingResult list_result;
int ret = cedarling_context_list(instance_id, &list_result);
if (ret == 0) {
    printf("Entries: %s\n", (char*)list_result.data);  // JSON array
}
cedarling_free_result(&list_result);
```

### Get Statistics

Get statistics about the data store:

```c
CedarlingResult stats_result;
int ret = cedarling_context_stats(instance_id, &stats_result);
if (ret == 0) {
    printf("Stats: %s\n", (char*)stats_result.data);
}
cedarling_free_result(&stats_result);
```

### Using Data in Cedar Policies

Data pushed via the Context Data API is automatically available in Cedar policies under the `context.data` namespace:

```cedar
permit(
    principal,
    action == Jans::Action::"read",
    resource
) when {
    context.data["user:123"].role.contains("admin")
};
```

## Logging

Retrieve logs stored in memory:

```c
// Get all logs and clear the buffer
CedarlingStringArray logs;
int ret = cedarling_pop_logs(instance_id, &logs);
if (ret == 0) {
    printf("Retrieved %zu logs\n", logs.count);
    for (size_t i = 0; i < logs.count; i++) {
        printf("Log %zu: %s\n", i + 1, logs.items[i]);
    }
    cedarling_free_string_array(&logs);
}

// Get all log IDs
CedarlingStringArray log_ids;
ret = cedarling_get_log_ids(instance_id, &log_ids);
if (ret == 0) {
    printf("Found %zu log IDs\n", log_ids.count);
    cedarling_free_string_array(&log_ids);
}

// Get logs by tag
CedarlingStringArray tagged_logs;
ret = cedarling_get_logs_by_tag(instance_id, "authorization", &tagged_logs);
cedarling_free_string_array(&tagged_logs);

// Get logs by request ID
CedarlingStringArray request_logs;
ret = cedarling_get_logs_by_request_id(instance_id, "req-123", &request_logs);
cedarling_free_string_array(&request_logs);

// Get a specific log by ID
CedarlingResult log_result;
ret = cedarling_get_log_by_id(instance_id, "log-id-here", &log_result);
if (ret == 0) {
    printf("Log: %s\n", (char*)log_result.data);
} else if (log_result.error_code == KEY_NOT_FOUND) {
    /* Log id does not exist (instance was valid) */
}
cedarling_free_result(&log_result);
```

## Error Handling

All functions return an error code (0 for success, non-zero for failure). Additional error information is available through:

```c
// Last error string is owned by the caller — free with cedarling_free_string
char* error = cedarling_get_last_error();
if (error) {
    printf("Last error: %s\n", error);
    cedarling_free_string(error);
}

// Clear the last error
cedarling_clear_last_error();
```

### Error Codes

Values match the `CedarlingErrorCode` enum in `cedarling_c.h` (names are `SCREAMING_SNAKE_CASE` in C).

| Code | Name | Description |
|------|------|-------------|
| 0 | Success | Operation completed successfully |
| 1 | InvalidArgument | Invalid argument provided |
| 2 | InstanceNotFound | Instance not found |
| 3 | JsonError | JSON parsing error |
| 4 | AuthorizationError | Authorization error |
| 5 | ConfigurationError | Configuration error |
| 6 | Internal | Internal error |
| 7 | KeyNotFound | Requested key or id does not exist (e.g. unknown log id) |
| 8 | CustomPoliciesNotFound | No compiled custom policies with this id, or already freed |
| 9 | CustomPoliciesInvalidSetId | Invalid set id |
| 10 | CustomPoliciesParseError | The text is not valid Cedar, or an expression is too deeply nested |
| 11 | CustomPoliciesNoPolicies | The text doesn't contain a policy |
| 12 | CustomPoliciesTemplateNotSupported | The text contains a policy template |
| 13 | CustomPoliciesInvalidPolicyId | Invalid policy id |
| 14 | CustomPoliciesDuplicatePolicyId | A policy id is not unique in the text |

## Memory Management

- **Do not free** the pointer from `cedarling_version()`: it points at static data for the library version string.
- **Must free** the pointer from `cedarling_get_last_error()` with `cedarling_free_string()` when non-null (each call returns a fresh copy).

Free struct payloads with the matching API after use:

```c
// Owned CedarlingResult
cedarling_free_result(&result);

// Owned CedarlingInstanceResult
cedarling_free_instance_result(&instance_result);

// Owned CedarlingCustomPoliciesResult (the compiled policies stay)
cedarling_free_custom_policies_result(&compiled);

// Owned CedarlingStringArray
cedarling_free_string_array(&array);

// Owned standalone C string (e.g. from cedarling_get_last_error)
cedarling_free_string(str);
```

## Complete Example

```c
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include "cedarling_c.h"

int main() {
    // Initialize
    if (cedarling_init() != 0) {
        printf("Failed to initialize\n");
        return 1;
    }

    printf("Cedarling version: %s\n", cedarling_version());

    // Configuration
    const char* config = "{"
        "\"CEDARLING_APPLICATION_NAME\": \"ExampleApp\","
        "\"CEDARLING_LOG_LEVEL\": \"DEBUG\","
        "\"CEDARLING_LOG_TYPE\": \"memory\","
        "\"CEDARLING_POLICY_STORE_LOCAL_FN\": \"./policy-store.yaml\""
    "}";

    // Create instance
    CedarlingInstanceResult instance_result;
    if (cedarling_new(config, &instance_result) != 0) {
        printf("Error: %s\n", instance_result.error_message);
        cedarling_free_instance_result(&instance_result);
        return 1;
    }
    
    uint64_t instance_id = instance_result.instance_id;
    cedarling_free_instance_result(&instance_result);

    // Push context data
    CedarlingResult push_result;
    cedarling_context_push(instance_id, "app:config",
        "{\"feature_flags\": {\"premium\": true}}", 0, &push_result);
    cedarling_free_result(&push_result);

    // Authorize
    const char* request = "{"
        "\"principals\": [{"
        "    \"cedar_entity_mapping\": {\"entity_type\": \"Jans::TestPrincipal1\", \"id\": \"user1\"},"
        "    \"is_ok\": true"
        "}],"
        "\"action\": \"Jans::Action::\\\"UpdateForTestPrincipals\\\"\","
        "\"resource\": {\"cedar_entity_mapping\": {\"entity_type\": \"Jans::Issue\", \"id\": \"res1\"}, \"org_id\": \"org1\", \"country\": \"US\"},"
        "\"context\": {}"
    "}";

    CedarlingResult auth_result;
    if (cedarling_authorize(instance_id, request, &auth_result) == 0) {
        printf("Authorization: %s\n", (char*)auth_result.data);
    } else {
        printf("Authorization error: %s\n", auth_result.error_message);
    }
    cedarling_free_result(&auth_result);

    // Get logs
    CedarlingStringArray logs;
    if (cedarling_pop_logs(instance_id, &logs) == 0) {
        printf("Logs: %zu entries\n", logs.count);
        cedarling_free_string_array(&logs);
    }

    // Cleanup
    cedarling_shutdown(instance_id);
    cedarling_drop(instance_id);
    cedarling_cleanup();  /* all instances + this thread's last error */

    printf("Done!\n");
    return 0;
}
```

## Thread Safety

All functions in the Cedarling C library are thread-safe. Multiple threads can safely use the same Cedarling instance concurrently.

## Next Steps

- Explore [Cedar Policy Language](../reference/cedarling-policy-store.md) for writing authorization policies
- Learn about [Multi-Issuer Authorization](../reference/cedarling-multi-issuer.md) for JWT-based authorization
- Review [Configuration Properties](../reference/cedarling-properties.md) for all available options

