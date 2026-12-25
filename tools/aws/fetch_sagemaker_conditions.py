#!/usr/bin/env python3
"""Vendor which request members carry each Amazon SageMaker condition key not named as its member into
tools/aws/sources/sagemaker-condition-keys.json, a source of the request condition key table.

The Service Authorization Reference's table of the keys SageMaker defines says what each holds of a request, in words
that are those of its members, and its table of actions lists the same keys on CreateTrainingJob, CreateEndpointConfig,
CreateDomain and some thirty more operations, whose requests hold those members at different depths:

    sagemaker:InstanceTypes     Filters access by the list of all instance types associated with the resource in the
                                request
    sagemaker:NetworkIsolation  Filters access by the network isolation associated with the resource in the request
    sagemaker:VolumeKmsKeyArn   Filters access by the volume kms key associated with the resource in the request. The
                                ARN of the key-id must be used

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_sagemaker.html

So a key is given by its members' names (`anywhere`), read wherever the request of an operation the reference lists the
key on holds one: `InstanceType` of a training job's cluster, of each instance group of it and of each variant of an
endpoint configuration. A member whose name alone says less is given with that of the structure holding it
(`ServerlessConfig.MaxConcurrency`), `*` standing for any letters: `*Output*.KmsKeyId`, the key encrypting what a job
puts out, `OutputDataConfig`'s or `ProcessingOutputConfig`'s. Three operations name the key of their storage volumes
`KmsKeyId`, at the top level of their request, as their pages say:

    SageMaker AI uses AWS KMS to encrypt EFS and EBS volumes attached to the domain with an AWS managed key by default.
    The Amazon Resource Name (ARN) of a AWS Key Management Service key that SageMaker uses to encrypt data on the
    storage volume attached to the ML compute instance that hosts the endpoint.

    https://docs.aws.amazon.com/sagemaker/latest/APIReference/API_CreateDomain.html
    https://docs.aws.amazon.com/sagemaker/latest/APIReference/API_CreateEndpointConfig.html
    https://docs.aws.amazon.com/sagemaker/latest/APIReference/API_CreateNotebookInstance.html

CreateDomain's older name for it, `HomeEfsFileSystemKmsKeyId`, is read too: its page says "Use KmsKeyId", and the
reference that its own key "has been replaced by sagemaker:VolumeKmsKeyArn".

A key holding the ARN of a resource a member gives otherwise is given that resource's type: KMS's `key`, which a member
gives by its ID, an alias or an ARN, and SageMaker's `model` and `notebook-instance-lifecycle-config`, which one gives
by its name.

    key    arn:${Partition}:kms:${Region}:${Account}:key/${KeyId}
    model  arn:${Partition}:sagemaker:${Region}:${Account}:model/${ModelName}

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_kms.html

This script copies the rows, the sentences and the ARNs as they stand, and fails where a page no longer gives one of
them. Left out are the keys whose row does not say what of a request they hold (`sagemaker:DirectGatedModelAccess`,
`sagemaker:WorkteamType`) and the KMS keys the reference calls deprecated and lists on no action.

Run from anywhere in the repo:
    python3 tools/aws/fetch_sagemaker_conditions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_sagemaker_conditions.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import http_fetch
import vendored_sources
from fetch_bedrock_guardrail_conditions import inline
from fetch_eks_conditions import fetch_url, key_rows
from fetch_s3_conditions import REFERENCE, TYPE_RE

PAGE = REFERENCE + "list_sagemaker.html"
KMS_PAGE = REFERENCE + "list_kms.html"
API = "https://docs.aws.amazon.com/sagemaker/latest/APIReference/"
# The members at the top level of a request that hold the key of a storage volume, and the sentence its page says so in.
ATTACHED_RE = re.compile(r"The Amazon Resource Name \(ARN\) of [^.]* to encrypt data on the storage volume attached to "
                         r"[^.]*\.")
VOLUME_KEYS = {
    "CreateDomain": {"HomeEfsFileSystemKmsKeyId": re.compile(r"This parameter has been deprecated\. Use KmsKeyId\."),
                     "KmsKeyId": re.compile(r"[^.]* to encrypt EFS and EBS volumes attached to the domain [^.]*\.")},
    "CreateEndpointConfig": {"KmsKeyId": ATTACHED_RE},
    "CreateNotebookInstance": {"KmsKeyId": ATTACHED_RE},
}
PAGES = (PAGE, KMS_PAGE, *(f"{API}API_{operation}.html" for operation in VOLUME_KEYS))
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/sagemaker-condition-keys.json"
# What --verify compares, the file's date aside.
FIELDS = ("keys",)

KEY_RE = re.compile(r"^sagemaker:[A-Za-z]+$")
# Each key's words in its row, and the members holding what they name.
KEYS: dict[str, tuple[str, tuple[str, ...]]] = {
    "AcceleratorTypes": ("list of all accelerator types", ("AcceleratorType", "AcceleratorTypes")),
    "DomainSharingOutputKmsKeyArn": ("Domain sharing output KMS key", ("SharingSettings.S3KmsKeyId",)),
    "FileSystemDirectoryPath": ("file system directory path", ("FileSystemDataSource.DirectoryPath",)),
    "ImageArns": ("list of all image arns", ("SageMakerImageArn",)),
    "ImageVersionArns": ("list of all image version arns", ("SageMakerImageVersionArn",)),
    "InstanceTypes": ("list of all instance types", ("InstanceType", "InstanceTypes")),
    "InterContainerTrafficEncryption": ("inter container traffic encryption",
                                        ("EnableInterContainerTrafficEncryption",)),
    "KeepAlivePeriod": ("keep-alive period", ("KeepAlivePeriodInSeconds",)),
    "ModelArn": ("model arn", ("ModelName", "ModelNameOverride")),
    "ModelMonitorJobDefinitionName": ("name of the monitoring job definition", ("MonitoringJobDefinitionName",)),
    "NetworkIsolation": ("network isolation", ("EnableNetworkIsolation",)),
    "NotebookInstanceLifecycleConfigArns": ("list of notebook instance lifecycle configuration ARNs",
                                            ("LifecycleConfigName",)),
    "OutputKmsKeyArn": ("output kms key", ("*Output*.KmsKeyId",)),
    "ServerlessMaxConcurrency": ("maximum concurrency used for Serverless inference",
                                 ("ServerlessConfig.MaxConcurrency",)),
    "ServerlessMemorySize": ("memory size used for Serverless inference", ("ServerlessConfig.MemorySizeInMB",)),
    "StudioLifecycleConfigArns": ("list of lifecycle configuration ARNs",
                                  ("BuiltInLifecycleConfigArn", "LifecycleConfigArn", "LifecycleConfigArns")),
    "VolumeKmsKeyArn": ("volume kms key", ("VolumeKmsKeyId",)),
    "VpcSecurityGroupIds": ("list of all VPC security group ids", ("SecurityGroupIds", "SecurityGroups")),
    "VpcSubnets": ("list of all VPC subnets", ("SubnetId", "SubnetIds", "Subnets")),
}
# The keys holding the ARN of a resource their members give otherwise, by the service and the type of it.
RESOURCES = {
    "DomainSharingOutputKmsKeyArn": ("kms", "key"),
    "ModelArn": ("sagemaker", "model"),
    "NotebookInstanceLifecycleConfigArns": ("sagemaker", "notebook-instance-lifecycle-config"),
    "OutputKmsKeyArn": ("kms", "key"),
    "VolumeKmsKeyArn": ("kms", "key"),
}
KMS_ROW = "The ARN of the key-id must be used"
# A member of an operation's request on its page, with what the page says of it.
MEMBER = r'<dt id="sagemaker-{operation}-request-{member}">.*?</dt>\s*<dd>(?P<said>.*?)</dd>'


def resource(fetch, namespace: str, kind: str) -> dict:
    """The resource type `kind` of a service with its ARN, as the reference's page of the service gives it."""
    url = {"kms": KMS_PAGE, "sagemaker": PAGE}[namespace]
    arn = dict(key_rows(fetch(url), TYPE_RE, url)).get(kind, "")
    if not arn.startswith("arn:"):
        raise ValueError(f"{url} gives no resource type {kind} an ARN: its layout changed")
    return {"type": kind, "arn": arn, **({"namespace": namespace} if namespace != "sagemaker" else {})}


