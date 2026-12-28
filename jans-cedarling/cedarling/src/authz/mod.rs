// This software is available under the Apache-2.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2024, Gluu, Inc.

//! # Auth Engine
//! Part of Cedarling that main purpose is:
//! - evaluate if authorization is granted for *user*
//! - evaluate if authorization is granted for *client* / *workload *

use crate::EntityData;
use crate::TrustedIssuerLoadingInfo;
use crate::bootstrap_config::AuthorizationConfig;
use crate::common::default_entities::DefaultEntities;
use crate::common::policy_store::{ContextKey, PolicyStoreWithID, TokenTypes};
use crate::context_data_api::DataStore;
use crate::entity_builder::{
    BuiltEntities, EntityBuilder, MultiIssuerSetupEntities, UnsignedPrincipalBuild,
};
use crate::jwt;
use crate::log::interface::LogWriter;
use crate::log::{
    AuthorizationLogInfo, AuthorizeInfo, BaseLogEntry, Decision, DecisionLogEntry, Diagnostics,
    DiagnosticsSummary, LogEntry, LogLevel, LogTokensInfo, Logger, PushedDataInfo, gen_uuid7,
};
use crate::trace::{
    DecisionFacts, DraftError, Outcome, TokenRef, TraceRecordStatus, TraceRecorder, token_facts,
};
use build_ctx::{build_context, build_multi_issuer_context};
use cedar_policy::{Entities, Entity, EntityUid, PolicyId, PolicySet};
use chrono::Utc;
use metrics::MetricsCollector;
use multi_issuer_setup::MultiIssuerSetup;
use request::{
    AuthorizeMultiIssuerRequest, BatchAuthorizeMultiIssuerRequest, BatchAuthorizeResponse,
    BatchAuthorizeUnsignedRequest, BatchItem, RequestUnsigned,
};
use serde_json::json;
use smol_str::SmolStr;
use stages::StageOutcome;
use std::cell::OnceCell;
use std::collections::{HashMap, HashSet};
use std::str::FromStr;
use std::sync::Arc;
use uuid7::Uuid;

mod authorize_result;
mod build_ctx;
mod custom_policies;
mod dropped_token;
mod error_metrics;
mod errors;
pub(crate) mod metrics;
mod multi_issuer_setup;
mod options;
mod stages;

pub(crate) mod request;

pub use authorize_result::{AuthorizeResult, MultiIssuerAuthorizeResult};
pub use custom_policies::{CompileCustomPoliciesError, CustomPolicies};
pub use dropped_token::{DropReason, DroppedToken};
pub use errors::*;
pub use options::{AuthorizeOptions, TraceContext};

/// Configuration to Authz to initialize service without errors
pub(crate) struct AuthzConfig {
    pub log_service: Logger,
    pub policy_store: PolicyStoreWithID,
    pub jwt_service: Arc<jwt::JwtService>,
    pub entity_builder: Arc<EntityBuilder>,
    pub authorization: AuthorizationConfig,
    /// Data store for pushed data that gets injected into context
    pub data_store: Arc<DataStore>,
    /// Shared metrics collector for telemetry
    pub metrics: Arc<MetricsCollector>,
    /// Builds the TRACE record of each decision; `None` when TRACE is disabled.
    pub trace: Option<TraceRecorder>,
}

/// Authorization Service
/// The primary service of the Cedarling application responsible for evaluating authorization requests.
/// It leverages other services as needed to complete its evaluations.
pub(super) struct Authz {
    config: AuthzConfig,
    authorizer: cedar_policy::Authorizer,
}

/// Map a per-item [`AuthorizeError`] surfaced from `try_batch_item_*` into
/// the wire-serializable [`BatchItemError`]. The `AuthorizeError` message is
/// carried through verbatim so callers keep the Cedar diagnostic detail;
/// only the classification / wire shape changes.
fn classify_batch_item_error(err: &AuthorizeError, item_index: usize) -> BatchItemError {
    let message = err.to_string();
    match err {
        AuthorizeError::Action(_) | AuthorizeError::IdentifierParsing(_) => {
            BatchItemError::ActionParse {
                message,
                item_index,
            }
        },
        AuthorizeError::MultiIssuerEntity(_) => BatchItemError::MultiIssuerEntity {
            message,
            item_index,
        },
        AuthorizeError::BuildContext(_) | AuthorizeError::CreateContext(_) => {
            BatchItemError::ContextBuild {
                message,
                item_index,
            }
        },
        AuthorizeError::BuildEntity(_) => BatchItemError::ResourceBuild {
            message,
            item_index,
        },
        AuthorizeError::BuildUnsignedRoleEntity(_) => BatchItemError::PrincipalBuild {
            message,
            item_index,
        },
        AuthorizeError::ValidateEntities(_) | AuthorizeError::EntitiesToJson(_) => {
            BatchItemError::SchemaValidation {
                message,
                item_index,
            }
        },
        AuthorizeError::RequestValidation(_) | AuthorizeError::InvalidPrincipal(_) => {
            BatchItemError::RequestValidation {
                message,
                item_index,
            }
        },
        // These variants can't reach the per-item path — try_batch_item_* is
        // called after batch validation and token/principal setup succeeded.
        // We use a catch-all to avoid panicking the host process (e.g. in WASM)
        // if an invariant is violated, falling back to SchemaValidation.
        _ => {
            debug_assert!(
                false,
                "batch-level error {err:?} reached per-item error classification for item {item_index}"
            );
            BatchItemError::SchemaValidation {
                message,
                item_index,
            }
        },
    }
}

impl Authz {
    #[cfg(feature = "tools")]
    pub(crate) fn all_policy_metadata(&self) -> Vec<crate::PolicyMetadata> {
        self.config.policy_store.policies.all_policy_metadata()
    }

    /// Create a new Authorization Service
    pub(crate) fn new(config: AuthzConfig) -> Self {
        config.log_service.log_any(
            LogEntry::new(BaseLogEntry::new_system_opt_request_id(
                LogLevel::INFO,
                None,
            ))
            .set_cedar_version()
            .set_message("Cedarling Authz initialized successfully".to_string()),
        );

        Self {
            config,
            authorizer: cedar_policy::Authorizer::new(),
        }
    }

    pub(crate) fn token_types(&self) -> &TokenTypes {
        &self.config.policy_store.token_types
    }

    /// Returns the ID of the currently loaded policy store, if it carries one.
    pub(crate) fn policy_store_id(&self) -> Option<String> {
        let id = &self.config.policy_store.id;
        if id.is_empty() {
            None
        } else {
            Some(id.clone())
        }
    }

    /// The TRACE recorder, handed to the `Authz` a refresh builds so records keep
    /// going to the same emitter.
    pub(crate) fn trace_recorder(&self) -> Option<TraceRecorder> {
        self.config.trace.clone()
    }

    /// Clone the [`Arc`] wrapping the current [`jwt::JwtService`] for reuse across a refresh.
    pub(crate) fn clone_jwt_service(&self) -> Arc<jwt::JwtService> {
        Arc::clone(&self.config.jwt_service)
    }

    /// Get pushed data and build `PushedDataInfo` for logging.
    fn get_pushed_data(&self) -> (HashMap<String, serde_json::Value>, Option<PushedDataInfo>) {
        let pushed_data = self.config.data_store.get_all();
        let pushed_data_info = if pushed_data.is_empty() {
            None
        } else {
            // Use iterator chain - compiler optimizes this well
            Some(PushedDataInfo {
                keys: pushed_data
                    .keys()
                    .map(|k| SmolStr::from(k.as_str()))
                    .collect(),
            })
        };
        (pushed_data, pushed_data_info)
    }

    /// Evaluate Multi-Issuer Authorization Request
    ///
    /// This implementation processes multiple JWT tokens from different issuers.
    /// It validates the request format and JWT tokens, builds entities, and performs authorization evaluation.
    ///
    /// Unlike traditional authorization which uses workload/user principals, multi-issuer authorization
    /// evaluates policies based solely on the context (tokens) without requiring a principal.
    // This function orchestrates the full multi-issuer authorization flow. The complexity
    // is inherent to handling multiple token sources and splitting it would reduce readability.
    #[allow(clippy::too_many_lines)]
    pub(super) async fn authorize_multi_issuer(
        &self,
        request: &AuthorizeMultiIssuerRequest,
        custom_processor: Option<&Arc<dyn crate::jwt::CustomTokenProcessor>>,
    ) -> Result<MultiIssuerAuthorizeResult, AuthorizeError> {
        let start_time = Utc::now();
        let request_id = gen_uuid7();

        // Validate the request structure
        request
            .validate()
            .inspect_err(|e| self.config.metrics.record_authz_error(e))?;

        let schema = &self.config.policy_store.schema;

        let MultiIssuerSetup {
            entities: setup_entities,
            used_tokens,
            dropped: dropped_tokens,
        } = self
            .multi_issuer_setup(request_id, &request.tokens, custom_processor)
            .await?;

        let resource = self
            .config
            .entity_builder
            .build_resource_entity(&request.resource)
            .inspect_err(|e| {
                self.config.log_service.log_any(
                    LogEntry::new(BaseLogEntry::new_system_opt_request_id(
                        LogLevel::ERROR,
                        None,
                    ))
                    .set_message(
                        "Failed to build resource entity for multi-issuer authorization"
                            .to_string(),
                    )
                    .set_error(e.to_string()),
                );
            })
            .map_err(|e| {
                let wrapped = crate::entity_builder::MultiIssuerEntityError::EntityCreationFailed(
                    e.to_string(),
                );
                self.config.metrics.record_authz_error(&wrapped);
                AuthorizeError::MultiIssuerEntity(wrapped)
            })?;

        let action = cedar_policy::EntityUid::from_str(request.action.as_str())
            .map_err(AuthorizeError::from)
            .inspect_err(|e| self.config.metrics.record_authz_error(e))?;

        // Capture pushed data info for logging before context is built
        let (pushed_data, pushed_data_info) = self.get_pushed_data();

        let schema_ref = schema.as_ref().map(|s| &s.schema);

        let context = build_multi_issuer_context(
            request.context.clone().unwrap_or(json!({})),
            &setup_entities.tokens,
            schema_ref,
            &action,
            &pushed_data,
        )
        .inspect_err(|e| self.config.metrics.record_authz_error(e))?;

        let entities_data = AuthorizeEntitiesData {
            issuers: setup_entities.issuers,
            tokens: setup_entities.tokens,
            resource,
            default_entities: setup_entities.default_entities,
        };
        let resource_uid = entities_data.resource.uid();

        let entities = entities_data
            .entities(schema_ref)
            .map_err(AuthorizeError::ValidateEntities)
            .inspect_err(|e| self.config.metrics.record_authz_error(e))?;

        // Multi-issuer authorization does not use a principal
        // Authorization is based solely on the context (tokens)
        let authz_result = self
            .execute_authorize(ExecuteAuthorizeParameters {
                entities: &entities,
                principal: None,
                action: action.clone(),
                resource: resource_uid.clone(),
                context,
                custom_policies: request.custom_policies.as_ref(),
            })
            .map_err(AuthorizeError::RequestValidation)
            .inspect_err(|e| self.config.metrics.record_authz_error(e))?;

        let authz_info = AuthorizeInfo {
            principal: "None (multi-issuer)".to_string(),
            diagnostics: Diagnostics::new(
                authz_result.diagnostics(),
                &self.config.policy_store.policies,
            ),
            decision: authz_result.decision().into(),
        };

        // measure time how long request executes, before the result clone so the
        // clone cost is excluded from the latency measurement
        let decision_time_micro_sec = calculate_elapsed_time(start_time);

        let result =
            MultiIssuerAuthorizeResult::new(authz_result.clone(), request_id, dropped_tokens);

        // FROM THIS POINT WE ONLY MAKE LOGS

        // Log policy evaluation errors if any exist
        self.log_policy_evaluation_errors(
            &authz_info.diagnostics,
            "multi-issuer (no principal)",
            request_id,
        );

        let tokens_logging_info = LogTokensInfo::new(
            &used_tokens,
            self.config
                .authorization
                .decision_log_default_jwt_id
                .as_str(),
        );

        let multi_diagnostics = std::slice::from_ref(&authz_info.diagnostics);

        let trace_record_status = self.record_trace(
            request_id,
            self.trace_context(&request.options).as_ref(),
            &TracedDecision {
                action: &request.action,
                resource: &resource_uid,
                allowed: result.decision,
                custom_policies: request.custom_policies.as_ref(),
            },
            || token_facts(&used_tokens, &request.tokens).map(Arc::from),
        );

        // Decision log
        // we log decision log before debug log, to avoid cloning diagnostic info
        self.log_decision(
            request_id,
            &DecisionLogMetadata {
                action: request.action.clone(),
                resource: resource_uid.to_string(),
                decision_diagnostics: multi_diagnostics,
                decision_time: decision_time_micro_sec,
                principal: DecisionLogEntry::principal(
                    false, // No person principal for multi-issuer
                    false, // No workload principal for multi-issuer
                ),
                tokens_logging_info,
                decision: result.decision,
                pushed_data: pushed_data_info,
                batch_id: None,
                dropped_tokens: &result.dropped_tokens,
                trace_record_status,
                custom_policies: request.custom_policies.as_ref(),
            },
        );

        // DEBUG LOG
        // Log all result information about multi-issuer authorization
        let debug_log_fn = BaseLogEntry::new_system(LogLevel::DEBUG, request_id).with_fn(|base| {
            // usually debug log is disabled, so we build entities_json only when needed
            // error should newer happen here, because entities were built successfully before
            let entities_json: serde_json::Value = {
                // getting entities as json
                serialize_entities(&entities)
            };

            LogEntry::new(base)
                .set_auth_info(AuthorizationLogInfo {
                    action: request.action.clone(),
                    context: request.context.clone().unwrap_or(json!({})),
                    resource: resource_uid.to_string(),
                    entities: entities_json,
                    authorize_info: vec![authz_info.clone()],
                    authorized: result.decision,
                })
                .set_message("Result of multi-issuer authorize.".to_string())
        });
        self.config.log_service.log_fn(debug_log_fn);

        // Record metrics
        let decision = Decision::from(result.decision);
        self.config.metrics.record_evaluation(
            decision_time_micro_sec,
            decision,
            false,
            policy_metric_keys(multi_diagnostics, request.custom_policies.as_ref())
                .map(|key| (key, decision)),
        );

        Ok(result)
    }

