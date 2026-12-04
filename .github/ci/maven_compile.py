"""Compile unchanged sources, retrying only explicit transient artifact transfers."""

import re
import subprocess
import sys
import time


BACKOFF_SECONDS = (15, 45)
TRANSIENT_TRANSFER = re.compile(
    r"Could not transfer artifact[^\n]*(?:HTTP Status:|status code:?)\s*(?:429|502|503|504)\b",
    re.IGNORECASE,
)
COMPILATION_FAILURE = re.compile(
    r"COMPILATION ERROR|Compilation failure|There are test failures", re.IGNORECASE
)


def run_attempt(command, output):
    lines = []
    with subprocess.Popen(
        command,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        encoding="utf-8",
        errors="replace",
    ) as process:
        for line in process.stdout:
            output.write(line)
            output.flush()
            lines.append(line)
        return process.wait(), "".join(lines)


def compile_with_retry(maven=None, *, runner=None, sleeper=None, output=None):
    runner = runner or run_attempt
    sleeper = sleeper or time.sleep
    output = output or sys.stdout
    # Check missing releases again rather than retaining a failed transfer's negative cache.
    command = list(maven or ["./mvnw"]) + ["-U", "test-compile", "-B"]
    attempts = len(BACKOFF_SECONDS) + 1
    for attempt in range(attempts):
        status, log = runner(command, output)
        if status == 0:
            return 0
        transient = TRANSIENT_TRANSFER.search(log) and not COMPILATION_FAILURE.search(log)
        if not transient or attempt == attempts - 1:
            return status
        delay = BACKOFF_SECONDS[attempt]
        output.write(
            f"Maven artifact transfer was throttled or temporarily unavailable; "
            f"retrying compilation in {delay}s (attempt {attempt + 2}/{attempts}).\n"
        )
        output.flush()
        sleeper(delay)
    raise AssertionError("Unreachable compile retry state")


if __name__ == "__main__":
    result = compile_with_retry()
    sys.exit(result if result >= 0 else 128 - result)
