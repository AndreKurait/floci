#!/usr/bin/env python3
"""Vendor the members AWS CodeBuild's condition keys of a project, a fleet and a build are read from into
tools/aws/sources/codebuild-request-condition-keys.json, a source of the request condition keys table.

The Service Authorization Reference says of each key that it "Filters access by the API corresponding argument value", and
AWS's Service Reference lists the actions and the type of each. A key is named as the path of the argument from the top of
the request, with a variable for the identifier of one entry of a list:

    codebuild:source.location, codebuild:secondarySources/${sourceIdentifier}.location

A build's request has the settings of its project as members of their own that override them, and the user guide says of a
policy on StartBuild with `codebuild:source.buildspec` that it "does not allow the caller to override the buildspec in the
buildspecOverride field", and of one with `codebuild:environment.environmentVariables/STAGE.value` that it "allows the
caller to override the STAGE environment variable":

    https://docs.aws.amazon.com/codebuild/latest/userguide/action-context-keys.html

So a key of a build is read from the member whose name is the setting's, followed by `Override`: the setting's own name
(`artifactsOverride`, `imageOverride` for `environment.image`) or, after that of the structure it is in,
`sourceLocationOverride` and `environmentTypeOverride`. No other member of the request may be named so, and each setting
the reference lists on the action must have one. A build has no `source` and no `environment` of its own, and a key on
either is on the settings of it that the request overrides, whichever they are.

A key the reference types as a boolean while its argument is none says whether the request gives the argument: "CodeBuild
supports condition keys to check the existence of some fields in the API request", and `codebuild:source.buildspec`
"supports only the Null operator to check the existence of the API field". Its path ends in `given()`, which holds `true`
where the request has the argument and nothing where it has not.

A page saying any of it in other words, or a key whose argument botocore's request does not have, fails the run. Nothing in
the output is written by hand; regen_request_condition_keys.py reads it.

Run from anywhere in the repo:
    python3 tools/aws/fetch_codebuild_conditions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_codebuild_conditions.py --verify  # online: the file still says what the pages do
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
from fetch_eks_conditions import key_rows, text
from regen_partitions import resolve_botocore_data
from regen_query_services import latest_model_dir, load_model

REPO_ROOT = Path(__file__).resolve().parents[2]
GUIDE = "https://docs.aws.amazon.com/codebuild/latest/userguide/action-context-keys.html"
KEYS_PAGE = "https://docs.aws.amazon.com/service-authorization/latest/reference/list_awscodebuild.html"
REFERENCE = "https://servicereference.us-east-1.amazonaws.com/v1/codebuild/codebuild.json"
PAGES = (GUIDE, KEYS_PAGE, REFERENCE)
OUTPUT = REPO_ROOT / "tools/aws/sources/codebuild-request-condition-keys.json"
# What --verify compares, the file's date aside.
FIELDS = ("keys", "says")
ROW = "Filters access by the API corresponding argument value"
SAYS = (
    "This policy does not allow the caller to override the buildspec in the buildspecOverride field.",
    "This policy allows the caller to override the STAGE environment variable to be either BETA or GAMMA",
    "The codebuild:source.buildspec condition key supports only the Null operator to check the existence of the API "
    "field.",
    "CodeBuild supports condition keys to check the existence of some fields in the API request.",
)
PROJECT = "CreateProject"
BUILDS = ("StartBuild", "StartBuildBatch")
OPERATIONS = ("CreateFleet", PROJECT, *BUILDS, "UpdateFleet", "UpdateProject")
KEY_RE = re.compile(r"codebuild:(?P<head>\w+(?:\.\w+)*)(?:/\$\{(?P<variable>\w+)}(?P<tail>(?:\.\w+)+))?")
GIVEN = "given()"


def fetch_url(url: str) -> str:
    return vendored_sources.fetch_url(url)


def stepped(shapes: Mapping, shape: str, names: list[str]) -> tuple[list[str], str] | None:
    """The path of the members `names` from `shape`, stepping into each element of a list before one, and the shape of
    the last; None where one names no member."""
    steps = []
    for name in names:
        while shapes[shape]["type"] == "list":
            steps.append("*")
            shape = shapes[shape]["member"]["shape"]
        if name not in shapes[shape].get("members", {}):
            return None
        steps.append(name)
        shape = shapes[shape]["members"][name]["shape"]
    return steps, shape


def override(members: Mapping, setting: list[str]) -> list[str] | None:
    """The names of the members that reach a project's setting in the request of a build: that which overrides it or the
    structure it is in, and those below it. None where no member does."""
    if f"{setting[0]}Override" in members:
        return [f"{setting[0]}Override", *setting[1:]]
    if len(setting) == 1:
        return None
    found = [name for name in (f"{setting[1]}Override", f"{setting[0]}{setting[1][0].upper()}{setting[1][1:]}Override")
             if name in members]
    if len(found) > 1:
        raise ValueError(f"{'.'.join(setting)} is overridden by {' and '.join(found)}")
    return [found[0], *setting[2:]] if found else None


def arguments(setting: list[str], operation: str, model: Mapping) -> list[list[str]]:
    """The names of the members that reach a setting in the request of `operation`: in that of a build those of each of
    its own settings, for a structure of a project that a build has none of."""
    if operation not in BUILDS:
        return [setting]
    shapes = model["shapes"]
    request, project = (shapes[model["operations"][name]["input"]["shape"]]["members"] for name in (operation, PROJECT))
    if (found := override(request, setting)) is not None:
        return [found]
    within = shapes[project[setting[0]]["shape"]].get("members", {}) if len(setting) == 1 and setting[0] in project else {}
    return [found for name in sorted(within) if (found := override(request, [*setting, name])) is not None]


def paths_of(key: str, boolean: bool, operation: str, model: Mapping) -> list[str]:
    """The paths of the members of the request of `operation` that `key` is read from, with `given()` after one that is
    no boolean where the key is (`boolean`); empty where the request has none."""
    shapes, named = model["shapes"], KEY_RE.fullmatch(key)
    if named is None:
        raise ValueError(f"{key} names no argument of a request")
    paths, settings = [], arguments(named["head"].split("."), operation, model)
    for names in settings:
        found = stepped(shapes, model["operations"][operation]["input"]["shape"], names)
        if found is not None and named["variable"]:
            entry = shapes[found[1]].get("member", {}).get("shape")
            below = stepped(shapes, entry, named["tail"].split(".")[1:]) \
                if named["variable"] in shapes.get(entry, {}).get("members", {}) else None
            found = ([*found[0], f"*({named['variable']})", *below[0]], below[1]) if below else None
        if found is not None:
            steps, shape = found
            whether = boolean and (shapes[shape]["type"] != "boolean" or len(settings) > 1)
            paths.append(".".join([*steps, GIVEN] if whether else steps))
    return paths


def build(fetch: Callable[[str], str], model: Mapping | None = None) -> dict:
    guide, page, reference = text(fetch(GUIDE)), fetch(KEYS_PAGE), json.loads(fetch(REFERENCE))
    if missing := [sentence for sentence in SAYS if sentence not in guide]:
        raise ValueError(f"{GUIDE} no longer says \"{missing[0]}\"")
    rows = dict(key_rows(page, re.compile(r"^codebuild:\S+$"), KEYS_PAGE))
    model = model or load_model(latest_model_dir(resolve_botocore_data(None)[0], "codebuild"))
    types = {key["Name"]: set(key.get("Types") or ()) for key in reference["ConditionKeys"]}
    keys: dict[str, dict[str, dict]] = {}
    for action in reference["Actions"]:
        if action["Name"] not in OPERATIONS:
            continue
        for key in sorted(each for each in action.get("ActionConditionKeys") or () if each.startswith("codebuild:")):
            if rows.get(key) != ROW:
                raise ValueError(f"{KEYS_PAGE} says {key} \"{rows.get(key)}\", not \"{ROW}\"")
            paths = paths_of(key, types[key] <= {"Bool", "ArrayOfBool"}, action["Name"], model)
            if not paths:
                raise ValueError(f"botocore's {action['Name']} has no argument that {key} names")
            keys.setdefault(key, {})[action["Name"]] = {"paths": paths}
    if unread := set(OPERATIONS) - {operation for request in keys.values() for operation in request}:
        raise ValueError(f"the Service Reference lists no key of CodeBuild's on {', '.join(sorted(unread))}")
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each key with the argument of each action's request it is on (`request`), whether the request has "
                    "it where the path ends in `given()`; `says`: what the user guide says of them, and `row` what the "
                    "Service Authorization Reference says of each.",
        },
        "says": list(SAYS),
        "row": ROW,
        "keys": [{"key": key, "request": dict(sorted(request.items()))} for key, request in sorted(keys.items())],
    }


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the pages, in the order of `PAGES`, and botocore now give something other than the vendored file."""
    return vendored_sources.stale(vendored, build(dict(zip(PAGES, pages, strict=True)).__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch: Callable[[str], str] = vendored_sources.fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, PAGES, FIELDS, fetch, build,
                                "the CodeBuild user guide and the Service Reference", "request-condition-keys-sync",
                                lambda built: f"{len(built['keys'])} keys", rows=True)


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
