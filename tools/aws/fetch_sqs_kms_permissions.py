#!/usr/bin/env python3
"""Vendor what AWS says a caller of an Amazon SQS queue encrypted with a customer managed key needs of AWS KMS into
tools/aws/sources/sqs-kms-permissions.json, a source of the IAM tables.

The Service Reference lists SendMessage as authorized by sqs:SendMessage alone, and botocore says nothing of AWS KMS.
The Amazon SQS developer guide does, on its page on key management, in the words of each paragraph:

- Producers: "When the data key reuse period expires, the producer's next call to SendMessage or SendMessageBatch also
  triggers calls to kms:Decrypt and kms:GenerateDataKey. ... Therefore, the producer must have the kms:Decrypt and
  kms:GenerateDataKey permissions for the KMS key."
- Consumers: "the consumer's next call to ReceiveMessage also triggers a call to kms:Decrypt ... Therefore, the consumer
  must have the kms:Decrypt permission for any KMS key that is used to encrypt the messages in the specified queue. If
  the queue acts as a dead-letter queue, the consumer must also have the kms:Decrypt permission for any KMS key that is
  used to encrypt the messages in the source queue."
- AWS services sending to the queue (Amazon CloudWatch Events, Amazon S3 event notifications, Amazon SNS topic
  subscriptions): the key policy's statement allowing the service principal the actions its example gives.
- The data key reuse period: how long Amazon SQS reuses a data key before it calls AWS KMS again, which the guide's page
  on encryption at rest gives the range and default of (60 to 86,400 seconds, 300 by default).
- A message stays encrypted with the key it was sent under, whatever happens to the queue's key or its encryption after
  ("Any encrypted message remains encrypted even if the encryption of its queue is disabled"), and an encrypted queue
  rejects anonymous requests.

https://docs.aws.amazon.com/AWSSimpleQueueService/latest/SQSDeveloperGuide/sqs-key-management.html
https://docs.aws.amazon.com/AWSSimpleQueueService/latest/SQSDeveloperGuide/sqs-server-side-encryption.html

and the error a caller the key refuses gets, in its page on troubleshooting access denied:

https://docs.aws.amazon.com/AWSSimpleQueueService/latest/SQSDeveloperGuide/troubleshooting-access-denied.html

AWS Lambda's page on SQS event source mappings says what the function's execution role needs for an encrypted queue:

https://docs.aws.amazon.com/lambda/latest/dg/services-sqs-configure.html

The `kms:ViaService` value of Amazon SQS's requests is the one the AWS KMS guide's table gives it, which
tools/aws/sources/kms-condition-keys.json vendors. Each sentence is copied as it stands, with the actions, operations
and principals it names. A page that no longer says it in these words fails rather than dropping a check, and nothing in
the output is written by hand: the generator (`regen_iam_authorized_actions.sqs_forwarded`) reads it against the Service
Reference.

Run from anywhere in the repo:
    python3 tools/aws/fetch_sqs_kms_permissions.py           # rewrite the vendored file
    python3 tools/aws/fetch_sqs_kms_permissions.py --verify  # online: the file still says it
"""
from __future__ import annotations

import argparse
import html
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

from fetch_secretsmanager_required_permissions import body, fetch_url, text

GUIDE = "https://docs.aws.amazon.com/AWSSimpleQueueService/latest/SQSDeveloperGuide/"
KEY_MANAGEMENT = GUIDE + "sqs-key-management.html"
ENCRYPTION = GUIDE + "sqs-server-side-encryption.html"
TROUBLESHOOTING = GUIDE + "troubleshooting-access-denied.html"
LAMBDA = "https://docs.aws.amazon.com/lambda/latest/dg/services-sqs-configure.html"
PAGES = (KEY_MANAGEMENT, ENCRYPTION, TROUBLESHOOTING, LAMBDA)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/sqs-kms-permissions.json"

KMS_ACTIONS = r"kms:[A-Za-z]+(?: and kms:[A-Za-z]+)*"
OPERATIONS = r"[A-Z][A-Za-z]+(?: or [A-Z][A-Za-z]+)*"
PRODUCER_RE = re.compile(
    rf"^When the data key reuse period expires, the producer's next call to (?P<operations>{OPERATIONS}) also triggers "
    rf"calls to (?P<triggered>{KMS_ACTIONS})\. .*? Therefore, the producer must have the (?P<needed>{KMS_ACTIONS}) "
    rf"permissions for the KMS key\.")
