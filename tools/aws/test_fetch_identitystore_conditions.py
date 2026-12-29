#!/usr/bin/env python3
"""Tests for fetch_identitystore_conditions.py, on the managed policy's words, rows in the Service Authorization
Reference's markup and models in botocore's."""
from __future__ import annotations

import json

import pytest

import fetch_identitystore_conditions as f

LISTED = {key: sorted((*f.NAMED[key], *f.UNSAID[key], *f.NOT_IN_THE_API[key])) for key in f.ROWS}
INSTANCES = {"operations": {}, "shapes": {"DescribeInstanceResponse": {"type": "structure", "members": {
    "PrimaryRegion": {"shape": "Text", "documentation": f"<p>{f.PRIMARY}</p>"}}}, "Text": {"type": "string"}}}


def pages(said: str = " ".join(f.SAYS), rows: dict[str, str] = f.ROWS, listed: dict[str, list[str]] = LISTED,
          types: dict[str, list[str]] = f.TYPES) -> dict[str, str]:
    operations = sorted({operation for given in listed.values() for operation in given})
    return {f.POLICY: f"<p>{said}</p>",
            f.KEYS_PAGE: "<table>" + "".join(f"<tr><td>{key}</td><td>{row}</td><td>String</td></tr>"
                                             for key, row in rows.items()) + "</table>",
            f.REFERENCE: json.dumps({
                "ConditionKeys": [{"Name": key, "Types": types[key]} for key in rows], "Resources": [],
                "Actions": [{"Name": name, "ActionConditionKeys": [key for key in listed if name in listed[key]]}
                            for name in operations]})}


def model(issuer: str = f.ISSUER, **changed: dict[str, str]) -> dict:
    members: dict[str, dict[str, str]] = {operation: {} for operation in (*f.UNSAID[f.USER], *f.UNSAID[f.GROUP])}
    for key, operations in f.NAMED.items():
        for operation in operations:
            members.setdefault(operation, {})[f.OF[key][1]] = "Text"
    members |= changed
    return {"operations": {name: {"input": {"shape": name}} for name in members}, "shapes": {
        "Text": {"type": "string"}, "List": {"type": "list", "member": {"shape": "ExternalId"}},
        "ExternalId": {"type": "structure", "members": {
            "Issuer": {"shape": "Text", "documentation": f"<p>{issuer}</p>"}}},
        **{name: {"type": "structure", "members": {member: {"shape": shape} for member, shape in given.items()}}
           for name, given in members.items()}}}


def test_each_key_is_read_from_what_the_request_names():
    keys = {entry["key"]: entry["namedRecord"] for entry in f.build(pages().__getitem__, model(), INSTANCES)["keys"]}
    assert {key: (named["type"], named["member"], named["refused"]) for key, named in keys.items()} == {
        f.REGION: ("Identitystore", "PrimaryRegion", True), f.USER: ("User", "ExternalIds.Issuer", True),
        f.GROUP: ("Group", "ExternalIds.Issuer", True)}
    assert keys[f.USER]["names"] == {"DeleteUser": "UserId", "DescribeUser": "UserId", "UpdateUser": "UserId"}
    assert keys[f.GROUP]["names"] == {"DeleteGroup": "GroupId", "DescribeGroup": "GroupId", "UpdateGroup": "GroupId"}
    assert set(keys[f.REGION]["names"].values()) == {"IdentityStoreId"}
    assert "CreateUser" in keys[f.REGION]["names"] and "ReserveUser" not in keys[f.REGION]["names"]


@pytest.mark.parametrize("page, says, problem", [
    ({"said": "arn:aws:identitystore::*:identitystore/*"}, {}, "no longer says"),
    ({"rows": f.ROWS | {f.USER: "Filters access by issuer"}}, {}, f"says other words of {f.USER}"),
    ({"types": f.TYPES | {f.USER: ["String"]}}, {}, f"says other words of {f.USER}"),
    ({"listed": LISTED | {f.GROUP: LISTED[f.GROUP][1:]}}, {}, f"lists {f.GROUP} on"),
    ({"listed": LISTED | {f.REGION: [*LISTED[f.REGION], "ListIdentityStores"]}}, {}, f"lists {f.REGION} on"),
    ({}, {"issuer": "Who issued it."}, "botocore's ExternalId no longer says"),
    ({}, {"ReserveUser": {"IdentityStoreId": "Text"}}, "botocore has ReserveUser"),
    ({}, {"UpdateGroup": {"IdentityStoreId": "Text", "GroupId": "List"}}, "botocore's UpdateGroup has no string GroupId"),
    ({}, {"CreateUser": {"IdentityStoreId": "Text", "ExternalIds": "List"}}, "botocore's CreateUser has ExternalIds")])
def test_a_page_or_a_model_that_says_something_else_is_refused(page, says, problem):
    with pytest.raises(ValueError) as refused:
        f.build(pages(**page).__getitem__, model(**says), INSTANCES)
    assert problem in str(refused.value)


def test_main_writes_the_file_and_verify_refuses_one_whose_page_moved(tmp_path, monkeypatch):
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "identities.json")
    monkeypatch.setattr(f, "build", lambda read: {"_source": {}, "keys": [read(f.POLICY)], "says": {}})
    assert f.main([], lambda url: "a") == 0
    assert f.main(["--verify"], lambda url: "a") == 0
    assert f.main(["--verify"], lambda url: "b") == 1
