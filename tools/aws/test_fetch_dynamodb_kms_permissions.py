"""Tests for fetch_dynamodb_kms_permissions.py: what AWS's pages say a table's KMS key needs of a DynamoDB caller."""
import json

import pytest

import fetch_dynamodb_kms_permissions as f

EVENT = {"eventName": "CreateGrant", "awsRegion": "us-west-2", "requestParameters": {
    "keyId": "1234abcd-12ab-34cd-56ef-1234567890ab", "retiringPrincipal": "dynamodb.us-west-2.amazonaws.com",
    "constraints": {"encryptionContextSubset": {"aws:dynamodb:tableName": "Books",
                                                "aws:dynamodb:subscriberId": "111122223333"}},
    "granteePrincipal": "dynamodb.us-west-2.amazonaws.com", "operations": ["DescribeKey", "Decrypt"]}}
POLICY = {"Version": "2012-10-17", "Statement": [
    {"Effect": "Allow", "Principal": {"AWS": "arn:aws:iam::111122223333:user/db-lead"}, "Action": ["kms:Decrypt"],
     "Resource": "*", "Condition": {"StringLike": {"kms:ViaService": "dynamodb.*.amazonaws.com"}}}]}

NOTES = f"""<div id="main-col-body">
<p>When you select a customer managed key to protect a DynamoDB table, DynamoDB gets permission to use the KMS key on
behalf of the principal who makes the selection. That principal, a user or role, must have the permissions on the KMS
key that DynamoDB requires.</p>
<p>At a minimum, DynamoDB requires the following permissions on a customer managed key:</p>
<div class="itemizedlist"><ul><li><p><code>kms:Encrypt</code></p></li><li><p><code>kms:Decrypt</code></p></li>
<li><p><code>kms:ReEncrypt</code>* (for kms:ReEncryptFrom and kms:ReEncryptTo)</p></li>
<li><p><code>kms:CreateGrant</code></p></li></ul></div>
<p>The <code>kms:ViaService</code> condition key allows the permissions only when the request comes from DynamoDB on
behalf of the principals listed in the policy statement.</p>
<pre>{json.dumps(POLICY)}</pre>
<p>When you specify a KMS key by using a key alias, DynamoDB resolves the alias to the underlying KMS key ID at the time
you set it and associates that KMS key with the table.</p>
<p>AWS will still need the original key to decrypt the data before encrypting it with the new key.</p>
<p>Any existing on-demand backups remain encrypted with the customer managed key that was used when those backups were
created. You will need that same key to restore those backups.</p>
<p>The key is <code>aws:dynamodb:tableName</code>. The value is the name of the table.</p>
<p>The key is <code>aws:dynamodb:subscriberId</code>. The value is the account ID.</p>
<p>When you access an encrypted DynamoDB table, DynamoDB needs to decrypt the table key so that it can decrypt the keys
below it in the hierarchy. It then decrypts the data in the table. To decrypt the table key. DynamoDB sends a
<code>Decrypt</code> request to AWS KMS that specifies the KMS key for the table.</p>
<p>The user is the principal in your AWS account who is accessing the table.</p>
<p>The grants that DynamoDB creates are specific to a table. The principal in the <code>CreateGrant</code> request is the
user who created the table.</p>
<pre>{json.dumps(EVENT)}</pre>
</div>"""
OTHERS = {
    f.HOW: "Setting the state of the customer managed key to disabled or scheduling it for deletion prevents all users "
           "and the DynamoDB service from being able to encrypt or decrypt data and to perform read and write operations "
           "on the table.",
    f.BULK: "For a table encrypted with a customer managed key, the caller needs kms:Decrypt on that key. If the caller "
            "does not have it, StartBulkPutItems returns an AccessDeniedException and no operation starts. For reading "
            "from or writing to an encrypted table, the caller needs the same AWS KMS permissions documented for PutItem "
            "on encrypted tables.",
    f.EXPORT: "If the table or bucket you're exporting to is encrypted with customer managed keys, that KMS key's "
              "policies must give DynamoDB permission to use it. This permission is given through the IAM User/Role that "
              "triggers the export job. You must call ExportTableToPointInTime as a principal in the same AWS account as "
              "the source table.",
    f.IMPORT: "When creating the new table for import, if you select an encryption at rest key that is not owned by "
              "DynamoDB then you must provide the AWS KMS permissions required to operate a DynamoDB table encrypted with "
              "customer managed keys.",
    f.VECTOR: "DynamoDB encrypts vector data at rest using the same encryption as the base table. The vector index "
              "inherits the table's encryption configuration, whether that is an AWS owned key, an AWS managed key, or a "
              "customer managed key in AWS KMS. Requires dynamodb:SearchVectors permission on the index resource.",
    f.IAM_KEYS: "In this case, the aws:CalledVia key in the request context includes cloudformation.amazonaws.com and "
                "dynamodb.amazonaws.com, in that order.",
}


