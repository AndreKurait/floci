#!/usr/bin/env python3
"""Vendor what the Amazon RDS user guide says a user who has RDS encrypt a resource with a customer managed key needs of
AWS KMS into tools/aws/sources/rds-kms-permissions.json, a source of the IAM tables.

Neither the Service Reference nor botocore says so. The guide does, in its section "Authorizing use of a customer
managed key", and the Amazon Aurora user guide says the same of Aurora:

    When RDS uses a customer managed key in cryptographic operations, it acts on behalf of the user who is creating or
    changing the RDS resource.

    To create an RDS resource using a customer managed key, a user must have permissions to call the following
    operations on the customer managed key:
    - kms:CreateGrant
    - kms:DescribeKey

    https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/Overview.Encryption.Keys.html
    https://docs.aws.amazon.com/AmazonRDS/latest/AuroraUserGuide/Overview.Encryption.Keys.html

This script copies, of each guide, those sentences, the actions listed under the second and the sentence giving the
value of kms:ViaService. Neither guide says what the grant holds, so the output doesn't either. A page in any other form
is refused, so a reworded one fails rather than dropping a permission. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_rds_kms_permissions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_rds_kms_permissions.py --verify  # online: the file still says what they do
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import http_fetch
import vendored_sources
from fetch_aps_kms_permissions import fetch_url, inline_text, one, section

PAGES = {"rds": "https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/Overview.Encryption.Keys.html",
         "aurora": "https://docs.aws.amazon.com/AmazonRDS/latest/AuroraUserGuide/Overview.Encryption.Keys.html"}
SOURCES = tuple(PAGES.values())
SECTION = "Overview.Encryption.Keys.Authorizing"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/rds-kms-permissions.json"
# What --verify compares, the file's date aside.
FIELDS = tuple(PAGES)

BEHALF_RE = re.compile(r"^When (?P<name>RDS|Aurora) uses a customer managed key in cryptographic operations, it acts "
                       r"on behalf of the user who is creating or changing the (?P=name) resource\.$")
CREATES_RE = re.compile(r"^To create an (?:RDS|Aurora) resource using a customer managed key, a user must have "
                        r"permissions to call the following operations on the customer managed key:$")
VIA_SERVICE_RE = re.compile(r"^For example, if you want to allow the customer managed key to be used only for requests "
                            r"that originate in (?:RDS|Aurora) ?, use the kms:ViaService condition key with the "
                            r"(?P<value>[\w.<>-]+) value\.$")
LEAD_AND_LIST_RE = re.compile(r"<p>(?P<lead>(?:(?!</p>).)*)</p>\s*<div class=\"itemizedlist\">\s*<ul\b[^>]*>"
                              r"(?P<items>.*?)</ul>", re.S)
ITEM_RE = re.compile(r"<li\b[^>]*>(.*?)</li>", re.S)
ACTION_RE = re.compile(r"kms:[A-Z]\w+")


def creates(fragment: str, url: str, sentence: re.Pattern = CREATES_RE) -> dict:
    """The sentence on what a user creating a resource must be allowed, and the actions of the list it leads, without
    the quotes the Amazon Neptune user guide, read with this too, puts them in."""
    led = [(inline_text(match.group("lead")),
            [inline_text(item).strip('"') for item in ITEM_RE.findall(match.group("items"))])
           for match in LEAD_AND_LIST_RE.finditer(fragment)]
    found = [(lead, items) for lead, items in led if sentence.match(lead)]
    if len(found) != 1 or not found[0][1] or not all(ACTION_RE.fullmatch(item) for item in found[0][1]):
        raise ValueError(f"{url} gives {found} as what a user creating a resource must be allowed, not one list of AWS "
                         f"KMS actions: its layout changed")
    return {"sentence": found[0][0], "actions": found[0][1]}


def guide(page: str, url: str) -> dict:
    """What the guide's page at `url` says of a customer managed key."""
    fragment = section(page, SECTION, url)
    via, sentence = one(fragment, VIA_SERVICE_RE, "kms:ViaService", url)
    return {"page": url,
            "behalf": one(fragment, BEHALF_RE, "whose requests to AWS KMS it makes", url)[1],
            "creates": creates(fragment, url),
            "viaService": {"sentence": sentence, "value": via.group("value")}}


def build(fetch) -> dict:
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The Amazon RDS and Amazon Aurora user guides' sentences on whose requests to AWS KMS the service "
                    "makes with a customer managed key, on what a user who creates a resource under one must be "
                    "allowed, and on the value of kms:ViaService, copied as they stand.",
        },
        **{name: guide(fetch(url), url) for name, url in PAGES.items()},
    }


def fetch_all(fetch=fetch_url) -> tuple[str, str]:
    """The two guides' pages, in the order `stale` takes them."""
    return fetch(PAGES["rds"]), fetch(PAGES["aurora"])


def stale(vendored: dict, rds: str, aurora: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    pages = {PAGES["rds"]: rds, PAGES["aurora"]: aurora}
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the Amazon RDS and Amazon Aurora user guides", "iam-authorized-actions-sync",
                                lambda built: f"{len(built['rds']['creates']['actions'])} actions of the caller")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
