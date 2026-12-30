import typing as _t


class ErrorException(Exception):
    """Base error exception class.

    Attributes:
        code(int): error code
        message(str): error description
        errors(list): error list
    """

    code: int = 500

    def __init__(
        self,
        message: str | list[str],
        errors: tuple = (),
        action: _t.Optional[str] = None,
    ):
        self.message = message
        self.action = action
        self.errors = errors
        super().__init__(self.message)


class InternalErrorException(ErrorException):
    code = 500


class BadGatewayError(InternalErrorException):
    code = 502


class GatewayTimeoutException(ErrorException):
    code = 504


class NotFoundError(ErrorException):
    code = 404


class HttpConflictException(ErrorException):
    code = 409


class ForbiddenError(ErrorException):
    code = 403


class UnprocessableEntityError(ErrorException):
    code = 422


class UnauthorizedError(ErrorException):
    code = 401


class ServiceUnavailableError(ErrorException):
    code = 503


class BadRequestException(ErrorException):
    code = 400
