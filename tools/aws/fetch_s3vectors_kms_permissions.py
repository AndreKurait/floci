#!/usr/bin/env python3
"""Vendor what the Amazon S3 user guide says a vector bucket or index encrypted with a customer managed key needs of AWS
KMS, into tools/aws/sources/s3vectors-kms-permissions.json, a source of the IAM tables.

The Service Reference lists the actions of S3 Vectors alone for its operations. The guide's page on data protection and
encryption has a list "Required KMS permissions" that gives the others, for the key's policy or the caller's own:

    kms:Decrypt - Required by the S3 Vectors service principal (indexing.s3vectors.amazonaws.com) on your customer
    managed key to maintain and optimize the index in background operations
    kms:Decrypt - Required for all vector-level operations (PutVectors, GetVectors, QueryVectors, DeleteVectors,
    ListVectors)
    kms:GenerateDataKey - Required to create a vector bucket by using the customer managed key

    https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-vectors-data-encryption.html#s3-vectors-sse-kms-considerations

and an example key policy, whose statement for the service principal and whose statement for an application hold the
requests to the keys of their encryption context, the application's to their kms:ViaService too.

This script copies each item of the list with its action and what it names, and of each statement its actions and those
two conditions. A page in any other form is refused, so a reworded one fails rather than dropping a permission. Nothing
in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_s3vectors_kms_permissions.py           # rewrite the vendored file from the page
    python3 tools/aws/fetch_s3vectors_kms_permissions.py --verify  # online: the file still says what it does
"""
from __future__ import annotations

import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import http_fetch
import vendored_sources
from fetch_aps_kms_permissions import blocks, fetch_url, inline_text, one, section

PAGE = "https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-vectors-data-encryption.html"
SECTION = "s3-vectors-sse-kms-considerations"
SOURCES = (PAGE,)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/s3vectors-kms-permissions.json"
# What --verify compares, the file's date aside.
FIELDS = ("indexing", "vectors", "bucket", "service", "application")

ITEM = r"^(?P<action>kms:[A-Z][A-Za-z]+) \W+ Required "
INDEXING_RE = re.compile(ITEM + r"by the S3 Vectors service principal \((?P<principal>[a-z0-9.]+)\) on your customer "
                                r"managed key to maintain and optimize the index in background operations$")
VECTORS_RE = re.compile(ITEM + r"for all vector-level operations \((?P<operations>[A-Z][A-Za-z]+(?:, [A-Z][A-Za-z]+)*)"
                               r"\)$")
BUCKET_RE = re.compile(ITEM + r"to create a vector bucket by using the customer managed key$")
SERVICE_SID = "AllowS3VectorsServicePrincipal"
APPLICATION_SID = "AllowApplicationAccess"
CONTEXT_KEYS = "kms:EncryptionContextKeys"
VIA_SERVICE = "kms:ViaService"


def paragraphs(fragment: str) -> list[str]:
    """Each paragraph of a fragment, as it reads: an item of the list is one."""
    return [inline_text(paragraph) for paragraph in re.findall(r"<p\b[^>]*>(.*?)</p>", fragment, re.S)]


def item(fragment: str, pattern: re.Pattern, what: str) -> tuple[re.Match, dict]:
    """The one item of the list saying `what`, with its action."""
    match, text = one(fragment, pattern, what, PAGE, paragraphs)
    return match, {"text": text, "action": match.group("action")}


def statement(policy: dict, sid: str, principal: str) -> dict:
    """The statement `sid` of the example key policy, which allows a principal of the kind `principal`: that principal,
    its actions and the conditions it holds the requests to, by their keys."""
    found = [each for each in policy.get("Statement", []) if each.get("Sid") == sid]
    if len(found) != 1 or found[0].get("Effect") != "Allow" or list(found[0].get("Principal", {})) != [principal]:
        raise ValueError(f"{PAGE} gives no one statement {sid!r} allowing a principal of the kind {principal}: its "
                         f"layout changed")
    actions = found[0].get("Action")
    conditions = found[0].get("Condition") or {}
    keys = conditions.get("ForAnyValue:StringEquals", {}).get(CONTEXT_KEYS)
    if not isinstance(keys, list) or not keys:
        raise ValueError(f"{PAGE} gives the statement {sid!r} no {CONTEXT_KEYS}: {conditions}")
    return {"sid": sid, "principal": found[0]["Principal"][principal],
            "actions": [actions] if isinstance(actions, str) else actions, "contextKeys": keys,
            **({"viaService": conditions["StringEquals"][VIA_SERVICE]}
               if VIA_SERVICE in conditions.get("StringEquals", {}) else {})}


def build(fetch) -> dict:
    fragment = section(fetch(PAGE), SECTION, PAGE)
    policies = blocks(fragment)
    if len(policies) != 1:
        raise ValueError(f"{PAGE} gives {len(policies)} key policies, not one: its layout changed")
    policy = json.loads(policies[0])
    indexing, by_service = item(fragment, INDEXING_RE, "what the service principal needs")
    vectors, by_caller = item(fragment, VECTORS_RE, "what a vector operation needs")
    _, creating = item(fragment, BUCKET_RE, "what creating a vector bucket needs")
    application = statement(policy, APPLICATION_SID, "AWS")
    del application["principal"]
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The Amazon S3 user guide's list of the AWS KMS permissions a vector bucket or index encrypted "
                    "with a customer managed key needs, S3 Vectors' own and the caller's, and the two statements of "
                    "its example key policy, with the conditions they hold the requests to.",
        },
        "indexing": {**by_service, "principal": indexing.group("principal")},
        "vectors": {**by_caller, "operations": vectors.group("operations").split(", ")},
        "bucket": creating,
        "service": statement(policy, SERVICE_SID, "Service"),
        "application": application,
    }


def fetch_all(fetch=fetch_url) -> tuple[str, ...]:
    """The guide's page, as `stale` takes it."""
    return tuple(fetch(page) for page in SOURCES)


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(dict(zip(SOURCES, pages, strict=True)).__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the Amazon S3 user guide", "iam-authorized-actions-sync",
                                lambda built: f"{len(built['vectors']['operations'])} vector operations")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
