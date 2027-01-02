"""
Copyright (c) 2025, Gluu, Inc.

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
"""

from main.base.shared.exceptions import BadRequestException, UnprocessableEntityError

from main.extensions import BlueprintApi
from main.v1.schema import EvaluationRequestSchema, DecisionSchema, WellKnownSchema
from flask.views import MethodView
from flask import request, current_app
from main.infrastructure.services.cedarling_authzen_service import (
    CedarlingAuthzenService,
)
from main.domain.usecases.cedarling_authorize_usecase import (
    TRACE_HEADERS,
    CedarlingAuthorizeUseCase,
    CedarlingAuthorizeInputPort,
)
from flask_smorest import abort

cedarling_service = CedarlingAuthzenService()
usecase = CedarlingAuthorizeUseCase(cedarling_service)

REQUEST_ID_HEADER = "X-Request-ID"

blp = BlueprintApi("Evaluate", __name__, description="AuthZen evaluation endpoint")


@blp.after_app_request
def return_request_id(response):
    """Return the request identifier of the caller, on error responses as well."""
    request_id = request.headers.get(REQUEST_ID_HEADER)
    if request_id is not None:
        response.headers[REQUEST_ID_HEADER] = request_id
    return response


@blp.route("/access/v1/evaluation")
class Evaluation(MethodView):
    @blp.arguments(EvaluationRequestSchema, location="json", error_status_code=400)
    @blp.response(200, DecisionSchema)
    def post(self, payload):
        """
        Evaluates whether a subject is authorized to perform a specific action on a resource.
        """
        trace_header_count = 0
        trace_headers = {}
        for name in TRACE_HEADERS:
            header = request.headers.get(name, None)
            if header is not None:
                trace_header_count += 1
                trace_headers[name] = header
        try:
            response = usecase.execute(
                CedarlingAuthorizeInputPort(
                    payload["subject"],
                    payload["action"],
                    payload["resource"],
                    payload["context"],
                    trace_headers if trace_header_count > 0 else None,
                ),
                current_app.config["SIDECAR_EVALUATION_MODE"],
            )
            return response
        except (BadRequestException, UnprocessableEntityError) as error:
            abort(error.code, message=error.message)


@blp.route("/.well-known/authzen-configuration")
class WellKnown(MethodView):
    @blp.response(200, WellKnownSchema)
    def get(self):
        """
        Returns authzen configuration endpoint
        """
        response = {
            "access_evaluation_endpoint": f"{request.host_url}access/v1/evaluation",
            "policy_decision_point": request.host_url.rstrip("/"),
        }
        return response
