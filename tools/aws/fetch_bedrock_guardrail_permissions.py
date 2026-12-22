#!/usr/bin/env python3
"""Vendor what the Amazon Bedrock user guide says a model inference request applying a guardrail needs beside its own
action into tools/aws/sources/bedrock-guardrail-permissions.json, a source of the IAM tables.

The guide's page on guardrail permissions gives, in its section on invoking guardrails, the statement a role needs:

    Permissions for invoking guardrails to filter content

    Append the following statement to the Statement field in the policy for the role to allow for model inference and
    to invoke guardrails.

    {"Sid": "InvokeFoundationModel", "Effect": "Allow",
     "Action": ["bedrock:InvokeModel", "bedrock:InvokeModelWithResponseStream"], ...},
    {"Sid": "ApplyGuardrail", "Effect": "Allow", "Action": ["bedrock:ApplyGuardrail"],
     "Resource": ["arn:aws:bedrock:us-east-1:123456789012:guardrail/guardrail-id"]}

    https://docs.aws.amazon.com/bedrock/latest/userguide/guardrails-permissions.html

This script copies the section's title and that sentence, the inference actions its policy allows, and the one action
it allows on a guardrail, with the resource it allows that action on, the example's placeholders as they stand. A
section or a sentence in other words, a policy that is no JSON, or one allowing no inference action, or any number of
actions on a guardrail but one, is refused, so a reworded page fails rather than leaving a guardrail unchecked or
checking another action. Nothing in the output is written by hand, and the generator reads it against the Service
Reference's actions and resource types, and against the members the request condition key table reads a request's
guardrail from (tools/aws/sources/bedrock-guardrail-condition-keys.json).

Run from anywhere in the repo:
    python3 tools/aws/fetch_bedrock_guardrail_permissions.py           # rewrite the vendored file from the page
    python3 tools/aws/fetch_bedrock_guardrail_permissions.py --verify  # online: the file still says what it does
"""
from __future__ import annotations

import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_bedrock_guardrail_conditions import inline
from fetch_bedrock_reranking_permissions import PARAGRAPH_RE, sentences
from fetch_eks_conditions import fetch_url

PAGE = "https://docs.aws.amazon.com/bedrock/latest/userguide/guardrails-permissions.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
OUTPUT = REPO_ROOT / "tools/aws/sources/bedrock-guardrail-permissions.json"
# What --verify compares, the file's date aside.
FIELDS = ("section", "sentence", "inference", "guardrail")

SECTION = "Permissions for invoking guardrails to filter content"
# Each second-level section of the page, by its title, up to the next one or the end of the page's content.
SECTION_RE = re.compile(r"<h2\b[^>]*>(?P<title>.*?)</h2>(?P<body>.*?)(?=<h2\b|<awsdocs-copyright\b|$)", re.S)
SENTENCE = ("Append the following statement to the Statement field in the policy for the role to allow for model "
            "inference and to invoke guardrails.")
POLICY_RE = re.compile(r'<pre class="programlisting"[^>]*>(?P<policy>.*?)</pre>', re.S)
ACTION_RE = re.compile(r"^bedrock:[A-Z][A-Za-z]+$")
INFERENCE_RE = re.compile(r"^bedrock:InvokeModel(?:WithResponseStream)?$")
# The resource an action on a guardrail is allowed on: a Bedrock guardrail's ARN, its placeholders as the page gives
# them.
GUARDRAIL_RE = re.compile(r"^arn:aws:bedrock:[^:]+:[^:]+:guardrail/[^:/]+$")


def section(page: str) -> str:
    """The body of the section on invoking guardrails."""
    found = [match.group("body") for match in SECTION_RE.finditer(page) if inline(match.group("title")) == SECTION]
    if len(found) != 1:
        raise ValueError(f"{PAGE} gives {len(found)} sections titled '{SECTION}', not one: its layout changed")
    return found[0]


def statements(body: str) -> list[dict]:
    """The statements of the one policy the section shows."""
    policies = POLICY_RE.findall(body)
    if len(policies) != 1:
        raise ValueError(f"{PAGE} shows {len(policies)} policies in '{SECTION}', not one: its layout changed")
    try:
        policy = json.loads(inline(policies[0]))
    except json.JSONDecodeError as e:
        raise ValueError(f"{PAGE} shows a policy in '{SECTION}' that is no JSON ({e}): its layout changed") from e
    found = policy.get("Statement") if isinstance(policy, dict) else None
    if not isinstance(found, list) or not all(isinstance(statement, dict) for statement in found):
        raise ValueError(f"{PAGE} shows a policy in '{SECTION}' with no list of statements: its layout changed")
    return found


def listed(statement: dict, key: str) -> list[str]:
    """A statement's actions or resources, one given alone as a list of it."""
    value = statement.get(key)
    values = [value] if isinstance(value, str) else value
    if not isinstance(values, list) or not values or not all(isinstance(each, str) for each in values):
        raise ValueError(f"{PAGE} shows a statement in '{SECTION}' whose {key} is no list of names: its layout "
                         f"changed")
    return values


def build(fetch) -> dict:
    body = section(fetch(PAGE))
    said = [sentence for paragraph in PARAGRAPH_RE.findall(body) for sentence in sentences(inline(paragraph))
            if sentence == SENTENCE]
    if len(said) != 1:
        raise ValueError(f"{PAGE} says '{SENTENCE}' {len(said)} times in '{SECTION}', not once: its wording changed")
    allowed = [statement for statement in statements(body) if statement.get("Effect") == "Allow"]
    actions = [action for statement in allowed for action in listed(statement, "Action")]
    if not actions or not all(ACTION_RE.match(action) for action in actions):
        raise ValueError(f"{PAGE} allows actions in '{SECTION}' that are no Bedrock actions: its layout changed")
    inference = sorted({action for action in actions if INFERENCE_RE.match(action)})
    guarding = [statement for statement in allowed if all(GUARDRAIL_RE.match(resource)
                                                          for resource in listed(statement, "Resource"))]
    guarding_actions = sorted({action for statement in guarding for action in listed(statement, "Action")})
    if not inference or len(guarding_actions) != 1 or guarding_actions[0] in inference:
        raise ValueError(f"{PAGE} allows {inference} for inference and {guarding_actions} on a guardrail in "
                         f"'{SECTION}', not inference actions and one other on a guardrail: its layout changed")
    resources = sorted({resource for statement in guarding for resource in listed(statement, "Resource")})
    return {
        "_source": {
            "pages": [PAGE],
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The title of the guardrail permissions page's section on invoking guardrails and its sentence "
                    "saying what its statement allows, the inference actions the statement allows, and the one "
                    "action it allows on a guardrail with the resource it allows it on, its placeholders as the page "
                    "gives them.",
        },
        "section": SECTION,
        "sentence": SENTENCE,
        "inference": inference,
        "guardrail": {"action": guarding_actions[0], "resources": resources},
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """The guardrail permissions page, by URL."""
    return {PAGE: fetch(PAGE)}


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, (PAGE,), FIELDS, fetch, build,
                                "the Amazon Bedrock user guide", "iam-authorized-actions-sync",
                                lambda built: f"{built['guardrail']['action']} beside {', '.join(built['inference'])}")


if __name__ == "__main__":
    sys.exit(main())
