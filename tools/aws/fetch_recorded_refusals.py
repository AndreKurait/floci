#!/usr/bin/env python3
"""Vendor the resource AWS is recorded to refuse an action on where the record names every resource of a type, or the
one a member of the request names, into tools/aws/sources/recorded-refusals.json, a source of the request resource
table (regen_iam_request_resources.py).

The Service Authorization Reference gives many an action no resource type and says of such an action: "you must specify
all resources ("*") in the Resource element of your IAM policy". AWS's refusals say what it checks for some of them all
the same, "User: <caller> is not authorized to perform: states:ListStateMachines on resource:
arn:aws:states:us-west-2:123456789012:stateMachine:* because no identity-based policy allows ...", and a statement on
that resource, allowing or denying, decides the call. Two public records of AWS's refusals are read, neither run:

AWS's evaluation suite, each check of which was "verified against at least two sandboxed AWS accounts, so it asserts
real AWS behavior": the messages it writes, each value formatted into one read by where it stands in the ARN (the
partition, the Region, the account), and in the resource as the member of the refused operation's request the check
passes the same value as (`list_users(PathPrefix=path)`, "...:user{path}").

    https://github.com/aws/aws-emulator-evaluation-suite/tree/main/behavioral (CC0-1.0)

The CloudTrail logs of flaws.cloud, a security training site, that its author published as a data set: the calls its
visitors made in its account from 2017 to 2020, with the message AWS refused each with.

    https://summitroute.com/blog/2020/10/09/public_dataset_of_cloudtrail_logs_from_flaws_cloud/

A log's record gives no request, so a resource is read from it only where it names no single one: it ends in `*`, in the
`:` or `/` a name would follow, or in the `null` AWS writes for one, or is nothing after the account
(`arn:aws:sqs:us-east-1:123456789012:`, of ListQueues). The newest record of an action counts, and only
where every record since the first naming its resource names the same: AWS names a resource where it once named `*`, and
a resource that comes and goes is one the request decides. The suite's word, the newer one, replaces the logs'. Nothing
in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_recorded_refusals.py           # rewrite the vendored file from the two
    python3 tools/aws/fetch_recorded_refusals.py --verify  # online: the suite still names each resource of the file

The suite gains checks every day and the logs are closed, so --verify reads the suite alone and reports a resource it no
longer names, not one it has added.
"""
from __future__ import annotations

import ast
import gzip
import io
import json
import re
import sys
import tarfile
from concurrent.futures import ProcessPoolExecutor
from datetime import datetime, timezone
from pathlib import Path
from typing import Callable, Iterable, Iterator

import vendored_sources
from fetch_access_denied_forms import ARCHIVE, FETCH_WORKERS, MARKER, SUITE, Check, checks, \
    fetch_archive, says, text, VALUE
from fetch_eks_conditions import fetch_url

LOGS = "https://summitroute.com/downloads/flaws_cloudtrail_logs.tar"
LOGS_PAGE = "https://summitroute.com/blog/2020/10/09/public_dataset_of_cloudtrail_logs_from_flaws_cloud/"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/recorded-refusals.json"
FIELDS = ("refusals",)

# A refusal naming the action and the ARN it was refused on, as nearly every API words it.
REFUSED_RE = re.compile(MARKER + r": (?P<namespace>[A-Za-z0-9-]+):(?P<action>[A-Za-z][A-Za-z0-9]*)"
                        r" on resource: (?P<arn>arn:[^\s\"']+)")
# A resource part naming every resource of a type: a wildcard, or the separator a name would follow, after words of the
# format alone, or the `null` AWS writes for a name a request does not give.
EVERY_RE = re.compile(r"(?:(?:[A-Za-z][A-Za-z-]*)?[*:/])+(?:null)?")
# The calls a check passes a value to as an argument, `<method>.<argument>` each, in place of the value.
PASSED = "\x01"
# A resource part some members of the request give, each a whole part of it, or, as a path does, all of one after its
# word (`user${PathPrefix}`).
NAMED_RE = re.compile(r"(?:(?:[A-Za-z][A-Za-z-]*)?(?:\$\{[A-Za-z][A-Za-z0-9]*}|\*)?[:/]+)*"
                      r"(?:[A-Za-z][A-Za-z-]*)?(?:\$\{[A-Za-z][A-Za-z0-9]*}|\*)?")


