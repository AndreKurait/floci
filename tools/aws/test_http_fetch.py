import io
import socket
import urllib.error
import urllib.request
from datetime import datetime
from http.client import HTTPResponse, RemoteDisconnected

import pytest

import http_fetch
from http_fetch import FetchError, get, run_main

URL = "https://docs.aws.amazon.com/service/latest/reference.html"


def http(code: int, headers: dict[str, str] | None = None) -> urllib.error.HTTPError:
    return urllib.error.HTTPError(URL, code, "reason", headers or {}, None)


class Scripted:
    """An opener that answers each request in turn: a body, or an exception it raises."""

    def __init__(self, *answers):
        self.answers = list(answers)
        self.requests: list[str] = []

    def __call__(self, request, timeout):
        self.requests.append(request.full_url)
        answer = self.answers.pop(0)
        if isinstance(answer, BaseException):
            raise answer
        return io.BytesIO(answer)


def fetch(opener, sleeps: list[float]) -> bytes:
    return get(URL, open_url=opener, sleep=sleeps.append)


def test_a_busy_answer_is_asked_again_and_the_page_returned():
    opener, sleeps = Scripted(http(429), b"<html/>"), []
    assert fetch(opener, sleeps) == b"<html/>"
    assert opener.requests == [URL, URL]
    assert sleeps == [1.0]


def test_retry_after_is_honoured():
    opener, sleeps = Scripted(http(503, {"Retry-After": "7"}), b"ok"), []
    assert fetch(opener, sleeps) == b"ok"
    assert sleeps == [7.0]


def test_retry_after_is_capped():
    opener, sleeps = Scripted(http(503, {"Retry-After": "3600"}), b"ok"), []
    assert fetch(opener, sleeps) == b"ok"
    assert sleeps == [http_fetch.MAX_DELAY_SECONDS]


@pytest.mark.parametrize("value, waited", [
    ("Wed, 21 Oct 2015 07:28:00 GMT", 0.0),  # a date already past
    ("soon", 1.0),                           # unreadable: the doubling delay applies
])
def test_retry_after_as_a_date_or_an_unreadable_value(value, waited):
    opener, sleeps = Scripted(http(503, {"Retry-After": value}), b"ok"), []
    assert fetch(opener, sleeps) == b"ok"
    assert sleeps == [waited]


def test_a_retry_after_date_to_come_is_waited_for(monkeypatch):
    class Now(datetime):
        @classmethod
        def now(cls, tz=None):
            return cls(2023, 11, 14, 22, 13, 20, tzinfo=tz)

    monkeypatch.setattr(http_fetch, "datetime", Now)
    opener, sleeps = Scripted(http(503, {"Retry-After": "Tue, 14 Nov 2023 22:13:30 GMT"}), b"ok"), []
    assert fetch(opener, sleeps) == b"ok"
    assert sleeps == [10.0]


def test_the_wait_doubles_from_one_second_and_stops_at_the_cap():
    opener, sleeps = Scripted(http(503), http(503), http(429), http(503), b"ok"), []
    assert fetch(opener, sleeps) == b"ok"
    assert sleeps == [1.0, 2.0, 4.0, 8.0]
    assert http_fetch._delay(9, None) == http_fetch.MAX_DELAY_SECONDS


def test_a_404_is_not_retried():
    opener, sleeps = Scripted(http(404)), []
    with pytest.raises(FetchError) as failure:
        fetch(opener, sleeps)
    assert len(opener.requests) == 1
    assert sleeps == []
    assert failure.value.status == 404
    assert str(failure.value) == f"could not fetch {URL}: HTTP 404, which is not retried; the check could not run"


def test_five_busy_answers_fail_with_a_line_naming_the_url_and_status():
    opener, sleeps = Scripted(*[http(503)] * 5), []
    with pytest.raises(FetchError) as failure:
        fetch(opener, sleeps)
    assert len(opener.requests) == http_fetch.ATTEMPTS == 5
    assert sleeps == [1.0, 2.0, 4.0, 8.0]
    assert str(failure.value) == f"could not fetch {URL}: HTTP 503 after 5 attempts; the check could not run"


