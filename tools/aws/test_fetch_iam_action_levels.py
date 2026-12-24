"""Tests for fetch_iam_action_levels.

Run with: pytest tools/aws -q  (or: make aws-data-test)
"""
from __future__ import annotations

import json

import pytest

import fetch_iam_action_levels as f

THING_URL = "https://servicereference.us-east-1.amazonaws.com/v1/thing/thing.json"
LISTED = {"thing": {"creatething", "getthing", "tagthing", "grantthing", "rest.put.thing"}}


def action(name, write=False, permission_management=False, tagging=False):
    return {"Name": name, "Annotations": {"Properties": {
        "IsList": False, "IsPermissionManagement": permission_management, "IsTaggingOnly": tagging, "IsWrite": write}}}


def page(*actions):
    index = [{"service": "thing", "url": THING_URL}, {"service": "other", "url": "https://example.com/other.json"}]
    return {f.INDEX: json.dumps(index), THING_URL: json.dumps({"Name": "thing", "Actions": list(actions)})}


def test_what_the_handlers_list_is_read_by_namespace_letter_case_aside():
    permissions = {"types": {"AWS::Test::Thing": {"handlers": {"create": ["Thing:CreateThing", "thing:createThing"],
                                                              "delete": ["kms:Decrypt"]}}}}

    assert f.listed_actions(permissions) == {"thing": {"creatething"}, "kms": {"decrypt"}}


def test_a_listed_action_is_in_the_field_of_what_it_does():
    pages = page(action("TagThing", write=True, tagging=True), action("CreateThing", write=True), action("GetThing"),
                 action("GrantThing", permission_management=True), action("DeleteThing", write=True))

    built = f.build(pages.__getitem__, LISTED)

    assert built["writes"] == {"thing": ["CreateThing", "GrantThing"]}
    assert built["tagging"] == {"thing": ["TagThing"]}
    assert built["permissions"] == {"thing": ["GrantThing"]}
    assert built["unknown"] == {"thing": ["rest.put.thing"]}


def test_a_listed_name_no_action_has_is_unknown_and_a_pattern_is_not():
    listed = {**LISTED, "gone": {"creategone", "describe*"}}

    assert f.build(page(action("GetThing")).__getitem__, listed)["unknown"] == {
        "gone": ["creategone"], "thing": ["creatething", "grantthing", "rest.put.thing", "tagthing"]}


def test_only_the_documents_of_listed_namespaces_are_read():
    assert set(f.read_all(page().__getitem__, LISTED)) == {f.INDEX, THING_URL}


def test_an_action_the_reference_says_nothing_of_fails():
    unknown = {"Name": "CreateThing", "Annotations": {"Properties": {"IsWrite": True}}}

    with pytest.raises(ValueError, match="does not say what thing:CreateThing does"):
        f.build(page(unknown).__getitem__, LISTED)


def test_an_index_of_no_services_fails():
    with pytest.raises(ValueError, match="lists no services"):
        f.documents("[]")
