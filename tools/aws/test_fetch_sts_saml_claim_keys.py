#!/usr/bin/env python3
"""Tests for fetch_sts_saml_claim_keys.py, on pages in the markup of AWS's documentation."""
from __future__ import annotations

import json

import pytest

import fetch_sts_saml_claim_keys as f

OPERATORS = '<p>Works with <a href="./operators.html">string operators</a>.</p>'
KEYS = [("aud", "An endpoint URL to which SAML assertions are presented. The value comes from the Recipient field."),
        ("commonName[]", 'This is a <code class="code">commonName</code> attribute.'),
        ("cn[]", 'This is an <code class="code">eduOrg</code> attribute.'),
        ("primaryGroupSID[]", 'This is a <code class="code">primaryGroupSID</code> attribute.'),
        ("sub", "This is the subject of the claim, which identifies an individual user.")]
SESSION = ("Some SAML-based federation condition keys can be used in subsequent requests to authorize\n AWS operations "
           'in other services and <code class="code">AssumeRole</code> calls.')
TABLES = [("eduPerson or eduOrg attribute (<code>Name</code> key)",
           "Maps to this AWS context key (<code>FriendlyName</code> key)",
           [("urn:oid:2.5.4.3", "CN", "List of strings")]),
          ("AD attribute", "Maps to this AWS context key",
           [("http://schemas.xmlsoap.org/claims/CommonName", "commonName", "String")]),
          ("X.500 attribute", "Maps to this AWS context key", [("2.5.4.3", "commonName", "String")])]
ONE_CLAIM = ("You should include only one claim per AWS context key. If you include more than one,\n only one claim "
             "will be mapped. ")
PREFIX = ('If the format includes the prefix <code class="code">urn:oasis:names:tc:SAML:2.0:nameid-format</code>,\n'
          'that prefix is removed. For example, <code class="code">urn:oasis:names:tc:SAML:2.0:nameid-format:transient'
          '</code>\nis returned as <code class="code">transient</code>.')
QUALIFIER = ('<code class="code">BASE64 ( SHA1 ( "https://example.com/saml" + "123456789012" + "/MySAMLIdP" ) )</code>')

RFC_COMMON = ("2.3.  'cn'\n\n   The 'cn' ('commonName' in X.500) attribute type contains names.\n\n"
              "      ( 2.5.4.3 NAME 'cn'\n         SUP name )\n\n      ( 2.5.4.4 NAME 'sn'\n         SUP name )\n")
RFC_PRIMARY = "      ( 1.2.840.1.3 NAME 'primaryGroupSID'\n         EQUALITY caseIgnoreMatch )\n"
RFCS = (RFC_COMMON, RFC_PRIMARY)


def keys_page(keys=KEYS, session: str = SESSION, kept=("sub",)) -> str:
    body = "".join(f'<dt><b><span class="term"><div id="ck"></div>saml:{name}</span></b></dt>\n<dd>{OPERATORS}'
                   f"<p>{text}</p></dd>" for name, text in keys)
    items = "".join(f'<li class="listitem"><p><a href="#ck">saml:{name}</a></p></li>' for name in kept)
    return (f'<h3 id="condition-keys-saml_trust-policy">SAML role trust policies</h3><p>In the trust policy.</p><dl>'
            f'{body}</dl><h2 id="cross-condition-keys-saml">Cross-service keys</h2><p>{session} These are the '
            f'following condition keys.</p><ul>{items}</ul>'
            '<h2 id="condition-keys-sts">Available keys for AWS STS</h2><dl><dt>'
            f"sts:Other</dt><dd>{OPERATORS}</dd></dl>")


def assertions_page(tables=TABLES, one_claim: str = ONE_CLAIM) -> str:
    def rows(table):
        return "".join("<tr>" + "".join(f'<td tabindex="-1"><p>{cell}</p></td>' for cell in row) + "</tr>"
                       for row in table)
    return (f"<table><thead><tr><th>Another</th></tr></thead></table><div><p>{one_claim}</p></div>" + "".join(
        f"<table><thead><tr><th>{first}</th><th>{second}</th><th>Type</th></tr></thead>{rows(table)}</table>"
        for first, second, table in tables))


def api_page(prefix: str = PREFIX, qualifier: str = QUALIFIER) -> str:
    return (f"<dl><dt>NameQualifier</dt><dd><p>A hash value.</p><p>\n{qualifier}\n</p></dd><dt>SubjectType</dt><dd><p>"
            f"The format of the name ID. {prefix} If the format includes any other prefix, it is returned.</p>"
            f"</dd></dl>")


