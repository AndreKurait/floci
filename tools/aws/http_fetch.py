"""The fetch the tools in this directory share for AWS's documentation and service references. A request the server or
the connection turns down for a moment is asked again: a 429, 500, 502, 503 or 504 answer, a connection that is refused
or breaks, a page that is cut short, a timeout, and a 403 from AWS's documentation or Service Reference hosts, which
refuse a request now and then for no reason about the page. There are at most ATTEMPTS tries in all, waiting between
them for twice as long each time, or for the Retry-After the server names, never more than MAX_DELAY_SECONDS. The whole
fetch, waits included, gives up after TOTAL_SECONDS. Any other failure fails at once. A fetch that fails for good
raises FetchError, which names the URL, the status and that the check could not run; run_main ends the process with
that one line and status 2 instead of a traceback, so a check that could not read its source never reads as one that
found nothing to change.
"""

from __future__ import annotations

import email.utils
import hashlib
import http.client
import json
import os
import re
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
from collections.abc import Callable
from datetime import datetime, timezone
from pathlib import Path

ATTEMPTS = 5
BASE_DELAY_SECONDS = 1.0
MAX_DELAY_SECONDS = 30.0
TOTAL_SECONDS = 120.0
DEFAULT_TIMEOUT_SECONDS = 60
RETRY_STATUSES = frozenset({429, 500, 502, 503, 504})
# The variable naming a directory in which the checks of one run keep the pages they read, so that one does not ask AWS
# for a page another has read. The CI job sets it to a directory of its own. Unset, each page is asked for.
PAGES_VARIABLE = "FLOCI_AWS_PAGES"
# The hosts GitHub serves a repository's API, its files and its archives from, and the variable naming a token a request
# to one of them carries where it is set, as the CI job sets it to the job's own: GitHub refuses a request carrying
# none past 60 an hour from one address ("HTTP Error 403: rate limit exceeded"), and a runner shares its address with
# other jobs. The token goes to these hosts alone, over HTTPS, and never on to a page one of them redirects to.
GITHUB_HOSTS = ("api.github.com", "raw.githubusercontent.com", "codeload.github.com")
GITHUB_TOKEN_VARIABLE = "GITHUB_TOKEN"
# Hosts whose 403 is a passing refusal, asked again like a busy answer. A 403 from any other host is a verdict.
REFERENCE_HOSTS = re.compile(r"docs\.aws\.amazon\.com|servicereference\.[a-z0-9-]+\.amazonaws\.com")
# Connection failures worth another try: the server or the network refused or broke the connection, left it to time
# out, or closed it before the whole page had come, which http.client reports with an error that is not an OSError.
TRANSIENT = (ConnectionError, TimeoutError, http.client.IncompleteRead)


class FetchError(OSError):
    """A fetch that gave no page. The message names the URL, the status when the server gave one, and that the check
    could not run. `location` is the Location a redirect gave, when the status is a redirect."""

    def __init__(self, url: str, status: int | None, message: str, location: str | None = None):
        super().__init__(message)
        self.url = url
        self.status = status
        self.location = location


def get(url: str, *, headers: dict[str, str] | None = None, timeout: float = DEFAULT_TIMEOUT_SECONDS,
        open_url: Callable | None = None, sleep: Callable[[float], None] | None = None,
        clock: Callable[[], float] | None = None) -> bytes:
    """The body of `url`: the one an earlier check of the run has kept (PAGES_VARIABLE), or else asked for as described
    above. `open_url` opens the request in place of urlopen, `sleep` waits in place of time.sleep and `clock` reads the
    time in place of time.monotonic; tests pass fakes for all three."""
    kept = _kept_page(url, headers)
    if kept is not None and kept.exists():
        return kept.read_bytes()
    page = _ask(url, headers, timeout, open_url, sleep, clock)
    if kept is not None:
        kept.parent.mkdir(parents=True, exist_ok=True)
        # Renamed into place, so that a check running at the same time never reads half a page.
        with tempfile.NamedTemporaryFile(dir=kept.parent, delete=False) as written:
            written.write(page)
        os.replace(written.name, kept)
    return page


def _kept_page(url: str, headers: dict[str, str] | None) -> Path | None:
    """Where the page is kept, named by all that a request for it says, or None when pages are not kept."""
    directory = os.environ.get(PAGES_VARIABLE)
    if not directory:
        return None
    request = json.dumps([url, sorted((headers or {}).items())])
    return Path(directory) / hashlib.sha256(request.encode("utf-8")).hexdigest()


