from dataclasses import dataclass, field
import typing as _t


@dataclass
class Token:
    mapping: str
    payload: str


Context = _t.Dict[str, _t.Any]


@dataclass
class EntityMapping:
    entity_type: str
    id: str


@dataclass
class Principal:
    cedar_entity_mapping: EntityMapping
    attributes: _t.Dict[str, _t.Any] = field(default_factory=dict)


@dataclass
class Resource:
    cedar_entity_mapping: EntityMapping
    attributes: _t.Dict[str, _t.Any] = field(default_factory=dict)


def resource_from_data(data: _t.Dict[str, _t.Any]) -> Resource:
    mapping = EntityMapping(**data["cedar_entity_mapping"])
    attrs = {k: v for k, v in data.items() if k != "cedar_entity_mapping"}
    return Resource(mapping, attrs)


def principal_from_data(data: _t.Dict[str, _t.Any]) -> Principal:
    if "tokens" in data:
        raise ValueError("Tokens are not supported in AUTHORIZE mode")
    mapping = EntityMapping(**data["cedar_entity_mapping"])
    attrs = {k: v for k, v in data.items() if k != "cedar_entity_mapping"}
    return Principal(mapping, attrs)


@dataclass
class TraceCorrelation:
    trace_execution_id: str
    execution_authority: str
    workload_id: str | None = None
    workload_instance_id: str | None = None


@dataclass
class CedarlingMultiIssuerRequest:
    tokens: _t.List[Token]
    action: str
    resource: Resource
    context: Context
    trace: TraceCorrelation | None = None


@dataclass
class CedarlingRequest:
    principal: Principal
    action: str
    resource: Resource
    context: Context
    trace: TraceCorrelation | None = None


@dataclass
class Decision:
    decision: bool
    context: Context
