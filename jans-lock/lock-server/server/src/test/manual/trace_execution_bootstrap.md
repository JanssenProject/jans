# Test execution bootstrap

## Local contract tests

From the repository root, run the following command with JDK 21, Maven, and
Python 3. Use a Maven repository with the Jans dependencies for your branch.

```bash
python3 automation/ci/verify_auth_trace.py
```

The command installs the local Core service in the Maven repository and runs
the Auth JUnit and TestNG suites. Lock reads the signed records from the same
run. The command checks the Surefire case counts for each class and fails on
skipped tests. The tests use simulated HTTP delivery and in-memory storage.

## Live test

Run on a test site you have permission to use. The test writes TRACE records.
Set up the keys, chains, and clients first. Use Bash, curl, jq, Python 3, and
GNU coreutils.

## Test inputs

- Set `ISSUER` to the local OIDC issuer. Get `TOKEN_URL` and `INTROSPECTION_URL`
  from its discovery document. Set `TRACE_URL` to Lock's URL ending in `/audit/trace`.
- Use the same OAuth 2.0 client for all three grants. Set `CLIENT_CONFIG` to a
  curl config file with the client's HTTP Basic credentials. Set `SCOPE` to a
  scope that lets the client call the test resource.
- Save the Config API auth header in the file at `CONFIG_HEADERS`. Use a token
  that can read the Auth session. Set `CONFIG_URL` to the API base ending in
  `/jans-config-api/api/v1/jans-auth-server`.
- Save the Lock auth header in the file at `LOCK_HEADERS`. Use a token with
  both `trace.readonly` and `trace.investigate`. Set `AUTH_PRODUCER` to
  `traceProducerId`. Use the same Lock domain for all three records.
- For an opaque token, save the resource server's introspection auth header
  in the file at `INTROSPECTION_HEADERS`.
- Set `GATEWAY_URL` to the test gateway's resource collection. Choose a safe
  test action that the gateway runs on a GET to `$GATEWAY_URL/$resource`. Set
  `RESOURCE_TYPE` to the resource type the gateway signs. The gateway must
  verify the token and send a signed `CAPABILITY_INVOKED` to Lock. The
  record needs the pair from the token, its token reference, and the target
  with the same resource type and ID. Check the gateway's Lock key scope.

Use private files for keys and tokens. Turn off shell tracing and curl verbose
output. Start a new shell for each case.

| Case | `traceEmitTokenExchangeBootstrap` | Token format | Key scope |
| --- | --- | --- | --- |
| Enabled JWT | `true` | JWT | Authentication and bootstrap |
| Enabled opaque | `true` | Opaque | Authentication and bootstrap |
| Bootstrap off | `false` | JWT or opaque | Authentication and bootstrap |
| Key scope regression | `false` | JWT or opaque | Authentication |

In the last column, use `AUTHENTICATION_EVENT` for authentication and
`EXECUTION_STARTED` for bootstrap. Run the last case on a test site that
already uses a key with scope for `AUTHENTICATION_EVENT` alone. Leave
`trace_emission` and the ID-JAG flow on in all cases. Let the Auth nodes
load the settings before you sign in. After a client change, allow the
60-second client cache entry to expire. Confirm the token format after redemption.

## Fresh login and redemption

Set `access_token_as_jwt` on the test client for JWTs. Turn it off for opaque tokens.
Set `FORMAT` to `jwt` or `opaque` and `EXPECTED_BOOTSTRAP` to `true` or `false`
as shown in the table. Start a fresh login with the test OIDC client. Send
`scope=openid` and `prompt=login`. Use the code grant and save the verified ID token as `$work/id.token` without a newline. Prepare the
directory and record the time before login.

```bash
set +x
set -euo pipefail
umask 077
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
from=$(date -u -d '5 seconds ago' +%FT%TZ)
```

Run these commands after login. The decoder writes to a private file.
Use the OIDC client and gateway to verify token signatures.

```bash
jwt_claims() {
  python3 -c 'import base64, sys; p = sys.stdin.read().split(".")[1]; sys.stdout.buffer.write(base64.urlsafe_b64decode(p + "=" * (-len(p) % 4)))' <"$1"
}
jwt_claims "$work/id.token" >"$work/id.json"
sid=$(jq -er --arg issuer "$ISSUER" '
  select(.iss == $issuer and (.jti | type == "string" and length > 0)) |
  .sid | select(type == "string" and length > 0)
' "$work/id.json")

post_token() {
  curl -fsS --config "$CLIENT_CONFIG" "$TOKEN_URL" "$@"
}
post_token \
  --data-urlencode 'grant_type=urn:ietf:params:oauth:grant-type:token-exchange' \
  --data-urlencode 'requested_token_type=urn:ietf:params:oauth:token-type:id-jag' \
  --data-urlencode 'subject_token_type=urn:ietf:params:oauth:token-type:id_token' \
  --data-urlencode "subject_token@$work/id.token" \
  --data-urlencode "audience=$ISSUER" --data-urlencode "scope=$SCOPE" >"$work/exchange.json"
jq -jer 'select(.issued_token_type == "urn:ietf:params:oauth:token-type:id-jag") |
  .access_token | select(type == "string" and length > 0)' "$work/exchange.json" >"$work/id-jag.token"

post_token \
  --data-urlencode 'grant_type=urn:ietf:params:oauth:grant-type:jwt-bearer' \
  --data-urlencode "assertion@$work/id-jag.token" \
  --data-urlencode "scope=$SCOPE" >"$work/redeem.json"
jq -jer '.access_token | select(type == "string" and length > 0)' \
  "$work/redeem.json" >"$work/access.token"
```

