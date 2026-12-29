// This software is available under the Apache-2.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2026, Gluu, Inc.

use std::collections::HashMap;
use std::fmt;
use std::sync::Arc;

use cedar_policy::{ParseErrors, Policy, PolicyId, PolicySet, Template};
use jans_trace_core::Digest;
use jans_trace_core::inputs::custom_policies_hash;
use smol_str::SmolStr;

use crate::common::policy_store::PoliciesContainer;
use crate::common::policy_store::policy_parser::is_valid_policy_id;
use crate::log::CustomPoliciesLogInfo;
use crate::trace::CustomPolicyFacts;

/// Policy text may come from a tenant, and deep nesting overflows the stack, which aborts the
/// process. The value is low because wasm32 has a 1 MiB stack by default.
const MAX_POLICY_DEPTH: usize = 24;

/// Policies of one tenant or agent, compiled once so requests never pay for parsing.
/// Cloning shares the compiled set, and a handle is not tied to a `Cedarling` instance.
#[derive(Clone)]
pub struct CustomPolicies(Arc<CompiledSet>);

struct CompiledSet {
    set_id: SmolStr,
    hash: Digest,
    /// `*` is not allowed in a policy id, so no policy of the set can share this key.
    metrics_key: String,
    policies: PoliciesContainer,
}

impl CustomPolicies {
    /// Names each policy `{set_id}/{id}`, apart from other sets and archive stores (legacy YAML/JSON
    /// stores may use `/`). `id` is `@id`, or Cedar's positional id, which shifts with the text.
    pub fn compile(set_id: &str, policy_text: &str) -> Result<Self, CompileCustomPoliciesError> {
        if !is_valid_policy_id(set_id) {
            return Err(CompileCustomPoliciesError::InvalidSetId {
                set_id: set_id.to_string(),
            });
        }

        let parsed = PolicySet::from_str_with_depth_limit(policy_text, MAX_POLICY_DEPTH)
            .map_err(|err| CompileCustomPoliciesError::Parse(Box::new(err)))?;
        if let Some(id) = parsed.templates().map(template_id).min() {
            return Err(CompileCustomPoliciesError::TemplateNotSupported { id: id.to_string() });
        }

        // Cedar's iteration order is not stable; sorting makes the reported error so.
        let mut policies: Vec<&Policy> = parsed.policies().collect();
        policies.sort_unstable_by_key(|policy| policy.id());
        if policies.is_empty() {
            return Err(CompileCustomPoliciesError::NoPolicies);
        }

        let mut policy_set = PolicySet::new();
        for policy in policies {
            let id = policy_id(policy);
            if !is_valid_policy_id(id) {
                return Err(CompileCustomPoliciesError::InvalidPolicyId { id: id.to_string() });
            }
            // For a static policy, a taken id is the only way `add` fails.
            policy_set
                .add(policy.new_id(PolicyId::new(format!("{set_id}/{id}"))))
                .map_err(|_| CompileCustomPoliciesError::DuplicatePolicyId {
                    id: id.to_string(),
                })?;
        }

        Ok(Self(Arc::new(CompiledSet {
            set_id: set_id.into(),
            hash: custom_policies_hash(policy_text),
            metrics_key: format!("{set_id}/*"),
            policies: PoliciesContainer::new_empty(policy_set),
        })))
    }

    /// The tenant or agent id this set was compiled for.
    #[must_use]
    pub fn set_id(&self) -> &str {
        &self.0.set_id
    }

    pub(super) fn policy_set(&self) -> &PolicySet {
        self.0.policies.get_set()
    }

    /// Names the whole set in metrics: its policy ids may come from a tenant, `set_id` does not.
    pub(super) fn metrics_key(&self) -> &str {
        &self.0.metrics_key
    }

