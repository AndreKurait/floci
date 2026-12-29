#!/usr/bin/env python3
"""Tests for regen_iam_tagging_api_actions.py, on Service Reference documents, descriptions and records in AWS's
shape."""
from __future__ import annotations

import copy
import json

import pytest

import fetch_service_authorization_tagging as f
import regen_iam_tagging_api_actions as g

REQUEST_TAG = "aws:RequestTag/${TagKey}"
TAG_KEYS = "aws:TagKeys"
TAGS_FORMAT = "arn:${Partition}:apigateway:${Region}::/tags/${UrlEncodedResourceARN}"
ADD = "Grants permission to add tags to a resource"
REMOVE = "Grants permission to remove tags from a resource"


def action(name: str, *resources: str, keys: tuple[str, ...] = (), tagging: bool = True, plane: bool = False) -> dict:
    found = {"Name": name, "Annotations": {"Properties": {"IsTaggingOnly": tagging, "IsDataPlane": plane}},
             "Resources": [{"Name": resource} for resource in resources]}
    if keys:
        found["ActionConditionKeys"] = list(keys)
    return found


def rowed(listed: dict, **keys: tuple[str, ...]) -> dict:
    """The action with a row for each resource type, that lists condition keys of its own."""
    return {**listed, "Resources": [{"Name": kind, "ConditionKeys": list(own)} for kind, own in keys.items()]}


def operation(name: str, *actions: str, clients: tuple[str, ...] = ()) -> dict:
    return {"Name": name, "AuthorizedActions": [dict(zip(("Service", "Name"), a.split(":", 1))) for a in actions],
            "SDK": [{"Name": client} for client in clients]}


def document(name: str, actions: list[dict], resources: dict[str, list[str]] | None = None,
             operations: list[dict] | None = None) -> dict:
    return {"Name": name, "Actions": actions, "Operations": operations or [],
            "Resources": [{"Name": kind, "ConditionKeys": keys} for kind, keys in (resources or {}).items()]}


DOCUMENTS = [
    document("sqs", [action("TagQueue", "queue", keys=(REQUEST_TAG, TAG_KEYS)),
                     action("UntagQueue", "queue", keys=(TAG_KEYS,)),
                     action("SendMessage", "queue", tagging=False)]),
    document("ec2", [action("CreateTags", "instance", keys=("ec2:CreateAction",)),
                     action("DeleteTags", "instance", keys=(TAG_KEYS,))],
             {"instance": [REQUEST_TAG, "aws:ResourceTag/${TagKey}", TAG_KEYS]}),
    document("s3", [action("PutBucketTagging", "bucket"), action("TagResource", "bucket", keys=(REQUEST_TAG, TAG_KEYS)),
                    action("UntagResource", "bucket", keys=(TAG_KEYS,)), action("GetBucketTagging", "bucket",
                                                                                 tagging=False),
                    action("PutObjectTagging", "object", "accesspointobject", plane=True),
                    action("DeleteObjectTagging", "object", "accesspointobject", plane=True),
                    action("ReplicateTags", "object")],
             operations=[operation("DeleteBucketTagging", "s3:PutBucketTagging")]),
    document("logs", [action("TagLogGroup", "log-group"), action("TagResource", "log-group"),
                      action("UntagLogGroup", "log-group"), action("UntagResource", "log-group")]),
    document("memorydb", [action("TagResource", "cluster", "reservednode"), action("UntagResource", "cluster")]),
    document("servicediscovery", [action("TagResource", keys=(REQUEST_TAG, TAG_KEYS)),
                                  action("UntagResource", keys=(TAG_KEYS,))]),
    document("apigateway", [action("PUT", "Tags", keys=(REQUEST_TAG, TAG_KEYS), tagging=False),
                            action("POST", keys=(REQUEST_TAG, TAG_KEYS), tagging=False),
                            action("DELETE", "Tags", keys=(REQUEST_TAG, TAG_KEYS), tagging=False),
                            action("PATCH", "RestApi", keys=(TAG_KEYS,), tagging=False)],
             {"Tags": [REQUEST_TAG]},
             operations=[operation("TagResource", "apigateway:PATCH", "apigateway:POST", "apigateway:PUT",
                                   clients=("apigateway", "apigatewayv2")),
                         operation("UntagResource", "apigateway:DELETE", "apigateway:PATCH",
                                   clients=("apigateway", "apigatewayv2"))]),
    document("glue", [action("TagResource", "connection", "job"), action("UntagResource", "connection", "job"),
                      action("GetConnection", "connection", tagging=False)]),
    document("scheduler", [action("TagResource", "schedule-group"), action("UntagResource", "schedule-group")]),
    document("route53", [action("ChangeTagsForResource", "hostedzone")]),
    document("sts", [action("TagSession", "role"), action("TagGetWebIdentityToken")]),
    document("elasticloadbalancing", [action("AddTags", "loadbalancer/app/"), action("RemoveTags", "loadbalancer/app/"),
                                      action("TagResource", "proxy"), action("UntagResource", "proxy")]),
    document("kinesisvideo", [action("TagResource", "channel", "stream"), action("TagStream", "stream"),
                              action("UntagResource", "channel", "stream"), action("UntagStream", "stream")]),
    document("cloudwatch", [action("TagResource", "alarm"), action("UntagResource", "alarm")]),
    document("rds", [action("AddTagsToResource", "db"), action("RemoveTagsFromResource", "db"),
                     action("AddTagsToDataGroup")]),
    document("kinesis", [rowed(action("TagResource"), stream=(REQUEST_TAG, TAG_KEYS), queue=()),
                         rowed(action("UntagResource"), stream=(TAG_KEYS,), queue=())]),
]

