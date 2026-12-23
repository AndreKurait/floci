#!/usr/bin/env python3
"""Vendor what AWS says an Amazon MWAA environment encrypted with a customer managed key needs of AWS KMS into
tools/aws/sources/mwaa-kms-permissions.json, a source of the IAM tables.

The Service Reference lists CreateEnvironment's dependent actions as `iam:PassRole` and `airflow:TagResource`, and
botocore's model says nothing of AWS KMS. Three public pages do:

- the user guide's "Accessing an Amazon MWAA environment" page gives, for each policy of an administrator who creates
  and manages environments "using a customer managed key for encryption at-rest", the one statement on the key, the
  actions it allows and the sentence "To use a customer managed key, the IAM principal must have permission to access
  AWS KMS resources using the key stored in your account." The page does not say which operation needs which action;
- the user guide's "Using Grants for Encryption" page gives the grants "Amazon MWAA attaches ... to your
  customer-managed KMS key" when "you create an Amazon MWAA environment and specify a customer-managed KMS key": how
  many, and for each the principal it is for and its operations;
- the API reference's CreateEnvironment page gives the request member naming the key.

Each sentence is copied as it stands, with the actions, principals and operations it names. A page that no longer says
it in these words fails rather than dropping a check, and nothing in the output is written by hand: the generator
(`regen_iam_authorized_actions.mwaa_forwarded`) reads it against the Service Reference and botocore.

Run from anywhere in the repo:
    python3 tools/aws/fetch_mwaa_kms_permissions.py           # rewrite the vendored file
    python3 tools/aws/fetch_mwaa_kms_permissions.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import html
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_secretsmanager_required_permissions import fetch_url

ACCESS = "https://docs.aws.amazon.com/mwaa/latest/userguide/access-policies.html"
GRANTS = "https://docs.aws.amazon.com/mwaa/latest/userguide/custom-keys-certs.html"
API = "https://docs.aws.amazon.com/mwaa/latest/API/API_CreateEnvironment.html"
SOURCES = (ACCESS, GRANTS, API)
REPO_ROOT = Path(__file__).resolve().parents[2]
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
OUTPUT = REPO_ROOT / "tools/aws/sources/mwaa-kms-permissions.json"
FIELDS = ("callers", "grants", "keyMember")

# The paragraph before an administrator policy's statement on the customer managed key.
CALLER_RE = re.compile(r"^Use the following policy if you want to create, and manage, your Amazon MWAA environments "
                       r"using a customer managed key for encryption at-rest\. To use a customer managed key, the IAM "
                       r"principal must have permission to access AWS KMS resources using the key stored in your "
                       r"account\.$")
# The heading of a policy's section, naming the policy.
POLICY_RE = re.compile(r":\s*(?P<policy>AmazonMWAA[A-Za-z]+)$")
# The resource of a statement on an AWS KMS resource: the type of resource it names.
KMS_RESOURCE_RE = re.compile(r"^arn:[\w-]+:kms:[\w*-]*:[\w*-]*:(?P<type>[a-z]+)/\S+$")
ACTION_RE = re.compile(r"kms:[A-Z][A-Za-z]+\*?")
# How many grants Amazon MWAA attaches, when, and for whom.
COUNT_RE = re.compile(r"^Amazon MWAA uses and attaches (?P<count>[a-z]+) grant policies to your customer-managed KMS "
                      r"key\.$")
ATTACH_RE = re.compile(r"^When you create an Amazon MWAA environment and specify a customer-managed KMS key, Amazon MWAA "
                       r"attaches the grant policies to your customer-managed KMS key\.$")
ALLOW_RE = re.compile(r"^These policies allow Amazon MWAA in airflow\.(?P<region>[a-z0-9-]+)\.amazonaws\.com to use your "
                      r"customer-managed KMS key to encrypt resources on your behalf that are owned by Amazon MWAA\.$")
NUMBERS = {"one": 1, "two": 2, "three": 3, "four": 4, "five": 5, "six": 6, "seven": 7, "eight": 8}
GRANT_ID_RE = re.compile(r"^custom-keys-certs-grant-policies-(?P<number>\d+)$")
GRANT_MEMBERS = {"Name", "GranteePrincipal", "RetiringPrincipal", "Operations"}
GRANT_NAME_RE = re.compile(r"^(?P<prefix>[a-z]+(?:-[a-z]+)*-)environment name$")
PRINCIPAL_RE = re.compile(r"^airflow\.(?P<region>[a-z0-9-]+)\.amazonaws\.com$")
# The API reference's description of the member naming the key, and the request it is a member of.
KEY_MEMBER_RE = re.compile(r"^The AWS Key Management Service \(KMS\) key to encrypt the data in your environment\.")
MEMBER_RE = re.compile(r'<dt id="mwaa-(?P<operation>[A-Za-z]+)-request-(?P<member>[A-Za-z]+)"[^>]*>.*?</dt>\s*'
                       r"<dd>(?P<description>.*?)</dd>", re.S)
HEADING_RE = re.compile(r'<h(?P<level>[1-6])\b[^>]*\bid="(?P<id>[^"]+)"[^>]*>(?P<text>.*?)</h(?P=level)>', re.S)
SENTENCE_RE = re.compile(r"(?<=\.)\s+(?=[A-Z])")


def text(fragment: str) -> str:
    """A fragment of the page as text, its tags dropped and its spaces, non-breaking ones too, collapsed."""
    return re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", "", fragment))).strip()


def code(fragment: str) -> str:
    """A code block of the page as it reads, its tags dropped and its lines kept."""
    return html.unescape(re.sub(r"<[^>]+>", "", fragment))


def body(page: str) -> str:
    """The page's own content, its navigation and scripts left out."""
    match = re.search(r'<div id="main-col-body">(?P<body>.*?)(?:<div class="prev-next"|$)', page, re.S)
    return re.sub(r"<(script|style)\b.*?</\1>", "", match.group("body") if match else page, flags=re.S)


