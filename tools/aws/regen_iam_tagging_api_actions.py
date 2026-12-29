#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/iam-tagging-api-actions.json from AWS's Service Reference.

The Resource Groups Tagging API's TagResources and UntagResources need, beside their own `tag:` permission, the tagging
permission of the service that owns each resource: "In addition to the tag:TagResources permission required by this
operation, you must also have the tagging permission defined by the service that created the resource"
(tools/aws/sources/tagging-api-permissions.json, which tools/aws/fetch_tagging_api_permissions.py copies from the API
reference's pages). The Service Reference lists only `tag:TagResources` for the operation, so that permission is not
in the authorized-actions table: this file gives it, for each resource type of each namespace Floci serves
(`served_namespaces`) that the request resources table gives ARN formats for (`arnFormats` in
src/main/resources/aws/iam-request-resources.json), keyed by the ARN's service segment and the type whose
format the ARN fits, as Floci reads `aws:ResourceTag` from it.

A type's candidates are the actions the Service Reference marks as only tagging (`IsTaggingOnly`) and lists for the
type, each on the side its description in the Service Authorization Reference gives
(tools/aws/sources/service-authorization-tagging-actions.json, which tools/aws/fetch_service_authorization_tagging.py
copies): `tag` where the verbs it starts with add tags ("Grants permission to add or update the specified tags"),
`untag` where they remove them ("Grants permission to remove one or more tags"), both for "add, edit, or delete". A
description read as neither stops the sync, and so does an action whose name reads otherwise than its description, a
name read as tag when it starts with Tag, Add, Create, Put or Change, and as untag when it starts with Untag, Remove,
Delete or Change, in any case: the name is a second reading that catches a misread description.

What the Service Reference does not decide comes from AWS's pages (tools/aws/sources/tagging-api-exceptions.json,
which tools/aws/fetch_tagging_api_exceptions.py copies), each a record of one kind: the tagging-only actions read as
neither side (`notRead`), an action the reference lists for a type it does not tag (`notCandidate`) and one that tags
a type beside those it marks (`candidate`), the actions a page says each tag or untag a type (`anyOf`), an action a type
also needs (`also`), and a type the service does not tag (`notTaggable`).

Each side is a list of candidates any one of which will do: each is an action that, on its own, lets the caller tag
that resource through the service's own API, so allowing any one of them never lets the tagging API reach further than
the service's API does. A type with several candidates on a side must have every one of them named by an `anyOf`
record, so a type that gains a candidate is decided rather than widened unseen. `also` lists the actions a type needs
on top, every one of them, from the vendored sources' notes ("to tag an Amazon S3 bucket, you must also have the
s3:GetBucketTagging permission") and `also` records, and `UNMEASURED_ALSO`, which no page gives. `requestKeys` gives
each action the request-tag keys the reference lists for it, for its row of the type or for the type
(`aws:RequestTag/${TagKey}`, `aws:TagKeys`), which Floci gives that action alone: the tags of a TagResources request,
and the keys an UntagResources request removes as `aws:TagKeys`.

A namespace whose tagging actions name no resource type at all, as Cloud Map's do, has them under the type `*`, checked
on `*` (`on`) for every ARN of the namespace, as the reference's actions are. A namespace whose ARN formats give one
resource named by a URL-encoded ARN (`${UrlEncodedResourceARN}`), API Gateway's `/tags/<URL-encoded ARN>`, authorizes
its tagging by HTTP method on that resource, with the method of each client's own TagResource and UntagResource route in
src/main/resources/aws/rest-routes.json, where HTTP and WebSocket APIs, named `/apis/<id>`, are the apigatewayv2
client's (`OTHER_CLIENTS`). `notTaggable` lists the types the tagging API does not tag: those a `notTaggable` record
names, and those whose every tagging-only action read is a data-plane action (`IsDataPlane`: S3's objects, tagged with
PutObjectTagging), each with what decides it. Floci answers one with InternalServiceException, which FailureInfo gives
for "the resource type in the request is not supported". `tagOnCreateExceptions` lists the tagging actions
iam-tag-on-create.json gives a namespace that are none of its tag candidates here, each with why: it tags only types
the tagging API does not tag, or the reference lists it with no resource type in a namespace whose actions name types.

A type of a namespace the file does not give, or one whose needed side is empty, has no known permission: Floci refuses
it under IAM enforcement rather than fall back to the `tag:` permission alone.

The Service Reference is live rather than a pinned dependency, so the gates split as the other IAM tables' do:

- `--check` is offline. The file must be well-formed; every type must still be one the request resources table gives;
  what the file takes from the vendored sources and rest-routes.json (`also`, the `notTaggable` records, each record's
  candidates, the method namespace) must be what they give now; every described action's description and name must
  read alike; every candidate must be one its description or a `candidate` record gives that side; every entry's
  `requestKeys` must be, in full, what the request-tag keys the descriptions file vendors for its actions and its type
  give (`request_key_problems`); the vendored source's examples must hold (EC2's instance needs `ec2:CreateTags` and
  `ec2:DeleteTags`, CloudWatch's alarm `cloudwatch:TagResource`); and every tagging action iam-tag-on-create.json gives
  a namespace must be one of the namespace's tag candidates here, but those the file's `tagOnCreateExceptions` names.
- `--verify` is online and stdlib-only. Every entry, `notTaggable` and `tagOnCreateExceptions` must be what the
  reference gives now with the vendored sources, and the tagging API permissions source must still say what its pages
  do; the other two sources are verified by their own fetchers. A type AWS has given tagging actions since is reported
  without failing: until the next sync it is refused, which is where it was before.

