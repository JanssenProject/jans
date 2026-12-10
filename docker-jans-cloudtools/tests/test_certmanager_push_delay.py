"""Regression tests for AuthHandler.patch() when `privkey-push-delay` is used and
auth-server containers change while the job is waiting.
Also checks that patch() and prune() read jansConfDyn through load_conf_dynamic.

Run from docker-jans-cloudtools/: `pytest tests`
"""
import builtins
import hashlib
import json
import os
import sys
from collections import namedtuple

import pytest
from kubernetes.client.rest import ApiException

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "scripts"))
import certmanager  # noqa: E402

REAL_HAS_EXT_JWKS_URI = certmanager.has_ext_jwks_uri  # the handler fixture replaces it


class GoneError(Exception):
    """Stand-in for kubernetes ApiException(404)."""


# same shape as docker-py's ExecResult: (exit_code, output-as-bytes)
DockerResult = namedtuple("DockerResult", "exit_code output")


class FakeMeta:
    """Minimal meta client with a per-container fake filesystem; `pods` is the live cluster state."""

    def __init__(self, pods, docker_style=False):
        self.docker_style = docker_style
        self.pods = list(pods)
        self.files = {pod: {} for pod in pods}   # pod -> {path: bytes}
        self.jks_pushed = []
        self.fail_on = set()      # pods that raise even if listed (died after listing)
        self.silent_fail = set()  # copy "succeeds" but nothing is written (remote tar exits nonzero)
        self.partial = set()      # copy writes a truncated file
        self.flaky = {}           # pod -> number of copy attempts that fail before it starts working
        self.not_ready = set()    # Running but not Ready: reachable by exec/copy, left out of get_containers
        self.on_list = None       # called without arguments at each get_containers call, before listing
        self.mtimes = {}  # (pod, path) -> fake modification time; a file not in here was written before the job
        self.clock = 0    # fake time, advanced by every write that does not keep the source's time

    def _check(self, container):
        if container not in self.pods or container in self.fail_on:
            raise GoneError(f'pods "{container}" not found')

    def _stamp(self, container, path):
        self.clock += 1
        self.mtimes[(container, path)] = self.clock

    def get_containers(self, label):
        if self.on_list:
            self.on_list()
        return [pod for pod in self.pods if pod not in self.not_ready]

    def get_container_name(self, container):
        return container

    def exec_cmd(self, container, cmd):
        self._check(container)
        parts = cmd.split()
        pod_files = self.files.setdefault(container, {})
        if parts[0] == "cp":
            keeps_mtime = parts[1] == "-p"
            source_path, target_path = parts[-2:]
            if source_path in pod_files:
                pod_files[target_path] = pod_files[source_path]
                if keeps_mtime:
                    self.mtimes[(container, target_path)] = self.mtimes.get((container, source_path), 0)
                else:
                    self._stamp(container, target_path)
        elif parts[0] == "sha256sum":
            if parts[1] not in pod_files:
                return DockerResult(1, b"") if self.docker_style else "sha256sum: no such file"
            line = f"{hashlib.sha256(pod_files[parts[1]]).hexdigest()}  {parts[1]}\n"
            return DockerResult(0, line.encode()) if self.docker_style else line
        return ""

    def copy_to_container(self, container, path):
        self._check(container)
        if path.endswith(".jks") and self.flaky.get(container, 0) > 0:
            self.flaky[container] -= 1
            raise GoneError(f"transient error on {container}")
        if container in self.silent_fail:
            return
        with open(path, "rb") as local_file:
            data = local_file.read()
        if container in self.partial:
            data = data[:1]
        self.files.setdefault(container, {})[path] = data
        self._stamp(container, path)
        if path.endswith(".jks"):
            self.jks_pushed.append(container)


class FakeBackend:
    """One jans-auth config row kept like SqlPersistence keeps it: jansConfDyn is JSON text, replaced whole."""

    def __init__(self, *args):
        self.revisions = []
        self.conf_dyn_text = json.dumps({"keyRegenerationEnabled": False, "idTokenLifetime": 3600})
        self.conf_dyn_as_dict = False  # True: return jansConfDyn decoded, like a JSON-typed column
        self.row_exists = True
        self.written_conf_dyns = []
        self.written_keys = []
        self.revision_raised_by_others = 0  # added to the stored jansRevision, like a change made by someone else
        self.failing_write = None  # number (1 = first) of the modify_auth_config call that returns False

    def get_auth_config(self):
        if not self.row_exists:
            return {}
        conf_dyn = json.loads(self.conf_dyn_text) if self.conf_dyn_as_dict else self.conf_dyn_text
        return {
            "id": "1",
            "jansRevision": 10 + len(self.revisions) + self.revision_raised_by_others,
            "jansConfWebKeys": {"keys": []},
            "jansConfDyn": conf_dyn,
        }

    def modify_auth_config(self, id_, rev, conf_dynamic, keys):
        self.revisions.append(rev)
        self.conf_dyn_text = json.dumps(conf_dynamic)
        self.written_conf_dyns.append(json.loads(self.conf_dyn_text))
        self.written_keys.append(keys)
        return len(self.revisions) != self.failing_write

    def edit_conf_dyn(self, **fields):
        """an admin's edit through config-api: read jansConfDyn, change ``fields``, write it back"""
        self.conf_dyn_text = json.dumps({**json.loads(self.conf_dyn_text), **fields})


class FakeKV:
    def get(self, key, default=None):
        """Every secret and config value reads as the placeholder "x": the tested code only passes them on."""
        return "x"

    def set(self, key, value):
        pass


class FakeManager:
    secret = FakeKV()
    config = FakeKV()


@pytest.fixture
def handler(monkeypatch, tmp_path):
    jwks, jks = tmp_path / "auth-keys.json", tmp_path / "auth-keys.jks"
    jwks.write_text(json.dumps({"keys": []}))
    jks.write_text("jks")

    # redirect /etc/certs writes made by patch() into tmp_path
    real_open = builtins.open
    monkeypatch.setattr(
        builtins, "open",
        lambda path, *args, **kwargs: real_open(str(path).replace("/etc/certs", str(tmp_path)), *args, **kwargs),
    )

    monkeypatch.setitem(certmanager._backend_classes, "sql", FakeBackend)
    monkeypatch.setattr(certmanager.AuthHandler, "get_merged_keys", lambda self, exp_hours: (str(jwks), str(jks)))
    monkeypatch.setattr(certmanager.AuthHandler, "create_archived_jwks", lambda *args: None)
    monkeypatch.setattr(certmanager, "encode_jks", lambda manager: "b64")
    monkeypatch.setattr(certmanager, "has_ext_jwks_uri", lambda *args: False)
    monkeypatch.setenv("CN_CONTAINER_METADATA", "kubernetes")

    auth_handler = certmanager.AuthHandler(FakeManager(), False, **{"privkey-push-delay": 60})
    auth_handler.meta_client = FakeMeta(["auth-a", "auth-b", "auth-c"])
    for pod in auth_handler.meta_client.pods:
        auth_handler.meta_client.files[pod][str(jks)] = b"old-jks"
    auth_handler.jks_path = str(jks)
    return auth_handler


def _add_not_ready_pod(meta, handler, name):
    """a Running pod that holds the previous JKS but is not listed because it is not Ready"""
    meta.pods.append(name)
    meta.not_ready.add(name)
    meta.files[name] = {handler.jks_path: b"old-jks"}


def _skip_sleeps(monkeypatch):
    """replace time.sleep with a no-op so the push delay and the retry waits take no time"""
    monkeypatch.setattr(certmanager.time, "sleep", lambda seconds: None)


def _is_copy(cmd, source_path, target_path):
    """True for a `cp` command from source_path to target_path, whatever options it has"""
    parts = cmd.split()
    return parts[0] == "cp" and parts[-2:] == [source_path, target_path]


def _make_restore_do_nothing(meta, jks):
    """the restore command (`cp` from <jks>.backup to <jks>) returns normally on every container but copies nothing"""
    original_exec_cmd = meta.exec_cmd

    def exec_cmd(container, cmd):
        if _is_copy(cmd, f"{jks}.backup", jks):
            return ""
        return original_exec_cmd(container, cmd)

    meta.exec_cmd = exec_cmd


def _sleep_hook(monkeypatch, on_sleep):
    """replace time.sleep: call on_sleep() instead of waiting"""
    monkeypatch.setattr(certmanager.time, "sleep", lambda seconds: on_sleep())


PUSH_DELAY_SLEEP = 1   # the first time.sleep of patch() is the push delay
FIRST_RETRY_SLEEP = 2  # the second one is the wait before round 2


def _record_sleeps(monkeypatch, on_sleep=None):
    """replace time.sleep: return the list of waits; call on_sleep(sleep_number) at each one (1 = push delay)"""
    sleeps = []

    def sleep(seconds):
        sleeps.append(seconds)
        if on_sleep:
            on_sleep(len(sleeps))

    monkeypatch.setattr(certmanager.time, "sleep", sleep)
    return sleeps


def _not_verified_container_lines(caplog):
    """the final warnings, one per container without the verified new JKS"""
    return [
        record.getMessage() for record in caplog.records
        if "not verified on" in record.getMessage() and " container(s); until restarted" not in record.getMessage()
    ]


def _not_verified_count_lines(caplog):
    """the final warning that gives the number of containers without the verified new JKS and what it means"""
    return [
        record.getMessage() for record in caplog.records
        if "not verified on" in record.getMessage() and " container(s); until restarted" in record.getMessage()
    ]


def _handler_with_options(handler, options):
    """a handler set up like the fixture's, but created with the given --opts values"""
    other_handler = certmanager.AuthHandler(FakeManager(), False, **options)
    other_handler.meta_client = handler.meta_client
    other_handler.jks_path = handler.jks_path
    return other_handler


def test_no_disruption_pushes_all_and_reloads(handler, monkeypatch):
    _skip_sleeps(monkeypatch)
    handler.patch()
    assert handler.meta_client.jks_pushed == ["auth-a", "auth-b", "auth-c"]
    assert handler.backend.revisions == [11, 12]


