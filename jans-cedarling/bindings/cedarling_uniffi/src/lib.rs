// This software is available under the Apache-2.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2024, Gluu, Inc.
#![cfg(not(target_arch = "wasm32"))]
#![allow(
    clippy::needless_pass_by_value,
    reason = "uniffi passes foreign arguments as owned values"
)]

use cedarling::{
    self as core, BootstrapConfig, BootstrapConfigRaw, DataApi, DataEntry as CoreDataEntry,
    DataStoreStats as CoreDataStoreStats, LogJson, LogStorage, MetricsError as CoreMetricsError,
    MetricsSnapshot as CoreMetricsSnapshot, PolicyStoreSource, TrustedIssuerLoadingInfo,
};
use std::sync::Arc;
/// Result types returned by authorization calls.
pub mod result;
use result::{
    AuthorizeResult, BatchAuthorizeMultiIssuerResponse, BatchAuthorizeUnsignedResponse,
    MultiIssuerAuthorizeResult,
};
use serde_json::Value;
use std::collections::HashMap;
use std::time::Duration;
#[cfg(test)]
mod tests;

#[cfg(target_os = "android")]
mod android;

uniffi::setup_scaffolding!();

// Enum representing initialization errors
#[derive(Debug, thiserror::Error, uniffi::Enum)]
pub enum CedarlingError {
    #[error("Initialization Error: {error_msg}")]
    InitializationFailed { error_msg: String },
}

// Enum representing authorization errors
#[derive(Debug, thiserror::Error, uniffi::Enum)]
pub enum AuthorizeError {
    #[error("Authorization Error: {error_msg}")]
    AuthorizationFailed { error_msg: String },
    #[error("Invalid context json data provided")]
    InvalidContext,
    #[error("Invalid input: {error_msg}")]
    InvalidInput { error_msg: String },
}

// Enum representing logging errors
#[derive(Debug, thiserror::Error, uniffi::Enum)]
pub enum LogError {
    #[error("Logging Error: {error_msg}")]
    LoggingFailed { error_msg: String },
}

// Enum representing data store errors
// Mirrors the core DataError variants to allow programmatic error matching
#[derive(Debug, thiserror::Error, uniffi::Enum)]
pub enum DataError {
    /// Invalid key provided (key is empty)
    #[error("invalid key: key cannot be empty")]
    InvalidKey,

    /// Key not found in store
    #[error("key not found: {key}")]
    KeyNotFound {
        /// The key that was not found
        key: String,
    },

    /// Storage limit exceeded
    #[error("storage limit exceeded: max {max} entries")]
    StorageLimitExceeded {
        /// Maximum allowed entries
        max: u64,
    },

    /// TTL exceeds maximum allowed
    #[error("TTL exceeds max allowed")]
    TTLExceeded {
        /// The requested TTL in seconds
        requested: u64,
        /// The maximum allowed TTL in seconds
        max: u64,
    },

    /// Value too large
    #[error("value size {size} bytes exceeds max {max} bytes")]
    ValueTooLarge {
        /// Actual size in bytes
        size: u64,
        /// Maximum allowed size in bytes
        max: u64,
    },

    /// Serialization error
    #[error("serialization error: {0}")]
    SerializationError(String),
}

/// Error returned by [`Cedarling::drain_metrics`](crate::Cedarling::drain_metrics)
/// when a local metrics snapshot is not available.
#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum MetricsError {
    /// Local metrics collection is disabled. Enable it by setting
    /// `CEDARLING_METRICS_COLLECTION=enabled`.
    #[error("metrics collection is disabled")]
    NotEnabled,
    /// The metrics collector is owned by the Lock telemetry ticker; enabling
    /// `CEDARLING_METRICS_COLLECTION` will not help. Returned whenever
    /// `CEDARLING_LOCK_TELEMETRY_INTERVAL` is set, even if the Lock server
    /// has no telemetry endpoint and metrics are not shipped anywhere.
    #[error("metrics collection is owned by the lock telemetry ticker")]
    LockTelemetry,
}

