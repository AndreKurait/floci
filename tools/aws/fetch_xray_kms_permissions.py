#!/usr/bin/env python3
"""Vendor what AWS says the user who has X-Ray encrypt its traces with a customer managed key needs of AWS KMS into
tools/aws/sources/xray-kms-permissions.json, a source of the IAM tables.

Neither the Service Reference nor botocore says so. The X-Ray developer guide does, in its section "User permissions
for encryption":

    For a customer managed key, configure your key with an access policy that allows the following actions:
    - User who configures the key in X-Ray has permission to call kms:CreateGrant and kms:DescribeKey.
    - Users who can access encrypted trace data have permission to call kms:Decrypt.

    Anyone with access to PutEncryptionConfig, included in AWSXrayFullAccess, can change the encryption configuration.

    https://docs.aws.amazon.com/xray/latest/devguide/security_iam_service-with-iam.html

This script copies the sentence leading the list, each item with the AWS KMS actions it names, and the sentence naming
the operation that changes the configuration. The page says neither what the grant holds nor which operations read
encrypted traces, so the output doesn't either. A page in any other form is refused. Nothing in the output is written
by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_xray_kms_permissions.py           # rewrite the vendored file from the page
    python3 tools/aws/fetch_xray_kms_permissions.py --verify  # online: the file still says what it does
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

from fetch_aps_kms_permissions import fetch_url, one, section

PAGE = "https://docs.aws.amazon.com/xray/latest/devguide/security_iam_service-with-iam.html"
SECTION = "xray-permissions-encryption"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/xray-kms-permissions.json"

LEAD_RE = re.compile(r"^For a customer managed key, configure your key with an access policy that allows the following "
                     r"actions:$")
ACTIONS = r"(?P<actions>kms:\w+(?:(?:, (?:and )?| and )kms:\w+)*)"
CONFIGURES_RE = re.compile(rf"^User who configures the key in X-Ray has permission to call {ACTIONS}\.$")
READS_RE = re.compile(rf"^Users who can access encrypted trace data have permission to call {ACTIONS}\.$")
OPERATION_RE = re.compile(r"^Anyone with access to (?P<operation>[A-Z]\w+), included in \w+, can change the encryption "
                          r"configuration\.$")


def allowed(fragment: str, pattern: re.Pattern, who: str) -> dict:
    """The one sentence on what `who` needs of AWS KMS, and the actions it names, in its order."""
    match, sentence = one(fragment, pattern, f"what {who} needs of AWS KMS", PAGE)
    return {"sentence": sentence, "actions": re.findall(r"kms:\w+", match.group("actions"))}


def build(page: str) -> dict:
    fragment = section(page, SECTION, PAGE)
    match, sentence = one(fragment, OPERATION_RE, "the operation changing the encryption configuration", PAGE)
    return {
        "_source": {
            "page": PAGE,
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The X-Ray developer guide's sentences on the AWS KMS actions a customer managed key's policy has "
                    "to allow the user who configures it and the users who read traces encrypted with it, and on the "
                    "operation that changes the encryption configuration, copied as they stand.",
        },
        "lead": one(fragment, LEAD_RE, "a customer managed key's policy", PAGE)[1],
        "configures": allowed(fragment, CONFIGURES_RE, "the user who configures the key"),
        "reads": allowed(fragment, READS_RE, "a user who reads encrypted traces"),
        "operation": {"sentence": sentence, "name": match.group("operation")},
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
                  f"tools/aws/fetch_xray_kms_permissions.py and then make iam-authorized-actions-sync", file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches {PAGE}")
        return 0
    OUTPUT.write_text(json.dumps(built, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
