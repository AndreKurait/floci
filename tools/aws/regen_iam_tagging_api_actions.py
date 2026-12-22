#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/iam-tagging-api-actions.json from AWS's Service Reference.

The Resource Groups Tagging API's TagResources and UntagResources need, beside their own `tag:` permission, the tagging
permission of the service that owns each resource: "In addition to the tag:TagResources permission required by this
operation, you must also have the tagging permission defined by the service that created the resource"
(tools/aws/sources/tagging-api-permissions.json, which tools/aws/fetch_tagging_api_permissions.py copies from the two
API reference pages). The Service Reference lists only `tag:TagResources` for the operation, so that permission is not
in the authorized-actions table: this file gives it, for each resource type of each namespace the request resources
table gives ARN formats for (`arnFormats` in src/main/resources/aws/iam-request-resources.json), keyed by the ARN's
service segment and the type whose format the ARN fits, as Floci reads `aws:ResourceTag` from it.

A type's actions are those the Service Reference marks as only tagging (`IsTaggingOnly`) and lists for the type:

- `tag`: those whose name starts with Tag, Add, Create, Put or Change, in any case (SQS's `TagQueue`, EC2's
  `CreateTags`, Route 53's `ChangeTagsForResource`);
- `untag`: those whose name starts with Untag, Remove, Delete or Change, in any case (CodeGuru Reviewer's
  `UnTagResource`).

Each side is a list of candidates any one of which will do: each is an action that, on its own, lets the caller tag
that resource through the service's own API, so allowing any one of them never lets the tagging API reach further than
the service's API does. Where the reference lists several for a type, the type is marked `unmeasured`, until an AWS
capture narrows it, and it has to be one `ANY_OF` names, so a type that gains a second candidate is decided rather than
widened unseen. `also` lists the actions a type needs on top, every one of them, from the vendored source's notes ("to
tag an Amazon S3 bucket, you must also have the s3:GetBucketTagging permission") and from `ALSO_OVERRIDES`.
`requestKeys` gives each action the request-tag keys the reference lists for it or for the type
(`aws:RequestTag/${TagKey}`, `aws:TagKeys`), which Floci gives that action alone: the tags of a TagResources request,
and the keys an UntagResources request removes as `aws:TagKeys`.

A namespace whose tagging actions name no resource type at all, as Cloud Map's do, has them under the type `*`, checked
on `*` (`on`) for every ARN of the namespace, as the reference's actions are. API Gateway authorizes its tagging by
HTTP method on the resource `/tags/<URL-encoded ARN>` (`BY_METHOD`), with the method of each client's own
TagResource and UntagResource route in src/main/resources/aws/rest-routes.json, where HTTP and WebSocket APIs, named
`/apis/<id>`, are the apigatewayv2 client's. `NOT_TAGGABLE` lists the types the tagging API does not tag, each with
what says so, `NOT_READ` the tagging-only actions read as neither side, and `OVERRIDES` the types whose candidates are
other than the rule gives, each with the sentences of AWS's pages it rests on.

A type of a namespace the file does not give, or one whose needed side is empty, has no known permission: Floci refuses
it under IAM enforcement rather than fall back to the `tag:` permission alone.

The Service Reference is live rather than a pinned dependency, so the gates split as the other IAM tables' do:

- `--check` is offline. The file must be well-formed; every type must still be one the request resources table gives;
  what the file takes from this script, the vendored source and rest-routes.json (`also`, `notTaggable`, `notRead`,
  `byMethod`, the overridden types) must be what they give now; the vendored source's examples must hold (EC2's
  instance needs `ec2:CreateTags` and `ec2:DeleteTags`); and every tagging action iam-tag-on-create.json gives a
  namespace must be one of the namespace's tag candidates here, but those `TAG_ON_CREATE_EXCEPTIONS` names.
- `--verify` is online and stdlib-only. Every entry must be what the reference gives now, every override's sentences
  must still be on their pages, and the vendored source must still say what its pages do. A type AWS has given tagging
  actions since is reported without failing: until the next sync it is refused, which is where it was before.

Run from anywhere in the repo:
    python3 tools/aws/regen_iam_tagging_api_actions.py           # rewrite the vendored file in place
    python3 tools/aws/regen_iam_tagging_api_actions.py --check   # offline
    python3 tools/aws/regen_iam_tagging_api_actions.py --verify  # online
    python3 tools/aws/regen_iam_tagging_api_actions.py --source-dir <dir>  # read saved <svc>.json files
