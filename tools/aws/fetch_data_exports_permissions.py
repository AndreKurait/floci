#!/usr/bin/env python3
"""Vendor what AWS's Data Exports user guide says an export of a table needs beside Data Exports' own action into tools/aws/sources/data-exports-permissions.json, a source of the IAM authorized-actions table.

The guide's page on identity and access management gives it as a table, after the sentences that say what it is for:

    To create exports of the COST_AND_USAGE_REPORT or COST_AND_USAGE_DASHBOARD table resources in Data Exports, IAM
    users must also have permissions for the respective cur action in IAM. This means that if an IAM user is blocked
    from using cur actions for any reason, such as lacking an explicit allow on cur or a service control policy (SCP)
    providing an explicit deny on cur, that IAM user will be blocked from creating or updating exports of these two
    tables.

    Data Exports action            Table resources                                   Additional required actions in IAM
    bcm-data-exports:CreateExport  COST_AND_USAGE_REPORT, COST_AND_USAGE_DASHBOARD   cur:PutReportDefinition

    https://docs.aws.amazon.com/cur/latest/userguide/bcm-data-exports-access.html

The Service Reference lists the action among those CreateExport is authorized as, but not for which tables, and gives it
a resource type, a report's definition, which an export has none of. The page's sample policies grant the action on
`*`. This script copies each row of that table, what the sentence says a user without the actions is blocked from,
which is more than the table's CreateExport, and what each statement of the sample policies granting one of the
additional actions by name grants it on. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_data_exports_permissions.py           # rewrite the vendored file from the page
    python3 tools/aws/fetch_data_exports_permissions.py --verify  # online: the file still says what the page does
"""
from __future__ import annotations

import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import http_fetch
import vendored_sources
from fetch_required_together_permissions import code, text

PAGE = "https://docs.aws.amazon.com/cur/latest/userguide/bcm-data-exports-access.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/data-exports-permissions.json"
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
# What the page says, the fields a refresh compares; the date it was read on is no change.
FIELDS = ("required", "blocked", "granted")

HEADINGS = ["Data Exports action", "Table resources", "Additional required actions in IAM"]
ACTION_RE = re.compile(r"[a-z0-9-]+:[A-Z][A-Za-z]+")
TABLE_RE = re.compile(r"[A-Z][A-Z0-9_]*")
BLOCKED_RE = re.compile(r"[^.]* is blocked from using (?P<namespace>[a-z0-9-]+) actions [^.]* that IAM user will be "
                        r"blocked from (?P<doing>[a-z]+(?: or [a-z]+)*) exports of these two tables\.")


def cells(row: str, tag: str) -> list[str]:
    return [text(cell) for cell in re.findall(rf"<{tag}\b[^>]*>(.*?)</{tag}>", row, re.S)]


def required(page: str) -> list[dict]:
    """Each row of the page's table of additional actions: the Data Exports action, the tables an export of which needs
    more, and the actions it needs. A cell holding anything else than names fails: the page's wording changed."""
    found = []
    for table in re.findall(r"<table\b[^>]*>(.*?)</table>", page, re.S):
        if cells(table, "th") != HEADINGS:
            continue
        for row in re.findall(r"<tr\b[^>]*>(.*?)</tr>", table, re.S):
            given = [cell.split() for cell in cells(row, "td")]
            if not given:
                continue
            if len(given) != 3 or len(given[0]) != 1 or not all(given) \
                    or not all(ACTION_RE.fullmatch(name) for name in given[0] + given[2]) \
                    or not all(TABLE_RE.fullmatch(name) for name in given[1]):
                raise ValueError(f"{PAGE} gives {given}, not an action, tables and the actions they need: its "
                                 f"wording changed")
            found.append({"action": given[0][0], "tables": given[1], "needs": given[2]})
    if not found:
        raise ValueError(f"{PAGE} has no table of {HEADINGS}: its wording changed")
    return found


def blocked(page: str) -> dict:
    """What a user without the actions of a namespace can do with no export of the table's two tables, and the sentence
    saying so."""
    found = [sentence for paragraph in re.findall(r"<p\b[^>]*>(.*?)</p>", page, re.S)
             for sentence in BLOCKED_RE.finditer(text(paragraph))]
    if len(found) != 1:
        raise ValueError(f"{PAGE} says {len(found)} times what a user without the actions is blocked from, not once: "
                         f"its wording changed")
    return {"namespace": found[0]["namespace"], "from": found[0]["doing"].split(" or "),
            "sentence": found[0][0].strip()}


def granted(page: str, actions: set[str]) -> list[dict]:
    """What each statement of the page's sample policies allowing one of `actions` by its name allows it on."""
    found = []
    for block in re.findall(r"<pre[^>]*>(.*?)</pre>", page, re.S):
        try:
            policy = json.loads(code(block))
        except ValueError:
            continue
        for statement in policy["Statement"]:
            named, on = statement["Action"], statement["Resource"]
            for action in sorted(actions & set([named] if isinstance(named, str) else named)):
                if statement["Effect"] == "Allow":
                    found.append({"action": action, "on": [on] if isinstance(on, str) else on})
    return found


def build(fetch) -> dict:
    page = fetch(PAGE)
    rows = required(page)
    grants = granted(page, {action for row in rows for action in row["needs"]})
    return {
        "_source": {
            "page": PAGE,
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each row of the page's table of the actions an export of a table needs beside Data Exports' own, "
                    "what the page says a user without them is blocked from, and what each statement of its sample policies allowing one of those actions allows it on.",
        },
        "required": rows,
        "blocked": blocked(page),
        "granted": grants,
    }


def fetch_url(url: str) -> str:
    return http_fetch.get(url, headers={"User-Agent": "floci-tools"}, timeout=60).decode("utf-8")


def stale(vendored: dict, fetch=fetch_url) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(fetch), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, (PAGE,), FIELDS, fetch, build,
                                "the Data Exports user guide", "iam-authorized-actions-sync",
                                lambda built: f"{len(built['required'])} rows, {len(built['granted'])} sample grants")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
