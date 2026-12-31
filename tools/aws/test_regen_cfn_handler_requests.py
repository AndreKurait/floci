"""Tests for regen_cfn_handler_requests.

Run with: pytest tools/aws -q  (or: make aws-data-test)
"""
from __future__ import annotations

import json
import re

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
NO_METHODS = {"authorizedByMethod": {}}, {"models": {}}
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


def test_a_structure_around_a_list_that_is_given_whole_is_given_once():
    keys = {"test:Types": ["Policy.Template.Overrides.*.Type"], "test:Version": [
        "Policy.Template.Version", "Policy.Template.Overrides.*.Version", "Template.Version"]}
    place = lambda name, steps: steps
    assert r.conditions(keys, {}, ["Policy", "Template"], None, place) == {
        "Policy": "Policy", "Template.Version": "Template/Version"}


def test_an_update_gives_a_structure_whole_of_which_one_key_reads_several_members():
    keys = {"test:Version": ["Template.Id", "Template.Version"], "test:Size": ["Limits.Size"],
            "test:Kind": ["Limits.Kind"]}
    changed = {"Template.Id": "Template/Id", "Template.Version": "Template/Version", "Limits.Size": "Limits/Size",
               "Limits.Kind": "Limits/Kind"}
    rest = {"Limits.Kind": "Limits/Kind", "Limits.Size": "Limits/Size"}

    assert r.given_whole(changed, ["test:Version"], keys, None) == {**rest, "Template": "Template"}
    assert r.given_whole(changed, [], keys, None) == dict(sorted(changed.items()))
    # A member the property has under another name is not the request's as it stands.
    renamed = changed | {"Template.Id": "Template/Identifier"}
    assert r.given_whole(renamed, ["test:Version"], keys, None) == dict(sorted(renamed.items()))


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


def test_a_call_checked_on_the_resource_aws_is_recorded_to_refuse_it_on_names_none():
    assert r.request("read", entry("read", ["logs:DescribeLogGroups"]), ["logs:DescribeLogGroups"],
                     {"logs:DescribeLogGroups": {"action": "logs:DescribeLogGroups", "types": [], "recorded": True,
                                                 "resources": [{"type": "log-group::log-stream:", "fill": {}}]}}
                     ) == {"call": "logs:DescribeLogGroups", "members": {}}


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
        "Size": "Size", "Targets[]": "Targets"}


def test_a_condition_key_of_a_list_in_a_query_request_is_given_by_the_property_of_the_sdks_input():
    keys = {"test:Subnet": ["Subnets.member.*"], "test:Thing": ["/thingName"], "test:Acl": ["^x-acl"]}
    inputs = {"Subnets.member.*": "Subnets.*", "/thingName": "thingName"}

    assert r.conditions(keys, {}, ["Subnets", "ThingName", "Acl"], inputs) == {
        "Subnets[]": "Subnets", "thingName": "ThingName"}


def test_a_condition_key_inside_a_structure_is_given_where_the_property_has_it_by_its_own_name():
    shapes = {
        THING: {"members": {"Vpc": f"{THING}/Vpc", "Mappings": f"{THING}.Mappings", "Mode": "String"}},
        f"{THING}/Vpc": {"type": "structure", "members": {"SubnetIds": f"{THING}.SubnetIds", "Kind": "String"}},
        f"{THING}.SubnetIds": {"type": "list", "member": "String"},
        f"{THING}.Mappings": {"type": "list", "member": f"{THING}/Mapping"},
        f"{THING}/Mapping": {"type": "structure", "members": {"SubnetId": "String"}}}
    keys = {"test:Subnets": ["Vpc.SubnetIds.*"], "test:Kind": ["Vpc.Kind"], "test:Subnet": ["Mappings.*.SubnetId"],
            "test:Other": ["Vpc.Size", "Mode.Kind", "Mappings.SubnetId", "Mappings.*.Kind"]}

    assert r.conditions(keys, {}, ["Vpc", "Mappings", "Mode"], None, r.holding(shapes, THING)) == {
        "Mappings": "Mappings", "Vpc.Kind": "Vpc/Kind", "Vpc.SubnetIds[]": "Vpc/SubnetIds"}
    assert r.conditions(keys, {"Vpc.Kind": "Kind"}, ["Vpc"], None, r.holding(shapes, THING)) == {
        "Vpc.SubnetIds[]": "Vpc/SubnetIds"}


def test_a_condition_key_inside_the_structure_of_a_request_that_holds_the_types_own_properties_is_given_by_them():
    keys = {"test:Target": ["Configuration.Targets.*"], "test:Arn": ["Configuration.Arn"], "test:Size": ["Other.Size"]}

    assert r.conditions(keys, {"Configuration.Arn": "Arn"}, ["Arn", "Targets", "Size"], around={"Configuration"}) == {
        "Configuration.Targets[]": "Targets"}
    assert r.conditions(keys, {}, ["Arn", "Targets", "Size"]) == {}


def test_a_web_acls_log_destinations_are_given_inside_the_request_that_sets_them():
    needs = json.loads(r.OUTPUT.read_text())["types"]["AWS::WAFv2::LoggingConfiguration"]["needs"]

    destinations = {"LoggingConfiguration.LogDestinationConfigs[]": "LogDestinationConfigs"}
    assert [need["conditions"] for need in needs["create"]] == [destinations]
    assert [need["changed"] for need in needs["update"]] == [destinations]


def test_a_condition_member_inside_a_structure_is_matched_letter_case_aside_and_by_entry_where_a_name_differs():
    shapes = {THING: {"members": {"Vpc": "V", "Mappings": "L", "Variables": "W"}},
              "V": {"type": "structure", "members": {"SubnetIds": "S", "Public": "Boolean", "public": "Boolean"}},
              "S": {"type": "list", "member": "String"},
              "L": {"type": "list", "member": "M"}, "M": {"type": "structure", "members": {"SubnetId": "String"}},
              "W": {"type": "list", "member": "N"},
              "N": {"type": "structure", "members": {"Name": "String", "Value": "String", "Groups": "S"}}}
    held = r.holding(shapes, THING)
    keys = {"test:Subnet": ["vpc.subnetIds.*", "mappings.*.subnetId"], "test:Public": ["vpc.public"],
            "test:Kind": ["vpc.kind"]}
    assert r.conditions(keys, {}, ["Vpc", "Mappings"], None, held) == {
        "mappings[].subnetId": "Mappings[]/SubnetId", "vpc.public": "Vpc/public", "vpc.subnetIds[]": "Vpc/SubnetIds"}
    # What tells an entry from the others is given with it.
    assert r.conditions({"test:Variable/${name}": ["variables.*(name).value"], "test:Group": ["variables.*.groups.*"]},
                        {}, ["Variables"], None, held) == {
        "variables[].groups[]": "Variables[]/Groups", "variables[].name": "Variables[]/Name",
        "variables[].value": "Variables[]/Value"}


def test_a_condition_member_that_is_an_entry_of_a_map_is_given_by_the_entry_of_its_key():
    shapes = {THING: {"members": {"Logs": "L", "Boxes": "B"}},
              "L": {"type": "structure", "members": {"Options": "O"}}, "O": {"type": "map", "value": "String"},
              "B": {"type": "list", "member": "L"}}
    keys = {"test:LogGroup": ["logs.options.log-group", "boxes.*.options.log-group"], "test:Kind": ["logs.log-group"]}
    assert r.conditions(keys, {}, ["Logs", "Boxes"], None, r.holding(shapes, THING)) == {
        "boxes[].options.log-group": "Boxes[]/Options/log-group", "logs.options.log-group": "Logs/Options/log-group"}


def test_every_type_that_names_what_a_condition_key_reads_inside_a_structure_has_its_shapes():
    keys = json.loads(r.CONDITIONS.read_text())
    shapes = r.property_shapes()
    # Types whose schema has none of those members at the place and by the name the request has them.
    named_otherwise = {
        "AWS::CertificateManager::Certificate", "AWS::EC2::NetworkInterface",
        "AWS::EC2::NetworkInterfaceAttachment", "AWS::EC2::Subnet", "AWS::EC2::VPC", "AWS::EC2::Volume",
        "AWS::Lambda::WebFunction", "AWS::Route53::HostedZone",
        "AWS::Route53::RecordSet", "AWS::S3::Bucket", "AWS::SSO::Instance", "AWS::SecretsManager::Secret",
        "AWS::WAFv2::LoggingConfiguration"}
    unread = set()
    for resource_type, entry in json.loads(r.OUTPUT.read_text())["types"].items():
        for need in (each for work in ("create", "update") for each in entry.get("needs", {}).get(work, [])):
            inputs = keys["inputMembers"].get(need.get("call"), {})
            if resource_type not in shapes and any(
                    "." in inputs.get(path, path).removesuffix(".*").removesuffix("].value")
                    for paths in keys["members"].get(need.get("call"), {}).values() for path in paths):
                unread.add(resource_type)
    assert unread == named_otherwise


@pytest.mark.parametrize("resource_type, call, member, given", [
    ("AWS::CertificateManager::Certificate", "acm:RequestCertificate",
     "Options.CertificateTransparencyLoggingPreference", "CertificateTransparencyLoggingPreference"),
    ("AWS::CertificateManager::Certificate", "acm:RequestCertificate", "Options.Export", "CertificateExport"),
    ("AWS::RDS::DBClusterEndpoint", "rds:CreateDBClusterEndpoint", "EndpointType", "CustomEndpointType"),
    ("AWS::Route53::HostedZone", "route53:CreateHostedZone", "VPC.VPCId", "VPCs[0]/VPCId"),
    ("AWS::SecretsManager::RotationSchedule", "secretsmanager:RotateSecret", "RotateImmediately",
     "RotateImmediatelyOnUpdate"),
    ("AWS::SecretsManager::Secret", "secretsmanager:CreateSecret", "AddReplicaRegions", "ReplicaRegions")])
def test_a_page_gives_the_property_that_a_member_a_condition_key_reads_is_not_named_as(resource_type, call, member,
                                                                                       given):
    needed = json.loads(r.OUTPUT.read_text())["types"][resource_type]["needs"]["create"]
    assert next(need for need in needed if need["call"] == call)["conditions"][member] == given
    assert member not in r.said_apart(resource_type, r.CREATE, set())
    assert not r.said_apart(resource_type, r.DELETE, {member})


@pytest.mark.parametrize("work", ["create", "update"])
def test_a_request_has_the_member_whose_presence_a_condition_key_says_whenever_the_template_gives_it(work):
    need, = json.loads(r.OUTPUT.read_text())["types"]["AWS::SecretsManager::RotationSchedule"]["needs"][work]
    assert need["conditions"]["RotationRules"] == "RotationRules"


@pytest.mark.parametrize("resource_type, property_name, member, given", [
    ("AWS::CodeBuild::Project", "Triggers/Webhook", "buildType", "Triggers/BuildType"),
    ("AWS::CodeBuild::Project", "Triggers/Webhook", "scopeConfiguration.scope", "Triggers/ScopeConfiguration/Scope"),
    ("AWS::CodeBuild::Project", "Visibility", "projectVisibility", "Visibility"),
    ("AWS::EC2::Subnet", "MapPublicIpOnLaunch", "MapPublicIpOnLaunch.Value", "MapPublicIpOnLaunch"),
    ("AWS::Events::Rule", "Targets", "Targets", "Targets"),
    ("AWS::S3::Bucket", "InventoryConfigurations", "InventoryConfiguration.OptionalFields[]",
     "InventoryConfigurations[]/OptionalFields"),
    ("AWS::SNS::Topic", "Subscription", "Protocol", "Subscription[]/Protocol")])
