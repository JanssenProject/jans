// This software is available under the Apache-2.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2024, Gluu, Inc.

use std::collections::HashSet;

use crate::common::issuer_utils::IssClaim;
use crate::jwt::decode::{DecodeJwtError, DecodedJwt};
use crate::jwt::{Arc, IssuerStatusList, StatusCheckError};
use jsonwebtoken::errors::{ErrorKind, new_error};
use jsonwebtoken::{self as jwt, Algorithm, DecodingKey, Validation};
use serde::{Deserialize, Serialize};
use serde_json::Value;

#[derive(Debug, PartialEq, Deserialize, Clone)]
pub(crate) struct ValidatedJwt {
    #[serde(flatten)]
    pub claims: Value,
}

impl ValidatedJwt {
    /// Gets the value of the status list claim in the [`referenced token`]
    ///
    /// [`referenced token`]: https://www.ietf.org/archive/id/draft-ietf-oauth-status-list-10.html#name-referenced-token
    pub(crate) fn get_ref_status(&self) -> Result<Option<RefJwtStatusList>, serde_json::Error> {
        let Some(status) = self.claims.get("status") else {
            return Ok(None);
        };

        let status_list = serde_json::from_value::<RefJwtStatusListClaim>(status.clone())?;

        Ok(Some(status_list.status_list))
    }
}

/// Struct for deserializing the status list of the [`referenced token`]
///
/// [`referenced token`]: https://www.ietf.org/archive/id/draft-ietf-oauth-status-list-10.html#name-referenced-token
#[derive(Debug, Deserialize, PartialEq)]
struct RefJwtStatusListClaim {
    status_list: RefJwtStatusList,
}

/// The value of the status list claim in the [`referenced token`]
///
/// [`referenced token`]: https://www.ietf.org/archive/id/draft-ietf-oauth-status-list-10.html#name-referenced-token
#[derive(Debug, Deserialize, PartialEq, Serialize)]
pub(crate) struct RefJwtStatusList {
    pub idx: usize,
    pub uri: String,
    /// Maximum amount of time, in seconds, that the Status List Token can be cached
    /// before a fresh copy SHOULD be retrieved.
    #[serde(default)]
    pub ttl: Option<u64>,
}

/// This struct is a wrapper over [`jsonwebtoken::Validation`] which implements an
/// additional check for requiring custom JWT claims.
#[derive(Debug, Clone)]
pub(crate) struct JwtValidator {
    /// The checks shared by every algorithm; `algorithms` is empty, since a
    /// token is decoded with only the algorithm it names (see [`Self::decode`]).
    validation: Validation,
    /// The algorithms a JWT may be signed with: `signature_algorithms_supported`.
    algorithms: HashSet<Algorithm>,
    /// Expected issuer in canonical form.
    ///
    /// `jsonwebtoken::Validation::set_issuer` does byte-level equality against
    /// the raw `iss` claim, so it rejects equivalent issuers that differ only
    /// by trailing slash, case, default port, etc. We bypass it and run a
    /// URL-aware check via [`IssClaim`] instead.
    expected_iss: Option<IssClaim>,
    validate_signature: bool,
    validate_status_list: bool,
    /// The status list of the token's issuer; `None` when it publishes none.
    status_list: Option<Arc<IssuerStatusList>>,
}

impl JwtValidator {
    /// Creates the validator for the tokens of the trusted issuer `iss`, accepting
    /// any of `algorithms`. With `validate_status_list`, a token's `status` is
    /// checked against `status_list`, the issuer's own list.
    pub(crate) fn for_tokens(
        iss: IssClaim,
        algorithms: &HashSet<Algorithm>,
        status_list: Option<Arc<IssuerStatusList>>,
        validate_signature: bool,
        validate_status_list: bool,
    ) -> Self {
        let validation = Validation {
            algorithms: Vec::new(),
            validate_exp: true,
            validate_nbf: true,
            // A token type's required claims are checked after decoding, so
            // `jsonwebtoken`'s default of requiring `exp` is cleared.
            required_spec_claims: HashSet::new(),
            validate_aud: false,
            ..Validation::default()
        };

        JwtValidator {
            validation,
            algorithms: algorithms.clone(),
            expected_iss: Some(iss),
            validate_signature,
            validate_status_list,
            status_list,
        }
    }

    /// Creates the validator for an issuer's status list JWT, accepting any of
    /// `algorithms`. Its caller names the required claims. It does not check
    /// `sub` or `iss`: the status list parser
    /// binds `sub` to the URL it fetched, and `iss` is optional in a status list
    /// JWT ([draft-ietf-oauth-status-list-21 §5.1]), so the caller refuses one
    /// that names another issuer.
    ///
    /// [draft-ietf-oauth-status-list-21 §5.1]: https://www.ietf.org/archive/id/draft-ietf-oauth-status-list-21.html#section-5.1
    pub(crate) fn for_status_list(
        algorithms: &HashSet<Algorithm>,
        validate_signature: bool,
    ) -> Self {
        let validation = Validation {
            algorithms: Vec::new(),
            // The status list parser checks `exp` with this validator's leeway, so
            // its error names the date the list expired.
            validate_exp: false,
            validate_nbf: true,
            // The caller's required claims are checked after decoding, and `exp`
            // is optional in a status list, so `jsonwebtoken`'s default of
            // requiring `exp` is cleared.
            required_spec_claims: HashSet::new(),
            validate_aud: false,
            ..Validation::default()
        };

        JwtValidator {
            validation,
            algorithms: algorithms.clone(),
            expected_iss: None,
            validate_signature,
            validate_status_list: false,
            status_list: None,
        }
    }

