# This software is available under the Apache-2.0 license.
# See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
#
# Copyright (c) 2024, Gluu, Inc.

from typing import Optional, List, final, Dict, Any, ClassVar
from datetime import timedelta
from enum import Enum
from typing_extensions import deprecated

@final
class BootstrapConfig:
    """
    Represents the configuration options for bootstrapping the application.

    Example Usage:
        bootstrap_config = BootstrapConfig({
            "CEDARLING_APPLICATION_NAME": "MyApp",
            "CEDARLING_LOG_TYPE": "memory",
            "CEDARLING_LOG_TTL": 30,
            ...
        })
    """

    def __init__(
        self,
        options: dict,
    ) -> None:
        """
        Initialize a new instance of the class with configuration options.

        Args:
            options (dict): A dictionary containing configuration key-value pairs.
            For more information visit https://docs.jans.io/head/cedarling/cedarling-properties/
        Returns:
            None: This method initializes the instance.

        Raises:
            KeyError: If any required configuration key is missing.
            ValueError: If a provided value is invalid or extraction fails.
        """
        ...

    @staticmethod
    def load_from_file(path: str) -> BootstrapConfig:
        """
        Loads the configuration from a file.

        Args:
            path (str): The path to the configuration file.

        Returns:
            BootstrapConfig: An instance of the configuration class.

        Raises:
            ValueError: If a provided value is invalid or decoding fails.
            OSError: If there is an error while reading the file.
        """
        ...

    @staticmethod
    def load_from_json(config_json: str) -> BootstrapConfig:
        """
        Loads the configuration from a JSON string.

        Args:
            config_json (str): The JSON string containing the configuration.

        Returns:
            BootstrapConfig: An instance of the configuration class.

        Raises:
            ValueError: If a provided value is invalid or extraction fails.
        """
        ...

    @staticmethod
    def from_env(options: Dict | None = None) -> BootstrapConfig:
        """
        Loads the configuration from environment variables.

        Reads environment variables matching the configuration keys listed in the
        class documentation. All required keys must be present in the environment.
        You can specify dict, but keys from environment variables have bigger priority.

        Returns:
            BootstrapConfig: An instance of the configuration class.

        Raises:
            KeyError: If any required environment variable is missing.
            ValueError: If a provided value is invalid or extraction fails.
        """
        ...

