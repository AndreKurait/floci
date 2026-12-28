#!/usr/bin/env python3
"""Vendor which request member carries each EventBridge condition key a rule's or a publish's request takes into
tools/aws/sources/eventbridge-condition-keys.json, a source of the request condition key table.

AWS's Service Reference gives PutRule the keys `events:source`, `events:detail-type` and the `events:detail.*` keys,
and PutTargets `events:TargetArn`, without saying where a request carries them, and botocore does not say it either:
it models PutRule's EventPattern as a string ("The event pattern") and PutTargets' Targets as the targets it adds.
EventBridge's user guide says, in its table of condition keys, what each one holds:

    events:source        Use source for the literal string for the source field of the event such as "aws.ec2"
    events:TargetArn     For target-arn, use the ARN of the target for the rule

and that the event's fields are those of the event pattern of the rule PutRule creates, and the target the one a
rule is given:

    Policy B allows PutRule only if the event pattern of the rule being created matches Amazon EC2 events.
    EventPattern is a mandatory argument to PutRule.
    ... you must also add a target to a rule.
    To grant access to a specific resource, use the events:TargetArn condition key.

    https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-use-conditions.html

This script copies each key's row of that table as it stands, with the sentence saying where its value is, and gives
each key whose row names a field of the event that field, read from PutRule's EventPattern, and the key whose row names
the ARN of the target, read from each of PutTargets' Targets. A row naming neither is not read.

The reference gives PutEvents `events:source` and `events:detail-type` too. The guide's table of the keys of the Custom
Event Bus says what each holds on the operations it is supplied on, and its example policy for a custom bus of the
classic API conditions PutEvents on both:

    events:source        The event's source, or the source being forwarded      PutEvents, CreateEventSource, ...
    events:detail-type   The event's detail type                                 PutEvents

    ... permission to publish events to the central-event-bus in account 123456789012, but only for events with a
    source value set to com.exampleCorp.webStore and a detail-type set to newOrderCreated.

    https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-custom-bus-access-actions.html
    https://docs.aws.amazon.com/eventbridge/latest/userguide/
        eb-event-bus-example-policy-cross-account-custom-bus-source.html

So each key the table supplies on PutEvents, whose value is a field of the event in words ("The event's detail type"),
and that the example policy conditions PutEvents on, is read from the member named as those words are, joined
(`DetailType`), with the table's row and the example's sentence copied as they stand.

The reference gives the operations on a rule `events:creatorAccount`, which no request carries. The guide's table says
the account it holds, and DescribeRule's reference page the member of the rule holding it, for a rule another account
put on the bus too:

    events:creatorAccount   For creatorAccount, use the account ID for the account that created the rule.

    CreatedBy   The account ID of the user that created the rule. If you use PutRule to put a rule on an event bus in
                another account, ... the value for CreatedBy is the account ID as the account that created the rule ...

    https://docs.aws.amazon.com/eventbridge/latest/APIReference/API_DescribeRule.html

So the key is read from that member of the rule a request names (`records`), and is the caller's account on the PutRule
that creates one. Nothing in the output is written by hand; regen_request_condition_keys.py reads it to give the table
those members, and regen_iam_request_resources.py to give it the rule's.

Run from anywhere in the repo:
    python3 tools/aws/fetch_eventbridge_conditions.py           # rewrite the vendored file from the page
    python3 tools/aws/fetch_eventbridge_conditions.py --verify  # online: the file still says what the page does
"""
from __future__ import annotations

import argparse
import html
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import http_fetch

PAGE = "https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-use-conditions.html"
ACCESS_PAGE = "https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-custom-bus-access-actions.html"
EXAMPLE_PAGE = ("https://docs.aws.amazon.com/eventbridge/latest/userguide/"
                "eb-event-bus-example-policy-cross-account-custom-bus-source.html")
RULE_PAGE = "https://docs.aws.amazon.com/eventbridge/latest/APIReference/API_DescribeRule.html"
# The pages `stale` takes, in its order.
PAGES = (PAGE, ACCESS_PAGE, EXAMPLE_PAGE, RULE_PAGE)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/eventbridge-condition-keys.json"

