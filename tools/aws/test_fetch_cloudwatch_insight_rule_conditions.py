#!/usr/bin/env python3
"""Tests for fetch_cloudwatch_insight_rule_conditions.py, on the guide's sentences, rows in the Service Authorization
Reference's markup and a model in botocore's."""
from __future__ import annotations

import json

import pytest

import fetch_cloudwatch_insight_rule_conditions as f

LIST, PUT_MANAGED = "ListManagedInsightRules", "PutManagedInsightRules"
LISTED = {f.PUT: [f.NAMES], LIST: [f.MANAGED], PUT_MANAGED: [f.MANAGED]}


def pages(rows: dict | None = None, listed: dict | None = None, defined: tuple[str, ...] = (f.NAMES, f.MANAGED),
          **said: str) -> dict[str, str]:
    cells = "".join(f"<tr><td>{key}</td><td>{row}</td><td>String</td></tr>" for key, row in (f.ROWS | (rows or {})).items())
    says = {page: " ".join(sentences) for page, sentences in f.SAYS.items()}
    return {f.GUIDE: f"<p>{said.get('guide', says[f.GUIDE])}</p>", f.SYNTAX: f"<p>{said.get('syntax', says[f.SYNTAX])}</p>",
            f.KEYS_PAGE: f"<table>{cells}</table>", f.REFERENCE: json.dumps({
                "ConditionKeys": [{"Name": key, "Types": ["ArrayOfString"]} for key in defined], "Resources": [],
                "Actions": [{"Name": name, "ActionConditionKeys": keys}
                            for name, keys in (LISTED | (listed or {})).items()]})}


def model(rule: str = f.WORDS["RuleDefinition"], member: str = "ResourceARN") -> dict:
    arn = {"shape": "Text", "documentation": f"<p> {f.WORDS['ResourceARN']} </p>"}
    return {"operations": {name: {"input": {"shape": name}} for name in LISTED}, "shapes": {
        "Text": {"type": "string"}, "Rules": {"type": "list", "member": {"shape": "Rule"}},
        "Rule": {"type": "structure", "members": {member: arn}}, LIST: {"type": "structure", "members": {"ResourceARN": arn}},
        PUT_MANAGED: {"type": "structure", "members": {"ManagedRules": {"shape": "Rules"}}},
        f.PUT: {"type": "structure", "members": {"RuleDefinition": {"shape": "Text", "documentation": rule}}}}}


def test_each_key_is_read_from_its_own_list_of_the_rule():
    built = f.build(pages().__getitem__, model())
    assert built["keys"] == [
        {"key": f.ARNS, "request": {f.PUT: {"paths": ["RuleDefinition#LogGroupARNs.*"]}}, "undefined": ["ArrayOfString"]},
        {"key": f.NAMES, "request": {f.PUT: {"paths": ["RuleDefinition#LogGroupNames.*"]}}},
        {"key": f.MANAGED, "request": {LIST: {"paths": ["ResourceARN"]},
                                       PUT_MANAGED: {"paths": ["ManagedRules.*.ResourceARN"]}}}]


def test_a_key_the_reference_comes_to_define_is_no_longer_said_to_be_undefined():
    built = f.build(pages(listed={f.PUT: [f.NAMES, f.ARNS]}, defined=(f.NAMES, f.ARNS, f.MANAGED)).__getitem__, model())
    assert not [entry for entry in built["keys"] if "undefined" in entry]


@pytest.mark.parametrize("changed, says, problem", [
    ({"guide": f.SAYS[f.GUIDE][0]}, {}, "no longer says"),
    ({"syntax": "LogGroupNames An array of strings."}, {}, "no longer says"),
    ({"rows": {f.NAMES: "Filters access by the rule"}}, {}, "says other words of a key"),
    ({"listed": {f.PUT: []}}, {}, "lists cloudwatch:requestInsightRuleLogGroups on []"),
    ({"listed": {f.PUT: [f.NAMES, f.ARNS]}}, {}, "lists cloudwatch:requestInsightRuleLogGroupARNs on ['PutInsightRule']"),
    ({"listed": {LIST: []}}, {}, "lists cloudwatch:requestManagedResourceARNs on ['PutManagedInsightRules']"),
    ({"defined": (f.MANAGED,), "listed": {f.PUT: []}}, {}, "lists cloudwatch:requestInsightRuleLogGroups on []"),
    ({}, {"rule": "The rule."}, "no longer says"),
    ({}, {"member": "Arn"}, "has no ManagedRules.*.ResourceARN")])
def test_a_page_or_a_model_that_says_something_else_is_refused(changed, says, problem):
    with pytest.raises(ValueError) as refused:
        f.build(pages(**changed).__getitem__, model(**says))
    assert problem in str(refused.value)


def test_main_writes_the_file_and_verify_refuses_one_whose_page_moved(tmp_path, monkeypatch):
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "rules.json")
    monkeypatch.setattr(f, "build", lambda read: {"_source": {}, "keys": [read(f.GUIDE)], "says": {}})
    assert f.main([], lambda url: "a") == 0
    assert f.main(["--verify"], lambda url: "a") == 0
    assert f.main(["--verify"], lambda url: "b") == 1
