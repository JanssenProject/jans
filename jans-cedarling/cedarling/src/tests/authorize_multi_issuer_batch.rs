// This software is available under the Apache-2.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2024, Gluu, Inc.

use super::utils::cedarling_util::get_cedarling_with_callback;
use super::utils::*;
use crate::authz::BatchValidationError;
use crate::authz::request::{BatchAuthorizeMultiIssuerRequest, BatchItem, EntityData, TokenInput};
use crate::{
    AuthorizeMultiIssuerRequest, BatchAuthorizeResponse, BatchItemError, Cedarling, LogStorage,
    MultiIssuerAuthorizeResult,
};
use serde_json::json;

fn expect_ok(
    r: &Result<MultiIssuerAuthorizeResult, BatchItemError>,
    idx: usize,
) -> &MultiIssuerAuthorizeResult {
    r.as_ref()
        .unwrap_or_else(|e| panic!("item {idx} expected Ok, got Err: {e:?}"))
}

async fn get_cedarling_for_multi_issuer_tests() -> Cedarling {
    static POLICY_STORE_RAW_YAML: &str =
        include_str!("../../../test_files/policy-store-multi-issuer-basic.yaml");
    get_cedarling_with_callback(
        PolicyStoreSource::Yaml(POLICY_STORE_RAW_YAML.to_string()),
        |_config| {},
    )
    .await
}

fn dolphin_userinfo_token() -> TokenInput {
    let payload = generate_token_using_claims(json!({
        "iss": "https://idp.dolphin.sea",
        "sub": "dolphin_user_123",
        "jti": "dolphin_user_123",
        "client_id": "dolphin_client_123",
        "aud": "dolphin_audience",
        "exp": 2_000_000_000,
        "iat": 1_516_239_022,
        "role": ["admin", "user"],
    }));
    TokenInput::new("Dolphin::Userinfo_token".to_string(), payload)
}

fn approved_dolphin_foods_resource(id: &str) -> EntityData {
    EntityData::from_json(
        &json!({
            "cedar_entity_mapping": {
                "entity_type": "Acme::Resource",
                "id": id,
            },
            "name": "Approved Dolphin Foods",
        })
        .to_string(),
    )
    .expect("resource should build")
}

/// The policy in `policy-store-multi-issuer-basic.yaml` allows
/// `CheckRoleFoodApprover` only when `resource == Acme::Resource::"ApprovedDolphinFoods"`.
/// Use this helper for items that should evaluate to Allow.
fn allowing_item() -> BatchItem {
    BatchItem {
        resource: approved_dolphin_foods_resource("ApprovedDolphinFoods"),
        action: "Acme::Action::\"CheckRoleFoodApprover\"".to_string(),
        context: json!({}),
    }
}

/// A different resource id fails the policy's `resource == ApprovedDolphinFoods`
/// clause, so this item evaluates to Deny.
fn denying_item(id: &str) -> BatchItem {
    BatchItem {
        resource: approved_dolphin_foods_resource(id),
        action: "Acme::Action::\"CheckRoleFoodApprover\"".to_string(),
        context: json!({}),
    }
}

fn compatibility_tokens() -> Vec<TokenInput> {
    vec![
        dolphin_userinfo_token(),
        TokenInput::new("Nope::Token".to_string(), "malformed-token".to_string()),
    ]
}

fn single_token_request(id: &str) -> AuthorizeMultiIssuerRequest {
    let item = denying_item(id);
    AuthorizeMultiIssuerRequest::new_with_fields(
        compatibility_tokens(),
        item.resource,
        item.action,
        Some(item.context),
    )
}

fn assert_compatible_result(
    logs: &impl LogStorage,
    canonical: &MultiIssuerAuthorizeResult,
    legacy: &MultiIssuerAuthorizeResult,
) {
    let mut canonical_json = serde_json::to_value(canonical).expect("result should serialize");
    let mut legacy_json = serde_json::to_value(legacy).expect("legacy result should serialize");
    canonical_json
        .as_object_mut()
        .expect("result is an object")
        .remove("request_id");
    legacy_json
        .as_object_mut()
        .expect("result is an object")
        .remove("request_id");
    assert_eq!(
        canonical_json, legacy_json,
        "aliases must preserve the response except for generated IDs"
    );
    assert_ne!(
        canonical.request_id, legacy.request_id,
        "each call must generate its own request ID"
    );
    assert_eq!(
        canonical.dropped_tokens.len(),
        1,
        "the malformed token must remain in the drop report"
    );
    for result in [canonical, legacy] {
        assert!(
            !logs.get_logs_by_request_id(&result.request_id).is_empty(),
            "each alias must retain request-log correlation"
        );
    }
}

