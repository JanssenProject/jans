// This software is available under the Apache-2.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2024, Gluu, Inc.

mod body;
pub(crate) mod cache_headers;
mod failure;
#[cfg(test)]
pub(crate) mod test_support;

use crate::common::retry::{Backoff, RetryPolicy, retry};
pub(crate) use body::read_body;
use body::read_json;
use cache_headers::CacheHeadersState;
pub use failure::HttpRequestError;
/// Tests outside `http` build status failures by hand.
#[cfg(test)]
pub(crate) use failure::RedactedUrl;
use failure::attempt;
pub(crate) use failure::{
    AttemptFailure, ErrorChain, FinalFailure, HttpClientError, ReadBodyError, RetryableFailure,
    SendError,
};
pub(crate) use reqwest::RequestBuilder;
use reqwest::{Client, ClientBuilder, IntoUrl, Method};
use std::time::Duration;
use thiserror::Error;

/// A wrapper around `reqwest::Client` providing HTTP request functionality
/// with retry logic using exponential backoff.
///
/// GET requests are retried with backoff, up to a maximum number of times, when the
/// failure may clear (see [`HttpClient::get_with_retry_with`]).
///
/// Structure is thread safe, feel free to clone.
#[derive(Debug, Clone)]
pub(crate) struct HttpClient {
    /// Private, so every request is built by [`HttpClient::request`] and gets the
    /// configured timeout.
    raw_client: Client,
    conf: HttpClientConfig,
    /// Whether a retried request repeats a `401`, see [`HttpClient::retrying_unauthorized`].
    retry_unauthorized: bool,
}

/// Configuration for [`HttpClient`] — controls retry behavior and per-request timeout.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct HttpClientConfig {
    /// Maximum number of times a request that failed on the network, or with `408`,
    /// `429` or `5xx`, is retried before giving up.
    pub max_retries: u32,
    /// Base delay between retries; actual delay grows exponentially with each attempt.
    pub retry_delay: Duration,
    /// Maximum time to wait for a single HTTP request to complete. On WASM the
    /// browser's `fetch` has no timeout of its own, so without this a server that
    /// never answers holds the request forever.
    pub request_timeout: Duration,
    /// Upper bound on response body size in bytes. `None` disables the cap.
    /// Applied to every HTTP fetch (JWKS, OIDC config, status list, policy
    /// store, Lock Server endpoints) so a hostile or compromised remote can't
    /// exhaust the backend's memory with an oversized response.
    pub max_response_size_bytes: Option<u64>,
}

impl HttpClientConfig {
    /// Default per-request timeout for production callers of [`HttpClient`].
    /// Without this, a slow or unresponsive upstream can stall a Cedarling task
    /// indefinitely.
    pub const DEFAULT_REQUEST_TIMEOUT: Duration = Duration::from_secs(10);
}

#[cfg(not(target_arch = "wasm32"))]
impl HttpClientConfig {
    /// Time budget for the TCP connect step alone. Most healthy issuers respond well
    /// inside this window; a longer wait usually means the host is unreachable.
    const DEFAULT_HTTP_CONNECT_TIMEOUT: Duration = Duration::from_secs(5);
}

impl HttpClientConfig {
    /// Default maximum retry count used when building an [`HttpClient`] without explicit config.
    pub const DEFAULT_MAX_RETRIES: u32 = 3;

    /// Default base retry delay used when building an [`HttpClient`] without explicit config.
    pub const DEFAULT_RETRY_DELAY: Duration = Duration::from_secs(3);

    /// Default response body cap (10 MB). Generous enough for the largest realistic
    /// JWKS / OIDC config / policy-store payload while still bounding memory use.
    pub const DEFAULT_MAX_RESPONSE_SIZE_BYTES: u64 = 10 * 1024 * 1024;
}

impl HttpClientConfig {
    /// Retries a request `max_retries` times, the delay doubling from `retry_delay`.
    pub(crate) fn retry_policy(&self) -> RetryPolicy {
        RetryPolicy {
            backoff: Backoff::exponential(self.retry_delay),
            max_retries: self.max_retries,
        }
    }
}

impl Default for HttpClientConfig {
    fn default() -> Self {
        Self {
            max_retries: Self::DEFAULT_MAX_RETRIES,
            retry_delay: Self::DEFAULT_RETRY_DELAY,
            request_timeout: Self::DEFAULT_REQUEST_TIMEOUT,
            max_response_size_bytes: Some(Self::DEFAULT_MAX_RESPONSE_SIZE_BYTES),
        }
    }
}

