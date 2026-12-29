"""What the Amazon S3 user guide says the service principal that maintains S3 Tables' tables needs of a table's key is
copied whole or not at all."""
import html
import json

import pytest

import fetch_s3tables_kms_permissions as f

PRINCIPAL = "maintenance.s3tables.amazonaws.com"
NEEDED = (f"To use SSE-KMS on tables the Amazon S3 Tables maintenance service principal ({PRINCIPAL}) needs "
          f"kms:GenerateDataKey and kms:Decrypt permissions on the key.")
CHECKED = (f"Whenever you make a request to create an SSE-KMS encrypted table, S3 Tables checks to make sure the "
           f"{PRINCIPAL} principal has access to your KMS key.")
FAILS = ("If the KMS key you specified for encryption doesn\N{RIGHT SINGLE QUOTATION MARK}t have maintenance access "
         "the createTable operation will fail.")
PAIR = {"kms:EncryptionContext:aws:s3:arn": "<table-or-table-bucket-arn>/*"}
MAINTAINING = {"Sid": "EnableKeyUsage", "Effect": "Allow", "Principal": {"Service": PRINCIPAL},
               "Action": ["kms:GenerateDataKey", "kms:Decrypt"], "Resource": "<table-kms-key-arn>",
               "Condition": {"StringLike": PAIR}}


def page(needed=NEEDED, checked=CHECKED, fails=FAILS, statements=(MAINTAINING,), section=f.SECTION):
    policy = html.escape(json.dumps({"Version": "2012-10-17", "Statement": [*statements]}))
    return (f'<div id="main-col-body"><h1>Permissions</h1><p>{needed}</p><h2 id="{section}">Granting</h2><p>{checked} '
            f'It creates a zero-byte file.</p><p>{fails}</p><pre class="programlisting"><code>{policy}</code></pre>'
            f'</div><div class="prev-next"></div>')


def served(text=None):
    return {f.PAGE: text or page()}.__getitem__


def test_copies_what_the_principal_needs_and_what_a_create_checks():
    built = f.build(served())
    assert built["_source"]["pages"] == [f.PAGE]
    assert built["maintenance"] == {"sentence": NEEDED, "principal": PRINCIPAL,
                                    "actions": ["kms:GenerateDataKey", "kms:Decrypt"]}
    assert built["create"] == {"sentences": [CHECKED, FAILS], "operation": "createTable"}
    assert built["context"] == {"key": "aws:s3:arn", "holds": "<table-or-table-bucket-arn>/*"}


@pytest.mark.parametrize("text, refusal", [
    (page(section="moved"), "has no section " + f.SECTION),
    (page(needed="The principal needs permissions on the key."), "what the maintenance service principal needs"),
    (page(checked="S3 Tables checks your key."), "that creating a table checks the principal"),
    (page(fails="The operation will fail."), "what a create without its access gets"),
    (page(statements=()), "gives no one statement"),
    (page(statements=(MAINTAINING, MAINTAINING)), "gives no one statement"),
    (page(statements=({**MAINTAINING, "Effect": "Deny"},)), "gives no one statement"),
    (page(statements=({**MAINTAINING, "Principal": {"Service": "metadata.s3.amazonaws.com"}},)),
     "gives no one statement"),
    (page(statements=({**MAINTAINING, "Condition": {"StringLike": {**PAIR, "aws:SourceAccount": "111122223333"}}},)),
     "gives no one statement"),
    (page(statements=({**MAINTAINING, "Condition": {"StringLike": PAIR, "Bool": {"aws:ViaAWSService": "true"}}},)),
     "gives no one statement"),
    (page(statements=({**MAINTAINING, "Condition": {"StringLike": {"kms:ViaService": "s3tables.*"}}},)),
     "not to a pair of their encryption context"),
    # The guide needs, checks and allows one principal the same two actions.
    (page(statements=({**MAINTAINING, "Action": ["kms:GenerateDataKey"]},)), "in its example key policy"),
    (page(checked=CHECKED.replace(PRINCIPAL, "metadata.s3.amazonaws.com")), "in its example key policy"),
])
def test_a_page_in_another_form_is_refused(text, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.build(served(text))


def test_the_vendored_file_is_stale_once_the_page_says_something_else():
    vendored = f.build(served())
    assert not f.stale(vendored, page())
    assert f.stale(vendored, page(statements=({**MAINTAINING, "Condition": {"StringLike": {
        "kms:EncryptionContext:aws:s3:arn": "<table-arn>"}}},)))
    assert f.fetch_all(served()) == (page(),)


def test_the_vendored_file_is_what_the_script_writes():
    vendored = json.loads(f.OUTPUT.read_text())
    assert vendored["maintenance"]["actions"] == ["kms:GenerateDataKey", "kms:Decrypt"]
    assert vendored["_source"]["pages"] == list(f.SOURCES)
    assert set(f.FIELDS) == set(vendored) - {"_source"}