@final
class Cedarling:
    def __init__(self, config: BootstrapConfig) -> None:
        """
        Initializes the Cedarling instance with the provided configuration.

        Args:
            config: A BootstrapConfig object with startup settings.

        Raises:
            ValueError: If configuration is invalid or initialization fails.
        """
        ...

    def authorize(self, request: RequestUnsigned) -> AuthorizeResult:
        """
        Authorize a request with entity data supplied by the caller.

        Args:
            request: RequestUnsigned struct for authorize.

        Returns:
            AuthorizeResult: The authorization result.

        Raises:
            ActionError: Error encountered while parsing Action to EntityUid.
            CreateContextError: Error encountered while validating context according to the schema.
            InvalidPrincipalError: Error encountered while creating cedar_policy::Request for principal.
            ValidateEntitiesError: Error encountered while validating the entities to the schema.
            EntitiesToJsonError: Error encountered while parsing all entities to json for logging.
            BuildContextError: Error encountered while building the request context.
            BuildEntityError: Error encountered while building Cedar entities.
            BuildUnsignedRoleEntityError: Error building Role entity for unsigned request.
            RequestValidationError: Error encountered while validating the request.
            RuntimeError: If JSON conversion of context fails.
        """
        ...

    @deprecated("Deprecated since 2.8.0, removed in 2.10.0: use authorize")
    def authorize_unsigned(self, request: RequestUnsigned) -> AuthorizeResult:
        """Old name of `authorize`."""
        ...

    def authorize_multi_issuer(
        self, request: AuthorizeMultiIssuerRequest
    ) -> MultiIssuerAuthorizeResult:
        """
        Authorize multi-issuer request.
        Makes authorization decision based on multiple JWT tokens from different issuers.

        Args:
            request: AuthorizeMultiIssuerRequest struct for authorize.

        Returns:
            MultiIssuerAuthorizeResult: The multi-issuer authorization result.

        Raises:
            ProcessTokens: Error encountered while processing JWT token data.
            ActionError: Error encountered while parsing Action to EntityUid.
            CreateContextError: Error encountered while validating context according to the schema.
            InvalidPrincipalError: Error encountered while creating cedar_policy::Request for principal.
            ValidateEntitiesError: Error encountered while validating the entities to the schema.
            EntitiesToJsonError: Error encountered while parsing all entities to json for logging.
            BuildContextError: Error encountered while building the request context.
            BuildEntityError: Error encountered while building Cedar entities.
            MultiIssuerValidationError: Error encountered during multi-issuer token validation.
            MultiIssuerEntityError: Error encountered while building multi-issuer entities.
            RequestValidationError: Error encountered while validating the request.
            RuntimeError: If JSON conversion of context fails.
        """
        ...

    def authorize_batch(
        self, request: BatchAuthorizeUnsignedRequest
    ) -> BatchAuthorizeUnsignedResponse:
        """
        Authorize a batch of requests against one shared principal, with entity
        data supplied by the caller.

        Setup work (principal build + pushed-data snapshot) runs once and each
        item is evaluated in input order. Batch-level failures (validation,
        principal parse) raise ``BatchValidationError``; per-item failures
        are returned as BatchItemError entries that callers must inspect without affecting other items.

        Args:
            request: BatchAuthorizeUnsignedRequest with items and optional principal.

        Returns:
            BatchAuthorizeUnsignedResponse with ``batch_id`` and per-item results.

        Raises:
            BatchValidationError: If the batch request is empty or malformed.
            AuthorizeError: Any batch-level authorization error variant.
        """
        ...

    @deprecated("Deprecated since 2.8.0, removed in 2.10.0: use authorize_batch")
    def authorize_unsigned_batch(
        self, request: BatchAuthorizeUnsignedRequest
    ) -> BatchAuthorizeUnsignedResponse:
        """Old name of `authorize_batch`."""
        ...

    def authorize_multi_issuer_batch(
        self, request: BatchAuthorizeMultiIssuerRequest
    ) -> BatchAuthorizeMultiIssuerResponse:
        """
        Authorize a batch of multi-issuer requests against one shared token set.

        Tokens are validated and token/issuer entities built once, then each
        item is evaluated in input order. Batch-level failures (validation,
        JWT verification, status-list refresh) raise; per-item failures
        are returned as BatchItemError entries that callers must inspect.

        Args:
            request: BatchAuthorizeMultiIssuerRequest with items and tokens.

        Returns:
            BatchAuthorizeMultiIssuerResponse with ``batch_id`` and per-item results.

        Raises:
            BatchValidationError: If the batch request is empty or malformed.
            AuthorizeError: Any batch-level authorization error variant.
        """
        ...

    def get_matching_policies_unsigned(
        self,
        principal: Optional[EntityData],
        actions: List[str],
        resources: List[EntityData],
    ) -> List["PolicyMetadata"]:
        """
        Returns metadata for all policies whose scope constraints are compatible
        with the given principal, actions, and resources.

        This performs scope-level filtering only (principal/action/resource constraints).
        Policies with `when`/`unless` conditions may still not apply at evaluation time.

        Args:
            principal: Optional EntityData representing the principal entity. When
                ``None``, policies are filtered assuming an unknown principal.
            actions: List of action strings (e.g., 'Jans::Action::"Read"').
            resources: List of EntityData representing resource entities.

        Returns:
            A list of PolicyMetadata objects for matching policies.

        Raises:
            AuthorizeError: If policy matching fails.
        """
        ...

    def get_matching_policies_multi_issuer(
        self,
        tokens: List[TokenInput],
        actions: List[str],
        resources: List[EntityData],
    ) -> List["PolicyMetadata"]:
        """
        Returns metadata for all policies whose scope constraints are compatible
        with the given token-derived principals, actions, and resources.

        Tokens are validated and their mapping types used as principal entity types.

        Args:
            tokens: List of TokenInput representing JWT tokens with mapping types.
            actions: List of action strings (e.g., 'Jans::Action::"Read"').
            resources: List of EntityData representing resource entities.

        Returns:
            A list of PolicyMetadata objects for matching policies.

        Raises:
            AuthorizeError: If token validation or policy matching fails.
        """
        ...

    def annotations_map(self, policy_ids: List[str]) -> Dict[str, str]:
        """
        Merge the annotations (``@key("value")``) of the given policies into a single dict.

        Intended for resolving the determining policies of an authorization decision:
        pass ``list(result.response().diagnostics.reason)``.

        Lossy: if the same annotation key appears on several policies, one value wins
        arbitrarily. Use ``annotation_values`` / ``annotations_by_policy`` when
        duplicates matter. Unknown policy IDs are silently skipped.

        Args:
            policy_ids: List of policy ID strings.

        Returns:
            A dict mapping annotation keys to values.
        """
        ...

    def annotation_values(self, policy_ids: List[str], key: str) -> List[str]:
        """
        Collect every value of the annotation ``key`` across the given policies,
        preserving duplicates. Unknown policy IDs are silently skipped.

        Args:
            policy_ids: List of policy ID strings.
            key: The annotation key to look up.

        Returns:
            A list of annotation values.
        """
        ...

    def annotations_by_policy(self, policy_ids: List[str]) -> Dict[str, Dict[str, str]]:
        """
        Return the annotations of each given policy, grouped by policy ID
        the loss-free companion to ``annotations_map``. Unknown policy IDs are
        silently skipped.

        Args:
            policy_ids: List of policy ID strings.

        Returns:
            A dict mapping policy IDs to their annotation dicts.
        """
        ...

    def pop_logs(self) -> List[Dict]:
        """
        Retrieves and removes all logs from storage.

        Returns:
            A list of log entries as Python dictionaries.

        Raises:
            RuntimeError: If JSON conversion of log entries fails.
        """
        ...

    def get_log_by_id(self, id: str) -> Optional[Dict]:
        """
        Gets a log entry by its ID.

        Args:
            id: The log entry ID.

        Returns:
            The log entry as a dictionary, or None if not found.

        Raises:
            RuntimeError: If JSON conversion of log entry fails.
        """
        ...

    def get_log_ids(self) -> List[str]:
        """
        Retrieves all stored log IDs.

        Returns:
            A list of log entry IDs.
        """
        ...

    def get_logs_by_tag(self, tag: str) -> List[Dict]:
        """
        Retrieves all logs matching a specific tag. Tags can be 'log_kind', 'log_level' params from log entries.

        Args:
            tag: A string specifying the tag type.

        Returns:
            A list of log entries filtered by the tag, each converted to a Python dictionary.

        Raises:
            RuntimeError: If JSON conversion of log entries fails.
        """
        ...

    def get_logs_by_request_id(self, request_id: str) -> List[Dict]:
        """
        Retrieves log entries associated with a specific request ID.

        Args:
            request_id: The unique identifier for the request.

        Returns:
            A list of dictionaries, each representing a log entry related to the specified request ID.

        Raises:
            RuntimeError: If JSON conversion of log entries fails.
        """
        ...

    def get_logs_by_request_id_and_tag(self, request_id: str, tag: str) -> List[Dict]:
        """
        Retrieves all logs associated with a specific request ID and tag.

        Args:
            request_id: The request ID as a string.
            tag: The tag type as a string.

        Returns:
            A list of log entries matching both the request ID and tag, each converted to a Python dictionary.

        Raises:
            RuntimeError: If JSON conversion of log entries fails.
        """
        ...

    def shut_down(self): ...

    def push_data_ctx(
        self, key: str, value: Any, ttl_secs: Optional[int] = None
    ) -> None:
        """
        Push a value into the data store with an optional TTL.

        If the key already exists, the value will be replaced.
        If TTL is not provided, the default TTL from configuration is used.

        Args:
            key: The key for the data entry.
            value: The value to store. Can be any JSON-serializable Python object.
            ttl_secs: Optional TTL in seconds (None uses default from config).

        Raises:
            DataErrorCtx: If the operation fails.
        """
        ...

    def get_data_ctx(self, key: str) -> Optional[Any]:
        """
        Get a value from the data store by key.

        Returns None if the key doesn't exist or the entry has expired.
        If metrics are enabled, increments the access count for the entry.

        Args:
            key: The key to retrieve.

        Returns:
            The value as a Python object, or None if not found.

        Raises:
            DataErrorCtx: If the operation fails.
        """
        ...

    def get_data_entry_ctx(self, key: str) -> Optional["DataEntry"]:
        """
        Get a data entry with full metadata by key.

        Returns None if the key doesn't exist or the entry has expired.
        Includes metadata like creation time, expiration, access count, and type.

        Args:
            key: The key to retrieve.

        Returns:
            A DataEntry object with metadata, or None if not found.

        Raises:
            DataErrorCtx: If the operation fails.
        """
        ...

    def remove_data_ctx(self, key: str) -> bool:
        """
        Remove a value from the data store by key.

        Args:
            key: The key to remove.

        Returns:
            True if the key existed and was removed, False otherwise.

        Raises:
            DataErrorCtx: If the operation fails.
        """
        ...

    def clear_data_ctx(self) -> None:
        """
        Clear all entries from the data store.

        Raises:
            DataErrorCtx: If the operation fails.
        """
        ...

    def list_data_ctx(self) -> List["DataEntry"]:
        """
        List all entries with their metadata.

        Returns a list of DataEntry objects containing key, value, type, and timing metadata.

        Returns:
            A list of DataEntry objects.

        Raises:
            DataErrorCtx: If the operation fails.
        """
        ...

    def get_stats_ctx(self) -> "DataStoreStats":
        """
        Get statistics about the data store.

        Returns current entry count, capacity limits, and configuration state.

        Returns:
            A DataStoreStats object.

        Raises:
            DataErrorCtx: If the operation fails.
        """
        ...

    def drain_metrics(self) -> "MetricsSnapshot":
        """
        Destructive read: return the telemetry metrics snapshot and reset
        the counters for the next interval.

        Only available when `CEDARLING_METRICS_COLLECTION` is enabled and no
        Lock telemetry ticker owns the collector. Raises `ValueError` when
        Lock telemetry owns the collector, i.e. whenever
        `CEDARLING_LOCK_TELEMETRY_INTERVAL` is set, even if the Lock
        server has no telemetry endpoint. `interval` is a
        `datetime.timedelta` with sub-second precision.

        Raises:
            ValueError: If metrics collection is disabled or owned by lock
                telemetry.
        """
        ...

    def policy_store_id(self) -> Optional[str]:
        """
        Get the ID of the currently published policy store.

        Returns:
            The store ID, or None when the store carries no ID.
            The value is opaque and source-dependent; it may change
            after a background refresh.
        """
        ...

    def is_trusted_issuer_loaded_by_name(self, issuer_name: str) -> bool:
        """
        Check whether a trusted issuer was loaded by name.

        Args:
            issuer_name: The issuer name to check, the `issuer` of its token types.

        Returns:
            True if the trusted issuer is loaded, otherwise False.
        """
        ...
    def is_trusted_issuer_loaded_by_iss(self, iss_claim: str) -> bool:
        """
        Check whether a trusted issuer was loaded by `iss` claim.

        Args:
            iss_claim: The issuer claim value to check.

        Returns:
            True if the trusted issuer is loaded, otherwise False.
        """
        ...
    def total_issuers(self) -> int:
        """
        Get the total number of trusted issuer entries discovered.

        Returns:
            int: Total trusted issuer count.
        """
        ...
    def loaded_trusted_issuers_count(self) -> int:
        """
        Get the number of trusted issuers loaded successfully.

        Returns:
            int: Number of successfully loaded trusted issuers.
        """
        ...
    def loaded_trusted_issuer_ids(self) -> List[str]:
        """
        Get identifiers of trusted issuers loaded successfully.

        Returns:
            List[str]: A list of trusted issuer identifiers.
        """
        ...
    def failed_trusted_issuer_ids(self) -> List[str]:
        """
        Get identifiers of trusted issuers that failed to load.

        Returns:
            List[str]: A list of trusted issuer identifiers.
        """
        ...

