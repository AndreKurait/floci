#!/usr/bin/env python3
"""Vendor what AWS says a caller needs of AWS KMS to make and attach an encrypted Amazon EBS volume into
tools/aws/sources/ebs-kms-permissions.json, a source of the IAM tables.

The Service Reference lists CreateVolume, RunInstances and AttachVolume as authorized by Amazon EC2 actions alone, and
botocore says nothing of KMS. The EBS user guide does:

- "You must grant users permission to call the following actions in order to use EBS encryption", with the list of them,
  and the ARN of the grantee of "the key grant ... issued to the assumed-role session specific to that instance":

      https://docs.aws.amazon.com/ebs/latest/userguide/ebs-encryption-requirements.html

- the requests Amazon EC2 sends for a volume made from an encrypted snapshot and from an unencrypted one, those of its
  attachment told apart ("When you attach the encrypted volume to an instance, Amazon EC2 sends a CreateGrant request"):

      https://docs.aws.amazon.com/ebs/latest/userguide/how-ebs-encryption-works.html

- the key a volume and a copy from an encrypted snapshot get when none is named, and what copying one needs and how it
  fails:

      https://docs.aws.amazon.com/ebs/latest/userguide/ebs-creating-volume.html
      https://docs.aws.amazon.com/ebs/latest/userguide/ebs-copy-snapshot.html

The AWS KMS developer guide says every volume has a data key made for it, what the encryption context holds and that an
unusable key fails the volume or its attachment, and records who makes each request in CloudTrail: a launch's
GenerateDataKeyWithoutPlaintext and CreateGrant as the caller, its Decrypt as the instance's own role.

      https://docs.aws.amazon.com/kms/latest/developerguide/services-ebs.html
      https://docs.aws.amazon.com/kms/latest/developerguide/ct-ec2one.html
      https://docs.aws.amazon.com/kms/latest/developerguide/ct-ec2two.html

The Amazon EC2 pages say when the key is checked, the error code of a key that cannot be accessed, how a launch refused
it ends, and which role a launch made for someone else needs the key as: a Spot Instance's and an Auto Scaling group's
service-linked role and an EKS Auto Mode cluster's own, but none for an instant fleet, whose launches are its caller's:

      https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_CreateVolume.html
      https://docs.aws.amazon.com/ec2/latest/devguide/errors-overview.html
      https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/troubleshooting-launch.html
      https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/service-linked-roles-spot-instance-requests.html
      https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/ec2-fleet-prerequisites.html
      https://docs.aws.amazon.com/autoscaling/ec2/userguide/key-policy-requirements-EBS-encryption.html
      https://docs.aws.amazon.com/autoscaling/ec2/userguide/ts-as-instancelaunchfailure.html
      https://docs.aws.amazon.com/eks/latest/userguide/auto-kms.html

Each sentence is copied as it stands. A page that no longer says it in these words fails rather than dropping a check,
and nothing in the output is written by hand: the generator (`regen_iam_authorized_actions.volume_keys`) reads it
against the Service Reference and botocore.

Run from anywhere in the repo:
    python3 tools/aws/fetch_ebs_kms_permissions.py           # rewrite the vendored file
    python3 tools/aws/fetch_ebs_kms_permissions.py --verify  # online: the file still says it
"""
from __future__ import annotations

import html
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_secretsmanager_required_permissions import body, fetch_url, text

EBS = "https://docs.aws.amazon.com/ebs/latest/userguide/"
KMS = "https://docs.aws.amazon.com/kms/latest/developerguide/"
EC2 = "https://docs.aws.amazon.com/AWSEC2/latest/"
REQUIREMENTS = EBS + "ebs-encryption-requirements.html"
HOW = EBS + "how-ebs-encryption-works.html"
CREATING = EBS + "ebs-creating-volume.html"
COPYING = EBS + "ebs-copy-snapshot.html"
KMS_EBS = KMS + "services-ebs.html"
EXAMPLE_ONE = KMS + "ct-ec2one.html"
EXAMPLE_TWO = KMS + "ct-ec2two.html"
CREATE_VOLUME = EC2 + "APIReference/API_CreateVolume.html"
ERRORS = "https://docs.aws.amazon.com/ec2/latest/devguide/errors-overview.html"
LAUNCH = EC2 + "UserGuide/troubleshooting-launch.html"
SPOT = EC2 + "UserGuide/service-linked-roles-spot-instance-requests.html"
FLEET = EC2 + "UserGuide/ec2-fleet-prerequisites.html"
AUTO_SCALING = "https://docs.aws.amazon.com/autoscaling/ec2/userguide/key-policy-requirements-EBS-encryption.html"
AUTO_SCALING_LAUNCH = "https://docs.aws.amazon.com/autoscaling/ec2/userguide/ts-as-instancelaunchfailure.html"
EKS_AUTO_MODE = "https://docs.aws.amazon.com/eks/latest/userguide/auto-kms.html"
SOURCES = (REQUIREMENTS, HOW, CREATING, COPYING, KMS_EBS, EXAMPLE_ONE, EXAMPLE_TWO, CREATE_VOLUME, ERRORS, LAUNCH, SPOT,
           FLEET, AUTO_SCALING, AUTO_SCALING_LAUNCH, EKS_AUTO_MODE)