fn assert_compatible_batch(
    logs: &impl LogStorage,
    canonical: &BatchAuthorizeResponse<Result<MultiIssuerAuthorizeResult, BatchItemError>>,
    legacy: &BatchAuthorizeResponse<Result<MultiIssuerAuthorizeResult, BatchItemError>>,
) {
    assert_ne!(
        canonical.batch_id, legacy.batch_id,
        "each batch call must generate its own batch ID"
    );
    assert_eq!(canonical.results.len(), 2, "batch must return both items");
    assert_eq!(
        canonical.results.len(),
        legacy.results.len(),
        "aliases must preserve batch length"
    );
    for (i, (current, old)) in canonical.results.iter().zip(&legacy.results).enumerate() {
        let current = expect_ok(current, i);
        assert_eq!(
            current.decision,
            i == 0,
            "batch must preserve allow/deny order"
        );
        assert_compatible_result(logs, current, expect_ok(old, i));
    }
    for response in [canonical, legacy] {
        assert_eq!(
            logs.get_logs_by_request_id_and_tag(&response.batch_id.to_string(), "Decision")
                .len(),
            2,
            "each alias must retain batch-log correlation"
        );
    }
}

#[tokio::test]
#[allow(deprecated)] // Exercise the compatibility names until their removal.
async fn token_authorization_aliases_preserve_results_and_logs() {
    let cedarling = get_cedarling_for_multi_issuer_tests().await;
    for id in ["ApprovedDolphinFoods", "other-resource"] {
        let request = single_token_request(id);
        let canonical = cedarling
            .authorize_with_tokens(request.clone())
            .await
            .expect("canonical call should succeed");
        let legacy = cedarling
            .authorize_multi_issuer(request)
            .await
            .expect("legacy call should succeed");
        assert_eq!(
            canonical.decision,
            id == "ApprovedDolphinFoods",
            "decision must follow the policy"
        );
        assert_compatible_result(&cedarling, &canonical, &legacy);
    }
    let request = BatchAuthorizeMultiIssuerRequest::new(
        compatibility_tokens(),
        vec![allowing_item(), denying_item("other-resource")],
    );
    let canonical = cedarling
        .authorize_with_tokens_batch(request.clone())
        .await
        .expect("canonical batch should succeed");
    let legacy = cedarling
        .authorize_multi_issuer_batch(request)
        .await
        .expect("legacy batch should succeed");
    assert_compatible_batch(&cedarling, &canonical, &legacy);
}

#[tokio::test]
#[allow(deprecated)] // Exercise validation through the compatibility names.
async fn token_authorization_aliases_preserve_validation_errors() {
    let cedarling = get_cedarling_for_multi_issuer_tests().await;
    let mut request = single_token_request("ApprovedDolphinFoods");
    request.tokens.clear();
    for result in [
        cedarling.authorize_with_tokens(request.clone()).await,
        cedarling.authorize_multi_issuer(request).await,
    ] {
        let error = result.expect_err("empty tokens must fail for either name");
        assert!(
            matches!(
                error,
                crate::AuthorizeError::MultiIssuerValidation(
                    crate::authz::MultiIssuerValidationError::EmptyTokenArray
                )
            ),
            "both names must report EmptyTokenArray: {error:?}"
        );
    }
    let request = BatchAuthorizeMultiIssuerRequest::new(vec![], vec![allowing_item()]);
    for result in [
        cedarling.authorize_with_tokens_batch(request.clone()).await,
        cedarling.authorize_multi_issuer_batch(request).await,
    ] {
        let error = result.expect_err("empty batch tokens must fail for either name");
        assert!(
            matches!(
                error,
                crate::AuthorizeError::BatchValidation(BatchValidationError::EmptyTokens)
            ),
            "both names must report EmptyTokens: {error:?}"
        );
    }
}

