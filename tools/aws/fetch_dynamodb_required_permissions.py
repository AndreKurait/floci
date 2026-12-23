#!/usr/bin/env python3
"""Vendor the IAM actions the Amazon DynamoDB documentation says an operation needs beside its own into
tools/aws/sources/dynamodb-required-permissions.json, a source of the IAM tables.

The API reference's notes name those a request member needs (`required`). The developer guide's page on bulk put items
gives those its operations need, each with what it is granted on, and names the operation a caller starts one with
(`bulk`): `dynamodb:StartBulkOperation` on `bulk-operation/*` and `dynamodb:BulkPutItems` on "The target table"."""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import http_fetch
import vendored_sources
from fetch_dynamodb_permissions import fetch_url, text

API_PAGE = "https://docs.aws.amazon.com/amazondynamodb/latest/APIReference/API_{operation}.html"
OPERATIONS = ("CreateTable",)
BULK_PAGE = "https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/BulkPutItems.Considerations.html"
SOURCES = (*(API_PAGE.format(operation=operation) for operation in OPERATIONS), BULK_PAGE)
REPO_ROOT = Path(__file__).resolve().parents[2]
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
OUTPUT = REPO_ROOT / "tools/aws/sources/dynamodb-required-permissions.json"
FIELDS = ("required", "bulk")
NOTE_RE = re.compile(r"You need to specify the (?P<own>[A-Za-z]+) and (?P<action>[A-Za-z]+) IAM actions for "
                     r"authorizing a user to [^.]+\.")
MENTION_RE = re.compile(r"\bIAM\b|\bpermissions?\b|\bdynamodb:[A-Z]")
# The bulk page's section on permissions, up to its example policy, the sentence before its table and the one naming
# the operation a caller starts a bulk put items operation with.
BULK_SECTION_RE = re.compile(r'<h2 id="BulkPutItems\.Considerations\.IAM">(?P<body>.*?)<h[23] id="', re.S)
BULK_LEAD = "Bulk put items requires the following IAM actions."
BULK_CALLER_RE = re.compile(r"\bthe IAM principal that calls (?P<operation>[A-Z][A-Za-z]+) needs\b")


def members(operation: str, page: str) -> list[tuple[str, str]]:
    """Each request member of the operation and the HTML of its description."""
    found = [(match.group("member"), match.group("body")) for match in re.finditer(
        rf'<dt id="DDB-{operation}-request-(?P<member>[A-Za-z][A-Za-z0-9]*)">.*?</dt>\s*<dd>(?P<body>.*?)</dd>',
        page, re.S)]
    if not found:
        raise ValueError(f"{operation} lists no request members: its layout changed")
    return found


def read_required(operation: str, page: str) -> dict:
    """The IAM actions the notes on the operation's request members name, with the member each is for."""
    permissions = []
    for member, body in members(operation, page):
        for paragraph in re.findall(r"<p>(.*?)</p>", body, re.S):
            for sentence in re.split(r"(?<=\.)\s+(?=[A-Z])", text(paragraph)):
                note = NOTE_RE.fullmatch(sentence)
                if note:
                    if note.group("own") != operation:
                        raise ValueError(f"{operation}'s {member} says '{sentence}', naming another operation as "
                                         f"its own")
                    permissions.append({"action": f"dynamodb:{note.group('action')}", "member": member})
                elif MENTION_RE.search(sentence):
                    raise ValueError(f"{operation}'s {member} says '{sentence}', in a wording this script does not "
                                     f"read: its wording changed")
    if not permissions:
        raise ValueError(f"{operation} names no IAM actions for a request member: its layout changed")
    return {"operation": operation, "permissions": permissions}


def read_bulk(page: str) -> dict:
    """The operation the bulk page says a caller starts a bulk put items operation with, and each action the page's
    table gives, with what it is granted on (`scope`) and what the page says of it."""
    section = BULK_SECTION_RE.search(page)
    body = section.group("body") if section else ""
    callers = {match.group("operation") for match in BULK_CALLER_RE.finditer(text(body))}
    rows = [[text(cell) for cell in re.findall(r"<td[^>]*>(.*?)</td>", row, re.S)]
            for row in re.findall(r"<tr>(.*?)</tr>", body, re.S)]
    rows = [row for row in rows if row]
    if BULK_LEAD not in text(body) or len(callers) != 1 or not rows \
            or not all(len(row) == 3 and re.fullmatch(r"dynamodb:[A-Z][A-Za-z]+", row[0]) for row in rows):
        raise ValueError(f"{BULK_PAGE} gives no table of actions after '{BULK_LEAD}' and the one operation that "
                         f"needs them: its layout changed")
    return {"page": BULK_PAGE, "operation": callers.pop(),
            "actions": [{"action": action, "scope": scope, "text": said} for action, scope, said in rows]}


def build(fetch) -> dict:
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The notes of each operation's request members naming the IAM actions the member needs, parsed "
                    "into the action and the member, and the developer guide's table of the IAM actions bulk put "
                    "items requires, row by row, with the operation a caller starts one with.",
        },
        "required": [read_required(operation, fetch(API_PAGE.format(operation=operation)))
                     for operation in OPERATIONS],
        "bulk": read_bulk(fetch(BULK_PAGE)),
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """Each API reference page of the operations and the bulk page, by URL."""
    return {url: fetch(url) for url in SOURCES}


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the Amazon DynamoDB documentation", "iam-authorized-actions-sync",
                                lambda built: f"{len(built['required'])} operations and "
                                              f"{len(built['bulk']['actions'])} bulk actions")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