"""
from __future__ import annotations

import argparse
import html
import json
import re
import sys
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

import fetch_tagging_api_permissions
from regen_iam_authorized_actions import fetch_references

REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/aws/iam-tagging-api-actions.json"
REQUEST_RESOURCES = REPO_ROOT / "src/main/resources/aws/iam-request-resources.json"
TAG_ON_CREATE = REPO_ROOT / "src/main/resources/aws/iam-tag-on-create.json"
REST_ROUTES = REPO_ROOT / "src/main/resources/aws/rest-routes.json"
PERMISSIONS = fetch_tagging_api_permissions.OUTPUT

TAG_RE = re.compile(r"^(tag|add|create|put|change)", re.IGNORECASE)
UNTAG_RE = re.compile(r"^(untag|remove|delete|change)", re.IGNORECASE)
REQUEST_TAG_KEYS = ("aws:RequestTag/${TagKey}", "aws:TagKeys")
ACTION_RE = re.compile(r"^[a-z0-9-]+:[A-Za-z0-9]+$")
NAMESPACE_RE = re.compile(r"^[a-z0-9-]+$")
SIDES = ("tag", "untag")
ANY_TYPE = "*"
ENTRY_KEYS = {"tag", "untag", "requestKeys", "also", "alsoOn", "on", "unmeasured", "byPath", "sources"}

SERVICE_AUTHORIZATION = "https://docs.aws.amazon.com/service-authorization/latest/reference/"
S3_API = "https://docs.aws.amazon.com/AmazonS3/latest/API/"
TAGGING_API = "https://docs.aws.amazon.com/resourcegroupstagging/latest/APIReference/"

# The tagging-only actions read as neither side, each with why. One whose name the rule reads as neither has to be
# here too, so an action AWS names otherwise is decided rather than dropped unseen.
NOT_READ: dict[str, str] = {
    "sts:TagSession": "tags the session a role is assumed in, not a resource",
    "sts:TagGetWebIdentityToken": "tags a web identity token STS issues, not a resource",
    "batch:SetCapacityTags": "sets the tags of the capacity a compute environment launches, not the compute "
                             "environment's own, which batch:TagResource sets",
    "elasticbeanstalk:UpdateTagsForResource": "is the action of the operation that both adds and removes tags; the "
                                              "reference also lists elasticbeanstalk:AddTags and "
                                              "elasticbeanstalk:RemoveTags for the same types, which are read",
    "s3:ReplicateTags": "replicates an object's tags to its replica, and an object is not tagged through this API",
    "lakeformation:AddLFTagsToResource": "attaches Lake Formation's LF-Tags, which are not the resource tags this API "
                                         "writes",
    "lakeformation:RemoveLFTagsFromResource": "removes Lake Formation's LF-Tags, which are not the resource tags this "
                                              "API writes",
    "bcm-pricing-calculator:ListTagsForResource": "lists a resource's tags rather than changing them",
}

# The types whose reference lists several candidates on a side, each read as any one of them by the IAM review of this
# file: every one is an action of the service's own API that tags that type.
ANY_OF: dict[tuple[str, str], str] = {
    ("s3", "bucket"): "s3:PutBucketTagging rewrites the bucket's tag set and s3:TagResource adds to it",
    ("logs", "log-group"): "logs:TagLogGroup and logs:TagResource both tag a log group, as CreateLogGroup's API "
                           "reference says either will do for the tags it carries",
    ("kinesis", "stream"): "kinesis:AddTagsToStream and kinesis:TagResource both tag a stream",
    ("kinesisvideo", "stream"): "kinesisvideo:TagStream and kinesisvideo:TagResource both tag a stream",
    ("elasticfilesystem", "file-system"): "elasticfilesystem:CreateTags and elasticfilesystem:TagResource both tag "
                                          "a file system",
}

# The types whose candidates are other than the rule gives, with the sentences they rest on.
OVERRIDES: dict[tuple[str, str], dict] = {
    ("s3", "bucket"): {
        "untag": ["s3:PutBucketTagging", "s3:UntagResource"],
        "sources": [
            {"url": S3_API + "API_PutBucketTagging.html",
             "sentence": "When this operation sets the tags for a bucket, it will overwrite any current tags the "
                         "bucket already has."},
            {"url": S3_API + "API_DeleteBucketTagging.html",
             "sentence": "To use this operation, you must have permission to perform the s3:PutBucketTagging "
                         "action."},
        ],
    },
}

# The actions a type needs on top of its candidates beside those the vendored source's notes give, with what they rest
# on: the tagging API reads a bucket's tags before it rewrites them, removing as well as adding.
APIGATEWAY_TAGGING_POLICY = ("https://docs.aws.amazon.com/apigateway/latest/developerguide/"
                             "apigateway-tagging-iam-policy.html")
APIGATEWAY_PATCH = {
    "action": "apigateway:PATCH",
    "sources": [{"url": APIGATEWAY_TAGGING_POLICY,
                 "sentence": "To update the tags for a resource, the user must have PATCH permissions for that "
                             "resource."}],
}

ALSO_OVERRIDES: dict[tuple[str, str, str], dict] = {
    ("apigateway", ANY_TYPE, "tag"): APIGATEWAY_PATCH,
    ("apigateway", ANY_TYPE, "untag"): APIGATEWAY_PATCH,
    ("s3", "bucket", "untag"): {
        "action": "s3:GetBucketTagging",
        "sources": [{"url": TAGGING_API + "API_TagResources.html",
                     "sentence": "For example, to tag an Amazon S3 bucket, you must also have the s3:GetBucketTagging "
                                 "permission."}],
    },
}

# The types the tagging API does not tag, each with what says so. Floci answers one with InternalServiceException,
# which FailureInfo gives for "the resource type in the request is not supported".
NOT_TAGGABLE: dict[tuple[str, str], list[dict]] = {
    ("s3", "object"): [
        {"url": TAGGING_API + "API_TagResources.html",
         "sentence": "Not all resources can have tags. For a list of services with resources that support tagging "
                     "using this operation, see Services that support the Resource Groups Tagging API."},
        {"url": "https://docs.aws.amazon.com/ARG/latest/userguide/supported-resources.html",
         "sentence": "AWS::S3::Bucket Yes Yes Yes"},
    ],
    ("s3", "accesspointobject"): [
        {"url": TAGGING_API + "API_TagResources.html",
         "sentence": "Not all resources can have tags. For a list of services with resources that support tagging "
                     "using this operation, see Services that support the Resource Groups Tagging API."},
        {"url": "https://docs.aws.amazon.com/ARG/latest/userguide/supported-resources.html",
         "sentence": "AWS::S3::Bucket Yes Yes Yes"},
    ],
    ("scheduler", "schedule"): [
        {"url": "https://docs.aws.amazon.com/scheduler/latest/APIReference/API_TagResource.html",
         "sentence": "You can only assign tags to schedule groups."},
    ],
}

# The namespaces whose tagging is authorized by HTTP method on a resource of its own, with the clients whose routes
# give the methods and the path prefix naming the second client's resources. What such a namespace also needs
# (ALSO_OVERRIDES) is checked on the resource itself (`alsoOn`), with its own tags, not on the tags resource.
BY_METHOD: dict[str, dict] = {
    "apigateway": {
        "type": "Tags",
        "clients": {"": "apigateway", "/apis/": "apigatewayv2"},
        "sources": [
            {"url": SERVICE_AUTHORIZATION + "list_apigateway.html",
             "sentence": "Tags arn:${Partition}:apigateway:${Region}::/tags/${UrlEncodedResourceARN}"},
            {"url": SERVICE_AUTHORIZATION + "list_apigateway.html",
             "sentence": "TagResource apigateway:PATCH Write apigateway:POST Write apigateway:PUT Write"},
            {"url": SERVICE_AUTHORIZATION + "list_apigatewayv2.html",
             "sentence": "TagResource apigateway:PATCH Write apigateway:POST Write apigateway:PUT Write"},
        ],
    },
}

# Tagging actions iam-tag-on-create.json gives a namespace that are none of its tag candidates here, each with why.
TAG_ON_CREATE_EXCEPTIONS: dict[str, str] = {
    "rds:AddTagsToDataGroup": "tags a data group, whose ARN the request resources table gives no format, so a data "
                              "group is not mapped here and is refused",
    "s3:PutObjectTagging": "tags an object, which the tagging API does not tag (notTaggable)",
}


# --------------------------------------------------------------------------- #
# Reading the Service Reference
# --------------------------------------------------------------------------- #
def _tagging_only(action: dict) -> bool:
    return bool(((action.get("Annotations") or {}).get("Properties") or {}).get("IsTaggingOnly"))


def side_of(name: str) -> tuple[str, ...]:
    """The sides an action of this name is a candidate for: both for a Change action."""
    return tuple(side for side, pattern in (("tag", TAG_RE), ("untag", UNTAG_RE)) if pattern.match(name))


def _documents_by_namespace(documents: list[dict]) -> dict[str, dict]:
    found = {}
    for document in documents:
        namespace = document.get("Name")
        if isinstance(namespace, str) and NAMESPACE_RE.match(namespace):
            found[namespace] = document
    return found


def request_keys(action: dict, type_keys: set[str]) -> list[str]:
    keys = set(action.get("ActionConditionKeys") or []) | type_keys
    return [key for key in REQUEST_TAG_KEYS if key in keys]


def candidates(namespace: str, document: dict) -> tuple[dict[str, dict[str, list[str]]], dict[str, dict],
                                                        list[str]]:
    """Each type's tag and untag candidates, the reference's actions by name, and the tagging-only actions the rule
    reads as neither side that `NOT_READ` does not name."""
    actions = {action.get("Name"): action for action in document.get("Actions") or []}
    by_type: dict[str, dict[str, list[str]]] = {}
    unread = []
    for name, action in sorted(actions.items()):
        if not isinstance(name, str) or not _tagging_only(action):
            continue
        full = f"{namespace}:{name}"
        if full in NOT_READ:
            continue
        sides = side_of(name)
        if not sides:
            unread.append(full)
            continue
        types = [resource.get("Name") for resource in action.get("Resources") or []] or [ANY_TYPE]
        for kind in types:
            for side in sides:
                by_type.setdefault(kind, {"tag": [], "untag": []})[side].append(full)
    return by_type, actions, unread


def _type_keys(document: dict) -> dict[str, set[str]]:
    return {resource.get("Name"): set(resource.get("ConditionKeys") or []) for resource in document.get("Resources")
            or []}


def _with_keys(entry: dict, actions: dict[str, dict], type_keys: set[str]) -> dict:
    keys = {}
    for action in sorted({*entry["tag"], *entry["untag"], *(a for side in (entry.get("also") or {}).values()
                                                            for a in side)}):
        listed = request_keys(actions.get(action.split(":", 1)[1]) or {}, type_keys)
        if listed:
            keys[action] = listed
    if keys:
        entry["requestKeys"] = keys
    return entry


def vendored_also(permissions: dict) -> dict[tuple[str, str, str], list[dict]]:
    """Each action the vendored source's notes say a type also needs, by namespace, type and side."""
    found: dict[tuple[str, str, str], list[dict]] = {}
    for operation in permissions["operations"]:
        for also in operation["also"]:
            found.setdefault((also["namespace"], also["type"], operation["side"]), []).append(
                {"action": also["action"],
                 "sources": [{"url": fetch_tagging_api_permissions.API_PAGE.format(operation=operation["operation"]),
                              "sentence": also["sentence"]}]})
    for (namespace, kind, side), extra in ALSO_OVERRIDES.items():
        found.setdefault((namespace, kind, side), []).append(extra)
    return found