def test_pod_removed_during_delay_does_not_abort_push(handler, monkeypatch):
    meta = handler.meta_client
    _sleep_hook(monkeypatch, lambda: meta.pods.remove("auth-b"))

    handler.patch()  # must not raise

    assert meta.jks_pushed == ["auth-a", "auth-c"]
    # second revision bump (reload private keys) must still happen
    assert handler.backend.revisions == [11, 12]


def test_pod_dies_after_refresh_does_not_abort_push(handler, monkeypatch):
    meta = handler.meta_client
    _sleep_hook(monkeypatch, lambda: meta.fail_on.add("auth-a"))  # first pod in list is unreachable

    handler.patch()  # must not raise

    assert meta.jks_pushed == ["auth-b", "auth-c"]
    assert handler.backend.revisions == [11, 12]


def test_pod_added_during_delay_receives_jks(handler, monkeypatch):
    meta = handler.meta_client

    def add_pod():
        meta.pods.append("auth-d")
        meta.files["auth-d"] = {handler.jks_path: b"old-jks"}  # a new pod writes the JKS from the secret at start

    _sleep_hook(monkeypatch, add_pod)

    handler.patch()

    assert "auth-d" in meta.jks_pushed


def test_all_pods_gone_skips_reload(handler, monkeypatch):
    """every pod is gone after the delay, so every listing is empty: all retry rounds run, nothing is pushed"""
    meta = handler.meta_client
    sleeps = _record_sleeps(monkeypatch, lambda sleep_number: meta.pods.clear())

    handler.patch()

    assert sleeps == [60, 10, 10, 10]
    assert meta.jks_pushed == []
    assert handler.backend.revisions == [11]  # only the initial bump


def test_silent_copy_failure_is_not_counted_and_reload_still_runs(handler, monkeypatch):
    """remote tar exits nonzero but copy_to_container returns normally"""
    meta = handler.meta_client
    meta.silent_fail.add("auth-b")
    _skip_sleeps(monkeypatch)

    handler.patch()

    assert meta.jks_pushed == ["auth-a", "auth-c"]
    assert handler.backend.revisions == [11, 12]
    # failed pod still has its previous, loadable keystore
    assert meta.files["auth-b"][handler.jks_path] == b"old-jks"


def test_only_silent_failures_skips_reload(handler, monkeypatch, caplog):
    meta = handler.meta_client
    meta.silent_fail.update(meta.pods)
    _skip_sleeps(monkeypatch)

    with caplog.at_level("WARNING"):
        handler.patch()

    messages = [record.getMessage() for record in caplog.records]
    assert meta.jks_pushed == []
    assert handler.backend.revisions == [11]  # only the initial bump
    assert any(message.startswith("no auth-server container verified the new") for message in messages)


@pytest.mark.parametrize(
    "docker_style",
    [pytest.param(False, id="kubernetes-result"), pytest.param(True, id="docker-result")],
)
def test_partial_copy_is_restored_from_backup(handler, monkeypatch, docker_style):
    meta = handler.meta_client
    meta.docker_style = docker_style
    meta.partial.add("auth-a")
    _skip_sleeps(monkeypatch)

    handler.patch()

    # truncated keystore must not be left on the container
    assert meta.files["auth-a"][handler.jks_path] == b"old-jks"
    # healthy containers hold the full new keystore
    assert meta.files["auth-b"][handler.jks_path] == b"jks"
    assert handler.backend.revisions == [11, 12]


def test_docker_style_exec_result_is_handled(handler, monkeypatch):
    """DockerMeta.exec_cmd returns ExecResult(exit_code, bytes), not a string"""
    meta = handler.meta_client
    meta.docker_style = True
    _skip_sleeps(monkeypatch)

    handler.patch()

    assert meta.jks_pushed == ["auth-a", "auth-b", "auth-c"]
    assert handler.backend.revisions == [11, 12]


def test_failed_restore_is_logged_as_error(handler, monkeypatch, caplog):
    meta = handler.meta_client
    meta.partial.add("auth-a")
    _make_restore_do_nothing(meta, handler.jks_path)
    _skip_sleeps(monkeypatch)

    with caplog.at_level("ERROR"):
        handler.patch()

    assert any("unable to verify restore" in record.message for record in caplog.records)
    assert handler.backend.revisions == [11, 12]


def test_count_line_for_a_container_whose_restore_could_not_be_verified_has_the_restore_caveat(
    handler, monkeypatch, caplog,
):
    """the final warnings name the container and say that a container whose restore failed is the exception to
    "keeps its previous keys" """
    meta = handler.meta_client
    handler.privkey_push_retries = 0
    meta.partial.add("auth-a")
    _make_restore_do_nothing(meta, handler.jks_path)
    _skip_sleeps(monkeypatch)

    with caplog.at_level("WARNING"):
        handler.patch()

    container_lines = _not_verified_container_lines(caplog)
    assert len(container_lines) == 1
    assert "auth-a" in container_lines[0]
    counts = _not_verified_count_lines(caplog)
    assert len(counts) == 1
    assert "unless its restore failed" in counts[0]


def test_restore_command_that_raises_is_logged_as_error_and_the_job_goes_on(handler, monkeypatch, caplog):
    """the restore command itself raises on a container with a partial copy: the error is logged with the reason,
    the job does not raise, and the reload still runs because the other containers verified the new JKS"""
    meta = handler.meta_client
    jks = handler.jks_path
    handler.privkey_push_retries = 0
    meta.partial.add("auth-a")
    original_exec_cmd = meta.exec_cmd

    def exec_cmd(container, cmd):
        if container == "auth-a" and _is_copy(cmd, f"{jks}.backup", jks):
            raise GoneError("connection reset")
        return original_exec_cmd(container, cmd)

    meta.exec_cmd = exec_cmd
    _skip_sleeps(monkeypatch)

    with caplog.at_level("ERROR"):
        handler.patch()  # must not raise

    errors = [record.getMessage() for record in caplog.records if record.levelname == "ERROR"]
    assert len(errors) == 1
    assert errors[0].startswith("unable to restore previous")
    assert "auth-a" in errors[0] and "connection reset" in errors[0]
    assert handler.backend.revisions == [11, 12]


def _backup_step_raises():
    raise GoneError("connection reset")


def _backup_step_does_nothing():
    return ""


@pytest.mark.parametrize(
    "backup_step",
    [
        pytest.param(_backup_step_raises, id="backup-raises"),
        pytest.param(_backup_step_does_nothing, id="backup-does-nothing"),
    ],
)
def test_stale_backup_is_not_restored_when_backup_step_fails(handler, monkeypatch, backup_step):
    """the backup step raises or silently does nothing (the .backup keeps stale content) -> the copy never starts and
    an old .backup must not replace the current JKS"""
    meta = handler.meta_client
    jks = handler.jks_path
    meta.files["auth-a"][jks + ".backup"] = b"stale-from-earlier-rotation"
    original_exec_cmd = meta.exec_cmd

    def exec_cmd(container, cmd):
        if container == "auth-a" and _is_copy(cmd, jks, f"{jks}.backup"):
            return backup_step()
        return original_exec_cmd(container, cmd)

    meta.exec_cmd = exec_cmd
    _skip_sleeps(monkeypatch)

    handler.patch()

    assert meta.files["auth-a"][jks] == b"old-jks"
    assert "auth-a" not in meta.jks_pushed
    assert meta.jks_pushed == ["auth-b", "auth-c"]
    assert handler.backend.revisions == [11, 12]


def test_failed_pod_is_retried_and_receives_jks(handler, monkeypatch, caplog):
    """transient failure on one container: job must not fail, it must get the new JKS on a later round"""
    meta = handler.meta_client
    meta.flaky["auth-b"] = 2
    revisions_at_waits = []
    sleeps = _record_sleeps(
        monkeypatch, lambda sleep_number: revisions_at_waits.append(list(handler.backend.revisions)),
    )

    with caplog.at_level("WARNING"):
        handler.patch()

    assert meta.files["auth-b"][handler.jks_path] == b"jks"
    assert meta.jks_pushed.count("auth-a") == 1 and meta.jks_pushed.count("auth-c") == 1
    assert meta.jks_pushed.count("auth-b") == 1
    # reload happens once, after every pod was updated
    assert handler.backend.revisions == [11, 12]
    # delay + two retry waits of the default 10 seconds
    assert sleeps == [60, 10, 10]
    # the reload is written only after the last retry: at the delay and at both waits only the first write exists
    assert revisions_at_waits == [[11], [11], [11]]
    # the warning of a failed round names the round, the JKS, the number of failing containers and the wait
    round_warnings = [record.getMessage() for record in caplog.records if record.getMessage().startswith("round ")]
    assert round_warnings == [
        f"round 1 of 4: unable to push {handler.jks_path} to 1 container(s); next round in 10 seconds",
        f"round 2 of 4: unable to push {handler.jks_path} to 1 container(s); next round in 10 seconds",
    ]


def test_pod_that_never_recovers_does_not_fail_job(handler, monkeypatch):
    meta = handler.meta_client
    meta.flaky["auth-b"] = 999
    sleeps = _record_sleeps(monkeypatch)

    handler.patch()  # must not raise

    assert meta.files["auth-b"][handler.jks_path] == b"old-jks"
    assert meta.files["auth-a"][handler.jks_path] == b"jks"
    assert meta.files["auth-c"][handler.jks_path] == b"jks"
    assert handler.backend.revisions == [11, 12]
    # bounded: delay + one wait before each of the default 3 extra rounds
    assert sleeps == [60, 10, 10, 10]


def test_pod_that_never_recovers_has_one_container_line_and_a_count_line_with_the_impact(handler, monkeypatch, caplog):
    """the final warnings name the container once and say what it cannot do until restarted; a recovered one is not
    named"""
    handler.meta_client.flaky["auth-b"] = 999
    handler.meta_client.flaky["auth-c"] = 1
    _skip_sleeps(monkeypatch)

    with caplog.at_level("WARNING"):
        handler.patch()

    container_lines = _not_verified_container_lines(caplog)
    assert len(container_lines) == 1
    assert "auth-b" in container_lines[0] and "auth-c" not in container_lines[0]
    counts = _not_verified_count_lines(caplog)
    assert len(counts) == 1
    assert "cannot sign with an algorithm added in this rotation" in counts[0]