def test_a_further_request_of_a_create_has_the_members_its_own_condition_keys_read(resource_type, property_name,
                                                                                    member, given):
    entry = json.loads(r.OUTPUT.read_text())["types"][resource_type]
    need, = entry.get("creating", {}).get(property_name) or entry["granting"][property_name][r.CREATE]
    assert need["conditions"][member] == given


def test_a_key_of_a_field_of_a_json_document_is_given_the_document():
    keys = {"events:source": ["EventPattern#source.*"], "events:detail-type": ["EventPattern#detail-type.*"],
            "kms:Attestation": ["Recipient.Document#pcrs.0"]}
    assert r.conditions(keys, (), ["EventPattern", "Name", "Recipient"]) == {"EventPattern#": "EventPattern"}


def test_a_create_needs_the_action_a_page_gives_a_property_its_request_takes_too():
    entry = json.loads(r.OUTPUT.read_text())["types"]["AWS::SecretsManager::Secret"]
    assert entry["creating"] == {"ReplicaRegions": [{
        "action": "secretsmanager:ReplicateSecretToRegions", "call": "secretsmanager:ReplicateSecretToRegions",
        "conditions": {"AddReplicaRegions": "ReplicaRegions"}}]}


def test_a_stacks_load_balancer_is_checked_with_its_subnets_and_security_groups():
    types = json.loads(r.OUTPUT.read_text())["types"]
    network = {"Scheme": "Scheme", "SecurityGroups[]": "SecurityGroups", "Subnets[]": "Subnets"}
    assert types["AWS::ElasticLoadBalancing::LoadBalancer"]["needs"]["create"][0]["conditions"] == network | {
        "Listeners": "Listeners"}
    assert types["AWS::ElasticLoadBalancingV2::LoadBalancer"]["needs"]["create"][0]["conditions"] == {
        **network, "SubnetMappings": "SubnetMappings"}


def test_a_key_of_a_members_presence_is_given_by_that_member():
    keys = {"members": {"test:Create": {"test:Config": ["*()"], "test:Part": ["Held.*()"], "test:Size": ["Size"]}},
            "memberValues": {"test:Create": {"test:Config": {"Config": "true"}, "test:Part": {"One": "true"}}}}
    assert r.condition_reads(keys) == {
        "test:Create": {"test:Config": ["Config"], "test:Part": ["Held.*()"], "test:Size": ["Size"]}}
    needs = json.loads(r.OUTPUT.read_text())["types"]["AWS::EKS::Cluster"]["needs"]
    configurations = {"kubeApiServerConfig": "KubeApiServerConfig", "kubeSchedulerConfig": "KubeSchedulerConfig",
                      "kubeControllerManagerConfig": "KubeControllerManagerConfig"}
    assert configurations.items() <= needs["create"][0]["conditions"].items()
    update = next(need for need in needs["update"] if need["action"] == "eks:UpdateClusterConfig")
    assert configurations.items() <= update["changed"].items()


def test_a_create_gives_the_member_naming_the_source_whose_value_a_key_takes_where_its_own_member_is_left_out():
    keys = {"members": {"test:Restore": {"test:Engine": ["Engine"], "test:Size": ["Size"]}, "test:Create": {}},
            "sourceMembers": {"test:Restore": {"test:Engine": {"member": "Engine", "sources": [
                {"type": "copy", "fill": {"CopyName": "Copy"}}, {"type": "thing", "fill": {}, "find": ["SourceId"]},
                {"types": ["backup"], "arn": "BackupArn"}]}}}}
    assert r.condition_reads(keys) == {
        "test:Restore": {"test:Engine": ["Engine", "Copy", "SourceId", "BackupArn"], "test:Size": ["Size"]}, "test:Create": {}}
    types = json.loads(r.OUTPUT.read_text())["types"]
    cluster = {need["call"]: need for need in types["AWS::RDS::DBCluster"]["needs"]["create"]}
    in_time = cluster["rds:RestoreDBClusterToPointInTime"]["conditions"]
    assert in_time["SourceDBClusterIdentifier"] == "SourceDBClusterIdentifier"
    # One that names a resource the request is checked on is a member of it already.
    restores = {need["call"]: need for need in types["AWS::RDS::DBInstance"]["needs"]["create"]}
    for call, source in (("rds:CreateDBInstanceReadReplica", "SourceDBInstanceIdentifier"),
                         ("rds:RestoreDBInstanceToPointInTime", "SourceDbiResourceId")):
        assert restores[call]["members"][source] == source
        assert source not in restores[call]["conditions"]
    assert "DBSnapshotIdentifier" not in restores["rds:RestoreDBInstanceFromDBSnapshot"]["conditions"]
    assert "SourceDBInstanceIdentifier" not in restores["rds:CreateDBInstance"]["conditions"]
    assert restores["rds:CreateDBInstanceReadReplica"]["with"] == [
        "SourceDBInstanceIdentifier", "SourceDBClusterIdentifier"]


def test_an_update_gives_the_member_associating_its_resource_with_another_and_any_other_where_it_changes():
    # UpdateEventSourceMapping's FunctionName, by lambda:FunctionArn, moves the mapping to another function.
    needed, _ = needs({"update": ["test:UpdateThing"]}, properties=("ThingName", "Size", "OwnerName"),
                      keys={"test:UpdateThing": {"test:Size": ["Size"], "test:OwnerArn": ["OwnerName"]}},
                      associated={"test:UpdateThing": {"test:OwnerArn": {"type": "owner"}}})
    assert needed["update"][0]["conditions"] == {"OwnerName": "OwnerName"}
    assert needed["update"][0]["changed"] == {"Size": "Size"}
    needed = json.loads(r.OUTPUT.read_text())["types"]["AWS::Lambda::EventSourceMapping"]["needs"]
    assert [needed[work][0].get("conditions") for work in ("create", "update", "delete")] == [
        {"FunctionName": "FunctionName"}, {"FunctionName": "FunctionName"}, None]


@pytest.mark.parametrize("resource_type, action, member, given", [
    ("AWS::EC2::Instance", "ec2:ModifyInstanceAttribute", "DisableApiTermination.Value", "DisableApiTermination"),
    ("AWS::EC2::Instance", "ec2:ModifyInstanceAttribute", "Kernel.Value", "KernelId"),
    ("AWS::EC2::Instance", "ec2:ModifyInstanceMetadataOptions", "HttpTokens", "MetadataOptions/HttpTokens"),
    ("AWS::EC2::Subnet", "ec2:ModifySubnetAttribute", "EnableResourceNameDnsARecordOnLaunch.Value",
     "PrivateDnsNameOptionsOnLaunch/EnableResourceNameDnsARecord"),
    ("AWS::EC2::VPC", "ec2:ModifyVpcAttribute", "EnableDnsSupport.Value", "EnableDnsSupport"),
    ("AWS::EC2::NetworkInterface", "ec2:ModifyPublicIpDnsNameOptions", "HostnameType",
     "PublicIpDnsHostnameTypeSpecification"),
    ("AWS::S3::Bucket", "s3:PutInventoryConfiguration", "InventoryConfiguration.OptionalFields[]",
     "InventoryConfigurations[]/OptionalFields")])
def test_an_update_gives_the_new_value_of_what_its_requests_name_otherwise(resource_type, action, member, given):
    needed = json.loads(r.OUTPUT.read_text())["types"][resource_type]["needs"]["update"]
    assert next(need for need in needed if need["action"] == action)["changed"][member] == given


def test_a_request_that_takes_one_attribute_says_what_the_condition_key_of_each_starts_with():
    keys = json.loads((r.OUTPUT.parent / "request-condition-keys.json").read_text())["members"]
    found = {}
    for entry in json.loads(r.OUTPUT.read_text())["types"].values():
        granted = [need for each in entry.get("granting", {}).values() for of in each.values() for need in of]
        for need in [*entry.get("needs", {}).get("update", []), *granted]:
            if "changed" in need:
                found.setdefault(need["action"], set()).add(need.get("oneOf"))
            if "oneOf" in need:
                assert {need["oneOf"] + member.split(".")[0] for member in need["changed"]} <= keys[need["call"]].keys()
    assert {action: starts for action, starts in found.items() if starts != {None}} == {
        action: {"ec2:Attribute/"} for action in ("ec2:ModifyInstanceAttribute", "ec2:ModifyNetworkInterfaceAttribute",
                                                  "ec2:ModifySubnetAttribute", "ec2:ModifyVpcAttribute")}


def test_a_member_named_value_is_the_property_unless_its_structure_has_one():
    keys = {"test:Size": ["Size.Value"], "test:Limit": ["Limit.Value"]}
    held = r.holding({"AWS::T::Thing": {"members": {"Limit": "Limit"}}, "Limit": {"members": {"Value": "String"}}},
                     "AWS::T::Thing")
    assert r.conditions(keys, (), ["Size", "Limit"], None, held) == {
        "Limit.Value": "Limit/Value", "Size.Value": "Size"}


def test_only_an_update_has_members_it_gives_where_their_property_changes():
    keys = {f"test:{verb}Thing": {"test:Size": ["Size"]} for verb in ("Create", "Update", "Delete")}
    needed, _ = needs({"create": ["test:CreateThing"], "update": ["test:UpdateThing"], "delete": ["test:DeleteThing"]},
                      keys=keys)
    assert [(needed[work][0].get("conditions"), needed[work][0].get("changed"))
            for work in ("create", "update", "delete")] == [({"Size": "Size"}, None), (None, {"Size": "Size"}),
                                                            (None, None)]


def test_an_update_keeps_what_the_model_requires_of_a_request_that_changes_something_else():
    need = {"action": "test:UpdateThing", "call": "test:UpdateThing", "changed": {
        "Kinds[]": "Kinds", "Size": "Size", "Key.Type": "Key/Type"}}
    required = {("test:UpdateThing", member) for member in ("Kinds[]", "Key.Type")}
    requires = lambda call, member: (call, member) in required
    assert r.kept(need, {}, requires) == ["Kinds[]", "Key.Type"]
    assert r.kept(need, {"test:UpdateThing": ["Kinds", "Size"], "test:PutKey": ["Key"]}, requires) == [
        "Kinds[]", "Key.Type"]
    # What writes nothing else of its own is made for that property, and one that takes one attribute has no other.
    assert r.kept(need, {"test:UpdateThing": ["Kinds", "Force"], "test:ModifyThing": ["Force"]}, requires) == [
        "Key.Type"]
    assert r.kept(need, {"test:ModifyThing": ["Kinds"]}, requires) == []
    assert r.kept({**need, "oneOf": "test:Attribute/"}, {}, requires) == []


def test_what_a_structure_or_the_entries_of_a_list_require_is_required_where_they_are():
    shapes = {
        "Text": {"type": "string"}, "Rules": {"type": "list", "member": {"shape": "Rule"}},
        "Rule": {"type": "structure", "required": ["Kind", "Next"],
                 "members": {"Kind": {"shape": "Text"}, "Next": {"shape": "Rules"}}},
        "Optional": {"type": "structure", "required": ["Kind"], "members": {"Kind": {"shape": "Text"}}}}
    taken = {"type": "structure", "required": ["Rules"], "members": {
        "Rules": {"shape": "Rules"}, "Other": {"shape": "Optional"}}}
    assert r.required_members(shapes, taken) == {"Rules", "Rules.Kind"}


@pytest.mark.parametrize("resource_type, action, kept", [
    ("AWS::Oam::Link", "oam:UpdateLink", ["ResourceTypes[]"]),
    ("AWS::WAFv2::LoggingConfiguration", "wafv2:PutLoggingConfiguration",
     ["LoggingConfiguration.LogDestinationConfigs[]"]),
    ("AWS::ElasticLoadBalancingV2::LoadBalancer", "elasticloadbalancing:SetSecurityGroups", ["SecurityGroups[]"]),
    ("AWS::S3Tables::TableBucket", "s3tables:PutTableBucketEncryption", ["encryptionConfiguration.sseAlgorithm"]),
    ("AWS::AutoScaling::AutoScalingGroup", "autoscaling:AttachTrafficSources", None),
    ("AWS::Events::Rule", "events:PutTargets", None)])
