"""Tests for regen_cloudcontrol_handler_requests.

Run with: pytest tools/aws -q  (or: make aws-data-test)
"""
from __future__ import annotations

import json

import pytest

import regen_cloudcontrol_handler_requests as r


def entry(operation="create", calls=("test:CreateThing",), identifier=("ThingArn",), properties=("ThingName", "Size")):
    return {"calls": {operation: list(calls)}, "identifier": list(identifier), "properties": list(properties)}


def table(*resources, types=("thing",)):
    return {call: {"types": list(types), "resources": list(resources)} for call in ("test:CreateThing",
                                                                                    "test:DeleteThing")}


def fill(variable, member, **more):
    return {"type": "thing", "fill": {variable: member}, **more}


PERMISSIONS = ["Test:CreateThing", "test:DeleteThing"]
REFUSALS = {"deniedCall": "Access denied for operation '{call}'.", "deniedCallStatus": 403}


def test_a_member_is_given_by_the_property_of_its_name():
    assert r.request("create", entry(), PERMISSIONS, table(fill("Id", "thingName"))) == {
        "call": "test:CreateThing", "members": {"thingName": "ThingName"}}


def test_a_member_is_given_by_the_property_named_as_the_variable_it_fills():
    assert r.request("create", entry(), PERMISSIONS, table(fill("ThingName", "Name")))["members"] == {
        "Name": "ThingName"}


def test_a_create_is_named_by_what_it_makes_and_not_by_another_resource_it_names():
    resources = table({"types": ["thing"], "arn": "size"}, fill("ThingName", "Name", made=True))

    assert r.request("create", entry(), PERMISSIONS, resources)["members"] == {"Name": "ThingName"}


def test_a_delete_reads_the_identifier_alone():
    delete = entry("delete", ["test:DeleteThing"])

    assert r.request("delete", delete, PERMISSIONS, table({"types": ["thing"], "arn": "Arn"}))["members"] == {
        "Arn": "ThingArn"}


def test_a_delete_naming_its_resource_in_two_ways_is_not_guessed():
    delete = entry("delete", ["test:DeleteThing"])
    left_out = r.request("delete", delete, PERMISSIONS,
                         table({"types": ["thing"], "arn": "Arn"}, fill("ThingName", "Name")))

    assert left_out == "makes test:DeleteThing, which names its resource by Arn or Name"


def test_a_call_on_no_resource_type_names_none():
    assert r.request("create", entry(), PERMISSIONS, table(types=()))["members"] == {}


@pytest.mark.parametrize("made, permissions, operations", [
    (entry(calls=("test:CreateThing", "test:TagThing")), PERMISSIONS, table(fill("ThingName", "Name"))),
    (entry(), ["test:DeleteThing"], table(fill("ThingName", "Name"))),
    (entry(), PERMISSIONS, {}),
    (entry(), PERMISSIONS, table()),
    (entry(properties=("Size",)), PERMISSIONS, table(fill("ThingName", "Name"))),
])
def test_what_no_source_settles_is_left_out_with_its_reason(made, permissions, operations):
    assert isinstance(r.request("create", made, permissions, operations), str)


def test_a_condition_key_is_given_by_the_property_named_as_the_member_it_reads():
    keys = {"test:Size": ["Size"], "test:Targets": ["Targets.*"], "test:Name": ["Name"], "test:Acl": ["^x-acl"],
            "test:Inner": ["Settings.Size"], "test:Force": ["Force"]}

    assert r.conditions(keys, {"Name": "Name"}, ["Name", "Size", "Targets", "Settings"]) == {
        "Size": "Size", "Targets": "Targets"}


def test_a_name_the_schema_does_not_require_is_one_a_create_may_generate():
    made = {**entry(properties=("ParentId", "ThingName"), identifier=("ThingName",)), "required": ["ParentId"]}
    resources = table({"type": "thing", "fill": {"ParentId": "ParentId", "ThingName": "Name"}})

    built = r.build({"types": {"AWS::Test::Thing": made}, "schemaTypes": {}, "unread": [], "refusals": REFUSALS},
                    {"types": {"AWS::Test::Thing": {"handlers": {"create": PERMISSIONS}}}},
                    {"operations": resources}, {"members": {}}, {"operations": {}})

    assert built["types"]["AWS::Test::Thing"]["operations"]["create"]["generated"] == ["ThingName"]
    assert "assigned" not in built["types"]["AWS::Test::Thing"]
    assert built["refusals"] == REFUSALS


