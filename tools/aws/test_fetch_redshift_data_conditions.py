#!/usr/bin/env python3
"""Tests for fetch_redshift_data_conditions.py, on the guide's sentences, rows in the Service Authorization Reference's
markup and a model in botocore's."""
from __future__ import annotations

import json

import pytest

import fetch_redshift_data_conditions as f

LISTED = {key: sorted(f.NAMED[key][1] | f.CALLERS[key]) for key in f.ROWS}


def pages(said: str = " ".join(f.SAYS), rows: dict[str, str] = f.ROWS,
          listed: dict[str, list[str]] = LISTED) -> dict[str, str]:
    operations = sorted({operation for given in listed.values() for operation in given})
    return {f.GUIDE: f"<p>{said}</p>",
            f.KEYS_PAGE: "<table>" + "".join(f"<tr><td>{key}</td><td>{row}</td><td>String</td></tr>"
                                             for key, row in rows.items()) + "</table>",
            f.REFERENCE: json.dumps({
                "ConditionKeys": [{"Name": key, "Types": ["String"]} for key in rows], "Resources": [],
                "Actions": [{"Name": "ListTables"}, *(
                    {"Name": name, "ActionConditionKeys": [key for key in listed if name in listed[key]]}
                    for name in operations)]})}


def model(**changed: dict[str, tuple[str, str]]) -> dict:
    members: dict[str, dict[str, tuple[str, str]]] = {}
    for _, named in f.NAMED.values():
        for operation, member in named.items():
            members.setdefault(operation, {})[member] = ("Text", f.NAMES[operation])
    for operation, words in f.LEVELS.items():
        members.setdefault(operation, {})["RoleLevel"] = ("Flag", words)
    return {"operations": {name: {"input": {"shape": name}} for name in members}, "shapes": {
        "Text": {"type": "string"}, "Flag": {"type": "boolean"},
        **{name: {"type": "structure", "members": {
            member: {"shape": shape, "documentation": f"<p>{words}</p>"} for member, (shape, words) in given.items()}}
           for name, given in (members | changed).items()}}}


def test_a_request_that_names_one_and_one_for_the_caller_s_own_are_read_apart():
    keys = f.build(pages().__getitem__, model())["keys"]
    callers = {entry["key"]: entry["callerUser"] for entry in keys if "callerUser" in entry}
    named = {entry["key"]: entry["namedRecord"] for entry in keys if "namedRecord" in entry}
    assert callers == {
        f.STATEMENT: {"ListStatements": "RoleLevel"},
        f.SESSION: {"BatchExecuteStatement": None, "ExecuteStatement": None, "ListSessions": "RoleLevel"}}
    assert named == {
        f.STATEMENT: {"names": {"CancelStatement": "Id", "DescribeStatement": "Id", "GetStatementResult": "Id"},
                      "type": "statement", "member": "OwnerUserId", "vpc": False, "refused": True},
        f.SESSION: {"names": {"BatchExecuteStatement": "SessionId", "ExecuteStatement": "SessionId",
                              "ListSessions": "SessionId"},
                    "type": "session", "member": "OwnerUserId", "vpc": False, "refused": True}}


@pytest.mark.parametrize("page, says, problem", [
    ({"said": " ".join(f.SAYS[:2])}, {}, "no longer says"),
    ({"rows": f.ROWS | {f.SESSION: "Filters access by session"}}, {}, f"says other words of {f.SESSION}"),
    ({"listed": LISTED | {f.STATEMENT: LISTED[f.STATEMENT][1:]}}, {}, f"lists {f.STATEMENT} on"),
    ({"listed": LISTED | {f.SESSION: [*LISTED[f.SESSION], "ListTables"]}}, {}, f"lists {f.SESSION} on"),
    ({}, {"CancelStatement": {"StatementId": ("Text", f.NAMES["CancelStatement"])}},
     "botocore's CancelStatement has no string Id"),
    ({}, {"ListStatements": {"RoleLevel": ("Text", f.LEVELS["ListStatements"])}},
     "botocore's ListStatements has no boolean RoleLevel"),
    ({}, {"ListStatements": {"RoleLevel": ("Flag", "The default is false.")}},
     "botocore's ListStatements no longer says")])
def test_a_page_or_a_model_that_says_something_else_is_refused(page, says, problem):
    with pytest.raises(ValueError) as refused:
        f.build(pages(**page).__getitem__, model(**says))
    assert problem in str(refused.value)


def test_main_writes_the_file_and_verify_refuses_one_whose_page_moved(tmp_path, monkeypatch):
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "owners.json")
    monkeypatch.setattr(f, "build", lambda read: {"_source": {}, "keys": [read(f.GUIDE)], "says": {}})
    assert f.main([], lambda url: "a") == 0
    assert f.main(["--verify"], lambda url: "a") == 0
    assert f.main(["--verify"], lambda url: "b") == 1
