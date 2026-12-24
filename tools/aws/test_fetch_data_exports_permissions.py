#!/usr/bin/env python3
"""Tests for fetch_data_exports_permissions.py, on pages in the Data Exports user guide's markup."""
from __future__ import annotations

import pytest

import fetch_data_exports_permissions as f

ROWS = ('<table id="d0e3"><thead>\n          <tr>\n            <th>Data Exports action</th>\n'
        '            <th>Table resources</th>\n            <th>Additional required actions in IAM</th>\n'
        '          </tr>\n        </thead>\n          <tr>\n'
        '            <td tabindex="-1">bcm-data-exports:CreateExport</td>\n            <td tabindex="-1">\n'
        '              <p>COST_AND_USAGE_REPORT</p>\n              <p>COST_AND_USAGE_DASHBOARD</p>\n'
        '            </td>\n            <td tabindex="-1">cur:PutReportDefinition</td>\n          </tr>\n'
        '        </table>')
ACTIONS = ('<table id="d0e2"><thead><tr><th>Data Exports action</th><th>Description</th></tr></thead>'
           '<tr><td>CreateExport</td><td>Allows user to create an Export.</td></tr></table>')
POLICY = ('<pre class="programlisting"><div class="code-btn-container"><div class="btn-copy-code" title="Copy">'
          '</div></div><!--DEBUG: cli (json)--><code class="json "><code class="userinput"><span>{</span>\n'
          '    "Version":"2012-10-17",\n    "Statement": [\n        <span>{</span>\n'
          '            "Effect": "Allow",\n            "Action": "bcm-data-exports:CreateExport",\n'
          '            "Resource": ["arn:aws:bcm-data-exports:*:*:table/COST_AND_USAGE_REPORT"]\n        },\n'
          '        <span>{</span>\n            "Effect": "Allow",\n            "Action":  "cur:PutReportDefinition",\n'
          '            "Resource": "*"\n         }\n    ]\n}</code>\n</code></pre>')


def built(*parts: str) -> dict:
    return f.build({f.PAGE: "<html><body>" + "".join(parts) + "</body></html>"}.__getitem__)


def test_each_row_is_copied_with_its_tables_and_actions_and_what_the_sample_policies_grant_them_on():
    found = built(ACTIONS, ROWS, POLICY, "<pre>aws bcm-data-exports list-exports</pre>")
    assert found["_source"]["fetcher"] == "tools/aws/fetch_data_exports_permissions.py"
    assert found["required"] == [{"action": "bcm-data-exports:CreateExport",
                                  "tables": ["COST_AND_USAGE_REPORT", "COST_AND_USAGE_DASHBOARD"],
                                  "needs": ["cur:PutReportDefinition"]}]
    # The statement allowing Data Exports' own action says nothing of the additional one.
    assert found["granted"] == [{"action": "cur:PutReportDefinition", "on": ["*"]}]


def test_a_statement_denying_the_action_grants_nothing():
    assert built(ROWS, POLICY.replace('"Allow",\n            "Action":  "cur', '"Deny",\n            "Action":  "cur')
                 )["granted"] == []


@pytest.mark.parametrize("parts, message", [
    ((ACTIONS, POLICY), "has no table of"),
    ((ROWS.replace("Additional required actions in IAM", "More actions"),), "has no table of"),
    ((ROWS.replace("cur:PutReportDefinition", "any cur action"),), "not an action, tables and the actions"),
    ((ROWS.replace("<p>COST_AND_USAGE_REPORT</p>", "<p>All tables</p>"),), "not an action, tables and the actions"),
    ((ROWS.replace("cur:PutReportDefinition", ""),), "not an action, tables and the actions"),
])
def test_a_page_whose_wording_changed_is_refused(parts, message):
    with pytest.raises(ValueError, match=message):
        built(*parts)


def test_the_file_is_stale_when_the_page_says_something_else():
    vendored = built(ROWS, POLICY)
    assert not f.stale(vendored, {f.PAGE: ROWS + POLICY}.__getitem__)
    assert f.stale(vendored, {f.PAGE: ROWS.replace("COST_AND_USAGE_DASHBOARD", "CARBON_EMISSIONS")
                              + POLICY}.__getitem__)
    assert f.stale(vendored, {f.PAGE: ROWS + POLICY.replace('"Resource": "*"', '"Resource": "arn:aws:cur:*"')
                              }.__getitem__)
    # The date it was read on alone is no change.
    vendored["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(vendored, {f.PAGE: ROWS + POLICY}.__getitem__)
