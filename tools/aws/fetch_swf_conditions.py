#!/usr/bin/env python3
"""Vendor the parameters Amazon SWF's condition keys constrain into tools/aws/sources/swf-request-condition-keys.json, a
source of the request condition keys table.

AWS's Service Reference lists the keys on actions and does not say what any holds. The SWF developer guide's API summary
does, for each action, "the parameters that can be constrained for each member of the regular [...] API", with "the
associated key":

    CountPendingActivityTasks
        taskList.name - String constraint. The key is swf:taskList.name.
    RespondActivityTaskCompleted
        You can't constrain this action's parameters.

    https://docs.aws.amazon.com/amazonswf/latest/developerguide/swf-dev-iam.api.html

A parameter is a member of the request by its path, and `tagList.member.0` the first of its list `tagList`, written
`tagList.at(0)` here: "Each tag has a separate key, so you use swf:tagList.member.0 to constrain the first tag in the
list, swf:tagList.member.1 to constrain the second tag in the list, and so on". Of an action the summary leaves out,
UndeprecateActivityType and UndeprecateWorkflowType among them, botocore's documentation says the same in its part on
access control.

The reference lists the keys of a start or a scheduled task on RespondActivityTaskCompleted too, whose parameters the
guide says cannot be constrained and whose request has none of them (`UNCONSTRAINED`). An action the two list other keys
for, a key the reference does not define, a page of another layout, or a parameter botocore's request does not have,
fails the run. Nothing in the output is written by hand; regen_request_condition_keys.py reads it.

Run from anywhere in the repo:
    python3 tools/aws/fetch_swf_conditions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_swf_conditions.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import json
import re
import sys
from collections.abc import Callable, Mapping
from datetime import datetime, timezone
from pathlib import Path

import http_fetch
import vendored_sources
from fetch_eks_conditions import text
from fetch_elasticache_conditions import member_shape
from regen_partitions import resolve_botocore_data
from regen_query_services import latest_model_dir, load_model

REPO_ROOT = Path(__file__).resolve().parents[2]
GUIDE = "https://docs.aws.amazon.com/amazonswf/latest/developerguide/swf-dev-iam.api.html"
REFERENCE = "https://servicereference.us-east-1.amazonaws.com/v1/swf/swf.json"
PAGES = (GUIDE, REFERENCE)
OUTPUT = REPO_ROOT / "tools/aws/sources/swf-request-condition-keys.json"
# What --verify compares, the file's date aside.
FIELDS = ("keys",)
REGULAR = "Regular API"
UNCONSTRAINED = frozenset({"RespondActivityTaskCompleted"})
SECTION_RE = re.compile(r"<h2[^>]*>(.*?)</h2>(.*?)(?=<h2|\Z)", re.S)
ACTION_RE = re.compile(r'<p><code class="code">(?:<a [^>]*>)?(\w+)(?:</a>)?</code></p>(.*?)'
                       r'(?=<p><code class="code">(?:<a [^>]*>)?\w+(?:</a>)?</code></p>|\Z)', re.S)
ITEM_RE = re.compile(r'<li class="listitem">(.*?)</li>', re.S)
CONSTRAINT_RE = re.compile(r"(\S+) – String constraint\. The key is (swf:\S+?) ?\.?")
NONE = "You can't constrain this action's parameters."
API_CONSTRAINT_RE = re.compile(r"<code>([^<]+)</code>: String constraint\. The key is <code>(swf:[^<]+)</code>")
ELEMENT_RE = re.compile(r"\.member\.(\d+)$")


def fetch_url(url: str) -> str:
    return vendored_sources.fetch_url(url)


def constrained(page: str, section: str) -> dict[str, dict[str, str]]:
    """Each action of a section of the guide's API summary, with the parameters it says can be constrained, by key."""
    sections = {text(title): body for title, body in SECTION_RE.findall(page)}
    found: dict[str, dict[str, str]] = {}
    for action, body in ACTION_RE.findall(sections.get(section, "")):
        items = [text(item) for item in ITEM_RE.findall(body)]
        named = [match for item in items if (match := CONSTRAINT_RE.fullmatch(item))]
        if not items or not named and NONE not in items and "String constraint" in " ".join(items) \
                or named and len(named) != len(items) or action in found:
            raise ValueError(f"{GUIDE} says {items} of {action}: its layout changed")
        found[action] = {match[2]: match[1] for match in named}
    if not any(found.values()):
        raise ValueError(f"{GUIDE} constrains no parameter in its {section}: its layout changed")
    return found


def path_of(parameter: str) -> str:
    """The parameter as a path of the request's members, an element of a list by its place in it."""
    return ELEMENT_RE.sub(r".at(\1)", parameter)


def build(fetch: Callable[[str], str], model: Mapping | None = None) -> dict:
    guide, reference = constrained(fetch(GUIDE), REGULAR), json.loads(fetch(REFERENCE))
    model = model or load_model(latest_model_dir(resolve_botocore_data(None)[0], "swf"))
    defined = {key["Name"] for key in reference["ConditionKeys"]}
    keys: dict[str, dict[str, dict]] = {}
    for action in reference["Actions"]:
        name = action["Name"]
        listed = {key for key in action.get("ActionConditionKeys", ()) if key.startswith("swf:")}
        given = guide[name] if name in guide else {
            key: parameter for parameter, key in API_CONSTRAINT_RE.findall(
                model["operations"].get(name, {}).get("documentation", ""))}
        if name in UNCONSTRAINED:
            if not listed or given:
                raise ValueError(f"{name} is listed with {sorted(listed)} and constrained by {sorted(given)}")
        elif listed != given.keys():
            raise ValueError(f"the Service Reference lists {sorted(listed)} on {name}, the guide or botocore "
                             f"{sorted(given)}")
        for key, parameter in given.items():
            path = path_of(parameter)
            if key not in defined:
                raise ValueError(f"the Service Reference does not define {key}")
            if member_shape(model, name, path) is None:
                raise ValueError(f"botocore's {name} has no {path}, which {key} is read from")
            keys.setdefault(key, {})[name] = {"paths": [path]}
    if unknown := guide.keys() - {action["Name"] for action in reference["Actions"]}:
        raise ValueError(f"the Service Reference has no {', '.join(sorted(unknown))}")
    if unread := {key for key in defined if key.startswith("swf:")} - keys.keys():
        raise ValueError(f"no parameter gives {', '.join(sorted(unread))}")
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each key with the parameter of each action's request it constrains (`request`), an element of a "
                    "list by its place in it (`at(0)`).",
        },
        "keys": [{"key": key, "request": dict(sorted(request.items()))} for key, request in sorted(keys.items())],
    }


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the pages, in the order of `PAGES`, and botocore now give something other than the vendored file."""
    return vendored_sources.stale(vendored, build(dict(zip(PAGES, pages, strict=True)).__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch: Callable[[str], str] = vendored_sources.fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, PAGES, FIELDS, fetch, build,
                                "the SWF developer guide and the Service Reference", "request-condition-keys-sync",
                                lambda built: f"{len(built['keys'])} keys")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
