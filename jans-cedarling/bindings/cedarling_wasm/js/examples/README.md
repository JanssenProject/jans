# Cedarling JavaScript examples

These examples run the same Cedarling workflow in Node.js, browsers, and edge applications. [`shared/run-cedarling.mjs`](shared/run-cedarling.mjs) contains the shared service calls; each entry handles its runtime-specific loading.

## Choose an example

| Environment             | Source                                     | Command                  |
| ----------------------- | ------------------------------------------ | ------------------------ |
| Node.js ESM             | [`node/esm.mjs`](node/esm.mjs)             | `npm run node:esm`       |
| Node.js CommonJS        | [`node/commonjs.cjs`](node/commonjs.cjs)   | `npm run node:commonjs`  |
| React with Vite         | [`browser/react-vite`](browser/react-vite) | `npm run dev`            |
| Browser webpack         | [`browser/webpack`](browser/webpack)       | `npm run dev:webpack`    |
| Cloudflare `/authorize` | [`edge/cloudflare`](edge/cloudflare)       | `npm run dev:cloudflare` |

The workflow covers authorization, annotations, context data, trusted issuers, memory logs, and shutdown. Its readable policy store is in [`fixtures/policy-store.yml`](fixtures/policy-store.yml).

Node examples print each operation under a service heading. Browser examples render the same canonical Cedarling results on the page and mirror them to grouped browser-console messages.

Authorization responses expose the decision, contributing policy IDs, evaluation errors, and a request ID that correlates retained logs. See the official [authorization](https://docs.jans.io/stable/cedarling/reference/cedarling-authz/) and [log field](https://docs.jans.io/stable/cedarling/reference/cedarling-logs/) references.

## Run every example

Use Node.js 22, 24, or 26 and ensure an Info-ZIP-compatible `zip` executable is
available on `PATH`. Install the parent package dependencies first because the
examples reuse its policy-archive builder, then install and verify the examples:

```sh
cd jans-cedarling/bindings/cedarling_wasm/js
npm ci --ignore-scripts
cd examples
npm ci
npx playwright install chromium
npm run check
```

`npm run check` builds the archive, exercises both Node formats and browser applications, and starts the Worker locally.

To create only the Cedar archive, run `npm run build:policy-archive`.

## TRACE

Run `npm run node:trace` or `npm run node:trace:commonjs`. In either browser example, click **Run TRACE example**. For the local Worker, start `npm run dev:cloudflare` and open `/trace`. Use `/authorize` for the original workflow.

The TRACE workflow requests two documents with `options.trace`, producing ALLOW and DENY, then makes an allowed request without TRACE context. It displays each result and its decision log. `emitted` means queued for delivery, while `not_emitted_missing_context` explains why the third request has no record. The signed `record_id` equals the result's `request_id`.

After shutdown, **TRACE delivery logs** shows retained logs, including delivery errors. **TRACE delivery counters** shows Rust's local `trace.*` metrics. `trace.accepted` counts acceptances confirmed by Lock. `trace.rejected` includes explicit rejections and unreadable responses, while `trace.dropped` counts records Cedarling no longer attempts to deliver. A missing counter means zero, and delivery failures do not change authorization decisions.

An unreadable response leaves acceptance unconfirmed: Lock may have accepted the records. Check delivery logs and Lock records to establish the outcome.

The example displays records accepted by mock Lock, which verifies their signatures using temporary keys. The tests check the loaded archive's identity and hash in decision logs and signed records, request correlation, and producer-chain links. Mock acceptance is not a production Lock receipt and does not test network connectivity, TLS, CORS, or all Lock validation rules. Fixture details are in the [maintainer guide](../docs/maintainer.md#trace-verification).

### Use a deployed server

Import `runTrace` from [`shared/run-trace.mjs`](shared/run-trace.mjs), then call `runTrace(initFromArchiveBytes, archiveBytes, config, onResult)` with your Lock configuration. This function does not install the mock. Supply these properties in `config`:

| Property                                  | Value                                                          |
| ----------------------------------------- | -------------------------------------------------------------- |
| `CEDARLING_LOCK_SERVER_CONFIGURATION_URI` | The configuration URL for your Lock Server.                    |
| `CEDARLING_LOCK_SSA_JWT`                  | An SSA authorized for Cedarling registration and TRACE writes. |
| `CEDARLING_TRACE_SIGNING_KEY_PEM`         | An Ed25519 private key in PKCS#8 PEM format.                   |
| `CEDARLING_TRACE_SIGNING_KID`             | The key ID registered for this producer in Lock Server.        |

The workflow enables Lock and TRACE with REST transport. Its producer is `javascript-trace-example`. Allow that producer and register its public key in Lock Server. This example starts a new chain on each run, so set `chainRegistrationMode: FIRST_OBSERVED` in the `traceConfiguration` of Lock Server. Lock Server then registers a chain from its first record. The setting affects every producer on that server. Read [Chain registration modes](https://docs.jans.io/nightly/janssen-server/lock/trace/#chain-registration-modes) before you change it. Keep production keys and SSAs out of source files and browser bundles. In a Worker, pass secrets from bindings inside the request handler. In Node.js, load them from your secret store or environment.

This workflow uses identities supplied by the app and disables JWT validation for its offline store. Follow [TRACE setup](https://docs.jans.io/nightly/cedarling/reference/cedarling-trace/) for the required `trace.write` scope, key registration, and chain registration. The [JavaScript runtime guidance](https://docs.jans.io/nightly/cedarling/tutorials/javascript/#lock-server-and-trace-in-the-browser) covers browser key exposure, CORS, certificates, and page lifetime.

The workflow enables local metrics and disables periodic telemetry uploads. When local metrics are off or the interval for Lock telemetry is greater than zero, **TRACE delivery counters unavailable** reports the SDK's reason. Authorization results and delivery logs remain available. When metrics are off, set `CEDARLING_LOG_LEVEL: "DEBUG"` to see individual acceptance messages. The default INFO level omits these messages.

The workflow awaits `shutDown()` to attempt delivery of queued records once, without retries, then frees the instance. Acceptance is not guaranteed. The Worker awaits the workflow before returning the response and registers the TRACE promise with `ctx.waitUntil()`. If a TRACE run is already active in the same Worker instance, `/trace` returns HTTP 409. Cleanup can continue for up to [30 seconds](https://developers.cloudflare.com/workers/runtime-apis/context/#waituntil) after a response or client disconnection. Browser unload handlers cannot reliably finish delivery.

## Security note

The multi-issuer fixture uses locally generated tokens and disables signature and status validation solely to keep the examples deterministic and offline. Production applications must keep token validation enabled, configure trusted issuers, and obtain tokens from their authentication flows. Perform a protected operation only when Cedarling returns `decision: true`. The examples display complete synthetic results; production logs should exclude unnecessary tokens, claims, and sensitive context.