    /// Whether a JWT signed with `alg` may pass this validator.
    pub(crate) fn supports(&self, alg: Algorithm) -> bool {
        self.algorithms.contains(&alg)
    }

    /// Refuses a token this validator cannot accept, from its unverified header
    /// and claims: one signed with an algorithm it does not support, or naming
    /// another issuer. Runs before any key is looked up, so a token sent under
    /// the wrong mapping never reaches the keys or a JWKS refresh.
    pub(crate) fn check_unverified(&self, decoded: &DecodedJwt) -> Result<(), ValidateJwtError> {
        if !self.supports(decoded.header.alg) {
            return Err(ValidateJwtError::UnsupportedAlgorithm(decoded.header.alg));
        }
        self.validate_iss(&decoded.claims.inner)
    }

    /// The clock-skew leeway, in seconds, this validator allows on `exp` and `nbf`.
    pub(crate) fn leeway_secs(&self) -> u64 {
        self.validation.leeway
    }

    /// Validates JWT by checking:
    /// - The JWT's Signature
    /// - If the claims are valid (e.g. the JWT isn't expired)
    /// - If the status of the JWT, when it has one, is [`valid`].
    ///
    /// [`valid`]: crate::jwt::status_list::JwtStatus::Valid
    pub(crate) fn validate_jwt<'c>(
        &self,
        jwt: &str,
        decoding_key: Option<Arc<DecodingKey>>,
        required_claims: impl IntoIterator<Item = &'c str>,
    ) -> Result<ValidatedJwt, ValidateJwtError> {
        // TODO: Simplify this branching and decode/validation flow.
        // Tracking issue: https://github.com/JanssenProject/jans/issues/13287
        let validated_jwt = if self.validate_signature {
            let Some(decoding_key) = decoding_key else {
                return Err(ValidateJwtError::MissingValidationKey);
            };
            self.decode(jwt, &decoding_key)?
        } else {
            let validated_jwt = jwt::dangerous::insecure_decode::<ValidatedJwt>(jwt)?.claims;
            self.validate_claims_without_signature(&validated_jwt)?;
            validated_jwt
        };

        // URL-aware `iss` check — runs for both the signed and insecure paths.
        // `jsonwebtoken` either skipped the iss check (signed path) because
        // we never set `validation.iss`, or it doesn't run at all (insecure
        // path). Either way we normalize through `IssClaim` here.
        self.validate_iss(&validated_jwt.claims)?;

        // Custom implementation of requiring custom claims
        let mut missing_claims = required_claims
            .into_iter()
            .filter(|claim| validated_jwt.claims.get(claim).is_none())
            .map(ToString::to_string)
            .collect::<Vec<String>>();
        if !missing_claims.is_empty() {
            // `required_claims` may come from a set; sorting keeps the error the same for
            // the same token.
            missing_claims.sort_unstable();
            Err(ValidateJwtError::MissingClaims(missing_claims))?;
        }

        if self.validate_status_list {
            // Check if the JWT has a status claim
            let Some(ref_status_list) = validated_jwt.get_ref_status()? else {
                // status validation is not required if the JWT does not
                // have a status claim
                return Ok(validated_jwt);
            };

            let Some(status_list) = &self.status_list else {
                return Err(StatusCheckError::NoStatusList {
                    uri: ref_status_list.uri,
                }
                .into());
            };
            status_list.check_status(
                &ref_status_list.uri,
                ref_status_list.idx,
                jwt::get_current_timestamp(),
            )?;
        }

        Ok(validated_jwt)
    }

    /// Verifies the signature and the standard claims of `jwt`.
    ///
    /// `jsonwebtoken` refuses a decode that allows any algorithm of another
    /// family than the key, so the token is decoded allowing only the algorithm
    /// it names, once that one is known to be supported.
    fn decode(&self, jwt: &str, key: &DecodingKey) -> Result<ValidatedJwt, ValidateJwtError> {
        let alg = jwt::decode_header(jwt)?.alg;
        if !self.supports(alg) {
            return Err(ValidateJwtError::UnsupportedAlgorithm(alg));
        }
        let validation = Validation {
            algorithms: vec![alg],
            ..self.validation.clone()
        };
        Ok(jwt::decode::<ValidatedJwt>(jwt, key, &validation)?.claims)
    }

    fn validate_claims_without_signature(
        &self,
        validated_jwt: &ValidatedJwt,
    ) -> Result<(), ValidateJwtError> {
        let now = jwt::get_current_timestamp();
        let claims = &validated_jwt.claims;

        if self.validation.validate_exp
            && let Some(exp) = claims.get("exp")
        {
            let exp = exp.as_u64().ok_or_else(|| {
                ValidateJwtError::ValidateJwt(new_error(ErrorKind::InvalidClaimFormat(
                    "exp".to_string(),
                )))
            })?;

            if exp < self.validation.reject_tokens_expiring_in_less_than {
                return Err(ValidateJwtError::ValidateJwt(new_error(
                    ErrorKind::InvalidToken,
                )));
            }

            if exp - self.validation.reject_tokens_expiring_in_less_than
                < now.saturating_sub(self.validation.leeway)
            {
                return Err(ValidateJwtError::ValidateJwt(new_error(
                    ErrorKind::ExpiredSignature,
                )));
            }
        }

        if self.validation.validate_nbf
            && let Some(nbf) = claims.get("nbf")
        {
            let nbf = nbf.as_u64().ok_or_else(|| {
                ValidateJwtError::ValidateJwt(new_error(ErrorKind::InvalidClaimFormat(
                    "nbf".to_string(),
                )))
            })?;

            if nbf > now.saturating_add(self.validation.leeway) {
                return Err(ValidateJwtError::ValidateJwt(new_error(
                    ErrorKind::ImmatureSignature,
                )));
            }
        }

        if let (Some(sub), Some(expected_sub)) = (
            claims.get("sub").and_then(Value::as_str),
            self.validation.sub.as_deref(),
        ) && sub != expected_sub
        {
            return Err(ValidateJwtError::ValidateJwt(new_error(
                ErrorKind::InvalidSubject,
            )));
        }

        Ok(())
    }

    /// Validate the `iss` claim against [`Self::expected_iss`] using
    /// canonical [`IssClaim`] equality.
    ///
    /// When an expected issuer is configured, the claim MUST be present and
    /// MUST be a string (or array of strings) that normalizes to the
    /// expected value. Missing / non-string `iss` is rejected — defaults to
    /// safe rather than silently accepting tokens with no usable issuer.
    fn validate_iss(&self, claims: &Value) -> Result<(), ValidateJwtError> {
        let Some(expected) = self.expected_iss.as_ref() else {
            return Ok(());
        };
        let invalid = || ValidateJwtError::ValidateJwt(new_error(ErrorKind::InvalidIssuer));
        let matched = match claims.get("iss") {
            Some(Value::String(iss)) => IssClaim::new(iss) == *expected,
            Some(Value::Array(iss_values)) => iss_values
                .iter()
                .filter_map(Value::as_str)
                .any(|iss| IssClaim::new(iss) == *expected),
            _ => false,
        };
        if matched { Ok(()) } else { Err(invalid()) }
    }
}

