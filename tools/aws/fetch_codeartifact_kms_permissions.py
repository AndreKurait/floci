#!/usr/bin/env python3
"""Vendor what AWS says a CodeArtifact domain encrypted with a customer managed key needs of AWS KMS into
tools/aws/sources/codeartifact-kms-permissions.json, a source of the IAM tables.

The Service Reference doesn't say so. botocore names the two permissions where it documents CreateDomain's
`encryptionKey`, but in the user guide the sentence also names the operation, and the guide gives the service's name in
kms:ViaService. The CodeArtifact user guide says it:

- under "Forward access sessions": "There are two CodeArtifact API actions that require the calling principal to have
  permissions in other services", one of them "CreateDomain, when providing a non-default encryption key, requires both
  kms:DescribeKey and kms:CreateGrant on the KMS key along with codeartifact:CreateDomain";
- in its example of the key's policy: the statement that "allows AWS CodeArtifact to create grants and view key details
  on behalf of authorized users", with those two actions and the value of kms:ViaService.

    https://docs.aws.amazon.com/codeartifact/latest/ug/security_iam_service-with-iam.html
    https://docs.aws.amazon.com/codeartifact/latest/ug/domain-create.html

The guide doesn't say what the grant holds. AWS's emulator evaluation suite, whose checks were each "verified against at
least two sandboxed AWS accounts, so it asserts real AWS behavior", does: its grantee, its retiring principal, its
operations and the encryption context it is limited to.

    https://github.com/aws/aws-emulator-evaluation-suite/tree/main/behavioral/codeartifact__kms (CC0-1.0)

Of each page the sentence or statement is copied as it stands; of the check, what it compares each member of the grant
with, the Region, the account and the domain's name as placeholders. A page or a check in any other form is refused, so
a reworded one fails rather than dropping a permission. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_codeartifact_kms_permissions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_codeartifact_kms_permissions.py --verify  # online: the file still says what they do
"""
from __future__ import annotations

import ast
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import http_fetch
import vendored_sources
from fetch_aps_kms_permissions import blocks, fetch_url, one, section

GUIDE = "https://docs.aws.amazon.com/codeartifact/latest/ug/"
PERMISSIONS_PAGE = GUIDE + "security_iam_service-with-iam.html"
PERMISSIONS_SECTION = "security_iam_service-with-iam-principal-permissions"
POLICY_PAGE = GUIDE + "domain-create.html"
POLICY_SECTION = "create-domain-kms-key-policy-example"
CHECK = ("https://raw.githubusercontent.com/aws/aws-emulator-evaluation-suite/main/behavioral/codeartifact__kms/"
         "check_customer_key_domain_grant_is_scoped_to_the_domain_and_retired_on_delete.py")
SOURCES = (PERMISSIONS_PAGE, POLICY_PAGE, CHECK)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/codeartifact-kms-permissions.json"
# What --verify compares, the file's date aside.
FIELDS = ("needed", "keyPolicy", "grant")

NEEDED_RE = re.compile(r"^(?P<operation>\w+), when providing a non-default encryption key, requires both "
                       r"(?P<first>kms:\w+) and (?P<second>kms:\w+) on the KMS key along with "
                       r"codeartifact:(?P=operation)\.$")
VIA_SERVICE = "kms:ViaService"
# How the check reads each member of the grant it compares.
MEMBERS = {
    "grant['GranteePrincipal']": "GranteePrincipal",
    "grant.get('RetiringPrincipal')": "RetiringPrincipal",
    "set(grant['Operations'])": "Operations",
    "grant.get('Constraints', {}).get('EncryptionContextSubset')": "EncryptionContextSubset",
}
PLACEHOLDERS = {"ctx.region": "<Region>", "ctx.account": "<Account>", "domain": "<Domain>"}
DOMAIN_ARN_RE = re.compile(r"^arn:aws:codeartifact:<Region>:<Account>:(?P<resource>\w+)/<Domain>$")


def needed(page: str) -> dict:
    """The operation that needs AWS KMS actions of its caller, and those actions in the sentence's order."""
    match, sentence = one(section(page, PERMISSIONS_SECTION, PERMISSIONS_PAGE), NEEDED_RE,
                          "what a domain's encryption key needs of the caller", PERMISSIONS_PAGE)
    return {"sentence": sentence, "operation": match.group("operation"),
            "actions": [match.group("first"), match.group("second")]}


