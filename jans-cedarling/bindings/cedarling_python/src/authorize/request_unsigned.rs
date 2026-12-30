/*
 * This software is available under the Apache-2.0 license.
 * See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
 *
 * Copyright (c) 2024, Gluu, Inc.
 */

use super::authorize_options::{self, AuthorizeOptions};
use super::entity_data::EntityData;
use crate::custom_policies::CustomPolicies;
use pyo3::exceptions::PyRuntimeError;
use pyo3::prelude::*;
use pyo3::types::PyDict;
use serde_pyobject::from_pyobject;

/// RequestUnsigned
/// =======
///
/// A Python wrapper for the Rust `cedarling::RequestUnsigned` struct. Represents
/// authorization data for an unsigned authorization request for an optional single
/// principal.
///
/// Attributes
/// ----------
/// :param principal: Optional `EntityData` representing the principal. When `None`,
///     the core performs partial evaluation of the policies.
/// :param action: The action to be authorized.
/// :param resource: Resource data (wrapped `ResourceData` object).
/// :param context: Python dictionary with additional context.
/// :param options: Optional `AuthorizeOptions`, e.g. a TRACE context.
/// :param custom_policies: Optional `CustomPolicies` added to the store's for this request.
///
/// Example
/// -------
/// ```python
/// # Create a request for authorization
/// request = RequestUnsigned(principal=principal, action="read", resource=resource, context={})
/// ```
#[pyclass]
pub struct RequestUnsigned {
    #[pyo3(get, set)]
    pub principal: Option<EntityData>,
    /// cedar_policy action
    #[pyo3(get, set)]
    pub action: String,
    /// cedar_policy resource data
    #[pyo3(get, set)]
    pub resource: EntityData,
    /// context to be used in cedar_policy; deserialized on every `to_cedarling()`
    /// call so mutations to the source dict (or nested values) are always picked up.
    #[pyo3(get, set)]
    pub context: Py<PyDict>,
    /// Per-call options; never change the decision. The getter returns a copy,
    /// so mutating `req.options.trace` is discarded; assign new options instead.
    #[pyo3(get, set)]
    pub options: Option<AuthorizeOptions>,
    /// Policies added to the store's for this request only.
    #[pyo3(get, set)]
    pub(crate) custom_policies: Option<CustomPolicies>,
}

#[pymethods]
impl RequestUnsigned {
    #[new]
    #[pyo3(signature = (action, resource, context, principal=None, options=None, custom_policies=None))]
    fn new(
        action: String,
        resource: EntityData,
        context: Py<PyDict>,
        principal: Option<EntityData>,
        options: Option<AuthorizeOptions>,
        custom_policies: Option<CustomPolicies>,
    ) -> Self {
        Self {
            principal,
            action,
            resource,
            context,
            options,
            custom_policies,
        }
    }
}

impl RequestUnsigned {
    pub fn to_cedarling(&self) -> Result<cedarling::RequestUnsigned, PyErr> {
        let principal = self.principal.clone().map(std::convert::Into::into);

        let context = Python::attach(|py| -> Result<serde_json::Value, PyErr> {
            let ctx = self.context.clone_ref(py).into_bound(py);
            from_pyobject(ctx).map_err(|err| {
                PyRuntimeError::new_err(format!("Failed to convert context to json: {err}"))
            })
        })?;

        Ok(cedarling::RequestUnsigned {
            principal,
            action: self.action.clone(),
            resource: self.resource.clone().into(),
            context,
            options: authorize_options::to_cedarling(self.options.as_ref()),
            custom_policies: self.custom_policies.clone().map(Into::into),
        })
    }
}