#[cfg(test)]
impl JwtValidator {
    /// The status list this validator checks tokens against.
    pub(crate) fn status_list(&self) -> Option<&Arc<IssuerStatusList>> {
        self.status_list.as_ref()
    }
}

impl TryFrom<DecodedJwt> for ValidatedJwt {
    type Error = serde_json::Error;

    fn try_from(decoded_jwt: DecodedJwt) -> Result<Self, Self::Error> {
        Ok(Self {
            claims: decoded_jwt.claims.inner,
        })
    }
}

#[derive(Debug, thiserror::Error)]
pub enum ValidateJwtError {
    #[error("failed to decode the JWT: {0}")]
    DecodeJwt(#[from] DecodeJwtError),
    #[error("failed to validate the JWT since no key was available")]
    MissingValidationKey,
    #[error("the JWT is signed with {0:?}, which is not in signature_algorithms_supported")]
    UnsupportedAlgorithm(Algorithm),
    #[error("trusted issuer '{0}' is not loaded, so its tokens cannot be validated yet")]
    IssuerNotLoaded(String),
    #[error("failed to validate the JWT: {0}")]
    ValidateJwt(#[from] jwt::errors::Error),
    #[error(
        "validation failed since the JWT is missing the following required claims: {}",
        .0.join(", ")
    )]
    MissingClaims(Vec<String>),
    #[error(transparent)]
    Status(#[from] StatusCheckError),
    #[error(
        "the token's `status` claim is not a status list reference \
         (`{{\"status_list\": {{\"idx\": <number>, \"uri\": <string>}}}}`): {0}"
    )]
    DeserializeStatusClaim(#[from] serde_json::Error),
}

#[cfg(test)]
mod test {
    use std::collections::HashSet;
    use std::sync::{Arc, LazyLock};

    use crate::JwtConfig;
    use crate::common::issuer_utils::IssClaim;
    use crate::common::policy_store::TokenEntityMetadata;
    use crate::jwt::status_list::{JwtStatus, StatusBitSize, StatusCheckError, StatusList};
    use crate::jwt::validation::{JwtValidator, ValidateJwtError, ValidatedJwt};
    use crate::jwt::{IssuerStatusList, test_utils::*};
    use jsonwebtoken::{Algorithm, DecodingKey};
    use serde_json::json;
    use test_utils::assert_eq;

