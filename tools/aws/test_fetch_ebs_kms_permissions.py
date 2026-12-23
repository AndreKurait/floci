"""Tests for fetch_ebs_kms_permissions.py: what AWS's pages say an encrypted EBS volume needs of its caller."""
import json

import pytest

import fetch_ebs_kms_permissions as f

USER = {"arn": "arn:aws:iam::111122223333:user/Alice"}
INSTANCE = {"arn": "arn:aws:sts::111122223333:assumed-role/aws:ec2-infrastructure/i-0123456789abcdef0"}


def event(name: str, identity: dict, source: str = "kms", **parameters) -> dict:
    return {"eventName": name, "eventSource": f"{source}.amazonaws.com", "userIdentity": identity,
            "requestParameters": parameters}


CREATED = {"Records": [event("CreateVolume", USER, "ec2"), event("GenerateDataKeyWithoutPlaintext", USER)]}
GRANT = event("CreateGrant", USER, constraints={"encryptionContextSubset": {"aws:ebs:id": "vol-0123456789abcdef0"}})
LAUNCHED = {"Records": [event("RunInstances", USER, "ec2"), GRANT, event("GenerateDataKeyWithoutPlaintext", USER),
                        event("Decrypt", INSTANCE)]}


def items(*actions: str) -> str:
    return "".join(f"<li>\n<p><code>{action}</code></p></li>" for action in actions)


PAGES = {
    f.REQUIREMENTS: f"""<p>You must grant users permission to call the following actions in order to use EBS
encryption:</p>
<div class="itemizedlist"><ul>{items("kms:CreateGrant", "kms:Decrypt")}</ul></div>
<p>When a key grant is issued to an instance, the key grant is issued to the assumed-role session specific to that
instance. The grantee principal ARN uses the following format:</p>
<pre>arn:<code>aws-partition</code>:sts::<code>account_id</code>:assumed-role/aws:ec2-infrastructure/<code>instance_id</code>
</pre>""",
    f.HOW: """<h2 id="how-ebs-encryption-works-encrypted-snapshot">Encrypted</h2><ol>
<li><p>Amazon EC2 sends a <code>GenerateDataKeyWithoutPlaintext</code> request to AWS KMS, specifying the KMS key that you
chose for volume encryption.</p></li>
<li><p>Amazon EBS stores the encrypted data key with the volume.</p></li>
<li><p>When you attach the encrypted volume to an instance, Amazon EC2 sends a <code>CreateGrant</code> request to AWS KMS
so that it can decrypt the data key.</p></li></ol>
<h2 id="how-ebs-encryption-works-unencrypted-snapshot">Unencrypted</h2><ol>
<li><p>Amazon EC2 sends a <code>CreateGrant</code> request to AWS KMS, so that it can encrypt the volume.</p></li>
<li><p>Amazon EC2 sends a <code>Decrypt</code> request to AWS KMS to decrypt the encrypted data key.</p></li>
<li><p>When you attach the encrypted volume to an instance, Amazon EC2 sends a <code>Decrypt</code> request to AWS KMS,
specifying the encrypted data key.</p></li></ol>""",
    f.CREATING: """<p>You can specify the KMS key to use. If you do not specify a KMS key, the volume is encrypted using the
same KMS key as the source snapshot.</p>
<p>You can specify the KMS key to use. If you do not specify a KMS key, the volume is encrypted using the same key as the
source snapshot (console), or the key specified for encryption by default (CLI/API).</p>""",
    f.COPYING: f"""<p>To copy an encrypted snapshot, your user must have the following permissions to use Amazon EBS
encryption.</p>
<ul><li><div class="itemizedlist"><ul>{items("kms:DescribeKey", "kms:Decrypt")}</ul></div></li></ul>
<table><tr><td>Disabled</td><td>Encrypted</td><td>Automatically encrypted</td><td>You can specify the KMS key to use. If
you do not specify a KMS key, the AWS managed key (<code>aws/ebs</code>) is used.</td></tr></table>
<p>However, if you attempt to copy an encrypted snapshot without having permissions to use the encryption key, the
operation fails silently and the snapshot copy receives the "Given key ID is not accessible" status message.</p>""",
    f.KMS_EBS: """<p>For each volume, Amazon EBS asks AWS KMS to generate a unique data key encrypted under the KMS key that
you specify. Amazon EBS supports only symmetric KMS keys.</p>
<p>In its GenerateDataKeyWithoutPlaintext and Decrypt requests to AWS KMS, Amazon EBS uses an encryption context with a
name-value pair that identifies the volume or snapshot in the request. The name in the encryption context does not
vary.</p>
<p>For all volumes and for encrypted snapshots created with the Amazon EBS CreateSnapshot operation, Amazon EBS uses the
volume ID as encryption context value.</p>
<pre>"encryptionContext": {
  "aws:ebs:id": "vol-0cfb133e847d28be9"
}</pre>
<p>For encrypted snapshots created with the Amazon EC2 CopySnapshot operation, Amazon EBS uses the snapshot ID as
encryption context value.</p>
<pre>"encryptionContext": {
  "aws:ebs:id": "snap-069a655b568de654f"
}</pre>
<p>When the KMS key is not usable&mdash;for example, when its key state is not <code>Enabled</code>&mdash;the volume
creation or volume attachment fails.</p>""",
    f.EXAMPLE_ONE: f"""<p>Similarly, the principalId and accountId between the two records match.</p>
<pre>{json.dumps(CREATED)}</pre>""",
    f.EXAMPLE_TWO: f"<pre>{json.dumps(LAUNCHED)}</pre>",
    f.CREATE_VOLUME: """<p>AWS authenticates the KMS key asynchronously. Therefore, if you specify an ID, alias, or ARN that
is not valid, the action can appear to complete, but eventually fails.</p>""",
    f.ERRORS: """<table><tr><td><code>CustomerKeyHasBeenRevoked</code></td><td>The KMS key cannot be accessed. For more
information, see <a href="ebs-encryption.html">Amazon EBS encryption</a>.</td></tr></table>""",
    f.LAUNCH: """<p>A snapshot specified in the block device mapping for the AMI is encrypted and you do not have
permissions to access the KMS key for decryption or you do not have access to the KMS key to encrypt the restored
volumes.</p><p><code>Client.InternalError: Client error on launch</code> &mdash; Ensure that you have the permissions
required to access the AWS KMS keys used to decrypt and encrypt volumes.</p>""",
    f.SPOT: """<p>If you specify an encrypted AMI or an encrypted Amazon EBS snapshot for your Spot Instances and you use a
customer managed key for encryption, you must grant the <b>AWSServiceRoleForEC2Spot</b> role permission to use the customer
managed key so that Amazon EC2 can launch Spot Instances on your behalf.</p>""",
    f.FLEET: "<p>An <code>instant</code> EC2 Fleet does not require this role.</p>",
    f.AUTO_SCALING: """<p>Your KMS keys must have a key policy that allows Amazon EC2 Auto Scaling to launch instances with
Amazon EBS volumes encrypted with a customer managed key.</p>
<pre>arn:aws:iam::123456789012:role/aws-service-role/autoscaling.amazonaws.com/AWSServiceRoleForAutoScaling</pre>""",
    f.AUTO_SCALING_LAUNCH: """<h2>Client.InternalError: Client error on launch.</h2><p><b>Problem</b>: Amazon EC2 Auto
Scaling tries to launch an instance that has an encrypted EBS volume, but the service-linked role does not have access to
the AWS KMS customer managed key used to encrypt it.</p>""",
    f.EKS_AUTO_MODE: """<p>The <code>ClusterServiceRole</code> must have the necessary IAM permissions to use the KMS key for
encryption operations</p>""",
}


