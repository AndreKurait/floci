#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/cfn-handler-requests.json, the requests CloudFormation's resource handlers make to
the services behind their resources, from vendored sources. Cloud Control API runs the same handlers.

- src/main/resources/aws/cfn-handler-permissions.json, the permissions a type's schema lists for each handler, with the
  type's primary identifier;
- tools/aws/sources/iam-action-levels.json, which of those actions change something (fetch_iam_action_levels.py);
- tools/aws/sources/cloudcontrol-handler-calls.json, the calls AWS's emulator says each handler makes, with the
  resource type's properties and primary identifier, and how it words a refused call
  (tools/aws/fetch_cloudcontrol_handler_calls.py);
- src/main/resources/aws/iam-request-resources.json, the members a request for the call names its resource by;
- src/main/resources/aws/request-condition-keys.json, the members a request for the call gives its condition keys by;
- src/main/resources/aws/iam-tag-on-create.json, what a request for the call needs for the tags it gives;
- src/main/resources/aws/iam-authorized-actions.json, the calls whose action is the HTTP method of their request, and
  the members of a request that name what it passes;
- src/main/resources/aws/rest-routes.json, that method, by the API the call is of;
- the request of each call in the pinned botocore (tools/aws/requirements.txt), whose members say what the call writes;
- src/test/resources/cloudformation/schema-surface.tsv, the properties of each provisioned type;
- src/test/resources/cloudformation/supported-resource-types.tsv, the types Floci provisions;
- src/main/resources/aws/cfn-property-types.json and tools/aws/sources/cfn-request-property-types.json, what each
  structure a property holds has.

The table answers two questions, each from what its sources can say:

    "<resource type>": {
      "client": "<the SDK client the handler relays a refusal of, where it relays one>",
      "account": {"client": "<the SDK client of the account it gives of a withheld call>", "status": <its status>},
      "identifier": ["<property>", ...],
      "operations": {"<create, read, update, delete or list>": {"call": "<service>:<Operation>",
                                                                "members": {"<request member>": "<property>"},
                                                                "conditions": {"<request member>": "<property>"},
                                                                "generated": ["<property>", ...]}},
      "needs": {"<create, update, delete, tag or untag>": [{"action": "<service>:<Action>",
                                                            "call": "<service>:<Operation>",
                                                            "members": {"<request member>": "<property>"},
                                                            "conditions": {"<request member>": "<property>"},
                                                            "changed": {"<request member>": "<property>"},
                                                            "kept": ["<request member>", ...],
                                                            "oneOf": "<what their condition keys start with>",
                                                            "added": {"<request member>": "<property>"},
                                                            "taken": {"<request member>": "<property>"},
                                                            "requestTags": true, "tagsIncluded": true,
                                                            "with": ["<property>", ...],
                                                            "without": ["<property>", ...],
                                                            "on": "<property>"}, ...]},
      "tags": "<pointer>",
      "secrets": ["<property>", ...],
      "writes": {"<service>:<Action>": ["<property>", ...]},
      "missing": {"<property>": <what a template without it says>},
      "removed": ["<property>", ...],
      "granting": {"<property>": {"<create, give or take>": [<a need>, ...]}},
      "beside": ["<property>", ...]
    }

Beside `types`, `assigned` has the properties of each type that name the resource in one of these requests and that its
service gives it, the schema's read-only ones. What a template has for one is not the resource's, so no request is
checked by it. One that a create's request has as a name of what it makes is not among them, since the resource gets
that name.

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
4. where a page says which properties make a create use another request, to that one for a create `with` one of them,
   and to those without for any other: a cluster with a `SnapshotIdentifier` needs RestoreDBClusterFromSnapshot;
5. or not at all: at least one of several is then needed, as an update's properties each take their own.

API Gateway's actions are the methods of its calls (`apigateway:POST`), so what one does is what the calls of the type's
own API with that method do: an update needs one of those of the calls that update the type.

`tag` are the actions the schema gives the type's tagging that give a tag, any one of which a create with tags needs
beside its own, on another resource where it is `apart`, and an update that adds or changes one: a create handler
"MUST NOT return SUCCESS until it has applied all properties included in the create request"
(https://docs.aws.amazon.com/cloudformation-cli/latest/userguide/resource-type-test-contract.html). `untag` are those
that take one away: an update that does that needs one of those too, or one of `tag` where there is none, as Route 53
gives and takes tags by one action. The request of a create with `requestTags` has the condition keys
`aws:RequestTag/<key>`, and one with `tagsIncluded` takes the tags with no action of their own that the Service
Reference names, so none is asked for them. `tags` is where the tags are of a type whose schema doesn't say it, as a
schema would; what gives them is then among what its create and update handlers list.

`writes` are the properties each of an update's actions writes, where the handler lists several and AWS says which: an
update of the property then needs one of those, and any other of the handler's is no good for it. An action writes a
property where the request of the call it authorizes has a member of the property's name, at its top or in the structure
that holds the type's or its options (`pipeline`, of UpdatePipeline), also for what to add to it or to take from it
(`AddSubnetIds`), or where the call is named after the property (PutRuntimeManagementConfig, of RuntimeManagementConfig,
and DisableHttpEndpoint, of EnableHttpEndpoint). Names are compared without the type's, the form they have and how they
name a thing. A member of a call that starts or ends something of its own is of that, as StartPipelineExecution has the
`variables` of a run, and one of a call that does anything else but an update counts only beside an update's
(ResizeCluster has the `NodeType`). A call says nothing that makes the type, as CreateTable has the members of
UpdateTable and changes no table there is, or that is named after another type of the service, as ModifyDBInstance is
for a DBCluster. Beside a known one, an update also counts whose name goes on after the property's
(UpdateBucketMetadataJournalTableConfiguration, of MetadataConfiguration) and that tells of no other.

A property no action is known to write is in none, and any one of the update's actions will do for it, as nothing that
AWS allows may be refused.

An action that only takes something away (DisableKey, beside EnableKey) gives the property no value, so it is not among
those that write it but in `takes` or `drops`, in the same form. An update that takes the property away needs any one of
all. One that drops an entry of a list needs one of the `drops`, as giving another leaves that entry, or where another
action puts the list as a whole, and the taking one is in `takes`, any one of all.

`missing` is the default an AWS page gives a property that a page of `PAGES` gives two actions, where it is not that of
the taking one: a key without `Enabled` is enabled, so to take `Enabled: false` away gives it. Or the default of one that
a create has no member for, where the resource is made otherwise: an attachment without `DeleteOnTermination` is made
with it on, which AttachNetworkInterface does not do.

`removed` are the properties that only an action of `takes` or `drops`, or the `take` of `granting`, takes away when the
template has them no more, and none that writes them. The handler AWS published says so (`REMOVED`), or each request
that writes the property has to have a value for it and Floci takes it away (`VALUED`). An action the handler lists does
not say so: that of a Redshift cluster lists DeleteResourcePolicy and leaves the policy where the template has none.

`creating` are the properties the request of a create does not take, though it has members for others, with the action
its handler lists that is named after each, as `needs` has them: ECR's CreateRepository takes no lifecycle policy, so a
repository with one needs PutLifecyclePolicy too.

`granting` are the properties that say who may use the resource, where any one of an update's actions is not as good as
another. Such a property needs the action the Service Reference says manages permissions and that is named after it, or
after the type and it (PutBackupVaultAccessPolicy, of a BackupVault's AccessPolicy), or that an AWS page gives it
(`PAGES`): `create` for a create with it, `give` for an update that sets it and `take` for one that takes it away, which
is the giving one where the handler lists none to take it with. A create with the value `unless` does not need it, and
one with `apart` needs it on another resource than the type's, or than the one the create itself is checked on, so on
which one is not known but by its `members`. An action a type has for a property named otherwise stays one of the
update's.

`beside` are those of `granting` that an update's own request gives, which the Service Reference says needs the action of
the property too: UpdateRepositoryCreationTemplate lists `ecr:SetRepositoryPolicy`, and `apigateway:UpdateRestApiPolicy`
is "an additional authorization control" of UpdateRestApi. A change of one needs that action beside one that `writes` it,
as no other request is there to change it with. Any other has a request of its own, and needs its action alone.

A part of a property may have actions of its own: `StreamSpecification/ResourcePolicy` is the policy in the
specification, and `Replicas[Region]/ResourcePolicy` that of each replica, which its `Region` tells from the others. A
change of nothing else of the property needs those alone.

A handler with no published permissions, or listing no writing action, needs none that AWS says: `unasked` says why for
each.

A member is given by the property of its own name, or else by the property named as the ARN variable the member fills
(`BucketName`, which S3's `Bucket` fills), or by the one named as the thing the member says the name, the ID, the ARN
or the URL of (`Queues`, for `QueueUrl`), letter case aside. The type's own `Name`, `Id` or `Arn` also gives the member
or the variable named after the type (`StreamName`, of a Stream). A create reads every property. Any other operation
has the resource's identifier alone, so it reads the properties of the primary identifier; where that is one property
and the request names its resource by one member, the one gives the other (`SecretId`, by `Id`). A need's request leaves
out a member no property gives, and an update's reads the type's other properties too, a delete's those named as the
member (`BackupPlanId`, of a BackupSelection), which a stack may hold of the resource. An identifier that is an ID also
gives the IDs a request lists whatever they are of (`Resources`, of `CreateTags`). A create's or an update's member
inside a structure is before all of these given where the property's schema has it at its own place, letter case aside:
`modelSource.copyFrom`, by `ModelSource/CopyFrom`, one of each structure of a list
(`computeEnvironmentOrder[].computeEnvironment`, by `ComputeEnvironmentOrder[]/ComputeEnvironment`) or of a map
(`actions{}.actionId`, by `Actions{}/ActionId`) for every entry the template has. Of two properties that a page says
give one member, in `DatabaseInput/Name|DatabaseName`, the first that has a value does. What says beside a name which
resource it is of is given by the property of its own name too: the `Type` of a load balancer, whose ARN has it, the
`OwnerAccount` of a snapshot and the `CatalogId` of a table. A create's or an update's member inside a structure that
none of these gives is given by names for the same thing: the structure may be the type itself or its options
(`webhook.targetPipeline`, by the `TargetPipeline` of a Webhook) or the thing one property is (`SchemaId.SchemaName`, by
`Schema/SchemaName`), and a member in one may leave out its structure's name (`RegistryId.RegistryName`, by
`Registry/Name`) or name what an identifier is of (`crossRegionConfig.guardrailProfileIdentifier`, by
`CrossRegionConfig/GuardrailProfileArn`).

`added` and `taken` are the members of an update's request that name what it adds to a property and what it takes away:
the entries of a list (`AddSubnetIds[]` and `RemoveSubnetIds[]`, by `SubnetIds`), and what a property names that the
request is there to write (`writes`, `takes`, `drops` and `granting` below), the member of its name in a structure
(`SendingPoolName`, by `DeliveryOptions/SendingPoolName`), or the one of each entry of a list, for a request of its own:
the `VolumeId` of an AttachVolume, by `Volumes[]/VolumeId`, and the `permissionArn` of an
AssociateResourceSharePermission, by `PermissionArns`. Where two of its properties have one, neither is taken. The
request of a create for a property that the one making the resource does not take (`creating`) has its `added` too.

`conditions` are the other members of a create that condition keys read (`Scheme`, by `elasticloadbalancing:Scheme`),
and those naming the source a key's value is taken from where its member is left out (`SourceDBInstanceIdentifier`, of
a read replica), and the one whose presence is a key's value (`kubeApiServerConfig`, by `eks:kubeApiServerConfig`), each a
member of the SDK's input given by the property of its own name, a list as `AlarmActions[]`. One inside a
structure is given where the property's schema has it by its own name, letter case aside, at its own place:
`accessConfig.authenticationMode`, by `AccessConfig/AuthenticationMode`. A list of structures is given as a whole where
its members are named as the request's, as `SubnetMappings`, each with its `SubnetId`, and else entry by entry:
`containerDefinitions[].privileged`, by `ContainerDefinitions[]/Privileged`. An entry of a map is given by the one of its
key: `logConfiguration.options.awslogs-group`, by `LogConfiguration/Options/awslogs-group`. A key of a field of a JSON
document is given the document, which the request sends as text: `EventPattern#`, by `EventPattern`. Any other key is not
given, since no source says what the handler sends.
An update's are those a key on what its resource is associated with reads (`associatedKeys`), as they associate it with
another: `FunctionName`, of the UpdateEventSourceMapping of an EventSourceMapping, by `lambda:FunctionArn`,
and, as those of a create do, the ones that name what the request passes, which is in a structure it sends whole: the
connection that `TableInput.ViewDefinition` names, by glue:PassConnection of an UpdateTable. The others
its keys read are in `changed`, in the same form: no source says whether a handler sends a property that the update
leaves as it is, so its request is known to have the member only where the property changes. A structure that a key reads
several members of together is given whole there: `LaunchTemplate`, by `autoscaling:LaunchTemplateVersionSpecified`.
Those of them in `kept` the SDK's model requires of a request that changes more than their property: it has them with the
value the resource has too, as the `ResourceTypes` of an UpdateLink that changes the configuration of a Link.
`secrets` are the properties giving those members that the SDK's model marks as sensitive (`Token`, of a
SourceCredential), or of which a key reads only whether the request has one (`AuthToken`, of a ReplicationGroup): their
values are not to be kept anywhere.
Where no property gives a create's and the key has the type's own service as one of its
values (`keyValues`), that is its value (`fixed`): the `Engine` of the DocDB and Neptune types, by `rds:DatabaseEngine`.

`generated` are the properties naming what a create makes that its schema does not require: one a request leaves out is
given a generated name.

`members` is empty for a call the Service Reference gives no resource type, which is checked on `*`: a listing's call
mostly. A listing's members are read as any other operation's but a create's, from the properties of the primary
identifier its request's resource model gives (`logGroupName`, by `LogGroupName`).

`refusals` is how AWS's emulator words a refused handler call, as the handler calls source has it.

Run from anywhere in the repo:
    python3 tools/aws/regen_cfn_handler_requests.py            # rewrite the table from the vendored sources
    python3 tools/aws/regen_cfn_handler_requests.py --check    # offline: the table is what they give
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from collections import Counter
from collections.abc import Callable, Collection
from pathlib import Path

import json_rows
from regen_cfn_property_types import OUTPUT as PROPERTY_TYPES, REQUEST_OUTPUT as REQUEST_PROPERTY_TYPES
from regen_cfn_schema_surface import INVENTORY, OUTPUT as SURFACE, inventory_types
from regen_partitions import resolve_botocore_data, service_model
from regen_query_services import latest_version, load_model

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
LISTED = "[]"
# A step into each entry of a list or a map, with where its shape names what the entries are.
ENTRIES = {"*": ("list", "member"), "{}": ("map", "value")}
# An entry of a list at the path of a condition key, which one of its members tells from the others: `.*(name)`.
ENTRY = re.compile(r"\.\*\((\w+)\)")
# The value a patch operation gives the member at the path it names, with `/*` after the one of a list.
PATCHED = re.compile(r"\w+\[path=/(?P<path>[^]*]+?)(?:/\*)?]\.value$")
ASSUMES = "sts:AssumeRole"

# What the name of an action starts with that does each operation to the thing the rest of the name is.
VERBS = {
    CREATE: ("Create", "Register", "Request", "Run", "Start", "Put", "Allocate", "Associate", "Attach", "Import",
             "Publish", "Authorize", "Add", "Set", "Enable", "Issue", "Subscribe", "Generate"),
    UPDATE: ("Update", "Modify", "Put", "Set", "Replace", "Reimport"),
    DELETE: ("Delete", "Deregister", "Terminate", "Release", "Disassociate", "Detach", "Remove", "Revoke", "Disable",
             "Unsubscribe"),
}
# Those that make the thing, or end it, where a type's actions do more to it (`StartInstances` beside `RunInstances`).
MAKERS = {
    CREATE: ("Create", "Import", "Run", "Register", "Allocate", "Issue", "Request", "Generate"),
    DELETE: ("Delete", "Terminate", "Release", "Deregister", "Remove"),
}
# What the name of an action starts with, or has after the type, that makes the thing out of another one instead.
FROM_ANOTHER = ("Restore", "Import", "Copy"), ("From", "ReadReplica")
# What the name of a tagging action starts with that takes tags away.
# The properties a template gives a type its tags in, with where the tags are, as a schema's `tagProperty` says it.
TAGS = {"Tags": "/properties/Tags", "TagSpecifications": "/properties/TagSpecifications/*/Tags"}
UNTAGGING = ("Untag", "Remove", "Delete")
# What the name of an action starts with that manages permissions, before what it says them with: giving and taking.
GIVING, TAKING = ("Put", "Set", "Update", "Modify", "Configure", "Apply"), ("Delete", "Remove", "Stop")
# What a property may be named after that, for the form it has: `RepositoryPolicyText`, for SetRepositoryPolicy.
FORMS = ("document", "text", "configuration")
# What the names of a property and of the member that writes it may end with for their form, as S3DestinationUpdate does
# for an S3DestinationConfiguration, or for how they name a thing, as VpcSecurityGroupIds does for VPCSecurityGroups.
KINDS, NAMING = (*FORMS, "config", "info", "input", "update", "specification", "enabled"), ("arn", "id")
# What the name of a call starts with that starts or ends something of its own, whose request says how.
OF_ITS_OWN = ("Create", "Start", "Enable", "Delete", "Remove", "Disable", "Stop")
# What the name of an action starts with that gives a resource something, and that of the one which takes it away again.
OPPOSITES = {"Associate": "Disassociate", "BatchAssociate": "BatchDisassociate", "Attach": "Detach",
             "Assign": "Unassign", "Add": "Remove", "Register": "Deregister", "Enable": "Disable",
             "Monitor": "Unmonitor", "Put": "Delete"}
# What the name of an action starts with that writes what its request has beside the resource.
WRITING = (*OPPOSITES, "Increase", "Decrease")
# What the name of an action starts with that only takes away, where another writes the same property.
LOSING = (*dict.fromkeys((*TAKING, *VERBS[DELETE], *OPPOSITES.values(), "Reset")),)
# What everything has, whatever it is.
BARE = ("arn", "id", "name")
# What joins two things, which a type names by the noun and an action by the verb.
JOINING = {"Association": {CREATE: "Associate", DELETE: "Disassociate"},
           "Attachment": {CREATE: "Attach", DELETE: "Detach"}}
# What else a handler that lists it may make instead of the request named after the type, where no page says which.
EITHER = {("AWS::Lambda::ResourcePolicy", DELETE): ("lambda:RemovePermission",),
          ("AWS::IoT::Certificate", CREATE): ("iot:RegisterCertificateWithoutCA",),
          ("AWS::IoT::ThingGroup", CREATE): ("iot:CreateDynamicThingGroup",),
          ("AWS::IoT::ThingGroup", DELETE): ("iot:DeleteDynamicThingGroup",)}
# What an AWS page says of a type's needs that no source above does. `alone`: the one property naming what the action is
# asked for on, where the page's policies name none of the request's others. `open`: the members of the request that
# name something else than the property they are named as. `instead`: the actions of other services any one of which is
# needed instead of the type's own, each on the resource the property `on` gives, of that service. `members`: the
# property giving a request member where the two are named apart. `needs`: the one action the page says is needed, but
# for those of `with`, which takes a property away too. `names`: the action a listed name that is none stands for.
# `covers`: the properties it gives with no action of their own. `own`: the actions of a property that says who may
# use the resource, where the two are named apart, and `unless` the value of one that a create gives without it.
# `with`: the properties of which a create has one when it makes this request, and `without` those of which it has
# none then; for an update, those of which the resource has one before. `elsewhere`: the properties whose action is
# needed on another resource than the type's, with the members that name it. `writes`: the actions of an update of
# which any one writes a property where no request says so, none where a part of it decides or the stack asks for the
# one it makes. `reads`: the property giving a member of the request that a condition key reads, where the two are
# named apart, for `Subscription[]/Protocol` in the request of each entry and for `VPCs[0]/VPCId` of the first alone.
# `call`: the request of the `own` actions, where these are the method of a request on another type of the API.
STORED_QUERY = {
    # "QueryName": "The name of the query."
    "page": "https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-config-storedquery.html",
    "members": {"StoredQuery.QueryName": "QueryName"}}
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
# "Creates a snapshot copy configuration that lets you copy snapshots to another Amazon Web Services Region.",
# "Updates a snapshot copy configuration.", "Deletes a snapshot copy configuration."
SERVERLESS_NAMESPACE = NAMESPACE_POLICY | {"writes": {"SnapshotCopyConfigurations": (
    "redshift-serverless:CreateSnapshotCopyConfiguration", "redshift-serverless:UpdateSnapshotCopyConfiguration",
    "redshift-serverless:DeleteSnapshotCopyConfiguration")}}
