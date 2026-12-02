// This software is available under the Apache-2.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2024, Gluu, Inc.

//! Which Lock audit streams start, decided once together with the access token,
//! so a stream never starts without a token it can send.

use std::time::Duration;

use super::access_token::{InvalidAccessToken, LockAccessToken};
use super::lock_config::{self, AuditEndpoints};
use crate::LockServiceConfig;

/// An audit stream Cedarling is configured to send and Lock Server publishes an
/// endpoint for.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(super) struct AuditStream {
    pub(super) endpoint: url::Url,
    pub(super) interval: Duration,
}

/// The audit streams to start. Each sends the Lock access token from startup.
#[derive(Debug, Default, Clone, PartialEq, Eq)]
pub(super) struct AuditPlan {
    pub(super) log: Option<AuditStream>,
    pub(super) telemetry: Option<AuditStream>,
    pub(super) health: Option<AuditStream>,
}

impl AuditPlan {
    pub(super) fn new(config: &LockServiceConfig, endpoints: &AuditEndpoints) -> Self {
        let stream = |interval: Option<Duration>, endpoint: Option<&lock_config::Url>| {
            Some(AuditStream {
                endpoint: endpoint?.0.clone(),
                interval: interval?,
            })
        };
        Self {
            log: stream(config.log_interval, endpoints.log.as_ref()),
            telemetry: stream(config.telemetry_interval, endpoints.telemetry.as_ref()),
            health: stream(config.health_interval, endpoints.health.as_ref()),
        }
    }

    fn is_empty(&self) -> bool {
        self.log.is_none() && self.telemetry.is_none() && self.health.is_none()
    }
}

/// The Lock access token, and the audit streams it starts.
#[derive(Debug)]
#[expect(
    clippy::large_enum_variant,
    reason = "built once at startup and taken apart at once"
)]
pub(super) enum LockAccess {
    /// The token can be sent; `plan` lists the audit streams to start with it.
    Sendable {
        token: LockAccessToken,
        plan: AuditPlan,
    },
    /// The token cannot be sent and no audit stream needs it, so Cedarling starts
    /// without TRACE and sends Lock Server requests without a token.
    Unsendable(InvalidAccessToken),
}

impl LockAccess {
    /// Fails when an audit stream would have to send a token that cannot be sent.
    pub(super) fn new(token: &str, plan: AuditPlan) -> Result<Self, InvalidAccessToken> {
        match LockAccessToken::new(token) {
            Ok(token) => Ok(Self::Sendable { token, plan }),
            Err(err) if plan.is_empty() => Ok(Self::Unsendable(err)),
            Err(err) => Err(err),
        }
    }

    /// Only TRACE reads the token before the audit streams take it, and WASM has no TRACE.
    #[cfg(not(target_arch = "wasm32"))]
    pub(super) fn token(&self) -> Option<&LockAccessToken> {
        match self {
            Self::Sendable { token, .. } => Some(token),
            Self::Unsendable(_) => None,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const UNSENDABLE: &str = "line\nbreak";

    fn endpoint(path: &str) -> lock_config::Url {
        lock_config::Url(
            format!("https://lock.example.org/{path}")
                .parse()
                .expect("valid url"),
        )
    }

    fn all_endpoints() -> AuditEndpoints {
        AuditEndpoints {
            log: Some(endpoint("log")),
            health: Some(endpoint("health")),
            telemetry: Some(endpoint("telemetry")),
            trace_bulk: None,
        }
    }

    #[test]
    fn plan_starts_a_stream_only_with_interval_and_endpoint() {
        let every = Some(Duration::from_secs(60));
        let config = LockServiceConfig {
            log_interval: every,
            telemetry_interval: every,
            health_interval: None,
            ..Default::default()
        };
        let endpoints = AuditEndpoints {
            telemetry: None,
            ..all_endpoints()
        };

        assert_eq!(
            AuditPlan::new(&config, &endpoints),
            AuditPlan {
                log: Some(AuditStream {
                    endpoint: endpoint("log").0,
                    interval: Duration::from_secs(60),
                }),
                telemetry: None,
                health: None,
            },
            "log has both; telemetry has no endpoint; health has no interval"
        );
    }

    #[test]
    fn sendable_token_keeps_the_plan() {
        let plan = AuditPlan {
            log: Some(AuditStream {
                endpoint: endpoint("log").0,
                interval: Duration::from_secs(60),
            }),
            ..Default::default()
        };

        let access = LockAccess::new("header.payload.signature", plan.clone())
            .expect("a JWT can be sent, so startup goes on");

        assert!(
            matches!(&access, LockAccess::Sendable { plan: kept, .. } if *kept == plan),
            "the plan should start with the token, got {access:?}"
        );
    }

    #[test]
    fn unsendable_token_without_audit_starts_without_token() {
        let access = LockAccess::new(UNSENDABLE, AuditPlan::default())
            .expect("no audit stream needs the token, so startup goes on");

        assert!(
            matches!(access, LockAccess::Unsendable(InvalidAccessToken::Header)),
            "expected Unsendable(Header), got {access:?}"
        );
    }

    #[test]
    fn unsendable_token_with_audit_fails() {
        let every = Some(Duration::from_secs(60));
        for config in [
            LockServiceConfig {
                log_interval: every,
                ..Default::default()
            },
            LockServiceConfig {
                telemetry_interval: every,
                ..Default::default()
            },
            LockServiceConfig {
                health_interval: every,
                ..Default::default()
            },
        ] {
            let plan = AuditPlan::new(&config, &all_endpoints());

            let err = LockAccess::new(UNSENDABLE, plan.clone())
                .expect_err("an audit stream cannot send the token");

            assert_eq!(
                err,
                InvalidAccessToken::Header,
                "{plan:?} should fail on the token"
            );
        }
    }
}
