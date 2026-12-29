// This software is available under the Apache-2.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2026, Gluu, Inc.

use cedarling as core;
use std::sync::Arc;

/// Why custom policies did not compile. Ids are the ones in the text, without the set prefix.
#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum CompileCustomPoliciesError {
    /// The set id is empty or has characters other than alphanumerics, `_`, `-` or `:`.
    #[error(
        "invalid custom policy set id {set_id:?}: expected one or more alphanumerics, `_`, `-` or `:`"
    )]
    InvalidSetId { set_id: String },
    /// The text is not valid Cedar, or an expression in it is nested too deeply.
    #[error("{error_msg}")]
    Parse { error_msg: String },
    /// The text is empty or holds only comments.
    #[error("found no custom policies: expected at least one")]
    NoPolicies,
    /// A request has no way to link a template.
    #[error("found template {id:?} in the custom policies: expected only static policies")]
    TemplateNotSupported { id: String },
    /// The policy id is empty or has characters other than alphanumerics, `_`, `-` or `:`.
    #[error(
        "invalid custom policy id {id:?}: expected one or more alphanumerics, `_`, `-` or `:`"
    )]
    InvalidPolicyId { id: String },
    /// Two policies have the same id.
    #[error("found custom policy id {id:?} more than once: expected unique ids")]
    DuplicatePolicyId { id: String },
}

impl From<core::CompileCustomPoliciesError> for CompileCustomPoliciesError {
    fn from(err: core::CompileCustomPoliciesError) -> Self {
        use core::CompileCustomPoliciesError as CoreError;
        let message = err.to_string();
        match err {
            CoreError::InvalidSetId { set_id } => Self::InvalidSetId { set_id },
            // Only the source says what is wrong with the text.
            CoreError::Parse(source) => Self::Parse {
                error_msg: format!("{message}: {source}"),
            },
            CoreError::NoPolicies => Self::NoPolicies,
            CoreError::TemplateNotSupported { id } => Self::TemplateNotSupported { id },
            CoreError::InvalidPolicyId { id } => Self::InvalidPolicyId { id },
            CoreError::DuplicatePolicyId { id } => Self::DuplicatePolicyId { id },
        }
    }
}

/// Policies that take part in the requests they are passed with, next to the
/// policy store. Compile them once and reuse the handle.
#[derive(Debug, uniffi::Object)]
pub struct CustomPolicies {
    inner: core::CustomPolicies,
}

#[uniffi::export]
impl CustomPolicies {
    /// Parses the whole text, so call it when the text changes, not per request.
    #[uniffi::constructor]
    pub fn compile(set_id: &str, policy_text: &str) -> Result<Self, CompileCustomPoliciesError> {
        let inner = core::CustomPolicies::compile(set_id, policy_text)?;
        Ok(Self { inner })
    }
}

pub(crate) fn custom_policies_to_core(
    custom_policies: Option<Arc<CustomPolicies>>,
) -> Option<core::CustomPolicies> {
    custom_policies.map(|policies| policies.inner.clone())
}
