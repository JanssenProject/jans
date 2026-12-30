// This software is available under the Apache-2.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2026, Gluu, Inc.

use cedarling::CompileCustomPoliciesError as CoreError;
use pyo3::{create_exception, prelude::*};

create_exception!(
    custom_policies_errors,
    CompileCustomPoliciesError,
    pyo3::exceptions::PyException,
    "Base exception for custom policies that do not compile"
);

create_exception!(
    custom_policies_errors,
    InvalidSetId,
    CompileCustomPoliciesError,
    "Raised when the set id is empty or has characters other than alphanumerics, `_`, `-` or `:`. The rejected id is in `set_id`."
);

create_exception!(
    custom_policies_errors,
    ParseError,
    CompileCustomPoliciesError,
    "Raised when the text is not valid Cedar, or an expression in it is nested too deeply"
);

create_exception!(
    custom_policies_errors,
    NoPolicies,
    CompileCustomPoliciesError,
    "Raised when the text is empty or has only comments"
);

create_exception!(
    custom_policies_errors,
    TemplateNotSupported,
    CompileCustomPoliciesError,
    "Raised when the text has a policy template. Its id is in `id`."
);

create_exception!(
    custom_policies_errors,
    InvalidPolicyId,
    CompileCustomPoliciesError,
    "Raised when a policy id is empty or has characters other than alphanumerics, `_`, `-` or `:`. The rejected id is in `id`."
);

create_exception!(
    custom_policies_errors,
    DuplicatePolicyId,
    CompileCustomPoliciesError,
    "Raised when two policies have the same id. The repeated id is in `id`."
);

pub(super) fn compile_error_to_py(py: Python<'_>, err: &CoreError) -> PyErr {
    let message = err.to_string();
    match err {
        CoreError::InvalidSetId { set_id } => {
            with_attr(py, InvalidSetId::new_err(message), "set_id", set_id)
        },
        // Only the source says what is wrong with the text.
        CoreError::Parse(source) => ParseError::new_err(format!("{message}: {source}")),
        CoreError::NoPolicies => NoPolicies::new_err(message),
        CoreError::TemplateNotSupported { id } => {
            with_attr(py, TemplateNotSupported::new_err(message), "id", id)
        },
        CoreError::InvalidPolicyId { id } => {
            with_attr(py, InvalidPolicyId::new_err(message), "id", id)
        },
        CoreError::DuplicatePolicyId { id } => {
            with_attr(py, DuplicatePolicyId::new_err(message), "id", id)
        },
    }
}

fn with_attr(py: Python<'_>, err: PyErr, name: &str, value: &str) -> PyErr {
    match err.value(py).setattr(name, value) {
        Ok(()) => err,
        Err(setattr_err) => setattr_err,
    }
}

pub(super) fn register_errors(m: &Bound<'_, PyModule>) -> PyResult<()> {
    let py = m.py();
    m.add(
        "CompileCustomPoliciesError",
        py.get_type::<CompileCustomPoliciesError>(),
    )?;
    m.add("InvalidSetId", py.get_type::<InvalidSetId>())?;
    m.add("ParseError", py.get_type::<ParseError>())?;
    m.add("NoPolicies", py.get_type::<NoPolicies>())?;
    m.add(
        "TemplateNotSupported",
        py.get_type::<TemplateNotSupported>(),
    )?;
    m.add("InvalidPolicyId", py.get_type::<InvalidPolicyId>())?;
    m.add("DuplicatePolicyId", py.get_type::<DuplicatePolicyId>())
}
