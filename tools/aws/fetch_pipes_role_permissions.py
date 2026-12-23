#!/usr/bin/env python3
"""Vendor what AWS says a pipe's execution role needs to read each source, and which call a pipe makes to each target,
into tools/aws/sources/pipes-role-permissions.json, a source of the IAM tables.

A pipe reads its source and calls its enrichment and target as the role in its RoleArn, which the Service Reference
does not say. The guide's page on permissions lists, under a heading for each kind of source, the actions the role
needs:

    For Amazon SQS, EventBridge requires the following permissions to manage resources that are related to your Amazon
    SQS queue.

    https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-pipes-permissions.html

its page on batching says which call carries events to a target that has a batch API, with a table of the targets:

    Pipes will use the batch API for the supported enrichment or target even if the batch size is 1.

    https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-pipes-batching-concurrency.html

and the API reference links the call of other targets, by the target's InvocationType where it has one, on the page of
the parameters of that kind of target:

    REQUEST_RESPONSE (default) - Invoke synchronously. For more information, see StartSyncExecution in the AWS Step
    Functions API Reference.

    https://docs.aws.amazon.com/eventbridge/latest/pipes-reference/API_PipeTargetStateMachineParameters.html

This script copies each heading of the first page whose sentence is followed by a list of actions, with both, from the
second page the sentence and the targets of the table, and from the page of each kind of target's parameters the
paragraphs that link an API operation, with the operation and the InvocationType the paragraph is about. A heading that
gives no list of its own under the sentence is left out: self-managed Apache Kafka is no AWS resource, and what the page
lists for it is for logs and secrets. A page that lists no source, that no longer has the sentence or the table, or
target pages that link no operation are refused, so a reworded page fails rather than dropping a check. Nothing in the
output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_pipes_role_permissions.py           # rewrite the vendored file
    python3 tools/aws/fetch_pipes_role_permissions.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import html
import re
import sys
from datetime import datetime, timezone
from pathlib import Path
from typing import Callable

import http_fetch
import vendored_sources

GUIDE = "https://docs.aws.amazon.com/eventbridge/latest/userguide/"
PERMISSIONS = GUIDE + "eb-pipes-permissions.html"
BATCHING = GUIDE + "eb-pipes-batching-concurrency.html"
REFERENCE = "https://docs.aws.amazon.com/eventbridge/latest/pipes-reference/"
TARGETS = REFERENCE + "API_PipeTargetParameters.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/pipes-role-permissions.json"
FIELDS = ("sources", "batch", "calls")

HEADING_RE = re.compile(r"<h2[^>]*>(?P<title>.*?)</h2>(?P<section>.*?)(?=<h[1-3][ >]|$)", re.S)
PARAGRAPH_RE = re.compile(r"<p>(?P<paragraph>(?:(?!<p>).)*?)</p>", re.S)
LIST_RE = re.compile(r"<ul[^>]*>(?P<items>.*?)</ul>", re.S)
CODE_RE = re.compile(r'<code class="code">(?P<code>[^<]*)</code>')
ACTION_RE = re.compile(r"[a-z0-9-]+:[A-Za-z0-9]+")
REQUIRES_RE = re.compile(r"\brequires the following permissions\b")
SENTENCE_END_RE = re.compile(r"(?<=\.)\s+(?=[A-Z])")
BATCH_RE = re.compile(r"\bPipes will use the batch API\b")
TABLE_RE = re.compile(r"<table[^>]*>(?P<table>.*?)</table>", re.S)
HEADER_RE = re.compile(r"<th[^>]*>(?P<cell>.*?)</th>", re.S)
MEMBER_RE = re.compile(r'<dt id="eventbridge-Type-PipeTargetParameters-(?P<member>\w+)">'
                       r'(?P<described>.*?)(?=<dt |</dl>)', re.S)
TYPE_RE = re.compile(r'<a href="\./(?P<page>API_\w+\.html)">\w+</a> object')
OPERATION_RE = re.compile(r'<a href="https://[^"]*/API_(?P<operation>[A-Z][A-Za-z0-9]*)\.html(?:#[^"]*)?">\s*'
                          r'(?P=operation)\s*</a>')
VALUE_RE = re.compile(r"(?P<value>[A-Z_]+) (?P<default>\(default\) )?- ")
FIRST_CELL_RE = re.compile(r"<tr[^>]*>\s*<td[^>]*>(?P<cell>.*?)</td>", re.S)


def body(page: str) -> str:
    """The page's own content, its navigation left out."""
    match = re.search(r'<div id="main-col-body">(?P<body>.*?)(?:<div class="prev-next"|$)', page, re.S)
    return match.group("body") if match else page


def text(markup: str) -> str:
    return " ".join(html.unescape(re.sub(r"<[^>]+>", "", markup)).split())


