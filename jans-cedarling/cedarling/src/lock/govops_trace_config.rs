// This software is available under the Apache-2.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2024, Gluu, Inc.

//! The `.well-known/govops-trace-configuration` document, where Lock publishes
//! its TRACE endpoints apart from `lock-server-configuration`.

use serde::Deserialize;

use super::lock_config::Url;
use crate::http::{HttpClient, HttpClientError};

const DOCUMENT: &str = "govops-trace-configuration";

#[derive(Debug, Deserialize, PartialEq)]
pub(super) struct GovOpsTraceConfig {
    /// Empty when TRACE is disabled in Lock.
    #[serde(default)]
    audit: TraceAudit,
}

#[derive(Debug, Default, Deserialize, PartialEq)]
struct TraceAudit {
    /// Already the bulk path, so no `/bulk` is appended.
    #[serde(rename = "trace_bulk_endpoint", default)]
    bulk: Option<Url>,
}

#[derive(Debug, thiserror::Error)]
pub(super) enum GetGovOpsTraceConfigError {
    #[error("cannot resolve govops-trace-configuration next to the Lock config URI")]
    Uri(#[source] url::ParseError),
    #[error(transparent)]
    Request(HttpClientError),
}

impl GetGovOpsTraceConfigError {
    /// Whether asking again later may find the document, as after a Lock restart.
    pub(super) fn is_transient(&self) -> bool {
        match self {
            Self::Uri(_) => false,
            Self::Request(err) => err.is_transient(),
        }
    }
}

impl GovOpsTraceConfig {
    /// Lock serves this document next to `lock-server-configuration` in each layout:
    /// `/.well-known/`, `/jans-lock/.well-known/` and `/jans-lock/api/v1/`.
    pub(super) fn uri(lock_config_uri: &url::Url) -> Result<url::Url, url::ParseError> {
        lock_config_uri.join(DOCUMENT)
    }

    /// Tried once: TRACE is optional, so a missing document must not hold startup.
    pub(super) async fn get(
        lock_config_uri: &url::Url,
        http_client: &HttpClient,
    ) -> Result<Self, GetGovOpsTraceConfigError> {
        let uri = Self::uri(lock_config_uri).map_err(GetGovOpsTraceConfigError::Uri)?;
        http_client
            .get_json_once(uri.as_str())
            .await
            .map_err(GetGovOpsTraceConfigError::Request)
    }

    pub(super) fn trace_bulk(&self) -> Option<&url::Url> {
        self.audit.bulk.as_ref().map(AsRef::as_ref)
    }
}

#[cfg(test)]
mod tests {
    use serde_json::json;

    use super::GovOpsTraceConfig;

    fn parse(src: serde_json::Value) -> GovOpsTraceConfig {
        serde_json::from_value(src).expect("a govops-trace-configuration document")
    }

    #[test]
    fn uri_is_next_to_the_lock_config_uri_in_each_lock_layout() {
        for (lock_config, govops) in [
            (
                "https://lock.example.com/.well-known/lock-server-configuration",
                "https://lock.example.com/.well-known/govops-trace-configuration",
            ),
            (
                "https://lock.example.com/jans-lock/.well-known/lock-server-configuration",
                "https://lock.example.com/jans-lock/.well-known/govops-trace-configuration",
            ),
            (
                "https://lock.example.com/jans-lock/api/v1/configuration",
                "https://lock.example.com/jans-lock/api/v1/govops-trace-configuration",
            ),
            (
                "https://lock.example.com:8443/.well-known/lock-server-configuration?x=1#y",
                "https://lock.example.com:8443/.well-known/govops-trace-configuration",
            ),
        ] {
            let lock_config: url::Url = lock_config.parse().expect("a valid Lock config URI");
            let uri = GovOpsTraceConfig::uri(&lock_config).expect("an https base resolves");
            assert_eq!(
                uri.as_str(),
                govops,
                "for the Lock config URI {lock_config}"
            );
        }
    }

    #[test]
    fn trace_bulk_endpoint_is_taken_as_is() {
        let config = parse(json!({
            "version": "1.0",
            "issuer": "lock.example.com",
            "audit": {
                "trace_endpoint": "https://lock.example.com/jans-lock/api/v1/audit/trace",
                "trace_bulk_endpoint": "https://lock.example.com/jans-lock/api/v1/audit/trace/bulk",
            },
        }));
        assert_eq!(
            config.trace_bulk().map(url::Url::as_str),
            Some("https://lock.example.com/jans-lock/api/v1/audit/trace/bulk"),
            "Lock already publishes the bulk path, so no second `/bulk` is appended"
        );
    }

    #[test]
    fn invalid_endpoint_error_keeps_the_reason_without_the_input() {
        let err = serde_json::from_value::<GovOpsTraceConfig>(json!({
            "audit": {
                "trace_bulk_endpoint": "https://user:s3cret@lock.example.com:99999/bulk?token=abc",
            },
        }))
        .expect_err("a port over 65535 is not a valid URL");
        let message = err.to_string();
        assert!(
            !message.contains("s3cret")
                && !message.contains("token=abc")
                && !message.contains("user"),
            "the error must not echo the published value, got {message}"
        );
        assert!(
            message.contains("invalid port number"),
            "the error should keep the parse reason, got {message}"
        );
    }

    #[test]
    fn lock_with_trace_disabled_publishes_no_endpoint() {
        for src in [
            json!({"version": "1.0", "issuer": "lock.example.com", "audit": {}}),
            json!({"version": "1.0", "issuer": "lock.example.com"}),
        ] {
            assert_eq!(
                parse(src.clone()).trace_bulk(),
                None,
                "an empty or missing `audit` has no endpoint: {src}"
            );
        }
    }
}
