#!/usr/bin/env python3
"""Vendor what AWS says a producer to and a consumer of an Amazon Kinesis data stream encrypted with a customer managed
key need of AWS KMS into tools/aws/sources/kinesis-stream-key-permissions.json, a source of the IAM tables.

The Service Reference lists PutRecord, PutRecords, GetRecords and SubscribeToShard as authorized by their own kinesis:
action alone, and botocore says nothing of AWS KMS. The Amazon Kinesis Data Streams developer guide does, on its page on
permissions to use user-generated KMS keys, in the words of each paragraph:

- Producers: "Your Kinesis stream producers must have the kms:GenerateDataKey permission", with a policy giving it, and
  kinesis:PutRecord and kinesis:PutRecords, as its example.
- Consumers: "Your Kinesis stream consumers must have the kms:Decrypt permission", with a policy giving it, and
  kinesis:GetRecords and kinesis:DescribeStream, as its example. Amazon Managed Service for Apache Flink and AWS Lambda
  consume through roles that need the same.
- The encryption context: "Kinesis Data Streams uses the stream ARN as the encryption context in all AWS KMS calls",
  under the key aws:kinesis:arn, which the condition key kms:EncryptionContext:aws:kinesis:arn matches.
- That "The use of the default service key for encryption does not require application of custom IAM permissions."

https://docs.aws.amazon.com/streams/latest/dev/permissions-user-key-KMS.html

and, from the API reference, the errors PutRecord, PutRecords, GetRecords, SubscribeToShard and StartStreamEncryption
give for a request the key refuses, and the alias StartStreamEncryption names for the key Kinesis Data Streams owns:

https://docs.aws.amazon.com/kinesis/latest/APIReference/API_PutRecord.html
https://docs.aws.amazon.com/kinesis/latest/APIReference/API_PutRecords.html
https://docs.aws.amazon.com/kinesis/latest/APIReference/API_GetRecords.html
https://docs.aws.amazon.com/kinesis/latest/APIReference/API_SubscribeToShard.html
https://docs.aws.amazon.com/kinesis/latest/APIReference/API_StartStreamEncryption.html

The `kms:ViaService` value of Amazon Kinesis Data Streams's requests is the one the AWS KMS guide's table gives it,
which tools/aws/sources/kms-condition-keys.json vendors. Each sentence is copied as it stands, with the actions,
operations and principals it names. A page that no longer says it in these words fails rather than dropping a check, and
nothing in the output is written by hand: the generator (`regen_iam_authorized_actions.kinesis_forwarded`) reads it
against the Service Reference.

Run from anywhere in the repo:
    python3 tools/aws/fetch_kinesis_stream_key_permissions.py           # rewrite the vendored file
    python3 tools/aws/fetch_kinesis_stream_key_permissions.py --verify  # online: the file still says it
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

GUIDE = "https://docs.aws.amazon.com/streams/latest/dev/permissions-user-key-KMS.html"
API = "https://docs.aws.amazon.com/kinesis/latest/APIReference/API_{operation}.html"
OPERATIONS = ("PutRecord", "PutRecords", "GetRecords", "SubscribeToShard", "StartStreamEncryption")
START_ENCRYPTION = API.format(operation="StartStreamEncryption")
SUBSCRIBE = API.format(operation="SubscribeToShard")
PAGES = (GUIDE, *(API.format(operation=operation) for operation in OPERATIONS))
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/kinesis-stream-key-permissions.json"

PRODUCER_RE = re.compile(r"^Your Kinesis stream producers must have the (?P<needed>kms:[A-Za-z*]+) permission\.$")
CONSUMER_RE = re.compile(r"^Your Kinesis stream consumers must have the (?P<needed>kms:[A-Za-z*]+) permission\.$")
ROLES_RE = re.compile(r"^(?P<who>Amazon Managed Service for Apache Flink and AWS Lambda) use roles to consume Kinesis "
                      r"streams\. Make sure to add the (?P<needed>kms:[A-Za-z*]+) permission to the roles that these "
                      r"consumers use\.$")
CONTEXT_RE = re.compile(r"^Kinesis Data Streams uses the stream ARN as the encryption context in all AWS KMS calls\.$")
CONDITION_RE = re.compile(r"use the (?P<key>kms:EncryptionContext:aws:kinesis:arn) condition key in the KMS key policy "
                          r"or IAM policy\.$")
DEFAULT_KEY_RE = re.compile(r"^The use of the default service key for encryption does not require application of "
                            r"custom IAM permissions\.$")
CONTEXT_KEY_RE = re.compile(r'"(?P<key>aws:kinesis:arn)":\s*"arn:aws:kinesis:')
MANAGED_RE = re.compile(r"master key owned by Kinesis Data Streams by specifying the alias (?P<alias>aws/kinesis)\b")
STATUS_RE = re.compile(r"^HTTP Status Code: (?P<status>\d+)$")
KMS_ERROR_NAMES = ("KMSAccessDenied", "KMSDisabled", "KMSInvalidState", "KMSNotFound", "KMSOptInRequired",
                   "KMSThrottling")


def paragraphs(page: str) -> list[str]:
    """The text of each paragraph of the page's own content."""
    return [text(paragraph) for paragraph in re.findall(r"<p>(.*?)</p>", body(page), re.S)]


