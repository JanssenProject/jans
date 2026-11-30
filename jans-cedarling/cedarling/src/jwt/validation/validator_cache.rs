// This software is available under the Apache-2.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2024, Gluu, Inc.

use crate::common::issuer_utils::IssClaim;
use crate::jwt::log_entry::JwtLogEntry;
use crate::jwt::{IssuerConfig, IssuerStatusList};
use crate::log::Logger;
use crate::{JwtConfig, LogLevel, LogWriter};

use super::JwtValidator;
use arc_swap::ArcSwap;
use jsonwebtoken::Algorithm;
use std::borrow::Cow;
use std::collections::HashMap;
use std::fmt::Display;
use std::hash::{DefaultHasher, Hash, Hasher};
use std::sync::Arc;

type CachedValidator = Arc<JwtValidator>;

/// Holds a collection of JWT validators keyed by a hash.
///
/// The internal storage maps a [`ValidatorKeyHash`] (a 64-bit hash) to a
/// vector of validator entries. Each entry is a tuple of:
/// - An owned version of the validator's identifying information
/// - The associated `JwtValidator`
///
/// If multiple validators share the same hash (i.e., hash collision),
/// we perform an additional full comparison via [`OwnedValidatorInfo::is_equal_to`].
///
/// This structure is thread-safe.
pub(crate) struct JwtValidatorCache {
    validators: ArcSwap<HashMap<ValidatorKeyHash, Vec<(OwnedValidatorInfo, CachedValidator)>>>,
}

impl Default for JwtValidatorCache {
    fn default() -> Self {
        Self {
            validators: ArcSwap::from_pointee(HashMap::new()),
        }
    }
}

impl JwtValidatorCache {
    /// Creates the validators for the issuer's status list JWT, which loading its
    /// status list needs.
    pub(crate) fn init_status_list_validators(
        &self,
        iss_config: &IssuerConfig,
        jwt_config: &JwtConfig,
    ) {
        // The loader rejects a discovery document whose `issuer` differs from this.
        let iss = iss_config.policy.iss_claim();
        for algorithm in jwt_config.signature_algorithms_supported.iter().copied() {
            let (validator, key) = JwtValidator::new_status_list_tkn_validator(
                Some(iss),
                algorithm,
                jwt_config.jwt_sig_validation,
            );

            self.insert(&key, validator);
        }
    }

    /// Creates the validators for the issuer's tokens. With status validation on,
    /// they check a token's `status` against `status_list`, the issuer's own list.
    pub(crate) fn init_token_validators(
        &self,
        iss_config: &IssuerConfig,
        jwt_config: &JwtConfig,
        status_list: Option<&Arc<IssuerStatusList>>,
        logger: Option<&Logger>,
    ) {
        // The loader rejects a discovery document whose `issuer` differs from this.
        let iss = iss_config.policy.iss_claim();

        for (entity_type, tkn_metadata) in &iss_config.tokens {
            logger.log_any(JwtLogEntry::new(
                    format!(
                        "creating validators for token: {entity_type} under issuer: {iss} with algorithms: {:?}",
                        jwt_config.signature_algorithms_supported
                    ),
                    Some(LogLevel::DEBUG),
                ));

            for algorithm in jwt_config.signature_algorithms_supported.iter().copied() {
                let (validator, key) = JwtValidator::new_multi_issuer_tkn_validator(
                    Some(iss),
                    entity_type.as_str(),
                    tkn_metadata,
                    algorithm,
                    status_list.cloned(),
                    jwt_config.jwt_sig_validation,
                    jwt_config.jwt_status_validation,
                );

                self.insert(&key, validator);
            }
        }
    }

    /// Inserts a new validator into the store.
    ///
    /// If a validator with the same `ValidatorKeyHash` already exists, it is
    /// appended to the vector. Exact match resolution is deferred to lookup time.
    ///
    /// Uses an atomic CAS loop (`rcu`) so concurrent inserts from parallel
    /// issuer-loading tasks are never lost.
    fn insert(&self, validator_info: &ValidatorInfo<'_>, validator: JwtValidator) {
        let key = validator_info.key_hash();
        let owned_info = validator_info.owned();
        let cached = Arc::new(validator);

        self.validators.rcu(|old| {
            let mut new_map = (**old).clone();
            new_map
                .entry(key.clone())
                .or_default()
                .push((owned_info.clone(), Arc::clone(&cached)));
            new_map
        });
    }