# "You can add or remove rules from your security groups using AuthorizeSecurityGroupIngress,
# AuthorizeSecurityGroupEgress, RevokeSecurityGroupIngress, and RevokeSecurityGroupEgress": CreateSecurityGroup takes
# none. One that a create is given for outbound traffic may be the one every group has.
GROUP_RULES = "https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_CreateSecurityGroup.html"
INBOUND = {"SecurityGroupIngress": ("ec2:AuthorizeSecurityGroupIngress", "ec2:RevokeSecurityGroupIngress")}
OUTBOUND = {"SecurityGroupEgress": ("ec2:AuthorizeSecurityGroupEgress", "ec2:RevokeSecurityGroupEgress")}
TEMPLATE = "https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-{}.html"
# "Restore from snapshot": "specify the SnapshotIdentifier property without [...] SourceDBClusterIdentifier".
# "Point-in-time recovery": "include the SourceDBClusterIdentifier property or SourceDbClusterResourceId property".
RESTORED_CLUSTER = {"with": {"rds:RestoreDBClusterFromSnapshot": ("SnapshotIdentifier",),
                             "rds:RestoreDBClusterToPointInTime": ("SourceDBClusterIdentifier",)}}
# A DocumentDB or Neptune cluster with both is made from the snapshot.
SNAPSHOT_FIRST = {"without": {"rds:RestoreDBClusterToPointInTime": ("SnapshotIdentifier",)}}
INSTANCE_IN_TIME = ("RestoreTime", "UseLatestRestorableTime", "SourceDbiResourceId",
                    "SourceDBInstanceAutomatedBackupsArn")
ADDRESS = {"page": "https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-ec2-eip.html"}
GATEWAY = {
    # "Attaches an internet gateway, or a virtual private gateway to a VPC, enabling connectivity between the internet
    # and the VPC", "You must specify either InternetGatewayId or VpnGatewayId, but not both."
    "page": "https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/"
            "aws-resource-ec2-vpcgatewayattachment.html",
    "own": {"InternetGatewayId": ("ec2:AttachInternetGateway", "ec2:DetachInternetGateway"),
            "VpnGatewayId": ("ec2:AttachVpnGateway", "ec2:DetachVpnGateway")}}
# "AssociationId": "The ID of the route table association", an attribute of the type: its identifier is the gateway.
GATEWAY_ROUTE_TABLE = {
    "page": "https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/"
            "aws-resource-ec2-gatewayroutetableassociation.html",
    "members": {"AssociationId": "AssociationId"}}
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
STAGE_LOGS = {
    # "Specifies settings for logging access in this stage", which UpdateStage takes and CreateStage does not.
    "page": TEMPLATE.format("apigateway-stage"), "own": {"AccessLogSetting": ("apigateway:PATCH",)},
    "reads": {"patchOperations[path=/accessLogSettings/destinationArn].value": "AccessLogSetting/DestinationArn",
              "patchOperations[path=/accessLogSettings/format].value": "AccessLogSetting/Format"}}
API_DOCUMENT = ("Body", "BodyS3Location")
HTTP_API = {
    # "To import an HTTP API, you must specify a Body or BodyS3Location": ImportApi, a PUT, takes one, CreateApi none.
    "page": TEMPLATE.format("apigatewayv2-api"),
    "with": {"apigateway:PUT": API_DOCUMENT}, "without": {"apigateway:POST": API_DOCUMENT}}
WAF_ACCESS = "https://docs.aws.amazon.com/waf/latest/developerguide/security_iam_service-with-iam.html"
INSTANCE_ATTRIBUTES = {
    # "Groups": "Replaces the security groups of the instance with the specified security groups."; "SourceDestCheck":
    # "Enable or disable source/destination checks"; "UserData": "Changes the instance's user data to the specified
    # value."
    "page": "https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_ModifyInstanceAttribute.html",
    "members": {"Groups[]": "SecurityGroupIds"},
    "own": {name: ("ec2:ModifyInstanceAttribute",) for name in ("SecurityGroupIds", "SourceDestCheck", "UserData")},
    # "Changes the instance's kernel to the specified value.", "Changes the instance's RAM disk to the specified value.";
    # ModifyInstanceMetadataOptions and ModifyPrivateDnsNameOptions take what the instance has in a structure as members
    # of their own.
    "reads": {"Kernel.Value": "KernelId", "Ramdisk.Value": "RamdiskId",
              **{name: f"MetadataOptions/{name}" for name in (
                  "HttpEndpoint", "HttpProtocolIpv6", "HttpPutResponseHopLimit", "HttpTokens", "InstanceMetadataTags")},
              **{name: f"PrivateDnsNameOptions/{name}" for name in (
                  "EnableResourceNameDnsAAAARecord", "EnableResourceNameDnsARecord")},
              "PrivateDnsHostnameType": "PrivateDnsNameOptions/HostnameType"}}
# "You can specify only one attribute at a time." of an instance and a network interface, "You can only modify one
# attribute at a time." of a subnet, and of a VPC "Use separate requests for each attribute.", each on its call's page:
# https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_ModifySubnetAttribute.html. The condition key of an
# attribute is this and its name.
ONE_ATTRIBUTE = {f"ec2:Modify{of}Attribute": "ec2:Attribute/" for of in (
    "Instance", "NetworkInterface", "Subnet", "Vpc")}
INTERFACE_ATTRIBUTES = {
    # "Groups": "Changes the security groups for the network interface."
    "page": "https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_ModifyNetworkInterfaceAttribute.html",
    "members": {"Groups[]": "GroupSet"},
    "own": {name: ("ec2:ModifyNetworkInterfaceAttribute",) for name in ("GroupSet", "SourceDestCheck")},
    # "The public hostname type", which ModifyPublicIpDnsNameOptions takes under a shorter name.
    "reads": {"HostnameType": "PublicIpDnsHostnameTypeSpecification"}}
SUBNET_ATTRIBUTES = {
    # "MapPublicIpOnLaunch": "Specify true to indicate that network interfaces attached to instances created in the
    # specified subnet should be assigned a public IPv4 address." CreateSubnet has no such member.
    "page": "https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_ModifySubnetAttribute.html",
    "own": {"MapPublicIpOnLaunch": ("ec2:ModifySubnetAttribute",)}, "unless": {"MapPublicIpOnLaunch": "false"},
    # The type of hostname and the records for it that the subnet's PrivateDnsNameOptionsOnLaunch has.
    "reads": {**{f"{name}OnLaunch.Value": f"PrivateDnsNameOptionsOnLaunch/{name}" for name in (
                  "EnableResourceNameDnsAAAARecord", "EnableResourceNameDnsARecord")},
              "PrivateDnsHostnameTypeOnLaunch": "PrivateDnsNameOptionsOnLaunch/HostnameType"}}
ORGANIZATION_POLICY = "https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/" \
                      "aws-resource-organizations-policy.html"
TRANSIT_GATEWAY_ATTACHMENT = {
    # "Id": "The ID of the attachment", which "TransitGatewayAttachmentId" is in the requests on it.
    "page": "https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/"
            "aws-resource-ec2-transitgatewayvpcattachment.html",
    "members": {"TransitGatewayAttachmentId": "Id"}}
AGENT_CORE = "https://docs.aws.amazon.com/bedrock-agentcore-control/latest/APIReference/API_{}.html"
RUNTIME = AGENT_CORE.format("{}AgentRuntime")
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
REFERENCE = "https://docs.aws.amazon.com/service-authorization/latest/reference/list_{}.html"
MONITOR_POLICY = {"page": REFERENCE.format("rum"),
                  "own": {"ResourcePolicy": ("rum:PutResourcePolicy", "rum:DeleteResourcePolicy")}}
# "add an access policy to the backup vault" and "delete backup vault access policy", "add an SNS topic to the backup
# vault" and "remove the notifications from a backup vault": the actions of any vault.
AIR_GAPPED_VAULT = {
    "page": REFERENCE.format("backup"),
    "own": {"AccessPolicy": ("backup:PutBackupVaultAccessPolicy", "backup:DeleteBackupVaultAccessPolicy"),
            "Notifications": ("backup:PutBackupVaultNotifications", "backup:DeleteBackupVaultNotifications")}}

# "Attaches a resource-based policy to an Amazon Web Services Payment Cryptography key", "Removes the resource-based
# policy attached to an Amazon Web Services Payment Cryptography key": CreateKey takes none.
PAYMENT_KEY = {
    "page": "https://docs.aws.amazon.com/payment-cryptography/latest/APIReference/API_PutResourcePolicy.html",
    "own": {"Policy": ("payment-cryptography:PutResourcePolicy", "payment-cryptography:DeleteResourcePolicy")}}


def reference(service: str, writes: dict[str, tuple[str, ...]] | None = None, **own: tuple[str, ...]) -> dict:
    """What the Service Authorization Reference says each action of the properties does: "Grants permission to ..."."""
    return {"page": REFERENCE.format(service), "own": own, "writes": writes or {}}


def published(service: str, commit: str, path: str, *properties: str) -> dict:
    """The properties that a handler AWS published takes away by a request of its own, and where its code does."""
    repository = f"https://github.com/aws-cloudformation/aws-cloudformation-resource-providers-{service}"
    return {"page": f"{repository}/blob/{commit}/{path}", "properties": properties}


def by(action: str, *properties: str) -> dict[str, tuple[str, ...]]:
    """The properties, each written by the action."""
    return {name: (action,) for name in properties}


# "add an SSH public key to a user", "delete an SSH public key from a user". Who has the key logs in as the user.
KEYS = reference("transfer", SshPublicKeys=("transfer:ImportSshPublicKey", "transfer:DeleteSshPublicKey"))
# "create an ActiveMQ user", "update the information for an ActiveMQ user", "delete an ActiveMQ user".
MQ_USERS = reference("mq", Users=("mq:CreateUser", "mq:UpdateUser", "mq:DeleteUser"))
ROTATED_AT_ONCE = {"RotateImmediately": "RotateImmediatelyOnUpdate"}
# "change the public visibility of a project and its builds". A create without it is private. No other request takes the
# role that reads the logs and artifacts of a public one.
VISIBILITY = reference("codebuild", **dict.fromkeys(
    ("ResourceAccessRole", "Visibility"), ("codebuild:UpdateProjectVisibility",))) | {
    # "Specifies the visibility of the project's builds", in the template and in the request.
    "reads": {"projectVisibility": "Visibility"}}
# "Specifies the type of build this webhook will trigger", "configuration information about the scope for a webhook", in
# the template and in the request. No property says who makes the webhook, as manualCreation does.
WEBHOOK = {"buildType": "Triggers/BuildType"} | {
    f"scopeConfiguration.{name.lower()}": f"Triggers/ScopeConfiguration/{name}" for name in ("Domain", "Name", "Scope")}
# "create webhook", "update the webhook", "delete webhook". Triggers that turn Webhook off count as giving one.
PROJECT = reference("codebuild", **VISIBILITY["own"], Triggers=(
    "codebuild:CreateWebhook", "codebuild:UpdateWebhook", "codebuild:DeleteWebhook")) | {
        "reads": VISIBILITY["reads"] | WEBHOOK,
        # "Updates the webhook associated with an AWS CodeBuild build project.", which has none before its first.
        "with": {"codebuild:UpdateWebhook": ("Triggers/Webhook",)}}
# "update an environment for an App", "set environment variables for an environment of an App", "delete environment
# variables for an environment of an App". Of each of its two environments CreateApp takes the role, the network and the
# backend: the model's DefaultEnvironmentConfiguration has no other members but the type.
TAKEN_WITH_APP = ("Backend", "EnvironmentRoleArn", "EnvironmentRolePermissionMode", "NetworkConfig")
GIVEN_AFTER = ("GradualRolloutConfig", "SourceConfig", "WafLogConfigs", "Web")
APP_ENVIRONMENTS = ("PreviewEnvironment", "ProductionEnvironment")


def in_environments(settings: tuple[str, ...], *variables: str) -> dict[str, tuple[str, ...]]:
    """What writes each part of an app's two environments."""
    parts = dict.fromkeys(settings, ("amplifygen3:UpdateEnvironment",)) | {"EnvironmentVariables": variables}
    return {f"{held}/{part}": actions for held in APP_ENVIRONMENTS for part, actions in parts.items()}


# "associate an additional Amazon VPC with a private hosted zone", "disassociate an Amazon Virtual Private Cloud from
# a Route 53 private hosted zone", "create a configuration for DNS query logging", "delete [one]", "update the comment
# for a specified hosted zone", "update the tier for a specified hosted zone". CreateHostedZone takes the first VPC.
ZONE_LOGGING = {"QueryLoggingConfig": ("route53:CreateQueryLoggingConfig", "route53:DeleteQueryLoggingConfig")}
ZONE = reference("route53", by("route53:UpdateHostedZoneComment", "HostedZoneConfig")
                 | by("route53:UpdateHostedZoneTier", "HostedZoneConfig/HostedZoneTier"), VPCs=(
    "route53:AssociateVPCWithHostedZone", "route53:DisassociateVPCFromHostedZone"), **ZONE_LOGGING) | {
        # "If you don't want to specify a comment or a service tier, omit the HostedZoneConfig element".
        "missing": {"HostedZoneConfig": {}}}
# "modify the attributes of the specified load balancer", "modify the capacity reservation for a load balancer",
# "associate the specified security groups with the specified load balancer": CreateLoadBalancer takes the groups, and
# nothing else of these.
BALANCER = reference("elb-v2", LoadBalancerAttributes=("elasticloadbalancing:ModifyLoadBalancerAttributes",),
                     MinimumLoadBalancerCapacity=("elasticloadbalancing:ModifyCapacityReservation",),
                     EnforceSecurityGroupInboundRulesOnPrivateLinkTraffic=("elasticloadbalancing:SetSecurityGroups",))
# "register the specified targets with the specified target group", "deregister [them]", "modify the specified
# attributes".
TARGETS = reference("elb-v2", Targets=("elasticloadbalancing:RegisterTargets",
                                       "elasticloadbalancing:DeregisterTargets"),
                    TargetGroupAttributes=("elasticloadbalancing:ModifyTargetGroupAttributes",))
# "modify the attributes of the specified listener", "set the priorities of the specified rules".
LISTENER = reference("elb-v2", ListenerAttributes=("elasticloadbalancing:ModifyListenerAttributes",))
RULE = reference("elb-v2", Priority=("elasticloadbalancing:SetRulePriorities",))
# "associate one or more security groups with your load balancer", "create one or more listeners", "delete the
# specified listeners", "add the specified instances to the specified load balancer", "deregister [them]", "add one or
# more subnets", "remove the specified subnets", "specify the health check settings", "modify the attributes of the
# specified load balancer".
CLASSIC_PARTS = {"Instances": ("elasticloadbalancing:RegisterInstancesWithLoadBalancer",
                               "elasticloadbalancing:DeregisterInstancesFromLoadBalancer"),
                 "HealthCheck": ("elasticloadbalancing:ConfigureHealthCheck",)}
CLASSIC_ATTRIBUTES = by("elasticloadbalancing:ModifyLoadBalancerAttributes", "AccessLoggingPolicy",
                        "ConnectionDrainingPolicy", "ConnectionSettings", "CrossZone")
CLASSIC = reference(
    "elb", CLASSIC_ATTRIBUTES,
    SecurityGroups=("elasticloadbalancing:ApplySecurityGroupsToLoadBalancer",),
    Listeners=("elasticloadbalancing:CreateLoadBalancerListeners", "elasticloadbalancing:DeleteLoadBalancerListeners"),
    Subnets=("elasticloadbalancing:AttachLoadBalancerToSubnets", "elasticloadbalancing:DetachLoadBalancerFromSubnets"),
    AvailabilityZones=("elasticloadbalancing:EnableAvailabilityZonesForLoadBalancer",
                       "elasticloadbalancing:DisableAvailabilityZonesForLoadBalancer"),
    **CLASSIC_PARTS)
# "enable server-side encryption (SSE) for the delivery stream"; StopDeliveryStreamEncryption is its opposite.
STREAM_KEY = reference("firehose", DeliveryStreamEncryptionConfigurationInput=(
    "firehose:StartDeliveryStreamEncryption", "firehose:StopDeliveryStreamEncryption"))
# "create or update the policy schema in the specified policy store".
SCHEMA = reference("verifiedpermissions", Schema=("verifiedpermissions:PutSchema",))
# "create and update event selectors for a trail", "create and update CloudTrail Insights selectors", "create and update
# event configurations for a trail or an event data store".
SELECTORS = reference("cloudtrail", **by("cloudtrail:PutEventSelectors", "EventSelectors", "AdvancedEventSelectors"),
                      InsightSelectors=("cloudtrail:PutInsightSelectors",),
                      AggregationConfigurations=("cloudtrail:PutEventConfiguration",))
# "attach one or more target groups", "one or more load balancers", "one or more traffic sources", which may be
# either. "configure an Auto Scaling group to send notifications", "enable monitoring of the specified metrics",
# "create or update a lifecycle hook".
GROUP_PARTS = {"MetricsCollection": ("autoscaling:EnableMetricsCollection", "autoscaling:DisableMetricsCollection"),
               "NotificationConfigurations": ("autoscaling:PutNotificationConfiguration",
                                              "autoscaling:DeleteNotificationConfiguration")}
GROUP = reference("autoscaling", **{
    "TargetGroupARNs": ("autoscaling:AttachLoadBalancerTargetGroups", "autoscaling:AttachTrafficSources",
                        "autoscaling:DetachLoadBalancerTargetGroups", "autoscaling:DetachTrafficSources"),
    "LoadBalancerNames": ("autoscaling:AttachLoadBalancers", "autoscaling:AttachTrafficSources",
                          "autoscaling:DetachLoadBalancers", "autoscaling:DetachTrafficSources"),
    "TrafficSources": ("autoscaling:AttachTrafficSources", "autoscaling:DetachTrafficSources"),
    "LifecycleHookSpecificationList": ("autoscaling:PutLifecycleHook", "autoscaling:DeleteLifecycleHook"),
    **GROUP_PARTS})
# "create or update the managed scaling policy associated with a cluster", "[...] auto-termination policy", "remove
# [it]".
CLUSTER_POLICIES = reference(
    "emr", ManagedScalingPolicy=("elasticmapreduce:PutManagedScalingPolicy",
                                 "elasticmapreduce:RemoveManagedScalingPolicy"),
    AutoTerminationPolicy=("elasticmapreduce:PutAutoTerminationPolicy",
                           "elasticmapreduce:RemoveAutoTerminationPolicy"))
# "create or update an automatic scaling policy for a core instance group or task instance group", "remove [it]".
GROUP_POLICY = reference("emr", AutoScalingPolicy=("elasticmapreduce:PutAutoScalingPolicy",
                                                   "elasticmapreduce:RemoveAutoScalingPolicy"))
# "add an external connection to a repository", "disassociate an external connection from a repository".
REPOSITORY = REPOSITORY_POLICY | {"own": REPOSITORY_POLICY["own"] | {"ExternalConnections": (
    "codeartifact:AssociateExternalConnection", "codeartifact:DisassociateExternalConnection")}}
# "modify the package origin configuration of a package group".
ORIGINS = reference("codeartifact", OriginConfiguration=("codeartifact:UpdatePackageGroupOriginConfiguration",))
# "create an archive rule for the specified analyzer", "modify an archive rule", "delete archive rules". It hides
# findings.
ARCHIVE = reference("accessanalyzer", ArchiveRules=(
    "access-analyzer:CreateArchiveRule", "access-analyzer:UpdateArchiveRule", "access-analyzer:DeleteArchiveRule"))
# "associate a specified IP address with a Resolver endpoint", "remove a specified IP address from [one]".
ADDRESSES = reference("route53resolver", IpAddresses=("route53resolver:AssociateResolverEndpointIpAddress",
                                                      "route53resolver:DisassociateResolverEndpointIpAddress"))
# "update the attributes in a specified service", "delete specified attributes from a service".
ATTRIBUTES = reference("servicediscovery", ServiceAttributes=("servicediscovery:UpdateServiceAttributes",
                                                              "servicediscovery:DeleteServiceAttributes"))
# CreateEmailIdentity takes DkimSigningAttributes and ConfigurationSetName.
IDENTITY = reference("sesv2", **{kind: (f"ses:PutEmailIdentity{kind}",) for kind in (
    "MailFromAttributes", "FeedbackAttributes", "DkimAttributes")})
# "associate an AWS Identity and Access Management (IAM) role with a DB instance", "disassociate an [...] role from a DB
# instance", the same of a DB cluster, "modify settings for a DB instance", "modify a setting for an Amazon Aurora DB
# cluster or Amazon DocumentDB cluster". CreateDBCluster takes AssociatedRoles, CreateDBInstance does not.
INSTANCE_ROLES = {"AssociatedRoles": ("rds:AddRoleToDBInstance", "rds:RemoveRoleFromDBInstance")}
CLUSTER_ROLES = {"AssociatedRoles": ("rds:AddRoleToDBCluster", "rds:RemoveRoleFromDBCluster")}