def sources(page: str) -> list[dict]:
    """Each heading whose sentence says what a source requires, with that sentence and the actions of the list that
    follows it."""
    found = []
    for heading in HEADING_RE.finditer(body(page)):
        for paragraph in PARAGRAPH_RE.finditer(heading.group("section")):
            if not REQUIRES_RE.search(text(paragraph.group("paragraph"))):
                continue
            listed = LIST_RE.search(heading.group("section"), paragraph.end())
            actions = [code for code in CODE_RE.findall(listed.group("items")) if ACTION_RE.fullmatch(code)] \
                if listed else []
            if actions:
                found.append({"title": text(heading.group("title")), "sentence": text(paragraph.group("paragraph")),
                              "actions": actions})
            break
    if not found:
        raise ValueError(f"{PERMISSIONS} lists no source's permissions: its layout changed")
    return found


def batch(page: str) -> dict:
    """The sentence saying a pipe calls the batch API of a target, and the targets of the table of batch sizes."""
    said = [sentence for paragraph in PARAGRAPH_RE.finditer(body(page))
            for sentence in SENTENCE_END_RE.split(text(paragraph.group("paragraph"))) if BATCH_RE.search(sentence)]
    if len(said) != 1:
        raise ValueError(f"{BATCHING} says {len(said)} times that a pipe uses the batch API, not once")
    tables = [table.group("table") for table in TABLE_RE.finditer(body(page))
              if [text(cell) for cell in HEADER_RE.findall(table.group("table"))][:1] == ["Target"]]
    targets = [text(cell) for table in tables for cell in FIRST_CELL_RE.findall(table)]
    if not targets:
        raise ValueError(f"{BATCHING} has no table of targets: its layout changed")
    return {"sentence": said[0], "targets": targets}


def parameter_pages(page: str) -> dict[str, str]:
    """The page of each kind of target's parameters, by the member of PipeTargetParameters that holds them."""
    pages = {member.group("member"): REFERENCE + described.group("page") for member in MEMBER_RE.finditer(body(page))
             if (described := TYPE_RE.search(member.group("described")))}
    if not pages:
        raise ValueError(f"{TARGETS} leads to no page of a target's parameters: its layout changed")
    return pages


def linked_calls(page: str) -> list[dict]:
    """Each API operation a paragraph of the page links, with the paragraph, and with the InvocationType the paragraph
    is about, if any, and whether that is the default."""
    linked = []
    for paragraph in PARAGRAPH_RE.finditer(body(page)):
        sentence = text(paragraph.group("paragraph"))
        value = VALUE_RE.match(sentence)
        about = {"invocationType": value.group("value"), "default": bool(value.group("default"))} if value else {}
        for operation in OPERATION_RE.findall(paragraph.group("paragraph")):
            linked.append({"operation": operation, **about, "sentence": sentence})
    return linked


def calls(fetch: Callable[[str], str]) -> list[dict]:
    """The linked calls of each kind of target whose page links any."""
    found = [{"parameters": member, "calls": linked}
             for member, url in parameter_pages(fetch(TARGETS)).items() if (linked := linked_calls(fetch(url)))]
    if not found:
        raise ValueError(f"no page {TARGETS} leads to links a target's API operation: their layout changed")
    return found


def read_pages(fetch: Callable[[str], str]) -> dict[str, str]:
    read = {url: fetch(url) for url in (PERMISSIONS, BATCHING, TARGETS)}
    return {**read, **{url: fetch(url) for url in parameter_pages(read[TARGETS]).values()}}


def build(fetch: Callable[[str], str]) -> dict:
    return {
        "_source": {
            "pages": [PERMISSIONS, BATCHING, TARGETS],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each heading of the permissions page that lists what a pipe's execution role needs to read a "
                    "source, with its sentence and the actions listed; the batching page's sentence saying a pipe uses "
                    "the batch API of a target, with the targets of its table; and for each kind of target's "
                    "parameters in the API reference, the paragraphs of their page that link an API operation.",
        },
        "sources": sources(fetch(PERMISSIONS)),
        "batch": batch(fetch(BATCHING)),
        "calls": calls(fetch),
    }


def fetch_url(url: str) -> str:
    return http_fetch.get(url, headers={"User-Agent": "floci-tools"}, timeout=60).decode("utf-8")


def stale(vendored: dict, fetch: Callable[[str], str] = fetch_url) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(fetch), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, read_pages, FIELDS, fetch, build,
                                "the EventBridge documentation", "iam-authorized-actions-sync",
                                lambda built: f"{len(built['sources'])} sources, "
                                              f"{len(built['batch']['targets'])} batch targets, "
                                              f"{len(built['calls'])} targets with linked calls")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
