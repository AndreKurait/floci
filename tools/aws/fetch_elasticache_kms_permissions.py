#!/usr/bin/env python3
"""Vendor what the Amazon ElastiCache user guide says a cache or a backup encrypted with a customer managed key takes of
AWS KMS, into tools/aws/sources/elasticache-kms-permissions.json, a source of the IAM tables.

AWS's handlers of ElastiCache's CloudFormation types need kms:CreateGrant and kms:DescribeKey for one, and the managed
policy AmazonElastiCacheFullAccess allows only the second. The guide's page on encryption at rest says of the first:

    Encrypting an ElastiCache cache using KMS key requires one grant per cache.
    Additionally, one grant per backup is used during backup creation.

    https://docs.aws.amazon.com/AmazonElastiCache/latest/dg/at-rest-encryption.html#using-customer-managed-keys-for-elasticache-security

and that a condition on `kms:ViaService` has to include two names, with their endpoints.

This script copies the three sentences and the endpoints. A page in any other form is refused, so a reworded one fails
rather than dropping a permission. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_elasticache_kms_permissions.py           # rewrite the vendored file from the page
    python3 tools/aws/fetch_elasticache_kms_permissions.py --verify  # online: the file still says what it does
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import http_fetch
import vendored_sources
from fetch_aps_kms_permissions import fetch_url, one, section

PAGE = "https://docs.aws.amazon.com/AmazonElastiCache/latest/dg/at-rest-encryption.html"
SECTION = "using-customer-managed-keys-for-elasticache-security"
SOURCES = (PAGE,)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/elasticache-kms-permissions.json"
# What --verify compares, the file's date aside.
FIELDS = ("grants", "viaService")

# What takes a grant, with the sentence saying so.
GRANT_RES = {
    "cache": re.compile(r"^Encrypting an ElastiCache cache using KMS key requires one grant per cache\.$"),
    "backup": re.compile(r"^Additionally, one grant per backup is used during backup creation\.$"),
}
ENDPOINT = r"([a-z0-9-]+)\.AWS_region\.amazonaws\.com"
VIA_RE = re.compile(rf"^To use kms:ViaService with ElastiCache, include both ViaService names in the condition key "
                    rf"value: {ENDPOINT} and {ENDPOINT} ?\.$")


def build(fetch) -> dict:
    fragment = section(fetch(PAGE), SECTION, PAGE)
    via, sentence = one(fragment, VIA_RE, "the names kms:ViaService has for ElastiCache", PAGE)
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The Amazon ElastiCache user guide's sentences on the AWS KMS grants that a cache and a backup "
                    "encrypted with a customer managed key take, and on the names of kms:ViaService for it.",
        },
        "grants": {holder: one(fragment, pattern, f"the grant of a {holder}", PAGE)[1]
                   for holder, pattern in GRANT_RES.items()},
        "viaService": {"sentence": sentence, "endpoints": list(via.groups())},
    }


def fetch_all(fetch=fetch_url) -> tuple[str, ...]:
    """The guide's page, as `stale` takes it."""
    return tuple(fetch(page) for page in SOURCES)


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(dict(zip(SOURCES, pages, strict=True)).__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the Amazon ElastiCache user guide", "iam-authorized-actions-sync",
                                lambda built: f"a grant for each {' and '.join(built['grants'])}")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