def sentences(page: str) -> list[str]:
    """Each sentence of each paragraph of the page's own content."""
    return [each for paragraph in paragraphs(page) for each in re.split(r"(?<=\.)\s+", paragraph)]


def _one(page_url: str, said: list[str], pattern: re.Pattern, what: str) -> re.Match:
    found = [match for match in map(pattern.search, said) if match]
    if len(found) != 1:
        raise ValueError(f"{page_url} no longer says {what} once, as it did: its wording changed")
    return found[0]


def _listed(each: object) -> list[str]:
    return [each] if isinstance(each, str) else list(each) if isinstance(each, list) else []


def _policies(page: str) -> list[list[dict]]:
    """The statements of each policy the page gives as an example."""
    policies = []
    for pre in re.findall(r"<pre[^>]*>(.*?)</pre>", body(page), re.S):
        block = html.unescape(re.sub(r"<[^>]+>", "", re.sub(r"<!--.*?-->", "", pre, flags=re.S)))
        try:
            parsed = json.loads(block)
        except ValueError:
            continue
        if isinstance(parsed, dict) and isinstance(parsed.get("Statement"), list):
            policies.append([each for each in parsed["Statement"] if isinstance(each, dict)])
    return policies


def _example(who: str, page: str, needed: list[str]) -> dict:
    """The one example policy giving `needed` on the key beside the Kinesis actions it gives on the stream."""
    found = []
    for statements in _policies(page):
        kms = [statement for statement in statements if _listed(statement.get("Action")) == needed]
        others = [statement for statement in statements if statement not in kms]
        if len(kms) == 1 and len(others) == 1 and kms[0].get("Effect") == "Allow":
            found.append({"actions": needed, "alsoAllows": _listed(others[0].get("Action"))})
    if len(found) != 1 or not found[0]["alsoAllows"] or not all(
            action.startswith("kinesis:") for action in found[0]["alsoAllows"]):
        raise ValueError(f"{GUIDE} no longer gives one example policy allowing {who} {needed} and their Kinesis "
                         f"actions: its layout changed")
    return found[0]


def producer(page: str) -> dict:
    """What the producer needs of AWS KMS, and the actions the example policy gives it beside it."""
    match = _one(GUIDE, paragraphs(page), PRODUCER_RE, "what a producer needs of AWS KMS")
    needed = re.findall(r"kms:[A-Za-z*]+", match.group("needed"))
    return {"sentence": match.group(0), "needed": needed, "example": _example("a producer", page, needed)}


def consumer(page: str) -> dict:
    """What the consumer needs of AWS KMS, the actions the example policy gives it beside it and the consumers that
    use a role for it."""
    said = paragraphs(page)
    match = _one(GUIDE, said, CONSUMER_RE, "what a consumer needs of AWS KMS")
    needed = re.findall(r"kms:[A-Za-z*]+", match.group("needed"))
    roles = _one(GUIDE, said, ROLES_RE, "which consumers use a role that needs the same")
    if re.findall(r"kms:[A-Za-z*]+", roles.group("needed")) != needed:
        raise ValueError(f"{GUIDE} now gives the roles of the consumers other actions than the consumer's own")
    return {"sentence": match.group(0), "needed": needed, "example": _example("a consumer", page, needed),
            "roles": {"sentence": roles.group(0), "consumers": re.split(r" and ", roles.group("who"))}}


def encryption_context(page: str) -> dict:
    """That every AWS KMS call carries the stream's ARN as the context, under which key, and the condition key."""
    said = sentences(page)
    sentence = _one(GUIDE, said, CONTEXT_RE, "that the stream ARN is the encryption context").group(0)
    keys = {match.group("key") for pre in re.findall(r"<pre[^>]*>(.*?)</pre>", body(page), re.S)
            for match in CONTEXT_KEY_RE.finditer(text(pre))}
    if len(keys) != 1:
        raise ValueError(f"{GUIDE} no longer gives one encryption context key in its example: its layout changed")
    condition = _one(GUIDE, [text(paragraph) for paragraph in re.findall(r"<p>(.*?)</p>", body(page), re.S)],
                     CONDITION_RE, "the condition key that matches the encryption context")
    return {"sentence": sentence, "key": keys.pop(), "conditionKey": condition.group("key")}


