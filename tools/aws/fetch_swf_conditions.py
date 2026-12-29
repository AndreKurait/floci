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
fails the run.

The summary's "Pseudo API" is "the decisions included in RespondDecisionTaskCompleted": "your policy can express
permissions for the members of this API in the same way as the regular API", with parameters of their own, and "The
aws:SourceIP, aws:UserAgent, and aws:SecureTransport keys are not available for the pseudo API". Each is an action of the
reference, which lists no key on it, and a type of botocore's `Decision`, whose attributes hold the parameters. The
reference has no action for a decision of `UNCHECKED`, and no FailedCause of it is OPERATION_NOT_PERMITTED, what one the
policies refuse fails with. The version ContinueAsNewWorkflowExecution starts is the guide's swf:workflowTypeVersion and
the API reference's swf:workflowType.version (`VERSION_KEYS`), so it is read into both.

Nothing in the output is written by hand; regen_request_condition_keys.py reads it.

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
FIELDS = ("keys", "pseudoActions")
REGULAR, PSEUDO = "Regular API", "Pseudo API"
UNCONSTRAINED = frozenset({"RespondActivityTaskCompleted"})
DECIDES, DECISIONS = "RespondDecisionTaskCompleted", "decisions"
UNCHECKED = frozenset({"ScheduleLambdaFunction"})
# The guide's key, which the reference does not define, and the API reference's.
VERSION_KEYS = ("swf:workflowTypeVersion", "swf:workflowType.version")
NOT_AVAILABLE_RE = re.compile(r"The (aws:[\w:, ]+?) keys are not available for the pseudo API\.")
SECTION_RE = re.compile(r"<h2[^>]*>(.*?)</h2>(.*?)(?=<h2|\Z)", re.S)
ACTION_RE = re.compile(r'<p><code class="code">(?:<a [^>]*>)?(\w+)(?:</a>)?</code></p>(.*?)'
                       r'(?=<p><code class="code">(?:<a [^>]*>)?\w+(?:</a>)?</code></p>|\Z)', re.S)
ITEM_RE = re.compile(r'<li class="listitem">(.*?)</li>', re.S)
CONSTRAINT_RE = re.compile(r"(\S+) – String constraint\. The key is (swf:\S+?) ?\.?")
NONE = "You can't constrain this action's parameters."
API_CONSTRAINT_RE = re.compile(r"<code>([^<]+)</code>(?::| –) String constraint\. "
                               r"The key is <code>(swf:[^<]+)</code>")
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


def decisions(page: str, reference: dict, model: Mapping) -> dict:
    """The decisions of a `DECIDES`, each an action of its own: with the parameter of its attributes each of its keys
    constrains, and the keys no check of one has."""
    guide = constrained(page, PSEUDO)
    listed = {action["Name"]: action for action in reference["Actions"]}
    shapes = model["shapes"]
    types = set(shapes[shapes["Decision"]["members"]["decisionType"]["shape"]]["enum"])
    if types - guide.keys() != UNCHECKED or not guide.keys() <= types & listed.keys() or UNCHECKED & listed.keys():
        raise ValueError(f"botocore's decisions {sorted(types)} are not the actions the guide lists, "
                         f"{sorted(guide)}, and {sorted(UNCHECKED)}")
    missing = NOT_AVAILABLE_RE.search(text(page))
    if missing is None:
        raise ValueError(f"{GUIDE} names no keys that are not available for a decision: its layout changed")
    defined = {key["Name"] for key in reference["ConditionKeys"]}
    actions = {}
    for name, given in sorted(guide.items()):
        attributes = f"{name[0].lower()}{name[1:]}DecisionAttributes"
        shape = shapes["Decision"]["members"][attributes]["shape"]
        if any(key.startswith("swf:") for key in listed[name].get("ActionConditionKeys", ())):
            raise ValueError(f"the Service Reference lists keys on {name} now: compare them with the guide's")
        if "OPERATION_NOT_PERMITTED" not in shapes[f"{name}FailedCause"]["enum"]:
            raise ValueError(f"botocore's {name} does not fail with OPERATION_NOT_PERMITTED")
        read = {key: path_of(parameter) for key, parameter in given.items()}
        documented = {key for _, key in API_CONSTRAINT_RE.findall(shapes[shape].get("documentation", ""))}
        if VERSION_KEYS[0] in read and VERSION_KEYS[1] in documented:
            read[VERSION_KEYS[1]] = read[VERSION_KEYS[0]]
        if not documented <= read.keys() or not read.keys() <= defined | {VERSION_KEYS[0]}:
            raise ValueError(f"the guide constrains {name} by {sorted(read)}, the API reference by "
                             f"{sorted(documented)}")
        for key, path in read.items():
            if member_shape({"operations": {name: {"input": {"shape": shape}}}, "shapes": shapes}, name, path) is None:
                raise ValueError(f"botocore's {attributes} has no {path}, which {key} is read from")
        actions[f"swf:{name}"] = dict(sorted(read.items()))
    return {f"swf:{DECIDES}": {"entries": DECISIONS, "actions": actions,
                               "notCarried": sorted(re.findall(r"aws:\w+", missing[1]))}}


def build(fetch: Callable[[str], str], model: Mapping | None = None) -> dict:
    page, reference = fetch(GUIDE), json.loads(fetch(REFERENCE))
    guide = constrained(page, REGULAR)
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
                    "list by its place in it (`at(0)`). `pseudoActions`: what a request holds that is an action of its "
                    "own, each with the parameter of its attributes each key constrains, and the keys no check of one "
                    "has.",
        },
        "keys": [{"key": key, "request": dict(sorted(request.items()))} for key, request in sorted(keys.items())],
        "pseudoActions": decisions(page, reference, model),
    }


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the pages, in the order of `PAGES`, and botocore now give something other than the vendored file."""
    return vendored_sources.stale(vendored, build(dict(zip(PAGES, pages, strict=True)).__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch: Callable[[str], str] = vendored_sources.fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, PAGES, FIELDS, fetch, build,
                                "the SWF developer guide and the Service Reference", "request-condition-keys-sync",
                                lambda built: f"{len(built['keys'])} keys and "
                                              f"{sum(len(own['actions']) for own in built['pseudoActions'].values())} "
                                              f"decisions")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
