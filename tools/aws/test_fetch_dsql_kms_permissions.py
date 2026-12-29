"""What the Aurora DSQL user guide says of a cluster's customer managed key is copied whole or not at all."""
import json

import pytest

import fetch_dsql_kms_permissions as f

CALLER = "That principal, a user or role, must have the permissions on the AWS KMS key that Aurora DSQL requires."
LEAD = "At a minimum, Aurora DSQL requires the following permissions on a customer managed key:"
ITEMS = ("<code>kms:Encrypt</code>", "<code>kms:Decrypt</code>",
         "<code>kms:ReEncrypt*</code> (for <code>kms:ReEncryptFrom</code> and <code>kms:ReEncryptTo</code>)")
KEY = "The key is <code>aws:dsql:ClusterId</code>."
VALUE = "The value is the identifier of the cluster."


def page(caller=CALLER, lead=LEAD, items=ITEMS, key=KEY, value=VALUE, policy=f.POLICY_SECTION,
         context=f.CONTEXT_SECTION):
    listed = "".join(f"<li><p>{item}</p></li>" for item in items)
    return (f'<div id="main-col-body"><h2 id="{policy}">Key policy</h2><p>When you select a key.</p>'
            f'<p>{caller}</p><p>{lead}</p><ul>{listed}</ul><p>Its effects:</p><ul><li><p>Allows DSQL to use the key.</p></li></ul>'
            f'<h2 id="{context}">Encryption context</h2><p>{key}</p><p>{value}</p></div>'
            f'<div class="prev-next"></div>')


def served(text=None):
    return {f.PAGE: text or page()}.__getitem__


def test_copies_who_needs_which_permissions_and_the_encryption_context():
    built = f.build(served())
    assert built["_source"]["pages"] == [f.PAGE]
    assert built["caller"] == CALLER
    assert built["required"] == {"sentence": LEAD, "actions": ["kms:Encrypt", "kms:Decrypt", "kms:ReEncryptFrom",
                                                               "kms:ReEncryptTo"]}
    assert built["context"] == {"key": "aws:dsql:ClusterId", "value": "identifier", "resource": "cluster"}


@pytest.mark.parametrize("text, refusal", [
    (page(policy="moved"), "has no section " + f.POLICY_SECTION),
    (page(context="moved"), "has no section " + f.CONTEXT_SECTION),
    (page(caller=CALLER.replace("must have", "should have")), "who needs the permissions"),
    (page(lead=LEAD.replace("At a minimum, ", "")), "the permissions Aurora DSQL needs"),
    (page(items=()), "gives no list of AWS KMS actions"),
    (page(items=(*ITEMS, "every other action")), "gives no list of AWS KMS actions"),
    (page(items=(ITEMS[2].split(" ")[0],)), "gives no list of AWS KMS actions"),
    (page(key="The key is up to you."), "the key of the encryption context"),
    (page(value="The value is secret."), "the value of the encryption context"),
])
def test_a_changed_page_is_refused(text, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.build(served(text))


def test_drift_is_detected_and_the_date_changes_nothing():
    original = f.build(served())
    original["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(original, *f.fetch_all(served()))
    assert f.stale(original, *f.fetch_all(served(page(items=ITEMS[:2]))))


def test_the_vendored_file_is_written_and_verified(tmp_path, monkeypatch, capsys):
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "dsql.json")
    monkeypatch.setattr(f, "__file__", str(tmp_path / "fetch.py"))
    assert f.main([], fetch=served()) == 0
    assert json.loads(f.OUTPUT.read_text())["context"]["key"] == "aws:dsql:ClusterId"
    assert f.main(["--verify"], fetch=served()) == 0
    assert f.main(["--verify"], fetch=served(page(items=ITEMS[:1]))) == 1
    assert "make iam-authorized-actions-sync" in capsys.readouterr().err

    def unreachable(url):
        raise OSError("no network")
    assert f.main(["--verify"], fetch=unreachable) == 2
