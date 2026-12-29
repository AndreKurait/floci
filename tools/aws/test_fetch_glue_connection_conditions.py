#!/usr/bin/env python3
"""Tests for fetch_glue_connection_conditions.py, on pages in AWS's markup and a model in botocore's."""
from __future__ import annotations

import copy
import json

import pytest

import fetch_glue_connection_conditions as f

NAMES = {"type": "structure", "members": {"Connections": {"shape": "StringList"}}}
MODEL = {
    "operations": {name: {"input": {"shape": name + "Request"}} for name in (*f.NAMES, *f.GIVEN)},
    "shapes": {
        "CreateJobRequest": {"members": {"Connections": {"shape": "ConnectionsList"}}},
        "CreateSessionRequest": {"members": {"Connections": {"shape": "ConnectionsList"}}},
        "UpdateJobRequest": {"members": {"JobUpdate": {"shape": "JobUpdate"}}},
        "JobUpdate": {"type": "structure", "members": {"Connections": {"shape": "ConnectionsList"}}},
        "ConnectionsList": NAMES, "StringList": {"type": "list", "member": {"shape": "String"}},
        "CreateConnectionRequest": {"members": {"ConnectionInput": {"shape": "ConnectionInput"}}},
        "UpdateConnectionRequest": {"members": {"ConnectionInput": {"shape": "ConnectionInput"}}},
        "ConnectionInput": {"type": "structure", "members": {"PhysicalConnectionRequirements": {"shape": "Physical"},
                                                             "ConnectionProperties": {"shape": "Properties"}}},
        "Properties": {"type": "map", "key": {"shape": "String"}, "value": {"shape": "String"}},
        "Physical": {"type": "structure", "members": {
            "SubnetId": {"shape": "String", "documentation": "<p>The subnet ID used by the connection.</p>"},
            "SecurityGroupIdList": {"shape": "StringList",
                                    "documentation": "<p>The security group ID list used by the connection.</p>"}}},
        "String": {"type": "string"}}}


def pages(guide: str = f.INFERRED, listed: tuple[str, ...] = tuple(f.NAMES), given_on: tuple[str, ...] = f.GIVEN,
          said: tuple[str, ...] = tuple(words for _, _, words in f.PROPERTY_KEYS.values()), **rows: str) -> dict[str, str]:
    given = {key: row for key, (row, *_) in (f.KEYS | f.PROPERTY_KEYS).items()} | rows
    return {f.KEYS_PAGE: "<table>" + "".join(f"<tr><td><a>{key}</a></td><td>{row}</td><td>ArrayOfString</td></tr>"
                                             for key, row in given.items()) + "</table>",
            f.GUIDE: "<p>" + guide.replace("CreateJob", "<code>CreateJob</code>") + "</p>",
            f.PROPERTIES_GUIDE: "".join(f"<p>{words}</p>" for words in said),
            f.REFERENCE: json.dumps({"Resources": [{"Name": "job"}], "Actions": [
                {"Name": name, "ActionConditionKeys": list(f.KEYS), "Resources": [{"Name": "job"}]}
                for name in listed] + [
                {"Name": name, "ActionConditionKeys": list(f.PROPERTY_KEYS), "Resources": [{"Name": "connection"}]}
                for name in given_on]})}


def build(given: dict[str, str], model: dict = MODEL) -> dict[str, dict]:
    return {entry["key"]: entry for entry in f.build(given.__getitem__, model)["keys"]}


def test_a_key_is_read_from_the_connections_the_request_names():
    keys = {key: entry for key, entry in build(pages()).items() if key in f.KEYS}
    assert {key: (entry["namedRecord"]["member"], entry["namedRecord"]["vpc"]) for key, entry in keys.items()} == {
        "glue:SecurityGroupIds": ("PhysicalConnectionRequirements.SecurityGroupIdList", False),
        "glue:SubnetIds": ("PhysicalConnectionRequirements.SubnetId", False),
        "glue:VpcIds": ("PhysicalConnectionRequirements.SubnetId", True)}
    assert {entry["namedRecord"]["type"] for entry in keys.values()} == {"connection"}
    assert keys["glue:VpcIds"]["namedRecord"]["names"]["UpdateJob"] == "JobUpdate.Connections.Connections"


def test_a_key_of_a_connection_s_property_is_read_from_the_request_giving_it():
    properties = "ConnectionInput.ConnectionProperties."
    keys = build(pages())
    assert set(keys) == set(f.KEYS) | set(f.PROPERTY_KEYS)
    assert keys["glue:InstanceUrl"]["request"] == {
        operation: {"paths": [properties + "INSTANCE_URL", properties + "URL"]}
        for operation in ("CreateConnection", "UpdateConnection")}
    assert keys["glue:CredentialVendingMode"]["request"]["UpdateConnection"] == {
        "paths": [properties + "CREDENTIAL_VENDING_MODE"]}


@pytest.mark.parametrize("given, problem", [
    (pages(given_on=("CreateConnection",)), "the Service Reference lists glue:CredentialVendingMode"),
    (pages(said=("The INSTANCE_URL is your Databricks workspace URL",)), "no longer says \"Set the credential"),
    (pages(**{"glue:InstanceUrl": "Filters access by the URL"}), "says glue:InstanceUrl"),
    (pages(guide="The VPC setting is an input of the CreateJob request."), "no longer says"),
    (pages(listed=("CreateJob", "UpdateJob")), "the Service Reference lists"),
    (pages(**{"glue:VpcIds": "Filters access by the VPC"}), "says glue:VpcIds")])
def test_pages_that_say_something_else_are_refused(given, problem):
    with pytest.raises(ValueError, match=problem):
        build(given)


@pytest.mark.parametrize("shape, member, given, problem", [
    ("JobUpdate", "Connections", None, "UpdateJob has no list of names"),
    ("ConnectionsList", "Connections", {"shape": "String"}, "has no list of names"),
    ("ConnectionInput", "ConnectionProperties", None, "has no map of texts"),
    ("ConnectionInput", "ConnectionProperties", {"shape": "StringList"}, "has no map of texts"),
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
