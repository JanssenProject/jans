---
tags:
 - administration
 - lock
 - authorization / authz
 - Cedar
 - Cedarling
---

# Cedarling

The Cedarling, powered by the Rust Cedar engine, provides a fast, embeddable, and
self-contained solution for policy-based authorization, designed for both client-side and
server-side enforcement. This makes it particularly well-suited for latency-sensitive
environments like browser-based applications, mobile apps, API gateways, and embedded
devices. At less than 2M in size, it's small enough to load into your browser or
mobile application. When embedded, the Cedarling avoids slow cloud policy decisions,
enabling sub-millisecond performance. The Cedarling never fetches data to make a
decision as this is a performance killer and would make the PDP unreliable. Each request
contains the action, the resource, the context, and either an
[optional principal](./reference/cedarling-authz.md#optional-principal-and-partial-evaluation)
supplied by the app or tokens (for example JWTs) that the Cedarling validates. The app can
also push data into the Cedarling ahead of the request.

The Cedarling can be:

* Embedded in browsers with the [JavaScript (WASM) npm package](./tutorials/javascript.md)
* Embedded in mobile apps using the iOS or Android SDKs
* Integrated into backend services using the Java, Go, Rust, Python, or C SDKs
* Deployed as a sidecar
* Deployed as a centralized cloud PDP service

![Where Cedarling runs: browsers, mobile apps, and backends, connected to Lock Server](../assets/cedarling/cedarling-deployment.png)

In addition to being a library, the Cedarling is an embeddable Policy Decision Point (PDP),
which includes an in-memory cache to enable efficient logging. It connects to a Policy
Repository to obtain its policies. Enterprises may also want to connect the Cedarling to a
Janssen Lock Server, the evidence collector, to centralize decision logs (records of allowed or
denied access to a capability) and, when [TRACE](./reference/cedarling-trace.md)
is enabled, signed evidence of each decision whose request carries a TRACE context. Lock Server
can enable enterprises to perform threat detection and stream the logs to a SIEM or ITDR.

!!! tip "About Cedar"

    [Cedar](https://www.cedarpolicy.com/en) is a policy syntax invented by Amazon and used by 
    its [Verified Permission](https://aws.amazon.com/verified-permissions/) service. Cedar 
    policies enable developers to implement fine-grain access control and externalize 
    policies. Cedar is a CNCF candidate project. To learn more about why the design of Cedar 
    is **intuitive**, **fast** and **safe**, check out this [article](https://aws.amazon.com/blogs/security/how-we-designed-cedar-to-be-intuitive-to-use-fast-and-safe/) 
    or watch this [video](https://www.youtube.com/watch?v=k6pPcnLuOXY&t=1779s)

    If you're wondering how Cedar compares to Rego or OpenFGA, read this 
    [white paper](https://arxiv.org/pdf/2403.04651).

    These Cedarling docs assume you have a basic understanding of Cedar policy syntax and 
    language features.


On initialization, the Cedarling loads a "policy store", which is a set of policies, a schema,
and a list of trusted token issuers. Policy stores are application-specific, meaning each
store does **not** contain all policies and schema for all applications in your domain.
Each policy store has unique policies and a schema needed only for one specific
application.

### Cedarling Interfaces

At a high level, developers interact with the Cedarling using five core interfaces:

* **Initialization** (`init`) - Loads the policy store and retrieves configuration settings.
* **Authorization** (`authorize`) - Evaluates policies with a principal that the app passes.
* **Multi-Issuer Authorization** (`authorize_multi_issuer`) - Evaluates policies based on JWT tokens from one or more issuers.
* **Context Data API** (`data`) - Pushes external data into the evaluation context, making it available in Cedar policies through the `context.data` namespace.
* **Logging** (`log`) - Retrieves decision and system logs for auditing. 

Developers call the `init` interface on startup of their application, causing the
Cedarling to read its [bootstrap properties](./reference/cedarling-properties.md) and load its
[policy store](./reference/cedarling-policy-store.md). If configured for JWT validation, the Cedarling
will fetch the most recent issuer public keys and metadata.

Use the `authorize` method when the app asserts the principal identity directly. It answers the question: "Is this action, on this resource, with this context, allowed for this principal?" Cedarling returns an allow or deny decision. For a deny decision, Cedarling returns diagnostics that explain the decision.

The `authorize_multi_issuer` method supports JWT-based authorization. Apps provide one or more JWTs. Cedarling validates each token and converts valid tokens to Cedar entities. Cedarling then evaluates policies based on the token entities. Policies can reference individual tokens using predictable naming conventions like `context.tokens.acme_access_token` or `context.tokens.google_id_token`.

The `data` interface enables developers to push external data into the Cedarling's evaluation context. This data is automatically injected under the `context.data` namespace during policy evaluation, allowing policies to make decisions based on dynamically pushed data. Data can be stored with optional TTL (Time To Live) for automatic expiration. See the Cedarling [interfaces](./reference/cedarling-interfaces.md#context-data-api) documentation for more information.

The `log` interface enables developers to retrieve decision and system logs from the Cedarling's
in-memory cache. See the Cedarling [log](./reference/cedarling-logs.md) documentation for more information.

### Cedarling Components

The following diagram is a high-level picture of the Cedarling components:

![Cedarling components](../assets/cedarling/cedarling-components.png)

* **Interfaces** provide initialization, authorization, pushing context data, and
  reading logs, metrics, and policy annotations. See the
  [interfaces reference](./reference/cedarling-interfaces.md).
* **Policy Store Manager** loads the Policy Store from a local file, a URI, or the Lock
  Server, verifies its signature, and refreshes it. It provides the schema, the
  policies, and the list of trusted issuers.
* **JWT Service** validates token signatures and claims (e.g., `exp`) using the trusted
  issuers' OpenID configuration and JWKS, and checks whether a token is revoked using the
  Status List JWT.
* **Context Data Store** keeps data pushed through the Data API, with optional TTL.
* **Entity & Context Builder** turns validated tokens or a principal, the
  resource, and pushed data into Cedar entities and context (`context.tokens`,
  `context.data`).
* **Cedar Engine** is a recent release of the Rust Cedar Engine, thanks to Amazon. It
  returns the decision and diagnostics.
* **Observability** records decision and system logs and metrics. With
  [TRACE](./reference/cedarling-trace.md) enabled, it also signs a
  record, as evidence, of each decision whose request carries a
  [TRACE context](./reference/cedarling-authz.md#authorize-options-and-trace-context). In enterprise deployments, the optional
  **Lock Server** is the evidence collector: it receives logs, telemetry, and evidence
  for central storage, and can also provide the Policy Store.

## Authorization with and without tokens

The `authorize` and `authorize_multi_issuer` methods differ in where the identity data comes
from and who vouches for it.

### Authorization (`authorize`)

With `authorize`, the app builds the principal and resource as entity data and
passes the context as a JSON object. The Cedarling evaluates that data as given. The decision is as trustworthy as the
app that supplied the data. Use `authorize` when:

* The app authenticates users itself, for example with sessions or API keys.
* The principal is a workload, agent, device, or service that has no token.
* A gateway or the app has already validated the caller's tokens.

### Token-based access control (TBAC)

With `authorize_multi_issuer`, the app passes one or more JWTs from trusted issuers
such as identity providers, hardware platforms, and federations. By default, the Cedarling
verifies each token itself. The identity data is then signed evidence from the issuers
instead of the app's assertion. The app still supplies the action, resource, and context, and
is responsible for them. Use `authorize_multi_issuer` for federation, API gateways
that accept tokens from more than one identity provider, and decisions that depend on capabilities
asserted by different issuers.

Validation includes checking the signature against a list of trusted issuers and validating the
contents of the token (for example `exp` and `nbf`). Cedarling also checks whether the JWT is active or
revoked using the
[OAuth 2.0 Status List](https://www.ietf.org/archive/id/draft-ietf-oauth-status-list-19.html)
specification. The signature and status checks are on by default. To turn them off, use
[`CEDARLING_JWT_SIG_VALIDATION` and `CEDARLING_JWT_STATUS_VALIDATION`](./reference/cedarling-properties.md#authorize_multi_issuer-method-properties).
Claims mapping turns data from the JWT payload into Cedar entity attributes that policies can
read.

Besides tokens representing human identity, for example an `id_token`, the app can pass access
tokens and transaction tokens. The app can also pass other token types that emerge in the future.
Cedarling answers this question: *"With this bundle of tokens, is this action on this resource allowed in this context?"*

## Cedarling and Zero Trust

Zero Trust is a modern security model that assumes no implicit trust. Every request must be
explicitly authorized based on policies, identity, and context. The Cedarling enables
end-to-end Zero Trust enforcement by embedding fine-grained authorization across the
entire security stack, from client devices to backend services.

### End-to-End Authorization Enforcement

The Cedarling can be deployed **at every layer** to ensure that access decisions are
consistently enforced. The diagram below illustrates how the Cedarling operates in a
hypothetical mobile application architecture:

![Zero Trust topology with Cedarling at the IDP, mobile app, API gateway, and backend](../assets/cedarling/cedarling-zero-trust-topology.png)

1. **Identity Provider (IDP) Enforcement**  
    - The IDP can use the Cedarling to determine if a mobile application should be allowed
      to register.  
    - Example: An IDP policy might restrict registration to applications that present a
      valid Software Statement Assertion (SSA) or Google Play Integrity Attestation.

2. **Client-Side Authorization in Mobile and Web Apps**  
    - A mobile application can embed the Cedarling to enforce real-time access control
      before exposing UI components or calling APIs.  
    - Example: A finance app may check if a user's token has elevated risk signals (e.g.,
      logging in from a new device) before enabling high-risk transactions.

3. **API Gateway Enforcement**  
    - API gateways can use the Cedarling to validate JWT claims and scope permissions
      before forwarding requests to backend services.  
    - Example: A gateway might block API requests missing a valid `admin` scope or ensure
      an OAuth token is not revoked.

4. **Backend Service Authorization**  
    - The backend server can re-evaluate authorization decisions, ensuring end-to-end
      security rather than trusting the API gateway or mobile app.  
    - Example: Even if a request passes through an API gateway, the backend can recheck
      authorization policies to prevent privilege escalation.

### Why Zero Trust Needs Cedarlings

Traditional access control models assume network perimeters are secure, leading to
excessive trust in internal components. The Cedarling aligns with Zero Trust by:

- Eliminating implicit trust; each authorization decision is enforced based on real-time 
  policies.
- Improving re-usability of policies across applications to enable multi-layer security
- Ensuring consistent policies from client devices to backend services, enforcing the
  same security rules everywhere.

### Cedarling and Threat Detection

Beyond enforcing policies, the Cedarling plays a role in intrusion detection by logging
every decision. These logs can be analyzed in a SIEM (Security Information and Event
Management) system to detect:

- Unusual access patterns (e.g., a user requesting sensitive data from an unrecognized
  location).
- Token misuse (e.g., an expired JWT being replayed).
- Privilege escalation attempts (e.g., a non-admin trying to access admin-only APIs).

### Zero Trust Conclusion

By embedding the Cedarling across multiple layers of the application stack, organizations
can enforce Zero Trust security, reduce unauthorized access, and gain visibility into
access patterns. Whether it's protecting frontend applications, securing API gateways, or
rechecking requests in backend services, the Cedarling ensures every request is explicitly
authorized everywhere.

!!! tip "Why is it "The Cedarling""

    In every system where it runs, the Cedarling becomes the guardian of policy, the 
    gatekeeper of decisions. It’s lightweight, fast, and embedded close to the action, evaluating 
    access at the speed of the web. Like the kernel, the compiler, or the 
    firewall, it earns the definite article because it does something definite. It stands in 
    your stack, quiet but crucial, deciding who gets through. The Cedarling isn’t a library. 
    It’s a presence.
