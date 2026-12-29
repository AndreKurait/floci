#!/usr/bin/env python3
"""Vendor the Glue request constraints of table optimizers and Iceberg tables from botocore's Apache-2.0 service model.

GlueTableOptimizers and GlueIcebergInputs check the requests of these operations through RequestConstraintCheck using
the model's types, required members, bounds, patterns and enums.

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
              "DeleteTableOptimizer", "ListTableOptimizerRuns", "CreateTable", "UpdateTable")
# What is checked of the operations on tables.
TABLE_FORMATS = {"CreateTable": "OpenTableFormatInput", "UpdateTable": "UpdateOpenTableFormatInput"}


def prepare(model: dict) -> dict:
    """The model with CreateTable and UpdateTable holding their open table format alone, and without the members whose
    shape is a document, such as the type of an Iceberg field: they take any JSON, which no constraint describes."""
    shapes = dict(model["shapes"])
    for operation, member in TABLE_FORMATS.items():
        name = model["operations"][operation]["input"]["shape"]
        shapes[name] = {"type": "structure", "members": {member: shapes[name]["members"][member]}}
    documents = {name for name, shape in shapes.items() if shape.get("document")}
    for name, shape in shapes.items():
        if shape["type"] == "structure" and any(member["shape"] in documents for member in shape["members"].values()):
            shapes[name] = {**shape, "members": {member: spec for member, spec in shape["members"].items()
                                                 if spec["shape"] not in documents}}
    return {**model, "shapes": shapes}


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, operations=OPERATIONS, prepare=prepare, rows=True)


if __name__ == "__main__":
    sys.exit(main())
