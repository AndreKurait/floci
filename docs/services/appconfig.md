# AppConfig

Floci supports AWS AppConfig and AppConfigData for local configuration management.

Resources, name lookups, pagination and configuration-session tokens are isolated by
the calling account and region. Persisted records from older versions that did not
record a region remain available only in `floci.default-region`. New writes store
their region explicitly in all storage modes.

With IAM enforcement enabled, AppConfig and AppConfigData requests require the
caller's `appconfig:` permissions. Scoped policies use canonical resource IDs even
when the request uses names. Configuration sessions authorize both creation and
polling against the application/environment/configuration ARN; a denied poll does
not consume its token. Passing retrieval or monitor roles also requires
`iam:PassRole` for the AppConfig service. IAM enforcement remains disabled by default.

`GetEnvironment` retains the application and environment IDs resolved for authorization
and reads the environment by ID. Concurrent renames cannot redirect that request to
another environment; deletion of the selected environment returns not found.

Application, environment, configuration profile, hosted version and deployment requests accept
application and environment identifiers of up to 64 characters in the path and configuration
profile identifiers of up to 128. A longer one returns `BadRequestException`, naming each
identifier that is too long, before anything is looked up.

Tagged `CreateApplication` and `CreateDeploymentStrategy` requests also require
`appconfig:TagResource` on `application/*` or `deploymentstrategy/*` in the request's
partition, account and Region. Both the create action and tagging action evaluate
`aws:RequestTag` and `aws:TagKeys` conditions. An untagged create needs only its create
permission. This tag-on-create admission currently covers these two operations;
child-resource and deployment creation tags remain outside this admission scope.

## Management Plane (AppConfig)

The management plane allows you to create and manage applications, environments, configuration profiles, and hosted configuration versions.

Environment creation retains up to five monitor definitions, including the optional alarm role.
These definitions are returned by environment reads and monitored during rollout and final bake.
Deployment creation captures the selected profile's configuration name and location URI for subsequent deployment reads.
`DeploymentNumber` counts from 1 in each environment. An environment that already has deployments keeps their
numbers, and its next deployment follows the highest of them.
Hosted and S3 profiles default an omitted `Type` to `AWS.Freeform`. Other sources keep an omitted type unset.

Local runs can opt into faster deployment timing with
`FLOCI_SERVICES_APPCONFIG_DEPLOYMENT_TIME_SCALE`. The default `1.0` preserves the requested
rollout and bake durations. A value greater than zero and at most one multiplies both durations:
`0.001` runs a 30-minute rollout and 30-minute bake in 3.6 seconds.
Strategy and deployment responses retain their requested minute values; progress and completion
timestamps follow the scaled wall time. Alarm checks remain active during both phases.
A positive phase lasts at least one millisecond. Keep this setting fixed when resuming a persisted
run, since the configured scale also applies to its active deployments.

