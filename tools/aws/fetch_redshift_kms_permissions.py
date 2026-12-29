#!/usr/bin/env python3
"""Vendor what the AWS KMS developer guide says of an Amazon Redshift cluster encrypted with an AWS KMS key into
tools/aws/sources/redshift-kms-permissions.json, a source of the IAM tables.

Neither the Service Reference nor botocore says so. The guide's page on Amazon Redshift does: the kind of key a cluster
takes, the operations Redshift performs with it, and the encryption context of its requests, two pairs an example shows,
of which the first holds the cluster's ARN.

    https://docs.aws.amazon.com/kms/latest/developerguide/services-redshift.html

This script copies those sentences and the example's pairs. A page in any other form is refused, so a reworded one fails
rather than dropping a check. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_redshift_kms_permissions.py           # rewrite the vendored file from the page
    python3 tools/aws/fetch_redshift_kms_permissions.py --verify  # online: the file still says what it does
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

PAGE = "https://docs.aws.amazon.com/kms/latest/developerguide/services-redshift.html"
ENCRYPTION_SECTION = "rs-encryption"
CONTEXT_SECTION = "rs-encryptioncontext"
SOURCES = (PAGE,)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/redshift-kms-permissions.json"
# What --verify compares, the file's date aside.
FIELDS = ("symmetric", "operations", "context")

SYMMETRIC_RE = re.compile(r"^Amazon Redshift supports only symmetric encryption KMS keys\.$")
OPERATIONS_RE = re.compile(r"^The operations include cluster encryption, cluster decryption, and generating data "
                           r"keys\.$")
CONTEXT_RE = re.compile(r"^Amazon Redshift uses the cluster ID and the creation time for the encryption context\.$")
# The example is the member of a larger object: a comma follows it.
EXAMPLE_RE = re.compile(r'^"encryptionContext": (?P<pairs>\{[^{}]*\}),?$')


def context(fragment: str) -> dict:
    """The sentence on the encryption context, and the pairs of the one example of it."""
    _, sentence = one(fragment, CONTEXT_RE, "the encryption context of Amazon Redshift", PAGE)
    examples = [EXAMPLE_RE.match(block.strip()) for block in blocks(fragment)]
    if len(examples) != 1 or examples[0] is None:
        raise ValueError(f"{PAGE} gives not one example of an encryption context: its layout changed")
    pairs = json.loads(examples[0].group("pairs"))
    if not pairs or not all(isinstance(value, str) for value in pairs.values()):
        raise ValueError(f"{PAGE} gives an encryption context that is not pairs of text: its layout changed")
    return {"sentence": sentence, "example": pairs}


def build(fetch) -> dict:
    page = fetch(PAGE)
    described = section(page, CONTEXT_SECTION, PAGE)
    _, symmetric = one(section(page, ENCRYPTION_SECTION, PAGE), SYMMETRIC_RE, "the kind of key a cluster takes", PAGE)
    _, operations = one(described, OPERATIONS_RE, "the operations on the key", PAGE)
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The AWS KMS developer guide's sentences on the key of an encrypted Amazon Redshift cluster: its "
                    "kind, the operations Redshift performs with it, and the encryption context, with its example.",
        },
        "symmetric": symmetric,
        "operations": operations,
        "context": context(described),
    }


def fetch_all(fetch=fetch_url) -> tuple[str, ...]:
    """The guide's page, as `stale` takes it."""
    return tuple(fetch(page) for page in SOURCES)


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(dict(zip(SOURCES, pages, strict=True)).__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the AWS KMS developer guide's page on Amazon Redshift",
                                "iam-authorized-actions-sync",
                                lambda built: f"{len(built['context']['example'])} pairs of encryption context")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