impl From<CoreMetricsError> for MetricsError {
    fn from(err: CoreMetricsError) -> Self {
        match err {
            CoreMetricsError::Disabled => MetricsError::NotEnabled,
            CoreMetricsError::LockTelemetry => MetricsError::LockTelemetry,
        }
    }
}

#[derive(Debug, Clone, uniffi::Object)]
pub struct EntityData {
    inner: core::EntityData,
}

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum EntityError {
    #[error("JSON conversion failed: {0}")]
    JsonConversion(String),
    #[error("JSON conversion failed for payload key: {0}, value: {1}")]
    JsonConversionPayload(String, String),
}

/// `TokenInput` for multi-issuer authorization
#[derive(Debug, Clone, uniffi::Record)]
pub struct TokenInput {
    /// Token mapping type (e.g., `"Jans::Access_Token"`, `"Acme::DolphinToken"`)
    pub mapping: String,
    /// JWT token string
    pub payload: String,
}

/// TRACE execution context, already normalized by the host. Cedarling never
/// generates `execution_id`: the execution initiator (gateway, PEP, host) owns
/// it together with `execution_authority`.
#[derive(Debug, Clone, uniffi::Record)]
pub struct TraceContext {
    /// `trace_execution_id` issued by the execution initiator
    pub execution_id: String,
    /// Authority that issued `execution_id`
    pub execution_authority: String,
    /// Stable id of the workload the decision is made for
    pub workload_id: String,
    /// Instance of the workload, when the host distinguishes instances
    #[uniffi(default)]
    pub workload_instance_id: Option<String>,
}

/// Per-call metadata of an authorization request. None of it takes part in
/// policy evaluation: the decision is the same with or without options.
#[derive(Debug, Clone, uniffi::Record)]
pub struct AuthorizeOptions {
    /// `None` means the host has no execution context, so no TRACE record can
    /// be emitted for the decision.
    #[uniffi(default)]
    pub trace: Option<TraceContext>,
}

impl From<TraceContext> for core::TraceContext {
    fn from(value: TraceContext) -> Self {
        core::TraceContext {
            execution_id: value.execution_id,
            execution_authority: value.execution_authority,
            workload_id: value.workload_id,
            workload_instance_id: value.workload_instance_id,
        }
    }
}

impl From<AuthorizeOptions> for core::AuthorizeOptions {
    fn from(value: AuthorizeOptions) -> Self {
        core::AuthorizeOptions {
            trace: value.trace.map(Into::into),
        }
    }
}

/// `None` options are the same as default options.
fn options_to_core(options: Option<AuthorizeOptions>) -> core::AuthorizeOptions {
    options.map_or_else(core::AuthorizeOptions::default, Into::into)
}

/// One `{resource, action, context}` triple in a batch authorization request.
///
/// `context` is optional; `None` defaults to `{}` at conversion time.
#[derive(Debug, Clone, uniffi::Record)]
pub struct BatchItem {
    pub resource: Arc<EntityData>,
    pub action: String,
    #[uniffi(default)]
    pub context: Option<JsonValue>,
}

/// Data entry with value and metadata
#[derive(Debug, Clone, uniffi::Record)]
pub struct DataEntry {
    /// The key for this entry
    pub key: String,
    /// The actual value stored (as JSON string)
    pub value: JsonValue,
    /// The inferred Cedar type of the value
    pub data_type: String,
    /// Timestamp when this entry was created (RFC 3339 format)
    pub created_at: String,
    /// Timestamp when this entry expires (RFC 3339 format), or empty string if no TTL
    pub expires_at: String,
    /// Number of times this entry has been accessed
    pub access_count: u64,
}

/// Statistics about the `DataStore`
#[derive(Debug, Clone, uniffi::Record)]
pub struct DataStoreStats {
    /// Number of entries currently stored
    pub entry_count: u64,
    /// Maximum number of entries allowed (0 = unlimited)
    pub max_entries: u64,
    /// Maximum size per entry in bytes (0 = unlimited)
    pub max_entry_size: u64,
    /// Whether metrics tracking is enabled
    pub metrics_enabled: bool,
    /// Total size of all entries in bytes (approximate, based on JSON serialization)
    pub total_size_bytes: u64,
    /// Average size per entry in bytes (0 if no entries)
    pub avg_entry_size_bytes: u64,
    /// Percentage of capacity used (0.0-100.0, based on entry count)
    pub capacity_usage_percent: f64,
    /// Memory usage threshold percentage (from config)
    pub memory_alert_threshold: f64,
    /// Whether memory usage exceeds the alert threshold
    pub memory_alert_triggered: bool,
}

