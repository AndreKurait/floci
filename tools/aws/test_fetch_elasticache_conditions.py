#!/usr/bin/env python3
"""Tests for fetch_elasticache_conditions.py, on pages in AWS's markup and a model in botocore's."""
from __future__ import annotations

import json

import pytest

import fetch_elasticache_conditions as f

CREATE, MODIFY, SCALE = "CreateReplicationGroup", "ModifyReplicationGroup", "IncreaseReplicaCount"
TOKEN, NODES, TLS = "elasticache:AuthTokenEnabled", "elasticache:NumNodeGroups", "elasticache:TransitEncryptionEnabled"
MODES = ["preferred", "required"]
READINGS = {
    TOKEN: {"row": "The presence of an AuthToken", "members": ["AuthToken"],
            "cases": [f.case("true", AuthToken=["*"])], "default": "false", "elsewhere": "false"},
    NODES: {"row": "The number of node groups", "members": ["Groups" + f.COUNT, "NumNodeGroups"],
            "sentences": [((CREATE, "Groups"), "configured by Groups or NumNodeGroups.")]},
    TLS: {"row": "The TransitEncryptionEnabled parameter",
          "requests": {CREATE: {"paths": ["TransitEncryptionEnabled", "TransitEncryptionMode"],
                                "cases": [f.case("true", TransitEncryptionEnabled=["true"],
                                                 TransitEncryptionMode=["", "required"])]},
                       MODIFY: {"paths": ["TransitEncryptionMode"]}},
          "default": "false", "defaultOperations": [CREATE],
          "sentences": [(f.GUIDE_PAGE, "only if TLS is not being used")]}}
MODEL = {
    "operations": {name: {"input": {"shape": name + "Message"}} for name in (CREATE, MODIFY, SCALE, "DeleteUser")},
    "shapes": {
        CREATE + "Message": {"members": {
            "AuthToken": {"shape": "String"}, "NumNodeGroups": {"shape": "Integer"},
            "Groups": {"shape": "Groups", "documentation": "<p>The node groups\n configured by <code>Groups</code> or "
                                                           "<a>NumNodeGroups</a>.</p>"},
            "TransitEncryptionEnabled": {"shape": "Boolean"}, "TransitEncryptionMode": {"shape": "Mode"}}},
        MODIFY + "Message": {"members": {"AuthToken": {"shape": "String"}, "TransitEncryptionMode": {"shape": "Mode"}}},
        SCALE + "Message": {"members": {"NewReplicaCount": {"shape": "Integer"}}},
        "DeleteUserMessage": {"members": {"UserId": {"shape": "String"}}},
        "Groups": {"type": "list", "member": {"shape": "Group"}},
        "Group": {"type": "structure", "members": {"ReplicaCount": {"shape": "Integer"}}},
        "Mode": {"type": "string", "enum": MODES}, "String": {"type": "string"}, "Integer": {"type": "integer"},
        "Boolean": {"type": "boolean"}}}
REFERENCE = {
    "ConditionKeys": [{"Name": "aws:TagKeys"}, *({"Name": key} for key in READINGS)],
    "Resources": [{"Name": "replicationgroup", "ConditionKeys": [TOKEN, NODES, TLS]},
                  {"Name": "user", "ConditionKeys": ["aws:ResourceTag/${TagKey}"]}],
    "Actions": [
        {"Name": CREATE, "Resources": [{"Name": "replicationgroup"}]},
        # A row's own keys count in place of those of the type.
        {"Name": MODIFY, "Resources": [{"Name": "replicationgroup", "ConditionKeys": [TOKEN, TLS]}]},
        {"Name": SCALE, "Resources": [{"Name": "replicationgroup", "ConditionKeys": [TOKEN]}]},
        {"Name": "DeleteUser", "Resources": [{"Name": "user"}]}]}


def pages(**rows: str) -> dict[str, str]:
    given = {key: reading["row"] for key, reading in READINGS.items()} | rows
    return {
        f.KEYS_PAGE: "<table>" + "".join(f"<tr><td><a>{key}</a></td><td>{row}</td><td>Bool</td></tr>"
                                         for key, row in given.items()) + "</table>",
        f.REFERENCE: json.dumps(REFERENCE),
        f.GUIDE_PAGE: "<p>It will be allowed <i>only</i> if TLS is not being used</p>",
        f.TEMPLATE_PAGE: "<p></p>"}


def entries(readings: dict = READINGS) -> dict[str, list[dict]]:
    found: dict[str, list[dict]] = {}
    for entry in f.build(pages(), MODEL, readings)["keys"]:
        found.setdefault(entry["key"], []).append(entry)
    return found


