#!/usr/bin/env python3
"""Tests for fetch_securityhub_conditions.py, on pages in the markup of the three AWS guides."""
from __future__ import annotations

import pytest

import fetch_securityhub_conditions as f

KEY = "securityhub:ASFFSyntaxPath/"
ROWS = {KEY + "${ASFFSyntaxPath}": "Filters access by the specified fields and values in the request",
        "securityhub:TargetAccount": "Filters access by the AwsAccountId field that is specified in the request"}
SPECIFIC = ("include one or more specific ASFF fields in your IAM policy rather than a\n   parent-level field. For example, "
            "to restrict access to the <code>Workflow.Status</code> field, you must include <code>\n"
            " securityhub:ASFFSyntaxPath/Workflow.Status</code> in your policy instead of the <code>Workflow</code> "
            "parent-level field.")
UPDATED = {"Confidence": "Integer", "Note": '<a href="./API_NoteUpdate.html">NoteUpdate</a> object',
           "RelatedFindings": 'Array of <a href="./API_RelatedFinding.html">RelatedFinding</a> objects',
           "Types": "Array of strings", "UserDefinedFields": "String to string map",
           "Workflow": '<a href="./API_WorkflowUpdate.html">WorkflowUpdate</a> object'}


def members(of: str, types: dict[str, str]) -> str:
    return "".join(f'<dt id="securityhub-{of}-{name}"><b>{name}</b></dt><dd><p>What it is.</p><p>Type: {typed}</p>'
                   f'<p>Required: No</p></dd>' for name, typed in types.items())


def pages(rows=None, specific=SPECIFIC, updated=None, listed=None) -> dict[str, str]:
    updated = updated or UPDATED
    fields = "".join(f'<li class="listitem"><p><code>{name}</code></p></li>' for name in listed or updated)
    return {
        f.PAGE: "<table>" + "".join(f"<tr><td>{key}</td><td>{said}</td><td>String</td></tr>"
                                    for key, said in (rows or ROWS).items()) + "</table>",
        f.GUIDE: f"<p>Customers can use it to update the following fields\n and objects:</p><ul>{fields}</ul><p>{specific}</p>",
        f.API.format(f.UPDATE): members(f.UPDATE + "-request", {
            "FindingIdentifiers": "Array of <a>AwsSecurityFindingIdentifier</a> objects", **updated}),
        f.API.format(f.IMPORT): members(f.IMPORT + "-request", {
            "Findings": "Array of <a>AwsSecurityFinding</a> objects"}),
        f.API.format("NoteUpdate"): members("Type-NoteUpdate", {"Text": "String", "UpdatedBy": "String"}),
        f.API.format("RelatedFinding"): members("Type-RelatedFinding", {"Id": "String", "ProductArn": "String"}),
        f.API.format("SeverityUpdate"): members("Type-SeverityUpdate", {"Label": "String"}),
        f.API.format("WorkflowUpdate"): members("Type-WorkflowUpdate", {"Status": "String"}),
    }


def test_each_specific_field_an_update_gives_has_a_key_of_its_own():
    keys = {entry["key"]: (entry["operation"], entry["path"]) for entry in f.build(pages().__getitem__)["keys"]}
    assert keys.pop("securityhub:TargetAccount") == ("BatchImportFindings", "Findings.*.AwsAccountId")
    assert {operation for operation, _ in keys.values()} == {"BatchUpdateFindings"}
    # A field of an object by its own path and not by its parent's, one of each object of a list, and a map's values.
    assert {key[len(KEY):]: path for key, (_, path) in keys.items()} == {
        "Confidence": "Confidence", "Note.Text": "Note.Text", "Note.UpdatedBy": "Note.UpdatedBy",
        "RelatedFindings.Id": "RelatedFindings.*.Id", "RelatedFindings.ProductArn": "RelatedFindings.*.ProductArn",
        "Types": "Types", "UserDefinedFields": "UserDefinedFields.*", "Workflow.Status": "Workflow.Status"}


@pytest.mark.parametrize("changed", [
    {"rows": {**ROWS, "securityhub:TargetAccount": "Filters access by the account"}},
    {"rows": {"securityhub:TargetAccount": ROWS["securityhub:TargetAccount"]}},
    {"specific": "include any field"},
    {"listed": ["Confidence", "Note"]},
    {"updated": {**UPDATED, "Severity": "<a>Other</a> object"}},
    {"updated": {"Confidence": "Integer"}},
], ids=str)
def test_pages_that_say_something_else_are_refused(changed):
    with pytest.raises(ValueError):
        f.build(pages(**changed).__getitem__)


def test_the_file_is_stale_when_a_page_says_something_else():
    vendored = f.build(pages().__getitem__)
    assert not f.stale(vendored, *(pages()[page] for page in f.PAGES))
    shorter = pages(updated={name: typed for name, typed in UPDATED.items() if name != "Types"})
    assert f.stale(vendored, *(shorter[page] for page in f.PAGES))
