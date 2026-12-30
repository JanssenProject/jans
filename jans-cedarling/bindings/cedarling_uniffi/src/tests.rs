// This software is available under the Apache-2.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2024, Gluu, Inc.

use crate::result::{BatchItemMultiIssuerOutcome, BatchItemUnsignedOutcome};
use crate::BatchItem;
use crate::Cedarling;
use crate::CedarlingError;
use crate::MetricsError;
use crate::TokenInput;
use crate::{CompileCustomPoliciesError, CustomPolicies};
use crate::{EntityData, JsonValue};
use serde_json::json;
use std::sync::Arc;
use test_utils::token_claims::generate_token_using_claims;

#[test]
fn test_authorize_unsigned_success() {
    //reading bootstra.json and instantiate cedarling
    let cedarling = Cedarling::load_from_file(String::from(
        "../../bindings/cedarling_uniffi/test_files/bootstrap.json",
    ))
    .expect("Error in initializing Cedarling");

    let resource = Arc::new(
        EntityData::from_json(
            r#"
        {
          "cedar_entity_mapping": {
            "entity_type": "Jans::Issue",
            "id": "some_id"
          },
          "app_id": "admin_ui_id",
          "name": "My App",
          "permission": "view_clients",
          "sub": "qzxn1Scrb9lWtGxVedMCky-Ql_ILspZaQA6fyuYktw0"
        }
        "#
            .to_string(),
        )
        .expect("EntityData should be correctly parsed"),
    );

    let principal = Some(Arc::new(
        EntityData::from_json(
            json!({
              "cedar_entity_mapping": {
                "entity_type": "Jans::TestPrincipal1",
                "id": "qzxn1Scrb9lWtGxVedMCky-Ql_ILspZaQA6fyuYktw0"
              },
              "is_ok": true
            })
            .to_string(),
        )
        .unwrap(),
    ));

    //execute authz
    let result = cedarling
        .authorize(
            principal,
            r#"Jans::Action::"UpdateTestPrincipal""#.to_string(),
            resource,
            JsonValue {
                value: "{}".to_string(),
            },
            None,
            None,
        )
        .expect("Should be executed successfully.");

    assert!(result.decision, "authz result should be ALLOW: {result:?}");
}

fn create_test_cedarling() -> Cedarling {
    Cedarling::load_from_file(String::from(
        "../../bindings/cedarling_uniffi/test_files/bootstrap.json",
    ))
    .expect("Error in initializing Cedarling")
}

#[test]
fn test_load_from_json_with_archive_bytes_rejects_invalid() {
    let config =
        std::fs::read_to_string("../../bindings/cedarling_uniffi/test_files/bootstrap.json")
            .expect("bootstrap.json should be readable");
    let result = Cedarling::load_from_json_with_archive_bytes(config, &[0x00, 0x01, 0x02, 0x03]);
    assert!(
        matches!(&result, Err(CedarlingError::InitializationFailed { .. })),
        "invalid archive bytes should yield InitializationFailed, is_ok={}",
        result.is_ok()
    );
}

#[test]
fn test_load_from_json_with_archive_bytes_ignores_policy_store_cjar_url() {
    let mut config: serde_json::Value = serde_json::from_str(
        &std::fs::read_to_string("../../bindings/cedarling_uniffi/test_files/bootstrap.json")
            .expect("bootstrap.json should be readable"),
    )
    .expect("bootstrap.json should be valid JSON");

    config["CEDARLING_POLICY_STORE_CJAR_URL"] =
        serde_json::Value::String("https://example.com/store.cjar".to_string());

    let archive_bytes = std::fs::read(
        "../../bindings/cedarling_uniffi/androidApp/app/src/main/assets/MyStore.cjar",
    )
    .expect("MyStore.cjar should be readable");

    let result = Cedarling::load_from_json_with_archive_bytes(config.to_string(), &archive_bytes);
    result.expect(
        "initialization should succeed using archive bytes, ignoring policy_store_cjar_url",
    );

    let invalid_result =
        Cedarling::load_from_json_with_archive_bytes(config.to_string(), &[0x00, 0x01, 0x02, 0x03]);
    match invalid_result {
        Err(CedarlingError::InitializationFailed { error_msg }) => {
            assert!(
                error_msg.contains("archive") || error_msg.contains("ZIP"),
                "expected archive error message, got: {error_msg}"
            );
            assert!(
                !error_msg.contains("Conflicting policy stores"),
                "error must not be ConflictingPolicyStores: {error_msg}"
            );
        },
        Ok(_) => panic!("invalid archive bytes should fail initialization"),
    }
}

