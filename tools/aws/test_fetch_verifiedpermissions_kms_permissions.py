"""What the Verified Permissions user guide says of a policy store's customer managed key is copied whole or not at
all."""
import json

import pytest

import fetch_verifiedpermissions_kms_permissions as f

ACCESS = ("When you do not have access to the key, you will not be able to read/update/delete resources encrypted by "
          "that key, and any create calls to utilize the key for encryption will fail.")
SERVICE = ("At a minimum, Amazon Verified Permissions requires the following permissions on a customer managed key:")
CREATOR = ("For creating policy stores that are encrypted by a customer managed key, the following IAM policy "
           "illustrates the bare-minimum necessary AWS KMS and Verified Permissions actions to do so:")
RESOURCES = ("For updating a policy store encrypted by a customer managed key, retrieving (Get* and List* operations), "
             "updating, and deleting child resources of a policy store encrypted by a customer managed key, the "
             "following IAM policy illustrates the bare-minimum necessary AWS KMS and Verified Permissions actions do "
             "to so:")
CONTEXT = ("By default, Verified Permissions utilizes the following encryption context key-value pairs when encrypting "
           "your resources:")
CUSTOM = "Amazon Verified Permissions also allows for you to append custom encryption context as metadata."
RESERVED = ("Do not include the key-value pair <code>aws:verifiedpermissions:policy-store-arn</code> in your custom "
            "encryption context.")
KEY = "aws:verifiedpermissions:policy-store-arn"
STORE = "arn:aws:verifiedpermissions::111122223333:policy-store/PSt123456789012"
VIA = "verifiedpermissions.us-east-1.amazonaws.com"


def allowed(*actions, **more):
    return {"Effect": "Allow", "Action": list(actions), "Resource": "*", **more}


CREATE = (allowed("verifiedpermissions:CreatePolicyStore"), allowed("kms:Decrypt", "kms:Encrypt"))
USE = (allowed("verifiedpermissions:*"), allowed("kms:Decrypt"))


def block(document):
    return f'<pre class="programlisting"><code>{json.dumps(document)}</code></pre>'


def page(access=ACCESS, service=SERVICE, items=("kms:Encrypt", "kms:Decrypt"), creator=CREATOR, create=CREATE,
         resources=RESOURCES, use=USE, pairs=None, custom=CUSTOM, reserved=RESERVED, condition=None, policies=None,
         section=f.CALLER_SECTION):
    listed = "".join(f"<li><p><code>{item}</code></p></li>" for item in items)
    via = {**allowed("kms:Decrypt"), "Condition": condition or {"StringEquals": {"kms:ViaService": [VIA]}}}
    policies = block({"Statement": [*create]}) if policies is None else policies
    return (f'<div id="main-col-body"><h3 id="{f.KEY_SECTION}">Key</h3><p>You create it. {access}</p>'
            f'<h2 id="{f.SERVICE_SECTION}">Authorizing</h2><p>{service}</p><ul>{listed}</ul>'
            f'<h3 id="{f.CONTEXT_SECTION}">Context</h3><p>{CONTEXT}</p>{block(pairs or {KEY: STORE})}<p>{custom}</p>'
            f'<h3 id="{f.VIA_SECTION}">Via</h3><p>It limits the key.</p>{block(via)}'
            f'<h3 id="{section}">Policies</h3><p>{creator}</p>{policies}'
            f'<p>{resources}</p>{block({"Statement": [*use]})}'
            f'<h3 id="{f.CREATING_SECTION}">Creating</h3><p>{reserved} This is automatically added.</p></div>'
            f'<div class="prev-next"></div>')


def served(text=None):
    return {f.PAGE: text or page()}.__getitem__


def test_copies_what_each_needs_of_the_key():
    built = f.build(served())
    assert built["_source"]["pages"] == [f.PAGE]
    assert built["service"] == {"sentence": SERVICE, "actions": ["kms:Encrypt", "kms:Decrypt"]}
    # Not the actions of Verified Permissions itself.
    assert built["creator"] == {"sentence": CREATOR, "actions": ["kms:Decrypt", "kms:Encrypt"]}
    assert built["resources"] == {"sentence": RESOURCES, "actions": ["kms:Decrypt"]}
    assert built["withoutAccess"] == ACCESS
    assert built["context"] == {"sentence": CONTEXT, "key": KEY, "holds": STORE, "custom": CUSTOM,
                                "reserved": RESERVED.replace("<code>", "").replace("</code>", "")}
    assert built["viaService"] == VIA


@pytest.mark.parametrize("text, refusal", [
    (page(section="moved"), "has no section " + f.CALLER_SECTION),
    (page(access="Without access some calls fail."), "a caller without access to the key"),
    (page(service=SERVICE.replace("requires", "may require")), "what Verified Permissions requires"),
    (page(items=()), "as what Verified Permissions requires of the key"),
    (page(items=("kms:Encrypt", "every other action")), "as what Verified Permissions requires of the key"),
    (page(creator=CREATOR.replace("bare-minimum", "usual")), "whoever creates a policy store"),
    (page(resources=RESOURCES.replace("deleting child", "tagging child")), "whoever uses the resources"),
    (page(creator="First. " + CREATOR), "beside other sentences"),
    (page(create=CREATE[:1]), r"the AWS KMS actions \[\]"),
    (page(create=(allowed("kms:Decrypt", "kms:*"),)), "not some each once"),
    (page(create=(allowed("kms:Decrypt", "kms:Decrypt"),)), "not some each once"),
    (page(create=(allowed("kms:Decrypt", Condition={}),)), "a statement of another form"),
    (page(create=({**allowed("kms:Decrypt"), "Effect": "Deny"},)), "a statement of another form"),
    (page(pairs={KEY: STORE, "other": STORE}), "and has a request leave out"),
    (page(pairs={"other": STORE}), "and has a request leave out"),
    (page(custom="It is fixed."), "a custom encryption context"),
    (page(reserved="Add any pair."), "the pair a request may not add"),
    (page(condition={"StringEquals": {"kms:ViaService": [VIA, VIA]}}), "alone to one service"),
    (page(condition={"StringEquals": {"kms:ViaService": [VIA], "aws:SourceAccount": "1"}}), "alone to one service"),
])
def test_a_changed_page_is_refused(text, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.build(served(text))


def test_drift_is_detected_and_the_date_changes_nothing():
    original = f.build(served())
    original["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(original, *f.fetch_all(served()))
    assert f.stale(original, *f.fetch_all(served(page(items=("kms:Encrypt",)))))


def test_the_vendored_file_is_written_and_verified(tmp_path, monkeypatch, capsys):
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "verifiedpermissions.json")
    monkeypatch.setattr(f, "__file__", str(tmp_path / "fetch.py"))
    assert f.main([], fetch=served()) == 0
    assert json.loads(f.OUTPUT.read_text())["resources"]["actions"] == ["kms:Decrypt"]
    assert f.main(["--verify"], fetch=served()) == 0
    assert f.main(["--verify"], fetch=served(page(items=("kms:Encrypt",)))) == 1
    assert "make iam-authorized-actions-sync" in capsys.readouterr().err

    def unreachable(url):
        raise OSError("no network")
    assert f.main(["--verify"], fetch=unreachable) == 2
