#!/usr/bin/env python3
"""Vendor the resources the AWS Batch user guide's policy for submitting jobs allows batch:SubmitJob on into
tools/aws/sources/batch-submission-policy.json, a source of the IAM tables.

AWS's Service Reference lists every resource type the action supports, the job a submission makes among them, and not
which of them a policy has to allow. The guide's page on restricting submissions to a job queue shows a policy that is
enough "to submit jobs to a specific job queue", and says which types a policy needs:

    When scoping resource-level access for job submission, you must provide both job queue and job definition resource
    types.

    "Action": ["batch:SubmitJob"],
    "Resource": ["arn:aws:batch:us-east-2:888888888888:job-definition/*",
                 "arn:aws:batch:us-east-2:888888888888:job-queue/queue1"]

    https://docs.aws.amazon.com/batch/latest/userguide/iam-example-restrict-job-queue.html

This script copies the action, the types of the policy's resources and the sentence, which have to agree. A page saying
either in other words fails. Nothing in the output is written by hand; regen_iam_request_resources.py reads it for the
types the action is checked on.

Run from anywhere in the repo:
    python3 tools/aws/fetch_batch_submission_policy.py           # rewrite the vendored file from the page
    python3 tools/aws/fetch_batch_submission_policy.py --verify  # online: the file still says what the page does
"""
from __future__ import annotations

import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import http_fetch
import vendored_sources
from fetch_batch_roles import body, code, statements, text
from fetch_eks_conditions import fetch_url
from fetch_rds_conditions import actions_of

PAGE = "https://docs.aws.amazon.com/batch/latest/userguide/iam-example-restrict-job-queue.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/batch-submission-policy.json"
# What --verify compares, the file's date aside.
FIELDS = ("policy",)

NEEDED_RE = re.compile(r"When scoping resource-level access for job submission, you must provide both "
                       r"(?P<first>[a-z ]+) and (?P<second>[a-z ]+) resource types\.")
RESOURCE_RE = re.compile(r"^arn:aws:batch:[^:]+:[^:]+:(?P<type>[a-z-]+)/[^/]+$")


def policy_statements(page: str, url: str) -> list[dict]:
    """The statements of the policies a page of the guide shows."""
    found = [statement for block in re.findall(r"<pre[^>]*>(.*?)</pre>", page, re.S)
             for statement in statements(json.loads(code(block)))]
    if not found:
        raise ValueError(f"{url} shows no policy: its layout changed")
    return found


def policy(page: str) -> dict:
    """The action of the page's one statement, the types of the resources it is allowed on, and the page's sentence on
    the types such a policy needs, which are those."""
    needed = list(NEEDED_RE.finditer(text(body(page))))
    shown = policy_statements(page, PAGE)
    if len(needed) != 1 or len(shown) != 1:
        raise ValueError(f"{PAGE} gives {len(needed)} sentences on the resource types a policy needs and "
                         f"{len(shown)} statements, not one of each: its wording changed")
    statement, actions = shown[0], actions_of(shown[0])
    resources = [RESOURCE_RE.match(arn) for arn in statement.get("Resource", [])]
    if statement.get("Effect") != "Allow" or len(actions) != 1 or set(statement) != {"Effect", "Action", "Resource"} \
            or not all(resources):
        raise ValueError(f"{PAGE} shows no statement allowing one action on resources of its types: {statement}")
    types = sorted(resource["type"] for resource in resources)
    if types != sorted(needed[0][name].replace(" ", "-") for name in ("first", "second")):
        raise ValueError(f"{PAGE} allows {actions[0]} on {types} and says: {needed[0].group(0)}")
    return {"action": actions[0], "types": types, "sentence": needed[0].group(0)}


def build(fetch) -> dict:
    return {
        "_source": {
            "pages": [PAGE],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The action the guide's policy for submitting jobs to a job queue allows, the types of the "
                    "resources it allows it on, and the guide's sentence on the types such a policy needs.",
        },
        "policy": policy(fetch(PAGE)),
    }


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """The page, by URL."""
    return {PAGE: fetch(PAGE)}


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, (PAGE,), FIELDS, fetch, build,
                                "the AWS Batch user guide", "iam-request-resources-sync",
                                lambda built: f"{built['policy']['action']} on {', '.join(built['policy']['types'])}")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