#[test]
fn test_data_api_push_and_get() {
    let cedarling = create_test_cedarling();

    // Push data without TTL
    cedarling
        .push_data_ctx(
            "key1".to_string(),
            JsonValue {
                value: r#""value1""#.to_string(),
            },
            None,
        )
        .expect("push_data_ctx should succeed");

    let result = cedarling
        .get_data_ctx("key1".to_string())
        .expect("get_data_ctx should succeed");
    assert!(result.is_some(), "result should not be None");
    let value: String = serde_json::from_str(&result.unwrap().value)
        .expect("result should be deserializable to string");
    assert_eq!(value, "value1", "retrieved value should match pushed value");

    // Push data with TTL
    cedarling
        .push_data_ctx(
            "key2".to_string(),
            JsonValue {
                value: r#"{"nested": "data"}"#.to_string(),
            },
            Some(60),
        )
        .expect("push_data_ctx with TTL should succeed");

    let result2 = cedarling
        .get_data_ctx("key2".to_string())
        .expect("get_data_ctx should succeed");
    assert!(result2.is_some(), "result should not be None");
    let value2: serde_json::Value = serde_json::from_str(&result2.unwrap().value)
        .expect("result should be deserializable to JSON");
    assert_eq!(
        value2,
        serde_json::json!({"nested": "data"}),
        "retrieved nested object should match pushed value"
    );

    // Push array
    cedarling
        .push_data_ctx(
            "key3".to_string(),
            JsonValue {
                value: r"[1, 2, 3]".to_string(),
            },
            None,
        )
        .expect("push_data_ctx should succeed");

    let result3 = cedarling
        .get_data_ctx("key3".to_string())
        .expect("get_data_ctx should succeed");
    assert!(result3.is_some(), "result should not be None");
    let value3: Vec<i32> = serde_json::from_str(&result3.unwrap().value)
        .expect("result should be deserializable to array");
    assert_eq!(
        value3,
        vec![1, 2, 3],
        "retrieved array should match pushed value"
    );
}

#[test]
fn test_data_api_get_data_entry_ctx() {
    let cedarling = create_test_cedarling();

    cedarling
        .push_data_ctx(
            "test_key".to_string(),
            JsonValue {
                value: r#"{"foo": "bar"}"#.to_string(),
            },
            None,
        )
        .expect("push_data_ctx should succeed");

    let entry = cedarling
        .get_data_entry_ctx("test_key".to_string())
        .expect("get_data_entry_ctx should succeed");
    assert!(entry.is_some(), "entry should not be None");

    let entry = entry.unwrap();
    assert_eq!(entry.key, "test_key", "entry key should match");
    assert!(
        !entry.created_at.is_empty(),
        "created_at should not be empty"
    );
}

#[test]
fn test_data_api_remove_data_ctx() {
    let cedarling = create_test_cedarling();

    cedarling
        .push_data_ctx(
            "to_remove".to_string(),
            JsonValue {
                value: r#""data""#.to_string(),
            },
            None,
        )
        .expect("push_data_ctx should succeed");

    let result = cedarling
        .get_data_ctx("to_remove".to_string())
        .expect("get_data_ctx should succeed");
    assert!(result.is_some(), "data should exist before removal");

    let removed = cedarling
        .remove_data_ctx("to_remove".to_string())
        .expect("remove_data_ctx should succeed");
    assert!(
        removed,
        "remove_data_ctx should return true for existing key"
    );

    let result_after = cedarling
        .get_data_ctx("to_remove".to_string())
        .expect("get_data_ctx should succeed");
    assert!(result_after.is_none(), "data should be None after removal");

    // Try removing non-existent key
    let removed_nonexistent = cedarling
        .remove_data_ctx("non_existent".to_string())
        .expect("remove_data_ctx should succeed");
    assert!(
        !removed_nonexistent,
        "remove_data_ctx should return false for non-existent key"
    );
}

#[test]
fn test_data_api_clear_data_ctx() {
    let cedarling = create_test_cedarling();

    cedarling
        .push_data_ctx(
            "key1".to_string(),
            JsonValue {
                value: r#""value1""#.to_string(),
            },
            None,
        )
        .expect("push_data_ctx should succeed");
    cedarling
        .push_data_ctx(
            "key2".to_string(),
            JsonValue {
                value: r#""value2""#.to_string(),
            },
            None,
        )
        .expect("push_data_ctx should succeed");
    cedarling
        .push_data_ctx(
            "key3".to_string(),
            JsonValue {
                value: r#""value3""#.to_string(),
            },
            None,
        )
        .expect("push_data_ctx should succeed");

    assert!(
        cedarling
            .get_data_ctx("key1".to_string())
            .unwrap()
            .is_some(),
        "key1 should exist"
    );
    assert!(
        cedarling
            .get_data_ctx("key2".to_string())
            .unwrap()
            .is_some(),
        "key2 should exist"
    );
    assert!(
        cedarling
            .get_data_ctx("key3".to_string())
            .unwrap()
            .is_some(),
        "key3 should exist"
    );

    cedarling
        .clear_data_ctx()
        .expect("clear_data_ctx should succeed");

    assert!(
        cedarling
            .get_data_ctx("key1".to_string())
            .unwrap()
            .is_none(),
        "key1 should be None after clear"
    );
    assert!(
        cedarling
            .get_data_ctx("key2".to_string())
            .unwrap()
            .is_none(),
        "key2 should be None after clear"
    );
    assert!(
        cedarling
            .get_data_ctx("key3".to_string())
            .unwrap()
            .is_none(),
        "key3 should be None after clear"
    );
}

