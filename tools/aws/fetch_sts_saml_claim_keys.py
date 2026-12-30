#!/usr/bin/env python3
"""Vendor how the IAM User Guide and the AWS STS API reference map a SAML assertion to the condition keys a role's
trust policy reads into tools/aws/sources/sts-saml-claim-keys.json, a source of the IAM authorized actions table.

The IAM User Guide's page on condition keys lists, under "SAML role trust policies", the keys a trust policy can test,
those marked `[]` holding a list, each with a sentence: "This is an eduPerson attribute" of one read from an attribute
of the assertion, and what it holds of every other one. Under "Cross-service SAML-based AWS STS federation context
keys" it lists the ones that "can be used in subsequent requests to authorize AWS operations in other services and
AssumeRole calls".

    https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_policies_iam-condition-keys.html#condition-keys-saml

The page on configuring assertions has, under "Mapping SAML attributes to AWS trust policy context keys", a table for
eduPerson and eduOrg, for Active Directory and for X.500 attributes: the attribute's name, the key it maps to and the
key's type. It says "You should include only one claim per AWS context key. If you include more than one, only one claim
will be mapped", and not which.

    https://docs.aws.amazon.com/IAM/latest/UserGuide/id_roles_providers_create_saml_assertions.html

The AWS STS API reference gives how two of the values are written, beside what AssumeRoleWithSAML answers of them:

    NameQualifier   BASE64 ( SHA1 ( "https://example.com/saml" + "123456789012" + "/MySAMLIdP" ) )
    SubjectType     If the format includes the prefix urn:oasis:names:tc:SAML:2.0:nameid-format, that prefix is removed.
                    For example, urn:oasis:names:tc:SAML:2.0:nameid-format:transient is returned as transient.

    https://docs.aws.amazon.com/STS/latest/APIReference/API_AssumeRoleWithSAML.html

The X.500 table gives some attributes another object identifier than the one the attribute is registered with, such as
0.9.2342.19200300100.1.3 for mail, and an identity provider names an attribute by the registered one. The RFCs that
define the attributes give it:

    ( 0.9.2342.19200300.100.1.3 NAME 'mail'

    https://www.rfc-editor.org/rfc/rfc4519.txt
    https://www.rfc-editor.org/rfc/rfc4524.txt

This script copies each key with its sentences, each row of the three tables, these two passages, and the identifier of
each attribute the RFCs name as one of the keys, as they stand. A page whose tables have other columns, whose list names
a key otherwise, or that words one of these sentences otherwise is refused, so a reworded page fails rather than giving
a key. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_sts_saml_claim_keys.py           # rewrite the vendored file
    python3 tools/aws/fetch_sts_saml_claim_keys.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import argparse
import html
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import http_fetch

KEYS_PAGE = "https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_policies_iam-condition-keys.html"
ASSERTIONS_PAGE = "https://docs.aws.amazon.com/IAM/latest/UserGuide/id_roles_providers_create_saml_assertions.html"
API_PAGE = "https://docs.aws.amazon.com/STS/latest/APIReference/API_AssumeRoleWithSAML.html"
DEFINITIONS = ("https://www.rfc-editor.org/rfc/rfc4519.txt", "https://www.rfc-editor.org/rfc/rfc4524.txt")
# The sections of the condition keys page on what a SAML role's trust policy reads and on what a session keeps of it.
TRUST_SECTION = "condition-keys-saml_trust-policy"
SESSION_SECTION = "cross-condition-keys-saml"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/sts-saml-claim-keys.json"

# The second and third column of each table of attributes, the second in either of the page's wordings.
KEY_COLUMN_RE = re.compile(r"^Maps to this AWS context key(?: \(FriendlyName key\))?$")
TYPES = {"String": False, "List of strings": True}
KEY_RE = re.compile(r"^saml:(?P<key>[A-Za-z][A-Za-z0-9_]*)(?P<list>\[\])?$")
NAME_RE = re.compile(r"^[A-Za-z][A-Za-z0-9_]*$")
ATTRIBUTE_NAME_RE = re.compile(r"^(?:urn:oid:|https?://)?[A-Za-z0-9./_-]+$")
# How an RFC opens the definition of an attribute: its object identifier and its name.
DEFINITION_RE = re.compile(r"\( (?P<identifier>[0-9]+(?:\.[0-9]+)+) NAME '(?P<name>[A-Za-z0-9-]+)'")
# A key's sentence saying it is read from an attribute of the assertion.
ATTRIBUTE_RE = re.compile(r"^This is an? [A-Za-z0-9]+ attribute\.$")
OPERATORS_RE = re.compile(r"^Works with string operators\.$")
SESSION_RE = re.compile(r"^Some SAML-based federation condition keys can be used in subsequent requests to authorize "
                        r"AWS operations in other services and AssumeRole calls\.$")
ONE_CLAIM_RE = re.compile(r"^If you include more than one, only one claim will be mapped\.$")
PREFIX_RE = re.compile(r"^If the format includes the prefix (?P<prefix>urn:[A-Za-z0-9:.-]+), that prefix is removed\.$")
PREFIX_EXAMPLE_RE = re.compile(r"^For example, (?P<format>urn:[A-Za-z0-9:.-]+) is returned as (?P<type>[a-z]+)\.$")
QUALIFIER_RE = re.compile(r'^BASE64 \( SHA1 \( "(?P<issuer>[^"]+)" \+ "(?P<account>[0-9]{12})" \+ '
                          r'"/(?P<provider>[A-Za-z0-9]+)" \) \)$')


def _text(fragment: str) -> str:
    text = re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", "", fragment))).strip()
    return re.sub(r"\s+([.,])", r"\1", text)


def _paragraphs(fragment: str) -> list[str]:
    """Each paragraph of the fragment as one line of text."""
    return [text for text in (_text(body) for body in re.findall(r"<p\b[^>]*>(.*?)</p>", fragment, re.S)) if text]


def _sentences(fragment: str) -> list[str]:
    return [sentence for paragraph in _paragraphs(fragment)
            for sentence in re.split(r"(?<=\.)\s+", paragraph) if sentence]


def _one(pattern: re.Pattern, texts: list[str], what: str, page: str) -> re.Match:
    found = [match for match in map(pattern.match, texts) if match is not None]
    if len(found) != 1:
        raise ValueError(f"{page} no longer says in one sentence {what}: its wording changed")
    return found[0]


def _section(page: str, name: str) -> str:
    """The markup under a heading of the condition keys page, up to the next heading."""
    section = re.search(r'<h[1-3] id="' + re.escape(name) + r'"[^>]*>(?P<body>.*?)(?=<h[1-3]\b|$)', page, re.S)
    if section is None:
        raise ValueError(f"{KEYS_PAGE} has no section {name}: its layout changed")
    return section.group("body")


def keys(page: str) -> list[dict]:
    """The keys of the trust policy section, each with whether it can hold a list, whether it is read from an attribute
    of the assertion, and the sentences on what it holds."""
    rows = []
    for term, body in re.findall(r"<dt\b[^>]*>(.*?)</dt>\s*<dd\b[^>]*>(.*?)</dd>", _section(page, TRUST_SECTION), re.S):
        name, sentences = KEY_RE.match(_text(term)), _sentences(body)
        if name is None or len(sentences) < 2 or not OPERATORS_RE.match(sentences[0]):
            raise ValueError(f"{KEYS_PAGE} lists '{_text(term)}' with {sentences}, which is not a saml: key with the "
                             f"operators it works with and what it holds")
        rows.append({"key": name.group("key"), "list": name.group("list") is not None,
                     "attribute": len(sentences) == 2 and ATTRIBUTE_RE.match(sentences[1]) is not None,
                     "sentence": " ".join(sentences[1:])})
    if not rows or len({row["key"].lower() for row in rows}) != len(rows) \
            or all(row["attribute"] for row in rows) or not any(row["attribute"] for row in rows):
        raise ValueError(f"{KEYS_PAGE} gives no keys of an assertion's attributes and of its other parts, or one "
                         f"twice: its layout changed")
    return rows


def session(page: str, known: set[str]) -> dict:
    """The keys the page says a session keeps for its later requests, and the sentence saying so."""
    markup = _section(page, SESSION_SECTION)
    lead = _one(SESSION_RE, _sentences(markup), "which keys can be used in subsequent requests", KEYS_PAGE)
    names = [KEY_RE.match(text) for text in map(_text, re.findall(r"<li\b[^>]*>(.*?)</li>", markup, re.S))]
    if not names or None in names or not {name.group("key") for name in names} <= known:
        raise ValueError(f"{KEYS_PAGE} lists for subsequent requests what is no key of a trust policy")
    return {"sentence": lead.group(0), "keys": [name.group("key") for name in names]}


def attributes(page: str, known: dict[str, str]) -> dict:
    """The rows of the page's tables of attributes, each the attribute's name, the key it maps to as the condition keys
    page spells it (`known`, by its lower case) and whether the key holds a list; and the sentence on two claims."""
    rows, tables = [], 0
    for table in re.findall(r"<table\b.*?</table>", page, re.S):
        header = [_text(cell) for cell in re.findall(r"<th\b[^>]*>(.*?)</th>", table, re.S)]
        if len(header) != 3 or not KEY_COLUMN_RE.match(header[1]):
            continue
        if header[2] != "Type":
            raise ValueError(f"{ASSERTIONS_PAGE} heads a table of attributes {header}")
        tables += 1
        for row in re.findall(r"<tr>(.*?)</tr>", table, re.S):
            cells = [_text(cell) for cell in re.findall(r"<td\b[^>]*>(.*?)</td>", row, re.S)]
            if not cells:
                continue
            if len(cells) != 3 or not ATTRIBUTE_NAME_RE.match(cells[0]) or not NAME_RE.match(cells[1]) \
                    or cells[2] not in TYPES or cells[1].lower() not in known:
                raise ValueError(f"{ASSERTIONS_PAGE} has a row {cells} that is not an attribute, the key of an "
                                 f"attribute it maps to and the key's type")
            rows.append({"attribute": cells[0], "key": known[cells[1].lower()], "list": TYPES[cells[2]]})
    if tables != 3 or len({row["attribute"] for row in rows}) != len(rows):
        raise ValueError(f"{ASSERTIONS_PAGE} has {tables} tables of attributes, not 3, or maps one twice")
    one = _one(ONE_CLAIM_RE, _sentences(page), "that only one claim of a key is mapped", ASSERTIONS_PAGE)
    return {"sentence": one.group(0), "rows": rows}


def identifiers(definitions: tuple[str, ...], known: dict[str, str]) -> list[dict]:
    """The object identifier of each attribute an RFC defines by the name of a key (`known`, by its lower case)."""
    rows = [{"identifier": found.group("identifier"), "key": known[found.group("name").lower()],
             "definition": found.group(0), "page": page}
            for page, text in zip(DEFINITIONS, definitions, strict=True) for found in DEFINITION_RE.finditer(text)
            if found.group("name").lower() in known]
    if {row["page"] for row in rows} != set(DEFINITIONS) or len({row["key"] for row in rows}) != len(rows):
        raise ValueError(f"{DEFINITIONS} define {[row['definition'] for row in rows]}, not attributes of both named "
                         f"as a key, each once")
    return rows


def values(page: str) -> dict:
    """How the API reference writes a name qualifier and a subject type."""
    sentences = _sentences(page)
    prefix = _one(PREFIX_RE, sentences, "which prefix a subject type is written without", API_PAGE)
    example = _one(PREFIX_EXAMPLE_RE, sentences, "how a format with that prefix is written", API_PAGE)
    if example.group("format") != f"{prefix.group('prefix')}:{example.group('type')}":
        raise ValueError(f"{API_PAGE} writes {example.group('format')} as {example.group('type')}, which is not what "
                         f"follows {prefix.group('prefix')}")
    qualifier = _one(QUALIFIER_RE, _paragraphs(page), "how a name qualifier is calculated", API_PAGE)
    return {"subjectType": {"prefix": prefix.group("prefix"), "sentences": [prefix.group(0), example.group(0)]},
            "nameQualifier": qualifier.group(0)}


def build(keys_page: str, assertions_page: str, api_page: str, *definitions: str) -> dict:
    listed = keys(keys_page)
    known = {row["key"].lower(): row["key"] for row in listed if row["attribute"]}
    return {
        "_source": {
            "pages": [f"{KEYS_PAGE}#condition-keys-saml", ASSERTIONS_PAGE, API_PAGE, *DEFINITIONS],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The IAM User Guide's condition keys of a SAML role's trust policy and those a session keeps, its "
                    "tables of the attributes they are read from, how the AWS STS API reference writes a name "
                    "qualifier and a subject type, and the object identifiers the RFCs define attributes of those "
                    "names with, copied as they stand.",
        },
        "keys": listed,
        "session": session(keys_page, {row["key"] for row in listed}),
        "attributes": attributes(assertions_page, known),
        "identifiers": identifiers(definitions, known),
        "values": values(api_page),
    }


def fetch_url(url: str) -> str:
    return http_fetch.get(url, headers={"User-Agent": "floci-tools"}, timeout=60).decode("utf-8")


def fetch_all(fetch=fetch_url) -> tuple[str, ...]:
    """The IAM User Guide's pages on condition keys and on configuring assertions, the operation's API page, and the
    RFCs defining attributes."""
    return tuple(map(fetch, (KEYS_PAGE, ASSERTIONS_PAGE, API_PAGE, *DEFINITIONS)))


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    built = build(*pages)
    return any(vendored.get(key) != built[key] for key in built if key != "_source")


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the pages")
    args = parser.parse_args(argv)
    try:
        pages = fetch_all(fetch)
    except OSError as e:
        print(f"error: could not read the pages ({e})", file=sys.stderr)
        return 2
    if args.verify:
        vendored = json.loads(OUTPUT.read_text(encoding="utf-8"))
        if stale(vendored, *pages):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what its pages do: run "
                  f"tools/aws/fetch_sts_saml_claim_keys.py and then make iam-authorized-actions-sync", file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches its pages")
        return 0
    built = build(*pages)
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['keys'])} key(s), "
          f"{len(built['attributes']['rows'])} attribute(s))")
    return 0


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
