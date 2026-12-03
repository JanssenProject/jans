// This software is available under the Apache-2.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2024, Gluu, Inc.

// to avoid a lot of `cfg` macros
#![allow(unused_imports)]

use std::collections::{HashMap, HashSet};
use std::env;
use std::fmt::Display;
use std::fs;
use std::num::NonZeroUsize;
use std::path::Path;
use std::str::FromStr;
use std::time::Duration;

use super::authorization_config::AuthorizationConfig;
use super::raw_config::LoggerType;
use super::trace_config::build_trace_config;
use super::{
    BootstrapConfig, BootstrapConfigLoadingError, JwtConfig, LogConfig, LogTtl, LogTypeConfig,
    MemoryLogConfig, PolicyStoreConfig, PolicyStoreSignature, PolicyStoreSource, SigstoreMode,
    SigstoreSigner,
};
use super::{BootstrapConfigRaw, LockServiceConfig};
use crate::HttpClientConfig;
use crate::context_data_api::DataStoreConfig;
use crate::jwt_config::{TrustedIssuerLoaderConfig, TrustedIssuerLoaderTypeRaw, WorkersCount};
use crate::log::{LogLevel, StdOutLoggerMode};
use jsonwebtoken::Algorithm;
use serde::{Deserialize, Deserializer, Serialize};

impl BootstrapConfig {
    /// Construct `BootstrapConfig` from environment variables and `BootstrapConfigRaw` config.
    /// Environment variables have bigger priority.
    //
    // Simple implementation that map input structure to JSON map
    // and map environment variables with prefix `CEDARLING_` to JSON map. And merge it.
    #[cfg(not(target_arch = "wasm32"))]
    pub fn from_raw_config_and_env(
        raw: Option<BootstrapConfigRaw>,
    ) -> Result<Self, BootstrapConfigLoadingError> {
        let config_raw = BootstrapConfigRaw::from_raw_config_and_env(raw)?;
        Self::from_raw_config(&config_raw)
    }

    /// Construct an instance from [`BootstrapConfigRaw`]
    pub fn from_raw_config(raw: &BootstrapConfigRaw) -> Result<Self, BootstrapConfigLoadingError> {
        let lock_config = raw.lock.is_enabled().then(|| raw.try_into()).transpose()?;

        // Decode LogCofig
        let log_config = LogConfig {
            log_type: resolve_log_type(raw)?,
            log_level: raw.log_level,
        };

        let policy_store_config = build_policy_store_config(raw)?;
        let trace_config = build_trace_config(raw, &policy_store_config.source)?;

        // Load the jwks from a local file
        let jwks = raw
            .local_jwks
            .as_ref()
            .map(|path| {
                fs::read_to_string(path).map_err(|e| {
                    BootstrapConfigLoadingError::LoadLocalJwks(path.clone(), e.to_string())
                })
            })
            .transpose()?;

        // JWT Config
        let jwt_config = JwtConfig {
            jwks,
            jwt_sig_validation: raw.jwt_sig_validation.into(),
            jwt_status_validation: raw.jwt_status_validation.into(),
            signature_algorithms_supported: raw.jwt_signature_algorithms_supported.clone(),
            token_cache_max_ttl_secs: raw.token_cache_max_ttl,
            token_cache_capacity: raw.token_cache_capacity,
            token_cache_earliest_expiration_eviction: raw.token_cache_earliest_expiration_eviction,
            trusted_issuer_loader: raw
                .trusted_issuer_loader_type
                .to_config(raw.trusted_issuer_loader_workers),
            jwks_refresh_interval: raw.jwks_refresh_interval,
            jwks_refresh_min_interval: raw.jwks_refresh_min_interval,
            status_list_refresh_interval_max: raw.status_list_refresh_interval_max,
        };

        let authorization_config = AuthorizationConfig {
            decision_log_default_jwt_id: raw.decision_log_default_jwt_id.clone(),
            strict_schema_validation: raw.strict_schema_validation.into(),
            custom_token_processor_timeout_millis: raw.custom_token_processor_timeout_millis,
            metrics_collection: raw.metrics_collection.into(),
        };

        // Build `DataStoreConfig` from raw config, using defaults if not specified
        let data_store_config = build_data_store_config(raw);

        let http_client_config = HttpClientConfig {
            max_retries: raw.http_client_request_max_retries,
            retry_delay: Duration::from_secs(raw.http_client_request_retry_delay),
            #[cfg(not(target_arch = "wasm32"))]
            request_timeout: Duration::from_secs(raw.http_client_request_timeout),
            // `0` is the documented "no cap" sentinel.
            max_response_size_bytes: match raw.http_client_max_response_size_bytes {
                0 => None,
                n => Some(n),
            },
        };

        Ok(Self {
            application_name: raw.application_name.clone(),
            log_config,
            policy_store_config,
            jwt_config,
            authorization_config,
            lock_config,
            max_default_entities: raw.max_default_entities,
            data_store_config,
            http_client_config,
            trace_config,
        })
    }
}

