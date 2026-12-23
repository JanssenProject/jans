import contextlib
import json
import logging.config
from collections import namedtuple

from jans.pycloudlib import get_manager
from jans.pycloudlib.persistence.sql import doc_id_from_dn
from jans.pycloudlib.persistence.sql import SqlClient
from jans.pycloudlib.persistence.utils import PersistenceMapper
from jans.pycloudlib.utils import as_boolean
from jans.pycloudlib.utils import utcnow

from plugins import discover_plugins
from settings import LOGGING_CONFIG
from utils import get_config_api_scope_mapping
from utils import AUI_AGAMA_PW_ARCHIVE
from utils import AUI_AGAMA_PW_DEPLOYMENT_ID
from utils import get_ads_project_base64
from utils import get_ads_project_md5sum
from utils import URLModifier

logging.config.dictConfig(LOGGING_CONFIG)
logger = logging.getLogger("jans-config-api")

Entry = namedtuple("Entry", ["id", "attrs"])


def _transform_api_dynamic_config(conf, seeded_dir_mappings=None):
    """Migrate config-api dynamic config.

    Asset directories in `seeded_dir_mappings` were offered by an earlier run and are not re-added,
    so a mapping the administrator removed stays removed. `None` means no record exists yet.
    """
    should_update = False

    # top-level config that need to be added (if missing)
    for missing_key, value in [
        ("userExclusionAttributes", ["userPassword"]),
        ("userMandatoryAttributes", [
            "mail",
            "displayName",
            "status",
            "userPassword",
            "givenName",
        ]),
        ("agamaConfiguration", {
            "mandatoryAttributes": [
                "qname",
                "source",
            ],
            "optionalAttributes": [
                "serialVersionUID",
                "enabled",
            ],
        }),
        ("auditLogConf", {
            "enabled": True,
            "headerAttributes": ["User-inum"],
        }),
        ("dataFormatConversionConf", {
            "enabled": True,
            "ignoreHttpMethod": [
                "@jakarta.ws.rs.GET()",
            ],
        }),
        ("customAttributeValidationEnabled", True),
        ("disableLoggerTimer", False),
        ("disableAuditLogger", False),
        ("assetMgtConfiguration", {}),
        ("maxCount", 200),
        ("acrValidationEnabled", True),
        ("serviceName", "jans-config-api"),
        ("acrExclusionList", ["simple_password_auth"]),
        ("returnClientSecretInResponse", True),
        ("returnEncryptedClientSecretInResponse", True),
        ("disableExternalLoggerConfiguration", False),
        ("protectionMode", "oauth"),
        ("cedarlingConfiguration", {
            "enabled": True,
            "policySources": [
                {
                    "enabled": False,
                    "authorizationToken": "",
                    "policyStoreUri": "",
                }
            ],
            "logType": "STD_OUT",
            "logLevel": "INFO",
            "externalPolicyStoreUri": ""
        }),
        # match setup template; absent keys otherwise fall back to Java defaults
        ("userRolePermissionValidationEnabled", False),
        ("validateUserInumInIntrospectionFlag", True),
        ("fetchUserRoleInIntrospectionFlag", True),
        ("userRolePermissionExcludedClients", []),
        ("jwtIntrospectionEnabled", True),
    ]:
        if missing_key not in conf:
            conf[missing_key] = value
            should_update = True

    if "plugins" not in conf:
        conf["plugins"] = []

    # current plugin names to lookup to
    plugins_names = tuple(plugin["name"] for plugin in conf["plugins"])

    with open("/tmp/config-api.dynamic-conf.json") as f:  # nosec: B108
        fmt_dynamic_conf = json.loads(f.read())

    for supported_plugin in fmt_dynamic_conf["plugins"]:
        if supported_plugin["name"] not in plugins_names:
            conf["plugins"].append(supported_plugin)
            should_update = True

    # userMandatoryAttributes.jansStatus is changed to userMandatoryAttributes.status
    if "jansStatus" in conf["userMandatoryAttributes"]:
        conf["userMandatoryAttributes"].remove("jansStatus")
        should_update = True

    if "status" not in conf["userMandatoryAttributes"]:
        conf["userMandatoryAttributes"].append("status")
        should_update = True

    if "smallryeHealthRootPath" in conf:
        conf.pop("smallryeHealthRootPath", None)
        should_update = True

    # asset management top-level keys
    asset_attrs = {
        "assetMgtEnabled": conf.pop("assetMgtEnabled", True),
        "assetServerUploadEnabled": True,
        "fileExtensionValidationEnabled": True,
        "moduleNameValidationEnabled": True,
        "assetDirMapping": [],
    }
    for k, v in asset_attrs.items():
        if k not in conf["assetMgtConfiguration"]:
            conf["assetMgtConfiguration"][k] = v
            should_update = True

    # add missing dir mapping
    dir_mapping_names = tuple(dir_["directory"] for dir_ in conf["assetMgtConfiguration"]["assetDirMapping"])

    for supported_dir_mapping in fmt_dynamic_conf["assetMgtConfiguration"]["assetDirMapping"]:
        if seeded_dir_mappings is not None and supported_dir_mapping["directory"] in seeded_dir_mappings:
            continue
        if supported_dir_mapping["directory"] not in dir_mapping_names:
            conf["assetMgtConfiguration"]["assetDirMapping"].append(supported_dir_mapping)
            should_update = True

    for idx, dir_mapping in enumerate(conf["assetMgtConfiguration"]["assetDirMapping"]):
        match dir_mapping["directory"]:
            # add missing service module for `/opt/jans/jetty/%s/custom/libs` dir mapping
            case "/opt/jans/jetty/%s/custom/libs":
                for svc_module in ["jans-lock", "jans-link"]:
                    if svc_module in dir_mapping["jansServiceModule"]:
                        continue

                    conf["assetMgtConfiguration"]["assetDirMapping"][idx]["jansServiceModule"].append(svc_module)
                    should_update = True

            # remove `/opt/jans/jetty/%s/custom-libs` dir mapping
            case "/opt/jans/jetty/%s/custom-libs":
                conf["assetMgtConfiguration"]["assetDirMapping"].pop(idx)
                should_update = True

    # audit log conf
    if "jans-client" not in conf["auditLogConf"]["headerAttributes"]:
        conf["auditLogConf"]["headerAttributes"].append("jans-client")
        should_update = True

    if "GET" not in conf["auditLogConf"]["ignoreHttpMethod"]:
        conf["auditLogConf"]["ignoreHttpMethod"].append("GET")
        should_update = True

    audit_log_date_fmt = "dd-MM-yyyy HH:mm:ss.SSS"
    for k, v in [
        ("logData", True),
        ("auditLogFilePath", "/opt/jans/jetty/jans-config-api/logs/"),
        ("auditLogFileName", "configapi-audit.log"),
        ("auditLogDateFormat", audit_log_date_fmt),
        ("ignoreAnnotation", ["ignoreAudit"]),
        ("ignoreObjectMapping", [
            {"name": "loggingRequest", "text": ["action=FETCH"]},
            {"name": "ssaRequest", "text": []},
        ]),
    ]:
        if k not in conf["auditLogConf"]:
            conf["auditLogConf"][k] = v
            should_update = True

    # address issue https://github.com/JanssenProject/jans/issues/13894
    if conf["auditLogConf"]["auditLogDateFormat"] != audit_log_date_fmt:
        conf["auditLogConf"]["auditLogDateFormat"] = audit_log_date_fmt
        should_update = True

    if "allowedDomain" not in conf["agamaConfiguration"]:
        conf["agamaConfiguration"]["allowedDomain"] = ["github.com"]
        should_update = True

    # finalized conf and flag to determine update process
    return conf, should_update


