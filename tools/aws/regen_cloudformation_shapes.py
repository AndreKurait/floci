#!/usr/bin/env python3
"""Vendor CloudFormation request constraints from botocore's Apache-2.0 service model.

CloudFormationRequestShapes checks every operation CloudFormationQueryHandler serves against them through
QueryConstraintCheck. Where AWS's emulator evaluation suite (github.com/aws/aws-emulator-evaluation-suite, CC0-1.0)
records that CloudFormation takes what the model refuses, or refuses what it takes, the recorded answer counts.

Run from anywhere in the repo:
    python3 tools/aws/regen_cloudformation_shapes.py
    python3 tools/aws/regen_cloudformation_shapes.py --check
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/cloudformation-request-shapes.json"
MODEL = Path("cloudformation/2010-05-15")

OPERATIONS = (
    "ContinueUpdateRollback",
    "CreateChangeSet",
    "CreateStack",
    "CreateStackInstances",
    "CreateStackSet",
    "DeleteChangeSet",
    "DeleteStack",
    "DeleteStackInstances",
    "DeleteStackSet",
    "DescribeChangeSet",
    "DescribeEvents",
    "DescribeOrganizationsAccess",
    "DescribeStackDriftDetectionStatus",
    "DescribeStackEvents",
    "DescribeStackInstance",
    "DescribeStackResource",
    "DescribeStackResourceDrifts",
    "DescribeStackResources",
    "DescribeStackSet",
    "DescribeStackSetOperation",
    "DescribeStacks",
    "DescribeType",
    "DetectStackDrift",
    "DetectStackResourceDrift",
    "ExecuteChangeSet",
    "GetStackPolicy",
    "GetTemplate",
    "GetTemplateSummary",
    "ListChangeSets",
    "ListExports",
    "ListStackInstances",
    "ListStackResources",
    "ListStackSetAutoDeploymentTargets",
    "ListStackSetOperationResults",
    "ListStackSetOperations",
    "ListStackSets",
    "ListStacks",
    "ListTypes",
    "RollbackStack",
    "SetStackPolicy",
    "SignalResource",
    "StopStackSetOperation",
    "UpdateStack",
    "UpdateStackInstances",
    "UpdateStackSet",
    "UpdateTerminationProtection",
    "ValidateTemplate",
)

# As CloudFormation quotes them. The model's own name three partitions, and no path of a role.
STACK_NAME_OR_ID = "[a-zA-Z][-a-zA-Z0-9]*|arn:[-a-zA-Z0-9:/._+]*"
EXECUTION_ROLE_NAME = (r"([\w+=,.@-]+)|(\u002F[\w+=,.@-]+)"
                       r"|((?:\u002F)?[\u0021-\u007F]+\u002F[\w+=,.@-]+)")

# Characters. The model documents the limit without declaring it.
TEMPLATE_BODY_MAX = 51200

# The order CloudFormation lists the values of a violated enum in, where it is recorded.
ENUM_ORDER = {
    "CallAs": ["SELF", "DELEGATED_ADMIN"],
    "DeletionMode": ["FORCE_DELETE_STACK", "STANDARD"],
    "OnFailure": ["ROLLBACK", "DELETE", "DO_NOTHING"],
    "OnStackFailure": ["ROLLBACK", "DELETE", "DO_NOTHING"],
    "PermissionModels": ["SELF_MANAGED", "SERVICE_MANAGED"],
    "RegistryType": ["HOOK", "MODULE", "RESOURCE"],
    "StackStatus": ["REVIEW_IN_PROGRESS", "CREATE_FAILED", "UPDATE_ROLLBACK_FAILED", "UPDATE_ROLLBACK_IN_PROGRESS",
                    "CREATE_IN_PROGRESS", "IMPORT_ROLLBACK_IN_PROGRESS",
                    "UPDATE_ROLLBACK_COMPLETE_CLEANUP_IN_PROGRESS", "ROLLBACK_IN_PROGRESS", "IMPORT_IN_PROGRESS",
                    "DELETE_COMPLETE", "UPDATE_COMPLETE", "UPDATE_IN_PROGRESS", "DELETE_FAILED", "IMPORT_COMPLETE",
                    "UPDATE_FAILED", "DELETE_IN_PROGRESS", "ROLLBACK_COMPLETE", "ROLLBACK_FAILED",
                    "IMPORT_ROLLBACK_COMPLETE", "UPDATE_COMPLETE_CLEANUP_IN_PROGRESS", "CREATE_COMPLETE",
                    "IMPORT_ROLLBACK_FAILED", "UPDATE_ROLLBACK_COMPLETE"],
    "TemplateStage": ["Processed", "Original"],
}


def prepare(model: dict) -> dict:
    """The model as CloudFormation applies it."""
    shapes = model["shapes"]
    # A longer token is one the service did not issue, and is answered as such.
    del shapes["NextToken"]["max"]
    shapes["StackNameOrId"]["pattern"] = STACK_NAME_OR_ID
    for operation in ("DescribeStackResources", "ListStackResources"):
        shapes[model["operations"][operation]["input"]["shape"]]["members"]["StackName"]["shape"] = "StackNameOrId"
    shapes["ExecutionRoleName"]["pattern"] = EXECUTION_ROLE_NAME
    # GetTemplateSummary alone takes a longer template.
    shapes["SummarizedTemplateBody"] = dict(shapes["TemplateBody"])
    summary = shapes[model["operations"]["GetTemplateSummary"]["input"]["shape"]]["members"]
    summary["TemplateBody"]["shape"] = "SummarizedTemplateBody"
    shapes["TemplateBody"]["max"] = TEMPLATE_BODY_MAX
    shapes["StackInstanceAccount"] = {**shapes["Account"], "min": 12}
    members = shapes[model["operations"]["DescribeStackInstance"]["input"]["shape"]]["members"]
    members["StackInstanceAccount"]["shape"] = "StackInstanceAccount"
    del shapes["TypeNamePrefix"]["pattern"]
    # A stack with too many tags is refused in words of its own, which the service writes.
    shapes["StackTags"] = {name: value for name, value in shapes["Tags"].items() if name != "max"}
    for operation in ("CreateChangeSet", "CreateStack", "UpdateStack"):
        shapes[model["operations"][operation]["input"]["shape"]]["members"]["Tags"]["shape"] = "StackTags"
    # The refusal of a second filter names each filter's shape, so the handler writes it.
    del shapes["OperationResultFilters"]["max"]
    request_shapes.order_enum_values(model, ENUM_ORDER, ENUM_ORDER)
    return request_shapes.drop_blob_and_timestamp_members(model)


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT, description=__doc__,
                               operations=OPERATIONS, prepare=prepare, rows=True)


if __name__ == "__main__":
    sys.exit(main())
