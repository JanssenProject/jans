// This software is available under the Apache-2.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2024, Gluu, Inc.

use super::utils::cedarling_util::get_cedarling_with_callback;
use super::utils::*;
use crate::Cedarling;
use crate::authz::request::{AuthorizeMultiIssuerRequest, EntityData, TokenInput};
use crate::log::test_support::PopLogValues;
use serde_json::json;

/// Helper function to create a Cedarling instance for multi-issuer tests
/// with the standard configuration that disables workload and user entity building
async fn get_cedarling_for_multi_issuer_tests() -> Cedarling {
    static POLICY_STORE_RAW_YAML: &str =
        include_str!("../../../test_files/policy-store-multi-issuer-basic.yaml");

    get_cedarling_with_callback(
        PolicyStoreSource::Yaml(POLICY_STORE_RAW_YAML.to_string()),
        |_config| {
            // for debugging purposes set log level to DEBUG and log to stdout
            // config.log_config.log_level = crate::LogLevel::DEBUG;
            // config.log_config.log_type =
            //     crate::LogTypeConfig::StdOut(crate::log::StdOutLoggerMode::Immediate);
        },
    )
    .await
}

/// Test single Dolphin user token authorization with `role_mapping` claim
#[tokio::test]
async fn test_single_dolphin_userinfo_token_role_mapping() {
    let cedarling = get_cedarling_for_multi_issuer_tests().await;

    // Create a dolphin_token for the user entity
    let dolphin_user_token = generate_token_using_claims(json!({
        "iss": "https://idp.dolphin.sea",
        "sub": "dolphin_user_123",
        "jti": "dolphin_user_123",
        "client_id": "dolphin_client_123",
        "aud": "dolphin_audience",
        "exp": 2_000_000_000,
        "iat": 1_516_239_022,
        "role": ["admin", "user"]
    }));

    let request = AuthorizeMultiIssuerRequest::new_with_fields(
        vec![TokenInput::new(
            "Dolphin::Userinfo_token".to_string(),
            dolphin_user_token,
        )],
        EntityData::from_json(
            &json!({
                "cedar_entity_mapping": {
                    "entity_type": "Acme::Resource",
                    "id": "ApprovedDolphinFoods"
                },
                "name": "Approved Dolphin Foods"
            })
            .to_string(),
        )
        .expect("Failed to create resource entity"),
        "Acme::Action::\"CheckRoleFoodApprover\"".to_string(),
        None,
    );

    let authz_result = cedarling
        .authorize_with_tokens(request)
        .await
        .expect("Dolphin Userinfo_token token authorization should succeed");

    assert!(
        authz_result.decision,
        "Authorization should be ALLOW for dolphin userinfo token, DENY means role mapping failed"
    );
}

/// Test single Dolphin access token authorization with location claim
#[tokio::test]
async fn test_single_dolphin_access_token_authorization() {
    let cedarling = get_cedarling_for_multi_issuer_tests().await;

    let dolphin_access_token = generate_token_using_claims(json!({
        "iss": "https://idp.dolphin.sea",
        "sub": "dolphin_user_123",
        "jti": "dolphin123",
        "client_id": "dolphin_client_123",
        "aud": "dolphin_audience",
        "location": ["miami", "orlando"],
        "scope": ["read", "write"],
        "exp": 2_000_000_000,
        "iat": 1_516_239_022
    }));

    // Create a dolphin_token for the user entity
    let dolphin_user_token = generate_token_using_claims(json!({
        "iss": "https://idp.dolphin.sea",
        "sub": "dolphin_user_123",
        "jti": "dolphin_user_123",
        "client_id": "dolphin_client_123",
        "aud": "dolphin_audience",
        "exp": 2_000_000_000,
        "iat": 1_516_239_022
    }));

    let request = AuthorizeMultiIssuerRequest::new_with_fields(
        vec![
            TokenInput::new("Dolphin::Access_Token".to_string(), dolphin_access_token),
            TokenInput::new("Dolphin::Dolphin_Token".to_string(), dolphin_user_token),
        ],
        EntityData::from_json(
            &json!({
                "cedar_entity_mapping": {
                    "entity_type": "Acme::Resource",
                    "id": "ApprovedDolphinFoods"
                },
                "name": "Approved Dolphin Foods"
            })
            .to_string(),
        )
        .expect("Failed to create resource entity"),
        "Acme::Action::\"GetFood\"".to_string(),
        None,
    );

    let authz_result = cedarling
        .authorize_with_tokens(request)
        .await
        .expect("Dolphin access token authorization should succeed");

    assert!(
        authz_result.decision,
        "Authorization should be ALLOW for dolphin access token"
    );
}

/// Test `authorize_multi_issuer` single Dolphin access token.
/// And use resource from default entities.
#[tokio::test]
async fn test_authorize_multi_issuer_single_token_with_default_resource() {
    let cedarling = get_cedarling_for_multi_issuer_tests().await;

    let dolphin_access_token = generate_token_using_claims(json!({
        "iss": "https://idp.dolphin.sea",
        "sub": "dolphin_user_123",
        "jti": "dolphin123",
        "client_id": "dolphin_client_123",
        "aud": "dolphin_audience",
        "location": ["miami", "orlando"],
        "scope": ["read", "write"],
        "exp": 2_000_000_000,
        "iat": 1_516_239_022
    }));

    // Create a dolphin_token for the user entity
    let dolphin_user_token = generate_token_using_claims(json!({
        "iss": "https://idp.dolphin.sea",
        "sub": "dolphin_user_123",
        "jti": "dolphin_user_123",
        "client_id": "dolphin_client_123",
        "aud": "dolphin_audience",
        "exp": 2_000_000_000,
        "iat": 1_516_239_022
    }));

    let request = AuthorizeMultiIssuerRequest::new_with_fields(
        vec![
            TokenInput::new("Dolphin::Access_Token".to_string(), dolphin_access_token),
            TokenInput::new("Dolphin::Dolphin_Token".to_string(), dolphin_user_token),
        ],
        EntityData::from_json(
            &json!({
                "cedar_entity_mapping": {
                    "entity_type": "Acme::Resource",
                    "id": "1694c954f8a3"
                },
            })
            .to_string(),
        )
        .expect("Failed to create resource entity"),
        "Acme::Action::\"GetFood\"".to_string(),
        None,
    );

    let authz_result = cedarling.authorize_with_tokens(request).await.expect(
        "Dolphin access token authorization should succeed, maybe default entity is not loaded",
    );

    assert!(
        authz_result.decision,
        "Authorization should be ALLOW for dolphin access token"
    );
}

