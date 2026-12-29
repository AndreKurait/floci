#!/usr/bin/env python3
"""Tests for fetch_ec2_conditions.py, on a page in the Service Authorization Reference's markup."""
from __future__ import annotations

import re

import pytest

import fetch_ec2_conditions as f


def row(key: str, description: str, kind: str = "String") -> str:
    return f'<tr><td><a id="{key}"></a>{key}</td><td>{description}</td><td>{kind}</td></tr>'


ARN_OF = row("ec2:LaunchTemplate", "Filters access by the ARN of a launch template", "ARN")
SPECIFIED_IN = row("ec2:IsLaunchTemplateResource",
                   "Filters access by whether users are able to override resources that are specified in the launch "
                   "template", "Bool")
ALIASES = row("ec2:Owner",
              "Filters access by the owner of the resource (amazon, aws-marketplace, or an AWS account ID)")
SERVICE_ALIASES = row("ec2:VpceServiceOwner",
                      "Filters access by the service owner of the VPC endpoint service (amazon, aws-marketplace, or an "
                      "AWS account ID)")
REGION = row("ec2:Region", "Filters access by the name of the AWS Region")
# A Region that is not the one called: what the key holds.
SERVICE_REGION = row("ec2:VpceServiceRegion", "Filters access by the region of the VPC endpoint service")
# "the ARN of the <thing>" names the thing a resource is of, not one a request uses: what the key holds.
OF_THE = row("ec2:Subnet", "Filters access by the ARN of the subnet", "ARN")
OTHER = row("ec2:InstanceType", "Filters access by the type of the instance")
# The page doubles the article on one row.
DOUBLED = row("ec2:VolumeIops", "Filters access by the the number of input/output operations per second (IOPS) "
                                "provisioned for the volume", "Numeric")
VALUES = row("ec2:PlacementGroupStrategy", "Filters access by the instance placement strategy used by the placement "
                                           "group (cluster, spread, or partition)")
TWO_VALUES = row("ec2:MetadataHttpTokens", "Filters access by whether tokens are required when calling the instance "
                                           "metadata service (optional or required)")
NO_FORM = row("ec2:Encrypted", "Filters access by whether the EBS volume is encrypted", "Bool")
ROWS = (ARN_OF + SPECIFIED_IN + ALIASES + SERVICE_ALIASES + REGION + SERVICE_REGION + OF_THE + OTHER + DOUBLED + VALUES
        + TWO_VALUES + NO_FORM)
# The rows of the keys read from a member none of their names gives, as every page has them.
MEMBER_ROWS = "".join(row(reading["key"], reading["row"]) for reading in (*f.MEMBERS, *f.REQUESTED))


def action(name: str, description: str, rowspan: int = 1) -> str:
    return (f'<tr><td rowspan="{rowspan}"><p><span id="list_ec2-action-{name}"></span><a href="#">{name}</a></p></td>'
            f'<td rowspan="{rowspan}"><p>{description}</p></td><td><p>fleet*</p></td><td></td><td>Write</td></tr>')


FLEET_SAYS = ("Grants permission to launch an EC2 Fleet. Resource-level permissions for this action do not include the "
              "resources specified in a launch template. To specify resource-level permissions for resources specified "
              "in a launch template, you must include the resources in the RunInstances action statement")
FLEET = action("CreateFleet", FLEET_SAYS, rowspan=2) + "<tr><td><p>instance*</p></td><td></td></tr>"
PLAIN = action("CreateVpc", "Grants permission to create a VPC with a specified CIDR block")


def page(rows: str = ROWS, actions: str = FLEET + PLAIN, members: str = MEMBER_ROWS) -> str:
    return (f"<table><tr><th>Actions</th><th>Description</th><th>Resource types (*required)</th>"
            f"<th>Condition keys</th><th>Dependent actions</th></tr>{actions}</table>"
            f"<table><tr><th>Condition keys</th><th>Description</th><th>Type</th></tr>{rows}{members}</table>")