ARN_FORMATS = {
    "sqs": {"queue": "arn:${Partition}:sqs:${Region}:${Account}:${QueueName}"},
    "ec2": {"instance": "arn:${Partition}:ec2:${Region}:${Account}:instance/${InstanceId}"},
    "s3": {"bucket": "arn:${Partition}:s3:::${BucketName}",
           "object": "arn:${Partition}:s3:::${BucketName}/${ObjectName}",
           "accesspointobject": "arn:${Partition}:s3:${Region}:${Account}:accesspoint/${AccessPointName}/object/"
                                "${ObjectName}"},
    "logs": {"log-group": "arn:${Partition}:logs:${Region}:${Account}:log-group:${LogGroupName}"},
    "memorydb": {"cluster": "arn:${Partition}:memorydb:${Region}:${Account}:cluster/${ClusterName}",
                 "reservednode": "arn:${Partition}:memorydb:${Region}:${Account}:reservednode/${ReservationID}"},
    "servicediscovery": {"namespace": "arn:${Partition}:servicediscovery:${Region}:${Account}:namespace/${Id}"},
    "apigateway": {"Tags": TAGS_FORMAT, "RestApi": "arn:${Partition}:apigateway:${Region}::/restapis/${RestApiId}",
                   "Api": "arn:${Partition}:apigateway:${Region}::/apis/${ApiId}"},
    "glue": {"connection": "arn:${Partition}:glue:${Region}:${Account}:connection/${ConnectionName}",
             "job": "arn:${Partition}:glue:${Region}:${Account}:job/${JobName}"},
    "scheduler": {"schedule": "arn:${Partition}:scheduler:${Region}:${Account}:schedule/${GroupName}/${ScheduleName}",
                  "schedule-group": "arn:${Partition}:scheduler:${Region}:${Account}:schedule-group/${GroupName}"},
    "kinesis": {"stream": "arn:${Partition}:kinesis:${Region}:${Account}:stream/${StreamName}",
                "queue": "arn:${Partition}:kinesis:${Region}:${Account}:queue/${QueueId}"},
    "route53": {"hostedzone": "arn:${Partition}:route53:::hostedzone/${Id}"},
    "sts": {"role": "arn:${Partition}:iam::${Account}:role/${RoleNameWithPath}"},
    "elasticloadbalancing": {
        "loadbalancer/app/": "arn:${Partition}:elasticloadbalancing:${Region}:${Account}:loadbalancer/app/${Name}/${Id}",
        "proxy": "arn:${Partition}:elasticloadbalancing:${Region}:${Account}:proxy/${Name}"},
    "kinesisvideo": {"channel": "arn:${Partition}:kinesisvideo:${Region}:${Account}:channel/${ChannelName}",
                     "stream": "arn:${Partition}:kinesisvideo:${Region}:${Account}:stream/${StreamName}"},
    "cloudwatch": {"alarm": "arn:${Partition}:cloudwatch:${Region}:${Account}:alarm:${AlarmName}"},
    "rds": {"db": "arn:${Partition}:rds:${Region}:${Account}:db:${DbInstanceName}",
            "data-group": "arn:${Partition}:rds:${Region}:${Account}:data-group:${DataGroupId}"},
}

ROUTES = {"models": {
    "apigateway": {"operations": [["TagResource", {"method": "PUT", "requestUri": "/tags/{resource_arn+}"}],
                                  ["UntagResource", {"method": "DELETE", "requestUri": "/tags/{resource_arn+}"}],
                                  ["GetRestApi", {"method": "GET", "requestUri": "/restapis/{restapi_id}"}]]},
    "apigatewayv2": {"operations": [["TagResource", {"method": "POST", "requestUri": "/v2/tags/{resource-arn}"}],
                                    ["UntagResource", {"method": "DELETE", "requestUri": "/v2/tags/{resource-arn}"}],
                                    ["GetApi", {"method": "GET", "requestUri": "/v2/apis/{apiId}"}]]},
}}

PERMISSIONS = {"operations": [
    {"operation": "TagResources", "action": "tag:TagResources", "side": "tag",
     "examples": [{"namespace": "ec2", "type": "instance", "permissions": ["tag:TagResources", "ec2:CreateTags"]},
                  {"namespace": "cloudwatch", "type": "alarm",
                   "permissions": ["tag:TagResources", "cloudwatch:TagResource"]}],
     "also": [{"namespace": "s3", "type": "bucket", "action": "s3:GetBucketTagging",
               "sentence": "For example, to tag an Amazon S3 bucket, you must also have the s3:GetBucketTagging "
                           "permission."}]},
    {"operation": "UntagResources", "action": "tag:UntagResources", "side": "untag",
     "examples": [{"namespace": "ec2", "type": "instance", "permissions": ["tag:UntagResources", "ec2:DeleteTags"]}],
     "also": [{"namespace": "glue", "type": "connection", "action": "glue:GetConnection",
               "sentence": "For example, to untag AWS Glue Connection, you must also have the glue:GetConnection "
                           "permission."}]},
]}

# Each tagging-only action's description, as the Service Authorization Reference words it.
SAID = {
    "route53:ChangeTagsForResource": "Grants permission to add, edit, or delete tags for a health check or hosted zone",
    "logs:TagLogGroup": "Grants permission to add or update the specified tags for the specified log group",
    "s3:DeleteObjectTagging": "Grants permission to use the tagging subresource to remove the entire tag set from the "
                              "specified object",
    "s3:PutObjectTagging": "Grants permission to set the supplied tag-set to an object that already exists in a bucket",
    "s3:ReplicateTags": "Grants permission to replicate object tags to the destination bucket",
    "sts:TagSession": "Grants permission to add tags to a STS session",
    "sts:TagGetWebIdentityToken": "Grants permission to add tags to the JSON Web Token (JWT) generated by the "
                                  "GetWebIdentityToken API",
}