# "start replication of automated backups to a different AWS Region", "stop automated backup replication for a DB
# instance". "detach an Aurora secondary cluster from an Aurora global database cluster or DocumentDB global cluster".
BACKUP_COPIES = {f"AutomaticBackupReplication{part}": (
    "rds:StartDBInstanceAutomatedBackupsReplication", "rds:StopDBInstanceAutomatedBackupsReplication")
    for part in ("KmsKeyId", "Region", "RetentionPeriod")}
GLOBAL_CLUSTER = by("rds:RemoveFromGlobalCluster", "GlobalClusterIdentifier")
# "attach an EBS volume to a running or stopped instance", "detach an EBS volume from an instance", "enable detailed
# monitoring for a running instance", "disable [it]".
INSTANCE_PARTS = {"Volumes": ("ec2:AttachVolume", "ec2:DetachVolume"),
                  "Monitoring": ("ec2:MonitorInstances", "ec2:UnmonitorInstances")}
# A lower number of addresses, or others than before, does not say whether the update assigns or unassigns any: that
# depends on those the interface has, so the stack asks for the one it makes. "modify public hostname options for a
# network interface".
INTERFACE_ADDRESSES = {
    **{name: () for name in (
        "Ipv4PrefixCount", "Ipv4Prefixes", "Ipv6AddressCount", "Ipv6Addresses", "Ipv6PrefixCount", "Ipv6Prefixes",
        "PrivateIpAddress", "PrivateIpAddresses", "SecondaryPrivateIpAddressCount")},
    **by("ec2:ModifyPublicIpDnsNameOptions", "PublicIpDnsHostnameTypeSpecification")}
# "associate an Elastic IP address and private IP address with a public Nat gateway", "assign one or more secondary private
# IP addresses to a private NAT gateway", and their opposites. Which of them an update makes, and for which Elastic IPs,
# depends on what the gateway has, so the stack asks for those it makes. An `AllocationId` of the request is never the
# property of that name, which a gateway keeps for its life.
GATEWAY_ADDRESSES = reference("amazonec2", {name: () for name in (
    "AvailabilityZoneAddresses", "SecondaryAllocationIds", "SecondaryPrivateIpAddressCount",
    "SecondaryPrivateIpAddresses")}) | {"open": ("AllocationIds[]",)}
# "associate a CIDR block with a subnet", "disassociate a CIDR block from a subnet", "modify an attribute of a subnet".
SUBNET_PARTS = {"Ipv6CidrBlock": ("ec2:AssociateSubnetCidrBlock", "ec2:DisassociateSubnetCidrBlock"),
                **by("ec2:ModifySubnetAttribute", "PrivateDnsNameOptionsOnLaunch")}
# "associate VPC subnets to a firewall", "associate availability zones to a firewall", "disassociate [them]", "create an
# association between a firewall policy and a firewall", "add or remove firewall policy change protection".
FIREWALL = reference("network-firewall", {
    "SubnetMappings": ("network-firewall:AssociateSubnets", "network-firewall:DisassociateSubnets"),
    "AvailabilityZoneMappings": ("network-firewall:AssociateAvailabilityZones",
                                 "network-firewall:DisassociateAvailabilityZones")}
    | by("network-firewall:AssociateFirewallPolicy", "FirewallPolicyArn")
    | by("network-firewall:UpdateFirewallPolicyChangeProtection", "FirewallPolicyChangeProtection"))
# "change the state of an AWS KMS key to enabled", "disable an AWS KMS key", "enable automatic rotation of the
# cryptographic material in an AWS KMS key", "disable automatic rotation of a customer managed AWS KMS key". A period
# goes with the rotation it is of.
KEY_STATE = {"Enabled": ("kms:EnableKey", "kms:DisableKey")}
KEY = reference("kms", {**KEY_STATE, "RotationPeriodInDays": ("kms:EnableKeyRotation", "kms:DisableKeyRotation")})
# "Specifies whether the KMS key is enabled. ... The default value is true."
# https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-kms-key.html
# https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-kms-replicakey.html
KEY_IS_ON = {"missing": {"Enabled": True}}
# "allow a topic owner to set an attribute of the topic to a new value", "prepare to subscribe an endpoint", "delete a
# subscription".
TOPIC = reference("sns", by(
    "sns:SetTopicAttributes", "ArchivePolicy", "ContentBasedDeduplication", "DeliveryStatusLogging", "DisplayName",
    "FifoThroughputScope", "KmsMasterKeyId", "MaximumMessageSize", "SignatureVersion", "TracingConfig")
    | {"Subscription": ("sns:Subscribe", "sns:Unsubscribe")})
# "set user pool MFA configuration", "updates the configuration of user pools", "add user attributes to the user pool
# schema".
POOL_FACTORS = by(
    "cognito-idp:SetUserPoolMfaConfig", "EnabledMfas", "EmailAuthenticationMessage", "EmailAuthenticationSubject",
    "WebAuthnFactorConfiguration", "WebAuthnRelyingPartyID", "WebAuthnUserVerification")
USER_POOL = reference("cognito-idp", POOL_FACTORS | by("cognito-idp:UpdateUserPool", "UserPoolName")
                      | by("cognito-idp:AddCustomAttributes", "Schema"))
# "update a secret with new metadata or with a new version of the encrypted data", "begin replicating the secret to a
# list of new regions", "remove regions from replication".
SECRET = reference("secretsmanager", by("secretsmanager:UpdateSecret", "GenerateSecretString") | {
    "ReplicaRegions": ("secretsmanager:ReplicateSecretToRegions", "secretsmanager:RemoveRegionsFromReplication")})
# "register AWS or custom resources as scalable targets with Application Auto Scaling and to update configuration
# parameters used to manage a scalable target".
SCALABLE_TARGET = reference("application-autoscaling", by(
    "application-autoscaling:RegisterScalableTarget", "MaxCapacity", "MinCapacity", "RoleARN", "SuspendedState"))
# "enable logging information, such as queries and connection attempts, for a cluster", "disable [it]", "rotate an
# encryption key for a cluster", "enable the automatic copy of snapshots for a cluster", "disable [it]", "Modifies the
# number of days to retain snapshots in the destination Amazon Web Services Region after they are copied". The page of
# ResourceAction: "Supported operations are pause-cluster, resume-cluster, and failover-primary-compute". A row names
# the actions that write a property and cannot say which value needs which, so a change of it asks for any one of the
# three; the provisioner asks the one a value names before it takes that step.
COPIES = ("redshift:EnableSnapshotCopy", "redshift:DisableSnapshotCopy")
WAREHOUSE = {"LoggingProperties": ("redshift:EnableLogging", "redshift:DisableLogging"),
             "RotateEncryptionKey": ("redshift:RotateEncryptionKey",),
             "ResourceAction": ("redshift:PauseCluster", "redshift:ResumeCluster", "redshift:FailoverPrimaryCompute"),
             "DestinationRegion": COPIES, "SnapshotCopyGrantName": COPIES,
             "SnapshotCopyRetentionPeriod": ("redshift:ModifySnapshotCopyRetentionPeriod",)}
# "create stack instances for the specified accounts, within the specified regions", "delete stack instances",
# "update the parameter values for stack instances".
STACK_INSTANCES = {"StackInstancesGroup": tuple(
    f"cloudformation:{verb}StackInstances" for verb in ("Create", "Update", "Delete"))}
# "attach a resource-based policy to the resource", "delete the resource-based policy attached to the resource": a
# stream of a table has one of its own, and so does each replica of a global table.
POLICY = ("dynamodb:PutResourcePolicy", "dynamodb:DeleteResourcePolicy")
STREAM_POLICY = {"StreamSpecification/ResourcePolicy": POLICY}
IN_STREAM = {"elsewhere": {"StreamSpecification/ResourcePolicy": {"ResourceArn": "StreamArn"}}}
REPLICA_POLICIES = {f"Replicas[Region]/{part}ResourcePolicy": POLICY for part in ("", "ReplicaStreamSpecification/")}
IN_REPLICAS = {"elsewhere": {part: {} for part in REPLICA_POLICIES}}
KINESIS_COPIES = tuple(f"dynamodb:{verb}KinesisStreamingDestination" for verb in ("Enable", "Disable", "Update"))
# "enable or disable continuous backups", "update the status for contributor insights for a specific table or global
# secondary index". Another setting of a replica is not always UpdateTable's: any action will do for it.
REPLICA_PARTS = {"Replicas": ()} | {f"Replicas[Region]/{part}": actions for part, actions in {
    "ContributorInsightsSpecification": ("dynamodb:UpdateContributorInsights",),
    "KinesisStreamSpecification": KINESIS_COPIES,
    "PointInTimeRecoverySpecification": ("dynamodb:UpdateContinuousBackups",)}.items()}
# "Updates auto scaling settings on your global tables at once.", which of an index are those of its write capacity and of
# its read capacity in each replica. UpdateTable makes, changes and deletes an index.
INDEX_PARTS = {
    "GlobalSecondaryIndexes": ("dynamodb:UpdateTable",),
    "GlobalSecondaryIndexes[IndexName]/WriteProvisionedThroughputSettings": (
        "dynamodb:UpdateTable", "dynamodb:UpdateTableReplicaAutoScaling")}
# What CreateTable takes no member for, which a table and each of its replicas is then made with.
NEW_TABLE = {"ContributorInsightsSpecification": ("dynamodb:UpdateContributorInsights",),
             "KinesisStreamSpecification": ("dynamodb:EnableKinesisStreamingDestination",),
             "PointInTimeRecoverySpecification": ("dynamodb:UpdateContinuousBackups",)}
NEW_REPLICAS = {f"Replicas[Region]/{part}": actions for part, actions in NEW_TABLE.items()}
# "update the connectivity settings for the MSK cluster", "update the broker type of an Amazon MSK cluster", "update the
# storage size of the brokers of the MSK cluster", "update the EBS storage (size or provisioned throughput) associated
# with MSK brokers", "update the number of brokers of the MSK cluster".
BROKERS = {"BrokerNodeGroupInfo/ConnectivityInfo": ("kafka:UpdateConnectivity",),
           "BrokerNodeGroupInfo/InstanceType": ("kafka:UpdateBrokerType",),
           "BrokerNodeGroupInfo/StorageInfo": ("kafka:UpdateBrokerStorage", "kafka:UpdateStorage"),
           "NumberOfBrokerNodes": ("kafka:UpdateBrokerCount",)}
# "modify settings for a cluster", "modify the settings for a replication group".
CACHE_SETTINGS = by("elasticache:ModifyCacheCluster", "VpcSecurityGroupIds", "TransitEncryptionEnabled",
                    "PreferredAvailabilityZone", "PreferredAvailabilityZones")
CACHE_USERS = by("elasticache:ModifyReplicationGroup", "UserGroupIds")
# "allow revisions to transition to the next stage in a pipeline", "prevent revisions from transitioning [there]".
TRANSITIONS = {"DisableInboundStageTransitions": ("codepipeline:EnableStageTransition",
                                                  "codepipeline:DisableStageTransition")}
# "add targets to a database proxy target group", "remove targets from a database proxy target group".
PROXY_TARGETS = ("rds:RegisterDBProxyTargets", "rds:DeregisterDBProxyTargets")
# "add a source identifier to an existing RDS event notification subscription", "remove a source identifier from [it]".
# An inventory's own request has the fields it includes: "Contains the optional fields that are included in the
# inventory results", in the template and in the request.
INVENTORY_FIELDS = {"InventoryConfiguration.OptionalFields[]": "InventoryConfigurations[]/OptionalFields"}
EVENT_SOURCES = ("rds:AddSourceIdentifierToSubscription", "rds:RemoveSourceIdentifierFromSubscription")
# "modify the parameters of a DB parameter group", "of a DB cluster parameter group", "of a parameter group", "modify
# parameters of a cache parameter group", "modify an existing option group": each is made with the family's own.
SET_PARAMETERS = {
    "AWS::DocDB::DBClusterParameterGroup": ("rds", "Parameters", "rds:ModifyDBClusterParameterGroup"),
    "AWS::ElastiCache::ParameterGroup": ("elasticache", "Properties", "elasticache:ModifyCacheParameterGroup"),
    "AWS::Neptune::DBClusterParameterGroup": ("rds", "Parameters", "rds:ModifyDBClusterParameterGroup"),
    "AWS::Neptune::DBParameterGroup": ("rds", "Parameters", "rds:ModifyDBParameterGroup"),
    "AWS::RDS::DBClusterParameterGroup": ("rds", "Parameters", "rds:ModifyDBClusterParameterGroup"),
    "AWS::RDS::DBParameterGroup": ("rds", "Parameters", "rds:ModifyDBParameterGroup"),
    "AWS::RDS::OptionGroup": ("rds", "OptionConfigurations", "rds:ModifyOptionGroup"),
    "AWS::Redshift::ClusterParameterGroup": ("redshift", "Parameters", "redshift:ModifyClusterParameterGroup")}
NODES_BY_TARGET = {
    "page": "https://docs.aws.amazon.com/systems-manager/latest/userguide/systems-manager-state-manager-iam.html",
    "open": ("Targets[].Values[]",)}
ALIAS_CONCURRENCY = {
    # "Qualifier": "The version number or alias name." and of the template "Name": "The name of the alias."
    "page": "https://docs.aws.amazon.com/lambda/latest/api/API_PutProvisionedConcurrencyConfig.html",
    "members": {"Qualifier": "Name"}}