/// Test single Acme access token authorization with scope claim
#[tokio::test]
async fn test_single_acme_access_token_authorization() {
    let cedarling = get_cedarling_for_multi_issuer_tests().await;

    let acme_access_token = generate_token_using_claims(json!({
        "iss": "https://idp.acme.com",
        "sub": "acme_user_456",
        "jti": "acme123",
        "client_id": "acme_client_456",
        "scope": ["read:wiki", "write:profile"],
        "aud": "my-client-id",
        "exp": 2_000_000_000,
        "iat": 1_516_239_022
    }));

    let request = AuthorizeMultiIssuerRequest::new_with_fields(
        vec![TokenInput::new(
            "Acme::Access_Token".to_string(),
            acme_access_token,
        )],
        EntityData::from_json(
            &json!({
                "cedar_entity_mapping": {
                    "entity_type": "Acme::Resource",
                    "id": "WikiPages"
                },
                "name": "Wiki Pages"
            })
            .to_string(),
        )
        .expect("Failed to create resource entity"),
        "Acme::Action::\"ReadProfile\"".to_string(),
        None,
    );

    let authz_result = cedarling
        .authorize_with_tokens(request)
        .await
        .expect("Acme access token authorization should succeed");

    assert!(
        authz_result.decision,
        "Authorization should be ALLOW for acme access token"
    );

    // No token was dropped, so the field is empty and absent from JSON.
    assert!(
        authz_result.dropped_tokens.is_empty(),
        "a fully-successful decision must report no dropped tokens"
    );
    let serialized = serde_json::to_value(&authz_result).expect("result serializes");
    assert!(
        serialized.get("dropped_tokens").is_none(),
        "dropped_tokens must be omitted from JSON when empty"
    );
}

/// Test single Dolphin custom token authorization with waiver claim
#[tokio::test]
async fn test_single_dolphin_custom_token_authorization() {
    let cedarling = get_cedarling_for_multi_issuer_tests().await;

    let dolphin_custom_token = generate_token_using_claims(json!({
        "iss": "https://idp.dolphin.sea",
        "sub": "dolphin_user_789",
        "jti": "dolphin_custom_789",
        "client_id": "dolphin_custom_client_789",
        "aud": "dolphin_custom_audience",
        "waiver": ["signed", "approved"],
        "exp": 2_000_000_000,
        "iat": 1_516_239_022
    }));

    let request = AuthorizeMultiIssuerRequest::new_with_fields(
        vec![TokenInput::new(
            "Dolphin::Dolphin_Token".to_string(),
            dolphin_custom_token,
        )],
        EntityData::from_json(
            &json!({
                "cedar_entity_mapping": {
                    "entity_type": "Acme::Resource",
                    "id": "MiamiAcquarium"
                },
                "name": "Miami Aquarium"
            })
            .to_string(),
        )
        .expect("Failed to create resource entity"),
        "Acme::Action::\"SwimWithOrca\"".to_string(),
        None,
    );

    let authz_result = cedarling
        .authorize_with_tokens(request)
        .await
        .expect("Dolphin custom token authorization should succeed");

    assert!(
        authz_result.decision,
        "Authorization should be ALLOW for dolphin custom token"
    );
}

/// An unknown mapping drops only that token, matching how every other invalid
/// token behaves; the rest of the request still decides.
#[tokio::test]
async fn test_unknown_mapping_is_dropped_without_failing_the_request() {
    let cedarling = get_cedarling_for_multi_issuer_tests().await;

    let dolphin_token = generate_token_using_claims(json!({
        "iss": "https://idp.dolphin.sea",
        "sub": "dolphin_user_789",
        "jti": "dolphin_custom_789",
        "client_id": "dolphin_custom_client_789",
        "aud": "dolphin_custom_audience",
        "waiver": ["signed", "approved"],
        "exp": 2_000_000_000,
        "iat": 1_516_239_022
    }));
    let stray_token = generate_token_using_claims(json!({
        "iss": "https://idp.dolphin.sea",
        "sub": "dolphin_user_789",
        "jti": "dolphin_stray_790",
        "client_id": "dolphin_custom_client_789",
        "aud": "dolphin_custom_audience",
        "exp": 2_000_000_000,
        "iat": 1_516_239_022
    }));

    let request = AuthorizeMultiIssuerRequest::new_with_fields(
        vec![
            TokenInput::new("Dolphin::Dolphin_Token".to_string(), dolphin_token),
            TokenInput::new("Nope::Token".to_string(), stray_token),
        ],
        EntityData::from_json(
            &json!({
                "cedar_entity_mapping": {
                    "entity_type": "Acme::Resource",
                    "id": "MiamiAcquarium"
                },
                "name": "Miami Aquarium"
            })
            .to_string(),
        )
        .expect("Failed to create resource entity"),
        "Acme::Action::\"SwimWithOrca\"".to_string(),
        None,
    );

    let authz_result = cedarling
        .authorize_with_tokens(request)
        .await
        .expect("an unknown mapping must not fail the whole request");

    assert!(
        authz_result.decision,
        "the valid token must still decide the request"
    );

    assert_eq!(
        authz_result.dropped_tokens,
        vec![crate::DroppedToken::new(
            "Nope::Token",
            1,
            crate::DropReason::JwtValidationFailed,
        )],
        "the unknown-mapping token must be surfaced in dropped_tokens"
    );

    // Metrics are disabled without Lock telemetry, so assert the reason via logs.
    let logs = cedarling.pop_log_values();
    let dropped_as_unknown_mapping = logs.iter().any(|log| {
        log.get("msg").and_then(|m| m.as_str()).is_some_and(|m| {
            m.contains("Nope::Token") && m.contains("no trusted issuer declares a token")
        })
    });
    assert!(
        dropped_as_unknown_mapping,
        "the dropped token must be reported as an unknown mapping"
    );

    // The decision log carries the same drop list for the audit trail, and the
    // reason message must stay claim-free.
    let decision_log = logs
        .iter()
        .find(|log| log.get("dropped_tokens").is_some())
        .expect("a decision-log entry must carry dropped_tokens");
    let dropped = decision_log
        .get("dropped_tokens")
        .and_then(|d| d.as_array())
        .expect("dropped_tokens must be an array");
    assert_eq!(dropped.len(), 1, "exactly one token was dropped");
    assert_eq!(
        dropped[0].get("reason").and_then(|r| r.get("kind")),
        Some(&json!("jwt_validation_failed")),
        "decision-log drop reason must use the stable kind slug"
    );
    assert_eq!(
        dropped[0].get("reason").and_then(|r| r.get("message")),
        Some(&json!("JWT validation failed")),
        "decision-log drop reason must carry the claim-free Display message"
    );
    assert!(
        !decision_log.to_string().contains("dolphin_stray_790"),
        "the drop record must not leak the token's jti claim"
    );

    let result_json = serde_json::to_value(&authz_result).expect("result serializes");
    assert_eq!(
        result_json["dropped_tokens"][0]["reason"]["message"],
        json!("JWT validation failed"),
        "the result JSON drop reason must carry the claim-free Display message"
    );
}

