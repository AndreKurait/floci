#!/usr/bin/env python3
"""Vendor what AWS says a DynamoDB caller needs of AWS KMS for a table encrypted with a KMS key of its account into
tools/aws/sources/dynamodb-kms-permissions.json, a source of the IAM tables.

The Service Reference lists GetItem and CreateTable as authorized by their own actions alone, and botocore says nothing
of KMS. The DynamoDB developer guide does:

- choosing the key: "When you select a customer managed key to protect a DynamoDB table, DynamoDB gets permission to use
  the KMS key on behalf of the principal who makes the selection. That principal, a user or role, must have the
  permissions on the KMS key that DynamoDB requires", with the list of them;
- accessing the table: "To decrypt the table key. DynamoDB sends a Decrypt request to AWS KMS", whose "user is the
  principal in your AWS account who is accessing the table";
- the grant: "The principal in the CreateGrant request is the user who created the table", with an example of the
  request, its grantee, retiring principal, operations and constraint;
- the encryption context's two pairs, the `kms:ViaService` value of the example key policy, and that an alias is
  resolved when it is set.

      https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/encryption.usagenotes.html

  A key that is disabled or scheduled for deletion "prevents all users and the DynamoDB service" from reading and
  writing:

      https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/encryption.howitworks.html

- a bulk write: "For a table encrypted with a customer managed key, the caller needs kms:Decrypt on that key. If the
  caller does not have it, StartBulkPutItems returns an AccessDeniedException", and "the caller needs the same AWS KMS
  permissions documented for PutItem on encrypted tables":

      https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/BulkPutItems.Considerations.html

- an export, whose permission to use the table's key "is given through the IAM User/Role that triggers the export job":

      https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/S3DataExport_Requesting.html

- an import, whose caller "must provide the AWS KMS permissions required to operate a DynamoDB table encrypted with
  customer managed keys":

      https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/S3DataImport.Requesting.html

- a vector search, which reads an index that "inherits the table's encryption configuration":

      https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/VectorSearch.Security.html

The IAM user guide names DynamoDB as a service whose requests to AWS KMS hold `aws:CalledVia`:

      https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_policies_condition-keys.html

Each sentence is copied as it stands. A page that no longer says it in these words fails rather than dropping a check,
and nothing in the output is written by hand: the generator (`regen_iam_authorized_actions.dynamodb_forwarded`) reads it
against the Service Reference and botocore.

Run from anywhere in the repo:
    python3 tools/aws/fetch_dynamodb_kms_permissions.py           # rewrite the vendored file
    python3 tools/aws/fetch_dynamodb_kms_permissions.py --verify  # online: the file still says it
"""
from __future__ import annotations

import html
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_secretsmanager_required_permissions import body, fetch_url, text

GUIDE = "https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/"
NOTES = GUIDE + "encryption.usagenotes.html"
HOW = GUIDE + "encryption.howitworks.html"
BULK = GUIDE + "BulkPutItems.Considerations.html"
EXPORT = GUIDE + "S3DataExport_Requesting.html"
IMPORT = GUIDE + "S3DataImport.Requesting.html"
VECTOR = GUIDE + "VectorSearch.Security.html"
IAM_KEYS = "https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_policies_condition-keys.html"
SOURCES = (NOTES, HOW, BULK, EXPORT, IMPORT, VECTOR, IAM_KEYS)
REPO_ROOT = Path(__file__).resolve().parents[2]
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
OUTPUT = REPO_ROOT / "tools/aws/sources/dynamodb-kms-permissions.json"
FIELDS = ("select", "access", "grant", "context", "viaService", "alias", "unusable", "bulk", "export", "import",
          "vectorIndex", "calledVia")

SELECT_RE = re.compile(r"When you select a customer managed key to protect a DynamoDB table, DynamoDB gets permission to "
                       r"use the KMS key on behalf of the principal who makes the selection\. That principal, a user or "
                       r"role, must have the permissions on the KMS key that DynamoDB requires\.")
MINIMUM_RE = re.compile(r"<p>\s*(?P<lead>At a minimum, DynamoDB requires the following permissions on a customer managed "
                        r"key:)\s*</p>\s*<div class=\"itemizedlist\">(?P<list>.*?)</ul>", re.S)
PERMISSION_RE = re.compile(r"^(?P<action>kms:[A-Za-z]+)(?P<all>\s*\*)?(?: \(for (?P<named>kms:[A-Za-z]+ and kms:[A-Za-z]+)"
                           r"\s*\))?$")
DECRYPT_RE = re.compile(r"When you access an encrypted DynamoDB table, DynamoDB needs to decrypt the table key so that it "
                        r"can decrypt the keys below it in the hierarchy\. It then decrypts the data in the table\. To "
                        r"decrypt the table key\. DynamoDB sends a (?P<operation>[A-Za-z]+) request to AWS KMS that "
                        r"specifies the KMS key for the table\.")
READER_RE = re.compile(r"The user is the principal in your AWS account who is accessing the table\.")
CREATOR_RE = re.compile(r"The grants that DynamoDB creates are specific to a table\. The principal in the "
                        r"(?P<operation>[A-Za-z]+) request is the user who created the table\.")