/// Telemetry metrics snapshot for the current interval.
#[derive(Debug, Clone, uniffi::Record)]
pub struct MetricsSnapshot {
    /// Per-policy evaluation counts (`policy_id`, `policy_id.allow`, `policy_id.deny`).
    pub policy_stats: HashMap<String, i64>,
    /// Classified error counters keyed by error metric key.
    pub error_counters: HashMap<String, i64>,
    /// Operational counters and gauges (authorization, cache, JWT, data, lock).
    pub operational_stats: HashMap<String, i64>,
    /// Duration of the snapshot interval with sub-second precision.
    pub interval: Duration,
}

impl From<CoreMetricsSnapshot> for MetricsSnapshot {
    fn from(snap: CoreMetricsSnapshot) -> Self {
        Self {
            policy_stats: snap.policy_stats,
            error_counters: snap.error_counters,
            operational_stats: snap.operational_stats,
            interval: snap.interval,
        }
    }
}

impl TryFrom<CoreDataEntry> for DataEntry {
    type Error = DataError;

    fn try_from(entry: CoreDataEntry) -> Result<Self, Self::Error> {
        // Use serde_json::to_string for stable serialization of CedarType
        let data_type = serde_json::to_string(&entry.data_type).map_err(|e| {
            DataError::SerializationError(format!("Failed to serialize data_type: {e}"))
        })?;
        // Remove quotes from the serialized string (serde_json adds quotes for enum strings)
        let data_type = data_type.trim_matches('"').to_string();

        Ok(Self {
            key: entry.key,
            value: JsonValue {
                value: serde_json::to_string(&entry.value).map_err(|e| {
                    DataError::SerializationError(format!("Failed to serialize value: {e}"))
                })?,
            },
            data_type,
            created_at: entry.created_at.to_rfc3339(),
            expires_at: entry
                .expires_at
                .map_or_else(String::new, |dt| dt.to_rfc3339()),
            access_count: entry.access_count,
        })
    }
}

// Helper function to convert core DataError to uniffi DataError
impl From<core::DataError> for DataError {
    fn from(err: core::DataError) -> Self {
        match err {
            core::DataError::InvalidKey => DataError::InvalidKey,
            core::DataError::KeyNotFound { key } => DataError::KeyNotFound { key },
            core::DataError::StorageLimitExceeded { max } => {
                DataError::StorageLimitExceeded { max: max as u64 }
            },
            core::DataError::TTLExceeded { requested, max } => DataError::TTLExceeded {
                requested: requested.as_secs(),
                max: max.as_secs(),
            },
            core::DataError::ValueTooLarge { size, max } => DataError::ValueTooLarge {
                size: size as u64,
                max: max as u64,
            },
            core::DataError::SerializationError(e) => DataError::SerializationError(e.to_string()),
        }
    }
}

impl From<CoreDataStoreStats> for DataStoreStats {
    fn from(stats: CoreDataStoreStats) -> Self {
        Self {
            entry_count: stats.entry_count as u64,
            max_entries: stats.max_entries as u64,
            max_entry_size: stats.max_entry_size as u64,
            metrics_enabled: stats.metrics_enabled,
            total_size_bytes: stats.total_size_bytes as u64,
            avg_entry_size_bytes: stats.avg_entry_size_bytes as u64,
            capacity_usage_percent: stats.capacity_usage_percent,
            memory_alert_threshold: stats.memory_alert_threshold,
            memory_alert_triggered: stats.memory_alert_triggered,
        }
    }
}

