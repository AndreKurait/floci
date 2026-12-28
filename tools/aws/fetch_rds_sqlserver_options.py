#!/usr/bin/env python3
"""Vendor what RDS for SQL Server lets a DB instance choose: its server collation, its local time zone and the CPU
cores of its class, from the tables of the RDS user guide.

    | Arabic\\_CI\\_AS | Arabic, case-insensitive, ... |
    | Afghanistan Standard Time | (UTC\\+04:30) | Kabul | ... |
    | `db.m7i.xlarge, db.m8i.xlarge` | 4 | 2 | 2 | 1,2 |

    https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/Appendix.SQLServer.CommonDBATasks.Collation.html
    https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/SQLServer.Concepts.General.TimeZone.html
    https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/SQLServer.Concepts.General.OptimizeCPU.Support.html

The time zones have their Windows names. SQL Server on Linux takes the IANA name of one instead, which the Unicode CLDR
gives for each Windows name.

Run from anywhere in the repo:
    python3 tools/aws/fetch_rds_sqlserver_options.py            # rewrite the vendored file in place
    python3 tools/aws/fetch_rds_sqlserver_options.py --verify   # exit 1 when a page says otherwise
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

from fetch_sqs_redrive_permissions import fetch_url

GUIDE = "https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/"
COLLATIONS = GUIDE + "Appendix.SQLServer.CommonDBATasks.Collation.md"
TIME_ZONES = GUIDE + "SQLServer.Concepts.General.TimeZone.md"
PROCESSORS = GUIDE + "SQLServer.Concepts.General.OptimizeCPU.Support.md"
WINDOWS_ZONES = "https://raw.githubusercontent.com/unicode-org/cldr/main/common/supplemental/windowsZones.xml"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/aws/rds-sqlserver-options.json"
ZONE_RE = re.compile(r'<mapZone other="(?P<windows>[^"]+)" territory="001" type="(?P<iana>[^" ]+)"')
DEFAULT_MARK = " (default)"
# Zones of the guide that the CLDR no longer names: Windows keeps it for old data.
FORMER_ZONES = {"Kamchatka Standard Time": "Asia/Kamchatka"}


def rows(page: str, url: str, *header: str) -> list[list[str]]:
    """The cells of every table with these column titles. A page without one, or with a row of another width, is
    refused."""
    found, table = [], False
    for line in page.splitlines():
        if not line.startswith("|"):
            table = False
            continue
        cells = [re.sub(r"\\(.)", r"\1", cell).strip(" `") for cell in line.strip().strip("|").split("|")]
        if tuple(cells) == header:
            table = True
        elif table and not set("".join(cells)) <= {"-"}:
            if len(cells) != len(header):
                raise ValueError(f"{url} has a row this cannot read: {line}")
            found.append(cells)
    if not found:
        raise ValueError(f"{url} has no table of {', '.join(header)}: its layout changed")
    return found


def collations(page: str) -> tuple[str, dict[str, str]]:
    """The default collation, which the page marks, and the description of each."""
    found = {name.strip("*"): text for name, text in rows(page, COLLATIONS, "Collation", "Description")}
    marked = [name for name in found if name.endswith(DEFAULT_MARK)]
    if len(marked) != 1:
        raise ValueError(f"{COLLATIONS} marks {len(marked)} collations as the default")
    return (marked[0].removesuffix(DEFAULT_MARK),
            dict(sorted((name.removesuffix(DEFAULT_MARK), text) for name, text in found.items())))


def time_zones(page: str, cldr: str) -> dict[str, str]:
    """The IANA name of each time zone of the guide."""
    known = {zone["windows"]: zone["iana"] for zone in ZONE_RE.finditer(cldr)} | FORMER_ZONES
    zones = {}
    for written, *_ in rows(page, TIME_ZONES, "Time zone", "Standard time offset", "Description", "Notes"):
        # the page writes UTC-02 with a dash
        name = written.replace("\u2013", "-")
        if name not in known:
            raise ValueError(f"the CLDR names no zone for {name}")
        zones[name] = known[name]
    return dict(sorted(zones.items()))


def processors(page: str) -> dict[str, dict]:
    """The cores and threads of each class that takes ProcessorFeatures."""
    classes = {}
    for names, vcpus, cores, threads, valid in rows(page, PROCESSORS, "Instance type", "Default vCPUs",
                                                    "Default CPU cores", "Valid threads per core", "Valid CPU cores"):
        values = [int(core) for core in valid.split(",")]
        if int(cores) * int(threads) != int(vcpus) or int(cores) not in values:
            raise ValueError(f"{PROCESSORS} gives {names} other default cores than it can have")
        for name in names.split(","):
            classes[name.strip()] = {"coreCount": int(cores), "threadsPerCore": int(threads), "validCoreCounts": values}
    return dict(sorted(classes.items()))


def build(fetch) -> dict:
    default, described = collations(fetch(COLLATIONS))
    return {"_source": {"pages": [COLLATIONS, TIME_ZONES, PROCESSORS, WINDOWS_ZONES],
                        "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
                        "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
                        "note": "The server collations, the local time zones (with their IANA names) and the processor "
                                "features by DB instance class that RDS for SQL Server supports."},
            "defaultCollation": default,
            "collations": described,
            "timeZones": time_zones(fetch(TIME_ZONES), fetch(WINDOWS_ZONES)),
            "processorFeatures": processors(fetch(PROCESSORS))}


def rendered(built: dict) -> str:
    text = json.dumps(built, indent=2, ensure_ascii=False)
    return re.sub(r"\[\s+([\d,\s]+?)\s+\]", lambda m: "[" + re.sub(r"\s+", " ", m[1]) + "]", text) + "\n"


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true")
    args = parser.parse_args(argv)
    try:
        built = build(fetch)
    except (OSError, ValueError) as error:
        print(f"error: {error}", file=sys.stderr)
        return 2
    if args.verify:
        held = json.loads(OUTPUT.read_text(encoding="utf-8"))
        if any(held.get(part) != built[part] for part in built if part != "_source"):
            print(f"error: {OUTPUT} differs from the user guide", file=sys.stderr)
            return 1
    else:
        OUTPUT.write_text(rendered(built), encoding="utf-8")
    return 0


if __name__ == "__main__":
    sys.exit(main())