#[derive(Debug, Error)]
#[error(transparent)]
pub struct InitializeHttpClientError(#[from] reqwest::Error);

#[cfg(not(target_arch = "wasm32"))]
const MAX_REDIRECTS: usize = 10;

/// `https`, or `http` only to a loopback host (`localhost`, `127.0.0.1`, `::1`):
/// the only places Cedarling sends credentials to or fetches data it trusts from.
pub(crate) fn is_secure_transport(url: &url::Url) -> bool {
    match url.scheme() {
        "https" => true,
        "http" => is_loopback_host(url),
        _ => false,
    }
}

fn is_loopback_host(url: &url::Url) -> bool {
    match url.host() {
        Some(url::Host::Domain(domain)) => domain.eq_ignore_ascii_case("localhost"),
        Some(url::Host::Ipv4(ip)) => ip.is_loopback(),
        Some(url::Host::Ipv6(ip)) => ip.is_loopback(),
        None => false,
    }
}

/// A redirect never leads somewhere less secure than the configured URL: from
/// `https` only to `https`, and from loopback `http` only to a secure transport.
/// Otherwise a response forged on the wire, or served by a local service, would
/// be trusted as if it came from the configured URL.
#[cfg(not(target_arch = "wasm32"))]
fn redirect_allowed(configured: &url::Url, target: &url::Url) -> bool {
    match configured.scheme() {
        "https" => target.scheme() == "https",
        _ if is_secure_transport(configured) => is_secure_transport(target),
        _ => true,
    }
}

/// Follows redirects like reqwest's default policy, but only where
/// [`redirect_allowed`] permits.
#[cfg(not(target_arch = "wasm32"))]
fn no_downgrade_redirect_policy() -> reqwest::redirect::Policy {
    reqwest::redirect::Policy::custom(|attempt| {
        if attempt.previous().len() > MAX_REDIRECTS {
            return attempt.error("too many redirects");
        }
        let allowed = attempt
            .previous()
            .first()
            .is_none_or(|configured| redirect_allowed(configured, attempt.url()));
        if !allowed {
            let scheme = attempt.url().scheme().to_string();
            return attempt.error(format!(
                "refusing redirect from a secure URL to a less secure '{scheme}' URL"
            ));
        }
        attempt.follow()
    })
}

impl HttpClient {
    pub(crate) fn new(conf: HttpClientConfig) -> Result<Self, InitializeHttpClientError> {
        Self::new_with_builder(Client::builder(), conf)
    }

    pub(crate) fn new_with_builder(
        builder: ClientBuilder,
        conf: HttpClientConfig,
    ) -> Result<Self, InitializeHttpClientError> {
        // On WASM the browser's fetch follows redirects and reqwest offers no redirect
        // policy, so `no_downgrade_redirect_policy` does not apply there: the browser's
        // mixed-content blocking keeps a page served over https from following a
        // redirect to plain http.
        #[cfg(not(target_arch = "wasm32"))]
        let builder = builder
            .connect_timeout(HttpClientConfig::DEFAULT_HTTP_CONNECT_TIMEOUT)
            .redirect(no_downgrade_redirect_policy());

        let raw_client = builder.build().map_err(InitializeHttpClientError)?;

        Ok(Self {
            raw_client,
            conf,
            retry_unauthorized: false,
        })
    }

    /// This client, with a `401` on a retried request repeated like a `5xx`. For a
    /// client carrying Lock's token: Lock refuses a client for a few seconds after
    /// registering it.
    pub(crate) fn retrying_unauthorized(self) -> Self {
        Self {
            retry_unauthorized: true,
            ..self
        }
    }

    /// A client with the same limits but without this client's default headers,
    /// for requests that must not carry its credentials.
    ///
    /// Rebuilt from [`HttpClientConfig`] alone: any other setting of the builder
    /// passed to [`HttpClient::new_with_builder`] (proxy, root certificates,
    /// accepting invalid certificates) is not carried over. Nor is
    /// [`HttpClient::retrying_unauthorized`]: it is for the token left out.
    pub(crate) fn without_default_headers(&self) -> Result<Self, InitializeHttpClientError> {
        Self::new(self.conf)
    }

    /// A `method` request to `url` with the configured timeout. Set per request,
    /// not on the [`Client`], because the WASM client has no timeout of its own.
    fn request(&self, method: Method, url: impl IntoUrl) -> RequestBuilder {
        self.raw_client
            .request(method, url)
            .timeout(self.conf.request_timeout)
    }

    /// A POST request to `url` with the configured timeout, for callers that send
    /// it and read the response themselves.
    pub(crate) fn post(&self, url: impl IntoUrl) -> RequestBuilder {
        self.request(Method::POST, url)
    }

    pub(crate) async fn get_json<T>(&self, uri: &str) -> Result<T, HttpClientError>
    where
        T: serde::de::DeserializeOwned,
    {
        let response = self.get_with_retry(uri).await?;
        read_json(response, self.conf.max_response_size_bytes).await
    }

    /// GETs `uri` once and parses the response as JSON. For an optional document:
    /// retrying its absence (a CORS failure is a network error) would only hold startup.
    pub(crate) async fn get_json_once<T>(&self, uri: &str) -> Result<T, HttpClientError>
    where
        T: serde::de::DeserializeOwned,
    {
        let response = AttemptFailure::check(self.request(Method::GET, uri).send().await)?;
        read_json(response, self.conf.max_response_size_bytes).await
    }

    /// POSTs to `url`, the request completed by `builder_fn`, and parses the
    /// response as JSON. Not retried: POST is not idempotent, so a replay could
    /// repeat its side effects.
    pub(crate) async fn post_json<T, F>(
        &self,
        url: impl IntoUrl,
        builder_fn: F,
    ) -> Result<T, HttpClientError>
    where
        T: serde::de::DeserializeOwned,
        F: FnOnce(RequestBuilder) -> RequestBuilder,
    {
        let response = AttemptFailure::check(builder_fn(self.post(url)).send().await)?;
        read_json(response, self.conf.max_response_size_bytes).await
    }

    /// Sends a GET request with retry logic and returns the raw [`reqwest::Response`].
    ///
    /// Unlike `get_json`, this method gives the caller access to
    /// response headers and lets them decide how to consume the body. Use it when you
    /// need to inspect headers (e.g. `Cache-Control`, `Content-Type`) before reading
    /// the payload.
    pub(crate) async fn get_with_retry(
        &self,
        uri: &str,
    ) -> Result<reqwest::Response, HttpClientError> {
        self.get_with_retry_with(uri, |request| request).await
    }

    /// Sends a GET request, letting the caller modify the [`RequestBuilder`] before
    /// dispatch (e.g. to add custom headers). Only network failures, `408`, `429` and
    /// `5xx` are retried: any other `4xx`, an invalid URL or a refused redirect would
    /// fail the same way again, so it returns at once instead of holding startup
    /// through the backoff.
    pub(crate) async fn get_with_retry_with<F>(
        &self,
        uri: &str,
        f: F,
    ) -> Result<reqwest::Response, HttpClientError>
    where
        F: Fn(RequestBuilder) -> RequestBuilder,
    {
        let response = retry(self.conf.retry_policy(), || {
            let request = f(self.request(Method::GET, uri));
            async move { attempt(request.send().await, self.retry_unauthorized) }
        })
        .await?;
        Ok(response)
    }

    /// Fetches `uri` as raw bytes, honoring any previously captured cache
    /// validators (`If-None-Match`, `If-Modified-Since`). Used by the policy
    /// store refresh worker.
    ///
    /// Returns:
    /// - [`ConditionalFetch::NotModified`] with any updated cache headers from
    ///   the `304` response (RFC 7234 §4.3.4 allows a 304 to carry refreshed
    ///   `Cache-Control` / `Expires` / `ETag` / `Last-Modified` that the cache
    ///   must adopt).
    /// - [`ConditionalFetch::Modified`] with the new body and freshly parsed
    ///   validators otherwise.
    pub(crate) async fn get_bytes_conditional(
        &self,
        uri: &str,
        validators: &CacheHeadersState,
    ) -> Result<ConditionalFetch, HttpClientError> {
        // Clone the small validator strings so the closure can be `Fn` (callable
        // on each retry attempt).
        let etag = validators.etag.clone();
        let last_modified = validators.last_modified.clone();

        let response = self
            .get_with_retry_with(uri, |b| {
                let mut b = b;
                if let Some(e) = &etag {
                    b = b.header(reqwest::header::IF_NONE_MATCH, e.as_str());
                }
                if let Some(lm) = &last_modified {
                    b = b.header(reqwest::header::IF_MODIFIED_SINCE, lm.as_str());
                }
                b
            })
            .await?;

        let status = response.status();
        let headers = response.headers().clone();
        let new_validators = CacheHeadersState::from_headers(&headers, chrono::Utc::now());

        if status == reqwest::StatusCode::NOT_MODIFIED {
            return Ok(ConditionalFetch::NotModified {
                validators: new_validators,
            });
        }

        // Enforce the configured body-size cap: raw `response.bytes()` here would let
        // a hostile or misconfigured upstream buffer multi-GB bodies on every refresh tick.
        let bytes = self.read_response_capped(response).await?;

        Ok(ConditionalFetch::Modified {
            bytes,
            validators: new_validators,
        })
    }

    /// Read a [`reqwest::Response`] body into bytes while enforcing this
    /// client's configured response-size cap (`max_response_size_bytes`).
    /// Exposed so the policy-store loader and refresh worker — which need to
    /// stream the response headers separately (to capture cache validators)
    /// before reading the body — can still get the cap that the bulk helpers
    /// (`get_bytes`, `get_json`, etc.) apply internally.
    pub(crate) async fn read_response_capped(
        &self,
        response: reqwest::Response,
    ) -> Result<Vec<u8>, HttpClientError> {
        read_body(response, self.conf.max_response_size_bytes).await
    }

    /// Sends a HEAD request and parses the response headers into a
    /// [`CacheHeadersState`]. Used by the HEAD-then-GET fallback strategy when an
    /// upstream emits `ETag` / `Last-Modified` but ignores `If-None-Match` /
    /// `If-Modified-Since`. Servers that reject HEAD (`405` / `501`) return
    /// [`HeadOutcome::NotSupported`] so the caller can downgrade to plain GET.
    ///
    /// Intentionally does **not** retry on failure: HEAD here is a probe, and
    /// the surrounding refresh worker either downgrades to a plain GET on the
    /// same tick or simply runs again on the next interval. Burning the retry
    /// budget on a probe would only delay the downgrade.
    pub(crate) async fn head_validators(&self, uri: &str) -> Result<HeadOutcome, HttpClientError> {
        let result = self.request(Method::HEAD, uri).send().await;
        // Checked before the failure is sorted: whether a status is retried has no
        // bearing on whether it means "no HEAD here".
        if let Ok(response) = &result
            && matches!(
                response.status(),
                reqwest::StatusCode::METHOD_NOT_ALLOWED | reqwest::StatusCode::NOT_IMPLEMENTED
            )
        {
            return Ok(HeadOutcome::NotSupported);
        }
        // Any other failure (auth, missing resource, server error) is a real failure,
        // not "HEAD returned no validators", so it is not counted as a degraded strategy.
        let response = AttemptFailure::check(result)?;
        // A `3xx` left after redirects (a `304` to a request with no validators, say)
        // describes no current version, so its headers are not trusted either.
        if !response.status().is_success() {
            return Err(AttemptFailure::Final(FinalFailure::Status {
                status: response.status(),
                url: Box::new(failure::RedactedUrl::new(response.url())),
            })
            .into());
        }
        Ok(HeadOutcome::Headers(CacheHeadersState::from_headers(
            response.headers(),
            chrono::Utc::now(),
        )))
    }
}

/// Outcome of [`HttpClient::get_bytes_conditional`].
#[derive(Debug)]
pub(crate) enum ConditionalFetch {
    /// Server responded `304 Not Modified` — body intentionally omitted.
    /// `validators` carries any refreshed cache headers from the 304 response
    /// (RFC 7234 §4.3.4): a server may update `Cache-Control` / `Expires` /
    /// `ETag` / `Last-Modified` on a 304 and the cache is supposed to adopt
    /// the new values rather than keep the old ones around.
    NotModified { validators: CacheHeadersState },
    /// Server returned a fresh body and (possibly) new cache validators.
    Modified {
        bytes: Vec<u8>,
        validators: CacheHeadersState,
    },
}

/// Outcome of [`HttpClient::head_validators`].
#[derive(Debug)]
pub(crate) enum HeadOutcome {
    /// HEAD succeeded — captured headers (validators may be empty if the server
    /// didn't set `ETag` / `Last-Modified`).
    Headers(CacheHeadersState),
    /// Server explicitly rejected HEAD (`405` / `501`).
    NotSupported,
}

#[cfg(all(test, not(target_arch = "wasm32")))]
mod test {
    use crate::http::cache_headers::CacheHeadersState;
    use crate::http::{AttemptFailure, FinalFailure, ReadBodyError, RetryableFailure, SendError};
    use crate::http::{HttpClient, HttpClientConfig, HttpClientError};

    use mockito::Server;
    use reqwest::StatusCode;
    use serde_json::json;
    use std::time::Duration;
    use test_utils::assert_eq;
    use tokio::join;
    const HTTP_CONF: HttpClientConfig = HttpClientConfig {
        max_retries: 3,
        request_timeout: Duration::from_millis(500),
        // Short, so the retry tests finish in milliseconds.
        retry_delay: Duration::from_millis(10),
        max_response_size_bytes: None,
    };

    #[test]
    fn secure_url_allows_https_and_loopback_http_only() {
        for (raw, expected) in [
            ("https://example.org/jwks", true),
            ("http://localhost:8080/jwks", true),
            ("http://127.0.0.1/jwks", true),
            ("http://[::1]/jwks", true),
            ("http://example.org/jwks", false),
            ("ftp://example.org/jwks", false),
        ] {
            let url = url::Url::parse(raw).expect("valid url");
            assert_eq!(super::is_secure_transport(&url), expected, "{raw}");
        }
    }

    #[test]
    fn redirect_never_leads_to_a_less_secure_url() {
        for (configured, target, expected) in [
            (
                "https://idp.example.org/jwks",
                "https://cdn.example.org/jwks",
                true,
            ),
            (
                "https://idp.example.org/jwks",
                "http://idp.example.org/jwks",
                false,
            ),
            (
                "https://idp.example.org/jwks",
                "http://127.0.0.1:8080/jwks",
                false,
            ),
            (
                "https://idp.example.org/jwks",
                "http://localhost/jwks",
                false,
            ),
            ("http://localhost/jwks", "http://127.0.0.1:8080/jwks", true),
            (
                "http://localhost/jwks",
                "https://idp.example.org/jwks",
                true,
            ),
            (
                "http://localhost/jwks",
                "http://idp.example.org/jwks",
                false,
            ),
            (
                "http://idp.example.org/jwks",
                "http://other.example.org/jwks",
                true,
            ),
        ] {
            let configured = url::Url::parse(configured).expect("valid url");
            let target = url::Url::parse(target).expect("valid url");
            assert_eq!(
                super::redirect_allowed(&configured, &target),
                expected,
                "redirect from {configured} to {target}"
            );
        }
    }

    #[tokio::test]
    async fn client_refuses_redirect_from_loopback_to_remote_http() {
        let mut server = Server::new_async().await;
        let redirect = server
            .mock("GET", "/jwks")
            .with_status(302)
            .with_header("location", "http://idp.invalid/jwks")
            .expect(1)
            .create_async()
            .await;
        let client = HttpClient::new(HTTP_CONF).expect("Should create HttpClient.");

        let err = client
            .get(&format!("{}/jwks", server.url()))
            .await
            .expect_err("a redirect to plain http on another host must not be followed");

        // The refused redirect would be refused again, so the request is sent once.
        redirect.assert_async().await;
        assert!(
            matches!(
                err,
                HttpClientError::Send(SendError::Final(FinalFailure::InvalidRequest(_)))
            ),
            "the refused redirect must fail at once as an invalid request, got: {err:?}"
        );
    }

    #[tokio::test]
    async fn can_fetch() {
        let mut mock_server = Server::new_async().await;

        let expected = json!({
            "issuer": mock_server.url(),
            "jwks_uri": &format!("{}/jwks", mock_server.url()),
        });

        let mock_endpoint = mock_server
            .mock("GET", "/.well-known/openid-configuration")
            .with_status(200)
            .with_header("content-type", "application/json")
            .with_body(expected.to_string())
            .expect(1)
            .create_async();

        let client = HttpClient::new(HTTP_CONF).expect("Should create HttpClient.");

        let link = &format!("{}/.well-known/openid-configuration", mock_server.url());
        let req_fut = client.get(link);
        let (req_result, mock_result) = join!(req_fut, mock_endpoint);

        let response = req_result
            .expect("Should get response")
            .json::<serde_json::Value>()
            .expect("Should deserialize JSON response.");

        assert_eq!(
            response, expected,
            "Expected: {expected:?}\nBut got: {response:?}"
        );

        mock_result.assert();
    }

    #[tokio::test]
    async fn connection_failure_is_retried_until_exhausted() {
        let closed = super::test_support::ClosedPort::new();
        let client = HttpClient::new(HTTP_CONF).expect("Should create HttpClient");
        let err = client
            .get(&closed.url("/"))
            .await
            .expect_err("nothing listens on the port");

        assert!(
            matches!(
                err,
                HttpClientError::Send(SendError::RetriesExhausted {
                    retries: 3,
                    last: RetryableFailure::Transport(_),
                })
            ),
            "a refused connection must be retried 3 times, got: {err:?}"
        );
    }

    #[tokio::test]
    async fn client_error_status_fails_after_one_request() {
        for status in [400u16, 401, 403, 404] {
            let mut server = Server::new_async().await;
            let mock = server
                .mock("GET", "/store")
                .with_status(status.into())
                .expect(1)
                .create_async()
                .await;
            let client = HttpClient::new(HTTP_CONF).expect("Should create HttpClient.");

            let err = client
                .get(&format!("{}/store", server.url()))
                .await
                .expect_err("a 4xx must fail");

            mock.assert_async().await;
            assert!(
                matches!(
                    err,
                    HttpClientError::Send(SendError::Final(FinalFailure::Status { status: got, .. }))
                        if got.as_u16() == status
                ),
                "HTTP {status} would be answered the same way again, got: {err:?}"
            );
        }
    }

    /// Lock refuses a client for a few seconds after registering it, so a client
    /// carrying its token repeats a `401`; a `403` stays final.
    #[tokio::test]
    async fn client_retrying_unauthorized_repeats_only_401() {
        let mut server = Server::new_async().await;
        let refused = server
            .mock("GET", "/store")
            .with_status(401)
            .expect(1)
            .create_async()
            .await;
        let accepted = server
            .mock("GET", "/store")
            .with_status(200)
            .expect(1)
            .create_async()
            .await;
        let forbidden = server
            .mock("GET", "/forbidden")
            .with_status(403)
            .expect(1)
            .create_async()
            .await;
        let client = HttpClient::new(HTTP_CONF)
            .expect("Should create HttpClient.")
            .retrying_unauthorized();

        client
            .get(&format!("{}/store", server.url()))
            .await
            .expect("the request after the 401 succeeds");
        let err = client
            .get(&format!("{}/forbidden", server.url()))
            .await
            .expect_err("a 403 must fail");

        refused.assert_async().await;
        accepted.assert_async().await;
        forbidden.assert_async().await;
        assert!(
            matches!(
                err,
                HttpClientError::Send(SendError::Final(FinalFailure::Status {
                    status: StatusCode::FORBIDDEN,
                    ..
                }))
            ),
            "only a 401 is repeated, got: {err:?}"
        );
    }

    #[tokio::test]
    async fn retryable_status_is_retried_until_exhausted() {
        for status in [408u16, 429, 503] {
            let mut server = Server::new_async().await;
            let mock = server
                .mock("GET", "/store")
                .with_status(status.into())
                .expect(4)
                .create_async()
                .await;
            let client = HttpClient::new(HTTP_CONF).expect("Should create HttpClient.");

            let err = client
                .get(&format!("{}/store", server.url()))
                .await
                .expect_err("a retryable status that never clears must fail");

            mock.assert_async().await;
            assert!(
                matches!(
                    err,
                    HttpClientError::Send(SendError::RetriesExhausted {
                        retries: 3,
                        last: RetryableFailure::Status { status: got, .. },
                    }) if got.as_u16() == status
                ),
                "HTTP {status} must be sent once and retried 3 times, got: {err:?}"
            );
        }
    }

    #[tokio::test]
    async fn retries_follow_the_configured_delay_and_count() {
        let mut server = Server::new_async().await;
        let mock = server
            .mock("GET", "/store")
            .with_status(503)
            .expect(3)
            .create_async()
            .await;
        let retry_delay = Duration::from_millis(60);
        let client = HttpClient::new(HttpClientConfig {
            max_retries: 2,
            retry_delay,
            ..HTTP_CONF
        })
        .expect("Should create HttpClient.");

        let started = std::time::Instant::now();
        let err = client
            .get(&format!("{}/store", server.url()))
            .await
            .expect_err("a 503 that never clears must fail");

        mock.assert_async().await;
        assert!(
            matches!(
                err,
                HttpClientError::Send(SendError::RetriesExhausted { retries: 2, .. })
            ),
            "max_retries: 2 means 2 retries, got {err:?}"
        );
        let waited = retry_delay + retry_delay * 2;
        assert!(
            started.elapsed() >= waited,
            "the retries wait the configured {retry_delay:?}, then twice that: at least \
             {waited:?}, waited {:?}",
            started.elapsed()
        );
    }

    #[tokio::test]
    async fn public_error_keeps_the_message_and_cause() {
        let client = HttpClient::new(HTTP_CONF).expect("Should create HttpClient");
        let err = client
            .get_bytes("0.0.0.0")
            .await
            .expect_err("a URL without a scheme cannot be requested");
        let message = err.to_string();
        assert!(
            message.contains("relative URL without a base"),
            "the message carries the cause: {message}"
        );

        let public = crate::HttpRequestError::from(err);

        assert_eq!(
            public.to_string(),
            message,
            "the public error shows the same message, cause included"
        );
        assert!(
            matches!(
                public.kind(),
                HttpClientError::Send(SendError::Final(FinalFailure::InvalidRequest(_)))
            ),
            "the crate can still sort the failure, got {public:?}"
        );
    }

    /// Userinfo, query and fragment can carry credentials, so error messages leave
    /// them out and keep where the request went.
    fn assert_redacted(message: &str, kept: &str) {
        for secret in ["alice", "hunter2", "sig=", "token-in-fragment"] {
            assert!(
                !message.contains(secret),
                "the error must not show `{secret}`: {message}"
            );
        }
        assert!(
            message.contains(kept),
            "the error must still name `{kept}`: {message}"
        );
    }

    #[tokio::test]
    async fn status_error_redacts_the_url() {
        let mut server = Server::new_async().await;
        let mock = server
            .mock("GET", "/store")
            .match_query(mockito::Matcher::Any)
            .with_status(404)
            .expect(1)
            .create_async()
            .await;
        let url = server.url().replacen("http://", "http://alice:hunter2@", 1)
            + "/store?sig=abc#token-in-fragment";
        let client = HttpClient::new(HTTP_CONF).expect("Should create HttpClient.");

        let err = client.get(&url).await.expect_err("a 404 must fail");

        mock.assert_async().await;
        assert_redacted(&err.to_string(), &format!("{}/store", server.url()));
    }

    #[tokio::test]
    async fn body_read_error_names_the_redacted_url() {
        let mut server = Server::new_async().await;
        let mock = server
            .mock("GET", "/store")
            .match_query(mockito::Matcher::Any)
            .with_status(200)
            .with_body(vec![0u8; 4096])
            .expect(1)
            .create_async()
            .await;
        let client = HttpClient::new(HttpClientConfig {
            max_response_size_bytes: Some(1024),
            ..HTTP_CONF
        })
        .expect("Should create HttpClient.");
        let url = format!("{}/store?sig=abc#token-in-fragment", server.url());

        let err = client
            .get_bytes(&url)
            .await
            .expect_err("a body over the cap must fail");

        mock.assert_async().await;
        assert!(
            matches!(
                err,
                HttpClientError::ReadBody {
                    error: ReadBodyError::TooLarge { .. },
                    ..
                }
            ),
            "expected a TooLarge read error, got {err:?}"
        );
        assert_redacted(&err.to_string(), &format!("{}/store", server.url()));
    }

    #[tokio::test]
    async fn connection_error_redacts_the_url() {
        let closed = super::test_support::ClosedPort::new();
        let url = closed
            .url("/store")
            .replacen("http://", "http://alice:hunter2@", 1)
            + "?sig=abc#token-in-fragment";
        let client = HttpClient::new(HttpClientConfig {
            max_retries: 0,
            ..HTTP_CONF
        })
        .expect("Should create HttpClient.");

        let err = client
            .get(&url)
            .await
            .expect_err("the port refuses connections");

        assert_redacted(&err.to_string(), &closed.url("/store"));
    }

    #[tokio::test]
    async fn invalid_url_fails_without_retry() {
        let client = HttpClient::new(HTTP_CONF).expect("Should create HttpClient");
        let err = client
            .get_bytes("0.0.0.0")
            .await
            .expect_err("a URL without a scheme cannot be requested");
        assert!(
            matches!(
                err,
                HttpClientError::Send(SendError::Final(FinalFailure::InvalidRequest(_)))
            ),
            "an invalid URL is the same on every attempt, got: {err:?}"
        );
        assert!(
            err.to_string().contains("relative URL without a base"),
            "the message must name the cause, not only 'builder error': {err}"
        );
    }

    #[tokio::test]
    async fn post_json_sends_once() {
        for (status, retryable) in [(400u16, false), (503, true)] {
            let mut server = Server::new_async().await;
            let mock = server
                .mock("POST", "/token")
                .with_status(status.into())
                .expect(1)
                .create_async()
                .await;
            let client = HttpClient::new(HTTP_CONF).expect("Should create HttpClient.");
            let url = format!("{}/token", server.url());

            let err = client
                .post_json::<serde_json::Value, _>(&url, |request| request)
                .await
                .expect_err("a failure status must fail");

            mock.assert_async().await;
            let matched = match &err {
                HttpClientError::Attempt(AttemptFailure::Retryable(RetryableFailure::Status {
                    status: got,
                    ..
                })) => retryable && got.as_u16() == status,
                HttpClientError::Attempt(AttemptFailure::Final(FinalFailure::Status {
                    status: got,
                    ..
                })) => !retryable && got.as_u16() == status,
                _ => false,
            };
            assert!(
                matched,
                "a POST is never repeated; HTTP {status} must be sorted retryable={retryable}, got: {err:?}"
            );
        }
    }

    #[tokio::test]
    async fn get_bytes_successful_fetch() {
        let mut mock_server = Server::new_async().await;
        let payload: Vec<u8> = vec![1, 2, 3, 4, 5, 6, 7, 8];
        let mock_endpoint = mock_server
            .mock("GET", "/binary")
            .with_status(200)
            .with_header("content-type", "application/octet-stream")
            .with_body(payload.clone())
            .expect(1)
            .create_async();

        let client = HttpClient::new(HTTP_CONF).expect("Should create HttpClient.");
        let link = &format!("{}/binary", mock_server.url());
        let req_fut = client.get_bytes(link);
        let (req_result, mock_result) = join!(req_fut, mock_endpoint);

        let bytes = req_result.expect("Should get bytes");
        assert_eq!(bytes, payload, "Expected bytes to match payload");
        mock_result.assert();
    }

    #[tokio::test]
    async fn get_bytes_retries_on_http_error_status() {
        let mut mock_server = Server::new_async().await;

        let mock_endpoint = mock_server
            .mock("GET", "/error-binary")
            .with_status(500)
            .expect(4)
            .create_async();

        let client = HttpClient::new(HTTP_CONF).expect("Should create HttpClient.");
        let link = &format!("{}/error-binary", mock_server.url());
        let req_fut = client.get_bytes(link);
        let (req_result, mock_result) = join!(req_fut, mock_endpoint);

        assert!(
            matches!(
                req_result,
                Err(HttpClientError::Send(SendError::RetriesExhausted {
                    retries: 3,
                    last: RetryableFailure::Status {
                        status: StatusCode::INTERNAL_SERVER_ERROR,
                        ..
                    },
                }))
            ),
            "Expected a 500 retried 3 times: {req_result:?}"
        );
        mock_result.assert();
    }

    /// The address of a server that accepts TCP connections but never answers.
    async fn never_answering_server() -> std::net::SocketAddr {
        use tokio::net::{TcpListener, TcpStream};

        let listener = TcpListener::bind("127.0.0.1:0")
            .await
            .expect("Should bind a local TCP listener");
        let addr = listener.local_addr().expect("Should read local addr");
        tokio::spawn(async move {
            let mut held: Vec<TcpStream> = Vec::new();
            while let Ok((sock, _)) = listener.accept().await {
                held.push(sock);
            }
        });
        addr
    }

    /// 0 retries, so the timeout fires once and the backoff is not measured.
    const TIMEOUT_CONF: HttpClientConfig = HttpClientConfig {
        max_retries: 0,
        retry_delay: Duration::from_millis(1),
        request_timeout: Duration::from_millis(200),
        max_response_size_bytes: None,
    };

    /// A server that accepts TCP connections but never sends a response would
    /// previously stall an `HttpClient::get` call indefinitely. With a request
    /// timeout configured the call must error promptly.
    #[tokio::test]
    async fn get_times_out_when_server_never_responds() {
        let addr = never_answering_server().await;
        let client = HttpClient::new(TIMEOUT_CONF).expect("Should create HttpClient");

        let start = std::time::Instant::now();
        let response = client.get(&format!("http://{addr}/")).await;
        let elapsed = start.elapsed();

        assert!(response.is_err(), "Expected timeout error: {response:?}");
        // Timeout fires at ~200ms; allow generous slack for CI variance.
        assert!(
            elapsed < Duration::from_secs(2),
            "Expected to time out near {:?}, took {elapsed:?}",
            TIMEOUT_CONF.request_timeout,
        );
    }

    /// A request its caller sends itself, as the Lock audit and TRACE bulk POSTs
    /// are, carries the timeout too: the timeout is set on each request, as the
    /// WASM client has none of its own.
    #[tokio::test]
    async fn post_request_times_out_when_server_never_responds() {
        let addr = never_answering_server().await;
        let client = HttpClient::new(TIMEOUT_CONF).expect("Should create HttpClient");

        let start = std::time::Instant::now();
        let err = client
            .post(format!("http://{addr}/bulk"))
            .body("[]")
            .send()
            .await
            .expect_err("a server that never answers must fail the POST");
        let elapsed = start.elapsed();

        assert!(
            err.is_timeout(),
            "the POST must fail by timing out: {err:?}"
        );
        assert!(
            elapsed < Duration::from_secs(2),
            "Expected to time out near {:?}, took {elapsed:?}",
            TIMEOUT_CONF.request_timeout,
        );
    }

    #[tokio::test]
    async fn conditional_get_returns_not_modified_on_304() {
        let mut server = Server::new_async().await;
        let mock = server
            .mock("GET", "/store")
            .match_header("if-none-match", "\"v1\"")
            .with_status(304)
            .expect(1)
            .create_async()
            .await;

        let client = HttpClient::new(HTTP_CONF).expect("client");
        let validators = crate::http::cache_headers::CacheHeadersState {
            etag: Some("\"v1\"".to_string()),
            ..Default::default()
        };
        let url = format!("{}/store", server.url());

        let result = client
            .get_bytes_conditional(&url, &validators)
            .await
            .expect("request");

        assert!(
            matches!(result, super::ConditionalFetch::NotModified { .. }),
            "expected ConditionalFetch::NotModified for a 304 reply to an `If-None-Match: \"v1\"` request, got {result:#?}",
        );
        mock.assert_async().await;
    }

    #[tokio::test]
    async fn conditional_get_captures_refreshed_validators_on_304() {
        // RFC 7234 §4.3.4: a 304 response may carry updated Cache-Control /
        // Expires / ETag / Last-Modified that the cache MUST adopt. The
        // worker uses `fresh_for` to schedule the next tick, so dropping
        // these would make us re-poll on the old (shorter) interval and
        // ignore the server's "you can wait longer now" signal.
        let mut server = Server::new_async().await;
        let mock = server
            .mock("GET", "/store")
            .match_header("if-none-match", "\"v1\"")
            .with_status(304)
            .with_header("etag", "\"v1\"")
            .with_header("cache-control", "max-age=120")
            .expect(1)
            .create_async()
            .await;

        let client = HttpClient::new(HTTP_CONF).expect("client");
        let validators = crate::http::cache_headers::CacheHeadersState {
            etag: Some("\"v1\"".to_string()),
            ..Default::default()
        };
        let url = format!("{}/store", server.url());

        let result = client
            .get_bytes_conditional(&url, &validators)
            .await
            .expect("request");

        match result {
            super::ConditionalFetch::NotModified { validators } => {
                assert_eq!(
                    validators.etag.as_deref(),
                    Some("\"v1\""),
                    "ETag must be preserved on the 304 path so the next conditional GET still has something to send",
                );
                assert_eq!(
                    validators.fresh_for,
                    Some(std::time::Duration::from_secs(120)),
                    "304 with `Cache-Control: max-age=120` must update fresh_for so the worker honors the server's refreshed freshness window",
                );
            },
            super::ConditionalFetch::Modified { bytes, validators } => {
                panic!(
                    "expected ConditionalFetch::NotModified with refreshed validators, got Modified (body={} bytes, validators={validators:?})",
                    bytes.len(),
                )
            },
        }
        mock.assert_async().await;
    }

    #[tokio::test]
    async fn conditional_get_captures_validators_on_200() {
        let mut server = Server::new_async().await;
        let mock = server
            .mock("GET", "/store")
            .with_status(200)
            .with_header("etag", "\"v2\"")
            .with_header("cache-control", "max-age=120")
            .with_body(b"new-body-bytes")
            .expect(1)
            .create_async()
            .await;

        let client = HttpClient::new(HTTP_CONF).expect("client");
        let url = format!("{}/store", server.url());

        let result = client
            .get_bytes_conditional(&url, &CacheHeadersState::default())
            .await
            .expect("request");

        match result {
            super::ConditionalFetch::Modified { bytes, validators } => {
                assert_eq!(
                    bytes,
                    b"new-body-bytes",
                    "200 body must match what the mock served, got {} bytes",
                    bytes.len(),
                );
                assert_eq!(
                    validators.etag.as_deref(),
                    Some("\"v2\""),
                    "ETag from the response headers must be captured for the next conditional GET",
                );
                assert_eq!(
                    validators.fresh_for,
                    Some(std::time::Duration::from_secs(120)),
                    "max-age=120 from `Cache-Control` must populate fresh_for",
                );
            },
            super::ConditionalFetch::NotModified { validators } => {
                panic!(
                    "expected ConditionalFetch::Modified for a 200 reply, got NotModified (validators={validators:?})",
                )
            },
        }
        mock.assert_async().await;
    }

    #[tokio::test]
    async fn conditional_get_sends_if_modified_since() {
        let mut server = Server::new_async().await;
        let mock = server
            .mock("GET", "/store")
            .match_header("if-modified-since", "Sun, 22 May 2026 12:00:00 GMT")
            .with_status(200)
            .with_body(b"x")
            .expect(1)
            .create_async()
            .await;

        let client = HttpClient::new(HTTP_CONF).expect("client");
        let validators = crate::http::cache_headers::CacheHeadersState {
            last_modified: Some("Sun, 22 May 2026 12:00:00 GMT".to_string()),
            ..Default::default()
        };
        let url = format!("{}/store", server.url());

        let _ = client
            .get_bytes_conditional(&url, &validators)
            .await
            .expect("request");
        mock.assert_async().await;
    }

    #[tokio::test]
    async fn head_validators_captures_etag_and_last_modified() {
        let mut server = Server::new_async().await;
        let mock = server
            .mock("HEAD", "/store")
            .with_status(200)
            .with_header("etag", "\"v3\"")
            .with_header("last-modified", "Sun, 22 May 2026 12:00:00 GMT")
            .expect(1)
            .create_async()
            .await;

        let client = HttpClient::new(HTTP_CONF).expect("client");
        let url = format!("{}/store", server.url());

        let outcome = client.head_validators(&url).await.expect("request");
        match outcome {
            super::HeadOutcome::Headers(v) => {
                assert_eq!(v.etag.as_deref(), Some("\"v3\""));
                assert_eq!(
                    v.last_modified.as_deref(),
                    Some("Sun, 22 May 2026 12:00:00 GMT")
                );
                assert!(
                    v.has_validator(),
                    "captured validators must register as a validator pair — ETag={:?}, Last-Modified={:?}",
                    v.etag,
                    v.last_modified,
                );
            },
            super::HeadOutcome::NotSupported => {
                panic!(
                    "expected HeadOutcome::Headers from a 200 response with validators, got NotSupported"
                )
            },
        }
        mock.assert_async().await;
    }

    #[tokio::test]
    async fn head_validators_returns_empty_headers_when_no_validators() {
        let mut server = Server::new_async().await;
        let mock = server
            .mock("HEAD", "/store")
            .with_status(200)
            .expect(1)
            .create_async()
            .await;

        let client = HttpClient::new(HTTP_CONF).expect("client");
        let url = format!("{}/store", server.url());

        let outcome = client.head_validators(&url).await.expect("request");
        match outcome {
            super::HeadOutcome::Headers(v) => {
                assert!(
                    !v.has_validator(),
                    "no ETag, no Last-Modified → has_validator() false"
                );
            },
            super::HeadOutcome::NotSupported => panic!("expected Headers, got NotSupported"),
        }
        mock.assert_async().await;
    }

    #[tokio::test]
    async fn head_validators_405_maps_to_not_supported() {
        let mut server = Server::new_async().await;
        let mock = server
            .mock("HEAD", "/store")
            .with_status(405)
            .expect(1)
            .create_async()
            .await;

        let client = HttpClient::new(HTTP_CONF).expect("client");
        let url = format!("{}/store", server.url());

        let outcome = client.head_validators(&url).await.expect("request");
        assert!(
            matches!(outcome, super::HeadOutcome::NotSupported),
            "HEAD 405 must map to NotSupported so the strategy machine downgrades to PlainGet, got {outcome:#?}",
        );
        mock.assert_async().await;
    }

    #[tokio::test]
    async fn head_validators_501_maps_to_not_supported() {
        let mut server = Server::new_async().await;
        let mock = server
            .mock("HEAD", "/store")
            .with_status(501)
            .expect(1)
            .create_async()
            .await;

        let client = HttpClient::new(HTTP_CONF).expect("client");
        let url = format!("{}/store", server.url());

        let outcome = client.head_validators(&url).await.expect("request");
        assert!(
            matches!(outcome, super::HeadOutcome::NotSupported),
            "HEAD 501 must map to NotSupported so the strategy machine downgrades to PlainGet, got {outcome:#?}",
        );
        mock.assert_async().await;
    }

    /// Any non-success status other than `405` / `501` must produce an error
    /// — NOT `HeadOutcome::Headers(empty)`. Before this gate, a `401` /
    /// `404` / `500` was silently treated as "HEAD returned no useful
    /// validators" and counted toward the strategy `degraded_count`,
    /// conflating server errors with strategy ineffectiveness.
    async fn assert_head_status_propagates_as_error(status: u16) {
        let mut server = Server::new_async().await;
        let mock = server
            .mock("HEAD", "/store")
            .with_status(status.into())
            .expect(1)
            .create_async()
            .await;

        let client = HttpClient::new(HTTP_CONF).expect("client");
        let url = format!("{}/store", server.url());

        let err = client
            .head_validators(&url)
            .await
            .expect_err("expected non-success status to yield an error");
        assert!(
            matches!(err, HttpClientError::Attempt(_))
                && err.status_code().map(|got| got.as_u16()) == Some(status),
            "the probe is sent once and keeps HTTP {status}, got {err:?}"
        );
        mock.assert_async().await;
    }

    #[tokio::test]
    async fn head_validators_401_propagates_as_error() {
        assert_head_status_propagates_as_error(401).await;
    }

    #[tokio::test]
    async fn head_validators_404_propagates_as_error() {
        assert_head_status_propagates_as_error(404).await;
    }

    #[tokio::test]
    async fn head_validators_500_propagates_as_error() {
        assert_head_status_propagates_as_error(500).await;
    }

    /// A `304` must not pass as validators: a matching `ETag` on it would report
    /// the store unchanged and clear the refresh worker's failure streak.
    #[tokio::test]
    async fn head_validators_304_propagates_as_error() {
        assert_head_status_propagates_as_error(304).await;
    }

    #[tokio::test]
    async fn conditional_get_enforces_max_response_size_cap() {
        // Regression test: prior to the cap-routing fix the conditional-GET
        // path read `response.bytes().await` raw, dropping the
        // CEDARLING_HTTP_MAX_RESPONSE_SIZE guard. A hostile upstream returning
        // a multi-GB body could exhaust memory on every refresh tick.
        let mut server = Server::new_async().await;
        // Body larger than the cap we'll configure.
        let big_body = vec![0u8; 4096];
        let mock = server
            .mock("GET", "/store")
            .with_status(200)
            .with_body(big_body)
            .expect(1)
            .create_async()
            .await;

        let conf = HttpClientConfig {
            max_response_size_bytes: Some(1024),
            ..HTTP_CONF
        };
        let client = HttpClient::new(conf).expect("client");
        let url = format!("{}/store", server.url());

        let err = client
            .get_bytes_conditional(&url, &CacheHeadersState::default())
            .await
            .expect_err("body over the cap must surface as an error, not be silently buffered");
        assert!(
            matches!(
                err,
                HttpClientError::ReadBody {
                    error: crate::http::ReadBodyError::TooLarge { limit: 1024, .. },
                    ..
                }
            ),
            "cap-exceeded must surface as a TooLarge read error, got: {err:?}",
        );
        mock.assert_async().await;
    }
}
