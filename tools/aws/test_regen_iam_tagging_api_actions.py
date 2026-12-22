#!/usr/bin/env python3
"""Tests for regen_iam_tagging_api_actions.py, on Service Reference documents in AWS's shape."""
from __future__ import annotations

import copy
import json

import pytest

import regen_iam_tagging_api_actions as g

REQUEST_TAG = "aws:RequestTag/${TagKey}"
TAG_KEYS = "aws:TagKeys"
TAGS_FORMAT = "arn:${Partition}:apigateway:${Region}::/tags/${UrlEncodedResourceARN}"


def action(name: str, *resources: str, keys: tuple[str, ...] = (), tagging: bool = True) -> dict:
    found = {"Name": name, "Annotations": {"Properties": {"IsTaggingOnly": tagging}},
             "Resources": [{"Name": resource} for resource in resources]}
    if keys:
        found["ActionConditionKeys"] = list(keys)
    return found


def document(name: str, actions: list[dict], resources: dict[str, list[str]] | None = None) -> dict:
    return {"Name": name, "Actions": actions,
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
                    action("PutObjectTagging", "object", "accesspointobject"),
                    action("DeleteObjectTagging", "object", "accesspointobject"),
                    action("ReplicateTags", "object")]),
    document("logs", [action("TagLogGroup", "log-group"), action("TagResource", "log-group"),
                      action("UntagLogGroup", "log-group"), action("UntagResource", "log-group")]),
    document("memorydb", [action("TagResource", "cluster", "reservednode"), action("UntagResource", "cluster")]),
    document("servicediscovery", [action("TagResource", keys=(REQUEST_TAG, TAG_KEYS)),
                                  action("UntagResource", keys=(TAG_KEYS,))]),
    document("apigateway", [action("PUT", "Tags", keys=(REQUEST_TAG, TAG_KEYS), tagging=False),
                            action("POST", keys=(REQUEST_TAG, TAG_KEYS), tagging=False),
                            action("DELETE", "Tags", keys=(REQUEST_TAG, TAG_KEYS), tagging=False)]),
    document("glue", [action("TagResource", "connection", "job"), action("UntagResource", "connection", "job"),
                      action("GetConnection", "connection", tagging=False)]),
    document("scheduler", [action("TagResource", "schedule-group"), action("UntagResource", "schedule-group")]),
    document("route53", [action("ChangeTagsForResource", "hostedzone")]),
    document("sts", [action("TagSession", "role"), action("TagGetWebIdentityToken")]),
    document("elasticloadbalancing", [action("AddTags", "loadbalancer/app/"), action("RemoveTags", "loadbalancer/app/"),
                                      action("TagResource", "proxy"), action("UntagResource", "proxy")]),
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
    "route53": {"hostedzone": "arn:${Partition}:route53:::hostedzone/${Id}"},
    "sts": {"role": "arn:${Partition}:iam::${Account}:role/${RoleNameWithPath}"},
    "elasticloadbalancing": {
        "loadbalancer/app/": "arn:${Partition}:elasticloadbalancing:${Region}:${Account}:loadbalancer/app/${Name}/${Id}",
        "proxy": "arn:${Partition}:elasticloadbalancing:${Region}:${Account}:proxy/${Name}"},
}

ROUTES = {"models": {
    "apigateway": {"operations": [["TagResource", {"method": "PUT", "requestUri": "/tags/{resource_arn+}"}],
                                  ["UntagResource", {"method": "DELETE", "requestUri": "/tags/{resource_arn+}"}]]},
    "apigatewayv2": {"operations": [["TagResource", {"method": "POST", "requestUri": "/v2/tags/{resource-arn}"}],
                                    ["UntagResource", {"method": "DELETE", "requestUri": "/v2/tags/{resource-arn}"}]]},
}}

PERMISSIONS = {"operations": [
    {"operation": "TagResources", "side": "tag",
     "example": {"namespace": "ec2", "type": "instance", "permissions": ["tag:TagResources", "ec2:CreateTags"]},
     "also": [{"namespace": "s3", "type": "bucket", "action": "s3:GetBucketTagging",
               "sentence": "For example, to tag an Amazon S3 bucket, you must also have the s3:GetBucketTagging "
                           "permission."}]},
    {"operation": "UntagResources", "side": "untag",
     "example": {"namespace": "ec2", "type": "instance", "permissions": ["tag:UntagResources", "ec2:DeleteTags"]},
     "also": [{"namespace": "glue", "type": "connection", "action": "glue:GetConnection",
               "sentence": "For example, to untag AWS Glue Connection, you must also have the glue:GetConnection "
                           "permission."}]},
]}