def volume_keys(fetch) -> dict[str, dict[str, str]]:
    """The sentence the page of each operation of `VOLUME_KEYS` gives each of its members in."""
    found: dict[str, dict[str, str]] = {}
    for operation, members in VOLUME_KEYS.items():
        url = f"{API}API_{operation}.html"
        page = fetch(url)
        for member, saying in members.items():
            given = re.search(MEMBER.format(operation=operation, member=member), page, re.S)
            said = saying.search(inline(given.group("said"))) if given else None
            if said is None:
                raise ValueError(f"{url} no longer says of {member} '{saying.pattern}': its layout changed")
            found.setdefault(operation, {})[member] = said.group(0).strip()
    return found


def build(fetch) -> dict:
    rows = dict(key_rows(fetch(PAGE), KEY_RE, PAGE))
    volumes = volume_keys(fetch)
    keys = []
    for name, (words, members) in sorted(KEYS.items()):
        row = rows.get(f"sagemaker:{name}", "")
        held = RESOURCES.get(name)
        if words not in row or held is not None and held[0] == "kms" and KMS_ROW not in row:
            raise ValueError(f"{PAGE} says of sagemaker:{name} '{row}', not that it holds the {words}: its layout "
                             f"changed")
        entry = {"key": f"sagemaker:{name}", "anywhere": list(members), "row": row}
        if name == "VolumeKmsKeyArn":
            entry["paths"] = {operation: list(said) for operation, said in volumes.items()}
            entry["says"] = volumes
        if held is not None:
            entry.update(resource(fetch, *held))
        keys.append(entry)
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each SageMaker condition key not named as its member, with the names of the members holding its "
                    "values wherever a request has one (anywhere), the members of one operation that say so on its "
                    "page alone (paths, says), the key's row of the Service Authorization Reference's table of "
                    "condition keys, and the type and ARN of the resource it holds the ARN of, each copied as it "
                    "stands.",
        },
        "keys": keys,
    }


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside: what
    regen_request_condition_keys.py --verify asks of every condition source."""
    return vendored_sources.stale(vendored, build(dict(zip(PAGES, pages)).__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, PAGES, FIELDS, fetch, build,
                                "the Service Authorization Reference and the SageMaker API reference",
                                "request-condition-keys-sync", lambda built: f"{len(built['keys'])} keys")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
