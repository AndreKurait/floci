#!/usr/bin/env python3
"""Vendor what AWS says a Lambda caller needs of AWS KMS for a function whose environment variables, or an event source
mapping whose filter criteria, are encrypted with a customer managed key into
tools/aws/sources/lambda-kms-permissions.json, a source of the IAM tables.

The Service Reference lists GetFunction as authorized by lambda:GetFunction alone, and botocore says nothing of KMS.
AWS's own pages do, in five places, each read for what it says:

- The Lambda developer guide's page on environment variable encryption (`ENV_ENCRYPTION`), in its section on managing
  permissions to the server-side encryption key: "Lambda uses your permissions to create a grant on the key", the
  actions "To configure a customer managed key on a function" and "To view and manage environment variables that are
  encrypted with a customer managed key", and "Users without Decrypt permissions can still manage functions, but they
  can't view environment variables".

      https://docs.aws.amazon.com/lambda/latest/dg/configuration-envvars-encryption.html

- The AWS KMS developer guide's page on condition keys (`CONDITIONS`): the `kms:ViaService` value naming Lambda's
  endpoint.

      https://docs.aws.amazon.com/kms/latest/developerguide/conditions-kms.html

- The Lambda developer guide's page on encrypting a .zip deployment package (`ZIP_ENCRYPTION`): the encryption context
  key Lambda's requests to AWS KMS carry, `aws:lambda:FunctionArn`, in the key policy it gives. No public page gives the
  context of the requests made for environment variables; this one is the page naming the key Lambda sends.

      https://docs.aws.amazon.com/lambda/latest/dg/encrypt-zip-package.html

- The Lambda developer guide's page on event filtering (`FILTERING`), in its section on the encryption of filter
  criteria: what each AWS KMS action is needed for, whose response shows the criteria to a caller with kms:Decrypt and
  whose redacts them, and the encryption context of Lambda's requests.

      https://docs.aws.amazon.com/lambda/latest/dg/invocation-eventfiltering.html

- The Lambda developer guide's page on encryption at rest (`AT_REST`): the operations encrypting filter criteria with a
  data key Lambda has AWS KMS generate "on your behalf".

      https://docs.aws.amazon.com/lambda/latest/dg/security-encryption-at-rest.html

Each sentence and list item is copied as it stands, with the actions it names. A page that no longer says it in these
words fails rather than dropping a check, and nothing in the output is written by hand: the generator
(`regen_iam_authorized_actions.lambda_forwarded`) reads it against the Service Reference and botocore.

Run from anywhere in the repo:
    python3 tools/aws/fetch_lambda_kms_permissions.py           # rewrite the vendored file
    python3 tools/aws/fetch_lambda_kms_permissions.py --verify  # online: the file still says it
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

ENV_ENCRYPTION = "https://docs.aws.amazon.com/lambda/latest/dg/configuration-envvars-encryption.html"
ZIP_ENCRYPTION = "https://docs.aws.amazon.com/lambda/latest/dg/encrypt-zip-package.html"
CONDITIONS = "https://docs.aws.amazon.com/kms/latest/developerguide/conditions-kms.html"
FILTERING = "https://docs.aws.amazon.com/lambda/latest/dg/invocation-eventfiltering.html"
AT_REST = "https://docs.aws.amazon.com/lambda/latest/dg/security-encryption-at-rest.html"
PAGES = (ENV_ENCRYPTION, CONDITIONS, ZIP_ENCRYPTION, FILTERING, AT_REST)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/lambda-kms-permissions.json"

SECTION_RE = re.compile(r'<h2 id="managing-permissions-to-your-server-side-encryption-key">(?P<section>.*?)(?:<h2 |$)',
                        re.S)
SENTENCE_RE = re.compile(r"(?<=\.)\s+(?=[A-Z])")
ITEM_RE = re.compile(r"^(?P<actions>kms:[A-Za-z]+(?:, kms:[A-Za-z]+)*) – (?P<words>.+)$")
# What each action list item of the permissions section is for, by its words.
ITEM_KINDS = {
    "console": re.compile(r"^To view keys in the Lambda console\.$"),
    "configure": re.compile(r"^To configure a customer managed key on a function\.$"),
    "view": re.compile(r"^To view and manage environment variables that are encrypted with a customer managed "
                       r"key\.$"),
}
GRANT_RE = re.compile(r"Lambda uses your permissions to create a grant on the key\.")
WITHOUT_DECRYPT_RE = re.compile(r"Users without Decrypt permissions can still manage functions, but they can't view "
                                r"environment variables or manage them in the Lambda console\.")
CONTEXT_RE = re.compile(r'"kms:EncryptionContext:(?P<key>[a-z0-9]+(?::[A-Za-z0-9]+)+)":\s*"(?P<value>[^"]*)"')
FUNCTION_ARN_RE = re.compile(r"^arn:aws[a-z-]*:lambda:[a-z0-9-]+:\d+:function:\*$")
# What the filtering page says each AWS KMS action is needed for, by its words after the action.
FILTER_KINDS = {
    "lambda": re.compile(r"^Must be granted to the regional Lambda service principal .*This allows Lambda to decrypt "
                         r"data with this KMS key\.$"),
    "view": re.compile(r"^Must also be granted to the principal that intends to use the key to view the plaintext "
                       r"filter criteria in (?P<operations>[A-Za-z]+ or [A-Za-z]+) API calls\.$"),
    "describe": re.compile(r"^Provides the customer managed key details to allow the specified principal to use the "
                           r"key\.$"),
    "encrypt": re.compile(r"^Provides permissions for Lambda to generate a data key to encrypt the filter criteria, on "
                          r"behalf of the specified principal \(envelope encryption\)\.$"),
}
REDACTED_RE = re.compile(r"If your filter criteria object is encrypted, Lambda redacts the value of the FilterCriteria "
                         r"field in the response of (?P<operations>[A-Za-z]+) calls\.")
FORWARDS_RE = re.compile(r"Lambda also forwards the (?P<keys>aws:lambda:[A-Za-z]+ and aws:lambda:[A-Za-z]+) keys and "
                         r"their respective values in the encryption context when making a decryption request to KMS\.")
WITHOUT_SOURCE_RE = re.compile(r"You don't need to include EventSourceArn for Self-managed Kafka event sources since "
                               r"they don't have an EventSourceArn\.")
ENCRYPTS_RE = re.compile(r"When you use an? AWS KMS customer managed key to encrypt your filter criteria object in a "
                         r"(?P<operations>[A-Za-z]+ or [A-Za-z]+) call, Lambda sends a GenerateDataKey request on your "
                         r"behalf to generate a data key to encrypt the filter criteria")
VIA_RE = re.compile(r"<td[^>]*>\s*AWS Lambda\s*</td>\s*<td[^>]*>(?P<value>.*?)</td>", re.S)


def plain(fragment: str) -> str:
    """A fragment as text with its tags removed and nothing put in their place, so an ARN broken by a placeholder is
    whole again."""
    return html.unescape(re.sub(r"<[^>]+>", "", fragment))


def permissions(page: str) -> dict:
    """What the permissions section says Lambda needs of AWS KMS: the actions of each list item by what it is for
    (`ITEM_KINDS`), "Lambda uses your permissions to create a grant on the key", and the sentence saying those without
    Decrypt cannot view the environment variables."""
    section = SECTION_RE.search(page)
    if section is None:
        raise ValueError(f"{ENV_ENCRYPTION} no longer has its section on managing permissions to the key: its layout "
                         f"changed")
    said = section.group("section")
    sentences = [sentence for paragraph in re.findall(r"<p>(.*?)</p>", said, re.S)
                 for sentence in SENTENCE_RE.split(text(paragraph))]
    grant = next((sentence for sentence in sentences if GRANT_RE.search(sentence)), None)
    without = next((sentence for sentence in sentences if WITHOUT_DECRYPT_RE.search(sentence)), None)
    if grant is None or without is None:
        raise ValueError(f"{ENV_ENCRYPTION} no longer says Lambda uses the caller's permissions to create a grant, or "
                         f"that those without Decrypt cannot view the environment variables")
    found = {}
    for item in re.findall(r'<li class="listitem">(.*?)</li>', said, re.S):
        words = text(item)
        matched = ITEM_RE.match(words)
        kind = next((name for name, expected in ITEM_KINDS.items()
                     if matched and expected.match(matched.group("words"))), None)
        if kind is None or kind in found:
            raise ValueError(f"{ENV_ENCRYPTION} lists '{words}', which is none of the permissions it listed once each: "
                             f"its wording changed")
        found[kind] = {"sentence": words, "actions": matched.group("actions").split(", ")}
    for kind in ("configure", "view"):
        if kind not in found:
            raise ValueError(f"{ENV_ENCRYPTION} no longer lists the actions needed to {kind} a customer managed key")
    return {"grant": grant, "withoutDecrypt": without, **dict(sorted(found.items()))}


def via_service(page: str) -> dict:
    """The `kms:ViaService` value the condition keys page gives requests Lambda makes to AWS KMS."""
    matched = VIA_RE.search(body(page))
    if matched is None:
        raise ValueError(f"{CONDITIONS} no longer gives the kms:ViaService value of AWS Lambda")
    return {"key": "kms:ViaService", "value": plain(matched.group("value")).strip()}


def context(page: str) -> dict:
    """The encryption context key the key policy of the .zip package page gives Lambda's requests, with the value its
    example gives it: a Lambda function's ARN."""
    for matched in CONTEXT_RE.finditer(plain(body(page))):
        if FUNCTION_ARN_RE.match(matched.group("value")):
            return {"key": matched.group("key"), "example": matched.group("value"), "holds": "function"}
    raise ValueError(f"{ZIP_ENCRYPTION} no longer gives a kms:EncryptionContext key holding a function's ARN")