def pages(url: str | None = None, said: str = "", instead: str = "") -> dict[str, str]:
    """Each page as AWS wraps it, `said` in the one at `url` replaced."""
    if url is not None:
        assert PAGES[url].count(said) >= 1
    return {each: f'<div id="main-col-body">{page.replace(said, instead) if each == url else page}</div>'
            for each, page in PAGES.items()}


def test_what_a_volumes_making_and_attachment_need_is_read() -> None:
    built = f.build(pages().__getitem__)
    assert built["required"]["actions"] == ["kms:CreateGrant", "kms:Decrypt"]
    assert {key: built["encryptedSnapshot"][key] for key in ("create", "attach")} == {
        "create": ["kms:GenerateDataKeyWithoutPlaintext"], "attach": ["kms:CreateGrant"]}
    assert {key: built["unencryptedSnapshot"][key] for key in ("create", "attach")} == {
        "create": ["kms:CreateGrant", "kms:Decrypt"], "attach": ["kms:Decrypt"]}
    assert built["volume"]["action"] == "kms:GenerateDataKeyWithoutPlaintext"
    assert built["launch"] == {
        "asCaller": ["kms:CreateGrant", "kms:GenerateDataKeyWithoutPlaintext"], "asInstance": ["kms:Decrypt"],
        "grant": {"action": "kms:CreateGrant", "constraint": "encryptionContextSubset", "constraintKeys": ["aws:ebs:id"]}}
    assert built["context"]["key"] == "aws:ebs:id"
    assert built["context"]["actions"] == ["kms:GenerateDataKeyWithoutPlaintext", "kms:Decrypt"]
    assert built["copy"]["actions"] == ["kms:DescribeKey", "kms:Decrypt"]
    assert built["copy"]["statusMessage"] == "Given key ID is not accessible"
    assert (built["failure"]["stateReason"], built["failure"]["message"]) == ("Client.InternalError",
                                                                              "Client error on launch")
    assert built["failure"]["autoScaling"]["code"] == built["failure"]["stateReason"]
    assert built["failure"]["inaccessible"] == {"code": "CustomerKeyHasBeenRevoked",
                                                "message": "The KMS key cannot be accessed."}
    assert built["roles"]["spot"]["role"] == "AWSServiceRoleForEC2Spot"
    assert built["roles"]["autoscaling"]["role"] == "AWSServiceRoleForAutoScaling"


