// This software is available under the Apache-2.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2024, Gluu, Inc.

#![deny(missing_docs)]
#![warn(unreachable_pub)]
// The WASM-unsafe calls banned in clippy.toml are fine in unit tests, which only run natively.
// The non-test build is still linted, so production code cannot rely on this.
#![cfg_attr(test, allow(clippy::disallowed_methods))]

//! # Cedarling
//! The Cedarling is a performant local authorization service that runs the Rust Cedar Engine.
//! Cedar policies and schema are loaded at startup from a locally cached "Policy Store".
//! In simple terms, the Cedarling returns the answer: should the application allow this action on this resource given these JWT tokens.
//! "Fit for purpose" policies help developers build a better user experience.
//! For example, why display form fields that a user is not authorized to see?
//! The Cedarling is a more productive and flexible way to handle authorization.

mod authz;
mod bootstrap_config;
mod common;
mod context_data_api;
mod entity_builder;
mod http;
mod init;
mod jwt;
mod lock;
mod log;
mod rt;
mod sparkv;
mod trace;

#[cfg(not(target_arch = "wasm32"))]
#[cfg(feature = "blocking")]
pub mod blocking;

#[doc(hidden)]
#[cfg(test)]
mod tests;

// Linked only to turn on the `js`/`wasm_js` backend of the `getrandom`
// versions that dependencies pull in; no code calls them directly.
#[cfg(target_arch = "wasm32")]
use getrandom_02 as _;
#[cfg(target_arch = "wasm32")]
use getrandom_03 as _;
use std::collections::{HashMap, HashSet};
use std::{fmt::Write, sync::Arc};

use crate::authz::metrics::{MetricsCollector, MetricsMode, resolve_metrics_mode};
use crate::context_data_api::DataStore;
pub use crate::context_data_api::{
    CedarType, CedarValueMapper, ConfigValidationError, DataApi, DataEntry, DataError,
    DataStoreConfig, DataStoreStats, DataValidator, ExtensionValue, ValidationConfig,
    ValidationError, ValidationResult, ValueMappingError,
};
pub use crate::jwt::TrustedIssuerLoadingInfo;
pub use crate::jwt::{CustomTokenError, CustomTokenProcessor, ProcessedTokenClaims};
use authz::Authz;
pub use authz::metrics::{MetricsError, MetricsSnapshot};
pub use authz::request::{
    AuthorizeMultiIssuerRequest, BatchAuthorizeMultiIssuerRequest, BatchAuthorizeResponse,
    BatchAuthorizeUnsignedRequest, BatchItem, CedarEntityMapping, EntityData, RequestUnsigned,
    TokenInput,
};
pub use authz::{
    AuthorizeError, AuthorizeOptions, AuthorizeResult, BatchItemError, CompileCustomPoliciesError,
    CustomPolicies, DropReason, DroppedToken, MultiIssuerAuthorizeResult, TokenInputError,
    TraceContext,
};
pub use bootstrap_config::*;
/// Identifier of a Cedar policy, re-exported from [`cedar_policy`] so callers can
/// pass the policy IDs from `response.diagnostics().reason()` to the annotation
/// lookup methods without depending on `cedar_policy` directly.
pub use cedar_policy::PolicyId;
use common::app_types::{self, ApplicationName};
#[cfg(feature = "tools")]
pub use common::policy_store::validate::{
    Diagnostic, LevelResult, ValidateInfraError, ValidationReport,
};
pub use common::policy_store::{PolicyEffect, PolicyMetadata};
pub use http::{HttpClientConfig, HttpRequestError};
use init::ServiceFactory;
use init::policy_store::{LoadOptions, LoadedPolicyStore, load_policy_store};
use init::policy_store_refresh::{
    AuthzRebuilder, PolicyStoreRefreshHandle, RefreshSource, RefreshWorkerSeed, WorkerContext,
    spawn_refresh_worker,
};
use init::policy_store_signature::ArchiveVerifier;
use init::service_config::{ServiceConfig, ServiceConfigError};
use init::service_factory::ServiceFactoryParams;
use init::service_factory::ServiceInitError;
use init::service_factory::StartTraceError;
pub use init::service_factory::{InvalidTraceKeyError, LoadProducerKeyError};
use lock::InitLockServiceError;
use lock::health_registry::HealthStatus;
use log::interface::LogWriter;
use log::{BaseLogEntry, LogEntry};
pub use log::{LogJson, LogLevel, LogStorage};
use trace::EmitterHandle;
pub use trace::EmitterInitError;
pub use trace::{ParseProducerIdError, ParseTraceSigningKidError, ProducerId, TraceSigningKid};

use semver::Version;

/// Git commit hash at build time (`None` if git is unavailable or
/// `CEDARLING_BUILD_COMMIT` was not set at compile time).
const BUILD_COMMIT: Option<&str> = option_env!("CEDARLING_BUILD_COMMIT");
/// Build timestamp in RFC 3339 format (`None` if
/// `CEDARLING_BUILD_TIMESTAMP` was not set at compile time).
const BUILD_TIMESTAMP: Option<&str> = option_env!("CEDARLING_BUILD_TIMESTAMP");

#[doc(hidden)]
pub mod bindings {
    pub use cedar_policy;

    pub use super::log::{
        AuthorizationLogInfo, Decision, Diagnostics, LogEntry, PolicyEvaluationError,
    };
    pub use crate::rt::spawn_task;
    pub use serde_json;
    pub use serde_saphyr;
}

