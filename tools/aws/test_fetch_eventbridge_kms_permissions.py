"""Tests for fetch_eventbridge_kms_permissions.py: what AWS's Amazon EventBridge pages say a caller and EventBridge
itself need of AWS KMS for an event bus, an archive or a connection encrypted with a customer managed key."""
import json

import pytest

import fetch_eventbridge_kms_permissions as f

OPERATIONS = ("DescribeRule", "DisableRule", "EnableRule", "ListRules", "ListTargetsByRule", "PutRule",
              "ListRuleNamesByTarget", "PutTargets")


def item(operation: str) -> str:
    """One list item as the page gives it: the operation as a code link to its API page."""
    return (f'<li class="listitem"><p><code class="code"><a href="https://docs.aws.amazon.com/eventbridge/latest/'
            f'APIReference/API_{operation}.html">{operation}</a></code></p></li>')


def listed(sentence: str, *actions: str) -> str:
    """A paragraph and its list of actions, as the pages give them."""
    items = "".join(f'<li class="listitem"><p><code class="code">{action}</code></p></li>' for action in actions)
    return f'<p>{sentence}</p><div class="itemizedlist"><ul class="itemizedlist">{items}</ul></div>'


def key_policy(*actions: str, principal: str = "events.amazonaws.com", **conditions: str) -> str:
    """An example key policy, as the pages give it."""
    allowed = {"Effect": "Allow", "Principal": {"Service": principal}, "Resource": "*"}
    return "<pre>" + json.dumps({"Version": "2012-10-17", "Statement": [
        {**allowed, "Action": [*actions[:1]]},
        {**allowed, "Action": [*actions[1:]], "Condition": {"StringEquals": conditions}}]}) + "</pre>"


BUS_PAIR = "kms:EncryptionContext:aws:events:event-bus:arn"
BUS_CALLER = ("kms:DescribeKey", "kms:Encrypt")
BUS_POLICY = key_policy("kms:DescribeKey", "kms:GenerateDataKey", **{BUS_PAIR: "bus", "aws:SourceArn": "bus"})
GUIDE = f"""<div id="main-col-body">
<p>For event buses, EventBridge uses the same encryption context in all AWS KMS cryptographic operations. The context
includes a single key\u2013value pair, which contains the event bus ARN. The following example shows the context.</p>
<pre class="programlisting"><code class="nohighlight">"encryptionContext": <span>{{</span>
    "kms:EncryptionContext:aws:events:event-bus:arn": "<code class="replaceable">event-bus-arn</code>"
}}</code></pre>
{listed("To create or update an event bus encrypted using a customer managed key, you must have the following "
        "permissions to the specified customer managed key:", *BUS_CALLER)}
<p>In addition, to perform certain event bus actions on an event bus encrypted using a customer managed key, you must
have kms:Decrypt permission for the specified customer managed key. These actions include:</p>
<div class="itemizedlist"><ul class="itemizedlist">{"".join(item(operation) for operation in OPERATIONS)}</ul></div>
{listed("The following example key policy provides the required permissions for an event bus:",
        "kms:DescribeKey", "kms:GenerateDataKey")}
{BUS_POLICY}
</div>"""
ARCHIVES = f"""<div id="main-col-body">
<p>For event archives, EventBridge uses the same encryption context in all AWS KMS cryptographic operations. The context
includes a single key\u2013value pair, which contains the event bus ARN.</p>
<pre>"encryptionContext": {{ "{BUS_PAIR}": "event-bus-arn" }}</pre>
{listed("The following example key policy provides the required permissions for an event archive:",
        "kms:DescribeKey", "kms:ReEncrypt")}
<p>For more information, see <a href="./eb-encryption-key-policy.html#confused-deputy">Security considerations</a>.</p>
{key_policy("kms:DescribeKey", "kms:ReEncrypt*", **{BUS_PAIR: "bus"})}
</div>"""
KEY_POLICIES = f"""<div id="main-col-body">
<p>As a security best practice, add an <code class="code">aws:SourceArn</code>,
<code class="code">aws:sourceAccount</code>, or <code class="code">{BUS_PAIR}</code> condition key to the AWS KMS key
policy. The IAM global condition key helps ensure that EventBridge uses the KMS key only for the specified
bus or account.</p>
</div>"""
CONNECTIONS = f"""<div id="main-col-body">
<p>For connections, EventBridge uses the same encryption context in all AWS KMS cryptographic operations. The context
includes a single key\u2013value pair, which contains the secret ARN.</p>
{listed("The AWS KMS key policy must grant EventBridge the following permissions on your behalf:",
        "kms:DescribeKey", "kms:Decrypt")}
<pre>"Condition": {{ "StringLike": {{ "kms:ViaService": "secretsmanager.*.amazonaws.com",
  "kms:EncryptionContext:SecretARN": ["arn:aws:secretsmanager:*:*:secret:events!connection/*"] }} }}</pre>
</div>"""
PAGES = {f.GUIDE: GUIDE, f.ARCHIVES: ARCHIVES, f.CONNECTIONS: CONNECTIONS, f.KEY_POLICIES: KEY_POLICIES}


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
    assert built["busKey"]["needed"] == list(BUS_CALLER)
    assert built["archiveContext"]["key"] == "aws:events:event-bus:arn"
    assert built["_source"]["pages"] == [f.GUIDE, f.ARCHIVES, f.CONNECTIONS, f.KEY_POLICIES]