def test_pod_replaced_during_retry_is_pushed(handler, monkeypatch):
    """failing pod is evicted between rounds and its replacement becomes Ready"""
    meta = handler.meta_client
    meta.flaky["auth-b"] = 999

    def replace_auth_b(sleep_number):
        if sleep_number == FIRST_RETRY_SLEEP:
            meta.pods.remove("auth-b")
            meta.pods.append("auth-d")
            meta.files["auth-d"] = {handler.jks_path: b"old-jks"}

    _record_sleeps(monkeypatch, replace_auth_b)

    handler.patch()

    assert "auth-d" in meta.jks_pushed
    assert handler.backend.revisions == [11, 12]


def test_retries_can_be_disabled(handler, monkeypatch):
    handler.privkey_push_retries = 0
    meta = handler.meta_client
    meta.flaky["auth-b"] = 1
    sleeps = _record_sleeps(monkeypatch)

    handler.patch()

    assert sleeps == [60]
    assert meta.files["auth-b"][handler.jks_path] == b"old-jks"
    assert handler.backend.revisions == [11, 12]


def test_failed_sha256sum_errors_do_not_verify_backup(handler, monkeypatch):
    """both sha256sum calls fail with the same error text -> they must not compare equal / verify the backup"""
    meta = handler.meta_client
    jks = handler.jks_path
    original_exec_cmd = meta.exec_cmd

    def exec_cmd(container, cmd):
        if container == "auth-a" and cmd.startswith("sha256sum"):
            return f"sha256sum: {cmd.split()[1]}: Permission denied"  # error text, not a digest
        return original_exec_cmd(container, cmd)

    meta.exec_cmd = exec_cmd
    _skip_sleeps(monkeypatch)

    handler.patch()

    assert "auth-a" not in meta.jks_pushed
    assert meta.files["auth-a"][jks] == b"old-jks"
    assert meta.jks_pushed == ["auth-b", "auth-c"]
    assert handler.backend.revisions == [11, 12]


def test_retry_keeps_original_backup_after_failed_copy_and_restore(handler, monkeypatch):
    """partial copy + failed restore on every round: the partial JKS must never replace the original backup"""
    meta = handler.meta_client
    jks = handler.jks_path
    meta.partial.add("auth-a")
    original_exec_cmd = meta.exec_cmd
    backups = []

    def exec_cmd(container, cmd):
        if container == "auth-a" and _is_copy(cmd, jks, f"{jks}.backup"):
            backups.append(meta.files["auth-a"][jks])
        if container == "auth-a" and _is_copy(cmd, f"{jks}.backup", jks):
            return ""  # restore silently does nothing, partial JKS stays on the pod
        return original_exec_cmd(container, cmd)

    meta.exec_cmd = exec_cmd
    _skip_sleeps(monkeypatch)

    handler.patch()

    # the backup was taken once, from the original keystore, and still holds it after all rounds
    assert backups == [b"old-jks"]
    assert meta.files["auth-a"][jks + ".backup"] == b"old-jks"
    assert handler.backend.revisions == [11, 12]


def test_changed_original_backup_stops_the_push_to_that_pod(handler, monkeypatch, caplog):
    """auth-a fails once after its backup was verified, then its backup changes: no later round copies over it"""
    meta = handler.meta_client
    jks = handler.jks_path
    meta.flaky["auth-a"] = 1

    def change_backup_of_auth_a(sleep_number):
        if sleep_number == FIRST_RETRY_SLEEP:
            meta.files["auth-a"][jks + ".backup"] = b"changed"

    _record_sleeps(monkeypatch, change_backup_of_auth_a)

    with caplog.at_level("WARNING"):
        handler.patch()

    failures_of_auth_a = [record.getMessage() for record in caplog.records if "auth-a" in record.getMessage()]
    assert "auth-a" not in meta.jks_pushed
    assert meta.files["auth-a"][jks] == b"old-jks"
    assert any("original backup of JKS is missing or changed" in message for message in failures_of_auth_a)


def test_reload_runs_when_the_only_updated_pod_was_evicted_afterwards(handler, monkeypatch):
    """auth-a verifies in round 1 and is evicted before round 2; the reload still runs (its replacement loads the
    new JKS from the secret, the pods that failed keep reading their previous JKS)"""
    meta = handler.meta_client
    meta.flaky["auth-b"] = 999
    meta.flaky["auth-c"] = 999

    def evict_auth_a(sleep_number):
        if sleep_number == FIRST_RETRY_SLEEP:
            meta.pods.remove("auth-a")

    _record_sleeps(monkeypatch, evict_auth_a)

    handler.patch()

    assert meta.jks_pushed == ["auth-a"]
    assert handler.backend.revisions == [11, 12]


UNREADABLE_CHECKSUMS = [
    pytest.param("sha256sum: error: Permission denied", id="kubernetes-error-text"),
    pytest.param(DockerResult(1, b""), id="docker-exit-code-1"),
]


@pytest.mark.parametrize("unreadable", UNREADABLE_CHECKSUMS)
def test_unreadable_checksums_after_restore_are_not_counted_as_verified(handler, monkeypatch, caplog, unreadable):
    """restore ran, but the checksum of the restored JKS cannot be read -> empty must not count as a match"""
    meta = handler.meta_client
    meta.docker_style = isinstance(unreadable, DockerResult)
    jks = handler.jks_path
    handler.privkey_push_retries = 0
    meta.partial.add("auth-a")
    original_exec_cmd = meta.exec_cmd
    restore_ran = False

    def exec_cmd(container, cmd):
        nonlocal restore_ran
        if container == "auth-a" and _is_copy(cmd, f"{jks}.backup", jks):
            restore_ran = True
        elif container == "auth-a" and restore_ran and cmd.startswith("sha256sum"):
            return unreadable
        return original_exec_cmd(container, cmd)

    meta.exec_cmd = exec_cmd
    _skip_sleeps(monkeypatch)

    with caplog.at_level("WARNING"):
        handler.patch()

    messages = [record.getMessage() for record in caplog.records]
    assert restore_ran
    assert any("unable to verify restore" in message for message in messages)
    assert not any(message.startswith("restored previous") for message in messages)


@pytest.mark.parametrize("unreadable", UNREADABLE_CHECKSUMS)
def test_unreadable_remote_checksum_after_copy_is_a_failure_and_restores_the_previous_jks(
    handler, monkeypatch, caplog, unreadable
):
    """the copy returns normally but the checksum of the new JKS cannot be read -> the container is not counted as
    updated, the previous JKS is restored, and the log says checksum mismatch with remote=n/a"""
    meta = handler.meta_client
    meta.docker_style = isinstance(unreadable, DockerResult)
    jks = handler.jks_path
    handler.privkey_push_retries = 0
    original_exec_cmd = meta.exec_cmd

    def exec_cmd(container, cmd):
        if container == "auth-a" and cmd == f"sha256sum {jks}" and meta.files["auth-a"][jks] == b"jks":
            return unreadable  # only while the new JKS is on the container
        return original_exec_cmd(container, cmd)

    meta.exec_cmd = exec_cmd
    _skip_sleeps(monkeypatch)

    with caplog.at_level("WARNING"):
        handler.patch()

    messages = [record.getMessage() for record in caplog.records]
    container_lines = _not_verified_container_lines(caplog)
    assert len(container_lines) == 1 and "auth-a" in container_lines[0] and "auth-b" not in container_lines[0]
    assert meta.files["auth-a"][jks] == b"old-jks"
    assert any(
        "checksum mismatch" in message and "remote=n/a" in message and "auth-a" in message
        for message in messages
    )
    assert any(message.startswith("restored previous") and "auth-a" in message for message in messages)
    assert handler.backend.revisions == [11, 12]


def test_verified_restore_is_logged_as_warning_not_error(handler, monkeypatch, caplog):
    """partial copy, restore succeeds -> the restore is reported as verified, not as an unverified keystore"""
    meta = handler.meta_client
    handler.privkey_push_retries = 0
    meta.partial.add("auth-a")
    _skip_sleeps(monkeypatch)

    with caplog.at_level("WARNING"):
        handler.patch()

    messages = [record.getMessage() for record in caplog.records]
    assert any(message.startswith("restored previous") and "auth-a" in message for message in messages)
    assert not any("unable to verify restore" in message for message in messages)


def test_restore_from_a_backup_changed_during_the_push_is_not_reported_as_restored(handler, monkeypatch, caplog):
    """the .backup changes after it was verified, so the restored JKS differs from the recorded one -> not verified"""
    meta = handler.meta_client
    jks = handler.jks_path
    handler.privkey_push_retries = 0
    meta.partial.add("auth-a")
    original_copy = meta.copy_to_container

    def copy_to_container(container, path):
        original_copy(container, path)
        if container == "auth-a" and path == jks:
            meta.files["auth-a"][f"{jks}.backup"] = b"rewritten-by-another-process"

    meta.copy_to_container = copy_to_container
    _skip_sleeps(monkeypatch)

    with caplog.at_level("WARNING"):
        handler.patch()

    messages = [record.getMessage() for record in caplog.records]
    assert any("unable to verify restore" in message and "auth-a" in message for message in messages)
    assert not any(message.startswith("restored previous") for message in messages)


def test_restore_without_a_recorded_backup_checksum_is_not_reported_as_restored(handler, caplog):
    """defensive case (restore follows a recorded checksum): no checksum to compare with -> not reported as restored"""
    meta = handler.meta_client
    jks = handler.jks_path
    meta.files["auth-a"][f"{jks}.backup"] = b"old-jks"
    assert "auth-a" not in handler._original_backups

    with caplog.at_level("WARNING"):
        handler._restore_jks_backup("auth-a", jks)

    messages = [record.getMessage() for record in caplog.records]
    assert any("unable to verify restore" in message and "auth-a" in message for message in messages)
    assert not any(message.startswith("restored previous") for message in messages)


def test_pods_are_not_listed_again_after_a_round_without_failures(handler, monkeypatch):
    """one listing before the delay and one for round 1; the reload decision needs no further listing"""
    meta = handler.meta_client
    listings = []
    meta.on_list = lambda: listings.append("listed")
    _skip_sleeps(monkeypatch)

    handler.patch()

    assert len(listings) == 2
    assert handler.backend.revisions == [11, 12]


