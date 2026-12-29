#!/usr/bin/env python3
"""Tests for fetch_elasticloadbalancing_conditions.py, on pages in AWS's markup and models in botocore's."""
from __future__ import annotations

import json

import pytest

import fetch_elasticloadbalancing_conditions as f

LISTENER, CHANGE, CREATE, ADD = "CreateListener", "ModifyListener", "CreateLoadBalancer", "CreateLoadBalancerListeners"
NEWER = {f.PROTOCOL: [LISTENER, CHANGE], f.POLICY: [LISTENER, CHANGE]}
CLASSIC = {f.PROTOCOL: [CREATE, ADD], f.POLICY: f.UNREAD[f.POLICY]}


def newer_model(protocol: str = f.READINGS[f.PROTOCOL]["words"]["elbv2"]) -> dict:
    members = {"Protocol": {"shape": "ProtocolEnum", "documentation": f"<p>{protocol} For more, see the guide.</p>"},
               "SslPolicy": {"shape": "Name", "documentation": "<p>[HTTPS and TLS listeners] The security policy that "
                             "defines which protocols and\n ciphers are supported.</p>"}}
    return {"operations": {name: {"input": {"shape": name + "Input"}} for name in (LISTENER, CHANGE)},
            "shapes": {**{name + "Input": {"type": "structure", "members": members} for name in (LISTENER, CHANGE)},
                       "ProtocolEnum": {"type": "string", "enum": ["HTTP", "TCP_UDP"]}, "Name": {"type": "string"}}}


def classic_model(member: str = "Protocol") -> dict:
    words = f.READINGS[f.PROTOCOL]["words"]["elb"]
    return {"operations": {name: {"input": {"shape": "Access"}} for name in (CREATE, ADD)},
            "shapes": {"Access": {"type": "structure", "members": {"Listeners": {"shape": "Listeners"}}},
                       "Listeners": {"type": "list", "member": {"shape": "Listener"}},
                       "Listener": {"type": "structure", "members": {
                           member: {"shape": "Protocol", "documentation": f"<p>{words}</p>"}}},
                       "Protocol": {"type": "string"}}}


def models(**changed: dict) -> dict[str, dict]:
    return {"elbv2": newer_model(), "elb": classic_model()} | changed


def pages(newer: dict = NEWER, classic: dict = CLASSIC, rows: dict | None = None) -> dict[str, str]:
    given = {key: reading["row"] for key, reading in f.READINGS.items()} | (rows or {})
    sections = "".join(
        "".join(f"<p>{said}</p>" for said in reading["sentences"][:1])
        + "".join(f"<p>API version {version}</p><ul>"
                  + "".join(f"<li><p><code>{name}</code></p></li>" for name in named) + "</ul>"
                  for version, named in (("2015-12-01", newer[key]), ("2012-06-01", classic[key])))
        + "<p>The following example policy allows it.</p>"
        + "".join(f"<p>{said}</p>" for said in reading["sentences"][1:])
        for key, reading in f.READINGS.items())
    return {f.KEYS_PAGE: "<table>" + "".join(f"<tr><td><a>{key}</a></td><td>{row}</td><td>ArrayOfString</td></tr>"
                                             for key, row in given.items()) + "</table>",
            f.REFERENCE: json.dumps({"Resources": [], "Actions": [
                {"Name": name, "Resources": [], "ActionConditionKeys": [key for key in f.READINGS
                                                                        if name in (*NEWER[key], *CLASSIC[key])]}
                for name in (LISTENER, CHANGE, CREATE, ADD, *f.UNREAD[f.POLICY])]}),
            f.GUIDE_PAGE: sections}


def test_a_listeners_keys_are_read_from_the_member_of_each_api():
    entries = f.build(pages(), models())["keys"]
    assert [(entry["key"], entry["client"], entry["request"]) for entry in entries] == [
        (f.PROTOCOL, "elbv2", {LISTENER: {"paths": ["Protocol"]}, CHANGE: {"paths": ["Protocol"]}}),
        (f.PROTOCOL, "elb", {CREATE: {"paths": ["Listeners.*.Protocol"]}, ADD: {"paths": ["Listeners.*.Protocol"]}}),
        (f.POLICY, "elbv2", {LISTENER: {"paths": ["SslPolicy"]}, CHANGE: {"paths": ["SslPolicy"]}})]


def test_a_protocol_has_the_names_of_both_apis_and_a_policy_none():
    assert [entry.get("spelledAs") for entry in f.build(pages(), models())["keys"]] == [
        ["HTTP", "TCP_UDP", "HTTPS", "TCP", "SSL"], ["HTTP", "TCP_UDP", "HTTPS", "TCP", "SSL"], None]


@pytest.mark.parametrize("given, changed, problem", [
    ({"rows": {f.PROTOCOL: "Another"}}, {}, "says elasticloadbalancing:ListenerProtocol \"Another\""),
    ({"newer": {**NEWER, f.PROTOCOL: [LISTENER]}}, {}, "is supported by"),
    ({"classic": {**CLASSIC, f.POLICY: []}}, {}, "is supported by"),
    ({}, {"elb": classic_model("InstanceProtocol")}, "elb CreateLoadBalancer has no Listeners.\\*.Protocol"),
    ({}, {"elbv2": newer_model("The protocol of the targets.")}, "no longer says")])
def test_a_page_or_a_model_that_says_something_else_is_refused(given, changed, problem):
    with pytest.raises(ValueError, match=problem):
        f.build(pages(**given), models(**changed))


def test_a_sentence_of_the_guide_that_changed_is_refused():
    given = pages()
    given[f.GUIDE_PAGE] = given[f.GUIDE_PAGE].replace("in a single call", "at once")
    with pytest.raises(ValueError, match="its wording changed"):
        f.build(given, models())


def test_main_writes_the_file_and_verify_refuses_a_page_that_moved(tmp_path, monkeypatch):
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "elasticloadbalancing-condition-keys.json")
    monkeypatch.setattr(f, "build", lambda given, model: {"_source": {}, "keys": given[f.KEYS_PAGE]})
    monkeypatch.setattr(f, "balancing_models", models)
    assert f.main([], lambda url: "a") == 0
    assert f.main(["--verify"], lambda url: "a") == 0
    assert f.main(["--verify"], lambda url: "b") == 1


def test_main_reports_a_page_it_cannot_read():
    def unreachable(url: str) -> str:
        raise OSError(url)
    assert f.main([], unreachable) == 2
