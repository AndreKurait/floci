"""Tests for fetch_secretsmanager_kms_permissions.py: what AWS's Secrets Manager pages say a caller needs of AWS KMS."""
import pytest

import fetch_secretsmanager_kms_permissions as f


def api_page(paragraph: str) -> str:
    return f'<div id="main-col-body"><p>{paragraph}</p></div>'


GET = api_page("Required permissions: <code>secretsmanager:GetSecretValue</code>. If the secret is encrypted using a "
               "customer-managed key instead of the AWS managed key <code>aws/secretsmanager</code>, then you also "
               "need <code>kms:Decrypt</code> permissions for that key. For more information, see IAM policy actions.")
UPDATE = api_page("Required permissions: <code>secretsmanager:UpdateSecret</code>. If you use a customer managed key, "
                  "you must also have <code>kms:GenerateDataKey</code>, <code>kms:Encrypt</code>, and "
                  "<code>kms:Decrypt</code> permissions on the key. If you change the KMS key and you don't have "
                  "<code>kms:Encrypt</code> permission to the new key, Secrets Manager does not re-encrypt existing "
                  "secret versions with the new key.")
ENCRYPTION = """<div id="main-col-body">
<p>To allow the KMS key to be used only for requests that originate in Secrets Manager, in the permissions policy, you
can use the <code>kms:ViaService</code> condition key with the <code>secretsmanager.<i>&lt;Region&gt;</i>.amazonaws.com</code>
value.</p>
<dl>
<dt><b><span class="term">GenerateDataKey</span></b></dt>
<dd><p>Secrets Manager calls the AWS KMS <a href="x">GenerateDataKey</a> operation in response to the following Secrets
Manager operations.</p>
<ul class="itemizedlist"><li class="listitem"><p><a href="y">CreateSecret</a> – If the new secret includes a secret
value, Secrets Manager requests a new data key to encrypt it. </p></li><li class="listitem"><p><a href="z">UpdateSecret</a>
– If you change the secret value or the KMS key, Secrets Manager requests a new data key.</p></li></ul></dd>
<dt><b><span class="term">Decrypt</span></b></dt>
<dd><p>Secrets Manager calls the Decrypt operation in response to the following Secrets Manager operations.</p>
<ul class="itemizedlist"><li class="listitem"><p><a href="a">GetSecretValue</a> and <a href="b">BatchGetSecretValue</a>
– Secrets Manager decrypts the secret value before returning it to the caller.</p></li></ul></dd>
</dl>
<p>In its GenerateDataKey and Decrypt requests to AWS KMS, Secrets Manager uses an encryption context with two
name–value pairs that identify the secret and its version.</p>
<p><code>SecretARN</code> – The first name–value pair identifies the secret. The key is <code>SecretARN</code>.</p>
<p><code>SecretVersionId</code> – The second name–value pair identifies the version of the secret. The key is
<code>SecretVersionId</code>.</p>
</div>"""


def test_the_required_permissions_sentences_naming_a_kms_action_are_read() -> None:
    assert f.required("GetSecretValue", GET)["needed"] == [{
        "sentence": "If the secret is encrypted using a customer-managed key instead of the AWS managed key "
                    "aws/secretsmanager, then you also need kms:Decrypt permissions for that key.",
        "actions": ["kms:Decrypt"]}]
    update = f.required("UpdateSecret", UPDATE)
    assert update["needed"][0]["actions"] == ["kms:GenerateDataKey", "kms:Encrypt", "kms:Decrypt"]
    assert update["notNeeded"][0]["actions"] == ["kms:Encrypt"]


def test_a_kms_key_other_than_the_aws_managed_one_is_read_from_the_paragraph_after() -> None:
    create = ('<div id="main-col-body"><p>Required permissions: <code>secretsmanager:CreateSecret</code>.</p>'
              "<p>To encrypt the secret with a KMS key other than <code>aws/secretsmanager</code>, you need "
              "<code>kms:GenerateDataKey</code> and <code>kms:Decrypt</code> permission to the key.</p></div>")
    assert f.required("CreateSecret", create)["needed"] == [{
        "sentence": "To encrypt the secret with a KMS key other than aws/secretsmanager, you need "
                    "kms:GenerateDataKey and kms:Decrypt permission to the key.",
        "actions": ["kms:GenerateDataKey", "kms:Decrypt"]}]


def test_a_kms_sentence_in_another_wording_or_none_is_refused() -> None:
    with pytest.raises(ValueError, match="no wording it used"):
        f.required("GetSecretValue", api_page("Required permissions: secretsmanager:GetSecretValue. You also need "
                                              "kms:Decrypt."))
    with pytest.raises(ValueError, match="no longer names"):
        f.required("GetSecretValue", api_page("Required permissions: secretsmanager:GetSecretValue."))


def test_the_operations_each_kms_operation_is_called_for_are_read() -> None:
    calls = f.calls(ENCRYPTION)
    assert sorted(calls["GenerateDataKey"]["operations"]) == ["CreateSecret", "UpdateSecret"]
    assert sorted(calls["Decrypt"]["operations"]) == ["BatchGetSecretValue", "GetSecretValue"]
    assert calls["GenerateDataKey"]["operations"]["CreateSecret"].startswith(
        "If the new secret includes a secret value")


def test_the_via_service_value_and_the_encryption_context_are_read() -> None:
    assert f.via_service(ENCRYPTION)["value"] == "secretsmanager.<Region>.amazonaws.com"
    context = f.context(ENCRYPTION)
    assert context["operations"] == ["GenerateDataKey", "Decrypt"]
    assert context["pairs"] == {"SecretARN": "secret", "SecretVersionId": "version of the secret"}


def test_a_page_that_no_longer_lists_an_operation_is_stale() -> None:
    pages = {f.API_PAGE.format(operation=operation): (UPDATE if operation == "UpdateSecret" else GET)
             for operation in f.REQUIRED}
    pages[f.ENCRYPTION] = ENCRYPTION
    built = f.build(pages)
    assert f.stale(built, pages) is False
    pages[f.ENCRYPTION] = ENCRYPTION.replace("<a href=\"b\">BatchGetSecretValue</a>", "<a href=\"b\">ListSecrets</a>")
    assert f.stale(built, pages) is True