def by_method(routes: dict, arn_formats: dict[str, dict[str, str]], documents: dict[str, dict],
              also: dict[tuple[str, str, str], list[dict]] | None = None) -> dict[str, dict]:
    """The namespaces `BY_METHOD` gives, each with the method its clients' TagResource and UntagResource routes use,
    by the path prefix naming that client's resources, checked on the namespace's tags resource, and what it also
    needs (`also`, by namespace, type and side), checked on the resource itself."""
    found = {}
    for namespace, spec in BY_METHOD.items():
        if namespace not in arn_formats:
            continue
        on = arn_formats[namespace].get(spec["type"])
        if on is None:
            raise ValueError(f"the request resources table gives {namespace} no {spec['type']} format")
        entry: dict = {"tag": [], "untag": [], "on": on, "byPath": {}, "unmeasured": True,
                       "sources": spec["sources"]}
        for prefix, client in spec["clients"].items():
            operations = dict((routes["models"].get(client) or {}).get("operations") or [])
            methods = {}
            for side, operation in (("tag", "TagResource"), ("untag", "UntagResource")):
                route = operations.get(operation)
                if not route or not route.get("method"):
                    raise ValueError(f"rest-routes.json gives {client} no {operation} route")
                methods[side] = [f"{namespace}:{route['method']}"]
            if prefix:
                entry["byPath"][prefix] = {side: actions for side, actions in methods.items()
                                           if actions != entry[side]}
            else:
                entry["tag"], entry["untag"] = methods["tag"], methods["untag"]
        extras: dict[str, list[str]] = {}
        for side in SIDES:
            for extra in (also or {}).get((namespace, ANY_TYPE, side), []):
                extras.setdefault(side, []).append(extra["action"])
                entry["sources"] = entry["sources"] + [source for source in extra["sources"]
                                                       if source not in entry["sources"]]
        if extras:
            entry["also"] = {side: sorted(set(actions_)) for side, actions_ in extras.items()}
            entry["alsoOn"] = "arn"
        document = documents.get(namespace) or {}
        actions = {action.get("Name"): action for action in document.get("Actions") or []}
        keys = {}
        for action in sorted({*entry["tag"], *entry["untag"],
                              *(a for path in entry["byPath"].values() for side in path.values() for a in side)}):
            listed = request_keys(actions.get(action.split(":", 1)[1]) or {}, _type_keys(document).get(spec["type"])
                                  or set())
            if listed:
                keys[action] = listed
        # An action it also needs is checked on the resource itself, so it takes the keys its own action lists.
        for action in sorted({a for side in extras.values() for a in side}):
            listed = request_keys(actions.get(action.split(":", 1)[1]) or {}, set())
            if listed:
                keys[action] = listed
        if keys:
            entry["requestKeys"] = dict(sorted(keys.items()))
        found[namespace] = {ANY_TYPE: _ordered(entry)}
    return found


