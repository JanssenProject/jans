#!/bin/bash

# =============================================================================
# Manual end-to-end test for the Lock Server TRACE endpoints
#
#   POST /api/v1/audit/trace                                   (trace.write)
#   POST /api/v1/audit/trace/bulk                              (trace.write)
#   GET  /api/v1/audit/trace/records/{record_id}               (trace.readonly)
#   GET  /api/v1/audit/trace/executions/{trace_execution_id}   (trace.readonly)
#   GET  /api/v1/audit/trace/executions?person_issuer=...      (trace.investigate)
#   GET  /api/v1/audit/trace/invocations?resource_type=...     (trace.investigate)
#   POST/GET /api/v1/audit/trace/admin/producer-keys[/revoke]  (trace.admin)
#   POST/GET /api/v1/audit/trace/admin/producer-chains         (trace.admin)
#
# Requirements: bash, curl, jq, and python3 with the `cryptography` package
# (or `uv`, which is used to fetch `cryptography` on the fly).
#
# Wire shape: Oct 13 TRACE design. Producer ids are stable logical identifiers,
# keys carry authorized_event_kinds, decisions and invocations are signed as
# singular capability facts, and bulk requests are one producer per batch.
#
# Prerequisites on the Lock Server under test
#   * traceConfiguration.enabled = true
#   * CLIENT_ID is bound to an evidence domain (clientDomainBindings, or
#     defaultEvidenceDomainId) and its allowedProducerIds (or, for the default
#     domain, defaultAllowedProducerIds) covers the producers used here
#     (e2e-pdp-<run>, e2e-pep-<run>) or contains "*".
#   * CLIENT_ID has been granted the three TRACE scopes manually. The client
#     created by jans_lock.py gets its scopes from lock-plugin-swagger.yaml
#     (config-api plugin), not from Lock's own OpenAPI file, so it does NOT have
#     them by default:
#       https://jans.io/oauth/lock/trace.admin
#       https://jans.io/oauth/lock/trace.write
#       https://jans.io/oauth/lock/trace.readonly
#   * For the investigation checks (section 7) the client should also hold
#     https://jans.io/oauth/lock/trace.investigate (the section is skipped otherwise).
#     The identity checks in section 7 show that a trace.readonly-only token gets a restricted record
#     (traceConfiguration.restrictHumanIdentityForReadonly, default true; EXPECT_RESTRICTED_IDENTITY=0 skips
#     the checks for a stand that has it false) and that a token with trace.readonly and trace.investigate gets the full record.
#   * For the wrong-scope check the client should also hold
#     https://jans.io/oauth/lock/log.write (the section is skipped otherwise).
#
# Configuration (environment variables; placeholders below are NOT real secrets)
#   HOST            https://server.example.org
#   CLIENT_ID       "2200...."
#   CLIENT_SECRET   "..."
#   INSECURE        set to 1 to add curl -k (self-signed test hosts only)
#   CA_FILE         PEM file with the host certificate or CA, passed to curl as --cacert;
#                   use it instead of INSECURE for a self-signed stand
#   CHAIN_REGISTRATION_MODE
#                   PRE_REGISTERED (default) or FIRST_OBSERVED: must match the
#                   server's traceConfiguration.chainRegistrationMode; selects the
#                   unregistered-chain checks in section 5. The script cannot
#                   change the server configuration.
#   EXPECT_RESTRICTED_IDENTITY
#                   1 (default): the stand has traceConfiguration.restrictHumanIdentityForReadonly
#                   true (the default), so the restricted-record checks in section 7 must pass and a
#                   full record fails them. Set to 0 only for a stand configured with false: the
#                   restricted-record checks are then skipped.
#   OTHER_CLIENT_ID / OTHER_CLIENT_SECRET
#                   optional: a client bound to a DIFFERENT evidence domain and
#                   holding trace.readonly; enables the cross-domain 404 check.
#
# Producer keys are generated per run, kept in a mode-700 temp directory and
# removed on exit. Keys cannot be deleted from Lock, so every run registers new
# uniquely named keys and chains.
# =============================================================================

set -euo pipefail

HOST="${HOST:-https://server.example.org}"
CLIENT_ID="${CLIENT_ID:-2200....}"
CLIENT_SECRET="${CLIENT_SECRET:-...}"
OTHER_CLIENT_ID="${OTHER_CLIENT_ID:-}"
OTHER_CLIENT_SECRET="${OTHER_CLIENT_SECRET:-}"
INSECURE="${INSECURE:-0}"
CA_FILE="${CA_FILE:-}"
CHAIN_REGISTRATION_MODE="${CHAIN_REGISTRATION_MODE:-PRE_REGISTERED}"
EXPECT_RESTRICTED_IDENTITY="${EXPECT_RESTRICTED_IDENTITY:-1}"
case "$EXPECT_RESTRICTED_IDENTITY" in
  0|1) ;;
  *) echo "❌ EXPECT_RESTRICTED_IDENTITY must be 0 or 1, got '${EXPECT_RESTRICTED_IDENTITY}'"; exit 2 ;;
esac

API="${HOST}/jans-lock/api/v1/audit/trace"
TOKEN_URL="${HOST}/jans-auth/restv1/token"

SCOPE_ADMIN="https://jans.io/oauth/lock/trace.admin"
SCOPE_WRITE="https://jans.io/oauth/lock/trace.write"
SCOPE_READ="https://jans.io/oauth/lock/trace.readonly"
SCOPE_INVESTIGATE="https://jans.io/oauth/lock/trace.investigate"
SCOPE_WRONG="https://jans.io/oauth/lock/log.write"

ZERO_HASH="sha256:0000000000000000000000000000000000000000000000000000000000000000"

CURL_BASE=(-sS)
[[ "$INSECURE" == "1" ]] && CURL_BASE+=(-k)
[[ -n "$CA_FILE" ]] && CURL_BASE+=(--cacert "$CA_FILE")

PASS=0
FAIL=0
SKIP=0

# ─────────────────────────────────────────────────────────────────────────────
# Tooling checks and signing helper
# ─────────────────────────────────────────────────────────────────────────────

for tool in curl jq; do
  command -v "$tool" >/dev/null 2>&1 || { echo "❌ required tool not found: $tool"; exit 1; }
done

if command -v python3 >/dev/null 2>&1 && python3 -c 'import cryptography' >/dev/null 2>&1; then
  PY=(python3)
elif command -v uv >/dev/null 2>&1; then
  PY=(uv run --quiet --with cryptography python3)
else
  echo "❌ need python3 with the 'cryptography' package, or uv (to fetch it)."
  exit 1
fi

WORK="$(mktemp -d)"
chmod 700 "$WORK"
trap 'rm -rf "$WORK"' EXIT

cat >"$WORK/trace_sign.py" <<'PYEOF'
# Standard library + cryptography. Canonicalization is RFC 8785 for the subset used
# here: integers, booleans, null and BMP strings only (no floats, no astral code points).
import base64, hashlib, json, os, sys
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
    pub = key.public_key().public_bytes(serialization.Encoding.Raw, serialization.PublicFormat.Raw)
    print(b64u(pub))
elif cmd == "sign":
    key = load_key(sys.argv[2])
    doc = json.load(sys.stdin)
    doc.pop("signature", None)
    doc["signature"] = b64u(key.sign(jcs(doc)))
    sys.stdout.write(json.dumps(doc, separators=(",", ":"), ensure_ascii=False))
elif cmd == "tamper-signature":
    doc = json.load(sys.stdin)
    sig = doc["signature"]
    doc["signature"] = ("B" if sig[0] == "A" else "A") + sig[1:]
    sys.stdout.write(json.dumps(doc, separators=(",", ":"), ensure_ascii=False))
elif cmd == "digest":
    print("sha256:" + hashlib.sha256(jcs(json.load(sys.stdin))).hexdigest())
elif cmd == "sha256":
    print("sha256:" + hashlib.sha256(sys.argv[2].encode("utf-8")).hexdigest())
elif cmd == "one-day-ago":
    import datetime
    t = datetime.datetime.now(datetime.timezone.utc) - datetime.timedelta(days=1)
    print(t.strftime("%Y-%m-%dT%H:%M:%SZ"))
