// This software is available under the Apache-2.0.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2024, Gluu, Inc.

use crate::{
    AuthorizeError, DataError,
    authz::{BatchValidationError, BuildContextError, MultiIssuerValidationError},
    entity_builder::{BuildUnsignedEntityError, MultiIssuerEntityError},
    jwt::{CustomTokenError, StatusCheckError, UnknownTokenMapping, ValidateJwtError},
};

/// Trait for error types that map to a telemetry metric key.
pub(crate) trait ErrorMetricKey {
    /// Returns the dot-separated metric key for this error variant
    /// (e.g., `"jwt.decode_failed"`, `"data.invalid_key"`).
    fn metric_key(&self) -> &'static str;
}

impl ErrorMetricKey for MultiIssuerValidationError {
    fn metric_key(&self) -> &'static str {
        match self {
            Self::TokenInput(_) => "multi_issuer.token_input_invalid",
            Self::EmptyTokenArray => "multi_issuer.empty_token_array",
            Self::TokenValidationFailed => "multi_issuer.all_tokens_failed",
            Self::InvalidContextJson => "multi_issuer.invalid_context",
            MultiIssuerValidationError::InvalidClaims(_) => "multi_issuer.invalid_claim",
            Self::CustomToken(e) => match e {
                CustomTokenError::Processing(_) => "multi_issuer.custom_token_processing",
                CustomTokenError::Timeout(_) => "multi_issuer.custom_token_timeout",
                CustomTokenError::UnknownMapping(_) => "multi_issuer.custom_token_unknown_mapping",
                CustomTokenError::Expired { .. } => "multi_issuer.custom_token_expired",
                CustomTokenError::EmptyTokenId(_) => "multi_issuer.custom_token_empty_token_id",
                CustomTokenError::MissingRequiredClaim(_) => {
                    "multi_issuer.custom_token_missing_claim"
                },
                CustomTokenError::NoProcessorRegistered(_) => {
                    "multi_issuer.custom_token_no_processor"
                },
            },
        }
    }
}

impl ErrorMetricKey for BatchValidationError {
    fn metric_key(&self) -> &'static str {
        match self {
            Self::EmptyItems => "batch.empty_items",
            Self::EmptyTokens => "batch.empty_tokens",
            Self::InvalidItemContext { .. } => "batch.invalid_item_context",
        }
    }
}

impl ErrorMetricKey for AuthorizeError {
    fn metric_key(&self) -> &'static str {
        match self {
            Self::ProcessTokens(_) => "authz.process_tokens",
            Self::Action(_) => "authz.invalid_action",
            Self::IdentifierParsing(_) => "authz.identifier_parsing",
            Self::CreateContext(_) => "authz.invalid_context",
            Self::InvalidPrincipal(_) => "authz.invalid_principal",
            Self::RequestValidation(_) => "authz.request_validation",
            Self::ValidateEntities(_) => "authz.entity_validation",
            Self::EntitiesToJson(_) => "authz.entities_to_json",
            Self::BuildContext(e) => e.metric_key(),
            Self::BuildEntity(_) => "authz.entity_build",
            Self::BuildUnsignedRoleEntity(e) => e.metric_key(),
            Self::MultiIssuerValidation(e) => e.metric_key(),
            Self::MultiIssuerEntity(e) => e.metric_key(),
            Self::BatchValidation(e) => e.metric_key(),
        }
    }
}

impl ErrorMetricKey for BuildContextError {
    fn metric_key(&self) -> &'static str {
        "authz.context_build"
    }
}

impl ErrorMetricKey for BuildUnsignedEntityError {
    fn metric_key(&self) -> &'static str {
        "authz.unsigned_role_build"
    }
}

impl ErrorMetricKey for MultiIssuerEntityError {
    fn metric_key(&self) -> &'static str {
        "authz.entity_build"
    }
}

impl ErrorMetricKey for UnknownTokenMapping {
    fn metric_key(&self) -> &'static str {
        "jwt.unknown_token_mapping"
    }
}

impl ErrorMetricKey for ValidateJwtError {
    fn metric_key(&self) -> &'static str {
        match self {
            Self::DecodeJwt(_) => "jwt.decode_failed",
            Self::MissingValidationKey => "jwt.missing_key",
            Self::UnsupportedAlgorithm(_) => "jwt.unsupported_algorithm",
            Self::IssuerNotLoaded(_) => "jwt.issuer_not_loaded",
            Self::ValidateJwt(_) => "jwt.validation_failed",
            Self::MissingClaims(_) => "jwt.missing_claims",
            Self::DeserializeStatusClaim(_) => "jwt.status_list_check_failed",
            Self::Status(err) => err.metric_key(),
        }
    }
}

impl ErrorMetricKey for StatusCheckError {
    fn metric_key(&self) -> &'static str {
        match self {
            // the issuer publishes no list the token can be checked against
            Self::NoStatusList { .. } | Self::ForeignStatusList { .. } => "jwt.status_list_missing",
            // the issuer's list could not be loaded or refreshed in time
            Self::Unavailable { .. } | Self::Expired { .. } => "jwt.status_list_unavailable",
            Self::Rejected { .. } => "jwt.status_list_rejected",
            Self::IdxOutOfBounds { .. } => "jwt.status_list_check_failed",
        }
    }
}

impl ErrorMetricKey for DataError {
    fn metric_key(&self) -> &'static str {
        match self {
            Self::InvalidKey => "data.invalid_key",
            Self::KeyNotFound { .. } => "data.key_not_found",
            Self::StorageLimitExceeded { .. } => "data.storage_limit",
            Self::TTLExceeded { .. } => "data.ttl_exceeded",
            Self::ValueTooLarge { .. } => "data.value_too_large",
            Self::SerializationError(_) => "data.serialization",
        }
    }
}