@final
class RequestUnsigned:
    principal: Optional[EntityData]
    action: str
    resource: EntityData
    context: Dict[str, Any]
    options: Optional[AuthorizeOptions]
    custom_policies: Optional[CustomPolicies]

    def __init__(
        self,
        action: str,
        resource: EntityData,
        context: Dict[str, Any],
        principal: Optional[EntityData] = None,
        options: Optional[AuthorizeOptions] = None,
        custom_policies: Optional[CustomPolicies] = None,
    ) -> None: ...

@final
class TraceContext:
    """TRACE execution context, already normalized by the host."""

    execution_id: str
    execution_authority: str
    workload_id: str
    workload_instance_id: Optional[str]

    def __init__(
        self,
        execution_id: str,
        execution_authority: str,
        workload_id: str,
        workload_instance_id: Optional[str] = None,
    ) -> None: ...

@final
class AuthorizeOptions:
    """Per-call metadata of a request; never changes the decision."""

    trace: Optional[TraceContext]

    def __init__(self, trace: Optional[TraceContext] = None) -> None: ...

@final
class CustomPolicies:
    """Policies of one tenant or agent, compiled once and added to the store's
    for the requests you pass them with."""

    @property
    def set_id(self) -> str: ...
    @staticmethod
    def compile(set_id: str, policy_text: str) -> CustomPolicies:
        """
        Compile Cedar policy text. This parses the whole text, so call it at startup
        or when a tenant's text changes, not per request.

        Raises:
            CompileCustomPoliciesError: A subclass in ``custom_policies_errors``
                names the reason.
        """
        ...

    def annotations_map(self, policy_ids: List[str]) -> Dict[str, str]:
        """Like ``Cedarling.annotations_map``, for the policies of this set."""
        ...

    def annotation_values(self, policy_ids: List[str], key: str) -> List[str]:
        """Like ``Cedarling.annotation_values``, for the policies of this set."""
        ...

    def annotations_by_policy(self, policy_ids: List[str]) -> Dict[str, Dict[str, str]]:
        """Like ``Cedarling.annotations_by_policy``, for the policies of this set."""
        ...

    def __repr__(self) -> str: ...

