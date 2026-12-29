"""What the DMS user guide says of a custom KMS key is copied whole or not at all."""
import json

import pytest

import fetch_dms_kms_permissions as f

ENCRYPTED = "AWS DMS encrypts the storage used by a replication instance and the endpoint connection information."
SYMMETRIC = "Any custom or existing AWS KMS key that you use as an encryption key must be a symmetric key."
NEEDED = ("If you don't want to add the IAM user account as a key administrator or key user for your custom KMS key, "
          "then add the following additional permissions to the IAM permissions that you must grant to the IAM user "
          "account to use AWS DMS.")
STATEMENT = {"Effect": "Allow", "Action": ["kms:ListAliases", "kms:DescribeKey", "kms:ReEncrypt*"], "Resource": "*"}


def page(encrypted=ENCRYPTED, symmetric=SYMMETRIC, needed=NEEDED, statements=(STATEMENT,), section=f.SECTION):
    shown = "".join(f'<pre class="programlisting"><!--DEBUG: cli ()--><code class="">{json.dumps(statement)},</code>'
                    f'</pre>' for statement in statements)
    return (f'<div id="main-col-body"><h2 id="{section}">Setting an encryption key</h2><p>{encrypted} You can use the '
            f'default KMS key.</p><p>{symmetric} AWS DMS does not support others.</p><ul><li><p>{needed} </p>{shown}'
            f'</li></ul><h2 id="other">Other</h2></div><div class="prev-next"></div>')


def served(text=None):
    return {f.PAGE: text or page()}.__getitem__


def test_copies_the_sentences_and_the_actions():
    built = f.build(served())
    assert built["_source"]["pages"] == [f.PAGE]
    assert built["encrypted"] == ENCRYPTED
    assert built["symmetric"] == SYMMETRIC
    assert built["required"] == {"sentence": NEEDED, "actions": STATEMENT["Action"]}


@pytest.mark.parametrize("text, refusal", [
    (page(section="moved"), "has no section " + f.SECTION),
    (page(encrypted="AWS DMS encrypts the storage used by a replication instance."), "what AWS DMS encrypts"),
    (page(symmetric=SYMMETRIC.replace("must", "can")), "the kind of key AWS DMS takes"),
    (page(needed=NEEDED.replace("must grant", "can grant")), "what a custom KMS key needs"),
    (page(needed=NEEDED + " " + NEEDED), "what a custom KMS key needs"),
    (page(statements=()), "not one statement"),
    (page(statements=(STATEMENT, STATEMENT)), "not one statement"),
    (page(statements=({**STATEMENT, "Action": []},)), "not one statement"),
    (page(statements=({**STATEMENT, "Effect": "Deny"},)), "not one statement"),
    (page(statements=({**STATEMENT, "Resource": "arn:aws:kms:*:*:key/*"},)), "not one statement"),
    (page(statements=({**STATEMENT, "Condition": {"Bool": {"kms:GrantIsForAWSResource": "true"}}},)),
     "not one statement"),
])
def test_a_changed_page_is_refused(text, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.build(served(text))


CHANGED = page(statements=({**STATEMENT, "Action": ["kms:DescribeKey"]},))


def test_drift_is_detected_and_the_date_changes_nothing():
    original = f.build(served())
    original["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(original, *f.fetch_all(served()))
    assert f.stale(original, *f.fetch_all(served(CHANGED)))


def test_the_vendored_file_is_written_and_verified(tmp_path, monkeypatch, capsys):
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "dms.json")
    monkeypatch.setattr(f, "__file__", str(tmp_path / "fetch.py"))
    assert f.main([], fetch=served()) == 0
    assert json.loads(f.OUTPUT.read_text())["required"]["actions"] == STATEMENT["Action"]
    assert f.main(["--verify"], fetch=served()) == 0
    assert f.main(["--verify"], fetch=served(CHANGED)) == 1
    assert "make iam-authorized-actions-sync" in capsys.readouterr().err

    def unreachable(url):
        raise OSError("no network")
    assert f.main(["--verify"], fetch=unreachable) == 2