/// Build [`PolicyStoreConfig`] from the three mutually-exclusive raw source
/// fields (`CEDARLING_POLICY_STORE_LOCAL`, `_URI`, `_LOCAL_FN`).
/// Returns an error if none or more than one are set
fn build_policy_store_config(
    raw: &BootstrapConfigRaw,
) -> Result<PolicyStoreConfig, BootstrapConfigLoadingError> {
    let source = match (
        raw.local_policy_store.clone(),
        raw.policy_store_uri.clone(),
        raw.policy_store_local_fn.clone(),
        raw.policy_store_cjar_url.clone(),
    ) {
        // Case: no policy store provided
        (None, None, None, None) => return Err(BootstrapConfigLoadingError::MissingPolicyStore),
        // Case: get the policy store from an inline string (YAML supported for test suites; legacy JSON rejected)
        (Some(policy_store), None, None, None) => {
            let trimmed = policy_store.trim();
            if trimmed.is_empty() {
                return Err(BootstrapConfigLoadingError::MissingPolicyStore);
            }
            if crate::common::policy_store::is_json_content(&policy_store) {
                return Err(BootstrapConfigLoadingError::LegacyJsonNotSupported);
            }
            PolicyStoreSource::Yaml(policy_store)
        },
        // Case: get the policy store from a URI
        (None, Some(policy_store_uri), None, None) => PolicyStoreSource::Uri(policy_store_uri),
        // Case: get the policy store from a CjarUrl
        (None, None, None, Some(policy_store_cjar_url)) => {
            PolicyStoreSource::CjarUrl(policy_store_cjar_url)
        },
        // Case: get the policy store from a local file or directory
        (None, None, Some(raw_path), None) => {
            let path = Path::new(&raw_path);
            if path.is_dir() {
                PolicyStoreSource::Directory(path.into())
            } else {
                let file_ext = path
                    .extension()
                    .and_then(|ext| ext.to_str())
                    .map(str::to_lowercase);
                match file_ext.as_deref() {
                    Some("json") => {
                        return Err(BootstrapConfigLoadingError::LegacyJsonNotSupported);
                    },
                    Some("yaml" | "yml") => PolicyStoreSource::FileYaml(path.into()),
                    Some("cjar") => PolicyStoreSource::CjarFile(path.into()),
                    _ => {
                        return Err(
                            BootstrapConfigLoadingError::UnsupportedPolicyStoreFileFormat(raw_path),
                        );
                    },
                }
            }
        },
        // Case: multiple policy stores were set
        _ => return Err(BootstrapConfigLoadingError::ConflictingPolicyStores),
    };

    let signature = build_policy_store_signature(raw)?;
    Ok(PolicyStoreConfig {
        source,
        refresh_interval_secs: raw.policy_store_refresh_interval_secs,
        max_file_size: raw.policy_store_max_file_size,
        signature,
    })
}