class Refusals(Check):
    """A check whose messages keep, in place of a name's value, the calls it passes the same name to."""

    def strings(self, node: ast.AST) -> dict[str, str]:
        found = super().strings(node)
        for name in ast.walk(node):
            if (isinstance(name, ast.Name) and isinstance(name.ctx, ast.Load)
                    and (name.id not in found or VALUE in found[name.id])):
                passed = {f"{call.func.attr}.{keyword.arg}" for call in ast.walk(self.tree)
                          if isinstance(call, ast.Call) and isinstance(call.func, ast.Attribute)
                          for keyword in call.keywords
                          if isinstance(keyword.value, ast.Name) and keyword.value.id == name.id and keyword.arg}
                if passed:
                    found[name.id] = PASSED + ",".join(sorted(passed)) + PASSED
        return found

    def refusals(self) -> set[str]:
        """The messages the check writes, its docstrings aside, that name what a caller is not authorized to perform:
        each string whole, as Python joins it."""
        written = set()
        for node in ast.walk(self.tree):
            if (id(node) in self.docstrings or not isinstance(node, (ast.Constant, ast.JoinedStr, ast.BinOp))
                    or isinstance(self.parents.get(id(node)), (ast.BinOp, ast.JoinedStr))):
                continue
            if MARKER not in (text(node) or ""):
                continue
            message = text(node, self.strings(node))
            if message.startswith("User"):
                written.add(message)
        return written


def method(action: str) -> str:
    """The boto3 method of the operation of an action's name (`ListUsers`, `list_users`), its capitals run together
    read as one word (`ListMFADevices`, `list_mfa_devices`), as botocore names it."""
    words = re.sub(r"(.)([A-Z][a-z]+)", r"\1_\2", action)
    return re.sub(r"([a-z0-9])([A-Z])", r"\1_\2", words).lower()


def resource(action: str, arn: str) -> str | None:
    """`arn` as the resource any request of the action is refused on: its partition, Region and account as variables
    where it names them, and in its resource each value the check passes the operation's own call as the variable of
    that member. None where the resource holds another value."""
    parts = arn.split(":", 5)
    if len(parts) != 6:
        return None

    def member(found: re.Match) -> str:
        passed = {name.split(".", 1)[1] for name in found[1].split(",") if name.split(".", 1)[0] == method(action)}
        return f"${{{passed.pop()}}}" if len(passed) == 1 else VALUE

    named = re.sub(PASSED + "([^\x01]*)" + PASSED, member, parts[5])
    if named and not (EVERY_RE.fullmatch(named) or "${" in named and NAMED_RE.fullmatch(named)):
        return None
    return ":".join(("arn", "${Partition}", parts[2], "${Region}" if parts[3] else "", "${Account}" if parts[4] else "",
                     named))


def suite_refusals(sources: dict[str, str]) -> dict[str, dict[str, str]]:
    """Each action's resources by the suite's checks, each with the first check, by path, naming it."""
    found: dict[str, dict[str, str]] = {}
    for path, source in sorted(sources.items()):
        for message in sorted(Refusals(source).refusals()):
            refused = REFUSED_RE.search(message)
            if refused is None:
                continue
            on = resource(refused["action"], refused["arn"])
            if on is not None:
                found.setdefault(f"{refused['namespace'].lower()}:{refused['action']}", {}).setdefault(on, path)
    return found


def records(archive: bytes) -> Iterator[tuple[str, str, str]]:
    """The time, the action and the resource, None for one that names no ARN, of each refusal the logs record."""
    with tarfile.open(fileobj=io.BytesIO(archive), mode="r:*") as tar:
        for member in tar:
            name = member.name.rsplit("/", 1)[-1]
            if not member.isfile() or not name.endswith(".json.gz") or name.startswith("."):
                continue
            for record in json.loads(gzip.decompress(tar.extractfile(member).read()))["Records"]:
                message = record.get("errorMessage") or ""
                refused = re.search(MARKER + r": ([A-Za-z0-9-]+):([A-Za-z][A-Za-z0-9]*)(?: on resource: (\S+))?",
                                    message)
                if refused is not None:
                    yield record["eventTime"], f"{refused[1].lower()}:{refused[2]}", refused[3] or ""