def described(documents: list[dict]) -> dict:
    """The descriptions of every tagging-only action of `documents`: `SAID`'s, or one adding or removing tags; and the
    request-tag keys of the actions and types of the mapped ones, as the fetcher vendors them."""
    actions = []
    for each in documents:
        for listed in each["Actions"]:
            if listed["Annotations"]["Properties"]["IsTaggingOnly"]:
                full = f"{each['Name']}:{listed['Name']}"
                words = SAID.get(full) or (REMOVE if listed["Name"].startswith(("Untag", "Remove", "Delete")) else ADD)
                actions.append({"action": full, "page": f"list_{each['Name']}", "description": words})
    mapped = {each["Name"]: each for each in documents if each["Name"] in ARN_FORMATS}
    keys = f.request_keys(mapped, f.also_actions(PERMISSIONS, EXCEPTIONS), set(g.method_types(ARN_FORMATS)))
    return {"pages": [], "actions": actions, "requestKeys": keys}


def record(kind: str, **fields) -> dict:
    return {"kind": kind, **fields, "url": f"https://docs.aws.amazon.com/{kind}.md", "sentences": [f"{kind} says so."]}


EXCEPTIONS = {"exceptions": [
    record("notRead", actions=["sts:TagSession"]),
    record("notRead", actions=["sts:TagGetWebIdentityToken"]),
    record("notRead", actions=["s3:ReplicateTags"]),
    record("anyOf", namespace="s3", type="bucket", actions=["s3:PutBucketTagging", "s3:TagResource",
                                                            "s3:UntagResource"]),
    record("anyOf", namespace="logs", type="log-group", actions=["logs:TagResource", "logs:TagLogGroup"]),
    record("anyOf", namespace="logs", type="log-group", actions=["logs:UntagLogGroup", "logs:UntagResource"]),
    record("notCandidate", namespace="kinesisvideo", type="stream", side="tag", action="kinesisvideo:TagResource",
           instead="kinesisvideo:TagStream"),
    record("notCandidate", namespace="kinesisvideo", type="stream", side="untag", action="kinesisvideo:UntagResource",
           instead="kinesisvideo:UntagStream"),
    record("candidate", namespace="s3", type="bucket", side="untag", action="s3:PutBucketTagging",
           operation="DeleteBucketTagging"),
    record("also", namespace="apigateway", type="*", sides=["tag", "untag"], action="apigateway:PATCH"),
    record("notTaggable", namespace="scheduler", type="schedule"),
]}

TAG_ON_CREATE = {"operations": {"sqs:CreateQueue": {"tagging": ["sqs:TagQueue"]},
                                "s3:PutObject": {"tagging": ["s3:PutObjectTagging"]},
                                "sts:AssumeRole": {"tagging": ["sts:TagSession"]},
                                "rds:CreateDataGroup": {"tagging": ["rds:AddTagsToDataGroup"]},
                                "autoscaling:CreateAutoScalingGroup": {"tagging": ["autoscaling:CreateOrUpdateTags"]}}}

INPUTS = {"arnFormats": ARN_FORMATS, "permissions": PERMISSIONS, "routes": ROUTES, "tagOnCreate": TAG_ON_CREATE,
          "descriptions": described(DOCUMENTS), "exceptions": EXCEPTIONS}


def inputs(**changes) -> dict:
    return {**copy.deepcopy(INPUTS), **changes}


@pytest.fixture
def built() -> dict:
    document, problems = g.build(DOCUMENTS, "test", inputs())
    assert problems == []
    return document


def test_the_name_rule_reads_tagging_and_untagging_actions_in_any_case():
    assert g.side_of("TagQueue") == ("tag",)
    assert g.side_of("AddTagsToStream") == ("tag",)
    assert g.side_of("CreateTags") == ("tag",)
    assert g.side_of("PutBucketTagging") == ("tag",)
    assert g.side_of("UntagResource") == ("untag",)
    assert g.side_of("UnTagResource") == ("untag",)
    assert g.side_of("RemoveTagsFromResource") == ("untag",)
    assert g.side_of("DeleteTags") == ("untag",)
    assert g.side_of("ChangeTagsForResource") == ("tag", "untag")
    assert g.side_of("SetCapacityTags") == ()
    assert g.side_of("ReplicateTags") == ()


@pytest.mark.parametrize("description, sides", [
    ("Grants permission to add tags to a resource", ("tag",)),
    ("Grants permission to Tag a Bedrock resource", ("tag",)),
    ("Grants permission to add or update the specified tags for the specified log group", ("tag",)),
    ("Grants permission to call TagResource API to tag a resource", ("tag",)),
    ("Grants permission to call UntagResource API to untag a resource", ("untag",)),
    ("Grants permission to add or overwrites one or more tags for the specified resource", ("tag",)),
    ("Grants permission to put or replace tags on an existing Amazon S3 Storage Lens configuration", ("tag",)),
    ("Controls permission to create or update tags that are attached to an AWS KMS key", ("tag",)),
    ("Grants permission to remove one or more tags from your Kinesis video streams", ("untag",)),
    ("Grants permissions to remove the tags identified by the TagKeys list from a resource", ("untag",)),
    ("Grants permission to disassociate tags from an AWS resource", ("untag",)),
    ("Grants permission to use the tagging subresource to remove the entire tag set from the specified object",
     ("untag",)),
    ("Grants permission to add, edit, or delete tags for a health check, health check source, or hosted zone",
     ("tag", "untag")),
    ("Grants permission to add tags to an Elastic Beanstalk resource and to update tag values", ("tag",)),
    ("Grants permission to return a list of tags for a resource", ()),
    ("Grants permission to replicate object tags to the destination bucket", ()),
    ("Doesn't grant permission to update tags. To grant permission to add tags, specify elasticbeanstalk:AddTags", ()),
])
def test_a_description_is_read_as_the_sides_its_verbs_give(description, sides):
    assert g.side_of_description(description) == sides


