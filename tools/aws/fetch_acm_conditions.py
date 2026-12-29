#!/usr/bin/env python3
"""Vendor what AWS says the AWS Certificate Manager condition keys no request member is named as hold into
tools/aws/sources/acm-condition-keys.json, a source of the request condition keys table.

AWS's Service Reference lists the keys on actions, and does not say what any holds. The Service Authorization
Reference's rows and the ACM user guide's page on the keys do:

    acm:ValidationMethod                 Filters access by validationMethod in the request. Default 'EMAIL' if no key
                                         is present in the request
    acm:CertificateTransparencyLogging   Filters access by certificateTransparencyLogging option in the request.
                                         Default 'ENABLED' if no key is present in the request
    acm:DomainNames                      Filters access by domainNames in the request. This key can be used to restrict
                                         which domains can be in certificate requests
    acm:CertificateAuthority             Filters access by certificateAuthority in the request. ...
    acm:CertificateKeyPairOrigin         Filters access by certificateKeyPairOrigin in the request. ...

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_awscertificatemanager.html
    https://docs.aws.amazon.com/acm/latest/userguide/acm-conditions.html

`READINGS` gives, for each of those keys, the reading of its row (fetch_elasticache_conditions.py's `READINGS` says how
one is written), with the sentences of the guide and of botocore that name the member:

- `acm:DomainNames` is the `DomainName` and each of the `SubjectAlternativeNames` of a RequestCertificate, and nothing
  on ExportCertificate and RevokeCertificate, whose requests name no domain: the guide gives the key for RequestCertificate
  alone, and no page says that it holds the names of the stored certificate there.
- `acm:ValidationMethod` is RequestCertificate's own `ValidationMethod`, not the one of its `Options`, which botocore
  gives to UpdateCertificateOptions' request, whose key it is.
- `acm:CertificateKeyPairOrigin` is `AWS_MANAGED` on a RequestCertificate (`values`), and what the certificate has on
  the other operations listing it that botocore has (`recorded`): the member of its name in DescribeCertificate's
  answer.

`acm:Export` and `acm:KeyAlgorithm` are named as their members, and the `acm:Member...` keys as the target of an
operation on another account's certificate, which none of these pages gives a member of (`OTHERS`).

A page saying any of it in other words, a key the reference defines that is given here nowhere, or a member botocore
does not have, fails the run. Nothing in the output is written by hand; regen_request_condition_keys.py reads it.

Run from anywhere in the repo:
    python3 tools/aws/fetch_acm_conditions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_acm_conditions.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from collections.abc import Callable, Mapping
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from pathlib import Path

from fetch_eks_conditions import fetch_url, key_rows
from fetch_elasticache_conditions import listed, readings_of, said
from regen_partitions import resolve_botocore_data
from regen_query_services import latest_model_dir, load_model

KEYS_PAGE = "https://docs.aws.amazon.com/service-authorization/latest/reference/list_awscertificatemanager.html"
REFERENCE = "https://servicereference.us-east-1.amazonaws.com/v1/acm/acm.json"
GUIDE_PAGE = "https://docs.aws.amazon.com/acm/latest/userguide/acm-conditions.html"
PAGES = (KEYS_PAGE, REFERENCE, GUIDE_PAGE)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/acm-condition-keys.json"

KEY_RE = re.compile(r"^acm:\S+$")
REQUEST, UPDATE, DESCRIBE = "RequestCertificate", "UpdateCertificateOptions", "DescribeCertificate"
# The keys that need no reading here: those a member is named as, and those of an operation on a member account.
OTHERS = {"acm:Export", "acm:KeyAlgorithm", "acm:MemberAccountId", "acm:MemberRegion", "acm:MemberResourceArn"}
READINGS: dict[str, dict] = {
    "acm:CertificateAuthority": {
        "row": "Filters access by certificateAuthority in the request. Can be used to restrict which Certificate "
               "Authorites certificates can be issued from",
        "members": ["CertificateAuthorityArn"],
        "sentences": [(GUIDE_PAGE, "Filter requests based on certificate authorities in the ACM request"),
                      ((REQUEST, "CertificateAuthorityArn"),
                       "The Amazon Resource Name (ARN) of the private certificate authority (CA) that will be used to "
                       "issue the certificate.")]},
    "acm:CertificateKeyPairOrigin": {
        "row": "Filters access by certificateKeyPairOrigin in the request. Can be used to restrict which certificate "
               "provisioning paths are permitted",
        "values": {REQUEST: "AWS_MANAGED"},
        "recorded": {"type": "certificate", "answer": DESCRIBE, "path": "Certificate.CertificateKeyPairOrigin"},
        "sentences": [(GUIDE_PAGE, "Filter requests based on the certificate's key pair origin. For "
                                   "RequestCertificate , the value is always AWS_MANAGED ."),
                      (GUIDE_PAGE, "For AddTagsToCertificate and RevokeCertificate , the value is read from the "
                                   "existing certificate.")]},
    "acm:CertificateTransparencyLogging": {
        "row": "Filters access by certificateTransparencyLogging option in the request. Default 'ENABLED' if no key is "
               "present in the request",
        "members": ["Options.CertificateTransparencyLoggingPreference"], "default": "ENABLED"},
    "acm:DomainNames": {
        "row": "Filters access by domainNames in the request. This key can be used to restrict which domains can be in "
               "certificate requests",
        "members": ["DomainName", "SubjectAlternativeNames"], "operations": [REQUEST],
        "sentences": [(GUIDE_PAGE, "Filter based on domain names in the ACM request"),
                      ((REQUEST, "SubjectAlternativeNames"),
                       "Additional FQDNs to be included in the Subject Alternative Name extension of the ACM "
                       "certificate.")]},
    "acm:ValidationMethod": {
        "row": "Filters access by validationMethod in the request. Default 'EMAIL' if no key is present in the request",
        "requests": {REQUEST: {"paths": ["ValidationMethod"]}, UPDATE: {"paths": ["Options.ValidationMethod"]}},
        "default": "EMAIL"},
}


def answered(model: Mapping, recorded: Mapping) -> str:
    """The member of the answer of the operation `recorded` names that its path leads to, by its name; refused where
    botocore's answer has no such text."""
    shape = model["shapes"][model["operations"][recorded["answer"]]["output"]["shape"]]
    for step in recorded["path"].split("."):
        member = shape.get("members", {}).get(step)
        if member is None:
            raise ValueError(f"botocore's {recorded['answer']} answers no {recorded['path']}")
        shape = model["shapes"][member["shape"]]
    if shape.get("type") != "string":
        raise ValueError(f"botocore's {recorded['answer']} answers {recorded['path']} as a {shape.get('type')}")
    return recorded["path"].rpartition(".")[2]


