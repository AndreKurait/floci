#!/usr/bin/env python3
"""Tests for fetch_batch_conditions.py, on pages in the Service Authorization Reference's, the AWS Batch API reference's
and its user guide's markup."""
from __future__ import annotations

import pytest

import fetch_batch_conditions as f

IMAGE = "Filters access by the image used to start a container"
ROWS = {"batch:AWSLogsStreamPrefix": "Filters access by the awslogs log stream prefix",
        "batch:EKSImage": IMAGE + " for an Amazon EKS job",
        "batch:EKSRunAsUser": "Filters access by the specified user numeric ID (uid) used to start a a container in an "
                              "Amazon EKS job",
        "batch:Image": IMAGE,
        "batch:ShareIdentifier": "Filters access by the shareIdentifier used inside submit job"}
TYPES = {"ContainerProperties": ["image", "logConfiguration"], "TaskContainerProperties": ["image", "name"],
         "LogConfiguration": ["logDriver", "options"], "EksPodProperties": ["containers"],
         "EksMetadata": ["namespace"], "EksPodSecurityContext": ["runAsUser"], "EksContainer": ["image", "name"],
         "EksContainerSecurityContext": ["runAsUser"]}
PARAMETERS = {"SubmitJob": ["jobName", "shareIdentifier"], "SubmitServiceJob": ["shareIdentifier"],
              "UpdateServiceJob": ["jobId"]}
OPTIONS = ("awslogs-group", "awslogs-stream-prefix")


def row(first: str, second: str) -> str:
    return f'<tr><td><a id="key-{first}">{first}</a></td><td><p>{second}</p></td><td>String</td></tr>'


def reference(rows: dict[str, str]) -> str:
    # A row of the table of actions whose first cell is a dependent action is no key's.
    return ("<table>" + row("batch:TagResource", "Tagging, Write") + "</table><table>"
            + "".join(row(key, said) for key, said in rows.items()) + "</table>")


def pages(rows=None, types=None, parameters=None, options=OPTIONS) -> dict[str, str]:
    given = {f.PAGE: reference(ROWS if rows is None else rows),
             f.AWSLOGS_PAGE: "".join(f'<dt><span class="term"><code class="code">{name}</code></span></dt>'
                                     for name in options)}
    for name, members in (TYPES | (types or {})).items():
        given[f"{f.API}{name}.html"] = "".join(f'<dt id="Batch-Type-{name}-{member}">' for member in members)
    for name, members in (PARAMETERS | (parameters or {})).items():
        given[f"{f.API}{name}.html"] = "".join(f'<dt id="Batch-{name}-request-{member}">' for member in members)
    return given


def test_each_key_is_given_the_members_named_as_it_is_with_its_row():
    keys = {entry["key"]: entry for entry in f.build(pages().__getitem__)["keys"]}
    assert keys == {
        "batch:AWSLogsStreamPrefix": {"key": "batch:AWSLogsStreamPrefix", "types": {"LogConfiguration": "options"},
                                      "entry": "awslogs-stream-prefix", "row": ROWS["batch:AWSLogsStreamPrefix"]},
        "batch:EKSImage": {"key": "batch:EKSImage", "types": {"EksContainer": "image"},
                           "row": ROWS["batch:EKSImage"]},
        "batch:EKSRunAsUser": {"key": "batch:EKSRunAsUser",
                               "types": {"EksContainerSecurityContext": "runAsUser",
                                         "EksPodSecurityContext": "runAsUser"}, "row": ROWS["batch:EKSRunAsUser"]},
        "batch:Image": {"key": "batch:Image",
                        "types": {"ContainerProperties": "image", "TaskContainerProperties": "image"}, "row": IMAGE},
        "batch:ShareIdentifier": {"key": "batch:ShareIdentifier", "member": "shareIdentifier",
                                  "operations": ["SubmitJob", "SubmitServiceJob"],
                                  "row": ROWS["batch:ShareIdentifier"]}}


def test_a_page_whose_layout_changed_is_refused():
    with pytest.raises(ValueError, match="no table of condition keys"):
        f.build(pages(rows={}).__getitem__)
    # A key of an Amazon EKS job by its name alone, or by its row alone.
    with pytest.raises(ValueError, match="does not agree with"):
        f.build(pages(rows=ROWS | {"batch:EKSImage": IMAGE}).__getitem__)
    with pytest.raises(ValueError, match="does not agree with"):
        f.build(pages(rows=ROWS | {"batch:Image": ROWS["batch:EKSImage"]}).__getitem__)
    with pytest.raises(ValueError, match="lists no option awslogs-stream-prefix"):
        f.build(pages(options=("awslogs-group",)).__getitem__)
    with pytest.raises(ValueError, match="gives EksMetadata no members"):
        f.build(pages(types={"EksMetadata": []}).__getitem__)


def test_a_key_no_page_has_a_member_for_or_two_kinds_of_page_do_is_refused():
    with pytest.raises(ValueError, match="batch:Token the members {} of its data types and {} of its requests"):
        f.build(pages(rows=ROWS | {"batch:Token": "Filters access by the token"}).__getitem__)
    with pytest.raises(ValueError, match="batch:Image the members"):
        f.build(pages(parameters={"SubmitJob": ["image", "shareIdentifier"]}).__getitem__)


def test_the_file_is_stale_when_the_pages_say_something_else():
    vendored = f.build(pages().__getitem__)
    assert not f.stale(vendored, *(pages()[url] for url in f.PAGES))
    changed = pages(types={"TaskContainerProperties": ["name"]})
    assert f.stale(vendored, *(changed[url] for url in f.PAGES))
