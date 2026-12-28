#!/usr/bin/env python3
"""Vendor the routes of the HTTP ingestion endpoints of Amazon CloudWatch Logs, with where each names its log group and
log stream and what sending to it needs, into tools/aws/sources/logs-http-endpoints.json, a source of the REST routes,
the request resources and the operations taking a bearer token IAM reads.

No botocore model has these routes: the user guide's page on them gives them, and this script copies from it:

- the table of the endpoints, each with its path and a link to its own page, whose example request gives the method and
  the endpoint prefix:

      curl -X POST "https://logs.<region>.amazonaws.com/ingest/bulk?logGroup=MyLogGroup&logStream=MyStream"

- the headers and query parameters naming the log group and the log stream, and which endpoints take the parameters:

      Provided via headers: x-aws-log-group and x-aws-log-stream

      Query parameters ?logGroup=<name>&logStream=<name> are also supported on all endpoints except OTLP.

- that every endpoint takes a bearer token, and the permissions a request with one needs:

      Requires the logs:PutLogEvents and logs:CallWithBearerToken IAM permissions.

      https://docs.aws.amazon.com/AmazonCloudWatch/latest/logs/CWL_HTTP_Endpoints.html

The page on setting bearer tokens up says what each of the two is for ("logs:PutLogEvents - Send log events to
CloudWatch Logs"), so the routes are authorized as the one that sends:

      https://docs.aws.amazon.com/AmazonCloudWatch/latest/logs/CWL_HTTP_Endpoints_BearerTokenAuth.html

An endpoint whose page gives another path than the table, whose comparison column and example disagree on the query
parameters, or a sentence in other words is refused, so a reworded page fails rather than leaving a route unchecked or
checked on another log stream than its request names. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_logs_http_endpoints.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_logs_http_endpoints.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import http_fetch
import vendored_sources
from fetch_bedrock_guardrail_conditions import inline
from fetch_bedrock_managed_agents_routes import tables
from fetch_bedrock_reranking_permissions import CELL_RE, ITEM_RE, ROW_RE, TABLE_RE
from fetch_bedrock_responses_routes import one, page_sentences
from fetch_eks_conditions import fetch_url

GUIDE = "https://docs.aws.amazon.com/AmazonCloudWatch/latest/logs/"
PAGE = GUIDE + "CWL_HTTP_Endpoints.html"
SETUP = GUIDE + "CWL_HTTP_Endpoints_BearerTokenAuth.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
OUTPUT = REPO_ROOT / "tools/aws/sources/logs-http-endpoints.json"
# What --verify compares, the file's date aside.
FIELDS = ("endpoint", "members", "bearerToken", "authorized")

HEADING = ["Endpoint", "Path", "Content-Type", "Format"]
LINK_RE = re.compile(r'<td[^>]*><a href="\./(?P<page>[A-Za-z0-9_]+\.html)">(?P<name>[^<]+)</a></td>')
PATH_RE = re.compile(r"(?:/[a-z0-9]+)+")
ACTION = r"[a-z][a-z0-9-]*:[A-Z][A-Za-z]+"
EXAMPLE_RE = re.compile(r'curl -X (?P<method>[A-Z]+) "https://(?P<prefix>[a-z][a-z0-9-]*)\.<region>\.amazonaws\.com'
                        r'(?P<path>(?:/[a-z0-9]+)+)(?:\?(?P<query>[^"]*))?"')
HEADERS_RE = re.compile(r"^Provided via headers: (?P<group>x-[a-z-]+) and (?P<stream>x-[a-z-]+)$")
QUERY_RE = re.compile(r"^Query parameters \?(?P<group>[A-Za-z]+)=<name>&(?P<stream>[A-Za-z]+)=<name> are also supported "
                      r"on all endpoints except OTLP\.$")
EITHER = "You cannot use both query parameters and headers for the same parameter."
REQUIRED = "Both log group and log stream are required."
BOTH = "All endpoints support both SigV4 and bearer token authentication:"
NEEDS_RE = re.compile(rf"Requires the (?P<first>{ACTION}) and (?P<second>{ACTION}) IAM permissions\.")
SENDS_RE = re.compile(rf"^(?P<action>{ACTION}) – Send log events to CloudWatch Logs$")
USES_RE = re.compile(rf"^(?P<action>{ACTION}) – Authenticate using bearer token$")
# The comparison's rows read here, by their feature, and what the one on query parameters says of an endpoint.
PATH_ROW = "Path"
QUERY_ROW = "Query parameter support"
QUERY_TAKEN = {"Yes": True, "No (headers only)": False}


def items(page: str) -> list[str]:
    """Each list item of the page as text."""
    return [inline(item) for item in ITEM_RE.findall(page)]


def listed(page: str) -> list[dict]:
    """Each endpoint of the page's table with its path and the page its name links to."""
    rows = tables(page, HEADING)
    if len(rows) != 1 or not rows[0]:
        raise ValueError(f"{PAGE} gives {len(rows)} tables of endpoints, not one: its layout changed")
    links = {inline(link.group("name")): GUIDE + link.group("page") for link in LINK_RE.finditer(page)}
    endpoints = []
    for name, path, *_ in rows[0]:
        if name not in links or PATH_RE.fullmatch(path) is None:
            raise ValueError(f"{PAGE} gives the endpoint '{name}' the path '{path}', which this script does not read, "
                             f"or no page: its layout changed")
        endpoints.append({"name": name, "path": path, "page": links[name]})
    return endpoints


