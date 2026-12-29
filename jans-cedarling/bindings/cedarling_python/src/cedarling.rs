/*
 * This software is available under the Apache-2.0 license.
 * See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
 *
 * Copyright (c) 2024, Gluu, Inc.
 */

use cedarling::LogJson;
use cedarling::LogStorage;
use pyo3::exceptions::PyValueError;
use pyo3::prelude::*;

use crate::authorize::authorize_result::AuthorizeResult;
use crate::authorize::batch_authorize_response::{
    BatchAuthorizeMultiIssuerResponse, BatchAuthorizeUnsignedResponse,
};
use crate::authorize::entity_data::EntityData;
use crate::authorize::errors::authorize_error_to_py;
use crate::authorize::multi_issuer_authorize_result::MultiIssuerAuthorizeResult;
use crate::authorize::policy_metadata::PolicyMetadata;
use crate::authorize::request_batch_multi_issuer::BatchAuthorizeMultiIssuerRequest;
use crate::authorize::request_batch_unsigned::BatchAuthorizeUnsignedRequest;
use crate::authorize::request_multi_issuer::AuthorizeMultiIssuerRequest;
use crate::authorize::request_unsigned::RequestUnsigned;
use crate::authorize::token_input::TokenInput;
use crate::config::bootstrap_config::BootstrapConfig;
use crate::context_data_api::data_entry::DataEntry;
use crate::context_data_api::data_store_stats::DataStoreStats;
use crate::context_data_api::errors::data_error_to_py;
use cedarling::DataApi;
use cedarling::PolicyId;
use cedarling::TrustedIssuerLoadingInfo;
use serde_pyobject::{from_pyobject, to_pyobject};
use std::collections::HashMap;
use std::time::Duration;