TAG_ON_CREATE = {"operations": {"sqs:CreateQueue": {"tagging": ["sqs:TagQueue"]},
                                "s3:PutObject": {"tagging": ["s3:PutObjectTagging"]},
                                "sts:AssumeRole": {"tagging": ["sts:TagSession"]},
                                "autoscaling:CreateAutoScalingGroup": {"tagging": ["autoscaling:CreateOrUpdateTags"]}}}

INPUTS = {"arnFormats": ARN_FORMATS, "permissions": PERMISSIONS, "routes": ROUTES, "tagOnCreate": TAG_ON_CREATE}


@pytest.fixture
def built() -> dict:
    document, problems = g.build(DOCUMENTS, "test", copy.deepcopy(INPUTS))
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


def test_session_token_and_capacity_tags_are_read_as_neither_side():
    assert {"sts:TagSession", "sts:TagGetWebIdentityToken", "batch:SetCapacityTags"} <= set(g.NOT_READ)
    by_type, _, unread = g.candidates("sts", document("sts", [action("TagSession", "role"),
                                                              action("TagGetWebIdentityToken")]))
    assert by_type == {} and unread == []
    by_type, _, unread = g.candidates("batch", document("batch", [action("SetCapacityTags", "compute-environment"),
                                                                  action("TagResource", "compute-environment")]))
    assert by_type == {"compute-environment": {"tag": ["batch:TagResource"], "untag": []}} and unread == []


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


def test_a_type_with_several_candidates_is_any_of_them_where_the_review_decided_it_and_marked_unmeasured(built):
    log_group = built["namespaces"]["logs"]["log-group"]
    assert log_group["tag"] == ["logs:TagLogGroup", "logs:TagResource"]
    assert log_group["unmeasured"] is True


def test_a_type_with_several_candidates_nothing_decides_stops_the_sync():
    documents = DOCUMENTS + [document("kinesisanalytics", [action("TagResource", "application"),
                                                           action("AddTagsToApplication", "application")])]
    formats = {**ARN_FORMATS, "kinesisanalytics": {
        "application": "arn:${Partition}:kinesisanalytics:${Region}:${Account}:application/${ApplicationName}"}}
    _, problems = g.build_namespaces(documents, formats, PERMISSIONS, ROUTES)
    assert any("kinesisanalytics application has several candidates" in problem for problem in problems)


def test_a_one_sided_type_is_unmapped_on_its_missing_side(built):
    assert built["namespaces"]["memorydb"]["reservednode"]["untag"] == []
    assert built["namespaces"]["memorydb"]["cluster"]["untag"] == ["memorydb:UntagResource"]


def test_a_namespace_whose_tagging_actions_name_no_type_is_checked_on_any_resource(built):
    assert built["namespaces"]["servicediscovery"] == {"*": {
        "tag": ["servicediscovery:TagResource"], "untag": ["servicediscovery:UntagResource"], "on": "*",
        "requestKeys": {"servicediscovery:TagResource": [REQUEST_TAG, TAG_KEYS],
                        "servicediscovery:UntagResource": [TAG_KEYS]}}}


def test_api_gateway_is_checked_by_each_client_s_method_on_its_tags_resource(built):
    entry = built["namespaces"]["apigateway"]["*"]
    assert entry["tag"] == ["apigateway:PUT"] and entry["untag"] == ["apigateway:DELETE"]
    assert entry["byPath"] == {"/apis/": {"tag": ["apigateway:POST"]}}
    assert entry["on"] == TAGS_FORMAT and entry["unmeasured"] is True
    assert entry["requestKeys"]["apigateway:POST"] == [REQUEST_TAG, TAG_KEYS]


def test_api_gateway_also_needs_patch_on_the_resource_itself_to_tag_or_untag_it(built):
    # "To update the tags for a resource, the user must have PATCH permissions for that resource."
    entry = built["namespaces"]["apigateway"]["*"]
    assert entry["also"] == {"tag": ["apigateway:PATCH"], "untag": ["apigateway:PATCH"]}
    assert entry["alsoOn"] == "arn"
    assert {"url": g.APIGATEWAY_TAGGING_POLICY,
            "sentence": "To update the tags for a resource, the user must have PATCH permissions for that resource."} \
        in entry["sources"]


