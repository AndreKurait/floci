#!/usr/bin/env python3
"""Tests for fetch_service_authorization_tagging.py, on pages in the Service Authorization Reference's markdown
layouts and Service Reference documents in AWS's shape."""
from __future__ import annotations

import json

import pytest

import fetch_service_authorization_tagging as f
import vendored_sources

CONTENTS = """# Actions, resources, and condition keys for AWS services

+ [Amazon Kinesis Video Streams (kinesisvideo)](list_kinesis-video-streams.md)
+ [AWS Lake Formation (lakeformation)](list_lakeformation.md)
+ [AWS Elastic Load Balancing (elasticloadbalancing)](list_elb.md)
+ [AWS Elastic Load Balancing V2 (elasticloadbalancing)](list_elb-v2.md)
+ [Amazon SQS (sqs)](list_sqs.md)
"""


def intro(service: str, prefix: str) -> str:
    return (f"# Actions, resources, and condition keys for {service}\n\n{service} (service prefix: `{prefix}`) "
            f"provides the following service-specific operations, resources, actions, and condition keys for use in "
            f"IAM permission policies.\n\n## API operations defined by {service}\n\n- **   TagResource  **\n"
            f"  - **IAM action:**  [{prefix}:TagResource](#x) \n\n")


def item(name: str, description: str, inline: bool = False) -> str:
    resources = " / **Resource types (\\*required):** [stream](#s) / **Condition keys:**  / **Access level:** Tagging"
    return (f"- **   [{name}](https://docs.aws.amazon.com/x/API_{name}.html)  **\n"
            f"  - **Description:** {description}{resources if inline else ''}\n"
            f"  - **Resource types (\\*required):** [stream\\*](#list-resource-stream)\n"
            f"  - **Condition keys:** [aws:TagKeys](#k)\n  - **Access level:** Tagging, Write\n\n")


def listed(service: str, prefix: str, *items: str, scenarios: bool = False) -> str:
    scenario = ("  - **Description:** **SCENARIO: **Video-Stream / **Resource types (\\*required):** [stream\\*](#s) "
                "/ **Condition keys:**  / **Access level:** \n\n") if scenarios else ""
    return (intro(service, prefix) + f"## Actions defined by {service}\n<a name=\"actions\"></a>\n\nYou can specify "
            f"the following actions in the `Action` element of an IAM policy statement.\n\n\n\n" + "".join(items)
            + scenario + f"## Resource types defined by {service}\n\n| Resource types | ARN | Condition keys |\n")


def row(name: str, description: str) -> str:
    return f"|   [{name}](https://docs.aws.amazon.com/x/API_{name}.html)  | {description} |  |   | Tagging, Write | \n"


def tabled(service: str, prefix: str, *rows: str) -> str:
    return (intro(service, prefix) + f"## Actions defined by {service}\n\nYou can specify the following actions.\n\n"
            "| Actions | Description | Resource types (\\*required) | Condition keys | Access level | \n"
            "| --- | --- | --- | --- | --- | \n" + "".join(rows) + f"\n## Resource types defined by {service}\n")


PAGES = {
    "list_kinesis-video-streams": listed(
        "Amazon Kinesis Video Streams", "kinesisvideo",
        item("TagStream", "Grants permission to attach set of tags to your Kinesis video streams", inline=True),
        item("UntagStream", "Grants permission to remove one or more tags from your Kinesis video streams"),
        item("UpdateStream", "Grants permission to update a stream"), scenarios=True),
    "list_lakeformation": tabled(
        "AWS Lake Formation", "lakeformation",
        row("AddLFTagsToResource", "Grants permission to attach Lake Formation tags to catalog resources"),
        row("CancelTransaction", "Grants permission to cancel the given transaction")),
    "list_elb": listed("AWS Elastic Load Balancing", "elasticloadbalancing",
                       item("AddTags", "Grants permission to add the specified tags to the specified load balancer")),
    "list_elb-v2": listed("AWS Elastic Load Balancing V2", "elasticloadbalancing",
                          item("AddTags", "Grants permission to add the specified tags to the specified load balancer"),
                          item("TagResource", "Grants permission to tag a resource")),
}


