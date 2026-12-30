#![cfg(not(target_arch = "wasm32"))]

use std::{
    collections::HashMap,
    sync::{
        atomic::{AtomicUsize, Ordering},
        Arc, LazyLock, Mutex,
    },
};
use tokio::runtime::Runtime;

use cedarling::{
    self as base, BootstrapConfig, BootstrapConfigRaw, DataApi, LogJson, LogStorage,
    TrustedIssuerLoadingInfo,
};

mod cedarling_interface;
mod custom_policies;
use cedarling_interface::{Result, ResultCustomPolicies, ResultInstance};

/// Wire shape of [`base::MetricsSnapshot`] for the Go binding.
///
/// The core type serializes its interval as fractional seconds, but Go models
/// a duration as `time.Duration` — an `int64` count of nanoseconds — so the
/// bridge sends whole nanoseconds and the Go struct receives them directly,
/// without a float conversion at every call site.
#[derive(serde::Serialize)]
struct GoMetricsSnapshot {
    policy_stats: HashMap<String, i64>,
    error_counters: HashMap<String, i64>,
    operational_stats: HashMap<String, i64>,
    interval_nanos: i64,
}

impl From<base::MetricsSnapshot> for GoMetricsSnapshot {
    fn from(snapshot: base::MetricsSnapshot) -> Self {
        Self {
            policy_stats: snapshot.policy_stats,
            error_counters: snapshot.error_counters,
            operational_stats: snapshot.operational_stats,
            // `i64` nanoseconds matches `time.Duration` and covers ~292 years;
            // saturating keeps the conversion total rather than panicking on
            // an absurd interval or overflowing the Go type on unmarshal.
            interval_nanos: i64::try_from(snapshot.interval.as_nanos()).unwrap_or(i64::MAX),
        }
    }
}

static BINDINGS_RUNTIME: LazyLock<BindingsRuntime> = LazyLock::new(|| {
    let rt = Runtime::new().expect("Failed to create Tokio runtime");
    BindingsRuntime {
        runtime: Arc::new(rt),
        instances: Mutex::new(HashMap::new()),
    }
});

// get unique instance id for each new Cedarling instance
fn get_instance_id() -> usize {
    static INSTANCE_ID: AtomicUsize = AtomicUsize::new(0);
    INSTANCE_ID.fetch_add(1, Ordering::SeqCst)
}

/// Get Cedarling instance by id
/// If the instance does not exist, return an error
macro_rules! get_instance {
    ($instance_id:expr) => {
        match BINDINGS_RUNTIME.get_instance($instance_id) {
            Some(instance) => instance,
            None => return Result::error("Instance not found"),
        }
    };
}

/// Get Cedarling instance by id
/// If the instance does not exist, return default value value
macro_rules! get_instance_or_return {
    ($instance_id:expr) => {
        match BINDINGS_RUNTIME.get_instance($instance_id) {
            Some(instance) => instance,
            None => return Default::default(),
        }
    };
}

/// Get compiled custom policies by id
/// If they do not exist, return an error
macro_rules! get_custom_policies {
    ($custom_policies_id:expr) => {
        match custom_policies::get($custom_policies_id) {
            Ok(policies) => policies,
            Err(e) => return Result::error(e),
        }
    };
}

/// Convert JSON string to request
macro_rules! from_json_str {
    ($json_str:expr) => {
        match serde_json::from_str(&$json_str) {
            Ok(request) => request,
            Err(e) => return Result::error(e),
        }
    };
}

/// Execute a future in the runtime and return the result
macro_rules! execute_in_runtime {
    ($future:expr ) => {
        match BINDINGS_RUNTIME.runtime.block_on($future) {
            Ok(response) => Result::success(response),
            Err(e) => Result::error(e),
        }
    };
}

struct BindingsRuntime {
    runtime: Arc<Runtime>,
    instances: Mutex<HashMap<usize, Arc<base::Cedarling>>>,
}

impl BindingsRuntime {
    fn add_instance(&self, instance: base::Cedarling) -> usize {
        let instance_id = get_instance_id();
        self.instances
            .lock()
            .unwrap()
            .insert(instance_id, Arc::new(instance));
        instance_id
    }

    fn drop_instance(&self, instance_id: usize) {
        self.instances.lock().unwrap().remove(&instance_id);
    }

    fn get_instance(&self, instance_id: usize) -> Option<Arc<base::Cedarling>> {
        self.instances.lock().unwrap().get(&instance_id).cloned()
    }
}

