#!/usr/bin/env python3
"""Vendor which action of S3 Tables the Amazon S3 user guide has each S3 API of a table's objects need, into
tools/aws/sources/s3tables-data-actions.json, a source of the IAM tables.

The Service Reference gives an S3 API the action of S3, and gives s3tables:GetTableData and s3tables:PutTableData to no
operation. A table keeps its data in objects of a warehouse S3 Tables makes for it, which clients read and write with
S3's own APIs, and the guide's page on access management has them need the actions of S3 Tables:

    All actions are part of a unique IAM namespace: s3tables.

    To perform table-level read and write actions, S3 Tables supports Amazon S3 API operations such as GetObject and
    PutObject. The following table provides a list of object-level actions. When granting read and write permissions to
    your tables, you use the following actions.

    https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-tables-setting-up.html

This script copies those sentences and the table's rows, each an action and the APIs it is for. A page in any other form
is refused, so a reworded one fails rather than dropping an API. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_s3tables_data_actions.py           # rewrite the vendored file from the page
    python3 tools/aws/fetch_s3tables_data_actions.py --verify  # online: the file still says what it does
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import http_fetch
import vendored_sources
from fetch_aps_kms_permissions import body, fetch_url, one
from fetch_glue_catalog_arns import table, text

PAGE = "https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-tables-setting-up.html"
SOURCES = (PAGE,)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/s3tables-data-actions.json"
# What --verify compares, the file's date aside.
FIELDS = ("namespace", "sentences", "actions")

COLUMNS = ["Action", "S3 object APIs"]
NAMESPACE_RE = re.compile(r"^All actions are part of a unique IAM namespace: (?P<namespace>[a-z0-9]+)\.$")
SUPPORTS_RE = re.compile(r"^To perform table-level read and write actions, S3 Tables supports Amazon S3 API operations "
                         r"such as [A-Z][A-Za-z]+ and [A-Z][A-Za-z]+\.$")
USED_RE = re.compile(r"^When granting read and write permissions to your tables, you use the following actions\.$")
ACTION_RE = re.compile(r"^(?P<namespace>[a-z0-9]+):[A-Z][A-Za-z]+$")
OPERATIONS_RE = re.compile(r"^[A-Z][A-Za-z]+(?:, [A-Z][A-Za-z]+)*$")


def data_actions(page: str, namespace: str) -> dict[str, list[str]]:
    """The S3 APIs each action of the guide's table is for, by the action, in the table's order."""
    actions: dict[str, list[str]] = {}
    for row in table(page, PAGE, COLUMNS):
        action, operations = (re.sub(r"\s+,?\s*", lambda gap: ", " if "," in gap.group(0) else " ", text(cell)).strip()
                              for cell in row)
        named = ACTION_RE.match(action)
        if named is None or named.group("namespace") != namespace or action in actions \
                or not OPERATIONS_RE.match(operations):
            raise ValueError(f"{PAGE} gives the row {[action, operations]}, not an action of {namespace} it has not "
                             f"given before and the S3 APIs it is for: its layout changed")
        actions[action] = operations.split(", ")
    listed = [operation for operations in actions.values() for operation in operations]
    if len(set(listed)) != len(listed) or not listed:
        raise ValueError(f"{PAGE} gives its S3 APIs as {actions}, not each to one action: its layout changed")
    return actions


def build(fetch) -> dict:
    page = fetch(PAGE)
    named, unique = one(body(page), NAMESPACE_RE, "the namespace of the actions", PAGE)
    _, supports = one(body(page), SUPPORTS_RE, "that a table is read and written with S3's APIs", PAGE)
    _, used = one(body(page), USED_RE, "which actions permit it", PAGE)
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The rows of the Amazon S3 user guide's table of the object-level actions of S3 Tables, each action "
                    "with the S3 APIs it is for, and the sentences saying that a table's data is read and written with "
                    "them.",
        },
        "namespace": named.group("namespace"),
        "sentences": [unique, supports, used],
        "actions": data_actions(page, named.group("namespace")),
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
                                lambda built: f"{sum(map(len, built['actions'].values()))} S3 APIs")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