def log_refusals(archive: bytes) -> dict[str, tuple[str, str]]:
    """Each action's resource by the logs and the day of the newest record naming it, where every record since the
    first naming it does."""
    recorded: dict[str, list[tuple[str, str]]] = {}
    for time, action, arn in records(archive):
        on = resource(action.split(":", 1)[1], arn) if arn.startswith("arn:") else None
        recorded.setdefault(action, []).append((time, on or ""))
    found = {}
    for action, seen in recorded.items():
        time, on = max(seen)
        first = min(when for when, named in seen if named == on)
        if on and all(named == on for when, named in seen if when >= first):
            found[action] = (on, time[:10])
    return found


def read_all(fetch_archive: Callable[[str], bytes],
             saying: Callable[[list[str]], Iterable[bool]] | None = None) -> dict:
    commit, sources = checks(fetch_archive(ARCHIVE), saying)
    return {"commit": commit, "suite": suite_refusals(sources), "logs": log_refusals(fetch_archive(LOGS))}


def build(read: dict) -> dict:
    refusals: dict[str, list[dict]] = {
        action: [{"resource": on, "check": path} for on, path in sorted(resources.items())]
        for action, resources in read["suite"].items()}
    for action, (on, day) in read["logs"].items():
        refusals.setdefault(action, [{"resource": on, "newest": day}])
    if not refusals:
        raise ValueError("neither the suite nor the logs record a refusal naming a resource")
    return {
        "_source": {
            "suite": SUITE,
            "commit": read["commit"],
            "license": "CC0-1.0",
            "logs": LOGS,
            "logsPage": LOGS_PAGE,
            "fetcher": "tools/aws/fetch_recorded_refusals.py",
            "retrieved": datetime.now(timezone.utc).date().isoformat(),
            "note": "The resource AWS is recorded to refuse each action on, where the record names every resource of a "
                    "type or, `${Member}`, the one a member of the request names: by a check of AWS's evaluation suite "
                    "(`check`), or where no check gives one, by the CloudTrail logs of flaws.cloud, the day of the "
                    "newest record beside it (`newest`).",
        },
        "refusals": dict(sorted(refusals.items())),
    }


def untrue(vendored: dict, suite: dict[str, dict[str, str]]) -> list[str]:
    """What the file says and the suite does not: a resource of a check it no longer names, or one of the logs for an
    action it names another for."""
    problems = []
    for action, refusals in vendored["refusals"].items():
        for refusal in refusals:
            named = suite.get(action, {})
            if refusal["resource"] not in named and ("check" in refusal or named):
                problems.append(f"AWS's evaluation suite has {action} refused on {sorted(named) or 'nothing it names'}, "
                                f"not {refusal['resource']} as {OUTPUT.name} says")
    return problems


def verify(fetch_archive: Callable[[str], bytes] = fetch_archive) -> list[str]:
    """What the vendored file says and the suite, read now, does not (`untrue`)."""
    with ProcessPoolExecutor(max_workers=FETCH_WORKERS) as pool:
        _, sources = checks(fetch_archive(ARCHIVE), lambda batch: pool.map(says, batch, chunksize=32))
    return untrue(json.loads(OUTPUT.read_text(encoding="utf-8")), suite_refusals(sources))


def main(argv: list[str] | None = None, fetch=fetch_url, fetch_archive=fetch_archive) -> int:
    if "--verify" in (sys.argv[1:] if argv is None else argv):
        try:
            problems = verify(fetch_archive)
        except OSError as e:
            print(f"error: could not read AWS's evaluation suite ({e})", file=sys.stderr)
            return 2
        for problem in problems:
            print(f"error: {problem}", file=sys.stderr)
        return 1 if problems else 0
    with ProcessPoolExecutor(max_workers=FETCH_WORKERS) as pool:
        def saying(batch: list[str]) -> Iterable[bool]:
            return pool.map(says, batch, chunksize=32)

        return vendored_sources.run(argv, __doc__, __file__, OUTPUT,
                                    lambda fetch_text: {ARCHIVE: read_all(fetch_archive, saying)}, FIELDS,
                                    fetch, lambda pages: build(pages(ARCHIVE)),
                                    "AWS's evaluation suite and the logs of flaws.cloud",
                                    "iam-request-resources-sync",
                                    lambda built: f"{len(built['refusals'])} actions", rows=True)


if __name__ == "__main__":
    raise SystemExit(main())
