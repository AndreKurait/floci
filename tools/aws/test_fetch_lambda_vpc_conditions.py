#!/usr/bin/env python3
"""Tests for fetch_lambda_vpc_conditions.py, on a page with the Lambda guide's sentences about lambda:VpcIds."""
from __future__ import annotations

import json

import pytest

import fetch_lambda_vpc_conditions as f

ROW = ("<li><code>lambda:VpcIds</code> \u2013 Allow or deny one or more VPCs.</li>"
       "<li><code>lambda:SubnetIds</code> \u2013 Allow or deny one or more subnets.</li>")
OPERATIONS = ("<p>The Lambda API operations <a>CreateFunction</a> and <a>UpdateFunctionConfiguration</a> support "
              "these condition keys.</p>")
DERIVED = ("<p>Note that VPC ID is not an input parameter to the CreateFunction or UpdateFunctionConfiguration "
           "request. Lambda retrieves the VPC ID value based on the subnet and security group parameters.</p>")
TIP = ("<div><strong>Tip</strong><p>If your function already includes a VPC configuration from a previous API "
       "request, you can send an UpdateFunctionConfiguration request without the VPC configuration.</p></div>")


def page(*parts: str) -> str:
    return "<html><body>" + "".join(parts) + "</body></html>"


def build(text: str) -> dict:
    return f.build(lambda url: text)


def test_the_key_is_read_with_its_row_and_the_operations_the_guide_names():
    key = build(page(ROW, OPERATIONS, DERIVED, TIP))["keys"][0]
    assert key["key"] == "lambda:VpcIds"
    assert key["row"] == "Allow or deny one or more VPCs."
    assert key["operations"] == ["CreateFunction", "UpdateFunctionConfiguration"]


def test_the_value_is_the_vpc_of_the_subnets_the_request_names_and_the_stored_vpc_when_it_names_none():
    vpc_of = build(page(ROW, OPERATIONS, DERIVED, TIP))["keys"][0]["vpcOf"]
    assert vpc_of == {"subnets": "VpcConfig.SubnetIds", "absent": "VpcConfig",
                      "stored": ["UpdateFunctionConfiguration"]}


def test_the_stored_operation_is_the_one_the_tip_names():
    tip = TIP.replace("UpdateFunctionConfiguration request", "UpdateFunctionCode request")
    vpc_of = build(page(ROW, OPERATIONS, DERIVED, tip))["keys"][0]["vpcOf"]
    assert vpc_of["stored"] == ["UpdateFunctionCode"]


def test_the_sentences_are_copied_as_the_page_gives_them():
    sentences = build(page(ROW, OPERATIONS, DERIVED, TIP))["keys"][0]["sentences"]
    assert sentences["derived"] == ("Lambda retrieves the VPC ID value based on the subnet and security group "
                                    "parameters.")
    assert sentences["tip"].startswith("If your function already includes a VPC configuration")


@pytest.mark.parametrize("missing", ["row", "operations", "derived", "tip"])
def test_a_page_whose_layout_changed_is_refused(missing):
    parts = {"row": ROW, "operations": OPERATIONS, "derived": DERIVED, "tip": TIP}
    del parts[missing]
    with pytest.raises(ValueError, match="layout changed"):
        build(page(*parts.values()))


def test_a_vendored_file_that_says_something_else_is_stale(tmp_path, monkeypatch):
    vendored = tmp_path / "lambda-vpc-condition-keys.json"
    monkeypatch.setattr(f, "OUTPUT", vendored)
    vendored.write_text(json.dumps(build(page(ROW, OPERATIONS, DERIVED, TIP))), encoding="utf-8")
    assert f.main(["--verify"], fetch=lambda url: page(ROW, OPERATIONS, DERIVED, TIP)) == 0
    changed = page(ROW, OPERATIONS, DERIVED, TIP.replace("UpdateFunctionConfiguration", "UpdateFunctionCode"))
    assert f.main(["--verify"], fetch=lambda url: changed) == 1