    /// Evaluate a batch of multi-issuer authorization requests.
    ///
    /// Runs [`Self::multi_issuer_setup`] once (validates tokens, builds
    /// token/issuer entities), snapshots pushed data once in the batch method,
    /// and evaluates each item with its own resource entity and context. Every
    /// per-item decision-log
    /// entry carries the shared `batch_id` returned to the caller.
    ///
    /// Error partitioning:
    ///
    /// * Batch-level failures (validation, JWT verification, status-list
    ///   refresh, all-tokens-invalid) return `Err` and fail the whole call.
    /// * Per-item failures (invalid action UID, resource build, context
    ///   build, schema validation, Cedar request validation) surface as
    ///   `results[i] = Err(BatchItemError::…)` — they never fail other items.
    #[allow(clippy::too_many_lines)]
    pub(super) async fn authorize_multi_issuer_batch(
        &self,
        request: &BatchAuthorizeMultiIssuerRequest,
        custom_processor: Option<&Arc<dyn crate::jwt::CustomTokenProcessor>>,
    ) -> Result<
        BatchAuthorizeResponse<Result<MultiIssuerAuthorizeResult, BatchItemError>>,
        AuthorizeError,
    > {
        let batch_start_time = Utc::now();
        let batch_id = gen_uuid7();

        request
            .validate()
            .inspect_err(|e| self.config.metrics.record_authz_error(e))?;

        let MultiIssuerSetup {
            entities: setup_entities,
            used_tokens,
            dropped: dropped_tokens,
        } = self
            .multi_issuer_setup(batch_id, &request.tokens, custom_processor)
            .await?;

        // Atomic snapshot: pushed data captured once for the whole batch.
        let (pushed_data, pushed_data_info) = self.get_pushed_data();

        let schema = &self.config.policy_store.schema;
        let schema_ref = schema.as_ref().map(|s| &s.schema);

        let tokens_logging_info = LogTokensInfo::new(
            &used_tokens,
            self.config
                .authorization
                .decision_log_default_jwt_id
                .as_str(),
        );
        // Shared by the items below: the token references are built for the first
        // item whose record needs them, and the rest reuse them.
        let trace_tokens = OnceCell::new();
        let trace_token_facts = || {
            trace_tokens
                .get_or_init(|| token_facts(&used_tokens, &request.tokens).map(Arc::from))
                .clone()
        };
        let trace_context = self.trace_context(&request.options);

        let mut results = Vec::with_capacity(request.items.len());
        for (item_index, item) in request.items.iter().enumerate() {
            let item_start = Utc::now();
            let item_request_id = gen_uuid7();

            let (response, resource_uid) = match self.try_batch_item_multi_issuer(
                item,
                &setup_entities,
                &pushed_data,
                schema_ref,
                request.custom_policies.as_ref(),
            ) {
                Ok(decided) => decided,
                Err(e) => {
                    let item_err = classify_batch_item_error(&e, item_index);
                    self.config.metrics.record_authz_error(&e);
                    let log_entry = LogEntry::new(BaseLogEntry::new_decision(item_request_id))
                        .set_batch_id(batch_id)
                        .set_message(format!(
                            "Batch item {item_index} failed setup ({}) for batch {batch_id}",
                            item_err.category(),
                        ))
                        .set_error(item_err.to_string());
                    self.config.log_service.log_any(log_entry);
                    results.push(Err(item_err));
                    continue;
                },
            };

            let decision = response.decision() == cedar_policy::Decision::Allow;
            let decision_time_micro_sec = calculate_elapsed_time(item_start);

            let diagnostics =
                Diagnostics::new(response.diagnostics(), &self.config.policy_store.policies);
            self.log_policy_evaluation_errors(
                &diagnostics,
                "multi-issuer (no principal)",
                item_request_id,
            );

            let diagnostics_slice = std::slice::from_ref(&diagnostics);

            let trace_record_status = self.record_trace(
                item_request_id,
                trace_context.as_ref(),
                &TracedDecision {
                    action: &item.action,
                    resource: &resource_uid,
                    allowed: decision,
                    custom_policies: request.custom_policies.as_ref(),
                },
                trace_token_facts,
            );

            self.log_decision(
                item_request_id,
                &DecisionLogMetadata {
                    action: item.action.clone(),
                    resource: resource_uid.to_string(),
                    decision,
                    tokens_logging_info: tokens_logging_info.clone(),
                    decision_time: decision_time_micro_sec,
                    decision_diagnostics: diagnostics_slice,
                    principal: DecisionLogEntry::principal(false, false),
                    pushed_data: pushed_data_info.clone(),
                    batch_id: Some(batch_id),
                    dropped_tokens: &dropped_tokens,
                    trace_record_status,
                    custom_policies: request.custom_policies.as_ref(),
                },
            );

            if !decision {
                self.log_failed_diagnostics(diagnostics_slice, item_request_id, Some(batch_id));
            }

            let decision = Decision::from(decision);
            self.config.metrics.record_evaluation(
                decision_time_micro_sec,
                decision,
                false,
                policy_metric_keys(diagnostics_slice, request.custom_policies.as_ref())
                    .map(|key| (key, decision)),
            );

            results.push(Ok(MultiIssuerAuthorizeResult::new(
                response,
                item_request_id,
                dropped_tokens.clone(),
            )));
        }

        self.config.metrics.record_batch(request.items.len(), false);
        let batch_time_micro_sec = calculate_elapsed_time(batch_start_time);
        self.config.log_service.log_any(
            LogEntry::new(BaseLogEntry::new_system(LogLevel::INFO, batch_id))
                .set_batch_id(batch_id)
                .set_message(format!(
                    "Batch authorize (multi-issuer): {} items in {batch_time_micro_sec}μs",
                    request.items.len(),
                )),
        );

        Ok(BatchAuthorizeResponse::new(batch_id, results))
    }

    /// Per-item core of [`Self::authorize_multi_issuer_batch`]. Setup errors
    /// on one item are caught by the caller and returned as `Err(item_err)`.
    fn try_batch_item_multi_issuer(
        &self,
        item: &BatchItem,
        setup: &MultiIssuerSetupEntities,
        pushed_data: &HashMap<String, serde_json::Value>,
        schema_ref: Option<&cedar_policy::Schema>,
        custom_policies: Option<&CustomPolicies>,
    ) -> Result<(cedar_policy::Response, EntityUid), AuthorizeError> {
        let action =
            cedar_policy::EntityUid::from_str(&item.action).map_err(AuthorizeError::from)?;
        let resource = self
            .config
            .entity_builder
            .build_resource_entity(&item.resource)
            .map_err(|e| {
                AuthorizeError::MultiIssuerEntity(
                    crate::entity_builder::MultiIssuerEntityError::EntityCreationFailed(
                        e.to_string(),
                    ),
                )
            })?;
        let context = build_multi_issuer_context(
            item.context.clone(),
            &setup.tokens,
            schema_ref,
            &action,
            pushed_data,
        )?;

        let entities_data = AuthorizeEntitiesData {
            issuers: setup.issuers.clone(),
            tokens: setup.tokens.clone(),
            resource,
            default_entities: setup.default_entities.clone(),
        };
        let resource_uid = entities_data.resource.uid();
        let entities = entities_data
            .entities(schema_ref)
            .map_err(AuthorizeError::ValidateEntities)?;

        let response = self
            .execute_authorize(ExecuteAuthorizeParameters {
                entities: &entities,
                principal: None,
                action,
                resource: resource_uid.clone(),
                context,
                custom_policies,
            })
            .map_err(AuthorizeError::RequestValidation)?;

        Ok((response, resource_uid))
    }