def test_pod_unlisted_before_delay_and_not_ready_at_round_one_is_not_pushed_and_not_listed_again(handler, monkeypatch):
    """pins the remaining known limitation: a pod that is not listed before the delay and not Ready at the
    listing of round 1 is not pushed; no round follows, so it is never listed again (two listings in all)"""
    meta = handler.meta_client
    listings = []
    meta.on_list = lambda: listings.append("listed")
    _sleep_hook(monkeypatch, lambda: _add_not_ready_pod(meta, handler, "auth-d"))

    handler.patch()

    assert len(listings) == 2
    assert meta.jks_pushed == ["auth-a", "auth-b", "auth-c"]
    assert meta.files["auth-d"][handler.jks_path] == b"old-jks"
    assert handler.backend.revisions == [11, 12]


def test_pod_not_ready_after_delay_still_receives_jks(handler, monkeypatch, caplog):
    """a pod listed before the delay that is not Ready after it is still reachable: it gets the new JKS, as on main"""
    meta = handler.meta_client
    _sleep_hook(monkeypatch, lambda: meta.not_ready.add("auth-c"))

    with caplog.at_level("INFO"):
        handler.patch()

    messages = [record.getMessage() for record in caplog.records]
    assert meta.jks_pushed == ["auth-a", "auth-b", "auth-c"]
    assert meta.files["auth-c"][handler.jks_path] == b"jks"
    assert handler.backend.revisions == [11, 12]
    assert any("auth-c" in message and "listed before the delay but not now" in message for message in messages)


def test_pod_gone_after_delay_is_tried_once_and_never_retried(handler, monkeypatch, caplog):
    """a container listed before the delay is gone after it: one failed attempt, no retry round spent on it, named once
    in the final warning"""
    meta = handler.meta_client
    meta.flaky["auth-c"] = 1  # another pod needs exactly one retry round

    def remove_auth_b(sleep_number):
        if sleep_number == PUSH_DELAY_SLEEP:
            meta.pods.remove("auth-b")

    sleeps = _record_sleeps(monkeypatch, remove_auth_b)

    with caplog.at_level("WARNING"):
        handler.patch()

    failures_of_gone_pod = [
        record.getMessage() for record in caplog.records
        if record.getMessage().startswith("unable to push") and "auth-b" in record.getMessage()
    ]
    assert len(failures_of_gone_pod) == 1
    assert sleeps == [60, 10]
    assert meta.jks_pushed == ["auth-a", "auth-c"]
    container_lines = _not_verified_container_lines(caplog)
    assert len(container_lines) == 1 and "auth-b" in container_lines[0]
    assert handler.backend.revisions == [11, 12]


def test_reload_runs_when_only_pods_not_listed_after_the_delay_were_updated(handler, monkeypatch, caplog):
    """no pod is Ready after the delay (the listing succeeds with no container; for example the only replica is
    restarting its probes): each still gets the new JKS once and the reload runs, as on main, so the pods load it.
    The empty listing still costs every retry round: the delay and one wait before each of the 3 extra rounds"""
    meta = handler.meta_client
    sleeps = _record_sleeps(monkeypatch, lambda sleep_number: meta.not_ready.update(meta.pods))

    with caplog.at_level("WARNING"):
        handler.patch()

    messages = [record.getMessage() for record in caplog.records]
    assert meta.jks_pushed == ["auth-a", "auth-b", "auth-c"]
    assert handler.backend.revisions == [11, 12]
    assert not any("skipping reload" in message for message in messages)
    assert sleeps == [60, 10, 10, 10]
    assert [message for message in messages if message.startswith("round ")] == [
        f"round {round_number} of 4: listing failed or returned no container; next round in 10 seconds"
        for round_number in (1, 2, 3)
    ]


def test_empty_listing_in_the_last_round_adds_no_wait_and_no_round_warning(handler, monkeypatch, caplog):
    """with no retries the one round is the last: the listing succeeds with no container, so there is no wait after the
    delay and no round warning, the known pods still get the one push and the reload runs"""
    meta = handler.meta_client
    handler.privkey_push_retries = 0
    sleeps = _record_sleeps(monkeypatch, lambda sleep_number: meta.not_ready.update(meta.pods))

    with caplog.at_level("WARNING"):
        handler.patch()

    messages = [record.getMessage() for record in caplog.records]
    assert sleeps == [60]
    assert not any(message.startswith("round ") for message in messages)
    assert meta.jks_pushed == ["auth-a", "auth-b", "auth-c"]
    assert handler.backend.revisions == [11, 12]


def _record_sleeps_with_auth_c_not_ready_in_round_one(handler, monkeypatch):
    """auth-c is not Ready after the delay (so not listed in round 1) and Ready again at the listing of round 2;
    auth-b fails once, so round 2 happens. Returns the recorded sleeps."""
    meta = handler.meta_client
    meta.flaky["auth-b"] = 1

    def toggle_auth_c(sleep_number):
        if sleep_number == PUSH_DELAY_SLEEP:
            meta.not_ready.add("auth-c")
        elif sleep_number == FIRST_RETRY_SLEEP:
            meta.not_ready.discard("auth-c")

    return _record_sleeps(monkeypatch, toggle_auth_c)


def test_unlisted_pod_that_failed_is_pushed_when_listed_in_a_retry_round(handler, monkeypatch):
    """the round-1 attempt on the not-Ready auth-c fails after its backup was verified; round 2 lists it and
    completes the push"""
    handler.meta_client.flaky["auth-c"] = 1
    sleeps = _record_sleeps_with_auth_c_not_ready_in_round_one(handler, monkeypatch)

    handler.patch()

    assert handler.meta_client.files["auth-c"][handler.jks_path] == b"jks"
    assert sleeps == [60, 10]
    assert handler.backend.revisions == [11, 12]


def test_unlisted_pod_pushed_again_in_a_retry_round_reuses_its_original_backup(handler, monkeypatch):
    """the second push to auth-c reuses the backup of its first attempt instead of taking a new one"""
    meta = handler.meta_client
    jks = handler.jks_path
    meta.flaky["auth-c"] = 1
    _record_sleeps_with_auth_c_not_ready_in_round_one(handler, monkeypatch)
    backups_of_auth_c = []
    original_exec_cmd = meta.exec_cmd

    def exec_cmd(container, cmd):
        if container == "auth-c" and _is_copy(cmd, jks, f"{jks}.backup"):
            backups_of_auth_c.append(cmd)
        return original_exec_cmd(container, cmd)

    meta.exec_cmd = exec_cmd

    handler.patch()

    assert len(backups_of_auth_c) == 1


def test_unlisted_pod_updated_in_round_one_is_not_pushed_again_when_listed_later(handler, monkeypatch):
    """auth-c is updated in round 1 while not listed; round 2 (forced by auth-b) lists it but must not push again"""
    sleeps = _record_sleeps_with_auth_c_not_ready_in_round_one(handler, monkeypatch)

    handler.patch()

    assert handler.meta_client.jks_pushed.count("auth-c") == 1
    assert sleeps == [60, 10]


def test_failed_pod_no_longer_listed_is_not_retried_and_is_named_at_the_end(handler, monkeypatch, caplog):
    """auth-b fails in round 1 and is not Ready at the listing of round 2: no second attempt, final warning names it"""
    meta = handler.meta_client
    meta.flaky["auth-b"] = 1  # a second attempt would succeed

    def make_auth_b_not_ready(sleep_number):
        if sleep_number == FIRST_RETRY_SLEEP:
            meta.not_ready.add("auth-b")

    sleeps = _record_sleeps(monkeypatch, make_auth_b_not_ready)

    with caplog.at_level("WARNING"):
        handler.patch()

    assert "auth-b" not in meta.jks_pushed
    assert meta.files["auth-b"][handler.jks_path] == b"old-jks"
    assert sleeps == [60, 10]
    container_lines = _not_verified_container_lines(caplog)
    assert len(container_lines) == 1 and "auth-b" in container_lines[0]
    assert handler.backend.revisions == [11, 12]


LISTING_ERRORS = [
    pytest.param(GoneError("connection refused"), id="api-error"),
    pytest.param(AttributeError("'NoneType' object has no attribute 'items'"), id="attribute-error"),
]


@pytest.mark.parametrize("listing_error", LISTING_ERRORS)
def test_listing_failure_after_delay_still_pushes_every_known_pod(handler, monkeypatch, caplog, listing_error):
    """every listing after the delay raises: the job goes on, every container of the old list gets the new JKS once,
    and every remaining round lists again"""
    meta = handler.meta_client

    def fail_listing():
        raise listing_error

    def break_listing_after_delay(sleep_number):
        if sleep_number == PUSH_DELAY_SLEEP:
            meta.on_list = fail_listing

    sleeps = _record_sleeps(monkeypatch, break_listing_after_delay)

    with caplog.at_level("INFO"):
        handler.patch()  # must not raise

    messages = [record.getMessage() for record in caplog.records]
    assert meta.jks_pushed == ["auth-a", "auth-b", "auth-c"]
    assert handler.backend.revisions == [11, 12]
    # the delay, then one wait before each of the default 3 extra rounds, because every listing fails
    assert sleeps == [60, 10, 10, 10]
    assert sum(message.startswith("unable to list auth-server containers") for message in messages) == 4
    assert [message for message in messages if message.startswith("pushing")] == [
        f"pushing {handler.jks_path} once to auth-a (listed before the delay)",
        f"pushing {handler.jks_path} once to auth-b (listed before the delay)",
        f"pushing {handler.jks_path} once to auth-c (listed before the delay)",
    ]
    assert not any("but not now" in message for message in messages)


def test_listing_failure_in_retry_round_is_followed_by_another_round(handler, monkeypatch, caplog):
    """auth-b fails in round 1 and the listing of round 2 raises (not an empty listing): round 3 lists again and
    pushes to auth-b, so nothing is named as not verified and the reload runs"""
    meta = handler.meta_client
    meta.flaky["auth-b"] = 1

    def fail_listing():
        raise GoneError("connection refused")

    def break_listing_before_round_two(sleep_number):
        if sleep_number == FIRST_RETRY_SLEEP:
            meta.on_list = fail_listing
        elif sleep_number == FIRST_RETRY_SLEEP + 1:
            meta.on_list = None

    sleeps = _record_sleeps(monkeypatch, break_listing_before_round_two)

    with caplog.at_level("WARNING"):
        handler.patch()  # must not raise

    messages = [record.getMessage() for record in caplog.records]
    assert sleeps == [60, 10, 10]
    assert meta.files["auth-b"][handler.jks_path] == b"jks"
    assert any(
        message.startswith("round 2 of 4: listing failed or returned no container; next round in 10 seconds")
        for message in messages
    )
    assert _not_verified_container_lines(caplog) == []
    assert handler.backend.revisions == [11, 12]


