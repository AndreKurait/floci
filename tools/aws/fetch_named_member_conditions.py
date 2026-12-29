#!/usr/bin/env python3
"""Vendor the condition keys whose row in the Service Authorization Reference names, in words, what a request passes into
tools/aws/sources/<namespace>-request-condition-keys.json, each a source of the request condition keys table.

The reference gives each key a row:

    transfer:RequestServerEndpointType   Filters access by the endpoint type that is passed in the request

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_awstransferfamily.html

and AWS's Service Reference lists the actions. No page gives the member of the request a key is read from. `READINGS`
gives it for each namespace, with the words botocore's documentation of that member says the same with. A key that is
"passed in the request" has no value on a request that leaves its member out, whatever the service then takes.

- `transfer`: `transfer:RequestSecurityPolicyName`, `transfer:RequestServerDomain`,
  `transfer:RequestServerEndpointType` and `transfer:RequestServerProtocols` are the `SecurityPolicyName`, the `Domain`,
  the `EndpointType` and the `Protocols` of a CreateServer or UpdateServer request, the first of a connector's too. A
  connector's request says its protocol, `transfer:RequestConnectorProtocol`, with no member of its own (`UNREAD`).
- `cloudformation`: `cloudformation:TargetRegion` is the `Regions` a CreateStackInstances, UpdateStackInstances,
  DeleteStackInstances or UpdateStackSet request names, and `cloudformation:ImportResourceTypes` the `ResourceType` of
  each of a CreateChangeSet request's `ResourcesToImport`.
- `account`: `account:AlternateContactTypes` is the `AlternateContactType` of a request on an alternate contact and
  `account:TargetRegion` the `RegionName` of one that enables, disables or describes a Region.
- `ecr`: `ecr:AccountSetting` is the `name` of the setting a GetAccountSetting or PutAccountSetting request is on.
- `iam`: `iam:RequestSigninSessionDuration` is the `MaxSigninSessionDuration` a request sets on a role or a login
  profile, and `iam:RequestIdentityCenterInstanceArn` the `IdentityCenterInstanceArn` one gives an identity provider.
  IAM makes its other keys of an identity provider from the whole request and the provider, and no member of a request
  holds a role template's ARN, `iam:RoleTemplateARN` (`UNREAD`).
- `logs`: `logs:DeliveryDestinationResourceArn` is the `destinationResourceArn` of a PutDeliveryDestination request and
  `logs:LogGeneratingResourceArns` the `resourceArn` of a PutDeliverySource request.
- `servicequotas`: `servicequotas:service` is the `ServiceCode` a request names.
- `wafv2`: `wafv2:LogDestinationResource` is each of the `LogDestinationConfigs` of a PutLoggingConfiguration request.
- `xray`: `xray:ResourcePolicyName` is the `PolicyName` of a PutResourcePolicy or DeleteResourcePolicy request.

A page saying any of it in other words, or listing other actions for a key, or a member botocore does not have, fails
the run. Nothing in the output is written by hand; regen_request_condition_keys.py reads it.

Run from anywhere in the repo:
    python3 tools/aws/fetch_named_member_conditions.py           # rewrite the vendored files from the pages
    python3 tools/aws/fetch_named_member_conditions.py --verify  # online: the files still say what they do
"""
from __future__ import annotations

import json
import re
import sys
from collections.abc import Callable, Mapping
from datetime import datetime, timezone
from pathlib import Path
from typing import NamedTuple

import http_fetch
import vendored_sources
from fetch_eks_conditions import key_rows
from fetch_elasticache_conditions import listed, member_shape
from fetch_elasticloadbalancing_conditions import documented
from regen_partitions import resolve_botocore_data
from regen_query_services import latest_model_dir, load_model

REPO_ROOT = Path(__file__).resolve().parents[2]
KEYS_PAGE = "https://docs.aws.amazon.com/service-authorization/latest/reference/list_{}.html"
REFERENCE = "https://servicereference.us-east-1.amazonaws.com/v1/{0}/{0}.json"
# What --verify compares, the file's date aside.
FIELDS = ("keys",)


class Reading(NamedTuple):
    """What a key's row says, the member of each operation's request that holds it and botocore's words on that."""
    row: str
    request: dict[str, str]
    words: str


class Unread(NamedTuple):
    """The row and the actions of a key that no one member of a request holds."""
    row: str
    listed: list[str]


