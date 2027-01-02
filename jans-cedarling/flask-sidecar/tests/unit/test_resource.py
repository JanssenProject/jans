from main.base.shared.exceptions import BadRequestException
from main.base.shared.constants import EvaluationMode
import pytest
from unittest.mock import patch
from main.domain.usecases.cedarling_authorize_usecase import (
    CedarlingAuthorizeUseCase,
    CedarlingAuthorizeInputPort,
)
from main.domain.entities.authzen import Decision
from main.v1.resource import REQUEST_ID_HEADER


class TestResource:
    @pytest.fixture
    def mock_execute(self):
        with patch.object(CedarlingAuthorizeUseCase, "execute") as mock:
            yield mock

    def makeSUT(self, client, mock_execute):
        return {"client": client, "mock_execute": mock_execute}

    def make_request(
        self,
        sut,
        endpoint,
        method,
        headers=None,
        data=None,
        json=None,
        content_type=None,
    ):
        return sut["client"].open(
            endpoint,
            method=method,
            headers=headers,
            data=data,
            json=json,
            content_type=content_type,
        )

    def test_wellknown_configuration(self, client):
        response = client.get("/.well-known/authzen-configuration")
        assert response.status_code == 200, "Response should have 200 status code"
        assert response.json == {
            "access_evaluation_endpoint": "http://localhost/access/v1/evaluation",
            "policy_decision_point": "http://localhost",
        }

    def test_invalid_payload_400(self, client, mock_execute):
        sut = self.makeSUT(client, mock_execute)
        response = self.make_request(sut, "/access/v1/evaluation", "POST", json={})
        assert response.status_code == 400, "Invalid payload should return 400"

    def test_not_object_400(self, client, mock_json_input):
        mock_json_input["resource"]["properties"]["cedar_entity_mapping"] = "{"
        response = client.post("/access/v1/evaluation", json=mock_json_input)
        assert response.status_code == 400, "Non-JSON input should return 400"
        assert response.json["errors"]["json"]["resource"]["properties"][
            "cedar_entity_mapping"
        ] == {"_schema": ["Invalid input type."]}, (
            "Response should say `Invalid input type`"
        )

    def test_extra_key_400(self, client, mock_json_input):
        mock_json_input["resource"]["properties"]["cedar_entity_mapping"]["extra"] = 1
        response = client.post("/access/v1/evaluation", json=mock_json_input)
        assert response.status_code == 400, "Extra key in input should return 400"
        assert response.json["errors"]["json"]["resource"]["properties"][
            "cedar_entity_mapping"
        ] == {"extra": ["Unknown field."]}, "Response should say `Unknown field`"

    def test_non_strings_400(self, client, mock_json_input):
        mock_json_input["resource"]["properties"]["cedar_entity_mapping"] = {
            "entity_type": 5,
            "id": None,
        }
        response = client.post("/access/v1/evaluation", json=mock_json_input)
        assert response.status_code == 400, "Input type mismatch should return 400"
        assert response.json["errors"]["json"]["resource"]["properties"][
            "cedar_entity_mapping"
        ] == {
            "entity_type": ["Not a valid string."],
            "id": ["Field may not be null."],
        }, "Response should say `Not a valid string.`"

    def test_no_payload_400(self, client, mock_json_input):
        del mock_json_input["subject"]["properties"]["tokens"][0]["payload"]
        response = client.post("/access/v1/evaluation", json=mock_json_input)
        assert response.status_code == 400, "Missing payload should return 400"
        assert response.json["errors"]["json"]["subject"]["properties"]["tokens"][
            "0"
        ] == {"payload": ["Missing data for required field."]}, (
            "Response should say `Missing data for required field`"
        )

    def test_long_payload_400(self, client, mock_json_input):
        mock_json_input["subject"]["properties"]["tokens"] = [
            {"mapping": "M", "payload": "P"} for _ in range(51)
        ]
        response = client.post("/access/v1/evaluation", json=mock_json_input)
        assert response.status_code == 400, ">50 tokens should return 400"
        assert response.json["errors"]["json"]["subject"]["properties"]["tokens"] == [
            "Longer than maximum length 50."
        ], "Response should say `Longer than maximum length 50`"

    def test_bad_request(self, client, mock_execute, mock_json_input):
        mock_execute.side_effect = BadRequestException(message="Bad request received")
        sut = self.makeSUT(client, mock_execute)
        response = self.make_request(
            sut, "/access/v1/evaluation", "POST", json=mock_json_input
        )
        assert response.status_code == 400

    def test_successful_request(self, client, mock_execute, mock_json_input):
        mock_execute.return_value = {"context": {}, "decision": True}
        sut = self.makeSUT(client, mock_execute)
        response = self.make_request(
            sut, "/access/v1/evaluation", "POST", json=mock_json_input
        )
        assert response.json == {"context": {}, "decision": True}
        assert response.status_code == 200
        mock_execute.assert_called_once_with(
            CedarlingAuthorizeInputPort(
                subject={
                    "type_field": "JWT",
                    "id": "random_id",
                    "properties": {
                        "tokens": [
                            {
                                "mapping": "Jans::Access_token",
                                "payload": "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiIxMjM0NTY3ODkwIiwibmFtZSI6IkpvaG4gRG9lIiwiYWRtaW4iOnRydWUsImlhdCI6MTUxNjIzOTAyMn0.KMUFsIDTnFmyG3nMiGM6H9FNFUROf3wh7SmqJp-QV30",
                            }
                        ]
                    },
                },
                action={"name": 'Jans::Action::"GET"'},
                resource={
                    "type_field": "property",
                    "id": "random_id",
                    "properties": {
                        "cedar_entity_mapping": {
                            "entity_type": "Jans::Application",
                            "id": "random_id",
                        }
                    },
                },
                context=None,
                trace_headers=None,
            ),
            EvaluationMode.MULTI_ISSUER,
        )

    def test_evaluation_passes_trace_headers(self, client, mock_execute):
        mock_execute.return_value = Decision(True, {})

        response = client.post(
            "/access/v1/evaluation",
            json={
                "subject": {"type": "JWT", "id": "1", "properties": {"tokens": []}},
                "action": {"name": "Read"},
                "resource": {
                    "type": "Issue",
                    "id": "1",
                    "properties": {
                        "cedar_entity_mapping": {
                            "entity_type": "Jans::Issue",
                            "id": "1",
                        }
                    },
                },
                "context": {},
            },
            headers={
                "Audit-Trace-ID": "exec-1",
                "Audit-Execution-Authority": "spiffe://example.org/agent",
            },
        )

        assert response.status_code == 200
        input_port = mock_execute.call_args.args[0]
        assert isinstance(input_port, CedarlingAuthorizeInputPort)
        assert input_port.trace_headers["Audit-Trace-ID"] == "exec-1"
        assert (
            input_port.trace_headers["Audit-Execution-Authority"]
            == "spiffe://example.org/agent"
        )

    def test_request_id_is_returned(self, client, mock_execute, mock_json_input):
        mock_execute.return_value = Decision(True, {})
        response = client.post(
            "/access/v1/evaluation",
            json=mock_json_input,
            headers={REQUEST_ID_HEADER: "bfe9eb29"},
        )
        assert response.status_code == 200, "Valid request should return 200"
        assert response.headers.getlist(REQUEST_ID_HEADER) == ["bfe9eb29"], (
            "Response should carry the request ID once"
        )

    def test_request_id_is_returned_with_an_error(self, client):
        response = client.post(
            "/access/v1/evaluation", json={}, headers={REQUEST_ID_HEADER: "bfe9eb29"}
        )
        assert response.status_code >= 400, "Invalid payload should return an error"
        assert response.headers.getlist(REQUEST_ID_HEADER) == ["bfe9eb29"], (
            "Response should carry the request ID once"
        )

    def test_no_request_id_without_one_in_the_request(
        self, client, mock_execute, mock_json_input
    ):
        mock_execute.return_value = Decision(True, {})
        response = client.post("/access/v1/evaluation", json=mock_json_input)
        assert response.status_code == 200, "Valid request should return 200"
        assert REQUEST_ID_HEADER not in response.headers, (
            "Response should not have a request ID of its own"
        )

    @pytest.mark.parametrize(
        "path, status",
        [("/access/v1/evaluation", 405), ("/access/v1/unknown", 404)],
    )
    def test_request_id_is_returned_with_a_routing_error(self, client, path, status):
        response = client.get(path, headers={REQUEST_ID_HEADER: "bfe9eb29"})
        assert response.status_code == status, f"Response status should be {status}"
        assert response.headers.getlist(REQUEST_ID_HEADER) == ["bfe9eb29"], (
            "Response should carry the request ID once"
        )
