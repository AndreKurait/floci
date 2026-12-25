#!/usr/bin/env python3
"""Vendor which request member each AWS Security Hub condition key is read from into
tools/aws/sources/securityhub-condition-keys.json, a source of the request condition key table.

AWS's Service Reference gives BatchUpdateFindings the key `securityhub:ASFFSyntaxPath/${ASFFSyntaxPath}` and
BatchImportFindings the key `securityhub:TargetAccount`, and no member of either request is named as its key is. The
Service Authorization Reference's table of the keys Security Hub defines says what they hold:

    securityhub:ASFFSyntaxPath/${ASFFSyntaxPath}  Filters access by the specified fields and values in the request
    securityhub:TargetAccount                     Filters access by the AwsAccountId field that is specified in the
                                                  request

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_securityhub.html

and the user guide's page on BatchUpdateFindings lists the fields a request may update, says that a policy names a
specific field "rather than a parent-level field", and gives the key of one as its path
(`securityhub:ASFFSyntaxPath/Workflow.Status`):

    https://docs.aws.amazon.com/securityhub/latest/userguide/finding-update-batchupdatefindings.html

This script copies those rows and that sentence as they stand, and gives a key for each specific field: the field
itself where the API reference's page on BatchUpdateFindings types it as a value, a list of values or a map of them,
and each member of the object, or of each object of the list, that page types it as.

    https://docs.aws.amazon.com/securityhub/1.0/APIReference/API_BatchUpdateFindings.html

Nothing in the output is written by hand; regen_request_condition_keys.py reads it to read each key from its member.

Run from anywhere in the repo:
    python3 tools/aws/fetch_securityhub_conditions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_securityhub_conditions.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import http_fetch
import vendored_sources
from fetch_eks_conditions import fetch_url, key_rows, text

PAGE = "https://docs.aws.amazon.com/service-authorization/latest/reference/list_securityhub.html"
GUIDE = "https://docs.aws.amazon.com/securityhub/latest/userguide/finding-update-batchupdatefindings.html"
API = "https://docs.aws.amazon.com/securityhub/1.0/APIReference/API_{}.html"
UPDATE, IMPORT = "BatchUpdateFindings", "BatchImportFindings"
# The objects BatchUpdateFindings' page types a field as, each on a page of its own.
OBJECTS = ("NoteUpdate", "RelatedFinding", "SeverityUpdate", "WorkflowUpdate")
PAGES = (PAGE, GUIDE, *(API.format(name) for name in (UPDATE, IMPORT, *OBJECTS)))
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/securityhub-condition-keys.json"
# What --verify compares, the file's date aside.
FIELDS = ("specific", "keys")

KEY_RE = re.compile(r"^securityhub:")
SYNTAX_PATH = "securityhub:ASFFSyntaxPath/"
ACCOUNT_ROW_RE = re.compile(r"^Filters access by the (?P<member>[A-Za-z]+) field that is specified in the request$")
# The guide's list of the fields BatchUpdateFindings updates, and what it says of naming one.
FIELD_LIST_RE = re.compile(r"to update the following\s+fields\s+and\s+objects:</p>(?P<list>.*?)</ul>", re.S)
SPECIFIC_RE = re.compile(r"include one or more specific ASFF fields in your IAM policy rather than a parent-level field\."
                         r" For example, to restrict access to the (?P<field>[\w.]+) field, you must include "
                         r"securityhub:ASFFSyntaxPath/(?P<path>[\w.]+) in your policy instead of the (?P<parent>\w+) "
                         r"parent-level field\.")
MEMBER_RE = re.compile(r'<dt id="securityhub-(?:Type-)?(?P<of>\w+)-(?:request-)?(?P<name>\w+)">.*?</dt>\s*'
                       r'<dd>(?P<said>.*?)</dd>', re.S)
TYPE_RE = re.compile(r"\bType: (?P<list>Array of )?(?:(?P<object>\w+) objects?\b|(?P<value>[A-Za-z]+(?: to [a-z]+ map)?))")


def members(page: str, of: str) -> dict[str, re.Match]:
    """Each member the API reference's page gives the request or the object `of`, with the type it says it has."""
    found = {}
    for member in MEMBER_RE.finditer(page):
        if member.group("of") == of:
            typed = [each for paragraph in re.findall(r"<p>(.*?)</p>", member.group("said"), re.S)
                     for each in [TYPE_RE.match(text(paragraph))] if each is not None]
            if len(typed) != 1:
                raise ValueError(f"{API.format(of)} gives {member.group('name')} {len(typed)} types: its layout changed")
            found[member.group("name")] = typed[0]
    if not found:
        raise ValueError(f"{API.format(of)} gives no members: its layout changed")
    return found


