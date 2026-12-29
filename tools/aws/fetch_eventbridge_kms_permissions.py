#!/usr/bin/env python3
"""Vendor what AWS says a caller of Amazon EventBridge, and EventBridge itself, need of AWS KMS for an event bus, an
archive or a connection encrypted with a customer managed key into tools/aws/sources/eventbridge-kms-permissions.json, a
source of the IAM tables.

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
- "To create or update an event bus encrypted using a customer managed key, you must have the following permissions to
  the specified customer managed key", with a list of them.
- "The following example key policy provides the required permissions for an event bus", which allows them to
  events.amazonaws.com. The page on archives has one for an event archive, and the same encryption context.
- Both can be held to the source of a request: the page on key policies says to "add an aws:SourceArn,
  aws:sourceAccount, or kms:EncryptionContext:aws:events:event-bus:arn condition key" so "that EventBridge uses the KMS
  key only for the specified bus or account". The page on archives points to it, though its own example has the
  encryption context alone.

The page on connections lists what "the AWS KMS key policy must grant EventBridge ... on your behalf", with the
condition to hold those requests to: they come through AWS Secrets Manager and carry the ARN of the connection's secret.

https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-encryption-event-bus-cmkey.html
https://docs.aws.amazon.com/eventbridge/latest/userguide/encryption-archives.html
https://docs.aws.amazon.com/eventbridge/latest/userguide/encryption-connections.html
https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-encryption-key-policy.html

The pages name no KMS permission for PutEvents, none that the caller of an archive's operations needs, no refusal an
operation answers and no value of `aws:CalledVia`, so nothing of those is here. The list of rule operations says the
operations "include" those, and nothing here widens it: an operation the page does not list is not checked. The
`kms:ViaService` value of Amazon EventBridge's requests is the one the AWS KMS guide's table gives it, which
tools/aws/sources/kms-condition-keys.json vendors. Each sentence is copied as it stands, with the actions and operations
it names. A page that no longer says it in these words fails rather than dropping a check, and nothing in the output is
written by hand: the generator (`events_forwarded`, `events_key_requests` and `events_principal_keys` of
regen_iam_authorized_actions.py) reads it against the Service Reference.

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
ARCHIVES = "https://docs.aws.amazon.com/eventbridge/latest/userguide/encryption-archives.html"
CONNECTIONS = "https://docs.aws.amazon.com/eventbridge/latest/userguide/encryption-connections.html"
KEY_POLICIES = "https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-encryption-key-policy.html"
PAGES = (GUIDE, ARCHIVES, CONNECTIONS, KEY_POLICIES)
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
# A paragraph and the list right after it.
LISTED_RE = re.compile(r'<p>(?P<paragraph>[^<]*)</p>\s*<div class="itemizedlist">\s*<ul class="itemizedlist">'
                       r'(?P<items>.*?)</ul>', re.S)
BUS_KEY_RE = re.compile(r"^To create or update an event bus encrypted using a customer managed key, you must have the "
                        r"following permissions to the specified customer managed key:$")
KEY_POLICY_RE = re.compile(r"^The following example key policy provides the required permissions for an event "
                           r"(?:bus|archive):$")
ARCHIVE_CONTEXT_RE = re.compile(r"^For event archives, EventBridge uses the same encryption context in all AWS KMS "
                                r"cryptographic operations\.$")
CONNECTION_KEY_RE = re.compile(r"^The AWS KMS key policy must grant EventBridge the following permissions on your "
                               r"behalf:$")
CONNECTION_CONTEXT_RE = re.compile(r"^For connections, EventBridge uses the same encryption context in all AWS KMS "
                                   r"cryptographic operations\.$")
SECRET_PAIR_RE = re.compile(r"^The context includes a single key.value pair, which contains the secret ARN\.$")
SOURCE_RE = re.compile(r"^As a security best practice, add an (?P<keys>[A-Za-z:, -]+) condition key to the AWS KMS key "
                       r"policy\.$")
SOURCE_HOLDS_RE = re.compile(r"^The IAM global condition key helps ensure that EventBridge uses the KMS key only for "
                             r"the specified bus or account\.$")
KMS_ACTION_RE = re.compile(r"^kms:[A-Za-z]+\*?$")
CONTEXT_CONDITION = "kms:EncryptionContext:"


def sentences(page: str) -> list[str]:
    """Each sentence of each paragraph of the page's own content."""
    return [each for paragraph in re.findall(r"<p>(.*?)</p>", body(page), re.S)
            for each in re.split(r"(?<=\.)\s+", text(paragraph))]


def _one(said: list[str], pattern: re.Pattern, what: str, url: str = GUIDE) -> re.Match:
    found = [match for match in map(pattern.search, said) if match]
    if len(found) != 1:
        raise ValueError(f"{url} no longer says {what} once, as it did: its wording changed")
    return found[0]


def _listed(page: str, pattern: re.Pattern, what: str, url: str) -> tuple[str, list[str]]:
    """The one paragraph of the page that `pattern` matches, and the AWS KMS actions listed after it."""
    found = [(text(paragraph), [text(item) for item in re.findall(r"<li[^>]*>(.*?)</li>", items, re.S)])
             for paragraph, items in LISTED_RE.findall(body(page)) if pattern.match(text(paragraph))]
    if len(found) != 1:
        raise ValueError(f"{url} no longer lists {what} once: its wording or layout changed")
    sentence, actions = found[0]
    if not actions or not all(map(KMS_ACTION_RE.match, actions)) or len(set(actions)) != len(actions):
        raise ValueError(f"{url} lists {actions} as {what}, which are not AWS KMS actions")
    return sentence, actions


def _examples(page: str) -> list[str]:
    """The text of each example of the page, without the label of its copy button."""
    return [text(example) for example in re.findall(r"<pre[^>]*>(.*?)</pre>", body(page), re.S)]


