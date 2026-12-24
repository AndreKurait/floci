#!/usr/bin/env python3
"""Vendor the resource types a resource group can have as members into
src/main/resources/aws/resource-groups-types.json.

The Resource Groups user guide lists them, with a column that says whether a group defined by tags can have a type and
one that says it of a group defined by a CloudFormation stack:

    https://docs.aws.amazon.com/ARG/latest/userguide/supported-resources.html

A resource is known to Floci by its ARN, so each type is written with the ARN formats the Service Reference publishes
for it, which src/main/resources/aws/iam-request-resources.json has. A type of the guide is the Service Reference's
resource type of the same name, letter case and hyphens aside, in the namespace whose actions the type's CloudFormation
handler needs. NAMED gives those that go by another name there, and PUBLISHED the formats of the services that table
does not cover, as the Service Reference has them. A type without a format is left out.

    python3 tools/aws/regen_resource_groups_types.py [--page FILE]    # FILE: a saved copy of the page
"""
from __future__ import annotations

import argparse
import html
import json
import re
import sys
from pathlib import Path

import http_fetch

PAGE = "https://docs.aws.amazon.com/ARG/latest/userguide/supported-resources.html"
RESOURCES = Path(__file__).resolve().parents[2] / "src/main/resources/aws"
OUTPUT = RESOURCES / "resource-groups-types.json"
ROW_RE = re.compile(r"<tr>(.*?)</tr>", re.S)
CELL_RE = re.compile(r"<td[^>]*>(.*?)</td>", re.S)
TYPE_RE = re.compile(r"AWS::\w+::\w+")

NAMED = {
    "AWS::EC2::EC2Fleet": ("ec2", ["fleet"]),
    "AWS::EC2::EIP": ("ec2", ["elastic-ip"]),
    "AWS::EC2::FlowLog": ("ec2", ["vpc-flow-log"]),
    "AWS::EC2::Host": ("ec2", ["dedicated-host"]),
    "AWS::EC2::SpotFleet": ("ec2", ["spot-fleet-request"]),
    "AWS::EC2::VPCEndpointServicePermissions": ("ec2", ["vpc-endpoint-service-permission"]),
    "AWS::ElastiCache::CacheCluster": ("elasticache", ["cluster"]),
    "AWS::ElasticLoadBalancing::LoadBalancer": ("elasticloadbalancing", ["loadbalancer"]),
    "AWS::ElasticLoadBalancingV2::LoadBalancer": (
        "elasticloadbalancing", ["loadbalancer/app/", "loadbalancer/gwy/", "loadbalancer/net/"]),
    "AWS::ElasticLoadBalancingV2::Listener": (
        "elasticloadbalancing", ["listener/app", "listener/gwy", "listener/net"]),
    "AWS::ElasticLoadBalancingV2::ListenerRule": (
        "elasticloadbalancing", ["listener-rule/app", "listener-rule/net"]),
    "AWS::Events::Rule": ("events", ["rule-on-custom-event-bus", "rule-on-default-event-bus"]),
    "AWS::IAM::ManagedPolicy": ("iam", ["policy"]),
    "AWS::IoT::SoftwarePackage": ("iot", ["package"]),
    "AWS::IoT::TopicRule": ("iot", ["rule"]),
    "AWS::Lambda::Alias": ("lambda", ["function alias"]),
    "AWS::Lambda::Version": ("lambda", ["function version"]),
    "AWS::NetworkFirewall::RuleGroup": (
        "network-firewall", ["StatefulRuleGroup", "StatelessRuleGroup"]),
    "AWS::RDS::DBCluster": ("rds", ["cluster"]),
    "AWS::RDS::DBClusterEndpoint": ("rds", ["cluster-endpoint"]),
    "AWS::RDS::DBClusterParameterGroup": ("rds", ["cluster-pg"]),
    "AWS::RDS::DBClusterSnapshot": ("rds", ["cluster-snapshot"]),
    "AWS::RDS::DBInstance": ("rds", ["db"]),
    "AWS::RDS::DBParameterGroup": ("rds", ["pg"]),
    "AWS::RDS::DBProxy": ("rds", ["proxy"]),
    "AWS::RDS::DBProxyEndpoint": ("rds", ["proxy-endpoint"]),
    "AWS::RDS::DBProxyTargetGroup": ("rds", ["target-group"]),
    "AWS::RDS::DBSnapshot": ("rds", ["snapshot"]),
    "AWS::RDS::DBSubnetGroup": ("rds", ["subgrp"]),
    "AWS::RDS::EventSubscription": ("rds", ["es"]),
    "AWS::RDS::OptionGroup": ("rds", ["og"]),
    "AWS::Redshift::ClusterParameterGroup": ("redshift", ["parametergroup"]),
    "AWS::Redshift::ClusterSubnetGroup": ("redshift", ["subnetgroup"]),
}
ARN = "arn:${Partition}:%s:${Region}:${Account}:%s"
PUBLISHED = {
    "AWS::AmazonMQ::Broker": [ARN % ("mq", "broker:${BrokerName}:${BrokerId}")],
    "AWS::AmazonMQ::Configuration": [ARN % ("mq", "configuration:${ConfigurationId}")],
    "AWS::CodeDeploy::Application": [ARN % ("codedeploy", "application:${ApplicationName}")],
    "AWS::CodeDeploy::DeploymentConfig": [ARN % ("codedeploy", "deploymentconfig:${DeploymentConfigurationName}")],
    "AWS::CodeDeploy::DeploymentGroup": [
        ARN % ("codedeploy", "deploymentgroup:${ApplicationName}/${DeploymentGroupName}")],
    "AWS::DLM::LifecyclePolicy": [ARN % ("dlm", "policy/${ResourceName}")],
    "AWS::RUM::AppMonitor": [ARN % ("rum", "appmonitor/${Name}")],
    "AWS::ServiceCatalog::CloudFormationProduct": [ARN % ("catalog", "product/${ProductId}")],
    "AWS::ServiceCatalog::Portfolio": [ARN % ("catalog", "portfolio/${PortfolioId}")],
}


