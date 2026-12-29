"""What the Bedrock user guide says of a guardrail's customer managed key is copied whole or not at all."""
import json

import pytest

import fetch_bedrock_kms_permissions as f

SYMMETRIC = "In these situations, make sure to create a symmetric encryption key."
CREATORS = ("Attach the following identity-based policy to a role to allow it to create and manage guardrails.",
            ["kms:Decrypt", "kms:DescribeKey", "kms:CreateGrant"])
USERS = ("Attach the following identity-based policy to a role to allow it to use the guardrail you encrypted during "
         "model inference or while invoking an agent.", ["kms:Decrypt"])
KEY = "arn:aws:kms:us-east-1:123456789012:key/key-id"


def policy(*statements):
    return (f'<pre class="programlisting"><!--DEBUG: cli (json)--><code class="json ">'
            f'{json.dumps({"Version": "2012-10-17", "Statement": statements})}</code></pre>')


def identity(actions, **changed):
    return policy({"Sid": "AllowRole", "Effect": "Allow", "Action": actions, "Resource": KEY, **changed})


def key_policy(*allowed):
    return policy(*({"Sid": "Permissions", "Effect": "Allow",
                     "Principal": {"AWS": "arn:aws:iam::111122223333:user/role"}, "Action": actions, "Resource": "*"}
                    for actions in allowed))


def page(symmetric=SYMMETRIC, creators=None, users=None, granted=None, section=f.SECTION):
    return (f'<div id="main-col-body"><h1 id="{section}">Create a key</h1><p>You encrypt your guardrails with keys. '
            f'{symmetric} </p><ol><li><p>Add the following policy statements.</p>'
            f'{granted or key_policy(["kms:CreateGrant", *CREATORS[1][:2]], "kms:Decrypt")}</li><li>'
            f'<p>{CREATORS[0]} Replace the key-id.</p>{creators or identity(CREATORS[1])}</li><li>'
            f'<p>{USERS[0]} Replace the key-id.</p>{users or identity(USERS[1])}</li></ol></div>'
            f'<div class="prev-next"></div>')


def served(text=None):
    return {f.PAGE: text or page()}.__getitem__


def test_copies_the_sentences_and_the_actions():
    built = f.build(served())
    assert built["_source"]["pages"] == [f.PAGE]
    assert built["symmetric"] == SYMMETRIC
    assert built["creators"] == {"sentence": CREATORS[0], "actions": CREATORS[1]}
    assert built["users"] == {"sentence": USERS[0], "actions": USERS[1]}


@pytest.mark.parametrize("text, refusal", [
    (page(section="moved"), "has no section " + f.SECTION),
    (page(symmetric=SYMMETRIC.replace("make sure to", "you can")), "the kind of key a guardrail takes"),
    (page().replace("create and manage", "create"), "whoever creates and manages guardrails"),
    (page().replace(" or while invoking an agent", ""), "whoever uses a guardrail"),
    (page(creators="<p>None.</p>"), "not one policy"),
    (page(creators=identity(CREATORS[1]) * 2), "not one policy"),
    (page(creators=identity([])), "not one policy"),
    (page(creators=identity(CREATORS[1], Effect="Deny")), "not one policy"),
    (page(creators=identity(CREATORS[1], Resource="*")), "not one policy"),
    (page(creators=identity(CREATORS[1], Condition={"Bool": {"kms:GrantIsForAWSResource": "true"}})), "not one policy"),
    (page(users=policy()), "not one policy"),
    (page(granted="<p>None.</p>"), "gives 0 key policies"),
    (page(granted=key_policy(CREATORS[1])), "read it again"),
    (page(granted=key_policy(CREATORS[1], ["kms:Decrypt", "kms:DescribeKey"])), "read it again"),
])
def test_a_changed_page_is_refused(text, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.build(served(text))


CHANGED = page(creators=identity(CREATORS[1][:2]), granted=key_policy(CREATORS[1][:2], "kms:Decrypt"))


def test_drift_is_detected_and_the_date_changes_nothing():
    original = f.build(served())
    original["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(original, *f.fetch_all(served()))
    assert f.stale(original, *f.fetch_all(served(CHANGED)))


def test_the_vendored_file_is_written_and_verified(tmp_path, monkeypatch, capsys):
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "bedrock.json")
    monkeypatch.setattr(f, "__file__", str(tmp_path / "fetch.py"))
    assert f.main([], fetch=served()) == 0
    assert json.loads(f.OUTPUT.read_text())["creators"]["actions"] == CREATORS[1]
    assert f.main(["--verify"], fetch=served()) == 0
    assert f.main(["--verify"], fetch=served(CHANGED)) == 1
    assert "make iam-authorized-actions-sync" in capsys.readouterr().err

    def unreachable(url):
        raise OSError("no network")
    assert f.main(["--verify"], fetch=unreachable) == 2
