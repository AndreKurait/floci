#!/usr/bin/env python3
"""Vendor what AWS says an EventBridge Scheduler schedule encrypted with a customer managed key needs of AWS KMS into
tools/aws/sources/scheduler-kms-permissions.json, a source of the IAM tables.

Neither the Service Reference nor botocore says so. The EventBridge Scheduler user guide does, on its page "Encryption
at rest in EventBridge Scheduler":

- of "any principal (users, groups, or roles) that calls the EventBridge Scheduler API when creating a schedule":
  "kms:DescribeKey - Required in order to validate that the key you provide is a symmetric encryption KMS key.",
  "kms:GenerateDataKey - Required in order to generate the data key that EventBridge Scheduler uses to perform client
  side encryption." and "kms:Decrypt - Required decrypt the encrypted data key that EventBridge Scheduler stores
  together with your encrypted data.";
- of the schedule's execution role: the last of them, "to provide access to EventBridge Scheduler to call the AWS KMS
  API when decrypting your data";
- in the AWS CloudTrail event of such a decryption: the encryption context, one pair holding the schedule's ARN, and the
  identity making the request, a session of the execution role that no service is named to have invoked.

    https://docs.aws.amazon.com/scheduler/latest/UserGuide/encryption-rest.html

Each sentence is copied as it stands, with the action it names; of the event, only its name, its identity's type, what
invoked it and its encryption context, the ARN as the type of its resource. The page names no operation, so the output
doesn't either: the generator (`regen_iam_authorized_actions.scheduler_forwarded`) reads them from botocore's model. A
page in any other form is refused, so a reworded page fails rather than dropping a check. Nothing in the output is
written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_scheduler_kms_permissions.py           # rewrite the vendored file from the page
    python3 tools/aws/fetch_scheduler_kms_permissions.py --verify  # online: the file still says what it does
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

from fetch_aps_kms_permissions import ARN_RE, blocks, fetch_url, one, section

PAGE = "https://docs.aws.amazon.com/scheduler/latest/UserGuide/encryption-rest.html"
CALLER_SECTION = "key-management-iam-permissions-identity-based"
ROLE_SECTION = "key-management-iam-permissions-execution-role"
EVENT_SECTION = "key-management-cloud-trail"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/scheduler-kms-permissions.json"

CALLER_RE = re.compile(r"^You must add the following AWS KMS actions to the permission policy associated with any "
                       r"principal \(users, groups, or roles\) that calls the EventBridge Scheduler API when creating "
                       r"a schedule\.$")
ROLE_RE = re.compile(r"^You must add the following action to your schedule's execution role permissions policy to "
                     r"provide access to EventBridge Scheduler to call the AWS KMS API when decrypting your data\.$")
ACTION = r"^(?P<action>kms:\w+) \W "
VALIDATES_RE = re.compile(ACTION + r"Required in order to validate that the key you provide is a symmetric encryption "
                                   r"KMS key\.$")
ENCRYPTS_RE = re.compile(ACTION + r"Required in order to generate the data key that EventBridge Scheduler uses to "
                                  r"perform client side encryption\.$")
DECRYPTS_RE = re.compile(ACTION + r"Required (?:to )?decrypt the encrypted data key that EventBridge Scheduler stores "
                                  r"together with your encrypted data\.$")


def needed(fragment: str, pattern: re.Pattern, what: str) -> dict:
    """The one sentence on the action `what` needs of AWS KMS."""
    match, sentence = one(fragment, pattern, f"what {what} needs of AWS KMS", PAGE)
    return {"sentence": sentence, "action": match.group("action")}


def permissions(page: str, anchor: str, who: re.Pattern, uses: dict[str, tuple[re.Pattern, str]]) -> dict:
    """Whom the page's section under `anchor` gives AWS KMS actions, and each of `uses`, which have to be all."""
    fragment = section(page, anchor, PAGE)
    said = {"sentence": one(fragment, who, "who needs the actions", PAGE)[1],
            **{use: needed(fragment, pattern, what) for use, (pattern, what) in uses.items()}}
    listed = re.findall(r"<li\b[^>]*>(.*?)</li>", fragment, re.S)
    given = [item for item in listed if re.search(r"<code\b[^>]*>kms:", item)]
    if len(given) != len(uses):
        raise ValueError(f"{PAGE} gives {len(given)} AWS KMS actions under {anchor}, not {len(uses)}: its list changed")
    return said


def event(page: str) -> dict:
    """The page's AWS CloudTrail event of a decryption: its name, whose request it is and its encryption context."""
    given = blocks(section(page, EVENT_SECTION, PAGE))
    if len(given) != 1:
        raise ValueError(f"{PAGE} gives {len(given)} AWS CloudTrail events, not one: its layout changed")
    record = json.loads(given[0])
    context = record["requestParameters"]["encryptionContext"]
    if record["eventSource"] != "kms.amazonaws.com" or len(context) != 1:
        raise ValueError(f"{PAGE} gives an event of {record['eventSource']} with the encryption context {context}, not "
                         f"one of AWS KMS with one pair")
    (key, arn), = context.items()
    named = ARN_RE.match(arn)
    if named is None:
        raise ValueError(f"{PAGE} gives its encryption context the value {arn}, not an ARN")
    identity = record["userIdentity"]
    return {"name": record["eventName"], "identity": identity["type"],
            "issuer": identity["sessionContext"]["sessionIssuer"]["type"], "invokedBy": identity.get("invokedBy"),
            "encryptionContext": {"key": key, "service": named.group("service"), "resource": named.group("type")}}


def build(page: str) -> dict:
    return {
        "_source": {
            "page": PAGE,
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The EventBridge Scheduler user guide's sentences on the AWS KMS actions the principal calling "
                    "Scheduler and a schedule's execution role need for a customer managed key, copied as they stand, "
                    "and what its AWS CloudTrail event of a decryption says of the request.",
        },
        "caller": permissions(page, CALLER_SECTION, CALLER_RE, {
            "validates": (VALIDATES_RE, "Scheduler's look at the key"),
            "encrypts": (ENCRYPTS_RE, "Scheduler's encryption"),
            "decrypts": (DECRYPTS_RE, "Scheduler's decryption for a caller")}),
        "executionRole": permissions(page, ROLE_SECTION, ROLE_RE, {
            "decrypts": (DECRYPTS_RE, "Scheduler's decryption for a delivery")}),
        "event": event(page),
    }


def fetch_all(fetch=fetch_url) -> str:
    return fetch(PAGE)


def stale(vendored: dict, page: str) -> bool:
    """Whether the page now says something other than the vendored file, its date aside."""
    built = build(page)
    return any(vendored.get(key) != built[key] for key in built if key != "_source")


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the page")
    args = parser.parse_args(argv)
    try:
        page = fetch_all(fetch)
        built = build(page)
    except (OSError, ValueError) as error:
        print(f"error: {error}", file=sys.stderr)
        return 2
    if args.verify:
        if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), page):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what {PAGE} does: run "
                  f"tools/aws/fetch_scheduler_kms_permissions.py and then make iam-authorized-actions-sync",
                  file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches {PAGE}")
        return 0
    OUTPUT.write_text(json.dumps(built, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
