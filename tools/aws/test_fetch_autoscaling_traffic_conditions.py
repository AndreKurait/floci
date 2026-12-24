#!/usr/bin/env python3
"""Tests for fetch_autoscaling_traffic_conditions.py, on pages in the Service Authorization Reference's and the Auto
Scaling API reference's markup."""
from __future__ import annotations

import pytest

import fetch_autoscaling_traffic_conditions as f

OPERATIONS = tuple(f.OPERATIONS)


def key_row(said: str = "Filters access based on the identifiers of the traffic sources",
            kind: str = "ArrayOfString") -> str:
    return (f'<tr><td><p><a>{f.KEY}</a></p></td><td><p>{said}</p></td><td><p>{kind}</p></td></tr>')


def action_row(action: str, keys: tuple[str, ...]) -> str:
    listed = "".join(f"<p><a>{key}</a></p>" for key in keys)
    return (f'<tr><td><p><a>{action}</a></p></td><td><p>Grants permission</p></td><td><p>autoScalingGroup*</p></td>'
            f'<td>{listed}</td><td><p>Write</p></td></tr>')


def reference(kind: str = "ArrayOfString", granted: tuple[str, ...] = OPERATIONS) -> str:
    actions = "".join(action_row(operation, (f.KEY,) if operation in granted else ()) for operation in OPERATIONS)
    return f"<table>{key_row(kind=kind)}</table><table>{actions}</table>"


IDENTIFIER = "<p>Identifier Identifies the traffic source. For Application Load Balancers.</p>"


def operation_page(operation: str, member: str = f.MEMBER) -> str:
    return f"<p>{operation} ... {member}.member.N The list of traffic sources to attach.</p>"


def pages(reference_page: str | None = None, **changed: str) -> dict[str, str]:
    given = {f.PAGE: reference() if reference_page is None else reference_page, f.IDENTIFIER: IDENTIFIER}
    given.update({url: operation_page(name) for name, url in f.OPERATIONS.items()})
    given.update(changed)
    return given


def built(**kwargs) -> dict:
    return f.build(pages(**kwargs).__getitem__)


def test_the_key_is_read_for_the_three_operations_by_each_structures_identifier():
    entry = built()["keys"][0]
    assert entry["key"] == f.KEY
    assert entry["request"] == {operation: {"paths": [f.PATH]} for operation in OPERATIONS}
    assert entry["row"] == "Filters access based on the identifiers of the traffic sources"
    assert entry["sentence"] == "Identifies the traffic source."


def test_a_key_that_is_no_longer_an_array_of_strings_is_refused():
    with pytest.raises(ValueError, match="no longer gives"):
        built(reference_page=reference(kind="String"))


def test_an_operation_that_no_longer_takes_the_key_is_refused():
    with pytest.raises(ValueError, match="gives DetachTrafficSources no"):
        built(reference_page=reference(granted=("AttachTrafficSources", "CreateAutoScalingGroup")))


def test_an_operation_page_that_no_longer_gives_the_member_is_refused():
    url = f.OPERATIONS["AttachTrafficSources"]
    with pytest.raises(ValueError, match="no longer gives the member"):
        built(**{url: operation_page("AttachTrafficSources", member="Targets")})


def test_an_identifier_that_no_longer_identifies_the_source_is_refused():
    with pytest.raises(ValueError, match="no longer gives the Identifier"):
        built(**{f.IDENTIFIER: "<p>Identifier Names the target group.</p>"})
