#!/usr/bin/env python3
"""Vendor what the Amazon Bedrock AgentCore developer guide says of a resource encrypted with a customer managed AWS KMS
key into tools/aws/sources/agentcore-kms-permissions.json, a source of the IAM tables.

Neither the Service Reference nor botocore says so, and the AWS KMS guide's table of `kms:ViaService` has no row for
AgentCore. The guide's page on a memory does: the policy "to the IAM user or role that you are using to setup memory",
which allows the AWS KMS actions through AgentCore's endpoint.

    https://docs.aws.amazon.com/bedrock-agentcore/latest/devguide/storage-encryption.html

This script copies that sentence, the actions of the policy and its condition. A page in any other form is refused, so a
reworded one fails rather than dropping a permission. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_agentcore_kms_permissions.py           # rewrite the vendored file from the page
    python3 tools/aws/fetch_agentcore_kms_permissions.py --verify  # online: the file still says what it does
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

GUIDE = "https://docs.aws.amazon.com/bedrock-agentcore/latest/devguide/"
MEMORY_PAGE = GUIDE + "storage-encryption.html"
MEMORY_SECTION = "storage-encryption"
SOURCES = (MEMORY_PAGE,)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/agentcore-kms-permissions.json"
# What --verify compares, the file's date aside.
FIELDS = ("memory",)

# As the page has it: "you need to the add the following policy".
MEMORY_RE = re.compile(r"^In this case, you need to (?:the )?add the following policy to the IAM user or role that you "
                       r"are using to setup memory\.$")
ACTION_RE = re.compile(r"kms:[A-Z]\w+\*?")


def memory(page: str) -> dict:
    """The sentence on who needs the policy, and the policy's actions with the service they are allowed through."""
    fragment = section(page, MEMORY_SECTION, MEMORY_PAGE)
    _, sentence = one(fragment, MEMORY_RE, "the policy of who sets up a memory", MEMORY_PAGE)
    statements = [statement for block in blocks(fragment) for statement in json.loads(block)["Statement"]]
    if len(statements) != 1:
        raise ValueError(f"{MEMORY_PAGE} gives {len(statements)} statements on a memory's key, not one: its layout "
                         f"changed")
    statement = statements[0]
    actions, conditions = statement["Action"], statement["Condition"]
    if statement["Effect"] != "Allow" or not actions or not all(map(ACTION_RE.fullmatch, actions)) \
            or conditions.keys() != {"StringEquals"} or conditions["StringEquals"].keys() != {"kms:ViaService"}:
        raise ValueError(f"{MEMORY_PAGE} gives who sets up a memory a statement of another form: {statement}")
    return {"sentence": sentence, "actions": actions, "viaService": conditions["StringEquals"]["kms:ViaService"]}


def build(fetch) -> dict:
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The Amazon Bedrock AgentCore developer guide's sentence on the policy whoever sets up a memory with "
                    "a customer managed key needs, with the policy's AWS KMS actions and the service they are allowed "
                    "through.",
        },
        "memory": memory(fetch(MEMORY_PAGE)),
    }


def fetch_all(fetch=fetch_url) -> tuple[str, ...]:
    """The guide's page, as `stale` takes it."""
    return tuple(fetch(page) for page in SOURCES)


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(dict(zip(SOURCES, pages, strict=True)).__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the Amazon Bedrock AgentCore developer guide", "iam-authorized-actions-sync",
                                lambda built: f"{len(built['memory']['actions'])} actions for a memory")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