@final
class CedarEntityMapping:
    entity_type: str
    id: str

    def __init__(self, entity_type: str, id: str) -> None: ...

@final
class EntityData:
    cedar_entity_mapping: CedarEntityMapping
    payload: Dict[str, Any]

    def __init__(self, cedar_entity_mapping: CedarEntityMapping, **kwargs) -> None: ...
    @classmethod
    def from_dict(cls, value: Dict[str, Any]) -> "EntityData":
        """
        Create an EntityData instance from a dictionary.

        Args:
            value: Dictionary containing entity data.

        Returns:
            EntityData instance.

        Raises:
            ValueError: If the dictionary cannot be converted to EntityData.
        """
        ...

@final
class AuthorizeResult:
    def is_allowed(self) -> bool: ...
    def response(self) -> AuthorizeResultResponse: ...
    def request_id(self) -> str: ...

@final
class AuthorizeResultResponse:
    decision: Decision
    diagnostics: Diagnostics

@final
class Decision:
    value: str

    def __str__(self) -> str: ...
    def __eq__(self, value: object) -> bool: ...

@final
class Diagnostics:
    reason: set[str]
    errors: List[PolicyEvaluationError]

@final
class PolicyEvaluationError:
    id: str
    error: str

@final
class TokenInput:
    mapping: str
    payload: str

    def __init__(self, mapping: str, payload: str) -> None: ...