@pytest.mark.parametrize("failure", [
    urllib.error.URLError(ConnectionResetError(104, "Connection reset by peer")),
    ConnectionResetError(104, "Connection reset by peer"),
    RemoteDisconnected("Remote end closed connection without response"),
    urllib.error.URLError(ConnectionRefusedError(111, "Connection refused")),
    urllib.error.URLError(BrokenPipeError(32, "Broken pipe")),
    ConnectionAbortedError(103, "Software caused connection abort"),
    urllib.error.URLError(TimeoutError("timed out")),
    TimeoutError("timed out"),
    urllib.error.URLError(socket.timeout("timed out")),
])
def test_a_refused_broken_or_timed_out_connection_is_asked_again(failure):
    opener, sleeps = Scripted(failure, b"ok"), []
    assert fetch(opener, sleeps) == b"ok"
    assert sleeps == [1.0]


def test_a_connection_reset_while_the_page_is_read_is_asked_again():
    class Reset(io.BytesIO):
        def read(self, *args):
            raise ConnectionResetError(104, "Connection reset by peer")

    responses, sleeps = [Reset(), io.BytesIO(b"ok")], []
    assert get(URL, open_url=lambda request, timeout: responses.pop(0), sleep=sleeps.append) == b"ok"
    assert sleeps == [1.0]


def cut_short() -> HTTPResponse:
    """What http.client reads from a server that announces eight bytes, sends three and closes the connection."""
    class Connection:
        def makefile(self, *args):
            return io.BytesIO(b"HTTP/1.1 200 OK\r\nContent-Length: 8\r\n\r\nthe")

    response = HTTPResponse(Connection())
    response.begin()
    return response


def test_a_page_that_is_cut_short_is_asked_again():
    answers, sleeps = [cut_short(), io.BytesIO(b"the page")], []
    assert get(URL, open_url=lambda request, timeout: answers.pop(0), sleep=sleeps.append) == b"the page"
    assert sleeps == [1.0]


def test_a_page_that_is_cut_short_every_time_ends_the_run_with_status_2(capsys):
    sleeps: list[float] = []
    assert run_main(lambda: len(get(URL, open_url=lambda request, timeout: cut_short(), sleep=sleeps.append))) == 2
    assert sleeps == [1.0, 2.0, 4.0, 8.0]
    assert capsys.readouterr().err == (f"error: could not fetch {URL}: IncompleteRead(3 bytes read, 5 more expected) "
                                       "after 5 attempts; the check could not run\n")


def test_other_connection_failures_fail_at_once():
    unknown_host = urllib.error.URLError(socket.gaierror(-2, "Name or service not known"))
    opener, sleeps = Scripted(unknown_host), []
    with pytest.raises(FetchError) as failure:
        fetch(opener, sleeps)
    assert len(opener.requests) == 1
    assert sleeps == []
    assert str(failure.value).startswith(f"could not fetch {URL}: ")
    assert str(failure.value).endswith("; the check could not run")


@pytest.mark.parametrize("code", [400, 401, 405])
def test_other_statuses_fail_at_once(code):
    opener, sleeps = Scripted(http(code), b"ok"), []
    with pytest.raises(FetchError) as failure:
        fetch(opener, sleeps)
    assert len(opener.requests) == 1
    assert sleeps == []
    assert failure.value.status == code


@pytest.mark.parametrize("code", [500, 502, 504])
def test_temporary_server_errors_are_asked_again(code):
    opener, sleeps = Scripted(http(code), b"ok"), []
    assert fetch(opener, sleeps) == b"ok"
    assert sleeps == [1.0]


@pytest.mark.parametrize("host", ["docs.aws.amazon.com", "servicereference.us-east-1.amazonaws.com"])
def test_a_403_from_an_aws_reference_host_is_asked_again(host):
    opener, sleeps = Scripted(http(403), b"ok"), []
    assert get(f"https://{host}/page.html", open_url=opener, sleep=sleeps.append) == b"ok"
    assert sleeps == [1.0]


def test_a_403_from_an_aws_reference_host_fails_after_five_tries_with_the_line():
    url = "https://servicereference.us-east-1.amazonaws.com/v1/svc/svc.json"
    opener, sleeps = Scripted(*[http(403)] * 5), []
    with pytest.raises(FetchError) as failure:
        get(url, open_url=opener, sleep=sleeps.append)
    assert len(opener.requests) == 5
    assert str(failure.value) == f"could not fetch {url}: HTTP 403 after 5 attempts; the check could not run"


