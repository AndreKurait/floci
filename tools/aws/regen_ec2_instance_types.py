#!/usr/bin/env python3
"""Bring src/main/resources/ec2/instance-type-catalog.yaml to what EC2 DescribeInstanceTypes answers.

The source is the AWS CLI, `aws ec2 describe-instance-types`, a read that works from any AWS account; it always asks
us-east-1, so the caller's default region cannot change the result. AWS's specification pages have most of the members,
but not all as the API gives them: https://docs.aws.amazon.com/ec2/latest/instancetypes/instance-types.html lists M5, C5
or M7g as current generation, for which the API answers CurrentGeneration false. Floci follows the API.

sources/ec2-instance-types.json keeps the answer for the types of the catalog, with the members that the catalog keeps,
one type a line. Without AWS credentials (CI), `--check` verifies that the catalog says the same.

A row whose values differ is written anew. The others stay as they are, comments and order included, and new rows go to
the end. One difference stays: a T2 size that takes both architectures lists x86_64 first, because a launch that names
none takes the first.

Run from anywhere in the repo:
    python3 tools/aws/regen_ec2_instance_types.py                    # ask AWS, then update the source and the catalog
    python3 tools/aws/regen_ec2_instance_types.py --family r8g m8g   # and add all virtual sizes of these families
    python3 tools/aws/regen_ec2_instance_types.py --check            # offline: exit 1 when catalog and source differ
"""
from __future__ import annotations

import argparse
import datetime
import json
import re
import subprocess
import sys
from pathlib import Path

REGION = "us-east-1"
REPO_ROOT = Path(__file__).resolve().parents[2]
CATALOG = REPO_ROOT / "src/main/resources/ec2/instance-type-catalog.yaml"
SOURCE = REPO_ROOT / "tools/aws/sources/ec2-instance-types.json"
BOTH_USAGE_CLASSES = ["on-demand", "spot"]
ROW_BEGINS = "  - instanceType: "
# The members of an answer that the catalog keeps. A list is of objects with these members.
KEPT = {"InstanceType": None, "CurrentGeneration": None, "SupportedUsageClasses": None,
        "ProcessorInfo": {"SupportedArchitectures": None, "Manufacturer": None},
        "VCpuInfo": {"DefaultVCpus": None}, "MemoryInfo": {"SizeInMiB": None},
        "InstanceStorageInfo": {"Disks": {"SizeInGB": None, "Count": None, "Type": None}, "NvmeSupport": None},
        "NetworkInfo": {"NetworkCards": {"NetworkCardIndex": None, "MaximumNetworkInterfaces": None},
                        "DefaultNetworkCardIndex": None, "Ipv4AddressesPerInterface": None,
                        "EncryptionInTransitSupported": None}}


def kept(answer, members):
    """An answer, or a part of it, without what the catalog has no place for."""
    if members is None:
        return answer
    if isinstance(answer, list):
        return [kept(one, members) for one in answer]
    return {name: kept(answer[name], below) for name, below in members.items() if name in answer}


def catalog_row(answer: dict) -> dict:
    """The row of the catalog that says what `answer` does, its values under the catalog's names and in its order."""
    network, storage = answer["NetworkInfo"], answer.get("InstanceStorageInfo")
    row = {"instanceType": answer["InstanceType"], "processorManufacturer": answer["ProcessorInfo"]["Manufacturer"],
           "vcpu": answer["VCpuInfo"]["DefaultVCpus"], "memoryMib": answer["MemoryInfo"]["SizeInMiB"]}
    if storage:
        row["instanceStoreNvmeSupport"] = storage["NvmeSupport"]
        row["disks"] = [{"count": disk["Count"], "sizeInGB": disk["SizeInGB"], "type": disk["Type"]}
                        for disk in storage["Disks"]]
    row["supportedArchitectures"] = sorted(answer["ProcessorInfo"]["SupportedArchitectures"], reverse=True)
    row["currentGeneration"] = answer["CurrentGeneration"]
    if answer["SupportedUsageClasses"] != BOTH_USAGE_CLASSES:
        row["supportedUsageClasses"] = answer["SupportedUsageClasses"]
    row["encryptionInTransitSupported"] = network["EncryptionInTransitSupported"]
    row["defaultNetworkCardIndex"] = network["DefaultNetworkCardIndex"]
    row["ipv4AddressesPerInterface"] = network["Ipv4AddressesPerInterface"]
    row["networkCards"] = [{"networkCardIndex": card["NetworkCardIndex"],
                            "maximumNetworkInterfaces": card["MaximumNetworkInterfaces"]}
                           for card in network["NetworkCards"]]
    return row


def scalar(value) -> str:
    return json.dumps(value) if isinstance(value, bool) else str(value)


def render(row: dict) -> str:
    lines = []
    for name, value in row.items():
        if not isinstance(value, list):
            lines.append(f"    {name}: {scalar(value)}")
            continue
        lines.append(f"    {name}:")
        for item in value:
            pairs = [f"{key}: {scalar(one)}" for key, one in item.items()] if isinstance(item, dict) else [scalar(item)]
            lines += [f"      - {pairs[0]}", *(f"        {pair}" for pair in pairs[1:])]
    return ROW_BEGINS + "\n".join(lines)[len("    instanceType: "):] + "\n"


def value_of(text: str):
    if text in ("true", "false"):
        return text == "true"
    return int(text) if text.isdigit() else text


