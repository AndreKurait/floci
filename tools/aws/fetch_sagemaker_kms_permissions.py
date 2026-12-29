#!/usr/bin/env python3
"""Vendor what the Amazon SageMaker AI developer guide asks of AWS KMS into
tools/aws/sources/sagemaker-kms-permissions.json, a source of the IAM tables.

Neither the Service Reference nor botocore says what the caller of a SageMaker operation needs on the KMS key it names.
The guide's table of operations does: each row lists the permissions the operation requires, and says when those of AWS
KMS are. Another page says whose permission the grant for the volume of a training job takes, and what it allows.

    https://docs.aws.amazon.com/sagemaker/latest/dg/api-permissions-reference.html
    https://docs.aws.amazon.com/sagemaker/latest/dg/encryption-at-rest-training-permissions.html

This script copies, for each operation whose row names an action of AWS KMS, those actions and the condition the guide
gives them, and the sentences on the grant, word for word. An action without one of the conditions known here, or a page
in any other form, is refused, so a reworded one fails rather than dropping a check. Nothing in the output is written by
hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_sagemaker_kms_permissions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_sagemaker_kms_permissions.py --verify  # online: the file still says what it does
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import http_fetch
import vendored_sources
from fetch_aps_kms_permissions import body, fetch_url
from regen_aps_prometheus_apis import inline_text

PAGE = "https://docs.aws.amazon.com/sagemaker/latest/dg/api-permissions-reference.html"
TRAINING_PAGE = "https://docs.aws.amazon.com/sagemaker/latest/dg/encryption-at-rest-training-permissions.html"
SOURCES = (PAGE, TRAINING_PAGE)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/sagemaker-kms-permissions.json"
# What --verify compares, the file's date aside.
FIELDS = ("operations", "volumeGrant")

COLUMNS = ["Amazon SageMaker AI API Operations", "Required Permissions (API Actions)", "Resources"]
# A paragraph of the permissions: an action, alone or with the condition it is required under, or the condition of the
# actions of the paragraphs after it.
ACTION_RE = re.compile(r"^(?P<action>[a-z][a-z0-9-]*:[A-Za-z*]+)(?: \((?P<condition>required .+)\))?$")
HEADING_RE = re.compile(r"^(?P<condition>(?:The following permissions? (?:is|are) required|Required) .+):$")
# Where the key is named, and whether a permission of the role the request passes does as well as the caller's.
KEY_OF_A_CALLER = (r"(?:if a KMS customer managed key is specified for (?P<given>KmsKeyId)"
                   r"|only if the associated (?P<holder>EndPointConfig) has a (?P<held>KmsKeyId) specified"
                   r"|only if you specif(?:y|ied) an encryption key(?: when you created (?:the|your) notebook "
                   r"instance)?)")
KEY_OF_A_ROLE_TOO = (r"only if (?:any of )?the associated (?P<configuration>[A-Z]\w+) ha(?:s|ve) a specified "
                     r"(?P<volume>VolumeKmsKeyId) and the associated role does not have a policy that permits this "
                     r"action")
CONDITION_RE = re.compile(rf"^(?:The following permissions? (?:is|are) )?[Rr]equired (?:{KEY_OF_A_CALLER}"
                          rf"|{KEY_OF_A_ROLE_TOO})$")
# What the other page says of the grant on a volume's key: what it allows, whose permission it takes, and that the
# request for it comes through no service.
GRANT_RE = re.compile(r"Every training job that specifies VolumeKmsKeyId needs (?P<action>kms:CreateGrant)\. When the "
                      r"job starts, SageMaker AI creates a grant on the key\. The grant lets SageMaker AI create the "
                      r"encrypted Amazon EBS volume, and it allows (?P<allows>[A-Za-z]+(?:, [A-Za-z]+)*, and [A-Za-z]+)"
                      r"\. SageMaker AI retires the grant when the job ends\.")
ROLE_RE = re.compile(r"(?P<role>SageMaker AI creates the volume grant with the execution role\. For a training job "
                     r"that you create directly, if the execution role lacks permission, SageMaker AI tries again with "
                     r"the credentials of the principal that called (?P<operation>CreateTrainingJob)\.) Training jobs "
                     r"that a hyperparameter tuning job creates don't have this fallback\.")
DIRECT_RE = re.compile(r"AllowSageMakerVolumeEncryption allows (?P<action>kms:CreateGrant)\. (?P<direct>It has no "
                       r"kms:ViaService condition because SageMaker AI calls CreateGrant directly with the execution "
                       r"role, not through another AWS service\.)")


def cells(row: str) -> list[str]:
    return re.findall(r"<t[dh]\b[^>]*>(.*?)</t[dh]>", row, re.S)


def permissions(cell: str) -> list[tuple[str, str | None]]:
    """Each action a cell of the second column lists, with the condition the guide requires it under, None for one
    required always. A condition ending in a colon holds for the actions after it, up to the next one."""
    found, heading = [], None
    for paragraph in re.findall(r"<p\b[^>]*>(.*?)</p>", cell, re.S):
        said = inline_text(paragraph)
        listed, headed = ACTION_RE.match(said), HEADING_RE.match(said)
        if headed:
            heading = headed.group("condition")
        elif listed:
            found.append((listed.group("action"), listed.group("condition") or heading))
        elif "kms:" in said:
            raise ValueError(f"{PAGE} names an action of AWS KMS in words this script does not know: {said}")
    return found


def read(page: str) -> dict[str, dict]:
    """The operations of the guide's table that need something of AWS KMS, each with those actions, the condition they
    are required under, the member it names, None for `an encryption key`, and whether the role's permission does."""
    tables = [table for table in re.findall(r"<table\b.*?</table>", body(page), re.S)
              if [inline_text(cell) for cell in cells(table.split("</tr>")[0])] == COLUMNS]
    if len(tables) != 1:
        raise ValueError(f"{PAGE} has {len(tables)} tables of operations and permissions, not one: its layout changed")
    operations: dict[str, dict] = {}
    for row in re.findall(r"<tr\b[^>]*>(.*?)</tr>", tables[0], re.S):
        columns = cells(row)
        if len(columns) != len(COLUMNS):
            if "kms:" in row:
                raise ValueError(f"{PAGE} has a row of {len(columns)} columns that names AWS KMS: its layout changed")
            continue
        named = [(action, condition) for action, condition in permissions(columns[1]) if action.startswith("kms:")]
        if not named:
            continue
        operation, conditions = inline_text(columns[0]), {condition for _, condition in named}
        match = CONDITION_RE.match(next(iter(conditions)) or "") if len(conditions) == 1 else None
        if match is None or operation in operations:
            raise ValueError(f"{PAGE} requires {named} for {operation} under {conditions}: its wording changed")
        operations[operation] = {
            "actions": [action for action, _ in named],
            "condition": next(iter(conditions)),
            "member": match.group("given") or match.group("held") or match.group("volume"),
            "of": match.group("holder") or match.group("configuration"),
            "orRole": match.group("volume") is not None,
        }
    if not operations:
        raise ValueError(f"{PAGE} names no action of AWS KMS any more: its layout changed")
    return dict(sorted(operations.items()))


