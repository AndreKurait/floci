#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/cfn-handler-requests.json, the requests CloudFormation's resource handlers make to
the services behind their resources, from vendored sources. Cloud Control API runs the same handlers.

- src/main/resources/aws/cfn-handler-permissions.json, the permissions a type's schema lists for each handler, with the
  type's primary identifier;
- tools/aws/sources/iam-action-levels.json, which of those actions change something (fetch_iam_action_levels.py);
- tools/aws/sources/cloudcontrol-handler-calls.json, the calls AWS's emulator says each handler makes, with the
  resource type's properties and primary identifier (tools/aws/fetch_cloudcontrol_handler_calls.py);
- src/main/resources/aws/iam-request-resources.json, the members a request for the call names its resource by;
- src/main/resources/aws/request-condition-keys.json, the members a request for the call gives its condition keys by;
- src/main/resources/aws/iam-tag-on-create.json, what a request for the call needs for the tags it gives;
- src/main/resources/aws/iam-authorized-actions.json, the calls whose action is the HTTP method of their request;
- src/main/resources/aws/rest-routes.json, that method, by the API the call is of;
- src/test/resources/cloudformation/schema-surface.tsv, the properties of each provisioned type;
- src/test/resources/cloudformation/supported-resource-types.tsv, the types Floci provisions.

The table answers two questions, each from what its sources can say:

    "<resource type>": {
      "client": "<the SDK client the handler relays a refusal of, where it relays one>",
      "identifier": ["<property>", ...],
      "operations": {"<create, read, update or delete>": {"call": "<service>:<Operation>",
                                                          "members": {"<request member>": "<property>"},
                                                          "conditions": {"<request member>": "<property>"},
                                                          "generated": ["<property>", ...]}},
      "needs": {"<create, update, delete, tag or untag>": [{"action": "<service>:<Action>",
                                                            "call": "<service>:<Operation>",
                                                            "members": {"<request member>": "<property>"},
                                                            "conditions": {"<request member>": "<property>"},
                                                            "requestTags": true, "tagsIncluded": true,
                                                            "on": "<property>"}, ...]},
      "granting": {"<property>": {"<create, give or take>": [<a need>, ...]}}
    }

`operations`: the one request every run of the handler makes, for the few types AWS's emulator says it of. An operation
is given where the handler makes one call, which every request of it takes, the schema lists that call for the handler,
and the resource type's properties give the members naming the resource. A handler making several calls makes some of
them only for some requests, so it is left out, and `leftOut` says why for each operation left out.

`needs`: the action without which the handler cannot do its work, for every provisioned type. A schema lists every
permission a handler may need, more than a request takes, so only an action it cannot do without is given: the writing
actions the schema lists for the handler, but for those that only let a request hand something on (`PassRole`), are
narrowed

1. to those of the type's own service, as a key, a log group or a role of another service is a part of some requests
   only: the namespace named as the service is, else those holding an action named after one of the service's types,
   else the one most of its handlers write in; one of another stays where an AWS page says that it is needed instead,
   on the resource of its service that the property `on` gives (`PAGES`);
2. to the only one, where one is left;
3. for a create or a delete, to the one named after the type (`CreateWebACL`, `AssociateWebACL` for a
   WebACLAssociation), a create with any other that makes the same out of another one
   (`RestoreDBClusterFromSnapshot`, `CreateDBInstanceReadReplica`), but not with one doing something to a part of it
   (`DeleteGroupPolicy`);
4. or not at all: at least one of several is then needed, as an update's properties each take their own.

API Gateway's actions are the methods of its calls (`apigateway:POST`), so what one does is what the calls of the type's
own API with that method do: an update needs one of those of the calls that update the type.

