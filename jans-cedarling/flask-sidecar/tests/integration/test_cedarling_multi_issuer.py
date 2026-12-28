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

import os
import pytest
import json
from main.domain.entities.authzen import (
    CedarlingMultiIssuerRequest,
    Resource,
    EntityMapping,
    Token,
    CedarlingRequest,
    Principal,
)


class TestCedarlingMultiIssuer:
    @pytest.fixture(scope="module")
    def cedarling_app(self, cedarling_app_factory):
        return cedarling_app_factory("policy-store-multi-issuer", "MULTI_ISSUER")

    @pytest.fixture(scope="module")
    def cedarling_instance(self, cedarling_app):
        return cedarling_app.extensions["cedarling_client"]

    def test_initialized(self, cedarling_instance):
        assert cedarling_instance is not None
        assert cedarling_instance.get_cedarling_instance() is not None

    def test_generate_resource(self, cedarling_instance):
        resource = Resource(
            cedar_entity_mapping=EntityMapping(entity_type="test", id="test"),
            attributes={"a": "b"},
        )
        resource_entity = cedarling_instance.generate_resource(resource)
        assert resource_entity is not None

    def test_authorization(self, cedarling_instance, monkeypatch):
        # The sidecar reads the Cedar response only in debug mode. Enable it so that
        # an incompatible cedarling-python upgrade fails here, not in production.
        monkeypatch.setattr(cedarling_instance, "debug_response", True)
        resource = Resource(
            cedar_entity_mapping=EntityMapping(
                entity_type="Jans::Issue", id="random_id"
            ),
            attributes={
                "org_id": "some_long_id",
                "country": "US",
            },
        )
        tokens = [
            Token(
                mapping="Jans::Access_Token",
                payload="eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiJib0c4ZGZjNU1LVG4zN283Z3NkQ2V5cUw4THBXUXRnb080MW0xS1p3ZHEwIiwiY29kZSI6ImJmMTkzNGY2LTM5MDUtNDIwYS04Mjk5LTZiMmUzZmZkZGQ2ZSIsImlzcyI6Imh0dHBzOi8vdGVzdC5qYW5zLm9yZyIsInRva2VuX3R5cGUiOiJCZWFyZXIiLCJjbGllbnRfaWQiOiI1YjQ0ODdjNC04ZGIxLTQwOWQtYTY1My1mOTA3YjgwOTQwMzkiLCJhdWQiOiI1YjQ0ODdjNC04ZGIxLTQwOWQtYTY1My1mOTA3YjgwOTQwMzkiLCJhY3IiOiJiYXNpYyIsIng1dCNTMjU2IjoiIiwic2NvcGUiOlsib3BlbmlkIiwicHJvZmlsZSJdLCJvcmdfaWQiOiJzb21lX2xvbmdfaWQiLCJhdXRoX3RpbWUiOjE3MjQ4MzA3NDYsImV4cCI6NDA3MDkwODgwMCwiaWF0IjoxNzI0ODMyMjU5LCJqdGkiOiJseFRtQ1ZSRlR4T2pKZ3ZFRXBvek1RIiwibmFtZSI6IkRlZmF1bHQgQWRtaW4gVXNlciIsInN0YXR1cyI6eyJzdGF0dXNfbGlzdCI6eyJpZHgiOjIwMSwidXJpIjoiaHR0cHM6Ly90ZXN0LmphbnMub3JnL2phbnMtYXV0aC9yZXN0djEvc3RhdHVzX2xpc3QifX19.7n4vE60lisFLnEFhVwYMOPh5loyLLtPc07sCvaFI-Ik",  # noqa: S105  # gitleaks:allow
            ),
            Token(
                mapping="Jans::Id_Token",
                payload="eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJhY3IiOiJiYXNpYyIsImFtciI6IjEwIiwiYXVkIjpbIjViNDQ4N2M0LThkYjEtNDA5ZC1hNjUzLWY5MDdiODA5NDAzOSJdLCJleHAiOjQwNzA5MDg4MDAsImlhdCI6MTcyNDgzMjI1OSwic3ViIjoiYm9HOGRmYzVNS1RuMzdvN2dzZENleXFMOExwV1F0Z29PNDFtMUtad2RxMCIsImlzcyI6Imh0dHBzOi8vdGVzdC5qYW5zLm9yZyIsImp0aSI6InNrM1Q0ME5ZU1l1azVzYUhaTnBrWnciLCJub25jZSI6ImMzODcyYWY5LWEwZjUtNGMzZi1hMWFmLWY5ZDBlODg0NmU4MSIsInNpZCI6IjZhN2ZlNTBhLWQ4MTAtNDU0ZC1iZTVkLTU0OWQyOTU5NWEwOSIsImphbnNPcGVuSURDb25uZWN0VmVyc2lvbiI6Im9wZW5pZGNvbm5lY3QtMS4wIiwiY19oYXNoIjoicEdvSzZZX1JLY1dIa1VlY005dXc2USIsImF1dGhfdGltZSI6MTcyNDgzMDc0NiwiZ3JhbnQiOiJhdXRob3JpemF0aW9uX2NvZGUiLCJzdGF0dXMiOnsic3RhdHVzX2xpc3QiOnsiaWR4IjoyMDIsInVyaSI6Imh0dHBzOi8vdGVzdC5qYW5zLm9yZy9qYW5zLWF1dGgvcmVzdHYxL3N0YXR1c19saXN0In19LCJyb2xlIjoiQWRtaW4ifQ.RgCuWFUUjPVXmbW3ExQavJZH8Lw4q3kGhMFBRR0hSjA",  # noqa: S105  # gitleaks:allow
            ),
            Token(
                mapping="Jans::Userinfo_Token",
                payload="eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJjb3VudHJ5IjoiVVMiLCJlbWFpbCI6InVzZXJAZXhhbXBsZS5jb20iLCJ1c2VybmFtZSI6IlVzZXJOYW1lRXhhbXBsZSIsInN1YiI6ImJvRzhkZmM1TUtUbjM3bzdnc2RDZXlxTDhMcFdRdGdvTzQxbTFLWndkcTAiLCJpc3MiOiJodHRwczovL3Rlc3QuamFucy5vcmciLCJnaXZlbl9uYW1lIjoiQWRtaW4iLCJtaWRkbGVfbmFtZSI6IkFkbWluIiwiaW51bSI6IjhkMWNkZTZhLTE0NDctNDc2Ni1iM2M4LTE2NjYzZTEzYjQ1OCIsImF1ZCI6IjViNDQ4N2M0LThkYjEtNDA5ZC1hNjUzLWY5MDdiODA5NDAzOSIsInVwZGF0ZWRfYXQiOjE3MjQ3Nzg1OTEsIm5hbWUiOiJEZWZhdWx0IEFkbWluIFVzZXIiLCJuaWNrbmFtZSI6IkFkbWluIiwiZmFtaWx5X25hbWUiOiJVc2VyIiwianRpIjoiZmFpWXZhWUlUMGNEQVQ3Rm93MHBRdyIsImphbnNBZG1pblVJUm9sZSI6WyJhcGktYWRtaW4iXSwiZXhwIjo0MDcwOTA4ODAwfQ.t6p8fYAe1NkUt9mn9n9MYJlNCni8JYfhk-82hb_C1O4",  # noqa: S105  # gitleaks:allow
            ),
        ]
        request = CedarlingMultiIssuerRequest(
            tokens=tokens,
            action='Jans::Action::"Update"',
            resource=resource,
            context={},
        )
        result = cedarling_instance.authorize_multi_issuer(request)
        assert result.decision is True
        assert "request_id" in result.context
        assert "policy_store_id" in result.context
        assert result.context["reason_admin"]["authorize_reason"], (
            "Debug response should list the policies that allowed the request"
        )

    # def test_unsigned_authorize_allowed(self, unsigned_cedarling_instance):
    #    request = CedarlingRequest(
    #        principal=Principal(
    #            cedar_entity_mapping=EntityMapping(
    #                entity_type="Jans::TestPrincipal1", id="p1"
    #            ),
    #            attributes={"is_ok": True},
    #        ),
    #        action='Jans::Action::"UpdateForTestPrincipals"',
    #        resource=Resource(
    #            cedar_entity_mapping=EntityMapping(entity_type="Jans::Issue", id="i1"),
    #            attributes={"country": "US", "org_id": "some_long_id"},
    #        ),
    #        context={},
    #    )
    #    assert unsigned_cedarling_instance.authorize(request).decision is True
