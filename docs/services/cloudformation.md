# CloudFormation

`CreateStack` and `UpdateStack` return the accepted stack ID without waiting for resource provisioning to complete.
Provisioning runs in the existing background executor. Use stack status and events to observe completion or failure.
Request validation and concurrent-operation checks still run before the operation is accepted.

Resource provisioners can read `ProvisionContext.executionIdentity()` during an operation.
It contains the verified API caller, or the validated stack execution role, with the
captured session policies and permissions boundary. It contains no credentials.
The same identity is available through `CloudFormationExecutionScope.current()` for
delete and rollback handlers. Account-only internal requests and requests whose
signatures were not verified provide no identity through this interface. An extension
that requires authenticated authority must reject an absent identity. Executor reuse
and nested operations restore the preceding scope, including after a handler fails.

**Protocol:** Query (XML) — `POST http://localhost:4566/` with `Action=` parameter
**Endpoint:** `POST http://localhost:4566/`

## Mapping values

`Fn::FindInMap` preserves both string and list values from `Mappings`. Mapped lists
can feed list properties or a conditional `Fn::If` branch. `Fn::Select` and
`Fn::Join` preserve literal commas and empty list positions. This includes templates
that choose between mapped Availability Zones and `Fn::GetAZs`. AWS documents
both value types in the [Mappings syntax](https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/mappings-section-structure.html).

A fourth `{"DefaultValue": ...}` argument is returned when the top-level or second-level
key is not in the mapping, with or without the `AWS::LanguageExtensions` transform. The
default may be a string, a list or another intrinsic function, as described in the
[Fn::FindInMap reference](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/intrinsic-function-reference-findinmap.html).

## EC2 instance network placement

A changed `Tenancy`, `HostId` or `Affinity` of an `AWS::EC2::Instance` moves the instance with
`ModifyInstancePlacement`, for which a running one is stopped and started again. One that the template no longer has
leaves the instance where it is. A changed `KernelId` or `RamdiskId` stops and starts it as well. A stack whose
instance has `AdditionalInfo`, which AWS keeps for itself, fails, as on AWS, and so does one whose instance has a
`HostResourceGroupArn`, as Floci has no host resource groups.

The `SecurityGroups` of an `AWS::EC2::Instance` are the names of groups of the default VPC, or references to groups of
the template. As for `RunInstances`, a name the default VPC holds no group of and a `SubnetId` beside them are refused.
A change of them replaces the instance. The `SecurityGroups` of an `AWS::EC2::LaunchTemplate` are given the same way.

`AWS::EC2::Instance` uses the resolved `NetworkInterfaces` entry with `DeviceIndex`
`0` for its subnet, `GroupSet` security groups, launch-time
`AssociatePublicIpAddress` setting and `DeleteOnTermination`, and for its addresses:
`PrivateIpAddress`, `PrivateIpAddresses`, `SecondaryPrivateIpAddressCount`,
`Ipv6Addresses` and `Ipv6AddressCount`, as `RunInstances` does. Without it, those of
the launch template's primary interface apply. To attach an existing interface, specify its
`NetworkInterfaceId` instead of an address: it supplies its own security groups, stack deletion and
rollback detach it and preserve its address, and a `DeleteOnTermination` of true beside it is refused.
Changing or removing the resolved primary interface replaces the instance, including changes supplied
through parameters.
The prior declaration is restored on rollback. As specified by the
[CloudFormation instance contract](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-ec2-instance.html#cfn-ec2-instance-subnetid),
declare the subnet and security groups inside the interface when using
`NetworkInterfaces`; combining interfaces with instance-level `SubnetId`,
`PrivateIpAddress`, `Ipv6Addresses`, `Ipv6AddressCount`, `SecurityGroupIds` or
`SecurityGroups` is rejected when the instance is launched or an update changes its groups.
So is a launch template
that supplies security groups beside a declared primary interface, as
`RunInstances` refuses network interfaces beside the template's instance-level
groups. `SecurityGroupIds` override the groups a launch template puts on a new interface. The interfaces with another `DeviceIndex` are attached
[beside the primary one](ec2.md#launches-with-several-network-interfaces), and changing one of
them replaces the instance too.

## EC2 security group rule updates

Standalone `AWS::EC2::SecurityGroupIngress` and `AWS::EC2::SecurityGroupEgress`
resources update or remove `Description` without replacing the permission, rule
ID or tags. `Ref` and `Fn::GetAtt Id` retain that ID. Changes to the resolved
access properties replace the rule: the new permission is authorized with the
update and the previous one is revoked once that is done, so a failed update
leaves the rule as it was. A previous rule that may not be revoked then stays,
with a `DELETE_FAILED` event.

A rule resource may repeat a rule that its stack has already: one that another
resource of the stack made, or any rule of a group in the same stack, such as the
default egress rule, which CDK declares again with `disableInlineRules`. The rule
then stands once, all its resources return its ID, and it is revoked when the last
of them no longer names it. A rule that was made outside the stack, on a group
outside it, fails the resource with `InvalidPermission.Duplicate`.

## EC2 key pairs

`AWS::EC2::KeyPair` provisions real EC2 backing keys. Generated RSA PEM keys store their
private material in the SSM SecureString parameter `/ec2/keypair/{KeyPairId}`; stack
cleanup removes that parameter and the key. Imported public keys create no private
parameter. `Ref`, `KeyPairId`, and `KeyFingerprint` report the backing EC2 identity.
Failed follow-up writes keep created keys and parameters tracked for cleanup retries;
parameters that already existed remain outside the stack's ownership.

Stack deletion, replacement cleanup and rollback use the recorded `KeyPairId`. A key created
outside the stack under a reused name remains untouched. Generated keys lose only their owned
`/ec2/keypair/{KeyPairId}` parameter; imported keys do not own a private-key parameter.
Pending cleanup preserves the key identity and parameter ownership across retries and reloads.
Exhausting one cleanup entry does not discard another entry that still has attempts remaining.
Cloud Control and legacy records without a key ID retain name-based deletion.

Generated Ed25519 keys and PPK output are currently rejected before any resource is
created. The CloudFormation strict unsupported-resource policy remains enabled by
callers that require it.

## IAM permissions boundary

A `PermissionsBoundary` of an `AWS::IAM::Role` or `AWS::IAM::User` that resolves to an empty value, such as a `Ref` to
a parameter without one, fails the resource instead of making it without its boundary. `AWS::NoValue` means none.

## IAM role session duration

`AWS::IAM::Role` applies `MaxSessionDuration` on creation and update, including
resolved parameters. Its range is 3,600 to 43,200 seconds; omitting the property
uses 3,600 seconds. Updates preserve the role's identity, and failed updates
restore its previous duration. The limit controls new STS sessions without
changing credentials already issued.

`MaxSigninSessionDuration` (3,600 to 7,776,000 seconds) is stored on the role and
returned by `GetRole` and `ListRoles`. An update changes it, a template that
stops declaring it takes it off the role, and a failed update restores the
previous value. Floci does not apply it to a console sign-in, which it does not
have. The `MaxSigninSessionDuration` of an `AWS::IAM::User`'s `LoginProfile` is
handled the same way.

## Load balancer target registrations

`AWS::ElasticLoadBalancingV2::TargetGroup` registers its declared `Targets` through
the ELB service, including resolved instance IDs, ports, and availability zones.
Updates reconcile the registrations declared by the stack and preserve other
registrations. Removing `Targets` deregisters the stack's previous targets.
A failed update restores the affected registrations; deleting the target group
removes all of its registrations. Registration does not force a target healthy:
the load balancer's health checks still determine whether it can serve traffic.

`AWS::ElasticLoadBalancingV2::LoadBalancer` applies `LoadBalancerAttributes` on
creation and update. Attributes omitted by an update retain their current values.
A failed stack update restores only the attributes changed by that update,
preserving changes to other attributes.
An update of `IpAddressType`, `Subnets`, `SubnetMappings` or `SecurityGroups` changes them in place, as
[AWS documents](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-elasticloadbalancingv2-loadbalancer.html),
and a failed update puts them back. A template that no longer names one leaves the load balancer what it has. A
Network Load Balancer created without security groups takes none later, so an update that gives it one fails.
The `AllocationId`, `PrivateIPv4Address` and `IPv6Address` of a mapping are the Network Load Balancer's
[static addresses](elb.md#static-addresses), and an update changes and a rollback puts back those as well. A mapping
that drops one leaves the load balancer the address it has in that subnet.
`Fn::GetAtt` `SecurityGroups` gives the list of the groups the load balancer has, which is empty for one without any.
`EnablePrefixForIpv6SourceNat` is stored with the load balancer and returned by `DescribeLoadBalancers`, and
`on` is refused unless the load balancer's IP address type is `dualstack`. Floci does not use the prefix for
source NAT. An update that drops the property puts a load balancer that has it on back to `off`, the default, and a
failed update restores the value the load balancer had.

`AWS::ElasticLoadBalancingV2::TargetGroup` applies `TargetGroupAttributes` the same
way: on creation and update, attributes omitted by an update retain their current
values, and a failed stack update restores only the attributes it changed.
A health check setting or `Matcher` that an update drops goes back to the value a new target group
gets, as the [target group](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-elasticloadbalancingv2-targetgroup.html)
and [`Matcher`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-properties-elasticloadbalancingv2-targetgroup-matcher.html)
references give defaults for them. One that the stack never declared keeps the value set outside it.
`TargetControlPort` is stored with the target group and returned by `DescribeTargetGroups`, and a value outside 1
to 65535 is refused. Floci runs no target control agent exchange on that port. An update that drops the property
leaves the stored port as it is, since the target group reference gives no default for it, and a failed update
restores the port the target group had.

`AWS::ElasticLoadBalancingV2::Listener` applies `ListenerAttributes` on creation and update. A key the update
drops is removed, so the listener goes back to the default that key gives (for a Network Load Balancer,
`tcp.idle_timeout.seconds` is 350 seconds). A failed stack update puts back what it changed on a listener it did not
replace: the attributes and tags, the port, protocol, SSL policy, certificates and ALPN policy, and the default actions
with the client secret of an `authenticate-oidc` action. It does the same for the priority, conditions, actions and
tags of an `AWS::ElasticLoadBalancingV2::ListenerRule`. Removing `MutualAuthentication` from the template leaves the
listener's client certificate check as it is: to turn it off, set its `Mode` to `off`, as on AWS. A failed update puts
back the check the listener had.

`AWS::ElasticLoadBalancingV2::TrustStore` and `AWS::ElasticLoadBalancingV2::TrustStoreRevocation` read their files from
S3 with the permissions of the stack operation. See [mutual TLS](elb.md#mutual-tls).

## Native drift detection

`DetectStackResourceDrift` and `DetectStackDrift` compare the committed template's
explicit literal `TopicName` and `DisplayName` properties of `AWS::SNS::Topic`
with a scoped native SNS read. A missing topic is `DELETED`; unequal properties
are `MODIFIED`; equal declared properties are `IN_SYNC`. Omitted properties are
not compared. `ActualProperties` contains only those declared properties, not a
full SNS resource projection. Parameterized, transformed, conditional, dynamic
reference, nested-stack and other provider templates are refused explicitly.
A whole-stack request containing an unsupported selected resource fails rather
than treating that resource as in sync. Root stacks must have completed creation,
update, or update rollback and have no operation still running.

This branch does not persist a stack's parent identity. Detection therefore requires
one retained, completed CREATE change set whose identity matches the exact root
stack lifetime. Live and retained rollback resource maps are checked for scoped
nested-stack ancestry, and origin is checked again before result publication.
Missing, corrupt, ambiguous or unresolved ancestry is refused. Legacy/imported
roots without that provenance, roots after deleting their CREATE change set, and
roots after an explicit `ExecuteChangeSet` update discards the CREATE record are
unsupported. An unresolved nested physical ID in the same account and Region
also conservatively refuses detection. This read-only check adds no persisted
fields and is not a transaction with all nested-stack lifecycle writers.

Whole-stack checks complete synchronously and return a stored detection UUID.
`DescribeStackDriftDetectionStatus` reads its completed status and changed count;
`DescribeStackResourceDrifts` lists the latest checked resources, with status
filters and pages of 1–100 entries. Detection history and resource results are
scoped to account, Region and stack ID. Pagination uses logical-ID order locally;
its opaque tokens bind the stack lifetime, result revision and filters. Results
are stored together through the existing atomic storage batch: persistent and
WAL write failures publish no candidate result; hybrid durability remains
asynchronous. Deleted stack detection history is retained, while a replacement
stack with the same name starts with no results.

With IAM enforcement enabled, the three stack operations use the actual stack
ARN and captured stack tags. Describing a detection UUID requires the action on
`*`. Whole detection also requires `cloudformation:DetectStackResourceDrift` and
`cloudformation:BatchDescribeTypeConfigurations`. Both detection operations
require the original caller's `sns:GetTopicAttributes` on each selected topic,
including a missing topic. Each SNS check uses that topic's captured policy and
tags, with the caller's permission ceilings; stack tags do not carry into it.
Reads do not migrate legacy SNS rows. Corrupt or foreign rows are errors rather
than missing resources. Authorization and result comparison share immutable
request snapshots; publication checks the stack lifetime again under the root
stack update/delete admission lock. This does not make arbitrary native SNS
mutations or all inherited CloudFormation lifecycle operations one transaction.

Stacks with a recorded execution `RoleARN` are refused for drift. Drift does not
assume an execution role or claim AWS execution-role precedence.

CloudFormation now applies SNS `DisplayName` on creation and update, preserves an
explicit empty string, and resets a removed previously declared value to empty.
Templates that never declared it leave out-of-band values alone. Rollback restores
the previous native display name only for literal `TopicName`/`DisplayName` updates
on the same topic. Broader SNS rollback and concurrent delete/recreate atomicity
are outside that bounded support.

## What DescribeStacks and ListStacks return

Both return the template's description, when the stack was created and last updated, and what drift detection found.
`LastUpdatedTime` is the time the last update began: a stack made with `CreateStack` has none before its first update,
and one made by executing a change set has the time of that execution. `ChangeSetId` names the change set
`ExecuteChangeSet` ran last. A nested stack names its parent in `ParentId` and the stack at the top in `RootId`.
`DescribeStacks` adds the description of each output that has one, and leaves out `Capabilities`, `Parameters` and
`Outputs` where the stack has none.

`DriftInformation` is `NOT_CHECKED` until a detection ran. A stack is `DRIFTED` while the last check of one of its
resources found a difference, also when only that resource was checked. A resource that was replaced after its check is
`NOT_CHECKED` again.

## Notification topics, rollback configuration and deployment mode

`CreateStack`, `UpdateStack` and `CreateChangeSet` keep `NotificationARNs`, `RollbackConfiguration` and
`DeploymentConfig` with the stack or the change set, `CreateStack` also `TimeoutInMinutes`, and `DescribeStacks` and
`DescribeChangeSet` return them. An update that leaves out the topics, the triggers or the monitoring time keeps the
stack's; an empty list drops them. `AWS::NotificationARNs` gives a template the topics, so that other topics are an
update of what reads them. The stack has what an update gives once the update has completed, and an update that
is rolled back changes none of it. A nested stack has the `NotificationARNs` and `TimeoutInMinutes` of its resource.

An operation with `DeploymentConfig.Mode` `EXPRESS` that fails is not rolled back unless `DisableRollback` is `false`,
in the request or in `DeploymentConfig`; two values that differ are refused. A nested stack has its parent's mode. The
mode of `RollbackStack` and `DeleteStack` is not kept.

Every event `DescribeStackEvents` returns is published to the stack's topics as the `Key='value'` lines CloudFormation
sends, with the subject `AWS CloudFormation Notification`. An update that gives topics publishes to those and to the
stack's former ones, and its last event to the given ones alone. An update that is rolled back publishes that to both.
With IAM enforcement on, the stack's service role or, without one, the caller needs `sns:Publish` on the topic and, for an
encrypted topic, the use of its key. AWS does not document who publishes, so this is Floci's reading. An event that cannot
be published is logged and the operation goes on. `ResourceProperties` is always `null`, and events not yet published when
Floci stops are not sent later.

Floci does not watch the triggers' alarms and does not end a stack's creation after `TimeoutInMinutes`.

## What change sets keep and return

`DescribeChangeSet` returns the `Description`, `Capabilities`, `Parameters`, `Tags`, `IncludeNestedStacks` and
`OnStackFailure` of the request that made the change set, the value of a `NoEcho` parameter as `****`. A change that
takes a resource from the stack has a `PolicyAction`: `Delete`, `Retain` or `Snapshot` by the `DeletionPolicy` of a
resource that the template no longer has, `ReplaceAndDelete`, `ReplaceAndRetain` or `ReplaceAndSnapshot` by the
`UpdateReplacePolicy` of one that is replaced. `ListChangeSets` lists the change sets that `CreateChangeSet` made, and
one that a refused `UpdateStack` left to be executed; it refuses a stack that is not there.

`OnStackFailure` says what becomes of the stack when the execution of the change set fails: `ROLLBACK`, `DO_NOTHING` or,
with the type `CREATE` alone, `DELETE`. `ExecuteChangeSet` then takes no `DisableRollback`.

A name belongs to one change set of a stack until that one is executed or deleted. A `CreateChangeSet` with the same
`ClientToken` and the same request returns the change set that is there. One with another token, template or other
parameters is refused with `AlreadyExistsException`; one that is equal and has no token makes the change set anew.

Not covered: the changes inside nested stacks (`IncludeNestedStacks` is kept and returned, and the parent's change alone
is listed), property values (`IncludePropertyValues`) and pages of `DescribeChangeSet`.

## Request constraints

Every request is held to the lengths, patterns, ranges, enum values and required members of CloudFormation's API before
the operation looks for what it names. One that breaks a constraint is a `ValidationError` with every broken one in its
message: `1 validation error detected: Value 'delete' at 'onFailure' failed to satisfy constraint: Member must satisfy
enum value set: [ROLLBACK, DELETE, DO_NOTHING]`. A list with a value that breaks one is quoted whole, with all the rules
of its values. A `TemplateBody` has at most 51,200 characters, except in `GetTemplateSummary`; a longer template goes to
S3 and is given as `TemplateURL`.
`tools/aws/regen_cloudformation_shapes.py` generates the constraints from botocore's service model.

## Stack event request tokens

`DescribeStackEvents` returns the supplied `ClientRequestToken` captured when each
stack or resource event was recorded. Later operations keep their own tokens, and
historical event tokens survive storage reloads. This includes progress, rollback,
and deletion events produced by the operation.

`CreateChangeSet` uses a separate `ClientToken`. The existing internal
`REVIEW_IN_PROGRESS` placeholder has no operation token. An omitted
`ClientRequestToken` remains absent, including on legacy stored events. This
support does not add token generation, request deduplication, or token expiry.

## Stack operations and their events

`CreateStack` and `UpdateStack` answer an `OperationId`, `DescribeStackEvents` gives the one each event
belongs to, and `DescribeStacks` and `ListStacks` list the last create, update or delete and the
rollbacks since as `LastOperations`. The rollback of a failed create or update is an operation of its own
(`ROLLBACK`), and so are a `RollbackStack`, which answers its `OperationId` too, and each
`ContinueUpdateRollback` (`CONTINUE_ROLLBACK`).

[`DescribeEvents`](https://docs.aws.amazon.com/AWSCloudFormation/latest/APIReference/API_DescribeEvents.html)
returns the events newest first, 100 at a time, with one `STACK_EVENT` where an operation starts and one
where it ends:

- `StackName` gives all operations of the stack, a deleted stack's by its stack ID.
- `OperationId` gives that operation, alone or with its stack.
- `ChangeSetName` gives the creation of that change set. A name needs `StackName` beside it, an ARN does not.
- `Filters.FailedEvents` keeps the failures alone, so the resource that failed is found without reading the
  rest.

What the [validation before the operation](#pre-deployment-validation) found is a `VALIDATION_ERROR` each.

Differences from AWS:

- `ResourceProperties` is left out.
- The operations a stack ran before Floci kept them are not listed. `DescribeStackEvents` still has their
  events.
- A stack nested in another has operations of its own, and a resource import counts as `UPDATE_STACK`.
- A `DeleteStack` that is canceled because another stack imports an export is a `DELETE_STACK` that failed.
- A `RollbackStack` that deletes the stack, as there is no state to go back to, is a `DELETE_STACK`.

## IAM role description

`AWS::IAM::Role` applies a change to `Description` to the existing role. An update that removes the
property clears the description, which `GetRole` then returns as an empty string. A description set
outside the stack stays when the template never declared one. When the update fails, the rollback puts
the previous description back, unless it was changed again after the update: then the later value stays
and the stack ends in `UPDATE_ROLLBACK_FAILED`. A role that had no description ends without one.

## IAM roles, users and groups changed outside the stack

An update writes a property of an `AWS::IAM::Role`, `AWS::IAM::User` or `AWS::IAM::Group` only where the template
changes it. What was changed outside the stack stays until then: a trust policy, a permissions boundary, a session
duration or a path, and a managed policy, an inline policy or a group that was taken off. An update that changes
`ManagedPolicyArns`, `Policies` or `Groups` writes the whole list. The boundary a stack gives its roles for a
temporary delegation is the exception: every update of the role sets it.

The same holds for what a failed update gave the role, user or group when its rollback was skipped with
`ResourcesToSkip` after the resource's own update had succeeded. A policy or group given then stays until an update
changes that list, which takes it off, or until it is taken off with IAM.

## IAM managed policy updates

`AWS::IAM::ManagedPolicy` applies a change to `PolicyDocument`, `Roles`, `Users` or `Groups` in place,
so `Ref` keeps returning the same ARN, also when the template sets no `ManagedPolicyName`. A change
to `Path`, `Description` or `ManagedPolicyName` replaces the policy. The old policy is detached and
deleted once the update commits, unless `UpdateReplacePolicy` is `Retain`, and a failed update
deletes the new policy instead. A principal attached to the old policy outside the stack makes that
delete fail with `DeleteConflict`, which leaves the old policy in place. With a `ManagedPolicyName`,
a change to `Path` or `Description` is refused until the name changes too.

When an update made in place fails, or a later resource fails the stack update, the rollback publishes the
previous document as a new default version and restores the attachments the update changed. The version the
failed update published stays on the policy, and `DefaultVersionId` returns the new version ID. Like an
update, the rollback deletes the oldest version when the policy already has IAM's limit of five.

The stack acts on the policy its ARN names, the schema's `primaryIdentifier`, and on the roles, users and
groups by the names the template gives them ("The name (friendly name, not ARN)"). A policy deleted and
created again under the ARN is the one an update, its rollback or a delete goes to, whatever its `PolicyId`,
and a principal of a name the update attached to or detached from is the one the rollback detaches or attaches
again: one renamed since keeps what it has, and one created again under the name gets the policy back.

## IAM groups

[`AWS::IAM::Group`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-iam-group.html)
takes a new `Path`, `ManagedPolicyArns` and `Policies` in place; a new `GroupName` replaces the group. An update changes
the policies the template names now or named before, and keeps others that were added outside the stack. Two inline
policies of the same name fail the template. A delete removes all policies of the group; while the group has users the
stack did not add, it fails and takes nothing off.

[`AWS::IAM::UserToGroupAddition`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-iam-usertogroupaddition.html)
adds its `Users` to a group. Both properties update in place, the new members before the dropped ones are removed, and a
delete removes the users it names. `Fn::GetAtt` `Id` is not provided. A failed update puts a group's settings and
members back.

## IAM OIDC providers

[`AWS::IAM::OIDCProvider`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-iam-oidcprovider.html)
registers an OpenID Connect provider. A new `Url` replaces it, and a URL the account already has a provider for fails
with `EntityAlreadyExists`. The other properties update in place: a list in the template becomes the provider's whole
list, new client IDs before the dropped ones are removed, and a property the template no longer has stays as it was. Of
the tags, only the stack's own are removed. `Fn::GetAtt` gives `Arn`, and `IdentityStoreArn` while an IAM Identity
Center instance of the account is associated. Without a `ThumbprintList` the provider has none; Floci does not read the
thumbprint from the provider's server.

A failed update puts the settings and tags back. Thumbprints added to a provider that had none stay, as IAM has no
request that empties the list.

## IAM SAML providers and server certificates

[`AWS::IAM::SAMLProvider`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-iam-samlprovider.html)
registers a SAML provider. A new `Name` replaces it, and a template without a `Name` gets a generated one.
`SamlMetadataDocument`, `AssertionEncryptionMode`, `ContextProvider`, `IdentityCenterInstanceArn` and `Tags` update in
place, and one of the first four that the template no longer has stays as it was. `AddPrivateKey` gives the provider a
key to read encrypted assertions with, which `AssertionEncryptionMode: Required` needs. As in the type's schema, another
`AddPrivateKey` or `RemovePrivateKey` replaces the provider, which fails for one that keeps its `Name`; to rotate the
keys, call `UpdateSAMLProvider`. `RemovePrivateKey` and `PrivateKeyList` have no other effect. `Ref` and `Fn::GetAtt` `Arn` give the ARN, `SamlProviderUUID` the
provider's unique ID, and `IdentityStoreArn` the identity store while an IAM Identity Center instance of the account is
associated.

[`AWS::IAM::ServerCertificate`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-iam-servercertificate.html)
uploads a certificate. `Path` and `Tags` update in place, a dropped `Path` becoming `/`. A new `CertificateBody`,
`CertificateChain`, `PrivateKey` or `ServerCertificateName` replaces it, which fails for a certificate the template
names and that keeps its name, as for every custom-named resource. The private key is neither an attribute nor part of a
message, and a certificate in use is not deleted.

Of the tags of both, only the stack's own are removed, and a failed update puts the settings and tags back.

## IAM inline policy types

[`AWS::IAM::RolePolicy`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-iam-rolepolicy.html),
[`UserPolicy`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-iam-userpolicy.html) and
[`GroupPolicy`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-iam-grouppolicy.html)
each put one inline policy on one role, user or group, which the stack need not own. A new `PolicyDocument` updates in
place; a new `PolicyName` or principal replaces the policy, and the old one is deleted once the update commits. A
failed update puts the earlier document back.

A create fails with `AlreadyExists` where the principal has an inline policy of that name, so a stack does not
overwrite one it did not make. The pages mark `PolicyDocument` as optional; Floci refuses a template without it, as
IAM's `Put*Policy` requires one. AWS says only that `Ref` returns the resource name. Floci returns
`<PolicyName>|<principal>`, the two properties that identify the resource in its schema.

## Resource policy types

These types put one resource policy on a resource the stack need not own. AWS doesn't say what `Ref` returns for the
ECR, Bedrock and Bedrock AgentCore types; Floci returns what identifies the resource in their schemas.

| Type | Policy of | `Ref` |
|---|---|---|
| [`AWS::SecretsManager::ResourcePolicy`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-secretsmanager-resourcepolicy.html) | the secret `SecretId` names, by ARN or name | the secret's ARN |
| [`AWS::SQS::QueueInlinePolicy`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-sqs-queueinlinepolicy.html) | `Queue` | the queue URL |
| [`AWS::SNS::TopicInlinePolicy`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-sns-topicinlinepolicy.html) | `TopicArn` | the topic ARN |
| [`AWS::Kinesis::ResourcePolicy`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-kinesis-resourcepolicy.html) | the stream or consumer `ResourceArn` | that ARN |
| [`AWS::S3Vectors::VectorBucketPolicy`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-s3vectors-vectorbucketpolicy.html) | the vector bucket `VectorBucketName` or `VectorBucketArn` names | the bucket's ARN |
| [`AWS::Bedrock::ResourcePolicy`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-bedrock-resourcepolicy.html) | the guardrail or guardrail profile `ResourceArn` | that ARN |
| [`AWS::BedrockAgentCore::ResourcePolicy`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-bedrockagentcore-resourcepolicy.html) | `ResourceArn` | that ARN |
| [`AWS::ECR::RegistryPolicy`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-ecr-registrypolicy.html) | the account's registry in the Region | the account id, as `RegistryId` |
| [`AWS::Logs::ResourcePolicy`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-logs-resourcepolicy.html) | the account and Region, under `PolicyName` | the name |

A new document updates in place, and a failed update puts the earlier one back. Another resource or name replaces the
policy: it is put there, and the old one is deleted once the update commits. A deleted topic policy leaves the policy of
a new topic. A secret's `BlockPublicPolicy` refuses a document as `PutResourcePolicy` does.

AWS says a secret's policy must be removed before a stack attaches one. Floci fails such a create with `AlreadyExists`
for each of these types, so a stack does not overwrite a policy it did not make; a topic that has the policy of a new
topic counts as one without.

[`AWS::Lambda::LayerVersionPermission`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-lambda-layerversionpermission.html)
adds one statement to the policy of a layer version. `LayerVersionArn` has to be the ARN of a version of the account's
own layer. Every property requires replacement: the new statement is added, and the old one is removed once the update
commits. `Ref` returns the version's ARN and a generated statement id, joined by `#`. An `OrganizationId` that resolves
to an empty value, such as a `Ref` to an empty parameter, fails, as the layer would be shared with everyone.

[`AWS::Signer::ProfilePermission`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-signer-profilepermission.html)
adds one statement to the policy of a signing profile. Every property requires replacement: the new statement is added,
and the old one is removed once the update commits. A profile takes a `StatementId` once, so a change needs a new one.

## Bedrock guardrails

[`AWS::Bedrock::Guardrail`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-bedrock-guardrail.html) makes a
guardrail with every policy of the page. An update sends the template's whole guardrail with one
[`UpdateGuardrail`](https://docs.aws.amazon.com/bedrock/latest/APIReference/API_UpdateGuardrail.html). AWS doesn't say
what that does to a policy the request leaves out; in Floci it is gone, as after a direct request. A tag set outside the
stack stays, and a failed update puts the earlier guardrail and tags back. AWS doesn't say what `Ref` returns either;
Floci returns the ARN, which identifies the resource in its schema.
`FailureRecommendations` and `StatusReasons` have no value, as a guardrail in Floci never fails.

[`AWS::Bedrock::GuardrailVersion`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-bedrock-guardrailversion.html)
makes a version of the guardrail as it is then. A new `Description` or `GuardrailIdentifier` makes another version, and
the old one is deleted once the update commits. `Ref` returns the guardrail's id and the version, joined by `|`.

## Secret rotation schedules

[`AWS::SecretsManager::RotationSchedule`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-secretsmanager-rotationschedule.html)
turns the rotation of the secret `SecretId` names on, as `RotateSecret` does: with `RotationLambdaARN`, `RotationRules`
and `RotateImmediatelyOnUpdate`, which is `true` where the template leaves it out. The rotation runs after the stack
operation, whose result does not depend on it. `Ref` returns the secret's ARN.

An update that changes a property sends the new settings and, unless `RotateImmediatelyOnUpdate` is `false`, rotates the
secret again; a `RotationLambdaARN` or `RotationRules` the template no longer has stays. A failed update puts the
settings back, but a rotation it started goes on. Another secret replaces the schedule. A delete turns the rotation
off, except for a secret another service manages, whose rotation is that service's. A create fails with `AlreadyExists`
where the secret rotates already, again except for a managed one.

Floci creates no rotation function for `HostedRotationLambda`: the resource completes, a warning is logged and the
secret does not rotate. `ExternalSecretRotationMetadata` and `ExternalSecretRotationRoleArn` are ignored.

## Cognito identity pools

An [`AWS::Cognito::IdentityPool`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-cognito-identitypool.html)
updates in place. A property the template no longer has goes back to its default, as in
[`UpdateIdentityPool`](https://docs.aws.amazon.com/cognitoidentity/latest/APIReference/API_UpdateIdentityPool.html).
The pool keeps its name and `DeveloperProviderName`, which can't be changed once it is set, so a rollback leaves one
that the update added. `CognitoEvents`, `CognitoStreams` and `PushSync` are ignored, as Floci has no Cognito Sync.

An [`AWS::Cognito::IdentityPoolRoleAttachment`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-cognito-identitypoolroleattachment.html)
sets the roles of a pool, whose ID is its `Ref`, and its delete takes them off. It fails with `AlreadyExists` for a
pool that has roles already. Floci keeps `RoleMappings` but gives no credentials for a pool that has some
([Cognito Identity](cognitoidentity.md)).

## IAM role tags

`AWS::IAM::Role` attaches the template's `Tags` to the role on creation and
drives them to the template's set on update, which requires no interruption. A
tag a template declares that IAM refuses, such as a key or value outside
`TagRole`'s shape or more than 50 tags, fails the resource the way `CreateRole`
fails the whole request. An update takes out only the keys the stack applied,
so a tag added outside the stack stays, and a failed update puts the prior tags
of the touched keys back.

## IAM role update rollback

When a later resource fails an update of an `AWS::IAM::Role`, the rollback also puts back
`ManagedPolicyArns`, `Policies`, `AssumeRolePolicyDocument` and `PermissionsBoundary`. A managed
policy the update attached is detached, and one it detached is attached again. A policy that was
attached outside the stack before the update stays, also when the update declared it. A managed policy
and a boundary go by their ARN, as `ManagedPolicyArns` and `PermissionsBoundary` name them, so one
deleted and recreated under the ARN in the meantime is the one the rollback detaches or puts back. When
an inline policy, the trust policy or the boundary that the update changed was changed again afterwards,
the later change stays and the stack ends in `UPDATE_ROLLBACK_FAILED`. An edit to anything the update did
not change also stays, and does not fail the rollback.

What the update added comes off first. While a managed policy the update attached is still attached, the
boundary the update set stays and nothing the role had returns. Then the boundary, the trust policy, the
tags and the policies the role had return, in this order and each only if the step before worked, so no
old policy returns to a role whose boundary is missing. After an `UPDATE_ROLLBACK_FAILED`,
`ContinueUpdateRollback` does what is left once the cause is gone.

An update that fails on the role itself is undone in the same way. The stack acts on the role its
`RoleName` names, the schema's `primaryIdentifier` and all a handler is given, so a role deleted and
created again under the name is the one an update, its rollback or a delete goes to; the `RoleId` the
stack recorded has no say. The same holds for an `AWS::IAM::ServiceLinkedRole`.

Deleting the stack, rolling back its creation or dropping the role from the template detaches the managed
policies of the role of that name, deletes its inline ones and deletes it, and so does Cloud Control's
`DeleteResource`.

## IAM user update rollback

An `AWS::IAM::User` is rolled back the same way, for `ManagedPolicyArns`, `Policies`,
`PermissionsBoundary`, `Groups`, `Path`, `Tags` and `LoginProfile`, on the user its `UserName` names, as
the schema gives a user no ID at all. A group goes by its name, as `Groups` lists "group names": the
rollback adds the user back to the group that holds the name, also one recreated under it. A group the
update took the user out of and that was renamed since is not found under its old name, which fails the
rollback, and one the update added the user to and that was renamed since keeps the user. A tag or path
that was changed again after the update stays and fails the rollback, like an inline policy.
`ContinueUpdateRollback` tries again what could not be restored, such as an inline policy or tag that
had no room under the IAM quota.

What the update added comes off first, a rewritten inline policy too. Then the boundary returns, then
the tags, then the groups and policies, each only if the step before worked: an old policy or group
returns only to a user that has its old boundary and tags again. The path does not wait for these.

Last comes the console password that the update replaced or deleted: the rollback writes the previous
template's `LoginProfile`, a dynamic reference without a [kept value](#kept-parameter-values) resolved again,
through the same calls as an update, so
the account's password policy applies. It fails with `UPDATE_ROLLBACK_FAILED`, with the rest restored,
when that policy refuses the password, when the password was changed again after the update, or when
the update had replaced one that the user chose itself, which no template has. A `LoginProfile` that
only the failed update declared is deleted.

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `DetectStackDrift` | Check selected supported resources and record a completed detection |
| `DetectStackResourceDrift` | Compare one supported resource with its declared properties |
| `DescribeStackDriftDetectionStatus` | Read a scoped detection result |
| `DescribeStackResourceDrifts` | Page and filter the latest checked resource results |
| `DescribeStacks` | Get stack status, parameters, and outputs |
| `CreateStack` | Deploy a CloudFormation template |
| `UpdateStack` | Update an existing stack; `DisableRollback` keeps a failed update (see [Updates without a rollback](#updates-without-a-rollback)) |
| `SignalResource` | - |
| `DeleteStack` | Delete a stack and its resources, keeping those named in `RetainResources` once a delete has failed (see [Deletion Policies](#deletion-policies)) |
| `ContinueUpdateRollback` | Retry the rollback of a stack in `UPDATE_ROLLBACK_FAILED`, optionally skipping resources or forcing past every failed one (see [Failed update rollbacks](#failed-update-rollbacks)) |
| `RollbackStack` | Roll a stack in `UPDATE_FAILED` back to its last stable state, or delete one that never had any (see [Updates without a rollback](#updates-without-a-rollback)) |
| `UpdateTerminationProtection` | - |
| `CreateChangeSet` | Create a change set |
| `DescribeChangeSet` | Get change set details with a computed Add/Modify/Remove or Import resource diff |
| `ExecuteChangeSet` | Apply a change set |
| `DeleteChangeSet` | Delete a change set |
| `ListChangeSets` | List change sets for a stack |
| `DescribeStackEvents` | Get stack creation/update event history |
| `DescribeEvents` | Get the events of a stack's operations, of one operation, or of the creation of one change set (see [Stack operations and their events](#stack-operations-and-their-events)) |
| `DescribeStackResources` | Get all resources in a stack |
| `ListStackResources` | List resource summaries |
| `GetTemplate` | Retrieve a stack or change set's Original or Processed template body |
| `GetTemplateSummary` | Summarize a template's Parameters, Resources and Transform sections, by one of StackName, StackSetName, TemplateBody and TemplateURL |
| `ValidateTemplate` | Refuses a body that is no template (see [Template format](#template-format)), a template holding a `null` value (see [Null values](#null-values)), a template whose resources name a logical ID it does not declare in a `DependsOn`, a `Ref`, an `Fn::GetAtt` or an `Fn::Sub` variable, or whose `Outputs` name one in an `Fn::GetAtt`, and a template whose resources depend on each other in a cycle, with the error `CreateStack` gives. A cycle that a resource's `Condition` or an `Fn::If` may open is left to the stack operations, which are given the parameter values. Of a template with a `Transform` only the `DependsOn` targets and the cycles are checked, and of a SAM or `AWS::Include` template none. Otherwise returns success without validating further |
| `ListStacks` | List stacks by status |
| `ListExports` | - |
| `SetStackPolicy` | Store a stack policy given as `StackPolicyBody` or `StackPolicyURL`; only its structure is checked, and the policy is not enforced. `CreateStack` stores its policy and `UpdateStack` applies its policy once the update completes. With IAM enforcement on, an `UpdateStack` giving a policy, by `StackPolicyDuringUpdateBody` or `StackPolicyDuringUpdateURL` too, needs `cloudformation:SetStackPolicy` on the stack beside its own action |
| `GetStackPolicy` | Return the stored stack policy as submitted, including for a deleted stack by stack id |
| `DescribeStackResource` | Get a specific stack resource, with its `Metadata` as JSON whose functions are resolved. `cfn-init` and `cfn-get-metadata` read it, also while the resource is still being created. With `ContentType=JSON`, which they and `cfn-signal` send, it and `SignalResource` answer JSON. On an instance they [need no credentials](#instances-without-credentials). A resource that the `Metadata` reads is created first, as one that a property reads |
| `DescribeOrganizationsAccess` | - |
| `ActivateOrganizationsAccess` | - |
| `CreateStackSet` | Create a stack set from a template |
| `DescribeStackSet` | Get stack set details |
| `ListStackSets` | List stack sets |
| `UpdateStackSet` | Update the stack set and the existing instances it names, or all of them |
| `DeleteStackSet` | Delete an empty stack set |
| `CreateStackInstances` | Provision instances into target accounts/regions |
| `UpdateStackInstances` | Give instances parameter values of their own, and update them |
| `ListStackInstances` | List instances (optionally filtered by account/region, detailed status or last operation) |
| `DescribeStackInstance` | - |
| `DeleteStackInstances` | Remove instances and their resources |
| `ListStackSetOperations` | List operations performed on a stack set |
| `DescribeStackSetOperation` | - |
| `StopStackSetOperation` | End a running operation before its next instance |
| `ListStackSetOperationResults` | - |
| `ListStackSetAutoDeploymentTargets` | - |
| `ListTypes` | The public resource types this deployment provisions (every type a provisioner serves whose service is enabled, plus the SAM `AWS::Serverless::` types), in name order and paginated. A private, module, hook or deprecated listing is empty |
| `DescribeType` | One of those types: its ARN, `FULLY_MUTABLE` provisioning type, `LIVE` status and a minimal resource provider schema that names the type and takes any property. A type this deployment does not provision is `TypeNotFoundException` |
<!-- floci:actions:end -->

## Instances without credentials

`cfn-init`, `cfn-get-metadata` and `cfn-signal` [need no
credentials](https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/cfn-helper-scripts-reference.html) on an
instance of the stack they are told: "if no credentials are specified, CloudFormation checks for stack membership and
limits the scope of the call to the stack that the instance belongs to". They then send the instance identity document
and its signature (`Authorization: CFN_V1 <document>:<signature>`), and Floci takes them so, with IAM enforcement on or
off:

- The signature has to be the one Floci's [metadata service](ec2.md) gave for that document. Account, Region and
  instance are the document's. Floci's key is new after a restart, and the tools read both anew for each call.
- The instance has to be `pending` or `running`, and to be a resource of the stack or in an Auto Scaling group that is
  one. A stack nested in it, or the one it is nested in, is another stack.
- It may ask for `DescribeStackResource` and `SignalResource`, by `GET`, as the tools do.

Every other Query request with this header is refused: `IncompleteSignature` (400) for a document that is not signed and
for a `POST`, `AccessDenied` (403) for the rest, with the same message whether the stack belongs to somebody else or does
not exist. AWS documents neither what makes an instance belong to a stack nor these errors. `cfn-hup` can reload its
metadata this way, but the commands it takes from a listener are not implemented.

## IAM Enforcement

With IAM enforcement on, each CloudFormation request is checked on the resources it names, from the generated request
resources: a stack by its name or its stack id, at the ARN CloudFormation minted for it
(`stack/<name>/<id>`), and a stack set by its name, at its ARN (`stackset/<name>:<id>`), each found in the caller's
account and Region; a stack or stack set that does not exist yet, as a create names it, is checked with its id open
(`stack/<name>/*`). A stack instance is checked on its stack set in the caller's account, whatever account the
instance is in. `ListStacks` is checked on `stack/*/*` and `ListStackSets` on `stackset/*`, the resources AWS
is recorded to refuse them on. Another operation whose action has no resource type in the Service Authorization
Reference (`ValidateTemplate`, `CreateStackSet`, the Organizations access calls) is checked on `*`, and so is a
request naming its stack by no `StackName` (a change set by its ARN alone, `DescribeStackResources` by
`PhysicalResourceId` alone), the generated data filling the stack from `StackName` only. The
`stackset-target` and `type` resources the reference also lists for the stack instance and stack set update calls are
not checked: no member of those requests gives them.

The tags of an `UpdateStackSet` replace those the stack set has, and an empty `Tags` takes all of them away. A request
that leaves one out also needs `cloudformation:UntagResource` on the stack set, [as on
AWS](https://docs.aws.amazon.com/AWSCloudFormation/latest/APIReference/API_UpdateStackSet.html), with the keys of the
tags it takes away as `aws:TagKeys`. The tags CloudFormation itself gave the stack set stay.

A request is also checked with the condition keys it names by their own names, from the generated request condition
keys: `cloudformation:ResourceTypes` holds each resource type `CreateStack`, `UpdateStack` and `CreateChangeSet` list
in `ResourceTypes`, so a policy can allow only some types (`ForAllValues:StringLike`) or deny any of them
(`ForAnyValue:StringLike`); a request listing none carries no value for it. The stack is held to the same list: a
template resource of a type `ResourceTypes` leaves out fails the stack when its change set executes, before anything
is provisioned (`ROLLBACK_COMPLETE` for a create, `UPDATE_ROLLBACK_COMPLETE` for an update), as AWS fails a stack
whose list does not include a resource it creates or updates. A name ending in `::*` covers every type under it
(`AWS::*`, `AWS::EC2::*`, `Custom::*`); a resource whose condition is false needs no naming.

### Permissions for a stack's resources

CloudFormation acts on a stack's resources with the stack's
[service role](https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/using-iam-servicerole.html) or, without
one, with the permissions of the operation's caller, session policies and permissions boundary included, and so
[needs permission for the services the template describes](https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/troubleshooting.html).
With IAM enforcement on, Floci checks this for the `AWS::IAM::*` types, `AWS::EKS::AccessEntry`, which says who may
use a cluster, the [resource policy types](#resource-policy-types), [rotation schedules](#secret-rotation-schedules),
[custom resources](#permission-to-send-a-request),
[identity pools](#cognito-identity-pools), DNS records, the certificates of a listener,
`Custom::DynamoDBReplica` and the
[permission sets and assignments](ssoadmin.md#cloudformation) of IAM Identity Center. Each write of such a resource needs what the
same request to its service needs, on the ARN of the role, user, group, policy, instance profile, OIDC or SAML provider,
server certificate, cluster, access entry, secret, queue, topic, stream, layer version, permission set, hosted zone, listener, table or account and with the condition keys of the request
(`iam:PermissionsBoundary`, `iam:PolicyARN`, `eks:policyArn`, `aws:RequestTag/<key>`,
`route53:ChangeResourceRecordSetsNormalizedRecordNames`):

| Type | Create | Update, for what it changes | Delete |
|---|---|---|---|
| `AWS::IAM::Role` | `iam:CreateRole`, `iam:TagRole`, `iam:AttachRolePolicy`, `iam:PutRolePolicy` | `iam:UpdateRole`, `iam:UpdateAssumeRolePolicy`, `iam:PutRolePermissionsBoundary`, `iam:DeleteRolePermissionsBoundary`, `iam:TagRole`, `iam:UntagRole`, `iam:AttachRolePolicy`, `iam:DetachRolePolicy`, `iam:PutRolePolicy`, `iam:DeleteRolePolicy` | `iam:DetachRolePolicy`, `iam:DeleteRolePolicy`, `iam:DeleteRole` |
| `AWS::IAM::User` | `iam:CreateUser`, `iam:TagUser`, `iam:AddUserToGroup`, `iam:AttachUserPolicy`, `iam:PutUserPolicy` | `iam:UpdateUser`, `iam:PutUserPermissionsBoundary`, `iam:DeleteUserPermissionsBoundary`, `iam:TagUser`, `iam:UntagUser`, `iam:AddUserToGroup`, `iam:RemoveUserFromGroup`, `iam:AttachUserPolicy`, `iam:DetachUserPolicy`, `iam:PutUserPolicy`, `iam:DeleteUserPolicy` | `iam:RemoveUserFromGroup`, `iam:DetachUserPolicy`, `iam:DeleteUserPolicy`, `iam:DeleteAccessKey`, `iam:DeleteLoginProfile` (where there is one), `iam:DeleteUser` |
| `AWS::IAM::Group` | `iam:CreateGroup`, `iam:AttachGroupPolicy`, `iam:PutGroupPolicy` | `iam:UpdateGroup`, `iam:AttachGroupPolicy`, `iam:DetachGroupPolicy`, `iam:PutGroupPolicy`, `iam:DeleteGroupPolicy` | `iam:DetachGroupPolicy`, `iam:DeleteGroupPolicy`, `iam:DeleteGroup` |
| `AWS::IAM::UserToGroupAddition` | `iam:AddUserToGroup` | `iam:AddUserToGroup`, `iam:RemoveUserFromGroup` | `iam:RemoveUserFromGroup` |
| `AWS::IAM::Policy` | `iam:PutRolePolicy`, `iam:PutUserPolicy`, `iam:PutGroupPolicy` | the same and those for a delete | `iam:DeleteRolePolicy`, `iam:DeleteUserPolicy`, `iam:DeleteGroupPolicy` |
| `AWS::IAM::RolePolicy`, `AWS::IAM::UserPolicy`, `AWS::IAM::GroupPolicy` | `iam:PutRolePolicy`, `iam:PutUserPolicy` or `iam:PutGroupPolicy` | the same | `iam:DeleteRolePolicy`, `iam:DeleteUserPolicy` or `iam:DeleteGroupPolicy` |
| `AWS::IAM::ManagedPolicy` | `iam:CreatePolicy`, `iam:AttachRolePolicy`, `iam:AttachUserPolicy`, `iam:AttachGroupPolicy` | `iam:CreatePolicyVersion`, `iam:DeletePolicyVersion` (past five versions), the attach and detach actions; a rollback the same | `iam:DetachRolePolicy`, `iam:DetachUserPolicy`, `iam:DetachGroupPolicy`, `iam:DeletePolicyVersion`, `iam:DeletePolicy` |
| `AWS::IAM::InstanceProfile` | `iam:CreateInstanceProfile`, `iam:AddRoleToInstanceProfile` with `iam:PassRole` on the role | `iam:RemoveRoleFromInstanceProfile`, `iam:AddRoleToInstanceProfile` with `iam:PassRole` | `iam:RemoveRoleFromInstanceProfile`, `iam:DeleteInstanceProfile` |
| `AWS::IAM::OIDCProvider` | `iam:CreateOpenIDConnectProvider`, `iam:TagOpenIDConnectProvider` | `iam:AddClientIDToOpenIDConnectProvider`, `iam:RemoveClientIDFromOpenIDConnectProvider`, `iam:UpdateOpenIDConnectProviderThumbprint`, `iam:UpdateOpenIDConnectProvider`, `iam:TagOpenIDConnectProvider`, `iam:UntagOpenIDConnectProvider` | `iam:DeleteOpenIDConnectProvider` |
| `AWS::IAM::SAMLProvider` | `iam:CreateSAMLProvider`, `iam:TagSAMLProvider` | `iam:UpdateSAMLProvider`, `iam:TagSAMLProvider`, `iam:UntagSAMLProvider` | `iam:DeleteSAMLProvider` |
| `AWS::IAM::ServerCertificate` | `iam:UploadServerCertificate`, `iam:TagServerCertificate` | `iam:UpdateServerCertificate`, `iam:TagServerCertificate`, `iam:UntagServerCertificate` | `iam:DeleteServerCertificate` |
| `AWS::IAM::AccessKey` | `iam:CreateAccessKey`, `iam:UpdateAccessKey` (an inactive key) | `iam:UpdateAccessKey` | `iam:DeleteAccessKey` |
| `AWS::IAM::ServiceLinkedRole` | `iam:CreateServiceLinkedRole` | `iam:UpdateRole` | `iam:DeleteServiceLinkedRole` |
| `AWS::EKS::AccessEntry` | `eks:CreateAccessEntry`, with `iam:PassRole` for a node type's role, `eks:TagResource`, `eks:AssociateAccessPolicy` | `eks:UpdateAccessEntry`, `eks:AssociateAccessPolicy`, `eks:DisassociateAccessPolicy`, `eks:TagResource`, `eks:UntagResource` | `eks:DeleteAccessEntry` |
| `AWS::SecretsManager::ResourcePolicy` | `secretsmanager:PutResourcePolicy` | the same | `secretsmanager:DeleteResourcePolicy` |
| `AWS::SecretsManager::RotationSchedule` | `secretsmanager:RotateSecret`, `lambda:InvokeFunction` on the rotation function | the same | `secretsmanager:CancelRotateSecret` |
| `AWS::SQS::QueueInlinePolicy` | `sqs:SetQueueAttributes` | the same | the same |
| `AWS::SNS::TopicInlinePolicy` | `sns:SetTopicAttributes` | the same | the same |
| `AWS::Kinesis::ResourcePolicy` | `kinesis:PutResourcePolicy` | the same | `kinesis:DeleteResourcePolicy` |
| `AWS::S3Vectors::VectorBucketPolicy` | `s3vectors:PutVectorBucketPolicy` | the same | `s3vectors:DeleteVectorBucketPolicy` |
| `AWS::Bedrock::Guardrail` | `bedrock:CreateGuardrail`, `bedrock:TagResource` | `bedrock:UpdateGuardrail`, `bedrock:TagResource`, `bedrock:UntagResource` | `bedrock:DeleteGuardrail` |
| `AWS::Bedrock::GuardrailVersion` | `bedrock:CreateGuardrailVersion` | that and the one for a delete | `bedrock:DeleteGuardrail` |
| `AWS::Bedrock::ResourcePolicy` | `bedrock:PutResourcePolicy` | the same | `bedrock:DeleteResourcePolicy` |
| `AWS::BedrockAgentCore::ResourcePolicy` | `bedrock-agentcore:PutResourcePolicy` | the same | `bedrock-agentcore:DeleteResourcePolicy` |
| `AWS::ECR::RegistryPolicy` | `ecr:PutRegistryPolicy` | the same | `ecr:DeleteRegistryPolicy` |
| `AWS::Logs::ResourcePolicy` | `logs:PutResourcePolicy` | the same | `logs:DeleteResourcePolicy` |
| `AWS::Lambda::LayerVersionPermission` | `lambda:AddLayerVersionPermission` | that and the one for a delete | `lambda:RemoveLayerVersionPermission` |
| `AWS::Signer::ProfilePermission` | `signer:AddProfilePermission` | that and the one for a delete | `signer:RemoveProfilePermission` |
| `AWS::SSO::PermissionSet` | `sso:CreatePermissionSet`, `sso:TagResource`, `sso:AttachManagedPolicyToPermissionSet`, `sso:AttachCustomerManagedPolicyReferenceToPermissionSet`, `sso:PutInlinePolicyToPermissionSet`, `sso:PutPermissionsBoundaryToPermissionSet` | `sso:UpdatePermissionSet`, `sso:TagResource`, `sso:UntagResource`, the actions that attach, detach, put and delete a policy or the boundary, `sso:ProvisionPermissionSet` on each account that has the permission set | `sso:DeletePermissionSet` |
| `AWS::SSO::Assignment` | `sso:CreateAccountAssignment` | that and the one for a delete | `sso:DeleteAccountAssignment` |
| `AWS::VerifiedPermissions::IdentitySource` | `verifiedpermissions:CreateIdentitySource` | `verifiedpermissions:UpdateIdentitySource`, or for a new `PolicyStoreId` those for a create and a delete | `verifiedpermissions:DeleteIdentitySource` |
| `AWS::Cognito::IdentityPool` | `cognito-identity:CreateIdentityPool` | `cognito-identity:UpdateIdentityPool` | `cognito-identity:DeleteIdentityPool` |
| `AWS::Cognito::IdentityPoolRoleAttachment` | `cognito-identity:SetIdentityPoolRoles`, with `iam:PassRole` for each role | the same | `cognito-identity:SetIdentityPoolRoles` |
| `AWS::Route53::RecordSet`, `AWS::Route53::RecordSetGroup` | `route53:ChangeResourceRecordSets` | the same, for the record it leaves too | the same |
| `AWS::ElasticLoadBalancingV2::ListenerCertificate` | `elasticloadbalancing:AddListenerCertificates` | `elasticloadbalancing:AddListenerCertificates`, `elasticloadbalancing:RemoveListenerCertificates` | `elasticloadbalancing:RemoveListenerCertificates` |
| `Custom::DynamoDBReplica` | `dynamodb:UpdateTable`, and what [adding a replica](dynamodb.md#iam-enforcement) needs on the table in the replica's Region, as Floci makes the request itself and does not call the function, whose role needs them on AWS | the same | `dynamodb:UpdateTable`, and what a replica that is removed needs there |
| `AWS::CloudFormation::CustomResource`, `Custom::*` | `lambda:InvokeFunction` on the function `ServiceToken` names, or `sns:Publish` on the topic | the same | the same |

- A refusal fails the resource and the stack rolls back. A refused delete ends in `DELETE_FAILED`, with the resource
  kept. The reason is worded as CloudFormation words it: `Resource handler returned message: "User:
  arn:aws:sts::<account>:assumed-role/<role>/AWSCloudFormation is not authorized to perform: sqs:createqueue on
  resource: <arn> because no identity-based policy allows the sqs:createqueue action (Service: Sqs, Status Code: 403,
  Request ID: <id>) (SDK Attempt Count: 1)" (RequestToken: <id>, HandlerErrorCode: AccessDenied)`. The service's name,
  the shape of its part in parentheses, the status and the spelling of the action follow
  `src/main/resources/aws/cfn-handler-refusals.json`, which `make cfn-handler-refusals-fetch` vendors from AWS's
  emulator of CloudFormation and from what AWS's evaluation suite records on AWS. A refused tagging call has
  `HandlerErrorCode: UnauthorizedTaggingOperation` and the sentence CloudFormation puts before it, a role that may not
  be passed has no part in parentheses, and the types of the file's `ownWords`, which CloudFormation reports in its own
  words, have the refusal as it reads.
- An update needs permission for what it changes alone: a role whose template did not change needs none. A
  replacement needs those of a create and a delete.
- A rollback acts with the same permissions, so it also needs those that undo a change. A role that may put an inline
  policy but not delete one can end in `UPDATE_ROLLBACK_FAILED`. The rollback needs what an update the other way round
  would: after one that disabled a KMS key, `kms:EnableKey`.
- The same holds when one resource's own update fails half way. Where the caller may not undo it, nothing of it is put
  back and the stack ends in `UPDATE_ROLLBACK_FAILED`, as AWS describes for
  [insufficient permissions](https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/troubleshooting.html#troubleshooting-errors-update-rollback-failed):
  allow the action and call `ContinueUpdateRollback`. An update that Floci can tell changed nothing needs nothing for its
  undo. Where a setting may have been written before the update failed, the action is needed. A rollback that was
  skipped, and that the next update of the resource finishes, needs the action then. AWS does not say what it asks in
  these cases.
- The new resource of a replacement is deleted again when the update fails, also when the replacement itself fails half
  way, and that needs the action of a delete. Where it is refused, or the delete fails otherwise, the new resource
  stays, with a `DELETE_FAILED` event that has the reason, and the rollback goes on (see
  [Failed update rollbacks](#failed-update-rollbacks)). One made again under the physical ID the resource had is what
  the resource then is, so it fails the rollback when it stays.
- What the create of a resource made before it failed is deleted only by who may, too. A stack that was being created
  otherwise ends in `ROLLBACK_FAILED`.
- A request made with the caller's own permissions carries `aws:ViaAWSService` and `aws:CalledVia`
  (`cloudformation.amazonaws.com`); one made as the service role does not. For Cloud Control no AWS page says what
  `aws:CalledVia` names, so there an Allow that depends on it does not hold and a Deny does.
- `aws:RequestedRegion` is the stack's Region, and for a service with one endpoint in the partition, as Route 53 and
  Amazon CloudFront are, [the Region of that endpoint](https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_policies_condition-keys.html).
  For what a DynamoDB replica needs in its Region it is [that Region](dynamodb.md#iam-enforcement).
- A resource the template gives no name is checked under the name the stack generates, which begins with the names of
  the stack and the resource: a policy for `replicationgroup:shop-*` allows the replication groups of the stack `shop`.
- A resource with an ID that its service makes is checked on any resource of its type when it is created. An Allow for
  some IDs is enough, and a Deny counts only where it covers every one. An Allow on another type alone is not enough.
- `AWS::CloudFormation::StackSet` instances act as the [execution role of their account](#stack-output-references-fngetstackoutput).
- A Cloud Control API create or delete acts as its `RoleArn`, or as its caller.

An `AWS::CertificateManager::Certificate` whose `DomainValidationOptions` name a `HostedZoneId` needs
`route53:ChangeResourceRecordSets` on that zone for the validation record it writes there. Without it no certificate is
left behind. An update writes the record again only when it changes `DomainValidationOptions`.

An `AWS::DynamoDB::GlobalTable` that adds or removes replicas in other Regions, with its create or an update, needs
`dynamodb:UpdateTable` on the table in the stack's Region and, for each, what a replica that is added or removed needs
[in its Region](dynamodb.md#iam-enforcement), and so with a witness it adds or removes. Without them an update changes
nothing of the table. A new table is there with its tags by then, as on AWS, and is deleted again. Its delete needs
`dynamodb:DeleteTable` on the table in the stack's Region and in that of each replica. A replica added to a table with a
`TimeToLiveSpecification` that is on needs `dynamodb:UpdateTimeToLive` in its Region too. A rollback needs the same
for the replicas and the witness it adds back or removes. The `Tags` of each entry in `Replicas` need
`dynamodb:TagResource`, or `dynamodb:UntagResource` for those an update or a rollback takes away, on the
table in that entry's Region, since AWS says
[these permissions are needed "in all regions where you plan to have a global table replica"](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-dynamodb-globaltable.html).
An update that changes only those tags needs nothing else, and neither does its rollback.

A capacity of an `AWS::DynamoDB::GlobalTable` that [scales](#settings-of-a-dynamodb-global-table) needs what it changes
with Application Auto Scaling, which the same page lists: `application-autoscaling:RegisterScalableTarget` when its limits
are set or change, `application-autoscaling:PutScalingPolicy` when its target tracking does, and
`application-autoscaling:DeleteScalingPolicy` and `DeregisterScalableTarget` when an update ends its scaling or the table
is deleted. A capacity that already has what the template says needs none of them. Each is on the `scalable-target`, or on
`scalable-target/*` for one that is not there yet, in the stack's Region, where Floci scales the table, and is checked
before anything of the table is written. A rollback needs them too for what it puts back.

An `AWS::CloudTrail::Trail` needs `cloudtrail:StartLogging` or `cloudtrail:StopLogging` when `IsLogging` starts or stops
it, and an `AWS::CloudFront::Function` with `AutoPublish: true` needs `cloudfront:PublishFunction` for its create and
every update that changes it. An `AWS::Config::ConfigurationRecorder` needs `config:StartConfigurationRecorder` for its
create unless `StartedOnCreate` is false. Without them nothing of the resource changes.

An `AWS::ApiGateway::DomainName` or `AWS::ApiGatewayV2::DomainName` that has mutual TLS set up needs
`apigateway:RemoveCertificateFromDomain` on the domain name for its delete, besides `apigateway:DELETE`, as the same
[`DeleteDomainName` request](iam.md) made directly does, and so does a Cloud Control API delete of one.

An `AWS::ElasticLoadBalancingV2::Listener` or `AWS::ElasticLoadBalancingV2::ListenerRule` with an
`authenticate-cognito` action needs `cognito-idp:DescribeUserPoolClient` on the action's user pool for its create and
every update that changes `DefaultActions` or `Actions`, as the same
[Elastic Load Balancing request](elb.md) made directly does.

A document the template keeps in Amazon S3, `BodyS3Location` of an `AWS::ApiGateway::RestApi` or
`AWS::ApiGatewayV2::Api`, `DefinitionS3Location` of an `AWS::StepFunctions::StateMachine` or
`AWS::AppSync::GraphQLSchema`, or the code and mapping templates of an `AWS::AppSync::Resolver` or
`AWS::AppSync::FunctionConfiguration`, needs `s3:GetObject` on the object, `s3:GetObjectVersion` instead when it gives a
`Version`, and `kms:Decrypt` on the AWS KMS key of an object encrypted with one.

The `Policy` of an `AWS::ApiGateway::RestApi`, and the `x-amazon-apigateway-policy` of its OpenAPI document, need
`apigateway:UpdateRestApiPolicy` on the API, as the same `CreateRestApi`, `UpdateRestApi`, `ImportRestApi` or
`PutRestApi` request made directly does. An update needs it when it adds, changes or drops the `Policy`, or changes a
`Body` that carries a policy, even when a `Policy` is declared, and also when what it writes gives the API another
policy than it has: a `Policy` that resolves to another value, or a document in Amazon S3 with new content. A policy
changed on the API since stays until the template changes it or its document.

An `AWS::EC2::Volume` that is encrypted, an `AWS::EC2::VolumeAttachment` of such a volume and an
`AWS::EC2::Instance` launched with one need the [AWS KMS permissions](ec2.md#kms-keys) `CreateVolume`,
`AttachVolume` and `RunInstances` need on its key. Without them the resource fails, the volume is deleted
again and the instance is terminated.

An `AWS::EC2::EIP` that is on an instance needs `ec2:DisassociateAddress` for its delete, on the address and on the
network interface it is on, besides `ec2:ReleaseAddress`.

An update that changes the profile of an `AWS::EC2::Instance` needs the request it makes on that instance:
`ec2:AssociateIamInstanceProfile` for its first, `ec2:ReplaceIamInstanceProfileAssociation` for another and
`ec2:DisassociateIamInstanceProfile` for a dropped one. A rollback needs the request it makes there: one
that puts a dropped profile back `ec2:AssociateIamInstanceProfile`, one that takes a first profile away
`ec2:DisassociateIamInstanceProfile`.

An `AWS::EC2::VPCPeeringConnection` with a VPC of another account needs
[`PeerRoleArn`](https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/peer-with-vpc-in-another-account.html),
a role of that account. It has to exist, to trust the stack's service role, else the caller of the stack operation, who
needs `sts:AssumeRole` on it, and to allow `ec2:AcceptVpcPeeringConnection`, and
`ec2:ModifyVpcPeeringConnectionOptions` where `PeerVpcPeeringConnectionOptions` changes. Without one of these the
resource fails, and a new connection is deleted again. With IAM enforcement off the role only has to exist. The stack's
own side of the connection, and both within one account, need `ec2:ModifyVpcPeeringConnectionOptions` of the stack. A
connection within one account needs `ec2:AcceptVpcPeeringConnection` of it too.

A role the template gives to a resource of another service needs
[`iam:PassRole`](https://docs.aws.amazon.com/IAM/latest/UserGuide/id_roles_use_passrole.html) on that role, with
`iam:PassedToService`, as the service's own create request does:

| Type | Roles | `iam:PassedToService`, before `.amazonaws.com` |
|---|---|---|
| `AWS::Amplify::App`, `AWS::Amplify::Branch`, `AWS::Amplify::Domain` | `IAMServiceRole`, `ComputeRoleArn`; `ComputeRoleArn`; `AutoSubDomainIAMRole` | `amplify` |
| `AWS::AmplifyGen3::App`, `AWS::AmplifyGen3::Environment` | `EnvironmentRoleArn` of its `ProductionEnvironment` and `PreviewEnvironment`; `EnvironmentRoleArn` | `amplifygen3` |
| `AWS::ApiGateway::Account` | `CloudWatchRoleArn` | `apigateway` |
| `AWS::ApiGateway::Authorizer`, `AWS::ApiGatewayV2::Authorizer` | `AuthorizerCredentials`, `AuthorizerCredentialsArn` | `apigateway` |
| `AWS::ApiGateway::Method`, `AWS::ApiGatewayV2::Integration` | `Credentials` of the `Integration`, `CredentialsArn` | `apigateway` |
| `AWS::ApiGateway::RestApi`, `AWS::ApiGatewayV2::Api` | those of the integrations and authorizers of the OpenAPI document; `CredentialsArn` | `apigateway` |
| `AWS::AppConfig::ConfigurationProfile`, `AWS::AppConfig::Environment` | `RetrievalRoleArn`; `AlarmRoleArn` of its `Monitors` | `appconfig` |
| `AWS::ApplicationAutoScaling::ScalableTarget` | `RoleARN` | `application-autoscaling` |
| `AWS::AppSync::DataSource`, `AWS::AppSync::GraphQLApi` | `ServiceRoleArn`; `CloudWatchLogsRoleArn` of its `LogConfig`, `MergedApiExecutionRoleArn` | `appsync` |
| `AWS::AutoScaling::AutoScalingGroup` | the role of its launch templates' instance profiles | `ec2` |
| `AWS::AutoScaling::AutoScalingGroup`, `AWS::AutoScaling::LifecycleHook` | `RoleARN` of its lifecycle hooks, `ServiceLinkedRoleARN`; `RoleARN` | `autoscaling` |
| `AWS::AutoScaling::LaunchConfiguration` | the role of its `IamInstanceProfile`, or of the instance it copies | `ec2` |
| `AWS::Batch::ComputeEnvironment` | `ServiceRole`; `InstanceRole`, `SpotIamFleetRole` and the infrastructure role of its `ComputeResources` | `batch`; `ec2`, `spotfleet`, `ecs` |
| `AWS::Batch::JobDefinition` | the job and execution roles of its containers, tasks and nodes | `ecs-tasks` |
| `AWS::BedrockAgentCore::Memory`, `AWS::BedrockAgentCore::Runtime` | `MemoryExecutionRoleArn`; `RoleArn` | `bedrock-agentcore` |
| `AWS::CloudFormation::StackSet` | `AdministrationRoleARN`, or the default one, unless AWS manages the permissions | `cloudformation` |
| `AWS::CloudTrail::Trail` | `CloudWatchLogsRoleArn` | `cloudtrail` |
| `AWS::CodeBuild::Project` | `ServiceRole`, that of its `BuildBatchConfig` | `codebuild` |
| `AWS::CodeDeploy::DeploymentGroup` | `ServiceRoleArn` | `codedeploy` |
| `AWS::CodePipeline::Pipeline` | `RoleArn`, those of its stages' condition rules | `codepipeline` |
| `AWS::Cognito::UserPool`, `AWS::Cognito::UserPoolClient`, `AWS::Cognito::UserPoolGroup` | `SnsCallerArn` of its `SmsConfiguration`; `RoleArn` of its `AnalyticsConfiguration`; `RoleArn` | AWS names none |
| `AWS::EC2::FlowLog` | `DeliverLogsPermissionArn` | `vpc-flow-logs` |
| `AWS::EC2::Instance` | the role of its `IamInstanceProfile`, or of its launch template's | `ec2` |
| `AWS::EC2::LaunchTemplate` | the role of its `IamInstanceProfile` | `ec2` |
| `AWS::ECS::CapacityProvider` | `InfrastructureRoleArn` of its `ManagedInstancesProvider` | `ecs` |
| `AWS::ECS::Service` | those of its `TaskDefinition`; `Role` and the infrastructure roles of its load balancers, volumes, hooks and TLS | `ecs-tasks`; `ecs` |
| `AWS::ECS::TaskDefinition` | `TaskRoleArn`, `ExecutionRoleArn` | `ecs-tasks` |
| `AWS::ECS::TaskSet` | those of its `TaskDefinition` | `ecs-tasks` |
| `AWS::EFS::FileSystem` | `RoleArn` of its replication destinations | `elasticfilesystem` |
| `AWS::EKS::Addon` | `ServiceAccountRoleArn`; the `RoleArn` of each of its `PodIdentityAssociations` | `eks` |
| `AWS::EKS::Cluster` | `RoleArn`; `NodeRoleArn` of its `ComputeConfig` | `eks`; `ec2` |
| `AWS::EKS::FargateProfile`, `AWS::EKS::Nodegroup` | `PodExecutionRoleArn`; `NodeRole` | `eks` |
| `AWS::EKS::PodIdentityAssociation` | `RoleArn` | `pods.eks` |
| `AWS::EMR::Cluster` | `ServiceRole`; the role of its `JobFlowRole`; `AutoScalingRole` | `elasticmapreduce`; `ec2`; `application-autoscaling` |
| `AWS::EMR::Studio` | `ServiceRole`, `UserRole` | AWS names none |
| `AWS::Events::Rule`, `AWS::EventsV2::Subscriber` | `RoleArn` of the rule and of each target; `RoleArn` of its `InvokeConfiguration` | `events` |
| `AWS::GuardDuty::MalwareProtectionPlan` | `Role` | `malware-protection-plan.guardduty` |
| `AWS::IoT::TopicRule` | `RoleArn` of each action and of the error action | `iot` |
| `AWS::KinesisFirehose::DeliveryStream` | those of its source and destination | `firehose` |
| `AWS::Lambda::Function` | `Role` | `lambda` |
| `AWS::Lambda::MicrovmImage`, `AWS::Lambda::NetworkConnector`, `AWS::Lambda::WebFunctionRevision` | `BuildRoleArn`; `OperatorRole`; `ExecutionRoleArn` of its `ServiceConfig` | `lambda` |
| `AWS::Logs::SubscriptionFilter` | `RoleArn` | `logs` |
| `AWS::MWAA::Environment` | `ExecutionRoleArn` | `airflow` |
| `AWS::Pipes::Pipe` | `RoleArn` | `pipes` |
| `AWS::RDS::DBCluster`, `AWS::RDS::DBInstance`, `AWS::RDS::DBProxy` | `MonitoringRoleArn`, `DomainIAMRoleName`, those of its `AssociatedRoles`; `RoleArn` | `rds` |
| `AWS::RDS::OptionGroup` | the `IAM_ROLE_ARN` of its options' settings | `rds` |
| `AWS::Redshift::Cluster`, `AWS::RedshiftServerless::Namespace` | `IamRoles`; also `DefaultIamRoleArn` | `redshift`; `redshift-serverless` |
| `AWS::S3::Bucket` | `Role` of its `ReplicationConfiguration` | `s3` |
| `AWS::S3::Bucket` | `Role` of the `AnnotationTableConfiguration` in its `MetadataConfiguration` | `metadata.s3` |
| `AWS::S3Tables::TableBucket` | `Role` of its `ReplicationConfiguration` | `replication.s3tables` |
| `AWS::Scheduler::Schedule` | `RoleArn` of its `Target` | `scheduler` |
| `AWS::SecretsManager::RotationSchedule` | `ExternalSecretRotationRoleArn` | `secretsmanager` |
| `AWS::SES::ConfigurationSetEventDestination`, `AWS::SES::ReceiptRule` | `IAMRoleARN` of its Firehose destination; the role of its S3 and Connect actions | `ses` |
| `AWS::SNS::Subscription`, `AWS::SNS::Topic` | `SubscriptionRoleArn`; those of its `DeliveryStatusLogging` | `sns` |
| `AWS::SSM::Association`, `AWS::SSM::Document` | `AssociationDispatchAssumeRole`; `assumeRole` of an Automation runbook | `ssm` |
| `AWS::StepFunctions::StateMachine` | `RoleArn` | `states` |
| `AWS::Transfer::Server`, `AWS::Transfer::User` | `LoggingRole`, `InvocationRole` and the workflows' `ExecutionRole`; `Role` | `transfer` |
| `AWS::WAFv2::WebACL` | `RoleArn` of the `BedrockGuardrails` in the `ManagedRuleGroupConfigs` of its rules | `wafv2` |

- These are the types whose
  [resource schema](https://docs.aws.amazon.com/cloudformation-cli/latest/userguide/resource-type-schema.html) lists
  `iam:PassRole` among the permissions of its create or update handler, `AWS::EC2::LaunchTemplate`, whose role an
  instance launched from it gets, `AWS::ECS::TaskSet`, as `CreateTaskSet` needs it for the roles its tasks run with, and
  `AWS::WAFv2::WebACL`, as `CreateWebACL` needs it.
  A role is asked for whether or not Floci applies the property.
- It is needed to create the resource and to update it when one of its properties changed, the role itself or not: new
  code or a new image runs as the role too. An instance needs it only for another profile or when it is replaced, a web
  ACL only for a role it does not have or when it is replaced.
- An unchanged resource needs none, unless the role behind it changed, such as one read from an SSM parameter. A
  resource created before its role was checked is asked for once more on the next update, a web ACL only for a role it
  does not have.
- A refusal comes before the resource is touched. A rollback puts a resource's earlier role back without asking.
- A role property whose resolved value is itself a dynamic reference is refused, as it names no role. So is a role, an
  instance profile or a launch template given under a name the schema spells otherwise, or as a list where it takes one.
- `AWS::Cognito::UserPoolUser` needs none, though its schema lists the permission: neither the type nor
  `AdminCreateUser` names a role.
- `AWS::Lambda::WebFunctionRevision` and `AWS::Lambda::MicrovmImage` also need `lambda:PassNetworkConnector`, which
  their schemas list too, in the same way: on the `EgressNetworkConnectorArn` of the revision's `ServiceConfig`, and on
  the image's `EgressNetworkConnectors`, or the [Lambda-managed `INTERNET_EGRESS` connector](iam.md) when it names none.

To create, change or delete a resource, the stack operation needs what the handler of its type cannot do without. The
types of IAM, the [resource policy types](#resource-policy-types), `AWS::EKS::AccessEntry`, `AWS::SNS::TopicPolicy` and
`AWS::SNS::Subscription` need what each of their requests does instead. The permissions a [resource
schema](https://docs.aws.amazon.com/cloudformation-cli/latest/userguide/resource-type-schema.html) lists for a handler
are all it may need, more than one request takes, so Floci asks for less:

| Work | What it needs |
|---|---|
| Create, or an update that replaces the resource | the action that makes the resource, such as `wafv2:CreateWebACL`, and where the template gives it tags one that tags it, such as `wafv2:TagResource` |
| Create of a resource from another one, such as a DB cluster with a `SnapshotIdentifier` or a key pair with a `PublicKeyMaterial` | the action that does, such as `rds:RestoreDBClusterFromSnapshot` or `ec2:ImportKeyPair`, and not the one that makes a new one. An `AWS::RDS::DBInstance` with a `SourceDBInstanceIdentifier` needs `rds:RestoreDBInstanceToPointInTime` with a `RestoreTime` or `UseLatestRestorableTime`, and `rds:CreateDBInstanceReadReplica` without. An `Engine` that is not compatible with that of the snapshot or DB instance it is restored from is [refused](rds.md#supported-management-actions) |
| Create with a property that the create request of the service does not take, such as `Targets` of an EventBridge rule | an action that writes the property besides, such as `events:PutTargets` |
| Update of a property | an action that writes that property, such as `lambda:UpdateFunctionCode` for the `Code` of a function; where AWS does not say which does, at least one of those that the update handler may change the resource with |
| Update that takes a property away | that action or the one that takes it away, such as `rolesanywhere:ResetNotificationSettings` for the `NotificationSettings` of a trust anchor; for some, listed below, only the one that takes it away |
| Update that switches a property off or drops an entry of a list | the action that does, such as `kms:DisableKey` or `sns:Unsubscribe`, unless one that writes the property puts the list as a whole |
| Property that says who may use the resource, such as `KeyPolicy` of a key, `RepositoryPolicyText` of a repository or `PublicAccessBlockConfiguration` of a bucket | on a create or an update, its own action besides, such as `ecr:SetRepositoryPolicy`; taking it away, that one or the one that deletes it, or for some, listed below, only the one that deletes it, and taking entries of a list away, such as rules of a security group, the one that takes one away |
| Update of such a property that the update request of the service gives, such as `RepositoryPolicy` of an ECR repository creation template | the action of that request too: `ecr:UpdateRepositoryCreationTemplate` beside [`ecr:SetRepositoryPolicy`](https://docs.aws.amazon.com/AmazonECR/latest/userguide/repository-creation-templates-create.html) |
| Update that adds a tag or changes one | at least one of the tagging actions of the schema that give tags; where the update request itself has the tags, as `codebuild:UpdateProject` has, its action, also to take one away |
| Update that takes a tag away | at least one of those that take tags away, such as `wafv2:UntagResource`, beside the one above where it gives a tag too; the tagging action where the service has none, as `route53:ChangeTagsForResource` |
| Delete, also of a resource an update replaced or removed | the action that deletes the resource |

- `src/main/resources/aws/cfn-handler-requests.json` has them, generated from the schemas and from what the
  [Service Reference](https://docs.aws.amazon.com/service-authorization/latest/reference/service-reference.html) says
  each action does (`make cfn-handler-requests-sync`).
- What a request needs is read from the properties under the names the type's schema has for them. A property, or a
  member of a structure on the way to one, whose name differs from that in letter case alone is refused before anything
  is asked for, and so are two of one structure that differ from each other so. CloudFormation
  [validates properties against the schemas](https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/validate-stack-deployments.html)
  and takes none they do not name. Keys the template chooses, as those of a map of tags, options or parameters, are
  free, and so is what a policy or another document has in it. A rollback, a delete and an update that leaves the
  resource as it is look at no name.
- An action writes a property where its request in the AWS SDK has a member of the property's name or it is named after
  the property. The [Service Authorization Reference](https://docs.aws.amazon.com/service-authorization/latest/reference/reference_policies_actions-resources-contextkeys.html)
  says it where the two are named apart: `UserGroupIds` of a replication group needs
  `elasticache:ModifyReplicationGroup`. Each changed property is asked for, and one that did not change needs nothing.
- Where the requests of several actions write the property, the update needs the action of the request it makes, and its
  rollback that of the one which undoes it. A `RetentionPeriodHours` of a Kinesis stream below the one it has needs
  [`kinesis:DecreaseStreamRetentionPeriod`](https://docs.aws.amazon.com/kinesis/latest/APIReference/API_DecreaseStreamRetentionPeriod.html),
  and one above it `kinesis:IncreaseStreamRetentionPeriod`. The first `AlertManagerDefinition`, `LoggingConfiguration`
  or `QueryLoggingConfiguration` of a Prometheus workspace needs the action that creates one, and the next the one that
  changes it. The same holds for the `SnapshotCopyConfigurations` of a Redshift Serverless namespace, where another
  destination or key is a new one. A `WarmThroughputMiBps` needs `kinesis:UpdateStreamWarmThroughput` unless
  `StreamModeDetails` changes too, a `ConfigurationInfo` of an MSK cluster `kafka:UpdateClusterConfiguration` unless
  `KafkaVersion` does, and the `AdvancedOptions` of an OpenSearch domain `es:UpdateDomainConfig` unless `EngineVersion`
  does. `BackupRetentionPeriod` and `PreferredBackupWindow` of a DB instance need `rds:ModifyDBInstance` also where the
  update promotes a read replica, and the `MultiRegionProperties` of a DSQL cluster
  [`dsql:PutMultiRegionProperties`](https://docs.aws.amazon.com/aurora-dsql/latest/APIReference/API_UpdateCluster.html)
  beside `dsql:UpdateCluster`.
  Another `StreamArn` in the `KinesisStreamSpecification` of a DynamoDB table needs
  `dynamodb:EnableKinesisStreamingDestination`, with `dynamodb:DisableKinesisStreamingDestination` for the one before,
  and another precision alone `dynamodb:UpdateKinesisStreamingDestination`. An index of a global table needs
  `dynamodb:UpdateTable`, unless only its `WriteProvisionedThroughputSettings` change. The `MfaConfiguration` of a user
  pool needs `cognito-idp:UpdateUserPool`; with `EnabledMfas` it needs `cognito-idp:SetUserPoolMfaConfig` too, or that
  alone to become `ON`. `EnableHttpEndpoint` of a DB cluster needs `rds:EnableHttpEndpoint` or
  `rds:DisableHttpEndpoint`, and for Aurora Serverless v1
  [`rds:ModifyDBCluster`](https://docs.aws.amazon.com/AmazonRDS/latest/APIReference/API_ModifyDBCluster.html).
- An action that only takes something away gives nothing: `events:RemoveTargets` does not allow a new target. An entry of
  a list with the name or ID of a former one, or its ARN where it has neither, is given again and not dropped. Where the
  entries have none of these, a changed one needs only the action that gives it.
- An update that changes a list also moves an entry its templates do not tell of: one that both have and the resource
  lost outside the stack is given again, and for some types one it was given there is taken. It needs the action that
  does. An update that drops a target of an `AWS::ElasticLoadBalancingV2::TargetGroup`, whose other target was
  deregistered outside the stack, needs `elasticloadbalancing:RegisterTargets` as well. The same holds for the
  `Targets` of an EventBridge rule, `SshPublicKeys` of a Transfer Family user, `SubnetMappings` and
  `AvailabilityZoneMappings` of a firewall, `ExternalConnections` of a CodeArtifact repository, `IpAddresses` of a
  Route 53 Resolver endpoint, `ReplicaRegions` of a secret, the targets of a DB proxy target group, `Instances`,
  `AvailabilityZones` and `Listeners` of a Classic Load Balancer, and the load balancers, target groups, traffic sources
  and lifecycle hooks of an Auto Scaling group.
- The handlers AWS published [take some properties away](https://github.com/aws-cloudformation/aws-cloudformation-resource-providers-logs/blob/5cc1716174e6080698648523b8c5754175592b47/aws-logs-loggroup/src/main/java/software/amazon/logs/loggroup/UpdateHandler.java#L49-L62)
  by a request of their own, so the action that writes one does not allow an update that removes it, nor the rollback of
  an update that added it. These are `RetentionInDays` and `KmsKeyId` of a log group, `EnableKeyRotation` of a KMS key,
  `LifecyclePolicy` and `RepositoryPolicyText` of an ECR repository, `PermissionsPolicyDocument` of a CodeArtifact
  domain or repository, `Parameters` of an RDS DB or DB cluster parameter group, `AutomaticBackupReplicationRegion` of a
  DB instance, `LoggingProperties` and `DestinationRegion` of a Redshift cluster, `InlinePolicy` of a permission set,
  `ModelPackageGroupPolicy` of a SageMaker model package group and `DeliveryStreamEncryptionConfigurationInput` of a
  Firehose stream. A log group's `RetentionInDays` needs
  `logs:DeleteRetentionPolicy`, for one.
- An update that changes the tags of a resource leaves those given outside the stack. Eleven types take away every tag
  the template does not have, as their published handlers do ([that of the log
  group](https://github.com/aws-cloudformation/aws-cloudformation-resource-providers-logs/blob/5cc1716174e6080698648523b8c5754175592b47/aws-logs-loggroup/src/main/java/software/amazon/logs/loggroup/UpdateHandler.java#L169-L206)
  is one): `AWS::ACMPCA::CertificateAuthority`, `AWS::Amplify::App`, `AWS::Amplify::Branch`, the three
  `AWS::AmplifyUIBuilder` types, `AWS::ECR::Repository`, `AWS::EMRContainers::VirtualCluster`,
  `AWS::EMRServerless::Application`, `AWS::Logs::LogGroup` and `AWS::Redshift::ClusterSubnetGroup`. Taking a tag that
  the stack did not give needs the action that takes tags away, and a rollback gives it back. An
  `AWS::CodeBuild::Project` and an `AWS::CloudFormation::StackSet` get their whole list of tags with the update, so a
  tag given outside the stack goes there, too; for a stack set that [needs
  `cloudformation:UntagResource`](https://docs.aws.amazon.com/AWSCloudFormation/latest/APIReference/API_UpdateStackSet.html).
- An `AWS::KMS::Key` and an `AWS::KMS::ReplicaKey` that get another value for a tag lose the tag first and are given it
  again, as [their published handlers](https://github.com/aws-cloudformation/aws-cloudformation-resource-providers-kms/blob/074efa5e6127d5d384e40618c31e557942e2a248/common/src/main/java/software/amazon/kms/common/TagHelper.java#L119-L155)
  do. That needs `kms:UntagResource` beside `kms:TagResource`, and so does its rollback; a new tag needs the second
  alone. The handlers compare the tags of the two templates, so a tag that both have with the same value stays as the
  key has it, also where it was changed or lost outside the stack.
- An update that only takes tags away gives none: another tag of the template that was changed or lost outside the stack
  stays as it is until an update gives a tag. The eleven types put it back, and need the action that gives tags for it.
- AWS has not published the handlers of other types. Where each request that writes a property has to have a value for
  it, as [`PutBucketWebsite`](https://docs.aws.amazon.com/AmazonS3/latest/API/API_PutBucketWebsite.html) has, and Floci
  takes the property away, the same holds: `WebsiteConfiguration` of a bucket needs `s3:DeleteBucketWebsite`. So do
  `ReservedConcurrentExecutions` and `CodeSigningConfigArn` of a function, `ProvisionedConcurrencyConfig` of an alias,
  `StreamEncryption` of a Kinesis stream, `IamInstanceProfile` and `Monitoring` of an instance, the gateway of a
  `VPCGatewayAttachment`, `FileSystemPolicy` and `ReplicationConfiguration` of a file system, `ManagedScalingPolicy` of
  an EMR cluster and `AutoScalingPolicy` of its instance groups, `OperationsRole` of a Beanstalk environment,
  `EncryptionConfiguration` of a table bucket, `PermissionsBoundary` of a permission set, `Policy` of a Payment
  Cryptography key, `PolicyDocument` of a DSQL cluster, the `ResourcePolicy` of a DynamoDB table, of its stream and of
  each replica of a global table, `LockConfiguration` of a backup vault and `Notifications` of one
  or of a logically air-gapped vault, the `ScraperLoggingConfiguration` of a Prometheus scraper, and
  `AlertManagerDefinition`, `LoggingConfiguration` and `QueryLoggingConfiguration` of a workspace. The request that
  writes the `AccessPolicy` of either kind of vault, the `AutoTerminationPolicy` of an EMR cluster or the
  `ResourcePolicyDocument` of a log group may come without one, but AWS does not say that this takes the policy away, so
  these need the action that deletes it, too. For any other property either action will do.
- A KMS key whose template says nothing of `Enabled`
  [is enabled](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-kms-key.html), so
  taking `Enabled: false` away needs `kms:EnableKey`. A new key with `EnableKeyRotation` needs
  [`kms:EnableKeyRotation`](https://docs.aws.amazon.com/kms/latest/APIReference/API_EnableKeyRotation.html) and one with
  `Enabled: false` `kms:DisableKey`, which the `KeyPolicy` of the template may allow, as for a direct request. A stack
  refused either schedules the key for deletion. A replica key with `Enabled: false` needs `kms:DisableKey` too, as
  [`ReplicateKey`](https://docs.aws.amazon.com/kms/latest/APIReference/API_ReplicateKey.html) has no such parameter.
- A part of a property may have an action of its own, as the `ResourcePolicy` in the
  [`StreamSpecification`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-properties-dynamodb-table-streamspecification.html)
  of a DynamoDB table and in each of the `Replicas` of a global table needs `dynamodb:PutResourcePolicy`, and the
  `ConnectivityInfo` in the `BrokerNodeGroupInfo` of an MSK cluster `kafka:UpdateConnectivity`.
- A create asks for the action of such a property where the template gives it a list or a structure. A single value, such
  as `RetentionInDays` of a log group, and a structure of switches alone, such as `BackupPolicy` of a file system, may be
  what the resource has anyway, and AWS does not say whether the handler makes a request for it then.
- An action is a property's own where the Service Reference says that it manages permissions and it is named after the
  property. [`CreateKey`](https://docs.aws.amazon.com/kms/latest/APIReference/API_CreateKey.html) takes the key policy
  itself, so creating a key needs no other for that, and
  [`CreateBucket`](https://docs.aws.amazon.com/AmazonS3/latest/API/API_CreateBucket.html) needs `s3:PutBucketAcl` for
  any `AccessControl` but `Private`. A create and an update that changes it are checked with the canned ACL the bucket
  gets as `s3:x-amz-acl`, `public-read` for `PublicRead`, and a rollback with the one it puts back.
  [`CreateSecret`](https://docs.aws.amazon.com/secretsmanager/latest/apireference/API_CreateSecret.html) with
  `ReplicaRegions` needs `secretsmanager:ReplicateSecretToRegions`. A rotation schedule is checked as the `RotateSecret`
  it makes, with its function, its rules, `RotateImmediatelyOnUpdate` and `ExternalSecretRotationRoleArn`, a role that
  needs `iam:PassRole`.
- What a resource is joined to counts the same where AWS has an action to add it and one to take it away: the
  `SshPublicKeys` of a Transfer user, the `Targets` of a target group, the `AssociatedRoles` of a database, the `Users`
  of a broker, the `VPCs` of a hosted zone or the `PatchGroups` of a patch baseline. A create needs that action too where
  its own request does not take the property, as for `Targets`. Deleting a baseline that is registered for a patch group
  needs `ssm:DeregisterPatchBaselineForPatchGroup`, since
  [`DeletePatchBaseline`](https://docs.aws.amazon.com/systems-manager/latest/APIReference/API_DeletePatchBaseline.html)
  refuses such a one.
- A hosted zone has one query logging configuration, so an update that names another log group in its
  `QueryLoggingConfig` needs `route53:DeleteQueryLoggingConfig` beside `route53:CreateQueryLoggingConfig`, and the
  rollback of one that gave the zone its first needs the former. An update that drops an entry of the
  `ServiceAttributes` of a Cloud Map service needs `servicediscovery:DeleteServiceAttributes`, as does the rollback of
  one that added an entry.
- A setting of the template that the service's create request has no member for needs the action that sets it, unless it
  is the default: the attributes, the capacity and the PrivateLink rule of a load balancer, the retention of a log
  group, the flow logs of a Global Accelerator accelerator, the `AggregationConfigurations` of a trail, the
  point-in-time recovery, the Kinesis stream and the contributor insights of a DynamoDB table or replica, the
  second factors and passkeys of a user pool, the reserved concurrency and the recursive loop setting of a function, the
  retention period and the shard metrics of a Kinesis stream, the `LifecyclePolicies` of a file system, the
  values of a parameter group, the options of an option group, the deferred maintenance of a Redshift cluster, the
  Region a DB instance's backups are copied to, the `AbacStatus` of a bucket, the approval team of a backup vault, the
  webhook of a CodeBuild project, the disabled controls of Security Hub, the method settings of an API stage, and the
  like. An `AWS::EC2::NetworkInterfaceAttachment` needs `ec2:ModifyNetworkInterfaceAttribute` unless its
  `DeleteOnTermination` is `false`, since it is on where the template leaves it out. An update that keeps the attachment
  needs that action too, as another interface, instance or device
  [replaces it](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-ec2-networkinterfaceattachment.html).
- The rules of an `AWS::EC2::SecurityGroup` need `ec2:AuthorizeSecurityGroupIngress` besides, since
  [`CreateSecurityGroup`](https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_CreateSecurityGroup.html) takes
  none. Egress rules other than the one every new group has need `ec2:AuthorizeSecurityGroupEgress`, and
  `ec2:RevokeSecurityGroupEgress` for that one. An update needs the action of each request it takes: to authorize, to
  revoke and to change a description. Its rollback needs those of the requests that undo it: to authorize a rule again
  that the update revoked, and to revoke one that it authorized. The default egress rule that the first inline one
  replaced does not come back, so no action is needed for it. An update also needs the action of its request where
  it changes the subnets of a transit gateway attachment, what a VPC endpoint is joined to, or an endpoint service, who
  pays for it or who may connect to it. An `AWS::EC2::VPCGatewayAttachment` needs the action of the kind of gateway it names.
- An update of the security groups, the source/destination check or the user data of an `AWS::EC2::Instance` needs
  [`ec2:ModifyInstanceAttribute`](https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_ModifyInstanceAttribute.html),
  and one of the first two of an `AWS::EC2::NetworkInterface`
  [`ec2:ModifyNetworkInterfaceAttribute`](https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_ModifyNetworkInterfaceAttribute.html).
  A create that turns the check off needs the same action. An update that takes addresses or prefixes from the
  interface, by a lower number or by naming others, needs
  [`ec2:UnassignPrivateIpAddresses`](https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_UnassignPrivateIpAddresses.html)
  or `ec2:UnassignIpv6Addresses`, one that gives it some `ec2:AssignPrivateIpAddresses` or `ec2:AssignIpv6Addresses`,
  and the rollback of either the other one. An update of an instance's
  `PrivateDnsNameOptions` needs
  [`ec2:ModifyPrivateDnsNameOptions`](https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_ModifyPrivateDnsNameOptions.html).
  User data and the `HostnameType` change on a stopped instance only, so an update of them on a running one also needs
  `ec2:StopInstances` and `ec2:StartInstances`. Its `Volumes` need
  [`ec2:AttachVolume`](https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_AttachVolume.html) or `ec2:DetachVolume`
  on the instance and the volume, and its `SsmAssociations`
  [`ssm:CreateAssociation`](https://docs.aws.amazon.com/systems-manager/latest/APIReference/API_CreateAssociation.html) on
  the instance and the document, or `ssm:DeleteAssociation`.
  `MapPublicIpOnLaunch` of an `AWS::EC2::Subnet` needs
  [`ec2:ModifySubnetAttribute`](https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_ModifySubnetAttribute.html),
  also on a create that turns it on. So does each of `AssignIpv6AddressOnCreation`, `EnableDns64`,
  `EnableLniAtDeviceIndex` and the options in `PrivateDnsNameOptionsOnLaunch` that a create sets to another value than
  a new subnet has, in a request of its own with its `ec2:Attribute/` key. An `AWS::EC2::VPC` made with
  `EnableDnsSupport` off or `EnableDnsHostnames` on needs
  [`ec2:ModifyVpcAttribute`](https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_ModifyVpcAttribute.html) for
  it, and an `AWS::EC2::NetworkInterface` made with a `PublicIpDnsHostnameTypeSpecification`
  [`ec2:ModifyPublicIpDnsNameOptions`](https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_ModifyPublicIpDnsNameOptions.html).
- [API Gateway's actions](https://docs.aws.amazon.com/service-authorization/latest/reference/list_apigateway.html) are
  the methods of its calls, so a REST API needs `apigateway:POST` on `/restapis` to be created and `apigateway:PATCH` or
  `apigateway:PUT` to be changed. An HTTP API with a `Body` or `BodyS3Location` is imported, which is
  `apigateway:PUT` on `/apis`. The tags of either need the method of `TagResource` on `/tags`, and `Policy` and
  `MutualTlsAuthentication` an action of their own, `apigateway:UpdateRestApiPolicy` and
  `apigateway:AddCertificateToDomain`, which AWS calls an additional authorization control: a change of one needs
  `apigateway:PATCH` too. A stage made with an `AccessLogSetting` also needs `apigateway:PATCH` on the
  stage, as `UpdateStage` sets it and `CreateStage` does not take it. Each request is checked with the
  [keys](api-gateway.md#iam-enforcement-of-management-calls) of what the template gives it, and an API with a `Body` or
  `BodyS3Location` with those of the methods, routes and authorizers its definition makes: when it is created, and when
  an update imports another definition. AWS does not say whether the definition of a new REST API is in the request that
  makes it or in one after that, so a policy refuses it only where it refuses both, `apigateway:POST` and
  `apigateway:PUT` with such a definition. The rollback of an HTTP API's update is checked with the routes and
  authorizers it puts back, and ends in `UPDATE_ROLLBACK_FAILED` where they are refused.
- Attaching an `AWS::Organizations::Policy` to a target and detaching it from one need `organizations:AttachPolicy` and
  `organizations:DetachPolicy` on the policy and on that target, and its `Content` needs `organizations:UpdatePolicy`. An
  `AWS::Organizations::Account` that the template puts elsewhere than at the root needs `organizations:MoveAccount`
  besides, on the account and on the parents it leaves and goes to.
- An `AWS::SQS::QueuePolicy` needs `sqs:SetQueueAttributes` on each queue that leaves its `Queues`, and on each that it
  has when it is deleted, also where another `AWS::SQS::QueuePolicy` of the stack has taken the queue over and its policy
  stays.
- The instances of an `AWS::CloudFormation::StackSet` need `cloudformation:CreateStackInstances` where a create or an
  update adds a target, a Region or accounts of a unit, and `cloudformation:DeleteStackInstances` where an update or a
  delete takes one away.
  The rollback of an update needs the other of the two. An update that changes the `ParameterOverrides` of instances it
  keeps needs `cloudformation:UpdateStackInstances`, as does its rollback.
- An update that changes anything else of an `AWS::CloudFormation::StackSet`, its tags alone too, needs
  `cloudformation:UpdateStackSet`, as does its rollback: the one request takes the template, the roles, the settings and
  the tags. For a change of the instances alone [CloudFormation sends
  none](https://github.com/aws-cloudformation/aws-cloudformation-resource-providers-cloudformation/blob/7245f76daea80cbd14a8ebdb9abaa4a3751c0245/aws-cloudformation-stackset/src/main/java/software/amazon/cloudformation/stackset/util/Comparator.java#L30-L62),
  unless the template has a `TemplateURL`.
- AWS's handlers of [`AWS::Amplify::App`](https://github.com/aws-cloudformation/aws-cloudformation-resource-providers-amplify/blob/db95308f97793925e4390f547265f76f5bc2a688/aws-amplify-app/src/main/java/software/amazon/amplify/app/UpdateHandler.java),
  `AWS::Amplify::Branch` and the three `AWS::AmplifyUIBuilder` types send the whole resource with each update, so a
  change of the tags alone needs `amplify:UpdateApp`, `amplify:UpdateBranch`, or `UpdateComponent`, `UpdateForm` or
  `UpdateTheme` of `amplifyuibuilder` too, and so does its rollback.
- They are asked for on the resource as far as the template and the stack name it, with the condition keys of the
  request that the template gives, and on a resource of EC2 with the tags and other keys it has there. Something in a
  resource names that one, as a named query does the workgroup its deletion needs the right on. What neither tells,
  such as the ID in the ARN of a web ACL to be created, refuses nothing: an `Allow` that depends on it holds and a
  `Deny` does not.
  What a resource that is there holds is known, also where it holds nothing: an EC2 instance without an instance
  profile has no `ec2:InstanceProfile` and a secret without a rotation function no
  `secretsmanager:resource/AllowRotationLambdaArn`, so an `Allow` by either does not hold for it, as for a direct
  request. A key of the service that the [Service Authorization
  Reference](https://docs.aws.amazon.com/service-authorization/latest/reference/reference_policies_actions-resources-contextkeys.html)
  lists for other actions alone is known to be absent too: `ec2:InstanceType` for a VPC.
  A changed tag of a resource that the stack knows by its name alone, as a Glue job, is asked for on that resource.
- The action that tags a new resource, or sets a part of it, is asked for on the new resource, as for a direct request.
  A security group with tags needs `ec2:CreateTags` on `security-group/*`; the same action on `instance/*` doesn't give
  it.
- A create is checked with each value of a property that a condition key reads by the name of the request's member, also
  inside a structure that names it as the request does, letter case aside: a load balancer with its `Subnets`, the
  `SubnetId` of each of its `SubnetMappings` and its `SecurityGroups`, a Lambda function with its `Layers` and with the
  `SubnetIds` and `SecurityGroupIds` of its `VpcConfig`, an OpenSearch domain with those of its `VPCOptions`, an EKS
  cluster with the endpoint access of its `ResourcesVpcConfig` and with its `AccessConfig`, an ECS task definition with
  the `Privileged` of each container, an AgentCore browser or code interpreter with its subnets and security groups,
  an S3 table bucket, vector bucket or vector index with its encryption, a CodeBuild project with its environment,
  sources, artifacts, cache, logs, VPC settings and batch role, an ECS service, an AgentCore runtime and a Lambda
  network connector with their subnets, and an ECS cluster or service with its capacity providers. So is one of a
  property that AWS documents as that member under another name: a certificate with its `CertificateExport`, a
  secret with the Regions of its `ReplicaRegions`, an Aurora cluster endpoint with its
  [`CustomEndpointType`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-rds-dbclusterendpoint.html),
  as `rds:EndpointType`. An EventBridge rule is checked with what its `EventPattern` matches,
  as `events:source` and `events:detail-type`.
  A list counts entry by entry however the template gives it, as text or by `Fn::Split` too.
- A further request that a create needs is checked with what its own condition keys read: `events:PutTargets` with the
  ARN of each of the `Targets`, `codebuild:UpdateProjectVisibility` with the `Visibility`,
  `codebuild:CreateWebhook` with the `BuildType` and the
  [`ScopeConfiguration`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-properties-codebuild-project-projecttriggers.html)
  of the `Triggers`,
  `ec2:ModifySubnetAttribute` with `MapPublicIpOnLaunch`, `kms:EnableKeyRotation` with the `RotationPeriodInDays`,
  `s3:PutInventoryConfiguration` with the `OptionalFields` of each inventory, and `sns:Subscribe` with the `Protocol`
  and the `Endpoint` of each `Subscription` of a topic. An update is checked with those of each subscription it adds.
  Its rollback needs `sns:Unsubscribe` for these, and `sns:Subscribe` for each one that the update removed.
  The first webhook of a project needs `codebuild:CreateWebhook` in an update too, as
  [`UpdateWebhook`](https://docs.aws.amazon.com/codebuild/latest/APIReference/API_UpdateWebhook.html) changes one the
  project has. So does a rollback that makes a removed webhook again. A change of the webhook that the project has needs
  `codebuild:UpdateWebhook`, and so does the rollback that changes it back. To turn it off takes `codebuild:DeleteWebhook`
  alone.
- A hosted zone is created with the first of its `VPCs`, and each other one is asked for as the
  [`AssociateVPCWithHostedZone`](https://docs.aws.amazon.com/Route53/latest/APIReference/API_AssociateVPCWithHostedZone.html)
  it takes, so `route53:VPCs` holds for each. So is one that an update adds, and one it takes away as
  `DisassociateVPCFromHostedZone`.
- A bucket is checked with the stack's Region as `s3:locationconstraint`, which S3 needs its create to name in every
  Region but `us-east-1`, where it [names none](s3.md#bucket-regions) and a condition on the key finds none.
- The lock of a backup vault is checked with its days, as `backup:MinRetentionDays`, `backup:MaxRetentionDays` and
  `backup:ChangeableForDays`, on a create and on an update that changes it.
- An update is checked with the new value of each such property that it changes, before anything is changed: a function
  URL with its `AuthType`, an ECS service with its `EnableExecuteCommand` and `TaskDefinition`, a load balancer with its
  `Subnets` and `SecurityGroups`, a Lambda function with those of its `VpcConfig` and its `Layers`, and an EC2 instance,
  subnet, network interface, volume or VPC with each attribute, so `ec2:Attribute/HttpTokens` holds for the
  `MetadataOptions` of an instance. What
  [`ModifySubnetAttribute`](https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_ModifySubnetAttribute.html),
  `ModifyInstanceAttribute`, `ModifyNetworkInterfaceAttribute` and `ModifyVpcAttribute` change is asked for one
  attribute at a time, as they take it. A bucket is asked for each inventory that is new or changed, with its
  `OptionalFields`. Where one action
  adds entries of a list and another takes them away, as of the `Principals` of a resource share, each is checked with
  the entries it adds or takes away. What an update leaves as it is refuses nothing, but for the `VpcConfig` and `Layers`
  of a function that gets another of either, and for a member that the AWS SDKs require of the request, which has it
  whatever else changes: the `LogDestinationConfigs` of a web ACL's logging, the `AuthorizationType` of an API Gateway
  method, the `ServerType` and `AuthType` of a source credential, the `ResourceTypes` of an `AWS::Oam::Link`, the
  `SyncType` of a resource data sync, the `DefaultCapacityProviderStrategy` of an ECS cluster whose capacity providers
  change, the `SecurityGroups` of a load balancer whose `SetSecurityGroups` is needed and the `SSEAlgorithm` of a table
  bucket whose encryption changes. The rollback of an update is checked with the values it
  puts back and those its request has all the same, but for a secret such as the `Token` of a source credential, which
  the stack doesn't keep.
- The tags of the template and [those of the stack](#tags-of-the-stack) are `aws:RequestTag` keys of a create, and a tag
  that neither has is missing, so a `Deny` of creates without it holds in a stack too. Both take the tagging action, so
  who may create a resource and not tag it creates it only in a stack without tags. The keys of both are among its
  [`aws:TagKeys`](https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_policies_condition-keys.html#condition-keys-tagkeys),
  so a `Deny` where any of them is `team` refuses a resource that gets that tag, and an `Allow` where all of them are
  `cost` allows none. The `aws:cloudformation:` tags decide nothing and ask for no action, since
  [which resources get them](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-properties-resource-tags.html)
  "varies by resource type", and neither does a condition on `aws:TagKeys` that one of theirs could change.
- An update is checked with the tags it gives and takes. One that is new or has another value is an
  [`aws:RequestTag/<key>`](https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_policies_condition-keys.html#condition-keys-requesttag)
  of the tagging action, and its key is one of its `aws:TagKeys`, as that of a tag the update takes away is one of the
  untagging action's: a `Deny` of `sqs:TagQueue` on `aws:RequestTag/team` with the value `red` refuses the update that
  gives a queue that tag, and one of `sqs:UntagQueue` where any of `aws:TagKeys` is `team` the update that takes it
  away. A tag that the update leaves as it is may be in the request too, so a condition on it refuses nothing, and
  neither does one on `aws:TagKeys` that another key could change. A tag that neither the template nor the stack has is
  missing. The rollback is checked with the tags it gives back and takes away again. An action for which the
  [Service Reference](https://docs.aws.amazon.com/service-authorization/latest/reference/service-reference.html) lists
  none of these keys, as `s3:PutBucketTagging`, decides nothing by them.
- What a create makes has those tags as its own `aws:ResourceTag/<key>` too, as for
  [the request made directly](iam.md): a `Deny` on `aws:ResourceTag/team` refuses a queue whose template gives it that
  tag, and an `Allow` that requires the tag allows no queue without it. What a create is checked on beside that and
  takes no tags of the request, as the VPC of a subnet, has neither key, so an `Allow` with a condition on
  `aws:RequestTag/team` needs a statement without it for the VPC. Where a type is made by one of several requests and
  its properties don't tell which, as `AWS::EC2::KeyPair`, the condition holds for the create and decides nothing for
  its tagging action.
- `AWS::WAFv2::WebACLAssociation` needs `wafv2:AssociateWebACL` on the web ACL, which is all that
  [AWS WAF's policies](https://docs.aws.amazon.com/waf/latest/developerguide/security_iam_service-with-iam.html) name
  for it. Deleting it needs `wafv2:DisassociateWebACL`, or for a REST API, a load balancer or a GraphQL API the
  `SetWebACL` of its own service on it, which that page asks for alone.
- Where the table gives several actions for an update, each request Floci then makes to change a table bucket's
  encryption, or the tags of a table bucket or a WAF resource, needs its own. A table bucket created with encryption
  or tags needs what
  [`CreateTableBucket`](https://docs.aws.amazon.com/AmazonS3/latest/API/API_s3Buckets_CreateTableBucket.html) does.
- A refusal comes before the resource is touched.
- Deleting a resource that is part of another one, as a client is of a user pool, is decided on the one its template named
  when it was last changed, and so is what detaches a gateway: `ec2:DetachInternetGateway` on the internet gateway it
  named. For a stack an older Floci made, any one that the caller may delete from will do until then.
- A resource none of whose properties the update changes needs nothing, and nothing is done to it: one that was deleted
  outside the stack is not made again. The encryption, the tags and the other settings are each written only when the
  update changes them.
- A resource that is gone when a property of it changes needs the action that makes it too, where Floci makes it again.
  A rollback of that update deletes it, which needs the action of a delete.
- A moved `AWS::Logs::SubscriptionFilter`, `AWS::Logs::MetricFilter` or `AWS::Lambda::Permission` needs the action that
  deletes the replaced resource along with the update, because Floci deletes that one before the update is through and
  not in the cleanup after it. Undoing that makes the replaced resource again and deletes the new one, and needs the
  action of each. Where one is refused, neither is done and the stack ends in `UPDATE_ROLLBACK_FAILED`.
- A resource whose create failed after it was made, which a stack with `DisableRollback` keeps, is deleted by the next
  update and made again, and that needs what deleting and creating it does.
- Undoing an update needs what the update needed, and nothing where the update was refused. What the update created and
  the rollback may not delete stays, with a `DELETE_FAILED` event, and the stack ends in `UPDATE_ROLLBACK_COMPLETE`:
  CloudFormation [removes new resources](https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/view-stack-events.html)
  once "the stack has been rolled back to its previous working state".
- A replaced or removed resource that may not be deleted stays too, with a `DELETE_FAILED` event, and the update ends in
  `UPDATE_COMPLETE`.

Not checked yet: the actions on a nested `AWS::CloudFormation::Stack` itself, whose resources are checked as any other;
the types AWS publishes no permissions of, `AWS::CloudFormation::CustomResource`,
`AWS::CloudFormation::WaitCondition` and its handle, `AWS::ElasticLoadBalancingV2::ListenerCertificate`,
`AWS::Redshift::ClusterSecurityGroup`, `AWS::Route53::RecordSetGroup` and `Custom::DynamoDBReplica`; the operations
whose handler lists no action that changes something, such as the delete of an `AWS::EMR::Step` (`unasked` in the
generated table names each); `iam:PassRole` for the `Ec2InstanceProfileArn` of Batch managed instances, which no AWS
page or Service Reference entry says the caller must pass, and the roles in the task `Overrides` of a pipe; and the
reads of IAM itself, such as whether a role the template names exists. The reads, passwords and code under
[Stack Output References](#stack-output-references-fngetstackoutput) are checked whatever the type. With
enforcement off nothing is checked.

## StackSets compatibility

StackSets support both `SELF_MANAGED` and the Cloud Launchpad `SERVICE_MANAGED` workflow. `ActivateOrganizationsAccess` requires an Organizations management account with all features enabled and enables trusted access for `stacksets.cloudformation.amazonaws.com`. Service-managed organizational-unit deployment targets are resolved from the caller's actual Organizations state rather than converted into synthetic account IDs. Targeting an OU includes eligible accounts directly in that OU and in all descendant OUs, while excluding the organization management account, matching AWS StackSets targeting semantics. `DescribeStackSet` returns the stack set's ARN as `StackSetARN`, its `Tags` and, for a service-managed stack set, the root and OU ids its instances were created for as `OrganizationalUnitIds`.

With `AutoDeployment` enabled, a service-managed stack set follows its organization. An account created in, invited into or moved under a targeted root or OU gets an instance in every Region of the targets that now cover it, and an account moved out of every target or removed from the organization loses its instances; their stacks stay when `RetainStacksOnAccountRemoval` is set. Account placement changes are reconciled asynchronously, each stack set in its own Region whatever Region the Organizations call was sent to, so Organizations calls do not wait for deployments and deployment failures do not undo completed account changes. A second `CreateStackInstances` for a target already recorded adds its Regions to the earlier ones. Automatic creates and deletes are recorded in `ListStackSetOperations` and `DescribeStackSetOperation`, with their timestamps and success or failure status. An account move that needs no instance changes records no operation. A returning account uses a distinct backing-stack name when its previous name remains occupied; the retained stack is not reassociated.

A template can declare `AWS::CloudFormation::StackSet` with required `StackSetName` and `PermissionModel` properties. Missing or blank values fail resource creation. Floci creates the stack set and an instance in every account, or account under every root and OU, and Region of its `StackInstancesGroup`. An update applies the template, parameters and settings to every instance, deploys to the targets and Regions the template adds, and removes the instances of a target it drops or of a Region or account it drops from a target it keeps. One that changes `StackInstancesGroup` alone leaves the stack set as it is, with what was changed of it outside the stack, unless it has a `TemplateURL`; deleting the resource deletes every instance and then the stack set. `Ref` and `Fn::GetAtt StackSetId` return the stack set id. Resource updates require that original id; deleting a resource whose original id is gone succeeds. Changing `StackSetName` or `PermissionModel` replaces the resource. `UpdateReplacePolicy: Retain` preserves the displaced set; replacement rollback restores the previous identity and removes the replacement. In-place rollback restores the saved configuration, deployment targets and instances. A failed restore keeps its snapshot for `ContinueUpdateRollback`. `AdministrationRoleARN` and `ExecutionRoleName` are stored and returned by `DescribeStackSet`, kept by an update that leaves them out and restored by an in-place rollback, and neither role is used for the deployment. With IAM enforcement on, an administration role CloudFormation cannot assume is refused like a [service role](#stack-output-references-fngetstackoutput), with the stack set's ARN as `aws:SourceArn`; the update of a stack that names the one its stack set has already refuses nothing. `OperationPreferences` holds for every operation the resource starts, except those of a rollback, which tolerate no failure; the resource fails where one of its operations does. A `StackInstancesGroup`'s `ParameterOverrides` are given to the instances it creates, and an update that changes them updates the instances they are for; an override changed outside the stack stays until the template changes it. A rollback gives every instance back what it had. `Accounts` beside `OrganizationalUnitIds` need an `AccountFilterType` of `INTERSECTION`, for these accounts of the units alone, or `DIFFERENCE`, for all but these; `AccountsUrl` is refused. As in [the type's published handler](https://github.com/aws-cloudformation/aws-cloudformation-resource-providers-cloudformation/blob/7245f76daea80cbd14a8ebdb9abaa4a3751c0245/aws-cloudformation-stackset/src/main/java/software/amazon/cloudformation/stackset/util/Validator.java), two groups cannot name the same instance, and where one of them has a filter they can name the same unit only with the same `ParameterOverrides`. The automatic deployment [does not go by the filter](https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/stacksets-orgs-manage-auto-deployment.html). `CallAs` is not applied.

`CreateStackInstances`, `UpdateStackInstances` and `UpdateStackSet` execute the backing CloudFormation stacks in each target account. When a resource fails, a backing stack being created is deleted, as if its `CreateStack` had `OnFailure` set to `DELETE`, and one being updated is rolled back. The stack instance is then `OUTDATED` with detailed status `FAILED`, and the StackSet operation is `FAILED` unless its `OperationPreferences` tolerate the failure (see [StackSets](#stacksets)). The next `CreateStackInstances` for the instance, or `UpdateStackSet`, creates a deleted backing stack again.

An `UpdateStackSet` with `Accounts` (or, for a service-managed stack set, `DeploymentTargets`) and `Regions` updates only the instances of these accounts in these Regions; one with neither updates every instance. Organizational units stand for the accounts within them and within the units below them, and `Accounts` and `AccountFilterType` of the `DeploymentTargets` add to them or narrow them down. Accounts without Regions, or Regions without accounts, are refused. Where the request has a template or `Parameters`, the instances it does not name keep their stacks and become [`OUTDATED`](https://docs.aws.amazon.com/AWSCloudFormation/latest/APIReference/API_UpdateStackSet.html) until a later `UpdateStackSet` or `CreateStackInstances` names them. An account or Region without an instance is passed over. An update of a stack that adds or drops instances of its stack set, and the automatic deployment, leave an `OUTDATED` instance as it is. `CreateStackInstances` needs `Regions`, too. It, `UpdateStackInstances` and `DeleteStackInstances` read the `Accounts` and `AccountFilterType` of `DeploymentTargets` too; a `CreateStackInstances` refuses a `UNION`, [which AWS does not support for it](https://docs.aws.amazon.com/AWSCloudFormation/latest/APIReference/API_DeploymentTargets.html), and a unit that a delete takes only some accounts of stays a target of the automatic deployment in each Region where another keeps its instance. `AccountsUrl` is refused.

`CreateStackInstances`, `UpdateStackInstances`, `UpdateStackSet` and `DeleteStackInstances` accept `OperationPreferences`: a failure tolerance and a maximum concurrency each as a count or a percentage but not both, `RegionConcurrencyType`, `RegionOrder` and `ConcurrencyMode`. A value out of its range, both forms of one setting, or an unknown type or mode fails the call with `ValidationError` before any operation is recorded. The preferences are stored on the operation and returned by `DescribeStackSetOperation`, which leaves them out for an operation started without any. An operation follows the Region order and ends at the tolerance (see [StackSets](#stacksets)); it deploys its instances one after another whatever concurrency is given.

Operation IDs are recorded and validated. A `CreateStackInstances`, `UpdateStackInstances`, `UpdateStackSet` or `DeleteStackInstances` sent again with its `OperationId` and the same parameters returns that ID and starts no second operation, and a `CreateStackSet` sent again with its `ClientRequestToken` returns the stack set it made. The ID with other parameters returns `OperationIdAlreadyExistsException`, missing stack sets return `StackSetNotFoundException`, and missing operation IDs return `OperationNotFoundException`. Invalid targets and request shapes use the CloudFormation query-protocol validation errors. Operations complete locally, so `OperationInProgressException` is only reachable when local operation state actually overlaps, as while `DeleteStackInstances` waits for its stacks to go; Floci does not inject concurrency failures solely to exercise an error code.

## CloudWatch Logs log groups

`AWS::Logs::LogGroup` creates the group with its `LogGroupClass` (`STANDARD`, `INFREQUENT_ACCESS` or
`DELIVERY`); an omitted or `AWS::NoValue` class is `STANDARD`, and any other value, a blank included,
fails resource creation. The class cannot be updated: an update that keeps the group's name but asks
for another class fails before the retention or tags change, and the stack rolls back. A rename
creates the new group with the class the template declares.

`KmsKeyId` associates the KMS key it names, a key ARN, key ID or alias, and an update can give the group
another key or none; what was stored under the earlier key [stays encrypted with it](cloudwatch.md#kms-keys).
A key that does not exist or is disabled fails the resource, as does one whose policy does not let CloudWatch
Logs use it where IAM enforcement is on. The caller of the stack operation is not checked for the key.
A key set outside the stack stays when the template never declared one.

`FieldIndexPolicies` holds one policy object, the document `PutIndexPolicy` takes, and the group stores it as its own
[field index policy](cloudwatch.md#field-index-policies). The policy is put when the group is made, and by an update only
when the template changed the property and the group does not already hold exactly that document. An update that drops
the property or leaves it an empty list deletes the policy, and one that never changed it leaves what the group holds.
A list of more than one object, or a document the service would refuse, fails the resource before the group is made or
changed, and a group whose policy is refused on create is removed again. Only a `STANDARD` group takes a policy. The
stack's caller needs `logs:PutIndexPolicy` for a policy that is put and `logs:DeleteIndexPolicy` for one that is taken
away, besides what the group itself needs.

`DataProtectionPolicy` is the group's [data protection policy](cloudwatch.md#data-protection). It is put when the
group is made, and by an update that changes it. A document the service would refuse fails the resource before the
group is made or changed. A policy that the template drops stays on the group: the permissions that
[AWS's resource schema](https://docs.aws.amazon.com/cloudformation-cli/latest/userguide/resource-type-schema.html)
lists for an update of the type hold none to delete one. The stack's caller needs `logs:PutDataProtectionPolicy`.

`BearerTokenAuthenticationEnabled` has the [HTTP ingestion endpoints](cloudwatch.md#http-ingestion) take an API key for
the group. It is on or off as the template says, and off again once the template drops it. The stack's caller needs
`logs:PutBearerTokenAuthentication`.

When a stack update fails after it changed a log group in place, the rollback puts back the retention and the
tags, and, when the update wrote or dropped them, the key, the deletion protection, the bearer token authentication, the
`ResourcePolicyDocument`, the field index policy and the data protection policy the group held before. A policy, key or protection the update never
touched stays as the group holds it. A group the update created again because the one it started from was gone is
deleted by the rollback. An update shortens the retention after everything else it changes in the group, so one that is
refused there has dropped no event. When another resource fails later, the rollback puts the retention back, but not the
events that were dropped in between.

## CloudWatch Logs log streams

`AWS::Logs::LogStream` creates a stream in the required `LogGroupName`. `LogStreamName` is optional;
when omitted, including through `Fn::If` returning `AWS::NoValue`, CloudFormation generates a name
and keeps it across updates. An explicit empty name remains invalid. `Ref` returns the stream name.
The resource has no `Fn::GetAtt` attributes.

Changing either name replaces the stream. The previous stream and its events remain available
until the update commits; a failed stack update restores the previous stream. `UpdateReplacePolicy:
Retain` keeps a displaced stream. Stack deletion removes the current stream and its events, and
tolerates a stream that was already deleted.

## CloudWatch Logs subscription filters

`AWS::Logs::SubscriptionFilter` manages the native filter in `LogGroupName`. `Ref` and
`PhysicalResourceId` return its name; an omitted `FilterName` is generated and remains stable on
mutable updates. Changing either name or group deletes the old filter before creating the new
one, including with `UpdateReplacePolicy: Retain`, as observed for this resource on AWS. A failed
update keeps the complete prior definition for rollback, including its original creation time.

The initial native scope accepts same-account Lambda and logical Logs destination ARNs in the
log group's region. Direct role-backed Kinesis/Firehose destinations, `RoleArn`,
`ApplyOnTransformedLogs`, `FieldSelectionCriteria`, and `EmitSystemFields` are explicitly rejected.
Logical destination delivery, IAM role checks, and creation-time control messages remain separate
from this CloudFormation lifecycle support; see [subscription filters](cloudwatch.md#subscription-filters).

## CloudWatch Logs metric filters

`AWS::Logs::MetricFilter` returns the filter name alone for both `Ref` and
`PhysicalResourceId`. Floci stores the log group separately for cleanup, including when names
contain `|`. Mutable updates keep generated names stable.

Changing `FilterName` or `LogGroupName` deletes the old filter before creating the replacement.
This works at the 100-filter group limit without temporarily exceeding the quota. The resource's
DELETE and CREATE events precede its final UPDATE event. The
[recorded AWS observations](cloudwatch-metric-filters-verification.md) also show this ordering
with an already-installed `UpdateReplacePolicy: Retain`. This is specific to metric-filter
replacement, not a change to ordinary stack `DeletionPolicy: Retain`.

Rollback restores the complete prior backing definition, not just its reference. A replacement
recreates the deleted filter and receives a new creation time. Failed restoration keeps its
snapshot for retry; a filter absent before the update remains absent after rollback.
That absence is retained as private nonownership metadata: later stack operations cannot adopt
or delete another filter that reuses the same group and name.
Named creates reject an existing filter rather than adopting it through Logs' upsert API.
If storage fails both the write and its ownership inspection, cleanup reports failure rather
than guessing ownership. The snapshot remains available, but an indeterminate surviving filter
requires operator reconciliation before rollback or deletion can finish.
`DeleteStack` preserves failed-rollback metadata until resource-aware cleanup runs. It removes
confirmed owned restorations or newly created filters whose rollback deletion failed. An
indeterminate outcome keeps the stack in `DELETE_FAILED` with its metadata available for retry.

CFN mutations record `APPLIED`, `NOT_APPLIED`, or `UNKNOWN` while holding the canonical filter
storage lock, including when storage throws after applying a write or delete. Each group/name
address tracks confirmed ownership, nonownership, or uncertainty. A confirmed delete relinquishes
ownership before another creator can enter, so neither rollback nor a later delete retry can
adopt that creator's filter. Unknown outcomes cannot authorize an upsert or deletion of a
surviving row. Confirmed absence permits safe recovery and finishes account-scoped pending
publication cleanup. Older private rollback flags that cannot establish an outcome are treated
conservatively as unknown.
Baseline snapshots containing `logGroupName` and `filterName` are retained as historical metadata,
not replayed as compensation for a new update: that older format could survive a successful
in-place update. Its explicit group/name fields preserve pipe-containing names without ambiguity.
After confirmed absence, a new update creates the requested definition rather than reviving
the stale snapshot.

CloudFormation dimensions use a `[{Key, Value}]` array, not the Logs API's object shape.
CFN model validation precedes mutation, while provider validation (such as parsing a replacement
filter pattern) can fail after deletion and trigger restoration. The CFN schema allows a
256-character metric namespace, but Floci's Logs API validation currently accepts at most 255:
passing model validation does not imply provider acceptance.

## Cognito user pool resource servers

`AWS::Cognito::UserPoolResourceServer` returns its `Identifier` for `Ref`. Changing `Identifier`
or `UserPoolId` replaces the server; changing `Name` or `Scopes` updates it in place. Optional
`Scopes` or individual scope entries can be omitted by `Fn::If` selecting `AWS::NoValue`.
The provisioner keeps the pool and identifier together in private replacement bookkeeping,
so changing only the pool still cleans up the displaced server without changing the `Ref` value.

Replacement rollback and historical cleanup use the shared bounded replacement lifecycle.
Provisioning leaves historical cleanup for a committed update or stack deletion. A failed provision
keeps that debt and its remaining retry budget.
Committed replacements honor `UpdateReplacePolicy: Retain`; failed rollback replacements remain
owed cleanup while their retry budget remains. Exhausted historical records are abandoned across
later updates and stack-delete retries. Historical cleanup is address-based and does not provide
an atomic ownership check against another stack or a direct Cognito API writer reusing the address.

Failed in-place restoration preserves the original name and scopes for a `ContinueUpdateRollback`
retry. Deleting the current server keeps this snapshot if deletion fails.

## SSM documents

`AWS::SSM::Document` creates a backing SSM document. `Ref` returns its name, and
`GetDocument` returns the resolved JSON content. Object content and JSON-encoded
strings are supported. The registry schema declares no `Fn::GetAtt` attributes.

`UpdateMethod: NewVersion` keeps the document name and selects the new version
as the default. A failed stack update restores the prior default; retained
versions remain readable. A retry can select the version that the failed update
already published. The default `Replace` method replaces changed content:
an automatically named document gets a new name, while a custom-named document
requires a different `Name`. Replacement cleanup honors `UpdateReplacePolicy`.
Change-set previews use the selected `UpdateMethod` for content changes, including
content that references another resource. A method resolved only during execution
reports conditional replacement; changing `Name` still requires replacement.
Creation never adopts a document that exists outside the stack.

Non-JSON `DocumentFormat`, nonempty `Attachments`, `Requires` or `Tags`, and
`TargetType` or `VersionName` are rejected because the backing SSM document service
does not yet implement them. Creating a document does not run its steps or
establish State Manager inventory collection.

## SSM parameters

Like AWS's resource handler, `AWS::SSM::Parameter` is created with one `PutParameter` that carries
the template's tags and does not overwrite. A name that already exists outside the stack fails the
resource with `ParameterAlreadyExists`; the stack never overwrites, adopts or deletes that
parameter. Floci applies every property of the resource type: a value that does not match
`AllowedPattern`, or that is longer than its `Tier` allows, fails the resource. An update sends what
the template has, and what it leaves out follows an overwriting `PutParameter`: a dropped `Description`
or `AllowedPattern` is removed, and a dropped `Tier`, `DataType` or `Policies` keeps the stored one.

As on AWS, the `PutParameter` also carries the tags `aws:cloudformation:stack-name`,
`aws:cloudformation:stack-id` and `aws:cloudformation:logical-id`, so `ListTagsForResource` returns them
and a policy condition on `aws:ResourceTag/aws:cloudformation:stack-name` (or `ssm:resourceTag/...`) is
decided on the parameter. An update keeps them and drops only the keys the template dropped; it also writes the
three again, so a parameter that lacks one gets it back. AWS's handler writes them at the update only when they
changed. A parameter made outside a stack has none.

An update that keeps `Name` overwrites the parameter. When a later resource fails the update, the
rollback writes the prior value and settings back, as a new SSM version when they changed (the
version history is not rewound, as on AWS), and returns the tags the previous or the failed
template set to their prior values; other tags are left alone. As on AWS, a parameter the update
moved to the advanced tier stays there, and a `DataType` or `Policies` the previous template did
not declare stays as the update left it. Like the handler, the update first checks
that the parameter exists: one deleted outside the stack fails it with `ParameterNotFound` before
anything is written. A rollback that finds the parameter gone fails the same way, leaving the stack
in `UPDATE_ROLLBACK_FAILED`.

Giving `Name` a new value replaces the parameter. The previous parameter stays until the update commits, and is then
deleted unless `UpdateReplacePolicy` is `Retain`; a failed update deletes the replacement instead. A restore that
fails during the rollback leaves the stack in `UPDATE_ROLLBACK_FAILED`, and `ContinueUpdateRollback` retries it. A
replacement that cannot be deleted stays for the next cleanup (see [Failed update
rollbacks](#failed-update-rollbacks)). Deleting a parameter that is already gone counts as deleted. Known differences:
removing an explicit `Name` keeps the parameter under that name, where AWS replaces it with one under a generated
name; and an update in place of a parameter deleted outside the stack ends in `UPDATE_ROLLBACK_COMPLETE`, since
nothing was written, where AWS's rollback repeats the existence check and likely ends in `UPDATE_ROLLBACK_FAILED`.

## Supported Resource Types

Resource types provisioned during `CreateStack` / `UpdateStack` / `DeleteStack`. Each delegates to
the backing service and sets a real physical ID plus the `Ref` / `Fn::GetAtt` attributes used by
cross-resource references.

> Adding a type? See [Adding a CloudFormation Resource Type](https://github.com/floci-io/floci/blob/main/CONTRIBUTING.md#adding-a-cloudformation-resource-type).
> Types live in per-service provisioners under `services/cloudformation/provisioners/`. This table
> is generated from the provisioner inventory by `make docs-sync`; edit that, not the table.

<!-- floci:cfn-types:start -->
| Service | Resource types |
|---|---|
| AppConfig | `Application`, `Environment` (`DeletionProtectionCheck` is accepted and not stored), `ConfigurationProfile` (`DeletionProtectionCheck` is accepted and not stored), `DeploymentStrategy` (`ReplicateTo: SSM_DOCUMENT` writes no SSM document), `Deployment` (`Ref` and public physical IDs return the deployment number as a string; waits through rollout and bake; deletion reverts when eligible; KMS, dynamic extensions and tags are rejected; respects `floci.services.appconfig.enabled`), `HostedConfigurationVersion` (`Ref` returns the version number as a string; `LatestVersionNumber` and `VersionLabel` are replacement properties). `Ref` returns the AppConfig ID, or the hosted version number. See [AppConfig](appconfig.md#cloudformation) for updates and replacement. |
| S3 | `Bucket`, `BucketPolicy` (document stored on the bucket; it decides its requests with IAM enforcement on) |
| S3 Tables | `TableBucket`, `Namespace`, `Table` (`Ref` returns the table's name; a changed `TableName` or `Namespace` renames the table, which keeps its ARN and its data, and dropped maintenance settings stay), `TableBucketPolicy` (`Ref` returns the ARN of the table bucket; it fails when the table bucket has a policy already), `TablePolicy` (`Ref` returns the ARN of the table; it fails when the table has a policy already) |
| S3 Vectors | `VectorBucket`, `Index`, `VectorBucketPolicy` |
| SQS | `Queue`, `QueuePolicy` (applies policies to queues; reconciles targets on update, restores policies on rollback, and detaches on delete), `QueueInlinePolicy` |
| Amazon MQ | `Broker` (`Ref` returns the ID; the stack waits until the broker is `RUNNING`; only RabbitMQ in one instance; an update leaves the administrator in `Users` and what the template drops), `Configuration` (`Ref` returns the ID; other `Data` is another revision, and `Description` is kept with it; an update leaves the data that the template drops) |
| Managed Service for Prometheus | `AnomalyDetector` (`Ref` returns the ARN; the stack waits until the first evaluation, which runs in containers, succeeds), `ResourcePolicy` (`Ref` returns the ARN of the workspace; it fails when the workspace has a policy already), `RuleGroupsNamespace` (`Ref` returns the ARN; `Workspace` takes the ARN of a workspace in the stack's account and Region), `Scraper` (`Ref` returns the ARN; starts a real collector, and the stack waits until it runs), `Workspace` (`Ref` returns the ARN; an update removes the alias, the alert manager definition and the logging configurations that the template drops, and keeps a dropped `WorkspaceConfiguration`) |
| Amazon MSK | `BatchScramSecret` (`Ref` returns the cluster's ARN; an update leaves the cluster exactly the secrets in `SecretArnList`, and a delete none), `Cluster` (the stack waits until the cluster is `ACTIVE`; a change of a setting restarts its broker, which keeps its topics; an update leaves what the template drops), `ClusterPolicy` (`Ref` returns the cluster's ARN; fails for a cluster that has a policy), `Configuration` (other `ServerProperties` or another `Description` is another revision), `ServerlessCluster` (the stack waits until the cluster is `ACTIVE`) |
| MemoryDB | `ACL` (`Ref` returns the name; a user that an update takes off loses its open connections), `Cluster` (`Ref` returns the name; starts a real Valkey container unless MemoryDB is in mock mode; settings that the template drops stay), `ParameterGroup` (`Ref` returns the name; a parameter that the template drops keeps its value), `SubnetGroup` (`Ref` returns the name; `SupportedNetworkTypes` is not returned), `User` (`Ref` returns the name; an update applies a changed access string to open connections, and a dropped `AccessString` or `AuthenticationMode` stays) |
| SNS | `Topic` (`Tags` are applied on create and updated in place, keeping tags added outside the stack), `Subscription` (`Region` is the Region of the topic, and the stack's own when it is left out), `TopicPolicy`, `TopicInlinePolicy` |
| SES | `ConfigurationSet` (Ref returns the set name; `Tags` and every option property are applied on create and updated in place, a dropped option goes back to its default and only the tag keys the stack declared are removed; `SuppressionOptions.ValidationOptions` is accepted and not stored), `ConfigurationSetEventDestination`, `ContactList` (`Ref` returns the name; an account has one list in a Region, so a second one fails; an update removes a description or topics that the template drops), `CustomVerificationEmailTemplate` (`Ref` returns the name; `FromEmailAddress` must be a verified identity), `DedicatedIpPool` (`Ref` returns the name, `PoolName` or a generated one; a pool goes from `STANDARD` to `MANAGED` where it is, never back; it holds no addresses), `EmailIdentity` (BYODKIM is not supported by this resource; Easy DKIM DNS attributes use the shared emulator signing zone `dkim.amazonses.com` rather than AWS's region- and identity-specific zone assignment), `ReceiptFilter` (`Ref` and `Id` are the filter's name, `Filter/Name` or a generated one; every change replaces it; it is stored, and no mail is filtered), `ReceiptRule` (stored in an existing SES receipt rule set; Ref and RuleName return the rule name; management plane only, with no inbound mail delivery), `ReceiptRuleSet` (named by `RuleSetName`, else by a generated name; another name replaces it; the active rule set can't be deleted, so its stack's delete fails while it is the active one), `Template` (`Ref` and `Id` are the template's name, `Template/TemplateName` or a generated one, and another name replaces it; everything else updates in place and a dropped part is removed), `Tenant` (`Ref` returns the name; an update leaves resources associated outside the stack, and a `ReputationEntity` that the template drops; without `SuppressionAttributes` the tenant uses the account's suppression list), `VdmAttributes` (turns the Region's Virtual Deliverability Manager on, over settings it has; `Ref` returns a generated name; a stack's delete turns it off) |
| DynamoDB | `Table` (`ResourcePolicy` applied on create and update, and detached when an update removes it; the DynamoDB Local backend refuses a declared one; `TimeToLiveSpecification`, `PointInTimeRecoverySpecification` (recovery on or off with its `RecoveryPeriodInDays`, turned off when an update removes the block; the DynamoDB Local backend keeps recovery off), `DeletionProtectionEnabled` and `KinesisStreamSpecification` applied on create and update; failed updates restore prior settings; while `DeletionProtectionEnabled` is on, the table outlives a stack delete, a rollback, its removal from the template and its replacement, and that delete is reported as `DELETE_FAILED`; rename an enabled TTL attribute by disabling it in one update and enabling the new attribute in a later one; enabling `KinesisStreamSpecification` has DynamoDB create the `AWSServiceRoleForDynamoDBKinesisDataStreamsReplication` service-linked role where the account has none yet, as a direct `EnableKinesisStreamingDestination` does; with the DynamoDB Local backend, `StreamArn` is checked as on AWS but nothing is forwarded; `GlobalSecondaryIndexes` (an update creates or deletes one index, as on AWS), `BillingMode`, `SSESpecification`, `TableClass`, `OnDemandThroughput` and `ContributorInsightsSpecification` applied on create and update; changed keys, local secondary indexes or attribute types replace the table; the DynamoDB Local backend keeps no encryption setting; a `StreamSpecification` `ResourcePolicy` applied to the table's stream on create and update, and detached when an update removes it; a stream switched off keeps its policy, as on AWS; `ImportSourceSpecification` creates the table with the items of the S3 objects it names (see [A DynamoDB table imported from S3](#a-dynamodb-table-imported-from-s3)); `VectorIndexes` applied on create and update (see [Vector indexes of a DynamoDB table](#vector-indexes-of-a-dynamodb-table))), `GlobalTable` (`GlobalSecondaryIndexes`, `BillingMode` and `SSESpecification` applied on create and update, the last with the AWS managed key; the throughput settings and the settings of the replica in the stack's Region applied on create and update (see [Settings of a DynamoDB global table](#settings-of-a-dynamodb-global-table)); `MultiRegionConsistency` and `GlobalTableWitnesses` applied on create and update; `TableType: Regional` disassociates the replica in the stack's Region and keeps the table; `VectorIndexes` applied on create and update (see [Vector indexes of a DynamoDB table](#vector-indexes-of-a-dynamodb-table)); an update with another `TableName`, changed keys or local secondary indexes replaces the table, and one that changes only the type of an attribute fails; a replica's own `SSESpecification` is not read; the `ResourcePolicy` of the replica in the stack's Region applied on create and update, and detached when an update removes it, and that replica's `ReplicaStreamSpecification` `ResourcePolicy` applied to the table's stream the same way; another Region's replica policies are not attached, which a stack event says) |
| Lambda | `Function` (Zip via S3/inline `ZipFile`, Image, and the `hot-reload` bind-mount bucket), `LayerVersion`, `EventSourceMapping` (SQS, Kinesis, DynamoDB Streams; mappings to Kafka, Amazon MQ and Amazon DocumentDB are kept but not polled; a changed `EventSourceArn`, `StartingPosition`, `StartingPositionTimestamp` or `SelfManagedEventSource` replaces the mapping), `Version`, `Alias` (also what SAM's `AutoPublishAlias` expands into), `Permission`, `CodeSigningConfig`, `EventInvokeConfig` (also what a SAM function's `EventInvokeConfig` expands into), `LayerVersionPermission`, `MicrovmImage`, `NetworkConnector`, `ResourcePolicy` (full function, version and alias ARNs only, as Lambda takes them; overwrites the target's existing policy, and a rollback puts it back (see [Lambda resource policies](#lambda-resource-policies))), `Url`, `WebFunction` (control plane only; the endpoint domain does not serve requests yet), `WebFunctionEndpoint`, `WebFunctionRevision` (every property is createOnly, so a change mints a new revision). Inline `ZipFile` packages include the `cfn-response` (Node.js) / `cfnresponse` (Python) module AWS injects for that code path, so Solutions-style custom-resource handlers work. |
| Signer | `ProfilePermission`, `SigningProfile` |
| IAM | `Role` (another `RoleName` or `Path` replaces the role: the new one is made first, and the old one is deleted once the update is done; a role with a `RoleName` needs another one for that), `User` (a template `LoginProfile` is created, written again when an update changes it, and, when a later template drops it, deleted; an update that leaves it as it was leaves the password the user has chosen since; a login profile created through the API is removed on delete; another `UserName` replaces the user, and `Path` is changed in place), `Group`, `UserToGroupAddition`, `AccessKey`, `Policy`, `RolePolicy`, `UserPolicy`, `GroupPolicy`, `ManagedPolicy`, `InstanceProfile`, `OIDCProvider`, `SAMLProvider`, `ServerCertificate`, `ServiceLinkedRole` |
| IAM Roles Anywhere | `CRL` (`Ref` returns the ID; `CrlData` is the CRL as PEM or in Base64; another `TrustAnchorArn` is refused, as `UpdateCrl` takes none), `Profile` (`Ref` returns the ID; an update keeps the settings that the template drops, but deletes the `AttributeMappings` it drops), `TrustAnchor` (`Ref` returns the ID; an update keeps the settings that the template drops, but resets the `NotificationSettings` it drops) |
| IAM Access Analyzer | `Analyzer` (`Ref` returns the ARN; a Region has one analyzer of an `ACCOUNT` type, so a second one fails; an update leaves a configuration that the template drops) |
| Organizations | `Organization`, `OrganizationalUnit`, `Account`, `Policy` (a dropped `Description` becomes empty), `ResourcePolicy` |
| Resource Access Manager | `PrincipalAssociation` (`Ref` returns `<share ARN>|<principal>`; a principal that the share has already fails, and one outside the organization has to accept the invitation, or fails when the share allows no external principals), `ResourceAssociation` (`Ref` returns `<share ARN>|<resource ARN>`; a resource that the share has already fails), `ResourceShare` (`Ref` returns the ARN; `AllowExternalPrincipals` is true when the template leaves it out; an update takes away the principals and resources that the template no longer lists; a permission of an account fails the share, and managed permissions are not looked at) |
| IAM Identity Center | `Application` (`Ref` and `ApplicationArn` return the ARN; an update leaves a dropped setting and the portal's `Visibility`, which `UpdateApplication` cannot change), `ApplicationAssignment` (`Ref` returns `<application ARN>|<principal type>|<principal ID>`), `Assignment`, `Instance`, `InstanceAccessControlAttributeConfiguration` (`Ref` returns the instance's ARN; an instance has one, so another fails), `PermissionSet` |
| Identity Store | `Group` (`Ref` returns `<group ID>|<identity store ID>`; an update leaves an attribute that the template drops), `GroupMembership` (`Ref` returns `<membership ID>|<identity store ID>`), `User` (`Ref` returns the ARN; an update leaves an attribute that the template drops) |
| SSM | `Association` (Backing configuration, references, updates, rollback and deletion; State Manager runs it as one `CreateAssociation` makes, see [State Manager associations](ssm.md#state-manager-associations)), `Document` (JSON content, version selection, replacement and rollback; see SSM documents for unsupported properties), `Parameter`, `PatchBaseline` (backed by SSM configuration, tags and patch-group bindings; OperatingSystem changes replace the baseline; DefaultBaseline only registers a default; does not execute patches on managed nodes), `ResourceDataSync` (owns SSM inventory delivery configuration with legacy or nested S3 destinations; destination changes require replacement; checks SSM admission status; does not collect guest inventory), `ResourcePolicy` (for an Advanced parameter or the Region's OpsItem group; `Ref` returns `<policy ID>|<resource ARN>`; a policy that is there already fails the create), `ServiceSetting` (`Ref` returns the ARN; takes over the value the setting has, and a delete resets it to the default) |
| KMS | `Key` (created with `Description`, `KeyPolicy`, `KeySpec`, `KeyUsage`, `Origin`, `MultiRegion`, `Enabled`, `EnableKeyRotation`, `RotationPeriodInDays`, `PendingWindowInDays` and `Tags`; updated in place for `Description`, `KeyPolicy`, `Enabled`, `EnableKeyRotation`, `RotationPeriodInDays`, `PendingWindowInDays` and `Tags`, keeping tags added outside the stack and those changed there whose value the template keeps; `RotationPeriodInDays` applies only while `EnableKeyRotation` is true; a template that drops `Description`, `Enabled` or `EnableKeyRotation` clears the description, enables the key and turns rotation off, a dropped `RotationPeriodInDays` goes back to 365 days, a dropped `KeyPolicy` restores the account default, and one the stack never declared keeps the value set outside it; a rotation change on a key that stays disabled fails, as AWS raises `DisabledException`; a change to `KeySpec`, `KeyUsage`, `Origin` or `MultiRegion` fails the update, as on AWS, and the stack rolls back; a key that leaves its stack is scheduled for deletion after `PendingWindowInDays`, 30 days without one), `Alias`, `ReplicaKey` (replicates the key at `PrimaryKeyArn` into the stack's Region; deploying it needs `kms:ReplicateKey` on the primary key and `kms:CreateKey`, and another `KeyPolicy` needs `kms:PutKeyPolicy`; every property but `PrimaryKeyArn` updates in place, a dropped `Description` becoming empty and a dropped `Enabled` true; a replica that leaves its stack is scheduled for deletion after `PendingWindowInDays`, 30 days without one) |
| Payment Cryptography | `Alias` (without a `KeyArn` an update detaches it from its key), `Key` (`Ref` returns the ARN; `Enabled`, `Policy`, `ReplicationRegions` and `Tags` update in place, and a change of what is fixed at creation fails; a deleted key is `DELETE_PENDING` for seven days) |
| Secrets Manager | `Secret`, `ResourcePolicy`, `RotationSchedule`, `SecretTargetAttachment` |
| Security Hub | `ActionTarget` (`Ref` returns the ARN), `AutomationRule` (`Ref` returns the ARN; a status or `IsTerminal` that the template drops stays), `ConfigurationPolicy` (`Ref` returns the ARN; an update leaves a description that the template drops), `DelegatedAdmin` (`Ref` returns `<account>/<Region>`; only the management account of an organization can make it), `FindingAggregator` (`Ref` returns the ARN; it fails when the account has one), `Hub` (`Ref` returns the ARN; it fails when Security Hub is on already; another `EnableDefaultStandards` changes nothing later), `Insight` (`Ref` returns the ARN), `OrganizationConfiguration` (`Ref` returns `<account>/<Region>/securityhub-organization-configuration`; a deleted one leaves local configuration that enables nothing in new accounts), `PolicyAssociation` (`Ref` returns `<TargetType>/<TargetId>`; it fails when the target has a policy of its own already), `Standard` (`Ref` returns the ARN of the subscription; it fails when the standard is enabled already, as those of `EnableDefaultStandards` are; `DisabledStandardsControls` is ignored) |
| ECR | `PullThroughCacheRule` (every change replaces it, and one that keeps `EcrRepositoryPrefix` fails; `UpstreamRoleArn` is accepted and ignored), `PullTimeUpdateExclusion` (`Ref` returns the principal's ARN; one that is excluded already fails), `RegistryPolicy`, `RegistryScanningConfiguration` (the one scanning configuration of the registry in the stack's Region, whatever it held before; deleting it leaves basic scanning without rules), `ReplicationConfiguration` (the one replication configuration of the registry in the stack's Region, whatever it held before; deleting it removes every rule), `Repository`, `RepositoryCreationTemplate` (another `Prefix` replaces it, everything else updates in place and a dropped property goes back to its default) |
| ECS | `Cluster` (`Tags` are applied on create and updated in place, keeping tags added outside the stack; a create or a replacement under a name that is already taken fails), `TaskDefinition` (`Tags` are applied on create, and an update that changes only them keeps the revision and the tags added outside the stack), `Service` (`Tags` are applied on create and updated in place, keeping tags added outside the stack), `CapacityProvider`, `ClusterCapacityProviderAssociations`, `PrimaryTaskSet` (`Ref` returns `<cluster name>|<service name>`; deleting it leaves the service its primary task set), `TaskSet` (for a service with the `EXTERNAL` deployment controller; `Ref` returns `<cluster name>|<service name>|<Id>`; a dropped `Scale` stays; deleting it does not wait for a scale of zero) |
| EFS | `FileSystem` (metadata only, there is no NFS data plane), `MountTarget` (`SecurityGroups` update in place, every other property replaces), `AccessPoint` (`AccessPointTags` update in place, every other property replaces) |
| EKS | `AccessEntry` (`Ref` and `AccessEntryArn` return the entry's ARN; `Type` is `STANDARD`, `EC2_LINUX` or `EC2`; the entry waits for a cluster that still starts; `Username`, `KubernetesGroups`, `AccessPolicies` and `Tags` update in place, a dropped username or group list going back to EKS's default and a dropped access policy being disassociated, while policies and tags added outside the stack stay; a stack rollback restores the settings before; a change to `ClusterName` or `PrincipalArn` replaces the entry, one to `Type` alone fails, as a principal has one entry on a cluster; whoever runs the stack needs the `eks` permission of each request), `Addon` (`Ref` returns `cluster|addon` and `Arn` the add-on's ARN; the resource completes once the add-on is `ACTIVE`; `AddonVersion`, `ServiceAccountRoleArn`, `ConfigurationValues`, `PodIdentityAssociations` and `Tags` update in place with the template's `ResolveConflicts`, a dropped one staying as it is while an empty `PodIdentityAssociations` removes the add-on's associations; a stack rollback restores the settings before; a change to `ClusterName` or `AddonName` replaces the add-on, one to `NamespaceConfig` alone fails, as a cluster has one add-on of a name; with `PreserveOnDelete` the stack deletes the add-on as `DeleteAddon` does with `preserve`), `Cluster` (complete once the cluster is `ACTIVE`, and failed with its `health.issues` when it ends `FAILED`; created with `Name`, `Version`, `RoleArn`, `Tags`, `EncryptionConfig`, `ResourcesVpcConfig`, `Logging`, `AccessConfig`, `UpgradePolicy`, `DeletionProtection`, `ZonalShiftConfig`, `RemoteNetworkConfig`, `ControlPlaneScalingConfig`, `KubeApiServerConfig`, `KubeSchedulerConfig`, `KubeControllerManagerConfig`, `ComputeConfig`, `StorageConfig` and `KubernetesNetworkConfig.IpFamily`, `ServiceIpv4Cidr` and `ElasticLoadBalancing`, a replacement included; a change to `EncryptionConfig`, `IpFamily` or `ServiceIpv4Cidr` replaces the cluster with the new value applied; `ServiceIpv6Cidr` and `ResourcesVpcConfig.ControlPlaneEgressMode` are accepted and ignored; updated in place for `Tags`, keeping tags added outside the stack, for `Logging`, for `AccessConfig.AuthenticationMode` (a mode cannot be moved back, so a stack update that does so fails, and a stack rollback restores it), for `UpgradePolicy` (a dropped one returns the cluster to `EXTENDED`), for `DeletionProtection` (a dropped one stays as it is, and a protected cluster refuses its delete, a stack's too), for `ZonalShiftConfig`, `ControlPlaneScalingConfig`, `KubeApiServerConfig`, `KubeSchedulerConfig` and `KubeControllerManagerConfig` (a dropped one stays as it is, and a change to one of the last three replaces the cluster's k3s node on its data volume), for `Version` through `UpdateClusterVersion` with the template's `Force` and `RollbackConfig` (up or back by one minor version, complete once that update has ended and failed when it fails; a way back leaves the k3s the cluster runs, a dropped one stays as it is, and a stack rollback leaves the new version, as on AWS), for `RemoteNetworkConfig` (a dropped one is removed), for the EKS Auto Mode properties `ComputeConfig`, `StorageConfig` and `KubernetesNetworkConfig.ElasticLoadBalancing` through `UpdateClusterConfig` (a dropped one is read as disabled, a stack update that leaves the three neither all enabled nor all disabled fails as `UpdateClusterConfig` refuses it, and a stack rollback restores the configuration before) and for `ResourcesVpcConfig` endpoint access, `PublicAccessCidrs`, subnets and security groups (one that the same update replaces included); a change to `Name`, `RoleArn`, `EncryptionConfig`, `BootstrapSelfManagedAddons`, `OutpostConfig`, `AccessConfig.BootstrapClusterCreatorAdminPermissions`, `KubernetesNetworkConfig.IpFamily` or `KubernetesNetworkConfig.ServiceIpv4Cidr` replaces the cluster, as the registry marks them create-only, and deletes the old one once the update commits), `FargateProfile` (`Ref` returns `cluster/profile` and `Arn` the profile's ARN; `Tags` update in place, keeping tags added outside the stack; a change to any other property replaces the profile, and fails for one that keeps its `FargateProfileName`; the profile is metadata, as `CreateFargateProfile` makes it), `IdentityProviderConfig` (`Ref` returns `cluster/oidc/name` and `IdentityProviderConfigArn` the provider's ARN; `Tags` update in place, keeping tags added outside the stack; a change to any other property replaces the provider, taking the old one off the cluster first, as a cluster before Kubernetes 1.32 has one; a stack rollback gives it back; the cluster does not accept the provider's tokens), `Nodegroup` (created with every property its template declares, and complete once the nodegroup is `ACTIVE`; `ForceUpdateEnabled` has nothing to force, as Floci drains no node; updated in place for `Tags`, keeping tags added outside the stack, for `ScalingConfig` (the nodegroup's Auto Scaling group takes the new sizes), `Labels`, `Taints`, `UpdateConfig`, `NodeRepairConfig` and `WarmPoolConfig`, for `Version` (up to the cluster's version, or back by one minor version), for `ReleaseVersion` and for `LaunchTemplate` (another version of the same launch template); a dropped one of these stays as it is, a value the nodegroup cannot take fails the update, and a stack rollback restores the settings before; the cluster's one running node is not replaced or relabelled by an update; a change to `ClusterName`, `NodegroupName`, `NodeRole`, `Subnets`, `AmiType`, `CapacityType`, `DiskSize`, `InstanceTypes` or `RemoteAccess` replaces the nodegroup, as the registry marks them create-only, and deletes the old one once the update commits), `PodIdentityAssociation` (`Ref` returns the association's ID, and `AssociationArn`, `AssociationId` and `ExternalId` are its attributes; `RoleArn`, `TargetRoleArn`, `DisableSessionTags`, `Policy`, `WorkloadIdentityConfig` and `Tags` update in place, a dropped one staying as it is, except `TargetRoleArn` once `WorkloadIdentityConfig` is enabled; a stack rollback restores the settings before; a change to `ClusterName`, `Namespace` or `ServiceAccount` replaces the association) |
| EMR | `Cluster` (created through `RunJobFlow`, once it is waiting or running, its master, core and task groups or fleets as `RunJobFlow`'s `InstanceGroups` or `InstanceFleets`; `AdditionalInfo` goes to `RunJobFlow` as text, an object as its JSON, and is kept with the cluster, though no EMR API returns it; `Instances`' `HadoopVersion` is accepted with a warning and not stored; task groups and fleets need unique names; a template that sets the read-only `Id` or `MasterPublicDNS` is refused; updated in place for `AutoTerminationPolicy`, `ManagedScalingPolicy`, `StepConcurrencyLevel`, `VisibleToAllUsers`, `Tags` (keeping tags added outside the stack), `TerminationProtected`, `UnhealthyNodeReplacement`, a core or task group's `InstanceCount` and `AutoScalingPolicy` and a core or task fleet's target capacities, a dropped one taking its default; any other change, within `Instances` included, replaces the cluster and terminates the old one once the update commits; a termination-protected cluster refuses the delete), `InstanceGroupConfig` (a `TASK` group, the one role the reference allows, added through `AddInstanceGroups`; `InstanceCount` and `AutoScalingPolicy` update in place, and a create-only change adds a new group; the delete removes its policy and shrinks it to nothing, as a group cannot be removed from its cluster), `InstanceFleetConfig` (a `TASK` fleet, the one type the reference allows, added through `AddInstanceFleet`; `TargetOnDemandCapacity`, `TargetSpotCapacity`, `InstanceTypeConfigs` and `ResizeSpecifications` update in place through `ModifyInstanceFleet`, and a create-only change adds a new fleet; a rollback puts them back, but not an instance type the update added, which every later `ModifyInstanceFleet` must include, nor resize specifications where the fleet had none, which no request can clear, and dropped configs or resize specifications are kept for the same reason; the delete shrinks the fleet to nothing, as a fleet cannot be removed from its cluster), `Step` (added through `AddJobFlowSteps`, `LogUri` and `EncryptionKeyArn` as its `StepMonitoringConfiguration`; every property is create-only, so a change adds a new step, and a step stays in its cluster's history when deleted, as the schema's delete handler calls nothing), `SecurityConfiguration` (created with `Name`, generated when the template gives none, and the `SecurityConfiguration` JSON, as an object or its text; both are create-only, so any change replaces it and deletes the old one once the update commits, and a change that keeps a template's own `Name` is refused, as for every custom-named resource), `Studio` (created with every property; a template that sets the read-only `Arn`, `StudioId` or `Url` is refused; updated in place through `UpdateStudio` for `Name`, `Description`, `SubnetIds` and `DefaultS3Location`, a dropped setting kept as it is, and for `Tags`, keeping tags added outside the stack; a change to `IdpAuthUrl` or `IdpRelayStateParameterName` is accepted with a warning and not applied, as no Studio API changes them; a rollback puts back the name, description, location and tags, but not subnets an update added, which `UpdateStudio` cannot take away; a change to a create-only property replaces the Studio and deletes the old one once the update commits), `StudioSessionMapping` (`Ref` is `StudioId|IdentityType|IdentityName`, the schema's primary identifier; `SessionPolicyArn` updates in place, and a change to any of the three others replaces the mapping) |
| EMR on EKS | `JobTemplate` (`Ref` returns the ARN; every change makes another template), `VirtualCluster` (created with `Name`, `ContainerProvider`, `SecurityConfigurationId`, `SessionEnabled` and `Tags`; a template that sets the read-only `Arn` or `Id` is refused; updated in place for `Tags` alone, which end as the template lists them, any other but an `aws:` one removed; a change to any other property replaces the virtual cluster, as the registry marks them create-only, and terminates the old one once the update commits; an update of a virtual cluster that is terminated or gone fails) |
| EMR Serverless | `Application` (created with every property, `Name` and `Type` included; updated in place through `UpdateApplication` for the settings a template changes, a dropped setting kept as it is but for `InitialCapacity`, which is cleared, and for `Tags`, which end as the template lists them, any other removed; a change to `Name` or `Type` replaces the application and deletes the old one once the update commits; neither an update nor a delete stops a `STARTED` application, so one it refuses fails the resource, as on AWS) |
| RDS | `DBInstance` (starts a real container), `DBCluster` (starts a real container), `DBSubnetGroup` (`DBSubnetGroupDescription`, `SubnetIds` and `Tags` update in place), `DBParameterGroup` (`Parameters` are applied on create, and an update resets the ones the template drops, keeping parameters set outside the stack; a template without `Parameters` resets none), `DBClusterParameterGroup` (`Parameters`, which the template must have, are applied on create, and an update resets the ones the template drops, keeping parameters set or changed outside the stack), `ClusterSnapshot` (holds the cluster's data, of PostgreSQL engines; `Ref` returns the ARN; only the tags change in place), `DBClusterEndpoint` (`Ref` returns the endpoint's ARN; `CustomEndpointType`, `StaticMembers`, `ExcludedMembers` and `Tags` update in place, and an update without either member list leaves the endpoint's members as they are, as `ModifyDBClusterEndpoint` does), `DBProxy` (another name, engine family, subnet list or network type makes a new proxy, which needs another `DBProxyName`; everything else updates in place), `DBProxyEndpoint` (`VpcSecurityGroupIds` and `Tags` update in place; another proxy, subnet list or network type makes a new endpoint, which needs another `DBProxyEndpointName`; a changed `TargetRole` is refused), `DBProxyTargetGroup` (configures the proxy's `default` group; updates in place, and moves to the new proxy's group when `DBProxyName` changes), `DBSnapshot` (holds the instance's data; `Ref` returns the ARN; only the tags change in place), `EventSubscription` (another name or topic replaces the subscription; everything else updates in place, keeping source ids and tags added outside the stack), `GlobalCluster` (`DeletionProtection`, `EngineVersion` and `Tags` update in place; `GlobalEndpoint` has no value), `Integration` (`IntegrationName`, `DataFilter`, `Description` and `Tags` update in place; another source, target, key or encryption context makes a new integration; `Statistics` has no value), `OptionGroup` (`OptionConfigurations` and `Tags` update in place, keeping options and tags added outside the stack; any other change replaces the group) |
| DocumentDB | `DBCluster` (starts a real container; an update leaves a setting that the template drops, and leaves the master password), `DBClusterParameterGroup` (`Parameters` and `Tags` update in place, and a parameter that the template drops is reset), `DBInstance` (an update leaves a setting that the template drops), `DBSubnetGroup` (`Ref` returns the name in lower case; `DBSubnetGroupDescription`, `SubnetIds` and `Tags` update in place) |
| Neptune | `DBCluster` (starts a real container; an update leaves a setting that the template drops, but for `EnableCloudwatchLogsExports` and `AssociatedRoles`, which follow the template; `DBPort` counts for a create alone), `DBClusterParameterGroup` (`Parameters` and `Tags` update in place, and a parameter that the template drops is reset), `DBInstance` (needs a `DBClusterIdentifier`; an update leaves a setting that the template drops), `DBParameterGroup` (`Parameters` and `Tags` update in place, and a parameter that the template drops is reset), `DBSubnetGroup` (`Ref` returns the name in lower case; `DBSubnetGroupDescription`, `SubnetIds` and `Tags` update in place) |
| SageMaker | `CodeRepository` (`Ref` returns the ARN; a secret that the template drops stays), `Domain` (`Ref` returns the domain's ID; a setting that the template drops stays; a domain with user profiles is not deleted; Floci starts no apps in it), `Endpoint` (`Ref` returns the ARN; starts a real container, and the stack waits until the endpoint is `InService`; another `EndpointConfigName` starts the container again), `EndpointConfig` (`Ref` returns the ARN; only its tags change in place; Floci keeps the settings, and only the first variant's `ModelName` counts for the endpoint), `Model` (`Ref` returns the ARN; only its tags change in place), `ModelPackageGroup` (`Ref` returns the ARN; a policy that the template drops is deleted), `NotebookInstance` (`Ref` returns the ARN; an update stops an instance that runs and starts it again; a setting that the template drops stays; no Jupyter server runs in it), `NotebookInstanceLifecycleConfig` (`Ref` returns the ARN; a script that the template drops stays), `UserProfile` (`Ref` returns `<profile name>|<domain ID>`; a setting that the template drops stays) |
| Network Firewall | `Firewall` (`Ref` returns the ARN; Floci inspects no traffic with it; the proxy mode properties are ignored), `FirewallPolicy` (`Ref` returns the ARN; a description that the template drops stays), `LoggingConfiguration` (`Ref` returns the ARN of the firewall; Floci writes no firewall logs), `RuleGroup` (`Ref` returns the ARN; a description or summary configuration that the template drops stays) |
| Aurora DSQL | `Cluster` |
| ElastiCache | `CacheCluster` (starts a real container; an update [changes only its security groups and tags or replaces it](elasticache.md#updates-by-a-cloudformation-stack)), `ReplicationGroup` (starts a real container; an update [changes part of its settings in place](elasticache.md#updates-by-a-cloudformation-stack)), `SubnetGroup`, `User` (Tags are ignored), `UserGroup` (Tags are ignored), `ServerlessCache` (GetAtt uses the dotted Endpoint.* and ReaderEndpoint.* form; `FinalSnapshotName` takes a [serverless snapshot](elasticache.md#serverless-snapshots) when the stack deletes or replaces the cache, and a snapshot that cannot be taken keeps the cache and fails the delete), `ParameterGroup` (has a generated name; `Description`, `Properties` and `Tags` update in place, a dropped parameter goes back to the family's default and one set outside the stack stays; another `CacheParameterGroupFamily` replaces it), `Snapshot` (of a replication group with cluster mode disabled and a running container; `Ref` returns the ARN; only the tags change in place) |
| Elastic Beanstalk | `Application` (`Ref` returns the name; `ResourceLifecycleConfig` [deletes old versions](elastic-beanstalk.md#version-lifecycle) each time a version is created), `ApplicationVersion` (`Ref` returns the version label, which is generated), `ConfigurationTemplate` (`Ref` returns the name, which is generated; an option that the template drops keeps its value), `Environment` (`Ref` returns the name; an option that the template drops keeps its value, as on AWS; the environment is `Ready` at once and runs nothing) |
| Redshift | `Cluster` (single-node container, with the node count stored and reported; Port and non-dev DBName ignored; encryption, maintenance window and track, version upgrade, enhanced VPC routing, cluster version and Availability Zone settings are stored and reported only; an update that changes ResourceAction pauses the cluster, or resumes one the previous template paused; a failover changes nothing), `ClusterParameterGroup`, `ClusterSubnetGroup`, `ClusterSecurityGroup` (accepted; no EC2-Classic security group model), `EventSubscription`, `Integration` (DynamoDB zero-ETL and S3 event integrations; `IntegrationName` and `Tags` update in place, any other change replaces it), `ScheduledAction` (`PauseCluster` and `ResumeCluster` targets; a new `ScheduledActionName` replaces it, every other property updates in place and keeps its value when the template drops it), `Snapshot` (dumps the cluster; `Ref` returns the ARN; a dropped `ManualSnapshotRetentionPeriod` stays), `SnapshotCopyGrant` (`Ref` returns the ARN; only the tags change in place), `SnapshotSchedule` (`Ref` returns the ARN; the definitions and tags change in place) |
| Redshift Serverless | `Namespace` (Managed admin credentials use Secrets Manager; FinalSnapshotName takes a final snapshot when the namespace is deleted; RedshiftIdcApplicationArn is ignored; GetAtt uses the dotted Namespace.* form), `Workgroup` (starts a real container; one workgroup per namespace; capacity, VPC and price-performance settings are stored only; SnapshotName or SnapshotArn restores the namespace when the workgroup is created or the value changes, and a rolled-back update does not undo it; RecoveryPointId is ignored; GetAtt uses the dotted Workgroup.* form), `Snapshot` (only `RetentionPeriod` updates in place; a dropped one stays) |
| OpenSearch Service | `Domain` (created and updated through the OpenSearch Service API, each step waiting until the domain has stopped processing; a new `DomainName` replaces it, and so does a new `EngineVersion` unless the update policy has `EnableVersionUpgrade`; other settings and `Tags` update in place, keeping tags added outside the stack; `Ref` returns the name, and `DomainEndpoint` what `DescribeDomain` reports as `Endpoint`) |
| EC2 | `VPC` (`Tags` update in place, keeping tags added outside the stack; its block may come out of an IPAM pool, and another pool or `Ipv4NetmaskLength` replaces the VPC, as another `VpcEncryptionControl` does; deleted on stack teardown; a VPC with dependents outside the stack, including anything still holding a network interface in its subnets (an instance that is not terminated, a NAT gateway that is not deleted or failed, a standalone interface, an interface endpoint), fails the delete with `DependencyViolation`, as on AWS), `Subnet` (another `Ipv6CidrBlock` takes the place of the old one in place, a dropped one is taken away, and both fail while an interface has an address in the old one; `EnableDns64`, `EnableLniAtDeviceIndex` and `PrivateDnsNameOptionsOnLaunch` are applied on create and on update in place, a dropped one staying as it is, and a failed update puts them back; `Ipv6Native` and `OutpostArn` are stored with the subnet and a change replaces it, an Outpost being recorded and not looked up; its blocks may come out of IPAM pools that plan the space of its VPC, and another pool or netmask length replaces the subnet), `SecurityGroup` (inline `SecurityGroupIngress`/`SecurityGroupEgress` supported; the first inline egress rules replace the default egress, IPv4 and IPv6, which does not come back when they are removed or rolled back; an empty `SecurityGroupEgress` keeps it; `MaxRules` sets the group's rule limit at creation and an update sets it in place, a failed update putting the prior limit back; `Tags` update in place, keeping tags added outside the stack; a failed stack update puts the rules and tags of a group it changed in place back), `SecurityGroupIngress`, `SecurityGroupEgress` (creating a rule revokes the default egress of a group in the same stack, IPv4 and IPv6, except a default that the stack declares; a rule equal to a default takes it over, as CDK writes with `disableInlineRules`; a group outside the stack keeps its defaults), `InternetGateway`, `EgressOnlyInternetGateway`, `RouteTable`, `SubnetRouteTableAssociation` (takes the subnet over from its association with another route table, also one made outside the stack, and shares the one with the same table, which goes with the last resource of the stack that has it; each move gives `Ref` another ID, and a failed create or update gives the subnet its former association back, unless the subnet has another one since), `Route` (`InstanceId`, `NetworkInterfaceId` and `TransitGatewayId` are targets, checked as `CreateRoute` checks them: a transit gateway needs an available attachment in the route table's VPC, so the route names the attachment in `DependsOn`; `VpcEndpointId` must name an endpoint that exists, is described as the route's gateway and turns the route to `blackhole` when the endpoint is deleted; `CarrierGatewayId`, `LocalGatewayId`, `CoreNetworkArn` and `OdbNetworkArn` are stored and described as given, not looked up, and no traffic is routed through them), `NatGateway` (zonal or regional; a change to the `Secondary*` address properties or to `AvailabilityZoneAddresses` updates the gateway in place), `EIP`, `Instance` (`Tags` update in place, keeping tags added outside the stack; another `LaunchTemplate` or version of it replaces the instance), `LaunchTemplate`, `VPCGatewayAttachment`, `VPCEndpoint`, `NetworkAcl`, `NetworkAclEntry`, `SubnetNetworkAclAssociation`, `FlowLog` (`Tags` are applied and updated in place, keeping tags added outside the stack; any other change replaces it), `CapacityReservation` (a delete cancels it; `UnusedReservationBillingOwnerId` is ignored), `ClientVpnAuthorizationRule` (`Ref` returns `<endpoint ID>|<CIDR>`, with `|<group ID>` for a rule of one group), `ClientVpnEndpoint` (`Ref` returns the endpoint's ID; `AuthorizationPolicy`, `DevicePostureOptions`, `TransitGatewayConfiguration` and the IP address types are ignored), `ClientVpnRoute` (`Ref` returns `<endpoint ID>|<subnet ID>|<CIDR>`), `ClientVpnTargetNetworkAssociation` (`Ref` returns the association's ID; `AvailabilityZone` and `AvailabilityZoneId`, which are for an endpoint of a transit gateway, are ignored), `CustomerGateway` (`Tags` update in place, every other change replaces it; one with the same address, ASN, certificate and device name as an existing gateway is that gateway, as `CreateCustomerGateway` answers), `DHCPOptions`, `EC2Fleet` (`Ref` returns the fleet's ID; the capacity and its termination policy change in place on a `maintain` fleet, and a delete ends the fleet's instances and waits for them; `ReservedCapacityOptions` is ignored), `EIPAssociation` (`AllocationId`, or the public address in `EIP`, with an instance or a network interface; every change replaces it, which moves the address at once, and a failed update puts the address back under a new association id), `GatewayRouteTableAssociation` (`Ref` and `AssociationId` return the association's ID, which is another one once `RouteTableId` has changed; the gateway has to be attached to the route table's VPC first, so give the resource a `DependsOn` on the `AWS::EC2::VPCGatewayAttachment`; Floci keeps the association but doesn't route the gateway's incoming traffic by it), `Host` (`Ref` returns the ID; a dropped setting stays; one that carries instances isn't released), `IPAM` (`Ref` returns the IPAM's ID; one that still has pools is not deleted; `DefaultResourceDiscoveryOrganizationalUnitExclusions` is ignored), `IPAMAllocation` (`Ref` returns `<pool ID>|<allocation ID>|<CIDR>`), `IPAMPool` (`Ref` returns the pool's ID; a change of `ProvisionedCidrs` leaves the CIDRs of `AWS::EC2::IPAMPoolCidr`; a pool with allocations or pools of its own is not deleted; `SourceResource` names a VPC of the same account, whose address space the pool plans), `IPAMPoolCidr` (`Ref` returns `<pool ID>|<CIDR ID>`; it stays while the pool has allocations), `InstanceConnectEndpoint` (`Tags` update in place, every other change replaces it; `StateMessage` has no value), `KeyPair` (a created key's private key is stored in the `SecureString` parameter `/ec2/keypair/<KeyPairId>`, as on AWS, and deleted with the key), `NetworkInterface` (`Description`, `GroupSet`, `SourceDestCheck`, the secondary private addresses, the IPv6 addresses, the prefixes, `EnablePrimaryIpv6` and `Tags` update in place, a dropped `SourceDestCheck` becoming `true` and any other dropped one but `Tags` staying as it is, and a failed update puts them back; another primary address in `PrivateIpAddresses`, or `EnablePrimaryIpv6` turned off, replaces the interface; `ConnectionTrackingSpecification` and `InterfaceType` are accepted and ignored), `NetworkInterfaceAttachment` (`Ref` and `AttachmentId` return the attachment's ID; `DeleteOnTermination`, `true` without it, updates in place; every other change replaces it, and one that keeps the interface fails while the interface is attached; `EnaQueueCount` and `EnaSrdSpecification` are accepted and ignored), `PlacementGroup` (named by `GroupName`, else by a generated name; every change replaces it, `Tags` included, and one that keeps a `GroupName` fails; without `Strategy` it is a `cluster` group, and a `spread` group without `SpreadLevel` spreads over racks; `ParentGroupId` is accepted and ignored), `PrefixList` (updated in place; an update that changes `AddressFamily`, or `MaxEntries` together with `Entries`, fails), `SecurityGroupVpcAssociation` (`Ref` returns `sg-id|vpc-id`; whatever uses the group in the other VPC needs a `DependsOn` on the association), `Snapshot` (`Ref` returns the ARN; the stack waits until the volume's data is copied; `Tags` update in place), `SnapshotBlockPublicAccess` (one setting per Region; a create writes over the one that is there, a delete turns it off), `SubnetCidrBlock` (`Ref` returns the association's ID; a changed property associates the new block before the old one is taken away, so another `Ipv6CidrBlock` or `Ipv6IpamPoolId` fails for a subnet that keeps its one; the delete fails while an interface has an address in the block), `SubnetCidrReservation` (`Tags` update in place, every other change replaces it, and the new reservation may have the range of the old one; `Ref` returns the reservation's ID, which the reference leaves open), `TransitGateway` (every property but `AmazonSideAsn` and `MulticastSupport`, which replace the gateway, updates in place, and a failed update puts it back; a dropped `AutoAcceptSharedAttachments`, `DnsSupport`, `SecurityGroupReferencingSupport` or `VpnEcmpSupport` goes back to its default, any other dropped one but `Tags` stays as it is; `EncryptionSupport` is accepted and ignored, so `EncryptionSupportState` is always `disabled`), `TransitGatewayAttachment` (`SubnetIds`, `Options` and `Tags` update in place, dropped options staying as they are, and a failed update puts them back; a VPC of a gateway shared by another account waits for its owner as `pendingAcceptance`, and the stack does not wait), `TransitGatewayPeeringAttachment` (`Tags` update in place, every other change replaces it; it is complete once it waits for the peer to accept it with `AcceptTransitGatewayPeeringAttachment`; `Options` are accepted and ignored), `TransitGatewayRoute` (`Ref` returns `TransitGatewayRouteTableId|DestinationCidrBlock`; another `TransitGatewayAttachmentId` or `Blackhole` points the route elsewhere without a gap, and a failed update points it back), `TransitGatewayRouteTable` (`Tags` update in place), `TransitGatewayRouteTableAssociation` (`Ref` returns `TransitGatewayRouteTableId|TransitGatewayAttachmentId`; another table for the same attachment ends the earlier association first, and a failed update restores it; an attachment that the gateway associated with its default route table is already associated, so set `DefaultRouteTableAssociation` to `disable`), `TransitGatewayRouteTablePropagation` (`Ref` returns `TransitGatewayRouteTableId|TransitGatewayAttachmentId`; every change replaces it), `TransitGatewayVpcAttachment` (`AddSubnetIds`, `RemoveSubnetIds`, `Options` and `Tags` update in place, as for `TransitGatewayAttachment`; another `SubnetIds` replaces the attachment, which fails while the VPC is attached to the same gateway), `VPCCidrBlock` (the block may come out of an IPAM pool (`Ipv4IpamPoolId`, `Ipv6IpamPoolId`); `Ipv6Pool` and `Ipv6CidrBlockNetworkBorderGroup` are refused, and so is an `Ipv6CidrBlock` without `Ipv6IpamPoolId`), `VPCDHCPOptionsAssociation`, `VPCEncryptionControl` (`Ref` returns the ID; everything but `VpcId` updates in place, a dropped mode or exclusion stays, and one that the resources of the VPC do not allow fails the resource), `VPCEndpointService`, `VPCEndpointServicePermissions`, `VPCPeeringConnection` (the connection is accepted in the same step, for a VPC of another account as `PeerRoleArn` ([permissions](#permissions-for-a-stacks-resources)); `VpcPeeringConnectionOptions`, `PeerVpcPeeringConnectionOptions` and `Tags` update in place, dropped options staying as they are, and a failed update puts them back; every other change but one of `PeerRoleArn` or `AssumeRoleRegion` replaces it; multipath resilience is ignored, so `MultipathResilienceStatus` is always `disabled`), `VPNConnection` (virtual private gateways only, and no tunnel is built; the gateways, tunnel options and tags update in place, and what a template drops of them stays), `VPNConnectionRoute` (`Ref` returns `<DestinationCidrBlock>|<VpnConnectionId>`), `VPNGateway` (`Tags` update in place, every other change replaces it), `VPNGatewayRoutePropagation` (`Ref` returns the gateway's ID; no route is propagated, because no tunnel of a VPN connection comes up), `Volume` (an empty volume or one from a snapshot; `Size`, `VolumeType`, `Iops`, `Throughput` and `Tags` update in place, a failed update putting back all but a larger `Size`, as on AWS; a change to `AvailabilityZone`, `AvailabilityZoneId`, `Encrypted`, `KmsKeyId` or `SnapshotId` fails; `SourceVolumeId` fails, as Floci copies no volumes; a key that cannot be used fails the resource; `DeletionPolicy: Snapshot` deletes the volume without a snapshot), `VolumeAttachment` (`Ref` returns `VolumeId|InstanceId`; `Device` is required, as by `AttachVolume`; every change replaces it, and one that keeps the volume fails while the volume is attached) |
| Elastic Load Balancing Classic | `LoadBalancer` |
| Elastic Load Balancing v2 | `LoadBalancer` (another `Scheme`, `Type` or `Name` replaces it; under a `Name` that stays, only another `Type` does, and the rest fails), `TargetGroup` (another `Port`, `Protocol`, `ProtocolVersion`, `VpcId`, `TargetType`, `IpAddressType` or `Name` replaces it; under a `Name` that stays the update fails), `Listener`, `ListenerRule`, `ListenerCertificate` (`Certificates` update in place, a `ListenerArn` change replaces it), `TrustStore` (`Ref` returns the ARN; the bundle is read from S3 when the stack makes the trust store and when one of the three bundle properties changes, not when the object alone does), `TrustStoreRevocation` (`Ref` returns the ARN of the trust store; `RevocationId` is the ID of the first of its lists; any change replaces it, and the new lists are in force before the old ones go) |
| Athena | `DataCatalog` (an update replaces the definition, so what the template drops is cleared; Athena sets `ConnectionType`, `Error` and `Status` itself), `NamedQuery` (`Ref` returns the ID of the query; each change replaces it), `PreparedStatement` (`Ref` returns the name; a dropped `Description` stays, as `UpdatePreparedStatement` leaves it), `WorkGroup` (an update sets what the template drops back to its default, but for `ManagedQueryResultsConfiguration`, which stays; the encryption, owner and ACL of the query results and the settings of Spark sessions are accepted and ignored) |
| Auto Scaling | `LaunchConfiguration`, `AutoScalingGroup`, `LifecycleHook`, `ScalingPolicy`, `ScheduledAction`, `WarmPool` (`Ref` returns the group's name; an update puts the whole pool, so a dropped setting goes back to its default; configuration only, as no instances are warmed) |
| Lightsail | `Disk` (`Ref` returns the name; only tags update in place; `AddOns` is ignored), `Instance` (`Ref` returns the name; ports, disks and tags update in place; `AddOns` and a changed `KeyPairName` or `UserData` are ignored), `KeyPair` (`Ref` returns the name; the stack does not give out the private key), `StaticIp` (`Ref` returns the name; without `AttachedTo` an update detaches it) |
| Application Auto Scaling | `ScalableTarget` (`ScheduledActions` are accepted and not run; Floci has no scheduled scaling), `ScalingPolicy` |
| Route 53 | `HostedZone`, `RecordSet`, `RecordSetGroup` (written in one change batch, so a record set that cannot be written leaves the zone unchanged; every record set must be in the group's hosted zone), `HealthCheck`, `CidrCollection` (`Ref` returns the ID; `Locations` are all the locations the collection has), `DNSSEC` (`Ref` returns the hosted zone's ID; the zone needs an active key-signing key, so the resource has to depend on it; it fails for a zone that is signed already; no DNS answer is signed), `DelegationSet` (`Ref` returns the ARN; one a hosted zone uses isn't deleted), `KeySigningKey` (`Ref` returns the hosted zone's ID and the key's name, joined by `|`; the KMS key has to be in `us-east-1`; the delete deactivates the key first, which fails while the zone's signing needs it), `QueryLoggingConfig` (`Ref` returns the ARN; a change deletes the zone's configuration before it makes the new one) |
| Route 53 Resolver | `FirewallConfig` (`Ref` returns the ARN; the delete puts `FirewallFailOpen` back to `DISABLED`), `FirewallDomainList` (`Ref` returns the ID; `DomainFileUrl` takes an `s3://` URI, is read again by every update and needs `s3:GetObject`; an empty or dropped `Domains` leaves the domains), `FirewallRuleGroup` (`Ref` returns the ID; an update gives the group exactly the template's rules; no `PartnerThreatProtection` or `AutoAllowlist` rules), `FirewallRuleGroupAssociation` (`Ref` returns the ID; one with `MutationProtection` has to have it turned off before the stack can change or delete it), `ResolverConfig` (`Ref` returns the ID; it fails for a VPC whose reverse DNS rules are off already, and the delete turns them on again), `ResolverDNSSECConfig` (turns DNSSEC validation on for the VPC and off again when it is deleted; it fails for a VPC that has it on already), `ResolverEndpoint` (`Ref` returns the ID; other `IpAddresses` get new network interfaces and those of the rest stay; an update leaves a setting that the template drops), `ResolverQueryLoggingConfig` (`Ref` returns the ID; any change replaces it; no query is logged), `ResolverQueryLoggingConfigAssociation` (`Ref` returns the ID; any change replaces it), `ResolverRule` (`Ref` returns the ID; another `DomainName` replaces the rule), `ResolverRuleAssociation` (`Ref` returns the ID; any change replaces it) |
| Cloud Map | `HttpNamespace`, `Instance` (`Ref` returns the instance's ID; an instance that the service has already is updated), `PrivateDnsNamespace`, `PublicDnsNamespace`, `Service` |
| API Gateway (v1) | `RestApi` (created and updated with `ApiKeySourceType`, `BinaryMediaTypes`, `DisableExecuteApiEndpoint`, `EndpointAccessMode`, `FailOnWarnings`, `MinimumCompressionSize`, `Mode`, `SecurityPolicy`, `Tags` and `Version`; `Policy` takes the place of a resource policy in the OpenAPI document, and a template that drops it clears it, unless its document has one; one that drops `BinaryMediaTypes`, `ApiKeySourceType` or `MinimumCompressionSize` puts its default back, and one that drops another of these settings keeps the value, as no AWS page says what a drop does; with an OpenAPI document, its API key source and compression size take precedence and its binary types join the declared ones; `BinaryMediaTypes` are reconciled one type at a time; once the stack has used `Tags`, an update leaves the API with exactly the tags the template lists; rollback restores what the update changed; `SecurityPolicy` and `EndpointAccessMode` (`BASIC` or `STRICT`) are stored and returned but change nothing Floci does, as the strict host and SNI checks are not made; `Parameters` say [how the `Body` is imported](api-gateway.md#v1), and an update that changes or drops them imports it again; `CloneFrom` is accepted and not stored), `Resource`, `Authorizer` (created with `Name`, `Type`, `AuthorizerUri`, `AuthorizerCredentials`, `IdentitySource`, `IdentityValidationExpression`, `AuthType`, `AuthorizerResultTtlInSeconds` and `ProviderARNs`; updated in place for those, keeping the id; a template that drops `AuthorizerResultTtlInSeconds`, `IdentitySource` or `ProviderARNs` restores the TTL of 300 and clears the identity source and the pools, dropped `AuthorizerCredentials`, `IdentityValidationExpression` and `AuthType` go, a dropped `AuthorizerUri` keeps the current one, and dropping `IdentitySource` from a `TOKEN` or `COGNITO_USER_POOLS` authorizer fails the resource, as AWS requires it there; a change to `RestApiId` replaces the authorizer, as the registry marks it create-only, and deletes the old one once the update commits; `IdentityValidationExpression` is [checked before the authorizer decides](api-gateway.md#rest-lambda-authorizers) and `AuthType` is stored and returned; `JwtConfiguration` is not stored, as the service refuses type `JWT`), `Method`, `Model`, `RequestValidator`, `Deployment` (an update that changes only `Description` keeps the deployment and the resources it published, any other makes a new deployment; `DeploymentCanarySettings` with a `StageName` makes the new deployment a canary release on that existing stage, which keeps its own deployment; the percentage, stage variable overrides and cache setting are stored and returned but no traffic is split; a stage that does not exist fails the resource, as for `CreateDeployment`; without `StageName` the settings have no effect), `Stage` (created with `RestApiId`, `StageName`, `DeploymentId`, `Description`, `AccessLogSetting`, `MethodSettings`, `Variables`, `CacheClusterEnabled`, `CacheClusterSize`, `CanarySetting`, `ClientCertificateId`, `DocumentationVersion`, `TracingEnabled` and `Tags`; updated in place for those settings, keeping other methods and the variables no template declared; a method field dropped from a retained entry keeps its value, as AWS keeps it, and rollback restores the method fields changed by the stack; a template that drops `Description` clears it, and a dropped `DeploymentId` keeps the current one; dropping a previously declared access log member clears it, even if an older deployment ignored it, while members never declared in either template are kept; rollback restores changed log members by API and stage name, including a stage recreated at the same address; stack log writes and undo treat an empty access log object as absent, without changing direct patches or scalar-only updates; settings are stored but do not deliver logs; a change to `RestApiId` or `StageName` replaces the stage, as the registry marks them create-only, and deletes the old one once the update commits unless `UpdateReplacePolicy: Retain` keeps it, a name already taken on the API fails the update; an update sets the variables a template declares and removes the ones the previous template declared and this one drops; once the stack has used `Tags`, it leaves the stage with exactly the tags the template lists; a dropped `CacheClusterEnabled`, `CacheClusterSize` or `CanarySetting` keeps its value, as no AWS page says what a drop does; a dropped `ClientCertificateId` or `DocumentationVersion` is cleared; a `DocumentationVersion` has to exist, as for `CreateStage`, and so does the client certificate or the ACM certificate that `ClientCertificateId` names; a `CanarySetting` is stored and returned but no traffic is split; rollback restores the variables, cache cluster, certificate id, canary and tags the update changed; a dropped `TracingEnabled` turns tracing off), `Account`, `DomainName` (created and updated with `RoutingMode`, `EndpointAccessMode`, `OwnershipVerificationCertificateArn` and `MutualTlsAuthentication`, beside the certificates, `SecurityPolicy`, `EndpointConfiguration` and `Tags`; an update patches the ones the template gives, and a template that drops one keeps its stored value, as no AWS page says what a drop does; the four are stored and returned but change nothing Floci does: `RoutingMode` takes only `BASE_PATH_MAPPING_ONLY` and one of the routing rule modes fails the resource, as routing rules are not emulated; a client certificate is not checked against the `TruststoreUri`, which is never read, so `MutualTlsAuthentication` needs a `TruststoreUri` and nothing more; `EndpointAccessMode` takes `BASIC` or `STRICT`, and the strict host and SNI checks are not made; the ownership verification certificate is not looked up in ACM; `EndpointConfiguration.IpAddressType` takes `ipv4` or `dualstack`, is stored, returned and patched in place, and changes nothing either, as a domain is reached over whichever address family the caller uses), `BasePathMapping`, `GatewayResponse`, `ApiKey` (created and updated with `CustomerId`, `Description`, `Enabled`, `StageKeys` and `Tags`; `StageKeys` are the stages the key is associated with, returned by `GetApiKey` as `restApiId/stageName`, and an update makes them the template list with the add and remove patches of `UpdateApiKey`; a template that drops `StageKeys` keeps them, as no AWS page says what a drop does; the stages are not checked for existence and take no part in authenticating a request, which usage plans decide; rollback restores the stages, customer id, description, enabled flag and tags the update changed; another `Name`, `Value` or `GenerateDistinctId` makes a new key, which needs another `Value` if the template gives one, as no two keys of a Region have the same), `ClientCertificate`, `DocumentationPart` (`Ref` returns the ID; it fails when the API has a part for the location already), `DocumentationVersion` (`Ref` returns `<version>|<API ID>`; a dropped `Description` is cleared, and a delete fails while a stage has the version), `UsagePlan`, `UsagePlanKey`, `VpcLink` (`Ref` returns the ID; an update leaves a description that the template drops) |
| API Gateway v2 | `Api`, `Authorizer`, `Route`, `Integration`, `Stage`, `Deployment`, `DomainName`, `ApiMapping`, `IntegrationResponse` (`Ref` returns the ID; an update leaves a setting that the template drops), `RouteResponse` (`Ref` returns the ID; an update leaves a setting that the template drops), `VpcLink` |
| AppSync | `GraphQLApi`, `GraphQLSchema`, `DataSource`, `FunctionConfiguration`, `Resolver`, `ApiKey`, `DomainName`, `DomainNameApiAssociation`. `Ref` on `GraphQLApi` and `ApiKey` returns the ARN, as on AWS. See [AppSync](appsync.md#cloudformation) for `Ref` and `Fn::GetAtt` compared with AWS. |
| Amplify Hosting | `App`, `Branch`, `Domain`, `Webhook`. `Ref` returns the ARN of each. See [Amplify](amplify.md#cloudformation) for updates. |
| Amplify Gen 3 | `App`, `Environment`, `DomainAssociation`, `IntegrationConfiguration`, `IntegrationConnection`, `NetworkConnector`. `Ref` returns the ARN of each, and the ID of an `IntegrationConnection`. See [Amplify Gen 3](amplifygen3.md#cloudformation) for updates. |
| Amplify UI Builder | `Component`, `Form`, `Theme`. `Ref` returns `<AppId>|<EnvironmentName>|<Id>`. See [Amplify UI Builder](amplifyuibuilder.md#cloudformation). |
| Step Functions | `Activity` (`Ref` and `Arn` return the activity ARN; workers poll it with GetActivityTask as one made by CreateActivity; a change to `Name` or `EncryptionConfiguration` replaces the activity and deletes the old one once the update commits; `Tags` update in place, keeping tags added outside the stack), `StateMachine`, `StateMachineAlias` (`DeploymentPreference` points the alias at its version with all traffic at once, the end state of a deployment: exact for `ALL_AT_ONCE` without `Alarms`; `LINEAR` and `CANARY` take no increments and `Alarms` are not evaluated, which a stack event says), `StateMachineVersion` |
| CodePipeline | `Pipeline`, `CustomActionType`, `Webhook` |
| CodeBuild | `Project`, `ReportGroup` (`Ref` returns the ARN; `DeleteReports` is ignored, as builds make no reports), `SourceCredential` (`Ref` returns the ARN; it fails when the account has a credential for the provider and the kind of sign-in; the token is not kept, as builds sign in to no provider, and `Username` is not stored) |
| CodeGuru Reviewer | `RepositoryAssociation` (`Ref` returns the ARN; every change makes another association) |
| CodeArtifact | `Domain` (`Ref` returns the ARN; a dropped policy is removed), `PackageGroup` (`Ref` returns the ARN; the pattern `/*` takes over the domain's root group, which still needs `codeartifact:CreatePackageGroup`, the action AWS lists for the type's create, and stays when the stack is deleted; a `DomainOwner` other than the stack's account fails), `Repository` (`Ref` returns the ARN; an update takes away the upstreams, external connection and policy that the template drops and leaves a dropped `Description`; a `DomainOwner` other than the stack's account fails) |
| CodeDeploy | `Application`, `DeploymentConfig`, `DeploymentGroup` |
| Batch | `ComputeEnvironment` (see [Batch](batch.md#cloudformation) for what replaces it), `JobQueue`, `JobDefinition`, `ConsumableResource` (`Ref` returns the ARN; an update of the tags alone leaves the quantity that jobs have used up), `SchedulingPolicy` (`Ref` returns the ARN; a dropped policy stays) |
| Cognito | `UserPool` (`ProviderURL` is the local issuer of the tokens Floci mints, `<base-url>/<pool id>`; `EnabledMfas` is applied with `SetUserPoolMfaConfig`, as on AWS, and once `SMS_MFA` is on only `MfaConfiguration: OFF` turns it off; an update that drops `AdminCreateUserConfig`, `AutoVerifiedAttributes`, `LambdaConfig`, `Policies` or `UserPoolTags` sets it back to its default, as [UpdateUserPool](https://docs.aws.amazon.com/cognito-user-identity-pools/latest/APIReference/API_UpdateUserPool.html) does), `UserPoolClient` (an update that drops `SupportedIdentityProviders` sets it back to `COGNITO`, as [UpdateUserPoolClient](https://docs.aws.amazon.com/cognito-user-identity-pools/latest/APIReference/API_UpdateUserPoolClient.html) sets a value it is not given to its default), `IdentityPool`, `IdentityPoolPrincipalTag` (`Ref` returns `IdentityPoolId|IdentityProviderName`; deploying, changing and deleting it needs `cognito-identity:SetPrincipalTagAttributeMap`; a pool with one gives no credentials, as Floci does not support them with principal tags), `IdentityPoolRoleAttachment`, `LogDeliveryConfiguration` (`Ref` and `Id` return the user pool's ID; it replaces the configuration the pool has, and deleting it leaves the pool none), `ManagedLoginBranding` (`Ref` returns the ID; it fails when the app client has a branding already; an update leaves assets that the template drops; `ReturnMergedResources` is ignored), `UserPoolDomain`, `UserPoolGroup`, `UserPoolIdentityProvider` (Ref returns the ProviderName; changing only `ProviderType` is refused, as on AWS, because the name is always the template's and the replacement would need the same address), `UserPoolResourceServer`, `UserPoolRiskConfigurationAttachment` (needs a user pool with threat protection; it fails when what it names has a risk configuration already; an update sets what the template then has, and drops the rest; of the settings only `BlockedIPRangeList` acts), `UserPoolUICustomizationAttachment` (needs a user pool with a domain; it fails when what it names has a branding already; the CSS is stored and returned, and Floci's sign-in page is not styled with it), `UserPoolUser`, `UserPoolUserToGroupAttachment` |
| Verified Permissions | `PolicyStore`, `PolicyTemplate`, `Policy`, `IdentitySource`, `PolicyStoreAlias` (`Ref` returns the name; deleting it frees the name at once) |
| ACM | `Certificate` |
| AWS Private CA | `Certificate` (issued as by `IssueCertificate`; it stays once the resource is deleted), `CertificateAuthority`, `CertificateAuthorityActivation` (`Ref` returns the ARN of the authority, which is disabled when the resource is deleted; an authority that stays disabled takes no other certificate), `Permission` |
| EventBridge | `Rule`, `EventBus`, `EventBusPolicy`, `ApiDestination`, `Archive` (`KmsKeyIdentifier` is stored and returned by DescribeArchive, and the archived events are not encrypted with it), `Connection` (Ref returns the connection name; an update changes the supplied properties in place and a dropped `KmsKeyIdentifier` or `InvocationConnectivityParameters` is cleared, a dropped `Description` stays as it is and an empty one clears it, while dropping `AuthorizationType` or `AuthParameters` is refused; another `Name` replaces it; `KmsKeyIdentifier` and `InvocationConnectivityParameters` are stored and not applied) |
| Fault Injection Service | `ExperimentTemplate` (`Ref` returns the ID; another `AccountTargeting` replaces it; a dropped `LogConfiguration` or `ExperimentReportConfiguration` stays), `TargetAccountConfiguration` (`Ref` returns `<ExperimentTemplateId>|<AccountId>`; its template needs `AccountTargeting: multi-account`) |
| Kinesis Video Streams | `Stream` (`Ref` returns the name; an update keeps a setting that the template drops and leaves the key: the API that updates a stream takes no `KmsKeyId`) |
| CloudWatch Observability Access Manager | `Link` (`Ref` returns the ARN; made only when the sink's policy lets the account link to it), `Sink` (`Ref` returns the ARN; a Region has one sink, so a sink of another name fails while the first is there; an update keeps a `Policy` that the template drops, as no request takes it away) |
| EventBridge V2 | `EventBus`, `ResourcePolicy` (Ref returns the bus ARN), `Subscriber` (delivers only to Amazon SQS queues, Amazon SNS topics and AWS Lambda functions; `Transformer` RAW or WITH_METADATA; a target parameter takes a literal or a `$events` path) |
| AppIntegrations | `EventIntegration` (the description and tags update in place; a dropped description stays) |
| EventBridge Scheduler | `Schedule`, `ScheduleGroup` |
| Managed Workflows for Apache Airflow (MWAA) | `Environment` (created and updated through the Amazon MWAA API, each step waiting for the environment to be `AVAILABLE`, or `PENDING` with customer-managed endpoints, and deleted once it is gone; a new `Name` replaces it) |
| Transfer Family | `Server` (management plane only; Ref returns the server ARN; Arn, ServerId and State attributes supported; AS2 managed egress IPs are not modeled; another `Domain` replaces the server), `User` (management plane only; Ref returns the user ARN; Arn attribute supported; a ServerId or UserName change replaces the user) |
| Backup | `BackupPlan` (an update replaces the rules and settings and gives the plan a new `VersionId`), `BackupSelection` (`Ref` returns the selection's ID; any change replaces it), `BackupVault`, `Framework` (`Ref` returns the ARN; `FrameworkStatus` is `ACTIVE` and `DeploymentStatus` `COMPLETED` at once; an update leaves a description that the template drops), `LogicallyAirGappedBackupVault` (`Ref` returns the ARN; an update deletes a dropped `AccessPolicy` or `Notifications`; `MpaApprovalTeamArn` is ignored), `ReportPlan` (`Ref` returns the ARN; an update cannot change the report template, and leaves a description that the template drops), `RestoreTestingPlan` (`Ref` returns the name; stored, never run; an update leaves a property that the template drops), `RestoreTestingSelection` (`Ref` returns the names of the plan and the selection as `plan|selection`; stored, never run; an update leaves a property that the template drops) |
| Data Lifecycle Manager | `LifecyclePolicy` (`Ref` returns the ID; an update leaves a setting that the template drops, and another `DefaultPolicy` changes nothing; no snapshots or AMIs are made) |
| Database Migration Service | `Certificate` (`Ref` returns the ARN; any change replaces it), `Endpoint` (`Ref` returns the ARN; an update merges a settings structure into the endpoint's own and keeps a setting that the template drops, but for `SslMode`, which becomes `none` again), `ReplicationConfig` (`Ref` returns the ARN; the stack makes the config without starting its replication; an update merges `ComputeConfig` into the config's own; DMS refuses to change or delete one that runs, and so does the stack), `ReplicationInstance` (`Ref` returns the ARN; Floci runs no instance, so both IP address attributes are empty, and an update leaves its `AvailabilityZone`, which `ModifyReplicationInstance` does not take), `ReplicationSubnetGroup` (`Ref` returns the identifier, which DMS keeps in lower case), `ReplicationTask` (`Ref` returns the ARN; the stack makes the task without starting it; DMS refuses to change or delete one that runs, and so does the stack) |
| DataSync | `Agent` (`Ref` returns the ARN; needs an `ActivationKey`, of which Floci takes any; `AgentName` and `Tags` update in place), `LocationAzureBlob` (`Ref` returns the ARN; an update keeps a setting that the template drops), `LocationEFS` (`Ref` returns the ARN; an update keeps a setting that the template drops), `LocationFSxLustre` (`Ref` returns the ARN; an update keeps a setting that the template drops), `LocationFSxONTAP` (`Ref` returns the ARN; an update keeps a setting that the template drops), `LocationFSxOpenZFS` (`Ref` returns the ARN; an update keeps a setting that the template drops), `LocationFSxWindows` (`Ref` returns the ARN; an update keeps a setting that the template drops), `LocationHDFS` (`Ref` returns the ARN; an update keeps a setting that the template drops), `LocationNFS` (`Ref` returns the ARN; an update keeps a setting that the template drops), `LocationObjectStorage` (`Ref` returns the ARN; an update keeps a setting that the template drops), `LocationS3` (`Ref` returns the ARN; an update keeps a setting that the template drops), `LocationSMB` (`Ref` returns the ARN; an update keeps a setting that the template drops), `Task` (`Ref` returns the ARN; the stack makes the task and starts no execution; an update keeps a setting that the template drops) |
| Glue | `Classifier` (takes one of `CsvClassifier`, `GrokClassifier`, `JsonClassifier` and `XMLClassifier`; another name or kind replaces it, and an update leaves a setting that the template drops), `Connection` (another name replaces it; an update redefines the connection, so what the template drops is cleared), `Crawler` (an update leaves a setting that the template drops, as `UpdateCrawler` does; a running crawler is stopped before it is deleted), `CustomEntityType` (an update creates it again under its name, as Glue has no update call for it), `DataCatalogEncryptionSettings` (replaces the catalog's settings and puts the defaults back when it leaves the stack), `DataQualityRuleset` (`Description`, `Ruleset` and `Tags` update in place, and a dropped `Description` stays; another `TargetTable` is ignored on an update, as `UpdateDataQualityRuleset` has none), `Database` (`Ref` returns the name in lower case; another `DatabaseName` replaces it, and another `Name` in `DatabaseInput` fails, as Glue renames no database; deleting it deletes its tables), `Job` (an update replaces the whole definition, so what the template drops is cleared, but for `GlueVersion` and `Timeout`, which stay), `Partition` (`Ref` returns `CatalogId|DatabaseName|TableName|["value"]`), `Registry` (`Ref` returns the ARN; `Description` and `Tags` update in place), `Schema` (`Ref` returns the ARN; `Compatibility`, `Description`, `CheckpointVersion` and `Tags` update in place, and a dropped `Description` or `CheckpointVersion` stays; `CheckpointVersion` is ignored when the schema is created), `SchemaVersion` (`Ref` returns the version's ID; a definition that the schema already has fails), `SchemaVersionMetadata` (`Ref` returns `SchemaVersionId|Key|Value`), `SecurityConfiguration` (an update creates it again under its name, as Glue has no update call for it), `Table` (an update replaces the table and keeps the former version, as `UpdateTable` does; `OpenTableFormatInput` makes an [Iceberg table](glue.md#iceberg-tables)), `TableOptimizer` (for an Iceberg table; `Ref` returns `TableName|DatabaseName|Type|CatalogId`, and an update replaces the whole configuration), `Trigger` (another `Type` or `WorkflowName` replaces it; an update leaves a setting that the template drops, and `StartOnCreation` counts for a create alone), `UserDefinedFunction` (`Ref` returns the ARN; an update replaces the definition), `Workflow` (an update leaves a setting that the template drops, as `UpdateWorkflow` does) |
| GuardDuty | `Detector` (one in a Region; `DataSources` turn on the features that replaced them, and a template with both fails; an update leaves the features and the frequency that the template drops), `Filter` (`Ref` returns the name; kept, as there are no findings to filter), `IPSet` (`Ref` returns the ID; the file at `Location` is not read, and nothing is matched against it; without `Activate` it is made inactive), `MalwareProtectionPlan` (management plane only: no scan runs, so the plan stays ACTIVE; Ref returns the plan id; a BucketName change is rejected), `Member` (`Ref` returns the account ID; no invitation is sent, so with the status `Invited` a member stays invited), `PublishingDestination` (`Ref` returns the destination's ID; no findings are published), `ThreatEntitySet` (`Ref` returns the ID; the file at `Location` is not read, and nothing is matched against it; without `Activate` it is made inactive), `ThreatIntelSet` (`Ref` returns the ID; the file at `Location` is not read, and nothing is matched against it; without `Activate` it is made inactive), `TrustedEntitySet` (`Ref` returns the ID; the file at `Location` is not read, and nothing is matched against it; without `Activate` it is made inactive) |
| Pipes | `Pipe` |
| Kinesis | `ResourcePolicy`, `Stream` (an update that drops `RetentionPeriodHours` sets it back to the [default](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-kinesis-stream.html) of 24, and one that drops `MaxRecordSizeInKiB` to the [default](https://docs.aws.amazon.com/streams/latest/dev/large-records.html) of 1 MiB; it turns off the `DesiredShardLevelMetrics` it drops; one that drops `RecordDistributionStrategy` sets it back to the [default](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-kinesis-stream.html) of `USER_PARTITION_KEY`, and a dropped `WarmThroughputMiBps` stays), `StreamConsumer` (each change replaces the consumer; as a name is unique in its stream, a change of `Tags` alone needs a new `ConsumerName`. `StreamARN` names a stream of the stack's account and Region) |
| Lake Formation | `DataLakeSettings` (`Ref` returns `<CatalogId>|<UniqueId>`; without `MutationType` it is `APPEND`; an update or a delete takes off the principals that the stack had added, and leaves the default permissions), `Permissions` (`Ref` returns the generated `Id`; an update or a delete revokes what the stack granted), `PrincipalPermissions` (`Ref` returns `<PrincipalIdentifier>|<ResourceIdentifier>`; a delete revokes all that the principal may do with the resource, as on AWS; a changed permission keeps the grant in place), `Resource` (`Ref` returns the ARN of the location; it fails when the location is registered already), `Tag` (`Ref` returns the tag key; it fails when the LF-Tag exists already), `TagAssociation` (`Ref` returns `<ResourceIdentifier>|<TagsIdentifier>`; the LF-Tag does not have to exist) |
| Kinesis Data Firehose | `DeliveryStream` (`DeliveryStreamName`, `DeliveryStreamType`, `Tags`, `DeliveryStreamEncryptionConfigurationInput`, `KinesisStreamSourceConfiguration` and one S3, HTTP endpoint or Redshift destination are applied; the destinations and sources Floci does not have are ignored. An update that changes the type or the Kinesis source replaces the stream, and a destination member the template drops keeps its stored value, both as on AWS) |
| IoT Core | `Authorizer`, `Certificate` (`Ref` returns the certificate ID; made from a `CertificateSigningRequest`, or registered with the `CACertificatePem` that signed it or as `SNI_ONLY`; an active one is made inactive before it is deleted), `Command` (`Ref` returns the ID; `Payload` content is base64; an update changes `DisplayName`, `Description`, `Deprecated` and `Tags`, the only ones the API changes; a deleted command keeps its ID for 12 hours, unless it was deprecated that long), `DomainConfiguration` (`ServerCertificates` resolves to a JSON string), `JobTemplate` (`Ref` returns the ID; every change makes another job template), `Logging` (`Ref` returns the account ID; refused while the Region has logging options that are not disabled, as on AWS; a delete disables all logs), `Policy` (deleted after detaching it from its principals; on AWS the delete fails with `DeleteConflictException` while the policy is attached), `PolicyPrincipalAttachment` (`Ref` returns `<policy name>|<principal>`), `SoftwarePackage` (`Ref` returns the name; a package that has versions is not deleted), `SoftwarePackageVersion` (`Ref` returns `<package name>|<version name>`; a new version is a `DRAFT`, and only a draft gets another `Attributes`, `Artifact` or `Recipe`; `Sbom` is ignored), `Thing`, `ThingGroup` (`Ref` returns the name; a dynamic group with a `QueryString`, which needs thing indexing to be on, and AWS turns neither kind into the other; an update of a dynamic group keeps a description that the template drops), `ThingPrincipalAttachment` (`Ref` returns `<thing name>|<principal>`), `ThingType` (`Ref` returns the name; an update changes `DeprecateThingType` and `Tags`, as AWS takes no other description or searchable attributes for a thing type that is there; `Mqtt5Configuration` is ignored), `TopicRule` |
| CloudFront | `CachePolicy`, `CloudFrontOriginAccessIdentity` (`Ref` returns the ID), `ConnectionGroup`, `ContinuousDeploymentPolicy` (`Ref` returns the ID; Floci sends no request to the staging distribution), `Distribution`, `DistributionTenant`, `FieldLevelEncryptionConfig` (`Ref` returns the ARN; Floci encrypts no fields), `FieldLevelEncryptionProfile` (`Ref` returns the ARN), `Function`, `KeyGroup`, `KeyValueStore` (`Ref` returns the name; `ImportSource` is read once, on the create, and needs `s3:GetObject` and `s3:GetBucketLocation`; a change of it fails), `MonitoringSubscription` (`Ref` returns the distribution's ID; it fails when the distribution has one already; Floci publishes no additional metrics), `OriginAccessControl`, `OriginRequestPolicy`, `PublicKey`, `RealtimeLogConfig` (`Ref` returns the ARN; Floci sends no real-time logs), `ResponseHeadersPolicy`, `VpcOrigin` (`Ref` returns the ID; one that a distribution has cannot be updated or deleted) |
| Global Accelerator | `Accelerator` (`Ref` returns the ARN; it is disabled and then deleted; Floci routes no traffic through it and writes no flow logs), `EndpointGroup` (`Ref` returns the ARN; a setting that the template drops takes its documented default; an endpoint's `AttachmentArn` is ignored, as Floci has no cross-account attachments), `Listener` (`Ref` returns the ARN) |
| CloudWatch | `Alarm` (`Tags` are applied on create and updated in place, keeping tags added outside the stack), `AnomalyDetector` (`Ref` returns the id; the metric or the metric math replaces it, the rest changes in place; no model is trained, so it stays `PENDING_TRAINING`), `CompositeAlarm`, `Dashboard`, `InsightRule`, `MetricStream` (named by `Name`, else by a generated name; another `Name` replaces it, everything else updates in place and a dropped property goes back to its default; no metrics are sent), `OTelEnrichment` (one per account and Region; Ref returns the account ID; a create while enrichment runs fails with `AlreadyExists`, and a failed update puts the previous filters and tag setting back), `ResourceMetricsConfiguration` (Ref returns the monitored resource's ARN; a create for an ARN that has a configuration fails with `AlreadyExists`, and a failed update puts the previous metric selections back). Composite alarms have backing definitions with name Ref and Arn GetAtt, rollback, and replacement cleanup. Composite actions are stored only; suppression properties are rejected. |
| CloudWatch RUM | `AppMonitor` (a dropped setting stays, and a dropped `ResourcePolicy` is deleted; the `MetricDestinations` of `AppMonitorConfiguration` are ignored) |
| CloudWatch Logs | `AccountPolicy` (another `PolicyName` or `PolicyType` replaces it, the earlier policy going first, as an account can have a single one of most types; a `RETENTION_POLICY` fails), `Delivery` (another source or destination replaces it; an update that drops a delivery setting leaves it, as `UpdateDeliveryConfiguration` does), `DeliveryDestination` (`Tags` update in place, every other change replaces it; `DeliveryDestinationPolicy` is accepted and ignored), `DeliverySource` (`Name` replaces it, everything else updates in place), `Destination` (a changed `DestinationPolicy` needs `logs:PutDestinationPolicy`; an update that drops it leaves the policy in place, as Logs has no request to remove one: give a policy that lets nobody in to close the destination), `LogAnomalyDetector` (`Ref` returns the ARN; every change is in place, but `KmsKeyId` cannot change; no model is trained, so it stays `TRAINING`), `LogGroup`, `LogStream`, `MetricFilter`, `QueryDefinition`, `ResourcePolicy`, `SubscriptionFilter`, `Transformer` (`Ref` returns the `LogGroupIdentifier`; one `ParseJSON` processor is supported, as by `PutTransformer`, and any other configuration fails) |
| X-Ray | `SamplingRule` (`Ref` returns the ARN; `Version` is 1 when the template leaves it out; another `RuleName` replaces the rule; `SamplingRateBoost` is ignored) |
| CloudWatch Observability Admin | `TelemetryEnrichment` (Ref returns the scope, `ACCOUNT`; starts and stops resource tags for telemetry in the stack's Region) |
| WAFv2 | `IPSet`, `LoggingConfiguration`, `RegexPatternSet`, `RuleGroup`, `WebACL`, `WebACLAssociation` |
| Config | `AggregationAuthorization` (`Ref` returns the ARN; `Tags` update in place), `ConfigRule`, `ConfigurationAggregator` (an update replaces the sources), `ConfigurationRecorder` (named `default` unless it has a `Name`; it fails when the Region has a recorder already, and starts as soon as there is a delivery channel, unless `StartedOnCreate` is `false`; an update leaves a setting that the template drops), `ConformancePack` (kept as the API keeps it, without making its rules; an update replaces the template, the parameters and the delivery bucket), `DeliveryChannel` (made after the template's recorder and deleted after it; it fails when the Region has a channel already; an update leaves a setting that the template drops), `RemediationConfiguration` (kept as the API keeps it, without running the document; `Ref` returns the rule's name, and an update replaces every setting), `StoredQuery` (`Ref` returns the name; a dropped `QueryDescription` stays, as `PutStoredQuery` leaves it) |
| Budgets | `Budget` (`Ref` returns the name; an update replaces the budget's definition, so what the template drops is cleared; other `NotificationsWithSubscribers` replace the budget), `BudgetsAction` (`Ref` returns `ActionId|BudgetName`; without an `ApprovalModel` a new action needs approval (`MANUAL`), and an update leaves the one it has) |
| Resource Explorer | `DefaultViewAssociation` (`Ref` returns the account; takes over the default view the Region has), `Index` (takes the place of the index Floci has in the default Region by itself; any other index there fails the create), `View` (`Ref` returns the ARN; dropped `Filters` or `IncludedProperties` are cleared) |
| Rekognition | `Collection` (only its tags update in place) |
| Cost and Usage Report | `ReportDefinition` (an update sends the whole definition) |
| BCM Data Exports | `Export` (`Ref` returns the ARN; an update sends the whole definition) |
| Cost Explorer | `AnomalyMonitor` (`Ref` returns the ARN; an account has one monitor for its services; no anomalies are found), `AnomalySubscription` (`Ref` returns the ARN; `Threshold` or `ThresholdExpression` is needed; no alerts are sent), `CostCategory` (`Ref` returns the ARN; an update is in effect from the start of the month, and deleting it keeps the months before) |
| Amazon Bedrock | `ApplicationInferenceProfile` (Ref returns the profile id; InferenceProfileArn and InferenceProfileId are available through GetAtt), `Guardrail`, `GuardrailVersion`, `ResourcePolicy` |
| Bedrock AgentCore | `Runtime` (Ref returns the AgentRuntimeId; LifecycleConfiguration, RequestHeaderConfiguration, FilesystemConfigurations, PlatformVersion and CapacityProviderConfiguration are stored and returned by GetAgentRuntime), `RuntimeEndpoint` (Ref returns the endpoint ARN), `Memory` (Ref returns the memory ARN; MemoryStrategies is accepted and not stored; IndexedKeys, NamespaceKeys and StreamDeliveryResources are stored and returned by GetMemory), `BrowserCustom` (`Ref` returns the `BrowserId`; an update changes the tags alone, any other property replaces the browser), `BrowserProfile` (`Ref` returns the `ProfileId`; an update changes the tags alone, any other property replaces the profile), `CodeInterpreterCustom` (`Ref` returns the `CodeInterpreterId`; an update changes the tags alone, any other property replaces the interpreter), `Gateway` (`Ref` returns the `GatewayIdentifier`; an update replaces the whole configuration in place, so a dropped property is reset, and a changed `Name` fails as in the API; no traffic is routed, and no web ACL is associated), `GatewayTarget` (`Ref` returns `<gateway ID>|<target ID>`; an update changes the target in place, a new gateway replaces it, and a dropped property stays; its tools are not fetched), `GatewayRule` (`Ref` returns `<gateway ID>|<rule ID>`, the identifier of the schema; an update changes the rule in place, a new gateway replaces it, and a dropped property stays; no request is ever matched against it), `ApiKeyCredentialProvider` (`Ref` returns the ARN; the key, its source and the tags change in place, a new name replaces it, and a dropped property stays; no secret is made in or read from Secrets Manager), `OAuth2CredentialProvider` (`Ref` returns the ARN; the configuration and the tags change in place, a new name or vendor replaces it, and a dropped configuration stays; no secret is made in or read from Secrets Manager), `Harness` (`Ref` returns the ARN; an update makes a new version, a change of the tags alone makes none, a new name replaces it, and a dropped property stays; no agent runtime is started and no managed memory is made), `ResourcePolicy` |
| CloudFormation | `CustomResource`, `WaitCondition` (waits for its `Handle`'s signals, `Count` and `Timeout`; `Data` is available through GetAtt; without a `Handle` it completes at once, as Floci has no `SignalResource`), `WaitConditionHandle` (Ref returns the URL Floci serves for signals, which a container Floci launches can reach), `Custom::DynamoDBReplica` (applied natively against DynamoDB, not via a provider Lambda), `StackSet`, `Stack` (nested stacks), `Custom::*` (Lambda-backed) |
| Resource Groups | `Group` (`Ref` returns the name; without `ResourceQuery` and `Configuration` the group is the stack's own resources; `Configuration` can be a capacity reservation pool only) |
| Service Catalog | `CloudFormationProduct` (`Ref` returns the product's ID; a version keeps its ID while its template URL and name stay, unless `ReplaceProvisioningArtifacts` is on; the templates are not read), `LaunchNotificationConstraint` (`Ref` returns the ID; its topics get no events), `LaunchRoleConstraint` (`Ref` returns the ID; takes `RoleArn` or `LocalRoleName`, and needs `iam:PassRole` for it), `LaunchTemplateConstraint` (`Ref` returns the ID; the rules are kept, not applied), `Portfolio` (`Ref` returns the ID; everything updates in place, and a dropped `Description` stays), `PortfolioPrincipalAssociation` (`Ref` returns `<PortfolioId>|<PrincipalARN>`), `PortfolioProductAssociation` (`Ref` returns `<PortfolioId>|<ProductId>`), `PortfolioShare` (`Ref` returns `<PortfolioId>|<AccountId>`; the other account does not see the portfolio), `ResourceUpdateConstraint` (`Ref` returns the ID; kept, not applied), `ServiceAction` (`Ref` returns the ID; everything updates in place), `ServiceActionAssociation` (`Ref` returns `<ProductId>|<ProvisioningArtifactId>|<ServiceActionId>`), `StackSetConstraint` (`Ref` returns the ID; kept, not applied; `StackInstanceControl` is ignored), `TagOption` (`Ref` returns the ID; only `Active` updates in place), `TagOptionAssociation` (`Ref` returns `<TagOptionId>|<ResourceId>`) |
| CloudTrail | `Trail` (`Ref` returns the name; another `TrailName` replaces it, every other property updates in place) |
| CDK | `CDK::Metadata` (accepted; no-op) |
<!-- floci:cfn-types:end -->

All other resource types are accepted without error and assigned a synthetic physical ID (with an
`arn:<partition>:stub:::<logicalId>` ARN attribute), so templates with unsupported types still reach
`CREATE_COMPLETE` rather than failing. Nothing is created for such a resource, so each one is
logged at `WARN` and carries a resource status reason saying so, which `DescribeStackEvents`
returns:

```
Resource type AWS::Fake::Thing is not supported by Floci. It was stubbed and nothing was created for it.
```

Set `floci.services.cloudformation.allow-stub-unsupported-resource-types` to `false`
(`FLOCI_SERVICES_CLOUDFORMATION_ALLOW_STUB_UNSUPPORTED_RESOURCE_TYPES=false`) to fail such a
resource instead: it reaches `CREATE_FAILED` and the stack rolls back by default. Use it in a pipeline that
must not pass over a resource it never got. Types it knows it can do without are named in
`floci.services.cloudformation.stubbed-resource-types`
(`FLOCI_SERVICES_CLOUDFORMATION_STUBBED_RESOURCE_TYPES=AWS::Fake::Thing,AWS::Fake::Other`) and stay
stubbed, each with the status reason above.

## Properties Floci does not apply

A supported resource type can accept a property and not apply it, where AWS would: an
`AWS::EKS::Cluster`'s `OutpostConfig`, an `AWS::Lambda::Function`'s `FunctionScalingConfig`. The stack
still reaches `CREATE_COMPLETE`, so each resource that sets one is logged at `WARN` and carries a
resource status reason naming them, which `DescribeStackEvents` returns on its `CREATE_COMPLETE` or
`UPDATE_COMPLETE` event:

```
Floci does not apply these properties of AWS::S3::Bucket: InventoryConfigurations. They were accepted and have no effect.
```

The properties are the ones listed in `src/main/resources/cloudformation/writable-property-gaps.tsv`
(see [Properties and `AWS::NoValue`](#properties-and-awsnovalue)), except those it records as rejected
with a ValidationError, which already fail the resource with an error of their own. A property given
as `AWS::NoValue` is not set, so it is not named. Neither is one whose value asks for what Floci does
anyway:

| Property | Value | AWS documentation |
|---|---|---|
| `Domain` of `AWS::EC2::EIP` | `vpc` | [AWS::EC2::EIP](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-ec2-eip.html) |
| `EndpointAccessMode` of `AWS::ApiGateway::DomainName` | `BASIC`, without the checks of `STRICT` | [Endpoint access mode](https://docs.aws.amazon.com/apigateway/latest/developerguide/apigateway-security-policies.html) |
| `StageKeys` of `AWS::ApiGateway::ApiKey` | stages that usage plans of the same template give the key, through `AWS::ApiGateway::UsagePlanKey` | [AWS::ApiGateway::ApiKey](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-apigateway-apikey.html), which calls `StageKeys` deprecated for usage plans |

Set `floci.services.cloudformation.allow-ignored-properties` to `false`
(`FLOCI_SERVICES_CLOUDFORMATION_ALLOW_IGNORED_PROPERTIES=false`) to fail such a resource instead,
before anything is created for it: it reaches `CREATE_FAILED` with the first sentence above as its
reason, and the stack rolls back. Use it in a pipeline that must not pass over a setting that had no
effect. Both apply to stacks; Cloud Control's `CreateResource` provisions the resource without naming
or refusing them.

## Physical ids for literal references

A template can name another stack's VPC, subnet, security group, prefix list or KMS key by its id instead of an export or
a parameter, for example a state machine that starts an ECS task in fixed subnets, or a role that may decrypt with one
key. So can an application's configuration.
Those ids exist only in the account they were written for. To deploy it unchanged, give the resources of the other stack
these ids:

```bash
FLOCI_SERVICES_CLOUDFORMATION_PHYSICAL_IDS=111111111111/eu-west-1/network/Vpc=vpc-0a1b2c3d4e5f60718,111111111111/eu-west-1/network/SubnetA=subnet-0a1b2c3d4e5f60718
```

Each entry names the account, the Region, the stack and the logical id of the resource. The types are
`AWS::EC2::VPC`, `AWS::EC2::Subnet`, `AWS::EC2::SecurityGroup`, `AWS::EC2::PrefixList`, `AWS::EC2::EIP` and
`AWS::KMS::Key`. The resource gets its id each time the stack is created. A resource that already exists keeps its id, and
one that replaces another in an update gets a generated id. A resource fails when its id is in use, does not fit its type,
or is given to another type.

The id of an Elastic IP is its address. Name the addresses of your NAT gateways when another application's rules admit them
one by one: a caller that these rules leave out is then refused in Floci, too. The address holds between VPCs in Floci only.
A client outside them that connects to it reaches whoever has that address on the internet.

A key of a deleted stack waits for its deletion, and its id is free for the stack that is made anew. The new key then takes
the place of the old one: `CancelKeyDeletion` no longer brings the old one back, what it encrypted cannot be decrypted any
more, and its grants and aliases are gone.

A stream of a DynamoDB table has a setting of its own, see [Stream labels](dynamodb.md#stream-labels).

## DynamoDB table class, on-demand maximums and Contributor Insights

`TableClass`, `OnDemandThroughput` and `ContributorInsightsSpecification` of an `AWS::DynamoDB::Table` are applied on
create and update, the last two also on an entry of `GlobalSecondaryIndexes`. When an update drops one, the table goes
back to the [Standard class](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/HowItWorks.TableClasses.html),
the maximum is
[removed with the value -1](https://docs.aws.amazon.com/amazondynamodb/latest/APIReference/API_OnDemandThroughput.html),
so that `DescribeTable` shows none, and Contributor Insights is disabled. A setting no template declared stays as it is,
and a failed update puts the earlier settings back. An update that drops only `Mode` keeps the mode. With the DynamoDB
Local backend none of them is applied. A `GlobalTable` has them too, see
[Settings of a DynamoDB global table](#settings-of-a-dynamodb-global-table).

An update changes only the properties of the table that the template changed. A tag, a capacity, an index, the stream, the
time to live or another setting that was changed outside the stack stays as it is until the template changes that
property. A vector index that the table lacks is made again.

An update that turns point-in-time recovery off or shortens its `RecoveryPeriodInDays` does so after everything else it
changes in the table, so one that is refused there has dropped no history. When another resource fails later, the
rollback puts the setting back, but the table cannot be restored to a time that the update has given up.

## A DynamoDB table imported from S3

An `AWS::DynamoDB::Table` with an
[`ImportSourceSpecification`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-properties-dynamodb-table-importsourcespecification.html)
is created by `ImportTable`, and the stack waits until the import ends. An import that fails fails the resource with
the import's `FailureCode`, and the table is deleted again. With IAM enforcement on, the stack's role, or the caller
without one, needs `dynamodb:ImportTable` and the permissions on the bucket that a direct call needs. The limits are
those of
[Import from S3](dynamodb.md#import-from-s3): `DYNAMODB_JSON`, uncompressed or `GZIP`. The table cannot have local
secondary indexes, which `ImportTable` does not take. An update with the same source imports nothing, and a changed source
replaces the table. The DynamoDB Local backend has no import, so there the property is ignored and the table is empty.

## Vector indexes of a DynamoDB table

The `VectorIndexes` of an `AWS::DynamoDB::Table` and an `AWS::DynamoDB::GlobalTable` are made with the table, which must be
on-demand, and an update creates or deletes them, as described in [Vector indexes](dynamodb.md#vector-indexes). As
[on AWS](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-dynamodb-table.html), one
update creates or deletes one index, global secondary or vector, and fails for more. An update that changes a vector index
under its name fails too. An update waits until a new index is `ACTIVE`, and one that fails puts the earlier indexes back.
The DynamoDB Local backend ignores the property.

## Settings of a DynamoDB global table

An `AWS::DynamoDB::GlobalTable` gives most settings
[per replica](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-properties-dynamodb-globaltable-replicaspecification.html).
Floci's table is the replica in the stack's Region, so the entry of `Replicas` for that Region is the one that is
applied, on create and update: `ContributorInsightsSpecification`, `DeletionProtectionEnabled`,
`DisassociationProtectionEnabled`, `KinesisStreamSpecification`, `PointInTimeRecoverySpecification`, `TableClass`,
`Tags`, the read throughput settings and the same settings of its `GlobalSecondaryIndexes`. Those of a replica in another
Region are not applied. When an update
drops a setting, or fails, it is handled as for a `Table`, and a failed update puts the replica Regions back too. A
replica with `DeletionProtectionEnabled` makes the delete of the stack fail until an update turns it off. A
`KinesisStreamSpecification` has DynamoDB create its service-linked role where the account has none yet, as for a
`Table`.

`ReadOnDemandThroughputSettings` and `WriteOnDemandThroughputSettings` become the table's on-demand maximums. A replica's
read setting comes before the one of the whole table. `ReadProvisionedThroughputSettings` and
`WriteProvisionedThroughputSettings` become its provisioned capacity. For a capacity
[that scales](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-properties-dynamodb-globaltable-capacityautoscalingsettings.html),
the table starts with `SeedCapacity`, or with `MinCapacity` when there is none, and an update keeps the capacity it has
within `MinCapacity` and `MaxCapacity`. The capacity then has a scalable target and a target tracking policy in
[Application Auto Scaling](applicationautoscaling.md), in the stack's Region alone, which follow the template and go when
it gives the capacity a fixed value, when the table turns to on-demand and when the stack is deleted. A failed update puts
them back.

`MultiRegionConsistency: STRONG` and `GlobalTableWitnesses` make a global table with
[multi-Region strong consistency](dynamodb.md#multi-region-strong-consistency): three replicas, or two and a witness. An
update turns a single-Region table into one, or back into a single-Region table when the template keeps no other replica,
no witness and not the mode. Any other change to the replicas, the witness or the mode of such a table fails, as DynamoDB
refuses it. A dropped `MultiRegionConsistency` changes nothing while the other replicas stay.

`TableType: Regional`, with no replica in another Region, takes the table out of its global table and keeps its items.
The table's `DisassociationProtectionEnabled`, which is on for every replica, has to be turned off in an earlier update.
The table cannot become a replica again, so when a later resource of the same update fails, the stack ends in
`UPDATE_ROLLBACK_FAILED`. `DisassociationProtectionEnabled` fails for a table that is no replica when its value differs
from the default.

## SES Email Identities

`AWS::SES::EmailIdentity` provisions an SES identity and supports in-place option updates and
replacement when `EmailIdentity` changes. Change-set previews also mark the replacement and its
`Ref` dependents.

If an update rollback cannot restore the identity snapshot, the stack remains in
`UPDATE_ROLLBACK_FAILED`. `ContinueUpdateRollback` retries the restoration; `UpdateStack` is
rejected until rollback completes. A successful retry permits later updates. `DeleteStack` can
delete the current managed identity without first restoring its snapshot.

Cleanup keeps displaced-identity records while deletion attempts remain. After three cleanup
attempts, an exhausted entry is removed from stack management and a later `DeleteStack` does not
retry it. Committed update cleanup uses the same three-attempt limit.

## EventBridge Scheduler Schedules

`AWS::Scheduler::Schedule` creates a real schedule. `Ref` returns its name and `Fn::GetAtt Arn`
returns its ARN. A group move preserves the name, removes the old group address, and restores the
original configuration if the stack update rolls back.

`Fn::If` values that select `AWS::NoValue` omit optional schedule properties and nested target
or time-window fields. `ScheduleExpression`, `Target`, `FlexibleTimeWindow`, and their required
fields still must be present and valid.

Floci uses its main engine's bounded replacement-cleanup policy for committed updates and
`DeleteStack`: each displaced address has up to three cleanup attempts, and exhausted entries are
dropped. A failed cleanup leaves the first stack deletion in `DELETE_FAILED`, even if the current
schedule was deleted; a later retry does not retry the dropped addresses. Schedules left after
exhausted cleanup require manual deletion through the Scheduler API. A failed current-schedule
delete preserves pending recovery state for a later deletion retry. This is Floci's shared cleanup
policy, not a claim that AWS guarantees three attempts for `DeleteStack`.
`UpdateReplacePolicy: Retain` keeps a name replacement's old schedule, but does not keep a group
move's old address or an orphan created by a failed update.

Schedules are addressed by group and name, as in the Scheduler API. If another client removes a
managed schedule and recreates the same address, an in-place stack update applies the template to
the current schedule there. Stack deletion and replacement cleanup delete the current schedule
at a tracked address, and rollback restores its saved configuration at that address.
A historical cleanup entry with attempts remaining can still affect a new occupant of its
address. Dropping exhausted debt prevents later retries, but does not establish resource ownership.

## EventBridge Event Buses

`AWS::Events::EventBus` creates a real custom EventBridge bus. `Name` is required, `Ref` returns
the bus name, and `Fn::GetAtt` supports `Arn` and `Name`. Rules that reference the bus are removed
before stack deletion.

The current implementation supports the `Name`, `EventSourceName`, `Description`, `Tags`, `Policy`,
`KmsKeyIdentifier`, `DeadLetterConfig`, and `LogConfig` properties. With `EventSourceName` the resource creates a
[partner event bus](eventbridge.md#partner-event-buses), whose `Name` must equal it, as AWS
requires; a template with a different `Name` fails with `ValidationError`. A partner bus takes no
`Policy` and fails with `ValidationError` when one is given; an `AWS::Events::EventBusPolicy`
on a partner bus fails its stack, as one does whose `Condition` lacks its `Type`, `Key` or `Value`.
AWS treats `Name` and `EventSourceName` as replacement-only, so
dropping `EventSourceName` makes AWS attempt to replace the bus; on `UpdateStack` with the same
`Name`, Floci keeps the bus as it is instead. An `EventSourceName` the template gives is checked as
on creation, so a malformed source, one that differs from `Name`, or one added to a custom bus fails
the update.
`KmsKeyIdentifier`, `DeadLetterConfig` (its `Arn`), and `LogConfig` (its `IncludeDetail` and `Level`)
are stored on the bus as `CreateEventBus` and `UpdateEventBus` store them, a key once it is
[checked](eventbridge.md#kms-keys) as they check it, and `DescribeEventBus` returns them. A
`DeadLetterConfig` or `LogConfig` that is not an object, names a member the registry
schema does not declare, or gives an `IncludeDetail` or `Level` outside its values fails with
`ValidationError`. As in Floci's `CreateEventBus`, the queue is stored as given and not looked up, so
the bus takes one that does not exist. Another `Name` replaces the bus: the new one is made first, and the old one is deleted once
the update is done, unless `UpdateReplacePolicy` keeps it. A failed update deletes the new one
instead. The `Name` of an `AWS::Events::ApiDestination` or `AWS::Events::Connection` works the same
way. On `UpdateStack` the template's `Tags`, `Description`, `Policy`, `KmsKeyIdentifier`,
`DeadLetterConfig`, and `LogConfig` are applied to the same bus in place. A template that drops
`Policy` takes the policy it gave off the bus and leaves the statement of an
`AWS::Events::EventBusPolicy` there. AWS's documentation does not say what dropping it does. For the
tags, a key the stack recorded setting and the new template drops is removed, and a tag added
outside the stack is kept, as on AWS. A bus created before Floci recorded its tag keys keeps a key
an older template dropped. A template that drops `Description`, `KmsKeyIdentifier`,
`DeadLetterConfig`, or `LogConfig` leaves the bus's setting as it is.
When a later resource fails the
update, the tags, policy and settings the bus had before it are put back, including removing one the
update added.

## EventBridge rules

`AWS::Events::Rule` reports a rule on the default event bus by its name, and a rule on a custom event
bus as `<event bus name>|<rule name>`, in `Ref` and in `DescribeStackResources`, as AWS's resource
provider for the type does. A bus given by ARN counts by its name when it is in the stack's account,
and keeps its ARN, `<event bus ARN>|<rule name>`, when it is in another account. EventBridge's own
operations take the rule name and the bus separately, so split the value at the `|` before calling
`DescribeRule` or `DeleteRule`. `Fn::GetAtt` still gives `RuleName` and `Arn`. A rule saved by an
earlier Floci keeps its bare name as its id until an update changes the rule. An update that moves a
rule to another bus, or renames it, creates the rule on that bus or under that name and leaves the
old rule where it was.

## EventBridge archives

`AWS::Events::Archive` creates a real archive of the events sent to `SourceArn`, which must be an
existing event bus in the stack's account and region, as `CreateArchive` requires. `ArchiveName` is
optional; when omitted, CloudFormation generates a name and keeps it across updates. `Ref` returns
the archive name and `Fn::GetAtt Arn` the archive ARN. A missing `RetentionDays` stores 0, and an
`EventPattern` object reads back from `DescribeArchive` as a compact JSON string.
`KmsKeyIdentifier` is stored and returned by `DescribeArchive` as written, as `CreateArchive` and
`UpdateArchive` take it, once it is [checked](eventbridge.md#kms-keys) as they check it; the archived
events are not encrypted with it. A `Description` over 512 characters, an
`EventPattern` over 4096, a `KmsKeyIdentifier` over 2048 characters or outside
`^[a-zA-Z0-9_\-/:]*$`, or a negative `RetentionDays` fails the resource with the `CreateArchive` or
`UpdateArchive` validation message, as on AWS.

Changing `Description`, `EventPattern`, `KmsKeyIdentifier`, or `RetentionDays` updates the archive
in place, and a failed stack update puts the previous values back. A property removed from the
template is not sent, so the archive keeps its previous value, as on AWS. Changing
`SourceArn` or `ArchiveName`, or dropping an explicit `ArchiveName`, replaces the archive: the new
archive is created during the update and the previous one is deleted once the update commits. A
replacement that keeps the same explicit `ArchiveName`, or declares the generated name explicitly,
fails with CloudFormation's custom-named resource error and leaves the archive unchanged. Stack
deletion removes the archive and tolerates one that was already deleted.

## Secrets Manager Target Attachments

`AWS::SecretsManager::SecretTargetAttachment` adds the target's database connection fields to the
referenced secret while preserving credentials and custom fields. `Ref` and `Fn::GetAtt Id` return
the complete secret ARN, only one attachment can own a secret, and deleting the attachment removes
only its managed connection fields. A secret to attach needs the keys `username` and `password`, as on AWS.

Supported target types are:

- `AWS::RDS::DBInstance`
- `AWS::RDS::DBCluster`
- `AWS::DocDB::DBInstance`
- `AWS::DocDB::DBCluster`

Redshift clusters, Redshift Serverless namespaces, and DocumentDB Elastic clusters are not supported
as targets. A `SecretId` change is applied in place rather
than reproducing CloudFormation's replacement event sequence, so it needs the right to write both
secrets. A change that fails, or that is rolled back because a later resource failed, restores the
connection data of both secrets and attachment ownership.

## Organizations

`AWS::Organizations::Organization` uses the stack's calling account as the management account, so
the rest of the stack's Organizations resources are provisioned into that account's organization.
`Fn::GetAtt Org.RootId` is the usual way to root the OU tree in the same template. `Organization` is
the one type in this section where bare `Ref` does not return the resource's own id: per AWS, `Ref`
returns the management account id, while `Fn::GetAtt Org.Id` returns the organization id.

- `Organization` — as on AWS, an update that changes `FeatureSet` fails, either way; a template that
  leaves it out asks for `ALL`. `EnableAllFeatures` upgrades a consolidated-billing organization.
- `OrganizationalUnit` — an update renames the OU in place and keeps its id. Organizations cannot
  move an OU, so another `ParentId` replaces it: the update makes a new OU, with a new id, and moves
  to it the accounts, OUs and policies of the template that name the OU with `Ref`. The old OU is
  deleted once the stack update is through, unless `UpdateReplacePolicy` is `Retain`. As on AWS that
  delete fails while an account or an OU is still in it, so an account put there outside the
  template, or named there by its id, keeps the old OU. Policies attached to the old OU outside the
  template do not go to the new one. A stack update that fails keeps the old OU and deletes the new
  one, and puts the name and the tags of an OU it changed back.
- `Account` — `ParentIds` accepts a single entry and the account is moved there after creation
  (accounts are always created under the root). Because Floci resolves a 12-digit access key id
  straight to an account, `Ref`/`Fn::GetAtt AccountId` yields an id you can immediately use as a
  caller identity against other services. `State` mirrors `Status`, the parameter AWS is retiring it
  in favour of; Floci does not model the `PENDING_ACTIVATION` or `CLOSED` phases that only `State`
  can express. `RoleName` names the role the new account gets for the management account,
  `OrganizationAccountAccessRole` when it is left out. As on AWS, an update that changes `RoleName`,
  `AccountName` or `Email` fails. An update moves the account from the parent it is in to the one
  `ParentIds` names, or to the organization root when the property is dropped, as AWS does. The move
  changes which service control policies apply to the account. A stack update that fails puts the
  parent and the tags of an account it changed back.
- `Policy` — as on AWS, an update attaches the policy to the `TargetIds` the template adds and
  detaches it from the ones it drops. It leaves the other targets as they are, so a policy that was
  attached or detached outside the template stays so. A stack update that fails puts the settings,
  the targets and the tags of a policy it changed back. Deleting the resource takes the policy off
  the targets the template gave it first, since `DeletePolicy` refuses while a policy is still
  attached. As on AWS the delete fails when the policy is attached to another target, and it stays
  there. Organizations cannot change the type of a policy, so another `Type` replaces it: the update
  makes a new policy, with a new id, and attaches it to the `TargetIds`. The old policy is taken off
  the targets the template gave it and deleted once the stack update is through, unless
  `UpdateReplacePolicy` is `Retain`. That delete fails in the same way, so an old policy attached
  elsewhere outside the template stays there, and the new policy is not attached there. A stack
  update that fails keeps the old policy with its targets and deletes the new one.
- `ResourcePolicy` — backed by `PutResourcePolicy`, which is create-or-update but applies `Tags`
  only when it creates the policy, so an update changes them through `TagResource` and
  `UntagResource` on the policy's `rp-` id. A stack update that fails puts the content and the tags
  of a policy it changed back.

An update of an OU, an account, a policy or a resource policy writes the `Tags` of the template and
removes the ones the template dropped, all of them when it no longer has `Tags`. As on AWS, a tag put
on the resource outside the template stays. A stack update that fails puts back the tags it changed.

`Fn::GetAtt OrganizationalUnit.Path` and `Fn::GetAtt Account.Paths` return the organization path —
`o-<org>/r-<root>/[ou-<ou>/…]<id>/`. An account has one parent and therefore one path, so the
list-typed `Paths` holds a single entry; read it with `Fn::Select` as you would on AWS.

Deleting the stack removes the resources in dependency order and finally the organization itself.
Deleting a resource that is already gone is tolerated.

## EC2 instance block devices

When CloudFormation launches an `AWS::EC2::Instance`, it passes `BlockDeviceMappings`
to EC2. You can inspect the attached EBS volumes with `DescribeInstances` and
`DescribeVolumes`.

An update that changes only `DeleteOnTermination` gives it to the volumes of the running instance. A device
that no longer names it keeps the one its volume has. Any other change, also of a device that is added or
taken out, replaces the instance: the new one gets the volumes of the new template, and those of the old one
go with it unless their `DeleteOnTermination` is false. The order of the list is no change. The devices are
compared with the previous template, so a volume attached or changed outside the stack replaces nothing.

## Auto Scaling Launch Configurations

CloudFormation preserves an unchanged launch configuration and replaces it when its resolved
properties change. An unnamed replacement receives a new name; replacing a custom-named
configuration requires a new `LaunchConfigurationName`. The old configuration remains available
until dependent groups switch and the stack update commits. A failed update restores the prior
configuration. `BlockDeviceMappings` and `MetadataOptions` are passed to Auto Scaling.

The shared CloudFormation change detector compares create-only properties using each stack
version's parameters and resource references. This also covers configurations created before
replacement support: unchanged references retain their identity, while added or changed values
or a removed `InstanceId` require replacement. No separate launch-configuration input snapshot
is needed.

Group creation and updates coordinate with launch-configuration deletion, so a concurrent
attachment cannot bypass the in-use check. A configuration already deleted cannot be attached.
Out-of-band deletion remains stack drift; this replacement behavior does not promise automatic
recreation under a missing configuration's former custom name.

## Stack tags on Auto Scaling groups

As CloudFormation does, Floci gives an `AWS::AutoScaling::AutoScalingGroup` the tags
`aws:cloudformation:stack-name`, `aws:cloudformation:stack-id` and `aws:cloudformation:logical-id`.
The instances the group launches get them too, whatever `PropagateAtLaunch` the template's own tags
have, so `DescribeAutoScalingGroups` reports them with `PropagateAtLaunch` `true`. A command, an SSM
association or a filter can therefore select a stack's instances by
`tag:aws:cloudformation:stack-name`. An update of the group writes the three again, so one that was
removed comes back. Resources of most other types [get the three as well](#tags-of-the-stack), an
`AWS::SSM::Parameter` [among them](#ssm-parameters).

## Notification configurations of Auto Scaling groups

An `AWS::AutoScaling::AutoScalingGroup` puts each of its `NotificationConfigurations` with
[`PutNotificationConfiguration`](autoscaling.md#notifications), so
`DescribeNotificationConfigurations` returns them. An entry names a `TopicARN` and at least one of
`NotificationTypes`; one without either is refused with `ValidationError` before anything changes. A
topic named twice keeps its last entry. An update acts only when the property changed: it deletes the
topics the previous template declared and this one does not, and puts the ones whose event types
differ, so a topic set up outside the stack stays. A failed update puts the topics it touched back.
Each put sends the topic the `autoscaling:TEST_NOTIFICATION` message, and the group then sends its
scaling events there, as [`autoscaling.md`](autoscaling.md#notifications) describes.

## Auto Scaling Launch Template Resolution

`AWS::AutoScaling::AutoScalingGroup` resolves its launch template through any of the shapes AWS
accepts, not only by name:

- `LaunchTemplate` with `LaunchTemplateId` **or** `LaunchTemplateName` (plus an optional `Version`).
  The id and name are distinct lookup keys, so an `lt-` id is matched as an id rather than being
  treated as a name.
- A `Ref` to an in-stack `AWS::EC2::LaunchTemplate`, whose `Ref` returns the `lt-` id and whose
  `Fn::GetAtt LatestVersionNumber` supplies the version.
- `MixedInstancesPolicy` → `LaunchTemplate` → `LaunchTemplateSpecification`, including
  `Overrides[].InstanceType` and `InstancesDistribution` (`OnDemandBaseCapacity`,
  `OnDemandPercentageAboveBaseCapacity`, `SpotAllocationStrategy`). A non-integer where AWS expects
  a number fails the stack rather than being dropped. `Overrides[].WeightedCapacity` is carried
  through as well.

The group also passes `ServiceLinkedRoleARN`, `InstanceMaintenancePolicy`,
`AvailabilityZoneDistribution` and `CapacityReservationSpecification` through to the group, with
the same validation the Auto Scaling API applies. The resource schema requires
`CapacityReservationPreference` on `CapacityReservationSpecification` and `Granularity` on each
`MetricsCollection` entry. `MetricsCollection` enables the listed metrics (an entry naming none
enables all of them), and on `UpdateStack` the group's enabled metrics are
set to exactly what the template lists. Removing the property disables them all.

Other settings that an update drops go back to the default in the
[group](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-autoscaling-autoscalinggroup.html),
[lifecycle hook](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-autoscaling-lifecyclehook.html),
[scheduled action](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-autoscaling-scheduledaction.html) and
[scalable target](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-properties-applicationautoscaling-scalabletarget-suspendedstate.html)
references. One that the stack never declared keeps the value set outside it.

| Type | Dropped property | Value after the update |
|---|---|---|
| `AWS::AutoScaling::AutoScalingGroup` | `Cooldown` | 300 seconds |
| | `HealthCheckGracePeriod` | 0 seconds |
| | `CapacityRebalance`, `MaxInstanceLifetime` | unset |
| | `DefaultInstanceWarmup`, `HealthCheckType`, `InstanceMaintenancePolicy` | kept |
| `AWS::AutoScaling::LifecycleHook` | `HeartbeatTimeout` | 3600 seconds |
| | `DefaultResult` | `ABANDON` |
| | `NotificationMetadata`, `NotificationTargetARN`, `RoleARN` | kept |
| `AWS::AutoScaling::ScheduledAction` | `TimeZone` | UTC |
| | `StartTime`, `EndTime`, `Recurrence`, `MinSize`, `MaxSize`, `DesiredCapacity` | kept |
| `AWS::ApplicationAutoScaling::ScalableTarget` | `SuspendedState` | nothing suspended |

To clear a kept group setting, declare the value its reference names: `-1` for the warmup and for both
percentages of the policy, and `EC2` for the health check type.

An [`AWS::AutoScaling::ScheduledAction`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-autoscaling-scheduledaction.html)
gets a generated name, which `Ref` and `Fn::GetAtt` `ScheduledActionName` give, and needs at least one of `MinSize`,
`MaxSize` and `DesiredCapacity`. A new `AutoScalingGroupName` replaces it; the other properties update in place, and a
failed update puts them back. As for `PutScheduledUpdateGroupAction`, the action is kept and returned but
[never runs](autoscaling.md#scheduled-actions).

## Import Existing Security-Group Rules

`CreateChangeSet` with `ChangeSetType=IMPORT` and `ResourcesToImport` adopts existing
`AWS::EC2::SecurityGroupIngress` and `AWS::EC2::SecurityGroupEgress` resources into a new
or existing stack. `GetTemplateSummary` advertises the identifier `Id`, the EC2 `sgr-...`
rule ID. Both `Ref` and `Fn::GetAtt Id` keep that identity. Other resource types do not
yet support import.

Each imported resource requires a valid `DeletionPolicy`. The template must include
the existing stack resources and cannot create, delete or change other resources during
import. Floci validates the import's identifiers, property shapes, resource existence,
account, Region and exclusive stack ownership. Execution repeats those checks, so a rule
removed or claimed after change-set creation cannot be silently adopted.

Import reads the existing permissions without authorizing or revoking them. A failure
rolls back ownership and template metadata; it never deletes the preexisting rules.
Success reports `IMPORT_COMPLETE`, and subsequent stack deletion follows each rule's
`DeletionPolicy`. Concurrent imports cannot claim the same rule.

As with AWS resource import, adoption does not establish that every template property
matches the live permission. Verify the intended group, direction, protocol, ports and
source before adopting a rule, and compare the live permission with the template before
later updates. AWS does not support automatic drift detection for these two rule types.

## Tags of the stack

The tags of `CreateStack`, `UpdateStack` or a change set are on every resource of the stack whose type can have tags, as
its [resource schema](https://docs.aws.amazon.com/cloudformation-cli/latest/userguide/resource-type-schema.html) says:
"adding, updating, or removing stack-level tags will initiate a stack update. All resources that support stack-level
tag propagation [will be updated accordingly](https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/cfn-console-create-stack.html)".

- Where the template gives a resource a tag with the same key, that one is on the resource. AWS documents no order of
  the two. Floci follows AWS's [handlers of the RDS types](https://github.com/aws-cloudformation/aws-cloudformation-resource-providers-rds).
- An update that only changes the tags of the stack changes them in place. It takes a tag away that the stack no longer
  has, and its rollback puts back what was there. It never replaces a resource: one that can only be given tags when it
  is made, such as `AWS::EC2::KeyPair`, keeps those it has until it is replaced for another reason. AWS documents nothing
  of that case. Nor does it touch a resource that has tags of its own for all the keys that change.
- A [change set](https://docs.aws.amazon.com/AWSCloudFormation/latest/APIReference/API_ResourceChange.html) lists each
  resource that other tags of the stack change as a `Modify` without replacement, with `Tags` in its `Scope` and as the
  `Attribute` of a detail.
- An Auto Scaling group gives them to its instances too, "regardless of the
  [`PropagateAtLaunch`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-properties-resource-tags.html)
  setting".
- A nested stack has the tags of its parent and gives them to its own resources. The `Tags` its resource has in the
  template are held to what the tags of a stack are.
- A key that begins with `aws:`, in any letter case, and more than
  [50 tags](https://docs.aws.amazon.com/AWSCloudFormation/latest/APIReference/API_CreateStack.html) are refused with
  `ValidationError`. A resource to which the template gives a tag with such a key fails with the same text, whatever its
  service says to one.
- A resource of a stack that was made before Floci did this gets the tags with the next update that changes the resource
  or the tags of the stack.
- With IAM enforcement on they need the [right to tag](#permissions-for-a-stacks-resources), as the template's do.
- A resource also has the three tags AWS gives it, `aws:cloudformation:stack-name`, `aws:cloudformation:stack-id` and
  `aws:cloudformation:logical-id`, unless the schema of its type says that it gets none (`cloudFormationSystemTags`), as
  those of `AWS::SQS::Queue` and `AWS::DynamoDB::Table` do. Nobody needs a right for them, and they
  [don't count](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-properties-resource-tags.html)
  towards the 50 tags of a resource, except on a Kinesis stream and in CloudWatch, where AWS was seen to count them. A
  resource made before Floci did this gets them when its tags are next written.
- Tasks of Amazon ECS that take the tags of their task definition or service get those
  [users added](https://docs.aws.amazon.com/AmazonECS/latest/developerguide/ecs-using-tags.html), without these three.
- `AWS::AppConfig::Deployment`, `AWS::SSM::Association` and `AWS::SSM::Document` do not get them, and a tag whose key or
  value holds a [dynamic reference](https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/dynamic-references.html),
  or whose key is the name of an intrinsic function or asks for a [fixed ID](api-gateway.md#custom-api-ids), stays on the stack alone.

## Tags changed by an update

An update gives a resource the tags the template adds or changes, and takes away those the template no longer has, all
of them where it drops `Tags`. The tags of the stack stay. An update that changes only other properties leaves the tags
as they are, also those given outside the stack. Where the rollback puts the resource back, it puts back its tags too.
An update that changed nothing but the tags is rolled back with the service's tag actions alone, but for a type whose
update always writes every setting, as that of an `AWS::Amplify::App` does.
With IAM enforcement on, [giving a tag and taking one away](#permissions-for-a-stacks-resources) need their actions.

- A type whose tags only a new resource can have, such as `AWS::EC2::KeyPair` or `AWS::Batch::ComputeEnvironment`, is
  replaced. With a name of its own in the template it needs a new one, as for every replacement.
- `AWS::Batch::JobDefinition` registers a new revision with the tags of the template and leaves those of the one before.
- `AWS::AppConfig::Deployment`, `AWS::SSM::Association` and `AWS::SSM::Document` do not take `Tags`: a resource with them
  fails.
- Floci cannot roll back an update in place of an `AWS::Redshift::Cluster` or an `AWS::RedshiftServerless::Workgroup`,
  except one that changed nothing but the tags.
  An update that shortens the `AutomatedSnapshotRetentionPeriod` or the `SnapshotCopyRetentionPeriod` of a cluster does
  so after everything else it changes in the cluster but a pause, so one that is refused there has removed no snapshot.
  A shorter period the cluster cannot have, and a pause it cannot take, are refused before the first change.
  A new `DestinationRegion` or `SnapshotCopyGrantName` that is refused leaves the cluster copying to the one it had.

## Updates With Nothing to Change

An `UpdateStack` that changes none of the stack's resources and outputs is refused with
`ValidationError` `No updates are to be performed.` and changes nothing, as on AWS. What is compared
is what CloudFormation compares (measured on AWS): of each active resource its `Type`, `Properties`,
`Metadata`, `DeletionPolicy`, `UpdateReplacePolicy` and `UpdatePolicy`, and of each active output its
`Value`, `Description` and `Export`, with whatever does not depend on a resource resolved first:
parameters, mappings, conditions, pseudo parameters, and dynamic references, whose stored value is
compared with the one the stack was deployed with. A literal written as `Fn::Join`, a parameter
written as `Fn::Sub`, or an `Fn::If` whose other branch changed is therefore no change, while a used
mapping value, a used `AWS::SSM::Parameter::Value` parameter whose stored value moved, or a dynamic
reference whose value moved is. A `Ref` or `Fn::GetAtt` of a resource, `Fn::ImportValue` and
`Fn::GetStackOutput` are compared as written, and so is a dynamic reference in an `Fn::Base64` that
has none of these. A new `Description`, template `Metadata` or `Rules`,
an unused parameter, mapping or condition, a valid `DependsOn`, a `CreationPolicy`, or an output whose
condition is false is not an update; tags that differ from the stack's are, and a template with a
nested stack is always updated, since its child template is read again. Each new stack update or
change set reads its `AWS::Include` fragments from S3 and applies the SAM transform with the
stack's parameter values. The same comparison decides which resources a change set modifies.

What each dynamic reference resolved to is kept on the stack when an operation completes, as an
HMAC-SHA256 under a random key of the stack's own. An update that fails and rolls back keeps the
values of the last deployment. A stack set instance whose stack has nothing to change is left as it
is and succeeds, and the change set that found it so is not kept.

### Kept parameter values

The value of a `{{resolve:ssm:...}}` reference is kept as it is too, also of one inside `Fn::Base64`, so that an
update still knows what the previous template resolved to once the parameter has another value, or once it or its
version is deleted.
CloudFormation [uses the latest version](https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/dynamic-references-ssm.html)
of a parameter whenever you update the stack. So an update sends a property whose parameter moved, though the
template is as it was, and takes away what only the kept value named, such as a rule or a tag. With IAM
enforcement on it needs the actions for that. A create-only property whose parameter moved, such as the `TableName` of
a DynamoDB table, replaces the resource like any other change of it, and the change set says so. A DB instance keeps
its `AvailabilityZone` and the source it was made from. An index of a DynamoDB table whose name moved fails the update,
as another name in the template does: one update creates or deletes one index.

The rollback of an update, one that `ContinueUpdateRollback` goes on with, and `RollbackStack` put back the kept
value also when the parameter has another one by now, and replace or delete no resource only because a parameter
moved. The next update reads the parameter again. `RollbackStack` does not do so for the references in the template
of a nested stack, which has the values of its own last update that completed. AWS doesn't document what
CloudFormation keeps here, so this is Floci's choice.

A parameter that the update's own template reads has to exist. A plain value stays readable in Floci's stored
stack, also after the parameter is deleted, until the next update of the stack completes. No value of an
`ssm-secure` or `secretsmanager` reference is kept, only a SHA-256 digest of the property that reads it. A rollback
reads such a reference again, and writes the property if the digest is the same and no earlier rollback skipped the
resource. A stack that was last deployed by a version of Floci without these values has none until its next update
completes, and there is never one for a reference whose text contains an attribute or the ID of a resource.

For a resource type in the create-only table, the `Replacement` of a modified resource comes from
the resolved values, not the template text. A dynamic reference on either side is compared through
its digest, and a plain value on the other side is digested the same way, so
`{{resolve:ssm:/p}}` holding `hosted` and the literal `hosted` are one value. A reference whose old
value the stack never recorded (a stack persisted before digests were kept) gives no evidence about
the old value: its `Replacement` follows the template text, while the update still converges the
stack and records the digests. A resource whose create-only property reads an attribute that changes
in place gets `Replacement: Conditional`, as on AWS, and `ExecuteChangeSet` replaces it only if
the resolved value changed. A property that cannot be resolved is logged at `WARN` with its
logical id, and the preview falls back to the template text.

Where one create-only property of a resource holds a dynamic reference, the preview compares the others as
they are written, so a literal that becomes a `Ref` with the same value shows `Replacement: True`. The update
compares what the two resolve to, and keeps the resource.

A `CreateChangeSet` for such an update is created `FAILED`, `UNAVAILABLE`, with `The submitted
information didn't contain changes. Submit different information to create a change set.`, which is
what the AWS CLI's `deploy` and the CDK read as "no changes".

The CDK then deletes that change set, and before its next deploy deletes it again by name. A
`DeleteChangeSet` for a change set the stack does not have succeeds, as on AWS, whatever the stack's
status, named with its stack or by its ARN alone; a `StackName` that names no stack is still a
`ValidationError`.

## Updates That Change a Resource's Type

An update that gives a logical ID of the stack another `Type` is refused, as on AWS: `UpdateStack` and
`CreateChangeSet` answer `ValidationError` `Update of resource type is not permitted. The new template modifies
resource type of the following resources: [Name]`, and nothing changes. Give the new resource a logical ID of its own;
the former one is then deleted. For an event of an `AWS::Serverless::Function` that changes from `Schedule` to
`ScheduleV2`, that is a new name of the event.

- Where a transform made the template, `CreateChangeSet` succeeds and the change set is `FAILED` with that reason.
- The resource of a nested stack fails with it before the nested stack changes, and so does an instance of a stack set.
- A new definition whose `Condition` is false only removes the former resource.

## Change-set Replacement Previews

A static change to a create-only property reports `Replacement: True`. A changed create-only
property that still depends on a resource, export or stack-output reference reports `Conditional`;
an update that needs no replacement reports `False`. The preview uses the same parameter, mapping
and condition comparison as other updates, and carries replacement certainty through dependent
resources. A definite replacement takes precedence over a conditional one.

The schema of `AWS::DynamoDB::Table` has only `TableName` and `ImportSourceSpecification` as create-only
properties, but DynamoDB cannot change a table's keys, local secondary indexes or an attribute's type. An
update that does makes the table anew, so its change reports `Replacement: True` too.

An updated resource can re-read `Fn::GetStackOutput` even when the expression is unchanged, so its
create-only input remains conditional until execution. Previewing does not resolve those external
outputs or mutate resources. Execution decides whether the resolved properties require replacement.

Security-group replacements use the shared replacement lifecycle: a committed update retires the
old group unless `UpdateReplacePolicy: Retain` applies, and a failed update restores the original
group and removes the replacement. Groups outside the stack remain untouched.

## Lambda Stack Updates

Creating a function under a name that already exists fails the resource. Rollback leaves the original function intact.

`AWS::Lambda::Function` resources are reconciled during `UpdateStack` in the same shape as CloudFormation/CDK deployments:

- A no-op redeploy keeps the existing physical function name and does not call Lambda update APIs, so warm containers can be reused.
- Code and mutable configuration changes update the existing function in place.
- Replacement-only changes such as `FunctionName` or `PackageType` changes create a replacement function. The old one is deleted once the update commits, unless `UpdateReplacePolicy: Retain` keeps it. An update that rolls back deletes the replacement and leaves the old function as it was, with its versions and aliases.
- A changed `DurableConfig` updates the function in place. A `RetentionPeriodInDays` the template leaves out goes back to 14, and a `KMSKeyArn` it leaves out is cleared. Adding or removing `DurableConfig` replaces the function, since Lambda cannot do either in place. A durable function created without `Timeout` gets `min(ExecutionTimeout, 900)`, while an update without it sets 3, as on AWS.
- `LoggingConfig` reaches the function on create and on update, in place. Removing it from the template puts the function back on its defaults: `Text` (`JSON` for a durable function) and `/aws/lambda/<name>`.
- S3-backed code stays linked through `S3Bucket` / `S3Key`, so Lambda's reactive S3 sync continues to work for functions created by CloudFormation or CDK.
- `S3ObjectVersion` is the version of the object that is deployed. Later uploads leave it alone, and a template that changes it updates the code.
- Hot-reload code (`S3Bucket: hot-reload`) is compared by host path: the same path is a no-op, a different path updates the bind mount in place.
- `Tags` are applied when the function is created, including a replacement function. On `UpdateStack` the template's tags are applied and only the keys the previous template set and the new one drops are removed, so a tag added outside the template is kept, as in AWS.

## SAM Globals

[`Globals`](https://docs.aws.amazon.com/serverless-application-model/latest/developerguide/sam-specification-template-anatomy-globals.html)
takes the sections and properties SAM supports there. Any other one, such as a misspelled `Auth` or
`Api.StageName`, fails the template instead of being ignored.

## SAM function code

`CodeUri` of an `AWS::Serverless::Function` accepts what a layer's `ContentUri` does: an S3 URI
(including `?versionId=`), a `Bucket`/`Key`/optional `Version` object, or a reference to a parameter
that holds the URI. It becomes the function's `Code`, so the stack needs the same permissions on the
object ([Lambda](lambda.md)). A location without a bucket and key fails the template. A local path, which
SAM CLI has not packaged, deploys a placeholder.

## SAM Web Functions

`AWS::Serverless::WebFunction` with logical ID `App` creates the Lambda Web
Function `App`, revision `AppRevision` and endpoint `AppEndpoint`. Use
`!GetAtt AppEndpoint.DomainName` for the domain name. The endpoint defaults
to `prod` in the home Region and routes all traffic to the new revision.
If you omit `ExecutionRoleArn`, SAM creates `AppRole` with the
`AWSLambdaBasicExecutionRole` managed policy, the one SAM's translator attaches.

Use a packaged `CodeUri` such as `s3://bucket/app.zip` or a map with
`Bucket`, `Key` and optional `Version`. As in SAM, a parameter reference can
supply a map value but not the whole `CodeUri`. Floci does not package local paths
or expand replica Region groups. The transform uses the existing Lambda Web
resources and does not implement all SAM property validation.

## SAM API permissions

As in SAM, each `Api` or `HttpApi` event of a function creates an `AWS::Lambda::Permission` whose `SourceArn` is the
method and path of its route on every stage of the API, a path parameter as `*`. The one for an implicit API's Lambda
authorizer names the API's authorizers.

## SAM layers

`AWS::Serverless::LayerVersion` expands into `AWS::Lambda::LayerVersion`. Packaged
`ContentUri` values accept an S3 URI (including `?versionId=`) or a `Bucket`/`Key`/
optional `Version` object. Local directories must first be packaged with the SAM CLI.
The transform preserves layer metadata, runtime and architecture compatibility, and
license information. `Ref` returns the published layer version ARN.

As in SAM, the generated logical id changes with the layer definition, while the
default layer name remains the original logical id. References and dependencies
follow the generated resource. Layers default to `DeletionPolicy: Retain`;
`RetentionPolicy: Delete` deletes the published version when the stack is deleted.
An explicit resource `DeletionPolicy` is preserved unless `RetentionPolicy` overrides it.

## SAM function role and URL

An [`AWS::Serverless::Function`](https://docs.aws.amazon.com/serverless-application-model/latest/developerguide/sam-resource-function.html)
without a `Role` gets one with the logical ID `<Function>Role`, also when `Role` is an `Fn::If` with
`AWS::NoValue` in one branch. It takes `AssumeRolePolicyDocument`, `RolePath`, `PermissionsBoundary` and `Tags`
from the function. The AWS managed policies are the ones SAM's translator attaches, read from its source:
`AWSLambdaBasicExecutionRole` (`AWSLambdaBasicDurableExecutionRolePolicy` with a `DurableConfig`), the X-Ray policy of
the stack's partition with a `Tracing` other than `Disabled`, and `AWSLambdaVPCAccessExecutionRole` with a `VpcConfig`.
`Policies` is one or a list of:

- the ARN of a managed policy, or the name of an AWS managed policy
- a policy document
- an [AWS SAM policy template](https://docs.aws.amazon.com/serverless-application-model/latest/developerguide/serverless-policy-template-list.html)
  with values for its parameters. `ServerlessRepoReadWriteAccessPolicy` allows what that page lists, which is less
  than SAM's own template does.
- an `Fn::If` with one kind of these in its branches

Anything else fails the template, as in SAM. `DeadLetterQueue` sets the function's `DeadLetterConfig` and lets the
generated role send to it: `sqs:SendMessage` on an `SQS` target, `sns:Publish` on an `SNS` one. The function and the role have the tag `lambda:createdBy: SAM`, and with
`PropagateTags: true` the queues, topics and roles that the function generates have the function's `Tags`.

`FunctionUrlConfig` creates `<Function>Url`, for the alias of an `AutoPublishAlias` if there is one. An `AuthType` of
`NONE` also adds the two permissions with which everyone can call the URL. As in SAM, one given by an intrinsic
function, such as a `Ref` to a parameter, adds none.

## SAM simple tables

An [`AWS::Serverless::SimpleTable`](https://docs.aws.amazon.com/serverless-application-model/latest/developerguide/sam-resource-simpletable.html)
becomes an `AWS::DynamoDB::Table` with its `ProvisionedThroughput`, or on demand without one, and its
`SSESpecification`, `PointInTimeRecoverySpecification`, `TableName` and `Tags`. The key is a string named `id`
unless `PrimaryKey` gives its `Name` and `Type`, which is `String`, `Number` or `Binary`.

## SAM applications

An [`AWS::Serverless::Application`](https://docs.aws.amazon.com/serverless-application-model/latest/developerguide/sam-resource-application.html)
whose `Location` is a template URL becomes a nested `AWS::CloudFormation::Stack` with its `Parameters`, `Tags` and
the tag `lambda:createdBy: SAM`. Its outputs are read with `Fn::GetAtt: [App, Outputs.Name]`, and the nested template
can use SAM too. Floci has no AWS Serverless Application Repository: an application whose `Location` is an
`ApplicationId` and `SemanticVersion` creates nothing and logs a warning.

## SAM connectors

An [`AWS::Serverless::Connector`](https://docs.aws.amazon.com/serverless-application-model/latest/developerguide/sam-resource-connector.html),
or a member of a resource's `Connectors`, lets its source read or write its destination with the policies of the
[connector reference](https://docs.aws.amazon.com/serverless-application-model/latest/developerguide/reference-sam-connector.html):
a managed policy `<Connector>Policy` on the source's or destination's role, a `<Connector>TopicPolicy` or
`<Connector>QueuePolicy`, or a Lambda permission `<Connector>WriteLambdaPermission`. For a list of destinations
each ends in `Destination<Index>`. As in SAM, a pair of resource types or a permission that the reference doesn't
have fails the template, and so does a role that isn't in the template unless `RoleName` names it.

## SAM WebSocket APIs

An [`AWS::Serverless::WebSocketApi`](https://docs.aws.amazon.com/serverless-application-model/latest/developerguide/sam-resource-websocketapi.html)
becomes an API, a stage (`default` unless `StageName` names it), and for each of its `Routes` a route, a Lambda
integration and a permission to invoke the function for that route only. `Auth` guards the `$connect` route: with
`CUSTOM` it adds an authorizer for `AuthArn`, which API Gateway invokes with `InvokeRole` or by a permission. As in
SAM, `Auth` without a `$connect` route or without an `AuthType` fails the template, and so does a property the
resource doesn't have. `Auth` or `AuthorizationType` under a route, which SAM ignores, fails it too, as the API would be
open. `Domain` takes no
`MutualTlsAuthentication` or `OwnershipVerificationCertificateArn`. `<Api>.Stage` and `<Api>.DomainName` refer to
the generated stage and domain name.

## SAM GraphQL APIs

An [`AWS::Serverless::GraphQLApi`](https://docs.aws.amazon.com/serverless-application-model/latest/developerguide/sam-resource-graphqlapi.html)
becomes an [AWS AppSync API](appsync.md) with its schema, API keys, data sources, functions and pipeline resolvers. A
data source gets a role that may use its table or function, unless `ServiceRoleArn` gives one, and a Lambda authorizer
a permission for this API to invoke it. The API logs to CloudWatch Logs with a generated role, unless `Logging` is
`false` or names a role. As SAM does it, that default leaves `ExcludeVerboseContent` unset, though the page above says
it is `true`. A resolver without code returns what its last function returned; one without a `Pipeline`, and an
`Auth` that has an unknown property, lacks the settings of its `Type`, has those of another or gives an additional
user pool a `DefaultAction` other than `ALLOW` (only the first type of authorization has one), fail the template. SAM
itself ignores the last two. `Cache` expands too, but Floci does not provision the AppSync type behind it, so it
creates nothing.

## SAM function events

Each event of an `AWS::Serverless::Function` adds what SAM adds for its
[`Type`](https://docs.aws.amazon.com/serverless-application-model/latest/developerguide/sam-property-function-eventsource.html):

| Type | Added |
|------|-------|
| `SQS`, `Kinesis`, `DynamoDB`, `MSK`, `MQ`, `SelfManagedKafka`, `DocumentDB` | an event source mapping with all properties of the event, and the policy the generated role needs to poll |
| `Schedule`, `EventBridgeRule`, `CloudWatchEvent` | an EventBridge rule |
| `ScheduleV2` | an EventBridge Scheduler schedule, with a role unless `RoleArn` names one; it is named after the function and the event, or by CloudFormation with `OmitName: true`, which deploying one template as several stacks needs |
| `SNS` | a subscription, or with `SqsSubscription` a queue subscribed to the topic and a mapping |
| `S3` | an entry in the `NotificationConfiguration` of a bucket of the template |
| `CloudWatchLogs` | a subscription filter |
| `Cognito` | an entry in the `LambdaConfig` of a user pool of the template |
| `IoTRule` | a topic rule |
| `AlexaSkill` | only the permission |
| `Api`, `HttpApi` | an operation or route of the API |

A service that calls the function gets an `AWS::Lambda::Permission`, with the principal and source that SAM's translator
gives the event. The queue of `SqsSubscription: true` is FIFO when the template's topic is, the topic may send to it,
and its mapping is enabled with a batch size of 10; a map names an existing queue by its `QueueArn` and `QueueUrl`.
The resource has the logical ID
`<Function><Event>`. `DeadLetterConfig: {Type: SQS}` creates the queue, to which only the rule may send, and a `Type` in
`DestinationConfig.OnFailure` gives the generated role the policy to deliver there. Where the function has a
`Condition`, everything its events add has it too. An unknown property, a missing required one, and an `S3` or
`Cognito` event whose bucket or user pool is not in the template fail the template.

## SAM state machines

An [`AWS::Serverless::StateMachine`](https://docs.aws.amazon.com/serverless-application-model/latest/developerguide/sam-resource-statemachine.html)
without a `Role` gets one with the logical ID `<StateMachine>Role`. It takes `Policies` in every form a function
does, `RolePath`, `PermissionsBoundary` and `Tags`, and with `Tracing` enabled the policy for X-Ray. `Role` and
`Policies` together fail the template, as in SAM.

`AutoPublishAlias` adds the version `<StateMachine>Version`, retained unless the state machine has a `DeletionPolicy`
or `UpdateReplacePolicy`, and the alias `<StateMachine>Alias<Name>` with the `DeploymentPreference`. The events start
the state machine, or with `UseAliasAsEventTarget: true` the alias:

| Type | Added |
|------|-------|
| `Schedule`, `EventBridgeRule`, `CloudWatchEvent` | an EventBridge rule |
| `ScheduleV2` | an EventBridge Scheduler schedule |
| `Api` | an operation of the API that calls `StartExecution` with the request's body as input |

Each event also adds the role `<StateMachine><Event>Role`, which may only start this target, unless the `RoleArn` of a
`Schedule` or `ScheduleV2` names one. It has the `PermissionsBoundary` of the state machine, and for a `ScheduleV2`
that of the event. An unknown property and a missing required one fail the template. With `PropagateTags: true`, also
in `Globals`, the roles and queues that the events add have the state machine's `Tags`.

## SAM published aliases

`AutoPublishAlias` creates a version and points the generated alias at that version's
numeric `Version` attribute. CloudFormation resolves the version before creating the
alias. As in SAM, the events of the function then call the alias, and the permission is granted on it.
As in SAM too, the version's logical id is `<Function>Version` followed by ten hex digits of a
SHA-1 over the function's code, with its template parameter references resolved (pseudo
parameters such as `${AWS::Region}` stay as written), its `Environment` and `MemorySize` as
written, and its `SnapStart` when it sets an `ApplyOn` other than `None`. By default, then, an
update that changes the code, `Environment` or `MemorySize`, or a parameter the code uses, publishes
a new version and moves the alias to it. A parameter used only in `Environment` or `MemorySize` does
not, and neither does a property outside the hash, such as `Timeout`.

Two optional function properties change the id. Under `AutoPublishAliasAllProperties: true` the
hash covers every property floci gives the function, its code's parameter references resolved as
above, plus its `SnapStart`; those properties differ from the ones SAM generates, so these ids are
floci's own rather than SAM's. An `AutoPublishCodeSha256` that is a string, or a `Ref` to a
parameter holding one, replaces the hash with its first ten characters, under
`AutoPublishAliasAllProperties` too; an empty value leaves the hash in place. As in SAM, a given
`AutoPublishCodeSha256` is also appended to the function's `Description`, after a space, so the
version a new value names publishes even when nothing else changed. The description's parameter
references are resolved first, one that is another intrinsic function is joined with the value by
`Fn::Join`, and a function without a description gets the value alone. An empty
`AutoPublishCodeSha256` appends nothing, but SAM checks the property as written, so a `Ref` to a
parameter holding an empty value still appends it: a description then ends in a space, and a
function without one gets an empty `Description`. `Globals` can set
`AutoPublishAliasAllProperties` and `VersionDeletionPolicy`, but as in SAM not
`AutoPublishCodeSha256` or `VersionDescription`, which fail the transform there. floci does not
honour a resource's `IgnoreGlobals`, so no function can opt out of a `VersionDeletionPolicy` in
`Globals` with it: one without `AutoPublishAlias` fails the transform with
`'VersionDeletionPolicy' requires 'AutoPublishAlias'.`, as it does in SAM when it does not ignore
that global.

A new id publishes a version, and moves the alias to it, only when the function's code or
configuration changed since its last version, or, in floci, also when its `VersionDescription`
differs from that version's description (see below). Otherwise the new version resource takes the
last version and the alias stays where it is, as when an update changes only one of these:

- Under `AutoPublishAliasAllProperties`, a change to `Tags` or `ReservedConcurrentExecutions`
  only: AWS fails that update with
  `A version for this Lambda function exists ( N ). Modify the function to create a new version.`,
  where floci completes it.

A function whose code is hot-reloaded publishes a version for every new id.

Like SAM, floci gives the version the function's `DeletionPolicy`, else its `VersionDeletionPolicy`
(`Delete` or `Retain`), else `Delete` for a function with a `CapacityProviderConfig` and `Retain`
for any other. So by default the version a new id replaces stays published, and the update reports
it `DELETE_SKIPPED`. With `Delete`, physical version deletion uses Lambda's qualified
`DeleteFunction`: that version is removed while `$LATEST` and other versions remain. An alias
whose primary target is the version makes deletion fail; removing that alias permits a retry.
This uses the native service's existing primary-target check; weighted alias references are not covered.
The same deletion applies to a raw `AWS::Lambda::Version`, template removal and create rollback,
including `RetainExceptOnCreate`. A version whose parent is already absent can be deleted again.
An update that moves its [`FunctionName`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-lambda-version.html)
to another function replaces the version: one of that function is published, and the former one is
deleted when the update commits, unless `UpdateReplacePolicy` is `Retain`. So does an update that adds,
changes or removes `Description`, `CodeSha256`, `ProvisionedConcurrencyConfig` or `RuntimePolicy`, which are
create-only too: the function is published again. When it has not changed since its last version, that update fails
as on AWS, with `A version for this Lambda function exists ( N ). Modify the function to create a new version.`, and
the version stays as it is. A change to the function alone publishes nothing. A create, or a move to another function,
whose function has not changed since its last version takes that one. A rollback, of a create too, then leaves it in
place, with the `RuntimePolicy` and the provisioned concurrency it had before, and so does an update that takes it from
one resource while another one of the stack still has it.
A `VersionDeletionPolicy` written as an intrinsic function, such as a `Ref` to
a parameter, is copied onto the version unresolved, as SAM copies it. CloudFormation takes
intrinsic functions only in resource properties, outputs, metadata attributes and update policy
attributes, unless a transform such as `AWS::LanguageExtensions` resolves them first, and floci
implements no such transform: it reads any `DeletionPolicy` that is not a plain string as `Delete`
(see [Deletion Policies](#deletion-policies)).

As in SAM, a function's `VersionDescription` becomes its version's `Description`, copied as
written, so an intrinsic function in it is resolved when the version is published. It is not part
of the hash, so a new `VersionDescription` alone keeps the version's id, and CloudFormation can
change a version's `Description` only by replacing the version. As the function has no other version to
publish, that update fails, on AWS too, and the version keeps the description it was published with. The next
new id then publishes, with the new description, even if the function has not changed since. On AWS that
update is expected to fail like the `Tags` change above, since
[PublishVersion](https://docs.aws.amazon.com/lambda/latest/api/API_PublishVersion.html) publishes
nothing for a function whose code and configuration have not changed; this is not measured.

Changes made to `$LATEST` outside the stack, including Lambda's reactive S3 sync, do not reach the
alias until an update publishes a new version. All events of the function call the alias.

An `AWS::Lambda::Alias` with `UpdatePolicy.CodeDeployLambdaAliasUpdate` runs a
CodeDeploy deployment when its version changes. CloudFormation waits for that
deployment, including configured traffic intervals and lifecycle callbacks,
before completing the alias update. Initial alias creation and updates that keep
the version do not start a deployment. References in the policy establish resource
dependencies. With [IAM enforcement](iam.md) on, the stack's role, or else the caller of
the operation, needs `codedeploy:CreateDeployment` on the policy's deployment group and
`codedeploy:GetDeploymentConfig` on that group's deployment configuration, which AWS lists
for the type's update handler. It lists neither action on application revisions that a
[`CreateDeployment` made directly](codedeploy.md#deployment-execution) needs, so an update
needs neither. An alias refused one of them stays as it is.

A failed update stops any active deployment before restoring the prior alias, which needs
`codedeploy:StopDeployment`, also in AWS's list for the update handler.
Rollback uses the previous template's resolved deployment policy. Where the alias is on
another version by then, also one it was given outside the stack, that starts a deployment,
which needs the same permissions on its group; where it is on the previous version, none is
started and none needed. Rollback also restores the
alias description, routing weights and provisioned concurrency. Failed restoration
remains retryable through `ContinueUpdateRollback`. Deployment stabilization has a
24-hour emulator limit, after which the deployment is stopped too; configured traffic
intervals are not shortened.
CodeDeploy's automatic Lambda alarm/rollback policies remain a separate gap.

`FunctionName` of an `AWS::Lambda::Alias` can be the full or partial ARN of another account's function, whose policy
can grant the [operations on aliases and provisioned
concurrency](https://docs.aws.amazon.com/lambda/latest/dg/access-control-resource-based.html). The stack then acts on
that function's alias, never on that of the function of its name in the stack's account. With
[IAM enforcement](iam.md) on, that function's policy has to allow each request beside the permissions of the stack's
role, or of the caller of the operation: `lambda:CreateAlias` for a create; `lambda:GetAlias`, `lambda:UpdateAlias` and
`lambda:GetProvisionedConcurrencyConfig` for an update and its rollback; `lambda:DeleteAlias` for a delete; and, for a
`ProvisionedConcurrencyConfig` the template sets, changes or no longer has,
`lambda:PutProvisionedConcurrencyConfig`, `lambda:GetProvisionedConcurrencyConfig` and
`lambda:DeleteProvisionedConcurrencyConfig`. Lambda checks those three on the alias, so the function's owner adds their
grants with the alias as `Qualifier`, once it exists. A refusal fails the resource with `AccessDenied`. A
`CodeDeployLambdaAliasUpdate` policy on such an alias fails with `ValidationError`, as Floci's CodeDeploy deploys to
functions of its own account.

The same holds for the `FunctionName` of an `AWS::Lambda::Version` and an `AWS::Lambda::EventInvokeConfig`: the stack
acts on the function the ARN names, and that function's policy has to allow each request too.

- A version needs `lambda:PublishVersion` for a create and for an update that replaces it,
  `lambda:ListVersionsByFunction` for every update and for a create with a `ProvisionedConcurrencyConfig`, and
  `lambda:DeleteFunction` for a delete, the rollback of a create and the replacement of the version. Its deletion and
  its provisioned concurrency are checked on the version, so the function's owner adds those grants with the version as
  `Qualifier`, once it is published; until then a delete ends in `DELETE_FAILED`, and a rollback in `ROLLBACK_FAILED`,
  with the version kept. One that a failed update published is deleted at once, or, where that is refused, by the next
  update that succeeds or with the stack. A `RuntimePolicy` fails before anything is published, for the missing
  `lambda:PutRuntimeManagementConfig` or, without IAM enforcement, with `ValidationError`, as that is none of the
  operations such a policy can grant.
- An event invoke configuration needs `lambda:PutFunctionEventInvokeConfig` for a create,
  `lambda:GetFunctionEventInvokeConfig` and `lambda:UpdateFunctionEventInvokeConfig` for an update,
  `lambda:PutFunctionEventInvokeConfig` again for undoing one, and `lambda:DeleteFunctionEventInvokeConfig` for a delete.

An `AWS::Lambda::Url` whose `TargetFunctionArn` names another account's function fails with `ValidationError`: the
operations that make, change and delete a function URL are none of the
[operations such a policy can grant](https://docs.aws.amazon.com/lambda/latest/dg/access-control-resource-based.html).

SAM `DeploymentPreference` generates a shared CodeDeploy application, a deployment
group per enabled function and the alias update policy above. The generated groups
preserve deployment types, hooks, alarms and trigger configurations. A custom
`Role` is used as declared; otherwise SAM creates the CodeDeploy service role.
`Enabled: false` permits bootstrap without an alias or CodeDeploy resources.
`PassthroughCondition: true` carries the function's condition to its group and
combines conditions for the shared resources. `PropagateTags` carries function tags
to the generated CodeDeploy resources. Declaring alarm and automatic rollback
configuration does not yet make the Lambda deployment worker execute those policies.

## RDS Credential Dynamic References

`AWS::RDS::DBInstance` and `AWS::RDS::DBCluster` resolve CloudFormation dynamic
references in `MasterUsername` and `MasterUserPassword` during resource creation:

- `secretsmanager` references support whole secret strings, JSON keys, version stages, and version IDs.
- `ssm` references accept `String` and `StringList` parameters, using either the latest value or an explicit positive version.
- `ssm-secure` references require a `SecureString` parameter and are supported only for `MasterUserPassword`, matching the AWS resource-property allowlist.

Dynamic-reference expansion is currently scoped to these RDS credential properties.

## RDS parameter groups

`Parameters` of an `AWS::RDS::DBParameterGroup` or `AWS::RDS::DBClusterParameterGroup` are set in the group, each with
the default apply method, as [CloudFormation takes none per
parameter](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-rds-dbparametergroup.html).
An update sets the ones the template changed and resets the ones it drops; a parameter set outside the stack stays, and
a failed update puts the earlier values back. [Parameter groups](rds.md#parameter-groups) lists the values a database
runs with.

## RDS Keys, Public Access and Managed Passwords

`AWS::RDS::DBInstance` sends `KmsKeyId` (with `StorageEncrypted`), `PerformanceInsightsKMSKeyId`, `PubliclyAccessible`,
`DeletionProtection`, `ManageMasterUserPassword` and `MasterUserSecret.KmsKeyId` on create. On update it sends
`PerformanceInsightsKMSKeyId`, `PubliclyAccessible` and `DeletionProtection`. `KmsKeyId` is create-only, so an update that
changes it replaces the instance, as it does for `StorageEncrypted`. An update of an instance does not change its managed
password or its secret's key: one that changes `ManageMasterUserPassword` or `MasterUserSecret.KmsKeyId` fails before anything
changes. `AWS::RDS::DBCluster` sends `KmsKeyId` on create, and `ManageMasterUserPassword` and
`MasterUserSecret.KmsKeyId` on create and update. An update that drops
`PubliclyAccessible`, `DeletionProtection` or `EnableIAMDatabaseAuthentication` sends nothing, so the
stored setting stays, as the cluster's does. An unchanged `PubliclyAccessible`, `DeletionProtection`,
`EnableIAMDatabaseAuthentication`, `MasterUserPassword` or `VPCSecurityGroups` of an instance is not sent either, so one
changed outside the stack stays until the template changes it. The source is AWS's public handler, archived since
October 2025, which
[sends only what the template changes](https://github.com/aws-cloudformation/aws-cloudformation-resource-providers-rds/blob/5a410e843efb90076c1c4d322707bc989e5a058b/aws-rds-dbinstance/src/main/java/software/amazon/rds/dbinstance/Translator.java#L452-L590).
A changed `DBInstanceClass`, `AllocatedStorage` or `EngineVersion` is applied at once. A smaller storage fails the
update. A rollback keeps the larger storage and the newer engine version, as AWS's handler sends neither, and is
complete.

### Managed passwords under IAM enforcement

With [IAM enforcement](iam.md) on, a resource whose password is managed in Secrets Manager needs the permissions its
service asks the caller of its own API for: [RDS](rds.md#managed-passwords-under-iam-enforcement),
[Redshift](redshift.md#managed-passwords-under-iam-enforcement) and
[Redshift Serverless](redshift-serverless.md#managed-admin-credentials-under-iam-enforcement). The stack's execution
role needs them, or whoever runs the operation when the stack has none. The resource fails with the service's own error
without them. An operation that names no caller is refused with "The request names no caller.", never made as the
account's root, as for [dynamic references](#stack-output-references-fngetstackoutput).

- A rollback that has RDS manage a password again needs them too, and ends as `UPDATE_ROLLBACK_FAILED` without them;
  `ContinueUpdateRollback` tries again. A Redshift Serverless rollback puts the secret back as it was, unchecked.
- `aws:CalledVia` names the database's service alone, not CloudFormation before it.
- A stack set instance is checked as the execution role of its account, as
  [dynamic references](#stack-output-references-fngetstackoutput) are. It can have a password managed there only if that
  role may use the secret and its key.

## RDS DB instance backup, storage, monitoring and placement settings

`AWS::RDS::DBInstance` sends these on create, through the checks of `CreateDBInstance`:

- `BackupRetentionPeriod`, `PreferredBackupWindow`, `PreferredMaintenanceWindow`, `CopyTagsToSnapshot`
- `StorageType`, `Iops`, `StorageThroughput`, `MaxAllocatedStorage`
- `MonitoringInterval`, `MonitoringRoleArn`, `EnablePerformanceInsights`, `PerformanceInsightsRetentionPeriod`,
  `DatabaseInsightsMode`, `EnableCloudwatchLogsExports`
- `MultiAZ`, `AvailabilityZone`, `PromotionTier`, `Port`, `NetworkType`
- `OptionGroupName`, `LicenseModel`, `EngineLifecycleSupport`, `AutoMinorVersionUpgrade`
- `DedicatedLogVolume`, and for SQL Server `CharacterSetName`, `Timezone`, `ProcessorFeatures` and
  `AdditionalStorageVolumes`, with [what the engine takes of them](rds.md#settings-of-some-engines)
- `MasterUserAuthenticationType`, for [PostgreSQL](rds.md#authentication), which `AWS::RDS::DBCluster` sends too

An update sends the ones the template changed, as AWS's handler does, and applies them at once. One the template drops
keeps its value, with two exceptions: dropping `MaxAllocatedStorage` sets the limit to the storage the instance has,
which turns storage autoscaling off, and dropping log types stops their export. A rollback is the same update from the
failed template to the previous one, as [below](#rds-db-instance-security-groups-and-encryption).

- A changed `AvailabilityZone` replaces the instance. An update that drops it and declares `MultiAZ: true` keeps it,
  and so does one from a zone taken from a parameter to the zone the instance is in. `RollbackStack` keeps the
  instance too when the failed update dropped its zone or the source it was made from.
- A changed or dropped `CharacterSetName` or `Timezone` replaces the instance, which was installed with them.
- `MasterUserAuthenticationType` of an instance or a cluster is sent only when the template changes it, so one changed
  outside the stack stays. With the data of another instance or cluster it is set once the copy is made.
- A volume that leaves the `AdditionalStorageVolumes` list is deleted. A rollback brings one back empty and makes none
  smaller. A template that drops the whole property leaves the volumes.
- `ProcessorFeatures` and `UseDefaultProcessorFeatures` are sent together when one of them changes.
- With [IAM enforcement](iam.md) on, `MonitoringRoleArn` needs
  [`iam:PassRole`](#permissions-for-a-stacks-resources) on the role.
- `DeleteAutomatedBackups: false` keeps the automated backups when the stack deletes the instance, and when an update
  replaces it and deletes it once the update commits. The replacement that a failed update deletes is deleted with its
  backups.
- A changed `Port` moves the port the endpoint reports when `FLOCI_SERVICES_RDS_ADVERTISE_REQUESTED_PORT` is on. It is
  refused for a cluster member, for an instance served in its VPC, and for a port of the auth proxy range.
- `StorageType: standard` fails the resource, as [`CreateDBInstance` refuses it](rds.md).

A changed `DBParameterGroupName` is applied to the instance too.

### Replicated automated backups

`AutomaticBackupReplicationRegion` replicates the instance's automated backups to that Region, as
[`StartDBInstanceAutomatedBackupsReplication`](rds.md#automated-backups) does there. The replica reports
`AutomaticBackupReplicationKmsKeyId`, which is stored and not checked, as in the direct request. It is kept for
`AutomaticBackupReplicationRetentionPeriod` days, or as long as the instance's own backups when the template gives none.
Without a Region the other two have no effect.

- An update that changes one of the three stops the replication in the previous Region, where the replica stays as
  `retained`, and starts it as the template now says. One that changes `BackupRetentionPeriod` does too, unless the
  template has a period for the replica. One that drops the Region only stops it. A failed update puts it back.
- The instance's own Region, one no partition has, an instance without automated backups and a cluster member are
  refused, before anything is created or changed.

### Restored DB instances and read replicas

A new `AWS::RDS::DBInstance` gets its data from what its template names, looked at in this order:

1. A point in time: `RestoreTime` or `UseLatestRestorableTime: true`, of the `SourceDBInstanceIdentifier`,
   `SourceDbiResourceId` or `SourceDBInstanceAutomatedBackupsArn`.
2. The source of a read replica: `SourceDBInstanceIdentifier`, or `SourceDBClusterIdentifier` for a Multi-AZ DB
   cluster. Both together fail the resource.
3. A snapshot of the same account and Region: `DBSnapshotIdentifier`, or `DBClusterSnapshotIdentifier` for that of a
   Multi-AZ DB cluster. Both together, and the snapshot of an Aurora cluster, fail the resource.

It needs the right to that one, whatever else the template names. A template that also changes the new instance, as
with a `MasterUserPassword`, a `DBParameterGroupName` or a `BackupRetentionPeriod`, needs `rds:ModifyDBInstance` too,
for the request that AWS's handler makes then.

The checks and limits are those of the [direct requests](rds.md#read-replicas). Engine, credentials, database and
encryption come from the source, but a read replica is encrypted with the `KmsKeyId` of the template where it has one,
which AWS's handler
[sends for it](https://github.com/aws-cloudformation/aws-cloudformation-resource-providers-rds/blob/5a410e843efb90076c1c4d322707bc989e5a058b/aws-rds-dbinstance/src/main/java/software/amazon/rds/dbinstance/Translator.java#L111-L166)
and not for a restored instance. The other settings the template declares are then changed on the new instance. When
one is refused, the new instance is deleted and the resource fails. A source that does not exist fails the resource.

- An update that names another source replaces the instance. One that drops the source keeps it, and promotes a read
  replica, which needs `rds:PromoteReadReplica`. A failed update does not undo the promotion.
- `ManageMasterUserPassword: true` is refused together with a source.
- `ReplicaMode` is refused, as it is for the engines Floci runs.

### Restored DB clusters and read replica clusters

A new `AWS::RDS::DBCluster` gets its data from what its template names, looked at in this order:

1. A cluster at a point in time: `SourceDBClusterIdentifier` or `SourceDbClusterResourceId`, with `RestoreToTime` or
   `UseLatestRestorableTime: true`.
2. A DB cluster snapshot of the same account and Region: `SnapshotIdentifier`.
3. The source of a [read replica](rds.md#read-replica-clusters): `ReplicationSourceIdentifier`, the ARN of a DB instance
   or a DB cluster.

A read replica is made by `CreateDBCluster` with all settings of the template, and needs `rds:CreateDBCluster` on its
source too. An update that names another source replaces the cluster. One that drops the source leaves the cluster a
read replica, until `PromoteReadReplicaDBCluster` promotes it.

The checks and limits are those of [the direct requests](rds.md). For the first two, credentials, database and
encryption come from the source, so `MasterUsername` and `GlobalClusterIdentifier` have no effect. The other settings the template declares are
then changed on the new cluster, as AWS's handler does, so the create needs `rds:ModifyDBCluster` beside the right to
restore. When the password, the IAM authentication or the scaling is refused, the new cluster is deleted and the
resource fails. A source or snapshot that does not exist fails the resource.

- An update that names another source or snapshot replaces the cluster. One that drops a snapshot or a cluster at a
  point in time makes an empty cluster, as AWS does.
- `RestoreDBClusterToPointInTime` copies PostgreSQL clusters only. A cluster of another engine with a source is created
  empty, which needs `rds:CreateDBCluster`, and the status reason names the source as one of the
  [properties Floci does not apply](#properties-floci-does-not-apply).

## RDS Associated Roles

`AWS::RDS::DBCluster` and `AWS::RDS::DBInstance` apply `AssociatedRoles` through the same checks as
`AddRoleToDBCluster` / `AddRoleToDBInstance` (see [RDS IAM role associations](rds.md#iam-role-associations)):

- With [IAM enforcement](iam.md) on, each role needs [`iam:PassRole`](#permissions-for-a-stacks-resources), checked
  before anything is created or changed. So does a role that an update takes off, and again when a rollback gives it
  back or takes an added one off, as the requests that do so need it.
- An update that changes the list also gives a role back that both templates have and the database lost since. Each role
  it gives or takes off is checked first, with `rds:AddRoleToDBCluster`, `rds:RemoveRoleFromDBCluster` or the same
  action of an instance.
- `Fn::If` may select the whole list or a single entry, and `AWS::NoValue` leaves it out. A value that is not a list of roles is a `ValidationError`.
- On create, the roles are associated with the new cluster or instance. A list RDS refuses (a missing `RoleArn`, an instance role without `FeatureName`, or a cluster role named twice) fails the resource, and the new database is deleted again. As in AWS, an instance role or feature the list repeats is skipped, not refused. A renamed instance keeps its predecessor until the new one has its roles.
- On `UpdateStack` (no interruption, as in AWS), a cluster's list is checked first, then the roles the template gained are added, and the roles the previous template declared and the new one drops are removed. A role associated outside the stack is kept while the template leaves it out; declaring it fails the update with `DBClusterRoleAlreadyExists`, as in AWS. If any step of an update is refused, the roles it already added are removed and the ones it removed are put back, so the database matches what the stack still records and a retry starts from there. A rolled-back cluster replacement restores the record of which roles the stack declared.
- An Aurora cluster member (`AWS::RDS::DBInstance` with `DBClusterIdentifier`) cannot carry `AssociatedRoles`: the schema documents the property as not applicable there, since the cluster manages its roles. The resource fails with a `ValidationError` pointing at the cluster's `AssociatedRoles`.

## RDS tags

`AWS::RDS::DBCluster` and `AWS::RDS::DBInstance` apply `Tags`, as AWS does. They go in with the create, so
no read finds the database with fewer, and `ListTagsForResource` returns them.

- On `UpdateStack` a change to `Tags` alone updates the database in place (no interruption, as in AWS) and
  keeps its physical id. The tags the previous template declared and the new one drops are removed, the
  ones it adds or changes are set, and a tag added outside the stack is kept. Each write goes through the
  same tag commit as `AddTagsToResource` and `RemoveTagsFromResource`.
- A failed update puts an in-place update's tags back, including when a later step of the same resource
  fails after they changed. A replacement creates the new database with the new tags and leaves the
  displaced one's tags alone. An instance's rollback is complete unless the update changed one of the settings a
  rollback does not put back (see below); a cluster's puts its other
  settings back as well.
- The tags a stack itself carries (`CreateStack` `Tags`) are not applied to its databases.

## RDS DB subnet groups

`AWS::RDS::DBCluster` and `AWS::RDS::DBInstance` are created in the `DBSubnetGroupName` the template
names, a `Ref` to an `AWS::RDS::DBSubnetGroup` or a group's name, as `CreateDBCluster` and
`CreateDBInstance` place them. `DescribeDBClusters` and `DescribeDBInstances` report that group, and
with `FLOCI_SERVICES_RDS_ENDPOINTS_IN_VPC=true` the endpoints are served in its VPC. A cluster member
is placed with its cluster. Without `DBSubnetGroupName` the database goes in the `default` group.
A group that does not exist fails the resource with the `DBSubnetGroupNotFoundFault` message, and
a change of a cluster's group replaces the cluster into the new group, as the property is
create-only.

## RDS DB clusters with an internet access gateway

`AWS::RDS::DBCluster` takes `WithExpressConfiguration`, `EnableVPCNetworking` and `EnableInternetAccessGateway` as
[the API does](rds.md#express-configuration-and-the-internet-access-gateway), with the same rights.

- The writer that an express configuration makes isn't a resource of the stack. It is deleted with the cluster, which
  needs `rds:DeleteDBInstance`. While the cluster has other instances from outside the stack, deleting it fails.
- A changed `WithExpressConfiguration` replaces the cluster. With a `SnapshotIdentifier` or a source cluster it has no
  effect, as a restore has no such parameter.
- An update that changes the two flags moves the cluster, into a VPC with the `DBSubnetGroupName`,
  `VpcSecurityGroupIds` and `NetworkType` of the template. Flags that the template drops leave the cluster where it is.
  A rollback moves it back, which needs the opposite rights.

## RDS DB instance security groups and encryption

`AWS::RDS::DBInstance` creates the instance with its `VPCSecurityGroups` and `StorageEncrypted`, as
`CreateDBInstance` does, so `DescribeDBInstances` reports the declared groups and the encryption.

- On `UpdateStack`, a changed `VPCSecurityGroups` moves the instance to the new groups in place, as
  in AWS. A cluster member's groups are its cluster's, so an update that changes a member's list
  fails with `InvalidParameterCombination` before the member changes, as RDS refuses that change for
  a member. That includes a change made only through a parameter, or through a group the same
  update replaces. A replaced security group is not rolled back yet, so that last update ends in
  `UPDATE_ROLLBACK_FAILED`. When the previous template declared groups and the new one does not, a
  standalone instance is put on its VPC's default security group, as AWS's handler does; a cluster
  member, or an instance whose VPC has no default group, keeps its groups. Groups set outside the
  stack are kept until the template changes its own.
- A rollback puts back what the failed update changed and the previous template declares: the groups, instance class,
  settings, master password and IAM authentication. What only the failed template declared stays on the instance, IAM
  authentication and a password included, as AWS's handler
  [sends nothing](https://github.com/aws-cloudformation/aws-cloudformation-resource-providers-rds/blob/5a410e843efb90076c1c4d322707bc989e5a058b/aws-rds-dbinstance/src/main/java/software/amazon/rds/dbinstance/Translator.java#L452-L590)
  for it. The exceptions are groups, for which the instance goes to its VPC's default group, `MaxAllocatedStorage`,
  whose limit goes to the storage the instance has, and log types, whose export stops. The tags, `AssociatedRoles` and
  backup replication go back to what they were before the update. All of it is so too when the instance's own update
  failed after a part of it.
- A changed subnet group or the promotion of a read replica is not put back, and the stack ends in
  `UPDATE_ROLLBACK_FAILED`. So it does when a restart of Floci since the update leaves the previous password unknown,
  unless the previous template gave it as a dynamic reference, and when RDS refuses the parameter or option group of the
  previous template, such as an option group of an engine version before the one that the instance keeps.
- A failed update of a kept `AWS::RDS::DBCluster` puts back what the update changed in place, as AWS
  sends the previous template's declared values on rollback: the master password, IAM authentication,
  backup and maintenance windows, `DBClusterParameterGroupName` and `DeletionProtection` when that template declared them,
  and always the groups the cluster had (the VPC default if no template declared any),
  `EnableHttpEndpoint`, Serverless v2 scaling the cluster had, and its `AssociatedRoles`: roles the
  update added are removed and roles it removed are associated again. A role that cannot be put back
  leaves the stack in `UPDATE_ROLLBACK_FAILED`. The stack otherwise reaches `UPDATE_ROLLBACK_COMPLETE`. A property the
  previous template did not declare keeps the update's value, and so does scaling the cluster did not have, as AWS
  sends nothing for them. The retention period, the log exports, the local forwarding of writes and the management of
  the master password are the exceptions that the [RDS](rds.md) page describes. A
  [new engine version](rds.md#engine-version-of-a-db-cluster) stays, too.
  The rollback record, which is saved with the stack, holds no password: Floci holds the previous
  one in memory for the update, and the record keeps only the previous template's dynamic reference
  to it, when it gave one. Both go when the update commits or rolls back. After a restart during the
  update, a previous password given as a dynamic reference has its [kept value](#kept-parameter-values)
  or is resolved again, and one given as a literal or a parameter is gone. The rollback then puts back the rest, leaves the live password and
  ends in `UPDATE_ROLLBACK_FAILED`, as it does while the reference does not resolve.
  Its tags go back as [RDS tags](#rds-tags) describes.
- `StorageEncrypted` is createOnly, so changing it, including dropping `StorageEncrypted: true`,
  replaces the instance under a new generated name. The old instance is deleted once the update
  commits, or kept, with the replacement deleted, when the update rolls back. An instance with a
  custom `DBInstanceIdentifier` cannot be replaced, so that update fails with a `ValidationError`, as
  in AWS. An instance created before Floci applied `StorageEncrypted` is unencrypted whatever its
  template said, and is replaced only by an update that changes the property. Its first update
  reads the previous value from the previous template, resolved with the parameters that deployment
  had, so a change made only through a parameter replaces it too.
- A new `DBInstanceIdentifier` replaces the instance the same way: the new instance is created
  under the new name and the old one is deleted once the update commits, never during it, or kept,
  with the new one deleted, when the update rolls back. `UpdateReplacePolicy: Retain` keeps the old
  instance. `UpdateReplacePolicy: Snapshot` takes a DB snapshot of it first, named after the instance and
  its resource id, and a snapshot that cannot be taken keeps the instance, still owed its delete. A
  cluster member has no data of its own, so it is deleted without one. With [IAM enforcement](iam.md) on, the update
  asks [`rds:DeleteDBInstance`](#permissions-for-a-stacks-resources) for the old instance, and `rds:CreateDBSnapshot`
  under `UpdateReplacePolicy: Snapshot`, before it creates the new one, so a role without them fails the update before
  anything is made. `UpdateReplacePolicy: Retain` asks for neither.
- Another name of an `AWS::RDS::DBSubnetGroup`, `AWS::RDS::DBParameterGroup` or
  `AWS::RDS::DBClusterParameterGroup` is a replacement too: the group under the new name is created, and the old one is
  deleted once the update commits, or kept, with the new one deleted, when the update rolls back.
  `UpdateReplacePolicy: Retain` keeps the old group. A group that is already gone counts as deleted. With
  [IAM enforcement](iam.md) on, the update asks the action that deletes the old group before it creates the new one.

## ELBv2 target group targets

Target declarations are validated against their modeled list, ID and integer port types before
any target group is created or changed. Intrinsic functions resolve before validation.

`AWS::ElasticLoadBalancingV2::TargetGroup` registers its `Targets` once the group is created, as
`RegisterTargets` does, so `DescribeTargetHealth` reports them. A target is its `Id` and its `Port`,
the group's port when it names none, so one instance can be declared on several ports. A Lambda
target has no port and is its function ARN alone.

- On `UpdateStack` (no interruption, as in AWS), the group keeps its ARN. The targets the template
  gains are registered first, then the targets the previous template declared and the new one
  drops are deregistered. A template that drops `Targets` deregisters every target the stack
  declared. A target registered some other way, by `RegisterTargets`, an Auto Scaling group or an
  ECS service, stays registered until a template declares it and a later one drops it. A declared
  target registered with another `AvailabilityZone` is registered again with the declared one.
- A target `RegisterTargets` refuses registers nothing, as it checks every target before it
  registers any. A group the stack had just created for the resource is then deleted again, and a
  group the update kept is left as it was. If deregistering fails after the registration, a kept
  group gets back the registrations it had.
- A failed update deregisters the targets the update registered and registers the ones it
  deregistered again. When the group is gone by then, the rollback fails with
  `TargetGroupNotFound` and leaves the stack in `UPDATE_ROLLBACK_FAILED`. `ContinueUpdateRollback`
  fails the same way until the target group is passed in `ResourcesToSkip` (see
  [Failed update rollbacks](#failed-update-rollbacks)).
- A target group created before Floci registered `Targets` has no targets from its template. The
  first update that changes the group registers the declared targets and deregisters nothing.
- `QuicServerId` is accepted and ignored, as Floci's `RegisterTargets` has no QUIC support.

## ELBv2 listener certificates

`AWS::ElasticLoadBalancingV2::ListenerCertificate` adds its `Certificates` to the listener's
certificate list, as `AddListenerCertificates` does, so `DescribeListenerCertificates` names them and
an HTTPS or TLS listener serves them by SNI. It is how a CDK listener's `addCertificates` gives a
listener certificates beyond its default one. `Ref` returns `<ListenerArn>|<suffix>`: CloudFormation
publishes no format for this resource's identifier, so the format is Floci's.

- On `UpdateStack`, a change to `Certificates` (no interruption, as in AWS) adds the certificates
  the template gains, then removes the ones it drops. A failed update removes the certificates it
  added and adds back the ones it removed.
- A change to `ListenerArn` replaces the resource: the certificates are added to the new listener,
  and removed from the old one once the update commits.
- Deleting the resource removes the certificates it added. One that is also the listener's default
  certificate is refused with `OperationNotPermitted`, as `RemoveListenerCertificates` refuses it.
- A certificate that two resources of the stack name goes with the last of them. So the certificates stay
  when the resource gets another logical ID, which makes the update create the new one and then delete the old one.
- A certificate the listener's list already held when the resource declared it, one added outside
  the stack for instance, was not added by the resource: neither dropping it from `Certificates` nor
  deleting the resource takes it off the listener.

## S3 access logging configuration

`AWS::S3::Bucket.LoggingConfiguration` sets the destination bucket, log file prefix and
object key format returned by S3 `GetBucketLogging`. The destination defaults to the source
bucket. An explicit destination must exist in the same account and Region. Templates can
select a simple prefix or a date-partitioned prefix.

Updates apply in place. Removing a previously declared configuration disables logging.
If the template has never declared the property, an update preserves settings applied
directly through S3. A failed stack update restores the previous logging configuration.

## S3 request metrics configurations

`AWS::S3::Bucket.MetricsConfigurations` is stored as the request metrics configurations that S3
`GetBucketMetricsConfiguration` and `ListBucketMetricsConfigurations` return. `Prefix`, `AccessPointArn`
and `TagFilters` make the filter: one of them stands alone and two or more are an `And`. Floci publishes
the [request metrics](s3.md#request-metrics) of each, by its `Id`. An update removes a configuration the previous template declared by an id the
new one drops, and leaves one put directly through S3 alone. A failed stack update restores the
previous configurations.

## S3 replication role

With [IAM enforcement](iam.md) on, an `AWS::S3::Bucket` with a `ReplicationConfiguration` needs
[`iam:PassRole`](#permissions-for-a-stacks-resources) on its `Role`, and one whose `MetadataConfiguration` has an
`AnnotationTableConfiguration` needs it on that table's `Role`, passed to `metadata.s3.amazonaws.com`. A bucket whose
role is refused is not created, and an update leaves it as it was.

## S3 website configuration

`AWS::S3::Bucket.WebsiteConfiguration` makes the bucket a website, as `PutBucketWebsite` does:
`IndexDocument`, `ErrorDocument`, `RedirectAllRequestsTo` and `RoutingRules`. See
[Website Hosting](s3.md#website-hosting) for what the website endpoint serves.

- Updates apply in place. Removing the property from a template that declared it deletes the
  configuration. One set directly through S3 is left alone while the template never declared the
  property. A failed stack update restores the previous configuration.
- An invalid configuration fails the resource before the bucket is created or changed. What the
  resource schema refuses, such as a `Protocol` other than `http` or `https`, a missing
  `RedirectRule` or an unknown key, is reported as
  `Model validation failed (#/WebsiteConfiguration...: <reason>)`, and what S3 refuses, such as a
  configuration without an `IndexDocument`, with the message of `PutBucketWebsite`.
- Floci's [pre-deployment validation](#pre-deployment-validation) compares names alone, so a template
  AWS refuses before it provisions anything fails here at the bucket.

## S3 ownership controls

`AWS::S3::Bucket` applies `OwnershipControls` through the same S3 call as
`PutBucketOwnershipControls`, on create and in place on update.

- A malformed rule fails the resource before the bucket is created or changed, and the stack
  rolls back. The resource's status reason gives the first fault found: `OwnershipControls` is
  checked first, then each rule in turn, then whether a rule repeats another, then S3's own check.
- A fault the resource schema defines is reported as
  `Model validation failed (#/OwnershipControls...: <reason>)`: a value of the wrong type
  (`OwnershipControls` or a rule that is not an object, `Rules` that is not a list, an
  `ObjectOwnership` that is a list or an object), a key other than `Rules` on `OwnershipControls`
  or other than `ObjectOwnership` on a rule (`extraneous key [<key>] is not permitted`), or a
  rule listed twice (`array items are not unique`), comparing the rules after intrinsic
  functions such as `Ref` are resolved.
- A rule without `ObjectOwnership`, which S3 requires, fails among that rule's own checks in the
  same form, with `required key [ObjectOwnership] not found`. The schema accepts such a rule, so
  CloudFormation's reason for a template with one can differ.
- What S3 refuses then fails with the message of the `MalformedXML` error that
  `PutBucketOwnershipControls` returns, `The XML you provided was not well-formed or did not
  validate against our published schema.`: no rule, more than one rule, or a mode other than
  `BucketOwnerEnforced`, `BucketOwnerPreferred` or `ObjectWriter`. AWS's published resource
  schema refuses two of these itself, a missing `Rules` (`required key [Rules] not found`) and a
  mode outside the three (its `enum`), so CloudFormation's reason for them may differ.
- An update that removes `OwnershipControls` from a template that declared it sets the bucket back
  to `BucketOwnerEnforced`, the default the S3 user guide gives, which turns ACLs off. Controls set
  outside the stack are left alone while neither the previous nor the new template declares the property.
- A failed update, including one where a later resource fails, puts back the controls the bucket
  had before the update, with the rest of its configuration (see
  [Failed update rollbacks](#failed-update-rollbacks)).
- A bucket that never declares the property stores `BucketOwnerEnforced`, as `CreateBucket` does, and
  `GetBucketOwnershipControls` answers with it.

## Tags and settings an update leaves

A stack update asks for the actions of the properties that the template changed, and writes only those. A setting or a
tag that was changed outside the stack stays as it is until the template changes it. An update that changes only the
tags of a resource writes only its tags, and one that does not change the tags leaves them.

The settings that one API call takes, such as those of `ModifyDBCluster`, may be written together when the template
changes one of them. A property with an API call of its own is told apart from them and written only when it changes
itself: the `AssociatedRoles` of an RDS cluster, the `LoggingProperties` of a Redshift cluster, the `EnabledMfas` of a
Cognito user pool, the `Targets` of an event rule, the `Code` of a Lambda function, the `PolicyDocument` of a VPC
endpoint, the `AccessPolicies` of an EKS access entry or the `StreamEncryption` of a Kinesis stream.

Dropping a property from the template is a change of it. An update that replaces the resource, and one that finishes a
create that failed, write every property.

What decides access is left in the same way. A rule that was revoked from an `AWS::EC2::SecurityGroup`, a target that an
`AWS::Organizations::Policy` was detached from, a principal that was taken off an `AWS::RAM::ResourceShare`, a client that
was removed from an `AWS::IAM::OIDCProvider`, the metadata an `AWS::IAM::SAMLProvider` was given and an
`AWS::RolesAnywhere::TrustAnchor` that was disabled stay so until the template changes `SecurityGroupIngress` or
`SecurityGroupEgress`, `TargetIds`, `Principals`, `ClientIdList`, `SamlMetadataDocument` or `Enabled`.

A few types write more than the update changes. A stack set is given its template, its roles and its instances again
when only its tags change. The one request that updates an `AWS::SSO::PermissionSet`, an `AWS::Amplify::App`, an
`AWS::Amplify::Branch` or one of the three `AWS::AmplifyUIBuilder` types has all settings of the template. So has the
one that changes a setting of an `AWS::Cognito::IdentityPool`, `AllowUnauthenticatedIdentities` among them.

## S3 properties an update leaves

An update changes only the properties of the bucket that the template changed. Versioning, encryption, a public access
block, a tag or another setting that was changed outside the stack stays as it is until the template changes that
property.

## S3 properties a template drops

An update that removes one of these from a template that declared it leaves the bucket in the state
the S3 user guide and API reference describe for that removal:

- `BucketEncryption` calls `DeleteBucketEncryption`, which resets the default to SSE-S3.
- `LifecycleConfiguration` calls `DeleteBucketLifecycle`, which removes every rule and, with them, the
  transition default minimum object size.
- `VersioningConfiguration` suspends the bucket. A versioned bucket never returns to unversioned, so
  the suspended state is what AWS leaves. A bucket with Object Lock stays versioned.

## S3 access control

`AWS::S3::Bucket.AccessControl` sets the bucket's canned ACL. It is applied after `OwnershipControls` on create and
in place on update, and it is what server access logging needs from a destination that relies on its ACL rather than
a bucket policy (`LogDeliveryWrite`).

- `BucketOwnerRead` and `BucketOwnerFullControl` are canned ACLs for objects. S3
  [ignores them](https://docs.aws.amazon.com/AmazonS3/latest/userguide/acl-overview.html#canned-acl) when it creates a
  bucket, so they act as `Private` and need no `OwnershipControls`.
- S3 buckets have ACLs disabled by default and refuse every other canned ACL but `Private` while they stay disabled. So
  such a value needs `OwnershipControls` with `ObjectOwnership` `ObjectWriter` or `BucketOwnerPreferred`. Without one,
  the resource fails with `AccessControlListNotSupported` before the bucket is created or changed. The CloudFormation
  reference says that the resource then fails to deploy.
- An update that changes `AccessControl` to `Private` writes it whenever ACLs take effect, so it also replaces an ACL set
  outside the stack. So does one that turns ACLs on again while the template declares `Private`.
- An update that removes `AccessControl` puts the bucket's ACL back to `Private`, while ACLs still take effect. The
  CloudFormation reference does not say what a removal does; `Private` is S3's default canned ACL.
- `PublicRead`, `PublicReadWrite` and `AuthenticatedRead` are written through the bucket's public access block. A
  bucket whose `PublicAccessBlockConfiguration` blocks public ACLs refuses the write with `AccessDenied`, as
  `PutBucketAcl` does, and the stack fails and removes a bucket it created.

## ECS task definitions

CloudFormation hands an `AWS::ECS::TaskDefinition`'s properties to the ECS resource handler
without template validation, every value as text, and the handler converts each to the type the
resource schema declares (measured). Floci reads them the same way, before anything is registered:

- An integer is a sign and digits once trimmed, within 32 bits (`"+128"`, `" 128"` and `"0128"`
  are 128), and a boolean is `true` or `false` in lower, upper or title case once trimmed
  (`"True"`, `" true"`). A number where text is expected is its text.
- A value that does not convert (`"abc"`, `4.5` or `true` for an integer, `"yes"`, `"tRuE"` or
  `"1"` for a boolean), an object or a list where a scalar is expected, and a scalar where an object
  or a list is expected fail the resource with every violation of the unconverted model, where
  every scalar is text, so an integer or a boolean that converts is listed too:
  `Model validation failed (#/ContainerDefinitions/0/Memory: expected type: Integer, found: String.
  This may occur when a numeric value exceeds 32-bit integer max (2147483647). Consider using
  'number' type or ensure value fits in integer range.` and, on the next line,
  `#/ContainerDefinitions/0/LinuxParameters/Capabilities/Add: expected type: JSONArray, found:
  String)`. At each object its missing required members come first, then its members in the
  schema's order.
- When every value converts, the required members the model lacks fail it:
  `Model validation failed (#/ContainerDefinitions/0: required key [Image] not found)`. Several are
  counted where their paths meet, `Model validation failed (#/ContainerDefinitions: 2 schema
  violations found)`, with a line for each below it.
- A `Ref` to a `CommaDelimitedList` parameter is a list, and a `Ref` to a `String` parameter is text.
- The schema's other constraints (allowed values, patterns, bounds) are not checked. AWS also
  records a warning event for a value that it does not convert itself and the handler does
  (`" 128"`, `"0128"`, `" true"`); Floci does not.

What is left after that is registered as `RegisterTaskDefinition` registers it: every property and
every container member a template declares is checked, applied and reported by
`DescribeTaskDefinition` as if the definition had been registered through the API (see
[ECS](ecs.md#task-definitions)), and what the API refuses fails the resource with the API's message.
EFS, host and ephemeral volumes use the existing ECS volume models;
host source paths use the same allowlist check as `RegisterTaskDefinition`. Docker, FSx Windows
File Server and S3 Files volume settings survive the describe round trip but have no local mount
backend. EFS uses a local named volume rather than a real NFS data plane.

## Resource model validation

For `AWS::CloudWatch::OTelEnrichment`, `AWS::CloudWatch::ResourceMetricsConfiguration`,
`AWS::ObservabilityAdmin::TelemetryEnrichment`, `AWS::Events::Connection`,
`AWS::SES::ConfigurationSetEventDestination` and the EMR, EMR on EKS and EMR Serverless types, the
resource schema's model validation runs before anything is created or changed, as the resource
handler's does on AWS, and fails with `InvalidRequest`. It checks the members the schema requires,
a string's length and pattern, and a list's size and, where the schema asks for it, that no two of
its items are the same, in the schema validator's words:
`Model validation failed (#/MetricSelections: expected maximum item count: 1, found: 2)`,
`expected minimum item count: 1, found: 0` and `array items are not unique`. Items are compared once
intrinsic functions are resolved. Several violations are counted where their paths meet, a list's
own ahead of its items'. `AWS::ECS::TaskDefinition` checks no list constraint, as described
[above](#ecs-task-definitions).

## Pre-deployment validation

`CreateStack`, `UpdateStack` and `CreateChangeSet` look for name conflicts
[before anything is provisioned](https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/validate-stack-deployments.html).
A stack operation that adds a resource under a name the account already uses is rolled back without touching a
resource, its `CREATE_FAILED` or `UPDATE_FAILED` event has the `DetailedStatus` `VALIDATION_FAILED`, and a change set
is `FAILED` and cannot be executed. `DescribeEvents` gives all conflicts at once, each as a `VALIDATION_ERROR` with the
resource, its type and the name. `DisableValidation` leaves the check out, but not for the nested stacks of the stack.

A name is compared when a literal, parameters, mappings and pseudo parameters give it. These types are looked up:

| Service | Types |
|---------|-------|
| Auto Scaling | `AutoScalingGroup`, `LaunchConfiguration` |
| CloudWatch | `Alarm`, `CompositeAlarm`, `Dashboard`, `MetricStream` |
| CloudWatch Logs | `LogGroup` |
| CodeBuild, CodePipeline | `Project`, `Pipeline` |
| CodeDeploy | `Application`, `DeploymentConfig`, `DeploymentGroup` |
| Cognito | `UserPoolGroup` |
| Config | `ConfigRule` |
| DynamoDB | `Table`, `GlobalTable` |
| EC2 | `KeyPair` |
| ECR | `Repository`, `RepositoryCreationTemplate`, `PullThroughCacheRule`, `PullTimeUpdateExclusion` |
| ECS, EKS | `Cluster`, and `CapacityProvider` of ECS |
| ElastiCache | `CacheCluster`, `ReplicationGroup`, `SubnetGroup`, `User`, `UserGroup` |
| EventBridge | `EventBus`, `ApiDestination`, `Connection`, `Archive` |
| EventBridge Scheduler | `Schedule`, `ScheduleGroup` |
| Firehose, Kinesis | `DeliveryStream`, `Stream` |
| IAM | `Role`, `User`, `Group`, `InstanceProfile`, `ServerCertificate` |
| IoT | `JobTemplate` |
| KMS | `Alias` |
| Lake Formation | `Tag` |
| Lambda | `Function`, `ResourcePolicy` |
| Rekognition | `Collection` |
| Resource Groups | `Group` |
| S3 | `Bucket` |
| SNS | `Topic` |
| Systems Manager | `Parameter`, `Document` |

A resource of another type, a name that only another resource, an export, another stack's output or a dynamic
reference gives, and an existing resource that is renamed are left to the resource's own create. It refuses a taken
name too, but after the resources before it were created. Either way the bucket, table, queue, topic, load balancer or
other resource that exists outside the stack is left as it is, since a create handler
[must not adopt the existing resource](https://docs.aws.amazon.com/cloudformation-cli/latest/userguide/contract-tests.html).
To bring it into a stack, use a resource import.

What an earlier update of the same resource made, and its rollback could not delete and skipped, is not somebody
else's: an `AWS::Events::Rule` or `AWS::Config::ConfigRule` that asks for its name again takes it back. For any
other type the name stays refused until the next successful update has deleted it.

An `AWS::Lambda::ResourcePolicy` over a target that has a policy is such a conflict. Where the check does not see it,
with `DisableValidation` or a `ResourceArn` from `Fn::GetAtt`, the new policy overwrites the one there, as on AWS.

Differences from AWS:

- With [IAM enforcement](iam.md) on, a conflict is reported only when the stack operation may create the resource.
  Otherwise the resource fails for the missing permission.
- Of the property validation, only the length of an `AWS::StepFunctions::Activity` name is checked. Any other wrong
  property fails its resource. The checks that only warn about a change set are left out.

## Lambda resource policies

`AWS::Lambda::ResourcePolicy` writes the whole resource-based policy of a function, version or alias
with Lambda's `PutResourcePolicy`, which Floci serves to CloudFormation only (see
[Lambda](lambda.md)). It overwrites the target's existing policy, `AWS::Lambda::Permission` grants
included, and a rollback puts that policy back, as does the delete of a failed create with `OnFailure`
set to `DELETE`. `DeleteStack` on a stack whose failed create was kept (`DisableRollback`, or `OnFailure`
set to `DO_NOTHING`) deletes the new policy, as on AWS. The document is checked as Lambda checks it, with
Lambda's error codes and messages.

An `AWS::Lambda::Permission` whose `SourceArn`, `SourceAccount`, `PrincipalOrgID`,
`FunctionUrlAuthType`, `EventSourceToken` or `InvokedViaFunctionUrl` is written but resolves to an
empty value, such as a `Ref` to an empty parameter, fails, so a grant is never saved without the
condition the template asks for. `AWS::NoValue` leaves the property out.

Deviations from AWS:

- An unsupported property such as `Tags` is ignored, and a `ResourceArn` outside the registry schema's
  pattern, such as an S3 ARN or a dotted name, fails when the resource is provisioned. AWS refuses
  it in property validation, even with `DisableValidation`.
- A short function name as `ResourceArn` fails the create, as on AWS, but the stack ends
  `ROLLBACK_COMPLETE`. AWS ends `ROLLBACK_FAILED`, since its rollback fails the same way.
- An alias ARN longer than 140 characters is refused with `ValidationException`, as Floci's other
  Lambda APIs refuse it. AWS accepts longer ones.
- A function policy with `Resource` set to `<function>:*` is refused. AWS accepts it. Floci keeps a
  function's statements in one list told apart by `Resource`, where the wildcard would also grant
  every alias and version.
- A document Lambda refuses leaves the target's existing policy in place. After a
  `Policy has syntax errors.` refusal, AWS leaves the target with no policy.
- Every `NotPrincipal` is refused with `Policy has syntax errors.`. AWS answers a number under
  `NotPrincipal` with `Syntax error at position (-1,-1)`.
- A function in another account or partition answers `ResourceNotFoundException`, as Floci's other
  Lambda APIs do. AWS answers `AccessDeniedException`, and `InvalidParameterValueException` for
  another partition.
- A missing alias or version answers AWS's error code with Floci's message.
- A principal that names an account that does not exist is accepted. AWS refuses it.
- The rollback of an in-place update puts back the policy as it was, a grant added outside the stack
  since included. AWS writes back the previous template's document, which drops that grant.
- `GetPolicy` reports `"Version": "2012-10-17"` and `"Id": "default"` whatever the document says.
  AWS returns the document's own `Version` and `Id`, and no `Id` when the document has none (see
  [Lambda](lambda.md)).

## Account-Aware Provisioning

Resources provisioned by `CreateStack` / `UpdateStack` land in the **caller's account** namespace
(determined from the request's access key — see [Multi-Account Isolation](../configuration/multi-account.md)).
Deleting the stack removes them from that same account.

Stacks, change sets, and **exports are scoped to the caller account**. `ListExports` returns only the
exports created by that account's stacks, and `Fn::ImportValue` resolves against the same account's
export table — so two accounts can each own an export with the same name without colliding, mirroring
how CloudFormation isolates exports per account and region. This is what lets a multi-account LZA
deployment reuse identical export names across its member accounts.

## Stack Output References (`Fn::GetStackOutput`)

`RoleARN` on `CreateStack`, `UpdateStack` or `CreateChangeSet` selects the stack's
CloudFormation execution role. An executed change set retains that role for later
operations; creating or deleting an unexecuted change set does not replace it.
`DeleteStack`, `ContinueUpdateRollback` and `RollbackStack` can select a replacement role.
`DescribeStacks` returns the associated `RoleARN`. Omitting it preserves the
existing role, including on `UsePreviousTemplate` updates.

With IAM enforcement enabled, the role must belong to the stack's account and
partition and trust CloudFormation. One that does not fails the request with
`ValidationError` "Role <arn> is invalid or cannot be assumed", as AWS's emulator refuses
it, before anything changes; Floci's log has the reason. So does an `AdministrationRoleARN`
of `CreateStackSet` or `UpdateStackSet`, which is assumed for the stack set. The ordinary request authorization filter
enforces `iam:PassRole` when a request supplies a role. Reusing the associated role
does not require passing it again. Before submitting asynchronous execution, Floci
captures the selected role or the API caller's identity and session restrictions.
Nested stack execution inherits that identity.

This authorization applies to stack-role selection and output reads. Of what the
stack does with its resources, [only a part](#permissions-for-a-stacks-resources) is
evaluated against the execution role. It is not full CloudFormation service-role IAM
enforcement.

The reads a template names and [managed passwords](#managed-passwords-under-iam-enforcement) are evaluated too, and
so is the S3 object an `AWS::Lambda::LayerVersion` is published from or an `AWS::Lambda::Function` takes new
code from, which needs what [`PublishLayerVersion`](lambda.md) and `CreateFunction` need, `kms:Decrypt` on the
key of an encrypted object included. With IAM enforcement enabled, a dynamic reference
(`{{resolve:secretsmanager:...}}`, `{{resolve:ssm:...}}` or `{{resolve:ssm-secure:...}}`) and the value
of a parameter of an SSM type (`AWS::SSM::Parameter::Value<...>`) are read as the stack's execution role,
or as the identity of the operation's caller when the stack has none, and a refusal fails the operation:
as `AccessDeniedException` for a dynamic reference, and as the `ValidationError` "Unable to fetch parameters"
for a parameter of an SSM type, as for any parameter the read cannot fetch. The read needs:

- `ssm:GetParameters` on the parameter, and `kms:Decrypt` on the key of a `SecureString` that is read
  decrypted (a `{{resolve:ssm:...}}` or `{{resolve:ssm-secure:...}}` reference, but not a parameter of an
  SSM type, which is read as stored);
- `secretsmanager:GetSecretValue` on a secret, and `kms:Decrypt` on its key. A `SecureString` that
  holds a Secrets Manager reference needs the same on that secret.

An identity whose signature was not verified is checked in the same way, not refused. A read that names no
identity at all is refused with "The request names no caller.", never made as the account's root. That
includes an operation started with no access key and no execution role. The default `test` key is read as the account's root, as request enforcement
lets it through unchecked, under the account's service control policies. With enforcement off nothing is
checked and the read is made as before.

An instance of a stack set with self-managed permissions reads and is deployed in its target account, as the
execution role of that account and not as the administrator who asked for the deployment. That is the role the stack
set names as its `ExecutionRoleName`, else `AWSCloudFormationStackSetExecutionRole`, and it needs the grants above on
the target account's resources. CloudFormation assumes it as the administration role of the stack set's own account,
the stack set's `AdministrationRoleARN`, else `AWSCloudFormationStackSetAdministrationRole`. So, as AWS's
[prerequisites](https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/stacksets-prereqs-self-managed.html)
ask:

- the administration role trusts `cloudformation.amazonaws.com`, and its policy allows `sts:AssumeRole` on the
  execution role;
- the execution role trusts the administrator account or the administration role.

Without that an instance is neither deployed nor updated: it is `OUTDATED` with detailed status `FAILED`, and its
`StatusReason` is AWS's, "Account <account> should have '<execution role>' role with trust relationship to Role
'<administration role>'." or "Account <account> should have '<administration role>' role with trust relationship to
CloudFormation service.". Its stack stays as it is, and is not deleted by `DeleteStackInstances` either, which leaves
the instance `INOPERABLE` with that reason unless `RetainStacks` is `true`. An operation started with no access key
reads as no one and is refused.

With service-managed permissions an instance acts as the `stacksets-exec-*` role StackSets makes in each target
account, which [has administrator permissions](https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/stacksets-concepts.html)
there, in an automatic deployment too. The service control policies of the account still apply. Floci does not list
that role in IAM.

Deleting an instance runs as the same role: a check made while its resources are removed is made against the
role's grants, not the administrator's.

Two reads are decided by the caller where AWS decides them by the execution role. A parameter read, or a
change set previewed, while the request is served is decided as the request's caller even when the stack has
an execution role.

`Fn::GetStackOutput` reads an output of another stack, which needs no `Export`. It is what the CDK
synthesizes for a weak cross-stack reference. The value is read when the consuming resource is created
or updated. Floci follows what CloudFormation does, measured against it, where that departs from the
intrinsic's reference page:

- `StackName` and `OutputName` are required; `Region` defaults to the consuming stack's Region, and
  `RoleArn` names a role in the account that owns the referenced stack. A key the function does not
  define is ignored.
- A parameter value may use any intrinsic function, including a `Ref` or `Fn::GetAtt` to a resource
  of the same stack, `Fn::ImportValue` and another `Fn::GetStackOutput`; it resolves like any property.
  A dynamic reference is not resolved there, one inside an `Fn::Sub` variable map included: the stack
  name reaches DescribeStacks as written and fails its name constraint (`1 validation error detected: Value '{{resolve:ssm:...}}' at 'stackName'
  failed to satisfy constraint: ...`), as on AWS.
- A referenced stack that does not exist fails the resource with DescribeStacks' `ValidationError`
  (`Stack with id X does not exist (Service: AmazonCloudFormation; ...)`), and an output that does not
  exist with `TemplateError: Fn::GetStackOutput references output O from stack S, but this output was
  not found. The output may have been deleted.` The reference never resolves to an empty string.
- A `Region` that is not a Region fails with `TemplateError: Region R in Fn::GetStackOutput is not a
  valid AWS region.`, and one of another partition with `InvalidClientTokenId`, as the call to it does.
- A `RoleArn` that is not an ARN fails with `TemplateError: Invalid RoleArn parameter X in
  Fn::GetStackOutput`. Any other ARN that is not an existing role (a user, a role of another
  partition, a role that does not exist) fails with STS's `AccessDenied`, naming the executing
  principal. The reader role must trust that principal, including exact `aws:PrincipalArn`
  conditions; trusting another role in the same account does not suffice. The shared IAM
  evaluators apply the caller's permissions, session policy, permissions boundary and SCPs to
  `sts:AssumeRole`. With IAM enforcement off, trust and permissions are not evaluated.
  After a successful assumption, the reader's policies must allow `cloudformation:DescribeStacks`
  on the referenced stack, or
  DescribeStacks' `AccessDenied` does (`User: arn:aws:sts::A:assumed-role/R/GetStackOutput is not
  authorized to perform: cloudformation:DescribeStacks on resource: ... because no identity-based
  policy allows the cloudformation:DescribeStacks action`).
  Without a reader `RoleArn`, DescribeStacks uses the operation's execution identity.
- Arguments that are not a map, or that lack `StackName` or `OutputName`, are refused when the stack
  operation is requested, with `ValidationError` `TemplateError: Fn::GetStackOutput requires a map of
  named parameters` or `GetStackOutput: StackName is required`, as on AWS.
- An output whose `Condition` is false is never read, so one naming a stack that does not exist
  leaves the operation complete; like any output whose condition is false, it is not listed.
- It resolves inside an `Fn::Sub` variable map, inside `Fn::Base64` and as a direct `Outputs` value,
  which the reference page lists as not supported yet. An output that cannot be read fails the
  operation once the resources exist, and the stack rolls back. Anywhere in `Conditions`, and inside
  `Fn::ImportValue`, the stack operation is refused when it is requested, with `ValidationError`,
  `AWS::Include` fragments included; in an output's `Export.Name` too, with `Template format error:
  Output O is malformed.  The Name field of Export must not depend on any resources, imported values,
  or Fn::GetAZs.` In a nested stack's template the same rules fail the child's resource with the
  same message when the child is created, and the parent rolls back.

## Template format

As on AWS, a body is read as YAML, of which JSON is a subset, so JSON with a trailing comma or
unquoted keys is still a template. A body that reads as neither is refused by `ValidateTemplate`,
`CreateStack`, `UpdateStack`, `CreateChangeSet` and `GetTemplateSummary`, before anything is
created, with `ValidationError` `Template format error: JSON not well-formed. (line L, column C)`
when it starts with `{` and ends with `}`, and `Template format error: YAML not well-formed. (line
L, column C)` otherwise, at the position where the parser stopped. A body that reads as a scalar or
a list is `Template format error: unsupported structure.`

When a resource's `Metadata` reads another resource through `Ref`, `Fn::GetAtt` or `Fn::Sub`,
Floci creates the referenced resource first and deletes the reader first. These reads count
when checking for a circular dependency. During creation or update, a read inside `Fn::If`
counts only when its branch is selected. During cleanup, Floci also considers the other
branch because a failed update can leave resources from an earlier deployment.

## Attribute types

`AWS::EC2::PrefixList` `Version` and `AWS::Lambda::NetworkConnector` `LatestVersion` remain numeric when used as
another resource's property.
Numeric attributes are rejected in string outputs and `Fn::Join`, `Fn::Sub`,
`Fn::Split`, and `Fn::Base64`, including selected `Fn::If` and `Fn::Select` values.
Literal numbers and Number-parameter references retain their existing string coercion.

## Null values

As on AWS, a template holding a `null` anywhere (JSON `null`, YAML `~` or a key with no value) is
refused when `ValidateTemplate`, `CreateStack`, `UpdateStack` or `CreateChangeSet` is requested,
before anything is created, with `ValidationError` `[<path>] 'null' values are not allowed in
templates`. The path names the first `null` in document order, as AWS's does: below a resource's
`Properties` it says `Type` where `Properties` would be (`[/Resources/Queue/Type/QueueName]`), a
`null` `Properties` is `[/Resources/Queue/Properties]`, list entries are numbered from 0, and an
intrinsic's arguments are part of the path (`[/Resources/Queue/Type/QueueName/Fn::Join/1/1]`).
A template that is null as a whole (`null`, `~`) is refused with `Template format error: At least
one Resources member must be defined.` `CreateStackSet` and `UpdateStackSet` refuse a template
holding a `null` before the stack set keeps it, with the same message followed by the service
exception's details, as on AWS.

## Properties and `AWS::NoValue`

A property, object member or list item given as `!Ref AWS::NoValue`, directly or as the branch an
`Fn::If` picks, is removed before the resource is provisioned, on create, update and change sets,
nested stacks and custom resources included, so it behaves as if the template left it out.

A resource type can accept a writable property from the registry schema and never read it. Those
properties are listed with the reason in `src/main/resources/cloudformation/writable-property-gaps.tsv`,
which Floci also reads to name them in a stack's events (see
[Properties Floci does not apply](#properties-floci-does-not-apply)).
`CfnSchemaCoverageTest` runs in CI against `src/test/resources/cloudformation/schema-surface.tsv`, the
read-only attributes and writable properties of each supported type's registry schema. It fails when a
writable property is neither read nor listed, and when a listed property has started to be read.
`make cfn-property-gaps-sync` adds and deletes those rows from the same scan. A new type needs a row in
`schema-surface.tsv`: `make cfn-schema-surface-sync` regenerates it from AWS's published schemas, and
`cfn-schema-drift.yml` compares it weekly.

On an update, an unchanged `AWS::EC2::Subnet` stored without `AvailabilityZoneId`
recovers that attribute from its existing EC2 subnet before resolving outputs and exports.
The read checks the physical subnet identity, region and account. Missing or mismatched
subnets fail the update without creating a replacement. Recovered metadata is persisted
only when the update commits; a failed update retains the previous stored attributes.
This does not migrate a subnet to another zone or support downgrading its stored attributes.

A property the previous template declared and the new template drops is cleared on `UpdateStack`,
goes back to its create default, or is kept, on the AppSync resources, the EC2 networking types
(`Subnet`, `InternetGateway`, `RouteTable`, `NatGateway`, `EIP`, `PrefixList`), an
`AWS::ApiGatewayV2::Stage`, `Route` and `Authorizer`, an `AWS::EC2::Instance`, an `AWS::ECS::Service`, an
`AWS::Lambda::Alias`, an `AWS::SecretsManager::Secret`, an `AWS::Cognito::UserPoolGroup`, an
`AWS::CloudTrail::Trail` and an `AWS::KMS::Key`. Kept: required members (`AuthenticationType`, `Type`, a function's
`DataSourceName`, a `Route`'s `RouteKey`, an authorizer's `Name` and `AuthorizerType`), a data source's
and a function's `Name`,
an API key's `Expires`, a GraphQL API's `ApiType` and `Visibility`, a UNIT resolver's `DataSourceName`,
a `NatGateway`'s `PrivateIpAddress`, a `PrefixList`'s `MaxEntries`, a `Stage`'s `StageName` and an
`Instance`'s `SecurityGroupIds` and `PrivateDnsNameOptions`. Dropping its `LaunchTemplate`, `NetworkInterfaces`,
`ImageId`, `KeyName` or `SubnetId` replaces the instance. A service's `TaskDefinition`,
`NetworkConfiguration`, `ServiceName`, `LaunchType`, `LoadBalancers`, `CapacityProviderStrategy`,
`ServiceRegistries`, `EnableExecuteCommand`, `EnableECSManagedTags`, `PropagateTags` and
`HealthCheckGracePeriodSeconds` are kept, and so is its `DesiredCount`: an update that leaves it out does not send it,
so the stored count stays, while a new service without one starts at 1. A service's dropped
`DeploymentConfiguration` is cleared, and dropped `Tags` lose only the keys the stack wrote. An empty
`CapacityProviderStrategy` or `ServiceRegistries` in the
template clears it; a failed stabilisation puts the prior values back, and a deployment configuration
the service did not have goes back to none. A `Stage`'s dropped `StageVariables` become empty and
its dropped `Tags` are removed. Its dropped `AccessLogSettings`, `ClientCertificateId`, `DefaultRouteSettings`,
`DeploymentId`, `Description` and `RouteSettings` are kept: AWS does not document what a drop does. So are
a `Route`'s dropped `ApiKeyRequired`, `ModelSelectionExpression`, `OperationName`, `RequestModels`,
`RequestParameters` and `RouteResponseSelectionExpression`. A `Route`'s dropped `Target` and `AuthorizerId`, and an `Authorizer`'s dropped `AuthorizerUri`,
`AuthorizerPayloadFormatVersion`, `JwtConfiguration`, `AuthorizerResultTtlInSeconds` and
`EnableSimpleResponses`, read back absent, as on a create without them. A dropped `AuthorizerId` is kept
while the route's authorization type stays `JWT` or `CUSTOM`. An authorizer keeps its
`JwtConfiguration` while its type is `JWT`, and its `AuthorizerUri` while its type is `REQUEST`.
An HTTP API `REQUEST` authorizer also keeps `AuthorizerPayloadFormatVersion`. These required settings
are retained after `AWS::NoValue` removes them from the template; optional settings still clear, and
settings no longer required after an authorizer type change clear as usual. An `Instance`'s dropped `UserData` is
cleared: a running instance is stopped for the rewrite and started again, and a stopped one stays stopped.
An `Alias`'s, a `Secret`'s and a `UserPoolGroup`'s dropped `Description` and a `Trail`'s dropped
`S3KeyPrefix` are cleared. A dropped `RoutingConfig` removes the alias weights. A key's dropped `Description` is cleared, its dropped `Enabled` enables it and its dropped
`EnableKeyRotation` turns rotation off; its dropped `RotationPeriodInDays` goes back to 365 days; a dropped
`KeyPolicy` restores the account default. The other members of
those five types are kept or create-only when dropped, as the drop policy table lists them, except a
`Secret`'s `Tags`, which every update drives to the template.
An `AWS::Lambda::EventSourceMapping`'s dropped `BatchSize` goes back to the default of its source (10 for an SQS
queue, 100 for the others), its dropped `Enabled` enables the mapping, its dropped `ParallelizationFactor`
goes back to 1 and its dropped `TumblingWindowInSeconds` to 0. Its dropped `ProvisionedPollerConfig` ends
provisioned mode, its dropped `LoggingConfig` is removed and its dropped `KmsKeyArn` leaves its
`FilterCriteria` without a key. A dropped `AmazonManagedKafkaEventSourceConfig` or
`SelfManagedKafkaEventSourceConfig`, or its dropped `SchemaRegistryConfig`, removes the schema registry; the consumer
group and the consumption mode stay, as Lambda cannot change them. A dropped `DocumentDBEventSourceConfig` removes the
database and collection names and sets `FullDocument` to `Default`. A changed `Queues` is applied in place, and a
dropped one stays. The
brokers of a self-managed Kafka cluster may be given as `KafkaBootstrapServers`, the template's name for them, or as
the API's `KAFKA_BOOTSTRAP_SERVERS`. An `AWS::Lambda::Url`'s dropped `InvokeMode` goes back to `BUFFERED`.
An update that drops a `PrefixList`'s `AddressFamily` or `PrefixListName`, or a `Route`'s or
`Authorizer`'s `ApiId`, fails. Create-only members are not cleared either.
A property the stack never declared keeps the value set outside it, with these exceptions, which every
update drives to the template: a GraphQL API's `Tags` and `EnvironmentVariables`, a Secret's `Tags`, a
Lambda alias's `RoutingConfig`, a `Route`'s `AuthorizationScopes` and an `Authorizer`'s
`IdentitySource`. The table says so on those rows. The three `NatGateway` `Secondary*` properties count as one
address set: when the new or the previous template declares any of them, an update brings all three
to the template.

`src/test/resources/cloudformation/drop-policy.tsv` lists what a drop does to each property, and
`CfnSchemaCoverageTest` keeps the list complete. Other services follow
[#6606](https://github.com/floci-io/floci/issues/6606).

A type whose provisioner arm does not read the engine's property changes (`ctx.changes`) needs a row
with a reason in `src/test/resources/cloudformation/change-exempt.tsv`, and `CfnSchemaCoverageTest`
fails without it. A type that moves onto the changes must delete its row.

When a later resource fails the update, the rollback puts each AppSync API, data source, function, resolver and API key that the update changed in
place back to the members it had, including the ones the update cleared. An API that had no
`AdditionalAuthenticationProviders` gets an empty list back, and an API key's `Expires` is sent again
only when the update changed it, so one now less than a day away fails the rollback and the key stays as the update left it. A `GraphQLSchema`
and a replaced AppSync resource (a changed `ApiId`, name, `TypeName` or `FieldName`) are not rolled back
and end the stack in `UPDATE_ROLLBACK_FAILED`.

On the EC2 networking types (`Subnet`, `InternetGateway`, `RouteTable`, `NatGateway`, `EIP`, `PrefixList`),
a `Tags` property the previous template declared and the new one drops is cleared on `UpdateStack`, and
`Subnet`'s `MapPublicIpOnLaunch` goes back to `false`. A resource whose templates never declared `Tags` keeps the ones set outside the stack. Other services follow
[#6606](https://github.com/floci-io/floci/issues/6606).

## EC2 DHCP options

`AWS::EC2::DHCPOptions` creates an EC2 options set. `Ref` and `Fn::GetAtt DhcpOptionsId`
return that set's actual ID. Domain names, DNS and NTP servers, NetBIOS settings and IPv6 lease
times are resolved through the template engine; changing them replaces the set. Tag changes
update it in place.

`AWS::EC2::VPCDHCPOptionsAssociation` applies the set to the selected VPC. Updates rebind the VPC
before old options are retired, and failed updates restore the previous binding and tags.
Deleting an association removes its binding only if the VPC still uses those options, preserving
a newer association made outside the stack. These are EC2 API lifecycle guarantees; this
provisioner does not add a DHCP packet server.

## Template URLs

A `TemplateURL` names an object in Floci's S3, virtual-hosted or path-style. As on AWS, one whose
bucket or object does not exist is refused by `ValidateTemplate`, `CreateStack` and
`GetTemplateSummary` alike, with `ValidationError` `S3 error: The specified bucket does not exist`
or `S3 object does not exist. Bucket: <bucket>, Key: <key>. Error: NoSuchKey`. AWS also refuses a
URL that is not an S3 one (`TemplateURL must be a supported URL.`); Floci reads any host as S3, so
the URL can name Floci by whatever host reaches it.

With IAM enforcement on, a `TemplateURL` or `StackPolicyURL` is read for the caller of the request, and the
`TemplateURL` of an `AWS::CloudFormation::Stack` or `AWS::CloudFormation::StackSet` for who runs the stack operation:
its service role, or else its caller. It needs
the [permissions of a document in S3](#permissions-for-a-stacks-resources); without them the request fails with
`ValidationError` `S3 error: Access Denied`. A presigned URL is read the same way: Floci takes only the bucket and key
from it, so it does not lend its signer's permissions.

## Template shape

`ValidateTemplate`, `GetTemplateSummary`, `CreateStack`, `UpdateStack`, `CreateChangeSet`, `CreateStackSet`,
`UpdateStackSet` and a nested stack's resource refuse a template of another shape than AWS takes, with
`ValidationError` and AWS's text, before anything is created or changed:

- a [section](https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/template-anatomy.html) or a resource
  attribute that there is not, no resource, a resource without a `Type`, an output without a `Value`, a logical name
  with other characters than letters and digits;
- more than 500 resources, or more than 200 parameters, mappings, attributes of a mapping's key or outputs, and a
  `Description` of more than 1,024 characters
  ([quotas](https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/cloudformation-limits.html));
- a parameter type, a `DeletionPolicy` or an `UpdateReplacePolicy` that there is not;
- an intrinsic function with other arguments than it takes, such as `Fn::Cidr` with two;
- a `Condition` that the template does not define, a condition that refers to a resource, and an export or import
  whose name depends on one.

What `ValidateTemplate` leaves to the operation that deploys is refused there: a condition that is no comparison or
combination of conditions, conditions that read each other, an `Fn::If` by an undefined condition, and an export name
that is given twice, is longer than 256 characters or has other characters than letters, digits, colons and hyphens.

Of a template with a macro, such as a SAM template, only the format version, the description and the parameters are
checked this way. A template that a stack or a stack set has already stays usable: an update that gives
`UsePreviousTemplate` or the same template, a rollback, a new instance of the stack set and `GetTemplateSummary` do not
check it again. Known differences: `Unrecognized resource types` is not
reported by these checks, and `Fn::FindInMap` takes a `DefaultValue` without `AWS::LanguageExtensions`.

## Template Parameters

Parameters passed to `CreateStack` / `UpdateStack` (and echoed back by `DescribeStacks`) are resolved
before provisioning:

- **`String`, `Number`, `CommaDelimitedList`, and `List<...>`** parameter types are accepted and
  substituted into resource properties via `Ref`. Where a property takes a list (a Lambda function's
  `Layers` or `Architectures`, a layer's `CompatibleRuntimes` or `CompatibleArchitectures`, a queue
  policy's `Queues`), a `Ref` to a `CommaDelimitedList`, `List<...>` or SSM list parameter is a list,
  and a literal string, a `Ref` to a `String` or `Number` parameter, `Fn::Select`, `Fn::Join`,
  `Fn::Sub`, `Fn::Base64`, a pseudo-parameter but `AWS::NotificationARNs`, and an `Fn::If` choosing one
  of these are refused as a string:
  `Property [Architectures] expected type: JSONArray, found: String`.
- **`AWS::SSM::Parameter::Value<String>`-typed parameters** are resolved at deploy time: the value the
  caller supplies is treated as an SSM parameter *name*, and floci substitutes the current value of
  that SSM parameter into the template. This is the pattern CDK uses to pull bootstrap values (image
  tags, bucket names) from Parameter Store.
- **`AWS::SSM::Parameter::Value<List<String>>`, `<CommaDelimitedList>` and `<List<...>>`** parameters
  are read the same way, and a `Ref` to one is the stored list, each member trimmed: a `StringList` of
  `a.example, b.example` is `["a.example", "b.example"]`. A missing parameter fails the stack with
  `Unable to fetch parameters [...] from parameter store for this account`. Known differences: AWS
  refuses a `String` parameter read as a list form, and a `StringList` read as `Value<String>`
  (`Types for SSM parameters [...] defined in CFN template and SSM are incompatible`), and checks
  that each member of an AWS-specific list form exists; floci does neither.
- `AWS::SSM::Parameter::Name` and the other `AWS::SSM::Parameter::Value<...>` typed parameters are
  **not yet** resolved — they are passed through as their literal input.
- **A declared parameter needs a value.** One that the request gives no value and the template no
  `Default` fails `CreateStack`, `UpdateStack` and `CreateChangeSet` with `ValidationError`
  `Parameters: [Env] must have values`, naming each such parameter, before anything changes. An
  empty value counts as a value. An update does not carry values over: set `UsePreviousValue` to
  keep the deployed one. `UsePreviousValue` on a parameter that has no deployed value passes none.
  The values are checked before the template's dependency checks (a cycle, an unresolved
  dependency, a malformed condition), which read them, so a template with a cycle and a missing
  value gets this error. A request for a stack that does not exist, cannot be updated, or already
  exists gets that stack error instead of this one; a dependency error still comes before the
  stack error. The same check
  refuses `CreateStackSet` and `UpdateStackSet`, and fails a nested stack's resource whose
  `Parameters` leave a child parameter without a value. A parameter that an `AWS::Include` defines
  is not checked, nor is any parameter in a section that carries an `AWS::Include` of its own.
- **A value must be one its parameter takes.** `CreateStack`, `UpdateStack`, `CreateChangeSet` and a
  nested stack's resource are refused with `ValidationError` before anything changes when a value

    - belongs to no parameter of the template: `Parameters: [Env] do not exist in the template`;
    - of a `Number` or `List<Number>` is no number;
    - is not one of the `AllowedValues`, does not match the `AllowedPattern` as a whole, or is outside
      `MinLength`, `MaxLength`, `MinValue` or `MaxValue`;
    - has more than 4,096 characters.

  The error is the parameter's `ConstraintDescription` where it has one:
  `Parameter Env failed to satisfy constraint: Env is prod or dev.` Each member of a list is checked, and of an
  `AWS::SSM::Parameter::Value<...>` parameter the name of the SSM parameter, not its value. A `Default` is checked
  too, by `ValidateTemplate` as well. In YAML an allowed value without quotes can be a number or a boolean, so
  `AllowedValues: [1.29, 1.30]` takes `1.30` and `1.3`, and `[yes, no]` takes `yes` and `true`. A `Default` without
  quotes, or a value a parent template gives its nested stack so, is taken for an allowed value that reads the same,
  and is not held against `AllowedPattern`, `MinLength` and `MaxLength`: the `Default` `000000000000` is `0` once it is
  read. A value that a stack has already is not refused again at its next update for what its deployed template
  refuses too: an earlier version of Floci may have taken it. A constraint that is new in the template is checked. A
  rollback puts a nested stack back without this check. Known differences: that the resources of an AWS-specific type
  such as `AWS::EC2::Subnet::Id` exist is not checked, and `CreateStackSet` takes a refused value, which then fails
  each of its instances. Such an instance counts for `FailureToleranceCount` as any other that fails.
- **A parameter declared with [`NoEcho`](https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/parameters-section-structure.html)**
  has the value `****` in `DescribeStacks` and `DescribeStackSet`; its resources and `UsePreviousValue` get the
  real one. As on AWS, `Outputs` and `Metadata` that refer to it are not masked.

The `AWS::SSM::Parameter` **resource** type exposes `Value`, `Type`, `Name`, and `Arn` attributes through
`Ref` / `Fn::GetAtt` so downstream resources can consume a parameter the same stack creates.
`Tags` are applied when the parameter is created. On `UpdateStack` the template's tags are applied and
only the keys the previous template set and the new one drops are removed, so a tag added outside the
template is kept, as in AWS.

## AWS::Include (`Fn::Transform`)

`Fn::Transform` with `Name: AWS::Include` splices the YAML/JSON snippet at `Parameters.Location`
into its enclosing mapping before any other intrinsic resolves, on both `CreateStack`/`UpdateStack`
and the `CreateChangeSet` preview. `Location` must be an `s3://bucket/key` URI: the template
CloudFormation itself receives always carries one, because `aws cloudformation package` rewrites
every local path before a stack ever sees it. A `Location` that is not `s3://` fails the stack with
a `ValidationError` naming it, rather than silently dropping the include. A `Location` that is a
well-formed `s3://` URI but cannot be read (the bucket or key does not exist) fails the stack with
the underlying S3 error naming it, for example `NoSuchKey` at HTTP 404, instead of a
`ValidationError`, since that error is what S3 itself already reports and floci has no more specific
answer to give. With IAM enforcement on, a snippet that the caller of the request
[may not read](#permissions-for-a-stacks-resources) fails it with `AccessDenied`.

`CreateChangeSet` stores the expanded snippet with the change set. `DescribeChangeSet` and
`ExecuteChangeSet` use that copy even if the S3 object is overwritten or deleted. Create a new
change set to pick up an edited snippet. With `UsePreviousTemplate`, Floci reads the snippet
from S3 when it creates the new change set from the stack's original template. If Floci cannot
read the snippet at creation, the change set reports `FAILED` and gives the reason in `StatusReason`.

A snippet may not itself use `AWS::Include`; nesting is rejected rather than expanded or looped.
`Location` is a plain string, or a `Ref` or `Fn::Sub` that the parameters and pseudo parameters of the
request resolve. Any other intrinsic function in its place, or a name that none of them has, is
refused with a `ValidationError` that quotes it.

One known deviation from AWS: the snippet is parsed with floci's CloudFormation-aware YAML parser, so
it accepts CloudFormation YAML short tags (`!Ref`, `!Sub`, ...) where AWS's own `AWS::Include`
documentation says a snippet does not.

`CAPABILITY_AUTO_EXPAND` is not another. floci requires no capability for a template that
declares `AWS::Include`, and neither does AWS on the change-set path: a `CreateChangeSet` carrying
an embedded `Fn::Transform`/`AWS::Include` was accepted against a real account with
`CAPABILITY_IAM` alone. The `CreateStack` path was not measured.

`GetTemplateSummary` does not expand the include: it reports `AWS::Include` in the template's
`Transform`/`DeclaredTransforms` and neither fetches nor validates the snippet, matching AWS.
`GetTemplate` accepts `TemplateStage` (`Original`, the default, or `Processed`) and validates it
against that enum, rejecting anything else with a `ValidationError` naming the value, matching AWS.
`Original` returns the template exactly as submitted, `Fn::Transform` node and all. `Processed`
returns the merged and SAM-expanded tree, the same one a `CreateChangeSet` preview diffs against.
With `ChangeSetName` (a name with `StackName`, or the change set's ARN alone) it returns that change
set's template instead of the stack's: `Original` is the body the change set was created from and
`Processed` the one its execution deploys, recorded when the change set is created, so a later change
to an included S3 snippet or an SSM parameter does not alter it. A change set that failed to create
offers only `Original`.

`ChangeSetName` selects the change set's submitted template, including before its first execution
or while an update is waiting to execute. A full change-set ARN works without `StackName`; a short
name requires its stack. The ARN's complete identity, account and Region must match.

Change sets retain the processed template from creation. Preview, `GetTemplate` and execution use
that snapshot, so changing an included S3 object does not change an already-created change set.
Both a stack name and a change-set ARN authorize `cloudformation:GetTemplate` against the selected
stack's complete ARN, so stack-scoped grants and explicit denies apply to either selector.
`StagesAvailable` includes `Processed` only when processing produced a template. A failed transform
still exposes `Original`. Older persisted change sets that have no processed snapshot expose only
`Original`; a `Processed` request fails explicitly instead of rebuilding history from current S3 data.

floci expands neither `AWS::LanguageExtensions`, nor a third-party macro, nor the top-level
`Transform: {Name: AWS::Include, Parameters: {Location: ...}}` form. A template carrying only one of
those three keeps `Processed` equal to `Original`, byte for byte.

`Processed` differs from `Original` when an embedded `Fn::Transform` merges a snippet or a SAM
transform expands the template. `SamTransformProcessor` removes the whole `Transform` section,
so a macro declared alongside SAM is also absent from `Processed`.

Real AWS's answer for these shapes is unmeasured, co-declared with SAM or not. For stacks,
`StagesAvailable` lists both stages; change sets advertise only the stages they retained.

## Resource dependencies

Each name in `DependsOn`, whether supplied as a string or in a list, must identify
a resource in the template after its transforms run. An undefined name raises
`ValidationError` even when an update changes only `DependsOn` in a SAM template or
an `AWS::Include` snippet. A parameter with the same name does not satisfy the dependency.
When an update removes two resources, Floci uses their dependencies in the previous template
to delete the dependent resource first. This also applies when an earlier update added the
dependency between two existing resources.
[CloudFormation DependsOn attribute](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-attribute-dependson.html)

## Depending on a SAM REST API stage

A base path mapping can set its `Stage` property to `!Ref MyApi.Stage` for an
explicit `AWS::Serverless::Api` named `MyApi`. This returns the stage name and
lets CloudFormation create the stage before the mapping. `!Ref MyApi.Deployment`
returns the id of the deployment SAM generates for `MyApi`, so another
`AWS::ApiGateway::Stage` can be created on it. A function with an `AutoPublishAlias` has the names `MyFunction.Alias`
and `MyFunction.Version`, and the alias `live` also has the name `MyFunctionAliaslive`. `Fn::GetAtt` and `Fn::Sub`
take these names too, as in `!GetAtt MyFunction.Version.Version` or `${MyApi.Stage}`.
[Referencing generated resources](https://docs.aws.amazon.com/serverless-application-model/latest/developerguide/sam-specification-generated-resources.html)

For an `AWS::Serverless::Api` with an alphanumeric literal `StageName`, use
`<ApiLogicalId><StageName>Stage` in `DependsOn`. For example, a base path mapping
with `DependsOn: MyApiGammaStage` waits for the `Gamma` stage of `MyApi`.
Floci resolves this dependency to `MyApiStage`, the logical ID in its processed
template. A resource declared under that name in the input template takes precedence.
If two APIs generate the same SAM stage logical ID and the input template declares no
resource under that ID, using it in `DependsOn` returns `ValidationError`.
[AWS SAM generated resources](https://docs.aws.amazon.com/serverless-application-model/latest/developerguide/sam-specification-generated-resources-api.html)

## SAM REST API settings

`AWS::Serverless::Api` expands into an `AWS::ApiGateway::RestApi` with a deployment and a stage. The
[settings of the API](https://docs.aws.amazon.com/serverless-application-model/latest/developerguide/sam-resource-api.html)
apply as follows:

- `ApiKeySourceType`, `BinaryMediaTypes`, `DisableExecuteApiEndpoint`, `EndpointAccessMode`, `FailOnWarnings`,
  `MinimumCompressionSize`, `Mode`, `Policy` and `SecurityPolicy` go to the API. `DisableExecuteApiEndpoint` next to a
  `DefinitionUri` fails the template, as in SAM.
- `EndpointConfiguration` takes the endpoint type alone or with `VPCEndpointIds` and `IpAddressType`.
- `Tags` go to the stage, and with `PropagateTags: true` to the API as well.
- The deployment and the stage have the `Condition`, `DeletionPolicy` and `UpdateReplacePolicy` of the API.
- [`Cors`](https://docs.aws.amazon.com/serverless-application-model/latest/developerguide/sam-property-api-corsconfiguration.html)
  adds an `OPTIONS` operation with a mock integration to every path without one. A `DefaultAuthorizer` guards it too,
  unless `Auth.AddDefaultAuthorizerToCorsPreflight` is `false`.
- `GatewayResponses` and `Models` go to the definition. As in SAM, the name of a model is written in lower case.
- [`Domain`](https://docs.aws.amazon.com/serverless-application-model/latest/developerguide/sam-property-api-domainconfiguration.html)
  adds the custom domain name with a mapping for each `BasePath`, and with `Route53` its alias records. A base path
  keeps only its letters and digits unless `NormalizeBasePath` is `false`. `!Ref <ApiLogicalId>.DomainName` stands for
  the domain name. The endpoint type `PRIVATE` fails the template.

An [`Api` event](https://docs.aws.amazon.com/serverless-application-model/latest/developerguide/sam-property-function-api.html)
that names the API in `RestApiId` gives API Gateway the permission to call the function for its method and path. The
operation comes from the events for an API without a definition. With `MergeDefinitions: true` the events are merged
into the `DefinitionBody`, and take precedence over it. Any other definition has to contain the operation itself.

`Api` events without a `RestApiId` share the API `ServerlessRestApi`, which has the stage `Prod` and the settings in
`Globals.Api`. It has a condition when all of its functions have one, and the tags of functions with
`PropagateTags: true`. Two events for one operation fail the template, as in SAM.

- `RequestParameters`, `ResponseTransferMode` and `TimeoutInMillis` of the event apply to its operation.
- [`RequestModel`](https://docs.aws.amazon.com/serverless-application-model/latest/developerguide/sam-property-function-requestmodel.html)
  names one of the API's `Models`, and has API Gateway validate the body and the parameters of a request when it says so.
- The event's [`Auth`](https://docs.aws.amazon.com/serverless-application-model/latest/developerguide/sam-property-function-apifunctionauth.html)
  takes the `Authorizer` `AWS_IAM`, one of the API's `Authorizers`, or `NONE` to leave the default of the API out,
  `AuthorizationScopes` in place of those of the authorizer, `ApiKeyRequired` and `ResourcePolicy`. For an operation of
  the `DefinitionBody` it needs `OverrideApiAuth: true`.
- With `AWS_IAM` the function is called with the caller's credentials, or with those of the `InvokeRole` of the event or
  the API.

## SAM HTTP API CORS

The `CorsConfiguration` of an `AWS::Serverless::HttpApi`, on the resource or in `Globals.HttpApi`, sets the
API's CORS configuration, which answers preflights and adds the CORS headers to responses
([API Gateway](api-gateway.md)). `true` allows every origin. The object form takes `AllowOrigins`,
`AllowMethods`, `AllowHeaders`, `ExposeHeaders`, `MaxAge` and `AllowCredentials`, with intrinsic functions
as values. As in SAM, a property set here wins over the same one in the `x-amazon-apigateway-cors` of the
`DefinitionBody`, and only a literal `AllowCredentials: true` turns credentials on.

Floci refuses what SAM refuses: `CorsConfiguration` with `DefinitionUri` or with a `DefinitionBody` that is
not OpenAPI 3, an unknown property, and `AllowCredentials: true` with `AllowOrigins: ['*']`.
[AWS SAM HttpApiCorsConfiguration](https://docs.aws.amazon.com/serverless-application-model/latest/developerguide/sam-property-httpapi-httpapicorsconfiguration.html)

Three differences remain:

- The processed template carries the configuration in the API's `CorsConfiguration`, where SAM writes
  `x-amazon-apigateway-cors` into the `Body`.
- An intrinsic function as the whole value of `AllowOrigins` sets the origins. SAM puts it in place of the
  whole configuration and drops the other properties, so list the origins and use the function in the list.
- A string is the one allowed origin, as the page of
  [`AWS::Serverless::HttpApi`](https://docs.aws.amazon.com/serverless-application-model/latest/developerguide/sam-resource-httpapi.html)
  describes it. SAM's translator refuses a string.

## Explicit SAM REST API authentication

[`AWS::Serverless::Api.Auth`](https://docs.aws.amazon.com/serverless-application-model/latest/developerguide/sam-property-api-apiauth.html)
supports `Authorizers`, `DefaultAuthorizer` and the boolean
`ApiKeyRequired` with an inline Swagger 2.0 or OpenAPI 3.0 `DefinitionBody`. The transform
adds the corresponding security schemes and operation requirements. API Gateway imports
these as `authorizationType: AWS_IAM` and `apiKeyRequired: true`: invocation requires both
a valid SigV4 signature and an enabled API key associated with the invoked stage when both
controls are selected. Existing operation requirements are preserved. When a default applies
to OpenAPI 3, SAM replaces the entire `components.securitySchemes` map with its
`securityDefinitions` plus generated defaults, then removes `securityDefinitions`. Inline
schemes absent from that map are dropped, including schemes without an authorizer. Other
components are preserved. Swagger 2 keeps its custom schemes. Defaults are selected by the SAM names
`AWS_IAM` and `api_key`; an existing scheme with another name does not suppress either default.
An operation that names `AWS_IAM` or one of the `Authorizers` itself does not get the `DefaultAuthorizer` too.
When a dropped scheme is the only authorizer of an operation, the template is rejected, also when the operation still
needs an API key, and so is one where a nested `Fn::If` or an intrinsic function in `security` hides that.
As in SAM, the defaults are added to each operation's own `security`, inside each branch of
an `Fn::If` written around a path or an operation, skipping an `AWS::NoValue` branch. A
nested `Fn::If` around an operation is left as written, without the defaults, as SAM leaves
it.
Root-level `security` stays in the document as written and is not copied into operations,
and an `Auth` that selects no default, such as `ApiKeyRequired: false` alone, leaves the
operation requirements unchanged. For inline OpenAPI 3 documents, non-empty
`securityDefinitions` replace `components.securitySchemes` and are removed even when
`Auth` is absent, empty, or selects no default. Empty or absent definitions do not replace
existing schemes. Swagger documents retain their definitions. floci's REST importer still applies root-level `security` to an
operation that has none of its own, which API Gateway does not. As in SAM, any non-empty
`Auth`, even one that selects no default, needs a Swagger or OpenAPI 3 `DefinitionBody`
whose `paths` entries, and the branches of an `Fn::If` around one, are objects, so a body or
a `paths` map written as an `Fn::If` is rejected.

`Auth.Authorizers` takes
[Amazon Cognito](https://docs.aws.amazon.com/serverless-application-model/latest/developerguide/sam-property-api-cognitoauthorizer.html),
[Lambda `TOKEN`](https://docs.aws.amazon.com/serverless-application-model/latest/developerguide/sam-property-api-lambdatokenauthorizer.html)
and
[Lambda `REQUEST`](https://docs.aws.amazon.com/serverless-application-model/latest/developerguide/sam-property-api-lambdarequestauthorizer.html)
authorizers. Each becomes a security scheme and, on import, an authorizer of the API. API Gateway is permitted to call
the function of a Lambda authorizer unless `DisableFunctionDefaultPermissions` is `true`. A property that the
authorizer's type does not have fails the template. As in SAM, `ReauthorizeEvery` has no effect on a Cognito
authorizer. `AddDefaultAuthorizerToCorsPreflight: false` and `AddApiKeyRequiredToCorsPreflight: false` leave `OPTIONS`
operations without the default authorizer and API key.

[`Auth.ResourcePolicy`](https://docs.aws.amazon.com/serverless-application-model/latest/developerguide/sam-property-api-resourcepolicystatement.html)
supports all its lists and `CustomStatements`. Account lists become `Allow` or `Deny` statements in
`x-amazon-apigateway-policy`, scoped to the declared stage, paths, and methods. The IP, VPC and VPC endpoint lists
allow everyone and deny a call from a source that a `...Blacklist` names or a `...Whitelist` does not. No call reaches
an API through a VPC endpoint in Floci, so `SourceVpcWhitelist` refuses every call and `SourceVpcBlacklist` none.
Account and stage references remain intrinsic values until CloudFormation resolves them.
`ANY` methods and path parameters become policy wildcards. Existing inline policy
statements are preserved, including explicit denials; custom statements are appended
without duplicates. The existing API Gateway resource-policy evaluator enforces the
result, alongside any selected IAM or API-key requirements.

`Auth.UsagePlan` creates a
[usage plan](https://docs.aws.amazon.com/serverless-application-model/latest/developerguide/sam-property-api-apiusageplan.html)
with an API key for the stage: with `PER_API` one named `<api-logical-id>UsagePlan` for this API, with `SHARED` one
named `ServerlessUsagePlan` for all APIs that say so. When several of these set the same property, the last one in the
template applies. `<api-logical-id>.UsagePlan`, `.ApiKey` and `.UsagePlanKey` refer to these resources.

Other resource-policy properties and external definitions are rejected. A resource-policy
merge also rejects a whole `DefinitionBody` or inline policy supplied as an intrinsic
function, because generated sibling statements would otherwise be discarded during
CloudFormation resolution. Intrinsics inside account lists and statements are preserved. A parameter that holds a
list is given as the list, not as an item of one: a list inside a list fails the stack.
When a default applies, the transform also rejects unresolved or malformed security requirements, method
override markers, a nested `Fn::If` around a path item, a body or security
scheme map written as an intrinsic function, an `AWS_IAM` or `api_key` scheme that contains
one, and a body that declares both `swagger` and `openapi`. Existing
custom schemes retained by the transform remain subject to API Gateway's importer and
invocation support; preserving them does not implement another authentication protocol. The
importer rejects multiple authorizer or IAM requirements, including a defined custom authorizer alongside the
generated IAM default, with `BadRequestException`. API-key requirements can accompany
one authorizer or IAM requirement. The transform
preserves integration credentials, Lambda permissions and inline resource policies.
Preserving a policy does not enforce it: API Gateway's documented IAM identity-policy and
resource-policy evaluation limitation still applies. This support does not establish
`execute-api:Invoke` authorization-policy fidelity.

## SAM HTTP APIs

`AWS::Serverless::HttpApi` expands into an `AWS::ApiGatewayV2::Api` with its stage. An `HttpApi` event of a
function that names the API in `ApiId` becomes a route, or is merged into the operation of the `DefinitionBody`
with the same path and method. Events without an `ApiId` share the API
[`ServerlessHttpApi`](https://docs.aws.amazon.com/serverless-application-model/latest/developerguide/sam-property-function-httpapi.html),
which is added to the template with the settings of `Globals.HttpApi`. An `ApiId` that names no
`AWS::Serverless::HttpApi` of the template fails it. So does an event with an unknown
[`Type`](https://docs.aws.amazon.com/serverless-application-model/latest/developerguide/sam-property-function-eventsource.html),
an `HttpApi` or `Api` event with a property SAM does not know, and an event or its `Properties` written as an
intrinsic function.

An event's route asks for the authorizer its
[`Auth`](https://docs.aws.amazon.com/serverless-application-model/latest/developerguide/sam-property-function-httpapifunctionauth.html)
names, or else for the API's `DefaultAuthorizer`:

- `Auth.Authorizers` takes OAuth 2.0 (JWT) and Lambda authorizers. With `EnableIamAuthorizer: true`, `AWS_IAM` asks for a
  signed request. `NONE` leaves the default authorizer out.
- `AuthorizationScopes` of the event replace those of the authorizer. With a Lambda authorizer, which does not check
  scopes, they fail the template.
- The default also applies to every operation of the `DefinitionBody` that has an integration and no `security` of its
  own. As in SAM, it does not apply to `OPTIONS`.
- An event merged into an operation or path written as `Fn::If` guards each of its forms. Other functions, and an
  `Fn::If` inside another, fail the template there. So does `NONE` on an operation that another event does not open.
- An authorizer that is not defined, `AWS_IAM` without `EnableIamAuthorizer`, and an `Auth` on an API with a
  `DefinitionUri` fail the template, as in SAM.
- A Lambda authorizer needs a permission on its function. `EnableFunctionDefaultPermissions: true` adds it.

The other [settings of the API](https://docs.aws.amazon.com/serverless-application-model/latest/developerguide/sam-resource-httpapi.html)
apply as well:

- `StageName` (`$default` without one), `StageVariables`, `AccessLogSettings`, `DefaultRouteSettings` and `RouteSettings`
  go to the stage. The `RouteSettings` of an event take precedence over those of the API for its route.
- `CorsConfiguration` is described under [SAM HTTP API CORS](#sam-http-api-cors). `Tags` and
  `DisableExecuteApiEndpoint` fail the template next to a `DefinitionUri`.
- An event sets the `TimeoutInMillis` and `PayloadFormatVersion` of its integration. One without `Path` and `Method` is
  the `$default` route.
- `!Ref <ApiLogicalId>.Stage` and SAM's own
  [logical ID of the stage](https://docs.aws.amazon.com/serverless-application-model/latest/developerguide/sam-specification-generated-resources-httpapi.html),
  such as `<ApiLogicalId>ApiGatewayDefaultStage`, stand for the stage in `Ref` and `DependsOn`. The processed template
  calls it `<ApiLogicalId>ApiDefaultStage`.
- An update that changes the `StageName` of an `AWS::ApiGatewayV2::Stage`, declared or generated, creates the new stage
  and deletes the old one once the update commits. A name the API already has fails the update.
- A stage removed from the template is deleted once the update commits, and one a failed update created is deleted by
  the rollback. `DeletionPolicy: Retain` keeps a removed stage. Deleting the stack deletes its stages too, even when
  their API belongs to another stack.
- A new stage whose `StageName` resolves to `AWS::NoValue` fails: SAM passes an intrinsic on without reading it, and
  `AWS::ApiGatewayV2::Stage` requires the name. Use `$default` instead of `AWS::NoValue` in the condition.
- `Domain` adds the custom domain name with a mapping for each `BasePath`, and with
  [`Route53`](https://docs.aws.amazon.com/serverless-application-model/latest/developerguide/sam-property-httpapi-route53configuration.html)
  its alias records. `!Ref <ApiLogicalId>.DomainName` stands for the domain name.
- What the API expands into has its `Condition`, `DeletionPolicy` and `UpdateReplacePolicy`. The routes of a function
  with a `Condition` are only created where it holds.

## Conditions

Template `Conditions` are evaluated before provisioning. A resource whose `Condition` evaluates to
**false is skipped**: it is never provisioned, does not appear in `DescribeStackResources`, and its
`Ref` / `Fn::GetAtt` are not required to resolve. This matches CloudFormation and is required for the
condition-heavy templates CDK and LZA emit.

Named conditions are evaluated after their dependencies, regardless of declaration order.
Create, update and change-set evaluation use the same ordering. A template with a missing
condition reference or a condition cycle is rejected before creating resources, including a
cycle inside an otherwise short-circuited `Fn::And` or `Fn::Or` branch.

The operands of `Fn::Equals` are resolved as resource property values are, so `Ref` to a parameter
or a pseudo parameter (`AWS::StackName` and `AWS::StackId` included) and `Fn::FindInMap`, the
functions CloudFormation supports there, work inside a condition. The dependency check a create runs
before the stack exists sees the `AWS::StackId` the stack is then given. An operand Floci cannot
resolve compares as an empty string. `AWS::NotificationARNs` is the list of the stack's topics, or of
those an update gives. `Fn::ImportValue` is not allowed in a condition, as in CloudFormation: `CreateStack`,
`UpdateStack` and `CreateChangeSet` refuse such a template, with the message `Template error: Cannot
use Fn::ImportValue in Conditions.` A SAM template's change set fails with that reason instead, and
so does the stack when CreateStack or UpdateStack executes it; an `AWS::Include` template fails when
it is executed.

## Wait condition handles and signals

`AWS::CloudFormation::WaitConditionHandle` takes no properties. `Ref` and `Fn::GetAtt Id`
return the same presigned S3 PUT URL. Scripts can send JSON signals without separate AWS
credentials. Floci uses its S3 SigV4 validation and scopes the URL to that handle's object.
The URL expires after seven days.

Each handle has versioned, account-scoped service storage that does not appear in
`ListBuckets`. Unchanged handles keep their URL and signals across stack updates.
Deleting a handle removes its signal versions and backing bucket; unrelated objects
cause deletion to fail, and a bucket recreated by a customer is preserved.

Creating a handle does not wait for signals. `AWS::CloudFormation::WaitCondition`
consumes the handle's JSON signals before releasing dependent resources. `Count`
defaults to one; zero completes without a signal. `Timeout` is from 1 to 43200 seconds.
Distinct `UniqueId` values count toward completion. Later signals for the same ID
are ignored as retransmissions. A new `FAILURE` signal fails the resource
with its reason; an unmet count fails when the deadline expires. Malformed objects
do not count as signals.

`Fn::GetAtt Data` returns a JSON string mapping signal IDs to their data. `Ref` and
`Fn::GetAtt Id` identify the wait condition. Unchanged updates retain this result;
changing wait properties fails without altering it. Use a new logical resource and
handle for a new wait. Deleting the condition leaves signal storage to its handle's
normal cleanup.

Handle-based waiting requires a Floci-generated handle in the same account and Region.
Floci reads its own versioned S3 storage and does not fetch arbitrary handle URLs.
CreationPolicy and `SignalResource` signaling are not implemented by this path.

## Custom Resources and the CDK Provider Framework

`AWS::CloudFormation::CustomResource` and `Custom::*` resources are backed by their `ServiceToken`
Lambda. floci supports two shapes:

- **Direct custom resources** — floci invokes the handler Lambda with the CloudFormation custom-resource
  event and waits for it to `PUT` its `SUCCESS`/`FAILED` result to the response URL. The invocation is
  asynchronous, as CloudFormation's is: a failed attempt is
  [repeated](lambda.md#asynchronous-invocation-retries-and-dead-letter-queues) after one minute and
  again after two, and the result counts whenever it arrives, also when the function fails after it.
  Once the last attempt has failed without a result, the resource fails with the function's error,
  where CloudFormation waits out the `ServiceTimeout`. A handler that always fails therefore takes
  three minutes; `FLOCI_SERVICES_LAMBDA_ASYNC_RETRY_DELAY_SECONDS=0` repeats without a wait. Inline `ZipFile`
  handlers get the `cfn-response` / `cfnresponse` module bundled in (see the Lambda row in
  [Supported Resource Types](#supported-resource-types)), so Solutions-style handlers work unmodified.
  The event's `StackId` is the id of the stack that contains the resource, the value
  `Ref AWS::StackId` returns and `DescribeStacks` reports, on `Create`, `Update` and `Delete` alike.
  In a nested stack it is the nested stack's own id.
- **CDK Provider framework** — when the `ServiceToken` points at a CDK `framework.onEvent` function,
  floci drives the asynchronous provider protocol: `onEvent` starts the work and `framework.isComplete`
  is polled (via Step Functions [`Retry`](step-functions.md)) until it reports done, at which point the
  ResponseURL callback fires. The wait is bounded by an async custom-resource timeout (3 minutes by
  default); a resource that never completes fails the stack rather than hanging.

`ServiceTimeout` (1 to 3600 seconds) is how long a resource waits for its handler's answer on the response URL.
A resource that sets it waits that long, so a handler that returns first and answers later succeeds, and one that
never answers fails with a message naming the request id. A value outside the range fails the resource before
anything is sent. A resource that sets none keeps a short wait after its handler returned (10 seconds, or the Provider
framework's 3 minutes), so a handler that never answers still fails in seconds. A `ServiceToken` that is an SNS
topic ARN has the request published to the topic, and the resource waits, 3600 seconds unless `ServiceTimeout`
says otherwise, for whatever consumes it to answer on the response URL.

The handler's `Data` keys resolve through `Fn::GetAtt`, except keys that begin with `__Floci`. Floci
reserves that prefix for its own resource state and ignores such keys.

An update whose handler returned a new `PhysicalResourceId` replaced the resource. Once the update
commits, the stack enters `UPDATE_COMPLETE_CLEANUP_IN_PROGRESS` and the id it replaced gets a
`Delete` carrying the properties it had, with no `OldResourceProperties`, as on AWS. A `Delete` the
handler fails is tried three times, then reported as `DELETE_FAILED`, and the update still completes.
Under `UpdateReplacePolicy: Retain` the replaced id gets no `Delete`.

`DeleteStack` leaves a custom resource and its stack `DELETE_FAILED`, with the reason, when the handler answers its
`Delete` with `FAILED` or not at all, as when its function is gone: ["If a FAILED response or no response is returned,
the operation fails"](https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/template-custom-resources.html).
It waits for the answer as long as a create does, so without a `ServiceTimeout` only seconds once the function
returned, and not at all for one that is gone. A second `DeleteStack` sends the `Delete` again, or leaves the resource
out when `RetainResources` names it. The rollback of a stack's create ends in `ROLLBACK_FAILED` then. An update that
takes the resource out of the template sends the `Delete` twice at most, and still ends in `UPDATE_COMPLETE`, with the
resource kept as `DELETE_FAILED`.

A failed stack update rolls back a custom resource whose handler was sent an `Update`, as
CloudFormation does. This holds whether the handler applied the update and a later resource failed,
or the handler answered `FAILED` itself. The handler is sent a second `Update` under the same
`PhysicalResourceId`, with the old properties as `ResourceProperties` and the attempted ones as
`OldResourceProperties`, so it can undo the change. A handler that answers `FAILED` to that rollback
leaves the resource `UPDATE_FAILED` with its `Reason`, and the stack `UPDATE_ROLLBACK_FAILED`. The
old properties still become the resource's own, as on AWS: a later `DeleteStack` sends them in its
`Delete`, and the next update sends them as `OldResourceProperties`. An update whose handler returned
a new `PhysicalResourceId` replaced the resource. Its rollback sends no `Update`: the new id gets a
`Delete` with the attempted properties, and the resource goes back to the old id. CloudFormation sends
that `Delete` in its `UPDATE_ROLLBACK_COMPLETE_CLEANUP_IN_PROGRESS` phase. Floci has no rollback
cleanup phase and sends it during the rollback. As in that phase, a `Delete` the handler fails is
reported as `DELETE_FAILED` and does not fail the rollback, and neither does that of a custom resource
the failed update had added, itself or in a new nested stack. When the rollback's own `Update` returns a new id, the id it
was sent gets a `Delete` straight away for the same reason. An update that changes `ServiceToken`
reaches no handler: it fails with `Modifying service token is not allowed.`, as on AWS, and its
rollback sends nothing.

### Permission to send a request

CloudFormation ["calls a Lambda API to invoke the function"](https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/template-custom-resources-lambda.html)
with the permissions of the stack's service role or, without one, of the operation's caller. With IAM enforcement on,
each `Create`, `Update` and `Delete`, those of a rollback included, therefore needs `lambda:InvokeFunction` on the
function, or `sns:Publish` on the topic and the [permissions on the key](sns.md) of an encrypted one. A function or topic
of another account also has to allow it in its own policy. Without the permission nothing is sent, and:

- A create or an update fails the resource, with the reason the same direct request is given. For the
  [create of a stack whose service role may not invoke the function](https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/apigateway__cloudformation__lambda/check_cfn_custom_resource_lambda_missing_servicetoken_permission_rejected.py),
  AWS's evaluation suite records that the reason names `lambda:InvokeFunction`, that the function receives nothing and
  that the stack rolls back. The rest of the text, and what follows here, is not recorded there: Floci does as for the
  other types of the [table](#permissions-for-a-stacks-resources).
- The rollback of a refused update sends nothing either. An update that did reach the handler and may not be undone
  leaves the stack `UPDATE_ROLLBACK_FAILED`, and `ContinueUpdateRollback` sends the undo once it is allowed.
- A refused delete leaves the resource and the stack `DELETE_FAILED`. The delete of an id that an update or a rollback
  replaced, or of a resource that a failed update had added, is reported as `DELETE_FAILED` and fails neither. The added
  resource [stays in the stack](#failed-update-rollbacks), and gets its `Delete` once that is allowed.

The role `cdk bootstrap` makes for CloudFormation
[has the `AdministratorAccess` policy](https://docs.aws.amazon.com/cdk/v2/guide/bootstrapping-customizing.html) unless
`--cloudformation-execution-policies` names others, which then have to allow the invocation.

### Node.js handlers that require HTTPS on port 443

Some packaged Node.js handlers, including AWS's
[`cfn-response` implementation](https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/cfn-lambda-function-code-cfnresponsemodule.html#cfn-lambda-function-code-cfnresponsemodule-source),
send the callback with `https.request` on port 443 instead of following the scheme and port in
`ResponseURL`. With Floci's default HTTP-only configuration, these handlers can fail with
`ECONNREFUSED` on port 443 and leave the custom resource waiting until its response timeout.

Set `FLOCI_TLS_ENABLED=true` on Floci before starting the stack. Keep
`FLOCI_TLS_HTTPS_PORT=443` (the default) and ensure that listener starts successfully and is
reachable from the Lambda container at the hostname in `ResponseURL`. A failed port-443 bind is
logged as a warning; HTTPS on port 4566 alone does not satisfy a handler that hard-codes port 443.
Floci injects a CA bundle and `NODE_EXTRA_CA_CERTS` into launched Lambda containers, so keep
certificate verification enabled. See [TLS / HTTPS](../configuration/tls.md) for trust configuration
and function-level environment overrides.

Floci's callback URL still uses `http://<container-reachable-host>:<port>/cfn-response/<token>`;
enabling TLS does not turn it into an AWS presigned S3 URL. The bundled Node.js `cfn-response`
module for inline `ZipFile` code follows that URL's scheme and port and does not require TLS for
this callback. The HTTPS/443 requirement applies to handlers with the hard-coded behavior above,
not to every custom-resource handler.

## When a creation fails

`OnFailure` on `CreateStack` says what becomes of a stack whose creation fails:

| `OnFailure` | Result |
| --- | --- |
| `ROLLBACK` (default) | The resources already created are deleted, and the stack stays as `ROLLBACK_COMPLETE`. |
| `DO_NOTHING` | The stack stays as `CREATE_FAILED` with the resources already created. A later `DeleteStack` removes them. |
| `DELETE` | The resources already created are deleted, and so is the stack. `DescribeStacks` and `DescribeStackEvents` still answer for its stack ID, with `DELETE_COMPLETE`. If a resource cannot be deleted, the stack stays as `DELETE_FAILED`. A stack with termination protection is not deleted and stays as `CREATE_FAILED`, with the resources already created. |

`DisableRollback=true` is the same as `DO_NOTHING`. `DescribeStacks` reports `DisableRollback` as
true for both, including after a storage reload. The two parameters cannot both be supplied, even
when `DisableRollback` is false. A later update sets `DisableRollback` anew, see
[Updates without a rollback](#updates-without-a-rollback).

`ROLLBACK` and `DELETE` keep a resource with `DeletionPolicy: Retain`, and delete one with
`RetainExceptOnCreate`. `CreateChangeSet` ignores `OnStackFailure`.

A setting that was there before the stack, such as an `AWS::SSM::ServiceSetting`, gets its former value back with
`ROLLBACK` and `DELETE`, and with a `RollbackStack` after `DO_NOTHING`. `DeleteStack` resets it.

The stack of a stack instance is created with `DELETE`, as on AWS.

## Updates without a rollback

`UpdateStack` and `ExecuteChangeSet` with `DisableRollback=true`
[keep what an update that fails did](https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/stack-failure-options.html):

- A resource the update changed or created stays that way. A failure stops only the resources that depend on the one
  that failed, here and in a create with `DisableRollback`.
- A resource that failed is put back as it was, and is `UPDATE_FAILED` with the reason. One that cannot be put back,
  as where the caller may not, keeps what the update changed. The next operation undoes that before anything else, and
  needs the right to. Where Floci cannot tell whether a failed resource is as it was, the next update writes all its
  properties, and needs the right to that. One the update could not create is `CREATE_FAILED`.
- The stack ends in `UPDATE_FAILED`. It has the template, the parameters and the tags of the update, and the outputs
  and exports from before it.
- A change that replaces a resource fails with `Replacement type updates not supported on stack with
  disable-rollback.`, and the resource stays as it is. This is so too where only the resource shows that it has to be
  replaced, as an `AWS::RDS::DBInstance` in another Availability Zone than the one the template now names, and for the
  resources of nested stacks. AWS does not document what it does in a nested stack. A resource that is gone is made
  again.
- Nothing the update no longer needs is deleted before an update gets through, or `RollbackStack` does. A nested stack
  that got through its part is `UPDATE_COMPLETE`, and what its template no longer names stays in it until then. So does
  what a custom resource had under the `PhysicalResourceId` from before the update: its `Delete` is sent later.

A stack in `UPDATE_FAILED`, or in `CREATE_FAILED` after a create with `DisableRollback`, takes an update only with
`DisableRollback=true` again. Without it the update is refused with `ValidationError`. The update needs no new template:
`UsePreviousTemplate` tries again. It first deletes what is `CREATE_FAILED`, and then changes what the failed update did
not reach or put back, which is also what a change set for it lists. A resource that cannot be deleted fails the update.
`DeleteStack` deletes the stack from either state.

[`RollbackStack`](https://docs.aws.amazon.com/AWSCloudFormation/latest/APIReference/API_RollbackStack.html) takes a
stack from either state back to its last stable one:

- From `UPDATE_FAILED`, the stack goes back to its template, parameters and tags from before the first of the updates
  that failed, through `UPDATE_ROLLBACK_IN_PROGRESS` to `UPDATE_ROLLBACK_COMPLETE`. It is an update from what is
  deployed now, and needs what that update needs.
- What was created since is deleted. A resource with the `DeletionPolicy` `Retain` stays, unless the request has
  `RetainExceptOnCreate=true`. One that cannot be deleted is `DELETE_FAILED` and stays with the stack.
- A resource that does not go back leaves the stack in `UPDATE_ROLLBACK_FAILED`. `ContinueUpdateRollback` goes on with
  what is left, with `ResourcesToSkip` and `ForceRollback` as [below](#failed-update-rollbacks).
- A stack whose create failed, and that no later update repaired, has no stable state and is deleted, with the
  resources marked `RetainExceptOnCreate`. Termination protection prevents that. A plain `DeleteStack` rolls nothing
  back and keeps the resources so marked, also those of a nested stack.
- From any other status than `UPDATE_FAILED` and `CREATE_FAILED` it is refused with `ValidationError`.

A nested stack goes back to what its earlier `TemplateURL` serves by then.

## Wait Conditions

The `Ref` of an `AWS::CloudFormation::WaitConditionHandle` is the URL to which a
signal is sent. New handles use a signed S3 PUT URL by default. Each PUT creates a
separate version of the signal object. Set
`floci.services.cloudformation.wait-condition-handle-transport` to `http` to create
persisted HTTP handles instead. Changing the setting affects new handles; existing
handles keep their transport. See [wait handle configuration](../cloudformation-wait-handles.md).

A signal is sent with `PUT`, using the handle URL unchanged:

```bash
curl -X PUT -H 'Content-Type:' \
  --data-binary '{"Status":"SUCCESS","UniqueId":"setup","Data":"done","Reason":"configured"}' \
  "$HANDLE_URL"
```

A wait condition stays `CREATE_IN_PROGRESS` until its handle has `Count` successful
signals (1 by default), a failure signal arrives, or `Timeout` seconds pass. Each
`UniqueId` counts once. Signals sent before the wait starts count, and malformed or
invalid signals do not count. `Fn::GetAtt Data` returns a JSON string mapping the
counted unique IDs to their data, for example `{"setup":"done"}`. Handles must
belong to the wait condition's account and Region.

The S3 transport accepts a nonnegative count and a timeout from 1 through 43200
seconds. It reads ordered object versions from the service-owned signal bucket.
Its wait condition properties cannot be changed in place; use a new logical
resource and handle. The HTTP transport accepts a positive count and a timeout
from 0 through 43200 seconds. It stores the handle and signals with the stacks,
so a persisted handle keeps receiving signals after a restart. An HTTP wait
condition waits again when an update gives it a new handle; rollback restores its
previous handle and data.

Unless [creation order](#creation-order) is set to create several at once, Floci
creates a stack's resources one at a time. A wait condition starts only once
no other resource is ready, allowing a resource that sends its signal to start
first even without an explicit dependency. Several of them wait at the same time.
A waiting stack releases execution capacity for other stacks. Deleting the stack, or
its parent stack, cancels the wait with `Resource creation cancelled` before deleting
its resources.

A wait condition without a `Handle` uses its `CreationPolicy` and waits for the
CloudFormation `SignalResource` operation. It does not complete by bypassing the
signal collector.

## Creation order

AWS starts each resource of a new stack once every resource it depends on is created,
through `Ref`, `Fn::GetAtt`, `Fn::Sub` or `DependsOn`, so resources that are independent
of each other are created at the same time. Set
`floci.services.cloudformation.max-concurrent-resources` to the number of one stack's
resources Floci may create at once; the default, `1`, creates them one after another.

A resource that only waits for a signal, a wait condition or one with a `CreationPolicy`, does
not count while it waits, also with the default. Nor does a Lambda alias or version that waits for its
provisioned concurrency. Custom resources count on their own: the rest of
the stack is created while the function of one runs, as it may wait for a resource beside it. With
the default the functions of a stack's custom resources run one after another. With a higher number
that many run at once, but never two of one function: one that makes what it does not find fails by
chance when it runs twice. On AWS independent ones all run at the same time.

A public `AWS::EC2::NatGateway` also waits for the `AWS::EC2::VPCGatewayAttachment` that gives its
VPC an internet gateway, when both are in the template. AWS creates a NAT gateway in the background,
so a template works there without a `DependsOn` between the two. Policies that may be for
[one bucket](#several-policies-for-one-bucket) or
[one queue, topic or principal](#several-policies-for-one-queue-topic-or-principal) wait for each other, too, also in an
update in which one leaves the target that another takes.

When a resource fails, no other starts, and those still being created are cancelled:
each ends `CREATE_FAILED` with `Resource creation cancelled`, and the reason for the
rollback names them after the one that failed. The rollback deletes them with the rest,
dependents first. A create with rollback disabled keeps what completes meanwhile as
`CREATE_COMPLETE`. The rollback starts once the function of a custom resource has answered, so that
the function can be asked to delete what it made.

An update creates the resources that are new to its stack in the same way. Its changes to resources that the
stack holds already go one after another, beside them and its custom resources. AWS makes those at the same
time, too.

## Nested stack tags

Stack-level tags passed to `CreateStack` or `UpdateStack` are applied to nested stacks as well as
the root stack. `DescribeStacks` on a nested stack returns its inherited tags, including through
multiple levels of nesting, and the tags its own `Tags` property declares take precedence over the
inherited ones. Updating the root stack's tags updates its nested stacks even when their templates
have not changed, and a template holding a nested stack is never refused as having nothing to
change: AWS reads the child template again and counts the nested stack as a change on every update.

Every update requires a readable child template URL, including an output-only parent update.
If the child template is missing, the child update fails and the parent rolls back while the
existing child's deployment remains intact.

## Nested stack updates

A nested stack that an update changed waits in `UPDATE_COMPLETE_CLEANUP_IN_PROGRESS` until the root stack's update
is done. Only then does it delete what the update replaced or removed, since
[AWS](https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/troubleshooting.html) "doesn't start cleaning up
nested stack resources until all nested stacks have been updated or have rolled back".

When a later resource fails the parent, the nested stacks are rolled back with it: each gets its earlier resources,
template, parameters, tags, outputs and exports back and ends in `UPDATE_ROLLBACK_COMPLETE`. One that fails to roll
back is `UPDATE_ROLLBACK_FAILED`, and so is every stack above it. `ContinueUpdateRollback` on the root continues the
nested stacks, too. `ResourcesToSkip` names a resource in one of them as
[`NestedStackName.ResourceLogicalID`](https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/using-cfn-updating-stacks-continueupdaterollback.html),
at any depth, and `ForceRollback` skips what fails in any of them. The nested stack itself can only be skipped when it is
deleted or its delete failed.

## One entity, one logical ID

A resource fails with `<physical id> already exists in stack <stack ARN>` when the entity it names
already belongs to another logical ID of the stack, for example after a logical ID is renamed while
`TableName` stays. Nothing is written, and the stack rolls back. The names an update moves away
from or removes stay taken until it ends, also with `DeletionPolicy: Retain`. So two
`AWS::EC2::VPCEndpointServicePermissions` cannot change services in one update: one update frees the
name, the next takes it. For some types AWS and Floci refuse such a template earlier, before the
deployment starts.

Floci compares the type's primary identifier in AWS's resource schema. It does not check:

- a type whose identifier AWS generates, such as the queue URL of `AWS::SQS::Queue` or the ARN of
  `AWS::SNS::Topic` and `AWS::Events::Rule`, even when the template names the entity
- `AWS::Scheduler::Schedule` and `AWS::Batch::JobDefinition`
- `AWS::S3::BucketPolicy`, of which [a bucket can have several](#several-policies-for-one-bucket)
- an identifier property that is omitted or does not resolve, except `EventBusName` of
  `AWS::Events::EventBusPolicy`, which then means the `default` bus
- an identifier behind a `{{resolve:secretsmanager:...}}` reference whose value changed since the last
  deployment. The value a `{{resolve:ssm:...}}` reference had is kept, so that one is checked
- an entity an earlier update removed from the template and failed to delete
- another stack

Settings that an account, a VPC or a user pool always has stay as they are when an update declares them under another
logical ID: the new resource sets them, and the one that leaves the template does not reset them. The last one resets
them. That goes for `AWS::SSM::ServiceSetting`, `AWS::SecurityHub::OrganizationConfiguration`,
`AWS::Route53Resolver::FirewallConfig`, `AWS::EC2::SnapshotBlockPublicAccess`, `AWS::SES::VdmAttributes`,
`AWS::ResourceExplorer2::DefaultViewAssociation` and `AWS::Cognito::LogDeliveryConfiguration`. AWS does not document
this case.

### Several policies for one bucket

In Floci a stack can have several `AWS::S3::BucketPolicy` for one bucket, and the bucket
has the one written last. Give that one a `DependsOn` on the others: without it any of them can be the last. AWS
describes [several policies on one resource](https://repost.aws/knowledge-center/cloudformation-delete-policy-error),
of which "the second policy becomes the last applied policy", but does not say whether one stack can have two for a
bucket. One policy with all the statements is the safe form. An update that changes an older one writes it over the
newer one.

- When an older one leaves the template, the bucket keeps the newer one.
- The one applied last is not deleted while the stack has another for the bucket. The update completes, and an event
  with `DELETE_FAILED` says `Last applied policy cannot be deleted. Please delete other policies applied to this
  resource before deleting the last applied policy.` Change the other one, which is then the last, or remove both.
- A policy of the bucket that neither of them wrote, one put by hand for example, stays while the stack has one for
  the bucket.
- When both leave the template, or the stack is deleted, the policy goes.
- The rollback of a failed update gives the bucket what it had before that update: the policy of one of them, one put
  by hand, or none where it had been deleted. When a policy cannot be written and `ResourcesToSkip` skips its resource,
  the bucket keeps the policy of the failed update. With one policy for the bucket, the rollback of an update that
  changed it writes the policy of the previous template, also over one put by hand.
- A failed update that moved a policy to another bucket leaves it on the one it was on, and the rollback takes it off
  the new one. That works also where a secret named the bucket and has changed since, unless an earlier rollback
  skipped the policy. `RollbackStack` fails for such a policy instead.

A policy that a bucket has from outside the stack, or from another stack, fails an `AWS::S3::BucketPolicy` with
`The bucket policy already exists on bucket <name>.` and stays as it is, also after the rollback. That goes for a
new resource and for one whose `Bucket` changes. Delete the policy, or drop it from the other stack, first. With
[IAM enforcement](iam.md) on, [a flow log adds to the policy of its bucket](ec2.md#flow-logs), so give an
`AWS::EC2::FlowLog` a `DependsOn` on the bucket's `AWS::S3::BucketPolicy`.

### Several policies for one queue, topic or principal

The same goes for several `AWS::SQS::QueuePolicy` for one queue, several `AWS::SNS::TopicPolicy` for one topic, and
several `AWS::IAM::Policy` of one `PolicyName` for one role, user or group. Such a target has the policy written last,
and keeps the one it has while another resource of the stack has one for it:

- When the resource whose policy was applied last leaves the template, its other targets lose the policy. The update
  completes, and an event with `DELETE_FAILED` gives the reason quoted above.
- A target that leaves the list of one resource, or an `AWS::IAM::Policy` whose `PolicyName` changes, leaves the policy
  there, too. AWS does not document this case.
- The policy goes with the last resource that has one for the target, and with the stack.
- The rollback of a failed update gives the target what it had before that update, one put by hand or none, too, where
  the update added another policy for it. `RollbackStack` gives it what it had when the stack was last stable, after
  several failed updates as well.

## Failed update rollbacks

When an update fails, Floci rolls back the resources it changed, the one that failed too, as its own update can fail
half way: a queue has its settings back when its tags were refused. This takes the permissions any rollback takes, and
none where Floci can tell that the failed update changed nothing. Some types are rolled back by writing their previous
properties again. When these cannot be written again, because another stack's output is in them, or a dynamic
reference that has another value by now and no [kept one](#kept-parameter-values), such a resource stays as its own
failed update left it. An earlier Floci did not record what a reference inside `Fn::Base64` had: until the next update
that writes the resource, its rollback writes what the reference reads now. So does one after a rollback that skipped
the resource.

A resource an update had replaced is the original again, and the next update compares the template with what the stack
gave that original: its security group rules, SSH keys, table policy and the like. A resource whose rollback fails
is left `UPDATE_FAILED` with the reason, and the stack settles in `UPDATE_ROLLBACK_FAILED`. That includes one whose
own update failed and could not be undone, and a replaced Kinesis stream or Auto Scaling group whose original was
deleted outside the stack: the replacement stays. For a dynamic reference that has another value by now, the reason
names the property and the kind of the reference, such as `secretsmanager`, but neither the secret nor its value.

As on AWS, `UpdateStack` and an `UPDATE` change set are refused in `UPDATE_ROLLBACK_FAILED`, with `ValidationError`
(`Stack:<arn> is in UPDATE_ROLLBACK_FAILED state and can not be updated.`). Two ways out remain:

- `DeleteStack` deletes the stack and its resources, the `UPDATE_FAILED` ones included (see
  [Deletion Policies](#deletion-policies)).
- `ContinueUpdateRollback` runs the rollback again for the resources still owed one, starting with an
  `UPDATE_ROLLBACK_IN_PROGRESS` stack event whose reason is `User Initiated`. A retry re-runs the restore of each
  resource still owed one; a resource whose restore cannot be redone fails again, leaving the stack in
  `UPDATE_ROLLBACK_FAILED`, and can be passed in `ResourcesToSkip`. The stack keeps what the failed update declared
  until then, also over a restart, so a retry takes away what only that update gave. `ResourcesToSkip` names
  `UPDATE_FAILED` resources to report as `UPDATE_COMPLETE` with the reason `Resource skipped during UpdateRollback`,
  without rolling them back; a skipped resource keeps the state its failed update and rollback left it in. Once every
  other resource rolled back, the stack reaches `UPDATE_ROLLBACK_COMPLETE` with the template, parameters and outputs
  from before the failed update, and takes updates again. Where the skipped resource's own update had succeeded, what it
  gave stays until an update changes it: a setting that has an action of its own, as a log group's retention, and the
  tags are written only then, and taking away what was left takes the permission for that. Where its own update had
  failed, Floci writes it again with the next update of the stack, also when the template gives it nothing new. If
  that update is rolled back, the one after it does so. If that update fails before it writes the resource, its
  rollback makes up for the skipped one where the caller may make those requests, with the values from before that
  one, also over what was changed outside the stack since. Otherwise the resource stays as it is, and the stack's
  `StackStatusReason` says `The following resource(s) are still as an earlier update left them: [<LogicalId>].` with
  what kept the rollback from it. For a type whose provisioner undoes a failed update itself and keeps no record of it,
  as `AWS::EC2::VPC`, that is `Only an update of <LogicalId> can undo it.`, after every update that fails at the resource
  until one goes through. If that update does write the resource, its rollback undoes that update alone. Where it undoes
  the skipped one with it, as for a state machine that one replaced, it takes the permissions of both. A log filter of
  which a skipped rollback may have left a second one, under the name the failed update gave or took away, takes no
  other update until that one is deleted.

The rollback of an update in place puts back what the update changed, with the other settings that the same request of
the service writes, as those often only fit together. A setting that another request writes stays as it is by then, also
where it was changed outside the stack in the meantime. A type whose update always writes every setting, such as
`AWS::Amplify::App`, gets all of them back. The size of an Auto Scaling group stays too, unless the minimum or maximum
size that is put back does not allow it: then the group gets that size.

The rollback of an update in place does not make a resource again that was deleted outside the stack since. As
[on AWS](https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/using-cfn-updating-stacks-continueupdaterollback.html),
it fails with the service's error until the resource is there again or `ResourcesToSkip` names it. Some types end in
`UPDATE_ROLLBACK_COMPLETE` without the resource. Only a rollback that asks for the action that makes the resource makes
it again: that of a type rolled back by writing its previous properties, and that of an update which needs this action
itself, as one of an `AWS::Glue::SecurityConfiguration` does.

A replacement that the rollback cannot delete does not fail it: the original is the resource again, the stack ends in
`UPDATE_ROLLBACK_COMPLETE`, and a `DELETE_FAILED` event names the replacement and the reason. It is deleted by the next
successful update, also one that removes the resource, or with the stack. AWS
[describes](https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/view-stack-events.html) the removal of new
resources as a cleanup after the stack "has been rolled back to its previous working state", and does not say there what
a failed delete leads to. The rollback still fails where the replacement keeps something from being as it was: a gateway
that takes the place of the one attached before, a schedule moved to another group, or a policy written over one that
another function or bucket had.

A log stream, a pipe, an SES receipt rule or event destination, an API stage moved to another REST API and a state
machine stay with the stack in the other direction too: one that an update replaced and three attempts could not delete
goes with the next update or with the stack.

The same goes for a resource that the failed update had added. When everything else is back, one that the rollback
cannot delete does not fail it: it stays in the stack as `DELETE_FAILED` with the reason. The next update deletes it
before anything else, and tries once more in its cleanup, and the delete of the stack deletes it, too. An update whose
template names it again creates it anew, and `DescribeStackResources` then lists the new resource. The stack still
deletes the old one, unless the new one took over the same entity. Two cases still fail the rollback, with the resource
`UPDATE_FAILED` for `ContinueUpdateRollback` to delete: another resource is not back either, as that one may use it, and
the resource wrote over something that is not as it was, such as the policy of a bucket. A custom resource whose handler
was sent the `Delete` and failed it leaves the stack, and is not sent another.

The rollback of a resource changed in place gives it back what it held before the update. That includes what was
changed outside the stack before, and for some types more than the template says:

- An `AWS::EC2::Instance` gets its instance type, user data, security groups, monitoring, source/destination check,
  EBS optimization, shutdown behavior, tenancy, Dedicated Host, affinity, kernel, RAM disk and tags back. Where the
  update had to stop a running instance for one of them, the rollback stops and starts it again. When that start fails
  too, `ContinueUpdateRollback`, `RollbackStack` or the next update starts it, unless its user has started and stopped
  it since.
- An `AWS::SecretsManager::Secret` whose value changed has its earlier version as `AWSCURRENT` again. The version the
  update made stays as `AWSPREVIOUS`, as a secret's versions are not deleted. The stack's record of the update has no
  secret value.
- An `AWS::Kinesis::Stream` gets its shard count, mode, retention, encryption and metrics back. Its shards are split or
  merged again, so they are not the ones from before. An update shortens the retention after the stream's other
  settings, so one that is refused in them has dropped no record. What a shorter retention dropped before another
  resource failed does not come back.
- An `AWS::KinesisFirehose::DeliveryStream` gets its destination back. Floci holds a password or an access key of it in
  memory only, so after a restart the rollback fails and `ContinueUpdateRollback` cannot restore it.
- An `AWS::Lambda::EventSourceMapping` and an `AWS::Lambda::Url` get all their settings back, and a URL that moved to
  another function or alias is there again under its earlier address.

`src/main/resources/cloudformation/rollback-policy.tsv` records for each type with a provisioner whether Floci
may restore an update made in place by provisioning the previous template's properties again. `replay`: it does
when the type's own rollback did not restore the resource, unless those properties read a value that can have
changed since (`Fn::ImportValue` or `Fn::GetStackOutput`) or has (a dynamic reference without a
[kept value](#kept-parameter-values)). When the original was deleted
outside the stack and this would create another one under a new id, that one is deleted again and the resource's
rollback fails. `own`: the type's own rollback
restores it, for the changes that rollback covers. `none:<reason>`: the previous properties would not restore
it, for that reason. `unchecked:<reason>`: not decided yet, so they are not provisioned again. A resource that
nothing restores is left `UPDATE_FAILED`. A nested stack is not in the table. A new type needs a row, and
`CfnSchemaCoverageTest` fails without it.

`src/main/resources/cloudformation/replacement-policy.tsv` records for the same types who records a replaced
resource, so that its old physical id is deleted after the update commits and restored when it rolls back.
`engine`: the dispatcher records it once the provisioner returns. `provisioner`: the provisioner records it itself.
`own:<reason>`: the provisioner handles the replacement itself, for that reason. `inline:<reason>`: the provisioner still
deletes the old resource during the update, so a later failure cannot bring it back. `unchecked:<reason>`: not read
yet. `CfnSchemaCoverageTest` needs a row per type and pins the number of `provisioner`, `inline` and `unchecked`
rows, which only goes down.

An `AWS::Route53::RecordSetGroup` whose zone-change rollback cannot delete the records it wrote into
the new zone first points back at its old records, so the group already matches the template the
stack rolls back to. `ContinueUpdateRollback` retries that delete, and `DeleteStack` deletes those
records while the group is still `UPDATE_FAILED`, giving up after three attempts as for any replaced
resource. Nothing else deletes them, since nothing tells them apart from an identical record written
there later: once the group is skipped, or a later update commits, they stay in their zone.

`ForceRollback=true` skips every `UPDATE_FAILED` resource of the stack, each reported as a
`ResourcesToSkip` skip is. When a forced rollback skipped a resource and completes, the stack's
`StackStatusReason` and the reason of its `UPDATE_ROLLBACK_COMPLETE` event are `One or more
resources were skipped during UpdateRollback. These resources were not rolled back and may have
drifted from the template. Run drift detection (DetectStackDrift) to review their current state
before your next update.` A rollback completed with `ResourcesToSkip` has no such stack reason, as on
AWS.

As on AWS, a malformed `ContinueUpdateRollback` is refused with `ValidationError` before the stack
is looked up, listing every violation: a `StackName` that is missing, empty, or does not match
`[a-zA-Z][-a-zA-Z0-9]*|arn:[-a-zA-Z0-9:/._+]*`, and a `ResourcesToSkip` member that does not
match `[a-zA-Z0-9]+|[a-zA-Z][-a-zA-Z0-9]*\.[a-zA-Z0-9]+`. `ForceRollback=true` with a non-empty
`ResourcesToSkip` is then refused with `ForceRollback and ResourcesToSkip are mutually exclusive`,
a stack that does not exist with `Stack: <StackName> does not exist`, and a stack in any status
other than `UPDATE_ROLLBACK_FAILED` with `RollbackUpdatedStack cannot be called from current stack
status`. `ResourcesToSkip` is checked against the stack after the call is accepted: a skip that is
not a resource of the stack, or not `UPDATE_FAILED`, returns the stack to `UPDATE_ROLLBACK_FAILED`
with the reason, touching no resource, and a later call can still finish the rollback. `RoleARN`
replaces the associated execution role after validation. `ClientRequestToken` is accepted and has no effect.

A stack that reached `UPDATE_ROLLBACK_FAILED` under an earlier Floci version kept no record of its
state before the update. `ContinueUpdateRollback` then retries every `UPDATE_FAILED` resource and
keeps the template the stack holds.

## Operations a restart interrupts

With [persistent storage](../configuration/storage.md), a stack whose operation was running when Floci stopped does not
keep its `_IN_PROGRESS` status. Once Floci listens again, the operation goes on or the stack gets the nearest of AWS's
[stack statuses](https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/view-stack-events.html#cfn-console-view-stack-data-resources-status-codes)
that a request can leave again, with a stack event such as `Floci stopped before the update of the stack finished.`
`DeleteStack` works from each of them:

| Stored status | What happens |
|---|---|
| `DELETE_IN_PROGRESS` | The delete goes on, and ends in `DELETE_COMPLETE` or `DELETE_FAILED` |
| `CREATE_IN_PROGRESS`, `ROLLBACK_IN_PROGRESS` | The create is rolled back, to `ROLLBACK_COMPLETE` or `ROLLBACK_FAILED`. With `OnFailure` set to `DELETE` the stack is deleted. With `DisableRollback` or `DO_NOTHING`, and for a nested stack, whose parent deletes it: `CREATE_FAILED` |
| `UPDATE_IN_PROGRESS`, `UPDATE_ROLLBACK_IN_PROGRESS` | `UPDATE_ROLLBACK_FAILED`. The resources the update had started on are `UPDATE_FAILED`, and `ContinueUpdateRollback` rolls them back. Where the update followed one that was [left failed](#updates-without-a-rollback), the stack is `UPDATE_FAILED` again after that |
| `UPDATE_COMPLETE_CLEANUP_IN_PROGRESS` | `UPDATE_COMPLETE`, as the update itself was done. The stack's next update or its delete removes the old resources that are left. A nested stack whose root was still updating is `UPDATE_ROLLBACK_FAILED` like that root, whose `ContinueUpdateRollback` rolls both back |
| `UPDATE_ROLLBACK_COMPLETE_CLEANUP_IN_PROGRESS` | `UPDATE_ROLLBACK_COMPLETE` |
| `IMPORT_IN_PROGRESS`, `IMPORT_ROLLBACK_IN_PROGRESS` | `IMPORT_ROLLBACK_COMPLETE`, as an import changes no resource |

These deletes and rollbacks run in the background, so neither the start of Floci nor another request waits for them.
They run as the stack's service role. A stack without one has no caller left to check, so with IAM enforcement a delete
that needs a permission is refused, and the stack ends in `DELETE_FAILED` or `ROLLBACK_FAILED`. `DeleteStack` then
deletes the rest as its own caller.

A stack is stored before and after each resource. A resource that was still being created when Floci stopped is `CREATE_FAILED`
without a physical ID, and is not deleted, since nothing says whether it exists. With `hybrid` storage the stack also
does not know a resource created after the last flush.

## Stack status events

Every status a stack records, root or nested, goes to the default EventBridge bus of the stack's
account and Region, with source `aws.cloudformation` and detail type
`CloudFormation Stack Status Change`, as
[CloudFormation sends it](https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/eventbridge-integration.html).
`resources` holds the stack's ID, and the
[detail](https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/event-detail-stack-status-change.html)
holds `stack-id`, `client-request-token` where there is one, and `status-details` with `status`,
`detailed-status` and `status-reason`, each of the last two empty where there is nothing to say. A
resource's progress sends nothing, a parent's record of a nested stack included. Each status is sent
once. When a caller creates, updates or deletes a stack, its own start event reports
`User Initiated` in both `DescribeStackEvents` and the EventBridge status detail.

A failed create or update ends as it does on AWS. By default, a root whose nested stack fails goes from
`CREATE_IN_PROGRESS` to `ROLLBACK_IN_PROGRESS` and `ROLLBACK_COMPLETE`, or from `UPDATE_IN_PROGRESS`
through `UPDATE_ROLLBACK_IN_PROGRESS` and `UPDATE_ROLLBACK_COMPLETE_CLEANUP_IN_PROGRESS` to
`UPDATE_ROLLBACK_COMPLETE`, with no `CREATE_FAILED` or `UPDATE_FAILED`. A nested stack whose create
fails sends `CREATE_FAILED`, and its rollback shows as `DELETE_IN_PROGRESS` and `DELETE_COMPLETE`, as
does a resource whose service had made it before its create failed.
A root created with `DisableRollback=true`, or with `OnFailure` `DO_NOTHING`, sends `CREATE_FAILED`
instead of rolling back. One created with `OnFailure` `DELETE` goes from `CREATE_IN_PROGRESS` to
`DELETE_IN_PROGRESS` (see [When a creation fails](#when-a-creation-fails)).
A failure in a root's own resource with its nested stack healthy, and a delete that fails, send the
statuses CloudFormation documents from the same code; neither was read against AWS.

The `client-request-token` is the `ClientRequestToken` of the operation that caused the status:
`ExecuteChangeSet`, `CreateStack`, `UpdateStack`, `DeleteStack`, `ContinueUpdateRollback` or `RollbackStack`, called
directly or from a state machine's `aws-sdk:cloudformation` task. A rollback's statuses carry the token
of the create or update that failed. The key is absent, never empty, on
a nested stack's events, on the `REVIEW_IN_PROGRESS` of a new stack, and on the events of an operation
given no token.

Events are delivered in order by one background worker, apart from the stack operation and outside any
lock on the stack. The status an operation starts with is sent as the operation begins to run, so one
the operation limit refuses sends nothing. A delivery that fails is logged and changes nothing about
the operation, and a slow target delays later events, never a stack. The worker's queue is in memory: an event still in it when
Floci stops is dropped and counted in the log, and is not sent on the next start, even where the stack
is persisted.

## Deleted Stacks

A deleted stack is kept for a short window afterwards rather than being forgotten at
`DELETE_COMPLETE`, because the client that asked for the delete goes on polling for it. Within that
window AWS's asymmetry is reproduced:

- `DescribeStacks` **by stack id** (the ARN) answers with the stack, its `DELETE_COMPLETE` status
  and its `DeletionTime`. `DescribeStackEvents` by stack id answers likewise.
- `ListStackResources`, `DescribeStackResources`, and `DescribeStackResource` by stack id return
  the deleted stack's resource history, including `DELETE_SKIPPED` for retained resources.
  These lookups remain scoped to the requesting account and region. A deleted stack's name does
  not resolve its history; if the name is reused, it resolves only the replacement stack.
- `DescribeStacks` **by name** returns `ValidationError`, as it does on AWS. The CDK CLI depends on
  the pair: it monitors a delete by stack id, and a stack id that stops resolving ends the rest of
  a `cdk destroy --all` run.
- `ListStacks` includes the stack as `DELETE_COMPLETE` with its `DeletionTime`, and a
  `StackStatusFilter` of `DELETE_COMPLETE` selects it. A name reused after a delete is listed
  twice, once per stack id.

Once the window passes, all of those behave as though the stack had never existed. AWS keeps a
deleted stack for 90 days; locally it only has to outlive the delete polling of the client that
asked for it, so the window defaults to 30 seconds (see [Configuration](#configuration)).

## Deletion Policies

A resource's [`DeletionPolicy`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-attribute-deletionpolicy.html)
attribute is honored on `DeleteStack`, on the rollback of a failed `CreateStack`, and when an
update removes the resource from the template, where it applies as on `DeleteStack`:

| Value | `DeleteStack` | Rollback of the create that made the resource |
|---|---|---|
| `Delete` (default, with the exceptions below) | deleted | deleted |
| `Retain` | kept | kept |
| `RetainExceptOnCreate` | kept | deleted |
| `Snapshot` | snapshot taken, then deleted | snapshot taken, then deleted |

`Snapshot` takes a snapshot only for the types named in the deviations below. A resource whose own create
failed is undone by its provisioner with no snapshot, as nothing of it was ever available; a resource whose
create completed gets its snapshot when the rollback of the stack's create deletes it.

A kept resource is reported as `DELETE_SKIPPED` in `DescribeStackEvents` and does not fail the
deletion — the stack still reaches `DELETE_COMPLETE` while the resource keeps existing. This also
lets a stack owning a non-empty S3 bucket be deleted, since the bucket is never touched.

Otherwise `DeleteStack` deletes each resource that has a physical id and is in one of these
statuses:

- `CREATE_COMPLETE`, `UPDATE_COMPLETE`
- `UPDATE_FAILED`, which a failed update rollback leaves on the resources it could not restore, so
  deleting a stack in `UPDATE_ROLLBACK_FAILED` removes them
- `DELETE_FAILED`, which a retried `DeleteStack` attempts again, and which a rollback leaves on a resource that the
  failed update had added and that it could not delete
- `CREATE_FAILED`, only when the stack created the backing entity, since a failed create can name
  an entity that existed before and belongs to someone else

Resources in any other status (`DELETE_COMPLETE`, `DELETE_SKIPPED`, an in-progress status) and
resources without a physical id are skipped. A resource that cannot be deleted leaves the stack in
`DELETE_FAILED`, named in the status reason. In that state CloudFormation refuses stack updates,
including updates submitted through a new or previously prepared change set. A parent stack also
refuses to update a nested stack in this state and leaves its remaining resources in place.

A `DELETE_FAILED` stack can be deleted again with `RetainResources` naming the resources to keep:
they stay in place and are reported as `DELETE_SKIPPED`, and the rest are deleted. As on AWS, the
parameter is refused when the stack is in any other status, when it names a resource the stack does
not have or has already deleted, or when it names one twice. A retry while that delete is still
running must repeat the same list in the same order.

A resource whose delete failed keeps, with the stack, what tells the entity it failed on from one made
later under the same name. It does so for the types whose physical id is only a name: an S3 bucket,
a DynamoDB table or global table, an SQS queue, a log group, a Kinesis stream, an SNS topic, an IAM
role, an IAM managed policy, an AWS Config rule and an EventBridge rule. What it keeps is the creation time or the id the service gave the
entity. A retried delete, from `DeleteStack` or from the cleanup of an update, reads it again
first. When the entity was removed and another was made under the same name since, the retry leaves
the new one in place and reports the resource as `DELETE_SKIPPED`, with the reason in the status
reason and in the event; the stack still reaches `DELETE_COMPLETE`, and an update drops the resource
from the stack. When the entity cannot be read to tell, the resource stays `DELETE_FAILED` for the
next retry. A resource of any other type, and a resource saved without this note, such as one whose
delete failed in a stack stored by an earlier version, is deleted on a retry by its name as before.

The same types do so for what a replacement leaves behind: the old entity until the update has deleted it, and a
new one that a rollback could not delete. When somebody removed it and made another under its name since, the
next update, a continued rollback and `DeleteStack` leave that one in place with a `DELETE_SKIPPED` event, and an
update that gives the resource its name is refused, as for any name that is taken. When it cannot be read to
tell, it is not deleted: the update or `DeleteStack` that would have deleted it reports `DELETE_FAILED`, and after a
rollback the next successful update tries again.

A `DeleteStack` that arrives while the stack is still being created or updated waits for that
operation: a create stops before its next resource, an update runs to its end, and the delete then
removes everything the stack holds, its exports included. Until the delete starts, the stack keeps
its in-progress status.

Deviations from AWS to be aware of:

- A delete that arrives during a create does not interrupt the resource being created; that
  resource finishes, and is then deleted with the rest.

- `DeletionPolicy: Snapshot` takes a snapshot of an `AWS::RDS::DBInstance` that is neither a cluster member
  nor a read replica, or of an `AWS::RDS::DBCluster`, an `AWS::DocDB::DBCluster`, an
  `AWS::Neptune::DBCluster`, an `AWS::Redshift::Cluster`, an `AWS::EC2::Volume`, an
  `AWS::ElastiCache::ReplicationGroup` or an `AWS::ElastiCache::CacheCluster`, before the resource is deleted:
  by `DeleteStack`, when an update drops the resource from the template, and when the rollback of a create or
  of an update deletes it. Any other type is deleted without one. The resource is deleted only once its
  snapshot exists. A snapshot that cannot be taken (a cluster that is not available, a paused Redshift
  cluster, a Neptune cluster on the Neo4j backend, which can take none, a SQL Server instance) fails the
  delete with the reason, naming the snapshot, and keeps the resource: it is reported `DELETE_FAILED`, and a
  retry of the delete tries to take the snapshot again. The snapshot is named after the instance or cluster
  and its resource id, with a long name of an RDS, DocumentDB or Neptune cluster cut to fit the 63 characters,
  so that a later resource of the same name gets its own. A retry finds the snapshot of an earlier attempt and
  keeps it only while the resource is being deleted. When the earlier delete failed and the resource went on
  running (deletion protection, a proxy target, a cluster that still has members), that snapshot predates what
  was written since: a fresh one is taken first, with a number after its name, and the earlier one goes only
  once it exists. When the fresh one fails, the earlier one and the resource stay. A resource already gone
  takes none. The stack's role needs `rds:CreateDBSnapshot`, `rds:CreateDBClusterSnapshot` (also for
  DocumentDB and Neptune) or `redshift:CreateClusterSnapshot` as well as the action that deletes the resource,
  which is asked right before that resource is deleted; one that may not take the snapshot is left as it is.
- `DeletionPolicy: Snapshot` on an `AWS::EC2::Volume` deletes the volume once its snapshot is `completed`. The
  snapshot's description is `Final snapshot of <volume id>`. A volume that `DeleteVolume` would refuse, such as
  one attached to an instance outside the stack, fails the delete before a snapshot is taken. With volume block
  devices on, so does a snapshot that would hold none of the [volume's data](ec2.md#snapshot-data), for example
  because Docker does not answer; in metadata mode a volume has no data and its snapshot needs none. A retry
  takes a fresh snapshot and then deletes the one of the earlier attempt, or keeps that one when the volume is
  already `deleting`. The stack's role needs `ec2:CreateSnapshot` as well as `ec2:DeleteVolume`.
- `DeletionPolicy: Snapshot` on an `AWS::ElastiCache::ReplicationGroup` or `AWS::ElastiCache::CacheCluster` takes
  a [manual snapshot](elasticache.md#snapshots) named after the cache and the time it was created. There is none
  of a Memcached cluster, as on AWS, and Floci takes none of a cluster-mode-enabled group or of a cache without a
  running backend: a stack delete keeps such a cache and says why. Delete the stack again with it in
  `RetainResources`, or update the template to another policy first. A retry after a failed delete takes a fresh
  snapshot under the next number and then deletes the earlier one. The stack's role needs
  `elasticache:CreateSnapshot` as well as the action that deletes the cache.
- `UpdateReplacePolicy: Snapshot` takes a snapshot only for an `AWS::RDS::DBInstance`, an
  `AWS::RDS::DBCluster`, an `AWS::Redshift::Cluster`, an `AWS::DocDB::DBCluster`, an
  `AWS::Neptune::DBCluster`, an `AWS::ElastiCache::ReplicationGroup` or an `AWS::ElastiCache::CacheCluster`.
  The snapshot is taken before the displaced resource is deleted, and one that cannot be taken (a paused
  Redshift cluster, an RDS, DocumentDB or Neptune cluster that is not available, a cache Floci takes no
  snapshot of, such as Memcached) keeps the resource, which the stack retries deleting. The snapshot is named
  as for `DeletionPolicy`. A retry takes a fresh one under a new name first, because the resource went on
  running, and keeps the earlier one when that fails. The stack's role needs `rds:CreateDBClusterSnapshot`,
  `redshift:CreateClusterSnapshot` or `elasticache:CreateSnapshot` and the action that deletes the resource,
  which are asked before the update writes anything; `Retain` asks neither. A displaced `AWS::RDS::DBCluster`
  whose template said `DeleteAutomatedBackups: false` keeps its automated backups.
- A template that sets no `DeletionPolicy` gets `Delete`, except for an `AWS::RDS::DBCluster` and an
  `AWS::RDS::DBInstance` without a `DBClusterIdentifier`, which get `Snapshot` as on AWS. The snapshot stays
  after the stack is deleted; `DeletionPolicy: Delete` takes none. Under this default, unlike under a
  `DeletionPolicy: Snapshot` in the template, a database Floci can never snapshot is deleted without one, with
  a warning in the log: a SQL Server instance, or a database that never started, because no Docker daemon was
  reachable or because its server refused its parameter group. Any other snapshot that fails keeps the
  resource, as above. The policy is stored with the resource when the stack creates or updates it, so a
  resource a stack made before this default existed is deleted without a snapshot until an update of the stack
  reaches it, and a delete through Cloud Control takes none. `UpdateReplacePolicy` has no default: a template
  that sets none gets `Delete`. A read replica takes no final snapshot, as RDS takes none, whatever its
  policy.
- Unrecognized values are treated as `Delete`.
- `UpdateReplacePolicy` is honored only by the resource types that delete a displaced resource once
  the update commits, such as an SSM parameter, a log stream or an RDS DB instance; other types keep
  the displaced resource, or delete it during the update, whatever the policy. The `RetainExceptOnCreate` request
  parameter of `CreateStack` / `UpdateStack` is not implemented.

## StackSets

StackSets deploy a single template into many target accounts and regions:

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

# 1. Create the stack set (in the administration account)
aws cloudformation create-stack-set \
  --stack-set-name my-set \
  --template-body file://template.yml \
  --endpoint-url $AWS_ENDPOINT_URL

# 2. Create instances in two target accounts
aws cloudformation create-stack-instances \
  --stack-set-name my-set \
  --accounts 222222222222 333333333333 \
  --regions us-east-1 \
  --endpoint-url $AWS_ENDPOINT_URL

# 3. The resources materialize in each target account's namespace
aws cloudformation list-stack-instances \
  --stack-set-name my-set \
  --endpoint-url $AWS_ENDPOINT_URL
```

`CreateStackInstances` drives the single-stack engine once per `(account, region)` pair, provisioning
each instance's resources into that target account's namespace — so a queue named `orders` deployed
into accounts `222222222222` and `333333333333` exists independently in each. The stack set, its
instances, and its operation history are recorded in the administration (caller) account.

A stack set is Regional, as on AWS: it is listed, described, updated and deleted only in the Region
it was created in, its administrator Region, and so are its instances, operations and automatic
deployment targets, while its instances deploy stacks in the Regions they name. The same name can be
used for another stack set in another Region. A `StackSetName` is the name of the stack set or its ID,
`<name>:<UUID>`, the value of `Ref` in a template; `CreateStackSet` takes a name alone. Trusted access with Organizations
(`ActivateOrganizationsAccess`) is the organization's and holds in every Region. A stack set stored
before Floci kept them per Region is the default Region's.

`DeleteStackInstances` removes instances and their resources, unless `RetainStacks=true`, which
detaches the instances from the stack set but leaves their underlying stacks and resources in place.
A stack set must be empty before `DeleteStackSet`, which also succeeds for one that is gone already.

An instance can have parameter values of its own, the `ParameterOverrides` of `CreateStackInstances` and
[`UpdateStackInstances`](https://docs.aws.amazon.com/AWSCloudFormation/latest/APIReference/API_UpdateStackInstances.html).
An `UpdateStackSet` leaves them. A request without the list leaves them too, while one with it sets the values it
gives, keeps those it names with `UsePreviousValue` and takes every other back to the stack set's value.
`UpdateStackInstances` deploys the stack set as it is now to instances that are there, and is refused with
`StackInstanceNotFoundException` where it names a Region without one of them. Of organizational units it reaches the
accounts that are in them now. `DescribeStackInstance` returns the overrides, `NoEcho` ones masked. An override is
recorded also where its deployment fails or is cancelled, and dropped with the parameter when a template without it is
deployed. A name the template does not declare is passed over.

An operation works through its Regions one after the other, those of `RegionOrder` first, and through the
accounts of each. Where more accounts of a Region fail than `FailureToleranceCount` or
`FailureTolerancePercentage` allows, none by default, the operation ends `FAILED` and the accounts and Regions
left are `CANCELLED`; with `RegionConcurrencyType` `PARALLEL` the other Regions are still worked through. With
`ConcurrencyMode` `SOFT_FAILURE_TOLERANCE`, `MaxConcurrentCount` accounts are begun with together before their
failures count. An operation whose failures are tolerated is `SUCCEEDED`, with their number in
`StatusDetails.FailedStackInstancesCount`, and `ListStackSetOperationResults` tells how it went in each account
and Region. An automatic deployment goes everywhere, and is `FAILED` where one instance fails.

[`StopStackSetOperation`](https://docs.aws.amazon.com/AWSCloudFormation/latest/APIReference/API_StopStackSetOperation.html)
stops an operation from a second request while the one that started it waits for its instances. It is `STOPPING` until
the instance in progress is done and `STOPPED` then, and every instance not begun with is `CANCELLED`. Stopping a
`STOPPED` operation again changes nothing, and one that ended otherwise is refused with `InvalidOperationException`. A
stack whose stack set operation is stopped fails and rolls back.

An instance that failed to deploy or was cancelled is `OUTDATED`, and one that was never begun with has no
`StackId`. The next `CreateStackInstances` or `UpdateStackInstances` for it, or `UpdateStackSet`, deploys it. One
whose stack could not be deleted is `INOPERABLE`: an `UpdateStackSet` that can't update it is `FAILED` but updates the others.

`ListStackSets` takes a `Status` of `ACTIVE` or `DELETED` and lists both without one. A deleted stack set is
listed for as long as a deleted stack can still be described
(`FLOCI_SERVICES_CLOUDFORMATION_DELETED_STACK_RETENTION_SECONDS`, 30 seconds by default), and not after a restart.
`ListStackSets`, `ListStackInstances`, `ListStackSetOperations`, `ListStackSetOperationResults` and
`ListStackSetAutoDeploymentTargets` return pages of `MaxResults`, 100 at most and by default.

An operation that was running when Floci stopped is `FAILED` after the restart, and the stack set
takes new operations. Instances it had not finished are not in `ListStackInstances`, or have the
status from before the operation.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_CLOUDFORMATION_ENABLED` | `true` | Enable or disable the service |
| `FLOCI_SERVICES_CLOUDFORMATION_WAIT_CONDITION_HANDLE_TRANSPORT` | `s3` | Transport for new wait handles: `s3` or `http`; existing handles keep their transport (see [Wait Conditions](#wait-conditions)) |
| `FLOCI_SERVICES_CLOUDFORMATION_DELETED_STACK_RETENTION_SECONDS` | `30` | How long a deleted stack stays describable by its stack id and listed as `DELETE_COMPLETE` (see [Deleted Stacks](#deleted-stacks)) |
| `FLOCI_SERVICES_CLOUDFORMATION_PHYSICAL_IDS` | *(none)* | Physical ids for single VPCs, subnets, security groups, prefix lists, Elastic IPs and KMS keys of a stack, as comma-separated `ACCOUNT/REGION/STACK/LOGICAL_ID=ID` entries. See [Physical ids for literal references](#physical-ids-for-literal-references) |
| `FLOCI_SERVICES_CLOUDFORMATION_ALLOW_IGNORED_PROPERTIES` | `true` | Create a resource that sets a property Floci does not apply, naming it in the resource's status reason; `false` fails the resource instead (see [Properties Floci does not apply](#properties-floci-does-not-apply)) |

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

# Validate a template
aws cloudformation validate-template \
  --template-body file://template.yml \
  --endpoint-url $AWS_ENDPOINT_URL

# Deploy a stack
aws cloudformation create-stack \
  --stack-name my-stack \
  --template-body file://template.yml \
  --parameters ParameterKey=Env,ParameterValue=dev \
  --endpoint-url $AWS_ENDPOINT_URL

# Check status
aws cloudformation describe-stacks \
  --stack-name my-stack \
  --endpoint-url $AWS_ENDPOINT_URL

# Watch events
aws cloudformation describe-stack-events \
  --stack-name my-stack \
  --endpoint-url $AWS_ENDPOINT_URL

# Update
aws cloudformation update-stack \
  --stack-name my-stack \
  --template-body file://template.yml \
  --endpoint-url $AWS_ENDPOINT_URL

# Delete
aws cloudformation delete-stack \
  --stack-name my-stack \
  --endpoint-url $AWS_ENDPOINT_URL

# Create a change set
aws cloudformation create-change-set \
  --stack-name my-stack \
  --change-set-name my-change-set \
  --template-body file://template.yml \
  --endpoint-url $AWS_ENDPOINT_URL

# List change sets
aws cloudformation list-change-sets \
  --stack-name my-stack \
  --endpoint-url $AWS_ENDPOINT_URL

# Describe a change set
aws cloudformation describe-change-set \
  --stack-name my-stack \
  --change-set-name my-change-set \
  --endpoint-url $AWS_ENDPOINT_URL

# Delete a change set
aws cloudformation delete-change-set \
  --stack-name my-stack \
  --change-set-name my-change-set \
  --endpoint-url $AWS_ENDPOINT_URL
```

## Lambda + SQS Event Source Mapping

Deploy a Lambda function wired to an SQS queue as a single stack:

```yaml
# template.yml
Resources:
  MyQueue:
    Type: AWS::SQS::Queue
    Properties:
      QueueName: my-queue

  MyFunction:
    Type: AWS::Lambda::Function
    Properties:
      FunctionName: my-function
      Runtime: nodejs22.x
      Handler: index.handler
      Role: arn:aws:iam::000000000000:role/lambda-role
      Code:
        ZipFile: |
          exports.handler = async (event) => {
            console.log(JSON.stringify(event));
          };

  MyESM:
    Type: AWS::Lambda::EventSourceMapping
    Properties:
      FunctionName: !Ref MyFunction
      EventSourceArn: !GetAtt MyQueue.Arn
      Enabled: true
      BatchSize: 10
```

```bash
aws cloudformation create-stack \
  --stack-name my-lambda-sqs-stack \
  --template-body file://template.yml \
  --endpoint-url $AWS_ENDPOINT_URL
```

!!! note "Dependency ordering"
    Use `!Ref MyFunction` (not a plain string) for `FunctionName` so CloudFormation
    provisions the function before the event source mapping.
