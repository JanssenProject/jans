// This software is available under the Apache-2.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2024, Gluu, Inc.

use std::{sync::Arc, time::Duration};

use arc_swap::ArcSwap;
use jsonwebtoken::DecodingKey;
use tokio_util::sync::CancellationToken;

use crate::{
    LogLevel, LogWriter,
    common::retry::Backoff,
    common::{issuer_utils::IssClaim, policy_store::IssuerName},
    http::HttpClient,
    jwt::{
        IssuerConfig, TokenCache,
        decode::{DecodeJwtError, DecodedJwtHeader, decode_jwt_header},
        key_service::{DecodingKeyInfo, KeyService},
        log_entry::JwtLogEntry,
        validation::JwtValidator,
    },
    log::Logger,
    rt::sleep,
};

use super::{
    CachedStatusList, IdxOutOfBounds, ParseStatusListJwtError, StatusAtError, StatusCheckError,
    StatusListExpiry, StatusListJwt, StatusListJwtStr, StatusListState, StatusListUri,
    UnavailableStatusList, UnboundReason, UnixTime, UpdateStatusListError,
};

struct StatusListUpdateCtx {
    source: StatusListSource,
    /// When the next refresh runs.
    schedule: RefreshSchedule,
    /// Upper bound on the refresh interval. The Status List JWT's `ttl`
    /// claim is honored when present, but capped to this value; when the JWT omits
    /// `ttl`, this value is used directly.
    refresh_interval_max: Duration,
    logger: Option<Logger>,
}

pub(crate) struct InitForIssArgs {
    /// Validates the issuer's status list JWT.
    pub(crate) status_list_validator: JwtValidator,
    pub(crate) key_service: Arc<KeyService>,
    pub(crate) token_cache: TokenCache,
    pub(crate) logger: Option<Logger>,
    pub(crate) http_client: HttpClient,
    pub(crate) refresh_interval_max: Duration,
    pub(crate) cancel_tkn: CancellationToken,
}

/// Floor for an issuer-requested `ttl` and for a retry while a list nears its
/// expiry, so a small `ttl` or an outage cannot turn the refresh task into a busy
/// loop ([draft-ietf-oauth-status-list-21 §11.5] asks clients to bound these
/// values). It is the same floor as for `CEDARLING_JWT_STATUS_LIST_REFRESH_INTERVAL_MAX`.
///
/// [draft-ietf-oauth-status-list-21 §11.5]: https://www.ietf.org/archive/id/draft-ietf-oauth-status-list-21.html#section-11.5
const MIN_REFRESH_INTERVAL: Duration =
    Duration::from_secs(crate::jwt_config::MIN_STATUS_LIST_REFRESH_SECS);

/// Resolve effective refresh interval as `min(jwt_ttl, refresh_interval_max)`,
/// or `refresh_interval_max` when the JWT omits `ttl`. Never below
/// [`MIN_REFRESH_INTERVAL`] unless the configured max itself is lower.
fn effective_refresh_interval(jwt_ttl_secs: Option<u64>, max: Duration) -> Duration {
    match jwt_ttl_secs {
        Some(t) => Duration::from_secs(t).max(MIN_REFRESH_INTERVAL).min(max),
        None => max,
    }
}

/// Per the status list spec, `sub` is the status list's own URI; `iss`, when
/// present, must be the issuer whose endpoint served it.
///
/// `sub` must equal the URI exactly, as the spec requires, so it is compared as a
/// string with the URI as the discovery document writes it. Parsing `sub` would
/// also accept other spellings, such as a default port, dot segments or
/// surrounding spaces.
fn check_bound_to(
    jwt: &StatusListJwt,
    iss: &IssClaim,
    status_list_uri: &StatusListUri,
) -> Result<(), UnboundReason> {
    if jwt.sub != status_list_uri.as_str() {
        return Err(UnboundReason::Sub {
            found: jwt.sub.clone(),
        });
    }
    match &jwt.iss {
        Some(jwt_iss) if jwt_iss != iss => Err(UnboundReason::Iss {
            found: jwt_iss.clone(),
        }),
        _ => Ok(()),
    }
}

/// The JWT type a status list JWT MUST carry, per [draft-ietf-oauth-status-list-21 §5.1].
///
/// [draft-ietf-oauth-status-list-21 §5.1]: https://www.ietf.org/archive/id/draft-ietf-oauth-status-list-21.html#section-5.1
const STATUS_LIST_TYP: &str = "statuslist+jwt";

/// `typ` is a media type, so it compares without case, and a value without `/`
/// stands for `application/<value>` ([RFC 7515 §4.1.9]).
///
/// [RFC 7515 §4.1.9]: https://datatracker.ietf.org/doc/html/rfc7515#section-4.1.9
fn is_status_list_typ(typ: &str) -> bool {
    let subtype = match typ.split_once('/') {
        Some((media_type, subtype)) if media_type.eq_ignore_ascii_case("application") => subtype,
        Some(_) => return false,
        None => typ,
    };
    subtype.eq_ignore_ascii_case(STATUS_LIST_TYP)
}

/// A status list JWT that passed every check, ready to cache.
struct ParsedStatusList {
    list: CachedStatusList,
    ttl_secs: Option<u64>,
}

/// A fetched status list JWT with its header, decoded once for the key and
/// validator lookup and for the `typ` check.
struct FetchedStatusListJwt {
    jwt: StatusListJwtStr,
    header: DecodedJwtHeader,
}

impl FetchedStatusListJwt {
    fn decode(jwt: StatusListJwtStr) -> Result<Self, DecodeJwtError> {
        let header = decode_jwt_header(&jwt.0)?;
        Ok(Self { jwt, header })
    }
}

/// The claims every status list JWT carries ([draft-ietf-oauth-status-list-21 §5.1]).
///
/// [draft-ietf-oauth-status-list-21 §5.1]: https://www.ietf.org/archive/id/draft-ietf-oauth-status-list-21.html#section-5.1
const STATUS_LIST_JWT_REQUIRED_CLAIMS: [&str; 3] = ["sub", "iat", "status_list"];

/// Validates a fetched status list JWT and parses its list: signature and
/// registered claims first, then `typ`, the binding to its URI and issuer, and
/// `exp` against `now`, in the order of [draft-ietf-oauth-status-list-21 §8.3]
/// steps 3 and 4. `exp` is checked here rather than by the validator, so the
/// error names the date the list expired.
///
/// [draft-ietf-oauth-status-list-21 §8.3]: https://www.ietf.org/archive/id/draft-ietf-oauth-status-list-21.html#section-8.3
fn parse_status_list_jwt(
    fetched: &FetchedStatusListJwt,
    validator: &JwtValidator,
    decoding_key: Option<Arc<DecodingKey>>,
    iss: &IssClaim,
    status_list_uri: &StatusListUri,
    now: u64,
) -> Result<ParsedStatusList, ParseStatusListJwtError> {
    let validated_jwt = validator.validate_jwt(
        &fetched.jwt.0,
        decoding_key,
        STATUS_LIST_JWT_REQUIRED_CLAIMS,
    )?;

    let typ = &fetched.header.typ;
    if !typ.as_deref().is_some_and(is_status_list_typ) {
        return Err(ParseStatusListJwtError::UnexpectedTyp { found: typ.clone() });
    }

    let status_list_jwt: StatusListJwt = validated_jwt
        .try_into()
        .map_err(ParseStatusListJwtError::DeserializeClaims)?;
    check_bound_to(&status_list_jwt, iss, status_list_uri)
        .map_err(ParseStatusListJwtError::Unbound)?;
    let ttl_secs = status_list_jwt.ttl;
    let list = status_list_jwt.into_cached(validator.leeway_secs())?;
    if let Some(expiry) = list.expiry().filter(|expiry| expiry.has_passed(now)) {
        return Err(ParseStatusListJwtError::Expired(expiry));
    }
    Ok(ParsedStatusList { list, ttl_secs })
}