`tag` are the actions the schema gives the type's tagging that give a tag, any one of which a create with tags needs
beside its own, on another resource where it is `apart`, and an update that adds or changes one: a create handler
"MUST NOT return SUCCESS until it has applied all properties included in the create request"
(https://docs.aws.amazon.com/cloudformation-cli/latest/userguide/resource-type-test-contract.html). `untag` are those
that take one away; an update that only does that needs any one of both, as some services put the tags as a whole. The
request of a create with `requestTags` has the condition keys `aws:RequestTag/<key>`, and one with `tagsIncluded` takes
the tags with no action of their own that the Service Reference names, so none is asked for them.

`granting` are the properties that say who may use the resource, where any one of an update's actions is not as good as
another. Such a property needs the action the Service Reference says manages permissions and that is named after it, or
after the type and it (PutBackupVaultAccessPolicy, of a BackupVault's AccessPolicy), or that an AWS page gives it
(`PAGES`): `create` for a create with it,
`give` for an update that sets it and `take` for one that takes it away, which is the giving one where the handler lists
none to take it with. A create with the value `unless` does not need it, and one with `apart` needs it on another kind
of resource than it makes, so on which one is not known. An action a type has for a property named otherwise stays one of the update's.

A handler with no published permissions, or listing no writing action, needs none that AWS says: `unasked` says why for
each.

A member is given by the property of its own name, or else by the property named as the ARN variable the member fills
(`BucketName`, which S3's `Bucket` fills), or by the one named as the thing the member says the name, the ID, the ARN
or the URL of (`Queues`, for `QueueUrl`), letter case aside. For a create or a delete the type's `Name` or `Id` also
gives the variable named after the type (`StreamName`, of a Stream). A create reads every property. Any other operation
has the resource's identifier alone, so it reads the properties of the primary identifier; where that is one property
and the request names its resource by one member, the one gives the other (`SecretId`, by `Id`). A need's request leaves
out a member no property gives, and an update's reads the type's other properties too, a delete's those named as the
member (`BackupPlanId`, of a BackupSelection), which a stack may hold of the resource. An identifier that is an ID also
gives the IDs a request lists whatever they are of (`Resources`, of `CreateTags`).

`conditions` are the other members of a create that condition keys read (`AlarmActions`, by `cloudwatch:AlarmActions`),
each a top-level member of the request's body given by the property of its own name. A key read from a header, from
inside a structure or from a member no property is named as is not given, since no source says what the handler sends.

`generated` are the properties naming what a create makes that its schema does not require: one a request leaves out is
given a generated name.

`members` is empty for a call the Service Reference gives no resource type, which is checked on `*`. A listing names no
resource, and none of the sources says what its call is checked on, so it is not given.

Run from anywhere in the repo:
    python3 tools/aws/regen_cfn_handler_requests.py            # rewrite the table from the vendored sources
    python3 tools/aws/regen_cfn_handler_requests.py --check    # offline: the table is what they give
"""
from __future__ import annotations

import argparse
import json
import sys
from collections import Counter
from collections.abc import Collection
from pathlib import Path

from regen_cfn_schema_surface import INVENTORY, OUTPUT as SURFACE, inventory_types

REPO_ROOT = Path(__file__).resolve().parents[2]
AWS = REPO_ROOT / "src/main/resources/aws"
OUTPUT = AWS / "cfn-handler-requests.json"
CALLS = REPO_ROOT / "tools/aws/sources/cloudcontrol-handler-calls.json"
PERMISSIONS = AWS / "cfn-handler-permissions.json"
REQUESTS = AWS / "iam-request-resources.json"
CONDITIONS = AWS / "request-condition-keys.json"
LEVELS = REPO_ROOT / "tools/aws/sources/iam-action-levels.json"
TAG_ON_CREATE = AWS / "iam-tag-on-create.json"
AUTHORIZED = AWS / "iam-authorized-actions.json"
ROUTES = AWS / "rest-routes.json"
SOURCES = (CALLS, PERMISSIONS, REQUESTS, CONDITIONS, LEVELS, TAG_ON_CREATE, AUTHORIZED, ROUTES)
CREATE, UPDATE, DELETE = "create", "update", "delete"
OPERATIONS = (CREATE, "read", UPDATE, DELETE)
ASSUMES = "sts:AssumeRole"

# What the name of an action starts with that does each operation to the thing the rest of the name is.
VERBS = {
    CREATE: ("Create", "Register", "Request", "Run", "Start", "Put", "Allocate", "Associate", "Attach", "Import",
             "Publish", "Authorize", "Add", "Set", "Enable", "Issue", "Subscribe"),
    UPDATE: ("Update", "Modify", "Put", "Set", "Replace", "Reimport"),
    DELETE: ("Delete", "Deregister", "Terminate", "Release", "Disassociate", "Detach", "Remove", "Revoke", "Disable",
             "Unsubscribe"),
}
# Those that make the thing, or end it, where a type's actions do more to it (`StartInstances` beside `RunInstances`).
MAKERS = {
    CREATE: ("Create", "Import", "Run", "Register", "Allocate", "Issue", "Request"),
    DELETE: ("Delete", "Terminate", "Release", "Deregister", "Remove"),
}
# What the name of an action starts with, or has after the type, that makes the thing out of another one instead.
FROM_ANOTHER = ("Restore", "Import", "Copy"), ("From", "ReadReplica")
# What the name of a tagging action starts with that takes tags away.
UNTAGGING = ("Untag", "Remove", "Delete")
# What the name of an action starts with that manages permissions, before what it says them with: giving and taking.
GIVING, TAKING = ("Put", "Set", "Update", "Modify"), ("Delete", "Remove")
# What a property may be named after that, for the form it has: `RepositoryPolicyText`, for SetRepositoryPolicy.
FORMS = ("document", "text", "configuration")
# What everything has, whatever it is.
BARE = ("arn", "id", "name")
# What joins two things, which a type names by the noun and an action by the verb.
JOINING = {"Association": {CREATE: "Associate", DELETE: "Disassociate"},
           "Attachment": {CREATE: "Attach", DELETE: "Detach"}}
# What else a handler that lists it may make instead of the request named after the type, where no page says which.
EITHER = {("AWS::Lambda::ResourcePolicy", DELETE): ("lambda:RemovePermission",)}
# What an AWS page says of a type's needs that no source above does. `alone`: the one property naming what the action
# is asked for on, where the page's policies name none of the request's others. `instead`: the actions of other services
# any one of which is needed instead of the type's own, each on the resource the property `on` gives, of that service.
# `members`: the property giving a request member where the two are named apart. `needs`: the one action the page says
# is needed, which takes a property away too. `names`: the action a listed name that is none stands for. `covers`: the
# properties it gives with no action of their own. `own`: the actions of a property that says who may use the resource,
# where the two are named apart, and `unless` the value of one that a create gives without it.
CACHE_CLUSTER = {
    "page": "https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/"
            "aws-resource-elasticache-cachecluster.html",
    # "ClusterName": "A name for the cache cluster. If you don't specify a name, CloudFormation generates a unique
    # physical ID and uses that ID for the cache cluster."
    "members": {"CacheClusterId": "ClusterName"}}
FUNCTION_URL = {
    # "TargetFunctionArn": "The name of the Lambda function. Name formats: Function name [...] Function ARN [...]".
    "page": "https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-lambda-url.html",
    "members": {"FunctionName": "TargetFunctionArn"}}
NAMESPACE_POLICY = {
    # "NamespaceResourcePolicy": "The policy that is attached to a resource." PutResourcePolicy "Updates the resource
    # policy for a specified resource", whose ARN is a namespace's.
    "page": "https://docs.aws.amazon.com/redshift/latest/APIReference/API_PutResourcePolicy.html",
    "own": {"NamespaceResourcePolicy": ("redshift:PutResourcePolicy", "redshift:DeleteResourcePolicy")}}
# "You can add or remove rules from your security groups using AuthorizeSecurityGroupIngress,
# AuthorizeSecurityGroupEgress, RevokeSecurityGroupIngress, and RevokeSecurityGroupEgress": CreateSecurityGroup takes
# none. One that a create is given for outbound traffic may be the one every group has.
GROUP_RULES = "https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_CreateSecurityGroup.html"
INBOUND = {"SecurityGroupIngress": ("ec2:AuthorizeSecurityGroupIngress", "ec2:RevokeSecurityGroupIngress")}
OUTBOUND = {"SecurityGroupEgress": ("ec2:AuthorizeSecurityGroupEgress", "ec2:RevokeSecurityGroupEgress")}
GATEWAY = {
    # "Attaches an internet gateway, or a virtual private gateway to a VPC, enabling connectivity between the internet
    # and the VPC", "You must specify either InternetGatewayId or VpnGatewayId, but not both."
    "page": "https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/"
            "aws-resource-ec2-vpcgatewayattachment.html",
    "own": {"InternetGatewayId": ("ec2:AttachInternetGateway", "ec2:DetachInternetGateway"),
            "VpnGatewayId": ("ec2:AttachVpnGateway", "ec2:DetachVpnGateway")}}
# "Modifies the permissions for your VPC endpoint service. You can add or remove permissions for service consumers":
# the schema lists ec2:CreateVpcEndpointServicePermissions and ec2:DeleteVpcEndpointServicePermissions beside it.
ENDPOINT_PERMISSIONS = {
    "page": "https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_ModifyVpcEndpointServicePermissions.html",
    "needs": "ec2:ModifyVpcEndpointServicePermissions"}
GRAPHQL_API = {
    # "ApiId": "Unique AWS AppSync GraphQL API identifier." The type's own identifier is its ARN.
    "page": "https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-appsync-graphqlapi.html",
    "members": {"apiId": "ApiId"}}
BUS_POLICY = {
    # "Running PutPermission permits the specified AWS account or AWS organization to put events to the specified event
    # bus", with a "Policy" for "A JSON string that describes the permission policy statement".
    "page": "https://docs.aws.amazon.com/eventbridge/latest/APIReference/API_PutPermission.html",
    "own": {"Policy": ("events:PutPermission", "events:RemovePermission")}}
DOMAIN_CERTIFICATES = {
    # "Grants permission to add certificates for mutual TLS authentication to a domain name. This is an additional
    # authorization control for managing the DomainName resource due to the sensitive nature of mTLS".
    "page": "https://docs.aws.amazon.com/service-authorization/latest/reference/list_apigateway.html",
    "own": {"MutualTlsAuthentication": ("apigateway:AddCertificateToDomain",
                                        "apigateway:RemoveCertificateFromDomain")}}
WAF_ACCESS = "https://docs.aws.amazon.com/waf/latest/developerguide/security_iam_service-with-iam.html"
INSTANCE_ATTRIBUTES = {
    # "Groups": "Replaces the security groups of the instance with the specified security groups."; "SourceDestCheck":
    # "Enable or disable source/destination checks"; "UserData": "Changes the instance's user data to the specified
    # value."
    "page": "https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_ModifyInstanceAttribute.html",
    "members": {"Groups[]": "SecurityGroupIds"},
    "own": {name: ("ec2:ModifyInstanceAttribute",) for name in ("SecurityGroupIds", "SourceDestCheck", "UserData")}}
INTERFACE_ATTRIBUTES = {
    # "Groups": "Changes the security groups for the network interface."
    "page": "https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_ModifyNetworkInterfaceAttribute.html",
    "members": {"Groups[]": "GroupSet"},
    "own": {name: ("ec2:ModifyNetworkInterfaceAttribute",) for name in ("GroupSet", "SourceDestCheck")}}
SUBNET_ATTRIBUTES = {
    # "MapPublicIpOnLaunch": "Specify true to indicate that network interfaces attached to instances created in the
    # specified subnet should be assigned a public IPv4 address." CreateSubnet has no such member.
    "page": "https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_ModifySubnetAttribute.html",
    "own": {"MapPublicIpOnLaunch": ("ec2:ModifySubnetAttribute",)}, "unless": {"MapPublicIpOnLaunch": "false"}}
ORGANIZATION_POLICY = "https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/" \
                      "aws-resource-organizations-policy.html"
TRANSIT_GATEWAY_ATTACHMENT = {
    # "Id": "The ID of the attachment", which "TransitGatewayAttachmentId" is in the requests on it.
    "page": "https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/"
            "aws-resource-ec2-transitgatewayvpcattachment.html",
    "members": {"TransitGatewayAttachmentId": "Id"}}
RUNTIME = "https://docs.aws.amazon.com/bedrock-agentcore-control/latest/APIReference/API_{}AgentRuntime.html"
DOMAIN_POLICY = {
    # "Sets a resource policy on a domain that specifies permissions to access it."
    "page": "https://docs.aws.amazon.com/codeartifact/latest/APIReference/API_PutDomainPermissionsPolicy.html",
    "own": {"PermissionsPolicyDocument": ("codeartifact:PutDomainPermissionsPolicy",
                                          "codeartifact:DeleteDomainPermissionsPolicy")}}
REPOSITORY_POLICY = {
    # "Sets the resource policy on a repository that specifies permissions to access it."
    "page": "https://docs.aws.amazon.com/codeartifact/latest/APIReference/API_PutRepositoryPermissionsPolicy.html",
    "own": {"PermissionsPolicyDocument": ("codeartifact:PutRepositoryPermissionsPolicy",
                                          "codeartifact:DeleteRepositoryPermissionsPolicy")}}
PAGES = {
    # "Required permissions: kms:CreateKey (IAM policy)", of a request whose Policy is the key policy.
    ("AWS::KMS::Key", CREATE): {
        "page": "https://docs.aws.amazon.com/kms/latest/APIReference/API_CreateKey.html", "covers": ("KeyPolicy",)},
    # "if you specify an access control list (ACL) and set it to public-read, public-read-write, authenticated-read, or if
    # you explicitly specify any other custom ACLs, both s3:CreateBucket and s3:PutBucketAcl permissions are required.
    # [...] if you set the ACL to private, or if you don't specify any ACLs, only the s3:CreateBucket permission".
    ("AWS::S3::Bucket", CREATE): {
        "page": "https://docs.aws.amazon.com/AmazonS3/latest/API/API_CreateBucket.html",
        "own": {"AccessControl": ("s3:PutBucketAcl",)}, "unless": {"AccessControl": "Private"}},
    ("AWS::S3::Bucket", UPDATE): {
        "page": "https://docs.aws.amazon.com/AmazonS3/latest/API/API_PutBucketAcl.html",
        "own": {"AccessControl": ("s3:PutBucketAcl",)}},
    ("AWS::Redshift::Cluster", CREATE): NAMESPACE_POLICY,
    ("AWS::Redshift::Cluster", UPDATE): NAMESPACE_POLICY,
    ("AWS::RedshiftServerless::Namespace", CREATE): NAMESPACE_POLICY,
    ("AWS::RedshiftServerless::Namespace", UPDATE): NAMESPACE_POLICY,
    # "ecr:UpdateRepositoryCreationTemplate - Grants permission to update a repository creation template", and of
    # ecr:SetRepositoryPolicy "only required if the repository creation template includes a repository policy".
    ("AWS::ECR::RepositoryCreationTemplate", UPDATE): {
        "page": "https://docs.aws.amazon.com/AmazonECR/latest/userguide/repository-creation-templates-create.html",
        "needs": "ecr:UpdateRepositoryCreationTemplate"},
    ("AWS::ElastiCache::CacheCluster", CREATE): CACHE_CLUSTER,
    ("AWS::ElastiCache::CacheCluster", DELETE): CACHE_CLUSTER,
    # UpdateDomainConfig "Modifies the cluster configuration of the specified Amazon OpenSearch Service domain", its
    # "AccessPolicies" ("access policy as a JSON-formatted string") among it; the schema lists es:UpdateDomain.
    ("AWS::OpenSearchService::Domain", UPDATE): {
        "page": "https://docs.aws.amazon.com/opensearch-service/latest/APIReference/API_UpdateDomainConfig.html",
        "names": {"es:UpdateDomain": "es:UpdateDomainConfig"},
        "own": {"AccessPolicies": ("es:UpdateDomainConfig",)}},
    ("AWS::EC2::Instance", UPDATE): INSTANCE_ATTRIBUTES,
    ("AWS::EC2::NetworkInterface", UPDATE): INTERFACE_ATTRIBUTES,
    ("AWS::EC2::Subnet", CREATE): SUBNET_ATTRIBUTES,
    ("AWS::EC2::Subnet", UPDATE): SUBNET_ATTRIBUTES,
    ("AWS::EC2::SecurityGroup", CREATE): {"page": GROUP_RULES, "own": INBOUND},
    ("AWS::EC2::SecurityGroup", UPDATE): {"page": GROUP_RULES, "own": INBOUND | OUTBOUND},
    ("AWS::EC2::TransitGatewayVpcAttachment", UPDATE): TRANSIT_GATEWAY_ATTACHMENT,
    ("AWS::EC2::TransitGatewayVpcAttachment", DELETE): TRANSIT_GATEWAY_ATTACHMENT,
    ("AWS::EC2::VPCEndpointServicePermissions", CREATE): ENDPOINT_PERMISSIONS,
    ("AWS::EC2::VPCEndpointServicePermissions", UPDATE): ENDPOINT_PERMISSIONS,
    ("AWS::EC2::VPCEndpointServicePermissions", DELETE): ENDPOINT_PERMISSIONS,
    ("AWS::EC2::VPCGatewayAttachment", CREATE): GATEWAY,
    ("AWS::EC2::VPCGatewayAttachment", UPDATE): GATEWAY,
    ("AWS::ApiGateway::DomainName", CREATE): DOMAIN_CERTIFICATES,
    ("AWS::ApiGateway::DomainName", UPDATE): DOMAIN_CERTIFICATES,
    ("AWS::ApiGatewayV2::DomainName", CREATE): DOMAIN_CERTIFICATES,
    ("AWS::ApiGatewayV2::DomainName", UPDATE): DOMAIN_CERTIFICATES,
    ("AWS::AppSync::GraphQLApi", UPDATE): GRAPHQL_API,
    ("AWS::AppSync::GraphQLApi", DELETE): GRAPHQL_API,
    ("AWS::Events::EventBus", CREATE): BUS_POLICY,
    ("AWS::Events::EventBus", UPDATE): BUS_POLICY,
    # "Attaches a resource-based policy to a cluster. This policy defines access permissions and conditions for the
    # cluster". CreateCluster takes a "policy" and names no permission for it.
    ("AWS::DSQL::Cluster", UPDATE): {
        "page": "https://docs.aws.amazon.com/aurora-dsql/latest/APIReference/API_PutClusterPolicy.html",
        "own": {"PolicyDocument": ("dsql:PutClusterPolicy", "dsql:DeleteClusterPolicy")}},
    # "To update a policy, create a new policy version."
    ("AWS::IoT::Policy", UPDATE): {
        "page": "https://docs.aws.amazon.com/iot/latest/apireference/API_CreatePolicyVersion.html",
        "own": {"PolicyDocument": ("iot:CreatePolicyVersion",)}},
    # "List of unique identifiers (IDs) of the root, OU, or account that you want to attach the policy to."
    ("AWS::Organizations::Policy", CREATE): {
        "page": ORGANIZATION_POLICY, "own": {"TargetIds": ("organizations:AttachPolicy",)}},
    # "Updates an existing policy with a new name, description, or content."
    # (https://docs.aws.amazon.com/organizations/latest/APIReference/API_UpdatePolicy.html)
    ("AWS::Organizations::Policy", UPDATE): {
        "page": ORGANIZATION_POLICY,
        "own": {"Content": ("organizations:UpdatePolicy",),
                "TargetIds": ("organizations:AttachPolicy", "organizations:DetachPolicy")}},
    # "Creates an Amazon Bedrock AgentCore Runtime.", "Updates an existing Amazon Secure Agent." and "Deletes an Amazon
    # Bedrock AgentCore Runtime": the handlers list actions on its endpoints and its workload identity beside them.
    ("AWS::BedrockAgentCore::Runtime", CREATE): {
        "page": RUNTIME.format("Create"), "needs": "bedrock-agentcore:CreateAgentRuntime"},
    ("AWS::BedrockAgentCore::Runtime", UPDATE): {
        "page": RUNTIME.format("Update"), "needs": "bedrock-agentcore:UpdateAgentRuntime"},
    ("AWS::BedrockAgentCore::Runtime", DELETE): {
        "page": RUNTIME.format("Delete"), "needs": "bedrock-agentcore:DeleteAgentRuntime"},
    ("AWS::CodeArtifact::Domain", CREATE): DOMAIN_POLICY,
    ("AWS::CodeArtifact::Domain", UPDATE): DOMAIN_POLICY,
    ("AWS::CodeArtifact::Repository", CREATE): REPOSITORY_POLICY,
    ("AWS::CodeArtifact::Repository", UPDATE): REPOSITORY_POLICY,
    # "Enables Security Hub CSPM for your account in the current Region".
    ("AWS::SecurityHub::Hub", CREATE): {
        "page": "https://docs.aws.amazon.com/securityhub/1.0/APIReference/API_EnableSecurityHub.html",
        "needs": "securityhub:EnableSecurityHub"},
    # "Enables the standards specified by the provided StandardsArn."
    ("AWS::SecurityHub::Standard", CREATE): {
        "page": "https://docs.aws.amazon.com/securityhub/1.0/APIReference/API_BatchEnableStandards.html",
        "needs": "securityhub:BatchEnableStandards"},
    ("AWS::Lambda::Url", CREATE): FUNCTION_URL,
    ("AWS::Lambda::Url", UPDATE): FUNCTION_URL,
    # "Permissions for AssociateWebACL": the Resource of wafv2:AssociateWebACL is the web ACL, whatever it protects.
    ("AWS::WAFv2::WebACLAssociation", CREATE): {"page": WAF_ACCESS, "alone": "WebACLArn"},
    # "Permissions for DisassociateWebACL", of a REST API, and of a load balancer or a GraphQL API by their older
    # permissions: "Does not require permission to call AWS WAF DisassociateWebACL." Every other resource requires it.
    ("AWS::WAFv2::WebACLAssociation", DELETE): {
        "page": WAF_ACCESS, "on": "ResourceArn",
        "instead": ("apigateway:SetWebACL", "elasticloadbalancing:SetWebAcl", "appsync:SetWebACL")},
}


def named_by(resource: dict) -> dict[str, str]:
    """The request members a resource is named by, each with the ARN variable it fills, or itself for one naming the
    resource whole."""
    members = {member: variable for variable, member in resource.get("fill", {}).items()}
    for member in [*resource.get("find", []), *([resource["arn"]] if "arn" in resource else [])]:
        members.setdefault(member, member)
    return members


def giving(members: dict[str, str], properties: list[str], single: bool) -> dict[str, str]:
    """The property giving each member one gives."""
    by_name = {name.lower(): name for name in properties}
    by_thing = {singular(name): name for name in properties}
    found = {}
    for member, variable in members.items():
        name = by_name.get(member.removesuffix("[]").lower()) or by_name.get(variable.lower()) \
            or (by_thing.get(named_after(member)) if named_after(member) != member.lower() else None)
        if name is None and single and len(members) == 1 and len(properties) == 1:
            name = properties[0]
        if name is not None:
            found[member] = name
    return found


def given(members: dict[str, str], properties: list[str], single: bool) -> dict[str, str] | None:
    """The property giving each member, or None when one is given by none."""
    found = giving(members, properties, single)
    return found if len(found) == len(members) else None


def conditions(keys: dict[str, list[str]], named: Collection[str], properties: list[str]) -> dict[str, str]:
    """The property giving each member the condition keys read, besides those naming the resource."""
    by_name = {name.lower(): name for name in properties}
    members = {path.removesuffix(".*") for paths in keys.values() for path in paths}
    return {member: by_name[member.lower()] for member in sorted(members)
            if member.lower() in by_name and member not in named}


def request(operation: str, entry: dict, permissions: list[str], operations: dict) -> dict | str:
    """The request the handler makes, or why it is left out."""
    calls = entry["calls"][operation]
    if len(calls) > 1:
        return f"makes several calls: {', '.join(calls)}"
    call = calls[0]
    if call.lower() not in {permission.lower() for permission in permissions}:
        return f"makes {call}, which the resource schema does not list"
    if call not in operations:
        return f"makes {call}, which names no operation the request table reads"
    resources = operations[call]["resources"]
    if not resources and not operations[call]["types"]:
        return {"call": call, "members": {}}
    if operation == CREATE:
        # A create is checked on what it makes, not on another resource it names (a destination's target).
        resources = [resource for resource in resources if resource.get("made")] or resources
    named = [members for members in map(named_by, resources) if members]
    if not named:
        return f"makes {call}, which names its resource by no member the request table reads"
    properties = entry["properties"] if operation == CREATE else entry["identifier"]
    single = operation != CREATE and len(named) == 1
    read = [found for found in (given(members, properties, single) for members in named) if found is not None]
    if not read:
        return f"makes {call}, which names its resource by {' or '.join(', '.join(members) for members in named)}"
    return {"call": call, "members": {member: name for found in read for member, name in found.items()}}


def service_of(resource_type: str) -> str:
    return resource_type.split("::")[1]


def nouns(resource_type: str) -> set[str]:
    """What an action names the type: by its own name, or by its service's and its own (`CreateCacheCluster`)."""
    service, name = resource_type.split("::")[1:3]
    return {singular(name), singular(service + name)}


def singular(name: str) -> str:
    return name.lower().removesuffix("s")


class Api:
    """An API whose calls are authorized as the method of their request, named as the service its types are of."""

    def __init__(self, model: dict):
        self.version = f"rest-json/{model['apiVersion']}"
        self.namespace = model["credentialScope"]
        self.actions = {f"{self.namespace}:{name}": f"{self.namespace}:{operation['method']}"
                        for name, operation in model["operations"].items()}

    def calls(self, action: str) -> list[str]:
        return sorted(call for call, method in self.actions.items() if method == action)


class Needs:
    """The action each handler cannot do without, or the ones it needs at least one of."""

    def __init__(self, permissions: dict, levels: dict, requests: dict, condition_keys: dict, tag_on_create: dict,
                 authorized: dict, routes: dict, properties: dict[str, list[str]]):
        self.apis = {name: Api(model) for name, model in routes["models"].items()
                     if model["credentialScope"] in authorized["authorizedByMethod"]}
        self.permissions = permissions["types"]
        self.writes = {f"{namespace}:{name}".lower(): f"{namespace}:{name}"
                       for namespace, names in levels["writes"].items() for name in names}
        self.grants = {f"{namespace}:{name}" for namespace, names in levels["permissions"].items() for name in names}
        self.tags = {f"{namespace}:{name}".lower(): f"{namespace}:{name}"
                     for namespace, names in levels["tagging"].items() for name in names}
        self.unknown = {f"{namespace}:{name}" for namespace, names in levels["unknown"].items() for name in names}
        self.requests = requests["operations"]
        self.condition_keys = condition_keys["members"]
        self.tagged_creates = {call: entry for call, entry in tag_on_create["operations"].items() if entry.get("tags")}
        self.properties = properties
        self.calls: dict[str, list[str]] = {}
        for call, entry in self.requests.items():
            self.calls.setdefault(entry["action"].lower(), []).append(call)
        self.namespaces = self.own_namespaces()

    def api(self, resource_type: str) -> Api | None:
        return self.apis.get(service_of(resource_type).lower())

    def calls_of(self, resource_type: str, action: str) -> list[str]:
        """The calls the action authorizes, of the type's own API where that is one of several."""
        api = self.api(resource_type)
        return api and api.calls(action) or self.calls.get(action.lower(), [])

    def writing(self, resource_type: str, operation: str) -> list[str]:
        """The actions the schema lists for the handler that change something, as the Service Reference spells them."""
        meant = PAGES.get((resource_type, operation), {}).get("names", {})
        return list(dict.fromkeys(meant.get(action) or self.writes[action.lower()]
                                  for action in self.listed(resource_type, operation)
                                  if action in meant or action.lower() in self.writes and not passes(action)))

    def listed(self, resource_type: str, operation: str) -> list[str]:
        return self.permissions.get(resource_type, {}).get("handlers", {}).get(operation, [])

    def misnamed(self, resource_type: str, operation: str) -> str | None:
        """The name the schema has for the action the handler makes the type's own request with, where IAM has none of
        that name and no other listed action does the same: a role that lacks what else it lists may do that."""
        page = PAGES.get((resource_type, operation), {})
        if "needs" in page or any(self.does(resource_type, action, operation) & nouns(resource_type)
                                  for action in self.writing(resource_type, operation)):
            return None
        return next((action for action in self.listed(resource_type, operation)
                     if action.lower() in self.unknown and action not in page.get("names", {})
                     and action.split(":")[0] in self.namespaces[service_of(resource_type)]
                     and self.does(resource_type, action, operation) & nouns(resource_type)), None)

    def own_namespaces(self) -> dict[str, set[str]]:
        """The namespaces of each service's own actions, by the service as its types name it."""
        used: dict[str, Counter] = {}
        named: dict[str, set[str]] = {}
        for resource_type in self.properties:
            service = service_of(resource_type)
            for operation in VERBS:
                for action in self.writing(resource_type, operation):
                    namespace, name = action.split(":")
                    used.setdefault(service, Counter())[namespace] += 1
                    if any(singular(name) == verb + noun for verb in ("create", "update", "delete", "modify", "put")
                           for noun in nouns(resource_type)):
                        named.setdefault(service, set()).add(namespace)
        return {service: {namespace for namespace in counted if namespace.replace("-", "") == service.lower()}
                or named.get(service) or {counted.most_common(1)[0][0]} for service, counted in used.items()}

    def does(self, resource_type: str, action: str, operation: str) -> set[str]:
        """What the action does `operation` to: the rest of its name, or of those of the calls it authorizes, and what
        that is a configuration of."""
        names = [call.split(":")[1] for call in self.calls_of(resource_type, action) or [action]]
        done = {singular(name.removeprefix(verb)) for name in names for verb in VERBS[operation]
                if name.startswith(verb)}
        return done | {name.removesuffix("configuration") for name in done}

    def needed(self, resource_type: str, operation: str) -> list[str]:
        """The one action the handler needs, or those it needs at least one of; none where AWS says none."""
        writing = self.writing(resource_type, operation)
        said = PAGES.get((resource_type, operation), {}).get("needs")
        if said:
            return [said]
        own = [action for action in writing
               if action.split(":")[0] in self.namespaces[service_of(resource_type)]] or writing
        if self.api(resource_type):
            own = [action for action in own
                   if self.does(resource_type, action, operation) & nouns(resource_type)] or own
        if len(own) < 2 or operation not in MAKERS:
            return own
        named = [action for action in own if self.does(resource_type, action, operation) & nouns(resource_type)]
        type_name = resource_type.split("::")[2]
        if not named:
            # A type may be named more closely than its action: DeletePolicy ends a ManagedPolicy.
            named = [action for action in own if action.split(":")[1].startswith(MAKERS[operation]) and any(
                noun.endswith(done) for done in self.does(resource_type, action, operation) if done
                for noun in nouns(resource_type))]
            if len(named) == 1:
                return named
            instead = PAGES.get((resource_type, operation), {}).get("instead", ())
            return ([action for action in own if joins(action, type_name, operation)] or own) + [
                action for action in writing if action in instead]
        makers = [action for action in named if self.makes(resource_type, action, operation)] or named
        either = EITHER.get((resource_type, operation), ())
        return makers + [action for action in own if action not in named and (action in either or operation == CREATE
                         and from_another(action.split(":")[1], type_name))]

    def makes(self, resource_type: str, action: str, operation: str) -> bool:
        """Whether an action that does the operation to the type makes it or ends it, not only something to it."""
        calls = self.api(resource_type) and [call for call in self.calls_of(resource_type, action)
                                             if self.does(resource_type, call, operation) & nouns(resource_type)]
        return any(name.split(":")[1].startswith(MAKERS[operation]) for name in calls or [action])

    def granting(self, resource_type: str) -> dict[str, dict[str, list[dict]]]:
        """The needs of each property that says who may use the resource: of a create with that property (`create`), of
        giving it one (`give`) and of taking it away (`take`)."""
        identifier = self.permissions[resource_type]["identifier"]
        found: dict[str, dict[str, list[dict]]] = {}
        for operation in (CREATE, UPDATE):
            page = PAGES.get((resource_type, operation), {})
            own = [action for actions in page.get("own", {}).values() for action in actions]
            for action in dict.fromkeys([*self.writing(resource_type, operation), *own]):
                if action not in self.grants and action not in own or self.needed(resource_type, operation) == [action]:
                    continue
                giving, taking = (GIVING + VERBS[CREATE], TAKING + VERBS[DELETE]) if action in own else (GIVING, TAKING)
                for call in self.calls_of(resource_type, action) or [action]:
                    name = call.split(":")[1]
                    verb = next((verb for verb in giving + taking if name.startswith(verb)), None)
                    if verb is None or operation == CREATE and verb in taking:
                        continue
                    said = name.removeprefix(verb).lower()
                    kind = CREATE if operation == CREATE else "give" if verb in giving else "take"
                    for each in self.properties[resource_type]:
                        if each not in identifier and each not in page.get("covers", ()) and (
                                action in page.get("own", {}).get(each, ())
                                or said in {noun + stem(each) for noun in ("", *nouns(resource_type))}):
                            unless = page.get("unless", {}).get(each)
                            found.setdefault(each, {}).setdefault(kind, []).append(
                                {**self.request(resource_type, operation, action, call),
                                 **({"unless": unless} if unless else {}),
                                 **({"apart": True} if operation == CREATE and self.apart(resource_type, call)
                                    else {})})
            if operation == UPDATE and "needs" not in page:
                for needs in found.values():
                    if "give" in needs:
                        needs.setdefault("take", needs["give"])
        return found

    def apart(self, resource_type: str, call: str) -> bool:
        """Whether the call acts on another kind of resource than the ones creating the type makes."""
        types = [{(each.split(":")[0], name) for name in self.requests.get(each, {}).get("types", ())} for each in
                 (call, *(need.get("call", "") for need in self.of(resource_type)[0].get(CREATE, ())))]
        made = set().union(*types[1:])
        return bool(types[0] and made) and not types[0] & made

    def request(self, resource_type: str, operation: str, action: str, named: str | None = None) -> dict:
        """The action with the request it is needed for, the one of `named` or as far as the table reads one."""
        page = PAGES.get((resource_type, operation), {})
        if action in page.get("instead", ()):
            return {"action": action, "on": page["on"]}
        calls = self.calls_of(resource_type, action)
        call = named if named in calls else action if action in calls else next(
            (call for call in calls if self.does(resource_type, call, operation) & nouns(resource_type)), None) \
            if operation in VERBS else calls[0] if len(calls) == 1 else None
        if call is None:
            return {"action": action}
        identifier = [name for name in self.permissions[resource_type]["identifier"] if "/" not in name]
        properties = self.properties[resource_type]
        properties = properties if operation == CREATE else list(dict.fromkeys(identifier + properties))
        api = self.api(resource_type)
        naming = [by_step(members) for members in map(named_by, (
            resource for resource in self.requests[call]["resources"]
            if api is None or api.version in resource.get("apis", [api.version]))) if members]
        others = {noun for other in self.properties if service_of(other) == service_of(resource_type)
                  for noun in nouns(other)} - nouns(resource_type)
        single = operation != CREATE and len(naming) == 1 and all(
            named_after(variable) not in others and may_name(resource_type, member, variable)
            for member, variable in naming[0].items())
        alone = page.get("alone")
        members = {}
        for each in naming:
            by_property, by_identifier = giving(each, properties, False), giving(each, identifier, single)
            if operation == DELETE:
                # Nobody gives a delete its properties: the stack may hold what a request member is named as.
                by_property = {member: name for member, name in by_property.items()
                               if name in identifier or name.lower() == member.removesuffix("[]").lower()}
            # A create makes the identifier, so `parentId` is the parent's there and not what the variable is named as.
            members |= by_identifier | by_property if operation == CREATE else by_property | by_identifier
        members = {member: name for member, name in members.items() if alone in (None, name)}
        members |= {member: name for member, name in page.get("members", {}).items()
                    if any(member in each for each in naming)}
        if operation in VERBS:
            # `Name` or `Id` alone is the type's own: `StreamName` of a Stream, `SecurityGroupId` of a SecurityGroup.
            own = {noun + name.lower(): name for noun in nouns(resource_type) for name in ("Name", "Id")
                   if name in (properties if operation == CREATE else identifier)}
            known = {variable for each in naming for member, variable in each.items() if member in members}
            members |= {member: own[variable.lower()] for each in naming for member, variable in each.items()
                        if variable not in known and variable.lower() in own}
        listed = self.requests[call].get("targets", {}).get("member")
        if listed and operation != CREATE and len(identifier) == 1 and identifier[0].endswith("Id"):
            members[listed] = identifier[0]
        named = {step for member in members for step in (member, member.split(".")[0])}
        read = conditions(self.condition_keys.get(call, {}), named, properties) if operation == CREATE else {}
        tagged = self.tagged_creates.get(call, {}) if operation == CREATE else {}
        through = [each for each in tagged.get("taggedThrough", ()) if api is None or api.version in each["apis"]]
        return {"action": action, "call": call, **({"members": members} if members else {}),
                **({"conditions": read} if read else {}),
                **({"requestTags": True} if tagged.get("requestTags") else {}),
                **({"tagsIncluded": True} if tagged and not tagged["tagging"] and not through else {})}

    def tagging(self, resource_type: str) -> dict[str, list[dict]]:
        """What giving the type's tags needs, and taking them away."""
        entry = self.permissions[resource_type]
        tagging = entry.get("tagging", {})
        listed = tagging.get("permissions", []) if "property" in tagging else []
        api = self.api(resource_type)
        if api and listed:
            return {kind: [{**self.request(resource_type, kind, action, call), "apart": True}
                           for action in self.tagging_methods(api.actions[call], kind, listed,
                                                              entry["handlers"].get(UPDATE, []))]
                    for kind, call in (("tag", f"{api.namespace}:TagResource"),
                                       ("untag", f"{api.namespace}:UntagResource"))}
        found: dict[str, list[dict]] = {}
        for action in dict.fromkeys(self.tags[action.lower()] for action in listed if action.lower() in self.tags):
            kind = "untag" if action.split(":")[1].startswith(UNTAGGING) else "tag"
            found.setdefault(kind, []).append(self.request(resource_type, kind, action))
        return found

    def tagging_methods(self, action: str, kind: str, listed: list[str], update: list[str]) -> list[str]:
        """The method of the tagging call; where the schema gives the type's tagging others instead, any one of all."""
        if action in listed:
            return [action]
        others = [] if kind == "untag" else [each for each in listed if each.lower() in self.writes
                                             and not each.endswith(":DELETE")]
        return others + ([action] if action in update else [])

    def of(self, resource_type: str) -> tuple[dict[str, list[dict]], dict[str, str]]:
        """The needs of the type by operation, and why each operation without any has none."""
        entry = self.permissions.get(resource_type)
        if entry is None or not entry["handlers"]:
            return {}, {resource_type: "AWS publishes no permissions of its handlers"}
        found, unasked = {}, {}
        for operation in VERBS:
            misnamed = self.misnamed(resource_type, operation)
            if misnamed:
                unasked[f"{resource_type} {operation}"] = f"its handler lists {misnamed}, which is no IAM action"
                continue
            if operation == UPDATE and ASSUMES in entry["handlers"].get(operation, []):
                # Such as PeerRoleArn of a VPC peering connection: which of the changes that role makes is not listed.
                unasked[f"{resource_type} {operation}"] = "its handler may make the change as a role the template names"
                continue
            needed = self.needed(resource_type, operation) if operation in entry["handlers"] else None
            if needed:
                found[operation] = [self.request(resource_type, operation, action) for action in needed]
            elif needed is not None:
                unasked[f"{resource_type} {operation}"] = "its handler lists no action that changes something"
        return found | {kind: needs for kind, needs in self.tagging(resource_type).items() if needs}, unasked


def passes(action: str) -> bool:
    """Whether the action is there for what a request hands on, as iam:PassRole is, and changes nothing itself."""
    return action.split(":")[1].startswith("Pass")


def stem(name: str) -> str:
    """What a property is named after, without the form it has."""
    name = name.lower()
    return next((name.removesuffix(form) for form in FORMS if name.endswith(form)), name)


def named_after(variable: str) -> str:
    """The thing a request member, or a variable of an ARN, says the name, the ID, the ARN or the URL of."""
    return next((variable[:-len(kind)] for kind in ("Name", "Identifier", "Id", "Arn", "ARN", "Url", "UUID")
                 if variable.endswith(kind)), variable).lower()


def may_name(resource_type: str, member: str, variable: str) -> bool:
    """Whether the request member filling the variable may take the identifier of the type: not one named after something
    else, as the `AssociationId` of a call on an instance is."""
    for name in (member, variable):
        thing = singular(named_after(name.removesuffix("[]").rsplit(".", 1)[-1].removesuffix("s")))
        if thing not in ("", "resource", "id", "name", "arn"):
            return any(noun.endswith(thing) or thing.endswith(noun) for noun in nouns(resource_type))
    return True


def from_another(name: str, type_name: str) -> bool:
    """Whether the action of that name makes what the type is out of another resource."""
    verbs, rests = FROM_ANOTHER
    before, found, rest = name.lower().partition(type_name.lower())
    return bool(found) and (name.startswith(verbs) or before == "create" and rest.startswith(
        tuple(word.lower() for word in rests)))


def by_step(members: dict[str, str]) -> dict[str, str]:
    """The members, one inside a structure given by the property its last step names (`Configuration.ResourceArn`)."""
    steps = {member: member.rsplit(".", 1)[1] if member == variable and "." in member else variable
             for member, variable in members.items()}
    # Each of a list has its own: `Targets[].Arn` is no rule's `Arn`.
    return {member: step for member, step in steps.items() if "[]." not in member or step.lower() not in BARE}


def joins(action: str, type_name: str, operation: str) -> bool:
    """Whether the action does what a type named by what it joins is there for: AssociateWebACL a WebACLAssociation."""
    for noun, verbs in JOINING.items():
        verb, name = verbs[operation], action.split(":")[1]
        if type_name.endswith(noun) and name.startswith(verb) and name != verb:
            return type_name.removesuffix(noun).lower().endswith(name.removeprefix(verb).lower())
    return False


def build(calls: dict, permissions: dict, requests: dict, condition_keys: dict, levels: dict, tag_on_create: dict,
          authorized: dict, routes: dict, properties: dict[str, list[str]]) -> dict:
    types, left_out = {}, {f"provider {name}": "names its resource type by no constant" for name in calls["unread"]}
    for resource_type, entry in calls["types"].items():
        handlers = permissions["types"][resource_type]["handlers"]
        found = {}
        for operation in OPERATIONS:
            if operation not in entry["calls"]:
                continue
            made = request(operation, entry, handlers.get(operation, []), requests["operations"])
            if isinstance(made, str):
                left_out[f"{resource_type} {operation}"] = made
                continue
            read = conditions(condition_keys["members"].get(made["call"], {}), made["members"],
                              entry["properties"]) if operation == CREATE else {}
            optional = set(made["members"].values()) - set(entry["required"]) if operation == CREATE else set()
            found[operation] = {**made, **({"conditions": read} if read else {}),
                                **({"generated": sorted(optional)} if optional else {})}
        if found:
            types[resource_type] = {**({"client": entry["client"]} if "client" in entry else {}),
                                    "identifier": entry["identifier"], "operations": found}
    needs = Needs(permissions, levels, requests, condition_keys, tag_on_create, authorized, routes, properties)
    unasked: dict[str, str] = {}
    for resource_type in properties:
        found, none = needs.of(resource_type)
        unasked |= none
        if found:
            entry = types.setdefault(resource_type, {"identifier": permissions["types"][resource_type]["identifier"]})
            entry["needs"] = found
            granting = needs.granting(resource_type)
            if granting:
                entry["granting"] = granting
    return {
        "_source": {
            "generator": "tools/aws/regen_cfn_handler_requests.py",
            "sources": [str(path.relative_to(REPO_ROOT)) for path in (*SOURCES, SURFACE, INVENTORY)],
            "note": "make cfn-handler-requests-check checks the file against its sources, and "
                    "cfn-handler-requests-verify the calls and action levels against AWS.",
        },
        "types": dict(sorted(types.items())),
        "leftOut": dict(sorted(left_out.items())),
        "unasked": dict(sorted(unasked.items())),
    }


def provisioned_properties() -> dict[str, list[str]]:
    """The properties a request may set of each type Floci provisions, none for one AWS publishes no schema of."""
    surface = {}
    for line in SURFACE.read_text(encoding="utf-8").splitlines():
        if line and not line.startswith("#"):
            resource_type, _, settable = line.split("\t")[:3]
            surface[resource_type] = [name for name in settable.split(",") if name]
    return {resource_type: surface.get(resource_type, []) for resource_type in inventory_types(INVENTORY)}


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--check", action="store_true", help="offline: the table is what the vendored sources give")
    parser.add_argument("--output", type=Path, default=OUTPUT, help=argparse.SUPPRESS)
    args = parser.parse_args(argv)
    built = build(*(json.loads(path.read_text(encoding="utf-8")) for path in SOURCES), provisioned_properties())
    text = json.dumps(built, indent=2) + "\n"
    if args.check:
        if not args.output.exists() or args.output.read_text(encoding="utf-8") != text:
            print(f"error: {args.output.name} is not what its vendored sources give: run "
                  f"'make cfn-handler-requests-sync' and commit the result", file=sys.stderr)
            return 1
        print(f"{args.output.name} is what its vendored sources give ({len(built['types'])} resource types)")
        return 0
    args.output.write_text(text, encoding="utf-8")
    print(f"wrote {args.output.name} ({len(built['types'])} resource types, {len(built['leftOut'])} left out)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
