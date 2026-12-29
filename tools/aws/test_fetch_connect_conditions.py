#!/usr/bin/env python3
"""Tests for fetch_connect_conditions.py, on the guide's sentences, rows in the Service Authorization Reference's markup
and a model in botocore's."""
from __future__ import annotations

import json

import pytest

import fetch_connect_conditions as f


def pages(said: str = " ".join(f.SAYS), rows: dict | None = None, listed: tuple[str, ...] = f.CONFIGS) -> dict[str, str]:
    cells = "".join(f"<tr><td>{key}</td><td>{row}</td><td>String</td></tr>" for key, row in (f.ROWS | (rows or {})).items())
    return {f.GUIDE: f"<pre>{said}</pre>", f.KEYS_PAGE: f"<table>{cells}</table>", f.REFERENCE: json.dumps({
        "ConditionKeys": [{"Name": key, "Types": ["String"]} for key in f.ROWS], "Resources": [],
        "Actions": [{"Name": "DescribeInstance", "ActionConditionKeys": [f.INSTANCE]},
                    *({"Name": name, "ActionConditionKeys": [f.INSTANCE, f.STORAGE]} for name in listed)]})}


def model(named: str = f.ID_WORDS, member: str = "ResourceType", words: str = f.STORAGE_WORDS) -> dict:
    return {"operations": {name: {"input": {"shape": name}} for name in f.CONFIGS}, "shapes": {
        "Text": {"type": "string"}, **{name: {"type": "structure", "members": {
            "InstanceId": {"shape": "Text", "documentation": f"<p>{named}</p>"},
            member: {"shape": "Text", "documentation": f"<p>{words}</p>"}}} for name in f.CONFIGS}}}


def test_an_instance_is_read_as_its_id_and_a_storage_configuration_by_its_resource_type():
    instance, storage = f.build(pages().__getitem__, model())["keys"]
    assert (instance["key"], instance["form"]) == (f.INSTANCE, "arnId")
    assert "request" not in instance
    assert storage["key"] == f.STORAGE
    assert storage["request"] == {operation: {"paths": ["ResourceType"]} for operation in f.CONFIGS}


@pytest.mark.parametrize("page, says, problem", [
    ({"said": f.SAYS[0]}, {}, "no longer says"),
    ({"rows": {f.INSTANCE: "Filters access by the instance"}}, {}, "says other words of a key"),
    ({"listed": f.CONFIGS[1:]}, {}, "lists connect:StorageResourceType on"),
    ({}, {"named": "The instance."}, "no longer says"),
    ({}, {"member": "Type"}, "has no ResourceType"),
    ({}, {"words": "A type."}, "no longer says")])
def test_a_page_or_a_model_that_says_something_else_is_refused(page, says, problem):
    with pytest.raises(ValueError) as refused:
        f.build(pages(**page).__getitem__, model(**says))
    assert problem in str(refused.value)


def test_main_writes_the_file_and_verify_refuses_one_whose_page_moved(tmp_path, monkeypatch):
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "instances.json")
    monkeypatch.setattr(f, "build", lambda read: {"_source": {}, "keys": [read(f.GUIDE)], "says": {}})
    assert f.main([], lambda url: "a") == 0
    assert f.main(["--verify"], lambda url: "a") == 0
    assert f.main(["--verify"], lambda url: "b") == 1