#[cfg(feature = "blocking")]
#[test]
#[allow(deprecated)] // Exercise the blocking compatibility names until their removal.
fn blocking_token_authorization_aliases_preserve_results_and_logs() {
    let config = super::utils::cedarling_util::get_config(PolicyStoreSource::Yaml(
        include_str!("../../../test_files/policy-store-multi-issuer-basic.yaml").to_string(),
    ));
    let cedarling =
        crate::blocking::Cedarling::new(&config).expect("blocking client should initialize");
    for id in ["ApprovedDolphinFoods", "other-resource"] {
        let request = single_token_request(id);
        let canonical = cedarling
            .authorize_with_tokens(request.clone())
            .expect("canonical blocking call should succeed");
        let legacy = cedarling
            .authorize_multi_issuer(request)
            .expect("legacy blocking call should succeed");
        assert_eq!(
            canonical.decision,
            id == "ApprovedDolphinFoods",
            "blocking decision must follow the policy"
        );
        assert_compatible_result(&cedarling, &canonical, &legacy);
    }
    let request = BatchAuthorizeMultiIssuerRequest::new(
        compatibility_tokens(),
        vec![allowing_item(), denying_item("other-resource")],
    );
    let canonical = cedarling
        .authorize_with_tokens_batch(request.clone())
        .expect("canonical blocking batch should succeed");
    let legacy = cedarling
        .authorize_multi_issuer_batch(request)
        .expect("legacy blocking batch should succeed");
    assert_compatible_batch(&cedarling, &canonical, &legacy);
}

/// Happy path: N=1 batch behaves like a single-item call.
#[tokio::test]
async fn batch_multi_issuer_single_item_allow() {
    let cedarling = get_cedarling_for_multi_issuer_tests().await;

    let request = BatchAuthorizeMultiIssuerRequest::new(
        vec![dolphin_userinfo_token()],
        vec![allowing_item()],
    );

    let response = cedarling
        .authorize_with_tokens_batch(request)
        .await
        .expect("batch should be processed");

    assert_eq!(response.results.len(), 1);
    assert!(
        expect_ok(&response.results[0], 0).decision,
        "single item should allow via role mapping"
    );
    assert_ne!(response.batch_id.to_string(), "");
}

/// Ordering: alternating allow/deny items must map back to input positions.
#[tokio::test]
async fn batch_multi_issuer_alternating_decisions_preserve_order() {
    let cedarling = get_cedarling_for_multi_issuer_tests().await;

    let items: Vec<BatchItem> = (0..10)
        .map(|i| {
            if i % 2 == 0 {
                allowing_item()
            } else {
                denying_item(&format!("wrong-resource-{i}"))
            }
        })
        .collect();

    let request = BatchAuthorizeMultiIssuerRequest::new(vec![dolphin_userinfo_token()], items);
    let response = cedarling
        .authorize_with_tokens_batch(request)
        .await
        .expect("batch should be processed");

    assert_eq!(response.results.len(), 10);
    for (i, r) in response.results.iter().enumerate() {
        let expected_allow = i % 2 == 0;
        assert_eq!(
            expect_ok(r, i).decision,
            expected_allow,
            "item {i} decision must match its input position"
        );
    }
}

/// Happy path: N=25 identical allowing items — checks the batch loop scales
/// and preserves ordering without failing any item.
#[tokio::test]
async fn batch_multi_issuer_n25_all_allow() {
    let cedarling = get_cedarling_for_multi_issuer_tests().await;

    let items: Vec<BatchItem> = (0..25).map(|_| allowing_item()).collect();
    let request = BatchAuthorizeMultiIssuerRequest::new(vec![dolphin_userinfo_token()], items);

    let response = cedarling
        .authorize_with_tokens_batch(request)
        .await
        .expect("batch should be processed");

    assert_eq!(response.results.len(), 25);
    for (i, r) in response.results.iter().enumerate() {
        assert!(expect_ok(r, i).decision, "item {i} should allow");
    }
}

/// Empty tokens rejected at the batch level.
#[tokio::test]
async fn batch_multi_issuer_empty_tokens_rejected() {
    let cedarling = get_cedarling_for_multi_issuer_tests().await;

    let request = BatchAuthorizeMultiIssuerRequest::new(vec![], vec![allowing_item()]);

    let err = cedarling
        .authorize_with_tokens_batch(request)
        .await
        .expect_err("empty tokens should be rejected");

    assert!(
        matches!(
            err,
            crate::AuthorizeError::BatchValidation(BatchValidationError::EmptyTokens)
        ),
        "expected EmptyTokens, got: {err:?}"
    );
}

