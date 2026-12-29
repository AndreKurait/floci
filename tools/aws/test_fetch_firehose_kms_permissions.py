"""What the Firehose developer guide says the caller of an encrypted stream needs is copied whole or not at all."""
import json

import pytest

import fetch_firehose_kms_permissions as f

NEEDED = ("To successfully use <code>CUSTOMER_MANAGED_CMK</code>, both the caller's IAM policy and the KMS key policy "
          "must allow <code>kms:GenerateDataKey</code> and <code>kms:Decrypt</code> operations.")
VALIDATED = ("Firehose validates these permissions when you call PutRecord or PutRecordBatch with\n"
             "<code>CUSTOMER_MANAGED_CMK</code> encryption.")
GRANT = ("Additionally, <code>kms:CreateGrant</code> permission is required when calling CreateDeliveryStream or "
         "StartDeliveryStreamEncryption with <code>CUSTOMER_MANAGED_CMK</code> encryption.")
CONTEXT = ("Your application should not make any assumptions about the format or content of the encryption context set "
           "by the Firehose service.")


def page(*sentences, context=CONTEXT, heading=f.SECTION):
    needs = " ".join(sentences or (NEEDED, VALIDATED, GRANT))
    return (f'<div id="main-col-body"><h2 id="other">Other</h2><p>{NEEDED}</p><h2 id="{heading}">Direct PUT</h2>'
            f'<p>You can also enable SSE.</p><p>{needs}</p><p>It is generated. {context}</p></div>'
            f'<div class="prev-next"></div>')


def served(text=None):
    return {f.PAGE: text or page()}.__getitem__


def test_copies_the_actions_with_the_operations_that_need_them():
    built = f.build(served())
    assert built["_source"]["pages"] == [f.PAGE]
    assert built["keyType"] == "CUSTOMER_MANAGED_CMK"
    assert built["records"]["actions"] == ["kms:GenerateDataKey", "kms:Decrypt"]
    assert built["records"]["operations"] == ["PutRecord", "PutRecordBatch"]
    assert built["records"]["text"].endswith("PutRecord or PutRecordBatch with CUSTOMER_MANAGED_CMK encryption.")
    assert built["encryption"]["actions"] == ["kms:CreateGrant"]
    assert built["encryption"]["operations"] == ["CreateDeliveryStream", "StartDeliveryStreamEncryption"]
    assert built["context"]["text"] == CONTEXT


@pytest.mark.parametrize("text, refusal", [
    (page(heading="moved"), "has no section " + f.SECTION),
    (page(VALIDATED, GRANT), "what the caller needs"),
    (page(NEEDED, NEEDED, VALIDATED, GRANT), "what the caller needs"),
    (page(NEEDED.replace(" and <code>kms:Decrypt</code>", ""), VALIDATED, GRANT), "what the caller needs"),
    (page(NEEDED.replace("both the caller's IAM policy and ", ""), VALIDATED, GRANT), "what the caller needs"),
    (page(NEEDED, GRANT), "the operations it is needed for"),
    (page(NEEDED, VALIDATED.replace("PutRecord or ", ""), GRANT), "the operations it is needed for"),
    (page(NEEDED, VALIDATED), "what turning encryption on needs"),
    (page(NEEDED, VALIDATED, GRANT.replace("is required", "is optional")), "what turning encryption on needs"),
    (page(NEEDED, VALIDATED, GRANT.replace("CUSTOMER_MANAGED_CMK", "AWS_OWNED_CMK")), "more than one key type"),
    (page(context="Its key is aws:firehose:arn."), "the encryption context"),
])
def test_a_changed_page_is_refused(text, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.build(served(text))


def test_drift_is_detected_and_the_date_changes_nothing():
    original = f.build(served())
    original["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(original, *f.fetch_all(served()))
    assert f.stale(original, *f.fetch_all(served(page(NEEDED.replace("kms:Decrypt", "kms:Encrypt"), VALIDATED, GRANT))))


def test_the_vendored_file_is_written_and_verified(tmp_path, monkeypatch, capsys):
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "firehose.json")
    monkeypatch.setattr(f, "__file__", str(tmp_path / "fetch.py"))
    assert f.main([], fetch=served()) == 0
    assert json.loads(f.OUTPUT.read_text())["encryption"]["actions"] == ["kms:CreateGrant"]
    assert f.main(["--verify"], fetch=served()) == 0
    changed = page(NEEDED, VALIDATED, GRANT.replace("kms:CreateGrant", "kms:RetireGrant"))
    assert f.main(["--verify"], fetch=served(changed)) == 1
    assert "make iam-authorized-actions-sync" in capsys.readouterr().err

    def unreachable(url):
        raise OSError("no network")
    assert f.main(["--verify"], fetch=unreachable) == 2
