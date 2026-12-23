"""Tests for fetch_lambda_kms_permissions.py: what AWS's Lambda and AWS KMS pages say a caller needs of AWS KMS."""
import pytest

import fetch_lambda_kms_permissions as f

ENV_ENCRYPTION = """<div id="main-col-body">
<h2 id="other">Other</h2><ul><li class="listitem"><p>Not a permission.</p></li></ul>
<h2 id="managing-permissions-to-your-server-side-encryption-key">Managing permissions to your server-side encryption
KMS key</h2>
<p>No AWS KMS permissions are required for your user or the function's execution role to use the default
encryption key. To use a customer managed key, you need permission to use the key. Lambda uses your permissions
to create a grant on the key. This allows Lambda to use it for encryption.</p>
<ul class="itemizedlist"><li class="listitem"><p><code class="code">kms:ListAliases</code> – To view keys in the Lambda
console.</p></li><li class="listitem"><p><code class="code">kms:CreateGrant</code>, <code class="code">kms:Encrypt</code> –
To configure a customer managed key on a function.</p></li><li class="listitem"><p><code class="code">kms:Decrypt</code>
– To view and manage environment variables that are encrypted with a customer managed key.</p></li></ul>
<p>Users without <code class="code">Decrypt</code> permissions can still manage functions, but they can't view
environment variables or manage them in the Lambda console. To prevent a user from viewing them, add a statement.</p>
</div>"""
CONDITIONS = """<div id="main-col-body"><table>
<tr><td tabindex="-1">Amazon Kinesis</td><td tabindex="-1"><code class="code">kinesis.<code
class="replaceable">AWS_region</code>.amazonaws.com</code></td></tr>
<tr><td tabindex="-1">AWS Lambda</td><td tabindex="-1"><code class="code">lambda.<code
class="replaceable">AWS_region</code>.amazonaws.com</code></td></tr>
</table></div>"""
ZIP_ENCRYPTION = """<div id="main-col-body"><pre><code>"Condition": {
  "StringLike": {
    "kms:EncryptionContext:aws:lambda:FunctionArn": "arn:aws:lambda:us-east-1:<code class="replaceable">111122223333</code>:function:*"
  }
}</code></pre></div>"""
FILTERING = """<div id="main-col-body">
<p>By default, Lambda doesn't encrypt your filter criteria object.</p>
<p>If your filter criteria object is encrypted, Lambda redacts the value of the <code class="code">FilterCriteria</code>
field in the response of <a href="#">ListEventSourceMappings</a> calls. Instead, this field displays as null.</p>
<ul class="itemizedlist"><li class="listitem"><p><code class="code">kms:Decrypt</code> – Must be granted to the regional
Lambda service principal (<code class="code">lambda.<code class="replaceable">AWS_region</code>.amazonaws.com</code>).
This allows Lambda to decrypt data with this KMS key.</p><ul class="itemizedlist"><li class="listitem"><p>Lambda also
forwards the <code class="code">aws:lambda:FunctionArn</code> and <code class="code">aws:lambda:EventSourceArn</code>
keys and their respective values in the <a href="#">encryption context</a> when making a decryption request to KMS. You
don't need to include EventSourceArn for Self-managed Kafka event sources since they don't have an EventSourceArn.</p>
</li></ul></li><li class="listitem"><p><code class="code">kms:Decrypt</code> – Must also be granted to the principal that
intends to use the key to view the plaintext filter criteria in <a href="#">GetEventSourceMapping</a> or
<a href="#">DeleteEventSourceMapping</a> API calls.</p></li><li class="listitem"><p><code
class="code">kms:DescribeKey</code> – Provides the customer managed key details to allow the specified principal to use
the key.</p></li><li class="listitem"><p><code class="code">kms:GenerateDataKey</code> – Provides permissions for Lambda
to generate a data key to encrypt the filter criteria, on behalf of the specified principal (<a href="#">envelope
encryption</a>).</p></li></ul></div>"""
AT_REST = """<div id="main-col-body"><p>When you use a AWS KMS customer managed key to encrypt your
<a href="#">filter criteria</a> object in a <code class="code">CreateEventSourceMapping</code> or
<code class="code">UpdateEventSourceMapping</code> call, Lambda sends a <code class="code">GenerateDataKey</code> request
on your behalf to generate a data key to encrypt the filter criteria (<a href="#">envelope encryption</a>).</p></div>"""
PAGES = {f.ENV_ENCRYPTION: ENV_ENCRYPTION, f.CONDITIONS: CONDITIONS, f.ZIP_ENCRYPTION: ZIP_ENCRYPTION,
         f.FILTERING: FILTERING, f.AT_REST: AT_REST}


def test_the_actions_to_configure_the_key_and_to_view_the_variables_are_read() -> None:
    said = f.permissions(ENV_ENCRYPTION)
    assert said["configure"]["actions"] == ["kms:CreateGrant", "kms:Encrypt"]
    assert said["view"]["actions"] == ["kms:Decrypt"]
    assert said["console"]["actions"] == ["kms:ListAliases"]
    assert said["grant"] == "Lambda uses your permissions to create a grant on the key."
    assert said["withoutDecrypt"].startswith("Users without Decrypt permissions can still manage functions")


