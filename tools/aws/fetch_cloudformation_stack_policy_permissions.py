#!/usr/bin/env python3
"""Vendor the action the AWS CloudFormation User Guide says giving an existing stack a policy needs into
tools/aws/sources/cloudformation-stack-policy-permissions.json, a source of the IAM authorized actions table.

The guide's page on stack policies says it of each way to give one:

    To add a policy to an existing stack, you must have permission to the CloudFormation SetStackPolicy action.
    To update protected resources, you must have permission to use the CloudFormation SetStackPolicy action.
    To modify the policy, you must have permission to use the SetStackPolicy action.

    https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/protect-stack-resources.html

This script copies each of those sentences as it stands, with what it is said of and the action it names. A page wording
any of them otherwise, or naming another action in one of them, is refused, so a reworded page fails rather than giving
a permission. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_cloudformation_stack_policy_permissions.py           # rewrite the vendored file
    python3 tools/aws/fetch_cloudformation_stack_policy_permissions.py --verify  # online: the file still says it
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_ses_override_permissions import paragraphs, sentences
from vendored_sources import fetch_url

PAGE = "https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/protect-stack-resources.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/cloudformation-stack-policy-permissions.json"
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
# What the page says, the fields a refresh compares; the date it was read on is no change.
FIELDS = ("requirements",)

PERMISSION_RE = re.compile(r"^To (?P<purpose>[a-z][a-z ]+), you must have permission to (?:use )?the "
                           r"(?:CloudFormation )?(?P<action>[A-Z][A-Za-z]+) action\.$")
# What the page says needs the permission: giving a stack that is there a policy, replacing it, and overriding it.
PURPOSES = ("add a policy to an existing stack", "modify the policy", "update protected resources")


def requirements(page: str) -> list[dict]:
    """Each sentence naming the action one of the ways to give a stack a policy needs."""
    found = [{"purpose": match.group("purpose"), "action": f"cloudformation:{match.group('action')}",
              "sentence": sentence}
             for _, paragraph in paragraphs(page) for sentence in sentences(paragraph)
             for match in [PERMISSION_RE.match(sentence)] if match]
    if sorted(each["purpose"] for each in found) != sorted(PURPOSES) or len({each["action"] for each in found}) != 1:
        raise ValueError(f"{PAGE} names the permission of {[(each['purpose'], each['action']) for each in found]}, not "
                         f"one action for each of {list(PURPOSES)}: its wording changed")
    return sorted(found, key=lambda each: each["purpose"])


def build(fetch) -> dict:
    page = fetch(PAGE)
    return {
        "_source": {
            "page": PAGE,
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The sentences of the AWS CloudFormation User Guide's page on stack policies naming the action "
                    "that giving an existing stack a policy, replacing it and overriding it for one update need, each "
                    "copied as it stands.",
        },
        "requirements": requirements(page),
    }


def stale(vendored: dict, fetch=fetch_url) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(fetch), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, (PAGE,), FIELDS, fetch, build,
                                "the AWS CloudFormation User Guide", "iam-authorized-actions-sync",
                                lambda built: f"{len(built['requirements'])} sentences on the permission")


if __name__ == "__main__":
    sys.exit(main())
