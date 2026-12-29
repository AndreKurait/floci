#!/usr/bin/env python3
"""Vendor what the Amazon Data Firehose developer guide says the caller of a stream under a customer managed key needs
of AWS KMS, into tools/aws/sources/firehose-kms-permissions.json, a source of the IAM tables.

The Service Reference lists Firehose's own actions alone for its operations. The guide's page on data protection gives
the others, in its section on streams that take their records by PutRecord and PutRecordBatch:

    To successfully use CUSTOMER_MANAGED_CMK, both the caller's IAM policy and the KMS key policy must allow
    kms:GenerateDataKey and kms:Decrypt operations. Firehose validates these permissions when you call PutRecord or
    PutRecordBatch with CUSTOMER_MANAGED_CMK encryption. Additionally, kms:CreateGrant permission is required when
    calling CreateDeliveryStream or StartDeliveryStreamEncryption with CUSTOMER_MANAGED_CMK encryption.

    https://docs.aws.amazon.com/firehose/latest/dev/encryption.html#sse-with-direct-put

and of the encryption context of Firehose's requests only that an application should assume nothing about it.

This script copies those sentences with the actions and the operations they name. A page in any other form is refused,
so a reworded one fails rather than dropping a permission. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_firehose_kms_permissions.py           # rewrite the vendored file from the page
    python3 tools/aws/fetch_firehose_kms_permissions.py --verify  # online: the file still says what it does
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import http_fetch
import vendored_sources
from fetch_aps_kms_permissions import fetch_url, one, section

PAGE = "https://docs.aws.amazon.com/firehose/latest/dev/encryption.html"
SECTION = "sse-with-direct-put"
SOURCES = (PAGE,)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/firehose-kms-permissions.json"
# What --verify compares, the file's date aside.
FIELDS = ("keyType", "records", "encryption", "context")

ACTION = r"kms:[A-Z][A-Za-z]+"
OPERATIONS = r"(?P<first>[A-Z][A-Za-z]+) or (?P<second>[A-Z][A-Za-z]+)"
NEEDED_RE = re.compile(rf"^To successfully use (?P<type>[A-Z_]+), both the caller's IAM policy and the KMS key policy "
                       rf"must allow (?P<first>{ACTION}) and (?P<second>{ACTION}) operations\.$")
VALIDATED_RE = re.compile(rf"^Firehose validates these permissions when you call {OPERATIONS} with (?P<type>[A-Z_]+) "
                          rf"encryption\.$")
GRANT_RE = re.compile(rf"^Additionally, (?P<action>{ACTION}) permission is required when calling {OPERATIONS} with "
                      rf"(?P<type>[A-Z_]+) encryption\.$")
CONTEXT_RE = re.compile(r"^Your application should not make any assumptions about the format or content of the "
                        r"encryption context set by the Firehose service\.$")


def pair(match: re.Match) -> list[str]:
    """The two a sentence names."""
    return [match.group("first"), match.group("second")]


def build(fetch) -> dict:
    fragment = section(fetch(PAGE), SECTION, PAGE)
    needed, needs = one(fragment, NEEDED_RE, "what the caller needs", PAGE)
    validated, validates = one(fragment, VALIDATED_RE, "the operations it is needed for", PAGE)
    grant, granting = one(fragment, GRANT_RE, "what turning encryption on needs", PAGE)
    _, context = one(fragment, CONTEXT_RE, "the encryption context", PAGE)
    types = {match.group("type") for match in (needed, validated, grant)}
    if len(types) != 1:
        raise ValueError(f"{PAGE} gives the permissions for more than one key type, {sorted(types)}: "
                         "its wording changed")
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The Amazon Data Firehose developer guide's AWS KMS permissions of the caller who puts records "
                    "into a stream encrypted with a customer managed key, and of the one who turns that encryption "
                    "on, with what it says of the encryption context.",
        },
        "keyType": types.pop(),
        "records": {"text": f"{needs} {validates}", "actions": pair(needed), "operations": pair(validated)},
        "encryption": {"text": granting, "actions": [grant.group("action")], "operations": pair(grant)},
        "context": {"text": context},
    }


def fetch_all(fetch=fetch_url) -> tuple[str, ...]:
    """The guide's page, as `stale` takes it."""
    return tuple(fetch(page) for page in SOURCES)


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(dict(zip(SOURCES, pages, strict=True)).__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the Amazon Data Firehose developer guide", "iam-authorized-actions-sync",
                                lambda built: f"{len(built['records']['operations'])} operations on records")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