#[uniffi::export]
impl EntityData {
    // A custom method that returns a Result for cases where you want to handle errors.
    #[uniffi::constructor]
    pub fn new(
        entity_type: String,
        id: String,
        payload: HashMap<String, JsonValue>,
    ) -> Result<Self, EntityError> {
        let mut converted_payload = HashMap::new();
        for (k, v) in payload {
            let json_value = Value::try_from(v)
                .map_err(|err| EntityError::JsonConversionPayload(k.clone(), err.to_string()))?;

            converted_payload.insert(k, json_value);
        }
        let inner = core::EntityData {
            cedar_mapping: core::CedarEntityMapping { entity_type, id },
            attributes: converted_payload,
        };
        Ok(Self { inner })
    }

    #[uniffi::constructor]
    pub fn from_json(json_string: String) -> Result<Self, EntityError> {
        let parsed: core::EntityData = serde_json::from_str(&json_string)
            .map_err(|err| EntityError::JsonConversion(err.to_string()))?;

        Ok(Self { inner: parsed })
    }
}

/// A wrapper struct for JSON values passed across the FFI boundary.
///
/// This struct allows language bindings (like Kotlin or Swift) to pass valid JSON
/// data to the Cedarling engine as a string, which is then parsed internally.
#[derive(Debug, Clone, uniffi::Record)]
pub struct JsonValue {
    /// String representation of the JSON value
    pub value: String,
}

impl TryFrom<JsonValue> for Value {
    type Error = serde_json::Error;
    fn try_from(val: JsonValue) -> Result<Self, Self::Error> {
        // Hot-path: callers commonly pass the exact literal `"{}"` for an empty
        // context.
        if val.value == "{}" {
            return Ok(Value::Object(serde_json::Map::new()));
        }
        serde_json::from_str(&val.value)
    }
}

// Wrapper struct for core Cedarling instance
#[derive(uniffi::Object)]
pub struct Cedarling {
    inner: cedarling::blocking::Cedarling,
}

#[uniffi::export]
impl Cedarling {
    // Loads Cedarling instance from a JSON configuration string
    #[uniffi::constructor]
    pub fn load_from_json(config: String) -> Result<Self, CedarlingError> {
        // Parse the JSON string into `BootstrapConfigRaw`
        let config: BootstrapConfigRaw =
            serde_json::from_str(&config).map_err(|e| CedarlingError::InitializationFailed {
                error_msg: e.to_string(),
            })?;

        // Convert to `BootstrapConfig`
        let config = BootstrapConfig::from_raw_config(&config).map_err(|e| {
            CedarlingError::InitializationFailed {
                error_msg: e.to_string(),
            }
        })?;

        // Create a new `Cedarling` instance
        let cedarling = core::blocking::Cedarling::new(&config).map_err(|e| {
            CedarlingError::InitializationFailed {
                error_msg: e.to_string(),
            }
        })?;

        Ok(Self { inner: cedarling })
    }

    /// Loads Cedarling from bootstrap JSON plus a Cedar archive (`.cjar`) as raw bytes.
    ///
    /// host cannot pass a filesystem path—for example Android assets loaded via `AssetManager`.
    #[uniffi::constructor]
    pub fn load_from_json_with_archive_bytes(
        config: String,
        archive_bytes: &[u8],
    ) -> Result<Self, CedarlingError> {
        let mut raw_config: BootstrapConfigRaw =
            serde_json::from_str(&config).map_err(|e| CedarlingError::InitializationFailed {
                error_msg: e.to_string(),
            })?;

        raw_config.local_policy_store = None;
        raw_config.policy_store_uri = None;
        raw_config.policy_store_cjar_url = None;
        // Set a dummy .cjar file path to satisfy validation (will be overridden below)
        raw_config.policy_store_local_fn = Some("dummy.cjar".to_string());

        let mut bootstrap_config = BootstrapConfig::from_raw_config(&raw_config).map_err(|e| {
            CedarlingError::InitializationFailed {
                error_msg: e.to_string(),
            }
        })?;

        // Override the policy store source with the archive bytes
        bootstrap_config.policy_store_config.source =
            PolicyStoreSource::ArchiveBytes(archive_bytes.to_vec());

        let cedarling = core::blocking::Cedarling::new(&bootstrap_config).map_err(|e| {
            CedarlingError::InitializationFailed {
                error_msg: e.to_string(),
            }
        })?;

        Ok(Self { inner: cedarling })
    }

