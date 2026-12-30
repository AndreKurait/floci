#!/usr/bin/env python3
"""Vendor the members the SSM Agent's heartbeat requires into tools/aws/sources/ssm-agent-heartbeat.json, a source of
the request resource table.

botocore does not model UpdateInstanceInformation, which only the agent sends: "SSM Agent calls the Systems Manager
service in the cloud every 5 minutes to provide heartbeat information", says
https://docs.aws.amazon.com/systems-manager/latest/userguide/systems-manager-setting-up-messageAPIs.html

The agent's own client gives the request (Apache-2.0, https://github.com/aws/amazon-ssm-agent):

    package ssm
    ...
    type UpdateInstanceInformationInput struct {
        ...
        // InstanceId is a required field
        InstanceId *string

This script copies the service, the operation and the members the file says are required, in order.

Run from anywhere in the repo:
    python3 tools/aws/fetch_ssm_agent_heartbeat.py           # rewrite the vendored file from the agent's source
    python3 tools/aws/fetch_ssm_agent_heartbeat.py --verify  # online: the file still says what the source does
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url

PAGE = ("https://raw.githubusercontent.com/aws/amazon-ssm-agent/mainline/extra/aws-sdk-go-v2/service/ssm/"
        "api_op_UpdateInstanceInformation.go")
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/ssm-agent-heartbeat.json"
FIELDS = ("service", "operation", "required")

PACKAGE_RE = re.compile(r"^package (?P<service>[a-z0-9]+)$", re.M)
INPUT_RE = re.compile(r"^type (?P<operation>[A-Za-z]+)Input struct \{\n(?P<fields>.*?)^\}", re.M | re.S)
REQUIRED_RE = re.compile(r"^\s*// (?P<name>[A-Za-z]+) is a required field\n\s*(?P=name) \*", re.M)


def build(fetch) -> dict:
    source = fetch(PAGE)
    package, found = PACKAGE_RE.search(source), INPUT_RE.findall(source)
    if package is None or len(found) != 1:
        raise ValueError(f"{PAGE} does not declare one request structure of a package: its layout changed")
    operation, fields = found[0]
    required = REQUIRED_RE.findall(fields)
    if not required:
        raise ValueError(f"{PAGE} marks no member of {operation} as required: its layout changed")
    return {
        "_source": {
            "page": PAGE,
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The SSM Agent's heartbeat, the service it is sent to and the members of its request the agent's "
                    "client says are required, copied as the file gives them.",
        },
        "service": package.group("service"),
        "operation": operation,
        "required": required,
    }


def fetch_all(fetch=fetch_url) -> tuple[str]:
    return (fetch(PAGE),)


def stale(vendored: dict, page: str) -> bool:
    """Whether the agent's source now gives something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(lambda url: page), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, (PAGE,), FIELDS, fetch, build,
                                "the SSM Agent's source", "iam-request-resources-sync",
                                lambda built: f"{built['operation']} requires {', '.join(built['required'])}")


if __name__ == "__main__":
    sys.exit(main())