def test_an_update_of_the_table_keeps_what_its_request_requires(resource_type, action, kept):
    needed = json.loads(r.OUTPUT.read_text())["types"][resource_type]["needs"]["update"]
    assert next(need for need in needed if need["action"] == action).get("kept") == kept


def test_a_changed_property_that_the_sdk_keeps_out_of_its_logs_or_whose_value_no_key_reads_is_a_secret():
    types = json.loads(r.OUTPUT.read_text())["types"]
    assert {name: entry["secrets"] for name, entry in types.items() if "secrets" in entry} == {
        "AWS::CodeBuild::SourceCredential": ["Token"], "AWS::ElastiCache::ReplicationGroup": ["AuthToken"]}


@pytest.mark.parametrize("cases, unread", [
    ({"test:Set": [{"when": {"Token": ["*"]}, "value": "true"}, {"when": {"Token": [""]}, "value": "false"}]}, True),
    ({"test:Set": [{"when": {"Token": ["*"]}, "value": "true"}, {"when": {"Token": ["none"]}, "value": "false"}]}, False),
    ({"test:Set": [{"when": {"Mode": ["*"]}, "value": "true"}]}, False), ({}, False)])
def test_a_member_whose_cases_take_any_value_is_not_read(cases, unread):
    assert r.unread(cases, "Token") == unread


def test_a_counted_list_is_the_list():
    assert r.entry_members("NodeGroupConfiguration.count()") == ["NodeGroupConfiguration"]
    assert r.entry_members("PreferredAvailabilityZones.distinct()") == ["PreferredAvailabilityZones"]
    assert r.entry_members("source.buildspec.given()") == ["source.buildspec"]


def test_a_document_is_given_by_the_property_a_page_says_is_it():
    assert "RuleDefinition#" in r.members_read({"svc:Groups": ["RuleDefinition#Groups.*"]}, None)
    needs = json.loads(r.OUTPUT.read_text())["types"]["AWS::CloudWatch::InsightRule"]["needs"]
    assert needs["create"][0]["conditions"] == needs["update"][0]["changed"] == {"RuleDefinition#": "RuleBody"}


@pytest.mark.parametrize("resource_type, member, given", [
    ("AWS::ElastiCache::ReplicationGroup", "NodeGroupConfiguration", "NodeGroupConfiguration"),
    ("AWS::ElastiCache::ReplicationGroup", "PreferredCacheClusterAZs[]", "PreferredCacheClusterAZs"),
    ("AWS::ElastiCache::CacheCluster", "PreferredAvailabilityZones", "PreferredAvailabilityZones"),
    ("AWS::ElastiCache::ServerlessCache", "CacheUsageLimits.DataStorage.Maximum", "CacheUsageLimits/DataStorage/Maximum"),
    ("AWS::ElastiCache::User", "AuthenticationMode.Type", "AuthenticationMode/Type")])
def test_a_cache_s_create_is_checked_with_the_members_its_keys_are_read_from(resource_type, member, given):
    needed = json.loads(r.OUTPUT.read_text())["types"][resource_type]["needs"]["create"]
    assert [need["conditions"].get(member) for need in needed] == [given]


def test_no_action_writes_a_changed_property_that_a_condition_key_reads_of_another_one_alone():
    # Any one of the actions writing a property will do for it, so one whose request has no member for it would let
    # through what the key on another refuses. AWS lists two requests that attach a group's load balancers, of which
    # one has no such key. It lists `elasticache:EngineType` on creations alone, so a change of a group's engine by
    # ModifyReplicationGroup has no key for it, while the CreateCacheCluster that its update may need has.
    # A create-only property never changes in place: its change is a replacement, which the create is asked for.
    create_only = json.loads(
        (r.REPO_ROOT / "src/main/resources/cloudformation/create-only-properties.json").read_text())
    either = {"autoscaling:AttachTrafficSources", "autoscaling:DetachTrafficSources"}
    creations = {("AWS::ElastiCache::ReplicationGroup", "Engine")}
    for resource_type, entry in json.loads(r.OUTPUT.read_text())["types"].items():
        for name, needs_of in entry.get("granting", {}).items():
            for kind in ("give", "take"):
                reading = {need["action"]: name in {each.split("/")[0] for each in need.get("changed", {}).values()}
                           for need in needs_of.get(kind, ())}
                without = {action for action, reads in reading.items() if not reads}
                assert not any(reading.values()) or without <= either, (resource_type, name, kind)
        update = entry.get("needs", {}).get("update", [])
        read = {need["action"]: {name.split("/")[0].removesuffix("[]") for name in need.get("changed", {}).values()}
                for need in update}
        for name in (set().union(*read.values()) - entry.get("granting", {}).keys()
                     - set(create_only.get(resource_type, ()))):
            writers = [action for action, names in entry.get("writes", {}).items() if name in names] or list(read)
            assert all(name in read[action] for action in writers) != ((resource_type, name) in creations), \
                (resource_type, name)


@pytest.mark.parametrize("resource_type, member, given", [
    ("AWS::ApiGateway::DomainName", "/securityPolicy", "SecurityPolicy"),
    ("AWS::ApiGateway::RestApi", "/endpointConfiguration/types/*", "EndpointConfiguration/Types"),
    ("AWS::ApiGateway::RestApi", "/name", "Name")])
def test_an_update_of_patch_operations_has_the_property_that_each_path_names(resource_type, member, given):
    entry = json.loads(r.OUTPUT.read_text())["types"][resource_type]["needs"]["update"]
    changed = next(need["changed"] for need in entry if need["action"] == "apigateway:PATCH")
    assert changed[f"patchOperations[path={member}].value"] == given
    # The other API's members are not those of its requests.
    assert not any(name.startswith("domainNameConfigurations") for name in changed)


def test_the_access_logs_of_a_stage_are_an_update_of_it_and_of_nothing_else():
    stage = json.loads(r.OUTPUT.read_text())["types"]["AWS::ApiGateway::Stage"]
    create, = stage["granting"]["AccessLogSetting"]["create"]
    update, = stage["needs"]["update"]
    assert create["call"] == update["call"] == "apigateway:UpdateStage"
    assert create["conditions"] == update["changed"] == {
        f"patchOperations[path=/accessLogSettings/{member}].value": f"AccessLogSetting/{given}"
        for member, given in (("destinationArn", "DestinationArn"), ("format", "Format"))}


def test_the_settings_of_a_new_stage_are_on_another_resource_than_the_stages_its_create_is_checked_on():
    stage = json.loads(r.OUTPUT.read_text())["types"]["AWS::ApiGateway::Stage"]
    update, = stage["needs"]["update"]
    for setting in ("AccessLogSetting", "ClientCertificateId", "MethodSettings"):
        create, = stage["granting"][setting]["create"]
        assert create["apart"] and create["members"] == update["members"]
    # The stage that a deployment makes is that resource, too, and not the deployment.
    deployment = json.loads(r.OUTPUT.read_text())["types"]["AWS::ApiGateway::Deployment"]
    create, = deployment["granting"]["StageDescription/ClientCertificateId"]["create"]
    assert create["apart"] and (create["call"], create["members"]) == (update["call"], update["members"])


def test_a_name_the_schema_does_not_require_is_one_a_create_may_generate():
    made = {**entry(properties=("ParentId", "ThingName")), "required": ["ParentId"]}
    resources = table({"type": "thing", "fill": {"ParentId": "ParentId", "ThingName": "Name"}})

    built = r.build({"types": {"AWS::Test::Thing": made}, "unread": [], "refusals": REFUSALS},
                    {"types": {"AWS::Test::Thing": {"handlers": {"create": PERMISSIONS}}}},
                    {"operations": resources}, {"members": {}},
                    {"writes": {}, "tagging": {}, "permissions": {}, "unknown": {}}, {"operations": {}}, *NO_METHODS, {})

    assert built["types"]["AWS::Test::Thing"]["operations"]["create"]["generated"] == ["ThingName"]
    assert built["refusals"] == REFUSALS


def test_every_handler_the_emulator_gives_calls_for_is_read_with_the_account_it_gives_of_a_withheld_call():
    listing = {**entry("list", ["test:ListThings"]), "required": [], "account": {"client": "Test", "status": 400}}

    built = r.build({"types": {"AWS::Test::Thing": listing}, "unread": [], "refusals": REFUSALS},
                    {"types": {"AWS::Test::Thing": {"handlers": {"list": ["test:ListThings"]}}}},
                    {"operations": {"test:ListThings": {"action": "test:ListThings", "types": [], "resources": []}}},
                    {"members": {}}, {"writes": {}, "tagging": {}, "permissions": {}, "unknown": {}},
                    {"operations": {}}, *NO_METHODS, {})

    assert built["types"]["AWS::Test::Thing"]["operations"] == {"list": {"call": "test:ListThings", "members": {}}}
    assert built["types"]["AWS::Test::Thing"]["account"] == {"client": "Test", "status": 400}


THING = "AWS::Test::Thing"


def needs(handlers, resource_type=THING, operations=None, identifier=("ThingArn",), properties=("ThingName", "Size"),
          tagging=None, keys=None, tagged=None, grants=(), unknown=(), part="needs", methods=None, members=None,
          others=(), associated=None, shapes=None, values=None, unread=None):
    """What each operation of the type needs, given the actions its schema lists for each handler."""
    entry = {"handlers": handlers, "identifier": list(identifier), **({"tagging": tagging} if tagging else {})}
    actions = sorted({action for listed in handlers.values() for action in listed} - set(unknown))
    writes, tags = {}, {}
    for action in actions:
        namespace, name = action.split(":")
        if not name.startswith(("Get", "GET", "List", "Describe")):
            (tags if "tag" in name.lower() else writes).setdefault(namespace, []).append(name)
    given = {action: {"action": action, "types": [], "resources": []} for action in actions}
    given |= {call: {"action": call, "types": ["thing"], "resources": resources}
              for call, resources in (operations or {}).items()}
    built = r.build({"types": {}, "unread": [], "refusals": REFUSALS}, {"types": {resource_type: entry}},
                    {"operations": given, "unreadActions": unread or {}},
                    {"members": keys or {}, "associatedKeys": associated or {}, "keyValues": values or {}},
                    {"writes": writes, "tagging": tags, "permissions": {name: list(grants) for name in writes},
                     "unknown": {"test": [action.split(":")[1].lower() for action in unknown]}},
                    {"operations": tagged or {}}, *(methods or NO_METHODS),
                    {resource_type: list(properties), **{other: [] for other in others}},
                    lambda call: (members or {}).get(call, {}), shapes)
    return built["types"].get(resource_type, {}).get(part, {}), built["unasked"]


def actions(needed):
    return {operation: [need["action"] for need in found] for operation, found in needed.items()}


