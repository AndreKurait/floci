#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/cfn-handler-permissions.json from CloudFormation's resource schemas.

A resource handler calls the services behind a resource with the stack's role or the caller's own
credentials, and Cloud Control API does the same with a request's role. Each resource schema lists
the IAM actions those calls take: the CloudFormation CLI user guide calls a handler's `permissions`
"the AWS permissions needed to invoke" it.

    https://docs.aws.amazon.com/cloudformation-cli/latest/userguide/resource-type-schema.html

The file holds, for every resource type AWS publishes a schema of, whether Floci provisions it or not:

    "<resource type>": {
      "identifier": ["<property>", ...],
      "handlers": {"<create, read, update, delete or list>": ["<action>", ...], ...},
      "tagging": {"property": "<JSON pointer>", "permissions": ["<action>", ...], "updatable": false},
      "tags": {"property": "<JSON pointer>", "form": "<form>", "update": false, "system": false}
    }

`identifier` are the properties of the schema's primary identifier in its order, which a handler is given
the resource by, one inside a structure as its path (`Reference/Id`). `handlers` has the handlers the
schema declares and is empty when it declares none. `tagging` is there
when the schema names tagging permissions, and has `property` when the schema names the property
holding the tags. `updatable` is there, false, for a type whose schema says `tagUpdatable` is false:
"Whether this resource type supports updating tags during resource update operations. The default
is true." Each list is what the schema gives, in its order and spelling: AWS writes some
services in upper case (`Batch:TagResource`), which IAM reads without regard to case, and a few
entries name no IAM action (`s3:REST.PUT.OBJECT`). An empty string is left out. A handler makes some of these calls only for some requests, and the
schema does not say which.

`tags` is there when a resource of the type can have tags, in a property its schema declares. `form` is
`list` for entries of a `Key` and a `Value`, `launch-list` for entries that say `PropagateAtLaunch` too,
`map` for an object with a member for each tag, and `other` for anything else. `update` is there when a
resource that exists cannot be given other tags, and `system` when CloudFormation gives none of the
type its own three tags, `aws:cloudformation:stack-name` and so on.

The schemas are the ones AWS publishes for us-east-1, the same `describe-type` returns:

    https://schema.cloudformation.us-east-1.amazonaws.com/CloudformationSchema.zip

The archive is live and keeps no older copy, so, as with `regen_cfn_property_types.py`:

- `--check` is offline and structural: every resource type in `supported-resource-types.tsv` is
  present, and every entry has the layout above;
- `--verify` is online. It fails when a resource type Floci provisions differs from AWS's schema, and
  reports a difference in any other type without failing, as nothing in Floci acts on that type. It
  exits 2 when the archive cannot be read.

Run from anywhere in the repo:
    python3 tools/aws/regen_cfn_handler_permissions.py            # fetch and rewrite the vendored file
    python3 tools/aws/regen_cfn_handler_permissions.py --check    # offline: the vendored file is well-formed
    python3 tools/aws/regen_cfn_handler_permissions.py --verify   # online: the vendored file matches AWS