/// Cedarling
/// =========
///
/// A Python wrapper for the Rust `cedarling::Cedarling` struct.
/// Represents an instance of the Cedarling application, a local authorization service
/// that answers authorization questions based on JWT tokens.
///
/// Attributes
/// ----------
/// :param config: A `BootstrapConfig` object for initializing the Cedarling instance.
///
/// Methods
/// -------
/// .. method:: __init__(self, config)
///
///     Initializes the Cedarling instance with the provided configuration.
///
///     :param config: A `BootstrapConfig` object with startup settings.
///
/// .. method:: authorize(self, request: RequestUnsigned) -> AuthorizeResult
///
///     Authorize a request with entity data supplied by the caller.
///     :param request: RequestUnsigned struct for authorize.
///
/// .. method:: authorize_with_tokens(self, request: AuthorizeMultiIssuerRequest) -> MultiIssuerAuthorizeResult
///
///     Authorize a request using tokens from one or more issuers.
///     :param request: AuthorizeMultiIssuerRequest struct for authorize.
///
/// .. method:: pop_logs(self) -> List[dict]
///
///     Retrieves and removes all logs from storage.
///
///     :returns: A list of log entries as Python objects.
///
/// .. method:: get_log_by_id(self, id: str) -> dict|None
///
///     Gets a log entry by its ID.
///
///     :param id: The log entry ID.
///
/// .. method:: get_log_ids(self) -> List[str]
///
///     Retrieves all stored log IDs.
///
/// .. method:: get_logs_by_tag(self, tag: str) -> List[dict]
///
///     Retrieves all logs matching a specific tag. Tags can be 'log_kind', 'log_level' params from log entries.
///
///     :param tag: A string specifying the tag type.
///
///     :returns: A list of log entries filtered by the tag, each converted to a Python dictionary.
///
/// .. method:: get_logs_by_request_id(self, id: str) -> List[dict]
///
///     Retrieves log entries associated with a specific request ID. Each log entry is converted to a Python dictionary containing fields like 'id', 'timestamp', and 'message'.
///
///     :param id: The unique identifier for the request.
///
///     :returns: A list of dictionaries, each representing a log entry related to the specified request ID.
///
/// .. method:: get_logs_by_request_id_and_tag(self, id: str, tag: str) -> List[dict]
///
///     Retrieves all logs associated with a specific request ID and tag. The tag can be 'log_kind', 'log_level' params from log entries.
///
///     :param id: The request ID as a string.
///
///     :param tag: The tag type as a string.
///
///     :returns: A list of log entries matching both the request ID and tag, each converted to a Python dictionary.
///
/// .. method:: shut_down(self)
///
///     Closes the connections to the Lock Server and pushes all available logs.
///
/// .. method:: push_data_ctx(self, key: str, value: Any, ttl_secs: int | None = None)
///
///     Push a value into the data store with an optional TTL.
///     If the key already exists, the value will be replaced.
///     If TTL is not provided, the default TTL from configuration is used.
///
///     :param key: The key for the data entry
///     :param value: The value to store (dict, list, str, int, float, bool)
///     :param ttl_secs: Optional TTL in seconds (None uses default from config)
///     :raises DataErrorCtx: If the operation fails
///
/// .. method:: get_data_ctx(self, key: str) -> Any | None
///
///     Get a value from the data store by key.
///     Returns None if the key doesn't exist or the entry has expired.
///
///     :param key: The key to retrieve
///     :returns: The value as a Python object, or None if not found
///     :raises DataErrorCtx: If the operation fails
///
/// .. method:: get_data_entry_ctx(self, key: str) -> DataEntry | None
///
///     Get a data entry with full metadata by key.
///     Returns None if the key doesn't exist or the entry has expired.
///
///     :param key: The key to retrieve
///     :returns: A DataEntry object with metadata, or None if not found
///     :raises DataErrorCtx: If the operation fails
///
/// .. method:: remove_data_ctx(self, key: str) -> bool
///
///     Remove a value from the data store by key.
///
///     :param key: The key to remove
///     :returns: True if the key existed and was removed, False otherwise
///     :raises DataErrorCtx: If the operation fails
///
/// .. method:: clear_data_ctx(self)
///
///     Clear all entries from the data store.
///
///     :raises DataErrorCtx: If the operation fails
///
/// .. method:: list_data_ctx(self) -> List[DataEntry]
///
///     List all entries with their metadata.
///     Returns a list of DataEntry objects containing key, value, type, and timing metadata.
///
///     :returns: A list of DataEntry objects
///     :raises DataErrorCtx: If the operation fails
///
/// .. method:: get_stats_ctx(self) -> DataStoreStats
///
///     Get statistics about the data store.
///     Returns current entry count, capacity limits, and configuration state.
///
///     :returns: A DataStoreStats object
///     :raises DataErrorCtx: If the operation fails
///
/// .. method:: drain_metrics(self) -> MetricsSnapshot
///
///     Destructive read: returns the telemetry metrics snapshot and resets
///     the counters for the next interval.
///
///     Only available when `CEDARLING_METRICS_COLLECTION` is enabled and no
///     Lock telemetry ticker owns the collector. Raises `ValueError` when
///     Lock telemetry owns the collector, i.e. whenever
///     `CEDARLING_LOCK_TELEMETRY_INTERVAL` is set, even if the Lock
///     server has no telemetry endpoint. `interval` is a
///     `datetime.timedelta` with sub-second precision.
///
///     :returns: A MetricsSnapshot object
///     :raises ValueError: If metrics collection is disabled or owned by lock telemetry.
///
/// .. method:: policy_store_id(self) -> str | None
///
///     Returns the ID of the currently published policy store, if it carries one.
///
///     :returns: The store ID, or None when the store carries no ID.
#[derive(Clone)]
#[pyclass(from_py_object)]
pub struct Cedarling {
    inner: cedarling::blocking::Cedarling,
}

#[pymethods]
impl Cedarling {
    #[new]
    fn new(config: &BootstrapConfig) -> PyResult<Self> {
        let inner = cedarling::blocking::Cedarling::new(config.inner())
            .map_err(|err| PyValueError::new_err(err.to_string()))?;
        Ok(Self { inner })
    }

