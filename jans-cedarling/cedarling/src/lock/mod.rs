// This software is available under the Apache-2.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2024, Gluu, Inc.

//! # Lock Server Integration Module
//!
//! This module provides integration with the Lock Server for centralized logging and monitoring.
//! It includes support for Software Statement Assertion (SSA) JWT validation for secure client registration.
//! The module supports both REST and gRPC transport protocols for communicating with the Lock Server.
//!
//! ## Overview
//!
//! The Lock Server integration allows Cedarling to:
//! - Send authorization decision logs to a centralized Lock Server
//! - Register as a client using Dynamic Client Registration (DCR)
//! - Validate SSA JWTs for enhanced security
//! - Handle authentication and authorization with the Lock Server
//! - Choose between REST and gRPC transport protocols
//!
//! ## Architecture
//!
//! ### Components
//!
//! - **[`LockService`]**: Main service that manages communication with the Lock Server
//! - **[`LogWorker`]**: Background worker that sends logs to the Lock Server
//! - **[`LockTransport`]**: Transport protocol selection (REST or gRPC)
//! - **Transport Layer**: Abstraction for sending logs via [`RestTransport`] or [`GrpcTransport`]
//! - **SSA Validation**: Validates Software Statement Assertion JWTs
//! - **Client Registration**: Handles Dynamic Client Registration with the IDP
//!
//! ### Transport Protocols
//!
//! The module supports two transport protocols:
//!
//! - **REST**: HTTP-based transport using JSON payloads
//! - **gRPC**: Protocol Buffers-based transport (requires `grpc` feature)
//!
//! The transport is selected via [`LockServiceConfig.transport`](crate::LockServiceConfig::transport).
//! TRACE bulk requests have their own, [`TraceConfig.transport`](crate::TraceConfig::transport),
//! so moving audit data to gRPC does not move TRACE with it. Their discovered endpoint
//! comes from `govops-trace-configuration`, else from `lock-server-configuration`.
//!
//! ### Flow
//!
//! On initialization, [`LockService`] fetches the Lock Server's well-known configuration
//! and then acquires an access token using **one of two mechanisms**:
//!
//! #### Path A - Direct access token (`CEDARLING_LOCK_ACCESS_TOKEN_JWT`)
//!
//! If a pre-issued access token is supplied in `LockServiceConfig::access_token_jwt`,
//! Cedarling uses it directly. The SSA validation and DCR steps are skipped entirely.
//! Primarily intended for testing and local development to simplify the bootstrap
//! flow; may also be used in deployments where token issuance is managed externally.
//! Not available on WASM builds.
//!
//! 1. **Initialization**: [`LockService`] is created with configuration
//! 2. **Lock Config**: Fetch `.well-known/lock-server-configuration`
//! 3. **Access Token**: Use the provided `access_token_jwt` directly
//! 4. **Transport Selection**: Based on `LockTransport` config, either REST or gRPC transport is created
//! 5. **Logging**: Authorization decisions are sent to the Lock Server's audit endpoint
//!
//! #### Path B - SSA and DCR flow (`CEDARLING_LOCK_SSA_JWT`, default)
//!
//! 1. **Initialization**: [`LockService`] is created with configuration
//! 2. **Lock Config**: Fetch `.well-known/lock-server-configuration`
//! 3. **SSA Validation**: If SSA JWT is provided, it's validated against the IDP's JWKS
//! 4. **Client Registration**: DCR request is sent to the IDP (with SSA JWT if available)
//! 5. **Access Token**: Client credentials are obtained for Lock Server communication
//! 6. **Transport Selection**: Based on `LockTransport` config, either REST or gRPC transport is created
//! 7. **Logging**: Authorization decisions are sent to the Lock Server's audit endpoint
//!
//! When both `access_token_jwt` and `ssa_jwt` are set, Path A takes precedence and a warning is logged.
//!
//! ## SSA JWT Validation
//!
//! Software Statement Assertion (SSA) JWTs provide a secure way to register clients
//! with the Identity Provider. The SSA JWT contains claims about the software's
//! identity, permissions, and configuration.
//!
//! ### SSA JWT Structure
//!
//! The SSA JWT must contain the following claims:
//! - `software_id`: Unique identifier for the software
//! - `grant_types`: Array of `OAuth2` grant types the software can use
//! - `org_id`: Organization identifier
//! - `iss`: Issuer of the SSA JWT
//! - `software_roles`: Array of roles/permissions for the software
//! - `exp`: Expiration time
//! - `iat`: Issued at time
//! - `jti`: JWT ID (unique identifier)
//!
//! ### Validation Process
//!
//! 1. **Decode JWT**: Parse and decode the JWT structure
//! 2. **Validate Structure**: Check for required claims and correct data types
//! 3. **Fetch JWKS**: Retrieve JSON Web Key Set from the IDP
//! 4. **Find Key**: Locate the appropriate key using the JWT's `kid` header
//! 5. **Verify Signature**: Validate the JWT signature using the public key
//! 6. **Validate Claims**: Check expiration and other claims
//!
//! ## Error Handling
//!
//! The module provides comprehensive error handling for various scenarios:
//!
//! - **`InvalidSsaJwt`**: SSA JWT validation failed
//! - **`GetLockConfig`**: Failed to retrieve Lock Server configuration
//! - **`ClientRegistration`**: Failed to register client with IDP
//! - **`InitHttpClient`**: Failed to initialize HTTP client
//! - **`TransportError`**: The gRPC transport could not be built
//! - **`InvalidAccessToken`**: The access token cannot be sent as a header, and log,
//!   telemetry or health is on
//! - **`InsecureConfigUri`**: The Lock config URI uses neither https nor http to a loopback host
//!
//! ## Integration with IDP
//!
//! The Lock Server integration works with Identity Providers that support:
//!
//! - Dynamic Client Registration (RFC 7591)
//! - `OAuth2` Client Credentials flow
//! - JSON Web Key Set (JWKS) endpoint
//! - Software Statement Assertion (SSA) validation
//!
//! ### IDP Configuration
//!
//! The IDP must be configured to:
//! - Accept DCR requests with SSA JWTs
//! - Validate SSA JWT signatures and claims
//! - Issue access tokens for Lock Server communication
//! - Provide JWKS endpoint for key validation

mod access_token;
mod audit_plan;
mod govops_trace_config;
#[cfg(feature = "grpc")]
mod grpc_failure;
pub(crate) mod health_registry;
mod health_ticker;
mod lock_config;
mod log_entry;
mod log_worker;
mod register_client;
pub(crate) mod ssa_validation;
mod telemetry_ticker;
mod ticker_task;
mod trace_sink;
mod transport;
pub(crate) use transport::{AuditItem, AuditPayload};

#[cfg(feature = "grpc")]
mod proto {
    // These lints are disabled because they are triggered by the generated code
    #![allow(unreachable_pub)]
    #![allow(clippy::pedantic)]
    tonic::include_proto!("io.jans.lock.audit");
}

/// Client for Lock's `TraceService`.
#[cfg(feature = "grpc")]
mod trace_proto {
    // These lints are disabled because they are triggered by the generated code
    #![allow(unreachable_pub)]
    #![allow(clippy::pedantic)]
    tonic::include_proto!("io.jans.lock.trace");
}

use crate::app_types::{ApplicationName, PdpID};
use crate::authz::metrics::MetricsCollector;
use crate::common::issuer_utils::IssClaim;
use crate::common::retry::{Attempt, Backoff, RetryError, RetryPolicy, retry};
use crate::http::{ErrorChain, HttpClient, InitializeHttpClientError, is_secure_transport};
use crate::lock::govops_trace_config::GovOpsTraceConfig;
use crate::lock::health_registry::HealthRegistry;
use crate::lock::health_ticker::{HealthTicker, HealthTickerParams};
use crate::lock::lock_config::GetLockConfigError;
use crate::lock::telemetry_ticker::TelemetryTicker;
use crate::lock::ticker_task::TickerTask;
use crate::log::{LogWriter, LoggerWeak};
use crate::{HttpClientConfig, LockServiceConfig, LockTransport, TraceEndpoint};
#[cfg(all(test, not(target_arch = "wasm32")))]
pub(crate) use access_token::InvalidAccessToken;
use access_token::LockAccessToken;
use async_trait::async_trait;
use audit_plan::{AuditPlan, LockAccess};
use lock_config::{AuditEndpoints, LockConfig};
use log_entry::LockLogEntry;
use log_worker::AuditWorker;
use register_client::{ClientRegistrationError, TokenSource, access_token_scope, register_client};
use reqwest::Client;
use reqwest::header::{AUTHORIZATION, HeaderMap, HeaderValue};
use ssa_validation::validate_ssa_jwt;
use std::sync::Arc;
use std::time::Duration;
use tokio::sync::mpsc;
use tokio_util::sync::CancellationToken;
#[cfg(test)]
pub(crate) use trace_sink::RejectedStatus;
use trace_sink::rest::RestTraceClient;
pub(crate) use trace_sink::{
    BulkItemResult, BulkSink, DiscoverSink, PostBulkError, RequestRefusal, TraceSink,
};
use transport::{AuditKind, rest::RestTransport};

/// Where TRACE bulk requests go and the transport that carries them.
#[derive(Debug, Clone, Copy)]
pub(crate) struct TraceRoute<'a> {
    pub(crate) endpoint: &'a TraceEndpoint,
    pub(crate) transport: LockTransport,
}

/// The Lock access token Cedarling starts with.
struct AcquiredToken {
    access_token: String,
    /// What it takes to reissue the token; `None` for a pre-issued token, which
    /// cannot be reissued.
    source: Option<TokenSource>,
}

/// The base duration to wait for if an http request fails for workers.
pub(crate) const WORKER_HTTP_RETRY_DUR: Duration = Duration::from_secs(10);

#[derive(Debug)]
struct WorkerSenderAndHandle {
    tx: mpsc::Sender<AuditItem>,
    handle: crate::rt::JoinHandle<()>,
}

fn bearer_for_origin(
    origin: &url::Origin,
    token: &LockAccessToken,
    uri: &str,
) -> Option<HeaderValue> {
    let url = url::Url::parse(uri).ok()?;
    (is_secure_transport(&url) && origin.is_tuple() && url.origin() == *origin)
        .then(|| token.bearer())
}

/// Drops discovered audit endpoints the Lock access token must not be sent to.
fn drop_insecure_audit_endpoints(endpoints: &mut AuditEndpoints, logger: Option<&LoggerWeak>) {
    for (name, endpoint) in [
        ("log_endpoint", &mut endpoints.log),
        ("health_endpoint", &mut endpoints.health),
        ("telemetry_endpoint", &mut endpoints.telemetry),
    ] {
        if endpoint
            .as_ref()
            .is_some_and(|url| !is_secure_transport(&url.0))
        {
            *endpoint = None;
            logger.cloned().log_any(LockLogEntry::warn(format!(
                "ignoring the discovered Lock {name}: it must use https, or http only to a \
                 loopback host, because the Lock access token is sent to it"
            )));
        }
    }
}

/// Get lock config from the config uri endpoint, keeping only audit endpoints
/// the access token may be sent to.
async fn fetch_lock_config(
    bootstrap_conf: &LockServiceConfig,
    http_client: &HttpClient,
    logger: Option<&LoggerWeak>,
) -> Result<LockConfig, InitLockServiceError> {
    let config_uri = &bootstrap_conf.config_uri;
    // Discovery decides where the access token goes, so it must not be spoofable.
    if !is_secure_transport(config_uri) {
        return Err(InitLockServiceError::InsecureConfigUri(
            config_uri.origin().ascii_serialization(),
        ));
    }
    let mut lock_config = LockConfig::get(config_uri, http_client).await?;
    drop_insecure_audit_endpoints(&mut lock_config.audit_endpoints, logger);
    Ok(lock_config)
}

