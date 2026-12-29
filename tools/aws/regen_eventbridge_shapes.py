#!/usr/bin/env python3
"""Vendor the EventBridge request constraints from botocore's Apache-2.0 service model.

EventBridgeRequestShapes checks every request against them through RequestConstraintCheck. The order of an enum's values
and of a structure's members is the order AWS answers in, which the model does not give.

Run from anywhere in the repo:
    python3 tools/aws/regen_eventbridge_shapes.py
    python3 tools/aws/regen_eventbridge_shapes.py --check
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/eventbridge-request-shapes.json"
MODEL = Path("events/2015-10-07")

# The order AWS lists the values of a violated enum in. It follows no rule, so each is taken from an answer of AWS.
ENUM_ORDER = {
    "ArchiveState": ["CREATE_FAILED", "ENABLED", "UPDATING", "UPDATE_FAILED", "CREATING", "DISABLED"],
    "AssignPublicIp": ["ENABLED", "DISABLED"],
    "ConnectionAuthorizationType": ["BASIC", "OAUTH_CLIENT_CREDENTIALS", "API_KEY"],
    "IncludeDetail": ["FULL", "NONE"],
    "LaunchType": ["FARGATE", "EXTERNAL", "EC2"],
    "Level": ["TRACE", "ERROR", "INFO", "OFF"],
    "PlacementConstraintType": ["memberOf", "distinctInstance"],
    "PlacementStrategyType": ["binpack", "random", "spread"],
    "PropagateTags": ["TASK_DEFINITION"],
    "ReplayState": ["STARTING", "COMPLETED", "CANCELLING", "CANCELLED", "FAILED", "RUNNING"],
    "RuleState": ["ENABLED_WITH_ALL_CLOUDTRAIL_MANAGEMENT_EVENTS", "ENABLED", "DISABLED"],
}

# No answer of AWS to these is known, so they keep the model's order.
UNKNOWN_ORDER = {"ApiDestinationHttpMethod", "ConnectionOAuthHttpMethod", "ConnectionState", "ReplicationState"}


def correct_constraints(model: dict) -> None:
    """Sets what AWS's answers show and the model does not say."""
    shapes = model["shapes"]
    # AWS names a lower bound of 0 beside the upper one.
    for name in ("HeaderKey", "QueryStringKey", "QueryStringValue"):
        shapes[name]["min"] = 0
    # A target's header value has neither a longest length nor a pattern.
    shapes["HeaderValue"] = {"type": "string"}
    # An event bus gives its dead-letter queue up for an empty ARN. A target's keeps the model's bounds.
    shapes["EventBusDeadLetterArn"] = {key: value for key, value in shapes["ResourceArn"].items() if key != "min"}
    shapes["EventBusDeadLetterConfig"] = {**shapes["DeadLetterConfig"],
                                          "members": {"Arn": {"shape": "EventBusDeadLetterArn"}}}
    for request in ("CreateEventBusRequest", "UpdateEventBusRequest"):
        shapes[request]["members"]["DeadLetterConfig"] = {"shape": "EventBusDeadLetterConfig"}


def prepare(model: dict) -> dict:
    """The model with each enum's values and each structure's members in the order AWS answers in."""
    request_shapes.drop_timestamp_members(model)
    correct_constraints(model)
    # RequestConstraintCheck writes no value of a sensitive list, so its elements need no mark of their own.
    model["shapes"]["SqlOfSqls"] = {key: value for key, value in model["shapes"]["Sql"].items() if key != "sensitive"}
    model["shapes"]["Sqls"]["member"] = {"shape": "SqlOfSqls"}
    operations = [name for name, operation in model["operations"].items() if "input" in operation]
    request_shapes.order_enum_values(model, ENUM_ORDER, [name for name in request_shapes.reachable(model, operations)
                                                         if name not in UNKNOWN_ORDER])
    # AWS quotes a structure of a list with its members in the model's order.
    quoted = {shape["member"]["shape"] for shape in model["shapes"].values() if shape["type"] == "list"}
    request_shapes.order_members_as_hash_map(model, {name: list(model["shapes"][name]["members"]) for name in quoted
                                                     if model["shapes"][name]["type"] == "structure"})
    return model


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, constraints=True, sensitive=True, prepare=prepare,
                               rows=True)


if __name__ == "__main__":
    sys.exit(main())
