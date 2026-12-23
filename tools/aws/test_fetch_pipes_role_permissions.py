#!/usr/bin/env python3
"""Tests for fetch_pipes_role_permissions.py, on pages in the markup of the EventBridge documentation."""
from __future__ import annotations

import pytest

import fetch_pipes_role_permissions as f


def listed(*actions: str) -> str:
    return "<ul>" + "".join(f'<li><p><a href="x"><code class="code">{action}</code></a></p></li>'
                            for action in actions) + "</ul>"


REQUIRES = "<p>For {0}, EventBridge requires the following permissions\n to manage resources of your {0}.</p>"
SQS = f'<h2 id="sqs">Amazon SQS execution role permissions</h2>{REQUIRES.format("queue")}' \
      f'{listed("sqs:ReceiveMessage", "sqs:DeleteMessage")}' \
      f'<p>To send records of failed batches, the role needs the following permission:</p>{listed("sqs:SendMessage")}'
KAFKA = f'<h2 id="kafka">Self managed Apache Kafka permissions</h2>{REQUIRES.format("cluster")}' \
        f'<h3 id="req">Required permissions</h3><p>Your pipe must have:</p>{listed("logs:PutLogEvents")}'
TARGETS = '<h2 id="targets">Enrichment and target permissions</h2><p>Pipes uses the IAM role.</p>'
BATCHING = '<p>Batching is supported. Pipes will use the batch API for the supported target even if the batch size ' \
           'is 1. Lambda gets one request.</p><table><thead><tr><th>Source</th></tr></thead><tr><td>A</td></tr>' \
           '</table><table id="x"><thead><tr><th>Target</th><th>Maximum batch size</th></tr></thead><tr>' \
           '<td tabindex="-1">Kinesis stream</td><td>500</td></tr><tr><td>Amazon SQS queue</td><td>10</td></tr></table>'
LINK = '<a href="https://docs.aws.amazon.com/guide/latest/API_{0}.html#x">{0}</a>'
MACHINE = f'<p>See <a href="https://docs.aws.amazon.com/guide/latest/eb-pipes.html">Invocation types</a>.</p><ul><li>' \
          f'<p>\n <code class="code">REQUEST_RESPONSE</code> (default) - See {LINK.format("StartSyncExecution")}.</p>' \
          f'<p><code class="code">REQUEST_RESPONSE</code> is not supported for all.</p></li><li><p>' \
          f'<code class="code">FIRE_AND_FORGET</code> - See\n {LINK.format("StartExecution")}.</p></li></ul>'


def parameters(*kinds: str) -> str:
    return "<dl>" + "".join(
        f'<dt id="eventbridge-Type-PipeTargetParameters-{kind}Parameters"><b>{kind}</b></dt><dd><p>Type: '
        f'<a href="./API_PipeTarget{kind}Parameters.html">PipeTarget{kind}Parameters</a> object</p></dd>'
        for kind in kinds) + '<dt id="eventbridge-Type-PipeTargetParameters-InputTemplate"></dt><dd>String</dd></dl>'


def pages(permissions: str = SQS + KAFKA + TARGETS, batching: str = BATCHING,
          targets: str = parameters("Machine", "Bus", "Queue"), machine: str = MACHINE,
          bus: str = f"<p>The time of the {LINK.format('PutEvents')} call.</p>") -> dict[str, str]:
    of = f.REFERENCE + "API_PipeTarget{}Parameters.html"
    return {url: f'<div id="main-col-body">{page}</div><div class="prev-next"></div>' for url, page in (
        (f.PERMISSIONS, permissions), (f.BATCHING, batching), (f.TARGETS, targets), (of.format("Machine"), machine),
        (of.format("Bus"), bus), (of.format("Queue"), "<p>The ID of the message group.</p>"))}


def test_each_source_keeps_its_list_and_each_target_the_call_its_page_links():
    built = f.build(pages().__getitem__)
    assert built["sources"] == [
        {"title": "Amazon SQS execution role permissions",
         "sentence": "For queue, EventBridge requires the following permissions to manage resources of your queue.",
         "actions": ["sqs:ReceiveMessage", "sqs:DeleteMessage"]}]
    assert built["batch"] == {
        "sentence": "Pipes will use the batch API for the supported target even if the batch size is 1.",
        "targets": ["Kinesis stream", "Amazon SQS queue"]}
    assert built["calls"] == [
        {"parameters": "MachineParameters", "calls": [
            {"operation": "StartSyncExecution", "invocationType": "REQUEST_RESPONSE", "default": True,
             "sentence": "REQUEST_RESPONSE (default) - See StartSyncExecution."},
            {"operation": "StartExecution", "invocationType": "FIRE_AND_FORGET", "default": False,
             "sentence": "FIRE_AND_FORGET - See StartExecution."}]},
        {"parameters": "BusParameters", "calls": [
            {"operation": "PutEvents", "sentence": "The time of the PutEvents call."}]}]
    assert f.read_pages(pages().__getitem__) == pages()
    assert built["_source"]["fetcher"] == "tools/aws/fetch_pipes_role_permissions.py"
    assert not f.stale(built, pages().__getitem__)
    assert f.stale(built, pages(SQS.replace("sqs:DeleteMessage", "sqs:PurgeQueue")).__getitem__)


@pytest.mark.parametrize("changed, problem", [
    ({"permissions": KAFKA + TARGETS}, "lists no source's permissions"),
    ({"batching": BATCHING.replace("will use", "may use")}, "says 0 times that a pipe uses the batch API"),
    ({"batching": BATCHING.replace("<th>Target</th>", "<th>Service</th>")}, "has no table of targets"),
    ({"targets": parameters()}, "leads to no page of a target's parameters"),
    ({"targets": parameters("Queue")}, "links a target's API operation")])
def test_a_page_that_no_longer_says_it_is_refused(changed, problem):
    with pytest.raises(ValueError, match=problem):
        f.build(pages(**changed).__getitem__)