def test_pod_added_during_delay_is_pushed_when_the_first_listing_after_the_delay_fails(handler, monkeypatch):
    """the listing of round 1 raises, so the pod added during the delay is unknown; a failed listing is a failed round,
    so round 2 lists again and pushes to it"""
    meta = handler.meta_client

    def fail_listing():
        raise GoneError("connection refused")

    def add_pod_and_break_listing(sleep_number):
        if sleep_number == PUSH_DELAY_SLEEP:
            meta.pods.append("auth-d")
            meta.files["auth-d"] = {handler.jks_path: b"old-jks"}
            meta.on_list = fail_listing
        elif sleep_number == FIRST_RETRY_SLEEP:
            meta.on_list = None

    sleeps = _record_sleeps(monkeypatch, add_pod_and_break_listing)

    handler.patch()

    assert meta.jks_pushed == ["auth-a", "auth-b", "auth-c", "auth-d"]
    assert sleeps == [60, 10]
    assert handler.backend.revisions == [11, 12]


def test_listing_failure_before_delay_stops_before_keys_are_rotated(handler, monkeypatch):
    """the listing before the delay stays unguarded, as on main: the job stops before persistence or secrets change"""
    meta = handler.meta_client

    def fail_listing():
        raise GoneError("connection refused")

    meta.on_list = fail_listing
    _skip_sleeps(monkeypatch)

    with pytest.raises(GoneError):
        handler.patch()

    assert handler.backend.revisions == []
    assert meta.jks_pushed == []


RETRY_OPTIONS = ["privkey-push-retries", "privkey-push-retry-interval"]


@pytest.mark.parametrize("option", RETRY_OPTIONS)
def test_invalid_retry_option_stops_patch_before_keys_are_rotated(handler, monkeypatch, caplog, option):
    """with a push delay, a value that is not an integer stops the job with an error before anything changes"""
    invalid_handler = _handler_with_options(handler, {"privkey-push-delay": "60", option: "three"})
    _skip_sleeps(monkeypatch)

    with caplog.at_level("ERROR"), pytest.raises(SystemExit) as exit_info:
        invalid_handler.patch()

    assert exit_info.value.code == 1
    assert invalid_handler.backend.revisions == []
    assert handler.meta_client.jks_pushed == []
    errors = [record.getMessage() for record in caplog.records if record.levelname == "ERROR"]
    assert any("privkey-push-retries" in message and "privkey-push-retry-interval" in message for message in errors)


@pytest.mark.parametrize("option", RETRY_OPTIONS)
def test_invalid_retry_option_is_ignored_without_push_delay(handler, monkeypatch, option):
    """the retry options are used only with a push delay; without one, an invalid value changes nothing"""
    other_handler = _handler_with_options(handler, {option: "three"})

    other_handler.patch()  # must not raise

    assert handler.meta_client.jks_pushed == ["auth-a", "auth-b", "auth-c"]
    assert other_handler.backend.revisions == [11]  # no delay: one bump, keys pushed before it


@pytest.mark.parametrize("value", ["abc", "", "1.5", None])
def test_to_non_negative_int_returns_zero_for_a_value_that_is_not_an_integer(value):
    """A retry option that is not an integer is stored as 0; patch() rejects the raw value separately."""
    assert certmanager.to_non_negative_int(value) == 0


@pytest.mark.parametrize("value, expected", [("3", True), ("-1", True), ("three", False), ("", False), (None, False)])
def test_is_integer_tells_whether_int_accepts_the_value(value, expected):
    """is_integer is True only for a value that int() accepts, including a negative number; None is not an integer."""
    assert certmanager.is_integer(value) is expected


# each retry option with its upper bound
BOUNDED_RETRY_OPTIONS = [
    pytest.param("privkey-push-retries", 5, id="retries"),
    pytest.param("privkey-push-retry-interval", 60, id="interval"),
]
# the same, with the waits of a job that has one failing pod while that option is at its bound
OPTIONS_AT_THEIR_MAXIMUM = [
    pytest.param("privkey-push-retries", 5, [60, 10], id="retries"),
    pytest.param("privkey-push-retry-interval", 60, [60, 60], id="interval"),
]


@pytest.mark.parametrize("option, maximum", BOUNDED_RETRY_OPTIONS)
def test_retry_option_above_the_maximum_stops_patch_before_keys_are_rotated(
    handler, monkeypatch, caplog, option, maximum,
):
    """with a push delay, a retry option one above its maximum stops the job with an error before anything changes"""
    too_big_handler = _handler_with_options(handler, {"privkey-push-delay": "60", option: str(maximum + 1)})
    _skip_sleeps(monkeypatch)

    with caplog.at_level("ERROR"), pytest.raises(SystemExit) as exit_info:
        too_big_handler.patch()

    errors = [record.getMessage() for record in caplog.records if record.levelname == "ERROR"]
    assert exit_info.value.code == 1
    assert too_big_handler.backend.revisions == []
    assert handler.meta_client.jks_pushed == []
    assert len(errors) == 1 and option in errors[0] and str(maximum + 1) in errors[0]


def test_both_retry_options_above_their_maximum_log_both_errors_retries_first(handler, monkeypatch, caplog):
    """when both options are too big, one run reports both problems (retries, then interval) and changes nothing"""
    options = {"privkey-push-delay": "60", "privkey-push-retries": "6", "privkey-push-retry-interval": "61"}
    too_big_handler = _handler_with_options(handler, options)
    _skip_sleeps(monkeypatch)

    with caplog.at_level("ERROR"), pytest.raises(SystemExit) as exit_info:
        too_big_handler.patch()

    errors = [record.getMessage() for record in caplog.records if record.levelname == "ERROR"]
    assert exit_info.value.code == 1
    assert too_big_handler.backend.revisions == []
    assert handler.meta_client.jks_pushed == []
    assert len(errors) == 2
    assert "privkey-push-retries" in errors[0] and errors[0].endswith("got 6")
    assert "privkey-push-retry-interval" in errors[1] and errors[1].endswith("got 61")


@pytest.mark.parametrize("option, maximum, sleeps_at_maximum", OPTIONS_AT_THEIR_MAXIMUM)
def test_retry_option_of_exactly_the_maximum_is_accepted(
    handler, monkeypatch, option, maximum, sleeps_at_maximum,
):
    """a retry option equal to its maximum is allowed: the job runs (auth-b fails once, so the extra round runs)"""
    options = {"privkey-push-delay": "60", option: str(maximum)}
    maximum_handler = _handler_with_options(handler, options)
    handler.meta_client.flaky["auth-b"] = 1
    sleeps = _record_sleeps(monkeypatch)

    maximum_handler.patch()

    assert sleeps == sleeps_at_maximum
    assert handler.meta_client.jks_pushed == ["auth-a", "auth-c", "auth-b"]
    assert maximum_handler.backend.revisions == [11, 12]


@pytest.mark.parametrize("option, maximum", BOUNDED_RETRY_OPTIONS)
def test_retry_option_above_the_maximum_is_ignored_without_push_delay(handler, monkeypatch, option, maximum):
    """the retry options are used only with a push delay; without one, a value above the maximum changes nothing"""
    other_handler = _handler_with_options(handler, {option: str(maximum + 1)})

    other_handler.patch()  # must not raise

    assert handler.meta_client.jks_pushed == ["auth-a", "auth-b", "auth-c"]
    assert other_handler.backend.revisions == [11]


@pytest.mark.parametrize(
    ("options", "expected_sleeps", "expected_pushed"),
    [
        pytest.param({"privkey-push-retries": "-1"}, [60], ["auth-a", "auth-c"], id="retries"),
        pytest.param(
            {"privkey-push-retries": "1", "privkey-push-retry-interval": "-5"}, [60, 0], ["auth-a", "auth-c", "auth-b"],
            id="retry-interval",
        ),
    ],
)
def test_negative_retry_options_count_as_zero(handler, monkeypatch, options, expected_sleeps, expected_pushed):
    """a negative number of retries means no extra round; a negative interval means no wait before the extra round
    (auth-b fails once, so it is pushed only if an extra round runs)"""
    negative_handler = _handler_with_options(handler, {"privkey-push-delay": "60", **options})
    handler.meta_client.flaky["auth-b"] = 1
    sleeps = _record_sleeps(monkeypatch)

    negative_handler.patch()

    assert sleeps == expected_sleeps
    assert handler.meta_client.jks_pushed == expected_pushed


def test_container_restarted_between_rounds_with_the_new_jks_counts_as_verified(handler, monkeypatch, caplog):
    """auth-b fails in round 1 and restarts: it loads the new JKS from the secret and its `.backup` is gone with its old
    file system; round 2 counts it as verified without a backup or a copy"""
    meta = handler.meta_client
    jks = handler.jks_path
    meta.flaky["auth-b"] = 1

    def restart_auth_b(sleep_number):
        if sleep_number == FIRST_RETRY_SLEEP:
            meta.files["auth-b"] = {jks: b"jks"}

    sleeps = _record_sleeps(monkeypatch, restart_auth_b)

    with caplog.at_level("INFO"):
        handler.patch()

    messages = [record.getMessage() for record in caplog.records]
    assert sleeps == [60, 10]
    assert meta.jks_pushed.count("auth-b") == 0
    assert _not_verified_container_lines(caplog) == []
    assert any("already holds the new JKS" in message and "auth-b" in message for message in messages)


def test_reload_runs_when_every_container_restarted_with_the_new_jks_after_failing(handler, monkeypatch, caplog):
    """every container fails in round 1 and restarts with the new JKS: all count as verified, so the reload runs"""
    meta = handler.meta_client
    jks = handler.jks_path
    for pod in meta.pods:
        meta.flaky[pod] = 1

    def restart_every_pod(sleep_number):
        if sleep_number == FIRST_RETRY_SLEEP:
            for pod in meta.pods:
                meta.files[pod] = {jks: b"jks"}

    _record_sleeps(monkeypatch, restart_every_pod)

    with caplog.at_level("WARNING"):
        handler.patch()

    messages = [record.getMessage() for record in caplog.records]
    assert handler.backend.revisions == [11, 12]
    assert not any("skipping reload" in message for message in messages)


