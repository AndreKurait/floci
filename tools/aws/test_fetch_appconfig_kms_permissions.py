"""What configuration data under a customer managed key needs of AWS KMS is copied from AWS's pages, drift refused."""
import json

import pytest

import fetch_appconfig_kms_permissions as f

WRITTEN = ("Each time a new version of configuration data is created using the "
           '<a href="a.html">CreateHostedConfigurationVersion</a> API operation, AWS AppConfig generates an AWS KMS '
           'data key from the <code class="code">KmsKeyIdentifier</code> to encrypt the data before storing it.')
READ = ("When the data is later accessed, either during the GetHostedConfigurationVersion or StartDeployment API\n"
        "operations, AWS AppConfig decrypts the configuration data using information about the generated data key.")
DEPLOYED = ("AWS AppConfig generates the AWS KMS data key with this KmsKeyIdentifier to encrypt data on the "
            "StartDeployment API operation.")
CREATES = ("To encrypt hosted configuration data with a customer managed key, the identity calling "
           "CreateHostedConfigurationVersion needs the following policy statement which can be assigned to a user, "
           "group, or role:")
DEPLOYS = ("When calling the AWS AppConfig StartDeployment API operation, the identity calling StartDeployment needs "
           "the following IAM policy which can be assigned to a user, group, or role:")
RETRIEVES = ("When calling the AWS AppConfig GetLatestConfiguration API operation, the identity calling "
             "GetLatestConfiguration needs the following policy which can be assigned to a user, group, or role:")
DEPLOYMENT = "arn:aws:appconfig:Region:account_ID:application/application_ID/environment/environment_ID/deployment/ID"
VERSION = "aws:appconfig:hostedconfigurationversion:arn"


def sent(value):
    return f'<pre class="programlisting"><!--DEBUG: cli (json)--><code>{json.dumps(value)}</code></pre>'


def policy(said, *actions, effect="Allow"):
    statement = {"Effect": effect, "Action": actions[0] if len(actions) == 1 else list(actions), "Resource": "arn"}
    return f"<p>{said}</p><p>JSON</p>" + sent({"Version": "2012-10-17", "Statement": [statement]})


def record(context=None, source="kms.amazonaws.com"):
    return {"eventVersion": "1.08", "eventSource": source, "eventName": "Decrypt",
            "userIdentity": {"type": "IAMUser", "invokedBy": "appconfig.amazonaws.com"},
            "requestParameters": {"encryptionContext": context or {"aws:appconfig:deployment:arn": DEPLOYMENT}}}


def page(said=(WRITTEN, READ, DEPLOYED), creates=("kms:GenerateDataKey",), deploys=("kms:GenerateDataKey*",),
         retrieves=("kms:Decrypt",), events=(record(),), heading=f.SECTION, effect="Allow", more=""):
    return (f'<div id="main-col-body"><h2 id="{heading}">Data encryption at rest</h2>'
            + "".join(f"<p>{each}</p>" for each in said) + policy(CREATES, *creates, effect=effect)
            + policy(DEPLOYS, *deploys) + policy(RETRIEVES, *retrieves) + more + "".join(map(sent, events))
            + '<h2 id="next">Next</h2></div><div class="prev-next"></div>')


def check(sentence=f"Hosted data keys carry {VERSION} naming the version, so a\n    key scoped to one refuses.",
          key=VERSION, kind="hostedconfigurationversion"):
    return (f'"""a check."""\n_VERSION_CTX = "kms:EncryptionContext:{key}"\n\n\ndef run(ctx):\n    """{sentence}"""\n'
            f'    arn = f"{{ctx.prefix}}/{kind}"\n    return arn\n')


def build(recorded=None, **changed):
    return f.build({f.PAGE: page(**changed), f.CHECK: recorded or check()}.__getitem__)