def test_the_keys_and_the_attributes_they_are_read_from_are_copied_as_the_pages_give_them():
    built = f.build(keys_page(), assertions_page(), api_page(), *RFCS)
    assert [(row["key"], row["list"], row["attribute"]) for row in built["keys"]] == [
        ("aud", False, False), ("commonName", True, True), ("cn", True, True), ("primaryGroupSID", True, True),
        ("sub", False, False)]
    assert built["keys"][1]["sentence"] == "This is a commonName attribute."
    assert built["session"] == {"sentence": "Some SAML-based federation condition keys can be used in subsequent "
                                            "requests to authorize AWS operations in other services and AssumeRole "
                                            "calls.",
                                "keys": ["sub"]}
    # The key as the condition keys page spells it, which the tables spell otherwise.
    assert built["attributes"] == {"sentence": "If you include more than one, only one claim will be mapped.", "rows": [
        {"attribute": "urn:oid:2.5.4.3", "key": "cn", "list": True},
        {"attribute": "http://schemas.xmlsoap.org/claims/CommonName", "key": "commonName", "list": False},
        {"attribute": "2.5.4.3", "key": "commonName", "list": False}]}
    assert [(row["identifier"], row["key"], row["page"]) for row in built["identifiers"]] == [
        ("2.5.4.3", "cn", f.DEFINITIONS[0]), ("1.2.840.1.3", "primaryGroupSID", f.DEFINITIONS[1])]
    assert built["identifiers"][0]["definition"] == "( 2.5.4.3 NAME 'cn'"
    assert built["values"]["subjectType"]["prefix"] == "urn:oasis:names:tc:SAML:2.0:nameid-format"
    assert built["values"]["nameQualifier"] == \
        'BASE64 ( SHA1 ( "https://example.com/saml" + "123456789012" + "/MySAMLIdP" ) )'


@pytest.mark.parametrize("pages", [
    (keys_page().replace("condition-keys-saml_trust-policy", "other"), assertions_page(), api_page(), *RFCS),
    (keys_page().replace("cross-condition-keys-saml", "other"), assertions_page(), api_page(), *RFCS),
    (keys_page(KEYS + [("sub", "This is the subject.")]), assertions_page(), api_page(), *RFCS),
    (keys_page([("aud", "An endpoint URL.")]), assertions_page(), api_page(), *RFCS),
    (keys_page().replace("string operators", "other operators"), assertions_page(), api_page(), *RFCS),
    (keys_page(session="Some keys can be used."), assertions_page(), api_page(), *RFCS),
    (keys_page(kept=("other",)), assertions_page(), api_page(), *RFCS),
    (keys_page(kept=()), assertions_page(), api_page(), *RFCS),
    (keys_page(), assertions_page(TABLES[:2]), api_page(), *RFCS),
    (keys_page(), assertions_page(TABLES[:2] + [TABLES[1]]), api_page(), *RFCS),
    # A row's key is one of an attribute.
    (keys_page(), assertions_page(TABLES[:2] + [("X.500 attribute", "Maps to this AWS context key",
                                                 [("2.5.4.3", "sub", "String")])]), api_page(), *RFCS),
    (keys_page(), assertions_page(TABLES[:2] + [("X.500 attribute", "Maps to this AWS context key",
                                                 [("2.5.4.3", "commonName", "Number")])]), api_page(), *RFCS),
    (keys_page(), assertions_page(one_claim="Include one claim."), api_page(), *RFCS),
    (keys_page(), assertions_page(), api_page(prefix="The prefix is removed."), *RFCS),
    (keys_page(), assertions_page(), api_page(prefix=PREFIX.replace(":transient", ":persistent")), *RFCS),
    (keys_page(), assertions_page(), api_page(qualifier='BASE64 ( SHA1 ( "https://example.com/saml" ) )'),
     *RFCS),
    # An RFC that defines no attribute by the name of a key, and an attribute defined twice.
    (keys_page(), assertions_page(), api_page(), RFCS[0], RFC_PRIMARY.replace("primaryGroupSID", "co")),
    (keys_page(), assertions_page(), api_page(), RFCS[0], RFC_PRIMARY + RFCS[0]),
])
def test_a_page_with_another_layout_or_wording_is_refused(pages):
    with pytest.raises(ValueError):
        f.build(*pages)


def test_the_vendored_file_is_verified_against_the_pages(tmp_path, monkeypatch, capsys):
    pages = {f.KEYS_PAGE: keys_page(), f.ASSERTIONS_PAGE: assertions_page(), f.API_PAGE: api_page(),
             **dict(zip(f.DEFINITIONS, RFCS))}
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "keys.json")
    monkeypatch.setattr(f, "__file__", str(tmp_path / "fetch.py"))
    assert f.main([], pages.__getitem__) == 0
    assert json.loads(f.OUTPUT.read_text())["session"]["keys"] == ["sub"]
    assert f.main(["--verify"], pages.__getitem__) == 0
    pages[f.KEYS_PAGE] = keys_page(kept=("sub", "aud"))
    assert f.main(["--verify"], pages.__getitem__) == 1
    assert "no longer says" in capsys.readouterr().err

    def unreachable(url: str) -> str:
        raise OSError("no route")
    assert f.main(["--verify"], unreachable) == 2