/// Errors that can occur during initialization Cedarling.
#[derive(Debug, thiserror::Error)]
pub enum InitCedarlingError {
    /// Error while preparing config for internal services
    #[error(transparent)]
    ServiceConfig(#[from] ServiceConfigError),
    /// Error while initializing a Service
    #[error(transparent)]
    ServiceInit(#[from] ServiceInitError),
    /// Error while parse [`BootstrapConfigRaw`]
    #[error(transparent)]
    BootstrapConfigLoading(#[from] BootstrapConfigLoadingError),
    /// Error while initializing the `DataStore` (invalid configuration)
    #[error(transparent)]
    DataStoreInit(#[from] ConfigValidationError),
    #[cfg(feature = "blocking")]
    /// Error while init tokio runtime
    #[error(transparent)]
    RuntimeInit(std::io::Error),
    /// Error returned when Cedarling fails to obtain client credentials for sending
    /// logs to the Lock Server.
    #[error("failed to initialize the Lock Service: {0}")]
    InitLockService(#[from] InitLockServiceError),
    /// Error returned when TRACE is enabled without what it needs from the rest of
    /// the configuration.
    #[error(transparent)]
    TraceSetup(#[from] TraceSetupError),
    /// Error returned when TRACE is enabled but its signing key cannot be loaded.
    #[error(transparent)]
    TraceKey(#[from] LoadProducerKeyError),
    /// Error returned when TRACE is enabled but its emitter cannot start.
    #[error(transparent)]
    TraceEmitter(#[from] EmitterInitError),
}

impl From<StartTraceError> for InitCedarlingError {
    fn from(err: StartTraceError) -> Self {
        match err {
            StartTraceError::Key(err) => Self::TraceKey(err),
            StartTraceError::Emitter(err) => Self::TraceEmitter(err),
        }
    }
}

/// Sized wrapper around the custom token processor trait object so it can be
/// stored in an [`arc_swap::ArcSwapOption`].
struct CustomTokenProcessorHolder(Arc<dyn CustomTokenProcessor>);

/// The instance of the Cedarling application.
/// It is safe to share between threads.
#[derive(Clone)]
pub struct Cedarling {
    log: log::Logger,
    /// Wrapped in [`ArcSwap`] so the policy-store refresh worker can publish a
    /// freshly built [`Authz`] (with new policy store, rebuilt JWT service and
    /// entity builder) atomically. Every public method snapshots via
    /// [`ArcSwap::load`] so an in-flight authorization keeps using the
    /// pre-swap instance.
    authz: Arc<arc_swap::ArcSwap<Authz>>,
    /// Optional custom token processor, held on `Cedarling` (never swapped) so it
    /// survives policy-store refreshes that rebuild `authz`. Registered live via
    /// [`Self::set_custom_token_processor`].
    custom_token_processor: Arc<arc_swap::ArcSwapOption<CustomTokenProcessorHolder>>,
    data: Arc<DataStore>,
    /// Metrics collector shared with log, data store, authz and refresh worker.
    /// Owned locally when [`MetricsMode::Local`]; otherwise held only so the
    /// injected callers can record into it.
    metrics: Arc<MetricsCollector>,
    /// Held purely for its `Drop` side effect: dropping the last `Arc` closes
    /// the worker's `oneshot` shutdown channel so the background refresh loop
    /// exits when [`Cedarling`] goes away. The leading `_` tells the compiler
    /// the field is intentionally not read.
    _refresh_handle: Option<Arc<PolicyStoreRefreshHandle>>,
    /// Signs and sends TRACE records; `None` when TRACE is disabled or Lock has
    /// no TRACE endpoint. Stopped by [`Self::shut_down`] before the log, as it
    /// writes to the log and sends with the Lock token.
    trace_emitter: Option<Arc<EmitterHandle>>,
}

impl Cedarling {
    /// Create a new instance of the Cedarling application.
    /// Initialize instance from enviroment variables and from config.
    /// Configuration structure has lower priority.
    #[cfg(not(target_arch = "wasm32"))]
    pub async fn new_with_env(
        raw_config: Option<BootstrapConfigRaw>,
    ) -> Result<Cedarling, InitCedarlingError> {
        let config = BootstrapConfig::from_raw_config_and_env(raw_config)?;
        Self::new(&config).await
    }

    /// Create a new instance of the Cedarling application.
    #[allow(clippy::too_many_lines)]
    pub async fn new(config: &BootstrapConfig) -> Result<Cedarling, InitCedarlingError> {
        // Checked here as well as when decoding, so a `BootstrapConfig` built
        // directly cannot skip it; before any network work, as it needs none.
        if config.trace_config.is_some() {
            bootstrap_config::check_trace_setup(
                config.lock_config.is_some(),
                &config.policy_store_config.source,
            )?;
        }
        let pdp_id = app_types::PdpID::new();
        let app_name = (!config.application_name.is_empty())
            .then(|| ApplicationName::from(config.application_name.clone()));

        // One config for the metrics mode and the workers, so a zero telemetry
        // interval neither starts a ticker nor takes the metrics from the host.
        let lock_config = config
            .lock_config
            .as_ref()
            .map(LockServiceConfig::with_zero_intervals_disabled);
        let telemetry_active = lock_config
            .as_ref()
            .is_some_and(|c| c.telemetry_interval.is_some());
        let metrics_mode = resolve_metrics_mode(
            telemetry_active,
            config.authorization_config.metrics_collection,
        );
        let metrics = Arc::new(MetricsCollector::new(metrics_mode));

        let initialized = crate::log::init_logger(
            &config.log_config,
            pdp_id,
            app_name,
            lock_config.as_ref(),
            metrics.clone(),
            config.http_client_config,
            config
                .trace_config
                .as_ref()
                .map(|trace| crate::lock::TraceRoute {
                    endpoint: &trace.endpoint,
                    transport: trace.transport,
                }),
        )
        .await?;
        let log = initialized.log;

        log.log_any(
            LogEntry::new(BaseLogEntry::new_system_opt_request_id(
                LogLevel::INFO,
                None,
            ))
            .set_message("Cedarling initialization started".to_string())
            .set_build_info(BUILD_COMMIT, BUILD_TIMESTAMP),
        );

        // Bootstrap-load: build HttpClient + load policy store. Returns the
        // service config plus the refresh-worker seed in one shot so the
        // seed values (initial body hash, initial cache validators) stay in
        // lexical scope right next to the refresh-worker spawn below.
        let (service_config, refresh_seed) = perform_bootstrap_load(config, &log).await?;

        let policy_count = service_config
            .policy_store
            .policies
            .get_set()
            .num_of_policies();
        metrics.set_policy_count(policy_count);

        // Initialize data store first so it can be passed to authz service
        let data = Arc::new(DataStore::new(
            config.data_store_config.clone(),
            metrics.clone(),
        )?);

        let mut service_factory = ServiceFactory::new(ServiceFactoryParams {
            bootstrap_config: config,
            service_config,
            log_service: log.clone(),
            data_store: data.clone(),
            metrics: metrics.clone(),
            pdp_id,
        });

        let trace_emitter = service_factory.start_trace(initialized.trace_sink).await?;

        // Log policy store metadata if available (new format only)
        if let Some(metadata) = service_factory.policy_store_metadata() {
            log_policy_store_metadata(&log, metadata);
        }
        // Compared with the `bundle_hash` Lock serves for the same `.cjar`.
        if let Some(bundle_hash) = service_factory.policy_store_bundle_hash() {
            log.log_any(
                LogEntry::new(BaseLogEntry::new_system_opt_request_id(
                    LogLevel::INFO,
                    None,
                ))
                .set_message(format!("Policy store bundle_hash: {bundle_hash}")),
            );
        }

        if let Some(registry) = log.health_registry() {
            registry.register("core", || HealthStatus::Success);
            registry.register("policy_load", move || {
                if policy_count > 0 {
                    HealthStatus::Success
                } else {
                    HealthStatus::Failure
                }
            });
        }

        let authz = service_factory.authz_service().await?;
        let authz_swap = Arc::new(arc_swap::ArcSwap::from(authz));

        let refresh_handle = maybe_spawn_refresh_worker(
            config,
            &service_factory,
            authz_swap.clone(),
            log.clone(),
            data.clone(),
            metrics.clone(),
            refresh_seed,
        );

        Ok(Cedarling {
            log,
            authz: authz_swap,
            custom_token_processor: Arc::new(arc_swap::ArcSwapOption::const_empty()),
            data,
            metrics,
            _refresh_handle: refresh_handle,
            trace_emitter,
        })
    }

    /// Destructive read: returns the telemetry metrics snapshot and resets
    /// the counters for the next interval.
    ///
    /// Only available when `CEDARLING_METRICS_COLLECTION` is enabled at bootstrap
    /// and no Lock telemetry ticker owns the collector. Returns
    /// [`MetricsError::LockTelemetry`] whenever
    /// `CEDARLING_LOCK_TELEMETRY_INTERVAL` is set, even if the Lock server has
    /// no telemetry endpoint and metrics are not shipped anywhere: the ticker
    /// is spawned based on the interval alone.
    ///
    /// The returned `interval` is a [`std::time::Duration`] with sub-second
    /// precision, and serializes as fractional seconds under the
    /// `interval_secs` key.
    pub fn drain_metrics(&self) -> Result<MetricsSnapshot, MetricsError> {
        match self.metrics.mode() {
            MetricsMode::Local => Ok(self.metrics.snapshot_and_reset()),
            MetricsMode::Disabled => Err(MetricsError::Disabled),
            MetricsMode::LockTelemetry => Err(MetricsError::LockTelemetry),
        }
    }

    /// Returns the ID of the currently published policy store, if it carries one.
    ///
    /// `None` when the store carries no ID. The value is an opaque,
    /// source-dependent string: do not parse it or assume hex. It may change
    /// after a background refresh.
    #[must_use]
    pub fn policy_store_id(&self) -> Option<String> {
        self.authz.load().policy_store_id()
    }

    // The following public methods retain async signatures for API compatibility
    // to avoid breaking changes. They use #[allow(unknown_lints, clippy::unused_async, clippy::unused_async_trait_impl)] since
    // they no longer await internally. Future maintainers can safely remove
    // or refactor these methods when compatibility constraints allow.

    /// Authorize a request whose principal, action, resource and context the
    /// caller supplies as entity data.
    ///
    /// The principal is optional: without it Cedar partial evaluation runs and
    /// policies that depend on the principal fail closed.
    #[allow(unknown_lints, clippy::unused_async, clippy::unused_async_trait_impl)]
    pub async fn authorize(
        &self,
        request: RequestUnsigned,
    ) -> Result<AuthorizeResult, AuthorizeError> {
        self.authz.load().authorize_unsigned(&request)
    }

    /// Old name of [`Cedarling::authorize`].
    #[deprecated(
        since = "2.8.0",
        note = "Deprecated since 2.8.0, removed in 2.10.0: use `authorize`"
    )]
    pub async fn authorize_unsigned(
        &self,
        request: RequestUnsigned,
    ) -> Result<AuthorizeResult, AuthorizeError> {
        self.authorize(request).await
    }

    /// Authorize a batch of requests against one shared principal, with entity
    /// data supplied by the caller.
    ///
    /// Runs setup work (principal build + pushed-data snapshot) once and
    /// evaluates each item with its own resource and context. Results are
    /// returned in input order, wrapped in a [`BatchAuthorizeResponse`] that
    /// carries a shared `batch_id` for audit correlation.
    ///
    /// Batch-level failures (validation, principal parse) return `Err(AuthorizeError)`;
    /// per-item failures are returned as `Err(BatchItemError)` for that item,
    /// while genuine Cedar denials remain `Ok(AuthorizeResult)` with `decision=false`.
    #[allow(unknown_lints, clippy::unused_async, clippy::unused_async_trait_impl)]
    pub async fn authorize_batch(
        &self,
        request: BatchAuthorizeUnsignedRequest,
    ) -> Result<BatchAuthorizeResponse<Result<AuthorizeResult, BatchItemError>>, AuthorizeError>
    {
        self.authz.load().authorize_unsigned_batch(&request)
    }

    /// Old name of [`Cedarling::authorize_batch`].
    #[deprecated(
        since = "2.8.0",
        note = "Deprecated since 2.8.0, removed in 2.10.0: use `authorize_batch`"
    )]
    pub async fn authorize_unsigned_batch(
        &self,
        request: BatchAuthorizeUnsignedRequest,
    ) -> Result<BatchAuthorizeResponse<Result<AuthorizeResult, BatchItemError>>, AuthorizeError>
    {
        self.authorize_batch(request).await
    }

    /// Authorize a request using tokens from one or more issuers.
    ///
    /// Token processing follows the configured JWT validation and custom token
    /// processor settings. Policies evaluate the resulting token entities.
    pub async fn authorize_with_tokens(
        &self,
        request: AuthorizeMultiIssuerRequest,
    ) -> Result<MultiIssuerAuthorizeResult, AuthorizeError> {
        let processor = self.custom_token_processor.load_full();
        self.authz
            .load()
            .authorize_multi_issuer(&request, processor.as_ref().map(|h| &h.0))
            .await
    }

    /// Old name of [`Cedarling::authorize_with_tokens`].
    #[deprecated(
        since = "2.8.0",
        note = "Deprecated since 2.8.0, removed in 2.10.0: use `authorize_with_tokens`"
    )]
    pub async fn authorize_multi_issuer(
        &self,
        request: AuthorizeMultiIssuerRequest,
    ) -> Result<MultiIssuerAuthorizeResult, AuthorizeError> {
        self.authorize_with_tokens(request).await
    }

    /// Authorize a batch against a shared token set from one or more issuers.
    ///
    /// Validates tokens and builds token/issuer entities once, then evaluates
    /// each item with its own resource and context. Results are returned in
    /// input order, wrapped in a [`BatchAuthorizeResponse`] carrying a shared
    /// `batch_id`. Batch-level failures (validation, JWT verification,
    /// status-list refresh) return `Err(AuthorizeError)`; per-item failures are
    /// returned as `Err(BatchItemError)`, while genuine Cedar denials remain
    /// `Ok(MultiIssuerAuthorizeResult)` with `decision=false`.
    pub async fn authorize_with_tokens_batch(
        &self,
        request: BatchAuthorizeMultiIssuerRequest,
    ) -> Result<
        BatchAuthorizeResponse<Result<MultiIssuerAuthorizeResult, BatchItemError>>,
        AuthorizeError,
    > {
        let processor = self.custom_token_processor.load_full();
        self.authz
            .load()
            .authorize_multi_issuer_batch(&request, processor.as_ref().map(|h| &h.0))
            .await
    }

    /// Old name of [`Cedarling::authorize_with_tokens_batch`].
    #[deprecated(
        since = "2.8.0",
        note = "Deprecated since 2.8.0, removed in 2.10.0: use `authorize_with_tokens_batch`"
    )]
    pub async fn authorize_multi_issuer_batch(
        &self,
        request: BatchAuthorizeMultiIssuerRequest,
    ) -> Result<
        BatchAuthorizeResponse<Result<MultiIssuerAuthorizeResult, BatchItemError>>,
        AuthorizeError,
    > {
        self.authorize_with_tokens_batch(request).await
    }

