#!/usr/bin/env python3
"""Vendor the AppConfig constraints of the profile creation, update, validation and account settings operations from botocore's
Apache-2.0 service model.

AppConfigRequestShapes checks the operations listed here through RequestConstraintCheck using the model's
types, required members, bounds, patterns and enums.

Run from anywhere in the repo:
    python3 tools/aws/regen_appconfig_shapes.py
    python3 tools/aws/regen_appconfig_shapes.py --check
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/appconfig-request-shapes.json"
MODEL = Path("appconfig/2019-10-09")

OPERATIONS = (
    "CreateConfigurationProfile",
    "DeleteConfigurationProfile",
    "DeleteEnvironment",
    "UpdateAccountSettings",
    "UpdateConfigurationProfile",
    "UpdateDeploymentStrategy",
    "UpdateEnvironment",
    "ValidateConfiguration",
)

# The order AWS lists the values of a violated enum in, from the answers recorded in
# github.com/aws/aws-emulator-evaluation-suite, wire/appconfig.
ENUM_ORDER = {
    "DeletionProtectionCheck": ["BYPASS", "APPLY", "ACCOUNT_DEFAULT"],
    "GrowthType": ["EXPONENTIAL", "LINEAR"],
}
# The enum no answer is recorded for, whose values keep the model's order.
UNRECORDED = frozenset({"ValidatorType"})
# The identifiers AWS names before the application's when both are wrong, in every answer recorded there that has two:
# GetDeployment, ListDeployments, StartDeployment and UpdateConfigurationProfile. The model lists the application first.
BEFORE_THE_APPLICATION = frozenset({"EnvironmentId", "ConfigurationProfileId"})


def prepare(model: dict) -> dict:
    names = [name for name in request_shapes.reachable(model, OPERATIONS) if name not in UNRECORDED]
    request_shapes.order_enum_values(model, ENUM_ORDER, names)
    for operation in OPERATIONS:
        shape = model["shapes"][model["operations"][operation]["input"]["shape"]]
        first = {name: member for name, member in shape["members"].items() if name in BEFORE_THE_APPLICATION}
        shape["members"] = {**first, **shape["members"]}
    return model


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, operations=OPERATIONS, prepare=prepare,
                               sensitive=True)


if __name__ == "__main__":
    sys.exit(main())