    // Loads Cedarling instance from a configuration file
    #[uniffi::constructor]
    pub fn load_from_file(path: String) -> Result<Self, CedarlingError> {
        let config: BootstrapConfig =
            cedarling::BootstrapConfig::load_from_file(&path).map_err(|e| {
                CedarlingError::InitializationFailed {
                    error_msg: format!("Failed to read the file: {e}"),
                }
            })?;

        let cedarling = core::blocking::Cedarling::new(&config).map_err(|e| {
            CedarlingError::InitializationFailed {
                error_msg: e.to_string(),
            }
        })?;

        Ok(Self { inner: cedarling })
    }

    /// Authorize a request whose principal (optional), action, resource and
    /// context the caller supplies as entity data.
    #[uniffi::method(default(options = None))]
    pub fn authorize(
        &self,
        principal: Option<Arc<EntityData>>,
        action: String,
        resource: Arc<EntityData>,
        context: JsonValue,
        options: Option<AuthorizeOptions>,
    ) -> Result<AuthorizeResult, AuthorizeError> {
        let core_principal: Option<core::EntityData> = principal.map(|p| p.inner.clone());

        let core_resource = resource.inner.clone();

        let core_request = core::RequestUnsigned {
            principal: core_principal,
            action,
            resource: core_resource,
            context: context
                .try_into()
                .map_err(|_| AuthorizeError::InvalidContext)?,
            options: options_to_core(options),
            custom_policies: None,
        };

        let result = self.inner.authorize(core_request).map_err(|e| {
            AuthorizeError::AuthorizationFailed {
                error_msg: e.to_string(),
            }
        })?;
        Ok(result.into())
    }

    /// Old name of `authorize`.
    ///
    /// Deprecated since 2.8.0, removed in 2.10.0: use `authorize`
    #[uniffi::method(default(options = None))]
    pub fn authorize_unsigned(
        &self,
        principal: Option<Arc<EntityData>>,
        action: String,
        resource: Arc<EntityData>,
        context: JsonValue,
        options: Option<AuthorizeOptions>,
    ) -> Result<AuthorizeResult, AuthorizeError> {
        self.authorize(principal, action, resource, context, options)
    }

    /// Authorize a request using tokens from one or more issuers.
    #[uniffi::method(default(options = None))]
    pub fn authorize_with_tokens(
        &self,
        tokens: Vec<TokenInput>,
        action: String,
        resource: Arc<EntityData>,
        context: Option<JsonValue>,
        options: Option<AuthorizeOptions>,
    ) -> Result<MultiIssuerAuthorizeResult, AuthorizeError> {
        let core_tokens: Vec<core::TokenInput> = tokens
            .into_iter()
            .map(|t| core::TokenInput {
                mapping: t.mapping,
                payload: t.payload,
            })
            .collect();

        let core_resource = resource.inner.clone();

        let core_context = if let Some(ctx) = context {
            Some(ctx.try_into().map_err(|_| AuthorizeError::InvalidContext)?)
        } else {
            None
        };

        let core_request = core::AuthorizeMultiIssuerRequest {
            tokens: core_tokens,
            resource: core_resource,
            action,
            context: core_context,
            options: options_to_core(options),
            custom_policies: None,
        };

        let result = self
            .inner
            .authorize_with_tokens(core_request)
            .map_err(|e| AuthorizeError::AuthorizationFailed {
                error_msg: e.to_string(),
            })?;
        Ok(result.into())
    }

    /// Old name of `authorize_with_tokens`.
    ///
    /// Deprecated since 2.8.0, removed in 2.10.0: use `authorize_with_tokens`
    /// (`authorizeWithTokens` in Kotlin and Swift)
    #[uniffi::method(default(options = None))]
    pub fn authorize_multi_issuer(
        &self,
        tokens: Vec<TokenInput>,
        action: String,
        resource: Arc<EntityData>,
        context: Option<JsonValue>,
        options: Option<AuthorizeOptions>,
    ) -> Result<MultiIssuerAuthorizeResult, AuthorizeError> {
        self.authorize_with_tokens(tokens, action, resource, context, options)
    }

