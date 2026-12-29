"""What the AWS KMS guide says of an encrypted Redshift cluster is copied whole or not at all."""
import json

import pytest

import fetch_redshift_kms_permissions as f

SYMMETRIC = "Amazon Redshift supports only symmetric encryption KMS keys."
CONTEXT = "Amazon Redshift uses the cluster ID and the creation time for the encryption context."
OPERATIONS = "The operations include cluster encryption, cluster decryption, and generating data keys."
PAIRS = {"aws:redshift:arn": "arn:aws:redshift:region:account_ID:cluster:cluster_name",
         "aws:redshift:createtime": "20150206T1832Z"}


def example(pairs):
    return (f'<pre class="programlisting"><code class="nohighlight">\n"encryptionContext": '
            f'{json.dumps(pairs, indent=4)},   \n</code></pre>')


def page(symmetric=SYMMETRIC, context=CONTEXT, operations=OPERATIONS, examples=None, section=f.CONTEXT_SECTION):
    shown = "".join([example(PAIRS)] if examples is None else examples)
    return (f'<div id="main-col-body"><h2 id="rs-encryption">Amazon Redshift encryption</h2><p>{symmetric} You cannot '
            f'use another.</p><h2 id="{section}">Encryption context</h2><p>{context} It will look similar to this. </p>'
            f'{shown}<p>You can search. {operations}</p></div><div class="prev-next"></div>')


def served(text=None):
    return {f.PAGE: text or page()}.__getitem__


def test_copies_the_sentences_and_the_pairs_of_the_example():
    built = f.build(served())
    assert built["_source"]["pages"] == [f.PAGE]
    assert built["symmetric"] == SYMMETRIC
    assert built["operations"] == OPERATIONS
    assert built["context"] == {"sentence": CONTEXT, "example": PAIRS}


@pytest.mark.parametrize("text, refusal", [
    (page(section="moved"), "has no section " + f.CONTEXT_SECTION),
    (page(symmetric=SYMMETRIC.replace("only ", "")), "the kind of key a cluster takes"),
    (page(context=CONTEXT.replace("cluster ID", "cluster name")), "the encryption context of Amazon Redshift"),
    (page(operations=OPERATIONS.replace("include", "exclude")), "the operations on the key"),
    (page(examples=[]), "not one example"),
    (page(examples=[example(PAIRS), example(PAIRS)]), "not one example"),
    (page(examples=["<pre>\"context\": {}</pre>"]), "not one example"),
    (page(examples=[example({})]), "not pairs of text"),
    (page(examples=[example({"aws:redshift:arn": 1})]), "not pairs of text"),
])
def test_a_changed_page_is_refused(text, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.build(served(text))


CHANGED = page(examples=[example({"aws:redshift:arn": PAIRS["aws:redshift:arn"]})])


def test_drift_is_detected_and_the_date_changes_nothing():
    original = f.build(served())
    original["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(original, *f.fetch_all(served()))
    assert f.stale(original, *f.fetch_all(served(CHANGED)))


def test_the_vendored_file_is_written_and_verified(tmp_path, monkeypatch, capsys):
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "redshift.json")
    monkeypatch.setattr(f, "__file__", str(tmp_path / "fetch.py"))
    assert f.main([], fetch=served()) == 0
    assert json.loads(f.OUTPUT.read_text())["context"]["example"] == PAIRS
    assert f.main(["--verify"], fetch=served()) == 0
    assert f.main(["--verify"], fetch=served(CHANGED)) == 1
    assert "make iam-authorized-actions-sync" in capsys.readouterr().err

    def unreachable(url):
        raise OSError("no network")
    assert f.main(["--verify"], fetch=unreachable) == 2
