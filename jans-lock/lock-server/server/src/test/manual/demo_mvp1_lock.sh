#!/bin/bash

# =============================================================================
# Demo of the Lock Server TRACE MVP+1 investigation queries
#
# Submits a signed evidence chain (AUTHENTICATION_EVENT -> EXECUTION_STARTED
# bootstrap -> AUTHORIZATION_DECISION -> CAPABILITY_INVOKED) for three
# executions and shows what the two investigation queries return, with the
# link status of every link:
#
#   GET /api/v1/audit/trace/invocations   (trace.investigate)
#   GET /api/v1/audit/trace/executions    (trace.investigate)
#
# Scenarios
#   A  full chain in order: every link resolved, initiator shown
#   B  invocation before bootstrap: links pending, no initiator; resolved after
#      the bootstrap record arrives
#   C  token mismatch: bootstrap link in conflict, no initiator
#   D  access: a trace.readonly token is refused (403) by both queries
#   E  person query: executions started by one person, authentication resolved
#   F  paging: count=1 and next_cursor return the same invocations
#   G  iteration 2 checks: TRACE discovery document, missing from (400),
#      count above the maximum (400), search retention (empty result),
#      sub-millisecond period (200)
#   H  evidence retention (opt-in, only with --retention, see below): the
#      content of a whole chain is removed by evidence retention, the three
#      links show removed/retention, there is no initiator, a resubmission of a
#      removed record is an idempotent replay and a removed record is returned
#      without its assertion and with a retention member. The letter G is
#      already taken by the iteration 2 checks above.
#
# Requirements: bash 4+, curl, jq, python3 with the `cryptography` package
# (or `uv`, used to fetch `cryptography` on the fly).
#
# Prerequisites on the Lock Server under test
#   * traceConfiguration.enabled = true, chainRegistrationMode PRE_REGISTERED
#   * CLIENT_ID is bound to an evidence domain whose allowed producers cover
#     jans-auth, cedarling-gw-1 and demo-gateway-1 (or "*")
#   * CLIENT_ID holds the scopes https://jans.io/oauth/lock/ trace.write,
#     trace.readonly, trace.admin and trace.investigate
#
# Additional prerequisites of scenario H (only with --retention)
#   * traceConfiguration.evidenceRetentionTestSeconds = 120 and
#     traceConfiguration.receiptRepairIntervalSeconds = 60 on every Lock node,
#     set by the operator before the run. This script never changes the
#     configuration of the server.
#   * WARNING: the test retention removes the stored content (assertion text and
#     derived keys) of EVERY record on the stand that is older than 2 minutes,
#     including the records of other runs, other tests and other users. It
#     cannot be undone. Use it only on a test stand, and set
#     evidenceRetentionTestSeconds back to 0 afterwards.
#   * Scenario H waits for the removal: up to 10 minutes, about 4 minutes
#     expected. Without the two settings above it times out with a message that
#     names them.
#   * Scenario H runs last, after the answer for T1. Without --retention it
#     does not run at all.
#
# Configuration
#   --properties FILE (or -p FILE) loads an external key=value file using the
#   same Lock settings as automatic_enpoints_tests.sh: test.server.name,
#   trace.client.id, trace.client.secret, lock.context.path and tls.insecure.
#   Environment values override the external file, which overrides the profile.
#   HOST, CLIENT_ID, CLIENT_SECRET and INSECURE take precedence over their
#   LOCK_* equivalents. Set INSECURE=1 for self-signed test hosts only.
#   PROFILE_FILE selects the fallback profile. By default, the profile comes from
#   test.profile in the external file or from the jans-dev.jans.info profile.
#
# What the script writes to the server (test data, cannot be deleted from Lock)
#   * 3 new producer keys (kid carries the run id) and 3 new producer chains
#     (chain id carries the run id) for the fixed producers jans-auth,
#     cedarling-gw-1 and demo-gateway-1
#   * 1 authentication record, 3 bootstrap records, 3 decisions and
#     3 invocations (session S-<run>, executions T1/T2/T3-<run>)
#   * with --retention, in addition: 1 authentication record (session
#     S4-<run>), 1 bootstrap record, 1 decision and 1 invocation (execution
#     T4-<run>), and one repeated submission of the T4 bootstrap record
#   Queries use from = run start, so earlier runs never appear in the results.
#   Private keys live in a mode-700 temp directory removed on exit. Tokens and
#   the client secret are never printed.
# =============================================================================

set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROPERTIES_FILE=""

RETENTION=0
SETUP=0
LIVE_AUTH=0
LIVE_SID=""
AUTH_RECORD=""
AUTH_PRODUCER=jans-auth

usage() {
  echo "Usage: ${0##*/} [-p FILE | --properties FILE] [--setup | --retention | --live-auth | --auth-record PRODUCER_ID RECORD_ID]"
  echo "  --setup  provision Auth TRACE on a single Jans test VM. Set LOCK_SSH_HOST to a"
  echo "           trusted root SSH destination and optionally LOCK_SSH_CONFIG to an SSH config."
  echo "           Requires matching profiles, Config API read-all and write-all, the Lock plugin,"
  echo "           enabled Lock TRACE in PRE_REGISTERED mode and a bound TRACE test client."
  echo "           Run --live-auth separately after Auth reloads its configuration."
  echo "  --live-auth  sign in with the basic test user on a TRACE-enabled server."
  echo "               Select matching Auth, Config API and Lock profiles with LOCK_TEST_PROFILE."
  echo "               Requires the standard login form, an RS256 test client with automatic"
  echo "               consent and /jans-auth-rp/home.htm callback, and config/read-all."
  echo "               Register the Auth key and chain first. This mode leaves server settings unchanged."
  echo "  --auth-record  reuse a successful Jans Auth login in the same Lock domain."
  echo "                 Use traceProducerId and record_id from the session's trace_auth_records."
  echo "                 Allow demo-bootstrap to write EXECUTION_STARTED on the test stand."
  echo "  --retention  also run scenario H (evidence retention). The stand needs"
  echo "               evidenceRetentionTestSeconds=120 and receiptRepairIntervalSeconds=60,"
  echo "               and the test retention removes the content of every record older"
  echo "               than 2 minutes on the stand. See the header of this script."
}

while (( $# )); do
  case "$1" in
    -p|--properties)
      PROPERTIES_FILE="${2:-}"
      if [[ -z "$PROPERTIES_FILE" || "$PROPERTIES_FILE" == -* ]]; then
        echo "$1 requires a properties file path" >&2
        exit 2
      fi
      shift 2
      ;;
    --setup) SETUP=1; shift ;;
    --live-auth) LIVE_AUTH=1; shift ;;
    --auth-record)
      if [[ -z "${2:-}" || "$2" == -* || ! "${3:-}" =~ ^[[:xdigit:]]{8}(-[[:xdigit:]]{4}){3}-[[:xdigit:]]{12}$ ]]; then
        echo "--auth-record requires a producer ID and a record UUID" >&2
        exit 2
      fi
      AUTH_PRODUCER="$2"
      AUTH_RECORD="$3"
      shift 3
      ;;
    --retention) RETENTION=1; shift ;;
    -h|--help) usage; exit 0 ;;
    *) echo "Unknown option: $1" >&2; usage >&2; exit 2 ;;
  esac
