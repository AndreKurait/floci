"""What a user who creates an RDS or Aurora resource under a customer managed key needs is copied from AWS's guides."""
import json

import pytest

import fetch_rds_kms_permissions as f


def behalf(name):
    return (f"When <span>{name}</span>\n uses a customer managed key in cryptographic operations, it acts\n on behalf "
            f"of the user who is creating or changing the <span>{name}</span>\n resource.")


def creates(name):
    return (f"To create an <span>{name}</span>\n resource using a customer managed key, a user\n must have permissions "
            f"to call the following operations on the\n customer managed key:")


def via(name):
    return (f"You can make the IAM policy stricter in various ways. For example, if\n you want to allow the customer "
            f"managed key to be used only for requests that originate\n in <span>{name}</span>, use the "
            f"<a href=\"via\"> kms:ViaService condition key</a> with the "
            f"<code>rds.<code class=\"replaceable\">&lt;region&gt;</code>.amazonaws.com</code>\n value. Also, you can use the encryption context.")


def listed(*actions):
    items = "".join(f'<li class="listitem">\n<p>\n<code class="code">{action}</code>\n</p>\n</li>'
                    for action in actions)
    return f'<div class="itemizedlist">\n\n<ul class="itemizedlist">{items}</ul></div>'


def page(name="RDS", items=("kms:CreateGrant", "kms:DescribeKey"), heading=f.SECTION, lead=creates, who=behalf,
         value=via):
    return (f'<div id="main-col-body"><h2 id="other">Other</h2><p>{creates(name)}</p>{listed("kms:Encrypt")}'
            f'<h2 id="{heading}">Authorizing</h2><p>{who(name)}</p>\n<p>{lead(name)}</p>\n{listed(*items)}\n'
            f'<p>{value(name)}</p><h2 id="context">Context</h2></div><div class="prev-next"></div>')


def served(rds=None, aurora=None):
    return {f.PAGES["rds"]: rds or page(), f.PAGES["aurora"]: aurora or page("Aurora")}.__getitem__


def test_copies_what_each_guide_asks_of_the_user_creating_a_resource():
    built = f.build(served())
    assert built["_source"]["pages"] == list(f.PAGES.values())
    for name, called in (("rds", "RDS"), ("aurora", "Aurora")):
        assert built[name]["page"] == f.PAGES[name]
        assert built[name]["behalf"].startswith(f"When {called} uses a customer managed key")
        assert built[name]["creates"] == {
            "sentence": f"To create an {called} resource using a customer managed key, a user must have permissions to "
                        f"call the following operations on the customer managed key:",
            "actions": ["kms:CreateGrant", "kms:DescribeKey"]}
        assert built[name]["viaService"]["value"] == "rds.<region>.amazonaws.com"


@pytest.mark.parametrize("changed, refusal", [
    ({"heading": "other-section"}, "has no section " + f.SECTION),
    ({"items": ()}, "not one list of AWS KMS actions"),
    ({"items": ("kms:CreateGrant", "any other")}, "not one list of AWS KMS actions"),
    ({"lead": lambda name: "A user needs:"}, "not one list of AWS KMS actions"),
    ({"who": lambda name: "It acts for the user."}, "gives 0 sentences"),
    ({"who": lambda name: behalf(name) + " " + behalf(name)}, "gives 2 sentences"),
    ({"value": lambda name: "Use kms:ViaService."}, "gives 0 sentences"),
])
def test_a_changed_page_is_refused(changed, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.build(served(aurora=page("Aurora", **changed)))


def test_drift_is_detected_and_the_date_changes_nothing():
    original = f.build(served())
    original["_source"]["retrieved"] = "2000-01-01"
    pages = f.fetch_all(served())
    assert not f.stale(original, *pages)
    assert f.stale(original, pages[0], page("Aurora", items=("kms:DescribeKey",)))


def test_the_vendored_file_is_written_and_verified(tmp_path, monkeypatch, capsys):
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "rds.json")
    monkeypatch.setattr(f, "__file__", str(tmp_path / "fetch.py"))
    assert f.main([], fetch=served()) == 0
    assert json.loads(f.OUTPUT.read_text())["rds"]["creates"]["actions"] == ["kms:CreateGrant", "kms:DescribeKey"]
    assert f.main(["--verify"], fetch=served()) == 0
    assert f.main(["--verify"], fetch=served(rds=page(items=("kms:CreateGrant",)))) == 1
    assert "make iam-authorized-actions-sync" in capsys.readouterr().err

    def unreachable(url):
        raise OSError("no network")
    assert f.main(["--verify"], fetch=unreachable) == 2
