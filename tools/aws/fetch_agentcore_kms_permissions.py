#!/usr/bin/env python3
"""Vendor what the Amazon Bedrock AgentCore developer guide says of a resource encrypted with a customer managed AWS KMS
key into tools/aws/sources/agentcore-kms-permissions.json, a source of the IAM tables.

Neither the Service Reference nor botocore says so, and the AWS KMS guide's table of `kms:ViaService` has no row for
AgentCore. The guide's page on a memory does: the policy "to the IAM user or role that you are using to setup memory",
which allows the AWS KMS actions through AgentCore's endpoint. Its page on a gateway has the key's policy allow them to
"the gateway service role", some with the gateway's ARN in the encryption context alone, and gives an example of it.

    https://docs.aws.amazon.com/bedrock-agentcore/latest/devguide/storage-encryption.html
    https://docs.aws.amazon.com/bedrock-agentcore/latest/devguide/gateway-encryption.html

This script copies those sentences, the actions of the policies and their conditions. A page in any other form is
refused, so a reworded one fails rather than dropping a permission. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_agentcore_kms_permissions.py           # rewrite the vendored file from the pages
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
from fetch_aps_kms_permissions import blocks, fetch_url, inline_text, one, section

GUIDE = "https://docs.aws.amazon.com/bedrock-agentcore/latest/devguide/"
MEMORY_PAGE = GUIDE + "storage-encryption.html"
MEMORY_SECTION = "storage-encryption"
GATEWAY_PAGE = GUIDE + "gateway-encryption.html"
GATEWAY_SECTION = "gateway-encryption-prereqs"
SOURCES = (MEMORY_PAGE, GATEWAY_PAGE)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/agentcore-kms-permissions.json"
# What --verify compares, the file's date aside.
FIELDS = ("memory", "gateway")

# As the page has it: "you need to the add the following policy".
MEMORY_RE = re.compile(r"^In this case, you need to (?:the )?add the following policy to the IAM user or role that you "
                       r"are using to setup memory\.$")
GATEWAY_RE = re.compile(r"^Permissions that allow the gateway service role to perform the following actions:$")
POLICY_RE = re.compile(r"^The following example policy provides the necessary permissions to encrypt a gateway and "
                       r"use an encrypted gateway\.$")
ITEM_RE = re.compile(r"<li\b[^>]*>\s*<p\b[^>]*>([^<]*)</p>\s*</li>")
ACTION_RE = re.compile(r"kms:[A-Z]\w+\*?")
ROLE_RE = re.compile(r"arn:aws:iam::\d{12}:role/\w+")
# Who the example's last statement is for, where the gateway's log deliveries are encrypted with the key too.
LOG_DELIVERY = {"Service": "delivery.logs.amazonaws.com"}
CONTEXT_PREFIX = "kms:EncryptionContext:"
ARN_RE = re.compile(r"arn:aws:(?P<service>[a-z-]+):[\w-]+:\d{12}:(?P<resource>[a-z-]+)/\w+")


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


def _limits(conditions: dict) -> dict:
    """What a statement of a gateway's key policy holds a request to: the service it comes through, the key of the
    encryption context with whose ARN it holds, and a grant's constraint and operations."""
    equal = dict(conditions.get("StringEquals", {}))
    via = equal.pop("kms:ViaService", None)
    if not isinstance(via, list) or len(via) != 1:
        raise ValueError(f"{GATEWAY_PAGE} allows a gateway's key through {via}, not one service")
    limits, known = {"viaService": via[0]}, {"StringEquals"}
    if "StringLike" in conditions:
        (key, held), *others = conditions["StringLike"].items()
        arn = ARN_RE.fullmatch(str(held))
        if others or not key.startswith(CONTEXT_PREFIX) or arn is None:
            raise ValueError(f"{GATEWAY_PAGE} holds the encryption context of a gateway to {conditions['StringLike']}, "
                             f"not to one ARN under its key")
        limits["context"] = {"key": key.removeprefix(CONTEXT_PREFIX), **arn.groupdict()}
        known.add("StringLike")
    if "kms:GrantConstraintType" in equal:
        operations = conditions.get("ForAllValues:StringEquals", {})
        limits["grant"] = {"constraint": equal.pop("kms:GrantConstraintType"),
                           "operations": operations.get("kms:GrantOperations")}
        if operations.keys() != {"kms:GrantOperations"} or "context" not in limits:
            raise ValueError(f"{GATEWAY_PAGE} limits the grant for a gateway by {conditions}, not by its operations "
                             f"and its encryption context")
        known.add("ForAllValues:StringEquals")
    if equal or set(conditions) != known:
        raise ValueError(f"{GATEWAY_PAGE} gives the key policy of a gateway conditions of another form: {conditions}")
    return limits


