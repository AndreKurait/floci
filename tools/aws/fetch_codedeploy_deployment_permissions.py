#!/usr/bin/env python3
"""Vendor what the CodeDeploy user guide says creating a deployment needs beside its own permission into
tools/aws/sources/codedeploy-deployment-permissions.json, a source of the IAM tables.

The Service Reference lists each of these actions for CreateDeployment without saying when it is needed, and botocore
says it of none. A note of the guide's permissions reference does:

    When you specify CreateDeployment permissions, you must also specify GetDeploymentConfig permissions for the
    deployment configuration and GetApplicationRevision or RegisterApplicationRevision permissions for the application
    revision.

    https://docs.aws.amazon.com/codedeploy/latest/userguide/auth-and-access-control-permissions-reference.html

This script copies that sentence as it stands, with the operation, each action it names, any one of several joined by
"or", and what each is for. A page without it, or with another sentence on permissions to specify also, is refused, so a
reworded page fails rather than dropping a check. Nothing in the output is written by hand, and the generator reads it
against the Service Reference's resource types and botocore's requests.

Run from anywhere in the repo:
    python3 tools/aws/fetch_codedeploy_deployment_permissions.py           # rewrite the vendored file
    python3 tools/aws/fetch_codedeploy_deployment_permissions.py --verify  # online: the file still says what it does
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

PAGE = "https://docs.aws.amazon.com/codedeploy/latest/userguide/auth-and-access-control-permissions-reference.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
OUTPUT = REPO_ROOT / "tools/aws/sources/codedeploy-deployment-permissions.json"
FIELDS = ("permissions",)

ALSO_RE = re.compile(r"\byou must also specify\b")
NOTE_RE = re.compile(r"^(?:[¹²³] )?(?P<sentence>When you specify (?P<operation>[A-Z][A-Za-z]+) permissions, you must "
                     r"also specify (?P<needs>[^.]+)\.)$")
NEED_RE = re.compile(r"(?P<actions>[A-Z][A-Za-z]+(?: or [A-Z][A-Za-z]+)*) permissions for the (?P<on>[a-z]+(?: [a-z]+)*)")


def read_permissions(page: str) -> list[dict]:
    """The page's sentence on what a caller creating a deployment needs too, with each action and what it is for."""
    also = [sentence for paragraph in PARAGRAPH_RE.findall(body(page)) for sentence in sentences(text(paragraph))
            if ALSO_RE.search(sentence)]
    note = NOTE_RE.match(also[0]) if len(also) == 1 else None
    needs = [NEED_RE.fullmatch(need) for need in re.split(r" and (?=[A-Z])", note.group("needs"))] if note else [None]
    if not all(needs):
        raise ValueError(f"{PAGE} says {also or 'nothing'} on the permissions to specify also, not the one sentence it "
                         f"did: its wording changed")
    return [{"operation": note.group("operation"),
             "needs": [{"actions": need.group("actions").split(" or "), "on": need.group("on")} for need in needs],
             "sentence": note.group("sentence")}]


def build(fetch) -> dict:
    return {
        "_source": {
            "pages": [PAGE],
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The sentence of the permissions reference saying what creating a deployment needs beside its own "
                    "permission, copied as it stands, with the actions it names, any one of which will do, and what "
                    "they are for.",
        },
        "permissions": read_permissions(fetch(PAGE)),
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """The permissions reference, by URL."""
    return {PAGE: fetch(PAGE)}


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, (PAGE,), FIELDS, fetch, build,
                                "the CodeDeploy user guide", "iam-authorized-actions-sync",
                                lambda built: ", ".join(action for each in built["permissions"]
                                                        for need in each["needs"] for action in need["actions"]))


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
