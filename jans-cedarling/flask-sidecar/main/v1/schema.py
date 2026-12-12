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

import marshmallow as ma
from marshmallow import EXCLUDE, INCLUDE
from marshmallow import validate


class BaseSchema(ma.Schema):
    class Meta(ma.Schema.Meta):
        unknown = EXCLUDE
        ordered = False


class SmartNested(ma.fields.Nested):
    """Nested schema helper."""

    def _deserialize(self, *args, **kwargs):
        if hasattr(self.schema, "session"):
            self.schema.transient = self.root.transient
        return super()._deserialize(*args, **kwargs)


class TokenSchema(BaseSchema):
    mapping = ma.fields.Str(required=True)
    payload = ma.fields.Str(required=True)


class TokenListSchema(BaseSchema):
    tokens = ma.fields.List(
        SmartNested(TokenSchema), required=True, validate=validate.Length(max=50)
    )


class SubjectSchema(BaseSchema):
    type_field = ma.fields.Str(required=True, data_key="type")
    id = ma.fields.Str(required=True)
    properties = ma.fields.Dict(load_default=None)


class CedarEntityMappingSchema(BaseSchema):
    class Meta:
        unknown = INCLUDE

    class EntityMappingSchema(BaseSchema):
        entity_type = ma.fields.Str(required=True)
        id = ma.fields.Str(required=True)

    cedar_entity_mapping = SmartNested(EntityMappingSchema, required=True)


class ResourceSchema(BaseSchema):
    type_field = ma.fields.Str(required=True, data_key="type")
    id = ma.fields.Str(required=True)
    properties = ma.fields.Dict(load_default=None)


class ActionSchema(BaseSchema):
    name = ma.fields.Str(required=True)
    properties = ma.fields.Dict()


class EvaluationRequestSchema(BaseSchema):
    subject = SmartNested(SubjectSchema, required=True)
    resource = SmartNested(ResourceSchema, required=True)
    action = SmartNested(ActionSchema, required=True)
    context = ma.fields.Dict(load_default=None)


class DecisionSchema(BaseSchema):
    decision = ma.fields.Bool(required=True)
    context = ma.fields.Dict()


class WellKnownSchema(BaseSchema):
    access_evaluation_endpoint = ma.fields.Str()
    policy_decision_point = ma.fields.Str()