def test_the_check_derives_api_gateway_s_also_from_its_override(built):
    edited = copy.deepcopy(built)
    edited["namespaces"]["apigateway"]["*"].pop("alsoOn")
    assert "apigateway is not what BY_METHOD and rest-routes.json give" in g.derive(edited, INPUTS)


def test_the_s3_bucket_is_any_of_its_native_actions_and_also_needs_reading_its_tags(built):
    bucket = built["namespaces"]["s3"]["bucket"]
    assert bucket["tag"] == ["s3:PutBucketTagging", "s3:TagResource"]
    assert bucket["untag"] == ["s3:PutBucketTagging", "s3:UntagResource"]
    assert bucket["also"] == {"tag": ["s3:GetBucketTagging"], "untag": ["s3:GetBucketTagging"]}
    assert {source["url"] for source in bucket["sources"]} >= {g.S3_API + "API_PutBucketTagging.html",
                                                               g.TAGGING_API + "API_TagResources.html"}


def test_a_glue_connection_also_needs_reading_it_to_untag(built):
    assert built["namespaces"]["glue"]["connection"]["also"] == {"untag": ["glue:GetConnection"]}
    assert "also" not in built["namespaces"]["glue"]["job"]


def test_types_the_tagging_api_does_not_tag_have_no_entry(built):
    assert set(built["notTaggable"]["s3"]) == {"object", "accesspointobject"}
    assert set(built["notTaggable"]["scheduler"]) == {"schedule"}
    assert "object" not in built["namespaces"]["s3"] and "schedule" not in built["namespaces"]["scheduler"]


def test_a_tagging_only_action_named_as_neither_side_stops_the_sync_unless_not_read():
    documents = [document("sqs", [action("TagQueue", "queue"), action("RelabelQueue", "queue")])]
    _, problems = g.build_namespaces(documents, {"sqs": ARN_FORMATS["sqs"]}, PERMISSIONS, ROUTES)
    assert any("sqs:RelabelQueue only tags" in problem for problem in problems)


def test_an_override_naming_an_action_the_reference_does_not_mark_as_tagging_stops_the_sync():
    documents = [d for d in DOCUMENTS if d["Name"] != "s3"] + [
        document("s3", [action("TagResource", "bucket"), action("UntagResource", "bucket"),
                        action("PutBucketTagging", "bucket", tagging=False)])]
    _, problems = g.build_namespaces(documents, ARN_FORMATS, PERMISSIONS, ROUTES)
    assert any("OVERRIDES gives s3 bucket ['s3:PutBucketTagging']" in problem for problem in problems)


def test_the_built_file_passes_its_offline_check(built):
    assert g.validate(built) == []
    assert g.derive(built, copy.deepcopy(INPUTS)) == []


def test_render_gives_the_document_back(built):
    assert json.loads(g.render(built)) == built


def test_check_fails_on_a_hand_edited_override(built):
    edited = copy.deepcopy(built)
    edited["namespaces"]["s3"]["bucket"]["also"]["tag"] = []
    assert g.validate(edited)
    edited["namespaces"]["s3"]["bucket"]["also"].pop("tag")
    assert any("s3 bucket does not also need ['s3:GetBucketTagging'] on tag" in problem
               for problem in g.derive(edited, copy.deepcopy(INPUTS)))
    edited = copy.deepcopy(built)
    edited["namespaces"]["apigateway"]["*"]["byPath"]["/apis/"]["tag"] = ["apigateway:PUT"]
    assert "apigateway is not what BY_METHOD and rest-routes.json give" in g.derive(edited, copy.deepcopy(INPUTS))
    edited = copy.deepcopy(built)
    edited["namespaces"]["s3"]["bucket"]["untag"] = ["s3:UntagResource"]
    assert "s3 bucket untag is not what OVERRIDES gives" in g.derive(edited, copy.deepcopy(INPUTS))
    edited = copy.deepcopy(built)
    edited["notTaggable"]["s3"].pop("object")
    assert "notTaggable is not what NOT_TAGGABLE gives" in g.derive(edited, copy.deepcopy(INPUTS))


def test_check_fails_on_a_type_the_request_resources_table_dropped(built):
    inputs = copy.deepcopy(INPUTS)
    inputs["arnFormats"]["logs"].pop("log-group")
    assert any(problem.startswith("logs log-group is no type the request resources table gives")
               for problem in g.derive(built, inputs))


def test_check_fails_on_a_tag_on_create_action_that_is_no_tag_candidate_and_no_exception(built):
    inputs = copy.deepcopy(INPUTS)
    inputs["tagOnCreate"]["operations"]["sqs:CreateQueue"]["tagging"].append("sqs:LabelQueue")
    assert any("iam-tag-on-create.json gives sqs ['sqs:LabelQueue']" in problem for problem in g.derive(built, inputs))


