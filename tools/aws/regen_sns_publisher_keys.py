#!/usr/bin/env python3
"""Generate the table of the source keys a service publishing to an SNS topic sets beside the global ones.

The Amazon SNS developer guide names, in one paragraph, the keys a service may set when it publishes to a topic, and
says they hold one value ("The aws:SourceAccount and aws:SourceOwner condition keys are each set by some AWS services
when they publish to an Amazon SNS topic. When supported, the value will be the 12-digit AWS account ID on whose behalf
the service is publishing data."), lists the services setting one of them ("the following services support
aws:SourceOwner"), by name, and grants services under them in its policy examples, by principal
(`"Service": "ses.amazonaws.com"`, `"Action": "sns:Publish"`, conditioned on `aws:SourceOwner`).
tools/aws/fetch_sns_source_keys.py copies all three into tools/aws/sources/sns-source-keys.json.

A service of the list is known by its principal, which the guide's table of the services publishing to an encrypted
topic gives beside the same name (tools/aws/sources/sns-kms-permissions.json, "Amazon CloudWatch",
"cloudwatch.amazonaws.com"), a leading "Amazon" or "AWS" aside, since the list drops it from "AWS Directory Service". A
listed service that table does not name is left to the policy examples.

A key of the paragraph the IAM user guide's global condition keys page describes (aws:SourceAccount) is set on every
service call as that page gives it (src/main/resources/aws/iam-global-condition-keys.json). For each other key of the
paragraph, this script gives the principals of the services listed as setting it, which publish to a topic, and of the
statements granting under it, with the namespaces of the actions each grants them, and the key of the paragraph the
global page describes, whose value it holds: such a service sets the key when it calls a resource of such a namespace,
as it sets that one. A statement grants under a key when it
allows the action and compares the key with a value of the form the paragraph says it holds ("the 12-digit AWS account
ID"); one testing only whether the key is there (Null's "true" or "false") grants nothing. A paragraph naming no such
key, or more than one key the global page describes, is refused, as is a paragraph no longer giving the form of the
value, a list none of whose services the guide's table of principals names, a key no statement grants a service under, and a statement granting under it no action of a namespace.

Run from anywhere in the repo:
    python3 tools/aws/regen_sns_publisher_keys.py          # rewrite the table
    python3 tools/aws/regen_sns_publisher_keys.py --check  # offline: the file is what its sources give
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path

import fetch_sns_source_keys
import http_fetch
from fetch_service_principal_grants import _strings
from request_shapes import REPO_ROOT, generator_name, render

OUTPUT = REPO_ROOT / "src/main/resources/aws/sns-publisher-keys.json"
SOURCE = fetch_sns_source_keys.OUTPUT
# The guide's table of the services publishing to an encrypted topic, each with its principals.
PRINCIPALS = REPO_ROOT / "tools/aws/sources/sns-kms-permissions.json"
GLOBAL_KEYS = REPO_ROOT / "src/main/resources/aws/iam-global-condition-keys.json"
# How the paragraph says what the keys hold: "the 12-digit AWS account ID".
HELD_RE = re.compile(r"the (\d+)-digit AWS account ID")


def held_form(sentence: str) -> re.Pattern:
    """The form of the value the guide's paragraph says the keys hold, as its words give it."""
    said = HELD_RE.search(sentence)
    if said is None:
        raise ValueError(f"the guide's paragraph no longer says the keys hold '{HELD_RE.pattern}': '{sentence}'")
    return re.compile(rf"\d{{{said.group(1)}}}")


def grants_under(statement: dict, key: str, form: re.Pattern) -> bool:
    """Whether the statement allows its action under `key`: its condition compares the key, its letter case aside,
    with a value of the form the key holds."""
    condition = statement.get("Condition")
    compared = [value for operator in (condition.values() if isinstance(condition, dict) else [])
                if isinstance(operator, dict) for named, values in operator.items()
                if named.lower() == key.lower() for value in _strings(values)]
    return statement.get("Effect") == "Allow" and any(form.fullmatch(value) for value in compared)


def unprefixed(name: str) -> str:
    """A service's name without the "Amazon" or "AWS" it may open with."""
    return re.sub(r"^(?:Amazon|AWS) ", "", name)