def default_key(page: str) -> str:
    """That the key Kinesis Data Streams owns needs no custom IAM permissions."""
    return _one(GUIDE, sentences(page), DEFAULT_KEY_RE, "that the default service key needs no custom IAM "
                                                         "permissions").group(0)


def managed_alias(page: str) -> str:
    """The alias StartStreamEncryption gives for the key Kinesis Data Streams owns."""
    match = MANAGED_RE.search(text(body(page)))
    if match is None:
        raise ValueError(f"{START_ENCRYPTION} no longer names the alias of the key Kinesis Data Streams owns")
    return "alias/" + match.group("alias")


def _errors(page_url: str, page: str) -> dict[str, dict]:
    """The AWS KMS errors the page lists by name (the suffix `Exception` removed), each with its description and its
    HTTP status. Each error is a term and a definition that holds the term `message` and its own definition."""
    heads = list(re.finditer(r'<dt[^>]*>\s*<span class="term">\s*<b>(?P<name>[^<]+)</b>', body(page)))
    found: dict[str, dict] = {}
    for index, head in enumerate(heads):
        name = text(head.group("name"))
        if not name.startswith("KMS"):
            continue
        end = next((later.start() for later in heads[index + 1:] if text(later.group("name")) != "message"), None)
        definition = body(page)[head.end():end]
        said = [text(each) for each in re.findall(r"<p>(.*?)</p>", definition, re.S)]
        status = next((STATUS_RE.match(each) for each in said if STATUS_RE.match(each)), None)
        if len(said) < 2 or status is None:
            raise ValueError(f"{page_url} no longer gives {name} a description and an HTTP status: its layout changed")
        found[name.removesuffix("Exception")] = {"description": said[0], "httpStatus": int(status.group("status"))}
    if set(found) != set(KMS_ERROR_NAMES):
        raise ValueError(f"{page_url} lists the AWS KMS errors {sorted(found)}, not {sorted(KMS_ERROR_NAMES)}")
    return dict(sorted(found.items()))


def _stream_errors(page: str) -> list[str]:
    """The AWS KMS errors SubscribeToShard's event stream names, the suffix `Exception` removed."""
    names = {name.removesuffix("Exception") for name in re.findall(r'>(KMS[A-Za-z]+)</a>"', body(page))}
    if names != set(KMS_ERROR_NAMES):
        raise ValueError(f"{SUBSCRIBE} names the AWS KMS errors {sorted(names)}, not {sorted(KMS_ERROR_NAMES)}")
    return sorted(names)


def errors(pages: dict[str, str]) -> dict:
    """The AWS KMS errors of each operation, which must agree on each error's description and status."""
    listed = {operation: _errors(API.format(operation=operation), pages[API.format(operation=operation)])
              for operation in OPERATIONS if operation != "SubscribeToShard"}
    reference = next(iter(listed.values()))
    for operation, said in listed.items():
        if {name: each["httpStatus"] for name, each in said.items()} != {name: each["httpStatus"]
                                                                          for name, each in reference.items()}:
            raise ValueError(f"the Amazon Kinesis pages give the AWS KMS errors of {operation} different HTTP "
                             f"statuses than those of the other operations")
    return {**listed, "SubscribeToShard": {"eventStream": _stream_errors(pages[SUBSCRIBE])}}


def build(pages: dict[str, str]) -> dict:
    """The vendored file from each page, by URL."""
    guide = pages[GUIDE]
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "What the pages say a producer to and a consumer of an Amazon Kinesis data stream encrypted with a "
                    "customer managed key need of AWS KMS, as they stand: what each needs, the encryption context, "
                    "the key Kinesis Data Streams owns and the errors a refused request gets.",
        },
        "producer": producer(guide),
        "consumer": consumer(guide),
        "encryptionContext": encryption_context(guide),
        "defaultKey": {"sentence": default_key(guide), "alias": managed_alias(pages[START_ENCRYPTION])},
        "errors": errors(pages),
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
                print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the Amazon Kinesis pages do: run "
                      f"tools/aws/fetch_kinesis_stream_key_permissions.py and then make iam-authorized-actions-sync",
                      file=sys.stderr)
                return 1
            print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the Amazon Kinesis pages")
            return 0
        built = build(pages)
    except (OSError, ValueError) as e:
        print(f"error: could not read the Amazon Kinesis pages ({e})", file=sys.stderr)
        return 2
    OUTPUT.write_text(json.dumps(built, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
