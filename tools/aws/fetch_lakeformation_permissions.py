#!/usr/bin/env python3
"""Vendor the permissions AWS Lake Formation grants on the Data Catalog's resources, with the actions of AWS Glue each
stands beside, into tools/aws/sources/lakeformation-permissions.json, a source of the IAM tables.

A request to a catalog under Lake Formation's access control needs a grant of Lake Formation on the database or the table
it names beside its action of Glue. Neither botocore nor the Service Reference says which. The developer guide does, in
one table for each permission:

    Permission | Granted on this resource | Grantee also needs
    DROP       | TABLE                    | glue:DeleteTable

    https://docs.aws.amazon.com/lake-formation/latest/dg/lf-permissions-reference.html

This script copies the rows of those tables that name one resource. A row of another form, or a page without a table for
each of its permissions' headings, is refused, so a changed page fails rather than dropping a permission. Nothing in the
output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_lakeformation_permissions.py           # rewrite the vendored file from the page
    python3 tools/aws/fetch_lakeformation_permissions.py --verify  # online: the file still says what it does
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import http_fetch
import vendored_sources
from fetch_aps_kms_permissions import body, fetch_url, inline_text

PAGE = "https://docs.aws.amazon.com/lake-formation/latest/dg/lf-permissions-reference.html"
SOURCES = (PAGE,)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/lakeformation-permissions.json"
# What --verify compares, the file's date aside.
FIELDS = ("permissions",)

HEADER = ["Permission", "Granted on this resource", "Grantee also needs"]
HEADING_RE = re.compile(r'<h3 id="perm-(?P<id>[a-z-]+)"')
TABLE_RE = re.compile(r"<table\b.*?</table>", re.S)
ROW_RE = re.compile(r"<tr\b.*?</tr>", re.S)
CELL_RE = re.compile(r"<t[dh]\b[^>]*>(?P<cell>.*?)</t[dh]>", re.S)
PARAGRAPH_RE = re.compile(r"<p\b[^>]*>(?P<text>.*?)</p>", re.S)
PERMISSION_RE = re.compile(r"[A-Z][A-Z_]+|Super(?: user)?")
ACTION_RE = re.compile(r"\b[a-z]+:[A-Z*][A-Za-z*]+")


def permissions(page: str) -> list[dict]:
    """The rows of the page's tables of permissions that name one resource, in its order."""
    found = []
    headings = [match.group("id") for match in HEADING_RE.finditer(page)]
    tables = [rows for table in TABLE_RE.findall(page)
              if (rows := [CELL_RE.findall(row) for row in ROW_RE.findall(table)])
              and [inline_text(cell) for cell in rows[0]] == HEADER]
    if not headings or len(tables) != len(headings):
        raise ValueError(f"{PAGE} has {len(tables)} tables for its {len(headings)} permissions: its layout changed")
    for rows in tables:
        for row in rows[1:]:
            texts = [inline_text(cell) for cell in row]
            if len(texts) != len(HEADER) or not PERMISSION_RE.fullmatch(texts[0]) or not texts[1] or not texts[2]:
                raise ValueError(f"{PAGE} has the row {texts}, not a permission on a resource: its layout changed")
            if len([text for text in map(inline_text, PARAGRAPH_RE.findall(row[1])) if text]) > 1:
                continue  # Links to resources, which a catalog of S3 Tables doesn't hold, share a row.
            found.append({"permission": texts[0], "resource": texts[1], "needs": ACTION_RE.findall(texts[2])})
    return found


def build(fetch) -> dict:
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The permissions the AWS Lake Formation Developer Guide's reference gives for each resource, and the "
                    "actions it says the grantee also needs.",
        },
        "permissions": permissions(body(fetch(PAGE))),
    }


def fetch_all(fetch=fetch_url) -> tuple[str, ...]:
    """The guide's page, as `stale` takes it."""
    return tuple(fetch(page) for page in SOURCES)


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(dict(zip(SOURCES, pages, strict=True)).__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the AWS Lake Formation Developer Guide", "iam-authorized-actions-sync",
                                lambda built: f"{len(built['permissions'])} permissions on resources")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
