#!/usr/bin/env python3
"""Tests for fetch_batch_submission_policy.py, on the AWS Batch user guide's page in its markup."""
from __future__ import annotations

import json

import pytest

import fetch_batch_submission_policy as f
import vendored_sources

SENTENCE = ("When scoping resource-level access for job submission, you must provide both job queue and job definition "
            "resource types.")
STATEMENT = {"Effect": "Allow", "Action": ["batch:SubmitJob"],
             "Resource": ["arn:aws:batch:us-east-2:888888888888:job-definition/*",
                          "arn:aws:batch:us-east-2:888888888888:job-queue/queue1"]}


def page(*statements: dict, sentence: str = SENTENCE) -> str:
    shown = json.dumps({"Version": "2012-10-17", "Statement": list(statements or (STATEMENT,))}, indent=4)
    shown = shown.replace("us-east-2", '<code class="replaceable">us-east-2</code>').replace("{", "<span>{</span>")
    return (f"<html><body><p>Use the following policy to submit jobs to a specific job queue.</p>"
            f"<p>{sentence.replace('job definition ', 'job definition' + chr(10) + '    ')}</p>"
            f'<pre class="programlisting"><!--DEBUG: cli (json)--><code class="json "><code class="userinput">{shown}'
            f"</code>\n</code></pre></body></html>")


def test_the_types_of_the_policys_resources_are_copied_with_the_sentence():
    built = f.build({f.PAGE: page()}.__getitem__)
    assert built["_source"]["fetcher"] == "tools/aws/fetch_batch_submission_policy.py"
    assert built["policy"] == {"action": "batch:SubmitJob", "types": ["job-definition", "job-queue"],
                               "sentence": SENTENCE}
    assert not f.stale(built, {f.PAGE: page()})
    assert f.stale(built, {f.PAGE: page(STATEMENT | {"Action": ["batch:SubmitServiceJob"]})})


@pytest.mark.parametrize("shown, message", [
    (page(sentence="You must provide both types."), "gives 0 sentences on the resource types a policy needs and 1"),
    (page(STATEMENT, STATEMENT), "and 2 statements"),
    (page(STATEMENT | {"Effect": "Deny"}), "shows no statement allowing one action"),
    (page(STATEMENT | {"Action": ["batch:SubmitJob", "batch:TagResource"]}), "shows no statement allowing one action"),
    (page(STATEMENT | {"Condition": {}}), "shows no statement allowing one action"),
    (page(STATEMENT | {"Resource": ["*"]}), "shows no statement allowing one action"),
    (page(STATEMENT | {"Resource": [*STATEMENT["Resource"], "arn:aws:batch:us-east-2:888888888888:job/*"]}),
     r"allows batch:SubmitJob on \['job', 'job-definition', 'job-queue'\] and says"),
    ("<html><body><p>" + SENTENCE + "</p></body></html>", "shows no policy")])
def test_a_page_whose_policy_or_sentence_changed_is_refused(shown, message):
    with pytest.raises(ValueError, match=message):
        f.build({f.PAGE: shown}.__getitem__)


def test_verify_compares_the_vendored_file_with_the_page(tmp_path, monkeypatch, capsys):
    monkeypatch.setattr(vendored_sources, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "policy.json")
    assert f.main([], lambda url: page()) == 0
    assert json.loads(f.OUTPUT.read_text())["policy"]["types"] == ["job-definition", "job-queue"]
    assert f.main(["--verify"], lambda url: page()) == 0
    changed = page(STATEMENT | {"Action": ["batch:SubmitServiceJob"]})
    assert f.main(["--verify"], lambda url: changed) == 1
    assert "make iam-request-resources-sync" in capsys.readouterr().err
