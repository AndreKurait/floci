#!/usr/bin/env python3
"""Tests for fetch_bedrock_guardrail_permissions.py, on a page in the Amazon Bedrock user guide's markup."""
from __future__ import annotations

import json

import pytest

import fetch_bedrock_guardrail_permissions as f
import vendored_sources

SENTENCE = ('<p>Append the following statement to the <code class="code">Statement</code> field in the policy\n'
            '                for the role to allow for model inference and to invoke guardrails. These '
            '<code class="code">InvokeModel</code> permissions are only required when using guardrails with Amazon '
            'Bedrock foundation models. If you are using guardrails independently with the <code class="code">'
            'ApplyGuardrail</code> API (for example, to filter content from third-party models), you only need the '
            '<code class="code">bedrock:ApplyGuardrail</code> permission.</p>')
INFERENCE = ('<span>{</span>\n "Sid": "InvokeFoundationModel",\n "Effect": "Allow",\n "Action": [\n'
             ' "bedrock:InvokeModel",\n "bedrock:InvokeModelWithResponseStream"\n ],\n "Resource": [\n'
             ' "arn:aws:bedrock:<code class="replaceable">us-east-1</code>::foundation-model/*"\n ]\n }')
GUARDRAIL = ('<span>{</span>\n "Sid": "ApplyGuardrail",\n "Effect": "Allow",\n "Action": [\n'
             ' "bedrock:ApplyGuardrail"\n ],\n "Resource": [\n "arn:aws:bedrock:<code class="replaceable">us-east-1'
             '</code>:<code class="replaceable">123456789012</code>:guardrail/<code class="replaceable">guardrail-id'
             '</code>"\n ]\n }')
ARN = "arn:aws:bedrock:us-east-1:123456789012:guardrail/guardrail-id"


def policy(*statements: str) -> str:
    return ('<pre class="programlisting" data-example-id="1"><div class="code-btn-container"><div '
            'class="btn-copy-code" title="Copy"><awsui-icon name="copy"></awsui-icon></div></div><!--DEBUG: cli '
            '(json)--><code class="json "><code class="userinput"><span>{</span>\n "Version":"2012-10-17",\n'
            ' "Statement": [\n' + ",\n".join(statements) + "\n ]\n}</code>\n</code></pre>")


def page(sentence: str = SENTENCE, shown: str | None = None, title: str = f.SECTION) -> str:
    """The guardrail permissions page: its section on creating guardrails, then the one on invoking them."""
    managing = policy('<span>{</span>\n "Sid": "CreateAndManageGuardrails",\n "Effect": "Allow",\n'
                      ' "Action": ["bedrock:CreateGuardrail"],\n "Resource": "*"\n }')
    return ('<html><body><h2 id="guardrails-permissions-use">Permissions to create and manage guardrails for the '
            'policy role</h2><p>Append the following statement to the <code class="code">Statement</code> field in '
            'the policy for your role to use guardrails.</p>' + managing
            + f'<h2 id="guardrails-permissions-invoke">{title}</h2>' + sentence
            + (policy(INFERENCE, GUARDRAIL) if shown is None else shown)
            + '<awsdocs-copyright class="copyright-print"></awsdocs-copyright></body></html>')


def test_the_section_its_sentence_and_the_actions_its_statement_allows_are_copied():
    built = f.build({f.PAGE: page()}.__getitem__)
    assert built["_source"]["pages"] == [f.PAGE]
    assert built["_source"]["fetcher"] == "tools/aws/fetch_bedrock_guardrail_permissions.py"
    assert built["section"] == "Permissions for invoking guardrails to filter content"
    assert built["sentence"] == ("Append the following statement to the Statement field in the policy for the role "
                                 "to allow for model inference and to invoke guardrails.")
    assert built["inference"] == ["bedrock:InvokeModel", "bedrock:InvokeModelWithResponseStream"]
    # The placeholders stand as the page gives them; the creating section's statement is not this one's.
    assert built["guardrail"] == {"action": "bedrock:ApplyGuardrail", "resources": [ARN]}


@pytest.mark.parametrize("served, message", [
    (page(title="Permissions for applying guardrails"), "not one"),
    (page(sentence=SENTENCE.replace("to invoke guardrails", "to apply guardrails")), "not once"),
    (page(shown=""), "not one"),
    (page(shown=policy(INFERENCE, GUARDRAIL) + policy(GUARDRAIL)), "not one"),
    (page(shown=policy(INFERENCE, GUARDRAIL).replace('"Version"', "Version")), "no JSON"),
    (page(shown=policy(GUARDRAIL)), "not inference actions and one other"),
    (page(shown=policy(INFERENCE)), "not inference actions and one other"),
    (page(shown=policy(INFERENCE, GUARDRAIL.replace('"bedrock:ApplyGuardrail"',
                                                    '"bedrock:ApplyGuardrail", "bedrock:GetGuardrail"'))),
     "not inference actions and one other"),
    (page(shown=policy(INFERENCE, GUARDRAIL.replace('"bedrock:ApplyGuardrail"', '"s3:GetObject"'))),
     "no Bedrock actions"),
    (page(shown=policy(INFERENCE, GUARDRAIL.replace('"Action": [\n "bedrock:ApplyGuardrail"\n ]',
                                                    '"Action": {"Name": "bedrock:ApplyGuardrail"}'))),
     "no list of names"),
])
def test_a_page_whose_wording_or_policy_changed_is_refused(served, message):
    with pytest.raises(ValueError, match=message):
        f.build({f.PAGE: served}.__getitem__)


def test_the_file_is_stale_when_the_page_says_something_else():
    vendored = f.build({f.PAGE: page()}.__getitem__)
    assert not f.stale(vendored, {f.PAGE: page()})
    assert f.stale(vendored, {f.PAGE: page(shown=policy(INFERENCE.replace(
        '"bedrock:InvokeModelWithResponseStream"', '"bedrock:InvokeModel"'), GUARDRAIL))})
    # The date it was read on alone is no change.
    vendored["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(vendored, {f.PAGE: page()})


def test_verify_fails_on_a_stale_file_and_cannot_run_without_the_page(tmp_path, monkeypatch, capsys):
    served = {f.PAGE: page()}
    output = tmp_path / "bedrock-guardrail-permissions.json"
    monkeypatch.setattr(f, "OUTPUT", output)
    monkeypatch.setattr(vendored_sources, "REPO_ROOT", tmp_path)
    assert f.main([], fetch=served.__getitem__) == 0
    assert json.loads(output.read_text(encoding="utf-8"))["guardrail"]["action"] == "bedrock:ApplyGuardrail"
    assert f.main(["--verify"], fetch=served.__getitem__) == 0
    served[f.PAGE] = page(shown=policy(INFERENCE, GUARDRAIL.replace("123456789012", "111122223333")))
    assert f.main(["--verify"], fetch=served.__getitem__) == 1

    def unreachable(url: str) -> str:
        raise OSError("unreachable")
    assert f.main(["--verify"], fetch=unreachable) == 2
    assert "could not read the Amazon Bedrock user guide" in capsys.readouterr().err