def test_a_create_and_an_update_have_the_members_that_name_what_they_pass():
    # glue:PassConnection is needed beside the call's own action on the connection that a structure of its request names.
    passed = [{"action": "test:PassLink", "member": path, "on": [path], "named": True, "types": ["link"]}
              for path in ("Input.Source.LinkName", "Input.Parts.*.LinkName", "Input.LinkId")]
    beside = [{"action": "test:ReadLink", "member": "Input.Reader", "on": ["Input.Reader"], "types": ["link"]}]
    shapes = {THING: {"type": "structure", "members": {"Input": "Input"}},
              "Input": {"type": "structure", "members": {"Source": "Part", "Parts": "Parts", "Reader": "String"}},
              "Parts": {"type": "list", "member": "Part"},
              "Part": {"type": "structure", "members": {"LinkName": "String"}}, "String": {"type": "string"}}
    companions = {"test": {"CreateThing": passed + beside, "UpdateThing": passed, "DeleteThing": passed}}
    thing = [{"type": "thing", "fill": {"ThingName": "ThingName"}}]

    needed, _ = needs({"create": ["test:CreateThing"], "update": ["test:UpdateThing"], "delete": ["test:DeleteThing"]},
                      operations={f"test:{verb}Thing": thing for verb in ("Create", "Update", "Delete")},
                      identifier=("ThingName",), properties=("ThingName", "Input"), shapes=shapes,
                      methods=(NO_METHODS[0] | {"companions": companions}, NO_METHODS[1]))

    given = {"Input.Source.LinkName": "Input/Source/LinkName", "Input.Parts[].LinkName": "Input/Parts[]/LinkName"}
    assert [needed[verb][0].get("conditions") for verb in ("create", "update", "delete")] == [given, given, None]


def test_a_handler_needs_the_one_action_of_its_service_that_changes_something():
    needed, unasked = needs({"create": ["test:CreateThing", "test:GetThing", "test:TagThing", "kms:CreateGrant"]})

    assert actions(needed) == {"create": ["test:CreateThing"]}
    assert unasked == {}


def test_of_several_a_create_or_a_delete_needs_the_one_named_after_the_type():
    needed, _ = needs({"create": ["test:CreateThing", "test:PutThingSettings"],
                       "delete": ["test:DeleteThing", "test:DeleteThingSettings", "test:UpdateThing"]})

    assert actions(needed) == {"create": ["test:CreateThing"], "delete": ["test:DeleteThing"]}


def test_a_create_of_what_the_service_generates_is_its_request():
    needed, _ = needs({"create": ["test:GenerateThing", "test:PutThingSettings"]})

    assert needed["create"] == [{"action": "test:GenerateThing", "call": "test:GenerateThing"}]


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


def test_what_a_page_says_takes_the_tags_away_does_so_too(monkeypatch):
    tagging = {"property": "/properties/Tags", "permissions": ["test:TagThing", "test:UntagThing"]}
    handlers = {"update": ["test:UpdateThing", "test:TagThing", "test:UntagThing"]}
    monkeypatch.setattr(r, "PAGES", {(THING, "untag"): {"needs": "test:PutThingTags"}})

    assert actions(needs(handlers, tagging=tagging)[0])["untag"] == ["test:UntagThing", "test:PutThingTags"]
    assert "untag" not in needs(handlers)[0]


def test_a_change_of_tags_needs_the_action_of_the_types_own_service_where_that_is_listed(monkeypatch):
    def tags(*listed):
        return actions(needs({"create": ["test:CreateThing"], "update": listed},
                             tagging={"property": "/properties/Tags", "permissions": list(listed)})[0])

    both = tags("test:TagThing", "test:UntagThing", "key:TagResource", "key:UntagResource")

    assert (both["tag"], both["untag"]) == (["test:TagThing"], ["test:UntagThing"])
    assert tags("key:TagResource")["tag"] == ["key:TagResource"]
    # What a page says takes the tags away stays beside it.
    monkeypatch.setattr(r, "PAGES", {(THING, "untag"): {"needs": "test:PutThingTags"}})
    assert tags("test:UntagThing", "key:UntagResource")["untag"] == ["test:UntagThing", "test:PutThingTags"]


@pytest.mark.parametrize("properties, tags", [
    (("Tags",), "/properties/Tags"),
    (("TagSpecifications",), "/properties/TagSpecifications/*/Tags"),
    (("Size",), None),
])
def test_tags_the_schema_does_not_name_need_what_its_handlers_list(properties, tags):
    handlers = {"create": ["test:CreateThing", "test:TagThing"], "update": ["test:TagThing", "test:UntagThing"]}

    needed, _ = needs(handlers, properties=properties)

    assert actions(needed) == {"create": ["test:CreateThing"], **(
        {"tag": ["test:TagThing"], "untag": ["test:UntagThing"]} if tags else {})}
    assert needs(handlers, properties=properties, part="tags")[0] == (tags or {})


def test_a_change_of_tags_names_the_thing_itself_beside_what_holds_it():
    tag = {"types": ["owner", "thing"]}
    needed, _ = needs({"update": ["test:UpdateThing", "test:TagThing"]}, identifier=("OwnerArn", "ThingArn"),
                      operations={"test:TagThing": [{**tag, "arn": "OwnerArn"}, {**tag, "arn": "ResourceArn"}]},
                      tagging={"property": "/properties/Tags", "permissions": ["test:TagThing"]})

    assert needed["tag"][0]["members"] == {"OwnerArn": "OwnerArn", "ResourceArn": "ThingArn"}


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

    built = r.build({"types": {}, "unread": [], "refusals": REFUSALS}, {"types": {THING: entry}},
                    {"operations": {"test:TagThings": listing}}, {"members": {}},
                    {"writes": {}, "tagging": {"test": ["TagThings"]}, "permissions": {}, "unknown": {}},
                    {"operations": {}}, *NO_METHODS, {THING: []})

    assert built["types"][THING]["needs"]["tag"] == [
        {"action": "test:TagThings", "call": "test:TagThings", "members": {"Resources[]": "Id"}}]


def test_what_the_service_gives_the_resource_is_told_from_what_a_template_gives_it():
    entry = {"identifier": ["Id"], "needs": {
        "create": [{"action": "test:CreateThing", "call": "test:CreateThing", "members": {"Name": "Name", "Of": "PartId"}}],
        "tag": [{"action": "test:TagThing", "call": "test:TagThing", "members": {"Thing": "ThingArn"}}]},
             "granting": {"Policy": {"give": [{"action": "test:PutPolicy", "members": {"Thing": "StreamArn"}}]}}}
    creates = {"test:CreateThing": {"resources": [fill("ThingName", "Name")]}}

    assert r.assigned(entry, ["Id", "Name", "PartId", "ThingArn", "StreamArn", "Status"], creates) == [
        "Id", "PartId", "StreamArn", "ThingArn"]
    assert r.assigned(entry, [], creates) == []


def test_a_page_names_the_member_of_the_requests_that_have_it(monkeypatch):
    monkeypatch.setattr(r, "PAGES", {(THING, "update"): {"members": {"JoinedThingId": "Id"}}})
    operations = {"test:UpdateThing": [fill("JoinedThingId", "JoinedThingId")],
                  "test:PutThingSize": [fill("Size", "Size")]}
    needed, _ = needs({"update": list(operations)}, operations=operations, identifier=("Id",))

    assert [need["members"] for need in needed["update"]] == [{"JoinedThingId": "Id"}, {"Size": "Size"}]


def calls_by_method(operations, version="1"):
    """The test service's calls, each authorized as its method: an API of its own, beside a later one of its names."""
    models = {name: {"credentialScope": "test", "apiVersion": of, "operations": {
        operation: {"method": method} for operation, method in operations.items()}}
        for name, of in (("test", version), ("testv2", "2"))}
    return {"authorizedByMethod": {"test": list(operations)}}, {"models": models}


METHODS = {"CreateThing": "POST", "ImportThing": "POST", "PutThing": "PUT", "UpdateThing": "PATCH", "PutPart": "PUT",
           "DeleteThing": "DELETE", "TagResource": "PUT", "UntagResource": "DELETE"}
BY_METHOD = ["test:POST", "test:PUT", "test:PATCH", "test:DELETE", "test:GET"]


def by_method(tagged=None, tagging=("test:PUT", "test:DELETE"), handlers=None, methods=None):
    first, second = ({"type": "thing", "fill": {"Thing": member}, "apis": [f"rest-json/{version}"]}
                     for member, version in (("thingName", "1"), ("ThingName", "2")))
    made = {"type": "thing", "fill": {"Size": "size"}, "apis": ["rest-json/1"]}
    methods = {**METHODS, **(methods or {})}
    operations = {f"test:{name}": [made] if name == "CreateThing" else [first, second] for name in methods}
    needed, _ = needs(handlers or {operation: BY_METHOD for operation in ("create", "update", "delete")},
                      operations=operations, identifier=("ThingName",), methods=calls_by_method(methods), tagged=tagged,
                      tagging={"property": "/properties/Tags", "permissions": list(tagging)})
    return needed


def test_a_method_is_what_the_calls_of_the_types_own_api_do_with_it():
    needed = by_method()

    assert actions(needed) == {"create": ["test:POST"], "update": ["test:PUT", "test:PATCH"], "delete": ["test:DELETE"],
                               "tag": ["test:PUT"], "untag": ["test:DELETE"]}
    assert needed["create"] == [{"action": "test:POST", "call": "test:CreateThing", "members": {"size": "Size"}}]
    assert needed["update"] == [
        {"action": "test:PUT", "call": "test:PutThing", "members": {"thingName": "ThingName"}},
        {"action": "test:PATCH", "call": "test:UpdateThing", "members": {"thingName": "ThingName"}}]


def test_a_method_the_handler_lists_for_a_part_alone_is_none_the_type_needs():
    methods = {"PutThing": "PATCH"}

    assert actions(by_method(methods=methods))["update"] == ["test:PATCH"]


def test_tags_go_by_the_method_of_the_tagging_call_on_what_it_acts_on():
    through = {"taggedThrough": [{"action": "test:PUT", "apis": ["rest-json/1"]}]}
    tags = {"tagging": [], "requestTags": True, "tags": [{"member": "tags{}"}]}

    assert by_method()["tag"] == [{"action": "test:PUT", "call": "test:TagResource",
                                   "members": {"thingName": "ThingName"}, "apart": True}]
    assert by_method(tagged={"test:CreateThing": tags})["create"][0]["tagsIncluded"]
    assert "tagsIncluded" not in by_method(tagged={"test:CreateThing": {**tags, **through}})["create"][0]


def test_tags_need_any_method_the_schema_gives_them_where_it_is_not_that_of_the_tagging_call():
    needed = by_method(tagging=("test:PATCH", "test:DELETE", "test:GET"))

    assert actions(needed)["tag"] == ["test:PATCH", "test:PUT"]
    assert actions(needed)["untag"] == ["test:DELETE"]
    assert "tag" not in by_method(tagging=())


def test_a_create_takes_a_member_from_the_property_of_its_name_before_the_identifier_it_makes():
    parent = {"test:CreateThing": [fill("ThingName", "Size")], "test:UpdateThing": [fill("ThingName", "Size")]}
    needed, _ = needs({"create": ["test:CreateThing"], "update": ["test:UpdateThing"]}, operations=parent,
                      identifier=("ThingName",))

    assert needed["create"][0]["members"] == {"Size": "Size"}
    assert needed["update"][0]["members"] == {"Size": "ThingName"}


def test_the_id_of_another_thing_is_not_the_identifier_though_its_arn_calls_it_id_too():
    fills = {call: [fill("Id", "id"), {"type": "part", "fill": {"Id": "parts{}.partId"}}]
             for call in ("test:CreateThing", "test:UpdateThing")}
    needed, _ = needs({"create": ["test:CreateThing"], "update": ["test:UpdateThing"]}, operations=fills,
                      identifier=("Id",), properties=("Id", "Size"))

    assert needed["update"][0]["members"] == {"id": "Id"}
    assert "parts{}.partId" not in needed["create"][0].get("members", {})


def test_a_member_that_says_which_other_thing_it_names_is_not_the_identifier():
    fills = {"test:DeleteThing": [{"type": "farthing", "fill": {"ThingName": "FarThingName"}},
                                  fill("ThingName", "ThingName")]}
    needed, _ = needs({"delete": ["test:DeleteThing"]}, operations=fills, identifier=("ThingName",))

    assert needed["delete"][0]["members"] == {"ThingName": "ThingName"}


