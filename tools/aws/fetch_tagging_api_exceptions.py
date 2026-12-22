#!/usr/bin/env python3
"""Vendor what AWS's pages say about the types and actions the Service Reference alone does not decide for the tagging
API action table into tools/aws/sources/tagging-api-exceptions.json, a source of that table.

The tagging API action generator reads the types each tagging-only action is listed for from the Service Reference,
which does not say whether the action tags or untags them. For the services of these pages, the documentation says it,
and what else the reference leaves open, and this script copies the sentences that do, each as a record of one kind:

- `anyOf`: the actions that each tag (`side`: `tag`) or untag (`untag`) one type ("Adds or updates tags for the
  specified Kinesis data stream."), so a type with several candidates on a side is one a page decides;
- `notCandidate`: an action the reference lists for a type it does not tag, with the one that does, both of `side`
  ("Adds one or more tags to a signaling channel only. Note : To tag streams, use the TagStream API instead.");
- `candidate`: an action that tags or untags a type beside those of that side ("To use this operation, you must have
  permission to perform the s3:PutBucketTagging action.", of DeleteBucketTagging);
- `also`: an action a type needs on top of its candidates ("To update the tags for a resource, the user must have
  PATCH permissions for that resource.");
- `operation`: the operation that tags or untags the resources of a namespace that authorizes its operations by HTTP
  method ("Adds or updates a tag on a given resource.", of API Gateway's TagResource).

Each record is read from its page in markdown, as text with its links, emphasis and code marks dropped: the page's
title where it is the operation's own name, and each sentence matched by its pattern exactly once, whose groups give
the actions it names. A page worded otherwise, or naming an action in another way, is refused, so a reworded page fails
rather than changing what the table gives.

Run from anywhere in the repo:
    python3 tools/aws/fetch_tagging_api_exceptions.py           # rewrite the vendored file
    python3 tools/aws/fetch_tagging_api_exceptions.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url

REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/tagging-api-exceptions.json"
# What --verify compares, the file's date aside.
FIELDS = ("exceptions",)
KINDS = ("anyOf", "notCandidate", "candidate", "also", "operation")

S3_API = "https://docs.aws.amazon.com/AmazonS3/latest/API/{0}.md"
LOGS_API = "https://docs.aws.amazon.com/AmazonCloudWatchLogs/latest/APIReference/{0}.md"
KINESIS_API = "https://docs.aws.amazon.com/kinesis/latest/APIReference/{0}.md"
EFS_API = "https://docs.aws.amazon.com/efs/latest/APIReference/{0}.md"
KVS_API = "https://docs.aws.amazon.com/kinesisvideostreams/latest/APIReference/{0}.md"
APIGATEWAY_API = "https://docs.aws.amazon.com/apigateway/latest/api/{0}.md"
APIGATEWAY_GUIDE = "https://docs.aws.amazon.com/apigateway/latest/developerguide/apigateway-tagging-iam-policy.md"
OPERATION = r"[A-Z][A-Za-z]+"
ACTION = r"[a-z0-9-]+:[A-Za-z]+"
# What Kinesis Data Streams' TagResource and UntagResource each say they tag.
KINESIS_RESOURCE = r"The Kinesis resource can be a data stream, a queue, or an enhanced fan-out consumer\."
# The permission S3's TagResource and UntagResource each say a bucket needs.
S3_CONTROL_PERMISSION = (rf"For general purpose buckets, access points for general purpose buckets, Storage Lens "
                         rf"groups, and S3 Access Grants, you must have the (?P<action>{ACTION}) permission to use "
                         rf"this operation\.")

# Each record: its kind, its page, what it is about, and the pattern of each sentence it copies. `own` reads the page's
# title as an operation of the namespace, and a pattern's groups name the actions the sentence gives.
SPECS: tuple[dict, ...] = (
    {"kind": "anyOf", "url": S3_API.format("API_PutBucketTagging"), "namespace": "s3", "type": "bucket",
     "side": "tag", "own": True,
     "patterns": [r"Sets the tags for a general purpose bucket if attribute based access control \(ABAC\) is not "
                  r"enabled for the bucket\.",
                  r"When you enable ABAC for a general purpose bucket, you can no longer use this operation for that "
                  r"bucket and must use the TagResource or UntagResource operations instead\."]},
    {"kind": "anyOf", "url": S3_API.format("API_control_TagResource"), "namespace": "s3", "type": "bucket",
     "side": "tag",
     "patterns": [r"Creates a new user-defined tag or updates an existing tag\.", S3_CONTROL_PERMISSION]},
    {"kind": "anyOf", "url": S3_API.format("API_control_UntagResource"), "namespace": "s3", "type": "bucket",
     "side": "untag",
     "patterns": [r"This operation removes the specified user-defined tags from an S3 resource\.",
                  S3_CONTROL_PERMISSION]},
    {"kind": "anyOf", "url": LOGS_API.format("API_CreateLogGroup"), "namespace": "logs", "type": "log-group",
     "side": "tag",
     "patterns": [rf"To assign tags when you create a log group, you must have either the (?P<action>{ACTION}) or "
                  rf"(?P<action2>{ACTION}) permission\."]},
    {"kind": "anyOf", "url": LOGS_API.format("API_UntagLogGroup"), "namespace": "logs", "type": "log-group",
     "side": "untag", "own": True,
     "patterns": [r"Removes the specified tags from the specified log group\.",
                  rf"The UntagLogGroup operation is on the path to deprecation\. We recommend that you use "
                  rf"(?P<action>{OPERATION}) instead\."]},
    {"kind": "anyOf", "url": KINESIS_API.format("API_TagResource"), "namespace": "kinesis", "type": "stream",
     "side": "tag", "own": True,
     "patterns": [r"Adds or updates tags for the specified Kinesis resource\.", KINESIS_RESOURCE]},
    {"kind": "anyOf", "url": KINESIS_API.format("API_UntagResource"), "namespace": "kinesis", "type": "stream",
     "side": "untag", "own": True,
     "patterns": [r"Removes tags from the specified Kinesis resource\.", KINESIS_RESOURCE]},
    {"kind": "anyOf", "url": KINESIS_API.format("API_AddTagsToStream"), "namespace": "kinesis", "type": "stream",
     "side": "tag", "own": True, "patterns": [r"Adds or updates tags for the specified Kinesis data stream\."]},
    {"kind": "anyOf", "url": KINESIS_API.format("API_RemoveTagsFromStream"), "namespace": "kinesis", "type": "stream",
     "side": "untag", "own": True, "patterns": [r"Removes tags from the specified Kinesis data stream\."]},
    {"kind": "anyOf", "url": EFS_API.format("API_CreateTags"), "namespace": "elasticfilesystem", "type": "file-system",
     "side": "tag", "own": True,
     "patterns": [rf"DEPRECATED - CreateTags is deprecated and not maintained\. To create tags for EFS resources, use "
                  rf"the (?P<action>{OPERATION}) API action\.",
                  r"Creates or overwrites tags associated with a file system\."]},
    {"kind": "anyOf", "url": EFS_API.format("API_DeleteTags"), "namespace": "elasticfilesystem", "type": "file-system",
     "side": "untag", "own": True,
     "patterns": [rf"DEPRECATED - DeleteTags is deprecated and not maintained\. To remove tags from EFS resources, use "
                  rf"the (?P<action>{OPERATION}) API action\.",
                  r"Deletes the specified tags from a file system\."]},
    {"kind": "notCandidate", "url": KVS_API.format("API_TagResource"), "namespace": "kinesisvideo", "type": "stream",
     "side": "tag", "own": True,
     "patterns": [rf"Adds one or more tags to a signaling channel only\. Note : To tag streams, use the "
                  rf"(?P<instead>{OPERATION}) API instead\."]},
    {"kind": "notCandidate", "url": KVS_API.format("API_UntagResource"), "namespace": "kinesisvideo",
     "type": "stream", "side": "untag", "own": True,
     "patterns": [rf"Removes one or more tags from a signaling channel only\. Note : To remove tags from streams, use "
                  rf"the (?P<instead>{OPERATION}) API instead\."]},
    {"kind": "candidate", "url": S3_API.format("API_DeleteBucketTagging"), "namespace": "s3", "type": "bucket",
     "side": "untag", "own": True,
     "patterns": [r"Deletes tags from the general purpose bucket if attribute based access control \(ABAC\) is not "
                  r"enabled for the bucket\.",
                  rf"To use this operation, you must have permission to perform the (?P<action>{ACTION}) action\."]},
    {"kind": "also", "url": APIGATEWAY_GUIDE, "namespace": "apigateway", "type": "*", "sides": ["tag", "untag"],
     "patterns": [r"To update the tags for a resource, the user must have (?P<action>[A-Z]+) permissions for that "
                  r"resource\."]},
    {"kind": "operation", "url": APIGATEWAY_API.format("API_TagResource"), "namespace": "apigateway", "side": "tag",
     "own": True, "patterns": [r"Adds or updates a tag on a given resource\."]},
    {"kind": "operation", "url": APIGATEWAY_API.format("API_UntagResource"), "namespace": "apigateway",
     "side": "untag", "own": True, "patterns": [r"Removes a tag from a given resource\."]},
)
SOURCES = tuple(dict.fromkeys(spec["url"] for spec in SPECS))

TITLE_RE = re.compile(r"\A\s*# (?P<title>[^\n]+)\n")
LINK_RE = re.compile(r"\[([^\]]*)\]\([^)\s]*\)")
ITALIC_RE = re.compile(r"(?<![\w*])\*(?=\S)([^*\n]+?)\*(?![\w*])")


def plain(markdown: str) -> str:
    """A page as text: each link its text, its emphasis and code marks dropped, spaces collapsed within each line."""
    text = ITALIC_RE.sub(r"\1", LINK_RE.sub(r"\1", markdown).replace("**", "").replace("`", ""))
    return "\n".join(re.sub(r"\s+", " ", line).strip() for line in text.splitlines())


def _qualified(value: str, namespace: str) -> str:
    return value if ":" in value else f"{namespace}:{value}"


def read(spec: dict, page: str) -> dict:
    """The record a spec gives, read from its page."""
    url, namespace = spec["url"], spec["namespace"]
    lines = plain(page).splitlines()
    own = None
    if spec.get("own"):
        title = TITLE_RE.match(page)
        if title is None or not re.fullmatch(OPERATION, title.group("title").strip()):
            raise ValueError(f"{url} is no longer titled with its operation's name: its layout changed")
        own = title.group("title").strip()
    sentences, named = [], []
    for pattern in spec["patterns"]:
        # A sentence is matched wherever it starts and ends on a line.
        matched = [found for line in lines for found in re.finditer(rf"(?:^|(?<=[.:] )){pattern}(?= |$)", line)]
        if len(matched) != 1:
            raise ValueError(f"{url} says {len(matched)} times, not once, what '{pattern[:60]}...' reads: its wording "
                             f"changed")
        sentences.append(matched[0].group(0))
        named += [(group, value) for group, value in matched[0].groupdict().items() if value]
    actions = [_qualified(value, namespace) for group, value in named if group.startswith("action")]
    record = {key: spec[key] for key in ("kind", "namespace", "type", "side", "sides") if key in spec}
    if spec["kind"] == "anyOf":
        record["actions"] = ([_qualified(own, namespace)] if own else []) + actions
    elif spec["kind"] == "notCandidate":
        record["action"] = _qualified(own, namespace)
        record["instead"] = _qualified(dict(named)["instead"], namespace)
    elif spec["kind"] == "operation":
        record["operation"] = own
    else:
        record["action"] = actions[0]
        if own:
            record["operation"] = own
    record.update({"url": url, "sentences": sentences})
    return record


def build(fetch) -> dict:
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each sentence of AWS's documentation the tagging API action table reads beside the Service "
                    "Reference, as a record of what it says of a type, an action or an operation, copied as it "
                    "stands.",
        },
        "exceptions": [read(spec, fetch(spec["url"])) for spec in SPECS],
    }


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "AWS's documentation pages", "iam-tagging-api-actions-sync",
                                lambda built: f"{len(built['exceptions'])} records")


if __name__ == "__main__":
    sys.exit(main())
