#!/usr/bin/env python3
"""Tests for fetch_iam_principal_types.py, on pages in the IAM User Guide's markup."""
from __future__ import annotations

import pytest

import fetch_iam_principal_types as f

PAGE = ('<pre class="programlisting"><code class="nohighlight">'
        '&lt;version_block&gt; = "Version" : ("2008-10-17" | "2012-10-17")\n\n'
        "&lt;statement_block&gt; = \"Statement\" : [ &lt;statement&gt;, &lt;statement&gt;, ... ]\n\n"
        '&lt;principal_block&gt; = ("Principal" | "NotPrincipal") : ("*" | &lt;principal_map&gt;)\n\n'
        "&lt;principal_map&gt; = <span>{</span> &lt;principal_map_entry&gt;, &lt;principal_map_entry&gt;, ... }\n\n"
        '&lt;principal_map_entry&gt; = ("AWS" | "Federated" | "Service" | "CanonicalUser") :   \n'
        "    [&lt;principal_id_string&gt;, &lt;principal_id_string&gt;, ...]\n</code></pre>")

ROLE_FORM = ('<pre class="programlisting"><code class="json">"Principal": { "AWS": "arn:aws:iam::'
             '<code class="replaceable">AWS-account-ID</code>:role/<code class="replaceable">role-name</code>" }'
             '</code></pre>')
ROLE_NOTE = ('<div class="awsdocs-note"><p>If your <code class="code">Principal</code> element in a role trust policy '
             'contains an ARN that points to a specific IAM role, then that ARN transforms to the role\'s unique '
             'principal ID when you save the policy. However, if you delete the role, then you break the '
             'relationship. When this happens, the principal ID appears in resource-based policies because AWS can '
             'no longer map it back to a valid ARN.</p></div>')
ROLE = ROLE_FORM + ROLE_NOTE
USER = ('<pre class="programlisting"><code class="json">"Principal": { "AWS": "arn:aws:iam::<code class="replaceable">'
        'AWS-account-ID</code>:user/<code class="replaceable">user-name</code>" }</code></pre>'
        '<pre class="programlisting"><code class="json">"Principal": { "AWS": [ "arn:aws:iam::1:user/a" ] }'
        '</code></pre>'
        '<p>If your Principal element in a role trust policy contains an ARN that points to a specific IAM user, then '
        'IAM transforms the ARN to the user\'s unique principal ID when you save the policy. When this happens, the '
        'principal ID appears in resource-based policies because AWS can no longer map it back to a valid ARN.</p>')
GROUP = ('<p>You can specify any of the following principals in a policy:</p><ul><li><p>IAM users</p></li></ul>'
         '<p>You cannot identify a user group as a principal in a policy (such as a resource-based policy) because '
         'groups relate to permissions, not authentication, and principals are authenticated IAM entities.</p>')
PRINCIPAL = GROUP + ROLE + USER
SHOWN = ("When this happens, the principal ID appears in resource-based policies because AWS can no longer map it back "
         "to a valid ARN.")
ORIGIN = ('<h5 id="private-content-updating-s3-bucket-policies-principal">Specify an OAI as the <code class="code">'
          'Principal</code> in a bucket policy</h5><p>To specify an OAI as the <code class="code">Principal</code> in '
          "an Amazon S3 bucket\n    policy, use the OAI's Amazon Resource Name (ARN), which includes the\n    OAI's "
          "ID. "
          'For example:</p>\n<pre class="programlisting"><code class="nohighlight">"Principal": <span>{</span>\n'
          '    "AWS": "arn:aws:iam::cloudfront:user/CloudFront Origin Access Identity <code class="replaceable">'
          '&lt;origin access identity ID&gt;</code>"\n}</code></pre>')

RENAME = ('<p>When you change a user\'s name or path, the following happens:</p><div class="itemizedlist"><ul '
          'class="itemizedlist"><li class="listitem"><p>The unique ID for the user remains the same.</p></li>'
          '<li class="listitem"><p>Any resource or role policies that refer to the user as a principal (the user is '
          'being granted access) are automatically updated to use the new name or path. For example, any queue-based '
          'policies in Amazon SQS or resource-based policies in Amazon S3 are automatically updated to use the new '
          'name and path.</p></li></ul></div>')