/// Waits the refresh interval, but no longer than until the cached list's `exp`,
/// so a list is refreshed by its `exp` even without a `ttl`
/// ([draft-ietf-oauth-status-list-21 §13.7]). The clock-skew leeway after `exp`
/// then covers the fetch and its retries, so a healthy issuer never leaves a
/// window in which tokens are rejected.
///
/// [draft-ietf-oauth-status-list-21 §13.7]: https://www.ietf.org/archive/id/draft-ietf-oauth-status-list-21.html#section-13.7
fn next_refresh_in(
    refresh_interval: Duration,
    expiry: Option<StatusListExpiry>,
    now: u64,
) -> Duration {
    match expiry {
        Some(expiry) => refresh_interval.min(expiry.until_exp(now).max(MIN_REFRESH_INTERVAL)),
        None => refresh_interval,
    }
}

/// When the refresh task fetches the list next. After a failed fetch it waits
/// less than the regular interval, backing off exponentially from
/// [`MIN_REFRESH_INTERVAL`], so a list that could not be loaded is soon retried
/// without the task hammering an issuer that stays down; a successful fetch
/// restores the regular interval.
#[derive(Debug, Clone, Copy, PartialEq)]
struct RefreshSchedule {
    /// The JWT `ttl` capped by `refresh_interval_max`, see
    /// [`effective_refresh_interval`].
    interval: Duration,
    /// Failed fetches since the last successful one.
    failures: u32,
}

impl RefreshSchedule {
    fn after_load(interval: Duration) -> Self {
        Self {
            interval,
            failures: 0,
        }
    }

    fn after_failed_load(interval: Duration) -> Self {
        Self {
            interval,
            failures: 1,
        }
    }

    fn record_success(&mut self, interval: Duration) {
        *self = Self::after_load(interval);
    }

    fn record_failure(&mut self) {
        self.failures = self.failures.saturating_add(1);
    }

    /// How long to wait before the next fetch: the regular wait (see
    /// [`next_refresh_in`]), shortened by the backoff after a failure.
    fn next_in(&self, expiry: Option<StatusListExpiry>, now: u64) -> Duration {
        let regular = next_refresh_in(self.interval, expiry, now);
        match self.failures.checked_sub(1) {
            None => regular,
            Some(retry) => regular.min(Backoff::exponential(MIN_REFRESH_INTERVAL).delay(retry)),
        }
    }
}

/// One issuer's status list: its refresh task writes it and the validators of
/// the issuer's tokens read it, so a token is only checked against the list of
/// its own issuer.
#[derive(Debug)]
pub(crate) struct IssuerStatusList {
    uri: StatusListUri,
    state: ArcSwap<StatusListState>,
}

impl IssuerStatusList {
    fn new(uri: StatusListUri, state: StatusListState) -> Self {
        Self {
            uri,
            state: ArcSwap::from_pointee(state),
        }
    }

    /// Expiry of the list in use; `None` when there is none or it has no `exp`.
    fn expiry(&self) -> Option<StatusListExpiry> {
        match &**self.state.load() {
            StatusListState::Usable(list) => list.expiry(),
            StatusListState::Unavailable(_) => None,
        }
    }

    /// Checks the status of a token whose `status` claim points at entry `idx` of
    /// the list at `uri`. Only VALID passes; every other outcome names the list
    /// and why no statement about the token can be made
    /// ([draft-ietf-oauth-status-list-21 §8.3]).
    ///
    /// The token must reference this list: Cedarling does not check a token
    /// against another party's list. The spec requires the list's `sub` to equal
    /// the token's `uri`, and `sub` equals this list's URI as a string (see
    /// [`check_bound_to`]), so `uri` is compared as a string too.
    ///
    /// [draft-ietf-oauth-status-list-21 §8.3]: https://www.ietf.org/archive/id/draft-ietf-oauth-status-list-21.html#section-8.3
    pub(crate) fn check_status(
        &self,
        uri: &str,
        idx: usize,
        now: u64,
    ) -> Result<(), StatusCheckError> {
        if uri != self.uri.as_str() {
            return Err(StatusCheckError::ForeignStatusList {
                expected: self.uri.as_str().to_owned(),
                found: uri.to_string(),
            });
        }
        let uri = self.uri.as_str();
        let state = self.state.load();
        let list = match &**state {
            StatusListState::Usable(list) => list,
            StatusListState::Unavailable(unavailable) => {
                return Err(StatusCheckError::Unavailable {
                    uri: uri.to_string(),
                    unavailable: unavailable.clone(),
                });
            },
        };
        let status = list.status_at(idx, now).map_err(|err| {
            let uri = uri.to_string();
            match err {
                StatusAtError::Expired(expiry) => StatusCheckError::Expired { uri, expiry },
                StatusAtError::IdxOutOfBounds(IdxOutOfBounds { len }) => {
                    StatusCheckError::IdxOutOfBounds { uri, idx, len }
                },
            }
        })?;
        if status.is_valid() {
            Ok(())
        } else {
            Err(StatusCheckError::Rejected {
                uri: uri.to_string(),
                idx,
                status,
            })
        }
    }
}

/// Returns the status list of the given issuer: loads it and starts the task
/// that keeps it fresh. Each trusted issuer owns its list and task, even when
/// another one shares its `iss` and endpoint, so no load can replace the list
/// of another issuer.
///
/// A list that cannot be loaded does not fail the issuer: it is recorded as
/// unavailable, so only the tokens that reference it are rejected, and the
/// task keeps retrying. An issuer with no `status_list_endpoint`, including
/// every static-form issuer, has no list (`None`) and is logged as a WARN; its
/// tokens carrying `status` are rejected.
pub(crate) async fn start_status_list(
    iss_config: &IssuerConfig,
    args: InitForIssArgs,
) -> Option<Arc<IssuerStatusList>> {
    let Some(status_list_uri) = iss_config
        .openid_config
        .as_ref()
        .and_then(|openid_config| openid_config.status_list_endpoint.as_ref())
    else {
        if let Some(logger) = &args.logger {
            let source = if iss_config.openid_config.is_some() {
                "its discovery document has no status_list_endpoint"
            } else {
                "its static JWKS comes with no status list"
            };
            logger.log_any(JwtLogEntry::new(
                format!(
                    "trusted issuer '{}': {source}; with status validation on, its tokens \
                     that carry a `status` claim will be rejected",
                    iss_config.policy.name,
                ),
                Some(LogLevel::WARN),
            ));
        }
        return None;
    };
    Some(
        load_and_keep_updated(
            &iss_config.policy.name,
            iss_config.policy.iss_claim().clone(),
            status_list_uri.clone(),
            args,
        )
        .await,
    )
}

/// Loads the status list `iss` publishes at `uri` and starts the task that keeps
/// it fresh. `issuer_name` only names the trusted issuer in logs.
async fn load_and_keep_updated(
    issuer_name: &IssuerName,
    iss: IssClaim,
    uri: StatusListUri,
    args: InitForIssArgs,
) -> Arc<IssuerStatusList> {
    let InitForIssArgs {
        status_list_validator,
        key_service,
        token_cache,
        logger,
        http_client,
        refresh_interval_max,
        cancel_tkn,
    } = args;
    let source = StatusListSource {
        uri: uri.clone(),
        iss: iss.clone(),
        validator: status_list_validator,
        key_service,
        http_client,
    };
    let FirstLoad { state, schedule } = first_load(&source, refresh_interval_max).await;
    if let StatusListState::Unavailable(unavailable) = &state {
        logger.log_any(JwtLogEntry::new(
            format!(
                "trusted issuer '{issuer_name}': failed to load its status list from '{}': {}; \
                 its tokens that carry a `status` claim are rejected until the list loads; next \
                 attempt in {} s",
                source.uri,
                unavailable.cause(),
                schedule
                    .next_in(None, jsonwebtoken::get_current_timestamp())
                    .as_secs(),
            ),
            Some(LogLevel::ERROR),
        ));
    }

    let list = Arc::new(IssuerStatusList::new(uri, state));
    // tokens of this `iss` are the only ones checked against this list
    let writer = StatusListWriter::new(list.clone(), move || token_cache.invalidate_issuer(&iss));
    let ctx = StatusListUpdateCtx {
        source,
        schedule,
        refresh_interval_max,
        logger,
    };
    crate::rt::spawn_task(keep_status_list_updated_until_cancelled(
        writer, ctx, cancel_tkn,
    ));
    list
}

