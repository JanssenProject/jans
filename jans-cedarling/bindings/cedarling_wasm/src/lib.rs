// This software is available under the Apache-2.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2024, Gluu, Inc.

#![allow(
    clippy::needless_pass_by_value,
    reason = "wasm_bindgen passes JS arguments as owned values"
)]

use cedarling::bindings::cedar_policy;
use cedarling::{
    AuthorizeMultiIssuerRequest, BatchAuthorizeMultiIssuerRequest,
    BatchAuthorizeResponse as CedarBatchAuthorizeResponse, BatchAuthorizeUnsignedRequest,
    BatchItemError as CedarBatchItemError, BootstrapConfig, BootstrapConfigRaw, DataApi,
    DataEntry as CedarDataEntry, DataStoreStats as CedarDataStoreStats,
    DropReason as CedarDropReason, DroppedToken as CedarDroppedToken, LogJson, LogStorage,
    MetricsSnapshot as CedarMetricsSnapshot, PolicyId, RequestUnsigned, TrustedIssuerLoadingInfo,
};
use serde::ser::{Serialize, SerializeStruct, Serializer};
use serde_json::json;
use serde_wasm_bindgen::Error;
use std::collections::HashMap;
use std::rc::Rc;
use std::time::Duration;
use wasm_bindgen::prelude::*;
use wasm_bindgen_futures::js_sys::{self, Array, Map, Object, Reflect};

mod custom_policies;
use custom_policies::custom_policies_to_core;
pub use custom_policies::{CustomPolicies, CustomPoliciesRef};

#[cfg(test)]
mod tests;

/// The instance of the Cedarling application.
#[wasm_bindgen]
#[derive(Clone)]
pub struct Cedarling {
    instance: cedarling::Cedarling,
}

/// A WASM wrapper for the Rust `cedarling::MultiIssuerAuthorizeResult` struct.
/// Represents the result of a multi-issuer authorization request.
#[wasm_bindgen]
#[derive(Clone, Debug, serde::Serialize)]
pub struct MultiIssuerAuthorizeResult {
    /// Result of Cedar policy authorization
    #[wasm_bindgen(getter_with_clone)]
    pub response: AuthorizeResultResponse,

    /// Result of authorization
    /// true means `ALLOW`
    /// false means `Deny`
    pub decision: bool,

    /// Request ID of the authorization request
    #[wasm_bindgen(getter_with_clone)]
    pub request_id: String,

    /// Tokens the caller supplied that were not used in this decision.
    ///
    /// Read it from JS via [`Self::dropped_tokens`] or `jsonString`. Omitted
    /// from the JSON form when empty.
    #[serde(skip_serializing_if = "Vec::is_empty")]
    dropped_tokens: Vec<CedarDroppedToken>,
}

#[wasm_bindgen]
impl MultiIssuerAuthorizeResult {
    /// Convert `MultiIssuerAuthorizeResult` to json string value
    #[wasm_bindgen(js_name = jsonString)]
    #[must_use]
    pub fn json_string(&self) -> String {
        json!(self).to_string()
    }

    /// Tokens dropped from this decision (empty when every token was used).
    #[wasm_bindgen(js_name = droppedTokens)]
    pub fn dropped_tokens(&self) -> Vec<DroppedToken> {
        self.dropped_tokens
            .iter()
            .cloned()
            .map(DroppedToken::from)
            .collect()
    }
}

/// A token the caller supplied that multi-issuer authorization did not use,
/// identified by its input `mapping` and zero-based `index`.
#[wasm_bindgen]
#[derive(Clone, Debug)]
pub struct DroppedToken {
    inner: CedarDroppedToken,
}

#[wasm_bindgen]
impl DroppedToken {
    /// Cedar entity-type mapping of the dropped input.
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn mapping(&self) -> String {
        self.inner.mapping.clone()
    }

    /// Zero-based position of the token in the request's `tokens` array.
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn index(&self) -> usize {
        self.inner.index
    }

    /// Why the token was dropped.
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn reason(&self) -> DropReason {
        DropReason {
            inner: self.inner.reason.clone(),
        }
    }

    /// Same object as the core JSON form, so `JSON.stringify` works.
    #[wasm_bindgen(js_name = toJSON)]
    pub fn to_json(&self) -> Result<JsValue, Error> {
        to_object_recursive(serde_wasm_bindgen::to_value(&self.inner)?)
    }
}

impl From<CedarDroppedToken> for DroppedToken {
    fn from(inner: CedarDroppedToken) -> Self {
        Self { inner }
    }
}

/// Why a token was dropped; same shape as the core JSON `reason` object.
#[wasm_bindgen]
#[derive(Clone, Debug)]
pub struct DropReason {
    inner: CedarDropReason,
}

#[wasm_bindgen]
impl DropReason {
    /// Stable snake-case slug, e.g. `jwt_validation_failed`.
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn kind(&self) -> String {
        self.inner.slug().to_string()
    }

    /// Stable detail slug for `invalid_input` (`empty_mapping` /
    /// `empty_payload`); `undefined` otherwise.
    #[wasm_bindgen(getter)]
    pub fn detail(&self) -> Option<String> {
        self.inner.detail().map(str::to_string)
    }

    /// Claim-free human-readable message; non-empty for every reason.
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn message(&self) -> String {
        self.inner.message()
    }

    /// Same object as the core JSON form, so `JSON.stringify` works.
    #[wasm_bindgen(js_name = toJSON)]
    pub fn to_json(&self) -> Result<JsValue, Error> {
        to_object_recursive(serde_wasm_bindgen::to_value(&self.inner)?)
    }
}

impl From<cedarling::MultiIssuerAuthorizeResult> for MultiIssuerAuthorizeResult {
    fn from(value: cedarling::MultiIssuerAuthorizeResult) -> Self {
        Self {
            response: AuthorizeResultResponse {
                inner: Rc::new(value.response),
            },
            decision: value.decision,
            request_id: value.request_id,
            dropped_tokens: value.dropped_tokens,
        }
    }
}

/// Creates a Cedarling application from bootstrap properties.
///
/// # Arguments
///
/// * `config` - A JavaScript `Map` or plain object of Cedarling
///   bootstrap-property names and values.
///
/// # Example
///
/// ```javascript
/// await initWasm();
/// const cedarling = await init({
///   CEDARLING_APPLICATION_NAME: "task-api",
///   CEDARLING_POLICY_STORE_URI: "https://example.com/policy-store.cjar",
///   CEDARLING_LOG_TYPE: "memory",
///   CEDARLING_LOG_TTL: 120,
/// });
/// ```
#[wasm_bindgen]
pub async fn init(config: JsValue) -> Result<Cedarling, Error> {
    if config.is_instance_of::<Map>() {
        // convert to map
        let config_map: Map = config.unchecked_into();
        Cedarling::new_from_map(config_map).await
    } else if let Some(config_object) = Object::try_from(&config) {
        Cedarling::new(config_object).await
    } else {
        Err(Error::new("config should be Map or Object"))
    }
}

