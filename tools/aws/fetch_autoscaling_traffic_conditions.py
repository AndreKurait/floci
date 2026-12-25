#!/usr/bin/env python3
"""Vendor which request member carries the Amazon EC2 Auto Scaling condition key `autoscaling:TrafficSourceIdentifiers`
into tools/aws/sources/autoscaling-traffic-condition-keys.json, a source of the request condition key table.

The Service Authorization Reference's table of actions and condition keys names AttachTrafficSources,
DetachTrafficSources and CreateAutoScalingGroup among the actions the key is checked on, but not the request member.
The API reference's pages of those operations give the member `TrafficSources`, a list of TrafficSourceIdentifier
structures, and the TrafficSourceIdentifier page gives its `Identifier` member as the traffic source's identifier.
The key holds each structure's `Identifier`, so the request member is `TrafficSources.*.Identifier` (every structure
of the list).

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_autoscaling.html
    https://docs.aws.amazon.com/autoscaling/ec2/APIReference/API_TrafficSourceIdentifier.html

This script checks each of those facts on the pages and copies the rows it relies on, as they stand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_autoscaling_traffic_conditions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_autoscaling_traffic_conditions.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

from fetch_eks_conditions import fetch_url, key_rows, text
import vendored_sources

PAGE = "https://docs.aws.amazon.com/service-authorization/latest/reference/list_autoscaling.html"
IDENTIFIER = "https://docs.aws.amazon.com/autoscaling/ec2/APIReference/API_TrafficSourceIdentifier.html"
OPERATIONS = {
    "AttachTrafficSources": "https://docs.aws.amazon.com/autoscaling/ec2/APIReference/API_AttachTrafficSources.html",
    "DetachTrafficSources": "https://docs.aws.amazon.com/autoscaling/ec2/APIReference/API_DetachTrafficSources.html",
    "CreateAutoScalingGroup":
        "https://docs.aws.amazon.com/autoscaling/ec2/APIReference/API_CreateAutoScalingGroup.html",
}
PAGES = (PAGE, IDENTIFIER, *OPERATIONS.values())
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/autoscaling-traffic-condition-keys.json"
FIELDS = ("keys",)

KEY = "autoscaling:TrafficSourceIdentifiers"
KEY_RE = re.compile(r"^autoscaling:TrafficSourceIdentifiers$")
MEMBER = "TrafficSources"
PATH = "TrafficSources.*.Identifier"


def _actions_keys(page: str) -> dict[str, set[str]]:
    """Each action of the Actions table of the page, with the condition keys its own row gives."""
    found: dict[str, set[str]] = {}
    for row in re.findall(r"<tr>(.*?)</tr>", page, re.S):
        cells = re.findall(r"<t[dh][^>]*>(.*?)</t[dh]>", row, re.S)
        if len(cells) >= 4:
            keys = set(re.findall(r"autoscaling:[A-Za-z]+", text(cells[3])))
            if keys:
                found.setdefault(text(cells[0]), set()).update(keys)
    return found


def build(fetch) -> dict:
    page = fetch(PAGE)
    rows = dict(key_rows(page, KEY_RE, PAGE))
    if set(rows) != {KEY}:
        raise ValueError(f"{PAGE} gives no row for {KEY}: its layout changed")
    if not any(KEY in row and "ArrayOfString" in text(row) for row in re.findall(r"<tr>(.*?)</tr>", page, re.S)):
        raise ValueError(f"{PAGE} no longer gives {KEY} an ArrayOfString: its layout changed")

    actions = _actions_keys(page)
    for operation in OPERATIONS:
        if KEY not in actions.get(operation, set()):
            raise ValueError(f"{PAGE} gives {operation} no {KEY}: its layout changed")
        if not re.search(rf"{MEMBER}\.member\.N", text(fetch(OPERATIONS[operation]))):
            raise ValueError(f"{OPERATIONS[operation]} no longer gives the member {MEMBER}: its layout changed")

    identifier = text(fetch(IDENTIFIER))
    if not re.search(r"Identifier Identifies the traffic source\.", identifier):
        raise ValueError(f"{IDENTIFIER} no longer gives the Identifier member of a traffic source: its layout changed")

    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The Auto Scaling condition key the Service Authorization Reference gives the traffic sources of "
                    "AttachTrafficSources, DetachTrafficSources and CreateAutoScalingGroup, with the request member "
                    "its values are read from, the key's row of the reference's table of condition keys and the "
                    "operation pages that give the member, each copied as it stands.",
        },
        "keys": [{"key": KEY,
                  "request": {operation: {"paths": [PATH]} for operation in OPERATIONS},
                  "row": rows[KEY],
                  "member": PATH,
                  "sentence": "Identifies the traffic source."}],
    }


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside: what
    regen_request_condition_keys.py --verify asks of every condition source."""
    urls = PAGES
    return vendored_sources.stale(vendored, build(dict(zip(urls, pages)).__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, PAGES, FIELDS, fetch, build,
                                "the Service Authorization Reference and the Auto Scaling API reference",
                                "request-condition-keys-sync", lambda built: f"{len(built['keys'])} key")


if __name__ == "__main__":
    sys.exit(main())