    /// Returns metadata for all policies whose scope constraints are compatible
    /// with the given principals, actions, and resources.
    ///
    /// This performs scope-level filtering only (principal/action/resource constraints).
    /// Policies with `when`/`unless` conditions may still not apply at evaluation time.
    pub fn get_matching_policies_unsigned(
        &self,
        principal: Option<&EntityData>,
        actions: &[String],
        resources: &[EntityData],
    ) -> Result<Vec<PolicyMetadata>, AuthorizeError> {
        self.authz
            .load()
            .get_matching_policies_unsigned(principal, actions, resources)
    }

    /// Returns metadata for all policies whose scope constraints are compatible
    /// with the given token-derived principals, actions, and resources.
    ///
    /// Tokens are validated and their mapping types used as principal entity types.
    pub async fn get_matching_policies_multi_issuer(
        &self,
        tokens: &[TokenInput],
        actions: &[String],
        resources: &[EntityData],
    ) -> Result<Vec<PolicyMetadata>, AuthorizeError> {
        let processor = self.custom_token_processor.load_full();
        self.authz
            .load()
            .get_matching_policies_multi_issuer(
                tokens,
                actions,
                resources,
                processor.as_ref().map(|h| &h.0),
            )
            .await
    }

    /// Merge the annotations (`@key("value")`) of the given policies into a single map.
    ///
    /// Intended for resolving the determining policies of an authorization
    /// decision: pass the IDs from `result.response.diagnostics().reason()`.
    ///
    /// Lossy: if the same annotation key appears on several policies, one value
    /// wins arbitrarily (order undefined). Use [`Self::annotation_values`] or
    /// [`Self::annotations_by_policy`] when duplicates matter.
    ///
    /// Resolve annotations promptly after `authorize*()`: a concurrent policy-store
    /// refresh may swap the store, in which case IDs that no longer resolve are
    /// silently dropped from the result.
    ///
    /// Only the store's policies resolve here; use [`CustomPolicies::annotations_map`] for
    /// policies passed with the request.
    pub fn annotations_map<'a>(
        &self,
        ids: impl IntoIterator<Item = &'a PolicyId>,
    ) -> HashMap<String, String> {
        self.authz.load().annotations_map(ids)
    }

    /// Collect every value of the annotation `key` across the given policies,
    /// preserving duplicates.
    ///
    /// Intended for resolving the determining policies of an authorization
    /// decision: pass the IDs from `result.response.diagnostics().reason()`.
    ///
    /// Resolve annotations promptly after `authorize*()`: a concurrent policy-store
    /// refresh may swap the store, in which case IDs that no longer resolve are
    /// silently dropped from the result.
    ///
    /// Only the store's policies resolve here; use [`CustomPolicies::annotation_values`] for
    /// policies passed with the request.
    pub fn annotation_values<'a>(
        &self,
        ids: impl IntoIterator<Item = &'a PolicyId>,
        key: &str,
    ) -> Vec<String> {
        self.authz.load().annotation_values(ids, key)
    }

    /// Return the annotations of each given policy, grouped by policy ID —
    /// the loss-free companion to [`Self::annotations_map`].
    ///
    /// Intended for resolving the determining policies of an authorization
    /// decision: pass the IDs from `result.response.diagnostics().reason()`.
    ///
    /// Resolve annotations promptly after `authorize*()`: a concurrent policy-store
    /// refresh may swap the store, in which case IDs that no longer resolve are
    /// silently dropped from the result.
    ///
    /// Only the store's policies resolve here; use [`CustomPolicies::annotations_by_policy`] for
    /// policies passed with the request.
    pub fn annotations_by_policy<'a>(
        &self,
        ids: impl IntoIterator<Item = &'a PolicyId>,
    ) -> HashMap<String, HashMap<String, String>> {
        self.authz.load().annotations_by_policy(ids)
    }

    /// Register (or clear) the [`CustomTokenProcessor`] used to validate non-JWT
    /// tokens (opaque tokens, API keys, vendor formats).
    pub fn set_custom_token_processor(&self, processor: Option<Arc<dyn CustomTokenProcessor>>) {
        let jwt_service = self.authz.load().clone_jwt_service();
        // Custom entries are keyed by the processor's address. Clearing before the
        // swap drops entries left by a processor that is gone and whose address the
        // new one may reuse; clearing after drops the replaced processor's
        // entries, so its stale identity metadata is not served until the TTL
        // lapses. JWT entries stay: they are processor-independent.
        jwt_service.clear_custom_token_cache();
        self.custom_token_processor
            .store(processor.map(|p| Arc::new(CustomTokenProcessorHolder(p))));
        jwt_service.clear_custom_token_cache();
    }

    /// Closes the connections to the Lock Server and pushes all available logs.
    pub async fn shut_down(&self) {
        if let Some(emitter) = &self.trace_emitter {
            emitter.shut_down().await;
        }
        self.log.shut_down().await;
    }
}