    /// Authorize a request with entity data supplied by the caller.
    fn authorize(&self, request: Bound<'_, RequestUnsigned>) -> Result<AuthorizeResult, PyErr> {
        let cedarling_instance = self
            .inner
            .authorize(request.borrow().to_cedarling()?)
            .map_err(authorize_error_to_py)?;
        Ok(cedarling_instance.into())
    }

    /// Old name of `authorize`.
    #[pyo3(warn(
        message = "Deprecated since 2.8.0, removed in 2.10.0: use authorize",
        category = pyo3::exceptions::PyDeprecationWarning
    ))]
    fn authorize_unsigned(
        &self,
        request: Bound<'_, RequestUnsigned>,
    ) -> Result<AuthorizeResult, PyErr> {
        self.authorize(request)
    }

    /// Authorize a request using tokens from one or more issuers.
    fn authorize_with_tokens(
        &self,
        request: Bound<'_, AuthorizeMultiIssuerRequest>,
    ) -> Result<MultiIssuerAuthorizeResult, PyErr> {
        let cedarling_instance = self
            .inner
            .authorize_with_tokens(request.borrow().to_cedarling()?)
            .map_err(authorize_error_to_py)?;
        Ok(cedarling_instance.into())
    }

    /// Old name of `authorize_with_tokens`.
    #[pyo3(warn(
        message = "Deprecated since 2.8.0, removed in 2.10.0: use authorize_with_tokens",
        category = pyo3::exceptions::PyDeprecationWarning
    ))]
    fn authorize_multi_issuer(
        &self,
        request: Bound<'_, AuthorizeMultiIssuerRequest>,
    ) -> Result<MultiIssuerAuthorizeResult, PyErr> {
        self.authorize_with_tokens(request)
    }

    /// Authorize a batch of requests against one shared principal, with entity
    /// data supplied by the caller.
    ///
    /// Setup work (principal build + pushed-data snapshot) runs once and each
    /// item is evaluated in input order. Returns a `BatchAuthorizeUnsignedResponse`
    /// with `batch_id` and per-item results.
    ///
    /// Batch-level failures (validation, principal parse) raise; per-item
    /// failures are returned as `BatchItemError` entries that callers must inspect.
    fn authorize_batch(
        &self,
        request: Bound<'_, BatchAuthorizeUnsignedRequest>,
    ) -> Result<BatchAuthorizeUnsignedResponse, PyErr> {
        let response = self
            .inner
            .authorize_batch(request.borrow().to_cedarling()?)
            .map_err(authorize_error_to_py)?;
        Python::attach(|py| BatchAuthorizeUnsignedResponse::from_cedarling(py, response))
    }

    /// Old name of `authorize_batch`.
    #[pyo3(warn(
        message = "Deprecated since 2.8.0, removed in 2.10.0: use authorize_batch",
        category = pyo3::exceptions::PyDeprecationWarning
    ))]
    fn authorize_unsigned_batch(
        &self,
        request: Bound<'_, BatchAuthorizeUnsignedRequest>,
    ) -> Result<BatchAuthorizeUnsignedResponse, PyErr> {
        self.authorize_batch(request)
    }

    /// Authorize a batch against a shared token set from one or more issuers.
    ///
    /// Tokens are validated and token/issuer entities built once, then each
    /// item is evaluated in input order. Returns a
    /// `BatchAuthorizeMultiIssuerResponse` with `batch_id` and per-item results.
    ///
    /// Batch-level failures (validation, JWT verification, status-list refresh)
    /// raise; per-item failures are returned as `BatchItemError` entries that callers must inspect.
    fn authorize_with_tokens_batch(
        &self,
        request: Bound<'_, BatchAuthorizeMultiIssuerRequest>,
    ) -> Result<BatchAuthorizeMultiIssuerResponse, PyErr> {
        let response = self
            .inner
            .authorize_with_tokens_batch(request.borrow().to_cedarling()?)
            .map_err(authorize_error_to_py)?;
        Python::attach(|py| BatchAuthorizeMultiIssuerResponse::from_cedarling(py, response))
    }

    /// Old name of `authorize_with_tokens_batch`.
    #[pyo3(warn(
        message = "Deprecated since 2.8.0, removed in 2.10.0: use authorize_with_tokens_batch",
        category = pyo3::exceptions::PyDeprecationWarning
    ))]
    fn authorize_multi_issuer_batch(
        &self,
        request: Bound<'_, BatchAuthorizeMultiIssuerRequest>,
    ) -> Result<BatchAuthorizeMultiIssuerResponse, PyErr> {
        self.authorize_with_tokens_batch(request)
    }

    /// Returns metadata for all policies whose scope constraints are compatible
    /// with the given principal, actions, and resources.
    ///
    /// This performs scope-level filtering only (principal/action/resource constraints).
    /// Policies with `when`/`unless` conditions may still not apply at evaluation time.
    ///
    /// :param principal: Optional EntityData representing the principal entity. When
    ///     `None`, policies are filtered assuming an unknown principal.
    /// :param actions: List of action strings (e.g., 'Jans::Action::"Read"').
    /// :param resources: List of EntityData representing resource entities.
    /// :returns: A list of PolicyMetadata objects for matching policies.
    /// :raises AuthorizeError: If policy matching fails.
    #[pyo3(signature = (principal, actions, resources))]
    fn get_matching_policies_unsigned(
        &self,
        principal: Option<EntityData>,
        actions: Vec<String>,
        resources: Vec<EntityData>,
    ) -> Result<Vec<PolicyMetadata>, PyErr> {
        let principal: Option<cedarling::EntityData> = principal.map(std::convert::Into::into);
        let resources: Vec<cedarling::EntityData> = resources
            .into_iter()
            .map(std::convert::Into::into)
            .collect();
        let result = self
            .inner
            .get_matching_policies_unsigned(principal.as_ref(), &actions, &resources)
            .map_err(authorize_error_to_py)?;
        Ok(result.into_iter().map(std::convert::Into::into).collect())
    }

    /// Returns metadata for all policies whose scope constraints are compatible
    /// with the given token-derived principals, actions, and resources.
    ///
    /// Tokens are validated and their mapping types used as principal entity types.
    ///
    /// :param tokens: List of TokenInput representing JWT tokens with mapping types.
    /// :param actions: List of action strings (e.g., 'Jans::Action::"Read"').
    /// :param resources: List of EntityData representing resource entities.
    /// :returns: A list of PolicyMetadata objects for matching policies.
    /// :raises AuthorizeError: If token validation or policy matching fails.
    fn get_matching_policies_multi_issuer(
        &self,
        tokens: Vec<TokenInput>,
        actions: Vec<String>,
        resources: Vec<EntityData>,
    ) -> Result<Vec<PolicyMetadata>, PyErr> {
        let tokens: Vec<cedarling::TokenInput> =
            tokens.into_iter().map(std::convert::Into::into).collect();
        let resources: Vec<cedarling::EntityData> = resources
            .into_iter()
            .map(std::convert::Into::into)
            .collect();
        let result = self
            .inner
            .get_matching_policies_multi_issuer(&tokens, &actions, &resources)
            .map_err(authorize_error_to_py)?;
        Ok(result.into_iter().map(std::convert::Into::into).collect())
    }

    /// Merge the annotations (`@key("value")`) of the given policies into a single dict.
    ///
    /// Intended for resolving the determining policies of an authorization decision:
    /// pass `list(result.response().diagnostics.reason)`.
    ///
    /// Lossy: if the same annotation key appears on several policies, one value wins
    /// arbitrarily. Use `annotation_values` / `annotations_by_policy` when duplicates
    /// matter. Unknown policy IDs are silently skipped.
    ///
    /// :param policy_ids: List of policy ID strings.
    /// :returns: A dict mapping annotation keys to values.
    fn annotations_map(&self, policy_ids: Vec<String>) -> HashMap<String, String> {
        let ids: Vec<PolicyId> = policy_ids.iter().map(PolicyId::new).collect();
        self.inner.annotations_map(ids.iter())
    }

    /// Collect every value of the annotation `key` across the given policies,
    /// preserving duplicates. Unknown policy IDs are silently skipped.
    ///
    /// :param policy_ids: List of policy ID strings.
    /// :param key: The annotation key to look up.
    /// :returns: A list of annotation values.
    fn annotation_values(&self, policy_ids: Vec<String>, key: &str) -> Vec<String> {
        let ids: Vec<PolicyId> = policy_ids.iter().map(PolicyId::new).collect();
        self.inner.annotation_values(ids.iter(), key)
    }

    /// Return the annotations of each given policy, grouped by policy ID
    /// the loss-free companion to `annotations_map`. Unknown policy IDs are
    /// silently skipped.
    ///
    /// :param policy_ids: List of policy ID strings.
    /// :returns: A dict mapping policy IDs to their annotation dicts.
    fn annotations_by_policy(
        &self,
        policy_ids: Vec<String>,
    ) -> HashMap<String, HashMap<String, String>> {
        let ids: Vec<PolicyId> = policy_ids.iter().map(PolicyId::new).collect();
        self.inner.annotations_by_policy(ids.iter())
    }

    /// Return logs and remove them from the storage
    fn pop_logs(&self) -> PyResult<Vec<Py<PyAny>>> {
        let logs = self.inner.pop_logs();
        Python::attach(|py| -> PyResult<Vec<Py<PyAny>>> {
            logs.iter()
                .map(|entry| log_entry_to_py(py, entry))
                .collect::<PyResult<Vec<Py<PyAny>>>>()
        })
    }

    /// Get specific log entry
    fn get_log_by_id(&self, id: &str) -> PyResult<Option<Py<PyAny>>> {
        // It doesn't follow a functional approach because handling all types properly challenging
        // and this code easy to read
        if let Some(entry) = self.inner.get_log_by_id(id) {
            let py_obj =
                Python::attach(|py| -> PyResult<Py<PyAny>> { log_entry_to_py(py, &entry) })?;
            Ok(Some(py_obj))
        } else {
            Ok(None)
        }
    }

    /// Returns a list of all log ids
    fn get_log_ids(&self) -> Vec<String> {
        self.inner.get_log_ids()
    }

    /// Returns a list of log entries by tag.
    /// Tag can be `log_kind`, `log_level`.
    fn get_logs_by_tag(&self, tag: &str) -> PyResult<Vec<Py<PyAny>>> {
        let logs = self.inner.get_logs_by_tag(tag);

        Python::attach(|py| -> PyResult<Vec<Py<PyAny>>> {
            logs.iter()
                .map(|entry| log_entry_to_py(py, entry))
                .collect::<PyResult<Vec<Py<PyAny>>>>()
        })
    }

    /// Returns a list of log entries by request id.
    fn get_logs_by_request_id(&self, request_id: &str) -> PyResult<Vec<Py<PyAny>>> {
        let logs = self.inner.get_logs_by_request_id(request_id);
        Python::attach(|py| -> PyResult<Vec<Py<PyAny>>> {
            logs.iter()
                .map(|entry| log_entry_to_py(py, entry))
                .collect::<PyResult<Vec<Py<PyAny>>>>()
        })
    }

    /// Returns a list of all log entries by request id and tag.
    /// Tag can be `log_kind`, `log_level`.
    fn get_logs_by_request_id_and_tag(&self, id: &str, tag: &str) -> PyResult<Vec<Py<PyAny>>> {
        let logs = self.inner.get_logs_by_request_id_and_tag(id, tag);

        Python::attach(|py| -> PyResult<Vec<Py<PyAny>>> {
            logs.iter()
                .map(|entry| log_entry_to_py(py, entry))
                .collect::<PyResult<Vec<Py<PyAny>>>>()
        })
    }

    /// Closes the connections to the Lock Server and pushes all available logs.
    fn shut_down(&self) {
        self.inner.shut_down();
    }

    /// Push a value into the data store with an optional TTL.
    ///
    /// If the key already exists, the value will be replaced.
    /// If TTL is not provided, the default TTL from configuration is used.
    ///
    /// :param key: The key for the data entry
    /// :param value: The value to store (dict, list, str, int, float, bool)
    /// :param ttl_secs: Optional TTL in seconds (None uses default from config)
    /// :raises DataErrorCtx: If the operation fails
    #[pyo3(signature = (key, value, ttl_secs = None))]
    fn push_data_ctx(
        &self,
        key: &str,
        value: Bound<'_, PyAny>,
        ttl_secs: Option<u64>,
    ) -> PyResult<()> {
        let json_value: serde_json::Value = from_pyobject(value).map_err(|err| err.0)?;

        let ttl = ttl_secs.map(Duration::from_secs);
        self.inner
            .push_data_ctx(key, json_value, ttl)
            .map_err(data_error_to_py)?;
        Ok(())
    }

    /// Get a value from the data store by key.
    ///
    /// Returns None if the key doesn't exist or the entry has expired.
    /// If metrics are enabled, increments the access count for the entry.
    ///
    /// :param key: The key to retrieve
    /// :returns: The value as a Python object, or None if not found
    /// :raises DataErrorCtx: If the operation fails
    fn get_data_ctx(&self, key: &str, py: Python) -> PyResult<Option<Py<PyAny>>> {
        match self.inner.get_data_ctx(key).map_err(data_error_to_py)? {
            Some(value) => {
                let py_obj = to_pyobject(py, &value)
                    .map(pyo3::Bound::unbind)
                    .map_err(|err| err.0)?;
                Ok(Some(py_obj))
            },
            None => Ok(None),
        }
    }

    /// Get a data entry with full metadata by key.
    ///
    /// Returns None if the key doesn't exist or the entry has expired.
    /// Includes metadata like creation time, expiration, access count, and type.
    ///
    /// :param key: The key to retrieve
    /// :returns: A DataEntry object with metadata, or None if not found
    /// :raises DataErrorCtx: If the operation fails
    fn get_data_entry_ctx(&self, key: &str) -> PyResult<Option<DataEntry>> {
        match self
            .inner
            .get_data_entry_ctx(key)
            .map_err(data_error_to_py)?
        {
            Some(entry) => Ok(Some(entry.into())),
            None => Ok(None),
        }
    }

    /// Remove a value from the data store by key.
    ///
    /// :param key: The key to remove
    /// :returns: True if the key existed and was removed, False otherwise
    /// :raises DataErrorCtx: If the operation fails
    fn remove_data_ctx(&self, key: &str) -> PyResult<bool> {
        self.inner.remove_data_ctx(key).map_err(data_error_to_py)
    }

    /// Clear all entries from the data store.
    ///
    /// :raises DataErrorCtx: If the operation fails
    fn clear_data_ctx(&self) -> PyResult<()> {
        self.inner.clear_data_ctx().map_err(data_error_to_py)
    }

    /// List all entries with their metadata.
    ///
    /// Returns a list of DataEntry objects containing key, value, type, and timing metadata.
    ///
    /// :returns: A list of DataEntry objects
    /// :raises DataErrorCtx: If the operation fails
    fn list_data_ctx(&self) -> PyResult<Vec<DataEntry>> {
        self.inner
            .list_data_ctx()
            .map(|entries| entries.into_iter().map(std::convert::Into::into).collect())
            .map_err(data_error_to_py)
    }

    /// Get statistics about the data store.
    ///
    /// Returns current entry count, capacity limits, and configuration state.
    ///
    /// :returns: A DataStoreStats object
    /// :raises DataErrorCtx: If the operation fails
    fn get_stats_ctx(&self) -> PyResult<DataStoreStats> {
        self.inner
            .get_stats_ctx()
            .map(std::convert::Into::into)
            .map_err(data_error_to_py)
    }

    /// Destructive read: returns the telemetry metrics snapshot and resets
    /// the counters for the next interval.
    ///
    /// Only available when `CEDARLING_METRICS_COLLECTION` is enabled and no
    /// Lock telemetry ticker owns the collector (raises `ValueError` when
    /// Lock telemetry owns the collector, i.e. whenever
    /// `CEDARLING_LOCK_TELEMETRY_INTERVAL` is set, even if the Lock
    /// server has no telemetry endpoint). `interval` is a
    /// `datetime.timedelta` with sub-second precision.
    fn drain_metrics(&self) -> PyResult<MetricsSnapshot> {
        self.inner
            .drain_metrics()
            .map(std::convert::Into::into)
            .map_err(|e| PyValueError::new_err(e.to_string()))
    }

    /// Returns the ID of the currently published policy store, if it carries one.
    fn policy_store_id(&self) -> Option<String> {
        self.inner.policy_store_id()
    }

    /// Returns true if the trusted issuer with the given name (its `issuer`) is loaded.
    fn is_trusted_issuer_loaded_by_name(&self, issuer_name: &str) -> bool {
        self.inner.is_trusted_issuer_loaded_by_name(issuer_name)
    }

    /// Returns true if trusted issuer with the given iss claim is loaded.
    fn is_trusted_issuer_loaded_by_iss(&self, iss_claim: &str) -> bool {
        self.inner.is_trusted_issuer_loaded_by_iss(iss_claim)
    }

    /// Returns total number of configured trusted issuers.
    fn total_issuers(&self) -> usize {
        self.inner.total_issuers()
    }

    /// Returns number of successfully loaded trusted issuers.
    fn loaded_trusted_issuers_count(&self) -> usize {
        self.inner.loaded_trusted_issuers_count()
    }

    /// Returns ids of successfully loaded trusted issuers.
    fn loaded_trusted_issuer_ids(&self) -> Vec<String> {
        self.inner.loaded_trusted_issuer_ids().into_iter().collect()
    }

    /// Returns ids of trusted issuers that failed to load.
    fn failed_trusted_issuer_ids(&self) -> Vec<String> {
        self.inner.failed_trusted_issuer_ids().into_iter().collect()
    }
}

