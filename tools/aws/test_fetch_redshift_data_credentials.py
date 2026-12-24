#!/usr/bin/env python3
"""Tests for fetch_redshift_data_credentials.py, on pages in the Redshift Data API reference's markup."""
from __future__ import annotations

import json

import pytest

import fetch_redshift_data_credentials as f

LISTING = ('<ul class="itemizedlist"><li class="listitem"><p><a href="./API_ExecuteStatement.html">ExecuteStatement</a>'
           '</p></li><li class="listitem"><p><a href="./API_ListTables.html">ListTables</a></p></li>'
           '<li class="listitem"><p><a href="./API_CancelStatement.html">CancelStatement</a></p></li></ul>')
CONNECTS = """<p>Depending on the authorization method, use one of the following combinations:</p>
<ul class="itemizedlist"><li class="listitem">
   <p>AWS Secrets Manager - when connecting to a cluster, provide the <code class="code">secret-arn</code>.</p>
</li><li class="listitem"><p>Temporary credentials - when connecting to your data warehouse, choose one:</p>
   <ul class="itemizedlist"><li class="listitem">
      <p>When connecting to a serverless workgroup, specify the workgroup name and database name. For example,
         <code class="code">arn:iam::123456789012:user:foo</code> has the name <code class="code">IAM:foo</code>.
         Also, permission to call the <code class="code">redshift-serverless:GetCredentials</code> operation is
         required.</p>
   </li><li class="listitem">
      <p>When connecting to a cluster as an IAM identity, specify the cluster identifier and the database name.
         Also, permission to call the <code class="code">redshift:GetClusterCredentialsWithIAM</code> operation is required.</p>
   </li><li class="listitem">
      <p>When connecting to a cluster as a database user, specify the cluster identifier and the database user name.
         Also, permission to call the <code class="code">redshift:GetClusterCredentials</code> operation is required.</p>
   </li></ul>
</li><li class="listitem"><p>Express configuration - to run SQL, omit <code class="code">WorkgroupName</code>. Also,
   permission to call the <code class="code">redshift-serverless:GetCredentials</code> operation is required.</p></li></ul>"""
EXECUTE = f.page_of("ExecuteStatement")
PAGES = {f.OPERATIONS: LISTING, EXECUTE: CONNECTS, f.page_of("ListTables"): CONNECTS,
         f.page_of("CancelStatement"): "<p>Cancels a running query.</p>"}


def test_each_way_of_connecting_gives_the_operation_it_needs():
    built = f.build(PAGES.__getitem__)
    assert built["_source"]["fetcher"] == "tools/aws/fetch_redshift_data_credentials.py"
    assert built["operations"] == ["ExecuteStatement", "ListTables"]
    assert built["credentials"] == {"clusterAsIdentity": "redshift:GetClusterCredentialsWithIAM",
                                    "clusterAsUser": "redshift:GetClusterCredentials",
                                    "workgroup": "redshift-serverless:GetCredentials"}


def test_an_operation_that_starts_to_connect_makes_the_file_stale(monkeypatch, tmp_path):
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "credentials.json")
    assert f.main([], fetch=PAGES.__getitem__) == 0
    assert json.loads(f.OUTPUT.read_text())["operations"] == ["ExecuteStatement", "ListTables"]
    assert f.main(["--verify"], fetch=PAGES.__getitem__) == 0
    assert f.main(["--verify"], fetch={**PAGES, f.page_of("CancelStatement"): CONNECTS}.__getitem__) == 1


@pytest.mark.parametrize("page, content, message", [
    (f.OPERATIONS, "<ul></ul>", "lists no operation"),
    (EXECUTE, CONNECTS.replace("a cluster as an IAM identity", "a cluster by its name"), "its wording changed"),
    (EXECUTE, CONNECTS.replace("When connecting to a cluster as a database user", "For a user"), "its wording changed"),
    (EXECUTE, CONNECTS.replace("operation is required", "operation helps"), "its wording changed"),
    (EXECUTE, CONNECTS.replace("When connecting to", "To connect to"), "its wording changed"),
    (EXECUTE, CONNECTS.replace("GetClusterCredentialsWithIAM", "GetClusterCredentials"), "do not all need the same"),
])
def test_a_page_whose_wording_changed_is_refused(page, content, message):
    with pytest.raises(ValueError, match=message):
        f.build({**PAGES, page: content}.__getitem__)