/// Create a new instance of the Cedarling application from archive bytes.
///
/// This function allows loading a policy store from a Cedar Archive (.cjar)
/// that was fetched with custom logic (e.g., with authentication headers).
///
/// # Arguments
/// * `config` - Bootstrap configuration (Map or Object) without a policy-store
///   source property. The archive bytes provide the policy store. With
///   `CEDARLING_POLICY_STORE_SIGSTORE_MODE: "enforce"`, also set
///   `CEDARLING_POLICY_STORE_SIGSTORE_BUNDLE_URI` to the bundle's URL.
/// * `archive_bytes` - The .cjar archive bytes (`Uint8Array`)
///
/// # Example
/// ```javascript
/// await initWasm();
/// const config = {
///   CEDARLING_APPLICATION_NAME: "task-api",
///   CEDARLING_LOG_TYPE: "memory",
///   CEDARLING_LOG_TTL: 120,
/// };
/// const response = await fetch("https://example.com/policy-store.cjar", {
///   headers: { Authorization: "Bearer <token>" },
/// });
/// if (!response.ok) throw new Error("Unable to fetch policy store");
/// const archiveBytes = new Uint8Array(await response.arrayBuffer());
/// const cedarling = await initFromArchiveBytes(config, archiveBytes);
/// ```
#[wasm_bindgen(js_name = initFromArchiveBytes)]
pub async fn init_from_archive_bytes(
    config: JsValue,
    archive_bytes: js_sys::Uint8Array,
) -> Result<Cedarling, Error> {
    use cedarling::PolicyStoreSource;

    // Convert Uint8Array to Vec<u8>
    let bytes: Vec<u8> = archive_bytes.to_vec();

    // Parse the config
    let config_object = if config.is_instance_of::<Map>() {
        let config_map: Map = config.unchecked_into();
        Object::from_entries(&config_map.unchecked_into())?
    } else if let Some(obj) = Object::try_from(&config) {
        obj.clone()
    } else {
        return Err(Error::new("config should be Map or Object"));
    };

    let mut raw_config: BootstrapConfigRaw = serde_wasm_bindgen::from_value(config_object.into())?;

    // Clear any existing policy store sources to avoid conflicts
    // We'll set a dummy source temporarily to satisfy validation, then override with ArchiveBytes
    raw_config.local_policy_store = None;
    raw_config.policy_store_uri = None;
    // Set a dummy .cjar file path to satisfy validation (will be overridden below)
    raw_config.policy_store_local_fn = Some("dummy.cjar".to_string());

    let mut bootstrap_config = BootstrapConfig::from_raw_config(&raw_config).map_err(Error::new)?;

    // Override the policy store source with the archive bytes
    bootstrap_config.policy_store_config.source = PolicyStoreSource::ArchiveBytes(bytes);

    cedarling::Cedarling::new(&bootstrap_config)
        .await
        .map(|instance| Cedarling { instance })
        .map_err(Error::new)
}

#[wasm_bindgen]
impl Cedarling {
    /// Creates a Cedarling application from bootstrap properties.
    ///
    /// # Arguments
    ///
    /// * `config` - A plain object of Cedarling bootstrap-property names and values.
    ///
    /// # Example
    ///
    /// ```javascript
    /// await initWasm();
    /// const cedarling = await Cedarling.new({
    ///   CEDARLING_APPLICATION_NAME: "task-api",
    ///   CEDARLING_POLICY_STORE_URI: "https://example.com/policy-store.cjar",
    ///   CEDARLING_LOG_TYPE: "memory",
    ///   CEDARLING_LOG_TTL: 120,
    /// });
    /// ```
    pub async fn new(config: &Object) -> Result<Cedarling, Error> {
        let config: BootstrapConfigRaw = serde_wasm_bindgen::from_value(config.into())?;

        let config = BootstrapConfig::from_raw_config(&config).map_err(Error::new)?;

        cedarling::Cedarling::new(&config)
            .await
            .map(|instance| Cedarling { instance })
            .map_err(Error::new)
    }

    /// Creates a new Cedarling application from a JavaScript `Map`.
    ///
    /// # Arguments
    ///
    /// * `config` - A `Map` of Cedarling bootstrap-property names and values.
    ///
    /// # Example
    ///
    /// ```javascript
    /// await initWasm();
    /// const cedarling = await Cedarling.newFromMap(new Map([
    ///   ["CEDARLING_APPLICATION_NAME", "task-api"],
    ///   ["CEDARLING_POLICY_STORE_URI", "https://example.com/policy-store.cjar"],
    ///   ["CEDARLING_LOG_TYPE", "memory"],
    ///   ["CEDARLING_LOG_TTL", 120],
    /// ]));
    /// ```
    #[wasm_bindgen(js_name = newFromMap)]
    pub async fn new_from_map(config: Map) -> Result<Cedarling, Error> {
        let conf_js_val = config.unchecked_into();

        let conf_object = Object::from_entries(&conf_js_val)?;
        Self::new(&conf_object).await
    }

    /// Authorize a request whose principal (optional), action, resource and
    /// context the caller supplies as entity data.
    ///
    /// When `principal` is omitted / `null` on the JS side the core uses Cedar
    /// partial evaluation; residual-dependent requests fail closed with
    /// `Decision::Deny` and surface residual policy ids in
    /// `response.diagnostics.reason`.
    ///
    /// # Arguments
    ///
    /// * `request` - JSON string representation of [`RequestUnsigned`].
    /// * `custom_policies` - Policies that decide together with the store's. Free the
    ///   handle after the call settles. A `custom_policies` member in `request` is ignored.
    ///
    /// # Example
    ///
    /// ```javascript
    /// const result = await cedarling.authorize(JSON.stringify(request));
    /// ```
    #[wasm_bindgen(js_name = authorize)]
    pub async fn authorize(
        &self,
        request: &str,
        custom_policies: Option<CustomPoliciesRef>,
    ) -> Result<AuthorizeResult, Error> {
        let mut cedar_request: RequestUnsigned = serde_json::from_str(request)
            .map_err(|e| Error::new(format!("invalid request JSON: {e}")))?;
        cedar_request.custom_policies = custom_policies_to_core(custom_policies)?;
        let result = self
            .instance
            .authorize(cedar_request)
            .await
            .map_err(Error::new)?;
        Ok(result.into())
    }

    /// Old name of `authorize`.
    ///
    /// @deprecated Deprecated since 2.8.0, removed in 2.10.0: use authorize
    #[wasm_bindgen(js_name = authorizeUnsigned)]
    pub async fn authorize_unsigned(&self, request: &str) -> Result<AuthorizeResult, Error> {
        self.authorize(request, None).await
    }

