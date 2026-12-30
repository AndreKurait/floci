#!/usr/bin/env python3
"""Vendor which member of a request holds each AWS Batch condition key into tools/aws/sources/batch-condition-keys.json,
a source of the request condition key table.

AWS's Service Reference gives RegisterJobDefinition fourteen keys, `batch:Image`, `batch:Privileged` and
`batch:EKSNamespace` among them, without saying where a request carries them: a job definition holds a container in
`containerProperties`, in each range of `nodeProperties`, in each task of `ecsProperties` and in the pod of
`eksProperties`. The Service Authorization Reference's table of the keys AWS Batch defines says what each holds, and
which of them are of an Amazon EKS job:

    batch:Image              Filters access by the image used to start a container
    batch:EKSImage           Filters access by the image used to start a container for an Amazon EKS job
    batch:AWSLogsGroup       Filters access by the awslogs group where the logs are located
    batch:ShareIdentifier    Filters access by the shareIdentifier used inside submit job

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_awsbatch.html

the AWS Batch API reference has a page for each of the data types that make up a job definition, those of an Amazon EKS
job named so, each with the member named as the key is, less the `EKS` of a key of such a job:

    ContainerProperties    image    Required. The image used to start a container. ...
    EksContainer           image    The Docker image used to start the container.

    https://docs.aws.amazon.com/batch/latest/APIReference/API_ContainerProperties.html

and one for each operation that takes a parameter of the key's own name (`shareIdentifier`). The AWS Batch user guide's
page on the awslogs log driver lists the options it supports in a job definition, the names of the `AWSLogs` keys in
their own spelling (`awslogs-group`), which LogConfiguration holds in its `options`:

    https://docs.aws.amazon.com/batch/latest/userguide/using_awslogs.html

The user guide's policy "to submit jobs that use the jobDefA job definition to the jobqueue1 job queue with the lowCpu
share identifier" allows SubmitJob on the two under one condition on `batch:ShareIdentifier`, a key the Service
Reference lists on the job alone. No job could be submitted under it if the job queue or the definition lacked the key,
so it is in the context of every resource a SubmitJob is checked on (`everyResource`, `every_resource`):

    https://docs.aws.amazon.com/batch/latest/userguide/iam-example-share-identifier.html

This script copies, for each key, its row and the data types with the member of theirs that holds it (`types`), and for
an option its name in that member (`entry`), or the operations with the parameter, and the keys of that policy. A key
none of the pages has a member for fails the run. Nothing in the output is written by hand;
regen_request_condition_keys.py reads it to read each key from every structure of those types that a request holds.

Run from anywhere in the repo:
    python3 tools/aws/fetch_batch_conditions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_batch_conditions.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import http_fetch
import vendored_sources
from fetch_batch_submission_policy import policy_statements
from fetch_eks_conditions import fetch_url, key_rows
from fetch_rds_conditions import actions_of, condition_keys

PAGE = "https://docs.aws.amazon.com/service-authorization/latest/reference/list_awsbatch.html"
API = "https://docs.aws.amazon.com/batch/latest/APIReference/API_"
AWSLOGS_PAGE = "https://docs.aws.amazon.com/batch/latest/userguide/using_awslogs.html"
SHARE_PAGE = "https://docs.aws.amazon.com/batch/latest/userguide/iam-example-share-identifier.html"
# The data types a job definition holds a container's settings in, and the operations taking a parameter named as a key.
TYPE_PAGES = tuple(f"{API}{name}.html" for name in (
    "ContainerProperties", "TaskContainerProperties", "LogConfiguration", "EksPodProperties", "EksMetadata",
    "EksPodSecurityContext", "EksContainer", "EksContainerSecurityContext"))
OPERATION_PAGES = tuple(f"{API}{name}.html" for name in ("SubmitJob", "SubmitServiceJob", "UpdateServiceJob"))
PAGES = (PAGE, AWSLOGS_PAGE, SHARE_PAGE, *TYPE_PAGES, *OPERATION_PAGES)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/batch-condition-keys.json"
# What --verify compares, the file's date aside.
FIELDS = ("keys", "everyResource")

KEY_RE = re.compile(r"^batch:[A-Za-z]+$")
# How a row of the table of condition keys starts, and no row of the page's other tables.
ROW = "Filters access by "
# The row of a key of an Amazon EKS job, the only ones whose name starts so.
EKS_ROW_RE = re.compile(r" (?:for|in) an Amazon EKS job$")
EKS = "EKS"
AWSLOGS = "AWSLogs"
# Each member of a data type, and each parameter of an operation's request, by the ids the API reference gives them.
TYPE_MEMBER_RE = re.compile(r'<dt id="Batch-Type-(?P<type>[A-Za-z]+)-(?P<name>[A-Za-z]+)">')
PARAMETER_RE = re.compile(r'<dt id="Batch-(?P<type>[A-Za-z]+)-request-(?P<name>[A-Za-z]+)">')
# Each option of the awslogs log driver, the term of an entry of the user guide's list.
OPTION_RE = re.compile(r'<dt><span class="term"><code class="code">(?P<name>awslogs-[a-z-]+)</code></span></dt>')
OPTIONS = "options"


def members(fetch, pages: tuple[str, ...], member_re: re.Pattern) -> dict[str, list[str]]:
    """The members each page's data type or request has, by the type's or the operation's name."""
    found: dict[str, list[str]] = {}
    for url in pages:
        named = [(each.group("type"), each.group("name")) for each in member_re.finditer(fetch(url))]
        name = url.removeprefix(API).removesuffix(".html")
        if not named or {type_ for type_, _ in named} != {name}:
            raise ValueError(f"{url} gives {name} no members: its layout changed")
        found[name] = [member for _, member in named]
    return found