def sections(page: str) -> list[tuple[str, str, str]]:
    """Each section of the page that has a heading with an id: the id, the heading's text and what follows it, up to the
    next such heading."""
    content = body(page)
    headings = list(HEADING_RE.finditer(content))
    return [(heading.group("id"), text(heading.group("text")),
             content[heading.end():headings[index + 1].start() if index + 1 < len(headings) else len(content)])
            for index, heading in enumerate(headings)]


def paragraphs(fragment: str) -> list[re.Match]:
    """Each paragraph of a fragment."""
    return list(re.finditer(r"<p\b[^>]*>(?P<paragraph>.*?)</p>", fragment, re.S))


def sentences(fragment: str) -> list[str]:
    """Each sentence of a fragment's paragraphs."""
    return [sentence for paragraph in paragraphs(fragment) for sentence in SENTENCE_RE.split(text(paragraph.group(1)))]


def blocks(fragment: str) -> list[str]:
    """Each code block of a fragment, as it reads."""
    return [code(block) for block in re.findall(r"<pre\b[^>]*>(.*?)</pre>", fragment, re.S)]


def one(page: str, pattern: re.Pattern, what: str, url: str) -> tuple[re.Match, str]:
    """The one sentence of the page saying `what`, with what it names."""
    found = [(match, sentence) for sentence in sentences(body(page)) for match in [pattern.search(sentence)] if match]
    if len(found) != 1:
        raise ValueError(f"{url} gives {len(found)} sentences on {what}, not one: its wording changed")
    return found[0]


def unique(values, what: str, pattern: re.Pattern, url: str) -> list[str]:
    """`values`, a list of strings each matching `pattern` once."""
    if not isinstance(values, list) or not values or not all(isinstance(each, str) and pattern.fullmatch(each)
                                                              for each in values) or len(set(values)) != len(values):
        raise ValueError(f"{url} gives {what} {values}, not AWS KMS actions each once: its wording changed")
    return values