    /// Authorize multi-issuer request.
    /// Makes authorization decision based on multiple JWT tokens from different issuers.
    ///
    /// # Arguments
    ///
    /// * `request` - JSON string representation of [`AuthorizeMultiIssuerRequest`].
    /// * `custom_policies` - Policies that decide together with the store's. Free the
    ///   handle after the call settles. A `custom_policies` member in `request` is ignored.
    ///
    /// # Example
    ///
    /// ```javascript
    /// const result = await cedarling.authorizeMultiIssuer(JSON.stringify(request));
    /// ```
    #[wasm_bindgen(js_name = authorizeMultiIssuer)]
    pub async fn authorize_multi_issuer(
        &self,
        request: &str,
        custom_policies: Option<CustomPoliciesRef>,
    ) -> Result<MultiIssuerAuthorizeResult, Error> {
        let mut cedar_request: AuthorizeMultiIssuerRequest = serde_json::from_str(request)
            .map_err(|e| Error::new(format!("invalid request JSON: {e}")))?;
        cedar_request.custom_policies = custom_policies_to_core(custom_policies)?;
        let result = self
            .instance
            .authorize_multi_issuer(cedar_request)
            .await
            .map_err(Error::new)?;
        Ok(result.into())
    }

    /// Authorize a batch of requests against one shared principal, with entity
    /// data supplied by the caller.
    ///
    /// Setup work (principal build + pushed-data snapshot) runs once and each
    /// item is evaluated in input order. Results are returned inside a
    /// [`BatchAuthorizeUnsignedResponse`] carrying the shared `batch_id`.
    /// Batch-level failures (validation, principal parse) reject the whole
    /// call; per-item failures are returned as `BatchItemError` results and
    /// exposed by WASM with `is_ok=false` and `error`, while genuine Cedar
    /// denials remain `AuthorizeResult` values with `decision=false`.
    /// # Arguments
    ///
    /// * `request` - JSON string representation of [`BatchAuthorizeUnsignedRequest`].
    /// * `custom_policies` - Policies that decide together with the store's. Free the
    ///   handle after the call settles. A `custom_policies` member in `request` is ignored.
    ///
    /// # Example
    ///
    /// ```javascript
    /// const result = await cedarling.authorizeBatch(JSON.stringify(batchRequest));
    /// ```
    #[wasm_bindgen(js_name = authorizeBatch)]
    pub async fn authorize_batch(
        &self,
        request: &str,
        custom_policies: Option<CustomPoliciesRef>,
    ) -> Result<BatchAuthorizeUnsignedResponse, Error> {
        let mut cedar_request: BatchAuthorizeUnsignedRequest = serde_json::from_str(request)
            .map_err(|e| Error::new(format!("invalid request JSON: {e}")))?;
        cedar_request.custom_policies = custom_policies_to_core(custom_policies)?;
        let response = self
            .instance
            .authorize_batch(cedar_request)
            .await
            .map_err(Error::new)?;
        Ok(response.into())
    }

    /// Old name of `authorizeBatch`.
    ///
    /// @deprecated Deprecated since 2.8.0, removed in 2.10.0: use authorizeBatch
    #[wasm_bindgen(js_name = authorizeUnsignedBatch)]
    pub async fn authorize_unsigned_batch(
        &self,
        request: &str,
    ) -> Result<BatchAuthorizeUnsignedResponse, Error> {
        self.authorize_batch(request, None).await
    }

    /// Authorize a batch of multi-issuer requests against one shared token set.
    ///
    /// Tokens are validated and token/issuer entities are built once, then
    /// each item is evaluated in input order. Batch-level failures (validation,
    /// JWT verification, status-list refresh) reject the whole call; per-item
    /// failures are returned as `BatchItemError` results and exposed by WASM
    /// with `is_ok=false` and `error`, while genuine Cedar denials remain
    /// `AuthorizeResult` values with `decision=false`.
    ///
    /// # Arguments
    ///
    /// * `request` - JSON string representation of [`BatchAuthorizeMultiIssuerRequest`].
    /// * `custom_policies` - Policies that decide together with the store's. Free the
    ///   handle after the call settles. A `custom_policies` member in `request` is ignored.
    ///
    /// # Example
    ///
    /// ```javascript
    /// const result = await cedarling.authorizeMultiIssuerBatch(JSON.stringify(batchRequest));
    /// ```
    #[wasm_bindgen(js_name = authorizeMultiIssuerBatch)]
    pub async fn authorize_multi_issuer_batch(
        &self,
        request: &str,
        custom_policies: Option<CustomPoliciesRef>,
    ) -> Result<BatchAuthorizeMultiIssuerResponse, Error> {
        let mut cedar_request: BatchAuthorizeMultiIssuerRequest = serde_json::from_str(request)
            .map_err(|e| Error::new(format!("invalid request JSON: {e}")))?;
        cedar_request.custom_policies = custom_policies_to_core(custom_policies)?;
        let response = self
            .instance
            .authorize_multi_issuer_batch(cedar_request)
            .await
            .map_err(Error::new)?;
        Ok(response.into())
    }

    /// Merge the annotations (`@key("value")`) of the given policies into a single object.
    ///
    /// Intended for resolving the determining policies of an authorization decision:
    /// pass `result.response.diagnostics.reason`.
    ///
    /// Lossy: if the same annotation key appears on several policies, one value wins
    /// arbitrarily. Use `annotationValues` / `annotationsByPolicy` when duplicates
    /// matter. Unknown policy IDs are silently skipped.
    ///
    /// # Arguments
    ///
    /// * `policy_ids` - List of policy IDs whose annotations should be merged into
    ///   a single object. Typically `result.response.diagnostics.reason` from an
    ///   authorization result.
    ///
    /// # Example
    ///
    /// ```javascript
    /// const annotations = cedarling.annotationsMap(result.response.diagnostics.reason);
    /// // { redirect: "/upgrade", tier: "premium" }
    /// ```
    #[wasm_bindgen(js_name = annotationsMap)]
    pub fn annotations_map(&self, policy_ids: Vec<String>) -> Result<JsValue, Error> {
        let ids: Vec<PolicyId> = policy_ids.iter().map(PolicyId::new).collect();
        let annotations = self.instance.annotations_map(ids.iter());
        to_object_recursive(serde_wasm_bindgen::to_value(&annotations)?)
    }

    /// Collect every value of the annotation `key` across the given policies,
    /// preserving duplicates. Unknown policy IDs are silently skipped.
    ///
    /// # Arguments
    ///
    /// * `policy_ids` - List of policy IDs to search. Typically
    ///   `result.response.diagnostics.reason` from an authorization result.
    /// * `key` - The annotation key to collect values for (e.g. `"redirect"`).
    ///
    /// # Example
    ///
    /// ```javascript
    /// const redirects = cedarling.annotationValues(
    ///   result.response.diagnostics.reason,
    ///   "redirect",
    /// );
    /// // ["/upgrade"]
    /// ```
    #[wasm_bindgen(js_name = annotationValues)]
    pub fn annotation_values(&self, policy_ids: Vec<String>, key: &str) -> Vec<String> {
        let ids: Vec<PolicyId> = policy_ids.iter().map(PolicyId::new).collect();
        self.instance.annotation_values(ids.iter(), key)
    }