LISTS = ("<p>The following example restricts permissions to the tag <code>purpose=testing</code>. It also gives users "
         "access to the resources specified in a launch template: AMIs, instance types, volumes, key pairs, network "
         "interfaces, and security groups. For more information, see the guide.</p>"
         "<p>To specify resource-level permissions for resources specified in a launch template, you must include the "
         "resources in the RunInstances action statement. It also gives users access to the resources specified in a "
         "launch template: network interfaces, key pairs, and volumes.</p>")


ASKS = ("These condition keys control the use of the RunInstances and the ModifyInstanceMetadataOptions APIs and "
        "corresponding CLIs. If a policy is created, and a parameter in the API call does not match the state specified in "
        "the policy using the condition key, the API or CLI call fails with an UnauthorizedOperation response.")
OPTIONS = ("<p><b>Alternatively, enforce IMDSv2 by using the following IAM or SCP condition keys:</b></p><ul><li><p>"
           "<code>ec2:MetadataHttpTokens</code></p></li><li><p><code>ec2:MetadataHttpEndpoint</code></p></li></ul><p>"
           + ASKS.replace("RunInstances", '<a href="#">RunInstances</a>') + "</p><p>For example IAM policies, see</p>")


def pages(reference: str | None = None, listing: str = LISTS, options: str = OPTIONS):
    """A fetch of the Service Authorization Reference's page, the Auto Scaling guide's and the EC2 user guide's."""
    return {f.PAGE: page() if reference is None else reference, f.LISTING_PAGE: listing,
            f.OPTIONS_PAGE: options}.__getitem__


def test_a_key_on_the_arn_of_a_thing_a_request_uses_is_read_with_the_thing():
    keys = {entry["key"]: entry for entry in f.build(pages())["keys"]}
    assert keys["ec2:LaunchTemplate"] == {"key": "ec2:LaunchTemplate", "arnOf": "launch template",
                                          "row": "Filters access by the ARN of a launch template"}


def test_a_key_on_whether_a_resource_is_one_a_thing_specifies_is_read_with_the_thing():
    keys = {entry["key"]: entry for entry in f.build(pages())["keys"]}
    assert keys["ec2:IsLaunchTemplateResource"]["specifiedIn"] == "launch template"
    assert "arnOf" not in keys["ec2:IsLaunchTemplateResource"]


def test_a_key_holding_an_alias_or_an_account_is_read_with_the_aliases():
    keys = {entry["key"]: entry for entry in f.build(pages())["keys"]}
    assert keys["ec2:Owner"] == {"key": "ec2:Owner", "aliases": ["amazon", "aws-marketplace"],
                                 "row": "Filters access by the owner of the resource (amazon, aws-marketplace, or an "
                                        "AWS account ID)"}
    # The thing's words may be capitalized.
    assert keys["ec2:VpceServiceOwner"]["aliases"] == ["amazon", "aws-marketplace"]


def test_a_key_of_a_few_values_is_read_with_the_values():
    keys = {entry["key"]: entry for entry in f.build(pages())["keys"]}
    assert keys["ec2:PlacementGroupStrategy"] == {
        "key": "ec2:PlacementGroupStrategy", "values": ["cluster", "spread", "partition"],
        "row": "Filters access by the instance placement strategy used by the placement group (cluster, spread, or "
               "partition)"}
    # Two values, with no comma.
    assert keys["ec2:MetadataHttpTokens"]["values"] == ["optional", "required"]
    # An alias row's values are its aliases alone.
    assert "values" not in keys["ec2:Owner"]


def test_a_key_saying_what_it_holds_is_read_with_that_past_the_article():
    keys = {entry["key"]: entry for entry in f.build(pages())["keys"]}
    assert keys["ec2:InstanceType"] == {"key": "ec2:InstanceType", "describes": "type of the instance",
                                        "row": "Filters access by the type of the instance"}
    assert keys["ec2:Subnet"]["describes"] == "ARN of the subnet"
    # The article the page doubles is dropped with the other.
    assert keys["ec2:VolumeIops"]["describes"] == ("number of input/output operations per second (IOPS) provisioned "
                                                   "for the volume")