EXAMPLE_RE = re.compile(r"<pre[^>]*>(?P<pre>.*?)</pre>", re.S)
PAIR_RE = (r"The key is (?P<key>aws:dynamodb:[A-Za-z]+)\s*\. The value is the {holds}\.")
VIA_RE = re.compile(r"The kms:ViaService condition key allows the permissions only when the request comes from DynamoDB on "
                    r"behalf of the principals listed in the policy statement\.")
ALIAS_RE = re.compile(r"When you specify a KMS key by using a key alias, DynamoDB resolves the alias to the underlying KMS "
                      r"key ID at the time you set it and associates that KMS key with the table\.")
ORIGINAL_RE = re.compile(r"AWS will still need the original key to decrypt the data before encrypting it with the new key\.")
BACKUP_RE = re.compile(r"Any existing on-demand backups remain encrypted with the customer managed key that was used when "
                       r"those backups were created\. You will need that same key to restore those backups\.")
UNUSABLE_RE = re.compile(r"Setting the state of the customer managed key to disabled or scheduling it for deletion prevents "
                         r"all users and the DynamoDB service from being able to encrypt or decrypt data and to perform "
                         r"read and write operations on the table\.")
BULK_RE = re.compile(r"For a table encrypted with a customer managed key, the caller needs (?P<action>kms:[A-Za-z]+) on "
                     r"that key\. If the caller does not have it, (?P<operation>[A-Za-z]+) returns an (?P<error>[A-Za-z]+) "
                     r"and no operation starts\.")
SAME_RE = re.compile(r"For reading from or writing to an encrypted table, the caller needs the same AWS KMS permissions "
                     r"documented for (?P<operation>[A-Za-z]+) on encrypted tables\.")
EXPORT_RE = re.compile(r"If the table or bucket you're exporting to is encrypted with customer managed keys, that KMS key's "
                       r"policies must give DynamoDB permission to use it\. This permission is given through the IAM "
                       r"User/Role that triggers the export job\.")
EXPORTED_BY_RE = re.compile(r"You must call (?P<operation>[A-Za-z]+) as a principal in the same AWS account as "
                            r"the source table\.")
IMPORT_RE = re.compile(r"When creating the new table for import, if you select an encryption at rest key that is not owned "
                       r"by DynamoDB then you must provide the AWS KMS permissions required to operate a DynamoDB table "
                       r"encrypted with customer managed keys\.")
VECTOR_RE = re.compile(r"DynamoDB encrypts vector data at rest using the same encryption as the base table\. The vector "
                       r"index inherits the table's encryption configuration, whether that is an AWS owned key, an AWS "
                       r"managed key, or a customer managed key in AWS KMS\.")
SEARCH_RE = re.compile(r"Requires dynamodb:(?P<operation>[A-Za-z]+) permission on the index resource\.")
CALLED_RE = re.compile(r"In this case, the aws:CalledVia key in the request context includes cloudformation\.amazonaws\.com "
                       r"and (?P<service>dynamodb\.amazonaws\.com)\s*, in that order\.")
SERVICE_RE = re.compile(r"^dynamodb\.(?P<region>[a-z0-9-]+)\.amazonaws\.com$")


def _one(pattern: re.Pattern, said: str, page: str, what: str) -> re.Match:
    matched = pattern.search(said)
    if matched is None:
        raise ValueError(f"{page} no longer says {what}: its wording changed")
    return matched


def _examples(page: str) -> list[dict]:
    """The JSON documents the page's examples give, those that are none left out."""
    found = []
    for pre in EXAMPLE_RE.finditer(page):
        try:
            parsed = json.loads(html.unescape(re.sub(r"<[^>]+>", "", pre.group("pre"))))
        except ValueError:
            continue
        if isinstance(parsed, dict):
            found.append(parsed)
    return found


def select(page: str, said: str) -> dict:
    """The permissions a principal choosing a customer managed key needs on it, in the page's order, each action the
    page names for one it gives with a wildcard."""
    listed = MINIMUM_RE.search(page)
    if listed is None:
        raise ValueError(f"{NOTES} no longer lists the permissions DynamoDB requires: its wording changed")
    actions = []
    for item in re.findall(r"<li[^>]*>(.*?)</li>", listed.group("list"), re.S):
        permission = PERMISSION_RE.match(text(item))
        if permission is None or bool(permission.group("all")) != bool(permission.group("named")):
            raise ValueError(f"{NOTES} requires {text(item)!r}, which is not one action or the two a wildcard stands for")
        actions += permission.group("named").split(" and ") if permission.group("named") \
            else [permission.group("action")]
    if not actions:
        raise ValueError(f"{NOTES} lists no permission DynamoDB requires: its layout changed")
    return {"sentences": [_one(SELECT_RE, said, NOTES, "whose permissions a table's key needs").group(0),
                          text(listed.group("lead"))], "actions": actions}