    /// Return the annotations of each given policy, grouped by policy ID. It is
    /// the loss-free companion to `annotationsMap`. Unknown policy IDs are
    /// silently skipped.
    ///
    /// # Arguments
    ///
    /// * `policy_ids` - List of policy IDs whose annotations should be returned
    ///   grouped by policy ID. Typically `result.response.diagnostics.reason` from
    ///   an authorization result.
    ///
    /// # Example
    ///
    /// ```javascript
    /// const byPolicy = cedarling.annotationsByPolicy(result.response.diagnostics.reason);
    /// // { "5": { redirect: "/upgrade", tier: "premium" } }
    /// ```
    #[wasm_bindgen(js_name = annotationsByPolicy)]
    pub fn annotations_by_policy(&self, policy_ids: Vec<String>) -> Result<JsValue, Error> {
        let ids: Vec<PolicyId> = policy_ids.iter().map(PolicyId::new).collect();
        let by_policy = self.instance.annotations_by_policy(ids.iter());
        to_object_recursive(serde_wasm_bindgen::to_value(&by_policy)?)
    }

    /// Returns all retained memory logs and removes them from storage.
    /// Other log configurations return an empty array.
    ///
    /// # Arguments
    ///
    /// None.
    ///
    /// # Example
    ///
    /// ```javascript
    /// const logs = cedarling.popLogs();
    /// ```
    #[wasm_bindgen(js_name = popLogs)]
    pub fn pop_logs(&self) -> Result<Array, Error> {
        self.instance.pop_logs().iter().map(log_to_js).collect()
    }

    /// Returns one retained memory log by ID, or `null` when it is not retained.
    ///
    /// # Arguments
    ///
    /// * `id` - The retained log identifier.
    ///
    /// # Example
    ///
    /// ```javascript
    /// const log = cedarling.getLogById("request-id");
    /// ```
    #[wasm_bindgen(js_name = getLogById)]
    pub fn get_log_by_id(&self, id: &str) -> Result<JsValue, Error> {
        self.instance
            .get_log_by_id(id)
            .map_or(Ok(JsValue::NULL), |log| log_to_js(&log))
    }

    /// Returns identifiers for all retained memory logs.
    ///
    /// # Arguments
    ///
    /// None.
    ///
    /// # Example
    ///
    /// ```javascript
    /// const ids = cedarling.getLogIds();
    /// ```
    #[wasm_bindgen(js_name = getLogIds)]
    #[must_use]
    pub fn get_log_ids(&self) -> Array {
        let result = Array::new();
        for log_id in self.instance.get_log_ids() {
            let js_id = log_id.into();
            result.push(&js_id);
        }
        result
    }

    /// Returns retained memory logs matching an indexed value.
    ///
    /// # Arguments
    ///
    /// * `tag` - A log kind (`"System"`, `"Decision"`, or `"Metric"`) or a
    ///   system-log level such as `"DEBUG"`.
    ///
    /// # Example
    ///
    /// ```javascript
    /// const logs = cedarling.getLogsByTag("System");
    /// ```
    #[wasm_bindgen(js_name = getLogsByTag)]
    pub fn get_logs_by_tag(&self, tag: &str) -> Result<Vec<JsValue>, Error> {
        self.instance
            .get_logs_by_tag(tag)
            .iter()
            .map(log_to_js)
            .collect()
    }

    /// Returns retained memory logs for one request ID.
    ///
    /// # Arguments
    ///
    /// * `requestId` - The request identifier to match.
    ///
    /// # Example
    ///
    /// ```javascript
    /// const logs = cedarling.getLogsByRequestId("request-id");
    /// ```
    #[wasm_bindgen(js_name = getLogsByRequestId)]
    pub fn get_logs_by_request_id(&self, request_id: &str) -> Result<Vec<JsValue>, Error> {
        self.instance
            .get_logs_by_request_id(request_id)
            .iter()
            .map(log_to_js)
            .collect()
    }

    /// Returns retained memory logs matching one request ID and indexed value.
    ///
    /// # Arguments
    ///
    /// * `requestId` - The request identifier to match.
    /// * `tag` - A log kind (`"System"`, `"Decision"`, or `"Metric"`) or a
    ///   system-log level such as `"DEBUG"`.
    ///
    /// # Example
    ///
    /// ```javascript
    /// const logs = cedarling.getLogsByRequestIdAndTag("request-id", "System");
    /// ```
    #[wasm_bindgen(js_name = getLogsByRequestIdAndTag)]
    pub fn get_logs_by_request_id_and_tag(
        &self,
        request_id: &str,
        tag: &str,
    ) -> Result<Vec<JsValue>, Error> {
        self.instance
            .get_logs_by_request_id_and_tag(request_id, tag)
            .iter()
            .map(log_to_js)
            .collect()
    }

    /// Closes Lock Server connections and pushes all available logs.
    ///
    /// # Arguments
    ///
    /// None.
    ///
    /// # Example
    ///
    /// ```javascript
    /// await cedarling.shutDown();
    /// ```
    #[wasm_bindgen(js_name = shutDown)]
    pub async fn shut_down(&self) {
        self.instance.shut_down().await;
    }

    /// Push a value into the data store with an optional TTL.
    /// If the key already exists, the value will be replaced.
    /// If TTL is not provided, the default TTL from configuration is used.
    ///
    /// # Arguments
    ///
    /// * `key` - A string key for the data entry (must not be empty)
    /// * `value` - The value to store (any JSON-serializable JavaScript value: object, array, string, number, boolean)
    /// * `ttl_secs` - Optional TTL in seconds (undefined/null uses default from config)
    ///
    /// # Example
    ///
    /// ```javascript
    /// cedarling.pushDataCtx("user:123", { name: "John", age: 30 }, 3600);
    /// cedarling.pushDataCtx("config", { setting: "value" }); // Uses default TTL
    /// ```
    #[wasm_bindgen(js_name = pushDataCtx)]
    pub fn push_data_ctx(
        &self,
        key: &str,
        value: JsValue,
        ttl_secs: Option<u64>,
    ) -> Result<(), Error> {
        let json_value: serde_json::Value = serde_wasm_bindgen::from_value(value)?;

        // Reject null values on write
        if json_value.is_null() {
            return Err(Error::new("null values are not allowed in data ctx"));
        }

        let ttl = ttl_secs.map(Duration::from_secs);
        self.instance
            .push_data_ctx(key, json_value, ttl)
            .map_err(Error::new)
    }

    /// Get a value from the data store by key.
    /// Returns null if the key doesn't exist or the entry has expired.
    ///
    /// # Arguments
    ///
    /// * `key` - A string key for the data entry to retrieve
    ///
    /// # Example
    ///
    /// ```javascript
    /// const value = cedarling.getDataCtx("user:123");
    /// if (value !== null) {
    ///     console.log(value.name); // "John"
    /// }
    /// ```
    #[wasm_bindgen(js_name = getDataCtx)]
    pub fn get_data_ctx(&self, key: &str) -> Result<JsValue, Error> {
        match self.instance.get_data_ctx(key).map_err(Error::new)? {
            Some(value) => {
                let js_value = serde_wasm_bindgen::to_value(&value)?;
                Ok(to_object_recursive(js_value)?)
            },
            None => Ok(JsValue::NULL),
        }
    }