"""
from __future__ import annotations

import argparse
import http.client
import io
import json
import re
import sys
import zipfile
from datetime import datetime, timezone
from pathlib import Path

import http_fetch
import vendored_sources
from regen_cfn_schema_surface import ARCHIVE_URL, FETCH_TIMEOUT_SECONDS, INVENTORY, SCHEMALESS, inventory_types

REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/aws/cfn-handler-permissions.json"
HANDLERS = ("create", "read", "update", "delete", "list")
PROPERTY_PREFIX = "/properties/"
TAGS = PROPERTY_PREFIX + "Tags"
TAG_FORMS = {("Key", "Value"): "list", ("Key", "PropagateAtLaunch", "Value"): "launch-list"}
MAP_FORM, OTHER_FORM = "map", "other"
SHOWN_TYPES = 10
# A service and an action, a wildcard included, in every spelling the schemas use: `s3:REST.PUT.OBJECT`,
# `vpc-lattice:AssociateViaAWSService-EventsAndStates`.
ACTION = re.compile(r"[A-Za-z0-9-]+:[A-Za-z0-9*.-]+")


def fetch_schemas(source_dir: Path | None) -> tuple[list[dict], str]:
    """Every published resource schema and where they came from."""
    if source_dir is not None:
        paths = sorted(source_dir.glob("*.json"))
        if not paths:
            raise ValueError(f"{source_dir} holds no schema")
        return [json.loads(path.read_text(encoding="utf-8")) for path in paths], f"--source-dir {source_dir}"
    archive = zipfile.ZipFile(io.BytesIO(vendored_sources.fetch_bytes(ARCHIVE_URL, timeout=FETCH_TIMEOUT_SECONDS)))
    return [json.loads(archive.read(name).decode("utf-8")) for name in archive.namelist()], ARCHIVE_URL


def permissions(where: str, declared: object) -> list[str]:
    listed = declared.get("permissions") if isinstance(declared, dict) else None
    actions = [action for action in listed if action != ""] if isinstance(listed, list) else None
    if not _are_actions(actions):
        raise ValueError(f"{where} does not list its permissions as '<service>:<action>' strings")
    return actions


def identifier(schema: dict) -> list[str]:
    """The properties the schema's primary identifier names, each as its path below the resource's properties."""
    pointers = schema.get("primaryIdentifier")
    if not isinstance(pointers, list) or not pointers or not all(
            isinstance(pointer, str) and pointer.startswith(PROPERTY_PREFIX) for pointer in pointers):
        raise ValueError(f"{schema['typeName']}'s primary identifier does not name properties: {pointers}")
    return [pointer.removeprefix(PROPERTY_PREFIX) for pointer in pointers]


def tags(schema: dict) -> dict | None:
    """How a resource of the type is given tags, or None when it can have none or its schema declares no property."""
    tagging = schema.get("tagging", {})
    pointer = tagging.get("tagProperty", TAGS)
    # "taggable" is true by default, and older schemas have it outside of "tagging". One with neither says nothing.
    taggable = tagging.get("taggable", schema.get("taggable", "tagging" in schema))
    declared = _at(schema, pointer) if taggable else None
    if declared is None:
        return None
    if "items" in declared:
        # A schema that leaves the entry's members out means the usual ones.
        members = tuple(sorted(_resolved(schema, declared["items"]).get("properties", {}))) or ("Key", "Value")
        form = TAG_FORMS.get(members, OTHER_FORM)
    else:
        form = OTHER_FORM if "properties" in declared else MAP_FORM
    updatable = tagging.get("tagUpdatable", True) and "update" in schema.get("handlers", {}) \
        and pointer not in schema.get("createOnlyProperties", [])
    return {"property": pointer, "form": form, **({} if updatable else {"update": False}),
            **({} if tagging.get("cloudFormationSystemTags", True) else {"system": False})}


def _resolved(schema: dict, node: dict) -> dict:
    while "$ref" in node:
        target = schema
        for step in node["$ref"].removeprefix("#/").split("/"):
            target = target[step]
        node = target
    return node


def _at(schema: dict, pointer: str) -> dict | None:
    """What the schema declares at `pointer`, a JSON pointer in which `*` or a number is a list's entry."""
    node = {"properties": schema.get("properties", {})}
    for step in pointer.removeprefix(PROPERTY_PREFIX).split("/"):
        node = node.get("items") if step == "*" or step.isdigit() else node.get("properties", {}).get(step)
        if node is None:
            return None
        node = _resolved(schema, node)
    return node


def _are_actions(listed: object) -> bool:
    return isinstance(listed, list) and all(
        isinstance(action, str) and ACTION.fullmatch(action) for action in listed)