#[test]
fn test_data_api_list_data_ctx() {
    let cedarling = create_test_cedarling();

    cedarling
        .push_data_ctx(
            "key1".to_string(),
            JsonValue {
                value: r#""value1""#.to_string(),
            },
            None,
        )
        .expect("push_data_ctx should succeed");
    cedarling
        .push_data_ctx(
            "key2".to_string(),
            JsonValue {
                value: r#"{"nested": "data"}"#.to_string(),
            },
            None,
        )
        .expect("push_data_ctx should succeed");
    cedarling
        .push_data_ctx(
            "key3".to_string(),
            JsonValue {
                value: r"[1, 2, 3]".to_string(),
            },
            None,
        )
        .expect("push_data_ctx should succeed");

    let entries = cedarling
        .list_data_ctx()
        .expect("list_data_ctx should succeed");
    assert_eq!(entries.len(), 3, "should have 3 entries");

    let keys: Vec<String> = entries.iter().map(|e| e.key.clone()).collect();
    assert!(
        keys.contains(&"key1".to_string()),
        "entries should contain key1"
    );
    assert!(
        keys.contains(&"key2".to_string()),
        "entries should contain key2"
    );
    assert!(
        keys.contains(&"key3".to_string()),
        "entries should contain key3"
    );
}

#[test]
fn test_data_api_get_stats_ctx() {
    let cedarling = create_test_cedarling();

    let stats = cedarling
        .get_stats_ctx()
        .expect("get_stats_ctx should succeed");
    assert_eq!(stats.entry_count, 0, "initial entry count should be 0");

    cedarling
        .push_data_ctx(
            "key1".to_string(),
            JsonValue {
                value: r#""value1""#.to_string(),
            },
            None,
        )
        .expect("push_data_ctx should succeed");
    cedarling
        .push_data_ctx(
            "key2".to_string(),
            JsonValue {
                value: r#""value2""#.to_string(),
            },
            None,
        )
        .expect("push_data_ctx should succeed");

    let stats_after = cedarling
        .get_stats_ctx()
        .expect("get_stats_ctx should succeed");
    assert_eq!(
        stats_after.entry_count, 2,
        "entry count should be 2 after pushing data"
    );
}

#[test]
fn test_data_api_invalid_key() {
    let cedarling = create_test_cedarling();

    let result = cedarling.push_data_ctx(
        String::new(),
        JsonValue {
            value: r#""value""#.to_string(),
        },
        None,
    );
    result.expect_err("push_data_ctx with empty key should fail");
}

#[test]
fn test_trusted_issuer_loading_info_defaults() {
    let cedarling = create_test_cedarling();

    assert!(
        !cedarling.is_trusted_issuer_loaded_by_name("missing_issuer"),
        "unknown issuer id should not be loaded"
    );
    assert!(
        !cedarling.is_trusted_issuer_loaded_by_iss("https://missing.example.org"),
        "unknown issuer iss should not be loaded"
    );

    let total = cedarling.total_issuers();
    let loaded = cedarling.loaded_trusted_issuers_count();
    let loaded_ids = cedarling.loaded_trusted_issuer_ids();
    assert!(
        loaded <= total,
        "loaded count {loaded} should not exceed total {total}"
    );
    assert_eq!(
        i64::try_from(loaded_ids.len()).expect("loaded ids length fits in i64"),
        loaded,
        "loaded ids length should match loaded_trusted_issuers_count"
    );
    for id in &loaded_ids {
        assert!(
            cedarling.is_trusted_issuer_loaded_by_name(id),
            "loaded id {id:?} should satisfy is_trusted_issuer_loaded_by_name"
        );
    }
}

#[test]
fn test_policy_store_id_legacy() {
    let cedarling = create_test_cedarling();
    assert_eq!(
        cedarling.policy_store_id(),
        Some("a1bf93115de86de760ee0bea1d529b521489e5a11747".to_string()),
        "legacy store should report policy_stores map key"
    );
}

fn batch_resource(id: &str) -> Arc<EntityData> {
    Arc::new(
        EntityData::from_json(
            json!({
                "cedar_entity_mapping": { "entity_type": "Jans::Issue", "id": id },
                "app_id": "admin_ui_id",
                "name": "My App",
                "permission": "view_clients",
                "sub": "qzxn1Scrb9lWtGxVedMCky-Ql_ILspZaQA6fyuYktw0",
            })
            .to_string(),
        )
        .expect("resource EntityData should parse"),
    )
}

fn batch_principal(is_ok: bool) -> Arc<EntityData> {
    Arc::new(
        EntityData::from_json(
            json!({
                "cedar_entity_mapping": {
                    "entity_type": "Jans::TestPrincipal1",
                    "id": "qzxn1Scrb9lWtGxVedMCky-Ql_ILspZaQA6fyuYktw0",
                },
                "is_ok": is_ok,
            })
            .to_string(),
        )
        .expect("principal EntityData should parse"),
    )
}

fn batch_item(resource_id: &str) -> BatchItem {
    BatchItem {
        resource: batch_resource(resource_id),
        action: r#"Jans::Action::"UpdateTestPrincipal""#.to_string(),
        context: Some(JsonValue {
            value: "{}".to_string(),
        }),
    }
}

