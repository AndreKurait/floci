#!/usr/bin/env python3
"""Vendor what the EC2 condition keys on a launch template, and those holding an owner's alias, take their values from,
and the action EC2 checks the resources a launch template gives under, into tools/aws/sources/ec2-condition-keys.json,
a source of the request-resources table.

botocore says a launch names a launch template whose parameters it takes where it gives none of its own (RunInstances'
`LaunchTemplate`: "Any additional parameters that you specify for the new instance overwrite the corresponding
parameters included in the launch template"), and the Service Reference gives the resources such a launch acts on the
keys `ec2:LaunchTemplate` and `ec2:IsLaunchTemplateResource`, without saying what either holds. The Service
Authorization Reference's table of the keys EC2 defines does:

    ec2:IsLaunchTemplateResource  Filters access by whether users are able to override resources that are specified
                                  in the launch template
    ec2:LaunchTemplate            Filters access by the ARN of a launch template

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_amazonec2.html

The same table gives a key holding the owner of a resource as one of a few aliases or an account:

    ec2:Owner                     Filters access by the owner of the resource (amazon, aws-marketplace, or an AWS
                                  account ID)

This script copies the row of each key the table gives in one of those three forms, as it stands:

- "the ARN of a <thing>" (or "an"), with the thing: the key holds the ARN of the one such thing a request uses, which
  regen_iam_request_resources.py gives every resource a request using that thing is checked on.
- "whether users are able to override resources that are specified in the <thing>", with the thing: the key is true
  on a resource the thing gives the request, and false on one the request gives in its place.
- "the <what> of the <thing> (<alias>, <alias>, or an AWS account ID)", with the aliases: the key holds the alias where
  the resource has one, and the account's ID where it has none, which regen_iam_request_resources.py reads from the
  member of the resource's botocore shape documented as holding those aliases (an image's `ImageOwnerAlias`, "The owner
  alias (amazon | aws-backup-vault | aws-marketplace)").

The same table gives a key a few values, in parentheses after what it holds, and other keys only what they hold:

    ec2:PlacementGroupStrategy    Filters access by the instance placement strategy used by the placement group
                                  (cluster, spread, or partition)
    ec2:VolumeSize                Filters access by the size of the volume, in GiB

This script copies those too, as they stand, beside `ec2:Region`, whose "the name of the AWS Region" is the Region
called and nothing a resource has (`regionCalled`), which fetch_ec2_equated_condition_keys.py reads of the user guide:

- "<what> (<value>, <value>, or <value>)", with the values, other than an alias row's: the key holds one of them,
  which regen_iam_request_resources.py reads, where no member of a resource's botocore shape is named as the key,
  from the one member whose enum holds every value (a placement group's `Strategy`).
- "the <what>", any other row ("the the" where the page doubles the article), with what the key holds past the
  article: regen_iam_request_resources.py reads it, where no member of a resource's botocore shape is named as the key
  and the row ends with the resource's type ("of the volume, in GiB"), from the one member whose documentation's head
  is the row's (a volume's `Size`, "The size of the volume, in GiBs").

A row in none of these forms is read here only where `MEMBERS` gives it: the keys whose value is a member of what they
are on by no name of theirs, each with the resource type, the botocore shape and the member that holds it, the key's row
and what botocore says of the member, both copied as they stand:

    ec2:MetadataHttpTokens  Filters access by whether tokens are required when calling the instance metadata service
                            (optional or required)
                            an instance's `MetadataOptions.HttpTokens`, "Indicates whether IMDSv2 is required."

`ec2:InstanceMarketType` is "the market or purchasing option of an instance (capacity-block, on-demand, or spot)", and
botocore's `InstanceLifecycle` of an instance has the first and the last of them alone: an On-Demand Instance has no
lifecycle, so the key is `on-demand` there (`unset`). `ec2:AssociatePublicIpAddress`, "whether the user wants to
associate a public IP address with the instance", is on the network interface a launch makes, whose request says so.
`ec2:CpuOptionsAmdSevSnp`, `ec2:InstanceAutoRecovery` and `ec2:InstanceBandwidthWeighting` name a field of an instance
after a structure or the type, which no page says a name is made by, so they are read here by their rows and botocore's
sentences too. `ec2:InstanceAutoRecovery`'s row is on what "the instance type supports", which an instance has nowhere
but in its automatic recovery: without that reading a `Deny` on the key would let every launch through. A row or a
sentence worded otherwise, or a value of a key that is neither the member's nor its `unset`, is refused.

One key is no member of what it is on, but what the request gives it (`REQUESTED`), each action's request in the member
of botocore's that the sentence is on:

    ec2:NewInstanceProfile  Filters access by the ARN of the instance profile being attached
                            AssociateIamInstanceProfile's and ReplaceIamInstanceProfileAssociation's
                            `IamInstanceProfile`, "The IAM instance profile."

The EC2 user guide's page on the move to IMDSv2 says that three of them hold what a request asks for, of an instance too
that a request changes:

    ec2:MetadataHttpTokens, ec2:MetadataHttpPutResponseHopLimit, ec2:MetadataHttpEndpoint
                            These condition keys control the use of the RunInstances and the
                            ModifyInstanceMetadataOptions APIs and corresponding CLIs. If a policy is created, and a
                            parameter in the API call does not match the state specified in the policy using the
                            condition key, the API or CLI call fails with an UnauthorizedOperation response.

This script copies the keys, the actions and those two sentences (`asked`).

The same page's table of actions says, of an action launching from launch templates, under which action EC2 checks
the resources those templates give:

    CreateFleet  Grants permission to launch an EC2 Fleet. Resource-level permissions for this action do not include
                 the resources specified in a launch template. To specify resource-level permissions for resources
                 specified in a launch template, you must include the resources in the RunInstances action statement

This script copies each action whose description says so in that wording, with the thing and the action it names:
regen_iam_request_resources.py checks the resources each launch of the action's request takes from such a thing as
that action. A description that starts the same way in other words is refused, its wording having changed.

The Amazon EC2 Auto Scaling User Guide's page on launch template permissions, which says the same of a group's launches
("To specify resource-level permissions for resources specified in a launch template, you must include the resources
in the RunInstances action statement"), lists what those resources are, in two of its example policies:

    It also gives users access to the resources specified in a launch template: AMIs, instance types, volumes, key
    pairs, network interfaces, and security groups.
    It also gives users access to the resources specified in a launch template: network interfaces, key pairs, and
    volumes.

    https://docs.aws.amazon.com/autoscaling/ec2/userguide/ec2-auto-scaling-launch-template-permissions.html

This script copies each such list, with the thing and the resources as the page names them:
regen_iam_request_resources.py checks a launch, as the action its resources are checked under, on each resource of a
type that action uses that a list names (the network interface a launch makes, the volumes it makes, the security group
it takes), beside those it takes from the thing. A list in other words is refused. Nothing in the output is written by
hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_ec2_conditions.py           # rewrite the vendored file from the page
    python3 tools/aws/fetch_ec2_conditions.py --verify  # online: the file still says what the page does
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from datetime import datetime, timezone
from functools import cache
from pathlib import Path

import http_fetch
from fetch_eks_conditions import fetch_url, key_rows, text
from regen_partitions import resolve_botocore_data
from regen_query_services import latest_model_dir, load_model

PAGE = "https://docs.aws.amazon.com/service-authorization/latest/reference/list_amazonec2.html"
LISTING_PAGE = "https://docs.aws.amazon.com/autoscaling/ec2/userguide/ec2-auto-scaling-launch-template-permissions.html"
OPTIONS_PAGE = ("https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/"
                "instance-metadata-transition-to-version-2.html")
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/ec2-condition-keys.json"

# The keys read from a member none of their names gives, each with its row and botocore's sentence on the member.
MEMBERS = (
    {"key": "ec2:AllocationId", "type": "elastic-ip", "shape": "Address", "member": "AllocationId",
     "row": "Filters access by the allocation ID of the Elastic IP address",
     "sentence": "The ID representing the allocation of the address."},
    {"key": "ec2:AssociatePublicIpAddress", "type": "network-interface",
     "shape": "InstanceNetworkInterfaceSpecification", "member": "AssociatePublicIpAddress",
     "row": "Filters access by whether the user wants to associate a public IP address with the instance",
     "sentence": "Indicates whether to assign a public IPv4 address to an instance you launch in a VPC."},
    {"key": "ec2:CpuOptionsAmdSevSnp", "type": "instance", "shape": "Instance", "member": "CpuOptions.AmdSevSnp",
     "row": "Filters access by the state of AMD SEV-SNP CPU Options. Currently, only US East (Ohio) and Europe "
            "(Ireland) are supported",
     "sentence": "Indicates whether the instance is enabled for AMD SEV-SNP."},
    {"key": "ec2:Domain", "type": "elastic-ip", "shape": "Address", "member": "Domain",
     "row": "Filters access by the domain of the Elastic IP address",
     "sentence": "The network (vpc)."},
    {"key": "ec2:InstanceAutoRecovery", "type": "instance", "shape": "Instance",
     "member": "MaintenanceOptions.AutoRecovery",
     "row": "Filters access by whether the instance type supports auto recovery",
     "sentence": "Provides information on the current automatic recovery behavior of your instance."},
    {"key": "ec2:InstanceBandwidthWeighting", "type": "instance", "shape": "Instance",
     "member": "NetworkPerformanceOptions.BandwidthWeighting",
     "row": "Filters access by the bandwidth weighting of an instance",
     "sentence": "When you configure network bandwidth weighting, you can boost your baseline bandwidth for either "
                 "networking or EBS by up to 25%."},
    {"key": "ec2:InstanceMarketType", "type": "instance", "shape": "Instance", "member": "InstanceLifecycle",
     "unset": "on-demand",
     "row": "Filters access by the market or purchasing option of an instance (capacity-block, on-demand, or spot)",
     "sentence": "Indicates whether this is a Spot Instance or a Scheduled Instance."},
    {"key": "ec2:InstanceProfile", "type": "instance", "shape": "Instance", "member": "IamInstanceProfile.Arn",
     "row": "Filters access by the ARN of an instance profile",
     "sentence": "The Amazon Resource Name (ARN) of the instance profile."},
    {"key": "ec2:KeyPairType", "type": "key-pair", "shape": "KeyPairInfo", "member": "KeyType",
     "row": "Filters access by the type of a key pair",
     "sentence": "The type of key pair."},
    {"key": "ec2:MetadataHttpEndpoint", "type": "instance", "shape": "Instance",
     "member": "MetadataOptions.HttpEndpoint",
     "row": "Filters access by whether the HTTP endpoint is enabled for the instance metadata service",
     "sentence": "Indicates whether the HTTP metadata endpoint on your instances is enabled or disabled."},
    {"key": "ec2:MetadataHttpPutResponseHopLimit", "type": "instance", "shape": "Instance",
     "member": "MetadataOptions.HttpPutResponseHopLimit",
     "row": "Filters access by the allowed number of hops when calling the instance metadata service",
     "sentence": "The maximum number of hops that the metadata token can travel."},
    {"key": "ec2:MetadataHttpTokens", "type": "instance", "shape": "Instance", "member": "MetadataOptions.HttpTokens",
     "row": "Filters access by whether tokens are required when calling the instance metadata service (optional or "
            "required)",
     "sentence": "Indicates whether IMDSv2 is required."},
    {"key": "ec2:PublicIpAddress", "type": "elastic-ip", "shape": "Address", "member": "PublicIp",
     "row": "Filters access by a public IP address",
     "sentence": "The Elastic IP address."},
)
# The keys holding what a request gives what they are on, by the request's member, with the actions whose requests have
# it, their row and botocore's sentence on the member of each.
REQUESTED = (
    {"key": "ec2:NewInstanceProfile", "type": "instance", "member": "IamInstanceProfile",
     "actions": ["AssociateIamInstanceProfile", "ReplaceIamInstanceProfileAssociation"],
     "row": "Filters access by the ARN of the instance profile being attached",
     "sentence": "The IAM instance profile."},
)
# A list of keys, and what the page says after it of a request whose parameter is not what a policy says by one.
ASKED_RE = re.compile(r"(?P<keys>(?:ec2:[A-Za-z]+ )+)(?P<row>These condition keys control the use of the "
                      r"(?P<actions>[A-Za-z]+(?:(?: and the |, the |, and the )[A-Za-z]+)*) APIs and corresponding CLIs\. "
                      r"If a policy is created, and a parameter in the API call does not match the state specified in the "
                      r"policy using the condition key, the API or CLI call fails with an UnauthorizedOperation response\.)")

WORDS = r"[a-z]+(?: [a-z]+)*"
# A row giving the key's value as the ARN of the one thing of a kind the request uses.
ARN_OF_RE = re.compile(rf"^Filters access by the ARN of an? (?P<thing>{WORDS})$")
# A row giving the key's value as whether the resource is one the thing specifies, not one the request overrides it
# with.
OVERRIDE_RE = re.compile(rf"^Filters access by whether users are able to override resources that are specified in "
                         rf"the (?P<thing>{WORDS})$")
# A row giving the key's value as one of a few aliases, or an account's ID where the resource has none; the thing's
# words may be capitalized ("the VPC endpoint service").
NAMED = r"[A-Za-z]+(?: [A-Za-z]+)*"
ALIASES_RE = re.compile(rf"^Filters access by the {NAMED} of the {NAMED} \((?P<aliases>[a-z-]+(?:, [a-z-]+)*), or an "
                        rf"AWS account ID\)$")
# A key holding the Region called: "Filters access by the name of the AWS Region".
REGION_RE = re.compile(r"^Filters access by the name of the AWS Region$")
# A row giving the key's value as one of a few values, in parentheses after what it holds: "the type of volume (gp2,
# gp3, io1, io2, st1, sc1, or standard)", "whether tokens are required ... (optional or required)".
VALUES_RE = re.compile(r"^Filters access by [^()]+ \((?P<values>[^()]+?),? or (?P<last>[^()]+)\)$")
# A row giving what the key holds, past the article the page may double: "the size of the volume, in GiB".
DESCRIBES_RE = re.compile(r"^Filters access by (?:the )+(?P<what>.+)$")
KEY_RE = re.compile(r"^ec2:[A-Za-z/${}]+$")
# An action of the page's table of actions, by the anchor its row starts with.
ACTION_RE = re.compile(r'<span id="list_ec2-action-(?P<action>[A-Za-z0-9]+)"></span>')
CELL_RE = re.compile(r"<td[^>]*>(.*?)</td>", re.S)
# A description saying the action's resource-level permissions leave out the resources a thing specifies, in any
# wording.
LEAVES_OUT_RE = re.compile(r"\bResource-level permissions for this action do not include\b")
# The wording that says so and names the action whose statement those resources are checked under.
CHECKED_AS_RE = re.compile(rf"\bResource-level permissions for this action do not include the resources specified in "
                           rf"an? (?P<thing>{WORDS})\. To specify resource-level permissions for resources specified in "
                           rf"an? (?P=thing), you must include the resources in the (?P<checkedAs>[A-Z][A-Za-z0-9]*) "
                           rf"action statement\.?$")
# A sentence listing the resources a thing specifies, in any wording, and the wording that lists them.
LISTS_RE = re.compile(r"\bthe resources specified in an? [a-z ]+:")
_ITEM = r"[A-Za-z]+(?: [a-z]+)*"
SPECIFIED_RE = re.compile(rf"the resources specified in an? (?P<thing>{WORDS}): (?P<resources>{_ITEM}"
                          rf"(?:, (?:and )?{_ITEM})*)\.")


def checked_as_rows(page: str) -> list[dict]:
    """Each action of the page's table of actions whose description says the resources a thing specifies are checked
    under another action's statement, with the thing, that action and the description; refused where a description
    says the first part in other words."""
    rows = []
    for row in re.findall(r"<tr>(.*?)</tr>", page, re.S):
        started = ACTION_RE.search(row)
        cells = CELL_RE.findall(row)
        if started is None or len(cells) < 2:
            continue
        description = text(cells[1])
        if not LEAVES_OUT_RE.search(description):
            continue
        checked = CHECKED_AS_RE.search(description)
        if checked is None:
            raise ValueError(f"{PAGE} says of {started.group('action')} '{description}', which gives the action its "
                             f"resources are checked under in no wording it used: its wording changed")
        rows.append({"action": started.group("action"), "thing": checked.group("thing"),
                     "checkedAs": checked.group("checkedAs"), "row": description})
    return rows


def specified_rows(page: str) -> list[dict]:
    """Each sentence of the page listing the resources a thing specifies, with the thing, the resources as it names them
    and the sentence; refused where it lists them in other words."""
    body = text(page)
    rows = []
    for listing in LISTS_RE.finditer(body):
        found = SPECIFIED_RE.match(body, listing.start())
        if found is None:
            raise ValueError(f"{LISTING_PAGE} lists the resources specified in a thing as "
                             f"'{body[listing.start():listing.start() + 160]}', in no wording it used: its wording "
                             f"changed")
        sentence = body[body.rfind(". ", 0, listing.start()) + 2:found.end()]
        rows.append({"thing": found.group("thing"), "resources": re.split(r", (?:and )?", found.group("resources")),
                     "row": sentence})
    return rows


def member_rows(rows: dict[str, str], model: dict, members=MEMBERS) -> list[dict]:
    """The readings of `members`, each checked against the row of its key and botocore's shape of what it is on."""
    shapes = model["shapes"]
    for reading in members:
        key = reading["key"]
        if rows.get(key) != reading["row"]:
            raise ValueError(f"{PAGE} says {key} '{rows.get(key)}', not '{reading['row']}': its wording changed")
        shape, documentation = shapes.get(reading["shape"], {}), ""
        for name in reading["member"].split("."):
            member = shape.get("members", {}).get(name)
            if member is None:
                raise ValueError(f"botocore gives {reading['shape']} no {reading['member']}, which {key} holds")
            shape, documentation = shapes[member["shape"]], member.get("documentation", "")
        if reading["sentence"] not in re.sub(r"\s+", " ", re.sub(r"<[^>]+>", "", documentation)):
            raise ValueError(f"botocore no longer says '{reading['sentence']}' of {reading['shape']}'s "
                             f"{reading['member']}: its wording changed")
        listed = VALUES_RE.match(reading["row"])
        unset = {reading["unset"]} if "unset" in reading else set()
        given = {*listed.group("values").split(", "), listed.group("last")} if listed else unset
        if unset & set(shape.get("enum", ())) or not given <= unset | set(shape.get("enum", ())):
            raise ValueError(f"{key} holds {', '.join(sorted(given))}, and {reading['shape']}'s {reading['member']} "
                             f"{', '.join(shape.get('enum', ())) or 'none'}")
    return [dict(reading) for reading in members]