def test_what_a_request_reaches_its_resource_through_is_the_property_of_that_name():
    reached = [{"types": ["thing"], "through": "partId"}, {"types": ["thing"], "through": "FarThingId"}]
    needed, _ = needs({"create": ["test:CreateThing"], "delete": ["test:DeleteThing"]},
                      operations={"test:CreateThing": reached, "test:DeleteThing": reached},
                      identifier=("PartId",), properties=("PartId", "ThingId"))

    assert needed["create"][0]["members"] == {"partId": "PartId"}
    assert needed["delete"][0]["members"] == {"partId": "PartId"}
    needed, _ = needs({"delete": ["test:DeleteThing"]}, operations={"test:DeleteThing": reached}, identifier=("Id",),
                      properties=("PartId",))
    assert "members" not in needed["delete"][0]


def test_what_a_request_reaches_its_resource_through_may_be_inside_a_property_of_the_same_structures():
    reached = [{"types": ["thing"], "through": "Export.Query.Statement"}, {"types": ["thing"], "through": "Export.Name"}]
    shapes = {THING: {"type": "structure", "members": {"Export": "Export"}},
              "Export": {"type": "structure", "members": {"Query": "Query"}},
              "Query": {"type": "structure", "members": {"Statement": "Text"}}, "Text": {"type": "string"}}
    calls = {operation: [f"test:{operation.title()}Thing"] for operation in ("create", "update", "delete")}
    needed, _ = needs(calls, operations={calls[operation][0]: reached for operation in calls},
                      identifier=("Id",), properties=("Export",), shapes=shapes)

    # The schema has no `Name` in it, and nobody gives a delete its properties.
    given = {"Export.Query.Statement": "Export/Query/Statement"}
    assert [needed[operation][0].get("members") for operation in calls] == [given, given, None]


def test_what_a_request_names_a_resource_by_may_be_inside_a_property_of_the_same_structures():
    named = [{"types": ["thing"], "arn": "source.thingArn"}, fill("GroupName", "source.groupName"),
             {"types": ["thing"], "arn": "source.otherArn"}]
    shapes = {THING: {"type": "structure", "members": {"Source": "Source"}}, "Text": {"type": "string"},
              "Source": {"type": "structure", "members": {"ThingArn": "Text", "GroupName": "Text"}}}
    calls = {operation: [f"test:{operation.title()}Thing"] for operation in ("create", "update", "delete")}
    needed, _ = needs(calls, operations={calls[operation][0]: named for operation in calls},
                      identifier=("Id",), properties=("Source",), shapes=shapes)

    # The schema has no `OtherArn` in it, and nobody gives a delete its properties.
    given = {"source.groupName": "Source/GroupName", "source.thingArn": "Source/ThingArn"}
    assert [needed[operation][0].get("members") for operation in calls] == [given, given, None]


def test_a_request_names_a_resource_in_each_structure_of_a_list_or_a_map_as_the_property_does():
    named = [{"types": ["thing"], "arn": "parts[].thingArn"}, fill("GroupName", "actions{}.groupName"),
             {"types": ["thing"], "arn": "source.thingArns[]"}, fill("ThingId", "parts[].others[].thingId"),
             {"types": ["thing"], "arn": "parts{}.thingArn"}, {"types": ["thing"], "arn": "actions[].thingArn"}]
    shapes = {THING: {"type": "structure", "members": {"Parts": "Parts", "Actions": "Actions", "Source": "Source"}},
              "Parts": {"type": "list", "member": "Part"}, "Actions": {"type": "map", "value": "Action"},
              "Part": {"type": "structure", "members": {"ThingArn": "Text", "Others": "Others"}},
              "Others": {"type": "list", "member": "Other"},
              "Other": {"type": "structure", "members": {"ThingId": "Text"}},
              "Action": {"type": "structure", "members": {"GroupName": "Text", "ThingArn": "Text"}},
              "Source": {"type": "structure", "members": {"ThingArns": "Arns"}},
              "Arns": {"type": "list", "member": "Text"}, "Text": {"type": "string"}}
    needed, _ = needs({"create": ["test:CreateThing"]}, operations={"test:CreateThing": named}, identifier=("Id",),
                      properties=("Parts", "Actions", "Source"), shapes=shapes)

    # A list is no map, and a map no list.
    assert needed["create"][0]["members"] == {
        "actions{}.groupName": "Actions{}/GroupName", "parts[].others[].thingId": "Parts[]/Others[]/ThingId",
        "parts[].thingArn": "Parts[]/ThingArn", "source.thingArns[]": "Source/ThingArns"}


def test_what_says_which_resource_of_a_name_a_request_is_for_is_given_by_the_property_of_its_name(monkeypatch):
    named = [fill("ThingName", "ThingName", when={"Type": ["big"]}, unless={"Kind": [None]}, account="OwnerAccount"),
             fill("GroupName", "GroupName", catalog={"member": "Settings.CatalogId"}, when={"Unknown": ["one"]})]
    shapes = {THING: {"type": "structure", "members": {"Settings": "Settings"}}, "Text": {"type": "string"},
              "Settings": {"type": "structure", "members": {"CatalogId": "Text"}}}
    calls = {operation: [f"test:{operation.title()}Thing"] for operation in ("create", "update", "delete")}

    def members():
        needed, _ = needs(calls, operations={calls[operation][0]: named for operation in calls}, shapes=shapes,
                          identifier=("ThingName",), properties=("ThingName", "type", "Kind", "OwnerAccount", "Settings"))
        return [needed[operation][0]["members"] for operation in calls]

    said = {"ThingName": "ThingName", "Kind": "Kind", "OwnerAccount": "OwnerAccount", "Type": "type"}
    # Nobody gives a delete its properties, but the stack may hold one of that name.
    assert members() == [said | {"Settings.CatalogId": "Settings/CatalogId"}] * 2 + [said]
    monkeypatch.setitem(r.PAGES, (THING, r.CREATE), {"page": "", "open": ("ThingName",)})
    assert members()[0] == {"Settings.CatalogId": "Settings/CatalogId"}


def test_a_request_names_a_resource_in_a_structure_by_other_names_for_the_same_thing():
    members = ["thing.partName", "options.groupId", "thing.keyArns[]", "SetId.SetName", "SetId.OtherName",
               "BoxUpdate.BoxName", "config.partIdentifier", "config.itemId", "config.ruleIdentifier", "twin.name"]
    shapes = {THING: {"type": "structure", "members": {"Set": "Set", "Box": "Box", "Config": "Config"}},
              "Set": {"type": "structure", "members": {"Name": "Text", "Arn": "Text"}},
              "Box": {"type": "structure", "members": {"BoxName": "Text"}},
              "Config": {"type": "structure", "members": {"PartArn": "Text", "ItemName": "Text", "RuleArn": "Text",
                                                          "RuleName": "Text"}}, "Text": {"type": "string"}}
    needed, _ = needs({"create": ["test:CreateThing"]}, identifier=("Id",), shapes=shapes, operations={
        "test:CreateThing": [fill(f"Variable{at}", member) for at, member in enumerate(members)]},
        properties=("PartName", "GroupId", "KeyArns", "Set", "Box", "Config", "TwinConfig", "TwinInfo"))

    # A name is no ID, and of two properties or members that say the same neither is taken.
    assert needed["create"][0]["members"] == {
        "thing.partName": "PartName", "options.groupId": "GroupId", "thing.keyArns[]": "KeyArns",
        "SetId.SetName": "Set/Name", "BoxUpdate.BoxName": "Box/BoxName", "config.partIdentifier": "Config/PartArn"}


def test_a_name_and_an_arn_of_the_types_own_give_the_members_named_after_the_type():
    named = [fill("OtherThingName", "ThingName"), {"types": ["thing"], "arn": "thingArn"}]
    needed, _ = needs({"create": ["test:CreateThing"], "update": ["test:UpdateThing"]}, identifier=("Arn",),
                      properties=("Name",), operations={f"test:{verb}Thing": named for verb in ("Create", "Update")})

    assert needed["create"][0]["members"] == {"ThingName": "Name"}
    assert needed["update"][0]["members"] == {"thingArn": "Arn"}


def other(variable, member, **more):
    return {**fill(variable, member, **more), "type": "part"}


def test_an_update_names_what_it_adds_to_a_list_and_what_it_takes_from_it():
    named = [fill("ThingName", "ThingName"), *(other("PartId", member) for member in (
        "AddPartIds[]", "RemovePartIds[]", "GroupIdsToAdd[]", "GroupIdsToRemove[]", "AddOtherIds[]", "AddKeyIds[]"))]
    needed, _ = needs({"update": ["test:UpdateThing"]}, operations={"test:UpdateThing": named},
                      identifier=("ThingName",), properties=("PartIds", "GroupIds", "KeyIds", "AddKeyIds"))

    # The property may say itself what to add.
    assert needed["update"] == [{
        "action": "test:UpdateThing", "call": "test:UpdateThing",
        "members": {"ThingName": "ThingName", "AddKeyIds[]": "AddKeyIds"},
        "added": {"AddPartIds[]": "PartIds", "GroupIdsToAdd[]": "GroupIds"},
        "taken": {"GroupIdsToRemove[]": "GroupIds", "RemovePartIds[]": "PartIds"}}]


PART_SHAPES = {THING: {"type": "structure", "members": {"Parts": "Parts", "Delivery": "Delivery", "Keys": "Arns"}},
               "Parts": {"type": "list", "member": "Part"}, "Arns": {"type": "list", "member": "Text"},
               "Part": {"type": "structure", "members": {"PartId": "Text", "PoolId": "Text"}},
               "Delivery": {"type": "structure", "members": {"PoolId": "Text", "Options": "Options"}},
               "Options": {"type": "structure", "members": {"RuleId": "Text", "Options": "Options"}},
               "Text": {"type": "string"}}


def updated(calls, page=None, handler="update", part="needs", own=True):
    """What the requests that write a property of a thing are given beside the thing's own name."""
    named = [fill("ThingName", "ThingName")] if own else []
    needed, _ = needs({handler: [f"test:{name}" for name in calls]}, identifier=("ThingName",), shapes=PART_SHAPES,
                      part=part, properties=("ThingName", "Parts", "Delivery", "KeyArns"), operations={
                          f"test:{name}": [*named, *(other(f"Any{at}", member) for at, member in enumerate(members))]
                          for name, members in calls.items()},
                      members={"test:CreateThing": {"ThingName": []}})
    return {need["action"].split(":")[1]: {kind: need[kind] for kind in ("added", "taken") if kind in need}
            for needs_of in needed.values() for need in needs_of}


def test_a_request_that_writes_a_property_names_what_that_holds():
    assert updated({"AttachPart": ["PartId"], "DetachPart": ["PartId"], "PutThingDelivery": ["PoolId", "RuleId", "PartId"],
                    "AssociateKey": ["keyArn"], "UpdateThing": ["PartId"]}) == {
        "AttachPart": {"added": {"PartId": "Parts[]/PartId"}}, "DetachPart": {"taken": {"PartId": "Parts[]/PartId"}},
        "PutThingDelivery": {"added": {"PoolId": "Delivery/PoolId", "RuleId": "Delivery/Options/RuleId"}},
        "AssociateKey": {"added": {"keyArn": "KeyArns"}}, "UpdateThing": {}}


def test_a_request_not_known_to_name_the_resource_is_given_nothing_else_to_name():
    assert updated({"AttachPart": ["PartId"], "UpdateThing": []}, own=False) == {"AttachPart": {}, "UpdateThing": {}}