def _ordered(entry: dict) -> dict:
    order = ("tag", "untag", "also", "alsoOn", "on", "byPath", "requestKeys", "unmeasured", "sources")
    return {key: entry[key] for key in order if key in entry and entry[key] not in ({}, None)}



# The tagging API's own namespace is no owning service: an ARN that names it is a resource of no service the API tags,
# so the file gives it no entry, and Floci refuses it under IAM enforcement rather than write it on `tag:` alone.
TAGGING_API_NAMESPACE = "tag"

def build_namespaces(documents: list[dict], arn_formats: dict[str, dict[str, str]], permissions: dict,
                     routes: dict) -> tuple[dict[str, dict[str, dict]], list[str]]:
    """Every mapped type of every namespace, and the problems that stop a sync: a tagging-only action named as neither
    side, a type with several candidates `ANY_OF` does not decide, or an override naming what the reference does not
    list."""
    by_namespace = _documents_by_namespace(documents)
    also = vendored_also(permissions)
    problems: list[str] = []
    result: dict[str, dict[str, dict]] = {}
    for namespace in sorted(arn_formats):
        if namespace in BY_METHOD or namespace == TAGGING_API_NAMESPACE:
            continue
        document = by_namespace.get(namespace)
        if document is None:
            continue
        by_type, actions, unread = candidates(namespace, document)
        problems += [f"{action} only tags, but its name reads as neither tagging nor untagging: add it to NOT_READ "
                     f"or widen the rule" for action in unread]
        type_keys = _type_keys(document)
        types = dict(arn_formats[namespace])
        entries: dict[str, dict] = {}
        for kind in sorted(set(types) | ({ANY_TYPE} if ANY_TYPE in by_type and not set(by_type) - {ANY_TYPE}
                                          else set())):
            if (namespace, kind) in NOT_TAGGABLE:
                continue
            found = by_type.get(kind)
            override = OVERRIDES.get((namespace, kind))
            if found is None and override is None:
                continue
            entry = {"tag": sorted((found or {}).get("tag", [])), "untag": sorted((found or {}).get("untag", []))}
            if override:
                for side in SIDES:
                    if side in override:
                        listed = {action for action in override[side]
                                  if (actions.get(action.split(":", 1)[1]) or {}) and _tagging_only(
                                      actions[action.split(":", 1)[1]])}
                        if listed != set(override[side]):
                            problems.append(f"OVERRIDES gives {namespace} {kind} {sorted(set(override[side]) - listed)}"
                                            f", which the reference does not mark as only tagging")
                        entry[side] = sorted(override[side])
                entry["sources"] = override["sources"]
            if not entry["tag"] and not entry["untag"]:
                continue
            if any(len(entry[side]) > 1 for side in SIDES):
                if (namespace, kind) not in ANY_OF:
                    problems.append(f"{namespace} {kind} has several candidates on a side ({entry['tag']}, "
                                    f"{entry['untag']}): decide it in ANY_OF or OVERRIDES")
                entry["unmeasured"] = True
            extras = {}
            for side in SIDES:
                for extra in also.get((namespace, kind, side), []):
                    extras.setdefault(side, []).append(extra["action"])
                    entry.setdefault("sources", [])
                    entry["sources"] = entry["sources"] + [source for source in extra["sources"]
                                                           if source not in entry["sources"]]
            if extras:
                entry["also"] = {side: sorted(set(actions_)) for side, actions_ in extras.items()}
            if kind == ANY_TYPE:
                entry["on"] = "*"
            entries[kind] = _ordered(_with_keys(entry, actions, type_keys.get(kind) or set()))
        if entries:
            result[namespace] = entries
    for namespace, entries in by_method(routes, arn_formats, by_namespace, also).items():
        result[namespace] = entries
    for (namespace, kind, side) in also:
        if kind not in (result.get(namespace) or {}):
            problems.append(f"{namespace} {kind} also needs an action on {side}, but has no entry of its own")
    stale_not_read = sorted(action for action in NOT_READ if action.split(":", 1)[0] in by_namespace
                            and action.split(":", 1)[1] not in {a.get("Name") for a in by_namespace[
                                action.split(":", 1)[0]].get("Actions") or []})
    problems += [f"NOT_READ names {action}, which the reference no longer lists" for action in stale_not_read]
    return dict(sorted(result.items())), problems