def test_a_row_in_no_form_is_not_read():
    keys = {entry["key"] for entry in f.build(pages())["keys"]}
    assert "ec2:Encrypted" not in keys


def test_an_action_whose_launch_templates_resources_are_checked_as_another_is_read_with_both():
    assert f.build(pages())["actions"] == [
        {"action": "CreateFleet", "thing": "launch template", "checkedAs": "RunInstances", "row": FLEET_SAYS}]


def test_an_action_saying_it_in_other_words_is_refused():
    changed = FLEET_SAYS.replace("you must include the resources in the RunInstances action statement",
                                 "include the resources in a RunInstances statement")
    with pytest.raises(ValueError, match="its wording changed"):
        f.build(pages(page(actions=action("CreateFleet", changed) + PLAIN)))


def test_each_list_of_the_resources_a_thing_specifies_is_read_with_the_thing_as_it_stands():
    assert f.build(pages())["specified"] == [
        {"thing": "launch template", "resources": ["AMIs", "instance types", "volumes", "key pairs",
                                                   "network interfaces", "security groups"],
         "row": "It also gives users access to the resources specified in a launch template: AMIs, instance types, "
                "volumes, key pairs, network interfaces, and security groups."},
        {"thing": "launch template", "resources": ["network interfaces", "key pairs", "volumes"],
         "row": "It also gives users access to the resources specified in a launch template: network interfaces, key "
                "pairs, and volumes."}]


def test_a_list_in_other_words_is_refused():
    changed = LISTS.replace("key pairs, and volumes.", "key pairs; and volumes.")
    with pytest.raises(ValueError, match="its wording changed"):
        f.build(pages(listing=changed))


def test_a_page_whose_layout_changed_is_refused():
    with pytest.raises(ValueError, match="no table"):
        f.build(pages("<table><tr><th>Key</th></tr></table>"))
    for left_out in (ARN_OF, SPECIFIED_IN, ALIASES + SERVICE_ALIASES, REGION, VALUES + TWO_VALUES,
                     SERVICE_REGION + OF_THE + OTHER + DOUBLED):
        assert left_out in ROWS
        with pytest.raises(ValueError, match="gives no key"):
            f.build(pages(page(ROWS.replace(left_out, ""), members="")))
    with pytest.raises(ValueError, match="gives no action"):
        f.build(pages(page(actions=PLAIN)))
    with pytest.raises(ValueError, match="lists no resources"):
        f.build(pages(listing="<p>Launch templates.</p>"))


def test_the_key_holding_the_region_called_is_read_and_no_other_region():
    keys = {entry["key"]: entry for entry in f.build(pages())["keys"]}
    assert keys["ec2:Region"] == {"key": "ec2:Region", "regionCalled": True,
                                  "row": "Filters access by the name of the AWS Region"}
    assert keys["ec2:VpceServiceRegion"] == {"key": "ec2:VpceServiceRegion",
                                             "describes": "region of the VPC endpoint service",
                                             "row": "Filters access by the region of the VPC endpoint service"}


def test_the_file_is_stale_when_the_page_says_something_else():
    vendored = f.build(pages())
    assert not f.stale(vendored, page(), LISTS, OPTIONS)
    assert f.stale(vendored, page(ROWS.replace("a launch template", "a launch configuration")), LISTS, OPTIONS)
    assert f.stale(vendored, page(ROWS.replace("aws-marketplace, ", "")), LISTS, OPTIONS)
    assert f.stale(vendored, page(ROWS.replace("spread, or partition", "or spread")), LISTS, OPTIONS)
    assert f.stale(vendored, page(ROWS.replace("type of the instance", "type of an instance")), LISTS, OPTIONS)
    assert f.stale(vendored, page(actions=action("CreateFleet", FLEET_SAYS.replace("RunInstances", "CreateFleet"))),
                   LISTS, OPTIONS)
    assert f.stale({**vendored, "members": vendored["members"][1:]}, page(), LISTS, OPTIONS)
    assert f.stale(vendored, page(), LISTS.replace("network interfaces, key pairs, and volumes",
                                                   "key pairs and volumes"), OPTIONS)
    assert f.stale(vendored, page(), LISTS, OPTIONS.replace("ec2:MetadataHttpEndpoint",
                                                            "ec2:MetadataHttpPutResponseHopLimit"))