CONSUMER_RE = re.compile(
    rf"^When the data key reuse period expires, the consumer's next call to (?P<operations>{OPERATIONS}) also triggers "
    rf"a call to (?P<triggered>{KMS_ACTIONS}), .*? Therefore, the consumer must have the (?P<needed>{KMS_ACTIONS}) "
    rf"permission for any KMS key that is used to encrypt the messages in the specified queue\. "
    rf"(?P<dead_letter>If the queue acts as a dead-letter queue, the consumer must also have the "
    rf"(?P<dead_letter_needed>{KMS_ACTIONS}) permission for any KMS key that is used to encrypt the messages in the "
    rf"source queue\.)")
PRINCIPAL_RE = re.compile(r"^(?P<service>[a-z0-9-]+)\.amazonaws\.com$")
REUSE_RE = re.compile(
    r"^The length of time, in seconds, for which Amazon SQS can reuse a data key to encrypt or decrypt messages before "
    r"calling AWS KMS again\. An integer representing seconds, between (?P<minimum>[\d,]+) seconds \([^)]*\) and "
    r"(?P<maximum>[\d,]+) seconds \([^)]*\)\. The default is (?P<default>[\d,]+) \([^)]*\)\.")
CACHED_RE = re.compile(r"^In the unlikely event of being unable to reach AWS KMS, Amazon SQS continues to use the "
                       r"cached data key until a connection is reestablished\.$")
SENT_AFTER_RE = re.compile(r"^A message is encrypted only if it is sent after the encryption of a queue is enabled\. "
                           r"Amazon SQS doesn't encrypt backlogged messages\.$")
REMAINS_RE = re.compile(r"^Any encrypted message remains encrypted even if the encryption of its queue is disabled\.$")
MOVED_RE = re.compile(r"^When Amazon SQS moves a message from an? (?P<from>encrypted|unencrypted) source queue to an? "
                      r"(?P<to>encrypted|unencrypted) dead-letter queue, the message remains (?P<stays>encrypted|"
                      r"unencrypted)\.$")
ANONYMOUS_RE = re.compile(r"With SSE enabled, anonymous SendMessage and ReceiveMessage requests to the encrypted "
                          r"queue will be rejected\.")
REUSED_RE = re.compile(r"^The data key reuse period defines the maximum duration for Amazon SQS to reuse the same data "
                       r"key\.")
CACHED_SEPARATELY_RE = re.compile(r"^Although the data key is cached separately for encryption and for decryption, "
                                  r"the reuse period applies to both copies of the data key\.$")
NEXT_CALLS_RE = re.compile(
    r"^When the data key reuse period ends, the next call to SendMessage or SendMessageBatch typically triggers a call "
    r"to the AWS KMS GenerateDataKey method to get a new data key\. Also, the next calls to SendMessage and "
    r"ReceiveMessage will each trigger a call to AWS KMS Decrypt to verify the integrity of the data key before using "
    r"it\.$")
NOT_SHARED_RE = re.compile(r"^Principals \(AWS accounts or users\) don't share data keys \(messages sent by unique "
                           r"principals always get unique data keys\)\.")
OLD_KEY_RE = re.compile(
    r"^When changing the KMS key for encrypting your Amazon SQS messages, be aware that existing messages encrypted "
    r"with the old KMS key will remain encrypted with that key\. .*? its key policy grants Amazon SQS the permissions "
    rf"for (?P<needed>{KMS_ACTIONS})\.")
DENIED_RE = re.compile(r"An error occurred \((?P<code>KMS\.[A-Za-z]+)\) when calling the (?P<operation>[A-Za-z]+) "
                       r"operation: (?P<message>User: \S+ is not authorized to perform: (?P<action>kms:[A-Za-z]+) on "
                       r"resource: \S+ with an explicit deny\.)")
LAMBDA_RE = re.compile(r"^Optionally, if you're using an encrypted queue, you also need to add the following "
                       r"permission to your execution role:$")


def paragraphs(page: str) -> list[str]:
    """The text of each paragraph of the page's own content."""
    return [text(paragraph) for paragraph in re.findall(r"<p>(.*?)</p>", body(page), re.S)]