# The members the page says carry the keys, each with what a key's row says of its value and the sentences of the page
# that say where the request carries it: a field of the event, read from the event pattern of the rule PutRule
# creates, and the ARN of a target, read from each target PutTargets adds to a rule.
MEMBERS = (
    {"operation": "PutRule", "member": "EventPattern",
     "row": re.compile(r"\bthe literal string for the (?P<field>[A-Za-z][\w.-]*) field of the event\b"),
     "says": (re.compile(r"\bPutRule only if the event pattern of the rule being created\b[^.]*\."),
              re.compile(r"\bEventPattern is a mandatory argument to PutRule\s*\.")),
     "document": True},
    {"operation": "PutTargets", "member": "Targets.*.Arn",
     "row": re.compile(r"\buse the ARN of the target for the rule\b"),
     "says": (re.compile(r"\bpermissions for the events:PutTargets action because[^.]*add a target to a rule\."),
              re.compile(r"\bTo grant access to a specific resource, use the events:TargetArn condition key\.")),
     "document": False},
)
KEY_RE = re.compile(r"^events:[\w./-]+$")
# A publish's key: the operation the Custom Event Bus's table supplies it on, the value it gives it, a field of the
# event in words, and the example's sentence saying the classic API's publish is conditioned on it.
PUBLISH = "PutEvents"
PUBLISHED_RE = re.compile(r"^The event's (?P<words>[a-z]+(?: [a-z]+)*)(?:,|$)")
PUBLISHES_RE = re.compile(r"\bThe following example policy grants\b.*?\bpublish events\b.*?"
                          r"\bonly for events with\b.*?\.(?=\s|$)")
ACCESS_HEADER = ["Condition key", "Value", "Supplied on"]
# The key holding the account that created a rule, the operation creating one, the one describing it, and the member
# of the rule that one's page gives the account at.
CREATES = "PutRule"
DESCRIBES = "DescribeRule"
CREATOR_RE = re.compile(r"\buse the account ID for the account that created the rule\.")
CREATED_BY_RE = re.compile(r"\b(?P<member>[A-Z]\w+) The account ID of the user that created the rule\."
                           r".*?\bthe value for (?P=member) is the account ID as the account that created the rule"
                           r" in the other account\.")