def entry(schema: dict) -> dict:
    """The resource type's entry: its identifier, its handlers' permissions and those of its tagging."""
    resource_type = schema["typeName"]
    declared, tagging = schema.get("handlers", {}), schema.get("tagging", {})
    if not isinstance(declared, dict) or not isinstance(tagging, dict):
        raise ValueError(f"{resource_type}'s handlers or tagging is not an object")
    unknown = sorted(set(declared) - set(HANDLERS))
    if unknown:
        raise ValueError(f"{resource_type} declares the unknown handler {', '.join(unknown)}")
    found: dict = {"identifier": identifier(schema),
                   "handlers": {handler: permissions(f"{resource_type}'s {handler} handler", declared[handler])
                                for handler in HANDLERS if handler in declared}}
    if "permissions" in tagging:
        updatable = tagging.get("tagUpdatable", True)
        if not isinstance(updatable, bool):
            raise ValueError(f"{resource_type}'s tagUpdatable is not a boolean")
        found["tagging"] = {
            **({"property": tagging["tagProperty"]} if "tagProperty" in tagging else {}),
            "permissions": permissions(f"{resource_type}'s tagging", tagging),
            **({} if updatable else {"updatable": False})}
    given = tags(schema)
    if given is not None:
        found["tags"] = given
    return found


def build(schemas: list[dict], provenance: str) -> dict:
    types: dict[str, dict] = {}
    for schema in schemas:
        if not isinstance(schema, dict) or not isinstance(schema.get("typeName"), str):
            raise ValueError("a schema has no typeName")
        if schema["typeName"] in types:
            raise ValueError(f"{schema['typeName']} has two schemas")
        types[schema["typeName"]] = entry(schema)
    return {
        "_source": {
            "generator": "tools/aws/regen_cfn_handler_permissions.py",
            "schemas": provenance,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "make cfn-handler-permissions-verify checks the file against AWS.",
        },
        "types": dict(sorted(types.items())),
    }


def render(document: dict) -> str:
    """The document with each list on a line of its own, so a changed handler is a changed line."""
    lines = ["{", f'  "_source": {json.dumps(document["_source"])},', '  "types": {']
    types = list(document["types"].items())
    for index, (resource_type, found) in enumerate(types):
        lines += [f"    {json.dumps(resource_type)}: {{", f'      "identifier": {json.dumps(found["identifier"])},']
        handlers = [f"        {json.dumps(handler)}: {json.dumps(listed)}"
                    for handler, listed in found["handlers"].items()]
        members = ['      "handlers": {\n' + ",\n".join(handlers) + "\n      }" if handlers else '      "handlers": {}']
        members += [f"      {json.dumps(member)}: {json.dumps(found[member])}"
                    for member in ("tagging", "tags") if member in found]
        lines.append(",\n".join(members))
        lines.append("    }" + ("," if index < len(types) - 1 else ""))
    return "\n".join([*lines, "  }", "}"]) + "\n"


def validate(document: object, provisioned: list[str]) -> list[str]:
    """Problems that make the vendored file unusable, rather than merely out of date."""
    types = document.get("types") if isinstance(document, dict) else None
    if not isinstance(types, dict):
        return ["types is missing"]
    problems = [f"{resource_type} is missing" for resource_type in provisioned if resource_type not in types]
    for resource_type, found in types.items():
        if not isinstance(found, dict) or not isinstance(found.get("handlers"), dict) \
                or set(found) - {"identifier", "handlers", "tagging", "tags"}:
            problems.append(f"{resource_type} does not have the layout of an entry")
            continue
        named = found.get("identifier")
        if not isinstance(named, list) or not named or not all(isinstance(name, str) and name for name in named):
            problems.append(f"{resource_type}'s identifier does not list properties")
        for handler, listed in found["handlers"].items():
            if handler not in HANDLERS:
                problems.append(f"{resource_type} has the unknown handler {handler!r}")
            if not _are_actions(listed):
                problems.append(f"{resource_type}'s {handler} handler does not list actions")
        if "tagging" in found and not _is_tagging(found["tagging"]):
            problems.append(f"{resource_type}'s tagging does not have a property, a list of actions and at most "
                            "updatable false")
        if "tags" in found and not _is_tags(found["tags"]):
            problems.append(f"{resource_type}'s tags do not have a property and a known form")
    return problems


