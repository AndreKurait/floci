#!/usr/bin/env python3
"""Vendor what the RDS user guide says the caller of a blue/green deployment's operations needs beside each one's own
permission into tools/aws/sources/rds-blue-green-permissions.json, a source of iam-authorized-actions.json.

The Service Reference lists these actions for each operation, among those a deployment of a DB cluster needs, without
saying which one needs what. The guide's page on authorizing access to the operations says it of DB instances:

    The user who creates a blue/green deployment must have permissions to perform the following RDS operations:
    rds:CreateBlueGreenDeployment, rds:AddTagsToResource, rds:CreateDBInstanceReadReplica

and as much for the user who switches one over and who deletes one. It says what they are needed on, too:

    Amazon RDS provisions and modifies resources in the staging environment on your behalf. These resources include DB
    instances that use an internally defined naming convention. Therefore, attached IAM policies can't contain partial
    resource name patterns such as my-db-prefix-*. Only wildcards (*) are supported.

    https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/blue-green-deployments-authorizing-access.html

The guide's page on switching over has the one of its actions that changes the production environment as well:

    Renames the DB instances in the both environments.

    https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/blue-green-deployments-switching.html

This script copies those sentences as they stand, with the actions of each list. A page without one of them, or with a
list it does not know the operation of, is refused, so a reworded page fails rather than dropping a check. Nothing in
the output is written by hand, and the generator reads it against the Service Reference and botocore's requests.

Run from anywhere in the repo:
    python3 tools/aws/fetch_rds_blue_green_permissions.py           # rewrite the vendored file
    python3 tools/aws/fetch_rds_blue_green_permissions.py --verify  # online: the file still says what it does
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

GUIDE = "https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/"
PAGE = GUIDE + "blue-green-deployments-authorizing-access.html"
SWITCHOVER_PAGE = GUIDE + "blue-green-deployments-switching.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
OUTPUT = REPO_ROOT / "tools/aws/sources/rds-blue-green-permissions.json"
FIELDS = ("permissions", "staging", "renames")

USER_RE = re.compile(r"^The user who [a-z]+(?: [a-z]+)*? a blue/green deployment must have permissions to perform the "
                     r"following RDS operations?:$")
LIST_RE = re.compile(r"<p>(?P<sentence>[^<]*)</p>\s*<div[^>]*>\s*<ul[^>]*>(?P<items>.*?)</ul>", re.S)
ITEM_RE = re.compile(r"<li[^>]*>(?P<item>.*?)</li>", re.S)
ACTION_RE = re.compile(r"^rds:[A-Z][A-Za-z]+$")
OPERATION = "BlueGreenDeployment"
STAGING = ("Amazon RDS provisions and modifies resources in the staging environment on your behalf.",
           "These resources include DB instances that use an internally defined naming convention.",
           "Therefore, attached IAM policies can't contain partial resource name patterns such as my-db-prefix-*.",
           "Only wildcards (*) are supported.")
RENAMES = "Renames the DB instances in the both environments."


def read_permissions(page: str) -> list[dict]:
    """Each of the page's sentences on what a user needs, with the operation its list has and the others beside it."""
    found = []
    for match in LIST_RE.finditer(body(page)):
        sentence = text(match.group("sentence"))
        if not USER_RE.match(sentence):
            continue
        actions = [text(item) for item in ITEM_RE.findall(match.group("items"))]
        own = [action for action in actions if action.endswith(OPERATION)]
        if not all(ACTION_RE.match(action) for action in actions) or len(own) != 1 or len(actions) < 2:
            raise ValueError(f"{PAGE} lists {actions} under {sentence!r}, not one operation of a blue/green deployment "
                             f"and what it needs: its wording changed")
        found.append({"operation": own[0], "needs": [action for action in actions if action != own[0]],
                      "sentence": sentence})
    said = body(page).count("must have permissions to perform")
    if len({each["operation"] for each in found}) != 3 or len(found) != 3 or said != 3:
        raise ValueError(f"{PAGE} says what the users of {[each['operation'] for each in found]} need, not of the "
                         f"three operations it did: its wording changed")
    return found


def read_sentences(page: str, url: str, wanted: tuple[str, ...]) -> str:
    """The sentences `wanted`, where a paragraph of the page has them one after the other."""
    for paragraph in PARAGRAPH_RE.findall(body(page)):
        said = sentences(text(paragraph))
        if any(tuple(said[at:at + len(wanted)]) == wanted for at in range(len(said))):
            return " ".join(wanted)
    raise ValueError(f"{url} no longer says {wanted[0]!r} with what followed it: its wording changed")


def build(fetch) -> dict:
    page = fetch(PAGE)
    return {
        "_source": {
            "pages": [PAGE, SWITCHOVER_PAGE],
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "What the page on authorizing access says the user of each operation of a blue/green deployment "
                    "needs beside that operation's own permission, and on what, and what the page on switching over "
                    "says a switchover changes in both environments, copied as they stand.",
        },
        "permissions": read_permissions(page),
        "staging": read_sentences(page, PAGE, STAGING),
        "renames": read_sentences(fetch(SWITCHOVER_PAGE), SWITCHOVER_PAGE, (RENAMES,)),
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """The two pages, by URL."""
    return {url: fetch(url) for url in (PAGE, SWITCHOVER_PAGE)}


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, (PAGE, SWITCHOVER_PAGE), FIELDS, fetch, build,
                                "the RDS user guide", "iam-authorized-actions-sync",
                                lambda built: ", ".join(f"{each['operation']}: {', '.join(each['needs'])}"
                                                        for each in built["permissions"]))


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