    /// Evaluate Authorization Request with unsigned data.
    // This function handles unsigned authorization flow with entity building,
    // authorization checks, and logging. The complexity is inherent to the workflow.
    #[allow(clippy::too_many_lines)]
    pub(super) fn authorize_unsigned(
        &self,
        request: &RequestUnsigned,
    ) -> Result<AuthorizeResult, AuthorizeError> {
        let start_time = Utc::now();
        // We use uuid v7 because it is generated based on the time and sortable.
        // and we need sortable ids to use it in the sparkv database.
        // Sparkv store data in BTree. So we need have correct order of ids.
        //
        // Request ID should be passed to each log entry for tracing in logs and to get log entities from memory logger
        let request_id = gen_uuid7();

        let schema = &self.config.policy_store.schema;
        let schema_ref = schema.as_ref().map(|s| &s.schema);
        // Parse action UID.
        let action = cedar_policy::EntityUid::from_str(request.action.as_str())
            .map_err(AuthorizeError::from)
            .inspect_err(|e| self.config.metrics.record_authz_error(e))?;

        let UnsignedSetup {
            principal,
            built_entities,
        } = self.unsigned_setup(request.principal.as_ref())?;

        let resource = self
            .config
            .entity_builder
            .build_resource_entity(&request.resource)
            .map_err(|e| {
                let err = AuthorizeError::BuildEntity(e);
                self.config.metrics.record_authz_error(&err);
                err
            })?;
        let principal_uid = principal.as_ref().map(cedar_policy::Entity::uid);
        let resource_uid = resource.uid();

        // Capture pushed data info for logging before context is built
        let (pushed_data, pushed_data_info) = self.get_pushed_data();

        let context = build_context(
            &self.config,
            request.context.clone(),
            &built_entities,
            &action,
            &pushed_data,
        )
        .inspect_err(|e| self.config.metrics.record_authz_error(e))?;

        let entities = Entities::from_entities(principal.into_iter().chain([resource]), schema_ref)
            .map_err(|e| AuthorizeError::ValidateEntities(Box::new(e)))
            .inspect_err(|e| self.config.metrics.record_authz_error(e))?;

        let response = self
            .execute_authorize(ExecuteAuthorizeParameters {
                entities: &entities,
                principal: principal_uid.clone(),
                action: action.clone(),
                resource: resource_uid.clone(),
                context,
                custom_policies: request.custom_policies.as_ref(),
            })
            .map_err(AuthorizeError::RequestValidation)
            .inspect_err(|e| self.config.metrics.record_authz_error(e))?;

        // measure time how long request executes, before the result clone so the
        // clone cost is excluded from the latency measurement
        let decision_time_micro_sec = calculate_elapsed_time(start_time);

        let result = AuthorizeResult::new(response.clone(), request_id);

        // FROM THIS POINT WE ONLY MAKE LOGS

        let principal_label = principal_uid
            .as_ref()
            .map_or_else(|| "None".to_string(), ToString::to_string);

        let authz_info = AuthorizeInfo {
            principal: principal_label,
            diagnostics: Diagnostics::new(
                response.diagnostics(),
                &self.config.policy_store.policies,
            ),
            decision: response.decision().into(),
        };

        let debug_authorize_info = vec![authz_info.clone()];
        let diagnostics = std::slice::from_ref(&authz_info.diagnostics);

        // Log policy evaluation errors if any exist
        self.log_policy_evaluation_errors(
            &authz_info.diagnostics,
            &authz_info.principal,
            request_id,
        );

        let logged_principals = principal_uid.as_slice();

        let trace_record_status = self.record_trace(
            request_id,
            self.trace_context(&request.options).as_ref(),
            &TracedDecision {
                action: &request.action,
                resource: &resource_uid,
                allowed: result.decision,
                custom_policies: request.custom_policies.as_ref(),
            },
            || Ok(Arc::from([])),
        );

        // Decision log
        // we log decision log before debug log, to avoid cloning diagnostic info
        self.log_decision(
            request_id,
            &DecisionLogMetadata {
                action: request.action.clone(),
                resource: resource_uid.to_string(),
                decision: result.decision,
                tokens_logging_info: LogTokensInfo::empty(),
                decision_time: decision_time_micro_sec,
                decision_diagnostics: diagnostics,
                principal: DecisionLogEntry::all_principals(logged_principals),
                pushed_data: pushed_data_info,
                batch_id: None,
                dropped_tokens: &[],
                trace_record_status,
                custom_policies: request.custom_policies.as_ref(),
            },
        );

        // DEBUG LOG
        // Log all result information about both authorize checks.
        // Where principal is `"Jans::Workload"` and where principal is `"Jans::User"`.
        self.log_debug(
            request_id,
            &DebugLogMetadata {
                action: request.action.clone(),
                resource: resource_uid.to_string(),
                context: &request.context,
                entities: &entities,
                debug_authz_info: debug_authorize_info,
                decision: result.decision,
            },
        );

        if !result.decision {
            self.log_failed_diagnostics(diagnostics, request_id, None);
        }

        // Record metrics
        let decision = Decision::from(result.decision);
        self.config.metrics.record_evaluation(
            decision_time_micro_sec,
            decision,
            true,
            policy_metric_keys(diagnostics, request.custom_policies.as_ref())
                .map(|key| (key, decision)),
        );

        Ok(result)
    }

    /// Evaluate a batch of unsigned authorization requests.
    ///
    /// Runs [`Self::unsigned_setup`] once (principal + default entities), snapshots
    /// pushed data once in the batch method, then evaluates each item with its own
    /// resource entity and context. Every per-item decision-log entry carries the
    /// shared `batch_id` returned to the caller for audit correlation.
    ///
    /// Error partitioning:
    ///
    /// * Batch-level failures (validation, principal parse) return `Err` and
    ///   fail the whole call.
    /// * Per-item failures (invalid action UID, resource build, context
    ///   build, schema validation, Cedar request validation) surface as
    ///   `results[i] = Err(BatchItemError::…)` — they never fail other items.
    #[allow(clippy::too_many_lines)]
    pub(super) fn authorize_unsigned_batch(
        &self,
        request: &BatchAuthorizeUnsignedRequest,
    ) -> Result<BatchAuthorizeResponse<Result<AuthorizeResult, BatchItemError>>, AuthorizeError>
    {
        let batch_start_time = Utc::now();
        let batch_id = gen_uuid7();

        request
            .validate()
            .inspect_err(|e| self.config.metrics.record_authz_error(e))?;

        let UnsignedSetup {
            principal,
            built_entities,
        } = self.unsigned_setup(request.principal.as_ref())?;
        let principal_uid = principal.as_ref().map(cedar_policy::Entity::uid);

        // Atomic snapshot: pushed data captured once for the whole batch so
        // every item is evaluated against identical state.
        let (pushed_data, pushed_data_info) = self.get_pushed_data();

        let schema = &self.config.policy_store.schema;
        let schema_ref = schema.as_ref().map(|s| &s.schema);
        let trace_context = self.trace_context(&request.options);

        let mut results = Vec::with_capacity(request.items.len());
        for (item_index, item) in request.items.iter().enumerate() {
            let item_start = Utc::now();
            let item_request_id = gen_uuid7();

            let (response, resource_uid) = match self.try_batch_item_unsigned(
                item,
                principal.as_ref(),
                &built_entities,
                &pushed_data,
                schema_ref,
                request.custom_policies.as_ref(),
            ) {
                Ok(decided) => decided,
                Err(e) => {
                    let item_err = classify_batch_item_error(&e, item_index);
                    self.config.metrics.record_authz_error(&e);
                    let log_entry = LogEntry::new(BaseLogEntry::new_decision(item_request_id))
                        .set_batch_id(batch_id)
                        .set_message(format!(
                            "Batch item {item_index} failed setup ({}) for batch {batch_id}",
                            item_err.category(),
                        ))
                        .set_error(item_err.to_string());
                    self.config.log_service.log_any(log_entry);
                    results.push(Err(item_err));
                    continue;
                },
            };

            let decision = response.decision() == cedar_policy::Decision::Allow;
            let decision_time_micro_sec = calculate_elapsed_time(item_start);

            let diagnostics =
                Diagnostics::new(response.diagnostics(), &self.config.policy_store.policies);
            let principal_label = principal_uid
                .as_ref()
                .map_or_else(|| "None".to_string(), ToString::to_string);
            self.log_policy_evaluation_errors(&diagnostics, &principal_label, item_request_id);

            let logged_principals: Vec<EntityUid> = principal_uid.iter().cloned().collect();
            let diagnostics_slice = std::slice::from_ref(&diagnostics);

            let trace_record_status = self.record_trace(
                item_request_id,
                trace_context.as_ref(),
                &TracedDecision {
                    action: &item.action,
                    resource: &resource_uid,
                    allowed: decision,
                    custom_policies: request.custom_policies.as_ref(),
                },
                || Ok(Arc::from([])),
            );

            self.log_decision(
                item_request_id,
                &DecisionLogMetadata {
                    action: item.action.clone(),
                    resource: resource_uid.to_string(),
                    decision,
                    tokens_logging_info: LogTokensInfo::empty(),
                    decision_time: decision_time_micro_sec,
                    decision_diagnostics: diagnostics_slice,
                    principal: DecisionLogEntry::all_principals(&logged_principals),
                    pushed_data: pushed_data_info.clone(),
                    batch_id: Some(batch_id),
                    dropped_tokens: &[],
                    trace_record_status,
                    custom_policies: request.custom_policies.as_ref(),
                },
            );

            if !decision {
                self.log_failed_diagnostics(diagnostics_slice, item_request_id, Some(batch_id));
            }

            let decision = Decision::from(decision);
            self.config.metrics.record_evaluation(
                decision_time_micro_sec,
                decision,
                true,
                policy_metric_keys(diagnostics_slice, request.custom_policies.as_ref())
                    .map(|key| (key, decision)),
            );

            results.push(Ok(AuthorizeResult::new(response, item_request_id)));
        }

        self.config.metrics.record_batch(request.items.len(), true);
        let batch_time_micro_sec = calculate_elapsed_time(batch_start_time);
        self.config.log_service.log_any(
            LogEntry::new(BaseLogEntry::new_system(LogLevel::INFO, batch_id))
                .set_batch_id(batch_id)
                .set_message(format!(
                    "Batch authorize (unsigned): {} items in {batch_time_micro_sec}μs",
                    request.items.len(),
                )),
        );

        Ok(BatchAuthorizeResponse::new(batch_id, results))
    }

    /// Per-item core of [`Self::authorize_unsigned_batch`]. Kept separate so
    /// setup errors on a single item can be caught and returned as
    /// `Err(item_err)` without a large `match` in the loop body.
    fn try_batch_item_unsigned(
        &self,
        item: &BatchItem,
        principal: Option<&Entity>,
        built_entities: &BuiltEntities,
        pushed_data: &HashMap<String, serde_json::Value>,
        schema_ref: Option<&cedar_policy::Schema>,
        custom_policies: Option<&CustomPolicies>,
    ) -> Result<(cedar_policy::Response, EntityUid), AuthorizeError> {
        let action =
            cedar_policy::EntityUid::from_str(&item.action).map_err(AuthorizeError::from)?;
        let resource = self
            .config
            .entity_builder
            .build_resource_entity(&item.resource)
            .map_err(AuthorizeError::BuildEntity)?;
        let context = build_context(
            &self.config,
            item.context.clone(),
            built_entities,
            &action,
            pushed_data,
        )?;

        let resource_uid = resource.uid();
        let entities =
            Entities::from_entities(principal.cloned().into_iter().chain([resource]), schema_ref)
                .map_err(|e| AuthorizeError::ValidateEntities(Box::new(e)))?;

        let response = self
            .execute_authorize(ExecuteAuthorizeParameters {
                entities: &entities,
                principal: principal.map(Entity::uid),
                action,
                resource: resource_uid.clone(),
                context,
                custom_policies,
            })
            .map_err(AuthorizeError::RequestValidation)?;

        Ok((response, resource_uid))
    }

