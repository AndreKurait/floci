#!/usr/bin/env python3
"""Vendor what Amazon API Gateway's pages say of the actions an operation needs beside the one its route's method
names into tools/aws/sources/apigateway-authorization.json, a source of the authorized-actions and tag-on-create
tables.

AWS's Service Reference lists, for an API Gateway operation, the action of each method its routes use beside actions
AWS checks only when the request carries what they guard, and botocore gives the requests, but neither says which
member each such action guards. The pages do:

- The Service Authorization Reference describes every action of the namespace, for each of its two pages (the REST
  APIs' management and the HTTP and WebSocket APIs'):

      AddCertificateToDomain: Grants permission to add certificates for mutual TLS authentication to a domain
      name. This is an additional authorization control for managing the DomainName resource due to the sensitive
      nature of mTLS
      https://docs.aws.amazon.com/service-authorization/latest/reference/list_apigateway.html
      https://docs.aws.amazon.com/service-authorization/latest/reference/list_apigatewayv2.html

- The developer guide names the action updating a resource's tags needs beside the tags' own:

      To update the tags for a resource, the user must have PATCH permissions for that resource.
      https://docs.aws.amazon.com/apigateway/latest/developerguide/apigateway-tagging-iam-policy.html

- Its OpenAPI extensions name the one an imported definition gives a REST API's resource policy in, as its example
  gives it, a key of the definition:

      x-amazon-apigateway-policy: Specifies a resource policy for a REST API.
      https://docs.aws.amazon.com/apigateway/latest/developerguide/openapi-extensions-policy.html

- Its pages on mutual TLS show the request that turns it off, for each of the two APIs: one giving the truststore an
  empty value:

      The following update-domain-name disables mutual TLS:
      aws apigateway update-domain-name [...]
        --patch-operations op='replace',path='/mutualTlsAuthentication/truststoreUri',value=''
      https://docs.aws.amazon.com/apigateway/latest/developerguide/rest-api-mutual-tls.html

      To disable mutual TLS for a custom domain name, remove the truststore from your custom domain name, as shown in
      the following command.
      aws apigatewayv2 update-domain-name [...] --mutual-tls-authentication TruststoreUri=''
      https://docs.aws.amazon.com/apigateway/latest/developerguide/http-api-mutual-tls.html

This script copies each description, sentence and command as it stands, every action of both pages included, with the
page it is on. Nothing in the output is written by hand; regen_iam_authorized_actions.py and regen_iam_tag_on_create.py read
it.

Run from anywhere in the repo:
    python3 tools/aws/fetch_apigateway_authorization.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_apigateway_authorization.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import argparse
import html
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import http_fetch

REFERENCE = "https://docs.aws.amazon.com/service-authorization/latest/reference/"
GUIDE = "https://docs.aws.amazon.com/apigateway/latest/developerguide/"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/apigateway-authorization.json"

# The namespace's two pages of the Service Authorization Reference, each by the SDK client its actions are listed for.
ACTION_PAGES = (
    {"model": "apigateway", "page": REFERENCE + "list_apigateway.html"},
    {"model": "apigatewayv2", "page": REFERENCE + "list_apigatewayv2.html"},
)
TAGGING_PAGE = GUIDE + "apigateway-tagging-iam-policy.html"
POLICY_PAGE = GUIDE + "openapi-extensions-policy.html"
MUTUAL_TLS_PAGES = (GUIDE + "rest-api-mutual-tls.html", GUIDE + "http-api-mutual-tls.html")

# An action's row of a reference page's actions table: its anchor, then its description's cell.
ACTION_RE = re.compile(r'<span id="(?P<prefix>list_[a-z0-9]+)-action-(?P<action>[A-Za-z0-9]+)"></span>.*?</td>\s*'
                       r'<td[^>]*>(?P<description>.*?)</td>', re.S)
TAGGING_RE = re.compile(r"To update the tags for a resource, the user must have (?P<action>[A-Z]+) permissions for "
                        r"that resource\.")
POLICY_RE = re.compile(r'<h1[^>]*>(?P<extension>x-amazon-apigateway-[a-z-]+)</h1>.*?<p>(?P<description>.*?)</p>',
                       re.S)
# The example's first key, which is the extension where the definition holds it as a key of its own.
EXAMPLE_RE = re.compile(r"<pre[^>]*>(?P<example>.*?)</pre>", re.S)
# The section of a page on turning mutual TLS off: its first paragraph and the command it shows.
DISABLING_RE = re.compile(r'<h2 id="[a-z-]+-mutual-tls-disable">.*?<p>(?P<sentence>.*?)</p>.*?'
                          r"<pre[^>]*>(?P<command>.*?)</pre>", re.S)
COMMAND_RE = re.compile(r"aws (?P<model>[a-z0-9]+) (?P<command>[a-z-]+) ")
# What the command gives an empty value: what a patch operation's path names, or a member of an option's structure.
EMPTY_PATCH_RE = re.compile(r"--patch-operations op='(?P<op>[a-z]+)',path='(?P<path>/[A-Za-z/]+)',value=''$")
EMPTY_OPTION_RE = re.compile(r"--(?P<option>[a-z-]+) (?P<member>[A-Za-z]+)=''$")


def text(fragment: str) -> str:
    """A fragment of a page as text, spaces collapsed."""
    return re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", fragment))).strip()


def main_text(page: str) -> str:
    """A page's main column as text."""
    start = page.find('id="main-col-body"')
    return text(page[start:] if start >= 0 else page)


