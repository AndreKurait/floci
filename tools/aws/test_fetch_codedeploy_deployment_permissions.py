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
          '<p>³ For <code class="code">UpdateApplication</code>, you must have\n'
          '            <code class="code">UpdateApplication</code> permissions for both the old and\n'
          '            new application names. For <code class="code">UpdateDeploymentGroup</code>\n'
          '            actions that involve changing a deployment group\'s name, you must\n'
          '            have <code class="code">UpdateDeploymentGroup</code> permissions for both the old\n'
          '            and new deployment group names. </p>\n')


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


def test_the_operations_needing_their_permission_on_both_names_are_read_with_what_they_name():
    assert f.build({f.PAGE: page(NOTE, OTHERS)}.__getitem__)["bothNames"] == [
        {"operation": "UpdateApplication", "of": "application",
         "sentence": "For UpdateApplication, you must have UpdateApplication permissions for both the old and new "
                     "application names."},
        {"operation": "UpdateDeploymentGroup", "of": "deployment group",
         "sentence": "For UpdateDeploymentGroup actions that involve changing a deployment group's name, you must have "
                     "UpdateDeploymentGroup permissions for both the old and new deployment group names."}]


@pytest.mark.parametrize("changed", [
    page(OTHERS),
    page(NOTE.replace("must also specify", "need"), OTHERS),
    page(NOTE.replace("permissions\n                for the deployment", "for the deployment"), OTHERS),
    # A second such sentence, of this operation or another.
    page(NOTE, OTHERS, "<p>When you specify StopDeployment permissions, you must also specify GetDeployment "
                       "permissions for the deployment.</p>"),
    page(NOTE),
    page(NOTE, OTHERS.replace("for both the old and\n", "for the old and\n")),
    page(NOTE, OTHERS.replace("UpdateApplication</code> permissions", "GetApplication</code> permissions")),
    page(NOTE, OTHERS.replace("new application names. For", "new application names. Then")),
    # One sentence fewer, and one more.
    page(NOTE, OTHERS[:OTHERS.index(" For <code class=\"code\">UpdateDeploymentGroup")] + "</p>"),
    page(NOTE, OTHERS, "<p>For UpdateAlarm, you must have UpdateAlarm permissions for both the old and new alarm "
                       "names.</p>"),
])
def test_a_page_whose_wording_changed_is_refused(changed):
    with pytest.raises(ValueError, match="its wording changed"):
        f.build({f.PAGE: changed}.__getitem__)


def test_the_file_is_stale_when_the_page_names_another_action():
    vendored = f.build({f.PAGE: page(NOTE, OTHERS)}.__getitem__)
    assert not f.stale(vendored, f.fetch_all({f.PAGE: page(OTHERS, NOTE)}.__getitem__))
    assert f.stale(vendored, {f.PAGE: page(NOTE.replace("GetApplicationRevision</code> or", "ListRevisions</code> or"),
                                           OTHERS)})
    assert f.stale(vendored, {f.PAGE: page(NOTE, OTHERS.replace("application names", "deployment names"))})
