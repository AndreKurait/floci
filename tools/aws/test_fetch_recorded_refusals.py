#!/usr/bin/env python3
"""Tests for fetch_recorded_refusals.py, on checks as AWS's evaluation suite writes them and logs as CloudTrail does."""
from __future__ import annotations

import gzip
import io
import json
import tarfile

import pytest

import fetch_recorded_refusals as f

DENIED = '''"""list-users-denied."""
def run(ctx):
    """User: x is not authorized to perform: iam:ListUsers on resource: arn:aws:iam::1:documented/"""
    iam = ctx.client("iam")
    path = f"/{ctx.unique_name('p')}/"
    iam.create_user(UserName=ctx.unique_name("u"), Path=path)
    account = ctx.account
    got = _refusal(lambda: iam.list_users(PathPrefix=path))
    assert got == (
        f"User: {ctx.arn} is not authorized to perform: iam:ListUsers on resource: "
        f"arn:aws:iam::{account}:user{path} with an explicit deny in an identity-based policy"
    )
'''


def message(resource: str, before: str = "") -> str:
    return (f'def run(ctx):\n    {before or "pass"}\n    assert got == f"User: {{ctx.arn}} is not authorized to perform: '
            f'svc:ListThings on resource: {resource} because no identity-based policy allows it"\n')


def test_a_value_a_check_passes_the_refused_operation_is_the_member_it_passes_it_as():
    assert f.suite_refusals({"behavioral/iam/a.py": DENIED}) == {
        "iam:ListUsers": {"arn:${Partition}:iam::${Account}:user${PathPrefix}": "behavioral/iam/a.py"}}


@pytest.mark.parametrize("resource, recorded", [
    ("arn:aws:svc:{ctx.region}:{ctx.account}:thing/*", "arn:${Partition}:svc:${Region}:${Account}:thing/*"),
    ("arn:{partition}:svc:{ctx.region}:{ctx.account}:*", "arn:${Partition}:svc:${Region}:${Account}:*"),
    ("arn:aws:svc::{ctx.account}:thing/", "arn:${Partition}:svc::${Account}:thing/"),
    ("arn:aws:svc:{ctx.region}:{ctx.account}:thing:null:part:",
     "arn:${Partition}:svc:${Region}:${Account}:thing:null:part:"),
    # A value no call of the operation is given, a name the check writes itself and `*` name no resource of any request.
    ("arn:aws:svc:{ctx.region}:{ctx.account}:thing/{made}", None),
    ("arn:aws:svc:{ctx.region}:{ctx.account}:thing/my-own", None),
    ("*", None)])
def test_a_resource_is_read_where_it_names_every_one_of_a_type(resource: str, recorded: str | None):
    found = f.suite_refusals({"behavioral/svc/a.py": message(resource)})
    assert found == ({"svc:ListThings": {recorded: "behavioral/svc/a.py"}} if recorded else {})


def test_a_value_passed_to_another_operation_alone_names_no_member():
    named = "arn:aws:svc:{ctx.region}:{ctx.account}:thing/{name}"
    assert f.suite_refusals({"a.py": message(named, "svc.create_thing(Name=name)")}) == {}
    assert f.suite_refusals({"a.py": message(named, "svc.list_things(ThingName=name)")}) == {
        "svc:ListThings": {"arn:${Partition}:svc:${Region}:${Account}:thing/${ThingName}": "a.py"}}


@pytest.mark.parametrize("action, method", [
    ("ListUsers", "list_users"), ("ListMFADevices", "list_mfa_devices"), ("DescribeDBInstances", "describe_db_instances"),
    ("ListSAMLProviders", "list_saml_providers")])
def test_an_action_is_the_method_botocore_names_its_operation_by(action: str, method: str):
    assert f.method(action) == method


