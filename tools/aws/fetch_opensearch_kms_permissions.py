#!/usr/bin/env python3
"""Vendor what the Amazon OpenSearch Service developer guide says whoever encrypts a domain with a customer managed key
needs of AWS KMS, into tools/aws/sources/opensearch-kms-permissions.json, a source of the IAM tables.

The Service Reference lists OpenSearch Service's own actions alone for its operations, and AWS's handlers of
AWS::OpenSearchService::Domain name none of AWS KMS. The guide's page on encryption at rest does, in its section on
permissions:

    If you want to use a key other than the AWS owned key, you must also have permissions to create grants for the key.

    https://docs.aws.amazon.com/opensearch-service/latest/developerguide/encryption-at-rest.html#permissions-ear

and gives a condition that keeps a key policy to OpenSearch Service, with the endpoint in `kms:ViaService`.

This script copies the sentence with what it names, and the condition's keys and values. "create grants" gives the
action's name, CreateGrant, which the generator looks up in the Service Reference. A page in any other form is refused,
so a reworded one fails rather than dropping a permission. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_opensearch_kms_permissions.py           # rewrite the vendored file from the page
    python3 tools/aws/fetch_opensearch_kms_permissions.py --verify  # online: the file still says what it does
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

PAGE = "https://docs.aws.amazon.com/opensearch-service/latest/developerguide/encryption-at-rest.html"
SECTION = "permissions-ear"
SOURCES = (PAGE,)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/opensearch-kms-permissions.json"
# What --verify compares, the file's date aside.
FIELDS = ("required", "condition")

NEEDED_RE = re.compile(r"^If you want to use a key other than the AWS owned key, you must also have permissions to "
                       r"(?P<verb>[a-z]+) (?P<noun>[a-z]+)s for the key\.$")
VIA_RE = re.compile(r"^(?P<endpoint>[a-z0-9-]+)\.[a-z]{2}(?:-[a-z]+)+-\d\.amazonaws\.com$")
VIA_SERVICE = "kms:ViaService"
FOR_AWS_RESOURCE = "kms:GrantIsForAWSResource"


def condition(fragment: str) -> dict:
    """The endpoint and the condition keys of the one key policy condition the section gives."""
    found = [block.strip() for block in blocks(fragment) if block.strip().startswith('"Condition"')]
    keyed = json.loads("{" + found[0] + "}")["Condition"] if len(found) == 1 else {}
    via = VIA_RE.match(str(keyed.get("StringEquals", {}).get(VIA_SERVICE)))
    if via is None or keyed != {"StringEquals": {VIA_SERVICE: via.group()}, "Bool": {FOR_AWS_RESOURCE: "true"}}:
        raise ValueError(f"{PAGE} keeps a key policy to OpenSearch Service by {found}, not by one condition on "
                         f"{VIA_SERVICE} and {FOR_AWS_RESOURCE}: its wording changed")
    return {"endpoint": via.group("endpoint"), "keys": [VIA_SERVICE, FOR_AWS_RESOURCE]}


def build(fetch) -> dict:
    fragment = section(fetch(PAGE), SECTION, PAGE)
    needed, sentence = one(fragment, NEEDED_RE, "what a key other than the AWS owned key needs", PAGE)
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The Amazon OpenSearch Service developer guide's AWS KMS permission of whoever encrypts a domain "
                    "with a key other than the AWS owned key, and the condition that keeps a key policy to "
                    "OpenSearch Service.",
        },
        "required": {"sentence": sentence,
                     "action": f"kms:{needed.group('verb').capitalize()}{needed.group('noun').capitalize()}"},
        "condition": condition(fragment),
    }


def fetch_all(fetch=fetch_url) -> tuple[str, ...]:
    """The guide's page, as `stale` takes it."""
    return tuple(fetch(page) for page in SOURCES)


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(dict(zip(SOURCES, pages, strict=True)).__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the Amazon OpenSearch Service developer guide", "iam-authorized-actions-sync",
                                lambda built: f"{built['required']['action']} required")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