    /// A token validator paired with the required claims of one token type, the
    /// way token validation pairs an issuer's validator with a mapping.
    struct TokenValidator {
        validator: JwtValidator,
        required_claims: HashSet<String>,
    }

    impl TokenValidator {
        fn validate_jwt(
            &self,
            jwt: &str,
            decoding_key: Option<Arc<DecodingKey>>,
        ) -> Result<ValidatedJwt, ValidateJwtError> {
            self.validator.validate_jwt(
                jwt,
                decoding_key,
                self.required_claims.iter().map(String::as_str),
            )
        }
    }

    fn token_validator(
        iss: &IssClaim,
        token_metadata: &TokenEntityMetadata,
        status_list: Option<Arc<IssuerStatusList>>,
        validate_signature: bool,
        validate_status_list: bool,
    ) -> TokenValidator {
        TokenValidator {
            validator: JwtValidator::for_tokens(
                iss.clone(),
                &HashSet::from([Algorithm::HS256]),
                status_list,
                validate_signature,
                validate_status_list,
            ),
            required_claims: token_metadata.required_claims.clone(),
        }
    }

    #[track_caller]
    fn generate_keys() -> KeyPair {
        generate_keypair_hs256(Some("some_hs256_key")).expect("Should generate keys")
    }

    static TEST_TKN_ENTITY_METADATA: LazyLock<TokenEntityMetadata> =
        LazyLock::new(|| TokenEntityMetadata {
            token_id: "jti".into(),
            required_claims: HashSet::from(["exp".into(), "nbf".into()]),
        });

    #[test]
    fn can_decode_jwt_without_sig_validation() {
        let keys = generate_keys();
        let iss = "127.0.0.1";

        // Generate token
        let claims = json!({
            "iss": iss,
            "sub": "1234567890",
            "name": "John Doe",
            "iat": 1_516_239_022,
            "exp": u64::MAX,
            "nbf": u64::MIN,
        });
        let token =
            generate_token_using_claims(&claims, &keys).expect("Should generate token using keys");
        let decoding_key = keys.decoding_key().unwrap();

        let validator = token_validator(
            &IssClaim::new(iss),
            &TEST_TKN_ENTITY_METADATA,
            None,
            false,
            false,
        );

        let result = validator
            .validate_jwt(&token, Some(decoding_key))
            .expect("should validate JWT");

        let expected = ValidatedJwt { claims };

        assert_eq!(result, expected);
    }

    /// The default `signature_algorithms_supported` mixes algorithm families; a
    /// token or status list signed with one of them must still pass, since
    /// `jsonwebtoken` refuses a decode that allows an algorithm of another family
    /// than the key.
    #[test]
    fn signed_jwt_passes_with_algorithms_of_several_families_supported() {
        let iss = "https://idp.example.com";
        let keys = generate_keys();
        let token = generate_token_using_claims(&json!({ "iss": iss, "exp": u64::MAX }), &keys)
            .expect("should sign the token");
        let key = keys.decoding_key().expect("should build the decoding key");
        let algorithms = JwtConfig::supported_algorithms();

        JwtValidator::for_tokens(IssClaim::new(iss), &algorithms, None, true, false)
            .validate_jwt(&token, Some(key.clone()), [])
            .expect("an HS256 token must pass with every algorithm supported");
        JwtValidator::for_status_list(&algorithms, true)
            .validate_jwt(&token, Some(key), [])
            .expect("an HS256 status list must pass with every algorithm supported");
    }

    #[test]
    fn decoding_errors_if_token_is_expired_when_without_sig_validation() {
        let iss = "127.0.0.1";
        let keys = generate_keys();

        // Generate token
        let claims = json!({
            "iss": iss,
            "sub": "1234567890",
            "name": "John Doe",
            "iat": 1_516_239_022,
            "exp": 0,
        });
        let token =
            generate_token_using_claims(&claims, &keys).expect("Should generate token using keys");
        let decoding_key = keys.decoding_key().unwrap();

        let mut tkn_entity_metadata = TEST_TKN_ENTITY_METADATA.clone();
        tkn_entity_metadata.required_claims = HashSet::from(["exp".into()]);
        let validator = token_validator(
            &IssClaim::new(iss),
            &TEST_TKN_ENTITY_METADATA,
            None,
            false,
            false,
        );

        let err = validator
            .validate_jwt(&token, Some(decoding_key))
            .expect_err("should error due to expired JWT");

        assert!(matches!(err, ValidateJwtError::ValidateJwt(ref e)
            if *e.kind() == jsonwebtoken::errors::ErrorKind::ExpiredSignature
        ));
    }

