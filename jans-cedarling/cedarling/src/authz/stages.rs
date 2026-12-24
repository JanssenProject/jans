// This software is available under the Apache-2.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2026, Gluu, Inc.

//! Combines the evaluations of two policy sets into the response Cedar would give for one
//! merged set, because merging would clone the whole store on every request.

use std::collections::HashSet;

use cedar_policy::{
    AuthorizationError, Decision, Effect, PartialResponse, Policy, PolicyId, Response,
};

/// What one policy set says about a request. Cedar evaluates each policy on its own, so the
/// union of two outcomes is the outcome of the merged set; a decision alone would lose residuals.
pub(super) struct StageOutcome {
    satisfied: PoliciesByEffect,
    residual: PoliciesByEffect,
    errors: Vec<AuthorizationError>,
}

#[derive(Default)]
struct PoliciesByEffect {
    permits: HashSet<PolicyId>,
    forbids: HashSet<PolicyId>,
}

impl StageOutcome {
    /// Joins the policies of both stages, as if they were in one set.
    pub(super) fn combine(self, other: Self) -> Self {
        let mut errors = self.errors;
        errors.extend(other.errors);
        Self {
            satisfied: self.satisfied.union(other.satisfied),
            residual: self.residual.union(other.residual),
            errors,
        }
    }

    /// Decides over the collected policies.
    pub(super) fn into_response(self) -> Response {
        let Self {
            satisfied,
            residual,
            errors,
        } = self;

        // The order follows `PartialResponse::decision`.
        if !satisfied.forbids.is_empty() {
            Response::new(Decision::Deny, satisfied.forbids, errors)
        } else if satisfied.permits.is_empty() && residual.permits.is_empty() {
            Response::new(Decision::Deny, HashSet::new(), errors)
        } else if satisfied.permits.is_empty() || !residual.forbids.is_empty() {
            fail_closed_deny(residual.into_ids(), errors)
        } else {
            Response::new(Decision::Allow, satisfied.permits, errors)
        }
    }
}

impl From<Response> for StageOutcome {
    fn from(response: Response) -> Self {
        let diagnostics = response.diagnostics();
        let determining = diagnostics.reason().cloned().collect();
        let satisfied = match response.decision() {
            Decision::Allow => PoliciesByEffect {
                permits: determining,
                forbids: HashSet::new(),
            },
            // Satisfied permits are not reported here, and a forbid overrides them anyway.
            Decision::Deny => PoliciesByEffect {
                permits: HashSet::new(),
                forbids: determining,
            },
        };
        Self {
            satisfied,
            residual: PoliciesByEffect::default(),
            errors: diagnostics.errors().cloned().collect(),
        }
    }
}

impl From<PartialResponse> for StageOutcome {
    fn from(response: PartialResponse) -> Self {
        Self {
            satisfied: response.definitely_satisfied().collect(),
            residual: response.nontrivial_residuals().collect(),
            errors: partial_errors(response),
        }
    }
}

impl PoliciesByEffect {
    fn union(mut self, other: Self) -> Self {
        self.permits.extend(other.permits);
        self.forbids.extend(other.forbids);
        self
    }

    fn into_ids(self) -> HashSet<PolicyId> {
        let mut ids = self.permits;
        ids.extend(self.forbids);
        ids
    }
}

impl FromIterator<Policy> for PoliciesByEffect {
    fn from_iter<I: IntoIterator<Item = Policy>>(policies: I) -> Self {
        let mut by_effect = Self::default();
        for policy in policies {
            match policy.effect() {
                Effect::Permit => by_effect.permits.insert(policy.id().clone()),
                Effect::Forbid => by_effect.forbids.insert(policy.id().clone()),
            };
        }
        by_effect
    }
}

/// The answer when a decision depends on the missing principal: the residual policies become
/// the `reason`, so the caller sees which ones blocked it.
fn fail_closed_deny(residuals: HashSet<PolicyId>, errors: Vec<AuthorizationError>) -> Response {
    Response::new(Decision::Deny, residuals, errors)
}

/// `concretize` is the only public way to get the errors out of a [`PartialResponse`].
fn partial_errors(response: PartialResponse) -> Vec<AuthorizationError> {
    response
        .concretize()
        .diagnostics()
        .errors()
        .cloned()
        .collect()
}

#[cfg(test)]
mod tests {
    use std::collections::BTreeSet;
    use std::str::FromStr;

    use cedar_policy::{Authorizer, Context, Entities, EntityUid, PolicySet, Request};

