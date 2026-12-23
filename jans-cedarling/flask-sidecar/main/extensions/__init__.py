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

from flask import Flask

from flask_smorest import Api, Blueprint
from flask_cors import CORS
from main.base.cedarling.cedarling import CedarlingInstance, resolve_trace_workload_id
import typing as _t


class BlueprintApi(Blueprint):
    def __init__(self, *args, **kwargs):
        super().__init__(*args, **kwargs)

    @staticmethod
    def _prepare_response_content(data):
        if data is not None:
            return data
        return None


class CedarlingExtension:
    def __init__(self, app=None):
        if app is not None:
            self.init_app(app)

    def init_app(self, app: Flask):
        bootstrap_config = app.config.get("CEDARLING_BOOTSTRAP_CONFIG", None)
        debug_response: bool = app.config.get("SIDECAR_DEBUG_RESPONSE", False)
        trace_workload_id = resolve_trace_workload_id(
            app.config.get("SIDECAR_TRACE_WORKLOAD_ID"), bootstrap_config
        )
        instance = CedarlingInstance(
            bootstrap_config=bootstrap_config,
            trace_workload_id=trace_workload_id,
            debug_response=debug_response,
        )
        instance.initialize_cedarling()
        app.extensions = getattr(app, "extensions", {})
        app.extensions["cedarling_client"] = instance

    def shutdown_app(self, app: Flask):
        instance = app.extensions.get("cedarling_client")
        if instance is not None:
            instance.shut_down()


api = Api()
cors = CORS(expose_headers="X-Pagination")
cedarling = CedarlingExtension()
