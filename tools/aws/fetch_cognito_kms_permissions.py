#!/usr/bin/env python3
"""Vendor what the Amazon Cognito developer guide says of the two AWS KMS keys a user pool can have, the one its custom
sender Lambda triggers get their codes encrypted with and the one it is encrypted at rest with, into
tools/aws/sources/cognito-kms-permissions.json, a source of the IAM tables.

Neither the Service Reference nor botocore says so, and the AWS KMS guide's table of `kms:ViaService` has no row for
Amazon Cognito. The guide's page on custom senders does: who creates the grant on the key, with which permission, and in
the example key policy the pair of the encryption context the grant holds. The guide's page on encryption at rest says
which keys a user pool takes, and has an example key policy: what Amazon Cognito and whoever calls it may do with the
key, the pair of the encryption context, and the endpoint a caller's requests to AWS KMS come through.

    https://docs.aws.amazon.com/cognito/latest/developerguide/user-pool-lambda-custom-sender-triggers.html
    https://docs.aws.amazon.com/cognito/latest/developerguide/data-protection.html

This script copies those sentences, the statement of the first example key policy for whoever creates or updates the
user pool and the statements of the second for Amazon Cognito and its callers. A page in any other form is refused, so a
reworded one fails rather than dropping a permission. Nothing in the output is written by hand.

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
FIELDS = ("symmetric", "grant", "viaService", "atRest")

SYMMETRIC_RE = re.compile(r"^Create a symmetric encryption key in AWS Key Management Service \(AWS KMS\)\.$")
CREATES_RE = re.compile(r"^The IAM principal that creates or updates your user pool creates a one-time grant against "
                        r"the KMS key that Amazon Cognito uses to encrypt the code\.$")
NEEDS_RE = re.compile(r"^Grant this principal (?P<action>[A-Z]\w+) permissions for your KMS key\.$")
CONTEXT_PREFIX = "kms:EncryptionContext:"
VIA_SERVICE = "kms:ViaService"
KINDS_RE = re.compile(r"^Amazon Cognito supports only symmetric KMS keys in the same AWS Region as your user pool for "
                      r"user pool encryption at rest\.$")
KEY_ARN_RE = re.compile(r"^You can configure user pool encryption only with a KMS key ARN, not an alias\.$")
TRUSTS_RE = re.compile(r"^To use a customer managed key, your key must trust an Amazon Cognito service principal to "
                       r"perform encryption and decryption operations on the key\.$")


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


def at_rest(page: str) -> dict:
    """The sentences on the keys a user pool is encrypted at rest with and on whom such a key has to trust, and what the
    first example key policy after them allows Amazon Cognito's service principals and, through Amazon Cognito,
    everybody in the account: the actions without an encryption context (`describing`), those with one (`using`) and its
    pair."""
    fragment = section(page, REST_SECTION, REST_PAGE)
    policies = [json.loads(block)["Statement"] for block in blocks(fragment) if '"Statement"' in block]
    services = [each for each in policies[0] if "Service" in each["Principal"]] if policies else []
    callers = [each for each in policies[0] if each["Principal"] == {"AWS": "*"}] if policies else []
    allowed = [[(each["Effect"], each["Action"], _context(each)) for each in statements]
               for statements in (services, callers)]
    plain = [action for _, action, context in allowed[0] if context is None]
    held = [(action, context) for _, action, context in allowed[0] if context is not None]
    principals = {tuple(sorted(each["Principal"]["Service"])) for each in services}
    if len(plain) != 1 or len(held) != 1 or len(principals) != 1 \
            or any(effect != "Allow" for effect, _, _ in allowed[0]) \
            or sorted(allowed[0], key=str) != sorted(allowed[1], key=str):
        raise ValueError(f"{REST_PAGE} allows Amazon Cognito {allowed[0]} on a user pool's key and its callers "
                         f"{allowed[1]}, not the same actions without and with one pair of an encryption context: its "
                         f"layout changed")
    (using, (key, holds)), = held
    return {
        "kinds": one(fragment, KINDS_RE, "the kinds of keys for encryption at rest", REST_PAGE)[1],
        "arn": one(fragment, KEY_ARN_RE, "how a user pool's key is named", REST_PAGE)[1],
        "trusts": one(fragment, TRUSTS_RE, "whom a user pool's key has to trust", REST_PAGE)[1],
        "principals": list(principals.pop()),
        "describing": plain[0],
        "using": using,
        "context": {"key": key, "holds": holds},
    }


def _context(statement: dict) -> tuple[str, str] | None:
    """The one pair of the encryption context a statement holds its requests to, None for one without any."""
    pairs = [(key.removeprefix(CONTEXT_PREFIX), value)
             for compared in (statement.get("Condition") or {}).values() for key, value in compared.items()
             if key.startswith(CONTEXT_PREFIX)]
    if len(pairs) > 1 or any(not isinstance(value, str) for _, value in pairs):
        raise ValueError(f"{REST_PAGE} holds a statement on a user pool's key to {pairs}, not to one pair of the "
                         f"encryption context: its layout changed")
    return pairs[0] if pairs else None


def build(fetch) -> dict:
    sender, rest = fetch(SENDER_PAGE), fetch(REST_PAGE)
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The Amazon Cognito developer guide's sentences on the grant that whoever creates or updates a "
                    "user pool with a custom sender trigger creates on its AWS KMS key, with the permission that takes "
                    "and the pair of the grant's encryption context, the service the requests come through, and "
                    "(`atRest`) which key a user pool is encrypted at rest with and what its example key policy allows "
                    "Amazon Cognito and those who call it.",
        },
        "symmetric": one(section(sender, SENDER_SECTION, SENDER_PAGE), SYMMETRIC_RE, "the kind of the key",
                         SENDER_PAGE)[1],
        "grant": grant(sender),
        "viaService": via_service(rest),
        "atRest": at_rest(rest),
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