REPO_ROOT = Path(__file__).resolve().parents[2]
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
OUTPUT = REPO_ROOT / "tools/aws/sources/ebs-kms-permissions.json"
FIELDS = ("required", "encryptedSnapshot", "unencryptedSnapshot", "volume", "launch", "grantee", "context", "unnamedKey",
          "copy", "failure", "roles")

REQUIRED_RE = re.compile(r"(?P<lead>You must grant users permission to call the following actions in order to use EBS "
                         r"encryption:) ?</p> ?<div class=\"itemizedlist\">(?P<list>.*?)</ul>")
COPY_RE = re.compile(r"(?P<lead>To copy an encrypted snapshot, your user must have the following permissions to use "
                     r"Amazon EBS encryption\.) ?</p> ?<ul[^>]*><li[^>]*> ?<div class=\"itemizedlist\">(?P<list>.*?)</ul>")
PERMISSION_RE = re.compile(r"kms:[A-Za-z]+")
GRANTEE_RE = re.compile(r"When a key grant is issued to an instance, the key grant is issued to the assumed-role session "
                        r"specific to that instance\. The grantee principal ARN uses the following format: "
                        r"arn: ?aws-partition ?:sts:: ?account_id ?:assumed-role/aws:ec2-infrastructure/ ?instance_id\b")
REQUEST_RE = re.compile(r"^(?P<attached>When you attach the encrypted volume to an instance, )?Amazon EC2 sends a "
                        r"(?P<operation>[A-Za-z]+) request to AWS KMS\b.*\.$")
EACH_VOLUME_RE = re.compile(r"For each volume, Amazon EBS asks AWS KMS to generate a unique data key encrypted under the "
                            r"KMS key that you specify\.")
CONTEXT_RE = re.compile(r"In its (?P<first>[A-Za-z]+) and (?P<second>[A-Za-z]+) requests to AWS KMS, Amazon EBS uses an "
                        r"encryption context with a name-value pair that identifies the volume or snapshot in the "
                        r"request\. The name in the encryption context does not vary\.")
VOLUME_CONTEXT_RE = re.compile(r"For all volumes and for encrypted snapshots created with the Amazon EBS CreateSnapshot "
                               r"operation, Amazon EBS uses the volume ID as encryption context value\.")
COPY_CONTEXT_RE = re.compile(r"For encrypted snapshots created with the Amazon EC2 CopySnapshot operation, Amazon EBS uses "
                             r"the snapshot ID as encryption context value\.")
CONTEXT_KEY_RE = re.compile(r'"encryptionContext": ?\{ ?"(?P<key>[a-z:]+)": ?"(?P<kind>vol|snap)-[0-9a-f]+" ?\}')
UNUSABLE_RE = re.compile(r"When the KMS key is not usable\u2014for example, when its key state is not Enabled ?\u2014the volume "
                         r"creation or volume attachment fails\.")
SYMMETRIC_RE = re.compile(r"Amazon EBS supports only symmetric KMS keys\.")
SAME_CALLER_RE = re.compile(r"Similarly, the principalId and accountId between the two records match\.")
ASYNCHRONOUS_RE = re.compile(r"AWS authenticates the KMS key asynchronously\. Therefore, if you specify an ID, alias, or "
                             r"ARN that is not valid, the action can appear to complete, but eventually fails\.")
UNNAMED_RE = re.compile(r"You can specify the KMS key to use\. If you do not specify a KMS key, the volume is encrypted "
                        r"using the same KMS key as the source snapshot\.")
