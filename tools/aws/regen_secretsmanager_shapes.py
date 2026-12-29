#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/secretsmanager-request-shapes.json from botocore's Secrets Manager model.

Secrets Manager's deserializer refuses a request body member of the wrong JSON type before the operation reads it,
and its validation layer a member that breaks the model. The Java side (`SecretsManagerJsonHandler` and
`SecretsManagerRequestShapes`) needs the body shapes to do the same, so this script keeps the input shape of every
operation and, for every shape reachable from one, its type, its constraints and the shapes of its members, list
elements or map values. A deletion's `ForceDeleteWithoutRecovery`, a policy's `BlockPublicPolicy` and a
replication's `ForceOverwriteReplicaSecret` are booleans there, which is what keeps a number from reaching a secret as
`true` while the IAM condition keys of the same members carry no value.

Some members carry less than their constraints, as Secrets Manager answers for them itself, in words of its own:
`SecretId`, a `KmsKeyId` that is too long, and in BatchGetSecretValue each of the `Filters`, a `SecretIdList` or a
`NextToken` that is too long and a `MaxResults` that is too high. The values of an enum come in the order AWS lists
them in.

The model is botocore's `secretsmanager/2017-10-17/service-2.json` (Apache-2.0, https://github.com/boto/botocore).
It is located, in order, at `--botocore-data`, the `local/aws/botocore` checkout, then the installed `botocore`
package, which `requirements.txt` pins so CI regenerates the same bytes.

Run from anywhere in the repo:
    python3 tools/aws/regen_secretsmanager_shapes.py            # rewrite the vendored file in place
    python3 tools/aws/regen_secretsmanager_shapes.py --check    # exit 1 when the vendored file is stale
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/secretsmanager-request-shapes.json"
MODEL = Path("secretsmanager/2017-10-17")

ENUM_ORDER = {
    "FilterNameStringType": ["all", "owning-service", "name", "tag-key", "description", "tag-value", "primary-region"],
    "ReplicaRestrictionType": ["NoRestriction", "SameOrg"],
}

# No answer of AWS to these is known, so they keep the model's order.
UNKNOWN_ORDER = {"SortByType", "SortOrderType"}


def leave_to_the_operation(model: dict) -> None:
    """Takes the constraints away of the members that Secrets Manager does not hold to the model."""
    shapes = model["shapes"]
    # A list of secrets keeps the constraints of its elements.
    shapes["SecretIdOfTheRequest"] = {"type": "string"}
    for shape in shapes.values():
        if "SecretId" in shape.get("members", {}):
            shape["members"]["SecretId"] = {"shape": "SecretIdOfTheRequest"}
    del shapes["KmsKeyIdType"]["max"]
    shapes["BatchFilterText"] = {"type": "string"}
    shapes["BatchFilterValues"] = {"type": "list", "member": {"shape": "BatchFilterText"}}
    shapes["BatchFilter"] = {"type": "structure", "members": {"Key": {"shape": "BatchFilterText"},
                                                              "Values": {"shape": "BatchFilterValues"}}}
    shapes["BatchFilters"] = {"type": "list", "max": shapes["FiltersListType"]["max"],
                              "member": {"shape": "BatchFilter"}}
    shapes["BatchNextToken"] = {"type": "string", "min": shapes["NextTokenType"]["min"]}
    shapes["BatchGetSecretValueRequest"]["members"].update(Filters={"shape": "BatchFilters"},
                                                           NextToken={"shape": "BatchNextToken"})
    del shapes["SecretIdListType"]["max"]
    del shapes["MaxResultsBatchType"]["max"]


def prepare(model: dict) -> dict:
    """The model as Secrets Manager applies it, each enum's values in the order AWS answers in."""
    leave_to_the_operation(model)
    operations = [name for name, operation in model["operations"].items() if "input" in operation]
    request_shapes.order_enum_values(model, ENUM_ORDER, [name for name in request_shapes.reachable(model, operations)
                                                         if name not in UNKNOWN_ORDER])
    return model


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT, description=__doc__,
                               constraints=True, sensitive=True, prepare=prepare)


if __name__ == "__main__":
    sys.exit(main())
