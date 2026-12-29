#!/usr/bin/env python3
"""Vendor the members CloudWatch's condition keys of a Contributor Insights rule are read from into
tools/aws/sources/cloudwatch-insight-rule-condition-keys.json, a source of the request condition keys table.

The CloudWatch user guide gives PutInsightRule two keys "to restrict which log groups a principal can specify":

    cloudwatch:requestInsightRuleLogGroups       Matches log group names specified in a rule
    cloudwatch:requestInsightRuleLogGroupARNs    Matches log group ARNs specified in a rule

    https://docs.aws.amazon.com/AmazonCloudWatch/latest/monitoring/iam-cw-condition-keys-contributor.html

A rule is the JSON document in the request's `RuleDefinition`, and its syntax gives the log groups by name in
`LogGroupNames` or by ARN in `LogGroupARNs`, "but not both":

    https://docs.aws.amazon.com/AmazonCloudWatch/latest/monitoring/ContributorInsights-RuleSyntax.html

So each key holds the values of its own list, "as written in the rule definition", a wildcard included, and has no value
on a rule that gives the other. The Service Reference defines the first alone, on PutInsightRule. The guide's example
policy conditions PutInsightRule on the second too, whose values are a list of text as those of the first (`undefined`).

`cloudwatch:requestManagedResourceARNs`, which the Service Authorization Reference says "Filters access by the Resource
ARNs specified in a managed Insight Rule", is the `ResourceARN` of each of a PutManagedInsightRules request's
`ManagedRules`, and of a ListManagedInsightRules request, in botocore's words "The ARN of an Amazon Web Services resource
that has managed Contributor Insights rules".

A page saying any of it in other words, or a member botocore does not have, fails the run. Nothing in the output is
written by hand; regen_request_condition_keys.py reads it.

Run from anywhere in the repo:
    python3 tools/aws/fetch_cloudwatch_insight_rule_conditions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_cloudwatch_insight_rule_conditions.py --verify  # online: the file still says what they do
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
MONITORING = "https://docs.aws.amazon.com/AmazonCloudWatch/latest/monitoring/"
GUIDE = MONITORING + "iam-cw-condition-keys-contributor.html"
SYNTAX = MONITORING + "ContributorInsights-RuleSyntax.html"
KEYS_PAGE = "https://docs.aws.amazon.com/service-authorization/latest/reference/list_amazoncloudwatch.html"
REFERENCE = "https://servicereference.us-east-1.amazonaws.com/v1/cloudwatch/cloudwatch.json"
PAGES = (GUIDE, SYNTAX, KEYS_PAGE, REFERENCE)
OUTPUT = REPO_ROOT / "tools/aws/sources/cloudwatch-insight-rule-condition-keys.json"
# What --verify compares, the file's date aside.
FIELDS = ("keys", "says")
PUT = "PutInsightRule"
NAMES = "cloudwatch:requestInsightRuleLogGroups"
ARNS = "cloudwatch:requestInsightRuleLogGroupARNs"
MANAGED = "cloudwatch:requestManagedResourceARNs"
SAYS = {
    GUIDE: (f"{NAMES} – Matches log group names specified in a rule",
            f"{ARNS} – Matches log group ARNs specified in a rule",
            "Condition keys match against the pattern strings as written in the rule definition, not against the "
            "resolved log groups."),
    SYNTAX: ("LogGroupNames An array of strings.", "LogGroupARNs is an array of strings.",
             "You must specify either LogGroupNames or LogGroupARNs in your rule, but not both."),
}
ROWS = {NAMES: "Filters access by the Log Groups specified in an Insight Rule",
        MANAGED: "Filters access by the Resource ARNs specified in a managed Insight Rule"}
READ = {
    NAMES: {PUT: "RuleDefinition#LogGroupNames.*"},
    ARNS: {PUT: "RuleDefinition#LogGroupARNs.*"},
    MANAGED: {"ListManagedInsightRules": "ResourceARN", "PutManagedInsightRules": "ManagedRules.*.ResourceARN"},
}
WORDS = {"RuleDefinition": "The definition of the rule, as a JSON object.",
         "ResourceARN": "The ARN of an Amazon Web Services resource that has managed Contributor Insights rules."}


def fetch_url(url: str) -> str:
    return vendored_sources.fetch_url(url)


def build(fetch: Callable[[str], str], model: Mapping | None = None) -> dict:
    for page, sentences in SAYS.items():
        said = text(fetch(page))
        if missing := [sentence for sentence in sentences if sentence not in said]:
            raise ValueError(f"{page} no longer says \"{missing[0]}\"")
    rows = dict(key_rows(fetch(KEYS_PAGE), re.compile(r"^cloudwatch:\S+$"), KEYS_PAGE))
    if changed := {key: rows.get(key) for key, row in ROWS.items() if rows.get(key) != row}:
        raise ValueError(f"{KEYS_PAGE} says other words of a key: {changed}")
    reference = json.loads(fetch(REFERENCE))
    types = {key["Name"]: key.get("Types") for key in reference["ConditionKeys"]}
    model = model or load_model(latest_model_dir(resolve_botocore_data(None)[0], "cloudwatch"))
    for key, request in READ.items():
        operations = listed(key, reference)
        if operations != (sorted(request) if key in types else []) or key in ROWS and key not in types:
            raise ValueError(f"the Service Reference lists {key} on {operations}, not on {sorted(request)}")
        for operation, path in request.items():
            member = path.partition("#")[0]
            if member_shape(model, operation, member) is None:
                raise ValueError(f"botocore's {operation} has no {member}, which {key} is read from")
            words = WORDS[member.rpartition(".")[2]]
            if words not in documented(model, operation, member):
                raise ValueError(f"botocore's {operation} no longer says \"{words}\" of its {member}")
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each key with the member of each operation's request that holds it (`request`), after a `#` the place "
                    "in the JSON document the member is, and the types of its values where the Service Reference does "
                    "not define it (`undefined`); `says`: what the user guide's pages say of them.",
        },
        "says": {page: list(sentences) for page, sentences in SAYS.items()},
        "keys": [{"key": key, "request": {operation: {"paths": [path]} for operation, path in sorted(READ[key].items())},
                  **({} if key in types else {"undefined": types[NAMES]})} for key in sorted(READ)],
    }


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the pages, in the order of `PAGES`, and botocore now give something other than the vendored file."""
    return vendored_sources.stale(vendored, build(dict(zip(PAGES, pages, strict=True)).__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch: Callable[[str], str] = vendored_sources.fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, PAGES, FIELDS, fetch, build,
                                "the CloudWatch user guide and the Service Reference", "request-condition-keys-sync",
                                lambda built: f"{len(built['keys'])} keys")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
