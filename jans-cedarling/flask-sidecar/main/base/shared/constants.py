from enum import Enum


class EvaluationMode(str, Enum):
    MULTI_ISSUER = "MULTI_ISSUER"
    AUTHORIZE = "AUTHORIZE"
