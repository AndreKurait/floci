#!/usr/bin/env python3
"""Vendor the Glue request constraints of table optimizers from botocore's Apache-2.0 service model.

GlueTableOptimizers checks the requests of these operations through RequestConstraintCheck using the model's types,
required members, bounds, patterns and enums.

Run from anywhere in the repo:
    python3 tools/aws/regen_glue_shapes.py
    python3 tools/aws/regen_glue_shapes.py --check
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/glue-request-shapes.json"
MODEL = Path("glue/2017-03-31")
OPERATIONS = ("CreateTableOptimizer", "GetTableOptimizer", "BatchGetTableOptimizer", "UpdateTableOptimizer",
              "DeleteTableOptimizer", "ListTableOptimizerRuns")


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, operations=OPERATIONS)


if __name__ == "__main__":
    sys.exit(main())
