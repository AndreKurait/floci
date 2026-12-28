#!/usr/bin/env python3
"""Vendor what AWS's guide says a request changing AWS Marketplace entities is authorized on into tools/aws/sources/aws-marketplace-change-permissions.json, a source of the IAM request-resources table.

The Service Reference gives `aws-marketplace:StartChangeSet` one resource type, `Entity`, and botocore names no member
of the request as that type's variables. The guide's page on access control for the Catalog API says the rest:

    To specify granular, resource-level permissions with actions that create new change sets, you need to also include
    a ChangeSet ARN to the list of resources. The ChangeSet ARN must include the wildcard (/*) to match any new change
    set ID that's created as shown.

    "Resource": ["arn:aws:aws-marketplace:us-east-1:123456789012:AWSMarketplace/AmiProduct/example1-abcd-1234-...",
                 "arn:aws:aws-marketplace:us-east-1:123456789012:AWSMarketplace/ChangeSet/*"]

    POST /StartChangeSet {"Catalog": "AWSMarketplace", "ChangeSet": [{"ChangeType": "UpdateInformation",
        "Entity": {"Identifier": "example1-abcd-1234-...", "Type": "AmiProduct@1.0"}, ...}], ...}

    https://docs.aws.amazon.com/marketplace/latest/developerguide/catalog-api-access-control.html

It also says whose tags a condition on StartChangeSet compares, for what the request makes, and which members give them:

    This policy condition must match both the tag on the newly created entity and the tag on the newly created change
    set resulting from the creation request.

    "Action": ["aws-marketplace:StartChangeSet", "aws-marketplace:TagResource"], "Resource": "*",
    "Condition": {"StringEquals": {"aws:ResourceTag/product-team": "team-xyz"}}

    The request adds tags to both the entity resource and change set resource created with this request by including
    the tags in the EntityTags and ChangeSetTags properties.

This script copies the sentences, the ARNs each sample policy allows StartChangeSet on, and each sample request without
the details of its changes. The request-resources generator reads which member gives which part of an entity's ARN from
a request and a policy of the same entity, and the tag-on-create generator which members hold the tags of what the
request makes, and the key they are compared by. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_marketplace_change_permissions.py           # rewrite the vendored file from the page
    python3 tools/aws/fetch_marketplace_change_permissions.py --verify  # online: the file still says what the page does
"""
from __future__ import annotations

import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import http_fetch
import vendored_sources
from fetch_required_together_permissions import code, text

PAGE = "https://docs.aws.amazon.com/marketplace/latest/developerguide/catalog-api-access-control.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/aws-marketplace-change-permissions.json"
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
# What the page says, the fields a refresh compares; the date it was read on is no change.
FIELDS = ("changes",)

ACTION = "aws-marketplace:StartChangeSet"
ALSO_RE = re.compile(r"To specify granular, resource-level permissions with actions that create new change sets, you "
                     r"need to also include an? (?P<type>\w+) ARN to the list of resources\. The (?P=type) ARN must "
                     r"include the wildcard \( ?/\* ?\) to match any new change set ID that's created as shown\.")
REQUEST_RE = re.compile(r"POST /(?P<operation>\w+) HTTP/1\.1\n(?:[\w-]+: *[^\n]+\n)*\n(?P<body>\{.*\})", re.S)
# The members of a sample request saying what it does to the entity, not which entity it is.
DETAILS = ("Details", "DetailsDocument")
# The section on creating entities only with tags, its sentence saying whose tags its policy's condition compares, and
# the sentence saying which members of a sample request hold the tags of what it makes.
TAGS_SECTION = "Granting permission to create entities and change sets only with tags"
MADE_TAGS_RE = re.compile(r"This policy condition must match both the tag on the newly created entity and the tag on "
                          r"the newly created change set resulting from the creation request\.")
TAG_MEMBERS_RE = re.compile(r"The request adds tags to both the entity resource and change set resource created with "
                            r"this request by including the tags in the (?P<entity>\w+) and (?P<made>\w+) properties\.")
TAG_KEY_RE = re.compile(r"(?P<prefix>[a-z0-9-]+:[A-Za-z]+/)[\w-]+")


def blocks(page: str) -> list[str]:
    return [code(block) for block in re.findall(r"<pre[^>]*>(.*?)</pre>", page, re.S)]


