#!/usr/bin/env python3
"""Tests for fetch_lambda_source_refusals.py, on checks in the layout of AWS's evaluation suite's checks of an event
source mapping a role may not look the source up for."""

from __future__ import annotations

import json

import pytest

import fetch_lambda_source_refusals as f

# The refusal is a constant where its message holds nothing of the request, and built where it does.
BROKER = '''
_ROLE_REFUSAL = ("InvalidParameterValueException", "Cannot access broker eventSourceArn. Please "
                 "ensure the role can perform the DescribeBroker action on your broker in IAM.")
_ABSENT = ("ResourceNotFoundException", "The broker resource: eventSourceArn you requested does not exist.")


def run(ctx):
    lam = ctx.client("lambda")
    broker = (f"arn:{partition}:mq:{ctx.region}:{ctx.account}:broker:"
              f"{ctx.unique_name('absent-')}:b-{uuid.uuid4()}")

    def attempt():
        return _error(lambda: lam.create_event_source_mapping(FunctionName=fn, EventSourceArn=broker, Queues=["q"]))

    got = attempt()
    assert got == _ROLE_REFUSAL, f"refused with {got!r}"
    _set_policy(ctx, role_name, [{"Effect": "Allow", "Action": "mq:DescribeBroker", "Resource": "*"}])
    got = _poll(attempt, lambda r: r != _ROLE_REFUSAL, what="the granted action reaches Lambda")
    assert got == _ABSENT


def _role(ctx):
    trust = {"Statement": [{"Action": "sts:AssumeRole"}]}
    _poll(lambda: None, lambda r: r is not None, what="the role")
'''

CLUSTER = '''
def run(ctx):
    lam = ctx.client("lambda")
    cluster = (f"arn:{partition}:kafka:{ctx.region}:{ctx.account}:cluster/{ctx.unique_name('absent-')}/{uuid}-2")
    role_refusal = ("InvalidParameterValueException", (
        f"Cannot access cluster {cluster}. Please ensure the role can perform the "
        f"DescribeClusterV2 (recommended) or DescribeCluster and GetBootstrapBrokers actions on "
        f"your cluster in IAM."))

    def attempt():
        return _error(lambda: lam.create_event_source_mapping(FunctionName=fn, EventSourceArn=cluster))

    got = attempt()
    assert got == role_refusal
    _set_policy(ctx, role_name, [{"Effect": "Allow", "Action": "kafka:DescribeClusterV2", "Resource": "*"}])
    got = _poll(attempt, lambda r: r != role_refusal)
'''

DOCUMENTS = '''
_NO_DATABASE = ("InvalidParameterValueException", "Invalid parameters: documentDBEventSourceConfig, databaseName")
_NO_SECRET_ACCESS = ("InvalidParameterValueException", (
    "Cannot access secret manager, please ensure the role can perform the "
    "'secretsmanager:GetSecretValue' action on your cluster in IAM."))


def run(ctx):
    lam = ctx.client("lambda")
    cluster = f"arn:{partition}:rds:{ctx.region}:{ctx.account}:cluster:{ctx.unique_name('absent-')}"

    def attempt(**extra):
        return _error(lambda: lam.create_event_source_mapping(FunctionName=fn, EventSourceArn=cluster, **extra))

    assert got == _NO_DATABASE
    assert got == _NO_SECRET_ACCESS
    _set_policy(ctx, role_name, [{"Effect": "Allow", "Action": "secretsmanager:GetSecretValue", "Resource": "*"}])
    got = _poll(lambda: attempt(), lambda r: r != _NO_SECRET_ACCESS)
'''


def built(broker: str = BROKER, cluster: str = CLUSTER, documents: str = DOCUMENTS) -> list[dict]:
    served = dict(zip(f.SOURCES, (broker, cluster, documents)))
    return f.build(served.__getitem__)["refusals"]


def test_each_refusal_is_copied_with_its_source_and_the_actions_its_message_gives():
    assert [(entry["service"], entry["resource"], entry["actions"]) for entry in built()] == [
        ("mq", "broker", [["mq:DescribeBroker"]]),
        ("kafka", "cluster", [["kafka:DescribeClusterV2"], ["kafka:DescribeCluster", "kafka:GetBootstrapBrokers"]]),
        ("rds", "cluster", [["secretsmanager:GetSecretValue"]]),
    ]
    assert {entry["code"] for entry in built()} == {"InvalidParameterValueException"}


def test_a_message_names_the_request_member_a_value_in_it_is():
    broker, cluster, _ = built()
    assert broker["message"].startswith("Cannot access broker eventSourceArn. Please ensure the role can perform")
    assert cluster["message"].startswith("Cannot access cluster {EventSourceArn}. Please ensure the role can perform")


@pytest.mark.parametrize("before, after, said", [
    ('"Action": "mq:DescribeBroker"', '"Action": "mq:ListBrokers"', "does not say that mq:ListBrokers is enough"),
    ("the role can perform the DescribeBroker action", "the role has DescribeBroker", "does not name the actions"),
    ("perform the DescribeBroker action", "perform the right action", "something other than actions"),
    ("    assert got == _ROLE_REFUSAL", "    print(_ROLE_REFUSAL)", "not asserted"),
    ("lambda r: r != _ROLE_REFUSAL", "lambda r: r is not None", "0 times a wait for a refusal to end"),
    ("    got = attempt()", "    _set_policy(ctx, role_name, [])\n    got = attempt()", "2 times a policy given"),
    ('"Cannot access broker eventSourceArn.', 'f"Cannot access broker {role_name}.', "the request does not pass"),
    (":broker:", ":{kind}:", "no ARN of a resource with a type"),
])
def test_a_check_that_no_longer_reads_so_is_refused(before, after, said):
    changed = BROKER.replace(before, after)
    assert changed != BROKER
    with pytest.raises(ValueError, match=said):
        built(broker=changed)


def test_the_vendored_file_names_actions_the_service_reference_has():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    table = json.loads((f.REPO_ROOT / "src/main/resources/aws/iam-request-resources.json").read_text(encoding="utf-8"))
    for refusal in vendored["refusals"]:
        for action in (action for enough in refusal["actions"] for action in enough):
            assert action in table["operations"], action
