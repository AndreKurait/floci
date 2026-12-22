#!/usr/bin/env python3
"""Vendor what AWS says a Secrets Manager caller needs of AWS KMS for a secret encrypted with a customer managed key
into tools/aws/sources/secretsmanager-kms-permissions.json, a source of the IAM tables.

The Service Reference lists GetSecretValue as authorized by secretsmanager:GetSecretValue alone, and botocore says
nothing of KMS. AWS's own pages do, in two places, each read for what it says:

- Each operation's API reference page, in its Required permissions paragraph (`REQUIRED`): GetSecretValue's "If the
  secret is encrypted using a customer-managed key instead of the AWS managed key aws/secretsmanager, then you also need
  kms:Decrypt permissions for that key."

      https://docs.aws.amazon.com/secretsmanager/latest/apireference/API_GetSecretValue.html

- The user guide's page on secret encryption and decryption (`ENCRYPTION`): which Secrets Manager operations have
  Secrets Manager call each AWS KMS operation, with the words saying when ("CreateSecret - If the new secret includes a
  secret value, Secrets Manager requests a new data key to encrypt it."); the `kms:ViaService` value naming Secrets
  Manager's endpoint; and the encryption context its GenerateDataKey and Decrypt requests send.

      https://docs.aws.amazon.com/secretsmanager/latest/userguide/security-encryption.html

Each sentence and list item is copied as it stands, with the actions, operations and keys it names. A page that no
longer says it in these words fails rather than dropping a check, and nothing in the output is written by hand: the
generator (`regen_iam_authorized_actions.secretsmanager_forwarded`) reads it against the Service Reference.

Run from anywhere in the repo:
    python3 tools/aws/fetch_secretsmanager_kms_permissions.py           # rewrite the vendored file
    python3 tools/aws/fetch_secretsmanager_kms_permissions.py --verify  # online: the file still says it
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

from fetch_secretsmanager_required_permissions import body, fetch_url, text

API_PAGE = "https://docs.aws.amazon.com/secretsmanager/latest/apireference/API_{operation}.html"
ENCRYPTION = "https://docs.aws.amazon.com/secretsmanager/latest/userguide/security-encryption.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/secretsmanager-kms-permissions.json"

# The operations whose Required permissions paragraph names an AWS KMS action for a customer managed key.
REQUIRED = ("BatchGetSecretValue", "CreateSecret", "GetSecretValue", "ReplicateSecretToRegions", "UpdateSecret")
KMS_ACTION = r"kms:[A-Za-z]+"
CUSTOMER_MANAGED_RE = re.compile(r"\bcustomer[- ]managed keys?\b|\bKMS key other than aws/secretsmanager\b")
SENTENCE_RE = re.compile(r"(?<=\.)\s+(?=[A-Z])")
LEAD_RE = re.compile(r"^Secrets Manager calls the (?:AWS KMS )?(?P<operation>[A-Za-z]+) operation in response to the "
                     r"following Secrets Manager operations\.$")
ITEM_RE = re.compile(r"^(?P<operations>[A-Z][A-Za-z]+(?: and [A-Z][A-Za-z]+)*) – (?P<words>.+)$")
VIA_RE = re.compile(r"To allow the KMS key to be used only for requests that originate in Secrets Manager, in the "
                    r"permissions policy, you can use the kms:ViaService condition key with the "
                    r"(?P<value>secretsmanager\. ?<Region>\.amazonaws\.com) value\.")
CONTEXT_RE = re.compile(r"^In its (?P<operations>[A-Za-z]+(?: and [A-Za-z]+)*) requests to AWS KMS, Secrets Manager "
                        r"uses an encryption context with two name–value pairs")
PAIR_RE = re.compile(r"^(?P<key>[A-Za-z]+) – The (?:first|second) name–value pair identifies the "
                     r"(?P<names>secret|version of the secret)\. The key is (?P=key)")


def required(operation: str, page: str) -> dict:
    """The sentences of the operation's Required permissions paragraph naming an AWS KMS action, with the actions each
    names, the paragraph after it read too where it names one (CreateSecret's "To encrypt the secret with a KMS key
    other than aws/secretsmanager, you need kms:GenerateDataKey and kms:Decrypt permission to the key."): those naming
    one for a customer managed key, a key other than aws/secretsmanager, and those naming one without saying it is
    needed (UpdateSecret's "If you change the KMS key and you don't have kms:Encrypt permission to the new key, Secrets
    Manager does not re-encrypt existing secret versions")."""
    paragraphs = [text(paragraph) for paragraph in re.findall(r"<p>(.*?)</p>", body(page), re.S)]
    for said, after in zip(paragraphs, paragraphs[1:] + [""]):
        if not said.startswith("Required permissions: "):
            continue
        if re.search(KMS_ACTION, after):
            said = f"{said} {after}"
        needed, not_needed = [], []
        for sentence in SENTENCE_RE.split(said):
            actions = re.findall(KMS_ACTION, sentence)
            if not actions:
                continue
            if re.search(r"\bdoes not\b", sentence):
                not_needed.append({"sentence": sentence, "actions": actions})
            elif CUSTOMER_MANAGED_RE.search(sentence):
                needed.append({"sentence": sentence, "actions": actions})
            else:
                raise ValueError(f"{API_PAGE.format(operation=operation)} says '{sentence}', naming an AWS KMS action "
                                 f"in no wording it used: its wording changed")
        if not needed:
            raise ValueError(f"{API_PAGE.format(operation=operation)} no longer names an AWS KMS action for a customer "
                             f"managed key")
        return {"paragraph": said, "needed": needed, "notNeeded": not_needed}
    raise ValueError(f"{API_PAGE.format(operation=operation)} gives no required permissions: its layout changed")


def calls(page: str) -> dict:
    """Each AWS KMS operation the encryption page lists Secrets Manager operations under, with each item's words, by
    the operations it names: "PutSecretValue and UpdateSecret - Most PutSecretValue and UpdateSecret requests do not
    trigger a Decrypt operation. However, ..." is both operations'."""
    found = {}
    for term, described in re.findall(r'<dt><b><span class="term">([A-Za-z]+)</span></b></dt>\s*<dd>(.*?)</dd>',
                                      body(page), re.S):
        paragraphs = re.findall(r"<p>(.*?)</p>", described, re.S)
        lead = LEAD_RE.match(text(paragraphs[0])) if paragraphs else None
        if lead is None:
            continue
        if lead.group("operation") != term:
            raise ValueError(f"{ENCRYPTION} lists operations under {term} for the AWS KMS {lead.group('operation')} "
                             f"operation: its layout changed")
        items = {}
        for item in re.findall(r'<li class="listitem">(.*?)</li>', described, re.S):
            said = text(item)
            matched = ITEM_RE.match(said)
            if matched is None:
                raise ValueError(f"{ENCRYPTION} lists '{said}' under {term}, naming no operation as it did")
            for operation in matched.group("operations").split(" and "):
                items[operation] = matched.group("words")
        found[term] = {"sentence": text(paragraphs[0]), "operations": dict(sorted(items.items()))}
    for operation in ("GenerateDataKey", "Decrypt"):
        if operation not in found:
            raise ValueError(f"{ENCRYPTION} no longer lists the operations calling AWS KMS {operation}")
    return dict(sorted(found.items()))


def via_service(page: str) -> dict:
    """The `kms:ViaService` value the page gives requests Secrets Manager makes to AWS KMS."""
    said = text(body(page))
    matched = VIA_RE.search(said)
    if matched is None:
        raise ValueError(f"{ENCRYPTION} no longer gives the kms:ViaService value of Secrets Manager's requests")
    return {"sentence": matched.group(0), "key": "kms:ViaService", "value": matched.group("value").replace(" ", "")}


def context(page: str) -> dict:
    """The encryption context the page says Secrets Manager's GenerateDataKey and Decrypt requests send: the
    operations it names it for, and each pair's key with what it identifies."""
    sentences = [text(paragraph) for paragraph in re.findall(r"<p>(.*?)</p>", body(page), re.S)]
    lead = next((CONTEXT_RE.match(sentence) for sentence in sentences if CONTEXT_RE.match(sentence)), None)
    if lead is None:
        raise ValueError(f"{ENCRYPTION} no longer gives the encryption context of Secrets Manager's requests")
    pairs = {}
    for sentence in sentences:
        matched = PAIR_RE.match(sentence)
        if matched:
            pairs[matched.group("key")] = matched.group("names")
    if set(pairs.values()) != {"secret", "version of the secret"}:
        raise ValueError(f"{ENCRYPTION} no longer names the encryption context's pairs as it did: {pairs}")
    return {"sentence": lead.string, "operations": lead.group("operations").split(" and "), "pairs": pairs}


def build(pages: dict[str, str]) -> dict:
    """The vendored file from each operation's API reference page and the encryption page, by URL."""
    encryption = pages[ENCRYPTION]
    return {
        "_source": {
            "pages": [API_PAGE.format(operation=operation) for operation in REQUIRED] + [ENCRYPTION],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "What each page says a Secrets Manager caller needs of AWS KMS for a secret encrypted with a "
                    "customer managed key, as it stands: each operation's Required permissions sentences naming a "
                    "KMS action, the operations the encryption page lists under each AWS KMS operation Secrets "
                    "Manager calls, its kms:ViaService value and its encryption context.",
        },
        "required": {operation: required(operation, pages[API_PAGE.format(operation=operation)])
                     for operation in REQUIRED},
        "calls": calls(encryption),
        "viaService": via_service(encryption),
        "context": context(encryption),
    }


def fetch_all(fetch=fetch_url) -> tuple[dict[str, str]]:
    """Every page `build` reads, by URL."""
    urls = [API_PAGE.format(operation=operation) for operation in REQUIRED] + [ENCRYPTION]
    return ({url: fetch(url) for url in urls},)


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the pages now say something other than the vendored file, its date aside."""
    built = build(pages)
    return any(vendored.get(key) != built[key] for key in ("required", "calls", "viaService", "context"))


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the pages")
    args = parser.parse_args(argv)
    try:
        (pages,) = fetch_all(fetch)
        if args.verify:
            if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), pages):
                print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the Secrets Manager pages do: run "
                      f"tools/aws/fetch_secretsmanager_kms_permissions.py and then make iam-authorized-actions-sync",
                      file=sys.stderr)
                return 1
            print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the Secrets Manager pages")
            return 0
        built = build(pages)
    except (OSError, ValueError) as e:
        print(f"error: could not read the Secrets Manager pages ({e})", file=sys.stderr)
        return 2
    OUTPUT.write_text(json.dumps(built, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