    /// The prefix check spares most ids a `PolicyId` allocation, but cannot decide alone: ids of
    /// legacy YAML/JSON stores may start with the same prefix.
    pub(super) fn contains(&self, id: &str) -> bool {
        id.strip_prefix(self.set_id())
            .is_some_and(|rest| rest.starts_with('/'))
            && self.policy_set().policy(&PolicyId::new(id)).is_some()
    }

    /// Like [`Cedarling::annotations_map`](crate::Cedarling::annotations_map), which only
    /// sees the store's policies. Ids from outside this set are skipped.
    pub fn annotations_map<'a>(
        &self,
        ids: impl IntoIterator<Item = &'a PolicyId>,
    ) -> HashMap<String, String> {
        self.0.policies.annotations_map(ids)
    }

    /// Like [`Cedarling::annotation_values`](crate::Cedarling::annotation_values), which only
    /// sees the store's policies. Ids from outside this set are skipped.
    pub fn annotation_values<'a>(
        &self,
        ids: impl IntoIterator<Item = &'a PolicyId>,
        key: &str,
    ) -> Vec<String> {
        self.0.policies.annotation_values(ids, key)
    }

    /// Like [`Cedarling::annotations_by_policy`](crate::Cedarling::annotations_by_policy), which
    /// only sees the store's policies. Ids from outside this set are skipped.
    pub fn annotations_by_policy<'a>(
        &self,
        ids: impl IntoIterator<Item = &'a PolicyId>,
    ) -> HashMap<String, HashMap<String, String>> {
        self.0.policies.annotations_by_policy(ids)
    }
}

/// The same id over the same text always compiles to the same policies.
impl PartialEq for CustomPolicies {
    fn eq(&self, other: &Self) -> bool {
        self.0.set_id == other.0.set_id && self.0.hash == other.0.hash
    }
}

impl Eq for CustomPolicies {}

impl From<&CustomPolicies> for CustomPoliciesLogInfo {
    fn from(custom_policies: &CustomPolicies) -> Self {
        Self {
            set_id: custom_policies.0.set_id.clone(),
            hash: custom_policies.0.hash,
        }
    }
}

impl From<&CustomPolicies> for CustomPolicyFacts {
    fn from(custom_policies: &CustomPolicies) -> Self {
        Self {
            set_id: custom_policies.0.set_id.clone(),
            policy_hash: custom_policies.0.hash,
        }
    }
}

/// Leaves the policies out, so a host that prints a request does not leak a tenant's rules.
impl fmt::Debug for CustomPolicies {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("CustomPolicies")
            .field("set_id", &self.0.set_id)
            .field("hash", &format_args!("{}", self.0.hash))
            .finish()
    }
}

fn policy_id(policy: &Policy) -> &str {
    policy
        .annotation("id")
        .unwrap_or_else(|| policy.id().as_ref())
}

fn template_id(template: &Template) -> &str {
    template
        .annotation("id")
        .unwrap_or_else(|| template.id().as_ref())
}

/// Why [`CustomPolicies::compile`] rejected a set. Policy ids are the ones in the text,
/// without the set prefix, so the policies' author can find them.
#[derive(Debug, thiserror::Error)]
pub enum CompileCustomPoliciesError {
    /// The set id is empty or would make policy ids ambiguous.
    #[error(
        "invalid custom policy set id {set_id:?}: expected one or more alphanumerics, `_`, `-` or `:`"
    )]
    InvalidSetId {
        /// The rejected set id.
        set_id: String,
    },
    /// The text is not valid Cedar, or an expression in it is nested too deeply.
    #[error(
        "failed to parse the custom policies: expected Cedar policy text with an expression depth of at most {max}",
        max = MAX_POLICY_DEPTH
    )]
    Parse(#[source] Box<ParseErrors>),
    /// The text parses but is empty or holds only comments.
    #[error("found no custom policies: expected at least one")]
    NoPolicies,
    /// A request has no way to link a template.
    #[error("found template {id:?} in the custom policies: expected only static policies")]
    TemplateNotSupported {
        /// The template's `@id`, or its Cedar id.
        id: String,
    },
    /// A policy's `@id` breaks the rule store policy ids follow.
    #[error("invalid custom policy id {id:?}: expected one or more alphanumerics, `_`, `-` or `:`")]
    InvalidPolicyId {
        /// The rejected `@id`.
        id: String,
    },
    /// Two policies would get the same id, so logs could not tell them apart.
    #[error("found custom policy id {id:?} more than once: expected unique ids")]
    DuplicatePolicyId {
        /// The repeated id.
        id: String,
    },
}