    /// Retrieves a validator matching the given `ValidatorInfo`, if present.
    ///
    /// Performs a fast hash-based lookup. If multiple entries are found under
    /// the same hash (due to collisions), performs full field comparisons to
    /// find an exact match.
    pub(crate) fn get(&self, validator_info: &ValidatorInfo<'_>) -> Option<Arc<JwtValidator>> {
        let guard = self.validators.load();
        let validators = guard.get(&validator_info.key_hash())?;

        match validators.len() {
            0 => None,
            1 => Some(validators[0].1.clone()),
            _ => validators
                .iter()
                .find(|(info, _)| info.is_equal_to(validator_info))
                .map(|(_, validator)| validator.clone()),
        }
    }
}

/// Lightweight view of validator identity used for lookup and insertion.
///
/// Holds borrowed data and can be hashed to a `ValidatorKeyHash`.
#[derive(Hash, Clone)]
pub(crate) struct ValidatorInfo<'a> {
    /// Optional issuer string (typically from a JWT "iss" claim).
    pub iss: Option<&'a IssClaim>,
    /// The token name (e.g., audience or application-specific).
    pub token_kind: TokenKind<'a>,
    /// The algorithm used to sign the token.
    pub algorithm: Algorithm,
}

#[derive(Hash, Clone, PartialEq)]
pub(crate) enum TokenKind<'a> {
    /// A statuslist JWT.
    StatusList,
    /// A token that's provided by the user through the [`authorize_multi_issuer`] function.
    ///
    /// [`authorize_multi_issuer`]: crate::Cedarling::authorize_multi_issuer
    AuthorizeMultiIssuer(Cow<'a, str>),
    /// A custom (non-JWT) token processed by a [`CustomTokenProcessor`](crate::CustomTokenProcessor),
    /// under the [`TokenTypes::generation`](crate::common::policy_store::TokenTypes::generation)
    /// it was checked against.
    AuthorizeCustom {
        mapping: Cow<'a, str>,
        generation: u64,
        /// Identity of the processor that produced the result, so a request still
        /// running on a replaced processor cannot feed the new one's cache entries.
        processor: usize,
    },
}

impl Display for TokenKind<'_> {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            TokenKind::StatusList => write!(f, "statuslist+jwt"),
            TokenKind::AuthorizeMultiIssuer(tkn_name)
            | TokenKind::AuthorizeCustom {
                mapping: tkn_name, ..
            } => write!(f, "{tkn_name}"),
        }
    }
}

/// Owned version of [`ValidatorInfo`] used to store entries inside `ValidatorStore`.
#[derive(Debug, Clone)]
pub struct OwnedValidatorInfo {
    iss: Option<IssClaim>,
    token_kind: OwnedTokenKind,
    algorithm: Algorithm,
}

#[derive(Debug, Clone, PartialEq)]
pub(crate) enum OwnedTokenKind {
    /// A statuslist JWT.
    StatusList,
    /// A token that's provided by the user through the [`authorize_multi_issuer`] function.
    ///
    /// [`authorize_multi_issuer`]: crate::Cedarling::authorize_multi_issuer
    AuthorizeMultiIssuer(String),
    /// A custom (non-JWT) token processed by a [`CustomTokenProcessor`](crate::CustomTokenProcessor).
    AuthorizeCustom { mapping: String, generation: u64 },
}

impl From<&TokenKind<'_>> for OwnedTokenKind {
    fn from(tkn_kind: &TokenKind<'_>) -> Self {
        match tkn_kind {
            TokenKind::StatusList => Self::StatusList,
            TokenKind::AuthorizeMultiIssuer(tkn_name) => {
                Self::AuthorizeMultiIssuer(tkn_name.to_string())
            },
            TokenKind::AuthorizeCustom {
                mapping,
                generation,
                ..
            } => Self::AuthorizeCustom {
                mapping: mapping.to_string(),
                generation: *generation,
            },
        }
    }
}

impl OwnedTokenKind {
    /// Checks for full equality with a [`TokenKind`].
    ///
    /// Used to resolve hash collisions in the store.
    fn is_equal_to(&self, other: &TokenKind<'_>) -> bool {
        match (self, other) {
            (OwnedTokenKind::StatusList, TokenKind::StatusList) => true,
            (
                OwnedTokenKind::AuthorizeMultiIssuer(tkn_name_string),
                TokenKind::AuthorizeMultiIssuer(tkn_name_str),
            ) => tkn_name_string.as_str() == tkn_name_str,
            (
                OwnedTokenKind::AuthorizeCustom {
                    mapping: owned_mapping,
                    generation: owned_generation,
                },
                TokenKind::AuthorizeCustom {
                    mapping,
                    generation,
                    ..
                },
            ) => owned_mapping.as_str() == mapping && owned_generation == generation,
            _ => false,
        }
    }
}

/// Hash wrapper used as a key in the internal `HashMap`.
///
/// The hash is generated from the contents of a `ValidatorInfo`.
#[derive(Clone, Hash, Eq, PartialEq)]
struct ValidatorKeyHash(u64);