@final
class AuthorizeMultiIssuerRequest:
    tokens: List[TokenInput]
    action: str
    resource: EntityData
    context: Dict[str, Any]
    options: Optional[AuthorizeOptions]
    custom_policies: Optional[CustomPolicies]

    def __init__(
        self,
        tokens: List[TokenInput],
        action: str,
        resource: EntityData,
        context: Dict[str, Any] | None = None,
        options: Optional[AuthorizeOptions] = None,
        custom_policies: Optional[CustomPolicies] = None,
    ) -> None: ...

@final
class DropReason:
    """Why a token was dropped; same shape as the core JSON `reason` object."""

    kind: str
    detail: Optional[str]
    message: str
    # `eq` without `hash` in Rust makes instances unhashable at runtime.
    __hash__: ClassVar[None] = ...  # type: ignore[assignment]
    def __repr__(self) -> str: ...

@final
class DroppedToken:
    mapping: str
    index: int
    reason: DropReason
    def __repr__(self) -> str: ...

@final
class MultiIssuerAuthorizeResult:
    def is_allowed(self) -> bool: ...
    def response(self) -> AuthorizeResultResponse: ...
    def request_id(self) -> str: ...
    def dropped_tokens(self) -> List[DroppedToken]: ...

@final
class BatchItem:
    """One `{resource, action, context}` triple in a batch authorize request."""

    resource: EntityData
    action: str
    context: Dict[str, Any] | None

    def __init__(
        self,
        resource: EntityData,
        action: str,
        context: Dict[str, Any] | None = None,
    ) -> None: ...