Run from anywhere in the repo:
    python3 tools/aws/regen_iam_tagging_api_actions.py           # rewrite the vendored file in place
    python3 tools/aws/regen_iam_tagging_api_actions.py --check   # offline
    python3 tools/aws/regen_iam_tagging_api_actions.py --verify  # online
    python3 tools/aws/regen_iam_tagging_api_actions.py --source-dir <dir>  # read saved <svc>.json files
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path
from typing import Callable

import fetch_service_authorization_tagging
import fetch_tagging_api_exceptions
import fetch_tagging_api_permissions
import http_fetch
from regen_iam_authorized_actions import fetch_references
from served_namespaces import served_namespaces

REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/aws/iam-tagging-api-actions.json"
REQUEST_RESOURCES = REPO_ROOT / "src/main/resources/aws/iam-request-resources.json"
TAG_ON_CREATE = REPO_ROOT / "src/main/resources/aws/iam-tag-on-create.json"
REST_ROUTES = REPO_ROOT / "src/main/resources/aws/rest-routes.json"
PERMISSIONS = fetch_tagging_api_permissions.OUTPUT
DESCRIPTIONS = fetch_service_authorization_tagging.OUTPUT
EXCEPTIONS = fetch_tagging_api_exceptions.OUTPUT

TAG_RE = re.compile(r"^(tag|add|create|put|change)", re.IGNORECASE)
UNTAG_RE = re.compile(r"^(untag|remove|delete|change)", re.IGNORECASE)
# The verbs a description starts with, after "Grants permission to" and any "use <something> to" (S3's "use the
# tagging subresource to remove") or "call <operation> API to" (Performance Insights' "call UntagResource API to untag"),
# joined by commas, "or" and "and".
GRANTS_RE = re.compile(r"^(?:Grants|Controls) permissions? to (?:use [^,]+? to |call \w+ API to )?"
                       r"(?P<verbs>[A-Za-z]+(?:(?:, or |, | or | and )[A-Za-z]+)*) ")
VERB_SEPARATOR_RE = re.compile(r", or |, | or | and ")
TAG_VERBS = frozenset({"add", "apply", "assign", "associate", "attach", "create", "edit", "overwrite", "overwrites",
                       "put", "replace", "set", "tag", "update"})
UNTAG_VERBS = frozenset({"delete", "disassociate", "remove", "untag"})
REQUEST_TAG_KEYS = fetch_service_authorization_tagging.REQUEST_TAG_KEYS
ACTION_RE = re.compile(r"^[a-z0-9-]+:[A-Za-z0-9]+$")
NAMESPACE_RE = re.compile(r"^[a-z0-9-]+$")
SIDES = ("tag", "untag")
ANY_TYPE = "*"
URL_ENCODED_ARN = "${UrlEncodedResourceARN}"
ENTRY_KEYS = {"tag", "untag", "requestKeys", "also", "alsoOn", "on", "byPath"}

# What a type also needs that no page gives, kept until an AWS capture measures it: UntagResources on a bucket without
# s3:GetBucketTagging. Kept as the stricter reading until measured; AWS documents s3:GetBucketTagging for tagging a
# bucket, not for untagging.
UNMEASURED_ALSO: dict[tuple[str, str, str], str] = {("s3", "bucket", "untag"): "s3:GetBucketTagging"}

# The clients of a namespace authorized by method beside its own, by the path prefix naming their resources, which no
# vendored source gives: the Service Authorization Reference's "Amazon API Gateway Management V2" page
# (list_apigatewayv2) gives the formats of HTTP and WebSocket APIs as /apis/${ApiId}, and the generation checks that
# rest-routes.json gives the prefix to the client's routes alone (`client_prefixes`).
OTHER_CLIENTS: dict[str, dict[str, str]] = {"apigateway": {"/apis/": "apigatewayv2"}}


# --------------------------------------------------------------------------- #
# Reading the descriptions and the exceptions
# --------------------------------------------------------------------------- #
def _tagging_only(action: dict) -> bool:
    return bool(((action.get("Annotations") or {}).get("Properties") or {}).get("IsTaggingOnly"))


def _data_plane(action: dict) -> bool:
    return bool(((action.get("Annotations") or {}).get("Properties") or {}).get("IsDataPlane"))


def side_of(name: str) -> tuple[str, ...]:
    """The sides an action of this name reads as, both for a Change action: the second reading of a description."""
    return tuple(side for side, pattern in (("tag", TAG_RE), ("untag", UNTAG_RE)) if pattern.match(name))


def side_of_description(description: str) -> tuple[str, ...]:
    """The sides the verbs a description starts with give, both where some add tags and some remove them; none where it
    starts otherwise or with a verb read as neither."""
    found = GRANTS_RE.match(description)
    if found is None:
        return ()
    verbs = set(VERB_SEPARATOR_RE.split(found.group("verbs").lower()))
    if verbs - TAG_VERBS - UNTAG_VERBS:
        return ()
    return tuple(side for side, known in (("tag", TAG_VERBS), ("untag", UNTAG_VERBS)) if verbs & known)


def exceptions_of(vendored: dict) -> dict[str, list[dict]]:
    """The vendored exceptions' records by kind."""
    found: dict[str, list[dict]] = {kind: [] for kind in fetch_tagging_api_exceptions.KINDS}
    for record in vendored["exceptions"]:
        found[record["kind"]].append(record)
    return found