SCHEMA = {"handlers": {"create": ["test:CreateThing", "test:TagThing", "test:DescribeThings", "iam:PassRole"],
                       "read": ["Test:DescribeThings"], "list": ["test:ListThings"],
                       "update": ["test:CreateThing", "test:ModifyThing", "test:DeleteThing", "test:DescribeThings"],
                       "delete": ["test:DeleteThing", "test:ListThings"]},
          "tagging": {"permissions": ["test:TagThing"]}}
NAMED = {"identifier": ["ThingArn"], "properties": ["AddDoorIds", "DoorIds", "HouseId", "LockId", "ThingName"],
         "required": ["DoorIds", "HouseId"]}
HOUSE = {"type": "house", "fill": {"HouseId": "HouseId"}}
DOORS = {"type": "door", "fill": {"DoorId": "DoorIds[]"}}
MADE = {"type": "thing", "fill": {}, "made": True}


def listed(operation, *resources, entry=NAMED, types=("thing",), schema=SCHEMA):
    call = {"create": "test:CreateThing", "update": "test:ModifyThing", "delete": "test:DeleteThing"}[operation]
    return r.listed_request(operation, entry, schema,
                            {call: {"types": list(types), "resources": list(resources)}})


def with_calls(**handlers):
    return {**SCHEMA, "handlers": {**SCHEMA["handlers"], **handlers}}


def test_a_handler_s_own_call_is_the_one_its_schema_lists_beside_those_reading_tagging_and_passing_a_role():
    assert r.called("create", SCHEMA) == ["test:CreateThing"]
    assert r.called("delete", SCHEMA) == ["test:DeleteThing"]


def test_an_update_s_own_call_is_the_one_that_is_not_the_create_s_or_the_delete_s():
    assert r.called("update", SCHEMA) == ["test:ModifyThing"]
    assert r.called("update", with_calls(update=["test:CreateThing"])) == ["test:CreateThing"]


def test_a_schema_gives_no_handler_another_call_than_the_emulator_says_it_makes():
    calls = json.loads(r.CALLS.read_text(encoding="utf-8"))["types"]
    schemas = json.loads(r.PERMISSIONS.read_text(encoding="utf-8"))["types"]
    given = {(resource_type, operation): r.called(operation, schemas[resource_type])
             for resource_type, entry in calls.items() for operation in ("create", "update", "delete")
             if operation in entry["calls"]}
    settled = {handler: own[0].lower() for handler, own in given.items() if len(own) == 1}

    assert len(settled) == 40
    assert {handler: call for handler, call in settled.items()
            if call not in [made.lower() for made in calls[handler[0]]["calls"][handler[1]]]} == {}


def test_a_listed_create_is_named_by_every_resource_it_names():
    assert listed("create", MADE, HOUSE, DOORS, types=("thing", "house", "door")) == {
        "call": "test:CreateThing", "members": {"HouseId": "HouseId", "DoorIds[]": "DoorIds"},
        "added": {"DoorIds[]": ["AddDoorIds"]}}


def test_a_member_no_property_gives_is_not_in_the_request():
    outpost = {"types": ["thing", "house"], "arn": "OutpostArn"}

    assert listed("create", outpost, MADE, HOUSE, types=("thing", "house"))["members"] == {"HouseId": "HouseId"}


def test_a_listed_delete_takes_an_id_from_the_arn_that_identifies_its_resource():
    assert listed("delete", fill("ThingId", "ThingId")) == {
        "call": "test:DeleteThing", "members": {"ThingId": "ThingArn"}, "ids": {"ThingId": "thing"}}
    assert "ids" not in listed("delete", {"types": ["thing"], "arn": "ThingArn"})


def test_a_listed_update_is_named_by_what_it_adds_to_a_list_and_what_it_removes():
    added = {"type": "door", "fill": {"DoorId": "AddDoorIds[]"}}
    removed = {"type": "door", "fill": {"DoorId": "RemoveDoorIds[]"}}

    assert listed("update", added, fill("ThingName", "ThingName"), removed, types=("thing", "door"),
                  entry={**NAMED, "identifier": ["ThingName"]}) == {
        "call": "test:ModifyThing", "members": {"ThingName": "ThingName"},
        "added": {"AddDoorIds[]": ["AddDoorIds", "DoorIds"]}, "removed": {"RemoveDoorIds[]": ["DoorIds"]}}