def test_restored_jks_keeps_its_modification_time_from_before_the_rotation(handler, monkeypatch):
    """a failed push restores the previous JKS with its old modification time: jks_sync.should_sync_jks() pulls the
    new JKS only while the file is older than auth_key_rotated_at, so a restore that stamps "now" would hide it"""
    meta = handler.meta_client
    jks = handler.jks_path
    handler.privkey_push_retries = 0
    meta.partial.add("auth-a")
    _skip_sleeps(monkeypatch)

    handler.patch()

    assert meta.files["auth-a"][jks] == b"old-jks"
    assert meta.mtimes.get(("auth-a", jks), 0) == 0


def test_push_to_pending_returns_failed_and_verified_names_without_changing_updated_names(handler):
    """the names come back as (failed, verified) in order; a container in updated_names is skipped and the set is left
    as it was"""
    meta = handler.meta_client
    meta.flaky["auth-b"] = 1
    updated_names = {"auth-c"}
    containers = {name: name for name in ["auth-a", "auth-b", "auth-c"]}

    result = handler._push_jks_to_pending(handler.jks_path, containers, updated_names)

    assert result == (["auth-b"], ["auth-a"])
    assert updated_names == {"auth-c"}
    assert meta.jks_pushed == ["auth-a"]


def test_push_to_unlisted_returns_failed_and_verified_names_without_changing_updated_names(handler):
    """the containers known before the delay and not listed now get one push each; the names come back as (failed,
    verified) and the set is left as it was"""
    meta = handler.meta_client
    meta.flaky["auth-b"] = 1
    updated_names = set()

    result = handler._push_jks_to_unlisted(
        handler.jks_path, ["auth-a", "auth-b", "auth-c"], {"auth-a": "auth-a"}, updated_names, False,
    )

    assert result == (["auth-b"], ["auth-c"])
    assert updated_names == set()
    assert meta.jks_pushed == ["auth-c"]


def test_push_to_unlisted_does_nothing_when_every_known_container_is_listed(handler, caplog):
    """no known container is missing from the listing: nothing is pushed or logged and both lists are empty"""
    meta = handler.meta_client
    listed_containers = {name: name for name in ["auth-a", "auth-b", "auth-c"]}

    with caplog.at_level("INFO"):
        result = handler._push_jks_to_unlisted(
            handler.jks_path, ["auth-a", "auth-b", "auth-c"], listed_containers, set(), False,
        )

    assert result == ([], [])
    assert meta.jks_pushed == []
    assert not any("pushing" in record.getMessage() for record in caplog.records)


def test_list_auth_containers_returns_an_empty_dict_when_the_listing_raises(handler, caplog):
    """a failed listing is logged with its reason and gives an empty dict, not None"""
    def fail_listing():
        raise GoneError("connection refused")

    handler.meta_client.on_list = fail_listing

    with caplog.at_level("WARNING"):
        result = handler._list_auth_containers()

    assert result == {}
    assert [record.getMessage() for record in caplog.records] == [
        "unable to list auth-server containers; reason=connection refused",
    ]


def test_pod_ready_only_after_an_empty_listing_is_pushed_in_the_next_round(handler, monkeypatch, caplog):
    """the listing after the delay succeeds with no container (it does not raise): that round counts as failed, so
    round 2 lists again and pushes to the container that became Ready in the meantime. The test removes auth-a..c from
    the cluster, so the one push to each of them in round 1 fails (it is not recorded in jks_pushed, which holds
    successful copies only) and they are named as not verified at the end"""
    meta = handler.meta_client

    def empty_the_listing_then_add_auth_d(sleep_number):
        if sleep_number == PUSH_DELAY_SLEEP:
            meta.pods.clear()
        elif sleep_number == FIRST_RETRY_SLEEP:
            meta.pods.append("auth-d")
            meta.files["auth-d"] = {handler.jks_path: b"old-jks"}

    sleeps = _record_sleeps(monkeypatch, empty_the_listing_then_add_auth_d)

    with caplog.at_level("INFO"):
        handler.patch()

    messages = [record.getMessage() for record in caplog.records]
    assert [message for message in messages if message.startswith("pushing")] == [
        f"pushing {handler.jks_path} once to auth-a (listed before the delay)",
        f"pushing {handler.jks_path} once to auth-b (listed before the delay)",
        f"pushing {handler.jks_path} once to auth-c (listed before the delay)",
    ]
    for name in ["auth-a", "auth-b", "auth-c"]:
        assert f'unable to push {handler.jks_path} to {name}; reason=pods "{name}" not found' in messages
    assert [line.rsplit(" ", 1)[-1] for line in _not_verified_container_lines(caplog)] == [
        "auth-a", "auth-b", "auth-c",
    ]
    assert meta.jks_pushed == ["auth-d"]
    assert sleeps == [60, 10]
    assert handler.backend.revisions == [11, 12]
    assert "round 1 of 4: listing failed or returned no container; next round in 10 seconds" in messages


def test_each_container_without_the_new_jks_gets_its_own_warning(handler, monkeypatch, caplog):
    """two containers never verify: one short warning each in sorted order, then exactly one warning with the count"""
    meta = handler.meta_client
    handler.privkey_push_retries = 0
    meta.flaky["auth-c"] = 999
    meta.flaky["auth-b"] = 999
    _skip_sleeps(monkeypatch)

    with caplog.at_level("WARNING"):
        handler.patch()

    assert _not_verified_container_lines(caplog) == [
        f"new {handler.jks_path} not verified on auth-b",
        f"new {handler.jks_path} not verified on auth-c",
    ]
    counts = _not_verified_count_lines(caplog)
    assert len(counts) == 1
    assert counts[0].startswith(f"new {handler.jks_path} not verified on 2 container(s); until restarted")


def test_nothing_is_logged_as_not_verified_when_every_failed_container_verified_later(handler, monkeypatch, caplog):
    """a container that fails in round 1 and verifies in round 2 is not named: no container line and no count line"""
    handler.meta_client.flaky["auth-b"] = 1
    _skip_sleeps(monkeypatch)

    with caplog.at_level("WARNING"):
        handler.patch()

    assert handler.meta_client.jks_pushed.count("auth-b") == 1
    assert _not_verified_container_lines(caplog) == []
    assert _not_verified_count_lines(caplog) == []


# the reason text of the ApiException the Kubernetes client raised on a cluster when exec reached a pod that was gone
POD_GONE_HANDSHAKE_REASON = (
    "Handshake status 404 Not Found -+-+- {'audit-id': 'a1'} -+-+- "
    '{"message":"pods \\"auth-a\\" not found","code":404}'
)
POD_GONE_BODY = '{"message":"pods \\"auth-a\\" not found","code":404}'
POD_GONE_HANDSHAKE_ONE_LINE = f"(0) Reason: {POD_GONE_HANDSHAKE_REASON}"
POD_GONE_HTTP_ONE_LINE = (
    f"(404) Reason: Not Found HTTP response headers: {{'audit-id': 'a1'}} HTTP response body: {POD_GONE_BODY}"
)


def _pod_gone_handshake_error():
    """the ApiException of an exec or copy to a pod that is gone, as seen on a cluster; its str() has two lines"""
    return ApiException(status=0, reason=POD_GONE_HANDSHAKE_REASON)


def _pod_gone_http_error():
    """an ApiException with an HTTP status, headers and body; its str() has four lines"""
    error = ApiException(status=404, reason="Not Found")
    error.headers = {"audit-id": "a1"}
    error.body = POD_GONE_BODY
    return error


def test_push_failure_with_a_multi_line_kubernetes_error_is_logged_on_one_line(handler, caplog):
    """the push warning keeps the whole reason of a multi-line ApiException, on one line"""
    meta = handler.meta_client

    def copy_to_container(container, path):
        raise _pod_gone_handshake_error()

    meta.copy_to_container = copy_to_container

    with caplog.at_level("WARNING"):
        result = handler.push_jks_verified("auth-a", handler.jks_path)

    assert result is False
    messages = [record.getMessage() for record in caplog.records if record.getMessage().startswith("unable to push")]
    assert messages == [f"unable to push {handler.jks_path} to auth-a; reason={POD_GONE_HANDSHAKE_ONE_LINE}"]
    assert "\n" not in messages[0]


def test_restore_failure_with_a_multi_line_kubernetes_error_is_logged_on_one_line(handler, caplog):
    """the restore error keeps the whole reason of a multi-line ApiException, on one line"""
    meta = handler.meta_client
    jks = handler.jks_path
    original_exec_cmd = meta.exec_cmd

    def exec_cmd(container, cmd):
        if container == "auth-a" and _is_copy(cmd, f"{jks}.backup", jks):
            raise _pod_gone_handshake_error()
        return original_exec_cmd(container, cmd)

    meta.exec_cmd = exec_cmd

    with caplog.at_level("ERROR"):
        handler._restore_jks_backup("auth-a", jks)

    errors = [record.getMessage() for record in caplog.records if record.levelname == "ERROR"]
    assert errors == [
        f"unable to restore previous {jks} on auth-a; reason={POD_GONE_HANDSHAKE_ONE_LINE}; "
        "the container may have an incomplete keystore and should be restarted",
    ]
    assert "\n" not in errors[0]


def test_listing_failure_with_a_multi_line_kubernetes_error_is_logged_on_one_line(handler, caplog):
    """the listing warning keeps the whole reason of a four-line ApiException (status, headers, body), on one line"""
    def fail_listing():
        raise _pod_gone_http_error()

    handler.meta_client.on_list = fail_listing

    with caplog.at_level("WARNING"):
        result = handler._list_auth_containers()

    assert result == {}
    messages = [record.getMessage() for record in caplog.records]
    assert messages == [f"unable to list auth-server containers; reason={POD_GONE_HTTP_ONE_LINE}"]
    assert "\n" not in messages[0]


NOT_A_JSON_OBJECT = "jansConfDyn is not a JSON object with at least one field"


