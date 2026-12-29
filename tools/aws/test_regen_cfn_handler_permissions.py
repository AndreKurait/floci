"""Tests for regen_cfn_handler_permissions.

Run with: pytest tools/aws -q  (or: make aws-data-test)
"""
from __future__ import annotations

import json

import pytest

import regen_cfn_handler_permissions as r

IDENTIFIER = {"primaryIdentifier": ["/properties/Id"]}
THING = {
    "typeName": "AWS::Test::Thing",
    "primaryIdentifier": ["/properties/Name", "/properties/Owner/Id"],
    "handlers": {
        "delete": {"permissions": ["test:DeleteThing"]},
        "create": {"permissions": ["test:CreateThing", "Test:TagResource"], "timeoutInMinutes": 30},
    },
    "tagging": {"taggable": True, "tagProperty": "/properties/Tags", "permissions": ["Test:TagResource"]},
}
TAG = {"type": "object", "properties": {"Value": {"type": "string"}, "Key": {"type": "string"}}}
TAGS = {"type": "array", "items": {"$ref": "#/definitions/Tag"}}
TAGGED = {**IDENTIFIER, "typeName": "AWS::Test::Tagged", "properties": {"Tags": TAGS}, "definitions": {"Tag": TAG},
          "tagging": {}, "handlers": {"update": {"permissions": []}}}
LEGACY = {**IDENTIFIER, "typeName": "AWS::Test::Legacy", "tagging": {"taggable": False}}
OTHER = {**IDENTIFIER, "typeName": "AWS::Test::Other", "handlers": {"read": {"permissions": []}}}


@pytest.fixture
def run(tmp_path):
    """Runs main on `schemas`, with AWS::Test::Thing the one resource type Floci provisions."""
    source = tmp_path / "schemas"
    source.mkdir()
    inventory = tmp_path / "inventory.tsv"
    inventory.write_text("AWS::Test::Thing\tTestCfnProvisioner\nAWS::CDK::Metadata\tStub\n", encoding="utf-8")
    output = tmp_path / "permissions.json"

    def main(schemas, *flags):
        for path in source.glob("*.json"):
            path.unlink()
        for index, schema in enumerate(schemas):
            (source / f"{index}.json").write_text(json.dumps(schema), encoding="utf-8")
        return r.main([*flags, "--source-dir", str(source), "--output", str(output), "--inventory", str(inventory)])

    main.output = output
    return main


def test_an_entry_holds_the_identifier_each_handlers_permissions_and_those_of_tagging():
    assert r.entry(THING) == {
        "identifier": ["Name", "Owner/Id"],
        "handlers": {"create": ["test:CreateThing", "Test:TagResource"], "delete": ["test:DeleteThing"]},
        "tagging": {"property": "/properties/Tags", "permissions": ["Test:TagResource"]}}


def test_a_schema_without_handlers_or_tagging_permissions_has_neither():
    assert r.entry(LEGACY) == {"identifier": ["Id"], "handlers": {}}


@pytest.mark.parametrize("declared, form", [
    (TAGS, "list"),
    ({"$ref": "#/definitions/Tags"}, "list"),
    ({"type": "array", "items": {"type": "object"}}, "list"),
    ({"type": "array", "items": {"properties": {**TAG["properties"], "PropagateAtLaunch": {}}}}, "launch-list"),
    ({"type": "object", "patternProperties": {".*": {"type": "string"}}}, "map"),
    ({"type": "object"}, "map"),
    ({"type": "object", "properties": {"Items": TAGS}}, "other"),
    ({"type": "array", "items": {"properties": {"TagKey": {}, "TagValue": {}}}}, "other"),
])
def test_the_tags_of_a_type_say_the_form_of_their_property(declared, form):
    schema = {**TAGGED, "properties": {"Tags": declared}, "definitions": {"Tag": TAG, "Tags": TAGS}}

    assert r.entry(schema)["tags"] == {"property": "/properties/Tags", "form": form}


@pytest.mark.parametrize("pointer", ["/properties/Specifications/*/Tags", "/properties/Specifications/0/Tags"])
def test_the_tags_of_a_type_may_be_below_a_list(pointer):
    entry = {"$ref": "#/definitions/Specification"}
    schema = {**TAGGED, "properties": {"Specifications": {"type": "array", "items": entry}},
              "definitions": {"Tag": TAG, "Specification": {"type": "object", "properties": {"Tags": TAGS}}},
              "tagging": {"taggable": True, "tagProperty": pointer}}

    assert r.tags(schema) == {"property": pointer, "form": "list"}


