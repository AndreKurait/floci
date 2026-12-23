"""Run the IAM data checks iam-data-verify selects, a few at a time, and name every one that fails.

iam-data-verify writes a file with one line per selected check: the make target, a tab, and the description the
report names the check by. Each target runs as its own make call, so one failing check does not stop the others. The
outputs are printed in the order the checks were selected, each under its description, and the file is removed.
"""

import argparse
import os
import shlex
import subprocess
import sys
from concurrent.futures import ThreadPoolExecutor

CHECKS_AT_ONCE = 4


def read_checks(path):
    try:
        with open(path, encoding="utf-8") as file:
            lines = file.read().splitlines()
    finally:
        os.unlink(path)
    checks = []
    for line in lines:
        target, _, description = line.partition("\t")
        if target:
            checks.append((target, description))
    return checks


def run_check(make, target):
    try:
        result = subprocess.run([*make, "--no-print-directory", target], capture_output=True, text=True)
    except OSError as error:
        return 1, f"{make[0]}: {error}\n"
    return result.returncode, result.stdout + result.stderr


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    parser.add_argument("--make", required=True, help="the make command, which may be several words")
    parser.add_argument("--checks", required=True, help="the file of selected checks, removed once read")
    parser.add_argument("--jobs", type=int, default=CHECKS_AT_ONCE, help="checks run at the same time")
    args = parser.parse_args(argv)

    checks = read_checks(args.checks)
    make = shlex.split(args.make)
    with ThreadPoolExecutor(max_workers=args.jobs) as pool:
        results = list(pool.map(lambda check: run_check(make, check[0]), checks))

    failed = []
    for (_, description), (status, output) in zip(checks, results):
        print(f"== {description}")
        sys.stdout.write(output)
        if output and not output.endswith("\n"):
            print()
        if status != 0:
            failed.append(description)
    if failed:
        print()
        print("error: verification failed for the following vendored IAM data:")
        for description in failed:
            print(f"       {description}, see its message above")
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
