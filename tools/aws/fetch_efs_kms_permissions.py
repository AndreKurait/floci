#!/usr/bin/env python3
"""Vendor what the Amazon EFS user guide says of a file system encrypted with an AWS KMS key into
tools/aws/sources/efs-kms-permissions.json, a source of the IAM tables.

Neither the Service Reference nor botocore says so. Three pages of the guide do:

- its page on encryption at rest: whose credentials EFS calls AWS KMS with when a file system is created or replicated
  ("Amazon EFS uses a Forward Access Session (FAS) to make KMS calls using the caller's credentials");
- its page on KMS keys: the AWS KMS permissions such a file system needs, each "(Required)" or "(Optional)";
- its page on AWS CloudTrail: the encryption context of the requests, the file system's ID, with its key.

    https://docs.aws.amazon.com/efs/latest/ug/encryption-at-rest.html
    https://docs.aws.amazon.com/efs/latest/ug/EFSKMS.html
    https://docs.aws.amazon.com/efs/latest/ug/logging-using-cloudtrail.html

This script copies those sentences, the actions the list requires, and the context's key. A page in any other form is
refused, so a reworded one fails rather than dropping a permission. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_efs_kms_permissions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_efs_kms_permissions.py --verify  # online: the file still says what they do
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import http_fetch
import vendored_sources
from fetch_aps_kms_permissions import blocks, fetch_url, inline_text, one, section

GUIDE = "https://docs.aws.amazon.com/efs/latest/ug/"
ENCRYPTION_PAGE = GUIDE + "encryption-at-rest.html"
PROCESS_SECTION = "encryption-atrest-process"
KEYS_PAGE = GUIDE + "EFSKMS.html"
KEYS_SECTION = "EFSKMSPolicy"
EVENTS_PAGE = GUIDE + "logging-using-cloudtrail.html"
CONTEXT_SECTION = "efs-encryption-cloudtrail"
SOURCES = (ENCRYPTION_PAGE, KEYS_PAGE, EVENTS_PAGE)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/efs-kms-permissions.json"
# What --verify compares, the file's date aside.
FIELDS = ("caller", "required", "context")

CALLER_RE = re.compile(r"^When a file system is created or \w+ to a file system in the same account, Amazon EFS uses a "
                       r"Forward Access Session \(FAS\) to make KMS calls using the caller's credentials\.$")
NEEDED_RE = re.compile(r"^The following list describes all the AWS KMS\W+related permissions that are required or "
                       r"otherwise supported by Amazon EFS for encrypted at rest file systems:$")
ITEM_RE = re.compile(r"<li\b[^>]*>(.*?)</li>", re.S)
PERMISSION_RE = re.compile(r"^(?P<action>kms:[A-Z]\w+) \W+ \((?P<needed>Required|Optional)\) ")
CONTEXT_RE = re.compile(r"^The (?P<value>[\w ]+) is the encryption context for all file systems that are encrypted at "
                        r"rest\.$")
PAIR_RE = re.compile(r'^"(?P<key>aws:[\w:]+)" : "fs-\w+"$', re.M)


def required(page: str) -> dict:
    """The sentence leading the keys page's list of permissions, and the actions of the list that are required."""
    fragment = section(page, KEYS_SECTION, KEYS_PAGE)
    _, sentence = one(fragment, NEEDED_RE, "the permissions EFS needs", KEYS_PAGE)
    items = [PERMISSION_RE.match(inline_text(item)) for item in ITEM_RE.findall(fragment)]
    actions = [item.group("action") for item in items if item and item.group("needed") == "Required"]
    if not actions or not all(items):
        raise ValueError(f"{KEYS_PAGE} gives no list of AWS KMS actions, each required or optional: its layout changed")
    return {"sentence": sentence, "actions": actions}


def context(page: str) -> dict:
    """The sentence of the events page on the encryption context, with what its value is, and the key it is under."""
    fragment = section(page, CONTEXT_SECTION, EVENTS_PAGE)
    match, sentence = one(fragment, CONTEXT_RE, "the encryption context", EVENTS_PAGE)
    keys = [pair.group("key") for block in blocks(fragment) for pair in PAIR_RE.finditer(block)]
    if len(keys) != 1:
        raise ValueError(f"{EVENTS_PAGE} gives the encryption context the keys {keys}, not one: its layout changed")
    return {"sentence": sentence, "value": match.group("value"), "key": keys[0]}


def build(fetch) -> dict:
    _, caller = one(section(fetch(ENCRYPTION_PAGE), PROCESS_SECTION, ENCRYPTION_PAGE), CALLER_RE,
                    "whose credentials EFS calls AWS KMS with", ENCRYPTION_PAGE)
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The Amazon EFS user guide's sentences on whose credentials EFS calls AWS KMS with, on the "
                    "permissions a file system encrypted with a KMS key needs, with the actions listed as required, "
                    "and on the encryption context of the requests, with its key.",
        },
        "caller": caller,
        "required": required(fetch(KEYS_PAGE)),
        "context": context(fetch(EVENTS_PAGE)),
    }


def fetch_all(fetch=fetch_url) -> tuple[str, ...]:
    """The guide's three pages, in the order `stale` takes them."""
    return tuple(fetch(page) for page in SOURCES)


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(dict(zip(SOURCES, pages, strict=True)).__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the Amazon EFS user guide", "iam-authorized-actions-sync",
                                lambda built: f"{len(built['required']['actions'])} actions required")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