# What each handler does when the template no longer has the property, where the code AWS published says so. AWS has
# archived most of these repositories since.
CODE_ARTIFACT = "37beffa3d28df6e9b3dfe51cc72b530c6e223ff0"
RDS_HANDLERS = "5a410e843efb90076c1c4d322707bc989e5a058b"
REMOVED = {
    # "if (desiredModel.getPermissionsPolicyDocument() != null) { return putDomainPermissionsPolicy(...) } return
    # deleteDomainPermissionsPolicy(...)", and as much for a repository.
    "AWS::CodeArtifact::Domain": published(
        "codeartifact", CODE_ARTIFACT, "aws-codeartifact-domain/src/main/java/software/amazon/codeartifact/domain/"
        "UpdateHandler.java#L104-L107", "PermissionsPolicyDocument"),
    "AWS::CodeArtifact::Repository": published(
        "codeartifact", CODE_ARTIFACT, "aws-codeartifact-repository/src/main/java/software/amazon/codeartifact/"
        "repository/UpdateHandler.java#L193-L196", "PermissionsPolicyDocument"),
    # "if (model.getLifecyclePolicy() != null) { ... putLifecyclePolicy } else { ... deleteLifecyclePolicy }", and as
    # much for the policy of the repository.
    "AWS::ECR::Repository": published(
        "ecr", "6f18348c737eedc3770fd5a17ac1f7d0b58aef54", "aws-ecr-repository/src/main/java/software/amazon/ecr/"
        "repository/UpdateHandler.java#L61-L83", "LifecyclePolicy", "RepositoryPolicyText"),
    # "if (modelDSEncryptionConfig != null) { ... EncryptionAction.START } else if (existingDSEncryptionConfig != null &&
    # !DeliveryStreamEncryptionStatus.DISABLED...) { encryptionAction = EncryptionAction.STOP }"
    "AWS::KinesisFirehose::DeliveryStream": published(
        "kinesisfirehose", "2d4ba0e983ed50724cd4b93066c0186fea2e1c60", "deliverystream/src/main/java/com/amazonaws/"
        "kinesisfirehose/deliverystream/UpdateHandler.java#L164-L178", "DeliveryStreamEncryptionConfigurationInput"),
    # "else if (wasEnabled && !shouldBeEnabled) { ... disableKeyRotation }"
    "AWS::KMS::Key": published(
        "kms", "074efa5e6127d5d384e40618c31e557942e2a248", "key/src/main/java/software/amazon/kms/key/"
        "BaseHandlerStd.java#L154-L158", "EnableKeyRotation"),
    # "if (retentionChanged && model.getRetentionInDays() == null) { deleteRetentionPolicy(...) }", "if (kmsKeyChanged
    # && model.getKmsKeyId() == null) { disassociateKmsKey(...) }"
    "AWS::Logs::LogGroup": published(
        "logs", "5cc1716174e6080698648523b8c5754175592b47", "aws-logs-loggroup/src/main/java/software/amazon/logs/"
        "loggroup/UpdateHandler.java#L49-L62", "KmsKeyId", "RetentionInDays"),
    # Those the template no longer has are reset, and then those it has are modified. A DB parameter group is not here: a
    # template without Parameters leaves it as it is, "paramsToModify != null && ..." in getParametersToReset of
    # aws-rds-dbparametergroup/src/main/java/software/amazon/rds/dbparametergroup/BaseHandlerStd.java#L393-L410.
    "AWS::RDS::DBClusterParameterGroup": published(
        "rds", RDS_HANDLERS, "aws-rds-dbclusterparametergroup/src/main/java/software/amazon/rds/"
        "dbclusterparametergroup/UpdateHandler.java#L83-L92", "Parameters"),
    # "if (ResourceModelHelper.shouldStopAutomaticBackupReplication(...)) { ... stopAutomaticBackupReplicationInRegion"
    "AWS::RDS::DBInstance": published(
        "rds", RDS_HANDLERS, "aws-rds-dbinstance/src/main/java/software/amazon/rds/dbinstance/"
        "UpdateHandler.java#L198-L205", "AutomaticBackupReplicationRegion"),
    # "if (model.getLoggingProperties() == null && isLoggingEnabled(...)) { ... disableLogging }", "if
    # (model.getDestinationRegion() == null && ... isCrossRegionCopyEnabled(...)) { ... disableSnapshotCopy }" at L333.
    "AWS::Redshift::Cluster": published(
        "redshift", "06507148bc073f6299e3ee67ec4a39851a98232e", "aws-redshift-cluster/src/main/java/software/amazon/"
        "redshift/cluster/UpdateHandler.java#L276-L339", "DestinationRegion", "LoggingProperties"),
    # "if (model.getModelPackageGroupPolicy() != null) { ... putModelPackageGroupPolicy } else { ...
    # deleteModelPackageGroupPolicy }"
    "AWS::SageMaker::ModelPackageGroup": published(
        "sagemaker", "a9c8d47f9645f40d86b8cee38a85f45136cd4a4d", "aws-sagemaker-modelpackagegroup/src/main/java/"
        "software/amazon/sagemaker/modelpackagegroup/UpdateHandler.java#L80-L86", "ModelPackageGroupPolicy"),
    # "if (inlinePolicy != null && !inlinePolicy.isEmpty()) { ... putInlinePolicyToPermissionSet(...) } else { ...
    # deleteInlinePolicyFromPermissionSet(...) }"
    "AWS::SSO::PermissionSet": published(
        "sso", "a9214a0928d24e01c31b4f273903fe8522a50947", "aws-sso-permissionset/src/main/java/software/amazon/sso/"
        "permissionset/UpdateHandler.java#L125-L130", "InlinePolicy"),
}
# What Floci takes away when the template no longer has it, of a type whose handler AWS has not published. The request
# that writes each has to have the member, so that one gives the property another value and does not take it away; None
# where it has no value to give, as MonitorInstances only turns the monitoring on, or where AWS does not say that the
# request takes it away without the member, as PutResourcePolicy of CloudWatch Logs without a document. A handler that
# leaves the property as it is would need no action for that, so what Floci leaves is not here.
VALUED = {
    # UpdateApp gives the app a backend, whatever is in it.
    "AWS::AmplifyGen3::App": {"Backend": None} | {
        f"{held}/EnvironmentVariables": "EnvironmentVariables" for held in APP_ENVIRONMENTS},
    "AWS::AmplifyGen3::Environment": {"EnvironmentVariables": "EnvironmentVariables"},
    "AWS::APS::Scraper": {"ScraperLoggingConfiguration": "loggingDestination"},
    "AWS::APS::Workspace": {"AlertManagerDefinition": "data", "LoggingConfiguration": "logGroupArn",
                            "QueryLoggingConfiguration": "destinations"},
    # PutBackupVaultLockConfiguration locks the vault, whatever it is given.
    "AWS::Backup::BackupVault": {"AccessPolicy": None, "LockConfiguration": None, "Notifications": "SNSTopicArn"},
    "AWS::Backup::LogicallyAirGappedBackupVault": {"AccessPolicy": None, "Notifications": "SNSTopicArn"},
    "AWS::DSQL::Cluster": {"PolicyDocument": "policy"},
    "AWS::DynamoDB::GlobalTable": {"Replicas[Region]/ReplicaStreamSpecification/ResourcePolicy": "Policy",
                                   "Replicas[Region]/ResourcePolicy": "Policy"},
    "AWS::DynamoDB::Table": {"ResourcePolicy": "Policy", "StreamSpecification/ResourcePolicy": "Policy"},
    "AWS::EC2::Instance": {"IamInstanceProfile": "IamInstanceProfile", "Monitoring": None},
    "AWS::EC2::VPCGatewayAttachment": {"InternetGatewayId": "InternetGatewayId", "VpnGatewayId": "VpnGatewayId"},
    "AWS::EFS::FileSystem": {"FileSystemPolicy": "Policy", "ReplicationConfiguration": "Destinations"},
    "AWS::EMR::Cluster": {"AutoTerminationPolicy": None, "ManagedScalingPolicy": "ManagedScalingPolicy"},
    "AWS::EMR::InstanceGroupConfig": {"AutoScalingPolicy": "AutoScalingPolicy"},
    "AWS::ElasticBeanstalk::Environment": {"OperationsRole": "OperationsRole"},
    # "The `update` handler must make multiple API calls during an update, including [...] `StartStreamEncryption` or
    # `StopStreamEncryption`".
    # https://docs.aws.amazon.com/cloudformation-cli/latest/userguide/resource-type-test-contract.html
    "AWS::Kinesis::Stream": {"StreamEncryption": "EncryptionType"},
    "AWS::Lambda::Alias": {"ProvisionedConcurrencyConfig": "ProvisionedConcurrentExecutions"},
    "AWS::Lambda::Function": {"CodeSigningConfigArn": "CodeSigningConfigArn",
                              "ReservedConcurrentExecutions": "ReservedConcurrentExecutions"},
    # AWS published this handler before the group had a policy.
    "AWS::Logs::LogGroup": {"ResourcePolicyDocument": None},
    "AWS::PaymentCryptography::Key": {"Policy": "Policy"},
    "AWS::S3::Bucket": {"WebsiteConfiguration": "WebsiteConfiguration"},
    "AWS::S3Tables::TableBucket": {"EncryptionConfiguration": "encryptionConfiguration"},
    "AWS::SSO::PermissionSet": {"PermissionsBoundary": "PermissionsBoundary"},
}
PAGES = {
    **{(resource_type, CREATE): reference(service, **by(action, name)) | {"unless": {name: "{}"}}
       for resource_type, (service, name, action) in SET_PARAMETERS.items()},
    # "Required permissions: kms:CreateKey (IAM policy)", of a request whose Policy is the key policy.
    ("AWS::KMS::Key", CREATE): {
        "page": "https://docs.aws.amazon.com/kms/latest/APIReference/API_CreateKey.html", "covers": ("KeyPolicy",)},
    # "if you specify an access control list (ACL) and set it to public-read, public-read-write, authenticated-read, or if
    # you explicitly specify any other custom ACLs, both s3:CreateBucket and s3:PutBucketAcl permissions are required.
    # [...] if you set the ACL to private, or if you don't specify any ACLs, only the s3:CreateBucket permission".
    ("AWS::S3::Bucket", CREATE): {
        "page": "https://docs.aws.amazon.com/AmazonS3/latest/API/API_CreateBucket.html",
        # "set ABAC configuration for a general purpose bucket".
        "own": {"AccessControl": ("s3:PutBucketAcl",), "AbacStatus": ("s3:PutBucketAbac",)},
        "unless": {"AccessControl": "Private", "AbacStatus": "Disabled"}, "reads": INVENTORY_FIELDS},
    ("AWS::S3::Bucket", UPDATE): {
        "page": "https://docs.aws.amazon.com/AmazonS3/latest/API/API_PutBucketAcl.html",
        "own": {"AccessControl": ("s3:PutBucketAcl",)}, "reads": INVENTORY_FIELDS,
        "writes": by("s3:PutBucketObjectLockConfiguration", "ObjectLockEnabled")},
    # "To use this operation, you must have permission to perform the s3:PutBucketTagging action", which the schema lists by
    # the name of the operation.
    ("AWS::S3::Bucket", "untag"): {
        "page": "https://docs.aws.amazon.com/AmazonS3/latest/API/API_DeleteBucketTagging.html",
        "needs": "s3:PutBucketTagging"},
    ("AWS::Redshift::Cluster", CREATE): NAMESPACE_POLICY | {"own": NAMESPACE_POLICY["own"] | {
        "LoggingProperties": ("redshift:EnableLogging",),
        # "A Boolean indicating whether to enable the deferred maintenance window."
        "DeferMaintenance": ("redshift:ModifyClusterMaintenance",)}, "unless": {"DeferMaintenance": "false"},
        # "SnapshotIdentifier": "The name of the snapshot from which to create the new cluster."
        "with": {"redshift:RestoreFromClusterSnapshot": ("SnapshotIdentifier",)}},
    ("AWS::Redshift::Cluster", UPDATE): NAMESPACE_POLICY | {"writes": WAREHOUSE},
    ("AWS::Lambda::Alias", CREATE): ALIAS_CONCURRENCY,
    ("AWS::Lambda::Alias", UPDATE): ALIAS_CONCURRENCY,
    # "DatabaseName": "The name of the catalog database", as the `Name` of its input is, and neither is required.
    ("AWS::Glue::Database", CREATE): {
        "page": TEMPLATE.format("glue-database"),
        "members": {"DatabaseInput.Name": "DatabaseInput/Name|DatabaseName"}},
    # "Creates a scheduled action", "Modifies a scheduled action"; the schema also lists what the action does later,
    # which its provisioner asks for on the cluster of the one it runs.
    ("AWS::Redshift::ScheduledAction", CREATE): {
        "page": "https://docs.aws.amazon.com/redshift/latest/APIReference/API_CreateScheduledAction.html",
        "needs": "redshift:CreateScheduledAction"},
    ("AWS::Redshift::ScheduledAction", UPDATE): {
        "page": "https://docs.aws.amazon.com/redshift/latest/APIReference/API_ModifyScheduledAction.html",
        "needs": "redshift:ModifyScheduledAction"},
    ("AWS::RedshiftServerless::Namespace", CREATE): NAMESPACE_POLICY,
    ("AWS::RedshiftServerless::Namespace", UPDATE): SERVERLESS_NAMESPACE,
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
        "names": {"es:UpdateDomain": "es:UpdateDomainConfig"}, "writes": {"EngineVersion": ("es:UpgradeDomain",)},
        "own": {"AccessPolicies": ("es:UpdateDomainConfig",)}},
    # "GroupSet": "The IDs of the security groups for the network interface." The requests have them as its "Groups".
    ("AWS::EC2::Instance", CREATE): {
        "page": "https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/"
                "aws-properties-ec2-instance-networkinterface.html",
        "members": {"NetworkInterfaces[].Groups[]": "NetworkInterfaces[]/GroupSet"}},
    ("AWS::EC2::NetworkInterface", CREATE): {
        "page": TEMPLATE.format("ec2-networkinterface"), "members": {"Groups[]": "GroupSet"}},
    ("AWS::EC2::Instance", UPDATE): INSTANCE_ATTRIBUTES | {"writes": INSTANCE_PARTS},
    ("AWS::EC2::NetworkInterface", UPDATE): INTERFACE_ATTRIBUTES | {"writes": INTERFACE_ADDRESSES},
    ("AWS::EC2::NatGateway", UPDATE): GATEWAY_ADDRESSES,
    ("AWS::EC2::Subnet", CREATE): SUBNET_ATTRIBUTES,
    ("AWS::EC2::Subnet", UPDATE): SUBNET_ATTRIBUTES | {"writes": SUBNET_PARTS},
    ("AWS::EC2::SecurityGroup", CREATE): {"page": GROUP_RULES, "own": INBOUND, "covers": ("SecurityGroupEgress",)},
    ("AWS::EC2::SecurityGroup", UPDATE): {"page": GROUP_RULES, "own": INBOUND | OUTBOUND},
    # "modify a VPC attachment on a transit gateway".
    ("AWS::EC2::TransitGatewayAttachment", UPDATE): reference(
        "ec2", by("ec2:ModifyTransitGatewayVpcAttachment", "Options", "SubnetIds")),
    ("AWS::EC2::TransitGatewayVpcAttachment", UPDATE): TRANSIT_GATEWAY_ATTACHMENT,
    ("AWS::EC2::TransitGatewayVpcAttachment", DELETE): TRANSIT_GATEWAY_ATTACHMENT,
    # "Specifies whether to exclude internet gateway traffic from encryption enforcement.", InternetGatewayExclusionInput,
    # and so on: the request has each without the "Input".
    ("AWS::EC2::VPCEncryptionControl", UPDATE): {
        "page": TEMPLATE.format("ec2-vpcencryptioncontrol"),
        "reads": {f"{resource}Exclusion": f"{resource}ExclusionInput" for resource in (
            "ApiGatewayV2", "EgressOnlyInternetGateway", "ElasticFileSystem", "GlobalAccelerator", "InternetGateway",
            "Lambda", "NatGateway", "VirtualPrivateGateway", "VpcLattice", "VpcPeering")}},
    # CancelCapacityReservation "Cancels the specified Capacity Reservation, releases the reserved capacity"; the schema
    # lists the action that makes one too.
    ("AWS::EC2::CapacityReservation", DELETE): {
        "page": "https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_CancelCapacityReservation.html",
        "needs": "ec2:CancelCapacityReservation"},
    # UpdateDomain "Updates the default settings for new user profiles in the domain"; the schema lists the action that
    # makes an app in it too.
    ("AWS::SageMaker::Domain", UPDATE): {
        "page": "https://docs.aws.amazon.com/sagemaker/latest/APIReference/API_UpdateDomain.html",
        "needs": "sagemaker:UpdateDomain",
        # "A collection of DomainSettings configuration values to update."
        "reads": {"DomainSettingsForUpdate.SecurityGroupIds[]": "DomainSettings/SecurityGroupIds",
                  **{"DomainSettingsForUpdate.RStudioServerProDomainSettingsForUpdate.DefaultResourceSpec." + name:
                     "DomainSettings/RStudioServerProDomainSettings/DefaultResourceSpec/" + name
                     for name in ("InstanceType", "LifecycleConfigArn", "SageMakerImageArn",
                                  "SageMakerImageVersionArn")}}},
    # "associate an MPA approval team with a backup vault".
    ("AWS::Backup::LogicallyAirGappedBackupVault", CREATE): AIR_GAPPED_VAULT | {"own": AIR_GAPPED_VAULT["own"] | {
        "MpaApprovalTeamArn": ("backup:AssociateBackupVaultMpaApprovalTeam",)}},
    ("AWS::Backup::LogicallyAirGappedBackupVault", UPDATE): AIR_GAPPED_VAULT,
    # "The ARN that uniquely identifies the resource.": it ends in more than the plan's name.
    ("AWS::Backup::RestoreTestingPlan", "tag"): {
        "page": "https://docs.aws.amazon.com/aws-backup/latest/APIReference/API_TagResource.html",
        "members": {"ResourceArn": "RestoreTestingPlanArn"}},
    ("AWS::Backup::RestoreTestingPlan", "untag"): {
        "page": "https://docs.aws.amazon.com/aws-backup/latest/APIReference/API_UntagResource.html",
        "members": {"ResourceArn": "RestoreTestingPlanArn"}},
    # "Update an Amazon CloudFront VPC origin in your account." The role its handler assumes is not one of the template,
    # which names none.
    ("AWS::CloudFront::VpcOrigin", UPDATE): {
        "page": "https://docs.aws.amazon.com/cloudfront/latest/APIReference/API_UpdateVpcOrigin.html",
        "needs": "cloudfront:UpdateVpcOrigin"},
    # "An ARN of a CloudFront resource."
    ("AWS::CloudFront::VpcOrigin", "tag"): {
        "page": "https://docs.aws.amazon.com/cloudfront/latest/APIReference/API_TagResource.html",
        "members": {"Resource": "Arn"}},
    ("AWS::CloudFront::VpcOrigin", "untag"): {
        "page": "https://docs.aws.amazon.com/cloudfront/latest/APIReference/API_UntagResource.html",
        "members": {"Resource": "Arn"}},
    # "The Amazon Resource Name (ARN) of the resource to add tags to", of a type whose identifier has no ARN: with the
    # ID named here, the request is taken to be on what its other requests name.
    ("AWS::ECS::TaskSet", "tag"): {
        "page": "https://docs.aws.amazon.com/AmazonECS/latest/APIReference/API_TagResource.html",
        "members": {"resourceArn": "Id"}},
    ("AWS::ECS::TaskSet", "untag"): {
        "page": "https://docs.aws.amazon.com/AmazonECS/latest/APIReference/API_UntagResource.html",
        "members": {"resourceArn": "Id"}},
    # "assign a resource policy to a RUM app monitor" and "delete a resource policy attached to a RUM app monitor"; the
    # schema lists the actions of that name CloudWatch Logs has too.
    ("AWS::RUM::AppMonitor", CREATE): MONITOR_POLICY,
    ("AWS::RUM::AppMonitor", UPDATE): MONITOR_POLICY,
    ("AWS::PaymentCryptography::Key", CREATE): PAYMENT_KEY,
    ("AWS::PaymentCryptography::Key", UPDATE): PAYMENT_KEY,
    # "This operation creates only a local index. To promote the local index [...] use the UpdateIndexType operation."
    ("AWS::ResourceExplorer2::Index", CREATE): {
        "page": "https://docs.aws.amazon.com/resource-explorer/latest/apireference/API_CreateIndex.html",
        "own": {"Type": ("resource-explorer-2:UpdateIndexType",)}, "unless": {"Type": "LOCAL"}},
    # "The ID of the EBS snapshot", of a type that its ARN identifies.
    ("AWS::EC2::Snapshot", DELETE): {
        "page": "https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_DeleteSnapshot.html",
        "members": {"SnapshotId": "SnapshotId"}},
    # "The IDs of the resources, separated by spaces".
    ("AWS::EC2::Snapshot", "tag"): {
        "page": "https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_CreateTags.html",
        "members": {"Resources[]": "SnapshotId"}},
    ("AWS::EC2::Snapshot", "untag"): {
        "page": "https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_DeleteTags.html",
        "members": {"Resources[]": "SnapshotId"}},
    ("AWS::EC2::SubnetCidrReservation", "tag"): {
        "page": "https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_CreateTags.html",
        "members": {"Resources[]": "SubnetCidrReservationId"}},
    ("AWS::EC2::SubnetCidrReservation", "untag"): {
        "page": "https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_DeleteTags.html",
        "members": {"Resources[]": "SubnetCidrReservationId"}},
    # "Identifier": "The ARN of the link to delete", "The ARN of the link that you want to update", "The ARN of the sink
    # to delete", and "SinkIdentifier": "The ARN of the sink to attach this policy to".
    ("AWS::Oam::Link", UPDATE): {
        "page": "https://docs.aws.amazon.com/OAM/latest/APIReference/API_UpdateLink.html",
        "members": {"Identifier": "Arn"}},
    ("AWS::Oam::Link", DELETE): {
        "page": "https://docs.aws.amazon.com/OAM/latest/APIReference/API_DeleteLink.html",
        "members": {"Identifier": "Arn"}},
    ("AWS::Oam::Sink", UPDATE): {
        "page": "https://docs.aws.amazon.com/OAM/latest/APIReference/API_PutSinkPolicy.html",
        "members": {"SinkIdentifier": "Arn"}},
    ("AWS::Oam::Sink", DELETE): {
        "page": "https://docs.aws.amazon.com/OAM/latest/APIReference/API_DeleteSink.html",
        "members": {"Identifier": "Arn"}},
    # "A brief description of the Client VPN endpoint", where that of a policy is a member of the policy's property.
    ("AWS::EC2::ClientVpnEndpoint", UPDATE): {
        "page": "https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_ModifyClientVpnEndpoint.html",
        "writes": by("ec2:ModifyClientVpnEndpoint", "Description")},
    # "The description of the IPAM you want to modify" and "Choose the operating Regions for the IPAM", which the
    # resource discovery of an IPAM has too.
    ("AWS::EC2::IPAM", UPDATE): {
        "page": "https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_ModifyIpam.html",
        "writes": by("ec2:ModifyIpam", "Description", "OperatingRegions")},
    # "You can use this action to provision new CIDRs to a top-level pool"; which of the two a change needs is asked
    # with the CIDRs it has.
    ("AWS::EC2::IPAMPool", UPDATE): {
        "page": "https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_ProvisionIpamPoolCidr.html",
        "writes": {"ProvisionedCidrs": ("ec2:DeprovisionIpamPoolCidr", "ec2:ProvisionIpamPoolCidr")}},
    ("AWS::EC2::VPCEndpointServicePermissions", CREATE): ENDPOINT_PERMISSIONS,
    ("AWS::EC2::VPCEndpointServicePermissions", UPDATE): ENDPOINT_PERMISSIONS,
    ("AWS::EC2::VPCEndpointServicePermissions", DELETE): ENDPOINT_PERMISSIONS,
    # "You can allocate an Elastic IP address from an address pool", "can, optionally, associate it with an Amazon EC2
    # instance". "TransferAddress": "The Elastic IP address you are accepting for transfer", which AcceptAddressTransfer
    # does instead of an allocation. ReleaseAddress "releases the specified Elastic IP address", and DisassociateAddress
    # only takes it from what it is with.
    ("AWS::EC2::EIP", CREATE): ADDRESS | {"needs": "ec2:AllocateAddress", "covers": ("Address",),
                                          "members": {"Address": "TransferAddress"},
                                          "with": {"ec2:AcceptAddressTransfer": ("TransferAddress",)},
                                          "without": {"ec2:AllocateAddress": ("TransferAddress",)},
                                          "own": {"InstanceId": ("ec2:AssociateAddress",)}},
    ("AWS::EC2::EIP", DELETE): ADDRESS | {"needs": "ec2:ReleaseAddress"},
    # "The ARN of the model or system-defined inference profile that is the source for the inference profile." The schema
    # gives the structure it is in as a choice of one, which the property types leave open.
    ("AWS::Bedrock::ApplicationInferenceProfile", CREATE): {
        "page": "https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/"
                "aws-properties-bedrock-applicationinferenceprofile-inferenceprofilemodelsource.html",
        "members": {"modelSource.copyFrom": "ModelSource/CopyFrom"}},
    # "Updates an existing gateway target", where the handler's access tokens are those the gateway gets for the target.
    ("AWS::BedrockAgentCore::GatewayTarget", UPDATE): {
        "page": AGENT_CORE.format("UpdateGatewayTarget"), "needs": "bedrock-agentcore:UpdateGatewayTarget"},
    # "Operation to update a harness", where the schema lists the actions that make its runtime and memory too.
    ("AWS::BedrockAgentCore::Harness", UPDATE): {
        "page": AGENT_CORE.format("UpdateHarness"), "needs": "bedrock-agentcore:UpdateHarness",
        "members": {"harnessId": "Arn"}},
    # "The name of the API key credential provider to update", "The name of the OAuth2 credential provider to delete":
    # the ARN that identifies a provider is of acps. With the name here, a request on its tags is taken to be on what
    # the one deleting it names.
    **{(f"AWS::BedrockAgentCore::{kind}", work): {"page": AGENT_CORE.format(request), "members": {member: "Name"}}
       for kind in ("ApiKeyCredentialProvider", "OAuth2CredentialProvider")
       for work, request, member in ((UPDATE, f"Update{kind.replace('OA', 'Oa')}", "name"),
                                     (DELETE, f"Delete{kind.replace('OA', 'Oa')}", "name"),
                                     ("tag", "TagResource", "resourceArn"),
                                     ("untag", "UntagResource", "resourceArn"))},
    # "create or update the customer managed configuration recorder", which "CloudFormation starts" besides.
    ("AWS::Config::ConfigurationRecorder", CREATE): {
        "page": REFERENCE.format("config"), "needs": "config:PutConfigurationRecorder"},
    ("AWS::Config::StoredQuery", CREATE): STORED_QUERY,
    ("AWS::Config::StoredQuery", UPDATE): STORED_QUERY,
    # "The PublicKeyMaterial property is used to import a key pair. If this property is not specified, then a new key
    # pair will be created."
    ("AWS::EC2::KeyPair", CREATE): {
        "page": TEMPLATE.format("ec2-keypair"), "with": {"ec2:ImportKeyPair": ("PublicKeyMaterial",)}},
    # "SourceVolumeId": "To create a new empty volume or to create a volume from a snapshot, omit this parameter".
    # "Indicates whether the volume is auto-enabled for I/O operations."
    ("AWS::EC2::Volume", CREATE): {
        "page": TEMPLATE.format("ec2-volume"), "with": {"ec2:CopyVolumes": ("SourceVolumeId",)},
        "own": {"AutoEnableIO": ("ec2:ModifyVolumeAttribute",)}, "unless": {"AutoEnableIO": "false"}},
    # "Enable or disable encryption support. Disabled by default." The Description is not in the request for it.
    ("AWS::EC2::TransitGateway", CREATE): {
        "page": TEMPLATE.format("ec2-transitgateway"),
        "own": {"EncryptionSupport": ("ec2:ModifyTransitGateway",)}, "unless": {"EncryptionSupport": "disable"},
        "elsewhere": {"EncryptionSupport": {}}},
    # "Whether to delete the network interface when the instance terminates": AttachNetworkInterface leaves it.
    ("AWS::EC2::NetworkInterfaceAttachment", CREATE): {
        "page": TEMPLATE.format("ec2-networkinterfaceattachment"),
        "own": {"DeleteOnTermination": ("ec2:ModifyNetworkInterfaceAttribute",)},
        "unless": {"DeleteOnTermination": "false"}, "missing": {"DeleteOnTermination": True}},
    # "Modifies the specified network interface attribute.", its "Attachment" among them; the schema also lists the actions
    # that attach and detach one, which a change of any other property needs, as it replaces the attachment.
    ("AWS::EC2::NetworkInterfaceAttachment", UPDATE): {
        "page": "https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_ModifyNetworkInterfaceAttribute.html",
        "needs": "ec2:ModifyNetworkInterfaceAttribute"},
    # "NetworkAclId": "The ID of the new network ACL to associate with the subnet", which for a delete is the default
    # one and not that of the template.
    ("AWS::EC2::SubnetNetworkAclAssociation", DELETE): {
        "page": "https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_ReplaceNetworkAclAssociation.html",
        "open": ("NetworkAclId",)},
    # "MultiRegionClusterName": "The name of the multi-Region cluster to be deleted", and not of the one "that this
    # cluster belongs to", as the property is.
    ("AWS::MemoryDB::Cluster", DELETE): {
        "page": "https://docs.aws.amazon.com/memorydb/latest/APIReference/API_DeleteCluster.html",
        "open": ("MultiRegionClusterName",)},
    # "Ref returns the association ID for the VPC CIDR block."
    ("AWS::EC2::VPCCidrBlock", DELETE): {
        "page": TEMPLATE.format("ec2-vpccidrblock"),
        "members": {"AssociationId": "Id"}},
    # "Ref returns the association ID for the subnet's IPv6 CIDR block."
    ("AWS::EC2::SubnetCidrBlock", DELETE): {
        "page": TEMPLATE.format("ec2-subnetcidrblock"),
        "members": {"AssociationId": "Id"}},
    ("AWS::EC2::GatewayRouteTableAssociation", UPDATE): GATEWAY_ROUTE_TABLE,
    ("AWS::EC2::GatewayRouteTableAssociation", DELETE): GATEWAY_ROUTE_TABLE,
    ("AWS::EC2::VPCGatewayAttachment", CREATE): GATEWAY,
    ("AWS::EC2::VPCGatewayAttachment", UPDATE): GATEWAY,
    ("AWS::ApiGateway::DomainName", CREATE): DOMAIN_CERTIFICATES,
    ("AWS::ApiGateway::DomainName", UPDATE): DOMAIN_CERTIFICATES,
    # What the operations of an UpdateRestApi replace. A PutRestApi takes an OpenAPI document alone.
    ("AWS::ApiGateway::RestApi", UPDATE): {
        "page": "https://docs.aws.amazon.com/apigateway/latest/api/patch-operations.html",
        "writes": by("apigateway:PATCH", "ApiKeySourceType", "BinaryMediaTypes", "Description",
                     "DisableExecuteApiEndpoint", "EndpointAccessMode", "EndpointConfiguration",
                     "MinimumCompressionSize", "Name", "Policy", "SecurityPolicy")},
    # "The identifier of the client certificate that API Gateway uses to call your integration endpoints in the stage":
    # of the stage a deployment makes, which CreateDeployment has no member for either.
    ("AWS::ApiGateway::Deployment", CREATE): {
        "page": "https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/"
                "aws-properties-apigateway-deployment-stagedescription.html",
        "own": by("apigateway:PATCH", "StageDescription/ClientCertificateId"), "call": "apigateway:UpdateStage"},
    # "A map that defines the method settings for a Stage resource" and "The identifier of a client certificate for a
    # Stage", which are UpdateStage's too.
    ("AWS::ApiGateway::Stage", CREATE): STAGE_LOGS | {
        "own": STAGE_LOGS["own"] | by("apigateway:PATCH", "ClientCertificateId", "MethodSettings")},
    ("AWS::ApiGateway::Stage", UPDATE): STAGE_LOGS,
    ("AWS::ApiGatewayV2::Api", CREATE): HTTP_API,
    ("AWS::ApiGatewayV2::DomainName", CREATE): DOMAIN_CERTIFICATES,
    ("AWS::ApiGatewayV2::DomainName", UPDATE): DOMAIN_CERTIFICATES,
    ("AWS::AppSync::GraphQLApi", UPDATE): GRAPHQL_API,
    ("AWS::AppSync::GraphQLApi", DELETE): GRAPHQL_API,
    ("AWS::Events::EventBus", CREATE): BUS_POLICY,
    ("AWS::Events::EventBus", UPDATE): BUS_POLICY,
    # "Attaches a resource-based policy to a cluster. This policy defines access permissions and conditions for the
    # cluster". CreateCluster takes a "policy" and names no permission for it.
    # "Required permissions": "dsql:CreateCluster Required to create a cluster", each other "when specifying" one
    # property, of which that for the "source cluster's data" is on the "ARN of the source cluster".
    ("AWS::DSQL::Cluster", CREATE): {"page": TEMPLATE.format("dsql-cluster"), "needs": "dsql:CreateCluster", "own": {
        "PolicyDocument": ("dsql:PutClusterPolicy",), "Source": ("dsql:CreateClusterFromSource",),
        "MultiRegionProperties": ("dsql:PutMultiRegionProperties",)}, "elsewhere": {"Source": {}}},
    # UpdateCluster's "Required permissions" are its own and dsql:PutMultiRegionProperties, "Permission to configure
    # multi-Region properties for a cluster".
    ("AWS::DSQL::Cluster", UPDATE): {
        "page": "https://docs.aws.amazon.com/aurora-dsql/latest/APIReference/API_UpdateCluster.html",
        "own": {"PolicyDocument": ("dsql:PutClusterPolicy", "dsql:DeleteClusterPolicy"),
                "MultiRegionProperties": ("dsql:PutMultiRegionProperties",)}},
    # "To update a policy, create a new policy version."
    # "associate SBOM files to a package version", "update a domain configuration": a new one is enabled.
    ("AWS::IoT::SoftwarePackageVersion", CREATE): reference("iot", Sbom=("iot:AssociateSbomWithPackageVersion",)),
    ("AWS::IoT::DomainConfiguration", CREATE): reference(
        "iot", DomainConfigurationStatus=("iot:UpdateDomainConfiguration",)) | {
            "unless": {"DomainConfigurationStatus": "ENABLED"}},
    # "update the specified configuration": CreateConfiguration makes the engine's default one.
    ("AWS::AmazonMQ::Configuration", CREATE): reference("mq", Data=("mq:UpdateConfiguration",)),
    # "update the runtime management configuration of an AWS Lambda function".
    ("AWS::Lambda::Version", CREATE): reference("lambda", RuntimePolicy=("lambda:PutRuntimeManagementConfig",)),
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
    ("AWS::CodeArtifact::Repository", CREATE): REPOSITORY,
    ("AWS::CodeArtifact::Repository", UPDATE): REPOSITORY,
    # "Enables Security Hub CSPM for your account in the current Region".
    ("AWS::SecurityHub::Hub", CREATE): {
        "page": "https://docs.aws.amazon.com/securityhub/1.0/APIReference/API_EnableSecurityHub.html",
        "needs": "securityhub:EnableSecurityHub",
        # "update Security Hub configuration". "By default, this is set to true".
        "own": {"AutoEnableControls": ("securityhub:UpdateSecurityHubConfiguration",)},
        "unless": {"AutoEnableControls": "true"}},
    # "Enables the standards specified by the provided StandardsArn."
    ("AWS::SecurityHub::Standard", CREATE): {
        "page": "https://docs.aws.amazon.com/securityhub/1.0/APIReference/API_BatchEnableStandards.html",
        "needs": "securityhub:BatchEnableStandards",
        # "update Security Hub standards controls".
        "own": {"DisabledStandardsControls": ("securityhub:UpdateStandardsControl",)}},
    ("AWS::Lambda::Url", CREATE): FUNCTION_URL,
    ("AWS::Lambda::Url", UPDATE): FUNCTION_URL,
    # "Permissions for AssociateWebACL": the Resource of wafv2:AssociateWebACL is the web ACL, whatever it protects.
    ("AWS::WAFv2::WebACLAssociation", CREATE): {"page": WAF_ACCESS, "alone": "WebACLArn"},
    # "Permissions for DisassociateWebACL", of a REST API, and of a load balancer or a GraphQL API by their older
    # permissions: "Does not require permission to call AWS WAF DisassociateWebACL." Every other resource requires it.
    ("AWS::WAFv2::WebACLAssociation", DELETE): {
        "page": WAF_ACCESS, "on": "ResourceArn",
        "instead": ("apigateway:SetWebACL", "elasticloadbalancing:SetWebAcl", "appsync:SetWebACL")},
    ("AWS::Transfer::User", CREATE): KEYS,
    ("AWS::Transfer::User", UPDATE): KEYS,
    ("AWS::AmazonMQ::Broker", UPDATE): MQ_USERS,
    ("AWS::AmplifyGen3::App", CREATE): reference(
        "amplifygen3", **in_environments(GIVEN_AFTER, "amplifygen3:PutEnvironmentVariables")),
    # "delete the backend from an App".
    ("AWS::AmplifyGen3::App", UPDATE): reference("amplifygen3", {
        "Backend": ("amplifygen3:UpdateApp", "amplifygen3:DeleteBackendFromApp")}, **in_environments(
            TAKEN_WITH_APP + GIVEN_AFTER, "amplifygen3:PutEnvironmentVariables",
            "amplifygen3:DeleteEnvironmentVariables")) | {
            # The attributes that name the two.
            "elsewhere": {f"{held}/{part}": {"AppName": "AppName", "EnvironmentName": f"{held}.EnvironmentName"}
                          for held in APP_ENVIRONMENTS
                          for part in (*TAKEN_WITH_APP, *GIVEN_AFTER, "EnvironmentVariables")}},
    # CreateEnvironment has a member for each of the others.
    ("AWS::AmplifyGen3::Environment", CREATE): reference(
        "amplifygen3", by("amplifygen3:UpdateEnvironment", "WafLogConfigs")),
    ("AWS::CodeBuild::Project", CREATE): VISIBILITY | {
        "own": VISIBILITY["own"] | {"Triggers/Webhook": ("codebuild:CreateWebhook",)},
        "reads": VISIBILITY["reads"] | WEBHOOK,
        "unless": {"Visibility": "PRIVATE", "Triggers/Webhook": "false"}},
    ("AWS::CodeBuild::Project", UPDATE): PROJECT,
    # "You can specify only one Amazon VPC when you create a private hosted zone [...] To associate additional Amazon VPCs
    # with the hosted zone, use AssociateVPCWithHostedZone after you create a hosted zone."
    # "create or delete CIDR blocks within a CIDR collection": CreateCidrCollection takes none.
    ("AWS::Route53::CidrCollection", CREATE): reference("route53", Locations=("route53:ChangeCidrCollection",)),
    ("AWS::Route53::HostedZone", CREATE): reference("route53", **ZONE_LOGGING) | {
        "reads": {f"VPC.{name}": f"VPCs[0]/{name}" for name in ("VPCId", "VPCRegion")}},
    ("AWS::Route53::HostedZone", UPDATE): ZONE,
    ("AWS::ElasticLoadBalancingV2::LoadBalancer", CREATE): BALANCER | {
        # "The default is on."
        "unless": {"EnforceSecurityGroupInboundRulesOnPrivateLinkTraffic": "on"}, "covers": ("SecurityGroups",)},
    # "Modify the IP pool associated to a load balancer."
    ("AWS::ElasticLoadBalancingV2::LoadBalancer", UPDATE): {
        "page": "https://docs.aws.amazon.com/elasticloadbalancing/latest/APIReference/API_ModifyIpPools.html",
        "writes": by("elasticloadbalancing:ModifyIpPools", "Ipv4IpamPoolId")},
    ("AWS::ElasticLoadBalancingV2::TargetGroup", CREATE): TARGETS,
    ("AWS::ElasticLoadBalancingV2::TargetGroup", UPDATE): TARGETS,
    ("AWS::ElasticLoadBalancingV2::Listener", CREATE): LISTENER,
    ("AWS::ElasticLoadBalancingV2::ListenerRule", UPDATE): RULE,
    ("AWS::ElasticLoadBalancing::LoadBalancer", CREATE): reference("elb", **CLASSIC_PARTS, **CLASSIC_ATTRIBUTES) | {
        "unless": {"AccessLoggingPolicy": "false", "ConnectionDrainingPolicy": "false", "CrossZone": "false"}},
    ("AWS::ElasticLoadBalancing::LoadBalancer", UPDATE): CLASSIC,
    ("AWS::KinesisFirehose::DeliveryStream", UPDATE): STREAM_KEY,
    ("AWS::VerifiedPermissions::PolicyStore", CREATE): SCHEMA,
    ("AWS::CloudTrail::Trail", CREATE): SELECTORS,
    # "start the recording of AWS API calls and log file delivery for a trail", "stop [it]".
    ("AWS::CloudTrail::Trail", UPDATE): reference("cloudtrail", {
        "IsLogging": ("cloudtrail:StartLogging", "cloudtrail:StopLogging")}),
    ("AWS::AutoScaling::AutoScalingGroup", CREATE): reference("autoscaling", **GROUP_PARTS),
    ("AWS::AutoScaling::AutoScalingGroup", UPDATE): GROUP,
    ("AWS::EMR::Cluster", UPDATE): CLUSTER_POLICIES,
    # "change the number and configuration of EC2 instances for an instance group".
    # The group's cluster is the `JobFlowId` of the type and the `ClusterId` of the policy requests.
    ("AWS::EMR::InstanceGroupConfig", UPDATE): GROUP_POLICY | {
        "members": {"ClusterId": "JobFlowId"},
        "writes": by("elasticmapreduce:ModifyInstanceGroups", "InstanceCount")},
    # A group stays in its cluster, so a delete "change[s] the number [...] of EC2 instances for an instance group", to
    # none, and takes the policy of a group that has one besides.
    ("AWS::EMR::InstanceGroupConfig", DELETE): {
        "page": REFERENCE.format("emr"), "needs": "elasticmapreduce:ModifyInstanceGroups"},
    ("AWS::CodeArtifact::PackageGroup", CREATE): ORIGINS,
    ("AWS::AccessAnalyzer::Analyzer", UPDATE): ARCHIVE,
    ("AWS::Route53Resolver::ResolverEndpoint", UPDATE): ADDRESSES,
    ("AWS::ServiceDiscovery::Service", CREATE): ATTRIBUTES,
    ("AWS::ServiceDiscovery::Service", UPDATE): ATTRIBUTES,
    ("AWS::SES::EmailIdentity", CREATE): IDENTITY,
    # "Associate a resource with a tenant", "Delete an association between a tenant and a resource", "Update the
    # reputation management policy for a reputation entity".
    ("AWS::SES::Tenant", UPDATE): {
        "page": "https://docs.aws.amazon.com/ses/latest/APIReference-V2/API_CreateTenantResourceAssociation.html",
        "writes": by("ses:UpdateReputationEntityPolicy", "ReputationEntity") | {
            "ResourceAssociations": ("ses:CreateTenantResourceAssociation", "ses:DeleteTenantResourceAssociation")}},
    # "To restore a DB instance from a snapshot, specify the DBSnapshotIdentifier property",
    # "DBClusterSnapshotIdentifier": "The identifier for the Multi-AZ DB cluster snapshot to restore from", "If you
    # specify the UseLatestRestorableTime or RestoreTime properties in conjunction with the SourceDBInstanceIdentifier
    # property, RDS restores the DB instance to the requested point in time", and otherwise it is a read replica's.
    ("AWS::RDS::DBInstance", CREATE): reference("rds", **INSTANCE_ROLES, AutomaticBackupReplicationRegion=(
        "rds:StartDBInstanceAutomatedBackupsReplication",)) | {"with": {
        "rds:RestoreDBInstanceFromDBSnapshot": ("DBSnapshotIdentifier", "DBClusterSnapshotIdentifier"),
        "rds:CreateDBInstanceReadReplica": ("SourceDBInstanceIdentifier", "SourceDBClusterIdentifier"),
        "rds:RestoreDBInstanceToPointInTime": INSTANCE_IN_TIME},
        # "Read replica" and "Restore from snapshot" are each "without the following properties".
        "without": {"rds:CreateDBInstanceReadReplica": INSTANCE_IN_TIME,
                    "rds:RestoreDBInstanceFromDBSnapshot": (
                        *INSTANCE_IN_TIME, "SourceDBInstanceIdentifier", "SourceDBClusterIdentifier")}},
    ("AWS::RDS::DBCluster", CREATE): {"page": TEMPLATE.format("rds-dbcluster"), "with": {
        **RESTORED_CLUSTER["with"],
        "rds:RestoreDBClusterToPointInTime": ("SourceDBClusterIdentifier", "SourceDbClusterResourceId")},
        "without": {"rds:RestoreDBClusterFromSnapshot": ("SourceDBClusterIdentifier", "SourceDbClusterResourceId")}},
    ("AWS::DocDB::DBCluster", CREATE): {
        "page": TEMPLATE.format("docdb-dbcluster"), **RESTORED_CLUSTER, **SNAPSHOT_FIRST},
    # "SourceDBClusterIdentifier": "Creates a new DB cluster from a DB snapshot or DB cluster snapshot."
    ("AWS::Neptune::DBCluster", CREATE): {"page": TEMPLATE.format("neptune-dbcluster"), "with": {
        **RESTORED_CLUSTER["with"],
        "rds:RestoreDBClusterFromSnapshot": ("SnapshotIdentifier", "SourceDBClusterIdentifier")}, **SNAPSHOT_FIRST},
    # "RuleBody": "The definition of the rule, as a JSON object.", in the words of PutInsightRule's RuleDefinition.
    **{("AWS::CloudWatch::InsightRule", operation): {
        "page": TEMPLATE.format("cloudwatch-insightrule"), "reads": {"RuleDefinition#": "RuleBody"}}
       for operation in (CREATE, UPDATE)},
    # "CustomEndpointType": "The type associated with a custom endpoint. One of: READER, WRITER, ANY.", as
    # CreateDBClusterEndpoint takes in its EndpointType.
    ("AWS::RDS::DBClusterEndpoint", CREATE): {
        "page": TEMPLATE.format("rds-dbclusterendpoint"), "reads": {"EndpointType": "CustomEndpointType"}},
    # AWS's handler makes a ModifyDBInstance in every update, after the PromoteReadReplica of a replica it promotes.
    ("AWS::RDS::DBInstance", UPDATE): reference("rds", by(
        "rds:ModifyDBInstance", "BackupRetentionPeriod", "EnableCloudwatchLogsExports", "MasterUserSecret", "Port",
        "PreferredBackupWindow") | BACKUP_COPIES, **INSTANCE_ROLES),
    ("AWS::RDS::DBCluster", UPDATE): reference("rds", by(
        "rds:ModifyDBCluster", "EnableCloudwatchLogsExports", "MasterUserSecret", "PerformanceInsightsEnabled")
        | GLOBAL_CLUSTER, **CLUSTER_ROLES),
    # "To add replica Regions, you must also have secretsmanager:ReplicateSecretToRegions."
    ("AWS::SecretsManager::Secret", CREATE): {
        "page": "https://docs.aws.amazon.com/secretsmanager/latest/apireference/API_CreateSecret.html",
        "writes": {"ReplicaRegions": ("secretsmanager:ReplicateSecretToRegions",)},
        "reads": {"AddReplicaRegions": "ReplicaRegions"}},
    # "Determines whether to rotate the secret immediately or wait until the next scheduled rotation window".
    ("AWS::SecretsManager::RotationSchedule", CREATE): {
        "page": TEMPLATE.format("secretsmanager-rotationschedule"), "reads": ROTATED_AT_ONCE},
    ("AWS::SecretsManager::RotationSchedule", UPDATE): {
        "page": TEMPLATE.format("secretsmanager-rotationschedule"), "reads": ROTATED_AT_ONCE},
    # "Allow export of your certificate by specifying the ENABLED option." and "You can opt out of certificate
    # transparency logging by specifying the DISABLED option."
    ("AWS::CertificateManager::Certificate", CREATE): {
        "page": TEMPLATE.format("certificatemanager-certificate"), "reads": {
            "Options.CertificateTransparencyLoggingPreference": "CertificateTransparencyLoggingPreference",
            "Options.Export": "CertificateExport"}},
    ("AWS::Neptune::DBCluster", UPDATE): reference("rds", by(
        "rds:ModifyDBCluster", "DBPort", "EnableCloudwatchLogsExports", "IamAuthEnabled",
        "ServerlessScalingConfiguration"), **CLUSTER_ROLES),
    ("AWS::DocDB::DBCluster", UPDATE): reference(
        "rds", by("rds:ModifyDBCluster", "EnableCloudwatchLogsExports") | GLOBAL_CLUSTER),
    ("AWS::RDS::DBProxyTargetGroup", CREATE): reference("rds", **{
        name: ("rds:RegisterDBProxyTargets",) for name in ("DBClusterIdentifiers", "DBInstanceIdentifiers")}),
    ("AWS::RDS::DBProxyTargetGroup", UPDATE): reference("rds", {
        "DBClusterIdentifiers": PROXY_TARGETS, "DBInstanceIdentifiers": PROXY_TARGETS}),
    ("AWS::RDS::EventSubscription", UPDATE): reference("rds", {"SourceIds": EVENT_SOURCES}),
    ("AWS::KMS::Key", UPDATE): KEY | KEY_IS_ON,
    ("AWS::KMS::ReplicaKey", UPDATE): reference("kms", KEY_STATE) | KEY_IS_ON,
    # Of the endpoint and of the protocol of each: "For more information, see the Protocol parameter of the Subscribe
    # action in the Amazon SNS API Reference."
    ("AWS::SNS::Topic", CREATE): reference("sns", Subscription=("sns:Subscribe",)) | {"reads": {
        "Endpoint": "Subscription[]/Endpoint", "Protocol": "Subscription[]/Protocol"}},
    ("AWS::SNS::Topic", UPDATE): TOPIC,
    ("AWS::CloudFormation::StackSet", CREATE): reference(
        "cloudformation", StackInstancesGroup=("cloudformation:CreateStackInstances",)),
    ("AWS::CloudFormation::StackSet", UPDATE): reference("cloudformation", STACK_INSTANCES),
    # "Force the update if any Pod on the existing node group can't be drained": it changes nothing of its own.
    ("AWS::EKS::Nodegroup", UPDATE): {
        "page": "https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/"
                "aws-resource-eks-nodegroup.html", "writes": {"ForceUpdateEnabled": ()}},
    # CreateUserPool takes whether a second factor is needed, and not which there are.
    ("AWS::Cognito::UserPool", CREATE): reference("cognito-idp", **POOL_FACTORS),
    ("AWS::Cognito::UserPool", UPDATE): USER_POOL,
    ("AWS::SecretsManager::Secret", UPDATE): SECRET | {"reads": {"AddReplicaRegions": "ReplicaRegions"}},
    ("AWS::ApplicationAutoScaling::ScalableTarget", UPDATE): SCALABLE_TARGET,
    ("AWS::ElastiCache::CacheCluster", UPDATE): reference("elasticache", CACHE_SETTINGS),
    ("AWS::ElastiCache::ReplicationGroup", UPDATE): reference("elasticache", CACHE_USERS),
    ("AWS::CodePipeline::Pipeline", CREATE): reference(
        "codepipeline", DisableInboundStageTransitions=("codepipeline:DisableStageTransition",)),
    ("AWS::CodePipeline::Pipeline", UPDATE): reference("codepipeline", TRANSITIONS),
    # "start table data replication to the specified Kinesis data stream", "stop replication", "update data replication
    # configurations", "update the status for contributor insights for a specific table".
    # "ImportSourceSpecification": "the properties of data being imported from the S3 bucket source to the table".
    ("AWS::DynamoDB::Table", CREATE): reference("dynamodb", **STREAM_POLICY, **NEW_TABLE) | IN_STREAM | {
        "with": {"dynamodb:ImportTable": ("ImportSourceSpecification",)}, "unless": dict.fromkeys(NEW_TABLE, "false")},
    ("AWS::DynamoDB::Table", UPDATE): reference("dynamodb", by(
        "dynamodb:UpdateContributorInsights", "ContributorInsightsSpecification") | {
            "KinesisStreamSpecification": KINESIS_COPIES}, **STREAM_POLICY) | IN_STREAM,
    # "configure reserved concurrency for an AWS Lambda function", "update the recursion configuration of an AWS Lambda
    # function". "By default, Lambda sets your function's configuration to Terminate."
    ("AWS::Lambda::Function", CREATE): reference(
        "lambda", ReservedConcurrentExecutions=("lambda:PutFunctionConcurrency",),
        RecursiveLoop=("lambda:PutFunctionRecursionConfig",)) | {"unless": {"RecursiveLoop": "Terminate"}},
    # "enable lifecycle management by creating a new LifecycleConfiguration object".
    ("AWS::EFS::FileSystem", CREATE): reference(
        "elasticfilesystem", LifecyclePolicies=("elasticfilesystem:PutLifecycleConfiguration",)),
    # "The default value is 24."
    ("AWS::Kinesis::Stream", CREATE): reference(
        "kinesis", RetentionPeriodHours=("kinesis:IncreaseStreamRetentionPeriod",),
        DesiredShardLevelMetrics=("kinesis:EnableEnhancedMonitoring",)) | {"unless": {"RetentionPeriodHours": "24"}},
    # "increase the stream's retention period", "decrease [it]", "enable enhanced Kinesis data stream monitoring for
    # shard-level metrics", "disables enhanced monitoring".
    ("AWS::Kinesis::Stream", UPDATE): reference("kinesis", {
        "RetentionPeriodHours": ("kinesis:IncreaseStreamRetentionPeriod", "kinesis:DecreaseStreamRetentionPeriod"),
        "DesiredShardLevelMetrics": ("kinesis:EnableEnhancedMonitoring", "kinesis:DisableEnhancedMonitoring")}),
    # "Increases or decreases the stream's data retention period by the value that you specify."
    ("AWS::KinesisVideo::Stream", UPDATE): {
        "page": "https://docs.aws.amazon.com/kinesisvideostreams/latest/dg/API_UpdateDataRetention.html",
        "writes": by("kinesisvideo:UpdateDataRetention", "DataRetentionInHours")},
    # "attach an index policy at log group level to optimize search and query", "delete an index policy".
    ("AWS::Logs::LogGroup", UPDATE): reference("logs", {
        "FieldIndexPolicies": ("logs:PutIndexPolicy", "logs:DeleteIndexPolicy")}),
    # CreateLogGroup takes no index policy, and the handler lists PutIndexPolicy for a create. "set the retention of the
    # specified log group".
    ("AWS::Logs::LogGroup", CREATE): reference("logs", {"FieldIndexPolicies": ("logs:PutIndexPolicy",)},
                                               RetentionInDays=("logs:PutRetentionPolicy",)),
    # "update a standard accelerator attributes". "Indicates whether flow logs are enabled. The default value is false."
    ("AWS::GlobalAccelerator::Accelerator", CREATE): reference("globalaccelerator", FlowLogsEnabled=(
        "globalaccelerator:UpdateAcceleratorAttributes",)) | {"unless": {"FlowLogsEnabled": "false"}},
    ("AWS::NetworkFirewall::Firewall", UPDATE): FIREWALL,
    # "put a maintenance configuration on a table bucket".
    ("AWS::S3Tables::TableBucket", UPDATE): reference(
        "s3tables", by("s3tables:PutTableBucketMaintenanceConfiguration", "UnreferencedFileRemoval")),
    # "The Targets parameter for each resource in the account isn't checked for that InstanceId."
    ("AWS::SSM::Association", CREATE): NODES_BY_TARGET,
    ("AWS::SSM::Association", UPDATE): NODES_BY_TARGET,
    # "specify the default patch baseline for an operating system type", "specify the default patch baseline for a
    # specified patch group", "deregister a specified patch baseline from being the default patch baseline for a
    # specified patch group". The handler lists the second for a create alone.
    ("AWS::SSM::PatchBaseline", CREATE): reference(
        "ssm", DefaultBaseline=("ssm:RegisterDefaultPatchBaseline",),
        PatchGroups=("ssm:RegisterPatchBaselineForPatchGroup",)) | {"unless": {"DefaultBaseline": "false"}},
    ("AWS::SSM::PatchBaseline", UPDATE): reference(
        "ssm", by("ssm:RegisterDefaultPatchBaseline", "DefaultBaseline"), PatchGroups=(
            "ssm:RegisterPatchBaselineForPatchGroup", "ssm:DeregisterPatchBaselineForPatchGroup")),
    # "activate a certificate authority for an Amazon EKS cluster".
    ("AWS::EKS::Cluster", UPDATE): reference(
        "eks", by("eks:ActivateCertificateAuthority", "ActiveCertificateAuthorityId")),
    ("AWS::DynamoDB::GlobalTable", CREATE): reference("dynamodb", **REPLICA_POLICIES, **NEW_REPLICAS) | {
        "elsewhere": {part: {} for part in (*REPLICA_POLICIES, *NEW_REPLICAS)},
        "unless": dict.fromkeys(NEW_REPLICAS, "false")},
    ("AWS::DynamoDB::GlobalTable", UPDATE): reference(
        "dynamodb", REPLICA_PARTS | INDEX_PARTS, **REPLICA_POLICIES) | IN_REPLICAS,
    ("AWS::MSK::Cluster", UPDATE): reference("kafka", BROKERS),
    # "register an AWS Batch job definition in your account": every change makes a revision, the other action ends one.
    ("AWS::Batch::JobDefinition", UPDATE): {
        "page": REFERENCE.format("batch"), "needs": "batch:RegisterJobDefinition"},
    # "To create a data protection policy, you must have the logs:PutDataProtectionPolicy and logs:PutAccountPolicy
    # permissions", and so of each other kind.
    ("AWS::Logs::AccountPolicy", UPDATE): {
        "page": "https://docs.aws.amazon.com/AmazonCloudWatchLogs/latest/APIReference/API_PutAccountPolicy.html",
        "needs": "logs:PutAccountPolicy"},
}


