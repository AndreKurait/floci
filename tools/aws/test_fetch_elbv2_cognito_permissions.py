#!/usr/bin/env python3
"""Tests for fetch_elbv2_cognito_permissions.py, on pages in the Application Load Balancers guide's markup."""
from __future__ import annotations

import pytest

import fetch_elbv2_cognito_permissions as f

GRANT = ('<p>To enable a user to configure a load balancer to use Amazon Cognito to authenticate\n'
         '                users, you must grant the user permission to call the\n'
         '                    <code class="code">cognito-idp:DescribeUserPoolClient</code> action.</p>\n')


def page(*paragraphs: str) -> str:
    return (f'<div id="main-col-body"><h1>Authenticate users</h1><p>The callback URL must use all lowercase letters.'
            f'</p>{"".join(paragraphs)}</div><div class="prev-next"></div>')


def test_the_sentence_is_read_with_its_action():
    assert f.build({f.PAGE: page(GRANT)}.__getitem__)["permissions"] == [{
        "action": "cognito-idp:DescribeUserPoolClient",
        "sentence": "To enable a user to configure a load balancer to use Amazon Cognito to authenticate users, you "
                    "must grant the user permission to call the cognito-idp:DescribeUserPoolClient action."}]


@pytest.mark.parametrize("changed", [
    page(),
    page(GRANT.replace("you must grant the user", "the user needs")),
    # Another action beside it, in one sentence or in two.
    page(GRANT.replace("action.", "action and the <code>cognito-idp:DescribeUserPool</code> action.")),
    page(GRANT, "<p>You must also grant the user permission to read the pool.</p>"),
])
def test_a_page_whose_wording_changed_is_refused(changed):
    with pytest.raises(ValueError, match="its wording changed"):
        f.build({f.PAGE: changed}.__getitem__)


def test_the_file_is_stale_when_the_page_names_another_action():
    vendored = f.build({f.PAGE: page(GRANT)}.__getitem__)
    assert not f.stale(vendored, f.fetch_all({f.PAGE: page(GRANT)}.__getitem__))
    assert f.stale(vendored, {f.PAGE: page(GRANT.replace("DescribeUserPoolClient", "DescribeUserPool"))})