@pytest.mark.parametrize("url", [
    "https://api.github.com/repos/aws/api-models-aws/commits/main",
    "https://docs.aws.amazon.com.example.test/page.html",  # a look-alike host is no reference host
    "https://raw.githubusercontent.com/aws/api-models-aws/main/README.md",
])
def test_a_403_from_any_other_host_is_a_verdict_and_fails_at_once(url):
    opener, sleeps = Scripted(http(403), b"ok"), []
    with pytest.raises(FetchError) as failure:
        get(url, open_url=opener, sleep=sleeps.append)
    assert len(opener.requests) == 1
    assert sleeps == []
    assert failure.value.status == 403


def test_a_failed_fetch_ends_the_run_with_one_line_and_status_2_not_a_traceback(capsys):
    opener, sleeps = Scripted(*[http(503)] * 5), []

    def main() -> int:
        fetch(opener, sleeps)
        print("matches")  # reached only if the fetch gave a page
        return 0

    assert run_main(main) == 2
    captured = capsys.readouterr()
    assert captured.out == ""
    assert captured.err == f"error: could not fetch {URL}: HTTP 503 after 5 attempts; the check could not run\n"


def test_a_failed_fetch_never_reads_as_a_match_in_a_verify_run(capsys):
    # A fetcher's --verify prints "matches" only after every page reads; one that cannot read exits non-zero.
    from fetch_s3_required_actions import main

    opener = Scripted(*[http(503)] * 5)
    status = run_main(lambda: main(["--verify"], fetch=lambda url: get(url, open_url=opener, sleep=lambda s: None)
                                   .decode("utf-8")))
    captured = capsys.readouterr()
    assert status == 2
    assert "matches" not in captured.out
    assert captured.err.count("\n") == 1 and "could not fetch" in captured.err


def test_a_page_is_asked_for_once_by_the_checks_that_share_a_directory(monkeypatch, tmp_path):
    monkeypatch.setenv(http_fetch.PAGES_VARIABLE, str(tmp_path / "pages"))
    opener = Scripted(b"the page", b"as JSON", b"another")

    assert [get(URL, open_url=opener) for _ in range(2)] == [b"the page"] * 2
    # Another request for it may be answered otherwise.
    assert get(URL, headers={"Accept": "application/json"}, open_url=opener) == b"as JSON"
    assert get(URL + "2", open_url=opener) == b"another"
    assert opener.requests == [URL, URL, URL + "2"]
    assert len(list((tmp_path / "pages").iterdir())) == 3


def test_a_page_that_cannot_be_read_is_not_kept(monkeypatch, tmp_path):
    monkeypatch.setenv(http_fetch.PAGES_VARIABLE, str(tmp_path))
    opener = Scripted(http(404), b"the page")

    with pytest.raises(FetchError):
        get(URL, open_url=opener)
    assert get(URL, open_url=opener) == b"the page"
    assert opener.requests == [URL, URL]


def test_each_page_is_asked_for_when_no_directory_is_named(monkeypatch):
    monkeypatch.delenv(http_fetch.PAGES_VARIABLE, raising=False)
    opener = Scripted(b"before", b"after")

    assert [get(URL, open_url=opener) for _ in range(2)] == [b"before", b"after"]
    assert opener.requests == [URL, URL]


def test_a_request_to_github_carries_the_token_where_it_is_set_and_no_other_does(monkeypatch):
    seen = []

    def opener(request, timeout):
        seen.append((request.full_url, request.get_header("Authorization"),
                     request.unredirected_hdrs.get("Authorization")))
        return io.BytesIO(b"the page")

    monkeypatch.delenv(http_fetch.PAGES_VARIABLE, raising=False)
    monkeypatch.setenv(http_fetch.GITHUB_TOKEN_VARIABLE, "job-token")
    for url in ("https://api.github.com/repos/aws/aws-emulator/contents/x",
                "https://raw.githubusercontent.com/aws/aws-emulator/main/x",
                "https://codeload.github.com/aws/api-models-aws/tar.gz/refs/heads/main",
                "http://api.github.com/repos/aws/x", "https://docs.aws.amazon.com/x.html",
                "https://api.github.com.pages.test/x"):
        get(url, open_url=opener)
    get("https://api.github.com/x", headers={"Authorization": "Bearer mine"}, open_url=opener)
    monkeypatch.setenv(http_fetch.GITHUB_TOKEN_VARIABLE, "")
    get("https://api.github.com/y", open_url=opener)
    monkeypatch.delenv(http_fetch.GITHUB_TOKEN_VARIABLE)
    get("https://api.github.com/z", open_url=opener)

    # GitHub's hosts alone, over HTTPS, get the token, and none follows a redirect to another host.
    assert seen == [
        ("https://api.github.com/repos/aws/aws-emulator/contents/x", "Bearer job-token", "Bearer job-token"),
        ("https://raw.githubusercontent.com/aws/aws-emulator/main/x", "Bearer job-token", "Bearer job-token"),
        ("https://codeload.github.com/aws/api-models-aws/tar.gz/refs/heads/main", "Bearer job-token",
         "Bearer job-token"),
        ("http://api.github.com/repos/aws/x", None, None),
        ("https://docs.aws.amazon.com/x.html", None, None),
        ("https://api.github.com.pages.test/x", None, None),
        ("https://api.github.com/x", "Bearer mine", None),
        ("https://api.github.com/y", None, None),
        ("https://api.github.com/z", None, None)]


