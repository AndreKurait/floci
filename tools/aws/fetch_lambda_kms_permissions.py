#!/usr/bin/env python3
"""Vendor what AWS says a Lambda caller needs of AWS KMS for a function whose environment variables are encrypted with a
customer managed key into tools/aws/sources/lambda-kms-permissions.json, a source of the IAM tables.

The Service Reference lists GetFunction as authorized by lambda:GetFunction alone, and botocore says nothing of KMS.
AWS's own pages do, in three places, each read for what it says:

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


def build(pages: dict[str, str]) -> dict:
    """The vendored file from the three pages, by URL."""
    return {
        "_source": {
            "pages": [ENV_ENCRYPTION, CONDITIONS, ZIP_ENCRYPTION],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "What each page says a Lambda caller needs of AWS KMS for a function whose environment variables "
                    "are encrypted with a customer managed key, as it stands: the actions to configure the key and "
                    "to view and manage the variables, the kms:ViaService value of Lambda's endpoint, and the "
                    "encryption context key of Lambda's requests.",
        },
        "permissions": permissions(pages[ENV_ENCRYPTION]),
        "viaService": via_service(pages[CONDITIONS]),
        "context": context(pages[ZIP_ENCRYPTION]),
    }


def fetch_all(fetch=fetch_url) -> tuple[dict[str, str]]:
    """Every page `build` reads, by URL."""
    return ({url: fetch(url) for url in (ENV_ENCRYPTION, CONDITIONS, ZIP_ENCRYPTION)},)


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the pages now say something other than the vendored file, its date aside."""
    built = build(pages)
    return any(vendored.get(key) != built[key] for key in ("permissions", "viaService", "context"))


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