@pytest.fixture
def handler_with_default_jwks_uri(handler, monkeypatch):
    """the handler with the real has_ext_jwks_uri and the default JWKS URI of hostname "x" stored"""
    monkeypatch.setattr(certmanager, "has_ext_jwks_uri", REAL_HAS_EXT_JWKS_URI)
    handler.backend.conf_dyn_text = json.dumps(
        {"keyRegenerationEnabled": False, "idTokenLifetime": 3600, "jwksUri": "https://x/jans-auth/restv1/jwks"},
    )
    return handler


def _error_messages(caplog):
    return [record.getMessage() for record in caplog.records if record.levelname == "ERROR"]


class FakeKVWithValues(FakeKV):
    """FakeKV that returns the given values for some keys and the placeholder "x" for all others"""

    def __init__(self, values):
        self.values = values

    def get(self, key, default=None):
        return self.values.get(key, "x")


PUSHED_KEYSTORE_FILE = "/etc/certs/pushed-auth-keys.jks"
PUSHED_KEYSTORE_SECRET = "pushed-secret"
EDITED_KEYSTORE_FIELDS = {
    "keyStoreFile": "/etc/certs/other.jks", "keyStoreSecret": "other-secret", "webKeysStorage": "pkcs11",
}


def _build_the_jks_with(handler, monkeypatch, keystore_file, keystore_secret):
    """the handler builds the JKS with this file name (config auth_openid_jks_fn) and secret (auth_openid_jks_pass)"""
    monkeypatch.setattr(handler.manager, "secret", FakeKVWithValues({"auth_openid_jks_pass": keystore_secret}))
    monkeypatch.setattr(handler.manager, "config", FakeKVWithValues({"auth_openid_jks_fn": keystore_file}))


def _edit_config_during_the_push_delay(monkeypatch, backend, **fields):
    """an admin changes ``fields`` of jansConfDyn while the job waits for the push delay"""
    def edit_config(sleep_number):
        if sleep_number == PUSH_DELAY_SLEEP:
            backend.edit_conf_dyn(**fields)

    _record_sleeps(monkeypatch, edit_config)


def _keystore_change_warnings(caplog):
    """the WARNING messages that name keystore fields changed while the push was delayed or retried"""
    return [
        record.getMessage() for record in caplog.records
        if record.levelname == "WARNING"
        and "changed while the private key push was delayed or retried" in record.getMessage()
    ]


def _changed_keystore_warning(names, jks):
    """the exact WARNING text of build_conf_dynamic_with_pushed_jks_fields for the changed ``names``"""
    return (
        f"{names} of jans-auth config changed while the private key push was delayed or retried; "
        f"restoring the values {jks} was built with"
    )


@pytest.mark.parametrize("stored_as_dict", [False, True], ids=["text", "dict"])
def test_config_edits_made_during_the_push_delay_and_a_retry_wait_are_kept_by_the_reload(
    handler, monkeypatch, stored_as_dict,
):
    """an admin edits jansConfDyn during the delay and during a retry wait, and jansRevision is raised during the
    delay: the reload changes only the strategy and writes the fresh jansRevision + 1"""
    backend = handler.backend
    backend.conf_dyn_as_dict = stored_as_dict
    handler.key_strategy = "OLDER"
    handler.meta_client.flaky["auth-b"] = 1

    def edit_config(sleep_number):
        if sleep_number == PUSH_DELAY_SLEEP:
            backend.edit_conf_dyn(idTokenLifetime=7200)
            backend.revision_raised_by_others = 1
        elif sleep_number == FIRST_RETRY_SLEEP:
            backend.edit_conf_dyn(accessTokenLifetime=600)

    _record_sleeps(monkeypatch, edit_config)

    handler.patch()

    assert backend.revisions == [11, 13]
    assert backend.written_conf_dyns[0]["keySelectionStrategy"] == "OLDER"
    assert backend.written_conf_dyns[1]["keySelectionStrategy"] == "NEWER"
    assert backend.written_conf_dyns[1]["idTokenLifetime"] == 7200
    assert backend.written_conf_dyns[1]["accessTokenLifetime"] == 600
    assert backend.written_keys[1] == backend.written_keys[0] == {"keys": []}


@pytest.mark.parametrize(
    ("unreadable", "reason"),
    [
        pytest.param(None, "the JSON object must be str, bytes or bytearray, not NoneType", id="null"),
        pytest.param(
            "{not json", "Expecting property name enclosed in double quotes: line 1 column 2 (char 1)",
            id="invalid-json",
        ),
        pytest.param("{}", NOT_A_JSON_OBJECT, id="empty-object"),
        pytest.param("[1]", NOT_A_JSON_OBJECT, id="json-list"),
    ],
)
def test_reload_restores_the_copy_from_before_the_delay_when_jans_conf_dyn_is_unreadable(
    handler, monkeypatch, caplog, unreadable, reason,
):
    """jansConfDyn is unreadable after the delay: the copy from before it is written back, with one error"""
    backend = handler.backend
    handler.key_strategy = "OLDER"
    _build_the_jks_with(handler, monkeypatch, PUSHED_KEYSTORE_FILE, PUSHED_KEYSTORE_SECRET)

    def make_config_unreadable(sleep_number):
        if sleep_number == PUSH_DELAY_SLEEP:
            backend.conf_dyn_text = unreadable

    _record_sleeps(monkeypatch, make_config_unreadable)

    with caplog.at_level("WARNING"):
        handler.patch()

    assert backend.revisions == [11, 12]
    assert backend.written_conf_dyns[1] == {**backend.written_conf_dyns[0], "keySelectionStrategy": "NEWER"}
    assert backend.written_conf_dyns[1]["keyStoreFile"] == PUSHED_KEYSTORE_FILE
    assert backend.written_conf_dyns[1]["keyStoreSecret"] == PUSHED_KEYSTORE_SECRET
    assert backend.written_conf_dyns[1]["webKeysStorage"] == "keystore"
    assert _keystore_change_warnings(caplog) == []
    assert _error_messages(caplog) == [
        f"Unable to read jansConfDyn of jans-auth config after pushing {handler.jks_path}; reason={reason}; "
        "writing back the copy from before the private key push delay, "
        "so any change made to jansConfDyn since then is lost"
    ]


# A decoded non-dict value from a JSON column (json-list-from-json-column) gives TypeError: it is not text,
# so json.loads rejects it.
UNREADABLE_JANS_CONF_DYN = [
    pytest.param(None, False, TypeError, "the JSON object must be str, bytes or bytearray, not NoneType", id="null"),
    pytest.param("", False, json.JSONDecodeError, "Expecting value: line 1 column 1 (char 0)", id="empty-text"),
    pytest.param(
        "{not json", False, json.JSONDecodeError,
        "Expecting property name enclosed in double quotes: line 1 column 2 (char 1)", id="invalid-json",
    ),
    pytest.param("[1]", False, ValueError, NOT_A_JSON_OBJECT, id="json-list"),
    pytest.param("5", False, ValueError, NOT_A_JSON_OBJECT, id="json-number"),
    pytest.param('"text"', False, ValueError, NOT_A_JSON_OBJECT, id="json-string"),
    pytest.param("{}", False, ValueError, NOT_A_JSON_OBJECT, id="empty-object"),
    pytest.param("{}", True, ValueError, NOT_A_JSON_OBJECT, id="empty-object-from-json-column"),
    pytest.param(
        "[1]", True, TypeError, "the JSON object must be str, bytes or bytearray, not list",
        id="json-list-from-json-column",
    ),
]


@pytest.mark.parametrize("method", ["patch", "prune"])
@pytest.mark.parametrize(("stored", "stored_as_dict", "error_type", "message"), UNREADABLE_JANS_CONF_DYN)
def test_unreadable_jans_conf_dyn_stops_patch_and_prune_before_anything_is_written(
    handler, tmp_path, method, stored, stored_as_dict, error_type, message,
):
    """the read is not caught: the job fails with the helper's error, before any config, file or container write"""
    backend = handler.backend
    backend.conf_dyn_text = stored
    backend.conf_dyn_as_dict = stored_as_dict
    files_before = {path.name: path.read_bytes() for path in tmp_path.iterdir()}

    with pytest.raises(error_type) as raised:
        getattr(handler, method)()

    # exact type, because JSONDecodeError is also a ValueError and raises() alone would not tell it from the
    # helper's own error
    assert type(raised.value) is error_type
    assert str(raised.value) == message
    assert backend.revisions == []
    assert handler.meta_client.clock == 0
    assert {path.name: path.read_bytes() for path in tmp_path.iterdir()} == files_before


@pytest.mark.parametrize("stored_as_dict", [pytest.param(False, id="text"), pytest.param(True, id="dict")])
def test_prune_reads_jans_conf_dyn_stored_as_text_or_as_a_dict_and_writes_it_back(
    handler, monkeypatch, stored_as_dict,
):
    """both forms of a valid jansConfDyn are read by prune(), which then writes the config once"""
    backend = handler.backend
    backend.conf_dyn_as_dict = stored_as_dict
    # prune() writes the stored JKS to a local file first; FakeKV has no file to write
    monkeypatch.setattr(handler.manager.secret, "to_file", lambda *args, **kwargs: None, raising=False)

    handler.prune()

    assert backend.revisions == [11]
    assert backend.written_conf_dyns == [{
        "keyRegenerationEnabled": False,
        "idTokenLifetime": 3600,
        "webKeysStorage": "keystore",
        "keyStoreSecret": "x",
        "keyAlgsAllowedForGeneration": handler.allowed_key_algs,
        "keyStoreFile": "x",
        "jwksUri": "https://x/jans-auth/restv1/jwks",
    }]
    assert backend.written_keys == [{"keys": []}]
    assert handler.meta_client.jks_pushed == ["auth-a", "auth-b", "auth-c"]


def test_reload_keeps_the_config_when_jwks_uri_was_removed_during_the_push_delay(
    handler_with_default_jwks_uri, monkeypatch,
):
    """a stored jansConfDyn without jwksUri counts as no external JWKS: the second write still happens"""
    handler = handler_with_default_jwks_uri
    backend = handler.backend

    def remove_jwks_uri(sleep_number):
        if sleep_number == PUSH_DELAY_SLEEP:
            backend.conf_dyn_text = json.dumps({"keyRegenerationEnabled": False, "idTokenLifetime": 7200})

    _record_sleeps(monkeypatch, remove_jwks_uri)

    handler.patch()

    assert backend.revisions == [11, 12]
    assert backend.written_conf_dyns[1] == {
        "keyRegenerationEnabled": False, "idTokenLifetime": 7200, "keySelectionStrategy": "NEWER",
        # what patch() wrote with the JKS it pushed; FakeKV returns "x" for every secret and config value
        "keyStoreFile": "x", "keyStoreSecret": "x", "webKeysStorage": "keystore",
    }