impl TrustedIssuerLoadingInfo for Cedarling {
    fn is_trusted_issuer_loaded_by_name(&self, issuer_name: &str) -> bool {
        self.authz
            .load()
            .is_trusted_issuer_loaded_by_name(issuer_name)
    }

    fn is_trusted_issuer_loaded_by_iss(&self, iss_claim: &str) -> bool {
        self.authz.load().is_trusted_issuer_loaded_by_iss(iss_claim)
    }

    fn total_issuers(&self) -> usize {
        self.authz.load().total_issuers()
    }

    fn loaded_trusted_issuers_count(&self) -> usize {
        self.authz.load().loaded_trusted_issuers_count()
    }

    fn loaded_trusted_issuer_ids(&self) -> HashSet<String> {
        self.authz.load().loaded_trusted_issuer_ids()
    }

    fn failed_trusted_issuer_ids(&self) -> HashSet<String> {
        self.authz.load().failed_trusted_issuer_ids()
    }
}

/// Build the HTTP client and load the policy store from the bootstrap config.
/// Returns the parts the rest of `Cedarling::new` needs: the [`ServiceConfig`]
/// for service-factory construction, and the [`RefreshWorkerSeed`] for the
/// refresh worker's first-tick short-circuit. Wraps both fallible steps so
/// the existing "configuration parsed successfully" / "...with error" log
/// behavior covers the whole bootstrap unit.
async fn perform_bootstrap_load(
    config: &BootstrapConfig,
    log: &log::Logger,
) -> Result<(ServiceConfig, RefreshWorkerSeed), ServiceConfigError> {
    type RawLoad = (
        http::HttpClient,
        Option<http::HttpClient>,
        LoadedPolicyStore,
    );
    if config.default_entities_limits().is_count_unlimited() {
        log.log_any(
            LogEntry::new(BaseLogEntry::new_system_opt_request_id(
                LogLevel::WARN,
                None,
            ))
            .set_message(
                "CEDARLING_MAX_DEFAULT_ENTITIES=0 turns the default entities limit off; \
                     the policy store is not bounded by it"
                    .to_string(),
            ),
        );
    }

    let raw_load: Result<RawLoad, ServiceConfigError> = async {
        let http_client = http::HttpClient::new(config.http_client_config)?;
        let policy_store_http_client = policy_store_http_client(config, log)?;
        let loaded = load_policy_store(
            &config.policy_store_config,
            policy_store_http_client.as_ref().unwrap_or(&http_client),
            config.read_options(),
        )
        .await?;
        Ok((http_client, policy_store_http_client, loaded))
    }
    .await;

    let (http_client, policy_store_http_client, loaded) = raw_load
        .inspect(|_| {
            log.log_any(
                LogEntry::new(BaseLogEntry::new_system_opt_request_id(
                    LogLevel::DEBUG,
                    None,
                ))
                .set_message("configuration parsed successfully".to_string()),
            );
        })
        .inspect_err(|err| {
            log.log_any(
                LogEntry::new(BaseLogEntry::new_system_opt_request_id(
                    LogLevel::ERROR,
                    None,
                ))
                .set_error(err.to_string())
                .set_message("configuration parsed with error".to_string()),
            );
        })?;

    let LoadedPolicyStore {
        store: policy_store,
        format,
        body_hash,
        validators,
        signed_by,
    } = loaded;

    if let Some(signed_by) = signed_by {
        log.log_any(
            LogEntry::new(BaseLogEntry::new_system_opt_request_id(
                LogLevel::INFO,
                None,
            ))
            .set_message(format!("policy store signature verified: {signed_by}")),
        );
    }

    for warning in &format.warnings {
        log.log_any(
            LogEntry::new(BaseLogEntry::new_system_opt_request_id(
                LogLevel::WARN,
                None,
            ))
            .set_message(warning.to_string()),
        );
    }

    Ok((
        ServiceConfig {
            policy_store,
            http_client,
        },
        RefreshWorkerSeed {
            body_hash,
            validators,
            format,
            policy_store_http_client,
        },
    ))
}