    /// Get a data entry with full metadata by key.
    /// Returns undefined if the key doesn't exist or the entry has expired.
    ///
    /// # Arguments
    ///
    /// * `key` - A string key for the data entry to retrieve
    ///
    /// # Example
    ///
    /// ```javascript
    /// const entry = cedarling.getDataEntryCtx("user:123");
    /// if (entry !== undefined) {
    ///     console.log(entry.key); // "user:123"
    ///     console.log(entry.value()); // { name: "John", age: 30 }
    ///     console.log(entry.data_type); // "Record"
    ///     console.log(entry.created_at); // "2024-01-01T12:00:00Z"
    ///     console.log(entry.access_count); // 5
    /// }
    /// ```
    #[wasm_bindgen(js_name = getDataEntryCtx)]
    pub fn get_data_entry_ctx(&self, key: &str) -> Result<Option<DataEntry>, Error> {
        match self.instance.get_data_entry_ctx(key).map_err(Error::new)? {
            Some(entry) => {
                let wasm_entry = DataEntry::from(entry);
                Ok(Some(wasm_entry))
            },
            None => Ok(None),
        }
    }

    /// Remove a value from the data store by key.
    /// Returns true if the key existed and was removed, false otherwise.
    ///
    /// # Arguments
    ///
    /// * `key` - A string key for the data entry to remove
    ///
    /// # Example
    ///
    /// ```javascript
    /// const removed = cedarling.removeDataCtx("user:123");
    /// if (removed) {
    ///     console.log("Entry was successfully removed");
    /// }
    /// ```
    #[wasm_bindgen(js_name = removeDataCtx)]
    pub fn remove_data_ctx(&self, key: &str) -> Result<bool, Error> {
        self.instance.remove_data_ctx(key).map_err(Error::new)
    }

    /// Clear all entries from the data store.
    ///
    /// # Arguments
    ///
    /// None.
    ///
    /// # Example
    ///
    /// ```javascript
    /// cedarling.clearDataCtx();
    /// console.log("All data entries cleared");
    /// ```
    #[wasm_bindgen(js_name = clearDataCtx)]
    pub fn clear_data_ctx(&self) -> Result<(), Error> {
        self.instance.clear_data_ctx().map_err(Error::new)
    }

    /// List all entries with their metadata.
    /// Returns an array of `DataEntry` objects.
    ///
    /// # Arguments
    ///
    /// None.
    ///
    /// # Example
    ///
    /// ```javascript
    /// const entries = cedarling.listDataCtx();
    /// entries.forEach(entry => {
    ///     console.log(`${entry.key}: ${entry.data_type} (accessed ${entry.access_count} times)`);
    /// });
    /// ```
    #[wasm_bindgen(js_name = listDataCtx)]
    pub fn list_data_ctx(&self) -> Result<Array, Error> {
        let entries = self.instance.list_data_ctx().map_err(Error::new)?;
        let result = Array::new();
        for entry in entries {
            let wasm_entry = DataEntry::from(entry);
            result.push(&wasm_bindgen::JsValue::from(wasm_entry));
        }
        Ok(result)
    }

    /// Get statistics about the data store.
    ///
    /// # Arguments
    ///
    /// None.
    ///
    /// # Example
    ///
    /// ```javascript
    /// const stats = cedarling.getStatsCtx();
    /// console.log(`Entries: ${stats.entry_count}/${stats.max_entries || 'unlimited'}`);
    /// console.log(`Capacity: ${stats.capacity_usage_percent.toFixed(2)}%`);
    /// console.log(`Total size: ${stats.total_size_bytes} bytes`);
    /// ```
    #[wasm_bindgen(js_name = getStatsCtx)]
    pub fn get_stats_ctx(&self) -> Result<DataStoreStats, Error> {
        self.instance
            .get_stats_ctx()
            .map(std::convert::Into::into)
            .map_err(Error::new)
    }

    /// Destructive read: returns the telemetry metrics snapshot and resets
    /// the counters for the next interval.
    ///
    /// Fails when `CEDARLING_METRICS_COLLECTION` is disabled or whenever
    /// `CEDARLING_LOCK_TELEMETRY_INTERVAL` is set (even if the Lock server
    /// has no telemetry endpoint). `interval_secs` is fractional seconds,
    /// so sub-second intervals are reported exactly.
    ///
    /// # Example
    ///
    /// ```javascript
    /// const snapshot = cedarling.drainMetrics();
    /// console.log(`Requests: ${snapshot.operational_stats.get("authz.requests_total")}`);
    /// ```
    #[wasm_bindgen(js_name = drainMetrics)]
    pub fn drain_metrics(&self) -> Result<MetricsSnapshot, Error> {
        self.instance
            .drain_metrics()
            .map(Into::into)
            .map_err(Error::new)
    }

    /// Get the ID of the currently published policy store, if it carries one.
    ///
    /// `undefined` means the store carries no ID. The value is an opaque,
    /// source-dependent string; it may change after a background refresh.
    ///
    /// # Arguments
    ///
    /// None.
    ///
    /// # Example
    ///
    /// ```javascript
    /// const id = cedarling.policyStoreId();
    /// ```
    #[wasm_bindgen(js_name = policyStoreId)]
    #[must_use]
    pub fn policy_store_id(&self) -> Option<String> {
        self.instance.policy_store_id()
    }

    /// Check whether a trusted issuer was loaded by name.
    ///
    /// # Arguments
    ///
    /// * `issuer_name` - The issuer name, the `issuer` of its token types.
    ///
    /// # Example
    ///
    /// ```javascript
    /// const ok = cedarling.isTrustedIssuerLoadedByName("Acme");
    /// ```
    #[wasm_bindgen(js_name = isTrustedIssuerLoadedByName)]
    #[must_use]
    pub fn is_trusted_issuer_loaded_by_name(&self, issuer_name: &str) -> bool {
        self.instance.is_trusted_issuer_loaded_by_name(issuer_name)
    }

    /// Check whether a trusted issuer was loaded by `iss` claim.
    ///
    /// # Arguments
    ///
    /// * `iss_claim` - Issuer `iss` claim value to check.
    ///
    /// # Example
    ///
    /// ```javascript
    /// const ok = cedarling.isTrustedIssuerLoadedByIss("https://issuer.example.org");
    /// ```
    #[wasm_bindgen(js_name = isTrustedIssuerLoadedByIss)]
    #[must_use]
    pub fn is_trusted_issuer_loaded_by_iss(&self, iss_claim: &str) -> bool {
        self.instance.is_trusted_issuer_loaded_by_iss(iss_claim)
    }

    /// Get the total number of trusted issuer entries discovered.
    ///
    /// # Arguments
    ///
    /// None.
    ///
    /// # Example
    ///
    /// ```javascript
    /// const total = cedarling.totalIssuers();
    /// ```
    #[wasm_bindgen(js_name = totalIssuers)]
    #[must_use]
    pub fn total_issuers(&self) -> usize {
        self.instance.total_issuers()
    }