def test_a_key_is_read_where_a_request_has_the_member_and_has_the_row_s_value_elsewhere():
    cases = [{"when": {"AuthToken": ["*"]}, "value": "true"}]
    assert entries()[TOKEN] == [
        {"key": TOKEN, "request": {name: {"paths": ["AuthToken"], "cases": cases} for name in (CREATE, MODIFY)},
         "default": "false", "row": "The presence of an AuthToken"},
        {"key": TOKEN, "operationValues": {SCALE: "false"}, "row": "The presence of an AuthToken"}]


def test_a_list_may_be_counted_and_a_sentence_of_botocore_say_so():
    # ModifyReplicationGroup's row leaves the key out, and the type's keys do not count beside it.
    assert entries()[NODES] == [
        {"key": NODES, "request": {CREATE: {"paths": ["Groups.count()", "NumNodeGroups"]}},
         "row": "The number of node groups",
         "sentences": [{"source": CREATE + " Groups", "sentence": "configured by Groups or NumNodeGroups."}]}]


def test_a_reading_of_one_operation_keeps_its_cases_and_the_operations_of_its_default():
    assert entries()[TLS] == [
        {"key": TLS, "request": {
            CREATE: {"paths": ["TransitEncryptionEnabled", "TransitEncryptionMode"],
                     "cases": [{"when": {"TransitEncryptionEnabled": ["true"], "TransitEncryptionMode": ["", "required"]},
                                "value": "true"}]},
            MODIFY: {"paths": ["TransitEncryptionMode"]}},
         "default": "false", "defaultOperations": [CREATE], "row": "The TransitEncryptionEnabled parameter",
         "sentences": [{"source": f.GUIDE_PAGE, "sentence": "only if TLS is not being used"}]}]


def test_a_row_worded_otherwise_is_refused():
    with pytest.raises(ValueError, match="says elasticache:NumNodeGroups \"Another\", not"):
        f.build(pages(**{NODES: "Another"}), MODEL, READINGS)


def test_a_key_defined_without_a_reading_is_refused():
    with pytest.raises(ValueError, match="without a reading"):
        f.build(pages(), MODEL, {key: reading for key, reading in READINGS.items() if key != TOKEN})


@pytest.mark.parametrize("sentence", [(f.GUIDE_PAGE, "only if TLS is being used"), (f.TEMPLATE_PAGE, "required"),
                                      ((CREATE, "Groups"), "configured by Shards"), ((CREATE, "Shards"), "configured")])
def test_a_sentence_no_longer_said_is_refused(sentence):
    with pytest.raises(ValueError, match="its wording changed"):
        f.build(pages(), MODEL, {**READINGS, NODES: {**READINGS[NODES], "sentences": [sentence]}})


@pytest.mark.parametrize("changed, problem", [
    ({"requests": {MODIFY: {"paths": ["NumNodeGroups"]}}}, "botocore's ModifyReplicationGroup has no NumNodeGroups"),
    ({"members": ["Shards"]}, "no request of an operation"),
    ({"operations": [MODIFY]}, "botocore's ModifyReplicationGroup has no Groups.count"),
    ({"requests": {CREATE: {"paths": ["TransitEncryptionMode"],
                            "cases": [f.case("true", TransitEncryptionMode=["", "strict"])]}}}, "botocore gives the")])
def test_a_member_or_a_value_botocore_does_not_give_is_refused(changed, problem):
    with pytest.raises(ValueError, match=problem):
        f.build(pages(), MODEL, {**READINGS, NODES: {**READINGS[NODES], **changed}})


def test_the_members_no_page_gives_a_key_from_are_not_read():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    read = {path for entry in vendored["keys"] for each in entry.get("request", {}).values() for path in each["paths"]}
    assert "AuthenticationMode.Type" in read
    assert not {path for path in read if "NumCacheClusters" in path or "Password" in path}


def test_main_writes_the_file_and_verify_refuses_a_page_that_moved(tmp_path, monkeypatch):
    output = tmp_path / "elasticache-condition-keys.json"
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", output)
    monkeypatch.setattr(f, "build", lambda given, model: {"_source": {}, "keys": given[f.KEYS_PAGE]})
    monkeypatch.setattr(f, "elasticache_model", lambda: MODEL)
    assert f.main([], lambda url: "a") == 0
    assert f.main(["--verify"], lambda url: "a") == 0
    assert f.main(["--verify"], lambda url: "b") == 1


def test_the_pages_are_taken_one_by_one_as_the_generator_gives_them(monkeypatch):
    monkeypatch.setattr(f, "elasticache_model", lambda: MODEL)
    monkeypatch.setattr(f, "READINGS", READINGS)
    given = pages()
    vendored = f.build(given, MODEL)
    assert f.fetch_all(given.__getitem__) == tuple(given[page] for page in f.PAGES)
    assert not f.stale(vendored, *(given[page] for page in f.PAGES))
    assert f.stale({**vendored, "keys": []}, *(given[page] for page in f.PAGES))
