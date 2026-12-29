"""What who creates a Neptune DB cluster under a KMS key needs on it is copied from the Neptune user guide."""
import json

import pytest

import fetch_neptune_kms_permissions as f

LEAD = ("The IAM user or role creating a Neptune DB Cluster must have at least the\n following permissions for the KMS "
        "key:")


def listed(*actions):
    items = "".join(f'<li class="listitem">\n<p>\n<code class="code">"{action}"</code>\n</p>\n</li>'
                    for action in actions)
    return f'<div class="itemizedlist">\n\n<ul class="itemizedlist">{items}</ul></div>'


def page(*items, heading=f.SECTION, lead=LEAD):
    return (f'<div id="main-col-body"><h2 id="other">Other</h2><p>{LEAD}</p>{listed("kms:ListKeys")}'
            f'<h2 id="{heading}">Key permissions</h2><p>{lead}</p>\n{listed(*items)}\n<p>An example:</p>'
            f'<h2 id="next">Next</h2></div><div class="prev-next"></div>')


PAGE = page("kms:Encrypt", "kms:ReEncryptTo")


def served(text=PAGE):
    return {f.PAGE: text}.__getitem__


def test_copies_what_the_guide_asks_of_who_creates_a_cluster_without_its_quotes():
    built = f.build(served())
    assert built["_source"]["pages"] == [f.PAGE]
    assert built["creates"] == {
        "sentence": "The IAM user or role creating a Neptune DB Cluster must have at least the following permissions "
                    "for the KMS key:",
        "actions": ["kms:Encrypt", "kms:ReEncryptTo"]}


@pytest.mark.parametrize("text, refusal", [
    (page("kms:Encrypt", heading="other-section"), "has no section " + f.SECTION),
    (page(), "not one list of AWS KMS actions"),
    (page("kms:Encrypt", "any other"), "not one list of AWS KMS actions"),
    (page("kms:Encrypt", lead="A user needs:"), "not one list of AWS KMS actions"),
])
def test_a_changed_page_is_refused(text, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.build(served(text))


def test_drift_is_detected_and_the_date_changes_nothing():
    original = f.build(served())
    original["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(original, *f.fetch_all(served()))
    assert f.stale(original, page("kms:Encrypt"))


def test_the_vendored_file_is_written_and_verified(tmp_path, monkeypatch, capsys):
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "neptune.json")
    monkeypatch.setattr(f, "__file__", str(tmp_path / "fetch.py"))
    assert f.main([], fetch=served()) == 0
    assert json.loads(f.OUTPUT.read_text())["creates"]["actions"] == ["kms:Encrypt", "kms:ReEncryptTo"]
    assert f.main(["--verify"], fetch=served()) == 0
    assert f.main(["--verify"], fetch=served(page("kms:Encrypt"))) == 1
    assert "make iam-authorized-actions-sync" in capsys.readouterr().err

    def unreachable(url):
        raise OSError("no network")
    assert f.main(["--verify"], fetch=unreachable) == 2