def requested_rows(rows: dict[str, str], model: dict, requested=REQUESTED) -> list[dict]:
    """The readings of `requested`, each checked against the row of its key and botocore's request of each action."""
    for reading in requested:
        if rows.get(reading["key"]) != reading["row"]:
            raise ValueError(f"{PAGE} says {reading['key']} '{rows.get(reading['key'])}', not '{reading['row']}': its "
                             f"wording changed")
        for action in reading["actions"]:
            shape = model["shapes"].get(model["operations"].get(action, {}).get("input", {}).get("shape"), {})
            member = shape.get("members", {}).get(reading["member"], {})
            if re.sub(r"<[^>]+>", "", member.get("documentation", "")).strip() != reading["sentence"]:
                raise ValueError(f"botocore does not say '{reading['sentence']}' of {action}'s {reading['member']}: "
                                 f"its wording changed")
    return [dict(reading) for reading in requested]


def asked_rows(page: str, members=MEMBERS) -> list[dict]:
    """Each list of keys the page says hold a parameter of the call of the actions it names, with both and what it
    says; refused where it says so of a key `members` does not read, or nowhere."""
    rows = [{"keys": sorted(found.group("keys").split()),
             "actions": sorted(re.split(r" and the |, and the |, the ", found.group("actions"))),
             "row": found.group("row")} for found in ASKED_RE.finditer(text(page))]
    read = {reading["key"] for reading in members}
    if not rows or any(not read.issuperset(row["keys"]) for row in rows):
        raise ValueError(f"{OPTIONS_PAGE} gives no list of the keys read here that control a parameter of a call, or "
                         f"another key with them: its wording changed")
    return rows


