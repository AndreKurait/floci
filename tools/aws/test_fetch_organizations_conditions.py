#!/usr/bin/env python3
"""Tests for fetch_organizations_conditions.py, on the guide's sentences, a row in the Service Authorization Reference's
markup and a model in botocore's."""
from __future__ import annotations

import json

import pytest

import fetch_organizations_conditions as f

READ = f.REQUEST | f.NAMED


def pages(said: str = " ".join(f.SAYS), row: str = f.ROW, listed: tuple[str, ...] = tuple(READ)) -> dict[str, str]:
    return {f.GUIDE: f"<p>{said}</p>",
            f.KEYS_PAGE: f"<table><tr><td>{f.KEY}</td><td>{row}</td><td>String</td></tr></table>",
            f.REFERENCE: json.dumps({
                "ConditionKeys": [{"Name": f.KEY, "Types": ["String"]}], "Resources": [],
                "Actions": [{"Name": "ListRoots"}, *({"Name": name, "ActionConditionKeys": [f.KEY]} for name in listed)]})}


def model(held: str = f.HELD_WORDS, **changed: tuple[str, str]) -> dict:
    return {"operations": {name: {"input": {"shape": name}} for name in READ}, "shapes": {
        "Text": {"type": "string"},
        "PolicySummary": {"type": "structure", "members": {f.HELD: {"shape": "Text", "documentation": f"<p>{held}</p>"}}},
        **{name: {"type": "structure", "members": {member: {"shape": "Text", "documentation": f"<p>{words}</p>"}}}
           for name, (member, words) in (READ | changed).items()}}}


def test_a_request_that_says_the_type_and_one_that_names_a_policy_are_read_apart():
    said, named = f.build(pages().__getitem__, model())["keys"]
    assert (said["key"], named["key"]) == (f.KEY, f.KEY)
    assert said["request"]["CreatePolicy"] == {"paths": ["Type"]}
    assert said["request"]["ListPolicies"] == {"paths": ["Filter"]}
    assert named["namedRecord"]["names"]["AttachPolicy"] == "PolicyId"
    assert named["namedRecord"]["names"]["TagResource"] == "ResourceId"
    assert not set(said["request"]) & set(named["namedRecord"]["names"])
    assert named["namedRecord"] | {"names": {}} == {"names": {}, "type": "policy", "member": "Type", "vpc": False,
                                                    "refused": True}


@pytest.mark.parametrize("page, says, problem", [
    ({"said": f.SAYS[0]}, {}, "no longer says"),
    ({"row": "Filters access by the policy"}, {}, "says other words of organizations:PolicyType"),
    ({"listed": tuple(READ)[1:]}, {}, "lists organizations:PolicyType on"),
    ({"listed": (*READ, "MoveAccount")}, {}, "lists organizations:PolicyType on"),
    ({}, {"AttachPolicy": ("Policy", f.POLICY_ID)}, "botocore's AttachPolicy has no PolicyId"),
    ({}, {"CreatePolicy": ("Type", "A type.")}, "botocore's CreatePolicy no longer says"),
    ({}, {"held": "Other."}, "botocore's PolicySummary no longer says")])
def test_a_page_or_a_model_that_says_something_else_is_refused(page, says, problem):
    with pytest.raises(ValueError) as refused:
        f.build(pages(**page).__getitem__, model(**says))
    assert problem in str(refused.value)


def test_main_writes_the_file_and_verify_refuses_one_whose_page_moved(tmp_path, monkeypatch):
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "policies.json")
    monkeypatch.setattr(f, "build", lambda read: {"_source": {}, "keys": [read(f.GUIDE)], "says": {}})
    assert f.main([], lambda url: "a") == 0
    assert f.main(["--verify"], lambda url: "a") == 0
    assert f.main(["--verify"], lambda url: "b") == 1