// From rust2go doc example:
// You can do it within lib.rs or other places, but it is not recommended in the same file the traits and structs defined.
impl cedarling_interface::G2RCall for cedarling_interface::G2RCallImpl {
    fn new_instance(boostrap_config_raw_json: String) -> ResultInstance {
        let bootstrap_config_raw =
            match serde_json::from_str::<BootstrapConfigRaw>(&boostrap_config_raw_json) {
                Ok(config) => config,
                Err(e) => return ResultInstance::error(e),
            };

        let bootstrap_config = match BootstrapConfig::from_raw_config(&bootstrap_config_raw) {
            Ok(config) => config,
            Err(e) => return ResultInstance::error(e),
        };

        let instance = match BINDINGS_RUNTIME
            .runtime
            .block_on(base::Cedarling::new(&bootstrap_config))
        {
            Ok(instance) => instance,
            Err(e) => return ResultInstance::error(e),
        };
        let instance_id = BINDINGS_RUNTIME.add_instance(instance);

        ResultInstance::new_instance(instance_id)
    }

    fn new_with_env_instance(boostrap_config_raw_json: String) -> ResultInstance {
        let bootstrap_config_raw =
            match serde_json::from_str::<Option<BootstrapConfigRaw>>(&boostrap_config_raw_json) {
                Ok(config) => config,
                Err(e) => return ResultInstance::error(e),
            };

        let instance = match BINDINGS_RUNTIME
            .runtime
            .block_on(base::Cedarling::new_with_env(bootstrap_config_raw))
        {
            Ok(instance) => instance,
            Err(e) => return ResultInstance::error(e),
        };
        let instance_id = BINDINGS_RUNTIME.add_instance(instance);

        ResultInstance::new_instance(instance_id)
    }

    fn drop_instance(instance_id: usize) {
        BINDINGS_RUNTIME.drop_instance(instance_id);
    }

    fn authorize(instance_id: usize, request_json: String) -> Result {
        let request = from_json_str!(request_json);
        let instance = get_instance!(instance_id);
        execute_in_runtime!(instance.authorize(request))
    }

    fn authorize_multi_issuer(instance_id: usize, request_json: String) -> Result {
        let request = from_json_str!(request_json);
        let instance = get_instance!(instance_id);
        execute_in_runtime!(instance.authorize_multi_issuer(request))
    }

    fn authorize_batch(instance_id: usize, request_json: String) -> Result {
        let request = from_json_str!(request_json);
        let instance = get_instance!(instance_id);
        execute_in_runtime!(instance.authorize_batch(request))
    }

    fn authorize_multi_issuer_batch(instance_id: usize, request_json: String) -> Result {
        let request = from_json_str!(request_json);
        let instance = get_instance!(instance_id);
        execute_in_runtime!(instance.authorize_multi_issuer_batch(request))
    }

    fn pop_logs(instance_id: usize) -> Vec<String> {
        let instance = get_instance_or_return!(instance_id);
        instance
            .pop_logs()
            .into_iter()
            .map(LogJson::into_string)
            .collect()
    }

    fn get_log_by_id(instance_id: usize, id: String) -> String {
        let instance = get_instance_or_return!(instance_id);
        instance
            .get_log_by_id(&id)
            .map_or_else(String::new, LogJson::into_string)
    }

    fn get_log_ids(instance_id: usize) -> Vec<String> {
        let instance = get_instance_or_return!(instance_id);
        instance.get_log_ids().clone()
    }

    fn get_logs_by_tag(instance_id: usize, tag: String) -> Vec<String> {
        let instance = get_instance_or_return!(instance_id);
        instance
            .get_logs_by_tag(&tag)
            .into_iter()
            .map(LogJson::into_string)
            .collect()
    }

    fn get_logs_by_request_id(instance_id: usize, request_id: String) -> Vec<String> {
        let instance = get_instance_or_return!(instance_id);
        instance
            .get_logs_by_request_id(&request_id)
            .into_iter()
            .map(LogJson::into_string)
            .collect()
    }

    fn get_logs_by_request_id_and_tag(instance_id: usize, id: String, tag: String) -> Vec<String> {
        let instance = get_instance_or_return!(instance_id);
        instance
            .get_logs_by_request_id_and_tag(&id, &tag)
            .into_iter()
            .map(LogJson::into_string)
            .collect()
    }

    fn shut_down(instance_id: usize) {
        let instance = get_instance_or_return!(instance_id);
        BINDINGS_RUNTIME.runtime.block_on(instance.shut_down());
    }

    fn push_data_ctx(
        instance_id: usize,
        key: String,
        value_json: String,
        ttl_nanos: i64,
    ) -> Result {
        let instance = get_instance!(instance_id);
        let value: serde_json::Value = from_json_str!(value_json);
        // Zero or negative means no TTL.
        let ttl = u64::try_from(ttl_nanos)
            .ok()
            .filter(|&nanos| nanos > 0)
            .map(std::time::Duration::from_nanos);
        match instance.push_data_ctx(&key, value, ttl) {
            Ok(()) => Result::success(()),
            Err(e) => Result::error(e),
        }
    }

    fn get_data_ctx(instance_id: usize, key: String) -> Result {
        let instance = get_instance!(instance_id);
        match instance.get_data_ctx(&key) {
            Ok(value) => Result::success(value),
            Err(e) => Result::error(e),
        }
    }