@cache
def ec2_model() -> dict:
    data, _ = resolve_botocore_data(None)
    return load_model(latest_model_dir(data, "ec2"))


def build(fetch, model: dict | None = None) -> dict:
    page = fetch(PAGE)
    keys = []
    rows = dict(key_rows(page, KEY_RE, PAGE))
    for key, row in rows.items():
        arn_of, overridden, aliases = ARN_OF_RE.match(row), OVERRIDE_RE.match(row), ALIASES_RE.match(row)
        values, describes = VALUES_RE.match(row), DESCRIBES_RE.match(row)
        if arn_of:
            keys.append({"key": key, "arnOf": arn_of.group("thing"), "row": row})
        elif overridden:
            keys.append({"key": key, "specifiedIn": overridden.group("thing"), "row": row})
        elif aliases:
            keys.append({"key": key, "aliases": aliases.group("aliases").split(", "), "row": row})
        elif REGION_RE.match(row):
            keys.append({"key": key, "regionCalled": True, "row": row})
        elif values:
            keys.append({"key": key, "values": [*values.group("values").split(", "), values.group("last")],
                         "row": row})
        elif describes:
            keys.append({"key": key, "describes": describes.group("what"), "row": row})
    if not all(any(form in entry for entry in keys)
               for form in ("arnOf", "specifiedIn", "aliases", "regionCalled", "values", "describes")):
        raise ValueError(f"{PAGE} gives no key on the ARN of a thing a request uses, none on whether a resource is "
                         f"one a thing specifies, none holding an alias or an account, none holding the Region, none "
                         f"of a few values or none holding what a thing has: its layout changed")
    actions = checked_as_rows(page)
    if not actions:
        raise ValueError(f"{PAGE} gives no action whose resources a thing specifies are checked under another action's "
                         f"statement: its layout changed")
    specified = specified_rows(fetch(LISTING_PAGE))
    if not specified:
        raise ValueError(f"{LISTING_PAGE} lists no resources a thing specifies: its layout changed")
    return {
        "_source": {
            "pages": [PAGE, LISTING_PAGE, OPTIONS_PAGE],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each EC2 key whose row of the page's table of condition keys filters on the ARN of a thing a "
                    "request uses, with the thing, on whether users are able to override resources a thing "
                    "specifies, with the thing, on one of a few aliases or an AWS account ID, with the aliases, on "
                    "the name of the AWS Region, on one of a few values, with the values, or on what it describes, "
                    "with that past the article, each with the row; and each key read from a member none of its names "
                    "gives, with the resource type, botocore's shape and member, the value where the member has none, "
                    "the row and botocore's sentence on the member; and each key holding what a request gives, with "
                    "the request's member and the actions, the row and botocore's sentence; and the keys the third "
                    "page says hold a parameter of the call, with the actions and its sentences; and each action "
                    "whose description in the page's table of actions says the "
                    "resources a thing specifies are checked under another action's statement, with the thing and "
                    "that action, each with the description; and each sentence of the second page listing the "
                    "resources a thing specifies, with the thing and the resources, each with the sentence; copied as "
                    "they stand.",
        },
        "keys": sorted(keys, key=lambda entry: entry["key"]),
        "members": member_rows(rows, model or ec2_model()),
        "requested": requested_rows(rows, model or ec2_model()),
        "asked": asked_rows(fetch(OPTIONS_PAGE)),
        "actions": sorted(actions, key=lambda entry: entry["action"]),
        "specified": sorted(specified, key=lambda entry: (entry["thing"], entry["row"])),
    }