@pytest.mark.parametrize("stored_as_dict", [False, True], ids=["text", "dict"])
def test_keystore_fields_edited_during_the_push_delay_are_written_back_as_the_pushed_jks_needs_them(
    handler, monkeypatch, caplog, stored_as_dict,
):
    """keyStoreFile, keyStoreSecret and webKeysStorage describe the JKS that was pushed, so an edit of them during the
    delay is not kept (each gets its own value, so a swapped mapping fails); an unrelated edit is kept. One warning
    names the three fields, never a value"""
    backend = handler.backend
    backend.conf_dyn_as_dict = stored_as_dict
    _build_the_jks_with(handler, monkeypatch, PUSHED_KEYSTORE_FILE, PUSHED_KEYSTORE_SECRET)
    _edit_config_during_the_push_delay(monkeypatch, backend, idTokenLifetime=7200, **EDITED_KEYSTORE_FIELDS)

    with caplog.at_level("INFO"):
        handler.patch()

    first_write, second_write = backend.written_conf_dyns
    assert first_write["keyStoreFile"] == PUSHED_KEYSTORE_FILE
    assert second_write["keyStoreFile"] == PUSHED_KEYSTORE_FILE
    assert second_write["keyStoreSecret"] == PUSHED_KEYSTORE_SECRET
    assert second_write["webKeysStorage"] == "keystore"
    assert second_write["idTokenLifetime"] == 7200
    assert _keystore_change_warnings(caplog) == [
        _changed_keystore_warning("keyStoreFile, keyStoreSecret, webKeysStorage", handler.jks_path),
    ]
    log_text = " ".join(record.getMessage() for record in caplog.records)
    for secret in (PUSHED_KEYSTORE_SECRET, EDITED_KEYSTORE_FIELDS["keyStoreSecret"]):
        assert secret not in log_text


@pytest.mark.parametrize("field", list(EDITED_KEYSTORE_FIELDS))
def test_warning_names_only_the_keystore_field_edited_during_the_push_delay(handler, monkeypatch, caplog, field):
    """one edited field: it is set back and it is the only name in the warning"""
    backend = handler.backend
    _build_the_jks_with(handler, monkeypatch, PUSHED_KEYSTORE_FILE, PUSHED_KEYSTORE_SECRET)
    _edit_config_during_the_push_delay(monkeypatch, backend, **{field: EDITED_KEYSTORE_FIELDS[field]})

    with caplog.at_level("WARNING"):
        handler.patch()

    first_write, second_write = backend.written_conf_dyns
    assert {name: second_write[name] for name in EDITED_KEYSTORE_FIELDS} == {
        name: first_write[name] for name in EDITED_KEYSTORE_FIELDS
    }
    assert _keystore_change_warnings(caplog) == [_changed_keystore_warning(field, handler.jks_path)]


def test_no_keystore_warning_when_only_an_unrelated_field_was_edited_during_the_push_delay(
    handler, monkeypatch, caplog,
):
    """an edit of a field that is not a keystore field is kept silently"""
    backend = handler.backend
    _build_the_jks_with(handler, monkeypatch, PUSHED_KEYSTORE_FILE, PUSHED_KEYSTORE_SECRET)
    _edit_config_during_the_push_delay(monkeypatch, backend, idTokenLifetime=7200)

    with caplog.at_level("WARNING"):
        handler.patch()

    assert backend.written_conf_dyns[1]["idTokenLifetime"] == 7200
    assert _keystore_change_warnings(caplog) == []


@pytest.mark.parametrize("edited_during_delay", [False, True], ids=["not_edited", "edited"])
def test_keystore_file_name_of_none_is_written_back_and_warned_only_when_edited(
    handler, monkeypatch, caplog, edited_during_delay,
):
    """auth_openid_jks_fn is not set: keyStoreFile is None in both writes and nothing raises; it is warned about
    only when an admin set keyStoreFile during the delay"""
    backend = handler.backend
    _build_the_jks_with(handler, monkeypatch, None, PUSHED_KEYSTORE_SECRET)
    if edited_during_delay:
        _edit_config_during_the_push_delay(monkeypatch, backend, keyStoreFile="/etc/certs/other.jks")
    else:
        _skip_sleeps(monkeypatch)

    with caplog.at_level("WARNING"):
        handler.patch()  # must not raise

    first_write, second_write = backend.written_conf_dyns
    assert first_write["keyStoreFile"] is None
    assert "keyStoreFile" in second_write and second_write["keyStoreFile"] is None
    assert second_write["keyStoreSecret"] == PUSHED_KEYSTORE_SECRET
    assert backend.revisions == [11, 12]
    expected_warnings = [_changed_keystore_warning("keyStoreFile", handler.jks_path)] if edited_during_delay else []
    assert _keystore_change_warnings(caplog) == expected_warnings


def _read_jans_revision_as_after_the_push_delay(monkeypatch, backend, revision):
    """from the end of the push delay on, the stored jansRevision reads as ``revision``"""
    real_get_auth_config = backend.get_auth_config

    def get_config_with_revision():
        return {**real_get_auth_config(), "jansRevision": revision}

    def change_revision(sleep_number):
        if sleep_number == PUSH_DELAY_SLEEP:
            monkeypatch.setattr(backend, "get_auth_config", get_config_with_revision)

    _record_sleeps(monkeypatch, change_revision)


@pytest.mark.parametrize("revision", [None, "abc", "", "1.5"], ids=["null", "not-an-integer", "empty", "decimal"])
def test_reload_is_skipped_with_an_error_when_jans_revision_is_not_an_integer_after_the_push(
    handler, monkeypatch, caplog, revision,
):
    """jansRevision is NULL or not an integer after the delay: nothing is written and one error says the reload is
    skipped; the stable parts of the message are checked, not the text of Python's int() error"""
    backend = handler.backend
    _read_jans_revision_as_after_the_push_delay(monkeypatch, backend, revision)

    with caplog.at_level("INFO"):
        handler.patch()  # must not raise

    assert handler.meta_client.jks_pushed == ["auth-a", "auth-b", "auth-c"]
    assert backend.revisions == [11]
    errors = _error_messages(caplog)
    assert len(errors) == 1
    assert errors[0].startswith(
        f"Unable to read jansRevision of jans-auth config after pushing {handler.jks_path}; reason="
    )
    assert errors[0].endswith(
        "; the new keys are already pushed, but the reload is skipped, "
        "so keySelectionStrategy is not changed to NEWER"
    )
    assert not any("Unable to get public keys" in record.getMessage() for record in caplog.records)


def test_reload_runs_when_jans_revision_is_a_numeric_string_after_the_push(handler, monkeypatch, caplog):
    """a jansRevision stored as text that int() accepts is not an error: the reload writes it plus one"""
    backend = handler.backend
    _read_jans_revision_as_after_the_push_delay(monkeypatch, backend, "11")

    with caplog.at_level("ERROR"):
        handler.patch()

    assert backend.revisions == [11, 12]
    assert _error_messages(caplog) == []


def test_failed_second_write_is_logged_as_an_error(handler, monkeypatch, caplog):
    """modify_auth_config returns False for the write that sets the strategy: one error says it is not changed"""
    handler.backend.failing_write = 2
    _skip_sleeps(monkeypatch)

    with caplog.at_level("ERROR"):
        handler.patch()

    assert handler.backend.revisions == [11, 12]
    assert _error_messages(caplog) == [
        f"Unable to modify jans-auth config after pushing {handler.jks_path}; "
        "keySelectionStrategy is not changed to NEWER",
    ]


def test_reload_is_skipped_with_an_error_when_the_config_row_is_missing_after_the_push(
    handler, monkeypatch, caplog,
):
    """the config row is gone after the push: nothing is written and one error says the reload is skipped"""
    backend = handler.backend

    def delete_row(sleep_number):
        if sleep_number == PUSH_DELAY_SLEEP:
            backend.row_exists = False

    _record_sleeps(monkeypatch, delete_row)

    with caplog.at_level("ERROR"):
        handler.patch()  # must not raise

    assert handler.meta_client.jks_pushed == ["auth-a", "auth-b", "auth-c"]
    assert backend.revisions == [11]
    assert _error_messages(caplog) == [
        f"Unable to find jans-auth config after pushing {handler.jks_path}; skipping reload, "
        "keySelectionStrategy is not changed to NEWER",
    ]


@pytest.mark.parametrize(
    ("edit", "warning"),
    [
        pytest.param(
            {"keyRegenerationEnabled": True},
            "keyRegenerationEnabled config was set to true since the private key push delay started; "
            "skipping reload of {jks} to avoid conflict with builtin key rotation feature in jans-auth",
            id="key-regeneration-enabled",
        ),
        pytest.param(
            {"jwksUri": "https://external.example/jwks"},
            "Found external JWKS URI at https://external.example/jwks; "
            "skipping proccess to avoid conflict with builtin key rotation feature in jans-auth",
            id="external-jwks-uri",
        ),
    ],
)
def test_reload_is_skipped_when_key_rotation_was_handed_over_during_the_push_delay(
    handler_with_default_jwks_uri, monkeypatch, caplog, edit, warning,
):
    """key rotation is handed to jans-auth or to an external JWKS URI during the delay: no second write, one warning"""
    handler = handler_with_default_jwks_uri
    backend = handler.backend

    def hand_over_rotation(sleep_number):
        if sleep_number == PUSH_DELAY_SLEEP:
            backend.edit_conf_dyn(**edit)

    _record_sleeps(monkeypatch, hand_over_rotation)

    with caplog.at_level("WARNING"):
        handler.patch()

    messages = [record.getMessage() for record in caplog.records]
    assert backend.revisions == [11]
    assert json.loads(backend.conf_dyn_text).items() >= edit.items()
    assert messages == [warning.format(jks=handler.jks_path)]
