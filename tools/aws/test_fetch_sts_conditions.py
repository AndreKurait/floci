#!/usr/bin/env python3
"""Tests for fetch_sts_conditions.py, on pages in the IAM user guide's and the AWS STS API reference's words."""
from __future__ import annotations

import pytest

import fetch_sts_conditions as f

KEYS = (
    "<h3>sts:IdentityTokenAudience</h3><p>Works with string operators .</p><p>Use this key to restrict the audience. "
    "External services validate the audience (\"aud\") claim in the JSON Web Token to confirm it.</p>"
    "<h3>sts:IdentityTokenScope</h3><p>Works with string operators .</p><p>This key is present in GetWebIdentityToken "
    "requests that include the Scope parameter. The key is multivalued.</p>"
    "<h3>sts:SubjectMode</h3><p>Works with string operators .</p><p>This key is present in every GetWebIdentityToken "
    "request except a request that sets the TokenType parameter to <code>JWT_SVID</code> . If you omit the SubjectMode "
    "parameter, AWS STS sets the sts:SubjectMode condition key to AWSIdentity for policy evaluation.</p>"
    "<h3>sts:TaskPolicyArn</h3><p>Works with ARN operators .</p><p>Use this key to compare the policy ARN in an "
    "sts:AssumeRoot request with the policy ARN specified in the policy.</p>")
POLICIES = ("<p>Although Scope is one space-delimited request string, AWS STS represents each distinct Scope value "
            "separately in the multivalued sts:IdentityTokenScope condition key.</p>")
TOKEN = ("<dl><dt>Audience.member.N</dt><dd>The intended recipient of the web identity token. This value populates the "
         "aud claim in the JWT and should identify the service.</dd></dl>")
ROOT = ("<pre>https://sts.us-east-2.amazonaws.com/?Action=AssumeRoot&amp;TargetPrincipal=111122223333"
        "&amp;TaskPolicyArn.arn=arn:aws:iam::aws:policy/root-task/IAMDeleteRootUserCredentials</pre>")
PAGES = dict(zip(f.PAGES, (KEYS, POLICIES, TOKEN, ROOT), strict=True))


def built(page: str | None = None, old: str = "", new: str = "") -> dict:
    """What the pages give, `old` in `page` replaced by `new`."""
    if page is not None:
        assert old in PAGES[page]
    return f.build(lambda url: PAGES[url].replace(old, new) if url == page else PAGES[url])


def entry(key: str) -> dict:
    return next(entry for entry in built()["keys"] if entry["key"] == key)


def test_the_audience_is_read_from_the_parameter_that_populates_the_claim_the_key_is_of():
    audience = entry("sts:IdentityTokenAudience")
    assert (audience["operation"], audience["member"]) == ("GetWebIdentityToken", "Audience")
    assert audience["sentence"].startswith("Audience.member.N")


def test_the_scopes_are_read_from_one_string_split_on_a_space():
    assert entry("sts:IdentityTokenScope")["request"] == {
        "GetWebIdentityToken": {"paths": ["Scope"], "separator": " "}}


def test_the_subject_mode_is_the_default_where_omitted_but_for_one_type_of_token():
    mode = entry("sts:SubjectMode")
    assert (mode["operations"], mode["member"], mode["default"]) == (
        ["GetWebIdentityToken"], "SubjectMode", "AWSIdentity")
    assert mode["defaultUnless"] == {"member": "TokenType", "value": "JWT_SVID"}


def test_the_task_policy_is_read_where_the_sample_request_gives_its_arn():
    policy = entry("sts:TaskPolicyArn")
    assert (policy["operation"], policy["path"]) == ("AssumeRoot", "TaskPolicyArn.arn")


@pytest.mark.parametrize("page, old, new, message", [
    (f.KEYS_PAGE, '("aud")', '("azp")', "gives Audience the claim aud, not azp"),
    (f.KEYS_PAGE, "claim in the JSON Web Token", "of the token", "which claim of the token"),
    (f.TOKEN_PAGE, "This value populates the aud claim", "This is the aud claim", "which parameter populates a claim"),
    (f.KEYS_PAGE, "that include the Scope parameter", "of any kind", "which requests carry sts:IdentityTokenScope"),
    (f.POLICIES_PAGE, "space-delimited", "comma-delimited", "splits Scope for sts:IdentityTokenScope on a comma"),
    (f.POLICIES_PAGE, "sts:IdentityTokenScope", "sts:TokenScope", "splits Scope for sts:TokenScope"),
    (f.POLICIES_PAGE, "each distinct Scope value", "every Scope", "how sts:IdentityTokenScope holds the values"),
    (f.KEYS_PAGE, "except a request that sets", "and one that sets", "which requests carry sts:SubjectMode"),
    (f.KEYS_PAGE, "sets the sts:SubjectMode condition key to", "takes", "where its parameter is omitted"),
    (f.KEYS_PAGE, "sets the sts:SubjectMode condition", "sets the sts:Mode condition", "gives sts:Mode a value"),
    (f.KEYS_PAGE, "compare the policy ARN in an sts:AssumeRoot request", "compare the policy", "what sts:TaskPolicyArn"),
    (f.ROOT_PAGE, "TaskPolicyArn.arn=", "TaskPolicyArn=", "which parameter gives the ARN of a policy"),
    (f.KEYS_PAGE, "<h3>sts:SubjectMode</h3>", "", "what sts:SubjectMode holds"),
])
def test_a_page_that_no_longer_says_it_is_refused(page, old, new, message):
    with pytest.raises(ValueError, match=message.replace("(", r"\(")):
        built(page, old, new)


def test_the_vendored_file_is_stale_once_a_page_says_something_else():
    vendored = built()
    assert not f.stale(vendored, *PAGES.values())
    changed = {**PAGES, f.KEYS_PAGE: KEYS.replace("AWSIdentity", "OriginIdentity")}
    assert f.stale(vendored, *changed.values())