def named_by(resource: dict) -> dict[str, str]:
    """The request members a resource is named by, each with the ARN variable it fills, or itself for one naming the
    resource whole; the whole member where an ARN is at any depth of it (`Rules[]` for `Rules[].**.ARN`)."""
    members = {member: variable for variable, member in resource.get("fill", {}).items()}
    for member in [*resource.get("find", []), *([resource["arn"].split(".**.")[0]] if "arn" in resource else [])]:
        members.setdefault(member, member)
    return members


def read_beside(resource: dict) -> set[str]:
    """The request members that say, beside those naming it, which resource a request is for: of what kind it is (`when`,
    `unless`: the `Type` of a load balancer), whose (`account`: the `OwnerAccount` of a snapshot) and in which catalog
    (`catalog`)."""
    return {*resource.get("when", ()), *resource.get("unless", ()),
            *({resource["account"]} if "account" in resource else ()),
            *({resource["catalog"]["member"]} if "catalog" in resource else ())}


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


# The path of a key read from the names of the request's own members.
OWN_NAMES = "*()"


def condition_reads(condition_keys: dict) -> dict[str, dict[str, list[str]]]:
    """The members each call's request gives each condition key: those read for it, and those naming the source whose
    value it takes where they are left out (`sourceMembers`): `Engine`, and the `DBSnapshotIdentifier` of a restore. A
    key read from the names the request itself has (`*()`) is given by the one that is its value (`memberValues`):
    `eks:kubeApiServerConfig`, by `kubeApiServerConfig`."""
    values = condition_keys.get("memberValues", {})
    sources = {call: {key: [name for resource in source["sources"]
                            for name in (*resource.get("fill", {}).values(), *resource.get("find", ()),
                                         *([resource["arn"]] if "arn" in resource else ()))]
                      for key, source in keys.items()} for call, keys in condition_keys.get("sourceMembers", {}).items()}
    return {call: {key: [*(name for path in paths
                           for name in (values.get(call, {}).get(key, ()) if path == OWN_NAMES else (path,))),
                         *sources.get(call, {}).get(key, ())] for key, paths in keys.items()}
            for call, keys in condition_keys["members"].items()}


