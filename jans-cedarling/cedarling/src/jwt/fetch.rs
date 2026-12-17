// This software is available under the Apache-2.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2024, Gluu, Inc.

use crate::{
    common::issuer_utils::IssClaim,
    http::{HttpClient, HttpClientError, cache_headers::CacheHeadersState},
};

use super::key_service::JwkSet;
use super::status_list::{StatusListJwtStr, StatusListUri};
use async_trait::async_trait;
use chrono::Utc;
use reqwest::header::ToStrError;
use serde::{Deserialize, Deserializer, de};
use std::time::Duration;
use url::Url;

// async_traits are Send by default but wasm-bindgen doesn't support those
// so we opt out of it for the wasm bindings to compile.
//
// see this relevant discussion: https://github.com/rustwasm/wasm-bindgen/issues/2409
#[cfg_attr(not(any(target_arch = "wasm32", target_arch = "wasm64")), async_trait)]
#[cfg_attr(any(target_arch = "wasm32", target_arch = "wasm64"), async_trait(?Send))]
pub(super) trait GetFromUrl<T: for<'de> serde::Deserialize<'de>> {
    /// Send a get request to receive the resource from a URL
    async fn get_from_url(url: &Url, client: &HttpClient) -> Result<T, HttpError> {
        require_secure_url(url)?;

        // add delay to simulate network latency and test async behavior
        // it would be great to implement delay in mock server, but mockito doesn't support it.
        #[cfg(test)]
        {
            use std::time::Duration;
            use tokio::time::sleep;

            sleep(Duration::from_millis(1)).await;
        }

        let result = client
            .get_json::<T>(url.as_str())
            .await
            .map_err(HttpError::Request)?;

        Ok(result)
    }
}

/// Returns `Ok(())` if `url` is safe to fetch from a JWT-validation context.
///
/// "Safe" means either `https`, or `http` pointed at a loopback address
/// (`localhost`, `127.0.0.1`, `::1`)
pub(super) fn require_secure_url(url: &Url) -> Result<(), HttpError> {
    if crate::http::is_secure_transport(url) {
        return Ok(());
    }

    Err(HttpError::InsecureScheme {
        url: url.to_string(),
        scheme: url.scheme().to_string(),
    })
}

#[derive(Deserialize, Clone)]
pub(super) struct OpenIdConfig {
    pub issuer: IssClaim,
    #[serde(deserialize_with = "deserialize_url")]
    pub jwks_uri: Url,
    #[serde(deserialize_with = "deserialize_opt_status_list_uri", default)]
    pub status_list_endpoint: Option<StatusListUri>,
}

fn deserialize_url<'de, D>(deserializer: D) -> Result<Url, D::Error>
where
    D: Deserializer<'de>,
{
    let url_str = String::deserialize(deserializer)?;
    let url = Url::parse(&url_str)
        .map_err(|e| de::Error::custom(format!("invalid url '{url_str}': {e}")))?;
    Ok(url)
}

fn deserialize_opt_status_list_uri<'de, D>(
    deserializer: D,
) -> Result<Option<StatusListUri>, D::Error>
where
    D: Deserializer<'de>,
{
    Option::<String>::deserialize(deserializer)?
        .map(|written| {
            StatusListUri::parse(written.clone())
                .map_err(|e| de::Error::custom(format!("invalid url '{written}': {e}")))
        })
        .transpose()
}

impl GetFromUrl<OpenIdConfig> for OpenIdConfig {}

impl GetFromUrl<JwkSet> for JwkSet {}

/// A fetched JWKS plus the server's refresh-timing hint.
pub(super) struct JwksFetch {
    pub keys: JwkSet,
    /// How long the response is fresh, as a scheduling hint — derived from
    /// `Cache-Control: max-age` (or `Expires − Date`) minus the `Age` header
    /// (RFC 9111 §4.2.3). `None` when the server gave no usable hint, including when
    /// `no-cache`/`no-store` suppresses it.
    pub fresh_for: Option<Duration>,
}

impl JwkSet {
    pub(super) async fn get_from_url_with_freshness(
        url: &Url,
        client: &HttpClient,
    ) -> Result<JwksFetch, HttpError> {
        require_secure_url(url)?;

        let response = client
            .get_with_retry(url.as_str())
            .await
            .map_err(HttpError::Request)?;

        // One Age-aware, multi-line-safe freshness computation shared with the
        // policy-store refresh worker (see `http::cache_headers`).
        let fresh_for = CacheHeadersState::from_headers(response.headers(), Utc::now()).fresh_for;

        // Read the body with the configured size cap so a hostile JWKS endpoint
        // can't OOM the backend with an oversized response.
        let bytes = client
            .read_response_capped(response)
            .await
            .map_err(HttpError::Request)?;
        let keys: JwkSet =
            serde_json::from_slice(&bytes).map_err(HttpError::JsonDeserializeBytes)?;

        Ok(JwksFetch { keys, fresh_for })
    }
}