/// Build the Sigstore check; `enforce` needs a signer. The loader checks the source.
fn build_policy_store_signature(
    raw: &BootstrapConfigRaw,
) -> Result<PolicyStoreSignature, BootstrapConfigLoadingError> {
    if raw.policy_store_sigstore_mode == SigstoreMode::Disabled {
        return Ok(PolicyStoreSignature::Disabled);
    }
    // A blank value would never match a certificate, so treat it as unset.
    let required = |value: &Option<String>, property| {
        value.clone().filter(|v| !v.trim().is_empty()).ok_or(
            BootstrapConfigLoadingError::MissingSigstoreProperty(property),
        )
    };
    let cert_identity = required(
        &raw.policy_store_sigstore_cert_identity,
        "CEDARLING_POLICY_STORE_SIGSTORE_CERT_IDENTITY",
    )?;
    let cert_oidc_issuer = required(
        &raw.policy_store_sigstore_cert_oidc_issuer,
        "CEDARLING_POLICY_STORE_SIGSTORE_CERT_OIDC_ISSUER",
    )?;
    Ok(PolicyStoreSignature::Enforce(SigstoreSigner {
        cert_identity,
        cert_oidc_issuer,
        bundle_uri: raw.policy_store_sigstore_bundle_uri.clone(),
    }))
}

/// Build `DataStoreConfig` from raw config fields.
/// Uses default values for any fields that are not specified.
fn build_data_store_config(raw: &BootstrapConfigRaw) -> DataStoreConfig {
    let defaults = DataStoreConfig::default();

    DataStoreConfig {
        max_entries: raw.data_store_max_entries.unwrap_or(defaults.max_entries),
        max_entry_size: raw
            .data_store_max_entry_size
            .unwrap_or(defaults.max_entry_size),
        default_ttl: raw
            .data_store_default_ttl
            .map(std::time::Duration::from_secs)
            .or(defaults.default_ttl),
        max_ttl: raw
            .data_store_max_ttl
            .map(std::time::Duration::from_secs)
            .or(defaults.max_ttl),
        enable_metrics: raw
            .data_store_enable_metrics
            .unwrap_or(defaults.enable_metrics),
        memory_alert_threshold: raw
            .data_store_memory_alert_threshold
            .unwrap_or(defaults.memory_alert_threshold),
    }
}