def not_read(exceptions: dict[str, list[dict]]) -> set[str]:
    return {action for record in exceptions["notRead"] for action in record["actions"]}


def described_sides(descriptions: dict, unread: set[str]) -> tuple[dict[str, tuple[str, ...]], list[str]]:
    """Each described action's sides, not-read ones aside, and the problems that stop a sync: a description read as
    neither side, descriptions of one action giving different sides, or a name reading otherwise than its
    description."""
    readings: dict[str, set[tuple[str, ...]]] = {}
    problems = []
    for record in descriptions["actions"]:
        action = record["action"]
        if action in unread:
            continue
        sides = side_of_description(record["description"])
        if not sides:
            problems.append(f"{action} only tags, but its description on {record['page']} ('{record['description']}') "
                            f"reads as neither tagging nor untagging: name it notRead or widen the verbs read")
        readings.setdefault(action, set()).add(sides)
    found = {}
    for action, read in sorted(readings.items()):
        read.discard(())
        if len(read) > 1:
            problems.append(f"{action}'s descriptions read as different sides ({sorted(read)})")
            continue
        if read:
            sides = next(iter(read))
            named = side_of(action.split(":", 1)[1])
            if named != sides:
                problems.append(f"{action}'s description reads as {list(sides)}, but its name as {list(named)}: "
                                f"check the description, then the verbs read or the name rule")
            found[action] = sides
    return found, problems


# --------------------------------------------------------------------------- #
# Reading the Service Reference
# --------------------------------------------------------------------------- #
def _documents_by_namespace(documents: list[dict]) -> dict[str, dict]:
    found = {}
    for document in documents:
        namespace = document.get("Name")
        if isinstance(namespace, str) and NAMESPACE_RE.match(namespace):
            found[namespace] = document
    return found


def entry_request_keys(entry: dict, type_keys: set[str], action_keys: Callable[[str], set[str]],
                       by_method: bool = False) -> dict[str, list[str]]:
    """Each action of an entry with the request-tag keys Floci gives it (`requestKeys`): those the reference lists for
    the action and its row of the type (`action_keys`) or for the entry's type (`type_keys`), but for an action a
    namespace authorized by method also needs, which is checked on the resource itself and takes its own action's
    alone. The sync reads the keys from the reference and the offline check from the vendored descriptions'
    `requestKeys`, both through here."""
    sided = {*entry["tag"], *entry["untag"], *(action for path in (entry.get("byPath") or {}).values()
                                               for side in path.values() for action in side)}
    also = {action for side in (entry.get("also") or {}).values() for action in side}
    keys = {}
    for action in sorted(sided | also):
        given = action_keys(action) | (type_keys if action in sided or not by_method else set())
        listed = [key for key in REQUEST_TAG_KEYS if key in given]
        if listed:
            keys[action] = listed
    return keys


def _reference_keys(actions: dict[str, dict], kind: str) -> Callable[[str], set[str]]:
    """The condition keys the reference lists for an action of the namespace whose actions by name are `actions`, for
    the action itself or in its row of the type `kind`."""
    def listed(action: str) -> set[str]:
        found = actions.get(action.split(":", 1)[1]) or {}
        rows = [found.get("ActionConditionKeys"), *(row.get("ConditionKeys") for row in found.get("Resources") or []
                                                     if row.get("Name") == kind)]
        return {key for keys in rows for key in keys or []}
    return listed


def candidates(namespace: str, document: dict, sides: dict[str, tuple[str, ...]], described: set[str],
               unread: set[str]) -> tuple[dict[str, dict[str, list[str]]], dict[str, dict], list[str]]:
    """Each type's tag and untag candidates by the sides their descriptions give, the reference's actions by name, and
    the tagging-only actions no description is vendored for."""
    actions = {action.get("Name"): action for action in document.get("Actions") or []}
    by_type: dict[str, dict[str, list[str]]] = {}
    undescribed = []
    for name, action in sorted(actions.items(), key=lambda item: str(item[0])):
        if not isinstance(name, str) or not _tagging_only(action):
            continue
        full = f"{namespace}:{name}"
        if full in unread:
            continue
        if full not in sides:
            if full not in described:
                undescribed.append(full)
            continue
        types = [resource.get("Name") for resource in action.get("Resources") or []] or [ANY_TYPE]
        for kind in types:
            for side in sides[full]:
                by_type.setdefault(kind, {"tag": [], "untag": []})[side].append(full)
    return by_type, actions, undescribed


def data_plane_types(namespace: str, document: dict, unread: set[str]) -> dict[str, list[str]]:
    """The types whose every tagging-only action, not-read ones aside, is a data-plane action, each with them."""
    listed: dict[str, list[tuple[str, bool]]] = {}
    for action in document.get("Actions") or []:
        full = f"{namespace}:{action.get('Name')}"
        if not _tagging_only(action) or full in unread:
            continue
        for resource in action.get("Resources") or []:
            listed.setdefault(resource.get("Name"), []).append((full, _data_plane(action)))
    return {kind: sorted(name for name, _ in actions) for kind, actions in sorted(listed.items())
            if all(plane for _, plane in actions)}


def _type_keys(document: dict) -> dict[str, set[str]]:
    return {resource.get("Name"): set(resource.get("ConditionKeys") or []) for resource in document.get("Resources")
            or []}