def _is_tags(given: object) -> bool:
    return isinstance(given, dict) and {"property", "form"} <= set(given) <= {"property", "form", "update", "system"} \
        and isinstance(given["property"], str) and given["property"].startswith(PROPERTY_PREFIX) \
        and given["form"] in {*TAG_FORMS.values(), MAP_FORM, OTHER_FORM} \
        and given.get("update", False) is False and given.get("system", False) is False


def _is_tagging(tagging: object) -> bool:
    if not isinstance(tagging, dict) or set(tagging) - {"property", "permissions", "updatable"}:
        return False
    if tagging.get("updatable", False) is not False:
        return False
    named = tagging.get("property", PROPERTY_PREFIX)
    return isinstance(named, str) and named.startswith(PROPERTY_PREFIX) and _are_actions(tagging.get("permissions"))


def changed(vendored: dict, fresh: dict) -> list[str]:
    """The resource types whose entry differs, one present on one side alone included."""
    before, after = vendored["types"], fresh["types"]
    return sorted(resource_type for resource_type in {*before, *after}
                  if before.get(resource_type) != after.get(resource_type))


def _listed(resource_types: list[str]) -> str:
    more = len(resource_types) - SHOWN_TYPES
    return ", ".join(resource_types[:SHOWN_TYPES]) + (f" and {more} more" if more > 0 else "")


def _shown(path: Path) -> Path:
    try:
        return path.resolve().relative_to(REPO_ROOT)
    except ValueError:
        return path


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--check", action="store_true", help="offline: validate the shape of the vendored file")
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches AWS's schemas")
    parser.add_argument("--source-dir", type=Path, default=None,
                        help="read every *.json schema of a directory instead of fetching the archive")
    parser.add_argument("--output", type=Path, default=OUTPUT, help=argparse.SUPPRESS)
    parser.add_argument("--inventory", type=Path, default=INVENTORY, help=argparse.SUPPRESS)
    args = parser.parse_args(argv)
    provisioned = [resource_type for resource_type in inventory_types(args.inventory)
                   if resource_type not in SCHEMALESS]

    if args.check or args.verify:
        if not args.output.exists():
            print(f"error: {_shown(args.output)} does not exist", file=sys.stderr)
            return 1
        try:
            vendored = json.loads(args.output.read_text(encoding="utf-8"))
        except ValueError as e:
            print(f"error: {_shown(args.output)} is not JSON ({e})", file=sys.stderr)
            return 1
        if _report(validate(vendored, provisioned)):
            return 1
        if args.check:
            print(f"{_shown(args.output)} is well-formed ({len(vendored['types'])} resource types)")
            return 0

    try:
        schemas, provenance = fetch_schemas(args.source_dir)
        document = build(schemas, provenance)
    except (AttributeError, OSError, TypeError, ValueError, zipfile.BadZipFile, http.client.HTTPException) as e:
        # The gate could not run, which CI has to tell apart from having found a difference.
        print(f"error: could not read the CloudFormation resource schemas ({e})", file=sys.stderr)
        return 2

    if args.verify:
        differing = changed(vendored, document)
        failing = [resource_type for resource_type in differing if resource_type in provisioned]
        others = [resource_type for resource_type in differing if resource_type not in provisioned]
        if others:
            print(f"note: AWS's schema differs for {len(others)} resource types Floci does not provision: "
                  f"{_listed(others)}")
        if failing:
            print(f"error: {_shown(args.output)} no longer matches {provenance} for {_listed(failing)}; run "
                  f"'make cfn-handler-permissions-sync' and commit the result.", file=sys.stderr)
            return 1
        print(f"{_shown(args.output)} matches {provenance} for every resource type Floci provisions.")
        return 0

    if _report(validate(document, provisioned)):
        return 1
    args.output.write_text(render(document), encoding="utf-8")
    print(f"wrote {_shown(args.output)} ({len(document['types'])} resource types, from {provenance})")
    return 0


def _report(problems: list[str]) -> bool:
    for problem in problems:
        print(f"error: {problem}", file=sys.stderr)
    return bool(problems)


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
