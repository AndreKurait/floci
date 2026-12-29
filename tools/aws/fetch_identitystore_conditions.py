#!/usr/bin/env python3
"""Vendor what the condition keys on an identity store and on its users and groups hold into
tools/aws/sources/identitystore-condition-keys.json, a source of the request condition keys table.

Three of Identity Store's keys are about what a request is on, so the request names that by its ID and the key holds
what is there (`namedRecord`):

- `identitystore:PrimaryRegion`, the primary Region of the store the `IdentityStoreId` names: the one "where the IAM
  Identity Center instance was originally enabled".
- `identitystore:UserExternalIdIssuers` and `identitystore:GroupExternalIdIssuers`, the issuers of the external
  identifiers of the user or group a `UserId` or `GroupId` names. The Service Reference types them as ARNs, and AWS's
  managed policy for an external provider has the form of one: the ARN of the identity store, then
  `/provisioningtenant/` and the issuer.

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_awsidentitystore.html
    https://docs.aws.amazon.com/aws-managed-policy/latest/reference/AWSIdentityCenterExternalManagementPolicy.html

Identity Store refuses a request that names none it has (`refused`). The reference lists keys on operations that
botocore does not have (`NOT_IN_THE_API`), and the issuers on operations whose request names no user or group and says
no issuer (`UNSAID`): no page says what the key holds there. Nor does a request say an
`identitystore:ReservedUserId`, "a previously reserved User ID for CreateUser operation".

A page saying any of it in other words, listing a key on other operations, or a member botocore does not have, fails the
run. Nothing in the output is written by hand; regen_request_condition_keys.py reads it.

Run from anywhere in the repo:
    python3 tools/aws/fetch_identitystore_conditions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_identitystore_conditions.py --verify  # online: the file still says what they do
"""
from __future__ import annotations

import json
import re
import sys
from collections.abc import Callable, Mapping
from datetime import datetime, timezone
from pathlib import Path

import http_fetch
import vendored_sources
from fetch_eks_conditions import key_rows, text
from fetch_elasticache_conditions import listed, member_shape
from regen_partitions import resolve_botocore_data
from regen_query_services import latest_model_dir, load_model

REPO_ROOT = Path(__file__).resolve().parents[2]
POLICY = "https://docs.aws.amazon.com/aws-managed-policy/latest/reference/AWSIdentityCenterExternalManagementPolicy.html"
KEYS_PAGE = "https://docs.aws.amazon.com/service-authorization/latest/reference/list_awsidentitystore.html"
REFERENCE = "https://servicereference.us-east-1.amazonaws.com/v1/identitystore/identitystore.json"
PAGES = (POLICY, KEYS_PAGE, REFERENCE)
OUTPUT = REPO_ROOT / "tools/aws/sources/identitystore-condition-keys.json"
# What --verify compares, the file's date aside.
FIELDS = ("keys", "says")
REGION, USER, GROUP = ("identitystore:PrimaryRegion", "identitystore:UserExternalIdIssuers",
                       "identitystore:GroupExternalIdIssuers")
ROWS = {REGION: "Filters access by Primary Region of Identity Store",
        USER: "Filters access by Issuer present in ExternalIds for User resources",
        GROUP: "Filters access by Issuer present in ExternalIds for Group resources"}
TYPES = {REGION: ["String"], USER: ["ArrayOfARN"], GROUP: ["ArrayOfARN"]}
SAYS = (f'"{USER}" : [ "arn:aws:identitystore::*:identitystore/$ {{ aws:PrincipalTag/IdentityStoreId}}/provisioningtenant/'
        '$ { aws:PrincipalTag/IdentityStoreExternalIdIssuer}" ]',)
# The type of what each key is of, the member of a request that names one, and the member of its record that is read.
OF = {REGION: ("Identitystore", "IdentityStoreId", "PrimaryRegion"), USER: ("User", "UserId", "ExternalIds.Issuer"),
      GROUP: ("Group", "GroupId", "ExternalIds.Issuer")}