/// The state of a status list after its first fetch, and when to refresh it.
struct FirstLoad {
    state: StatusListState,
    schedule: RefreshSchedule,
}

/// Fetches the list for the first time. A list that cannot be loaded starts as
/// unavailable and is retried with a backoff.
async fn first_load(source: &StatusListSource, refresh_interval_max: Duration) -> FirstLoad {
    match source.fetch().await {
        // Per the IETF `oauth-status-list` spec, the JWT's `ttl` claim drives the
        // refresh cadence, but the bootstrap
        // `CEDARLING_JWT_STATUS_LIST_REFRESH_INTERVAL_MAX` caps it: the issuer can
        // always request a *more frequent* refresh, but never a less frequent one.
        // When the JWT omits `ttl`, the max is used directly so the cache never goes
        // stale forever.
        Ok(parsed) => FirstLoad {
            state: StatusListState::Usable(parsed.list),
            schedule: RefreshSchedule::after_load(effective_refresh_interval(
                parsed.ttl_secs,
                refresh_interval_max,
            )),
        },
        Err(err) => FirstLoad {
            state: StatusListState::Unavailable(UnavailableStatusList::new(
                jsonwebtoken::get_current_timestamp(),
                Arc::new(err),
            )),
            schedule: RefreshSchedule::after_failed_load(refresh_interval_max),
        },
    }
}

/// What the refresh task does with the cached list after a refresh failed.
#[derive(Debug, PartialEq, derive_more::Display)]
enum AfterFailedRefresh {
    /// The list has not expired, so it may still be relied upon
    /// ([draft-ietf-oauth-status-list-21 §13.7]): keep it and retry.
    ///
    /// [draft-ietf-oauth-status-list-21 §13.7]: https://www.ietf.org/archive/id/draft-ietf-oauth-status-list-21.html#section-13.7
    #[display("the cached list stays in use until its {_0}")]
    Keep(StatusListExpiry),
    /// The list has expired: drop it, so the tokens that reference it are rejected.
    #[display(
        "the cached list is past its {_0}, so tokens that reference it are rejected until a \
         refresh succeeds"
    )]
    DropExpired(StatusListExpiry),
    /// The list has no `exp`, so nothing says it may still be relied upon: drop it.
    #[display(
        "the cached list has no `exp`, so it is no longer used and tokens that reference it are \
         rejected until a refresh succeeds"
    )]
    DropWithoutExp,
    /// No list is in use: it stays unavailable, with the latest cause.
    #[display(
        "no usable list since {since}; tokens that reference it are rejected until a refresh \
         succeeds"
    )]
    StayUnavailable { since: UnixTime },
}

impl AfterFailedRefresh {
    fn keeps_list(&self) -> bool {
        matches!(self, Self::Keep(_))
    }
}

fn after_failed_refresh(state: &StatusListState, now: u64) -> AfterFailedRefresh {
    match state {
        StatusListState::Unavailable(unavailable) => AfterFailedRefresh::StayUnavailable {
            since: unavailable.since(),
        },
        StatusListState::Usable(list) => match list.expiry() {
            None => AfterFailedRefresh::DropWithoutExp,
            Some(expiry) if expiry.has_passed(now) => AfterFailedRefresh::DropExpired(expiry),
            Some(expiry) => AfterFailedRefresh::Keep(expiry),
        },
    }
}

/// The refresh task's handle on a status list. Every change that makes earlier
/// checks against the list stale also runs `on_change`, which clears the tokens
/// validated against it from the token cache.
struct StatusListWriter<F: Fn()> {
    list: Arc<IssuerStatusList>,
    on_change: F,
    /// The expiry of the list in use, until the tokens validated against it are
    /// cleared for it.
    pending_expiry: Option<StatusListExpiry>,
}

impl<F: Fn()> StatusListWriter<F> {
    fn new(list: Arc<IssuerStatusList>, on_change: F) -> Self {
        let pending_expiry = list.expiry();
        Self {
            list,
            on_change,
            pending_expiry,
        }
    }

    /// Puts a refreshed list in use. Cached tokens are cleared only when it
    /// changes a status: one with the same statuses passes every token the
    /// previous list passed, and while no list was usable no token with a
    /// `status` claim passed at all.
    fn replace(&mut self, list: CachedStatusList) {
        let changes_statuses = match &**self.list.state.load() {
            StatusListState::Usable(previous) => !previous.has_same_statuses(&list),
            StatusListState::Unavailable(_) => false,
        };
        self.pending_expiry = list.expiry();
        self.list
            .state
            .store(Arc::new(StatusListState::Usable(list)));
        if changes_statuses {
            (self.on_change)();
        }
    }

    /// Records that the list could not be refreshed, keeping the time it first
    /// became unavailable and the latest cause.
    fn mark_unavailable(&mut self, now: u64, cause: Arc<UpdateStatusListError>) {
        self.pending_expiry = None;
        let (unavailable, was_usable) = match &**self.list.state.load() {
            StatusListState::Unavailable(unavailable) => (unavailable.with_cause(cause), false),
            StatusListState::Usable(_) => (UnavailableStatusList::new(now, cause), true),
        };
        self.list
            .state
            .store(Arc::new(StatusListState::Unavailable(unavailable)));
        if was_usable {
            (self.on_change)();
        }
    }

    /// Runs `work`, a wait or a fetch of the refresh task, and clears the tokens
    /// validated against the list in use as soon as the list expires, so none of
    /// them is served from the token cache while `work` is still running.
    async fn expire_during<T>(&mut self, work: impl Future<Output = T>) -> T {
        let mut work = std::pin::pin!(work);
        while let Some(expiry) = self.pending_expiry {
            match expiry.until_passed(jsonwebtoken::get_current_timestamp()) {
                None => {
                    self.pending_expiry = None;
                    (self.on_change)();
                },
                Some(wait) => tokio::select! {
                    out = &mut work => return out,
                    // `sleep` may end early on WASM; the loop checks the time again.
                    () = sleep(wait) => {},
                },
            }
        }
        work.await
    }
}

/// Where one issuer's status list comes from, and what checks it.
#[derive(derive_more::Display)]
#[display("the status list '{uri}' of the trusted issuer '{iss}'")]
struct StatusListSource {
    uri: StatusListUri,
    iss: IssClaim,
    validator: JwtValidator,
    key_service: Arc<KeyService>,
    http_client: HttpClient,
}

impl StatusListSource {
    /// Fetches the list and runs every check on it. The validator and the key are
    /// looked up on each fetch, so a list signed with a rotated key still loads.
    /// Both belong to the trusted issuer that publishes the list, not to the `iss`
    /// the response names: `iss` is optional in a status list JWT
    /// ([draft-ietf-oauth-status-list-21 §5.1]), and a different one is refused
    /// after the signature check.
    ///
    /// [draft-ietf-oauth-status-list-21 §5.1]: https://www.ietf.org/archive/id/draft-ietf-oauth-status-list-21.html#section-5.1
    async fn fetch(&self) -> Result<ParsedStatusList, UpdateStatusListError> {
        let jwt = StatusListJwtStr::get_from_url(self.uri.url(), &self.http_client)
            .await
            .map_err(UpdateStatusListError::GetStatusListJwt)?;
        let fetched = FetchedStatusListJwt::decode(jwt)?;
        let header = &fetched.header;
        let decoding_key = self.key_service.get_key(&DecodingKeyInfo {
            issuer: Some(self.iss.clone()),
            kid: header.kid.clone(),
            algorithm: header.alg,
        });
        if !self.validator.supports(header.alg) {
            return Err(UpdateStatusListError::UnsupportedAlgorithm {
                url: self.uri.to_string(),
                alg: header.alg,
            });
        }

        parse_status_list_jwt(
            &fetched,
            &self.validator,
            decoding_key,
            &self.iss,
            &self.uri,
            jsonwebtoken::get_current_timestamp(),
        )
        .map_err(|reason| UpdateStatusListError::Refused {
            url: self.uri.to_string(),
            reason,
        })
    }
}

