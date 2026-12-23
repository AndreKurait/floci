#!/usr/bin/env python3
"""Tests for fetch_tagging_api_exceptions.py, on pages in the markdown of AWS's API references, guides and Service
Authorization Reference."""
from __future__ import annotations

import json

import pytest

import fetch_tagging_api_exceptions as f
import vendored_sources

KVS_URL = f.KVS_API.format("API_TagResource")
KVS = ("# TagResource\n\nAdds one or more tags to a signaling channel **only**. **Note :** To tag streams, use the "
       "TagStream API instead. A *tag* is a key-value pair (the value is optional) that you can define and assign to "
       "AWS resources.\n\n## Request Syntax\n")
DELETE_URL = f.S3_API.format("API_DeleteBucketTagging")
DELETE = ("# DeleteBucketTagging\n\n**Note**  \nThis operation is not supported for directory buckets.\n\nDeletes tags "
          "from the general purpose bucket if attribute based access control (ABAC) is not enabled for the bucket. "
          "When you [enable ABAC](https://docs.aws.amazon.com/x.html), you can no longer use this operation.\n\nTo use "
          "this operation, you must have permission to perform the `s3:PutBucketTagging` action. By default, the "
          "bucket owner has this permission.\n")
GUIDE = ("# Using tags to control access to API Gateway REST API resources\n\nThe following example policy allows a "
         "user to change tags for those resources. To get the tags for a resource, the user must have `GET` "
         "permissions for that resource. To update the tags for a resource, the user must have `PATCH` permissions "
         "for that resource.\n")
STS_URL = f.AUTHORIZATION_PAGE.format(page="list_sts")
STS = ("# Actions, resources, and condition keys for AWS Security Token Service\n\nAWS Security Token Service "
       "(service prefix: `sts`) provides the following service-specific resources.\n\n## Actions defined by AWS "
       "Security Token Service\n\n- **   [TagSession](https://docs.aws.amazon.com/IAM/latest/UserGuide/id.html)  **\n"
       "  - **Description:** Grants permission to add tags to a STS session\n  - **Resource types (\\*required):** "
       "[role](#r)\n  - **Access level:** Tagging\n\n## Resource types defined by AWS Security Token Service\n")
SPECS = (next(spec for spec in f.SPECS if spec["url"] == KVS_URL),
         next(spec for spec in f.SPECS if spec["url"] == DELETE_URL),
         next(spec for spec in f.SPECS if spec["url"] == f.APIGATEWAY_GUIDE),
         next(spec for spec in f.SPECS if spec.get("described") == "sts:TagSession"))
PAGES = {KVS_URL: KVS, DELETE_URL: DELETE, f.APIGATEWAY_GUIDE: GUIDE, STS_URL: STS}


@pytest.fixture
def specs(monkeypatch):
    monkeypatch.setattr(f, "SPECS", SPECS)
    monkeypatch.setattr(f, "SOURCES", tuple(PAGES))


def test_a_page_is_read_as_text_with_its_links_emphasis_and_code_marks_dropped():
    assert f.plain("Adds tags to a channel **only**. A *tag* is a `key`, see [Tags](https://x/y.html).") == (
        "Adds tags to a channel only. A tag is a key, see Tags.")


def test_each_record_copies_its_sentences_and_the_actions_they_name(specs):
    assert f.build(PAGES.__getitem__)["exceptions"] == [
        {"kind": "notCandidate", "namespace": "kinesisvideo", "type": "stream", "side": "tag",
         "action": "kinesisvideo:TagResource", "instead": "kinesisvideo:TagStream", "url": KVS_URL,
         "sentences": ["Adds one or more tags to a signaling channel only. Note : To tag streams, use the TagStream "
                       "API instead."]},
        {"kind": "candidate", "namespace": "s3", "type": "bucket", "side": "untag", "action": "s3:PutBucketTagging",
         "operation": "DeleteBucketTagging", "url": DELETE_URL,
         "sentences": ["Deletes tags from the general purpose bucket if attribute based access control (ABAC) is not "
                       "enabled for the bucket.",
                       "To use this operation, you must have permission to perform the s3:PutBucketTagging action."]},
        {"kind": "also", "namespace": "apigateway", "type": "*", "sides": ["tag", "untag"],
         "action": "apigateway:PATCH", "url": f.APIGATEWAY_GUIDE,
         "sentences": ["To update the tags for a resource, the user must have PATCH permissions for that resource."]},
        {"kind": "notRead", "actions": ["sts:TagSession"], "url": STS_URL,
         "sentences": ["Grants permission to add tags to a STS session"]}]


