#!/usr/bin/env python3
"""Tests for fetch_acm_conditions.py, on pages in AWS's markup and a model in botocore's."""
from __future__ import annotations

import json

import pytest

import fetch_acm_conditions as f

REVOKE, DELETE, TAG = "RevokeCertificate", "DeleteCertificate", "AddTagsToCertificate"
METHOD, ORIGIN = "acm:ValidationMethod", "acm:CertificateKeyPairOrigin"
RECORDED = {"type": "certificate", "answer": f.DESCRIBE, "path": "Certificate.CertificateKeyPairOrigin"}
READINGS = {
    METHOD: {"row": "The method. Default 'EMAIL'",
             "requests": {f.REQUEST: {"paths": ["ValidationMethod"]},
                          f.UPDATE: {"paths": ["Options.ValidationMethod"]}},
             "default": "EMAIL"},
    ORIGIN: {"row": "The origin", "values": {f.REQUEST: "AWS_MANAGED"}, "recorded": RECORDED,
             "sentences": [(f.GUIDE_PAGE, "the value is read from the existing certificate.")]}}
MODEL = {
    "operations": {**{name: {"input": {"shape": name + "Request"}} for name in (f.REQUEST, f.UPDATE, REVOKE, TAG)},
                   f.DESCRIBE: {"input": {"shape": REVOKE + "Request"}, "output": {"shape": "Described"}}},
    "shapes": {
        f.REQUEST + "Request": {"members": {"ValidationMethod": {"shape": "String"}, "Options": {"shape": "Options"}}},
        f.UPDATE + "Request": {"members": {"CertificateArn": {"shape": "String"}, "Options": {"shape": "Options"}}},
        REVOKE + "Request": {"members": {"CertificateArn": {"shape": "String"}}},
        TAG + "Request": {"members": {"CertificateArn": {"shape": "String"}}},
        "Described": {"type": "structure", "members": {"Certificate": {"shape": "Detail"}}},
        "Detail": {"type": "structure", "members": {"CertificateKeyPairOrigin": {"shape": "String"},
                                                    "Options": {"shape": "Options"}}},
        "Options": {"type": "structure", "members": {"ValidationMethod": {"shape": "String"}}},
        "String": {"type": "string"}}}
REFERENCE = {
    "ConditionKeys": [{"Name": "aws:TagKeys"}, *({"Name": key} for key in (*READINGS, *sorted(f.OTHERS)))],
    "Resources": [{"Name": "certificate"}],
    "Actions": [
        {"Name": f.REQUEST, "ActionConditionKeys": [METHOD, ORIGIN]},
        {"Name": f.UPDATE, "ActionConditionKeys": [METHOD], "Resources": [{"Name": "certificate"}]},
        # Listed by the reference and not in botocore.
        {"Name": DELETE, "ActionConditionKeys": [ORIGIN], "Resources": [{"Name": "certificate"}]},
        *({"Name": name, "ActionConditionKeys": [ORIGIN], "Resources": [{"Name": "certificate"}]}
          for name in (TAG, REVOKE))]}


def pages(**rows: str) -> dict[str, str]:
    given = {key: reading["row"] for key, reading in READINGS.items()} | rows
    return {f.KEYS_PAGE: "<table>" + "".join(f"<tr><td><a>{key}</a></td><td>{row}</td><td>String</td></tr>"
                                             for key, row in given.items()) + "</table>",
            f.REFERENCE: json.dumps(REFERENCE),
            f.GUIDE_PAGE: "<p>For <code>RevokeCertificate</code>, the value is read from the existing certificate.</p>"}


def entries() -> dict[str, dict]:
    return {entry["key"]: entry for entry in f.build(pages(), MODEL, READINGS)["keys"]}


def test_a_key_is_read_from_the_member_each_operation_has_for_it():
    # The request's Options hold a ValidationMethod too, which the reading does not name for it.
    assert entries()[METHOD] == {
        "key": METHOD, "request": {f.REQUEST: {"paths": ["ValidationMethod"]},
                                   f.UPDATE: {"paths": ["Options.ValidationMethod"]}},
        "default": "EMAIL", "row": "The method. Default 'EMAIL'"}


def test_a_key_of_the_stored_certificate_is_read_on_the_other_operations_botocore_has():
    assert entries()[ORIGIN] == {
        "key": ORIGIN, "operationValues": {f.REQUEST: "AWS_MANAGED"},
        "recorded": {"type": "certificate", "member": "CertificateKeyPairOrigin", "operations": [TAG, REVOKE]},
        "row": "The origin",
        "sentences": [{"source": f.GUIDE_PAGE, "sentence": "the value is read from the existing certificate."}]}


@pytest.mark.parametrize("changed, problem", [
    ({"recorded": {**RECORDED, "path": "Certificate.Origin"}}, "answers no Certificate.Origin"),
    ({"recorded": {**RECORDED, "path": "Certificate.Options"}}, "answers Certificate.Options as a structure"),
    ({"values": {f.UPDATE: "AWS_MANAGED"}}, "not on \\['UpdateCertificateOptions'\\]"),
    ({"values": dict.fromkeys((f.REQUEST, TAG, REVOKE), "AWS_MANAGED")}, "and other operations"),
    ({"sentences": [(f.GUIDE_PAGE, "the value is always AWS_MANAGED")]}, "its wording changed"),
    ({"row": "Another"}, "says acm:CertificateKeyPairOrigin \"The origin\", not \"Another\"")])
def test_a_reading_aws_does_not_give_is_refused(changed, problem):
    with pytest.raises(ValueError, match=problem):
        f.build(pages(), MODEL, {**READINGS, ORIGIN: {**READINGS[ORIGIN], **changed}})


def test_a_key_defined_without_a_reading_is_refused():
    with pytest.raises(ValueError, match="without a reading"):
        f.build(pages(), MODEL, {ORIGIN: READINGS[ORIGIN]})


def test_the_domains_of_a_stored_certificate_are_not_read():
    # The reference lists acm:DomainNames on an export and a revocation too, and no page says what it holds there.
    vendored = {entry["key"]: entry for entry in json.loads(f.OUTPUT.read_text(encoding="utf-8"))["keys"]}
    assert vendored["acm:DomainNames"]["request"] == {f.REQUEST: {"paths": ["DomainName", "SubjectAlternativeNames"]}}


def test_main_writes_the_file_and_verify_refuses_a_page_that_moved(tmp_path, monkeypatch):
    output = tmp_path / "acm-condition-keys.json"
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", output)
    monkeypatch.setattr(f, "build", lambda given, model: {"_source": {}, "keys": given[f.KEYS_PAGE]})
    monkeypatch.setattr(f, "acm_model", lambda: MODEL)
    assert f.main([], lambda url: "a") == 0
    assert f.main(["--verify"], lambda url: "a") == 0
    assert f.main(["--verify"], lambda url: "b") == 1


def test_the_pages_are_taken_one_by_one_as_the_generator_gives_them(monkeypatch):
    monkeypatch.setattr(f, "acm_model", lambda: MODEL)
    monkeypatch.setattr(f, "READINGS", READINGS)
    given = pages()
    vendored = f.build(given, MODEL)
    assert f.fetch_all(given.__getitem__) == tuple(given[page] for page in f.PAGES)
    assert not f.stale(vendored, *(given[page] for page in f.PAGES))
    assert f.stale({**vendored, "keys": []}, *(given[page] for page in f.PAGES))