PROVIDERS = ("CreateOpenIDConnectProvider", "CreateSAMLProvider", "UpdateOpenIDConnectProvider", "UpdateSAMLProvider")
READINGS: dict[str, dict[str, Reading]] = {
    "account": {
        "account:AlternateContactTypes": Reading(
            "Filters access by alternate contact types",
            dict.fromkeys(("DeleteAlternateContact", "GetAlternateContact", "PutAlternateContact"),
                          "AlternateContactType"),
            "alternate contact"),
        "account:TargetRegion": Reading(
            "Filters access by a list of Regions. Enables or disables all the Regions specified here",
            dict.fromkeys(("DisableRegion", "EnableRegion", "GetRegionOptStatus"), "RegionName"),
            "Specifies the Region-code for a given Region name"),
    },
    "cloudformation": {
        "cloudformation:ImportResourceTypes": Reading(
            "Filters access by the template resource types, such as AWS::EC2::Instance. Use to control which resource "
            "types IAM users can work with when they want to import a resource into a stack",
            {"CreateChangeSet": "ResourcesToImport.*.ResourceType"},
            "The type of resource to import into your stack"),
        "cloudformation:TargetRegion": Reading(
            "Filters access by stack set target region. Use to control which regions IAM users can use when they create "
            "or update stack sets",
            dict.fromkeys(("CreateStackInstances", "DeleteStackInstances", "UpdateStackInstances", "UpdateStackSet"),
                          "Regions"),
            "Amazon Web Services Regions"),
    },
    "ecr": {
        "ecr:AccountSetting": Reading(
            "Filters access by the ECR account setting name",
            dict.fromkeys(("GetAccountSetting", "PutAccountSetting"), "name"),
            "The name of the account setting"),
    },
    "iam": {
        "iam:RequestIdentityCenterInstanceArn": Reading(
            "Filters access by the ARN of the IAM Identity Center instance in the request",
            dict.fromkeys(PROVIDERS, "IdentityCenterInstanceArn"),
            "The Amazon Resource Name (ARN) of the IAM Identity Center instance to associate with the"),
        "iam:RequestSigninSessionDuration": Reading(
            "Filters access by the maximum sign-in session duration, in seconds, that the request sets on a role or login "
            "profile",
            dict.fromkeys(("CreateLoginProfile", "CreateRole", "UpdateLoginProfile", "UpdateRole"),
                          "MaxSigninSessionDuration"),
            "duration (in seconds)"),
    },
    "logs": {
        "logs:DeliveryDestinationResourceArn": Reading(
            "Filters access by the Log Destination ARN passed in the request",
            {"PutDeliveryDestination": "deliveryDestinationConfiguration.destinationResourceArn"},
            "The ARN of the Amazon Web Services destination that this delivery destination represents."),
        "logs:LogGeneratingResourceArns": Reading(
            "Filters access by the Log Generating Resource ARNs passed in the request",
            {"PutDeliverySource": "resourceArn"},
            "The ARN of the Amazon Web Services resource that is generating and sending logs."),
    },
    "servicequotas": {
        "servicequotas:service": Reading(
            "Filters access by the specified AWS service",
            dict.fromkeys(("GetServiceQuota", "GetServiceQuotaIncreaseRequestFromTemplate",
                           "ListRequestedServiceQuotaChangeHistoryByQuota",
                           "PutServiceQuotaIncreaseRequestIntoTemplate", "RequestServiceQuotaIncrease"), "ServiceCode"),
            "Specifies the service identifier."),
    },
    "transfer": {
        "transfer:RequestSecurityPolicyName": Reading(
            "Filters access by the security policy name that is passed in the request",
            dict.fromkeys(("CreateConnector", "CreateServer", "UpdateConnector", "UpdateServer"), "SecurityPolicyName"),
            "Specifies the name of the security policy for the "),
        "transfer:RequestServerDomain": Reading(
            "Filters access by the storage domain that is passed in the request",
            {"CreateServer": "Domain"},
            "The domain of the storage system that is used for file transfers."),
        "transfer:RequestServerEndpointType": Reading(
            "Filters access by the endpoint type that is passed in the request",
            dict.fromkeys(("CreateServer", "UpdateServer"), "EndpointType"),
            "The type of endpoint that you want your server to use."),
        "transfer:RequestServerProtocols": Reading(
            "Filters access by the server protocols that are passed in the request",
            dict.fromkeys(("CreateServer", "UpdateServer"), "Protocols"),
            "Specifies the file transfer protocol or protocols over which your file transfer protocol client can connect "
            "to your server's endpoint."),
    },
    "wafv2": {
        "wafv2:LogDestinationResource": Reading(
            "Filters access by log destination ARN for PutLoggingConfiguration API",
            {"PutLoggingConfiguration": "LoggingConfiguration.LogDestinationConfigs"},
            "The logging destination configuration that you want to associate with the web ACL."),
    },
    "xray": {
        "xray:ResourcePolicyName": Reading(
            "Filters access by PolicyName in the request",
            dict.fromkeys(("DeleteResourcePolicy", "PutResourcePolicy"), "PolicyName"),
            "The name of the resource policy"),
    },
}
HASHED = ("the issuer URL without the https:// prefix for OIDC providers, or a lowercase hex SHA-384 hash of each signing "
          "certificate's DER SubjectPublicKeyInfo for SAML providers")