/// Runs [`keep_status_list_updated`] until `cancel_tkn` is cancelled, which stops
/// it at whichever await it is on, a fetch included: the list is only written
/// between awaits, so none is left half written.
async fn keep_status_list_updated_until_cancelled<F: Fn()>(
    writer: StatusListWriter<F>,
    ctx: StatusListUpdateCtx,
    cancel_tkn: CancellationToken,
) {
    cancel_tkn
        .run_until_cancelled(keep_status_list_updated(writer, ctx))
        .await;
}

/// Keeps the status list updated as its [`RefreshSchedule`] says.
async fn keep_status_list_updated<F: Fn()>(
    mut writer: StatusListWriter<F>,
    ctx: StatusListUpdateCtx,
) {
    let StatusListUpdateCtx {
        source,
        mut schedule,
        refresh_interval_max,
        logger,
    } = ctx;

    loop {
        let wait = schedule.next_in(writer.list.expiry(), jsonwebtoken::get_current_timestamp());
        writer.expire_during(sleep(wait)).await;

        let parsed = match writer.expire_during(source.fetch()).await {
            Ok(parsed) => parsed,
            Err(err) => {
                let err = Arc::new(err);
                let now = jsonwebtoken::get_current_timestamp();
                let outcome = after_failed_refresh(&writer.list.state.load(), now);
                if !outcome.keeps_list() {
                    writer.mark_unavailable(now, err.clone());
                }
                schedule.record_failure();
                let next_attempt = schedule.next_in(writer.list.expiry(), now);
                logger.log_any(JwtLogEntry::new(
                    format!(
                        "failed to refresh {source}: {err}; {outcome}; next attempt in {} s",
                        next_attempt.as_secs(),
                    ),
                    Some(LogLevel::ERROR),
                ));
                continue;
            },
        };
        // Honor the refreshed JWT's `ttl` but cap it at the configured max; if the
        // refreshed JWT no longer has `ttl`, use the max directly.
        schedule.record_success(effective_refresh_interval(
            parsed.ttl_secs,
            refresh_interval_max,
        ));
        writer.replace(parsed.list);
    }
}

#[cfg(test)]
impl IssuerStatusList {
    /// A list that never expires, for tests that check statuses only.
    pub(crate) fn for_test(uri: &str, list: super::StatusList) -> Self {
        Self::new(
            StatusListUri::parse(uri.to_owned()).expect("test status list URI"),
            StatusListState::Usable(list.into()),
        )
    }
}

#[cfg(test)]
mod test {
    use std::collections::HashMap;

    use jsonwebtoken::Algorithm;

    use super::*;
    use crate::common::policy_store::TrustedIssuer;
    use crate::http::HttpClientConfig;
    use crate::jwt::status_list::StatusList;
    use crate::jwt::test_utils::{MockServer, MockStatusList};
    use crate::jwt::token_cache::TokenKind;
    use crate::jwt::{Token, TokenClaims, TokenIssuer};
    use std::collections::HashSet;
    use std::time::Duration;
    use url::Url;

    const BOUND_LIST_URL: &str = "https://idp.example.com/statuslist/1";
    /// [`BOUND_LIST_URL`] as a discovery document may write it.
    const NON_CANONICAL_LIST_URI: &str = "HTTPS://IDP.EXAMPLE.COM:443/statuslist/./1";

    fn non_canonical_uri() -> StatusListUri {
        let uri =
            StatusListUri::parse(NON_CANONICAL_LIST_URI.to_owned()).expect("valid status list URI");
        assert_eq!(
            uri.url().as_str(),
            BOUND_LIST_URL,
            "the written URI parses to the canonical one"
        );
        uri
    }

    fn status_list_jwt(sub: &str, iss: Option<&str>) -> StatusListJwt {
        serde_json::from_value(serde_json::json!({
            "sub": sub,
            "iss": iss,
            "iat": 1,
            "status_list": { "bits": 1, "lst": "eNrbuRgAAhcBXQ" },
        }))
        .expect("status list JWT claims should deserialize")
    }

    /// The list in use, which the test expects to be usable.
    #[track_caller]
    fn usable_list(list: &IssuerStatusList) -> StatusList {
        list.state
            .load()
            .as_usable()
            .expect("a usable status list should be cached")
            .list
            .clone()
    }

    fn bound_uri() -> StatusListUri {
        StatusListUri::parse(BOUND_LIST_URL.to_owned()).expect("valid status list URI")
    }

    #[test]
    fn status_list_from_another_uri_is_not_bound() {
        let jwt = status_list_jwt(
            "https://idp.example.com/statuslist/2",
            Some("https://idp.example.com"),
        );

        let reason = check_bound_to(
            &jwt,
            &IssClaim::new("https://idp.example.com"),
            &bound_uri(),
        )
        .expect_err("a status list whose sub names another list must not be used for this URI");
        assert!(
            matches!(&reason, UnboundReason::Sub { found } if found == "https://idp.example.com/statuslist/2"),
            "the mismatch must name the received sub, got: {reason:?}"
        );
    }

    #[test]
    fn trailing_slash_sub_is_not_bound() {
        let jwt = status_list_jwt(
            "https://idp.example.com/statuslist/1/",
            Some("https://idp.example.com"),
        );

        let reason = check_bound_to(
            &jwt,
            &IssClaim::new("https://idp.example.com"),
            &bound_uri(),
        )
        .expect_err(
            "the spec requires sub to equal the list URI, so a trailing slash is another URI",
        );
        assert!(
            matches!(reason, UnboundReason::Sub { .. }),
            "the mismatch must be reported on sub, got: {reason:?}"
        );
    }

    #[test]
    fn sub_spelled_differently_is_not_bound() {
        for sub in [
            "HTTPS://IDP.EXAMPLE.COM/statuslist/1",
            "https://idp.example.com:443/statuslist/1",
            "https://idp.example.com/statuslist/./1",
            "https://idp.example.com/statuslist/x/../1",
            "https://idp.example.com\\statuslist\\1",
            " https://idp.example.com/statuslist/1",
        ] {
            let reason = check_bound_to(
                &status_list_jwt(sub, None),
                &IssClaim::new("https://idp.example.com"),
                &bound_uri(),
            )
            .expect_err("the spec requires sub to equal the list URI, not to parse to it");
            assert!(
                matches!(&reason, UnboundReason::Sub { found } if found == sub),
                "`{sub}` must be refused on sub, got: {reason:?}"
            );
        }
    }

    /// An issuer that writes its status list URI the same non-canonical way in its
    /// discovery document and in `sub` is bound: `sub` is compared with the URI as
    /// written, not with its parsed form.
    #[test]
    fn sub_is_bound_to_the_uri_as_discovery_writes_it() {
        let iss = IssClaim::new("https://idp.example.com");
        check_bound_to(
            &status_list_jwt(NON_CANONICAL_LIST_URI, None),
            &iss,
            &non_canonical_uri(),
        )
        .expect("sub equals the URI as the discovery document writes it");

        let reason = check_bound_to(
            &status_list_jwt(BOUND_LIST_URL, None),
            &iss,
            &non_canonical_uri(),
        )
        .expect_err("the parsed form is another spelling of the URI the discovery writes");
        assert!(
            matches!(&reason, UnboundReason::Sub { found } if found == BOUND_LIST_URL),
            "the mismatch must be reported on sub, got: {reason:?}"
        );
    }