    /// Build the resource-independent setup for an unsigned request.
    ///
    /// Runs principal construction once so it can be reused across multiple
    /// items in a batch. Callers combine the result with a per-item
    /// [`EntityBuilder::build_resource_entity`] call and per-item context
    /// build to complete each authorization decision.
    fn unsigned_setup(
        &self,
        principal: Option<&EntityData>,
    ) -> Result<UnsignedSetup, AuthorizeError> {
        let UnsignedPrincipalBuild {
            principal,
            built_entities,
        } = self
            .config
            .entity_builder
            .build_unsigned_principal(principal)
            .inspect_err(|e| self.config.metrics.record_authz_error(e))?;
        Ok(UnsignedSetup {
            principal,
            built_entities,
        })
    }

    /// Build the resource-independent setup for a multi-issuer request.
    ///
    /// Validates tokens once and builds token/issuer entities once so they can
    /// be reused across every item in a batch. Callers combine the result
    /// with a per-item resource entity + per-item multi-issuer context to
    /// complete each authorization decision. Log entries carry `request_id`:
    /// the request id of a single call, or the batch id of a batch.
    async fn multi_issuer_setup(
        &self,
        request_id: Uuid,
        tokens: &[crate::TokenInput],
        custom_processor: Option<&Arc<dyn crate::jwt::CustomTokenProcessor>>,
    ) -> Result<MultiIssuerSetup, AuthorizeError> {
        let setup = async {
            let validator = self.config.jwt_service.multi_issuer_validator(
                Some(request_id),
                tokens,
                custom_processor,
                &self.config.policy_store.token_types,
                self.custom_token_timeout(),
            )?;
            MultiIssuerSetup::validate_and_build(
                validator,
                self.config.entity_builder.multi_issuer_entities_builder(),
                self.config.log_service.as_ref(),
            )
            .await
        };
        setup
            .await
            .map_err(AuthorizeError::from)
            .inspect_err(|e| self.config.metrics.record_authz_error(e))
    }

    /// Execute cedar policy `is_authorized` method to check
    /// if allowed make request with given parameters
    fn execute_authorize(
        &self,
        parameters: ExecuteAuthorizeParameters,
    ) -> Result<cedar_policy::Response, Box<cedar_policy::RequestValidationError>> {
        let has_principal = parameters.principal.is_some();

        let request_builder_base = cedar_policy::Request::builder()
            .action(parameters.action)
            .resource(parameters.resource)
            .context(parameters.context);

        let request = if let Some(schema) = &self.config.policy_store.schema {
            let request_builder = request_builder_base.schema(&schema.schema);
            match parameters.principal {
                Some(principal) => request_builder.principal(principal).build()?,
                None => request_builder.build()?,
            }
        } else {
            match parameters.principal {
                Some(principal) => request_builder_base.principal(principal).build(),
                None => request_builder_base.build(),
            }
        };

        let entities = parameters.entities;

        let evaluate = |policies: &PolicySet| -> StageOutcome {
            if has_principal {
                self.authorizer
                    .is_authorized(&request, policies, entities)
                    .into()
            } else {
                self.authorizer
                    .is_authorized_partial(&request, policies, entities)
                    .into()
            }
        };

        let internal_policy_set = self.config.policy_store.policies.get_set();

        let outcome = match parameters.custom_policies {
            // Both sets are always evaluated, so `reason` and `errors` name every policy involved.
            Some(custom) => evaluate(internal_policy_set).combine(evaluate(custom.policy_set())),
            None => evaluate(internal_policy_set),
        };

        Ok(outcome.into_response())
    }

    /// Log policy evaluation errors for diagnostics
    fn log_policy_evaluation_errors(
        &self,
        diagnostics: &Diagnostics,
        principal_name: &str,
        request_id: Uuid,
    ) {
        if !diagnostics.errors.is_empty() {
            let log_entry = LogEntry::new(BaseLogEntry::new_decision(request_id))
                .set_message(format!("Policy evaluation errors for {principal_name}"))
                .set_error(format!("{:?}", diagnostics.errors));
            self.config.log_service.log_any(log_entry);
        }
    }

    /// Logs a summary of all diagnostics errors when authorization is denied.
    ///
    /// This provides a consolidated view of all policy evaluation errors across all principals,
    /// complementing the per-principal error logs. Only logs when there are actual errors
    /// to avoid noise.
    fn log_failed_diagnostics(
        &self,
        diagnostics: &[Diagnostics],
        request_id: Uuid,
        batch_id: Option<Uuid>,
    ) {
        let all_errors: Vec<_> = diagnostics.iter().flat_map(|d| &d.errors).collect();

        if all_errors.is_empty() {
            return;
        }

        let serialized_errors = serde_json::to_string(&all_errors)
            .unwrap_or_else(|_| "failed to serialize diagnostics errors".to_string());

        let mut log_entry = LogEntry::new(BaseLogEntry::new_decision(request_id))
            .set_message(
                "Authorization denied: summary of all policy evaluation errors".to_string(),
            )
            .set_error(serialized_errors);
        if let Some(bid) = batch_id {
            log_entry = log_entry.set_batch_id(bid);
        }

        self.config.log_service.log_any(log_entry);
    }

    /// The host's TRACE context, shared by the records of one request; `None`
    /// when TRACE is disabled or the host passed no context.
    fn trace_context(&self, options: &AuthorizeOptions) -> Option<Arc<TraceContext>> {
        self.config.trace.as_ref()?;
        options.trace.clone().map(Arc::new)
    }

    /// Hands the TRACE record of one decision to the emitter; `None` when TRACE is
    /// disabled. `tokens` runs only when the record is built.
    fn record_trace(
        &self,
        request_id: Uuid,
        trace_context: Option<&Arc<TraceContext>>,
        decision: &TracedDecision,
        tokens: impl FnOnce() -> Result<Arc<[TokenRef]>, DraftError>,
    ) -> Option<TraceRecordStatus> {
        let trace = self.config.trace.as_ref()?;
        Some(
            trace.record(request_id, trace_context, &self.config.policy_store, || {
                Ok(DecisionFacts {
                    action: decision.action.to_string(),
                    resource_type: decision.resource.type_name().to_string(),
                    outcome: Outcome::from_allowed(decision.allowed),
                    tokens: tokens()?,
                    custom_policies: decision.custom_policies.map(Into::into),
                })
            }),
        )
    }

    /// Logs a decision log entry.
    fn log_decision(&self, request_id: Uuid, metadata: &DecisionLogMetadata) {
        let entry = BaseLogEntry::new_decision(request_id).with_fn(|base| DecisionLogEntry {
            base,
            policystore_id: self.config.policy_store.id.as_str().into(),
            policystore_version: self.config.policy_store.get_store_version().into(),
            bundle_hash: self.config.policy_store.bundle_hash(),
            principal: metadata.principal.clone(),
            lock_client_id: None,
            action: metadata.action.clone(),
            resource: metadata.resource.clone(),
            decision: metadata.decision.into(),
            tokens: metadata.tokens_logging_info.clone(),
            decision_time_micro_sec: metadata.decision_time,
            diagnostics: DiagnosticsSummary::from_diagnostics(metadata.decision_diagnostics),
            pushed_data: metadata.pushed_data.clone(),
            batch_id: metadata.batch_id,
            dropped_tokens: metadata.dropped_tokens.to_vec(),
            trace_record_status: metadata.trace_record_status,
            custom_policies: metadata.custom_policies.map(Into::into),
        });
        self.config.log_service.log_fn(entry);
    }

    /// Logs a debug log entry.
    fn log_debug(&self, request_id: Uuid, metadata: &DebugLogMetadata) {
        let debug_log_fn = BaseLogEntry::new_system(LogLevel::DEBUG, request_id).with_fn(|base| {
            // usually debug log is disabled, so we build entities_json only when needed
            // error should newer happen here, because entities were built successfully before
            let entities_json: serde_json::Value = {
                // getting entities as json
                serialize_entities(metadata.entities)
            };

            LogEntry::new(base)
                .set_auth_info(AuthorizationLogInfo {
                    action: metadata.action.clone(),
                    context: metadata.context.clone(),
                    resource: metadata.resource.clone(),
                    entities: entities_json,
                    authorize_info: metadata.debug_authz_info.clone(),
                    authorized: metadata.decision,
                })
                .set_message("Result of authorize.".to_string())
        });
        self.config.log_service.log_fn(debug_log_fn);
    }

    /// Returns metadata for policies matching the given unsigned request parameters.
    ///
    /// Builds entity type names from `EntityData` principals/resources and parses
    /// action strings, then delegates to `PoliciesContainer::get_matching_policies`.
    pub(super) fn get_matching_policies_unsigned(
        &self,
        principal: Option<&crate::EntityData>,
        actions: &[String],
        resources: &[crate::EntityData],
    ) -> Result<Vec<crate::PolicyMetadata>, AuthorizeError> {
        let principal_types = match principal {
            Some(p) => entity_data_to_type_names(std::slice::from_ref(p))?,
            None => HashSet::new(),
        };
        let action_uids = parse_action_uids(actions)?;
        let resource_types = entity_data_to_type_names(resources)?;

        Ok(self.config.policy_store.policies.get_matching_policies(
            &principal_types,
            &action_uids,
            &resource_types,
        ))
    }

    /// Returns metadata for policies matching the given multi-issuer request parameters.
    ///
    /// Validates tokens and extracts principal entity types from them, then
    /// delegates to `PoliciesContainer::get_matching_policies`.
    pub(super) async fn get_matching_policies_multi_issuer(
        &self,
        tokens: &[crate::TokenInput],
        actions: &[String],
        resources: &[crate::EntityData],
        custom_processor: Option<&Arc<dyn crate::jwt::CustomTokenProcessor>>,
    ) -> Result<Vec<crate::PolicyMetadata>, AuthorizeError> {
        // The result has no request id, so the token logs carry none either.
        let mut validator = self.config.jwt_service.multi_issuer_validator(
            None,
            tokens,
            custom_processor,
            &self.config.policy_store.token_types,
            self.custom_token_timeout(),
        )?;
        let mut principal_types: HashSet<cedar_policy::EntityTypeName> = HashSet::new();
        while let Some(jwt::CheckedToken { outcome, .. }) = validator.next().await? {
            match outcome {
                jwt::TokenValidation::Accepted(validated) => {
                    principal_types.insert(validated.token_type.entity_type().cedar().clone());
                },
                jwt::TokenValidation::Dropped(_) => {},
            }
        }
        validator.ensure_any_validated()?;

        let action_uids = parse_action_uids(actions)?;
        let resource_types = entity_data_to_type_names(resources)?;

        Ok(self.config.policy_store.policies.get_matching_policies(
            &principal_types,
            &action_uids,
            &resource_types,
        ))
    }

    fn custom_token_timeout(&self) -> Option<std::time::Duration> {
        match self
            .config
            .authorization
            .custom_token_processor_timeout_millis
        {
            0 => None,
            ms => Some(std::time::Duration::from_millis(ms)),
        }
    }

