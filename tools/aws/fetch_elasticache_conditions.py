#!/usr/bin/env python3
"""Vendor what AWS says the ElastiCache condition keys hold into tools/aws/sources/elasticache-condition-keys.json, a
source of the request condition keys table.

AWS's Service Reference lists the keys on actions and on the resources they act on, and does not say what any holds. The
Service Authorization Reference's rows do:

    elasticache:CacheNodeType            Filters access by the cacheNodeType parameter present in the request. ...
    elasticache:AtRestEncryptionEnabled  Filters access by the AtRestEncryptionEnabled parameter present in the request
                                         or default false value if parameter is not present
    elasticache:NumNodeGroups            Filters access by the NumNodeGroups or NodeGroupCount parameter specified in
                                         the request. ...

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_elasticache.html

`READINGS` gives, for each key, the reading of its row. A reading names the request members the key holds the value of
(`members`), on each operation the Service Reference lists the key on whose request botocore gives them, or on the
operations it names (`operations`). Beside the members a row names by their own names:

- `elasticache:NumNodeGroups` is also the number of node groups a request configures (`NodeGroupConfiguration.count()`):
  botocore gives a new group "the number of node groups (console: shards) specified by the parameter NumNodeGroups or
  the number of node groups configured by NodeGroupConfiguration".
- `elasticache:ReplicasPerNodeGroup`, "the number of replicas per node group (shards) specified in creations or scaling
  requests", is also the one each node group is given (`ReplicaCount`), and the new one of a scaling request
  (`NewReplicaCount`).
- `elasticache:EngineVersion` and `elasticache:EngineType` of a serverless cache are its `MajorEngineVersion` and its
  `Engine`, which botocore documents as the version and the name of its cache engine.
- `elasticache:UserAuthenticationMode` is the `Type` of a user's `AuthenticationMode`.

Four boolean keys are given by what several members hold together (`cases`), the first case that holds counting. Where
a request has one of the members and no case holds, the key is no one value.

- `elasticache:AuthTokenEnabled` is "the presence of non empty AuthToken parameter in the request".
- `elasticache:TransitEncryptionEnabled`: the ElastiCache guide allows a CreateReplicationGroup under `false` "if the
  request does not include a TransitEncryptionEnabled parameter set to true or a TransitEncryptionMode parameter set to
  required", and a ModifyReplicationGroup under `true` "only if the request includes a TransitEncryptionMode parameter
  set to required". A create with TransitEncryptionEnabled and no mode has the mode `required`, as the CloudFormation
  template reference says.
- `elasticache:ClusterModeEnabled` is the `ClusterMode` of a request, whose `compatible` is neither. Without one, a
  creation is `false` with one node group ("Default value for single node group (shard) creations is false") and
  `true` with several.
- `elasticache:MultiAZEnabled` is "the AZMode parameter, MultiAZEnabled parameter or the number of availability zones
  that the cluster or replication group can be placed in": of a cache cluster its `AZMode`, or whether the zones it
  prefers are several, one repeated being one. A replication group that names zones and no `MultiAZEnabled` is neither.

    https://docs.aws.amazon.com/AmazonElastiCache/latest/dg/IAM.ConditionKeys.html
    https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-elasticache-replicationgroup.html

A row that gives a key a value where the request does not give the parameter is read so (`default`), and, where it does
so for every operation, on each operation listing the key whose request has no such member (`operationValues`).

Not read, as no AWS page gives a key from them: the `NumCacheClusters` of a CreateReplicationGroup
(`elasticache:ReplicasPerNodeGroup`), and the `NoPasswordRequired` and `Passwords` of a user
(`elasticache:UserAuthenticationMode`).

Every ElastiCache key the Service Reference defines has a reading, or the build is refused, as it is for a row or a
sentence worded otherwise, a member botocore does not give, or a value of a case that is none of the member's.

Run from anywhere in the repo:
    python3 tools/aws/fetch_elasticache_conditions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_elasticache_conditions.py --verify  # online: the file still says what the pages do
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

import json_rows
from fetch_eks_conditions import fetch_url, key_rows, text
from fetch_memorydb_conditions import request_members
from regen_partitions import resolve_botocore_data
from regen_query_services import latest_model_dir, load_model

KEYS_PAGE = "https://docs.aws.amazon.com/service-authorization/latest/reference/list_elasticache.html"
REFERENCE = "https://servicereference.us-east-1.amazonaws.com/v1/elasticache/elasticache.json"
GUIDE_PAGE = "https://docs.aws.amazon.com/AmazonElastiCache/latest/dg/IAM.ConditionKeys.html"
TEMPLATE_PAGE = ("https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/"
                 "aws-resource-elasticache-replicationgroup.html")
PAGES = (KEYS_PAGE, REFERENCE, GUIDE_PAGE, TEMPLATE_PAGE)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/elasticache-condition-keys.json"

KEY_RE = re.compile(r"^elasticache:\S+$")
# The steps of a path that count the structures of a list, and its different values, as the generator reads them.
COUNT, DISTINCT = ".count()", ".distinct()"
ELEMENT_STEP_RE = re.compile(r"at\(\d+\)")
CREATE, MODIFY = "CreateReplicationGroup", "ModifyReplicationGroup"
CREATE_CACHE, MODIFY_CACHE = "CreateServerlessCache", "ModifyServerlessCache"
SHARDS = "NodeGroupConfiguration" + COUNT
ZONES = "PreferredAvailabilityZones" + DISTINCT


def case(value: str, **when: list[str]) -> dict:
    """A case of a boolean key: what each member holds, `""` for one left out (`member_cases` of the generator). A path
    is spelled with `__count` or `__distinct` in place of the step that counts it."""
    return {"when": {name.replace("__count", COUNT).replace("__distinct", DISTINCT): accepted
                     for name, accepted in when.items()}, "value": value}


# What each key's row says, and the reading of it. `members`: the members the key holds the value of, on each operation
# listing it whose request has them, or on `operations`. `requests`: the members and cases of the operations named. A
# `default` is the value without them, on the operations of `defaultOperations` or on all, and `elsewhere` the value on
# the operations listing the key that have none of them. `sentences`: what else says so, by its page, or by the
# operation and member botocore documents with it.
READINGS: dict[str, dict] = {
    "elasticache:AtRestEncryptionEnabled": {
        "row": "Filters access by the AtRestEncryptionEnabled parameter present in the request or default false value "
               "if parameter is not present",
        "members": ["AtRestEncryptionEnabled"], "default": "false", "elsewhere": "false"},
    "elasticache:AuthTokenEnabled": {
        "row": "Filters access by the presence of non empty AuthToken parameter in the request",
        "members": ["AuthToken"], "cases": [case("true", AuthToken=["*"]), case("false", AuthToken=[""])],
        "default": "false", "elsewhere": "false"},
    "elasticache:AutomaticFailoverEnabled": {
        "row": "Filters access by the AutomaticFailoverEnabled parameter in the request",
        "members": ["AutomaticFailoverEnabled"]},
    "elasticache:CacheNodeType": {
        "row": "Filters access by the cacheNodeType parameter present in the request. This key can be used to restrict "
               "which cache node types can be used on cluster creation or scaling operations",
        "members": ["CacheNodeType"]},
    "elasticache:CacheParameterGroupName": {
        "row": "Filters access by the CacheParameterGroupName parameter in the request",
        "members": ["CacheParameterGroupName"]},
    "elasticache:ClusterModeEnabled": {
        "row": "Filters access by the cluster mode parameter present in the request. Default value for single node "
               "group (shard) creations is false",
        "requests": {
            CREATE: {"paths": ["ClusterMode", SHARDS, "NumNodeGroups"],
                     "cases": [case("true", ClusterMode=["enabled"]), case("false", ClusterMode=["disabled"]),
                               case("false", ClusterMode=[""], NumNodeGroups=["1"]),
                               case("true", ClusterMode=[""], NumNodeGroups=[">1"]),
                               case("false", ClusterMode=[""], NumNodeGroups=[""], NodeGroupConfiguration__count=["1"]),
                               case("true", ClusterMode=[""], NumNodeGroups=[""], NodeGroupConfiguration__count=[">1"])]},
            MODIFY: {"paths": ["ClusterMode"],
                     "cases": [case("true", ClusterMode=["enabled"]), case("false", ClusterMode=["disabled"])]}},
        "default": "false", "defaultOperations": [CREATE],
        "sentences": [((CREATE, "NumNodeGroups"), "Default: 1")]},
    "elasticache:ConnectionType": {
        "row": "Filters access by the ConnectionType parameter in the request",
        "members": ["ConnectionType"], "operations": [CREATE_CACHE],
        "sentences": [(GUIDE_PAGE, "Deny creating serverless caches with a public connection type.")]},
    "elasticache:DataStorageUnit": {
        "row": "Filters access by the CacheUsageLimits.DataStorage.Unit parameter in the CreateServerlessCache and "
               "ModifyServerlessCache request",
        "members": ["CacheUsageLimits.DataStorage.Unit"], "operations": [CREATE_CACHE, MODIFY_CACHE]},
    "elasticache:Durability": {
        "row": "Filters access by the Durability parameter in the request. Valid values are default, async, sync, or "
               "disabled",
        "members": ["Durability"]},
    "elasticache:EngineType": {
        "row": "Filters access by the engine type present in creation requests. For replication group creations, "
               "default engine 'redis' is used as key if parameter is not present",
        "members": ["Engine"], "operations": ["CreateCacheCluster", CREATE, CREATE_CACHE],
        "default": "redis", "defaultOperations": [CREATE],
        "sentences": [((CREATE_CACHE, "Engine"),
                       "The name of the cache engine to be used for creating the serverless cache.")]},
    "elasticache:EngineVersion": {
        "row": "Filters access by the engineVersion parameter present in creation or cluster modification requests",
        "members": ["EngineVersion", "MajorEngineVersion"],
        "sentences": [((CREATE_CACHE, "MajorEngineVersion"),
                       "The version of the cache engine that will be used to create the serverless cache.")]},
    "elasticache:IntegrationType": {
        "row": "Filters access by the Integrations.IntegrationType parameter in the CreateServerlessCache request",
        "members": ["Integrations.*.IntegrationType"], "operations": [CREATE_CACHE]},
    "elasticache:KmsKeyId": {
        "row": "Filters access by the Key ID of the KMS key",
        "members": ["KmsKeyId"]},
    "elasticache:MaximumDataStorage": {
        "row": "Filters access by the CacheUsageLimits.DataStorage.Maximum parameter in the CreateServerlessCache and "
               "ModifyServerlessCache request",
        "members": ["CacheUsageLimits.DataStorage.Maximum"], "operations": [CREATE_CACHE, MODIFY_CACHE]},
    "elasticache:MaximumECPUPerSecond": {
        "row": "Filters access by the CacheUsageLimits.ECPUPerSecond.Maximum parameter in the CreateServerlessCache "
               "and ModifyServerlessCache request",
        "members": ["CacheUsageLimits.ECPUPerSecond.Maximum"], "operations": [CREATE_CACHE, MODIFY_CACHE]},
    "elasticache:MinimumDataStorage": {
        "row": "Filters access by the CacheUsageLimits.DataStorage.Minimum parameter in the CreateServerlessCache and "
               "ModifyServerlessCache request",
        "members": ["CacheUsageLimits.DataStorage.Minimum"], "operations": [CREATE_CACHE, MODIFY_CACHE]},
    "elasticache:MinimumECPUPerSecond": {
        "row": "Filters access by the CacheUsageLimits.ECPUPerSecond.Minimum parameter in the CreateServerlessCache "
               "and ModifyServerlessCache request",
        "members": ["CacheUsageLimits.ECPUPerSecond.Minimum"], "operations": [CREATE_CACHE, MODIFY_CACHE]},
    "elasticache:MultiAZEnabled": {
        "row": "Filters access by the AZMode parameter, MultiAZEnabled parameter or the number of availability zones "
               "that the cluster or replication group can be placed in",
        "requests": {
            CREATE: {"paths": ["MultiAZEnabled", "NodeGroupConfiguration.*.PrimaryAvailabilityZone",
                               "NodeGroupConfiguration.*.ReplicaAvailabilityZones", "PreferredCacheClusterAZs"],
                     "cases": [case("true", MultiAZEnabled=["true"]), case("false", MultiAZEnabled=["false"])]},
            MODIFY: {"paths": ["MultiAZEnabled"]},
            "CreateCacheCluster": {
                "paths": ["AZMode", ZONES],
                "cases": [case("true", AZMode=["cross-az"]), case("false", AZMode=["single-az"]),
                          case("true", AZMode=[""], PreferredAvailabilityZones__distinct=[">1"]),
                          case("false", AZMode=[""], PreferredAvailabilityZones__distinct=["1"])]},
            "ModifyCacheCluster": {"paths": ["AZMode"], "cases": [case("true", AZMode=["cross-az"]),
                                                                 case("false", AZMode=["single-az"])]}},
        "default": "false", "defaultOperations": ["CreateCacheCluster", CREATE],
        "sentences": [(("CreateCacheCluster", "AZMode"), "If the AZMode and PreferredAvailabilityZones are not "
                                                        "specified, ElastiCache assumes single-az mode."),
                      (("CreateCacheCluster", "PreferredAvailabilityZones"),
                       "repeat the Availability Zone multiple times in the list")]},
    "elasticache:NumNodeGroups": {
        "row": "Filters access by the NumNodeGroups or NodeGroupCount parameter specified in the request. This key can "
               "be used to restrict the number of node groups (shards) clusters can have after creation or scaling "
               "operations",
        "members": ["NodeGroupCount", SHARDS, "NumNodeGroups"],
        "sentences": [((CREATE, "SnapshotArns"),
                       "The new replication group will have the number of node groups (console: shards) specified by "
                       "the parameter NumNodeGroups or the number of node groups configured by NodeGroupConfiguration")]},
    "elasticache:ReplicasPerNodeGroup": {
        "row": "Filters access by the number of replicas per node group (shards) specified in creations or scaling "
               "requests",
        "members": ["NewReplicaCount", "NodeGroupConfiguration.*.ReplicaCount",
                    "ReplicaConfiguration.*.NewReplicaCount", "ReplicasPerNodeGroup"]},
    "elasticache:SnapshotRetentionLimit": {
        "row": "Filters access by the SnapshotRetentionLimit parameter in the request",
        "members": ["SnapshotRetentionLimit"]},
    "elasticache:TransitEncryptionEnabled": {
        "row": "Filters access by the TransitEncryptionEnabled parameter present in the request. For replication group "
               "creations, default value 'false' is used as key if parameter is not present",
        "members": ["TransitEncryptionEnabled"],
        "requests": {
            CREATE: {"paths": ["TransitEncryptionEnabled", "TransitEncryptionMode"],
                     "cases": [case("true", TransitEncryptionEnabled=["true"], TransitEncryptionMode=["", "required"]),
                               case("false", TransitEncryptionEnabled=["", "false"],
                                    TransitEncryptionMode=["", "preferred"])]},
            MODIFY: {"paths": ["TransitEncryptionEnabled", "TransitEncryptionMode"],
                     "cases": [case("true", TransitEncryptionEnabled=["", "true"], TransitEncryptionMode=["required"]),
                               case("false", TransitEncryptionEnabled=["", "false", "true"],
                                    TransitEncryptionMode=["preferred"]),
                               case("false", TransitEncryptionEnabled=["false"], TransitEncryptionMode=[""])]}},
        "default": "false", "defaultOperations": [CREATE],
        "sentences": [
            (GUIDE_PAGE, "a CreateReplicationGroup request will be allowed only if TLS is not being used (that is, if "
                         "the request does not include a TransitEncryptionEnabled parameter set to true or a "
                         "TransitEncryptionMode parameter set to required"),
            (GUIDE_PAGE, "a CreateReplicationGroup request will be allowed only if the request includes a "
                         "TransitEncryptionEnabled parameter set to true and a TransitEncryptionMode parameter set to "
                         "required"),
            (GUIDE_PAGE, "a ModifyReplicationGroup request will be allowed only if the request includes a "
                         "TransitEncryptionMode parameter set to required"),
            (TEMPLATE_PAGE, "If you create a replication group with TransitEncryptionEnabled set to true and do not "
                            "specify TransitEncryptionMode , ElastiCache applies required")]},
    "elasticache:UserAuthenticationMode": {
        "row": "Filters access by the UserAuthenticationMode parameter in the request",
        "members": ["AuthenticationMode.Type"]},
}


def listed(key: str, reference: Mapping) -> list[str]:
    """The operations the Service Reference lists `key` on: the action, or a resource it acts on, whose keys are those
    of the action's row for it, or of its type where the row gives none."""
    of_type = {entry["Name"]: entry.get("ConditionKeys", []) for entry in reference["Resources"]}
    return sorted(action["Name"] for action in reference["Actions"]
                  if key in (action.get("ActionConditionKeys") or [])
                  or any(key in kind.get("ConditionKeys", of_type.get(kind["Name"], []))
                         for kind in action.get("Resources") or []))