def of_the_key_policy(page: str, what: str, url: str) -> dict:
    """What the example key policy allows EventBridge itself, by the principal, and what the page lists as that, with
    the condition keys it holds those requests to."""
    sentence, listed = _listed(page, KEY_POLICY_RE, f"what the key policy of {what} allows", url)
    policies = [json.loads(example) for example in _examples(page) if '"Statement"' in example]
    if len(policies) != 1:
        raise ValueError(f"{url} no longer has one example key policy: its layout changed")
    statements = policies[0]["Statement"]
    principals = {json.dumps(statement["Principal"]) for statement in statements}
    actions = [action for statement in statements for action in statement["Action"]]
    if len(principals) != 1 or any(statement["Effect"] != "Allow" for statement in statements) \
            or [action.removesuffix("*") for action in actions] != listed:
        raise ValueError(f"{url} lists {listed} as what a key policy has to allow, and its example allows {actions} to "
                         f"{sorted(principals)}")
    return {"sentence": sentence, "principal": statements[0]["Principal"]["Service"], "needed": actions,
            "conditions": sorted({key for statement in statements for held in statement.get("Condition", {}).values()
                                  for key in held})}


def source_conditions(page: str, archives: str) -> dict:
    """The condition keys that hold a key policy to the event bus or the account EventBridge uses the key for, on a page
    the one on archives points to."""
    said = sentences(page)
    keys = _one(said, SOURCE_RE, "which condition keys hold a key policy to an event bus", KEY_POLICIES)
    holds = _one(said, SOURCE_HOLDS_RE, "what those condition keys hold it to", KEY_POLICIES).group(0)
    if f'href="./{KEY_POLICIES.rsplit("/", 1)[1]}#' not in body(archives):
        raise ValueError(f"{ARCHIVES} no longer points to {KEY_POLICIES} for the condition keys of an archive's key")
    return {"sentence": keys.group(0), "holds": holds,
            "conditions": re.findall(r"[a-z]+:[A-Za-z:-]+", keys.group("keys"))}


def archive_context(page: str) -> dict:
    """That an archive's requests carry the event bus ARN as the one-pair context, and under which key."""
    said = sentences(page)
    sentence = _one(said, ARCHIVE_CONTEXT_RE, "which encryption context an archive's requests carry", ARCHIVES).group(0)
    pair = _one(said, PAIR_RE, "that the context is a single pair holding the event bus ARN", ARCHIVES).group(0)
    conditions = {match.group("condition") for example in _examples(page) for match in CONDITION_RE.finditer(example)}
    if len(conditions) != 1:
        raise ValueError(f"{ARCHIVES} no longer gives one encryption context condition key: its layout changed")
    return {"sentence": sentence, "pair": pair, "key": conditions.pop().removeprefix(CONTEXT_CONDITION)}


def connection_key(page: str) -> dict:
    """What a connection's key policy has to grant EventBridge on the caller's behalf, and what its example condition
    holds those requests to: the service they come through and the pair of the encryption context."""
    sentence, needed = _listed(page, CONNECTION_KEY_RE, "what EventBridge needs on a connection's key", CONNECTIONS)
    said = sentences(page)
    context = _one(said, CONNECTION_CONTEXT_RE, "which encryption context a connection's requests carry",
                   CONNECTIONS).group(0)
    pair = _one(said, SECRET_PAIR_RE, "that the context is a single pair holding the secret ARN", CONNECTIONS).group(0)
    blocks = [json.loads("{" + example + "}")["Condition"] for example in _examples(page)
              if example.startswith('"Condition"')]
    keys = {key: value for block in blocks for held in block.values() for key, value in held.items()}
    pairs = [key.removeprefix(CONTEXT_CONDITION) for key in keys if key.startswith(CONTEXT_CONDITION)]
    if len(blocks) != 1 or len(pairs) != 1 or "kms:ViaService" not in keys:
        raise ValueError(f"{CONNECTIONS} no longer has one example condition with the service and the encryption "
                         f"context of a connection's requests, but {keys}")
    return {"sentence": sentence, "needed": needed, "viaService": keys["kms:ViaService"],
            "context": {"sentence": context, "pair": pair, "key": pairs[0]}}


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
            "note": "What the pages say a caller of EventBridge and EventBridge itself need of AWS KMS for an event "
                    "bus, an archive or a connection encrypted with a customer managed key, and the encryption context "
                    "EventBridge uses, as they stand.",
        },
        "ruleOperations": rule_operations(guide),
        "encryptionContext": encryption_context(guide),
        "busKey": dict(zip(("sentence", "needed"), _listed(
            guide, BUS_KEY_RE, "what the caller of CreateEventBus and UpdateEventBus needs", GUIDE), strict=True)),
        "busKeyPolicy": of_the_key_policy(guide, "an event bus", GUIDE),
        "archiveKeyPolicy": of_the_key_policy(pages[ARCHIVES], "an event archive", ARCHIVES),
        "archiveContext": archive_context(pages[ARCHIVES]),
        "sourceConditions": source_conditions(pages[KEY_POLICIES], pages[ARCHIVES]),
        "connectionKey": connection_key(pages[CONNECTIONS]),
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
                print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the Amazon EventBridge pages do: "
                      f"run tools/aws/fetch_eventbridge_kms_permissions.py and then make iam-authorized-actions-sync",
                      file=sys.stderr)
                return 1
            print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the Amazon EventBridge pages")
            return 0
        built = build(pages)
    except (OSError, ValueError) as e:
        print(f"error: could not read the Amazon EventBridge pages ({e})", file=sys.stderr)
        return 2
    OUTPUT.write_text(json.dumps(built, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
