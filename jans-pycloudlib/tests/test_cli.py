import pytest
from click.testing import CliRunner


@pytest.fixture()
def valid_pw_file(tmp_path):
    pw_file = tmp_path / "password.txt"
    pw_file.write_text("fHL54sT5qHk=")
    yield pw_file


@pytest.fixture()
def invalid_pw_file(tmp_path):
    pw_file = tmp_path / "password.txt"
    pw_file.write_text("4rl2tJEQFkY")
    yield pw_file


@pytest.fixture()
def valid_salt_file(tmp_path):
    salt_file = tmp_path / "salt.txt"
    salt_file.write_text("7MEDWVFAG3DmakHRyjMqp5EE")
    yield salt_file


def test_encoding_decode_file_salt_literal(valid_pw_file, valid_salt_file):
    from jans.pycloudlib.cli.encoding import decode_file

    salt = valid_salt_file.read_text()
    result = CliRunner().invoke(
        decode_file,
        [str(valid_pw_file), "--salt-literal", salt]
    )
    assert result.exit_code == 0
    assert result.output.strip() == "secret"


def test_encoding_decode_file_salt_file(valid_pw_file, valid_salt_file):
    from jans.pycloudlib.cli.encoding import decode_file

    result = CliRunner().invoke(
        decode_file,
        [str(valid_pw_file), "--salt-file", str(valid_salt_file)]
    )
    assert result.exit_code == 0
    assert result.output.strip() == "secret"


def test_encoding_decode_file_salt(monkeypatch, gmanager, valid_pw_file):
    from jans.pycloudlib.cli.encoding import decode_file

    monkeypatch.setattr(
        "jans.pycloudlib.manager.Manager",
        lambda: gmanager,
    )

    result = CliRunner().invoke(decode_file, [str(valid_pw_file)])
    assert result.exit_code == 0
    assert result.output.strip() == "secret"


def test_encoding_decode_file_no_salt(monkeypatch, gmanager, valid_pw_file):
    from jans.pycloudlib.cli.encoding import decode_file

    monkeypatch.setattr(
        "jans.pycloudlib.manager.get_manager",
        lambda: gmanager,
    )

    monkeypatch.setattr(
        "hvac.Client.is_authenticated",
        lambda _: True,
    )

    result = CliRunner().invoke(decode_file, [str(valid_pw_file)])
    assert result.exit_code == 1
    assert "Aborted" in result.output.strip()


def test_encoding_decode_file_value_error(monkeypatch, invalid_pw_file, valid_salt_file):
    from jans.pycloudlib.cli.encoding import decode_file

    result = CliRunner().invoke(
        decode_file,
        [str(invalid_pw_file), "--salt-file", str(valid_salt_file)]
    )
    assert result.exit_code == 1
    assert "Error:" in result.output.strip()


def test_encoding_decode_string_salt_literal(valid_pw_file, valid_salt_file):
    from jans.pycloudlib.cli.encoding import decode_string

    salt = valid_salt_file.read_text()
    enc_pw = valid_pw_file.read_text()
    result = CliRunner().invoke(
        decode_string,
        [enc_pw, "--salt-literal", salt],
    )
    assert result.exit_code == 0
    assert result.output.strip() == "secret"


def test_encoding_decode_string_salt_file(valid_pw_file, valid_salt_file):
    from jans.pycloudlib.cli.encoding import decode_string

    enc_pw = valid_pw_file.read_text()
    result = CliRunner().invoke(
        decode_string,
        [enc_pw, "--salt-file", str(valid_salt_file)],
    )
    assert result.exit_code == 0
    assert result.output.strip() == "secret"


def test_encoding_decode_string_salt(monkeypatch, gmanager, valid_pw_file):
    from jans.pycloudlib.cli.encoding import decode_string

    monkeypatch.setattr(
        "jans.pycloudlib.manager.Manager",
        lambda: gmanager,
    )

    enc_pw = valid_pw_file.read_text()
    result = CliRunner().invoke(decode_string, [enc_pw])
    assert result.exit_code == 0
    assert result.output.strip() == "secret"


def test_encoding_decode_string_no_salt(monkeypatch, gmanager, valid_pw_file):
    from jans.pycloudlib.cli.encoding import decode_string

    monkeypatch.setattr(
        "jans.pycloudlib.manager.get_manager",
        lambda: gmanager,
    )

    monkeypatch.setattr(
        "hvac.Client.is_authenticated",
        lambda _: True,
    )

    enc_pw = valid_pw_file.read_text()
    result = CliRunner().invoke(decode_string, [enc_pw])
    assert result.exit_code == 1
    assert "Aborted" in result.output.strip()


def test_encoding_decode_string_value_error(invalid_pw_file, valid_salt_file):
    from jans.pycloudlib.cli.encoding import decode_string

    result = CliRunner().invoke(
        decode_string,
        [str(invalid_pw_file), "--salt-file", str(valid_salt_file)]
    )
    assert result.exit_code == 1
    assert "Error:" in result.output.strip()
