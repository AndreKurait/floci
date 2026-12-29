#!/usr/bin/env python3
"""Vendor what the Amazon Neptune user guide says who creates a DB cluster under a KMS key needs on it into
tools/aws/sources/neptune-kms-permissions.json, a source of the IAM tables.

Neither the Service Reference nor botocore says so. The guide does, in its section "Key permissions needed when enabling
encryption":

    The IAM user or role creating a Neptune DB Cluster must have at least the following permissions for the KMS key:
    - "kms:Encrypt"
    - "kms:Decrypt"
    - ...

    https://docs.aws.amazon.com/neptune/latest/userguide/encrypt.html#encrypt-key-permissions

This script copies that sentence and the actions listed under it. The guide says nothing of the requests they are for,
so the output doesn't either. A page in any other form is refused, so a reworded one fails rather than dropping a
permission. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_neptune_kms_permissions.py           # rewrite the vendored file from the page
    python3 tools/aws/fetch_neptune_kms_permissions.py --verify  # online: the file still says what it does
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import http_fetch
import vendored_sources
from fetch_aps_kms_permissions import fetch_url, section
from fetch_rds_kms_permissions import creates

PAGE = "https://docs.aws.amazon.com/neptune/latest/userguide/encrypt.html"
SOURCES = (PAGE,)
SECTION = "encrypt-key-permissions"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/neptune-kms-permissions.json"
# What --verify compares, the file's date aside.
FIELDS = ("creates",)

CREATES_RE = re.compile(r"^The IAM user or role creating a Neptune DB Cluster must have at least the following "
                        r"permissions for the KMS key:$")


def build(fetch) -> dict:
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The Amazon Neptune user guide's sentence on the permissions who creates a DB cluster needs on its "
                    "KMS key, with the actions it lists, copied as they stand.",
        },
        "creates": creates(section(fetch(PAGE), SECTION, PAGE), PAGE, CREATES_RE),
    }


def fetch_all(fetch=fetch_url) -> tuple[str]:
    """The guide's page, as `stale` takes it."""
    return (fetch(PAGE),)


def stale(vendored: dict, page: str) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build({PAGE: page}.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the Amazon Neptune user guide", "iam-authorized-actions-sync",
                                lambda built: f"{len(built['creates']['actions'])} actions of the caller")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