impl ValidatorInfo<'_> {
    /// Creates an [`OwnedValidatorInfo`] for storage.
    pub(crate) fn owned(&self) -> OwnedValidatorInfo {
        OwnedValidatorInfo {
            iss: self.iss.map(std::borrow::ToOwned::to_owned),
            token_kind: (&self.token_kind).into(),
            algorithm: self.algorithm,
        }
    }

    /// Computes a 64-bit hash of the validator info for use in the map key.
    fn key_hash(&self) -> ValidatorKeyHash {
        // PERF: we can use a faster hasher if this is too slow but this might be good
        // enough for now
        let mut state = DefaultHasher::new();
        self.hash(&mut state);
        ValidatorKeyHash(state.finish())
    }
}

impl OwnedValidatorInfo {
    /// Checks for full equality with a borrowed `ValidatorInfo`.
    ///
    /// Used to resolve hash collisions in the store.
    fn is_equal_to(&self, other: &ValidatorInfo<'_>) -> bool {
        if self.iss.as_ref() != other.iss {
            return false;
        }

        if !self.token_kind.is_equal_to(&other.token_kind) {
            return false;
        }

        if self.algorithm != other.algorithm {
            return false;
        }

        true
    }
}

#[cfg(test)]
mod test {
    use super::*;
    use crate::common::policy_store::{TokenEntityMetadata, TrustedIssuer};
    use crate::jwt::fetch::OpenIdConfig;
    use crate::jwt::status_list::StatusListUri;
    use crate::jwt::test_utils::{generate_keypair_hs256, generate_token_using_claims};
    use crate::jwt::validation::JwtValidator;
    use serde_json::json;
    use std::collections::HashSet;
    use url::Url;

    #[test]
    fn test_insert_and_retrieve() {
        let store = JwtValidatorCache::default();
        let test_iss = IssClaim::new("https://example.com/issuer");
        let (validator, info) = JwtValidator::new_multi_issuer_tkn_validator(
            Some(&test_iss),
            "Jans::Access_token",
            &TokenEntityMetadata {
                token_id: "iss".into(),
                required_claims: HashSet::new(),
            },
            jsonwebtoken::Algorithm::HS256,
            None,
            true,
            false,
        );

        store.insert(&info, validator.clone());

        assert!(store.get(&info).is_some());
    }

    /// Two trusted issuers may share an `iss` and publish different status lists.
    /// Both lists are checked by the one validator stored for that `iss`.
    #[test]
    fn status_list_validator_accepts_each_endpoint_of_an_issuer() {
        let endpoints = [
            "https://idp.example/status/a",
            "https://idp.example/status/b",
        ];
        let jwt_config = JwtConfig {
            jwt_sig_validation: true,
            signature_algorithms_supported: HashSet::from([Algorithm::HS256]),
            ..Default::default()
        };
        let store = JwtValidatorCache::default();
        let iss_configs = endpoints.map(|endpoint| {
            let configuration = Url::parse("https://idp.example/.well-known/openid-configuration")
                .expect("valid configuration url");
            let policy = TrustedIssuer::from_configuration("idp", configuration)
                .expect("the configuration endpoint derives an iss");
            IssuerConfig {
                openid_config: Some(OpenIdConfig {
                    issuer: policy.iss_claim().clone(),
                    jwks_uri: Url::parse("https://idp.example/jwks").expect("valid jwks url"),
                    status_list_endpoint: Some(
                        StatusListUri::parse(endpoint.to_owned()).expect("valid endpoint"),
                    ),
                }),
                policy: Arc::new(policy),
                tokens: HashMap::new(),
            }
        });
        for iss_config in &iss_configs {
            store.init_status_list_validators(iss_config, &jwt_config);
        }

        let iss = iss_configs[0].policy.iss_claim();
        let validator = store
            .get(&ValidatorInfo {
                iss: Some(iss),
                token_kind: TokenKind::StatusList,
                algorithm: Algorithm::HS256,
            })
            .expect("a status list validator is stored for the issuer");
        let keys = generate_keypair_hs256(Some("kid")).expect("generate a HS256 key");
        let decoding_key = keys.decoding_key().expect("build the decoding key");
        for endpoint in endpoints {
            let jwt = generate_token_using_claims(
                &json!({
                    "sub": endpoint,
                    "iss": iss.as_str(),
                    "iat": jsonwebtoken::get_current_timestamp(),
                    "status_list": {"bits": 1, "lst": "eNrbuRgAAhcBXQ"},
                }),
                &keys,
            )
            .expect("encode the status list JWT");

            validator
                .validate_jwt(&jwt, Some(decoding_key.clone()))
                .expect("the status list of each endpoint should pass the validator");
        }
    }
}