done

if (( SETUP )) && [[ -n "$AUTH_RECORD" || "$RETENTION" == 1 || "$LIVE_AUTH" == 1 ]]; then
  echo "Run --setup separately from demo scenarios" >&2
  exit 2
fi
if (( LIVE_AUTH )) && [[ -n "$AUTH_RECORD" || "$RETENTION" == 1 ]]; then
  echo "--live-auth cannot be combined with --auth-record or --retention" >&2
  exit 2
fi
if [[ -n "$AUTH_RECORD" ]] && (( RETENTION )); then
  echo "Use synthetic evidence for the retention scenario" >&2
  exit 2
fi

if [[ -n "$PROPERTIES_FILE" && ( ! -f "$PROPERTIES_FILE" || ! -r "$PROPERTIES_FILE" ) ]]; then
  echo "Cannot read properties file: $PROPERTIES_FILE" >&2
  exit 2
fi

trim() {
  local value="$1"
  value="${value#"${value%%[![:space:]]*}"}"
  printf '%s' "${value%"${value##*[![:space:]]}"}"
}

# Read key=value settings as data, preserving any additional '=' in the value.
file_prop() {
  local file="$1" key="$2" line value=""
  [[ -f "$file" ]] || return 0
  while IFS= read -r line || [[ -n "$line" ]]; do
    [[ "$line" == *=* && "$(trim "${line%%=*}")" == "$key" ]] || continue
    value="$(trim "${line#*=}")"
  done <"$file"
  printf '%s' "$value"
}

TEST_PROFILE="${LOCK_TEST_PROFILE:-$(file_prop "$PROPERTIES_FILE" test.profile)}"
PROFILE_FILE="${PROFILE_FILE:-$SCRIPT_DIR/../../../../client/profiles/${TEST_PROFILE:-jans-dev.jans.info}/config-jans-lock-test-data.properties}"

prop() {
  local key="$1" env_name value
  env_name="LOCK_${key^^}"
  env_name="${env_name//[.-]/_}"
  value="${!env_name:-$(file_prop "$PROPERTIES_FILE" "$key")}"
  printf '%s' "${value:-$(file_prop "$PROFILE_FILE" "$key")}"
}

CLIENT_ID="${CLIENT_ID:-$(prop trace.client.id)}"
CLIENT_SECRET="${CLIENT_SECRET:-$(prop trace.client.secret)}"
SERVER_NAME="$(prop test.server.name)"
HOST="${HOST:-https://${SERVER_NAME:-server.example.org}}"
INSECURE="${INSECURE:-$(prop tls.insecure)}"
if [[ -z "${CLIENT_ID:-}" || -z "${CLIENT_SECRET:-}" ]]; then
  echo "Configure trace.client.id and trace.client.secret in the properties file or set CLIENT_ID and CLIENT_SECRET" >&2
  exit 1
fi

LOCK_CONTEXT="$(prop lock.context.path)"
LOCK_CONTEXT="/$(printf '%s' "${LOCK_CONTEXT:-/jans-lock}" | sed 's#^/*##; s#/*$##')"
API="${HOST%/}${LOCK_CONTEXT%/}/api/v1/audit/trace"
HOST="${HOST%/}"

SCOPE_PREFIX="https://jans.io/oauth/lock"
ZERO_HASH="sha256:0000000000000000000000000000000000000000000000000000000000000000"

CURL_BASE=(-sS)
[[ "$INSECURE" == "1" || "${INSECURE,,}" == "true" ]] && CURL_BASE+=(-k)

PASS=0
FAIL=0

for tool in curl jq; do
  command -v "$tool" >/dev/null 2>&1 || { echo "required tool not found: $tool"; exit 1; }
done
if command -v python3 >/dev/null 2>&1 && python3 -c 'import cryptography' >/dev/null 2>&1; then
  PY=(python3)
elif command -v uv >/dev/null 2>&1; then
  PY=(uv run --quiet --with cryptography python3)
else
  echo "need python3 with the 'cryptography' package, or uv"; exit 1
fi

live_profile="${TEST_PROFILE:-$(basename "$(dirname "$PROFILE_FILE")")}"
if (( SETUP )); then
  [[ -n "${LOCK_SSH_HOST:-}" ]] || { echo "Set LOCK_SSH_HOST to the test VM SSH destination" >&2; exit 2; }
  printf '%s\0%s\0%s' "$CLIENT_ID" "$CLIENT_SECRET" "$LOCK_CONTEXT" |
    "${PY[@]}" -B "$SCRIPT_DIR/demo_live_auth.py" "$HOST" "$live_profile" "$INSECURE" "$LOCK_SSH_HOST"
  exit $?
fi

WORK="$(mktemp -d)"
chmod 700 "$WORK"
trap 'rm -rf "$WORK"' EXIT

cat >"$WORK/demo_sign.py" <<'PYEOF'
import base64, datetime, hashlib, json, os, sys, uuid
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
from cryptography.hazmat.primitives import serialization

def b64u(data):
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode()

def jcs(value):
    return json.dumps(value, sort_keys=True, separators=(",", ":"), ensure_ascii=False).encode("utf-8")

def load_key(path):
    with open(path, "r") as fh:
        seed = base64.urlsafe_b64decode(fh.read().strip() + "==")
    return Ed25519PrivateKey.from_private_bytes(seed)

cmd = sys.argv[1]
if cmd == "gen":
    key = Ed25519PrivateKey.generate()
    seed = key.private_bytes(serialization.Encoding.Raw, serialization.PrivateFormat.Raw,
                             serialization.NoEncryption())
    fd = os.open(sys.argv[2], os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, "w") as fh:
        fh.write(b64u(seed))
    print(b64u(key.public_key().public_bytes(serialization.Encoding.Raw, serialization.PublicFormat.Raw)))
elif cmd == "sign":
    key = load_key(sys.argv[2])
    doc = json.load(sys.stdin)
    doc.pop("signature", None)
    doc["signature"] = b64u(key.sign(jcs(doc)))
    sys.stdout.write(json.dumps(doc, separators=(",", ":"), ensure_ascii=False))
elif cmd == "digest":
    print("sha256:" + hashlib.sha256(jcs(json.load(sys.stdin))).hexdigest())
elif cmd == "sha256":
    print("sha256:" + hashlib.sha256(sys.argv[2].encode("utf-8")).hexdigest())
elif cmd == "uuid":
    print(uuid.uuid4())
elif cmd == "iso":
    t = datetime.datetime.now(datetime.timezone.utc) + datetime.timedelta(seconds=int(sys.argv[2]))
    print(t.strftime("%Y-%m-%dT%H:%M:%SZ"))
else:
    sys.exit("unknown command: " + cmd)
PYEOF

py() { "${PY[@]}" "$WORK/demo_sign.py" "$@"; }

HTTP_STATUS=""
HTTP_BODY=""

curl_quote() { # VALUE -> curl config quoted-string body on stdout; fails on other control characters
  local v="$1" nl=$'\n' cr=$'\r' tab=$'\t' vt=$'\v'
  if [[ "$v" =~ [[:cntrl:]] ]]; then
    local stripped="${v//$nl/}"; stripped="${stripped//$cr/}"; stripped="${stripped//$tab/}"; stripped="${stripped//$vt/}"
    [[ ! "$stripped" =~ [[:cntrl:]] ]] || return 1
  fi
  v="${v//\\/\\\\}"
  v="${v//\"/\\\"}"
  v="${v//$nl/\\n}"
  v="${v//$cr/\\r}"
  v="${v//$tab/\\t}"
  v="${v//$vt/\\v}"
  printf '%s' "$v"
}

pass() { PASS=$((PASS + 1)); echo "PASS  $1"; }
fail() { FAIL=$((FAIL + 1)); echo "FAIL  $1"; [[ -n "${2:-}" ]] && echo "      $2"; return 0; }
section() { echo; echo "=== $1"; }

get_token() { # SCOPE_NAME... -> token on stdout
  local response token qid qsecret scope scopes=""
  for scope in "$@"; do
    scopes+="${scopes:+ }$SCOPE_PREFIX/$scope"
  done
  if [[ "$CLIENT_ID" == *:* ]]; then
    echo "client id must not contain ':'" >&2
    return 1
  fi
  qid="$(curl_quote "$CLIENT_ID")" && qsecret="$(curl_quote "$CLIENT_SECRET")" || {
    echo "client credentials contain unsupported control characters" >&2
    return 1
  }
  response=$(printf 'user = "%s:%s"\n' "$qid" "$qsecret" \
    | curl "${CURL_BASE[@]}" -K - "$TOKEN_URL" -d "grant_type=client_credentials" \
        --data-urlencode "scope=$scopes") || return 1
  token=$(jq -r '.access_token // empty' <<<"$response") || return 1
  if [[ -z "$token" ]]; then
    echo "no access_token for scope $scopes: $(jq -r '.error // "unknown error"' <<<"$response")" >&2
    return 1
  fi
  if [[ ! "$token" =~ ^[A-Za-z0-9._~+/-]+=*$ ]]; then
    echo "access_token is not a valid bearer token" >&2
    return 1
  fi
  printf '%s' "$token"
}

http() { # METHOD URL TOKEN [curl args...] -> HTTP_STATUS, HTTP_BODY
  local method="$1" url="$2" token="$3"
  shift 3
  local out="$WORK/response.body" cfg="$WORK/request.curlrc" auth=()
  if [[ -n "$token" ]]; then
    printf 'header = "Authorization: Bearer %s"\n' "$(curl_quote "$token")" >"$cfg"
    auth=(-K "$cfg")
  fi
  HTTP_STATUS="$(curl "${CURL_BASE[@]}" -o "$out" -w '%{http_code}' -X "$method" ${auth[@]+"${auth[@]}"} "$@" "$url")" || HTTP_STATUS="000"
  rm -f "$cfg"
  HTTP_BODY="$(cat "$out" 2>/dev/null || true)"
}

post_json() { http POST "$1" "$2" -H 'Content-Type: application/json' --data-binary "$3"; }

compact() { jq -c . <<<"$1" 2>/dev/null || echo "$1"; }

check() { # DESC JQ_FILTER JSON : filter must evaluate to true on JSON
  if jq -e "$2" >/dev/null 2>&1 <<<"$3"; then
    pass "$1"
  else
    fail "$1" "filter: $2 | body: $(compact "$3")"
  fi
}

if (( LIVE_AUTH )); then
  section "Fresh Jans Auth login"
  live_result="$("${PY[@]}" "$SCRIPT_DIR/demo_live_auth.py" "$HOST" "$live_profile" "$INSECURE")" || exit 1
  AUTH_PRODUCER="$(jq -er '.producer' <<<"$live_result")" || exit 1
  AUTH_RECORD="$(jq -er '.record' <<<"$live_result")" || exit 1
  LIVE_SID="$(jq -er '.sid' <<<"$live_result")" || exit 1
fi

# --- run identity and fixed values ------------------------------------------

RUN="$(date +%s | tail -c 7)$(printf '%03d' $((RANDOM % 1000)))"
RUN_START="$(py iso -5)"
RUN_END="$(py iso 300)"

IDP="https://idp.example.org"
PERSON_SUB="7f3c9a-${RUN}"
WORKLOAD="spiffe://example.org/agent/agent-17"
RESOURCE_TYPE="Report"
RESOURCE_ID="Report::\"q3-revenue-${RUN}\""
ACTION="PublishReport"
GATEWAY="demo-gateway-1"
SESSION="S-${RUN}"
EXEC_AUTHORITY="$IDP"

declare -A PRODUCER=([auth]=jans-auth [pdp]=cedarling-gw-1 [pep]=demo-gateway-1)
if [[ -n "$AUTH_RECORD" ]]; then
  PRODUCER[auth]=demo-bootstrap
  for producer in "${PRODUCER[@]}"; do
    [[ "$AUTH_PRODUCER" != "$producer" ]] || { echo "Authentication producer conflicts with $producer" >&2; exit 2; }
  done
fi
declare -A INSTANCE=([auth]=auth-1 [pdp]=cedarling-1 [pep]=gateway-1)
declare -A KID CHAIN SEQ PREV
for pk in auth pdp pep; do
  KID[$pk]="${PRODUCER[$pk]}-${RUN}-key-1"
  CHAIN[$pk]="${PRODUCER[$pk]}-chain-${RUN}"
  SEQ[$pk]=0
  PREV[$pk]="$ZERO_HASH"
done

echo "Lock TRACE MVP+1 demo   host: ${HOST}   run: ${RUN}   period: ${RUN_START} .. ${RUN_END}"

# --- discovery, tokens, producer registration --------------------------------

section "Setup: tokens, producer keys and chains"

TOKEN_URL="$(curl "${CURL_BASE[@]}" "$HOST/.well-known/openid-configuration" | jq -r '.token_endpoint // empty')"
[[ -z "$TOKEN_URL" ]] && { echo "cannot read token_endpoint from $HOST/.well-known/openid-configuration"; exit 1; }

ADMIN_TOKEN="$(get_token trace.admin)" || exit 1
WRITE_TOKEN="$(get_token trace.write)" || exit 1
READ_TOKEN="$(get_token trace.readonly)" || exit 1
INVESTIGATE_TOKEN="$(get_token trace.investigate)" || exit 1
echo "tokens obtained: trace.admin, trace.write, trace.readonly, trace.investigate"

VALID_FROM="$(py iso -86400)"
declare -A KINDS=([auth]='["AUTHENTICATION_EVENT","EXECUTION_STARTED"]' [pdp]='["AUTHORIZATION_DECISION"]' [pep]='["CAPABILITY_INVOKED"]')
if [[ -n "$AUTH_RECORD" ]]; then
  # Lock can redact human identities for tokens with only trace.readonly.
  AUTH_RECORD_TOKEN="$(get_token trace.readonly trace.investigate)" || exit 1
  # Auth sends the event asynchronously after persisting the session.
  for ((attempt=0; attempt<=15; attempt++)); do
    http GET "$API/records/$AUTH_RECORD" "$AUTH_RECORD_TOKEN" -G --data-urlencode "producer_id=$AUTH_PRODUCER"
    [[ "$HTTP_STATUS" == 404 && "$LIVE_AUTH" == 1 && "$attempt" -lt 15 ]] || break
    sleep 1
  done
  if [[ "$HTTP_STATUS" != 200 ]] || ! jq -e --arg p "$AUTH_PRODUCER" --arg r "$AUTH_RECORD" '
    def present: type == "string" and length > 0 and (test("[[:cntrl:]]") | not);
    .producer_id == $p and .record_id == $r and
    .verification.signature_valid == true and .verification.key_authorized == true and
    (.assertion.trace | .event_kind == "AUTHENTICATION_EVENT" and .event.outcome == "SUCCESS"
      and (.session_id | present) and (.session_issuer | present)
      and .subject.human_principal.issuer == .session_issuer and (.subject.human_principal.sub | present))
  ' >/dev/null <<<"$HTTP_BODY"; then
    echo "Expected a verified successful AUTHENTICATION_EVENT from $AUTH_PRODUCER (HTTP $HTTP_STATUS)" >&2
    exit 1
  fi
  IDP="$(jq -r '.assertion.trace.session_issuer' <<<"$HTTP_BODY")"
  SESSION="$(jq -r '.assertion.trace.session_id' <<<"$HTTP_BODY")"
  PERSON_SUB="$(jq -r '.assertion.trace.subject.human_principal.sub' <<<"$HTTP_BODY")"
  if (( LIVE_AUTH )) && [[ "$SESSION" != "$LIVE_SID" || "$IDP" != "$HOST" ]]; then
    echo "Lock authentication does not match the new Jans Auth session" >&2
    exit 1
  fi
  KINDS[auth]='["EXECUTION_STARTED"]'
  pass "verified authentication $AUTH_PRODUCER/$AUTH_RECORD (remaining events are synthetic)"
fi
for pk in auth pdp pep; do
  pub="$(py gen "$WORK/$pk.key")"
  body="$(jq -n --arg p "${PRODUCER[$pk]}" --arg k "${KID[$pk]}" --arg x "$pub" --argjson kinds "${KINDS[$pk]}" --arg vf "$VALID_FROM" \
    '{producer_id: $p, kid: $k, public_key_jwk: {kty: "OKP", crv: "Ed25519", x: $x},
      authorized_event_kinds: $kinds, valid_from: $vf, valid_until: null}')"
  post_json "$API/admin/producer-keys" "$ADMIN_TOKEN" "$body"
  [[ "$HTTP_STATUS" == "201" ]] && pass "register key ${KID[$pk]}" || fail "register key ${KID[$pk]} (HTTP $HTTP_STATUS)" "$HTTP_BODY"
  body="$(jq -n --arg p "${PRODUCER[$pk]}" --arg i "${INSTANCE[$pk]}" --arg c "${CHAIN[$pk]}" \
    '{producer_id: $p, producer_instance_id: $i, producer_chain_id: $c}')"
  post_json "$API/admin/producer-chains" "$ADMIN_TOKEN" "$body"
  [[ "$HTTP_STATUS" == "201" ]] && pass "register chain ${CHAIN[$pk]}" || fail "register chain ${CHAIN[$pk]} (HTTP $HTTP_STATUS)" "$HTTP_BODY"
done

IDP_JSON="$(jq -n --arg v "$IDP" '$v')"
SUB_JSON="$(jq -n --arg v "$PERSON_SUB" '$v')"
SESSION_JSON="$(jq -n --arg v "$SESSION" '$v')"

# --- record builders ---------------------------------------------------------

token_ref() { jq -n --arg t "$1" --arg j "$2" '{issuer: '"$IDP_JSON"', token_type: $t, jti: $j}'; }

trace_authentication() { # SESSION
  jq -n --arg s "$1" '{
    eat_profile: "tag:jans.io,2026:trace-v1", event_kind: "AUTHENTICATION_EVENT",
    session_id: $s, session_issuer: '"$IDP_JSON"',
    subject: { human_principal: { issuer: '"$IDP_JSON"', sub: '"$SUB_JSON"' } },
    event: { outcome: "SUCCESS", auth_method: "passkey", acr: "urn:example:acr:passkey", amr: ["hwk", "user"] }
  }'
}

