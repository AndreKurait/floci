"""Tests for fetch_mwaa_kms_permissions.py: what AWS's Amazon MWAA pages say an environment's KMS key needs."""
import json

import pytest

import fetch_mwaa_kms_permissions as f

KEY = "arn:aws:kms:*:<code>111122223333</code>:key/<code>YOUR_KMS_ID</code>"
ACTIONS = ["kms:DescribeKey", "kms:CreateGrant", "kms:GenerateDataKey*"]
SAID = ('Use the following policy if you want to create, and manage, your Amazon MWAA environments using a '
        '<a href="https://example.com">customer managed key</a> for encryption at-rest.\n'
        'To use a customer managed key, the IAM principal must have permission to access AWS KMS resources using the key '
        'stored in your account.')
OPERATIONS = ["kms:Encrypt", "kms:ReEncrypt*", "kms:CreateGrant"]


def administrator(actions: list[str] = ACTIONS, resource: str = KEY, **statement) -> str:
    aliases = {"Effect": "Allow", "Action": ["kms:ListAliases"], "Resource": "*"}
    on_key = {"Effect": "Allow", "Action": actions, "Resource": resource, **statement}
    return f"<pre><code>{json.dumps({'Version': '2012-10-17', 'Statement': [aliases, on_key]})}</code></pre>"


def policy(anchor: str, name: str, block: str) -> str:
    owned = json.dumps({"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Action": "airflow:*",
                                                               "Resource": "*"}]})
    return f'<h2 id="{anchor}">Full policy: {name}</h2><pre>{owned}</pre><p>{SAID}</p>{block}'


def access(first: str = administrator(), second: str = administrator()) -> str:
    return (f'<div id="main-col-body">{policy("console-full-access", "AmazonMWAAFullConsoleAccess", first)}'
            f'{policy("full-access-policy", "AmazonMWAAFullApiAccess", second)}'
            f'<h2 id="mwaa-read-only">Read-only policy: AmazonMWAAReadOnlyAccess</h2><p>Nothing here.</p></div>')


def grant(number: int, prefix: str, operations: list[str], region: str = "<code>us-east-1</code>", **members) -> str:
    given = {"Name": f"{prefix}<code>environment name</code>", "GranteePrincipal": f"airflow.{region}.amazonaws.com",
             "RetiringPrincipal": f"airflow.{region}.amazonaws.com", "Operations": operations, **members}
    return f'<h3 id="custom-keys-certs-grant-policies-{number}">Grant {number}</h3><pre>{json.dumps(given)}</pre>'


def grants_page(count: str = "two", *granted: str) -> str:
    each = granted or (grant(1, " mwaa-grant-for-env-", OPERATIONS), grant(2, "mwaa-fargate-access-for-", OPERATIONS[:2]))
    return (f'<div id="main-col-body"><h3 id="custom-keys-certs-grants">How it works</h3>'
            f"<p>Amazon MWAA uses and attaches {count} grant policies to your customer-managed KMS key. This is due to the "
            f"granular permissions required for an environment.</p>"
            f"<p>When you create an Amazon MWAA environment and specify a customer-managed KMS key, Amazon MWAA attaches "
            f"the grant policies to your customer-managed KMS key. These policies allow Amazon MWAA in "
            f'<code class="code">airflow.<code>us-east-1</code>.amazonaws.com</code> to use your customer-managed KMS key '
            f"to encrypt resources on your behalf that are owned by Amazon MWAA.</p>"
            f'<h2 id="custom-keys-certs-grant-policies">Grant policies</h2><p>Policies follow.</p>{"".join(each)}'
            f'<h2 id="custom-keys-certs-grant-policies-attach">Attaching</h2><pre>{{"Sid": "not a grant"}}</pre></div>')


API_PAGE = """<div id="main-col-body"><dl>
<dt id="mwaa-CreateEnvironment-request-IamRole"><span class="term"><b><a href="#x">IamRole</a></b></span></dt>
<dd><p>The Amazon Resource Name (ARN) of the execution role for your environment.</p></dd>
<dt id="mwaa-CreateEnvironment-request-KmsKey"><span class="term"><b><a href="#x">KmsKey</a></b></span></dt>
<dd><p>The AWS Key Management Service (KMS) key to encrypt the data in your environment. You can use an AWS owned CMK, or a
Customer managed CMK (advanced).</p><p>Type: String</p></dd>
</dl></div>"""


def pages(access_page: str = access(), grants: str = grants_page(), api: str = API_PAGE) -> dict[str, str]:
    return {f.ACCESS: access_page, f.GRANTS: grants, f.API: api}


def test_what_an_administrator_needs_of_the_key_is_read() -> None:
    callers = f.build(pages().__getitem__)["callers"]
    assert callers["policies"] == ["AmazonMWAAFullConsoleAccess", "AmazonMWAAFullApiAccess"]
    assert callers["actions"] == ACTIONS
    assert callers["resourceType"] == "key"
    assert callers["sentence"].startswith("Use the following policy if you want to create, and manage, your Amazon MWAA")


def test_the_grants_amazon_mwaa_attaches_are_read() -> None:
    built = f.build(pages().__getitem__)["grants"]
    assert built["region"] == "us-east-1"
    assert [(each["number"], each["name"]) for each in built["grants"]] == [
        (1, "mwaa-grant-for-env-"), (2, "mwaa-fargate-access-for-")]
    assert built["grants"][0] == {"number": 1, "name": "mwaa-grant-for-env-",
                                  "granteePrincipal": "airflow.us-east-1.amazonaws.com",
                                  "retiringPrincipal": "airflow.us-east-1.amazonaws.com", "operations": OPERATIONS}
    assert built["grants"][1]["operations"] == OPERATIONS[:2]
    assert built["sentences"][0].startswith("Amazon MWAA uses and attaches two grant policies")