def not_taggable() -> dict[str, dict[str, dict]]:
    found: dict[str, dict[str, dict]] = {}
    for (namespace, kind), sources in sorted(NOT_TAGGABLE.items()):
        found.setdefault(namespace, {})[kind] = {"sources": sources}
    return found


def build(documents: list[dict], provenance: str, inputs: dict | None = None) -> tuple[dict, list[str]]:
    inputs = inputs or load_inputs()
    namespaces, problems = build_namespaces(documents, inputs["arnFormats"], inputs["permissions"], inputs["routes"])
    document = {
        "_source": {
            "generator": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "reference": provenance,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "inputs": [str(path.relative_to(REPO_ROOT)) for path in (REQUEST_RESOURCES, PERMISSIONS, REST_ROUTES,
                                                                       TAG_ON_CREATE)],
            "note": "Each type's tag and untag candidates, any one of which will do, the actions it also needs, every "
                    "one, and the request-tag keys each action takes. make iam-tagging-api-actions-verify checks "
                    "every entry against AWS.",
        },
        "namespaces": namespaces,
        "notTaggable": not_taggable(),
        "notRead": dict(sorted(NOT_READ.items())),
        "tagOnCreateExceptions": dict(sorted(TAG_ON_CREATE_EXCEPTIONS.items())),
    }
    return document, problems


