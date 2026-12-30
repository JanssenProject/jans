/// Result structure to hold json values of success or error
/// If string is empty then it means no error or success
#[derive(rust2go::R2G, Clone)]
pub struct Result {
    pub value: String,
    pub error: String,
}

impl Result {
    pub fn success<S: serde::Serialize>(value: S) -> Self {
        let value = match serde_json::to_string(&value) {
            Ok(value) => value,
            Err(err) => return Self::error(format!("Bindings serialization failed: {err}")), // Handle serialization errors)
        };
        Result {
            value,
            error: String::new(),
        }
    }

    pub fn error<E: std::fmt::Display>(err: E) -> Self {
        Result {
            value: String::new(),
            error: err.to_string(),
        }
    }
}

#[derive(rust2go::R2G, Clone)]
pub struct ResultInstance {
    pub instance_id: usize,
    pub error: String,
}

impl ResultInstance {
    pub fn new_instance(instance_id: usize) -> Self {
        ResultInstance {
            instance_id,
            error: String::new(),
        }
    }

    pub fn error<E: std::fmt::Display>(err: E) -> Self {
        ResultInstance {
            instance_id: 0,
            error: err.to_string(),
        }
    }
}

/// Result of compiling custom policies: an id, or the error with its kind.
#[derive(rust2go::R2G, Clone)]
pub struct ResultCustomPolicies {
    pub custom_policies_id: usize,
    pub error_kind: String,
    /// The rejected set id, empty for errors about something else
    pub set_id: String,
    /// The rejected policy id, empty for errors about something else
    pub policy_id: String,
    pub error: String,
}

impl ResultCustomPolicies {
    pub fn compiled(custom_policies_id: usize) -> Self {
        ResultCustomPolicies {
            custom_policies_id,
            error_kind: String::new(),
            set_id: String::new(),
            policy_id: String::new(),
            error: String::new(),
        }
    }

    pub fn error(error_kind: &str, error: String) -> Self {
        ResultCustomPolicies {
            custom_policies_id: 0,
            error_kind: error_kind.to_string(),
            set_id: String::new(),
            policy_id: String::new(),
            error,
        }
    }
}

// implementation to this trait should work like RPC call
#[rust2go::g2r]
pub trait G2RCall {
    fn new_instance(boostrap_config_raw_json: String) -> ResultInstance;
    fn new_with_env_instance(boostrap_config_raw_json: String) -> ResultInstance;
    fn drop_instance(instance_id: usize);

    fn authorize(instance_id: usize, request_json: String) -> Result;
    fn authorize_multi_issuer(instance_id: usize, request_json: String) -> Result;
    fn authorize_batch(instance_id: usize, request_json: String) -> Result;
    fn authorize_multi_issuer_batch(instance_id: usize, request_json: String) -> Result;

    fn pop_logs(instance_id: usize) -> Vec<String>;
    fn get_log_by_id(instance_id: usize, id: String) -> String;
    fn get_log_ids(instance_id: usize) -> Vec<String>;
    fn get_logs_by_tag(instance_id: usize, tag: String) -> Vec<String>;
    fn get_logs_by_request_id(instance_id: usize, request_id: String) -> Vec<String>;
    fn get_logs_by_request_id_and_tag(instance_id: usize, id: String, tag: String) -> Vec<String>;
    fn shut_down(instance_id: usize);

    fn push_data_ctx(instance_id: usize, key: String, value_json: String, ttl_nanos: i64)
        -> Result;
    fn get_data_ctx(instance_id: usize, key: String) -> Result;
    fn get_data_entry_ctx(instance_id: usize, key: String) -> Result;
    fn remove_data_ctx(instance_id: usize, key: String) -> Result;
    fn clear_data_ctx(instance_id: usize) -> Result;
    fn list_data_ctx(instance_id: usize) -> Result;
    fn get_stats_ctx(instance_id: usize) -> Result;
    fn drain_metrics(instance_id: usize) -> Result;
    fn policy_store_id(instance_id: usize) -> String;

    fn is_trusted_issuer_loaded_by_name(instance_id: usize, issuer_id: String) -> bool;
    fn is_trusted_issuer_loaded_by_iss(instance_id: usize, iss_claim: String) -> bool;
    fn total_issuers(instance_id: usize) -> usize;
    fn loaded_trusted_issuers_count(instance_id: usize) -> usize;
    fn loaded_trusted_issuer_ids(instance_id: usize) -> Vec<String>;
    fn failed_trusted_issuer_ids(instance_id: usize) -> Vec<String>;

    // Compiling can take seconds. Without `cgo_call` the Go scheduler does not know that the
    // thread is busy, and the next garbage collection stops all goroutines until it returns.
    #[cgo_call]
    fn compile_custom_policies(set_id: String, policy_text: String) -> ResultCustomPolicies;
    fn free_custom_policies(custom_policies_id: usize);

    // Separate functions, not a new argument: an older Go package may link this library.
    fn authorize_with_custom_policies(
        instance_id: usize,
        custom_policies_id: usize,
        request_json: String,
    ) -> Result;
    fn authorize_multi_issuer_with_custom_policies(
        instance_id: usize,
        custom_policies_id: usize,
        request_json: String,
    ) -> Result;
    fn authorize_batch_with_custom_policies(
        instance_id: usize,
        custom_policies_id: usize,
        request_json: String,
    ) -> Result;
    fn authorize_multi_issuer_batch_with_custom_policies(
        instance_id: usize,
        custom_policies_id: usize,
        request_json: String,
    ) -> Result;
}
