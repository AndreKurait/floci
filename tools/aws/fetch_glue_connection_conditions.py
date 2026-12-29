#!/usr/bin/env python3
"""Vendor what the AWS Glue guide says the condition keys on a connection are read from into
tools/aws/sources/glue-connection-condition-keys.json, a source of the request condition key table.

`glue:VpcIds`, `glue:SubnetIds` and `glue:SecurityGroupIds` are the network of the connections a job names. The Service
Authorization Reference gives each of the three keys a row, "Filters access by the ID of the VPC configured for the
Glue job" one of them, and AWS's Service Reference lists them for CreateJob, UpdateJob and CreateSession:

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_awsglue.html

No member of those requests holds such an ID. The guide's section "Control policies that control settings using
condition keys" says where it comes from: "The VPC setting information is not a direct input from the CreateJob request,
but inferred from the job "connections" field that points to an AWS Glue connection."

    https://docs.aws.amazon.com/glue/latest/dg/security_iam_id-based-policy-examples.html

So a key's value is what the connections the request names are configured with. botocore gives the members: the request
names its connections in the `Connections` of a `ConnectionsList`, and a connection has the subnet and the security
groups of its `PhysicalConnectionRequirements`, "The subnet ID used by the connection." and "The security group ID list
used by the connection.". The VPC is the one its subnet is in.

`glue:InstanceUrl` and `glue:CredentialVendingMode` are what a CreateConnection or UpdateConnection request gives the
connection: "Filters access by the URL and INSTANCE_URL connection property specified in the request". Those are names
in the request's `ConnectionProperties`, a map; the guide shows them there, and says "Set the credential vending mode
with the CREDENTIAL_VENDING_MODE connection property.":

    https://docs.aws.amazon.com/glue/latest/dg/catalog-external-catalogs-databricks.html

A key "specified in the request" has no value where the request leaves the property out, whatever Glue then takes.

A page saying any of it in other words, the reference listing other actions, or botocore without one of the members or
its words, fails the run. Nothing in the output is written by hand; regen_request_condition_keys.py reads it.

Run from anywhere in the repo:
    python3 tools/aws/fetch_glue_connection_conditions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_glue_connection_conditions.py --verify  # online: the file still says what they do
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
from fetch_elasticloadbalancing_conditions import documented
from regen_partitions import resolve_botocore_data
from regen_query_services import latest_model_dir, load_model

REPO_ROOT = Path(__file__).resolve().parents[2]
KEYS_PAGE = "https://docs.aws.amazon.com/service-authorization/latest/reference/list_awsglue.html"
GUIDE = "https://docs.aws.amazon.com/glue/latest/dg/security_iam_id-based-policy-examples.html"
REFERENCE = "https://servicereference.us-east-1.amazonaws.com/v1/glue/glue.json"
PROPERTIES_GUIDE = "https://docs.aws.amazon.com/glue/latest/dg/catalog-external-catalogs-databricks.html"
PAGES = (KEYS_PAGE, GUIDE, PROPERTIES_GUIDE, REFERENCE)
OUTPUT = REPO_ROOT / "tools/aws/sources/glue-connection-condition-keys.json"
# What --verify compares, the file's date aside.
FIELDS = ("keys",)

INFERRED = ('The VPC setting information is not a direct input from the CreateJob request, but inferred from the job '
            '"connections" field that points to an AWS Glue connection.')
# The member of each request that names its connections.
NAMES = {"CreateJob": "Connections.Connections", "CreateSession": "Connections.Connections",
         "UpdateJob": "JobUpdate.Connections.Connections"}
# The request that gives a connection the members it keeps, and the member of it that holds them.
CONNECTION = ("CreateConnection", "ConnectionInput")
# Each key's row and the member of a connection it is read from, with what botocore says of it. A VPC is that of the
# subnet the member holds.
SUBNET = ("PhysicalConnectionRequirements.SubnetId", "The subnet ID used by the connection.")
KEYS: dict[str, tuple[str, tuple[str, str]]] = {
    "glue:SecurityGroupIds": ("Filters access by the ID of security groups configured for the Glue job",
                              ("PhysicalConnectionRequirements.SecurityGroupIdList",
                               "The security group ID list used by the connection.")),
    "glue:SubnetIds": ("Filters access by the ID of subnets configured for the Glue job", SUBNET),
    "glue:VpcIds": ("Filters access by the ID of the VPC configured for the Glue job", SUBNET),
}
VPC_KEY = "glue:VpcIds"
# The requests that give a connection its properties, and the map of names and values they give them in.
GIVEN = ("CreateConnection", "UpdateConnection")
PROPERTIES = "ConnectionInput.ConnectionProperties"
# Each key of a connection's property: its row, the names of the properties, and what the guide says of one.
PROPERTY_KEYS: dict[str, tuple[str, tuple[str, ...], str]] = {
    "glue:CredentialVendingMode": (
        "Filters access by the credential vending mode connection property specified in the request",
        ("CREDENTIAL_VENDING_MODE",),
        "Set the credential vending mode with the CREDENTIAL_VENDING_MODE connection property."),
    "glue:InstanceUrl": (
        "Filters access by the URL and INSTANCE_URL connection property specified in the request",
        ("INSTANCE_URL", "URL"),
        "The INSTANCE_URL is your Databricks workspace URL"),
}


def fetch_url(url: str) -> str:
    return vendored_sources.fetch_url(url)


def _require_members(model: Mapping) -> None:
    """Refuses a model whose requests name no connections, or whose connection has no such members."""
    for operation, path in NAMES.items():
        names = member_shape(model, operation, path)
        if names is None or names["type"] != "list" or member_shape(model, operation, f"{path}.*")["type"] != "string":
            raise ValueError(f"botocore's {operation} has no list of names in {path}")
    operation, holder = CONNECTION
    for member, words in {reading for _, reading in KEYS.values()}:
        if member_shape(model, operation, f"{holder}.{member}") is None:
            raise ValueError(f"botocore's {operation} gives a connection no {member}")
        if words not in documented(model, operation, f"{holder}.{member}"):
            raise ValueError(f"botocore's {operation} no longer says \"{words}\" of a connection's {member}")
    for operation in GIVEN:
        given = member_shape(model, operation, PROPERTIES)
        if given is None or given["type"] != "map" or model["shapes"][given["value"]["shape"]]["type"] != "string":
            raise ValueError(f"botocore's {operation} has no map of texts in {PROPERTIES}")


def build(fetch: Callable[[str], str], model: Mapping | None = None) -> dict:
    described = dict(key_rows(fetch(KEYS_PAGE), re.compile(r"^glue:\S+$"), KEYS_PAGE))
    if INFERRED not in text(fetch(GUIDE)):
        raise ValueError(f"{GUIDE} no longer says \"{INFERRED}\"")
    reference = json.loads(fetch(REFERENCE))
    _require_members(model or load_model(latest_model_dir(resolve_botocore_data(None)[0], "glue")))
    keys = []

    def require(key: str, row: str, operations: list[str]) -> None:
        if described.get(key) != row:
            raise ValueError(f"{KEYS_PAGE} says {key} \"{described.get(key)}\", not \"{row}\"")
        if listed(key, reference) != operations:
            raise ValueError(f"the Service Reference lists {key} on {listed(key, reference)}, not on {operations}")

    said = text(fetch(PROPERTIES_GUIDE))
    for key, (row, names, words) in PROPERTY_KEYS.items():
        require(key, row, sorted(GIVEN))
        if words not in said:
            raise ValueError(f"{PROPERTIES_GUIDE} no longer says \"{words}\"")
        keys.append({"key": key, "row": row, "words": words,
                     "request": {operation: {"paths": [f"{PROPERTIES}.{name}" for name in names]}
                                 for operation in GIVEN}})
    for key, (row, (member, words)) in KEYS.items():
        require(key, row, sorted(NAMES))
        keys.append({"key": key, "row": row,
                     "namedRecord": {"names": NAMES, "type": "connection", "member": member, "vpc": key == VPC_KEY},
                     "words": words})
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each key with its row and what holds its value: the properties of a connection's request "
                    "(`request`), with the guide's words on one (`words`), or the connections a request names "
                    "(`namedRecord`), which gives the member of the request of each "
                    "operation that names the connections (`names`), the member of a connection that is read "
                    "(`member`), with what botocore says of it (`words`), and whether the key is the VPC of the subnet "
                    f"there (`vpc`). The guide: {INFERRED}",
        },
        "keys": keys,
    }


def stale(vendored: Mapping, *pages: str) -> bool:
    """Whether the pages, in the order of `PAGES`, and botocore now give something other than the vendored file."""
    return vendored_sources.stale(vendored, build(dict(zip(PAGES, pages, strict=True)).__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch: Callable[[str], str] = fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, PAGES, FIELDS, fetch, build,
                                "the pages on Glue's connections", "request-condition-keys-sync",
                                lambda built: f"{len(built['keys'])} keys")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
