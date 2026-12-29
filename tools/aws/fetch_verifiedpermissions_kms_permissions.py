#!/usr/bin/env python3
"""Vendor what the Amazon Verified Permissions user guide says of a policy store encrypted with a customer managed AWS
KMS key into tools/aws/sources/verifiedpermissions-kms-permissions.json, a source of the IAM tables.

Neither the Service Reference nor botocore says so, and the AWS KMS guide's table of `kms:ViaService` has no row for
Verified Permissions. The guide's page on encryption does: what Verified Permissions requires of the key, what whoever
creates a policy store with it needs, what whoever uses the resources inside one needs, the endpoint their requests come
through and the encryption context of each.

    https://docs.aws.amazon.com/verifiedpermissions/latest/userguide/security-data-protection-cmk.html

This script copies those sentences, the AWS KMS actions of the list and of the two IAM policies, the condition of the
example key policy and the pair of the encryption context. A page in any other form is refused, so a reworded one fails
rather than dropping a permission. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_verifiedpermissions_kms_permissions.py           # rewrite the vendored file from the page
    python3 tools/aws/fetch_verifiedpermissions_kms_permissions.py --verify  # online: the file still says what it does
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

PAGE = "https://docs.aws.amazon.com/verifiedpermissions/latest/userguide/security-data-protection-cmk.html"
KEY_SECTION = "customer-managed-key"
SERVICE_SECTION = "authorizing-kms-key-use"
CONTEXT_SECTION = "understanding-encryption-context"
VIA_SECTION = "understanding-kms-viaservice"
CALLER_SECTION = "iam-policy-for-encrypted-resources"
CREATING_SECTION = "creating-encrypted-policy-store"
SOURCES = (PAGE,)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/verifiedpermissions-kms-permissions.json"
# What --verify compares, the file's date aside.
FIELDS = ("service", "creator", "resources", "withoutAccess", "context", "viaService")

SERVICE_RE = re.compile(r"^At a minimum, Amazon Verified Permissions requires the following permissions on a customer "
                        r"managed key:$")
CREATOR_RE = re.compile(r"^For creating policy stores that are encrypted by a customer managed key, the following IAM "
                        r"policy illustrates the bare-minimum necessary AWS KMS and Verified Permissions actions to do "
                        r"so:$")
RESOURCES_RE = re.compile(r"^For updating a policy store encrypted by a customer managed key, retrieving \(Get\* and "
                          r"List\* operations\), updating, and deleting child resources of a policy store encrypted "
                          r"by a customer managed key, the following IAM policy illustrates the bare-minimum necessary "
                          r"AWS KMS and Verified Permissions actions do to so:$")
WITHOUT_ACCESS_RE = re.compile(r"^When you do not have access to the key, you will not be able to read/update/delete "
                               r"resources encrypted by that key, and any create calls to utilize the key for "
                               r"encryption will fail\.$")
CONTEXT_RE = re.compile(r"^By default, Verified Permissions utilizes the following encryption context key-value pairs "
                        r"when encrypting your resources:$")
CUSTOM_RE = re.compile(r"^Amazon Verified Permissions also allows for you to append custom encryption context\b")
RESERVED_RE = re.compile(r"^Do not include the key-value pair (?P<key>[\w:-]+) in your custom encryption context\.")
ITEM_RE = re.compile(r"<li\b[^>]*>(.*?)</li>", re.S)
ACTION_RE = re.compile(r"kms:[A-Z]\w+")
VIA_SERVICE = "kms:ViaService"


def _key_actions(fragment: str, sentence: str, what: str) -> list[str]:
    """The AWS KMS actions the IAM policy that follows `sentence` in a section allows."""
    policies = blocks(fragment[_end_of(fragment, sentence):])
    if not policies:
        raise ValueError(f"{PAGE} gives no policy for {what}: its layout changed")
    actions = []
    for statement in json.loads(policies[0])["Statement"]:
        named = statement["Action"] if isinstance(statement["Action"], list) else [statement["Action"]]
        if statement["Effect"] != "Allow" or set(statement) != {"Effect", "Action", "Resource"} \
                or statement["Resource"] != "*":
            raise ValueError(f"{PAGE} gives {what} a statement of another form: {statement}")
        actions += [action for action in named if action.startswith("kms:")]
    if not actions or not all(map(ACTION_RE.fullmatch, actions)) or len(set(actions)) != len(actions):
        raise ValueError(f"{PAGE} gives {what} the AWS KMS actions {actions}, not some each once: its wording changed")
    return actions


def _end_of(fragment: str, sentence: str) -> int:
    """Where the paragraph that is `sentence` ends in the fragment, whose lines break inside it."""
    for paragraph in re.finditer(r"<p\b[^>]*>(.*?)</p>", fragment, re.S):
        if inline_text(paragraph.group(1)) == sentence:
            return paragraph.end()
    raise ValueError(f"{PAGE} gives \"{sentence}\" beside other sentences: its layout changed")


def service(page: str) -> dict:
    """The sentence on what Verified Permissions requires of the key, and the action each item of its list is."""
    fragment = section(page, SERVICE_SECTION, PAGE)
    _, sentence = one(fragment, SERVICE_RE, "what Verified Permissions requires of the key", PAGE)
    actions = [inline_text(item) for item in ITEM_RE.findall(fragment.split("</ul>", 1)[0])]
    if not actions or not all(map(ACTION_RE.fullmatch, actions)):
        raise ValueError(f"{PAGE} lists {actions} as what Verified Permissions requires of the key, not AWS KMS "
                         f"actions: its layout changed")
    return {"sentence": sentence, "actions": actions}


def caller(page: str, pattern: re.Pattern, what: str) -> dict:
    """The sentence leading an IAM policy for `what`, and the AWS KMS actions the policy allows."""
    fragment = section(page, CALLER_SECTION, PAGE)
    _, sentence = one(fragment, pattern, what, PAGE)
    return {"sentence": sentence, "actions": _key_actions(fragment, sentence, what)}


def context(page: str) -> dict:
    """The pair of the encryption context every request carries, its key with the ARN it holds in the example, and the
    sentences on the pairs a request adds to it."""
    fragment = section(page, CONTEXT_SECTION, PAGE)
    _, sentence = one(fragment, CONTEXT_RE, "the encryption context", PAGE)
    pairs = json.loads(blocks(fragment)[0])
    _, custom = one(fragment, CUSTOM_RE, "a custom encryption context", PAGE)
    reserved, warning = one(section(page, CREATING_SECTION, PAGE), RESERVED_RE, "the pair a request may not add", PAGE)
    if list(pairs) != [reserved.group("key")]:
        raise ValueError(f"{PAGE} gives the encryption context {pairs}, and has a request leave out "
                         f"{reserved.group('key')}: its wording changed")
    (key, holds), = pairs.items()
    return {"sentence": sentence, "key": key, "holds": holds, "custom": custom, "reserved": warning}


def via_service(page: str) -> str:
    """The value the example key policy holds `kms:ViaService` to, for whoever calls Verified Permissions."""
    found = blocks(section(page, VIA_SECTION, PAGE))
    condition = json.loads(found[0]).get("Condition") if len(found) == 1 else None
    values = ((condition or {}).get("StringEquals") or {}).get(VIA_SERVICE)
    if not isinstance(values, list) or len(values) != 1 or condition != {"StringEquals": {VIA_SERVICE: values}}:
        raise ValueError(f"{PAGE} gives no statement holding {VIA_SERVICE} alone to one service: its layout changed")
    return values[0]


def build(fetch) -> dict:
    page = fetch(PAGE)
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The Amazon Verified Permissions user guide's sentences on the AWS KMS permissions a policy store "
                    "with a customer managed key needs, for Verified Permissions, for whoever creates one and for "
                    "whoever uses the resources inside it, with the actions of each, the encryption context and the "
                    "service the requests come through.",
        },
        "service": service(page),
        "creator": caller(page, CREATOR_RE, "whoever creates a policy store"),
        "resources": caller(page, RESOURCES_RE, "whoever uses the resources inside a policy store"),
        "withoutAccess": one(section(page, KEY_SECTION, PAGE), WITHOUT_ACCESS_RE, "a caller without access to the key",
                             PAGE)[1],
        "context": context(page),
        "viaService": via_service(page),
    }


def fetch_all(fetch=fetch_url) -> tuple[str, ...]:
    """The guide's page, as `stale` takes it."""
    return tuple(fetch(page) for page in SOURCES)


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(dict(zip(SOURCES, pages, strict=True)).__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the Amazon Verified Permissions user guide", "iam-authorized-actions-sync",
                                lambda built: f"{len(built['creator']['actions'])} actions required")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