def listed(page: str) -> dict[str, list[str]]:
    """Which groups can have each type of the page: tags, stack or both. "Yes" can carry the mark of a footnote."""
    found = {}
    for row in ROW_RE.findall(page):
        cells = [" ".join(html.unescape(re.sub(r"<[^>]+>", " ", cell)).split()) for cell in CELL_RE.findall(row)]
        if len(cells) == 4 and TYPE_RE.fullmatch(cells[0]):
            groups = [name for name, cell in (("tags", cells[2]), ("stack", cells[3])) if cell.startswith("Yes")]
            if groups:
                found[cells[0]] = groups
    if len(found) < 1000:
        raise SystemExit(f"{PAGE} lists {len(found)} types: its tables are not the ones this reads")
    return found


def plain(name: str) -> str:
    return re.sub(r"[^a-z0-9]", "", name.lower())


def formats(resource_type: str, arns: dict, permissions: dict) -> list[str]:
    if resource_type in PUBLISHED:
        return PUBLISHED[resource_type]
    if resource_type in NAMED:
        namespace, names = NAMED[resource_type]
        return [arns[namespace][name] for name in names]
    service, name = resource_type.split("::")[1:]
    handlers = permissions.get(resource_type, {}).get("handlers", {})
    actions = [action for handler in ("delete", "create") for action in handlers.get(handler, [])]
    for namespace in dict.fromkeys([action.split(":")[0] for action in actions] + [service.lower()]):
        for published, arn in arns.get(namespace, {}).items():
            if plain(published) == plain(name):
                return [arn]
    return []


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n", 1)[0])
    parser.add_argument("--page", type=Path, help="a saved copy of the page, read in place of it")
    args = parser.parse_args(argv)
    page = args.page.read_text(encoding="utf-8") if args.page else http_fetch.get(PAGE).decode("utf-8")
    arns = json.loads((RESOURCES / "iam-request-resources.json").read_text(encoding="utf-8"))["arnFormats"]
    permissions = json.loads((RESOURCES / "cfn-handler-permissions.json").read_text(encoding="utf-8"))["types"]
    types = {}
    for resource_type, groups in sorted(listed(page).items()):
        found = formats(resource_type, arns, permissions)
        if found:
            types[resource_type] = {"groups": groups, "arns": found}
    lines = ",\n".join(f"    {json.dumps(name)}: {json.dumps(row)}" for name, row in types.items())
    OUTPUT.write_text('{\n  "_source": ' + json.dumps([PAGE, "https://servicereference.us-east-1.amazonaws.com/"])
                      + ',\n  "types": {\n' + lines + "\n  }\n}\n", encoding="utf-8")
    print(f"wrote {OUTPUT.name} ({len(types)} types)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