RENAMED = ("Any resource or role policies that refer to the user as a principal (the user is being granted access) are "
           "automatically updated to use the new name or path.")

CONTROLS_HEAD = "<th>OIDC IdP</th><th>OIDC URL</th><th>Tenancy Claim</th><th>Required Claims</th>"
GITHUB = ('<tr><td tabindex="-1"><a href="https://docs.github.com"><span>GitHub\n     actions</span></a></td>'
          '<td tabindex="-1"><code class="code">https://token.actions.githubusercontent.com</code></td>'
          '<td tabindex="-1">sub or job_workflow_ref</td><td tabindex="-1"><p><code class="code">\n'
          '   token.actions.githubusercontent.com:sub</code> or <code class="code">'
          'token.actions.githubusercontent.com:job_workflow_ref</code></p></td></tr>')
TURBONOMIC = ('<tr><td>IBM Turbonomic SaaS*</td><td><ul><li><code>https://one.example/a</code></li><li><code>'
              'https://two.example</code></li></ul></td><td>sub</td><td><ul><li><code>one.example/a:sub</code></li>'
              '<li><code>two.example:sub</code></li></ul></td></tr>')
CONTROLS = ('<p>For recognized shared OpenID Connect (OIDC) identity providers (IdPs), IAM requires explicit '
            'evaluation of specific claims in role trust policies. These required claims are evaluated during role '
            'creation.</p>'
            '<p>Identity-provider controls will not be evaluated by IAM for existing OIDC role trust policies.</p>'
            '<table><thead><tr><th>Characteristic</th></tr></thead><tr><td>Issuer</td></tr></table>'
            '<p>If identity-provider controls are not configured in the role trust policy, the role creation or update '
            'will fail with a <code class="code">MalformedPolicyDocument</code> error.</p>'
            f'<table id="d0e2"><thead><tr>{CONTROLS_HEAD}</tr></thead>{GITHUB}{TURBONOMIC}</table>')


def page(served: str = PAGE, principal: str = PRINCIPAL, origin: str = ORIGIN, rename: str = RENAME,
         controls: str = CONTROLS, china: str = CONTROLS):
    return {f.PAGE: served, f.PRINCIPAL_PAGE: principal, f.ORIGIN_PAGE: origin, f.RENAME_PAGE: rename,
            f.CONTROLS_PAGE: controls, f.CHINA_CONTROLS_PAGE: china}.__getitem__


def test_the_types_are_read_in_the_grammar_order_with_their_rule():
    built = f.build(page())
    assert built["principalTypes"] == {
        "types": ["AWS", "Federated", "Service", "CanonicalUser"],
        "rule": '<principal_map_entry> = ("AWS" | "Federated" | "Service" | "CanonicalUser") :'}


def test_each_block_is_read_with_its_elements_and_the_values_the_grammar_allows():
    assert f.build(page())["blocks"] == {
        "version": {"elements": ["Version"], "values": ["2008-10-17", "2012-10-17"],
                    "rule": '<version_block> = "Version" : ("2008-10-17" | "2012-10-17")'},
        "statement": {"elements": ["Statement"], "rule": '<statement_block> = "Statement" :'},
        "principal": {"elements": ["Principal", "NotPrincipal"],
                      "rule": '<principal_block> = ("Principal" | "NotPrincipal") :'}}


MAP = "&lt;principal_map&gt; = <span>"


def before_map(rule: str) -> str:
    """The page with `rule` written again before the principal map's."""
    return PAGE.replace(MAP, rule + "\n" + MAP)


def test_a_block_given_twice_the_same_is_read_once():
    again = before_map('&lt;version_block&gt; = "Version" : ("2008-10-17" | "2012-10-17" )')
    assert f.build(page(again))["blocks"]["version"]["values"] == ["2008-10-17", "2012-10-17"]


@pytest.mark.parametrize("served, message", [
    (before_map('&lt;principal_block&gt; = ("Principal") :'), "principal block twice"),
    (before_map('&lt;version_block&gt; = "Version" : ("2012-10-17")'), "version block twice"),
    (PAGE.replace("_block&gt; =", "_block&gt; :="), "no rule for a block"),
])
def test_a_page_giving_a_block_twice_otherwise_or_none_is_refused(served, message):
    with pytest.raises(ValueError, match=message):
        f.build(page(served))


