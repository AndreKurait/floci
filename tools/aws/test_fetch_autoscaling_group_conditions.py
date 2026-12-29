#!/usr/bin/env python3
"""Tests for fetch_autoscaling_group_conditions.py, on pages in AWS's markup and a model in botocore's."""
from __future__ import annotations

import json

import pytest

import fetch_autoscaling_group_conditions as f

VERSION, FORCE, TYPES, IMAGE = ("autoscaling:LaunchTemplateVersionSpecified", "autoscaling:ForceDelete",
                                "autoscaling:InstanceTypes", "autoscaling:ImageId")


def model(words: dict[str, str] | None = None, without: str = "", boxed: bool = False) -> dict:
    """The requests of the readings, each member of a path a shape of its own, the last one with the reading's words."""
    said = {key: reading["words"] for key, reading in f.READINGS.items()} | (words or {})
    shapes: dict[str, dict] = {"Text": {"type": "string"}, "Force": {"type": "boolean", "box": boxed}}
    operations = {}
    for key, reading in f.READINGS.items():
        for operation, paths in reading["request"].items():
            operations[operation] = {"input": {"shape": operation}}
            for path in paths:
                if path == without:
                    continue
                at, steps = operation, path.split(".")
                for index, step in enumerate(steps):
                    inner = f"{at}_{step.replace('*', 'Entry')}"
                    if index == len(steps) - 1:
                        inner = "Force" if key == FORCE else "Text"
                    member = {"shape": inner, "documentation": f"<p>{said[key]}</p>"}
                    if step == "*":
                        shapes[at] = {"type": "list", "member": member}
                    else:
                        shapes.setdefault(at, {"type": "structure", "members": {}})["members"][step] = member
                    at = inner
    return {"operations": operations, "shapes": shapes}


def pages(rows: dict | None = None, listed: dict | None = None, changed: tuple[str, str] = ("", "")) -> dict[str, str]:
    given = {key: reading["row"] for key, reading in (f.READINGS | f.UNREAD).items()} | (rows or {})
    on = {**{key: list(reading["request"]) for key, reading in f.READINGS.items()},
          **{key: unread["listed"] for key, unread in f.UNREAD.items()}, **(listed or {})}
    said = "".join(f"<p>{sentence}</p>" for reading in f.READINGS.values()
                   for _, sentence in reading.get("sentences", [])).replace(*changed)
    return {f.KEYS_PAGE: "<table>" + "".join(f"<tr><td><a>{key}</a></td><td>{row}</td><td>String</td></tr>"
                                             for key, row in given.items()) + "</table>",
            f.REFERENCE: json.dumps({"Resources": [], "Actions": [
                {"Name": name, "Resources": [], "ActionConditionKeys": [key for key in on if name in on[key]]}
                for name in (f.CREATE, f.UPDATE, f.REFRESH, f.DELETE)]}),
            f.TEMPLATES_PAGE: said, f.EXAMPLES_PAGE: said}


def entries() -> dict[str, dict]:
    return {entry["key"]: entry for entry in f.build(pages(), model())["keys"]}


def test_a_groups_keys_are_read_from_the_members_that_say_them():
    keys = entries()
    overrides = "MixedInstancesPolicy.LaunchTemplate.Overrides.*"
    assert keys[TYPES]["request"] == dict.fromkeys((f.CREATE, f.UPDATE), {"paths": [f"{overrides}.InstanceType"]})
    assert list(keys["autoscaling:TargetCapacityTypes"]["request"]) == [f.CREATE, f.REFRESH, f.UPDATE]
    assert keys["autoscaling:OperatorPrincipal"]["request"] == {f.CREATE: {"paths": ["Operator.Principal"]}}
    assert f"{overrides}.LaunchTemplateSpecification.Version" in keys[VERSION]["request"][f.UPDATE]["paths"]
    assert keys[VERSION]["request"][f.CREATE]["cases"] == f.VERSION_CASES
    assert IMAGE not in keys


def test_a_delete_that_does_not_say_it_is_forced_is_none():
    assert {key: entry["default"] for key, entry in entries().items() if "default" in entry} == {FORCE: "false"}
    with pytest.raises(ValueError, match="botocore boxes the member autoscaling:ForceDelete"):
        f.build(pages(), model(boxed=True))


@pytest.mark.parametrize("given, changed, problem", [
    ({"rows": {TYPES: "Another"}}, {}, "says autoscaling:InstanceTypes \"Another\""),
    ({"listed": {TYPES: [f.CREATE]}}, {}, "lists autoscaling:InstanceTypes on"),
    ({"rows": {IMAGE: "Another"}}, {}, "autoscaling:ImageId is on"),
    ({"listed": {IMAGE: []}}, {}, "autoscaling:ImageId is on"),
    ({"changed": ("version number", "number")}, {}, "its wording changed"),
    ({}, {"without": "Operator.Principal"}, "has no Operator.Principal"),
    ({}, {"words": {VERSION: "The version."}}, "no longer says")])
def test_a_page_or_a_model_that_says_something_else_is_refused(given, changed, problem):
    with pytest.raises(ValueError, match=problem):
        f.build(pages(**given), model(**changed))


def test_main_writes_the_file_and_verify_refuses_a_page_that_moved(tmp_path, monkeypatch):
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "autoscaling-group-condition-keys.json")
    monkeypatch.setattr(f, "build", lambda given, read: {"_source": {}, "keys": given[f.KEYS_PAGE]})
    monkeypatch.setattr(f, "autoscaling_model", model)
    assert f.main([], lambda url: "a") == 0
    assert f.main(["--verify"], lambda url: "a") == 0
    assert f.main(["--verify"], lambda url: "b") == 1


def test_main_reports_a_page_it_cannot_read():
    def unreachable(url: str) -> str:
        raise OSError(url)
    assert f.main([], unreachable) == 2