elif cmd == "time-offset":
    import datetime
    t = datetime.datetime.now(datetime.timezone.utc) + datetime.timedelta(seconds=int(sys.argv[2]))
    print(t.strftime("%Y-%m-%dT%H:%M:%SZ"))
elif cmd == "uuid":
    import uuid
    print(uuid.uuid4())
else:
    sys.exit("unknown command: " + cmd)
PYEOF

py() { "${PY[@]}" "$WORK/trace_sign.py" "$@"; }

# ─────────────────────────────────────────────────────────────────────────────
# Helper functions
# ─────────────────────────────────────────────────────────────────────────────

HTTP_STATUS=""
HTTP_BODY=""

pass() { PASS=$((PASS + 1)); echo "✅  $1"; }
fail() { FAIL=$((FAIL + 1)); echo "❌  $1"; [[ -n "${2:-}" ]] && echo "    $2"; return 0; }
skip() { SKIP=$((SKIP + 1)); echo "⚠️  skipped: $1"; }

# Credentials go to curl through a config on stdin, tokens through a config
# file inside the private temp directory: neither shows up in the process list.
# The token is checked against the RFC 6750 b64token grammar before it reaches a curl config.
get_token() {
  local id="$1" secret="$2" scope="$3" response token error
  response=$(printf 'user = "%s:%s"\n' "$id" "$secret" \
    | curl "${CURL_BASE[@]}" -K - "$TOKEN_URL" \
        -d "grant_type=client_credentials" -d "scope=${scope// /%20}") || return 1
  token=$(jq -r '.access_token // empty' <<<"$response") || return 1
  if [[ -z "$token" ]]; then
    error=$(jq -r '.error // empty' <<<"$response") || return 1
    if [[ "$error" != "invalid_scope" ]]; then
      echo "❌ token endpoint error for scope ${scope}: ${error:-no access_token in response}" >&2
      return 1
    fi
  fi
  if [[ -n "$token" && ! "$token" =~ ^[A-Za-z0-9._~+/-]+=*$ ]]; then
    echo "❌ access_token is not a valid bearer token" >&2
    return 1
  fi
  printf '%s' "$token"
}

# http METHOD URL TOKEN [extra curl args...]  -> sets HTTP_STATUS, HTTP_BODY
# An empty TOKEN sends no Authorization header.
http() {
  local method="$1" url="$2" token="$3"
  shift 3
  local out="$WORK/response.body" cfg="$WORK/request.curlrc" auth=()
  if [[ -n "$token" ]]; then
    printf 'header = "Authorization: Bearer %s"\n' "$token" >"$cfg"
    auth=(-K "$cfg")
  fi
  HTTP_STATUS="$(curl "${CURL_BASE[@]}" -o "$out" -w '%{http_code}' -X "$method" ${auth[@]+"${auth[@]}"} "$@" "$url")" || HTTP_STATUS="000"
  rm -f "$cfg"
  HTTP_BODY="$(cat "$out" 2>/dev/null || true)"
}

post_json() { # URL TOKEN BODY
  http POST "$1" "$2" -H 'Content-Type: application/json' --data-binary "$3"
}

expect_status() { # DESC EXPECTED_STATUS [EXPECTED_ERROR_ID]
  local desc="$1" want="$2" err="${3:-}"
  if [[ "$HTTP_STATUS" != "$want" ]]; then
    fail "$desc (HTTP $HTTP_STATUS, expected $want)" "$HTTP_BODY"
    return 0
  fi
  if [[ -n "$err" ]]; then
    local got
    got="$(jq -r '.error // empty' <<<"$HTTP_BODY" 2>/dev/null || true)"
    if [[ "$got" != "$err" ]]; then
      fail "$desc (HTTP $HTTP_STATUS, error '$got', expected '$err')" "$HTTP_BODY"
      return 0
    fi
    pass "$desc (HTTP $HTTP_STATUS, $err)"
  else
    pass "$desc (HTTP $HTTP_STATUS)"
  fi
}

expect_auth_denied() { # DESC  (401 or 403)
  if [[ "$HTTP_STATUS" == "401" || "$HTTP_STATUS" == "403" ]]; then
    pass "(expected failure) $1 (HTTP $HTTP_STATUS)"
  else
    fail "UNEXPECTED $1 (HTTP $HTTP_STATUS, expected 401/403)" "$HTTP_BODY"
  fi
}

expect_jq() { # DESC JQ_FILTER (must evaluate to true against HTTP_BODY)
  if jq -e "$2" >/dev/null 2>&1 <<<"$HTTP_BODY"; then
    pass "$1"
  else
    fail "$1" "filter: $2 | body: $HTTP_BODY"
  fi
}

# ─────────────────────────────────────────────────────────────────────────────
# Record builders (current implemented wire shape)
# ─────────────────────────────────────────────────────────────────────────────

RUN_ID="$(date +%s)$RANDOM"
EXEC_ID="exec-e2e-${RUN_ID}"
EXEC_AUTHORITY="spiffe://example.org/agent/e2e-${RUN_ID}"

PRODUCER_PDP="e2e-pdp-${RUN_ID}"
PRODUCER_PEP="e2e-pep-${RUN_ID}"
KID_PDP="e2e-pdp-${RUN_ID}-key-1"
KID_PEP="e2e-pep-${RUN_ID}-key-1"
INSTANCE_PDP="e2e-pdp-instance-1"
INSTANCE_PEP="e2e-pep-instance-1"
CHAIN_PDP="e2e-chain-pdp-${RUN_ID}"
CHAIN_PEP="e2e-chain-pep-${RUN_ID}"

BUNDLE_HASH="$(py sha256 "e2e-policy-bundle-${RUN_ID}")"

# Optional trailing arguments: CHAIN_ID (default $CHAIN_PDP) and CHAIN_LINK, a JSON
# object stored unchanged as producer_chain.chain_link (default: omitted).
build_authorization_decision() { # RECORD_ID SEQ PREV_HASH SIGNED_AT [CHAIN_ID] [CHAIN_LINK] -> signed JSON
  jq -n --arg producer "$PRODUCER_PDP" --arg kid "$KID_PDP" --arg rid "$1" --argjson seq "$2" \
        --arg prev "$3" --argjson signed "$4" --arg exec "$EXEC_ID" --arg auth "$EXEC_AUTHORITY" \
        --arg instance "$INSTANCE_PDP" --arg chain "${5:-$CHAIN_PDP}" --arg bundle "$BUNDLE_HASH" \
        --argjson link "${6:-null}" '{
    producer: $producer, producer_version: "1.4.2", kid: $kid, record_id: $rid,
    trace: {
      eat_profile: "tag:jans.io,2026:trace-v1",
      event_kind: "AUTHORIZATION_DECISION",
      signed_at: $signed,
      trace_execution_id: $exec,
      execution_authority: $auth,
      subject: { workload_id: $auth, workload_instance_id: "e2e-workload-instance-1" },
      event: {
        decision: { action: "Acme::Action::\"Pay\"", resource_type: "Acme::Payment", outcome: "ALLOW" },
        tokens: [ { issuer: "https://accounts.example.org", token_type: "access_token", jti: ("e2e-jti-" + $rid) } ]
      },
      policy: {
        policy_store_id: "https://example.org/policy-stores/payments",
        policy_store_version: "1.2.3",
        policy_language: "cedar",
        policy_language_version: "4.4.0",
        bundle_hash: $bundle
      },
      runtime: { pdp_id: "e2e-pdp-001" }
    },
    producer_chain: {
      producer_id: $producer, producer_instance_id: $instance, producer_chain_id: $chain,
      sequence_number: $seq, prev_record_hash: $prev
    },
    parent_record_ids: []
  } | if $link != null then .producer_chain.chain_link = $link else . end' | py sign "$WORK/pdp.key"
}

