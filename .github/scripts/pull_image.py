#!/usr/bin/env python3
"""Pull an image, and try again when its registry failed to answer for it.

ghcr.io now and then says that a manifest or a layer is not found and serves it to the next request."""
import argparse
import re
import subprocess
import sys
import time

# Seconds before the second, third and fourth try.
WAITS = (5, 15, 30)
# What Docker reports of a registry in trouble. A refused login or a full disk stays what it is at every try.
REGISTRY_TROUBLE = re.compile(
    r"not found|manifest unknown|\bstatus\b.*\b5\d\d\b|time-?out|timed out|deadline exceeded", re.IGNORECASE
)
# For each try. A pull that hangs is cut off and not tried again: the jobs have 15 minutes for all they do.
LIMIT = 240


def pull(image, platform=None):
    command = ["docker", "pull", "--quiet", *(["--platform", platform] if platform else []), image]
    for wait in (*WAITS, None):
        pulled = subprocess.run(command, text=True, capture_output=True, timeout=LIMIT)
        if pulled.returncode == 0:
            return
        if wait is None or not REGISTRY_TROUBLE.search(pulled.stderr):
            raise subprocess.CalledProcessError(pulled.returncode, command, pulled.stdout, pulled.stderr)
        print(f"Trying again in {wait} seconds: {pulled.stderr.strip()}", file=sys.stderr, flush=True)
        time.sleep(wait)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("image")
    try:
        pull(parser.parse_args().image)
    except subprocess.CalledProcessError as error:
        print(error.stderr, end="", file=sys.stderr)
        return error.returncode
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
