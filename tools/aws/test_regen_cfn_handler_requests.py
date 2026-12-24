"""Tests for regen_cfn_handler_requests.

Run with: pytest tools/aws -q  (or: make aws-data-test)
"""
from __future__ import annotations

import pytest

import regen_cfn_handler_requests as r


def entry(operation="create", calls=("test:CreateThing",), identifier=("ThingArn",), properties=("ThingName", "Size")):
    return {"calls": {operation: list(calls)}, "identifier": list(identifier), "properties": list(properties)}


def table(*resources, types=("thing",)):
    return {call: {"action": call, "types": list(types), "resources": list(resources)}
            for call in ("test:CreateThing", "test:DeleteThing")}


def fill(variable, member, **more):
    return {"type": "thing", "fill": {variable: member}, **more}


PERMISSIONS = ["Test:CreateThing", "test:DeleteThing"]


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
    made = {**entry(properties=("ParentId", "ThingName")), "required": ["ParentId"]}
    resources = table({"type": "thing", "fill": {"ParentId": "ParentId", "ThingName": "Name"}})

    built = r.build({"types": {"AWS::Test::Thing": made}, "unread": []},
                    {"types": {"AWS::Test::Thing": {"handlers": {"create": PERMISSIONS}}}},
                    {"operations": resources}, {"members": {}},
                    {"writes": {}, "tagging": {}, "permissions": {}, "unknown": {}}, {"operations": {}}, {})

    assert built["types"]["AWS::Test::Thing"]["operations"]["create"]["generated"] == ["ThingName"]


THING = "AWS::Test::Thing"


def needs(handlers, resource_type=THING, operations=None, identifier=("ThingArn",), properties=("ThingName", "Size"),
          tagging=None, keys=None, tagged=None, grants=(), unknown=(), part="needs"):
    """What each operation of the type needs, given the actions its schema lists for each handler."""
    entry = {"handlers": handlers, "identifier": list(identifier), **({"tagging": tagging} if tagging else {})}
    actions = sorted({action for listed in handlers.values() for action in listed} - set(unknown))
    writes, tags = {}, {}
    for action in actions:
        namespace, name = action.split(":")
        if not name.startswith(("Get", "List", "Describe")):
            (tags if "tag" in name.lower() else writes).setdefault(namespace, []).append(name)
    given = {action: {"action": action, "types": [], "resources": []} for action in actions}
    given |= {call: {"action": call, "types": ["thing"], "resources": resources}
              for call, resources in (operations or {}).items()}
    built = r.build({"types": {}, "unread": []}, {"types": {resource_type: entry}}, {"operations": given},
                    {"members": keys or {}},
                    {"writes": writes, "tagging": tags, "permissions": {name: list(grants) for name in writes},
                     "unknown": {"test": [action.split(":")[1].lower() for action in unknown]}},
                    {"operations": tagged or {}},
                    {resource_type: list(properties)}, services=(resource_type.split("::")[1],))
    return built["types"].get(resource_type, {}).get(part, {}), built["unasked"]


def actions(needed):
    return {operation: [need["action"] for need in found] for operation, found in needed.items()}


def test_a_handler_needs_the_one_action_of_its_service_that_changes_something():
    needed, unasked = needs({"create": ["test:CreateThing", "test:GetThing", "test:TagThing", "kms:CreateGrant"]})

    assert actions(needed) == {"create": ["test:CreateThing"]}
    assert unasked == {}


def test_of_several_a_create_or_a_delete_needs_the_one_named_after_the_type():
    needed, _ = needs({"create": ["test:CreateThing", "test:PutThingSettings"],
                       "delete": ["test:DeleteThing", "test:DeleteThingSettings", "test:UpdateThing"]})

    assert actions(needed) == {"create": ["test:CreateThing"], "delete": ["test:DeleteThing"]}


def test_an_update_that_may_be_made_as_another_role_is_not_asked_for():
    needed, unasked = needs({"create": ["test:CreateThing", "sts:AssumeRole"],
                             "update": ["test:ModifyThing", "sts:AssumeRole"]})

    assert actions(needed) == {"create": ["test:CreateThing"]}
    assert unasked == {f"{THING} update": "its handler may make the change as a role the template names"}


