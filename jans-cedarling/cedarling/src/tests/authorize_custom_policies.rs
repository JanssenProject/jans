// This software is available under the Apache-2.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2026, Gluu, Inc.

use std::collections::{BTreeSet, HashMap};

use jans_trace_core::inputs::custom_policies_hash;
use serde_json::{Value, json};

use super::utils::cedarling_util::get_cedarling_with_callback;
use super::utils::generate_token_using_claims;
use super::utils::test_helpers::{create_test_principal, create_test_unsigned_request};
use crate::common::policy_store::test_utils::PolicyStoreTestBuilder;
use crate::log::test_support::PopLogValues;
use crate::{
    AuthorizeMultiIssuerRequest, BatchAuthorizeMultiIssuerRequest, BatchAuthorizeUnsignedRequest,
    BatchItem, BootstrapConfig, Cedarling, CustomPolicies, EntityData, PolicyStoreSource,
    RequestUnsigned, TokenInput,
};

const READ: &str = r#"TestApp::Action::"read""#;
const PERMIT_ALL: &str = r#"@id("all") permit(principal, action, resource);"#;
/// Leaves `read` denied, so an Allow has to come from the custom policies.
const PERMIT_WRITE: &str = r#"permit(principal, action == TestApp::Action::"write", resource);"#;
const FORBID_ALL: &str = r#"@id("none") forbid(principal, action, resource);"#;
/// Depends on the principal, so it stays undecided in a request without one.
const PERMIT_ALICE: &str =
    r#"@id("alice") permit(principal == TestApp::User::"alice", action, resource);"#;
const FORBID_ALICE: &str =
    r#"@id("alice") forbid(principal == TestApp::User::"alice", action, resource);"#;

fn collect_metrics(config: &mut BootstrapConfig) {
    config.authorization_config.metrics_collection = true;
}

async fn cedarling_with(store_policy: &str) -> Cedarling {
    let archive = PolicyStoreTestBuilder::new("abc123def456")
        .with_policy("store", store_policy)
        .build_archive()
        .expect("test archive should build");
    get_cedarling_with_callback(PolicyStoreSource::ArchiveBytes(archive), collect_metrics).await
}

fn tenant(policy_text: &str) -> CustomPolicies {
    CustomPolicies::compile("tenant", policy_text).expect("custom policies should compile")
}

fn entity(entity_type: &str, id: &str) -> EntityData {
    create_test_principal(entity_type, id, json!({})).expect("test entity should build")
}

fn alice() -> EntityData {
    entity("TestApp::User", "alice")
}

fn read(principal: Option<EntityData>) -> RequestUnsigned {
    create_test_unsigned_request(READ, principal, entity("TestApp::Resource", "r1"))
}

fn reason(response: &cedar_policy::Response) -> BTreeSet<String> {
    response
        .diagnostics()
        .reason()
        .map(ToString::to_string)
        .collect()
}

/// One store and custom set, and the decision they should give together.
struct Case {
    store: &'static str,
    custom: &'static str,
    allowed: bool,
    reason: &'static [&'static str],
}

async fn check(principal: Option<EntityData>, cases: &[Case]) {
    for case in cases {
        let result = cedarling_with(case.store)
            .await
            .authorize(read(principal.clone()).with_custom_policies(tenant(case.custom)))
            .await
            .expect("request should be evaluated");

        assert_eq!(
            result.decision, case.allowed,
            "decision for store {:?} with custom {:?}",
            case.store, case.custom
        );
        assert_eq!(
            reason(&result.response),
            case.reason.iter().map(ToString::to_string).collect(),
            "reason for store {:?} with custom {:?}",
            case.store,
            case.custom
        );
    }
}

#[tokio::test]
async fn custom_policies_are_added_to_the_store() {
    let store_only = cedarling_with(PERMIT_WRITE)
        .await
        .authorize(read(Some(alice())))
        .await
        .expect("request should be evaluated");
    assert!(!store_only.decision, "no store policy permits `read`");

    check(
        Some(alice()),
        &[
            Case {
                store: PERMIT_WRITE,
                custom: PERMIT_ALL,
                allowed: true,
                reason: &["tenant/all"],
            },
            Case {
                store: FORBID_ALL,
                custom: PERMIT_ALL,
                allowed: false,
                reason: &["none"],
            },
            Case {
                store: PERMIT_ALL,
                custom: FORBID_ALL,
                allowed: false,
                reason: &["tenant/none"],
            },
            Case {
                store: FORBID_ALL,
                custom: FORBID_ALL,
                allowed: false,
                reason: &["none", "tenant/none"],
            },
        ],
    )
    .await;
}