    /// Authorize a batch of requests against one shared principal, with entity
    /// data supplied by the caller.
    ///
    /// Setup work (principal build + pushed-data snapshot) runs once and each
    /// item is evaluated in input order. Returns a
    /// [`BatchAuthorizeUnsignedResponse`] with `batch_id` and per-item results.
    /// Batch-level failures reject the whole call; per-item failures are returned
    /// as `BatchItemError` entries that callers must inspect without affecting other items.
    #[uniffi::method(default(options = None))]
    pub fn authorize_batch(
        &self,
        principal: Option<Arc<EntityData>>,
        items: Vec<BatchItem>,
        options: Option<AuthorizeOptions>,
    ) -> Result<BatchAuthorizeUnsignedResponse, AuthorizeError> {
        let core_items = items
            .into_iter()
            .map(batch_item_to_core)
            .collect::<Result<Vec<_>, _>>()?;
        let core_request = core::BatchAuthorizeUnsignedRequest {
            principal: principal.map(|p| p.inner.clone()),
            items: core_items,
            options: options_to_core(options),
            custom_policies: None,
        };
        let response = self.inner.authorize_batch(core_request).map_err(|e| {
            AuthorizeError::AuthorizationFailed {
                error_msg: e.to_string(),
            }
        })?;
        Ok(response.into())
    }

    /// Old name of `authorize_batch`.
    ///
    /// Deprecated since 2.8.0, removed in 2.10.0: use `authorize_batch`
    /// (`authorizeBatch` in Kotlin and Swift)
    #[uniffi::method(default(options = None))]
    pub fn authorize_unsigned_batch(
        &self,
        principal: Option<Arc<EntityData>>,
        items: Vec<BatchItem>,
        options: Option<AuthorizeOptions>,
    ) -> Result<BatchAuthorizeUnsignedResponse, AuthorizeError> {
        self.authorize_batch(principal, items, options)
    }

    /// Authorize a batch against a shared token set from one or more issuers.
    ///
    /// Tokens are validated and token/issuer entities built once, then each
    /// item is evaluated in input order. Batch-level failures (validation,
    /// JWT verification, status-list refresh) reject the whole call; per-item
    /// failures are returned as `BatchItemError` entries that callers must inspect.
    #[uniffi::method(default(options = None))]
    pub fn authorize_with_tokens_batch(
        &self,
        tokens: Vec<TokenInput>,
        items: Vec<BatchItem>,
        options: Option<AuthorizeOptions>,
    ) -> Result<BatchAuthorizeMultiIssuerResponse, AuthorizeError> {
        let core_tokens: Vec<core::TokenInput> = tokens
            .into_iter()
            .map(|t| core::TokenInput {
                mapping: t.mapping,
                payload: t.payload,
            })
            .collect();
        let core_items = items
            .into_iter()
            .map(batch_item_to_core)
            .collect::<Result<Vec<_>, _>>()?;
        let core_request = core::BatchAuthorizeMultiIssuerRequest {
            tokens: core_tokens,
            items: core_items,
            options: options_to_core(options),
            custom_policies: None,
        };
        let response = self
            .inner
            .authorize_with_tokens_batch(core_request)
            .map_err(|e| AuthorizeError::AuthorizationFailed {
                error_msg: e.to_string(),
            })?;
        Ok(response.into())
    }

    /// Old name of `authorize_with_tokens_batch`.
    ///
    /// Deprecated since 2.8.0, removed in 2.10.0: use `authorize_with_tokens_batch`
    /// (`authorizeWithTokensBatch` in Kotlin and Swift)
    #[uniffi::method(default(options = None))]
    pub fn authorize_multi_issuer_batch(
        &self,
        tokens: Vec<TokenInput>,
        items: Vec<BatchItem>,
        options: Option<AuthorizeOptions>,
    ) -> Result<BatchAuthorizeMultiIssuerResponse, AuthorizeError> {
        self.authorize_with_tokens_batch(tokens, items, options)
    }