    #[test]
    fn can_decode_and_validate_jwt() {
        let iss = "127.0.0.1";
        let keys = generate_keys();

        let claims = json!({
            "iss": iss,
            "sub": "1234567890",
            "name": "John Doe",
            "iat": 0,
            "nbf": 10,
            "exp": u64::MAX,
        });
        let token =
            generate_token_using_claims(&claims, &keys).expect("Should generate token using keys");
        let decoding_key = keys.decoding_key().unwrap();

        let validator = token_validator(
            &IssClaim::new(iss),
            &TEST_TKN_ENTITY_METADATA,
            None,
            true,
            false,
        );

        let result = validator
            .validate_jwt(&token, Some(decoding_key))
            .expect("Should successfully process JWT");

        let expected = ValidatedJwt { claims };

        assert_eq!(result, expected);
    }

    #[test]
    fn validates_jwt_when_token_iss_has_trailing_slash() {
        // Trusted-issuer config holds the canonical (no-slash) origin.
        // Token emits `iss` with a trailing slash (Auth0-style).
        // These are semantically the same issuer and must pass validation.
        let keys = generate_keys();
        let expected_iss = "https://dev-vci4e3lpvw2symco231.eu.auth0.com";
        let token_iss = "https://dev-vci4e3lpvw2symco231.eu.auth0.com/";

        let claims = json!({
            "iss": token_iss,
            "sub": "1234567890",
            "name": "John Doe",
            "iat": 0,
            "nbf": 10,
            "exp": u64::MAX,
        });
        let token =
            generate_token_using_claims(&claims, &keys).expect("Should generate token using keys");
        let decoding_key = keys.decoding_key().unwrap();

        let validator = token_validator(
            &IssClaim::new(expected_iss),
            &TEST_TKN_ENTITY_METADATA,
            None,
            true,
            false,
        );

        let result = validator
            .validate_jwt(&token, Some(decoding_key))
            .expect("trailing-slash iss must validate against canonical expected iss");

        let expected = ValidatedJwt { claims };
        assert_eq!(
            result, expected,
            "validate_jwt should accept trailing-slash iss and produce expected ValidatedJwt with claims and no trusted_iss"
        );
    }

    #[test]
    fn rejects_token_missing_iss_when_expected_iss_configured() {
        // Security: when the validator was configured with an expected
        // issuer, a token that omits the `iss` claim entirely (or sets it
        // to a non-string value) must NOT be accepted just because there is
        // nothing to compare against.
        let keys = generate_keys();
        let expected_iss = "https://issuer.example.com";

        let claims_missing = json!({
            "sub": "1234567890",
            "iat": 0,
            "nbf": 10,
            "exp": u64::MAX,
        });
        let token_missing = generate_token_using_claims(&claims_missing, &keys)
            .expect("Should generate token using keys");

        let claims_non_string = json!({
            "iss": 42,
            "sub": "1234567890",
            "iat": 0,
            "nbf": 10,
            "exp": u64::MAX,
        });
        let token_non_string = generate_token_using_claims(&claims_non_string, &keys)
            .expect("Should generate token using keys");

        let decoding_key = keys.decoding_key().unwrap();
        let validator = token_validator(
            &IssClaim::new(expected_iss),
            &TEST_TKN_ENTITY_METADATA,
            None,
            true,
            false,
        );

        for token in [token_missing, token_non_string] {
            let err = validator
                .validate_jwt(&token, Some(decoding_key.clone()))
                .expect_err("token without valid iss must be rejected");
            assert!(
                matches!(
                    err,
                    ValidateJwtError::ValidateJwt(ref e)
                        if *e.kind() == jsonwebtoken::errors::ErrorKind::InvalidIssuer
                ),
                "expected InvalidIssuer, got {err:?}"
            );
        }
    }

    #[test]
    fn errors_on_expired_token() {
        let iss = "127.0.0.1";
        let keys = generate_keys();

        // Generate token
        let claims = json!({
            "iss": iss,
            "sub": "1234567890",
            "name": "John Doe",
            "iat": 1_516_239_022,
            "exp": 0,
        });
        let token =
            generate_token_using_claims(&claims, &keys).expect("Should generate token using keys");
        let decoding_key = keys.decoding_key().unwrap();

        let mut tkn_entity_metadata = TEST_TKN_ENTITY_METADATA.clone();
        tkn_entity_metadata.required_claims = HashSet::from(["exp".into(), "nbf".into()]);
        let validator = token_validator(
            &IssClaim::new(iss),
            &TEST_TKN_ENTITY_METADATA,
            None,
            true,
            false,
        );

        let err = validator
            .validate_jwt(&token, Some(decoding_key))
            .expect_err("should error when validating JWT");

        assert!(
            matches!(
                err,
                ValidateJwtError::ValidateJwt(ref e)
                    if *e.kind() == jsonwebtoken::errors::ErrorKind::ExpiredSignature
            ),
            "expected validation to fail due to the token being expired."
        );
    }

