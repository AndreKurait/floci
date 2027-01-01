#!/usr/bin/env python3
"""Tests for vendored_sources.py, the flow every fetcher using it shares, through each of them and on its own."""

from __future__ import annotations

import io
import json
import urllib.error

import pytest

import fetch_bedrock_guardrail_permissions
import fetch_bedrock_managed_agents_routes
import fetch_bedrock_prompt_permissions
import fetch_bedrock_reranking_permissions
import fetch_bedrock_responses_routes
import fetch_bedrock_scope_permissions
import fetch_cli_examples
import fetch_codedeploy_deployment_permissions
import fetch_dynamodb_global_tables_permissions
import fetch_dynamodb_request_keys
import fetch_dynamodb_required_permissions
import fetch_dynamodb_stream_view_type
import fetch_dynamodb_throttling
import fetch_elbv2_cognito_permissions
import fetch_glue_iceberg_rest_translations
import fetch_guide_permissions
import fetch_iam_access_denied_messages
import fetch_iam_principal_types
import fetch_instance_scheduler_permissions
import fetch_lambda_permissions
import fetch_lambda_source_refusals
import fetch_logs_http_endpoints
import fetch_pi_iam
import fetch_rds_blue_green_permissions
import fetch_redshift_data_credentials
import fetch_iam_slr_refusals
import fetch_resource_policy_requirements
import fetch_s3tables_conditions
import fetch_s3tables_iceberg_rest_members
import fetch_s3tables_iceberg_rest_translations
import fetch_service_authorization_tagging
import fetch_ses_override_permissions
import fetch_tagging_api_exceptions
import fetch_tagging_api_permissions
import http_fetch
import vendored_sources

FETCHERS = (fetch_bedrock_guardrail_permissions, fetch_bedrock_managed_agents_routes, fetch_bedrock_prompt_permissions,
            fetch_bedrock_reranking_permissions, fetch_bedrock_responses_routes, fetch_bedrock_scope_permissions,
            fetch_cli_examples, fetch_codedeploy_deployment_permissions, fetch_dynamodb_global_tables_permissions,
            fetch_dynamodb_request_keys, fetch_dynamodb_required_permissions,
            fetch_dynamodb_stream_view_type, fetch_dynamodb_throttling, fetch_elbv2_cognito_permissions,
            fetch_glue_iceberg_rest_translations, fetch_guide_permissions,
            fetch_iam_access_denied_messages, fetch_iam_principal_types, fetch_iam_slr_refusals,
            fetch_instance_scheduler_permissions, fetch_lambda_permissions, fetch_lambda_source_refusals,
            fetch_logs_http_endpoints, fetch_rds_blue_green_permissions, fetch_redshift_data_credentials,
            fetch_resource_policy_requirements, fetch_s3tables_conditions,
            fetch_s3tables_iceberg_rest_members, fetch_s3tables_iceberg_rest_translations,
            fetch_service_authorization_tagging, fetch_tagging_api_exceptions, fetch_tagging_api_permissions)


def unreachable(url: str) -> str:
    raise OSError("offline")


@pytest.mark.parametrize("fetch", [vendored_sources.fetch_url, fetch_pi_iam.fetch_url,
                                   fetch_ses_override_permissions.fetch_url])
def test_a_fetcher_reading_a_page_as_text_asks_again_for_a_refused_one(fetch, monkeypatch):
    url = "https://docs.aws.amazon.com/service/latest/page.html"
    answers = [urllib.error.HTTPError(url, 503, "refused", {}, None), io.BytesIO("the page\u2019s text".encode("utf-8"))]
    asked: list[tuple[str, str]] = []
    slept: list[float] = []

    def opener(request, timeout):
        asked.append((request.full_url, request.get_header("User-agent")))
        answer = answers.pop(0)
        if isinstance(answer, Exception):
            raise answer
        return answer

    monkeypatch.setattr(http_fetch.urllib.request, "urlopen", opener)
    monkeypatch.setattr(http_fetch.time, "sleep", slept.append)

    assert fetch(url) == "the page\u2019s text"
    assert slept == [1.0]
    assert asked == [(url, "floci-tools")] * 2


