#!/usr/bin/env python3
"""Vendor what AWS says a caller of Amazon EventBridge rule operations on an event bus encrypted with a customer managed
key needs of AWS KMS into tools/aws/sources/eventbridge-kms-permissions.json, a source of the IAM tables.

The Service Reference lists DescribeRule, PutRule and the other rule operations as authorized by their own events:
action alone, and botocore says nothing of AWS KMS. The EventBridge User Guide does, on its page on encrypting event
buses with AWS KMS keys, in the words of two paragraphs:

- "In addition, to perform certain event bus actions on an event bus encrypted using a customer managed key, you must
  have kms:Decrypt permission for the specified customer managed key. These actions include:", with the operations as
  a list: DescribeRule, DisableRule, EnableRule, ListRules, ListTargetsByRule, PutRule, ListRuleNamesByTarget and
  PutTargets.
- The encryption context: "For event buses, EventBridge uses the same encryption context in all AWS KMS cryptographic
  operations", a single pair under the key aws:events:event-bus:arn, which the condition key
  kms:EncryptionContext:aws:events:event-bus:arn matches, holding the event bus ARN.

https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-encryption-event-bus-cmkey.html

The page names no KMS permission for PutEvents, no refusal an operation answers, none of the requests the service makes
as its own principal and no value of `aws:CalledVia`, so the generator carries none of those. Its list says the
operations "include" those, and nothing here widens it: an operation the page does not list is not checked. The
`kms:ViaService` value of Amazon EventBridge's requests is the one the AWS KMS guide's table gives it, which
tools/aws/sources/kms-condition-keys.json vendors. Each sentence is copied as it stands, with the actions and operations
it names. A page that no longer says it in these words fails rather than dropping a check, and nothing in the output is
written by hand: the generator (`regen_iam_authorized_actions.events_forwarded`) reads it against the Service
Reference.

Run from anywhere in the repo:
    python3 tools/aws/fetch_eventbridge_kms_permissions.py           # rewrite the vendored file
    python3 tools/aws/fetch_eventbridge_kms_permissions.py --verify  # online: the file still says it
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

from fetch_secretsmanager_required_permissions import body, fetch_url, text

GUIDE = "https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-encryption-event-bus-cmkey.html"
PAGES = (GUIDE,)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/eventbridge-kms-permissions.json"

RULES_RE = re.compile(r"^In addition, to perform certain event bus actions on an event bus encrypted using a customer "
                      r"managed key, you must have (?P<needed>kms:[A-Za-z*]+) permission for the specified customer "
                      r"managed key\.$")
RULES_LIST_RE = re.compile(r'<p>(?P<paragraph>In addition, to perform certain event bus actions.*?)</p>\s*'
                           r'<div class="itemizedlist">\s*<ul class="itemizedlist">(?P<items>.*?)</ul>', re.S)
CONTEXT_RE = re.compile(r"^For event buses, EventBridge uses the same encryption context in all AWS KMS cryptographic "
                        r"operations\.$")
PAIR_RE = re.compile(r"^The context includes a single key.value pair, which contains the event bus ARN\.$")
CONDITION_RE = re.compile(r'"(?P<condition>kms:EncryptionContext:aws:events:event-bus:arn)":\s*"')
OPERATION_RE = re.compile(r"^[A-Z][A-Za-z]+$")


def sentences(page: str) -> list[str]:
    """Each sentence of each paragraph of the page's own content."""
    return [each for paragraph in re.findall(r"<p>(.*?)</p>", body(page), re.S)
            for each in re.split(r"(?<=\.)\s+", text(paragraph))]


def _one(said: list[str], pattern: re.Pattern, what: str) -> re.Match:
    found = [match for match in map(pattern.search, said) if match]
    if len(found) != 1:
        raise ValueError(f"{GUIDE} no longer says {what} once, as it did: its wording changed")
    return found[0]


def rule_operations(page: str) -> dict:
    """What the caller of the listed rule operations needs of AWS KMS, and the operations, in the order the page lists
    them."""
    match = _one(sentences(page), RULES_RE, "what the caller of an event bus action needs of AWS KMS")
    lists = RULES_LIST_RE.findall(body(page))
    if len(lists) != 1:
        raise ValueError(f"{GUIDE} no longer lists the event bus actions after that sentence once: its layout changed")
    operations = [text(item) for item in re.findall(r"<li[^>]*>(.*?)</li>", lists[0][1], re.S)]
    if not operations or not all(OPERATION_RE.match(operation) for operation in operations) or len(
            set(operations)) != len(operations):
        raise ValueError(f"{GUIDE} lists the event bus actions {operations}, which are not operation names")
    return {"sentence": match.group(0), "needed": re.findall(r"kms:[A-Za-z*]+", match.group("needed")),
            "operations": operations}


def encryption_context(page: str) -> dict:
    """That every AWS KMS call carries the event bus ARN as the one-pair context, under which key, and the condition
    key."""
    said = sentences(page)
    sentence = _one(said, CONTEXT_RE, "that EventBridge uses one encryption context in all AWS KMS operations").group(0)
    pair = _one(said, PAIR_RE, "that the context is a single pair holding the event bus ARN").group(0)
    conditions = {match.group("condition") for pre in re.findall(r"<pre[^>]*>(.*?)</pre>", body(page), re.S)
                  for match in CONDITION_RE.finditer(text(pre))}
    if len(conditions) != 1:
        raise ValueError(f"{GUIDE} no longer gives one encryption context condition key in its example: its layout "
                         f"changed")
    condition = conditions.pop()
    return {"sentence": sentence, "pair": pair, "key": condition.removeprefix("kms:EncryptionContext:"),
            "conditionKey": condition}


def build(pages: dict[str, str]) -> dict:
    """The vendored file from each page, by URL."""
    guide = pages[GUIDE]
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "What the page says a caller of an event bus's rule operations needs of AWS KMS when the bus is "
                    "encrypted with a customer managed key, and the encryption context EventBridge uses, as it stands.",
        },
        "ruleOperations": rule_operations(guide),
        "encryptionContext": encryption_context(guide),
    }


def fetch_all(fetch=fetch_url) -> tuple[dict[str, str]]:
    """Every page `build` reads, by URL."""
    return ({url: fetch(url) for url in PAGES},)


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the pages now say something other than the vendored file, its date aside."""
    built = build(pages)
    return any(vendored.get(key) != built[key] for key in built if key != "_source")


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the pages")
    args = parser.parse_args(argv)
    try:
        (pages,) = fetch_all(fetch)
        if args.verify:
            if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), pages):
                print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the Amazon EventBridge page does: "
                      f"run tools/aws/fetch_eventbridge_kms_permissions.py and then make iam-authorized-actions-sync",
                      file=sys.stderr)
                return 1
            print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the Amazon EventBridge page")
            return 0
        built = build(pages)
    except (OSError, ValueError) as e:
        print(f"error: could not read the Amazon EventBridge page ({e})", file=sys.stderr)
        return 2
    OUTPUT.write_text(json.dumps(built, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