@pytest.mark.parametrize("served", [
    PAGE.replace("&lt;principal_map_entry&gt; = (", "&lt;principal_map_entry&gt; := ("),
    PAGE.replace('"AWS" | ', '"AWS", '),
    PAGE + PAGE,
])
def test_a_page_giving_the_rule_otherwise_or_twice_is_refused(served):
    with pytest.raises(ValueError, match="principal map entry"):
        f.build(page(served))


def test_each_principal_iam_resolves_on_save_is_read_with_the_form_given_before_it():
    assert f.build(page())["resolvedOnSave"] == [
        {"entity": "role", "principal": "arn:aws:iam::AWS-account-ID:role/role-name",
         "sentence": "If your Principal element in a role trust policy contains an ARN that points to a specific IAM "
                     "role, then that ARN transforms to the role's unique principal ID when you save the policy.",
         "shown": SHOWN},
        {"entity": "user", "principal": "arn:aws:iam::AWS-account-ID:user/user-name",
         "sentence": "If your Principal element in a role trust policy contains an ARN that points to a specific IAM "
                     "user, then IAM transforms the ARN to the user's unique principal ID when you save the policy.",
         "shown": SHOWN},
    ]


@pytest.mark.parametrize("principal, message", [
    (PRINCIPAL.replace("when you save the policy", "when you store the policy"), "says of no principal"),
    (GROUP + ROLE_NOTE + USER, "with no principal given before it"),
    (PRINCIPAL + ROLE, "an entity twice"),
    (GROUP + ROLE.replace("no longer map it back", "not map it back") + USER, "what a policy shows once it is deleted"),
])
def test_a_principal_page_saying_it_otherwise_or_without_a_form_is_refused(principal, message):
    with pytest.raises(ValueError, match=message):
        f.build(page(principal=principal))


def test_each_entity_a_policy_cannot_name_as_a_principal_is_read_with_its_sentence():
    assert f.build(page())["neverPrincipals"] == [
        {"entity": "group",
         "sentence": "You cannot identify a user group as a principal in a policy (such as a resource-based policy) "
                     "because groups relate to permissions, not authentication, and principals are authenticated IAM "
                     "entities."}]


@pytest.mark.parametrize("principal, message", [
    (ROLE + USER, "says of no entity that a policy cannot name it"),
    (PRINCIPAL + GROUP, "says twice that a policy cannot name an entity"),
])
def test_a_principal_page_saying_of_no_entity_or_twice_that_it_is_never_a_principal_is_refused(principal, message):
    with pytest.raises(ValueError, match=message):
        f.build(page(principal=principal))


def test_the_file_is_stale_when_a_page_says_something_else():
    vendored = f.build(page())
    pages = {f.PAGE: PAGE, f.PRINCIPAL_PAGE: PRINCIPAL, f.ORIGIN_PAGE: ORIGIN, f.RENAME_PAGE: RENAME,
             f.CONTROLS_PAGE: CONTROLS, f.CHINA_CONTROLS_PAGE: CONTROLS}
    role_renamed = RENAME.replace("the user as a principal (the user is", "the role as a principal (the role is")
    assert not f.stale(vendored, pages)
    assert f.stale(vendored, {**pages, f.PAGE: PAGE.replace('"CanonicalUser"', '"CanonicalUser" | "Other"')})
    assert f.stale(vendored, {**pages, f.PRINCIPAL_PAGE: GROUP + ROLE, f.RENAME_PAGE: role_renamed})
    assert f.stale(vendored, {**pages, f.PRINCIPAL_PAGE: GROUP.replace("user group", "user role") + ROLE + USER})
    assert f.stale(vendored, {**pages, f.ORIGIN_PAGE: ORIGIN.replace("CloudFront Origin", "CloudFront Edge Origin")})
    assert f.stale(vendored, {**pages, f.RENAME_PAGE: role_renamed})
    assert f.stale(vendored, {**pages, f.CONTROLS_PAGE: CONTROLS.replace(GITHUB, "")})


