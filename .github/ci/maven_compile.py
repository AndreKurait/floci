"""Run Maven, retrying only explicit transient artifact transfers."""

import random
import re
import subprocess
import sys
import time


# Maven's own transport already retries a 429 three times, so a failed attempt means Central kept
# throttling this runner for about a minute. The waits between attempts stretch past that, and each
# is lengthened by up to JITTER_FRACTION so jobs that failed together do not all retry together.
BACKOFF_SECONDS = (30, 90, 180, 300)
JITTER_FRACTION = 0.5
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


def maven_with_retry(command, *, runner=None, sleeper=None, output=None, rng=None):
    runner = runner or run_attempt
    sleeper = sleeper or time.sleep
    output = output or sys.stdout
    rng = rng or random.random
    command = list(command)
    attempts = len(BACKOFF_SECONDS) + 1
    for attempt in range(attempts):
        status, log = runner(command, output)
        if status == 0:
            return 0
        transient = TRANSIENT_TRANSFER.search(log) and not COMPILATION_FAILURE.search(log)
        if not transient or attempt == attempts - 1:
            return status
        delay = round(BACKOFF_SECONDS[attempt] * (1 + JITTER_FRACTION * rng()))
        output.write(
            f"Maven artifact transfer was throttled or temporarily unavailable; "
            f"retrying Maven in {delay}s (attempt {attempt + 2}/{attempts}).\n"
        )
        output.flush()
        sleeper(delay)
    raise AssertionError("Unreachable Maven retry state")


def compile_with_retry(maven=None, *, runner=None, sleeper=None, output=None, rng=None):
    # Check missing releases again rather than retaining a failed transfer's negative cache.
    command = list(maven or ["./mvnw"]) + ["-U", "test-compile", "-B"]
    return maven_with_retry(command, runner=runner, sleeper=sleeper, output=output, rng=rng)


if __name__ == "__main__":
    result = (
        maven_with_retry(["./mvnw", "-U", *sys.argv[1:]])
        if len(sys.argv) > 1
        else compile_with_retry()
    )
    sys.exit(result if result >= 0 else 128 - result)
