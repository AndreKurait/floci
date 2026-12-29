#!/usr/bin/env python3
"""Vendor what the AWS Backup developer guide says who creates a vault under an AWS KMS key needs, into
tools/aws/sources/backup-kms-permissions.json, a source of the IAM tables.

The Service Reference lists the actions of AWS Backup and backup:TagResource for the two operations and nothing of
AWS KMS. Three pages of the guide do:

- its table of the permissions each operation needs, whose row for CreateBackupVault names five AWS KMS actions and
  backup-storage:MountCapsule beside the operation's own;
- its page on logically air-gapped vaults, whose key policy statement for the role that creates one ("Allow use of the
  key to create a logically air-gapped vault") names two, with the kms:ViaService of its requests;
- its page on encryption, whose example key policy allows kms:CreateGrant with a Condition (KmsCreateGrantPermissions)
  that names the key of the grant's encryption context.

    https://docs.aws.amazon.com/aws-backup/latest/devguide/access-control.html#backup-api-permissions-ref
    https://docs.aws.amazon.com/aws-backup/latest/devguide/logicallyairgappedvault.html#key-policy-lag-vault-creation
    https://docs.aws.amazon.com/aws-backup/latest/devguide/encryption.html#backup-permissions-grants-deny-statements

This script copies the row's actions, the statement's and the Condition on the grant. A page in any other form is
refused, so a reworded one fails rather than dropping a permission. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_backup_kms_permissions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_backup_kms_permissions.py --verify  # online: the file still says what they do
"""
from __future__ import annotations

import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import http_fetch
import vendored_sources
from fetch_aps_kms_permissions import blocks, fetch_url, inline_text, section

GUIDE = "https://docs.aws.amazon.com/aws-backup/latest/devguide/"
PERMISSIONS_PAGE = GUIDE + "access-control.html"
PERMISSIONS_SECTION = "backup-api-permissions-ref"
AIR_GAPPED_PAGE = GUIDE + "logicallyairgappedvault.html"
AIR_GAPPED_SECTION = "key-policy-lag-vault-creation"
ENCRYPTION_PAGE = GUIDE + "encryption.html"
ENCRYPTION_SECTION = "backup-permissions-grants-deny-statements"
SOURCES = (PERMISSIONS_PAGE, AIR_GAPPED_PAGE, ENCRYPTION_PAGE)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/backup-kms-permissions.json"
# What --verify compares, the file's date aside.
FIELDS = ("vault", "airGapped", "grant")

VAULT_OPERATION = "CreateBackupVault"
AIR_GAPPED_SID = "Allow use of the key to create a logically air-gapped vault"
GRANT_SID = "KmsCreateGrantPermissions"
CREATE_GRANT = "kms:CreateGrant"
ROW_RE = re.compile(r"<tr\b[^>]*>(.*?)</tr>", re.S)
CELL_RE = re.compile(r"<td\b[^>]*>(.*?)</td>", re.S)
CODE_RE = re.compile(r"<p>\s*<code\b[^>]*>([^<]*)</code>\s*</p>")
ACTION_RE = re.compile(r"[a-z][a-z-]*:[A-Z][A-Za-z]+")


def vault(page: str) -> dict:
    """The operation of the permissions table's row on creating a vault, and each action the row requires."""
    rows = [CELL_RE.findall(row) for row in ROW_RE.findall(section(page, PERMISSIONS_SECTION, PERMISSIONS_PAGE))]
    named = [cells for cells in rows if cells and inline_text(cells[0]) == VAULT_OPERATION]
    if len(named) != 1 or len(named[0]) != 3:
        raise ValueError(f"{PERMISSIONS_PAGE} gives no row of operation, permissions and resources to "
                         f"{VAULT_OPERATION}: its layout changed")
    actions = CODE_RE.findall(named[0][1])
    if not actions or inline_text(named[0][1]).split() != actions or not all(map(ACTION_RE.fullmatch, actions)):
        raise ValueError(f"{PERMISSIONS_PAGE} gives {VAULT_OPERATION} the permissions "
                         f"{inline_text(named[0][1])!r}, which are no list of actions: its wording changed")
    return {"operation": VAULT_OPERATION, "actions": actions}


def air_gapped(page: str) -> dict:
    """The key policy statement on who creates a logically air-gapped vault: its Sid, its actions and the
    kms:ViaService it holds them to."""
    statements = []
    for block in blocks(section(page, AIR_GAPPED_SECTION, AIR_GAPPED_PAGE)):
        try:
            statements.append(json.loads(block))
        except json.JSONDecodeError:
            # The other statements of the section have comments between their members.
            continue
    found = [statement for statement in statements if statement.get("Sid") == AIR_GAPPED_SID]
    if len(found) != 1:
        raise ValueError(f"{AIR_GAPPED_PAGE} gives {len(found)} statements {AIR_GAPPED_SID!r}, not one: its layout "
                         f"changed")
    statement = found[0]
    actions = statement.get("Action")
    condition = statement.get("Condition")
    via = condition.get("StringLike") if isinstance(condition, dict) and list(condition) == ["StringLike"] else None
    if (statement.get("Effect") != "Allow" or not isinstance(actions, list)
            or not all(isinstance(action, str) and ACTION_RE.fullmatch(action) for action in actions)
            or not isinstance(via, dict) or list(via) != ["kms:ViaService"]):
        raise ValueError(f"{AIR_GAPPED_PAGE} gives the statement {AIR_GAPPED_SID!r} another form: {statement}")
    return {"sid": AIR_GAPPED_SID, "actions": actions, "viaService": via["kms:ViaService"]}


def grant(page: str) -> dict:
    """The key policy statement on the grant AWS Backup creates on a customer's behalf: its Sid and its Condition."""
    policies = [json.loads(block) for block in blocks(section(page, ENCRYPTION_SECTION, ENCRYPTION_PAGE))]
    found = [statement for policy in policies for statement in policy.get("Statement", [])
             if statement.get("Sid") == GRANT_SID]
    if len(found) != 1:
        raise ValueError(f"{ENCRYPTION_PAGE} gives {len(found)} statements {GRANT_SID!r}, not one: its layout changed")
    statement = found[0]
    if (statement.get("Effect") != "Allow" or statement.get("Action") != [CREATE_GRANT]
            or not isinstance(statement.get("Condition"), dict)):
        raise ValueError(f"{ENCRYPTION_PAGE} gives the statement {GRANT_SID!r} another form: {statement}")
    return {"sid": GRANT_SID, "condition": statement["Condition"]}


def build(fetch) -> dict:
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The AWS Backup developer guide's row of the permissions CreateBackupVault needs, its key policy "
                    "statement for who creates a logically air-gapped vault, and its Condition on the grant AWS "
                    "Backup creates for a customer.",
        },
        "vault": vault(fetch(PERMISSIONS_PAGE)),
        "airGapped": air_gapped(fetch(AIR_GAPPED_PAGE)),
        "grant": grant(fetch(ENCRYPTION_PAGE)),
    }


def fetch_all(fetch=fetch_url) -> tuple[str, ...]:
    """The guide's three pages, in the order `stale` takes them."""
    return tuple(fetch(page) for page in SOURCES)


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(dict(zip(SOURCES, pages, strict=True)).__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the AWS Backup developer guide", "iam-authorized-actions-sync",
                                lambda built: f"{len(built['vault']['actions'])} permissions of a vault and "
                                              f"{len(built['airGapped']['actions'])} of an air-gapped one")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
