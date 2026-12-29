#!/usr/bin/env python3
"""Vendor what the Amazon S3 user guide says creating a table under an AWS KMS key needs, into
tools/aws/sources/s3tables-kms-permissions.json, a source of the IAM tables.

The Service Reference lists the actions of S3 Tables alone for its operations. The guide's page on the permissions of
SSE-KMS in table buckets gives what the service principal that maintains the tables needs of the key:

    To use SSE-KMS on tables the Amazon S3 Tables maintenance service principal (maintenance.s3tables.amazonaws.com)
    needs kms:GenerateDataKey and kms:Decrypt permissions on the key.

    https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-tables-kms-permissions.html

    Whenever you make a request to create an SSE-KMS encrypted table, S3 Tables checks to make sure the
    maintenance.s3tables.amazonaws.com principal has access to your KMS key.
    If the KMS key you specified for encryption doesn't have maintenance access the createTable operation will fail.

    https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-tables-kms-permissions.html#tables-kms-maintenance-permissions

and an example key policy, which holds the principal's requests to one pair of their encryption context.

This script copies those sentences with the principal and the actions they name, and of the policy's statement the
actions and that pair. A page in any other form is refused, so a reworded one fails rather than dropping a permission.
Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_s3tables_kms_permissions.py           # rewrite the vendored file from the page
    python3 tools/aws/fetch_s3tables_kms_permissions.py --verify  # online: the file still says what it does
"""
from __future__ import annotations

import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import http_fetch
import vendored_sources
from fetch_aps_kms_permissions import blocks, body, fetch_url, one, section

PAGE = "https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-tables-kms-permissions.html"
SECTION = "tables-kms-maintenance-permissions"
SOURCES = (PAGE,)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/s3tables-kms-permissions.json"
# What --verify compares, the file's date aside.
FIELDS = ("maintenance", "create", "context")

NEEDED_RE = re.compile(r"^To use SSE-KMS on tables the Amazon S3 Tables maintenance service principal "
                       r"\((?P<principal>[a-z0-9.]+)\) needs (?P<first>kms:[A-Z][A-Za-z]+) and "
                       r"(?P<second>kms:[A-Z][A-Za-z]+) permissions on the key\.$")
CHECKED_RE = re.compile(r"^Whenever you make a request to create an SSE-KMS encrypted table, S3 Tables checks to make "
                        r"sure the (?P<principal>[a-z0-9.]+) principal has access to your KMS key\.$")
FAILS_RE = re.compile(r"^If the KMS key you specified for encryption doesn\W?t have maintenance access the "
                      r"(?P<operation>[a-z][A-Za-z]+) operation will fail\.$")
CONTEXT_PREFIX = "kms:EncryptionContext:"


def statement(fragment: str, principal: str) -> dict:
    """The one statement of the section's example key policy, which allows `principal`: its actions and the pair of the
    encryption context it holds the requests to."""
    found = [each for block in blocks(fragment) if '"Statement"' in block for each in json.loads(block)["Statement"]]
    conditions = found[0].get("Condition") if len(found) == 1 else None
    if len(found) != 1 or found[0].get("Effect") != "Allow" or found[0].get("Principal") != {"Service": principal} \
            or list(conditions or {}) != ["StringLike"] or len(conditions["StringLike"]) != 1:
        raise ValueError(f"{PAGE} gives no one statement that allows {principal} the requests for a table with one "
                         f"pair of the encryption context: {found}: its layout changed")
    (key, holds), = conditions["StringLike"].items()
    if not key.startswith(CONTEXT_PREFIX) or not isinstance(holds, str):
        raise ValueError(f"{PAGE} holds the requests of {principal} to {key}, not to a pair of their encryption "
                         f"context: its layout changed")
    return {"actions": found[0]["Action"], "key": key.removeprefix(CONTEXT_PREFIX), "holds": holds}


def build(fetch) -> dict:
    page = fetch(PAGE)
    fragment = section(page, SECTION, PAGE)
    needed, needs = one(body(page), NEEDED_RE, "what the maintenance service principal needs", PAGE)
    checked, checks = one(fragment, CHECKED_RE, "that creating a table checks the principal", PAGE)
    failing, fails = one(fragment, FAILS_RE, "what a create without its access gets", PAGE)
    principal, actions = needed.group("principal"), [needed.group("first"), needed.group("second")]
    allowed = statement(fragment, principal)
    if checked.group("principal") != principal or sorted(allowed["actions"]) != sorted(actions):
        raise ValueError(f"{PAGE} has {principal} need {actions}, checks {checked.group('principal')} and allows "
                         f"{allowed['actions']} in its example key policy: its layout changed")
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The Amazon S3 user guide's sentences on what the service principal that maintains S3 Tables' "
                    "tables needs of the AWS KMS key of a table, and on the operation that checks it, with the pair "
                    "of the encryption context its example key policy holds the principal's requests to.",
        },
        "maintenance": {"sentence": needs, "principal": principal, "actions": actions},
        "create": {"sentences": [checks, fails], "operation": failing.group("operation")},
        "context": {"key": allowed["key"], "holds": allowed["holds"]},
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
                                lambda built: f"{len(built['maintenance']['actions'])} actions required")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