def test_an_arn_of_the_kind_a_request_names_already_is_no_other_thing():
    named = [{**fill("BoxName", "ThingName"), "type": "box"}, {"types": ["box"], "arn": "PoolId"},
             {"types": ["box", "rule"], "arn": "RuleId"}]
    needed, _ = needs({"update": ["test:PutThingDelivery", "test:UpdateThing"]}, identifier=("ThingName",),
                      shapes=PART_SHAPES, properties=("ThingName", "Delivery"),
                      operations={"test:PutThingDelivery": named, "test:UpdateThing": []})

    assert needed["update"][0]["added"] == {"RuleId": "Delivery/Options/RuleId"}

    # So it is where what names it is no identifier of the type, as the function of a version.
    needed, _ = needs({"update": ["test:PutThingDelivery", "test:UpdateThing"]}, identifier=("ThingArn",),
                      shapes=PART_SHAPES, properties=("ThingArn", "BoxName", "Delivery"),
                      operations={"test:PutThingDelivery": [{**fill("BoxName", "BoxName"), "type": "box"}, *named[1:]],
                                  "test:UpdateThing": []})

    assert needed["update"][0]["added"] == {"RuleId": "Delivery/Options/RuleId"}


def test_of_two_places_a_request_may_name_neither_is_taken(monkeypatch):
    monkeypatch.setattr(r, "PAGES", {(THING, "update"): {"writes": {
        name: ("test:PutThingDelivery",) for name in ("Delivery", "Parts")}}})

    assert updated({"PutThingDelivery": ["PoolId", "RuleId"], "UpdateThing": []})["PutThingDelivery"] == {
        "added": {"RuleId": "Delivery/Options/RuleId"}}


def test_what_disables_a_thing_adds_it_to_the_disabled_ones(monkeypatch):
    monkeypatch.setattr(r, "PAGES", {(THING, "update"): {"writes": {
        "DisabledStops": ("test:DisableStop", "test:EnableStop")}}})
    shapes = {**PART_SHAPES, THING: {"type": "structure", "members": {"DisabledStops": "Parts", "Parts": "Parts"}}}
    named = [fill("ThingName", "ThingName"), other("Part", "PartId")]
    needed, dropped = (needs(
        {"update": ["test:DisableStop", "test:EnableStop", "test:UpdateThing"]}, identifier=("ThingName",), part=part,
        shapes=shapes, properties=("ThingName", "Parts", "DisabledStops"), operations={
            "test:DisableStop": named, "test:EnableStop": named, "test:UpdateThing": []})[0]
                       for part in ("needs", "drops"))

    # The `Parts` are the thing's own, whatever their name.
    assert [(need.get("members"), need.get("added"), need.get("taken")) for need in needed["update"][:2]] == [
        ({"ThingName": "ThingName"}, {"PartId": "DisabledStops[]/PartId"}, None),
        ({"ThingName": "ThingName"}, None, {"PartId": "DisabledStops[]/PartId"})]
    assert dropped == {"test:EnableStop": ["DisabledStops"]}


def test_a_further_request_of_a_create_names_what_its_property_holds():
    assert updated({"CreateThing": [], "AttachPart": ["PartId"]}, handler="create", part="creating") == {
        "AttachPart": {"added": {"PartId": "Parts[]/PartId"}}}


def test_every_type_whose_requests_name_what_a_property_holds_has_its_shapes():
    operations = json.loads(r.REQUESTS.read_text(encoding="utf-8"))["operations"]
    shapes = r.property_shapes()
    unread = set()
    for resource_type, entry in json.loads(r.OUTPUT.read_text(encoding="utf-8"))["types"].items():
        written = {action for kind in ("writes", "takes", "drops") for action in entry.get(kind, {})}
        own = [need for needs_of in entry.get("creating", {}).values() for need in needs_of]
        own += [need for kinds in entry.get("granting", {}).values() for needs_of in kinds.values() for need in needs_of]
        for need in (*own, *(need for need in entry.get("needs", {}).get("update", ()) if need["action"] in written)):
            given = {member for kind in ("members", "added", "taken") for member in need.get(kind, {})}
            unread |= {resource_type for resource in operations.get(need.get("call"), {}).get("resources", [])
                       if not {kind.lower() for kind in resource.get("types", [resource.get("type", "")])}
                       <= r.nouns(resource_type)
                       for member in {*r.named_by(resource), resource.get("through", ".")} - given
                       if resource_type not in shapes and not re.search(r"\W", member)}
    assert not unread, "add them to REQUEST_TYPES of regen_cfn_property_types.py"


def test_a_page_leaves_a_member_open_that_a_part_of_a_property_would_give(monkeypatch):
    monkeypatch.setitem(r.PAGES, (THING, r.CREATE), {"page": "", "open": ("parts[].thingArn",)})
    shapes = {THING: {"type": "structure", "members": {"Parts": "Parts"}}, "Parts": {"type": "list", "member": "Part"},
              "Part": {"type": "structure", "members": {"ThingArn": "Text"}}, "Text": {"type": "string"}}
    needed, _ = needs({"create": ["test:CreateThing"]}, identifier=("Id",), properties=("Parts",), shapes=shapes,
                      operations={"test:CreateThing": [{"types": ["thing"], "arn": "parts[].thingArn"}]})

    assert "members" not in needed["create"][0]


def test_every_type_whose_requests_name_a_resource_inside_a_property_has_its_shapes():
    operations = json.loads(r.REQUESTS.read_text(encoding="utf-8"))["operations"]
    shapes = r.property_shapes()
    properties = r.provisioned_properties()
    unread = set()
    for resource_type, entry in json.loads(r.OUTPUT.read_text(encoding="utf-8"))["types"].items():
        names = {name.lower() for name in properties.get(resource_type, ())}
        for need in (each for work in ("create", "update") for each in entry.get("needs", {}).get(work, [])):
            resources = operations.get(need.get("call"), {}).get("resources", [])
            if resource_type not in shapes and any(
                    "." in member and re.split(r"[\[{.]", member)[0].lower() in names for resource in resources
                    for member in (*r.named_by(resource), resource.get("through", ""))):
                unread.add(resource_type)
    assert not unread, "add them to REQUEST_TYPES of regen_cfn_property_types.py"


def test_the_model_an_inference_profile_copies_is_the_one_its_template_gives():
    create = json.loads(r.OUTPUT.read_text(encoding="utf-8"))["types"]["AWS::Bedrock::ApplicationInferenceProfile"]

    assert create["needs"]["create"][0]["members"] == {"modelSource.copyFrom": "ModelSource/CopyFrom"}


def test_the_id_of_a_type_named_as_a_member_ends_is_what_its_requests_reach_the_resource_through():
    types = json.loads(r.OUTPUT.read_text(encoding="utf-8"))["types"]

    def member(resource_type, handler="delete"):
        return types[resource_type]["needs"][handler][0].get("members")

    assert member("AWS::EC2::SubnetRouteTableAssociation") == {"AssociationId": "Id"}
    assert member("AWS::EC2::EIPAssociation") == {"AssociationId": "Id"}
    assert member("AWS::EFS::MountTarget", "update") == {"MountTargetId": "Id"}
    # Its page says that `Id` is the association's here, whose name the type does not have.
    assert member("AWS::EC2::VPCCidrBlock") == {"AssociationId": "Id"}
    assert member("AWS::EC2::SubnetCidrBlock") == {"AssociationId": "Id"}
    # Two properties identify a reservation, and the one that is its own is what is tagged.
    assert member("AWS::EC2::SubnetCidrReservation", "tag") == {"Resources[]": "SubnetCidrReservationId"}
    # Its identifier is the gateway, and its page names the attribute that the requests take.
    assert member("AWS::EC2::GatewayRouteTableAssociation") == {"AssociationId": "AssociationId"}
    assert member("AWS::EC2::GatewayRouteTableAssociation", "update") == {
        "RouteTableId": "RouteTableId", "AssociationId": "AssociationId"}


def test_what_a_field_of_a_structure_reaches_the_resource_through_is_the_property_of_its_name():
    reached = [{"types": ["thing"], "through": "Parts[].PartId"}]
    needed, _ = needs({"update": ["test:ModifyThing"]}, operations={"test:ModifyThing": reached},
                      identifier=("PartId",))
    assert needed["update"][0]["members"] == {"Parts[].PartId": "PartId"}
    needed, _ = needs({"update": ["test:ModifyThing"]}, operations={"test:ModifyThing": reached}, identifier=("Id",),
                      properties=("PartId", "Parts"))
    assert "members" not in needed["update"][0]


def test_a_tag_request_reaches_the_resource_through_its_id():
    reached = [{"types": ["thing"], "through": "ResourceId"}]
    handlers = {"update": ["test:TagThing", "test:UntagThing", "test:MoveThing"]}
    operations = {call: reached for call in ("test:TagThing", "test:UntagThing", "test:MoveThing")}

    def members(identifier):
        needed, _ = needs(handlers, operations=operations, identifier=identifier, properties=("Tags",))
        return {operation: found[0].get("members") for operation, found in needed.items()}

    named = {"ResourceId": "ThingId"}
    assert members(("ThingId",)) == {"update": None, "tag": named, "untag": named}
    # Which of two parts the id is nobody says.
    assert members(("ThingId", "Name")) == {"update": None, "tag": None, "untag": None}


def test_a_create_no_property_gives_the_engine_has_the_one_its_service_is():
    handlers = {"create": ["test:CreateThing"], "update": ["test:UpdateThing"]}
    calls = {call: [] for call in ("test:CreateThing", "test:UpdateThing")}
    keys = {call: {"test:Engine": ["Engine"], "test:Size": ["Size"]} for call in calls}

    def fixed(values, properties=("ThingName", "Size")):
        needed, _ = needs(handlers, operations=calls, keys=keys, values=values, properties=properties)
        return {operation: found[0].get("fixed") for operation, found in needed.items()}

    own = r.service_of(THING).lower()
    assert fixed({"test:Engine": ["mysql", own]}) == {"create": {"Engine": own}, "update": None}
    assert fixed({"test:Engine": ["mysql", own]}, ("ThingName", "Engine")) == {"create": None, "update": None}
    assert fixed({"test:Engine": ["mysql"]}) == {"create": None, "update": None}


def test_a_tag_request_says_of_what_kind_the_resource_is():
    rows = [{"type": kind, "fill": {variable: "ResourceId"}, "when": {"ResourceType": [value]}}
            for kind, variable, value in (("owner", "OwnerId", "Owner"), ("thing", "ThingName", "Thing"))]
    call = {"test:TagThing": rows}
    needed, _ = needs({"update": ["test:TagThing"]}, operations=call, identifier=("Key",), properties=("OwnerId", "Tags"))
    assert needed["tag"] == [{"action": "test:TagThing", "call": "test:TagThing", "members": {"ResourceId": "Key"},
                              "fixed": {"ResourceType": "Thing"}}]
    # A member that has to be left out is no kind.
    call["test:TagThing"] = [rows[1] | {"when": {"OwnerId": [None]}}]
    needed, _ = needs({"update": ["test:TagThing"]}, operations=call, identifier=("Key",), properties=("OwnerId", "Tags"))
    assert "fixed" not in needed["tag"][0]


def test_a_member_an_arn_is_at_any_depth_of_is_given_whole():
    assert r.named_by({"types": ["ipset"], "arn": "Rules[].**.ARN"}) == {"Rules[]": "Rules[]"}
    assert r.giving({"Rules[]": "Rules[]"}, ["Name", "Rules"], False) == {"Rules[]": "Rules"}


def test_a_delete_is_named_by_the_properties_named_as_its_members_too():
    fills = {"test:DeleteThing": [{"type": "thing", "fill": {"Thing": "thingName", "Of": "size", "Part": "PartId"}}]}
    needed, _ = needs({"delete": ["test:DeleteThing"]}, operations=fills, identifier=("Id",),
                      properties=("ThingName", "Size", "Part"))

    assert needed["delete"][0]["members"] == {"thingName": "ThingName", "size": "Size"}