def filter_criteria(filtering: str, at_rest: str) -> dict:
    """What the filtering page says Lambda needs of AWS KMS for encrypted filter criteria: each action by what it is for
    (`FILTER_KINDS`), the operation whose response redacts them, and the keys of the encryption context, with the
    sentence on a source that has no ARN; and the operations the page on encryption at rest says generate a data key."""
    found = {}
    for paragraph in re.findall(r"<p>(.*?)</p>", filtering, re.S):
        matched = ITEM_RE.match(text(paragraph))
        if matched is None:
            continue
        kind, words = next(((name, said) for name, expected in FILTER_KINDS.items()
                            if (said := expected.match(matched.group("words")))), (None, None))
        if kind is None or kind in found:
            raise ValueError(f"{FILTERING} says '{text(paragraph)}', which is none of the permissions it gave once "
                             f"each: its wording changed")
        found[kind] = {"sentence": text(paragraph), "actions": matched.group("actions").split(", "),
                       **({"operations": words.group("operations").split(" or ")} if "operations" in
                          words.groupdict() else {})}
    if set(found) != set(FILTER_KINDS):
        raise ValueError(f"{FILTERING} no longer gives the permissions to {sorted(set(FILTER_KINDS) - set(found))} "
                         f"filter criteria")
    said, encrypts = text(filtering), ENCRYPTS_RE.search(text(at_rest))
    redacted, forwards, without = (expected.search(said) for expected in (REDACTED_RE, FORWARDS_RE, WITHOUT_SOURCE_RE))
    if redacted is None or forwards is None or without is None:
        raise ValueError(f"{FILTERING} no longer says whose response redacts encrypted filter criteria, or which "
                         f"encryption context Lambda forwards")
    if encrypts is None:
        raise ValueError(f"{AT_REST} no longer says which calls have Lambda generate a data key for filter criteria")
    return {
        "permissions": dict(sorted(found.items())),
        "redacted": {"sentence": redacted.group(), "operations": [redacted.group("operations")]},
        "encrypts": {"sentence": encrypts.group(), "operations": encrypts.group("operations").split(" or ")},
        "context": {"sentence": forwards.group(), "keys": forwards.group("keys").split(" and "),
                    "withoutSource": without.group()},
    }


