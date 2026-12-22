from dataclasses import dataclass
from main.domain.entities.authzen import (
    CedarlingRequest,
    Token,
    Decision,
    TraceCorrelation,
    resource_from_data,
    principal_from_data,
    CedarlingMultiIssuerRequest,
)
from main.domain.services.authzen_service import AuthzenService
from flask_smorest import abort
import typing as _t
from main.base.shared.constants import EvaluationMode
from main.base.shared.exceptions import BadRequestException


TRACE_EXECUTION_ID_HEADER = "Audit-Trace-ID"
EXECUTION_AUTHORITY_HEADER = "Audit-Execution-Authority"
WORKLOAD_ID_HEADER = "Audit-Workload-ID"
WORKLOAD_INSTANCE_ID_HEADER = "Audit-Workload-Instance-ID"
TRACE_HEADERS = (
    TRACE_EXECUTION_ID_HEADER,
    EXECUTION_AUTHORITY_HEADER,
    WORKLOAD_ID_HEADER,
    WORKLOAD_INSTANCE_ID_HEADER,
)
MAX_TRACE_VALUE_LENGTH = 255


@dataclass
class CedarlingAuthorizeInputPort:
    subject: _t.Dict[str, _t.Any]
    action: _t.Dict[str, _t.Any]
    resource: _t.Dict[str, _t.Any]
    context: _t.Dict[str, _t.Any] | None = None
    trace_headers: _t.Dict[str, str] | None = None


def trace_correlation_from_headers(
    headers: _t.Mapping[str, str] | None,
) -> TraceCorrelation | None:
    values = {}
    for name in TRACE_HEADERS:
        value = (headers or {}).get(name)
        value = value.strip() if value else ""
        if len(value) > MAX_TRACE_VALUE_LENGTH:
            raise BadRequestException(
                message=f"{name} exceeds {MAX_TRACE_VALUE_LENGTH} characters"
            )
        values[name] = value or None

    execution_id = values[TRACE_EXECUTION_ID_HEADER]
    authority = values[EXECUTION_AUTHORITY_HEADER]
    if execution_id is None and authority is None:
        return None
    if execution_id is None or authority is None:
        raise BadRequestException(
            message=f"{TRACE_EXECUTION_ID_HEADER} and {EXECUTION_AUTHORITY_HEADER} must be sent together"
        )
    return TraceCorrelation(
        trace_execution_id=execution_id,
        execution_authority=authority,
        workload_id=values[WORKLOAD_ID_HEADER],
        workload_instance_id=values[WORKLOAD_INSTANCE_ID_HEADER],
    )


class CedarlingAuthorizeUseCase:
    def __init__(self, authzen_service: AuthzenService):
        self.authzen_service = authzen_service

    def execute(
        self, input_port: CedarlingAuthorizeInputPort, mode: EvaluationMode
    ) -> Decision:
        if mode == EvaluationMode.MULTI_ISSUER:
            tokens = (input_port.subject.get("properties") or {}).get("tokens")
            if tokens is None:
                tokens = []

            props = input_port.resource.get("properties") or {}
            mapping = props.get("cedar_entity_mapping")
            if mapping is None:
                mapping = {
                    "entity_type": input_port.resource["type_field"],
                    "id": input_port.resource["id"],
                }
            resource = resource_from_data({**props, "cedar_entity_mapping": mapping})
            action = input_port.action["name"]
            context = input_port.context if input_port.context else {}
            token_list = [Token(**i) for i in tokens]
            cedarling_request = CedarlingMultiIssuerRequest(
                token_list,
                action,
                resource,
                context,
                trace_correlation_from_headers(input_port.trace_headers),
            )
            result = self.authzen_service.authorize_multi_issuer(cedarling_request)
            return result
        else:
            try:
                props = input_port.subject.get("properties") or {}
                mapping = props.get("cedar_entity_mapping")
                if mapping is None:
                    mapping = {
                        "entity_type": input_port.subject["type_field"],
                        "id": input_port.subject["id"],
                    }
                principal = principal_from_data(
                    {**props, "cedar_entity_mapping": mapping}
                )
            except ValueError:
                raise BadRequestException(
                    message="Tokens not supported in AUTHORIZE mode"
                )
            props = input_port.resource.get("properties") or {}
            mapping = props.get("cedar_entity_mapping")
            if mapping is None:
                mapping = {
                    "entity_type": input_port.resource["type_field"],
                    "id": input_port.resource["id"],
                }
            resource = resource_from_data({**props, "cedar_entity_mapping": mapping})
            action = input_port.action["name"]
            context = input_port.context if input_port.context else {}
            cedarling_request = CedarlingRequest(
                principal,
                action,
                resource,
                context,
                trace_correlation_from_headers(input_port.trace_headers),
            )
            result = self.authzen_service.authorize(cedarling_request)
            return result