# --------------------------------------------------------------------------- #
# Rendering and the gates
# --------------------------------------------------------------------------- #
def render(document: dict) -> str:
    """The file, each type's entry on a line of its own."""
    lines = ["{", f'  "_source": {json.dumps(document["_source"])},', '  "namespaces": {']
    namespaces = list(document["namespaces"].items())
    for index, (namespace, entries) in enumerate(namespaces):
        lines.append(f"    {json.dumps(namespace)}: {{")
        items = list(entries.items())
        for position, (kind, entry) in enumerate(items):
            comma = "," if position < len(items) - 1 else ""
            lines.append(f"      {json.dumps(kind)}: {json.dumps(entry)}{comma}")
        lines.append("    }" + ("," if index < len(namespaces) - 1 else ""))
    lines.append("  },")
    for key in ("notTaggable", "notRead", "tagOnCreateExceptions"):
        comma = "," if key != "tagOnCreateExceptions" else ""
        lines.append(f"  {json.dumps(key)}: {json.dumps(document[key])}{comma}")
    lines.append("}")
    return "\n".join(lines) + "\n"


def validate(document: dict) -> list[str]:
    """What makes the file unusable to the loader."""
    problems: list[str] = []
    if not isinstance(document, dict) or not isinstance(document.get("namespaces"), dict):
        return ["the file has no namespaces"]
    for key in ("notTaggable", "notRead", "tagOnCreateExceptions"):
        if not isinstance(document.get(key), dict):
            problems.append(f"the file has no {key}")
    for namespace, entries in document["namespaces"].items():
        if namespace == TAGGING_API_NAMESPACE:
            problems.append(f"{namespace} is the tagging API's own namespace, which owns no taggable resource")
            continue
        if not NAMESPACE_RE.match(namespace) or not isinstance(entries, dict) or not entries:
            problems.append(f"{namespace} is no namespace with types")
            continue
        for kind, entry in entries.items():
            problems += _entry_problems(namespace, kind, entry)
    for namespace, kinds in (document.get("notTaggable") or {}).items():
        for kind, entry in (kinds.items() if isinstance(kinds, dict) else []):
            if not isinstance(entry, dict) or not entry.get("sources"):
                problems.append(f"notTaggable {namespace} {kind} gives no source")
    return problems


def _actions_of(value: object) -> bool:
    return isinstance(value, list) and all(isinstance(a, str) and ACTION_RE.match(a) for a in value)


def _entry_problems(namespace: str, kind: str, entry: object) -> list[str]:
    where = f"{namespace} {kind}"
    if not isinstance(entry, dict) or set(entry) - ENTRY_KEYS:
        return [f"{where} is no entry of {sorted(ENTRY_KEYS)}"]
    problems = []
    for side in SIDES:
        if not _actions_of(entry.get(side)):
            problems.append(f"{where} gives no list of actions to {side}")
    if not entry.get("tag") and not entry.get("untag"):
        problems.append(f"{where} gives neither side an action")
    also = entry.get("also", {})
    if not isinstance(also, dict) or set(also) - set(SIDES) or not all(_actions_of(v) and v for v in also.values()):
        problems.append(f"{where} gives no actions by side as also")
    keys = entry.get("requestKeys", {})
    if not isinstance(keys, dict) or not all(ACTION_RE.match(action) and isinstance(listed, list) and listed
                                             and set(listed) <= set(REQUEST_TAG_KEYS)
                                             for action, listed in keys.items()):
        problems.append(f"{where} gives request keys other than {list(REQUEST_TAG_KEYS)}")
    if "on" in entry and not (entry["on"] == "*" or isinstance(entry["on"], str) and entry["on"].startswith("arn:")):
        problems.append(f"{where} is checked on neither * nor an ARN format")
    if "alsoOn" in entry and (entry["alsoOn"] != "arn" or not entry.get("also")):
        problems.append(f"{where} checks its also on something other than arn, or has no also")
    by_path = entry.get("byPath", {})
    if not isinstance(by_path, dict) or not all(isinstance(prefix, str) and prefix.startswith("/")
                                                and isinstance(sides, dict) and sides
                                                and set(sides) <= set(SIDES)
                                                and all(_actions_of(v) and v for v in sides.values())
                                                for prefix, sides in by_path.items()):
        problems.append(f"{where} gives no actions by side for each path prefix")
    if "unmeasured" in entry and entry["unmeasured"] is not True:
        problems.append(f"{where} is unmeasured only as true")
    if "sources" in entry and not (isinstance(entry["sources"], list) and all(
            isinstance(source, dict) and set(source) == {"url", "sentence"} for source in entry["sources"])):
        problems.append(f"{where} gives sources other than a URL and a sentence each")
    if any(len(entry.get(side) or []) > 1 for side in SIDES) and entry.get("unmeasured") is not True:
        problems.append(f"{where} has several candidates on a side but is not marked unmeasured")
    return problems


def load_inputs() -> dict:
    """The vendored files the file is derived from and checked against, by name."""
    return {"arnFormats": json.loads(REQUEST_RESOURCES.read_text(encoding="utf-8"))["arnFormats"],
            "permissions": json.loads(PERMISSIONS.read_text(encoding="utf-8")),
            "routes": json.loads(REST_ROUTES.read_text(encoding="utf-8")),
            "tagOnCreate": json.loads(TAG_ON_CREATE.read_text(encoding="utf-8"))}


