#!/usr/bin/env python3
"""Vendor what the Amazon ECR user guide says a repository encrypted with an AWS KMS key needs of AWS KMS into
tools/aws/sources/ecr-kms-permissions.json, a source of the IAM tables.

Neither the Service Reference nor botocore says so. Two pages of the guide do:

- its page on encryption at rest: the requests Amazon ECR sends to AWS KMS when a repository is created ("Amazon ECR
  sends a DescribeKey call to AWS KMS", "Amazon ECR sends two CreateGrant requests to AWS KMS") and when it is deleted
  ("Amazon ECR sends two RetireGrant requests to AWS KMS"), the permissions the principal creating or deleting it must
  have, with a customer managed key and with the AWS managed one, and the value of kms:ViaService;
- its page on AWS CloudTrail: the event of the grant Amazon ECR creates for a repository, with its grantee, its retiring
  principal, its operations and the encryption context it is limited to.

    https://docs.aws.amazon.com/AmazonECR/latest/userguide/encryption-at-rest.html
    https://docs.aws.amazon.com/AmazonECR/latest/userguide/logging-using-cloudtrail.html

Each sentence is copied as it stands with what it names; of the event, its request, the Region it was made in as a
placeholder. A page in any other form is refused, so a reworded one fails rather than dropping a permission. Nothing in
the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_ecr_kms_permissions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_ecr_kms_permissions.py --verify  # online: the file still says what they do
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

GUIDE = "https://docs.aws.amazon.com/AmazonECR/latest/userguide/"
ENCRYPTION_PAGE = GUIDE + "encryption-at-rest.html"
REQUESTS_SECTION = "encryption-at-rest"
MANAGED_KEY_SECTION = "encryption-aws-managed-key"
CUSTOMER_KEY_SECTION = "encryption-customer-managed-key"
EVENTS_PAGE = GUIDE + "logging-using-cloudtrail.html"
GRANT_SECTION = "cloudtrail-examples-create-repository-kms"
SOURCES = (ENCRYPTION_PAGE, EVENTS_PAGE)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/ecr-kms-permissions.json"
# What --verify compares, the file's date aside.
FIELDS = ("described", "granted", "retired", "customerManagedKey", "awsManagedKey", "viaService", "grant")

DESCRIBED_RE = re.compile(r"^When (?P<verb>[a-z]+) a repository, Amazon ECR sends a (?P<action>\w+) call to AWS KMS to "
                          r"validate and retrieve the Amazon Resource Name \(ARN\) of the KMS key specified in the "
                          r"encryption configuration\.$")
GRANTED_RE = re.compile(r"^Amazon ECR sends (?P<count>\w+) (?P<action>\w+) requests to AWS KMS to create grants on the "
                        r"KMS key to allow Amazon ECR to encrypt and decrypt data using the data key\.$")
RETIRED_RE = re.compile(r"^When a repository is (?P<verb>[a-z]+), Amazon ECR sends (?P<count>\w+) (?P<action>\w+) "
                        r"requests to AWS KMS to retire the grants that it created for the repository\.$")
CUSTOMER_KEY_RE = re.compile(r"^The IAM user, IAM role, or AWS account creating your repositories must have the "
                             r"(kms:\w+), (kms:\w+), and (kms:\w+) permission in addition to the necessary Amazon ECR "
                             r"permissions\.$")
MANAGED_KEY_RE = re.compile(r"^However, the IAM principal that deletes the repository must have the (kms:\w+) "
                            r"permission\.$")
VIA_SERVICE_RE = re.compile(r"^To allow the KMS key to be used only for requests that originate in Amazon ECR, you can "
                            r"use the kms:ViaService condition key with the (?P<value>[\w.<>-]+) value\.$")
ITEM_RE = re.compile(r"<li\b[^>]*>(.*?)</li>", re.S)
ARN_RE = re.compile(r"^arn:[\w-]+:(?P<service>[\w-]+):[\w-]+:\d+:(?P<resource>\w+)/[\w./-]+$")


def said(fragment: str, pattern: re.Pattern, what: str) -> dict:
    """The one sentence of the encryption page on `what`, with what it names."""
    match, sentence = one(fragment, pattern, what, ENCRYPTION_PAGE)
    return {"sentence": sentence, **match.groupdict()}


def permitted(fragment: str, pattern: re.Pattern, what: str) -> dict:
    """The one sentence of the encryption page on the permissions of `what`, with the actions it names."""
    match, sentence = one(fragment, pattern, what, ENCRYPTION_PAGE)
    return {"sentence": sentence, "actions": list(match.groups())}


def grant(page: str) -> dict:
    """The request of the events page's one AWS CloudTrail event of a grant."""
    given = [json.loads(block) for block in blocks(section(page, GRANT_SECTION, EVENTS_PAGE))]
    if [record.get("eventName") for record in given] != ["CreateGrant"]:
        raise ValueError(f"{EVENTS_PAGE} gives {[record.get('eventName') for record in given]} under {GRANT_SECTION}, "
                         f"not one CreateGrant: its layout changed")
    record = given[0]
    sent, context = record["requestParameters"], record["requestParameters"]["constraints"]
    if set(sent) != {"keyId", "granteePrincipal", "retiringPrincipal", "operations", "constraints"} \
            or set(context) != {"encryptionContextSubset"} or len(context["encryptionContextSubset"]) != 1:
        raise ValueError(f"{EVENTS_PAGE} gives a grant of {sorted(sent)} limited by {context}, not to one pair of an "
                         f"encryption context: its layout changed")
    (key, arn), = context["encryptionContextSubset"].items()
    named = ARN_RE.match(arn)
    if named is None:
        raise ValueError(f"{EVENTS_PAGE} gives its encryption context the value {arn}, not an ARN")
    region = record["awsRegion"]
    return {"granteePrincipal": sent["granteePrincipal"].replace(region, "<Region>"),
            "retiringPrincipal": sent["retiringPrincipal"].replace(region, "<Region>"),
            "operations": sorted(sent["operations"]),
            "encryptionContextSubset": {"key": key, "service": named.group("service"),
                                        "resource": named.group("resource")}}