def statement(block: str, url: str) -> dict:
    """The one statement of the policy in `block` on an AWS KMS key: an Allow without a condition, whose actions are
    AWS KMS's and whose resource is a key. A statement on another AWS KMS resource, or no or several on a key, is
    refused."""
    try:
        policy = json.loads(block)
    except ValueError as e:
        raise ValueError(f"{url} gives a policy that is no JSON ({e}): its layout changed") from e
    statements = policy.get("Statement") if isinstance(policy, dict) else None
    if isinstance(statements, dict):
        statements = [statements]
    if not isinstance(statements, list):
        raise ValueError(f"{url} gives a policy without statements: its layout changed")
    found = []
    for each in statements:
        resource = each.get("Resource") if isinstance(each, dict) else None
        match = KMS_RESOURCE_RE.match(resource) if isinstance(resource, str) else None
        if match is None:
            continue
        if match.group("type") != "key":
            raise ValueError(f"{url} gives a statement on {resource}, an AWS KMS resource that is no key: its layout "
                             f"changed")
        found.append(each)
    if len(found) != 1:
        raise ValueError(f"{url} gives {len(found)} statements on a customer managed key, not one: its layout changed")
    only = found[0]
    if only.get("Effect") != "Allow" or set(only) != {"Effect", "Action", "Resource"}:
        raise ValueError(f"{url} gives its statement on the key an Effect, Action and Resource other than an Allow "
                         f"of actions on the key: its layout changed")
    return only


def callers(page: str) -> dict:
    """What the page says an administrator creating and managing environments with a customer managed key needs of the
    key: the sentence saying so, the policies giving it and the actions each one's statement on the key allows, which
    must agree, and the resource type of the key. A policy section's paragraph is the one `CALLER_RE` matches, and its
    statement is the first block after it."""
    found = []
    for _, heading, content in sections(page):
        for paragraph in paragraphs(content):
            said = text(paragraph.group(1))
            if not CALLER_RE.match(said):
                continue
            following = blocks(content[paragraph.end():])
            policy = POLICY_RE.search(heading)
            if not following or policy is None:
                raise ValueError(f"{ACCESS} gives {heading} no policy after the sentence on a customer managed key: "
                                 f"its layout changed")
            allowed = statement(following[0], ACCESS)
            actions = allowed["Action"] if isinstance(allowed["Action"], list) else [allowed["Action"]]
            found.append({"policy": policy.group("policy"), "sentence": said,
                          "actions": unique(actions, "its statement on the key the actions", ACTION_RE, ACCESS),
                          "resourceType": KMS_RESOURCE_RE.match(allowed["Resource"]).group("type")})
    if not found:
        raise ValueError(f"{ACCESS} gives no policy for creating and managing environments with a customer managed "
                         f"key: its wording changed")
    if any(each["sentence"] != found[0]["sentence"] or each["actions"] != found[0]["actions"]
           or each["resourceType"] != found[0]["resourceType"] for each in found):
        raise ValueError(f"{ACCESS} gives {[each['policy'] for each in found]} different statements on the key")
    return {"sentence": found[0]["sentence"], "policies": [each["policy"] for each in found],
            "actions": found[0]["actions"], "resourceType": found[0]["resourceType"]}


def principal(value, region: str, member: str) -> str:
    """A grant's principal, which must be Amazon MWAA's in the Region the page's prose names."""
    match = PRINCIPAL_RE.match(value) if isinstance(value, str) else None
    if match is None or match.group("region") != region:
        raise ValueError(f"{GRANTS} gives a grant the {member} {value}, not Amazon MWAA's endpoint in {region}: its "
                         f"wording changed")
    return value


