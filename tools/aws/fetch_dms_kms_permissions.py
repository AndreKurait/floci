#!/usr/bin/env python3
"""Vendor what the AWS Database Migration Service user guide says whoever has DMS encrypt with a customer managed key
needs of AWS KMS, into tools/aws/sources/dms-kms-permissions.json, a source of the IAM tables.

The Service Reference lists DMS's own actions alone for its operations. The guide's page on security gives the
permissions in its section on the encryption key:

    If you don't want to add the IAM user account as a key administrator or key user for your custom KMS key, then add
    the following additional permissions to the IAM permissions that you must grant to the IAM user account to use AWS
    DMS.

    https://docs.aws.amazon.com/dms/latest/userguide/CHAP_Security.html#CHAP_Security.EncryptionKey

and says what the key encrypts, and that it has to be a symmetric one.

This script copies the three sentences and the statement's actions as the page gives them. The generator looks each
action up in the Service Reference. A page in any other form is refused, so a reworded one fails rather than dropping a
permission. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_dms_kms_permissions.py           # rewrite the vendored file from the page
    python3 tools/aws/fetch_dms_kms_permissions.py --verify  # online: the file still says what it does
"""
from __future__ import annotations

import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import http_fetch
import vendored_sources
from fetch_aps_kms_permissions import blocks, fetch_url, one, section

PAGE = "https://docs.aws.amazon.com/dms/latest/userguide/CHAP_Security.html"
SECTION = "CHAP_Security.EncryptionKey"
SOURCES = (PAGE,)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/dms-kms-permissions.json"
# What --verify compares, the file's date aside.
FIELDS = ("encrypted", "symmetric", "required")

ENCRYPTED_RE = re.compile(r"^AWS DMS encrypts the storage used by a replication instance and the endpoint connection "
                          r"information\.$")
SYMMETRIC_RE = re.compile(r"^Any custom or existing AWS KMS key that you use as an encryption key must be a symmetric "
                          r"key\.$")
NEEDED_RE = re.compile(r"for your custom KMS key, then add the following additional permissions to the IAM permissions "
                       r"that you must grant to the IAM user account to use AWS DMS\.$")


def required_actions(fragment: str) -> list[str]:
    """The actions of the one statement the section gives, which allows them on every resource."""
    found = [block.strip().removesuffix(",") for block in blocks(fragment)]
    statement = json.loads(found[0]) if len(found) == 1 else {}
    actions = statement.get("Action")
    if not actions or statement != {"Effect": "Allow", "Action": actions, "Resource": "*"}:
        raise ValueError(f"{PAGE} gives {found} for a custom KMS key, not one statement allowing its actions on every "
                         f"resource: its form changed")
    return actions


def build(fetch) -> dict:
    fragment = section(fetch(PAGE), SECTION, PAGE)
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The AWS Database Migration Service user guide's AWS KMS permissions of whoever uses DMS with a "
                    "custom KMS key, what DMS encrypts with it and the kind of key it takes.",
        },
        "encrypted": one(fragment, ENCRYPTED_RE, "what AWS DMS encrypts", PAGE)[1],
        "symmetric": one(fragment, SYMMETRIC_RE, "the kind of key AWS DMS takes", PAGE)[1],
        "required": {"sentence": one(fragment, NEEDED_RE, "what a custom KMS key needs", PAGE)[1],
                     "actions": required_actions(fragment)},
    }


def fetch_all(fetch=fetch_url) -> tuple[str, ...]:
    """The guide's page, as `stale` takes it."""
    return tuple(fetch(page) for page in SOURCES)


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(dict(zip(SOURCES, pages, strict=True)).__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the AWS Database Migration Service user guide", "iam-authorized-actions-sync",
                                lambda built: f"{len(built['required']['actions'])} actions required")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
