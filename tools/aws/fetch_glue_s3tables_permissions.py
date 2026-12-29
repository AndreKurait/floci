#!/usr/bin/env python3
"""Vendor what the caller of an AWS Glue request on a catalog federated from Amazon S3 Tables needs beside Glue's own
action, into tools/aws/sources/glue-s3tables-permissions.json, a source of the IAM tables.

Glue serves a table bucket as a catalog, and neither botocore nor the Service Reference says that its requests need
anything of another service. The guides do. The catalog has two modes of access control:

    In this approach, you need IAM permissions on both S3 Tables resources and Data Catalog objects to access resources.

    When a registered role is configured and credential vending is enabled, S3 Tables IAM permissions are not required
    for the principal, as AWS Lake Formation vends credentials on behalf of the principal using the registered role.

    https://docs.aws.amazon.com/glue/latest/dg/glue-federation-s3tables.html

and the role of a client of Glue's Iceberg REST endpoint in the second mode has a policy with a statement on Lake
Formation:

    To access tables through AWS Glue endpoints, you need to create an IAM role with permissions to AWS Glue and Lake
    Formation actions.

    https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-tables-integrating-glue-endpoint.html

This script copies those sentences and that statement. A page in any other form is refused, so a reworded one fails
rather than dropping an action. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_glue_s3tables_permissions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_glue_s3tables_permissions.py --verify  # online: the file still says what they do
"""
from __future__ import annotations

import html
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import http_fetch
import vendored_sources
from fetch_aps_kms_permissions import body, fetch_url, one

FEDERATION = "https://docs.aws.amazon.com/glue/latest/dg/glue-federation-s3tables.html"
ENDPOINT = "https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-tables-integrating-glue-endpoint.html"
SOURCES = (FEDERATION, ENDPOINT)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/glue-s3tables-permissions.json"
# What --verify compares, the file's date aside.
FIELDS = ("iam", "registered")

BOTH_RE = re.compile(r"^In this approach, you need IAM permissions on both S3 Tables resources and Data Catalog objects "
                     r"to access resources\.$")
REGISTERED_RE = re.compile(r"^When a registered role is configured and credential vending is enabled, S3 Tables IAM "
                           r"permissions are not required for the principal, as AWS Lake Formation vends credentials on "
                           r"behalf of the principal using the registered role\.$")
ROLE_RE = re.compile(r"^To access tables through AWS Glue endpoints, you need to create an IAM role with permissions to "
                     r"AWS Glue and Lake Formation actions\.$")
EXAMPLE_RE = re.compile(r'<pre class="programlisting"[^>]*>(?P<example>.*?)</pre>', re.S)
ACTION_RE = re.compile(r"^[a-z0-9]+:[A-Z][A-Za-z]+$")


def statements(page: str) -> list[dict]:
    """The statements of the page's one policy whose first names actions of Glue."""
    found = []
    for example in EXAMPLE_RE.findall(page):
        code = re.sub(r'<div class="code-btn-container">.*?</div></div>|<!--.*?-->', "", example, flags=re.S)
        try:
            policy = json.loads(html.unescape(re.sub(r"<[^>]+>", "", code)))
        except json.JSONDecodeError:
            continue
        policy = policy.get("Statement") if isinstance(policy, dict) else None
        if isinstance(policy, list) and policy and all(isinstance(each, dict) for each in policy) \
                and str((policy[0].get("Action") or [""])[0]).startswith("glue:"):
            found.append(policy)
    if len(found) != 1:
        raise ValueError(f"{ENDPOINT} has {len(found)} policies on AWS Glue, not one: its layout changed")
    return found[0]


def beside_glue(page: str) -> dict:
    """The actions the page's policy allows of a service other than AWS Glue, and the resources it allows them on."""
    others = [statement for statement in statements(page)
              if not all(str(action).startswith("glue:") for action in statement.get("Action") or [""])]
    if len(others) != 1 or others[0].get("Effect") != "Allow" or "Condition" in others[0] \
            or not isinstance(others[0]["Action"], list) \
            or not all(ACTION_RE.match(str(action)) for action in others[0]["Action"]):
        raise ValueError(f"{ENDPOINT} has {others} beside its statements on AWS Glue, not one that allows actions: its "
                         f"layout changed")
    return {"actions": others[0]["Action"], "resources": others[0].get("Resource")}


def build(fetch) -> dict:
    federation, endpoint = body(fetch(FEDERATION)), body(fetch(ENDPOINT))
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "What the AWS Glue Developer Guide says a principal needs beside its permissions of Glue on a catalog "
                    "federated from Amazon S3 Tables, by the catalog's access control, and the statement the Amazon S3 "
                    "user guide's policy for Glue's Iceberg REST endpoint has on Lake Formation.",
        },
        "iam": one(federation, BOTH_RE, "the permissions IAM access control needs", FEDERATION)[1],
        "registered": {
            "sentences": [
                one(federation, REGISTERED_RE, "the permissions a registered role stands for", FEDERATION)[1],
                one(endpoint, ROLE_RE, "the role of a client", ENDPOINT)[1]],
            **beside_glue(endpoint),
        },
    }


def fetch_all(fetch=fetch_url) -> tuple[str, ...]:
    """The guides' pages, as `stale` takes them."""
    return tuple(fetch(page) for page in SOURCES)


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(dict(zip(SOURCES, pages, strict=True)).__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the AWS Glue Developer Guide and the Amazon S3 user guide", "iam-authorized-actions-sync",
                                lambda built: f"{len(built['registered']['actions'])} action beside Glue's")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
