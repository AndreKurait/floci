#!/usr/bin/env python3
"""Vendor what the AWS Lambda developer guide says of a web function revision encrypted with a customer managed AWS KMS
key into tools/aws/sources/lambda-web-kms-permissions.json, a source of the IAM tables.

Neither the Service Reference nor botocore says so. The guide's page on encryption at rest for Web Functions does, in its
section on the permissions: the ones "To create a revision with a customer managed key, you need", and an example key
policy whose statements give the creator of a revision those permissions, each through Lambda and, where the request
carries one, under the encryption context of the revision.

    https://docs.aws.amazon.com/lambda/latest/dg/web-functions-encryption.html

This script copies that sentence, the actions its list gives and the policy's statements for the creator. The policy's
statement for Lambda's own principal is vendored with those of the other services, by fetch_service_principal_grants.py.
A page in any other form is refused, so a reworded one fails rather than dropping a permission. Nothing in the output is
written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_lambda_web_kms_permissions.py           # rewrite the vendored file from the page
    python3 tools/aws/fetch_lambda_web_kms_permissions.py --verify  # online: the file still says what it does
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

PAGE = "https://docs.aws.amazon.com/lambda/latest/dg/web-functions-encryption.html"
PERMISSIONS_SECTION = "web-functions-encryption-permissions"
POLICY_SECTION = "web-functions-encryption-key-policy"
SOURCES = (PAGE,)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/lambda-web-kms-permissions.json"
# What --verify compares, the file's date aside.
FIELDS = ("required", "reader", "creator")

REQUIRED_RE = re.compile(r"^To create a revision with a customer managed key, you need the following permissions on the "
                         r"AWS KMS key:$")
READER_RE = re.compile(r"^Principals that read a revision with (?P<operation>[A-Z]\w+) also need "
                       r"(?P<action>kms:[A-Z]\w+) on the key to see its environment variables\.$")
ITEM_RE = re.compile(r"<li\b[^>]*>(.*?)</li>", re.S)
ACTION_RE = re.compile(r"^(?P<action>kms:[A-Z]\w+) – ")
VIA_SERVICE = "kms:ViaService"
CONTEXT_PREFIX = "kms:EncryptionContext:"


def required(fragment: str) -> dict:
    """The sentence leading the list of permissions, and the action each item of the list is for."""
    _, sentence = one(fragment, REQUIRED_RE, "the permissions on the key", PAGE)
    items = [ACTION_RE.match(inline_text(item)) for item in ITEM_RE.findall(fragment.split("</ul>", 1)[0])]
    if not items or not all(items):
        raise ValueError(f"{PAGE} gives no list of AWS KMS actions a revision's creator needs: its layout changed")
    return {"sentence": sentence, "actions": [item.group("action") for item in items]}


def reader(fragment: str) -> dict:
    """The sentence on who sees a revision's environment variables, with the operation and the action it names."""
    match, sentence = one(fragment, READER_RE, "who sees a revision's environment variables", PAGE)
    return {"sentence": sentence, **match.groupdict()}


def creator(fragment: str) -> list[dict]:
    """The policy's statements for the principal who creates a revision: their actions, the service the request comes
    through and, where a condition names one, the key of the encryption context and the ARN it holds."""
    found = blocks(fragment)
    if len(found) != 1:
        raise ValueError(f"{PAGE} gives {len(found)} key policies, not one: its layout changed")
    statements = []
    for statement in json.loads(found[0])["Statement"]:
        if "AWS" not in statement["Principal"]:
            continue
        actions = statement["Action"]
        conditions = {key: (operator, value) for operator, keys in statement["Condition"].items()
                      for key, value in keys.items()}
        operator, via = conditions.pop(VIA_SERVICE, (None, None))
        contexts = {key: value for key, (held_by, value) in conditions.items()
                    if held_by == "StringLike" and key.startswith(CONTEXT_PREFIX)}
        if statement["Effect"] != "Allow" or operator != "StringEquals" or contexts.keys() != conditions.keys() \
                or len(contexts) > 1:
            raise ValueError(f"{PAGE} gives the creator of a revision a statement of another form: {statement}")
        statements.append({"actions": [actions] if isinstance(actions, str) else actions, "viaService": via,
                           **{"context": {"key": key.removeprefix(CONTEXT_PREFIX), "holds": arn}
                              for key, arn in contexts.items()}})
    if not statements:
        raise ValueError(f"{PAGE} gives the creator of a revision no statement of the key policy: its layout changed")
    return statements


def build(fetch) -> dict:
    page = fetch(PAGE)
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The AWS Lambda developer guide's sentence on the AWS KMS permissions a web function revision with a "
                    "customer managed key needs, with the actions listed, its sentence on who sees the environment "
                    "variables of one, and the statements of its example key policy for the principal who creates one.",
        },
        "required": required(section(page, PERMISSIONS_SECTION, PAGE)),
        "reader": reader(section(page, PERMISSIONS_SECTION, PAGE)),
        "creator": creator(section(page, POLICY_SECTION, PAGE)),
    }


def fetch_all(fetch=fetch_url) -> tuple[str, ...]:
    """The guide's page, as `stale` takes it."""
    return tuple(fetch(page) for page in SOURCES)


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(dict(zip(SOURCES, pages, strict=True)).__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the AWS Lambda developer guide", "iam-authorized-actions-sync",
                                lambda built: f"{len(built['required']['actions'])} actions required")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