def principals_setting(key: str, services: dict[str, list[str]], named: dict[str, list[str]]) -> list[str]:
    """The principals `named` gives the services listed as setting `key`; none for a key with no list."""
    listed = services.get(key, [])
    by_name = {unprefixed(name): principals for name, principals in named.items()}
    found = [principal for name in listed for principal in by_name.get(unprefixed(name), [])]
    if listed and not found:
        raise ValueError(f"the guide's table of principals names none of the services setting {key}: "
                         f"{', '.join(listed)}")
    return found


def publisher_keys(source: dict, described: set[str], named: dict[str, list[str]]) -> dict[str, dict]:
    """For each key of the guide's paragraph the global condition keys page does not describe (`described`, lowered),
    the key of the paragraph it does, whose value the key holds, and the principals of the services listed as setting
    the key, by the names `named` gives them, and of the statements granting under it, each with the namespaces of the
    actions it takes."""
    keys = source["keys"]["keys"]
    form = held_form(source["keys"]["sentence"])
    globals_ = [key for key in keys if key.lower() in described]
    if len(globals_) != 1:
        raise ValueError(f"the guide's paragraph names {', '.join(globals_) or 'no key'} of the global condition keys "
                         f"page, not one key whose value the others hold")
    found = {}
    for key in (key for key in keys if key.lower() not in described):
        granted = False
        # What a listed service does with the key is publish to a topic.
        principals: dict[str, set[str]] = {principal: {"sns"}
                                           for principal in principals_setting(key, source["services"], named)}
        for entry in source["statements"]:
            statement = entry["statement"]
            if not grants_under(statement, key, form):
                continue
            namespaces = {action.split(":", 1)[0].lower() for action in _strings(statement.get("Action"))
                          if ":" in action}
            if not namespaces:
                raise ValueError(f"a statement of {entry['page']} grants under {key} no action of a namespace: "
                                 f"{json.dumps(statement.get('Action'))}")
            for principal in _strings(statement["Principal"]["Service"]):
                principals.setdefault(principal, set()).update(namespaces)
                granted = True
        if not granted:
            raise ValueError(f"no statement of the guide grants a service under {key}")
        found[key] = {"valueOf": globals_[0], "principals": {principal: sorted(namespaces)
                                                             for principal, namespaces in sorted(principals.items())}}
    return dict(sorted(found.items()))


def build(source: dict, global_keys: dict, principals: dict, generator: str) -> dict:
    return {
        "_source": {
            "generator": generator,
            "sources": [str(SOURCE.relative_to(REPO_ROOT)), str(PRINCIPALS.relative_to(REPO_ROOT))],
            "pages": [*source["_source"]["pages"], principals["_source"]["pages"][0]],
            "note": "Each key the Amazon SNS developer guide says a service publishing to a topic sets that the IAM "
                    "user guide's global condition keys page does not describe, with the key of the guide's "
                    "paragraph the page describes, whose value it holds, and the principals of the services the guide "
                    "lists as setting it, as its table of services publishing to an encrypted topic names them, and "
                    "those its policy statements grant under it, each with the namespaces of the actions.",
        },
        "keys": publisher_keys(source, {key.lower() for key in global_keys["keys"]},
                               principals["eventSources"]["sources"]),
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--check", action="store_true", help="offline: the file is what its sources give")
    parser.add_argument("--output", type=Path, default=OUTPUT, help=argparse.SUPPRESS)
    args = parser.parse_args(argv)
    try:
        source = json.loads(SOURCE.read_text(encoding="utf-8"))
        global_keys = json.loads(GLOBAL_KEYS.read_text(encoding="utf-8"))
        principals = json.loads(PRINCIPALS.read_text(encoding="utf-8"))
        fresh = render(build(source, global_keys, principals, generator_name(__file__)))
        current = args.output.read_text(encoding="utf-8") if args.check else None
    except OSError as e:
        print(f"error: could not read a source ({e})", file=sys.stderr)
        return 2
    except (ValueError, KeyError) as e:
        print(f"error: {e}", file=sys.stderr)
        return 1
    if args.check:
        if current != fresh:
            print(f"error: {args.output} is not what its sources give; run make sns-source-owner-sync",
                  file=sys.stderr)
            return 1
        print(f"{args.output.name}: matches the vendored guide")
        return 0
    args.output.write_text(fresh, encoding="utf-8")
    shown = args.output.relative_to(REPO_ROOT) if args.output.is_relative_to(REPO_ROOT) else args.output
    print(f"wrote {shown} ({len(json.loads(fresh)['keys'])} keys)")
    return 0


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