build_capability_invoked() { # RECORD_ID SEQ PREV_HASH SIGNED_AT PARENT_RECORD_ID -> signed JSON
  jq -n --arg producer "$PRODUCER_PEP" --arg kid "$KID_PEP" --arg rid "$1" --argjson seq "$2" \
        --arg prev "$3" --argjson signed "$4" --arg parent "$5" --arg exec "$EXEC_ID" \
        --arg auth "$EXEC_AUTHORITY" --arg instance "$INSTANCE_PEP" --arg chain "$CHAIN_PEP" \
        --arg pdp "$PRODUCER_PDP" '{
    producer: $producer, kid: $kid, record_id: $rid,
    trace: {
      eat_profile: "tag:jans.io,2026:trace-v1",
      event_kind: "CAPABILITY_INVOKED",
      signed_at: $signed,
      trace_execution_id: $exec,
      execution_authority: $auth,
      subject: { workload_id: $auth },
      event: {
        invocation: { action: "Acme::Action::\"Pay\"", resource_type: "Acme::Payment", outcome: "SUCCESS" },
        enforcement_point_id: "e2e-gateway-001",
        tokens: [ { issuer: "https://accounts.example.org", token_type: "access_token", jti: ("e2e-jti-" + $parent) } ]
      }
    },
    producer_chain: {
      producer_id: $producer, producer_instance_id: $instance, producer_chain_id: $chain,
      sequence_number: $seq, prev_record_hash: $prev
    },
    parent_record_ids: [ { producer_id: $pdp, record_id: $parent, relationship_type: "authorized" } ]
  }' | py sign "$WORK/pep.key"
}

# ─────────────────────────────────────────────────────────────────────────────
# Main test flow
# ─────────────────────────────────────────────────────────────────────────────

echo "┌────────────────────────────────────────────────────────────────────┐"
echo "│                 TRACE API END-TO-END MANUAL TEST                   │"
echo "└────────────────────────────────────────────────────────────────────┘"
echo "Host: ${HOST}   Run id: ${RUN_ID}"

echo -e "\n1. Obtaining tokens\n"

ADMIN_TOKEN="$(get_token "$CLIENT_ID" "$CLIENT_SECRET" "$SCOPE_ADMIN")"
[[ -z "$ADMIN_TOKEN" ]] && { echo "❌ failed to obtain trace.admin token (is the scope granted to the client?)"; exit 1; }
echo "trace.admin token obtained"

WRITE_TOKEN="$(get_token "$CLIENT_ID" "$CLIENT_SECRET" "$SCOPE_WRITE")"
[[ -z "$WRITE_TOKEN" ]] && { echo "❌ failed to obtain trace.write token"; exit 1; }
echo "trace.write token obtained"

READ_TOKEN="$(get_token "$CLIENT_ID" "$CLIENT_SECRET" "$SCOPE_READ")"
[[ -z "$READ_TOKEN" ]] && { echo "❌ failed to obtain trace.readonly token"; exit 1; }
echo "trace.readonly token obtained"

INVESTIGATE_TOKEN="$(get_token "$CLIENT_ID" "$CLIENT_SECRET" "$SCOPE_INVESTIGATE")"
if [[ -z "$INVESTIGATE_TOKEN" ]]; then
  echo "trace.investigate token not available: the investigation checks will be skipped"
else
  echo "trace.investigate token obtained"
fi

READ_INVESTIGATE_TOKEN="$(get_token "$CLIENT_ID" "$CLIENT_SECRET" "$SCOPE_READ $SCOPE_INVESTIGATE")"
if [[ -z "$READ_INVESTIGATE_TOKEN" ]]; then
  echo "trace.readonly + trace.investigate token not available: the full-record identity checks will be skipped"
else
  echo "trace.readonly + trace.investigate token obtained"
fi

WRONG_TOKEN="$(get_token "$CLIENT_ID" "$CLIENT_SECRET" "$SCOPE_WRONG")"
if [[ -z "$WRONG_TOKEN" ]]; then
  echo "wrong-scope (log.write) token not available: wrong-scope checks will be skipped"
else
  echo "wrong-scope (log.write) token obtained"
fi

echo -e "\n2. Admin: register producer keys and chains\n"

PUB_PDP="$(py gen "$WORK/pdp.key")"
PUB_PEP="$(py gen "$WORK/pep.key")"
VALID_FROM="$(py one-day-ago)"

key_body() { # PRODUCER KID PUBLIC_X EVENT_KIND
  jq -n --arg p "$1" --arg k "$2" --arg x "$3" --arg ek "$4" --arg vf "$VALID_FROM" \
    '{producer_id: $p, kid: $k, public_key_jwk: {kty: "OKP", crv: "Ed25519", x: $x},
      authorized_event_kinds: [$ek], valid_from: $vf, valid_until: null}'
}
chain_body() { # PRODUCER INSTANCE CHAIN
  jq -n --arg p "$1" --arg i "$2" --arg c "$3" \
    '{producer_id: $p, producer_instance_id: $i, producer_chain_id: $c}'
}

KEY_PDP_BODY="$(key_body "$PRODUCER_PDP" "$KID_PDP" "$PUB_PDP" AUTHORIZATION_DECISION)"
KEY_PEP_BODY="$(key_body "$PRODUCER_PEP" "$KID_PEP" "$PUB_PEP" CAPABILITY_INVOKED)"

post_json "$API/admin/producer-keys" "$ADMIN_TOKEN" "$KEY_PDP_BODY"
expect_status "admin → register PDP producer key" 201
expect_jq "admin → registered key carries its authorized_event_kinds" '.authorized_event_kinds == ["AUTHORIZATION_DECISION"]'
post_json "$API/admin/producer-keys" "$ADMIN_TOKEN" "$KEY_PEP_BODY"
expect_status "admin → register PEP producer key" 201
post_json "$API/admin/producer-keys" "$ADMIN_TOKEN" "$KEY_PDP_BODY"
expect_status "admin → register same PDP key again" 409 "key_already_exists"

post_json "$API/admin/producer-keys" "$ADMIN_TOKEN" \
  "$(jq 'del(.authorized_event_kinds) | .kid = (.kid + "-no-scope")' <<<"$KEY_PDP_BODY")"
expect_status "admin → register a key without authorized_event_kinds" 400 "invalid_key"
post_json "$API/admin/producer-keys" "$ADMIN_TOKEN" \
  "$(jq '.authorized_event_kinds = ["NOT_A_KIND"] | .kid = (.kid + "-bad-kind")' <<<"$KEY_PDP_BODY")"
expect_status "admin → register a key with an unknown event kind" 400 "invalid_key"

post_json "$API/admin/producer-chains" "$ADMIN_TOKEN" "$(chain_body "$PRODUCER_PDP" "$INSTANCE_PDP" "$CHAIN_PDP")"
expect_status "admin → register PDP chain" 201
post_json "$API/admin/producer-chains" "$ADMIN_TOKEN" "$(chain_body "$PRODUCER_PEP" "$INSTANCE_PEP" "$CHAIN_PEP")"
expect_status "admin → register PEP chain" 201
post_json "$API/admin/producer-chains" "$ADMIN_TOKEN" "$(chain_body "$PRODUCER_PDP" "$INSTANCE_PDP" "$CHAIN_PDP")"
expect_status "admin → register same PDP chain again" 409 "chain_already_exists"

http GET "$API/admin/producer-keys" "$ADMIN_TOKEN" -G --data-urlencode "producer_id=${PRODUCER_PDP}"
expect_status "admin → list keys" 200
expect_jq "admin → listed keys contain the registered kid" ".keys | map(.kid) | index(\"${KID_PDP}\") != null"

http GET "$API/admin/producer-chains" "$ADMIN_TOKEN" -G --data-urlencode "producer_id=${PRODUCER_PDP}"
expect_status "admin → list chains" 200
expect_jq "admin → listed chains contain the registered chain" ".chains | map(.producer_chain_id) | index(\"${CHAIN_PDP}\") != null"
expect_jq "admin → admin-registered chain lists genesis_kind pre_registered_genesis" \
  ".chains | map(select(.producer_chain_id == \"${CHAIN_PDP}\")) | .[0].genesis_kind == \"pre_registered_genesis\""

echo -e "\n3. Write: submit records\n"

NOW="$(date +%s)"
RID_AUTH="$(py uuid)"
RID_INVOKE="$(py uuid)"

AUTH_JSON="$(build_authorization_decision "$RID_AUTH" 1 "$ZERO_HASH" "$NOW")"
post_json "$API" "$WRITE_TOKEN" "$AUTH_JSON"
expect_status "write → AUTHORIZATION_DECISION (producer seq 1)" 202
expect_jq "write → acceptance is not a replay" '.accepted == true and .idempotent_replay == false'
expect_jq "write → received_at is RFC 3339 UTC with milliseconds" \
  '.received_at | test("^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}[.][0-9]{3}Z$")'
