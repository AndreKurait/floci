#!/usr/bin/env python3
"""Vendor which member of an AWS RAM request each of RAM's request condition keys holds the value of into
tools/aws/sources/ram-request-condition-keys.json, a source of the request condition key table.

AWS's Service Reference gives CreateResourceShare the keys `ram:RequestedPrincipals`, `ram:RequestedResourceArns` and
`ram:RequestedPermissionArns`, and the resource share it makes `ram:RequestedAllowsExternalPrincipals`, without saying
where a request carries them, and no member of the request is named as the key is. The RAM user guide's list of
condition keys says what each tests, and for most on which actions:

    ram:RequestedAllowsExternalPrincipals – Tests whether the service request includes the allowExternalPrincipals
    parameter and whether its argument matches the value you specify in the policy.
    ram:RequestedPrincipals – Tests all of the principals specified in the request. This key is multivalued and is
    available on the CreateResourceShare, AssociateResourceShare, and DisassociateResourceShare actions.

    https://docs.aws.amazon.com/ram/latest/userguide/security-iam-policies.html

and the RAM API reference's page on each operation gives the parameters its request takes:

    https://docs.aws.amazon.com/ram/latest/APIReference/API_CreateResourceShare.html

This script copies, for each `ram:Requested...` key, its sentences and the parameter they name, or the one named as
the key is without `Requested` (`principals`), with the operations whose page gives that parameter, of those the
sentences name where they name any. A key without such a parameter, as the resource types of what a request shares, is
not copied. Nothing in the output is written by hand; regen_request_condition_keys.py reads it to read each key from
that parameter.

Run from anywhere in the repo:
    python3 tools/aws/fetch_ram_request_conditions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_ram_request_conditions.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import http_fetch
import vendored_sources
from fetch_eks_conditions import fetch_url
from fetch_kms_conditions import prose

GUIDE = "https://docs.aws.amazon.com/ram/latest/userguide/security-iam-policies.html"
API_PAGE = "https://docs.aws.amazon.com/ram/latest/APIReference/API_{}.html"
# The operations that make a resource share, change it, or change what it shares and with whom.
OPERATIONS = ("AssociateResourceShare", "CreateResourceShare", "DisassociateResourceShare", "UpdateResourceShare")
PAGES = (GUIDE, *(API_PAGE.format(operation) for operation in OPERATIONS))
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/ram-request-condition-keys.json"
# What --verify compares, the file's date aside.
FIELDS = ("keys",)

# Each key of the guide's list, with the paragraph saying what it tests.
KEY_RE = re.compile(r'<li class="listitem">\s*<p><code class="code">ram:(?P<key>Requested[A-Za-z]+)</code>'
                    r"(?P<said>.*?)</p>", re.S)
PARAMETER_NAMED_RE = re.compile(r"\bincludes the (?P<name>[a-z][A-Za-z]*) parameter\b")
PARAMETER_RE = re.compile(r'<dt id="ram-(?P<operation>[A-Za-z]+)-request-(?P<name>[A-Za-z]+)">')


def build(fetch) -> dict:
    taken: dict[str, set[str]] = {}
    for operation in OPERATIONS:
        page = API_PAGE.format(operation)
        names = {found.group("name") for found in PARAMETER_RE.finditer(fetch(page))
                 if found.group("operation") == operation}
        if not names:
            raise ValueError(f"{page} gives no request parameters: its layout changed")
        for name in names:
            taken.setdefault(name, set()).add(operation)
    keys = []
    for found in KEY_RE.finditer(fetch(GUIDE)):
        said = prose(found.group("said")).lstrip("– ")
        named = PARAMETER_NAMED_RE.search(said)
        local = found.group("key").removeprefix("Requested")
        member = named.group("name") if named else local[0].lower() + local[1:]
        operations = taken.get(member, set())
        listed = {operation for operation in OPERATIONS if re.search(rf"\b{operation}\b", said)}
        if named and not operations or listed and operations and not operations & listed:
            raise ValueError(f"{GUIDE} gives ram:{found.group('key')} the parameter {member}, which no operation it "
                             f"names takes: its layout changed")
        if operations:
            keys.append({"key": f"ram:{found.group('key')}", "member": member,
                         "operations": sorted(operations & listed if listed else operations), "said": said})
    if not keys:
        raise ValueError(f"{GUIDE} gives no key of a request's parameter: its layout changed")
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each ram:Requested key of the RAM user guide's list of condition keys, with what the guide says "
                    "it tests, copied as it stands, the request parameter it names or that is named as the key is, "
                    "and the operations whose page of the API reference gives that parameter, of those the guide "
                    "names for the key where it names any.",
        },
        "keys": sorted(keys, key=lambda entry: entry["key"]),
    }


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the pages, in the order of `PAGES`, now give something other than the vendored file, its date aside:
    what regen_request_condition_keys.py --verify asks of every condition source."""
    return vendored_sources.stale(vendored, build(dict(zip(PAGES, pages, strict=True)).__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, PAGES, FIELDS, fetch, build,
                                "the RAM user guide and API reference", "request-condition-keys-sync",
                                lambda built: f"{len(built['keys'])} keys")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