fn policy_store_http_client(
    config: &BootstrapConfig,
    log: &log::Logger,
) -> Result<Option<http::HttpClient>, ServiceConfigError> {
    let Some(source) = RefreshSource::from_policy_store_source(&config.policy_store_config.source)
    else {
        return Ok(None);
    };
    let Some(auth_header) = log.policy_store_bearer_for(source.url()) else {
        return Ok(None);
    };
    let mut headers = reqwest::header::HeaderMap::new();
    headers.insert(reqwest::header::AUTHORIZATION, auth_header);
    let client = http::HttpClient::new_with_builder(
        reqwest::Client::builder().default_headers(headers),
        config.http_client_config,
    )?;
    Ok(Some(client.retrying_unauthorized()))
}

/// Spawn the background policy-store refresh worker if the source is a remote
/// URL and a non-zero refresh interval was configured. Returns `None` for
/// local sources or when refresh is disabled. The `seed` carries the
/// `body_hash` and `validators` captured during initial bootstrap so the
/// first periodic tick can short-circuit — passed in directly from the
/// bootstrap-load result rather than detoured through `ServiceFactory`.
fn maybe_spawn_refresh_worker(
    config: &BootstrapConfig,
    service_factory: &ServiceFactory<'_>,
    authz_swap: Arc<arc_swap::ArcSwap<authz::Authz>>,
    log: log::Logger,
    data: Arc<context_data_api::DataStore>,
    metrics: Arc<authz::metrics::MetricsCollector>,
    seed: RefreshWorkerSeed,
) -> Option<Arc<PolicyStoreRefreshHandle>> {
    if !config.policy_store_config.refresh_enabled() {
        return None;
    }
    let source = RefreshSource::from_policy_store_source(&config.policy_store_config.source)?;
    let (interval_secs, clamped) = config.policy_store_config.effective_refresh_interval();
    if clamped {
        log.log_any(
            LogEntry::new(BaseLogEntry::new_system_opt_request_id(LogLevel::WARN, None))
                .set_message(format!(
                    "CEDARLING_POLICY_STORE_REFRESH_INTERVAL={} is below the minimum; clamped to {} seconds",
                    config.policy_store_config.refresh_interval_secs,
                    interval_secs,
                )),
        );
    }
    let rebuilder = AuthzRebuilder {
        jwt_config: config.jwt_config.clone(),
        authorization_config: config.authorization_config.clone(),
        http_client: service_factory.http_client_for_refresh(),
        log: log.clone(),
        data_store: data,
        metrics: metrics.clone(),
    };
    let ctx = WorkerContext {
        source,
        interval_secs,
        http_client: seed
            .policy_store_http_client
            .unwrap_or_else(|| service_factory.http_client_for_refresh()),
        rebuilder,
        authz_swap,
        metrics,
        log,
        initial_body_hash: seed.body_hash,
        initial_validators: seed.validators,
        initial_format: seed.format,
        load_options: LoadOptions::new(&config.policy_store_config, config.read_options()),
        verifier: ArchiveVerifier::from_config(&config.policy_store_config.signature),
    };
    Some(Arc::new(spawn_refresh_worker(ctx)))
}

