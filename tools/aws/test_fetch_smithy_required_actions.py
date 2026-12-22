#!/usr/bin/env python3
"""Tests for fetch_smithy_required_actions.py, on archives laid out as AWS's Smithy API models repository is."""
from __future__ import annotations

import io
import json
import tarfile

import pytest

import fetch_smithy_required_actions as f


def model(namespace: str | None, **operations: dict) -> dict:
    service = {"type": "service", "traits": {"aws.api#service": {"sdkId": "Svc", **(
        {"arnNamespace": namespace} if namespace else {})}}}
    return {"smithy": "2.0", "shapes": {"com.amazonaws.svc#Svc": service, **{
        f"com.amazonaws.svc#{name}": {"type": "operation", "traits": traits} for name, traits in operations.items()}}}


# The head of the models' main branch, as the archive's global pax header names it.
COMMIT = "79d181d32e98412be91ee2ce97236ea94581ca07"


def archive(commit: str | None = COMMIT, **models: dict) -> bytes:
    held = io.BytesIO()
    with tarfile.open(fileobj=held, mode="w:gz", format=tarfile.PAX_FORMAT,
                      pax_headers={"comment": commit} if commit else None) as tar:
        for path, content in {"api-models-aws-main/README.md": b"models", **{
                f"api-models-aws-main/models/{name}/service/2020-01-01/{name}-2020-01-01.json":
                    json.dumps(content).encode() for name, content in models.items()}}.items():
            info = tarfile.TarInfo(path)
            info.size = len(content)
            tar.addfile(info, io.BytesIO(content))
    return held.getvalue()


LAMBDA = model("lambda", CreateWebFunction={"aws.iam#requiredActions": ["lambda:PassNetworkConnector", "iam:PassRole"]},
               PutResourcePolicy={"aws.iam#iamAction": {"requiredActions": ["lambda:AddPermission"]},
                                  "aws.iam#requiredActions": ["lambda:RemovePermission"]},
               GetFunction={"aws.iam#iamAction": {"documentation": "Grants permission to get a function"}})


def test_each_operations_required_actions_are_read_by_its_services_namespace_and_its_name():
    built = f.build(archive(svc=LAMBDA, unnamed=model(None, Run={"aws.iam#requiredActions": ["svc:Other"]})), "abc")
    # An operation requiring nothing, and a model whose service names no namespace, give none.
    assert built["requiredActions"] == {
        "lambda:CreateWebFunction": ["iam:PassRole", "lambda:PassNetworkConnector"],
        "lambda:PutResourcePolicy": ["lambda:AddPermission", "lambda:RemovePermission"]}
    assert built["_source"]["commit"] == "abc"


def test_models_whose_layout_or_traits_changed_are_refused():
    with pytest.raises(ValueError, match="holds no model requiring an action"):
        f.build(archive(svc=model("lambda", GetFunction={})), "abc")
    with pytest.raises(ValueError, match="which are no actions"):
        f.build(archive(svc=model("lambda", Run={"aws.iam#requiredActions": ["PassRole"]})), "abc")


def test_the_file_is_stale_when_the_models_say_something_else():
    vendored = f.build(archive(svc=LAMBDA), "abc")
    assert not f.stale(vendored, archive(svc=LAMBDA), "def")
    changed = model("lambda", CreateWebFunction={"aws.iam#requiredActions": ["iam:PassRole"]})
    assert f.stale(vendored, archive(svc=changed), "def")


def test_the_commit_is_the_one_the_archives_header_names():
    assert f.commit_of(archive(svc=LAMBDA)) == COMMIT


def test_an_archive_naming_no_commit_is_refused():
    with pytest.raises(ValueError, match="names no commit"):
        f.commit_of(archive(commit=None, svc=LAMBDA))


def test_one_download_gives_the_models_and_the_commit_they_are_of():
    asked: list[str] = []

    def fetch(url: str) -> bytes:
        asked.append(url)
        return archive(svc=LAMBDA)

    held, commit = f.fetch_all(fetch)
    assert asked == [f.ARCHIVE]
    assert commit == COMMIT
    assert f.build(held, commit)["_source"]["commit"] == COMMIT


def test_an_archive_without_its_commit_fails_the_verify_run_with_a_line(capsys):
    assert f.main(["--verify"], fetch=lambda url: archive(commit=None, svc=LAMBDA)) == 2
    assert "names no commit" in capsys.readouterr().err
