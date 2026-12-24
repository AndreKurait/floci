#!/usr/bin/env python3
"""Vendor what CreateEventSourceMapping answers a function whose execution role may not make the request Lambda makes
first for a source it looks up before it maps it, an Amazon MQ broker, an Amazon MSK cluster or an Amazon DocumentDB
cluster, as AWS's own fidelity checks record it, into src/main/resources/lambda/event-source-refusals.json, which
EventSourceRefusals reads.

AWS's emulator evaluation suite verified each of these checks against real AWS ("Every fidelity test was verified
against at least two sandboxed AWS accounts, so it asserts real AWS behavior"). Each asserts the code and the exact
message a role without a permission is refused with, and that the same request is answered otherwise once the role is
granted the action it names:

    broker = (f"arn:{partition}:mq:{ctx.region}:{ctx.account}:broker:" ...)
    lam.create_event_source_mapping(FunctionName=fn, EventSourceArn=broker, ...)
    assert got == _ROLE_REFUSAL
    _set_policy(ctx, role_name, [{"Effect": "Allow", "Action": "mq:DescribeBroker", "Resource": "*"}])
    got = _poll(attempt, lambda r: r != _ROLE_REFUSAL, ...)

    https://github.com/aws/aws-emulator-evaluation-suite/tree/main/behavioral/lambda (CC0-1.0)

This script reads each check's source, never running it, and copies that refusal: the service and the resource type of
the source, from the ARN the request names; the code; the message, each value in it written as the request member it is
({EventSourceArn}); and the actions, from the message itself ("the role can perform the DescribeClusterV2 (recommended)
or DescribeCluster and GetBootstrapBrokers actions on your cluster"), as the sets each of which is enough. The action
the check grants must be one of them alone, and gives the others their namespace.

Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_lambda_source_refusals.py           # rewrite the vendored file from the checks
    python3 tools/aws/fetch_lambda_source_refusals.py --verify  # online: the file still says what they do
"""
from __future__ import annotations

import ast
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import http_fetch
import vendored_sources
from fetch_eks_conditions import fetch_url
from fetch_iam_slr_refusals import members_of, template

SUITE = "https://github.com/aws/aws-emulator-evaluation-suite/tree/main/behavioral/lambda"
RAW = "https://raw.githubusercontent.com/aws/aws-emulator-evaluation-suite/main/behavioral/lambda/"
CHECKS = (
    "check_mq_esm_role_without_describe_broker_rejected_before_the_broker_is_looked_up.py",
    "check_msk_esm_role_without_describe_cluster_rejected_before_the_cluster_is_looked_up.py",
    "check_docdb_esm_without_database_name_rejected_before_any_access_check.py",
)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/lambda/event-source-refusals.json"
SOURCES = tuple(RAW + name for name in CHECKS)
FIELDS = ("refusals",)
# "the role can perform the <actions> action(s) on your <resource>", read whole, so a message worded otherwise is
# refused rather than read short.
NEEDED_RE = re.compile(r"the role can perform the (?P<actions>[^.]+?) actions? on your [a-z]+ in IAM\.$")
ACTION_RE = re.compile(r"(?:[a-z0-9-]+:)?[A-Z][A-Za-z0-9]+")
SOURCE_RE = re.compile(r"arn:\*:(?P<service>[a-z0-9-]+):\*:\*:(?P<resource>[a-z-]+)[:/].*")


def only(name: str, what: str, found: list):
    """The one thing found of `what`, which `name`, a check, must hold once."""
    if len(found) != 1:
        raise ValueError(f"{name}: {len(found)} times {what}, not once, so the check no longer reads as it did")
    return found[0]


def calls(tree: ast.Module, name: str) -> list[ast.Call]:
    """Each call of the function or method `name`."""
    return [node for node in ast.walk(tree) if isinstance(node, ast.Call)
            and name == getattr(node.func, "attr", getattr(node.func, "id", None))]


def assigned(tree: ast.Module, name: str) -> list[ast.AST]:
    """Each value the check gives the variable `name`."""
    return [node.value for node in ast.walk(tree) if isinstance(node, ast.Assign) and len(node.targets) == 1
            and isinstance(node.targets[0], ast.Name) and node.targets[0].id == name]