def reference(*tagging: str, other: str = "UpdateStream") -> str:
    return json.dumps({"Actions": [{"Name": name, "Annotations": {"Properties": {"IsTaggingOnly": True}}}
                                   for name in tagging]
                       + [{"Name": other, "Annotations": {"Properties": {"IsTaggingOnly": False}}}]})


REFERENCES = {"kinesisvideo": reference("TagStream", "UntagStream"), "lakeformation": reference("AddLFTagsToResource"),
              "elasticloadbalancing": reference("AddTags", "TagResource"), "sqs": reference()}


@pytest.fixture(autouse=True)
def namespaces(monkeypatch, tmp_path):
    table = tmp_path / "iam-request-resources.json"
    table.write_text(json.dumps({"arnFormats": {namespace: {} for namespace in REFERENCES}}))
    monkeypatch.setattr(f, "REQUEST_RESOURCES", table)
    # The sources naming what a type also needs name nothing of these namespaces.
    permissions, exceptions = tmp_path / "tagging-api-permissions.json", tmp_path / "tagging-api-exceptions.json"
    permissions.write_text(json.dumps({"operations": []}))
    exceptions.write_text(json.dumps({"exceptions": []}))
    monkeypatch.setattr(f, "PERMISSIONS", permissions)
    monkeypatch.setattr(f, "EXCEPTIONS", exceptions)


def served(pages: dict[str, str] | None = None, references: dict[str, str] | None = None, contents: str = CONTENTS):
    pages, references = pages or PAGES, references or REFERENCES
    urls = {f.CONTENTS: contents, **{f.PAGE.format(page=name): page for name, page in pages.items()},
            **{f.SERVICE.format(namespace=namespace): document for namespace, document in references.items()}}
    return urls.__getitem__


def test_each_tagging_only_action_s_description_is_copied_from_every_page_of_its_namespace_that_lists_it():
    built = f.build(served())
    assert built["actions"] == [
        {"action": "elasticloadbalancing:AddTags", "page": "list_elb",
         "description": "Grants permission to add the specified tags to the specified load balancer"},
        {"action": "elasticloadbalancing:AddTags", "page": "list_elb-v2",
         "description": "Grants permission to add the specified tags to the specified load balancer"},
        {"action": "elasticloadbalancing:TagResource", "page": "list_elb-v2",
         "description": "Grants permission to tag a resource"},
        # The description sharing its line with the first resource type is copied without it.
        {"action": "kinesisvideo:TagStream", "page": "list_kinesis-video-streams",
         "description": "Grants permission to attach set of tags to your Kinesis video streams"},
        {"action": "kinesisvideo:UntagStream", "page": "list_kinesis-video-streams",
         "description": "Grants permission to remove one or more tags from your Kinesis video streams"},
        {"action": "lakeformation:AddLFTagsToResource", "page": "list_lakeformation",
         "description": "Grants permission to attach Lake Formation tags to catalog resources"}]


def test_a_namespace_with_no_tagging_only_action_has_no_page_read():
    fetched = []
    fetch = served()

    def counting(url: str) -> str:
        fetched.append(url)
        return fetch(url)

    f.read_all(counting)
    assert f.PAGE.format(page="list_sqs") not in fetched
    assert f.SERVICE.format(namespace="sqs") in fetched


def test_each_page_is_recorded_with_its_layout_and_the_irregular_ones_are_named():
    built = f.build(served())
    assert built["pages"] == [
        {"namespace": "elasticloadbalancing", "page": "list_elb", "layout": "list"},
        {"namespace": "elasticloadbalancing", "page": "list_elb-v2", "layout": "list"},
        {"namespace": "kinesisvideo", "page": "list_kinesis-video-streams", "layout": "list, inline, scenarios"},
        {"namespace": "lakeformation", "page": "list_lakeformation", "layout": "table"}]
    assert f.irregular(built) == [
        "list_elb (named otherwise for elasticloadbalancing, one of 2 pages of elasticloadbalancing)",
        "list_elb-v2 (named otherwise for elasticloadbalancing, one of 2 pages of elasticloadbalancing)",
        "list_kinesis-video-streams (named otherwise for kinesisvideo, list, inline, scenarios layout)",
        "list_lakeformation (table layout)"]


