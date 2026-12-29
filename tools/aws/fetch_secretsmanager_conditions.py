#!/usr/bin/env python3
"""Vendor what each AWS Secrets Manager condition key no one request member is named as holds, of a request or of the
secret it names, into tools/aws/sources/secretsmanager-condition-keys.json, a source of the request condition key table
and of the request resource table.

AWS's Service Reference gives CreateSecret and UpdateSecret the keys `secretsmanager:KmsKeyId` and
`secretsmanager:KmsKeyArn`, CreateSecret and ReplicateSecretToRegions `secretsmanager:AddReplicaRegions`, and
RotateSecret `secretsmanager:ModifyRotationRules`, without saying where a request carries them. CreateSecret's request
has two members named `KmsKeyId`, its own and each replica Region's, no member is named `KmsKeyArn` or
`ModifyRotationRules`, and `AddReplicaRegions` is a list of structures. The Service Authorization Reference's table of
the keys Secrets Manager defines says what each holds:

    secretsmanager:KmsKeyArn            Filters access by the key ARN of the KMS key in the request
    secretsmanager:KmsKeyId             Filters access by the key identifier of the KMS key in the request.
                                        Deprecated: Use secretsmanager:KmsKeyArn
    secretsmanager:AddReplicaRegions    Filters access by the list of Regions in which to replicate the secret
    secretsmanager:ModifyRotationRules  Filters access by whether the rotation rules of the secret are to be modified

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_secretsmanager.html

and the API reference's page on each operation gives the member of its request holding it:

    KmsKeyId           The ARN, key ID, or alias of the AWS KMS key that Secrets Manager uses to encrypt the secret
                       value in the secret.
    AddReplicaRegions  A list of Regions and AWS KMS keys to replicate secrets.
                       Type: Array of ReplicaRegionType objects
    Region             A Region code.
    RotationRules      A structure that defines the rotation configuration for this secret.

    https://docs.aws.amazon.com/secretsmanager/latest/apireference/API_CreateSecret.html
    https://docs.aws.amazon.com/secretsmanager/latest/apireference/API_ReplicaRegionType.html
    https://docs.aws.amazon.com/secretsmanager/latest/apireference/API_RotateSecret.html

`KmsKeyId` gives the key by its ID, an alias or an ARN, so the key holding its ARN is the ARN of a resource of another
service, one the reference lists by its prefix, whose page gives the resource type and its ARN:

    AWS Key Management Service (kms)

    https://docs.aws.amazon.com/service-authorization/latest/reference/reference_policies_actions-resources-contextkeys.html

    key  arn:${Partition}:kms:${Region}:${Account}:key/${KeyId}

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_kms.html

This script copies, for each of those keys, its row, the operations whose page gives such a member, the member's path
from the request's top level and what each page says of it; for the key ARN, the service and resource type its row
names, with that type's ARN; and for whether the rotation rules are modified, the member whose presence says so
(`present`).

The reference lists three keys on the secret itself, whose rows say what of the secret each holds:

    secretsmanager:resource/AllowRotationLambdaArn  Filters access by the ARN of the rotation Lambda function
                                                    associated with the secret
    secretsmanager:resource/Type                    Filters access by the managed external secret type associated with
                                                    the secret
    secretsmanager:SecretPrimaryRegion              Filters access by primary region in which the secret is created if
                                                    the secret is a multi-Region secret

and DescribeSecret's page the member of its answer holding it:

    RotationLambdaARN  The ARN of the Lambda function that Secrets Manager invokes to rotate the secret.
    Type               The exact string that identifies the partner that holds the external secret.
    PrimaryRegion      The Region the secret is in. If a secret is replicated to other Regions, the replicas are listed
                       in ReplicationStatus.

    https://docs.aws.amazon.com/secretsmanager/latest/apireference/API_DescribeSecret.html

Each is copied with its row, that member and what the page says of it (`storedKeys`).

A page saying any of it in other words, or giving no member, or several, fails the run. Nothing in the output is
written by hand; regen_request_condition_keys.py reads what a request gives, regen_iam_request_resources.py what the
secret holds.

Run from anywhere in the repo:
    python3 tools/aws/fetch_secretsmanager_conditions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_secretsmanager_conditions.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import http_fetch
import vendored_sources
from fetch_bedrock_guardrail_conditions import first_sentence, inline
from fetch_eks_conditions import fetch_url, key_rows
from fetch_s3_conditions import INDEX, PREFIX_RE, REFERENCE, SERVICE_RE, TYPE_RE

PAGE = REFERENCE + "list_secretsmanager.html"
KMS_PAGE = REFERENCE + "list_kms.html"
API = "https://docs.aws.amazon.com/secretsmanager/latest/apireference/"
# The pages of the operations the reference lists the keys on, and of the structure a replica Region is given in.
OPERATIONS = ("CreateSecret", "UpdateSecret", "ReplicateSecretToRegions", "RotateSecret")
REPLICA = "ReplicaRegionType"
# The operation whose answer is what Secrets Manager holds of a secret.
DESCRIBE = "DescribeSecret"
PAGES = (PAGE, INDEX, KMS_PAGE, *(f"{API}API_{name}.html" for name in (*OPERATIONS, REPLICA, DESCRIBE)))
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/secretsmanager-condition-keys.json"
# What --verify compares, the file's date aside.
FIELDS = ("keys", "storedKeys")

KEY_RE = re.compile(r"^secretsmanager:[A-Za-z]+$")
# What a row says the key holds: the ARN or the identifier of a key of another service, by the service's and the
# resource type's words; the Regions a secret is replicated to; and whether a request modifies the rotation rules.
NAMED_KEY_RE = re.compile(r"^Filters access by the key (?P<holds>ARN|identifier) of the (?P<service>[A-Z]+) "
                          r"(?P<type>[a-z]+) in the request(?:\. Deprecated: Use secretsmanager:[A-Za-z]+)?$")
REGIONS_RE = re.compile(r"^Filters access by the list of Regions in which to replicate the secret$")
MODIFIED_RE = re.compile(r"^Filters access by whether the rotation rules of the secret are to be modified$")
# What a page says of the member holding each.
KEY_MEMBER_RE = re.compile(r"^The ARN, key ID, or alias of the (?:AWS )?KMS key that Secrets Manager uses to encrypt ")
REGIONS_MEMBER_RE = re.compile(r"^A list of Regions (?:and AWS KMS keys to replicate secrets"
                               r"|in which to replicate the secret)\.$")
REGION_MEMBER_RE = re.compile(r"^A Region code\. ")
RULES_MEMBER_RE = re.compile(r"^A structure that defines the rotation configuration for this secret\.$")
# Each member of a page: a request's, of the operation it names, or a structure's.
MEMBER_RE = re.compile(r'<dt id="SecretsManager-(?P<of>(?P<operation>[A-Za-z]+)-request|Type-(?P<type>[A-Za-z]+))-'
                       r'(?P<name>[A-Za-z]+)">.*?</dt>\s*<dd>(?P<said>.*?)</dd>', re.S)
ELEMENT_RE = re.compile(r"Type: Array of (?P<type>[A-Za-z]+) objects")
STORED_KEY_RE = re.compile(r"^secretsmanager:(?:resource/)?[A-Za-z]+$")
# What the row of each key of the secret itself says it holds, with what DescribeSecret's page says of the member of its
# answer holding that.
STORED = (
    (re.compile(r"^Filters access by the ARN of the rotation Lambda function associated with the secret$"),
     re.compile(r"^The ARN of the Lambda function that Secrets Manager invokes to rotate the secret\.")),
    (re.compile(r"^Filters access by the managed external secret type associated with the secret$"),
     re.compile(r"^The exact string that identifies the partner that holds the external secret\.")),
    (re.compile(r"^Filters access by primary region in which the secret is created if the secret is a multi-Region "
                r"secret$"),
     re.compile(r"^The Region the secret is in\. If a secret is replicated to other Regions, ")))
# Each member of DescribeSecret's answer.
ANSWER_RE = re.compile(rf'<dt id="SecretsManager-{DESCRIBE}-response-(?P<name>[A-Za-z]+)">.*?</dt>\s*'
                       r'<dd>(?P<said>.*?)</dd>', re.S)


def members(page: str, named: str, saying: re.Pattern) -> list[tuple[str, str, str]]:
    """Each member of `named`, a page's operation or structure, whose first paragraph matches `saying`: its name, that
    paragraph and all the page says of it."""
    return [(found.group("name"), first_sentence(found.group("said")), inline(found.group("said")))
            for found in MEMBER_RE.finditer(page) if named in (found.group("operation"), found.group("type"))
            and saying.match(first_sentence(found.group("said")))]


def given(fetch, saying: re.Pattern) -> dict[str, tuple[str, str, str]]:
    """The one member whose first paragraph matches `saying` of each operation whose request has one."""
    found = {}
    for operation in OPERATIONS:
        url = f"{API}API_{operation}.html"
        page = fetch(url)
        if not any(each.group("operation") == operation for each in MEMBER_RE.finditer(page)):
            raise ValueError(f"{url} gives no member of {operation}'s request: its layout changed")
        named = members(page, operation, saying)
        if len(named) > 1:
            raise ValueError(f"{url} gives {len(named)} members of {operation}'s request matching "
                             f"'{saying.pattern}', not one: its layout changed")
        if named:
            found[operation] = named[0]
    if len({member for member, _, _ in found.values()}) != 1:
        raise ValueError(f"{API} gives {len(found)} operations a member matching '{saying.pattern}', named "
                         f"{sorted(member for member, _, _ in found.values())}, not one name: its layout changed")
    return found


def resource(fetch, service: str, kind: str) -> dict:
    """The resource type `kind` of the service whose prefix `service` is, a row's words for them, with its ARN."""
    services = {found.group("prefix"): (found.group("name"), REFERENCE + found.group("page"))
                for found in SERVICE_RE.finditer(fetch(INDEX))}
    name, url = services.get(service.lower(), (None, None))
    if url != KMS_PAGE:
        raise ValueError(f"{PAGE} names a {service} {kind}, whose page {INDEX} gives as {url}, not {KMS_PAGE}: their "
                         f"layout changed")
    page = fetch(KMS_PAGE)
    prefix = PREFIX_RE.search(page)
    arn = dict(key_rows(page, TYPE_RE, KMS_PAGE)).get(kind, "")
    if prefix is None or prefix.group("prefix") != service.lower() or not arn.startswith("arn:"):
        raise ValueError(f"{KMS_PAGE} gives no resource type {kind} of {service} an ARN: its layout changed")
    return {"service": name, "namespace": prefix.group("prefix"), "type": kind, "arn": arn}