/// MetricsSnapshot
/// ================
///
/// Destructive read: telemetry metrics snapshot with per-policy stats, error
/// counters, and operational counters for the current interval. Draining
/// resets the counters, so use a single consumer.
///
/// Attributes
/// ----------
/// policy_stats : dict
///     Per-policy evaluation counts (`policy_id`, `policy_id.allow`,
///     `policy_id.deny`)
/// error_counters : dict
///     Classified error counters keyed by error metric key
/// operational_stats : dict
///     Operational counters and gauges (authorization, cache, JWT, data, lock)
/// interval : datetime.timedelta
///     Duration of the snapshot interval with sub-second precision.
#[derive(Debug, Clone)]
#[pyclass(get_all, from_py_object)]
pub struct MetricsSnapshot {
    /// Per-policy evaluation counts.
    policy_stats: HashMap<String, i64>,
    /// Classified error counters.
    error_counters: HashMap<String, i64>,
    /// Operational counters and gauges.
    operational_stats: HashMap<String, i64>,
    /// Duration of the snapshot interval with sub-second precision.
    interval: Duration,
}

impl From<cedarling::MetricsSnapshot> for MetricsSnapshot {
    fn from(value: cedarling::MetricsSnapshot) -> Self {
        Self {
            policy_stats: value.policy_stats,
            error_counters: value.error_counters,
            operational_stats: value.operational_stats,
            interval: value.interval,
        }
    }
}

fn log_entry_to_py(gil: Python, entry: &LogJson) -> PyResult<Py<PyAny>> {
    to_pyobject(gil, &entry.to_value())
        .map(pyo3::Bound::unbind)
        .map_err(|err| err.0)
}