/// Helper function to resolve log type from raw config
fn resolve_log_type(
    raw_config: &BootstrapConfigRaw,
) -> Result<LogTypeConfig, BootstrapConfigLoadingError> {
    let log_type_config = match raw_config.log_type {
        LoggerType::Off => LogTypeConfig::Off,
        LoggerType::Memory => LogTypeConfig::Memory(MemoryLogConfig {
            log_ttl: raw_config
                .log_ttl
                .map(LogTtl::from_secs)
                .ok_or(BootstrapConfigLoadingError::MissingLogTTL)?,
            max_item_size: raw_config.log_max_item_size,
            max_items: raw_config.log_max_items,
        }),
        LoggerType::StdOut => {
            let std_out_logger_conf = match raw_config.stdout_mode {
                // WASM does not support async
                #[cfg(not(target_arch = "wasm32"))]
                super::log_config::StdOutMode::Async => StdOutLoggerMode::Async {
                    timeout_millis: raw_config.stdout_timeout_millis,
                    buffer_limit: raw_config.stdout_buffer_limit,
                },
                super::log_config::StdOutMode::Immediate => StdOutLoggerMode::Immediate,
            };
            LogTypeConfig::StdOut(std_out_logger_conf)
        },
    };
    Ok(log_type_config)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::common::policy_store::archive_handler::ArchiveLimits;

    /// Minimal config body; a policy store source is required, and the inline
    /// YAML source keeps these tests off the filesystem and network. Inline
    /// JSON is rejected as a legacy policy store, so the value must be YAML.
    fn raw_config_json(extra: &str) -> String {
        format!(
            r#"{{
                "CEDARLING_APPLICATION_NAME": "test",
                "CEDARLING_POLICY_STORE_LOCAL": "cedar_version: v4.0.0\npolicy_stores: {{}}"
                {extra}
            }}"#
        )
    }

    fn decode(extra: &str) -> BootstrapConfig {
        let raw: BootstrapConfigRaw = serde_json::from_str(&raw_config_json(extra))
            .expect("raw bootstrap config should deserialize");
        BootstrapConfig::try_from(raw).expect("raw config should decode")
    }

    #[test]
    fn archive_cap_does_not_move_the_http_cap() {
        // The two caps bound different memory (decompressed output vs. buffered
        // response body), so tuning the archive cap must leave every other
        // HTTP fetch on its own default.
        let http_default = Some(HttpClientConfig::DEFAULT_MAX_RESPONSE_SIZE_BYTES);

        let neither = decode("");
        assert_eq!(
            neither.http_client_config.max_response_size_bytes, http_default,
            "With neither property set the HTTP cap must use its own default"
        );
        assert_eq!(
            neither.policy_store_config.max_file_size,
            ArchiveLimits::DEFAULT_MAX_ENTRY_SIZE,
            "With neither property set the archive cap must use its own default"
        );

        let small = decode(r#", "CEDARLING_POLICY_STORE_MAX_FILE_SIZE": 4096"#);
        assert_eq!(
            small.http_client_config.max_response_size_bytes, http_default,
            "A small archive cap must not shrink unrelated HTTP responses"
        );
        assert_eq!(
            small.policy_store_config.max_file_size, 4096,
            "The archive cap must carry the configured value"
        );

        let disabled = decode(r#", "CEDARLING_POLICY_STORE_MAX_FILE_SIZE": 0"#);
        assert_eq!(
            disabled.http_client_config.max_response_size_bytes, http_default,
            "Disabling the archive cap must not remove the HTTP cap"
        );
    }

    #[test]
    fn http_cap_does_not_move_the_archive_cap() {
        let explicit = decode(
            r#", "CEDARLING_POLICY_STORE_MAX_FILE_SIZE": 4096,
                "CEDARLING_HTTP_MAX_RESPONSE_SIZE_BYTES": 8192"#,
        );
        assert_eq!(
            explicit.http_client_config.max_response_size_bytes,
            Some(8192),
            "An explicit HTTP cap must be used as given"
        );
        assert_eq!(
            explicit.policy_store_config.max_file_size, 4096,
            "An explicit HTTP cap must not disturb the archive cap"
        );

        let disabled = decode(
            r#", "CEDARLING_POLICY_STORE_MAX_FILE_SIZE": 4096,
                "CEDARLING_HTTP_MAX_RESPONSE_SIZE_BYTES": 0"#,
        );
        assert_eq!(
            disabled.http_client_config.max_response_size_bytes, None,
            "An explicit 0 must disable the HTTP cap"
        );
        assert_eq!(
            disabled.policy_store_config.max_file_size, 4096,
            "Disabling the HTTP cap must leave the archive cap enforced"
        );
    }

    #[test]
    fn max_file_size_is_honored_from_json_and_yaml() {
        // Env is covered by the `raw_config` tests; these two are the remaining
        // documented input formats.
        let from_json = BootstrapConfig::load_from_json(&raw_config_json(
            r#", "CEDARLING_POLICY_STORE_MAX_FILE_SIZE": 512"#,
        ))
        .expect("JSON bootstrap config should load");
        assert_eq!(
            from_json.policy_store_config.max_file_size, 512,
            "The policy store cap must be honored from JSON"
        );

        let yaml = concat!(
            "CEDARLING_APPLICATION_NAME: test\n",
            "CEDARLING_POLICY_STORE_LOCAL: 'cedar_version: v4.0.0'\n",
            "CEDARLING_POLICY_STORE_MAX_FILE_SIZE: 512\n",
        );
        let raw: BootstrapConfigRaw =
            serde_saphyr::from_str(yaml).expect("YAML bootstrap config should deserialize");
        let from_yaml = BootstrapConfig::try_from(raw).expect("YAML config should decode");
        assert_eq!(
            from_yaml.policy_store_config.max_file_size, 512,
            "The policy store cap must be honored from YAML"
        );
    }

    #[test]
    fn max_file_size_is_honored_from_a_string_valued_env_var() {
        // Env vars always arrive as strings, so the numeric properties go
        // through `deserialize_or_parse_string_as_json`.
        let config = decode(r#", "CEDARLING_POLICY_STORE_MAX_FILE_SIZE": "4096""#);

        assert_eq!(
            config.policy_store_config.max_file_size, 4096,
            "A string-valued cap must parse to the same number"
        );
    }

    #[test]
    fn log_ttl_of_zero_is_raised_to_one_second() {
        // A number from JSON or YAML, and a string from an env var.
        for ttl in ["0", r#""0""#] {
            let config = decode(&format!(
                r#", "CEDARLING_LOG_TYPE": "memory", "CEDARLING_LOG_TTL": {ttl}"#
            ));

            assert!(
                matches!(
                    config.log_config.log_type,
                    LogTypeConfig::Memory(MemoryLogConfig { log_ttl, .. })
                        if log_ttl.as_duration() == chrono::Duration::seconds(1)
                ),
                "a log TTL of {ttl} must load as 1 second, got {:?}",
                config.log_config.log_type
            );
        }
    }

    #[test]
    fn log_ttl_above_ten_years_is_capped() {
        let config = decode(&format!(
            r#", "CEDARLING_LOG_TYPE": "memory", "CEDARLING_LOG_TTL": {}"#,
            u64::MAX
        ));

        let ten_years = chrono::Duration::seconds(crate::common::MAX_TTL_SECS);
        assert!(
            matches!(
                config.log_config.log_type,
                LogTypeConfig::Memory(MemoryLogConfig { log_ttl, .. })
                    if log_ttl.as_duration() == ten_years
            ),
            "u64::MAX must load as the capped 10-year TTL, got {:?}",
            config.log_config.log_type
        );
    }

    fn decode_cjar_url(extra: &str) -> Result<BootstrapConfig, BootstrapConfigLoadingError> {
        let json = format!(
            r#"{{
                "CEDARLING_APPLICATION_NAME": "test",
                "CEDARLING_POLICY_STORE_CJAR_URL": "https://example.com/store.cjar"
                {extra}
            }}"#
        );
        let raw: BootstrapConfigRaw = serde_json::from_str(&json)
            .map_err(|e| BootstrapConfigLoadingError::DecodingJSON(e.to_string()))?;
        BootstrapConfig::try_from(raw)
    }

    const SIGNER: &str = r#",
        "CEDARLING_POLICY_STORE_SIGSTORE_MODE": "enforce",
        "CEDARLING_POLICY_STORE_SIGSTORE_CERT_IDENTITY": "signer@example.com",
        "CEDARLING_POLICY_STORE_SIGSTORE_CERT_OIDC_ISSUER": "https://accounts.google.com""#;

    #[test]
    fn sigstore_is_disabled_by_default() {
        let config = decode_cjar_url("").expect("config without sigstore properties decodes");
        assert_eq!(
            config.policy_store_config.signature,
            PolicyStoreSignature::Disabled,
            "signature check must be off unless enabled"
        );
    }

    #[test]
    fn sigstore_enforce_decodes_signer() {
        let config = decode_cjar_url(SIGNER).expect("enforce with signer decodes");
        assert_eq!(
            config.policy_store_config.signature,
            PolicyStoreSignature::Enforce(SigstoreSigner {
                cert_identity: "signer@example.com".to_string(),
                cert_oidc_issuer: "https://accounts.google.com".to_string(),
                bundle_uri: None,
            }),
            "enforce must carry the configured signer"
        );

        let config = decode_cjar_url(&format!(
            r#"{SIGNER}, "CEDARLING_POLICY_STORE_SIGSTORE_BUNDLE_URI": "https://example.com/b.json""#
        ))
        .expect("enforce with bundle URI decodes");
        assert!(
            matches!(
                config.policy_store_config.signature,
                PolicyStoreSignature::Enforce(SigstoreSigner { bundle_uri: Some(ref uri), .. })
                    if uri == "https://example.com/b.json"
            ),
            "bundle URI override must be kept"
        );
    }

    #[test]
    fn sigstore_enforce_requires_signer() {
        let err = decode_cjar_url(r#", "CEDARLING_POLICY_STORE_SIGSTORE_MODE": "enforce""#)
            .expect_err("enforce without identity must fail");
        assert!(
            matches!(
                err,
                BootstrapConfigLoadingError::MissingSigstoreProperty(
                    "CEDARLING_POLICY_STORE_SIGSTORE_CERT_IDENTITY"
                )
            ),
            "expected missing identity, got {err:?}"
        );

        let err = decode_cjar_url(
            r#", "CEDARLING_POLICY_STORE_SIGSTORE_MODE": "enforce",
                "CEDARLING_POLICY_STORE_SIGSTORE_CERT_IDENTITY": "signer@example.com""#,
        )
        .expect_err("enforce without issuer must fail");
        assert!(
            matches!(
                err,
                BootstrapConfigLoadingError::MissingSigstoreProperty(
                    "CEDARLING_POLICY_STORE_SIGSTORE_CERT_OIDC_ISSUER"
                )
            ),
            "expected missing issuer, got {err:?}"
        );
    }

    #[test]
    fn sigstore_enforce_rejects_blank_signer() {
        let err = decode_cjar_url(
            r#", "CEDARLING_POLICY_STORE_SIGSTORE_MODE": "enforce",
                "CEDARLING_POLICY_STORE_SIGSTORE_CERT_IDENTITY": "   ",
                "CEDARLING_POLICY_STORE_SIGSTORE_CERT_OIDC_ISSUER": "https://accounts.google.com""#,
        )
        .expect_err("a blank identity must fail");
        assert!(
            matches!(
                err,
                BootstrapConfigLoadingError::MissingSigstoreProperty(
                    "CEDARLING_POLICY_STORE_SIGSTORE_CERT_IDENTITY"
                )
            ),
            "expected missing identity, got {err:?}"
        );

        let err = decode_cjar_url(
            r#", "CEDARLING_POLICY_STORE_SIGSTORE_MODE": "enforce",
                "CEDARLING_POLICY_STORE_SIGSTORE_CERT_IDENTITY": "signer@example.com",
                "CEDARLING_POLICY_STORE_SIGSTORE_CERT_OIDC_ISSUER": "\t""#,
        )
        .expect_err("a blank issuer must fail");
        assert!(
            matches!(
                err,
                BootstrapConfigLoadingError::MissingSigstoreProperty(
                    "CEDARLING_POLICY_STORE_SIGSTORE_CERT_OIDC_ISSUER"
                )
            ),
            "expected missing issuer, got {err:?}"
        );
    }

    #[test]
    fn sigstore_rejects_unknown_mode() {
        decode_cjar_url(r#", "CEDARLING_POLICY_STORE_SIGSTORE_MODE": "warn""#)
            .expect_err("an unknown mode must not decode");
    }

    #[test]
    fn test_reject_legacy_json_inline() {
        let cases = [
            "{\"cedar_version\": \"v4.0.0\"}",
            "   \n  {\"cedar_version\": \"v4.0.0\"}",
            "[{\"id\": \"item\"}]",
        ];

        for case in cases {
            let raw = BootstrapConfigRaw {
                local_policy_store: Some(case.to_string()),
                ..Default::default()
            };
            let err = build_policy_store_config(&raw).expect_err("legacy JSON must be rejected");
            assert!(
                matches!(err, BootstrapConfigLoadingError::LegacyJsonNotSupported),
                "expected LegacyJsonNotSupported for input: {case}, got {err:?}"
            );
        }
    }

    #[test]
    fn test_accept_valid_yaml_inline() {
        let cases = [
            "cedar_version: v4.0.0\npolicy_stores:\n  tracer:\n    name: Tracer",
            "# comment\ncedar_version: v4.0.0\npolicy_stores:\n  tracer:\n    name: Tracer",
            "---\ncedar_version: v4.0.0",
            "cedar_version: v4.0.0\nflow_map: { key: value }",
        ];

        for case in cases {
            let raw = BootstrapConfigRaw {
                local_policy_store: Some(case.to_string()),
                ..Default::default()
            };
            let config = build_policy_store_config(&raw)
                .expect("valid YAML inline policy store must be accepted");
            assert!(
                matches!(config.source, PolicyStoreSource::Yaml(_)),
                "expected PolicyStoreSource::Yaml, got {:?}",
                config.source
            );
        }
    }
}