trace_bootstrap() { # EXEC SESSION ISSUED_JTI
  local exp=$(( $(date +%s) + 300 ))
  jq -n --arg e "$1" --arg s "$2" --arg fp "$(py sha256 "id-jag-${RUN}-$1")" \
        --argjson src "$(token_ref id-jag "id-jag-${RUN}-$1")" \
        --argjson up "$(token_ref id_token "id-token-${RUN}")" \
        --argjson iss "$(token_ref access_token "$3")" --argjson exp "$exp" '{
    eat_profile: "tag:jans.io,2026:trace-v1", event_kind: "EXECUTION_STARTED",
    trace_execution_id: $e, execution_authority: "'"$EXEC_AUTHORITY"'",
    session_id: $s, session_issuer: '"$IDP_JSON"',
    subject: { workload_id: "'"$WORKLOAD"'", human_sponsor: { issuer: '"$IDP_JSON"', sub: '"$SUB_JSON"' } },
    event: { bootstrap: {
      source_token_fingerprint: $fp, source_token_ref: $src, upstream_token_ref: $up, issued_token_ref: $iss,
      initial_capability_constraints: { capabilities: ["reports.publish"], resources: ["https://reports.example.org/reports"],
        audiences: ["https://reports.example.org"], expiration: $exp },
      exchange_context: { grant_type: "urn:ietf:params:oauth:grant-type:jwt-bearer",
        requested_token_type: "urn:ietf:params:oauth:token-type:access_token", exchange_service_id: "jans-auth" }
    } }
  }'
}

