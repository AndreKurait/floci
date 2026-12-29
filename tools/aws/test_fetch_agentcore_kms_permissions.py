"""What the Bedrock AgentCore developer guide says of a resource's customer managed key is copied whole or not at all."""
import json

import pytest

import fetch_agentcore_kms_permissions as f

LEAD = ("In this case, you need to the add the following policy to the IAM user or role that you are using to setup "
        "memory.")
ACTIONS = ["kms:CreateGrant", "kms:ReEncrypt*"]
VIA = {"StringEquals": {"kms:ViaService": "bedrock-agentcore.us-east-1.amazonaws.com"}}


def statement(actions=ACTIONS, conditions=VIA, effect="Allow"):
    return {"Effect": effect, "Action": actions, "Resource": "*", "Condition": conditions}


def page(lead=LEAD, statements=(statement(),), anchor=f.MEMORY_SECTION):
    return (f'<div id="main-col-body"><h1 id="{anchor}">Encrypt your memory</h1><p>By default. {lead}</p>'
            f'<pre class="programlisting"><code>{json.dumps({"Statement": [*statements]})}</code></pre></div>'
            f'<div class="prev-next"></div>')


def served(memory=None):
    return {f.MEMORY_PAGE: memory or page()}.__getitem__


@pytest.mark.parametrize("lead", [LEAD, LEAD.replace("to the add", "to add")])
def test_copies_what_who_sets_up_a_memory_needs(lead):
    built = f.build(served(page(lead=lead)))
    assert built["_source"]["pages"] == [f.MEMORY_PAGE]
    assert built["memory"] == {"sentence": lead, "actions": ACTIONS,
                               "viaService": "bedrock-agentcore.us-east-1.amazonaws.com"}


@pytest.mark.parametrize("text, refusal", [
    (page(anchor="moved"), "has no section " + f.MEMORY_SECTION),
    (page(lead=LEAD.replace("you need", "you may need")), "the policy of who sets up a memory"),
    (page(statements=(statement(), statement())), "gives 2 statements"),
    (page(statements=()), "gives 0 statements"),
    (page(statements=(statement(effect="Deny"),)), "a statement of another form"),
    (page(statements=(statement(actions=[]),)), "a statement of another form"),
    (page(statements=(statement(actions=["kms:*"]),)), "a statement of another form"),
    (page(statements=(statement(conditions={**VIA, "Bool": {"kms:GrantIsForAWSResource": "true"}}),)),
     "a statement of another form"),
    (page(statements=(statement(conditions={"StringEquals": {"kms:CallerAccount": "111122223333"}}),)),
     "a statement of another form"),
])
def test_a_changed_page_is_refused(text, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.build(served(text))


def test_drift_is_detected_and_the_date_changes_nothing():
    original = f.build(served())
    original["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(original, *f.fetch_all(served()))
    assert f.stale(original, *f.fetch_all(served(page(statements=(statement(ACTIONS[:1]),)))))


def test_the_vendored_file_is_written_and_verified(tmp_path, monkeypatch, capsys):
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "agentcore.json")
    monkeypatch.setattr(f, "__file__", str(tmp_path / "fetch.py"))
    assert f.main([], fetch=served()) == 0
    assert json.loads(f.OUTPUT.read_text())["memory"]["actions"] == ACTIONS
    assert f.main(["--verify"], fetch=served()) == 0
    assert f.main(["--verify"], fetch=served(page(statements=(statement(ACTIONS[:1]),)))) == 1
    assert "make iam-authorized-actions-sync" in capsys.readouterr().err

    def unreachable(url):
        raise OSError("no network")
    assert f.main(["--verify"], fetch=unreachable) == 2