/// Test multiple tokens from different issuers authorization
#[tokio::test]
async fn test_multiple_tokens_from_different_issuers() {
    let cedarling = get_cedarling_for_multi_issuer_tests().await;

    let acme_multi_token = generate_token_using_claims(json!({
        "iss": "https://idp.acme.com",
        "sub": "acme_user_multi",
        "jti": "acme_multi_123",
        "client_id": "acme_multi_client_123",
        "aud": "acme_multi_audience",
        "scope": ["read:wiki", "write:profile"],
        "exp": 2_000_000_000,
        "iat": 1_516_239_022
    }));

    let dolphin_multi_token = generate_token_using_claims(json!({
        "iss": "https://idp.dolphin.sea",
        "sub": "dolphin_user_multi",
        "jti": "dolphin_multi_456",
        "client_id": "dolphin_multi_client_456",
        "aud": "dolphin_multi_audience",
        "location": ["miami"],
        "exp": 2_000_000_000,
        "iat": 1_516_239_022
    }));

    let request = AuthorizeMultiIssuerRequest::new_with_fields(
        vec![
            TokenInput::new("Acme::Access_Token".to_string(), acme_multi_token),
            TokenInput::new("Dolphin::Access_Token".to_string(), dolphin_multi_token),
        ],
        EntityData::from_json(
            &json!({
                "cedar_entity_mapping": {
                    "entity_type": "Acme::Resource",
                    "id": "WikiPages"
                },
                "name": "Wiki Pages"
            })
            .to_string(),
        )
        .expect("Failed to create resource entity"),
        "Acme::Action::\"ReadProfile\"".to_string(),
        None,
    );

    let authz_result = cedarling
        .authorize_with_tokens(request)
        .await
        .expect("Multi-token authorization should succeed");

    assert!(
        authz_result.decision,
        "Authorization should be ALLOW for multi-token request"
    );
}

/// Test OR logic - Only Acme token has the required scope
#[tokio::test]
async fn test_or_logic_acme_token_has_required_scope() {
    let cedarling = get_cedarling_for_multi_issuer_tests().await;
    let acme_token_with_scope = generate_token_using_claims(json!({
        "iss": "https://idp.acme.com",
        "sub": "acme_user_1",
        "jti": "acme_token_1",
        "client_id": "acme_client_1",
        "scope": ["write:documents", "read:profile"],
        "aud": "my-client-id",
        "exp": 2_000_000_000,
        "iat": 1_516_239_022
    }));

    let request = AuthorizeMultiIssuerRequest::new_with_fields(
        vec![TokenInput::new(
            "Acme::Access_Token".to_string(),
            acme_token_with_scope,
        )],
        EntityData::from_json(
            &json!({
                "cedar_entity_mapping": {
                    "entity_type": "Acme::Resource",
                    "id": "SharedDocs"
                },
                "name": "Shared Documents"
            })
            .to_string(),
        )
        .expect("Failed to create resource entity"),
        "Acme::Action::\"ManageDocuments\"".to_string(),
        None,
    );

    let result = cedarling
        .authorize_with_tokens(request)
        .await
        .expect("Authorization should succeed with Acme token having write:documents scope");

    assert!(
        result.decision,
        "Should be ALLOW when Acme token has required scope"
    );
}

/// Test OR logic - Only Dolphin token has the required scope
#[tokio::test]
async fn test_or_logic_dolphin_token_has_required_scope() {
    let cedarling = get_cedarling_for_multi_issuer_tests().await;
    let dolphin_token_with_scope = generate_token_using_claims(json!({
        "iss": "https://idp.dolphin.sea",
        "sub": "dolphin_user_2",
        "jti": "dolphin_token_2",
        "client_id": "dolphin_client_2",
        "scope": ["write:documents"],
        "aud": "dolphin-client",
        "exp": 2_000_000_000,
        "iat": 1_516_239_022
    }));

    let request = AuthorizeMultiIssuerRequest::new_with_fields(
        vec![TokenInput::new(
            "Dolphin::Access_Token".to_string(),
            dolphin_token_with_scope,
        )],
        EntityData::from_json(
            &json!({
                "cedar_entity_mapping": {
                    "entity_type": "Acme::Resource",
                    "id": "SharedDocs"
                },
                "name": "Shared Documents"
            })
            .to_string(),
        )
        .expect("Failed to create resource entity"),
        "Acme::Action::\"ManageDocuments\"".to_string(),
        None,
    );

    let result = cedarling
        .authorize_with_tokens(request)
        .await
        .expect("Authorization should succeed with Dolphin token having write:documents scope");
    assert!(
        result.decision,
        "Should be ALLOW when Dolphin token has required scope"
    );
}

/// Test OR logic - Both tokens have the required scope
#[tokio::test]
async fn test_or_logic_both_tokens_have_scope() {
    let cedarling = get_cedarling_for_multi_issuer_tests().await;
    let acme_token = generate_token_using_claims(json!({
        "iss": "https://idp.acme.com",
        "sub": "acme_user_3",
        "jti": "acme_token_3",
        "client_id": "acme_client_3",
        "scope": ["write:documents"],
        "aud": "my-client-id",
        "exp": 2_000_000_000,
        "iat": 1_516_239_022
    }));

    let dolphin_token = generate_token_using_claims(json!({
        "iss": "https://idp.dolphin.sea",
        "sub": "dolphin_user_3",
        "jti": "dolphin_token_3",
        "client_id": "dolphin_client_3",
        "scope": ["write:documents"],
        "aud": "dolphin-client",
        "exp": 2_000_000_000,
        "iat": 1_516_239_022
    }));

    let request = AuthorizeMultiIssuerRequest::new_with_fields(
        vec![
            TokenInput::new("Acme::Access_Token".to_string(), acme_token),
            TokenInput::new("Dolphin::Access_Token".to_string(), dolphin_token),
        ],
        EntityData::from_json(
            &json!({
                "cedar_entity_mapping": {
                    "entity_type": "Acme::Resource",
                    "id": "SharedDocs"
                },
                "name": "Shared Documents"
            })
            .to_string(),
        )
        .expect("Failed to create resource entity"),
        "Acme::Action::\"ManageDocuments\"".to_string(),
        None,
    );

    let result = cedarling
        .authorize_with_tokens(request)
        .await
        .expect("Authorization should succeed when both tokens have the scope");

    assert!(
        result.decision,
        "Should be ALLOW when both tokens have required scope"
    );
}