#[tokio::test]
async fn without_a_principal_an_undecided_forbid_still_wins() {
    check(
        None,
        &[
            // The store has no permit, yet its forbid may apply: a custom permit must not hide it.
            Case {
                store: FORBID_ALICE,
                custom: PERMIT_ALL,
                allowed: false,
                reason: &["alice"],
            },
            Case {
                store: PERMIT_ALL,
                custom: FORBID_ALICE,
                allowed: false,
                reason: &["tenant/alice"],
            },
            // An undecided permit cannot turn a satisfied permit into a Deny.
            Case {
                store: PERMIT_ALICE,
                custom: PERMIT_ALL,
                allowed: true,
                reason: &["tenant/all"],
            },
        ],
    )
    .await;
}

#[tokio::test]
async fn handle_resolves_the_annotations_of_its_policies() {
    let custom = tenant(
        r#"
        @id("read") @tier("gold") permit(principal, action, resource);
        @tier("silver") permit(principal, action, resource);
        "#,
    );
    let cedarling = cedarling_with(PERMIT_ALL).await;
    let result = cedarling
        .authorize(read(Some(alice())).with_custom_policies(custom.clone()))
        .await
        .expect("request should be evaluated");

    assert_eq!(
        reason(&result.response),
        ["all", "tenant/policy1", "tenant/read"]
            .map(String::from)
            .into(),
        "custom ids come from `@id`, or from Cedar without one"
    );
    let mut tiers = custom.annotation_values(result.response.diagnostics().reason(), "tier");
    tiers.sort();
    assert_eq!(tiers, ["gold", "silver"], "the handle resolves its own ids");
    assert_eq!(
        cedarling.annotations_by_policy(result.response.diagnostics().reason()),
        HashMap::from([(
            "all".to_string(),
            HashMap::from([("id".to_string(), "all".to_string())])
        )]),
        "`Cedarling` resolves only the store's ids"
    );
}

#[tokio::test]
async fn one_handle_serves_several_instances() {
    let custom = tenant(PERMIT_ALL);
    let open = cedarling_with(PERMIT_WRITE).await;
    let closed = cedarling_with(FORBID_ALL).await;

    for (cedarling, allowed) in [(&open, true), (&closed, false)] {
        let result = cedarling
            .authorize(read(Some(alice())).with_custom_policies(custom.clone()))
            .await
            .expect("request should be evaluated");
        assert_eq!(
            result.decision, allowed,
            "the same handle is combined with each instance's own store"
        );
    }
}

#[tokio::test]
async fn unsigned_batch_applies_one_set_to_every_item() {
    let item = |id: &str| BatchItem {
        resource: entity("TestApp::Resource", id),
        action: READ.to_string(),
        context: json!({}),
    };
    let custom = tenant(
        r#"@id("r1") forbid(principal, action, resource == TestApp::Resource::"r1");
        @id("r3") forbid(principal, action, resource == TestApp::Resource::"r3");"#,
    );
    let cedarling = cedarling_with(PERMIT_ALL).await;

    for principal in [Some(alice()), None] {
        let request =
            BatchAuthorizeUnsignedRequest::new(principal, vec![item("r1"), item("r2"), item("r3")])
                .with_custom_policies(custom.clone());
        let response = cedarling
            .authorize_batch(request)
            .await
            .expect("batch should be processed");

        let reasons: Vec<BTreeSet<String>> = response
            .results
            .iter()
            .map(|result| reason(&result.as_ref().expect("item should be evaluated").response))
            .collect();
        assert_eq!(
            reasons,
            ["tenant/r1", "all", "tenant/r3"].map(|id| BTreeSet::from([id.to_string()])),
            "each item is decided by the store and the custom set together"
        );
    }
}

/// The store permits `CheckRoleFoodApprover` on `ApprovedDolphinFoods` and nothing else.
async fn multi_issuer_cedarling() -> Cedarling {
    let store = include_str!("../../../test_files/policy-store-multi-issuer-basic.yaml");
    get_cedarling_with_callback(PolicyStoreSource::Yaml(store.to_string()), collect_metrics).await
}

fn dolphin_tokens() -> Vec<TokenInput> {
    vec![TokenInput::new(
        "Dolphin::Userinfo_token".to_string(),
        generate_token_using_claims(json!({
            "iss": "https://idp.dolphin.sea",
            "sub": "dolphin_user_123",
            "jti": "dolphin_user_123",
            "client_id": "dolphin_client_123",
            "aud": "dolphin_audience",
            "exp": 2_000_000_000,
            "iat": 1_516_239_022,
            "role": ["admin", "user"],
        })),
    )]
}