def read_training(page: str) -> dict:
    """What the page on training jobs says of the grant on the key of a volume."""
    said = inline_text(re.sub(r"</(?:p|li)>", " ", body(page)))
    found = [list(pattern.finditer(said)) for pattern in (GRANT_RE, ROLE_RE, DIRECT_RE)]
    if any(len(matches) != 1 for matches in found):
        raise ValueError(f"{TRAINING_PAGE} says of the grant on a volume's key {[len(each) for each in found]} times "
                         f"what this script knows, not once each: its wording changed")
    grant, role, direct = (matches[0] for matches in found)
    return {
        "operation": role.group("operation"),
        "action": grant.group("action"),
        "allows": re.split(r", (?:and )?", grant.group("allows")),
        "role": role.group("role"),
        "direct": direct.group("direct"),
    }


def build(page: str, training: str) -> dict:
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The actions of AWS KMS the Amazon SageMaker AI developer guide's API permissions reference lists "
                    "for an operation, with the condition it requires them under. `member` names the key where the "
                    "condition does, `of` what holds that member where it is not the request itself, and `orRole` says "
                    "that the condition leaves out a request whose role has the permission. `volumeGrant` is what the "
                    "guide says of the grant on the key of a training job's volume: the operations it `allows`, whose "
                    "permission it takes (`role`), and that its request comes through no service (`direct`).",
        },
        "operations": read(page),
        "volumeGrant": read_training(training),
    }


def fetch_all(fetch=fetch_url) -> tuple[str, ...]:
    """The guide's pages, as `stale` takes them."""
    return tuple(fetch(page) for page in SOURCES)


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(*pages), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch,
                                lambda read_page: build(*map(read_page, SOURCES)),
                                "the Amazon SageMaker AI developer guide's pages on AWS KMS permissions",
                                "iam-authorized-actions-sync",
                                lambda built: f"{len(built['operations'])} operations that need AWS KMS")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