@pytest.mark.parametrize("left_out, reason", [
    (listed("create", MADE, HOUSE, schema=with_calls(create=["test:CreateThing", "test:PutThing"])),
     "its schema lists several calls: test:CreateThing, test:PutThing"),
    (listed("update", schema=with_calls(update=["test:TagThing", "test:DescribeThings"])),
     "its schema lists no call but those reading it and for its tags"),
    (listed("create", schema=with_calls(create=["test:PutThing"])),
     "makes test:PutThing, which names no operation the request table reads"),
    (listed("create", MADE, {"type": "lock", "fill": {"LockId": "LockId"}}, types=("thing", "lock")),
     "makes test:CreateThing, which names a resource by LockId, which the schema does not require"),
    (listed("create", MADE, types=("thing", "house")),
     "makes test:CreateThing, which acts on a resource no property names: house"),
    (listed("update", fill("ThingId", "ThingId"), HOUSE, types=("thing",)),
     "makes test:ModifyThing, which names a resource by HouseId, which the identifier does not hold"),
])
def test_what_a_schema_does_not_settle_is_left_out_with_its_reason(left_out, reason):
    assert left_out == reason


def test_a_type_the_emulator_has_no_provider_for_is_read_from_its_schema():
    operations = {"test:CreateThing": {"types": ["thing", "house"], "resources": [MADE, HOUSE]},
                  "test:DeleteThing": {"types": ["thing"], "resources": [{"types": ["thing"], "arn": "ThingArn"}]},
                  "test:ModifyThing": {"types": ["thing", "lock"], "resources": []}}

    built = r.build({"types": {}, "schemaTypes": {"AWS::Test::Thing": NAMED}, "unread": [], "refusals": REFUSALS},
                    {"types": {"AWS::Test::Thing": SCHEMA}}, {"operations": operations}, {"members": {}},
                    {"operations": {}})

    assert built["types"] == {"AWS::Test::Thing": {"identifier": ["ThingArn"], "assigned": ["ThingArn"], "operations": {
        "create": {"call": "test:CreateThing", "members": {"HouseId": "HouseId"}},
        "delete": {"call": "test:DeleteThing", "members": {"ThingArn": "ThingArn"}}}}}
    assert built["leftOut"]["AWS::Test::Thing update"] == (
        "makes test:ModifyThing, which acts on a resource no property names: lock, thing")


TAG_OPERATIONS = {"test:TagThing": {"tags": [{"member": "Tags{}"}]},
                  "test:UntagThing": {"tagKeys": [{"member": "TagKeys[]"}]},
                  "test:ListThingTags": {}}
TAGGING = {"permissions": ["test:TagThing", "Test:UntagThing", "test:ListThingTags"]}


def tagged(resources, formats=None):
    return {"operations": {call: {"types": ["thing"], "resources": resources}
                           for call in ("test:TagThing", "test:UntagThing")},
            "arnFormats": {"test": formats or {}}}


def test_each_side_of_an_update_s_tagging_is_the_permission_on_the_side_its_request_puts_it():
    left_out = {}
    found = r.tagging("AWS::Test::Thing", entry(identifier=("ThingUrl",)), {}, TAGGING,
                      tagged([{"type": "thing", "find": ["ThingUrl"]}]), TAG_OPERATIONS, left_out)

    assert found == {"tag": {"call": "test:TagThing", "members": {"ThingUrl": "ThingUrl"}},
                     "untag": {"call": "test:UntagThing", "members": {"ThingUrl": "ThingUrl"}}}
    assert left_out == {}


def test_an_arn_member_is_the_arn_of_the_type_the_identifier_names_whole():
    formats = {"thing": "arn:${Partition}:test:${Region}:${Account}:parent/${ParentId}/thing/${ThingId}",
               "parent": "arn:${Partition}:test:${Region}:${Account}:parent/${ParentId}"}
    requests = tagged([{"types": ["parent", "thing"], "arn": "ResourceArn"}], formats)

    found = r.tagging("AWS::Test::Thing", entry(identifier=("ParentId", "ThingId")), {}, TAGGING, requests,
                      TAG_OPERATIONS, {})

    assert found["tag"] == {"call": "test:TagThing", "members": {},
                            "arns": {"ResourceArn": {"type": "thing",
                                                     "fill": {"ParentId": "ParentId", "ThingId": "ThingId"}}}}