def key_policy(page: str) -> dict:
    """The one statement of the example policy that is limited to requests CodeArtifact makes."""
    statements = [statement for block in blocks(section(page, POLICY_SECTION, POLICY_PAGE))
                  for statement in json.loads(block)["Statement"]
                  if VIA_SERVICE in statement.get("Condition", {}).get("StringEquals", {})]
    if len(statements) != 1 or statements[0]["Effect"] != "Allow":
        raise ValueError(f"{POLICY_PAGE} gives {len(statements)} statements limited by {VIA_SERVICE}, not one Allow: "
                         f"its layout changed")
    return {"actions": statements[0]["Action"],
            "viaService": statements[0]["Condition"]["StringEquals"][VIA_SERVICE]}


def written(node: ast.AST, names: dict[str, ast.AST]):
    """What an expression of the check is, a name as what it was assigned and what a string is formatted with as its
    placeholder."""
    if isinstance(node, ast.Constant) and isinstance(node.value, str):
        return node.value
    if isinstance(node, ast.JoinedStr):
        return "".join(PLACEHOLDERS[ast.unparse(part.value)] if isinstance(part, ast.FormattedValue)
                       else part.value for part in node.values)
    if isinstance(node, ast.Set):
        return sorted(written(each, names) for each in node.elts)
    if isinstance(node, ast.Dict):
        return {written(key, names): written(value, names) for key, value in zip(node.keys, node.values)}
    if isinstance(node, ast.Name):
        return written(names[node.id], names)
    raise KeyError(ast.unparse(node))


def grant(check: str) -> dict:
    """What the check compares each member of the domain's one grant with."""
    run = next((node for node in ast.parse(check).body if isinstance(node, ast.FunctionDef) and node.name == "run"),
               None)
    if run is None:
        raise ValueError(f"{CHECK} has no function run: its layout changed")
    names = {target.id: node.value for node in ast.walk(run) if isinstance(node, ast.Assign)
             for target in node.targets if isinstance(target, ast.Name)}
    found: dict[str, object] = {}
    for node in ast.walk(run):
        if not (isinstance(node, ast.Assert) and isinstance(node.test, ast.Compare)
                and isinstance(node.test.ops[0], ast.Eq)):
            continue
        read = node.test.left
        member = MEMBERS.get(ast.unparse(names[read.id] if isinstance(read, ast.Name) and read.id in names else read))
        if member is None:
            continue
        try:
            value = written(node.test.comparators[0], names)
        except KeyError as unread:
            raise ValueError(f"{CHECK} compares the grant's {member} with {unread}: its layout changed") from unread
        if found.setdefault(member, value) != value:
            raise ValueError(f"{CHECK} compares the grant's {member} with two values: its layout changed")
    if set(found) != set(MEMBERS.values()):
        raise ValueError(f"{CHECK} compares {sorted(found)} of the grant, not {sorted(MEMBERS.values())}: its layout "
                         f"changed")
    context = found["EncryptionContextSubset"]
    (key, arn), = context.items() if len(context) == 1 else [("", "")]
    named = DOMAIN_ARN_RE.match(arn)
    if named is None:
        raise ValueError(f"{CHECK} limits the grant to the encryption context {context}, not to the domain's ARN")
    return {"granteePrincipal": found["GranteePrincipal"], "retiringPrincipal": found["RetiringPrincipal"],
            "operations": found["Operations"],
            "encryptionContextSubset": {"key": key, "resource": named.group("resource")}, "check": CHECK}


def build(fetch) -> dict:
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The CodeArtifact user guide's sentence on the AWS KMS actions CreateDomain needs of its caller "
                    "for a customer managed key, and the statement of its example key policy for requests CodeArtifact "
                    "makes; and what the AWS evaluation suite records of the grant CodeArtifact creates for a domain.",
        },
        "needed": needed(fetch(PERMISSIONS_PAGE)),
        "keyPolicy": key_policy(fetch(POLICY_PAGE)),
        "grant": grant(fetch(CHECK)),
    }


def fetch_all(fetch=fetch_url) -> tuple[str, str, str]:
    """The user guide's two pages and the evaluation suite's check, in the order `stale` takes them."""
    return fetch(PERMISSIONS_PAGE), fetch(POLICY_PAGE), fetch(CHECK)


def stale(vendored: dict, permissions: str, policy: str, check: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    pages = {PERMISSIONS_PAGE: permissions, POLICY_PAGE: policy, CHECK: check}
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the CodeArtifact user guide and the AWS evaluation suite",
                                "iam-authorized-actions-sync",
                                lambda built: f"{len(built['needed']['actions'])} actions of the caller")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