def test_the_member_naming_the_key_is_read() -> None:
    assert f.build(pages().__getitem__)["keyMember"] == {
        "operation": "CreateEnvironment", "member": "KmsKey",
        "sentence": "The AWS Key Management Service (KMS) key to encrypt the data in your environment."}


@pytest.mark.parametrize("url, said, instead, message", [
    (f.ACCESS, "must have permission to access AWS KMS", "may want access to AWS KMS", "gives no policy for creating"),
    (f.ACCESS, "Full policy: AmazonMWAAFullConsoleAccess", "Full policy", "no policy after the sentence"),
    (f.ACCESS, '"kms:CreateGrant"', '"kms:Create Grant"', "not AWS KMS actions each once"),
    (f.ACCESS, '"kms:DescribeKey", "kms:CreateGrant"', '"kms:DescribeKey", "kms:DescribeKey"',
     "not AWS KMS actions each once"),
    (f.GRANTS, "attaches two grant policies", "adds two grants", "how many grants Amazon MWAA attaches"),
    (f.GRANTS, "attaches the grant policies to your", "keeps the grant policies for your", "when Amazon MWAA attaches"),
    (f.GRANTS, "These policies allow Amazon MWAA in", "These policies are for", "whom the grants are for"),
    (f.GRANTS, '"Operations": ["kms:Encrypt", "kms:ReEncrypt*", "kms:CreateGrant"]', '"Operations": []',
     "not AWS KMS actions each once"),
    (f.GRANTS, '"Operations": ["kms:Encrypt", "kms:ReEncrypt*", "kms:CreateGrant"]',
     '"Operations": ["kms:Encrypt", "kms:Encrypt"]', "not AWS KMS actions each once"),
    (f.GRANTS, "mwaa-fargate-access-for-<code>environment name</code>", "something else", "not a prefix and the"),
    (f.API, "key to encrypt the data in your environment", "key for your environment", "request members naming the key"),
    (f.API, "mwaa-CreateEnvironment-request-KmsKey", "mwaa-UpdateEnvironment-request-KmsKey", "its own operation"),
])
def test_a_page_saying_it_otherwise_is_refused(url: str, said: str, instead: str, message: str) -> None:
    given = pages()
    assert said in given[url]
    given[url] = given[url].replace(said, instead)
    with pytest.raises(ValueError, match=message):
        f.build(given.__getitem__)


def test_policies_giving_different_actions_are_refused() -> None:
    with pytest.raises(ValueError, match="different statements on the key"):
        f.build(pages(access(administrator(), administrator(ACTIONS[:2]))).__getitem__)


@pytest.mark.parametrize("block, message", [
    (administrator(Condition={"StringEquals": {"kms:ViaService": "airflow.us-east-1.amazonaws.com"}}), "layout changed"),
    (administrator(Effect="Deny"), "layout changed"),
    (administrator(resource="arn:aws:kms:*:<code>111122223333</code>:alias/YOUR_ALIAS"), "no key"),
    (f"<pre>{json.dumps({'Statement': [{'Effect': 'Allow', 'Action': ['kms:ListAliases'], 'Resource': '*'}]})}</pre>",
     "0 statements on a customer managed key"),
    ("<pre>not a policy</pre>", "no JSON"),
])
def test_a_statement_that_is_not_an_allow_on_a_key_is_refused(block: str, message: str) -> None:
    with pytest.raises(ValueError, match=message):
        f.build(pages(access(block)).__getitem__)


def test_a_policy_with_no_block_after_the_sentence_is_refused() -> None:
    with pytest.raises(ValueError, match="no policy after the sentence"):
        f.build(pages(access("")).__getitem__)


@pytest.mark.parametrize("granted, count, message", [
    ((grant(1, "a-", OPERATIONS),), "two", "not the 2 it says"),
    ((grant(1, "a-", OPERATIONS), grant(3, "b-", OPERATIONS)), "two", "not the 2 it says"),
    ((grant(1, "a-", OPERATIONS), grant(2, "b-", OPERATIONS, Constraints={})), "two", "no grant of"),
    ((grant(1, "a-", OPERATIONS), grant(2, "b-", OPERATIONS, region="eu-west-1")), "two",
     "not Amazon MWAA's endpoint in us-east-1"),
    ((grant(1, "a-", OPERATIONS), grant(2, "b-", OPERATIONS)), "many", "a number this does not read"),
])
def test_grants_other_than_the_page_says_are_refused(granted: tuple[str, ...], count: str, message: str) -> None:
    with pytest.raises(ValueError, match=message):
        f.build(pages(grants=grants_page(count, *granted)).__getitem__)


def test_a_page_giving_other_actions_is_stale() -> None:
    built = f.build(pages().__getitem__)
    assert not f.stale(built, pages())
    assert f.stale(built, pages(access(administrator(ACTIONS[:2]), administrator(ACTIONS[:2]))))
    assert f.stale(built, pages(grants=grants_page("two", grant(1, " mwaa-grant-for-env-", OPERATIONS[:1]),
                                                   grant(2, "mwaa-fargate-access-for-", OPERATIONS[:2]))))
