"""What a job run's user needs of the keys the run names is copied from AWS's pages, with drift refused."""
import json

import pytest

import fetch_emr_serverless_kms_permissions as f

NEEDS = ("The user who submits the job{} must have permissions to use the key. You can specify the permissions in a "
         "policy. If the user who submits the job lacks the KMS key permissions, EMR Serverless rejects the job run "
         "submission.")
LOGS = NEEDS.format(" or views the logs")
DISKS = NEEDS.format("")
LOG_ACTIONS = ["kms:GenerateDataKey", "kms:Decrypt"]
CONDITION = {"StringEquals": {"kms:ViaService": "emr-serverless.region.amazonaws.com",
                              "kms:EncryptionContext:key": "value"}}


def pre(code):
    shown = code if isinstance(code, str) else json.dumps(code, indent=2)
    return f'<pre class="programlisting"><code>{shown}</code></pre>'


def encrypts(what, configuration):
    return (f"<p>To encrypt {what} with your own KMS key, use the <code>{configuration}</code> configuration "
            f"when\n you submit a job run.</p>")


def allows(*actions, principal=True, **condition):
    user = {"Principal": {"AWS": "arn:aws:iam::111122223333:user/user-name"}}
    return {"Effect": "Allow", **(user if principal else {}), "Action": list(actions), "Resource": "*", **condition}


def policies(sentence, key_policy, *actions):
    """The section on the submitting user, between the sections on others, whose policies are not the user's."""
    others = pre(allows("kms:Encrypt"))
    return (f"<h3>Service permissions</h3>{others}<h3>Required user permissions</h3><p>{sentence}</p>"
            f"<h4>Example key policy</h4>{pre(', '.join(map(json.dumps, key_policy)))}"
            f"<p><b>Example IAM policy</b></p>{pre({'Statement': [allows(*actions, principal=False)]})}"
            f"{pre({'Statement': [allows('emr-serverless:GetDashboardForJobRun', principal=False)]})}"
            f"<h3>Role permissions</h3>{others}")


def logs(sentence=LOGS, example=None, actions=LOG_ACTIONS):
    return (encrypts("logs in your Amazon S3 bucket", "s3MonitoringConfiguration")
            + pre(example or {"monitoringConfiguration": {"s3MonitoringConfiguration": {
                "logUri": "s3://bucket/logs/", "encryptionKeyArn": "key-arn"}}})
            + policies(sentence, [allows(*LOG_ACTIONS)], *actions))


def disks():
    return ("<p>To encrypt disks with your own KMS key, include the parameter when creating an application.</p>"
            + encrypts("disks", "diskEncryptionConfiguration")
            + pre("--configuration-overrides '" + json.dumps({"diskEncryptionConfiguration": {
                "encryptionKeyArn": "key-arn", "encryptionContext": {"key": "value"}}}) + "'")
            + policies(DISKS, [allows("kms:DescribeKey"), allows(*LOG_ACTIONS, Condition=CONDITION)],
                       "kms:DescribeKey", *LOG_ACTIONS))


def test_copies_each_configuration_and_what_the_submitting_user_needs():
    first, second = f.build(logs(), disks())["pages"]
    assert (first["page"], second["page"]) == f.PAGES
    assert first["configurations"] == [{
        "sentence": "To encrypt logs in your Amazon S3 bucket with your own KMS key, use the s3MonitoringConfiguration "
                    "configuration when you submit a job run.",
        "configuration": "s3MonitoringConfiguration", "key": "encryptionKeyArn"}]
    assert first["submitter"] == {"sentence": LOGS, "actions": LOG_ACTIONS, "conditions": []}
    assert [(each["configuration"], each["key"], each["context"]) for each in second["configurations"]] == [
        ("diskEncryptionConfiguration", "encryptionKeyArn", "encryptionContext")]
    assert second["submitter"] == {"sentence": DISKS, "actions": ["kms:DescribeKey", *LOG_ACTIONS], "conditions": [
        {"actions": LOG_ACTIONS, "keys": CONDITION["StringEquals"]}]}


@pytest.mark.parametrize("page, refusal", [
    (logs(sentence="A key is optional."), "in 0 paragraphs"),
    (logs() + f"<p>{LOGS}</p>", "in 2 paragraphs"),
    (logs(actions=["kms:Decrypt"]), "not the same in a key policy and an IAM policy"),
    (logs(example={"monitoringConfiguration": {"s3MonitoringConfiguration": {"logUri": "s3://bucket/logs/"}}}),
     "not of that configuration and one key"),
    (logs(example={"monitoringConfiguration": {"other": {"encryptionKeyArn": "key-arn"}}}),
     "not of that configuration"),
    (logs(example="Example"), "gives no example after"),
    (policies(LOGS, [allows(*LOG_ACTIONS)], *LOG_ACTIONS), "names no configuration"),
    (logs().replace('"Effect": "Allow"', '"Effect": "Deny"'), "does not allow"),
])
def test_a_changed_page_is_refused(page, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.build(page, disks())


def test_drift_is_detected_and_the_date_changes_nothing():
    original = f.build(logs(), disks())
    original["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(original, (logs(), disks()))
    assert f.stale(original, (logs(sentence=LOGS.replace("in a policy", "in the key's policy")), disks()))