def test_not_read_actions_are_read_as_neither_side():
    assert {"sts:TagSession", "sts:TagGetWebIdentityToken"} <= g.not_read(g.exceptions_of(EXCEPTIONS))
    unread = g.not_read(g.exceptions_of(EXCEPTIONS))
    sides, problems = g.described_sides(described(DOCUMENTS), unread)
    assert problems == [] and "sts:TagSession" not in sides
    by_type, _, undescribed = g.candidates("sts", DOCUMENTS[10], sides, set(), unread)
    assert by_type == {} and undescribed == []


def test_a_description_read_as_neither_side_stops_the_sync_unless_not_read():
    descriptions = described(DOCUMENTS)
    descriptions["actions"].append({"action": "sqs:RelabelQueue", "page": "list_sqs",
                                    "description": "Grants permission to relabel a queue"})
    unread = g.not_read(g.exceptions_of(EXCEPTIONS))
    _, problems = g.described_sides(descriptions, unread)
    assert problems == [f"sqs:RelabelQueue only tags, but its description on list_sqs ('Grants permission to relabel a "
                        f"queue') reads as neither tagging nor untagging: name it notRead or widen the verbs read"]
    assert g.described_sides(descriptions, unread | {"sqs:RelabelQueue"})[1] == []


def test_a_name_reading_otherwise_than_its_description_stops_the_sync_and_the_check(built):
    descriptions = described(DOCUMENTS)
    for each in descriptions["actions"]:
        if each["action"] == "sqs:TagQueue":
            each["description"] = REMOVE
    _, problems = g.build(DOCUMENTS, "test", inputs(descriptions=descriptions))
    wanted = "sqs:TagQueue's description reads as ['untag'], but its name as ['tag']"
    assert any(problem.startswith(wanted) for problem in problems)
    assert any(problem.startswith(wanted) for problem in g.derive(built, inputs(descriptions=descriptions)))


def test_descriptions_of_one_action_on_several_pages_must_read_alike():
    descriptions = described(DOCUMENTS)
    descriptions["actions"].append({"action": "sqs:TagQueue", "page": "list_sqs2", "description": REMOVE})
    assert any("sqs:TagQueue's descriptions read as different sides" in problem
               for problem in g.described_sides(descriptions, set())[1])


def test_a_tagging_only_action_with_no_vendored_description_stops_the_sync():
    descriptions = described(DOCUMENTS)
    descriptions["actions"] = [each for each in descriptions["actions"] if each["action"] != "sqs:UntagQueue"]
    _, problems = g.build(DOCUMENTS, "test", inputs(descriptions=descriptions))
    assert any(problem.startswith("sqs:UntagQueue only tags, but no description of it is vendored")
               for problem in problems)


def test_each_type_is_keyed_on_its_own_candidates(built):
    elb = built["namespaces"]["elasticloadbalancing"]
    assert elb["loadbalancer/app/"]["tag"] == ["elasticloadbalancing:AddTags"]
    assert elb["proxy"]["tag"] == ["elasticloadbalancing:TagResource"]
    assert built["namespaces"]["sqs"]["queue"] == {
        "tag": ["sqs:TagQueue"], "untag": ["sqs:UntagQueue"],
        "requestKeys": {"sqs:TagQueue": [REQUEST_TAG, TAG_KEYS], "sqs:UntagQueue": [TAG_KEYS]}}
    assert built["namespaces"]["route53"]["hostedzone"] == {"tag": ["route53:ChangeTagsForResource"],
                                                             "untag": ["route53:ChangeTagsForResource"]}
    assert "role" not in built["namespaces"].get("sts", {})


def test_request_keys_come_from_the_action_or_its_type(built):
    assert built["namespaces"]["ec2"]["instance"]["requestKeys"] == {"ec2:CreateTags": [REQUEST_TAG, TAG_KEYS],
                                                                     "ec2:DeleteTags": [REQUEST_TAG, TAG_KEYS]}
    assert "s3:PutBucketTagging" not in built["namespaces"]["s3"]["bucket"]["requestKeys"]


def test_request_keys_come_from_the_action_s_row_of_the_type(built):
    assert built["namespaces"]["kinesis"]["stream"]["requestKeys"] == {"kinesis:TagResource": [REQUEST_TAG, TAG_KEYS],
                                                                       "kinesis:UntagResource": [TAG_KEYS]}
    assert "requestKeys" not in built["namespaces"]["kinesis"]["queue"]
    edited = copy.deepcopy(built)
    del edited["namespaces"]["kinesis"]["stream"]["requestKeys"]
    edited["namespaces"]["kinesis"]["queue"]["requestKeys"] = {"kinesis:UntagResource": [TAG_KEYS]}
    problems = g.derive(edited, inputs())
    assert any(problem.startswith("kinesis stream gives the request keys") for problem in problems)
    assert any(problem.startswith("kinesis queue gives the request keys") for problem in problems)