    /// The status list validator does not check `sub`, so the parser is what refuses
    /// a list the issuer signed for another of its URIs.
    #[test]
    fn signed_status_list_is_parsed_only_for_its_own_uri() {
        let policy = TrustedIssuer::from_configuration(
            "idp",
            Url::parse("https://idp.example.com/.well-known/openid-configuration")
                .expect("valid configuration url"),
        )
        .expect("the configuration endpoint derives an iss");
        let iss = policy.iss_claim().clone();
        let validator = JwtValidator::for_status_list(&HashSet::from([Algorithm::HS256]), true);
        let secret = b"status list signing secret";
        let encoding_key =
            jsonwebtoken::EncodingKey::from_secret(secret).expect("build the encoding key");
        let decoding_key =
            Arc::new(DecodingKey::from_secret(secret).expect("build the decoding key"));
        let parse = |sub: &str| {
            let jwt = jsonwebtoken::encode(
                &jsonwebtoken::Header {
                    typ: Some("statuslist+jwt".into()),
                    ..jsonwebtoken::Header::new(Algorithm::HS256)
                },
                &serde_json::json!({
                    "sub": sub,
                    "iss": iss.as_str(),
                    "iat": jsonwebtoken::get_current_timestamp(),
                    "status_list": { "bits": 1, "lst": "eNrbuRgAAhcBXQ" },
                }),
                &encoding_key,
            )
            .expect("encode the status list JWT");
            let fetched = FetchedStatusListJwt::decode(StatusListJwtStr::new(jwt))
                .expect("the status list JWT header decodes");
            parse_status_list_jwt(
                &fetched,
                &validator,
                Some(decoding_key.clone()),
                &iss,
                &bound_uri(),
                jsonwebtoken::get_current_timestamp(),
            )
            .map(drop)
        };

        parse(BOUND_LIST_URL).expect("a signed list whose sub is the fetched URI is used");
        let err = parse("https://idp.example.com/statuslist/2")
            .expect_err("a signed list whose sub names another URI must not be used");
        assert!(
            matches!(
                &err,
                ParseStatusListJwtError::Unbound(UnboundReason::Sub { found })
                    if found == "https://idp.example.com/statuslist/2"
            ),
            "the list must be refused for its sub, got: {err:?}"
        );
    }

    #[test]
    fn status_list_from_another_issuer_is_not_bound() {
        let jwt = status_list_jwt(BOUND_LIST_URL, Some("https://attacker.example.com"));

        let reason = check_bound_to(
            &jwt,
            &IssClaim::new("https://idp.example.com"),
            &bound_uri(),
        )
        .expect_err("a status list issued by another issuer must not be used for this issuer");
        assert!(
            matches!(&reason, UnboundReason::Iss { found } if found.as_str() == "https://attacker.example.com"),
            "the mismatch must name the received iss, got: {reason:?}"
        );
    }

    #[test]
    fn status_list_without_iss_is_bound_by_sub() {
        let jwt = status_list_jwt(BOUND_LIST_URL, None);

        check_bound_to(
            &jwt,
            &IssClaim::new("https://idp.example.com"),
            &bound_uri(),
        )
        .expect("iss is optional in a status list JWT, so a matching sub alone must bind it");
    }

    /// The status list `typ` MUST be `statuslist+jwt`
    /// ([draft-ietf-oauth-status-list-21 §5.1]); as a media type it compares
    /// without case and may carry the `application/` prefix ([RFC 7515 §4.1.9]).
    ///
    /// [draft-ietf-oauth-status-list-21 §5.1]: https://www.ietf.org/archive/id/draft-ietf-oauth-status-list-21.html#section-5.1
    /// [RFC 7515 §4.1.9]: https://datatracker.ietf.org/doc/html/rfc7515#section-4.1.9
    #[test]
    fn status_list_typ_matches_as_media_type() {
        for typ in [
            "statuslist+jwt",
            "StatusList+JWT",
            "application/statuslist+jwt",
            "Application/StatusList+JWT",
        ] {
            assert!(
                is_status_list_typ(typ),
                "`{typ}` names the status list media type and must be accepted"
            );
        }
        for typ in [
            "JWT",
            "jwt",
            "",
            "text/statuslist+jwt",
            "statuslist+cwt",
            "application/",
            "statuslist+jwt ",
        ] {
            assert!(
                !is_status_list_typ(typ),
                "`{typ}` is not the status list media type and must be refused"
            );
        }
    }

    /// A list is refreshed no later than its `exp` ([draft-ietf-oauth-status-list-21 §13.7]):
    /// the refresh waits the interval, cut short at `exp`, and never less than
    /// [`MIN_REFRESH_INTERVAL`].
    ///
    /// [draft-ietf-oauth-status-list-21 §13.7]: https://www.ietf.org/archive/id/draft-ietf-oauth-status-list-21.html#section-13.7
    #[test]
    fn next_refresh_is_cut_short_by_expiry() {
        let interval = Duration::from_secs(300);
        let now = 1_000;
        let expiry = |exp| {
            Some(StatusListExpiry {
                exp,
                leeway_secs: 60,
            })
        };

        assert_eq!(
            next_refresh_in(interval, None, now),
            interval,
            "a list without `exp` is refreshed by the interval alone"
        );
        assert_eq!(
            next_refresh_in(interval, expiry(1_010), now),
            Duration::from_secs(10),
            "the list is refreshed at its `exp`, while the leeway still covers the fetch"
        );
        assert_eq!(
            next_refresh_in(interval, expiry(1_002), now),
            MIN_REFRESH_INTERVAL,
            "a refresh, or a retry near `exp`, waits at least the floor"
        );
        assert_eq!(
            next_refresh_in(interval, expiry(5_000), now),
            interval,
            "a list that expires after the interval is refreshed by the interval"
        );
        assert_eq!(
            next_refresh_in(interval, expiry(900), now),
            MIN_REFRESH_INTERVAL,
            "an already expired list is refreshed after the floor, not in a busy loop"
        );
    }

    /// After a failed refresh a list is kept while it may still be relied upon,
    /// up to its `exp` plus leeway ([draft-ietf-oauth-status-list-21 §13.7]); a list
    /// that has expired or has no `exp` is dropped.
    ///
    /// [draft-ietf-oauth-status-list-21 §13.7]: https://www.ietf.org/archive/id/draft-ietf-oauth-status-list-21.html#section-13.7
    #[test]
    fn failed_refresh_keeps_list_until_it_expires() {
        let expiry = StatusListExpiry {
            exp: 1_000,
            leeway_secs: 60,
        };
        let usable = |expiry| {
            StatusListState::Usable(CachedStatusList {
                list: StatusList {
                    bit_size: 1u8.try_into().expect("valid bit size"),
                    list: vec![0],
                },
                expiry,
            })
        };
        assert_eq!(
            after_failed_refresh(&usable(Some(expiry)), 1_060),
            AfterFailedRefresh::Keep(expiry),
            "the list is usable through `exp` plus leeway, so it is kept"
        );
        assert_eq!(
            after_failed_refresh(&usable(Some(expiry)), 1_061),
            AfterFailedRefresh::DropExpired(expiry),
            "the list has expired, so it is dropped"
        );
        assert_eq!(
            after_failed_refresh(&usable(None), 1_000),
            AfterFailedRefresh::DropWithoutExp,
            "a list without `exp` has no usable-until point, so it is dropped"
        );
        let unavailable = StatusListState::Unavailable(UnavailableStatusList::new(
            900,
            Arc::new(unsupported_algorithm(Algorithm::HS256)),
        ));
        assert_eq!(
            after_failed_refresh(&unavailable, 1_000),
            AfterFailedRefresh::StayUnavailable {
                since: UnixTime(900)
            },
            "an unavailable list stays unavailable since its first failure"
        );
    }

    fn unsupported_algorithm(alg: Algorithm) -> UpdateStatusListError {
        UpdateStatusListError::UnsupportedAlgorithm {
            url: BOUND_LIST_URL.to_owned(),
            alg,
        }
    }

    fn usable_issuer_list() -> Arc<IssuerStatusList> {
        Arc::new(IssuerStatusList::for_test(
            BOUND_LIST_URL,
            StatusList {
                bit_size: 1u8.try_into().expect("valid bit size"),
                list: vec![0],
            },
        ))
    }

    fn list_of(statuses: Vec<u8>) -> CachedStatusList {
        StatusList {
            bit_size: 1u8.try_into().expect("valid bit size"),
            list: statuses,
        }
        .into()
    }

