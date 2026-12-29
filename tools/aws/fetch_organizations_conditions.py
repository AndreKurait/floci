#!/usr/bin/env python3
"""Vendor what holds the type of the policy a request to AWS Organizations is on into
tools/aws/sources/organizations-condition-keys.json, a source of the request condition keys table.

The Organizations user guide has `organizations:PolicyType` "restrict the Organizations policy-related API operations to
work on only Organizations policies of the specified type": "if the user performs an operation that takes a policy
argument, the operation is allowed only if the specified policy is a tagging policy".

    https://docs.aws.amazon.com/organizations/latest/userguide/orgs_permissions_overview.html

The Service Reference lists the key on seventeen actions. The request of some of them says the type itself, under one of
three names: the `Type` of the policy to create, the `Filter` of the policies to list, and the `PolicyType` to enable,
disable or describe (`request`). That of the others names a policy by its ID, whose own type the key holds then
(`namedRecord`): the `PolicyId`, or, on tags, a `ResourceId` that may name an account, a root or an organizational unit
as well, which has no type. Organizations refuses a request that names a policy the organization does not have
(`refused`).

A page saying any of it in other words, listing the key on other actions, or a member botocore does not have, fails the
run. Nothing in the output is written by hand; regen_request_condition_keys.py reads it.

Run from anywhere in the repo:
    python3 tools/aws/fetch_organizations_conditions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_organizations_conditions.py --verify  # online: the file still says what they do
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
GUIDE = "https://docs.aws.amazon.com/organizations/latest/userguide/orgs_permissions_overview.html"
KEYS_PAGE = "https://docs.aws.amazon.com/service-authorization/latest/reference/list_awsorganizations.html"
REFERENCE = "https://servicereference.us-east-1.amazonaws.com/v1/organizations/organizations.json"
PAGES = (GUIDE, KEYS_PAGE, REFERENCE)
OUTPUT = REPO_ROOT / "tools/aws/sources/organizations-condition-keys.json"
# What --verify compares, the file's date aside.
FIELDS = ("keys", "says")
KEY = "organizations:PolicyType"
SAYS = ("You can use this condition key to restrict the Organizations policy-related API operations to work on only "
        "Organizations policies of the specified type.",
        "However, if the user performs an operation that takes a policy argument, the operation is allowed only if the "
        "specified policy is a tagging policy.")
ROW = "Filters access by the specified policy type names"
# The member of each operation's request that says the type, with botocore's words on it.
REQUEST = {
    "CreatePolicy": ("Type", "The type of policy to create."),
    "DescribeEffectivePolicy": ("PolicyType", "The type of policy that you want information about."),
    "DisablePolicyType": ("PolicyType", "The policy type that you want to disable in this root."),
    "EnablePolicyType": ("PolicyType", "The policy type that you want to enable."),
    "ListAccountsWithInvalidEffectivePolicy": ("PolicyType", "The type of policy that you want information about."),
    "ListEffectivePolicyValidationErrors": ("PolicyType", "The type of policy that you want information about."),
    "ListPolicies": ("Filter", "Specifies the type of policy that you want to include in the response."),
    "ListPoliciesForTarget": ("Filter", "The type of policy that you want to include in the returned list."),
}
# The member that names the policy, or on tags the resource, by its ID, with botocore's words on it.
POLICY_ID = 'The regex pattern for a policy ID string requires "p-" followed by'
TAGGED = "Policy – specify the policy ID that begins with p-"
NAMED = {
    **dict.fromkeys(("AttachPolicy", "DeletePolicy", "DescribePolicy", "DetachPolicy", "ListTargetsForPolicy",
                     "UpdatePolicy"), ("PolicyId", POLICY_ID)),
    **dict.fromkeys(("ListTagsForResource", "TagResource", "UntagResource"), ("ResourceId", TAGGED)),
}
HELD, HELD_WORDS = "Type", "The type of policy."


def fetch_url(url: str) -> str:
    return vendored_sources.fetch_url(url)


def build(fetch: Callable[[str], str], model: Mapping | None = None) -> dict:
    said = text(fetch(GUIDE))
    if missing := [sentence for sentence in SAYS if sentence not in said]:
        raise ValueError(f"{GUIDE} no longer says \"{missing[0]}\"")
    row = dict(key_rows(fetch(KEYS_PAGE), re.compile(r"^organizations:\S+$"), KEYS_PAGE)).get(KEY)
    if row != ROW:
        raise ValueError(f"{KEYS_PAGE} says other words of {KEY}: {row}")
    operations = listed(KEY, json.loads(fetch(REFERENCE)))
    if operations != sorted(REQUEST | NAMED):
        raise ValueError(f"the Service Reference lists {KEY} on {operations}, not on {sorted(REQUEST | NAMED)}")
    model = model or load_model(latest_model_dir(resolve_botocore_data(None)[0], "organizations"))
    for operation, (member, words) in sorted((REQUEST | NAMED).items()):
        if member_shape(model, operation, member) is None:
            raise ValueError(f"botocore's {operation} has no {member}, which {KEY} is read from")
        if words not in documented(model, operation, member):
            raise ValueError(f"botocore's {operation} no longer says \"{words}\" of its {member}")
    held = model["shapes"]["PolicySummary"]["members"].get(HELD, {})
    if HELD_WORDS not in text(held.get("documentation", "")):
        raise ValueError(f"botocore's PolicySummary no longer says \"{HELD_WORDS}\" of its {HELD}")
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The key with the member of each operation's request that says the type of the policies it is on "
                    "(`request`), and, on the operations whose request names one policy, the member naming it "
                    "(`namedRecord`: `names`), the member of the policy that is read (`member`) and that Organizations "
                    "refuses a request naming none it has (`refused`); `says`: what the user guide says of the key.",
        },
        "says": {GUIDE: list(SAYS)},
        "keys": [
            {"key": KEY, "row": ROW, "request": {operation: {"paths": [member]}
                                                 for operation, (member, _) in sorted(REQUEST.items())}},
            {"key": KEY, "namedRecord": {"names": {operation: member for operation, (member, _) in sorted(NAMED.items())},
                                         "type": "policy", "member": HELD, "vpc": False, "refused": True},
             "words": HELD_WORDS},
        ],
    }


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the pages, in the order of `PAGES`, and botocore now give something other than the vendored file."""
    return vendored_sources.stale(vendored, build(dict(zip(PAGES, pages, strict=True)).__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch: Callable[[str], str] = vendored_sources.fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, PAGES, FIELDS, fetch, build,
                                "the Organizations user guide and the Service Reference", "request-condition-keys-sync",
                                lambda built: f"{len(built['keys'])} readings of a key")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