def pages(notes: str = NOTES, **changed: str) -> dict[str, str]:
    said = {**OTHERS, **{getattr(f, name): page for name, page in changed.items()}}
    return {f.NOTES: notes, **{url: f'<div id="main-col-body"><p>{page}</p></div>' for url, page in said.items()}}


def test_what_choosing_a_tables_key_and_accessing_the_table_need_is_read() -> None:
    built = f.build(pages().__getitem__)
    assert built["select"]["actions"] == ["kms:Encrypt", "kms:Decrypt", "kms:ReEncryptFrom", "kms:ReEncryptTo",
                                          "kms:CreateGrant"]
    assert built["access"]["action"] == "kms:Decrypt"
    grant = {key: value for key, value in built["grant"].items() if key != "sentence"}
    assert grant == {"action": "kms:CreateGrant", "granteePrincipal": "dynamodb.<Region>.amazonaws.com",
                     "retiringPrincipal": "dynamodb.<Region>.amazonaws.com", "operations": ["DescribeKey", "Decrypt"],
                     "constraint": "encryptionContextSubset",
                     "constraintKeys": ["aws:dynamodb:subscriberId", "aws:dynamodb:tableName"]}
    assert {key: pair["holds"] for key, pair in built["context"].items()} == {
        "aws:dynamodb:tableName": "name of the table", "aws:dynamodb:subscriberId": "account ID"}
    assert built["viaService"]["value"] == "dynamodb.*.amazonaws.com"
    assert (built["bulk"]["operation"], built["bulk"]["as"]) == ("StartBulkPutItems", "PutItem")
    assert (built["export"]["operation"], built["vectorIndex"]["operation"]) == ("ExportTableToPointInTime",
                                                                                "SearchVectors")
    assert built["calledVia"]["service"] == "dynamodb.amazonaws.com"


@pytest.mark.parametrize("said, instead, message", [
    ("must have the permissions", "needs no permissions", "whose permissions a table's key needs"),
    ("At a minimum, DynamoDB requires", "DynamoDB may use", "no longer lists the permissions"),
    ("(for kms:ReEncryptFrom and kms:ReEncryptTo)", "", "which is not one action or the two"),
    ("sends a\n<code>Decrypt</code> request", "asks for a decryption", "on a table's access"),
    ("who is accessing the table", "who owns the table", "whose request it is"),
    ("is the\nuser who created the table", "is DynamoDB", "who creates the table's grant"),
    ("The value is the name of the table", "The value is the ARN of the table", "which key holds the name of the table"),
    ('"eventName": "CreateGrant"', '"eventName": "Decrypt"', "0 examples of a CreateGrant event"),
    ('"granteePrincipal": "dynamodb.us-west-2.amazonaws.com"', '"granteePrincipal": "s3.us-west-2.amazonaws.com"',
     "not DynamoDB in its Region"),
    ('"operations": ["DescribeKey", "Decrypt"]', '"operations": []', "a grant other than"),
    ('"kms:ViaService": "dynamodb.*.amazonaws.com"', '"kms:CallerAccount": "111122223333"', "the kms:ViaService values"),
    ("resolves the alias", "keeps the alias", "when an alias is resolved"),
    ("still need the original key", "no longer need the original key", "that a changed key is still needed"),
    ("You will need that same key", "You can use another key", "which key a backup is restored with"),
])
def test_a_page_saying_it_otherwise_is_refused(said: str, instead: str, message: str) -> None:
    assert said in NOTES
    with pytest.raises(ValueError, match=message):
        f.build(pages(NOTES.replace(said, instead)).__getitem__)


@pytest.mark.parametrize("page, message", [
    ("HOW", "what an unusable key prevents"), ("BULK", "what a bulk write needs"),
    ("EXPORT", "whose permission an export uses"), ("IMPORT", "what an import into a table needs"),
    ("VECTOR", "how a vector index is encrypted"), ("IAM_KEYS", "hold aws:CalledVia"),
])
def test_another_page_no_longer_saying_it_is_refused(page: str, message: str) -> None:
    with pytest.raises(ValueError, match=message):
        f.build(pages(**{page: "Nothing of the kind."}).__getitem__)


def test_a_page_giving_other_permissions_is_stale() -> None:
    built = f.build(pages().__getitem__)
    assert not f.stale(built, pages())
    assert f.stale(built, pages(NOTES.replace("<code>kms:Encrypt</code>", "<code>kms:EncryptAll</code>")))