/// Log detailed information about the loaded policy store metadata, including
/// ID, version, description, Cedar version, timestamps, and compatibility with
/// the runtime Cedar version.
fn log_policy_store_metadata(
    log: &log::Logger,
    metadata: &crate::common::policy_store::PolicyStoreMetadata,
) {
    // Build detailed log message using accessor methods
    let mut details = format!(
        "Policy store '{}' (ID: {}) v{} loaded",
        metadata.name(),
        if metadata.id().is_empty() {
            "<auto>"
        } else {
            metadata.id()
        },
        metadata.version()
    );

    // Add description if available
    if let Some(desc) = metadata.description() {
        let _ = write!(details, " - {desc}");
    }

    // Add Cedar version info
    let _ = write!(details, " [Cedar {}]", metadata.cedar_version());

    // Add timestamp info if available
    if let Some(created) = metadata.created_date() {
        let _ = write!(details, " (created: {})", created.format("%Y-%m-%d"));
    }
    if let Some(updated) = metadata.updated_date() {
        let _ = write!(details, " (updated: {})", updated.format("%Y-%m-%d"));
    }

    log.log_any(
        LogEntry::new(BaseLogEntry::new_system_opt_request_id(
            LogLevel::DEBUG,
            None,
        ))
        .set_message(details),
    );

    // Log version compatibility check with current Cedar
    let current_cedar_version: Version = cedar_policy::get_lang_version();
    match metadata.is_compatible_with_cedar(&current_cedar_version) {
        Ok(true) => {
            log.log_any(
                LogEntry::new(BaseLogEntry::new_system_opt_request_id(
                    LogLevel::DEBUG,
                    None,
                ))
                .set_message(format!(
                    "Policy store Cedar version {} is compatible with runtime version {}",
                    metadata.cedar_version(),
                    current_cedar_version
                )),
            );
        },
        Ok(false) => {
            log.log_any(
                LogEntry::new(BaseLogEntry::new_system_opt_request_id(
                    LogLevel::WARN,
                    None,
                ))
                .set_message(format!(
                    "Policy store Cedar version {} may not be compatible with runtime version {}",
                    metadata.cedar_version(),
                    current_cedar_version
                )),
            );
        },
        Err(e) => {
            log.log_any(
                LogEntry::new(BaseLogEntry::new_system_opt_request_id(
                    LogLevel::WARN,
                    None,
                ))
                .set_message(format!("Could not check Cedar version compatibility: {e}")),
            );
        },
    }

    // Log parsed version for debugging if available
    if let Some(parsed_version) = metadata.version_parsed() {
        log.log_any(
            LogEntry::new(BaseLogEntry::new_system_opt_request_id(
                LogLevel::TRACE,
                None,
            ))
            .set_message(format!(
                "Policy store semantic version: {}.{}.{}",
                parsed_version.major, parsed_version.minor, parsed_version.patch
            )),
        );
    }
}

