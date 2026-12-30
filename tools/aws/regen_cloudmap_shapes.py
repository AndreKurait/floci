#!/usr/bin/env python3
"""Vendor Cloud Map request constraints from botocore's Apache-2.0 service model.

CloudMapRequestShapes checks the operations listed here through RequestConstraintCheck using the
model's types, required members, bounds, patterns and enums.

Run from anywhere in the repo:
    python3 tools/aws/regen_cloudmap_shapes.py
    python3 tools/aws/regen_cloudmap_shapes.py --check
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/cloudmap-request-shapes.json"
MODEL = Path("servicediscovery/2017-03-14")

OPERATIONS = (
    "DeleteServiceAttributes",
    "DiscoverInstances",
    "DiscoverInstancesRevision",
    "GetServiceAttributes",
    "UpdateHttpNamespace",
    "UpdateInstanceCustomHealthStatus",
    "UpdatePrivateDnsNamespace",
    "UpdatePublicDnsNamespace",
    "UpdateService",
    "UpdateServiceAttributes",
)
# The order AWS lists the values of HealthStatus in, which the model does not:
# github.com/aws/aws-emulator-evaluation-suite, discover-instances-invalid-health-status-rejected.
ENUM_ORDER = {"HealthStatusFilter": ["ALL", "UNHEALTHY", "HEALTHY_OR_ELSE_ALL", "HEALTHY"]}


def prepare(model: dict) -> dict:
    request_shapes.order_enum_values(model, ENUM_ORDER, ENUM_ORDER)
    return model


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, operations=OPERATIONS, prepare=prepare)


if __name__ == "__main__":
    sys.exit(main())