/// Test OR logic - Neither token has the required scope (should deny)
#[tokio::test]
async fn test_or_logic_neither_token_has_scope() {
    let cedarling = get_cedarling_for_multi_issuer_tests().await;
    let acme_token_no_scope = generate_token_using_claims(json!({
        "iss": "https://idp.acme.com",
        "sub": "acme_user_4",
        "jti": "acme_token_4",
        "client_id": "acme_client_4",
        "scope": ["read:profile"],  // Wrong scope
        "aud": "my-client-id",
        "exp": 2_000_000_000,
        "iat": 1_516_239_022
    }));

    let dolphin_token_no_scope = generate_token_using_claims(json!({
        "iss": "https://idp.dolphin.sea",
        "sub": "dolphin_user_4",
        "jti": "dolphin_token_4",
        "client_id": "dolphin_client_4",
        "scope": ["read:data"],  // Wrong scope
        "aud": "dolphin-client",
        "exp": 2_000_000_000,
        "iat": 1_516_239_022
    }));

    let request = AuthorizeMultiIssuerRequest::new_with_fields(
        vec![
            TokenInput::new("Acme::Access_Token".to_string(), acme_token_no_scope),
            TokenInput::new("Dolphin::Access_Token".to_string(), dolphin_token_no_scope),
        ],
        EntityData::from_json(
            &json!({
                "cedar_entity_mapping": {
                    "entity_type": "Acme::Resource",
                    "id": "SharedDocs"
                },
                "name": "Shared Documents"
            })
            .to_string(),
        )
        .expect("Failed to create resource entity"),
        "Acme::Action::\"ManageDocuments\"".to_string(),
        None,
    );

    let result = cedarling
        .authorize_with_tokens(request)
        .await
        .expect("Authorization should execute successfully");
    assert!(
        !result.decision,
        "Should be DENY when neither token has required scope"
    );
}

/// Test AND logic - Both tokens present with required attributes
#[tokio::test]
async fn test_and_logic_both_tokens_with_required_attributes() {
    let cedarling = get_cedarling_for_multi_issuer_tests().await;
    let acme_vote_token = generate_token_using_claims(json!({
        "iss": "https://idp.acme.com",
        "sub": "acme_user_5",
        "jti": "acme_token_5",
        "client_id": "acme_client_5",
        "scope": ["trade:vote"],  // Required scope
        "aud": "my-client-id",
        "exp": 2_000_000_000,
        "iat": 1_516_239_022
    }));

    let dolphin_member_token = generate_token_using_claims(json!({
        "iss": "https://idp.dolphin.sea",
        "sub": "dolphin_user_5",
        "jti": "dolphin_token_5",
        "client_id": "dolphin_client_5",
        "member_status": ["verified"],  // Required member status
        "aud": "dolphin-client",
        "exp": 2_000_000_000,
        "iat": 1_516_239_022
    }));

    let request = AuthorizeMultiIssuerRequest::new_with_fields(
        vec![
            TokenInput::new("Acme::Access_Token".to_string(), acme_vote_token),
            TokenInput::new("Dolphin::Access_Token".to_string(), dolphin_member_token),
        ],
        EntityData::from_json(
            &json!({
                "cedar_entity_mapping": {
                    "entity_type": "Acme::Resource",
                    "id": "TradeAssociationElection"
                },
                "name": "Trade Association Election"
            })
            .to_string(),
        )
        .expect("Failed to create resource entity"),
        "Acme::Action::\"SubmitVote\"".to_string(),
        None,
    );

    let result = cedarling
        .authorize_with_tokens(request)
        .await
        .expect("Authorization should succeed when both tokens have required attributes");
    assert!(
        result.decision,
        "Should be ALLOW when both required tokens are present with correct attributes"
    );
}

/// Test AND logic - Only one token present (should deny)
#[tokio::test]
async fn test_and_logic_only_one_token_present() {
    let cedarling = get_cedarling_for_multi_issuer_tests().await;
    let acme_vote_token_only = generate_token_using_claims(json!({
        "iss": "https://idp.acme.com",
        "sub": "acme_user_6",
        "jti": "acme_token_6",
        "client_id": "acme_client_6",
        "scope": ["trade:vote"],
        "aud": "my-client-id",
        "exp": 2_000_000_000,
        "iat": 1_516_239_022
    }));

    let request = AuthorizeMultiIssuerRequest::new_with_fields(
        vec![TokenInput::new(
            "Acme::Access_Token".to_string(),
            acme_vote_token_only,
        )],
        EntityData::from_json(
            &json!({
                "cedar_entity_mapping": {
                    "entity_type": "Acme::Resource",
                    "id": "TradeAssociationElection"
                },
                "name": "Trade Association Election"
            })
            .to_string(),
        )
        .expect("Failed to create resource entity"),
        "Acme::Action::\"SubmitVote\"".to_string(),
        None,
    );

    let result = cedarling
        .authorize_with_tokens(request)
        .await
        .expect("Authorization should execute successfully");
    assert!(
        !result.decision,
        "Should be DENY when only one of two required tokens is present"
    );
}

/// Test AND logic - Both tokens present but missing required attributes (should deny)
#[tokio::test]
async fn test_and_logic_both_tokens_missing_required_attributes() {
    let cedarling = get_cedarling_for_multi_issuer_tests().await;
    let acme_wrong_scope = generate_token_using_claims(json!({
        "iss": "https://idp.acme.com",
        "sub": "acme_user_7",
        "jti": "acme_token_7",
        "client_id": "acme_client_7",
        "scope": ["read:profile"],  // Wrong scope
        "aud": "my-client-id",
        "exp": 2_000_000_000,
        "iat": 1_516_239_022
    }));

    let dolphin_wrong_status = generate_token_using_claims(json!({
        "iss": "https://idp.dolphin.sea",
        "sub": "dolphin_user_7",
        "jti": "dolphin_token_7",
        "client_id": "dolphin_client_7",
        "member_status": ["pending"],  // Wrong status
        "aud": "dolphin-client",
        "exp": 2_000_000_000,
        "iat": 1_516_239_022
    }));

    let request = AuthorizeMultiIssuerRequest::new_with_fields(
        vec![
            TokenInput::new("Acme::Access_Token".to_string(), acme_wrong_scope),
            TokenInput::new("Dolphin::Access_Token".to_string(), dolphin_wrong_status),
        ],
        EntityData::from_json(
            &json!({
                "cedar_entity_mapping": {
                    "entity_type": "Acme::Resource",
                    "id": "TradeAssociationElection"
                },
                "name": "Trade Association Election"
            })
            .to_string(),
        )
        .expect("Failed to create resource entity"),
        "Acme::Action::\"SubmitVote\"".to_string(),
        None,
    );

    let result = cedarling
        .authorize_with_tokens(request)
        .await
        .expect("Authorization should execute successfully");
    assert!(
        !result.decision,
        "Should be DENY when tokens don't have required attributes"
    );
}