def test_copies_each_sentence_policy_and_encryption_context():
    built = build()
    assert built["versionEncrypted"]["operations"] == ["CreateHostedConfigurationVersion"]
    assert built["versionDecrypted"] == {"sentence": READ.replace("\n", " "),
                                         "operations": ["GetHostedConfigurationVersion", "StartDeployment"]}
    assert built["deploymentEncrypted"] == {"sentence": DEPLOYED, "operations": ["StartDeployment"]}
    assert built["callers"] == {
        "CreateHostedConfigurationVersion": {"sentence": CREATES, "action": "kms:GenerateDataKey"},
        "StartDeployment": {"sentence": DEPLOYS, "action": "kms:GenerateDataKey*"},
        "GetLatestConfiguration": {"sentence": RETRIEVES, "action": "kms:Decrypt"}}
    assert built["event"] == {"name": "Decrypt", "invokedBy": "appconfig.amazonaws.com", "encryptionContext": {
        "key": "aws:appconfig:deployment:arn", "service": "appconfig", "resource": "deployment"}}
    assert built["versionContext"] == {
        "key": VERSION, "resource": "hostedconfigurationversion", "check": f.CHECK,
        "sentence": f"Hosted data keys carry {VERSION} naming the version"}


@pytest.mark.parametrize("changed, refusal", [
    ({"heading": "encryption"}, "has no section appconfig-security-data-encryption"),
    ({"said": (READ, DEPLOYED)}, "0 sentences on what encrypts a hosted version"),
    ({"said": (WRITTEN, DEPLOYED)}, "0 sentences on what decrypts a hosted version"),
    ({"said": (WRITTEN, READ)}, "0 sentences on what encrypts a deployment"),
    ({"said": (WRITTEN, READ, DEPLOYED, DEPLOYED)}, "2 sentences on what encrypts a deployment"),
    ({"creates": ("kms:GenerateDataKey", "kms:Decrypt")}, "not one allowing one action"),
    ({"effect": "Deny"}, "not one allowing one action"),
    ({"more": policy(DEPLOYS, "kms:Decrypt")}, "not one allowing one action"),
    ({"more": f"<p>{DEPLOYS}</p>", "events": ()}, "and none after"),
    ({"events": ()}, "gives 0 AWS CloudTrail events"),
    ({"events": (record(source="appconfig.amazonaws.com"),)}, "not one of AWS KMS with one pair"),
    ({"events": (record({"aws:appconfig:deployment:arn": DEPLOYMENT, "other": "b"}),)}, "not one of AWS KMS with one"),
    ({"events": (record({"aws:appconfig:deployment:arn": "7"}),)}, "not an ARN"),
    ({"recorded": check(sentence="Hosted data keys name the version.")}, "its wording changed"),
    ({"recorded": check(key="aws:appconfig:deployment:arn")}, "of a key it conditions on"),
    ({"recorded": check() + '\n    other = "/deployment"\n'}, "not in one resource"),
])
def test_a_changed_page_or_check_is_refused(changed, refusal):
    with pytest.raises(ValueError, match=refusal):
        build(**changed)


def test_drift_is_detected_and_the_date_changes_nothing():
    original = build()
    original["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(original, page(), check())
    assert f.stale(original, page(retrieves=("kms:ReEncryptFrom",)), check())
    assert f.stale(original, page(), check(kind="version"))


def test_the_vendored_file_is_written_and_verified(tmp_path, monkeypatch, capsys):
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "appconfig.json")
    monkeypatch.setattr(f, "__file__", str(tmp_path / "fetch.py"))

    def served(**changed):
        return {f.PAGE: page(**changed), f.CHECK: check()}.__getitem__
    assert f.main([], fetch=served()) == 0
    assert json.loads(f.OUTPUT.read_text())["_source"]["pages"] == [f.PAGE, f.CHECK]
    assert f.main(["--verify"], fetch=served()) == 0
    assert f.main(["--verify"], fetch=served(retrieves=("kms:ReEncryptFrom",))) == 1
    assert "make iam-authorized-actions-sync" in capsys.readouterr().err
    with pytest.raises(ValueError, match="gives 0 AWS CloudTrail events"):
        f.main(["--verify"], fetch=served(events=()))

    def unreachable(url):
        raise OSError("no network")
    assert f.main(["--verify"], fetch=unreachable) == 2
