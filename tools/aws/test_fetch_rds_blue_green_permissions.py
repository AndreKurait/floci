#!/usr/bin/env python3
"""Tests for fetch_rds_blue_green_permissions.py, on pages in the RDS user guide's markup."""
from __future__ import annotations

import pytest

import fetch_rds_blue_green_permissions as f

STAGING = ('<p><span>Amazon RDS</span>\n      provisions and modifies resources in the staging environment on your '
           'behalf. These resources\n      include DB instances that use an internally defined naming convention. '
           'Therefore, attached IAM\n      policies can\'t contain partial resource name patterns such as '
           '<code class="code">my-db-prefix-*</code>.\n      Only wildcards (*) are supported. In general, we '
           'recommend using resource tags.</p>')
SWITCHOVER = ('<div id="main-col-body"><ol><li><p>Renames the DB instances in the both environments.</p>'
              '<p>RDS renames the DB instances in the green environment.</p></li></ol></div>')


def needs(user: str, *actions: str, noun: str = "operations") -> str:
    items = "".join(f'<li class="listitem">\n        <p><code class="code">{action}</code> </p>\n      </li>'
                    for action in actions)
    return (f'<p>The user who {user} a blue/green deployment must have permissions to perform the following RDS \n'
            f'      {noun}:</p><div class="itemizedlist">\n       \n    <ul class="itemizedlist">{items}</ul></div>')


CREATES = needs("creates", "rds:CreateBlueGreenDeployment", "rds:AddTagsToResource", "rds:CreateDBInstanceReadReplica")
SWITCHES = needs("switches over", "rds:SwitchoverBlueGreenDeployment", "rds:ModifyDBInstance",
                 "rds:PromoteReadReplica")
DELETES = needs("deletes", "rds:DeleteBlueGreenDeployment", "rds:DeleteDBInstance", noun="operation")


def pages(*parts: str, switchover: str = SWITCHOVER) -> dict[str, str]:
    return {f.PAGE: f'<div id="main-col-body"><p>Users need permissions.</p>{"".join(parts)}</div>',
            f.SWITCHOVER_PAGE: switchover}


def test_each_list_is_read_with_its_operation_and_what_is_needed_beside_it():
    built = f.build(pages(CREATES, SWITCHES, DELETES, STAGING).__getitem__)
    assert [(each["operation"], each["needs"]) for each in built["permissions"]] == [
        ("rds:CreateBlueGreenDeployment", ["rds:AddTagsToResource", "rds:CreateDBInstanceReadReplica"]),
        ("rds:SwitchoverBlueGreenDeployment", ["rds:ModifyDBInstance", "rds:PromoteReadReplica"]),
        ("rds:DeleteBlueGreenDeployment", ["rds:DeleteDBInstance"])]
    assert built["permissions"][2]["sentence"] == ("The user who deletes a blue/green deployment must have permissions "
                                                   "to perform the following RDS operation:")
    assert built["staging"].endswith("such as my-db-prefix-*. Only wildcards (*) are supported.")
    assert built["renames"] == "Renames the DB instances in the both environments."


@pytest.mark.parametrize("changed", [
    # A list fewer, one more, one of no operation or of two, and one with something that is no action of RDS.
    pages(CREATES, SWITCHES, STAGING),
    pages(CREATES, SWITCHES, DELETES, needs("copies", "rds:CopyBlueGreenDeployment", "rds:CopyDBSnapshot"), STAGING),
    pages(CREATES, SWITCHES, needs("deletes", "rds:DeleteDBInstance", "rds:DeleteDBCluster"), STAGING),
    pages(CREATES, SWITCHES, needs("deletes", "rds:DeleteBlueGreenDeployment", "rds:StopBlueGreenDeployment"), STAGING),
    pages(CREATES, SWITCHES, needs("deletes", "rds:DeleteBlueGreenDeployment", "every instance"), STAGING),
    pages(CREATES, SWITCHES, needs("deletes", "rds:DeleteBlueGreenDeployment"), STAGING),
    pages(CREATES, SWITCHES, DELETES.replace("must have permissions to perform", "may need"), STAGING),
    pages(CREATES, SWITCHES, DELETES, STAGING.replace("Only wildcards (*) are", "Wildcards (*) are")),
    pages(CREATES, SWITCHES, DELETES, STAGING, switchover=SWITCHOVER.replace("both", "green")),
])
def test_a_page_whose_wording_changed_is_refused(changed):
    with pytest.raises(ValueError, match="its wording changed"):
        f.build(changed.__getitem__)


def test_the_file_is_stale_when_the_page_names_another_action():
    vendored = f.build(pages(CREATES, SWITCHES, DELETES, STAGING).__getitem__)
    assert not f.stale(vendored, f.fetch_all(pages(CREATES, SWITCHES, DELETES, STAGING).__getitem__))
    assert f.stale(vendored, f.fetch_all(
        pages(CREATES, SWITCHES.replace("PromoteReadReplica", "RebootDBInstance"), DELETES, STAGING).__getitem__))
