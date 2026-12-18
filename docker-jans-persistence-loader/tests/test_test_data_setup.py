"""Tests of the custom test column types of ``scripts/test_data_setup.py``.

Run from ``docker-jans-persistence-loader/``: ``pytest tests``.
"""
from types import SimpleNamespace

import pytest

import test_data_setup

GENERALIZED_TIME = "1.3.6.1.4.1.1466.115.121.1.24"
DIRECTORY_STRING = "1.3.6.1.4.1.1466.115.121.1.15"


def make_loader(dialect, sql_data_types):
    loader = object.__new__(test_data_setup.TestDataLoader)
    loader.client = SimpleNamespace(
        dialect=dialect,
        sql_data_types=sql_data_types,
        sql_data_types_mapping={
            GENERALIZED_TIME: {"mysql": {"type": "DATETIME(3)"}, "pgsql": {"type": "TIMESTAMP"}},
            DIRECTORY_STRING: {"mysql": {"type": "VARCHAR", "size": 64}},
        },
    )
    return loader


@pytest.mark.parametrize("dialect, expected", [("mysql", "JSON"), ("pgsql", "JSONB")])
def test_sql_data_types_override_syntax(dialect, expected):
    loader = make_loader(dialect, {"scimCustomSecond": {"mysql": {"type": "JSON"}, "pgsql": {"type": "JSONB"}}})

    assert loader._resolve_column_type("scimCustomSecond", GENERALIZED_TIME, "jansPerson") == expected


def test_table_specific_override_with_size():
    loader = make_loader("mysql", {"jansPerson:attr": {"mysql": {"type": "VARCHAR", "size": 10}}})

    assert loader._resolve_column_type("attr", DIRECTORY_STRING, "jansPerson") == "VARCHAR(10)"


@pytest.mark.parametrize("dialect, expected", [("mysql", "DATETIME(3)"), ("pgsql", "TIMESTAMP")])
def test_falls_back_to_syntax(dialect, expected):
    loader = make_loader(dialect, {})

    assert loader._resolve_column_type("scimCustomOther", GENERALIZED_TIME, "jansPerson") == expected
