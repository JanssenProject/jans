"""Obtain the TRACE record for a fresh basic login on a configured Jans test server."""

import base64
import hashlib
import http.cookiejar
import json
import os
import secrets
import ssl
import sys
import time
import uuid
from html.parser import HTMLParser
from pathlib import Path
from urllib import error, parse, request

from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import padding, rsa


def require(condition, message):
    if not condition:
        raise SystemExit(message)


def profile(path):
    require(path.is_file(), f"Missing test profile {path}")
    return dict(tuple(part.strip() for part in line.split("=", 1))
                for line in path.read_text().splitlines()
                if "=" in line and not line.lstrip().startswith(("#", "!")))


class LoginForm(HTMLParser):
    def __init__(self):
        super().__init__()
        self.fields = {}
        self.action = None
        self.active = False

    def handle_starttag(self, tag, attrs):
        attrs = dict(attrs)
        if tag == "form" and attrs.get("id") == "loginForm":
            self.active = True
            self.action = attrs.get("action")
        if self.active and tag == "input" and attrs.get("name"):
            self.fields[attrs["name"]] = attrs.get("value") or ""

    def handle_endtag(self, tag):
        if tag == "form":
            self.active = False


class NoRedirect(request.HTTPRedirectHandler):
    def redirect_request(self, *args):
        return None


def decode(value):
    return base64.urlsafe_b64decode(value + "===")


def session_id(token, keys, issuer, client, nonce):
    header, payload, signature = token.split(".")
    jose = json.loads(decode(header))
    require(jose["alg"] == "RS256", "The demo requires an RS256 test client")
    key = next(k for k in keys["keys"] if k["kid"] == jose["kid"] and k["kty"] == "RSA")
    numbers = rsa.RSAPublicNumbers(*(int.from_bytes(decode(key[k]), "big") for k in ("e", "n")))
    numbers.public_key().verify(decode(signature), f"{header}.{payload}".encode(),
                                padding.PKCS1v15(), hashes.SHA256())
    claims = json.loads(decode(payload))
    require(claims["iss"] == issuer and claims["aud"] in (client, [client])
            and claims["nonce"] == nonce and claims["exp"] > time.time(),
            "Invalid ID token claims")
    return str(uuid.UUID(claims["sid"]))