def derive(document: dict, inputs: dict | None = None) -> list[str]:
    """What the file takes from this script, the vendored source and the vendored tables (`inputs`, `load_inputs`),
    and is no longer what they give; and the cross-checks with the vendored source's examples and the tag-on-create
    table."""
    problems = []
    inputs = inputs or load_inputs()
    arn_formats, permissions, routes = inputs["arnFormats"], inputs["permissions"], inputs["routes"]
    namespaces = document["namespaces"]
    for namespace, entries in namespaces.items():
        for kind in entries:
            if kind != ANY_TYPE and kind not in arn_formats.get(namespace, {}):
                problems.append(f"{namespace} {kind} is no type the request resources table gives: run make "
                                f"iam-tagging-api-actions-sync")
    if document.get("notTaggable") != not_taggable():
        problems.append("notTaggable is not what NOT_TAGGABLE gives")
    if document.get("notRead") != dict(sorted(NOT_READ.items())):
        problems.append("notRead is not what NOT_READ gives")
    if document.get("tagOnCreateExceptions") != dict(sorted(TAG_ON_CREATE_EXCEPTIONS.items())):
        problems.append("tagOnCreateExceptions is not what TAG_ON_CREATE_EXCEPTIONS gives")
    for namespace, entries in by_method(routes, arn_formats, {}, vendored_also(permissions)).items():
        held = {kind: {key: value for key, value in entry.items() if key != "requestKeys"}
                for kind, entry in (namespaces.get(namespace) or {}).items()}
        given = {kind: {key: value for key, value in entry.items() if key != "requestKeys"}
                 for kind, entry in entries.items()}
        if held != given:
            problems.append(f"{namespace} is not what BY_METHOD and rest-routes.json give")
    for (namespace, kind), override in OVERRIDES.items():
        entry = (namespaces.get(namespace) or {}).get(kind)
        if entry is None:
            problems.append(f"OVERRIDES gives {namespace} {kind}, which the file does not")
            continue
        for side in SIDES:
            if side in override and entry.get(side) != sorted(override[side]):
                problems.append(f"{namespace} {kind} {side} is not what OVERRIDES gives")
    for (namespace, kind, side), extras in vendored_also(permissions).items():
        entry = (namespaces.get(namespace) or {}).get(kind) or {}
        wanted = sorted({extra["action"] for extra in extras})
        if sorted((entry.get("also") or {}).get(side, [])) != wanted:
            problems.append(f"{namespace} {kind} does not also need {wanted} on {side}, as the vendored source and "
                            f"ALSO_OVERRIDES give")
    for namespace, entries in namespaces.items():
        for kind, entry in entries.items():
            for side, extra in (entry.get("also") or {}).items():
                if (namespace, kind, side) not in vendored_also(permissions):
                    problems.append(f"{namespace} {kind} also needs {extra} on {side}, which no source gives")
            if any(len(entry.get(s) or []) > 1 for s in SIDES) and (namespace, kind) not in ANY_OF \
                    and namespace not in BY_METHOD:
                problems.append(f"{namespace} {kind} has several candidates on a side, which ANY_OF does not decide")
    for operation in permissions["operations"]:
        example = operation["example"]
        needed = example["permissions"][1]
        entry = (namespaces.get(example["namespace"]) or {}).get(example["type"]) or {}
        if needed not in entry.get(operation["side"], []):
            problems.append(f"{example['namespace']} {example['type']} does not give {needed} to "
                            f"{operation['side']}, which the {operation['operation']} page's example needs")
    problems += tag_on_create_problems(namespaces, inputs["tagOnCreate"], arn_formats)
    return problems


def tag_on_create_problems(namespaces: dict[str, dict[str, dict]], table: dict,
                           formatted: dict[str, dict[str, str]]) -> list[str]:
    """A tagging action the tag-on-create table gives a namespace the request resources table gives ARN formats for
    (`formatted`) that is no tag candidate of it here, unless excepted or not read. A namespace with no ARN formats is
    not mapped at all, so every ARN of it is refused."""
    given: dict[str, set[str]] = {}
    for operation, entry in table["operations"].items():
        for action in entry.get("tagging", []):
            given.setdefault(operation.split(":", 1)[0], set()).add(action)
    problems = []
    for namespace, actions in sorted(given.items()):
        if namespace not in formatted:
            continue
        held = {action for entry in (namespaces.get(namespace) or {}).values()
                for action in [*entry.get("tag", []), *(a for path in (entry.get("byPath") or {}).values()
                                                         for a in path.get("tag", []))]}
        missing = sorted(actions - held - set(TAG_ON_CREATE_EXCEPTIONS) - set(NOT_READ))
        if missing:
            problems.append(f"iam-tag-on-create.json gives {namespace} {missing}, which are none of its tag "
                            f"candidates here: add them to TAG_ON_CREATE_EXCEPTIONS with why, or fix the rule")
    return problems


