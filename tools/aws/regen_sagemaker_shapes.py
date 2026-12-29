#!/usr/bin/env python3
"""Vendor the request constraints of SageMaker's notebook and model package group operations from botocore's Apache-2.0 service model.

SageMakerRequestShapes checks the requests of the notebook instance, lifecycle configuration, code
repository and model package group operations through RequestConstraintCheck using the model's types, required members, bounds,
patterns and enums.

Run from anywhere in the repo:
    python3 tools/aws/regen_sagemaker_shapes.py
    python3 tools/aws/regen_sagemaker_shapes.py --check
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/sagemaker-request-shapes.json"
MODEL = Path("sagemaker/2017-07-24")
OPERATIONS = (
    "CreateCodeRepository", "DeleteCodeRepository", "DescribeCodeRepository", "ListCodeRepositories",
    "UpdateCodeRepository",
    "CreateNotebookInstance", "DeleteNotebookInstance", "DescribeNotebookInstance", "ListNotebookInstances",
    "StartNotebookInstance", "StopNotebookInstance", "UpdateNotebookInstance",
    "CreateNotebookInstanceLifecycleConfig", "DeleteNotebookInstanceLifecycleConfig",
    "DescribeNotebookInstanceLifecycleConfig", "ListNotebookInstanceLifecycleConfigs",
    "UpdateNotebookInstanceLifecycleConfig",
    "CreateModelPackageGroup", "DeleteModelPackageGroup", "DeleteModelPackageGroupPolicy",
    "DescribeModelPackageGroup", "GetModelPackageGroupPolicy", "ListModelPackageGroups",
    "PutModelPackageGroupPolicy",
)


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT, description=__doc__,
                               operations=OPERATIONS, rows=True)


if __name__ == "__main__":
    sys.exit(main())
