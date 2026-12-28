#!/usr/bin/env python3
"""Vendor what AWS's pages say the AWS STS condition keys named otherwise than their request member hold into
tools/aws/sources/sts-condition-keys.json, a source of the request condition key table.

AWS's Service Reference lists `sts:IdentityTokenAudience`, `sts:IdentityTokenScope` and `sts:SubjectMode` on
GetWebIdentityToken and `sts:TaskPolicyArn` on AssumeRoot, without saying which member of the request each is read
from. The IAM user guide's page on the condition keys and the AWS STS API reference do:

    sts:IdentityTokenAudience: External services validate the audience ("aud") claim in the JSON Web Token
    Audience.member.N: This value populates the aud claim in the JWT

    sts:IdentityTokenScope: This key is present in GetWebIdentityToken requests that include the Scope parameter.
    Although Scope is one space-delimited request string, AWS STS represents each distinct Scope value separately in
    the multivalued sts:IdentityTokenScope condition key.

    sts:SubjectMode: This key is present in every GetWebIdentityToken request except a request that sets the TokenType
    parameter to JWT_SVID. If you omit the SubjectMode parameter, AWS STS sets the sts:SubjectMode condition key to
    AWSIdentity for policy evaluation.

    sts:TaskPolicyArn: Use this key to compare the policy ARN in an sts:AssumeRoot request with the policy ARN
    specified in the policy.
    &TaskPolicyArn.arn=arn:aws:iam::aws:policy/root-task/IAMDeleteRootUserCredentials (AssumeRoot's sample request)

    https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_policies_iam-condition-keys.html
    https://docs.aws.amazon.com/IAM/latest/UserGuide/id_roles_providers_outbound_policies.html
    https://docs.aws.amazon.com/STS/latest/APIReference/API_GetWebIdentityToken.html
    https://docs.aws.amazon.com/STS/latest/APIReference/API_AssumeRoot.html

This script copies those sentences as they stand, with the member, the separator and the value each names.

Run from anywhere in the repo:
    python3 tools/aws/fetch_sts_conditions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_sts_conditions.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

from fetch_eks_conditions import fetch_url, text
import vendored_sources

KEYS_PAGE = "https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_policies_iam-condition-keys.html"
POLICIES_PAGE = "https://docs.aws.amazon.com/IAM/latest/UserGuide/id_roles_providers_outbound_policies.html"
TOKEN_PAGE = "https://docs.aws.amazon.com/STS/latest/APIReference/API_GetWebIdentityToken.html"
ROOT_PAGE = "https://docs.aws.amazon.com/STS/latest/APIReference/API_AssumeRoot.html"
PAGES = (KEYS_PAGE, POLICIES_PAGE, TOKEN_PAGE, ROOT_PAGE)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/sts-condition-keys.json"
FIELDS = ("keys",)

# The delimiter each word of the guide names ("space-delimited").
DELIMITERS = {"space": " "}

# The section of one key, up to the next one's.
SECTION = r"\b%s Works with [a-zA-Z ]+? operators ?\. (?P<said>.*?)(?= [a-z0-9]+:[A-Za-z]+ Works with |$)"
CLAIM_RE = re.compile(r'External services validate the audience \("(?P<claim>[a-z]+)"\) claim in the JSON Web Token')
CLAIMED_RE = re.compile(r"(?P<member>[A-Z][A-Za-z]+)\.member\.N (?:[^.]+\. )?This value populates the (?P<claim>[a-z]+) "
                        r"claim in the JWT")
INCLUDED_RE = re.compile(r"This key is present in (?P<operation>[A-Z][A-Za-z]+) requests that include the "
                         r"(?P<member>[A-Z][A-Za-z]+) parameter\.")
DELIMITED_RE = re.compile(r"Although (?P<member>[A-Z][A-Za-z]+) is one (?P<delimiter>[a-z]+)-delimited request string, AWS "
                          r"STS represents each distinct (?P=member) value separately in the multivalued "
                          r"(?P<key>sts:[A-Za-z]+) condition key\.")
EXCEPT_RE = re.compile(r"This key is present in every (?P<operation>[A-Z][A-Za-z]+) request except a request that sets the "
                       r"(?P<member>[A-Z][A-Za-z]+) parameter to (?P<value>[A-Za-z_]+) ?\.")
OMITTED_RE = re.compile(r"If you omit the (?P<member>[A-Z][A-Za-z]+) parameter, AWS STS sets the (?P<key>sts:[A-Za-z]+) "
                        r"condition key to (?P<value>[A-Za-z_]+) for policy evaluation\.")
COMPARED_RE = re.compile(r"Use this key to compare the policy ARN in an sts:(?P<operation>[A-Z][A-Za-z]+) request with the "
                         r"policy ARN specified in the policy\.")
SAMPLE_ARN_RE = re.compile(r"&(?P<path>[A-Z][A-Za-z]+\.[A-Za-z]+)=arn:aws:iam::aws:policy/\S+")


def _found(pattern: re.Pattern, where: str, page: str, what: str) -> re.Match:
    found = pattern.search(where)
    if found is None:
        raise ValueError(f"{page} no longer says {what}: its layout or its wording changed")
    return found


def _section(page: str, key: str) -> str:
    return _found(re.compile(SECTION % re.escape(key)), page, KEYS_PAGE, f"what {key} holds")["said"]


def _audience(keys: str, token: str) -> dict:
    key = "sts:IdentityTokenAudience"
    claim = _found(CLAIM_RE, _section(keys, key), KEYS_PAGE, f"which claim of the token {key} is of")
    member = _found(CLAIMED_RE, token, TOKEN_PAGE, "which parameter populates a claim of the token")
    if member["claim"] != claim["claim"]:
        raise ValueError(f"{TOKEN_PAGE} gives {member['member']} the claim {member['claim']}, not {claim['claim']}")
    return {"key": key, "operation": "GetWebIdentityToken", "member": member["member"],
            "row": claim.group(0), "sentence": member.group(0)}


def _scope(keys: str, policies: str) -> dict:
    key = "sts:IdentityTokenScope"
    included = _found(INCLUDED_RE, _section(keys, key), KEYS_PAGE, f"which requests carry {key}")
    split = _found(DELIMITED_RE, policies, POLICIES_PAGE, f"how {key} holds the values of one string")
    if split["key"] != key or split["member"] != included["member"] or split["delimiter"] not in DELIMITERS:
        raise ValueError(f"{POLICIES_PAGE} splits {split['member']} for {split['key']} on a {split['delimiter']}, which "
                         f"is not how {key} is read here")
    return {"key": key, "request": {included["operation"]: {"paths": [included["member"]],
                                                             "separator": DELIMITERS[split["delimiter"]]}},
            "row": included.group(0), "sentence": split.group(0)}


def _subject_mode(keys: str) -> dict:
    key = "sts:SubjectMode"
    section = _section(keys, key)
    present = _found(EXCEPT_RE, section, KEYS_PAGE, f"which requests carry {key}")
    omitted = _found(OMITTED_RE, section, KEYS_PAGE, f"what {key} holds where its parameter is omitted")
    if omitted["key"] != key:
        raise ValueError(f"{KEYS_PAGE} gives {omitted['key']} a value in the section of {key}")
    return {"key": key, "operations": [present["operation"]], "member": omitted["member"], "default": omitted["value"],
            "defaultUnless": {"member": present["member"], "value": present["value"]},
            "row": present.group(0), "sentence": omitted.group(0)}


def _task_policy(keys: str, root: str) -> dict:
    key = "sts:TaskPolicyArn"
    compared = _found(COMPARED_RE, _section(keys, key), KEYS_PAGE, f"what {key} holds")
    sample = _found(SAMPLE_ARN_RE, root, ROOT_PAGE, "which parameter gives the ARN of a policy")
    return {"key": key, "operation": compared["operation"], "path": sample["path"],
            "row": compared.group(0), "sentence": sample.group(0)}


def build(fetch) -> dict:
    keys, policies, token, root = (text(fetch(page)) for page in PAGES)
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The AWS STS condition keys the IAM user guide describes by a request parameter of another name, or "
                    "by the value they hold where the request leaves it out, with that parameter, the separator of one "
                    "that holds a list in one string, and the sentences of the guide and the API reference that say so, "
                    "each copied as it stands.",
        },
        "keys": [_audience(keys, token), _scope(keys, policies), _subject_mode(keys), _task_policy(keys, root)],
    }


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside: what
    regen_request_condition_keys.py --verify asks of every condition source."""
    return vendored_sources.stale(vendored, build(dict(zip(PAGES, pages, strict=True)).__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, PAGES, FIELDS, fetch, build,
                                "the IAM user guide and the AWS STS API reference",
                                "request-condition-keys-sync", lambda built: f"{len(built['keys'])} keys")


if __name__ == "__main__":
    sys.exit(main())