#[test]
fn test_authorize_unsigned_batch_ordered_mixed_decisions() {
    // Mixed items: [ok, bad-action-fail-closed-deny, ok]. Verifies that
    // results[i] carries the decision produced by items[i] rather than a
    // uniform pass/fail.
    let cedarling = create_test_cedarling();
    let ok_item = batch_item("ok-0");
    let bad_item = BatchItem {
        resource: batch_resource("bad-1"),
        action: "this is not a valid uid".to_string(),
        context: Some(JsonValue {
            value: "{}".to_string(),
        }),
    };
    let items = vec![ok_item, bad_item, batch_item("ok-2")];

    let response = cedarling
        .authorize_batch(Some(batch_principal(true)), items, None, None)
        .expect("batch call should succeed");

    assert_eq!(response.results.len(), 3, "N=3 items → N=3 results");
    match &response.results[0] {
        BatchItemUnsignedOutcome::Success { result } => {
            assert!(result.decision, "item 0 must allow");
        },
        other @ BatchItemUnsignedOutcome::Failed { .. } => {
            panic!("item 0 must be Success, got: {other:?}")
        },
    }
    match &response.results[1] {
        BatchItemUnsignedOutcome::Failed { error } => {
            assert_eq!(
                error.category, "action_parse",
                "error category must be action_parse for invalid action"
            );
            assert_eq!(
                error.item_index, 1,
                "error index must match malformed batch item position"
            );
        },
        other @ BatchItemUnsignedOutcome::Success { .. } => {
            panic!("item 1 must be Failed(action_parse), got: {other:?}")
        },
    }
    match &response.results[2] {
        BatchItemUnsignedOutcome::Success { result } => {
            assert!(result.decision, "item 2 must allow");
        },
        other @ BatchItemUnsignedOutcome::Failed { .. } => {
            panic!("item 2 must be Success, got: {other:?}")
        },
    }
    assert!(!response.batch_id.is_empty(), "batch_id must be populated");
}

#[test]
fn test_authorize_unsigned_batch_empty_items_rejected() {
    let cedarling = create_test_cedarling();

    let err = cedarling
        .authorize_batch(Some(batch_principal(true)), Vec::new(), None, None)
        .expect_err("empty items must be rejected");
    let msg = format!("{err:?}");
    assert!(
        msg.to_lowercase().contains("empty"),
        "error should mention empty items, got: {msg}"
    );
}

#[test]
fn test_authorize_unsigned_batch_context_defaults_when_none() {
    let cedarling = create_test_cedarling();
    let item = BatchItem {
        resource: batch_resource("no-ctx"),
        action: r#"Jans::Action::"UpdateTestPrincipal""#.to_string(),
        context: None,
    };

    let response = cedarling
        .authorize_batch(Some(batch_principal(true)), vec![item], None, None)
        .expect("batch call should succeed");

    assert_eq!(
        response.results.len(),
        1,
        "single-item batch must produce exactly one result"
    );
    match &response.results[0] {
        BatchItemUnsignedOutcome::Success { result } => assert!(
            result.decision,
            "None context defaults to {{}} and the is_ok=true principal must Allow"
        ),
        other @ BatchItemUnsignedOutcome::Failed { .. } => {
            panic!("must be Success, got: {other:?}")
        },
    }
}

// ── Multi-issuer batch tests ────────────────────────────────────────
//
// These tests exercise the UniFFI marshalling for the multi-issuer batch
// entry point: `Vec<TokenInput>` + `Vec<BatchItem>` in, `BatchAuthorizeMultiIssuerResponse`
// out. The actual authorization outcome (Allow/Deny) is exhaustively covered
// by the core lib tests; here we care that the boundary works and the batch_id +
// per-item results are populated with the correct arity.

fn multi_issuer_resource(id: &str) -> Arc<EntityData> {
    Arc::new(
        EntityData::from_json(
            json!({
                "cedar_entity_mapping": { "entity_type": "Jans::Issue", "id": id },
                "sub": "boG8dfc5MKTn37o7gsdCeyqL8LpWQtgoO41m1KZwdq0",
            })
            .to_string(),
        )
        .expect("resource EntityData should parse"),
    )
}

fn multi_issuer_access_token() -> TokenInput {
    let payload = generate_token_using_claims(json!({
        "sub": "boG8dfc5MKTn37o7gsdCeyqL8LpWQtgoO41m1KZwdq0",
        "iss": "https://account.gluu.org",
        "jti": "test-jti",
        "client_id": "test-client",
        "aud": "test-aud",
        "exp": 9_999_999_999_i64,
        "iat": 1_724_832_259,
    }));
    TokenInput {
        mapping: "Jans::Access_token".to_string(),
        payload,
    }
}

fn multi_issuer_item(id: &str) -> BatchItem {
    BatchItem {
        resource: multi_issuer_resource(id),
        action: r#"Jans::Action::"Update""#.to_string(),
        context: Some(JsonValue {
            value: "{}".to_string(),
        }),
    }
}

#[test]
fn test_authorize_multi_issuer_batch_ordered_results() {
    let cedarling = create_test_cedarling();
    let items = (0..3)
        .map(|i| multi_issuer_item(&format!("res-{i}")))
        .collect();

    let response = cedarling
        .authorize_multi_issuer_batch(vec![multi_issuer_access_token()], items, None, None)
        .expect("batch call should succeed at the UniFFI boundary");

    assert_eq!(
        response.results.len(),
        3,
        "N=3 items must yield 3 result rows in input order"
    );
    assert!(
        !response.batch_id.is_empty(),
        "batch_id must be populated (UUIDv7)"
    );
}

