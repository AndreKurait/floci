#!/usr/bin/env python3
"""Tests for fetch_secretsmanager_conditions.py, on pages in the markup of the Service Authorization Reference and the
Secrets Manager API reference."""
from __future__ import annotations

import pytest

import fetch_secretsmanager_conditions as f

KEY_ARN = "arn:${Partition}:kms:${Region}:${Account}:key/${KeyId}"
ROWS = {
    "secretsmanager:AddReplicaRegions": "Filters access by the list of Regions in which to replicate the secret",
    "secretsmanager:KmsKeyArn": "Filters access by the key ARN of the KMS key in the request",
    "secretsmanager:KmsKeyId": "Filters access by the key identifier of the KMS key in the request. Deprecated: Use "
                               "secretsmanager:KmsKeyArn",
    "secretsmanager:ModifyRotationRules": "Filters access by whether the rotation rules of the secret are to be "
                                          "modified",
    # A key a member is named as, which no page is needed for.
    "secretsmanager:Name": "Filters access by the friendly name of the secret in the request"}
# The keys of the secret itself, each with the member of DescribeSecret's answer holding it and what its page says.
STORED_ROWS = {
    "secretsmanager:SecretPrimaryRegion": "Filters access by primary region in which the secret is created if the "
                                          "secret is a multi-Region secret",
    "secretsmanager:resource/AllowRotationLambdaArn": "Filters access by the ARN of the rotation Lambda function "
                                                      "associated with the secret",
    "secretsmanager:resource/Type": "Filters access by the managed external secret type associated with the secret"}
ANSWERED = {
    "PrimaryRegion": "The Region the secret is in. If a secret is replicated to other Regions, the replicas are listed "
                     "in ReplicationStatus.",
    "RotationLambdaARN": "The ARN of the Lambda function that Secrets Manager invokes to rotate the secret.",
    "Type": "The exact string that identifies the partner that holds the external secret. For more information, see "
            "Using Secrets Manager managed external secrets."}
KEY = "The ARN, key ID, or alias of the {}KMS key that Secrets Manager uses to encrypt {}."
REPLICAS = "A list of Regions {}."
REGION = "A Region code. For a list of Region codes, see Name and code of Regions."
RULES = "A structure that defines the rotation configuration for this secret."


def row(first: str, second: str) -> str:
    return f'<tr><td><a id="key-{first}">{first}</a></td><td><p>{second}</p></td><td>ARN</td></tr>'


def page(prefix: str, rows: str) -> str:
    return (f'<p>(service prefix: <code class="code">{prefix}</code>)</p>'
            f"<table><tr><th>First</th><th>Second</th><th>Type</th></tr>{rows}</table>")


def member(of: str, name: str, said: str, kind: str = "String") -> str:
    return (f'<dt id="SecretsManager-{of}-{name}"><span class="term"><b>{name}</b></span></dt>\n            <dd>'
            f'<p>{said}</p>\n<p>Type: {kind}</p></dd>')


ARRAY = 'Array of <a href="./API_ReplicaRegionType.html">ReplicaRegionType</a> objects'
OPERATIONS = {
    "CreateSecret": member("CreateSecret-request", "AddReplicaRegions",
                           REPLICAS.format("and AWS KMS keys to replicate secrets"), ARRAY)
    + member("CreateSecret-request", "KmsKeyId", KEY.format("AWS ", "the secret value in the secret")),
    "UpdateSecret": member("UpdateSecret-request", "KmsKeyId", KEY.format("", "new secret versions")),
    "ReplicateSecretToRegions": member("ReplicateSecretToRegions-request", "AddReplicaRegions",
                                       REPLICAS.format("in which to replicate the secret"), ARRAY),
    "RotateSecret": member("RotateSecret-request", "RotationRules", RULES, "RotationRulesType object"),
    "DescribeSecret": member("DescribeSecret-request", "SecretId", "The ARN or name of the secret.")
    + "".join(member("DescribeSecret-response", name, said) for name, said in ANSWERED.items())}
REPLICA = member("Type-ReplicaRegionType", "KmsKeyId", "The ARN, key ID, or alias of the KMS key to encrypt the secret."
                 ) + member("Type-ReplicaRegionType", "Region", REGION)
INDEX = ('<a href="./list_secretsmanager.html">AWS Secrets Manager (secretsmanager)</a>'
         '<a href="./list_kms.html">AWS Key Management Service (kms)</a>')
TYPES = row("alias", "arn:${Partition}:kms:${Region}:${Account}:alias/${Alias}") + row("key", KEY_ARN)


def pages(rows: dict | None = None, index: str = INDEX, kms: str | None = None, replica: str = REPLICA,
          **operations: str) -> dict[str, str]:
    given = {**OPERATIONS, **operations}
    return {f.PAGE: page("secretsmanager", "".join(row(*each) for each in {**ROWS, **STORED_ROWS, **(rows or {})}.items())),
            f.INDEX: index, f.KMS_PAGE: page("kms", TYPES) if kms is None else kms,
            **{f"{f.API}API_{name}.html": said for name, said in given.items()},
            f"{f.API}API_ReplicaRegionType.html": replica}


def build(**changed) -> dict:
    return {entry["key"]: entry for entry in f.build(pages(**changed).__getitem__)["keys"]}