def _one(page_url: str, sentences: list[str], pattern: re.Pattern, what: str) -> re.Match:
    found = [match for match in map(pattern.match, sentences) if match]
    if len(found) != 1:
        raise ValueError(f"{page_url} no longer says {what} once, as it did: its wording changed")
    return found[0]


def _actions(said: str) -> list[str]:
    return re.findall(r"kms:[A-Za-z]+", said)


def producer(page: str) -> dict:
    """The operations that call AWS KMS for a producer, the actions each triggers and the actions the producer needs."""
    match = _one(KEY_MANAGEMENT, paragraphs(page), PRODUCER_RE, "what a producer needs of AWS KMS")
    return {"sentence": match.group(0), "operations": match.group("operations").split(" or "),
            "triggered": _actions(match.group("triggered")), "needed": _actions(match.group("needed"))}


def consumer(page: str) -> dict:
    """The operation that calls AWS KMS for a consumer, the action it triggers, the action the consumer needs and the
    one it needs for the keys of a dead-letter queue's source queues."""
    match = _one(KEY_MANAGEMENT, paragraphs(page), CONSUMER_RE, "what a consumer needs of AWS KMS")
    return {"sentence": match.group(0), "operations": match.group("operations").split(" or "),
            "triggered": _actions(match.group("triggered")), "needed": _actions(match.group("needed")),
            "deadLetter": {"sentence": match.group("dead_letter"),
                           "needed": _actions(match.group("dead_letter_needed"))}}


def _policy_statements(page: str) -> list[dict]:
    statements = []
    for pre in re.findall(r"<pre[^>]*>(.*?)</pre>", body(page), re.S):
        block = html.unescape(re.sub(r"<[^>]+>", "", pre))
        try:
            parsed = json.loads(block)
        except ValueError:
            continue
        found = parsed.get("Statement") if isinstance(parsed, dict) else None
        statements.extend(each for each in (found if isinstance(found, list) else [found]) if isinstance(each, dict))
    return statements


def event_sources(page: str) -> dict:
    """The statement the page has a key policy add for an AWS service sending to the queue, its actions, and each event
    source's service principal, by the source's name."""
    statements = [statement for statement in _policy_statements(page)
                  if statement.get("Principal") == {"Service": "service.amazonaws.com"}]
    if len(statements) != 1 or statements[0].get("Effect") != "Allow" or not isinstance(statements[0].get("Action"),
                                                                                        list):
        raise ValueError(f"{KEY_MANAGEMENT} no longer gives one statement allowing an event source's service "
                         f"principal: its layout changed")
    sources = {}
    for row in re.findall(r"<tr>(.*?)</tr>", body(page), re.S):
        cells = [text(cell) for cell in re.findall(r"<td[^>]*>(.*?)</td>", row, re.S)]
        if len(cells) == 2 and PRINCIPAL_RE.match(cells[1]):
            sources[cells[0]] = cells[1]
    if not sources:
        raise ValueError(f"{KEY_MANAGEMENT} no longer lists the services that are event sources: its layout changed")
    return {"actions": statements[0]["Action"], "sources": sources}


def reuse(page: str) -> dict:
    """What the page says of how long a data key is reused and what it means for who is asked of AWS KMS when."""
    said = paragraphs(page)
    return {
        "defines": _one(KEY_MANAGEMENT, said, REUSED_RE, "what the data key reuse period is").group(0),
        "cachedSeparately": _one(KEY_MANAGEMENT, said, CACHED_SEPARATELY_RE, "that the data key is cached separately "
                                 "for encryption and for decryption").group(0),
        "nextCalls": _one(KEY_MANAGEMENT, said, NEXT_CALLS_RE, "which calls the end of the reuse period triggers"
                          ).group(0),
        "notShared": _one(KEY_MANAGEMENT, said, NOT_SHARED_RE, "that principals do not share data keys").group(0),
    }


def old_key(page: str) -> dict:
    """The warning that messages sent under a queue's old key stay encrypted with it, and what its policy must grant."""
    match = _one(KEY_MANAGEMENT, paragraphs(page), OLD_KEY_RE, "that messages stay encrypted with the queue's old key")
    return {"sentence": match.group(0), "needed": _actions(match.group("needed"))}