    #[test]
    fn errors_on_immature_token() {
        let iss = "127.0.0.1";
        let keys = generate_keys();

        // Generate token
        let claims = json!({
            "iss": iss,
            "sub": "1234567890",
            "name": "John Doe",
            "iat": 1_516_239_022,
            "nbf": u64::MAX,
        });
        let token =
            generate_token_using_claims(&claims, &keys).expect("Should generate token using keys");
        let decoding_key = keys.decoding_key().unwrap();

        let validator = token_validator(
            &IssClaim::new(iss),
            &TEST_TKN_ENTITY_METADATA,
            None,
            true,
            false,
        );

        let err = validator
            .validate_jwt(&token, Some(decoding_key))
            .expect_err("should error when validating JWT");

        assert!(
            matches!(
                err,
                ValidateJwtError::ValidateJwt(ref e)
                    if *e.kind() == jsonwebtoken::errors::ErrorKind::ImmatureSignature
            ),
            "expected validation to fail due to the token being immature."
        );
    }

    #[test]
    fn can_check_missing_claims() {
        let iss = "127.0.0.1";
        let keys = generate_keys();

        // Generate token
        let claims = json!({
            "iss": iss,
            "sub": "1234567890",
            "name": "John Doe",
            "iat": 1_516_239_022,
        });
        let token =
            generate_token_using_claims(&claims, &keys).expect("Should generate token using keys");
        let decoding_key = keys.decoding_key().unwrap();

        // Base case where all required claims are present
        let mut tkn_entity_metadata = TEST_TKN_ENTITY_METADATA.clone();
        tkn_entity_metadata.required_claims =
            HashSet::from(["sub", "name", "iat"].map(std::convert::Into::into));
        let validator =
            token_validator(&IssClaim::new(iss), &tkn_entity_metadata, None, true, false);

        let result = validator
            .validate_jwt(&token, Some(decoding_key.clone()))
            .expect("Should process JWT successfully");

        let expected = ValidatedJwt { claims };

        assert_eq!(result, expected);

        // Error case where `nbf` is missing from the token.
        let mut tkn_entity_metadata = TEST_TKN_ENTITY_METADATA.clone();
        tkn_entity_metadata.required_claims =
            HashSet::from(["sub", "name", "iat", "nbf"].map(std::convert::Into::into));
        let validator =
            token_validator(&IssClaim::new(iss), &tkn_entity_metadata, None, true, false);

        let err = validator
            .validate_jwt(&token, Some(decoding_key))
            .expect_err("expected an error while validating the JWT");

        assert!(
            matches!(
            err,
            ValidateJwtError::MissingClaims(missing_claims)
                if missing_claims == vec!["nbf".to_string()]
            ),
            "expected an error due to missing `nbf` claim"
        );
    }

    /// The error names every missing claim in a stable order, so the log line is
    /// the same for the same token.
    #[test]
    fn missing_claims_are_reported_in_order() {
        let iss = "127.0.0.1";
        let keys = generate_keys();
        let token = generate_token_using_claims(&json!({ "iss": iss }), &keys)
            .expect("Should generate token using keys");
        let mut tkn_entity_metadata = TEST_TKN_ENTITY_METADATA.clone();
        tkn_entity_metadata.required_claims =
            HashSet::from(["sub", "nbf", "iat"].map(std::convert::Into::into));
        let validator =
            token_validator(&IssClaim::new(iss), &tkn_entity_metadata, None, true, false);

        let err = validator
            .validate_jwt(&token, Some(keys.decoding_key().unwrap()))
            .expect_err("the token lacks three required claims");

        assert!(
            matches!(&err, ValidateJwtError::MissingClaims(claims) if claims == &["iat", "nbf", "sub"]),
            "every missing claim is reported, sorted, got: {err:?}"
        );
    }

    #[tokio::test]
    async fn reject_invalid_token_from_status_list() {
        let bit_size = StatusBitSize::try_from(1u8).unwrap();
        let status_list = [0b1111_1111];

        let mut server = MockServer::new_with_defaults().await.unwrap();
        server.generate_status_list_endpoint(bit_size, &status_list, None);
        let iss = server.issuer();
        let decoding_key = server.jwt_decoding_key().unwrap();
        let mut claims = json!({
            "iss": iss,
            "sub": "1234567890",
            "name": "John Doe",
            "iat": 0,
            "nbf": 10,
            "exp": u64::MAX,
        });
        let token = server
            .generate_token_with_hs256sig(&mut claims, Some(0))
            .unwrap();

        let list_uri = server.status_list_endpoint().unwrap().to_string();
        let status_lists = Some(Arc::new(IssuerStatusList::for_test(
            &list_uri,
            StatusList {
                bit_size,
                list: status_list.to_vec(),
            },
        )));

        let validator = token_validator(&iss, &TEST_TKN_ENTITY_METADATA, status_lists, true, true);

        let err = validator
            .validate_jwt(&token, Some(decoding_key))
            .expect_err("should error because the status of the token is JwtStatus::Invalid");

        assert!(
            matches!(
                &err,
                ValidateJwtError::Status(StatusCheckError::Rejected {
                    uri,
                    idx: 0,
                    status: JwtStatus::Invalid,
                }) if *uri == list_uri
            ),
            "the token must be rejected as invalid at index 0 of its list, got: {err:?}"
        );
    }