def stale(vendored: dict, page: str, listing: str, options: str, model: dict | None = None) -> bool:
    """Whether the pages and botocore now give something other than the vendored file, its date aside."""
    built = build({PAGE: page, LISTING_PAGE: listing, OPTIONS_PAGE: options}.__getitem__, model)
    return any(vendored.get(part) != built[part] for part in ("keys", "members", "requested", "asked", "actions",
                                                                      "specified"))


def fetch_all(fetch=None) -> tuple[str, str, str]:
    """The three pages, as `stale` takes them after the vendored file."""
    read = fetch or fetch_url
    return read(PAGE), read(LISTING_PAGE), read(OPTIONS_PAGE)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the page")
    args = parser.parse_args(argv)
    try:
        pages = fetch_all(fetch)
    except OSError as e:
        print(f"error: could not read the Service Authorization Reference, the Auto Scaling guide or the EC2 user "
              f"guide ({e})", file=sys.stderr)
        return 2
    if args.verify:
        vendored = json.loads(OUTPUT.read_text(encoding="utf-8"))
        if stale(vendored, *pages):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the Service Authorization Reference, "
                  f"the Auto Scaling guide and the EC2 user guide do: run tools/aws/fetch_ec2_conditions.py and then "
                  f"make iam-request-resources-sync", file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the Service Authorization Reference, the Auto Scaling guide "
              f"and the EC2 user guide")
        return 0
    built = build(dict(zip((PAGE, LISTING_PAGE, OPTIONS_PAGE), pages)).__getitem__)
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['keys'])} keys, {len(built['actions'])} actions, "
          f"{len(built['specified'])} lists)")
    return 0


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
