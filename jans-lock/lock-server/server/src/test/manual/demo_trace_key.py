"""Run over SSH on a Jans VM. Only the public key and encrypted settings leave the VM."""

import base64
import glob
import json
import os
from pathlib import Path
import pwd
import secrets
import shutil
import subprocess
import sys
import uuid


def encode(value, decrypt=False):
    command = [sys.executable, "/opt/jans/bin/encode.py"]
    if decrypt:
        command.append("-D")
    return subprocess.check_output(command + ["-"], input=value + "\n", text=True).strip()


def main():
    os.umask(0o077)
    data = json.load(sys.stdin)
    directory = Path("/opt/jans/jetty/jans-auth/trace")
    store = directory / "auth.bcfks"
    state = directory / "trace-chain-state.json"
    receipt = directory / "demo-setup.json"
    producer = data["producer"]
    existing = data["existing"]
    if existing:
        if existing["traceSigningKey"] != str(store):
            sys.exit("Existing TRACE key uses another location. Leaving it unchanged.")
        metadata = {k: existing[k] for k in ("traceSigningKeyAlias", "traceSigningKeyPassword")}
    elif directory.exists():
        # Resume registration after a failed HTTP request without generating another key.
        metadata = json.loads(subprocess.check_output(["runuser", "-u", "jetty", "--", "cat", str(receipt)]))
        if metadata["producer"] != producer:
            sys.exit("The existing TRACE directory belongs to another producer.")
    else:
        metadata = dict(producer=producer, traceSigningKeyAlias="auth-" + secrets.token_hex(8),
                        traceSigningKeyPassword=encode(secrets.token_urlsafe(32)))

    password = encode(metadata["traceSigningKeyPassword"], decrypt=True)
    encrypted_client = encode(data["secret"])
    # Drop privileges before accessing Jetty files or loading the BC provider.
    user = pwd.getpwnam("jetty")
    os.initgroups(user.pw_name, user.pw_gid)
    os.setgid(user.pw_gid)
    os.setuid(user.pw_uid)
    os.chdir(directory.parent)
    keytool = shutil.which("keytool") or sorted(glob.glob("/opt/amazon-*/bin/keytool"))[-1]
    providers = glob.glob("/opt/jetty-*/temp/*jans-auth_war*/webapp/WEB-INF/lib/bcprov*.jar")
    if not providers:
        sys.exit("No BC provider found in the deployed Jans Auth application.")
    command = [keytool, "-providerclass", "org.bouncycastle.jce.provider.BouncyCastleProvider",
               "-providerpath", max(providers, key=os.path.getmtime), "-storetype", "BCFKS",
               "-keystore", str(store), "-alias", metadata["traceSigningKeyAlias"],
               "-storepass:env", "KSPASS"]

    def key(*args):
        return subprocess.check_output(command + list(args), env=dict(os.environ, KSPASS=password))

    if not existing and not directory.exists():
        directory.mkdir(mode=0o700)
        key("-genkeypair", "-keyalg", "Ed25519", "-dname", "CN=Jans Auth TRACE",
            "-validity", "365", "-keypass:env", "KSPASS")
        with state.open("x") as output:
            json.dump(dict(node_id=producer, producer_chain_id=str(uuid.uuid4()),
                           next_sequence=1, prev_record_hash="sha256:" + "0" * 64), output)
        with receipt.open("x") as output:
            json.dump(metadata, output)
    for path in (directory, store, state):
        if path.is_symlink() or path.stat().st_mode & 0o077:
            sys.exit("Expected private TRACE files and directory without symlinks.")
    chain = json.loads(state.read_text())
    if chain["node_id"] != producer or chain["next_sequence"] < 1:
        sys.exit("Unexpected TRACE chain state. Leaving it unchanged.")
    pem = subprocess.check_output(["openssl", "x509", "-inform", "der", "-noout", "-pubkey"],
                                  input=key("-exportcert"))
    public = subprocess.check_output(["openssl", "pkey", "-pubin", "-outform", "der"], input=pem)
    if len(public) != 44 or public[:12] != bytes.fromhex("302a300506032b6570032100"):
        sys.exit("Expected an Ed25519 public key.")
    print(json.dumps(dict(traceSigningKey=str(store), traceSigningKeyAlias=metadata["traceSigningKeyAlias"],
                          traceSigningKeyPassword=metadata["traceSigningKeyPassword"],
                          traceClientPassword=encrypted_client, chain=chain["producer_chain_id"],
                          sequence=chain["next_sequence"],
                          x=base64.urlsafe_b64encode(public[-32:]).decode().rstrip("="))))


if __name__ == "__main__":
    main()