UNNAMED_DEFAULT_RE = re.compile(r"You can specify the KMS key to use\. If you do not specify a KMS key, the volume is "
                                r"encrypted using the same key as the source snapshot \(console\), or the key specified for "
                                r"encryption by default \(CLI/API\)\.")
UNNAMED_COPY_RE = re.compile(r"Disabled Encrypted Automatically encrypted (?P<said>You can specify the KMS key to use\. If "
                             r"you do not specify a KMS key, the AWS managed key \(aws/ebs ?\) is used\.)")
INACCESSIBLE_RE = re.compile(r"(?P<code>CustomerKey[A-Za-z]+) (?P<message>The KMS key cannot be accessed\.)")
COPY_REFUSED_RE = re.compile(r"However, if you attempt to copy an encrypted snapshot without having permissions to use the "
                             r"encryption key, the operation fails silently and the snapshot copy receives the "
                             r"\"(?P<message>[^\"]+)\" status message\.")
LAUNCH_KEYS_RE = re.compile(r"A snapshot specified in the block device mapping for the AMI is encrypted and you do not have "
                            r"permissions to access the KMS key for decryption or you do not have access to the KMS key to "
                            r"encrypt the restored volumes\.")
LAUNCH_REFUSED_RE = re.compile(r"(?P<code>Client\.[A-Za-z]+): (?P<message>Client error on launch) \u2014 Ensure that you have the "
                               r"permissions required to access the AWS KMS keys used to decrypt and encrypt volumes\.")
SPOT_RE = re.compile(r"If you specify an encrypted AMI or an encrypted Amazon EBS snapshot for your Spot Instances and you "
                     r"use a customer managed key for encryption, you must grant the (?P<role>AWSServiceRoleFor[A-Za-z0-9]+) "
                     r"role permission to use the customer managed key so that Amazon EC2 can launch Spot Instances on your "
                     r"behalf\.")
INSTANT_FLEET_RE = re.compile(r"An instant EC2 Fleet does not require this role\.")
AUTO_SCALING_RE = re.compile(r"Your KMS keys must have a key policy that allows Amazon EC2 Auto Scaling to launch instances "
                             r"with Amazon EBS volumes encrypted with a customer managed key\.")
AUTO_SCALING_ROLE_RE = re.compile(r"role/aws-service-role/autoscaling\.amazonaws\.com/ ?(?P<role>AWSServiceRoleFor[A-Za-z]+)\b")
AUTO_SCALING_REFUSED_RE = re.compile(r"(?P<code>Client\.[A-Za-z]+): Client error on launch\. Problem: (?P<said>Amazon EC2 "
                                     r"Auto Scaling tries to launch an instance that has an encrypted EBS volume, but the "
                                     r"service-linked role does not have access to the AWS KMS customer managed key used to "
                                     r"encrypt it\.)")
EKS_AUTO_MODE_RE = re.compile(r"The ClusterServiceRole must have the necessary IAM permissions to use the KMS key for "
                              r"encryption operations\b")


def _one(pattern: re.Pattern | str, said: str, page: str, what: str) -> re.Match:
    matched = re.search(pattern, said)
    if matched is None:
        raise ValueError(f"{page} no longer says {what}: its wording changed")
    return matched


def listed(pattern: re.Pattern, page: str, url: str, what: str) -> dict:
    """The sentence `pattern` finds and the AWS KMS permissions of the list after it, in the page's order."""
    matched = _one(pattern, re.sub(r"\s+", " ", page), url, what)
    actions = [text(item) for item in re.findall(r"<li[^>]*>(.*?)</li>", matched.group("list"), re.S)]
    if not actions or any(not PERMISSION_RE.fullmatch(action) for action in actions):
        raise ValueError(f"{url} lists {actions} for {what}, not AWS KMS permissions: its layout changed")
    return {"sentence": text(matched.group("lead")), "actions": actions}


def requests(page: str, heading: str) -> dict:
    """The requests Amazon EC2 sends AWS KMS in the numbered steps under `heading`, in their order: those of making the
    volume and those of attaching it, with the sentences."""
    steps = re.search(rf'<h2 id="{heading}">.*?<ol[^>]*>(?P<steps>.*?)</ol>', page, re.S)
    if steps is None:
        raise ValueError(f"{HOW} has no steps under {heading}: its layout changed")
    found: dict[str, list] = {"sentences": [], "create": [], "attach": []}
    for step in re.findall(r"<li[^>]*>(.*?)</li>", steps.group("steps"), re.S):
        said = text(step)
        request = REQUEST_RE.match(said)
        if request is None:
            if "request" in said:
                raise ValueError(f"{HOW} gives the step {said!r}, whose request is not told: its wording changed")
            continue
        found["sentences"].append(said)
        found["attach" if request.group("attached") else "create"].append(f"kms:{request.group('operation')}")
    if not found["create"] or not found["attach"]:
        raise ValueError(f"{HOW} gives no request of making or attaching a volume under {heading}")
    return found


