#!/usr/bin/env python3
"""Vendor which of the actions CloudFormation's resource schemas list change something, as AWS's Service Reference
says it, into tools/aws/sources/iam-action-levels.json, a source of the CloudFormation handler request table.

A resource schema lists every action a handler may need: the reads beside the call that makes the resource, a service
linked role's creation, the tagging of what it made. The Service Reference says of each action what it does:

    "Annotations": {"Properties": {"IsList": false, "IsPermissionManagement": false, "IsTaggingOnly": false,
                                   "IsWrite": true}}

    https://servicereference.us-east-1.amazonaws.com/            (the index of services)
    https://servicereference.us-east-1.amazonaws.com/v1/<svc>/<svc>.json

For each action listed by a handler in src/main/resources/aws/cfn-handler-permissions.json, letter case aside as IAM
reads one, the file has it under its namespace, in the Service Reference's spelling:

- `writes`: the actions that write or manage permissions and do more than tag;
- `tagging`: the ones that only tag;
- `permissions`: of the first, the ones that manage permissions, which say who may use a resource;
- `unknown`: the listed names the Service Reference has no action of, such as `es:UpdateDomain`, in lowercase.

An action that only reads is in none. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_iam_action_levels.py           # rewrite the vendored file
    python3 tools/aws/fetch_iam_action_levels.py --verify  # online: the file still says what the reference does
"""
from __future__ import annotations

import json
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url
from regen_cfn_handler_permissions import OUTPUT as PERMISSIONS

INDEX = "https://servicereference.us-east-1.amazonaws.com/"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/iam-action-levels.json"
# What --verify compares, the file's date aside.
FIELDS = ("writes", "tagging", "permissions", "unknown")
PROPERTIES = {"IsWrite", "IsPermissionManagement", "IsTaggingOnly"}


def listed_actions(permissions: dict) -> dict[str, set[str]]:
    """The names of the actions the handlers list, by namespace, in lowercase."""
    listed: dict[str, set[str]] = {}
    for entry in permissions["types"].values():
        for actions in entry["handlers"].values():
            for action in actions:
                namespace, name = action.lower().split(":", 1)
                listed.setdefault(namespace, set()).add(name)
    return listed


def read_all(fetch, listed: dict[str, set[str]]) -> dict[str, str]:
    """The index of services and the document of each a handler lists an action of, by URL."""
    read = {INDEX: fetch(INDEX)}
    for namespace, url in documents(read[INDEX]).items():
        if namespace in listed:
            read[url] = fetch(url)
    return read


def documents(index: str) -> dict[str, str]:
    """The URL of each service's document, by its namespace."""
    entries = json.loads(index)
    if not isinstance(entries, list) or not entries:
        raise ValueError(f"{INDEX} lists no services")
    return {entry["service"]: entry["url"] for entry in entries}


def level(namespace: str, action: dict) -> str | None:
    """The field an action belongs in, or None for one that only reads."""
    properties = action.get("Annotations", {}).get("Properties", {})
    if not PROPERTIES <= set(properties):
        raise ValueError(f"the Service Reference does not say what {namespace}:{action['Name']} does")
    if properties["IsTaggingOnly"]:
        return "tagging"
    return "writes" if properties["IsWrite"] or properties["IsPermissionManagement"] else None


def build(page, listed: dict[str, set[str]]) -> dict:
    found: dict[str, dict[str, list[str]]] = {field: {} for field in FIELDS}
    urls = documents(page(INDEX))
    for namespace, names in sorted(listed.items()):
        actions = json.loads(page(urls[namespace]))["Actions"] if namespace in urls else []
        unknown = {name for name in names if "*" not in name} - {action["Name"].lower() for action in actions}
        if unknown:
            found["unknown"][namespace] = sorted(unknown)
        for action in sorted(actions, key=lambda each: each["Name"]):
            if action["Name"].lower() in names:
                field = level(namespace, action)
                if field:
                    found[field].setdefault(namespace, []).append(action["Name"])
                if field == "writes" and action["Annotations"]["Properties"]["IsPermissionManagement"]:
                    found["permissions"].setdefault(namespace, []).append(action["Name"])
    return {
        "_source": {
            "reference": INDEX,
            "permissions": str(PERMISSIONS.relative_to(REPO_ROOT)),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Of the actions CloudFormation's resource schemas list for a handler, those the Service Reference "
                    "says write or manage permissions ('writes'), of these the ones that manage permissions "
                    "('permissions'), those that only tag ('tagging') and those it has no action of ('unknown'), by "
                    "namespace.",
        },
        **found,
    }


def main(argv: list[str] | None = None, fetch=fetch_url, permissions: Path = PERMISSIONS) -> int:
    listed = listed_actions(json.loads(permissions.read_text(encoding="utf-8")))
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, lambda fetch_text: read_all(fetch_text, listed),
                                FIELDS, fetch, lambda page: build(page, listed), "AWS's Service Reference",
                                "cfn-handler-requests-sync",
                                lambda built: f"{sum(map(len, built['writes'].values()))} writing actions, "
                                              f"{sum(map(len, built['tagging'].values()))} tagging actions", rows=True)


if __name__ == "__main__":
    sys.exit(main())