def test_the_configuration_of_the_type_is_the_type():
    needed, _ = needs({"create": ["test:CreateThingConfiguration", "test:SetThingPayer"]})

    assert actions(needed) == {"create": ["test:CreateThingConfiguration"]}


def test_making_the_same_out_of_another_one_is_as_good():
    needed, _ = needs({"create": ["test:CreateThing", "test:ImportThing", "test:RestoreThingFromBackup",
                                  "test:CreateThingFromSource", "test:CreateThingReadReplica"]})

    assert actions(needed) == {"create": ["test:CreateThing", "test:ImportThing", "test:RestoreThingFromBackup",
                                          "test:CreateThingFromSource", "test:CreateThingReadReplica"]}


def test_a_type_named_more_closely_than_its_action_is_made_by_the_one_that_makes_its_kind():
    needed, _ = needs({"create": ["test:CreatePolicy", "test:AttachRolePolicy"],
                       "delete": ["test:DetachRolePolicy", "test:DeletePolicyVersion", "test:DeletePolicy"]},
                      "AWS::Test::ManagedPolicy")

    assert actions(needed) == {"create": ["test:CreatePolicy"], "delete": ["test:DeletePolicy"]}


def test_doing_something_to_the_thing_or_to_a_part_of_it_is_not():
    needed, _ = needs({"create": ["test:CreateThing", "test:StartThing", "test:CreateThingPolicy",
                                  "test:RegisterPartWithThing"],
                       "delete": ["test:DeleteThing", "test:DetachThing", "test:DeleteThingPolicy"]})

    assert actions(needed) == {"create": ["test:CreateThing"], "delete": ["test:DeleteThing"]}


def test_an_update_needs_one_of_all_it_may_make():
    needed, _ = needs({"update": ["test:UpdateThing", "test:PutThingSettings"]})

    assert actions(needed) == {"update": ["test:UpdateThing", "test:PutThingSettings"]}


def test_an_association_needs_the_action_that_joins_what_it_names():
    needed, _ = needs({"create": ["test:AssociateWebAcl", "test:UpdateWebAcl"],
                       "delete": ["test:DisassociateWebAcl", "test:UpdateWebAcl"]}, "AWS::Test::WebAclAssociation")

    assert actions(needed) == {"create": ["test:AssociateWebAcl"], "delete": ["test:DisassociateWebAcl"]}


def test_what_a_page_says_goes_before_what_the_names_do(monkeypatch):
    joined = "AWS::Test::WebAclAssociation"
    monkeypatch.setattr(r, "PAGES", {(joined, "create"): {"alone": "WebAclArn"},
                                     (joined, "delete"): {"instead": ("api:SetWebAcl",), "on": "ResourceArn"}})
    operations = {"test:AssociateWebAcl": [{"types": ["thing"], "arn": "WebAclArn"},
                                           {"types": ["other"], "arn": "ResourceArn"}]}

    needed, _ = needs({"create": ["test:AssociateWebAcl", "api:SetWebAcl"],
                       "delete": ["test:DisassociateWebAcl", "test:AssociateWebAcl", "api:SetWebAcl", "lb:SetWebAcl"]},
                      joined, operations, properties=("WebAclArn", "ResourceArn"))

    assert needed["create"] == [{"action": "test:AssociateWebAcl", "call": "test:AssociateWebAcl",
                                 "members": {"WebAclArn": "WebAclArn"}}]
    assert actions(needed)["delete"] == ["test:DisassociateWebAcl", "api:SetWebAcl"]
    assert needed["delete"][1] == {"action": "api:SetWebAcl", "on": "ResourceArn"}