/// Test custom `DolphinToken` with waiver claim
#[tokio::test]
async fn test_custom_dolphin_token_with_waiver() {
    let cedarling = get_cedarling_for_multi_issuer_tests().await;
    let dolphin_custom_token = generate_token_using_claims(json!({
        "iss": "https://idp.dolphin.sea",
        "sub": "dolphin_user_1",
        "jti": "dolphin_custom_1",
        "client_id": "dolphin_client_1",
        "aud": "dolphin-audience",
        "waiver": ["signed", "approved", "notarized"],
        "exp": 2_000_000_000,
        "iat": 1_516_239_022
    }));

    let request = AuthorizeMultiIssuerRequest::new_with_fields(
        vec![TokenInput::new(
            "Dolphin::Dolphin_Token".to_string(),
            dolphin_custom_token,
        )],
        EntityData::from_json(
            &json!({
                "cedar_entity_mapping": {
                    "entity_type": "Acme::Resource",
                    "id": "MiamiAcquarium"
                },
                "name": "Miami Aquarium"
            })
            .to_string(),
        )
        .expect("Failed to create resource entity"),
        "Acme::Action::\"SwimWithOrca\"".to_string(),
        None,
    );

    let result = cedarling
        .authorize_with_tokens(request)
        .await
        .expect("Authorization should succeed with custom DolphinToken");

    assert!(
        result.decision,
        "Should be ALLOW when custom token has required waiver claim"
    );
}

/// Test custom token without required claim (should deny)
#[tokio::test]
async fn test_custom_token_without_required_claim() {
    let cedarling = get_cedarling_for_multi_issuer_tests().await;
    let dolphin_token_no_waiver = generate_token_using_claims(json!({
        "iss": "https://idp.dolphin.sea",
        "sub": "dolphin_user_2",
        "jti": "dolphin_custom_2",
        "client_id": "dolphin_client_2",
        "aud": "dolphin-audience",
        "waiver": ["unsigned"],  // Wrong waiver status
        "exp": 2_000_000_000,
        "iat": 1_516_239_022
    }));

    let request = AuthorizeMultiIssuerRequest::new_with_fields(
        vec![TokenInput::new(
            "Dolphin::Dolphin_Token".to_string(),
            dolphin_token_no_waiver,
        )],
        EntityData::from_json(
            &json!({
                "cedar_entity_mapping": {
                    "entity_type": "Acme::Resource",
                    "id": "MiamiAcquarium"
                },
                "name": "Miami Aquarium"
            })
            .to_string(),
        )
        .expect("Failed to create resource entity"),
        "Acme::Action::\"SwimWithOrca\"".to_string(),
        None,
    );

    let result = cedarling
        .authorize_with_tokens(request)
        .await
        .expect("Authorization should execute successfully");

    assert!(
        !result.decision,
        "Should be DENY when custom token doesn't have correct waiver"
    );
}

/// Test multiple custom token types together
#[tokio::test]
async fn test_multiple_custom_token_types_together() {
    let cedarling = get_cedarling_for_multi_issuer_tests().await;
    let acme_access_token = generate_token_using_claims(json!({
        "iss": "https://idp.acme.com",
        "sub": "acme_user_3",
        "jti": "acme_token_3",
        "client_id": "acme_client_3",
        "scope": ["read:wiki"],
        "aud": "my-client-id",
        "exp": 2_000_000_000,
        "iat": 1_516_239_022
    }));

    let dolphin_custom = generate_token_using_claims(json!({
        "iss": "https://idp.dolphin.sea",
        "sub": "dolphin_user_3",
        "jti": "dolphin_custom_3",
        "client_id": "dolphin_client_3",
        "aud": "dolphin-audience",
        "waiver": ["signed"],
        "exp": 2_000_000_000,
        "iat": 1_516_239_022
    }));

    let request = AuthorizeMultiIssuerRequest::new_with_fields(
        vec![
            TokenInput::new("Acme::Access_Token".to_string(), acme_access_token),
            TokenInput::new("Dolphin::Dolphin_Token".to_string(), dolphin_custom),
        ],
        EntityData::from_json(
            &json!({
                "cedar_entity_mapping": {
                    "entity_type": "Acme::Resource",
                    "id": "MiamiAcquarium"
                },
                "name": "Miami Aquarium"
            })
            .to_string(),
        )
        .expect("Failed to create resource entity"),
        "Acme::Action::\"SwimWithOrca\"".to_string(),
        None,
    );

    let result = cedarling
        .authorize_with_tokens(request)
        .await
        .expect("Authorization should succeed with multiple custom and standard tokens");
    assert!(
        result.decision,
        "Should be ALLOW when custom DolphinToken has required waiver"
    );
}

/// Test custom token type with complex nested claims
#[tokio::test]
async fn test_custom_token_with_complex_nested_claims() {
    let cedarling = get_cedarling_for_multi_issuer_tests().await;
    let custom_token_complex = generate_token_using_claims(json!({
        "iss": "https://idp.dolphin.sea",
        "sub": "dolphin_user_4",
        "jti": "dolphin_custom_4",
        "client_id": "dolphin_client_4",
        "aud": "dolphin-audience",
        "waiver": ["signed", "approved"],
        "training_certificates": ["marine_biology", "safety", "first_aid"],
        "clearance_level": ["3"],
        "experience_years": ["5"],
        "exp": 2_000_000_000,
        "iat": 1_516_239_022
    }));

    let request = AuthorizeMultiIssuerRequest::new_with_fields(
        vec![TokenInput::new(
            "Dolphin::Dolphin_Token".to_string(),
            custom_token_complex,
        )],
        EntityData::from_json(
            &json!({
                "cedar_entity_mapping": {
                    "entity_type": "Acme::Resource",
                    "id": "MiamiAcquarium"
                },
                "name": "Miami Aquarium"
            })
            .to_string(),
        )
        .expect("Failed to create resource entity"),
        "Acme::Action::\"SwimWithOrca\"".to_string(),
        None,
    );

    let result = cedarling.authorize_with_tokens(request).await.expect(
        "Authorization should succeed with complex custom token containing multiple claims",
    );
    assert!(
        result.decision,
        "Should be ALLOW - policy only checks waiver claim, other claims are preserved as tags"
    );
}