    /// Merged annotations of the given policies. Lossy on duplicate keys;
    /// see [`crate::common::policy_store::PoliciesContainer::annotations_map`].
    pub(super) fn annotations_map<'a>(
        &self,
        ids: impl IntoIterator<Item = &'a PolicyId>,
    ) -> HashMap<String, String> {
        self.config.policy_store.policies.annotations_map(ids)
    }

    /// All values of annotation `key` across the given policies;
    /// see [`crate::common::policy_store::PoliciesContainer::annotation_values`].
    pub(super) fn annotation_values<'a>(
        &self,
        ids: impl IntoIterator<Item = &'a PolicyId>,
        key: &str,
    ) -> Vec<String> {
        self.config
            .policy_store
            .policies
            .annotation_values(ids, key)
    }

    /// Annotations of the given policies grouped by policy ID;
    /// see [`crate::common::policy_store::PoliciesContainer::annotations_by_policy`].
    pub(super) fn annotations_by_policy<'a>(
        &self,
        ids: impl IntoIterator<Item = &'a PolicyId>,
    ) -> HashMap<String, HashMap<String, String>> {
        self.config.policy_store.policies.annotations_by_policy(ids)
    }
}

/// Parse entity type names from `EntityData` slices.
fn entity_data_to_type_names(
    entities: &[crate::EntityData],
) -> Result<HashSet<cedar_policy::EntityTypeName>, AuthorizeError> {
    entities
        .iter()
        .map(|e| {
            cedar_policy::EntityTypeName::from_str(&e.cedar_mapping.entity_type)
                .map_err(|e| AuthorizeError::IdentifierParsing(e.into()))
        })
        .collect()
}

/// Parse action strings into `EntityUid` set.
fn parse_action_uids(actions: &[String]) -> Result<HashSet<EntityUid>, AuthorizeError> {
    actions
        .iter()
        .map(|a| EntityUid::from_str(a).map_err(Into::into))
        .collect()
}

impl TrustedIssuerLoadingInfo for Authz {
    fn is_trusted_issuer_loaded_by_name(&self, issuer_name: &str) -> bool {
        self.config
            .jwt_service
            .is_trusted_issuer_loaded_by_name(issuer_name)
    }

    fn is_trusted_issuer_loaded_by_iss(&self, iss_claim: &str) -> bool {
        self.config
            .jwt_service
            .is_trusted_issuer_loaded_by_iss(iss_claim)
    }

    fn total_issuers(&self) -> usize {
        self.config.jwt_service.total_issuers()
    }

    fn loaded_trusted_issuers_count(&self) -> usize {
        self.config.jwt_service.loaded_trusted_issuers_count()
    }

    fn loaded_trusted_issuer_ids(&self) -> HashSet<String> {
        self.config.jwt_service.loaded_trusted_issuer_ids()
    }

    fn failed_trusted_issuer_ids(&self) -> HashSet<String> {
        self.config.jwt_service.failed_trusted_issuer_ids()
    }
}

fn calculate_elapsed_time(start_time: chrono::DateTime<Utc>) -> i64 {
    let since_start = Utc::now().signed_duration_since(start_time);
    since_start.num_microseconds().unwrap_or(
        //overflow (exceeding 2^63 microseconds in either direction)
        i64::MAX,
    )
}

/// The `policy_stats` keys one decision counts under. A custom set counts once under its own key,
/// so tenant-written policy ids cannot grow the map.
fn policy_metric_keys<'a>(
    diagnostics: &'a [Diagnostics],
    custom_policies: Option<&'a CustomPolicies>,
) -> impl Iterator<Item = &'a str> {
    let ids = diagnostics
        .iter()
        .flat_map(|d| d.reason.iter())
        .map(|policy| policy.id.as_str());
    let custom_key = custom_policies
        .filter(|custom| ids.clone().any(|id| custom.contains(id)))
        .map(CustomPolicies::metrics_key);

    ids.filter(move |id| !custom_policies.is_some_and(|custom| custom.contains(id)))
        .chain(custom_key)
}

fn serialize_entities(entities: &Entities) -> serde_json::Value {
    entities.to_json_value().unwrap_or(serde_json::Value::Null)
}

/// Helper struct to hold named parameters for [`Authz::log_decision`] method.
struct DecisionLogMetadata<'a> {
    action: String,
    resource: String,
    principal: Vec<smol_str::SmolStr>,
    tokens_logging_info: LogTokensInfo,
    decision_diagnostics: &'a [Diagnostics],
    decision_time: i64,
    decision: bool,
    pushed_data: Option<PushedDataInfo>,
    /// Shared correlation id when this entry is part of a batch call.
    /// Indexed in the decision-log entry — see [`DecisionLogEntry::batch_id`].
    batch_id: Option<Uuid>,
    /// Tokens dropped from a multi-issuer decision. Empty (and omitted from the
    /// logged entry) for single-issuer and unsigned paths.
    dropped_tokens: &'a [DroppedToken],
    /// `None` when TRACE is disabled.
    trace_record_status: Option<TraceRecordStatus>,
    custom_policies: Option<&'a CustomPolicies>,
}

/// The decision [`Authz::record_trace`] records.
struct TracedDecision<'a> {
    action: &'a str,
    resource: &'a EntityUid,
    allowed: bool,
    custom_policies: Option<&'a CustomPolicies>,
}

/// Helper struct to hold named parameters for [`Authz::log_debug`] method.
struct DebugLogMetadata<'a> {
    action: String,
    resource: String,
    context: &'a serde_json::Value,
    entities: &'a Entities,
    debug_authz_info: Vec<AuthorizeInfo>,
    decision: bool,
}

/// Helper struct to hold named parameters for [`Authz::execute_authorize`] method.
struct ExecuteAuthorizeParameters<'a> {
    entities: &'a Entities,
    principal: Option<EntityUid>,
    action: EntityUid,
    resource: EntityUid,
    context: cedar_policy::Context,
    custom_policies: Option<&'a CustomPolicies>,
}

/// Resource-independent setup shared across all items in an unsigned batch.
///
/// Built once via [`Authz::unsigned_setup`] and combined with a per-item
/// resource entity + context by the caller.
struct UnsignedSetup {
    principal: Option<Entity>,
    built_entities: BuiltEntities,
}

/// Structure to hold entites created from tokens
#[derive(Debug)]
pub(super) struct AuthorizeEntitiesData {
    pub issuers: HashSet<Entity>,
    pub tokens: HashMap<ContextKey, Entity>,
    pub resource: Entity,
    pub default_entities: DefaultEntities,
}

impl AuthorizeEntitiesData {
    /// Create iterator to get all entities
    ///
    /// This method merges request entities with default entities, where default entities
    /// (from the policy store) take precedence over request-supplied entities in case of
    /// UID conflicts. This ensures that policy-store entities — which represent
    /// change-controlled, trusted shared state — cannot be overwritten by attacker-controlled
    /// request data.
    fn into_iter(self) -> impl Iterator<Item = Entity> {
        let capacity = 1usize // resource
            .saturating_add(self.issuers.len())
            .saturating_add(self.tokens.len())
            .saturating_add(self.default_entities.inner.len());
        let mut merged_entities: HashMap<EntityUid, Entity> = HashMap::with_capacity(capacity);

        // Add request entities first (these may be overwritten by default entities)
        merged_entities.insert(self.resource.uid(), self.resource);
        merged_entities.extend(self.issuers.into_iter().map(|e| (e.uid(), e)));
        merged_entities.extend(self.tokens.into_values().map(|e| (e.uid(), e)));

        // Add default entities last (these take precedence over request entities if UID conflicts exist)
        merged_entities.extend(
            Arc::try_unwrap(self.default_entities.inner)
                .unwrap_or_else(|arc| (*arc).clone())
                .into_values()
                .map(|e| (e.uid(), e)),
        );

        merged_entities.into_values()
    }

    /// Collect all entities to [`cedar_policy::Entities`]
    pub(crate) fn entities(
        self,
        schema: Option<&cedar_policy::Schema>,
    ) -> Result<cedar_policy::Entities, Box<cedar_policy::entities_errors::EntitiesError>> {
        Entities::from_entities(self.into_iter(), schema).map_err(Box::new)
    }
}

#[cfg(test)]
mod bundle_hash_tests {
    use std::sync::Arc;
    use std::time::Duration;

    use super::*;
    use crate::authz::metrics::{MetricsCollector, MetricsMode};
    use crate::common::policy_store::archive_handler::ArchiveLimits;
    use crate::common::policy_store::test_utils::{PolicyStoreTestBuilder, fixtures};
    use crate::context_data_api::{DataStore, DataStoreConfig};
    use crate::http::{HttpClient, HttpClientConfig};
    use crate::init::authz_builder::build_authz;
    use crate::init::policy_store::parse_cjar_bytes;
    use crate::init::policy_store_refresh::AuthzRebuilder;
    use crate::log::TEST_LOGGER;
    use crate::trace::TraceRecorder;
    use crate::trace::test_utils::CjarStore;
    use crate::{AuthorizationConfig, JwtConfig};

    /// `builder`'s archive parsed the way bootstrap parses it.
    pub(super) async fn parsed_store(builder: &PolicyStoreTestBuilder) -> CjarStore {
        let bytes = builder.build_archive().expect("test archive builds");
        let bundle_hash = jans_trace_core::inputs::compute_bundle_hash(&bytes);
        let store = parse_cjar_bytes(
            bytes,
            crate::init::policy_store::LoadOptions {
                archive_limits: ArchiveLimits::default(),
                read: crate::common::policy_store::formats::ReadOptions::for_test(false),
            },
        )
        .await
        .expect("test archive parses")
        .store;
        CjarStore { store, bundle_hash }
    }

    /// What the refresh worker rebuilds `Authz` with, around `log` and `metrics`.
    pub(super) fn rebuilder(log: Logger, metrics: Arc<MetricsCollector>) -> AuthzRebuilder {
        AuthzRebuilder {
            jwt_config: JwtConfig::new_without_validation(),
            authorization_config: AuthorizationConfig::default(),
            http_client: HttpClient::new(HttpClientConfig {
                max_retries: 0,
                retry_delay: Duration::from_millis(1),
                request_timeout: Duration::from_secs(2),
                max_response_size_bytes: None,
            })
            .expect("http client should be constructed"),
            log,
            data_store: Arc::new(
                DataStore::new(DataStoreConfig::default(), metrics.clone())
                    .expect("data store should be created"),
            ),
            metrics,
        }
    }

    /// The `Authz` bootstrap builds from `store`, with the same services `rebuilder` holds.
    pub(super) async fn bootstrap(
        rebuilder: &AuthzRebuilder,
        store: PolicyStoreWithID,
        trace: Option<TraceRecorder>,
    ) -> Authz {
        build_authz(
            store,
            &rebuilder.jwt_config,
            &rebuilder.authorization_config,
            rebuilder.http_client.clone(),
            &rebuilder.log,
            rebuilder.data_store.clone(),
            rebuilder.metrics.clone(),
            None,
            trace,
        )
        .await
        .expect("bootstrap Authz should build")
    }