def read_actions(entry: dict, page: str) -> list[dict]:
    """Every action the page's actions table lists, with its description."""
    prefix = "list_" + entry["page"].rsplit("/list_", 1)[1].removesuffix(".html")
    found = [{"model": entry["model"], "page": entry["page"], "action": match.group("action"),
              "description": text(match.group("description"))}
             for match in ACTION_RE.finditer(page) if match.group("prefix") == prefix]
    if not found or any(not action["description"] for action in found):
        raise ValueError(f"{entry['page']} lists no action with its description: its layout changed")
    if len({action["action"] for action in found}) != len(found):
        raise ValueError(f"{entry['page']} lists an action twice: its layout changed")
    return sorted(found, key=lambda action: action["action"])


def read_tagging(page: str) -> dict:
    match = TAGGING_RE.search(main_text(page))
    if match is None:
        raise ValueError(f"{TAGGING_PAGE} no longer names the action updating a resource's tags needs")
    return {"page": TAGGING_PAGE, "action": match.group("action"), "sentence": match.group(0)}


def read_policy(page: str) -> dict:
    start = page.find('id="main-col-body"')
    match = POLICY_RE.search(page[start:] if start >= 0 else page)
    if match is None:
        raise ValueError(f"{POLICY_PAGE} no longer names the extension of a REST API's resource policy")
    example = EXAMPLE_RE.search(page[match.end():])
    key = re.match(r'\s*"(?P<key>[^"]+)"\s*:', text(example.group("example"))) if example else None
    if key is None or key.group("key") != match.group("extension"):
        raise ValueError(f"{POLICY_PAGE} no longer gives {match.group('extension')} as a key of the definition")
    return {"page": POLICY_PAGE, "extension": match.group("extension"),
            "description": text(match.group("description")), "example": key.group(0).strip()}


def read_disabling(url: str, page: str) -> dict:
    """The command a page on mutual TLS turns it off with, and what that gives an empty value."""
    match = DISABLING_RE.search(page)
    command = text(match.group("command")) if match else ""
    called = COMMAND_RE.match(command)
    patch, option = EMPTY_PATCH_RE.search(command), EMPTY_OPTION_RE.search(command)
    if called is None or (patch is None) == (option is None):
        raise ValueError(f"{url} no longer shows a command that disables mutual TLS with an empty value")
    return {"model": called.group("model"), "page": url, "command": called.group("command"),
            "sentence": text(match.group("sentence")), **(patch or option).groupdict()}


def build(fetch) -> dict:
    return {
        "_source": {
            "pages": sorted({entry["page"] for entry in ACTION_PAGES} | {TAGGING_PAGE, POLICY_PAGE, *MUTUAL_TLS_PAGES}),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each description and sentence copied as it stands from the Service Authorization Reference and "
                    "the API Gateway developer guide: every action of the namespace's two pages, the action updating "
                    "a resource's tags needs, the OpenAPI extension giving a REST API's resource policy, and the command "
                    "of each page on mutual TLS that turns it off.",
        },
        "actions": [action for entry in ACTION_PAGES for action in read_actions(entry, fetch(entry["page"]))],
        "tagging": read_tagging(fetch(TAGGING_PAGE)),
        "policy": read_policy(fetch(POLICY_PAGE)),
        "disabling": [read_disabling(url, fetch(url)) for url in MUTUAL_TLS_PAGES],
    }


def fetch_url(url: str) -> str:
    return http_fetch.get(url, headers={"User-Agent": "floci-tools"}, timeout=60).decode("utf-8")


def fetch_all(fetch=fetch_url) -> tuple:
    """The pages, each fetched once."""
    cache: dict[str, str] = {}

    def cached(url: str) -> str:
        if url not in cache:
            cache[url] = fetch(url)
        return cache[url]

    build(cached)
    return (cache,)


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    built = build(lambda url: pages[url])
    return any(vendored.get(key) != built[key] for key in built if key != "_source")


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the pages")
    args = parser.parse_args(argv)
    try:
        (pages,) = fetch_all(fetch)
    except OSError as e:
        print(f"error: could not read the Amazon API Gateway documentation ({e})", file=sys.stderr)
        return 2
    if args.verify:
        vendored = json.loads(OUTPUT.read_text(encoding="utf-8"))
        if stale(vendored, pages):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the API Gateway documentation does: "
                  f"run tools/aws/fetch_apigateway_authorization.py and then make iam-authorized-actions-sync",
                  file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the API Gateway documentation")
        return 0
    built = build(lambda url: pages[url])
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['actions'])} actions)")
    return 0


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
