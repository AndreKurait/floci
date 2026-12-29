#!/usr/bin/env python3
"""Vendor the Service Authorization Reference's description of each action the Service Reference marks as only tagging
into tools/aws/sources/service-authorization-tagging-actions.json, a source of the tagging API action table.

The Service Reference marks an action that only tags or untags a resource (`IsTaggingOnly`) without saying which of the
two it does. The Service Authorization Reference's page of the service says it, in the Description of the action in
its actions table:

    - **   [UntagStream](https://docs.aws.amazon.com/kinesisvideostreams/latest/dg/API_UntagStream.html)  **
      - **Description:** Grants permission to remove one or more tags from your Kinesis video streams

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_kinesis-video-streams.md

This script reads, for each namespace Floci serves (`served_namespaces`) that the request resources table gives ARN
formats for (`arnFormats` in src/main/resources/aws/iam-request-resources.json), its tagging-only actions from the namespace's Service Reference
document, and the namespace's pages from the reference's table of contents, which names each page with its service
prefix ("Amazon Kinesis Video Streams (kinesisvideo)"). It copies each tagging-only action's Description, as it stands,
from every page of the namespace that lists it. A namespace may have several pages (Elastic Load Balancing and its V2),
a page need not be named for its prefix (list_kinesis-video-streams), and a page lists its actions either one by one or
in a table, whose second column is the description; a description may share its line with the action's first resource
type, which is not copied. Each page must say it is the namespace's ("(service prefix: `kinesisvideo`)"), every line of
its actions tables must be laid out in one of those ways, and every tagging-only action must be described by a page of
its namespace, or the fetch is refused, so a reworded page fails rather than leaving an action unread. The pages that
are irregular, named otherwise than list_<prefix>, one of several of their namespace, or laid out as a table, are named
in what this script prints. The tagging API action generator reads the side each action is a candidate for from the
verbs its description starts with.

From the same Service Reference documents it copies, as `requestKeys`, the request-tag keys (`aws:RequestTag/${TagKey}`,
`aws:TagKeys`) each action the tagging API action table may name lists, none among them: every tagging-only action,
every action tools/aws/sources/tagging-api-permissions.json or tools/aws/sources/tagging-api-exceptions.json says a type
also needs, and every action of a namespace authorized by HTTP method; those each resource type lists, for the types
listing any; and those only the action's row for a type lists, as Kinesis' do, and neither of the two. The generator's
offline check derives every entry's `requestKeys` from them.

Run from anywhere in the repo:
    python3 tools/aws/fetch_service_authorization_tagging.py           # rewrite the vendored file
    python3 tools/aws/fetch_service_authorization_tagging.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import json
import re
import sys
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from pathlib import Path

import http_fetch
import vendored_sources
from fetch_eks_conditions import fetch_url
from served_namespaces import served_namespaces

REFERENCE = "https://docs.aws.amazon.com/service-authorization/latest/reference/"
CONTENTS = REFERENCE + "reference_policies_actions-resources-contextkeys.md"
PAGE = REFERENCE + "{page}.md"
SERVICE = "https://servicereference.us-east-1.amazonaws.com/v1/{namespace}/{namespace}.json"
REPO_ROOT = Path(__file__).resolve().parents[2]
REQUEST_RESOURCES = REPO_ROOT / "src/main/resources/aws/iam-request-resources.json"
# The vendored sources naming the actions a type also needs, whose request-tag keys this file holds too.
PERMISSIONS = REPO_ROOT / "tools/aws/sources/tagging-api-permissions.json"
EXCEPTIONS = REPO_ROOT / "tools/aws/sources/tagging-api-exceptions.json"
OUTPUT = REPO_ROOT / "tools/aws/sources/service-authorization-tagging-actions.json"
# What --verify compares, the file's date aside.
FIELDS = ("pages", "actions", "requestKeys")
# The condition keys of a request's tags, in the order the tagging API action table lists them.
REQUEST_TAG_KEYS = ("aws:RequestTag/${TagKey}", "aws:TagKeys")
URL_ENCODED_ARN = "${UrlEncodedResourceARN}"
WORKERS = 8

# A page as the table of contents lists it: its service's name, its service prefix and its file.
CONTENTS_RE = re.compile(r"^\+ \[(?P<service>[^\]]+) \((?P<prefix>[a-z0-9-]+)\)\]\((?P<page>list_[a-z0-9-]+)\.md\)$",
                         re.M)
PREFIX_RE = re.compile(r"^.+ \(service prefix: `(?P<prefix>[a-z0-9-]+)`\) provides the following service-specific ",
                       re.M)
SECTION_RE = re.compile(r"^## (?P<kind>Actions defined by|Permission-only actions for) .+$", re.M)
HEADING_RE = re.compile(r"^## ", re.M)
NAME = r"(?:\[(?P<linked>[A-Za-z0-9]+)\]\([^)\s]+\)|(?P<bare>[A-Za-z0-9]+))"
ITEM_RE = re.compile(rf"^- \*\*\s+{NAME}\s+\*\*$")
DESCRIPTION_RE = re.compile(r"^  - \*\*Description:\*\* (?P<description>.+?)"
                            r"(?P<inline> / \*\*Resource types \(\\\*required\):\*\* .*)?$")
# The lines of an action listed one by one that follow its description, among them the scenarios CloudWatch gives an
# action, each a further description of a scenario's name, which are not copied.
FIELD_RE = re.compile(r"^  - \*\*(?:Resource types \(\\\*required\)|Condition keys|Dependent actions|Access level)"
                      r":\*\*")
SCENARIO_RE = re.compile(r"^  - \*\*Description:\*\* \*\*SCENARIO: \*\*[A-Za-z0-9-]+ / \*\*Resource types ")
TABLE_HEADER = "| Actions | Description | Resource types (\\*required) | Condition keys | Access level |"
TABLE_DIVIDER = "| --- | --- | --- | --- | --- |"
ROW_RE = re.compile(rf"^\|\s+{NAME}\s+\| (?P<description>[^|]+?) \|(?:[^|]*\|){{3}}$")


def namespaces(source: Path | None = None) -> list[str]:
    """The namespaces the request resources table gives ARN formats for, of those Floci serves, which the tagging API
    action table maps: a resource of any other is none the tagging API of Floci can tag."""
    return sorted(set(json.loads((source or REQUEST_RESOURCES).read_text(encoding="utf-8"))["arnFormats"])
                  & set(served_namespaces()))


def method_namespaces(source: Path | None = None) -> set[str]:
    """The namespaces whose ARN formats give a resource named by a URL-encoded ARN, which authorize tagging by HTTP
    method (API Gateway's `/tags/<URL-encoded ARN>`), so any of their actions may be a candidate."""
    formats = json.loads((source or REQUEST_RESOURCES).read_text(encoding="utf-8"))["arnFormats"]
    return {namespace for namespace, kinds in formats.items()
            if any(URL_ENCODED_ARN in form for form in kinds.values())}


def also_actions(permissions: dict, exceptions: dict) -> set[str]:
    """The actions the vendored tagging API sources say a type also needs: the notes of the tagging API's pages and the
    `also` records."""
    found = {also["action"] for operation in permissions["operations"] for also in operation["also"]}
    return found | {record["action"] for record in exceptions["exceptions"] if record["kind"] == "also"}


def request_keys(documents: dict[str, dict], also: set[str], methods: set[str]) -> dict:
    """The request-tag keys (`REQUEST_TAG_KEYS`) the Service Reference lists for each action the tagging API action
    table may name, and for each resource type that lists any: every tagging-only action, every action a vendored
    source says a type also needs, and every action of a namespace authorized by method, each with the keys it lists,
    none among them; each type of `documents` listing any, with those; and each of the actions with the types whose row
    of it alone lists some (`rows`). The table gives an action the keys it, its row for the type or the type lists, and
    the generator's offline check compares each entry's `requestKeys` with these."""
    unread = sorted(action for action in also if action.split(":", 1)[0] not in documents)
    if unread:
        raise ValueError(f"{unread} are actions a type also needs in namespaces this file does not read")
    actions: dict[str, list[str]] = {}
    rows: dict[str, dict[str, list[str]]] = {}
    types: dict[str, dict[str, list[str]]] = {}
    for namespace, document in sorted(documents.items()):
        listed = {action.get("Name"): action for action in document.get("Actions") or []}
        wanted = set(tagging_only(document)) | {action.split(":", 1)[1] for action in also
                                                 if action.split(":", 1)[0] == namespace}
        if namespace in methods:
            wanted |= {name for name in listed if isinstance(name, str)}
        for name in sorted(wanted):
            if name not in listed:
                raise ValueError(f"the Service Reference lists no {namespace}:{name}, which a vendored tagging API "
                                 f"source says a type also needs")
            keys = set(listed[name].get("ActionConditionKeys") or [])
            actions[f"{namespace}:{name}"] = [key for key in REQUEST_TAG_KEYS if key in keys]
        for resource in document.get("Resources") or []:
            keys = set(resource.get("ConditionKeys") or [])
            found = [key for key in REQUEST_TAG_KEYS if key in keys]
            if found:
                types.setdefault(namespace, {})[resource["Name"]] = found
        for name in sorted(wanted):
            for row in listed[name].get("Resources") or []:
                given = {*actions[f"{namespace}:{name}"], *types.get(namespace, {}).get(row["Name"], [])}
                found = [key for key in REQUEST_TAG_KEYS if key in set(row.get("ConditionKeys") or []) - given]
                if found:
                    rows.setdefault(f"{namespace}:{name}", {})[row["Name"]] = found
    return {"actions": actions, "types": types, "rows": rows}


def tagging_only(document: dict) -> list[str]:
    """The actions a Service Reference document marks as only tagging, by name."""
    return sorted(action["Name"] for action in document.get("Actions") or []
                  if ((action.get("Annotations") or {}).get("Properties") or {}).get("IsTaggingOnly"))


def pages_by_prefix(contents: str) -> dict[str, list[str]]:
    """The pages the table of contents lists for each service prefix, in its order."""
    found: dict[str, list[str]] = {}
    for link in CONTENTS_RE.finditer(contents):
        found.setdefault(link.group("prefix"), []).append(link.group("page"))
    if not found:
        raise ValueError(f"{CONTENTS} lists no page with its service prefix: its layout changed")
    return found


def _name(found: re.Match) -> str:
    return found.group("linked") or found.group("bare")


def descriptions(page: str, name: str, prefix: str) -> tuple[dict[str, str], str]:
    """Each action's description on the page, by name, and how its actions table is laid out: `list` or `table`, with
    `inline` where a description shares its line with a resource type and `scenarios` where an action has some."""
    url = PAGE.format(page=name)
    said = PREFIX_RE.search(page)
    if said is None or said.group("prefix") != prefix:
        raise ValueError(f"{url} does not say it is the page of the service prefix {prefix}: its layout changed")
    sections = list(SECTION_RE.finditer(page))
    if [section.group("kind") for section in sections].count("Actions defined by") != 1:
        raise ValueError(f"{url} has no one section of the actions it defines: its layout changed")
    found: dict[str, str] = {}
    layout = ""
    for section in sections:
        rest = page[section.end():]
        end = HEADING_RE.search(rest)
        lines = (rest[:end.start()] if end else rest).splitlines()
        layouts = _read_section(lines, url, found)
        if section.group("kind") == "Actions defined by":
            layout = ", ".join(layouts)
    return found, layout


def _read_section(lines: list[str], url: str, found: dict[str, str]) -> list[str]:
    """Read the actions of one section into `found`, returning how it lists them: one by one or in a table, then
    whether a description shares its line with a resource type and whether an action has scenarios."""
    kind, extras, pending = "", [], None
    for line in (line.rstrip() for line in lines):
        if not line:
            continue
        if pending is not None:
            described = DESCRIPTION_RE.match(line)
            if described is None or SCENARIO_RE.match(line):
                raise ValueError(f"{url} gives {pending} no description on the line after it: its layout changed")
            _add(found, pending, described.group("description"), url)
            if described.group("inline") and "inline" not in extras:
                extras.append("inline")
            pending = None
            continue
        item = ITEM_RE.match(line)
        row = ROW_RE.match(line)
        if item is not None:
            kind, pending = kind or "list", _name(item)
        elif row is not None:
            _add(found, _name(row), row.group("description").strip(), url)
        elif line in (TABLE_HEADER, TABLE_DIVIDER):
            kind = kind or "table"
        elif SCENARIO_RE.match(line):
            if "scenarios" not in extras:
                extras.append("scenarios")
        elif line.startswith(("-", "|", "  -")) and not FIELD_RE.match(line):
            raise ValueError(f"{url} lists an action as '{line[:80]}', in a layout this script does not read")
    if pending is not None:
        raise ValueError(f"{url} gives {pending} no description: its layout changed")
    return [kind or "list", *extras]


def _add(found: dict[str, str], name: str, description: str, url: str) -> None:
    if found.get(name, description) != description:
        raise ValueError(f"{url} describes {name} twice, differently: its layout changed")
    found[name] = description


def read_all(fetch) -> dict[str, str]:
    """Every Service Reference document and page the vendored file is built from, by URL: the documents of the mapped
    namespaces, the table of contents, and the pages of each namespace with tagging-only actions."""
    with ThreadPoolExecutor(max_workers=WORKERS) as pool:
        urls = [SERVICE.format(namespace=namespace) for namespace in namespaces()] + [CONTENTS]
        read = dict(zip(urls, pool.map(fetch, urls)))
        wanted = _pages(read.__getitem__)
        urls = [PAGE.format(page=name) for _, names in wanted for name in names]
        read.update(zip(urls, pool.map(fetch, urls)))
    return read


def _pages(fetch) -> list[tuple[str, list[str]]]:
    """Each namespace with tagging-only actions, with its pages."""
    by_prefix = pages_by_prefix(fetch(CONTENTS))
    found = []
    for namespace in namespaces():
        if not tagging_only(json.loads(fetch(SERVICE.format(namespace=namespace)))):
            continue
        if namespace not in by_prefix:
            raise ValueError(f"{CONTENTS} lists no page for {namespace}, whose actions the Service Reference marks as "
                             f"only tagging")
        found.append((namespace, by_prefix[namespace]))
    return found


def build(fetch) -> dict:
    pages, actions = [], []
    for namespace, names in _pages(fetch):
        described = {}
        for name in names:
            found, layout = descriptions(fetch(PAGE.format(page=name)), name, namespace)
            pages.append({"namespace": namespace, "page": name, "layout": layout})
            described[name] = found
        for action in tagging_only(json.loads(fetch(SERVICE.format(namespace=namespace)))):
            listed = [{"action": f"{namespace}:{action}", "page": name, "description": found[action]}
                      for name, found in described.items() if action in found]
            if not listed:
                raise ValueError(f"no page of {namespace} ({', '.join(names)}) describes {namespace}:{action}, which "
                                 f"the Service Reference marks as only tagging")
            actions += listed
    documents = {namespace: json.loads(fetch(SERVICE.format(namespace=namespace))) for namespace in namespaces()}
    also = also_actions(json.loads(PERMISSIONS.read_text(encoding="utf-8")),
                        json.loads(EXCEPTIONS.read_text(encoding="utf-8")))
    return {
        "_source": {
            "pages": [CONTENTS, SERVICE.format(namespace="{namespace}")],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each page of the Service Authorization Reference of a namespace with tagging-only actions, with "
                    "how its actions table is laid out, and each tagging-only action's description on each page that "
                    "lists it, copied as it stands; and the request-tag keys the Service Reference lists for each "
                    "action the tagging API action table may name, for each resource type listing any and for each "
                    "row of an action that alone lists some.",
        },
        "pages": pages,
        "actions": actions,
        "requestKeys": request_keys(documents, also, method_namespaces()),
    }


def irregular(built: dict) -> list[str]:
    """The pages read that are named otherwise than list_<prefix>, one of several of their namespace, or not laid out
    one action at a time, each with how."""
    counts: dict[str, int] = {}
    for page in built["pages"]:
        counts[page["namespace"]] = counts.get(page["namespace"], 0) + 1
    found = []
    for page in built["pages"]:
        how = []
        if page["page"] != f"list_{page['namespace']}":
            how.append(f"named otherwise for {page['namespace']}")
        if counts[page["namespace"]] > 1:
            how.append(f"one of {counts[page['namespace']]} pages of {page['namespace']}")
        if page["layout"] != "list":
            how.append(f"{page['layout']} layout")
        if how:
            found.append(f"{page['page']} ({', '.join(how)})")
    return found


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    built: dict = {}

    def building(read) -> dict:
        built.update(build(read))
        return built

    status = vendored_sources.run(argv, __doc__, __file__, OUTPUT, read_all, FIELDS, fetch, building,
                                  "the Service Authorization Reference and the Service Reference",
                                  "iam-tagging-api-actions-sync",
                                  lambda found: f"{len(found['actions'])} descriptions on {len(found['pages'])} pages, "
                                                f"request keys of {len(found['requestKeys']['actions'])} actions",
                                  rows=True)
    if built:
        print(f"irregular pages: {', '.join(irregular(built)) or 'none'}")
    return status


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
