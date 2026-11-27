// This software is available under the Apache-2.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2024, Gluu, Inc.

//! The Lock access token, checked once where it is created so every transport
//! can send it without failing on it.

use std::fmt;

use reqwest::header::HeaderValue;
#[cfg(feature = "grpc")]
use tonic::metadata::{Ascii, MetadataValue};

/// The Lock access token as the `Authorization` value each transport sends.
#[derive(Clone)]
pub(crate) struct LockAccessToken {
    bearer: HeaderValue,
    /// The same `Bearer` value: tonic cannot reuse a checked [`HeaderValue`].
    #[cfg(feature = "grpc")]
    metadata: MetadataValue<Ascii>,
}

/// Why the Lock access token cannot be sent. The `http` and `tonic` errors
/// carry no more than this, so none is kept and the error can be reported twice.
/// `pub` because [`InitLockServiceError`](super::InitLockServiceError) holds it.
#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
pub enum InvalidAccessToken {
    #[error("the Lock access token cannot be sent as an HTTP Bearer header")]
    Header,
    #[cfg(feature = "grpc")]
    #[error("the Lock access token cannot be sent as gRPC metadata")]
    Metadata,
}

impl LockAccessToken {
    pub(crate) fn new(token: &str) -> Result<Self, InvalidAccessToken> {
        let value = format!("Bearer {token}");
        let mut bearer = HeaderValue::from_str(&value).map_err(|_| InvalidAccessToken::Header)?;
        bearer.set_sensitive(true);
        // tonic applies the header rule, so this fails only if the two crates diverge.
        #[cfg(feature = "grpc")]
        let metadata = {
            let mut metadata =
                MetadataValue::try_from(value).map_err(|_| InvalidAccessToken::Metadata)?;
            metadata.set_sensitive(true);
            metadata
        };
        Ok(Self {
            bearer,
            #[cfg(feature = "grpc")]
            metadata,
        })
    }

    /// `Bearer <token>`, marked sensitive. A clone shares the bytes.
    pub(crate) fn bearer(&self) -> HeaderValue {
        self.bearer.clone()
    }

    /// `Bearer <token>` as gRPC metadata, marked sensitive. A clone shares the bytes.
    #[cfg(feature = "grpc")]
    pub(crate) fn grpc_metadata(&self) -> MetadataValue<Ascii> {
        self.metadata.clone()
    }
}

impl fmt::Debug for LockAccessToken {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("LockAccessToken([REDACTED])")
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn token_sent_as_bearer() {
        let token = LockAccessToken::new("header.payload.signature")
            .expect("a JWT is a valid header value");
        assert_eq!(
            token.bearer(),
            "Bearer header.payload.signature",
            "the header should carry the token after the Bearer scheme"
        );
        assert!(
            token.bearer().is_sensitive(),
            "the header should be kept out of logs"
        );
        #[cfg(feature = "grpc")]
        assert_eq!(
            token.grpc_metadata().to_str().expect("ASCII metadata"),
            "Bearer header.payload.signature",
            "gRPC should carry the same value"
        );
    }

    #[test]
    fn token_with_control_character_is_refused() {
        for raw in ["line\nbreak", "carriage\rreturn", "nul\0byte", "del\u{7f}"] {
            let err = LockAccessToken::new(raw)
                .expect_err("a control character cannot go in a header value");
            assert_eq!(
                err,
                InvalidAccessToken::Header,
                "{raw:?} should be refused as a header value"
            );
        }
    }

    #[test]
    fn debug_is_redacted() {
        let token = LockAccessToken::new("secret.token.value").expect("valid header value");
        assert_eq!(
            format!("{token:?}"),
            "LockAccessToken([REDACTED])",
            "Debug must not print the token"
        );
    }
}