def entry(key: str, row: str, found: dict[str, tuple[str, str, str]], read: dict) -> dict:
    return {"key": key, "operations": sorted(found), **read, "row": row,
            "memberSentences": {operation: said for operation, (_, said, _) in sorted(found.items())}}


def stored_keys(fetch) -> list[dict]:
    """Each key whose row says what of the secret itself it holds, with the member of DescribeSecret's answer whose
    page says it holds that."""
    url = f"{API}API_{DESCRIBE}.html"
    answer = [(found.group("name"), first_sentence(found.group("said"))) for found in ANSWER_RE.finditer(fetch(url))]
    rows = key_rows(fetch(PAGE), STORED_KEY_RE, PAGE)
    keys = []
    for row_re, member_re in STORED:
        named = [(key, row) for key, row in rows if row_re.match(row)]
        held = [(member, said) for member, said in answer if member_re.match(said)]
        if len(named) != 1 or len(held) != 1:
            raise ValueError(f"{PAGE} gives {len(named)} keys '{row_re.pattern}', and {url} {len(held)} members "
                             f"'{member_re.pattern}', not one each: their wording changed")
        (key, row), (member, said) = named[0], held[0]
        keys.append({"key": key, "operation": DESCRIBE, "member": member, "row": row, "memberSentence": said})
    return sorted(keys, key=lambda each: each["key"])


