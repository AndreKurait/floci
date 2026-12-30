#!/usr/bin/env python3
"""Tests for fetch_cloudformation_stack_policy_permissions.py, on a page in the CloudFormation User Guide's markup."""
from __future__ import annotations

import pytest

import fetch_cloudformation_stack_policy_permissions as f

ACTION = '<a href="https://docs.aws.amazon.com/AWSCloudFormation/latest/APIReference/API_SetStackPolicy.html">{}</a>'
ADD = ('<div class="awsdocs-note"><p>To add a policy to an existing stack, you must have permission to the\n'
       '      CloudFormation ' + ACTION + ' action.</p></div>')
UPDATE = ('<p>To update protected resources, you must have permission to use the CloudFormation\n      ' + ACTION
          + ' action. For information about setting permissions, see <a href="./iam.html">Control access</a>.</p>')
MODIFY = ('<p>To protect additional resources, modify the policy. For example, add a <code>Deny</code> statement. '
          'To modify the policy, you must have permission to use the\n      ' + ACTION + ' action.</p>')


def served(*parts: str, action: str = "SetStackPolicy"):
    page = "<html><body><p>To delete a policy, use the console.</p>" + "".join(
        part.format(action) for part in (parts or (ADD, UPDATE, MODIFY))) + "</body></html>"
    return {f.PAGE: page}.__getitem__


def test_each_sentence_naming_the_permission_is_copied_with_what_needs_it():
    built = f.build(served())
    assert built["_source"]["page"] == f.PAGE
    assert built["_source"]["fetcher"] == "tools/aws/fetch_cloudformation_stack_policy_permissions.py"
    assert built["requirements"] == [
        {"purpose": "add a policy to an existing stack", "action": "cloudformation:SetStackPolicy",
         "sentence": "To add a policy to an existing stack, you must have permission to the CloudFormation "
                     "SetStackPolicy action."},
        {"purpose": "modify the policy", "action": "cloudformation:SetStackPolicy",
         "sentence": "To modify the policy, you must have permission to use the SetStackPolicy action."},
        {"purpose": "update protected resources", "action": "cloudformation:SetStackPolicy",
         "sentence": "To update protected resources, you must have permission to use the CloudFormation "
                     "SetStackPolicy action."}]


@pytest.mark.parametrize("parts", [
    (ADD, UPDATE), (ADD, UPDATE, MODIFY, MODIFY), (ADD, UPDATE, MODIFY.replace("must have permission", "need leave")),
    (ADD, UPDATE, MODIFY.replace(ACTION, "ModifyStackPolicy")), (ADD, UPDATE, ADD.replace("To add", "To bring")),
])
def test_a_page_without_one_action_for_each_is_refused(parts):
    with pytest.raises(ValueError, match="its wording changed"):
        f.build(served(*parts))


def test_the_vendored_file_is_stale_only_when_the_page_names_another_permission():
    vendored = f.build(served())
    assert not f.stale({**vendored, "_source": {**vendored["_source"], "retrieved": "2026-01-01"}}, served())
    assert f.stale(vendored, served(action="PutStackPolicy"))


if __name__ == "__main__":
    raise SystemExit(pytest.main([__file__, "-q"]))
