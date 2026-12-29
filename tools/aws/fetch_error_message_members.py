#!/usr/bin/env python3
"""Vendor the member each service of the AWS JSON protocols writes an error's message in, `message` or `Message`, as
AWS's evaluation suite records it, into tools/aws/sources/error-message-members.json, a source of the error message
member table (regen_error_message_members.py).

A service's model gives the member of each error it declares, but not of one it answers with all the same, such as the
`ValidationException` and `SerializationException` most services declare nowhere, and for some services it gives an
error no message at all. AWS's evaluation suite holds the requests its authors sent to AWS and the answers they got:

    {"input": {"headers": {"x-amz-target": "secretsmanager.GetSecretValue", ...}, ...},
     "output": {"status": 400, "body": {"__type": "ResourceNotFoundException", "Message": "Secrets Manager can't ..."}}}

    https://github.com/aws/aws-emulator-evaluation-suite/tree/main/wire (CC0-1.0)

This script reads every recorded answer to a request naming its operation in X-Amz-Target and gives each service, by the
target's prefix, the member each of its errors has its message in. A `ValidationException` that lists what the request's
members failed ("1 validation error detected: Value ... at ... failed to satisfy constraint: ...") comes from the
framework, before the service runs, and is kept apart from the service's own: some services write the two in different
members. Where the records of one error disagree the member most of them have counts. Nothing in the output is written
by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_error_message_members.py           # rewrite the vendored file from the suite
    python3 tools/aws/fetch_error_message_members.py --verify  # online: the suite still records each member of the file

The suite gains records every day, so --verify reports a member it no longer records, not one it has added.
"""
from __future__ import annotations

import io
import json
import re
import sys
import tarfile
from collections import Counter, defaultdict
from datetime import datetime, timezone
from pathlib import Path
from typing import Callable, Iterable, Iterator

import vendored_sources
from fetch_access_denied_forms import ARCHIVE, fetch_archive
from fetch_eks_conditions import fetch_url

SUITE = "https://github.com/aws/aws-emulator-evaluation-suite/tree/main/wire"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/error-message-members.json"
FIELDS = ("services",)
MEMBERS = ("message", "Message")
VALIDATION = "ValidationException"
# What the framework's list of the members that fail their constraints starts with.
CONSTRAINTS_RE = re.compile(r"\d+ validation errors? detected")
RECORDS_RE = re.compile(r"[^/]+/wire/[^/]+/[^/]+\.json")

Recorded = dict[str, dict[str, dict[str, Counter]]]


def lower(headers: dict | None) -> dict[str, str]:
    return {name.lower(): str(value) for name, value in (headers or {}).items()}


def answered(steps: Iterable[dict]) -> Iterator[tuple[str, str, str, str]]:
    """The target's prefix, the kind of the refusal (`errors` or `constraints`), the error and the member its message is
    in, of each refusal the `steps` record of a JSON request naming its operation in X-Amz-Target."""
    for step in steps:
        headers, body = lower(step["input"].get("headers")), step["output"].get("body")
        prefix, dot, _ = headers.get("x-amz-target", "").rpartition(".")
        if not dot or "x-amz-json" not in headers.get("content-type", "x-amz-json"):
            continue
        if step["output"].get("status", 0) < 400 or not isinstance(body, dict):
            continue
        if not isinstance(body.get("__type"), str):
            continue
        members = [member for member in MEMBERS if body.get(member) is not None]
        if len(members) != 1:
            continue
        error = body["__type"].rsplit("#", 1)[-1].split(":", 1)[0]
        listed = error == VALIDATION and CONSTRAINTS_RE.match(str(body[members[0]]))
        yield prefix, "constraints" if listed else "errors", error, members[0]


def recorded(records: Iterable[list[dict]]) -> Recorded:
    """How often each member holds the message of each error, by the target's prefix and the kind of the refusal."""
    found: Recorded = defaultdict(lambda: {"errors": defaultdict(Counter), "constraints": defaultdict(Counter)})
    for steps in records:
        for prefix, kind, error, member in answered(steps):
            found[prefix][kind][error][member] += 1
    return found


def most(members: Counter) -> str:
    return max(MEMBERS, key=lambda member: members[member])


def services(found: Recorded) -> dict[str, dict]:
    """Each service's member of each error, and of the framework's list of failed constraints where one is recorded."""
    return {prefix: {**({"constraints": most(kinds["constraints"][VALIDATION])} if kinds["constraints"] else {}),
                     "errors": {error: most(members) for error, members in sorted(kinds["errors"].items())}}
            for prefix, kinds in sorted(found.items())}


def read_all(archive: bytes) -> dict:
    """The commit the archive holds and what its records say."""
    def records(tar: tarfile.TarFile) -> Iterator[list[dict]]:
        for member in tar:
            if member.isfile() and RECORDS_RE.fullmatch(member.name):
                yield json.loads(tar.extractfile(member).read())["steps"]

    with tarfile.open(fileobj=io.BytesIO(archive), mode="r|gz") as tar:
        found = recorded(records(tar))
        commit = tar.pax_headers.get("comment")
    if not commit or not re.fullmatch(r"[0-9a-f]{40}", commit):
        raise ValueError("the suite's archive names no commit")
    if not found:
        raise ValueError("the suite records no refusal of a JSON service")
    return {"commit": commit, "found": found}


def build(read: dict) -> dict:
    return {
        "_source": {
            "suite": SUITE,
            "commit": read["commit"],
            "license": "CC0-1.0",
            "fetcher": "tools/aws/fetch_error_message_members.py",
            "retrieved": datetime.now(timezone.utc).date().isoformat(),
            "note": "The member each JSON service, by the prefix of its X-Amz-Target, has the message of each error "
                    "in, as AWS's evaluation suite records its answers: under `errors` the service's own, and as "
                    "`constraints` that of a ValidationException listing the members that fail their constraints.",
        },
        "services": services(read["found"]),
    }


def untrue(vendored: dict, found: Recorded) -> list[str]:
    """What the file says and no record of the suite does: the member an error of a service has its message in."""
    problems = []
    for prefix, says in vendored["services"].items():
        kinds = found.get(prefix, {"errors": {}, "constraints": {}})
        said = [("errors", error, member) for error, member in says["errors"].items()]
        said += [("constraints", VALIDATION, says["constraints"])] if "constraints" in says else []
        problems += [f"AWS's evaluation suite records no {error} of {prefix} with its message in {member}, as "
                     f"{OUTPUT.name} says" for kind, error, member in said
                     if not kinds[kind].get(error, Counter())[member]]
    return problems


def main(argv: list[str] | None = None, fetch=fetch_url,
         fetch_archive: Callable[[str], bytes] = fetch_archive) -> int:
    if "--verify" in (sys.argv[1:] if argv is None else argv):
        try:
            problems = untrue(json.loads(OUTPUT.read_text(encoding="utf-8")), read_all(fetch_archive(ARCHIVE))["found"])
        except OSError as e:
            print(f"error: could not read AWS's evaluation suite ({e})", file=sys.stderr)
            return 2
        for problem in problems:
            print(f"error: {problem}", file=sys.stderr)
        return 1 if problems else 0
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT,
                                lambda fetch_text: {ARCHIVE: read_all(fetch_archive(ARCHIVE))}, FIELDS, fetch,
                                lambda pages: build(pages(ARCHIVE)), "AWS's evaluation suite",
                                "error-message-members-sync", lambda built: f"{len(built['services'])} services",
                                rows=True)


if __name__ == "__main__":
    raise SystemExit(main())
