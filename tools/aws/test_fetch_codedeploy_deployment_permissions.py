#!/usr/bin/env python3
"""Tests for fetch_codedeploy_deployment_permissions.py, on pages in the CodeDeploy user guide's markup."""
from __future__ import annotations

import pytest

import fetch_codedeploy_deployment_permissions as f

NOTE = ('<p>¹ When you specify <code class="code">CreateDeployment</code> permissions,\n'
        '                you must also specify <code class="code">GetDeploymentConfig</code> permissions\n'
        '                for the deployment configuration and\n'
        '                    <code class="code">GetApplicationRevision</code> or\n'
        '                    <code class="code">RegisterApplicationRevision</code> permissions for the\n'
        '                application revision. Additionally, if you include the\n'
        '                    <code class="code">overrideAlarmConfiguration</code> parameter in your\n'
        '                    <code class="code">CreateDeployment</code> API call, you must specify the\n'
        '                    <code class="code">UpdateDeploymentGroup</code> permission.</p>\n')
OTHERS = ('<p>² Valid for <code class="code">ListDeployments</code> when providing a specific deployment group.</p>\n'
          '<p>³ For <code class="code">UpdateApplication</code>, you must have <code class="code">UpdateApplication</code> '
          'permissions for both the old and new application names.</p>\n')


def page(*paragraphs: str) -> str:
    return (f'<div id="main-col-body"><h1>Permissions reference</h1><table>{"".join(paragraphs)}</table></div>'
            f'<div class="prev-next"></div>')


def test_the_sentence_is_read_with_each_action_and_what_it_is_for():
    assert f.build({f.PAGE: page(NOTE, OTHERS)}.__getitem__)["permissions"] == [{
        "operation": "CreateDeployment",
        "needs": [{"actions": ["GetDeploymentConfig"], "on": "deployment configuration"},
                  {"actions": ["GetApplicationRevision", "RegisterApplicationRevision"],
                   "on": "application revision"}],
        "sentence": "When you specify CreateDeployment permissions, you must also specify GetDeploymentConfig "
                    "permissions for the deployment configuration and GetApplicationRevision or "
                    "RegisterApplicationRevision permissions for the application revision."}]


@pytest.mark.parametrize("changed", [
    page(OTHERS),
    page(NOTE.replace("must also specify", "need")),
    page(NOTE.replace("permissions\n                for the deployment", "for the deployment")),
    # A second such sentence, of this operation or another.
    page(NOTE, "<p>When you specify StopDeployment permissions, you must also specify GetDeployment permissions for "
               "the deployment.</p>"),
])
def test_a_page_whose_wording_changed_is_refused(changed):
    with pytest.raises(ValueError, match="its wording changed"):
        f.build({f.PAGE: changed}.__getitem__)


def test_the_file_is_stale_when_the_page_names_another_action():
    vendored = f.build({f.PAGE: page(NOTE)}.__getitem__)
    assert not f.stale(vendored, f.fetch_all({f.PAGE: page(NOTE, OTHERS)}.__getitem__))
    assert f.stale(vendored, {f.PAGE: page(NOTE.replace("GetApplicationRevision</code> or", "ListRevisions</code> or"))})
