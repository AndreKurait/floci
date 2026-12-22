"""Run Maven, retrying only explicit transient artifact transfers."""

import os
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
# A job with a short timeout sets this to the seconds, counted from the first attempt's start, within which
# a retry may still begin; a throttle that outlasts it ends in the last failure, not in the job's timeout.
# An attempt already running is not cut short. Unset means the whole schedule above.
BUDGET_VARIABLE = "MAVEN_RETRY_BUDGET_SECONDS"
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


def retry_budget(environ=None):
    """The seconds in BUDGET_VARIABLE, or None when it is unset or blank."""
    value = (os.environ if environ is None else environ).get(BUDGET_VARIABLE, "").strip()
    if not value:
        return None
    if not value.isdecimal():
        raise ValueError(f"{BUDGET_VARIABLE} must be a whole number of seconds, not {value!r}")
    return int(value)


def maven_with_retry(command, *, runner=None, sleeper=None, output=None, rng=None, budget=None, clock=None):
    runner = runner or run_attempt
    sleeper = sleeper or time.sleep
    output = output or sys.stdout
    rng = rng or random.random
    clock = clock or time.monotonic
    started = clock()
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
        if budget is not None and clock() - started + delay > budget:
            output.write(
                f"Maven artifact transfer is still throttled and a {delay}s wait would pass the "
                f"{budget}s retry budget; not retrying.\n"
            )
            output.flush()
            return status
        output.write(
            f"Maven artifact transfer was throttled or temporarily unavailable; "
            f"retrying Maven in {delay}s (attempt {attempt + 2}/{attempts}).\n"
        )
        output.flush()
        sleeper(delay)
    raise AssertionError("Unreachable Maven retry state")


def compile_with_retry(maven=None, *, runner=None, sleeper=None, output=None, rng=None, budget=None, clock=None):
    # Check missing releases again rather than retaining a failed transfer's negative cache.
    command = list(maven or ["./mvnw"]) + ["-U", "test-compile", "-B"]
    return maven_with_retry(
        command, runner=runner, sleeper=sleeper, output=output, rng=rng, budget=budget, clock=clock
    )


if __name__ == "__main__":
    try:
        retry_seconds = retry_budget()
    except ValueError as error:
        print(error, file=sys.stderr)
        sys.exit(2)
    result = (
        maven_with_retry(["./mvnw", "-U", *sys.argv[1:]], budget=retry_seconds)
        if len(sys.argv) > 1
        else compile_with_retry(budget=retry_seconds)
    )
    sys.exit(result if result >= 0 else 128 - result)
