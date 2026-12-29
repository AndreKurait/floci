#!/usr/bin/env python3
"""Vendor what the Amazon Cognito developer guide says of the AWS KMS key a user pool's custom sender Lambda triggers
get their codes encrypted with into tools/aws/sources/cognito-kms-permissions.json, a source of the IAM tables.

Neither the Service Reference nor botocore says so, and the AWS KMS guide's table of `kms:ViaService` has no row for
Amazon Cognito. The guide's page on custom senders does: who creates the grant on the key, with which permission, and in
the example key policy the pair of the encryption context the grant holds. The guide's page on encryption at rest has
the endpoint a caller's requests to AWS KMS come through, for the other key a user pool can have.

    https://docs.aws.amazon.com/cognito/latest/developerguide/user-pool-lambda-custom-sender-triggers.html
    https://docs.aws.amazon.com/cognito/latest/developerguide/data-protection.html

This script copies those sentences, the statement of the example key policy for whoever creates or updates the user pool
and the condition on the endpoint. A page in any other form is refused, so a reworded one fails rather than dropping a
permission. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_cognito_kms_permissions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_cognito_kms_permissions.py --verify  # online: the file still says what it does
"""
from __future__ import annotations

import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import http_fetch
import vendored_sources
from fetch_aps_kms_permissions import blocks, fetch_url, one, section

GUIDE = "https://docs.aws.amazon.com/cognito/latest/developerguide/"
SENDER_PAGE = GUIDE + "user-pool-lambda-custom-sender-triggers.html"
SENDER_SECTION = "enable-custom-sender-lambda-trigger"
REST_PAGE = GUIDE + "data-protection.html"
REST_SECTION = "data-encryption-at-rest"
SOURCES = (SENDER_PAGE, REST_PAGE)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/cognito-kms-permissions.json"
# What --verify compares, the file's date aside.
FIELDS = ("symmetric", "grant", "viaService")

SYMMETRIC_RE = re.compile(r"^Create a symmetric encryption key in AWS Key Management Service \(AWS KMS\)\.$")
CREATES_RE = re.compile(r"^The IAM principal that creates or updates your user pool creates a one-time grant against "
                        r"the KMS key that Amazon Cognito uses to encrypt the code\.$")
NEEDS_RE = re.compile(r"^Grant this principal (?P<action>[A-Z]\w+) permissions for your KMS key\.$")
CONTEXT_PREFIX = "kms:EncryptionContext:"
VIA_SERVICE = "kms:ViaService"


def grant(page: str) -> dict:
    """The sentences on who creates the grant and on the permission that takes, and the pair of the encryption context
    the example key policy holds the grant to, its key with the value of the example."""
    fragment = section(page, SENDER_SECTION, SENDER_PAGE)
    _, creates = one(fragment, CREATES_RE, "who creates the grant on a custom sender's key", SENDER_PAGE)
    needs, permission = one(fragment, NEEDS_RE, "the permission that grant takes", SENDER_PAGE)
    action = f"kms:{needs.group('action')}"
    statements = [statement for statement in json.loads(blocks(fragment)[0])["Statement"]
                  if action in json.dumps(statement["Action"])]
    if len(statements) != 1 or statements[0]["Effect"] != "Allow" or statements[0]["Action"] != action:
        raise ValueError(f"{SENDER_PAGE} gives whoever updates a user pool the statements {statements}, not one that "
                         f"allows {action} alone: its layout changed")
    condition = statements[0].get("Condition") or {}
    pairs = condition.get("StringEquals") or {}
    if set(condition) != {"StringEquals"} or len(pairs) != 1 or not all(
            key.startswith(CONTEXT_PREFIX) and isinstance(value, str) for key, value in pairs.items()):
        raise ValueError(f"{SENDER_PAGE} holds {action} to {condition}, not to one pair of the encryption context: its "
                         f"layout changed")
    (key, holds), = pairs.items()
    return {"creates": creates, "needs": permission, "action": action,
            "context": {"key": key.removeprefix(CONTEXT_PREFIX), "holds": holds}}


def via_service(page: str) -> str:
    """The one value the example key policies hold `kms:ViaService` to, for whoever calls Amazon Cognito."""
    held = [((statement.get("Condition") or {}).get("StringEquals") or {}).get(VIA_SERVICE)
            for block in blocks(section(page, REST_SECTION, REST_PAGE)) if '"Statement"' in block
            for statement in json.loads(block)["Statement"]]
    values = {value for each in held if each for value in ([each] if isinstance(each, str) else each)}
    if len(values) != 1:
        raise ValueError(f"{REST_PAGE} holds {VIA_SERVICE} to {sorted(values)}, not to one service: its layout changed")
    return values.pop()


def build(fetch) -> dict:
    sender = fetch(SENDER_PAGE)
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The Amazon Cognito developer guide's sentences on the grant that whoever creates or updates a "
                    "user pool with a custom sender trigger creates on its AWS KMS key, with the permission that takes "
                    "and the pair of the grant's encryption context, and the service the requests come through.",
        },
        "symmetric": one(section(sender, SENDER_SECTION, SENDER_PAGE), SYMMETRIC_RE, "the kind of the key",
                         SENDER_PAGE)[1],
        "grant": grant(sender),
        "viaService": via_service(fetch(REST_PAGE)),
    }


def fetch_all(fetch=fetch_url) -> tuple[str, ...]:
    """The guide's pages, as `stale` takes them."""
    return tuple(fetch(page) for page in SOURCES)


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(dict(zip(SOURCES, pages, strict=True)).__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the Amazon Cognito developer guide", "iam-authorized-actions-sync",
                                lambda built: f"{built['grant']['action']} required")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