#[test]
fn test_authorize_multi_issuer_batch_empty_tokens_rejected() {
    let cedarling = create_test_cedarling();

    let err = cedarling
        .authorize_multi_issuer_batch(Vec::new(), vec![multi_issuer_item("x")], None, None)
        .expect_err("empty tokens must be rejected");
    let msg = format!("{err:?}");
    assert!(
        msg.to_lowercase().contains("empty"),
        "error should mention empty tokens, got: {msg}"
    );
}

#[test]
fn test_authorize_multi_issuer_batch_empty_items_rejected() {
    let cedarling = create_test_cedarling();

    let err = cedarling
        .authorize_multi_issuer_batch(vec![multi_issuer_access_token()], Vec::new(), None, None)
        .expect_err("empty items must be rejected");
    let msg = format!("{err:?}");
    assert!(
        msg.to_lowercase().contains("empty"),
        "error should mention empty items, got: {msg}"
    );
}

#[test]
fn test_authorize_multi_issuer_batch_context_none_defaults() {
    let cedarling = create_test_cedarling();
    let item = BatchItem {
        resource: multi_issuer_resource("no-ctx"),
        action: r#"Jans::Action::"Update""#.to_string(),
        context: None,
    };

    let response = cedarling
        .authorize_multi_issuer_batch(vec![multi_issuer_access_token()], vec![item], None, None)
        .expect("None context should default to {} and marshal cleanly");

    assert_eq!(
        response.results.len(),
        1,
        "single-item batch must produce exactly one result"
    );
    assert!(
        !response.batch_id.is_empty(),
        "batch_id must be populated (UUIDv7)"
    );
}

#[test]
fn test_authorize_multi_issuer_batch_bad_action_surfaces_error_at_that_item() {
    // Proves BatchItemMultiIssuerOutcome::Failed round-trips across the UniFFI
    // boundary — the Err variant survives with category/item_index intact.
    let cedarling = create_test_cedarling();
    let items = vec![
        multi_issuer_item("ok-0"),
        BatchItem {
            resource: multi_issuer_resource("bad-1"),
            action: "this is not a valid uid".to_string(),
            context: Some(JsonValue {
                value: "{}".to_string(),
            }),
        },
        multi_issuer_item("ok-2"),
    ];

    let response = cedarling
        .authorize_multi_issuer_batch(vec![multi_issuer_access_token()], items, None, None)
        .expect("batch call should succeed at the UniFFI boundary");

    assert_eq!(
        response.results.len(),
        3,
        "batch size should match the 3 request items"
    );
    match &response.results[1] {
        BatchItemMultiIssuerOutcome::Failed { error } => {
            assert_eq!(
                error.category, "action_parse",
                "expected action_parse category for malformed action"
            );
            assert_eq!(
                error.item_index, 1,
                "error item_index must match its position in the batch"
            );
        },
        other @ BatchItemMultiIssuerOutcome::Success { .. } => {
            panic!("item 1 must be Failed(action_parse), got: {other:?}")
        },
    }
    assert!(!response.batch_id.is_empty(), "batch_id must be populated");
}

/// Builds a bootstrap config string with `CEDARLING_METRICS_COLLECTION` set to
/// `value` (e.g. "enabled" / "disabled").
fn metrics_config(value: &str) -> String {
    let raw = std::fs::read_to_string("../../bindings/cedarling_uniffi/test_files/bootstrap.json")
        .expect("bootstrap.json should be readable");
    let mut config: serde_json::Value =
        serde_json::from_str(&raw).expect("bootstrap.json should be valid JSON");
    config["CEDARLING_METRICS_COLLECTION"] = json!(value);
    config.to_string()
}

#[test]
fn test_drain_metrics_disabled_returns_not_enabled() {
    let cedarling = Cedarling::load_from_json(metrics_config("disabled"))
        .expect("Cedarling should initialize with metrics disabled");

    let result = cedarling.drain_metrics();
    assert!(
        matches!(result, Err(MetricsError::NotEnabled)),
        "drain_metrics must fail with NotEnabled when metrics collection is disabled"
    );
}