def member_shape(model: Mapping, operation: str, path: str) -> dict | None:
    """The shape botocore gives the request member at a path of `operation`, a list counted being the list and one
    element of a list (`at(0)`) its element; None where its request has none."""
    members, shape = request_members(model, operation), None
    for step in path.removesuffix(COUNT).removesuffix(DISTINCT).split("."):
        if step == "*" or ELEMENT_STEP_RE.fullmatch(step):
            if "member" not in (shape or {}):
                return None
            shape = model["shapes"][shape["member"]["shape"]]
        elif step not in members:
            return None
        else:
            shape = model["shapes"][members[step]["shape"]]
        members = shape.get("members", {})
    return shape


def readings_of(key: str, reading: Mapping, reference: Mapping, model: Mapping) -> dict[str, dict]:
    """The members, and the cases of them, each operation gives `key` by; refused where botocore's request of an
    operation the reading names has none of them, or where a case names a value its member does not take."""
    requests = {operation: dict(read) for operation, read in reading.get("requests", {}).items()}
    for operation, read in requests.items():
        absent = [path for path in read["paths"] if member_shape(model, operation, path) is None]
        if absent:
            raise ValueError(f"botocore's {operation} has no {', '.join(absent)}, which {key} is read from")
    for operation in reading.get("operations") or listed(key, reference):
        paths = [path for path in reading.get("members", ()) if member_shape(model, operation, path) is not None]
        if operation in reading.get("operations", ()) and not paths:
            raise ValueError(f"botocore's {operation} has no {' or '.join(reading['members'])}, which {key} is read "
                             f"from")
        if paths and operation not in requests:
            requests[operation] = {"paths": paths, **({"cases": reading["cases"]} if "cases" in reading else {})}
    if not requests:
        raise ValueError(f"no request of an operation the Service Reference lists {key} on has a member it is read from")
    for operation, read in requests.items():
        for name, accepted in (each for one in read.get("cases", ()) for each in one["when"].items()):
            values = member_shape(model, operation, name).get("enum")
            if values and not set(accepted) <= {"", *values}:
                raise ValueError(f"botocore gives the {name} of {operation} the values {values}, not each of {accepted}")
    return dict(sorted(requests.items()))


