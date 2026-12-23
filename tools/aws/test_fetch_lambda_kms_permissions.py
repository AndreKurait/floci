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
PAGES = {f.ENV_ENCRYPTION: ENV_ENCRYPTION, f.CONDITIONS: CONDITIONS, f.ZIP_ENCRYPTION: ZIP_ENCRYPTION}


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


def test_a_page_that_now_says_something_else_is_stale() -> None:
    built = f.build(PAGES)
    assert f.stale(built, PAGES) is False
    assert f.stale(built, {**PAGES, f.CONDITIONS: CONDITIONS.replace("lambda.", "lambda-api.")}) is True
    assert f.stale(built, {**PAGES, f.ZIP_ENCRYPTION: ZIP_ENCRYPTION.replace("FunctionArn", "FunctionName")}) is True
