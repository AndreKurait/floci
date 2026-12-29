"""What the OpenSearch Service developer guide says of a domain's customer managed key is copied whole or not at all."""
import json

import pytest

import fetch_opensearch_kms_permissions as f

NEEDED = ("If you want to use a key other than the AWS owned key, you must also have permissions to create grants for "
          "the key.")
VIA = {"kms:ViaService": "es.us-east-1.amazonaws.com"}
FOR_AWS = {"kms:GrantIsForAWSResource": "true"}
CONDITION = {"StringEquals": VIA, "Bool": FOR_AWS}


def page(needed=NEEDED, conditions=(CONDITION,), section=f.SECTION):
    shown = "".join(f'<pre class="programlisting"><code class="json">"Condition": {json.dumps(condition)}</code></pre>'
                    for condition in conditions)
    return (f'<div id="main-col-body"><h2 id="{section}">Permissions</h2><p>To use the console, you need these. '
            f'{needed} These permissions usually take a key policy.</p>{shown}<h2 id="other">Other</h2></div>'
            f'<div class="prev-next"></div>')


def served(text=None):
    return {f.PAGE: text or page()}.__getitem__


def test_copies_the_required_action_and_the_condition():
    built = f.build(served())
    assert built["_source"]["pages"] == [f.PAGE]
    assert built["required"] == {"sentence": NEEDED, "action": "kms:CreateGrant"}
    assert built["condition"] == {"endpoint": "es", "keys": ["kms:ViaService", "kms:GrantIsForAWSResource"]}


@pytest.mark.parametrize("text, refusal", [
    (page(section="moved"), "has no section " + f.SECTION),
    (page(needed=NEEDED.replace("must also", "can also")), "what a key other than the AWS owned key needs"),
    (page(needed=NEEDED + " " + NEEDED), "what a key other than the AWS owned key needs"),
    (page(conditions=()), "not by one condition"),
    (page(conditions=(CONDITION, CONDITION)), "not by one condition"),
    (page(conditions=({"StringEquals": VIA},)), "not by one condition"),
    (page(conditions=({**CONDITION, "Bool": {"kms:GrantIsForAWSResource": "false"}},)), "not by one condition"),
    (page(conditions=({**CONDITION, "StringEquals": {"kms:ViaService": "*"}},)), "not by one condition"),
    (page(conditions=({**CONDITION, "StringEquals": {**VIA, "kms:CallerAccount": "1"}},)), "not by one condition"),
])
def test_a_changed_page_is_refused(text, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.build(served(text))


def test_drift_is_detected_and_the_date_changes_nothing():
    original = f.build(served())
    original["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(original, *f.fetch_all(served()))
    assert f.stale(original, *f.fetch_all(served(page(needed=NEEDED.replace("create grant", "retire grant")))))


def test_the_vendored_file_is_written_and_verified(tmp_path, monkeypatch, capsys):
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "opensearch.json")
    monkeypatch.setattr(f, "__file__", str(tmp_path / "fetch.py"))
    assert f.main([], fetch=served()) == 0
    assert json.loads(f.OUTPUT.read_text())["required"]["action"] == "kms:CreateGrant"
    assert f.main(["--verify"], fetch=served()) == 0
    changed = page(needed=NEEDED.replace("create grant", "retire grant"))
    assert f.main(["--verify"], fetch=served(changed)) == 1
    assert "make iam-authorized-actions-sync" in capsys.readouterr().err

    def unreachable(url):
        raise OSError("no network")
    assert f.main(["--verify"], fetch=unreachable) == 2
