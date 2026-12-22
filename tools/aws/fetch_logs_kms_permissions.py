#!/usr/bin/env python3
"""Vendor what AWS says a CloudWatch Logs caller, and CloudWatch Logs itself, need of AWS KMS for a log group encrypted
with a customer managed key into tools/aws/sources/logs-kms-permissions.json, a source of the IAM tables.

The Service Reference lists PutLogEvents and GetLogEvents as authorized by their own actions alone, and botocore says
nothing of KMS. The CloudWatch Logs user guide's page on encrypting log data does:

- associating a key: "The IAM principal that calls CreateLogGroup with a kmsKeyId parameter, or calls AssociateKmsKey,
  must have kms:DescribeKey permission on the specified KMS key", the error the caller gets without it, and the policy
  statement granting it;
- reading and writing: "If the IAM principal also needs to read or write encrypted log data (for example, calling
  PutLogEvents, GetLogEvents, FilterLogEvents, or StartQuery ...), the principal needs additional AWS KMS
  permissions", with the statement granting "the full set". The page does not say which operation needs which;
- the service principal: the statements allowing `logs.<Region>.amazonaws.com` the key, and the one that leaves a key no
  longer associated for CloudWatch Logs to read what it encrypted ("revoke all permissions except Decrypt");
- the encryption context's key and value, the `kms:ViaService` value, and what becomes of data already encrypted when
  its key is disassociated or disabled.

      https://docs.aws.amazon.com/AmazonCloudWatch/latest/logs/encrypt-log-data-kms.html

The API reference's pages give the error a key that does not exist or is disabled is refused with (`UNUSABLE`).

Each sentence is copied as it stands, with the operations and actions it names. A page that no longer says it in these
words fails rather than dropping a check, and nothing in the output is written by hand: the generator
(`regen_iam_authorized_actions.logs_forwarded`) reads it against the Service Reference.

Run from anywhere in the repo:
    python3 tools/aws/fetch_logs_kms_permissions.py           # rewrite the vendored file
    python3 tools/aws/fetch_logs_kms_permissions.py --verify  # online: the file still says it
"""
from __future__ import annotations

import html
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_secretsmanager_required_permissions import body, fetch_url, text

GUIDE = "https://docs.aws.amazon.com/AmazonCloudWatch/latest/logs/encrypt-log-data-kms.html"
API_PAGE = "https://docs.aws.amazon.com/AmazonCloudWatchLogs/latest/APIReference/API_{operation}.html"
UNUSABLE = ("AssociateKmsKey", "CreateLogGroup")
SOURCES = (GUIDE, *(API_PAGE.format(operation=operation) for operation in UNUSABLE))
REPO_ROOT = Path(__file__).resolve().parents[2]
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
OUTPUT = REPO_ROOT / "tools/aws/sources/logs-kms-permissions.json"
FIELDS = ("associate", "readWrite", "service", "retained", "viaService", "context", "unusable")

ASSOCIATE_RE = re.compile(r"^The IAM principal that calls (?P<first>[A-Za-z]+) with a (?P<member>[A-Za-z]+) parameter, "
                          r"or calls (?P<second>[A-Za-z]+), must have (?P<action>kms:[A-Za-z]+) permission on the "
                          r"specified KMS key\. If the caller does not have this permission, the API call will fail "
                          r"with an (?P<error>[A-Za-z]+)\.$")
MINIMUM_RE = re.compile(r"^The following example key policy statement grants the minimum permissions needed to associate "
                        r"a KMS key with a log group:$")
READ_WRITE_RE = re.compile(r"^If the IAM principal also needs to read or write encrypted log data \(for example, calling "
                           r"(?P<operations>[A-Za-z, ]+) on a log group encrypted with a customer managed KMS key\), the "
                           r"principal needs additional AWS KMS permissions\. The following example key policy statement "
                           r"grants the full set of permissions needed for both associating a key and reading or writing "
                           r"encrypted log data:$")
