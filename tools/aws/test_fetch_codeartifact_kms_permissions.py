"""What a CodeArtifact domain's customer managed key needs is copied from AWS's pages and its check, drift refused."""
import json

import pytest

import fetch_codeartifact_kms_permissions as f

NEEDED = ('<code class="code">CreateDomain</code>, when providing a non-default encryption key, requires both '
          '<code>kms:DescribeKey</code>\n and <code>kms:CreateGrant</code> on the KMS key along with '
          '<code>codeartifact:CreateDomain</code>.')
SAID = NEEDED.replace("\n", "").replace("</code>", "").replace("<code>", "").replace('<code class="code">', "")
VIA = "codeartifact.us-west-2.amazonaws.com"
CONTEXT = '{"aws:codeartifact:domain": domain_arn}'
DOMAIN_ARN = "arn:aws:codeartifact:{ctx.region}:{ctx.account}:domain/{domain}"


def permissions(*said, heading=f.PERMISSIONS_SECTION):
    return (f'<div id="main-col-body"><h2 id="{heading}">Forward access sessions</h2><p>There are two actions.</p>'
            + "".join(f"<p>{each}</p>" for each in said or (NEEDED,))
            + '<h2 id="next">Next</h2></div><div class="prev-next"></div>')


def through_codeartifact(actions=("kms:CreateGrant", "kms:DescribeKey"), via=VIA, effect="Allow"):
    return {"Effect": effect, "Principal": {"AWS": "*"}, "Action": list(actions), "Resource": "*",
            "Condition": {"StringEquals": {"kms:CallerAccount": "111122223333", "kms:ViaService": via}}}


def policy(*statements, heading=f.POLICY_SECTION):
    document = {"Version": "2012-10-17", "Statement": [
        {"Effect": "Allow", "Principal": {"AWS": "root"}, "Action": "kms:*", "Resource": "*"},
        *(statements or (through_codeartifact(),))]}
    return (f'<div id="main-col-body"><h2 id="{heading}">Example key policy</h2>'
            f'<pre class="programlisting"><code>{json.dumps(document)}</code></pre>'
            '<h2 id="next">Next</h2></div><div class="prev-next"></div>')


def check(name="run", grantee="service", operations='{"Encrypt", "Decrypt"}', context=CONTEXT, arn=DOMAIN_ARN,
          more=""):
    return (f'def {name}(ctx) -> None:\n    domain = ctx.unique_name("a")\n    grant = grants[0]\n'
            f'    service = f"codeartifact.{{ctx.region}}.amazonaws.com"\n'
            f"    assert grant['GranteePrincipal'] == {grantee}, f\"held by {{grant}}\"\n"
            f"    assert grant.get('RetiringPrincipal') == service\n    want_ops = {operations}\n"
            f"    assert set(grant['Operations']) == want_ops\n    domain_arn = f\"{arn}\"\n    want_ctx = {context}\n"
            f"    got_ctx = grant.get('Constraints', {{}}).get('EncryptionContextSubset')\n"
            f"    assert got_ctx == want_ctx\n{more}")


def served(permission=None, key_policy=None, recorded=None):
    return {f.PERMISSIONS_PAGE: permission or permissions(), f.POLICY_PAGE: key_policy or policy(),
            f.CHECK: recorded or check()}.__getitem__


def test_copies_the_sentence_the_statement_and_the_grant():
    built = f.build(served())
    assert built["needed"] == {"sentence": SAID, "operation": "CreateDomain",
                               "actions": ["kms:DescribeKey", "kms:CreateGrant"]}
    assert built["keyPolicy"] == {"actions": ["kms:CreateGrant", "kms:DescribeKey"], "viaService": VIA}
    assert built["grant"] == {
        "granteePrincipal": "codeartifact.<Region>.amazonaws.com",
        "retiringPrincipal": "codeartifact.<Region>.amazonaws.com", "operations": ["Decrypt", "Encrypt"],
        "encryptionContextSubset": {"key": "aws:codeartifact:domain", "resource": "domain"}, "check": f.CHECK}


@pytest.mark.parametrize("changed, refusal", [
    ({"permission": permissions(heading="sessions")}, "has no section " + f.PERMISSIONS_SECTION),
    ({"permission": permissions("CreateDomain requires kms:CreateGrant on the KMS key.")}, "gives 0 sentences"),
    ({"permission": permissions(NEEDED, NEEDED)}, "gives 2 sentences"),
    ({"permission": permissions(NEEDED.replace("codeartifact:CreateDomain", "codeartifact:UpdateDomain"))},
     "gives 0 sentences"),
    ({"key_policy": policy(heading="example")}, "has no section " + f.POLICY_SECTION),
    ({"key_policy": policy({"Effect": "Allow", "Action": "kms:Encrypt"})}, "gives 0 statements"),
    ({"key_policy": policy(through_codeartifact(), through_codeartifact())}, "gives 2 statements"),
    ({"key_policy": policy(through_codeartifact(effect="Deny"))}, "not one Allow"),
    ({"recorded": check(name="walk")}, "has no function run"),
    ({"recorded": check(grantee="ctx.principal")}, "compares the grant's GranteePrincipal with"),
    ({"recorded": check(more="    assert grant['GranteePrincipal'] == 'other'\n")}, "with two values"),
    ({"recorded": check().replace("RetiringPrincipal", "Retiring")}, "of the grant, not"),
    ({"recorded": check(context='{"aws:codeartifact:domain": domain_arn, "other": "b"}')}, "not to the domain's ARN"),
    ({"recorded": check(arn="arn:aws:codeartifact:{ctx.region}:{ctx.account}:domain/any")}, "not to the domain's ARN"),
])
def test_a_changed_page_or_check_is_refused(changed, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.build(served(**changed))


def test_drift_is_detected_and_the_date_changes_nothing():
    original = f.build(served())
    original["_source"]["retrieved"] = "2000-01-01"
    pages = f.fetch_all(served())
    assert not f.stale(original, *pages)
    assert f.stale(original, pages[0], policy(through_codeartifact(["kms:CreateGrant"])), pages[2])
    assert f.stale(original, pages[0], pages[1], check(operations='{"Encrypt"}'))


def test_the_vendored_file_is_written_and_verified(tmp_path, monkeypatch, capsys):
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "codeartifact.json")
    monkeypatch.setattr(f, "__file__", str(tmp_path / "fetch.py"))
    assert f.main([], fetch=served()) == 0
    assert json.loads(f.OUTPUT.read_text())["_source"]["pages"] == [f.PERMISSIONS_PAGE, f.POLICY_PAGE, f.CHECK]
    assert f.main(["--verify"], fetch=served()) == 0
    assert f.main(["--verify"], fetch=served(recorded=check(operations='{"Encrypt"}'))) == 1
    assert "make iam-authorized-actions-sync" in capsys.readouterr().err

    def unreachable(url):
        raise OSError("no network")
    assert f.main(["--verify"], fetch=unreachable) == 2
