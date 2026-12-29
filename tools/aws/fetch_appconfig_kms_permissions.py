#!/usr/bin/env python3
"""Vendor what AWS says configuration data encrypted with a customer managed key needs of AWS KMS into
tools/aws/sources/appconfig-kms-permissions.json, a source of the IAM tables.

Neither the Service Reference nor botocore says so. The AWS AppConfig user guide does, under "Data encryption at rest
for AWS AppConfig":

- when AppConfig uses a key: "Each time a new version of configuration data is created using the
  CreateHostedConfigurationVersion API operation, AWS AppConfig generates an AWS KMS data key", "When the data is later
  accessed, either during the GetHostedConfigurationVersion or StartDeployment API operations, AWS AppConfig decrypts
  the configuration data" and "AWS AppConfig generates the AWS KMS data key with this KmsKeyIdentifier to encrypt data
  on the StartDeployment API operation";
- the policy the identity calling CreateHostedConfigurationVersion, StartDeployment and GetLatestConfiguration needs,
  each after the sentence naming the operation;
- in the AWS CloudTrail event of a decryption: the encryption context, one pair holding the deployment's ARN, and the
  principal AppConfig is named by.

    https://docs.aws.amazon.com/appconfig/latest/userguide/appconfig-security.html

The page gives a hosted version's data "a key corresponding to the type of data" and doesn't write it. AWS's emulator
evaluation suite, whose checks were each "verified against at least two sandboxed AWS accounts, so it asserts real AWS
behavior", does: "Hosted data keys carry aws:appconfig:hostedconfigurationversion:arn naming the version".

    https://github.com/aws/aws-emulator-evaluation-suite/tree/main/behavioral/appconfig__kms (CC0-1.0)

Each sentence is copied as it stands, with the operations it names; of a policy, only its action; of the event, only its
name, what invoked it and its encryption context, the ARN as the type of its resource. A page in any other form is
refused, so a reworded page fails rather than dropping a check. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_appconfig_kms_permissions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_appconfig_kms_permissions.py --verify  # online: the file still says what they do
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
from fetch_aps_kms_permissions import blocks, fetch_url, inline_text, one, section

PAGE = "https://docs.aws.amazon.com/appconfig/latest/userguide/appconfig-security.html"
CHECK = ("https://raw.githubusercontent.com/aws/aws-emulator-evaluation-suite/main/behavioral/appconfig__kms/"
         "check_hosted_version_key_scoped_to_one_version_arn_rejects_the_next_version.py")
SOURCES = (PAGE, CHECK)
SECTION = "appconfig-security-data-encryption"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/appconfig-kms-permissions.json"
# What --verify compares, the file's date aside.
FIELDS = ("versionEncrypted", "versionDecrypted", "deploymentEncrypted", "callers", "event", "versionContext")

VERSION_ENCRYPTED_RE = re.compile(r"^Each time a new version of configuration data is created using the (\w+) API "
                                  r"operation, AWS AppConfig generates an AWS KMS data key from the KmsKeyIdentifier "
                                  r"to encrypt the data before storing it\.$")
VERSION_DECRYPTED_RE = re.compile(r"^When the data is later accessed, either during the (\w+) or (\w+) API operations, "
                                  r"AWS AppConfig decrypts the configuration data using information about the "
                                  r"generated data key\.$")
DEPLOYMENT_ENCRYPTED_RE = re.compile(r"^AWS AppConfig generates the AWS KMS data key with this KmsKeyIdentifier to "
                                     r"encrypt data on the (\w+) API operation\.$")
# The sentence before a policy naming whose it is.
CALLER_RE = re.compile(r"the identity calling (?P<operation>\w+) needs the following (?:IAM )?policy(?: statement)? "
                       r"which can be assigned to a user, group, or role:$")
PART_RE = re.compile(r"<(?P<tag>p|pre)\b[^>]*>.*?</(?P=tag)>", re.S)
# The ARN in the page's event, its Region, its account and its IDs written as words.
ARN_RE = re.compile(r"^arn:[\w-]+:(?P<service>[\w-]+):[\w-]*:\w*:(?:\w+/\w+/)*(?P<resource>\w+)/\w+$")
CONTEXT_RE = re.compile(r"^Hosted data keys carry (?P<key>[\w:]+) naming the version\b")


def operations(fragment: str, pattern: re.Pattern, what: str) -> dict:
    """The one sentence on `what`, with the operations it names."""
    match, sentence = one(fragment, pattern, what, PAGE)
    return {"sentence": sentence, "operations": list(match.groups())}


def callers(fragment: str) -> dict[str, dict]:
    """The one AWS KMS action the policy after each sentence on the identity calling an operation allows."""
    found: dict[str, dict] = {}
    said = None
    for part in PART_RE.finditer(fragment):
        if part.group("tag") == "p":
            text = inline_text(part.group(0))
            match = CALLER_RE.search(text)
            # The page writes the language of a policy in a paragraph of its own between the two.
            said = (match, text) if match else said
            continue
        if said is None:
            continue
        (match, text), said = said, None
        statements = json.loads(blocks(part.group(0))[0])["Statement"]
        actions = {action for statement in statements
                   for action in ([statement["Action"]] if isinstance(statement["Action"], str)
                                  else statement["Action"])}
        if len(actions) != 1 or {statement["Effect"] for statement in statements} != {"Allow"} \
                or match.group("operation") in found:
            raise ValueError(f"{PAGE} gives the identity calling {match.group('operation')} the policy {statements}, "
                             f"not one allowing one action: its layout changed")
        found[match.group("operation")] = {"sentence": text, "action": actions.pop()}
    if said is not None or not found:
        raise ValueError(f"{PAGE} gives {sorted(found)} a policy, and none after '{said}': its layout changed")
    return found


def event(fragment: str) -> dict:
    """The page's AWS CloudTrail event of a decryption: its name, the service invoking it and its encryption context."""
    given = [json.loads(block) for block in blocks(fragment) if '"eventVersion"' in block]
    if len(given) != 1:
        raise ValueError(f"{PAGE} gives {len(given)} AWS CloudTrail events, not one: its layout changed")
    record = given[0]
    context = record["requestParameters"]["encryptionContext"]
    if record["eventSource"] != "kms.amazonaws.com" or len(context) != 1:
        raise ValueError(f"{PAGE} gives an event of {record['eventSource']} with the encryption context {context}, not "
                         f"one of AWS KMS with one pair")
    (key, arn), = context.items()
    named = ARN_RE.match(arn)
    if named is None:
        raise ValueError(f"{PAGE} gives its encryption context the value {arn}, not an ARN")
    return {"name": record["eventName"], "invokedBy": record["userIdentity"]["invokedBy"],
            "encryptionContext": {"key": key, "service": named.group("service"), "resource": named.group("resource")}}