    /// Get the number of trusted issuers loaded successfully.
    ///
    /// # Arguments
    ///
    /// None.
    ///
    /// # Example
    ///
    /// ```javascript
    /// const loadedCount = cedarling.loadedTrustedIssuersCount();
    /// ```
    #[wasm_bindgen(js_name = loadedTrustedIssuersCount)]
    #[must_use]
    pub fn loaded_trusted_issuers_count(&self) -> usize {
        self.instance.loaded_trusted_issuers_count()
    }

    /// Get trusted issuer identifiers loaded successfully.
    ///
    /// # Arguments
    ///
    /// None.
    ///
    /// # Example
    ///
    /// ```javascript
    /// const ids = cedarling.loadedTrustedIssuerIds();
    /// ```
    #[wasm_bindgen(js_name = loadedTrustedIssuerIds)]
    #[must_use]
    pub fn loaded_trusted_issuer_ids(&self) -> Array {
        let result = Array::new();
        for id in self.instance.loaded_trusted_issuer_ids() {
            result.push(&id.into());
        }
        result
    }

    /// Get trusted issuer identifiers that failed to load.
    ///
    /// # Arguments
    ///
    /// None.
    ///
    /// # Example
    ///
    /// ```javascript
    /// const ids = cedarling.failedTrustedIssuerIds();
    /// ```
    #[wasm_bindgen(js_name = failedTrustedIssuerIds)]
    #[must_use]
    pub fn failed_trusted_issuer_ids(&self) -> Array {
        let result = Array::new();
        for id in self.instance.failed_trusted_issuer_ids() {
            result.push(&id.into());
        }
        result
    }
}

/// `JSON.parse` rounds integers above 2^53; `serde_wasm_bindgen` fails on them.
fn log_to_js(log: &LogJson) -> Result<JsValue, Error> {
    Ok(js_sys::JSON::parse(log.as_str())?)
}

/// recurcive convert [`Map`] to object
fn to_object_recursive(value: JsValue) -> Result<JsValue, Error> {
    if value.is_instance_of::<Map>() {
        // Convert the Map into an Object where keys and values are recursively processed
        let map = Map::from(value);
        let obj = Object::new();
        for entry in map.entries() {
            let entry = Array::unchecked_from_js(entry?);
            let key = entry.get(0);
            let val = to_object_recursive(entry.get(1))?;
            Reflect::set(&obj, &key, &val)?;
        }
        Ok(obj.into())
    } else if value.is_instance_of::<Array>() {
        // Recursively process arrays
        let array = Array::unchecked_from_js(value);
        let serialized_array = Array::new();
        for item in array.iter() {
            serialized_array.push(&to_object_recursive(item)?);
        }
        Ok(serialized_array.into())
    } else if value.is_object() {
        // Recursively process plain objects
        let obj = Object::from(value);
        let keys = Object::keys(&obj);
        let serialized_obj = Object::new();
        for key in keys.iter() {
            let val = Reflect::get(&obj, &key)?;
            Reflect::set(&serialized_obj, &key, &to_object_recursive(val)?)?;
        }
        Ok(serialized_obj.into())
    } else {
        // Return primitive values as-is
        Ok(value)
    }
}

/// A WASM wrapper for the Rust `cedarling::AuthorizeResult` struct.
/// Represents the result of an authorization request.
#[wasm_bindgen]
#[derive(Clone, Debug, serde::Serialize)]
pub struct AuthorizeResult {
    /// Cedar authorization response for the request.
    #[wasm_bindgen(getter_with_clone)]
    pub response: AuthorizeResultResponse,

    /// Result of authorization
    /// true means `ALLOW`
    /// false means `Deny`
    ///
    /// this field is [`bool`] type to be compatible with [authzen Access Evaluation Decision](https://openid.github.io/authzen/#section-6.2.1).
    pub decision: bool,

    /// Request ID of the authorization request
    #[wasm_bindgen(getter_with_clone)]
    pub request_id: String,
}

#[wasm_bindgen]
impl AuthorizeResult {
    /// Convert `AuthorizeResult` to json string value
    #[wasm_bindgen(js_name = jsonString)]
    #[must_use]
    pub fn json_string(&self) -> String {
        json!(self).to_string()
    }
}

impl From<cedarling::AuthorizeResult> for AuthorizeResult {
    fn from(value: cedarling::AuthorizeResult) -> Self {
        Self {
            response: AuthorizeResultResponse {
                inner: Rc::new(value.response),
            },
            decision: value.decision,
            request_id: value.request_id,
        }
    }
}

/// Per-item build failure surfaced inside a batch response at `results[i]`
/// when Cedar couldn't be reached for that item.
#[wasm_bindgen]
#[derive(Clone, Debug)]
pub struct BatchItemError {
    inner: CedarBatchItemError,
}

#[wasm_bindgen]
impl BatchItemError {
    /// Stable variant slug — `action_parse`, `resource_build`, `context_build`,
    /// `principal_build`, `schema_validation`, `multi_issuer_entity`,
    /// `request_validation`.
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn category(&self) -> String {
        self.inner.category().to_string()
    }

    /// Position of the failing item in the original `items` vector.
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn item_index(&self) -> usize {
        self.inner.item_index()
    }

    /// Human-readable diagnostic. Safe to log.
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn message(&self) -> String {
        self.inner.to_string()
    }
}

impl From<CedarBatchItemError> for BatchItemError {
    fn from(inner: CedarBatchItemError) -> Self {
        Self { inner }
    }
}

/// One slot in a batch response's `results` array. Callers switch on
/// `is_ok()` — on `true`, read `unwrap()`; on `false`, read `error()`.
#[wasm_bindgen]
#[derive(Clone, Debug)]
pub struct BatchItemUnsignedResult {
    inner: Result<AuthorizeResult, BatchItemError>,
}

#[wasm_bindgen]
impl BatchItemUnsignedResult {
    /// `true` when Cedar evaluated this item (Allow or Deny); `false` when it
    /// failed to build.
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn is_ok(&self) -> bool {
        self.inner.is_ok()
    }

    /// The Cedar decision if `is_ok()`; throws otherwise.
    pub fn unwrap(&self) -> Result<AuthorizeResult, Error> {
        self.inner
            .as_ref()
            .cloned()
            .map_err(|_| Error::new("BatchItemUnsignedResult is Err"))
    }

    /// The per-item error if `!is_ok()`; `undefined` otherwise.
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn error(&self) -> Option<BatchItemError> {
        self.inner.as_ref().err().cloned()
    }
}

impl From<Result<cedarling::AuthorizeResult, CedarBatchItemError>> for BatchItemUnsignedResult {
    fn from(r: Result<cedarling::AuthorizeResult, CedarBatchItemError>) -> Self {
        Self {
            inner: r.map(Into::into).map_err(Into::into),
        }
    }
}

/// Multi-issuer analog of [`BatchItemUnsignedResult`].
#[wasm_bindgen]
#[derive(Clone, Debug)]
pub struct BatchItemMultiIssuerResult {
    inner: Result<MultiIssuerAuthorizeResult, BatchItemError>,
}

#[wasm_bindgen]
impl BatchItemMultiIssuerResult {
    /// `true` when Cedar evaluated this item.
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn is_ok(&self) -> bool {
        self.inner.is_ok()
    }