def test_what_says_who_may_use_the_resource_needs_the_action_named_after_it():
    handlers = {"create": ["test:CreateThing", "test:PutThingPolicy", "test:PutSharing"],
                "update": ["test:UpdateThing", "test:PutThingPolicy", "test:DeleteThingPolicy", "test:SetSharing"]}
    options = {"properties": ("PolicyDocument", "Sharing", "Size"), "grants":
               ("PutThingPolicy", "DeleteThingPolicy", "SetSharing"), "part": "granting"}

    found, _ = needs(handlers, **options)

    assert {name: actions(kinds) for name, kinds in found.items()} == {
        "PolicyDocument": {"create": ["test:PutThingPolicy"], "give": ["test:PutThingPolicy"],
                           "take": ["test:DeleteThingPolicy"]},
        "Sharing": {"give": ["test:SetSharing"], "take": ["test:SetSharing"]}}


def test_a_page_says_which_call_gives_or_takes_away_what_says_who_may_use_the_resource(monkeypatch):
    monkeypatch.setattr(r, "PAGES", {(THING, "create"): {"covers": ("Policy",)},
                                     (THING, "update"): {"needs": "test:UpdateThing"}})

    found, _ = needs({"create": ["test:CreateThing", "test:PutPolicy"],
                      "update": ["test:UpdateThing", "test:PutPolicy"]}, properties=("Policy",),
                     grants=("PutPolicy",), part="granting")

    assert actions(found["Policy"]) == {"give": ["test:PutPolicy"]}


def test_a_page_names_the_action_of_a_property_named_apart_and_the_value_that_needs_none(monkeypatch):
    monkeypatch.setattr(r, "PAGES", {(THING, "create"): {
        "own": {"Openness": ("test:PutThingAcl",)}, "unless": {"Openness": "Private"}}})

    found, _ = needs({"create": ["test:CreateThing"]}, properties=("Openness",), grants=("PutThingAcl",),
                     part="granting")

    assert found == {"Openness": {"create": [{"action": "test:PutThingAcl", "unless": "Private"}]}}


def test_a_page_names_the_action_of_a_property_by_any_verb(monkeypatch):
    monkeypatch.setattr(r, "PAGES", {(THING, "update"): {
        "own": {"Rules": ("test:AuthorizeThingAccess", "test:RevokeThingAccess")}}})

    found, _ = needs({"update": ["test:AuthorizeThingAccess", "test:RevokeThingAccess"]}, properties=("Rules",),
                     part="granting")

    assert actions(found["Rules"]) == {"give": ["test:AuthorizeThingAccess"], "take": ["test:RevokeThingAccess"]}


@pytest.mark.parametrize("call, apart", [("test:PutThingPolicy", {}), ("other:PutThingPolicy", {"apart": True})])
def test_an_action_on_another_kind_of_resource_than_the_create_makes_is_marked(call, apart):
    named = {"PolicyName": "PolicyName"}
    operations = {each: [{"types": ["thing"], "fill": named}] for each in ("test:CreateThing", call)}

    found, _ = needs({"create": ["test:CreateThing", call]}, operations=operations, properties=("PolicyDocument",),
                     grants=("PutThingPolicy",), part="granting")

    assert found["PolicyDocument"]["create"] == [{"action": call, "call": call, **apart}]


def test_actions_named_after_nothing_of_the_type_are_each_as_good():
    needed, _ = needs({"create": ["test:PutThis", "test:PutThat"]})

    assert actions(needed) == {"create": ["test:PutThis", "test:PutThat"]}


def test_a_service_whose_actions_have_another_namespace_is_known_by_its_types():
    needed, _ = needs({"create": ["backend:CreateThing", "logs:CreateLogGroup", "logs:PutRetentionPolicy"]})

    assert actions(needed) == {"create": ["backend:CreateThing"]}


def test_a_change_of_tags_needs_an_action_that_tags():
    needed, _ = needs({"update": ["test:UpdateThing", "test:TagThing", "test:UntagThing"]},
                      tagging={"property": "/properties/Tags",
                               "permissions": ["test:TagThing", "test:UntagThing", "test:ListTagsForThing"]})

    assert actions(needed) == {"update": ["test:UpdateThing"], "tag": ["test:TagThing"], "untag": ["test:UntagThing"]}