@pytest.mark.parametrize("url, said, instead, message", [
    (f.REQUIREMENTS, "You must grant", "You may grant", "what EBS encryption needs of its users"),
    (f.REQUIREMENTS, "kms:Decrypt", "a decryption", "not AWS KMS permissions"),
    (f.REQUIREMENTS, "assumed-role session specific to that", "role of that", "who an instance's grant is given to"),
    (f.HOW, "how-ebs-encryption-works-encrypted-snapshot", "other", "no steps under"),
    (f.HOW, "Amazon EC2 sends a <code>Generate", "It makes a <code>Generate", "whose request is not told"),
    (f.HOW, "When you attach the encrypted volume to an instance, ", "", "no request of making or attaching"),
    (f.CREATING, "same KMS key as the source snapshot", "default key", "the key of an encrypted snapshot's volume"),
    (f.CREATING, "(CLI/API)", "(API)", "that key with encryption by default"),
    (f.COPYING, "your user must have", "your user may have", "what copying an encrypted snapshot needs"),
    (f.COPYING, "AWS managed key", "default key", "the key of an encrypted snapshot's copy"),
    (f.COPYING, "fails silently", "is refused", "how a copy refused its key fails"),
    (f.KMS_EBS, "a unique data key", "a data key", "that each volume has a data key"),
    (f.KMS_EBS, "does not\nvary", "varies", "which requests carry an encryption context"),
    (f.KMS_EBS, "uses the\nvolume ID", "uses the\nvolume ARN", "that it holds the volume ID"),
    (f.KMS_EBS, "uses the snapshot ID", "uses the volume ID", "that a copy's holds the snapshot ID"),
    (f.KMS_EBS, '"aws:ebs:id": "snap-', '"aws:ebs:snapshot": "snap-', "not one name for a volume and a snapshot"),
    (f.KMS_EBS, "creation or volume attachment fails", "creation is retried", "what an unusable key fails"),
    (f.KMS_EBS, "only symmetric", "all", "which keys EBS supports"),
    (f.EXAMPLE_ONE, "between the two records match", "differ", "that the caller makes the request"),
    (f.EXAMPLE_ONE, "kms.amazonaws.com", "ebs.amazonaws.com", "records 0 AWS KMS requests"),
    (f.EXAMPLE_TWO, "RunInstances", "StartInstances", "records no launch"),
    (f.EXAMPLE_TWO, "aws:ec2-infrastructure", "Other", "neither the caller nor the instance"),
    (f.EXAMPLE_TWO, "CreateGrant", "RetireGrant", "records no grant"),
    (f.CREATE_VOLUME, "asynchronously", "at once", "when a key is checked"),
    (f.ERRORS, "cannot be accessed", "is disabled", "the error of a key that cannot be accessed"),
    (f.LAUNCH, "for decryption", "at all", "which keys a launch needs"),
    (f.LAUNCH, "Client error on launch", "Refused", "how a launch refused its key ends"),
    (f.SPOT, "you must grant", "you may grant", "that the Spot service-linked role needs the key"),
    (f.FLEET, "does not require", "requires", "that an instant fleet needs no role"),
    (f.AUTO_SCALING_LAUNCH, "does not have access", "has access", "how a group's launch refused its key fails"),
    (f.EKS_AUTO_MODE, "must have", "may have", "that an EKS Auto Mode cluster's role needs the key"),
    (f.AUTO_SCALING, "must have a key policy", "may have a key policy", "that Auto Scaling needs the key"),
    (f.AUTO_SCALING, "AWSServiceRoleForAutoScaling", "Other", "Auto Scaling's role"),
])
def test_a_page_saying_it_otherwise_is_refused(url: str, said: str, instead: str, message: str) -> None:
    with pytest.raises(ValueError, match=message):
        f.build(pages(url, said, instead).__getitem__)


def test_a_page_giving_other_permissions_is_stale() -> None:
    built = f.build(pages().__getitem__)
    assert not f.stale(built, pages())
    assert f.stale(built, pages(f.REQUIREMENTS, "kms:Decrypt", "kms:DecryptAll"))
