"""What the Bedrock AgentCore developer guide says of a resource's customer managed key is copied whole or not at all."""
import json

import pytest

import fetch_agentcore_kms_permissions as f

LEAD = ("In this case, you need to the add the following policy to the IAM user or role that you are using to setup "
        "memory.")
ACTIONS = ["kms:CreateGrant", "kms:ReEncrypt*"]
VIA = {"StringEquals": {"kms:ViaService": "bedrock-agentcore.us-east-1.amazonaws.com"}}


def statement(actions=ACTIONS, conditions=VIA, effect="Allow"):
    return {"Effect": effect, "Action": actions, "Resource": "*", "Condition": conditions}


def page(lead=LEAD, statements=(statement(),), anchor=f.MEMORY_SECTION):
    return (f'<div id="main-col-body"><h1 id="{anchor}">Encrypt your memory</h1><p>By default. {lead}</p>'
            f'<pre class="programlisting"><code>{json.dumps({"Statement": [*statements]})}</code></pre></div>'
            f'<div class="prev-next"></div>')


GATEWAY_LEAD = "Permissions that allow the gateway service role to perform the following actions:"
EXAMPLE = ("The following example policy provides the necessary permissions to encrypt a gateway and use an encrypted "
           "gateway.")
NEEDED = ("kms:CreateGrant", "kms:DescribeKey", "kms:Decrypt", "kms:GenerateDataKey")
ROLE = {"AWS": "arn:aws:iam::123456789012:role/GatewayServiceRole"}
GATEWAY_VIA = {"kms:ViaService": ["bedrock-agentcore.us-east-1.amazonaws.com"]}
GATEWAY_ARN = {"kms:EncryptionContext:aws:bedrock-agentcore-gateway:arn":
               "arn:aws:bedrock-agentcore:us-east-1:123456789012:gateway/GatewayId"}
DESCRIBE = {"Effect": "Allow", "Principal": ROLE, "Action": ["kms:DescribeKey"],
            "Condition": {"StringEquals": GATEWAY_VIA}}
ENCRYPT = {"Effect": "Allow", "Principal": ROLE, "Action": ["kms:Decrypt", "kms:GenerateDataKey"],
           "Condition": {"StringEquals": GATEWAY_VIA, "StringLike": GATEWAY_ARN}}
GRANT = {"Effect": "Allow", "Principal": ROLE, "Action": "kms:CreateGrant",
         "Condition": {"StringEquals": {**GATEWAY_VIA, "kms:GrantConstraintType": "EncryptionContextSubset"},
                       "ForAllValues:StringEquals": {"kms:GrantOperations": ["Decrypt", "GenerateDataKey"]},
                       "StringLike": GATEWAY_ARN}}
LOGS = {"Effect": "Allow", "Principal": {"Service": "delivery.logs.amazonaws.com"},
        "Action": ["kms:GenerateDataKey", "kms:Decrypt"],
        "Condition": {"StringEquals": {"kms:EncryptionContext:SourceArn": "arn:aws:logs:us-east-1:123456789012:*"}}}


def gateway_page(lead=GATEWAY_LEAD, actions=NEEDED, statements=(DESCRIBE, ENCRYPT, GRANT, LOGS), example=EXAMPLE,
                 anchor=f.GATEWAY_SECTION):
    items = "".join(f'<li class="listitem">\n <p>{action}</p>\n </li>' for action in actions)
    return (f'<div id="main-col-body"><h1 id="gateway-encryption">Encrypt</h1><h2 id="{anchor}">Prerequisites</h2>'
            f'<ul><li><p>{lead}</p><ul>{items}</ul></li><li><p>(If you enable logs) more.</p></li></ul>'
            f'<p>{example} The fourth statement also allows logging.</p>'
            f'<pre class="programlisting"><code>{json.dumps({"Statement": [*statements]})}</code></pre>'
            f'<pre class="programlisting"><code>aws create-gateway</code></pre></div><div class="prev-next"></div>')


def served(memory=None, gateway=None):
    return {f.MEMORY_PAGE: memory or page(), f.GATEWAY_PAGE: gateway or gateway_page()}.__getitem__


@pytest.mark.parametrize("lead", [LEAD, LEAD.replace("to the add", "to add")])
def test_copies_what_who_sets_up_a_memory_needs(lead):
    built = f.build(served(page(lead=lead)))
    assert built["_source"]["pages"] == [f.MEMORY_PAGE, f.GATEWAY_PAGE]
    assert built["memory"] == {"sentence": lead, "actions": ACTIONS,
                               "viaService": "bedrock-agentcore.us-east-1.amazonaws.com"}


