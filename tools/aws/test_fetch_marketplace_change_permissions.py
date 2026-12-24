#!/usr/bin/env python3
"""Tests for fetch_marketplace_change_permissions.py, on a page in the AWS Marketplace guide's markup."""
from __future__ import annotations

import json

import pytest

import fetch_marketplace_change_permissions as f

ALSO = ("<p>To specify granular, resource-level permissions with actions that create new\n    change sets, you need to also "
        "include a <code class=\"code\">ChangeSet</code> ARN to the list\n of resources. The <code>ChangeSet</code> ARN "
        "must include the wildcard (<code>/*</code>) to match any new change set ID that\u2019s created as shown.</p>")
ARN = "arn:aws:aws-marketplace:us-east-1:123456789012:AWSMarketplace/"


def policy(resource, action: str = f.ACTION) -> str:
    return '<pre class="programlisting"><code>' + json.dumps({"Statement": [
        {"Effect": "Allow", "Action": [action], "Resource": resource}]}, indent=2) + "</code></pre>"


def request(entity: dict, operation: str = "StartChangeSet") -> str:
    body = {"Catalog": "AWSMarketplace", "ChangeSet": [{"ChangeType": "Update", "Entity": entity, "Details": "{}"}]}
    return (f'<pre class="programlisting"><code>POST /{operation} HTTP/1.1\nContent-type: application/json\n\n'
            f'{json.dumps(body, indent=2)}</code></pre>')


PAGE = (ALSO + policy([ARN + "AmiProduct/one", ARN + "ChangeSet/*"]) + ALSO + policy(ARN + "Experience/two")
        + policy("*") + policy(ARN + "AmiProduct/other", "aws-marketplace:DescribeEntity")
        + request({"Identifier": "one", "Type": "AmiProduct@1.0"}) + request({"Type": "x"}, "TagResource"))


def test_the_page_gives_what_a_change_is_authorized_on_and_the_requests_naming_it():
    built = f.build(lambda url: PAGE)
    changes = built["changes"]
    assert changes["action"] == "aws-marketplace:StartChangeSet"
    assert changes["made"]["type"] == "ChangeSet"
    assert changes["made"]["sentence"].startswith("To specify granular, resource-level permissions")
    # A policy on every resource names none, and one of another action is not the request's.
    assert changes["allowed"] == [ARN + "AmiProduct/one", ARN + "ChangeSet/*", ARN + "Experience/two"]
    # Another operation's request is left out, and so is what a change does to its entity.
    assert changes["requests"] == [{"Catalog": "AWSMarketplace", "ChangeSet": [
        {"ChangeType": "Update", "Entity": {"Identifier": "one", "Type": "AmiProduct@1.0"}}]}]
    assert built["_source"]["page"] == f.PAGE


@pytest.mark.parametrize("gone, message", [
    (ALSO, "0 ways, not one"),
    (policy([ARN + "AmiProduct/one", ARN + "ChangeSet/*"]) + "|" + policy(ARN + "Experience/two"), "no sample policy"),
    (request({"Identifier": "one", "Type": "AmiProduct@1.0"}), "no sample aws-marketplace:StartChangeSet request"),
])
def test_a_page_whose_wording_changed_is_refused(gone, message):
    page = PAGE
    for part in gone.split("|"):
        assert part in page
        page = page.replace(part, "")
    with pytest.raises(ValueError, match=message):
        f.build(lambda url: page)


def test_the_vendored_file_is_stale_when_the_page_says_otherwise():
    built = f.build(lambda url: PAGE)
    assert not f.stale(dict(built, _source={"retrieved": "2000-01-01"}), lambda url: PAGE)
    assert f.stale(built, lambda url: PAGE.replace("Experience/two", "Experience/three"))