    use super::*;

    const NO_MATCH: &str = r#"permit(principal, action == Action::"other", resource);"#;
    const PERMIT: &str = "permit(principal, action, resource);";
    const FORBID: &str = "forbid(principal, action, resource);";
    // These depend on the principal: residual without one, satisfied with `alice`.
    const ALICE_PERMIT: &str = r#"permit(principal == User::"alice", action, resource);"#;
    const ALICE_FORBID: &str = r#"forbid(principal == User::"alice", action, resource);"#;
    const ERROR: &str = "permit(principal, action, resource) when { resource.missing };";

    /// Everything a caller can observe in a response, in a comparable form.
    #[derive(Debug, PartialEq)]
    struct Observed {
        decision: Decision,
        reason: BTreeSet<String>,
        errors: BTreeSet<String>,
    }

    impl From<&Response> for Observed {
        fn from(response: &Response) -> Self {
            let diagnostics = response.diagnostics();
            Self {
                decision: response.decision(),
                reason: diagnostics.reason().map(ToString::to_string).collect(),
                errors: diagnostics.errors().map(ToString::to_string).collect(),
            }
        }
    }

    fn uid(text: &str) -> EntityUid {
        EntityUid::from_str(text).expect("test uid should parse")
    }

    fn request(principal: Option<&str>) -> Request {
        let builder = Request::builder()
            .action(uid(r#"Action::"read""#))
            .resource(uid(r#"File::"f""#))
            .context(Context::empty());
        match principal {
            Some(principal) => builder.principal(uid(principal)).build(),
            None => builder.build(),
        }
    }

    /// Parses `text` with ids that stay unique when the sets are merged.
    fn policy_set(prefix: &str, text: &str) -> PolicySet {
        let parsed = PolicySet::from_str(text).expect("test policies should parse");
        PolicySet::from_policies(
            parsed
                .policies()
                .map(|policy| policy.new_id(PolicyId::new(format!("{prefix}/{}", policy.id())))),
        )
        .expect("prefixed ids should be unique")
    }

    fn merged(store: &PolicySet, custom: &PolicySet) -> PolicySet {
        PolicySet::from_policies(store.policies().chain(custom.policies()).cloned())
            .expect("prefixed ids should be unique")
    }

    fn stage(request: &Request, policies: &PolicySet) -> StageOutcome {
        let authorizer = Authorizer::new();
        if request.principal().is_some() {
            authorizer
                .is_authorized(request, policies, &Entities::empty())
                .into()
        } else {
            authorizer
                .is_authorized_partial(request, policies, &Entities::empty())
                .into()
        }
    }

    /// Cedar's own answer for one set, with the documented Deny where Cedar cannot decide.
    fn cedar_answer(request: &Request, policies: &PolicySet) -> Observed {
        let authorizer = Authorizer::new();
        if request.principal().is_some() {
            return (&authorizer.is_authorized(request, policies, &Entities::empty())).into();
        }
        let partial = authorizer.is_authorized_partial(request, policies, &Entities::empty());
        let undecided = partial.decision().is_none();
        let residuals = partial
            .nontrivial_residuals()
            .map(|policy| policy.id().to_string())
            .collect();
        let concrete = Observed::from(&partial.concretize());
        if undecided {
            Observed {
                decision: Decision::Deny,
                reason: residuals,
                ..concrete
            }
        } else {
            concrete
        }
    }

    #[test]
    fn combining_equals_evaluating_one_merged_set() {
        let single = [NO_MATCH, PERMIT, FORBID, ALICE_PERMIT, ALICE_FORBID, ERROR];
        // Up to two policies per stage, so a stage can hold several outcomes at once.
        let mut stages = vec![String::new()];
        for (index, first) in single.iter().enumerate() {
            stages.push((*first).to_string());
            for second in single.iter().skip(index + 1) {
                stages.push(format!("{first}\n{second}"));
            }
        }

        for principal in [Some(r#"User::"alice""#), None] {
            let request = request(principal);
            for store_text in &stages {
                for custom_text in &stages {
                    let store = policy_set("store", store_text);
                    let custom = policy_set("custom", custom_text);

                    let combined = stage(&request, &store)
                        .combine(stage(&request, &custom))
                        .into_response();

                    assert_eq!(
                        Observed::from(&combined),
                        cedar_answer(&request, &merged(&store, &custom)),
                        "principal: {principal:?}\nstore: {store_text}\ncustom: {custom_text}"
                    );
                }
            }
        }
    }
}