def conditions(keys: dict[str, list[str]], named: Collection[str], properties: list[str],
               inputs: dict[str, str] | None = None,
               held: Callable[[str, list[str]], list[str] | None] = lambda name, steps: None,
               around: Collection[str] = ()) -> dict[str, str]:
    """The property giving each member the condition keys read, besides those naming the resource: a member of the
    SDK's input, as `inputs` names the one at a path of the wire, a list as `Layers[]`. One inside a structure is given
    where the structure's property has it, by its own name, letter case aside, and at its own place (`held`), or, in a
    structure that is no property but holds the type's own (`around`), where that property has it, and one that a patch
    operation changes by the path it names (`patchOperations[path=/name].value`)."""
    by_name = {name.lower(): name for name in properties}
    found, inside = {}, {}
    for path in sorted({each for paths in keys.values() for path in paths
                        for each in entry_members((inputs or {}).get(path, path))}):
        if "#" in path:
            # A key of a field of a JSON document needs the document, which the request sends as text.
            document = path.partition("#")[0]
            if (given := by_name.get(document.lower())) is not None and document not in named:
                found[document + "#"] = given
            continue
        if (patch := PATCHED.match(path)) is not None:
            name, *steps = patch["path"].split("/")
            given = by_name.get(name.lower())
            place = [] if not steps else held(given, steps)
            if given is not None and place is not None:
                found[path] = "/".join((given, *place))
            continue
        listed = path.endswith(".*")
        member = path.removesuffix(".*")
        name, *steps = member.split(".")
        given = by_name.get(name.lower())
        if given is None and steps and name in around:
            given, steps = by_name.get(steps[0].lower()), steps[1:]
        if given is None or member in named:
            continue
        if not steps or steps == ["Value"] and held(given, steps) is None:
            # EC2 takes the new value of an attribute in a structure of its own: `DisableApiTermination.Value`.
            found[member + LISTED * listed] = given
        elif (place := held(given, steps)) is not None:
            if "*" in steps:
                inside.setdefault((name, given), {})[member + LISTED * listed] = steps, place
            else:
                found[member + LISTED * listed] = "/".join((given, *place))
    for (name, given), members in inside.items():
        if all(steps == place for steps, place in members.values()):
            # A list of structures named as the request's is given whole, as each of its entries has a value, and what
            # surrounds the list with it.
            found = {member: place for member, place in found.items()
                     if place.split("/") != [given, *member.removesuffix(LISTED).split(".")[1:]]}
            found[name] = given
        else:
            found |= {member.replace(".*", LISTED): "/".join((given, *place)).replace("/*", LISTED)
                      for member, (_, place) in members.items()}
    return dict(sorted(found.items()))


def given_whole(changed: dict[str, str], cases: Collection[str], keys: dict[str, list[str]],
                inputs: dict[str, str] | None) -> dict[str, str]:
    """`changed`, with a structure that one key reads several members of together (`cases`, its keys) in place of those
    of its members: a request sends a structure whole, so the member that changes comes with the others, as the
    `Version` of a `LaunchTemplate` with the `LaunchTemplateId` of another."""
    whole = dict(changed)
    for key in cases:
        structures: dict[str, list[str]] = {}
        for path in keys.get(key, ()):
            member = (inputs or {}).get(path, path)
            if "." in member and member in changed:
                structures.setdefault(member.partition(".")[0], []).append(member)
        for structure, members in structures.items():
            given = {changed[member].partition("/")[0] for member in members}
            if len(members) > 1 and len(given) == 1 and all(
                    changed[member].partition("/")[2].split("/") == member.split(".")[1:] for member in members):
                for member in members:
                    whole.pop(member, None)
                whole[structure] = given.pop()
    return dict(sorted(whole.items()))


def passed_by_name(authorized: dict) -> dict[str, list[str]]:
    """The members of each call that name what its request passes, which needs an action beside the call's own: the
    `ConnectionName` of a CreateDatabase's `DatabaseInput.FederatedDatabase`, by glue:PassConnection."""
    found: dict[str, list[str]] = {}
    for namespace, operations in authorized.get("companions", {}).items():
        for name, companions in operations.items():
            named = {path.replace(".*", LISTED) for each in companions if each.get("named") for path in each["on"]}
            if named:
                found[f"{namespace}:{name}"] = sorted(named)
    return found


def dependent_actions(requests: dict, authorized: dict) -> dict[str, set[str]]:
    """The actions each call needs beside its own: those Floci asks for by what the request gives (`companions`) and those
    the Service Reference lists for it without saying when (`unreadActions`)."""
    found = {call: set(actions) for call, actions in requests.get("unreadActions", {}).items()}
    for namespace, operations in authorized.get("companions", {}).items():
        for name, companions in operations.items():
            found.setdefault(f"{namespace}:{name}", set()).update(each["action"] for each in companions)
    return found


def members_read(keys: dict[str, list[str]], inputs: dict[str, str] | None) -> set[str]:
    """The members the condition keys read, as `conditions` writes them, each also as the list it is in, or as the JSON
    document it is in (`RuleDefinition#`), and those that the value of a key is composed of, as `VPCId={VPC.VPCId}`."""
    paths = {each.replace(".*", LISTED) for found in keys.values() for path in found
             for named in re.findall(r"\{([^}]*)}", path) or [path]
             for each in entry_members((inputs or {}).get(named, named))}
    return paths | {path[:path.index(LISTED)] for path in paths if LISTED in path} \
        | {path[:path.index("#") + 1] for path in paths if "#" in path}


def said_apart(resource_type: str, operation: str, read: set[str]) -> dict[str, str]:
    """The property a page says gives each of the members `read` that it is not named as."""
    return {member: name for member, name in PAGES.get((resource_type, operation), {}).get("reads", {}).items()
            if member in read}


def entry_members(path: str) -> list[str]:
    """The member at a path, with what tells the entry it is in from others: `Variables.*(name).value`, by `name`. A
    list counted (`NodeGroupConfiguration.count()`, `PreferredAvailabilityZones.distinct()`) is the list, and one asked
    whether the request gives it (`source.buildspec.given()`) is the member."""
    path = path.removesuffix(".count()").removesuffix(".distinct()").removesuffix(".given()")
    return [ENTRY.sub(".*", path), *(ENTRY.sub(".*", path[:entry.start()]) + f".*.{entry[1]}"
                                     for entry in ENTRY.finditer(path))]


def unread(cases: dict[str, list[dict]], member: str) -> bool:
    """Whether the cases of a call's keys read of the member only whether the request has it: the `AuthToken`, by
    `elasticache:AuthTokenEnabled`."""
    accepted = [case["when"][member] for each in cases.values() for case in each if member in case["when"]]
    return bool(accepted) and all(set(values) <= {"*", ""} for values in accepted)


def named_as(names: Collection[str], member: str, holder: str = "", alike: bool = False) -> str | None:
    """The one of the names that a request's member has, letter case aside. Of two names that are `alike`, it is also
    the one the member has beside that of the structure `holder` it is in (`Name`, for the `RegistryName` of a registry),
    or the only one naming the thing that the member takes any identifier of (`GuardrailProfileArn`, for
    `guardrailProfileIdentifier`)."""
    found = [name for name in names if name == member] or [name for name in names if name.lower() == member.lower()]
    if not found and alike:
        found = [name for name in names if holder + name.lower() == member.lower()] or [
            name for name in names if member.endswith("Identifier") and named_after(name) == named_after(member)]
    return found[0] if found and (len(found) == 1 or not alike) else None


def holding(shapes: dict[str, dict], resource_type: str,
            alike: bool = False) -> Callable[[str, list[str]], list[str] | None]:
    """The steps below a property of the type that the steps below a request's member are (`named_as`), `*` for each
    entry of a list, `{}` for each of a map and its key for one of them, or None where it has none of them."""
    def held(name: str, steps: list[str]) -> list[str] | None:
        shape = shapes.get(resource_type, {}).get("members", {}).get(name)
        place, holder = [], name or ""
        for step in steps:
            shape = shapes.get(shape, {})
            if step in ENTRIES:
                kind, entry = ENTRIES[step]
                place.append(step)
                shape = shape.get(entry) if shape.get("type") == kind else None
                continue
            if shape.get("type") == "map":
                # The key of the entry, which a template writes as the request does: `Options/awslogs-group`.
                place.append(step)
                shape = shape.get("value")
                continue
            members = shape.get("members", {})
            own = named_as(members, step, thing(holder, KINDS), alike)
            place.append(own)
            shape, holder = members.get(own), own or ""
        return place if shape is not None else None
    return held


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
    if not operations[call]["types"] and not any(map(named_by, resources)):
        # It names no resource: the call is checked on every one, or on the one AWS is recorded to refuse it on.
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


def is_part(name: str) -> bool:
    """Whether the name is that of a part of a property, `StreamSpecification/ResourcePolicy`, or of each entry of one,
    known by the member in brackets: `Replicas[Region]/ResourcePolicy`."""
    return "/" in name


def parts(action: str, other: str) -> bool:
    """Whether the action takes away what the other gives the resource, by their names:
    RemoveSourceIdentifierFromSubscription, for AddSourceIdentifierToSubscription."""
    name, joins = action.split(":")[1], other.split(":")[1]
    return any(joins.startswith(verb) and name.startswith(opposite)
               and name.removeprefix(opposite).replace("From", "") == joins.removeprefix(verb).replace("To", "")
               for verb, opposite in OPPOSITES.items())


