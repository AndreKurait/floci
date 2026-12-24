#!/usr/bin/env python3
"""Vendor the permission the Redshift Data API needs to sign in to a database, as its API reference gives it, into
src/main/resources/aws/redshift-data-credentials.json, which RedshiftDataCredentials reads.

A request without a secret signs in with temporary credentials, and the page of each operation that connects to a
database says what its caller needs for them:

    When connecting to a cluster as an IAM identity, specify the cluster identifier and the database name. [...] Also,
    permission to call the redshift:GetClusterCredentialsWithIAM operation is required.

    https://docs.aws.amazon.com/redshift-data/latest/APIReference/API_ExecuteStatement.html

This script reads the page of every operation the reference lists and copies the operation each way of connecting
needs. A page that gives a way without one, another way, or an operation another page does not give, fails: the
reference's wording changed. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_redshift_data_credentials.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_redshift_data_credentials.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import http_fetch
import vendored_sources
from fetch_eks_conditions import fetch_url
from fetch_required_together_permissions import text

REFERENCE = "https://docs.aws.amazon.com/redshift-data/latest/APIReference/"
OPERATIONS = REFERENCE + "API_Operations.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/aws/redshift-data-credentials.json"
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
FIELDS = ("operations", "credentials")

OPERATION_RE = re.compile(r'<a href="\./API_([A-Za-z0-9]+)\.html"')
# The three ways of connecting with temporary credentials, by the name RedshiftDataCredentials gives each.
WAYS = {"a serverless workgroup": "workgroup", "a cluster as an IAM identity": "clusterAsIdentity",
        "a cluster as a database user": "clusterAsUser"}
WAY_RE = re.compile(r"When connecting to ([^,.]+), specify ")
NEEDS_RE = re.compile(r"permission to call the ([a-z-]+:[A-Za-z]+) operation is required")


def operations(listing: str) -> list[str]:
    """Every operation the reference lists."""
    found = sorted(set(OPERATION_RE.findall(listing)))
    if not found:
        raise ValueError(f"{OPERATIONS} lists no operation: its markup changed")
    return found


def page_of(operation: str) -> str:
    return f"{REFERENCE}API_{operation}.html"


def credentials(url: str, page: str) -> dict[str, str] | None:
    """The operation each way of connecting needs, or None for a page that connects to no database."""
    entries = [text(entry) for entry in re.findall(r"<li\b[^>]*>\s*<p>(.*?)</p>", page, re.S)]
    ways = [(WAY_RE.findall(entry), NEEDS_RE.findall(entry)) for entry in entries if WAY_RE.search(entry)]
    if not ways and "Temporary credentials" not in page:
        return None
    given = {WAYS.get(way[0]): needs[0] for way, needs in ways if len(way) == 1 and len(needs) == 1}
    if len(ways) != len(WAYS) or set(given) != set(WAYS.values()):
        raise ValueError(f"{url} gives {ways} as the ways to connect and what each needs, not one operation for each "
                         f"of {sorted(WAYS)}: its wording changed")
    return given


def sources(fetch) -> dict[str, str]:
    """The list of operations and the page of each, by URL."""
    listing = fetch(OPERATIONS)
    return {OPERATIONS: listing, **{page_of(each): fetch(page_of(each)) for each in operations(listing)}}


def build(fetch) -> dict:
    given = {each: credentials(page_of(each), fetch(page_of(each))) for each in operations(fetch(OPERATIONS))}
    connecting = {each: needs for each, needs in given.items() if needs is not None}
    if not connecting or any(needs != next(iter(connecting.values())) for needs in connecting.values()):
        raise ValueError(f"The operations that connect to a database do not all need the same: {connecting}")
    return {
        "_source": {
            "page": OPERATIONS,
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "What a request needs for the temporary credentials it signs in to the database with, by how it "
                    "connects, as the page of each operation that connects to one gives it.",
        },
        "operations": sorted(connecting),
        "credentials": dict(sorted(next(iter(connecting.values())).items())),
    }


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, sources, FIELDS, fetch, build,
                                "the Redshift Data API reference", None,
                                lambda built: f"{len(built['operations'])} operations")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