def _with_keys(entry: dict, actions: dict[str, dict], kind: str, type_keys: set[str]) -> dict:
    keys = entry_request_keys(entry, type_keys, _reference_keys(actions, kind))
    if keys:
        entry["requestKeys"] = keys
    return entry


def vendored_also(permissions: dict, exceptions: dict[str, list[dict]]) -> dict[tuple[str, str, str], list[str]]:
    """Each action a type also needs, by namespace, type and side: those the vendored source's notes give, those the
    `also` records give, and `UNMEASURED_ALSO`."""
    found: dict[tuple[str, str, str], list[str]] = {}
    for operation in permissions["operations"]:
        for also in operation["also"]:
            found.setdefault((also["namespace"], also["type"], operation["side"]), []).append(also["action"])
    for record in exceptions["also"]:
        for side in record["sides"]:
            found.setdefault((record["namespace"], record["type"], side), []).append(record["action"])
    for (namespace, kind, side), action in UNMEASURED_ALSO.items():
        found.setdefault((namespace, kind, side), []).append(action)
    return found


def method_types(arn_formats: dict[str, dict[str, str]]) -> dict[str, str]:
    """Each namespace whose ARN formats give one resource named by a URL-encoded ARN, with that resource's type: a
    namespace that authorizes tagging on it by HTTP method."""
    found = {}
    for namespace, formats in sorted(arn_formats.items()):
        encoded = sorted(kind for kind, form in formats.items() if URL_ENCODED_ARN in form)
        if len(encoded) > 1:
            raise ValueError(f"the request resources table gives {namespace} several types named by a URL-encoded ARN "
                             f"({encoded}), so which one it authorizes tagging on is not known")
        if encoded:
            found[namespace] = encoded[0]
    return found


def _operations(routes: dict, client: str) -> dict[str, dict]:
    return dict((routes["models"].get(client) or {}).get("operations") or [])


def client_prefixes(routes: dict, client: str, other: str) -> set[str]:
    """The first path segments, as `/<segment>/`, that the routes of `client` use and those of `other` do not, the
    segment every route of a client starts with, its version (apigatewayv2's `/v2`), aside."""
    def segments(name: str) -> set[str]:
        paths = [[part for part in route["requestUri"].split("?")[0].split("/") if part]
                 for route in _operations(routes, name).values()]
        if paths and all(len(path) > 1 for path in paths) and len({path[0] for path in paths}) == 1:
            paths = [path[1:] for path in paths]
        return {path[0] for path in paths if path}
    return {f"/{segment}/" for segment in segments(client) - segments(other)}


def _authorizing(document: dict, operation: str) -> set[str]:
    return {f"{action.get('Service')}:{action.get('Name')}" for listed in document.get("Operations") or []
            if listed.get("Name") == operation for action in listed.get("AuthorizedActions") or []}


def _clients(document: dict, operation: str) -> set[str]:
    return {sdk.get("Name") for listed in document.get("Operations") or [] if listed.get("Name") == operation
            for sdk in listed.get("SDK") or []}


def by_method(routes: dict, arn_formats: dict[str, dict[str, str]], documents: dict[str, dict],
              also: dict[tuple[str, str, str], list[str]]) -> tuple[dict[str, dict], list[str]]:
    """The namespaces authorized by method (`method_types`), each with the method its clients' TagResource and
    UntagResource routes use, by the path prefix naming that client's resources, checked on the namespace's resource
    named by a URL-encoded ARN, and what it also needs (`also`, by namespace, type and side), checked on the resource
    itself; and the problems with them: a prefix the routes do not give its client alone, or, where `documents` hold
    the namespace, clients or an also the reference's TagResource and UntagResource do not list."""
    found, problems = {}, []
    for namespace, kind in method_types(arn_formats).items():
        clients = {"": namespace, **OTHER_CLIENTS.get(namespace, {})}
        entry: dict = {"tag": [], "untag": [], "on": arn_formats[namespace][kind], "byPath": {}}
        for prefix, client in clients.items():
            operations = _operations(routes, client)
            methods = {}
            for side, operation in (("tag", "TagResource"), ("untag", "UntagResource")):
                route = operations.get(operation)
                if not route or not route.get("method"):
                    raise ValueError(f"rest-routes.json gives {client} no {operation} route")
                methods[side] = [f"{namespace}:{route['method']}"]
            if prefix:
                if prefix not in client_prefixes(routes, client, namespace):
                    problems.append(f"rest-routes.json gives {prefix} to other routes than {client}'s, so it does not "
                                    f"name {client}'s resources: fix OTHER_CLIENTS")
                entry["byPath"][prefix] = {side: actions for side, actions in methods.items()
                                           if actions != entry[side]}
            else:
                entry["tag"], entry["untag"] = methods["tag"], methods["untag"]
        extras = {side: sorted(set(also[(namespace, ANY_TYPE, side)])) for side in SIDES
                  if also.get((namespace, ANY_TYPE, side))}
        if extras:
            entry["also"] = extras
            entry["alsoOn"] = "arn"
        document = documents.get(namespace)
        if document is not None:
            listed = _clients(document, "TagResource")
            if listed != set(clients.values()):
                problems.append(f"the reference lists {namespace}'s TagResource for the clients {sorted(listed)}, not "
                                f"{sorted(set(clients.values()))}, which it is read for")
            for action in sorted({a for side in extras.values() for a in side}):
                if not all(action in _authorizing(document, operation) for operation in ("TagResource",
                                                                                         "UntagResource")):
                    problems.append(f"{namespace} also needs {action}, which the reference does not list for both its "
                                    f"TagResource and its UntagResource")
        actions = {action.get("Name"): action for action in (document or {}).get("Actions") or []}
        # An action it also needs is checked on the resource itself, so it takes the keys its own action lists.
        keys = entry_request_keys(entry, _type_keys(document or {}).get(kind) or set(),
                                  _reference_keys(actions, ANY_TYPE), by_method=True)
        if keys:
            entry["requestKeys"] = keys
        found[namespace] = {ANY_TYPE: _ordered(entry)}
    return found, problems