HELD_PROVIDERS = sorted([*PROVIDERS, "DeleteOpenIDConnectProvider", "DeleteSAMLProvider"])
UNREAD: dict[str, dict[str, Unread]] = {
    "iam": {
        "iam:EnableIdentityCenterAssociation": Unread(
            "Filters access by whether the request associates an IAM Identity Center instance with an IAM identity "
            "provider (true) or removes the association (false)", list(PROVIDERS)),
        "iam:EnableIdentityPropagation": Unread(
            "Filters access by whether the request adds (true) or removes (false) a context provider on an IAM identity "
            "provider", list(PROVIDERS)),
        "iam:RequestIdentityProviderIssuers": Unread(
            f"Filters access by the issuer values in the request: {HASHED}",
            ["CreateOpenIDConnectProvider", "CreateSAMLProvider", "UpdateSAMLProvider"]),
        "iam:ResourceIdentityCenterInstanceArn": Unread(
            "Filters access by the ARN of the IAM Identity Center instance associated with the existing IAM identity "
            "provider in the request", HELD_PROVIDERS),
        "iam:ResourceIdentityProviderIssuers": Unread(
            f"Filters access by the issuer values of the existing IAM identity provider in the request: {HASHED}",
            HELD_PROVIDERS),
        "iam:RoleTemplateARN": Unread(
            "Filters access by the role template ARN used in the request",
            ["AttachRolePolicy", "CreateRole", "GetRole", "PutRolePermissionsBoundary", "PutRolePolicy", "TagRole"]),
    },
    "transfer": {"transfer:RequestConnectorProtocol": Unread(
        "Filters access by the connector protocol that is passed in the request", ["CreateConnector"])},
}


class Fetcher:
    """What regen_request_condition_keys.py takes a fetcher module for, for the keys of one namespace."""

    __name__ = Path(__file__).stem

    def __init__(self, namespace: str, page: str, model: str | None = None) -> None:
        self.namespace, self.model = namespace, model or namespace
        self.PAGES = (KEYS_PAGE.format(page), REFERENCE.format(namespace))
        self.OUTPUT = REPO_ROOT / f"tools/aws/sources/{namespace}-request-condition-keys.json"

    @staticmethod
    def fetch_url(url: str) -> str:
        return vendored_sources.fetch_url(url)

    def build(self, fetch: Callable[[str], str], model: Mapping | None = None) -> dict:
        page, reference_url = self.PAGES
        described = dict(key_rows(fetch(page), re.compile(rf"^{re.escape(self.namespace)}:\S+$"), page))
        reference = json.loads(fetch(reference_url))
        model = model or load_model(latest_model_dir(resolve_botocore_data(None)[0], self.model))
        keys = []
        for key, reading in sorted(READINGS[self.namespace].items()):
            self._require(key, reading.row, sorted(reading.request), described, reference)
            for operation, path in reading.request.items():
                if member_shape(model, operation, path) is None:
                    raise ValueError(f"botocore's {operation} has no {path}, which {key} is read from")
                if reading.words not in documented(model, operation, path):
                    raise ValueError(f"botocore's {operation} no longer says \"{reading.words}\" of its {path}")
            keys.append({"key": key, "request": {operation: {"paths": [path]}
                                                 for operation, path in sorted(reading.request.items())},
                         "row": reading.row, "words": reading.words})
        for key, unread in UNREAD.get(self.namespace, {}).items():
            self._require(key, unread.row, unread.listed, described, reference)
        return {
            "_source": {
                "pages": list(self.PAGES),
                "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
                "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
                "note": "Each key whose row names what a request passes, with that row, the member of the request of "
                        "each operation that holds it (`request`) and what botocore says of the member (`words`).",
            },
            "keys": keys,
        }

    def _require(self, key: str, row: str, operations: list[str], described: Mapping, reference: Mapping) -> None:
        if described.get(key) != row:
            raise ValueError(f"{self.PAGES[0]} says {key} \"{described.get(key)}\", not \"{row}\"")
        if listed(key, reference) != operations:
            raise ValueError(f"the Service Reference lists {key} on {listed(key, reference)}, not on {operations}")

    def stale(self, vendored: dict, *pages: str) -> bool:
        """Whether the pages, in the order of `PAGES`, and botocore now give something other than the vendored file."""
        return vendored_sources.stale(vendored, self.build(dict(zip(self.PAGES, pages, strict=True)).__getitem__),
                                      FIELDS)


TRANSFER = Fetcher("transfer", "awstransferfamily")
FETCHERS = (Fetcher("account", "awsaccountmanagement"), Fetcher("cloudformation", "awscloudformation"),
            Fetcher("ecr", "amazonelasticcontainerregistry"), Fetcher("iam", "awsidentityandaccessmanagementiam"),
            Fetcher("logs", "amazoncloudwatchlogs"), Fetcher("servicequotas", "servicequotas", "service-quotas"),
            TRANSFER, Fetcher("wafv2", "awswafv2"), Fetcher("xray", "awsx-ray"))


def main(argv: list[str] | None = None, fetch: Callable[[str], str] = vendored_sources.fetch_url) -> int:
    return max(vendored_sources.run(argv, __doc__, __file__, fetcher.OUTPUT, fetcher.PAGES, FIELDS, fetch,
                                    fetcher.build, f"the keys of {fetcher.namespace}", "request-condition-keys-sync",
                                    lambda built: f"{len(built['keys'])} keys") for fetcher in FETCHERS)


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