def build(fetch) -> dict:
    keys = []
    holds = set()
    for key, row in key_rows(fetch(PAGE), KEY_RE, PAGE):
        named = NAMED_KEY_RE.match(row)
        if named is not None:
            found = given(fetch, KEY_MEMBER_RE)
            read = {"path": next(iter(found.values()))[0]}
            if named.group("holds") == "ARN":
                read |= resource(fetch, named.group("service"), named.group("type"))
            holds.add(named.group("holds"))
        elif REGIONS_RE.match(row):
            found = given(fetch, REGIONS_MEMBER_RE)
            elements = {element.group("type") for _, _, whole in found.values()
                        if (element := ELEMENT_RE.search(whole))}
            url = f"{API}API_{REPLICA}.html"
            codes = members(fetch(url), REPLICA, REGION_MEMBER_RE)
            if elements != {REPLICA} or len(codes) != 1:
                raise ValueError(f"{API} gives the Regions of {key} as arrays of {sorted(elements)}, and {url} "
                                 f"{len(codes)} members as a Region code: their layout changed")
            read = {"path": f"{next(iter(found.values()))[0]}.*.{codes[0][0]}", "elementSentence": codes[0][1]}
            holds.add("Regions")
        elif MODIFIED_RE.match(row):
            found = given(fetch, RULES_MEMBER_RE)
            read = {"present": next(iter(found.values()))[0]}
            holds.add("modified")
        else:
            continue
        keys.append(entry(key, row, found, read))
    if holds != {"ARN", "identifier", "Regions", "modified"} or len(keys) != len(holds):
        raise ValueError(f"{PAGE} gives {len(keys)} keys holding {sorted(holds)} of a request, not one holding the ARN "
                         f"and one the identifier of a KMS key, one the Regions replicated to and one whether the "
                         f"rotation rules are modified: its layout changed")
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each Secrets Manager key whose row of the Service Authorization Reference's table of condition "
                    "keys says it holds what no one request member is named as: the operations whose API reference "
                    "page gives such a member, the member's path from the request's top level, or the member whose "
                    "presence the key says (present), the resource type of the service a key ARN's row names with its "
                    "ARN, the row and each page's sentence, each copied as it stands. storedKeys: each key whose row "
                    "says what of the secret itself it holds, with the member of the operation's answer whose page "
                    "says it holds that.",
        },
        "keys": sorted(keys, key=lambda each: each["key"]),
        "storedKeys": stored_keys(fetch),
    }


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the pages, in PAGES' order, now give something other than the vendored file, its date aside: what
    regen_request_condition_keys.py --verify asks of every condition source."""
    return vendored_sources.stale(vendored, build(dict(zip(PAGES, pages)).__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, PAGES, FIELDS, fetch, build,
                                "the Service Authorization Reference and the Secrets Manager API reference",
                                "request-condition-keys-sync",
                                lambda built: f"{len(built['keys']) + len(built['storedKeys'])} keys")


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
