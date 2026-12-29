#!/usr/bin/env python3
"""Vendor what the Amazon Aurora DSQL user guide says of a cluster encrypted with a customer managed AWS KMS key into
tools/aws/sources/dsql-kms-permissions.json, a source of the IAM tables.

Neither the Service Reference nor botocore says so. The guide's page on data encryption does:

- in its section on the key policy: that whoever selects the key for a cluster "must have the permissions on the AWS KMS
  key that Aurora DSQL requires", in the key's policy or an IAM policy, and the list of those permissions;
- in its section on the encryption context: the one pair of the requests to AWS KMS, its key and what it holds.

    https://docs.aws.amazon.com/aurora-dsql/latest/userguide/data-encryption.html

This script copies those sentences, the actions the list requires and the context's key. A page in any other form is
refused, so a reworded one fails rather than dropping a permission. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_dsql_kms_permissions.py           # rewrite the vendored file from the page
    python3 tools/aws/fetch_dsql_kms_permissions.py --verify  # online: the file still says what it does
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import http_fetch
import vendored_sources
from fetch_aps_kms_permissions import fetch_url, inline_text, one, section

PAGE = "https://docs.aws.amazon.com/aurora-dsql/latest/userguide/data-encryption.html"
POLICY_SECTION = "key-policy-customer-managed-key"
CONTEXT_SECTION = "dsql-encryption-context"
SOURCES = (PAGE,)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/dsql-kms-permissions.json"
# What --verify compares, the file's date aside.
FIELDS = ("caller", "required", "context")

CALLER_RE = re.compile(r"^That principal, a user or role, must have the permissions on the AWS KMS key that Aurora "
                       r"DSQL requires\.$")
REQUIRED_RE = re.compile(r"^At a minimum, Aurora DSQL requires the following permissions on a customer managed key:$")
ITEM_RE = re.compile(r"<li\b[^>]*>(.*?)</li>", re.S)
ACTION_RE = re.compile(r"^(?P<action>kms:[A-Z]\w+)$")
# "kms:ReEncrypt* (for kms:ReEncryptFrom and kms:ReEncryptTo)"
ACTIONS_RE = re.compile(r"^kms:[A-Z]\w+\* \(for (?P<first>kms:[A-Z]\w+) and (?P<second>kms:[A-Z]\w+)\)$")
KEY_RE = re.compile(r"^The key is (?P<key>aws:[\w:]+)\.$")
VALUE_RE = re.compile(r"^The value is the (?P<value>\w+) of the (?P<resource>\w+)\.$")


def actions(item: str) -> list[str]:
    """The actions an item of the list names: one, or the two a wildcard stands for."""
    named = ACTION_RE.match(item)
    if named:
        return [named.group("action")]
    both = ACTIONS_RE.match(item)
    return [both.group("first"), both.group("second")] if both else []


def required(fragment: str) -> dict:
    """The sentence leading the list of permissions, and the actions the list names."""
    _, sentence = one(fragment, REQUIRED_RE, "the permissions Aurora DSQL needs", PAGE)
    items = [actions(inline_text(item)) for item in ITEM_RE.findall(fragment.split("</ul>", 1)[0])]
    if not items or not all(items):
        raise ValueError(f"{PAGE} gives no list of AWS KMS actions Aurora DSQL needs: its layout changed")
    return {"sentence": sentence, "actions": [action for item in items for action in item]}


def context(fragment: str) -> dict:
    """The key of the encryption context's pair, and what of which resource its value is."""
    key, _ = one(fragment, KEY_RE, "the key of the encryption context", PAGE)
    value, _ = one(fragment, VALUE_RE, "the value of the encryption context", PAGE)
    return {"key": key.group("key"), "value": value.group("value"), "resource": value.group("resource")}


def build(fetch) -> dict:
    page = fetch(PAGE)
    policy = section(page, POLICY_SECTION, PAGE)
    _, caller = one(policy, CALLER_RE, "who needs the permissions", PAGE)
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The Amazon Aurora DSQL user guide's sentences on who needs permissions on the customer managed "
                    "key of a cluster and which, with the actions listed, and the pair of the encryption context.",
        },
        "caller": caller,
        "required": required(policy),
        "context": context(section(page, CONTEXT_SECTION, PAGE)),
    }


def fetch_all(fetch=fetch_url) -> tuple[str, ...]:
    """The guide's page, as `stale` takes it."""
    return tuple(fetch(page) for page in SOURCES)


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(dict(zip(SOURCES, pages, strict=True)).__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the Amazon Aurora DSQL user guide", "iam-authorized-actions-sync",
                                lambda built: f"{len(built['required']['actions'])} actions required")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