@pytest.mark.parametrize("changes", [
    {"tagging": {"taggable": False}},
    {"tagging": {"tagProperty": "/properties/Labels"}},
    {"properties": {}},
])
def test_a_type_that_can_have_no_tags_has_none(changes):
    assert "tags" not in r.entry({**TAGGED, **changes})


@pytest.mark.parametrize("older, tagged", [({"taggable": True}, True), ({"taggable": False}, False), ({}, False)])
def test_a_schema_without_tagging_may_say_so_outside_of_it(older, tagged):
    schema = {name: value for name, value in {**TAGGED, **older}.items() if name != "tagging"}

    assert (r.tags(schema) is not None) is tagged


@pytest.mark.parametrize("changes, updatable", [
    ({}, True),
    ({"handlers": {"create": {"permissions": []}}}, False),
    ({"createOnlyProperties": ["/properties/Tags"]}, False),
    ({"tagging": {"tagUpdatable": False}}, False),
])
def test_tags_that_only_a_new_resource_can_be_given_say_so(changes, updatable):
    assert r.tags({**TAGGED, **changes}).get("update", True) is updatable


@pytest.mark.parametrize("tagging, system", [({}, True), ({"cloudFormationSystemTags": True}, True),
                                             ({"cloudFormationSystemTags": False}, False)])
def test_a_type_that_cloudformation_gives_no_tags_of_its_own_says_so(tagging, system):
    given = r.tags({**TAGGED, "tagging": {**TAGGED.get("tagging", {}), **tagging}})
    assert given.get("system", True) is system


@pytest.mark.parametrize("named", [None, [], "/properties/Id", ["Id"], [1]])
def test_a_schema_whose_identifier_names_no_property_is_refused(named):
    with pytest.raises(ValueError, match="AWS::Test::Thing's primary identifier"):
        r.entry({**THING, "primaryIdentifier": named})


def test_tagging_permissions_without_a_tag_property_name_none():
    schema = {**IDENTIFIER, "typeName": "AWS::Test::Thing", "tagging": {"permissions": ["test:TagResource"]}}

    assert r.entry(schema)["tagging"] == {"permissions": ["test:TagResource"]}


def test_tags_a_type_does_not_update_are_said_and_those_it_does_are_not():
    thing = {**IDENTIFIER, "typeName": "AWS::Test::Thing"}
    fixed = {**thing, "tagging": {"tagUpdatable": False, "permissions": ["test:TagResource"]}}
    updated = {**thing, "tagging": {"tagUpdatable": True, "permissions": ["test:TagResource"]}}

    assert r.entry(fixed)["tagging"] == {"permissions": ["test:TagResource"], "updatable": False}
    assert r.entry(updated)["tagging"] == {"permissions": ["test:TagResource"]}
    with pytest.raises(ValueError, match="tagUpdatable"):
        r.entry({**thing, "tagging": {"tagUpdatable": "no", "permissions": []}})


def test_an_empty_string_among_the_permissions_is_left_out():
    schema = {**IDENTIFIER, "typeName": "AWS::Test::Thing", "handlers": {"delete": {"permissions": [""]}}}

    assert r.entry(schema) == {"identifier": ["Id"], "handlers": {"delete": []}}


@pytest.mark.parametrize("handlers", [
    {"invoke": {"permissions": ["test:CreateThing"]}},
    {"create": {}},
    {"create": {"permissions": "test:CreateThing"}},
    {"create": {"permissions": ["CreateThing"]}},
    {"create": {"permissions": ["test:"]}},
    {"create": {"permissions": ["test:CreateThing:extra"]}},
    {"create": {"permissions": ["test:Create Thing"]}},
    {"create": {"permissions": [" test:CreateThing"]}},
    {"create": {"permissions": ["test:CreateThing\n"]}},
])
def test_a_schema_written_otherwise_is_refused(handlers):
    with pytest.raises(ValueError, match="AWS::Test::Thing"):
        r.entry({**IDENTIFIER, "typeName": "AWS::Test::Thing", "handlers": handlers})


@pytest.mark.parametrize("action", [
    "ec2:Describe*", "s3:*", "s3:REST.PUT.OBJECT", "vpc-lattice:AssociateViaAWSService-EventsAndStates"])
