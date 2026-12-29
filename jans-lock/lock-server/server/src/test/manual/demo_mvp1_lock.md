# Run the `Jans Lock TRACE MVP+1` demo

Use [demo_mvp1_lock.sh](demo_mvp1_lock.sh) on a test server. Each demo run registers
producer keys and chains and writes evidence to Lock. The script leaves these records
on the server.

## Modes

Choose one mode per run. You can combine `-p FILE` or `--properties FILE` with any mode.

| Mode | What the script does |
| --- | --- |
| No arguments | Generates synthetic evidence for scenarios A through G. |
| `--setup` | Configures TRACE for one Jans Auth test VM or verifies an existing setup. Exits before running the demo. |
| `--live-auth` | Signs in as the test user and uses the new authentication event for scenarios A through G. |
| `--auth-record PRODUCER_ID RECORD_ID` | Reuses a successful authentication event from the same Lock evidence domain. Skips login. |
| `--retention` | Runs the synthetic scenarios and adds scenario H. Read the [retention warning](#evidence-retention) first. |
| `-h` or `--help` | Prints usage and exits. |

## Prerequisites

Install Bash 4 or later, curl, jq, and Python 3 with `cryptography`. You can use
`uv` to fetch the Python dependency. Keep the Python helpers beside the shell script.

On the test server, enable Lock TRACE and set `chainRegistrationMode` to `PRE_REGISTERED`.
Bind the Lock test client to an evidence domain. Grant the client the scopes
`trace.admin`, `trace.write`, `trace.readonly`, and `trace.investigate` under
`https://jans.io/oauth/lock/`.

Allow the producers `cedarling-gw-1` and `demo-gateway-1` in that domain.
Synthetic runs also need `jans-auth`. Runs with a real authentication event need
the Auth producer and `demo-bootstrap`.

For setup and live login, deploy Jans Auth with TRACE support and Jans Config API
with the Lock plugin. Use profiles for the same host across Jans Auth, Config API, and Lock.
Grant the Config API client `https://jans.io/oauth/config/read-all`. Initial setup
also requires `https://jans.io/oauth/config/write-all`.

## Select the test server

Run the commands from the repository root in the same shell.

```bash
cd jans-lock/lock-server/server/src/test/manual
export LOCK_TEST_PROFILE=jans-dev-pr.jans.info
```

For a self-signed test certificate, set `CURL_CA_BUNDLE` to the trusted certificate
file. The command `export INSECURE=1` disables TLS certificate verification.
Restrict that option to isolated test servers.

Use `--properties FILE` to override Lock profile values such as `test.server.name`,
`trace.client.id`, `trace.client.secret`, `lock.context.path`, and `tls.insecure`.
Environment variables take precedence over the file. The Auth and Config API
profiles must match the selected host.

## Initial setup

Set `LOCK_SSH_HOST` to a trusted SSH destination with root access to the Auth VM.
Verify its host key and configure key-based login first. Set `LOCK_SSH_CONFIG`
if you need a specific SSH configuration file.

```bash
export LOCK_SSH_HOST=jans-dev-pr
export LOCK_SSH_CONFIG="$HOME/.ssh/config"
./demo_mvp1_lock.sh --setup
```

On a new VM, the script performs these steps.

1. Checks Lock discovery, the client binding, and the TRACE settings.
2. Creates an Ed25519 key in a BCFKS keystore and initializes the chain state
   under `/opt/jans/jetty/jans-auth/trace` on the VM. The private key stays on the VM.
3. Registers the public key for `AUTHENTICATION_EVENT` and the producer chain in Lock.
4. Uses Config API to save the Auth producer settings and enable `trace_emission`.
   The script reads the configuration back to verify the changes.

Run `--setup` again to verify an existing installation. The script preserves
the key and chain state. If the settings conflict, review them before retrying.
Wait for Jans Auth to reload the configuration before running `--live-auth`.

## Live login

Use the standard basic login form and an RS256 test client with automatic consent
and the callback `https://jans-dev-pr.jans.info/jans-auth-rp/home.htm`.
Replace the hostname for another server.

```bash
./demo_mvp1_lock.sh --live-auth
```

The script signs in without a browser or SSH. It verifies the ID token and uses
its `sid` to retrieve `trace_auth_record_id` from Config API. It waits for Lock
to receive the event and checks the signature status, key authorization, and session.

The demo uses the real `AUTHENTICATION_EVENT` and generates synthetic
`EXECUTION_STARTED`, `AUTHORIZATION_DECISION`, and `CAPABILITY_INVOKED` records.

## Reuse a login or generate a test event

Copy the producer ID and record UUID from the `verified authentication` line
of a live run. Replace the example values with your own.

```bash
./demo_mvp1_lock.sh --auth-record jans-auth-dev-pr 1bf18e6f-a7d3-4f13-bb4a-e2898ca283b5
```

To generate the authentication event locally, omit the mode flag.

```bash
./demo_mvp1_lock.sh
```

## Expected results

Scenario A resolves the decision, bootstrap, and authentication links. Scenario B
shows pending links until the bootstrap arrives. Scenario C reports a token mismatch
and omits the initiator. Scenarios D through G check access restrictions, person
queries, pagination, discovery, and query limits.

The live run on `jans-dev-pr` reported `51 checks passed, 0 failed`. A second
`--setup` run verified the existing configuration without changing it.
An isolated test covered initial provisioning and recovery after an interrupted
registration. The initial provisioning test used simulated APIs and a real BCFKS keystore.

## Evidence retention

**Warning:** Test retention permanently removes the stored content of every record
older than two minutes on the server, including records from other users and tests.
Use a dedicated disposable server.

Before running scenario H, set `traceConfiguration.evidenceRetentionTestSeconds`
to `120` and `traceConfiguration.receiptRepairIntervalSeconds` to `60` on every
Lock node. The script leaves these settings unchanged.

```bash
./demo_mvp1_lock.sh --retention
```

Scenario H waits up to ten minutes for removal. It checks link status and replay behavior
when it retrieves and resubmits records. Restore `evidenceRetentionTestSeconds`
to `0` after the test, even if the script fails.