def test_what_a_key_policy_has_to_allow_eventbridge_itself_is_read_with_its_conditions() -> None:
    built = f.build(PAGES)
    assert built["busKeyPolicy"] == {
        "sentence": "The following example key policy provides the required permissions for an event bus:",
        "principal": "events.amazonaws.com", "needed": ["kms:DescribeKey", "kms:GenerateDataKey"],
        "conditions": ["aws:SourceArn", BUS_PAIR]}
    # The page lists kms:ReEncrypt and its example allows every action of that name.
    assert built["archiveKeyPolicy"]["needed"] == ["kms:DescribeKey", "kms:ReEncrypt*"]
    assert built["archiveKeyPolicy"]["conditions"] == [BUS_PAIR]


def test_the_source_a_key_policy_can_be_held_to_is_read_for_an_archive_too() -> None:
    assert f.build(PAGES)["sourceConditions"] == {
        "sentence": f"As a security best practice, add an aws:SourceArn, aws:sourceAccount, or {BUS_PAIR} condition "
                    "key to the AWS KMS key policy.",
        "holds": "The IAM global condition key helps ensure that EventBridge uses the KMS key only for the specified "
                 "bus or account.",
        "conditions": ["aws:SourceArn", "aws:sourceAccount", BUS_PAIR]}


def test_what_a_connections_key_policy_has_to_grant_is_read_with_the_service_it_comes_through() -> None:
    read = f.connection_key(CONNECTIONS)
    assert read["needed"] == ["kms:DescribeKey", "kms:Decrypt"]
    assert read["viaService"] == "secretsmanager.*.amazonaws.com"
    assert read["context"]["key"] == "SecretARN"


@pytest.mark.parametrize("page, was, now, message", [
    (f.GUIDE, "you must have the following permissions", "you may need these", "no longer lists what the caller of"),
    (f.GUIDE, ">kms:Encrypt<", ">Encrypt<", "which are not AWS KMS actions"),
    (f.GUIDE, "provides the required permissions", "shows permissions", "no longer lists what the key policy of"),
    (f.GUIDE, BUS_POLICY, "", "no longer has one example key policy"),
    (f.GUIDE, BUS_POLICY, BUS_POLICY.replace("kms:GenerateDataKey", "kms:Decrypt"), "and its example allows"),
    (f.GUIDE, BUS_POLICY, BUS_POLICY.replace("events.amazonaws", "pipes.amazonaws", 1), "and its example allows"),
    (f.GUIDE, BUS_POLICY, BUS_POLICY.replace("Allow", "Deny", 1), "and its example allows"),
    (f.ARCHIVES, "For event archives", "For archives", "which encryption context an archive's requests carry"),
    (f.ARCHIVES, "contains the event bus ARN", "contains the archive ARN", "a single pair holding the event bus ARN"),
    (f.ARCHIVES, "eb-encryption-key-policy.html", "eb-encryption.html", "no longer points to"),
    (f.KEY_POLICIES, "condition key to", "statement to", "which condition keys hold a key policy to an event bus"),
    (f.KEY_POLICIES, "bus or account", "resource", "what those condition keys hold it to"),
    (f.CONNECTIONS, "on your behalf", "itself", "no longer lists what EventBridge needs on a connection's key"),
    (f.CONNECTIONS, "contains the secret ARN", "contains the connection ARN", "a single pair holding the secret ARN"),
    (f.CONNECTIONS, "kms:ViaService", "kms:CallerAccount", "no longer has one example condition"),
])
def test_a_page_that_says_something_else_of_a_key_is_refused(page, was, now, message) -> None:
    assert was in PAGES[page]
    changed = {**PAGES, page: PAGES[page].replace(was, now)}
    with pytest.raises(ValueError, match=message):
        f.build(changed)


def test_a_page_that_no_longer_says_something_is_stale() -> None:
    built = f.build(PAGES)
    assert f.stale(built, PAGES) is False
    changed = {**PAGES, f.GUIDE: GUIDE.replace(item("ListRules"), "")}
    assert f.stale(built, changed) is True
    other_action = {**PAGES, f.CONNECTIONS: CONNECTIONS.replace(">kms:Decrypt<", ">kms:Encrypt<")}
    assert f.stale(built, other_action) is True