def compared(node: ast.AST, operator: type) -> str | None:
    """The variable `node` compares another with by `operator`, or None when it is no such comparison."""
    if (isinstance(node, ast.Compare) and isinstance(node.left, ast.Name) and len(node.ops) == 1
            and isinstance(node.ops[0], operator) and isinstance(node.comparators[0], ast.Name)):
        return node.comparators[0].id
    return None


def granted(name: str, tree: ast.Module) -> str:
    """The one action the check gives the role between the refusal and what follows it."""
    policy = only(name, "a policy given to the role", calls(tree, "_set_policy"))
    return only(name, "a statement in that policy", [
        value.value for node in ast.walk(policy) if isinstance(node, ast.Dict)
        for key, value in zip(node.keys, node.values)
        if isinstance(key, ast.Constant) and key.value == "Action" and isinstance(value, ast.Constant)])


def alternatives(name: str, message: str, action: str) -> list[list[str]]:
    """The sets of actions `message` says the role can perform, each of which is enough, `action` one of them alone."""
    needed = NEEDED_RE.search(message)
    if needed is None:
        raise ValueError(f"{name}: the refusal {message!r} does not name the actions the role can perform")
    namespace = action.split(":", 1)[0]
    sets = [[named.strip("'") for named in either.replace(" (recommended)", "").split(" and ")]
            for either in needed.group("actions").split(" or ")]
    if not all(ACTION_RE.fullmatch(named) for either in sets for named in either):
        raise ValueError(f"{name}: the refusal {message!r} names something other than actions")
    sets = [[named if ":" in named else f"{namespace}:{named}" for named in either] for either in sets]
    if [action] not in sets:
        raise ValueError(f"{name}: the refusal {message!r} does not say that {action} is enough, which it is")
    return sets


def read_check(name: str, source: str) -> dict:
    """The refusal for want of the action the check then grants."""
    tree = ast.parse(source)
    refusal = only(name, "a wait for a refusal to end", [
        found for call in calls(tree, "_poll") for argument in call.args if isinstance(argument, ast.Lambda)
        for found in [compared(argument.body, ast.NotEq)] if found is not None])
    if not any(isinstance(node, ast.Assert) and compared(node.test, ast.Eq) == refusal for node in ast.walk(tree)):
        raise ValueError(f"{name}: the refusal is not asserted")
    answer = only(name, "the refusal", assigned(tree, refusal))
    members = members_of(only(name, "a CreateEventSourceMapping", calls(tree, "create_event_source_mapping")))
    message = template(answer.elts[1], members)
    if message is None:
        raise ValueError(f"{name}: the refusal's message holds a value the request does not pass")
    source_name = only(name, "an event source", [value for value, member in members.items()
                                                  if member == "EventSourceArn"])
    arn = "".join(part.value if isinstance(part, ast.Constant) else "*"
                  for part in only(name, "the source's ARN", assigned(tree, source_name)).values)
    named = SOURCE_RE.fullmatch(arn)
    if named is None:
        raise ValueError(f"{name}: the event source {arn} is no ARN of a resource with a type")
    return {"service": named.group("service"), "resource": named.group("resource"),
            "code": ast.literal_eval(answer.elts[0]), "message": message,
            "actions": alternatives(name, message, granted(name, tree)), "check": RAW + name}


def build(fetch) -> dict:
    return {
        "_source": {
            "suite": SUITE,
            "checks": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "What CreateEventSourceMapping answers a function whose execution role may not make the request "
                    "Lambda makes first for the source, as AWS's fidelity checks assert it, verified against real "
                    "AWS: the service and the resource type of the source's ARN, the code, the message, each value in "
                    "it written as the request member it is, and the sets of actions the message gives, each of which "
                    "is enough.",
        },
        "refusals": [read_check(name, fetch(RAW + name)) for name in CHECKS],
    }


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "AWS's evaluation suite", None,
                                lambda built: f"{len(built['refusals'])} refusals")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
