from abc import ABC, abstractmethod
from main.domain.entities.authzen import (
    CedarlingRequest,
    Decision,
    CedarlingMultiIssuerRequest,
)


class AuthzenService(ABC):
    @abstractmethod
    def authorize_multi_issuer(self, request: CedarlingMultiIssuerRequest) -> Decision:
        """
        Performs multi-issuer authorization on request
        """

    @abstractmethod
    def authorize(self, request: CedarlingRequest) -> Decision:
        """
        Performs "unsigned" authorization on request
        """
