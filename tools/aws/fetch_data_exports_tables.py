#!/usr/bin/env python3
"""Vendor the names of the tables a Data Exports query can select from, as the Data Exports user guide gives them, into
src/main/resources/aws/data-exports-tables.json, which DataExportsTables reads.

The guide's table dictionary lists a page for "each available table", and each of those pages gives the table's name:

    The SQL table name for CUR 2.0 is COST_AND_USAGE_REPORT.

    https://docs.aws.amazon.com/cur/latest/userguide/dataexports-table-dictionary.html

This script reads every page the dictionary lists and copies that name. A page without the sentence, or with more than
one, fails: the guide's wording changed. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_data_exports_tables.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_data_exports_tables.py --verify  # online: the file still says what the pages do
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

GUIDE = "https://docs.aws.amazon.com/cur/latest/userguide/"
DICTIONARY = GUIDE + "dataexports-table-dictionary.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/aws/data-exports-tables.json"
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
FIELDS = ("tables",)

TOPICS_RE = re.compile(r'<div class="highlights">.*?<ul>(.*?)</ul>', re.S)
TOPIC_RE = re.compile(r'<a href="\./([a-z0-9-]+\.html)">')
NAME_RE = re.compile(r"The SQL table name for [^<]+? is\s+<code\b[^>]*>([^<]*)</code>")
TABLE_RE = re.compile(r"[A-Z][A-Z0-9_]*")


def topics(dictionary: str) -> list[str]:
    """The page of each table the dictionary lists, every entry of its list of topics being one."""
    found = TOPICS_RE.findall(dictionary)
    entries = re.findall(r"<li>(.*?)</li>", found[0], re.S) if len(found) == 1 else []
    pages = [TOPIC_RE.findall(entry) for entry in entries]
    if not pages or any(len(page) != 1 for page in pages):
        raise ValueError(f"{DICTIONARY} lists {[text(entry) for entry in entries]}, not a page for each table: its "
                         f"wording changed")
    return [GUIDE + page[0] for page in pages]


def table(url: str, page: str) -> dict:
    """The name the page of a table gives it."""
    names = NAME_RE.findall(page)
    if len(names) != 1 or not TABLE_RE.fullmatch(names[0]):
        raise ValueError(f"{url} gives {names} as the SQL table name, not one: its wording changed")
    return {"name": names[0], "page": url}


def sources(fetch) -> dict[str, str]:
    """The dictionary and every page it lists, by URL."""
    dictionary = fetch(DICTIONARY)
    return {DICTIONARY: dictionary, **{url: fetch(url) for url in topics(dictionary)}}


def build(fetch) -> dict:
    tables = [table(url, fetch(url)) for url in topics(fetch(DICTIONARY))]
    return {
        "_source": {
            "page": DICTIONARY,
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The SQL name of each table the page lists, as the table's own page gives it.",
        },
        "tables": sorted(tables, key=lambda each: each["name"]),
    }


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, sources, FIELDS, fetch, build,
                                "the Data Exports user guide", None, lambda built: f"{len(built['tables'])} tables")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