def build(pages: Mapping[str, str], model: Mapping, readings: Mapping[str, dict] | None = None) -> dict:
    readings = READINGS if readings is None else readings
    described = dict(key_rows(pages[KEYS_PAGE], KEY_RE, KEYS_PAGE))
    reference = json.loads(pages[REFERENCE])
    defined = {entry["Name"] for entry in reference["ConditionKeys"] if KEY_RE.match(entry["Name"])}
    if defined != set(readings) | OTHERS:
        raise ValueError(f"the Service Reference defines {sorted(defined - set(readings) - OTHERS) or 'no key'} "
                         f"without a reading, and not {sorted((set(readings) | OTHERS) - defined) or 'any other'}")
    keys: list[dict] = []
    for key, reading in sorted(readings.items()):
        if described.get(key) != reading["row"]:
            raise ValueError(f"{KEYS_PAGE} says {key} \"{described.get(key)}\", not \"{reading['row']}\"")
        entry: dict = {"key": key}
        if "recorded" in reading:
            recorded, on = reading["recorded"], listed(key, reference)
            others = [operation for operation in on if operation not in reading["values"]
                      and operation in model["operations"]]
            if not set(reading["values"]) <= set(on) or not others:
                raise ValueError(f"the Service Reference lists {key} on {on}, not on {sorted(reading['values'])} and "
                                 f"other operations")
            entry |= {"operationValues": reading["values"],
                      "recorded": {"type": recorded["type"], "member": answered(model, recorded),
                                   "operations": others}}
        else:
            entry["request"] = readings_of(key, reading, reference, model)
            if "default" in reading:
                entry["default"] = reading["default"]
        entry["row"] = reading["row"]
        if "sentences" in reading:
            entry["sentences"] = [said(sentence, pages, model) for sentence in reading["sentences"]]
        keys.append(entry)
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each ACM key no request member is named as, with its row: the request members giving it on each "
                    "operation (`request`), and the value without them (`default`); or its value on the operations "
                    "that always have it (`operationValues`) and the member of the stored certificate holding it on "
                    "the others (`recorded`); and what else says so (`sentences`).",
        },
        "keys": keys,
    }


def acm_model() -> dict:
    data, _ = resolve_botocore_data(None)
    return load_model(latest_model_dir(data, "acm"))


def fetch_all(fetch: Callable[[str], str] = fetch_url) -> tuple[str, ...]:
    """The pages in the order of `PAGES`, as `stale` takes them after the vendored file."""
    with ThreadPoolExecutor(max_workers=len(PAGES)) as pool:
        return tuple(pool.map(fetch, PAGES))


def stale(vendored: Mapping, *pages: str) -> bool:
    """Whether the pages and botocore now give something other than the vendored file, its date aside: what the
    `--verify` of the generator reading it asks."""
    built = build(dict(zip(PAGES, pages, strict=True)), acm_model())
    return any(vendored.get(key) != value for key, value in built.items() if key != "_source")


def main(argv: list[str] | None = None, fetch: Callable[[str], str] = fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the pages")
    args = parser.parse_args(argv)
    try:
        pages = fetch_all(fetch)
    except OSError as e:
        print(f"error: could not read AWS's Certificate Manager pages ({e})", file=sys.stderr)
        return 2
    if args.verify:
        if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), *pages):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what AWS's Certificate Manager pages do: run "
                  f"tools/aws/fetch_acm_conditions.py and then make request-condition-keys-sync", file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches AWS's Certificate Manager pages")
        return 0
    built = build(dict(zip(PAGES, pages, strict=True)), acm_model())
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['keys'])} entries)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
