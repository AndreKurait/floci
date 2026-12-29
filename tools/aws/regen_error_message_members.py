#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/error-message-members.json, the errors each service of the AWS JSON protocols
writes with their message in `Message`, from tools/aws/sources/error-message-members.json and botocore.

Every other error has it in `message`. The vendored source records the member of each error AWS's evaluation suite has
an answer with (tools/aws/fetch_error_message_members.py). An error of a recorded service without such an answer has the
member its model declares, which is what the recorded ones have. Where the model declares none, SerializationException
and AccessDeniedException have it in `Message`, the member the framework writes them with in every service recorded
answering with one its model doesn't declare; this fails when a record says otherwise. A service without a record isn't
in the table. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/regen_error_message_members.py          # rewrite the table
    python3 tools/aws/regen_error_message_members.py --check  # exit 1 when the table differs from a fresh one
"""
from __future__ import annotations

import argparse
import json
import sys
from collections import defaultdict
from pathlib import Path

import json_rows
from regen_partitions import latest_version, load_model, resolve_botocore_data, service_model

REPO_ROOT = Path(__file__).resolve().parents[2]
SOURCE = REPO_ROOT / "tools/aws/sources/error-message-members.json"
OUTPUT = REPO_ROOT / "src/main/resources/aws/error-message-members.json"
MESSAGE = "Message"
MEMBERS = ("message", MESSAGE)
# The framework's own errors, which it writes with their message in `Message`.
FRAMEWORK = ("AccessDeniedException", "SerializationException")


def declared(model: dict) -> dict[str, str]:
    """The member each error of `model` that has a message declares it in, by the name an answer gives the error."""
    members = {}
    for name, shape in model["shapes"].items():
        if not shape.get("exception"):
            continue
        for member, value in shape.get("members", {}).items():
            if value.get("locationName", member) in MEMBERS:
                members[shape.get("error", {}).get("code", name)] = value.get("locationName", member)
    return members


def models(data: Path) -> dict[str, dict[str, str]]:
    """The member of each error the APIs of each X-Amz-Target prefix declare, those of one prefix together."""
    found: dict[str, dict[str, str]] = defaultdict(dict)
    for directory in sorted(path for path in data.iterdir() if path.is_dir()):
        version = latest_version(directory)
        if version is None:
            continue
        model = load_model(service_model(version))
        if "targetPrefix" in model["metadata"]:
            found[model["metadata"]["targetPrefix"]].update(declared(model))
    return found


def service(prefix: str, recorded: dict, modeled: dict[str, str]) -> dict:
    """The errors of one service with their message in `Message`, and whether a ValidationException listing failed
    constraints is one."""
    members = {**{error: MESSAGE for error in FRAMEWORK}, **modeled, **recorded["errors"]}
    for error in FRAMEWORK:
        if error not in modeled and members[error] != MESSAGE:
            raise ValueError(f"{prefix} is recorded with the message of {error}, which its model doesn't declare, in "
                             f"{members[error]}")
    return {MESSAGE: sorted(error for error, member in members.items() if member == MESSAGE),
            **({"constraints": MESSAGE} if recorded.get("constraints") == MESSAGE else {})}


def build(source: dict, modeled: dict[str, dict[str, str]], provenance: str) -> dict:
    return {
        "_source": {
            "generator": "tools/aws/regen_error_message_members.py",
            "source": str(SOURCE.relative_to(REPO_ROOT)),
            "suite": source["_source"]["suite"],
            "commit": source["_source"]["commit"],
            "botocore": provenance,
            "note": "The errors each JSON service, by the prefix of its X-Amz-Target, writes with their message in "
                    "`Message`; it writes the others in `message`. Each is as AWS's evaluation suite records it or, "
                    "without a record of it, as the service's model declares it, and as the framework writes it for "
                    "SerializationException and AccessDeniedException. `constraints` is there where a "
                    "ValidationException listing the members that fail their constraints is one of them too.",
        },
        "services": {prefix: service(prefix, recorded, modeled.get(prefix, {}))
                     for prefix, recorded in sorted(source["services"].items())},
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--check", action="store_true", help="exit 1 when the table differs from a fresh generation")
    parser.add_argument("--botocore-data", type=Path, help="botocore data directory")
    args = parser.parse_args(argv)
    data, provenance = resolve_botocore_data(args.botocore_data)
    document = build(json.loads(SOURCE.read_text(encoding="utf-8")), models(data), provenance)
    relative = OUTPUT.relative_to(REPO_ROOT)
    if args.check:
        if not OUTPUT.exists() or json.loads(OUTPUT.read_text(encoding="utf-8"))["services"] != document["services"]:
            print(f"error: {relative} is out of date: run tools/aws/regen_error_message_members.py", file=sys.stderr)
            return 1
        print(f"{relative} is up to date")
        return 0
    OUTPUT.write_text(json_rows.render(document), encoding="utf-8")
    print(f"wrote {relative} ({len(document['services'])} services)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
