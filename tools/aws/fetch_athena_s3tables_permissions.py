#!/usr/bin/env python3
"""Vendor the actions of S3 Tables the Amazon Athena user guide has a principal need to query S3 Tables, into
tools/aws/sources/athena-s3tables-permissions.json, a source of the IAM tables.

Athena runs a statement against an S3 Tables catalog with the caller's identity, and neither botocore nor the Service
Reference says what of S3 Tables that takes: StartQueryExecution lists no dependent actions. The guide does:

    When using IAM access control, your principal needs permissions on both AWS Glue Data Catalog resources and Amazon
    S3 Tables resources. The following list contains all s3tables permissions required to perform any supported DDL or
    DML operation against your S3 Tables in Athena:

    https://docs.aws.amazon.com/athena/latest/ug/gdc-register-s3-table-bucket-cat.html

This script copies those sentences and the list below them. A page in any other form is refused, so a reworded one fails
rather than dropping an action. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_athena_s3tables_permissions.py           # rewrite the vendored file from the page
    python3 tools/aws/fetch_athena_s3tables_permissions.py --verify  # online: the file still says what it does
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import http_fetch
import vendored_sources
from fetch_aps_kms_permissions import body, fetch_url, one
from fetch_glue_catalog_arns import text

PAGE = "https://docs.aws.amazon.com/athena/latest/ug/gdc-register-s3-table-bucket-cat.html"
SOURCES = (PAGE,)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/athena-s3tables-permissions.json"
# What --verify compares, the file's date aside.
FIELDS = ("namespace", "sentences", "actions")

NEEDS_RE = re.compile(r"^When using IAM access control, your principal needs permissions on both AWS Glue Data Catalog "
                      r"resources and Amazon S3 Tables resources\.$")
LISTS = (r"The following list contains all (?P<namespace>[a-z0-9]+) permissions required to perform any supported DDL or "
         r"DML operation against your S3 Tables in Athena:")
LIST_RE = re.compile(r"<p>(?P<lead>(?:(?!</?p>).)*)</p>\s*(?:<div[^>]*>\s*)?<ul[^>]*>(?P<items>.*?)</ul>", re.S)
ITEM_RE = re.compile(r"<li[^>]*>(.*?)</li>", re.S)
ACTION_RE = re.compile(r"^(?P<namespace>[a-z0-9]+):[A-Z][A-Za-z]+$")


def listed_actions(page: str) -> tuple[str, str, list[str]]:
    """The namespace the sentence before the guide's list names, that sentence, and the list's actions of it."""
    lists = [(named, text(found.group("lead")), [text(item) for item in ITEM_RE.findall(found.group("items"))])
             for found in LIST_RE.finditer(page) if (named := re.fullmatch(LISTS, text(found.group("lead"))))]
    if len(lists) != 1:
        raise ValueError(f"{PAGE} has {len(lists)} lists of the permissions a statement needs, not one: its layout "
                         f"changed")
    named, sentence, actions = lists[0]
    if not actions or len(set(actions)) != len(actions) or not all(
            (action := ACTION_RE.match(each)) and action.group("namespace") == named.group("namespace")
            for each in actions):
        raise ValueError(f"{PAGE} lists {actions}, not actions of {named.group('namespace')}, each once: its layout "
                         f"changed")
    return named.group("namespace"), sentence, actions


def build(fetch) -> dict:
    page = fetch(PAGE)
    _, needs = one(body(page), NEEDS_RE, "whose permissions a statement needs", PAGE)
    namespace, sentence, actions = listed_actions(page)
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The Amazon Athena user guide's list of the actions of S3 Tables that a principal querying S3 Tables "
                    "with Athena needs, and the sentences saying what it holds.",
        },
        "namespace": namespace,
        "sentences": [needs, sentence],
        "actions": actions,
    }


def fetch_all(fetch=fetch_url) -> tuple[str, ...]:
    """The guide's page, as `stale` takes it."""
    return tuple(fetch(page) for page in SOURCES)


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(dict(zip(SOURCES, pages, strict=True)).__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the Amazon Athena user guide", "iam-authorized-actions-sync",
                                lambda built: f"{len(built['actions'])} actions")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
