![Janssen Tarp](docs/images/logo.jpg)

# Janssen Tarp

Janssen Tarp is a browser extension from the [Janssen Project](https://github.com/JanssenProject/jans/tree/main/demos/janssen-tarp) that lets you test OpenID Connect (OIDC) authentication flows and [Cedarling](https://docs.jans.io/head/cedarling/cedarling-overview/) authorization decisions directly from your browser — no application code required.

![Janssen Tarp](docs/images/tarp-demo.gif)

In this tutorial you will:

1. Install Janssen Tarp in your browser
2. Register an OIDC client with your identity provider (IdP)
3. Run an OAuth 2.0 Authorization Code flow and inspect the tokens
4. Configure Cedarling (bootstrap configuration and policy store)
5. Run a Cedarling multi-issuer authorization request and read the decision result
6. Send TRACE records of authorization decisions to Lock Server and fetch them back

---

## 1. Prerequisites

- **Browser:** Chrome, or Firefox (version ≥ 115.0.3)
- **An OpenID Provider:** Janssen Auth Server, supports Dynamic Client Registration and is enabled

> **Self-signed certificates:** If your auth server uses a self-signed TLS certificate, open the server's URL in a browser tab first and accept the security warning. Otherwise, client registration will fail with a TLS error.

## 2. Install the extension

Download the latest release assets from the [Janssen releases page](https://github.com/JanssenProject/jans/releases/latest):

- Chrome: `demo-janssen-tarp-chrome-v{x.x.x}.zip`
- Firefox: `demo-janssen-tarp-firefox-v{x.x.x}.xpi`

**Chrome**

1. Unzip the downloaded file.
2. Go to `Settings > Extensions` and enable **Developer mode** (top right).
3. Click **Load unpacked** and select the unzipped folder.

**Firefox**

1. Open `about:addons` in the address bar.
2. Click **Extensions** in the left menu.
3. Click the gear icon next to *Manage Your Extensions*, then **Install Add-on From File...**.
4. Select the downloaded `.xpi` file.

Open the extension. You'll land on the **Authentication** tab, with two more tabs available: **Cedarling** and **AI Agent**.

![Janssen Tarp](docs/images/00-tarp-home.jpg)

## 3. Register an OIDC client

1. On the **Authentication** tab, click **+ Add Client**.
2. In the **Register OIDC Client** dialog, fill in:
   - **Issuer** (required) — your OpenID Provider host, e.g. `your-op-host.gluu.org`
   - **Scopes** — type a scope and press Enter (e.g. `openid`)
   - **Client Expiry Date** — when the client should expire
   - Tick **Add an existing client** only if you want to reuse an already-registered client instead of creating a new one.
3. Click **Register**.

![Register OIDC Client dialog](docs/images/01-register-oidc-client.jpg)

Tarp performs Dynamic Client Registration against the issuer. The new client appears in the **OIDC Clients** table with its Client ID, Client Secret, and an `Enabled` status.

![Registered client in the OIDC Clients list](docs/images/02-client-registered.jpg)

## 4. Run the authentication flow

1. In the client's row, click the ⚡ (trigger) icon under **Action**.
2. The **Authentication Flow Inputs** dialog opens. All inputs are optional:
   - **Additional Params** — extra request parameters as JSON, e.g. `{"paramOne": "valueOne"}`
   - **Acr Values** — pick the authentication method (ACR) to request
   - **Scope** — additional scopes for the request
   - **Display tokens after authentication** — tick this to see the tokens after login
3. Click **Trigger Auth Flow**.

![Authentication Flow Inputs dialog](docs/images/03-auth-flow-inputs.jpg)

Your browser is redirected to the IdP's login page. Sign in with your user credentials (if you already have a session, you may be logged in silently).

After a successful login, Tarp shows the **User Details** page with expandable sections for the **Access Token**, **ID Token**, and **User Details** (userinfo). Use **Show Payload** to decode a token, **Copy** to copy the details, and **Logout** to end the session.

![User Details page with tokens](docs/images/04-user-details-tokens.jpg)

## 5. Configure Cedarling

[Cedarling](https://docs.jans.io/stable/cedarling/) is an embedded Policy Decision Point (PDP) that evaluates authorization requests against Cedar policies. Configure it once, then test authorization decisions.

### 5.1 Add a bootstrap configuration

1. Open the **Cedarling** tab. You'll see the **Bootstrap Configuration** page.
2. Click **+ Add Configurations**.

![Empty Bootstrap Configuration page](docs/images/05-cedarling-bootstrap-empty.jpg)

3. In the **Add Cedarling Configuration** dialog, choose **JSON** (or **URL**) input. A minimal configuration is pre-filled — edit it as needed. Key properties:
   - `CEDARLING_APPLICATION_NAME` — any name, e.g. `My App`
   - `CEDARLING_POLICY_STORE_URI` — URL of your Cedar policy store (`.cjar`)
   - `CEDARLING_JWT_SIG_VALIDATION` / `CEDARLING_JWT_STATUS_VALIDATION` — `enabled`/`disabled` token validation
   - `CEDARLING_LOG_TYPE`, `CEDARLING_LOG_LEVEL`, `CEDARLING_LOG_TTL` — logging options
4. Click **Save**.

![Add Cedarling Configuration dialog](docs/images/06-add-cedarling-configuration.jpg)

The saved configuration appears in the table. Two more sub-tabs become available: **Cedarling Unsigned Authz Form** and **Cedarling Multi-Issuer Authz Form**.

![Saved bootstrap configuration](docs/images/07-bootstrap-configuration-saved.jpg)

### 5.2 Browse the policy store (optional)

Click **Browse Policy Store** in the configuration's row to inspect the loaded policy store: Cedar policies, trusted issuers, manifest, metadata, and schema. Click any file to view its contents — for example, a policy that only permits users with the `auditor` role to `Read`.

![Policy Store viewer](docs/images/08-policy-store-viewer.jpg)

## 6. Test authorization (Cedarling Multi-Issuer Authz Form)

This form builds an authorization request from tokens, an action, a resource, and optional context — then asks Cedarling for a decision.

1. On the **Cedarling** tab, open **Cedarling Multi-Issuer Authz Form**. The status badge shows **Ready** once the bootstrap configuration is initialized.

![Cedarling Multi-Issuer Authorization form](docs/images/09-multi-issuer-authz-form.jpg)

2. Fill in the **Request builder** (at least one token mapping, an action, and a non-empty resource are required):
   - **Issuer-to-Token Mapping** — the tokens to evaluate, entered as a JSON array. Each entry has a `mapping` (the Cedar token entity type) and a `payload` (the raw JWT string). If you completed the authentication flow in Section 4, copy the Access Token / ID Token values from the **User Details** page and use them here:
```json
     [
       {
         "mapping": "Jans::Access_token",
         "payload": "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ.."
       },
       {
         "mapping": "Jans::id_token",
         "payload": "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ.."
       },
       {
         "mapping": "AGT::Access_token",
         "payload": "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ.."
       }
     ]
```
 
     Add one object per token you want Cedarling to consider — typically the access token and, if you enabled **Display tokens after authentication**, the ID token as well. The `mapping` value must match a token entity type defined in your policy store's schema (see Section 5.2).
   - **Action** — the Cedar action, e.g. `Jans::Action::"Read"`
   - **Resource** — the Cedar entity, e.g. `entity_type: "Jans::Application"`, `id: "dashboard"`
   - **Context** — optional additional context attributes
   - **Log tag** — choose which logs to display: `Decision`, `System`, or `Metric`
3. Click **Run authorization**.

![Request builder with action, resource, and context](docs/images/10-multi-issuer-request.jpg)

The **Result** panel shows the outcome:

- **Decision** — `True` (allow) or `False` (deny)
- **diagnostics → reason** — which policies matched (e.g. `AdminCanReadAndWrite`, `AuditorCanOnlyRead`)
- **errors** — any evaluation errors
- **request_id** — correlates with entries in the **Logs** panel below

![Authorization result with decision and diagnostics](docs/images/11-authz-result.jpg)

Use **Clear result** to reset and try different tokens, actions, or resources. See the [Cedarling multi-issuer authorization reference](https://docs.jans.io/head/cedarling/reference/cedarling-multi-issuer/) for details.

## 7. Send TRACE records to Lock Server

With `CEDARLING_TRACE` enabled, Cedarling signs an `AUTHORIZATION_DECISION` record for every authorization request and sends it to Lock Server. Tarp registers the signing key in Lock Server, tests the configuration before saving it, and fetches the stored records back 2 minutes after each request.

```mermaid
sequenceDiagram
    participant T as Tarp (Cedarling WASM)
    participant A as Auth Server
    participant L as Lock Server
    T->>A: client_credentials token, scope trace.admin
    T->>L: Register producer key (Ed25519 public key)
    T->>L: POST trace_bulk_endpoint: signed records (trace.write)
    Note over T: 2 minutes after the request
    T->>A: client_credentials token, scope trace.readonly
    T->>L: GET executions/{trace_execution_id}
```

See [Lock Server TRACE Evidence](https://docs.jans.io/head/janssen-server/lock/trace/) and [Cedarling TRACE](https://docs.jans.io/head/cedarling/reference/cedarling-trace/) for what the records contain and how Lock Server checks them.

### 7.1 Prepare Lock Server and the clients

1. Enable TRACE in Lock Server (`traceConfiguration.enabled`). Lock Server publishes `trace_bulk_endpoint` in `/.well-known/govops-trace-configuration`, or in `/.well-known/lock-server-configuration` on releases 2.6.1 and earlier.
2. Set `traceConfiguration.chainRegistrationMode` to `FIRST_OBSERVED`. Cedarling in Tarp opens a new producer chain each time it starts. With the default `PRE_REGISTERED`, Lock Server rejects its records with `400 chain_not_registered`.
3. Get a software statement (SSA) for `CEDARLING_LOCK_SSA_JWT`. Cedarling registers a client with it and requests the `https://jans.io/oauth/lock/trace.write` scope. Allow that client to submit for Tarp's producer ID, which is `janssen-tarp-<extension ID>` by default: add the ID to `traceConfiguration.defaultAllowedProducerIds`, or to `allowedProducerIds` of the client's `clientDomainBindings` entry. Otherwise Lock Server answers `403 producer_not_allowed`.
4. Create a client with the `client_credentials` grant and the `https://jans.io/oauth/lock/trace.admin` scope. Tarp uses it to register the producer key. Add `https://jans.io/oauth/lock/trace.readonly` to let Tarp fetch the records. The client must belong to the same evidence domain as the client from step 3.
5. Use a `.cjar` policy store in `CEDARLING_POLICY_STORE_URI`. Each record carries the SHA-256 of the `.cjar` file, so a directory or YAML policy store cannot be used.

### 7.2 Add a bootstrap configuration with TRACE

1. On the **Cedarling** tab, click **+ Add Configurations**, or the edit icon of an existing configuration.
2. Add `"CEDARLING_TRACE": "enabled"` to the JSON and click **Save**. Tarp opens the **TRACE setup** page instead of saving.
3. Fill in the Lock Server properties. Tarp fills each field from the configuration when it is set there:
    - `CEDARLING_LOCK_SERVER_CONFIGURATION_URI`: for example `https://lock.example.org/.well-known/lock-server-configuration`. It must use `https`; `http` is allowed only for `localhost`.
    - `CEDARLING_LOCK_SSA_JWT`: the SSA from step 3 of section 7.1. Tarp stores it apart from the configuration and does not show it in the configuration.
    - `CEDARLING_TRACE_PRODUCER_ID`: default `janssen-tarp-<extension ID>`.
    - `CEDARLING_TRACE_SIGNING_KID`: the key ID that Lock Server looks up the producer key by. The default is the last kid Tarp registered, or the producer ID followed by today's date.
    - `CEDARLING_TRACE_ENDPOINT`: `discovered` (default) uses the `trace_bulk_endpoint` that Lock Server publishes. To send records somewhere else, enter the URL of the TRACE bulk endpoint.

![TRACE setup: Lock Server properties](docs/images/12-trace-setup-lock-properties.jpg)

4. Check the **TRACE context for authorization requests**. Tarp adds it to every authorization request:
    - `workload_id`: the extension URL. In Firefox this URL differs on each install.
    - `workload_instance_id`: the extension ID.
    - `execution_authority`: default `tarp-chatbot.example.org`.
    - **Use a new trace_execution_id for every authorization request**: clear it to record all requests under one fixed `trace_execution_id`.

    Click **Reset to defaults** to restore these values.
5. Under **Producer key registration**, enter the **Client ID** and **Client secret** of the client from step 4 of section 7.1. Tarp sends them in a `client_secret_basic` header and retries with `client_secret_post` if the token endpoint answers `401`. Once Tarp has registered the key, the credentials are optional on later saves.
6. Leave **Store the client ID and secret to fetch TRACE records from Lock Server** selected to let Tarp fetch records after each request. The secret is stored unencrypted in the extension's local storage, so anyone with access to the browser profile can read it and manage producer keys in your evidence domain.

![TRACE setup: producer key registration](docs/images/13-trace-setup-producer-key.jpg)

7. Optionally, select **Send one test authorization request and check that Lock Server accepts its TRACE record** under **Delivery test**. Tarp fills the request from the last request of the **Cedarling Unsigned Authz Form**. The request must be valid for the policy store schema, or Cedarling emits no record.
8. Click **Set up TRACE and save**. Tarp runs these steps and shows the result of each:
    1. Validate the TRACE properties.
    2. Load the signing key, or generate an Ed25519 key and store it for reuse. Tarp sets the key as `CEDARLING_TRACE_SIGNING_KEY_PEM` and stores it apart from the configuration.
    3. Discover the Lock Server endpoints and show where records go.
    4. Get an access token with the `trace.admin` scope through the `client_credentials` grant.
    5. Register the producer key, or check that the registered key matches, is valid, and is allowed `AUTHORIZATION_DECISION` records.
    6. Check that the stored client can get a `trace.readonly` token.
    7. Initialize Cedarling with the new configuration.
    8. Send the test record, if requested, and check that Lock Server accepted it.
    9. Save the configuration. Tarp sets `CEDARLING_LOCK` to `enabled`.

![TRACE setup steps](docs/images/14-trace-setup-steps.jpg)

Tarp saves the configuration only when all steps pass. If a step fails, the step shows the error; fix the input and click **Set up TRACE and save** again.

The signing key never leaves the browser, but a key held in a browser gives weaker producer assurance than a key held by a server: anyone who uses the browser profile can read the key and sign records with it.

### 7.3 Run an authorization request

Run a request from the **Cedarling Unsigned Authz Form** or the **Cedarling Multi-Issuer Authz Form** as in section 6. Under the form, the **TRACE** panel shows:

- `trace_execution_id` of the request
- **Record status**: `emitted` when Cedarling signed the record and queued it for Lock Server
- Record counters since the page opened, when `CEDARLING_METRICS_COLLECTION` is `enabled`
- Delivery errors that Cedarling logged

![TRACE panel after an authorization request](docs/images/15-trace-authz-status.jpg)

Cedarling sends records in the background, so a delivery error of a request can appear in the panel of a later request.

### 7.4 View and remove TRACE evidence

Open **TRACE Evidence** on the **Cedarling** tab. Tarp stores an entry for each authorization request sent with a TRACE context: the request type, decision, `trace_execution_id`, producer ID, kid and the request. Token values in the request are replaced with `[REDACTED]`. Tarp keeps the entries of the last 5 requests and deletes the oldest entry when a new one is added.

![TRACE Evidence list with a scheduled fetch](docs/images/16-trace-evidence-scheduled.jpg)

2 minutes after a request, Tarp gets a `trace.readonly` token with the stored client and fetches the records of the request's `trace_execution_id` from Lock Server. The fetch runs in the background, even with the Tarp page closed. The entry status changes from **Fetch scheduled** to **Fetched from Lock**, **Not found in Lock** or **Fetch failed**.

- Click the arrow of an entry to see **Evidence sent to Lock Server** and **TRACE records from Lock Server**. Use **Copy** to copy either one as JSON.
- Click the refresh icon to fetch the records again now.
- Click the trash icon to remove an entry, or **Remove all** to remove every entry.

Deleting a bootstrap configuration also removes its TRACE evidence entries, its stored `CEDARLING_LOCK_SSA_JWT` and `CEDARLING_TRACE_SIGNING_KEY_PEM` values, and its stored client ID and secret. If this cleanup is interrupted, Tarp finishes it the next time the **Cedarling** tab opens. A key that Tarp generated stays stored, so the next configuration reuses the registered producer key.

![TRACE Evidence entry with the records from Lock Server](docs/images/17-trace-evidence-fetched.jpg)

## 8. Troubleshooting

- **TLS error during client registration** — trust the server's self-signed certificate first (Section 1).
- **Registration fails against Keycloak on localhost** — in the KC admin console, set `localhost` under *Clients → Client registration → Trusted Hosts*, and create an **Optional** client scope named `openid`.
- **Authorization always denied** — verify the policy store URI in the bootstrap configuration, and that your token payloads match what the policies expect (use **Browse Policy Store** to check).
- **Discover step warns that Lock Server publishes no `trace_bulk_endpoint`**: Cedarling sends no records. Enable TRACE in Lock Server, or set `CEDARLING_TRACE_ENDPOINT` to the URL of the bulk endpoint.
- **Lock Server rejects records with `400 chain_not_registered`**: set `chainRegistrationMode` to `FIRST_OBSERVED` (section 7.1).
- **Lock Server rejects records with `403 producer_not_allowed`**: allow the Cedarling client to submit for the producer ID (section 7.1).
- **Register step fails because the kid has a different public key, is revoked or expired**: enter a new `CEDARLING_TRACE_SIGNING_KID`.
- **TRACE evidence shows Not found in Lock**: Lock Server has no record for the `trace_execution_id`. Click the refresh icon to fetch again, and check the **TRACE** panel of the request for delivery errors.
- **TRACE evidence shows Fetch failed with `403`**: grant `https://jans.io/oauth/lock/trace.readonly` to the stored client, and bind it to the same evidence domain as the Cedarling client.

## 9. More topics

- [Building Janssen Tarp from Source](./docs/build-from-source.md)
- [Using Janssen Tarp with Keycloak (localhost)](./docs/tarp-with-keycloak.md)
- [Using the AI Assistant in Janssen Tarp](./docs/ai-agents.md)
