// This software is available under the Apache-2.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2026, Gluu, Inc.

use std::collections::HashMap;

use cedarling::PolicyId;
use pyo3::prelude::*;
use pyo3::Bound;

mod errors;

/// CustomPolicies
/// ==============
///
/// A Python wrapper for the Rust `cedarling::CustomPolicies` struct.
/// Policies of one tenant or agent, compiled once and added to the store's for
/// the requests you pass them with. A handle is not tied to a `Cedarling` instance.
///
/// Attributes
/// ----------
/// :param set_id: The tenant or agent id the set was compiled for (read-only).
///
/// Example
/// -------
/// ```python
/// policies = CustomPolicies.compile("tenant-42", policy_text)
/// request = RequestUnsigned(
///     action=action, resource=resource, context={}, custom_policies=policies
/// )
/// ```
#[pyclass(frozen, from_py_object)]
#[derive(Clone)]
pub(crate) struct CustomPolicies(cedarling::CustomPolicies);

#[pymethods]
impl CustomPolicies {
    /// Compile Cedar policy text. This parses the whole text, so call it at startup
    /// or when a tenant's text changes, not per request.
    ///
    /// :param set_id: Tenant or agent id: alphanumerics, `_`, `-` or `:`.
    /// :param policy_text: One or more static Cedar policies.
    /// :raises CompileCustomPoliciesError: A subclass names the reason.
    #[staticmethod]
    fn compile(py: Python<'_>, set_id: &str, policy_text: &str) -> PyResult<Self> {
        py.detach(|| cedarling::CustomPolicies::compile(set_id, policy_text))
            .map(Self)
            .map_err(|err| errors::compile_error_to_py(py, &err))
    }

    #[getter]
    fn set_id(&self) -> &str {
        self.0.set_id()
    }

    /// Like `Cedarling.annotations_map`, which only sees the store's policies.
    /// IDs from outside this set are skipped.
    fn annotations_map(&self, policy_ids: Vec<String>) -> HashMap<String, String> {
        let ids: Vec<PolicyId> = policy_ids.iter().map(PolicyId::new).collect();
        self.0.annotations_map(&ids)
    }

    /// Like `Cedarling.annotation_values`, which only sees the store's policies.
    /// IDs from outside this set are skipped.
    fn annotation_values(&self, policy_ids: Vec<String>, key: &str) -> Vec<String> {
        let ids: Vec<PolicyId> = policy_ids.iter().map(PolicyId::new).collect();
        self.0.annotation_values(&ids, key)
    }

    /// Like `Cedarling.annotations_by_policy`, which only sees the store's policies.
    /// IDs from outside this set are skipped.
    fn annotations_by_policy(
        &self,
        policy_ids: Vec<String>,
    ) -> HashMap<String, HashMap<String, String>> {
        let ids: Vec<PolicyId> = policy_ids.iter().map(PolicyId::new).collect();
        self.0.annotations_by_policy(&ids)
    }

    fn __repr__(&self) -> String {
        format!("{:?}", self.0)
    }
}

impl From<CustomPolicies> for cedarling::CustomPolicies {
    fn from(value: CustomPolicies) -> Self {
        value.0
    }
}

pub(crate) fn register_entities(m: &Bound<'_, PyModule>) -> PyResult<()> {
    m.add_class::<CustomPolicies>()?;

    let submodule = PyModule::new(m.py(), "custom_policies_errors")?;
    errors::register_errors(&submodule)?;
    m.add_submodule(&submodule)?;

    // As for data_errors_ctx: `add_submodule` alone does not make the module importable.
    let modules = m.py().import("sys")?.getattr("modules")?;
    modules.set_item("cedarling_python.custom_policies_errors", submodule)
}