def encryption(page: str) -> dict:
    """The reuse period's range and default, what happens when AWS KMS cannot be reached, which messages are encrypted
    and what happens to them in a dead-letter queue, and that an encrypted queue rejects anonymous requests."""
    said = paragraphs(page)
    reuse_period = _one(ENCRYPTION, said, REUSE_RE, "the data key reuse period's range and default")
    moved = {}
    for sentence in said:
        match = MOVED_RE.match(sentence)
        if match:
            moved[f"{match.group('from')} to {match.group('to')}"] = {"sentence": sentence,
                                                                     "stays": match.group("stays")}
    if set(moved) != {"encrypted to unencrypted", "unencrypted to encrypted"}:
        raise ValueError(f"{ENCRYPTION} no longer says what happens to a message moved to a dead-letter queue: its "
                         f"wording changed")
    anonymous = [sentence for sentence in (each for paragraph in said for each in re.split(r"(?<=\.)\s+", paragraph))
                 if ANONYMOUS_RE.search(sentence)]
    if len(anonymous) != 1:
        raise ValueError(f"{ENCRYPTION} no longer says an encrypted queue rejects anonymous requests")
    return {
        "reusePeriod": {"sentence": reuse_period.group(0),
                        "minimumSeconds": int(reuse_period.group("minimum").replace(",", "")),
                        "maximumSeconds": int(reuse_period.group("maximum").replace(",", "")),
                        "defaultSeconds": int(reuse_period.group("default").replace(",", ""))},
        "cachedWhenUnreachable": _one(ENCRYPTION, said, CACHED_RE, "that the cached data key is used when AWS KMS is "
                                      "unreachable").group(0),
        "sentAfter": _one(ENCRYPTION, said, SENT_AFTER_RE, "that only messages sent after encryption is enabled are "
                          "encrypted").group(0),
        "remains": _one(ENCRYPTION, said, REMAINS_RE, "that an encrypted message stays encrypted").group(0),
        "movedToDeadLetter": dict(sorted(moved.items())),
        "anonymous": anonymous[0],
    }


def access_denied(page: str) -> dict:
    """The error a caller the key refuses gets, as the troubleshooting page's example gives it: the code, the
    operation it is shown for and the message in KMS's words."""
    match = DENIED_RE.search(text(body(page)))
    if match is None:
        raise ValueError(f"{TROUBLESHOOTING} no longer gives the error of a caller refused by the KMS key: its wording "
                         f"changed")
    return {"code": match.group("code"), "operation": match.group("operation"), "message": match.group("message"),
            "action": match.group("action")}


def lambda_role(page: str) -> dict:
    """What the page adds to the execution role of a function reading an encrypted queue."""
    said = paragraphs(page)
    _one(LAMBDA, said, LAMBDA_RE, "what the execution role needs for an encrypted queue")
    after = re.search(r"if you're using an encrypted queue.*?<li[^>]*>(?P<item>.*?)</li>", body(page), re.S)
    needed = _actions(text(after.group("item"))) if after else []
    if needed != ["kms:Decrypt"]:
        raise ValueError(f"{LAMBDA} no longer gives the execution role kms:Decrypt for an encrypted queue: its layout "
                         f"changed")
    return {"sentence": next(sentence for sentence in said if LAMBDA_RE.match(sentence)), "needed": needed}


def build(pages: dict[str, str]) -> dict:
    """The vendored file from each page, by URL."""
    key_management = pages[KEY_MANAGEMENT]
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "What the pages say a caller of an Amazon SQS queue encrypted with a customer managed key needs of "
                    "AWS KMS, as they stand: what a producer and a consumer need, the key policy statement and "
                    "service principals of the AWS services sending to it, how long a data key is reused, which "
                    "messages are encrypted and for how long they stay so, and what a Lambda execution role needs.",
        },
        "producer": producer(key_management),
        "consumer": consumer(key_management),
        "eventSources": event_sources(key_management),
        "reuse": reuse(key_management),
        "oldKey": old_key(key_management),
        "encryption": encryption(pages[ENCRYPTION]),
        "accessDenied": access_denied(pages[TROUBLESHOOTING]),
        "lambda": lambda_role(pages[LAMBDA]),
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
                print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the Amazon SQS pages do: run "
                      f"tools/aws/fetch_sqs_kms_permissions.py and then make iam-authorized-actions-sync",
                      file=sys.stderr)
                return 1
            print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the Amazon SQS pages")
            return 0
        built = build(pages)
    except (OSError, ValueError) as e:
        print(f"error: could not read the Amazon SQS pages ({e})", file=sys.stderr)
        return 2
    OUTPUT.write_text(json.dumps(built, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
