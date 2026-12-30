// This software is available under the Apache-2.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2026, Gluu, Inc.

use std::collections::HashMap;
use std::sync::{LazyLock, Mutex};

use cedarling::{CompileCustomPoliciesError, CustomPolicies};

use crate::c_interface::next_id;
use crate::types::{
    CedarlingCustomPoliciesResult, CedarlingErrorCode, clear_last_error, set_last_error,
};

static COMPILED: LazyLock<Mutex<HashMap<u64, CustomPolicies>>> =
    LazyLock::new(|| Mutex::new(HashMap::new()));

/// Why an id did not resolve to compiled policies.
#[derive(Debug, Clone, Copy)]
pub(crate) enum LookupError {
    NotFound,
    LockPoisoned,
}

impl LookupError {
    pub(crate) fn code(self) -> CedarlingErrorCode {
        match self {
            Self::NotFound => CedarlingErrorCode::CustomPoliciesNotFound,
            Self::LockPoisoned => CedarlingErrorCode::Internal,
        }
    }

    pub(crate) fn message(self) -> &'static str {
        match self {
            Self::NotFound => "Custom policies not found",
            Self::LockPoisoned => "Internal lock failure while accessing custom policies",
        }
    }
}

pub(crate) fn compile(set_id: &str, policy_text: &str) -> CedarlingCustomPoliciesResult {
    clear_last_error();
    let policies = match CustomPolicies::compile(set_id, policy_text) {
        Ok(policies) => policies,
        Err(err) => return compile_error_to_result(&err),
    };
    let Ok(mut compiled) = COMPILED.lock() else {
        return CedarlingCustomPoliciesResult::error(
            LookupError::LockPoisoned.code(),
            LookupError::LockPoisoned.message(),
            None,
        );
    };
    let id = next_id();
    compiled.insert(id, policies);
    CedarlingCustomPoliciesResult::success(id)
}

pub(crate) fn get(id: u64) -> Result<CustomPolicies, LookupError> {
    let compiled = COMPILED.lock().map_err(|_| LookupError::LockPoisoned)?;
    compiled.get(&id).cloned().ok_or(LookupError::NotFound)
}

pub(crate) fn free(id: u64) -> CedarlingErrorCode {
    clear_last_error();
    let removed = COMPILED
        .lock()
        .map_err(|_| LookupError::LockPoisoned)
        .and_then(|mut compiled| compiled.remove(&id).ok_or(LookupError::NotFound));
    match removed {
        Ok(_) => CedarlingErrorCode::Success,
        Err(err) => {
            set_last_error(err.message());
            err.code()
        },
    }
}

pub(crate) fn free_all() -> CedarlingErrorCode {
    match COMPILED.lock() {
        Ok(mut compiled) => {
            compiled.clear();
            CedarlingErrorCode::Success
        },
        Err(_) => LookupError::LockPoisoned.code(),
    }
}

fn compile_error_to_result(err: &CompileCustomPoliciesError) -> CedarlingCustomPoliciesResult {
    use CedarlingErrorCode as Code;
    let message = err.to_string();
    let error =
        |code, rejected_id| CedarlingCustomPoliciesResult::error(code, &message, rejected_id);
    match err {
        CompileCustomPoliciesError::InvalidSetId { set_id } => {
            error(Code::CustomPoliciesInvalidSetId, Some(set_id))
        },
        // Only the source says what is wrong with the text.
        CompileCustomPoliciesError::Parse(source) => CedarlingCustomPoliciesResult::error(
            Code::CustomPoliciesParseError,
            &format!("{message}: {source}"),
            None,
        ),
        CompileCustomPoliciesError::NoPolicies => error(Code::CustomPoliciesNoPolicies, None),
        CompileCustomPoliciesError::TemplateNotSupported { id } => {
            error(Code::CustomPoliciesTemplateNotSupported, Some(id))
        },
        CompileCustomPoliciesError::InvalidPolicyId { id } => {
            error(Code::CustomPoliciesInvalidPolicyId, Some(id))
        },
        CompileCustomPoliciesError::DuplicatePolicyId { id } => {
            error(Code::CustomPoliciesDuplicatePolicyId, Some(id))
        },
    }
}