def test_the_principal_of_an_origin_access_identity_is_read_with_its_sentence():
    assert f.build(page())["originAccessIdentity"] == {
        "principal": "arn:aws:iam::cloudfront:user/CloudFront Origin Access Identity <origin access identity ID>",
        "sentence": "To specify an OAI as the Principal in an Amazon S3 bucket policy, use the OAI's Amazon Resource "
                    "Name (ARN), which includes the OAI's ID."}


@pytest.mark.parametrize("origin", [ORIGIN.replace("which includes", "holding"), ORIGIN + ORIGIN])
def test_an_origin_page_giving_the_principal_otherwise_or_twice_is_refused(origin):
    with pytest.raises(ValueError, match="origin access identity"):
        f.build(page(origin=origin))


def test_the_entity_a_policy_follows_to_its_new_name_is_read_with_its_sentence():
    assert f.build(page())["renamed"] == {"entity": "user", "sentence": RENAMED}


@pytest.mark.parametrize("rename, message", [
    (RENAME.replace("automatically updated", "updated"), "not once"),
    (RENAME + RENAME, "not once"),
    (RENAME.replace("refer to the user as a principal (the user is", "refer to the group as a principal (the group is"),
     "which it does not keep by its unique id"),
])
def test_a_rename_page_saying_it_otherwise_twice_or_of_an_entity_not_kept_by_its_id_is_refused(rename, message):
    with pytest.raises(ValueError, match=message):
        f.build(page(rename=rename))


def test_each_shared_provider_is_read_with_the_condition_keys_a_trust_policy_has_to_evaluate():
    controls = f.build(page())["identityProviderControls"]
    assert controls["sentence"].startswith("For recognized shared OpenID Connect (OIDC) identity providers (IdPs), ")
    assert controls["refused"]["code"] == "MalformedPolicyDocument"
    assert controls["existing"] == ("Identity-provider controls will not be evaluated by IAM for existing OIDC role "
                                    "trust policies.")
    assert controls["providers"] == [
        {"name": "GitHub actions", "urls": ["https://token.actions.githubusercontent.com"],
         "claims": ["sub", "job_workflow_ref"],
         "keys": ["token.actions.githubusercontent.com:sub", "token.actions.githubusercontent.com:job_workflow_ref"]},
        {"name": "IBM Turbonomic SaaS*", "urls": ["https://one.example/a", "https://two.example"], "claims": ["sub"],
         "keys": ["one.example/a:sub", "two.example:sub"]},
    ]


def test_a_provider_of_the_china_regions_alone_comes_after_those_of_the_others():
    own = CONTROLS.replace("two.example", "two.example.cn")
    providers = f.build(page(china=own))["identityProviderControls"]["providers"]
    assert [row["urls"] for row in providers] == [["https://token.actions.githubusercontent.com"],
                                                  ["https://one.example/a", "https://two.example"],
                                                  ["https://one.example/a", "https://two.example.cn"]]
    with pytest.raises(ValueError, match=r"docs\.amazonaws\.cn/.* lists no shared provider"):
        f.build(page(china=CONTROLS.replace(GITHUB, "").replace(TURBONOMIC, "")))


@pytest.mark.parametrize("controls, message", [
    (CONTROLS.replace("IAM requires explicit", "IAM recommends explicit"), "says 0 times, not once, that IAM requires"),
    (CONTROLS + CONTROLS, "says 2 times, not once"),
    (CONTROLS.replace("will fail with", "can fail with"), "what a role whose trust policy lacks them"),
    (CONTROLS.replace("will not be evaluated", "will be evaluated"), "that an existing trust policy is not held"),
    (CONTROLS.replace("Tenancy Claim", "Claim"), "has 0 tables headed"),
    (CONTROLS.replace(GITHUB, "").replace(TURBONOMIC, ""), "lists no shared provider"),
    (CONTROLS.replace("<td>sub</td>", ""), "has a row of 3 cells, not 4"),
    (CONTROLS.replace("</code> or <code", "</code> and <code"), "a row that is not a provider"),
    (CONTROLS.replace("<code>https://two.example</code>", "https://two.example"), "a row that is not a provider"),
])
def test_a_controls_page_saying_it_otherwise_or_listing_no_provider_is_refused(controls, message):
    with pytest.raises(ValueError, match=message):
        f.build(page(controls=controls))