/// Test mix of standard and custom tokens from multiple issuers
/// Demonstrates that custom token types work alongside standard token types
#[tokio::test]
async fn test_mix_of_standard_and_custom_tokens() {
    let cedarling = get_cedarling_for_multi_issuer_tests().await;
    let acme_standard = generate_token_using_claims(json!({
        "iss": "https://idp.acme.com",
        "sub": "acme_user_5",
        "jti": "acme_token_5",
        "client_id": "acme_client_5",
        "scope": ["write:documents"],
        "aud": "my-client-id",
        "exp": 2_000_000_000,
        "iat": 1_516_239_022
    }));

    let dolphin_custom = generate_token_using_claims(json!({
        "iss": "https://idp.dolphin.sea",
        "sub": "dolphin_user_5",
        "jti": "dolphin_custom_5",
        "client_id": "dolphin_client_5",
        "aud": "dolphin-audience",
        "waiver": ["signed"],
        "marine_certification": ["advanced"],
        "insurance_verified": ["yes"],
        "exp": 2_000_000_000,
        "iat": 1_516_239_022
    }));

    // Test with ManageDocuments action which accepts tokens from either issuer
    let request = AuthorizeMultiIssuerRequest::new_with_fields(
        vec![
            TokenInput::new("Acme::Access_Token".to_string(), acme_standard),
            TokenInput::new("Dolphin::Dolphin_Token".to_string(), dolphin_custom),
        ],
        EntityData::from_json(
            &json!({
                "cedar_entity_mapping": {
                    "entity_type": "Acme::Resource",
                    "id": "SharedDocs"
                },
                "name": "Shared Documents"
            })
            .to_string(),
        )
        .expect("Failed to create resource entity"),
        "Acme::Action::\"ManageDocuments\"".to_string(),
        None,
    );

    let result = cedarling
        .authorize_with_tokens(request)
        .await
        .expect("Authorization should succeed with mix of standard and custom token types");

    assert!(
        result.decision,
        "Should be ALLOW - Acme token has write:documents scope"
    );
}

/// Test validation - Empty token array should fail
#[tokio::test]
async fn test_validation_empty_token_array() {
    let cedarling = get_cedarling_for_multi_issuer_tests().await;
    let request = AuthorizeMultiIssuerRequest::new_with_fields(
        vec![], // Empty tokens array
        EntityData::from_json(
            &json!({
                "cedar_entity_mapping": {
                    "entity_type": "Acme::Resource",
                    "id": "SharedDocs"
                },
                "name": "Shared Documents"
            })
            .to_string(),
        )
        .expect("Failed to create resource entity"),
        "Acme::Action::\"ManageDocuments\"".to_string(),
        None,
    );

    let error = cedarling
        .authorize_with_tokens(request)
        .await
        .expect_err("empty token array must be rejected");
    assert!(
        matches!(
            error,
            crate::AuthorizeError::MultiIssuerValidation(
                crate::authz::MultiIssuerValidationError::EmptyTokenArray
            )
        ),
        "empty token array must report EmptyTokenArray, got: {error:?}"
    );
}

/// Test validation - Non-deterministic tokens (multiple tokens of same type from same issuer)
/// The system uses graceful validation: first token is kept, duplicates are logged and skipped
#[tokio::test]
async fn test_validation_non_deterministic_tokens() {
    let cedarling = get_cedarling_for_multi_issuer_tests().await;
    let acme_token_1 = generate_token_using_claims(json!({
        "iss": "https://idp.acme.com",
        "sub": "acme_user_1",
        "jti": "acme_token_1",
        "client_id": "acme_client_1",
        "scope": ["write:documents"],
        "aud": "my-client-id",
        "exp": 2_000_000_000,
        "iat": 1_516_239_022
    }));

    let acme_token_2 = generate_token_using_claims(json!({
        "iss": "https://idp.acme.com",
        "sub": "acme_user_2",
        "jti": "acme_token_2",
        "client_id": "acme_client_2",
        "scope": ["read:profile"],
        "aud": "my-client-id",
        "exp": 2_000_000_000,
        "iat": 1_516_239_022
    }));

    let request = AuthorizeMultiIssuerRequest::new_with_fields(
        vec![
            TokenInput::new("Acme::Access_Token".to_string(), acme_token_1),
            TokenInput::new("Acme::Access_Token".to_string(), acme_token_2), // Same type from same issuer
        ],
        EntityData::from_json(
            &json!({
                "cedar_entity_mapping": {
                    "entity_type": "Acme::Resource",
                    "id": "SharedDocs"
                },
                "name": "Shared Documents"
            })
            .to_string(),
        )
        .expect("Failed to create resource entity"),
        "Acme::Action::\"ManageDocuments\"".to_string(),
        None,
    );

    let result = cedarling
        .authorize_with_tokens(request)
        .await
        .expect("Should handle non-deterministic tokens gracefully (keep first, skip duplicates)");

    assert!(
        result.decision,
        "Should be ALLOW - first Acme token has write:documents scope"
    );

    assert_eq!(
        result.dropped_tokens,
        vec![crate::DroppedToken::new(
            "Acme::Access_Token",
            1,
            crate::DropReason::DuplicateToken,
        )],
        "the duplicate token must be reported as DuplicateToken at index 1"
    );

    let logs = cedarling.pop_log_values();
    let decision_log = logs
        .iter()
        .find(|log| log.get("dropped_tokens").is_some())
        .expect("a decision-log entry must carry dropped_tokens");
    assert_eq!(
        decision_log.get("tokens"),
        Some(&json!({ "Acme::Access_Token": { "jti": "acme_token_1" } })),
        "only the first token must be logged as used; the duplicate must not appear"
    );
}