def test_a_redirect_is_followed_without_the_token():
    request = urllib.request.Request("https://api.github.com/x", headers={"User-Agent": "floci-tools"})
    request.add_unredirected_header("Authorization", "Bearer job-token")

    followed = urllib.request.HTTPRedirectHandler().redirect_request(
        request, None, 302, "Found", {}, "https://objects.example.test/archive")

    assert followed.get_header("User-agent") == "floci-tools"
    assert not followed.has_header("Authorization")


def test_every_try_carries_the_headers_given():
    sent = []

    def opener(request, timeout):
        sent.append((request.get_header("User-agent"), request.get_header("Accept"), timeout))
        if len(sent) == 1:
            raise http(429)
        return io.BytesIO(b"{}")

    get(URL, headers={"User-Agent": "floci-test", "Accept": "application/json"}, timeout=30, open_url=opener,
        sleep=lambda seconds: None)
    assert sent == [("floci-test", "application/json", 30)] * 2


class Clock:
    """A fake clock: `sleep` and the answers of `Hanging` move it, and `clock()` reads it."""

    def __init__(self):
        self.now = 0.0
        self.sleeps: list[float] = []
        self.timeouts: list[float] = []

    def __call__(self) -> float:
        return self.now

    def sleep(self, seconds: float) -> None:
        self.sleeps.append(seconds)
        self.now += seconds


class Hanging:
    """An opener whose server holds each request for as long as the timeout allows, then times out."""

    def __init__(self, clock: Clock):
        self.clock = clock

    def __call__(self, request, timeout):
        self.clock.timeouts.append(timeout)
        self.clock.now += timeout
        raise TimeoutError("timed out")


def test_a_hanging_server_gives_up_within_120_seconds_waits_included():
    clock = Clock()
    with pytest.raises(FetchError) as failure:
        get(URL, open_url=Hanging(clock), sleep=clock.sleep, clock=clock)
    # Two tries: the first holds 60 seconds, a wait of one second, then the second is cut to the 59 left.
    assert clock.timeouts == [60, 59]
    assert clock.sleeps == [1.0]
    assert clock.now == 120.0
    assert str(failure.value) == (f"could not fetch {URL}: timed out after 2 attempts in 120 seconds; "
                                  f"the check could not run")


def test_busy_answers_stop_at_the_budget():
    clock = Clock()
    opener = Scripted(*[http(503, {"Retry-After": "30"})] * 5)
    with pytest.raises(FetchError) as failure:
        get(URL, open_url=opener, sleep=clock.sleep, clock=clock)
    # Four tries at 0, 30, 60 and 90 seconds; the last wait takes the budget to its 120 seconds, and no fifth is made.
    assert len(opener.requests) == 4
    assert clock.sleeps == [30.0, 30.0, 30.0, 30.0]
    assert clock.now == 120.0
    assert str(failure.value) == (f"could not fetch {URL}: HTTP 503 after 4 attempts in 120 seconds; "
                                  f"the check could not run")


def test_a_fetch_that_fits_the_budget_is_not_cut_short():
    clock = Clock()
    opener = Scripted(http(503), http(503), http(503), http(503), b"ok")
    assert get(URL, open_url=opener, sleep=clock.sleep, clock=clock) == b"ok"
    assert clock.sleeps == [1.0, 2.0, 4.0, 8.0]


def test_a_redirect_that_is_not_followed_carries_its_location():
    redirect = urllib.error.HTTPError(URL, 302, "Found", {"Location": "https://docs.aws.amazon.com/elsewhere/"}, None)
    with pytest.raises(FetchError) as failure:
        get(URL, open_url=Scripted(redirect), sleep=lambda seconds: None)
    assert failure.value.status == 302
    assert failure.value.location == "https://docs.aws.amazon.com/elsewhere/"