def test_a_permission_in_another_wording_or_one_missing_is_refused() -> None:
    with pytest.raises(ValueError, match="none of the permissions"):
        f.permissions(ENV_ENCRYPTION.replace("To configure a customer managed key on a function.",
                                             "To use a customer managed key on a function."))
    with pytest.raises(ValueError, match="none of the permissions"):
        f.permissions(ENV_ENCRYPTION.replace("To view keys in the Lambda\nconsole.", "To view and manage environment "
                                             "variables that are encrypted with a customer managed key."))
    with pytest.raises(ValueError, match="no longer lists the actions needed to configure"):
        f.permissions(ENV_ENCRYPTION.replace('<li class="listitem"><p><code class="code">kms:CreateGrant</code>, '
                                             '<code class="code">kms:Encrypt</code> –\nTo configure a customer '
                                             'managed key on a function.</p></li>', ""))


def test_a_page_that_no_longer_says_who_may_view_the_variables_is_refused() -> None:
    with pytest.raises(ValueError, match="grant, or that those without Decrypt"):
        f.permissions(ENV_ENCRYPTION.replace("Lambda uses your permissions\nto create a grant on the key.", ""))
    with pytest.raises(ValueError, match="grant, or that those without Decrypt"):
        f.permissions(ENV_ENCRYPTION.replace("can still manage functions", "can manage functions"))
    with pytest.raises(ValueError, match="layout changed"):
        f.permissions(ENV_ENCRYPTION.replace("managing-permissions-to-your-server-side-encryption-key", "other"))


def test_the_via_service_value_and_the_encryption_context_key_are_read() -> None:
    assert f.via_service(CONDITIONS) == {"key": "kms:ViaService", "value": "lambda.AWS_region.amazonaws.com"}
    assert f.context(ZIP_ENCRYPTION) == {"key": "aws:lambda:FunctionArn",
                                         "example": "arn:aws:lambda:us-east-1:111122223333:function:*",
                                         "holds": "function"}


def test_a_page_giving_neither_is_refused() -> None:
    with pytest.raises(ValueError, match="no longer gives the kms:ViaService value"):
        f.via_service(CONDITIONS.replace("AWS Lambda", "AWS Lambda@Edge"))
    with pytest.raises(ValueError, match="holding a function's ARN"):
        f.context(ZIP_ENCRYPTION.replace(":function:*", ":layer:*"))


def test_what_encrypted_filter_criteria_need_is_read() -> None:
    said = f.filter_criteria(FILTERING, AT_REST)
    assert {kind: each["actions"] for kind, each in said["permissions"].items()} == {
        "describe": ["kms:DescribeKey"], "encrypt": ["kms:GenerateDataKey"], "lambda": ["kms:Decrypt"],
        "view": ["kms:Decrypt"]}
    assert said["permissions"]["view"]["operations"] == ["GetEventSourceMapping", "DeleteEventSourceMapping"]
    assert said["redacted"]["operations"] == ["ListEventSourceMappings"]
    assert said["encrypts"]["operations"] == ["CreateEventSourceMapping", "UpdateEventSourceMapping"]
    assert said["context"]["keys"] == ["aws:lambda:FunctionArn", "aws:lambda:EventSourceArn"]
    assert "Self-managed Kafka" in said["context"]["withoutSource"]


@pytest.mark.parametrize("words, changed, told", [
    ("Must also be granted to the principal", "May be granted to the principal", "none of the permissions"),
    ("<code class=\"code\">kms:GenerateDataKey</code> –", "", "no longer gives the permissions to .'encrypt'"),
    ("redacts the value", "shows the value", "redacts encrypted filter criteria"),
    ("aws:lambda:EventSourceArn", "aws:sqs:arn", "encryption context Lambda forwards"),
    ("don't have an EventSourceArn", "have an EventSourceArn", "encryption context Lambda forwards"),
])
def test_a_filtering_page_in_other_words_is_refused(words: str, changed: str, told: str) -> None:
    assert words in FILTERING
    with pytest.raises(ValueError, match=told):
        f.filter_criteria(FILTERING.replace(words, changed), AT_REST)


def test_a_page_naming_no_call_that_encrypts_filter_criteria_is_refused() -> None:
    with pytest.raises(ValueError, match="which calls have Lambda generate a data key"):
        f.filter_criteria(FILTERING, AT_REST.replace("GenerateDataKey", "Encrypt"))


def test_a_page_that_now_says_something_else_is_stale() -> None:
    built = f.build(PAGES)
    assert f.stale(built, PAGES) is False
    assert f.stale(built, {**PAGES, f.CONDITIONS: CONDITIONS.replace("lambda.", "lambda-api.")}) is True
    assert f.stale(built, {**PAGES, f.ZIP_ENCRYPTION: ZIP_ENCRYPTION.replace("FunctionArn", "FunctionName")}) is True
    assert f.stale(built, {**PAGES, f.AT_REST: AT_REST.replace("UpdateEvent", "ChangeEvent")}) is True