def _ask(url: str, headers: dict[str, str] | None, timeout: float, open_url: Callable | None,
         sleep: Callable[[float], None] | None, clock: Callable[[], float] | None) -> bytes:
    """The body of `url`, asked again as described above. No attempt is given more time than the TOTAL_SECONDS left. A
    request to one of GITHUB_HOSTS carries the token GITHUB_TOKEN_VARIABLE names, where it is set and the request
    carries none."""
    request = urllib.request.Request(url, headers=headers or {})
    token = os.environ.get(GITHUB_TOKEN_VARIABLE)
    address = urllib.parse.urlsplit(url)
    if token and address.scheme == "https" and address.hostname in GITHUB_HOSTS \
            and not request.has_header("Authorization"):
        request.add_unredirected_header("Authorization", f"Bearer {token}")
    opener = open_url or urllib.request.urlopen
    wait = sleep or time.sleep
    now = clock or time.monotonic
    started = now()

    def left() -> float:
        return TOTAL_SECONDS - (now() - started)

    attempt = 0
    while True:
        attempt += 1
        try:
            with opener(request, timeout=min(timeout, left())) as response:
                return response.read()
        except urllib.error.HTTPError as error:
            if not _retried(url, error.code):
                raise _failure(url, attempt, status=error.code, location=_location(error)) from error
            status, cause, retry_after = error.code, None, _retry_after(error.headers)
        except (urllib.error.URLError, *TRANSIENT) as error:
            cause = error.reason if isinstance(error, urllib.error.URLError) else error
            if not isinstance(cause, TRANSIENT):
                raise _failure(url, attempt, cause=cause) from error
            status, retry_after = None, None
        if attempt == ATTEMPTS:
            raise _failure(url, attempt, status=status, cause=cause)
        if left() <= 0:
            raise _failure(url, attempt, status=status, cause=cause, budget=True)
        wait(min(_delay(attempt, retry_after), left()))
        if left() <= 0:
            raise _failure(url, attempt, status=status, cause=cause, budget=True)


def run_main(main: Callable[[], int]) -> int:
    """The status of `main`. A fetch that failed under it ends the run with its one line on stderr, and status 2."""
    try:
        return main()
    except FetchError as error:
        print(f"error: {error}", file=sys.stderr)
        return 2


def _failure(url: str, attempts: int, *, status: int | None = None, cause: object = None,
             location: str | None = None, budget: bool = False) -> FetchError:
    if status is None:
        detail = str(cause) or type(cause).__name__
    elif _retried(url, status):
        detail = f"HTTP {status}"
    else:
        detail = f"HTTP {status}, which is not retried"
    if budget:
        detail += f" after {attempts} attempts in {TOTAL_SECONDS:.0f} seconds"
    elif attempts > 1:
        detail += f" after {attempts} attempts"
    return FetchError(url, status, f"could not fetch {url}: {detail}; the check could not run", location)


def _location(error: urllib.error.HTTPError) -> str | None:
    return error.headers.get("Location") if error.headers is not None else None


def _retried(url: str, status: int) -> bool:
    """Whether a `status` answer to a request for `url` is asked again."""
    if status == 403:
        host = urllib.parse.urlsplit(url).hostname or ""
        return REFERENCE_HOSTS.fullmatch(host) is not None
    return status in RETRY_STATUSES


def _delay(attempt: int, retry_after: float | None) -> float:
    """How long to wait after try `attempt` failed: the Retry-After the server gave, else the doubling delay."""
    if retry_after is not None:
        return min(retry_after, MAX_DELAY_SECONDS)
    return min(BASE_DELAY_SECONDS * 2 ** (attempt - 1), MAX_DELAY_SECONDS)


def _retry_after(headers) -> float | None:
    """The seconds a Retry-After header gives, as a number of seconds or as a date; None when it is absent or
    unreadable."""
    value = (headers.get("Retry-After") if headers is not None else None) or ""
    value = value.strip()
    if value.isdigit():
        return float(value)
    try:
        when = email.utils.parsedate_to_datetime(value)
    except (TypeError, ValueError, IndexError):
        return None
    if when.tzinfo is None:
        when = when.replace(tzinfo=timezone.utc)
    return max(0.0, (when - datetime.now(timezone.utc)).total_seconds())