@pytest.mark.parametrize("text, refusal", [
    (page(anchor="moved"), "has no section " + f.MEMORY_SECTION),
    (page(lead=LEAD.replace("you need", "you may need")), "the policy of who sets up a memory"),
    (page(statements=(statement(), statement())), "gives 2 statements"),
    (page(statements=()), "gives 0 statements"),
    (page(statements=(statement(effect="Deny"),)), "a statement of another form"),
    (page(statements=(statement(actions=[]),)), "a statement of another form"),
    (page(statements=(statement(actions=["kms:*"]),)), "a statement of another form"),
    (page(statements=(statement(conditions={**VIA, "Bool": {"kms:GrantIsForAWSResource": "true"}}),)),
     "a statement of another form"),
    (page(statements=(statement(conditions={"StringEquals": {"kms:CallerAccount": "111122223333"}}),)),
     "a statement of another form"),
])
def test_a_changed_page_is_refused(text, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.build(served(text))


def test_copies_what_the_role_of_a_gateway_needs():
    via = {"viaService": "bedrock-agentcore.us-east-1.amazonaws.com"}
    context = {"context": {"key": "aws:bedrock-agentcore-gateway:arn", "service": "bedrock-agentcore",
                           "resource": "gateway"}}
    assert f.build(served())["gateway"] == {"sentence": GATEWAY_LEAD, "actions": list(NEEDED), "statements": [
        {"actions": ["kms:DescribeKey"], **via},
        {"actions": ["kms:Decrypt", "kms:GenerateDataKey"], **via, **context},
        {"actions": ["kms:CreateGrant"], **via, **context,
         "grant": {"constraint": "EncryptionContextSubset", "operations": ["Decrypt", "GenerateDataKey"]}}]}


@pytest.mark.parametrize("text, refusal", [
    (gateway_page(anchor="moved"), "has no section " + f.GATEWAY_SECTION),
    (gateway_page(lead=GATEWAY_LEAD.replace("gateway service role", "caller")), "what the service role of a gateway"),
    (gateway_page(example="An example."), "the key policy of a gateway"),
    (gateway_page(actions=NEEDED[1:]), "for the service role of a gateway, and its key policy allows"),
    (gateway_page(actions=()), "for the service role of a gateway, and its key policy allows"),
    (gateway_page(actions=("kms:*",), statements=({**DESCRIBE, "Action": "kms:*"},)), "for the service role"),
    (gateway_page(statements=(DESCRIBE, ENCRYPT, {**GRANT, "Principal": {
        "AWS": "arn:aws:iam::123456789012:role/Other"}})), "for the service role of a gateway"),
    (gateway_page(statements=({**DESCRIBE, "Effect": "Deny"}, ENCRYPT, GRANT)), "a statement for"),
    (gateway_page(statements=({**DESCRIBE, "Principal": "*"}, ENCRYPT, GRANT)), "a statement for"),
    (gateway_page(statements=({**DESCRIBE, "Principal": {"Service": "ec2.amazonaws.com"}}, ENCRYPT, GRANT)),
     "a statement for"),
    (gateway_page(statements=({**DESCRIBE, "Condition": {}}, ENCRYPT, GRANT)), "not one service"),
    (gateway_page(statements=({**DESCRIBE, "Condition": {"StringEquals": {
        **GATEWAY_VIA, "kms:CallerAccount": "123456789012"}}}, ENCRYPT, GRANT)), "conditions of another form"),
    (gateway_page(statements=({**DESCRIBE, "Condition": {**DESCRIBE["Condition"], "Bool": {"a:b": "true"}}}, ENCRYPT,
                              GRANT)), "conditions of another form"),
    (gateway_page(statements=(DESCRIBE, {**ENCRYPT, "Condition": {**ENCRYPT["Condition"], "StringLike": {
        "kms:EncryptionContext:a": "b"}}}, GRANT)), "not to one ARN"),
    (gateway_page(statements=(DESCRIBE, ENCRYPT, {**GRANT, "Condition": {
        key: held for key, held in GRANT["Condition"].items() if key != "ForAllValues:StringEquals"}})),
     "limits the grant for a gateway"),
])
def test_a_changed_page_on_gateways_is_refused(text, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.build(served(gateway=text))


def test_drift_is_detected_and_the_date_changes_nothing():
    original = f.build(served())
    original["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(original, *f.fetch_all(served()))
    assert f.stale(original, *f.fetch_all(served(page(statements=(statement(ACTIONS[:1]),)))))
    assert f.stale(original, *f.fetch_all(served(gateway=gateway_page(actions=NEEDED[1:2],
                                                                      statements=(DESCRIBE,)))))


def test_the_vendored_file_is_written_and_verified(tmp_path, monkeypatch, capsys):
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "agentcore.json")
    monkeypatch.setattr(f, "__file__", str(tmp_path / "fetch.py"))
    assert f.main([], fetch=served()) == 0
    assert json.loads(f.OUTPUT.read_text())["memory"]["actions"] == ACTIONS
    assert f.main(["--verify"], fetch=served()) == 0
    assert f.main(["--verify"], fetch=served(page(statements=(statement(ACTIONS[:1]),)))) == 1
    assert "make iam-authorized-actions-sync" in capsys.readouterr().err

    def unreachable(url):
        raise OSError("no network")
    assert f.main(["--verify"], fetch=unreachable) == 2
