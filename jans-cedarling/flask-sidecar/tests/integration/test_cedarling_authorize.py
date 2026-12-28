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
    Resource,
    EntityMapping,
    Token,
    CedarlingRequest,
    Principal,
)


class TestCedarlingAuthorize:
    @pytest.fixture(scope="module")
    def cedarling_app(self, cedarling_app_factory):
        return cedarling_app_factory("policy-store-unsigned", "AUTHORIZE")

    @pytest.fixture(scope="module")
    def cedarling_instance(self, cedarling_app):
        return cedarling_app.extensions["cedarling_client"]

    def test_initialized(self, cedarling_instance):
        assert cedarling_instance is not None
        assert cedarling_instance.get_cedarling_instance() is not None

    def test_unsigned_authorize_allowed(self, cedarling_instance, monkeypatch):
        # The sidecar reads the Cedar response only in debug mode. Enable it so that
        # an incompatible cedarling-python upgrade fails here, not in production.
        monkeypatch.setattr(cedarling_instance, "debug_response", True)
        request = CedarlingRequest(
            principal=Principal(
                cedar_entity_mapping=EntityMapping(
                    entity_type="Jans::TestPrincipal1", id="p1"
                ),
                attributes={"is_ok": True},
            ),
            action='Jans::Action::"UpdateForTestPrincipals"',
            resource=Resource(
                cedar_entity_mapping=EntityMapping(entity_type="Jans::Issue", id="i1"),
                attributes={"country": "US", "org_id": "some_long_id"},
            ),
            context={},
        )
        result = cedarling_instance.authorize(request)
        assert result.decision is True
        assert result.context["reason_admin"]["authorize_reason"], (
            "Debug response should list the policies that allowed the request"
        )
