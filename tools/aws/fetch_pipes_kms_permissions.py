#!/usr/bin/env python3
"""Vendor what the Amazon EventBridge user guide says of a pipe encrypted with a customer managed AWS KMS key into
tools/aws/sources/pipes-kms-permissions.json, a source of the IAM tables.

Neither the Service Reference nor botocore says so. The guide's page on encrypting pipes does, in its section on the key
policy: "The following example key policy provides the required permissions for a pipe:", with the list of those
permissions and the policy. The policy's one principal is the pipe's execution role, and it holds the requests that take
an encryption context to one pair, whose value is the ARN of the pipe.

    https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-encryption-pipes-cmkey.html

This script copies the sentence, the actions of the list, the role's name in the policy, and the key and the resource
type of the pair. A page in any other form is refused, so a reworded one fails rather than dropping a permission.
Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_pipes_kms_permissions.py           # rewrite the vendored file from the page
    python3 tools/aws/fetch_pipes_kms_permissions.py --verify  # online: the file still says what it does
"""
from __future__ import annotations

import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import http_fetch
import vendored_sources
from fetch_aps_kms_permissions import blocks, fetch_url, inline_text, one, section

PAGE = "https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-encryption-pipes-cmkey.html"
SECTION = "eb-encryption-key-policy-pipe"
SOURCES = (PAGE,)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/pipes-kms-permissions.json"
# What --verify compares, the file's date aside.
FIELDS = ("required", "role", "context")

REQUIRED_RE = re.compile(r"^The following example key policy provides the required permissions for a pipe:$")
ITEM_RE = re.compile(r"<li\b[^>]*>(.*?)</li>", re.S)
ACTION_RE = re.compile(r"^kms:[A-Z]\w+$")
# The second statement's example ARN has a letter too many.
ROLE_RE = re.compile(r"^arn:aws:iam::\d{12}:role/(?P<role>pipe-execution-role)e?$")
CONTEXT_PREFIX = "kms:EncryptionContext:"
CONTEXT_KEYS = "kms:EncryptionContextKeys"
ARN_RE = re.compile(r"^arn:aws:(?P<service>[a-z]+):[\w-]+:\d{12}:(?P<type>[a-z]+)/")


def policy(fragment: str) -> tuple[dict[str, dict], str]:
    """The condition of each action the example key policy allows, and the name of the role it allows them."""
    found = blocks(fragment)
    if len(found) != 1:
        raise ValueError(f"{PAGE} gives {len(found)} key policies for a pipe, not one: its layout changed")
    allowed, roles = {}, set()
    for statement in json.loads(found[0])["Statement"]:
        principal = statement.get("Principal")
        named = ROLE_RE.match(principal["AWS"]) if isinstance(principal, dict) and list(principal) == ["AWS"] else None
        if statement.get("Effect") != "Allow" or named is None:
            raise ValueError(f"{PAGE} gives the key policy of a pipe a statement for {principal}, not one that allows "
                             f"the pipe's execution role: its wording changed")
        roles.add(named.group("role"))
        allowed.update({action: statement.get("Condition", {}) for action in statement["Action"]})
    return allowed, roles.pop()


def context(conditions: dict) -> dict:
    """The pair a condition of the key policy holds the encryption context to: its key and whose ARN it holds."""
    pairs = {key: value for operator in conditions.values() for key, value in operator.items()
             if key.startswith(CONTEXT_PREFIX)}
    keys = conditions.get("ForAnyValue:StringEquals", {}).get(CONTEXT_KEYS)
    arn = ARN_RE.match(str(next(iter(pairs.values()), "")))
    if len(pairs) != 1 or keys != [next(iter(pairs)).removeprefix(CONTEXT_PREFIX)] or arn is None:
        raise ValueError(f"{PAGE} holds the encryption context of a pipe to {conditions}, not to one ARN under its "
                         f"key: its wording changed")
    return {"key": keys[0], "service": arn.group("service"), "resource": arn.group("type")}


def build(fetch) -> dict:
    fragment = section(fetch(PAGE), SECTION, PAGE)
    _, sentence = one(fragment, REQUIRED_RE, "what a pipe requires of its key", PAGE)
    actions = [inline_text(item) for item in ITEM_RE.findall(fragment)]
    allowed, role = policy(fragment)
    if not actions or not all(map(ACTION_RE.match, actions)) or sorted(actions) != sorted(allowed):
        raise ValueError(f"{PAGE} lists {actions} as required, and its key policy allows {sorted(allowed)}: its "
                         f"wording changed")
    limited = {action: conditions for action, conditions in allowed.items() if conditions}
    pairs = [context(conditions) for conditions in limited.values()]
    if not pairs or any(pair != pairs[0] for pair in pairs):
        raise ValueError(f"{PAGE} gives the encryption context of a pipe as {pairs}, not as one pair")
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The Amazon EventBridge user guide's list of the permissions a pipe requires on its customer "
                    "managed key, the role its example key policy allows them, and the pair of the encryption context "
                    "that policy holds some of them to.",
        },
        "required": {"sentence": sentence, "actions": actions},
        "role": role,
        "context": {**pairs[0], "actions": sorted(limited)},
    }


def fetch_all(fetch=fetch_url) -> tuple[str, ...]:
    """The guide's page, as `stale` takes it."""
    return tuple(fetch(page) for page in SOURCES)


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(dict(zip(SOURCES, pages, strict=True)).__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the Amazon EventBridge user guide", "iam-authorized-actions-sync",
                                lambda built: f"{len(built['required']['actions'])} actions required")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