@pytest.mark.parametrize("changed, refusal", [
    (lambda page: page.replace("(service prefix: `kinesisvideo`)", "(service prefix: `kinesis`)"),
     "does not say it is the page of the service prefix kinesisvideo"),
    (lambda page: page.replace("## Actions defined by", "## Actions of"), "no one section of the actions it defines"),
    (lambda page: page.replace("  - **Description:** Grants permission to remove", "  - **Summary:** Grants "
                                                                                  "permission to remove"),
     "gives UntagStream no description on the line after it"),
    (lambda page: page.replace("  - **Condition keys:** [aws:TagKeys](#k)", "  - **Keys:** [aws:TagKeys](#k)"),
     "in a layout this script does not read"),
    (lambda page: page.replace("- **   [UntagStream]", "- [UntagStream]"), "in a layout this script does not read"),
])
def test_a_page_laid_out_otherwise_is_refused(changed, refusal):
    pages = {**PAGES, "list_kinesis-video-streams": changed(PAGES["list_kinesis-video-streams"])}
    with pytest.raises(ValueError, match=refusal):
        f.build(served(pages))


def test_a_table_row_laid_out_otherwise_is_refused():
    pages = {**PAGES, "list_lakeformation": PAGES["list_lakeformation"].replace(" | Tagging, Write | \n", "\n", 1)}
    with pytest.raises(ValueError, match="in a layout this script does not read"):
        f.build(served(pages))


def test_a_tagging_only_action_no_page_describes_is_refused():
    references = {**REFERENCES, "kinesisvideo": reference("TagStream", "UntagStream", "UntagResource")}
    with pytest.raises(ValueError, match="no page of kinesisvideo .* describes kinesisvideo:UntagResource"):
        f.build(served(references=references))


def test_a_namespace_the_contents_give_no_page_is_refused():
    contents = CONTENTS.replace("+ [AWS Lake Formation (lakeformation)](list_lakeformation.md)\n", "")
    with pytest.raises(ValueError, match="lists no page for lakeformation"):
        f.build(served(contents=contents))


def test_the_vendored_file_is_stale_once_a_description_changes():
    vendored = json.loads(json.dumps(f.build(served())))
    assert not vendored_sources.stale(vendored, f.build(served()), f.FIELDS)
    pages = {**PAGES, "list_elb": PAGES["list_elb"].replace("the specified load balancer", "a load balancer")}
    assert vendored_sources.stale(vendored, f.build(served(pages)), f.FIELDS)


def test_fetch_and_verify_name_the_irregular_pages(monkeypatch, tmp_path, capsys):
    output = tmp_path / "tools/aws/sources/service-authorization-tagging-actions.json"
    output.parent.mkdir(parents=True)
    monkeypatch.setattr(f, "OUTPUT", output)
    monkeypatch.setattr(vendored_sources, "REPO_ROOT", tmp_path)
    assert f.main([], fetch=served()) == 0
    assert "irregular pages: list_elb (named otherwise" in capsys.readouterr().out
    assert f.main(["--verify"], fetch=served()) == 0
    out = capsys.readouterr().out
    assert "matches the Service Authorization Reference" in out and "list_lakeformation (table layout)" in out
    pages = {**PAGES, "list_elb": PAGES["list_elb"].replace("the specified load balancer", "a load balancer")}
    assert f.main(["--verify"], fetch=served(pages)) == 1
    assert "no longer matches" in capsys.readouterr().err