fn food(id: &str) -> BatchItem {
    BatchItem {
        resource: create_test_principal("Acme::Resource", id, json!({"name": "food"}))
            .expect("resource should build"),
        action: r#"Acme::Action::"CheckRoleFoodApprover""#.to_string(),
        context: json!({}),
    }
}

#[tokio::test]
async fn multi_issuer_requests_use_custom_policies() {
    let cedarling = multi_issuer_cedarling().await;
    let tokens = dolphin_tokens();
    // Reverses the store's decision for both resources.
    let custom = tenant(
        r#"@id("allow") permit(principal, action, resource == Acme::Resource::"Other");
        @id("deny") forbid(principal, action, resource == Acme::Resource::"ApprovedDolphinFoods");"#,
    );

    for (id, allowed_by_store) in [("ApprovedDolphinFoods", true), ("Other", false)] {
        let BatchItem {
            resource, action, ..
        } = food(id);
        let request = AuthorizeMultiIssuerRequest::new(tokens.clone(), resource, action);
        let store_only = cedarling
            .authorize_multi_issuer(request.clone())
            .await
            .expect("request should be evaluated");
        let combined = cedarling
            .authorize_multi_issuer(request.with_custom_policies(custom.clone()))
            .await
            .expect("request should be evaluated");

        assert_eq!(
            store_only.decision, allowed_by_store,
            "the store decides {id} alone without custom policies"
        );
        assert_eq!(
            combined.decision, !allowed_by_store,
            "the custom set changes the decision for {id}"
        );
    }

    let batch = BatchAuthorizeMultiIssuerRequest::new(
        tokens,
        vec![food("ApprovedDolphinFoods"), food("Other")],
    )
    .with_custom_policies(custom);
    let response = cedarling
        .authorize_multi_issuer_batch(batch)
        .await
        .expect("batch should be processed");
    let reasons: Vec<BTreeSet<String>> = response
        .results
        .iter()
        .map(|result| reason(&result.as_ref().expect("item should be evaluated").response))
        .collect();
    assert_eq!(
        reasons,
        ["tenant/deny", "tenant/allow"].map(|id| BTreeSet::from([id.to_string()])),
        "the custom set decides both items"
    );
}

#[test]
fn json_form_of_a_request_leaves_the_handle_out() {
    let request = read(Some(alice())).with_custom_policies(tenant(PERMIT_ALL));
    let json = serde_json::to_value(&request).expect("request should serialize");
    assert_eq!(
        json.get("custom_policies"),
        None,
        "a compiled handle has no JSON form"
    );

    let parsed: RequestUnsigned =
        serde_json::from_value(json).expect("JSON without the field should parse");
    assert_eq!(
        parsed.custom_policies, None,
        "a request read from JSON carries no custom policies"
    );
}

/// Checks every decision logged since the last call, so none may be missing the field.
fn assert_logged(cedarling: &Cedarling, decisions: usize, expected: Option<&Value>, path: &str) {
    let logs = cedarling.pop_log_values();
    let logged: Vec<Option<&Value>> = logs
        .iter()
        .filter(|entry| entry["log_kind"] == "Decision")
        .map(|entry| entry.get("custom_policies"))
        .collect();
    assert_eq!(
        logged,
        vec![expected; decisions],
        "custom policies in the decision log of {path}"
    );
}

#[tokio::test]
async fn decision_log_names_the_custom_policies() {
    let custom = tenant(PERMIT_ALL);
    let logged = json!({
        "set_id": "tenant",
        "hash": custom_policies_hash(PERMIT_ALL).to_string(),
    });
    let unsigned = cedarling_with(PERMIT_ALL).await;
    let multi_issuer = multi_issuer_cedarling().await;

    for (custom, expected) in [(Some(custom), Some(&logged)), (None, None)] {
        let mut request = read(Some(alice()));
        request.custom_policies.clone_from(&custom);
        unsigned
            .authorize(request)
            .await
            .expect("request should be evaluated");
        assert_logged(&unsigned, 1, expected, "authorize");

        let item = || BatchItem {
            resource: entity("TestApp::Resource", "r1"),
            action: READ.to_string(),
            context: json!({}),
        };
        let mut batch = BatchAuthorizeUnsignedRequest::new(Some(alice()), vec![item(), item()]);
        batch.custom_policies.clone_from(&custom);
        unsigned
            .authorize_batch(batch)
            .await
            .expect("batch should be processed");
        assert_logged(&unsigned, 2, expected, "authorize_batch");

        let BatchItem {
            resource, action, ..
        } = food("Other");
        let mut request = AuthorizeMultiIssuerRequest::new(dolphin_tokens(), resource, action);
        request.custom_policies.clone_from(&custom);
        multi_issuer
            .authorize_multi_issuer(request)
            .await
            .expect("request should be evaluated");
        assert_logged(&multi_issuer, 1, expected, "authorize_multi_issuer");

        let mut batch = BatchAuthorizeMultiIssuerRequest::new(
            dolphin_tokens(),
            vec![food("Other"), food("ApprovedDolphinFoods")],
        );
        batch.custom_policies = custom;
        multi_issuer
            .authorize_multi_issuer_batch(batch)
            .await
            .expect("batch should be processed");
        assert_logged(&multi_issuer, 2, expected, "authorize_multi_issuer_batch");
    }
}

