"""What the AWS Backup developer guide says who creates a vault under a KMS key needs is copied from its three pages."""
import json

import pytest

import fetch_backup_kms_permissions as f


def main_text(heading, text):
    return (f'<div id="main-col-body"><h2 id="other">Other</h2><p>Other.</p><h2 id="{heading}">{heading}</h2>{text}'
            f'<h2 id="next">Next</h2></div><div class="prev-next"></div>')


def row(operation, *actions):
    named = "".join(f'<p>\n<code class="code">{action}</code>\n</p>' for action in actions)
    return (f'<tr><td tabindex="-1">\n<p>{operation}</p>\n</td><td tabindex="-1">{named}</td>'
            f'<td tabindex="-1"><p>arn:aws:backup:*</p></td></tr>')


def permissions(*rows, heading=f.PERMISSIONS_SECTION):
    rows = rows or (row("CreateBackupPlan", "backup:CreateBackupPlan"),
                    row("CreateBackupVault", "backup:CreateBackupVault", "kms:CreateGrant", "kms:DescribeKey"))
    return main_text(heading, f'<table><tr><th>API</th><th>Actions</th><th>Resources</th></tr>{"".join(rows)}</table>')


STATEMENT = {"Sid": f.AIR_GAPPED_SID, "Effect": "Allow", "Principal": {"AWS": "arn:aws:iam::123456789012:role/admin"},
             "Action": ["kms:CreateGrant", "kms:DescribeKey"], "Resource": "*",
             "Condition": {"StringLike": {"kms:ViaService": "backup.*.amazonaws.com"}}}


def key_policy(*statements, heading=f.AIR_GAPPED_SECTION):
    blocks = [json.dumps(statement) for statement in statements or (STATEMENT,)]
    blocks.append('{"Sid": "Another", // a comment\n "Effect": "Allow"}')
    return main_text(heading, "".join(
        f'<pre class="programlisting"><code>{block}</code></pre>' for block in blocks))


GRANT = {"Sid": f.GRANT_SID, "Effect": "Allow", "Principal": {"AWS": "arn:aws:iam::111122223333:root"},
         "Action": ["kms:CreateGrant"], "Resource": "*",
         "Condition": {"ForAnyValue:StringEquals": {"kms:EncryptionContextKeys": "aws:backup:backup-vault"}}}


def encryption(*statements, heading=f.ENCRYPTION_SECTION):
    policy = {"Version": "2012-10-17", "Statement": [{"Sid": "KmsPermissions", "Effect": "Allow"},
                                                     *(statements or (GRANT,))]}
    return main_text(heading, f'<pre class="programlisting"><code>{json.dumps(policy)}</code></pre>')


def served(**changed):
    return {f.PERMISSIONS_PAGE: changed.get("permissions", permissions()),
            f.AIR_GAPPED_PAGE: changed.get("policy", key_policy()),
            f.ENCRYPTION_PAGE: changed.get("encryption", encryption())}.__getitem__


def test_copies_the_row_of_the_vault_the_statement_of_the_air_gapped_one_and_the_condition_on_the_grant():
    built = f.build(served())
    assert built["_source"]["pages"] == list(f.SOURCES)
    assert built["vault"] == {"operation": "CreateBackupVault",
                              "actions": ["backup:CreateBackupVault", "kms:CreateGrant", "kms:DescribeKey"]}
    assert built["airGapped"] == {"sid": f.AIR_GAPPED_SID, "actions": ["kms:CreateGrant", "kms:DescribeKey"],
                                  "viaService": "backup.*.amazonaws.com"}
    assert built["grant"] == {"sid": f.GRANT_SID, "condition": GRANT["Condition"]}


@pytest.mark.parametrize("changed, refusal", [
    ({"permissions": permissions(heading="moved")}, "has no section " + f.PERMISSIONS_SECTION),
    ({"permissions": permissions(row("CreateBackupPlan", "backup:CreateBackupPlan"))}, "gives no row"),
    ({"permissions": permissions(row("CreateBackupVault", "a:B"), row("CreateBackupVault", "a:B"))}, "gives no row"),
    ({"permissions": permissions(row("CreateBackupVault"))}, "no list of actions"),
    ({"permissions": permissions(row("CreateBackupVault", "kms:*"))}, "no list of actions"),
    ({"permissions": permissions(row("CreateBackupVault", "kms:CreateGrant or kms:Decrypt"))}, "no list of actions"),
    ({"policy": key_policy(heading="moved")}, "has no section " + f.AIR_GAPPED_SECTION),
    ({"policy": key_policy({**STATEMENT, "Sid": "Other"})}, "gives 0 statements"),
    ({"policy": key_policy(STATEMENT, STATEMENT)}, "gives 2 statements"),
    ({"policy": key_policy({**STATEMENT, "Effect": "Deny"})}, "another form"),
    ({"policy": key_policy({**STATEMENT, "Action": "kms:*"})}, "another form"),
    ({"policy": key_policy({**STATEMENT, "Action": ["kms:Create*"]})}, "another form"),
    ({"policy": key_policy({**STATEMENT, "Condition": {**STATEMENT["Condition"], "Bool": {
        "kms:GrantIsForAWSResource": True}}})}, "another form"),
    ({"encryption": encryption(heading="moved")}, "has no section " + f.ENCRYPTION_SECTION),
    ({"encryption": encryption({**GRANT, "Sid": "Other"})}, "gives 0 statements"),
    ({"encryption": encryption({**GRANT, "Effect": "Deny"})}, "another form"),
    ({"encryption": encryption({**GRANT, "Action": ["kms:CreateGrant", "kms:Decrypt"]})}, "another form"),
    ({"encryption": encryption({**GRANT, "Condition": None})}, "another form"),
])
def test_a_changed_page_is_refused(changed, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.build(served(**changed))


def test_drift_is_detected_and_the_date_changes_nothing():
    original = f.build(served())
    original["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(original, *f.fetch_all(served()))
    assert f.stale(original, *f.fetch_all(served(permissions=permissions(row("CreateBackupVault", "kms:Decrypt")))))


def test_the_vendored_file_is_written_and_verified(tmp_path, monkeypatch, capsys):
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "backup.json")
    monkeypatch.setattr(f, "__file__", str(tmp_path / "fetch.py"))
    assert f.main([], fetch=served()) == 0
    assert json.loads(f.OUTPUT.read_text())["airGapped"]["actions"] == ["kms:CreateGrant", "kms:DescribeKey"]
    assert f.main(["--verify"], fetch=served()) == 0
    changed = served(policy=key_policy({**STATEMENT, "Action": ["kms:CreateGrant"]}))
    assert f.main(["--verify"], fetch=changed) == 1
    assert "make iam-authorized-actions-sync" in capsys.readouterr().err

    def unreachable(url):
        raise OSError("no network")
    assert f.main(["--verify"], fetch=unreachable) == 2