def test_a_key_none_of_whose_names_gives_a_member_is_read_from_the_one_botocore_describes():
    members = {entry["key"]: entry for entry in f.build(pages())["members"]}
    assert members["ec2:MetadataHttpTokens"] == {
        "key": "ec2:MetadataHttpTokens", "type": "instance", "shape": "Instance",
        "member": "MetadataOptions.HttpTokens",
        "row": "Filters access by whether tokens are required when calling the instance metadata service (optional or "
               "required)",
        "sentence": "Indicates whether IMDSv2 is required."}
    assert (members["ec2:InstanceMarketType"]["member"], members["ec2:InstanceMarketType"]["unset"]) == (
        "InstanceLifecycle", "on-demand")
    assert members["ec2:AssociatePublicIpAddress"]["type"] == "network-interface"


@pytest.mark.parametrize(("part", "value", "says"), [
    ("row", "Filters access by whether tokens are used", "its wording changed"),
    ("member", "MetadataOptions.Tokens", "no MetadataOptions.Tokens"),
    ("sentence", "Indicates whether IMDSv1 is required.", "its wording changed"),
    ("member", "MetadataOptions.HttpEndpoint", "its wording changed"),
])
def test_a_reading_neither_page_nor_botocore_says_is_refused(part, value, says):
    reading = next(entry for entry in f.MEMBERS if entry["key"] == "ec2:MetadataHttpTokens")
    rows = {entry["key"]: entry["row"] for entry in f.MEMBERS}
    with pytest.raises(ValueError, match=says):
        f.member_rows(rows, f.ec2_model(), ({**reading, part: value},))


@pytest.mark.parametrize("change", [{"unset": "scheduled"}, {"unset": "none"}, {"unset": None}])
def test_the_value_of_a_key_whose_member_holds_none_is_the_one_of_its_row_the_member_never_has(change):
    reading = {**next(entry for entry in f.MEMBERS if entry["key"] == "ec2:InstanceMarketType"), **change}
    if reading["unset"] is None:
        del reading["unset"]
    with pytest.raises(ValueError, match="ec2:InstanceMarketType holds capacity-block, on-demand, spot"):
        f.member_rows({reading["key"]: reading["row"]}, f.ec2_model(), (reading,))


def test_the_keys_a_parameter_of_a_call_is_checked_by_are_read_with_its_actions():
    assert f.build(pages())["asked"] == [{"keys": ["ec2:MetadataHttpEndpoint", "ec2:MetadataHttpTokens"],
                                          "actions": ["ModifyInstanceMetadataOptions", "RunInstances"], "row": ASKS}]


@pytest.mark.parametrize(("said", "says"), [
    ("does not match the state", "differs from the state"),
    ("These condition keys control", "The keys control"),
    ("ec2:MetadataHttpTokens", "ec2:RoleDelivery"),
])
def test_a_page_saying_it_in_other_words_or_of_a_key_not_read_is_refused(said, says):
    with pytest.raises(ValueError, match="its wording changed"):
        f.build(pages(options=OPTIONS.replace(said, says)))


@pytest.mark.parametrize(("part", "value", "says"), [
    ("row", "Filters access by a profile", "not 'Filters access by a profile'"),
    ("actions", ["RunInstances"], "of RunInstances's IamInstanceProfile"),
    ("member", "Profile", "of AssociateIamInstanceProfile's Profile")])
def test_a_key_of_what_a_request_gives_is_refused_where_its_sources_say_otherwise(part, value, says):
    reading = f.REQUESTED[0]
    rows = {reading["key"]: reading["row"]}
    assert f.requested_rows(rows, f.ec2_model()) == [reading]
    with pytest.raises(ValueError, match=re.escape(says)):
        f.requested_rows(rows, f.ec2_model(), ({**reading, part: value},))