def gateway(page: str) -> dict:
    """The sentence on what a gateway's service role needs, the actions it lists and what the example key policy holds
    each of them to."""
    fragment = section(page, GATEWAY_SECTION, GATEWAY_PAGE)
    _, sentence = one(fragment, GATEWAY_RE, "what the service role of a gateway needs", GATEWAY_PAGE)
    _, example = one(fragment, POLICY_RE, "the key policy of a gateway", GATEWAY_PAGE)
    actions = [inline_text(item) for item in
               ITEM_RE.findall(fragment.partition(sentence)[2].partition("</ul>")[0])]
    # The section goes on with the requests that create a gateway.
    policies = blocks(fragment.partition(example)[2])
    if not policies:
        raise ValueError(f"{GATEWAY_PAGE} gives no key policy for a gateway: its layout changed")
    statements, roles = [], set()
    for statement in json.loads(policies[0])["Statement"]:
        principal = statement.get("Principal")
        if statement.get("Effect") != "Allow" or not isinstance(principal, dict) or principal != LOG_DELIVERY \
                and not (list(principal) == ["AWS"] and ROLE_RE.fullmatch(str(principal["AWS"]))):
            raise ValueError(f"{GATEWAY_PAGE} gives the key policy of a gateway a statement for {principal}, not one "
                             f"that allows its service role or the delivery of its logs")
        if principal == LOG_DELIVERY:
            continue
        roles.add(principal["AWS"])
        allowed = statement["Action"]
        statements.append({"actions": [allowed] if isinstance(allowed, str) else allowed,
                           **_limits(statement.get("Condition", {}))})
    allowed = [action for statement in statements for action in statement["actions"]]
    if not actions or not all(map(ACTION_RE.fullmatch, actions)) or sorted(actions) != sorted(allowed) \
            or len(roles) != 1:
        raise ValueError(f"{GATEWAY_PAGE} lists {actions} for the service role of a gateway, and its key policy allows "
                         f"{sorted(roles)} {allowed}")
    return {"sentence": sentence, "actions": actions, "statements": statements}


def build(fetch) -> dict:
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The Amazon Bedrock AgentCore developer guide's sentence on the policy whoever sets up a memory with "
                    "a customer managed key needs, with the policy's AWS KMS actions and the service they are allowed "
                    "through, and its list of what the service role of a gateway with one needs, with what the example "
                    "key policy holds each action to.",
        },
        "memory": memory(fetch(MEMORY_PAGE)),
        "gateway": gateway(fetch(GATEWAY_PAGE)),
    }


def fetch_all(fetch=fetch_url) -> tuple[str, ...]:
    """The guide's pages, as `stale` takes them."""
    return tuple(fetch(page) for page in SOURCES)


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(dict(zip(SOURCES, pages, strict=True)).__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the Amazon Bedrock AgentCore developer guide", "iam-authorized-actions-sync",
                                lambda built: f"{len(built['memory']['actions'])} actions for a memory, "
                                              f"{len(built['gateway']['actions'])} for a gateway")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