RECEIPT_AUTH="$(jq -r '.receipt_sequence | tostring | select(test("^[0-9]{1,18}$"))' <<<"$HTTP_BODY")"
DIGEST_AUTH="$(jq -r '.content_digest | tostring | select(test("^sha256:[0-9a-f]{64}$"))' <<<"$HTTP_BODY")"
[[ -n "$RECEIPT_AUTH" ]] && echo "    receipt_sequence=${RECEIPT_AUTH}"

INVOKE_JSON="$(build_capability_invoked "$RID_INVOKE" 1 "$ZERO_HASH" "$NOW" "$RID_AUTH")"
post_json "$API" "$WRITE_TOKEN" "$INVOKE_JSON"
expect_status "write → CAPABILITY_INVOKED (second producer and chain, genesis)" 202
RECEIPT_INVOKE="$(jq -r '.receipt_sequence | tostring | select(test("^[0-9]{1,18}$"))' <<<"$HTTP_BODY")"
if [[ -n "$RECEIPT_AUTH" && -n "$RECEIPT_INVOKE" && "$RECEIPT_INVOKE" -gt "$RECEIPT_AUTH" ]]; then
  pass "write → second record received a later receipt_sequence (${RECEIPT_INVOKE} > ${RECEIPT_AUTH})"
else
  fail "write → second record receipt_sequence (${RECEIPT_INVOKE:-none}) not greater than first (${RECEIPT_AUTH:-none})"
fi

post_json "$API" "$WRITE_TOKEN" "$AUTH_JSON"
expect_status "write → replay of first record" 202
expect_jq "write → replay returns the original receipt with idempotent_replay=true" \
  ".idempotent_replay == true and .receipt_sequence == ${RECEIPT_AUTH:-0} and .content_digest == \"${DIGEST_AUTH}\""

RESIGNED_JSON="$(build_authorization_decision "$RID_AUTH" 1 "$ZERO_HASH" "$((NOW + 1))")"
post_json "$API" "$WRITE_TOKEN" "$RESIGNED_JSON"
expect_status "write → same identity re-signed with different content" 409 "record_conflict"

TAMPERED_JSON="$(build_authorization_decision "$(py uuid)" 2 "$DIGEST_AUTH" "$NOW" | py tamper-signature)"
post_json "$API" "$WRITE_TOKEN" "$TAMPERED_JSON"
expect_status "write → tampered signature" 400 "invalid_signature"

SCOPE_JSON="$(jq --arg p "$PRODUCER_PEP" --arg k "$KID_PEP" --arg i "$INSTANCE_PEP" --arg c "$CHAIN_PEP" \
  '.producer = $p | .kid = $k | .producer_chain.producer_id = $p
   | .producer_chain.producer_instance_id = $i | .producer_chain.producer_chain_id = $c' <<<"$AUTH_JSON" \
  | py sign "$WORK/pep.key")"
post_json "$API" "$WRITE_TOKEN" "$SCOPE_JSON"
expect_status "write → AUTHORIZATION_DECISION signed by a key scoped to CAPABILITY_INVOKED" 400 "unknown_producer_key"

CHAIN_PDP_R="e2e-chain-pdp-reserved-${RUN_ID}"
post_json "$API/admin/producer-chains" "$ADMIN_TOKEN" "$(chain_body "$PRODUCER_PDP" "$INSTANCE_PDP" "$CHAIN_PDP_R")"
expect_status "admin → register chain for Lock-derived member records" 201

reserved_record() { # SEQ PREV_HASH JQ_FILTER -> record signed with the filter applied, on its own chain and execution
  EXEC_ID="e2e-exec-reserved-${RUN_ID}" build_authorization_decision "$(py uuid)" "$1" "$2" "$NOW" "$CHAIN_PDP_R" \
    | jq -c "$3" | py sign "$WORK/pdp.key"
}

RESERVED_1="$(reserved_record 1 "$ZERO_HASH" '. + {evidence_domain_id: "other-domain"}')"
post_json "$API" "$WRITE_TOKEN" "$RESERVED_1"
expect_status "write → body carrying evidence_domain_id (ignored, flagged)" 202
expect_jq "write → evidence_domain_id listed as ignored" \
  '.reserved_member_flag == true and .reserved_members == ["evidence_domain_id"]'

RESERVED_2="$(reserved_record 2 "$(py digest <<<"$RESERVED_1")" '. + {cnf: {jwk: {kty: "OKP"}}}')"
post_json "$API" "$WRITE_TOKEN" "$RESERVED_2"
expect_status "write → body carrying cnf (ignored, flagged)" 202
expect_jq "write → cnf listed as ignored" '.reserved_members == ["cnf"]'
expect_jq "write → the reserved-member record continues its chain without a link failure" \
  '.coverage_gap_flag == false and .chain_link_failure_flag == false'

RESERVED_3="$(reserved_record 3 "$(py digest <<<"$RESERVED_2")" '.trace.trust_tier = "attested"')"
post_json "$API" "$WRITE_TOKEN" "$RESERVED_3"
expect_status "write → body carrying trace.trust_tier (ignored, flagged)" 202
expect_jq "write → trace.trust_tier listed as ignored" '.reserved_members == ["trace.trust_tier"]'

if [[ -n "$WRONG_TOKEN" ]]; then
  post_json "$API" "$WRONG_TOKEN" "$AUTH_JSON"
  expect_auth_denied "write → token without trace.write scope"
else
  skip "write with wrong-scope token"
fi

post_json "$API" "" "$AUTH_JSON"
if [[ "$HTTP_STATUS" == "401" ]]; then
  pass "(expected failure) write → no token (HTTP 401)"
else
  fail "UNEXPECTED write → no token (HTTP $HTTP_STATUS, expected 401)" "$HTTP_BODY"
fi

echo -e "\n4. Read: records and executions\n"

http GET "$API/records/${RID_AUTH}" "$READ_TOKEN" -G --data-urlencode "producer_id=${PRODUCER_PDP}"
expect_status "read → record by id and producer_id" 200
expect_jq "read → envelope matches what was accepted" \
  ".record_id == \"${RID_AUTH}\" and .content_digest == \"${DIGEST_AUTH}\" and .verification.signature_valid == true and .ingestion.receipt_sequence == ${RECEIPT_AUTH:-0}"
expect_jq "read → verification block pins the key and records admission" \
  '.verification.key_authorized == true and (.verification.key_thumbprint | test("^sha256:[0-9a-f]{64}$")) and .verification.key_id != null'
expect_jq "read → decision facts are returned unchanged inside the assertion" \
  '.assertion.trace.event.decision.resource_type == "Acme::Payment" and (.assertion.trace.event | has("capability_ids") | not)'
expect_jq "read → stable producer id and producer_version are returned unchanged" \
  ".assertion.producer == \"${PRODUCER_PDP}\" and .assertion.producer_version == \"1.4.2\""

http GET "$API/executions/${EXEC_ID}" "$READ_TOKEN" -G --data-urlencode "execution_authority=${EXEC_AUTHORITY}"
expect_status "read → execution" 200
expect_jq "read → execution holds both records ordered by receipt_sequence" \
  '(.records | length) == 2 and ([.records[].ingestion.receipt_sequence] == ([.records[].ingestion.receipt_sequence] | sort))'

http GET "$API/records/${RID_AUTH}" "$READ_TOKEN" -G --data-urlencode "producer_id=${PRODUCER_PDP}-unknown"
expect_status "read → record with unknown producer_id" 404 "record_not_found"

if [[ -n "$WRITE_TOKEN" ]]; then
  http GET "$API/records/${RID_AUTH}" "$WRITE_TOKEN" -G --data-urlencode "producer_id=${PRODUCER_PDP}"
  expect_auth_denied "read → record with trace.write token"
fi

if [[ -n "$OTHER_CLIENT_ID" && -n "$OTHER_CLIENT_SECRET" ]]; then
  OTHER_TOKEN="$(get_token "$OTHER_CLIENT_ID" "$OTHER_CLIENT_SECRET" "$SCOPE_READ")"
  if [[ -z "$OTHER_TOKEN" ]]; then
    skip "cross-domain read: no trace.readonly token for OTHER_CLIENT_ID"
  else
    http GET "$API/records/${RID_AUTH}" "$OTHER_TOKEN" -G --data-urlencode "producer_id=${PRODUCER_PDP}"
    expect_status "read → record through a client of another evidence domain" 404 "record_not_found"
  fi
