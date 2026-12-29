"""What the S3 user guide says a vector bucket or index under a KMS key needs is copied from its page, whole or not."""
import copy
import json

import pytest

import fetch_s3vectors_kms_permissions as f

PRINCIPAL = "indexing.s3vectors.amazonaws.com"
CONTEXT = ["aws:s3vectors:arn", "aws:s3vectors:resource-id"]
ITEMS = (f"<code>kms:Decrypt</code> – Required by the S3 Vectors service principal (<code>{PRINCIPAL}</code>) on "
         f"your customer managed key to maintain and optimize the index in background operations",
         "<code>kms:Decrypt</code> – Required for all vector-level operations (<code>PutVectors</code>,\n"
         " <code>GetVectors</code>)",
         "<code>kms:GenerateDataKey</code> – Required to create a vector bucket by using the customer managed key")
SERVICE = {"Sid": f.SERVICE_SID, "Effect": "Allow", "Principal": {"Service": PRINCIPAL}, "Action": "kms:Decrypt",
           "Resource": "*", "Condition": {
               "ArnLike": {"aws:SourceArn": "arn:aws:s3vectors:aws-region:123456789012:bucket/*"},
               "StringEquals": {"aws:SourceAccount": "123456789012"},
               "ForAnyValue:StringEquals": {f.CONTEXT_KEYS: CONTEXT}}}
APPLICATION = {"Sid": f.APPLICATION_SID, "Effect": "Allow",
               "Principal": {"AWS": ["arn:aws:iam::123456789012:role/VectorApplicationRole"]},
               "Action": ["kms:Decrypt", "kms:GenerateDataKey"], "Resource": "*", "Condition": {
                   "StringEquals": {f.VIA_SERVICE: "s3vectors.aws-region.amazonaws.com"},
                   "ForAnyValue:StringEquals": {f.CONTEXT_KEYS: CONTEXT}}}


def page(*items, statements=(SERVICE, APPLICATION), heading=f.SECTION, policies=1):
    listed = "".join(f"<li><p>{item}</p></li>" for item in items or ITEMS)
    policy = json.dumps({"Version": "2012-10-17", "Statement": [{"Sid": "Another", "Effect": "Allow"}, *statements]})
    code = f'<pre class="programlisting"><code>{policy}</code></pre>' * policies
    return (f'<div id="main-col-body"><h2 id="other">Other</h2><p>Other.</p><h2 id="{heading}">{heading}</h2>'
            f'<p>Required KMS permissions</p><ul>{listed}</ul>{code}<h2 id="next">Next</h2></div>'
            f'<div class="prev-next"></div>')


def served(text=None):
    return {f.PAGE: text or page()}.__getitem__


def changed(statement, **members):
    return {**copy.deepcopy(statement), **members}


def test_copies_the_items_of_the_list_and_the_two_statements_of_the_key_policy():
    built = f.build(served())
    assert built["_source"]["pages"] == [f.PAGE]
    assert [built[name]["action"] for name in ("indexing", "vectors", "bucket")] == [
        "kms:Decrypt", "kms:Decrypt", "kms:GenerateDataKey"]
    assert built["indexing"]["principal"] == PRINCIPAL
    assert built["vectors"]["operations"] == ["PutVectors", "GetVectors"]
    assert built["vectors"]["text"] == "kms:Decrypt – Required for all vector-level operations (PutVectors, GetVectors)"
    assert built["service"] == {"sid": f.SERVICE_SID, "principal": PRINCIPAL, "actions": ["kms:Decrypt"],
                                "contextKeys": CONTEXT}
    assert built["application"] == {"sid": f.APPLICATION_SID, "actions": ["kms:Decrypt", "kms:GenerateDataKey"],
                                    "contextKeys": CONTEXT, "viaService": "s3vectors.aws-region.amazonaws.com"}


@pytest.mark.parametrize("text, refusal", [
    (page(heading="moved"), "has no section " + f.SECTION),
    (page(*ITEMS[1:]), "what the service principal needs"),
    (page(ITEMS[0], ITEMS[2]), "what a vector operation needs"),
    (page(*ITEMS, ITEMS[1]), "what a vector operation needs"),
    (page(*ITEMS[:2]), "what creating a vector bucket needs"),
    (page(ITEMS[0], ITEMS[1], ITEMS[2] + " or an index"), "what creating a vector bucket needs"),
    (page(policies=0), "gives 0 key policies"),
    (page(policies=2), "gives 2 key policies"),
    (page(statements=(APPLICATION,)), f"no one statement '{f.SERVICE_SID}'"),
    (page(statements=(SERVICE, SERVICE, APPLICATION)), f"no one statement '{f.SERVICE_SID}'"),
    (page(statements=(SERVICE, changed(APPLICATION, Effect="Deny"))), f"no one statement '{f.APPLICATION_SID}'"),
    (page(statements=(changed(SERVICE, Principal={"AWS": "*"}), APPLICATION)), f"no one statement '{f.SERVICE_SID}'"),
    (page(statements=(SERVICE, changed(APPLICATION, Condition={}))), f"no {f.CONTEXT_KEYS}"),
    (page(statements=(changed(SERVICE, Condition={"StringEquals": {f.CONTEXT_KEYS: CONTEXT}}), APPLICATION)),
     f"no {f.CONTEXT_KEYS}"),
])
def test_a_changed_page_is_refused(text, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.build(served(text))


def test_drift_is_detected_and_the_date_changes_nothing():
    original = f.build(served())
    original["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(original, *f.fetch_all(served()))
    more = page(ITEMS[0], ITEMS[1].replace("PutVectors", "ExportVectors"), ITEMS[2])
    assert f.stale(original, *f.fetch_all(served(more)))


def test_the_vendored_file_is_written_and_verified(tmp_path, monkeypatch, capsys):
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "s3vectors.json")
    monkeypatch.setattr(f, "__file__", str(tmp_path / "fetch.py"))
    assert f.main([], fetch=served()) == 0
    assert json.loads(f.OUTPUT.read_text())["bucket"]["action"] == "kms:GenerateDataKey"
    assert f.main(["--verify"], fetch=served()) == 0
    without = page(statements=(SERVICE, changed(APPLICATION, Action="kms:Decrypt")))
    assert f.main(["--verify"], fetch=served(without)) == 1
    assert "make iam-authorized-actions-sync" in capsys.readouterr().err

    def unreachable(url):
        raise OSError("no network")
    assert f.main(["--verify"], fetch=unreachable) == 2
