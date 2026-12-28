"""What configuring a customer managed key in X-Ray needs of AWS KMS is copied from AWS's page, with drift refused."""
import json

import pytest

import fetch_xray_kms_permissions as f

LEAD = "For a customer managed key, configure your key with an access policy that allows the following actions:"
CONFIGURES = ("User who configures the key in X-Ray has permission to call <code class=\"code\">kms:CreateGrant</code> "
              "and\n   <code class=\"code\">kms:DescribeKey</code>.")
READS = ("Users who can access encrypted trace data have permission to call <code class=\"code\">kms:Decrypt</code>.")
OPERATION = ("Anyone with access to <a href=\"api.html\"><code class=\"code\">PutEncryptionConfig</code></a>, included "
             "in\n   <code class=\"code\">AWSXrayFullAccess</code>, can change the encryption configuration.")


def page(lead=LEAD, configures=CONFIGURES, reads=READS, operation=OPERATION, heading=f.SECTION):
    return (f'<div id="main-col-body"><h2 id="other">Other</h2><p>{CONFIGURES}</p><h2 id="{heading}">Encryption</h2>'
            f'<p>{lead}</p><ul class="itemizedlist"><li><p>{configures}</p></li><li><p>{reads}</p></li></ul>'
            f'<p>For default encryption, permission is based on who has access to X-Ray APIs. {operation} More.</p>'
            f'</div><div class="prev-next"></div>')


def test_copies_what_the_user_configuring_the_key_needs_and_the_operation_that_does():
    built = f.build(page())
    assert built["lead"] == LEAD
    assert built["configures"] == {"sentence": "User who configures the key in X-Ray has permission to call "
                                               "kms:CreateGrant and kms:DescribeKey.",
                                   "actions": ["kms:CreateGrant", "kms:DescribeKey"]}
    assert built["reads"]["actions"] == ["kms:Decrypt"]
    assert built["operation"]["name"] == "PutEncryptionConfig"


@pytest.mark.parametrize("changed, refusal", [
    ({"heading": "encryption"}, "has no section xray-permissions-encryption"),
    ({"lead": "A key policy is optional."}, "0 sentences on a customer managed key's policy"),
    ({"configures": "User who configures the key needs nothing."}, "0 sentences on what the user who configures"),
    ({"reads": CONFIGURES}, "2 sentences on what the user who configures"),
    ({"reads": "Users read traces."}, "0 sentences on what a user who reads"),
    ({"operation": "Anyone can change it."}, "0 sentences on the operation"),
])
def test_a_changed_page_is_refused(changed, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.build(page(**changed))


def test_drift_is_detected_and_the_date_changes_nothing():
    original = f.build(page())
    original["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(original, page())
    assert f.stale(original, page(configures=CONFIGURES.replace("kms:DescribeKey", "kms:Encrypt")))


def test_the_vendored_file_is_written_and_verified(tmp_path, monkeypatch, capsys):
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "xray.json")
    monkeypatch.setattr(f, "__file__", str(tmp_path / "fetch.py"))
    assert f.main([], fetch=lambda url: page()) == 0
    assert json.loads(f.OUTPUT.read_text())["_source"]["page"] == f.PAGE
    assert f.main(["--verify"], fetch=lambda url: page()) == 0
    assert f.main(["--verify"], fetch=lambda url: page(reads=READS.replace("Decrypt", "Encrypt"))) == 1
    assert "make iam-authorized-actions-sync" in capsys.readouterr().err

    def unreachable(url):
        raise OSError("no network")
    assert f.main(["--verify"], fetch=unreachable) == 2
