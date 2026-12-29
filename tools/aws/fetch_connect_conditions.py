#!/usr/bin/env python3
"""Vendor how Amazon Connect's condition keys of an instance are read into
tools/aws/sources/connect-condition-keys.json, a source of the request condition keys table.

The Amazon Connect administrator guide denies every action on an instance by `connect:instanceId`, whose value there is
the instance's ID:

    https://docs.aws.amazon.com/connect/latest/adminguide/security_iam_resource-level-policy-examples.html

The Service Reference lists the key on each action within an instance, and each request names the instance in a member of
the key's own name, `InstanceId`, which is where the key is read (`named_member`). Amazon Connect takes the ARN of an
instance there too, in which "you can find the instance ID", so the key is read as the ID the ARN ends in (`form`).

`connect:StorageResourceType` "filters access by restricting the storage resource type of the Amazon Connect instance
storage configuration": the `ResourceType` of a request on one.

A page saying any of it in other words, listing the second key on other actions, or a member botocore does not have,
fails the run. Nothing in the output is written by hand; regen_request_condition_keys.py reads it.

Run from anywhere in the repo:
    python3 tools/aws/fetch_connect_conditions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_connect_conditions.py --verify  # online: the file still says what they do
"""
from __future__ import annotations

import json
import re
import sys
from collections.abc import Callable, Mapping
from datetime import datetime, timezone
from pathlib import Path

import http_fetch
import vendored_sources
from fetch_eks_conditions import key_rows, text
from fetch_elasticache_conditions import listed, member_shape
from fetch_elasticloadbalancing_conditions import documented
from regen_partitions import resolve_botocore_data
from regen_query_services import latest_model_dir, load_model

REPO_ROOT = Path(__file__).resolve().parents[2]
GUIDE = "https://docs.aws.amazon.com/connect/latest/adminguide/security_iam_resource-level-policy-examples.html"
KEYS_PAGE = "https://docs.aws.amazon.com/service-authorization/latest/reference/list_amazonconnect.html"
REFERENCE = "https://servicereference.us-east-1.amazonaws.com/v1/connect/connect.json"
PAGES = (GUIDE, KEYS_PAGE, REFERENCE)
OUTPUT = REPO_ROOT / "tools/aws/sources/connect-condition-keys.json"
# What --verify compares, the file's date aside.
FIELDS = ("keys", "says")
INSTANCE, STORAGE = "connect:InstanceId", "connect:StorageResourceType"
SAYS = ("The following sample policy denies all connect actions for the instance with instanceId",
        '"connect:instanceId": "')
ROWS = {INSTANCE: "Filters access by restricting federation into specified Amazon Connect instances",
        STORAGE: "Filters access by restricting the storage resource type of the Amazon Connect instance storage "
                 "configuration"}
ID_WORDS = "You can find the instance ID in the Amazon Resource Name (ARN) of the instance."
STORAGE_WORDS = "A valid resource type."
CONFIGS = ("AssociateInstanceStorageConfig", "DescribeInstanceStorageConfig", "DisassociateInstanceStorageConfig",
           "UpdateInstanceStorageConfig")


def fetch_url(url: str) -> str:
    return vendored_sources.fetch_url(url)


def build(fetch: Callable[[str], str], model: Mapping | None = None) -> dict:
    said = text(fetch(GUIDE))
    if missing := [sentence for sentence in SAYS if sentence not in said]:
        raise ValueError(f"{GUIDE} no longer says \"{missing[0]}\"")
    rows = dict(key_rows(fetch(KEYS_PAGE), re.compile(r"^connect:\S+$"), KEYS_PAGE))
    if changed := {key: rows.get(key) for key, row in ROWS.items() if rows.get(key) != row}:
        raise ValueError(f"{KEYS_PAGE} says other words of a key: {changed}")
    reference = json.loads(fetch(REFERENCE))
    if (operations := listed(STORAGE, reference)) != list(CONFIGS):
        raise ValueError(f"the Service Reference lists {STORAGE} on {operations}, not on {list(CONFIGS)}")
    model = model or load_model(latest_model_dir(resolve_botocore_data(None)[0], "connect"))
    for operation in CONFIGS:
        for member, words in (("InstanceId", ID_WORDS), ("ResourceType", STORAGE_WORDS)):
            if member_shape(model, operation, member) is None:
                raise ValueError(f"botocore's {operation} has no {member}")
            if words not in documented(model, operation, member):
                raise ValueError(f"botocore's {operation} no longer says \"{words}\" of its {member}")
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each key with how the value of its member is read (`form`: `arnId`, the ID an ARN ends in, where the "
                    "request gives one) or the member of each operation's request that holds it (`request`); `says`: what "
                    "the administrator guide says.",
        },
        "says": {GUIDE: list(SAYS)},
        "keys": [{"key": INSTANCE, "row": ROWS[INSTANCE], "words": ID_WORDS, "form": "arnId"},
                 {"key": STORAGE, "row": ROWS[STORAGE], "words": STORAGE_WORDS,
                  "request": {operation: {"paths": ["ResourceType"]} for operation in CONFIGS}}],
    }


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the pages, in the order of `PAGES`, and botocore now give something other than the vendored file."""
    return vendored_sources.stale(vendored, build(dict(zip(PAGES, pages, strict=True)).__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch: Callable[[str], str] = vendored_sources.fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, PAGES, FIELDS, fetch, build,
                                "the Amazon Connect administrator guide and the Service Reference",
                                "request-condition-keys-sync", lambda built: f"{len(built['keys'])} keys")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