def _ordered(entry: dict) -> dict:
    order = ("tag", "untag", "also", "alsoOn", "on", "byPath", "requestKeys")
    return {key: entry[key] for key in order if key in entry and entry[key] not in ({}, None)}


def _by_type_side(records: list[dict]) -> dict[tuple[str, str, str], list[dict]]:
    found: dict[tuple[str, str, str], list[dict]] = {}
    for record in records:
        found.setdefault((record["namespace"], record["type"], record["side"]), []).append(record)
    return found


def any_of(exceptions: dict[str, list[dict]]) -> dict[tuple[str, str], set[str]]:
    """The actions the `anyOf` records say each tag or untag a type, by namespace and type."""
    found: dict[tuple[str, str], set[str]] = {}
    for record in exceptions["anyOf"]:
        found.setdefault((record["namespace"], record["type"]), set()).update(record["actions"])
    return found


def build_namespaces(documents: list[dict], inputs: dict) -> tuple[dict[str, dict[str, dict]], dict, list[str]]:
    """Every mapped type of every namespace, the types the tagging API does not tag, and the problems that stop a
    sync."""
    arn_formats, exceptions = inputs["arnFormats"], exceptions_of(inputs["exceptions"])
    by_namespace = _documents_by_namespace(documents)
    unread = not_read(exceptions)
    sides, problems = described_sides(inputs["descriptions"], unread)
    described = {record["action"] for record in inputs["descriptions"]["actions"]}
    also = vendored_also(inputs["permissions"], exceptions)
    removed, added, decided = (_by_type_side(exceptions["notCandidate"]), _by_type_side(exceptions["candidate"]),
                               any_of(exceptions))
    untaggable = not_taggable(documents, arn_formats, exceptions)
    methods = method_types(arn_formats)
    # The tagging API's own namespace is no owning service: an ARN that names it is a resource of no service the API
    # tags, so the file gives it no entry, and Floci refuses it under IAM enforcement rather than write it on the
    # tagging API's own permission alone.
    own = fetch_tagging_api_permissions.own_namespace(inputs["permissions"])
    result: dict[str, dict[str, dict]] = {}
    for namespace in sorted(arn_formats):
        if namespace in methods or namespace == own:
            continue
        document = by_namespace.get(namespace)
        if document is None:
            continue
        by_type, actions, undescribed = candidates(namespace, document, sides, described, unread)
        problems += [f"{action} only tags, but no description of it is vendored: run "
                     f"tools/aws/fetch_service_authorization_tagging.py" for action in undescribed]
        type_keys = _type_keys(document)
        entries: dict[str, dict] = {}
        for kind in sorted(set(arn_formats[namespace]) | ({ANY_TYPE} if ANY_TYPE in by_type
                                                          and not set(by_type) - {ANY_TYPE} else set())):
            if kind in untaggable.get(namespace, {}):
                continue
            found = by_type.get(kind) or {"tag": [], "untag": []}
            entry = {"tag": list(found["tag"]), "untag": list(found["untag"])}
            for side in SIDES:
                for record in removed.get((namespace, kind, side), []):
                    if record["action"] not in entry[side] or record["instead"] not in entry[side]:
                        problems.append(f"{record['url']} says {record['action']} is no {side} candidate of "
                                        f"{namespace} {kind}, {record['instead']} being one, but the reference gives "
                                        f"{entry[side]}")
                    entry[side] = [action for action in entry[side] if action != record["action"]]
                for record in added.get((namespace, kind, side), []):
                    action = actions.get(record["action"].split(":", 1)[1]) or {}
                    if not _tagging_only(action) or kind not in [r.get("Name") for r in action.get("Resources") or []]:
                        problems.append(f"{record['url']} makes {record['action']} a {side} candidate of {namespace} "
                                        f"{kind}, which the reference does not list as only tagging for it")
                    if record["action"] not in _authorizing(document, record["operation"]):
                        problems.append(f"{record['url']} says {record['operation']} needs {record['action']}, which "
                                        f"the reference does not list for it")
                    entry[side] = sorted({*entry[side], record["action"]})
                entry[side] = sorted(entry[side])
            if not entry["tag"] and not entry["untag"]:
                continue
            for side in SIDES:
                if len(entry[side]) > 1 and not set(entry[side]) <= decided.get((namespace, kind), set()):
                    problems.append(f"{namespace} {kind} has several {side} candidates ({entry[side]}), not every "
                                    f"one of which an anyOf record names: add the page that says each does")
            extras = {side: sorted(set(also[(namespace, kind, side)])) for side in SIDES
                      if also.get((namespace, kind, side))}
            if extras:
                entry["also"] = extras
            if kind == ANY_TYPE:
                entry["on"] = "*"
            entries[kind] = _ordered(_with_keys(entry, actions, kind, type_keys.get(kind) or set()))
        if entries:
            result[namespace] = entries
    entries, method_problems = by_method(inputs["routes"], arn_formats, by_namespace, also)
    result.update(entries)
    problems += method_problems
    for (namespace, kind, side) in also:
        if kind not in (result.get(namespace) or {}):
            problems.append(f"{namespace} {kind} also needs an action on {side}, but has no entry of its own")
    listed = {f"{namespace}:{action.get('Name')}" for namespace, document in by_namespace.items()
              for action in document.get("Actions") or []}
    problems += [f"a notRead record names {action}, which the reference no longer lists" for action in sorted(unread)
                 if action.split(":", 1)[0] in by_namespace and action not in listed]
    return dict(sorted(result.items())), untaggable, problems