def test_check_fails_when_the_vendored_source_s_example_no_longer_holds(built):
    edited = copy.deepcopy(built)
    edited["namespaces"]["ec2"]["instance"]["untag"] = ["ec2:RemoveTags"]
    assert any("does not give ec2:DeleteTags to untag" in problem
               for problem in g.derive(edited, copy.deepcopy(INPUTS)))


def test_the_tagging_api_s_own_namespace_is_no_owning_service(built):
    """An ARN in the tagging API's own namespace names no service the API tags, so the file gives it no entry, and a
    file that does is refused: Floci would otherwise write it on the `tag:` permission alone."""
    assert g.TAGGING_API_NAMESPACE not in built["namespaces"]
    edited = copy.deepcopy(built)
    edited["namespaces"]["tag"] = {"*": {"tag": ["tag:TagResources"], "untag": ["tag:UntagResources"], "on": "*"}}
    assert any("tagging API's own namespace" in problem for problem in g.validate(edited))


def test_validate_refuses_what_the_loader_cannot_use(built):
    edited = copy.deepcopy(built)
    edited["namespaces"]["logs"]["log-group"].pop("unmeasured")
    assert "logs log-group has several candidates on a side but is not marked unmeasured" in g.validate(edited)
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


def test_verify_reports_a_hand_edited_entry_and_a_type_aws_has_added_since(built):
    edited = copy.deepcopy(built)
    edited["namespaces"]["sqs"]["queue"]["tag"] = ["sqs:SendMessage"]
    edited["namespaces"]["glue"].pop("job")
    untrue, added = g.verify_against(edited, built)
    assert len(untrue) == 1 and untrue[0].startswith("AWS gives sqs queue")
    assert added == ["glue job"]


def test_the_vendored_file_is_well_formed_and_matches_its_vendored_inputs():
    vendored = json.loads(g.OUTPUT.read_text(encoding="utf-8"))
    assert g.validate(vendored) == []
    assert g.derive(vendored) == []
    namespaces = vendored["namespaces"]
    assert namespaces["sqs"]["queue"]["tag"] == ["sqs:TagQueue"]
    assert namespaces["ec2"]["instance"]["tag"] == ["ec2:CreateTags"]
    assert namespaces["route53"]["hostedzone"]["untag"] == ["route53:ChangeTagsForResource"]
    assert namespaces["s3"]["bucket"]["also"] == {"tag": ["s3:GetBucketTagging"], "untag": ["s3:GetBucketTagging"]}
    assert set(vendored["notTaggable"]["s3"]) == {"object", "accesspointobject"}


PAGE = "https://docs.aws.amazon.com/AmazonS3/latest/userguide/tagging.html"
PAGE_HTML = ("<p>To tag an Amazon S3 bucket, you must also have the"
             " <a href=\"#p\"><code>s3:GetBucketTagging</code></a> permission."
             " See <a href=\"#t\">Tagging</a>, then <a href=\"#l\">Limits</a>: <a href=\"#n\">none</a>.</p>")


def quoting(*sentences: str) -> dict:
    sources = [{"url": PAGE, "sentence": sentence} for sentence in sentences]
    return {"namespaces": {"s3": {"bucket": {"sources": sources}}}, "notTaggable": {}}


def test_a_link_leaves_no_space_before_the_stop_comma_or_colon_it_ends_at():
    assert g._page_text(PAGE_HTML) == ("To tag an Amazon S3 bucket, you must also have the s3:GetBucketTagging"
                                       " permission. See Tagging, then Limits: none.")


def test_each_quoted_sentence_its_page_still_carries_is_no_problem_and_each_page_is_read_once():
    fetched = []

    def fetch(url: str) -> str:
        fetched.append(url)
        return PAGE_HTML

    document = quoting("To tag an Amazon S3 bucket, you must also have the s3:GetBucketTagging permission.",
                       "See Tagging, then Limits: none.")
    assert g.source_problems(document, fetch=fetch) == []
    assert fetched == [PAGE]


def test_a_quoted_sentence_its_page_no_longer_carries_is_reported():
    dropped = "To tag an Amazon S3 bucket, you must also have the s3:PutBucketTagging permission."
    assert g.source_problems(quoting(dropped), fetch=lambda url: PAGE_HTML) == [f"{PAGE} no longer says '{dropped}'"]
