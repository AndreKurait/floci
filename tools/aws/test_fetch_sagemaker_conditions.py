#!/usr/bin/env python3
"""Tests for fetch_sagemaker_conditions.py, on pages in the Service Authorization Reference's and the SageMaker API
reference's markup."""
from __future__ import annotations

import json

import pytest

import fetch_sagemaker_conditions as f

MODEL = "arn:${Partition}:sagemaker:${Region}:${Account}:model/${ModelName}"
LIFECYCLE = ("arn:${Partition}:sagemaker:${Region}:${Account}:notebook-instance-lifecycle-config/"
             "${NotebookInstanceLifecycleConfigName}")
KEY = "arn:${Partition}:kms:${Region}:${Account}:key/${KeyId}"
ATTACHED = ("The Amazon Resource Name (ARN) of a KMS key that SageMaker uses to encrypt data on the storage volume "
            "attached to the instance.")
SAID = {
    "CreateDomain": {
        "HomeEfsFileSystemKmsKeyId": "<p><em>This member has been deprecated.</em></p>"
                                     "<p>This parameter has been deprecated. Use KmsKeyId.</p>",
        "KmsKeyId": "<p>SageMaker AI uses AWS KMS to encrypt EFS and EBS volumes attached to the domain with an AWS "
                    "managed key by default. For more control, specify a customer managed key.</p>"},
    "CreateEndpointConfig": {"KmsKeyId": f"<p>{ATTACHED}</p><p>The KmsKeyId can be any of the following formats:</p>"},
    "CreateNotebookInstance": {"KmsKeyId": f"<p>{ATTACHED} The key must be enabled.</p>"},
}


def row(name: str, said: str) -> str:
    return f'<tr><td><p><a>{name}</a></p></td><td><p>{said}</p></td><td><p>ArrayOfString</p></td></tr>'


def key_said(name: str) -> str:
    kms = f.RESOURCES.get(name, ("",))[0] == "kms"
    return f"Filters access by the {f.KEYS[name][0]} in the request." + (f" {f.KMS_ROW}" if kms else "")


def pages(**changed: str) -> dict[str, str]:
    """The pages as they stand, but for the rows of the keys named and the API page of an operation named."""
    keys = "".join(row(f"sagemaker:{name}", changed.get(name, key_said(name))) for name in f.KEYS)
    types = row("model", MODEL) + row("notebook-instance-lifecycle-config", LIFECYCLE)
    found = {f.PAGE: f"<table>{keys}</table><table>{types}</table>",
             f.KMS_PAGE: f"<table>{row('key', changed.get('kms', KEY))}</table>"}
    for operation, members in SAID.items():
        found[f"{f.API}API_{operation}.html"] = changed.get(operation, "".join(
            f'<dt id="sagemaker-{operation}-request-{member}"><a>{member}</a></dt> <dd>{said}</dd>'
            for member, said in members.items()))
    return found


def built(**changed: str) -> dict[str, dict]:
    return {entry["key"]: entry for entry in f.build(pages(**changed).__getitem__)["keys"]}


def test_each_key_is_given_the_names_of_the_members_holding_it():
    keys = built()
    assert list(keys) == [f"sagemaker:{name}" for name in sorted(f.KEYS)]
    assert keys["sagemaker:InstanceTypes"] == {
        "key": "sagemaker:InstanceTypes", "anywhere": ["InstanceType", "InstanceTypes"],
        "row": "Filters access by the list of all instance types in the request."}
    assert keys["sagemaker:OutputKmsKeyArn"]["anywhere"] == ["*Output*.KmsKeyId"]


def test_a_key_holding_an_arn_is_given_the_type_its_members_name():
    keys = built()
    assert {part: keys["sagemaker:ModelArn"][part] for part in ("type", "arn")} == {"type": "model", "arn": MODEL}
    assert "namespace" not in keys["sagemaker:ModelArn"]
    assert keys["sagemaker:NotebookInstanceLifecycleConfigArns"]["arn"] == LIFECYCLE
    for name in ("DomainSharingOutputKmsKeyArn", "OutputKmsKeyArn", "VolumeKmsKeyArn"):
        assert {part: keys[f"sagemaker:{name}"][part] for part in ("type", "arn", "namespace")} == {
            "type": "key", "arn": KEY, "namespace": "kms"}
    assert "type" not in keys["sagemaker:VpcSubnets"]


def test_the_top_level_key_of_an_operations_volumes_comes_with_what_its_page_says():
    volume = built()["sagemaker:VolumeKmsKeyArn"]
    assert volume["paths"] == {"CreateDomain": ["HomeEfsFileSystemKmsKeyId", "KmsKeyId"],
                               "CreateEndpointConfig": ["KmsKeyId"], "CreateNotebookInstance": ["KmsKeyId"]}
    assert volume["says"]["CreateNotebookInstance"] == {"KmsKeyId": ATTACHED}
    assert volume["says"]["CreateDomain"]["HomeEfsFileSystemKmsKeyId"] == (
        "This parameter has been deprecated. Use KmsKeyId.")


def test_a_page_saying_something_else_is_refused():
    with pytest.raises(ValueError, match="says of sagemaker:NetworkIsolation 'Filters access by the network'"):
        built(NetworkIsolation="Filters access by the network")
    # A KMS key whose row no longer asks for the key's ARN.
    with pytest.raises(ValueError, match="says of sagemaker:VolumeKmsKeyArn"):
        built(VolumeKmsKeyArn="Filters access by the volume kms key in the request.")
    with pytest.raises(ValueError, match="gives no resource type key an ARN"):
        built(kms="none")
    with pytest.raises(ValueError, match="API_CreateEndpointConfig.html no longer says of KmsKeyId"):
        built(CreateEndpointConfig='<dt id="sagemaker-CreateEndpointConfig-request-KmsKeyId"></dt> '
                                   '<dd><p>The key of the output.</p></dd>')


def test_the_vendored_file_gives_every_key_the_script_reads():
    vendored = json.loads(f.OUTPUT.read_text())
    assert {entry["key"]: tuple(entry["anywhere"]) for entry in vendored["keys"]} == {
        f"sagemaker:{name}": members for name, (_, members) in f.KEYS.items()}
    assert vendored["_source"]["pages"] == list(f.PAGES)
    assert all(f.KEYS[entry["key"].split(":")[1]][0] in entry["row"] for entry in vendored["keys"])
