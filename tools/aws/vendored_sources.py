"""What a fetcher of a vendored source does with its sources once it knows how to build the vendored file from them:
read them all, then rewrite the file from them, or, with --verify, say whether it still says what they do.

    def main(argv=None, fetch=fetch_url) -> int:
        return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build, ...)

A fetcher whose sources lead to others (a list of operations to each operation's page) gives a function reading them
all in place of the tuple of its sources.

A source that cannot be read fails with status 2, so a caller tells an unreachable source from a stale file (1).

It also has how a fetcher copies the sentences of a rule from a page (sentences_from), and how a generator writes the
members of a table, one to a line (member_lines).
"""

from __future__ import annotations

import argparse
import html
import json
import re
import sys
from pathlib import Path
from typing import Callable

import http_fetch
import json_rows

REPO_ROOT = Path(__file__).resolve().parents[2]


def fetch_bytes(url: str, agent: str = "floci-tools", *, timeout: float = http_fetch.DEFAULT_TIMEOUT_SECONDS) -> bytes:
    """The page at `url`, asked for again when it is refused or the connection is lost, as http_fetch.get does."""
    return http_fetch.get(url, headers={"User-Agent": agent}, timeout=timeout)


def fetch_url(url: str) -> str:
    """The text of the page at `url`, asked for again as `fetch_bytes` does."""
    return fetch_bytes(url).decode("utf-8")


def member_lines(members: dict, indent: str) -> list[str]:
    """The members of a JSON object with a line to each, the last without a comma, so a changed member is a changed
    line of the vendored file."""
    lines = [f"{indent}{json.dumps(name)}: {json.dumps(value)}" for name, value in members.items()]
    return [line + "," for line in lines[:-1]] + lines[-1:]


def stale(vendored: dict, built: dict, fields: tuple[str, ...]) -> bool:
    """Whether a fresh build gives any of `fields` otherwise than the vendored file, its date aside."""
    return any(vendored.get(field) != built[field] for field in fields)


def sentences_from(page: str, url: str, opening: str, count: int) -> dict:
    """`count` sentences from the one starting with `opening`, from the paragraph of the page that holds them, as text."""
    for paragraph in re.findall(r"<p>(.*?)</p>", page, re.S):
        text = re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", "", paragraph))).strip()
        # A sentence can end inside a quotation.
        sentences = re.split(r"(?:(?<=\.)|(?<=\.\"))\s+(?=[A-Z])", text)
        for index, sentence in enumerate(sentences):
            if sentence.startswith(opening):
                found = sentences[index:index + count]
                if len(found) < count:
                    raise ValueError(f"{url} says '{opening}' without the rest of the rule: its wording changed")
                return {"page": url, "sentences": found}
    raise ValueError(f"{url} no longer says '{opening}': its wording changed")


def run(argv: list[str] | None, doc: str, script: str, output: Path,
        sources: tuple[str, ...] | Callable[[Callable[[str], str]], dict[str, str]],
        fields: tuple[str, ...], fetch: Callable[[str], str], build: Callable[[Callable[[str], str]], dict],
        origin: str, sync: str | None, counted: Callable[[dict], str], rows: bool = False) -> int:
    """Read every one of `sources` with `fetch`, or every page the function `sources` reads with it, by URL, then write
    the file `build` makes of them to `output`, saying what it holds (`counted`), or, with --verify, compare its
    `fields` with the vendored file's. `origin` names the sources in what is printed, and `sync` the make target that
    regenerates what reads the file, None when the code reads it. `rows` writes the file with one row to a line."""
    parser = argparse.ArgumentParser(description=doc.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help=f"online: the vendored file matches {origin}")
    args = parser.parse_args(argv)
    try:
        read = sources(fetch) if callable(sources) else {url: fetch(url) for url in sources}
    except OSError as e:
        print(f"error: could not read {origin} ({e})", file=sys.stderr)
        return 2
    built = build(read.__getitem__)
    relative = output.relative_to(REPO_ROOT)
    if args.verify:
        if stale(json.loads(output.read_text(encoding="utf-8")), built, fields):
            then = f" and then make {sync}" if sync else ""
            print(f"error: {relative} no longer matches {origin}: run tools/aws/{Path(script).name}{then}",
                  file=sys.stderr)
            return 1
        print(f"{relative} matches {origin}")
        return 0
    text = json_rows.render(built) if rows else json.dumps(built, indent=2) + "\n"
    output.write_text(text, encoding="utf-8")
    print(f"wrote {relative} ({counted(built)})")
    return 0
