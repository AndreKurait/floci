#!/usr/bin/env python3
"""Vendor what AWS says the user submitting an Amazon EMR Serverless job run needs of AWS KMS for the keys the run's
logs and its workers' disks are encrypted with, into tools/aws/sources/emr-serverless-kms-permissions.json, a source of
the IAM tables.

Neither the Service Reference nor botocore says so. The EMR Serverless user guide does, on two pages, each with the
sentence

    If the user who submits the job lacks the KMS key permissions, EMR Serverless rejects the job run submission.
    https://docs.aws.amazon.com/emr/latest/EMR-Serverless-UserGuide/jobs-log-encryption.html
    https://docs.aws.amazon.com/emr/latest/EMR-Serverless-UserGuide/disk-encryption-cmk.html

This script copies, as they stand, of each page: every sentence naming the configuration that encrypts with "your own
KMS key" "when you submit a job run", with that configuration, the member its example gives the key by and the one it
gives an encryption context by, if any; and the paragraph on the user who submits the job, with the AWS KMS actions of
the IAM policy after it, which have to be those of the key policy before that, and the conditions the key policy sets.
A page in any other form is refused. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_emr_serverless_kms_permissions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_emr_serverless_kms_permissions.py --verify  # online: the file still says what they do
"""
from __future__ import annotations

import argparse
import html
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

from fetch_eks_conditions import fetch_url

GUIDE = "https://docs.aws.amazon.com/emr/latest/EMR-Serverless-UserGuide/"
PAGES = (GUIDE + "jobs-log-encryption.html", GUIDE + "disk-encryption-cmk.html")
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/emr-serverless-kms-permissions.json"

BLOCK_RE = re.compile(r"<h[1-3]\b[^>]*>(?P<heading>.*?)</h[1-3]>|<p>(?P<paragraph>.*?)</p>"
                      r"|<pre\b[^>]*>(?P<code>.*?)</pre>", re.S)
ENCRYPTS_RE = re.compile(r"^To encrypt .+ with your own KMS key, use the (?P<configuration>\w+) configuration when you "
                         r"submit a job run\.$")
SUBMITTER_RE = re.compile(r"^The user who submits the job (?:.+ )?must have permissions to use the key\. .+ If the user "
                          r"who submits the job lacks the KMS key permissions, EMR Serverless rejects the job run "
                          r"submission\.$")
# What the pages' examples write for a key's ARN and for an encryption context.
KEY_VALUE = "key-arn"
CONTEXT_VALUE = {"key": "value"}


def text(fragment: str) -> str:
    """A fragment of the page as text, its tags and comments left out and its spaces collapsed."""
    return re.sub(r"\s+", " ", html.unescape(re.sub(r"<!--.*?-->|<[^>]+>", "", fragment, flags=re.S))).strip()


def blocks(content: str) -> list[tuple[str, str]]:
    """The page's section headings, paragraphs and code, in its order, each with its text."""
    return [(match.lastgroup, text(match.group(match.lastgroup))) for match in BLOCK_RE.finditer(content)]


def configurations(page: str, content: str) -> list[dict]:
    """Each sentence naming a configuration of a job run that takes a key, with the members the example after it gives
    the key and an encryption context by."""
    found = []
    listed = blocks(content)
    for at, (kind, said) in enumerate(listed):
        named = ENCRYPTS_RE.match(said) if kind == "paragraph" else None
        if named is None:
            continue
        code = listed[at + 1][1] if at + 1 < len(listed) and listed[at + 1][0] == "code" else ""
        if "{" not in code:
            raise ValueError(f"{page} gives no example after {said!r}: its layout changed")
        example = json.loads(code[code.index("{"):code.rindex("}") + 1])
        example = example.get("monitoringConfiguration", example)
        given = example.get(named.group("configuration"), {})
        keys = [member for member, value in given.items() if value == KEY_VALUE]
        contexts = [member for member, value in given.items() if value == CONTEXT_VALUE]
        if list(example) != [named.group("configuration")] or len(keys) != 1 or len(contexts) > 1:
            raise ValueError(f"{page} follows {said!r} with an example of {example}, not of that configuration and one "
                             f"key: its layout changed")
        found.append({"sentence": said, "configuration": named.group("configuration"), "key": keys[0],
                      **({"context": contexts[0]} if contexts else {})})
    if not found:
        raise ValueError(f"{page} names no configuration that encrypts with a key: its wording changed")
    return found


def _statements(page: str, code: str) -> list[dict]:
    """The statements of a policy, or of the statements the page gives alone, each allowing AWS KMS actions."""
    found = []
    for given in json.loads(f"[{code}]"):
        statement = given.get("Statement", given)
        found += statement if isinstance(statement, list) else [statement]
    if any(statement["Effect"] != "Allow" for statement in found):
        raise ValueError(f"{page} gives the user who submits a job a statement that does not allow: {found}")
    return found


def submitter(page: str, content: str) -> dict:
    """The paragraph on the user who submits the job, the actions the page's IAM policy gives that user, and the
    conditions its key policy sets on them."""
    listed = blocks(content)
    said = [at for at, (kind, paragraph) in enumerate(listed) if kind == "paragraph" and SUBMITTER_RE.match(paragraph)]
    if len(said) != 1:
        raise ValueError(f"{page} says in {len(said)} paragraphs what the user who submits a job needs, not in one: "
                         f"its wording changed")
    policies = []
    for kind, block in listed[said[0] + 1:]:
        if kind == "heading":
            break
        if kind == "code" and '"kms:' in block:
            policies.append(_statements(page, block))
    actions = [[action for statement in policy for action in statement["Action"]] for policy in policies]
    if len(actions) != 2 or actions[0] != actions[1] or not all("Principal" in each for each in policies[0]):
        raise ValueError(f"{page} gives the user who submits a job the actions {actions}, not the same in a key policy "
                         f"and an IAM policy: its layout or its wording changed")
    conditions = [{"actions": statement["Action"], "keys": statement["Condition"]["StringEquals"]}
                  for statement in policies[0] if "Condition" in statement]
    return {"sentence": listed[said[0]][1], "actions": actions[1], "conditions": conditions}


def build(*contents: str) -> dict:
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The guide's sentences on the configurations of a job run encrypting its logs or its workers' "
                    "disks with a key, each with the members naming the key and an encryption context, and its "
                    "paragraphs on what the user who submits the job needs of the key, with the actions of its "
                    "policies and the conditions of its key policy, copied as they stand.",
        },
        "pages": [{"page": page, "configurations": configurations(page, content), "submitter": submitter(page, content)}
                  for page, content in zip(PAGES, contents, strict=True)],
    }


def fetch_all(fetch=fetch_url) -> tuple[str, ...]:
    return tuple(fetch(page) for page in PAGES)


def stale(vendored: dict, contents: tuple[str, ...]) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    built = build(*contents)
    return any(vendored.get(key) != built[key] for key in built if key != "_source")


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the pages")
    args = parser.parse_args(argv)
    try:
        contents = fetch_all(fetch)
        built = build(*contents)
    except (OSError, ValueError) as error:
        print(f"error: {error}", file=sys.stderr)
        return 2
    if args.verify:
        if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), contents):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the EMR Serverless user guide does: run "
                  f"tools/aws/fetch_emr_serverless_kms_permissions.py and then make iam-authorized-actions-sync",
                  file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the pages")
        return 0
    OUTPUT.write_text(json.dumps(built, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['pages'])} pages)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
