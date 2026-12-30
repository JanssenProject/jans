#!/usr/bin/env bash
# Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
# Copyright (c) 2026, Janssen Project
#
# Agent-side helper for an Azure confidential VM (AMD SEV-SNP with vTPM). It:
#   1. creates (once) a non-exportable P-256 signing key K in the vTPM,
#   2. asks jans-auth-server for a challenge bound to K,
#   3. reads the HCL report (SNP report + HCL runtime data) from the vTPM NV index,
#   4. certifies K with the vTPM attestation key (TPM2_Certify, qualifyingData = nonce),
#   5. submits the evidence to /attestation and prints the verdict.
#
# Requirements: tpm2-tools >= 5.8 (tpm2_certify -q), curl, python3, root (vTPM access).
# The NV index, the AK handle and the HCL report layout below follow Microsoft's documentation for Azure
# confidential VMs. Verify them against your VM; capture the exchange as a vector for AzureVectorReplayTest.
#
# Usage: AS=https://op.example.org/jans-auth/restv1 ./azure-cvm-agent.sh

set -euo pipefail

AS="${AS:?set AS to the jans-auth restv1 base URL}"
WORK="${WORK:-/var/lib/jans-agent}"
HCL_REPORT_NV_INDEX="${HCL_REPORT_NV_INDEX:-0x01400001}"
AK_HANDLE="${AK_HANDLE:-0x81000003}"
KEY_HANDLE="${KEY_HANDLE:-0x81000010}"

mkdir -p "$WORK"
cd "$WORK"

# 1. Agent key K: fixedTPM | fixedParent | sensitiveDataOrigin | sign, never exportable.
if ! tpm2_readpublic -c "$KEY_HANDLE" >/dev/null 2>&1; then
  tpm2_createprimary -C o -g sha256 -G ecc -c primary.ctx >/dev/null
  tpm2_create -C primary.ctx -G ecc256:ecdsa-sha256 \
    -a "fixedtpm|fixedparent|sensitivedataorigin|userwithauth|sign" \
    -u key.pub -r key.priv >/dev/null
  tpm2_load -C primary.ctx -u key.pub -r key.priv -c key.ctx >/dev/null
  tpm2_evictcontrol -C o -c key.ctx "$KEY_HANDLE" >/dev/null
fi
tpm2_readpublic -c "$KEY_HANDLE" -f pem -o key.pem >/dev/null
tpm2_readpublic -c "$KEY_HANDLE" -o key.tpmt >/dev/null

JWK=$(python3 - <<'PY'
import base64, json, subprocess
der = subprocess.check_output(["openssl", "ec", "-pubin", "-in", "key.pem", "-outform", "DER", "-conv_form", "uncompressed"], stderr=subprocess.DEVNULL)
point = der[-65:]
b64 = lambda b: base64.urlsafe_b64encode(b).rstrip(b"=").decode()
print(json.dumps({"kty": "EC", "crv": "P-256", "x": b64(point[1:33]), "y": b64(point[33:65])}))
PY
)

# 2. Challenge bound to K.
CHALLENGE=$(curl -sf -X POST "$AS/attestation/challenge" -H 'Content-Type: application/json' \
  -d "{\"attested_key\": $JWK, \"purpose\": \"enroll\"}")
CHALLENGE_ID=$(echo "$CHALLENGE" | python3 -c 'import json,sys; print(json.load(sys.stdin)["challenge_id"])')
NONCE=$(echo "$CHALLENGE" | python3 -c 'import json,sys; print(json.load(sys.stdin)["nonce"])')
echo "$NONCE" | python3 -c 'import base64,sys; n=sys.stdin.read().strip(); sys.stdout.buffer.write(base64.urlsafe_b64decode(n + "=" * (-len(n) % 4)))' > nonce.bin

# 3. HCL report: 32-byte header, 1184-byte SNP report, 20-byte runtime data header, runtime data JSON.
tpm2_nvread -C o "$HCL_REPORT_NV_INDEX" -o hcl_report.bin >/dev/null
python3 - <<'PY'
import struct
data = open("hcl_report.bin", "rb").read()
snp = data[32:32 + 1184]
size = struct.unpack_from("<I", data, 32 + 1184 + 16)[0]
runtime = data[32 + 1184 + 20:32 + 1184 + 20 + size]
open("snp_report.bin", "wb").write(snp)
open("hcl_runtime_data.bin", "wb").write(runtime)
PY

# 4. TPM2_Certify of K by the vTPM AK over the challenge nonce.
tpm2_readpublic -c "$AK_HANDLE" -o ak.tpmt >/dev/null
tpm2_certify -c "$KEY_HANDLE" -C "$AK_HANDLE" -g sha256 -q nonce.bin -o certify_info.bin -s certify_sig.bin >/dev/null

# 5. Submit the evidence. key_public / ak_public are TPM2B_PUBLIC as written by tpm2_readpublic; the server accepts both
#    TPM2B and TPMT encodings. The signature must be a TPMT_SIGNATURE (tpm2-tools default "tss" format).
python3 - "$CHALLENGE_ID" "$JWK" <<'PY' > attest_request.json
import base64, json, sys
b64 = lambda f: base64.urlsafe_b64encode(open(f, "rb").read()).rstrip(b"=").decode()
print(json.dumps({
    "challenge_id": sys.argv[1],
    "evidence_format": "azure-cvm-sev-snp+json",
    "attested_key": json.loads(sys.argv[2]),
    "evidence": {
        "snp_report": b64("snp_report.bin"),
        "hcl_runtime_data": b64("hcl_runtime_data.bin"),
        "key_certification": {
            "certify_info": b64("certify_info.bin"),
            "signature": b64("certify_sig.bin"),
            "key_public": b64("key.tpmt"),
            "ak_public": b64("ak.tpmt"),
        },
    },
}))
PY

curl -s -X POST "$AS/attestation" -H 'Content-Type: application/json' -d @attest_request.json
echo