def said(sentence: tuple, pages: Mapping[str, str], model: Mapping) -> dict:
    """A sentence a reading rests on, with the page or the operation and member it is of; refused where that no longer
    says it."""
    where, words = sentence
    if isinstance(where, tuple):
        documented = request_members(model, where[0]).get(where[1], {}).get("documentation", "")
        # Code and links in botocore's documentation are followed by the punctuation of the sentence.
        source, given = " ".join(where), re.sub(r"<[^>]+>", "", documented)
    else:
        source, given = where, text(pages[where])
    if words not in re.sub(r"\s+", " ", given):
        raise ValueError(f"{source} no longer says \"{words}\": its wording changed")
    return {"source": source, "sentence": words}


def build(pages: Mapping[str, str], model: Mapping, readings: Mapping[str, dict] | None = None) -> dict:
    readings = READINGS if readings is None else readings
    described = dict(key_rows(pages[KEYS_PAGE], KEY_RE, KEYS_PAGE))
    reference = json.loads(pages[REFERENCE])
    defined = {entry["Name"] for entry in reference["ConditionKeys"] if KEY_RE.match(entry["Name"])}
    if defined != set(readings):
        raise ValueError(f"the Service Reference defines {sorted(defined - set(readings)) or 'no key'} without a "
                         f"reading, and not {sorted(set(readings) - defined) or 'any other'}")
    keys: list[dict] = []
    for key, reading in sorted(readings.items()):
        if described.get(key) != reading["row"]:
            raise ValueError(f"{KEYS_PAGE} says {key} \"{described.get(key)}\", not \"{reading['row']}\"")
        requests = readings_of(key, reading, reference, model)
        entry = {"key": key, "request": requests}
        if "default" in reading:
            entry["default"] = reading["default"]
            if "defaultOperations" in reading:
                entry["defaultOperations"] = reading["defaultOperations"]
        entry["row"] = reading["row"]
        if "sentences" in reading:
            entry["sentences"] = [said(sentence, pages, model) for sentence in reading["sentences"]]
        keys.append(entry)
        if "elsewhere" in reading:
            others = [operation for operation in listed(key, reference) if operation not in requests]
            keys.append({"key": key, "operationValues": dict.fromkeys(others, reading["elsewhere"]),
                         "row": reading["row"]})
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each ElastiCache key the Service Reference defines, with its row: the request members giving it on "
                    "each operation (`request`), a list counted by `count()` or `distinct()`, with the cases of a key that several "
                    "members give together (`cases`: what each holds, an empty text where it is left out, and the "
                    "key's value); the value without them (`default`); the value on the other operations listing the "
                    "key (`operationValues`); and what else says so (`sentences`).",
        },
        "keys": keys,
    }