    /// Every change that makes earlier checks against the list stale clears the
    /// tokens validated against it, so a revoked or unchecked token is not served
    /// from the token cache; a change that does not, leaves them.
    #[test]
    fn writer_clears_cached_tokens_when_checks_go_stale() {
        let cleared = std::cell::Cell::new(0);
        let mut writer =
            StatusListWriter::new(usable_issuer_list(), || cleared.set(cleared.get() + 1));
        let cause = || Arc::new(unsupported_algorithm(Algorithm::HS256));

        writer.replace(list_of(vec![0]));
        assert_eq!(
            cleared.get(),
            0,
            "a refresh with the same statuses passes every token the previous list passed"
        );
        writer.replace(list_of(vec![1]));
        assert_eq!(
            cleared.get(),
            1,
            "a refreshed list may revoke cached tokens"
        );
        writer.mark_unavailable(1_000, cause());
        assert_eq!(cleared.get(), 2, "a usable list became unavailable");
        writer.mark_unavailable(1_001, cause());
        assert_eq!(
            cleared.get(),
            2,
            "the list was already unavailable, so no token was validated against it"
        );
        writer.replace(list_of(vec![0]));
        assert_eq!(
            cleared.get(),
            2,
            "no token with a `status` claim passed while the list was unavailable"
        );
    }

    /// Cancelling the refresh task stops it even while a fetch hangs, so a dropped
    /// `JwtService` leaves no task behind.
    #[tokio::test]
    async fn cancelled_refresh_task_stops_during_a_fetch() {
        // Accepts connections but never answers, so a fetch hangs.
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0")
            .await
            .expect("a local port is free");
        let uri = StatusListUri::parse(format!(
            "http://{}/statuslist",
            listener.local_addr().expect("the listener has an address")
        ))
        .expect("valid status list url");
        let http_client = HttpClient::new(HttpClientConfig {
            max_retries: 0,
            retry_delay: Duration::from_millis(3),
            request_timeout: Duration::from_secs(60),
            max_response_size_bytes: None,
        })
        .expect("http client should be constructed");
        let ctx = StatusListUpdateCtx {
            source: StatusListSource {
                uri,
                iss: IssClaim::new("https://idp.example.com"),
                validator: JwtValidator::for_status_list(&HashSet::new(), false),
                key_service: Arc::new(KeyService::default()),
                http_client,
            },
            schedule: RefreshSchedule::after_load(Duration::from_millis(10)),
            refresh_interval_max: Duration::from_millis(10),
            logger: None,
        };
        let cancel_tkn = CancellationToken::new();
        let task = crate::rt::spawn_task(keep_status_list_updated_until_cancelled(
            StatusListWriter::new(usable_issuer_list(), || {}),
            ctx,
            cancel_tkn.clone(),
        ));

        let (_fetch, _) = listener
            .accept()
            .await
            .expect("the refresh task starts a fetch");
        cancel_tkn.cancel();
        let stopped = tokio::select! {
            ended = task.try_await_result() => {
                ended.expect("the task ends without panicking");
                true
            },
            () = sleep(Duration::from_secs(2)) => false,
        };
        assert!(
            stopped,
            "a cancelled task must stop without waiting for its fetch to time out"
        );
    }

    /// A list expiring at `exp` with no leeway, so it has passed one second later.
    fn list_expiring_at(exp: u64) -> CachedStatusList {
        CachedStatusList {
            expiry: Some(StatusListExpiry {
                exp,
                leeway_secs: 0,
            }),
            ..list_of(vec![0])
        }
    }

    /// Tokens validated against a list are cleared once it expires, even while the
    /// refresh task is still fetching its successor, so the token cache does not
    /// serve them unchecked ([draft-ietf-oauth-status-list-21 §13.7]).
    ///
    /// [draft-ietf-oauth-status-list-21 §13.7]: https://www.ietf.org/archive/id/draft-ietf-oauth-status-list-21.html#section-13.7
    #[tokio::test]
    async fn writer_clears_cached_tokens_when_list_expires_during_a_fetch() {
        let cleared = std::cell::Cell::new(0);
        let mut writer =
            StatusListWriter::new(usable_issuer_list(), || cleared.set(cleared.get() + 1));
        let hanging_fetch = || std::future::pending::<()>();
        let run_for = Duration::from_millis(1_500);

        assert_eq!(
            writer.expire_during(async { 7 }).await,
            7,
            "the work's result is returned"
        );
        assert_eq!(cleared.get(), 0, "a list without `exp` never expires");

        for expected in [1, 2] {
            writer.replace(list_expiring_at(jsonwebtoken::get_current_timestamp()));
            let finished = tokio::select! {
                () = writer.expire_during(hanging_fetch()) => true,
                () = sleep(run_for) => false,
            };
            assert!(!finished, "the fetch never finishes");
            assert_eq!(
                cleared.get(),
                expected,
                "the list expired during the fetch, so its tokens are cleared once"
            );
        }

        writer.replace(list_expiring_at(
            jsonwebtoken::get_current_timestamp() + 3_600,
        ));
        let finished = tokio::select! {
            () = writer.expire_during(hanging_fetch()) => true,
            () = sleep(run_for) => false,
        };
        assert!(!finished, "the fetch never finishes");
        assert_eq!(
            cleared.get(),
            2,
            "a list that has not expired keeps the tokens validated against it"
        );
    }

    /// A list that could not be refreshed stays marked unavailable from its first
    /// failure, with the latest cause, so the admin sees since when and why.
    #[test]
    fn unavailable_list_keeps_first_failure_time_and_latest_cause() {
        let mut writer = StatusListWriter::new(usable_issuer_list(), || {});
        writer.mark_unavailable(
            1_767_225_600,
            Arc::new(unsupported_algorithm(Algorithm::ES256)),
        );
        writer.mark_unavailable(
            1_767_225_900,
            Arc::new(unsupported_algorithm(Algorithm::HS256)),
        );

        let err = writer
            .list
            .check_status(BOUND_LIST_URL, 0, 1_767_226_000)
            .expect_err("an unavailable list gives no statement about the token");
        assert!(
            matches!(
                &err,
                StatusCheckError::Unavailable { uri, unavailable }
                    if uri == BOUND_LIST_URL
                        && unavailable.since() == UnixTime(1_767_225_600)
                        && matches!(
                            unavailable.cause(),
                            UpdateStatusListError::UnsupportedAlgorithm {
                                alg: Algorithm::HS256,
                                ..
                            }
                        )
            ),
            "the rejection names the list, the first failure time and the latest cause, got: \
             {err:?}"
        );
    }

    /// A token is checked only against its own issuer's list; a token that names
    /// another list is rejected with both URIs, so the admin sees the mismatch.
    #[test]
    fn token_referencing_another_list_is_rejected() {
        let other = "https://other.example.com/statuslist/1";
        let err = usable_issuer_list()
            .check_status(other, 0, 1_000)
            .expect_err("the token names a list its issuer does not publish");
        assert!(
            matches!(
                &err,
                StatusCheckError::ForeignStatusList { expected, found }
                    if expected == BOUND_LIST_URL && found == other
            ),
            "the rejection must name the issuer's list and the one the token named, got: {err:?}"
        );
    }

    #[test]
    fn token_referencing_its_list_spelled_differently_is_rejected() {
        for uri in [
            "HTTPS://IDP.EXAMPLE.COM/statuslist/1",
            "https://idp.example.com:443/statuslist/1",
            "https://idp.example.com/statuslist/./1",
            " https://idp.example.com/statuslist/1",
        ] {
            let err = usable_issuer_list()
                .check_status(uri, 0, 1_000)
                .expect_err("the spec requires the list's sub to equal the token's uri");
            assert!(
                matches!(
                    &err,
                    StatusCheckError::ForeignStatusList { expected, found }
                        if expected == BOUND_LIST_URL && found == uri
                ),
                "`{uri}` must be refused as another list, got: {err:?}"
            );
        }
    }

