#!/usr/bin/env python3
"""Vendor whose a statement or a session of the Amazon Redshift Data API is, as its two owner condition keys have it, into
tools/aws/sources/redshift-data-condition-keys.json, a source of the request condition keys table.

The Redshift management guide restricts "SQL statement information access to an IAM role session with a particular owner"
by `redshift-data:statement-owner-iam-userid: "${aws:userid}"`, and a session to its owner by
`redshift-data:session-owner-iam-userid`, so each key holds an `aws:userid`.

    https://docs.aws.amazon.com/redshift/latest/mgmt/data-api-iam.html

A request that names a statement (`Id`) or a session (`SessionId`) is on the one of that ID, and the key holds who
submitted or opened it (`namedRecord`); the Data API refuses a request that names none it has (`refused`). A request that
names none is on what is the caller's own, and the key holds who the caller is (`callerUser`): an ExecuteStatement opens
its session as the caller, and the listings return what the caller owns, "in the current IAM session" where `RoleLevel` is
false, or else all that the caller's role does, which is no one session's.

A page saying any of it in other words, listing a key on other actions, or a member botocore does not have, fails the
run. Nothing in the output is written by hand; regen_request_condition_keys.py reads it.

Run from anywhere in the repo:
    python3 tools/aws/fetch_redshift_data_conditions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_redshift_data_conditions.py --verify  # online: the file still says what they do
"""
from __future__ import annotations

import json
import re
import sys
from collections.abc import Callable, Mapping
from datetime import datetime, timezone
from pathlib import Path

import http_fetch
import vendored_sources
from fetch_eks_conditions import key_rows, text
from fetch_elasticache_conditions import listed, member_shape
from fetch_elasticloadbalancing_conditions import documented
from regen_partitions import resolve_botocore_data
from regen_query_services import latest_model_dir, load_model

REPO_ROOT = Path(__file__).resolve().parents[2]
GUIDE = "https://docs.aws.amazon.com/redshift/latest/mgmt/data-api-iam.html"
KEYS_PAGE = "https://docs.aws.amazon.com/service-authorization/latest/reference/list_amazonredshiftdataapi.html"
REFERENCE = "https://servicereference.us-east-1.amazonaws.com/v1/redshift-data/redshift-data.json"
PAGES = (GUIDE, KEYS_PAGE, REFERENCE)
OUTPUT = REPO_ROOT / "tools/aws/sources/redshift-data-condition-keys.json"
# What --verify compares, the file's date aside.
FIELDS = ("keys", "says")
STATEMENT = "redshift-data:statement-owner-iam-userid"
SESSION = "redshift-data:session-owner-iam-userid"
ROWS = {STATEMENT: "Filters access by statement owner iam userid", SESSION: "Filters access by session owner iam userid"}
SAYS = ("By default, Amazon Redshift Data API treats the IAM role used when calling ExecuteStatement and "
        "BatchExecuteStatement as the owner of the SQL statement.",
        "To restrict SQL statement information access to an IAM role session with a particular owner, add condition "
        f'{STATEMENT}: "$ {{ aws:userid}}" .',
        "Anyone who is allowed to assume the role is able to submit queries to the database session. To restrict session "
        "access to an IAM role session with a particular owner, add condition "
        f'{SESSION}: "$ {{ aws:userid}}" .')