def not_taggable(documents: list[dict], arn_formats: dict[str, dict[str, str]],
                 exceptions: dict[str, list[dict]]) -> dict[str, dict[str, dict]]:
    """The types the tagging API does not tag: those a `notTaggable` record names, with its page and sentences, and
    those whose every tagging-only action read is a data-plane action, with those actions."""
    found: dict[str, dict[str, dict]] = {}
    for record in exceptions["notTaggable"]:
        found.setdefault(record["namespace"], {})[record["type"]] = {"url": record["url"],
                                                                     "sentences": record["sentences"]}
    unread = not_read(exceptions)
    for namespace, document in sorted(_documents_by_namespace(documents).items()):
        for kind, actions in data_plane_types(namespace, document, unread).items():
            if kind in arn_formats.get(namespace, {}):
                found.setdefault(namespace, {}).setdefault(kind, {})["dataPlane"] = actions
    return {namespace: dict(sorted(kinds.items())) for namespace, kinds in sorted(found.items())}


def tag_on_create_exceptions(documents: list[dict], namespaces: dict[str, dict[str, dict]], inputs: dict,
                             untaggable: dict) -> tuple[dict[str, str], list[str]]:
    """Each tagging action the tag-on-create table gives a mapped namespace that is no tag candidate of it here, with
    why: it tags only types the tagging API does not tag, or the reference lists it with no resource type in a
    namespace whose entries are by type; and the problems: any other."""
    by_namespace = _documents_by_namespace(documents)
    unread = not_read(exceptions_of(inputs["exceptions"]))
    found, problems = {}, []
    for action in missing_tag_on_create(namespaces, inputs["tagOnCreate"], inputs["arnFormats"], unread):
        namespace, name = action.split(":", 1)
        listed = next((a for a in (by_namespace.get(namespace) or {}).get("Actions") or [] if a.get("Name") == name
                       and _tagging_only(a)), None)
        types = sorted(resource.get("Name") for resource in (listed or {}).get("Resources") or [])
        if listed is not None and types and set(types) <= set(untaggable.get(namespace, {})):
            found[action] = f"tags only {', '.join(types)}, which the tagging API does not tag (notTaggable)"
        elif listed is not None and not types and ANY_TYPE not in (namespaces.get(namespace) or {}):
            found[action] = (f"is listed with no resource type, and {namespace}'s tagging actions name types, so no "
                             f"type here has it as a candidate")
        else:
            problems.append(f"iam-tag-on-create.json gives {namespace} ['{action}'], which is none of its tag "
                            f"candidates here: check its description and the exceptions")
    return dict(sorted(found.items())), problems


def build(documents: list[dict], provenance: str, inputs: dict | None = None) -> tuple[dict, list[str]]:
    inputs = inputs or load_inputs()
    namespaces, untaggable, problems = build_namespaces(documents, inputs)
    excepted, unexcepted = tag_on_create_exceptions(documents, namespaces, inputs, untaggable)
    document = {
        "_source": {
            "generator": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "reference": provenance,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "inputs": [str(path.relative_to(REPO_ROOT)) for path in (REQUEST_RESOURCES, PERMISSIONS, REST_ROUTES,
                                                                       TAG_ON_CREATE, DESCRIPTIONS, EXCEPTIONS)],
            "note": "Each type's tag and untag candidates, any one of which will do, the actions it also needs, every "
                    "one, and the request-tag keys each action takes. make iam-tagging-api-actions-verify checks "
                    "every entry against AWS.",
        },
        "namespaces": namespaces,
        "notTaggable": untaggable,
        "tagOnCreateExceptions": excepted,
    }
    return document, problems + unexcepted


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
    for key in ("notTaggable", "tagOnCreateExceptions"):
        comma = "," if key != "tagOnCreateExceptions" else ""
        lines.append(f"  {json.dumps(key)}: {json.dumps(document[key])}{comma}")
    lines.append("}")
    return "\n".join(lines) + "\n"


def validate(document: dict) -> list[str]:
    """What makes the file unusable to the loader."""
    problems: list[str] = []
    if not isinstance(document, dict) or not isinstance(document.get("namespaces"), dict):
        return ["the file has no namespaces"]
    for key in ("notTaggable", "tagOnCreateExceptions"):
        if not isinstance(document.get(key), dict):
            problems.append(f"the file has no {key}")
    for namespace, entries in document["namespaces"].items():
        if not NAMESPACE_RE.match(namespace) or not isinstance(entries, dict) or not entries:
            problems.append(f"{namespace} is no namespace with types")
            continue
        for kind, entry in entries.items():
            problems += _entry_problems(namespace, kind, entry)
    for namespace, kinds in (document.get("notTaggable") or {}).items():
        for kind, entry in (kinds.items() if isinstance(kinds, dict) else []):
            if not isinstance(entry, dict) or not (entry.get("dataPlane") or entry.get("url") and entry.get(
                    "sentences")):
                problems.append(f"notTaggable {namespace} {kind} gives neither a page's sentences nor data-plane "
                                f"actions")
    for action, why in (document.get("tagOnCreateExceptions") or {}).items():
        if not ACTION_RE.match(action) or not isinstance(why, str) or not why:
            problems.append(f"tagOnCreateExceptions gives {action} no reason")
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
    return problems