else
  skip "cross-domain read (set OTHER_CLIENT_ID and OTHER_CLIENT_SECRET to enable)"
fi

echo -e "\n5. Chains: several chains per instance, chain_link, registration mode\n"

CHAIN_PDP_2="e2e-chain-pdp-2-${RUN_ID}"
CHAIN_PDP_NEW="e2e-chain-pdp-new-${RUN_ID}"

post_json "$API/admin/producer-chains" "$ADMIN_TOKEN" "$(chain_body "$PRODUCER_PDP" "$INSTANCE_PDP" "$CHAIN_PDP_2")"
expect_status "chains → register a second chain for the same producer instance" 201

NOW="$(date +%s)"

RID_C2_1="$(py uuid)"
C2_1_JSON="$(build_authorization_decision "$RID_C2_1" 1 "$ZERO_HASH" "$NOW" "$CHAIN_PDP_2")"
post_json "$API" "$WRITE_TOKEN" "$C2_1_JSON"
expect_status "chains → genesis on the second chain" 202
expect_jq "chains → second chain starts without a coverage gap" '.coverage_gap_flag == false'
RECEIPT_C2_1="$(jq -r '.receipt_sequence | tostring | select(test("^[0-9]{1,18}$"))' <<<"$HTTP_BODY")"
DIGEST_C2_1="$(py digest <<<"$C2_1_JSON")"

RID_C1_2="$(py uuid)"
C1_2_JSON="$(build_authorization_decision "$RID_C1_2" 2 "$DIGEST_AUTH" "$NOW")"
post_json "$API" "$WRITE_TOKEN" "$C1_2_JSON"
expect_status "chains → next record on the first chain, interleaved" 202
expect_jq "chains → first chain flags are independent of the second chain" \
  '.coverage_gap_flag == false and .chain_link_failure_flag == false and .equivocation_flag == false'
RECEIPT_C1_2="$(jq -r '.receipt_sequence | tostring | select(test("^[0-9]{1,18}$"))' <<<"$HTTP_BODY")"
if [[ -n "$RECEIPT_C2_1" && -n "$RECEIPT_C1_2" && "$RECEIPT_C1_2" -gt "$RECEIPT_C2_1" ]]; then
  pass "chains → receipt_sequence keeps increasing across chains (${RECEIPT_C1_2} > ${RECEIPT_C2_1})"
else
  fail "chains → receipt_sequence across chains (${RECEIPT_C1_2:-none} not greater than ${RECEIPT_C2_1:-none})"
fi

RID_C2_2="$(py uuid)"
C2_2_JSON="$(build_authorization_decision "$RID_C2_2" 2 "$DIGEST_C2_1" "$NOW" "$CHAIN_PDP_2")"
RID_C2_3="$(py uuid)"
C2_3_JSON="$(build_authorization_decision "$RID_C2_3" 3 "$(py digest <<<"$C2_2_JSON")" "$NOW" "$CHAIN_PDP_2")"
post_json "$API" "$WRITE_TOKEN" "$C2_3_JSON"
expect_status "chains → second chain position 3 before position 2" 202
expect_jq "chains → the gap is flagged on the second chain" '.coverage_gap_flag == true'

post_json "$API" "$WRITE_TOKEN" "$C2_2_JSON"
expect_status "chains → second chain position 2 arrives late" 202
expect_jq "chains → late predecessor is not a gap" '.coverage_gap_flag == false and .chain_link_failure_flag == false'

http GET "$API/records/${RID_C2_3}" "$READ_TOKEN" -G --data-urlencode "producer_id=${PRODUCER_PDP}"
expect_status "chains → read the record that had the gap" 200
expect_jq "chains → the gap flag clears once the predecessor is stored" '.ingestion.coverage_gap_flag == false'

http GET "$API/records/${RID_C1_2}" "$READ_TOKEN" -G --data-urlencode "producer_id=${PRODUCER_PDP}"
expect_jq "chains → first chain record is untouched by the second chain" \
  '.ingestion.coverage_gap_flag == false and .ingestion.chain_link_failure_flag == false'

CHAIN_PDP_LINK="e2e-chain-pdp-link-${RUN_ID}"
CHAIN_LINK='{"opaque":[1,{"x":null}],"kind":"e2e-arbitrary","nested":{"a":true}}'

RID_LINK_BAD="$(py uuid)"
post_json "$API" "$WRITE_TOKEN" \
  "$(build_authorization_decision "$RID_LINK_BAD" 3 "$(py digest <<<"$C1_2_JSON")" "$NOW" "$CHAIN_PDP" "$CHAIN_LINK")"
expect_status "chains → chain_link on a non-genesis record (sequence 3)" 400 "invalid_genesis"
expect_jq "chains → the reason is chain_link_on_non_genesis when the server exposes reasons" \
  '(.reason // "") as $r | $r == "" or $r == "chain_link_on_non_genesis"'
http GET "$API/records/${RID_LINK_BAD}" "$READ_TOKEN" -G --data-urlencode "producer_id=${PRODUCER_PDP}"
expect_status "chains → the rejected chain_link record is not stored" 404 "record_not_found"

post_json "$API/admin/producer-chains" "$ADMIN_TOKEN" "$(chain_body "$PRODUCER_PDP" "$INSTANCE_PDP" "$CHAIN_PDP_LINK")"
expect_status "chains → register a chain that starts by linking to an earlier chain" 201

RID_LINK="$(py uuid)"
LINK_JSON="$(build_authorization_decision "$RID_LINK" 1 "$ZERO_HASH" "$NOW" "$CHAIN_PDP_LINK" "$CHAIN_LINK")"
post_json "$API" "$WRITE_TOKEN" "$LINK_JSON"
expect_status "chains → genesis carrying producer_chain.chain_link" 202
http GET "$API/records/${RID_LINK}" "$READ_TOKEN" -G --data-urlencode "producer_id=${PRODUCER_PDP}"
expect_jq "chains → producer_chain.chain_link is returned unchanged and not interpreted" \
  ".assertion.producer_chain.chain_link == ${CHAIN_LINK}"

RID_C1_3="$(py uuid)"
C1_3_JSON="$(build_authorization_decision "$RID_C1_3" 3 "$(py digest <<<"$C1_2_JSON")" "$NOW")"
post_json "$API" "$WRITE_TOKEN" "$C1_3_JSON"
expect_status "chains → first chain continues at position 3 after the rejected chain_link record" 202

echo "    chainRegistrationMode under test: ${CHAIN_REGISTRATION_MODE}"
UNREGISTERED_GENESIS="$(build_authorization_decision "$(py uuid)" 1 "$ZERO_HASH" "$NOW" "$CHAIN_PDP_NEW")"
case "$CHAIN_REGISTRATION_MODE" in
  PRE_REGISTERED)
    post_json "$API" "$WRITE_TOKEN" "$UNREGISTERED_GENESIS"
    expect_status "chains → genesis on an unregistered chain" 400 "chain_not_registered"
    ;;
  FIRST_OBSERVED)
    post_json "$API" "$WRITE_TOKEN" "$UNREGISTERED_GENESIS"
    expect_status "chains → genesis on an unregistered chain opens it" 202
    http GET "$API/admin/producer-chains" "$ADMIN_TOKEN" -G --data-urlencode "producer_id=${PRODUCER_PDP}"
    expect_jq "chains → the chain lists genesis_kind first_observed_genesis" \
      ".chains | map(select(.producer_chain_id == \"${CHAIN_PDP_NEW}\")) | .[0].genesis_kind == \"first_observed_genesis\""
    expect_jq "chains → registered_by is the submitting client" \
      ".chains | map(select(.producer_chain_id == \"${CHAIN_PDP_NEW}\")) | .[0].registered_by == \"${CLIENT_ID}\""
    CHAIN_PDP_NEW_2="${CHAIN_PDP_NEW}-b"
    post_json "$API" "$WRITE_TOKEN" \
      "$(build_authorization_decision "$(py uuid)" 2 "$DIGEST_AUTH" "$NOW" "$CHAIN_PDP_NEW_2")"
    expect_status "chains → non-genesis record on another unregistered chain" 400 "chain_not_registered"
    ;;
  *)
    skip "unregistered-chain checks: unknown CHAIN_REGISTRATION_MODE '${CHAIN_REGISTRATION_MODE}'"
    ;;
