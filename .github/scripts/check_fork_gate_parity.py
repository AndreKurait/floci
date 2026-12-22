#!/usr/bin/env python3
"""Fail when fork-dev-next-ci.yml stops mirroring an upstream push-to-main gate.

Upstream's Checkstyle, Partition literals, Vendored AWS data and Docs workflows (and the fork's
ARN prefix ownership workflow) have no
workflow_call trigger, so the fork's dev-next CI copies their steps. This check (stdlib only,
no YAML parser) requires every `run:` command of those workflows to appear as a `run:` command
in the fork workflow, and refuses multi-line `run: |` blocks it cannot compare.
Usage: check_fork_gate_parity.py [--root DIR]
"""

import argparse
import os
import re
import sys

SOURCES = [
    ".github/workflows/checkstyle.yml",
    ".github/workflows/partition-literals.yml",
    ".github/workflows/docs-actions.yml",
    ".github/workflows/arn-prefix-ownership.yml",  # fork-only gate (stack), same treatment
]
MIRROR = ".github/workflows/fork-dev-next-ci.yml"
RUN = re.compile(r"^\s*(?:-\s+)?run:\s*(.*?)\s*$")


def runs(path):
    commands, blocks = [], []
    with open(path) as fh:
        for number, line in enumerate(fh, 1):
            if line.lstrip().startswith("#"):
                continue
            m = RUN.match(line)
            if not m:
                continue
            value = m.group(1)
            if value in ("|", ">", "|-", ">-", ""):
                blocks.append(number)
            else:
                commands.append(value.strip("'\""))
    return commands, blocks


def main(argv=None):
    ap = argparse.ArgumentParser()
    ap.add_argument("--root", default=".")
    args = ap.parse_args(argv)
    mirror, _ = runs(os.path.join(args.root, MIRROR))
    mirrored = set(mirror)
    failures = []
    for source in SOURCES:
        path = os.path.join(args.root, source)
        if not os.path.exists(path):
            failures.append("%s no longer exists; review %s" % (source, MIRROR))
            continue
        commands, blocks = runs(path)
        for line in blocks:
            failures.append("%s:%d has a multi-line run block; mirror it by hand and extend this check" % (source, line))
        for command in commands:
            if command not in mirrored:
                failures.append("%s runs `%s`, which %s does not" % (source, command, MIRROR))
    for failure in failures:
        print("::error::" + failure)
    if not failures:
        print("gate parity OK: %d upstream commands mirrored" % sum(len(runs(os.path.join(args.root, s))[0]) for s in SOURCES))
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