@final
class BatchAuthorizeUnsignedRequest:
    """One optional principal evaluated against N BatchItems."""

    principal: Optional[EntityData]
    items: List[BatchItem]
    options: Optional[AuthorizeOptions]
    custom_policies: Optional[CustomPolicies]

    def __init__(
        self,
        items: List[BatchItem],
        principal: Optional[EntityData] = None,
        options: Optional[AuthorizeOptions] = None,
        custom_policies: Optional[CustomPolicies] = None,
    ) -> None: ...

@final
class BatchAuthorizeMultiIssuerRequest:
    """One token set evaluated against N BatchItems."""

    tokens: List[TokenInput]
    items: List[BatchItem]
    options: Optional[AuthorizeOptions]
    custom_policies: Optional[CustomPolicies]

    def __init__(
        self,
        tokens: List[TokenInput],
        items: List[BatchItem],
        options: Optional[AuthorizeOptions] = None,
        custom_policies: Optional[CustomPolicies] = None,
    ) -> None: ...

@final
class BatchItemError:
    """Per-item build failure inside a batch response — Cedar was never
    reached for that item. Carries the variant tag, item position, and a
    human-readable diagnostic."""

    category: str
    item_index: int
    message: str

    def __repr__(self) -> str: ...

@final
class BatchItemUnsignedResult:
    """One slot in `BatchAuthorizeUnsignedResponse.results`. Switch on
    `is_ok()` — on True call `unwrap()` for the `AuthorizeResult`; on False
    read `.error` for the `BatchItemError`."""

    error: Optional[BatchItemError]

    def is_ok(self) -> bool: ...
    def unwrap(self) -> AuthorizeResult: ...

@final
class BatchItemMultiIssuerResult:
    """Multi-issuer analog of `BatchItemUnsignedResult`."""

    error: Optional[BatchItemError]

    def is_ok(self) -> bool: ...
    def unwrap(self) -> MultiIssuerAuthorizeResult: ...

@final
class BatchAuthorizeUnsignedResponse:
    """Result of `Cedarling.authorize_batch`."""

    batch_id: str
    results: List[BatchItemUnsignedResult]

@final
class BatchAuthorizeMultiIssuerResponse:
    """Result of `Cedarling.authorize_multi_issuer_batch`."""

    batch_id: str
    results: List[BatchItemMultiIssuerResult]