class SQLBackend:
    def __init__(self, manager):
        self.manager = manager
        self.client = SqlClient(manager)
        self.type = "sql"

    def get_entry(self, key, filter_="", attrs=None, **kwargs):
        table_name = kwargs.get("table_name")
        entry = self.client.get(table_name, key, attrs)

        if not entry:
            return None
        return Entry(key, entry)

    def modify_entry(self, key, attrs=None, **kwargs):
        attrs = attrs or {}
        table_name = kwargs.get("table_name")
        return self.client.update(table_name, key, attrs)

    def search_entries(self, key, filter_="", attrs=None, **kwargs):
        attrs = attrs or {}
        table_name = kwargs.get("table_name")
        return [
            Entry(entry["doc_id"], entry)
            for entry in self.client.search(table_name, attrs)
        ]


BACKEND_CLASSES = {
    "sql": SQLBackend,
}


class Upgrade:
    def __init__(self, manager):
        self.manager = manager

        mapper = PersistenceMapper()

        backend_cls = BACKEND_CLASSES[mapper.mapping["default"]]
        self.backend = backend_cls(manager)

    def invoke(self):
        logger.info("Running upgrade process (if required)")
        self.update_client_redirect_uri()
        self.update_api_dynamic_config()

        # add missing scopes into internal config-api client (if enabled)
        self.update_client_scopes()
        self.update_test_client_scopes()

        # creatorAttrs data type has been changed
        self.update_scope_creator_attrs()

        # enable agama_pw if admin-plugin is loaded
        plugins = discover_plugins()
        if "admin-ui" in plugins:
            self.update_agama_script()
            self.update_agama_pw_deployment()

    def update_client_redirect_uri(self):
        kwargs = {"table_name": "jansClnt"}
        jca_client_id = self.manager.config.get("jca_client_id")
        id_ = doc_id_from_dn(f"inum={jca_client_id},ou=clients,o=jans")

        entry = self.backend.get_entry(id_, **kwargs)

        if not entry:
            return

        should_update = False
        hostname = self.manager.config.get("hostname")

        if not self.backend.client.use_simple_json:
            if f"https://{hostname}/admin" not in entry.attrs["jansRedirectURI"]["v"]:
                entry.attrs["jansRedirectURI"]["v"].append(f"https://{hostname}/admin")
                should_update = True
        else:
            if f"https://{hostname}/admin" not in entry.attrs["jansRedirectURI"]:
                entry.attrs["jansRedirectURI"].append(f"https://{hostname}/admin")
                should_update = True

        if should_update:
            self.backend.modify_entry(entry.id, entry.attrs, **kwargs)

    def update_api_dynamic_config(self):
        kwargs = {"table_name": "jansAppConf"}
        id_ = doc_id_from_dn("ou=jans-config-api,ou=configuration,o=jans")

        entry = self.backend.get_entry(id_, **kwargs)

        if not entry:
            return

        with contextlib.suppress(json.decoder.JSONDecodeError):
            entry.attrs["jansConfDyn"] = json.loads(entry.attrs["jansConfDyn"])

        seeded_dirs = None
        with contextlib.suppress(TypeError, ValueError):
            seeded_dirs = json.loads(self.manager.config.get("config_api_seeded_asset_dirs") or "null")
        if not isinstance(seeded_dirs, list) or not all(isinstance(dir_, str) for dir_ in seeded_dirs):
            seeded_dirs = None

        conf, should_update = _transform_api_dynamic_config(entry.attrs["jansConfDyn"], seeded_dirs)

        injected_urls = URLModifier(self.backend.client).get_injected_urls()

        # config-api to auth URL mapping
        url_mapping = {
            "authIssuerUrl": "issuer",
            "authOpenidConfigurationUrl": "openIdConfigurationEndpoint",
            "authOpenidIntrospectionUrl": "introspectionEndpoint",
            "authOpenidTokenUrl": "tokenEndpoint",
        }

        for config_api_attr, auth_attr in url_mapping.items():
            if auth_attr not in injected_urls:
                continue
            if conf.get(config_api_attr) != injected_urls[auth_attr]:
                conf[config_api_attr] = injected_urls[auth_attr]
                should_update = True

        if should_update:
            entry.attrs["jansConfDyn"] = json.dumps(conf)
            entry.attrs["jansRevision"] += 1
            if not self.backend.modify_entry(entry.id, entry.attrs, **kwargs):
                return

        with open("/tmp/config-api.dynamic-conf.json") as f:  # nosec: B108
            shipped_dirs = {
                dir_["directory"]
                for dir_ in json.loads(f.read())["assetMgtConfiguration"]["assetDirMapping"]
            }
        if not shipped_dirs.issubset(seeded_dirs or []):
            try:
                recorded = self.manager.config.set(
                    "config_api_seeded_asset_dirs",
                    json.dumps(sorted(shipped_dirs | set(seeded_dirs or []))),
                )
            except Exception as exc:
                logger.warning("Error recording seeded config-api asset directories: %s", exc)
                recorded = False
            if not recorded:
                logger.warning("Unable to record seeded config-api asset directories; they will be offered again on the next run")

    def update_client_scopes(self):
        kwargs = {"table_name": "jansClnt"}
        client_id = self.manager.config.get("jca_client_id")
        id_ = doc_id_from_dn(f"inum={client_id},ou=clients,o=jans")

        entry = self.backend.get_entry(id_, **kwargs)

        if not entry:
            return

        if not self.backend.client.use_simple_json:
            client_scopes = entry.attrs["jansScope"]["v"]
        else:
            client_scopes = entry.attrs["jansScope"]

        if not isinstance(client_scopes, list):
            client_scopes = [client_scopes]

        # all potential new scopes for client
        scope_mapping = get_config_api_scope_mapping()

        # only add superScopes level
        new_client_scopes = [
            f"inum={inum},ou=scopes,o=jans"
            for inum, scope in scope_mapping.items()
            if scope["level"] == "superScopes"
        ]

        # find missing scopes from the client
        if diff := list(set(new_client_scopes).difference(client_scopes)):
            if not self.backend.client.use_simple_json:
                entry.attrs["jansScope"]["v"] = client_scopes + diff
            else:
                entry.attrs["jansScope"] = client_scopes + diff
            self.backend.modify_entry(entry.id, entry.attrs, **kwargs)

    def update_test_client_scopes(self):
        test_client_id = self.manager.config.get("test_client_id")
        id_ = doc_id_from_dn(f"inum={test_client_id},ou=clients,o=jans")
        kwargs = {"table_name": "jansClnt"}

        entry = self.backend.get_entry(id_, **kwargs)

        if not entry:
            return

        if not self.backend.client.use_simple_json:
            client_scopes = entry.attrs["jansScope"]["v"]
        else:
            client_scopes = entry.attrs["jansScope"]

        if not isinstance(client_scopes, list):
            client_scopes = [client_scopes]

        if self.backend.type == "sql":
            scopes = [
                scope_entry.attrs["dn"]
                for scope_entry in self.backend.search_entries("", **{"table_name": "jansScope"})
            ]
        else:
            scopes = [
                scope_entry.id
                for scope_entry in self.backend.search_entries("ou=scopes,o=jans")
            ]

        # find missing scopes from the client
        if diff := list(set(scopes).difference(client_scopes)):
            if not self.backend.client.use_simple_json:
                entry.attrs["jansScope"]["v"] = client_scopes + diff
            else:
                entry.attrs["jansScope"] = client_scopes + diff
            self.backend.modify_entry(entry.id, entry.attrs, **kwargs)

    def update_scope_creator_attrs(self):
        kwargs = {}

        if self.backend.type != "sql":
            return

        kwargs.update({"table_name": "jansScope"})
        entries = self.backend.search_entries("", **kwargs)

        for entry in entries:
            if not self.backend.client.use_simple_json:
                creator_attrs = (entry.attrs.get("creatorAttrs") or {}).get("v") or []
            else:
                creator_attrs = entry.attrs.get("creatorAttrs") or []

            if not isinstance(creator_attrs, list):
                creator_attrs = [creator_attrs]

            new_creator_attrs = []

            # check the type of attr
            for _, attr in enumerate(creator_attrs):
                with contextlib.suppress(TypeError, json.decoder.JSONDecodeError):
                    # migrating from old data, i.e. `{"v": ["{}"]}`
                    attr = json.loads(attr)

                if isinstance(attr, str):
                    # migrating from old data, i.e. `{"v": ["\"{}\""]}`
                    attr = json.loads(attr.strip('"'))
                new_creator_attrs.append(attr)

            if new_creator_attrs != creator_attrs:
                if not self.backend.client.use_simple_json:
                    entry.attrs["creatorAttrs"]["v"] = new_creator_attrs
                else:
                    entry.attrs["creatorAttrs"] = new_creator_attrs
                self.backend.modify_entry(entry.id, entry.attrs, **kwargs)

    def update_agama_script(self):
        kwargs = {"table_name": "jansCustomScr"}
        agama_id = doc_id_from_dn("inum=BADA-BADA,ou=scripts,o=jans")

        # enable agama script
        entry = self.backend.get_entry(agama_id, **kwargs)

        if entry and as_boolean(entry.attrs["jansEnabled"]) is False:
            entry.attrs["jansEnabled"] = True
            entry.attrs["jansRevision"] += 1
            self.backend.modify_entry(entry.id, entry.attrs, **kwargs)

    def update_agama_pw_deployment(self):
        agama_pw_deployment_id = AUI_AGAMA_PW_DEPLOYMENT_ID
        deploy_id = doc_id_from_dn(f"jansId={agama_pw_deployment_id},ou=deployments,ou=agama,o=jans")
        kwargs = {"table_name": "adsPrjDeployment"}

        entry = self.backend.get_entry(deploy_id, **kwargs)
        proj_archive = AUI_AGAMA_PW_ARCHIVE
        assets_md5 = get_ads_project_md5sum(proj_archive)

        # marker to determine whether we need to update persistence if asset is changed
        if entry and assets_md5 != self.manager.config.get("aui_agama_pw_md5sum"):
            logger.info("Detected changes of admin-ui-plugin-agama-pw assets; synchronizing changes from %s to persistence.", proj_archive)
            # overwrite the project assets
            entry.attrs["adsPrjAssets"] = get_ads_project_base64(proj_archive)
            # mark entry is updated at specified time
            entry.attrs["jansStartDate"] = utcnow()
            entry.attrs["jansEndDate"] = None

            if self.backend.modify_entry(entry.id, entry.attrs, **kwargs):
                self.manager.config.set("aui_agama_pw_md5sum", assets_md5)


def main():
    manager = get_manager()

    with manager.create_lock("config-api-upgrade"):
        upgrade = Upgrade(manager)
        upgrade.invoke()


if __name__ == "__main__":
    main()