def build(fetch) -> dict:
    page = fetch(ENCRYPTION_PAGE)
    requests = section(page, REQUESTS_SECTION, ENCRYPTION_PAGE)
    customer = section(page, CUSTOMER_KEY_SECTION, ENCRYPTION_PAGE)
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The Amazon ECR user guide's sentences on the requests Amazon ECR sends to AWS KMS for a "
                    "repository encrypted with a KMS key, on the permissions who creates and who deletes it must have, "
                    "and on the value of kms:ViaService; and the request of its AWS CloudTrail event of a grant.",
        },
        "described": said(requests, DESCRIBED_RE, "the key's description"),
        "granted": said(requests, GRANTED_RE, "the grants it creates"),
        "retired": said(requests, RETIRED_RE, "the grants it retires"),
        "customerManagedKey": permitted(customer, CUSTOMER_KEY_RE, "who creates a repository"),
        "awsManagedKey": permitted(section(page, MANAGED_KEY_SECTION, ENCRYPTION_PAGE), MANAGED_KEY_RE,
                                   "who deletes a repository"),
        "viaService": said(customer, VIA_SERVICE_RE, "kms:ViaService"),
        "grant": grant(fetch(EVENTS_PAGE)),
    }


def fetch_all(fetch=fetch_url) -> tuple[str, str]:
    """The user guide's two pages, in the order `stale` takes them."""
    return fetch(ENCRYPTION_PAGE), fetch(EVENTS_PAGE)


def stale(vendored: dict, encryption: str, events: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    pages = {ENCRYPTION_PAGE: encryption, EVENTS_PAGE: events}
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the Amazon ECR user guide", "iam-authorized-actions-sync",
                                lambda built: f"{len(built['customerManagedKey']['actions'])} actions of the caller")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