def logs(*records: tuple[str, str]) -> bytes:
    """An archive of one log file holding a refusal of ListThings at each time on each resource, `` for one naming
    none, beside a call that was not refused and a file of another kind."""
    events = [{"eventTime": time, "eventName": "ListThings", "errorMessage": (
        "User: arn:aws:iam::111122223333:user/x is not authorized to perform: svc:ListThings"
        + (f" on resource: {resource}" if resource else ""))} for time, resource in records]
    events.append({"eventTime": "2020-01-01T00:00:00Z", "eventName": "ListThings"})
    packed = io.BytesIO()
    with tarfile.open(fileobj=packed, mode="w") as tar:
        for name, content in (("logs/a.json.gz", gzip.compress(json.dumps({"Records": events}).encode())),
                              ("logs/._a.json.gz", b"not a log"), ("logs/readme.txt", b"not a log")):
            member = tarfile.TarInfo(name)
            member.size = len(content)
            tar.addfile(member, io.BytesIO(content))
    return packed.getvalue()


EVERY = "arn:aws:svc:us-west-2:111122223333:thing/*"
RECORDED = "arn:${Partition}:svc:${Region}:${Account}:thing/*"


def test_the_newest_record_counts_once_every_one_since_the_first_naming_its_resource_does():
    assert f.log_refusals(logs(("2018-01-01T00:00:00Z", "*"), ("2017-01-01T00:00:00Z", ""),
                               ("2019-01-01T00:00:00Z", EVERY), ("2020-02-03T04:05:06Z", EVERY))) == {
        "svc:ListThings": (RECORDED, "2020-02-03")}
    # A resource the request decides comes and goes; one record of `*` since the first is enough to say so.
    assert f.log_refusals(logs(("2018-01-01T00:00:00Z", EVERY), ("2019-01-01T00:00:00Z", "*"),
                               ("2020-01-01T00:00:00Z", EVERY))) == {}
    assert f.log_refusals(logs(("2018-01-01T00:00:00Z", EVERY), ("2019-01-01T00:00:00Z", "*"))) == {}
    assert f.log_refusals(logs(("2020-01-01T00:00:00Z", "arn:aws:svc:us-west-2:111122223333:thing/one"))) == {}
    # Nothing after the account names none either.
    assert f.log_refusals(logs(("2020-01-01T00:00:00Z", "arn:aws:svc:us-west-2:111122223333:"))) == {
        "svc:ListThings": ("arn:${Partition}:svc:${Region}:${Account}:", "2020-01-01")}


def test_the_suites_word_replaces_the_logs():
    built = f.build({"commit": "0" * 40, "suite": {"svc:A": {"arn:suite": "b.py"}},
                     "logs": {"svc:A": ("arn:log", "2020-01-01"), "svc:B": ("arn:log", "2020-01-02")}})
    assert built["refusals"] == {"svc:A": [{"resource": "arn:suite", "check": "b.py"}],
                                 "svc:B": [{"resource": "arn:log", "newest": "2020-01-02"}]}
    with pytest.raises(ValueError, match="neither"):
        f.build({"commit": "0" * 40, "suite": {}, "logs": {}})


def test_verify_reports_a_resource_the_suite_no_longer_names_and_not_one_it_adds():
    vendored = {"refusals": {"svc:A": [{"resource": "arn:one", "check": "a.py"}],
                             "svc:B": [{"resource": "arn:log", "newest": "2020-01-02"}]}}
    assert f.untrue(vendored, {"svc:A": {"arn:one": "moved.py", "arn:two": "b.py"}, "svc:C": {"arn:c": "c.py"}}) == []
    assert len(f.untrue(vendored, {"svc:A": {"arn:two": "b.py"}})) == 1
    assert len(f.untrue(vendored, {})) == 1
    assert len(f.untrue(vendored, {"svc:A": {"arn:one": "a.py"}, "svc:B": {"arn:other": "b.py"}})) == 1


def test_the_vendored_file_names_what_the_suite_has_each_list_refused_on():
    refusals = json.loads(f.OUTPUT.read_text(encoding="utf-8"))["refusals"]
    assert {each["resource"].split(":", 5)[5] for each in refusals["iam:ListUsers"]} == {"user/", "user${PathPrefix}"}
    assert [each["resource"].split(":", 5)[5] for each in refusals["states:ListStateMachines"]] == ["stateMachine:*"]
    assert [each["resource"].split(":", 5)[5] for each in refusals["sqs:listqueues"]] == [""]
