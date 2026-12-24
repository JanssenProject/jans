from main.base.shared.exceptions import BadRequestException
import pytest
from unittest.mock import Mock
from main.domain.usecases.cedarling_authorize_usecase import (
    CedarlingAuthorizeUseCase,
    CedarlingAuthorizeInputPort,
)
from main.domain.entities.authzen import (
    Decision,
    CedarlingRequest,
    Token,
    Resource,
    EntityMapping,
    CedarlingMultiIssuerRequest,
    Principal,
)
from main.base.shared.constants import EvaluationMode


class TestAuthorizeUseCase:
    @pytest.fixture
    def mock_dependencies(self):
        return {"authzen_service": Mock()}

    @pytest.fixture
    def mock_usecase(self, mock_dependencies):
        return CedarlingAuthorizeUseCase(**mock_dependencies)

    @pytest.fixture
    def mock_input_port(self, mock_json_input):
        return CedarlingAuthorizeInputPort(
            subject=mock_json_input["subject"],
            action=mock_json_input["action"],
            resource=mock_json_input["resource"],
        )

    def test_multi_issuer_authorize_without_resource_mapping(
        self, mock_dependencies, mock_usecase
    ):
        mock_dependencies[
            "authzen_service"
        ].authorize_multi_issuer.return_value = Decision(decision=True, context={})
        input_port = CedarlingAuthorizeInputPort(
            subject={"type_field": "JWT", "id": "1", "properties": {"tokens": []}},
            action={"name": "Read"},
            resource={"type_field": "Issue", "id": "1"},
        )
        response = mock_usecase.execute(input_port, EvaluationMode.MULTI_ISSUER)
        assert response == Decision(decision=True, context={}), (
            "Expected authorization to return True"
        )
        mock_dependencies[
            "authzen_service"
        ].authorize_multi_issuer.assert_called_once_with(
            CedarlingMultiIssuerRequest(
                tokens=[],
                action="Read",
                resource=Resource(
                    cedar_entity_mapping=EntityMapping(entity_type="Issue", id="1"),
                    attributes={},
                ),
                context={},
            )
        )

    def test_multi_issuer_authorize_success(
        self, mock_dependencies, mock_usecase, mock_input_port, mock_json_input
    ):
        mock_dependencies[
            "authzen_service"
        ].authorize_multi_issuer.return_value = Decision(decision=True, context={})
        response = mock_usecase.execute(mock_input_port, EvaluationMode.MULTI_ISSUER)
        assert response == Decision(decision=True, context={}), (
            "Expected authorization to return True"
        )
        mock_dependencies[
            "authzen_service"
        ].authorize_multi_issuer.assert_called_once_with(
            CedarlingMultiIssuerRequest(
                tokens=[Token(**mock_json_input["subject"]["properties"]["tokens"][0])],
                action=mock_json_input["action"]["name"],
                resource=Resource(
                    cedar_entity_mapping=EntityMapping(
                        entity_type="Jans::Application", id="random_id"
                    ),
                    attributes={},
                ),
                context={},
            )
        )

    def test_authorize_reject_tokens(self, mock_usecase):
        input_port = CedarlingAuthorizeInputPort(
            subject={
                "type_field": "User",
                "id": "u1",
                "properties": {"tokens": [{"mapping": "m", "payload": "p"}]},
            },
            action={"name": "Read"},
            resource={"type_field": "Issue", "id": "1"},
        )
        with pytest.raises(BadRequestException) as error:
            mock_usecase.execute(input_port, EvaluationMode.AUTHORIZE)
        assert error.value.message == "Tokens not supported in AUTHORIZE mode", (
            "Error should say Tokens not supported in AUTHORIZE mode"
        )

    def test_authorize_success(self, mock_dependencies, mock_usecase):
        input_port = CedarlingAuthorizeInputPort(
            subject={
                "type_field": "User",
                "id": "u1",
                "properties": {},
            },
            action={"name": "Read"},
            resource={"type_field": "Issue", "id": "1"},
        )
        mock_dependencies["authzen_service"].authorize.return_value = Decision(
            decision=True, context={}
        )
        response = mock_usecase.execute(input_port, EvaluationMode.AUTHORIZE)
        assert response == Decision(decision=True, context={}), (
            "Expected authorization to return True"
        )
        mock_dependencies["authzen_service"].authorize.assert_called_once_with(
            CedarlingRequest(
                principal=Principal(
                    cedar_entity_mapping=EntityMapping(entity_type="User", id="u1"),
                    attributes={},
                ),
                action="Read",
                resource=Resource(
                    cedar_entity_mapping=EntityMapping(entity_type="Issue", id="1"),
                    attributes={},
                ),
                context={},
                trace=None,
            )
        )
