"""What the Amazon EFS user guide says of a file system encrypted with a KMS key is copied from its three pages."""
import json

import pytest

import fetch_efs_kms_permissions as f

CALLER = ("When a file system is created or replicated to a file system in the same account, Amazon EFS uses a\n "
          "Forward Access Session (FAS) to make KMS calls using the caller's credentials.")
LEAD = ("The following list describes all the AWS KMS\u2013related permissions that are required or\n otherwise "
        "supported by Amazon EFS for encrypted at rest file systems:")
CONTEXT = "The file system ID is the encryption context for all file systems that are encrypted at rest."


def main_text(*sections):
    parts = "".join(f'<h2 id="{name}">{name}</h2>{text}' for name, text in sections)
    return f'<div id="main-col-body">{parts}<h2 id="next">Next</h2></div><div class="prev-next"></div>'


def encryption(sentence=CALLER, heading=f.PROCESS_SECTION):
    return main_text(("other", "<p>Other.</p>"), (heading, f"<p>{sentence}</p>"))


def permission(action, needed="Required"):
    return f'<li class="listitem">\n<p>\n<b>{action}</b> \u2013 ({needed}) Does\n something.</p>\n</li>'


def keys(*items, lead=LEAD, heading=f.KEYS_SECTION):
    items = items or (permission("kms:Encrypt", "Optional"), permission("kms:Decrypt"), permission("kms:CreateGrant"))
    return main_text((heading, f'<p>{lead}</p><div class="itemizedlist"><ul>{"".join(items)}</ul></div>'))


def events(*pairs, sentence=CONTEXT, heading=f.CONTEXT_SECTION):
    pairs = pairs or ('"aws:elasticfilesystem:filesystem:id" : "fs-4EXAMPLE"',)
    code = "\n".join(('"encryptionContext": {', *pairs, "}"))
    return main_text((heading, f'<p>{sentence}</p><pre class="programlisting"><code>{code}</code></pre>'))


def served(**changed):
    return {f.ENCRYPTION_PAGE: changed.get("encryption", encryption()), f.KEYS_PAGE: changed.get("keys", keys()),
            f.EVENTS_PAGE: changed.get("events", events())}.__getitem__


def test_copies_whose_credentials_the_required_actions_and_the_context():
    built = f.build(served())
    assert built["_source"]["pages"] == list(f.SOURCES)
    assert built["caller"] == " ".join(CALLER.split())
    assert built["required"] == {"sentence": " ".join(LEAD.split()), "actions": ["kms:Decrypt", "kms:CreateGrant"]}
    assert built["context"] == {"sentence": CONTEXT, "value": "file system ID",
                                "key": "aws:elasticfilesystem:filesystem:id"}


@pytest.mark.parametrize("changed, refusal", [
    ({"encryption": encryption(heading="moved")}, "has no section " + f.PROCESS_SECTION),
    ({"encryption": encryption("EFS makes KMS calls with its own credentials.")}, "whose credentials"),
    ({"keys": keys(heading="moved")}, "has no section " + f.KEYS_SECTION),
    ({"keys": keys(lead="Some permissions:")}, "the permissions EFS needs"),
    ({"keys": keys(permission("kms:Decrypt", "Optional"))}, "no list of AWS KMS actions"),
    ({"keys": keys(permission("kms:Decrypt"), permission("kms:CreateGrant", "Sometimes"))}, "no list of AWS KMS"),
    ({"events": events(heading="moved")}, "has no section " + f.CONTEXT_SECTION),
    ({"events": events(sentence="EFS sends a context.")}, "the encryption context"),
    ({"events": events('"other" : "fs-4EXAMPLE"')}, "not one"),
    ({"events": events('"aws:a:id" : "fs-4EXAMPLE"', '"aws:b:id" : "fs-4EXAMPLE"')}, "not one"),
])
def test_a_changed_page_is_refused(changed, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.build(served(**changed))


def test_drift_is_detected_and_the_date_changes_nothing():
    original = f.build(served())
    original["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(original, *f.fetch_all(served()))
    assert f.stale(original, *f.fetch_all(served(keys=keys(permission("kms:Decrypt")))))


def test_the_vendored_file_is_written_and_verified(tmp_path, monkeypatch, capsys):
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "efs.json")
    monkeypatch.setattr(f, "__file__", str(tmp_path / "fetch.py"))
    assert f.main([], fetch=served()) == 0
    assert json.loads(f.OUTPUT.read_text())["required"]["actions"] == ["kms:Decrypt", "kms:CreateGrant"]
    assert f.main(["--verify"], fetch=served()) == 0
    assert f.main(["--verify"], fetch=served(keys=keys(permission("kms:Decrypt")))) == 1
    assert "make iam-authorized-actions-sync" in capsys.readouterr().err

    def unreachable(url):
        raise OSError("no network")
    assert f.main(["--verify"], fetch=unreachable) == 2
