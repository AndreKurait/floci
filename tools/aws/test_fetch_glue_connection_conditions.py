#!/usr/bin/env python3
"""Tests for fetch_glue_connection_conditions.py, on pages in AWS's markup and a model in botocore's."""
from __future__ import annotations

import copy
import json

import pytest

import fetch_glue_connection_conditions as f

NAMES = {"type": "structure", "members": {"Connections": {"shape": "StringList"}}}
MODEL = {
    "operations": {name: {"input": {"shape": name + "Request"}} for name in (*f.NAMES, "CreateConnection")},
    "shapes": {
        "CreateJobRequest": {"members": {"Connections": {"shape": "ConnectionsList"}}},
        "CreateSessionRequest": {"members": {"Connections": {"shape": "ConnectionsList"}}},
        "UpdateJobRequest": {"members": {"JobUpdate": {"shape": "JobUpdate"}}},
        "JobUpdate": {"type": "structure", "members": {"Connections": {"shape": "ConnectionsList"}}},
        "ConnectionsList": NAMES, "StringList": {"type": "list", "member": {"shape": "String"}},
        "CreateConnectionRequest": {"members": {"ConnectionInput": {"shape": "ConnectionInput"}}},
        "ConnectionInput": {"type": "structure", "members": {"PhysicalConnectionRequirements": {"shape": "Physical"}}},
        "Physical": {"type": "structure", "members": {
            "SubnetId": {"shape": "String", "documentation": "<p>The subnet ID used by the connection.</p>"},
            "SecurityGroupIdList": {"shape": "StringList",
                                    "documentation": "<p>The security group ID list used by the connection.</p>"}}},
        "String": {"type": "string"}}}


def pages(guide: str = f.INFERRED, listed: tuple[str, ...] = tuple(f.NAMES), **rows: str) -> dict[str, str]:
    given = {key: row for key, (row, _) in f.KEYS.items()} | rows
    return {f.KEYS_PAGE: "<table>" + "".join(f"<tr><td><a>{key}</a></td><td>{row}</td><td>ArrayOfString</td></tr>"
                                             for key, row in given.items()) + "</table>",
            f.GUIDE: "<p>" + guide.replace("CreateJob", "<code>CreateJob</code>") + "</p>",
            f.REFERENCE: json.dumps({"Resources": [{"Name": "job"}], "Actions": [
                {"Name": name, "ActionConditionKeys": list(f.KEYS), "Resources": [{"Name": "job"}]}
                for name in listed]})}


def build(given: dict[str, str], model: dict = MODEL) -> dict[str, dict]:
    return {entry["key"]: entry for entry in f.build(given.__getitem__, model)["keys"]}


def test_a_key_is_read_from_the_connections_the_request_names():
    keys = build(pages())
    assert {key: (entry["namedRecord"]["member"], entry["namedRecord"]["vpc"]) for key, entry in keys.items()} == {
        "glue:SecurityGroupIds": ("PhysicalConnectionRequirements.SecurityGroupIdList", False),
        "glue:SubnetIds": ("PhysicalConnectionRequirements.SubnetId", False),
        "glue:VpcIds": ("PhysicalConnectionRequirements.SubnetId", True)}
    assert {entry["namedRecord"]["type"] for entry in keys.values()} == {"connection"}
    assert keys["glue:VpcIds"]["namedRecord"]["names"]["UpdateJob"] == "JobUpdate.Connections.Connections"


@pytest.mark.parametrize("given, problem", [
    (pages(guide="The VPC setting is an input of the CreateJob request."), "no longer says"),
    (pages(listed=("CreateJob", "UpdateJob")), "the Service Reference lists"),
    (pages(**{"glue:VpcIds": "Filters access by the VPC"}), "says glue:VpcIds")])
def test_pages_that_say_something_else_are_refused(given, problem):
    with pytest.raises(ValueError, match=problem):
        build(given)


@pytest.mark.parametrize("shape, member, given, problem", [
    ("JobUpdate", "Connections", None, "UpdateJob has no list of names"),
    ("ConnectionsList", "Connections", {"shape": "String"}, "has no list of names"),
    ("Physical", "SubnetId", None, "gives a connection no PhysicalConnectionRequirements.SubnetId"),
    ("Physical", "SubnetId", {"shape": "String", "documentation": "<p>Any subnet.</p>"}, "no longer says")])
def test_a_model_without_the_members_or_their_words_is_refused(shape, member, given, problem):
    model = copy.deepcopy(MODEL)
    members = model["shapes"][shape]["members"]
    members.pop(member)
    if given is not None:
        members[member] = given
    with pytest.raises(ValueError, match=problem):
        build(pages(), model)


def test_the_file_is_stale_when_a_page_or_botocore_says_something_else(monkeypatch):
    monkeypatch.setattr(f, "load_model", lambda directory: MODEL)
    given = pages()
    vendored = f.build(given.__getitem__)
    assert not f.stale(vendored, *(given[page] for page in f.PAGES))
    assert f.stale({**vendored, "keys": vendored["keys"][:1]}, *(given[page] for page in f.PAGES))