/// Stores logs in a buffer then sends them to the lock server in the background
#[cfg_attr(test, derive(Debug))]
pub(crate) struct LockService {
    log_worker: Option<WorkerSenderAndHandle>,
    telemetry_worker: Option<WorkerSenderAndHandle>,
    telemetry_ticker: Option<TickerTask>,
    health_ticker: Option<TickerTask>,
    health_registry: Option<HealthRegistry>,
    logger: Option<LoggerWeak>,
    cancel_tkn: CancellationToken,
    lock_origin: url::Origin,
    /// `None` when the token cannot be sent and no audit stream needs it; TRACE and
    /// policy store requests then go without it.
    access_token: Option<LockAccessToken>,
    /// Where TRACE records go; `None` when TRACE is off, there is no endpoint the
    /// token may go to, the gRPC client cannot be built, or the token cannot be sent.
    /// Taken once, by whoever starts the TRACE emitter.
    trace_sink: Option<TraceSinkState>,
}

impl LockService {
    /// Returns the shared health registry for registering subsystem health checks.
    pub(crate) fn health_registry(&self) -> Option<&HealthRegistry> {
        self.health_registry.as_ref()
    }

    pub(crate) fn policy_store_bearer_for(&self, uri: &str) -> Option<HeaderValue> {
        bearer_for_origin(&self.lock_origin, self.access_token.as_ref()?, uri)
    }

    pub(crate) fn take_trace_sink(&mut self) -> Option<TraceSinkState> {
        self.trace_sink.take()
    }
}

pub(crate) fn init_http_client(
    default_headers: Option<HeaderMap>,
    accept_invalid_certs: bool,
    conf: HttpClientConfig,
) -> Result<HttpClient, InitializeHttpClientError> {
    let headers = default_headers.unwrap_or_default();
    let builder = Client::builder();

    let builder = if accept_invalid_certs {
        // NOTE: WASM builds fail when calling .danger_accept_invalid_certs
        #[cfg(any(target_arch = "wasm32", target_arch = "wasm64"))]
        {
            builder.default_headers(headers)
        }

        #[cfg(not(any(target_arch = "wasm32", target_arch = "wasm64")))]
        {
            builder
                .default_headers(headers)
                .danger_accept_invalid_certs(true)
        }
    } else {
        Client::builder().default_headers(headers)
    };

    HttpClient::new_with_builder(builder, conf)
}

impl LockService {
    pub(crate) async fn new(
        pdp_id: PdpID,
        bootstrap_conf: &LockServiceConfig,
        logger: Option<LoggerWeak>,
        metrics: Arc<MetricsCollector>,
        app_name: Option<ApplicationName>,
        http_conf: HttpClientConfig,
        trace: Option<TraceRoute<'_>>,
    ) -> Result<Self, InitLockServiceError> {
        let http_client = init_http_client(None, bootstrap_conf.accept_invalid_certs, http_conf)?;

        let lock_config = fetch_lock_config(bootstrap_conf, &http_client, logger.as_ref()).await?;

        let token = Self::acquire_access_token(
            pdp_id,
            bootstrap_conf,
            &lock_config,
            #[cfg(not(target_arch = "wasm32"))]
            logger.as_ref(),
            http_conf,
            &http_client,
            access_token_scope(trace.is_some()),
        )
        .await?;
        let access = LockAccess::new(
            &token.access_token,
            AuditPlan::new(bootstrap_conf, &lock_config.audit_endpoints),
        )?;
        if let LockAccess::Unsendable(err) = &access {
            logger
                .clone()
                .log_any(LockLogEntry::warn(unsendable_token_warning(
                    *err,
                    trace.is_some(),
                )));
        }

        let discovery = TraceDiscovery {
            lock_config_uri: &bootstrap_conf.config_uri,
            lock_config_endpoint: lock_config
                .audit_endpoints
                .trace_bulk
                .as_ref()
                .map(AsRef::as_ref),
            http_client: &http_client,
        };
        let trace_sink = create_trace_sink(
            trace,
            discovery,
            access.token(),
            token.source,
            bootstrap_conf.accept_invalid_certs,
            http_conf,
            logger.as_ref(),
        )
        .await?;

        let cancel_tkn = CancellationToken::new();
        let (access_token, audit) = match access {
            LockAccess::Sendable { token, plan } => {
                let audit = start_audit(
                    plan,
                    &token,
                    AuditContext {
                        pdp_id,
                        app_name,
                        bootstrap_conf,
                        logger: logger.clone(),
                        cancel_tkn: cancel_tkn.clone(),
                        http_conf,
                    },
                )?;
                (Some(token), audit)
            },
            LockAccess::Unsendable(_) => (None, AuditTasks::default()),
        };

        let telemetry_ticker = bootstrap_conf.telemetry_interval.map(|telemetry_interval| {
            TelemetryTicker::spawn(metrics, logger.clone(), telemetry_interval)
        });

        Ok(Self {
            log_worker: audit.log_worker,
            telemetry_worker: audit.telemetry_worker,
            telemetry_ticker,
            health_ticker: audit.health_ticker,
            health_registry: audit.health_registry,
            logger,
            cancel_tkn,
            lock_origin: bootstrap_conf.config_uri.origin(),
            access_token,
            trace_sink,
        })
    }

    /// Acquire the access token used to authenticate with Lock Server endpoints.
    ///
    /// Two paths are supported:
    ///
    /// 1. **Direct token** (`access_token_jwt` is set): use it as-is, skipping SSA
    ///    validation and Dynamic Client Registration (DCR) entirely. Useful when the
    ///    token is provisioned externally.
    ///
    /// 2. **SSA and DCR flow** (default): optionally validate the SSA JWT, then perform
    ///    DCR to obtain credentials, and exchange them for an access token via the
    ///    client credentials grant.
    ///
    /// If both are set, `access_token_jwt` takes precedence and a warning is emitted.
    async fn acquire_access_token(
        pdp_id: PdpID,
        bootstrap_conf: &LockServiceConfig,
        lock_config: &LockConfig,
        #[cfg(not(target_arch = "wasm32"))] logger: Option<&LoggerWeak>,
        http_conf: HttpClientConfig,
        http_client: &HttpClient,
        scope: String,
    ) -> Result<AcquiredToken, InitLockServiceError> {
        // Direct pre-issued access token path is not supported on WASM builds.
        #[cfg(not(target_arch = "wasm32"))]
        if let Some(direct_token) = &bootstrap_conf.access_token_jwt {
            if bootstrap_conf.ssa_jwt.is_some() {
                logger.cloned().log_any(LockLogEntry::warn(
                    "Both CEDARLING_LOCK_ACCESS_TOKEN_JWT and CEDARLING_LOCK_SSA_JWT are set. \
                     CEDARLING_LOCK_ACCESS_TOKEN_JWT takes precedence; the SSA and DCR flow will \
                     be skipped."
                        .to_string(),
                ));
            }
            return Ok(AcquiredToken {
                access_token: direct_token.clone(),
                source: None,
            });
        }

        // Validate SSA JWT if provided
        if let Some(ssa_jwt) = &bootstrap_conf.ssa_jwt {
            let jwks_uri = format!(
                "{}/jans-auth/restv1/jwks",
                IssClaim::new(&lock_config.issuer_oidc_url.0.origin().ascii_serialization())
                    .as_str()
            );
            validate_ssa_jwt(ssa_jwt, &jwks_uri, http_client)
                .await
                .map_err(|e| {
                    InitLockServiceError::InvalidSsaJwt(format!("SSA JWT validation failed: {e}"))
                })?;
        }

        // Register client via DCR, obtaining an access token
        let client_creds = register_client(
            pdp_id,
            &lock_config.issuer_oidc_url,
            bootstrap_conf.ssa_jwt.as_ref(),
            bootstrap_conf.accept_invalid_certs,
            http_conf,
            scope,
        )
        .await?;

        Ok(AcquiredToken {
            access_token: client_creds.access_token,
            source: Some(client_creds.source),
        })
    }

    /// Graceful shutdown: cancels every worker and ticker, then awaits their
    /// `JoinHandle`s so the final flush of buffered audit entries completes
    /// before returning. [`Drop`] performs the same cancellation without the
    /// await. Call this when delivery of the tail of the log buffer matters.
    pub(crate) async fn shut_down(&mut self) {
        if let Some(ticker) = self.telemetry_ticker.take() {
            ticker.shut_down().await;
        }
        if let Some(ticker) = self.health_ticker.take() {
            ticker.shut_down().await;
        }

        self.cancel_tkn.cancel();
        if let Some(worker) = self.log_worker.take() {
            () = worker.handle.await_result().await;
        }
        if let Some(worker) = self.telemetry_worker.take() {
            () = worker.handle.await_result().await;
        }
    }
}

impl Drop for LockService {
    fn drop(&mut self) {
        if let Some(ticker) = &self.telemetry_ticker {
            ticker.cancel();
        }
        if let Some(ticker) = &self.health_ticker {
            ticker.cancel();
        }
        self.cancel_tkn.cancel();
    }
}

impl LockService {
    /// Queue a typed audit item for delivery to the Lock Server
    pub(crate) fn dispatch_audit(&self, mut item: AuditItem) {
        let (worker, worker_name) = match &item.payload {
            AuditPayload::Decision(_) => (self.log_worker.as_ref(), "log"),
            AuditPayload::Metric(_) => {
                let status = self
                    .health_registry
                    .as_ref()
                    .map(HealthRegistry::compute_status);
                item.status = status;
                (self.telemetry_worker.as_ref(), "telemetry")
            },
            AuditPayload::Health(_) => return,
        };

        let Some(WorkerSenderAndHandle { tx, .. }) = worker else {
            return;
        };

        if let Err(err) = tx.try_send(item) {
            self.logger.log_any(LockLogEntry::error(format!(
                "{worker_name} channel send failed (full or closed): {err}"
            )));
        }
    }
}

/// What the startup `WARN` says when the token cannot be sent: what still runs
/// without it is all an admin can act on.
fn unsendable_token_warning(err: access_token::InvalidAccessToken, trace_on: bool) -> String {
    let trace = if trace_on {
        "TRACE records will not be sent, and "
    } else {
        ""
    };
    format!(
        "{err}: {trace}requests to Lock Server, such as for the policy store, go without a token"
    )
}

/// What the audit streams share when they start.
struct AuditContext<'a> {
    pdp_id: PdpID,
    app_name: Option<ApplicationName>,
    bootstrap_conf: &'a LockServiceConfig,
    logger: Option<LoggerWeak>,
    cancel_tkn: CancellationToken,
    http_conf: HttpClientConfig,
}

/// The running audit streams; each is `None` when it is not in the plan.
#[derive(Default)]
struct AuditTasks {
    log_worker: Option<WorkerSenderAndHandle>,
    telemetry_worker: Option<WorkerSenderAndHandle>,
    health_ticker: Option<TickerTask>,
    health_registry: Option<HealthRegistry>,
}

/// Starts the planned audit streams; `token` is checked, so only building a
/// transport can fail.
fn start_audit(
    plan: AuditPlan,
    token: &LockAccessToken,
    ctx: AuditContext<'_>,
) -> Result<AuditTasks, InitLockServiceError> {
    let worker = |kind: AuditKind, interval: Duration| {
        create_worker(
            ctx.bootstrap_conf,
            kind,
            token,
            interval,
            ctx.logger.clone(),
            ctx.cancel_tkn.clone(),
            ctx.http_conf,
        )
    };
    let log_worker = plan
        .log
        .map(|stream| worker(AuditKind::Log(stream.endpoint), stream.interval))
        .transpose()?;
    let telemetry_worker = plan
        .telemetry
        .map(|stream| worker(AuditKind::Telemetry(stream.endpoint), stream.interval))
        .transpose()?;
    let (health_ticker, health_registry) = match plan.health {
        Some(stream) => {
            let registry = HealthRegistry::new();
            let ticker = create_health_ticker(
                HealthTickerParams {
                    health_url: stream.endpoint,
                    pdp_id: ctx.pdp_id,
                    app_name: ctx.app_name,
                    health_interval: stream.interval,
                    logger: ctx.logger.clone(),
                    registry: registry.clone(),
                },
                ctx.bootstrap_conf,
                token,
                ctx.http_conf,
            )?;
            (Some(ticker), Some(registry))
        },
        None => (None, None),
    };
    Ok(AuditTasks {
        log_worker,
        telemetry_worker,
        health_ticker,
        health_registry,
    })
}