#[cfg(test)]
mod tests {
    use std::error::Error;

    use super::*;

    const TWO_POLICIES: &str = r#"
        @id("read") @tier("gold") permit(principal, action, resource);
        forbid(principal, action, resource);
    "#;

    fn compile(policy_text: &str) -> CustomPolicies {
        CustomPolicies::compile("tenant-1", policy_text).expect("the policy text should compile")
    }

    fn compile_err(policy_text: &str) -> CompileCustomPoliciesError {
        CustomPolicies::compile("tenant-1", policy_text)
            .expect_err("the policy text should be rejected")
    }

    #[test]
    fn policy_ids_are_prefixed_with_the_set_id() {
        let custom = compile(TWO_POLICIES);
        let mut ids: Vec<&str> = custom
            .0
            .policies
            .get_set()
            .policies()
            .map(|policy| policy.id().as_ref())
            .collect();
        ids.sort_unstable();

        assert_eq!(custom.set_id(), "tenant-1", "the handle keeps its set id");
        assert_eq!(
            ids,
            ["tenant-1/policy1", "tenant-1/read"],
            "`@id` is used when present and Cedar's id otherwise"
        );
    }

    #[test]
    fn invalid_set_ids_are_rejected() {
        for bad in ["", "tenant/1", "tenant 1"] {
            let err = CustomPolicies::compile(bad, TWO_POLICIES)
                .expect_err("the set id should be rejected");
            assert!(
                matches!(&err, CompileCustomPoliciesError::InvalidSetId { set_id } if set_id == bad),
                "expected InvalidSetId for {bad:?}, got: {err:?}"
            );
        }
    }

    #[test]
    fn malformed_text_keeps_the_cedar_error_as_source() {
        let err = compile_err("permit(principal, action");
        assert!(
            matches!(&err, CompileCustomPoliciesError::Parse(_)),
            "expected Parse, got: {err:?}"
        );
        assert!(
            err.source().is_some(),
            "Cedar's own error should be reachable, it says where the text is wrong"
        );
    }

    /// Without the limit, the parentheses overflow the stack while parsing. A long chain parses,
    /// but can overflow the wasm32 stack during authorization.
    #[test]
    fn too_deep_policies_are_rejected() {
        let nested = format!("{}true{}", "(".repeat(200), ")".repeat(200));
        let chained = vec!["resource.a == 1"; 200].join(" || ");

        for condition in [nested, chained] {
            let err = compile_err(&format!(
                "permit(principal, action, resource) when {{ {condition} }};"
            ));
            assert!(
                matches!(&err, CompileCustomPoliciesError::Parse(_)),
                "expected Parse, got: {err:?}"
            );
            let source = err.source().expect("Cedar's own error should be reachable");
            assert!(
                source.to_string().contains("depth"),
                "the error should name the depth, not the syntax, got: {source}"
            );
        }
    }

    /// The docs promise this length to policy authors. `unless` and the nested attribute add depth.
    #[test]
    fn chain_of_fifteen_conditions_compiles() {
        for operator in [" || ", " && "] {
            let condition = vec!["context.geo.country == \"US\""; 15].join(operator);
            compile(&format!(
                "permit(principal, action, resource) when {{ {condition} }} unless {{ resource.archived }};"
            ));
        }
    }