UNSAID = {REGION: (), USER: ("CreateUser", "ListUsers"), GROUP: ("CreateGroup", "ListGroups")}
NOT_IN_THE_API = {REGION: ("DescribeRegion", "ListRegions", "ReserveUser"), USER: (), GROUP: ()}
NAMED = {
    REGION: ("CreateGroup", "CreateGroupMembership", "CreateUser", "DeleteGroup", "DeleteGroupMembership", "DeleteUser",
             "DescribeGroup", "DescribeGroupMembership", "DescribeIdentityStore", "DescribeUser", "GetGroupId",
             "GetGroupMembershipId", "GetUserId", "IsMemberInGroups", "ListGroupMemberships",
             "ListGroupMembershipsForMember", "ListGroups", "ListUsers", "UpdateGroup", "UpdateUser"),
    USER: ("DeleteUser", "DescribeUser", "UpdateUser"),
    GROUP: ("DeleteGroup", "DescribeGroup", "UpdateGroup"),
}
# What botocore says of the member of each record that is read.
ISSUER = "The issuer for an external identifier."
PRIMARY = "The primary Region where the IAM Identity Center instance was originally enabled."


def fetch_url(url: str) -> str:
    return vendored_sources.fetch_url(url)


def build(fetch: Callable[[str], str], model: Mapping | None = None, instances: Mapping | None = None) -> dict:
    said = text(fetch(POLICY))
    if missing := [sentence for sentence in SAYS if sentence not in said]:
        raise ValueError(f"{POLICY} no longer says \"{missing[0]}\"")
    rows = dict(key_rows(fetch(KEYS_PAGE), re.compile(r"^identitystore:\S+$"), KEYS_PAGE))
    reference = json.loads(fetch(REFERENCE))
    types = {key["Name"]: key.get("Types") for key in reference["ConditionKeys"]}
    data = resolve_botocore_data(None)[0] if model is None or instances is None else None
    model = model or load_model(latest_model_dir(data, "identitystore"))
    instances = instances or load_model(latest_model_dir(data, "sso-admin"))
    _says(model, "ExternalId", "Issuer", ISSUER)
    _says(instances, "DescribeInstanceResponse", "PrimaryRegion", PRIMARY)
    keys = []
    for key, row in sorted(ROWS.items()):
        if rows.get(key) != row or types.get(key) != TYPES[key]:
            raise ValueError(f"{KEYS_PAGE} says other words of {key}: {rows.get(key)}, {types.get(key)}")
        expected = sorted((*NAMED[key], *UNSAID[key], *NOT_IN_THE_API[key]))
        if (operations := listed(key, reference)) != expected:
            raise ValueError(f"the Service Reference lists {key} on {operations}, not on {expected}")
        if served := [operation for operation in NOT_IN_THE_API[key] if operation in model["operations"]]:
            raise ValueError(f"botocore has {served[0]}, which takes {key}")
        kind, member, held = OF[key]
        for operation in NAMED[key]:
            if (member_shape(model, operation, member) or {}).get("type") != "string":
                raise ValueError(f"botocore's {operation} has no string {member}, which {key} is read by")
        if saying := [operation for operation in UNSAID[key] if member_shape(model, operation, "ExternalIds")]:
            raise ValueError(f"botocore's {saying[0]} has ExternalIds, which {key} is not read from")
        keys.append({"key": key, "row": row, "namedRecord": {
            "names": dict.fromkeys(NAMED[key], member), "type": kind, "member": held, "vpc": False, "refused": True}})
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each key with the operations whose request names the identity store, the user or the group it is "
                    "of, by the member naming it (`namedRecord`: `names`), the member of the record that is read "
                    "(`member`) and that Identity Store refuses a request naming none it has (`refused`); `says`: the "
                    "form of an issuer's ARN in AWS's managed policy.",
        },
        "says": {POLICY: list(SAYS)},
        "keys": keys,
    }


def _says(model: Mapping, shape: str, member: str, words: str) -> None:
    documentation = model["shapes"].get(shape, {}).get("members", {}).get(member, {}).get("documentation", "")
    if words not in text(documentation):
        raise ValueError(f"botocore's {shape} no longer says \"{words}\" of its {member}")


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the pages, in the order of `PAGES`, and botocore now give something other than the vendored file."""
    return vendored_sources.stale(vendored, build(dict(zip(PAGES, pages, strict=True)).__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch: Callable[[str], str] = vendored_sources.fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, PAGES, FIELDS, fetch, build,
                                "AWS's managed policy and the Service Reference", "request-condition-keys-sync",
                                lambda built: f"{len(built['keys'])} keys")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