def test_an_action_that_only_hands_something_on_changes_nothing():
    needed, unasked = needs({"create": ["test:CreateThing", "test:PassRole"], "update": ["test:PassRole"]})

    assert actions(needed) == {"create": ["test:CreateThing"]}
    assert unasked == {f"{THING} update": "its handler lists no action that changes something"}


def writes(updates, properties, members=None, part="writes", **options):
    """The actions of an update that write each of the properties, for those AWS says it of."""
    found, _ = needs({"update": [f"test:{name}" for name in updates]}, properties=properties, part=part,
                     members={f"test:{name}": {member: [] for member in given} if isinstance(given, tuple) else given
                              for name, given in (members or {}).items()}, **options)
    return {each: [action.split(":")[1] for action, written in found.items() if each in written]
            for each in properties if any(each in written for written in found.values())}


def test_an_action_writes_what_its_request_has_a_member_for_or_what_it_is_named_after():
    assert writes(["UpdateThing", "PutThingCapacity", "SetMode"], ("Size", "ThingLabel", "CapacityConfiguration", "Mode"),
                  {"UpdateThing": ("ThingName", "Size", "Label")}) == {
        "Size": ["UpdateThing"], "ThingLabel": ["UpdateThing"], "CapacityConfiguration": ["PutThingCapacity"],
        "Mode": ["SetMode"]}


def test_a_member_may_be_in_the_structure_of_the_type_or_among_its_options():
    assert writes(["UpdateThing", "PutOther"], ("Size", "Speed", "Colour"),
                  {"UpdateThing": {"thing": ["size"], "Options": ["Speed"], "Paint": ["Colour"]}}) == {
        "Size": ["UpdateThing"], "Speed": ["UpdateThing"]}


def test_the_tags_of_a_type_without_actions_for_them_are_written_by_what_has_them():
    tags = {"tagging": {"property": "/properties/Tags", "permissions": []}}
    updates, request = ["UpdateThing", "PutThingCapacity"], {"UpdateThing": ("ThingName", "Size", "tags")}
    assert writes(updates, ("Size", "Tags"), request, **tags) == {"Size": ["UpdateThing"], "Tags": ["UpdateThing"]}

    tags["tagging"]["permissions"] = ["test:TagThing"]
    assert writes([*updates, "TagThing"], ("Size", "Tags"), request, **tags) == {"Size": ["UpdateThing"]}


def test_names_are_the_same_whatever_form_they_have_or_however_they_name_a_thing_but_not_both():
    assert writes(["UpdateThing", "PutOther"], ("StoreConfiguration", "VPCGroups", "NodeGroupConfiguration"),
                  {"UpdateThing": ("StoreUpdate", "VpcGroupIds", "NodeGroupId")}) == {
        "StoreConfiguration": ["UpdateThing"], "VPCGroups": ["UpdateThing"]}


def test_what_turns_a_property_on_writes_it_and_what_turns_it_off_takes_it_away():
    door = ["UpdateThing", "EnableDoor", "DisableDoor"], ("EnableDoor",), {"UpdateThing": ("EnableDoor",)}
    assert writes(*door) == {"EnableDoor": ["UpdateThing", "EnableDoor"]}
    assert writes(*door, part="takes") == {"EnableDoor": ["DisableDoor"]}
    assert writes(["UpdateThing", "AssociateProfile", "ReplaceProfileAssociation"], ("Profile",)) == {
        "Profile": ["AssociateProfile", "ReplaceProfileAssociation"]}


def test_an_entry_of_a_list_is_dropped_by_what_takes_one_away_where_nothing_puts_the_list():
    boxes = ["UpdateThing", "AttachBoxes", "DetachBoxes"], ("Boxes",)
    assert writes(*boxes) == {"Boxes": ["AttachBoxes"]}
    assert writes(*boxes, part="drops") == {"Boxes": ["DetachBoxes"]}
    assert writes(*boxes, part="takes") == {}


def test_what_joins_something_writes_what_its_request_has_and_its_opposite_takes_that_away():
    owners = (["UpdateThing", "AddKeeperToThing", "RemoveKeeperFromThing"], ("Owners",),
              {"AddKeeperToThing": ("Owners",)})
    assert writes(*owners) == {"Owners": ["AddKeeperToThing"]}
    assert writes(*owners, part="drops") == {"Owners": ["RemoveKeeperFromThing"]}


def test_what_is_turned_off_by_its_own_name_is_given_by_either_action(monkeypatch):
    doors = ("test:EnableDoor", "test:DisableDoor")
    monkeypatch.setattr(r, "PAGES", {(THING, "update"): {"writes": {"DisableDoors": doors}}})

    assert writes(["EnableDoor", "DisableDoor"], ("DisableDoors",)) == {"DisableDoors": ["EnableDoor", "DisableDoor"]}


def test_a_request_may_take_the_entries_of_a_list_it_adds_or_removes():
    assert writes(["UpdateThing", "PutOther"], ("BoxIds",), {"UpdateThing": ("AddBoxIds", "RemoveBoxIds")}) == {
        "BoxIds": ["UpdateThing"]}


def created(actions, properties, members, **options):
    """The actions a create needs for each of the properties beside its own."""
    found, _ = needs({"create": [f"test:{name}" for name in actions]}, properties=properties, part="creating",
                     members={f"test:{name}": {member: [] for member in given} for name, given in members.items()},
                     **options)
    return {each: [need["action"].split(":")[1] for need in needed] for each, needed in found.items()}


def test_a_create_needs_the_action_of_a_property_its_request_does_not_take():
    made = ["CreateThing", "PutThingLabel", "PutThingRule", "DeleteThingRule"], ("Size", "Label", "Rule", "Colour")
    assert created(*made, {"CreateThing": ("Size", "Label")}) == {"Rule": ["PutThingRule"]}
    # What nobody says the request takes is no reason to need more.
    assert created(*made, {}) == {}


def test_a_page_says_which_action_a_create_needs_for_a_property_no_name_ties_to_it(monkeypatch):
    made = ["CreateThing", "PutThingIndex"], ("Size", "FieldIndexes")
    assert created(*made, {"CreateThing": ("Size",)}) == {}

    monkeypatch.setattr(r, "PAGES", {(THING, "create"): {"writes": {"FieldIndexes": ("test:PutThingIndex",)}}})

    assert created(*made, {"CreateThing": ("Size",)}) == {"FieldIndexes": ["PutThingIndex"]}


def test_an_action_that_does_something_else_with_a_member_does_not_say_who_writes_it():
    members = {"StartRun": ("Variables",), "CreateThing": ("Size",), "UpdateBox": ("Colour",)}

    assert writes(["StartRun", "CreateThing", "UpdateBox", "UpdateThing"], ("Variables", "Size", "Colour"), members,
                  others=("AWS::Test::Box",)) == {}
    assert writes(["StartRun", "UpdateThing"], ("Variables",), members | {"UpdateThing": ("Variables",)}) == {
        "Variables": ["UpdateThing"]}


def test_a_member_that_says_what_to_add_or_take_away_is_of_the_list():
    assert writes(["UpdateThing", "PutOther"], ("SubnetIds", "Indexes", "Policies", "Regions", "PolicyDocument"),
                  {"UpdateThing": ("SubnetIdsToAdd", "IndexUpdates", "AddPolicies", "RemoveRegions", "Address")}) == {
        name: ["UpdateThing"] for name in ("SubnetIds", "Indexes", "Policies", "Regions")}
    assert writes(["PutThingPolicy", "UpdateThing"], ("Policies",), {"UpdateThing": ("PolicyDocument",)}) == {
        "Policies": ["PutThingPolicy"]}


def test_an_action_of_what_the_type_is_a_kind_of_is_none_of_another_type():
    assert writes(["UpdateThing", "PutOther"], ("Size",), {"UpdateThing": ("Size",)},
                  resource_type="AWS::Test::ReplicaThing", others=(THING,)) == {"Size": ["UpdateThing"]}


def test_a_page_says_who_writes_a_property_and_which_is_left_open(monkeypatch):
    monkeypatch.setattr(r, "PAGES", {(THING, "update"): {"writes": {"Enabled": ("test:Start", "test:Stop"),
                                                                   "Size": ()}}})

    enabled = ["UpdateThing", "Start", "Stop"], ("Enabled", "Size"), {"UpdateThing": ("Size",)}
    assert writes(*enabled) == {"Enabled": ["Start"]}
    assert writes(*enabled, part="drops") == {"Enabled": ["Stop"]}


def test_a_property_with_an_action_of_its_own_and_an_update_of_one_action_say_nothing_more():
    assert writes(["UpdateThing", "PutThingPolicy"], ("Policy",), grants=("PutThingPolicy",)) == {}
    assert writes(["UpdateThing"], ("Size",), {"UpdateThing": ("Size",)}) == {}


def beside(updates, listed=(), companions=()):
    """The properties saying who may use the thing that an UpdateThing gives, and what each action writes, where the
    request needs the `listed` actions by the Service Reference and the `companions` by what it gives."""
    handlers = {"update": [f"test:{name}" for name in updates]}
    options = {"properties": ("Policy",), "grants": ("PutThingPolicy", "DeleteThingPolicy"), "methods": (
        NO_METHODS[0] | {"companions": {"test": {"UpdateThing": [{"action": f"test:{name}"} for name in companions]}}},
        NO_METHODS[1]), "members": {"test:UpdateThing": {"Policy": []}},
        "unread": {"test:UpdateThing": {f"test:{name}": "listed" for name in listed}}}
    return needs(handlers, part="beside", **options)[0], needs(handlers, part="writes", **options)[0]


def test_an_update_that_gives_what_says_who_may_use_the_resource_writes_it_too(monkeypatch):
    monkeypatch.setattr(r, "PAGES", {(THING, "update"): {"needs": "test:UpdateThing"}})
    both = ("UpdateThing", "PutThingPolicy")

    assert beside(both) == ({}, {})
    assert beside(both, listed=("PutThingPolicy",))[0] == ["Policy"]
    assert beside(both, companions=("PutThingPolicy",))[0] == ["Policy"]
    assert beside(both, listed=("DeleteThingPolicy", "TagThing"))[0] == {}


def test_what_a_request_of_its_own_gives_is_not_written_by_another_that_needs_its_action():
    assert beside(("UpdateThing", "PutThingPolicy"), listed=("PutThingPolicy",)) == ({}, {})


def test_a_change_of_the_backups_or_of_the_regions_of_a_database_needs_the_action_of_its_request():
    types = json.loads(r.OUTPUT.read_text(encoding="utf-8"))["types"]
    written = types["AWS::RDS::DBInstance"]["writes"]

    for each in ("BackupRetentionPeriod", "PreferredBackupWindow"):
        assert [action for action, properties in written.items() if each in properties] == ["rds:ModifyDBInstance"]
    regions = [{"action": "dsql:PutMultiRegionProperties"}]
    assert types["AWS::DSQL::Cluster"]["granting"]["MultiRegionProperties"] == {
        "create": regions, "give": regions, "take": regions}


def test_only_how_an_index_of_a_global_table_scales_may_be_written_by_another_action_than_update_table():
    written = json.loads(r.OUTPUT.read_text(encoding="utf-8"))["types"]["AWS::DynamoDB::GlobalTable"]["writes"]

    def writers(name: str) -> list[str]:
        return [action for action, properties in written.items() if name in properties]

    assert writers("GlobalSecondaryIndexes") == ["dynamodb:UpdateTable"]
    assert writers("GlobalSecondaryIndexes[IndexName]/WriteProvisionedThroughputSettings") == [
        "dynamodb:UpdateTable", "dynamodb:UpdateTableReplicaAutoScaling"]