def elasticache_model() -> dict:
    data, _ = resolve_botocore_data(None)
    return load_model(latest_model_dir(data, "elasticache"))


def fetch_all(fetch: Callable[[str], str] = fetch_url) -> tuple[str, ...]:
    """The pages in the order of `PAGES`, as `stale` takes them after the vendored file."""
    with ThreadPoolExecutor(max_workers=len(PAGES)) as pool:
        return tuple(pool.map(fetch, PAGES))


def stale(vendored: Mapping, *pages: str) -> bool:
    """Whether the pages and botocore now give something other than the vendored file, its date aside: what the
    `--verify` of the generator reading it asks."""
    built = build(dict(zip(PAGES, pages, strict=True)), elasticache_model())
    return any(vendored.get(key) != value for key, value in built.items() if key != "_source")


def main(argv: list[str] | None = None, fetch: Callable[[str], str] = fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the pages")
    args = parser.parse_args(argv)
    try:
        pages = fetch_all(fetch)
    except OSError as e:
        print(f"error: could not read AWS's Amazon ElastiCache pages ({e})", file=sys.stderr)
        return 2
    if args.verify:
        if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), *pages):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what AWS's Amazon ElastiCache pages do: run "
                  f"tools/aws/fetch_elasticache_conditions.py and then make request-condition-keys-sync",
                  file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches AWS's Amazon ElastiCache pages")
        return 0
    built = build(dict(zip(PAGES, pages, strict=True)), elasticache_model())
    OUTPUT.write_text(json_rows.render(built), encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['keys'])} entries)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