    // Returns logs as JSON strings and removes them from the storage
    #[uniffi::method]
    pub fn pop_logs(&self) -> Vec<String> {
        self.inner
            .pop_logs()
            .into_iter()
            .map(LogJson::into_string)
            .collect()
    }
    //Get log by id
    #[uniffi::method]
    pub fn get_log_by_id(&self, id: &str) -> Result<String, LogError> {
        self.inner
            .get_log_by_id(id)
            .map(LogJson::into_string)
            .ok_or_else(|| LogError::LoggingFailed {
                error_msg: "Log not found".to_string(),
            })
    }
    //Get all log ids
    #[uniffi::method]
    #[must_use]
    pub fn get_log_ids(&self) -> Vec<String> {
        let log_ids = self.inner.get_log_ids();
        let mut result = Vec::with_capacity(log_ids.len());

        for log_id in log_ids {
            result.push(log_id.clone());
        }

        result
    }

    /// Get logs by tag, like `log_kind` or `log level`.
    /// Tag can be `log_kind`, `log_level`.
    #[uniffi::method]
    #[must_use]
    pub fn get_logs_by_tag(&self, tag: &str) -> Vec<String> {
        self.inner
            .get_logs_by_tag(tag)
            .into_iter()
            .map(LogJson::into_string)
            .collect()
    }

    /// Get logs by `request_id`.
    /// Return log entries that match the given `request_id`.
    #[uniffi::method]
    #[must_use]
    pub fn get_logs_by_request_id(&self, request_id: &str) -> Vec<String> {
        self.inner
            .get_logs_by_request_id(request_id)
            .into_iter()
            .map(LogJson::into_string)
            .collect()
    }

    /// Get log by `request_id` and tag, like composite key `request_id` + `log_kind`.
    /// Tag can be `log_kind`, `log_level`.
    /// Return log entries that match the given `request_id` and tag.
    #[uniffi::method]
    #[must_use]
    pub fn get_logs_by_request_id_and_tag(&self, request_id: &str, tag: &str) -> Vec<String> {
        self.inner
            .get_logs_by_request_id_and_tag(request_id, tag)
            .into_iter()
            .map(LogJson::into_string)
            .collect()
    }

    /// Closes the connections to the Lock Server and pushes all available logs.
    #[uniffi::method]
    pub fn shut_down(&self) {
        self.inner.shut_down();
    }

    /// Push a value into the data store with an optional TTL.
    /// If the key already exists, the value will be replaced.
    /// If TTL is not provided, the default TTL from configuration is used.
    #[uniffi::method]
    pub fn push_data_ctx(
        &self,
        key: String,
        value: JsonValue,
        ttl_secs: Option<i64>,
    ) -> Result<(), DataError> {
        let json_value: Value = value.try_into().map_err(|e| {
            DataError::SerializationError(format!("Failed to parse JSON value: {e}"))
        })?;

        let ttl = ttl_secs
            .map(|secs| {
                u64::try_from(secs).map(Duration::from_secs).map_err(|_| {
                    DataError::SerializationError("TTL must be a non-negative integer".to_string())
                })
            })
            .transpose()?;
        self.inner
            .push_data_ctx(&key, json_value, ttl)
            .map_err(|e: core::DataError| DataError::from(e))
    }

    /// Get a value from the data store by key.
    /// Returns None if the key doesn't exist or the entry has expired.
    #[uniffi::method]
    pub fn get_data_ctx(&self, key: String) -> Result<Option<JsonValue>, DataError> {
        let result: Result<_, core::DataError> = self.inner.get_data_ctx(&key);
        match result.map_err(DataError::from)? {
            Some(value) => Ok(Some(JsonValue {
                value: serde_json::to_string(&value).map_err(|e| {
                    DataError::SerializationError(format!("Failed to serialize value: {e}"))
                })?,
            })),
            None => Ok(None),
        }
    }

    /// Get a data entry with full metadata by key.
    /// Returns None if the key doesn't exist or the entry has expired.
    #[uniffi::method]
    pub fn get_data_entry_ctx(&self, key: String) -> Result<Option<DataEntry>, DataError> {
        let result: Result<_, core::DataError> = self.inner.get_data_entry_ctx(&key);
        match result.map_err(DataError::from)? {
            Some(entry) => Ok(Some(entry.try_into()?)),
            None => Ok(None),
        }
    }