@pytest.mark.parametrize("entry, flags", [
    ({"tagging": ["test:TagThing"], "requestTags": True, "tags": [{"member": "Tags[]"}]}, {"requestTags": True}),
    ({"tagging": [], "requestTags": True, "tags": [{"member": "Tags[]"}]}, {"requestTags": True, "tagsIncluded": True}),
    ({"tagging": [], "requestTags": True, "notRead": "no member of the request carries tags"}, {}),
])
def test_a_create_says_what_its_tags_are_to_it(entry, flags):
    needed, _ = needs({"create": ["test:CreateThing"]}, tagged={"test:CreateThing": entry})

    assert needed["create"] == [{"action": "test:CreateThing", "call": "test:CreateThing", **flags}]


def test_what_aws_does_not_say_is_named_and_needs_nothing():
    assert needs({}) == ({}, {THING: "AWS publishes no permissions of its handlers"})
    assert needs({"delete": ["test:GetThing"]}) == (
        {}, {f"{THING} delete": "its handler lists no action that changes something"})


def test_an_action_listed_by_a_name_iam_has_none_of_is_not_replaced_by_the_others(monkeypatch):
    listed = {"update": ["test:UpdateThing", "test:UpgradeThing"]}

    assert needs(listed, unknown=("test:UpdateThing",)) == (
        {}, {f"{THING} update": "its handler lists test:UpdateThing, which is no IAM action"})
    assert actions(needs({"update": [*listed["update"], "test:ModifyThing"]}, unknown=("test:UpdateThing",))[0]) == {
        "update": ["test:UpgradeThing", "test:ModifyThing"]}

    monkeypatch.setattr(r, "PAGES", {(THING, "update"): {"names": {"test:UpdateThing": "test:UpdateThingConfig"}}})
    assert actions(needs(listed, unknown=("test:UpdateThing",))[0]) == {
        "update": ["test:UpdateThingConfig", "test:UpgradeThing"]}


def test_a_type_of_a_service_that_is_not_given_yet_is_in_neither():
    built = r.build({"types": {}, "unread": []}, {"types": {THING: {"handlers": {}, "identifier": ["Id"]}}},
                    {"operations": {}}, {"members": {}},
                    {"writes": {}, "tagging": {}, "permissions": {}, "unknown": {}}, {"operations": {}}, {THING: []},
                    services=("Other",))

    assert (built["types"], built["unasked"]) == ({}, {})


def test_a_need_has_the_request_members_its_properties_give():
    operations = {"test:CreateThing": [{"type": "thing", "fill": {"ThingName": "Name", "ThingId": "Id"}}],
                  "test:DeleteThing": [{"types": ["thing"], "arn": "Configuration.ThingArn"}]}
    needed, _ = needs({"create": ["test:CreateThing"], "delete": ["test:DeleteThing"]}, operations=operations,
                      keys={"test:CreateThing": {"test:Size": ["Size"]}})

    assert needed == {
        "create": [{"action": "test:CreateThing", "call": "test:CreateThing", "members": {"Name": "ThingName"},
                    "conditions": {"Size": "Size"}}],
        "delete": [{"action": "test:DeleteThing", "call": "test:DeleteThing",
                    "members": {"Configuration.ThingArn": "ThingArn"}}]}


def test_the_name_or_the_id_of_a_type_gives_the_variable_named_after_it():
    fills = {"test:CreateThing": [{"type": "thing", "fill": {"ThingName": "thing.title"}},
                                  {"type": "part", "fill": {"PartName": "Size"}}],
             "test:DeleteThing": [{"type": "thing", "fill": {"ThingId": "Target"}},
                                  {"type": "thing", "fill": {"ThingName": "OldName"}}]}
    needed, _ = needs({"create": ["test:CreateThing"], "delete": ["test:DeleteThing"]}, operations=fills,
                      identifier=("Id",), properties=("Name", "Size"))

    assert needed["create"][0]["members"] == {"thing.title": "Name", "Size": "Size"}
    assert needed["delete"][0]["members"] == {"Target": "Id"}