def test_every_spelling_the_schemas_use_is_kept(action):
    schema = {**IDENTIFIER, "typeName": "AWS::Test::Thing", "handlers": {"create": {"permissions": [action]}}}

    assert r.entry(schema) == {"identifier": ["Id"], "handlers": {"create": [action]}}


def test_two_schemas_of_one_type_are_refused():
    with pytest.raises(ValueError, match="AWS::Test::Thing has two schemas"):
        r.build([THING, THING], "schemas test")


def test_the_rendered_document_reads_back_with_a_line_per_handler():
    document = r.build([THING, LEGACY, OTHER, TAGGED], "schemas test")

    text = r.render(document)

    assert json.loads(text) == document
    assert list(document["types"]) == [
        "AWS::Test::Legacy", "AWS::Test::Other", "AWS::Test::Tagged", "AWS::Test::Thing"]
    assert '        "create": ["test:CreateThing", "Test:TagResource"],\n' in text


def test_the_vendored_file_is_well_formed_and_as_rendered():
    text = r.OUTPUT.read_text(encoding="utf-8")

    assert r.main(["--check"]) == 0
    assert r.render(json.loads(text)) == text


def test_check_names_what_is_wrong(run, capsys):
    run.output.write_text(json.dumps({"types": {
        "AWS::Test::NoHandlers": {},
        "AWS::Test::NoIdentifier": {"identifier": [], "handlers": {}},
        "AWS::Test::Unknown": {"handlers": {"invoke": ["test:Invoke"]}},
        "AWS::Test::Action": {"handlers": {"create": ["test:CreateThing:extra"]}},
        "AWS::Test::Tagging": {"handlers": {}, "tagging": {"property": "Tags", "permissions": []}},
        "AWS::Test::Updatable": {"handlers": {}, "tagging": {"permissions": ["test:TagResource"], "updatable": True}},
        "AWS::Test::Tags": {"handlers": {}, "tags": {"property": "/properties/Tags", "form": "set"}},
    }}), encoding="utf-8")

    assert run([], "--check") == 1

    problems = capsys.readouterr().err
    assert "AWS::Test::Thing is missing" in problems
    assert "AWS::CDK::Metadata" not in problems
    assert "AWS::Test::NoHandlers does not have the layout of an entry" in problems
    assert "AWS::Test::NoIdentifier's identifier does not list properties" in problems
    assert "AWS::Test::Unknown has the unknown handler 'invoke'" in problems
    assert "AWS::Test::Action's create handler does not list actions" in problems
    assert "AWS::Test::Tagging's tagging does not have a property, a list of actions" in problems
    assert "AWS::Test::Updatable's tagging does not have a property, a list of actions" in problems
    assert "AWS::Test::Tags's tags do not have a property and a known form" in problems


@pytest.mark.parametrize("flag", ["--check", "--verify"])
@pytest.mark.parametrize("content", ["[]", "null", "{}", '{"types": []}'])
def test_a_file_without_types_is_refused(run, capsys, flag, content):
    run.output.write_text(content, encoding="utf-8")

    assert run([THING], flag) == 1
    assert "types is missing" in capsys.readouterr().err


def test_check_refuses_a_file_that_is_not_json(run, capsys):
    run.output.write_text("{", encoding="utf-8")

    assert run([], "--check") == 1
    assert "is not JSON" in capsys.readouterr().err


def test_verify_fails_on_a_changed_type_floci_provisions(run, capsys):
    assert run([THING, OTHER]) == 0
    assert run([THING, OTHER], "--verify") == 0

    without_delete = {**THING, "handlers": {"create": THING["handlers"]["create"]}}

    assert run([without_delete, OTHER], "--verify") == 1
    assert "AWS::Test::Thing" in capsys.readouterr().err
    assert run([OTHER], "--verify") == 1


def test_verify_reports_a_changed_type_floci_does_not_provision(run, capsys):
    assert run([THING, OTHER]) == 0
    capsys.readouterr()

    assert run([THING, LEGACY], "--verify") == 0
    assert "2 resource types Floci does not provision: AWS::Test::Legacy, AWS::Test::Other" in capsys.readouterr().out


def test_verify_exits_2_when_the_schemas_cannot_be_read(run):
    assert run([THING]) == 0

    assert run([], "--verify") == 2
    assert run([{**IDENTIFIER, "typeName": "AWS::Test::Thing", "handlers": []}], "--verify") == 2


def test_a_sync_without_a_type_floci_provisions_writes_nothing(run):
    assert run([OTHER]) == 1
    assert not run.output.exists()
