#!/usr/bin/env python3
"""Vendor Elastic Load Balancing v2 request constraints from botocore's Apache-2.0 service model.

ElbV2RequestShapes checks every operation against them through QueryConstraintCheck. AWS's emulator evaluation suite
(github.com/aws/aws-emulator-evaluation-suite, CC0-1.0) records the messages and the order of an enum's values.

Run from anywhere in the repo:
    python3 tools/aws/regen_elbv2_shapes.py
    python3 tools/aws/regen_elbv2_shapes.py --check
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/elbv2-request-shapes.json"
MODEL = Path("elbv2/2015-12-01")

# The order Elastic Load Balancing lists the values of a violated enum in, where it is recorded and isn't the model's.
ENUM_ORDER = {
    "DescribeTargetHealthInputIncludeEnum": ["All", "AnomalyDetection"],
    "LoadBalancerTypeEnum": ["gateway", "network", "application"],
    "ProtocolEnum": ["UDP", "TCP", "TCP_UDP", "GENEVE", "HTTP", "HTTPS", "TLS", "TCP_QUIC", "QUIC"],
    "TargetTypeEnum": ["lambda", "ip", "instance", "alb"],
}


def prepare(model: dict) -> dict:
    """The model as Elastic Load Balancing applies it."""
    request_shapes.order_enum_values(model, ENUM_ORDER, ENUM_ORDER)
    return model


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT, description=__doc__,
                               constraints=True, prepare=prepare)


if __name__ == "__main__":
    sys.exit(main())
