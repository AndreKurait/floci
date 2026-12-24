#!/usr/bin/env python3
"""Vendor the constraints of the requests that set a user pool's risk configuration and classic hosted UI branding from
botocore's Apache-2.0 Cognito user pools model.

CognitoRequestShapes checks the operations listed here through RequestConstraintCheck using the model's types,
required members, bounds, patterns and enums.

Run from anywhere in the repo:
    python3 tools/aws/regen_cognito_shapes.py
    python3 tools/aws/regen_cognito_shapes.py --check
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/cognito-request-shapes.json"
MODEL = Path("cognito-idp/2016-04-18")

OPERATIONS = ("DescribeRiskConfiguration", "GetUICustomization", "SetRiskConfiguration", "SetUICustomization")


def prepare(model: dict) -> dict:
    """The model without the patterns of a user pool's and an app client's id, which Floci lets a tag choose, and
    without blobs, which `RequestConstraintCheck` does not parse."""
    for name in ("UserPoolIdType", "ClientIdType"):
        del model["shapes"][name]["pattern"]
    return request_shapes.drop_blob_and_timestamp_members(model)


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, operations=OPERATIONS, prepare=prepare)


if __name__ == "__main__":
    sys.exit(main())