trace_decision() { # EXEC TOKEN_JTI
  jq -n --arg e "$1" --argjson tok "$(token_ref access_token "$2")" --arg b "$(py sha256 "policy-bundle-${RUN}")" '{
    eat_profile: "tag:jans.io,2026:trace-v1", event_kind: "AUTHORIZATION_DECISION",
    trace_execution_id: $e, execution_authority: "'"$EXEC_AUTHORITY"'",
    subject: { workload_id: "'"$WORKLOAD"'" },
    event: { decision: { action: "'"$ACTION"'", resource_type: "'"$RESOURCE_TYPE"'", outcome: "ALLOW" }, tokens: [$tok] },
    policy: { policy_store_id: "https://example.org/policy-stores/reports", policy_store_version: "1.0.0",
      policy_language: "cedar", policy_language_version: "4.4.0", bundle_hash: $b },
    runtime: { pdp_id: "cedarling-gw-1" }
  }'
}

trace_invocation() { # EXEC TOKEN_JTI
  jq -n --arg e "$1" --argjson tok "$(token_ref access_token "$2")" --arg rid "$RESOURCE_ID" '{
    eat_profile: "tag:jans.io,2026:trace-v1", event_kind: "CAPABILITY_INVOKED",
    trace_execution_id: $e, execution_authority: "'"$EXEC_AUTHORITY"'",
    subject: { workload_id: "'"$WORKLOAD"'" },
    event: { invocation: { action: "'"$ACTION"'", resource_type: "'"$RESOURCE_TYPE"'", outcome: "SUCCESS" },
      enforcement_point_id: "'"$GATEWAY"'", tokens: [$tok],
      target: { resource_type: "'"$RESOURCE_TYPE"'", resource_id: $rid } }
  }'
}