REQUESTED_RE = re.compile(r"CloudWatch Logs must have permissions for the KMS key whenever encrypted data is requested\.")
REVOKED_RE = re.compile(r"If you revoke CloudWatch Logs access to an associated key or delete an associated KMS key, your "
                        r"encrypted data in CloudWatch Logs can no longer be retrieved\.")
READ_ONLY_RE = re.compile(r"Next, revoke all permissions except (?P<action>[A-Za-z]+) from the old key\.")
RETAINED_RE = re.compile(r"All previously ingested data that was encrypted with the KMS key remains encrypted with the KMS "
                         r"key\. CloudWatch Logs can still return that data after the KMS key is disassociated, because "
                         r"CloudWatch Logs can still continue to reference the key\. However, if the key is later "
                         r"disabled, then CloudWatch Logs is unable to read the logs that were encrypted with that key\.")
CONTEXT_RE = re.compile(r"CloudWatch Logs now supports encryption context, using "
                        r"kms:EncryptionContext:(?P<key>[a-z]+(?::[a-z]+)+) as the key and the ARN of the (?P<arn>log "
                        r"group) as the value for that key\.")
VIA_RE = re.compile(r"CloudWatch Logs uses (?P<key>kms:ViaService) to make calls to AWS KMS on the customer's behalf\.")
UNUSABLE_RE = re.compile(r"If you attempt to associate a KMS key with (?:a|the) log group but the KMS key does not exist "
                         r"or the KMS key is disabled, you receive an (?P<error>[A-Za-z]+) error\.")
PRE_RE = re.compile(r"<pre[^>]*>(?P<pre>.*?)</pre>", re.S)
PRINCIPAL_RE = re.compile(r"^logs\.(?P<region>[a-z0-9-]+)\.amazonaws\.com$")


def _one(pattern: re.Pattern, said: str, what: str) -> re.Match:
    matched = pattern.search(said)
    if matched is None:
        raise ValueError(f"{GUIDE} no longer says {what}: its wording changed")
    return matched


def _list(value) -> list:
    return value if isinstance(value, list) else [value]


def _statements(fragment: str) -> list[dict]:
    """The statements of each policy document of the fragment, or a statement standing alone."""
    found = []
    for pre in PRE_RE.finditer(fragment):
        block = html.unescape(re.sub(r"<[^>]+>", "", pre.group("pre")))
        if '"Effect"' not in block:
            continue
        try:
            parsed = json.loads(block)
        except ValueError as e:
            raise ValueError(f"{GUIDE} gives a policy that is no JSON ({e}): its layout changed") from e
        found += _list(parsed["Statement"]) if "Statement" in parsed else [parsed]
    return found


def _after(page: str, pattern: re.Pattern, what: str) -> tuple[re.Match, dict]:
    """The paragraph `pattern` matches and the policy statement following it."""
    for paragraph in re.finditer(r"<p>(.*?)</p>", page, re.S):
        matched = pattern.match(text(paragraph.group(1)))
        if matched:
            following = _statements(page[paragraph.end():])
            if not following:
                break
            return matched, following[0]
    raise ValueError(f"{GUIDE} no longer says {what}: its wording changed")


def _via(statement: dict) -> str:
    """The `kms:ViaService` value a caller's statement is conditioned on."""
    values = _list(statement.get("Condition", {}).get("StringEquals", {}).get("kms:ViaService") or [])
    if len(values) != 1 or PRINCIPAL_RE.match(values[0]) is None:
        raise ValueError(f"{GUIDE} gives a caller's statement the kms:ViaService values {values}, not CloudWatch "
                         f"Logs' endpoint")
    return values[0]


