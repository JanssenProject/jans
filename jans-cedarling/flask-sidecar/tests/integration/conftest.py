import json
from pathlib import Path

import pytest

CURRENT_PATH = Path(__file__).resolve().parent
BOOTSTRAP_FILE = CURRENT_PATH / "cedarling_test_config.json"


@pytest.fixture(scope="session")
def cedarling_app_factory(tmp_path_factory):
    contexts = []

    def make_app(policy_store, evaluation_mode):
        config = json.loads(BOOTSTRAP_FILE.read_text())
        config["CEDARLING_POLICY_STORE_LOCAL_FN"] = str(CURRENT_PATH / policy_store)
        config_file = (
            tmp_path_factory.mktemp("cedarling") / "cedarling_test_config.json"
        )
        config_file.write_text(json.dumps(config))

        with pytest.MonkeyPatch.context() as mp:
            mp.setenv("APP_MODE", "testing")
            mp.setenv("CEDARLING_BOOTSTRAP_CONFIG_FILE", str(config_file))
            mp.setenv("SIDECAR_EVALUATION_MODE", evaluation_mode)

            from main.app import create_app

            app = create_app()
            app.config["SIDECAR_EVALUATION_MODE"] = evaluation_mode

        ctx = app.app_context()
        ctx.push()
        contexts.append(ctx)
        return app

    yield make_app

    for ctx in reversed(contexts):
        ctx.pop()