# submit PRODUCER_KEY LABEL RECORD_ID TRACE_JSON [PARENT_PRODUCER PARENT_RECORD_ID RELATIONSHIP]
# Signs the record at the current time as the next record of the producer's chain and posts it.
submit() {
  local pk="$1" label="$2" rid="$3" trace="$4" parents='[]' seq body
  if [[ -n "${5:-}" ]]; then
    parents="$(jq -n --arg p "$5" --arg r "$6" --arg t "$7" '[{producer_id: $p, record_id: $r, relationship_type: $t}]')"
  fi
  seq=$(( ${SEQ[$pk]} + 1 ))
  body="$(jq -n --arg producer "${PRODUCER[$pk]}" --arg kid "${KID[$pk]}" --arg rid "$rid" \
      --arg inst "${INSTANCE[$pk]}" --arg chain "${CHAIN[$pk]}" --argjson seq "$seq" --arg prev "${PREV[$pk]}" \
      --argjson now "$(date +%s)" --argjson trace "$trace" --argjson parents "$parents" '{
    producer: $producer, kid: $kid, record_id: $rid,
    trace: ($trace + {signed_at: $now}),
    producer_chain: { producer_id: $producer, producer_instance_id: $inst, producer_chain_id: $chain,
      sequence_number: $seq, prev_record_hash: $prev },
    parent_record_ids: $parents
  }' | py sign "$WORK/$pk.key")"
  LAST_BODY="$body"
  post_json "$API" "$WRITE_TOKEN" "$body"
  if [[ "$HTTP_STATUS" == "202" ]]; then
    SEQ[$pk]=$seq
    PREV[$pk]="$(py digest <<<"$body")"
    pass "submit $label (${PRODUCER[$pk]} seq $seq)"
  else
    fail "submit $label (HTTP $HTTP_STATUS)" "$HTTP_BODY"
  fi
}

# --- query helpers -----------------------------------------------------------

q_invocations() { # TOKEN [extra curl args]
  local token="$1"; shift
  http GET "$API/invocations" "$token" -G --data-urlencode "resource_type=$RESOURCE_TYPE" \
    --data-urlencode "resource_id=$RESOURCE_ID" --data-urlencode "from=$RUN_START" --data-urlencode "to=$RUN_END" "$@"
}

q_executions() { # TOKEN [extra curl args]
  local token="$1"; shift
  http GET "$API/executions" "$token" -G --data-urlencode "person_issuer=$IDP" \
    --data-urlencode "person_sub=$PERSON_SUB" --data-urlencode "from=$RUN_START" --data-urlencode "to=$RUN_END" "$@"
}

invocation_item() { # EXEC -> HTTP_BODY item of that execution, or null
  jq -c --arg e "$1" '[.items[]? | select(.trace_execution_id == $e)] | .[0] // empty' <<<"$HTTP_BODY"
}