def test_an_action_api_gateway_also_needs_takes_its_own_request_keys_alone(built):
    # PATCH is checked on the resource itself, so the Tags type's keys are not its own.
    keys = built["namespaces"]["apigateway"]["*"]["requestKeys"]
    assert keys["apigateway:PATCH"] == [TAG_KEYS]
    assert keys["apigateway:PUT"] == [REQUEST_TAG, TAG_KEYS]


def test_the_check_fails_when_an_entry_drops_an_action_s_request_keys(built):
    # Without aws:TagKeys, a ForAllValues condition on the keys an UntagResources request removes would pass.
    edited = copy.deepcopy(built)
    edited["namespaces"]["sqs"]["queue"]["requestKeys"].pop("sqs:UntagQueue")
    assert any(problem.startswith("sqs queue gives the request keys") for problem in g.derive(edited, inputs()))


@pytest.mark.parametrize("action, keys", [
    ("sqs:TagQueue", [REQUEST_TAG]),  # aws:TagKeys dropped from one action
    ("sqs:UntagQueue", [REQUEST_TAG]),  # a key replaced by another
    ("sqs:UntagQueue", [REQUEST_TAG, TAG_KEYS]),  # a key the reference does not list added
])
def test_the_check_fails_when_an_entry_alters_a_request_key(built, action, keys):
    edited = copy.deepcopy(built)
    edited["namespaces"]["sqs"]["queue"]["requestKeys"][action] = keys
    assert any(problem.startswith("sqs queue gives the request keys") for problem in g.derive(edited, inputs()))


def test_the_check_fails_on_the_request_keys_of_an_action_api_gateway_also_needs(built):
    edited = copy.deepcopy(built)
    edited["namespaces"]["apigateway"]["*"]["requestKeys"]["apigateway:PATCH"] = [REQUEST_TAG, TAG_KEYS]
    assert any(problem.startswith("apigateway * gives the request keys") for problem in g.derive(edited, inputs()))


def test_the_check_fails_on_an_action_whose_request_keys_are_not_vendored(built):
    descriptions = described(DOCUMENTS)
    del descriptions["requestKeys"]["actions"]["sqs:UntagQueue"]
    assert any("names ['sqs:UntagQueue'], whose request keys" in problem
               for problem in g.derive(built, inputs(descriptions=descriptions)))


def test_the_check_derives_request_keys_from_the_type_too(built):
    descriptions = described(DOCUMENTS)
    descriptions["requestKeys"]["types"]["ec2"]["instance"] = [TAG_KEYS]
    assert any(problem.startswith("ec2 instance gives the request keys")
               for problem in g.derive(built, inputs(descriptions=descriptions)))


def test_a_type_with_several_candidates_is_any_of_them_where_a_page_says_each_does(built):
    log_group = built["namespaces"]["logs"]["log-group"]
    assert log_group["tag"] == ["logs:TagLogGroup", "logs:TagResource"]
    assert log_group["untag"] == ["logs:UntagLogGroup", "logs:UntagResource"]
    assert "unmeasured" not in log_group


def test_a_type_with_a_candidate_no_any_of_record_names_stops_the_sync():
    documents = DOCUMENTS + [document("kinesisanalytics", [action("TagResource", "application"),
                                                           action("AddTagsToApplication", "application")])]
    formats = {**ARN_FORMATS, "kinesisanalytics": {
        "application": "arn:${Partition}:kinesisanalytics:${Region}:${Account}:application/${ApplicationName}"}}
    _, _, problems = g.build_namespaces(documents, inputs(arnFormats=formats, descriptions=described(documents)))
    assert any("kinesisanalytics application has several tag candidates" in problem for problem in problems)
    exceptions = copy.deepcopy(EXCEPTIONS)
    exceptions["exceptions"][4]["actions"].remove("logs:TagLogGroup")
    _, _, problems = g.build_namespaces(DOCUMENTS, inputs(exceptions=exceptions))
    assert any("logs log-group has several tag candidates" in problem for problem in problems)


def test_a_kinesis_video_stream_takes_only_the_stream_actions_its_api_reference_names(built):
    # "Adds one or more tags to a signaling channel only. Note : To tag streams, use the TagStream API instead."
    stream = built["namespaces"]["kinesisvideo"]["stream"]
    assert stream["tag"] == ["kinesisvideo:TagStream"] and stream["untag"] == ["kinesisvideo:UntagStream"]
    assert built["namespaces"]["kinesisvideo"]["channel"]["tag"] == ["kinesisvideo:TagResource"]


def test_a_not_candidate_record_the_reference_no_longer_bears_out_stops_the_sync():
    documents = [d for d in DOCUMENTS if d["Name"] != "kinesisvideo"] + [
        document("kinesisvideo", [action("TagResource", "channel", "stream"), action("UntagResource", "channel")])]
    _, _, problems = g.build_namespaces(documents, inputs(descriptions=described(documents)))
    assert any("says kinesisvideo:TagResource is no tag candidate of kinesisvideo stream" in problem
               for problem in problems)


def test_a_one_sided_type_is_unmapped_on_its_missing_side(built):
    assert built["namespaces"]["memorydb"]["reservednode"]["untag"] == []
    assert built["namespaces"]["memorydb"]["cluster"]["untag"] == ["memorydb:UntagResource"]


def test_a_namespace_whose_tagging_actions_name_no_type_is_checked_on_any_resource(built):
    assert built["namespaces"]["servicediscovery"] == {"*": {
        "tag": ["servicediscovery:TagResource"], "untag": ["servicediscovery:UntagResource"], "on": "*",
        "requestKeys": {"servicediscovery:TagResource": [REQUEST_TAG, TAG_KEYS],
                        "servicediscovery:UntagResource": [TAG_KEYS]}}}