def load_inputs() -> dict:
    """The vendored files the file is derived from and checked against, by name, the ARN formats of the namespaces Floci
    serves alone."""
    formats = json.loads(REQUEST_RESOURCES.read_text(encoding="utf-8"))["arnFormats"]
    return {"arnFormats": {namespace: formats[namespace] for namespace in served_namespaces() if namespace in formats},
            "permissions": fetch_tagging_api_permissions.load(PERMISSIONS),
            "routes": json.loads(REST_ROUTES.read_text(encoding="utf-8")),
            "tagOnCreate": json.loads(TAG_ON_CREATE.read_text(encoding="utf-8")),
            "descriptions": json.loads(DESCRIPTIONS.read_text(encoding="utf-8")),
            "exceptions": json.loads(EXCEPTIONS.read_text(encoding="utf-8"))}


def derive(document: dict, inputs: dict | None = None) -> list[str]:
    """What the file takes from the vendored sources and tables (`inputs`, `load_inputs`) and is no longer what they
    give; and the cross-checks with the descriptions, the vendored source's examples and the tag-on-create table."""
    inputs = inputs or load_inputs()
    arn_formats, permissions, routes = inputs["arnFormats"], inputs["permissions"], inputs["routes"]
    exceptions = exceptions_of(inputs["exceptions"])
    unread = not_read(exceptions)
    sides, problems = described_sides(inputs["descriptions"], unread)
    namespaces = document["namespaces"]
    methods = method_types(arn_formats)
    also = vendored_also(permissions, exceptions)
    own = fetch_tagging_api_permissions.own_namespace(permissions)
    if own in namespaces or own in document["notTaggable"]:
        problems.append(f"{own} is the tagging API's own namespace, which owns no taggable resource")
    for namespace, entries in namespaces.items():
        for kind in entries:
            if kind != ANY_TYPE and kind not in arn_formats.get(namespace, {}):
                problems.append(f"{namespace} {kind} is no type the request resources table gives: run make "
                                f"iam-tagging-api-actions-sync")
    for record in exceptions["notTaggable"]:
        if record["type"] not in arn_formats.get(record["namespace"], {}):
            problems.append(f"{record['url']} says {record['namespace']} {record['type']} is not tagged, which is no "
                            f"type the request resources table gives")
        if record["type"] not in (document["notTaggable"].get(record["namespace"]) or {}):
            problems.append(f"notTaggable does not give {record['namespace']} {record['type']}, as {record['url']} "
                            f"says")
    for namespace, kinds in document["notTaggable"].items():
        for kind in kinds:
            if kind in (namespaces.get(namespace) or {}):
                problems.append(f"{namespace} {kind} is notTaggable but has an entry")
    entries, method_problems = by_method(routes, arn_formats, {}, also)
    problems += method_problems
    for namespace, given in entries.items():
        held = {kind: {key: value for key, value in entry.items() if key != "requestKeys"}
                for kind, entry in (namespaces.get(namespace) or {}).items()}
        if held != {kind: {key: value for key, value in entry.items() if key != "requestKeys"}
                    for kind, entry in given.items()}:
            problems.append(f"{namespace} is not what its ARN formats, rest-routes.json and the vendored also give")
    added = _by_type_side(exceptions["candidate"])
    for (namespace, kind, side), records in sorted(added.items()):
        for record in records:
            if record["action"] not in ((namespaces.get(namespace) or {}).get(kind) or {}).get(side, []):
                problems.append(f"{namespace} {kind} {side} does not give {record['action']}, as {record['url']} says")
    for (namespace, kind, side), records in sorted(_by_type_side(exceptions["notCandidate"]).items()):
        for record in records:
            if record["action"] in ((namespaces.get(namespace) or {}).get(kind) or {}).get(side, []):
                problems.append(f"{namespace} {kind} {side} gives {record['action']}, which {record['url']} says it is "
                                f"not")
    decided = any_of(exceptions)
    for namespace, kinds in namespaces.items():
        for kind, entry in kinds.items():
            for side, extra in (entry.get("also") or {}).items():
                if sorted(set(also.get((namespace, kind, side), []))) != extra:
                    problems.append(f"{namespace} {kind} also needs {extra} on {side}, not what the vendored sources "
                                    f"and UNMEASURED_ALSO give")
            if namespace in methods:
                continue
            for side in SIDES:
                if len(entry.get(side) or []) > 1 and not set(entry[side]) <= decided.get((namespace, kind), set()):
                    problems.append(f"{namespace} {kind} has several {side} candidates, not every one of which an "
                                    f"anyOf record names")
                for action in entry.get(side) or []:
                    if action in unread or side not in sides.get(action, ()) and action not in {
                            record["action"] for record in added.get((namespace, kind, side), [])}:
                        problems.append(f"{namespace} {kind} gives {action} to {side}, which neither its description "
                                        f"nor a candidate record gives that side")
    problems += request_key_problems(namespaces, inputs["descriptions"]["requestKeys"], methods)
    for (namespace, kind, side), wanted in sorted(also.items()):
        entry = (namespaces.get(namespace) or {}).get(kind) or {}
        if sorted(set(wanted)) != sorted((entry.get("also") or {}).get(side, [])):
            problems.append(f"{namespace} {kind} does not also need {sorted(set(wanted))} on {side}, as the vendored "
                            f"sources and UNMEASURED_ALSO give")
    for operation in permissions["operations"]:
        for example in operation["examples"]:
            needed = example["permissions"][1]
            entry = (namespaces.get(example["namespace"]) or {}).get(example["type"]) or {}
            if needed not in entry.get(operation["side"], []):
                problems.append(f"{example['namespace']} {example['type']} does not give {needed} to "
                                f"{operation['side']}, which an example of {operation['operation']} on the tagging "
                                f"API's pages needs")
    excepted = set(document.get("tagOnCreateExceptions") or {})
    problems += [f"iam-tag-on-create.json gives {action.split(':', 1)[0]} ['{action}'], which is none of its tag "
                 f"candidates here and no tagOnCreateExceptions entry: run make iam-tagging-api-actions-sync"
                 for action in missing_tag_on_create(namespaces, inputs["tagOnCreate"], arn_formats, unread)
                 if action not in excepted]
    return problems