def grant(page: str, said: str) -> dict:
    """The CreateGrant request DynamoDB makes as the table's creator, from the page's example of its CloudTrail event,
    the Region of its principals named for what it is."""
    creator = _one(CREATOR_RE, said, NOTES, "who creates the table's grant")
    events = [event for event in _examples(page) if event.get("eventName") == creator.group("operation")]
    if len(events) != 1:
        raise ValueError(f"{NOTES} gives {len(events)} examples of a {creator.group('operation')} event, not one")
    request = events[0]["requestParameters"]
    principals = {}
    for member in ("granteePrincipal", "retiringPrincipal"):
        service = SERVICE_RE.match(str(request.get(member)))
        if service is None or service.group("region") != events[0]["awsRegion"]:
            raise ValueError(f"{NOTES} gives the grant the {member} {request.get(member)}, not DynamoDB in its Region")
        principals[member] = "dynamodb.<Region>.amazonaws.com"
    if list(request["constraints"]) != ["encryptionContextSubset"] or not request.get("operations") \
            or set(request) != {"keyId", "constraints", "operations", *principals}:
        raise ValueError(f"{NOTES} gives a grant other than its key, principals, operations and context: {request}")
    return {"sentence": creator.group(0), "action": f"kms:{creator.group('operation')}", **principals,
            "operations": request["operations"], "constraint": "encryptionContextSubset",
            "constraintKeys": sorted(request["constraints"]["encryptionContextSubset"])}


def via_service(page: str, said: str) -> dict:
    """The `kms:ViaService` value of the example key policy for a customer managed key."""
    values = {value for policy in _examples(page) for statement in policy.get("Statement") or []
              for value in [statement.get("Condition", {}).get("StringLike", {}).get("kms:ViaService")] if value}
    if len(values) != 1:
        raise ValueError(f"{NOTES} gives a customer managed key's policy the kms:ViaService values {sorted(values)}")
    return {"sentence": _one(VIA_RE, said, NOTES, "what kms:ViaService allows").group(0), "key": "kms:ViaService",
            "value": values.pop()}


def build(fetch) -> dict:
    """The vendored file from each of `SOURCES`."""
    notes, bulk_page = body(fetch(NOTES)), text(body(fetch(BULK)))
    said = text(notes)
    decrypt = _one(DECRYPT_RE, said, NOTES, "what it asks AWS KMS on a table's access")
    bulk = _one(BULK_RE, bulk_page, BULK, "what a bulk write needs of the table's key")
    same = _one(SAME_RE, bulk_page, BULK, "whose permissions a bulk write needs")
    vector, export = text(body(fetch(VECTOR))), text(body(fetch(EXPORT)))
    called = _one(CALLED_RE, text(body(fetch(IAM_KEYS))), IAM_KEYS, "that DynamoDB's requests hold aws:CalledVia")
    pairs = {holds: _one(re.compile(PAIR_RE.format(holds=holds)), said, NOTES, f"which key holds the {holds}")
             for holds in ("name of the table", "account ID")}
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "What the DynamoDB developer guide says a caller needs of AWS KMS to choose a table's key and to "
                    "access a table encrypted with one, and that the IAM user guide names DynamoDB in aws:CalledVia, "
                    "each sentence as it stands.",
        },
        "select": select(notes, said),
        "access": {"sentences": [decrypt.group(0), _one(READER_RE, said, NOTES, "whose request it is").group(0)],
                   "action": f"kms:{decrypt.group('operation')}"},
        "grant": grant(notes, said),
        "context": {matched.group("key"): {"holds": holds, "sentence": matched.group(0)}
                    for holds, matched in pairs.items()},
        "viaService": via_service(notes, said),
        "alias": _one(ALIAS_RE, said, NOTES, "when an alias is resolved").group(0),
        "unusable": [_one(UNUSABLE_RE, text(body(fetch(HOW))), HOW, "what an unusable key prevents").group(0),
                     _one(ORIGINAL_RE, said, NOTES, "that a changed key is still needed").group(0),
                     _one(BACKUP_RE, said, NOTES, "which key a backup is restored with").group(0)],
        "bulk": {"sentences": [bulk.group(0), same.group(0)], "operation": bulk.group("operation"),
                 "action": bulk.group("action"), "as": same.group("operation"), "error": bulk.group("error")},
        "export": {"sentence": _one(EXPORT_RE, export, EXPORT, "whose permission an export uses").group(0),
                   "operation": _one(EXPORTED_BY_RE, export, EXPORT, "which operation exports").group("operation")},
        "import": _one(IMPORT_RE, text(body(fetch(IMPORT))), IMPORT, "what an import into a table needs").group(0),
        "vectorIndex": {"sentence": _one(VECTOR_RE, vector, VECTOR, "how a vector index is encrypted").group(0),
                        "operation": _one(SEARCH_RE, vector, VECTOR, "what searches a vector index").group("operation")},
        "calledVia": {"sentence": called.group(0), "service": called.group("service")},
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """Each page, by URL."""
    return {url: fetch(url) for url in SOURCES}


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the pages now say something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the DynamoDB and IAM guides", "iam-authorized-actions-sync",
                                lambda built: f"{len(built['select']['actions'])} permissions to choose a table's key")


if __name__ == "__main__":
    sys.exit(main())