// implements LogStorage for Cedarling
// we can use this methods outside crate only when import trait
impl LogStorage for Cedarling {
    fn pop_logs(&self) -> Vec<LogJson> {
        self.log.pop_logs()
    }

    fn get_log_by_id(&self, id: &str) -> Option<LogJson> {
        self.log.get_log_by_id(id)
    }

    fn get_log_ids(&self) -> Vec<String> {
        self.log.get_log_ids()
    }

    fn get_logs_by_tag(&self, tag: &str) -> Vec<LogJson> {
        self.log.get_logs_by_tag(tag)
    }

    fn get_logs_by_request_id(&self, request_id: &str) -> Vec<LogJson> {
        self.log.get_logs_by_request_id(request_id)
    }

    fn get_logs_by_request_id_and_tag(&self, id: &str, tag: &str) -> Vec<LogJson> {
        self.log.get_logs_by_request_id_and_tag(id, tag)
    }
}

// implements DataApi for Cedarling
// Helper function to calculate capacity usage and check memory alert threshold
fn calculate_capacity_usage(
    entry_count: usize,
    max_entries: usize,
    memory_alert_threshold: f64,
) -> (f64, bool) {
    // Precision loss is acceptable for percentage calculation
    #[allow(clippy::cast_precision_loss)]
    let capacity_usage_percent = if max_entries > 0 {
        (entry_count as f64 / max_entries as f64) * 100.0
    } else {
        0.0 // Unlimited capacity, no percentage
    };
    let memory_alert_triggered = capacity_usage_percent >= memory_alert_threshold;
    (capacity_usage_percent, memory_alert_triggered)
}

// provides public interface for pushing and retrieving data
impl DataApi for Cedarling {
    fn push_data_ctx(
        &self,
        key: &str,
        value: serde_json::Value,
        ttl: Option<std::time::Duration>,
    ) -> Result<(), DataError> {
        self.data.push(key, value, ttl)?;

        // Check memory usage and log warning if threshold is exceeded
        let config = self.data.config();
        if config.max_entries > 0 {
            let entry_count = self.data.count();
            let (capacity_usage_percent, memory_alert_triggered) = calculate_capacity_usage(
                entry_count,
                config.max_entries,
                config.memory_alert_threshold,
            );
            if memory_alert_triggered {
                let log_entry = LogEntry::new(BaseLogEntry::new_system_opt_request_id(
                    LogLevel::WARN,
                    None,
                ))
                .set_message(format!(
                    "DataStore memory usage alert: {:.1}% capacity used ({}/{} entries), threshold: {:.1}%",
                    capacity_usage_percent,
                    entry_count,
                    config.max_entries,
                    config.memory_alert_threshold
                ));
                self.log.log_any(log_entry);
            }
        }

        Ok(())
    }

    fn get_data_ctx(&self, key: &str) -> Result<Option<serde_json::Value>, DataError> {
        Ok(self.data.get(key))
    }

    fn get_data_entry_ctx(&self, key: &str) -> Result<Option<DataEntry>, DataError> {
        Ok(self.data.get_entry(key))
    }

    fn remove_data_ctx(&self, key: &str) -> Result<bool, DataError> {
        Ok(self.data.remove(key))
    }

    fn clear_data_ctx(&self) -> Result<(), DataError> {
        self.data.clear();
        Ok(())
    }

    fn list_data_ctx(&self) -> Result<Vec<DataEntry>, DataError> {
        Ok(self.data.list_entries())
    }

    fn get_stats_ctx(&self) -> Result<DataStoreStats, DataError> {
        let config = self.data.config();
        let entry_count = self.data.count();
        let total_size_bytes = self.data.total_size();
        let avg_entry_size_bytes = total_size_bytes.checked_div(entry_count).unwrap_or(0);

        // Calculate capacity usage percentage
        let (capacity_usage_percent, memory_alert_triggered) = calculate_capacity_usage(
            entry_count,
            config.max_entries,
            config.memory_alert_threshold,
        );

        Ok(DataStoreStats {
            entry_count,
            max_entries: config.max_entries,
            max_entry_size: config.max_entry_size,
            metrics_enabled: config.enable_metrics,
            total_size_bytes,
            avg_entry_size_bytes,
            capacity_usage_percent,
            memory_alert_threshold: config.memory_alert_threshold,
            memory_alert_triggered,
        })
    }
}

// Tooling & Diagnostics
#[cfg(feature = "tools")]
impl Cedarling {
    /// Return metadata for every policy in the store.
    ///
    /// Intended for tooling that needs to enumerate the full policy set
    /// (coverage reports, dashboards). Ordering is unspecified.
    #[must_use]
    pub fn all_policy_metadata(&self) -> Vec<PolicyMetadata> {
        self.authz.load().all_policy_metadata()
    }