fn create_worker(
    bootstrap_conf: &LockServiceConfig,
    audit_kind: AuditKind,
    access_token: &LockAccessToken,
    audit_interval: Duration,
    logger: Option<LoggerWeak>,
    cancel_tkn: CancellationToken,
    http_conf: HttpClientConfig,
) -> Result<WorkerSenderAndHandle, InitLockServiceError> {
    let (tx, rx) = mpsc::channel::<AuditItem>(bootstrap_conf.log_channel_capacity.into());

    match bootstrap_conf.transport {
        LockTransport::Rest => {
            // Build a default http client that already has the access_token in the headers
            let mut headers = HeaderMap::new();
            headers.insert(AUTHORIZATION, access_token.bearer());

            let http_client = init_http_client(
                Some(headers),
                bootstrap_conf.accept_invalid_certs,
                http_conf,
            )?;

            let transport = Arc::new(RestTransport::new(http_client, logger.clone()));

            let mut worker = AuditWorker::new(
                audit_interval,
                transport,
                audit_kind,
                logger,
                bootstrap_conf.log_max_retries,
                WORKER_HTTP_RETRY_DUR,
            );
            let handle = crate::rt::spawn_task(async move { worker.run(rx, cancel_tkn).await });

            Ok(WorkerSenderAndHandle { tx, handle })
        },
        #[cfg(feature = "grpc")]
        LockTransport::Grpc => {
            use transport::grpc::GrpcTransport;

            let transport = Arc::new(GrpcTransport::new(
                audit_kind.url().origin().ascii_serialization(),
                access_token,
                logger.clone(),
            )?);

            let mut worker = AuditWorker::new(
                audit_interval,
                transport,
                audit_kind,
                logger,
                bootstrap_conf.log_max_retries,
                WORKER_HTTP_RETRY_DUR,
            );

            let handle = crate::rt::spawn_task(async move { worker.run(rx, cancel_tkn).await });

            Ok(WorkerSenderAndHandle { tx, handle })
        },
    }
}

fn create_health_ticker(
    params: HealthTickerParams,
    bootstrap_conf: &LockServiceConfig,
    access_token: &LockAccessToken,
    http_conf: HttpClientConfig,
) -> Result<TickerTask, InitLockServiceError> {
    match bootstrap_conf.transport {
        LockTransport::Rest => {
            let mut headers = HeaderMap::new();
            headers.insert(AUTHORIZATION, access_token.bearer());

            let http_client = init_http_client(
                Some(headers),
                bootstrap_conf.accept_invalid_certs,
                http_conf,
            )?;

            let transport = Arc::new(RestTransport::new(http_client, params.logger.clone()));

            Ok(HealthTicker::spawn(transport, params))
        },
        #[cfg(feature = "grpc")]
        LockTransport::Grpc => {
            use transport::grpc::GrpcTransport;

            let transport = Arc::new(GrpcTransport::new(
                params.health_url.origin().ascii_serialization(),
                access_token,
                params.logger.clone(),
            )?);

            Ok(HealthTicker::spawn(transport, params))
        },
    }
}

#[derive(Debug, thiserror::Error)]
pub enum InitLockServiceError {
    #[error("init http lock client: {0}")]
    InitHttpClient(#[from] InitializeHttpClientError),
    #[error("the provided CEDARLING_LOCK_SSA_JWT is either malformed or expired: {0}")]
    InvalidSsaJwt(String),
    #[error(
        "failed to GET lock server config from the `.well-known/lock-server-configuration` endpoint: {0}"
    )]
    GetLockConfig(#[from] GetLockConfigError),
    #[error("failed to dynamically register client for the Lock server's auth: {0}")]
    ClientRegistration(#[from] ClientRegistrationError),
    #[error("transport error: {0}")]
    TransportError(#[from] transport::TransportError),
    #[error(transparent)]
    InvalidAccessToken(#[from] access_token::InvalidAccessToken),
    #[error("the Lock config URI on '{0}' must use https, or http only to a loopback host")]
    InsecureConfigUri(String),
}

/// Where a discovered TRACE endpoint comes from.
struct TraceDiscovery<'a> {
    lock_config_uri: &'a url::Url,
    /// `trace_bulk_endpoint` of `lock-server-configuration`, the fallback.
    lock_config_endpoint: Option<&'a url::Url>,
    http_client: &'a HttpClient,
}

impl TraceDiscovery<'_> {
    /// Reads `govops-trace-configuration` only here: an explicit endpoint needs no
    /// document Lock may not serve.
    async fn endpoint(&self) -> Result<trace_sink::TraceTarget, trace_sink::NoTraceEndpoint> {
        let govops = GovOpsTraceConfig::get(self.lock_config_uri, self.http_client).await;
        trace_sink::discovered_trace_endpoint(
            govops,
            self.lock_config_endpoint,
            &self.lock_config_uri.origin(),
        )
    }
}

/// Where TRACE records go once Cedarling has started.
pub(crate) enum TraceSinkState {
    Ready(Arc<TraceSink>),
    /// `govops-trace-configuration` failed in a way that may clear, so it is read
    /// again in the background.
    Pending(Box<PendingTraceSink>),
}

#[cfg(test)]
impl std::fmt::Debug for TraceSinkState {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Ready(sink) => f.debug_tuple("Ready").field(sink).finish(),
            Self::Pending(_) => f.write_str("Pending"),
        }
    }
}

/// The TRACE sink, or the discovery that finds it; `None` when TRACE is off,
/// when the token cannot be sent (`LockService::new` already warned), or with a
/// warning when there is no endpoint the Lock token may go to: Cedarling still
/// decides, and each decision reports that no record was sent.
async fn create_trace_sink(
    trace: Option<TraceRoute<'_>>,
    discovery: TraceDiscovery<'_>,
    access_token: Option<&LockAccessToken>,
    source: Option<TokenSource>,
    accept_invalid_certs: bool,
    http_conf: HttpClientConfig,
    logger: Option<&LoggerWeak>,
) -> Result<Option<TraceSinkState>, InitializeHttpClientError> {
    let Some(TraceRoute {
        endpoint,
        transport,
    }) = trace
    else {
        return Ok(None);
    };
    // `LockService::new` already warned that the token cannot be sent.
    let Some(token) = access_token.cloned() else {
        return Ok(None);
    };
    let warn_with_cause = |reason: &(dyn std::error::Error + 'static)| {
        logger
            .cloned()
            .log_any(LockLogEntry::warn(ErrorChain(reason).to_string()));
    };
    let target = match endpoint {
        TraceEndpoint::Url(_) => {
            trace_sink::resolve_trace_endpoint(endpoint, None).map(|url| trace_sink::TraceTarget {
                url,
                fallback_warning: None,
            })
        },
        TraceEndpoint::Discovered => discovery.endpoint().await,
    };
    let setup = TraceSinkSetup {
        transport,
        token,
        source,
        accept_invalid_certs,
        http_conf,
    };
    match target {
        Ok(target) => {
            if let Some(warning) = &target.fallback_warning {
                warn_with_cause(warning);
            }
            let sink = start_trace_sink(setup, target.url, logger)?;
            Ok(sink.map(TraceSinkState::Ready))
        },
        Err(reason @ trace_sink::NoTraceEndpoint::Unavailable { .. }) => {
            warn_with_cause(&reason);
            Ok(Some(TraceSinkState::Pending(Box::new(PendingTraceSink {
                lock_config_uri: discovery.lock_config_uri.clone(),
                http_client: discovery.http_client.clone(),
                setup,
                logger: logger.cloned(),
            }))))
        },
        Err(reason) => {
            warn_with_cause(&reason);
            Ok(None)
        },
    }
}

/// Builds the sink for a checked endpoint and logs what the admin should know;
/// `None` when the gRPC client cannot be built, which is warned.
fn start_trace_sink(
    setup: TraceSinkSetup,
    endpoint: url::Url,
    #[cfg_attr(
        not(feature = "grpc"),
        expect(unused_variables, reason = "only the gRPC client has warnings to log")
    )]
    logger: Option<&LoggerWeak>,
) -> Result<Option<Arc<TraceSink>>, InitializeHttpClientError> {
    #[cfg(feature = "grpc")]
    if setup.transport == LockTransport::Grpc && setup.accept_invalid_certs {
        logger.cloned().log_any(LockLogEntry::warn(
            "CEDARLING_LOCK_ACCEPT_INVALID_CERTS does not apply to TRACE over gRPC: the Lock \
             Server certificate is verified"
                .to_string(),
        ));
    }
    match setup.build(endpoint) {
        Ok(sink) => Ok(Some(sink)),
        Err(BuildTraceSinkError::HttpClient(err)) => Err(err),
        #[cfg(feature = "grpc")]
        Err(BuildTraceSinkError::GrpcClient(err)) => {
            logger.cloned().log_any(LockLogEntry::warn(format!(
                "{}: TRACE records will not be sent",
                ErrorChain(&err)
            )));
            Ok(None)
        },
    }
}

/// Rediscovery has no attempt limit, so a zero `CEDARLING_HTTP_REQUEST_RETRY_DELAY`
/// must still leave a pause between requests to a Lock Server that is down.
const MIN_REDISCOVERY_DELAY: Duration = Duration::from_secs(1);

/// Reads `govops-trace-configuration` again until it publishes an endpoint, or
/// until Lock answers that it has none.
pub(crate) struct PendingTraceSink {
    lock_config_uri: url::Url,
    http_client: HttpClient,
    setup: TraceSinkSetup,
    logger: Option<LoggerWeak>,
}

#[cfg_attr(not(any(target_arch = "wasm32", target_arch = "wasm64")), async_trait)]
#[cfg_attr(any(target_arch = "wasm32", target_arch = "wasm64"), async_trait(?Send))]
impl DiscoverSink for PendingTraceSink {
    /// Waits as the HTTP client does between retries, up to a few minutes, with no
    /// attempt limit: the outage may last any time, and each try is one GET.
    async fn discover(self: Box<Self>) -> Option<Arc<dyn BulkSink>> {
        let origin = self.lock_config_uri.origin();
        let policy = RetryPolicy {
            backoff: Backoff::exponential(
                self.setup.http_conf.retry_delay.max(MIN_REDISCOVERY_DELAY),
            )
            .jittered(),
            max_retries: u32::MAX,
        };
        let found = retry(policy, || async {
            let govops = GovOpsTraceConfig::get(&self.lock_config_uri, &self.http_client).await;
            match trace_sink::discovered_trace_endpoint(govops, None, &origin) {
                Ok(target) => Attempt::Done(target.url),
                Err(reason @ trace_sink::NoTraceEndpoint::Unavailable { .. }) => {
                    // The startup WARN says discovery continues; each try says why it failed.
                    self.logger
                        .clone()
                        .log_any(LockLogEntry::debug(ErrorChain(&reason).to_string()));
                    Attempt::Retryable {
                        error: reason,
                        wait_at_least: None,
                    }
                },
                Err(reason) => Attempt::Final(reason),
            }
        })
        .await;
        let logger = self.logger.as_ref();
        let endpoint = match found {
            Ok(endpoint) => endpoint,
            Err(RetryError::Final(reason) | RetryError::RetriesExhausted { last: reason, .. }) => {
                logger
                    .cloned()
                    .log_any(LockLogEntry::warn(ErrorChain(&reason).to_string()));
                return None;
            },
        };
        let sink = match start_trace_sink(self.setup, endpoint, logger) {
            Ok(sink) => sink?,
            Err(err) => {
                logger.cloned().log_any(LockLogEntry::warn(format!(
                    "{}: TRACE records will not be sent",
                    ErrorChain(&err)
                )));
                return None;
            },
        };
        logger.cloned().log_any(LockLogEntry::info(format!(
            "govops-trace-configuration on {} can be read now and publishes \
             trace_bulk_endpoint: TRACE records of decisions from now on are sent",
            origin.ascii_serialization()
        )));
        Some(sink)
    }
}