invocation_table() {
  echo "  execution        bootstrap                   authentication              decision   initiator"
  jq -r '.items[]? | [.trace_execution_id,
      (.bootstrap.status + "/" + (.bootstrap.reason // "-")),
      (.authentication.status + "/" + (.authentication.reason // "-")),
      (.decision.status + "/" + (.decision.reason // "-")),
      (if .initiator then .initiator.sub else "none" end)] | @tsv' <<<"$HTTP_BODY" \
    | awk -F'\t' '{printf "  %-16s %-27s %-27s %-10s %s\n", $1, $2, $3, $4, $5}'
}

# --- identifiers -------------------------------------------------------------

T1="T1-${RUN}"; T2="T2-${RUN}"; T3="T3-${RUN}"
J1="jti-${RUN}-1"; J2="jti-${RUN}-2"; J3="jti-${RUN}-3"; J3_OTHER="jti-${RUN}-3-other"
R_AUTH="${AUTH_RECORD:-$(py uuid)}"
R_START1="$(py uuid)"; R_DEC1="$(py uuid)"; R_INV1="$(py uuid)"
R_START2="$(py uuid)"; R_DEC2="$(py uuid)"; R_INV2="$(py uuid)"
R_START3="$(py uuid)"; R_DEC3="$(py uuid)"; R_INV3="$(py uuid)"

# --- A ------------------------------------------------------------------------

section "A. Full chain in order (execution $T1)"

if [[ -z "$AUTH_RECORD" ]]; then
  submit auth "AUTHENTICATION_EVENT session $SESSION" "$R_AUTH" "$(trace_authentication "$SESSION")"
fi
submit auth "EXECUTION_STARTED $T1" "$R_START1" "$(trace_bootstrap "$T1" "$SESSION" "$J1")" "$AUTH_PRODUCER" "$R_AUTH" authenticated_by
submit pdp "AUTHORIZATION_DECISION $T1" "$R_DEC1" "$(trace_decision "$T1" "$J1")"
submit pep "CAPABILITY_INVOKED $T1" "$R_INV1" "$(trace_invocation "$T1" "$J1")" cedarling-gw-1 "$R_DEC1" authorized

q_invocations "$INVESTIGATE_TOKEN"
[[ "$HTTP_STATUS" == "200" ]] && pass "GET /invocations (HTTP 200)" || fail "GET /invocations (HTTP $HTTP_STATUS)" "$HTTP_BODY"
ITEM="$(invocation_item "$T1")"
if [[ -z "$ITEM" ]]; then
  fail "T1 invocation item present" "$(compact "$HTTP_BODY")"
else
  check "T1 decision resolved" '.decision.status == "resolved"' "$ITEM"
  check "T1 bootstrap resolved" '.bootstrap.status == "resolved"' "$ITEM"
  check "T1 authentication resolved" '.authentication.status == "resolved"' "$ITEM"
  check "T1 initiator is (idp, $PERSON_SUB)" ".initiator == {issuer: $IDP_JSON, sub: $SUB_JSON}" "$ITEM"
  check "T1 workload is agent-17" ".workload_id == \"$WORKLOAD\"" "$ITEM"
  check "T1 findings empty" '.findings == []' "$ITEM"
  check "T1 invocation record id matches" ".invocation_record.record_id == \"$R_INV1\"" "$ITEM"
fi
A_ITEM="$ITEM"
invocation_table

# --- B ------------------------------------------------------------------------

section "B. Invocation before bootstrap (execution $T2)"

submit pdp "AUTHORIZATION_DECISION $T2" "$R_DEC2" "$(trace_decision "$T2" "$J2")"
submit pep "CAPABILITY_INVOKED $T2" "$R_INV2" "$(trace_invocation "$T2" "$J2")" cedarling-gw-1 "$R_DEC2" authorized

q_invocations "$INVESTIGATE_TOKEN"
ITEM="$(invocation_item "$T2")"
if [[ -z "$ITEM" ]]; then
  fail "T2 invocation item present before bootstrap" "$(compact "$HTTP_BODY")"
else
  check "T2 bootstrap pending/record_not_received" '.bootstrap.status == "pending" and .bootstrap.reason == "record_not_received"' "$ITEM"
  check "T2 authentication pending/record_not_received" '.authentication.status == "pending" and .authentication.reason == "record_not_received"' "$ITEM"
  check "T2 no initiator" 'has("initiator") | not' "$ITEM"
fi
echo "  before bootstrap:"; invocation_table

submit auth "EXECUTION_STARTED $T2 (late)" "$R_START2" "$(trace_bootstrap "$T2" "$SESSION" "$J2")" "$AUTH_PRODUCER" "$R_AUTH" authenticated_by

q_invocations "$INVESTIGATE_TOKEN"
ITEM="$(invocation_item "$T2")"
if [[ -z "$ITEM" ]]; then
  fail "T2 invocation item present after bootstrap" "$(compact "$HTTP_BODY")"
else
  check "T2 bootstrap resolved after late bootstrap" '.bootstrap.status == "resolved"' "$ITEM"
  check "T2 authentication resolved after late bootstrap" '.authentication.status == "resolved"' "$ITEM"
  check "T2 initiator present" ".initiator == {issuer: $IDP_JSON, sub: $SUB_JSON}" "$ITEM"
fi
echo "  after bootstrap:"; invocation_table

# --- C ------------------------------------------------------------------------

section "C. Token mismatch (execution $T3)"

submit auth "EXECUTION_STARTED $T3 (issues $J3)" "$R_START3" "$(trace_bootstrap "$T3" "$SESSION" "$J3")" "$AUTH_PRODUCER" "$R_AUTH" authenticated_by
submit pdp "AUTHORIZATION_DECISION $T3 (other jti)" "$R_DEC3" "$(trace_decision "$T3" "$J3_OTHER")"
submit pep "CAPABILITY_INVOKED $T3 (other jti)" "$R_INV3" "$(trace_invocation "$T3" "$J3_OTHER")" cedarling-gw-1 "$R_DEC3" authorized

q_invocations "$INVESTIGATE_TOKEN"
ITEM="$(invocation_item "$T3")"
if [[ -z "$ITEM" ]]; then
  fail "T3 invocation item present" "$(compact "$HTTP_BODY")"
else
  check "T3 bootstrap conflict/token_mismatch" '.bootstrap.status == "conflict" and .bootstrap.reason == "token_mismatch"' "$ITEM"
  check "T3 findings contain the mismatch" '[.findings[]? | select(.link == "bootstrap" and .reason == "token_mismatch")] | length >= 1' "$ITEM"
  check "T3 no initiator key" 'has("initiator") | not' "$ITEM"
fi
invocation_table

# --- D ------------------------------------------------------------------------

section "D. Access: trace.readonly token is refused"

q_invocations "$READ_TOKEN"
[[ "$HTTP_STATUS" == "403" ]] && pass "GET /invocations with trace.readonly (HTTP 403)" || fail "GET /invocations with trace.readonly (HTTP $HTTP_STATUS, expected 403)" "$HTTP_BODY"
q_executions "$READ_TOKEN"
[[ "$HTTP_STATUS" == "403" ]] && pass "GET /executions with trace.readonly (HTTP 403)" || fail "GET /executions with trace.readonly (HTTP $HTTP_STATUS, expected 403)" "$HTTP_BODY"

# --- E ------------------------------------------------------------------------

section "E. Person query: executions started by ($IDP, $PERSON_SUB)"

q_executions "$INVESTIGATE_TOKEN"
[[ "$HTTP_STATUS" == "200" ]] && pass "GET /executions (HTTP 200)" || fail "GET /executions (HTTP $HTTP_STATUS)" "$HTTP_BODY"
EXEC_BODY="$HTTP_BODY"
if [[ -n "$AUTH_RECORD" ]]; then
  # The same person can have other executions in this time window.
  EXEC_BODY="$(jq --arg a "$T1" --arg b "$T2" --arg c "$T3" \
    '.items |= map(select(.trace_execution_id == ($a, $b, $c)))' <<<"$EXEC_BODY")"
fi
check "executions list T1, T2 and T3" "[.items[].trace_execution_id] | sort == [\"$T1\", \"$T2\", \"$T3\"]" "$EXEC_BODY"
check "every execution has authentication resolved" '.items | length == 3 and all(.[]; .authentication.status == "resolved")' "$EXEC_BODY"
check "every execution carries session $SESSION" ".items | all(.[]; .session_id == $SESSION_JSON and .session_issuer == $IDP_JSON)" "$EXEC_BODY"
echo "  execution        started_at                 workload                                  authentication"
jq -r '.items[]? | [.trace_execution_id, .started_at, .workload_id, (.authentication.status + "/" + (.authentication.reason // "-"))] | @tsv' <<<"$EXEC_BODY" \
  | awk -F'\t' '{printf "  %-16s %-26s %-41s %s\n", $1, $2, $3, $4}'

# --- F ------------------------------------------------------------------------

section "F. Paging: /invocations with count=1"

CURSOR=""; PAGES=0; IDS=""; PAGING_OK=1
while (( PAGES < 10 )); do
  extra=(--data-urlencode "count=1")
  [[ -n "$CURSOR" ]] && extra+=(--data-urlencode "cursor=$CURSOR")
  q_invocations "$INVESTIGATE_TOKEN" "${extra[@]}"
  if [[ "$HTTP_STATUS" != "200" ]]; then
    fail "paging page $((PAGES + 1)) (HTTP $HTTP_STATUS)" "$HTTP_BODY"; PAGING_OK=0; break
  fi
  PAGES=$((PAGES + 1))
  IDS+="$(jq -r '.items[]?.invocation_record.record_id' <<<"$HTTP_BODY")"$'\n'
  CURSOR="$(jq -r '.next_cursor // empty' <<<"$HTTP_BODY")"
  [[ -z "$CURSOR" ]] && break
done
if (( PAGING_OK )); then
  GOT="$(printf '%s' "$IDS" | sed '/^$/d' | sort)"
  WANT="$(printf '%s\n' "$R_INV1" "$R_INV2" "$R_INV3" | sort)"
  [[ "$(printf '%s\n' "$GOT" | sed '/^$/d' | uniq | wc -l)" == "$(printf '%s\n' "$GOT" | sed '/^$/d' | wc -l)" ]] \
    && pass "paging returned no duplicates" || fail "paging returned duplicates" "$GOT"
  [[ "$GOT" == "$WANT" ]] && pass "paging collected the 3 invocation records in $PAGES pages" \
    || fail "paging collected a different record set ($PAGES pages)" "got: $(echo $GOT) | want: $(echo $WANT)"
  [[ -z "$CURSOR" ]] && pass "last page has no next_cursor" || fail "paging did not finish within 10 pages"
fi

# --- G ------------------------------------------------------------------------

section "G. Iteration 2 checks"

DISCOVERY_URL="$HOST/.well-known/govops-trace-configuration"
http GET "$DISCOVERY_URL" ""
if [[ "$HTTP_STATUS" == "404" ]]; then
  echo "SKIP  GovOps TRACE discovery ($DISCOVERY_URL returned 404: the discovery routing flag is probably off on this deployment)"
elif [[ "$HTTP_STATUS" != "200" ]]; then
  fail "GovOps TRACE discovery (HTTP $HTTP_STATUS, expected 200)" "$HTTP_BODY"
else
  check "discovery trace_invocation_endpoint ends with /audit/trace/invocations" '.audit.trace_invocation_endpoint | type == "string" and endswith("/audit/trace/invocations")' "$HTTP_BODY"
  check "discovery trace_execution_endpoint ends with /audit/trace/executions" '.audit.trace_execution_endpoint | type == "string" and endswith("/audit/trace/executions")' "$HTTP_BODY"
fi

http GET "$API/invocations" "$INVESTIGATE_TOKEN" -G --data-urlencode "resource_type=$RESOURCE_TYPE" --data-urlencode "resource_id=$RESOURCE_ID" --data-urlencode "to=$RUN_END"
[[ "$HTTP_STATUS" == "400" ]] && pass "/invocations without from (HTTP 400)" || fail "/invocations without from (HTTP $HTTP_STATUS, expected 400)" "$HTTP_BODY"
check "/invocations without from: error invalid_request" '.error == "invalid_request"' "$HTTP_BODY"

http GET "$API/invocations" "$INVESTIGATE_TOKEN" -G --data-urlencode "resource_type=$RESOURCE_TYPE" --data-urlencode "resource_id=$RESOURCE_ID" --data-urlencode "from=$RUN_START" --data-urlencode "to=$RUN_END" --data-urlencode "count=1001"
[[ "$HTTP_STATUS" == "400" ]] && pass "/invocations count=1001 (HTTP 400)" || fail "/invocations count=1001 (HTTP $HTTP_STATUS, expected 400)" "$HTTP_BODY"
check "/invocations count=1001: error invalid_request" '.error == "invalid_request"' "$HTTP_BODY"
if jq -e 'has("reason")' >/dev/null 2>&1 <<<"$HTTP_BODY"; then
  check "/invocations count=1001: reason count_out_of_range" '.reason == "count_out_of_range"' "$HTTP_BODY"
else
  echo "SKIP  count=1001 reason (error reasons are not enabled: body has no reason)"
fi

http GET "$API/invocations" "$INVESTIGATE_TOKEN" -G --data-urlencode "resource_type=$RESOURCE_TYPE" --data-urlencode "resource_id=$RESOURCE_ID" --data-urlencode "from=2020-01-01T00:00:00Z" --data-urlencode "to=2020-01-02T00:00:00Z"
[[ "$HTTP_STATUS" == "200" ]] && pass "/invocations window older than retention (HTTP 200)" || fail "/invocations window older than retention (HTTP $HTTP_STATUS, expected 200)" "$HTTP_BODY"
check "retention window: items empty, no next_cursor" '(.items // null) == [] and (has("next_cursor") | not)' "$HTTP_BODY"

http GET "$API/invocations" "$INVESTIGATE_TOKEN" -G --data-urlencode "resource_type=$RESOURCE_TYPE" --data-urlencode "resource_id=$RESOURCE_ID" --data-urlencode "from=${RUN_START%Z}.0001Z" --data-urlencode "to=${RUN_START%Z}.0009Z"
[[ "$HTTP_STATUS" == "200" ]] && pass "/invocations sub-millisecond window (HTTP 200)" || fail "/invocations sub-millisecond window (HTTP $HTTP_STATUS, expected 200)" "$HTTP_BODY"

# --- answer -------------------------------------------------------------------

section "Answer for the T1 invocation"

if [[ -n "$A_ITEM" ]]; then
  AUTH_METHOD=""
  http GET "$API/records/$R_AUTH" "${AUTH_RECORD_TOKEN:-$READ_TOKEN}" -G --data-urlencode "producer_id=$AUTH_PRODUCER"
  [[ "$HTTP_STATUS" == "200" ]] && AUTH_METHOD="$(jq -r '[.. | .auth_method? // empty] | .[0] // empty' <<<"$HTTP_BODY")"
  INVOKED_AT="$(jq -r '.invoked_at' <<<"$A_ITEM")"
  q_executions "$INVESTIGATE_TOKEN"
  STARTED_AT="$(jq -r --arg e "$T1" '.items[]? | select(.trace_execution_id == $e) | .started_at' <<<"$HTTP_BODY")"
  link() { jq -r ".$1.status + (if .$1.reason then \"/\" + .$1.reason else \"\" end)" <<<"$A_ITEM"; }
  echo "At $INVOKED_AT, gateway $GATEWAY recorded one $(jq -r '.outcome' <<<"$A_ITEM") $ACTION invocation on $RESOURCE_ID."
  echo "  agent:       $(jq -r '.workload_id' <<<"$A_ITEM")"
  echo "  execution:   $(jq -r '.trace_execution_id' <<<"$A_ITEM") (authority $(jq -r '.execution_authority' <<<"$A_ITEM"), started ${STARTED_AT:-unknown})"
  echo "  initiator:   $(jq -r '.initiator | "(" + .issuer + ", " + .sub + ")"' <<<"$A_ITEM")"
  echo "  session:     $SESSION"
  echo "  auth method: ${AUTH_METHOD:-not available} (the identity provider's statement, from the authentication record)"
  echo "  links:       decision=$(link decision), bootstrap=$(link bootstrap), authentication=$(link authentication)"
  echo "  not established: independent passkey evidence, that the person asked for this task or approved this action, or the effect in the Reports API"
else
  echo "T1 invocation item not available."
fi

# --- H ------------------------------------------------------------------------

if (( RETENTION )); then
  section "H. Evidence retention (execution T4-${RUN}, session S4-${RUN})"
  echo "  The test retention removes the content of EVERY record older than 2 minutes on this stand."

  refresh_tokens() { # the wait can outlive the lifetime of the tokens obtained at the start
    WRITE_TOKEN="$(get_token trace.write)" && READ_TOKEN="$(get_token trace.readonly)" \
      && INVESTIGATE_TOKEN="$(get_token trace.investigate)"
  }
  refresh_tokens || fail "refresh tokens for scenario H"

  T4="T4-${RUN}"; J4="jti-${RUN}-4"; SESSION4="S4-${RUN}"
  R_AUTH4="$(py uuid)"; R_START4="$(py uuid)"; R_DEC4="$(py uuid)"; R_INV4="$(py uuid)"

  submit auth "AUTHENTICATION_EVENT session $SESSION4" "$R_AUTH4" "$(trace_authentication "$SESSION4")"
  submit auth "EXECUTION_STARTED $T4" "$R_START4" "$(trace_bootstrap "$T4" "$SESSION4" "$J4")" jans-auth "$R_AUTH4" authenticated_by
  START4_BODY="$LAST_BODY"
  submit pdp "AUTHORIZATION_DECISION $T4" "$R_DEC4" "$(trace_decision "$T4" "$J4")"

  retention_state() { # PRODUCER RECORD_ID -> 0 when the record carries retention, 1 when not yet, 2 on an unexpected HTTP status
    http GET "$API/records/$2" "$READ_TOKEN" -G --data-urlencode "producer_id=$1"
    [[ "$HTTP_STATUS" == "200" ]] || return 2
    jq -e '.retention.status == "removed"' >/dev/null 2>&1 <<<"$HTTP_BODY"
  }

  H_TIMEOUT=600
  H_INTERVAL=15
  H_DEADLINE=$(( $(date +%s) + H_TIMEOUT ))
  H_REMOVED=0
  echo "  waiting for evidence retention to remove the three records (timeout ${H_TIMEOUT} s, about 4 minutes expected)"
  while :; do
    ALL_REMOVED=1
    for ref in "jans-auth $R_AUTH4" "jans-auth $R_START4" "cedarling-gw-1 $R_DEC4"; do
      retention_state $ref && continue
      state=$?
      if (( state == 2 )); then
        fail "read of ${ref#* } while waiting for retention (HTTP $HTTP_STATUS)" "$HTTP_BODY"
        ALL_REMOVED=2
      else
        ALL_REMOVED=0
      fi
      break
    done
    if (( ALL_REMOVED == 1 )); then H_REMOVED=1; break; fi
    (( ALL_REMOVED == 2 )) && break
    if (( $(date +%s) >= H_DEADLINE )); then
      fail "evidence retention removed the T4 records within ${H_TIMEOUT} s" \
        "check on every Lock node: traceConfiguration.enabled is true, evidenceRetentionTestSeconds is 120, receiptRepairIntervalSeconds is 60. The scenario cannot continue."
      break
    fi
    echo "  not removed yet ($(date +%T)), next check in ${H_INTERVAL} s"
    sleep "$H_INTERVAL"
    refresh_tokens || { fail "refresh tokens while waiting for retention"; break; }
  done

  if (( H_REMOVED )); then
    pass "T4 authentication, bootstrap and decision carry retention"

    submit pep "CAPABILITY_INVOKED $T4" "$R_INV4" "$(trace_invocation "$T4" "$J4")" cedarling-gw-1 "$R_DEC4" authorized

    RUN_END="$(py iso 300)"
    q_invocations "$INVESTIGATE_TOKEN"
    ITEM="$(invocation_item "$T4")"
    if [[ -z "$ITEM" ]]; then
      fail "T4 invocation item present" "$(compact "$HTTP_BODY")"
    else
      check "T4 decision removed/retention with record" ".decision.status == \"removed\" and .decision.reason == \"retention\" and .decision.record.record_id == \"$R_DEC4\"" "$ITEM"
      check "T4 bootstrap removed/retention with record" ".bootstrap.status == \"removed\" and .bootstrap.reason == \"retention\" and .bootstrap.record.record_id == \"$R_START4\"" "$ITEM"
      check "T4 authentication removed/retention without record" '.authentication.status == "removed" and .authentication.reason == "retention" and (.authentication | has("record") | not)' "$ITEM"
      check "T4 no initiator" 'has("initiator") | not' "$ITEM"
      check "T4 three findings in the order decision, bootstrap, authentication" '[.findings[] | .link + ":" + .status + "/" + .reason] == ["decision:removed/retention", "bootstrap:removed/retention", "authentication:removed/retention"]' "$ITEM"
    fi
    echo "  links after retention:"; invocation_table

    post_json "$API" "$WRITE_TOKEN" "$START4_BODY"
    if [[ "$HTTP_STATUS" == "202" ]]; then
      check "resubmitted T4 bootstrap is an idempotent replay" '.idempotent_replay == true and .accepted == true' "$HTTP_BODY"
    else
      fail "resubmit of the removed T4 bootstrap (HTTP $HTTP_STATUS, expected 202)" "$HTTP_BODY"
    fi

    http GET "$API/records/$R_AUTH4" "$READ_TOKEN" -G --data-urlencode "producer_id=jans-auth"
    if [[ "$HTTP_STATUS" == "200" ]]; then
      check "removed authentication record: retention member with removed_at" '.retention.status == "removed" and .retention.reason == "retention" and (.retention.removed_at | type == "string")' "$HTTP_BODY"
      check "removed authentication record: no assertion, no assertion_raw, not restricted" 'has("assertion") == false and has("assertion_raw") == false and has("restricted") == false' "$HTTP_BODY"
      check "removed authentication record: digest, verification and receipt kept" '(.content_digest | startswith("sha256:")) and .verification.signature_valid == true and (.ingestion.receipt_sequence | type == "number") and .ingestion.receipt_state == "COMMITTED"' "$HTTP_BODY"
    else
      fail "GET /records/<authentication> (HTTP $HTTP_STATUS, expected 200)" "$HTTP_BODY"
    fi
  fi
fi

echo
echo "${PASS} checks passed, ${FAIL} failed"
[[ "$FAIL" -eq 0 ]]