def singular(name: str) -> str:
    """The name of one of what the name says there are several of."""
    name = re.sub("(?<=x|s)es$", "", name.lower().removesuffix("ies") + "y" * name.lower().endswith("ies"))
    return name if name.endswith("ss") else name.removesuffix("s")


class Api:
    """An API whose calls are authorized as the method of their request, named as the service its types are of."""

    def __init__(self, model: dict):
        self.version = f"rest-json/{model['apiVersion']}"
        self.namespace = model["credentialScope"]
        self.actions = {f"{self.namespace}:{name}": f"{self.namespace}:{operation['method']}"
                        for name, operation in model["operations"].items()}

    def calls(self, action: str) -> list[str]:
        return sorted(call for call, method in self.actions.items() if method == action)


def required_members(shapes: dict[str, dict], held: dict, above: tuple[str, ...] = ()) -> set[str]:
    """The path of each member that a value of the shape `held` has to have, those in others it has to have too."""
    found = set()
    for member in held.get("required", ()):
        name = held["members"][member]["shape"]
        if name in above:
            continue
        found.add(member)
        shape = shapes[name]
        inside = shapes[shape["member"]["shape"]] if shape["type"] == "list" else shape
        found |= {f"{member}.{each}" for each in required_members(shapes, inside, (*above, name))}
    return found


class Models:
    """The requests of the SDK's calls, by the namespace that authorizes them: the client's, or its signature's."""

    def __init__(self, data: Path):
        self.requests: dict[str, dict[str, dict[str, list[str]]]] = {}
        self.secrets: set[tuple[str, str]] = set()
        self.required: dict[str, set[str]] = {}
        for client in sorted(path for path in data.iterdir() if path.is_dir()):
            version = latest_version(client)
            model = load_model(version) if version and service_model(version) else {"metadata": {}, "operations": {}}
            shapes = model.get("shapes", {})
            for name, operation in model["operations"].items():
                taken = shapes.get(operation.get("input", {}).get("shape"), {})
                given = taken.get("members", {})
                members = {member: list(shapes[held["shape"]].get("members", {})) for member, held in given.items()}
                for namespace in {client.name, model["metadata"]["endpointPrefix"],
                                  model["metadata"].get("signingName", client.name)}:
                    self.requests.setdefault(namespace, {}).setdefault(name, {}).update(members)
                    self.required.setdefault(f"{namespace}:{name}", set()).update(required_members(shapes, taken))
                    self.secrets |= {(f"{namespace}:{name}", member) for member, held in given.items()
                                     if shapes[held["shape"]].get("sensitive")}

    def members(self, call: str) -> dict[str, list[str]]:
        """The members of the call's request, each with those of the structure it is; none for a call the SDK lacks."""
        namespace, name = call.split(":")
        return self.requests.get(namespace, {}).get(name, {})

    def requires(self, call: str, member: str) -> bool:
        """Whether the call's request has to have the member, and what it is in."""
        return member.replace(LISTED, "") in self.required.get(call, ())

    def secret(self, call: str, member: str) -> bool:
        """Whether the SDK keeps the member of the call's request, or the structure it is in, out of its logs."""
        return (call, member.split(".")[0].removesuffix(LISTED)) in self.secrets


class Needs:
    """The action each handler cannot do without, or the ones it needs at least one of."""

    def __init__(self, permissions: dict, levels: dict, requests: dict, condition_keys: dict, tag_on_create: dict,
                 authorized: dict, routes: dict, properties: dict[str, list[str]],
                 members: Callable[[str], dict[str, list[str]]], shapes: dict[str, dict]):
        self.members = members
        self.shapes = shapes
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
        self.present = condition_keys.get("presentMembers", {})
        self.member_apis = condition_keys.get("memberApis", {})
        self.inputs = condition_keys.get("inputMembers", {})
        self.cases = condition_keys.get("memberCases", {})
        self.associated = condition_keys.get("associatedKeys", {})
        self.key_values = condition_keys.get("keyValues", {})
        self.condition_reads = condition_reads(condition_keys)
        self.passed = passed_by_name(authorized)
        self.dependent = dependent_actions(requests, authorized)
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
        page = PAGES.get((resource_type, operation), {})
        if "needs" in page:
            return [page["needs"], *page.get("with", ())]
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

    def written(self, resource_type: str, granting: dict[str, dict]) -> dict[str, dict[str, list[str]]]:
        """The properties each of an update's actions writes, those with a request of their own (`granting`, but for
        `beside`) aside, by what it does to them (`kind`)."""
        actions = self.needed(resource_type, UPDATE) if UPDATE in self.permissions[resource_type]["handlers"] else []
        if len(actions) < 2:
            return {}
        said = PAGES.get((resource_type, UPDATE), {}).get("writes", {})
        told = {action: {each for each in self.properties[resource_type] if self.tells(resource_type, action, each)}
                for action in actions}
        entry = self.permissions[resource_type]
        tags = entry.get("tagging", {}).get("property", "") if "tag" in self.tagging(resource_type) else ""
        aside = {*entry["identifier"], tags.removeprefix("/properties/"),
                 *(each for each, needs in granting.items() if {"give", "take"} & needs.keys())} \
            - {*self.beside(resource_type, granting)}
        known = {each: said[each] if each in said else self.writers(resource_type, each, told)
                 for each in (*self.properties[resource_type], *filter(is_part, said)) if each not in aside}
        found: dict[str, dict[str, list[str]]] = {}
        for action in actions:
            for each in known:
                if action in known[each]:
                    found.setdefault(self.kind(resource_type, action, each, known[each]), {}).setdefault(
                        action, []).append(each)
        return found

    def kind(self, resource_type: str, action: str, property_name: str, writers: list[str]) -> str:
        """Whether the action gives the property a value (`writes`) or only takes away (`takes`), and as the only one
        that takes an entry of a list away (`drops`), where none of the `writers` puts the list as a whole. What enables
        a stage takes it from the `DisableInboundStageTransitions`, but gives a switch of such a name a value."""
        off = property_name.startswith(LOSING)
        losing = [each for each in writers if each.split(":")[1].startswith(LOSING) != off]
        if action not in losing or len(losing) == len(writers) or off and not self.lists(resource_type, property_name):
            return "writes"
        whole = any(self.updates(name) and not self.named_after(resource_type, name, property_name)
                    for each in writers if each not in losing for name in self.names(resource_type, each))
        return "takes" if whole else "drops"

    def shape(self, resource_type: str, property_name: str) -> dict:
        """What the type's schema says of the property, as far as its shapes are known."""
        return self.shapes.get(self.shapes.get(resource_type, {}).get("members", {}).get(property_name), {})

    def lists(self, resource_type: str, property_name: str) -> bool:
        """Whether the property is known to be a list."""
        return self.shape(resource_type, property_name).get("type") == "list"

    def writers(self, resource_type: str, property_name: str, told: dict[str, set[str]]) -> list[str]:
        """Those of an update's actions that write the property, or none where nothing says so."""
        if not any(property_name in properties and self.sure(resource_type, action, property_name)
                   for action, properties in told.items()):
            return []
        found = [action for action, properties in told.items() if property_name in properties or not properties and any(
            self.updates(name)
            and without_type(resource_type, without_verb(name)).startswith(self.said(resource_type, property_name))
            for name in self.names(resource_type, action))]
        return [action for action in told if action in found or any(parts(action, other) for other in found)]

    def sure(self, resource_type: str, action: str, property_name: str) -> bool:
        """Whether an action that tells of the property writes it, and does not only take one: PromoteReadReplica has
        the `BackupRetentionPeriod` that the replica gets."""
        return any(self.updates(name) or name.startswith(WRITING)
                   or self.named_after(resource_type, name, property_name)
                   for name in self.names(resource_type, action))

    def tells(self, resource_type: str, action: str, property_name: str) -> bool:
        """Whether a call of the action has a member of the property's name or is named after it. A member of one that
        starts or ends something of its own is of that: StartPipelineExecution has the `variables` of a run."""
        return any(self.named_after(resource_type, name, property_name) or not name.startswith(OF_ITS_OWN)
                   and self.has_member(resource_type, f"{action.split(':')[0]}:{name}", property_name)
                   for name in self.names(resource_type, action))

    def named_after(self, resource_type: str, name: str, property_name: str) -> bool:
        """Whether the call is named after the property, or after what it turns on: EnableHttpEndpoint is written by the
        call of its name and by DisableHttpEndpoint."""
        return any(self.same(resource_type, without_verb(name), each)
                   or singular(without_type(resource_type, without_verb(name))) == singular(each)
                   for each in {property_name, property_name.removeprefix("Enable")} - {""})

    def has_member(self, resource_type: str, call: str, property_name: str) -> bool:
        """Whether the call's request has a member of the property's name, at its top or where it holds the type's."""
        members = self.members(call)
        inside = [each for member, held in members.items() if singular(member) in {*nouns(resource_type), "option"}
                  for each in held]
        return any(self.same(resource_type, member, property_name)
                   or singular(entries(member) or member) == singular(property_name) for member in (*members, *inside))

    def same(self, resource_type: str, name: str, other: str) -> bool:
        """Whether both names say the same but for their form, or for how they name it. A document is one, and not the
        several that a name says there are: `Policies` is none of a PolicyDocument."""
        several = {each.lower() != singular(each) for each in (name, other)}
        return any(self.said(resource_type, name, ends) == self.said(resource_type, other, ends)
                   for ends in ((KINDS, NAMING) if len(several) == 1 else (NAMING,)))

    @staticmethod
    def said(resource_type: str, name: str, ends: Collection[str] = KINDS) -> str:
        """What a name says beside the type: `code`, of FunctionCode, and `functionconfig`, of FunctionConfig."""
        return without_type(resource_type, thing(name, ends)) or without_type(resource_type, singular(name)) \
            or singular(name)

    def names(self, resource_type: str, action: str) -> list[str]:
        """The names of the calls the action authorizes that may change a resource of the type there is."""
        calls = [call.split(":")[1] for call in self.calls_of(resource_type, action)] or [action.split(":")[1]]
        if self.api(resource_type):
            return [name for name in calls if without_verb(name) in nouns(resource_type)]
        made = self.makes(resource_type, action, CREATE) \
            and self.does(resource_type, action, CREATE) & nouns(resource_type)
        return [] if made else [name for name in calls if not self.of_another(name, resource_type)]

    @staticmethod
    def updates(name: str) -> bool:
        return name.startswith(VERBS[UPDATE])

    @staticmethod
    def of_type(name: str, resource_type: str) -> bool:
        return without_verb(name).startswith(tuple(nouns(resource_type)))

    def of_another(self, name: str, resource_type: str) -> bool:
        """Whether the call is named after another type of the service, and not after this one or what this one is, as a
        ReplicaKey is a Key."""
        said = without_verb(name)
        named = max((noun for other in self.properties if service_of(other) == service_of(resource_type)
                     for noun in nouns(other) if said.startswith(noun)), key=len, default="")
        return not any(noun.endswith(named) for noun in nouns(resource_type))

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
                calls = self.calls_of(resource_type, action)
                if self.api(resource_type):
                    # An HTTP method authorizes calls on every type of the API: the one meant is on this.
                    calls = [page["call"]] if action in own and "call" in page else [
                        call for call in calls if without_verb(call.split(":")[1]) in nouns(resource_type)]
                for call in calls or [action]:
                    name = call.split(":")[1]
                    verb = next((verb for verb in giving + taking if name.startswith(verb)), "")
                    # The one action a page says a create needs for a property is that, whatever its name starts with.
                    alone = operation == CREATE and (action,) in page.get("own", {}).values()
                    if not alone and (not verb or operation == CREATE and verb in taking):
                        continue
                    said = name.removeprefix(verb).lower()
                    kind = CREATE if operation == CREATE else "give" if verb in giving else "take"
                    for each in (*self.properties[resource_type], *filter(is_part, page.get("own", {}))):
                        if each not in identifier and each not in page.get("covers", ()) and (
                                action in page["own"][each] if each in page.get("own", {})
                                else said in {noun + stem(each) for noun in ("", *nouns(resource_type))}):
                            unless = page.get("unless", {}).get(each)
                            if each in page.get("elsewhere", {}):
                                members = page["elsewhere"][each] if operation == UPDATE else {}
                                found.setdefault(each, {}).setdefault(kind, []).append(
                                    {"action": action, "call": call, **({"members": members} if members else {}),
                                     **({"unless": unless} if unless else {}), "apart": True})
                                continue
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

    def beside(self, resource_type: str, granting: dict[str, dict]) -> list[str]:
        """The properties of `granting` whose giving action a request of the update needs beside its own, and which is not
        that of another one of its requests."""
        updates = self.of(resource_type)[0].get(UPDATE, ())
        dependent = set().union(*(self.dependent.get(need.get("call"), ()) for need in updates)) \
            - {need["action"] for need in updates}
        return sorted(each for each, needs in granting.items()
                      if any(need["action"] in dependent for need in needs.get("give", ())))

    def creating(self, resource_type: str, granting: dict[str, dict]) -> dict[str, list[dict]]:
        """The needs of a create with a property that its own request does not take, by the actions named after it."""
        if CREATE not in self.permissions[resource_type]["handlers"] or self.api(resource_type):
            return {}
        needed = self.needed(resource_type, CREATE)
        made = [call for action in needed for call in self.calls_of(resource_type, action) or [action]]
        if not any(self.members(call) for call in made):
            return {}
        aside = {*self.permissions[resource_type]["identifier"],
                 *PAGES.get((resource_type, CREATE), {}).get("covers", ()),
                 *(each for each, needs in granting.items() if CREATE in needs)}
        said = PAGES.get((resource_type, CREATE), {}).get("writes", {})
        found: dict[str, list[dict]] = {}
        for each in self.properties[resource_type]:
            if each in aside or each not in said and any(self.has_member(resource_type, call, each) for call in made):
                continue
            for action in self.writing(resource_type, CREATE):
                call = next((call for call in self.calls_of(resource_type, action) or [action]
                             if not (name := call.split(":")[1]).startswith(LOSING)
                             and (action in said.get(each, ()) or self.named_after(resource_type, name, each))),
                            None)
                if call and action not in needed:
                    found.setdefault(each, []).append({
                        **self.request(resource_type, CREATE, action, call),
                        **({"apart": True} if self.apart(resource_type, call) else {})})
        return found

    def apart(self, resource_type: str, call: str) -> bool:
        """Whether the call acts on another kind of resource than the ones creating the type makes. The method that
        authorizes a call of API Gateway says nothing of those, so for one of its types it is whether that is another
        than the call creating it is checked on: a stage is made on the `Stages` of its API and changed on the `Stage`.
        """
        calls = (call, *(need.get("call", "") for need in self.of(resource_type)[0].get(CREATE, ())))
        requests = [(each.split(":")[0], self.requests.get(each, {})) for each in calls]
        types = [{(service, name) for name in (
                    (resource["type"] for resource in request.get("resources", ()) if "type" in resource)
                    if self.api(resource_type) else request.get("types", ()))} for service, request in requests]
        made = set().union(*types[1:])
        return bool(types[0] and made) and not types[0] & made

    def part(self, resource_type: str, member: str, alike: bool = False) -> str | None:
        """The part of a property that gives a request member inside structures, where the type's schema has a property
        and structures of the same names: `Export/DataQuery/QueryStatement` the `Export.DataQuery.QueryStatement` of a
        Data Exports request, `ComputeEnvironmentOrder[]/ComputeEnvironment` the
        `computeEnvironmentOrder[].computeEnvironment` of a job queue's. Of names that are `alike`, the structure may
        also be the type itself or its options, whose members are properties (`webhook.targetPipeline`, of a Webhook with
        a `TargetPipeline`), or the thing that the one property is (`SchemaId.SchemaName`, by `Schema/SchemaName`)."""
        name, *steps = re.sub(r"\[]|{}", lambda each: ".*" if each[0] == LISTED else ".{}", member).split(".")
        properties = self.properties[resource_type]
        if not alike:
            given = named_as(properties, name)
        elif steps and singular(name) in {*nouns(resource_type), "option"}:
            given, steps = named_as(properties, steps[0], singular(name), alike), steps[1:]
            if given is not None and steps in ([], ["*"]):
                return given
        else:
            same = [each for each in properties if thing(each, KINDS) == thing(name, (*KINDS, *NAMING))]
            given = same[0] if len(same) == 1 else None
        place = holding(self.shapes, resource_type, alike)(given, steps) if steps else None
        if not place:
            return None
        # A list of values is given as a whole.
        return "/".join((given, *place)).removesuffix("/*").replace("/*", LISTED).replace("/{}", "{}")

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
            # The one a page gives a member of: the PutBucketInventoryConfiguration of `s3:PutInventoryConfiguration`.
            call = next((call for call in calls if said_apart(resource_type, operation, members_read(
                self.condition_keys.get(call, {}), self.inputs.get(call)))), None)
        if call is None:
            return {"action": action}
        identifier = [name for name in self.permissions[resource_type]["identifier"] if "/" not in name]
        properties = self.properties[resource_type]
        properties = properties if operation == CREATE else list(dict.fromkeys(identifier + properties))
        api = self.api(resource_type)
        resources = [resource for resource in self.requests[call]["resources"]
                     if api is None or api.version in resource.get("apis", [api.version])]
        # A tag request that says of what kind the resource is names it as that kind does: the `ResourceId` of an
        # AddTagsToResource with the `ResourceType` "Document" is the document's `Name`.
        kinds = [resource for resource in resources if operation in ("tag", "untag") and "when" in resource
                 and all(None not in values for values in resource["when"].values())
                 and resource.get("type", "").lower() in nouns(resource_type)]
        fixed = {member: values[0] for resource in kinds for member, values in resource["when"].items()}
        naming = [by_step(members) for members in map(named_by, kinds or resources) if members]
        others = {noun for other in self.properties if service_of(other) == service_of(resource_type)
                  for noun in nouns(other)} - nouns(resource_type)
        single = operation != CREATE and len(naming) == 1 and all(
            named_after(variable) not in others and may_name(resource_type, member, variable)
            for member, variable in naming[0].items())
        alone = page.get("alone")
        asked = {member.lower() for each in naming for member in each}
        members = {}
        for each in naming:
            by_property, by_identifier = giving(each, properties, False), giving(each, identifier, single)
            by_property, by_identifier = (
                {member: name for member, name in found.items()
                 if name.lower() != each[member].lower() or not of_another(resource_type, member, name, asked)}
                for found in (by_property, by_identifier))
            if operation == DELETE:
                # Nobody gives a delete its properties: the stack may hold what a request member is named as.
                by_property = {member: name for member, name in by_property.items()
                               if name in identifier or name.lower() == member.removesuffix("[]").lower()}
            # A create makes the identifier, so `parentId` is the parent's there and not what the variable is named as.
            members |= by_identifier | by_property if operation == CREATE else by_property | by_identifier
        members = {member: name for member, name in members.items()
                   if alone in (None, name) and member not in page.get("open", ())}
        members |= {member: name for member, name in page.get("members", {}).items()
                    if any(member in each for each in naming)}
        if operation in VERBS:
            # `Name`, `Id` or `Arn` alone is the type's own: `StreamName` of a Stream, `SecurityGroupId` of a
            # SecurityGroup.
            own = {noun + name.lower(): name for noun in nouns(resource_type) for name in ("Name", "Id", "Arn")
                   if name in (properties if operation == CREATE else identifier)}
            known = {variable for each in naming for member, variable in each.items() if member in members}
            members |= {member: own[name] for each in naming for member, variable in each.items()
                        for name in (member.lower(), variable.lower()) if variable not in known and name in own}
        elif operation in ("tag", "untag"):
            # Its own ARN beside what holds it: `ResourceArn` and `InstanceArn` of the TagResource of SSO.
            arns = {noun + "arn" for noun in nouns(resource_type)}
            own = next((name for name in identifier if name.lower() in arns), None)
            if own and any("ResourceArn" in each for each in naming):
                members.setdefault("ResourceArn", own)
        # What a request names the resource through, the `ResourceId` of a TagOptionAssociation or the `NamedQueryId` of
        # a query in a workgroup, is the property of that name, or the `Id` of a type whose name ends as the member's:
        # `AssociationId` of a SubnetRouteTableAssociation. A field of a structure is the property of its own name: the
        # `InstanceGroups[].InstanceGroupId` of ModifyInstanceGroups.
        reaching = {each["through"] for each in self.requests[call]["resources"] if "through" in each}
        given = {name.lower(): name for name in (properties if operation == CREATE else identifier)}
        members |= {member: given[named.lower()] for member in sorted(reaching)
                    if (named := member.split(".")[-1]).lower() in given}
        if operation != CREATE and identifier == ["Id"]:
            members |= {member: "Id" for member in sorted(reaching) if member.endswith("Id") and any(
                noun.endswith(member.removesuffix("Id").lower()) for noun in nouns(resource_type))}
        if operation in ("tag", "untag") and len(identifier) == 1:
            # The `ResourceId` of the TagResource of EFS and Organizations is the id of whatever of theirs is tagged.
            members |= {member: identifier[0] for member in reaching.union(*(naming if kinds else ())) & {"ResourceId"}}
        asked = reaching.union(*map(named_by, resources))
        if operation in (CREATE, UPDATE):
            # The property that has it at its own place is a better source than one named as the thing, but for the
            # identifier of what an update is of: `Export.ExportArn`, of an Export.
            members |= {member: part for member in sorted(asked.difference(page.get("open", ())))
                        if (part := self.part(resource_type, member)) is not None
                        and (operation == CREATE or members.get(member) not in identifier
                             or singular(re.split(r"\W+", member)[-2]) not in nouns(resource_type))}
            members |= {member: part for member in sorted(asked.difference(members, page.get("open", ()))) if "." in member
                        and (part := self.part(resource_type, member, alike=True)) is not None}
        members |= {member: name for member, name in page.get("members", {}).items() if member in asked}
        if operation in VERBS and alone is None:
            # Said by the property of its own name, or at its own place.
            by_name = {name.lower(): name for name in properties}
            beside = {member for resource in resources
                      if not {*named_by(resource), resource.get("through")} & {*page.get("open", ())}
                      for member in read_beside(resource)} - members.keys()
            members |= {member: given for member in sorted(beside)
                        if (given := by_name.get(member.lower()) or operation != DELETE and self.part(
                            resource_type, member))}
        listed = self.requests[call].get("targets", {}).get("member")
        given = page.get("members", {}).get(listed) or next(
            (name for name in identifier if len(identifier) == 1 and name.endswith("Id")), None)
        if listed and operation != CREATE and given:
            members[listed] = given
        named = {step for member in members for step in (member, member.split(".")[0])}
        # A key says of a member whether the request has it, so every request that does is given it.
        present = {key: [member] for key, member in self.present.get(call, {}).items()}
        apis = self.member_apis.get(call, {})
        keys = {key: [path for path in paths if api is None or api.version in apis.get(path, [api.version])]
                for key, paths in (self.condition_keys.get(call, {}) | present).items()}
        always = {key for key in keys if operation == CREATE or key in present or key in self.associated.get(call, {})}
        reads = self.condition_reads.get(call, {}) | present
        # The structure of a request whose members are the type's properties: `LoggingConfiguration`, by its
        # `ResourceArn`.
        around = {member.split(".")[0] for member, given in members.items()
                  if member.count(".") == 1 and member.split(".")[1] == given}
        read, changed = (conditions({key: reads[key] for key in chosen}, named, properties, self.inputs.get(call),
                                    holding(self.shapes, resource_type), around) if operation in (CREATE, UPDATE) else {}
                         for chosen in (always, keys.keys() - always))
        if operation in (CREATE, UPDATE):
            read |= {member: part for member in self.passed.get(call, ())
                     if (part := self.part(resource_type, member)) is not None}
        apart = said_apart(resource_type, operation, members_read(keys, self.inputs.get(call)))
        if operation == UPDATE:
            changed = given_whole(changed | apart, self.cases.get(call, ()), keys, self.inputs.get(call))
        if operation == CREATE:
            read = dict(sorted((read | apart).items()))
            # A service that is itself one of the values of a key its request gives makes nothing of another: the
            # `Engine` of the CreateDBInstance of a DocDB type, by `rds:DatabaseEngine`, is `docdb`.
            own = service_of(resource_type).lower()
            fixed |= {member: own for key, paths in self.condition_keys.get(call, {}).items()
                      if own in self.key_values.get(key, ()) for member in paths if member not in read}
        tagged = self.tagged_creates.get(call, {}) if operation == CREATE else {}
        through = [each for each in tagged.get("taggedThrough", ()) if api is None or api.version in each["apis"]]
        return {"action": action, "call": call, **({"members": members} if members else {}),
                **({"fixed": fixed} if fixed else {}),
                **({"conditions": read} if read else {}),
                **({"changed": changed} if changed else {}),
                **({"oneOf": ONE_ATTRIBUTE[call]} if changed and call in ONE_ATTRIBUTE else {}),
                **{given: [*page[given][action]] for given in ("with", "without") if action in page.get(given, {})},
                **({"requestTags": True} if tagged.get("requestTags") else {}),
                **({"tagsIncluded": True} if tagged and not tagged["tagging"] and not through else {})}

    def enter(self, resource_type: str, update: list[dict], written: dict[str, dict[str, list[str]]],
              granting: dict[str, dict[str, list[dict]]], creating: dict[str, list[dict]]) -> None:
        """Gives the needs of an update, and of a create with a property its request does not take, what they name in the
        properties that their action writes (`entered`)."""
        own = [(name, CREATE, need) for name, needs in creating.items() for need in needs]
        own += [(name, kind, need) for name, kinds in granting.items() for kind, needs in kinds.items() for need in needs]
        writes: dict[str, set[str]] = {}
        for name, action in (*((name, action) for by_action in written.values() for action, names in by_action.items()
                               for name in names), *((name, need["action"]) for name, _, need in own)):
            writes.setdefault(action, set()).add(name)
        for kind, need in (*((UPDATE, need) for need in update), *((kind, need) for _, kind, need in own)):
            self.entered(resource_type, need, writes.get(need["action"], ()), kind == CREATE)

    def entered(self, resource_type: str, need: dict, written: Collection[str], creating: bool) -> None:
        """Gives a need the members of its request that name what it adds to a property or takes away from it: the entries
        of a list (`AddSubnetIds[]`, by `SubnetIds`), and what a property it is there to write (`written`) names, as the
        one volume of an AttachVolume (`VolumeId`, by `Volumes[]/VolumeId`). A request that is not known to name the
        resource is checked on that one, and would be on these alone, so it is given none unless they are checked apart
        from it, as those of a create are (`creating`), which takes nothing away."""
        call = need.get("call")
        if call not in self.requests:
            return
        losing = need["action"].split(":")[1].startswith(LOSING)
        left = {*PAGES.get((resource_type, UPDATE), {}).get("open", ())}
        by_name = {name.lower(): name for name in self.properties[resource_type]}
        found: dict[str, dict[str, str]] = {}
        # An ARN of a kind the request names by another property already is no other thing: the topic of a vault.
        naming = {member for member, name in need.get("members", {}).items()
                  if name.lower() == singular(name) and re.split(r"\W", name)[0] not in written}
        own = nouns(resource_type) | {resource["type"].lower() for resource in self.requests[call]["resources"]
                                      if "type" in resource and named_by(resource) and {*named_by(resource)} <= naming}
        for resource in self.requests[call]["resources"]:
            if resource.get("action", need["action"]) != need["action"] or {
                    kind.lower() for kind in resource.get("types", [resource.get("type", "")])} <= own:
                continue
            for member in {*named_by(resource), *filter(None, [resource.get("through")])} - left:
                change = re.fullmatch(r"(?:([Aa]dd)|[Rr]emove)[A-Z].+\[]|.+To(?:(Add)|Remove)\[]", member)
                if change:
                    given = by_name.get(entries(member.removesuffix(LISTED)).lower())
                    kind = "added" if change[1] or change[2] else "taken"
                else:
                    given = self.entry(resource_type, member, written)
                    # What disables a stage adds it to the `DisableInboundStageTransitions`.
                    kind = "taken" if given and not creating and losing != given.startswith(LOSING) else "added"
                # A property may say itself what to add: the `AddSubnetIds` of a TransitGatewayVpcAttachment.
                # The list of a member's name may be another than the one written, as a pipeline's `Stages` is.
                said = need.get("members", {}).get(member)
                if given and (said in (None, given.split("[")[0]) or singular(said) != said.lower()
                              and said not in written and given.split("[")[0] in written):
                    found.setdefault(kind, {})[member] = given
        named = {member: name for member, name in need.get("members", {}).items()
                 if not any(member in members for members in found.values())}
        if named or creating:
            need |= {"members": named} if "members" in need else {}
            need |= {kind: dict(sorted(members.items())) for kind, members in sorted(found.items())}

    def entry(self, resource_type: str, member: str, written: Collection[str]) -> str | None:
        """What gives a member that a request has once the thing of that name which one of the `written` properties holds:
        each of a list of them (`PermissionArns`, for a `permissionArn`), or the one member of its name that the
        property's structure, or each of a list of structures, has."""
        listed = [each for each in written if each.lower() != singular(each) == member.lower()]
        if listed or re.search(r"\W", member):
            return listed[0] if len(listed) == 1 else None
        places = [place for each in written for place in self.places(resource_type, each, member)]
        return places[0] if len(places) == 1 else None

    def places(self, resource_type: str, property_name: str, member: str) -> list[str]:
        """The parts of the property that are named as the member, in structures and in each of a list of them."""
        def below(shape: dict, path: str, seen: tuple[str, ...]) -> list[str]:
            found = []
            for name, held in shape.get("members", {}).items():
                if name.lower() == member.lower() and self.shapes[held]["type"] not in ("structure", "list", "map"):
                    found.append(f"{path}/{name}")
                elif held not in seen:
                    found += below(self.shapes[held], f"{path}/{name}", (*seen, held))
            return found
        shape = self.shape(resource_type, property_name)
        listed = self.lists(resource_type, property_name)
        return below(self.shapes.get(shape.get("member"), {}) if listed else shape,
                     property_name + LISTED if listed else property_name, ())

    def tagging(self, resource_type: str) -> dict[str, list[dict]]:
        """What giving the type's tags needs, and taking them away: the actions listed of the type's own service, as for
        its other requests (`needed`). An EMR Serverless application's list has `kms:TagResource` too, which acts on a
        key and gives the application no tags."""
        entry = self.permissions[resource_type]
        tagging = entry.get("tagging", {})
        listed = tagging.get("permissions", []) if "property" in tagging else []
        if self.unnamed_tags(resource_type):
            listed = [each for operation in (CREATE, UPDATE) for each in entry["handlers"].get(operation, [])]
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
        own = self.namespaces.get(service_of(resource_type), ())
        found = {kind: [each for each in requests if each["action"].split(":")[0] in own] or requests
                 for kind, requests in found.items()}
        said = PAGES.get((resource_type, "untag"), {}).get("needs")
        if said and listed:
            found.setdefault("untag", []).append(self.request(resource_type, "untag", said))
        return found

    def unnamed_tags(self, resource_type: str) -> str | None:
        """The pointer of the tags of a type whose schema has a property for them and says nothing of its tagging."""
        if "tagging" in self.permissions[resource_type]:
            return None
        return next((pointer for name, pointer in TAGS.items() if name in self.properties[resource_type]), None)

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
            if (operation == UPDATE and ASSUMES in entry["handlers"].get(operation, [])
                    and "needs" not in PAGES.get((resource_type, operation), {})):
                # Such as PeerRoleArn of a VPC peering connection: which of the changes that role makes is not listed.
                unasked[f"{resource_type} {operation}"] = "its handler may make the change as a role the template names"
                continue
            needed = self.needed(resource_type, operation) if operation in entry["handlers"] else None
            if needed:
                found[operation] = [self.request(resource_type, operation, action) for action in needed]
            elif needed is not None:
                unasked[f"{resource_type} {operation}"] = "its handler lists no action that changes something"
        return found | {kind: needs for kind, needs in self.tagging(resource_type).items() if needs}, unasked