def test_the_namespace_authorized_by_method_is_the_one_with_a_resource_named_by_a_url_encoded_arn():
    assert g.method_types(ARN_FORMATS) == {"apigateway": "Tags"}
    with pytest.raises(ValueError, match="several types named by a URL-encoded ARN"):
        g.method_types({"apigateway": {"Tags": TAGS_FORMAT, "More": TAGS_FORMAT + "/more"}})


def test_api_gateway_is_checked_by_each_client_s_method_on_its_tags_resource(built):
    entry = built["namespaces"]["apigateway"]["*"]
    assert entry["tag"] == ["apigateway:PUT"] and entry["untag"] == ["apigateway:DELETE"]
    assert entry["byPath"] == {"/apis/": {"tag": ["apigateway:POST"]}}
    assert entry["on"] == TAGS_FORMAT and "unmeasured" not in entry
    assert entry["requestKeys"]["apigateway:POST"] == [REQUEST_TAG, TAG_KEYS]


def test_the_second_client_s_prefix_must_be_one_its_routes_alone_use():
    assert g.client_prefixes(ROUTES, "apigatewayv2", "apigateway") == {"/apis/"}
    routes = copy.deepcopy(ROUTES)
    routes["models"]["apigatewayv2"]["operations"][2][1]["requestUri"] = "/v2/restapis/{apiId}"
    _, problems = g.by_method(routes, ARN_FORMATS, {}, {})
    assert any("gives /apis/ to other routes than apigatewayv2's" in problem for problem in problems)


def test_api_gateway_also_needs_patch_on_the_resource_itself_to_tag_or_untag_it(built):
    # "To update the tags for a resource, the user must have PATCH permissions for that resource."
    entry = built["namespaces"]["apigateway"]["*"]
    assert entry["also"] == {"tag": ["apigateway:PATCH"], "untag": ["apigateway:PATCH"]}
    assert entry["alsoOn"] == "arn"


def test_api_gateway_s_clients_and_also_must_be_what_the_reference_lists_for_its_tagging_operations():
    documents = [d for d in DOCUMENTS if d["Name"] != "apigateway"] + [document("apigateway", DOCUMENTS[6]["Actions"],
                                                                                operations=[
        operation("TagResource", "apigateway:POST", "apigateway:PUT", clients=("apigateway",)),
        operation("UntagResource", "apigateway:DELETE", "apigateway:PATCH", clients=("apigateway",))])]
    _, problems = g.build(documents, "test", inputs())
    assert any("lists apigateway's TagResource for the clients ['apigateway']" in problem for problem in problems)
    assert any("apigateway also needs apigateway:PATCH, which the reference does not list for both" in problem
               for problem in problems)


def test_the_check_derives_api_gateway_s_also_from_its_record(built):
    edited = copy.deepcopy(built)
    edited["namespaces"]["apigateway"]["*"].pop("alsoOn")
    assert "apigateway is not what its ARN formats, rest-routes.json and the vendored also give" in g.derive(
        edited, inputs())


def test_the_s3_bucket_is_any_of_its_native_actions_and_also_needs_reading_its_tags(built):
    bucket = built["namespaces"]["s3"]["bucket"]
    assert bucket["tag"] == ["s3:PutBucketTagging", "s3:TagResource"]
    assert bucket["untag"] == ["s3:PutBucketTagging", "s3:UntagResource"]
    assert bucket["also"] == {"tag": ["s3:GetBucketTagging"], "untag": ["s3:GetBucketTagging"]}
    assert "sources" not in bucket


def test_untagging_a_bucket_also_needs_reading_its_tags_until_measured():
    """No page says untagging a bucket needs s3:GetBucketTagging: the stricter reading is kept, unsourced."""
    assert g.UNMEASURED_ALSO == {("s3", "bucket", "untag"): "s3:GetBucketTagging"}
    also = g.vendored_also(PERMISSIONS, g.exceptions_of(EXCEPTIONS))
    assert also[("s3", "bucket", "tag")] == ["s3:GetBucketTagging"]
    assert also[("s3", "bucket", "untag")] == ["s3:GetBucketTagging"]


def test_a_candidate_record_naming_an_action_the_reference_does_not_mark_as_tagging_stops_the_sync():
    documents = [d for d in DOCUMENTS if d["Name"] != "s3"] + [
        document("s3", [action("TagResource", "bucket"), action("UntagResource", "bucket"),
                        action("PutBucketTagging", "bucket", tagging=False),
                        action("GetBucketTagging", "bucket", tagging=False)],
                 operations=[operation("DeleteBucketTagging", "s3:UntagResource")])]
    _, _, problems = g.build_namespaces(documents, inputs(descriptions=described(documents)))
    assert any("makes s3:PutBucketTagging a untag candidate of s3 bucket, which the reference does not list" in problem
               for problem in problems)
    assert any("says DeleteBucketTagging needs s3:PutBucketTagging, which the reference does not list" in problem
               for problem in problems)


def test_a_glue_connection_also_needs_reading_it_to_untag(built):
    assert built["namespaces"]["glue"]["connection"]["also"] == {"untag": ["glue:GetConnection"]}
    assert "also" not in built["namespaces"]["glue"]["job"]