esac

echo -e "\n6. Bulk: one producer per batch, per-record results, 207\n"

BULK_URL="$API/bulk"
LAST_C1_DIGEST="$(py digest <<<"$C1_3_JSON")"
LAST_C2_DIGEST="$(py digest <<<"$C2_3_JSON")"

RID_B1="$(py uuid)"
RID_B2="$(py uuid)"
RID_B3="$(py uuid)"
B1_JSON="$(build_authorization_decision "$RID_B1" 4 "$LAST_C1_DIGEST" "$NOW")"
B2_BAD_JSON="$(build_authorization_decision "$RID_B2" 4 "$LAST_C2_DIGEST" "$NOW" "$CHAIN_PDP_2" | py tamper-signature)"
B3_JSON="$(build_authorization_decision "$RID_B3" 4 "$LAST_C2_DIGEST" "$NOW" "$CHAIN_PDP_2")"
BULK_BODY="$(jq -nc --argjson a "$B1_JSON" --argjson b "$B2_BAD_JSON" --argjson c "$B3_JSON" '[$a, $b, $c]')"

post_json "$BULK_URL" "$WRITE_TOKEN" "$BULK_BODY"
expect_status "bulk → batch with one invalid record is processed" 207
expect_jq "bulk → results keep request order and carry the index" '[.results[].index] == [0, 1, 2]'
expect_jq "bulk → valid records are accepted with their own receipts (two chains)" \
  '.results[0].accepted == true and .results[2].accepted == true and .results[0].receipt_sequence < .results[2].receipt_sequence'
expect_jq "bulk → the invalid record is rejected on its own merits" \
  '.results[1].accepted == false and .results[1].error.error == "invalid_signature"'
expect_jq "bulk → a rejected entry names the record when it can be read" \
  ".results[1].record_id == \"${RID_B2}\""

post_json "$BULK_URL" "$WRITE_TOKEN" "$BULK_BODY"
expect_status "bulk → resubmitting the whole batch" 207
expect_jq "bulk → committed records replay idempotently" \
  '.results[0].idempotent_replay == true and .results[2].idempotent_replay == true and .results[1].accepted == false'

MIXED_BODY="$(jq -nc --argjson a "$B1_JSON" --argjson b "$INVOKE_JSON" '[$a, $b]')"
post_json "$BULK_URL" "$WRITE_TOKEN" "$MIXED_BODY"
expect_status "bulk → batch mixing producers is rejected as a whole" 400 "invalid_request"

post_json "$BULK_URL" "$WRITE_TOKEN" "[]"
expect_status "bulk → empty array" 400 "invalid_request"

echo -e "\n7. Investigation: lookup by initiator and by resource key, links over single and bulk ingest\n"

if [[ -z "$INVESTIGATE_TOKEN" ]]; then
  skip "investigation checks (the client has no trace.investigate scope)"