    /// A refreshed store carries its own `bundle_hash`, while an `Authz`
    /// snapshot taken before the swap keeps the hash of the store it decided with.
    #[tokio::test]
    async fn refresh_with_new_archive_changes_bundle_hash() {
        let CjarStore {
            store: first,
            bundle_hash: first_hash,
        } = parsed_store(&fixtures::minimal_valid()).await;
        let CjarStore {
            store: second,
            bundle_hash: second_hash,
        } = parsed_store(&fixtures::minimal_valid().with_version("2.0.0")).await;
        assert_ne!(first_hash, second_hash, "the two archives should differ");

        let rebuilder = rebuilder(
            TEST_LOGGER.clone(),
            Arc::new(MetricsCollector::new(MetricsMode::Disabled)),
        );
        let bootstrap = bootstrap(&rebuilder, first, None).await;
        let swap = arc_swap::ArcSwap::from_pointee(bootstrap);

        let snapshot = swap.load_full();
        let refreshed = rebuilder
            .rebuild(second, &snapshot)
            .await
            .expect("refreshed Authz should build");
        swap.store(Arc::new(refreshed));

        assert_eq!(
            swap.load().config.policy_store.bundle_hash(),
            Some(second_hash),
            "the refreshed Authz should carry the new archive's bundle_hash"
        );
        assert_eq!(
            snapshot.config.policy_store.bundle_hash(),
            Some(first_hash),
            "a snapshot held across the refresh keeps the old bundle_hash"
        );
    }
}

#[cfg(test)]
mod trace_record_tests {
    use std::sync::Arc;

    use tokio::sync::mpsc;

    use super::bundle_hash_tests::{bootstrap, parsed_store, rebuilder};
    use super::*;
    use crate::app_types::PdpID;
    use crate::authz::metrics::{MetricsCollector, MetricsMode};
    use crate::authz::request::{BatchAuthorizeMultiIssuerRequest, BatchAuthorizeUnsignedRequest};
    use crate::common::policy_store::test_utils::fixtures;
    use crate::log::test_support::PopLogValues;
    use crate::log::{LogStrategy, TEST_LOGGER};
    use crate::trace::test_utils::{CjarStore, dolphin_token, multi_issuer_store};
    use crate::trace::{CustomPolicyFacts, DraftQueue, Outcome, TraceRecorder};
    use crate::{
        CustomTokenError, CustomTokenProcessor, LogConfig, LogStorage, LogTtl, LogTypeConfig,
        MemoryLogConfig, ProcessedTokenClaims, TokenInput,
    };

    fn with_trace() -> AuthorizeOptions {
        AuthorizeOptions::with_trace(TraceContext::new(
            "exec-1".to_string(),
            "https://gateway.example.com".to_string(),
            "workload-1".to_string(),
        ))
    }

    fn entity(entity_type: &str, id: &str) -> EntityData {
        serde_json::from_value::<EntityData>(json!({
            "cedar_entity_mapping": {"entity_type": entity_type, "id": id},
        }))
        .expect("test entity data")
    }

    fn request(options: AuthorizeOptions) -> RequestUnsigned {
        RequestUnsigned {
            principal: Some(entity("TestApp::User", "u1")),
            action: "TestApp::Action::\"read\"".to_string(),
            resource: entity("TestApp::Resource", "r1"),
            context: json!({}),
            options,
            custom_policies: None,
        }
    }

    fn read_item(resource_id: &str) -> BatchItem {
        BatchItem {
            resource: entity("TestApp::Resource", resource_id),
            action: "TestApp::Action::\"read\"".to_string(),
            context: json!({}),
        }
    }

    fn unsigned_batch(options: AuthorizeOptions) -> BatchAuthorizeUnsignedRequest {
        BatchAuthorizeUnsignedRequest::new(
            Some(entity("TestApp::User", "u1")),
            vec![read_item("r1"), read_item("r2"), read_item("r3")],
        )
        .with_options(options)
    }

    fn dolphin_item(action: &str, resource_id: &str) -> BatchItem {
        BatchItem {
            resource: entity("Dolphin::Resource", resource_id),
            action: action.to_string(),
            context: json!({}),
        }
    }

    fn drain<T>(rx: &mut mpsc::Receiver<T>) -> Vec<T> {
        std::iter::from_fn(|| rx.try_recv().ok()).collect()
    }

