#!/usr/bin/env python3
"""Vendor what AWS says a publisher to an Amazon SNS topic encrypted with a customer managed key needs of AWS KMS into
tools/aws/sources/sns-kms-permissions.json, a source of the IAM tables.

The Service Reference lists Publish as authorized by sns:Publish alone, and botocore says nothing of AWS KMS. The Amazon
SNS developer guide does, on its page on key management, in the words of each paragraph:

- Publishers: "The publisher must have the kms:GenerateDataKey* and kms:Decrypt permissions for the AWS KMS key", with a
  policy giving them, and sns:Publish, as its example.
- AWS services publishing to the topic: the key policy's statement allowing the service principal the same actions, the
  table of event sources and their service principals, the event sources that name an IAM role in the key policy
  instead, and that aws:SourceAccount, aws:SourceArn and aws:SourceOrgID are not supported for EventBridge.
- The data key reuse period: "Amazon SNS reuses a data key for up to 5 minutes", and that the cost grows with "the
  number of publishing principals that send to the Amazon SNS topic".
- The errors a request the key refuses gets, in its list of AWS KMS errors.

https://docs.aws.amazon.com/sns/latest/dg/sns-key-management.html

and, on its page on server-side encryption, that "All requests to topics with SSE enabled must use HTTPS and Signature
Version 4", that a message stays encrypted with the key it was sent under and that the AWS managed key's alias is always
alias/aws/sns:

https://docs.aws.amazon.com/sns/latest/dg/sns-server-side-encryption.html

and the errors the API reference gives Publish and PublishBatch for a request the key refuses:

https://docs.aws.amazon.com/sns/latest/api/API_Publish.html
https://docs.aws.amazon.com/sns/latest/api/API_PublishBatch.html

The `kms:ViaService` value of Amazon SNS's requests is the one the AWS KMS guide's table gives it, which
tools/aws/sources/kms-condition-keys.json vendors. Each sentence is copied as it stands, with the actions, operations
and principals it names. A page that no longer says it in these words fails rather than dropping a check, and nothing in
the output is written by hand: the generator (`regen_iam_authorized_actions.sns_forwarded`) reads it against the Service
Reference.

Run from anywhere in the repo:
    python3 tools/aws/fetch_sns_kms_permissions.py           # rewrite the vendored file
    python3 tools/aws/fetch_sns_kms_permissions.py --verify  # online: the file still says it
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

GUIDE = "https://docs.aws.amazon.com/sns/latest/dg/"
KEY_MANAGEMENT = GUIDE + "sns-key-management.html"
ENCRYPTION = GUIDE + "sns-server-side-encryption.html"
API = "https://docs.aws.amazon.com/sns/latest/api/"
PUBLISH_API = API + "API_Publish.html"
PUBLISH_BATCH_API = API + "API_PublishBatch.html"
PAGES = (KEY_MANAGEMENT, ENCRYPTION, PUBLISH_API, PUBLISH_BATCH_API)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/sns-kms-permissions.json"

KMS_ACTIONS = r"kms:[A-Za-z*]+(?: and kms:[A-Za-z*]+)*"
PRODUCER_RE = re.compile(rf"^The publisher must have the (?P<needed>{KMS_ACTIONS}) permissions for the AWS KMS key\.$")
EVENT_SOURCE_RE = re.compile(rf"^To allow the AWS service to have the (?P<needed>{KMS_ACTIONS}) permissions, add the "
                             rf"following statement to the KMS policy\.$")
ROLE_SOURCES_RE = re.compile(r"^Some Amazon SNS event sources require you to provide an IAM role \(rather than the "
                             r"service principal\) in the AWS KMS key policy:$")
UNSUPPORTED_RE = re.compile(r"^Adding the (?P<keys>aws:[A-Za-z]+(?:, (?:and )?aws:[A-Za-z]+)*) to a AWS KMS policy is "
                            r"not supported for EventBridge-to-encrypted topics\.$")
PRINCIPAL_RE = re.compile(r"[a-z0-9-]+(?:\.[a-z0-9-]+)*\.amazonaws\.com")
REUSE_RE = re.compile(r"^D is the data key reuse period \(in seconds.Amazon SNS reuses a data key for up to "
                      r"(?P<minutes>\d+) minutes\)\.$")
PRINCIPALS_RE = re.compile(r"^P is the number of publishing principals that send to the Amazon SNS topic\.$")
SIGV4_RE = re.compile(r"^All requests to topics with SSE enabled must use HTTPS and Signature Version 4\.$")
SYMMETRIC_RE = re.compile(r"^Amazon SNS only supports symmetric encryption KMS keys\.")
SENT_AFTER_RE = re.compile(r"^A message is encrypted only if it is sent after the encryption of a topic is enabled\.$")
REMAINS_RE = re.compile(r"^Any encrypted message remains encrypted even if the encryption of its topic is disabled\.$")
MANAGED_RE = re.compile(r"While the alias of the AWS managed AWS KMS for Amazon SNS is always (?P<alias>alias/aws/sns),")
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
    found = [match for match in map(pattern.match, said) if match]
    if len(found) != 1:
        raise ValueError(f"{page_url} no longer says {what} once, as it did: its wording changed")
    return found[0]


def _actions(said: str) -> list[str]:
    return re.findall(r"kms:[A-Za-z*]+", said)


def _statements(page: str) -> list[dict]:
    """Every statement of every policy the page gives as an example."""
    statements = []
    for pre in re.findall(r"<pre[^>]*>(.*?)</pre>", body(page), re.S):
        block = html.unescape(re.sub(r"<[^>]+>", "", re.sub(r"<!--.*?-->", "", pre, flags=re.S)))
        try:
            parsed = json.loads(block)
        except ValueError:
            continue
        if not isinstance(parsed, dict):
            continue
        found = parsed.get("Statement", parsed if "Effect" in parsed else None)
        statements.extend(each for each in (found if isinstance(found, list) else [found]) if isinstance(each, dict))
    return statements


def _listed(each: object) -> list[str]:
    return [each] if isinstance(each, str) else list(each) if isinstance(each, list) else []


def producer(page: str) -> dict:
    """What the publisher needs of AWS KMS, and the actions the example policy gives it beside sns:Publish."""
    match = _one(KEY_MANAGEMENT, paragraphs(page), PRODUCER_RE, "what a publisher needs of AWS KMS")
    needed = _actions(match.group("needed"))
    examples = [statement for statement in _statements(page)
                if "Principal" not in statement and any(action.startswith("kms:") for action in
                                                        _listed(statement.get("Action")))]
    publish = [statement for statement in _statements(page) if "Principal" not in statement
               and _listed(statement.get("Action")) == ["sns:Publish"]]
    if len(examples) != 1 or len(publish) != 1 or _listed(examples[0].get("Action")) != needed:
        raise ValueError(f"{KEY_MANAGEMENT} no longer gives one example policy allowing a publisher {needed} and "
                         f"sns:Publish: its layout changed")
    return {"sentence": match.group(0), "needed": needed, "example": {"actions": needed, "alsoAllows": ["sns:Publish"]}}


def event_sources(page: str) -> dict:
    """The statement the page has a key policy add for an AWS service publishing to the topic, its actions, each event
    source's service principals by the source's name, the event sources that name an IAM role in the key policy instead
    and the condition keys the page says an EventBridge event source cannot be given."""
    said = paragraphs(page)
    match = _one(KEY_MANAGEMENT, said, EVENT_SOURCE_RE, "what an AWS service publishing to a topic needs of AWS KMS")
    needed = _actions(match.group("needed"))
    statements = [statement for statement in _statements(page) if statement.get("Principal") == {"Service":
                                                                                                "service.amazonaws.com"}]
    if not statements or any(statement.get("Effect") != "Allow" or _listed(statement.get("Action")) != needed
                             for statement in statements):
        raise ValueError(f"{KEY_MANAGEMENT} no longer gives a statement allowing an event source's service principal "
                         f"{needed}: its layout changed")
    sources: dict[str, list[str]] = {}
    for row in re.findall(r"<tr>(.*?)</tr>", body(page), re.S):
        cells = re.findall(r"<td[^>]*>(.*?)</td>", row, re.S)
        if len(cells) == 2 and PRINCIPAL_RE.search(text(cells[1])):
            sources[text(cells[0])] = PRINCIPAL_RE.findall(text(cells[1]))
    if not sources:
        raise ValueError(f"{KEY_MANAGEMENT} no longer lists the services that are event sources: its layout changed")
    _one(KEY_MANAGEMENT, said, ROLE_SOURCES_RE, "which event sources name an IAM role in the key policy")
    after = re.search(r"IAM role \(rather than the\s+service principal\).*?<ul[^>]*>(?P<items>.*?)</ul>", body(page),
                      re.S)
    roles = [text(item) for item in re.findall(r"<li[^>]*>(.*?)</li>", after.group("items") if after else "", re.S)]
    if not roles:
        raise ValueError(f"{KEY_MANAGEMENT} no longer lists the event sources that name an IAM role in the key policy")
    unsupported = _one(KEY_MANAGEMENT, said, UNSUPPORTED_RE, "which condition keys EventBridge cannot be given")
    return {"sentence": match.group(0), "actions": needed, "sources": dict(sorted(sources.items())),
            "roleSources": roles,
            "eventBridgeWithout": {"sentence": unsupported.group(0),
                                   "conditionKeys": re.findall(r"aws:[A-Za-z]+", unsupported.group("keys"))}}


def reuse(page: str) -> dict:
    """What the page says of how long a data key is reused and whose requests it counts."""
    said = paragraphs(page)
    period = _one(KEY_MANAGEMENT, said, REUSE_RE, "how long Amazon SNS reuses a data key")
    principals = _one(KEY_MANAGEMENT, said, PRINCIPALS_RE, "that AWS KMS is asked of per publishing principal")
    return {"sentence": period.group(0), "upToMinutes": int(period.group("minutes")),
            "perPublishingPrincipal": principals.group(0)}


def encryption(page: str) -> dict:
    """That an encrypted topic takes only HTTPS and Signature Version 4 requests, only symmetric keys, which messages
    are encrypted and for how long they stay so, and the alias of the AWS managed key."""
    said = sentences(page)
    managed = MANAGED_RE.search(text(body(page)))
    if managed is None:
        raise ValueError(f"{ENCRYPTION} no longer gives the alias of the AWS managed key: its wording changed")
    return {
        "signatureVersion4": _one(ENCRYPTION, said, SIGV4_RE, "that a topic with SSE takes only HTTPS and Signature "
                                  "Version 4 requests").group(0),
        "symmetricOnly": _one(ENCRYPTION, said, SYMMETRIC_RE, "that only symmetric encryption KMS keys are supported"
                              ).group(0),
        "sentAfter": _one(ENCRYPTION, said, SENT_AFTER_RE, "that only messages sent after encryption is enabled are "
                          "encrypted").group(0),
        "remains": _one(ENCRYPTION, said, REMAINS_RE, "that an encrypted message stays encrypted").group(0),
        "managedKeyAlias": managed.group("alias"),
    }


def _errors(page_url: str, page: str, suffix: str = "") -> dict[str, dict]:
    """The AWS KMS errors the page lists by name (`suffix` on each name), each with its description and HTTP status."""
    found: dict[str, dict] = {}
    for term, definition in re.findall(r"<dt>(.*?)</dt>\s*<dd>(.*?)</dd>", body(page), re.S):
        name = text(term)
        if not name.startswith("KMS"):
            continue
        said = [text(each) for each in re.findall(r"<p>(.*?)</p>", definition, re.S)]
        status = next((STATUS_RE.match(each) for each in said if STATUS_RE.match(each)), None)
        if len(said) < 2 or status is None:
            raise ValueError(f"{page_url} no longer gives {name} a description and an HTTP status: its layout changed")
        found[name.removesuffix(suffix) if suffix else name] = {"description": said[0],
                                                               "httpStatus": int(status.group("status"))}
    if set(found) != set(KMS_ERROR_NAMES):
        raise ValueError(f"{page_url} lists the AWS KMS errors {sorted(found)}, not {sorted(KMS_ERROR_NAMES)}")
    return dict(sorted(found.items()))


def errors(pages: dict[str, str]) -> dict:
    """The AWS KMS errors of the two operations and of the guide's list, which must agree on each error's status."""
    listed = {"Publish": _errors(PUBLISH_API, pages[PUBLISH_API]),
              "PublishBatch": _errors(PUBLISH_BATCH_API, pages[PUBLISH_BATCH_API])}
    guide = _errors(KEY_MANAGEMENT, pages[KEY_MANAGEMENT], "Exception")
    for name, said in guide.items():
        if any(operation[name]["httpStatus"] != said["httpStatus"] for operation in listed.values()):
            raise ValueError(f"the SNS pages give {name} different HTTP statuses")
    return {**listed, "guide": guide}


def build(pages: dict[str, str]) -> dict:
    """The vendored file from each page, by URL."""
    key_management = pages[KEY_MANAGEMENT]
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "What the pages say a publisher to an Amazon SNS topic encrypted with a customer managed key needs "
                    "of AWS KMS, as they stand: what a publisher needs, the key policy statement and service "
                    "principals of the AWS services publishing to it, how long a data key is reused, the requests an "
                    "encrypted topic takes and the errors a refused request gets.",
        },
        "producer": producer(key_management),
        "eventSources": event_sources(key_management),
        "reuse": reuse(key_management),
        "encryption": encryption(pages[ENCRYPTION]),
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
                print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the Amazon SNS pages do: run "
                      f"tools/aws/fetch_sns_kms_permissions.py and then make iam-authorized-actions-sync",
                      file=sys.stderr)
                return 1
            print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the Amazon SNS pages")
            return 0
        built = build(pages)
    except (OSError, ValueError) as e:
        print(f"error: could not read the Amazon SNS pages ({e})", file=sys.stderr)
        return 2
    OUTPUT.write_text(json.dumps(built, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
