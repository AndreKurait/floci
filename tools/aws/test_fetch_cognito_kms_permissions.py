"""What the Amazon Cognito developer guide says of the key of a user pool's custom sender triggers is copied whole or
not at all."""
import json

import pytest

import fetch_cognito_kms_permissions as f

SYMMETRIC = "Create a symmetric encryption key in AWS Key Management Service (AWS KMS)."
CREATES = ("The IAM principal that creates or updates your user pool creates a one-time grant against the KMS key that "
           "Amazon Cognito uses to encrypt the code.")
NEEDS = "Grant this principal CreateGrant permissions for your KMS key."
VIA = "cognito-idp.us-east-1.amazonaws.com"
HOLDS = {"StringEquals": {"kms:EncryptionContext:userpool-id": "us-west-2_EXAMPLE"}}


def allowed(action, condition=None, **more):
    return {"Effect": "Allow", "Action": action, "Resource": "*", **({"Condition": condition} if condition else {}),
            **more}


GRANTING = allowed("kms:CreateGrant", HOLDS)
DECRYPTING = allowed("kms:Decrypt")
THROUGH = allowed(["kms:DescribeKey"], {"StringEquals": {"kms:ViaService": [VIA]}})


def block(document):
    return f'<pre class="programlisting"><code>{json.dumps(document)}</code></pre>'


def sender_page(symmetric=SYMMETRIC, creates=CREATES, needs=NEEDS, statements=(GRANTING, DECRYPTING),
                section=f.SENDER_SECTION):
    return (f'<div id="main-col-body"><h2 id="{section}">Activating</h2><p>{symmetric} Amazon Cognito generates '
            f'secrets.</p><p>{creates} {needs} Sign in first.</p>{block({"Statement": [*statements]})}</div>'
            f'<div class="prev-next"></div>')


def rest_page(statements=(DECRYPTING, THROUGH, THROUGH)):
    return (f'<div id="main-col-body"><h3 id="{f.REST_SECTION}">At rest</h3><p>It is encrypted.</p>'
            f'{block({"Statement": [*statements]})}{block({"KeyConfiguration": {}})}</div>'
            f'<div class="prev-next"></div>')


def served(sender=None, rest=None):
    return {f.SENDER_PAGE: sender or sender_page(), f.REST_PAGE: rest or rest_page()}.__getitem__


def test_copies_who_creates_the_grant_and_what_it_holds():
    built = f.build(served())
    assert built["_source"]["pages"] == [f.SENDER_PAGE, f.REST_PAGE]
    assert built["symmetric"] == SYMMETRIC
    assert built["grant"] == {"creates": CREATES, "needs": NEEDS, "action": "kms:CreateGrant",
                              "context": {"key": "userpool-id", "holds": "us-west-2_EXAMPLE"}}
    assert built["viaService"] == VIA


@pytest.mark.parametrize("sender, rest, refusal", [
    (sender_page(section="moved"), None, "has no section " + f.SENDER_SECTION),
    (sender_page(symmetric="Create a key."), None, "the kind of the key"),
    (sender_page(creates="Amazon Cognito creates a grant."), None, "who creates the grant"),
    (sender_page(needs="Grant this principal permissions for your KMS key."), None, "the permission that grant takes"),
    (sender_page(statements=(DECRYPTING,)), None, "not one that allows kms:CreateGrant alone"),
    (sender_page(statements=(GRANTING, GRANTING)), None, "not one that allows kms:CreateGrant alone"),
    (sender_page(statements=({**GRANTING, "Effect": "Deny"},)), None, "not one that allows kms:CreateGrant alone"),
    (sender_page(statements=(allowed(["kms:CreateGrant", "kms:Encrypt"], HOLDS),)), None, "kms:CreateGrant alone"),
    (sender_page(statements=(allowed("kms:CreateGrant"),)), None, "not to one pair of the encryption context"),
    (sender_page(statements=(allowed("kms:CreateGrant", {"StringEquals": {"kms:ViaService": VIA}}),)), None,
     "not to one pair of the encryption context"),
    (sender_page(statements=(allowed("kms:CreateGrant", {**HOLDS, "Bool": {"kms:GrantIsForAWSResource": "true"}}),)),
     None, "not to one pair of the encryption context"),
    (None, rest_page(statements=(DECRYPTING,)), "not to one service"),
    (None, rest_page(statements=(THROUGH, allowed("kms:Encrypt", {"StringEquals": {"kms:ViaService": "other"}}))),
     "not to one service"),
])
def test_a_page_in_another_form_is_refused(sender, rest, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.build(served(sender, rest))


def test_the_vendored_file_is_stale_once_a_page_says_something_else():
    vendored = f.build(served())
    assert not f.stale(vendored, sender_page(), rest_page())
    assert f.stale(vendored, sender_page(statements=(allowed("kms:CreateGrant", {"StringEquals": {
        "kms:EncryptionContext:pool": "us-west-2_EXAMPLE"}}),)), rest_page())
    assert f.fetch_all(served()) == (sender_page(), rest_page())


def test_the_vendored_file_is_what_the_script_writes():
    vendored = json.loads(f.OUTPUT.read_text())
    assert vendored["grant"]["action"] == "kms:CreateGrant"
    assert vendored["_source"]["pages"] == list(f.SOURCES)
    assert set(f.FIELDS) == set(vendored) - {"_source"}