    /// A token references its list by the URI the list's `sub` holds, which is the
    /// URI as the discovery document writes it, so that is what the token's `uri`
    /// is compared with.
    #[test]
    fn token_referencing_its_list_as_discovery_writes_it_is_checked() {
        let list = IssuerStatusList::for_test(
            NON_CANONICAL_LIST_URI,
            StatusList {
                bit_size: 1u8.try_into().expect("valid bit size"),
                list: vec![0],
            },
        );
        assert_eq!(
            list.uri,
            non_canonical_uri(),
            "the list keeps the URI as written"
        );
        list.check_status(NON_CANONICAL_LIST_URI, 0, 1_000)
            .expect("the token names its list as the discovery document writes it");

        let err = list
            .check_status(BOUND_LIST_URL, 0, 1_000)
            .expect_err("the parsed form is another spelling of the list's URI");
        assert!(
            matches!(
                &err,
                StatusCheckError::ForeignStatusList { expected, found }
                    if expected == NON_CANONICAL_LIST_URI && found == BOUND_LIST_URL
            ),
            "the rejection must name the URI as written and the one the token named, got: {err:?}"
        );
    }

    #[test]
    fn zero_ttl_is_floored() {
        let max = Duration::from_secs(300);
        assert_eq!(
            effective_refresh_interval(Some(0), max),
            MIN_REFRESH_INTERVAL
        );
        assert_eq!(
            effective_refresh_interval(Some(1), max),
            Duration::from_secs(5),
            "an issuer's `ttl` below the 5 s floor of the bootstrap max is raised to it"
        );
        assert_eq!(
            effective_refresh_interval(Some(0), Duration::from_millis(200)),
            Duration::from_millis(200)
        );
        assert_eq!(
            effective_refresh_interval(Some(60), max),
            Duration::from_secs(60)
        );
    }