#[test]
fn test_drain_metrics_local_mode_snapshot_and_reset() {
    let cedarling = Cedarling::load_from_json(metrics_config("enabled"))
        .expect("Cedarling should initialize with metrics enabled");

    let resource = Arc::new(
        EntityData::from_json(
            json!({
                "cedar_entity_mapping": {
                    "entity_type": "Jans::Issue",
                    "id": "some_id"
                },
                "app_id": "admin_ui_id",
                "name": "My App",
                "permission": "view_clients",
                "sub": "qzxn1Scrb9lWtGxVedMCky-Ql_ILspZaQA6fyuYktw0"
            })
            .to_string(),
        )
        .expect("EntityData should be correctly parsed"),
    );
    let principal = Some(Arc::new(
        EntityData::from_json(
            json!({
                "cedar_entity_mapping": {
                    "entity_type": "Jans::TestPrincipal1",
                    "id": "qzxn1Scrb9lWtGxVedMCky-Ql_ILspZaQA6fyuYktw0"
                },
                "is_ok": true
            })
            .to_string(),
        )
        .expect("EntityData should be correctly parsed"),
    ));

    let result = cedarling
        .authorize(
            principal,
            r#"Jans::Action::"UpdateTestPrincipal""#.to_string(),
            resource,
            JsonValue {
                value: "{}".to_string(),
            },
            None,
            None,
        )
        .expect("authz should be executed successfully");
    assert!(result.decision, "authz result should be ALLOW: {result:?}");

    let snapshot_after = cedarling
        .drain_metrics()
        .expect("drain_metrics should succeed after authorization");
    assert_eq!(
        snapshot_after.operational_stats.get("authz.requests_total"),
        Some(&1),
        "the authorized request must be counted in the drained interval, got: {:?}",
        snapshot_after.operational_stats
    );

    let snapshot_reset = cedarling
        .drain_metrics()
        .expect("drain_metrics should succeed on a fresh interval");
    assert_eq!(
        snapshot_reset.operational_stats.get("authz.requests_total"),
        Some(&0),
        "counters must reset to a fresh zeroed window after a snapshot, got: {:?}",
        snapshot_reset.operational_stats
    );
}

/// Bootstrap JSON for archive bytes with the signature check enforced.
fn enforce_signature_config(bundle_uri: Option<&str>) -> String {
    let mut config: serde_json::Value = serde_json::from_str(
        &std::fs::read_to_string("../../bindings/cedarling_uniffi/test_files/bootstrap.json")
            .expect("bootstrap.json should be readable"),
    )
    .expect("bootstrap.json should be valid JSON");
    config["CEDARLING_POLICY_STORE_SIGSTORE_MODE"] = json!("enforce");
    config["CEDARLING_POLICY_STORE_SIGSTORE_CERT_IDENTITY"] = json!("signer@example.com");
    config["CEDARLING_POLICY_STORE_SIGSTORE_CERT_OIDC_ISSUER"] =
        json!("https://accounts.google.com");
    if let Some(uri) = bundle_uri {
        config["CEDARLING_POLICY_STORE_SIGSTORE_BUNDLE_URI"] = json!(uri);
    }
    config.to_string()
}

fn my_store_cjar() -> Vec<u8> {
    std::fs::read("../../bindings/cedarling_uniffi/androidApp/app/src/main/assets/MyStore.cjar")
        .expect("MyStore.cjar should be readable")
}

#[test]
fn test_load_from_json_with_archive_bytes_enforce_requires_bundle_uri() {
    let result = Cedarling::load_from_json_with_archive_bytes(
        enforce_signature_config(None),
        &my_store_cjar(),
    );
    let Err(CedarlingError::InitializationFailed { error_msg }) = result else {
        panic!("enforce without a bundle URI must fail");
    };
    assert!(
        error_msg.contains("CEDARLING_POLICY_STORE_SIGSTORE_BUNDLE_URI"),
        "error must name the bundle URI property, got: {error_msg}"
    );
}

#[test]
fn test_load_from_json_with_archive_bytes_enforce_rejects_invalid_bundle_file() {
    let bundle = std::env::temp_dir().join(format!(
        "cedarling-uniffi-{}-bundle.sigstore.json",
        std::process::id()
    ));
    std::fs::write(&bundle, b"{}").expect("bundle file should be written");

    let result = Cedarling::load_from_json_with_archive_bytes(
        enforce_signature_config(Some(&bundle.to_string_lossy())),
        &my_store_cjar(),
    );
    let _ = std::fs::remove_file(&bundle);
    let Err(CedarlingError::InitializationFailed { error_msg }) = result else {
        panic!("an invalid bundle must not load");
    };
    assert!(
        error_msg.contains("policy store signature does not verify"),
        "a bundle that does not verify must be rejected, got: {error_msg}"
    );
}

/// The uniffi `DropReason` must carry exactly the fields of the core JSON
/// `reason` object, so every binding exposes the same shape.
#[test]
fn test_dropped_token_reason_matches_core_json() {
    let cases = [
        cedarling::DropReason::DuplicateToken,
        cedarling::DropReason::InvalidInput(cedarling::TokenInputError::EmptyPayload),
    ];
    for reason in cases {
        // Core omits `detail` for unit reasons; uniffi exposes it as `None`.
        let mut expected = serde_json::to_value(&reason).expect("core reason serializes");
        expected["detail"] = expected
            .get("detail")
            .cloned()
            .unwrap_or(serde_json::Value::Null);
        let dropped = crate::result::DroppedToken::from(cedarling::DroppedToken::new(
            "Jans::Access_Token",
            3,
            reason,
        ));
        assert_eq!(
            dropped.mapping, "Jans::Access_Token",
            "mapping is passed through"
        );
        assert_eq!(dropped.index, 3, "index is passed through");
        assert_eq!(
            serde_json::json!({
                "kind": dropped.reason.kind(),
                "detail": dropped.reason.detail(),
                "message": dropped.reason.message(),
            }),
            expected,
            "uniffi reason must match the core JSON reason"
        );
    }
}

fn empty_context() -> JsonValue {
    JsonValue {
        value: "{}".to_string(),
    }
}

fn unsigned_outcome_decision(outcome: &BatchItemUnsignedOutcome) -> Result<bool, String> {
    match outcome {
        BatchItemUnsignedOutcome::Success { result } => Ok(result.decision),
        BatchItemUnsignedOutcome::Failed { error } => Err(error.category.clone()),
    }
}