def test_each_key_is_read_from_the_member_the_operations_pages_give():
    keys = build()
    assert sorted(keys) == sorted(set(ROWS) - {"secretsmanager:Name"})
    kms = {"operations": ["CreateSecret", "UpdateSecret"], "path": "KmsKeyId"}
    # The secret's own KmsKeyId, at the request's top level, not each replica Region's.
    assert {part: keys["secretsmanager:KmsKeyId"][part] for part in kms} == kms
    assert "type" not in keys["secretsmanager:KmsKeyId"]
    arn = keys["secretsmanager:KmsKeyArn"]
    assert {part: arn[part] for part in kms} == kms
    assert (arn["service"], arn["namespace"], arn["type"], arn["arn"]) == ("AWS Key Management Service", "kms", "key",
                                                                         KEY_ARN)
    regions = keys["secretsmanager:AddReplicaRegions"]
    assert (regions["operations"], regions["path"]) == (["CreateSecret", "ReplicateSecretToRegions"],
                                                        "AddReplicaRegions.*.Region")
    rules = keys["secretsmanager:ModifyRotationRules"]
    assert (rules["operations"], rules["present"]) == (["RotateSecret"], "RotationRules")
    assert all(keys[key]["row"] == ROWS[key] for key in keys)
    assert rules["memberSentences"] == {"RotateSecret": RULES}


def test_each_key_of_the_secret_is_read_from_the_member_describe_secret_answers():
    stored = {entry["key"]: entry for entry in f.build(pages().__getitem__)["storedKeys"]}
    assert {key: (entry["operation"], entry["member"]) for key, entry in stored.items()} == {
        "secretsmanager:SecretPrimaryRegion": ("DescribeSecret", "PrimaryRegion"),
        "secretsmanager:resource/AllowRotationLambdaArn": ("DescribeSecret", "RotationLambdaARN"),
        "secretsmanager:resource/Type": ("DescribeSecret", "Type")}
    assert {key: entry["row"] for key, entry in stored.items()} == STORED_ROWS
    assert {entry["member"]: entry["memberSentence"] for entry in stored.values()} == ANSWERED


def test_a_key_of_the_secret_no_one_member_holds_is_refused():
    for key in STORED_ROWS:
        with pytest.raises(ValueError, match="gives 0 keys .* 1 members .* their wording changed"):
            build(rows={key: "Filters access by something else"})
        with pytest.raises(ValueError, match="gives 2 keys .* their wording changed"):
            build(rows={"secretsmanager:resource/Other": STORED_ROWS[key]})
    for name, said in ANSWERED.items():
        with pytest.raises(ValueError, match="gives 1 keys .* 0 members .* their wording changed"):
            build(DescribeSecret=OPERATIONS["DescribeSecret"].replace(said, "Something else."))
        with pytest.raises(ValueError, match="gives 1 keys .* 2 members .* their wording changed"):
            build(DescribeSecret=OPERATIONS["DescribeSecret"] + member("DescribeSecret-response", "Other", said))


def test_a_page_whose_words_changed_is_refused():
    for key in sorted(set(ROWS) - {"secretsmanager:Name"}):
        with pytest.raises(ValueError, match="gives 3 keys holding"):
            build(rows={key: "Filters access by something else"})
    with pytest.raises(ValueError, match="gives 5 keys holding"):
        build(rows={"secretsmanager:OtherKeyId": ROWS["secretsmanager:KmsKeyId"]})
    with pytest.raises(ValueError, match="gives no member of UpdateSecret's request"):
        build(UpdateSecret="<p>Moved</p>")
    with pytest.raises(ValueError, match="gives 0 operations a member"):
        build(RotateSecret=member("RotateSecret-request", "RotationRules", "The rules."))
    with pytest.raises(ValueError, match="gives 2 members of UpdateSecret's request"):
        build(UpdateSecret=OPERATIONS["UpdateSecret"] + OPERATIONS["UpdateSecret"].replace("KmsKeyId", "OtherKeyId"))
    with pytest.raises(ValueError, match="not one name"):
        build(UpdateSecret=OPERATIONS["UpdateSecret"].replace("KmsKeyId", "OtherKeyId"))


def test_a_replica_region_that_is_no_one_member_of_its_structure_is_refused():
    with pytest.raises(ValueError, match="0 members as a Region code"):
        build(replica=REPLICA.replace("A Region code", "A code"))
    with pytest.raises(ValueError, match="as arrays of"):
        build(ReplicateSecretToRegions=OPERATIONS["ReplicateSecretToRegions"].replace("ReplicaRegionType</a>",
                                                                                      "OtherType</a>"))


def test_a_key_whose_service_or_type_the_reference_does_not_give_is_refused():
    with pytest.raises(ValueError, match="whose page .* gives as None"):
        build(index="")
    with pytest.raises(ValueError, match="gives no resource type key of KMS an ARN"):
        build(kms=page("kms", TYPES.replace(">key<", ">otherkey<")))
    with pytest.raises(ValueError, match="gives no resource type key of KMS an ARN"):
        build(kms=page("awskms", TYPES))


def test_the_file_is_stale_when_the_pages_say_something_else():
    vendored = f.build(pages().__getitem__)
    assert not f.stale(vendored, *(pages()[url] for url in f.PAGES))
    changed = pages(kms=page("kms", TYPES.replace("KeyId", "Id")))
    assert f.stale(vendored, *(changed[url] for url in f.PAGES))