    fn access_token_kind() -> TokenKind<'static> {
        TokenKind::AuthorizeMultiIssuer("Acme::Access_Token".into())
    }

    /// Caches `jwt` as a validated access token of `issuer`.
    fn cache_token_of(cache: &TokenCache, issuer: &Arc<TrustedIssuer>, jwt: &str) {
        let now = chrono::Utc::now();
        let miss = cache
            .lookup_jwt(&access_token_kind(), jwt, issuer.iss_claim())
            .miss()
            .expect("the token is not cached yet");
        let claims = HashMap::from([(
            "exp".to_string(),
            serde_json::json!(now.timestamp() + 3_600),
        )]);
        miss.save(
            Arc::new(Token::new(
                TokenClaims::from(claims),
                TokenIssuer::Jwt(issuer.clone()),
            )),
            now,
        );
    }

    fn is_cached(cache: &TokenCache, issuer: &Arc<TrustedIssuer>, jwt: &str) -> bool {
        cache
            .lookup_jwt(&access_token_kind(), jwt, issuer.iss_claim())
            .hit()
            .is_some()
    }

    /// A refreshed list replaces the one in use and retires the tokens of its
    /// issuer cached against the old one, so a token revoked by the refresh is
    /// not served from the token cache.
    #[tokio::test]
    async fn keep_status_list_updated() {
        let http_client = HttpClient::new(HttpClientConfig {
            max_retries: 0,
            retry_delay: Duration::from_millis(3),
            request_timeout: Duration::from_millis(500),
            max_response_size_bytes: None,
        })
        .expect("http client should be constructed");

        // Setup
        let key_service = KeyService::default();
        let mut mock_server = MockServer::new_with_defaults().await.unwrap();
        key_service
            .fetch_keys(
                &mock_server.openid_config().issuer,
                &mock_server.openid_config().jwks_uri,
                None,
                http_client.clone(),
            )
            .await
            .unwrap();
        // we initialize the status list with a 1 sec ttl
        mock_server.generate_status_list_endpoint(1u8.try_into().unwrap(), &[0b1111_1110], Some(1));

        let ti = TrustedIssuer::from_configuration(
            "some_iss",
            mock_server.openid_config_endpoint().unwrap(),
        )
        .expect("test configuration endpoint should derive an iss");

        let issuer = Arc::new(ti);
        let other_issuer = Arc::new(
            TrustedIssuer::from_configuration(
                "other_iss",
                Url::parse("https://other.example.com/.well-known/openid-configuration")
                    .expect("valid configuration url"),
            )
            .expect("the configuration endpoint derives an iss"),
        );
        let token_cache = TokenCache::default();
        cache_token_of(&token_cache, &issuer, "revoked-by-refresh");
        cache_token_of(&token_cache, &other_issuer, "of-another-issuer");

        let iss_config = IssuerConfig {
            policy: issuer.clone(),
            openid_config: Some(mock_server.openid_config()),
        };
        let status_list = start_status_list(
            &iss_config,
            InitForIssArgs {
                status_list_validator: JwtValidator::for_status_list(
                    &HashSet::from([Algorithm::HS256]),
                    false,
                ),
                key_service: Arc::new(key_service),
                token_cache: token_cache.clone(),
                logger: None,
                http_client,
                // Small cap so the JWT ttl (1s) is capped to a sub-second
                // value, keeping the test fast.
                refresh_interval_max: Duration::from_millis(200),
                cancel_tkn: CancellationToken::new(),
            },
        )
        .await
        .expect("the mock issuer publishes a status list");

        // Check if the status list is the same as we first generated
        assert_eq!(
            usable_list(&status_list),
            StatusList {
                bit_size: 1u8.try_into().unwrap(),
                list: vec![0b1111_1110],
            },
            "the status list is wrong",
        );
        assert!(
            is_cached(&token_cache, &issuer, "revoked-by-refresh"),
            "loading the first list keeps the issuer's cached tokens"
        );

        // Update the status in the server
        mock_server.generate_status_list_endpoint(1u8.try_into().unwrap(), &[0b0000_0001], None);

        // Wait for the token to expire and get updated
        tokio::time::sleep(Duration::from_millis(600)).await;

        // Check if the status list got updated
        assert_eq!(
            usable_list(&status_list),
            StatusList {
                bit_size: 1u8.try_into().unwrap(),
                list: vec![0b0000_0001],
            },
            "the status list was not updated",
        );
        assert!(
            !is_cached(&token_cache, &issuer, "revoked-by-refresh"),
            "a token validated against the replaced list must not be served from the cache"
        );
        assert!(
            is_cached(&token_cache, &other_issuer, "of-another-issuer"),
            "the refresh of one issuer's list keeps the cached tokens of another issuer"
        );
    }

    /// When the Status List JWT has no `ttl` claim, the bootstrap-config
    /// `status_list_refresh_interval_max` is used directly so the background
    /// refresh task still runs.
    #[tokio::test]
    async fn refresh_max_used_when_jwt_has_no_ttl() {
        let http_client = HttpClient::new(HttpClientConfig {
            max_retries: 0,
            retry_delay: Duration::from_millis(3),
            request_timeout: Duration::from_millis(500),
            max_response_size_bytes: None,
        })
        .expect("http client should be constructed");

        let key_service = KeyService::default();
        let mut mock_server = MockServer::new_with_defaults().await.unwrap();
        key_service
            .fetch_keys(
                &mock_server.openid_config().issuer,
                &mock_server.openid_config().jwks_uri,
                None,
                http_client.clone(),
            )
            .await
            .unwrap();
        // initial JWT has no `ttl` claim - relies on the max to schedule a refresh
        mock_server
            .generate_status_list_endpoint_without_ttl(1u8.try_into().unwrap(), &[0b1111_1110]);

        let ti = TrustedIssuer::from_configuration(
            "some_iss",
            mock_server.openid_config_endpoint().unwrap(),
        )
        .expect("test configuration endpoint should derive an iss");

        let iss_config = IssuerConfig {
            policy: Arc::new(ti),
            openid_config: Some(mock_server.openid_config()),
        };
        // 1-second max so the test runs fast
        let status_list = start_status_list(
            &iss_config,
            InitForIssArgs {
                status_list_validator: JwtValidator::for_status_list(
                    &HashSet::from([Algorithm::HS256]),
                    false,
                ),
                key_service: Arc::new(key_service),
                token_cache: TokenCache::default(),
                logger: None,
                http_client,
                refresh_interval_max: Duration::from_millis(200),
                cancel_tkn: CancellationToken::new(),
            },
        )
        .await
        .expect("the mock issuer publishes a status list");

        // Update server-side list (still without ttl) before refresh fires
        mock_server
            .generate_status_list_endpoint_without_ttl(1u8.try_into().unwrap(), &[0b0000_0001]);

        tokio::time::sleep(Duration::from_millis(600)).await;

        assert_eq!(
            usable_list(&status_list),
            StatusList {
                bit_size: 1u8.try_into().unwrap(),
                list: vec![0b0000_0001],
            },
            "max interval did not trigger a refresh",
        );
    }

    /// When the Status List JWT's `ttl` exceeds the bootstrap-config
    /// `status_list_refresh_interval_max`, the refresh loop must cap the sleep
    /// at the max so the cache still refreshes before the JWT's own ttl.
    #[tokio::test]
    async fn refresh_capped_when_jwt_ttl_exceeds_max() {
        let http_client = HttpClient::new(HttpClientConfig {
            max_retries: 0,
            retry_delay: Duration::from_millis(3),
            request_timeout: Duration::from_millis(500),
            max_response_size_bytes: None,
        })
        .expect("http client should be constructed");

        let key_service = KeyService::default();
        let mut mock_server = MockServer::new_with_defaults().await.unwrap();
        key_service
            .fetch_keys(
                &mock_server.openid_config().issuer,
                &mock_server.openid_config().jwks_uri,
                None,
                http_client.clone(),
            )
            .await
            .unwrap();
        // JWT ttl = 10s, much larger than refresh_interval_max = 1s
        mock_server.generate_status_list_endpoint(
            1u8.try_into().unwrap(),
            &[0b1111_1110],
            Some(10),
        );

        let ti = TrustedIssuer::from_configuration(
            "some_iss",
            mock_server.openid_config_endpoint().unwrap(),
        )
        .expect("test configuration endpoint should derive an iss");

        let iss_config = IssuerConfig {
            policy: Arc::new(ti),
            openid_config: Some(mock_server.openid_config()),
        };
        let status_list = start_status_list(
            &iss_config,
            InitForIssArgs {
                status_list_validator: JwtValidator::for_status_list(
                    &HashSet::from([Algorithm::HS256]),
                    false,
                ),
                key_service: Arc::new(key_service),
                token_cache: TokenCache::default(),
                logger: None,
                http_client,
                refresh_interval_max: Duration::from_millis(200),
                cancel_tkn: CancellationToken::new(),
            },
        )
        .await
        .expect("the mock issuer publishes a status list");

        // Update the server-side list before the cap-driven refresh fires.
        mock_server.generate_status_list_endpoint(
            1u8.try_into().unwrap(),
            &[0b0000_0001],
            Some(10),
        );

        // Sleep > refresh_interval_max but < JWT ttl: refresh only fires if
        // the loop honored min(ttl, refresh_interval_max).
        tokio::time::sleep(Duration::from_millis(600)).await;

        assert_eq!(
            usable_list(&status_list),
            StatusList {
                bit_size: 1u8.try_into().unwrap(),
                list: vec![0b0000_0001],
            },
            "refresh did not respect the configured cap over the JWT ttl",
        );
    }

    /// A list signed with an algorithm outside `signature_algorithms_supported`
    /// is refused by name, before its signature is checked.
    #[tokio::test]
    async fn list_signed_with_unsupported_algorithm_is_refused() {
        let mut mock = MockServer::new_with_defaults()
            .await
            .expect("mock server should start");
        mock.serve_status_list(MockStatusList {
            list: &[0],
            ..Default::default()
        });
        let uri = mock
            .status_list_endpoint()
            .expect("the mock serves a status list");
        let source = StatusListSource {
            uri: uri.clone(),
            iss: mock.issuer(),
            validator: JwtValidator::for_status_list(&HashSet::from([Algorithm::RS256]), true),
            key_service: Arc::new(KeyService::default()),
            http_client: HttpClient::new(HttpClientConfig {
                max_retries: 0,
                retry_delay: Duration::from_millis(3),
                request_timeout: Duration::from_secs(5),
                max_response_size_bytes: None,
            })
            .expect("http client should be constructed"),
        };

        let err = source
            .fetch()
            .await
            .err()
            .expect("an HS256 list must be refused when only RS256 is supported");
        assert!(
            matches!(
                &err,
                UpdateStatusListError::UnsupportedAlgorithm { url, alg: Algorithm::HS256 }
                    if *url == uri.to_string()
            ),
            "the refusal must name the list and its algorithm, got: {err:?}"
        );
    }

    /// Each failed fetch doubles the wait from `MIN_REFRESH_INTERVAL`, never past
    /// the regular interval, and a successful fetch restores the interval.
    #[test]
    fn refresh_schedule_backs_off_after_failures_and_resets_on_success() {
        let interval = Duration::from_secs(300);
        let mut schedule = RefreshSchedule::after_failed_load(interval);
        let waits: Vec<u64> = (0..8)
            .map(|_| {
                let wait = schedule.next_in(None, 0).as_secs();
                schedule.record_failure();
                wait
            })
            .collect();
        assert_eq!(
            waits,
            [5, 10, 20, 40, 80, 160, 300, 300],
            "retries back off from 5 s and are capped by the interval"
        );

        schedule.record_success(interval);
        assert_eq!(
            schedule.next_in(None, 0),
            interval,
            "a successful fetch restores the regular interval"
        );
        assert_eq!(
            RefreshSchedule::after_load(Duration::from_millis(200)).next_in(None, 0),
            Duration::from_millis(200),
            "a list that loaded waits the regular interval, even below 5 s"
        );
    }

    /// A list that could not be loaded is retried soon, not after the whole
    /// refresh interval: one failed fetch, such as the issuer restarting, would
    /// otherwise reject every token that carries `status` for that long.
    #[tokio::test]
    async fn unavailable_list_is_retried_before_the_refresh_interval() {
        let http_client = HttpClient::new(HttpClientConfig {
            max_retries: 0,
            retry_delay: Duration::from_millis(3),
            request_timeout: Duration::from_millis(500),
            max_response_size_bytes: None,
        })
        .expect("http client should be constructed");
        let mut mock_server = MockServer::new_with_defaults()
            .await
            .expect("mock server should start");
        let key_service = KeyService::default();
        key_service
            .fetch_keys(
                &mock_server.openid_config().issuer,
                &mock_server.openid_config().jwks_uri,
                None,
                http_client.clone(),
            )
            .await
            .expect("mock JWKS should load");
        mock_server.fail_status_list_endpoint(1);
        let issuer = TrustedIssuer::from_configuration(
            "some_iss",
            mock_server
                .openid_config_endpoint()
                .expect("mock serves an OpenID configuration"),
        )
        .expect("test configuration endpoint should derive an iss");
        let iss_config = IssuerConfig {
            policy: Arc::new(issuer),
            openid_config: Some(mock_server.openid_config()),
        };

        let status_list = start_status_list(
            &iss_config,
            InitForIssArgs {
                status_list_validator: JwtValidator::for_status_list(
                    &HashSet::from([Algorithm::HS256]),
                    true,
                ),
                key_service: Arc::new(key_service),
                token_cache: TokenCache::default(),
                logger: None,
                http_client,
                refresh_interval_max: Duration::from_secs(300),
                cancel_tkn: CancellationToken::new(),
            },
        )
        .await
        .expect("the mock issuer publishes a status list");
        assert!(
            status_list.state.load().as_usable().is_none(),
            "the first fetch failed, so the list starts unavailable"
        );

        // the issuer is back
        mock_server.serve_status_list(MockStatusList {
            list: &[0],
            ..Default::default()
        });
        let deadline = tokio::time::Instant::now() + MIN_REFRESH_INTERVAL * 2;
        while status_list.state.load().as_usable().is_none() {
            assert!(
                tokio::time::Instant::now() < deadline,
                "the unavailable list must be retried within {:?}, not after the 300 s \
                 refresh interval",
                MIN_REFRESH_INTERVAL * 2
            );
            tokio::time::sleep(Duration::from_millis(100)).await;
        }
    }
}