    /// Helper: `TokenEntityMetadata` with **empty** `required_claims`.
    /// Represents the default configuration most deployments use.
    fn tkn_meta_no_required_claims() -> TokenEntityMetadata {
        TokenEntityMetadata {
            token_id: "jti".into(),
            required_claims: HashSet::new(),
        }
    }

    /// A token with a `status` claim from an issuer that publishes no status list
    /// cannot be checked, so it is rejected, naming the list it referenced.
    #[test]
    fn rejects_status_token_from_issuer_without_status_list() {
        let keys = generate_keys();
        let iss = "https://issuer.example.com";
        let uri = "https://issuer.example.com/statuslist/1";
        let claims = json!({
            "iss": iss,
            "sub": "1234567890",
            "exp": u64::MAX,
            "status": {"status_list": {"idx": 0, "uri": uri}},
        });
        let token =
            generate_token_using_claims(&claims, &keys).expect("Should generate token using keys");

        let validator = token_validator(
            &IssClaim::new(iss),
            &tkn_meta_no_required_claims(),
            None,
            true,
            true,
        );

        let err = validator
            .validate_jwt(&token, Some(keys.decoding_key().unwrap()))
            .expect_err("the issuer has no status list to check the token against");
        assert!(
            matches!(
                &err,
                ValidateJwtError::Status(StatusCheckError::NoStatusList { uri: found })
                    if found == uri
            ),
            "the rejection must name the referenced list, got: {err:?}"
        );
    }

    /// Expired token (exp=0) is rejected even when "exp" is not in `required_claims`.
    #[test]
    fn rejects_expired_token_without_exp_in_required_claims_no_sig() {
        let keys = generate_keys();
        let iss = "127.0.0.1";

        let claims = json!({
            "iss": iss,
            "sub": "1234567890",
            "iat": 1_516_239_022,
            "exp": 0,
        });
        let token =
            generate_token_using_claims(&claims, &keys).expect("Should generate token using keys");
        let decoding_key = keys.decoding_key().unwrap();

        let validator = token_validator(
            &IssClaim::new(iss),
            &tkn_meta_no_required_claims(),
            None,
            false,
            false,
        );

        let err = validator
            .validate_jwt(&token, Some(decoding_key))
            .expect_err(
                "expired token should be rejected even when 'exp' is not in required_claims",
            );

        assert!(
            matches!(err, ValidateJwtError::ValidateJwt(ref e)
                if *e.kind() == jsonwebtoken::errors::ErrorKind::ExpiredSignature),
            "expected ExpiredSignature, got {err:?}"
        );
    }

    /// Expired token (exp=0) is rejected with signature validation when "exp" is not in `required_claims`.
    #[test]
    fn rejects_expired_token_without_exp_in_required_claims_with_sig() {
        let keys = generate_keys();
        let iss = "127.0.0.1";

        let claims = json!({
            "iss": iss,
            "sub": "1234567890",
            "iat": 1_516_239_022,
            "exp": 0,
        });
        let token =
            generate_token_using_claims(&claims, &keys).expect("Should generate token using keys");
        let decoding_key = keys.decoding_key().unwrap();

        let validator = token_validator(
            &IssClaim::new(iss),
            &tkn_meta_no_required_claims(),
            None,
            true,
            false,
        );

        let err = validator
            .validate_jwt(&token, Some(decoding_key))
            .expect_err(
                "expired token should be rejected even when 'exp' is not in required_claims",
            );

        assert!(
            matches!(err, ValidateJwtError::ValidateJwt(ref e)
                if *e.kind() == jsonwebtoken::errors::ErrorKind::ExpiredSignature),
            "expected ExpiredSignature, got {err:?}"
        );
    }

    /// Immature token (`nbf=u64::MAX`) is rejected even when "nbf" is not in `required_claims`.
    #[test]
    fn rejects_immature_token_without_nbf_in_required_claims_no_sig() {
        let keys = generate_keys();
        let iss = "127.0.0.1";

        let claims = json!({
            "iss": iss,
            "sub": "1234567890",
            "iat": 1_516_239_022,
            "nbf": u64::MAX,
        });
        let token =
            generate_token_using_claims(&claims, &keys).expect("Should generate token using keys");
        let decoding_key = keys.decoding_key().unwrap();

        let validator = token_validator(
            &IssClaim::new(iss),
            &tkn_meta_no_required_claims(),
            None,
            false,
            false,
        );

        let err = validator
            .validate_jwt(&token, Some(decoding_key))
            .expect_err(
                "immature token should be rejected even when 'nbf' is not in required_claims",
            );

        assert!(
            matches!(err, ValidateJwtError::ValidateJwt(ref e)
                if *e.kind() == jsonwebtoken::errors::ErrorKind::ImmatureSignature),
            "expected ImmatureSignature, got {err:?}"
        );
    }