def compared(page: str, names: list[str]) -> dict[str, dict[str, str]]:
    """The rows of the page's comparison of the endpoints, by the feature each compares and the endpoint's name."""
    found = []
    for table in TABLE_RE.findall(page):
        heading, *rows = [[inline(cell) for cell in CELL_RE.findall(row)] for row in ROW_RE.findall(table)] or [[]]
        if heading[:1] == ["Feature"] and sorted(heading[1:]) == sorted(names):
            found.append({row[0]: dict(zip(heading[1:], row[1:])) for row in rows})
    if len(found) != 1 or not {PATH_ROW, QUERY_ROW} <= found[0].keys():
        raise ValueError(f"{PAGE} no longer compares the paths and query parameters of {names}: its layout changed")
    return found[0]


def example(page: str, url: str) -> re.Match:
    """The one request the endpoint's own page gives as an example."""
    return one(list(EXAMPLE_RE.finditer(inline(page))), "example requests", url)


def members(said: list[str]) -> list[dict]:
    """The log group and the log stream a request names, each with the header and the query parameter naming it."""
    headers = one([match for item in said if (match := HEADERS_RE.match(item))], "lists of headers", PAGE)
    query = one([match for item in said if (match := QUERY_RE.match(item))], "lists of query parameters", PAGE)
    for sentence in (EITHER, REQUIRED):
        if sentence not in said:
            raise ValueError(f"{PAGE} no longer says '{sentence}': its wording changed")
    return [{"names": "log group", "header": headers.group("group"), "query": query.group("group")},
            {"names": "log stream", "header": headers.group("stream"), "query": query.group("stream")}]


def permissions(page: str, setup: str) -> tuple[str, dict]:
    """The action sending log events needs, and the one a bearer token needs beside it with the page's sentence."""
    if BOTH not in page_sentences(page):
        raise ValueError(f"{PAGE} no longer says '{BOTH}': its wording changed")
    needs = one(list(NEEDS_RE.finditer(" ".join(items(page)))), "lists of permissions", PAGE)
    said = items(setup)
    sends = one([match for item in said if (match := SENDS_RE.match(item))], "permissions to send", SETUP)
    uses = one([match for item in said if (match := USES_RE.match(item))], "permissions to use a token", SETUP)
    if sorted(needs.groups()) != sorted((sends.group("action"), uses.group("action"))):
        raise ValueError(f"{PAGE} needs {needs.groups()} for a request with a bearer token, {SETUP} "
                         f"{sends.group('action')} and {uses.group('action')}")
    return sends.group("action"), {"sentence": needs.group(0), "action": uses.group("action")}


def build(fetch) -> dict:
    page, setup = fetch(PAGE), fetch(SETUP)
    endpoints = listed(page)
    features = compared(page, [endpoint["name"] for endpoint in endpoints])
    named = members(items(page))
    routes, prefixes = [], set()
    for endpoint in endpoints:
        name, path = endpoint["name"], endpoint["path"]
        shown = example(fetch(endpoint["page"]), endpoint["page"])
        taken = QUERY_TAKEN.get(features[QUERY_ROW][name])
        parameters = re.findall(r"(?:^|&)([A-Za-z]+)=", shown.group("query") or "")
        if shown.group("path") != path or features[PATH_ROW][name] != path or taken is None \
                or parameters != ([member["query"] for member in named] if taken else []):
            raise ValueError(f"{endpoint['page']} gives '{shown.group(0)}' as its example, {PAGE} {name} the path "
                             f"{path} and query parameters '{features[QUERY_ROW][name]}'")
        prefixes.add(shown.group("prefix"))
        routes.append({"name": name, "page": endpoint["page"], "method": shown.group("method"), "path": path,
                       "query": taken})
    if len(prefixes) != 1:
        raise ValueError(f"the pages of the endpoints give the endpoint prefixes {sorted(prefixes)}, not one")
    action, token = permissions(page, setup)
    return {
        "_source": {
            "page": PAGE,
            "also": [SETUP, *(endpoint["page"] for endpoint in endpoints)],
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The endpoint prefix of the HTTP ingestion endpoints' example requests; the header and the query "
                    "parameter naming the log group and the log stream; the permission a bearer token needs beside the "
                    "one to send, with the page's sentence; and each endpoint of the page's table with its page, the "
                    "method and path of its example, and whether it takes the query parameters.",
        },
        "endpoint": {"endpointPrefix": prefixes.pop(), "path": ""},
        "members": named,
        "bearerToken": token,
        "authorized": {"apis": [{"name": "HTTP ingestion endpoints", "page": PAGE, "action": action,
                                 "routes": routes}]},
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """The pages, by URL: the page on the endpoints, the one on bearer tokens, and each endpoint's own."""
    page = fetch(PAGE)
    return {PAGE: page, SETUP: fetch(SETUP), **{endpoint["page"]: fetch(endpoint["page"]) for endpoint in listed(page)}}


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, fetch_all, FIELDS, fetch, build,
                                "the CloudWatch Logs user guide", "documented-routes-sync",
                                lambda built: f"{len(built['authorized']['apis'][0]['routes'])} routes")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