/// Compares the whole map, so an id of a custom policy would show up as an extra key.
fn assert_counted(cedarling: &Cedarling, allowed: HashMap<&str, i64>, path: &str) {
    let expected: HashMap<String, i64> = allowed
        .into_iter()
        .flat_map(|(key, count)| {
            [
                (key.to_string(), count),
                (format!("{key}.allow"), count),
                (format!("{key}.deny"), 0),
            ]
        })
        .collect();
    let metrics = cedarling.drain_metrics().expect("metrics are collected");
    assert_eq!(metrics.policy_stats, expected, "policy stats of {path}");
}

#[tokio::test]
async fn metrics_count_a_custom_set_under_one_key() {
    // Both policies decide each request, which still counts once for the set.
    let custom = tenant(
        r#"@id("a") permit(principal, action, resource);
        @id("b") permit(principal, action, resource);"#,
    );
    let item = || BatchItem {
        resource: entity("TestApp::Resource", "r1"),
        action: READ.to_string(),
        context: json!({}),
    };
    let unsigned = cedarling_with(PERMIT_ALL).await;
    unsigned
        .authorize(read(Some(alice())).with_custom_policies(custom.clone()))
        .await
        .expect("request should be evaluated");
    assert_counted(
        &unsigned,
        HashMap::from([("all", 1), ("tenant/*", 1)]),
        "authorize",
    );

    unsigned
        .authorize_batch(
            BatchAuthorizeUnsignedRequest::new(Some(alice()), vec![item(), item()])
                .with_custom_policies(custom.clone()),
        )
        .await
        .expect("batch should be processed");
    assert_counted(
        &unsigned,
        HashMap::from([("all", 2), ("tenant/*", 2)]),
        "authorize_batch",
    );

    // The store denies `Other`, so only the custom set decides.
    let multi_issuer = multi_issuer_cedarling().await;
    let BatchItem {
        resource, action, ..
    } = food("Other");
    multi_issuer
        .authorize_multi_issuer(
            AuthorizeMultiIssuerRequest::new(dolphin_tokens(), resource, action)
                .with_custom_policies(custom.clone()),
        )
        .await
        .expect("request should be evaluated");
    assert_counted(
        &multi_issuer,
        HashMap::from([("tenant/*", 1)]),
        "authorize_multi_issuer",
    );

    multi_issuer
        .authorize_multi_issuer_batch(
            BatchAuthorizeMultiIssuerRequest::new(
                dolphin_tokens(),
                vec![food("Other"), food("Other")],
            )
            .with_custom_policies(custom),
        )
        .await
        .expect("batch should be processed");
    assert_counted(
        &multi_issuer,
        HashMap::from([("tenant/*", 2)]),
        "authorize_multi_issuer_batch",
    );
}

/// A legacy store takes any id, so its ids can look like those of a custom set.
#[tokio::test]
async fn metrics_keep_store_ids_that_look_custom() {
    let store = r#"
cedar_version: v4.0.0
policy_stores:
  legacy:
    cedar_version: v4.0.0
    name: "Legacy"
    policies:
      tenant/stored:
        description: "permit all"
        policy_content:
          encoding: none
          content_type: cedar
          body: "permit(principal, action, resource);"
    schema:
      encoding: none
      content_type: cedar
      body: |-
        namespace TestApp {
          entity User;
          entity Resource;
          action "read" appliesTo { principal: [User], resource: [Resource], context: {} };
        }
"#;
    let cedarling =
        get_cedarling_with_callback(PolicyStoreSource::Yaml(store.to_string()), collect_metrics)
            .await;

    cedarling
        .authorize(read(Some(alice())).with_custom_policies(tenant(PERMIT_WRITE)))
        .await
        .expect("request should be evaluated");
    assert_counted(
        &cedarling,
        HashMap::from([("tenant/stored", 1)]),
        "a decision by the store alone",
    );

    cedarling
        .authorize(read(Some(alice())).with_custom_policies(tenant(PERMIT_ALL)))
        .await
        .expect("request should be evaluated");
    assert_counted(
        &cedarling,
        HashMap::from([("tenant/stored", 1), ("tenant/*", 1)]),
        "a decision by the store and the custom set",
    );
}
