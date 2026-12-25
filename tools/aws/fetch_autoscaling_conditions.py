#!/usr/bin/env python3
"""Vendor which request member carries each Amazon EC2 Auto Scaling metadata condition key into
tools/aws/sources/autoscaling-condition-keys.json, a source of the request condition key table.

The Service Authorization Reference's table of condition keys defines the keys
`autoscaling:MetadataHttpTokens`, `autoscaling:MetadataHttpEndpoint` and `autoscaling:MetadataHttpPutResponseHopLimit`
and what each filters, and its table of actions names CreateLaunchConfiguration among the actions they are checked on:

    autoscaling:MetadataHttpTokens  Filters access based on whether tokens are required when calling the instance
                                    metadata service (optional or required)

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_autoscaling.html

Neither page names the request member. The CreateLaunchConfiguration page gives its `MetadataOptions` member as an
InstanceMetadataOptions object, and that page gives its members `HttpTokens`, `HttpEndpoint` and
`HttpPutResponseHopLimit`, which are the members the three keys stand for: the key's name past `MetadataHttp` is the
member's name past `Http`. This script checks each of those facts on the pages and copies the rows it relies on, as
they stand. The reference's row for UpdateAutoScalingGroup gives none of the three keys, so it is not read.

Run from anywhere in the repo:
    python3 tools/aws/fetch_autoscaling_conditions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_autoscaling_conditions.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

from fetch_eks_conditions import fetch_url, key_rows, text
import vendored_sources

PAGE = "https://docs.aws.amazon.com/service-authorization/latest/reference/list_autoscaling.html"
CREATE = "https://docs.aws.amazon.com/autoscaling/ec2/APIReference/API_CreateLaunchConfiguration.html"
METADATA = "https://docs.aws.amazon.com/autoscaling/ec2/APIReference/API_InstanceMetadataOptions.html"
PAGES = (PAGE, CREATE, METADATA)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/autoscaling-condition-keys.json"
FIELDS = ("keys",)

ACTION = "CreateLaunchConfiguration"
KEY_RE = re.compile(r"^autoscaling:MetadataHttp(?:Tokens|Endpoint|PutResponseHopLimit)$")
MEMBERS = ("HttpTokens", "HttpEndpoint", "HttpPutResponseHopLimit")


def _actions_keys(page: str, action: str) -> set[str]:
    """The condition keys the Actions table of the page gives the action, in its own row."""
    # The operations table names the action too, with no keys of its own, so only the rows that give keys count.
    found = set()
    for row in re.findall(r"<tr>(.*?)</tr>", page, re.S):
        cells = re.findall(r"<t[dh][^>]*>(.*?)</t[dh]>", row, re.S)
        if len(cells) >= 4 and text(cells[0]) == action:
            found |= set(re.findall(r"autoscaling:[A-Za-z]+", text(cells[3])))
    if not found:
        raise ValueError(f"{PAGE} gives no keys for {action} in its table of actions: its layout changed")
    return found


def build(fetch) -> dict:
    page = fetch(PAGE)
    rows = {key: row for key, row in key_rows(page, KEY_RE, PAGE)}
    if set(rows) != {f"autoscaling:MetadataHttp{name}" for name in ("Tokens", "Endpoint", "PutResponseHopLimit")}:
        raise ValueError(f"{PAGE} gives the metadata keys {sorted(rows)}, not the three it has: its layout changed")
    granted = {key for key in _actions_keys(page, ACTION) if KEY_RE.match(key)}
    if granted != set(rows):
        raise ValueError(f"{PAGE} gives {ACTION} the keys {sorted(granted)}: not the three metadata keys")

    create, metadata = fetch(CREATE), fetch(METADATA)
    option = re.search(r"MetadataOptions .{0,400}?Type: InstanceMetadataOptions object", text(create))
    if not option:
        raise ValueError(f"{CREATE} no longer gives MetadataOptions as an InstanceMetadataOptions object")
    documented = text(metadata)
    for member in MEMBERS:
        if not re.search(rf"\b{member} [A-Z]", documented):
            raise ValueError(f"{METADATA} no longer gives {member}: its layout changed")

    keys = []
    for key, row in sorted(rows.items()):
        member = key.removeprefix("autoscaling:MetadataHttp")
        keys.append({"key": key, "request": {ACTION: {"paths": [f"MetadataOptions.Http{member}"]}}, "row": row,
                     "member": f"MetadataOptions.Http{member}",
                     "sentence": option.group(0)})
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each Auto Scaling metadata condition key the Service Authorization Reference gives "
                    "CreateLaunchConfiguration, with the request member of its InstanceMetadataOptions it stands "
                    "for, the key's row of the reference's table of condition keys and the sentence of the "
                    "CreateLaunchConfiguration page that names that object, each copied as it stands.",
        },
        "keys": keys,
    }


def stale(vendored: dict, page: str, create: str, metadata: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside: what
    regen_request_condition_keys.py --verify asks of every condition source."""
    return vendored_sources.stale(vendored, build({PAGE: page, CREATE: create, METADATA: metadata}.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, PAGES, FIELDS, fetch, build,
                                "the Service Authorization Reference and the Auto Scaling API reference",
                                "request-condition-keys-sync", lambda built: f"{len(built['keys'])} keys")


if __name__ == "__main__":
    sys.exit(main())