def caller(page: str) -> tuple[dict, dict, str]:
    """What the page says a caller associating a key needs, what one reading or writing does, and the `kms:ViaService`
    value both statements give."""
    associating = next((ASSOCIATE_RE.match(text(paragraph)) for paragraph in re.findall(r"<p>(.*?)</p>", page, re.S)
                        if ASSOCIATE_RE.match(text(paragraph))), None)
    if associating is None:
        raise ValueError(f"{GUIDE} no longer says what associating a key needs: its wording changed")
    _, minimum = _after(page, MINIMUM_RE, "which statement associating a key needs")
    using, full = _after(page, READ_WRITE_RE, "what reading and writing encrypted log data needs")
    if _via(minimum) != _via(full):
        raise ValueError(f"{GUIDE} gives its callers' statements two kms:ViaService values")
    operations = re.split(r", or |, ", using.group("operations"))
    return ({"sentence": associating.string, "operations": sorted((associating.group("first"),
                                                                   associating.group("second"))),
             "member": associating.group("member"), "action": associating.group("action"),
             "error": associating.group("error"), "statement": _list(minimum["Action"])},
            {"sentence": using.string, "operations": sorted(operations), "statement": _list(full["Action"])},
            _via(full))


def service(page: str) -> dict:
    """What the page's statements allow the CloudWatch Logs service principal on the key: `encrypting`, those of every
    policy for a key in use, which must agree, and `reading`, the one leaving a key for what it already encrypted."""
    said = text(page)
    allowed = []
    for statement in _statements(page):
        principal = statement["Principal"].get("Service") if isinstance(statement.get("Principal"), dict) else None
        if isinstance(principal, str) and PRINCIPAL_RE.match(principal) and statement["Effect"] == "Allow":
            allowed.append(_list(statement["Action"]))
    only = _one(READ_ONLY_RE, said, "what an old key must still allow CloudWatch Logs")
    reading = [f"kms:{only.group('action')}"]
    using = [actions for actions in allowed if actions != reading]
    if not using or reading not in allowed or any(actions != using[0] for actions in using):
        raise ValueError(f"{GUIDE} allows the CloudWatch Logs service principal {allowed}, not one set on a key in use "
                         f"and {reading} on an old one: its layout changed")
    return {"sentences": [_one(REQUESTED_RE, said, "when CloudWatch Logs needs the key").group(0),
                          _one(REVOKED_RE, said, "what revoking CloudWatch Logs' access does").group(0),
                          only.group(0)],
            "encrypting": using[0], "reading": reading}


def unusable(page: str, operation: str) -> dict:
    """The API reference's error for a key that does not exist or is disabled."""
    matched = UNUSABLE_RE.search(text(body(page)))
    if matched is None:
        raise ValueError(f"{API_PAGE.format(operation=operation)} no longer says how a key that does not exist or is "
                         f"disabled is refused")
    return {"sentence": matched.group(0), "error": matched.group("error")}


def build(fetch) -> dict:
    """The vendored file from each of `SOURCES`."""
    page = body(fetch(GUIDE))
    said = text(page)
    associate, read_write, via = caller(page)
    context = _one(CONTEXT_RE, said, "what encryption context CloudWatch Logs sends")
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "What the CloudWatch Logs user guide says a caller, and CloudWatch Logs itself, need of AWS KMS for "
                    "a log group encrypted with a customer managed key, and how the API reference says an unusable key "
                    "is refused, each sentence and policy statement's actions as they stand.",
        },
        "associate": associate,
        "readWrite": read_write,
        "service": service(page),
        "retained": _one(RETAINED_RE, said, "what becomes of data encrypted with a disassociated key").group(0),
        "viaService": {"sentence": _one(VIA_RE, said, "that it calls AWS KMS through kms:ViaService").group(0),
                       "key": "kms:ViaService", "value": via},
        "context": {"sentence": context.group(0), "key": context.group("key"), "arn": context.group("arn")},
        "unusable": {operation: unusable(fetch(API_PAGE.format(operation=operation)), operation)
                     for operation in UNUSABLE},
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """Each page, by URL."""
    return {url: fetch(url) for url in SOURCES}


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the pages now say something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the CloudWatch Logs guides", "iam-authorized-actions-sync",
                                lambda built: f"{len(built['readWrite']['operations'])} operations on encrypted data")


if __name__ == "__main__":
    sys.exit(main())