def without_type(resource_type: str, name: str) -> str:
    """The name without the type's own that it starts with."""
    return name.removeprefix(max((noun for noun in nouns(resource_type) if name.startswith(noun)), key=len, default=""))


def without_verb(name: str) -> str:
    """What the name of a call says it does something to."""
    return singular(name[next((at for at, letter in enumerate(name) if at and letter.isupper()), 0):])


def thing(name: str, ends: Collection[str]) -> str:
    """What a property, a member of a request or a call is named after, without the `ends` it has."""
    name = singular(name)
    while end := next((end for end in ends if name.endswith(end) and name != end), None):
        name = singular(name.removesuffix(end))
    return name


def entries(member: str) -> str:
    """The list that a member of a request says what to add to or to take from, if it says so of one: `SubnetIds`, of
    AddSubnetIds."""
    change = re.fullmatch("(?:[Aa]dd|[Rr]emove)([A-Z].+)|(.+)(?:To(?:Add|Remove)|Updates)", member)
    return change and (change[1] or change[2]) or ""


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


def of_another(resource_type: str, member: str, variable: str, asked: Collection[str]) -> bool:
    """Whether the variable the request member fills is only named as the property is and names something else: `Id` is
    also what the ARN of an action names it by that an experiment template runs, and `ClusterName` what that of a
    multi-Region cluster does, where the request has a `ClusterName` beside its `MultiRegionClusterName`."""
    name, last = variable.lower(), member.removesuffix("[]").rsplit(".", 1)[-1].lower()
    return name in BARE and not may_name(resource_type, member, variable) \
        or name in asked and last != name and last.endswith(name)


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


def kept(need: dict, writes: dict[str, list[str]], requires: Callable[[str, str], bool]) -> list[str]:
    """The members of `changed` that the request has whatever else it changes. Of a type with several requests, one is
    known to be made for something else where that is written by no other: a DetachLoadBalancers has nothing else."""
    changed = need.get("changed", {})
    if "oneOf" in need or writes and need["action"] not in writes:
        return []
    others = {each for action, given in writes.items() if action != need["action"] for each in given}
    own = {*writes.get(need["action"], ())} - others
    return [member for member, given in changed.items() if requires(need["call"], member)
            and (not writes or "." in member or own - {re.split(r"[/\[{]", given)[0]})]


def removed(resource_type: str, written: dict, granting: dict, requires: Callable[[str, str], bool]) -> list[str]:
    """The properties that no action takes away that writes them."""
    valued = VALUED.get(resource_type, {})
    for name, member in valued.items():
        writing = [need["action"] for need in granting.get(name, {}).get("give", ())] or [
            action for action, given in written.get("writes", {}).items() if name in given]
        if not writing or member and not all(requires(action, member) for action in writing):
            raise ValueError(f"{resource_type}: {name} may be taken away by what writes it: {writing}")
    return sorted({*REMOVED.get(resource_type, {}).get("properties", ()), *valued})


def build(calls: dict, permissions: dict, requests: dict, condition_keys: dict, levels: dict, tag_on_create: dict,
          authorized: dict, routes: dict, properties: dict[str, list[str]],
          members: Callable[[str], dict[str, list[str]]] = lambda call: {},
          shapes: dict[str, dict] | None = None,
          secret: Callable[[str, str], bool] = lambda call, member: False,
          requires: Callable[[str, str], bool] = lambda call, member: False,
          read_only: dict[str, list[str]] | None = None) -> dict:
    types, left_out = {}, {f"provider {name}": "names its resource type by no constant" for name in calls["unread"]}
    reads = condition_reads(condition_keys)
    for resource_type, entry in calls["types"].items():
        handlers = permissions["types"][resource_type]["handlers"]
        found = {}
        for operation in entry["calls"]:
            made = request(operation, entry, handlers.get(operation, []), requests["operations"])
            if isinstance(made, str):
                left_out[f"{resource_type} {operation}"] = made
                continue
            keys = condition_keys["members"].get(made["call"], {})
            inputs = condition_keys.get("inputMembers", {}).get(made["call"])
            read = conditions(reads.get(made["call"], {}), made["members"], entry["properties"], inputs,
                              holding(shapes or {}, resource_type)) if operation == CREATE else {}
            read = dict(sorted((read | said_apart(resource_type, operation, members_read(keys, inputs))).items()))
            optional = set(made["members"].values()) - set(entry["required"]) if operation == CREATE else set()
            found[operation] = {**made, **({"conditions": read} if read else {}),
                                **({"generated": sorted(optional)} if optional else {})}
        if found:
            types[resource_type] = {**({"client": entry["client"]} if "client" in entry else {}),
                                    **({"account": entry["account"]} if "account" in entry else {}),
                                    "identifier": entry["identifier"], "operations": found}
    needs = Needs(permissions, levels, requests, condition_keys, tag_on_create, authorized, routes, properties, members,
                  shapes or {})
    unasked: dict[str, str] = {}
    for resource_type in properties:
        found, none = needs.of(resource_type)
        unasked |= none
        if found:
            entry = types.setdefault(resource_type, {"identifier": permissions["types"][resource_type]["identifier"]})
            entry["needs"] = found
            if "tag" in found and needs.unnamed_tags(resource_type):
                entry["tags"] = needs.unnamed_tags(resource_type)
            granting = needs.granting(resource_type)
            written = needs.written(resource_type, granting)
            entry |= written
            missing = [PAGES[page]["missing"] for page in ((resource_type, UPDATE), (resource_type, CREATE))
                       if "missing" in PAGES.get(page, {})]
            if missing:
                entry["missing"] = missing[0]
            gone = removed(resource_type, written, granting, requires)
            if gone:
                entry["removed"] = gone
            if granting:
                entry["granting"] = granting
            beside = needs.beside(resource_type, granting)
            if beside:
                entry["beside"] = beside
            creating = needs.creating(resource_type, granting)
            if creating:
                entry["creating"] = creating
            needs.enter(resource_type, found.get(UPDATE, []), written, granting, creating)
            for need in found.get(UPDATE, ()):
                if always := kept(need, written.get("writes", {}), requires):
                    need["kept"] = always
            updates = [*found.get(UPDATE, ()), *(need for each in granting.values() for kind in ("give", "take")
                                                 for need in each.get(kind, ()))]
            secrets = sorted({given for need in updates for member, given in need.get("changed", {}).items()
                              if secret(need["call"], member)
                              or unread(condition_keys.get("memberCases", {}).get(need["call"], {}), member)})
            if secrets:
                entry["secrets"] = secrets
    given = {name: assigned(types[name], (read_only or {}).get(name, []), requests["operations"])
             for name in sorted(types)}
    return {
        "_source": {
            "generator": "tools/aws/regen_cfn_handler_requests.py",
            "sources": [str(path.relative_to(REPO_ROOT)) for path in (*SOURCES, SURFACE, INVENTORY, PROPERTY_TYPES,
                                                                      REQUEST_PROPERTY_TYPES)]
            + ["botocore's service models, at the version of tools/aws/requirements.txt"],
            "note": "make cfn-handler-requests-check checks the file against its sources, and "
                    "cfn-handler-requests-verify the calls and action levels against AWS.",
        },
        "types": dict(sorted(types.items())),
        "assigned": {name: names for name, names in given.items() if names},
        "leftOut": dict(sorted(left_out.items())),
        "unasked": dict(sorted(unasked.items())),
        "refusals": calls["refusals"],
    }


def assigned(entry: dict, read_only: list[str], operations: dict) -> list[str]:
    """The properties among `read_only` that name the resource in a request of `entry`, or in its identifier, but for
    a name a create's request gives what it makes."""
    def named(part) -> set[str]:
        if isinstance(part, list):
            return set().union(*map(named, part))
        if not isinstance(part, dict):
            return set()
        return set(part.get("members", {}).values()).union(*map(named, part.values()))

    naming = {name for need in entry.get("needs", {}).get(CREATE, ()) for member, name in need.get("members", {}).items()
              if any(member in resource.get("fill", {}).values()
                     for resource in operations.get(need["call"], {}).get("resources", ()))}
    return sorted((named(entry) | set(entry["identifier"])) & set(read_only) - naming)


def provisioned_properties(column: int = 2) -> dict[str, list[str]]:
    """The properties a request may set of each type Floci provisions, or with `column` 1 those it may not, none for one
    AWS publishes no schema of."""
    surface = {}
    for line in SURFACE.read_text(encoding="utf-8").splitlines():
        if line and not line.startswith("#"):
            columns = line.split("\t")
            surface[columns[0]] = [name for name in columns[column].split(",") if name]
    return {resource_type: surface.get(resource_type, []) for resource_type in inventory_types(INVENTORY)}


def property_shapes() -> dict[str, dict]:
    """What each structure a property of a type holds has, of every type there are shapes for."""
    return {name: shape for path in (PROPERTY_TYPES, REQUEST_PROPERTY_TYPES)
            for name, shape in json.loads(path.read_text(encoding="utf-8"))["shapes"].items()}


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--check", action="store_true", help="offline: the table is what the vendored sources give")
    parser.add_argument("--output", type=Path, default=OUTPUT, help=argparse.SUPPRESS)
    parser.add_argument("--botocore-data", type=Path, default=None, help="botocore data directory")
    args = parser.parse_args(argv)
    models = Models(resolve_botocore_data(args.botocore_data)[0])
    built = build(*(json.loads(path.read_text(encoding="utf-8")) for path in SOURCES), provisioned_properties(),
                  models.members, property_shapes(), models.secret, models.requires, provisioned_properties(1))
    text = json_rows.render(built)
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