def option_name(key: str) -> str:
    """The awslogs option an `AWSLogs` key is named for: `awslogs-stream-prefix`, `AWSLogsStreamPrefix`."""
    words = re.findall(r"[A-Z][a-z]*", key.removeprefix(AWSLOGS))
    return "-".join([AWSLOGS.lower(), *(word.lower() for word in words)])


def every_resource(page: str) -> dict:
    """The operation the page's one statement allows on resources of several types, with the keys it is allowed under,
    which are then in the context of each of those resources."""
    statements = policy_statements(page, SHARE_PAGE)
    statement, actions = statements[0], actions_of(statements[0])
    resources = statement.get("Resource", [])
    keys = sorted(condition_keys(statement))
    if len(statements) != 1 or statement.get("Effect") != "Allow" or len(actions) != 1 or not keys \
            or isinstance(resources, str) or len({arn.split(":", 5)[-1].split("/")[0] for arn in resources}) < 2:
        raise ValueError(f"{SHARE_PAGE} no longer shows one statement allowing an operation on several resources under "
                         f"a condition: its wording changed")
    return {"operation": actions[0].split(":", 1)[1], "keys": keys}


def build(fetch) -> dict:
    types = members(fetch, TYPE_PAGES, TYPE_MEMBER_RE)
    operations = members(fetch, OPERATION_PAGES, PARAMETER_RE)
    options = {found.group("name") for found in OPTION_RE.finditer(fetch(AWSLOGS_PAGE))}
    rows = [(key, row) for key, row in key_rows(fetch(PAGE), KEY_RE, PAGE) if row.startswith(ROW)]
    if not rows:
        raise ValueError(f"{PAGE} has no table of condition keys: its layout changed")
    keys = []
    for key, row in rows:
        name = key.split(":", 1)[1]
        eks = name.startswith(EKS)
        if eks != bool(EKS_ROW_RE.search(row)):
            raise ValueError(f"{PAGE} gives {key} as '{row}', which its name does not agree with: its layout changed")
        if name.startswith(AWSLOGS):
            option = option_name(name)
            holding = {type_: OPTIONS for type_, named in types.items() if OPTIONS in named}
            if option not in options or len(holding) != 1:
                raise ValueError(f"{AWSLOGS_PAGE} lists no option {option}, or the API reference gives options to "
                                 f"{sorted(holding)}, not to one data type: their layout changed")
            keys.append({"key": key, "types": holding, "entry": option, "row": row})
            continue
        member = name.removeprefix(EKS)
        holding = {type_: named for type_, all_named in sorted(types.items()) if type_.startswith("Eks") == eks
                   for named in all_named if named.lower() == member.lower()}
        taking = {operation: named for operation, all_named in sorted(operations.items())
                  for named in all_named if named.lower() == member.lower() and not eks}
        if bool(holding) == bool(taking) or len(set(taking.values())) > 1:
            raise ValueError(f"the API reference gives {key} the members {holding} of its data types and {taking} of "
                             f"its requests, not one or the other: its layout changed")
        keys.append({"key": key, "types": holding, "row": row} if holding
                    else {"key": key, "member": next(iter(taking.values())), "operations": sorted(taking), "row": row})
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each AWS Batch condition key with its row of the Service Authorization Reference's table of "
                    "condition keys, copied as it stands, and what the AWS Batch API reference names as the key is: "
                    "the member of each data type of a job definition (types), those of an Amazon EKS job for a key "
                    "whose row says so, or the parameter of each operation (member, operations). An AWSLogs key is "
                    "held by the option of its name in the user guide's list of the awslogs log driver's options "
                    "(entry), in the member of the one data type that holds options. everyResource gives the keys "
                    "the user guide's policy allows an operation under on the resources of several types.",
        },
        "keys": sorted(keys, key=lambda entry: entry["key"]),
        "everyResource": every_resource(fetch(SHARE_PAGE)),
    }


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the pages, in the order of `PAGES`, now give something other than the vendored file, its date aside:
    what regen_request_condition_keys.py --verify asks of every condition source."""
    return vendored_sources.stale(vendored, build(dict(zip(PAGES, pages, strict=True)).__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, PAGES, FIELDS, fetch, build,
                                "the Service Authorization Reference, the AWS Batch API reference and its user guide",
                                "request-condition-keys-sync", lambda built: f"{len(built['keys'])} keys")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
