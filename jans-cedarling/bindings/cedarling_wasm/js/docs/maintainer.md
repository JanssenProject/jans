# Maintaining the JavaScript package

This guide is for contributors who generate, build, validate, and release the
publishable `@janssenproject/cedarling_wasm` package. Application developers
should use the [consumer guide](../README.md); direct wasm-pack users should
use the [binding guide](../../README.md).

## Generated input and package output

Run this command from `jans-cedarling/bindings/cedarling_wasm` on a fresh checkout
and after relevant Rust source or dependency changes:

```sh
wasm-pack build --release --locked --target web --scope janssenproject
```

This generates `pkg/` in that directory, containing the JavaScript glue, TypeScript declarations, and WebAssembly binary.

From `js/`, the package build consumes `../pkg/`, uses `.build/` for intermediate output, and produces the publishable `dist/` directory below. It does not rebuild Rust:

```
dist/
├── browser/
├── esm/
├── cjs/
├── edge/
├── manual/
├── types/
│   ├── esm/
│   └── cjs/
└── wasm/
    └── cedarling_wasm_bg.wasm
```

The published package contains a single WebAssembly binary. The browser, Node.js, CommonJS, edge, and manual entry points use this same binary through their respective loading mechanisms.

**Important:**
Do not edit files in `pkg/` or `dist/` directly. These directories contain generated build artifacts and must be regenerated when the source changes.
Treat `js/` as the source of truth for handwritten package code, build configuration, and documentation.

## Build and qualify

Use Node.js 22, 24, or 26 and have `zip` on your PATH; verification builds policy archives from YAML fixtures.
From the same binding directory, install locked dependencies and browser engines:

```sh
cd js
npm ci --ignore-scripts
npx playwright install chromium firefox webkit
```

On Linux, add `--with-deps` to the Playwright command if browser system libraries are missing.

After generating `pkg/` and installing dependencies, run `npm run check` from
`js/` for complete package verification. Use the individual commands below for
targeted tasks:

| Command                  | Purpose                                                                                                                          |
| ------------------------ | -------------------------------------------------------------------------------------------------------------------------------- |
| `npm run format`         | Format handwritten package source, scripts, tests, configuration, and documentation.                                             |
| `npm run format:check`   | Check formatting without changing files.                                                                                         |
| `npm run lint`           | Check handwritten JavaScript scripts and tests for variable shadowing.                                                           |
| `npm run build`          | Assemble the shippable distribution from `../pkg/`.                                                                              |
| `npm test`               | Test initialization and the TRACE fixture contract.                                                                              |
| `npm run package:verify` | Build, pack, type-check, and execute installed ESM/CommonJS consumers; test edge packaging and automatic/manual browser loading. |
| `npm run check`          | Check formatting and lint, run unit tests, and perform full packed-artifact verification.                                        |

Prettier is pinned locally for consistent CLI and editor formatting. Generated
output and the npm-managed lockfile are excluded; embedded examples are preserved.

ESLint checks handwritten `.mjs` files with `no-shadow`; generated files are
excluded. TypeScript source is checked by the compiler during the build.

`package:verify` verifies the installed tarball, not only the source checkout.
Test CI regenerates `pkg/`, installs locked dependencies and browser engines,
then runs `npm run check`, which includes this verification.

### TRACE verification

Package checks verify TRACE signatures, request correlation, archive hashes, and producer chains through installed ESM/CommonJS and automatic/manual browser entries. Decision logs must identify the evaluated archive and match its signed TRACE record. The checks also cover GovOps endpoint discovery, unchanged authorization decisions when delivery fails, and cleanup after initialization or reporting errors. Rejection cases inspect the example's public delivery logs and counters after shutdown. A response-parsing failure cannot count as a successful per-record rejection test. Cleanup tests verify snapshot release and the original error when a reporter or shutdown fails.

The separate `examples/` checks run the pinned published nightly, browser bundles, and local Cloudflare Worker. Run `npm run check` there after installing its locked dependencies. Update the nightly manifest and lockfile together and replay both the ordinary and TRACE examples. Browser checks wait for the workflow's completion text. Worker checks issue paired TRACE requests, verify separate execution and record IDs, and confirm that later requests succeed. Unit tests hold a demo at initialization and start another to verify queuing. They also verify that initialization or reporting failures preserve the original error and allow the next demo to finish. A Workerd check ends a queued request before releasing the active demo and verifies that later requests complete. It uses a stubbed Cedarling client to isolate Worker lifetime behavior.

[`trace-fixture.mjs`](../examples/shared/trace-fixture.mjs) supplies discovery, SSA/JWKS, registration, token, and bulk responses through an in-memory `fetch` adapter. It intercepts requests to the reserved fixture origin and delegates other requests to the original `fetch`. Cleanup restores `fetch`. `runTraceDemo()` queues each fixture's installation, execution, and restoration in the same runtime. Direct fixture installations reject overlap, and `runTrace()` and the Worker's `/authorize` workflow run independently of the queue.

The collector models one producer, one valid test key, and `FIRST_OBSERVED` chain registration in one evidence domain. The collector returns Lock's acceptance and error objects. Identical replays keep the original receipt, while conflicting content produces `record_conflict`. Registered chains can arrive out of order or with broken links. The acceptance response includes the corresponding flags.

The fixture does not distribute policy stores, so it does not enforce the example's archive ID, version, or hash. Those assertions belong to the consumer tests. Receipt sequences and timestamps are synthetic. The fixture checks request methods, client credentials, and requested TRACE scope. Production token validation, key administration or revocation, the full common/event validation rules, reserved-member scanning, persistence, and real receipt chains remain outside the fixture's scope. Fixture unit tests reuse Lock's authorization-decision JSON and error catalog. Test signatures and chain digests use a reference serializer independent of the fixture.

The source-built package and pinned nightly `0.0.553` discover the TRACE bulk endpoint through the fixture's `govops-trace-configuration` document. Connections to a deployed Lock Server, TLS, and CORS require separate verification.

### Stage a release

To stage a publishable archive from an existing build, run from `js/`, replacing `1.2.3` with the intended version:

```sh
node scripts/stage-packages.mjs --version 1.2.3 --publishable --output .build/packages
```

The source manifest stays private; `--publishable` removes that restriction only from the staged manifest.
The [release workflow](https://github.com/JanssenProject/jans/blob/main/.github/workflows/build-packages.yml) stages and publishes the archive separately from test CI.

## Public API boundary

The ESM-only `./manual` entry re-exports wasm-bindgen runtime values and
declarations directly. The root and `./edge` entries expose portable
initialization functions and generated types; the handwritten code adds only
portable WebAssembly loading for `init` and `initFromArchiveBytes`.

Callable JavaScript APIs use camelCase, including `jsonString()`.
Bootstrap properties retain uppercase `CEDARLING_*` keys; request JSON,
result/data fields, and serialization retain their generated names and shapes.
The automatic entries' `initWasm` and `initSync` are initialization adapters;
`free()` remains available on generated instances.

Use only package export-map paths in consumers: the root, `./edge`, `./manual`,
and `./wasm`. Files below `dist/` are package implementation details.
