// This software is available under the Apache-2.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2026, Gluu, Inc.

use std::collections::HashMap;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{LazyLock, Mutex};

use cedarling::{CompileCustomPoliciesError, CustomPolicies};

use crate::cedarling_interface::ResultCustomPolicies;

static COMPILED: LazyLock<Mutex<HashMap<usize, CustomPolicies>>> =
    LazyLock::new(|| Mutex::new(HashMap::new()));

const LOCK_FAILURE: &str = "internal lock failure while accessing custom policies";

/// Starts at 1, so the zero value of the Go handle is an unknown id.
fn next_id() -> usize {
    static NEXT_ID: AtomicUsize = AtomicUsize::new(1);
    NEXT_ID.fetch_add(1, Ordering::Relaxed)
}

pub(crate) fn compile(set_id: &str, policy_text: &str) -> ResultCustomPolicies {
    let policies = match CustomPolicies::compile(set_id, policy_text) {
        Ok(policies) => policies,
        Err(err) => return compile_error_to_result(&err),
    };
    let Ok(mut compiled) = COMPILED.lock() else {
        return ResultCustomPolicies::error("Internal", LOCK_FAILURE.to_string());
    };
    let id = next_id();
    compiled.insert(id, policies);
    ResultCustomPolicies::compiled(id)
}

/// An unknown id is an error, so a `forbid` in a closed set is never dropped.
pub(crate) fn get(id: usize) -> Result<CustomPolicies, &'static str> {
    let compiled = COMPILED.lock().map_err(|_| LOCK_FAILURE)?;
    compiled
        .get(&id)
        .cloned()
        .ok_or("custom policies are closed or were not compiled")
}

pub(crate) fn free(id: usize) {
    // Go has no use for the error: after a lock failure every `get` fails too.
    if let Ok(mut compiled) = COMPILED.lock() {
        compiled.remove(&id);
    }
}

fn compile_error_to_result(err: &CompileCustomPoliciesError) -> ResultCustomPolicies {
    let message = err.to_string();
    match err {
        CompileCustomPoliciesError::InvalidSetId { set_id } => ResultCustomPolicies {
            set_id: set_id.clone(),
            ..ResultCustomPolicies::error("InvalidSetId", message)
        },
        // Only the source says what is wrong with the text.
        CompileCustomPoliciesError::Parse(source) => {
            ResultCustomPolicies::error("Parse", format!("{message}: {source}"))
        },
        CompileCustomPoliciesError::NoPolicies => {
            ResultCustomPolicies::error("NoPolicies", message)
        },
        CompileCustomPoliciesError::TemplateNotSupported { id } => ResultCustomPolicies {
            policy_id: id.clone(),
            ..ResultCustomPolicies::error("TemplateNotSupported", message)
        },
        CompileCustomPoliciesError::InvalidPolicyId { id } => ResultCustomPolicies {
            policy_id: id.clone(),
            ..ResultCustomPolicies::error("InvalidPolicyId", message)
        },
        CompileCustomPoliciesError::DuplicatePolicyId { id } => ResultCustomPolicies {
            policy_id: id.clone(),
            ..ResultCustomPolicies::error("DuplicatePolicyId", message)
        },
    }
}