    fn get_data_entry_ctx(instance_id: usize, key: String) -> Result {
        let instance = get_instance!(instance_id);
        match instance.get_data_entry_ctx(&key) {
            Ok(entry) => Result::success(entry),
            Err(e) => Result::error(e),
        }
    }

    fn remove_data_ctx(instance_id: usize, key: String) -> Result {
        let instance = get_instance!(instance_id);
        match instance.remove_data_ctx(&key) {
            Ok(removed) => Result::success(removed),
            Err(e) => Result::error(e),
        }
    }

    fn clear_data_ctx(instance_id: usize) -> Result {
        let instance = get_instance!(instance_id);
        match instance.clear_data_ctx() {
            Ok(()) => Result::success(()),
            Err(e) => Result::error(e),
        }
    }

    fn list_data_ctx(instance_id: usize) -> Result {
        let instance = get_instance!(instance_id);
        match instance.list_data_ctx() {
            Ok(entries) => Result::success(entries),
            Err(e) => Result::error(e),
        }
    }

    fn get_stats_ctx(instance_id: usize) -> Result {
        let instance = get_instance!(instance_id);
        match instance.get_stats_ctx() {
            Ok(stats) => Result::success(stats),
            Err(e) => Result::error(e),
        }
    }

    fn drain_metrics(instance_id: usize) -> Result {
        let instance = get_instance!(instance_id);
        match instance.drain_metrics() {
            Ok(snapshot) => Result::success(GoMetricsSnapshot::from(snapshot)),
            Err(e) => Result::error(e),
        }
    }

    fn policy_store_id(instance_id: usize) -> String {
        let instance = get_instance_or_return!(instance_id);
        instance.policy_store_id().unwrap_or_default()
    }

    fn is_trusted_issuer_loaded_by_name(instance_id: usize, issuer_id: String) -> bool {
        let instance = get_instance_or_return!(instance_id);
        instance.is_trusted_issuer_loaded_by_name(&issuer_id)
    }

    fn is_trusted_issuer_loaded_by_iss(instance_id: usize, iss_claim: String) -> bool {
        let instance = get_instance_or_return!(instance_id);
        instance.is_trusted_issuer_loaded_by_iss(&iss_claim)
    }

    fn total_issuers(instance_id: usize) -> usize {
        let instance = get_instance_or_return!(instance_id);
        instance.total_issuers()
    }

    fn loaded_trusted_issuers_count(instance_id: usize) -> usize {
        let instance = get_instance_or_return!(instance_id);
        instance.loaded_trusted_issuers_count()
    }

    fn loaded_trusted_issuer_ids(instance_id: usize) -> Vec<String> {
        let instance = get_instance_or_return!(instance_id);
        instance.loaded_trusted_issuer_ids().into_iter().collect()
    }

    fn failed_trusted_issuer_ids(instance_id: usize) -> Vec<String> {
        let instance = get_instance_or_return!(instance_id);
        instance.failed_trusted_issuer_ids().into_iter().collect()
    }

    fn compile_custom_policies(set_id: String, policy_text: String) -> ResultCustomPolicies {
        custom_policies::compile(&set_id, &policy_text)
    }

    fn free_custom_policies(custom_policies_id: usize) {
        custom_policies::free(custom_policies_id);
    }

    fn authorize_with_custom_policies(
        instance_id: usize,
        custom_policies_id: usize,
        request_json: String,
    ) -> Result {
        let mut request: base::RequestUnsigned = from_json_str!(request_json);
        request.custom_policies = Some(get_custom_policies!(custom_policies_id));
        let instance = get_instance!(instance_id);
        execute_in_runtime!(instance.authorize(request))
    }

    fn authorize_multi_issuer_with_custom_policies(
        instance_id: usize,
        custom_policies_id: usize,
        request_json: String,
    ) -> Result {
        let mut request: base::AuthorizeMultiIssuerRequest = from_json_str!(request_json);
        request.custom_policies = Some(get_custom_policies!(custom_policies_id));
        let instance = get_instance!(instance_id);
        execute_in_runtime!(instance.authorize_multi_issuer(request))
    }

    fn authorize_batch_with_custom_policies(
        instance_id: usize,
        custom_policies_id: usize,
        request_json: String,
    ) -> Result {
        let mut request: base::BatchAuthorizeUnsignedRequest = from_json_str!(request_json);
        request.custom_policies = Some(get_custom_policies!(custom_policies_id));
        let instance = get_instance!(instance_id);
        execute_in_runtime!(instance.authorize_batch(request))
    }

    fn authorize_multi_issuer_batch_with_custom_policies(
        instance_id: usize,
        custom_policies_id: usize,
        request_json: String,
    ) -> Result {
        let mut request: base::BatchAuthorizeMultiIssuerRequest = from_json_str!(request_json);
        request.custom_policies = Some(get_custom_policies!(custom_policies_id));
        let instance = get_instance!(instance_id);
        execute_in_runtime!(instance.authorize_multi_issuer_batch(request))
    }
}