/// Test validation - Valid multiple tokens with same type from different issuers
#[tokio::test]
async fn test_validation_same_type_different_issuers() {
    let cedarling = get_cedarling_for_multi_issuer_tests().await;
    let acme_access = generate_token_using_claims(json!({
        "iss": "https://idp.acme.com",
        "sub": "acme_user_3",
        "jti": "acme_token_3",
        "client_id": "acme_client_3",
        "scope": ["write:documents"],
        "aud": "my-client-id",
        "exp": 2_000_000_000,
        "iat": 1_516_239_022
    }));

    let dolphin_access = generate_token_using_claims(json!({
        "iss": "https://idp.dolphin.sea",
        "sub": "dolphin_user_3",
        "jti": "dolphin_token_3",
        "client_id": "dolphin_client_3",
        "scope": ["write:documents"],
        "aud": "dolphin-client",
        "exp": 2_000_000_000,
        "iat": 1_516_239_022
    }));

    let request = AuthorizeMultiIssuerRequest::new_with_fields(
        vec![
            TokenInput::new("Acme::Access_Token".to_string(), acme_access),
            TokenInput::new("Dolphin::Access_Token".to_string(), dolphin_access), // Same type, different issuer - OK
        ],
        EntityData::from_json(
            &json!({
                "cedar_entity_mapping": {
                    "entity_type": "Acme::Resource",
                    "id": "SharedDocs"
                },
                "name": "Shared Documents"
            })
            .to_string(),
        )
        .expect("Failed to create resource entity"),
        "Acme::Action::\"ManageDocuments\"".to_string(),
        None,
    );

    let result = cedarling
        .authorize_with_tokens(request)
        .await
        .expect("Should accept same token type from different issuers");

    assert!(
        result.decision,
        "Should be ALLOW when either issuer's token has required scope"
    );
}

/// Test validation - Different custom token types from same issuer
#[tokio::test]
async fn test_validation_different_types_same_issuer() {
    let cedarling = get_cedarling_for_multi_issuer_tests().await;
    let dolphin_access_token = generate_token_using_claims(json!({
        "iss": "https://idp.dolphin.sea",
        "sub": "dolphin_user_4",
        "jti": "dolphin_access_4",
        "client_id": "dolphin_client_4",
        "scope": ["write:documents"],
        "aud": "dolphin-client",
        "exp": 2_000_000_000,
        "iat": 1_516_239_022
    }));

    let dolphin_custom_token = generate_token_using_claims(json!({
        "iss": "https://idp.dolphin.sea",
        "sub": "dolphin_user_4",
        "jti": "dolphin_custom_4",
        "client_id": "dolphin_client_4",
        "aud": "dolphin-client",
        "waiver": ["signed"],
        "exp": 2_000_000_000,
        "iat": 1_516_239_022
    }));

    let request = AuthorizeMultiIssuerRequest::new_with_fields(
        vec![
            TokenInput::new("Dolphin::Access_Token".to_string(), dolphin_access_token),
            TokenInput::new("Dolphin::Dolphin_Token".to_string(), dolphin_custom_token), // Different type, same issuer - OK
        ],
        EntityData::from_json(
            &json!({
                "cedar_entity_mapping": {
                    "entity_type": "Acme::Resource",
                    "id": "SharedDocs"
                },
                "name": "Shared Documents"
            })
            .to_string(),
        )
        .expect("Failed to create resource entity"),
        "Acme::Action::\"ManageDocuments\"".to_string(),
        None,
    );

    let result = cedarling
        .authorize_with_tokens(request)
        .await
        .expect("Should accept different token types from same issuer");

    assert!(
        result.decision,
        "Should be ALLOW when Dolphin access token has write:documents scope"
    );
}

/// Test validation - Graceful degradation when invalid token is present
// Graceful degradation: invalid tokens are ignored, valid tokens are processed
#[tokio::test]
async fn test_validation_graceful_degradation_invalid_token() {
    let cedarling = get_cedarling_for_multi_issuer_tests().await;
    let valid_token = generate_token_using_claims(json!({
        "iss": "https://idp.acme.com",
        "sub": "acme_user_5",
        "jti": "acme_token_5",
        "client_id": "acme_client_5",
        "scope": ["write:documents"],
        "aud": "my-client-id",
        "exp": 2_000_000_000,
        "iat": 1_516_239_022
    }));

    let request = AuthorizeMultiIssuerRequest::new_with_fields(
        vec![
            TokenInput::new("Acme::Access_Token".to_string(), valid_token),
            TokenInput::new("Invalid::Token".to_string(), "not-a-valid-jwt".to_string()), // Invalid JWT
        ],
        EntityData::from_json(
            &json!({
                "cedar_entity_mapping": {
                    "entity_type": "Acme::Resource",
                    "id": "SharedDocs"
                },
                "name": "Shared Documents"
            })
            .to_string(),
        )
        .expect("Failed to create resource entity"),
        "Acme::Action::\"ManageDocuments\"".to_string(),
        None,
    );

    let result = cedarling.authorize_with_tokens(request).await.expect(
        "Should succeed gracefully when some tokens are invalid (ignore invalid, process valid)",
    );

    assert!(
        result.decision,
        "Should be ALLOW - valid Acme token has required scope despite invalid token being present"
    );

    assert_eq!(
        result.dropped_tokens,
        vec![crate::DroppedToken::new(
            "Invalid::Token",
            1,
            crate::DropReason::JwtValidationFailed,
        )],
        "the invalid token must be reported as JwtValidationFailed at index 1"
    );
}

/// Test validation - `TokenInput` with empty mapping string should fail
// Graceful degradation: invalid tokens are ignored, valid tokens are processed
#[tokio::test]
async fn test_validation_empty_mapping_string() {
    let cedarling = get_cedarling_for_multi_issuer_tests().await;
    let token_for_validation = generate_token_using_claims(json!({
        "iss": "https://idp.acme.com",
        "sub": "acme_user_6",
        "jti": "acme_token_6",
        "client_id": "acme_client_6",
        "scope": ["write:documents"],
        "aud": "my-client-id",
        "exp": 2_000_000_000,
        "iat": 1_516_239_022
    }));

    let request_result = AuthorizeMultiIssuerRequest::new_with_fields(
        vec![TokenInput::new(String::new(), token_for_validation)], // Empty mapping
        EntityData::from_json(
            &json!({
                "cedar_entity_mapping": {
                    "entity_type": "Acme::Resource",
                    "id": "SharedDocs"
                },
                "name": "Shared Documents"
            })
            .to_string(),
        )
        .expect("Failed to create resource entity"),
        "Acme::Action::\"ManageDocuments\"".to_string(),
        None,
    );

    // The request should validate and catch empty mapping
    let result = cedarling.authorize_with_tokens(request_result).await;
    assert!(
        result.is_err(),
        "Should fail when TokenInput has empty mapping string"
    );
}