/// What a TRACE sink is built from besides its endpoint, so the endpoint can be
/// chosen at startup or found later.
struct TraceSinkSetup {
    transport: LockTransport,
    token: LockAccessToken,
    /// `None` when the token was given as is and cannot be reissued.
    source: Option<TokenSource>,
    accept_invalid_certs: bool,
    http_conf: HttpClientConfig,
}

/// Why a TRACE sink could not be built for an endpoint already checked.
#[derive(Debug, thiserror::Error)]
enum BuildTraceSinkError {
    #[error(transparent)]
    HttpClient(#[from] InitializeHttpClientError),
    #[cfg(feature = "grpc")]
    #[error("the TRACE gRPC client cannot be built")]
    GrpcClient(#[source] trace_sink::grpc::GrpcTraceClientError),
}

impl TraceSinkSetup {
    fn build(self, endpoint: url::Url) -> Result<Arc<TraceSink>, BuildTraceSinkError> {
        // One client, so REST bulk requests and token reissues share a pool.
        let http = init_http_client(None, self.accept_invalid_certs, self.http_conf)?;
        let channel = match self.transport {
            LockTransport::Rest => {
                trace_sink::TraceChannel::Rest(RestTraceClient::new(endpoint, http.clone()))
            },
            #[cfg(feature = "grpc")]
            LockTransport::Grpc => trace_sink::TraceChannel::Grpc(
                trace_sink::grpc::GrpcTraceClient::new(&endpoint, &self.http_conf)
                    .map_err(BuildTraceSinkError::GrpcClient)?,
            ),
        };
        Ok(Arc::new(TraceSink {
            channel,
            http,
            token: tokio::sync::RwLock::new(self.token),
            source: self.source,
        }))
    }
}

#[cfg(test)]
mod test {
    use super::*;
    use crate::authz::metrics::MetricsMode;
    use crate::{
        LogLevel, TraceEndpoint,
        lock::{register_client::DCR_SCOPE, transport::test_utils::sample_log_item},
    };
    use jsonwebtoken::{EncodingKey, Header, encode};
    use mockito::{Mock, Server, ServerGuard};
    use serde_json::json;
    use std::time::Duration;
    use tokio::time::sleep;

    impl LockService {
        /// The sink, when Lock published its endpoint at startup.
        fn ready_trace_sink(&self) -> Option<Arc<TraceSink>> {
            match &self.trace_sink {
                Some(TraceSinkState::Ready(sink)) => Some(Arc::clone(sink)),
                Some(TraceSinkState::Pending(_)) | None => None,
            }
        }
    }

    fn generate_test_jwt() -> String {
        let mut header = Header::new(jsonwebtoken::Algorithm::HS256);
        header.kid = Some("test-kid".to_string());
        let claims = json!({
            "software_id": "test_software",
            "grant_types": ["client_credentials"],
            "org_id": "test_org",
            "iss": "https://test.issuer.com",
            "software_roles": ["cedarling"],
            "exp": 9_999_999_999_u64,
            "iat": 1_111_111_111_u64,
            "jti": "test-jti-123"
        });
        encode(
            &header,
            &claims,
            &EncodingKey::from_secret(b"test-key").unwrap(),
        )
        .unwrap()
    }

    #[tokio::test]
    async fn test_lock_service() {
        let pdp_id = PdpID::new();
        let ssa_jwt = generate_test_jwt();

        let mut mock_idp_server = Server::new_async().await;
        let mut mock_lock_server = Server::new_async().await;

        let MockedLockConfig {
            uri: lock_config_uri,
            mock: lock_config_endpoint,
        } = mock_lock_config_endpoint(&mut mock_lock_server, &mock_idp_server);
        let oidc_endpoint = mock_oidc_endpoint(&mut mock_idp_server);
        let jwks_endpoint = mock_jwks_endpoint(&mut mock_idp_server);
        let dcr_endpoint = mock_dcr_endpoint(&mut mock_idp_server, pdp_id, &ssa_jwt);
        let token_endpoint = mock_token_endpoint(&mut mock_idp_server);
        let log_endpoint = mock_log_endpoint(&mut mock_lock_server);

        let config = LockServiceConfig {
            config_uri: lock_config_uri,
            dynamic_config: false,
            ssa_jwt: Some(ssa_jwt),
            log_interval: Some(Duration::from_millis(100)),
            health_interval: None,
            telemetry_interval: None,
            listen_sse: false,
            log_level: LogLevel::TRACE,
            accept_invalid_certs: true, // Allow invalid certs for testing
            transport: LockTransport::Rest,
            ..Default::default()
        };

        // Test startup
        let metrics = Arc::new(MetricsCollector::new(MetricsMode::Local));
        let logger = LockService::new(
            pdp_id,
            &config,
            None,
            metrics,
            None,
            HttpClientConfig::default(),
            None,
        )
        .await
        .expect("build lock logger");
        lock_config_endpoint.assert();
        oidc_endpoint.assert();
        jwks_endpoint.assert();
        dcr_endpoint.assert();
        token_endpoint.assert();

        // Test if logs are getting sent
        logger.dispatch_audit(sample_log_item());

        // Sleep until the logs are sent
        sleep(Duration::from_secs(1)).await;

        // Check if logs were sent
        log_endpoint.assert();
    }

    #[tokio::test]
    async fn test_lock_service_without_ssa() {
        let pdp_id = PdpID::new();

        let mut mock_idp_server = Server::new_async().await;
        let mut mock_lock_server = Server::new_async().await;

        let MockedLockConfig {
            uri: lock_config_uri,
            mock: lock_config_endpoint,
        } = mock_lock_config_endpoint(&mut mock_lock_server, &mock_idp_server);
        let oidc_endpoint = mock_oidc_endpoint(&mut mock_idp_server);
        let dcr_endpoint = mock_dcr_endpoint_without_ssa(&mut mock_idp_server, pdp_id);
        let token_endpoint = mock_token_endpoint(&mut mock_idp_server);
        let log_endpoint = mock_log_endpoint(&mut mock_lock_server);

        let config = LockServiceConfig {
            config_uri: lock_config_uri,
            dynamic_config: false,
            ssa_jwt: None,
            log_interval: Some(Duration::from_millis(100)),
            health_interval: None,
            telemetry_interval: None,
            listen_sse: false,
            log_level: LogLevel::TRACE,
            accept_invalid_certs: false,
            transport: LockTransport::Rest,
            ..Default::default()
        };

        // Test startup without SSA
        let metrics = Arc::new(MetricsCollector::new(MetricsMode::Local));
        let logger = LockService::new(
            pdp_id,
            &config,
            None,
            metrics,
            None,
            HttpClientConfig::default(),
            None,
        )
        .await
        .expect("build lock logger");
        lock_config_endpoint.assert();
        oidc_endpoint.assert();
        dcr_endpoint.assert();
        token_endpoint.assert();

        // Test if logs are getting sent
        logger.dispatch_audit(sample_log_item());

        // Sleep until the logs are sent
        sleep(Duration::from_secs(1)).await;

        // Check if logs were sent
        log_endpoint.assert();
    }

    #[test]
    fn test_policy_store_bearer_only_for_lock_origin() {
        let origin =
            url::Url::parse("https://lock.example.org/.well-known/lock-server-configuration")
                .expect("valid url")
                .origin();
        let token = LockAccessToken::new("lock.access.token").expect("valid header value");

        assert_eq!(
            bearer_for_origin(
                &origin,
                &token,
                "https://lock.example.org/jans-lock/api/v1/policy/abc"
            ),
            Some(token.bearer()),
            "same https origin should receive the token"
        );
        assert_eq!(
            bearer_for_origin(
                &origin,
                &token,
                "https://github.com/org/repo/releases/download/v1/store.cjar"
            ),
            None,
            "other hosts must not receive the token"
        );
        assert_eq!(
            bearer_for_origin(
                &origin,
                &token,
                "http://lock.example.org/jans-lock/api/v1/policy/abc"
            ),
            None,
            "a different scheme is a different origin"
        );
        assert_eq!(
            bearer_for_origin(
                &origin,
                &token,
                "https://lock.example.org:8443/jans-lock/api/v1/policy/abc"
            ),
            None,
            "a different port is a different origin"
        );
        assert_eq!(
            bearer_for_origin(&origin, &token, "not a url"),
            None,
            "unparsable URIs must not receive the token"
        );
    }

    #[tokio::test]
    async fn plain_http_lock_config_uri_is_rejected_before_fetching() {
        let config = LockServiceConfig {
            config_uri: url::Url::parse(
                "http://lock.invalid/.well-known/lock-server-configuration",
            )
            .expect("valid URL"),
            ..Default::default()
        };
        let http_client =
            HttpClient::new(HttpClientConfig::default()).expect("http client should be built");

        let err = fetch_lock_config(&config, &http_client, None)
            .await
            .expect_err("plain http to a non-loopback host must be rejected");

        assert!(
            matches!(&err, InitLockServiceError::InsecureConfigUri(origin) if origin == "http://lock.invalid"),
            "discovery over plain http must fail with InsecureConfigUri naming the origin, got: {err:?}"
        );
    }

    #[tokio::test]
    async fn discovered_insecure_audit_endpoints_are_dropped() {
        let mut lock_server = Server::new_async().await;
        let config_mock = lock_server
            .mock("GET", "/.well-known/lock-server-configuration")
            .with_body(
                json!({
                    "version": "1.0",
                    "issuer": lock_server.url(),
                    "audit": {
                        "log_endpoint": "http://lock.example.com/log",
                        "health_endpoint": "https://lock.example.com/health",
                        "telemetry_endpoint": format!("{}/telemetry", lock_server.url()),
                    },
                })
                .to_string(),
            )
            .create_async()
            .await;
        let config = LockServiceConfig {
            config_uri: url::Url::parse(&format!(
                "{}/.well-known/lock-server-configuration",
                lock_server.url()
            ))
            .expect("valid URL"),
            ..Default::default()
        };
        let http_client =
            HttpClient::new(HttpClientConfig::default()).expect("http client should be built");

        let lock_config = fetch_lock_config(&config, &http_client, None)
            .await
            .expect("a loopback http config URI must be fetched");

        config_mock.assert_async().await;
        let endpoints = lock_config.audit_endpoints;
        assert!(
            endpoints.log.is_none(),
            "a plain http endpoint on a non-loopback host must not receive the access token"
        );
        assert!(endpoints.health.is_some(), "an https endpoint must be kept");
        assert!(
            endpoints.telemetry.is_some(),
            "a plain http endpoint on a loopback host must be kept for local development"
        );
    }

    #[test]
    fn test_policy_store_bearer_requires_https_except_loopback() {
        let token = LockAccessToken::new("lock.access.token").expect("valid header value");
        let plain_origin =
            url::Url::parse("http://lock.example.org/.well-known/lock-server-configuration")
                .expect("valid url")
                .origin();
        assert_eq!(
            bearer_for_origin(
                &plain_origin,
                &token,
                "http://lock.example.org/jans-lock/api/v1/policy/abc"
            ),
            None,
            "plaintext HTTP to a non-loopback host must not carry the token"
        );

        let loopback_origin =
            url::Url::parse("http://127.0.0.1:8080/.well-known/lock-server-configuration")
                .expect("valid url")
                .origin();
        assert_eq!(
            bearer_for_origin(
                &loopback_origin,
                &token,
                "http://127.0.0.1:8080/jans-lock/api/v1/policy/abc"
            ),
            Some(token.bearer()),
            "plaintext HTTP to a loopback Lock Server is allowed for local development"
        );
    }

    #[tokio::test]
    async fn test_lock_service_invalid_ssa() {
        let pdp_id = PdpID::new();
        let invalid_ssa_jwt = "invalid.jwt.token";

        let mock_idp_server = Server::new_async().await;
        let mut mock_lock_server = Server::new_async().await;

        let MockedLockConfig {
            uri: lock_config_uri,
            ..
        } = mock_lock_config_endpoint(&mut mock_lock_server, &mock_idp_server);

        let config = LockServiceConfig {
            config_uri: lock_config_uri,
            dynamic_config: false,
            ssa_jwt: Some(invalid_ssa_jwt.to_string()),
            log_interval: Some(Duration::from_millis(100)),
            health_interval: None,
            telemetry_interval: None,
            listen_sse: false,
            log_level: LogLevel::TRACE,
            accept_invalid_certs: false,
            transport: LockTransport::Rest,
            ..Default::default()
        };

        // Test startup with invalid SSA should fail
        let metrics = Arc::new(MetricsCollector::new(MetricsMode::Local));
        let result = LockService::new(
            pdp_id,
            &config,
            None,
            metrics,
            None,
            HttpClientConfig::default(),
            None,
        )
        .await;
        assert!(result.is_err());
        assert!(matches!(
            result.unwrap_err(),
            InitLockServiceError::InvalidSsaJwt(_)
        ));
    }

    /// Tests that when `access_token_jwt` is set the SSA and DCR flow is entirely bypassed:
    /// the IDP's JWKS, OIDC, DCR, and token endpoints must NOT be called.
    #[cfg(not(target_arch = "wasm32"))]
    #[tokio::test]
    async fn test_lock_service_with_direct_access_token() {
        let pdp_id = PdpID::new();
        let direct_access_token = "some.pre.issued.access.token"; // # gitleaks:allow

        let mut mock_idp_server = Server::new_async().await;
        let mut mock_lock_server = Server::new_async().await;

        let MockedLockConfig {
            uri: lock_config_uri,
            mock: lock_config_endpoint,
        } = mock_lock_config_endpoint(&mut mock_lock_server, &mock_idp_server);
        let log_endpoint = mock_log_endpoint(&mut mock_lock_server);

        // These endpoints must NOT be called when access_token_jwt is provided
        let oidc_endpoint = mock_idp_server
            .mock("GET", "/.well-known/openid-configuration")
            .expect(0)
            .create();
        let dcr_endpoint = mock_idp_server
            .mock("POST", "/jans-auth/restv1/register")
            .expect(0)
            .create();
        let token_endpoint = mock_idp_server
            .mock("POST", "/jans-auth/restv1/token")
            .expect(0)
            .create();

        let config = LockServiceConfig {
            config_uri: lock_config_uri,
            dynamic_config: false,
            ssa_jwt: None,
            access_token_jwt: Some(direct_access_token.to_string()),
            log_interval: Some(Duration::from_millis(100)),
            health_interval: None,
            telemetry_interval: None,
            listen_sse: false,
            log_level: LogLevel::TRACE,
            accept_invalid_certs: false,
            transport: LockTransport::Rest,
            ..Default::default()
        };

        let metrics = Arc::new(MetricsCollector::new(MetricsMode::Local));
        let lock_svc = LockService::new(
            pdp_id,
            &config,
            None,
            metrics,
            None,
            HttpClientConfig::default(),
            None,
        )
        .await
        .expect("build lock service with direct access token");

        lock_config_endpoint.assert();
        // DCR/token flow must not have been triggered
        oidc_endpoint.assert();
        dcr_endpoint.assert();
        token_endpoint.assert();

        // Send a log entry and confirm it reaches the Lock Server
        lock_svc.dispatch_audit(sample_log_item());

        sleep(Duration::from_secs(1)).await;
        log_endpoint.assert();
    }

    /// Tests that when both `access_token_jwt` and `ssa_jwt` are set,
    /// `access_token_jwt` wins and the SSA/DCR flow is skipped.
    #[cfg(not(target_arch = "wasm32"))]
    #[tokio::test]
    async fn test_lock_service_access_token_takes_precedence_over_ssa() {
        let pdp_id = PdpID::new();
        let direct_access_token = "some.pre.issued.access.token"; // # gitleaks:allow
        // An SSA JWT is provided but should be ignored
        let ssa_jwt = "some.ssa.jwt.that.should.be.ignored";

        let mut mock_idp_server = Server::new_async().await;
        let mut mock_lock_server = Server::new_async().await;

        let MockedLockConfig {
            uri: lock_config_uri,
            mock: lock_config_endpoint,
        } = mock_lock_config_endpoint(&mut mock_lock_server, &mock_idp_server);

        // DCR / token endpoints must NOT be called
        let oidc_endpoint = mock_idp_server
            .mock("GET", "/.well-known/openid-configuration")
            .expect(0)
            .create();
        let dcr_endpoint = mock_idp_server
            .mock("POST", "/jans-auth/restv1/register")
            .expect(0)
            .create();
        let token_endpoint = mock_idp_server
            .mock("POST", "/jans-auth/restv1/token")
            .expect(0)
            .create();

        let config = LockServiceConfig {
            config_uri: lock_config_uri,
            dynamic_config: false,
            ssa_jwt: Some(ssa_jwt.to_string()),
            access_token_jwt: Some(direct_access_token.to_string()),
            log_interval: None,
            health_interval: None,
            telemetry_interval: None,
            listen_sse: false,
            log_level: LogLevel::TRACE,
            accept_invalid_certs: false,
            transport: LockTransport::Rest,
            ..Default::default()
        };

        let metrics = Arc::new(MetricsCollector::new(MetricsMode::Local));
        let _lock_svc = LockService::new(
            pdp_id,
            &config,
            None,
            metrics,
            None,
            HttpClientConfig::default(),
            None,
        )
        .await
        .expect("build lock service: access_token_jwt should win over ssa_jwt");

        lock_config_endpoint.assert();
        oidc_endpoint.assert();
        dcr_endpoint.assert();
        token_endpoint.assert();
    }

    /// The mocked `.well-known/lock-server-configuration` endpoint.
    struct MockedLockConfig {
        uri: url::Url,
        mock: Mock,
    }

    /// Mocks the `.well-known/lock-server-configuration` endpoint, which has no
    /// TRACE endpoints since Lock moved them to govops-trace-configuration.
    fn mock_lock_config_endpoint(
        lock_server: &mut ServerGuard,
        idp_server: &ServerGuard,
    ) -> MockedLockConfig {
        let lock_config_path = "/.well-known/lock-server-configuration";
        let lock_config_uri: url::Url = format!("{}{}", lock_server.url(), lock_config_path)
            .parse()
            .expect("a valid Url for the lock config endpoint");

        let health_endpoint = format!("{}/jans-auth/v1/audit/health", lock_server.url());
        let log_endpoint = format!("{}/jans-auth/v1/audit/log", lock_server.url());
        let telemetry_endpoint = format!("{}/jans-auth/v1/audit/telemetry", lock_server.url());
        let config_endpoint = format!("{}/jans-auth/v1/config", lock_server.url());
        let issuers_endpoint = format!("{}/jans-auth/v1/config/issuers", lock_server.url());
        let policy_endpoint = format!("{}/jans-auth/v1/config/policy", lock_server.url());
        let schema_endpoint = format!("{}/jans-auth/v1/config/schema", lock_server.url());
        let sse_endpoint = format!("{}/jans-auth/v1/sse", lock_server.url());

        let idp_config_uri: url::Url = idp_server
            .url()
            .parse()
            .expect("a valid Url for the idp oidc endpoint");
        let issuer = format!(
            "{}:{}",
            idp_config_uri.host().unwrap(),
            idp_config_uri.port().unwrap(),
        );
        let config_endpoint = lock_server
            .mock("GET", lock_config_path)
            .with_body(
                json!({
                "version": "1.0",
                "issuer": issuer,
                "audit": {
                    "log_endpoint": log_endpoint,
                    "health_endpoint": health_endpoint,
                    "telemetry_endpoint": telemetry_endpoint,
                },
                "config": {
                    "config_endpoint": config_endpoint,
                    "issuers_endpoint": issuers_endpoint,
                    "policy_endpoint": policy_endpoint,
                    "schema_endpoint": schema_endpoint,
                    "sse_endpoint": sse_endpoint
                    }
                })
                .to_string(),
            )
            .expect(1)
            .create();

        MockedLockConfig {
            uri: lock_config_uri,
            mock: config_endpoint,
        }
    }

    fn trace_bulk_url(lock_server: &ServerGuard) -> String {
        format!("{}/jans-auth/v1/audit/trace/bulk", lock_server.url())
    }

    const GOVOPS_TRACE_CONFIG_PATH: &str = "/.well-known/govops-trace-configuration";

    /// Mocks `.well-known/govops-trace-configuration`; `published` adds
    /// `trace_bulk_endpoint`, as Lock does when its TRACE is enabled.
    fn mock_govops_trace_config(lock_server: &mut ServerGuard, published: bool) -> Mock {
        let audit = if published {
            json!({ "trace_bulk_endpoint": trace_bulk_url(lock_server) })
        } else {
            json!({})
        };
        let body = json!({
            "version": "1.0",
            "issuer": lock_server.host_with_port(),
            "audit": audit,
        });
        lock_server
            .mock("GET", GOVOPS_TRACE_CONFIG_PATH)
            .with_body(body.to_string())
            .create()
    }

    /// Lock configuration with the direct access token, so no IDP is needed.
    #[cfg(not(target_arch = "wasm32"))]
    fn direct_token_config(config_uri: url::Url) -> LockServiceConfig {
        LockServiceConfig {
            config_uri,
            access_token_jwt: Some("some.pre.issued.access.token".to_string()), // # gitleaks:allow
            log_interval: None,
            health_interval: None,
            telemetry_interval: None,
            transport: LockTransport::Rest,
            ..Default::default()
        }
    }

    /// TRACE over REST to `endpoint`, as it is by default.
    #[cfg(not(target_arch = "wasm32"))]
    fn rest(endpoint: &TraceEndpoint) -> TraceRoute<'_> {
        TraceRoute {
            endpoint,
            transport: LockTransport::Rest,
        }
    }

    /// Mocks the `/token` endpoint, matching the requested scope exactly.
    fn mock_token_endpoint_with_scope(server: &mut ServerGuard, scope: &str) -> Mock {
        server
            .mock("POST", "/jans-auth/restv1/token")
            .match_body(mockito::Matcher::UrlEncoded(
                "scope".to_string(),
                scope.to_string(),
            ))
            .with_body(json!({"access_token": "some.access.token"}).to_string())
            .expect(1)
            .create()
    }

    async fn start_with_dcr(
        trace: Option<TraceRoute<'_>>,
        scope: &str,
    ) -> Result<LockService, InitLockServiceError> {
        let pdp_id = PdpID::new();
        let mut mock_idp_server = Server::new_async().await;
        let mut mock_lock_server = Server::new_async().await;
        let MockedLockConfig {
            uri: config_uri,
            mock: _config_endpoint,
        } = mock_lock_config_endpoint(&mut mock_lock_server, &mock_idp_server);
        let _govops = mock_govops_trace_config(&mut mock_lock_server, true);
        let _oidc = mock_oidc_endpoint(&mut mock_idp_server);
        let _dcr = mock_dcr_endpoint_without_ssa(&mut mock_idp_server, pdp_id);
        let token_endpoint = mock_token_endpoint_with_scope(&mut mock_idp_server, scope);
        let config = LockServiceConfig {
            config_uri,
            log_interval: None,
            health_interval: None,
            telemetry_interval: None,
            transport: LockTransport::Rest,
            ..Default::default()
        };
        let service = LockService::new(
            pdp_id,
            &config,
            None,
            Arc::new(MetricsCollector::new(MetricsMode::Local)),
            None,
            HttpClientConfig::default(),
            trace,
        )
        .await;
        token_endpoint.assert_async().await;
        service
    }

    #[cfg(not(target_arch = "wasm32"))]
    #[tokio::test]
    async fn trace_enabled_requests_trace_write() {
        let scope = format!(
            "{} https://jans.io/oauth/lock/trace.write",
            register_client::ACCESS_TKN_SCOPE
        );
        let service = start_with_dcr(Some(rest(&TraceEndpoint::Discovered)), &scope)
            .await
            .expect("Lock service with TRACE should start");
        let sink = service
            .ready_trace_sink()
            .expect("a discovered trace_bulk_endpoint should give a TRACE sink");
        assert!(
            matches!(&sink.channel, trace_sink::TraceChannel::Rest(client)
                if client.endpoint.path().ends_with("/audit/trace/bulk")),
            "the sink should post to the discovered bulk endpoint, got {:?}",
            sink.channel
        );
        assert!(
            sink.source.is_some(),
            "a DCR client can reissue its token, so the sink keeps the token source"
        );
    }

    #[tokio::test]
    async fn trace_disabled_token_request_unchanged() {
        let service = start_with_dcr(None, register_client::ACCESS_TKN_SCOPE)
            .await
            .expect("Lock service without TRACE should start");
        #[cfg(not(target_arch = "wasm32"))]
        assert!(
            service.trace_sink.is_none(),
            "without TRACE there is no TRACE sink"
        );
        let _ = service;
    }

    /// A logger keeping its entries, so a test can read the warnings.
    #[cfg(not(target_arch = "wasm32"))]
    fn memory_log() -> Arc<crate::log::LogStrategy> {
        use crate::{LogConfig, LogTtl, LogTypeConfig, MemoryLogConfig};

        Arc::new(crate::log::LogStrategy::new(
            &LogConfig {
                log_type: LogTypeConfig::Memory(MemoryLogConfig {
                    log_ttl: LogTtl::from_secs(60),
                    max_item_size: None,
                    max_items: None,
                }),
                log_level: LogLevel::DEBUG,
            },
            PdpID::new(),
            None,
        ))
    }

    #[cfg(not(target_arch = "wasm32"))]
    #[tokio::test]
    async fn insecure_trace_endpoint_warns_and_starts_without_sink() {
        use crate::log::test_support::PopLogValues;

        let mock_idp_server = Server::new_async().await;
        let mut mock_lock_server = Server::new_async().await;
        let MockedLockConfig {
            uri: config_uri,
            mock: _config_endpoint,
        } = mock_lock_config_endpoint(&mut mock_lock_server, &mock_idp_server);
        let _govops = mock_govops_trace_config(&mut mock_lock_server, true);
        let log = memory_log();
        let endpoint = TraceEndpoint::Url(
            "http://lock.example.com/audit/trace/bulk"
                .parse()
                .expect("valid URL"),
        );

        let service = LockService::new(
            PdpID::new(),
            &direct_token_config(config_uri),
            Some(Arc::downgrade(&log)),
            Arc::new(MetricsCollector::new(MetricsMode::Local)),
            None,
            HttpClientConfig::default(),
            Some(rest(&endpoint)),
        )
        .await
        .expect("a misconfigured TRACE endpoint should not stop Cedarling");

        assert!(
            service.trace_sink.is_none(),
            "the Lock token must not go over plain http to a remote host"
        );
        let warned = log.pop_log_values().iter().any(|entry| {
            entry["level"] == "WARN"
                && entry["message"].as_str().is_some_and(|msg| {
                    msg.contains("CEDARLING_TRACE_ENDPOINT on http://lock.example.com")
                })
        });
        assert!(
            warned,
            "startup should warn that the TRACE endpoint is not secure"
        );
    }

    #[cfg(not(target_arch = "wasm32"))]
    #[tokio::test]
    async fn explicit_trace_endpoint_overrides_discovery() {
        let mock_idp_server = Server::new_async().await;
        let mut mock_lock_server = Server::new_async().await;
        let MockedLockConfig {
            uri: config_uri,
            mock: _config_endpoint,
        } = mock_lock_config_endpoint(&mut mock_lock_server, &mock_idp_server);
        let govops = mock_lock_server
            .mock("GET", GOVOPS_TRACE_CONFIG_PATH)
            .expect(0)
            .create();
        let url: url::Url = "https://proxy.example.com/trace/bulk"
            .parse()
            .expect("valid URL");

        let service = LockService::new(
            PdpID::new(),
            &direct_token_config(config_uri),
            None,
            Arc::new(MetricsCollector::new(MetricsMode::Local)),
            None,
            HttpClientConfig::default(),
            Some(rest(&TraceEndpoint::Url(url.clone()))),
        )
        .await
        .expect("Lock service with an explicit TRACE endpoint should start");
        let sink = service
            .ready_trace_sink()
            .expect("an explicit endpoint should give a TRACE sink");
        assert!(
            matches!(&sink.channel, trace_sink::TraceChannel::Rest(client) if client.endpoint == url),
            "CEDARLING_TRACE_ENDPOINT should override the discovered endpoint, got {:?}",
            sink.channel
        );
        govops.assert_async().await;
    }

    #[cfg(not(target_arch = "wasm32"))]
    #[tokio::test]
    async fn discovered_without_trace_bulk_endpoint_has_no_sink() {
        use crate::log::test_support::PopLogValues;

        let mock_idp_server = Server::new_async().await;
        let mut mock_lock_server = Server::new_async().await;
        let MockedLockConfig {
            uri: config_uri,
            mock: _config_endpoint,
        } = mock_lock_config_endpoint(&mut mock_lock_server, &mock_idp_server);
        let _govops = mock_govops_trace_config(&mut mock_lock_server, false);
        let log = memory_log();

        let service = LockService::new(
            PdpID::new(),
            &direct_token_config(config_uri),
            Some(Arc::downgrade(&log)),
            Arc::new(MetricsCollector::new(MetricsMode::Local)),
            None,
            HttpClientConfig::default(),
            Some(rest(&TraceEndpoint::Discovered)),
        )
        .await
        .expect("a Lock without TRACE should not stop Cedarling");

        assert!(
            service.trace_sink.is_none(),
            "without trace_bulk_endpoint there is nowhere to send records"
        );
        let warned = log.pop_log_values().iter().any(|entry| {
            entry["level"] == "WARN"
                && entry["message"].as_str().is_some_and(|msg| {
                    msg.contains(
                        "publishes trace_bulk_endpoint neither in govops-trace-configuration nor \
                         in lock-server-configuration",
                    )
                })
        });
        assert!(
            warned,
            "startup should warn that neither document publishes trace_bulk_endpoint"
        );
    }

    /// Mocks `lock-server-configuration` as Lock Server releases before
    /// govops-trace-configuration publish it: with `trace_bulk_endpoint`.
    #[cfg(not(target_arch = "wasm32"))]
    fn mock_legacy_lock_config(lock_server: &mut ServerGuard) -> MockedLockConfig {
        let path = "/.well-known/lock-server-configuration";
        let body = json!({
            "version": "1.0",
            "issuer": lock_server.host_with_port(),
            "audit": { "trace_bulk_endpoint": legacy_trace_bulk_url(lock_server).as_str() },
        });
        let mock = lock_server
            .mock("GET", path)
            .with_body(body.to_string())
            .create();
        MockedLockConfig {
            uri: format!("{}{path}", lock_server.url())
                .parse()
                .expect("a valid Url for the lock config endpoint"),
            mock,
        }
    }

    #[cfg(not(target_arch = "wasm32"))]
    fn legacy_trace_bulk_url(lock_server: &ServerGuard) -> url::Url {
        format!("{}/jans-lock/api/v1/audit/trace/bulk", lock_server.url())
            .parse()
            .expect("a valid legacy bulk URL")
    }

    /// The REST endpoint of a started service's TRACE sink; `None` without one.
    #[cfg(not(target_arch = "wasm32"))]
    fn rest_endpoint(service: &LockService) -> Option<url::Url> {
        match &service.ready_trace_sink()?.channel {
            trace_sink::TraceChannel::Rest(client) => Some(client.endpoint.clone()),
            #[cfg(feature = "grpc")]
            trace_sink::TraceChannel::Grpc(_) => None,
        }
    }

    #[cfg(not(target_arch = "wasm32"))]
    #[tokio::test]
    async fn legacy_lock_config_endpoint_is_the_fallback() {
        use crate::log::test_support::PopLogValues;

        for (case, status, body) in [
            ("govops document missing", 404, String::new()),
            // An older Lock never serves the document, so no rediscovery starts.
            ("govops document unavailable", 503, String::new()),
            (
                "govops document without the endpoint",
                200,
                json!({ "version": "1.0", "audit": {} }).to_string(),
            ),
        ] {
            let mut mock_lock_server = Server::new_async().await;
            let MockedLockConfig {
                uri: config_uri,
                mock: _config_endpoint,
            } = mock_legacy_lock_config(&mut mock_lock_server);
            let _govops = mock_lock_server
                .mock("GET", GOVOPS_TRACE_CONFIG_PATH)
                .with_status(status)
                .with_body(body)
                .create();
            let log = memory_log();

            let service = LockService::new(
                PdpID::new(),
                &direct_token_config(config_uri),
                Some(Arc::downgrade(&log)),
                Arc::new(MetricsCollector::new(MetricsMode::Local)),
                None,
                HttpClientConfig::default(),
                Some(rest(&TraceEndpoint::Discovered)),
            )
            .await
            .expect("an older Lock Server should not stop Cedarling");

            assert_eq!(
                rest_endpoint(&service),
                Some(legacy_trace_bulk_url(&mock_lock_server)),
                "{case}: records should go to the lock-server-configuration endpoint"
            );
            let warnings: Vec<String> = log
                .pop_log_values()
                .iter()
                .filter(|entry| entry["level"] == "WARN")
                .filter_map(|entry| entry["message"].as_str().map(str::to_string))
                .collect();
            assert!(
                warnings.iter().any(|msg| {
                    msg.starts_with("using trace_bulk_endpoint from lock-server-configuration")
                }),
                "{case}: startup should warn that the old source is used, got {warnings:?}"
            );
        }
    }

    fn messages(log: &crate::log::LogStrategy, level: &str) -> Vec<String> {
        use crate::log::test_support::PopLogValues;
        log.pop_log_values()
            .iter()
            .filter(|entry| entry["level"] == level)
            .filter_map(|entry| entry["message"].as_str().map(str::to_string))
            .collect()
    }

    /// Starts Lock while govops-trace-configuration answers `503`, once, so TRACE
    /// discovery is left pending; the `503` mock is gone when this returns.
    /// `None` when startup did not leave discovery pending.
    #[cfg(not(target_arch = "wasm32"))]
    async fn pending_discovery(
        lock_server: &mut ServerGuard,
        log: &Arc<crate::log::LogStrategy>,
    ) -> Option<Box<PendingTraceSink>> {
        let idp_server = Server::new_async().await;
        let MockedLockConfig {
            uri: config_uri,
            mock: _config_endpoint,
        } = mock_lock_config_endpoint(lock_server, &idp_server);
        // A `5xx` is what `get_json` retries, as it does a browser's CORS failure.
        let outage = lock_server
            .mock("GET", GOVOPS_TRACE_CONFIG_PATH)
            .with_status(503)
            .expect(1)
            .create();

        let mut service = LockService::new(
            PdpID::new(),
            &direct_token_config(config_uri),
            Some(Arc::downgrade(log)),
            Arc::new(MetricsCollector::new(MetricsMode::Local)),
            None,
            crate::http::test_support::fast_retries(),
            Some(rest(&TraceEndpoint::Discovered)),
        )
        .await
        .expect("a failing govops document should not stop Cedarling");

        outage.assert_async().await;
        outage.remove_async().await;
        match service.take_trace_sink() {
            Some(TraceSinkState::Pending(discovery)) => Some(discovery),
            Some(TraceSinkState::Ready(_)) | None => None,
        }
    }

    #[cfg(not(target_arch = "wasm32"))]
    #[tokio::test]
    async fn failing_govops_document_is_tried_once_then_left_to_rediscovery() {
        let mut lock_server = Server::new_async().await;
        let log = memory_log();

        pending_discovery(&mut lock_server, &log)
            .await
            .expect("a 503 should leave discovery pending");

        let warnings = messages(&log, "WARN");
        assert!(
            warnings.iter().any(|msg| {
                msg.contains(
                    "TRACE records are not sent until govops-trace-configuration can be read",
                ) && msg.contains("tries again in the background")
                    && msg.contains("503")
            }),
            "startup should warn that discovery goes on, with the cause, got {warnings:?}"
        );
    }

    #[cfg(not(target_arch = "wasm32"))]
    #[tokio::test]
    async fn pending_discovery_finds_the_endpoint_once_lock_publishes_it() {
        let mut lock_server = Server::new_async().await;
        let log = memory_log();
        let discovery = pending_discovery(&mut lock_server, &log)
            .await
            .expect("a 503 should leave discovery pending");
        // A mock short of its expected hits answers first: one more `503`, then the document.
        let outage = lock_server
            .mock("GET", GOVOPS_TRACE_CONFIG_PATH)
            .with_status(503)
            .expect(1)
            .create();
        let published = mock_govops_trace_config(&mut lock_server, true).expect(1);

        let sink = discovery.discover().await;

        outage.assert_async().await;
        published.assert_async().await;
        assert!(sink.is_some(), "the published endpoint should give a sink");
        let logs = {
            use crate::log::test_support::PopLogValues;
            log.pop_log_values()
        };
        let at = |level: &str| -> Vec<String> {
            logs.iter()
                .filter(|entry| entry["level"] == level)
                .filter_map(|entry| entry["message"].as_str().map(str::to_string))
                .collect()
        };
        let debugs = at("DEBUG");
        assert!(
            debugs.iter().any(|msg| {
                msg.contains("govops-trace-configuration can be read") && msg.contains("503")
            }),
            "the failed try should be logged with its cause, got {debugs:?}"
        );
        let infos = at("INFO");
        assert!(
            infos
                .iter()
                .any(|msg| msg.contains("can be read now and publishes trace_bulk_endpoint")),
            "finding the endpoint should be logged, got {infos:?}"
        );
    }

    #[cfg(not(target_arch = "wasm32"))]
    #[tokio::test]
    async fn rediscovery_waits_between_requests_without_a_retry_delay() {
        let mut lock_server = Server::new_async().await;
        let log = memory_log();
        let mut discovery = pending_discovery(&mut lock_server, &log)
            .await
            .expect("a 503 should leave discovery pending");
        discovery.setup.http_conf.retry_delay = Duration::ZERO;
        let outage = lock_server
            .mock("GET", GOVOPS_TRACE_CONFIG_PATH)
            .with_status(503)
            .expect(1)
            .create();

        let mut discover = std::pin::pin!(discovery.discover());
        // Bounded: the first request goes out at once, so only a stalled test waits 5 s.
        let first_answered = async {
            for _ in 0..500 {
                if outage.matched_async().await {
                    return true;
                }
                crate::rt::sleep(Duration::from_millis(10)).await;
            }
            false
        };
        let first_request = tokio::select! {
            _ = &mut discover => false,
            answered = first_answered => answered,
        };
        assert!(
            first_request,
            "discovery should send one request and keep waiting"
        );

        let waiting = tokio::time::timeout(Duration::from_millis(300), &mut discover).await;

        assert!(
            waiting.is_err(),
            "discovery should still be waiting for Lock"
        );
        outage.assert_async().await;
    }

    #[cfg(not(target_arch = "wasm32"))]
    #[tokio::test]
    async fn final_govops_answer_ends_rediscovery() {
        let mut lock_server = Server::new_async().await;
        let log = memory_log();
        let discovery = pending_discovery(&mut lock_server, &log)
            .await
            .expect("a 503 should leave discovery pending");
        // Lock came back without the document: in Helm, `govopsTraceConfigEnabled` is off.
        let missing = lock_server
            .mock("GET", GOVOPS_TRACE_CONFIG_PATH)
            .with_status(404)
            .expect(1)
            .create();

        let sink = discovery.discover().await;

        missing.assert_async().await;
        assert!(sink.is_none(), "a 404 is Lock's answer, not an outage");
        let warnings = messages(&log, "WARN");
        assert!(
            warnings.iter().any(|msg| {
                msg.contains("govops-trace-configuration could not be read from Lock Server on")
                    && msg.contains("404")
            }),
            "the end of rediscovery should be warned with its cause, got {warnings:?}"
        );
    }

    #[cfg(not(target_arch = "wasm32"))]
    #[tokio::test]
    async fn missing_govops_document_warns_and_starts_without_sink() {
        use crate::log::test_support::PopLogValues;

        let mock_idp_server = Server::new_async().await;
        let mut mock_lock_server = Server::new_async().await;
        let MockedLockConfig {
            uri: config_uri,
            mock: _config_endpoint,
        } = mock_lock_config_endpoint(&mut mock_lock_server, &mock_idp_server);
        // Helm serves the govops document only when `govopsTraceConfigEnabled` is set.
        let govops = mock_lock_server
            .mock("GET", GOVOPS_TRACE_CONFIG_PATH)
            .with_status(404)
            .expect(1)
            .create();
        let log = memory_log();

        let service = LockService::new(
            PdpID::new(),
            &direct_token_config(config_uri),
            Some(Arc::downgrade(&log)),
            Arc::new(MetricsCollector::new(MetricsMode::Local)),
            None,
            HttpClientConfig::default(),
            Some(rest(&TraceEndpoint::Discovered)),
        )
        .await
        .expect("a Lock without the govops document should not stop Cedarling");

        govops.assert_async().await;
        assert!(
            service.trace_sink.is_none(),
            "without the govops document there is nowhere to send records"
        );
        let warnings: Vec<String> = log
            .pop_log_values()
            .iter()
            .filter(|entry| entry["level"] == "WARN")
            .filter_map(|entry| entry["message"].as_str().map(str::to_string))
            .collect();
        assert!(
            warnings.iter().any(|msg| {
                msg.contains("govops-trace-configuration could not be read from Lock Server on")
                    && msg.contains("404")
            }),
            "startup should warn that the govops document could not be read, with the cause, \
             got {warnings:?}"
        );
    }

    #[cfg(not(target_arch = "wasm32"))]
    #[tokio::test]
    async fn direct_access_token_has_no_token_source() {
        let mock_idp_server = Server::new_async().await;
        let mut mock_lock_server = Server::new_async().await;
        let MockedLockConfig {
            uri: config_uri,
            mock: _config_endpoint,
        } = mock_lock_config_endpoint(&mut mock_lock_server, &mock_idp_server);
        let _govops = mock_govops_trace_config(&mut mock_lock_server, true);

        let service = LockService::new(
            PdpID::new(),
            &direct_token_config(config_uri),
            None,
            Arc::new(MetricsCollector::new(MetricsMode::Local)),
            None,
            HttpClientConfig::default(),
            Some(rest(&TraceEndpoint::Discovered)),
        )
        .await
        .expect("Lock service with a direct token should start");
        let sink = service
            .ready_trace_sink()
            .expect("a discovered trace_bulk_endpoint should give a TRACE sink");
        assert!(
            sink.source.is_none(),
            "a pre-issued token cannot be reissued, so there is no token source"
        );
    }

    /// A line break, which neither a header nor gRPC metadata can carry.
    #[cfg(not(target_arch = "wasm32"))]
    const UNSENDABLE_TOKEN: &str = "some.pre.issued\naccess.token";

    /// The Lock transports this build has.
    #[cfg(not(target_arch = "wasm32"))]
    const TRANSPORTS: &[LockTransport] = &[
        LockTransport::Rest,
        #[cfg(feature = "grpc")]
        LockTransport::Grpc,
    ];

    /// A Lock audit stream that sends the token from startup.
    #[cfg(not(target_arch = "wasm32"))]
    #[derive(Debug, Clone, Copy)]
    enum AuditStream {
        Log,
        Telemetry,
        Health,
    }

    #[cfg(not(target_arch = "wasm32"))]
    impl AuditStream {
        fn enable(self, config: &mut LockServiceConfig) {
            let every = Some(Duration::from_secs(60));
            match self {
                Self::Log => config.log_interval = every,
                Self::Telemetry => config.telemetry_interval = every,
                Self::Health => config.health_interval = every,
            }
        }
    }

    #[cfg(not(target_arch = "wasm32"))]
    #[tokio::test]
    async fn unsendable_token_fails_startup_when_audit_is_on() {
        use crate::log::test_support::PopLogValues;

        for &transport in TRANSPORTS {
            for stream in [
                AuditStream::Log,
                AuditStream::Telemetry,
                AuditStream::Health,
            ] {
                let mock_idp_server = Server::new_async().await;
                let mut mock_lock_server = Server::new_async().await;
                let MockedLockConfig {
                    uri: config_uri,
                    mock: _config_endpoint,
                } = mock_lock_config_endpoint(&mut mock_lock_server, &mock_idp_server);
                let _govops = mock_govops_trace_config(&mut mock_lock_server, false);
                let mut config = LockServiceConfig {
                    access_token_jwt: Some(UNSENDABLE_TOKEN.to_string()),
                    transport,
                    ..direct_token_config(config_uri)
                };
                stream.enable(&mut config);
                let log = memory_log();

                let err = LockService::new(
                    PdpID::new(),
                    &config,
                    Some(Arc::downgrade(&log)),
                    Arc::new(MetricsCollector::new(MetricsMode::Local)),
                    None,
                    HttpClientConfig::default(),
                    Some(TraceRoute {
                        endpoint: &TraceEndpoint::Discovered,
                        transport,
                    }),
                )
                .await
                .expect_err("audit cannot send a token that is not a valid header value");
                assert!(
                    matches!(
                        err,
                        InitLockServiceError::InvalidAccessToken(InvalidAccessToken)
                    ),
                    "{stream:?} over {transport:?}: expected InvalidAccessToken, got {err:?}"
                );
                assert!(
                    !log.pop_log_values()
                        .iter()
                        .any(|entry| entry["level"] == "WARN"),
                    "{stream:?} over {transport:?}: startup fails, so it should not warn first"
                );
            }
        }
    }

    #[cfg(not(target_arch = "wasm32"))]
    #[tokio::test]
    async fn unsendable_token_without_audit_warns_once_and_starts_without_trace() {
        use crate::log::test_support::PopLogValues;

        /// TRACE as started, and the one `WARN` startup should log.
        struct Case {
            transport: Option<LockTransport>,
            warning: String,
        }

        const WITHOUT_TOKEN: &str = "requests to Lock Server, such as for the policy store, \
                                     go without a token";
        let with_trace = TRANSPORTS.iter().map(|&transport| Case {
            transport: Some(transport),
            warning: format!(
                "the Lock access token cannot be sent as an HTTP Bearer header: \
                 TRACE records will not be sent, and {WITHOUT_TOKEN}"
            ),
        });
        let without_trace = std::iter::once(Case {
            transport: None,
            warning: format!(
                "the Lock access token cannot be sent as an HTTP Bearer header: {WITHOUT_TOKEN}"
            ),
        });

        for Case { transport, warning } in with_trace.chain(without_trace) {
            let mock_idp_server = Server::new_async().await;
            let mut mock_lock_server = Server::new_async().await;
            let MockedLockConfig {
                uri: config_uri,
                mock: _config_endpoint,
            } = mock_lock_config_endpoint(&mut mock_lock_server, &mock_idp_server);
            let _govops = mock_govops_trace_config(&mut mock_lock_server, true);
            let lock_url = mock_lock_server.url();
            let config = LockServiceConfig {
                access_token_jwt: Some(UNSENDABLE_TOKEN.to_string()),
                ..direct_token_config(config_uri)
            };
            let log = memory_log();

            let service = LockService::new(
                PdpID::new(),
                &config,
                Some(Arc::downgrade(&log)),
                Arc::new(MetricsCollector::new(MetricsMode::Local)),
                None,
                HttpClientConfig::default(),
                transport.map(|transport| TraceRoute {
                    endpoint: &TraceEndpoint::Discovered,
                    transport,
                }),
            )
            .await
            .expect("no audit stream needs the token, so Cedarling should start");

            assert!(
                service.trace_sink.is_none(),
                "TRACE {transport:?} cannot send the token, so there should be no sink"
            );
            assert!(
                service
                    .policy_store_bearer_for(&format!("{lock_url}/jans-auth/v1/config/policy"))
                    .is_none(),
                "the policy store should get no bearer it cannot send"
            );
            let warnings: Vec<String> = log
                .pop_log_values()
                .iter()
                .filter(|entry| entry["level"] == "WARN")
                .filter_map(|entry| entry["message"].as_str().map(str::to_string))
                .collect();
            assert_eq!(
                warnings,
                vec![warning],
                "TRACE {transport:?}: startup should warn once, naming only what is off"
            );
        }
    }

    #[cfg(all(feature = "grpc", not(target_arch = "wasm32")))]
    async fn start_grpc_trace(
        config: &LockServiceConfig,
        endpoint: &TraceEndpoint,
        log: Option<LoggerWeak>,
    ) -> LockService {
        LockService::new(
            PdpID::new(),
            config,
            log,
            Arc::new(MetricsCollector::new(MetricsMode::Local)),
            None,
            HttpClientConfig::default(),
            Some(TraceRoute {
                endpoint,
                transport: LockTransport::Grpc,
            }),
        )
        .await
        .expect("Lock service with TRACE over gRPC should start")
    }

    #[cfg(all(feature = "grpc", not(target_arch = "wasm32")))]
    #[tokio::test]
    async fn grpc_trace_carries_discovered_and_explicit_endpoints() {
        let mock_idp_server = Server::new_async().await;
        let mut mock_lock_server = Server::new_async().await;
        let MockedLockConfig {
            uri: config_uri,
            mock: _config_endpoint,
        } = mock_lock_config_endpoint(&mut mock_lock_server, &mock_idp_server);
        let _govops = mock_govops_trace_config(&mut mock_lock_server, true);
        let config = direct_token_config(config_uri);
        let explicit = TraceEndpoint::Url(
            "https://proxy.example.com:8443/trace/bulk?key=1"
                .parse()
                .expect("valid URL"),
        );

        for endpoint in [&TraceEndpoint::Discovered, &explicit] {
            let sink = start_grpc_trace(&config, endpoint, None)
                .await
                .ready_trace_sink()
                .expect("a secure TRACE endpoint should give a TRACE sink");
            assert!(
                matches!(sink.channel, trace_sink::TraceChannel::Grpc(_)),
                "CEDARLING_TRACE_TRANSPORT=grpc should send {endpoint:?} records over gRPC"
            );
        }
    }

    #[cfg(all(feature = "grpc", not(target_arch = "wasm32")))]
    #[tokio::test]
    async fn grpc_trace_refuses_an_insecure_endpoint() {
        let mock_idp_server = Server::new_async().await;
        let mut mock_lock_server = Server::new_async().await;
        let MockedLockConfig {
            uri: config_uri,
            mock: _config_endpoint,
        } = mock_lock_config_endpoint(&mut mock_lock_server, &mock_idp_server);
        let _govops = mock_govops_trace_config(&mut mock_lock_server, true);
        let endpoint = TraceEndpoint::Url(
            "http://lock.example.com/audit/trace/bulk"
                .parse()
                .expect("valid URL"),
        );

        let service = start_grpc_trace(&direct_token_config(config_uri), &endpoint, None).await;

        assert!(
            service.trace_sink.is_none(),
            "the Lock token must not go over plaintext gRPC to a remote host"
        );
    }

    #[cfg(all(feature = "grpc", not(target_arch = "wasm32")))]
    #[tokio::test]
    async fn grpc_trace_warns_that_invalid_certificates_are_not_accepted() {
        use crate::log::test_support::PopLogValues;

        let mock_idp_server = Server::new_async().await;
        let mut mock_lock_server = Server::new_async().await;
        let MockedLockConfig {
            uri: config_uri,
            mock: _config_endpoint,
        } = mock_lock_config_endpoint(&mut mock_lock_server, &mock_idp_server);
        let _govops = mock_govops_trace_config(&mut mock_lock_server, true);
        let log = memory_log();
        let config = LockServiceConfig {
            accept_invalid_certs: true,
            ..direct_token_config(config_uri)
        };

        let service = start_grpc_trace(
            &config,
            &TraceEndpoint::Discovered,
            Some(Arc::downgrade(&log)),
        )
        .await;

        assert!(
            service.ready_trace_sink().is_some(),
            "the setting only warns; TRACE still goes, with the certificate verified"
        );
        let warned = log.pop_log_values().iter().any(|entry| {
            entry["level"] == "WARN"
                && entry["message"]
                    .as_str()
                    .is_some_and(|msg| msg.contains("CEDARLING_LOCK_ACCEPT_INVALID_CERTS"))
        });
        assert!(
            warned,
            "startup should warn that invalid certificates are not accepted over gRPC"
        );
    }

    /// Mocks the `.well-known/openid-configuration` endpoint
    fn mock_oidc_endpoint(server: &mut ServerGuard) -> Mock {
        let oidc_path = "/.well-known/openid-configuration";

        let registration_endpoint = format!("{}/jans-auth/restv1/register", server.url());
        let token_endpoint = format!("{}/jans-auth/restv1/token", server.url());
        server
            .mock("GET", oidc_path)
            .with_body(
                json!({
                    "registration_endpoint": registration_endpoint,
                    "token_endpoint": token_endpoint,
                })
                .to_string(),
            )
            .expect(1)
            .create()
    }

    /// Mocks the JWKS endpoint for SSA validation
    fn mock_jwks_endpoint(server: &mut ServerGuard) -> Mock {
        let jwks_path = "/jans-auth/restv1/jwks";

        server
            .mock("GET", jwks_path)
            .with_body(
                json!({
                    "keys": [
                        {
                            "kid": "test-kid",
                            "alg": "HS256",
                            "k": "dGVzdC1rZXk" // URL-safe base64 for "test-key" (no padding)
                        }
                    ]
                })
                .to_string(),
            )
            .expect(1)
            .create()
    }

    /// Mocks the dynamic client registration endpoint
    fn mock_dcr_endpoint(server: &mut ServerGuard, pdp_id: PdpID, ssa_jwt: &str) -> Mock {
        let dcr_path = "/jans-auth/restv1/register";

        server
            .mock("POST", dcr_path)
            .match_body(mockito::Matcher::PartialJson(json!({
                "token_endpoint_auth_method": "client_secret_basic",
                "grant_types": ["client_credentials"],
                "client_name": format!("cedarling-{}", pdp_id),
                "scope": DCR_SCOPE,
                "access_token_as_jwt": true,
                "software_statement": ssa_jwt,
            })))
            .with_body(
                json!({
                    "client_id": "some_client_id",
                    "client_secret": "some_client_secret",
                })
                .to_string(),
            )
            .expect(1)
            .create()
    }

    /// Mocks the `/token` endpoint
    fn mock_token_endpoint(server: &mut ServerGuard) -> Mock {
        let dcr_path = "/jans-auth/restv1/token";

        server
            .mock("POST", dcr_path)
            .with_body(
                json!({
                    "access_token": "some.access.token",
                })
                .to_string(),
            )
            .expect_at_least(1)
            .create()
    }

    /// Mocks the `/audit/log` endpoint
    fn mock_log_endpoint(server: &mut ServerGuard) -> Mock {
        let log_path = "/jans-auth/v1/audit/log/bulk";

        server
            .mock("POST", log_path)
            .match_body(mockito::Matcher::PartialJson(json!([{
                "creation_date": "2026-03-23T11:50:37.504Z",
                "event_time": "2026-03-23T11:50:37.504Z",
                "service": "test_app",
                "action": "Test",
                "decision_result": "ALLOW",
                "requested_resource": "Jans::Issue",
                "principal_id": "Jans::User",
            }])))
            .expect(1)
            .create()
    }

    /// Mocks the dynamic client registration endpoint without SSA
    fn mock_dcr_endpoint_without_ssa(server: &mut ServerGuard, pdp_id: PdpID) -> Mock {
        let dcr_path = "/jans-auth/restv1/register";

        server
            .mock("POST", dcr_path)
            .match_body(mockito::Matcher::PartialJson(json!({
                "token_endpoint_auth_method": "client_secret_basic",
                "grant_types": ["client_credentials"],
                "client_name": format!("cedarling-{}", pdp_id),
                "scope": DCR_SCOPE,
                "access_token_as_jwt": true,
            })))
            .with_body(
                json!({
                    "client_id": "some_client_id",
                    "client_secret": "some_client_secret",
                })
                .to_string(),
            )
            .expect(1)
            .create()
    }

    fn mock_health_endpoint(server: &mut ServerGuard) -> Mock {
        server
            .mock("POST", "/jans-auth/v1/audit/health/bulk")
            .match_body(mockito::Matcher::Any)
            .with_status(200)
            .expect_at_least(2)
            .create()
    }

    #[tokio::test]
    async fn test_lock_service_health_checks() {
        let pdp_id = PdpID::new();

        let mut mock_idp_server = Server::new_async().await;
        let mut mock_lock_server = Server::new_async().await;

        let MockedLockConfig {
            uri: lock_config_uri,
            mock: lock_config_endpoint,
        } = mock_lock_config_endpoint(&mut mock_lock_server, &mock_idp_server);
        let oidc_endpoint = mock_oidc_endpoint(&mut mock_idp_server);
        let dcr_endpoint = mock_dcr_endpoint_without_ssa(&mut mock_idp_server, pdp_id);
        let token_endpoint = mock_token_endpoint(&mut mock_idp_server);
        let health_endpoint = mock_health_endpoint(&mut mock_lock_server);

        let config = LockServiceConfig {
            config_uri: lock_config_uri,
            dynamic_config: false,
            ssa_jwt: None,
            log_interval: None,
            health_interval: Some(Duration::from_millis(100)),
            telemetry_interval: None,
            listen_sse: false,
            log_level: LogLevel::TRACE,
            accept_invalid_certs: false,
            transport: LockTransport::Rest,
            ..Default::default()
        };

        let metrics = Arc::new(MetricsCollector::new(MetricsMode::Local));
        let _lock = LockService::new(
            pdp_id,
            &config,
            None,
            metrics,
            None,
            HttpClientConfig::default(),
            None,
        )
        .await
        .expect("build lock logger");
        lock_config_endpoint.assert();
        oidc_endpoint.assert();
        dcr_endpoint.assert();
        token_endpoint.assert();

        // Wait for health checks to be sent
        sleep(Duration::from_secs(1)).await;

        health_endpoint.assert();
    }

    #[tokio::test]
    async fn test_drop_flushes_buffered_logs() {
        let pdp_id = PdpID::new();

        let mut mock_idp_server = Server::new_async().await;
        let mut mock_lock_server = Server::new_async().await;

        let MockedLockConfig {
            uri: lock_config_uri,
            ..
        } = mock_lock_config_endpoint(&mut mock_lock_server, &mock_idp_server);
        let _oidc = mock_oidc_endpoint(&mut mock_idp_server);
        let _dcr = mock_dcr_endpoint_without_ssa(&mut mock_idp_server, pdp_id);
        let _token = mock_token_endpoint(&mut mock_idp_server);
        let log_endpoint = mock_log_endpoint(&mut mock_lock_server);

        // Interval far longer than the test: the only way the entry reaches
        // the server is the flush triggered by Drop's cancellation.
        let config = LockServiceConfig {
            config_uri: lock_config_uri,
            dynamic_config: false,
            ssa_jwt: None,
            log_interval: Some(Duration::from_secs(3600)),
            health_interval: None,
            telemetry_interval: None,
            listen_sse: false,
            log_level: LogLevel::TRACE,
            accept_invalid_certs: false,
            transport: LockTransport::Rest,
            ..Default::default()
        };

        let metrics = Arc::new(MetricsCollector::new(MetricsMode::Local));
        let lock_service = LockService::new(
            pdp_id,
            &config,
            None,
            metrics,
            None,
            HttpClientConfig::default(),
            None,
        )
        .await
        .expect("build lock service");

        lock_service.dispatch_audit(sample_log_item());
        drop(lock_service);

        // The detached worker observes the cancellation on its next poll and
        // flushes before exiting.
        sleep(Duration::from_secs(1)).await;
        log_endpoint.assert();
    }
}