# What each key is of, with the member of each operation's request naming one by its ID.
NAMED = {
    STATEMENT: ("statement", {operation: "Id" for operation in ("CancelStatement", "DescribeStatement",
                                                                "GetStatementResult")}),
    SESSION: ("session", {operation: "SessionId" for operation in ("BatchExecuteStatement", "ExecuteStatement",
                                                                   "ListSessions")}),
}
NAMES = {
    "CancelStatement": "The identifier of the SQL statement to cancel.",
    "DescribeStatement": "The identifier of the SQL statement to describe.",
    "GetStatementResult": "The identifier of the SQL statement whose results are to be fetched.",
    "BatchExecuteStatement": "The session identifier of the query.",
    "ExecuteStatement": "The session identifier of the query.",
    "ListSessions": "The identifier of a specific session to return metadata for.",
}
# The operations on what is the caller's own, with the member that has a listing return all that the caller's role owns.
CALLERS = {
    STATEMENT: {"ListStatements": "RoleLevel"},
    SESSION: {"BatchExecuteStatement": None, "ExecuteStatement": None, "ListSessions": "RoleLevel"},
}
LEVELS = {
    "ListStatements": "If true, all statements run by the caller's IAM role are returned. If false, only statements run by "
                      "the caller's IAM role in the current IAM session are returned. The default is true.",
    "ListSessions": "Specifies whether to return all sessions created by the caller's IAM role, including sessions from "
                    "previous IAM sessions. If false, only sessions created in the current IAM session are returned. The "
                    "default is true.",
}
# The member of a statement's or a session's record that holds the aws:userid of its owner.
OWNER = "OwnerUserId"


def fetch_url(url: str) -> str:
    return vendored_sources.fetch_url(url)


def build(fetch: Callable[[str], str], model: Mapping | None = None) -> dict:
    said = text(fetch(GUIDE))
    if missing := [sentence for sentence in SAYS if sentence not in said]:
        raise ValueError(f"{GUIDE} no longer says \"{missing[0]}\"")
    rows = dict(key_rows(fetch(KEYS_PAGE), re.compile(r"^redshift-data:\S+$"), KEYS_PAGE))
    reference = json.loads(fetch(REFERENCE))
    model = model or load_model(latest_model_dir(resolve_botocore_data(None)[0], "redshift-data"))
    keys = []
    for key, row in sorted(ROWS.items()):
        if rows.get(key) != row:
            raise ValueError(f"{KEYS_PAGE} says other words of {key}: {rows.get(key)}")
        kind, names = NAMED[key]
        if (operations := listed(key, reference)) != sorted(names | CALLERS[key]):
            raise ValueError(f"the Service Reference lists {key} on {operations}, not on {sorted(names | CALLERS[key])}")
        for operation, member in sorted(names.items()):
            _says(model, operation, member, "string", NAMES[operation], key)
        for operation, member in sorted(CALLERS[key].items()):
            if member is not None:
                _says(model, operation, member, "boolean", LEVELS[operation], key)
        keys.append({"key": key, "row": row, "callerUser": dict(sorted(CALLERS[key].items()))})
        keys.append({"key": key, "namedRecord": {"names": dict(sorted(names.items())), "type": kind, "member": OWNER,
                                                 "vpc": False, "refused": True}})
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each key with the operations whose request may name the statement or the session it is of, by the "
                    "member naming it (`namedRecord`), and those on what is the caller's own (`callerUser`), with the "
                    "member that has the request cover all that the caller's role owns unless it is false; `says`: what "
                    "the management guide says of the keys.",
        },
        "says": {GUIDE: list(SAYS)},
        "keys": keys,
    }


def _says(model: Mapping, operation: str, member: str, kind: str, words: str, key: str) -> None:
    """Refuses a model whose `operation` has no `member` of that `kind`, or says something else of it."""
    if (member_shape(model, operation, member) or {}).get("type") != kind:
        raise ValueError(f"botocore's {operation} has no {kind} {member}, which {key} is read by")
    if words not in documented(model, operation, member):
        raise ValueError(f"botocore's {operation} no longer says \"{words}\" of its {member}")


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the pages, in the order of `PAGES`, and botocore now give something other than the vendored file."""
    return vendored_sources.stale(vendored, build(dict(zip(PAGES, pages, strict=True)).__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch: Callable[[str], str] = vendored_sources.fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, PAGES, FIELDS, fetch, build,
                                "the Redshift management guide and the Service Reference", "request-condition-keys-sync",
                                lambda built: f"{len(built['keys'])} readings of {len(ROWS)} keys")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
