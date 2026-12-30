#!/usr/bin/env python3
"""Vendor the constraints of EventBridge's PutTargets from botocore's Apache-2.0 service model.

EventBridgeRequestShapes checks a rule's targets against them through RequestConstraintCheck. The order of an enum's
values is the order AWS answers in, which the model does not give.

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
OPERATIONS = ("PutTargets",)

# The order AWS lists the values of a violated enum in. It follows no rule, so each is taken from an answer of AWS.
ENUM_ORDER = {
    "AssignPublicIp": ["ENABLED", "DISABLED"],
    "LaunchType": ["FARGATE", "EXTERNAL", "EC2"],
    "PlacementConstraintType": ["memberOf", "distinctInstance"],
    "PlacementStrategyType": ["binpack", "random", "spread"],
    "PropagateTags": ["TASK_DEFINITION"],
}


def prepare(model: dict) -> dict:
    """The model with what AWS's answers show and it does not say."""
    shapes = model["shapes"]
    # AWS names a lower bound of 0 beside the upper one of a map's keys and values.
    for name in ("HeaderKey", "QueryStringKey", "QueryStringValue", "TargetInputPath"):
        shapes[name]["min"] = 0
    # A target's header value has neither a longest length nor a pattern.
    shapes["HeaderValue"] = {"type": "string"}
    # RequestConstraintCheck writes no value of a sensitive list, so its elements need no mark of their own.
    shapes["SqlOfSqls"] = {key: value for key, value in shapes["Sql"].items() if key != "sensitive"}
    shapes["Sqls"]["member"] = {"shape": "SqlOfSqls"}
    request_shapes.order_enum_values(model, ENUM_ORDER, request_shapes.reachable(model, OPERATIONS))
    return model


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT, description=__doc__,
                               operations=OPERATIONS, sensitive=True, prepare=prepare)


if __name__ == "__main__":
    sys.exit(main())
