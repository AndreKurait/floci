#!/usr/bin/env python3
"""Vendor what the Amazon Bedrock user guide says whoever makes or uses a guardrail encrypted with a customer managed
key needs of AWS KMS, into tools/aws/sources/bedrock-kms-permissions.json, a source of the IAM tables.

The Service Reference lists Bedrock's own actions alone for its operations. The guide's page on a guardrail's key gives
an identity-based policy each to those who create and manage guardrails and to those who use one, and a key policy with
the same permissions for both.

    https://docs.aws.amazon.com/bedrock/latest/userguide/guardrails-permissions-kms.html

This script copies the sentence that leads each identity-based policy with the policy's actions, and the sentence on the
kind of key a guardrail takes. A page in any other form is refused, so a reworded one fails rather than dropping a
permission. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_bedrock_kms_permissions.py           # rewrite the vendored file from the page
    python3 tools/aws/fetch_bedrock_kms_permissions.py --verify  # online: the file still says what it does
"""
from __future__ import annotations

import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import http_fetch
import vendored_sources
from fetch_aps_kms_permissions import blocks, fetch_url, one, section, sentences

PAGE = "https://docs.aws.amazon.com/bedrock/latest/userguide/guardrails-permissions-kms.html"
SECTION = "guardrails-permissions-kms"
SOURCES = (PAGE,)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/bedrock-kms-permissions.json"
# What --verify compares, the file's date aside.
FIELDS = ("symmetric", "creators", "users")

SYMMETRIC_RE = re.compile(r"^In these situations, make sure to create a symmetric encryption key\.$")
CREATORS_RE = re.compile(r"^Attach the following identity-based policy to a role to allow it to create and manage "
                         r"guardrails\.$")
USERS_RE = re.compile(r"^Attach the following identity-based policy to a role to allow it to use the guardrail you "
                      r"encrypted during model inference or while invoking an agent\.$")
ITEM_RE = re.compile(r"<p\b[^>]*>")
KEY_ARN_RE = re.compile(r"arn:aws:kms:[a-z0-9-]+:\d{12}:key/key-id")


def identity_policy(fragment: str, pattern: re.Pattern, what: str) -> dict:
    """The sentence leading the policy for `what`, and the actions its one statement allows on the guardrail's key."""
    sentence = one(fragment, pattern, what, PAGE)[1]
    (item,) = [item for item in ITEM_RE.split(fragment) if sentence in sentences(f"<p>{item}")]
    found = blocks(item)
    statements = json.loads(found[0]).get("Statement", []) if len(found) == 1 else []
    statement = statements[0] if len(statements) == 1 else {}
    actions = statement.get("Action")
    if not isinstance(actions, list) or not actions or KEY_ARN_RE.fullmatch(str(statement.get("Resource"))) is None \
            or {**statement, "Sid": "", "Resource": ""} != {"Sid": "", "Effect": "Allow", "Action": actions,
                                                            "Resource": ""}:
        raise ValueError(f"{PAGE} gives {found} for {what}, not one policy whose one statement allows its actions on "
                         f"the key: its form changed")
    return {"sentence": sentence, "actions": actions}


def key_policy_actions(fragment: str) -> list[list[str]]:
    """The actions each statement of the page's key policy, the one naming principals, allows."""
    found = [policy for policy in map(json.loads, blocks(fragment))
             if any("Principal" in statement for statement in policy["Statement"])]
    if len(found) != 1:
        raise ValueError(f"{PAGE} gives {len(found)} key policies for a guardrail, not one: its form changed")
    return [actions if isinstance(actions := statement["Action"], list) else [actions]
            for statement in found[0]["Statement"]]


def build(fetch) -> dict:
    fragment = section(fetch(PAGE), SECTION, PAGE)
    creators = identity_policy(fragment, CREATORS_RE, "whoever creates and manages guardrails")
    users = identity_policy(fragment, USERS_RE, "whoever uses a guardrail")
    granted = key_policy_actions(fragment)
    if [sorted(actions) for actions in granted] != [sorted(creators["actions"]), sorted(users["actions"])]:
        raise ValueError(f"{PAGE} has the key policy allow {granted}, and the identity-based policies "
                         f"{creators['actions']} and {users['actions']}: read it again")
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The Amazon Bedrock user guide's AWS KMS permissions of whoever creates and manages, and of "
                    "whoever uses, a guardrail encrypted with a customer managed key, and the kind of key it takes.",
        },
        "symmetric": one(fragment, SYMMETRIC_RE, "the kind of key a guardrail takes", PAGE)[1],
        "creators": creators,
        "users": users,
    }


def fetch_all(fetch=fetch_url) -> tuple[str, ...]:
    """The guide's page, as `stale` takes it."""
    return tuple(fetch(page) for page in SOURCES)


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(dict(zip(SOURCES, pages, strict=True)).__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the Amazon Bedrock user guide", "iam-authorized-actions-sync",
                                lambda built: f"{len(built['creators']['actions'])} actions required")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