def test_an_arn_member_is_the_property_the_type_s_own_calls_give_its_whole_arn_by():
    requests = tagged([{"types": ["thing"], "arn": "ResourceArn"}])
    requests["operations"]["test:DeleteThing"] = {"types": ["thing"],
                                                  "resources": [{"types": ["thing"], "arn": "ThingArn"}]}
    own = {"create": {"call": "test:CreateThing", "members": {"ThingArn": "Size"}},
           "delete": {"call": "test:DeleteThing", "members": {"ThingArn": "Arn"}}}

    found = r.tagging("AWS::Test::Thing", entry(identifier=("Arn",)), own, TAGGING, requests, TAG_OPERATIONS, {})

    assert found["untag"] == {"call": "test:UntagThing", "members": {"ResourceArn": "Arn"}}


def test_an_arn_variable_is_given_by_the_property_the_type_s_own_calls_fill_it_by():
    requests = tagged([{"types": ["thing"], "arn": "ResourceArn"}],
                      {"thing": "arn:${Partition}:test:${Region}:${Account}:thing/${ThingId}"})
    requests["operations"]["test:DeleteThing"] = {"types": ["thing"], "resources": [fill("ThingId", "Id")]}
    own = {"delete": {"call": "test:DeleteThing", "members": {"Id": "Id"}}}

    found = r.tagging("AWS::Test::Thing", entry(identifier=("Id",)), own, TAGGING, requests, TAG_OPERATIONS, {})

    assert found["tag"]["arns"] == {"ResourceArn": {"type": "thing", "fill": {"ThingId": "Id"}}}


@pytest.mark.parametrize("identifier", [("ThingArn",), ("ThingId", "Other")])
def test_an_arn_neither_the_type_s_calls_nor_a_format_give_is_left_out(identifier):
    left_out = {}
    requests = tagged([{"types": ["thing"], "arn": "ResourceArn"}],
                      {"thing": "arn:${Partition}:test:${Region}:${Account}:thing/${ThingId}"})

    assert r.tagging("AWS::Test::Thing", entry(identifier=identifier), {}, TAGGING, requests, TAG_OPERATIONS,
                     left_out) == {}
    assert set(left_out) == {"AWS::Test::Thing tagging tag", "AWS::Test::Thing tagging untag"}


@pytest.mark.parametrize("schema, reason", [
    ({**TAGGING, "updatable": False}, "its schema says its tags are not updated"),
    ({"permissions": ["test:ListThingTags"]}, "lists no tagging permission of the tag side"),
    ({"permissions": ["test:TagThing", "test:TagOther", "test:UntagThing"]},
     "lists several tagging permissions of the tag side: test:TagThing, test:TagOther"),
])
def test_a_side_no_source_settles_is_left_out_with_its_reason(schema, reason):
    left_out = {}
    operations = {**TAG_OPERATIONS, "test:TagOther": {"tags": [{"member": "Tags[]"}]}}

    r.tagging("AWS::Test::Thing", entry(identifier=("ThingUrl",)), {}, schema,
              tagged([{"type": "thing", "find": ["ThingUrl"]}]), operations, left_out)

    assert reason in left_out.values()


def test_every_handler_the_emulator_gives_calls_for_is_read_with_the_account_it_gives_of_a_withheld_call():
    listing = {**entry("list", ["test:ListThings"]), "required": [], "account": {"client": "Test", "status": 400}}
    resources = {"test:ListThings": {"types": [], "resources": []}}

    built = r.build({"types": {"AWS::Test::Thing": listing}, "schemaTypes": {}, "unread": [], "refusals": REFUSALS},
                    {"types": {"AWS::Test::Thing": {"handlers": {"list": ["test:ListThings"]}}}},
                    {"operations": resources}, {"members": {}}, {"operations": {}})

    assert built["types"]["AWS::Test::Thing"]["operations"] == {"list": {"call": "test:ListThings", "members": {}}}
    assert built["types"]["AWS::Test::Thing"]["account"] == {"client": "Test", "status": 400}
    assert built["types"]["AWS::Test::Thing"]["assigned"] == ["ThingArn"]


def test_check_fails_on_a_changed_table(tmp_path):
    output = tmp_path / "requests.json"
    assert r.main(["--output", str(output)]) == 0
    assert r.main(["--check", "--output", str(output)]) == 0

    output.write_text(output.read_text(encoding="utf-8").replace("sqs:CreateQueue", "sqs:SendMessage"),
                      encoding="utf-8")

    assert r.main(["--check", "--output", str(output)]) == 1


def test_the_vendored_table_is_what_its_sources_give():
    assert r.main(["--check"]) == 0
