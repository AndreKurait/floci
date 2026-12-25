#!/usr/bin/env python3
"""Vendor the Cost Explorer request constraints of cost categories from botocore's Apache-2.0 service model.

CostCategoryRequestShapes checks the requests of these operations through RequestConstraintCheck using the
model's types, required members, bounds, patterns and enums.

Run from anywhere in the repo:
    python3 tools/aws/regen_ce_shapes.py
    python3 tools/aws/regen_ce_shapes.py --check
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/ce-request-shapes.json"
MODEL = Path("ce/2017-10-25")
OPERATIONS = ("CreateCostCategoryDefinition", "DescribeCostCategoryDefinition", "UpdateCostCategoryDefinition",
              "DeleteCostCategoryDefinition", "ListCostCategoryDefinitions", "ListCostCategoryResourceAssociations",
              "GetCostCategories")


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, operations=OPERATIONS)


if __name__ == "__main__":
    sys.exit(main())
