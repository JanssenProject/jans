# This software is available under the Apache-2.0 license.
# See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
#
# Copyright (c) 2026, Gluu, Inc.

class CompileCustomPoliciesError(Exception): ...

class InvalidSetId(CompileCustomPoliciesError):
    set_id: str

class ParseError(CompileCustomPoliciesError): ...
class NoPolicies(CompileCustomPoliciesError): ...

class TemplateNotSupported(CompileCustomPoliciesError):
    id: str

class InvalidPolicyId(CompileCustomPoliciesError):
    id: str

class DuplicatePolicyId(CompileCustomPoliciesError):
    id: str