def main(host, name, insecure, ssh_target=None):
    root = Path(__file__).resolve().parents[6]
    require(name and Path(name).name == name and name != "..", "Invalid profile name")
    auth = profile(root / "jans-auth-server/client/profiles" / name / "config-jans-auth-test-data.properties")
    config = profile(root / "jans-config-api/profiles" / name / "config-api-test.properties")
    require(host == "https://" + auth["test.server.name"] == config["test.server"].rstrip("/"),
            "HOST must match both Auth and Config API test profiles")
    context = ssl.create_default_context(cafile=os.getenv("CURL_CA_BUNDLE") or None)
    if insecure.lower() in ("1", "true"):
        context.check_hostname = False
        context.verify_mode = ssl.CERT_NONE
    opener = request.build_opener(NoRedirect(), request.HTTPSHandler(context=context),
                                  request.HTTPCookieProcessor(http.cookiejar.CookieJar()))

    def api(path, authorization=None, data=None, payload=None, method=None):
        headers = {"Authorization": authorization} if authorization else {}
        body = parse.urlencode(data).encode() if data else None
        if payload is not None:
            headers["Content-Type"] = "application/json-patch+json" if method == "PATCH" else "application/json"
            body = json.dumps(payload).encode()
        with opener.open(request.Request(host + path, body, headers, method=method), timeout=60) as response:
            if payload is None:
                return json.load(response)

    def grant(client, secret, **params):
        basic = base64.b64encode(f"{client}:{secret}".encode()).decode()
        return api("/jans-auth/restv1/token", "Basic " + basic, params)

    access = grant(config["test.client.id"], config["test.client.secret"],
                   grant_type="client_credentials", scope="https://jans.io/oauth/config/read-all")
    bearer = "Bearer " + access["access_token"]
    prefix = "/jans-config-api/api/v1/jans-auth-server"
    settings = api(prefix + "/config", bearer)
    lock = api("/jans-config-api/lock/lockConfig", bearer).get("traceConfiguration", {})
    require(lock.get("enabled"), "Enable TRACE in Jans Lock first")
    require(lock.get("chainRegistrationMode") == "PRE_REGISTERED", "Lock requires PRE_REGISTERED mode")
    if ssh_target is not None:
        from demo_trace_setup import setup
        return setup(host, ssh_target, settings, lock, config, api, grant, prefix, bearer)

    required = ("traceProducerId", "traceSigningKey", "traceSigningKeyAlias", "traceSigningKeyPassword",
                "traceClientId", "traceClientPassword", "traceLockDiscoveryUrl")
    missing = [key for key in required if not settings.get(key)]
    if "trace_emission" not in settings.get("featureFlags", []):
        missing.append("featureFlags/trace_emission")
    require(not missing, "Configure Jans Auth TRACE first. Missing " + ", ".join(missing))
    require(settings.get("traceChainGenesis", "").lower() == "pre_registered",
            "This demo requires a pre-registered Auth chain")

    client = auth["auth.client.id"]
    callback = host + "/jans-auth-rp/home.htm"
    state, nonce, verifier = (secrets.token_urlsafe(32) for _ in range(3))
    challenge = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode()).digest()).decode().rstrip("=")
    url = host + "/jans-auth/restv1/authorize?" + parse.urlencode(dict(
        client_id=client, redirect_uri=callback, response_type="code", scope="openid",
        prompt="login", acr_values="basic", state=state, nonce=nonce,
        code_challenge=challenge, code_challenge_method="S256"))
    data = None
    submitted = False
    for _ in range(12):
        if url.startswith(callback + "?"):
            break
        require(url.startswith(host + "/jans-auth/"), "Unexpected authorization redirect")
        try:
            response = opener.open(url, data, timeout=30)
        except error.HTTPError as exc:
            if exc.code not in (301, 302, 303):
                raise
            url = parse.urljoin(url, exc.headers["Location"])
            exc.close()
            data = None
            continue
        with response:
            form = LoginForm()
            form.feed(response.read().decode())
        require(not submitted and form.action and "loginForm:password" in form.fields
                and "jakarta.faces.ViewState" in form.fields,
                "Expected the standard basic login form. Check credentials and consent settings")
        url = parse.urljoin(url, form.action)
        require(url.split("?")[0] == host + "/jans-auth/login.htm", "Unexpected login action")
        form.fields.update({"loginForm:username": auth["auth.user.uid"],
                            "loginForm:password": auth["auth.user.password"]})
        data = parse.urlencode(form.fields).encode()
        submitted = True
    else:
        raise SystemExit("Too many authorization redirects")

    result = parse.parse_qs(parse.urlsplit(url).query)
    require(submitted and result.get("state") == [state] and len(result.get("code", [])) == 1,
            "Authorization failed or returned an invalid state")
    tokens = grant(client, auth["auth.client.secret"], grant_type="authorization_code",
                   code=result["code"][0], redirect_uri=callback, code_verifier=verifier)
    sid = session_id(tokens["id_token"], api("/jans-auth/restv1/jwks"), host, client, nonce)
    session = api(prefix + "/session/sid/" + sid, bearer)
    require(session["outsideSid"] == sid and session["state"] == "authenticated", "Unexpected session")
    record = session["sessionAttributes"].get("trace_auth_record_id")
    require(record, "No authentication record in the new session. Check Auth TRACE configuration and reload")
    print(json.dumps(dict(producer=settings["traceProducerId"], record=str(uuid.UUID(record)), sid=sid)))


if __name__ == "__main__":
    try:
        main(*sys.argv[1:])
    except error.HTTPError as exc:
        sys.exit(f"Jans demo failed at {parse.urlsplit(exc.url).path} (HTTP {exc.code})")
    except Exception as exc:
        # Keep credentials, authorization codes and tokens out of diagnostics.
        sys.exit(f"Jans demo failed ({type(exc).__name__})")