    /// Remove a value from the data store by key.
    /// Returns true if the key existed and was removed, false otherwise.
    #[uniffi::method]
    pub fn remove_data_ctx(&self, key: String) -> Result<bool, DataError> {
        self.inner
            .remove_data_ctx(&key)
            .map_err(|e: core::DataError| DataError::from(e))
    }

    /// Clear all entries from the data store.
    #[uniffi::method]
    pub fn clear_data_ctx(&self) -> Result<(), DataError> {
        self.inner
            .clear_data_ctx()
            .map_err(|e: core::DataError| DataError::from(e))
    }

    /// List all entries with their metadata.
    /// Returns a list of `DataEntry` objects.
    #[uniffi::method]
    pub fn list_data_ctx(&self) -> Result<Vec<DataEntry>, DataError> {
        let result: Result<_, core::DataError> = self.inner.list_data_ctx();
        result
            .map_err(DataError::from)?
            .into_iter()
            .map(TryInto::try_into)
            .collect()
    }

    /// Get statistics about the data store.
    #[uniffi::method]
    pub fn get_stats_ctx(&self) -> Result<DataStoreStats, DataError> {
        self.inner
            .get_stats_ctx()
            .map(Into::into)
            .map_err(|e: core::DataError| DataError::from(e))
    }

    /// Destructive read: returns the telemetry metrics snapshot and resets
    /// the counters for the next interval. `interval` is a Duration with
    /// sub-second precision (Python `timedelta`, Kotlin `java.time.Duration`,
    /// Swift `TimeInterval` seconds).
    #[uniffi::method]
    pub fn drain_metrics(&self) -> Result<MetricsSnapshot, MetricsError> {
        self.inner
            .drain_metrics()
            .map(Into::into)
            .map_err(|e: CoreMetricsError| MetricsError::from(e))
    }

    /// Returns the ID of the currently published policy store, if it carries one.
    ///
    /// `None` when the store carries no ID. The value is an opaque,
    /// source-dependent string; it may change after a background refresh.
    #[uniffi::method]
    #[must_use]
    pub fn policy_store_id(&self) -> Option<String> {
        self.inner.policy_store_id()
    }

    #[uniffi::method]
    #[must_use]
    pub fn is_trusted_issuer_loaded_by_name(&self, issuer_name: &str) -> bool {
        self.inner.is_trusted_issuer_loaded_by_name(issuer_name)
    }

    #[uniffi::method]
    #[must_use]
    pub fn is_trusted_issuer_loaded_by_iss(&self, iss_claim: &str) -> bool {
        self.inner.is_trusted_issuer_loaded_by_iss(iss_claim)
    }

    #[uniffi::method]
    #[must_use]
    pub fn total_issuers(&self) -> i64 {
        i64::try_from(self.inner.total_issuers()).unwrap_or(i64::MAX)
    }

    #[uniffi::method]
    #[must_use]
    pub fn loaded_trusted_issuers_count(&self) -> i64 {
        i64::try_from(self.inner.loaded_trusted_issuers_count()).unwrap_or(i64::MAX)
    }

    #[uniffi::method]
    #[must_use]
    pub fn loaded_trusted_issuer_ids(&self) -> Vec<String> {
        self.inner.loaded_trusted_issuer_ids().into_iter().collect()
    }

    #[uniffi::method]
    #[must_use]
    pub fn failed_trusted_issuer_ids(&self) -> Vec<String> {
        self.inner.failed_trusted_issuer_ids().into_iter().collect()
    }
}

/// Convert a UniFFI-facing [`BatchItem`] into the core `cedarling::BatchItem`.
/// `context: None` defaults to `{}`, matching the batch API's serde default.
fn batch_item_to_core(item: BatchItem) -> Result<core::BatchItem, AuthorizeError> {
    let context = match item.context {
        Some(ctx) => ctx.try_into().map_err(|_| AuthorizeError::InvalidContext)?,
        None => Value::Object(serde_json::Map::new()),
    };
    Ok(core::BatchItem {
        resource: item.resource.inner.clone(),
        action: item.action,
        context,
    })
}