def read_row(text: str) -> dict:
    """One row of the catalog, which uses no more of YAML than `render` does."""
    row, items = {}, None
    for line in text.splitlines():
        words = line.strip()
        if not words or words.startswith("#"):
            continue
        begins_item = words.startswith("- ") and not line.startswith(ROW_BEGINS)
        name, colon, value = words.removeprefix("- ").partition(":")
        if begins_item:
            items.append({name: value_of(value.strip())} if colon else value_of(name))
        elif len(line) - len(line.lstrip()) > 4:
            items[-1][name] = value_of(value.strip())
        elif value:
            row[name] = value_of(value.strip())
        else:
            items = row[name] = []
    return row


def rows_of(catalog: str) -> dict[str, tuple[int, int]]:
    """Where the row of each type begins and ends. The comments and empty lines after a row are not of it."""
    places = {}
    begins = [found.start() for found in re.finditer("^" + re.escape(ROW_BEGINS), catalog, re.M)]
    for begin, following in zip(begins, [*begins[1:], len(catalog)]):
        row = re.match(r"(?:(?! *(?:#|$)).*\n?)+", catalog[begin:following], re.M)
        name = catalog[begin + len(ROW_BEGINS):catalog.index("\n", begin)]
        places[name] = (begin, begin + row.end())
    return places


def differences(catalog: str, answers: list[dict]) -> list[str]:
    """How the catalog differs from the answers; empty when it says the same."""
    places, wanted = rows_of(catalog), {answer["InstanceType"]: catalog_row(answer) for answer in answers}
    found = [f"{name}: is in only one of the two" for name in sorted(places.keys() ^ wanted.keys())]
    for name in sorted(places.keys() & wanted.keys()):
        row = read_row(catalog[slice(*places[name])])
        found += [f"{name}: {field} is {row.get(field)} and not {wanted[name].get(field)}"
                  for field in sorted(row.keys() | wanted[name].keys()) if row.get(field) != wanted[name].get(field)]
    return found


def updated(catalog: str, answers: list[dict]) -> str:
    """The catalog with a new row for each type whose values differ, and with the types it lacks at its end."""
    places, added = rows_of(catalog), []
    for answer in sorted(answers, key=lambda one: places.get(one["InstanceType"], (0,)), reverse=True):
        row, place = catalog_row(answer), places.get(answer["InstanceType"])
        if place is None:
            added.append(answer["InstanceType"])
        elif read_row(catalog[slice(*place)]) != row:
            catalog = catalog[:place[0]] + render(row) + catalog[place[1]:]
    new = [render(catalog_row(answer)) for answer in answers if answer["InstanceType"] in added]
    return catalog.rstrip("\n") + "\n" + "".join("\n" + row for row in new)


def size_key(answer: dict) -> tuple[int, int]:
    """Orders the sizes of a family: medium, large, xlarge, 2xlarge."""
    size = answer["InstanceType"].split(".")[1]
    several = re.fullmatch(r"(\d+)xlarge", size)
    named = ["nano", "micro", "small", "medium", "large", "xlarge"]
    return (len(named), int(several[1])) if several else (named.index(size), 0)


def chosen(answers: list[dict], names: set[str], families: list[str]) -> list[dict]:
    """The answers for the catalog's types, by name, and then for the virtual sizes of the families that it lacks."""
    by_name = {answer["InstanceType"]: answer for answer in answers}
    missing = sorted(names - by_name.keys())
    if missing:
        raise ValueError(f"AWS does not describe {', '.join(missing)} in {REGION}")
    found = [by_name[name] for name in sorted(names)]
    for family in families:
        sizes = [one for one in answers if one["InstanceType"].startswith(family + ".") and not one["BareMetal"]]
        if not sizes:
            raise ValueError(f"AWS describes no virtual size of {family} in {REGION}")
        found += sorted((one for one in sizes if one["InstanceType"] not in names), key=size_key)
    return found


def describe() -> list[dict]:
    result = subprocess.run(["aws", "ec2", "describe-instance-types", "--region", REGION, "--output", "json"],
                            check=True, capture_output=True, text=True)
    return json.loads(result.stdout)["InstanceTypes"]


def render_source(answers: list[dict], retrieved: str) -> str:
    """One type a line, so that a change of AWS is a change of one line."""
    note = json.dumps({"api": "EC2 DescribeInstanceTypes", "region": REGION, "retrieved": retrieved,
                       "regenerator": "tools/aws/regen_ec2_instance_types.py",
                       "note": "The types of instance-type-catalog.yaml, with the members that the catalog keeps."})
    types = sorted((kept(answer, KEPT) for answer in answers), key=lambda one: one["InstanceType"])
    return (f'{{"_source": {note},\n"InstanceTypes": [\n'
            + ",\n".join(json.dumps(one, separators=(",", ":")) for one in types) + "\n]}\n")


def main(arguments: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--check", action="store_true", help="compare the catalog with the source, without AWS")
    parser.add_argument("--family", nargs="+", default=[], help="families to add with all their virtual sizes")
    options = parser.parse_args(arguments)
    catalog = CATALOG.read_text()
    if options.check:
        found = differences(catalog, json.loads(SOURCE.read_text())["InstanceTypes"])
        for difference in found:
            print(f"instance-type-catalog.yaml: {difference}", file=sys.stderr)
        return 1 if found else 0
    try:
        answers = chosen(describe(), set(rows_of(catalog)), options.family)
    except (subprocess.CalledProcessError, FileNotFoundError, ValueError) as error:
        detail = (getattr(error, "stderr", None) or "").strip() or error
        print(f"regen_ec2_instance_types: {detail}; source and catalog are unchanged", file=sys.stderr)
        return 1
    SOURCE.write_text(render_source(answers, datetime.date.today().isoformat()))
    CATALOG.write_text(updated(catalog, answers))
    return 0


if __name__ == "__main__":
    sys.exit(main())