@pytest.mark.parametrize("fetcher", FETCHERS, ids=lambda fetcher: fetcher.__name__)
@pytest.mark.parametrize("argv", [[], ["--verify"]])
def test_an_unreachable_source_fails_with_its_own_status_and_writes_nothing(fetcher, argv, monkeypatch, tmp_path):
    monkeypatch.setattr(fetcher, "OUTPUT", tmp_path / "vendored.json")
    assert fetcher.main(argv, fetch=unreachable) == 2
    assert not (tmp_path / "vendored.json").exists()


def test_a_file_is_stale_once_a_field_it_compares_differs_its_date_aside():
    vendored = {"_source": {"retrieved": "2000-01-01"}, "kept": 1, "other": 2}
    assert not vendored_sources.stale(vendored, {"_source": {}, "kept": 1, "other": 3}, ("kept",))
    assert vendored_sources.stale(vendored, {"_source": {}, "kept": 1, "other": 3}, ("kept", "other"))


def test_the_file_is_written_from_every_source_read_and_then_verified_against_them(monkeypatch, tmp_path, capsys):
    monkeypatch.setattr(vendored_sources, "REPO_ROOT", tmp_path)
    output = tmp_path / "vendored.json"
    served = {"a": "1", "b": "2"}

    def run(argv: list[str]) -> int:
        return vendored_sources.run(argv, "Vendor a and b.", "/x/fetch_ab.py", output, ("a", "b"), ("sum",),
                                    served.__getitem__, lambda fetch: {"sum": int(fetch("a")) + int(fetch("b"))},
                                    "the pages", "ab-sync", lambda built: f"sum {built['sum']}")

    assert run([]) == 0
    assert json.loads(output.read_text()) == {"sum": 3}
    assert run(["--verify"]) == 0
    served["b"] = "5"
    assert run(["--verify"]) == 1
    assert "vendored.json no longer matches the pages: run tools/aws/fetch_ab.py and then make ab-sync" in (
        capsys.readouterr().err)


def test_a_file_the_code_reads_names_no_make_target_to_run_after(monkeypatch, tmp_path, capsys):
    monkeypatch.setattr(vendored_sources, "REPO_ROOT", tmp_path)
    output = tmp_path / "vendored.json"
    output.write_text(json.dumps({"sum": 0}))
    assert vendored_sources.run(["--verify"], "Vendor a.", "/x/fetch_a.py", output, ("a",), ("sum",),
                                {"a": "1"}.__getitem__, lambda fetch: {"sum": int(fetch("a"))}, "the pages", None,
                                lambda built: "") == 1
    assert capsys.readouterr().err.rstrip().endswith("no longer matches the pages: run tools/aws/fetch_a.py")


def test_sources_a_function_reads_are_the_pages_one_leads_to(monkeypatch, tmp_path):
    monkeypatch.setattr(vendored_sources, "REPO_ROOT", tmp_path)
    output = tmp_path / "vendored.json"
    served = {"index": "a b", "a": "1", "b": "2"}

    def read(fetch) -> dict[str, str]:
        return {url: fetch(url) for url in ["index", *fetch("index").split()]}

    def run(argv: list[str], fetch) -> int:
        return vendored_sources.run(argv, "Vendor the pages an index lists.", "/x/fetch_index.py", output, read,
                                    ("sum",), fetch, lambda pages: {"sum": sum(int(pages(url))
                                                                               for url in pages("index").split())},
                                    "the pages", None, lambda built: f"sum {built['sum']}")

    assert run([], served.__getitem__) == 0
    assert json.loads(output.read_text()) == {"sum": 3}
    served["index"] = "a"
    assert run(["--verify"], served.__getitem__) == 1
    assert run(["--verify"], unreachable) == 2


def test_each_member_has_a_line_and_the_last_no_comma():
    assert vendored_sources.member_lines({"A": {"type": "string"}, "B": [1, 2]}, "    ") == [
        '    "A": {"type": "string"},', '    "B": [1, 2]']
    assert vendored_sources.member_lines({}, "  ") == []