def made(page: str) -> dict:
    """The type of what a StartChangeSet makes, on which the page says it must be allowed too, and the sentences."""
    found = {(match["type"], match[0]) for paragraph in re.findall(r"<p\b[^>]*>(.*?)</p>", page, re.S)
             for match in ALSO_RE.finditer(text(paragraph).replace("\u2019", "'"))}
    if len(found) != 1:
        raise ValueError(f"{PAGE} says in {len(found)} ways, not one, what a request creating a change set is also "
                         f"authorized on: its wording changed")
    (kind, sentence), = found
    return {"type": kind, "sentence": sentence}


def allowed(page: str) -> list[str]:
    """Every ARN a sample policy names to allow StartChangeSet on, in the page's order."""
    found: list[str] = []
    for block in blocks(page):
        try:
            policy = json.loads(block)
        except ValueError:
            continue
        for statement in policy.get("Statement", []) if isinstance(policy, dict) else []:
            if statement["Effect"] == "Allow" and ACTION in statement["Action"]:
                on = statement["Resource"]
                found += [arn for arn in ([on] if isinstance(on, str) else on) if arn != "*" and arn not in found]
    if not found:
        raise ValueError(f"{PAGE} has no sample policy allowing {ACTION} on an ARN: its wording changed")
    return found


def requests(page: str) -> list[dict]:
    """The body of each sample StartChangeSet request, its changes without their details."""
    found = []
    for block in blocks(page):
        match = REQUEST_RE.fullmatch(block)
        if match and match["operation"] == ACTION.split(":", 1)[1]:
            body = json.loads(match["body"])
            body["ChangeSet"] = [{name: value for name, value in change.items() if name not in DETAILS}
                                 for change in body["ChangeSet"]]
            found.append(body)
    if not found:
        raise ValueError(f"{PAGE} has no sample {ACTION} request: its wording changed")
    return found


def _sentence(pattern: re.Pattern, page: str, what: str) -> re.Match:
    found = {match[0]: match for paragraph in re.findall(r"<p\b[^>]*>(.*?)</p>", page, re.S)
             for match in pattern.finditer(re.sub(r" (?=[.,])", "", text(paragraph)))}
    if len(found) != 1:
        raise ValueError(f"{PAGE} says in {len(found)} ways, not one, {what}: its wording changed")
    return next(iter(found.values()))


def tags(page: str) -> dict:
    """The key a policy requiring what a request makes to have a tag compares, and the members giving the tags: the
    one of a change that makes an entity (`entity`) and the one of the request (`made`)."""
    named = _sentence(TAG_MEMBERS_RE, page, "which members hold the tags of what a request makes")
    headings = [match for match in re.finditer(r"<h[1-6]\b[^>]*>(.*?)</h[1-6]>", page, re.S)
                if text(match[1]) == TAGS_SECTION]
    if len(headings) != 1:
        raise ValueError(f"{PAGE} has {len(headings)} sections '{TAGS_SECTION}', not one: its layout changed")
    section = page[headings[0].end():]
    section = section[:next((match.start() for match in re.finditer(r"<h[1-6]\b", section)), len(section))]
    sentence = _sentence(MADE_TAGS_RE, section, "whose tags the condition of its policy compares")[0]
    keys = set()
    for block in blocks(section):
        for statement in json.loads(block)["Statement"]:
            if ACTION in statement["Action"]:
                keys |= {key for compared in statement["Condition"].values() for key in compared}
    prefixes = {match["prefix"] for match in map(TAG_KEY_RE.fullmatch, keys) if match}
    if len(keys) != 1 or len(prefixes) != 1:
        raise ValueError(f"{PAGE} compares {sorted(keys)} in the policy requiring tags, not one tag: it changed")
    return {"key": prefixes.pop(), "sentence": sentence, "entity": named["entity"], "made": named["made"],
            "membersSentence": named[0]}


def build(fetch) -> dict:
    page = fetch(PAGE)
    return {
        "_source": {
            "page": PAGE,
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "What the page says a request changing entities is also authorized on, the ARNs its sample "
                    "policies allow it on, its sample requests without the details of their changes, and whose tags a "
                    "condition compares for what a request makes.",
        },
        "changes": {"action": ACTION, "made": made(page), "allowed": allowed(page), "requests": requests(page),
                    "tags": tags(page)},
    }


def fetch_url(url: str) -> str:
    return http_fetch.get(url, headers={"User-Agent": "floci-tools"}, timeout=60).decode("utf-8")


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """The page, by URL."""
    return {PAGE: fetch(PAGE)}


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, (PAGE,), FIELDS, fetch, build,
                                "the AWS Marketplace guide", "iam-request-resources-sync",
                                lambda built: f"{len(built['changes']['allowed'])} ARNs, "
                                              f"{len(built['changes']['requests'])} sample requests")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