def test_an_update_reads_the_identifier_for_what_is_named_after_the_type_and_for_nothing_else():
    def member(name, variable=None):
        needed, _ = needs({"update": ["test:ModifyThing"]}, identifier=("Id",), operations={
            "test:ModifyThing": [{"type": "thing", "fill": {variable or name: name}}]})
        return needed["update"][0].get("members")

    assert member("ThingId") == {"ThingId": "Id"}
    assert member("ResourceArn") == {"ResourceArn": "Id"}
    assert member("id", "ThingId") == {"id": "Id"}
    assert member("AssociationId") is None
    assert member("name", "RoleName") is None

    needed, _ = needs({"update": ["test:ModifyThing"]}, identifier=("Name",), operations={
        "test:ModifyThing": [{"type": "thing", "fill": {"ThingName": "ThingName"}},
                             {"type": "key", "fill": {"KeyId": "KeyId"}}]}, properties=("Size", "KeyId"))
    assert needed["update"][0]["members"] == {"ThingName": "Name", "KeyId": "KeyId"}


def test_what_each_of_a_list_has_is_not_given_by_what_the_type_has():
    fills = {"test:ModifyThing": [{"type": "thing", "arn": "Targets[].Arn"}, {"type": "thing", "arn": "Thing.Arn"},
                                  {"type": "thing", "arn": "Rules[].ThingArn"}]}
    needed, _ = needs({"update": ["test:ModifyThing"]}, identifier=("Arn", "ThingArn"), operations=fills)

    assert needed["update"][0]["members"] == {"Thing.Arn": "Arn", "Rules[].ThingArn": "ThingArn"}


def test_a_page_says_what_gives_a_member_named_apart_and_the_other_request_is_as_good_where_none_does(monkeypatch):
    monkeypatch.setitem(r.PAGES, (THING, r.DELETE), {"page": "", "members": {"Target": "ThingArn"}})
    monkeypatch.setitem(r.EITHER, (THING, r.DELETE), ("test:RemovePart",))
    fills = {"test:DeleteThing": [{"type": "thing", "fill": {"ThingName": "Target", "Group": "Owner"}}]}
    needed, _ = needs({"delete": ["test:DeleteThing", "test:RemovePart", "test:StopThing"]}, operations=fills)

    assert actions(needed) == {"delete": ["test:DeleteThing", "test:RemovePart"]}
    assert needed["delete"][0]["members"] == {"Target": "ThingArn"}


def test_ids_listed_whatever_they_are_of_are_the_resources():
    entry = {"handlers": {"create": ["test:CreateThing"], "update": ["test:TagThings"]}, "identifier": ["Id"],
             "tagging": {"property": "/properties/Tags", "permissions": ["test:TagThings"]}}
    listing = {"action": "test:TagThings", "types": ["thing"], "resources": [], "targets": {"member": "Resources[]"}}

    built = r.build({"types": {}, "unread": []}, {"types": {THING: entry}}, {"operations": {"test:TagThings": listing}},
                    {"members": {}}, {"writes": {}, "tagging": {"test": ["TagThings"]}, "permissions": {},
                                      "unknown": {}}, {"operations": {}}, {THING: []}, services=("Test",))

    assert built["types"][THING]["needs"]["tag"] == [
        {"action": "test:TagThings", "call": "test:TagThings", "members": {"Resources[]": "Id"}}]


def test_a_page_names_the_member_of_the_requests_that_have_it(monkeypatch):
    monkeypatch.setattr(r, "PAGES", {(THING, "update"): {"members": {"JoinedThingId": "Id"}}})
    operations = {"test:UpdateThing": [fill("JoinedThingId", "JoinedThingId")],
                  "test:PutThingSize": [fill("Size", "Size")]}
    needed, _ = needs({"update": list(operations)}, operations=operations, identifier=("Id",))

    assert [need["members"] for need in needed["update"]] == [{"JoinedThingId": "Id"}, {"Size": "Size"}]


def test_check_fails_on_a_changed_table(tmp_path):
    output = tmp_path / "requests.json"
    assert r.main(["--output", str(output)]) == 0
    assert r.main(["--check", "--output", str(output)]) == 0

    output.write_text(output.read_text(encoding="utf-8").replace("sqs:CreateQueue", "sqs:SendMessage"),
                      encoding="utf-8")

    assert r.main(["--check", "--output", str(output)]) == 1


def test_the_vendored_table_is_what_its_sources_give():
    assert r.main(["--check"]) == 0