    /// The multi-issuer decision if `is_ok()`; throws otherwise.
    pub fn unwrap(&self) -> Result<MultiIssuerAuthorizeResult, Error> {
        self.inner
            .as_ref()
            .cloned()
            .map_err(|_| Error::new("BatchItemMultiIssuerResult is Err"))
    }

    /// The per-item error if `!is_ok()`; `undefined` otherwise.
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn error(&self) -> Option<BatchItemError> {
        self.inner.as_ref().err().cloned()
    }
}

impl From<Result<cedarling::MultiIssuerAuthorizeResult, CedarBatchItemError>>
    for BatchItemMultiIssuerResult
{
    fn from(r: Result<cedarling::MultiIssuerAuthorizeResult, CedarBatchItemError>) -> Self {
        Self {
            inner: r.map(Into::into).map_err(Into::into),
        }
    }
}

/// WASM wrapper for `cedarling::BatchAuthorizeResponse<Result<AuthorizeResult, BatchItemError>>`.
///
/// Carries a shared `batch_id` (`UUIDv7`) alongside per-item results. Each result
/// is a [`BatchItemUnsignedResult`] — Cedar decision on `is_ok()`, per-item
/// build failure on `error`. `results[i]` corresponds to `items[i]`.
#[wasm_bindgen]
#[derive(Debug)]
pub struct BatchAuthorizeUnsignedResponse {
    inner_batch_id: String,
    inner_results: Vec<BatchItemUnsignedResult>,
}

#[wasm_bindgen]
impl BatchAuthorizeUnsignedResponse {
    /// Shared correlation id stamped on every per-item decision log entry.
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn batch_id(&self) -> String {
        self.inner_batch_id.clone()
    }

    /// Per-item results in input order — each slot is a
    /// [`BatchItemUnsignedResult`].
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn results(&self) -> Vec<BatchItemUnsignedResult> {
        self.inner_results.clone()
    }
}

impl From<CedarBatchAuthorizeResponse<Result<cedarling::AuthorizeResult, CedarBatchItemError>>>
    for BatchAuthorizeUnsignedResponse
{
    fn from(
        value: CedarBatchAuthorizeResponse<Result<cedarling::AuthorizeResult, CedarBatchItemError>>,
    ) -> Self {
        Self {
            inner_batch_id: value.batch_id.to_string(),
            inner_results: value.results.into_iter().map(Into::into).collect(),
        }
    }
}

/// WASM wrapper for
/// `cedarling::BatchAuthorizeResponse<Result<MultiIssuerAuthorizeResult, BatchItemError>>`.
/// Same shape as [`BatchAuthorizeUnsignedResponse`] with multi-issuer results.
#[wasm_bindgen]
#[derive(Debug)]
pub struct BatchAuthorizeMultiIssuerResponse {
    inner_batch_id: String,
    inner_results: Vec<BatchItemMultiIssuerResult>,
}

#[wasm_bindgen]
impl BatchAuthorizeMultiIssuerResponse {
    /// Shared correlation id stamped on every per-item decision log entry.
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn batch_id(&self) -> String {
        self.inner_batch_id.clone()
    }

    /// Per-item results in input order — each slot is a
    /// [`BatchItemMultiIssuerResult`].
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn results(&self) -> Vec<BatchItemMultiIssuerResult> {
        self.inner_results.clone()
    }
}

impl
    From<
        CedarBatchAuthorizeResponse<
            Result<cedarling::MultiIssuerAuthorizeResult, CedarBatchItemError>,
        >,
    > for BatchAuthorizeMultiIssuerResponse
{
    fn from(
        value: CedarBatchAuthorizeResponse<
            Result<cedarling::MultiIssuerAuthorizeResult, CedarBatchItemError>,
        >,
    ) -> Self {
        Self {
            inner_batch_id: value.batch_id.to_string(),
            inner_results: value.results.into_iter().map(Into::into).collect(),
        }
    }
}

/// A WASM wrapper for the Rust `cedar_policy::Response` struct.
/// Represents the result of an authorization request.
#[wasm_bindgen]
#[derive(Clone, Debug)]
pub struct AuthorizeResultResponse {
    // It can be premature optimization, but RC allows avoiding clone actual structure
    inner: Rc<cedar_policy::Response>,
}

#[wasm_bindgen]
impl AuthorizeResultResponse {
    /// Authorization decision
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn decision(&self) -> bool {
        self.inner.decision() == cedar_policy::Decision::Allow
    }

    /// Diagnostics providing more information on how this decision was reached
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn diagnostics(&self) -> Diagnostics {
        Diagnostics {
            inner: self.inner.diagnostics().clone(),
        }
    }
}

impl Serialize for AuthorizeResultResponse {
    fn serialize<S>(&self, serializer: S) -> Result<S::Ok, S::Error>
    where
        S: Serializer,
    {
        let mut state = serializer.serialize_struct("Diagnostics", 2)?;
        state.serialize_field("decision", &self.decision())?;
        state.serialize_field("diagnostics", &self.diagnostics())?;
        state.end()
    }
}

/// Diagnostics
/// ===========
///
/// Provides detailed information about how a policy decision was made, including policies that contributed to the decision and any errors encountered during evaluation.
#[wasm_bindgen]
pub struct Diagnostics {
    inner: cedar_policy::Diagnostics,
}

#[wasm_bindgen]
impl Diagnostics {
    /// `PolicyId`s of the policies that contributed to the decision.
    /// If no policies applied to the request, this set will be empty.
    ///
    /// The ids should be treated as unordered,
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn reason(&self) -> Vec<String> {
        self.inner.reason().map(ToString::to_string).collect()
    }

    /// Errors that occurred during authorization. The errors should be
    /// treated as unordered, since policies may be evaluated in any order.
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn errors(&self) -> Vec<PolicyEvaluationError> {
        self.inner
            .errors()
            .map(|err| {
                let mapped_error: cedarling::bindings::PolicyEvaluationError = err.into();
                PolicyEvaluationError {
                    inner: mapped_error,
                }
            })
            .collect()
    }
}

impl Serialize for Diagnostics {
    fn serialize<S>(&self, serializer: S) -> Result<S::Ok, S::Error>
    where
        S: Serializer,
    {
        let mut state = serializer.serialize_struct("Diagnostics", 2)?;
        state.serialize_field("reason", &self.reason())?;
        state.serialize_field("errors", &self.errors())?;
        state.end()
    }
}

/// `PolicyEvaluationError`
/// =====================
///
/// Represents an error that occurred when evaluating a Cedar policy.
#[wasm_bindgen]
pub struct PolicyEvaluationError {
    inner: cedarling::bindings::PolicyEvaluationError,
}

#[wasm_bindgen]
impl PolicyEvaluationError {
    /// Id of the policy with an error
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn id(&self) -> String {
        self.inner.id.clone()
    }

    /// Underlying evaluation error string representation
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn error(&self) -> String {
        self.inner.error.clone()
    }
}