    #[test]
    fn text_without_policies_is_rejected() {
        for text in ["", "// only a comment\n"] {
            let err = compile_err(text);
            assert!(
                matches!(err, CompileCustomPoliciesError::NoPolicies),
                "expected NoPolicies for {text:?}, got: {err:?}"
            );
        }
    }

    #[test]
    fn templates_are_rejected_by_id() {
        let err = compile_err(
            r#"
            permit(principal, action, resource);
            @id("shared") permit(principal == ?principal, action, resource);
            "#,
        );
        assert!(
            matches!(&err, CompileCustomPoliciesError::TemplateNotSupported { id } if id == "shared"),
            "expected TemplateNotSupported for `shared`, got: {err:?}"
        );
    }

    #[test]
    fn invalid_policy_ids_are_rejected() {
        for bad in ["", "a/b", "has space"] {
            let err = compile_err(&format!(
                "@id(\"{bad}\") permit(principal, action, resource);"
            ));
            assert!(
                matches!(&err, CompileCustomPoliciesError::InvalidPolicyId { id } if id == bad),
                "expected InvalidPolicyId for {bad:?}, got: {err:?}"
            );
        }
    }

    #[test]
    fn duplicate_policy_ids_are_rejected() {
        let same_annotation = r#"
            @id("read") permit(principal, action, resource);
            @id("read") forbid(principal, action, resource);
        "#;
        // Cedar names the second policy `policy1`, the id the first one claims.
        let annotation_matches_cedar_id = r#"
            @id("policy1") permit(principal, action, resource);
            forbid(principal, action, resource);
        "#;

        for (text, repeated) in [
            (same_annotation, "read"),
            (annotation_matches_cedar_id, "policy1"),
        ] {
            let err = compile_err(text);
            assert!(
                matches!(&err, CompileCustomPoliciesError::DuplicatePolicyId { id } if id == repeated),
                "expected DuplicatePolicyId for {repeated:?}, got: {err:?}"
            );
        }
    }

    #[test]
    fn annotation_queries_see_only_this_set() {
        let custom = compile(TWO_POLICIES);
        let ids = [PolicyId::new("tenant-1/read"), PolicyId::new("read")];
        let expected = HashMap::from([
            ("id".to_string(), "read".to_string()),
            ("tier".to_string(), "gold".to_string()),
        ]);

        assert_eq!(
            custom.annotations_map(&ids),
            expected,
            "the prefixed id resolves to the policy's annotations"
        );
        assert_eq!(
            custom.annotation_values(&ids, "tier"),
            ["gold"],
            "only the prefixed id yields a value"
        );
        assert_eq!(
            custom.annotations_by_policy(&ids),
            HashMap::from([("tenant-1/read".to_string(), expected)]),
            "annotations are grouped by the prefixed id, and the bare id is skipped"
        );
    }

    #[test]
    fn equality_compares_set_id_and_text() {
        let custom = compile(TWO_POLICIES);
        let other_tenant =
            CustomPolicies::compile("tenant-2", TWO_POLICIES).expect("the text should compile");

        assert_eq!(
            custom,
            compile(TWO_POLICIES),
            "compiling the same input again gives an equal handle"
        );
        assert_ne!(custom, other_tenant, "another set id is another set");
        assert_ne!(
            custom,
            compile(&format!("{TWO_POLICIES} ")),
            "the hash covers the text bytes exactly as received"
        );
    }

    #[test]
    fn debug_shows_the_hash_but_not_the_policies() {
        let debug = format!("{:?}", compile(TWO_POLICIES));

        assert!(
            debug.contains("tenant-1") && debug.contains("sha256:"),
            "the set should be identifiable, got: {debug}"
        );
        assert!(
            !debug.contains("gold") && !debug.contains("permit"),
            "policy content should not be printed, got: {debug}"
        );
    }

    #[test]
    fn handle_can_be_shared_between_threads() {
        fn assert_send_sync<T: Send + Sync>() {}
        assert_send_sync::<CustomPolicies>();
    }
}