def version_context(check: str) -> dict:
    """The check's sentence on the encryption context of a hosted version's data key, with the key it names, which has
    to be the one the policy of the check's own key is conditioned on, holding the ARN of a hosted version."""
    tree = ast.parse(check)
    run = next((node for node in tree.body if isinstance(node, ast.FunctionDef) and node.name == "run"), None)
    constants = {target.id: node.value.value for node in tree.body if isinstance(node, ast.Assign)
                 and isinstance(node.value, ast.Constant) for target in node.targets if isinstance(target, ast.Name)}
    said = re.sub(r"\s+", " ", ast.get_docstring(run) or "") if run is not None else ""
    found = CONTEXT_RE.match(said)
    if found is None:
        raise ValueError(f"{CHECK} begins '{said[:90]}', not with the context of a hosted version's data key: its "
                         f"wording changed")
    key = found.group("key")
    if constants.get("_VERSION_CTX") != f"kms:EncryptionContext:{key}":
        raise ValueError(f"{CHECK} says {key} of a key it conditions on {constants.get('_VERSION_CTX')}")
    kinds = {part.value.rsplit("/", 1)[1] for part in ast.walk(run) if isinstance(part, ast.Constant)
             and isinstance(part.value, str) and re.fullmatch(r"/[a-z]+", part.value)}
    if len(kinds) != 1:
        raise ValueError(f"{CHECK} writes ARNs ending in {sorted(kinds)}, not in one resource: its layout changed")
    return {"key": key, "resource": kinds.pop(), "sentence": said.split(", so ", 1)[0], "check": CHECK}


def build(fetch) -> dict:
    fragment = section(fetch(PAGE), SECTION, PAGE)
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The AWS AppConfig user guide's sentences on when AppConfig generates and decrypts a data key "
                    "under a customer managed key, the AWS KMS action it gives the identity calling each operation, "
                    "and what its AWS CloudTrail event of a decryption says of the request; and the AWS evaluation "
                    "suite check recording the encryption context of a hosted version's data key.",
        },
        "versionEncrypted": operations(fragment, VERSION_ENCRYPTED_RE, "what encrypts a hosted version"),
        "versionDecrypted": operations(fragment, VERSION_DECRYPTED_RE, "what decrypts a hosted version"),
        "deploymentEncrypted": operations(fragment, DEPLOYMENT_ENCRYPTED_RE, "what encrypts a deployment's data"),
        "callers": callers(fragment),
        "event": event(fragment),
        "versionContext": version_context(fetch(CHECK)),
    }


def fetch_all(fetch=fetch_url) -> tuple[str, str]:
    """The user guide's page and the evaluation suite's check, in the order `stale` takes them."""
    return fetch(PAGE), fetch(CHECK)


def stale(vendored: dict, page: str, check: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    pages = {PAGE: page, CHECK: check}
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the AWS AppConfig user guide and the AWS evaluation suite",
                                "iam-authorized-actions-sync",
                                lambda built: f"the policies of {len(built['callers'])} operations")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