/// Empty items rejected at the batch level.
#[tokio::test]
async fn batch_multi_issuer_empty_items_rejected() {
    let cedarling = get_cedarling_for_multi_issuer_tests().await;

    let request = BatchAuthorizeMultiIssuerRequest::new(vec![dolphin_userinfo_token()], vec![]);

    let err = cedarling
        .authorize_with_tokens_batch(request)
        .await
        .expect_err("empty items should be rejected");

    assert!(
        matches!(
            err,
            crate::AuthorizeError::BatchValidation(BatchValidationError::EmptyItems)
        ),
        "expected EmptyItems, got: {err:?}"
    );
}

/// Non-object context on an item is rejected at validate-time.
#[tokio::test]
async fn batch_multi_issuer_non_object_context_rejected() {
    let cedarling = get_cedarling_for_multi_issuer_tests().await;

    let bad = BatchItem {
        resource: approved_dolphin_foods_resource("bad"),
        action: "Acme::Action::\"CheckRoleFoodApprover\"".to_string(),
        context: json!("string-not-object"),
    };

    let request = BatchAuthorizeMultiIssuerRequest::new(
        vec![dolphin_userinfo_token()],
        vec![allowing_item(), bad],
    );

    let err = cedarling
        .authorize_with_tokens_batch(request)
        .await
        .expect_err("non-object context should be rejected");

    assert!(
        matches!(
            err,
            crate::AuthorizeError::BatchValidation(BatchValidationError::InvalidItemContext {
                index: 1
            })
        ),
        "expected InvalidItemContext {{index: 1}}, got: {err:?}"
    );
}

/// A per-item malformed action UID surfaces as `Err(BatchItemError::ActionParse)`
/// at that position; adjacent items still evaluate cleanly.
#[tokio::test]
async fn batch_multi_issuer_bad_action_surfaces_error_only_at_that_item() {
    let cedarling = get_cedarling_for_multi_issuer_tests().await;

    let request = BatchAuthorizeMultiIssuerRequest::new(
        vec![dolphin_userinfo_token()],
        vec![
            allowing_item(),
            BatchItem {
                resource: approved_dolphin_foods_resource("bad"),
                action: "this is not a valid uid".to_string(),
                context: json!({}),
            },
            allowing_item(),
        ],
    );

    let response = cedarling
        .authorize_with_tokens_batch(request)
        .await
        .expect("batch succeeds even when one item has a bad action");

    assert_eq!(response.results.len(), 3);
    assert!(
        expect_ok(&response.results[0], 0).decision,
        "item 0 allowed"
    );
    match &response.results[1] {
        Err(BatchItemError::ActionParse { item_index, .. }) => {
            assert_eq!(*item_index, 1, "item_index in error must match position");
        },
        other => panic!("item 1 must surface ActionParse error, got: {other:?}"),
    }
    assert!(
        expect_ok(&response.results[2], 2).decision,
        "item 2 allowed"
    );
}

/// A token dropped during the shared setup must be reported identically on
/// every item's result, the drop list is per-item and repeats across the
/// batch (the drop happens once, before per-item evaluation).
#[tokio::test]
async fn batch_multi_issuer_dropped_token_repeats_on_every_item() {
    let cedarling = get_cedarling_for_multi_issuer_tests().await;

    let stray = TokenInput::new(
        "Nope::Token".to_string(),
        generate_token_using_claims(json!({
            "iss": "https://idp.dolphin.sea",
            "sub": "dolphin_user_123",
            "jti": "dolphin_stray_batch",
            "aud": "dolphin_audience",
            "exp": 2_000_000_000,
            "iat": 1_516_239_022,
        })),
    );

    let request = BatchAuthorizeMultiIssuerRequest::new(
        vec![dolphin_userinfo_token(), stray],
        vec![
            allowing_item(),
            denying_item("wrong-resource"),
            allowing_item(),
        ],
    );

    let response = cedarling
        .authorize_with_tokens_batch(request)
        .await
        .expect("batch should be processed");

    assert_eq!(response.results.len(), 3);
    let expected = vec![crate::DroppedToken::new(
        "Nope::Token",
        1,
        crate::DropReason::JwtValidationFailed,
    )];
    for (i, r) in response.results.iter().enumerate() {
        assert_eq!(
            expect_ok(r, i).dropped_tokens,
            expected,
            "item {i} must carry the same shared drop list"
        );
    }
}
