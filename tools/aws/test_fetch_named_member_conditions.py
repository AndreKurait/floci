#!/usr/bin/env python3
"""Tests for fetch_named_member_conditions.py, on pages in AWS's markup and a model in botocore's."""
from __future__ import annotations

import json

import pytest

import fetch_named_member_conditions as f

POLICY, DOMAIN, PROTOCOLS = ("transfer:RequestSecurityPolicyName", "transfer:RequestServerDomain",
                             "transfer:RequestServerProtocols")


def model(fetcher: f.Fetcher, words: dict[str, str] | None = None, without: str = "") -> dict:
    """The requests of the readings, each member documented in the reading's words."""
    shapes: dict[str, dict] = {"Text": {"type": "string"}}
    operations = {}
    for key, reading in f.READINGS[fetcher.namespace].items():
        for operation, path in reading.request.items():
            operations[operation] = {"input": {"shape": operation}}
            shape, (*outer, name) = operation, path.replace(".*.", "*.").split(".")
            for step in outer:
                members = shapes.setdefault(shape, {"type": "structure", "members": {}})["members"]
                shape = step.removesuffix("*")
                members[shape] = {"shape": f"{shape}List" if step.endswith("*") else shape}
                shapes[f"{shape}List"] = {"type": "list", "member": {"shape": shape}}
            members = shapes.setdefault(shape, {"type": "structure", "members": {}})["members"]
            if path != without:
                members[name] = {"shape": "Text", "documentation": f"<p>{(words or {}).get(key, reading.words)}</p>"}
    return {"operations": operations, "shapes": shapes}


def pages(fetcher: f.Fetcher, rows: dict | None = None, listed: dict | None = None) -> dict[str, str]:
    readings, unread = f.READINGS[fetcher.namespace], f.UNREAD.get(fetcher.namespace, {})
    given = {key: reading.row for key, reading in (readings | unread).items()} | (rows or {})
    on = {**{key: list(reading.request) for key, reading in readings.items()},
          **{key: entry.listed for key, entry in unread.items()}, **(listed or {})}
    page, reference = fetcher.PAGES
    return {page: "<table>" + "".join(f"<tr><td><a>{key}</a></td><td>{row}</td><td>String</td></tr>"
                                      for key, row in given.items()) + "</table>",
            reference: json.dumps({"Resources": [], "Actions": [
                {"Name": name, "Resources": [], "ActionConditionKeys": [key for key in on if name in on[key]]}
                for name in sorted({name for names in on.values() for name in names})]})}


@pytest.mark.parametrize("fetcher", f.FETCHERS, ids=lambda fetcher: fetcher.namespace)
def test_each_key_is_read_from_the_member_its_row_names(fetcher):
    built = fetcher.build(pages(fetcher).__getitem__, model(fetcher))
    assert built["_source"]["fetcher"] == "tools/aws/fetch_named_member_conditions.py"
    assert {entry["key"]: {operation: read["paths"] for operation, read in entry["request"].items()}
            for entry in built["keys"]} == {key: {operation: [path] for operation, path in reading.request.items()}
                                            for key, reading in f.READINGS[fetcher.namespace].items()}


def test_a_key_no_member_is_said_to_hold_is_left_out():
    keys = {entry["key"] for entry in f.TRANSFER.build(pages(f.TRANSFER).__getitem__, model(f.TRANSFER))["keys"]}
    assert keys & f.UNREAD["transfer"].keys() == set()
    assert {POLICY, DOMAIN, PROTOCOLS} < keys


@pytest.mark.parametrize("given, changed, problem", [
    ({"rows": {POLICY: "Another"}}, {}, "says transfer:RequestSecurityPolicyName \"Another\""),
    ({"listed": {DOMAIN: ["CreateServer", "UpdateServer"]}}, {}, "lists transfer:RequestServerDomain on"),
    ({"rows": {"transfer:RequestConnectorProtocol": "Another"}}, {}, "says transfer:RequestConnectorProtocol"),
    ({"listed": {"transfer:RequestConnectorProtocol": []}}, {}, "lists transfer:RequestConnectorProtocol on"),
    ({}, {"without": "Protocols"}, "has no Protocols"),
    ({}, {"words": {PROTOCOLS: "The ports."}}, "no longer says")])
def test_a_page_or_a_model_that_says_something_else_is_refused(given, changed, problem):
    with pytest.raises(ValueError, match=problem):
        f.TRANSFER.build(pages(f.TRANSFER, **given).__getitem__, model(f.TRANSFER, **changed))


def test_main_writes_each_file_and_verify_refuses_one_whose_page_moved(tmp_path, monkeypatch):
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)
    for fetcher in f.FETCHERS:
        monkeypatch.setattr(fetcher, "OUTPUT", tmp_path / f"{fetcher.namespace}.json")
        monkeypatch.setattr(fetcher, "build", lambda read, page=fetcher.PAGES[0]: {"_source": {}, "keys": [read(page)]})
    assert f.main([], lambda url: "a") == 0
    assert len(list(tmp_path.iterdir())) == len(f.FETCHERS)
    assert f.main(["--verify"], lambda url: "a") == 0
    assert f.main(["--verify"], lambda url: "b") == 1


def test_main_reports_a_page_it_cannot_read():
    def unreachable(url: str) -> str:
        raise OSError(url)
    assert f.main([], unreachable) == 2


def test_the_vendored_files_are_what_the_generator_reads():
    for fetcher in f.FETCHERS:
        vendored = json.loads(fetcher.OUTPUT.read_text(encoding="utf-8"))
        assert [entry["key"] for entry in vendored["keys"]] == sorted(f.READINGS[fetcher.namespace])
