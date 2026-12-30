---
tags:
  - cedarling
  - python
  - getting-started
---

# Getting Started with Cedarling Python

- [Installation](#installation)
- [Usage](#usage)

## Installation

The Cedarling Python bindings are available via package managers using PyPI. To use them, you can either install the [cedarling-python](https://pypi.org/project/cedarling-python/) package or [build it from the source](#building-from-source).

### Building from source

You can compile a Python wheel using [Maturin](https://github.com/PyO3/maturin), a tool for building and publishing Rust-based Python packages.

**1. Set up a virtual environment**

```sh
python -m venv venv
source venv/bin/activate
```

**2. Install `maturin`**

```sh
# for non-Linux systems
pip install maturin

# for Linux systems
pip install maturin[patchelf]
```

**3. Clone the [jans](https://github.com/JanssenProject/jans) repository and navigate to the python bindings directory.**

```sh
git clone https://github.com/JanssenProject/jans.git jans
cd jans/jans-cedarling/bindings/cedarling_python/
```

**Build the bindings**

You have two options from here:

**a. Build a wheel**

```sh
maturin build --release
```

This produces a `.whl` file in the `target/wheels/` directory.

**b. Install into your virtual environment directly**

```sh
maturin develop
```

## Including in projects

If you're using a dependency manager like [Poetry](https://python-poetry.org/), you can:

**Option 1: Add the package from PyPI**

```
poetry add cedarling-python
```

**Option 2: Install the wheel manually into Poetry's virtual environment**

```
poetry run pip install path/to/wheel.whl
```

**Option 3: Add it to `pyproject.toml` statically**

```
[tool.poetry.dependencies]
cedarling_python = {path = "path/to/wheel.whl"}
```

For other dependency managers, refer to their documentation on how to use local wheels.

## Usage

### Initialization

```py
# Load the bootstrap properties from the environment variable, using default values
# for unset properties
bootstrap_config = BootstrapConfig.from_env()

# Initialize Cedarling
cedarling = Cedarling(bootstrap_config)
```

See the python documentation for `BootstrapConfig` for other config loading options.

### Policy Store Sources

Python bindings support all policy store source types. See [Cedarling Properties](../reference/cedarling-properties.md) for the full list of configuration options.

**Example configurations:**

```py
# Load from a directory
os.environ["CEDARLING_POLICY_STORE_LOCAL_FN"] = "/path/to/policy-store/"
bootstrap_config = BootstrapConfig.from_env()

# Load from a local .cjar archive (Cedar Archive)
os.environ["CEDARLING_POLICY_STORE_LOCAL_FN"] = "/path/to/policy-store.cjar"
bootstrap_config = BootstrapConfig.from_env()

# Load from a remote .cjar archive (Cedar Archive)
os.environ["CEDARLING_POLICY_STORE_URI"] = "https://example.com/policy-store.cjar"
bootstrap_config = BootstrapConfig.from_env()
```

See [Policy Store Formats](../reference/cedarling-policy-store.md#policy-store-formats) for more details.

### Authorization

Cedarling provides two authorization methods. Both return a decision for an action on a resource in a context. They differ in where the identity data comes from:

- [**Token-based authorization**](#token-based-authorization-multi-issuer): the app passes JSON Web Tokens (JWTs). The Cedarling validates them and maps them to Cedar entities under `context.tokens`.
- [**`authorize`**](#authorize): the app passes the principal directly, for example a user from its own login or a workload or service without a token.

#### Token-based authorization (multi-issuer)

For token-based authorization, use `authorize_multi_issuer`. It validates JWTs from one or more issuers and maps them to Cedar entities based on the token types declared in your policy store's [`trusted-issuers.json`](../reference/cedarling-policy-store.md#trusted-issuersjson). Cedarling does not build a principal entity. Policies read each token from `context.tokens.{issuer}_{token_type}`.

**1. Prepare tokens**

Provide tokens as a list of `TokenInput` objects. For each token, `mapping` sets the Cedar entity type, including custom token types:

```py
from cedarling_python import TokenInput

tokens = [
    TokenInput(mapping="Jans::Access_token", payload="<access_token_jwt>"),
    TokenInput(mapping="Jans::Id_token", payload="<id_token_jwt>"),
    TokenInput(mapping="Acme::DolphinToken", payload="<custom_token_jwt>"),
]
```

**2. Define the resource**

```py
resource = EntityData(
  cedar_entity_mapping=CedarEntityMapping(
    entity_type="Jans::Application",
    id="app_id_001"
  ),
  name="App Name",
  url={
    "host": "example.com",
    "path": "/admin-dashboard",
    "protocol": "https"
  }
)
```

**3. Define the action**

```py
action = 'Jans::Action::"Read"'
```

**4. Define Context (optional)**

```py
context = {
  "current_time": int(time.time()),
}
```

**5. Authorize**

```py
from cedarling_python import AuthorizeMultiIssuerRequest

request = AuthorizeMultiIssuerRequest(
    tokens=tokens,
    action=action,
    resource=resource,
    context=context
)
result = cedarling.authorize_multi_issuer(request)

if result.is_allowed():
    print("Access allowed")
    print(f"Request ID: {result.request_id()}")
else:
    print("Access denied")
```

See [Multi-Issuer Authorization](../reference/cedarling-multi-issuer.md) for more details.

#### `authorize`

With `authorize`, you pass a Principal directly. Use it when the app authenticates the principal itself, or when the principal is a workload or service without a token. The principal is optional: pass `None` to run the request with partial evaluation. If partial evaluation leaves unresolved residuals (Cedarling cannot fully determine the decision without a concrete principal), Cedarling denies the request (fail-closed). The authorization result diagnostics include the unresolved residuals, so you can identify the unresolved policies and understand why Cedarling denied the request.

**1. Define the Principal**

```py
principal = EntityData(
  cedar_entity_mapping=CedarEntityMapping(
    entity_type="Jans::User",
    id="random_user_id"
  ),
  role=["admin", "manager"]
)
```

**2. Define the Resource**

This represents the _resource_ that the action will be performed on, such as a protected API endpoint or file.

```py
resource = EntityData(
  cedar_entity_mapping=CedarEntityMapping(
    entity_type="Jans::Application",
    id="app_id_001"
  ),
  name="App Name",
  url={
    "host": "example.com",
    "path": "/admin-dashboard",
    "protocol": "https"
  }
)
```

**3. Define the Action**

An _action_ represents what the principal is trying to do to the resource. For example, read, write, or delete operations.

```py
action = 'Jans::Action::"Write"'
```

**4. Define the Context**

The _context_ represents additional data that may affect the authorization decision, such as time, location, or user-agent.

```py
context = {
    "current_time": int(time.time()),
    "device_health": ["Healthy"],
    "location": "US",
    "network": "127.0.0.1",
    "operating_system": "Linux",
}
```

**5. Build the Request**

Now you'll construct the **_request_** by including the _principal_, _action_, and _context_.

```py
request = RequestUnsigned(
  principal=principal,
  action=action,
  resource=resource,
  context=context
)
```

**6. Perform Authorization**

Finally, call the `authorize` function to check whether the principal is allowed to perform the specified action on the resource.

```py
result = cedarling.authorize(request)
```

**Key differences between authorization methods**:

| Feature         | `authorize`                                     | `authorize_multi_issuer`                   |
| --------------- | ----------------------------------------------- | ------------------------------------------ |
| Identity data   | Principal entity supplied by the app            | Validated tokens in `context.tokens`       |
| Token sources   | No tokens required                              | One or more trusted issuers                |
| Result type     | `AuthorizeResult`                               | `MultiIssuerAuthorizeResult`               |
| Decision access | `result.is_allowed()`, `result.response()`      | `result.is_allowed()`, `result.response()` |
| Use case        | Users the app authenticates, and workloads or services without tokens | Federation, OIDC, multi-org access |

#### Batch Authorization

Each `results[i]` is a `BatchItemUnsignedResult` — `.is_ok()` checks whether Cedar reached a decision; `.unwrap()` returns the `AuthorizeResult` on Ok, `.error` returns the `BatchItemError` on Err. Positional mapping to `items[i]` is preserved for both branches; the shared `batch_id` (UUIDv7) is stamped on every per-item decision-log entry.

```py
from cedarling_python import BatchAuthorizeUnsignedRequest, BatchItem

items = [
  BatchItem(resource=doc1_resource, action='Jans::Action::"View"', context={}),
  BatchItem(resource=doc2_resource, action='Jans::Action::"View"', context={}),
]

request = BatchAuthorizeUnsignedRequest(items=items, principal=principal)
response = cedarling.authorize_batch(request)

print(f"batch_id: {response.batch_id}")
for i, r in enumerate(response.results):
    if r.is_ok():
        ok = r.unwrap()
        print(f"item {i}: {'allow' if ok.is_allowed() else 'deny'}")
    else:
        err = r.error
        print(f"item {i}: build error: {err.category} at index {err.item_index}")
```

For multi-issuer, swap `BatchAuthorizeUnsignedRequest(items=items, principal=principal)` for `BatchAuthorizeMultiIssuerRequest(tokens=tokens, items=items)` and call `authorize_multi_issuer_batch`. `context` is optional on `BatchItem` and defaults to `{}`. See [Batch Authorization](../reference/cedarling-authz.md#batch-authorization) for the request / response shape, failure model, and `BatchItemError` variant list.

#### Custom policies

To add policies to one request (say, the rules of one tenant), compile them once and pass the handle in `custom_policies`. All four request classes accept it, and you can reuse a handle across requests.

```py
from cedarling_python import CustomPolicies, RequestUnsigned
from cedarling_python.custom_policies_errors import CompileCustomPoliciesError

try:
    policies = CustomPolicies.compile("tenant-42", policy_text)
except CompileCustomPoliciesError as err:
    print(f"tenant-42 has invalid policies: {err}")
    raise

request = RequestUnsigned(
    principal=principal, action=action, resource=resource, context={}, custom_policies=policies
)
result = cedarling.authorize(request)
```

Compile at startup and when a tenant's text changes, not per request. Other Python threads run while a set compiles. If compiling fails, do not continue without the tenant's policies: a `forbid` in them would not apply.

Each kind of error has its own subclass of `CompileCustomPoliciesError`. `InvalidSetId` has the rejected id in `set_id`. `TemplateNotSupported`, `InvalidPolicyId` and `DuplicatePolicyId` have the policy id in `id`.

See [Custom policies per request](../reference/cedarling-authz.md#custom-policies-per-request) for the rules.

### Logging

The logs could be retrieved using the `pop_logs` function.

```py
# Obtain latest logs from cedarling
logs: dict = cedarling.pop_logs()

# Or obtain by request ID after authorization is performed
request_id = result.request_id()
logs: dict = cedarling.get_log_by_id(request_id)
```

---

## See Also

- [Cedarling TBAC quickstart](../quick-start/cedarling-quick-start.md#implement-rbac-using-signed-tokens-tbac)
- [Cedarling `authorize` quickstart](../quick-start/cedarling-quick-start.md#implement-rbac-using-authorize)
- [Cedarling Sidecar Tutorial](../sidecar/cedarling-sidecar-tutorial.md)
- [Multi-Issuer Authorization Details](../reference/cedarling-authz.md#multi-issuer-authorization-authorize_multi_issuer)
