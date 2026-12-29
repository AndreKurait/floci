#!/usr/bin/env python3
"""Tests for fetch_swf_conditions.py, on a page in the SWF developer guide's markup and a model in botocore's."""
from __future__ import annotations

import json

import pytest

import fetch_swf_conditions as f

START, POLL, ANSWER, RESTORE = ("StartWorkflowExecution", "PollForActivityTask", "RespondActivityTaskCompleted",
                                "UndeprecateActivityType")
GIVEN = {START: ["tagList.member.0", "tagList.member.1", "taskList.name"], POLL: ["taskList.name"], ANSWER: []}
LISTED = {**{action: [f"swf:{parameter}" for parameter in given] for action, given in GIVEN.items()},
          ANSWER: ["swf:taskList.name"], RESTORE: ["swf:activityType.name"]}


def guide(given: dict[str, list[str]], none: str = f.NONE) -> str:
    def item(content: str) -> str:
        return f'<li class="listitem">\n <p>{content}</p>\n</li>'

    def section(name: str, parameters: list[str]) -> str:
        items = [item(f'<code class="code">{parameter}</code> – String constraint. The key is\n '
                      f'<code class="code">swf:{parameter}</code>.') for parameter in parameters] or [item(none)]
        return (f'<p><code class="code"><a href="https://docs.aws.amazon.com/API_{name}.html">{name}</a></code></p>\n'
                f'<div class="itemizedlist"><ul class="itemizedlist">{"".join(items)}</ul></div>\n'
                f'<div><p><code class="code">{name}</code> requires nothing else.</p></div>')
    return ('<h2 id="a">Regular API</h2><p>This section lists the regular API members.</p>'
            + "".join(section(*entry) for entry in given.items())
            + '<h2 id="b">Pseudo API</h2><p><code class="code">StartTimer</code></p>'
              f'<ul class="itemizedlist">{item(f.NONE)}</ul>')


def pages(given: dict | None = None, listed: dict | None = None, **page) -> dict[str, str]:
    on = LISTED | (listed or {})
    return {f.GUIDE: guide(GIVEN | (given or {}), **page), f.REFERENCE: json.dumps({
        "ConditionKeys": [{"Name": key} for key in sorted({key for keys in LISTED.values() for key in keys})],
        "Actions": [{"Name": name, "ActionConditionKeys": ["aws:TagKeys", *keys]} for name, keys in on.items()]})}


def model(says: str = "<code>activityType.name</code>: String constraint. The key is "
                      "<code>swf:activityType.name</code>.") -> dict:
    return {"operations": {name: {"input": {"shape": name}, "documentation": says if name == RESTORE else ""}
                           for name in LISTED},
            "shapes": {"Text": {"type": "string"}, "Tags": {"type": "list", "member": {"shape": "Text"}},
                       "Named": {"type": "structure", "members": {"name": {"shape": "Text"}}},
                       START: {"type": "structure", "members": {"tagList": {"shape": "Tags"},
                                                                "taskList": {"shape": "Named"}}},
                       POLL: {"type": "structure", "members": {"taskList": {"shape": "Named"}}},
                       ANSWER: {"type": "structure", "members": {}},
                       RESTORE: {"type": "structure", "members": {"activityType": {"shape": "Named"}}}}}


def test_each_key_is_read_from_the_parameter_the_guide_gives_it():
    built = f.build(pages().__getitem__, model())
    assert {entry["key"]: {action: read["paths"] for action, read in entry["request"].items()}
            for entry in built["keys"]} == {
        "swf:activityType.name": {RESTORE: ["activityType.name"]},
        "swf:tagList.member.0": {START: ["tagList.at(0)"]}, "swf:tagList.member.1": {START: ["tagList.at(1)"]},
        "swf:taskList.name": {POLL: ["taskList.name"], START: ["taskList.name"]}}


@pytest.mark.parametrize("changed, says, problem", [
    ({"given": {POLL: []}}, {}, "lists ['swf:taskList.name'] on PollForActivityTask, the guide or botocore []"),
    ({"listed": {POLL: []}}, {}, "lists [] on PollForActivityTask"),
    ({"given": {ANSWER: ["taskList.name"]}}, {}, "RespondActivityTaskCompleted is listed with"),
    ({"listed": {ANSWER: []}}, {}, "RespondActivityTaskCompleted is listed with"),
    ({"given": {"NoAction": []}}, {}, "has no NoAction"),
    ({"given": {POLL: ["taskList.name", "identity"]}, "listed": {POLL: ["swf:taskList.name", "swf:identity"]}}, {},
     "does not define swf:identity"),
    ({"given": {POLL: ["tagList.member.0"]}, "listed": {POLL: ["swf:tagList.member.0"]}}, {}, "has no tagList.at(0)"),
    ({"none": "taskList.name can be a String constraint."}, {}, "its layout changed"),
    ({}, {"says": "The key is <code>swf:activityType.name</code>."},
     "UndeprecateActivityType, the guide or botocore []")])
def test_a_page_or_a_model_that_says_something_else_is_refused(changed, says, problem):
    with pytest.raises(ValueError) as refused:
        f.build(pages(**changed).__getitem__, model(**says))
    assert problem in str(refused.value)


def test_a_page_without_the_section_is_refused():
    with pytest.raises(ValueError, match="constrains no parameter"):
        f.build({**pages(), f.GUIDE: "<h2>Another</h2>"}.__getitem__, model())


def test_main_writes_the_file_and_verify_refuses_one_whose_page_moved(tmp_path, monkeypatch):
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "swf.json")
    monkeypatch.setattr(f, "build", lambda read: {"_source": {}, "keys": [read(f.GUIDE)]})
    assert f.main([], lambda url: "a") == 0
    assert f.main(["--verify"], lambda url: "a") == 0
    assert f.main(["--verify"], lambda url: "b") == 1


def test_the_vendored_file_gives_every_key_the_reference_defines():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert [entry["key"] for entry in vendored["keys"]] == sorted(entry["key"] for entry in vendored["keys"])
    assert {f"swf:tagList.member.{place}" for place in range(5)} < {entry["key"] for entry in vendored["keys"]}