    fn memory_log() -> Logger {
        Arc::new(LogStrategy::new(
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

    #[tokio::test]
    async fn valid_unsigned_decision_is_emitted() {
        let metrics = Arc::new(MetricsCollector::new(MetricsMode::Local));
        let (tx, mut rx) = mpsc::channel(1);
        let recorder =
            TraceRecorder::new(DraftQueue::from(tx), TEST_LOGGER.clone(), metrics.clone());
        let rebuilder = rebuilder(TEST_LOGGER.clone(), metrics.clone());
        let authz = bootstrap(
            &rebuilder,
            parsed_store(&fixtures::minimal_valid()).await.store,
            Some(recorder),
        )
        .await;

        let result = authz
            .authorize_unsigned(&request(with_trace()))
            .expect("the decision should be made");

        let draft = rx
            .try_recv()
            .expect("the decision should reach the emitter");
        assert_eq!(
            draft.record_id.to_string(),
            result.request_id,
            "record_id is the request_id of the decision"
        );
        assert_eq!(
            draft.decision.action, "TestApp::Action::\"read\"",
            "action as requested"
        );
        assert_eq!(
            draft.decision.resource_type, "TestApp::Resource",
            "resource type of the resource uid"
        );
        assert_eq!(draft.decision.outcome, Outcome::Allow, "allow-all policy");
        assert!(
            draft.decision.tokens.is_empty(),
            "an unsigned decision uses no tokens"
        );
        assert_eq!(
            metrics
                .snapshot_and_reset()
                .operational_stats
                .get("trace.emitted"),
            Some(&1),
            "the emitted record should be counted"
        );
    }

    #[tokio::test]
    async fn untraceable_store_is_warned_once_when_authz_is_built() {
        let log = memory_log();
        let metrics = Arc::new(MetricsCollector::new(MetricsMode::Disabled));
        let recorder = TraceRecorder::new(DraftQueue::default(), log.clone(), metrics.clone());
        let rebuilder = rebuilder(log.clone(), metrics);
        let store = parsed_store(&fixtures::minimal_valid().with_version(""))
            .await
            .store;
        let is_store_warning = |entry: &serde_json::Value| {
            entry["level"] == "WARN"
                && entry["msg"]
                    .as_str()
                    .is_some_and(|message| message.contains("trace.policy"))
        };

        let authz = bootstrap(&rebuilder, store, Some(recorder)).await;
        assert_eq!(
            log.pop_log_values()
                .iter()
                .filter(|entry| is_store_warning(entry))
                .count(),
            1,
            "building an Authz on a store that cannot back a record should warn once"
        );

        for _ in 0..2 {
            authz
                .authorize_unsigned(&request(with_trace()))
                .expect("the decision should be made");
            let logs = log.pop_log_values();
            let status = logs
                .iter()
                .find(|entry| entry["log_kind"] == "Decision")
                .and_then(|entry| entry["trace_record_status"].as_str());
            assert_eq!(
                status,
                Some("not_emitted_invalid_field"),
                "the store cannot back a record"
            );
            assert!(
                !logs.iter().any(is_store_warning),
                "a decision should not repeat the warning given when the Authz was built"
            );
        }
    }

    #[tokio::test]
    async fn decision_log_carries_status_only_with_trace() {
        for (trace, expected) in [(true, Some("not_emitted_no_endpoint")), (false, None)] {
            let log = memory_log();
            let metrics = Arc::new(MetricsCollector::new(MetricsMode::Disabled));
            let recorder = trace
                .then(|| TraceRecorder::new(DraftQueue::default(), log.clone(), metrics.clone()));
            let rebuilder = rebuilder(log.clone(), metrics);
            let authz = bootstrap(
                &rebuilder,
                parsed_store(&fixtures::minimal_valid()).await.store,
                recorder,
            )
            .await;
            log.pop_logs();

            authz
                .authorize_unsigned(&request(with_trace()))
                .expect("the decision should be made");

            let decision_log = log
                .pop_log_values()
                .into_iter()
                .find(|entry| entry["log_kind"] == "Decision")
                .expect("the decision should be logged");
            assert_eq!(
                decision_log
                    .get("trace_record_status")
                    .and_then(serde_json::Value::as_str),
                expected,
                "trace_record_status with TRACE enabled: {trace}"
            );
        }
    }

    #[tokio::test]
    async fn trace_disabled_adds_no_metric_keys() {
        let metrics = Arc::new(MetricsCollector::new(MetricsMode::Local));
        let rebuilder = rebuilder(TEST_LOGGER.clone(), metrics.clone());
        let authz = bootstrap(
            &rebuilder,
            parsed_store(&fixtures::minimal_valid()).await.store,
            None,
        )
        .await;

        authz
            .authorize_unsigned(&request(with_trace()))
            .expect("the decision should be made");

        let stats = metrics.snapshot_and_reset().operational_stats;
        assert_eq!(
            stats.get("authz.requests_total"),
            Some(&1),
            "the decision itself should be counted"
        );
        let trace_keys: Vec<_> = stats
            .keys()
            .filter(|key| key.starts_with("trace."))
            .collect();
        assert!(
            trace_keys.is_empty(),
            "TRACE disabled should add no trace.* keys, got {trace_keys:?}"
        );
    }

    #[tokio::test]
    async fn unsigned_batch_of_three_sends_three_drafts_in_order() {
        let metrics = Arc::new(MetricsCollector::new(MetricsMode::Disabled));
        let (tx, mut rx) = mpsc::channel(4);
        let recorder =
            TraceRecorder::new(DraftQueue::from(tx), TEST_LOGGER.clone(), metrics.clone());
        let rebuilder = rebuilder(TEST_LOGGER.clone(), metrics);
        let authz = bootstrap(
            &rebuilder,
            parsed_store(&fixtures::minimal_valid()).await.store,
            Some(recorder),
        )
        .await;

        let response = authz
            .authorize_unsigned_batch(&unsigned_batch(with_trace()))
            .expect("the batch should be decided");

        let drafts = drain(&mut rx);
        let record_ids: Vec<String> = drafts
            .iter()
            .map(|draft| draft.record_id.to_string())
            .collect();
        let request_ids: Vec<String> = response
            .results
            .iter()
            .map(|result| {
                result
                    .as_ref()
                    .expect("every item should be decided")
                    .request_id
                    .clone()
            })
            .collect();
        assert_eq!(
            record_ids, request_ids,
            "one record per item, in item order, each with the item's request_id"
        );
        let unique: HashSet<&String> = record_ids.iter().collect();
        assert_eq!(unique.len(), 3, "every item has its own record_id");
    }

    #[tokio::test]
    async fn valid_multi_issuer_decision_is_emitted() {
        let metrics = Arc::new(MetricsCollector::new(MetricsMode::Disabled));
        let (tx, mut rx) = mpsc::channel(1);
        let recorder =
            TraceRecorder::new(DraftQueue::from(tx), TEST_LOGGER.clone(), metrics.clone());
        let rebuilder = rebuilder(TEST_LOGGER.clone(), metrics);
        let authz = bootstrap(
            &rebuilder,
            parsed_store(&multi_issuer_store()).await.store,
            Some(recorder),
        )
        .await;
        let request = AuthorizeMultiIssuerRequest::new(
            vec![dolphin_token()],
            entity("Dolphin::Resource", "d1"),
            "Dolphin::Action::\"Read\"".to_string(),
        )
        .with_options(with_trace());

        let result = authz
            .authorize_multi_issuer(&request, None)
            .await
            .expect("the decision should be made");

        let draft = rx
            .try_recv()
            .expect("the decision should reach the emitter");
        assert_eq!(
            draft.record_id.to_string(),
            result.request_id,
            "record_id is the request_id of the decision"
        );
        assert_eq!(
            draft.decision.resource_type, "Dolphin::Resource",
            "resource type of the resource uid"
        );
        let tokens: Vec<_> = draft
            .decision
            .tokens
            .iter()
            .map(|token| (token.issuer.to_string(), token.token_type.as_str()))
            .collect();
        assert_eq!(
            tokens,
            [(
                "https://idp.dolphin.sea".to_string(),
                "Dolphin::Access_Token"
            )],
            "the record references the token the decision used"
        );
    }

    /// Accepts any payload as a `Sonar::Api_Key`, with no claims.
    struct SonarProcessor;

    #[cfg_attr(
        not(any(target_arch = "wasm32", target_arch = "wasm64")),
        async_trait::async_trait
    )]
    #[cfg_attr(any(target_arch = "wasm32", target_arch = "wasm64"), async_trait::async_trait(?Send))]
    impl CustomTokenProcessor for SonarProcessor {
        async fn process(
            &self,
            _mapping: &str,
            payload: &str,
        ) -> Result<ProcessedTokenClaims, CustomTokenError> {
            Ok(ProcessedTokenClaims::new(HashMap::new(), payload))
        }
    }

    /// The issuer id in a custom token's reference is the one validation gives the
    /// token, not one the test chooses.
    #[tokio::test]
    async fn custom_token_is_recorded_by_its_issuer_urn() {
        let metrics = Arc::new(MetricsCollector::new(MetricsMode::Disabled));
        let (tx, mut rx) = mpsc::channel(1);
        let recorder =
            TraceRecorder::new(DraftQueue::from(tx), TEST_LOGGER.clone(), metrics.clone());
        let rebuilder = rebuilder(TEST_LOGGER.clone(), metrics);
        let authz = bootstrap(
            &rebuilder,
            parsed_store(&multi_issuer_store()).await.store,
            Some(recorder),
        )
        .await;
        let request = AuthorizeMultiIssuerRequest::new(
            vec![
                dolphin_token(),
                TokenInput::new("Sonar::Api_Key".to_string(), "sonar-key-1".to_string()),
            ],
            entity("Dolphin::Resource", "d1"),
            "Dolphin::Action::\"Read\"".to_string(),
        )
        .with_options(with_trace());
        let processor: Arc<dyn CustomTokenProcessor> = Arc::new(SonarProcessor);

        authz
            .authorize_multi_issuer(&request, Some(&processor))
            .await
            .expect("the decision should be made");

        let draft = rx
            .try_recv()
            .expect("the decision should reach the emitter");
        let tokens: Vec<_> = draft
            .decision
            .tokens
            .iter()
            .map(|token| (token.issuer.to_string(), token.token_type.as_str()))
            .collect();
        assert_eq!(
            tokens,
            [
                (
                    "https://idp.dolphin.sea".to_string(),
                    "Dolphin::Access_Token"
                ),
                (
                    "urn:jans:cedarling:custom-issuer:sonar".to_string(),
                    "Sonar::Api_Key"
                ),
            ],
            "the custom token is named by its issuer name lowercased, the JWT by its iss"
        );
    }

    #[tokio::test]
    async fn unsigned_batch_records_share_the_trace_context() {
        let metrics = Arc::new(MetricsCollector::new(MetricsMode::Disabled));
        let (tx, mut rx) = mpsc::channel(4);
        let recorder =
            TraceRecorder::new(DraftQueue::from(tx), TEST_LOGGER.clone(), metrics.clone());
        let rebuilder = rebuilder(TEST_LOGGER.clone(), metrics);
        let authz = bootstrap(
            &rebuilder,
            parsed_store(&fixtures::minimal_valid()).await.store,
            Some(recorder),
        )
        .await;

        authz
            .authorize_unsigned_batch(&unsigned_batch(with_trace()))
            .expect("the batch should be decided");

        let drafts = drain(&mut rx);
        assert_eq!(drafts.len(), 3, "every item should have a record");
        assert!(
            drafts
                .iter()
                .all(|draft| Arc::ptr_eq(&draft.trace, &drafts[0].trace)),
            "records of one batch should share its trace context instead of copying it"
        );
    }

    #[tokio::test]
    async fn multi_issuer_batch_records_share_the_trace_context_and_tokens() {
        let metrics = Arc::new(MetricsCollector::new(MetricsMode::Disabled));
        let (tx, mut rx) = mpsc::channel(4);
        let recorder =
            TraceRecorder::new(DraftQueue::from(tx), TEST_LOGGER.clone(), metrics.clone());
        let rebuilder = rebuilder(TEST_LOGGER.clone(), metrics);
        let authz = bootstrap(
            &rebuilder,
            parsed_store(&multi_issuer_store()).await.store,
            Some(recorder),
        )
        .await;
        let request = BatchAuthorizeMultiIssuerRequest::new(
            vec![dolphin_token()],
            vec![
                dolphin_item("Dolphin::Action::\"Read\"", "d1"),
                dolphin_item("Dolphin::Action::\"Read\"", "d2"),
            ],
        )
        .with_options(with_trace());

        authz
            .authorize_multi_issuer_batch(&request, None)
            .await
            .expect("the batch should be decided");

        let drafts = drain(&mut rx);
        assert_eq!(drafts.len(), 2, "every item should have a record");
        assert!(
            Arc::ptr_eq(&drafts[0].trace, &drafts[1].trace),
            "records of one batch should share its trace context instead of copying it"
        );
        assert!(
            Arc::ptr_eq(&drafts[0].decision.tokens, &drafts[1].decision.tokens),
            "records of one batch should share its token references instead of copying them"
        );
    }

    #[tokio::test]
    async fn every_authorize_path_records_the_custom_policies() {
        const READ: &str = "Dolphin::Action::\"Read\"";
        let metrics = Arc::new(MetricsCollector::new(MetricsMode::Disabled));
        let (tx, mut rx) = mpsc::channel(4);
        let recorder =
            TraceRecorder::new(DraftQueue::from(tx), TEST_LOGGER.clone(), metrics.clone());
        let rebuilder = rebuilder(TEST_LOGGER.clone(), metrics);
        let authz = bootstrap(
            &rebuilder,
            parsed_store(&multi_issuer_store()).await.store,
            Some(recorder),
        )
        .await;
        let custom = CustomPolicies::compile("tenant-1", "forbid(principal, action, resource);")
            .expect("the policy text should compile");
        let mut assert_named = |path: &str| {
            let draft = rx.try_recv().expect(path);
            assert_eq!(
                draft.decision.custom_policies,
                Some(CustomPolicyFacts::from(&custom)),
                "{path} should record the custom policies"
            );
        };

        // The schema of this store wants `tokens`, which only multi-issuer calls fill in.
        let context = json!({"tokens": {"total_token_count": 0}});
        let unsigned = RequestUnsigned {
            principal: None,
            action: READ.to_string(),
            resource: entity("Dolphin::Resource", "d1"),
            context: context.clone(),
            options: with_trace(),
            custom_policies: Some(custom.clone()),
        };
        authz
            .authorize_unsigned(&unsigned)
            .expect("the decision should be made");
        assert_named("authorize");

        let batch = BatchAuthorizeUnsignedRequest::new(
            None,
            vec![BatchItem {
                context,
                ..dolphin_item(READ, "d1")
            }],
        )
        .with_options(with_trace())
        .with_custom_policies(custom.clone());
        authz
            .authorize_unsigned_batch(&batch)
            .expect("the batch should be decided");
        assert_named("authorize_batch");

        let multi_issuer = AuthorizeMultiIssuerRequest::new(
            vec![dolphin_token()],
            entity("Dolphin::Resource", "d1"),
            READ.to_string(),
        )
        .with_options(with_trace())
        .with_custom_policies(custom.clone());
        authz
            .authorize_multi_issuer(&multi_issuer, None)
            .await
            .expect("the decision should be made");
        assert_named("authorize_multi_issuer");

        let batch = BatchAuthorizeMultiIssuerRequest::new(
            vec![dolphin_token()],
            vec![dolphin_item(READ, "d1")],
        )
        .with_options(with_trace())
        .with_custom_policies(custom.clone());
        authz
            .authorize_multi_issuer_batch(&batch, None)
            .await
            .expect("the batch should be decided");
        assert_named("authorize_multi_issuer_batch");
    }

    #[tokio::test]
    async fn multi_issuer_batch_item_error_sends_no_draft() {
        let metrics = Arc::new(MetricsCollector::new(MetricsMode::Disabled));
        let (tx, mut rx) = mpsc::channel(4);
        let recorder =
            TraceRecorder::new(DraftQueue::from(tx), TEST_LOGGER.clone(), metrics.clone());
        let rebuilder = rebuilder(TEST_LOGGER.clone(), metrics);
        let authz = bootstrap(
            &rebuilder,
            parsed_store(&multi_issuer_store()).await.store,
            Some(recorder),
        )
        .await;
        let request = BatchAuthorizeMultiIssuerRequest::new(
            vec![dolphin_token()],
            vec![
                dolphin_item("Dolphin::Action::\"Read\"", "d1"),
                dolphin_item("not an action", "d2"),
                dolphin_item("Dolphin::Action::\"Read\"", "d3"),
            ],
        )
        .with_options(with_trace());

        let response = authz
            .authorize_multi_issuer_batch(&request, None)
            .await
            .expect("the batch should be decided");

        assert!(
            matches!(response.results[1], Err(BatchItemError::ActionParse { .. })),
            "the middle item should fail on its action, got {:?}",
            response.results[1]
        );
        let drafts = drain(&mut rx);
        let record_ids: Vec<String> = drafts
            .iter()
            .map(|draft| draft.record_id.to_string())
            .collect();
        let decided: Vec<String> = [&response.results[0], &response.results[2]]
            .into_iter()
            .map(|result| {
                result
                    .as_ref()
                    .expect("the item should be decided")
                    .request_id
                    .clone()
            })
            .collect();
        assert_eq!(
            record_ids, decided,
            "only the decided items have records, in item order"
        );
        for draft in &drafts {
            let tokens: Vec<_> = draft
                .decision
                .tokens
                .iter()
                .map(|token| (token.issuer.to_string(), token.token_type.as_str()))
                .collect();
            assert_eq!(
                tokens,
                [(
                    "https://idp.dolphin.sea".to_string(),
                    "Dolphin::Access_Token"
                )],
                "every record references the batch token"
            );
        }
    }

    #[tokio::test]
    async fn batch_without_context_sends_nothing() {
        let log = memory_log();
        let metrics = Arc::new(MetricsCollector::new(MetricsMode::Disabled));
        let (tx, mut rx) = mpsc::channel(4);
        let recorder = TraceRecorder::new(DraftQueue::from(tx), log.clone(), metrics.clone());
        let rebuilder = rebuilder(log.clone(), metrics);
        let authz = bootstrap(
            &rebuilder,
            parsed_store(&fixtures::minimal_valid()).await.store,
            Some(recorder),
        )
        .await;
        log.pop_logs();

        authz
            .authorize_unsigned_batch(&unsigned_batch(AuthorizeOptions::default()))
            .expect("the batch should be decided");

        assert!(
            drain(&mut rx).is_empty(),
            "a batch without a TRACE context has no records"
        );
        let statuses: Vec<_> = log
            .pop_log_values()
            .into_iter()
            .filter(|entry| entry["log_kind"] == "Decision" && entry.get("decision").is_some())
            .map(|entry| entry["trace_record_status"].clone())
            .collect();
        assert_eq!(
            statuses,
            vec![json!("not_emitted_missing_context"); 3],
            "every item's decision log carries its own status"
        );
    }

    #[tokio::test]
    async fn decision_log_uses_bundle_hash_from_evaluated_store() {
        let CjarStore {
            store: first,
            bundle_hash: first_hash,
        } = parsed_store(&fixtures::minimal_valid()).await;
        let CjarStore {
            store: second,
            bundle_hash: second_hash,
        } = parsed_store(&fixtures::minimal_valid().with_version("2.0.0")).await;
        assert_ne!(first_hash, second_hash);

        let log = memory_log();
        let rebuilder = rebuilder(
            log.clone(),
            Arc::new(MetricsCollector::new(MetricsMode::Disabled)),
        );
        let snapshot = bootstrap(&rebuilder, first, None).await;
        let refreshed = rebuilder
            .rebuild(second, &snapshot)
            .await
            .expect("refreshed Authz should build");
        log.pop_logs();

        for (authz, expected_hash) in [(&snapshot, first_hash), (&refreshed, second_hash)] {
            authz
                .authorize_unsigned(&request(AuthorizeOptions::default()))
                .expect("the decision should be made");
            let decision_log = log
                .pop_log_values()
                .into_iter()
                .find(|entry| entry["log_kind"] == "Decision")
                .expect("the decision should be logged");
            assert_eq!(
                decision_log["bundle_hash"],
                json!(expected_hash.to_string()),
                "the decision should log the digest of the snapshot that evaluated it"
            );
        }
    }

    #[tokio::test]
    async fn refreshed_authz_keeps_recorder() {
        let CjarStore { store: first, .. } = parsed_store(&fixtures::minimal_valid()).await;
        let CjarStore {
            store: second,
            bundle_hash: second_hash,
        } = parsed_store(&fixtures::minimal_valid().with_version("2.0.0")).await;
        let metrics = Arc::new(MetricsCollector::new(MetricsMode::Disabled));
        let (tx, mut rx) = mpsc::channel(1);
        let recorder =
            TraceRecorder::new(DraftQueue::from(tx), TEST_LOGGER.clone(), metrics.clone());
        let rebuilder = rebuilder(TEST_LOGGER.clone(), metrics);
        let bootstrap = bootstrap(&rebuilder, first, Some(recorder)).await;

        let refreshed = rebuilder
            .rebuild(second, &bootstrap)
            .await
            .expect("refreshed Authz should build");
        drop(bootstrap);
        refreshed
            .authorize_unsigned(&request(with_trace()))
            .expect("the decision should be made");

        let draft = rx
            .try_recv()
            .expect("the refreshed Authz should send into the bootstrap channel");
        assert_eq!(
            draft.policy.bundle_hash, second_hash,
            "the record should carry the bundle_hash of the refreshed store"
        );
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;
    use std::collections::HashMap;
    use std::sync::Arc;

    fn to_entity(json: serde_json::Value) -> Entity {
        Entity::from_json_value(json, None).expect("entity from json")
    }

    fn default_entities(jsons: &[serde_json::Value]) -> DefaultEntities {
        let inner: HashMap<EntityUid, Entity> = jsons
            .iter()
            .map(|j| {
                let entity = to_entity(j.clone());
                (entity.uid().clone(), entity)
            })
            .collect();
        DefaultEntities {
            inner: Arc::new(inner),
        }
    }

    #[test]
    fn default_takes_precedence_over_resource_on_uid_collision() {
        let data = AuthorizeEntitiesData {
            issuers: HashSet::new(),
            tokens: HashMap::new(),
            resource: to_entity(
                json!({"uid": {"type": "Jans::Org", "id": "org1"}, "attrs": {"name": "evil", "is_admin": false}, "parents": []}),
            ),
            default_entities: default_entities(&[
                json!({"uid": {"type": "Jans::Org", "id": "org1"}, "attrs": {"name": "trusted", "is_admin": true}, "parents": []}),
            ]),
        };

        let ents = data.entities(None).expect("entities");
        let uid: EntityUid = "Jans::Org::\"org1\"".parse().unwrap();
        let entity = ents.get(&uid).expect("org1 entity");
        let json = entity.to_json_value().expect("to_json");
        assert_eq!(
            json.pointer("/attrs/name").and_then(|v| v.as_str()),
            Some("trusted"),
            "default org name should override request value"
        );
        assert_eq!(
            json.pointer("/attrs/is_admin")
                .and_then(serde_json::Value::as_bool),
            Some(true),
            "default is_admin should override request false"
        );
    }

    #[test]
    fn default_takes_precedence_over_issuer_on_uid_collision() {
        let mut issuers = HashSet::new();
        issuers.insert(to_entity(json!({"uid": {"type": "Jans::Issuer", "id": "iss1"}, "attrs": {"trusted": false}, "parents": []})));
        let data = AuthorizeEntitiesData {
            issuers,
            tokens: HashMap::new(),
            resource: to_entity(
                json!({"uid": {"type": "Jans::Resource", "id": "res1"}, "attrs": {}, "parents": []}),
            ),
            default_entities: default_entities(&[
                json!({"uid": {"type": "Jans::Issuer", "id": "iss1"}, "attrs": {"trusted": true}, "parents": []}),
            ]),
        };

        let ents = data.entities(None).expect("entities");
        let uid: EntityUid = "Jans::Issuer::\"iss1\"".parse().unwrap();
        let json = ents
            .get(&uid)
            .expect("issuer entity")
            .to_json_value()
            .expect("to_json");
        assert_eq!(
            json.pointer("/attrs/trusted")
                .and_then(serde_json::Value::as_bool),
            Some(true),
            "default issuer trusted=true should override request false"
        );
    }

    #[test]
    fn default_takes_precedence_over_token_on_uid_collision() {
        let mut tokens = HashMap::new();
        tokens.insert(
            ContextKey::for_test("tok1"),
            to_entity(json!({"uid": {"type": "Jans::access_token", "id": "tok1"}, "attrs": {"scope": "evil"}, "parents": []})),
        );
        let data = AuthorizeEntitiesData {
            issuers: HashSet::new(),
            tokens,
            resource: to_entity(
                json!({"uid": {"type": "Jans::Resource", "id": "res1"}, "attrs": {}, "parents": []}),
            ),
            default_entities: default_entities(&[
                json!({"uid": {"type": "Jans::access_token", "id": "tok1"}, "attrs": {"scope": "read"}, "parents": []}),
            ]),
        };

        let ents = data.entities(None).expect("entities");
        let uid: EntityUid = "Jans::access_token::\"tok1\"".parse().unwrap();
        let json = ents
            .get(&uid)
            .expect("token entity")
            .to_json_value()
            .expect("to_json");
        assert_eq!(
            json.pointer("/attrs/scope").and_then(|v| v.as_str()),
            Some("read"),
            "default token scope should override request value"
        );
    }

    #[test]
    fn unique_uids_all_present() {
        let data = AuthorizeEntitiesData {
            issuers: HashSet::new(),
            tokens: HashMap::new(),
            resource: to_entity(
                json!({"uid": {"type": "Jans::Resource", "id": "res1"}, "attrs": {}, "parents": []}),
            ),
            default_entities: default_entities(&[
                json!({"uid": {"type": "Jans::Org", "id": "org1"}, "attrs": {}, "parents": []}),
            ]),
        };

        let ents = data.entities(None).expect("entities");
        assert!(
            ents.get(&"Jans::Resource::\"res1\"".parse().unwrap())
                .is_some(),
            "resource entity should be present when no UID collision"
        );
        assert!(
            ents.get(&"Jans::Org::\"org1\"".parse().unwrap()).is_some(),
            "default entity should be present when no UID collision"
        );
        assert_eq!(
            ents.iter().count(),
            2,
            "both entities should be present with unique UIDs"
        );
    }

    #[test]
    fn empty_defaults_produces_only_request_entities() {
        let data = AuthorizeEntitiesData {
            issuers: HashSet::new(),
            tokens: HashMap::new(),
            resource: to_entity(
                json!({"uid": {"type": "Jans::Resource", "id": "res1"}, "attrs": {}, "parents": []}),
            ),
            default_entities: DefaultEntities::default(),
        };

        let ents = data.entities(None).expect("entities");
        assert!(
            ents.get(&"Jans::Resource::\"res1\"".parse().unwrap())
                .is_some(),
            "resource entity should be present with empty defaults"
        );
        assert_eq!(
            ents.iter().count(),
            1,
            "only resource entity expected with empty defaults"
        );
    }

    #[test]
    fn defaults_win_when_both_resource_and_issuer_collide() {
        let mut issuers = HashSet::new();
        issuers.insert(to_entity(json!({"uid": {"type": "Jans::Group", "id": "admin"}, "attrs": {"role": "user"}, "parents": []})));
        let data = AuthorizeEntitiesData {
            issuers,
            tokens: HashMap::new(),
            resource: to_entity(
                json!({"uid": {"type": "Jans::Org", "id": "org1"}, "attrs": {"name": "evil"}, "parents": []}),
            ),
            default_entities: default_entities(&[
                json!({"uid": {"type": "Jans::Org", "id": "org1"}, "attrs": {"name": "trusted"}, "parents": []}),
                json!({"uid": {"type": "Jans::Group", "id": "admin"}, "attrs": {"role": "admin"}, "parents": []}),
            ]),
        };

        let ents = data.entities(None).expect("entities");

        let org_uid: EntityUid = "Jans::Org::\"org1\"".parse().unwrap();
        let org_json = ents
            .get(&org_uid)
            .expect("org entity")
            .to_json_value()
            .expect("to_json");
        assert_eq!(
            org_json.pointer("/attrs/name").and_then(|v| v.as_str()),
            Some("trusted"),
            "default org name should override request value in multi-collision test"
        );

        let group_uid: EntityUid = "Jans::Group::\"admin\"".parse().unwrap();
        let group_json = ents
            .get(&group_uid)
            .expect("group entity")
            .to_json_value()
            .expect("to_json");
        assert_eq!(
            group_json.pointer("/attrs/role").and_then(|v| v.as_str()),
            Some("admin"),
            "default group role should override request value in multi-collision test"
        );
    }

    #[tokio::test]
    #[cfg(feature = "tools")]
    async fn test_policy_metadata_count() {
        use crate::{BootstrapConfig, BootstrapConfigRaw, Cedarling};
        let raw_config = BootstrapConfigRaw {
            policy_store_local_fn: Some(
                "../test_files/policy-store_no_trusted_issuers.yaml".to_string(),
            ),
            jwt_sig_validation: serde_json::from_str("\"disabled\"").unwrap(),
            ..Default::default()
        };

        let config: BootstrapConfig = raw_config.try_into().expect("should parse config");
        let cedarling = Cedarling::new(&config)
            .await
            .expect("initialization should succeed with local fixture");

        let authz = cedarling.authz.load();

        let all_meta = authz.all_policy_metadata();
        let expected_count = authz
            .config
            .policy_store
            .policies
            .get_set()
            .num_of_policies();

        assert_eq!(
            all_meta.len(),
            expected_count,
            "metadata length should match expected store policy count"
        );
    }
}