def records(page: str, url: str) -> list[dict]:
    """The CloudTrail records of the page's one example."""
    examples = re.findall(r"<pre[^>]*>(.*?)</pre>", page, re.S)
    if len(examples) != 1:
        raise ValueError(f"{url} gives {len(examples)} examples, not one: its layout changed")
    return json.loads(html.unescape(re.sub(r"<[^>]+>", "", examples[0])))["Records"]


def launch(page: str) -> dict:
    """The AWS KMS requests of the page's launch: those made as the caller of RunInstances and those made as the
    instance's own role, with the grant's constraint and the encryption context's name."""
    events = records(page, EXAMPLE_TWO)
    caller = [event["userIdentity"]["arn"] for event in events if event["eventName"] == "RunInstances"]
    sent = [event for event in events if event["eventSource"] == "kms.amazonaws.com"]
    if len(caller) != 1 or not sent:
        raise ValueError(f"{EXAMPLE_TWO} records no launch and its AWS KMS requests: its example changed")
    found: dict[str, list | dict] = {"asCaller": [], "asInstance": []}
    for event in sent:
        arn = event["userIdentity"]["arn"]
        if arn != caller[0] and ":assumed-role/aws:ec2-infrastructure/i-" not in arn:
            raise ValueError(f"{EXAMPLE_TWO} records a request made as {arn}, neither the caller nor the instance")
        found["asCaller" if arn == caller[0] else "asInstance"].append(f"kms:{event['eventName']}")
        if event["eventName"] == "CreateGrant":
            constraints = event["requestParameters"]["constraints"]
            if len(constraints) != 1:
                raise ValueError(f"{EXAMPLE_TWO} constrains the grant by {sorted(constraints)}, not by one thing")
            constraint, pairs = next(iter(constraints.items()))
            found["grant"] = {"action": "kms:CreateGrant", "constraint": constraint, "constraintKeys": sorted(pairs)}
    if "grant" not in found:
        raise ValueError(f"{EXAMPLE_TWO} records no grant: its example changed")
    return found


def context(said: str) -> dict:
    """The encryption context's name and what it holds: the volume's ID, or, for a copied snapshot, the snapshot's."""
    named = {match.group("kind"): match.group("key") for match in CONTEXT_KEY_RE.finditer(said)}
    if set(named) != {"vol", "snap"} or len(set(named.values())) != 1:
        raise ValueError(f"{KMS_EBS} names the encryption context {named}, not one name for a volume and a snapshot")
    uses = _one(CONTEXT_RE, said, KMS_EBS, "which requests carry an encryption context")
    return {"key": named["vol"], "actions": [f"kms:{uses.group('first')}", f"kms:{uses.group('second')}"],
            "sentences": [uses.group(0), _one(VOLUME_CONTEXT_RE, said, KMS_EBS, "that it holds the volume ID").group(0),
                          _one(COPY_CONTEXT_RE, said, KMS_EBS, "that a copy's holds the snapshot ID").group(0)]}


