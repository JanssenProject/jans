// This software is available under the Apache-2.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2026, Gluu, Inc.

use crate::to_object_recursive;
use cedarling::{CompileCustomPoliciesError, PolicyId};
use serde_wasm_bindgen::Error;
use wasm_bindgen::prelude::*;
use wasm_bindgen_futures::js_sys::{self, Reflect};

#[wasm_bindgen(typescript_custom_section)]
const COMPILE_ERROR_TYPE: &str = r#"
/**
 * The error `CustomPolicies.compile` throws. `code` specifies the problem.
 * `NotInitialized` means that Cedarling is not initialized yet.
 */
export type CompileCustomPoliciesError = Error &
  (
    | { code: "InvalidSetId"; set_id: string }
    | { code: "Parse" | "NoPolicies" | "NotInitialized" }
    | {
        code: "TemplateNotSupported" | "InvalidPolicyId" | "DuplicatePolicyId";
        id: string;
      }
  );
"#;

/// Policies of one tenant or agent, compiled once and added to the store's for
/// the requests that carry them. A handle is not tied to a `Cedarling` instance.
#[wasm_bindgen]
#[derive(Clone)]
pub struct CustomPolicies {
    inner: cedarling::CustomPolicies,
}

#[wasm_bindgen]
impl CustomPolicies {
    /// Compile Cedar policy text. This parses the whole text and blocks the event
    /// loop, so call it when a tenant's text changes, not per request.
    ///
    /// Throws a `CompileCustomPoliciesError`.
    ///
    /// ```javascript
    /// const policies = CustomPolicies.compile("tenant-42", policyText);
    /// const result = await cedarling.authorize(JSON.stringify(request), policies);
    /// ```
    pub fn compile(set_id: &str, policy_text: &str) -> Result<CustomPolicies, JsValue> {
        cedarling::CustomPolicies::compile(set_id, policy_text)
            .map(|inner| Self { inner })
            .map_err(|err| compile_error_to_js(&err))
    }

    /// Another handle to the same compiled set, freed on its own. Nothing is
    /// compiled or copied.
    #[wasm_bindgen(js_name = clone)]
    #[must_use]
    pub fn share(&self) -> CustomPolicies {
        self.clone()
    }

    /// The tenant or agent id the set was compiled for.
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn set_id(&self) -> String {
        self.inner.set_id().to_string()
    }

    /// Like `Cedarling.annotationsMap`, which only sees the store's policies.
    /// IDs from outside this set are skipped.
    #[wasm_bindgen(js_name = annotationsMap)]
    pub fn annotations_map(&self, policy_ids: Vec<String>) -> Result<JsValue, Error> {
        let ids: Vec<PolicyId> = policy_ids.iter().map(PolicyId::new).collect();
        let annotations = self.inner.annotations_map(&ids);
        to_object_recursive(serde_wasm_bindgen::to_value(&annotations)?)
    }

    /// Like `Cedarling.annotationValues`, which only sees the store's policies.
    /// IDs from outside this set are skipped.
    #[wasm_bindgen(js_name = annotationValues)]
    #[must_use]
    pub fn annotation_values(&self, policy_ids: Vec<String>, key: &str) -> Vec<String> {
        let ids: Vec<PolicyId> = policy_ids.iter().map(PolicyId::new).collect();
        self.inner.annotation_values(&ids, key)
    }

    /// Like `Cedarling.annotationsByPolicy`, which only sees the store's policies.
    /// IDs from outside this set are skipped.
    #[wasm_bindgen(js_name = annotationsByPolicy)]
    pub fn annotations_by_policy(&self, policy_ids: Vec<String>) -> Result<JsValue, Error> {
        let ids: Vec<PolicyId> = policy_ids.iter().map(PolicyId::new).collect();
        let by_policy = self.inner.annotations_by_policy(&ids);
        to_object_recursive(serde_wasm_bindgen::to_value(&by_policy)?)
    }
}

#[wasm_bindgen]
extern "C" {
    /// A borrowed `CustomPolicies` argument. `Option<CustomPolicies>` would consume the
    /// handle, and its next use would mean "no custom policies".
    #[wasm_bindgen(typescript_type = "CustomPolicies")]
    pub type CustomPoliciesRef;

    #[wasm_bindgen(method, structural, catch, js_name = clone)]
    fn share(this: &CustomPoliciesRef) -> Result<CustomPolicies, JsValue>;
}

/// Anything but a live handle is an error, so a `forbid` in the set is never dropped.
pub(crate) fn custom_policies_to_core(
    handle: Option<CustomPoliciesRef>,
) -> Result<Option<cedarling::CustomPolicies>, Error> {
    let Some(handle) = handle else {
        return Ok(None);
    };
    match handle.share() {
        Ok(policies) => Ok(Some(policies.inner)),
        Err(cause) => {
            let error =
                js_sys::Error::new("custom_policies is not a CustomPolicies handle, or was freed");
            error.set_cause(&cause);
            Err(JsValue::from(error).into())
        },
    }
}

fn compile_error_to_js(err: &CompileCustomPoliciesError) -> JsValue {
    let message = err.to_string();
    let error = |code: &str, message: &str| {
        let error = js_sys::Error::new(message);
        error.set_name("CompileCustomPoliciesError");
        with_property(error, "code", code)
    };
    let result = match err {
        CompileCustomPoliciesError::InvalidSetId { set_id } => {
            error("InvalidSetId", &message).and_then(|error| with_property(error, "set_id", set_id))
        },
        // Only the source says what is wrong with the text.
        CompileCustomPoliciesError::Parse(source) => {
            error("Parse", &format!("{message}: {source}"))
        },
        CompileCustomPoliciesError::NoPolicies => error("NoPolicies", &message),
        CompileCustomPoliciesError::TemplateNotSupported { id } => {
            error("TemplateNotSupported", &message).and_then(|error| with_property(error, "id", id))
        },
        CompileCustomPoliciesError::InvalidPolicyId { id } => {
            error("InvalidPolicyId", &message).and_then(|error| with_property(error, "id", id))
        },
        CompileCustomPoliciesError::DuplicatePolicyId { id } => {
            error("DuplicatePolicyId", &message).and_then(|error| with_property(error, "id", id))
        },
    };
    result.map_or_else(|reflect_error| reflect_error, JsValue::from)
}

fn with_property(error: js_sys::Error, name: &str, value: &str) -> Result<js_sys::Error, JsValue> {
    Reflect::set(&error, &name.into(), &value.into()).map(|_| error)
}
