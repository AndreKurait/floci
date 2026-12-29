"""What the Lambda developer guide says of a web function revision's customer managed key is copied whole or not at
all."""
import json

import pytest

import fetch_lambda_web_kms_permissions as f

LEAD = "To create a revision with a customer managed key, you need the following permissions on the AWS KMS key:"
READER = ("Principals that read a revision with <code>GetWebFunctionRevision</code> also need <code>kms:Decrypt</code> "
          "on the key to see its environment variables.")
ITEMS = ("<code>kms:DescribeKey</code> – Required with the key.",
         f"<code>kms:Decrypt</code> – Lambda calls it. {READER}")
REVISIONS = "arn:aws:lambda:us-east-1:111122223333:web-function/my-function/revision/*"
VIA = {"StringEquals": {"kms:ViaService": "lambda.us-east-1.amazonaws.com"}}
CONTEXT = {"StringLike": {"kms:EncryptionContext:aws:lambda:WebFunctionRevisionArn": REVISIONS}}
CREATOR = {"AWS": "arn:aws:iam::111122223333:role/MyWebFunctionDeployRole"}
LAMBDA = {"Effect": "Allow", "Principal": {"Service": "lambda.amazonaws.com"}, "Action": "kms:Decrypt",
          "Resource": "*"}


def statement(actions, conditions, effect="Allow"):
    return {"Effect": effect, "Principal": CREATOR, "Action": actions, "Resource": "*", "Condition": conditions}


STATEMENTS = (LAMBDA, statement(["kms:Decrypt"], {**CONTEXT, **VIA}), statement("kms:DescribeKey", VIA))


def page(lead=LEAD, items=ITEMS, statements=STATEMENTS, permissions=f.PERMISSIONS_SECTION, policy=f.POLICY_SECTION,
         policies=1):
    listed = "".join(f"<li><p>{item}</p></li>" for item in items)
    block = f'<pre class="programlisting"><code>{json.dumps({"Statement": [*statements]})}</code></pre>'
    return (f'<div id="main-col-body"><h2 id="{permissions}">Configuring permissions</h2><p>{lead}</p>'
            f'<ul>{listed}</ul><h2 id="{policy}">Example key policy</h2><p>The policy.</p>{block * policies}</div>'
            f'<div class="prev-next"></div>')


def served(text=None):
    return {f.PAGE: text or page()}.__getitem__


def test_copies_what_the_creator_needs_and_the_policy_gives_it():
    built = f.build(served())
    assert built["_source"]["pages"] == [f.PAGE]
    assert built["required"] == {"sentence": LEAD, "actions": ["kms:DescribeKey", "kms:Decrypt"]}
    assert built["reader"] == {"sentence": READER.replace("<code>", "").replace("</code>", ""),
                               "operation": "GetWebFunctionRevision", "action": "kms:Decrypt"}
    # Not the statement of Lambda's own principal.
    assert built["creator"] == [
        {"actions": ["kms:Decrypt"], "viaService": "lambda.us-east-1.amazonaws.com",
         "context": {"key": "aws:lambda:WebFunctionRevisionArn", "holds": REVISIONS}},
        {"actions": ["kms:DescribeKey"], "viaService": "lambda.us-east-1.amazonaws.com"}]


@pytest.mark.parametrize("text, refusal", [
    (page(permissions="moved"), "has no section " + f.PERMISSIONS_SECTION),
    (page(policy="moved"), "has no section " + f.POLICY_SECTION),
    (page(lead=LEAD.replace("you need", "you may need")), "the permissions on the key"),
    (page(items=()), "gives no list of AWS KMS actions"),
    (page(items=(*ITEMS, "every other action")), "gives no list of AWS KMS actions"),
    (page(items=(ITEMS[0], "<code>kms:Decrypt</code> – Lambda calls it.")), "who sees a revision's environment"),
    (page(items=(ITEMS[0], ITEMS[1].replace("also need", "may need"))), "who sees a revision's environment"),
    (page(policies=2), "gives 2 key policies"),
    (page(statements=(LAMBDA,)), "no statement of the key policy"),
    (page(statements=(statement("kms:Decrypt", CONTEXT),)), "a statement of another form"),
    (page(statements=(statement("kms:Decrypt", VIA, effect="Deny"),)), "a statement of another form"),
    (page(statements=(statement("kms:Decrypt", {**VIA, "Bool": {"kms:GrantIsForAWSResource": "true"}}),)),
     "a statement of another form"),
])
def test_a_changed_page_is_refused(text, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.build(served(text))


def test_drift_is_detected_and_the_date_changes_nothing():
    original = f.build(served())
    original["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(original, *f.fetch_all(served()))
    assert f.stale(original, *f.fetch_all(served(page(items=ITEMS[1:]))))


def test_the_vendored_file_is_written_and_verified(tmp_path, monkeypatch, capsys):
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "lambda-web.json")
    monkeypatch.setattr(f, "__file__", str(tmp_path / "fetch.py"))
    assert f.main([], fetch=served()) == 0
    assert json.loads(f.OUTPUT.read_text())["required"]["actions"] == ["kms:DescribeKey", "kms:Decrypt"]
    assert f.main(["--verify"], fetch=served()) == 0
    assert f.main(["--verify"], fetch=served(page(items=ITEMS[1:]))) == 1
    assert "make iam-authorized-actions-sync" in capsys.readouterr().err

    def unreachable(url):
        raise OSError("no network")
    assert f.main(["--verify"], fetch=unreachable) == 2