def grants(page: str) -> dict:
    """How many grants Amazon MWAA attaches to a customer managed key, when and for whom, with the sentences saying so,
    and each grant: its name's prefix, its grantee and retiring principal, which must be Amazon MWAA's in the Region
    the prose names, and its operations. A grant with another member, or a page giving other grants than it says, is
    refused."""
    count, counted = one(page, COUNT_RE, "how many grants Amazon MWAA attaches", GRANTS)
    _, attached = one(page, ATTACH_RE, "when Amazon MWAA attaches the grants", GRANTS)
    allowed, allows = one(page, ALLOW_RE, "whom the grants are for", GRANTS)
    wanted = NUMBERS.get(count.group("count"))
    if wanted is None:
        raise ValueError(f"{GRANTS} says Amazon MWAA attaches {count.group('count')} grants, a number this does not "
                         f"read: its wording changed")
    region = allowed.group("region")
    found = []
    for anchor, _, content in sections(page):
        heading = GRANT_ID_RE.match(anchor)
        if heading is None:
            continue
        given = blocks(content)
        try:
            grant = json.loads(given[0]) if len(given) == 1 else None
        except ValueError as e:
            raise ValueError(f"{GRANTS} gives {anchor} a grant that is no JSON ({e}): its layout changed") from e
        if not isinstance(grant, dict) or set(grant) != GRANT_MEMBERS:
            raise ValueError(f"{GRANTS} gives {anchor} no grant of {sorted(GRANT_MEMBERS)}: its layout changed")
        name = GRANT_NAME_RE.match(grant["Name"].strip()) if isinstance(grant["Name"], str) else None
        if name is None:
            raise ValueError(f"{GRANTS} gives {anchor} the grant name {grant['Name']}, not a prefix and the "
                             f"environment's name: its wording changed")
        found.append({"number": int(heading.group("number")), "name": name.group("prefix"),
                      "granteePrincipal": principal(grant["GranteePrincipal"], region, "GranteePrincipal"),
                      "retiringPrincipal": principal(grant["RetiringPrincipal"], region, "RetiringPrincipal"),
                      "operations": unique(grant["Operations"], f"{anchor}'s operations", ACTION_RE, GRANTS)})
    if [each["number"] for each in found] != list(range(1, wanted + 1)):
        raise ValueError(f"{GRANTS} gives the grants {[each['number'] for each in found]}, not the {wanted} it says: "
                         f"its layout changed")
    return {"sentences": [counted, attached, allows], "region": region, "grants": found}


def key_member(page: str) -> dict:
    """The member of CreateEnvironment's request naming the key, in the page's words, and the operation it is a member
    of. Another member described so, or the page's operation not the one its address names, is refused."""
    found = []
    for member in MEMBER_RE.finditer(body(page)):
        said = sentences(member.group("description"))
        if said and KEY_MEMBER_RE.match(said[0]):
            found.append({"operation": member.group("operation"), "member": member.group("member"),
                          "sentence": said[0]})
    if len(found) != 1 or not API.endswith(f"API_{found[0]['operation']}.html"):
        raise ValueError(f"{API} gives {len(found)} request members naming the key of an environment, not one of its "
                         f"own operation: its wording changed")
    return found[0]


def build(fetch) -> dict:
    """The vendored file from each of `SOURCES`."""
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "What the Amazon MWAA user guide says an administrator creating and managing environments with a "
                    "customer managed key needs of the key, the grants Amazon MWAA attaches to it, and the API "
                    "reference's member naming it, each sentence, action, principal and operation as they stand.",
        },
        "callers": callers(fetch(ACCESS)),
        "grants": grants(fetch(GRANTS)),
        "keyMember": key_member(fetch(API)),
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """Each page, by URL."""
    return {url: fetch(url) for url in SOURCES}


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the pages now say something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the Amazon MWAA guides", "iam-authorized-actions-sync",
                                lambda built: f"{len(built['grants']['grants'])} grants")


if __name__ == "__main__":
    sys.exit(main())
