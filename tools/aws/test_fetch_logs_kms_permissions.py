"""Tests for fetch_logs_kms_permissions.py: what AWS's CloudWatch Logs pages say a log group's KMS key needs."""
import json

import pytest

import fetch_logs_kms_permissions as f

USE = ["kms:Encrypt", "kms:Decrypt", "kms:ReEncrypt*", "kms:GenerateDataKey*", "kms:Describe*"]


def caller(actions: list[str], via: str = "logs.<code>region</code>.amazonaws.com") -> str:
    statement = json.dumps({"Effect": "Allow", "Principal": {"AWS": "arn:aws:iam::account_id:role/role_name"},
                            "Action": actions, "Resource": "*",
                            "Condition": {"StringEquals": {"kms:ViaService": [via]}}})
    return f"<pre><code>{statement}</code></pre>"


def service(actions: list[str], region: str = "us-east-1") -> str:
    root = {"Sid": "Enable IAM User Permissions", "Effect": "Allow",
            "Principal": {"AWS": "arn:aws:iam::123456789012:root"}, "Action": "kms:*", "Resource": "*"}
    logs = {"Effect": "Allow", "Principal": {"Service": f"logs.{region}.amazonaws.com"}, "Action": actions,
            "Resource": "*"}
    return f"<pre>{json.dumps({'Version': '2012-10-17', 'Statement': [root, logs]})}</pre>"


GUIDE = f"""<div id="main-col-body">
<p>CloudWatch Logs now supports encryption context, using <code>kms:EncryptionContext:aws:logs:arn</code> as the key and
the ARN of the log group as the value for that key. If you have log groups</p>
<p>CloudWatch Logs decrypts this data whenever it is requested. CloudWatch Logs must have permissions for the KMS key
whenever encrypted data is requested.</p>
<p>All previously ingested data that was encrypted with the KMS key remains encrypted with the KMS key. CloudWatch Logs
can still return that data after the KMS key is disassociated, because CloudWatch Logs can still continue to reference
the key. However, if the key is later disabled, then CloudWatch Logs is unable to read the logs that were encrypted with
that key.</p>
<p>If you revoke CloudWatch Logs access to an associated key or delete an associated KMS key, your encrypted data in
CloudWatch Logs can no longer be retrieved.</p>
<pre>aws kms create-key</pre>
{service(USE)}
<p>CloudWatch Logs uses <code>kms:ViaService</code> to make calls to AWS KMS on the customer's behalf.</p>
<p>The IAM principal that calls <code>CreateLogGroup</code> with a <code>kmsKeyId</code> parameter, or calls
<code>AssociateKmsKey</code>, must have <code>kms:DescribeKey</code> permission on the specified KMS key. If the caller
does not have this permission, the API call will fail with an <code>AccessDeniedException</code>.</p>
<p>The following example key policy statement grants the minimum permissions needed to associate a KMS key with a log
group:</p>
{caller(["kms:Describe*"])}
<p>If the IAM principal also needs to read or write encrypted log data (for example, calling <code>PutLogEvents</code>,
<code>GetLogEvents</code>, <code>FilterLogEvents</code>, or <code>StartQuery</code> on a log group encrypted with a
customer managed KMS key), the principal needs additional AWS KMS permissions. The following example key policy statement
grants the full set of permissions needed for both associating a key and reading or writing encrypted log data:</p>
{caller(USE)}
<p>Next, revoke all permissions except <code>Decrypt</code> from the old key. First, enter the following command:</p>
{service(["kms:Decrypt"], "<code>region</code>")}
</div>"""
API = """<div id="main-col-body"><p>If you attempt to associate a KMS key with a log group but the KMS key does not exist
or the KMS key is disabled, you receive an <code>InvalidParameterException</code> error.</p></div>"""


def pages(guide: str = GUIDE, api: str = API) -> dict[str, str]:
    return {url: guide if url == f.GUIDE else api for url in f.SOURCES}


def test_what_a_caller_and_cloudwatch_logs_need_of_the_key_is_read() -> None:
    built = f.build(pages().__getitem__)
    assert {key: built["associate"][key] for key in ("operations", "member", "action", "error", "statement")} == {
        "operations": ["AssociateKmsKey", "CreateLogGroup"], "member": "kmsKeyId", "action": "kms:DescribeKey",
        "error": "AccessDeniedException", "statement": ["kms:Describe*"]}
    assert built["readWrite"]["operations"] == ["FilterLogEvents", "GetLogEvents", "PutLogEvents", "StartQuery"]
    assert built["readWrite"]["statement"] == USE
    assert (built["service"]["encrypting"], built["service"]["reading"]) == (USE, ["kms:Decrypt"])
    assert built["viaService"]["value"] == "logs.region.amazonaws.com"
    assert (built["context"]["key"], built["context"]["arn"]) == ("aws:logs:arn", "log group")
    assert built["unusable"]["CreateLogGroup"]["error"] == "InvalidParameterException"


@pytest.mark.parametrize("said, instead, message", [
    ("must have <code>kms:DescribeKey</code>", "may want <code>kms:DescribeKey</code>", "what associating a key needs"),
    ("grants the minimum permissions", "grants permissions", "which statement associating a key needs"),
    ("the principal needs additional", "the principal has", "what reading and writing"),
    ("whenever encrypted data is requested", "at times", "when CloudWatch Logs needs the key"),
    ("can no longer be retrieved", "is safe", "what revoking"),
    ("revoke all permissions except", "keep only", "what an old key must still allow"),
    ("is unable to read the logs", "reads the logs", "what becomes of data"),
    ("the ARN of the log group as the value", "a name as the value", "what encryption context"),
    ("to make calls to AWS KMS on", "for", "kms:ViaService"),
    ("logs.<code>region</code>.amazonaws.com\"]", "s3.region.amazonaws.com\"]", "not CloudWatch Logs' endpoint"),
    ('"Action": ["kms:Decrypt"]', '"Action": ["kms:Decrypt", "kms:Encrypt"]', "its layout changed"),
])
def test_a_page_saying_it_otherwise_is_refused(said: str, instead: str, message: str) -> None:
    assert said in GUIDE
    with pytest.raises(ValueError, match=message):
        f.build(pages(GUIDE.replace(said, instead)).__getitem__)


def test_an_api_reference_refusing_an_unusable_key_otherwise_is_refused() -> None:
    with pytest.raises(ValueError, match="how a key that does not exist"):
        f.build(pages(api=API.replace("you receive an", "nothing happens, not an")).__getitem__)


def test_a_page_giving_other_actions_is_stale() -> None:
    built = f.build(pages().__getitem__)
    assert not f.stale(built, pages())
    assert f.stale(built, pages(GUIDE.replace('"kms:Encrypt"', '"kms:EncryptAll"')))