def text(fragment: str) -> str:
    """A fragment of a page as text, spaces collapsed and none left before a full stop."""
    return re.sub(r"\s+([.,])", r"\1", re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", fragment)))).strip()


def body(page: str) -> str:
    """The page's own content, its navigation left out."""
    match = re.search(r'<div id="main-col-body">(?P<body>.*?)(?:<div class="prev-next"|$)', page, re.S)
    return match.group("body") if match else page


def table_rows(page: str, url: str, header: list[str] | None = None) -> list[tuple[str, list[str]]]:
    """Each EventBridge key of the page's first table of condition keys, or of the one whose header is `header`, with
    the text of its row's other cells."""
    for table in re.findall(r"<table[^>]*>(.*?)</table>", body(page), re.S):
        rows, cells_of = [], [[text(cell) for cell in re.findall(r"<t[dh][^>]*>(.*?)</t[dh]>", row, re.S)]
                              for row in re.findall(r"<tr>(.*?)</tr>", table, re.S)]
        if header is not None and (not cells_of or cells_of[0] != header):
            continue
        for cells in cells_of:
            key = cells[0].replace(" ", "") if cells else ""
            if len(cells) > 1 and KEY_RE.match(key):
                rows.append((key, cells[1:]))
        if rows:
            return rows
    raise ValueError(f"{url} has no table of EventBridge condition keys: its layout changed")


def key_rows(page: str) -> list[tuple[str, str]]:
    """Each EventBridge key of the page's table of condition keys, with its row's key and value pair as text."""
    return [(key, cells[0]) for key, cells in table_rows(page, PAGE)]


def conditioned(page: str, action: str) -> set[str]:
    """The keys the conditions of each statement of the page's example policies allowing `action` name."""
    keys = set()
    for listing in re.findall(r"<pre[^>]*>(.*?)</pre>", body(page), re.S):
        policy = json.loads(text(listing))
        for statement in policy.get("Statement", []):
            actions = statement.get("Action", [])
            if action in ([actions] if isinstance(actions, str) else actions):
                keys |= {key for operator in statement.get("Condition", {}).values() for key in operator}
    return keys


def published_keys(access: str, example: str) -> list[dict]:
    """Each key the Custom Event Bus's table supplies on PutEvents as a field of the event in words, and the example
    policy conditions the classic API's PutEvents on: read from the member named as the words are, joined."""
    said = PUBLISHES_RE.search(text(body(example)))
    if said is None:
        raise ValueError(f"{EXAMPLE_PAGE} no longer says which events its policy lets a caller publish: its layout "
                         f"changed")
    allowed = conditioned(example, f"events:{PUBLISH}")
    keys = []
    for key, (value, supplied) in ((key, cells[:2]) for key, cells in table_rows(access, ACCESS_PAGE, ACCESS_HEADER)):
        found = PUBLISHED_RE.search(value)
        if found is None or PUBLISH not in re.split(r",\s*|\s+", supplied) or key not in allowed:
            continue
        keys.append({"key": key, "operation": PUBLISH,
                     "member": "".join(word.capitalize() for word in found.group("words").split()),
                     "row": value, "suppliedOn": supplied, "says": [said.group(0)]})
    missing = sorted(allowed - {key["key"] for key in keys})
    if not keys or missing:
        raise ValueError(f"{ACCESS_PAGE} supplies no key on {PUBLISH} as a field of the event for "
                         f"{', '.join(missing) or 'any key'}, which {EXAMPLE_PAGE} conditions it on: its layout "
                         f"changed")
    return keys


def creator_keys(page: str, rule: str) -> tuple[dict, dict]:
    """The key whose row gives it the account that created a rule: the caller's on the operation creating one, and the
    member of the rule DescribeRule's page says holds that account."""
    rows = [(key, row) for key, row in key_rows(page) if CREATOR_RE.search(row)]
    said = CREATED_BY_RE.search(text(body(rule)))
    if len(rows) != 1 or said is None:
        raise ValueError(f"{PAGE} gives {len(rows)} keys the account that created the rule, and {RULE_PAGE} "
                         f"{'a' if said else 'no'} member holding it: their layout changed")
    key, row = rows[0]
    return ({"key": key, "callerAccount": True, "operations": [CREATES], "row": row},
            {"key": key, "operation": DESCRIBES, "member": said.group("member"), "row": row,
             "says": [said.group(0)]})


def build(fetch) -> dict:
    page = fetch(PAGE)
    content = text(body(page))
    keys = []
    for member in MEMBERS:
        said = [found.group(0) for found in (pattern.search(content) for pattern in member["says"]) if found]
        if len(said) != len(member["says"]):
            raise ValueError(f"{PAGE} no longer says where {member['operation']}'s {member['member']} carries its "
                             f"keys: its layout changed")
        for key, row in key_rows(page):
            found = member["row"].search(row)
            if found is None:
                continue
            entry = {"key": key, "operation": member["operation"], "member": member["member"]}
            if member["document"]:
                entry["field"] = found.group("field")
            keys.append({**entry, "row": row, "says": said})
    if not keys:
        raise ValueError(f"{PAGE} names no key's member: its layout changed")
    keys += published_keys(fetch(ACCESS_PAGE), fetch(EXAMPLE_PAGE))
    created, record = creator_keys(page, fetch(RULE_PAGE))
    return {
        "_source": {
            "page": PAGE,
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each EventBridge key whose row of the page's table of condition keys names a field of the event, "
                    "read from PutRule's EventPattern (field), or the ARN of the target, read from PutTargets' "
                    "Targets[].Arn, with the row and the page's sentences saying so, copied as they stand; and each "
                    "key the Custom Event Bus's table supplies on PutEvents as a field of the event in words, which "
                    "the example policy for a custom bus conditions PutEvents on, read from the member named as the "
                    "words are, joined, with the row and the example's sentence copied as they stand. The key whose "
                    "row gives it the account that created the rule is the caller's account on PutRule, and read from "
                    "the member of the rule DescribeRule's page gives that account (records).",
        },
        "keys": [created, *sorted(keys, key=lambda entry: (entry["operation"], entry["key"]))],
        "records": [record],
    }


def fetch_url(url: str) -> str:
    return http_fetch.get(url, headers={"User-Agent": "floci-tools"}, timeout=60).decode("utf-8")


def stale(vendored: dict, page: str, access: str, example: str, rule: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    now = build({PAGE: page, ACCESS_PAGE: access, EXAMPLE_PAGE: example, RULE_PAGE: rule}.__getitem__)
    return any(vendored.get(part) != now[part] for part in ("keys", "records"))


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the page")
    args = parser.parse_args(argv)
    try:
        pages = {url: fetch(url) for url in PAGES}
    except OSError as e:
        print(f"error: could not read the EventBridge user guide ({e})", file=sys.stderr)
        return 2
    if args.verify:
        vendored = json.loads(OUTPUT.read_text(encoding="utf-8"))
        if stale(vendored, *(pages[url] for url in PAGES)):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the EventBridge user guide does: run "
                  f"tools/aws/fetch_eventbridge_conditions.py and then make request-condition-keys-sync and make "
                  f"iam-request-resources-sync",
                  file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the EventBridge user guide")
        return 0
    built = build(pages.__getitem__)
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['keys'])} keys)")
    return 0


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