@final
class DataEntry:
    """
    A data entry in the DataStore with value and metadata.

    Attributes:
        key: The key for this entry.
        data_type: The inferred Cedar type of the value.
        created_at: Timestamp when this entry was created (RFC 3339 format).
        expires_at: Timestamp when this entry expires (RFC 3339 format), or None if no TTL.
        access_count: Number of times this entry has been accessed.
    """

    key: str
    data_type: "CedarType"
    created_at: str
    expires_at: Optional[str]
    access_count: int

    @property
    def value(self) -> Any:
        """
        Get the value stored in this entry.

        Returns:
            The value as a Python object (dict, list, str, int, float, bool, etc.).
        """
        ...

    def __str__(self) -> str: ...
    def __repr__(self) -> str: ...

@final
class DataStoreStats:
    """
    Statistics about the DataStore.

    Attributes:
        entry_count: Number of entries currently stored.
        max_entries: Maximum number of entries allowed (0 = unlimited).
        max_entry_size: Maximum size per entry in bytes (0 = unlimited).
        metrics_enabled: Whether metrics tracking is enabled.
        total_size_bytes: Total size of all entries in bytes (approximate, based on JSON serialization).
        avg_entry_size_bytes: Average size per entry in bytes (0 if no entries).
        capacity_usage_percent: Percentage of capacity used (0.0-100.0, based on entry count).
        memory_alert_threshold: Memory usage threshold percentage (from config).
        memory_alert_triggered: Whether memory usage exceeds the alert threshold.
    """

    entry_count: int
    max_entries: int
    max_entry_size: int
    metrics_enabled: bool
    total_size_bytes: int
    avg_entry_size_bytes: int
    capacity_usage_percent: float
    memory_alert_threshold: float
    memory_alert_triggered: bool

@final
class MetricsSnapshot:
    """
    Destructive read: telemetry metrics snapshot with per-policy stats,
    error counters, and operational counters for the current interval.
    Draining resets the counters, so use a single consumer.

    Attributes:
        policy_stats: Per-policy evaluation counts (`policy_id`, `policy_id.allow`, `policy_id.deny`).
        error_counters: Classified error counters keyed by error metric key.
        operational_stats: Operational counters and gauges (authorization, cache, JWT, data, lock).
        interval: Duration of the snapshot interval with sub-second precision.
    """

    policy_stats: dict[str, int]
    error_counters: dict[str, int]
    operational_stats: dict[str, int]
    interval: timedelta

class CedarType(Enum):
    """
    Represents the type of a Cedar value based on JSON structure.

    This is an enum with the following variants:
        - String: String type
        - Long: Long (integer) type
        - Bool: Boolean type
        - Set: Set (array) type
        - Record: Record (object) type
        - Entity: Entity reference type
        - Ip: IP address extension type (ipaddr)
        - Decimal: Decimal extension type
        - DateTime: DateTime extension type
        - Duration: Duration extension type
    """

    String = "String"
    Long = "Long"
    Bool = "Bool"
    Set = "Set"
    Record = "Record"
    Entity = "Entity"
    Ip = "Ip"
    Decimal = "Decimal"
    DateTime = "DateTime"
    Duration = "Duration"

    def __str__(self) -> str: ...
    def __repr__(self) -> str: ...
    def __eq__(self, other: object) -> bool: ...

class PolicyEffect(Enum):
    """
    Represents the effect of a Cedar policy.

    This is an enum with the following variants:
        - Permit: The policy permits the request.
        - Forbid: The policy forbids the request.
    """

    Permit = "Permit"
    Forbid = "Forbid"

    def __str__(self) -> str: ...
    def __repr__(self) -> str: ...
    def __eq__(self, other: object) -> bool: ...

@final
class PolicyMetadata:
    """
    Metadata about a Cedar policy, including its ID, effect, annotations, and source code.

    Attributes:
        id: The policy ID string.
        effect: The policy effect as a PolicyEffect enum value.
        annotations: Dictionary of policy annotations.
        source: The Cedar policy source code.
    """

    id: str
    effect: PolicyEffect
    annotations: Dict[str, str]
    source: str

    def __str__(self) -> str: ...
    def __repr__(self) -> str: ...