CloudFormation creates backing AppConfig resources. See [CloudFormation](#cloudformation)
for supported types, updates, deletion and property limitations.

The legacy `GetConfiguration` data-plane route accepts application, environment and profile names or IDs.
It returns only the deployed version, its content type and `Configuration-Version`; a matching
`ClientConfigurationVersion` returns HTTP 204 with no body. `ClientId` is required.

Hosted versions accept a case-sensitive `VersionLabel` of 1–64 characters containing at least
one non-numeric character. Labels are unique among versions still stored in the profile and
are returned by create, get and list. Deleting a version releases its label.
`LatestVersionNumber` checks the highest version currently stored (zero for an empty profile);
a mismatch returns `ConflictException` without creating a version. Version numbers continue
increasing after deletion and persist across restart. Lists support `MaxResults`, `NextToken`,
and exact or trailing-asterisk prefix label filters. A label filter excludes unlabeled versions.
Hosted deployment and validation requests accept a numeric version or an exact, case-sensitive
label within the selected profile. An unknown label returns `ResourceNotFoundException` before
assigning a deployment number or changing active content. Deployment start, get and list responses
return the numeric `ConfigurationVersion` and the selected version's `VersionLabel` when it has one.
Each deployment retains its captured label across restart, version deletion and later label reuse.
Older stored deployments without a captured label continue to omit it.

Both `CreateHostedConfigurationVersion` and `GetHostedConfigurationVersion` return a `VersionNumber`.
Pass that number as the optional `LatestVersionNumber` on your next `CreateHostedConfigurationVersion`
call for the same profile. If another writer has since created a version, Floci rejects the write
with `ConflictException` (HTTP 409).

Hosted versions can carry an optional `VersionLabel`, unique within their configuration profile.
Create and get return the label alongside the content. `ListHostedConfigurationVersions` accepts
an exact label or a prefix ending in `*` and returns matching versions across pages.
`StartDeployment` accepts a hosted version number or an exact label. Deployment details and summaries
return the resolved version number and its optional label. When `GetLatestConfiguration` serves new
content, its `Version-Label` header carries the stored label if one exists. Legacy `GetConfiguration`
returns the deployed numeric selector in `Configuration-Version`, preserving leading zeroes.
New deployments resolve labels at admission. Previously stored numeric selectors keep their original
meaning if a matching label is added later. An older deployment that stored only a nonnumeric label
has to be redeployed to establish its version. Deleting a hosted version frees its label for reuse.
Existing deployments keep their original version number.

### Supported Operations

- `CreateApplication`
- `GetApplication`
- `ListApplications`
- `UpdateApplication`
- `DeleteApplication`
- `CreateEnvironment`
- `GetEnvironment`
- `ListEnvironments`
- `UpdateEnvironment`
- `DeleteEnvironment`
- `CreateConfigurationProfile`
- `GetConfigurationProfile`
- `UpdateConfigurationProfile`
- `ValidateConfiguration`
- `ListConfigurationProfiles`
- `DeleteConfigurationProfile`
- `CreateHostedConfigurationVersion`
- `GetHostedConfigurationVersion`
- `ListHostedConfigurationVersions`
- `DeleteHostedConfigurationVersion`
- `CreateDeploymentStrategy`
- `GetDeploymentStrategy`
- `ListDeploymentStrategies`
- `UpdateDeploymentStrategy`
- `DeleteDeploymentStrategy`
- `StartDeployment`
- `StopDeployment`
- `GetDeployment`
- `ListDeployments` (`GET /applications/{ApplicationId}/environments/{EnvironmentId}/deployments`)
- `GetAccountSettings`
- `UpdateAccountSettings`
- `GetConfiguration` (deprecated by AWS in favor of the [data plane](#data-plane))

`GetConfiguration` accepts application, environment and configuration profile names or IDs, and requires
`client_id`. It returns the deployed version's content with its `Content-Type` and `Configuration-Version`;
feature flags are resolved as on the [data plane](#data-plane), including Ion for a caller that accepts it.
An exact resource ID takes precedence over another resource's name. If multiple resources in the
selected scope share a name, name lookup returns `BadRequestException`; use the intended resource's ID.
This also applies to the management operations and `StartConfigurationSession` that use these lookups.
For hosted configurations, a `client_configuration_version` equal to the deployed version returns HTTP 204 with an empty body
and `Configuration-Version`, without `Content-Type` or `Content-Length`.
An unchanged retained S3 version returns HTTP 200 with an empty body and its stored content type,
matching the observed S3 response. The AWS API reference documents HTTP 204 for matching versions generally.
An empty configuration
that the caller has not received still returns HTTP 200 and its stored content type.
A missing or undeployed environment returns `BadRequestException`; an unknown application or configuration profile
returns `ResourceNotFoundException`.
Hosted configurations and deployed S3 object versions are served. Other sources, including SSM,
are not retrieved; a version without stored content returns `ResourceNotFoundException`.

An S3 profile uses an `s3://bucket/key` URI or S3 object ARN as `LocationUri`, and an IAM
`RetrievalRoleArn`. The source must belong to the application's AWS partition. `StartDeployment`
retrieves the specified immutable object version before changing the active configuration. With IAM
enforcement enabled, the role must trust AppConfig and allow `s3:GetBucketVersioning` and
`s3:GetObjectVersion`; bucket policies, role boundaries, SCPs and version-specific object tags apply.
Cross-account buckets require `FLOCI_SERVICES_S3_GLOBAL_BUCKET_NAMESPACE=true`.
Missing versions, denied retrievals, unsupported storage classes and objects larger than 1 MB are rejected.
The admitted bytes persist with the profile, so readers and rollback keep working after the source is
deleted or retrieval permission changes. S3 configurations deployed before this support must be redeployed.
SSE-S3 is supported. SSE-KMS, SSE-C and mutable `null` object versions are not supported.

Profiles retain up to two `Validators`. Inline `JSON_SCHEMA` validators use draft-04 for free form
configuration, including local references, required fields, types, ranges and pattern properties.
Profile creation and update retain declarations after checking their shape, type and size. Schema
compilation is deferred until content validation, so malformed schemas can be stored but cannot
validate or deploy configuration. `StartDeployment`
validates the retrieved hosted or S3 version before creating a deployment or changing active content.
`ValidateConfiguration` performs the same validation without deploying and returns HTTP 204.
`StartDeployment` returns `ConflictException` when the version or the profile's validators change while they run.
`CreateHostedConfigurationVersion` runs none, as on AWS. Content that is not JSON is checked as a string. Feature
flags are not checked against AWS's own schema.

`UpdateConfigurationProfile` changes only supplied fields. An empty `Validators` list clears validation;
a schema update does not change already deployed bytes. CloudFormation updates replace mutable fields,
clear validators omitted from the template, and restore the prior schema on rollback. Stored validators
survive restart. External schema references are refused, and an inline schema is read as version 4 whichever version
its `$schema` names.
`CreateConfigurationProfile` and `UpdateConfigurationProfile` store a `KmsKeyIdentifier` and return it with the
`KmsKeyArn` built from it. Neither looks the key up, as on AWS: writing a hosted version is the first use of it. See
[Customer managed keys](#kms-keys).

Clearing `Description` with an empty string returns `Description: ""` in the update response.
The following `GetConfigurationProfile` response omits `Description`; other fields retain their values.

Hosted profiles also support `LAMBDA` validators naming a function ARN. Both validation and deployment
invoke the function with five string fields: `applicationId`, `configurationProfileId`,
`configurationVersion`, base64-encoded `content`, and `uri` set to `hosted`. The event uses the resolved
resource IDs and numeric hosted version. An ordinary return value, including `false` or an error-shaped
JSON object, succeeds; a Lambda function error refuses validation with `BadRequestException`.
With IAM enforcement enabled, the function's resource policy must allow `appconfig.amazonaws.com`
to invoke it. Source conditions receive the exact configuration-profile ARN and the calling account.

The validation wait has a 15-second budget, including invocation startup. A function already running
when that budget expires may finish later; its result cannot publish a deployment or active content.
Floci tracks at most 32 outstanding validator invocations per process and refuses reset while any remain.
Explicit process shutdown requests worker interruption and waits up to five seconds for them to drain;
that shutdown behavior is separate from an ordinary validation timeout. Lambda validation of external
configuration sources is not supported.

`UpdateEnvironment` and `UpdateDeploymentStrategy` apply only the mutable fields present in a native
PATCH request. Omitted fields retain their values; an empty description or monitor list clears that
field, and a zero duration or final bake time is stored. The whole request is validated before the
stored record is replaced. Persistent and WAL storage publish each replacement after the atomic write
succeeds; hybrid storage retains asynchronous durability. Updates preserve resource IDs, environment state, strategy names and
`ReplicateTo`, and survive storage reloads. Predefined strategies cannot be updated.

`UpdateEnvironment` accepts the application and environment by ID or name. The PATCH operations do not change rollout behavior or environment state spelling.
CloudFormation continues to replace all mutable properties, including clearing omitted template fields.

With IAM enforcement enabled, these PATCH requests check their own action and concrete resources:
both the application and environment for `UpdateEnvironment`, and the custom strategy for
`UpdateDeploymentStrategy`. Every supplied monitor `AlarmRoleArn` also needs `iam:PassRole` for
AppConfig. Omitting monitors reuses stored roles without another PassRole check; an empty list passes
no role. Environment and strategy resource-tag conditions are not implemented by this change.

`CreateEnvironment` keeps up to five `Monitors`, each a CloudWatch `AlarmArn` with an optional IAM role
`AlarmRoleArn`, as the API reference's `Monitor` has them, and environment reads return them; an environment created
without monitors returns none. More than five monitors, a monitor
without `AlarmArn`, or an `AlarmRoleArn` that is not an IAM role ARN, returns `BadRequestException`.

The update operations change only what the request holds. `UpdateEnvironment` requires an `AlarmRoleArn` for each
monitor, as AWS does. `UpdateConfigurationProfile` refuses a `Type`; an empty `Validators` list or an empty
`KmsKeyIdentifier` clears what the profile has. A profile's `KmsKeyArn` is built from the identifier.

Applications, environments, configuration profiles and deployment strategies retain their tags.
Create-time tags and later `TagResource`/`UntagResource` changes are returned by
`ListTagsForResource` and supplied to IAM resource-tag conditions. Tags must be a map of strings.
Unsupported resource types are not silently accepted as tag stores.

### Deletion protection

`UpdateAccountSettings` turns deletion protection on and sets its period (15 to 1440 minutes, 60 by default) for the
account in the Region. `DeleteEnvironment` and `DeleteConfigurationProfile` then refuse a resource that
`GetLatestConfiguration` or `GetConfiguration` read through within the period, unless it was created in the past hour.
`DeletionProtectionCheck` overrides the setting: `APPLY` always checks, including new resources, and `BYPASS` never
does. `VendedMetrics` is kept and returned; Floci publishes no AppConfig metrics.

`DeleteConfigurationProfile` refuses a profile that still has hosted configuration versions, whatever
`DeletionProtectionCheck` says. Delete the versions first.

### Permissions and deployments

With [IAM enforcement](iam.md#iam-enforcement-mode) on, `GetDeployment` and `StopDeployment` are checked on the
deployment's ARN, `application/<application id>/environment/<environment id>/deployment/<number>`, beside its
application and environment, as the Service Reference gives it; a number written with leading zeroes names the same
deployment. `GetHostedConfigurationVersion` and `DeleteHostedConfigurationVersion` are checked on the configuration
profile, `application/<application id>/configurationprofile/<profile id>`, which the Service Reference also gives as
the hosted version's ARN. The deprecated `GetConfiguration` is checked on the configuration profile it names, beside
the application and the environment, whether the request names each by its name or its id.

`StartDeployment` and `GetDeployment` return the deployed profile's name and location URI as
`ConfigurationName` and `ConfigurationLocationUri`. Deployments stored by earlier Floci versions did not
record them, so on those neither is set.
They also return the deployment strategy's `DeploymentDurationInMinutes`, `FinalBakeTimeInMinutes`,
`GrowthFactor` and `GrowthType` as the deployment started with them, and `ListDeployments` reports each
deployment with the profile name and strategy settings it recorded, also once its strategy is deleted.
A deployment stored by an earlier Floci version returns no strategy settings from `GetDeployment`, and
`ListDeployments` reports the strategy's current settings while the strategy exists.
Reading an older profile does not backfill its stored `Type`. `ListDeployments` reports `Type` `USER` for
every deployment, as AWS does, whatever the profile's own type.

Deployment status follows the recorded strategy: `DEPLOYING` for its rollout duration,
then `BAKING` at 100 percent for its final bake time, then `COMPLETE`. Background ticks,
get and list advance linear or exponential growth in steps across the rollout. Completion timestamps
include both durations, use the API's ISO 8601 format and survive restart, even after
the strategy is changed or deleted. A zero-duration rollout starts baking immediately;
zero rollout and bake durations complete immediately.

Configuration content still becomes available immediately to every client. Gradual
per-client delivery is not implemented; reported deployment
progress does not yet control which clients receive the configuration.

During rollout and final bake, an enabled monitor in `ALARM` or `INSUFFICIENT_DATA`
automatically restores the previous configuration and records `ROLLBACK_COMPLETED` and `ROLLBACK_STARTED`
events, in that order, newest first as AWS lists a deployment's events, with the alarm ARN and
`TriggeredBy: CLOUDWATCH_ALARM`. The rollback sets `CompletedAt`; that is unmeasured, and follows the restored
monitored-deployment check.
Disabled alarm actions suppress rollback. A background worker checks active deployments,
including after restart, so data-plane clients do not need to poll deployment status.
Completed deployments are no longer monitored.

Monitors must reference existing alarms in the deployment's account, region and partition.
With IAM enforcement enabled, `AlarmRoleArn` must identify a role in that account that
trusts AppConfig and permits `cloudwatch:DescribeAlarms`; a monitor without one cannot be read, so a deployment
to its environment is refused. Metric alarms can use an alarm
resource permission; composite alarms require `Resource: "*"`. This uses the role session's
ordinary policy, boundary and organization checks.

An `AlarmArn` that is not the ARN of a CloudWatch alarm, such as the name of an alarm in another alarm system, is
refused like a missing alarm. Set `FLOCI_SERVICES_APPCONFIG_ACCEPT_EXTERNAL_MONITORS=true` to deploy a template with
such a monitor unchanged. The monitor is stored and returned, but never stops a deployment. CloudWatch alarms are
checked as before.

An unreadable monitor is rejected before a deployment starts. If access is lost later,
Floci leaves progress unchanged, reports `BadRequestException` on progress reads, and
retries in the background. That failure handling is a local safeguard; exact AWS behavior
for mid-deployment permission revocation is not qualified. Explicit stop/revert bypasses
monitor reads, preserving recovery when the monitoring role is broken.
Monitoring consumes CloudWatch's reported state; it does not add support for
[unimplemented metric-math alarm evaluation](cloudwatch.md).

`StopDeployment` with `AllowRevert=true` returns an in-progress deployment as `ROLLED_BACK`
or a completed deployment as `REVERTED`, restoring the previous available configuration
for that environment and profile. Reverting a completed deployment preserves its original
`CompletedAt` timestamp. Rolling back an in-progress deployment on a user's request leaves `CompletedAt`
unset and records one `ROLLBACK_COMPLETED` event, `TriggeredBy: USER`, "Deployment rolled back by user request",
in front of the recorded events: AWS lists a deployment's events newest first, and a user stop is synchronous, with no
`ROLLBACK_STARTED`. Both behaviors are visible in the stop, get and list responses.
`StopDeployment` of a completed deployment without `AllowRevert` returns `BadRequestException`, "Deployment <number>
for App <application id> and Environment <environment id> cannot be stopped, it has a status of COMPLETE."
The operation rejects older deployments while a newer one is active, and rejects
completed deployments outside their 72-hour revert window.
If the previous hosted configuration version has been deleted, the stop is rejected
with `BadRequestException` before changing the active version or stopping the deployment.
Older persisted deployments without completion timestamps cannot be reverted because
that window cannot be verified.

Completed reverts preserve `StartedAt` and `CompletedAt`. They prepend a
`REVERT_COMPLETED` event with `TriggeredBy: USER` and the revert time, retaining all
recorded event history. Environment state aggregation, ordinary deployment start
and completion events, and event `ActionInvocations` fields remain unimplemented.

S3 configuration responses do not use a hosted `VersionLabel`; their opaque VersionId remains
the deployment and legacy configuration version.

`CreateApplication` without a `Name`, and `CreateDeploymentStrategy` without a `Name`, a `DeploymentDurationInMinutes`
or a `GrowthFactor`, are refused with `BadRequestException`, naming each one left out.

## Data Plane (AppConfigData) {#data-plane}

The data plane is used by applications to retrieve the active configuration for an environment and profile.

Newly delivered hosted content includes `Version-Label` only when its version has a label.
An empty hosted payload still carries its label when it is new to the session. An unchanged
poll returns an empty payload without that header and retains the resolved `Content-Type`.

### Supported Operations

- `StartConfigurationSession`
- `GetLatestConfiguration`

Missing applications, environments and profiles during session creation return HTTP 404 with
the SDK-modeled `ResourceType` and `ReferencedBy` fields. Polling after the application or
environment is deleted identifies the missing `Configuration` through `ConfigurationToken`,
without consuming the token. Starting a new session identifies the specific missing resource.

A session started with `RequiredMinimumPollIntervalInSeconds` refuses the token a poll hands back until that many
seconds after the poll, as AWS does: HTTP 400 `BadRequestException` "Request too early", with `Reason`
`InvalidParameters` and `Details.InvalidParameters.ConfigurationToken.Problem` `PollIntervalNotSatisfied`. The refusal
does not spend the token. A session started without it is not held to an interval.

Basic `AWS.AppConfig.FeatureFlags` profiles are returned in AWS retrieval-time JSON format.

Feature flags with variants are returned, as AWS does, in Amazon Ion (`application/ion; type=AWS.AppConfig.FeatureFlags`)
to a caller whose `Accept` header asks for it, as the AWS AppConfig Agent's does: the caller evaluates the variants'
rules against its own context (`?flag=name&context=key=value`). The layout is the one AWS documents for the agent's
[local development mode](https://docs.aws.amazon.com/appconfig/latest/userguide/appconfig-agent-how-to-use-local-development-samples.html#appconfig-agent-how-to-use-local-development-samples-multi-variant):
each flag with variants is a list of its variants, and each basic flag in the same profile is its retrieval-time JSON
as a string. Rules of the form `(eq $attribute "value")` are
encoded; a profile with any other rule is returned unchanged, as JSON, and Floci logs a warning, as it does for a
caller that does not accept Ion.

## Customer managed keys {#kms-keys}

A hosted configuration version is encrypted with the key its profile's `KmsKeyIdentifier` names when it is written, and
keeps that key when the profile names another later. What a deployment serves is encrypted with the key
`StartDeployment` names. A version, its list entry and a deployment return that key's `KmsKeyArn`; one named by an alias
returns the alias's ARN and stays with the key the alias named then.

- `KmsKeyIdentifier` is a key ID, an alias or the ARN of either. It applies to hosted configurations only: a profile of
  another source is refused with `BadRequestException`.
- `StartDeployment` of a version encrypted with such a key needs a `KmsKeyIdentifier`, and is refused with
  `BadRequestException` without one.
- The key has to be an enabled symmetric encryption key of the configuration's Region. AppConfig relays what AWS KMS
  answers for any other as a `BadRequestException`, and stores nothing. The version or the deployment is not
  readable while its key is disabled or pending deletion.
- A version or deployment stored by an earlier Floci version has no key and is read as before.

The points above hold with IAM enforcement on or off. With it enabled, the caller also needs these permissions on the
key, as the [user guide](https://docs.aws.amazon.com/appconfig/latest/userguide/appconfig-security.html) gives them:

| Operation | Needs on the key | Encryption context |
|---|---|---|
| `CreateHostedConfigurationVersion` | `kms:GenerateDataKey` | the version's ARN |
| `GetHostedConfigurationVersion` | `kms:Decrypt` | the version's ARN |
| `StartDeployment`, on the version's key | `kms:Decrypt` | the version's ARN |
| `StartDeployment`, on the key it names | `kms:GenerateDataKey` | the deployment's ARN |
| `GetLatestConfiguration`, `GetConfiguration` | `kms:Decrypt` | the deployment's ARN |

- A version's ARN is under `kms:EncryptionContext:aws:appconfig:hostedconfigurationversion:arn` and a deployment's under
  `kms:EncryptionContext:aws:appconfig:deployment:arn`.
- `aws:CalledVia` is `appconfig.amazonaws.com`. AWS does not document AppConfig's `kms:ViaService`, so Floci cannot
  decide a condition on it: an Allow that needs it does not hold, and a Deny on it does.
- A refused `GetLatestConfiguration` leaves its token usable, so the poll can be repeated once the caller may decrypt.
- The [AppConfig agent](lambda.md) of a function decrypts as the role it reads as.
- The guide names `GetLatestConfiguration` alone for the read of a deployment. That the deprecated `GetConfiguration`
  needs the same is Floci's choice. `ValidateConfiguration` asks for no permission on the key, as the guide names none.

## CloudFormation

Floci provisions these resource types:

- `AWS::AppConfig::Application`
- `AWS::AppConfig::Environment`
- `AWS::AppConfig::ConfigurationProfile`
- `AWS::AppConfig::DeploymentStrategy`
- `AWS::AppConfig::HostedConfigurationVersion`
- `AWS::AppConfig::Deployment`

For the first four types, `Ref` returns the AppConfig ID, which `Fn::GetAtt` also returns as `ApplicationId`, `EnvironmentId`,
`ConfigurationProfileId` and `Id`. `Fn::GetAtt` also returns a configuration profile's `KmsKeyArn` when the profile
has a `KmsKeyIdentifier`.

For a hosted version, `Ref` and `Fn::GetAtt VersionNumber` return the version number as a string.
CFN resource descriptions, resource lists, events and change-set previews expose the version number as
the public physical ID. Different profiles can both report `1` while their stored ownership remains distinct.
Use `StackName` for resource reads; numeric hosted IDs are not resolved by `PhysicalResourceId`-only stack lookup.
Its physical identity also includes its application and profile, so versions with the same
number in different profiles remain separate resources. Hosted version numbers increase
across concurrent creates, deletions and restarts. Older persisted data without a counter
starts above its highest remaining version.

Changing hosted content, content type, description or parent creates a new version.
Successful replacement deletes the old version unless `UpdateReplacePolicy: Retain`
keeps it; rollback deletes the new version and restores the original resource.
`DeletionPolicy: Retain` keeps a version when its stack removes it.
The hosted provider accepts `VersionLabel` and `LatestVersionNumber`; each is a replacement property.
An empty CloudFormation label creates an unlabeled version and remains an empty property in the stack template.
The locking token checks the highest currently stored version before creation. Failed creates consume no number;
a version created and then removed by rollback leaves an allocation gap. Outputs-only updates retain the version.

Deployment `Ref` and public physical IDs return the deployment number as a string. Resource descriptions,
lists, events and change-set previews use that number; deletion and rollback retain the full stored identity.

Deployment provisioning respects `floci.services.appconfig.enabled`. Disabling AppConfig
removes its Deployment provisioner from active CloudFormation routing.

Deployment creation waits for AppConfig's `COMPLETE` state, preserving the strategy's
rollout and final bake durations. `Fn::GetAtt DeploymentNumber` is a string and `State`
reports completion. The physical identity and `Ref` include application, environment
and deployment number. Rollback or revert during creation fails the stack resource;
the wait is interruptible and bounded to 24 hours.

Changing deployment properties creates a new deployment. Stack deletion and failed
updates use `StopDeployment` with `AllowRevert=true`. Deleting a displaced deployment
does not revert a newer one. Already reverted deployments and deployments outside
their 72-hour revert window need no further change. Other failures, including missing
prior configuration content, propagate instead of reporting successful cleanup.
A deployment's `KmsKeyIdentifier` is passed on, and what the version and the deployment need on their
[keys](#kms-keys) is checked for whoever the stack acts as.
`DynamicExtensionParameters` and deployment `Tags` are rejected.
Alarm-triggered rollback fails an in-progress stack deployment and restores the previous
configuration. This lifecycle does not add gradual per-client content delivery.

An update that changes only mutable properties keeps the ID and changes the resource in place: the name and
description of an application, environment or configuration profile, a profile's `KmsKeyIdentifier`,
`RetrievalRoleArn` and `Validators`, an environment's `Monitors`, `Tags` on all four resource types, and a deployment
strategy's description, duration, final bake time, growth factor and growth type. A property
the template drops is cleared, or set back to its default (`FinalBakeTimeInMinutes` 0, `GrowthType` `LINEAR`). A
change to a createOnly property (`ApplicationId` on an environment or configuration profile, `LocationUri` on a
configuration profile, `Name` or `ReplicateTo` on a deployment strategy) replaces the resource: the new one is
created and the old one is deleted once the stack update completes. A failed stack update puts back what it changed in
place and deletes what it created.

A change to a configuration profile's `Type` is accepted on update and not applied: the profile keeps its ID and the
type it was created with, as `UpdateConfigurationProfile` has no `Type` member.

Deleting an environment deletes its deployments, and deleting a configuration profile deletes its hosted configuration
versions and admitted S3 content. Tags supplied at creation and through `TagResource` are stored on applications,
environments, configuration profiles and custom deployment strategies. `TagResource` merges keys, `UntagResource`
removes the named keys, and `ListTagsForResource` reads the remaining map. Tags persist with their resource and
use the same account, region and parent-application identity. CloudFormation replaces the complete tag set on an
in-place update and restores it on rollback. `DeletionProtectionCheck` is accepted and not stored: a stack's delete is
not checked for deletion protection. `ReplicateTo: SSM_DOCUMENT` writes no SSM document.
`AWS::AppConfig::Extension` and `ExtensionAssociation` are not provisioned.

A stack created before Floci provisioned these types holds stubs for them, and an update creates the real resource in
place of a stub only when it changes that resource. An update that changes an environment or configuration profile of
a stubbed application therefore fails with `ResourceNotFoundException` unless it changes the application too.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_APPCONFIG_ENABLED` | `true` | Enable or disable the AppConfig management plane |
| `FLOCI_SERVICES_APPCONFIGDATA_ENABLED` | `true` | Enable or disable the AppConfigData retrieval plane |

## Example Usage

### 1. Create an Application and Environment

```bash
# Create application
aws appconfig create-application --name my-app --endpoint-url http://localhost:4566

# Create environment
aws appconfig create-environment --application-id <app-id> --name dev --endpoint-url http://localhost:4566
```

### 2. Create a Hosted Configuration

```bash
# Create configuration profile
aws appconfig create-configuration-profile \
  --application-id <app-id> \
  --name my-profile \
  --location-uri hosted \
  --type AWS.Freeform \
  --endpoint-url http://localhost:4566

# Create hosted configuration version
aws appconfig create-hosted-configuration-version \
  --application-id <app-id> \
  --configuration-profile-id <profile-id> \
  --content "{\"foo\": \"bar\"}" \
  --content-type application/json \
  --endpoint-url http://localhost:4566
```

### 3. Deploy the Configuration

```bash
# Create immediate deployment strategy
aws appconfig create-deployment-strategy \
  --name immediate \
  --deployment-duration-in-minutes 0 \
  --growth-factor 100 \
  --final-bake-time-in-minutes 0 \
  --endpoint-url http://localhost:4566

# Start deployment
aws appconfig start-deployment \
  --application-id <app-id> \
  --environment-id <env-id> \
  --configuration-profile-id <profile-id> \
  --configuration-version 1 \
  --deployment-strategy-id <strategy-id> \
  --endpoint-url http://localhost:4566
```

### 4. Retrieve Configuration via Data Plane

```bash
# Start configuration session
TOKEN=$(aws appconfigdata start-configuration-session \
  --application-identifier <app-id> \
  --environment-identifier <env-id> \
  --configuration-profile-identifier <profile-id> \
  --query "InitialConfigurationToken" --output text \
  --endpoint-url http://localhost:4566)

# Get latest configuration
aws appconfigdata get-latest-configuration \
  --configuration-token $TOKEN \
  --endpoint-url http://localhost:4566
```

Deployment summaries preserve a recorded final bake time, including zero, when older stored
deployments lack a deployment duration. The strategy supplies the bake time only when the
deployment has no recorded bake time.
