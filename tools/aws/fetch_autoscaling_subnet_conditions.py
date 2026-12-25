#!/usr/bin/env python3
"""Vendor the request member the Amazon EC2 Auto Scaling condition key `autoscaling:VPCZoneIdentifiers` is read from, and
the separator it is split on, into tools/aws/sources/autoscaling-subnet-condition-keys.json, a source of the request
condition key table.

The Service Authorization Reference's table of condition keys defines the key as "Filters access based on the identifier
of a VPC zone", an ArrayOfString, and its table of actions names CreateAutoScalingGroup and UpdateAutoScalingGroup among
the actions it is checked on. The operation pages give the member `VPCZoneIdentifier` as "A comma-separated list of subnet
IDs", a string holding the list. The key holds each subnet, so the request's string is split on the comma, each part
stripped of the spaces around it.

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_autoscaling.html
    https://docs.aws.amazon.com/autoscaling/ec2/APIReference/API_CreateAutoScalingGroup.html
    https://docs.aws.amazon.com/autoscaling/ec2/APIReference/API_UpdateAutoScalingGroup.html

This script checks each of those facts on the pages and copies the rows it relies on, as they stand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_autoscaling_subnet_conditions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_autoscaling_subnet_conditions.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

from fetch_eks_conditions import fetch_url, key_rows, text
import vendored_sources

PAGE = "https://docs.aws.amazon.com/service-authorization/latest/reference/list_autoscaling.html"
OPERATIONS = {
    "CreateAutoScalingGroup":
        "https://docs.aws.amazon.com/autoscaling/ec2/APIReference/API_CreateAutoScalingGroup.html",
    "UpdateAutoScalingGroup":
        "https://docs.aws.amazon.com/autoscaling/ec2/APIReference/API_UpdateAutoScalingGroup.html",
}
PAGES = (PAGE, *OPERATIONS.values())
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/autoscaling-subnet-condition-keys.json"
FIELDS = ("keys",)

KEY = "autoscaling:VPCZoneIdentifiers"
KEY_RE = re.compile(r"^autoscaling:VPCZoneIdentifiers$")
MEMBER = "VPCZoneIdentifier"
SEPARATOR = ","
SAID = re.compile(r"VPCZoneIdentifier A comma-separated list of subnet IDs [^.]*\.")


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
    for operation, url in OPERATIONS.items():
        if KEY not in actions.get(operation, set()):
            raise ValueError(f"{PAGE} gives {operation} no {KEY}: its layout changed")
        if not SAID.search(text(fetch(url))):
            raise ValueError(f"{url} no longer documents {MEMBER} as a comma-separated list: its layout changed")

    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The Auto Scaling condition key the Service Authorization Reference gives the subnets of "
                    "CreateAutoScalingGroup and UpdateAutoScalingGroup, with the string request member it is read "
                    "from and the separator that member's documented value is a list on, the key's row of the "
                    "reference's table of condition keys and the operations' sentences that give the member, each "
                    "copied as it stands.",
        },
        "keys": [{"key": KEY,
                  "request": {operation: {"paths": [MEMBER], "separator": SEPARATOR} for operation in OPERATIONS},
                  "row": rows[KEY],
                  "member": MEMBER,
                  "sentence": "A comma-separated list of subnet IDs"}],
    }


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside: what
    regen_request_condition_keys.py --verify asks of every condition source."""
    return vendored_sources.stale(vendored, build(dict(zip(PAGES, pages)).__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, PAGES, FIELDS, fetch, build,
                                "the Service Authorization Reference and the Auto Scaling API reference",
                                "request-condition-keys-sync", lambda built: f"{len(built['keys'])} key")


if __name__ == "__main__":
    sys.exit(main())