def _page_text(page: str) -> str:
    """A page as text, spaces collapsed and none left before a stop or a comma a link ended at."""
    collapsed = re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", page))).strip()
    return re.sub(r" ([.,:])", r"\1", collapsed)


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read().decode("utf-8")


def all_sources(document: dict) -> list[dict]:
    found = []
    for entries in document["namespaces"].values():
        for entry in entries.values():
            found += entry.get("sources") or []
    for kinds in document["notTaggable"].values():
        for entry in kinds.values():
            found += entry.get("sources") or []
    unique = []
    for source in found:
        if source not in unique:
            unique.append(source)
    return unique


def source_problems(document: dict, fetch=fetch_url) -> list[str]:
    """A quoted sentence its page no longer carries."""
    pages: dict[str, str] = {}
    problems = []
    for source in all_sources(document):
        if source["url"] not in pages:
            pages[source["url"]] = _page_text(fetch(source["url"]))
        if source["sentence"] not in pages[source["url"]]:
            problems.append(f"{source['url']} no longer says '{source['sentence']}'")
    return problems


def verify_against(vendored: dict, upstream: dict) -> tuple[list[str], list[str]]:
    """What the file gives and the reference does not, and the types the reference has given actions since."""
    untrue, added = [], []
    for namespace, entries in vendored["namespaces"].items():
        for kind, entry in entries.items():
            actual = (upstream["namespaces"].get(namespace) or {}).get(kind)
            if actual != entry:
                untrue.append(f"AWS gives {namespace} {kind} {actual}, not {entry}")
    for namespace, entries in upstream["namespaces"].items():
        for kind in entries:
            if kind not in (vendored["namespaces"].get(namespace) or {}):
                added.append(f"{namespace} {kind}")
    return untrue, added


def _shown(path: Path) -> Path:
    try:
        return path.resolve().relative_to(REPO_ROOT)
    except ValueError:
        return path


def _counted(document: dict) -> str:
    types = sum(len(entries) for entries in document["namespaces"].values())
    return f"{types} types over {len(document['namespaces'])} namespaces"


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--check", action="store_true", help="offline: what the file derives from vendored inputs")
    parser.add_argument("--verify", action="store_true", help="online: every entry matches AWS")
    parser.add_argument("--source-dir", type=Path, default=None,
                        help="read saved <service>.json reference files instead of fetching them")
    parser.add_argument("--output", type=Path, default=OUTPUT, help=argparse.SUPPRESS)
    args = parser.parse_args(argv)

    if args.check or args.verify:
        if not args.output.exists():
            print(f"error: {args.output} does not exist", file=sys.stderr)
            return 1
        document = json.loads(args.output.read_text(encoding="utf-8"))
        problems = validate(document)
        if not problems:
            problems = derive(document)
        for problem in problems:
            print(f"error: {problem}", file=sys.stderr)
        if problems:
            return 1
        if args.check:
            print(f"{_shown(args.output)} is well-formed and matches its vendored inputs ({_counted(document)})")
            return 0
        try:
            documents, provenance = fetch_references(args.source_dir)
            upstream, build_problems = build(documents, provenance)
            sources = [] if args.source_dir is not None else source_problems(document)
            if args.source_dir is None:
                stale = fetch_tagging_api_permissions.stale(json.loads(PERMISSIONS.read_text(encoding="utf-8")),
                                                            *fetch_tagging_api_permissions.fetch_all())
                if stale:
                    sources.append(f"{_shown(PERMISSIONS)} no longer says what its pages do: run "
                                   f"tools/aws/fetch_tagging_api_permissions.py")
        except (OSError, ValueError) as e:
            print(f"error: could not read the Service Reference or a quoted page ({e})", file=sys.stderr)
            return 2
        untrue, added = verify_against(document, upstream)
        untrue += build_problems + sources
        for claim in untrue:
            print(f"error: {claim}", file=sys.stderr)
        if untrue:
            print(f"error: {len(untrue)} vendored entr(y/ies) do not hold upstream.", file=sys.stderr)
            return 1
        if added:
            print(f"{_shown(args.output)}: every entry verified. AWS has since given {len(added)} more types tagging "
                  f"actions, so the file is incomplete but not wrong (run without --verify to refresh): "
                  f"{', '.join(added[:10])}{'...' if len(added) > 10 else ''}")
        else:
            print(f"{_shown(args.output)}: every entry verified against {provenance} ({_counted(document)}).")
        return 0

    try:
        documents, provenance = fetch_references(args.source_dir)
        document, problems = build(documents, provenance)
    except (OSError, ValueError) as e:
        print(f"error: {e}", file=sys.stderr)
        return 2
    problems += validate(document) or derive(document)
    for problem in problems:
        print(f"error: {problem}", file=sys.stderr)
    if problems:
        return 1
    args.output.write_text(render(document), encoding="utf-8")
    print(f"wrote {_shown(args.output)} ({_counted(document)}, from {provenance})")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
