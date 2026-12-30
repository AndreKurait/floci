# SSM

**Protocol:** JSON 1.1 (`X-Amz-Target: AmazonSSM.*`)
**Endpoint:** `POST http://localhost:4566/`

With IAM enforcement enabled, authorization failures return `AccessDeniedException`
with HTTP 400, as the AWS common errors reference gives it, including denied `iam:PassRole` checks.
Parameter validation and missing-resource errors retain their own status codes.

## Supported Actions

### Parameter Store

| Action | Description |
|---|---|
| `PutParameter` | Create or update a parameter |
| `GetParameter` | Get a single parameter by name, optionally `name:version` or `name:label` |
| `GetParameters` | Get multiple parameters by name, with the same `name:version` and `name:label` selectors |
| `GetParametersByPath` | Get all parameters under a path prefix |
| `DeleteParameter` | Delete a parameter |
| `DeleteParameters` | Delete multiple parameters |
| `GetParameterHistory` | List all versions of a parameter |
| `DescribeParameters` | List parameters with optional filters |
| `LabelParameterVersion` | Attach a label to a specific version |
| `UnlabelParameterVersion` | Remove labels from a specific version |
| `AddTagsToResource` | Tag a parameter, a document (by name), an association (by ID) or a customer patch baseline, picked by `ResourceType` |
| `ListTagsForResource` | List tags on a parameter, a document or an association |
| `RemoveTagsFromResource` | Remove tags from a parameter, a document or an association |
| `PutResourcePolicy` | Attach or update the resource policy of an Advanced-tier parameter or of the OpsItem group |
| `GetResourcePolicies` | List the resource policy attached to one of them |
| `DeleteResourcePolicy` | Remove its resource policy |

`GetParameters` returns successful parameters alphabetically by `Name`, preserving
the selected versions and labels.

`CreateDocument` and `CreateAssociation` keep their `Tags`. A document's tags are also returned in
the `DocumentDescription` of `CreateDocument`, `UpdateDocument` and `DescribeDocument`, and in each
`ListDocuments` entry. With IAM enforcement on, the tag calls are checked against the resource their
`ResourceType` and `ResourceId` name: `document/<name>`, `association/<id>` or `parameter/<name>`
without its leading `/`. `CreateDocument` is checked against `document/<name>`, and `CreateAssociation` against the
association and the `document/<name>` its `Name` gives.

`CreateAssociation` also runs a document another account shared with the caller through
`ModifyDocumentPermission`, given in `Name` by its ARN. With IAM enforcement on, the caller's policy must allow
that ARN. A document the owner did not share is `InvalidDocument`. `SharedDocumentVersion`, `$DEFAULT`, `$LATEST`
or `$ALL`, is kept with the share and returned by `DescribeDocumentPermission`, `$DEFAULT` where the owner names none.
The other account reads that version alone, or any with `$ALL`, through `GetDocument` and `DescribeDocument`, which take
the ARN too; another one is `InvalidDocumentVersion`, as a version that does not exist, and `DescribeDocument` leaves out
`LatestVersion` where the latest one is not shared.

`DescribeParameters` includes the stored parameter's `ARN` in each metadata entry, matching
`GetParameter`. This applies to filtered and paginated results as well.

`DescribeParameters` and `GetParameterHistory` report `LastModifiedUser`, the ARN of the caller whose
`PutParameter` wrote the version, as `GetCallerIdentity` names it: an IAM user, a role session's
`assumed-role` ARN, or the account root for credentials no IAM identity holds. Each history entry keeps
its own writer, and a refused overwrite leaves the current one. Versions Floci wrote itself, such as
CloudFormation's `AWS::SSM::Parameter` and key pair parameters, and versions stored by older Floci
versions, have no `LastModifiedUser`.

Retained flat-name parameters from older Floci versions expose canonical
`parameter/<name>` ARNs on reads without a `PutParameter` overwrite. Normalization
preserves the ARN's partition, region and account, along with the parameter's value,
version, tags and history. Refresh cached Terraform outputs or policies that consumed
the old malformed ARN; malformed policy resources do not grant access to the canonical ARN.
The tagging actions still accept that old `parameter<name>` form as `ResourceId` when it names
the request's partition, region and account, and read it as `parameter/<name>`.

`PutParameter` removes leading and trailing spaces from `Name` before it validates and stores it,
as AWS does; a tab, newline or other whitespace is not removed. The name must then consist of
letters, numbers, `.`, `-`, `_` and the `/` separator, so a colon or an interior space fails with
a `ValidationException`. Parameters stored under invalid names by older Floci versions can
still be read, restored during CloudFormation rollback and deleted.
A request without a `Name` or a `Value`, or with an empty `Value`, fails with a `ValidationException`
and stores nothing.

`GetParameter`, `GetParameters`, `GetParameterHistory`, `LabelParameterVersion` and
`GetParametersByPath` remove leading and trailing ASCII spaces from the requested name
or path before lookup, labeling or pagination. An interior space fails the complete
request with `ValidationException` unless the name addresses a stored parameter, or the
path contains stored descendants, in the caller's account and region. This exception
preserves access to legacy Floci data; it does not allow new names with interior spaces.
Secret-reference authorization uses the trimmed name;
ARN, version and label selectors retain their normal scope and permission checks.
Missing batch names are returned in `InvalidParameters` after this trimming. History
and path pagination tokens work with either the padded or canonical name.

`GetParameter` and `GetParameters` remove leading and trailing ASCII spaces from each
requested name before lookup and secret-reference authorization. An interior space fails
the complete request with `ValidationException`. ARN, version and label selectors retain
their normal scope and permission checks. Missing batch names are returned in
`InvalidParameters` after this trimming.

`GetParametersByPath` supports `Type` and `KeyId` entries in `ParameterFilters`, with `Equals`
(the default) or `BeginsWith`. Values within one filter combine with OR; multiple
filters combine with AND. Filtering also applies to public AMI parameters and
respects `Path`, `Recursive`, and region selection. Unknown or missing keys and keys
not allowed for this action are rejected with `InvalidFilterKey`.
`Label` filters accept only `Equals` and return the stored versions carrying the requested
labels, including older versions. Moving or removing a label changes subsequent results.
The same OR/AND rules apply to label filters, and a version matching several requested
labels appears only once. Type and KeyId filters match the labeled version's metadata.
Public AMI parameters have no stored labels and are excluded from label queries.
`MaxResults` and `NextToken` paginate the matching versions in name/version order; queries
without a label filter continue to return the latest version of each parameter.

`PutParameter` without a `Name` or a `Value` is refused with `ValidationException`, naming each one left out.

### Patch baseline configuration

| Action | Description |
|---|---|
| `CreatePatchBaseline` | Store a customer baseline's approval rules, patch lists, repository sources and tags |
| `GetPatchBaseline` | Read customer configuration and patch-group bindings |
| `UpdatePatchBaseline` | Change supplied fields, or replace optional configuration with `Replace=true` |
| `DeletePatchBaseline` | Delete an unused customer baseline; registered patch groups must first be removed |
| `DescribePatchBaselines` | Page through predefined and customer identities with `OWNER`, `OPERATING_SYSTEM` and `NAME_PREFIX` filters |
| `GetDefaultPatchBaseline` | Return the account's default for an operating system, falling back to the predefined baseline. With IAM enforcement on, it is authorized on that baseline's ARN, `patchbaseline/<id>` in the caller's account |
| `RegisterDefaultPatchBaseline` | Select a customer baseline as the account's default for its operating system |
| `RegisterPatchBaselineForPatchGroup` | Bind a patch group to one customer baseline per operating system |
| `DeregisterPatchBaselineForPatchGroup` | Remove a patch-group binding |
| `GetPatchBaselineForPatchGroup` | Resolve a group's baseline or the operating-system default |
| `DescribePatchGroups` | Page through bindings with `NAME_PREFIX` and `OPERATING_SYSTEM` filters |