/// `authorize` is the primary name for authorization with caller-supplied entities.
#[test]
fn test_authorize_success() {
    let cedarling = create_test_cedarling();

    let result = cedarling
        .authorize(
            Some(batch_principal(true)),
            r#"Jans::Action::"UpdateTestPrincipal""#.to_string(),
            batch_resource("some_id"),
            empty_context(),
            None,
            None,
        )
        .expect("authorize should be executed successfully");

    assert!(result.decision, "authz result should be ALLOW: {result:?}");
}

/// The deprecated `authorize_unsigned` gives the same decision as `authorize`.
#[test]
fn test_deprecated_authorize_unsigned_matches_authorize() {
    let cedarling = create_test_cedarling();

    for is_ok in [true, false] {
        let old = cedarling
            .authorize_unsigned(
                Some(batch_principal(is_ok)),
                r#"Jans::Action::"UpdateTestPrincipal""#.to_string(),
                batch_resource("some_id"),
                empty_context(),
                None,
            )
            .expect("deprecated call should be executed successfully");
        let new = cedarling
            .authorize(
                Some(batch_principal(is_ok)),
                r#"Jans::Action::"UpdateTestPrincipal""#.to_string(),
                batch_resource("some_id"),
                empty_context(),
                None,
                None,
            )
            .expect("new call should be executed successfully");

        assert_eq!(
            old.decision, is_ok,
            "deprecated call should decide {is_ok} for is_ok={is_ok}"
        );
        assert_eq!(
            old.decision, new.decision,
            "deprecated and new calls should agree for is_ok={is_ok}"
        );
    }
}

/// `authorize_batch` keeps per-item outcomes in input order.
#[test]
fn test_authorize_batch_ordered_mixed_decisions() {
    let cedarling = create_test_cedarling();
    let bad_item = BatchItem {
        resource: batch_resource("bad-1"),
        action: "this is not a valid uid".to_string(),
        context: Some(empty_context()),
    };
    let items = vec![batch_item("ok-0"), bad_item, batch_item("ok-2")];

    let response = cedarling
        .authorize_batch(Some(batch_principal(true)), items, None, None)
        .expect("batch call should succeed");

    let outcomes: Vec<_> = response
        .results
        .iter()
        .map(unsigned_outcome_decision)
        .collect();
    assert_eq!(
        outcomes,
        vec![Ok(true), Err("action_parse".to_string()), Ok(true)],
        "items should allow, fail with action_parse, allow, in input order"
    );
}

/// The deprecated `authorize_unsigned_batch` gives the same per-item outcomes as
/// `authorize_batch`.
#[test]
fn test_deprecated_authorize_unsigned_batch_matches_authorize_batch() {
    let cedarling = create_test_cedarling();

    for is_ok in [true, false] {
        let items = || vec![batch_item("a"), batch_item("b")];
        let old = cedarling
            .authorize_unsigned_batch(Some(batch_principal(is_ok)), items(), None)
            .expect("deprecated batch should succeed");
        let new = cedarling
            .authorize_batch(Some(batch_principal(is_ok)), items(), None, None)
            .expect("new batch should succeed");

        let decisions = |results: &[BatchItemUnsignedOutcome]| {
            results
                .iter()
                .map(unsigned_outcome_decision)
                .collect::<Vec<_>>()
        };
        assert_eq!(
            decisions(&old.results),
            vec![Ok(is_ok), Ok(is_ok)],
            "deprecated batch should decide {is_ok} for every item"
        );
        assert_eq!(
            decisions(&old.results),
            decisions(&new.results),
            "deprecated and new batch calls should agree for is_ok={is_ok}"
        );
    }
}

const PERMIT_ALL: &str = r#"@id("allow") permit(principal, action, resource);"#;
const FORBID_ALL: &str = r#"@id("deny") forbid(principal, action, resource);"#;

fn compile_policies(policy_text: &str) -> Arc<CustomPolicies> {
    Arc::new(CustomPolicies::compile("tenant-1", policy_text).expect("policies should compile"))
}

fn cedarling_with_store(path: &str) -> Cedarling {
    let raw = std::fs::read_to_string("../../bindings/cedarling_uniffi/test_files/bootstrap.json")
        .expect("bootstrap.json should be readable");
    let mut config: serde_json::Value =
        serde_json::from_str(&raw).expect("bootstrap.json should be valid JSON");
    config["CEDARLING_POLICY_STORE_LOCAL_FN"] = json!(path);
    Cedarling::load_from_json(config.to_string()).expect("Cedarling should load")
}

/// The store permits the access token only when `is_ok`.
fn org_token(is_ok: bool) -> TokenInput {
    TokenInput {
        mapping: "Jans::Access_Token".to_string(),
        payload: generate_token_using_claims(json!({
            "iss": "https://test.jans.org",
            "jti": "test-jti",
            "org_id": if is_ok { "org-1" } else { "org-2" },
            "exp": 9_999_999_999_i64,
            "iat": 1_724_832_259,
        })),
    }
}

