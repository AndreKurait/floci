"""What the EventBridge user guide says of a pipe's customer managed key is copied whole or not at all."""
import copy
import json

import pytest

import fetch_pipes_kms_permissions as f

LEAD = "The following example key policy provides the required permissions for a pipe:"
ITEMS = ("kms:DescribeKey", "kms:GenerateDataKey", "kms:Decrypt")
ROLE = "arn:aws:iam::123456789012:role/pipe-execution-role"
CONTEXT = {"ArnEquals": {"kms:EncryptionContext:aws:pipe:arn": "arn:aws:pipes:us-east-1:123456789012:pipe/pipe-name"},
           "ForAnyValue:StringEquals": {"kms:EncryptionContextKeys": ["aws:pipe:arn"]}}
POLICY = {"Version": "2012-10-17", "Statement": [
    {"Effect": "Allow", "Principal": {"AWS": ROLE}, "Action": ["kms:DescribeKey"], "Resource": "*"},
    {"Effect": "Allow", "Principal": {"AWS": ROLE + "e"}, "Action": ["kms:GenerateDataKey", "kms:Decrypt"],
     "Resource": "*", "Condition": CONTEXT}]}


def policy(statement=1, **changed):
    document = copy.deepcopy(POLICY)
    document["Statement"][statement].update(changed)
    return document


def page(lead=LEAD, items=ITEMS, documents=(POLICY,), section=f.SECTION):
    listed = "".join(f"<li><p><code>{item}</code></p></li>" for item in items)
    shown = "".join(f'<pre class="programlisting"><code class="json">{json.dumps(document)}</code></pre>'
                    for document in documents)
    return (f'<div id="main-col-body"><h2 id="{section}">Key policy</h2><p>{lead}</p><ul>{listed}</ul>{shown}'
            f'<h2 id="other">Other</h2></div><div class="prev-next"></div>')


def served(text=None):
    return {f.PAGE: text or page()}.__getitem__


def test_copies_the_required_actions_the_role_and_the_encryption_context():
    built = f.build(served())
    assert built["_source"]["pages"] == [f.PAGE]
    assert built["required"] == {"sentence": LEAD, "actions": list(ITEMS)}
    assert built["role"] == "pipe-execution-role"
    assert built["context"] == {"key": "aws:pipe:arn", "service": "pipes", "resource": "pipe",
                                "actions": ["kms:Decrypt", "kms:GenerateDataKey"]}


@pytest.mark.parametrize("text, refusal", [
    (page(section="moved"), "has no section " + f.SECTION),
    (page(lead=LEAD.replace("required", "usual")), "what a pipe requires of its key"),
    (page(documents=()), "gives 0 key policies"),
    (page(documents=(POLICY, POLICY)), "gives 2 key policies"),
    (page(items=()), "lists .* as required"),
    (page(items=ITEMS[:2]), "lists .* as required"),
    (page(items=(*ITEMS, "every other action")), "lists .* as required"),
    (page(documents=(policy(Effect="Deny"),)), "not one that allows the pipe's execution role"),
    (page(documents=(policy(Principal={"Service": "pipes.amazonaws.com"}),)),
     "not one that allows the pipe's execution role"),
    (page(documents=(policy(Principal={"AWS": "arn:aws:iam::123456789012:root"}),)),
     "not one that allows the pipe's execution role"),
    (page(documents=(policy(Condition={}),)), "not as one pair"),
    (page(documents=(policy(0, Condition={"ArnEquals": {"kms:EncryptionContext:aws:pipe:arn": "*"},
                                          "ForAnyValue:StringEquals": CONTEXT["ForAnyValue:StringEquals"]}),)),
     "not to one ARN under its key"),
    (page(documents=(policy(Condition={"ArnEquals": CONTEXT["ArnEquals"]}),)), "not to one ARN under its key"),
])
def test_a_changed_page_is_refused(text, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.build(served(text))


def test_drift_is_detected_and_the_date_changes_nothing():
    original = f.build(served())
    original["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(original, *f.fetch_all(served()))
    changed = page(items=ITEMS[:2], documents=(policy(Action=["kms:GenerateDataKey"]),))
    assert f.stale(original, *f.fetch_all(served(changed)))


def test_the_vendored_file_is_written_and_verified(tmp_path, monkeypatch, capsys):
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "pipes.json")
    monkeypatch.setattr(f, "__file__", str(tmp_path / "fetch.py"))
    assert f.main([], fetch=served()) == 0
    assert json.loads(f.OUTPUT.read_text())["context"]["key"] == "aws:pipe:arn"
    assert f.main(["--verify"], fetch=served()) == 0
    changed = page(items=ITEMS[:2], documents=(policy(Action=["kms:GenerateDataKey"]),))
    assert f.main(["--verify"], fetch=served(changed)) == 1
    assert "make iam-authorized-actions-sync" in capsys.readouterr().err

    def unreachable(url):
        raise OSError("no network")
    assert f.main(["--verify"], fetch=unreachable) == 2
