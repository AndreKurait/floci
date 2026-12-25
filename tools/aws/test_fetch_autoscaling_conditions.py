#!/usr/bin/env python3
"""Tests for fetch_autoscaling_conditions.py, on pages in the Service Authorization Reference's and the Auto Scaling API
reference's markup."""
from __future__ import annotations

import pytest

import fetch_autoscaling_conditions as f

METADATA_KEYS = ("MetadataHttpTokens", "MetadataHttpEndpoint", "MetadataHttpPutResponseHopLimit")


def key_row(name: str, said: str) -> str:
    return f'<tr><td><p><a>autoscaling:{name}</a></p></td><td><p>{said}</p></td><td><p>String</p></td></tr>'


def action_row(action: str, keys: tuple[str, ...]) -> str:
    listed = "".join(f"<p><a>autoscaling:{key}</a></p>" for key in keys)
    return (f'<tr><td><p><a>{action}</a></p></td><td><p>Grants permission</p></td><td><p>launchConfiguration*</p>'
            f'</td><td>{listed}</td><td><p>Write</p></td></tr>')


# The operations table names CreateLaunchConfiguration too, with its own cells and no keys of the metadata kind.
OPERATIONS_ROW = ('<tr><td><p>CreateLaunchConfiguration</p></td><td><p>autoscaling:CreateLaunchConfiguration</p></td>'
                  '<td><p>iam:PassRole</p></td><td><p>Write</p></td></tr>')

SAID = {"MetadataHttpTokens": "Filters access based on whether tokens are required",
        "MetadataHttpEndpoint": "Filters access based on whether the HTTP endpoint is enabled",
        "MetadataHttpPutResponseHopLimit": "Filters access based on the allowed number of hops"}


def reference(create: tuple[str, ...] = METADATA_KEYS, update: tuple[str, ...] = ()) -> str:
    keys = "".join(key_row(name, SAID[name]) for name in METADATA_KEYS)
    actions = (action_row("CreateLaunchConfiguration", ("ImageId", *create)) + OPERATIONS_ROW
               + action_row("UpdateAutoScalingGroup", ("ImageId", *update)))
    return f"<table>{keys}</table><table>{actions}</table>"


API = ('<p>MetadataOptions The metadata options for the instances. Required: No Type: InstanceMetadataOptions object'
       '</p>')
METADATA = ("<p>HttpTokens The state of token usage for your instance metadata requests.</p>"
            "<p>HttpEndpoint This parameter enables or disables the HTTP metadata endpoint on your instances.</p>"
            "<p>HttpPutResponseHopLimit The desired HTTP PUT response hop limit for instance metadata requests.</p>")


def built(page: str | None = None, api: str = API, metadata: str = METADATA) -> list[dict]:
    pages = {f.PAGE: reference() if page is None else page, f.CREATE: api, f.METADATA: metadata}
    return f.build(pages.__getitem__)["keys"]


def test_each_metadata_key_is_paired_with_the_member_of_its_options():
    keys = {entry["key"]: entry for entry in built()}
    assert sorted(keys) == [f"autoscaling:{name}" for name in sorted(METADATA_KEYS)]
    assert keys["autoscaling:MetadataHttpTokens"]["request"] == {
        "CreateLaunchConfiguration": {"paths": ["MetadataOptions.HttpTokens"]}}
    assert keys["autoscaling:MetadataHttpEndpoint"]["member"] == "MetadataOptions.HttpEndpoint"
    assert keys["autoscaling:MetadataHttpPutResponseHopLimit"]["member"] == "MetadataOptions.HttpPutResponseHopLimit"
    assert all("form" not in entry for entry in keys.values())


def test_the_update_action_gives_no_metadata_key_and_is_not_read():
    # AWS's row for UpdateAutoScalingGroup names no metadata key, so each key is read for CreateLaunchConfiguration.
    assert all(list(entry["request"]) == ["CreateLaunchConfiguration"] for entry in built(reference(update=())))


def test_a_key_the_create_action_does_not_give_is_refused():
    with pytest.raises(ValueError, match="not the three metadata keys"):
        built(reference(create=("MetadataHttpTokens", "MetadataHttpEndpoint")))


def test_each_key_row_is_copied_as_the_reference_gives_it():
    rows = {entry["key"]: entry["row"] for entry in built()}
    assert rows["autoscaling:MetadataHttpTokens"] == SAID["MetadataHttpTokens"]
    assert rows["autoscaling:MetadataHttpPutResponseHopLimit"] == SAID["MetadataHttpPutResponseHopLimit"]


def test_options_that_are_no_longer_an_object_are_refused():
    with pytest.raises(ValueError, match="InstanceMetadataOptions object"):
        built(api="<p>MetadataOptions The metadata options. Type: string</p>")


def test_a_member_the_options_no_longer_give_is_refused():
    with pytest.raises(ValueError, match="no longer gives HttpTokens"):
        built(metadata=METADATA.replace("HttpTokens The state", "Tokens The state"))


def test_a_reference_with_no_actions_table_row_for_create_is_refused():
    with pytest.raises(ValueError, match="gives no keys for CreateLaunchConfiguration"):
        built(f"<table>{''.join(key_row(name, SAID[name]) for name in METADATA_KEYS)}</table>")


def test_keys_the_update_row_gave_would_still_be_read_for_the_create_action_alone():
    assert all(list(entry["request"]) == ["CreateLaunchConfiguration"]
               for entry in built(reference(update=METADATA_KEYS)))
