#!/usr/bin/env python3
"""Vendor what the Lambda guide says lambda:VpcIds is read from into tools/aws/sources/lambda-vpc-condition-keys.json,
a source of the request condition key table.

The Service Reference gives CreateFunction and UpdateFunctionConfiguration the key `lambda:VpcIds`, without saying where
a request carries it, and botocore does not say either. The guide's section "Using IAM condition keys for VPC settings"
does: its list of keys gives `lambda:VpcIds` the row "Allow or deny one or more VPCs", names the two operations that
support the keys, and says the VPC ID is not an input parameter of either request, that Lambda retrieves it from the
subnet and security group parameters, and that a request may leave the VPC configuration out for a function that
already has one:

    https://docs.aws.amazon.com/lambda/latest/dg/configuration-vpc.html#vpc-conditions

This script copies those sentences, as they stand, and checks each against the page's layout. Nothing in the output is
written by hand; regen_request_condition_keys.py reads it to give the table the VPC of the request's subnets, and the
stored VPC of a function whose update names no VPC configuration. The subnets are `VpcConfig.SubnetIds`, the member the
guide's "subnet parameters" are, the one botocore gives the same subnets under.

Run from anywhere in the repo:
    python3 tools/aws/fetch_lambda_vpc_conditions.py           # rewrite the vendored file from the page
    python3 tools/aws/fetch_lambda_vpc_conditions.py --verify  # online: the file still says what the page does
"""
from __future__ import annotations

import argparse
import html
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import http_fetch

PAGE = "https://docs.aws.amazon.com/lambda/latest/dg/configuration-vpc.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/lambda-vpc-condition-keys.json"
KEY = "lambda:VpcIds"
# The members the guide's "subnet and security group parameters" are: the subnets of the request's VpcConfig.
SUBNETS = "VpcConfig.SubnetIds"
# A request that names no VPC configuration: for a function that already has one, the stored VPC is the key's value
# (the tip's operation alone; a create has no stored function).
STORED_WHEN_ABSENT = "VpcConfig"
ROW_RE = re.compile(r"lambda:VpcIds \u2013 (?P<row>Allow or deny one or more VPCs\.)")
OPERATIONS_RE = re.compile(r"The Lambda API operations (?P<operations>CreateFunction and UpdateFunctionConfiguration) "
                           r"support these condition keys\.")
DERIVED_RE = re.compile(r"(?P<sentence>Lambda retrieves the VPC ID value based on the subnet and security group "
                        r"parameters\.)")
TIP_RE = re.compile(r"Tip (?P<sentence>If your function already includes a VPC configuration from a previous API "
                    r"request, you can send an (?P<operation>[A-Za-z]+) request without the VPC configuration\.)")
OPERATION_SEPARATOR_RE = re.compile(r" and ")


def text(fragment: str) -> str:
    """A page as text, its tags and spaces collapsed."""
    return re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", fragment))).strip()


def build(fetch) -> dict:
    page = text(fetch(PAGE))
    row = ROW_RE.search(page)
    operations = OPERATIONS_RE.search(page)
    derived = DERIVED_RE.search(page)
    tip = TIP_RE.search(page)
    if not all((row, operations, derived, tip)):
        raise ValueError(f"{PAGE} gives {KEY} no row, operations or derivation in the form this script reads: its "
                         f"layout changed")
    names = OPERATION_SEPARATOR_RE.split(operations.group("operations"))
    return {
        "_source": {
            "page": f"{PAGE}#vpc-conditions",
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": f"{KEY}: the row of the guide's list of condition keys, the operations it names as supporting the "
                    "keys, the sentence saying the VPC ID is retrieved from the subnet and security group parameters, "
                    "and the tip on a request without a VPC configuration, each copied as it stands.",
        },
        "keys": [{
            "key": KEY,
            "row": row.group("row"),
            "operations": names,
            "vpcOf": {"subnets": SUBNETS, "absent": STORED_WHEN_ABSENT, "stored": [tip.group("operation")]},
            "sentences": {"derived": derived.group("sentence"), "tip": tip.group("sentence")},
        }],
    }


def shown(path: Path) -> str:
    """The path as the messages name it: relative to the repo where it is in the repo."""
    return str(path.relative_to(REPO_ROOT)) if path.is_relative_to(REPO_ROOT) else str(path)


def stale(vendored: dict, fetch) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    return vendored.get("keys") != build(fetch)["keys"]


def main(argv: list[str] | None = None, fetch=lambda url: http_fetch.get(url, headers={"User-Agent": "floci-tools"},
                                                                          timeout=60).decode("utf-8")) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the page")
    args = parser.parse_args(argv)
    if args.verify:
        vendored = json.loads(OUTPUT.read_text(encoding="utf-8"))
        if stale(vendored, fetch):
            print(f"error: {shown(OUTPUT)} no longer says what the Lambda guide does: run "
                  f"tools/aws/fetch_lambda_vpc_conditions.py and then make request-condition-keys-sync",
                  file=sys.stderr)
            return 1
        print(f"{shown(OUTPUT)} matches the Lambda guide")
        return 0
    built = build(fetch)
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {shown(OUTPUT)} ({len(built['keys'])} key)")
    return 0


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