fn org_resource() -> Arc<EntityData> {
    let resource = json!({
        "cedar_entity_mapping": { "entity_type": "Jans::Issue", "id": "a" },
        "org_id": "org-1",
        "country": "US",
    });
    Arc::new(EntityData::from_json(resource.to_string()).expect("resource should parse"))
}

/// The decisions of `authorize`, `authorize_batch`, `authorize_multi_issuer` and
/// `authorize_multi_issuer_batch`, in this order.
fn decide(is_ok: bool, custom_policies: Option<&Arc<CustomPolicies>>) -> [bool; 4] {
    let unsigned = create_test_cedarling();
    // The store of the other tests has a schema that multi-issuer requests do not match.
    let multi = cedarling_with_store("../../test_files/policy-store-multi-issuer-test.yaml");
    let single = unsigned
        .authorize(
            Some(batch_principal(is_ok)),
            r#"Jans::Action::"UpdateTestPrincipal""#.to_string(),
            batch_resource("a"),
            empty_context(),
            None,
            custom_policies.cloned(),
        )
        .expect("authorize should succeed");
    let batch = unsigned
        .authorize_batch(
            Some(batch_principal(is_ok)),
            vec![batch_item("a")],
            None,
            custom_policies.cloned(),
        )
        .expect("batch should succeed");
    let multi_issuer = multi
        .authorize_multi_issuer(
            vec![org_token(is_ok)],
            r#"Jans::Action::"Update""#.to_string(),
            org_resource(),
            None,
            None,
            custom_policies.cloned(),
        )
        .expect("multi-issuer authorize should succeed");
    let multi_issuer_batch = multi
        .authorize_multi_issuer_batch(
            vec![org_token(is_ok)],
            vec![BatchItem {
                resource: org_resource(),
                action: r#"Jans::Action::"Update""#.to_string(),
                context: None,
            }],
            None,
            custom_policies.cloned(),
        )
        .expect("multi-issuer batch should succeed");

    [
        single.decision,
        match batch.results.as_slice() {
            [BatchItemUnsignedOutcome::Success { result }] => result.decision,
            other => panic!("the batch should have one evaluated item, got: {other:?}"),
        },
        multi_issuer.decision,
        match multi_issuer_batch.results.as_slice() {
            [BatchItemMultiIssuerOutcome::Success { result }] => result.decision,
            other => panic!("the batch should have one evaluated item, got: {other:?}"),
        },
    ]
}

#[test]
fn test_custom_policies_decide_on_every_authorize_method() {
    let permit = compile_policies(PERMIT_ALL);
    let forbid = compile_policies(FORBID_ALL);

    for is_ok in [true, false] {
        assert_eq!(
            decide(is_ok, None),
            [is_ok; 4],
            "the store alone should decide {is_ok}"
        );
    }
    assert_eq!(
        decide(false, Some(&permit)),
        [true; 4],
        "the custom permit should allow with every method"
    );
    assert_eq!(
        decide(true, Some(&forbid)),
        [false; 4],
        "the custom forbid should deny with every method"
    );
}

#[test]
fn test_store_forbid_wins_over_a_custom_permit() {
    let cedarling = cedarling_with_store("../../test_files/policy-store_forbid.yaml");
    let permit = compile_policies(PERMIT_ALL);

    for is_ok in [true, false] {
        let result = cedarling
            .authorize(
                Some(batch_principal(is_ok)),
                r#"Jans::Action::"UpdateForTestPrincipals""#.to_string(),
                org_resource(),
                empty_context(),
                None,
                Some(permit.clone()),
            )
            .expect("authorize should succeed");
        assert_eq!(
            result.decision, is_ok,
            "the store should forbid only when is_ok is false"
        );
    }
}

#[test]
fn test_custom_policies_compile_errors() {
    let compile_error = |set_id: &str, policy_text: &str| {
        CustomPolicies::compile(set_id, policy_text).expect_err("the policies should be rejected")
    };

    assert!(
        matches!(
            compile_error("bad id", PERMIT_ALL),
            CompileCustomPoliciesError::InvalidSetId { set_id } if set_id == "bad id"
        ),
        "the set id should be reported"
    );
    assert!(
        matches!(
            compile_error("t", "permit(;"),
            CompileCustomPoliciesError::Parse { error_msg }
                if error_msg.contains("unexpected token")
        ),
        "the message should say what is wrong with the text"
    );
    assert!(
        matches!(
            compile_error("t", "// nothing"),
            CompileCustomPoliciesError::NoPolicies
        ),
        "a text without policies should be rejected"
    );
    assert!(
        matches!(
            compile_error("t", r#"@id("x") permit(principal == ?principal, action, resource);"#),
            CompileCustomPoliciesError::TemplateNotSupported { id } if id == "x"
        ),
        "the template's id should be reported"
    );
    assert!(
        matches!(
            compile_error("t", r#"@id("a b") permit(principal, action, resource);"#),
            CompileCustomPoliciesError::InvalidPolicyId { id } if id == "a b"
        ),
        "the invalid policy id should be reported"
    );
    assert!(
        matches!(
            compile_error("t", &format!("{PERMIT_ALL}{PERMIT_ALL}")),
            CompileCustomPoliciesError::DuplicatePolicyId { id } if id == "allow"
        ),
        "the repeated policy id should be reported"
    );
}
