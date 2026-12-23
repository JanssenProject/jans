from main.base.cedarling.cedarling import CedarlingInstance
from main.domain.entities.authzen import (
    CedarlingRequest,
    Decision,
    CedarlingMultiIssuerRequest,
)
from main.domain.services.authzen_service import AuthzenService
from flask import current_app


class CedarlingAuthzenService(AuthzenService):
    def __init__(self, extension=None):
        self.extension = extension

    def _client(self) -> CedarlingInstance:
        return current_app.extensions["cedarling_client"]

    def authorize_multi_issuer(self, request: CedarlingMultiIssuerRequest) -> Decision:
        """
        Performs multi-issuer authorization on request
        """
        return self._client().authorize_multi_issuer(request)

    def authorize(self, request: CedarlingRequest) -> Decision:
        """
        Performs authorization on request
        """
        return self._client().authorize(request)