    /// Run parse / schema / metadata validation against a policy-store source
    /// without initializing the authorization engine. Never returns Err for
    /// validation failures — those land in the returned report; only
    /// returns Err for underlying I/O or network failures.
    ///
    /// Takes the whole bootstrap config so the store is held to the same
    /// default-entity limits as `Cedarling::new` would apply.
    #[allow(clippy::too_many_lines)]
    pub async fn validate_policy_store(
        bootstrap: &BootstrapConfig,
    ) -> Result<ValidationReport, ValidateInfraError> {
        let config = &bootstrap.policy_store_config;

        // 1. Build a fresh HttpClient
        let http_client = crate::http::HttpClient::new(bootstrap.http_client_config)?;

        // 2. Call load_policy_store
        let load_result = crate::init::policy_store::load_policy_store(
            config,
            &http_client,
            crate::common::policy_store::formats::ReadOptions {
                strict_schema_validation: false,
                entity_limits: bootstrap.default_entities_limits(),
            },
        )
        .await;

        match load_result {
            Err(e) => {
                use crate::init::policy_store::PolicyStoreLoadError;

                let err_str = e.to_string();

                let is_metadata = matches!(&e, PolicyStoreLoadError::Validation(_));

                let is_parse = matches!(
                    &e,
                    PolicyStoreLoadError::LegacyJsonNotSupported
                        | PolicyStoreLoadError::ParseYaml(_)
                        | PolicyStoreLoadError::Conversion(_)
                        | PolicyStoreLoadError::Migration(_)
                        | PolicyStoreLoadError::InvalidStore(_)
                );

                match e {
                    PolicyStoreLoadError::Fetch(_)
                    | PolicyStoreLoadError::Archive(_)
                    | PolicyStoreLoadError::Directory(_) => {
                        Err(ValidateInfraError::Io(std::io::Error::other(err_str)))
                    },
                    PolicyStoreLoadError::ParseFile(_, io_err) => {
                        Err(ValidateInfraError::Io(io_err))
                    },
                    _ if is_metadata => {
                        let diag = Diagnostic {
                            file: "<policy-store>".into(),
                            line: None,
                            column: None,
                            message: err_str,
                        };
                        Ok(ValidationReport {
                            parse: LevelResult::Skipped {
                                reason: "metadata check failed".into(),
                            },
                            schema: LevelResult::Skipped {
                                reason: "metadata check failed".into(),
                            },
                            metadata: LevelResult::Failed { errors: vec![diag] },
                            warnings: Vec::new(),
                            unknown_fields: Vec::new(),
                        })
                    },
                    _ if is_parse => {
                        let diag = Diagnostic {
                            file: "<policy-store>".into(),
                            line: None,
                            column: None,
                            message: err_str,
                        };
                        Ok(ValidationReport {
                            parse: LevelResult::Failed { errors: vec![diag] },
                            schema: LevelResult::Skipped {
                                reason: "parse failed".into(),
                            },
                            metadata: LevelResult::Skipped {
                                reason: "parse failed".into(),
                            },
                            warnings: Vec::new(),
                            unknown_fields: Vec::new(),
                        })
                    },
                    _ => Err(ValidateInfraError::Io(std::io::Error::other(err_str))),
                }
            },
            Ok(loaded) => {
                // Parse succeeded! Now run schema and metadata independently.

                // Schema Level
                let schema_validation = match &loaded.store.store.schema {
                    Some(schema) => validate_schema(
                        schema.schema.clone(),
                        loaded.store.store.policies.get_set(),
                    ),
                    None => SchemaValidation {
                        result: LevelResult::Skipped {
                            reason: "no schema present".into(),
                        },
                        warnings: Vec::new(),
                    },
                };

                // Metadata Level
                // Agama YAML uses the user-chosen `policy_stores` key as `id`, which need not be
                // hex, so clear it to skip only that check; every other metadata rule still applies.
                let metadata_res = match &loaded.store.metadata {
                    Some(metadata) => {
                        use crate::common::policy_store::validator::MetadataValidator;
                        let result = if matches!(
                            &config.source,
                            PolicyStoreSource::Yaml(_) | PolicyStoreSource::FileYaml(_)
                        ) {
                            let mut metadata = metadata.clone();
                            metadata.policy_store.id.clear();
                            MetadataValidator::validate(&metadata)
                        } else {
                            MetadataValidator::validate(metadata)
                        };
                        match result {
                            Ok(()) => LevelResult::Ok,
                            Err(e) => LevelResult::Failed {
                                errors: vec![Diagnostic {
                                    file: "<metadata>".into(),
                                    line: None,
                                    column: None,
                                    message: e.to_string(),
                                }],
                            },
                        }
                    },
                    None => LevelResult::Skipped {
                        reason: "no metadata present".into(),
                    },
                };

                let warnings = loaded
                    .format
                    .warnings
                    .iter()
                    .map(|warning| Diagnostic {
                        file: "metadata.json".into(),
                        line: None,
                        column: None,
                        message: warning.to_string(),
                    })
                    .chain(schema_validation.warnings)
                    .collect();

                Ok(ValidationReport {
                    parse: LevelResult::Ok,
                    schema: schema_validation.result,
                    metadata: metadata_res,
                    warnings,
                    unknown_fields: loaded
                        .format
                        .unknown_fields
                        .into_iter()
                        .map(Diagnostic::from)
                        .collect(),
                })
            },
        }
    }
}

/// Outcome of checking the policies against the schema: the level result plus
/// Cedar's non-fatal findings, which belong in the report's `warnings`.
#[cfg(feature = "tools")]
struct SchemaValidation {
    result: LevelResult,
    warnings: Vec<Diagnostic>,
}

/// Validates `policies` against `schema` in strict mode.
///
/// Cedar reports some real problems only as warnings, such as a policy whose
/// action can never apply to its principal and resource types, so they are kept
/// rather than dropped when validation passes.
#[cfg(feature = "tools")]
fn validate_schema(
    schema: cedar_policy::Schema,
    policies: &cedar_policy::PolicySet,
) -> SchemaValidation {
    let result = cedar_policy::Validator::new(schema)
        .validate(policies, cedar_policy::ValidationMode::Strict);

    let warnings = result
        .validation_warnings()
        .map(|w| Diagnostic {
            file: w.policy_id().to_string(),
            line: None,
            column: None,
            message: w.to_string(),
        })
        .collect();

    let level = if result.validation_passed() {
        LevelResult::Ok
    } else {
        LevelResult::Failed {
            errors: result
                .validation_errors()
                .map(|e| Diagnostic {
                    file: e.policy_id().to_string(),
                    line: None,
                    column: None,
                    message: e.to_string(),
                })
                .collect(),
        }
    };

    SchemaValidation {
        result: level,
        warnings,
    }
}