def build(pages: dict[str, str]) -> dict:
    """The vendored file from the pages, by URL."""
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "What each page says a Lambda caller needs of AWS KMS for a function whose environment variables "
                    "are encrypted with a customer managed key, as it stands: the actions to configure the key and "
                    "to view and manage the variables, the kms:ViaService value of Lambda's endpoint, and the "
                    "encryption context key of Lambda's requests; and what they say of an event source mapping "
                    "whose filter criteria are encrypted with one.",
        },
        "permissions": permissions(pages[ENV_ENCRYPTION]),
        "viaService": via_service(pages[CONDITIONS]),
        "context": context(pages[ZIP_ENCRYPTION]),
        "filterCriteria": filter_criteria(pages[FILTERING], pages[AT_REST]),
    }


def fetch_all(fetch=fetch_url) -> tuple[dict[str, str]]:
    """Every page `build` reads, by URL."""
    return ({url: fetch(url) for url in PAGES},)


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the pages now say something other than the vendored file, its date aside."""
    built = build(pages)
    return any(vendored.get(key) != built[key] for key in ("permissions", "viaService", "context", "filterCriteria"))


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the pages")
    args = parser.parse_args(argv)
    try:
        (pages,) = fetch_all(fetch)
        if args.verify:
            if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), pages):
                print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the Lambda pages do: run "
                      f"tools/aws/fetch_lambda_kms_permissions.py and then make iam-authorized-actions-sync",
                      file=sys.stderr)
                return 1
            print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the Lambda pages")
            return 0
        built = build(pages)
    except (OSError, ValueError) as e:
        print(f"error: could not read the Lambda pages ({e})", file=sys.stderr)
        return 2
    OUTPUT.write_text(json.dumps(built, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