def test_types_the_tagging_api_does_not_tag_have_no_entry(built):
    assert built["notTaggable"]["s3"] == {
        "accesspointobject": {"dataPlane": ["s3:DeleteObjectTagging", "s3:PutObjectTagging"]},
        "object": {"dataPlane": ["s3:DeleteObjectTagging", "s3:PutObjectTagging"]}}
    assert built["notTaggable"]["scheduler"] == {"schedule": {"url": "https://docs.aws.amazon.com/notTaggable.md",
                                                              "sentences": ["notTaggable says so."]}}
    assert "object" not in built["namespaces"]["s3"] and "schedule" not in built["namespaces"]["scheduler"]


def test_a_type_with_a_tagging_action_of_the_control_plane_is_taggable():
    documents = [d for d in DOCUMENTS if d["Name"] != "s3"] + [
        document("s3", [action("PutObjectTagging", "object", "accesspointobject", plane=True),
                        action("TagResource", "object")])]
    assert g.data_plane_types("s3", documents[-1], set()) == {"accesspointobject": ["s3:PutObjectTagging"]}


def test_tag_on_create_exceptions_are_the_actions_of_untaggable_types_or_of_no_type(built):
    assert built["tagOnCreateExceptions"] == {
        "rds:AddTagsToDataGroup": "is listed with no resource type, and rds's tagging actions name types, so no type "
                                  "here has it as a candidate",
        "s3:PutObjectTagging": "tags only accesspointobject, object, which the tagging API does not tag (notTaggable)"}


def test_the_built_file_passes_its_offline_check(built):
    assert g.validate(built) == []
    assert g.derive(built, inputs()) == []


def test_render_gives_the_document_back(built):
    assert json.loads(g.render(built)) == built


def test_check_fails_on_a_hand_edited_entry(built):
    edited = copy.deepcopy(built)
    edited["namespaces"]["s3"]["bucket"]["also"]["tag"] = []
    assert g.validate(edited)
    edited["namespaces"]["s3"]["bucket"]["also"].pop("tag")
    assert any("s3 bucket does not also need ['s3:GetBucketTagging'] on tag" in problem
               for problem in g.derive(edited, inputs()))
    edited = copy.deepcopy(built)
    edited["namespaces"]["s3"]["bucket"]["also"].pop("untag")
    assert any("s3 bucket does not also need ['s3:GetBucketTagging'] on untag" in problem
               for problem in g.derive(edited, inputs()))
    edited = copy.deepcopy(built)
    edited["namespaces"]["apigateway"]["*"]["byPath"]["/apis/"]["tag"] = ["apigateway:PUT"]
    assert "apigateway is not what its ARN formats, rest-routes.json and the vendored also give" in g.derive(
        edited, inputs())
    edited = copy.deepcopy(built)
    edited["namespaces"]["s3"]["bucket"]["untag"] = ["s3:UntagResource"]
    assert any("s3 bucket untag does not give s3:PutBucketTagging" in problem for problem in g.derive(edited, inputs()))
    edited = copy.deepcopy(built)
    edited["namespaces"]["kinesisvideo"]["stream"]["tag"] = ["kinesisvideo:TagResource", "kinesisvideo:TagStream"]
    problems = g.derive(edited, inputs())
    assert any("kinesisvideo stream tag gives kinesisvideo:TagResource, which" in problem for problem in problems)
    assert any("kinesisvideo stream has several tag candidates" in problem for problem in problems)
    edited = copy.deepcopy(built)
    edited["notTaggable"].pop("scheduler")
    assert any("notTaggable does not give scheduler schedule" in problem for problem in g.derive(edited, inputs()))
    edited = copy.deepcopy(built)
    edited["namespaces"]["sqs"]["queue"]["tag"] = ["sqs:UntagQueue"]
    assert any("sqs queue gives sqs:UntagQueue to tag, which neither its description nor a candidate record gives"
               in problem for problem in g.derive(edited, inputs()))


def test_check_fails_on_a_type_the_request_resources_table_dropped(built):
    changed = inputs()
    changed["arnFormats"]["logs"].pop("log-group")
    assert any(problem.startswith("logs log-group is no type the request resources table gives")
               for problem in g.derive(built, changed))


def test_check_fails_on_a_tag_on_create_action_that_is_no_tag_candidate_and_no_exception(built):
    changed = inputs()
    changed["tagOnCreate"]["operations"]["sqs:CreateQueue"]["tagging"].append("sqs:LabelQueue")
    assert any("iam-tag-on-create.json gives sqs ['sqs:LabelQueue']" in problem for problem in g.derive(built, changed))
    _, problems = g.build(DOCUMENTS, "test", changed)
    assert any("iam-tag-on-create.json gives sqs ['sqs:LabelQueue']" in problem for problem in problems)


def test_check_fails_when_the_vendored_source_s_example_no_longer_holds(built):
    edited = copy.deepcopy(built)
    edited["namespaces"]["ec2"]["instance"]["untag"] = ["ec2:RemoveTags"]
    assert any("does not give ec2:DeleteTags to untag" in problem for problem in g.derive(edited, inputs()))
    # Each example of an operation has to hold, the FailureInfo page's of an alarm too.
    edited = copy.deepcopy(built)
    edited["namespaces"]["cloudwatch"]["alarm"]["tag"] = ["cloudwatch:LabelResource"]
    assert any("cloudwatch alarm does not give cloudwatch:TagResource to tag, which an example of TagResources"
               in problem for problem in g.derive(edited, inputs()))


def test_the_tagging_api_s_own_namespace_has_no_entry(built):
    # The namespace is the one of the actions its pages name as their operations' own.
    changed = inputs()
    for operation in changed["permissions"]["operations"]:
        operation["action"] = operation["action"].replace("tag:", "sqs:")
    document, _ = g.build(DOCUMENTS, "test", changed)
    assert "sqs" not in document["namespaces"]
    assert any("sqs is the tagging API's own namespace, which owns no taggable resource" in problem
               for problem in g.derive(built, changed))