impl Serialize for PolicyEvaluationError {
    fn serialize<S>(&self, serializer: S) -> Result<S::Ok, S::Error>
    where
        S: Serializer,
    {
        let mut state = serializer.serialize_struct("PolicyEvaluationError", 2)?;
        state.serialize_field("id", &self.id())?;
        state.serialize_field("error", &self.error())?;
        state.end()
    }
}

/// A WASM wrapper for the Rust `cedarling::DataEntry` struct.
/// Represents a data entry in the `DataStore` with value and metadata.
#[wasm_bindgen]
#[derive(serde::Serialize)]
pub struct DataEntry {
    /// The key for this entry
    #[wasm_bindgen(getter_with_clone)]
    pub key: String,
    /// The actual value stored (as JSON)
    #[wasm_bindgen(skip)]
    pub value: serde_json::Value,
    /// The inferred Cedar type of the value
    #[wasm_bindgen(getter_with_clone)]
    pub data_type: String,
    /// Timestamp when this entry was created (RFC 3339 format)
    #[wasm_bindgen(getter_with_clone)]
    pub created_at: String,
    /// Timestamp when this entry expires (RFC 3339 format). The getter returns undefined if no TTL.
    #[wasm_bindgen(getter_with_clone)]
    pub expires_at: Option<String>,
    /// Number of times this entry has been accessed
    pub access_count: u64,
}

#[wasm_bindgen]
impl DataEntry {
    /// Get the value stored in this entry as a JavaScript object
    pub fn value(&self) -> Result<JsValue, Error> {
        let js_value = serde_wasm_bindgen::to_value(&self.value)?;
        to_object_recursive(js_value)
    }

    /// Convert `DataEntry` to json string value
    #[wasm_bindgen(js_name = jsonString)]
    #[must_use]
    pub fn json_string(&self) -> String {
        json!(self).to_string()
    }
}

impl From<CedarDataEntry> for DataEntry {
    fn from(value: CedarDataEntry) -> Self {
        Self {
            key: value.key,
            value: value.value,
            data_type: serde_json::to_string(&value.data_type)
                .unwrap_or_else(|_| "unknown".to_string())
                .trim_matches('"')
                .to_string(),
            created_at: value.created_at.to_rfc3339(),
            expires_at: value.expires_at.map(|dt| dt.to_rfc3339()),
            access_count: value.access_count,
        }
    }
}

/// A WASM wrapper for the Rust `cedarling::DataStoreStats` struct.
/// Statistics about the `DataStore`.
#[wasm_bindgen]
#[derive(serde::Serialize)]
pub struct DataStoreStats {
    /// Number of entries currently stored
    pub entry_count: usize,
    /// Maximum number of entries allowed (0 = unlimited)
    pub max_entries: usize,
    /// Maximum size per entry in bytes (0 = unlimited)
    pub max_entry_size: usize,
    /// Whether metrics tracking is enabled
    pub metrics_enabled: bool,
    /// Total size of all entries in bytes (approximate, based on JSON serialization)
    pub total_size_bytes: usize,
    /// Average size per entry in bytes (0 if no entries)
    pub avg_entry_size_bytes: usize,
    /// Percentage of capacity used (0.0-100.0, based on entry count)
    pub capacity_usage_percent: f64,
    /// Memory usage threshold percentage (from config)
    pub memory_alert_threshold: f64,
    /// Whether memory usage exceeds the alert threshold
    pub memory_alert_triggered: bool,
}

#[wasm_bindgen]
impl DataStoreStats {
    /// Convert `DataStoreStats` to json string value
    #[wasm_bindgen(js_name = jsonString)]
    #[must_use]
    pub fn json_string(&self) -> String {
        json!(self).to_string()
    }
}

impl From<CedarDataStoreStats> for DataStoreStats {
    fn from(value: CedarDataStoreStats) -> Self {
        Self {
            entry_count: value.entry_count,
            max_entries: value.max_entries,
            max_entry_size: value.max_entry_size,
            metrics_enabled: value.metrics_enabled,
            total_size_bytes: value.total_size_bytes,
            avg_entry_size_bytes: value.avg_entry_size_bytes,
            capacity_usage_percent: value.capacity_usage_percent,
            memory_alert_threshold: value.memory_alert_threshold,
            memory_alert_triggered: value.memory_alert_triggered,
        }
    }
}

/// A WASM wrapper for the Rust `cedarling::MetricsSnapshot` struct.
/// Represents a snapshot of the collected telemetry metrics for the current
/// interval. Destructive read: taking a snapshot resets the collected
/// metrics, so use a single consumer.
#[wasm_bindgen]
#[derive(Clone, Debug)]
pub struct MetricsSnapshot {
    /// Per-policy evaluation counts (`policy_id`, `policy_id.allow`, `policy_id.deny`).
    #[wasm_bindgen(getter_with_clone)]
    pub policy_stats: Map,
    /// Classified error counters keyed by error metric key.
    #[wasm_bindgen(getter_with_clone)]
    pub error_counters: Map,
    /// Operational counters and gauges (authorization, cache, JWT, data, lock).
    #[wasm_bindgen(getter_with_clone)]
    pub operational_stats: Map,
    /// Duration of the snapshot interval in fractional seconds.
    /// Exposed as `Number` (not `BigInt`) so plain JS arithmetic works.
    pub interval_secs: f64,
}

#[wasm_bindgen]
impl MetricsSnapshot {
    /// Convert `MetricsSnapshot` to json string value.
    ///
    /// `policy_stats`, `error_counters` and `operational_stats` are converted
    /// from `Map` to plain objects so `JSON.stringify` emits their entries.
    #[wasm_bindgen(js_name = jsonString)]
    pub fn json_string(&self) -> Result<String, Error> {
        let obj = Object::new();
        Reflect::set(
            &obj,
            &"policy_stats".into(),
            &Object::from_entries(&self.policy_stats)?.into(),
        )?;
        Reflect::set(
            &obj,
            &"error_counters".into(),
            &Object::from_entries(&self.error_counters)?.into(),
        )?;
        Reflect::set(
            &obj,
            &"operational_stats".into(),
            &Object::from_entries(&self.operational_stats)?.into(),
        )?;
        Reflect::set(
            &obj,
            &"interval_secs".into(),
            &JsValue::from_f64(self.interval_secs),
        )?;
        Ok(String::from(js_sys::JSON::stringify(&obj)?))
    }
}

impl From<CedarMetricsSnapshot> for MetricsSnapshot {
    fn from(value: CedarMetricsSnapshot) -> Self {
        fn to_map(counters: HashMap<String, i64>) -> Map {
            let map = Map::new();
            for (key, counter) in counters {
                #[allow(
                    clippy::cast_precision_loss,
                    reason = "a JS number is an f64; counters stay far below 2^53"
                )]
                map.set(&JsValue::from(key), &JsValue::from_f64(counter as f64));
            }
            map
        }
        Self {
            policy_stats: to_map(value.policy_stats),
            error_counters: to_map(value.error_counters),
            operational_stats: to_map(value.operational_stats),
            interval_secs: value.interval.as_secs_f64(),
        }
    }
}