def test_only_what_an_update_gives_by_its_own_request_needs_both_actions():
    types = json.loads(r.OUTPUT.read_text(encoding="utf-8"))["types"]

    assert {name: entry["beside"] for name, entry in types.items() if "beside" in entry} == {
        "AWS::ApiGateway::DomainName": ["MutualTlsAuthentication"], "AWS::ApiGateway::RestApi": ["Policy"],
        "AWS::ApiGatewayV2::DomainName": ["MutualTlsAuthentication"],
        "AWS::ECR::RepositoryCreationTemplate": ["RepositoryPolicy"]}
    assert "Policy" in types["AWS::ApiGateway::RestApi"]["writes"]["apigateway:PATCH"]


def test_check_fails_on_a_changed_table(tmp_path):
    output = tmp_path / "requests.json"
    assert r.main(["--output", str(output)]) == 0
    assert r.main(["--check", "--output", str(output)]) == 0

    output.write_text(output.read_text(encoding="utf-8").replace("sqs:CreateQueue", "sqs:SendMessage"),
                      encoding="utf-8")

    assert r.main(["--check", "--output", str(output)]) == 1


def test_the_vendored_table_is_what_its_sources_give():
    assert r.main(["--check"]) == 0


@pytest.mark.parametrize("resource_type, name, given, taken", [
    ("AWS::KMS::Key", "Enabled", {"kms:EnableKey"}, {"kms:DisableKey"}),
    ("AWS::RAM::ResourceShare", "Principals", {"ram:AssociateResourceShare"}, {"ram:DisassociateResourceShare"}),
    ("AWS::SNS::Topic", "Subscription", {"sns:Subscribe"}, {"sns:Unsubscribe"}),
    ("AWS::Lambda::Function", "Code", {"lambda:UpdateFunctionCode"}, set()),
    ("AWS::Lambda::Function", "ReservedConcurrentExecutions", {"lambda:PutFunctionConcurrency"},
     {"lambda:DeleteFunctionConcurrency"}),
    ("AWS::Logs::LogGroup", "RetentionInDays", {"logs:PutRetentionPolicy"}, {"logs:DeleteRetentionPolicy"}),
    ("AWS::SSO::PermissionSet", "ManagedPolicies", {"sso:AttachManagedPolicyToPermissionSet"},
     {"sso:DetachManagedPolicyFromPermissionSet"}),
    ("AWS::CloudFormation::StackSet", "TemplateBody", {"cloudformation:UpdateStackSet"}, set()),
    ("AWS::CloudFormation::StackSet", "StackInstancesGroup",
     {"cloudformation:CreateStackInstances", "cloudformation:UpdateStackInstances"},
     {"cloudformation:DeleteStackInstances"}),
])
def test_what_gives_a_property_in_the_vendored_table_is_not_what_takes_it_away(resource_type, name, given, taken):
    kinds = json.loads(r.OUTPUT.read_text(encoding="utf-8"))["types"][resource_type]

    assert {action for action, written in kinds["writes"].items() if name in written} == given
    assert {action for kind in ("takes", "drops") for action, written in kinds.get(kind, {}).items()
            if name in written} == taken


def test_what_a_handler_takes_away_by_a_request_of_its_own_has_the_action_and_the_code_that_says_so():
    types = json.loads(r.OUTPUT.read_text(encoding="utf-8"))["types"]

    assert {name for name, entry in types.items() if "removed" in entry} == {*r.REMOVED, *r.VALUED}
    for name, entry in r.REMOVED.items():
        assert re.search("/blob/[0-9a-f]{40}/.+[.]java#L[0-9]+-L[0-9]+$", entry["page"]), name
    for name in (*r.REMOVED, *r.VALUED):
        for each in types[name]["removed"]:
            taking = {action for kind in ("takes", "drops") for action, taken in types[name].get(kind, {}).items()
                      if each in taken}
            own = types[name].get("granting", {}).get(each, {})
            assert taking or own["take"] != own["give"], (name, each)


def test_what_a_request_may_write_with_no_value_is_not_said_to_be_taken_away_by_another(monkeypatch):
    monkeypatch.setattr(r, "VALUED", {THING: {"Rule": "Text"}})
    written = {"writes": {"test:PutRule": ["Rule"]}}

    assert r.removed(THING, written, {}, lambda call, member: (call, member) == ("test:PutRule", "Text")) == ["Rule"]
    for writes, needed in ((written, "Other"), ({}, "Text")):
        with pytest.raises(ValueError, match="Rule"):
            r.removed(THING, writes, {}, lambda call, member: member == needed)


# What AWS publishes no need of. The provisioner of a type asks for its requests itself, or makes nothing in Floci. Only
# take names away: one added here is a type that anyone may make through a stack, unless its provisioner asks.
ASKED_NOTHING = {
    *(f"{name} {operation}" for operation in ("create", "delete") for name in (
        "AWS::CDK::Metadata", "AWS::CloudFormation::CustomResource", "AWS::CloudFormation::WaitCondition",
        "AWS::CloudFormation::WaitConditionHandle", "AWS::ElasticLoadBalancingV2::ListenerCertificate",
        "AWS::IAM::AccessKey", "AWS::IAM::UserToGroupAddition", "AWS::LakeFormation::TagAssociation",
        "AWS::Redshift::ClusterSecurityGroup", "AWS::Route53::RecordSetGroup", "Custom::DynamoDBReplica")),
    "AWS::ACMPCA::Certificate delete", "AWS::ApiGateway::Account delete", "AWS::AppSync::GraphQLSchema delete",
    "AWS::ECS::PrimaryTaskSet delete", "AWS::EMR::Step delete"}


def test_every_other_type_needs_something_to_be_made_or_deleted():
    table = json.loads(r.OUTPUT.read_text(encoding="utf-8"))

    silent = {f"{name} {operation}" for name in r.provisioned_properties() for operation in ("create", "delete")
              if operation not in table["types"].get(name, {}).get("needs", {})}

    assert silent == ASKED_NOTHING
    assert all({name, name.split()[0]} & set(table["unasked"]) for name in silent)


def test_no_weaker_action_deletes_a_resource():
    """Each of these needs one of several: by the kind of gateway, principal or thing group, or by what the other is
    needed on."""
    types = json.loads(r.OUTPUT.read_text(encoding="utf-8"))["types"]

    assert {name for name, entry in types.items() if len(entry.get("needs", {}).get("delete", ())) > 1} == {
        "AWS::EC2::VPCGatewayAttachment", "AWS::IAM::Policy", "AWS::IoT::ThingGroup", "AWS::Lambda::ResourcePolicy",
        "AWS::WAFv2::WebACLAssociation"}


def test_every_create_from_something_else_is_beside_one_from_nothing():
    table = json.loads(r.OUTPUT.read_text(encoding="utf-8"))["types"]
    surface = r.provisioned_properties()
    made = {name: entry["needs"]["create"] for name, entry in table.items()
            if any("with" in need for need in entry.get("needs", {}).get("create", ()))}

    assert {name for name in made if name.endswith("::DBCluster")} == {
        "AWS::DocDB::DBCluster", "AWS::Neptune::DBCluster", "AWS::RDS::DBCluster"}
    for name, needs in made.items():
        assert any("with" not in need for need in needs), name
        assert {each for need in needs for each in need.get("with", ())} <= set(surface[name]), name


def test_a_member_that_names_something_else_than_the_property_is_left_open():
    types = json.loads(r.OUTPUT.read_text(encoding="utf-8"))["types"]

    assert types["AWS::EC2::SubnetNetworkAclAssociation"]["needs"]["delete"][0]["members"] == {
        "AssociationId": "AssociationId"}
    assert types["AWS::MemoryDB::Cluster"]["needs"]["delete"][0]["members"] == {
        "ClusterName": "ClusterName", "FinalSnapshotName": "FinalSnapshotName"}


def test_what_only_moves_an_address_neither_makes_nor_releases_one():
    address = json.loads(r.OUTPUT.read_text(encoding="utf-8"))["types"]["AWS::EC2::EIP"]

    assert {work: [need["action"] for need in address["needs"][work]] for work in ("create", "delete")} == {
        "create": ["ec2:AllocateAddress", "ec2:AcceptAddressTransfer"], "delete": ["ec2:ReleaseAddress"]}
    assert {name: [need["action"] for need in needs["create"]] for name, needs in address["granting"].items()} == {
        "InstanceId": ["ec2:AssociateAddress"]}


def test_an_address_another_account_offers_is_accepted_and_none_is_allocated():
    address = json.loads(r.OUTPUT.read_text(encoding="utf-8"))["types"]["AWS::EC2::EIP"]

    allocated, accepted = address["needs"]["create"]
    assert allocated["without"] == accepted["with"] == ["TransferAddress"]
    assert accepted["members"] == {"Address": "TransferAddress"}


def test_an_attachment_is_changed_by_the_action_that_modifies_its_interface():
    needs = json.loads(r.OUTPUT.read_text(encoding="utf-8"))["types"]["AWS::EC2::NetworkInterfaceAttachment"]["needs"]

    assert {work: [need["action"] for need in each] for work, each in needs.items()} == {
        "create": ["ec2:AttachNetworkInterface"], "update": ["ec2:ModifyNetworkInterfaceAttribute"],
        "delete": ["ec2:DetachNetworkInterface"]}


def test_the_tier_of_a_zone_is_changed_by_an_action_of_its_own():
    zone = json.loads(r.OUTPUT.read_text(encoding="utf-8"))["types"]["AWS::Route53::HostedZone"]

    assert {action: written for action, written in zone["writes"].items() if action.startswith(
        "route53:UpdateHostedZone")} == {
            "route53:UpdateHostedZoneComment": ["HostedZoneConfig"],
            "route53:UpdateHostedZoneFeatures": ["HostedZoneFeatures"],
            "route53:UpdateHostedZoneTier": ["HostedZoneConfig/HostedZoneTier"]}
    assert zone["missing"] == {"HostedZoneConfig": {}}


def test_only_a_key_and_a_deletion_with_the_instance_are_on_where_their_template_does_not_say():
    types = json.loads(r.OUTPUT.read_text(encoding="utf-8"))["types"]

    assert {name: entry["missing"] for name, entry in types.items() if "missing" in entry} == {
        "AWS::EC2::NetworkInterfaceAttachment": {"DeleteOnTermination": True},
        "AWS::KMS::Key": {"Enabled": True}, "AWS::KMS::ReplicaKey": {"Enabled": True},
        # A zone without a comment and a tier: nothing is on, and a tier taken out is a change of the tier.
        "AWS::Route53::HostedZone": {"HostedZoneConfig": {}}}


def test_a_policy_inside_another_property_has_the_actions_a_page_gives_it():
    types = json.loads(r.OUTPUT.read_text(encoding="utf-8"))["types"]
    policy = types["AWS::DynamoDB::Table"]["granting"]["StreamSpecification/ResourcePolicy"]

    assert {kind: [need["action"] for need in needs] for kind, needs in policy.items()} == {
        "create": ["dynamodb:PutResourcePolicy"], "give": ["dynamodb:PutResourcePolicy"],
        "take": ["dynamodb:DeleteResourcePolicy"]}
    # The stream is another resource than the table, and the one a create makes has no ARN yet.
    assert all(need["apart"] for needs in policy.values() for need in needs)
    assert [needs[0].get("members") for needs in policy.values()] == [
        None, {"ResourceArn": "StreamArn"}, {"ResourceArn": "StreamArn"}]
    assert "StreamSpecification" in types["AWS::DynamoDB::Table"]["writes"]["dynamodb:UpdateTable"]
    assert types["AWS::MSK::Cluster"]["writes"]["kafka:UpdateConnectivity"] == [
        "ZookeeperAccess", "BrokerNodeGroupInfo/ConnectivityInfo"]