def fields(name: str, typed: re.Match, fetch) -> list[tuple[str, str]]:
    """The specific fields of the field `name`, each with the path of the request's member carrying it."""
    if typed.group("object") is None:
        return [(name, f"{name}.*" if typed.group("value").endswith(" map") else name)]
    if typed.group("object") not in OBJECTS:
        raise ValueError(f"{API.format(UPDATE)} types {name} as {typed.group('object')}, whose page is not read")
    step = "*." if typed.group("list") else ""
    held = members(fetch(API.format(typed.group("object"))), typed.group("object"))
    if any(each.group("object") or each.group("list") for each in held.values()):
        raise ValueError(f"{typed.group('object')} has a member that is no value: its layout changed")
    return [(f"{name}.{member}", f"{name}.{step}{member}") for member in held]


def build(fetch) -> dict:
    rows = dict(key_rows(fetch(PAGE), KEY_RE, PAGE))
    path_key = next((key for key in rows if key.startswith(SYNTAX_PATH)), None)
    account = ACCOUNT_ROW_RE.match(rows.get("securityhub:TargetAccount", ""))
    guide = fetch(GUIDE)
    specific = SPECIFIC_RE.search(text(guide))
    listed = FIELD_LIST_RE.search(guide)
    if path_key is None or account is None or specific is None or listed is None \
            or specific.group("field") != specific.group("path") \
            or not specific.group("field").startswith(specific.group("parent") + "."):
        raise ValueError(f"{PAGE} or {GUIDE} no longer says what a Security Hub key holds: its layout changed")
    updated = members(fetch(API.format(UPDATE)), UPDATE)
    named = [text(item) for item in re.findall(r"<li[^>]*>(.*?)</li>", listed.group("list"), re.S)]
    if sorted([*named, "FindingIdentifiers"]) != sorted(updated):
        raise ValueError(f"{GUIDE} lists {named} as what {UPDATE} updates, its request has {sorted(updated)}")
    imported = members(fetch(API.format(IMPORT)), IMPORT)
    if list(imported) != ["Findings"] or imported["Findings"].group("list") is None:
        raise ValueError(f"{API.format(IMPORT)} no longer takes a list of findings: its layout changed")
    keys = [{"key": SYNTAX_PATH + field, "operation": UPDATE, "path": path, "row": rows[path_key]}
            for name in named for field, path in fields(name, updated[name], fetch)]
    if specific.group("path") not in {entry["key"][len(SYNTAX_PATH):] for entry in keys}:
        raise ValueError(f"{GUIDE} names {specific.group('path')}, which {UPDATE} has no member for")
    keys.append({"key": "securityhub:TargetAccount", "operation": IMPORT,
                 "path": f"Findings.*.{account.group('member')}", "row": rows["securityhub:TargetAccount"]})
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each Security Hub key the Service Authorization Reference gives by a field of the request, with "
                    "its row as it stands: securityhub:TargetAccount, and one securityhub:ASFFSyntaxPath key for each "
                    "specific field the user guide says BatchUpdateFindings updates, with the path the API reference "
                    "gives the field in the request, and what the guide says of naming a field, as it stands.",
        },
        "specific": specific.group(0),
        "keys": sorted(keys, key=lambda entry: entry["key"]),
    }


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside: what
    regen_request_condition_keys.py --verify asks of every condition source."""
    return vendored_sources.stale(vendored, build(dict(zip(PAGES, pages)).__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, PAGES, FIELDS, fetch, build,
                                "the Service Authorization Reference, the user guide and the API reference",
                                "request-condition-keys-sync", lambda built: f"{len(built['keys'])} keys")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
