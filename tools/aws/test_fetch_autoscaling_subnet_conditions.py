#!/usr/bin/env python3
"""Tests for fetch_autoscaling_subnet_conditions.py, on pages in the Service Authorization Reference's and the Auto
Scaling API reference's markup."""
from __future__ import annotations

import pytest

import fetch_autoscaling_subnet_conditions as f

SAID = "A comma-separated list of subnet IDs for a virtual private cloud (VPC)."


def key_row(kind: str = "ArrayOfString") -> str:
    return (f'<tr><td><p><a>{f.KEY}</a></p></td><td><p>Filters access based on the identifier of a VPC zone</p></td>'
            f'<td><p>{kind}</p></td></tr>')


def action_row(action: str, keys: tuple[str, ...]) -> str:
    listed = "".join(f"<p><a>{key}</a></p>" for key in keys)
    return (f'<tr><td><p><a>{action}</a></p></td><td><p>Grants permission</p></td><td><p>autoScalingGroup*</p></td>'
            f'<td>{listed}</td><td><p>Write</p></td></tr>')


def reference(kind: str = "ArrayOfString", granted: tuple[str, ...] = tuple(f.OPERATIONS)) -> str:
    actions = "".join(action_row(operation, (f.KEY,) if operation in granted else ()) for operation in f.OPERATIONS)
    return f"<table>{key_row(kind)}</table><table>{actions}</table>"


def pages(reference_page: str | None = None, **changed: str) -> dict[str, str]:
    given = {f.PAGE: reference() if reference_page is None else reference_page}
    given.update({url: f"<p>VPCZoneIdentifier {SAID} Type: String</p>" for url in f.OPERATIONS.values()})
    given.update(changed)
    return given


def built(**kwargs) -> dict:
    return f.build(pages(**kwargs).__getitem__)


def test_the_key_is_read_from_the_string_member_of_both_operations_split_on_commas():
    entry = built()["keys"][0]
    assert entry["key"] == f.KEY
    assert entry["request"] == {operation: {"paths": [f.MEMBER], "separator": ","} for operation in f.OPERATIONS}


def test_a_key_that_is_no_longer_an_array_of_strings_is_refused():
    with pytest.raises(ValueError, match="no longer gives"):
        built(reference_page=reference(kind="String"))


def test_an_operation_that_no_longer_takes_the_key_is_refused():
    with pytest.raises(ValueError, match="gives UpdateAutoScalingGroup no"):
        built(reference_page=reference(granted=("CreateAutoScalingGroup",)))


def test_a_page_that_no_longer_says_the_member_is_comma_separated_is_refused():
    url = f.OPERATIONS["CreateAutoScalingGroup"]
    with pytest.raises(ValueError, match="no longer documents"):
        built(**{url: "<p>VPCZoneIdentifier A list of subnet IDs, one per line.</p>"})