Customer baselines, defaults, tags and idempotency tokens use the existing SSM
storage mode and are isolated by account and region. `CreatePatchBaseline`
replays an identical client token and rejects a token used with different input.
Updates preserve the operating system and creation time. An ordinary update
preserves omitted fields; `Replace=true` requires a name and resets omitted
optional configuration. JSON timestamps use epoch seconds for strict SDK clients.
Debian and Ubuntu rules accept filters without date-based auto approval; supplying
`ApproveAfterDays` or `ApproveUntilDate` for those operating systems is rejected.

This implements configuration storage. It does not install or scan patches,
resolve repository package versions, or report managed-node patch compliance.
Predefined baselines retain the existing identity catalog; reading their full
approval policies or registering an AWS-owned baseline ARN is not implemented.

### Run Command

With IAM enforcement enabled, `SendCommand` checks its document ARN and every
explicit instance target. EC2 targets use `ec2:...:instance/<id>` resources;
hybrid managed nodes use `ssm:...:managed-instance/<id>`. The two implemented
AWS shell documents use AWS-owned document ARNs with an empty account field.
A document grant alone cannot authorize an instance, and an explicit deny on
either resource prevents submission.
An ID that is neither an instance's (`i-`) nor a managed node's (`mi-`) names no node to check, so `SendCommand`
refuses it with `ValidationException`, as AWS does. Without enforcement such an ID is taken.
A policy can name an instance by its ARN or by a tag, as in the
[Run Command guide](https://docs.aws.amazon.com/systems-manager/latest/userguide/run-command-setting-up.html):

```json
{
  "Version": "2012-10-17",
  "Statement": [
    {
      "Effect": "Allow",
      "Action": "ssm:SendCommand",
      "Resource": "arn:aws:ssm:*:*:document/*"
    },
    {
      "Effect": "Allow",
      "Action": "ssm:SendCommand",
      "Resource": "arn:aws:ec2:*:*:instance/*",
      "Condition": {"StringLike": {"ssm:resourceTag/Finance": ["WebServers"]}}
    }
  ]
}
```

The same node checks apply to the `InstanceId` of `CreateAssociation`, `UpdateAssociationStatus`,
`DescribeInstanceAssociationsStatus`, `DescribeEffectiveInstanceAssociations` and `DescribeInstancePatches`, to each
entry's of `CreateAssociationBatch`, and to each value of a `Targets` entry keyed `InstanceIds` that
`CreateAssociation`, `UpdateAssociation` or `SendCommand` gives. An `InstanceId` of neither form names no node; AWS
refuses it with a `ValidationException`, which Floci does not answer.
A `Targets` entry keyed by a tag (`tag:<key>`, `tag-key`) or a
resource group names no node until the command or association runs, so it is not checked
against node resources. Neither is an association on every node (`InstanceIds` with the value `*`):
State Manager's resources "are only enforced based on the passed-in request", as AWS's page
[Working with associations using IAM](https://docs.aws.amazon.com/systems-manager/latest/userguide/systems-manager-state-manager-iam.html)
says. The page names only `InstanceId` as a parameter that has a policy's instance enforced, so AWS may
not check the node IDs in an association's `Targets`; Floci checks each of them.

Custom documents retain `CreateDocument.Tags` and expose their own tags through
the document description and `ResourceType=Document` tagging APIs. Tags survive
document updates and storage reloads. A same-named parameter has separate tags.
The three document tagging APIs authorize the document ARN identified by `ResourceId`.
Command authorization reads `aws:ResourceTag/<key>` from each document and
`ssm:resourceTag/<key>` from each EC2 target. One target's tags cannot authorize
another target in the same command. Tag-selected `Targets`, hybrid-node tag
conditions and shared cross-account command documents remain unsupported.

| Action | Description |
|---|---|
| `RegisterManagedInstance` | Register an EC2 agent's RSA public key using that running instance's IMDS identity credentials |
| `UpdateInstanceInformation` | Register or update an SSM agent record for an instance. Does not create an EC2 instance or register the container with IMDS (see [Run Command Execution](#run-command-execution)) |
| `DescribeInstanceInformation` | Filter and paginate registered managed nodes in the caller's account and region |
| `SendCommand` | Create command invocations for target instances |
| `GetCommandInvocation` | Return a command invocation result |
| `ListCommands` | List command records, narrowed by `Filters` (`InvokedAfter`, `InvokedBefore`, `Status`, `ExecutionStage`, `DocumentName`) |
| `ListCommandInvocations` | List command invocation records, narrowed by the same `Filters` except `ExecutionStage`, which answers `InvalidFilterKey` as on AWS |
| `CancelCommand` | Cancel pending or in-progress command invocations |

### Session Manager

| Action | Description |
|---|---|
| `StartSession` | Start a session on a connected managed instance and return a stream URL and token |
| `ResumeSession` | Return a fresh stream token for an existing session |
| `TerminateSession` | End a session |
| `DescribeSessions` | List active sessions or session history for the caller's account and region |
| `GetConnectionStatus` | Report whether the target has an open agent control channel |

### Documents

| Action | Description |
|---|---|
| `CreateDocument` | Create a document with its content, type and tags |
| `GetDocument` | Get a document's content, the default version or the one `DocumentVersion` names |
| `DescribeDocument` | Get a document's description, tags included |
| `UpdateDocument` | Store new content as the next document version; unchanged content is refused with `DuplicateDocumentContent` |
| `DeleteDocument` | Delete a document with every version, or the one version `DocumentVersion` names, whose number no later version takes; the default version and a document that is still shared are refused with `InvalidDocumentOperation`. Floci keeps no version names, so a `VersionName` is refused with `InvalidDocument` and deletes nothing |
| `ListDocuments` | List documents, filtered by `Filters` or `DocumentFilterList` |
| `ModifyDocumentPermission` | Share a document with other accounts, or stop sharing it |
| `DescribeDocumentPermission` | List the accounts a document is shared with |

Floci also serves AWS-managed documents, which a client references without creating them. `DescribeDocument`
and `GetDocument` answer them, `ListDocuments` lists them under `Owner` `Amazon`, and `CreateDocument` refuses
their names with `InvalidDocumentName`.

| AWS-managed document | Type | Behaviour |
|---|---|---|
| `AWS-UpdateSSMAgent` | `Command` | The document State Manager associates to update the agent. A node whose own agent holds a message gateway connection retrieves the document and association and runs the update itself. For every other matching managed instance, Floci upgrades (or downgrades when `allowDowngrade=true`) the instance's `AgentVersion`, records execution targets and compliance status, and marks disallowed downgrades `Failed` / `NON_COMPLIANT`. |
| `AmazonInspector-ManageAWSAgent` | `Command` | The document that installs or uninstalls the Amazon Inspector Classic agent, as its `Operation` parameter says. A stack can associate it, and `SendCommand` takes it. The content is Floci's own: a node whose agent runs it only prints the operation, as Floci provides no such agent. |

With IAM enforcement on, creating an Automation runbook whose content names its `assumeRole` as a role ARN also needs
`iam:PassRole` on that role for `ssm.amazonaws.com`, as AWS checks it at creation. The content is read as JSON, or as
YAML when `DocumentFormat` is `YAML`. A runbook
parameter there, such as `{{ AutomationAssumeRole }}`, names no role until the automation starts, so creating the
runbook checks none. Floci does not run automations yet, but with IAM enforcement on a `StartAutomationExecution`
request is checked first: for a runbook AWS owns, such as `AWS-RestartEC2Instance`, it needs `iam:PassRole` for
`ssm.amazonaws.com` on the role the request gives the runbook's role parameter, as the Automation Runbook Reference
describes it. A role ARN written with `{{global:ACCOUNT_ID}}` in place of the account is checked in the account the
request is made in.

### Associations and Compliance

| Action | Description |
|---|---|
| `CreateAssociation` | Associate a document with an instance or with targets (`InstanceIds`, `tag:<key>`, `tag-key`) and, for `AWS-UpdateSSMAgent`, evaluate matching managed instances immediately unless `ApplyOnlyAtCronInterval` is `true` |
| `DescribeAssociation` | Get an association by ID, or by document name and instance, including `Overview` counts and execution timestamps |
| `UpdateAssociation` | Change an association's name, document version, targets, parameters or schedule, raise its version, and re-evaluate unless `ApplyOnlyAtCronInterval` is `true` |
| `DeleteAssociation` | Delete an association by ID, or by document name and instance, along with its execution history |
| `ListAssociations` | List associations, filtered by `AssociationFilterList` |
| `StartAssociationsOnce` | Run one or more existing associations immediately on demand |
| `DescribeAssociationExecutions` | List recorded executions for an association, with `ExecutionId`, `Status` and `CreatedTime` filters |
| `DescribeAssociationExecutionTargets` | List per-instance target results for an association execution |
| `DescribeInstanceAssociationsStatus` | List the latest association execution status for a managed instance |
| `ListComplianceItems` | List `Association` compliance items (`COMPLIANT` / `NON_COMPLIANT`) derived from the latest execution targets |
| `ListResourceComplianceSummaries` | Aggregate compliance counts and severities per managed instance |

`CreateAssociation` resolves `Name` against the AWS-managed documents as well as the caller's own, so an
association to `AWS-UpdateSSMAgent` needs no document of its own. Only a managed `Command` document takes that
path; a managed session document still answers `InvalidDocument`. Per-node State Manager execution, `MaxErrors`
enforcement, and compliance reporting are simulated for `AWS-UpdateSSMAgent` associations (other documents remain
control-plane only without fabricating per-node compliance). Both `rate(...)` and `cron(...)` schedules are
evaluated from persisted association state (surviving restarts); `ApplyOnlyAtCronInterval` requires a `cron(...)`
expression. Each instance's latest `AssociationStatus` and `AssociationOverview` are reflected in
`DescribeInstanceInformation` and recomputed when an association is deleted.

A node's own agent finds its associations by the same targets. The key of node IDs is `InstanceIds` or `instanceids`; a
target Floci does not resolve, a resource group's say, names no node.

### Service settings and maintenance windows

| Action | Description |
|---|---|
| `GetServiceSetting` | Get a service setting's value, or its default when it was never changed |
| `UpdateServiceSetting` | Change a service setting's value |
| `ResetServiceSetting` | Return a service setting to its default |
| `DescribeMaintenanceWindows` | Always returns an empty list; maintenance windows are not modeled |

The service settings Floci knows are `/ssm/documents/console/public-sharing-permission`,
`/ssm/parameter-store/default-parameter-tier`, `/ssm/parameter-store/high-throughput-enabled`,
`/ssm/managed-instance/activation-tier` and the Default Host Management Configuration's
`/ssm/managed-instance/default-ec2-instance-management-role`, which reads `$None` until a role is named. With IAM
enforcement on, naming that role also needs `iam:PassRole` on it. `SettingId` takes either the bare ID or the setting's ARN
(`arn:<partition>:ssm:<region>:<account>:servicesetting/ssm/...`), as the Terraform
`aws_ssm_service_setting` resource sends it. An unknown setting ID is refused with
`ServiceSettingNotFound`. An ARN is refused with `ValidationException`, as AWS does, when it is
malformed, its resource does not start with `servicesetting`, or it names a partition, service,
region or account other than the request's.

A stack's `AWS::SSM::ServiceSetting` sets one of them, whatever value it has; `Ref` returns the ARN. Deleting the
resource resets the setting to its default, and a create that is rolled back puts back the value it found.

With IAM enforcement on, a setting call is checked against the setting's ARN, `servicesetting/ssm/...`, whether
`SettingId` gives the bare ID or the ARN, and a tag call naming an OpsMetadata object by its `ResourceId` against
`opsmetadata/<id>`, with or without the ID's leading `/`: botocore's documented example ARN of each drops the ID's
leading `/`.

EC2 `RegisterManagedInstance` requires a valid SigV4 request signed with the
instance identity role credentials from IMDS. The credentials must identify the
running instance in the request's account and region. Signature verification
applies even when global signature validation is disabled. These credentials
receive no general IAM or SSM permissions.

Registration is part of Default Host Management Configuration, so it requires the
`/ssm/managed-instance/default-ec2-instance-management-role` service setting to name a
role for the account and Region; while the setting is `$None`, the request is refused
with `AccessDeniedException`. With IAM enforcement on, the call needs no identity-policy
Allow, since the identity credentials carry none, but the account's service control
policies and any explicit Deny still decide it. Its context carries `ssm:NodeAccountId`,
the instance's account, and `ssm:NodeOrgId`, that account's organization, so an SCP keyed
on either decides which nodes may register.

The EC2 agent supplies its instance ID as `Fingerprint`, `PublicKeyType=Rsa` and an RSA `PublicKey` of at
least 2048 bits, encoded as base64 X.509 DER or a `PUBLIC KEY` PEM block. The existing lowercase
`rsa` key type remains supported; other spellings and key algorithms are rejected.
Registration uses the existing SSM storage mode, and an identical retry preserves
the registration time. It does not mark the agent online; that requires its
subsequent `UpdateInstanceInformation` heartbeat. Activation-based hybrid
registration and managed-instance role token issuance are not implemented here.

With IAM enforcement on, the `UpdateInstanceInformation` heartbeat is checked on the
node its `InstanceId` names: the EC2 instance's ARN for an `i-` ID, the managed node's
(`managed-instance/`) for an `mi-` ID. An EC2 instance's heartbeat is accepted only from
that instance's own IMDS credentials, its instance profile's or its identity role's. Their
signature is verified even when global signature validation is disabled, and the call is
evaluated with that session's policies. A heartbeat that names no `InstanceId` is refused.
A managed node's heartbeat is checked by IAM alone, because Floci issues no managed-node
credentials. With enforcement off, every heartbeat is stored as before.

### Inventory

| Action | Description |
|---|---|
| `PutInventory` | Report inventory for a registered managed node |
| `ListInventoryEntries` | Read, filter and page one inventory type on a managed node |

Inventory belongs to the registering account and region. Each upload replaces the
reported types and preserves other types. An unchanged `ContentHash` and schema version
retain the previous content while refreshing `CaptureTime`, matching SSM Agent's
optimized uploads. A hash-only upload with no matching stored content fails with
`ItemContentMismatchException`; an explicit empty content list clears that type's entries.

The software-inventory agent's `AWS:*` types and `Custom:*` types are supported. Custom
inventory allows 20 types per account and region and requires consistent attribute casing.
Values remain strings. Invalid batches leave the previous inventory intact.
The SSM storage setting controls persistence across restarts.

This implements inventory upload and entry reads. Inventory collection scheduling,
compliance item contexts, inventory aggregators and custom-schema deletion are not
implemented by these actions. AWS's full attribute-schema and
daily byte-quota validation are not modeled. A successful upload does not prove a
State Manager document executed.

### Inventory resource data sync

| Action | Description |
|---|---|
| `CreateResourceDataSync` | Configure asynchronous inventory export to S3 |
| `ListResourceDataSync` | Page through configurations and their last attempt/success statuses |
| `DeleteResourceDataSync` | Stop future exports while preserving existing S3 objects |

`SyncToDestination` creates an inventory baseline and exports subsequent uploads.
Each type is written as JSON lines at
`<prefix>/<type>/accountid=<account>/region=<region>/resourcetype=ManagedInstanceInventory/<instance>.json`.
Rows include `resourceId`, `captureTime` and `schemaVersion`. Empty inventory content
overwrites that type's object with an empty body. Hash-only refreshes export the
retained content with the new capture time.

Configurations and acknowledged inventory revisions use the SSM storage mode.
Failed writes retain their error and the prior successful-sync time; the worker
retries after the destination or policy is repaired. Success is recorded only
after all pending writes complete. There are five configurations per account and
region. Deletion, reset and shutdown wait for in-flight exports to finish.

With S3 auth or IAM enforcement enabled, delivery evaluates the SSM service
principal against the bucket policy for `s3:GetBucketAcl` and `s3:PutObject`,
including the source account, sync ARN, SigV4 signing version and
`bucket-owner-full-control` ACL. Service-to-service network context is redacted;
the worker does not inherit the caller's transport or source IP.
A bucket that encrypts by default with SSE-KMS takes a report only where the policy of its key lets
`ssm.amazonaws.com` `kms:GenerateDataKey` for the sync, as the key policy of the user guide's
[walkthrough](https://docs.aws.amazon.com/systems-manager/latest/userguide/inventory-resource-data-sync.html)
does: S3 asks AWS KMS for the key as Systems Manager, with the sync's `aws:SourceArn` and
`aws:SourceAccount`. An AWS managed key's policy lets in no service, so such a bucket takes none.
Cross-account destinations require the existing S3 global bucket namespace.
The destination must be in the same partition and must not use S3 Object Lock.

The worker interval defaults to 1,000 ms and is configurable with
`FLOCI_SERVICES_SSM_RESOURCE_DATA_SYNC_INTERVAL_MS`. Organizations data sharing and `AWSKMSKeyARN` are explicitly unsupported.
Single-account `SyncFromSource` metadata is described below.
Collection and scheduling require a running SSM agent and an association. Resource
data sync exports the inventory that managed nodes actually report.

### CloudFormation inventory destinations

`AWS::SSM::ResourceDataSync` owns a real SSM inventory sync. `Ref` returns `SyncName`;
the AWS schema defines no `Fn::GetAtt` attributes. Both the legacy top-level S3
destination fields and nested `S3Destination` are supported. Combining them fails
before creating a sync.

Creation reads the actual SSM status using the AWS provider's initial two-second
callback and bounded ten-second retries. `Successful` and `InProgress` satisfy
resource admission; `Failed` fails creation and removes the new sync. Admission
does not establish that inventory was exported: inspect the sync status and S3
objects for that result.

Destination properties are create-only. A replacement requires a new `SyncName`,
creates it before retiring the previous sync, and honors rollback and retention.
Changing a destination while keeping its custom name fails without modifying the
old sync. Stack deletion stops future exports and preserves existing S3 objects.
Explorer `SyncSource` and KMS-encrypted delivery remain unsupported.

### ec2messages Agent Protocol

| Action | Description |
|---|---|
| `GetMessages` | Agent polls for pending command messages |
| `AcknowledgeMessage` | Agent acknowledges receipt of a command message |
| `SendReply` | Agent reports command output and status |

### ssmmessages control channel

The stock agent uses `CreateControlChannel` and a signed WebSocket
`OpenControlChannel` at `/v1/control-channel/{managed-node-id}`. Both handshakes
verify SigV4, session credentials and IAM authorization. A one-use token binds
the connection to its account, region, node and caller. EC2 instance credentials
can open only their own node's channel.

The channel carries the agent's binary job, acknowledgement and result messages,
and the Session Manager session starts and terminations described below.

### Session Manager

| Action | Description |
|---|---|
| `StartSession` | Start a session on a managed node whose agent holds a control channel; returns `SessionId`, `StreamUrl` and a one-use `TokenValue` |
| `ResumeSession` | Return a new `TokenValue` and `StreamUrl` for an active session |
| `TerminateSession` | End a session: both data channels receive `channel_closed` and the agent is told over its control channel |
| `DescribeSessions` | List `Active` or `History` sessions in the caller's account and region, with the documented filters and pagination |
| `GetConnectionStatus` | `connected` while the node's agent holds an authenticated control channel |

`StartSession` requires a registered node in the caller's account and region whose
agent holds an authenticated control channel; otherwise it fails with
`TargetNotConnected`. The session starts on the agent as the agent's
`interactive_shell` message with the Session document's content and the resolved
parameter values; the agent substitutes the parameters itself. Session IDs have the
documented `prefix-random-suffix` form, where the prefix is the caller's user name,
role session name, federated user name or `root`.

Session documents: a stored `DocumentType` `Session` document of the caller's account,
or one of the built-in definitions of `AWS-StartNonInteractiveCommand` (`command`, and
`separateOutputStream`, `true` or `false`, default `false`, passed to the agent's shell properties so it
delivers stderr and the exit code apart from stdout) and `AWS-StartInteractiveCommand` (`command`),
`AWS-StartPortForwardingSession` (`portNumber`, default `80`, and `localPortNumber`) and
`AWS-StartPortForwardingSessionToRemoteHost` (adds `host`). An omitted `DocumentName`
uses the account's stored `SSM-SessionManagerRunShell`, or the documented defaults
(a `Standard_Stream` shell without logging, KMS encryption or Run As) when there is
none. The built-in definitions are Floci's; `GetDocument` and `ListDocuments` do not
return them. `String` parameters take one value and `StringList` parameters a list;
undeclared parameters, missing required parameters and values outside
`allowedValues` or `allowedPattern` fail with `ValidationException`.

With IAM enforcement enabled, `StartSession` checks the document ARN (AWS-owned
documents have an empty account field) and the target's `ec2:...:instance/<id>` or
`ssm:...:managed-instance/<id>` ARN. `ResumeSession` and `TerminateSession` check
`ssm:...:session/<session-id>`; `GetConnectionStatus` checks the selected node ARN,
and `DescribeSessions` checks `*`.

The data channel is `/v1/data-channel/{session-id}?role=publish_subscribe` on the
ssmmessages endpoint. The agent calls `CreateDataChannel` (SigV4, unscoped
`ssmmessages:CreateDataChannel`) for a one-use token, then opens the signed WebSocket
and sends `OpenDataChannel` with it; EC2 instance credentials can open only their own
node's sessions. The client opens the `StreamUrl` and sends the `TokenValue` in its
`OpenDataChannel` frame. A client upgrade may carry a SigV4 signature (headers or a
presigned URL), which must then verify for the session's account. Both sides are
authorized for `ssmmessages:OpenDataChannel` on the session ARN. Tokens are valid for
60 seconds and only once; a reconnecting client calls `ResumeSession`.

The `StreamUrl` is `wss://ssmmessages.<region>.<dns-suffix>/v1/data-channel/<session-id>?role=publish_subscribe`
when `StartSession` reached the regional AWS host name, and the same path on the
host the request addressed otherwise (`ws://` without TLS).

The service relays the agent's and the client's binary messages unchanged; the
handshake, acknowledgements, sequence numbers, retransmission and payloads are
end to end between them. It reads the agent's `agent_session_state`, which is
addressed to the service and not relayed, sends `pause_publication` to the agent
while no client is attached and `start_publication` when one attaches, and buffers
at most 256 messages (4 MiB) in each direction until both are attached. When the
agent reports the session finished (`agent_task_complete` on its control channel,
acknowledged with `agent_task_acknowledge`) the client receives `channel_closed`
with the agent's output and the session moves to `History` as `Terminated`.

Not implemented: idle and maximum session duration timeouts, session logging to
S3 or CloudWatch Logs, `JustInTime` access, the `Failed` status, session tags and
`ssm:resourceTag/aws:ssmmessages:session-id` conditions, and session preferences
applied to sessions that name another document. KMS-encrypted sessions are relayed
unchanged but not tested.

## Document versions

`DescribeDocument` returns `CreatedDate` as numeric epoch seconds, so AWS SDK
clients can decode descriptions of current and retained document versions.

New documents default to version 1. `UpdateDocument` publishes a new latest version
without changing the default. `UpdateDocumentDefaultVersion` selects an existing
numeric version; `GetDocument` and `DescribeDocument` resolve an omitted selector
or `$DEFAULT` to that selection, `$LATEST` to the newest version, and a number to
that retained version. Descriptions report the default and latest separately.

The selection survives storage reloads. Older stored documents without a default
field retain their previous effective default, the latest version at migration.
Content missing from legacy history is not recreated: a reference can exist while
`GetDocument` and `DescribeDocument` cannot return that version's content.
Changing the default does not schedule State Manager execution.

## CloudFormation patch baselines

`AWS::SSM::PatchBaseline` creates backing SSM configuration. `Ref` and `Fn::GetAtt Id`
return its baseline ID. Updates keep that ID unless `OperatingSystem` changes;
omitted optional policy fields reset through `UpdatePatchBaseline` with `Replace=true`.
Patch groups and template-owned tags are reconciled, and deletion deregisters the
baseline's groups before deleting it. Replacement honors `UpdateReplacePolicy`.

`DefaultBaseline: true` registers the baseline on creation or a false-to-true update.
As in AWS's resource handler, false does not unregister it, and an unchanged true does
not overwrite a default selected outside the stack. This resource configures patching;
it does not run Patch Manager or prove that managed nodes installed patches.

## State Manager associations

Association create, describe, list, update and delete operations store and return the
configuration. A running SSM agent discovers its configuration through
`ListInstanceAssociations`, fetches the selected version with `GetDocument`, and executes
the document using its own plugins and schedule. Of a document another account shared it runs
the default version, whichever one the association names, and an association whose document
cannot be read is listed with an empty `Checksum`, so that it fails alone. Discovery supports legacy instance
associations, `InstanceIds` targets, and live EC2 tag targets in the caller's account
and region.

New associations remain `Pending` until an agent reports execution through
`UpdateInstanceAssociationStatus`, or, for `AWS-UpdateSSMAgent`, until Floci evaluates it for
the matching nodes whose own agent holds no message gateway connection (see
[Associations and Compliance](#associations-and-compliance)). A node whose agent is connected
runs that document itself, so Floci neither changes its `AgentVersion` nor records an execution
for it, and an association reaching both kinds of node stays `Pending` until each has succeeded
or one has failed. Reports retain each node's association version,
status and execution date. One successful target does not complete other pending
targets. Older reports cannot overwrite newer executions, and a delayed progress
report cannot undo a completed execution at the same date. An updated association
requires reports for its new version.

These agent APIs do not provide centralized dispatch, concurrency/error budgets,
resource-group target resolution, or compliance aggregation: what an agent reports is shown on
the association and by `ListInstanceAssociations`, not in `DescribeAssociationExecutions` or
the compliance lists. Association creation
alone does not prove that a document ran or inventory was collected. The Run Command
execution paths below are separate.

CloudFormation `AWS::SSM::Association` creates that backing configuration and returns
its ID through both `Ref` and `Fn::GetAtt AssociationId`. Document references, target
conditions, parameters, schedules and rate controls are resolved from the template.
Updates preserve the association ID, except a changed legacy `InstanceId` replaces
the association. Failed updates restore the previous configuration; replacement
retention and stack deletion operate on the owned association.

`ApplyOnlyAtCronInterval`, `AssociationDispatchAssumeRole`, `AutomationTargetParameterName`,
`CalendarNames`, `OutputLocation`, `ScheduleOffset`, `SyncCompliance`, `Tags` and
`WaitForSuccessTimeoutSeconds` are not yet supported by this CloudFormation owner.
Nonempty declarations fail before creating or changing an association. Omit the
execution wait only when successful configuration creation is the intended contract.

`UpdateAssociation.Name` selects the new document without changing the association ID.
The requested document version is validated against that document before any stored
fields change. Changing the document without a version selects its `$DEFAULT`, so a
numeric version from the previous document cannot carry over. Missing documents or
invalid versions leave the association unchanged.

Updates replace the optional `AssociationName`, `Parameters`, `ScheduleExpression`,
`MaxErrors`, `MaxConcurrency`, `ComplianceSeverity` and `ApplyOnlyAtCronInterval` values. Include their current
values in the request to retain them; omitting them clears the previous configuration.

`AssociationVersion` provides optimistic concurrency: an explicit version must match
the current association version, otherwise the update fails with
`InvalidAssociationVersion`. Omitting it or passing `$LATEST` permits the update.
The check and write are atomic, so concurrent requests for the same explicit version
cannot both overwrite the association.

## Use Session Manager with a Linux EC2 guest

1. Enable [TLS](../configuration/tls.md) on Floci. Launch a Linux guest in EC2 Docker mode with the
   stock Amazon SSM Agent installed. Attach an instance profile with `AmazonSSMManagedInstanceCore`
   so the agent can sign requests with the instance credentials from IMDS.
2. In `/etc/amazon/ssm/amazon-ssm-agent.json`, point `Ssm.Endpoint` and `Mgs.Endpoint` at the Floci HTTPS
   endpoint the guest can reach, for example `https://host.docker.internal:4566`.
   Set `Mds.Endpoint` to the same URL if the agent also uses `ec2messages`.
   Set `SSL_CERT_FILE=/etc/floci-ca-bundle.pem` in the agent service environment and restart the agent.
3. Install the AWS CLI and a Session Manager plugin with support for `AWS_SSM_PLUGIN_ADDITIONAL_STREAM_HOSTS`.
   Set that variable to the hostname or IP address in the client's Floci endpoint, without the port.
   For HTTPS, trust the Floci CA in both tools. On Linux, use `AWS_CA_BUNDLE` for the CLI and
   `SSL_CERT_FILE` for the plugin. See [TLS client configuration](../configuration/tls.md#quick-start).
4. Use credentials in the guest's account and select the guest's region. Run `get-connection-status` first.
   Once the response says `connected`, start a shell.

```bash
export AWS_SSM_PLUGIN_ADDITIONAL_STREAM_HOSTS=localhost
export AWS_CA_BUNDLE="$PWD/floci-root-ca.pem"
export SSL_CERT_FILE="$AWS_CA_BUNDLE"
export FLOCI_ENDPOINT=https://localhost:4566
export INSTANCE_ID=i-0123456789abcdef0

aws --endpoint-url "$FLOCI_ENDPOINT" --region us-east-1 ssm get-connection-status \
	--target "$INSTANCE_ID"
aws --endpoint-url "$FLOCI_ENDPOINT" --region us-east-1 ssm start-session \
	--target "$INSTANCE_ID"
```

With IAM enforcement on, `ssm:StartSession` requires permission on both the target and the session document, and
`ssm:GetConnectionStatus` on the target: the EC2 instance of an `i-` target, the managed node of an `mi-` one, the
prefixes the guide tells them apart by. A target of neither, such as an ECS container's, is not checked.
If the caller omits `DocumentName`, grant access to `document/SSM-SessionManagerRunShell` in the
caller's account and request region, even when the document has yet to be created. Grant the other
Session Manager actions the caller uses. For a client that signs its stream upgrade, grant
`ssmmessages:OpenDataChannel` on the session ARN.

### Limit users to their own sessions

Floci tags each session it starts as AWS does. `aws:ssmmessages:target-id` holds the instance ID, and
`aws:ssmmessages:session-id` holds the `aws:userid` of the caller that started the session. A policy can use either
tag to choose the sessions a user can resume, join and end:

```json
{
  "Version": "2012-10-17",
  "Statement": [
    {
      "Effect": "Allow",
      "Action": ["ssm:TerminateSession", "ssm:ResumeSession", "ssmmessages:OpenDataChannel"],
      "Resource": "*",
      "Condition": {
        "StringEquals": {"ssm:resourceTag/aws:ssmmessages:session-id": "${aws:userid}"}
      }
    }
  ]
}
```

AWS applies the tags only when the ID holds Unicode letters, digits, spaces and `_ . : / = + - @ \`. A role session
name can also hold a comma, and a session started under such a name has no tags. A session stored by an earlier
version of Floci has none either.

### Session documents and transport

When `DocumentName` is omitted, `StartSession` uses the account's `SSM-SessionManagerRunShell` document
if it exists in the request region. Otherwise it starts a standard shell with default settings.
An explicit `DocumentName` must exist. Custom documents use the `Session` type and schema `1.0`.
Floci accepts `Standard_Stream` and `Port` documents, with `String` and `StringList` parameters.

| AWS-owned document | Behaviour |
|---|---|
| `AWS-StartSSHSession` | Carries SSH to the guest. The guest needs an SSH server and its own SSH credentials. |
| `AWS-StartPortForwardingSession` | Forwards a local TCP port to a port on the guest. |
| `AWS-StartPortForwardingSessionToRemoteHost` | Forwards a local TCP port to a host and port that the guest can reach. |

The Session Manager plugin opens the stream URL returned by Floci. The URL uses the address and
port of the caller's API endpoint. Its scheme is `ws` for HTTP and `wss` for HTTPS. The agent uses the
`ssmmessages` control and data channels on its configured endpoint.

The Session Manager plugin calls `ResumeSession` when it reconnects after losing its connection.
`ResumeSession` issues a new token for the existing session ID.
The message gateway keeps live channels and tokens in memory. Restarting Floci ends live sessions.
With an SSM storage mode that persists metadata, completed session records survive restart and
recovered active records appear as `Failed`.

Session Manager supports Linux EC2 guests. Windows guests, hybrid managed nodes, interactive command
documents, KMS session encryption, and S3 or CloudWatch session logging are outside the supported scope.

## Run Command Execution

`DescribeInstanceInformation` supports `InstanceIds`, `AgentVersion`, `PingStatus`,
`PlatformTypes` and `ResourceType` through modern `Filters` and the deprecated
`InstanceInformationFilterList` wire shape. Values within a filter are alternatives;
different keys must all match. Unknown or foreign managed-node IDs fail with
`InvalidInstanceId`. Known EC2 nodes that are stopped, shutting down or terminated
are omitted. A registered external agent does not require a Floci EC2 record.
A node whose agent has not pinged for ten minutes, twice its five-minute interval, has the
`PingStatus` `ConnectionLost` until it pings again. `SendCommand` still accepts it, and the command waits for delivery.

Listings default to 10 items and accept `MaxResults` from 5 to 50. Follow
`NextToken` for more results; tokens are scoped to the account, region and filters.
Mixing the two filter shapes, invalid keys or values, and foreign tokens fail.
Activation, association, IAM role, source and tag filters are not implemented;
they return `UnsupportedOperation` rather than ignoring the requested selection.

`SendCommand`, `CreateAssociation` and `UpdateAssociation` hold each parameter value to the rules the document
version sets for it: `allowedValues`, `allowedPattern` (the whole value has to match), `minChars`, `maxChars`,
`minItems` and `maxItems`. A value outside them is refused with `InvalidParameters`.

`SendCommand` takes either `InstanceIds` or `Targets` with the key `InstanceIds`, also written `instanceids` as in the
Run Command guide. A target's values are node IDs. A command whose targets name no managed node ends at once as
`Success` with the details `NoInstancesInTag`, as on AWS. Tags, resource groups and `*` as targets return
`UnsupportedOperation`: they name no node that IAM enforcement could check.

By default, `SendCommand` requires a registered managed node. Execution requires
a running SSM agent; commands wait for delivery while it is stopped. Floci delivers the selected Command document through the agent's `ssmmessages`
channel. The agent executes its own plugins and reports their output and status.
Stopping the agent prevents execution even when its EC2 container is still running.

Commands capture the selected document version and content at submission. Changing
or deleting the document afterward does not change queued work. Built-in
`AWS-RunShellScript` and `AWS-RunPowerShellScript` documents and stored JSON/YAML
Command documents use this path. Public parameter values remain string lists in
command metadata; delivery converts them to the document's declared `String` or
`StringList` type. Missing required parameters, unknown parameters and malformed
values fail before command creation. The agent performs plugin-specific validation.

Use a document step's name as `GetCommandInvocation.PluginName` when it has multiple
steps. The built-in shell documents are schema 1.2 documents, as in AWS: their one step is
their plugin, `aws:runShellScript` or `aws:runPowerShellScript`. Results remain separate for each step. A document completion summary may arrive
before its final plugin replies; those replies fill in missing results without
reopening the finished command or overwriting completed steps with older progress.
Inline output retains the first 24,000 characters of stdout and 8,000 of stderr.

`TimeoutSeconds` supplies the delivery allowance, from 30 to 2,592,000 seconds and
3,600 by default. The execution allowance contributes to `ExpiresAfter`: shell
documents accept `Parameters.executionTimeout` from 1 to 172800 seconds, defaulting
to 3,600. Custom documents use their declared execution-timeout parameter when
present, otherwise the 3,600-second service default. Each plugin's execution timer
is enforced by the agent. Internal CodeDeploy hook budgets remain separate.

Without an agent's terminal reply before `ExpiresAfter`, active invocations become
`TimedOut` with `StatusDetails: Delivery Timed Out`. Execution timeout requires the
agent's timeout result. Expired work is not delivered after reconnection. Delivery
timeouts are counted separately from execution failures in command metadata.

`CancelCommand` cancels work immediately if it has never been sent. Sent work becomes
`Cancelling` until the agent reports a terminal result; cancellation is delivered
through the same authenticated channel. Queued commands and cancellation state use
the selected SSM storage backend. A replacement connection recovers pending work.
While a node has an authenticated gateway connection, its legacy polls return no
commands. Closing an older connection cannot release a replacement connection's
ownership; once the current connection closes, legacy polling can resume queued work.

The older `ec2messages` polling path uses `EC2WindowsMessageDeliveryService.*` or
`AmazonSSMMessageDeliveryService.*` targets and plain JSON payload strings. Its queues
and message correlations remain in memory; visibility retries and recovery of those
legacy queues are not implemented. Agents before 2.0.755 key a schema 2.x step's result
in `SendReply` by the step's action and name the step in the result; Floci records it
for that step. A reply without `documentStatus` records plugin results but does not
finish the command.
Run Command concurrency/error budgets and full document-schema constraints are also
not implemented.

### Direct execution compatibility mode

Set `FLOCI_SERVICES_SSM_DIRECT_COMMAND_EXECUTION_ENABLED=true` to retain direct
execution of `AWS-RunShellScript` in a Floci EC2 container, with that container's
privileges: unprivileged unless the operator allows privileged instances
([EC2: Instance Execution Model](ec2.md#instance-execution-model)). This mode bypasses the
SSM agent and cannot establish that agent startup or network transport works.
It writes a private executable script, preserves the requested working directory,
and records output, exit status and timing. Unsupported targets use agent delivery, as does an
instance of another Region than the request's: its command waits for an agent in the Region of the
request and is never run in its container.
If Docker's completion notification is delayed, a finished command keeps its recorded
exit status and output. Running or indeterminate commands still time out, and guest
execution deadlines remain enforced.

Managed-node registration is independent of EC2 and IMDS. `UpdateInstanceInformation`
stores a managed-node record; it does not create an EC2 instance or install IMDS.
Launch an instance with EC2 `RunInstances`, an instance profile and an image that
starts the agent to exercise the normal credential and network paths.

EC2 `RegisterManagedInstance` requests must bind the request body to their SigV4 signature.
An explicit payload hash must match the body; `UNSIGNED-PAYLOAD` is rejected for this
registration path. Sequential or concurrent identical retries preserve the first stored
registration and its timestamp.

### Image promotion check

The development image workflow runs `.github/scripts/smoke-ssm-agent.py` before
promoting `dev`. It uses the unmodified stock agent, instance-profile credentials
and verified TLS to collect inventory, run a versioned multi-step document, preserve
a native script failure, cancel a running process, and recover after an agent stop.
An undelivered command must expire without creating its side effect, including after
restart. API and container cleanup must restore the daemon's original footprint.

The check uses a generic Amazon Linux container. Native AMI boot and application
fleet workflows require separate integration tests.

## Request bodies

Every request body of an operation Floci serves is checked against botocore's Systems Manager
request shapes, vendored by `tools/aws/regen_ssm_shapes.py`, before it is read; an operation Floci
does not serve is answered with `UnsupportedOperation` whatever its body holds. A boolean member
given anything but a JSON boolean or the text `true` or `false` in any case, such as
`"Overwrite": 1` or `"Recursive": 1`, is refused with `SerializationException`, so it cannot
overwrite a parameter or walk a path as `true` while its condition key, such as `ssm:Overwrite` or
`ssm:Recursive`, carries no value. `"WithDecryption": "TRUE"` decrypts, and asks for `kms:Decrypt`,
as `true` does. A structure, list or map of the wrong kind is refused the same way, so
`"AccountIdsToAdd": "444444444444"` gets `Expected list or null`. Systems Manager's own wording for
this error has not been measured; Floci answers as KMS's JSON deserializer was measured to,
`NUMBER_VALUE can not be converted to a Boolean` for a number. A `SendCommand` parameter value
that is not a list, such as `"executionTimeout": "5"`, gets the same `Expected list or null` before
the document's parameters are checked. Agent and registration requests that botocore's model does
not have, such as `UpdateInstanceInformation`, are not checked.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_SSM_ENABLED` | `true` | Enable SSM and its `ec2messages` and `ssmmessages` routes |
| `FLOCI_SERVICES_SSM_DIRECT_COMMAND_EXECUTION_ENABLED` | `false` | Enable direct container execution for compatibility; bypasses the SSM agent |
| `FLOCI_SERVICES_SSM_MAX_PARAMETER_HISTORY` | `5` | Number of parameter versions retained per parameter |
| `FLOCI_STORAGE_SERVICES_SSM_MODE` | *(global default)* | Storage mode override for SSM (`memory`, `persistent`, `hybrid`, `wal`) |
| `FLOCI_STORAGE_SERVICES_SSM_FLUSH_INTERVAL_MS` | `5000` | Flush interval for `hybrid`/`wal` storage modes (milliseconds) |

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

# Store parameters
aws ssm put-parameter --endpoint-url $AWS_ENDPOINT_URL \
  --name /app/db/host --value "localhost" --type String

aws ssm put-parameter --endpoint-url $AWS_ENDPOINT_URL \
  --name /app/db/password --value "secret" --type SecureString

# Retrieve
aws ssm get-parameter --endpoint-url $AWS_ENDPOINT_URL \
  --name /app/db/host

aws ssm get-parameters-by-path --endpoint-url $AWS_ENDPOINT_URL \
  --path /app/ --recursive

# Delete
aws ssm delete-parameter --endpoint-url $AWS_ENDPOINT_URL \
  --name /app/db/host

# Run a shell command on a Floci EC2 instance
aws ssm send-command --endpoint-url $AWS_ENDPOINT_URL \
  --instance-ids i-0123456789abcdef0 \
  --document-name AWS-RunShellScript \
  --parameters commands='["echo hello"]'
```

## Public AMI Parameters

AWS publishes AMI id lookup parameters under `/aws/service/ami-amazon-linux-latest/` and EKS
optimized node AMI lookup parameters under `/aws/service/eks/optimized-ami/` in every account,
and tools such as Terraform, Karpenter and eksctl read them without any setup. Floci answers the
documented Amazon Linux 2 and Amazon Linux 2023 names from its EC2 image catalog across supported
architectures and Kubernetes versions, so `GetParameter`, `GetParameters` and `GetParametersByPath`
resolve them to the catalog's AMI ids. As on AWS they are read-only and belong to no account,
so they do not appear in `DescribeParameters`.

Each recommended EKS optimized AMI path also has a `recommended/release_version` leaf, which
the EKS managed node group Terraform module reads by default. As on AWS its value is the
Kubernetes patch version and the AMI build date, such as `1.34.1-20230315`: the patch version
Floci runs for that Kubernetes version and the catalog image's creation date.

Floci also answers the Amazon Linux 2023 ECS optimized AMI `recommended/image_id` and
`recommended` parameters under `/aws/service/ecs/optimized-ami/`. The image ID points to
the catalog's x86_64 Amazon Linux 2023 image. The `recommended` value is JSON with the
matching image ID and name; its ECS agent and runtime versions are `unknown` because
the catalog image is synthetic and does not represent an installed ECS runtime.

Canonical's Ubuntu Server AMI parameters under `/aws/service/canonical/ubuntu/server/`
resolve too, by version or codename, each at `stable/current`:

- `26.04`/`resolute` and `24.04`/`noble`: amd64 and arm64, `ebs-gp3`
- `22.04`/`jammy` and `20.04`/`focal`: amd64, `ebs-gp2`

```bash
aws ssm get-parameter --name /aws/service/ami-amazon-linux-latest/al2023-ami-kernel-default-x86_64
aws ssm get-parameter --name /aws/service/eks/optimized-ami/1.31/amazon-linux-2023/x86_64/standard/recommended/image_id
aws ssm get-parameter --name /aws/service/eks/optimized-ami/1.31/amazon-linux-2023/x86_64/standard/recommended/release_version
aws ssm get-parameter --name /aws/service/ecs/optimized-ami/amazon-linux-2023/recommended/image_id
aws ssm get-parameter --name /aws/service/canonical/ubuntu/server/24.04/stable/current/amd64/hvm/ebs-gp3/ami-id
```

## Secrets Manager References

`GetParameter` and `GetParameters` answer `/aws/reference/secretsmanager/<secret-id>` from
Secrets Manager, so an application, an ECS task secret or a CodeBuild `parameter-store`
variable can read a secret through Parameter Store.
The answer is a `SecureString` with the secret's value and ARN and `Version` 0, and
`SourceResult` carries the Secrets Manager `GetSecretValue` result as a JSON string, without
`secretBinary` for a binary secret. A
`:<version-id>` or `:<staging-label>` suffix, such as `:AWSPREVIOUS`, selects a version and is
echoed as `Selector`. As on AWS, `WithDecryption` must be true, and a missing secret is
`ParameterNotFound`; `GetParameters` lists a reference it cannot answer in `InvalidParameters`.
With IAM enforcement on, the caller also needs `secretsmanager:GetSecretValue` on the secret,
and a refusal fails the whole call with a `ValidationException`, as it does on AWS. The user
guide says "If you reference a Secrets Manager secret in a Parameter Store parameter, and you
don't have permission to access that secret, then the reference fails", and the Amazon ECS
developer guide lists `secretsmanager:GetSecretValue` as "Required if [...] your Systems Manager
Parameter Store parameter is referencing a Secrets Manager secret".
A secret encrypted with a customer managed key also needs `kms:Decrypt` on that key, as
[reading the secret itself](secrets-manager.md#the-secrets-kms-key) does, refused the same way. The key is that of the
version the value was read from; a secret or version deleted in the meantime is refused too.
`tools/aws/fetch_ssm_secret_references.py` vendors both pages, with the reserved path and the
two operations that read a reference, and the IAM tables take the check from them.

```bash
aws ssm get-parameter --name /aws/reference/secretsmanager/my-app/api-key --with-decryption
```

## Parameter ARNs

A parameter's ARN is `arn:<partition>:ssm:<region>:<account>:parameter/<name without leading slash>`
for both a top-level name such as `db-host` and a path such as `/app/db/host`, as on AWS.
The CloudFormation `Arn` attribute of an `AWS::SSM::Parameter` is the same ARN, and
`AddTagsToResource`, `ListTagsForResource` and `RemoveTagsFromResource` accept it as `ResourceId`
when it names the request's partition, region and account; an ARN naming another one fails with
`InvalidResourceId`. An ECS container secret's `valueFrom` accepts it too.

`GetParameter` and `GetParameters` accept the returned ARN, optionally followed by
`:version` or `:label`, for parameters in the caller's account and request region.
Batch reads keep unresolved inputs in `InvalidParameters` in their original form.
An ARN whose resource is `parameter//<name>` names `//<name>`, never `/<name>`.
ARNs naming another account, region or partition never resolve to a same-name local
parameter. Cross-account shared parameters are not modeled. Secrets Manager
references continue to use `/aws/reference/secretsmanager/<secret-id>`, not a
parameter ARN.

## Parameter Resource Policies

`PutResourcePolicy`, `GetResourcePolicies` and `DeleteResourcePolicy` take the parameter ARN as
`ResourceArn`. Only an Advanced-tier parameter can have a policy, and it has at most one; a
`SecureString` encrypted with the default `aws/ssm` key cannot have one.
`PutResourcePolicy` returns the policy's `PolicyId` and `PolicyHash`; updating or deleting the
policy takes both, and a hash that is no longer current fails with
`ResourcePolicyConflictException`. A policy over 1024 bytes fails with
`ResourcePolicyLimitExceededException`, and a document that is not a JSON object with
`MalformedResourcePolicyDocumentException`. An overwriting `PutParameter` keeps the policy, and
is refused with `ResourcePolicyInvalidParameterException` when it would leave the policy on a
parameter that could not take one; deleting the parameter removes it. With IAM enforcement on, the three actions are checked against
the parameter `ResourceArn` names, and the policy decides together with the caller's own policies, as
[Resource-based policies](iam.md#resource-based-policies) says. Floci does not create the AWS RAM
resource share AWS makes for a shared parameter.

They also take the Region's OpsItem group, `arn:aws:ssm:<region>:<account>:opsitemgroup/default`, whose policy
[lets other accounts work with OpsItems](https://docs.aws.amazon.com/systems-manager/latest/APIReference/API_PutResourcePolicy.html).
Floci has no OpsItems, so that policy is stored only.

[`AWS::SSM::ResourcePolicy`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-ssm-resourcepolicy.html)
gives one of them its policy. A resource that has one already fails the create. An update changes the document under the
same `PolicyId`, a failed one puts the earlier document back, and a delete leaves a policy that someone else attached
later. `Ref` returns `<policy ID>|<resource ARN>`, the type's identifier, since the page doesn't say what it returns.

## Parameter Types

All AWS parameter types are accepted: `String`, `StringList`, `SecureString`.
An overwrite that omits `Type` keeps the parameter's stored type, as on AWS.
AWS requires `Type` when a parameter is created. Floci differs here: a create without a
`Type` is accepted and stored as a `String`.

`PutParameter` encrypts a `SecureString` with Floci's KMS under the parameter's key
(`alias/aws/ssm` when none was given), with the encryption context `PARAMETER_ARN` set to the
parameter's ARN, as AWS does. A read without `WithDecryption` (`GetParameter`, `GetParameters`,
`GetParametersByPath`, `GetParameterHistory`) returns that ciphertext, the same one on every read
of a version, and KMS `Decrypt` with that context returns the plaintext. With `WithDecryption`
the plaintext is returned: Parameter Store has KMS decrypt the value, which is the key's use
`GetKeyLastUsage` reports.

With `FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED=true`, a read with `WithDecryption` needs the
caller's `kms:Decrypt` on the key, whichever of the four reads it is. The AWS KMS developer guide:
"When you use WithDecryption, Parameter Store calls the AWS KMS Decrypt operation on your behalf",
and "To decrypt either type of SecureString parameter value, the user needs kms:Decrypt
permission". The request is checked as one Parameter Store makes for the caller, with
`kms:ViaService` naming Parameter Store's endpoint in the Region and
`kms:EncryptionContext:PARAMETER_ARN` the parameter's ARN, against the caller's policies and the
key's. A caller without it gets `AccessDeniedException` with status 400, as the Systems Manager
user guide gives the error. The `aws/ssm` key needs no `kms:Decrypt` of a caller of its account: the
user guide says it "grants Decrypt permission to all IAM principals in the AWS account", and its key
policy holds the statement the KMS developer guide gives an AWS managed key, letting them use it
through Parameter Store ([KMS](kms.md#aws-managed-keys)). An explicit Deny in the caller's policies
still refuses the read, and a caller of another account is refused. A key KMS refuses to use, disabled
or pending deletion, fails the read with `InvalidKeyId` and KMS's message ("Parameter Store
returns an InvalidKeyId exception with a detailed error message from AWS KMS"), and
`GetParameters` lists such a parameter in
`InvalidParameters` instead: "A SecureString whose KMS key is disabled or deleted is listed in
InvalidParameters instead". Which reads need what, when, and the context
come from the generated table's `forwarded` entries ([IAM](iam.md)), from the developer guide's
Parameter Store page (`tools/aws/fetch_ssm_kms_permissions.py` vendors its sentences).

An [API Gateway](api-gateway.md) `AWS` integration reading a parameter is checked the same way, as the
role its `credentials` name, or as the request's signer where they pass the caller through: the role
or the signer needs `kms:Decrypt` on the key, and `secretsmanager:GetSecretValue` on the secret a
[Secrets Manager reference](#secrets-manager-references) names, decided with the keys the secret
gives, its tags as `aws:ResourceTag` among them. The `aws/ssm` key is decided by its key policy, as
for a signer: a role of its account needs no `kms:Decrypt` of its own, an explicit Deny in the
role's policies refuses the read, and a role of another account is refused. An integration with no
`credentials` is checked for neither.

!!! note
    The encryption applies to what the API returns, not to storage: Floci saves each
    `SecureString` version's plaintext alongside its ciphertext, so the plaintext stays readable in
    the persisted state files.

    A `KeyId` that Floci's KMS cannot use, which AWS would refuse on `PutParameter`, is accepted,
    and such a parameter is returned unencrypted. So is a value over KMS's 4096-byte limit, and a
    parameter version stored before Floci encrypted `SecureString` values. A read with
    `WithDecryption` returns such a value as stored where KMS holds no key by that `KeyId`; one KMS
    holds but refuses, such as a disabled key, fails the read with `InvalidKeyId` as above.

    AWS encrypts every Advanced `SecureString` with the AWS Encryption SDK, so its value is the
    SDK's encrypted message. Floci encrypts an Advanced value up to 4096 bytes with a plain KMS
    `Encrypt` instead, the same as a Standard one.

## Parameter Store Change events

Like AWS, Floci publishes a `Parameter Store Change` event (`source: aws.ssm`) to the account's
**default** EventBridge bus after a successful parameter write, so a rule matching `aws.ssm` fires
from Parameter Store activity. `resources` holds the parameter ARN, and the event carries the
account and region of the call.

| Call | Events | `detail` |
|---|---|---|
| `PutParameter`, new name | one `Create` | `operation`, `name`, `type`, and `description` when set |
| `PutParameter` overwriting an existing name | one `Update`, even when the value is unchanged | as for `Create` |
| `DeleteParameter` | one `Delete` | as for `Create` |
| `DeleteParameters` | one `Delete` per deleted name, none for a missing name | as for `Create` |
| `LabelParameterVersion` | one `LabelParameterVersion` per valid label it attaches or moves | as for `Create`, from the labelled version, plus `label`, `fromVersion` (the version the label left as a string, `""` for a new label) and `toVersion` |
| `UnlabelParameterVersion` | one `UnlabelParameterVersion` when it removes a label, none otherwise | as for `Create`, from the unlabelled version, plus `labels` (the labels removed), `fromVersion` (that version as a string) and `toVersion` (`""`) |

Parameters a CloudFormation stack creates or deletes publish the same events. A call that fails,
such as a `PutParameter` on an existing name without `Overwrite`, publishes nothing, and so do
`AddTagsToResource`, a label already on the requested version and an invalid label. Publishing
is best effort: a delivery failure is logged and never fails or undoes the write.

## Source resource data syncs

| Action | Description |
|---|---|
| `CreateResourceDataSync` | Store a single-account source configuration |
| `ListResourceDataSync` | List configurations of the requested sync type |
| `UpdateResourceDataSync` | Replace an existing source configuration |
| `DeleteResourceDataSync` | Delete the named configuration of the requested type |

`CreateResourceDataSync`, `ListResourceDataSync`, `UpdateResourceDataSync`, and
`DeleteResourceDataSync` manage `SyncFromSource` configurations with
`SourceType=SingleAccountMultiRegions`. Configurations are isolated by account and
Region, with at most five source syncs in each account and Region. The source
regions and supported flags round-trip; update replaces the source configuration,
preserves its creation time, and defaults an omitted `IncludeFutureRegions` to
`false`. Account options cannot change.

This is configuration metadata only: Floci does not collect or aggregate OpsData
for these sources, and does not report an export status. Organizations sources,
mixed source/S3-destination requests, and source syncs through CloudFormation are
unsupported. Omitted `SyncType` on list and delete selects `SyncToDestination`,
retaining existing compatibility; specify `SyncFromSource` for source configurations.
Named sync operations authorize the exact `resource-data-sync/<SyncName>` ARN;
listing authorizes `*`. All four operations support the `ssm:SyncType` IAM condition.

Existing `SyncToDestination` inventory exports remain available with their separate
five-sync limit. Source configurations are excluded from the export worker.