// NOTE: we cant use the async_trait here since this is called from another async
// function which requires this to be Send.
impl StatusListJwtStr {
    pub(super) async fn get_from_url(url: &Url, client: &HttpClient) -> Result<Self, HttpError> {
        require_secure_url(url)?;

        let response = client
            .get_with_retry_with(url.as_str(), |b| {
                b.header("Accept", "application/statuslist+jwt")
            })
            .await
            .map_err(HttpError::Request)?;

        if let Some(content_type) = response.headers().get("Content-Type") {
            let content_type = content_type
                .to_str()
                .map_err(|e| HttpError::InvalidHeader("Content-Type".to_string(), e))?;
            if content_type != "application/statuslist+jwt" {
                return Err(HttpError::Unsupported(format!(
                    "got unsupported status list type, '{0}', from '{1}'. Cedarling currently only supports 'application/statuslist+jwt'",
                    content_type,
                    url.as_str(),
                )));
            }
        }

        let bytes = client
            .read_response_capped(response)
            .await
            .map_err(HttpError::Request)?;
        let status_list_jwt = String::from_utf8(bytes).map_err(HttpError::InvalidUtf8)?;

        Ok(StatusListJwtStr::new(status_list_jwt))
    }
}

#[derive(Debug, thiserror::Error)]
pub(crate) enum HttpError {
    #[error("HTTP request failed: {0}")]
    Request(#[from] HttpClientError),
    #[error("failed to deserialize response body bytes as JSON: {0}")]
    JsonDeserializeBytes(#[source] serde_json::Error),
    #[error("response body is not valid UTF-8: {0}")]
    InvalidUtf8(#[source] std::string::FromUtf8Error),
    #[error("the value of the '{0}' header is invalid: {1}")]
    InvalidHeader(String, ToStrError),
    #[error("{0}")]
    Unsupported(String),
    #[error(
        "refusing to fetch '{url}' over insecure scheme '{scheme}'; \
         JWT validation requires https (loopback http is allowed)"
    )]
    InsecureScheme { url: String, scheme: String },
}

#[cfg(test)]
mod tests {
    use super::{HttpError, OpenIdConfig, require_secure_url};
    use serde_json::json;
    use url::Url;

    fn discovery(status_list_endpoint: &str) -> serde_json::Result<OpenIdConfig> {
        serde_json::from_value(json!({
            "issuer": "https://idp.example.com",
            "jwks_uri": "https://idp.example.com/jwks",
            "status_list_endpoint": status_list_endpoint,
        }))
    }

    /// A status list's `sub` and a token's `uri` are compared with the
    /// `status_list_endpoint` as the discovery document writes it, which parsing
    /// would normalize.
    #[test]
    fn status_list_endpoint_keeps_its_written_form() {
        let written = "HTTPS://IDP.EXAMPLE.COM:443/statuslist/./1";
        let endpoint = discovery(written)
            .expect("a valid discovery document")
            .status_list_endpoint
            .expect("the discovery document has a status_list_endpoint");

        assert_eq!(endpoint.as_str(), written, "the written form is kept");
        assert_eq!(
            endpoint.url().as_str(),
            "https://idp.example.com/statuslist/1",
            "the list is fetched from the parsed URL"
        );
    }

    #[test]
    fn invalid_status_list_endpoint_is_refused() {
        let err = discovery("not a url")
            .err()
            .expect("the endpoint is not a URL");
        assert!(
            err.to_string().starts_with("invalid url 'not a url':"),
            "the error names the invalid endpoint, got: {err}"
        );
    }

    #[test]
    fn allows_https() {
        let url = Url::parse("https://idp.example.com/.well-known/openid-configuration").unwrap();
        assert!(require_secure_url(&url).is_ok());
    }

    #[test]
    fn allows_http_loopback_hosts() {
        for raw in [
            "http://localhost/.well-known/openid-configuration",
            "http://localhost:8080/jwks",
            "http://127.0.0.1:1234/jwks",
            "http://[::1]:1234/jwks",
        ] {
            let url = Url::parse(raw).unwrap();
            assert!(
                require_secure_url(&url).is_ok(),
                "expected loopback url to be allowed: {raw}"
            );
        }
    }

    #[test]
    fn rejects_plain_http_to_remote_host() {
        let url = Url::parse("http://idp.example.com/.well-known/openid-configuration").unwrap();
        let err = require_secure_url(&url).expect_err("expected http remote to be rejected");
        match err {
            HttpError::InsecureScheme { scheme, .. } => assert_eq!(scheme, "http"),
            other => panic!("expected InsecureScheme, got {other:?}"),
        }
    }

    #[test]
    fn rejects_non_http_schemes() {
        let url = Url::parse("ftp://idp.example.com/jwks").unwrap();
        let err = require_secure_url(&url).expect_err("expected ftp to be rejected");
        match err {
            HttpError::InsecureScheme { scheme, .. } => assert_eq!(scheme, "ftp"),
            other => panic!("expected InsecureScheme, got {other:?}"),
        }
    }
}
