"""Tests for fetch_eventbridge_kms_permissions.py: what AWS's Amazon EventBridge page says a caller of the rule operations
on an event bus encrypted with a customer managed key needs of AWS KMS."""
import pytest

import fetch_eventbridge_kms_permissions as f

OPERATIONS = ("DescribeRule", "DisableRule", "EnableRule", "ListRules", "ListTargetsByRule", "PutRule",
              "ListRuleNamesByTarget", "PutTargets")


def item(operation: str) -> str:
    """One list item as the page gives it: the operation as a code link to its API page."""
    return (f'<li class="listitem"><p><code class="code"><a href="https://docs.aws.amazon.com/eventbridge/latest/'
            f'APIReference/API_{operation}.html">{operation}</a></code></p></li>')


GUIDE = f"""<div id="main-col-body">
<p>For event buses, EventBridge uses the same encryption context in all AWS KMS cryptographic operations. The context
includes a single key\u2013value pair, which contains the event bus ARN. The following example shows the context.</p>
<pre class="programlisting"><code class="nohighlight">"encryptionContext": <span>{{</span>
    "kms:EncryptionContext:aws:events:event-bus:arn": "<code class="replaceable">event-bus-arn</code>"
}}</code></pre>
<p>To create or update an event bus, you need permissions on the key.</p>
<p>In addition, to perform certain event bus actions on an event bus encrypted using a customer managed key, you must
have kms:Decrypt permission for the specified customer managed key. These actions include:</p>
<div class="itemizedlist"><ul class="itemizedlist">{"".join(item(operation) for operation in OPERATIONS)}</ul></div>
<p>Next, the key policy.</p>
</div>"""
PAGES = {f.GUIDE: GUIDE}


def test_the_rule_operations_and_what_their_caller_needs_are_read() -> None:
    said = f.rule_operations(GUIDE)
    assert said["needed"] == ["kms:Decrypt"]
    assert said["operations"] == list(OPERATIONS)
    assert said["sentence"].startswith("In addition, to perform certain event bus actions")


def test_a_page_in_another_wording_or_without_its_list_is_refused() -> None:
    with pytest.raises(ValueError, match="what the caller of an event bus action needs of AWS KMS"):
        f.rule_operations(GUIDE.replace("you must\nhave", "you should\nhave"))
    with pytest.raises(ValueError, match="what the caller of an event bus action needs of AWS KMS"):
        f.rule_operations(GUIDE.replace("kms:Decrypt permission", "kms:Encrypt permission and more"))
    with pytest.raises(ValueError, match="no longer lists the event bus actions"):
        f.rule_operations(GUIDE.replace('<div class="itemizedlist"><ul class="itemizedlist">', "<ul>"))
    with pytest.raises(ValueError, match="which are not operation names"):
        f.rule_operations(GUIDE.replace(item("PutRule"), "<li><p>put rule</p></li>"))
    with pytest.raises(ValueError, match="which are not operation names"):
        f.rule_operations(GUIDE.replace(item("PutRule"), item("PutTargets")))


def test_the_encryption_context_and_its_condition_key_are_read() -> None:
    context = f.encryption_context(GUIDE)
    assert context["key"] == "aws:events:event-bus:arn"
    assert context["conditionKey"] == "kms:EncryptionContext:aws:events:event-bus:arn"
    with pytest.raises(ValueError, match="one encryption context in all AWS KMS operations"):
        f.encryption_context(GUIDE.replace("uses the same encryption context", "uses an encryption context"))
    with pytest.raises(ValueError, match="a single pair holding the event bus ARN"):
        f.encryption_context(GUIDE.replace("which contains the event bus ARN", "which contains the rule ARN"))
    with pytest.raises(ValueError, match="one encryption context condition key"):
        f.encryption_context(GUIDE.replace("aws:events:event-bus:arn", "aws:events:rule:arn"))


def test_the_vendored_file_carries_what_the_page_says() -> None:
    built = f.build(PAGES)
    assert built["ruleOperations"]["operations"] == list(OPERATIONS)
    assert built["encryptionContext"]["key"] == "aws:events:event-bus:arn"
    assert built["_source"]["pages"] == [f.GUIDE]


def test_a_page_that_no_longer_says_something_is_stale() -> None:
    built = f.build(PAGES)
    assert f.stale(built, PAGES) is False
    changed = {f.GUIDE: GUIDE.replace(item("ListRules"), "")}
    assert f.stale(built, changed) is True
