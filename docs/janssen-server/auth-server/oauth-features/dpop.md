---
tags:
  - administration
  - auth-server
  - oauth
  - feature
  - dpop
---

# DPoP (Demonstrating Proof-of-Possession at the Application Layer)

Janssen Server supports `DPoP` (Demonstrating Proof-of-Possession) at the Application Layer, which is OAuth 2.0 feature
to enhance the security of resources protected by access tokens.

When DPoP is being used, the Janssen Server checks whether the presenter of the access token is the one to whom the
access token was issued. Hence, making sure that a stolen access token is not being used by someone
else to access the protected resource. OAuth 2.0 DPoP specification is available
[here](https://www.ietf.org/archive/id/draft-ietf-oauth-dpop-16.html)

Janssen Server also supports OAuth [MTLS(Mutual TLS)](./mtls.md) as a mechanism to ensure that the token presenting
party is legitimate. While **MTLS should be preferred** whenever it is possible to use it, for other cases like single
page application(SPA), DPoP can be used.

## Using DPoP

## Using DPoP Proof JWT

To use DPoP protection, the client needs to create DPoP Proof JWT (or DPoP Proof) and send it using `DPoP`
request header to Janssen Server when:

1. Requesting for a new access token
2. Accessing a protected resource using the access token

DPoP proofs are created differently for the cases listed above. DPoP specification describes
[how](https://www.ietf.org/archive/id/draft-ietf-oauth-dpop-16.html#name-dpop-proof-jwts).

When an access token is requested with the DPoP header (1 above), the Janssen Server returns an access token (or refresh token) that
is bound(mapped) to the public key attached with the DPoP proof.

Janssen Server rejects a DPoP proof that is not created for the request it is sent with. This check applies to the
token, PAR, authorization challenge and session endpoints. The `htm` claim must equal the HTTP method of the request.
The `htu` claim must be the URL of the endpoint. Its path must equal the request path, and its scheme, host and port
must match the
[baseEndpoint](../../../janssen-server/reference/json/properties/janssenauthserver-properties.md#baseendpoint)
configuration property. The server rejects a proof that fails the `htm` or `htu` check. For example, a proof for the
token endpoint has `"htm": "POST"` and `"htu": "https://<jans-host>/jans-auth/restv1/token"`.

If mTLS endpoint aliases are configured, the `htu` scheme, host and port may also match the
[mtlsTokenEndpoint](../../../janssen-server/reference/json/properties/janssenauthserver-properties.md#mtlstokenendpoint),
[mtlsParEndpoint](../../../janssen-server/reference/json/properties/janssenauthserver-properties.md#mtlsparendpoint) or
[mtlsAuthorizationChallengeEndpoint](../../../janssen-server/reference/json/properties/janssenauthserver-properties.md#mtlsauthorizationchallengeendpoint)
property. The server publishes these aliases in `mtls_endpoint_aliases` of the discovery document.

Clients must omit the query and fragment from `htu`, as the DPoP specification requires. The server ignores them
when it compares `htu` with the request. Before the paths are compared, percent-encoded unreserved characters are
decoded (for example, `%74` becomes `t`), as RFC 3986 section 6.2.2 describes.

Subsequently, when the client uses the access token to access the protected resource (2 above), it again creates and
attaches the DPoP Proof with the request. The resource server checks the validity of the request by ensuring that the
access token used is bound to the same public key which is presented in the DPoP proof in the request. The resource
server uses steps laid out in the
[specification](https://www.ietf.org/archive/id/draft-ietf-oauth-dpop-16.html#name-checking-dpop-proofs) to ascertain
this.

```mermaid

sequenceDiagram

title DPoP sender-constraint access_token and refresh_token

autonumber

note right of RP: Authorization Code Flow
RP->AS: Request authorization with dpop_jtk
AS->AS: dpop_jkt saved for authorization code
AS->RP: Return authorization code

note right of RP: Token Request
RP->AS: Request token with DPoP JWT
AS->AS: Validates DPoP JWT
AS->AS: Validates dpop_jkt against DPoP JWT if it's authz code

AS->AS: Creates access_token bound to public key cnf/jkt
note right of AS: if AT is bearer cnf/jkt is available via introspection
AS->RP: Returns DPoP-bound access_token with cnf/jkt (response token_type=DPoP)
RP->RS: Request resource with access_token and DPoP JWT (with "ath" - AT hash)
RS->RS: Validates access_token against DPoP (public key match cnf/jkt)
RS->RS: Validates DPoP against access_token (access_token hash in DPoP "ath")
RS->RP: Return protected resource

```

### Authorization Code Binding to DPoP Key

Authorization Endpoint supports `dpop_jkt` parameter for DPoP binding of authorization code.

```text
 GET /authorize?response_type=code&client_id=s6BhdRkqt3&state=xyz\
     &redirect_uri=https%3A%2F%2Fclient%2Eexample%2Ecom%2Fcb\
     &code_challenge=E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM\
     &code_challenge_method=S256\
     &dpop_jkt=NzbLsXh8uDCcd-6MNwXF4W_7noWXFZAfHkxZsRGC9Xs HTTP/1.1
 Host: server.example.com
```

For PAR, both ways of binging are supported:

- Via `dpop_jkt`
- Via `DPoP` header where `dpop_jkt` is calculated out of `DPoP` header value

### Using Introspection Endpoint

Janssen Server [introspection endpoint](../../auth-server/endpoints/introspection.md) supports the JWK thumbprint
confirmation method. Using this, the resource server can introspect an access token and obtain the hash of the public
key associated with the access token. Response from the introspection endpoint will share this information in the format
recommended in the
[specification](https://www.ietf.org/archive/id/draft-ietf-oauth-dpop-16.html#name-jwk-thumbprint-confirmation-)

## Janssen Server Configuration for DPoP

Following properties of the Janssen Server can be used to tailor the behavior concerning DPoP.

- [dpopJtiCacheTime](../../../janssen-server/reference/json/properties/janssenauthserver-properties.md#dpopjticachetime)
- [dpopSigningAlgValuesSupported](../../../janssen-server/reference/json/properties/janssenauthserver-properties.md#dpopsigningalgvaluessupported)
- [dpopTimeframe](../../../janssen-server/reference/json/properties/janssenauthserver-properties.md#dpoptimeframe)
- [dpopUseNonce](../../../janssen-server/reference/json/properties/janssenauthserver-properties.md#dpopusenonce)
- [dpopNonceCacheTime](../../../janssen-server/reference/json/properties/janssenauthserver-properties.md#dpopnoncecachetime)
- [dpopJktForceForAuthorizationCode](../../../janssen-server/reference/json/properties/janssenauthserver-properties.md#dpopjktforceforauthorizationcode)

## DPoP Proof Replay mitigation(s) (with DPoP-Nonce)

When a server requires stricter proof, it can issue a **nonce** (a one-time-use value) that the client must include in its next **DPoP proof**. This ensures that proofs cannot be replayed across multiple requests or sessions.


**How It Works**

1. **Client sends a request** with a DPoP proof to the resource server or authorization server.
2. **Server responds** with a `DPoP-Nonce` HTTP header if it requires the client to include a nonce in subsequent requests.
   - Example:
     ```
     HTTP/1.1 401 Unauthorized
     DPoP-Nonce: eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9...
     ```
3. **Client regenerates the DPoP proof**, embedding the nonce into the JWT (`nonce` claim).
4. **Client resends the request**, this time including the updated proof with the nonce.
5. **Server validates** the proof, checking:
   - The signature matches the client’s public key.
   - The `nonce` claim matches the server-issued nonce.
   - The nonce has not been reused.


**Nonce Claim in DPoP Proof**

When a nonce is required, the DPoP proof JWT must include:

- `nonce` → the exact value from the server’s `DPoP-Nonce` header.

Example DPoP JWT payload with nonce:

```json
{
  "htu": "https://api.example.com/resource/123",
  "htm": "GET",
  "iat": 1696200992,
  "jti": "dbe457f3-8bde-4fc2-8e17-5c94f1a91e32",
  "nonce": "eyJhbGciOiJIUzI1NiIs..."
}
```


## Have questions in the meantime?

While this documentation is in progress, you can ask questions through [GitHub Discussions](https://github.com/JanssenProject/jans/discussions) or the [community chat on Zulip](https://chat.gluu.org/join/wnsm743ho6byd57r4he2yihn/). Any questions you have will help determine what information our documentation should cover.

## Want to contribute?

If you have content you'd like to contribute to this page, you can get started with our [Contribution guide](https://docs.jans.io/head/CONTRIBUTING/).