    /// Immature token (`nbf=u64::MAX`) is rejected with signature validation when "nbf" is not in `required_claims`.
    #[test]
    fn rejects_immature_token_without_nbf_in_required_claims_with_sig() {
        let keys = generate_keys();
        let iss = "127.0.0.1";

        let claims = json!({
            "iss": iss,
            "sub": "1234567890",
            "iat": 1_516_239_022,
            "nbf": u64::MAX,
        });
        let token =
            generate_token_using_claims(&claims, &keys).expect("Should generate token using keys");
        let decoding_key = keys.decoding_key().unwrap();

        let validator = token_validator(
            &IssClaim::new(iss),
            &tkn_meta_no_required_claims(),
            None,
            true,
            false,
        );

        let err = validator
            .validate_jwt(&token, Some(decoding_key))
            .expect_err(
                "immature token should be rejected even when 'nbf' is not in required_claims",
            );

        assert!(
            matches!(err, ValidateJwtError::ValidateJwt(ref e)
                if *e.kind() == jsonwebtoken::errors::ErrorKind::ImmatureSignature),
            "expected ImmatureSignature, got {err:?}"
        );
    }

    /// Expired token is rejected by the multi-issuer validator when "exp" is not in `required_claims`.
    #[test]
    fn rejects_expired_token_multi_issuer_without_exp_in_required_claims() {
        let keys = generate_keys();
        let iss = "127.0.0.1";

        let claims = json!({
            "iss": iss,
            "sub": "1234567890",
            "iat": 1_516_239_022,
            "exp": 0,
        });
        let token =
            generate_token_using_claims(&claims, &keys).expect("Should generate token using keys");
        let decoding_key = keys.decoding_key().unwrap();

        let validator = token_validator(
            &IssClaim::new(iss),
            &tkn_meta_no_required_claims(),
            None,
            true,
            false,
        );

        let err = validator
            .validate_jwt(&token, Some(decoding_key))
            .expect_err("expired token should be rejected by multi-issuer validator even when 'exp' is not in required_claims");

        assert!(
            matches!(err, ValidateJwtError::ValidateJwt(ref e)
                if *e.kind() == jsonwebtoken::errors::ErrorKind::ExpiredSignature),
            "expected ExpiredSignature, got {err:?}"
        );
    }

    /// Immature token is rejected by the multi-issuer validator when "nbf" is not in `required_claims`.
    #[test]
    fn rejects_immature_token_multi_issuer_without_nbf_in_required_claims() {
        let keys = generate_keys();
        let iss = "127.0.0.1";

        let claims = json!({
            "iss": iss,
            "sub": "1234567890",
            "iat": 1_516_239_022,
            "nbf": u64::MAX,
        });
        let token =
            generate_token_using_claims(&claims, &keys).expect("Should generate token using keys");
        let decoding_key = keys.decoding_key().unwrap();

        let validator = token_validator(
            &IssClaim::new(iss),
            &tkn_meta_no_required_claims(),
            None,
            true,
            false,
        );

        let err = validator
            .validate_jwt(&token, Some(decoding_key))
            .expect_err("immature token should be rejected by multi-issuer validator even when 'nbf' is not in required_claims");

        assert!(
            matches!(err, ValidateJwtError::ValidateJwt(ref e)
                if *e.kind() == jsonwebtoken::errors::ErrorKind::ImmatureSignature),
            "expected ImmatureSignature, got {err:?}"
        );
    }

    #[tokio::test]
    async fn reject_suspended_token_from_status_list() {
        let bit_size = StatusBitSize::try_from(1u8).unwrap();
        let status_list = [0b1111_1111];

        let mut server = MockServer::new_with_defaults().await.unwrap();
        server.generate_status_list_endpoint(bit_size, &status_list, None);
        let iss = server.issuer();
        let decoding_key = server.jwt_decoding_key().unwrap();
        let mut claims = json!({
            "iss": iss,
            "sub": "1234567890",
            "name": "John Doe",
            "iat": 0,
            "nbf": 10,
            "exp": u64::MAX,
        });
        let token = server
            .generate_token_with_hs256sig(&mut claims, Some(0))
            .unwrap();

        let list_uri = server.status_list_endpoint().unwrap().to_string();
        let status_lists = Some(Arc::new(IssuerStatusList::for_test(
            &list_uri,
            StatusList {
                bit_size: 2u8.try_into().unwrap(),
                list: vec![0b1010_1010],
            },
        )));

        let validator = token_validator(&iss, &TEST_TKN_ENTITY_METADATA, status_lists, true, true);

        let err = validator
            .validate_jwt(&token, Some(decoding_key))
            .expect_err("should error because the status of the token is JwtStatus::Suspended");

        assert!(
            matches!(
                &err,
                ValidateJwtError::Status(StatusCheckError::Rejected {
                    uri,
                    idx: 0,
                    status: JwtStatus::Suspended,
                }) if *uri == list_uri
            ),
            "the token must be rejected as suspended at index 0 of its list, got: {err:?}"
        );
    }
}