else
  # One producer signs all five kinds here, so a bulk request can carry a whole execution.
  PRODUCER_INV="e2e-inv-${RUN_ID}"
  KID_INV="e2e-inv-${RUN_ID}-key-1"
  INSTANCE_INV="e2e-inv-instance-1"
  CHAIN_INV="e2e-chain-inv-${RUN_ID}"
  CHAIN_KEYS="e2e-chain-keys-${RUN_ID}"
  SESSION_ISSUER="https://auth.example.org"
  TOKEN_ISSUER="https://accounts.example.org"

  PUB_INV="$(py gen "$WORK/inv.key")"
  post_json "$API/admin/producer-keys" "$ADMIN_TOKEN" "$(jq -n --arg p "$PRODUCER_INV" --arg k "$KID_INV" --arg x "$PUB_INV" --arg vf "$VALID_FROM" \
    '{producer_id: $p, kid: $k, public_key_jwk: {kty: "OKP", crv: "Ed25519", x: $x},
      authorized_event_kinds: ["AUTHENTICATION_EVENT", "EXECUTION_STARTED", "AUTHORIZATION_DECISION", "CAPABILITY_INVOKED"],
      valid_from: $vf, valid_until: null}')"
  expect_status "investigation → register a producer key for the MVP+1 event kinds" 201
  post_json "$API/admin/producer-chains" "$ADMIN_TOKEN" "$(chain_body "$PRODUCER_INV" "$INSTANCE_INV" "$CHAIN_INV")"
  expect_status "investigation → register the producer chain" 201
  post_json "$API/admin/producer-chains" "$ADMIN_TOKEN" "$(chain_body "$PRODUCER_INV" "$INSTANCE_INV" "$CHAIN_KEYS")"
  expect_status "investigation → register the key-limit chain (section 8)" 201

  # build_inv KIND RECORD_ID CHAIN SEQ PREV_HASH JQ_FILTER -> signed JSON; the filter adds the members of the kind.
  # The filters below embed only identifiers made of letters, digits and hyphens.
  build_inv() {
    jq -n --arg kind "$1" --arg rid "$2" --arg chain "$3" --argjson seq "$4" --arg prev "$5" \
          --argjson signed "$(( $(date +%s) - 5 ))" --arg producer "$PRODUCER_INV" --arg kid "$KID_INV" \
          --arg instance "$INSTANCE_INV" --arg auth "$EXEC_AUTHORITY" '{
      producer: $producer, kid: $kid, record_id: $rid,
      trace: { eat_profile: "tag:jans.io,2026:trace-v1", event_kind: $kind, signed_at: $signed, subject: {}, event: {} },
      producer_chain: { producer_id: $producer, producer_instance_id: $instance, producer_chain_id: $chain,
                        sequence_number: $seq, prev_record_hash: $prev },
      parent_record_ids: []
    } | '"$6" | py sign "$WORK/inv.key"
  }

  # inv_execution PERSON RESOURCE_ID FIRST_SEQ PREV_HASH -> sets INV_RECORDS (JSON array of the four signed
  # records), INV_IDS (authentication, bootstrap, decision and invocation record ids) and INV_LAST_DIGEST,
  # signing the records at consecutive positions of CHAIN_INV.
  inv_execution() {
    local person="$1" resource="$2" seq="$3" prev="$4" run exec_id session ids=() json records=()
    run="$(py uuid)"
    exec_id="e2e-inv-exec-${run}"
    INV_EXEC_ID="$exec_id"
    session="e2e-inv-session-${run}"
    local sess_filter=".trace.session_id = \"${session}\" | .trace.session_issuer = \"${SESSION_ISSUER}\""
    local exec_filter=".trace.trace_execution_id = \"${exec_id}\" | .trace.execution_authority = \$auth | .trace.subject.workload_id = \$auth"
    local issued="e2e-iss-${run}" source="e2e-src-${run}"
    local id_auth id_boot id_dec id_inv
    id_auth="$(py uuid)"; id_boot="$(py uuid)"; id_dec="$(py uuid)"; id_inv="$(py uuid)"

    json="$(build_inv AUTHENTICATION_EVENT "$id_auth" "$CHAIN_INV" "$seq" "$prev" \
      "${sess_filter} | .trace.subject.human_principal = {issuer: \"${SESSION_ISSUER}\", sub: \"${person}\"}
       | .trace.event = {outcome: \"SUCCESS\", auth_method: \"password\"}")"
    records+=("$json"); prev="$(py digest <<<"$json")"; seq=$((seq + 1))

    json="$(build_inv EXECUTION_STARTED "$id_boot" "$CHAIN_INV" "$seq" "$prev" \
      "${exec_filter} | ${sess_filter} | .trace.subject.human_sponsor = {issuer: \"${SESSION_ISSUER}\", sub: \"${person}\"}
       | .trace.event.bootstrap = {source_token_fingerprint: \"${ZERO_HASH}\",
           source_token_ref: {issuer: \"${TOKEN_ISSUER}\", token_type: \"id_token\", jti: \"${source}\"},
           issued_token_ref: {issuer: \"${TOKEN_ISSUER}\", token_type: \"access_token\", jti: \"${issued}\"},
           initial_capability_constraints: {},
           exchange_context: {grant_type: \"urn:ietf:params:oauth:grant-type:token-exchange\",
                              requested_token_type: \"urn:ietf:params:oauth:token-type:id-jag\",
                              exchange_service_id: \"https://example.org/exchange\"}}
       | .parent_record_ids = [{producer_id: \$producer, record_id: \"${id_auth}\", relationship_type: \"authenticated_by\"}]")"
    records+=("$json"); prev="$(py digest <<<"$json")"; seq=$((seq + 1))

    json="$(build_inv AUTHORIZATION_DECISION "$id_dec" "$CHAIN_INV" "$seq" "$prev" \
      "${exec_filter} | .trace.event.decision = {action: \"Acme::Action::\\\"Pay\\\"\", resource_type: \"Acme::Payment\", outcome: \"ALLOW\"}
       | .trace.policy = {policy_store_id: \"https://example.org/policy-stores/payments\", policy_store_version: \"1.0.0\",
                          policy_language: \"cedar\", policy_language_version: \"4.4.0\", bundle_hash: \"${ZERO_HASH}\"}
       | .trace.runtime = {pdp_id: \"e2e-inv-pdp\"}")"
    records+=("$json"); prev="$(py digest <<<"$json")"; seq=$((seq + 1))

    json="$(build_inv CAPABILITY_INVOKED "$id_inv" "$CHAIN_INV" "$seq" "$prev" \
      "${exec_filter} | .trace.event.invocation = {action: \"Acme::Action::\\\"Pay\\\"\", resource_type: \"Acme::Payment\", outcome: \"SUCCESS\"}
       | .trace.event.enforcement_point_id = \"e2e-inv-gateway\"
       | .trace.event.target = {resource_type: \"Acme::Payment\", resource_id: \"${resource}\"}
       | .trace.event.tokens = [{issuer: \"${TOKEN_ISSUER}\", token_type: \"access_token\", jti: \"${issued}\"}]
       | .parent_record_ids = [{producer_id: \$producer, record_id: \"${id_dec}\", relationship_type: \"authorized\"}]")"
    records+=("$json"); INV_LAST_DIGEST="$(py digest <<<"$json")"

    INV_IDS=("$id_auth" "$id_boot" "$id_dec" "$id_inv")
    INV_RECORDS="$(printf '%s\n' "${records[@]}" | jq -sc '.')"
  }

  INV_RESOURCE="e2e-res-${RUN_ID}"
  INV_PERSON_1="e2e-person-1-${RUN_ID}"
  INV_PERSON_2="e2e-person-2-${RUN_ID}"

  inv_execution "$INV_PERSON_1" "$INV_RESOURCE" 1 "$ZERO_HASH"
  IDS_1=("${INV_IDS[@]}")
  EXEC_ID_1="$INV_EXEC_ID"
  for i in 0 1 2 3; do
    post_json "$API" "$WRITE_TOKEN" "$(jq -c ".[$i]" <<<"$INV_RECORDS")"
    expect_status "investigation → execution 1, record $((i + 1)) of 4 submitted singly" 202
  done

  inv_execution "$INV_PERSON_2" "$INV_RESOURCE" 5 "$INV_LAST_DIGEST"
  IDS_2=("${INV_IDS[@]}")
  post_json "$API/bulk" "$WRITE_TOKEN" "$INV_RECORDS"
  expect_status "investigation → execution 2 submitted as one bulk request" 207
  expect_jq "investigation → all four bulk records accepted" '[.results[].accepted] == [true, true, true, true]'

  WINDOW=(--data-urlencode "from=$(py time-offset -600)" --data-urlencode "to=$(py time-offset 600)" --data-urlencode "count=1000")

  http GET "$API/invocations" "$INVESTIGATE_TOKEN" -G --data-urlencode "resource_type=Acme::Payment" \
    --data-urlencode "resource_id=${INV_RESOURCE}" "${WINDOW[@]}"
  expect_status "investigation → invocations of the resource" 200
  expect_jq "investigation → both executions are on the page" '.items | length == 2'
  expect_jq "investigation → decision, bootstrap and authentication links are resolved for single and bulk ingest" \
    '[.items[] | .decision.status, .bootstrap.status, .authentication.status] | all(. == "resolved")'
  expect_jq "investigation → no findings" '[.items[].findings | length] == [0, 0]'
  expect_jq "investigation → the links name the records of each execution" \
    "[.items[] | [.decision.record.record_id, .bootstrap.record.record_id, .authentication.record.record_id, .invocation_record.record_id]] | sort
       == ([[\"${IDS_1[2]}\", \"${IDS_1[1]}\", \"${IDS_1[0]}\", \"${IDS_1[3]}\"], [\"${IDS_2[2]}\", \"${IDS_2[1]}\", \"${IDS_2[0]}\", \"${IDS_2[3]}\"]] | sort)"
  expect_jq "investigation → the initiator of each invocation is the person who started its execution" \
    "[.items[].initiator.sub] | sort == ([\"${INV_PERSON_1}\", \"${INV_PERSON_2}\"] | sort)"

  http GET "$API/executions" "$INVESTIGATE_TOKEN" -G --data-urlencode "person_issuer=${SESSION_ISSUER}" \
    --data-urlencode "person_sub=${INV_PERSON_2}" "${WINDOW[@]}"
  expect_status "investigation → executions of one person" 200
  expect_jq "investigation → exactly the bulk-ingested execution, authentication resolved" \
    ".items | length == 1 and .[0].bootstrap_record.record_id == \"${IDS_2[1]}\" and .[0].authentication.status == \"resolved\""

  http GET "$API/executions" "$INVESTIGATE_TOKEN" -G --data-urlencode "person_issuer=${SESSION_ISSUER}" \
    --data-urlencode "person_sub=e2e-nobody-${RUN_ID}" "${WINDOW[@]}"
  expect_jq "investigation → an unknown person gives an empty page" '.items == []'
  http GET "$API/invocations" "$INVESTIGATE_TOKEN" -G --data-urlencode "resource_type=Acme::Payment" \
    --data-urlencode "resource_id=e2e-nothing-${RUN_ID}" "${WINDOW[@]}"
  expect_jq "investigation → an unknown resource gives an empty page" '.items == []'

  http GET "$API/invocations" "$READ_TOKEN" -G --data-urlencode "resource_type=Acme::Payment" \
    --data-urlencode "resource_id=${INV_RESOURCE}" "${WINDOW[@]}"
  expect_auth_denied "investigation → invocations with a trace.readonly token"

  http GET "$API/records/${IDS_1[0]}" "$READ_TOKEN" -G --data-urlencode "producer_id=${PRODUCER_INV}"
  expect_status "identity → trace.readonly token reads the authentication record" 200
  if [[ "$EXPECT_RESTRICTED_IDENTITY" == "0" ]]; then
    skip "restricted-by-default checks (EXPECT_RESTRICTED_IDENTITY=${EXPECT_RESTRICTED_IDENTITY}: the stand is configured with restrictHumanIdentityForReadonly=false)"
  else
    expect_jq "identity → trace.readonly-only token gets a restricted record without assertion and assertion_raw" \
      '.restricted == true and (has("assertion") | not) and (has("assertion_raw") | not)
       and .verification.signature_valid == true and (.ingestion.receipt_sequence != null)'
    expect_jq "identity → the person is masked: same issuer, sub_masked true, sub is a SHA-256 pseudonym, not the person" \
      ".human_principal.issuer == \"${SESSION_ISSUER}\" and .human_principal.sub_masked == true
       and (.human_principal.sub | test(\"^[0-9a-f]{64}\$\")) and .human_principal.sub != \"${INV_PERSON_1}\""
    expect_jq "identity → the person's sub appears nowhere in the restricted response" \
      "tostring | contains(\"${INV_PERSON_1}\") | not"

    http GET "$API/executions/${EXEC_ID_1}" "$READ_TOKEN" -G --data-urlencode "execution_authority=${EXEC_AUTHORITY}"
    expect_status "identity → trace.readonly token reads the execution with the bootstrap record" 200
    expect_jq "identity → the bootstrap record is restricted and names the sponsor masked, the others are unchanged" \
      "(.records | length) == 3
       and ([.records[] | select(.record_id == \"${IDS_1[1]}\")] | length == 1
            and .[0].restricted == true and (.[0] | has(\"assertion_raw\") | not)
            and .[0].human_sponsor.sub_masked == true and .[0].human_sponsor.sub != \"${INV_PERSON_1}\")
       and ([.records[] | select(.record_id != \"${IDS_1[1]}\") | has(\"restricted\")] | any | not)
       and (tostring | contains(\"${INV_PERSON_1}\") | not)"
  fi

  if [[ -z "$READ_INVESTIGATE_TOKEN" ]]; then
    skip "identity checks with a trace.readonly + trace.investigate token (the client has no trace.investigate scope)"
  else
    http GET "$API/records/${IDS_1[0]}" "$READ_INVESTIGATE_TOKEN" -G --data-urlencode "producer_id=${PRODUCER_INV}"
    expect_status "identity → token with trace.readonly and trace.investigate reads the authentication record" 200
    expect_jq "identity → the record is full: assertion text and the person's sub, no restricted marker" \
      "((.restricted // false) | not) and (has(\"human_principal\") | not)
       and .assertion.trace.subject.human_principal.sub == \"${INV_PERSON_1}\"
       and (.assertion_raw | contains(\"${INV_PERSON_1}\"))"
    http GET "$API/executions/${EXEC_ID_1}" "$READ_INVESTIGATE_TOKEN" -G --data-urlencode "execution_authority=${EXEC_AUTHORITY}"
    expect_status "identity → token with trace.readonly and trace.investigate reads the execution" 200
    expect_jq "identity → every record of the execution is full, the sponsor is named in the bootstrap assertion" \
      "([.records[] | ((.restricted // false) | not) and (.assertion_raw != null)] | all)
       and ([.records[] | select(.record_id == \"${IDS_1[1]}\")][0].assertion.trace.subject.human_sponsor.sub == \"${INV_PERSON_1}\")"
  fi

  echo -e "\n8. Key limit: 64 distinct token keys per record are accepted, 65 are rejected (LOCK-33, LOCK-T18)\n"

  KEY_EXEC="e2e-keys-exec-${RUN_ID}"
  KEY_SEQ=1
  KEY_PREV="$ZERO_HASH"

  # tokens_record SEQ PREV RECORD_ID ENTRIES DISTINCT -> invocation whose tokens[] has ENTRIES entries over DISTINCT tokens
  tokens_record() {
    build_inv CAPABILITY_INVOKED "$3" "$CHAIN_KEYS" "$1" "$2" \
      ".trace.trace_execution_id = \"${KEY_EXEC}\" | .trace.execution_authority = \$auth | .trace.subject.workload_id = \$auth
       | .trace.event.invocation = {action: \"Acme::Action::\\\"Pay\\\"\", resource_type: \"Acme::Payment\", outcome: \"SUCCESS\"}
       | .trace.event.enforcement_point_id = \"e2e-inv-gateway\"
       | .trace.event.target = {resource_type: \"Acme::Payment\", resource_id: \"e2e-keys-res-${RUN_ID}-$3\"}
       | .trace.event.tokens = [range(0; $4) | {issuer: \"${TOKEN_ISSUER}\", token_type: \"access_token\",
                                                 jti: (\"e2e-tok-${RUN_ID}-$3-\" + (. % $5 | tostring))}]"
  }

  # A rejected record takes no chain position, so the next record reuses its sequence number.
  RID_K64="$(py uuid)"
  K64_JSON="$(tokens_record "$KEY_SEQ" "$KEY_PREV" "$RID_K64" 64 64)"
  post_json "$API" "$WRITE_TOKEN" "$K64_JSON"
  expect_status "key limit → record with 64 distinct token references" 202
  KEY_SEQ=$((KEY_SEQ + 1)); KEY_PREV="$(py digest <<<"$K64_JSON")"

  http GET "$API/invocations" "$INVESTIGATE_TOKEN" -G --data-urlencode "resource_type=Acme::Payment" \
    --data-urlencode "resource_id=e2e-keys-res-${RUN_ID}-${RID_K64}" "${WINDOW[@]}"
  expect_jq "key limit → the 64-token record is found through its resource key" \
    ".items | length == 1 and .[0].invocation_record.record_id == \"${RID_K64}\""

  RID_K65="$(py uuid)"
  post_json "$API" "$WRITE_TOKEN" "$(tokens_record "$KEY_SEQ" "$KEY_PREV" "$RID_K65" 65 65)"
  expect_status "key limit → record with 65 distinct token references" 400 "invalid_assertion"
  expect_jq "key limit → the reason is max_token_keys_exceeded when the server exposes reasons" \
    '(.reason // "") as $r | $r == "" or $r == "max_token_keys_exceeded"'
  http GET "$API/records/${RID_K65}" "$READ_TOKEN" -G --data-urlencode "producer_id=${PRODUCER_INV}"
  expect_status "key limit → the rejected record is not stored" 404 "record_not_found"

  K65D_JSON="$(tokens_record "$KEY_SEQ" "$KEY_PREV" "$(py uuid)" 65 64)"
  post_json "$API" "$WRITE_TOKEN" "$K65D_JSON"
  expect_status "key limit → 65 entries over 64 distinct tokens count once each" 202
  KEY_SEQ=$((KEY_SEQ + 1)); KEY_PREV="$(py digest <<<"$K65D_JSON")"

  RID_B1="$(py uuid)"; RID_B2="$(py uuid)"; RID_B3="$(py uuid)"
  BK1_JSON="$(tokens_record "$KEY_SEQ" "$KEY_PREV" "$RID_B1" 3 3)"
  BK2_JSON="$(tokens_record "$((KEY_SEQ + 1))" "$(py digest <<<"$BK1_JSON")" "$RID_B2" 65 65)"
  BK3_JSON="$(tokens_record "$((KEY_SEQ + 2))" "$(py digest <<<"$BK2_JSON")" "$RID_B3" 3 3)"
  post_json "$API/bulk" "$WRITE_TOKEN" "$(jq -nc --argjson a "$BK1_JSON" --argjson b "$BK2_JSON" --argjson c "$BK3_JSON" '[$a, $b, $c]')"
  expect_status "key limit → bulk with the middle record over the limit" 207
  expect_jq "key limit → only the middle record is rejected" \
    '[.results[].accepted] == [true, false, true] and .results[1].error.error == "invalid_assertion"'
  expect_jq "key limit → the rejected entry names the record and the reason when the server exposes reasons" \
    ".results[1].record_id == \"${RID_B2}\" and ((.results[1].error.reason // \"\") as \$r | \$r == \"\" or \$r == \"max_token_keys_exceeded\")"
  http GET "$API/records/${RID_B1}" "$READ_TOKEN" -G --data-urlencode "producer_id=${PRODUCER_INV}"
  expect_status "key limit → the record before the rejected one is stored" 200
  http GET "$API/records/${RID_B3}" "$READ_TOKEN" -G --data-urlencode "producer_id=${PRODUCER_INV}"
  expect_status "key limit → the record after the rejected one is stored" 200
fi

echo -e "\n9. Admin: revoke key, then submit with it\n"

post_json "$API/admin/producer-keys/revoke" "$ADMIN_TOKEN" \
  "$(jq -n --arg p "$PRODUCER_PEP" --arg k "$KID_PEP" '{producer_id: $p, kid: $k}')"
expect_status "admin → revoke PEP key" 200
expect_jq "admin → revoked key carries revoked_at" '.revoked_at != null'

sleep 1
REVOKED_JSON="$(build_capability_invoked "$(py uuid)" 2 "$ZERO_HASH" "$(date +%s)" "$RID_AUTH")"
post_json "$API" "$WRITE_TOKEN" "$REVOKED_JSON"
expect_status "write → record signed with the revoked key" 400 "key_not_valid"

echo
echo "Passed: ${PASS}   Failed: ${FAIL}   Skipped: ${SKIP}"
if [[ "$FAIL" -gt 0 ]]; then
  echo -e "\n┌──────────────────────────────┐"
  echo      "│         TESTS FAILED         │"
  echo      "└──────────────────────────────┘"
  exit 1
fi
echo -e "\n┌──────────────────────────────┐"
echo      "│         TESTS PASSED         │"
echo      "└──────────────────────────────┘"