@pytest.mark.parametrize("url, changed, refusal", [
    (KVS_URL, lambda page: page.replace("To tag streams", "To tag a stream"), "says 0 times, not once"),
    (KVS_URL, lambda page: page + KVS.split("\n\n")[1] + "\n", "says 2 times, not once"),
    (KVS_URL, lambda page: page.replace("# TagResource", "# Tag a resource"), "no longer titled with its operation"),
    (KVS_URL, lambda page: page.replace("use the TagStream API", "use the kinesisvideo:TagStream API"),
     "says 0 times, not once"),
    (DELETE_URL, lambda page: page.replace("`s3:PutBucketTagging` action", "`s3:PutBucketTagging` permission"),
     "says 0 times, not once"),
    (f.APIGATEWAY_GUIDE, lambda page: page.replace("`PATCH` permissions", "`patch` permissions"),
     "says 0 times, not once"),
    (STS_URL, lambda page: page.replace("to a STS session", "to an STS session"), "says 0 times, not once"),
    (STS_URL, lambda page: page.replace("[TagSession]", "[TagSessions]"), "no longer describes sts:TagSession"),
])
def test_a_page_worded_otherwise_is_refused(specs, url, changed, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.build({**PAGES, url: changed(PAGES[url])}.__getitem__)


def test_the_vendored_file_is_stale_once_a_page_names_another_action(specs):
    vendored = json.loads(json.dumps(f.build(PAGES.__getitem__)))
    assert not vendored_sources.stale(vendored, f.build(PAGES.__getitem__), f.FIELDS)
    renamed = {**PAGES, KVS_URL: KVS.replace("TagStream API", "TagVideoStream API")}
    assert vendored_sources.stale(vendored, f.build(renamed.__getitem__), f.FIELDS)


def test_verify_compares_the_vendored_file_with_its_pages(specs, monkeypatch, tmp_path, capsys):
    output = tmp_path / "tools/aws/sources/tagging-api-exceptions.json"
    output.parent.mkdir(parents=True)
    monkeypatch.setattr(f, "OUTPUT", output)
    monkeypatch.setattr(vendored_sources, "REPO_ROOT", tmp_path)
    assert f.main([], fetch=PAGES.__getitem__) == 0
    assert f.main(["--verify"], fetch=PAGES.__getitem__) == 0
    renamed = {**PAGES, KVS_URL: KVS.replace("TagStream API", "TagVideoStream API")}
    assert f.main(["--verify"], fetch=renamed.__getitem__) == 1
    assert "no longer matches AWS's documentation pages" in capsys.readouterr().err


def test_every_spec_is_of_a_known_kind_and_names_what_its_kind_needs():
    for spec in f.SPECS:
        assert spec["kind"] in f.KINDS
        assert spec["patterns"] and spec["url"].endswith(".md")
        if spec["kind"] != "notRead":
            assert spec["namespace"] and spec["type"]
        if spec["kind"] in ("notCandidate", "candidate"):
            assert spec["side"] in ("tag", "untag") and spec.get("own")


def test_the_vendored_file_holds_a_record_of_each_spec():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert vendored["_source"]["pages"] == list(f.SOURCES)
    assert [(record["kind"], record["url"]) for record in vendored["exceptions"]] == [
        (spec["kind"], spec["url"]) for spec in f.SPECS]
    stream = [record for record in vendored["exceptions"] if record["kind"] == "notCandidate"]
    assert [(record["action"], record["instead"]) for record in stream] == [
        ("kinesisvideo:TagResource", "kinesisvideo:TagStream"), ("kinesisvideo:UntagResource",
                                                                 "kinesisvideo:UntagStream")]
