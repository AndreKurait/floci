"""What the Amazon Cognito developer guide says of the key of a user pool's custom sender triggers and of the one it is
encrypted at rest with is copied whole or not at all."""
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
KINDS = ("Amazon Cognito supports only symmetric KMS keys in the same AWS Region as your user pool for user pool "
         "encryption at rest.")
KEY_ARN = "You can configure user pool encryption only with a KMS key ARN, not an alias."
TRUSTS = ("To use a customer managed key, your key must trust an Amazon Cognito service principal to perform "
          "encryption and decryption operations on the key.")
PRINCIPALS = ["identitystore.amazonaws.com", "cognito-idp.amazonaws.com"]
POOL = {"kms:EncryptionContext:aws:cognito-idp:userpool-arn": "arn:aws:cognito-idp:us-east-1:111122223333:userpool/id"}
USING = ["kms:Encrypt", "kms:ReEncrypt*"]


def to_cognito(actions, condition=None, principals=PRINCIPALS):
    return allowed(actions, {"StringEquals": {"aws:SourceAccount": ["111122223333"]}, **(condition or {})},
                   Principal={"Service": principals})


def to_callers(actions, condition=None):
    return allowed(actions, {"StringEquals": {"kms:ViaService": [VIA]}, **(condition or {})}, Principal={"AWS": "*"})


ADMINISTERING = allowed("kms:*", Principal={"AWS": "arn:aws:iam::111122223333:root"})
AT_REST = (to_cognito(["kms:DescribeKey"]), to_cognito(USING, {"StringLike": POOL}), to_callers(["kms:DescribeKey"]),
           to_callers(USING, {"StringLike": POOL}), ADMINISTERING)


def block(document):
    return f'<pre class="programlisting"><code>{json.dumps(document)}</code></pre>'


def sender_page(symmetric=SYMMETRIC, creates=CREATES, needs=NEEDS, statements=(GRANTING, DECRYPTING),
                section=f.SENDER_SECTION):
    return (f'<div id="main-col-body"><h2 id="{section}">Activating</h2><p>{symmetric} Amazon Cognito generates '
            f'secrets.</p><p>{creates} {needs} Sign in first.</p>{block({"Statement": [*statements]})}</div>'
            f'<div class="prev-next"></div>')


def rest_page(statements=AT_REST, kinds=KINDS, named=KEY_ARN, trusts=TRUSTS):
    exporting = [*statements, allowed("kms:Decrypt", Principal={"Service": ["delivery.logs.amazonaws.com"]})]
    return (f'<div id="main-col-body"><h3 id="{f.REST_SECTION}">At rest</h3><p>It is encrypted.</p><p>{kinds} Not '
            f'others.</p><p>{named}</p><p>{trusts}</p>{block({"Statement": [*statements]})}'
            f'{block({"Statement": exporting})}{block({"KeyConfiguration": {}})}</div><div class="prev-next"></div>')


def served(sender=None, rest=None):
    return {f.SENDER_PAGE: sender or sender_page(), f.REST_PAGE: rest or rest_page()}.__getitem__


def test_copies_who_creates_the_grant_and_what_it_holds():
    built = f.build(served())
    assert built["_source"]["pages"] == [f.SENDER_PAGE, f.REST_PAGE]
    assert built["symmetric"] == SYMMETRIC
    assert built["grant"] == {"creates": CREATES, "needs": NEEDS, "action": "kms:CreateGrant",
                              "context": {"key": "userpool-id", "holds": "us-west-2_EXAMPLE"}}
    assert built["viaService"] == VIA


def test_copies_what_the_key_of_a_user_pool_allows_cognito_and_its_callers():
    assert f.build(served())["atRest"] == {
        "kinds": KINDS, "arn": KEY_ARN, "trusts": TRUSTS, "principals": sorted(PRINCIPALS),
        "describing": ["kms:DescribeKey"], "using": USING,
        "context": {"key": "aws:cognito-idp:userpool-arn", "holds": [*POOL.values()][0]}}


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
    (None, rest_page(statements=(*AT_REST, allowed("kms:Encrypt", {"StringEquals": {"kms:ViaService": "other"}}))),
     "not to one service"),
    (None, rest_page(kinds="Amazon Cognito supports KMS keys."), "the kinds of keys for encryption at rest"),
    (None, rest_page(named="You can use an alias."), "how a user pool's key is named"),
    (None, rest_page(trusts="Your key must trust you."), "whom a user pool's key has to trust"),
    # Amazon Cognito's callers may do less than it may itself, and the reverse.
    (None, rest_page(statements=(*AT_REST[:3], to_callers(["kms:Encrypt"], {"StringLike": POOL}))), "not the same"),
    (None, rest_page(statements=(*AT_REST[1:],)), "not the same actions"),
    (None, rest_page(statements=(*AT_REST[:2], to_callers(["kms:DescribeKey"]))), "not the same actions"),
    (None, rest_page(statements=({**AT_REST[0], "Effect": "Deny"}, *AT_REST[1:])), "not the same actions"),
    (None, rest_page(statements=(to_cognito(["kms:DescribeKey"], principals=PRINCIPALS[:1]), *AT_REST[1:])),
     "not the same actions"),
    (None, rest_page(statements=(to_cognito(USING, {"StringLike": {**POOL, "kms:EncryptionContext:a": "b"}}),
                                 *AT_REST)), "not to one pair"),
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