def _entry_actions(entry: dict) -> set[str]:
    return {*entry.get("tag", []), *entry.get("untag", []),
            *(action for side in (entry.get("also") or {}).values() for action in side),
            *(action for path in (entry.get("byPath") or {}).values() for side in path.values() for action in side)}


def request_key_problems(namespaces: dict[str, dict[str, dict]], vendored: dict, methods: dict[str, str]) -> list[str]:
    """Each entry whose `requestKeys` are not, in full, what the vendored descriptions' `requestKeys` give its actions,
    their rows of its type and that type (`entry_request_keys`), so a key dropped from or added to an action fails the
    offline check; and each entry naming an action whose keys are not vendored. A namespace authorized by method
    (`methods`) takes the keys of the type its URL-encoded ARN names."""
    listed, rows, typed = vendored["actions"], vendored["rows"], vendored["types"]
    problems = []
    for namespace, kinds in namespaces.items():
        for kind, entry in kinds.items():
            unlisted = sorted(_entry_actions(entry) - set(listed))
            if unlisted:
                problems.append(f"{namespace} {kind} names {unlisted}, whose request keys "
                                f"{_shown(DESCRIPTIONS)} does not hold: run "
                                f"tools/aws/fetch_service_authorization_tagging.py")
                continue
            type_keys = set(((typed.get(namespace) or {}).get(methods.get(namespace, kind))) or [])
            wanted = entry_request_keys(entry, type_keys, lambda action: {*listed[action],
                                                                          *(rows.get(action) or {}).get(kind, [])},
                                        by_method=namespace in methods)
            given = entry.get("requestKeys") or {}
            if given != wanted:
                problems.append(f"{namespace} {kind} gives the request keys {given}, not {wanted}, which the Service "
                                f"Reference lists for its actions and its type ({_shown(DESCRIPTIONS)})")
    return problems


def missing_tag_on_create(namespaces: dict[str, dict[str, dict]], table: dict, formatted: dict[str, dict[str, str]],
                          unread: set[str]) -> list[str]:
    """Each tagging action the tag-on-create table gives a namespace the request resources table gives ARN formats for
    (`formatted`) that is no tag candidate of it here and not read. A namespace with no ARN formats is not mapped at
    all, so every ARN of it is refused."""
    given: dict[str, set[str]] = {}
    for operation, entry in table["operations"].items():
        for action in entry.get("tagging", []):
            given.setdefault(operation.split(":", 1)[0], set()).add(action)
    missing = []
    for namespace, actions in sorted(given.items()):
        if namespace not in formatted:
            continue
        held = {action for entry in (namespaces.get(namespace) or {}).values()
                for action in [*entry.get("tag", []), *(a for path in (entry.get("byPath") or {}).values()
                                                         for a in path.get("tag", []))]}
        missing += sorted(actions - held - unread)
    return missing


def verify_against(vendored: dict, upstream: dict) -> tuple[list[str], list[str]]:
    """What the file gives and the reference does not, and the types the reference has given actions since."""
    untrue, added = [], []
    for namespace, entries in vendored["namespaces"].items():
        for kind, entry in entries.items():
            actual = (upstream["namespaces"].get(namespace) or {}).get(kind)
            if actual != entry:
                untrue.append(f"AWS gives {namespace} {kind} {actual}, not {entry}")
    for key in ("notTaggable", "tagOnCreateExceptions"):
        if vendored.get(key) != upstream[key]:
            untrue.append(f"AWS gives {key} {upstream[key]}, not {vendored.get(key)}")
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
            sources = []
            if args.source_dir is None:
                stale = fetch_tagging_api_permissions.stale(json.loads(PERMISSIONS.read_text(encoding="utf-8")),
                                                            *fetch_tagging_api_permissions.fetch_all())
                if stale:
                    sources.append(f"{_shown(PERMISSIONS)} no longer says what its pages do: run "
                                   f"tools/aws/fetch_tagging_api_permissions.py")
        except (OSError, ValueError) as e:
            print(f"error: could not read the Service Reference or a page of the vendored source ({e})",
                  file=sys.stderr)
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
    raise SystemExit(http_fetch.run_main(main))
