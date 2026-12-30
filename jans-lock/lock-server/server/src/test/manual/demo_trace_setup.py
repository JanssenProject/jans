"""Provision TRACE for one Jans Auth test VM with an existing Lock client binding."""

import datetime
import json
import os
from pathlib import Path
import shlex
import subprocess
import sys
from urllib.parse import urlencode


def check(ok, message):
    if not ok:
        sys.exit(message)


def setup(host, target, settings, lock, config, api, grant, prefix, bearer):
    client, secret, context = sys.stdin.read().split("\0")
    path = prefix + "/config"
    existing = settings.get("traceProducerId")
    producer = existing or "jans-auth-" + host.split("//")[1].split(".")[0]
    flags = settings.get("featureFlags") or []
    enabled = "trace_emission" in flags
    discovery = host + "/.well-known/govops-trace-configuration"
    expected = dict(traceProducerId=producer, traceChainGenesis="pre_registered",
                    traceClientId=client, traceLockDiscoveryUrl=discovery)
    keys = ("traceSigningKey", "traceSigningKeyAlias", "traceSigningKeyPassword", "traceClientPassword")
    if existing:
        check(enabled and all(settings.get(k) == v for k, v in expected.items())
              and all(settings.get(k) for k in keys), "Existing Auth TRACE settings conflict. Nothing changed.")
    else:
        check(not enabled and not any(settings.get(k) for k in keys + ("traceClientId", "traceLockDiscoveryUrl")),
              "Partial Auth TRACE settings found. Review them before setup.")
    allowed = next((b["allowedProducerIds"] for b in lock.get("clientDomainBindings", [])
                    if b["clientId"] == client), [])
    check("*" in allowed or {producer, "demo-bootstrap", "cedarling-gw-1", "demo-gateway-1"} <= set(allowed),
          "Bind the TRACE client to a Lock domain and allow the Auth and demo producers first.")
    endpoint = context + "/api/v1/audit/trace"
    check(api("/.well-known/govops-trace-configuration")["audit"]["trace_endpoint"] == host + endpoint,
          "Lock discovery does not match the selected server.")
    admin = "Bearer " + grant(client, secret, grant_type="client_credentials",
                              scope="https://jans.io/oauth/lock/trace.admin")["access_token"]
    grant(client, secret, grant_type="client_credentials", scope="https://jans.io/oauth/lock/trace.write")
    if not existing:
        writer = "Bearer " + grant(config["test.client.id"], config["test.client.secret"],
                                   grant_type="client_credentials",
                                   scope="https://jans.io/oauth/config/write-all")["access_token"]

    def registered(kind):
        return api(endpoint + "/admin/producer-" + kind + "?" + urlencode(dict(producer_id=producer)), admin)[kind]

    registered_keys, chains = registered("keys"), registered("chains")
    check(target and not target.startswith("-"), "Set LOCK_SSH_HOST to the test VM SSH destination.")
    command = ["ssh", "-o", "BatchMode=yes", "-o", "StrictHostKeyChecking=yes", "-o", "ConnectTimeout=10"]
    if os.getenv("LOCK_SSH_CONFIG"):
        command.extend(["-F", os.environ["LOCK_SSH_CONFIG"]])
    script = Path(__file__).with_name("demo_trace_key.py").read_text()
    command.extend([target, "python3 -c " + shlex.quote(script)])
    current = {k: settings[k] for k in keys[:3]} if existing else {}
    result = subprocess.run(command, input=json.dumps(dict(producer=producer, secret=secret, existing=current)),
                            text=True, stdout=subprocess.PIPE, timeout=90)
    check(result.returncode == 0, "SSH key setup failed. Check root access and the Jans VM installation.")
    material = json.loads(result.stdout)
    chain, sequence, x = (material.pop(k) for k in ("chain", "sequence", "x"))
    expected.update(material)
    check(not existing or all(settings[k] == expected[k] for k in keys),
          "Configured Auth credentials differ from the selected profile.")
    kid = material["traceSigningKeyAlias"]
    jwk = dict(kty="OKP", crv="Ed25519", x=x)
    now = datetime.datetime.now(datetime.timezone.utc)
    key = next((k for k in registered_keys if k["kid"] == kid), None)
    entry = next((c for c in chains if c["producer_chain_id"] == chain), None)
    if key:
        check(key["public_key_jwk"] == jwk and not key.get("revoked_at")
              and "AUTHENTICATION_EVENT" in key["authorized_event_kinds"]
              and datetime.datetime.fromisoformat(key["valid_from"].replace("Z", "+00:00")) <= now
              and (not key.get("valid_until") or
                   datetime.datetime.fromisoformat(key["valid_until"].replace("Z", "+00:00")) > now),
              "Lock key is mismatched, expired, revoked or unauthorized.")
    if entry:
        check(entry["producer_instance_id"] == producer and entry["genesis_kind"] == "pre_registered_genesis",
              "Conflicting Lock chain registration.")
    if existing:
        check(key and entry, "Existing Auth key or chain missing from Lock. Review registrations.")
        print("Verified existing Auth TRACE settings, key and chain. No changes.")
        return
    check(sequence == 1, "Refusing to provision a chain that already contains events.")
    if not key:
        api(endpoint + "/admin/producer-keys", admin, payload=dict(
            producer_id=producer, kid=kid, public_key_jwk=jwk, authorized_event_kinds=["AUTHENTICATION_EVENT"],
            valid_from=(now - datetime.timedelta(minutes=5)).strftime("%Y-%m-%dT%H:%M:%SZ"), valid_until=None))
    if not entry:
        api(endpoint + "/admin/producer-chains", admin, payload=dict(
            producer_id=producer, producer_instance_id=producer, producer_chain_id=chain))
    check(any(k["kid"] == kid and k["public_key_jwk"] == jwk for k in registered("keys"))
          and any(c["producer_chain_id"] == chain for c in registered("chains")), "Registration verification failed.")
    latest = api(path, bearer)
    check(all(latest.get(k) == settings.get(k) for k in (*expected, "traceAuthMethodMapping", "featureFlags")),
          "Auth TRACE settings changed during setup. Rerun setup.")
    mapping = dict(settings.get("traceAuthMethodMapping") or {})
    mapping.setdefault("basic", "password")
    expected["traceAuthMethodMapping"] = mapping
    patch = [dict(op="add", path="/" + k, value=v) for k, v in expected.items()]
    patch.append(dict(op="add", path="/featureFlags/-" if flags else "/featureFlags",
                      value="trace_emission" if flags else ["trace_emission"]))
    api(path, writer, payload=patch, method="PATCH")
    saved = api(path, bearer)
    check(all(saved.get(k) == v for k, v in expected.items()) and saved.get("featureFlags") == flags + ["trace_emission"],
          "Auth configuration readback failed. Review server settings.")
    print("Registered the Auth key and chain and enabled TRACE. Allow Auth to reload before --live-auth.")