def test_validate_refuses_what_the_loader_cannot_use(built):
    edited = copy.deepcopy(built)
    edited["namespaces"]["logs"]["log-group"]["unmeasured"] = True
    assert any("logs log-group is no entry of" in problem for problem in g.validate(edited))
    edited = copy.deepcopy(built)
    edited["namespaces"]["sqs"]["queue"]["requestKeys"]["sqs:TagQueue"] = ["sqs:QueueName"]
    assert any("request keys other than" in problem for problem in g.validate(edited))
    edited = copy.deepcopy(built)
    edited["namespaces"]["sqs"]["queue"]["on"] = "queue"
    assert any("checked on neither" in problem for problem in g.validate(edited))
    edited = copy.deepcopy(built)
    edited["namespaces"]["sqs"]["queue"] = {"tag": [], "untag": []}
    assert any("gives neither side an action" in problem for problem in g.validate(edited))
    edited = copy.deepcopy(built)
    edited["namespaces"]["sqs"]["queue"]["alsoOn"] = "arn"
    assert any("checks its also on something other than arn, or has no also" in problem
               for problem in g.validate(edited))
    edited = copy.deepcopy(built)
    edited["namespaces"]["apigateway"]["*"]["alsoOn"] = "tags"
    assert any("checks its also on something other than arn, or has no also" in problem
               for problem in g.validate(edited))
    edited = copy.deepcopy(built)
    edited["notTaggable"]["scheduler"]["schedule"] = {}
    assert any("notTaggable scheduler schedule gives neither" in problem for problem in g.validate(edited))


def test_verify_reports_a_hand_edited_entry_and_a_type_aws_has_added_since(built):
    edited = copy.deepcopy(built)
    edited["namespaces"]["sqs"]["queue"]["tag"] = ["sqs:SendMessage"]
    edited["namespaces"]["glue"].pop("job")
    untrue, added = g.verify_against(edited, built)
    assert len(untrue) == 1 and untrue[0].startswith("AWS gives sqs queue")
    assert added == ["glue job"]
    edited = copy.deepcopy(built)
    edited["tagOnCreateExceptions"].pop("s3:PutObjectTagging")
    assert any(claim.startswith("AWS gives tagOnCreateExceptions") for claim in g.verify_against(edited, built)[0])


def test_the_vendored_file_is_well_formed_and_matches_its_vendored_inputs():
    vendored = json.loads(g.OUTPUT.read_text(encoding="utf-8"))
    assert g.validate(vendored) == []
    assert g.derive(vendored) == []
    namespaces = vendored["namespaces"]
    assert namespaces["sqs"]["queue"]["tag"] == ["sqs:TagQueue"]
    assert namespaces["ec2"]["instance"]["tag"] == ["ec2:CreateTags"]
    assert namespaces["route53"]["hostedzone"]["untag"] == ["route53:ChangeTagsForResource"]
    assert namespaces["s3"]["bucket"]["also"] == {"tag": ["s3:GetBucketTagging"], "untag": ["s3:GetBucketTagging"]}
    assert namespaces["kinesisvideo"]["stream"]["tag"] == ["kinesisvideo:TagStream"]
    assert namespaces["kinesisvideo"]["stream"]["untag"] == ["kinesisvideo:UntagStream"]
    assert set(vendored["notTaggable"]["s3"]) == {"object", "accesspointobject"}
    assert not any("unmeasured" in entry or "sources" in entry for kinds in namespaces.values()
                   for entry in kinds.values())


def test_the_vendored_descriptions_read_as_the_names_do_so_only_the_records_change_a_side():
    """Every described action's description gives the side its name does, so the sides read from the descriptions are
    those the name rule gave; the only candidates a record removes are Kinesis Video Streams' on its stream, and the
    only one it adds is S3's PutBucketTagging to untag a bucket."""
    inputs_ = g.load_inputs()
    exceptions = g.exceptions_of(inputs_["exceptions"])
    sides, problems = g.described_sides(inputs_["descriptions"], g.not_read(exceptions))
    assert problems == []
    assert all(g.side_of(action.split(":", 1)[1]) == read for action, read in sides.items())
    assert [(r["namespace"], r["type"], r["side"], r["action"]) for r in exceptions["notCandidate"]] == [
        ("kinesisvideo", "stream", "tag", "kinesisvideo:TagResource"),
        ("kinesisvideo", "stream", "untag", "kinesisvideo:UntagResource")]
    assert [(r["namespace"], r["type"], r["side"], r["action"]) for r in exceptions["candidate"]] == [
        ("s3", "bucket", "untag", "s3:PutBucketTagging")]
    assert g.not_read(exceptions) == {
        "sts:TagSession", "sts:TagGetWebIdentityToken", "batch:SetCapacityTags",
        "elasticbeanstalk:UpdateTagsForResource", "s3:ReplicateTags", "lakeformation:AddLFTagsToResource",
        "lakeformation:RemoveLFTagsFromResource", "bcm-pricing-calculator:ListTagsForResource",
        "s3-object-lambda:PutObjectTagging", "s3-object-lambda:PutObjectVersionTagging",
        "s3-object-lambda:DeleteObjectTagging", "s3-object-lambda:DeleteObjectVersionTagging"}
    # Those four tag an object read through an Object Lambda access point, never the access point they are listed for.
    assert "s3-object-lambda" not in json.loads(g.OUTPUT.read_text(encoding="utf-8"))["namespaces"]
