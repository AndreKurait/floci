#!/usr/bin/env python3
"""Vendor what AWS says the Amazon EC2 Auto Scaling condition keys on what a group is made with hold into
tools/aws/sources/autoscaling-group-condition-keys.json, a source of the request condition keys table.

The Service Authorization Reference gives each key a row:

    autoscaling:InstanceTypes   Filters access based on the instance types present as overrides to a launch template
                                for a mixed instances policy. Use it to qualify which instance types can be explicitly
                                defined in the policy

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_amazonec2autoscaling.html

and AWS's Service Reference lists the actions. `READINGS` gives the members of the request of each that hold a key's
value, with the words of botocore that name them and the sentences of the user guide on the key:

- `autoscaling:InstanceTypes` is the instance type of each override of a mixed instances policy.
- `autoscaling:TargetCapacityTypes` is what each distribution segment of a mixed instances policy lists, also in the
  desired configuration of an instance refresh.
- `autoscaling:CapacityReservationIds` and `autoscaling:CapacityReservationResourceGroupArns` are what the group's
  capacity reservation target lists.
- `autoscaling:OperatorPrincipal` is the principal of the request's `Operator`.
- `autoscaling:LaunchTemplateVersionSpecified` is whether the group's launch template is named with a version number: the
  guide's policy allows groups "only if a launch template and the version number of the launch template are specified",
  and fails a request that omits it "to specify either the $Latest or $Default launch template version". A mixed
  instances policy names a template for the group and one for each override that has its own, so it is `true` where every
  one of them has a number. A request that names no launch template, as one with a launch configuration, has no value.
- `autoscaling:ForceDelete` is the `ForceDelete` of a DeleteAutoScalingGroup, which the guide's example policy
  denies. botocore's member is a boolean that is not boxed, so a request leaving it out has `false`.

The reference lists `autoscaling:ImageId` on CreateAutoScalingGroup, UpdateAutoScalingGroup and StartInstanceRefresh too
(`UNREAD`). Its row is on "the AMI ID for the launch configuration", which these requests do not make, and no page says
that it holds the image of an override, so nothing is read there.

A page saying any of it in other words, or listing other actions for a key, or a member botocore does not have, fails
the run. Nothing in the output is written by hand; regen_request_condition_keys.py reads it.

Run from anywhere in the repo:
    python3 tools/aws/fetch_autoscaling_group_conditions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_autoscaling_group_conditions.py --verify  # online: the file still says what they do
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from collections.abc import Callable, Mapping
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from pathlib import Path

from fetch_eks_conditions import fetch_url, key_rows, text
from fetch_elasticache_conditions import listed, member_shape
from fetch_elasticloadbalancing_conditions import documented
from regen_partitions import resolve_botocore_data
from regen_query_services import latest_model_dir, load_model

KEYS_PAGE = "https://docs.aws.amazon.com/service-authorization/latest/reference/list_amazonec2autoscaling.html"
REFERENCE = "https://servicereference.us-east-1.amazonaws.com/v1/autoscaling/autoscaling.json"
TEMPLATES_PAGE = "https://docs.aws.amazon.com/autoscaling/ec2/userguide/ec2-auto-scaling-launch-template-permissions.html"
EXAMPLES_PAGE = "https://docs.aws.amazon.com/autoscaling/ec2/userguide/security_iam_id-based-policy-examples.html"
PAGES = (KEYS_PAGE, REFERENCE, TEMPLATES_PAGE, EXAMPLES_PAGE)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/autoscaling-group-condition-keys.json"

KEY_RE = re.compile(r"^autoscaling:\S+$")
CREATE, UPDATE, REFRESH, DELETE = "CreateAutoScalingGroup", "UpdateAutoScalingGroup", "StartInstanceRefresh", \
    "DeleteAutoScalingGroup"
GROUP, MIXED = "LaunchTemplate", "MixedInstancesPolicy.LaunchTemplate.LaunchTemplateSpecification"
OVERRIDE = "MixedInstancesPolicy.LaunchTemplate.Overrides.*.LaunchTemplateSpecification"
TARGET = "CapacityReservationSpecification.CapacityReservationTarget"
SEGMENTS = "MixedInstancesPolicy.InstancesDistribution.DistributionSegments.*.TargetCapacityTypes"
NAMED = ("LaunchTemplateId", "LaunchTemplateName")
NUMBER = ">0"
# A request names the template of the group or a mixed instances policy, not both.
VERSION_CASES = [
    {"when": {f"{GROUP}.Version": [NUMBER], f"{MIXED}.Version": [""], f"{OVERRIDE}.Version": [""]}, "value": "true"},
    {"when": {f"{GROUP}.Version": [""], f"{MIXED}.Version": [NUMBER], f"{OVERRIDE}.Version": ["", NUMBER]},
     "value": "true"},
    {"when": {f"{GROUP}.Version": ["", "*"]}, "value": "false"}]
READINGS: dict[str, dict] = {
    "autoscaling:InstanceTypes": {
        "row": "Filters access based on the instance types present as overrides to a launch template for a mixed "
               "instances policy. Use it to qualify which instance types can be explicitly defined in the policy",
        "request": dict.fromkeys((CREATE, UPDATE), ["MixedInstancesPolicy.LaunchTemplate.Overrides.*.InstanceType"]),
        "words": "The instance type, such as"},
    "autoscaling:TargetCapacityTypes": {
        "row": "Filters access based on the target capacity types present in the distribution segments of a mixed "
               "instances policy. Use it to qualify which capacity types can be explicitly defined in the policy",
        "request": {CREATE: [SEGMENTS], UPDATE: [SEGMENTS], REFRESH: [f"DesiredConfiguration.{SEGMENTS}"]},
        "words": "The capacity types to prioritize, in order."},
    "autoscaling:CapacityReservationIds": {
        "row": "Filters access based on the Capacity Reservation IDs",
        "request": dict.fromkeys((CREATE, UPDATE), [f"{TARGET}.CapacityReservationIds"]),
        "words": "The Capacity Reservation IDs to launch instances into."},
    "autoscaling:CapacityReservationResourceGroupArns": {
        "row": "Filters access based on the ARN of a Capacity Reservation resource group",
        "request": dict.fromkeys((CREATE, UPDATE), [f"{TARGET}.CapacityReservationResourceGroupArns"]),
        "words": "The resource group ARNs of the Capacity Reservation to launch instances into."},
    "autoscaling:OperatorPrincipal": {
        "row": "Filters access based on the the operator for EC2 Managed Instances",
        "request": {CREATE: ["Operator.Principal"]},
        "words": "The service principal that is authorized to manage the Auto Scaling group."},
    "autoscaling:LaunchTemplateVersionSpecified": {
        "row": "Filters access based on whether users can specify any version of a launch template or only the Latest or "
               "Default version",
        "request": dict.fromkeys((CREATE, UPDATE), [f"{of}.{name}" for of in (GROUP, MIXED, OVERRIDE)
                                                    for name in (*NAMED, "Version")]),
        "cases": VERSION_CASES, "worded": "Version",
        "words": "The version number, $Latest, or $Default.",
        "sentences": [(TEMPLATES_PAGE, "The following example allows users to create and update Auto Scaling groups only "
                                       "if a launch template and the version number of the launch template are "
                                       "specified."),
                      (TEMPLATES_PAGE, "If users with this policy omit the version number to specify either the $Latest "
                                       "or $Default launch template version, or attempt to use a launch configuration "
                                       "instead, the action fails."),
                      (TEMPLATES_PAGE, "This ensures that the Auto Scaling group only accepts a specific numbered "
                                       "version when a user calls the CreateAutoScalingGroup and UpdateAutoScalingGroup "
                                       "APIs.")]},
    "autoscaling:ForceDelete": {
        "row": "Filters access based on whether the force delete option is specified when deleting an Auto Scaling group",
        "request": {DELETE: ["ForceDelete"]}, "default": "false",
        "words": "Specifies that the group is to be deleted along with all instances associated with the group",
        "sentences": [(EXAMPLES_PAGE, "The following policy uses the autoscaling:ForceDelete condition key to control "
                                      "access to the DeleteAutoScalingGroup API action.")]},
}
# The actions the reference lists a key on beside those a request gives it on.
UNREAD = {"autoscaling:ImageId": {"row": "Filters access based on the AMI ID for the launch configuration",
                                  "listed": [CREATE, REFRESH, UPDATE]}}


def build(pages: Mapping[str, str], model: Mapping) -> dict:
    described = dict(key_rows(pages[KEYS_PAGE], KEY_RE, KEYS_PAGE))
    reference = json.loads(pages[REFERENCE])
    prose = {page: re.sub(r"\s+", " ", text(pages[page])) for page in (TEMPLATES_PAGE, EXAMPLES_PAGE)}
    keys = []
    for key, reading in sorted(READINGS.items()):
        if described.get(key) != reading["row"]:
            raise ValueError(f"{KEYS_PAGE} says {key} \"{described.get(key)}\", not \"{reading['row']}\"")
        if listed(key, reference) != sorted(reading["request"]):
            raise ValueError(f"the Service Reference lists {key} on {listed(key, reference)}, not on "
                             f"{sorted(reading['request'])}")
        for page, sentence in reading.get("sentences", []):
            if sentence not in prose[page]:
                raise ValueError(f"{page} no longer says \"{sentence}\": its wording changed")
        for operation, paths in reading["request"].items():
            for path in paths:
                if member_shape(model, operation, path) is None:
                    raise ValueError(f"botocore's {operation} has no {path}, which {key} is read from")
                if path.endswith(reading.get("worded", "")) \
                        and reading["words"] not in documented(model, operation, path):
                    raise ValueError(f"botocore's {operation} no longer says \"{reading['words']}\" of its {path}")
        if "default" in reading and any(member_shape(model, operation, path).get("box")
                                        for operation, paths in reading["request"].items() for path in paths):
            raise ValueError(f"botocore boxes the member {key} is read from, so a request may leave it open")
        cases = {"cases": reading["cases"]} if "cases" in reading else {}
        keys.append({"key": key,
                     "request": {operation: {"paths": paths, **cases}
                                 for operation, paths in sorted(reading["request"].items())},
                     **({"default": reading["default"]} if "default" in reading else {}),
                     "row": reading["row"], "words": reading["words"],
                     **({"sentences": [{"source": page, "sentence": sentence}
                                       for page, sentence in reading["sentences"]]} if "sentences" in reading else {})})
    for key, unread in UNREAD.items():
        if described.get(key) != unread["row"] or not set(unread["listed"]) <= set(listed(key, reference)):
            raise ValueError(f"{key} is on {listed(key, reference)} as \"{described.get(key)}\" now: it may be read")
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each Auto Scaling key on what a group is made with, with its row: the members of the request of "
                    "each operation that give it (`request`, with the value of what several say together), its value "
                    "without them (`default`), what botocore says of the member (`words`) and the user guide's "
                    "sentences on the key (`sentences`).",
        },
        "keys": keys,
    }


def autoscaling_model() -> dict:
    data, _ = resolve_botocore_data(None)
    return load_model(latest_model_dir(data, "autoscaling"))


def fetch_all(fetch: Callable[[str], str] = fetch_url) -> tuple[str, ...]:
    """The pages in the order of `PAGES`, as `stale` takes them after the vendored file."""
    with ThreadPoolExecutor(max_workers=len(PAGES)) as pool:
        return tuple(pool.map(fetch, PAGES))


def stale(vendored: Mapping, *pages: str) -> bool:
    """Whether the pages and botocore now give something other than the vendored file, its date aside: what the
    `--verify` of the generator reading it asks."""
    built = build(dict(zip(PAGES, pages, strict=True)), autoscaling_model())
    return any(vendored.get(key) != value for key, value in built.items() if key != "_source")


def main(argv: list[str] | None = None, fetch: Callable[[str], str] = fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the pages")
    args = parser.parse_args(argv)
    try:
        pages = fetch_all(fetch)
    except OSError as e:
        print(f"error: could not read AWS's Auto Scaling pages ({e})", file=sys.stderr)
        return 2
    if args.verify:
        if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), *pages):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what AWS's Auto Scaling pages do: run "
                  f"tools/aws/fetch_autoscaling_group_conditions.py and then make request-condition-keys-sync",
                  file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches AWS's Auto Scaling pages")
        return 0
    built = build(dict(zip(PAGES, pages, strict=True)), autoscaling_model())
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['keys'])} keys)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