For an opaque token, read the new token from the database before calling
introspection. Use a separate database connection. Find the row by the SHA-256
hex digest of the access token in `tknCde`. Read the JSON in `attr` without
logging the row, the digest, or the token. With bootstrap on, check that
`traceExecutionId` matches `attributes.trace_execution_id` and that
`attributes.execution_authority` matches `ISSUER`. Compare both fields with
the response below. Record the case as incomplete if you cannot verify the
database read.

```bash
if [[ $FORMAT == jwt ]]; then
  jwt_claims "$work/access.token" >"$work/access.json"
else
  curl -fsS -H "@$INTROSPECTION_HEADERS" "$INTROSPECTION_URL" \
    --data-urlencode "token@$work/access.token" \
    --data-urlencode 'token_type_hint=access_token' \
    --data-urlencode 'response_as_jwt=false' >"$work/access.json"
  jq -e '.active == true' "$work/access.json" >/dev/null
fi
```

## Authentication and investigation

Read the login record in each case. If Lock returns 404, retry the GET within
the time your site allows for TRACE delivery.

```bash
auth_record=$(curl -fsS -H "@$CONFIG_HEADERS" "$CONFIG_URL/session/sid/$sid" |
  jq -er '.sessionAttributes.trace_auth_record_id | select(type == "string" and length > 0)')
lock() {
  curl -fsS -H "@$LOCK_HEADERS" "$@"
}
lock "$TRACE_URL/records/$auth_record" -G --data-urlencode "producer_id=$AUTH_PRODUCER" >"$work/auth.json"
sub=$(jq -er --arg sid "$sid" --arg issuer "$ISSUER" '
  select(.verification.signature_valid and .verification.key_authorized) | .assertion.trace |
  select(.event_kind == "AUTHENTICATION_EVENT" and .event.outcome == "SUCCESS"
         and .session_id == $sid and .session_issuer == $issuer
         and .subject.human_principal.issuer == $issuer) |
  .subject.human_principal.sub | select(type == "string" and length > 0)
' "$work/auth.json")

executions() {
  lock "$TRACE_URL/executions" -G --data-urlencode "person_issuer=$ISSUER" \
    --data-urlencode "person_sub=$sub" --data-urlencode "from=$from" \
    --data-urlencode "to=$to" "$@" >"$work/executions.json"
}
```

With bootstrap off, check that the client got a token and both fields are
absent. Wait for TRACE delivery, then query for the test user. Check that
the new session has no bootstrap. Use a test user set aside for the run.

```bash
if [[ $EXPECTED_BOOTSTRAP == false ]]; then
  jq -e 'has("trace_execution_id") == false and has("execution_authority") == false' \
    "$work/access.json" >/dev/null
  to=$(date -u -d '5 seconds' +%FT%TZ)
  executions
  while true; do
    jq -e --arg sid "$sid" '[.items[] | select(.session_id == $sid)] | length == 0' \
      "$work/executions.json" >/dev/null
    cursor=$(jq -r '.next_cursor // empty' "$work/executions.json")
    [[ -n $cursor ]] || break
    executions --data-urlencode "cursor=$cursor"
  done
fi
```

With bootstrap on, call the test resource once. If links are pending, run
the queries again with the same resource ID. Allow time for TRACE delivery.
Both searches must fit on one page.

```bash
if [[ $EXPECTED_BOOTSTRAP == true ]]; then
  execution=$(jq -er '.trace_execution_id | select(type == "string" and length > 0)' "$work/access.json")
  jq -e --arg issuer "$ISSUER" '.execution_authority == $issuer' "$work/access.json" >/dev/null
  resource=$(python3 -c 'import uuid; print(uuid.uuid4())')
  { printf 'Authorization: Bearer '; cat "$work/access.token"; printf '\n'; } >"$work/gateway.header"
  curl -fsS -H "@$work/gateway.header" "$GATEWAY_URL/$resource" -o /dev/null
fi
```

Skip the remaining queries when bootstrap is off.

```bash
to=$(date -u -d '5 seconds' +%FT%TZ)
executions
lock "$TRACE_URL/invocations" -G --data-urlencode "resource_type=$RESOURCE_TYPE" \
  --data-urlencode "resource_id=$resource" --data-urlencode "from=$from" \
  --data-urlencode "to=$to" >"$work/invocations.json"

jq -e --arg id "$execution" --arg issuer "$ISSUER" --arg sid "$sid" \
  --arg producer "$AUTH_PRODUCER" --arg auth "$auth_record" '
  (.next_cursor == null) and
  ([.items[] | select(.session_id == $sid)] | length == 1 and
   (.[0] | .trace_execution_id == $id and .execution_authority == $issuer
    and .authentication.status == "resolved"
    and .authentication.record == {producer_id: $producer, record_id: $auth}))
' "$work/executions.json" >/dev/null

bootstrap=$(jq -cer --arg id "$execution" '
  .items[] | select(.trace_execution_id == $id) | .bootstrap_record
' "$work/executions.json")
jq -e --arg id "$execution" --arg issuer "$ISSUER" --arg sub "$sub" \
  --arg producer "$AUTH_PRODUCER" --arg auth "$auth_record" --argjson boot "$bootstrap" '
  (.next_cursor == null) and
  (.items | length == 1 and
   (.[0] | .trace_execution_id == $id and .execution_authority == $issuer
    and .bootstrap.status == "resolved" and .bootstrap.record == $boot
    and .authentication.status == "resolved"
    and .authentication.record == {producer_id: $producer, record_id: $auth}
    and .initiator == {issuer: $issuer, sub: $sub}))
' "$work/invocations.json" >/dev/null
```

Check for one bootstrap for the login. Both links must point to the records
from this run. Report the case, token format, and result. Keep the token and
response files out of the report.