def test_the_vendored_file_describes_every_action_the_tagging_table_reads():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    actions = {entry["action"] for entry in vendored["actions"]}
    assert {"kinesisvideo:TagStream", "kinesisvideo:UntagResource", "s3:PutBucketTagging", "sqs:TagQueue",
            "route53:ChangeTagsForResource"} <= actions
    assert {"namespace": "lakeformation", "page": "list_lakeformation", "layout": "table"} in vendored["pages"]
    assert all(entry["description"] for entry in vendored["actions"])


REQUEST_TAG, TAG_KEYS = f.REQUEST_TAG_KEYS


def keyed(name: str, *keys: str, tagging: bool = False) -> dict:
    return {"Name": name, "Annotations": {"Properties": {"IsTaggingOnly": tagging}}, "ActionConditionKeys": list(keys)}


KEYED = {
    "s3": {"Actions": [keyed("TagResource", REQUEST_TAG, TAG_KEYS, "s3:Other", tagging=True),
                       keyed("UntagResource", TAG_KEYS, tagging=True), keyed("GetBucketTagging"),
                       keyed("CreateBucket", REQUEST_TAG, TAG_KEYS)],
           "Resources": [{"Name": "bucket", "ConditionKeys": ["aws:ResourceTag/${TagKey}"]},
                         {"Name": "accessgrant", "ConditionKeys": [TAG_KEYS, REQUEST_TAG]}]},
    "apigateway": {"Actions": [keyed("PUT", REQUEST_TAG, TAG_KEYS), keyed("GET")]},
    "kinesis": {"Actions": [{**keyed("UntagResource", REQUEST_TAG, tagging=True), "Resources": [
        {"Name": "stream", "ConditionKeys": [TAG_KEYS, REQUEST_TAG, "aws:ResourceTag/${TagKey}"]},
        {"Name": "queue", "ConditionKeys": [REQUEST_TAG]}, {"Name": "channel"},
        {"Name": "consumer", "ConditionKeys": [TAG_KEYS]}]}],
        "Resources": [{"Name": "consumer", "ConditionKeys": [TAG_KEYS]}]},
}


def test_the_request_keys_of_each_action_the_tagging_table_may_name_and_of_each_type_listing_any_are_copied():
    found = f.request_keys(KEYED, {"s3:GetBucketTagging"}, {"apigateway"})
    # Tagging-only actions, an action a type also needs (with none), and every action of a namespace authorized by
    # method; not another action listing request-tag keys (CreateBucket).
    assert found["actions"] == {"apigateway:GET": [], "apigateway:PUT": [REQUEST_TAG, TAG_KEYS],
                                "kinesis:UntagResource": [REQUEST_TAG], "s3:GetBucketTagging": [],
                                "s3:TagResource": [REQUEST_TAG, TAG_KEYS],
                                "s3:UntagResource": [TAG_KEYS]}
    # Only the types listing a request-tag key, each with those, in the table's order.
    assert found["types"] == {"kinesis": {"consumer": [TAG_KEYS]}, "s3": {"accessgrant": [REQUEST_TAG, TAG_KEYS]}}
    # Only the rows of an action that list one which neither the action nor the type does.
    assert found["rows"] == {"kinesis:UntagResource": {"stream": [TAG_KEYS]}}


@pytest.mark.parametrize("also, refusal", [
    ({"s3:GetBucketPolicy"}, "lists no s3:GetBucketPolicy"),
    ({"glue:GetConnection"}, "namespaces this file does not read"),
])
def test_an_action_a_type_also_needs_that_the_reference_does_not_give_is_refused(also, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.request_keys(KEYED, also, set())


def test_the_vendored_file_holds_the_request_keys_of_every_action_the_tagging_table_names():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))["requestKeys"]
    table = json.loads((f.REPO_ROOT / "src/main/resources/aws/iam-tagging-api-actions.json").read_text("utf-8"))
    named = {action for entries in table["namespaces"].values() for entry in entries.values()
             for action in [*entry["tag"], *entry["untag"], *(a for side in (entry.get("also") or {}).values()
                                                              for a in side)]}
    assert named <= set(vendored["actions"])
    assert vendored["actions"]["kinesisvideo:UntagStream"] == [TAG_KEYS]
