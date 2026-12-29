"""What a schedule encrypted with a customer managed key needs of AWS KMS is copied from AWS's page, drift refused."""
import json

import pytest

import fetch_scheduler_kms_permissions as f

CALLER = ("You must add the following AWS KMS actions to the permission policy associated with any principal (users,\n"
          "groups, or roles) that calls the EventBridge Scheduler API when creating a schedule.")
ROLE = ("You must add the following action to your schedule's execution role permissions policy to provide access to\n"
        "EventBridge Scheduler to call the AWS KMS API when decrypting your data.")
VALIDATES = ('<strong><code class="code">kms:DescribeKey</code></strong> – Required in order to validate that the key '
             'you provide is a <a href="keys.html">symmetric</a> encryption KMS key.')
ENCRYPTS = ('<strong><code class="code">kms:GenerateDataKey</code></strong> – Required in order to generate the data '
            'key that EventBridge Scheduler uses to perform client side encryption.')
DECRYPTS = ('<strong><code class="code">kms:Decrypt</code></strong> – Required decrypt the encrypted data key that '
            'EventBridge Scheduler stores together with your encrypted data.')
SCHEDULE = "arn:aws:scheduler:us-west-2:123456789012:schedule/default/run"


def record(context=None, source="kms.amazonaws.com", **identity):
    return {"eventSource": source, "eventName": "Decrypt",
            "userIdentity": {"type": "AssumedRole", "sessionContext": {"sessionIssuer": {"type": "Role"}}, **identity},
            "requestParameters": {"encryptionContext": context or {"aws:scheduler:schedule:arn": SCHEDULE}}}


def items(*needed):
    return "<ul>" + "".join(f'<li class="listitem"><p>{each}</p></li>' for each in needed) + "</ul>"


def page(caller=CALLER, needed=(VALIDATES, ENCRYPTS, DECRYPTS), role=ROLE, delivered=(DECRYPTS,), events=(record(),),
         heading=f.CALLER_SECTION):
    passed = items('<strong><code class="code">iam:PassRole</code></strong> – Required to pass the execution role.')
    examples = "".join(f'<pre class="programlisting"><!--DEBUG: cli (json)--><code>{json.dumps(event)}</code></pre>'
                       for event in events)
    return (f'<div id="main-col-body"><h4 id="{heading}">Identity-based</h4><p>{caller}</p>{items(*needed)}'
            f'<p>These are in addition to the following actions:</p>{passed}'
            f'<h4 id="{f.ROLE_SECTION}">Execution role</h4><p>{role}</p>{items(*delivered)}'
            f'<h2 id="{f.EVENT_SECTION}">Event</h2>{examples}</div><div class="prev-next"></div>')


def test_copies_what_the_caller_and_the_execution_role_need_and_what_the_event_says():
    built = f.build(page())
    assert built["caller"]["sentence"] == CALLER.replace("\n", " ")
    assert {use: built["caller"][use]["action"] for use in ("validates", "encrypts", "decrypts")} == {
        "validates": "kms:DescribeKey", "encrypts": "kms:GenerateDataKey", "decrypts": "kms:Decrypt"}
    assert built["caller"]["validates"]["sentence"] == (
        "kms:DescribeKey – Required in order to validate that the key you provide is a symmetric encryption KMS key.")
    assert built["executionRole"] == {"sentence": ROLE.replace("\n", " "), "decrypts": built["caller"]["decrypts"]}
    assert built["event"] == {
        "name": "Decrypt", "identity": "AssumedRole", "issuer": "Role", "invokedBy": None,
        "encryptionContext": {"key": "aws:scheduler:schedule:arn", "service": "scheduler", "resource": "schedule"}}
    assert f.build(page(events=[record(invokedBy="scheduler.amazonaws.com")]))["event"]["invokedBy"] == (
        "scheduler.amazonaws.com")


@pytest.mark.parametrize("changed, refusal", [
    ({"heading": "permissions"}, "has no section key-management-iam-permissions-identity-based"),
    ({"caller": "A policy is optional."}, "0 sentences on who needs the actions"),
    ({"role": "A policy is optional."}, "0 sentences on who needs the actions"),
    ({"needed": (ENCRYPTS, DECRYPTS)}, "0 sentences on what Scheduler's look at the key"),
    ({"needed": (VALIDATES, DECRYPTS)}, "0 sentences on what Scheduler's encryption"),
    ({"needed": (VALIDATES, ENCRYPTS)}, "0 sentences on what Scheduler's decryption for a caller"),
    ({"needed": (VALIDATES, ENCRYPTS, DECRYPTS, DECRYPTS)}, "2 sentences on what Scheduler's decryption for a caller"),
    ({"needed": (VALIDATES, ENCRYPTS, DECRYPTS, '<code class="code">kms:CreateGrant</code> – Required too.')},
     "gives 4 AWS KMS actions"),
    ({"delivered": ()}, "0 sentences on what Scheduler's decryption for a delivery"),
    ({"delivered": (DECRYPTS, ENCRYPTS)}, "gives 2 AWS KMS actions"),
    ({"events": ()}, "gives 0 AWS CloudTrail events"),
    ({"events": (record(source="scheduler.amazonaws.com"),)}, "not one of AWS KMS with one pair"),
    ({"events": (record({"aws:scheduler:schedule:arn": SCHEDULE, "other": "b"}),)}, "not one of AWS KMS with one pair"),
    ({"events": (record({"aws:scheduler:schedule:arn": "run"}),)}, "not an ARN"),
])
def test_a_changed_page_is_refused(changed, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.build(page(**changed))


def test_drift_is_detected_and_the_date_changes_nothing():
    original = f.build(page())
    original["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(original, page())
    assert f.stale(original, page(needed=(VALIDATES, ENCRYPTS.replace("GenerateDataKey", "Encrypt"), DECRYPTS)))
    assert f.stale(original, page(events=[record({"aws:scheduler:arn": SCHEDULE})]))


def test_the_vendored_file_is_written_and_verified(tmp_path, monkeypatch, capsys):
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "scheduler.json")
    monkeypatch.setattr(f, "__file__", str(tmp_path / "fetch.py"))
    assert f.main([], fetch=lambda url: page()) == 0
    assert json.loads(f.OUTPUT.read_text())["_source"]["page"] == f.PAGE
    assert f.main(["--verify"], fetch=lambda url: page()) == 0
    changed = DECRYPTS.replace("kms:Decrypt", "kms:ReEncryptFrom")
    assert f.main(["--verify"], fetch=lambda url: page(delivered=(changed,))) == 1
    assert "make iam-authorized-actions-sync" in capsys.readouterr().err
    assert f.main(["--verify"], fetch=lambda url: page(needed=())) == 2

    def unreachable(url):
        raise OSError("no network")
    assert f.main(["--verify"], fetch=unreachable) == 2