def build(fetch) -> dict:
    """The vendored file from each of `SOURCES`."""
    pages = {url: body(fetch(url)) for url in SOURCES}
    said = {url: text(page) for url, page in pages.items()}
    first = [event for event in records(pages[EXAMPLE_ONE], EXAMPLE_ONE) if event["eventSource"] == "kms.amazonaws.com"]
    if len(first) != 1:
        raise ValueError(f"{EXAMPLE_ONE} records {len(first)} AWS KMS requests of an empty volume, not one")
    copy = listed(COPY_RE, pages[COPYING], COPYING, "what copying an encrypted snapshot needs")
    refused = _one(COPY_REFUSED_RE, said[COPYING], COPYING, "how a copy refused its key fails")
    launched = _one(LAUNCH_REFUSED_RE, said[LAUNCH], LAUNCH, "how a launch refused its key ends")
    inaccessible = _one(INACCESSIBLE_RE, said[ERRORS], ERRORS, "the error of a key that cannot be accessed")
    spot = _one(SPOT_RE, said[SPOT], SPOT, "that the Spot service-linked role needs the key")
    scaling = _one(AUTO_SCALING_RE, said[AUTO_SCALING], AUTO_SCALING, "that Auto Scaling needs the key")
    unscaled = _one(AUTO_SCALING_REFUSED_RE, said[AUTO_SCALING_LAUNCH], AUTO_SCALING_LAUNCH,
                    "how a group's launch refused its key fails")
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "What the EBS, AWS KMS, Amazon EC2, Amazon EC2 Auto Scaling and Amazon EKS guides say an encrypted "
                    "volume needs of AWS KMS, whose requests they are and how each fails, each sentence as it stands.",
        },
        "required": listed(REQUIRED_RE, pages[REQUIREMENTS], REQUIREMENTS, "what EBS encryption needs of its users"),
        "encryptedSnapshot": requests(pages[HOW], "how-ebs-encryption-works-encrypted-snapshot"),
        "unencryptedSnapshot": requests(pages[HOW], "how-ebs-encryption-works-unencrypted-snapshot"),
        "volume": {"sentences": [
            _one(EACH_VOLUME_RE, said[KMS_EBS], KMS_EBS, "that each volume has a data key").group(0),
            _one(SAME_CALLER_RE, said[EXAMPLE_ONE], EXAMPLE_ONE, "that the caller makes the request").group(0)],
            "action": f"kms:{first[0]['eventName']}"},
        "launch": launch(pages[EXAMPLE_TWO]),
        "grantee": {"sentence": _one(GRANTEE_RE, said[REQUIREMENTS], REQUIREMENTS, "who an instance's grant is given "
                                                                                   "to").group(0),
                    "arn": "arn:<Partition>:sts::<Account>:assumed-role/aws:ec2-infrastructure/<InstanceId>"},
        "context": context(said[KMS_EBS]),
        "unnamedKey": [_one(UNNAMED_RE, said[CREATING], CREATING, "the key of an encrypted snapshot's volume").group(0),
                       _one(UNNAMED_DEFAULT_RE, said[CREATING], CREATING, "that key with encryption by default").group(0),
                       _one(UNNAMED_COPY_RE, said[COPYING], COPYING, "the key of an encrypted snapshot's copy").group(
                           "said")],
        "copy": {**copy, "refused": refused.group(0), "statusMessage": refused.group("message")},
        "failure": {
            "asynchronous": _one(ASYNCHRONOUS_RE, said[CREATE_VOLUME], CREATE_VOLUME, "when a key is checked").group(0),
            "unusable": [_one(UNUSABLE_RE, said[KMS_EBS], KMS_EBS, "what an unusable key fails").group(0),
                         _one(SYMMETRIC_RE, said[KMS_EBS], KMS_EBS, "which keys EBS supports").group(0)],
            "inaccessible": {"code": inaccessible.group("code"), "message": inaccessible.group("message")},
            "launchNeeds": _one(LAUNCH_KEYS_RE, said[LAUNCH], LAUNCH, "which keys a launch needs").group(0),
            "launch": launched.group(0), "stateReason": launched.group("code"), "message": launched.group("message"),
            "autoScaling": {"sentence": unscaled.group("said"), "code": unscaled.group("code")}},
        "roles": {"spot": {"sentence": spot.group(0), "role": spot.group("role")},
                  "instantFleet": _one(INSTANT_FLEET_RE, said[FLEET], FLEET, "that an instant fleet needs no role").group(0),
                  "eksAutoMode": _one(EKS_AUTO_MODE_RE, said[EKS_AUTO_MODE], EKS_AUTO_MODE, "that an EKS Auto Mode "
                                                                                            "cluster's role needs the key"
                                      ).group(0),
                  "autoscaling": {"sentence": scaling.group(0), "role": _one(
                      AUTO_SCALING_ROLE_RE, said[AUTO_SCALING], AUTO_SCALING, "Auto Scaling's role").group("role")}},
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """Each page, by URL."""
    return {url: fetch(url) for url in SOURCES}


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the pages now say something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the EBS, AWS KMS and Amazon EC2 guides", "iam-authorized-actions-sync",
                                lambda built: f"{len(built['required']['actions'])} permissions EBS encryption needs")


if __name__ == "__main__":
    sys.exit(main())
