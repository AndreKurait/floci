#!/usr/bin/env python3
"""Vendor what the Application Load Balancers guide says a user configuring a load balancer to authenticate users with
Amazon Cognito needs into tools/aws/sources/elbv2-cognito-permissions.json, a source of the IAM tables.

The Service Reference lists an action of Elastic Load Balancing alone for the operations that write a listener's or a
rule's actions, and botocore names no other. The guide's page on authenticating users does:

    To enable a user to configure a load balancer to use Amazon Cognito to authenticate users, you must grant the user
    permission to call the cognito-idp:DescribeUserPoolClient action.

    https://docs.aws.amazon.com/elasticloadbalancing/latest/application/listener-authenticate-users.html

This script copies that sentence as it stands, with the action it names. A page without it, or with another sentence on
a permission to grant the user, is refused, so a reworded page fails rather than dropping a check. Nothing in the
output is written by hand, and the generator reads it against the Service Reference's resource types and botocore's
requests.

Run from anywhere in the repo:
    python3 tools/aws/fetch_elbv2_cognito_permissions.py           # rewrite the vendored file
    python3 tools/aws/fetch_elbv2_cognito_permissions.py --verify  # online: the file still says what the page does
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import http_fetch
import vendored_sources
from fetch_bedrock_reranking_permissions import PARAGRAPH_RE, sentences
from fetch_secretsmanager_required_permissions import body, fetch_url, text

PAGE = "https://docs.aws.amazon.com/elasticloadbalancing/latest/application/listener-authenticate-users.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
OUTPUT = REPO_ROOT / "tools/aws/sources/elbv2-cognito-permissions.json"
FIELDS = ("permissions",)

GRANT_RE = re.compile(r"\bgrant the user\b")
REQUIRED_RE = re.compile(r"^To enable a user to configure a load balancer to use Amazon Cognito to authenticate users, "
                         r"you must grant the user permission to call the (?P<action>[a-z0-9-]+:[A-Z][A-Za-z]+) "
                         r"action\.$")


def read_permissions(page: str) -> list[dict]:
    """The page's sentence on what the user configuring the load balancer needs, with the action it names."""
    granted = [sentence for paragraph in PARAGRAPH_RE.findall(body(page)) for sentence in sentences(text(paragraph))
               if GRANT_RE.search(sentence)]
    found = [match for sentence in granted if (match := REQUIRED_RE.match(sentence)) is not None]
    if len(found) != 1 or len(granted) != 1:
        raise ValueError(f"{PAGE} says {granted or 'nothing'} on what to grant a user configuring a load balancer to "
                         f"use Amazon Cognito, not the one sentence it did: its wording changed")
    return [{"action": found[0].group("action"), "sentence": found[0].group(0)}]


def build(fetch) -> dict:
    return {
        "_source": {
            "pages": [PAGE],
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The sentence of the page on authenticating users saying what a user configuring a load balancer "
                    "to use Amazon Cognito must be granted, copied as it stands, with the action it names.",
        },
        "permissions": read_permissions(fetch(PAGE)),
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """The page on authenticating users, by URL."""
    return {PAGE: fetch(PAGE)}


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, (PAGE,), FIELDS, fetch, build,
                                "the Application Load Balancers guide", "iam-authorized-actions-sync",
                                lambda built: ", ".join(each["action"] for each in built["permissions"]))


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