/// Test validation - `TokenInput` with empty payload should fail
#[tokio::test]
async fn test_validation_empty_payload() {
    let cedarling = get_cedarling_for_multi_issuer_tests().await;
    let request_result = AuthorizeMultiIssuerRequest::new_with_fields(
        vec![TokenInput::new(
            "Acme::Access_Token".to_string(),
            String::new(),
        )], // Empty payload
        EntityData::from_json(
            &json!({
                "cedar_entity_mapping": {
                    "entity_type": "Acme::Resource",
                    "id": "SharedDocs"
                },
                "name": "Shared Documents"
            })
            .to_string(),
        )
        .expect("Failed to create resource entity"),
        "Acme::Action::\"ManageDocuments\"".to_string(),
        None,
    );

    let result = cedarling.authorize_with_tokens(request_result).await;
    assert!(
        result.is_err(),
        "Should fail when TokenInput has empty payload"
    );
}

/// Regression: Auth0-style JWT with trailing slash in `iss` claim is rejected
/// with `InvalidIssuer` even though the configured trusted issuer normalizes
/// to the same URL. The validator dispatch normalizes both sides via
/// `IssClaim::new`, but `jsonwebtoken::Validation::set_issuer` does an exact
/// string compare against the raw token claim afterwards.
///
/// Configured issuer: `https://idp.dolphin.sea` (no trailing slash).
/// Token `iss` claim: `https://idp.dolphin.sea/` (trailing slash, like Auth0).
/// Expected: validation succeeds.
///
/// See bug: "Auth0 JWT Fails Validation With `InvalidIssuer` in Multi-Issuer Mode".
#[tokio::test]
async fn test_token_iss_with_trailing_slash_matches_normalized_issuer() {
    let cedarling = get_cedarling_for_multi_issuer_tests().await;

    let dolphin_user_token = generate_token_using_claims(json!({
        "iss": "https://idp.dolphin.sea/",
        "sub": "dolphin_user_123",
        "jti": "dolphin_user_123",
        "client_id": "dolphin_client_123",
        "aud": "dolphin_audience",
        "exp": 2_000_000_000,
        "iat": 1_516_239_022,
        "role": ["admin", "user"]
    }));

    let request = AuthorizeMultiIssuerRequest::new_with_fields(
        vec![TokenInput::new(
            "Dolphin::Userinfo_token".to_string(),
            dolphin_user_token,
        )],
        EntityData::from_json(
            &json!({
                "cedar_entity_mapping": {
                    "entity_type": "Acme::Resource",
                    "id": "ApprovedDolphinFoods"
                },
                "name": "Approved Dolphin Foods"
            })
            .to_string(),
        )
        .expect("Failed to create resource entity"),
        "Acme::Action::\"CheckRoleFoodApprover\"".to_string(),
        None,
    );

    let authz_result = cedarling.authorize_with_tokens(request).await.expect(
        "Token with trailing slash in iss claim should validate against \
         normalized trusted issuer config",
    );

    assert!(
        authz_result.decision,
        "Authorization should be ALLOW when token iss has trailing slash but \
         config issuer normalizes to same URL"
    );
}

#[tokio::test]
async fn test_resource_entity_build_failure_logs_error() {
    let cedarling = get_cedarling_for_multi_issuer_tests().await;

    let dolphin_user_token = generate_token_using_claims(json!({
        "iss": "https://idp.dolphin.sea",
        "sub": "dolphin_user_123",
        "jti": "dolphin_user_123",
        "client_id": "dolphin_client_123",
        "aud": "dolphin_audience",
        "exp": 2_000_000_000,
        "iat": 1_516_239_022,
        "role": ["admin", "user"]
    }));

    let request = AuthorizeMultiIssuerRequest::new_with_fields(
        vec![TokenInput::new(
            "Dolphin::Userinfo_token".to_string(),
            dolphin_user_token,
        )],
        EntityData::from_json(
            &json!({
                "cedar_entity_mapping": {
                    "entity_type": "Invalid::Type::",
                    "id": "123"
                },
                "name": "Invalid Resource"
            })
            .to_string(),
        )
        .expect("Failed to create resource entity"),
        "Acme::Action::\"CheckRoleFoodApprover\"".to_string(),
        None,
    );

    let result = cedarling.authorize_with_tokens(request).await;
    assert!(
        result.is_err(),
        "Should fail when resource entity type is invalid"
    );

    let logs = cedarling.pop_log_values();
    let has_error_log = logs.iter().any(|log| {
        log.get("msg").and_then(|m| m.as_str()).is_some_and(|m| {
            m.contains("Failed to build resource entity for multi-issuer authorization")
        })
    });
    assert!(
        has_error_log,
        "Should log error when resource entity fails to build in multi-issuer authorization"
    );
}

/// A malformed token input (empty payload) is dropped with `InvalidInput`
/// carrying the specific input error, while a valid sibling token still
/// decides the request. Covers the "token validates but another entry is
/// invalid" partial-failure path and the claim-free `InvalidInput` detail.
#[tokio::test]
async fn test_invalid_input_token_is_dropped_with_reason() {
    let cedarling = get_cedarling_for_multi_issuer_tests().await;

    let acme_access_token = generate_token_using_claims(json!({
        "iss": "https://idp.acme.com",
        "sub": "acme_user_invalid_input",
        "jti": "acme_invalid_input",
        "client_id": "acme_client",
        "scope": ["read:wiki", "write:profile"],
        "aud": "my-client-id",
        "exp": 2_000_000_000,
        "iat": 1_516_239_022
    }));

    let request = AuthorizeMultiIssuerRequest::new_with_fields(
        vec![
            TokenInput::new("Acme::Access_Token".to_string(), acme_access_token),
            TokenInput::new("Dolphin::Access_Token".to_string(), String::new()),
        ],
        EntityData::from_json(
            &json!({
                "cedar_entity_mapping": {
                    "entity_type": "Acme::Resource",
                    "id": "WikiPages"
                },
                "name": "Wiki Pages"
            })
            .to_string(),
        )
        .expect("Failed to create resource entity"),
        "Acme::Action::\"ReadProfile\"".to_string(),
        None,
    );

    let result = cedarling
        .authorize_with_tokens(request)
        .await
        .expect("a malformed sibling token must not fail the whole request");

    assert!(
        result.decision,
        "the valid Acme token must still decide the request"
    );
    assert_eq!(
        result.dropped_tokens,
        vec![crate::DroppedToken::new(
            "Dolphin::Access_Token",
            1,
            crate::DropReason::InvalidInput(crate::authz::TokenInputError::EmptyPayload),
        )],
        "the empty-payload token must be reported as InvalidInput(EmptyPayload) at index 1"
    );
}
