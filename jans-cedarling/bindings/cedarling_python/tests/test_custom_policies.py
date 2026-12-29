# This software is available under the Apache-2.0 license.
# See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
#
# Copyright (c) 2026, Gluu, Inc.

"""`CustomPolicies` are compiled once and decide together with the store's policies."""

from os.path import join
from pathlib import Path

import pytest

from cedarling_python import (
    AuthorizeMultiIssuerRequest,
    BatchAuthorizeMultiIssuerRequest,
    BatchAuthorizeUnsignedRequest,
    BatchItem,
    Cedarling,
    CustomPolicies,
    EntityData,
    RequestUnsigned,
    TokenInput,
    custom_policies_errors as errors,
)
from config import TEST_FILES_PATH, load_bootstrap_config
from test_authorize_multi_issuer import ACCESS_TOKEN
from test_authorize_multi_issuer_batch import _multi_issuer_config

UNSIGNED_POLICY_STORE = join(TEST_FILES_PATH, "policy-store_no_trusted_issuers.yaml")
UPDATE = 'Jans::Action::"UpdateForTestPrincipals"'

PERMIT = '@id("allow") @tier("gold") permit(principal, action, resource);'
FORBID = '@id("deny") forbid(principal, action, resource);'


def _entity(entity_type: str, **attributes) -> EntityData:
    mapping = {"entity_type": entity_type, "id": "1"}
    return EntityData.from_dict({"cedar_entity_mapping": mapping, **attributes})


RESOURCE = _entity("Jans::Issue", org_id="some_long_id", country="US")


def _unsigned(is_ok: bool, custom_policies=None) -> RequestUnsigned:
    """The store permits this action only when `is_ok`."""
    return RequestUnsigned(
        principal=_entity("Jans::TestPrincipal1", is_ok=is_ok),
        action=UPDATE,
        context={},
        resource=RESOURCE,
        custom_policies=custom_policies,
    )


def _tokens():
    return [TokenInput(mapping="Jans::Access_Token", payload=ACCESS_TOKEN)]


def _items(action: str):
    return [BatchItem(resource=RESOURCE, action=action, context={}) for _ in range(2)]


def test_one_handle_decides_several_requests_and_a_batch():
    instance = Cedarling(load_bootstrap_config(UNSIGNED_POLICY_STORE))
    permit = CustomPolicies.compile("tenant-1", PERMIT)

    assert not instance.authorize(_unsigned(False)).is_allowed(), "the store alone denies"
    for _ in range(2):
        result = instance.authorize(_unsigned(False, permit))
        assert result.is_allowed(), "the custom permit should allow each request"
        assert set(result.response.diagnostics.reason) == {"tenant-1/allow"}, (
            "the custom policy should be the reason"
        )

    batch = BatchAuthorizeUnsignedRequest(
        principal=_entity("Jans::TestPrincipal1", is_ok=False),
        items=_items(UPDATE),
        custom_policies=permit,
    )
    decisions = [r.unwrap().is_allowed() for r in instance.authorize_batch(batch).results]
    assert decisions == [True, True], "the custom permit should allow every batch item"


def test_store_forbid_wins_over_a_custom_permit(tmp_path):
    permit = '''permit(
                principal,
                action in [Jans::Action::"OpenPublicIssue"]'''
    store = Path(UNSIGNED_POLICY_STORE).read_text()
    assert permit in store, "the store should have the permit to turn into a forbid"
    path = tmp_path / "store.yaml"
    path.write_text(store.replace(permit, permit.replace("permit", "forbid")))
    instance = Cedarling(load_bootstrap_config(str(path)))

    request = RequestUnsigned(
        action='Jans::Action::"OpenPublicIssue"',
        context={},
        resource=RESOURCE,
        custom_policies=CustomPolicies.compile("tenant-1", PERMIT),
    )
    assert not instance.authorize(request).is_allowed(), "the store's forbid should win"


def test_custom_forbid_denies_on_every_authorize_method():
    forbid = CustomPolicies.compile("tenant-1", FORBID)
    unsigned = Cedarling(load_bootstrap_config(UNSIGNED_POLICY_STORE))
    multi_issuer = Cedarling(load_bootstrap_config(config_cb=_multi_issuer_config()))
    update = 'Jans::Action::"Update"'

    def decisions(custom_policies):
        batch = BatchAuthorizeUnsignedRequest(
            principal=_entity("Jans::TestPrincipal1", is_ok=True), items=_items(UPDATE)
        )
        multi = AuthorizeMultiIssuerRequest(
            tokens=_tokens(), resource=RESOURCE, action=update
        )
        multi_batch = BatchAuthorizeMultiIssuerRequest(_tokens(), _items(update))
        for request in (batch, multi, multi_batch):
            request.custom_policies = custom_policies
        return [
            unsigned.authorize(_unsigned(True, custom_policies)).is_allowed(),
            *(r.unwrap().is_allowed() for r in unsigned.authorize_batch(batch).results),
            multi_issuer.authorize_multi_issuer(multi).is_allowed(),
            *(
                r.unwrap().is_allowed()
                for r in multi_issuer.authorize_multi_issuer_batch(multi_batch).results
            ),
        ]

    assert decisions(None) == [True] * 6, "the store alone allows"
    assert decisions(forbid) == [False] * 6, "the custom forbid should deny everywhere"


def test_annotations_resolve_on_the_handle():
    policies = CustomPolicies.compile("tenant-1", PERMIT)
    ids = ["tenant-1/allow", "5"]

    assert policies.set_id == "tenant-1", "set_id should be readable"
    assert policies.annotations_map(ids) == {"id": "allow", "tier": "gold"}, (
        "the map should hold the custom policy's annotations"
    )
    assert policies.annotation_values(ids, "tier") == ["gold"], "one policy has a tier"
    assert policies.annotations_by_policy(ids) == {
        "tenant-1/allow": {"id": "allow", "tier": "gold"}
    }, "ids of the store should be skipped"


@pytest.mark.parametrize(
    "set_id, text, error, attributes, message",
    [
        ("bad id", PERMIT, errors.InvalidSetId, {"set_id": "bad id"}, "bad id"),
        ("t", "permit(;", errors.ParseError, {}, "unexpected token"),
        ("t", "// nothing", errors.NoPolicies, {}, "no custom policies"),
        (
            "t",
            '@id("x") permit(principal == ?principal, action, resource);',
            errors.TemplateNotSupported,
            {"id": "x"},
            "template",
        ),
        (
            "t",
            '@id("a b") permit(principal, action, resource);',
            errors.InvalidPolicyId,
            {"id": "a b"},
            "a b",
        ),
        ("t", PERMIT + PERMIT, errors.DuplicatePolicyId, {"id": "allow"}, "more than once"),
    ],
)
def test_each_compile_error_has_its_own_class(set_id, text, error, attributes, message):
    with pytest.raises(errors.CompileCustomPoliciesError, match=message) as caught:
        CustomPolicies.compile(set_id, text)

    assert caught.type is error, "the class should name the reason"
    assert vars(caught.value) == attributes, "the error should keep the rejected id"
