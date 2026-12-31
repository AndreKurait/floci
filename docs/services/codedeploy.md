# CodeDeploy

Floci implements the CodeDeploy API — stored-state management for applications, deployment groups, and configs, plus real Lambda and ECS deployment execution with traffic shifting and lifecycle hooks.

**Protocol:** JSON 1.1 — `POST /` with `X-Amz-Target: CodeDeploy_20141006.<Action>`
**Smithy RPC v2 CBOR:** `POST /service/CodeDeploy_20141006/operation/<Action>` with `smithy-protocol: rpc-v2-cbor`, which the service model lists first

**ARN formats:**

- `arn:aws:codedeploy:<region>:<account>:application:<name>`
- `arn:aws:codedeploy:<region>:<account>:deploymentgroup:<app>/<group>`
- `arn:aws:codedeploy:<region>:<account>:deploymentconfig:<name>`
- `arn:aws:codedeploy:<region>:<account>:deployment:<id>`

## Supported Operations (43 total)

S3 Server revisions use the agent command lifecycle, with `DISALLOW`, `OVERWRITE`,
and `RETAIN` file handling. Only one foreground S3 deployment is admitted per
deployment group. Successful revisions are persisted for failure rollback and
explicit `StopDeployment` rollback; a failed rollback does not start another
rollback. Alarm-triggered rollback and request-stop-triggered automatic rollback
are not implemented.

Every operation reads a member sent as `null` as one left out, in nested structures too: `UpdateDeploymentGroup` with a
null `newDeploymentGroupName` or `serviceRoleArn` keeps the name and the role. An empty list still replaces the one a group
has, and a null in a list stays.

### Applications

| Operation | Notes |
|---|---|
| `CreateApplication` | Supports `computePlatform`: `Server`, `Lambda`, `ECS` |
| `GetApplication` | Returns application metadata |
| `UpdateApplication` | Renames an application, which keeps its deployment groups, revisions and tags; with IAM enforcement enabled it needs the permission on the old and the new name |
| `DeleteApplication` | Removes application and all its deployment groups and revisions; succeeds when the application does not exist |
| `ListApplications` | Lists application names with `nextToken` continuation |
| `BatchGetApplications` | Returns info for multiple applications |

`ListApplications`, `ListDeploymentGroups`, `ListDeploymentConfigs`,
`ListDeployments`, `ListDeploymentTargets` and `ListOnPremisesInstances` return results in stable order with opaque `nextToken`
continuation. Floci uses 100 names per page as an emulator choice; the AWS API
does not expose a page-size input or document a fixed page size. Continue with
the returned token until it is absent. Empty and final pages omit `nextToken`.
Tokens are bound to the action, the caller account, the request region, and
the request filters;
malformed tokens return `InvalidNextTokenException` (HTTP 400). Omitted, null,
and empty tokens start at the first page. This change preserves the service's
existing application storage and region visibility.

### Application Revisions

| Operation | Notes |
|---|---|
| `RegisterApplicationRevision` | Registers an S3, GitHub, `String` or `AppSpecContent` revision; registering it again replaces its description |
| `GetApplicationRevision` | Returns the revision at a location, with the deployment groups it is the target revision of |
| `BatchGetApplicationRevisions` | Up to 25 revisions; one that is not registered is left out |
| `ListApplicationRevisions` | Filters by S3 bucket, key prefix and `deployed`, sorts by any of the three times, 100 per page |

A deployment registers its revision when the application does not have it yet, records when it was
used, and makes it the `targetRevision` of its deployment group. An S3 revision registered with a
`version` or an `eTag` is found only when the request gives them too. Floci does not check that the
S3 object or the GitHub commit exists.

### Deployment Groups

| Operation | Notes |
|---|---|
| `CreateDeploymentGroup` | Stores group config; supports `ecsServices` and `loadBalancerInfo` for ECS blue/green; deployment config defaults to `CodeDeployDefault.OneAtATime`; `deploymentQueue.status` (`ENABLED` or `DISABLED`) is stored and returned, but a deployment created while another is in progress is not queued |
| `GetDeploymentGroup` | Returns group metadata |
| `UpdateDeploymentGroup` | Partial update; supports rename via `newDeploymentGroupName`, which with IAM enforcement enabled needs the permission on the old and the new name |
| `DeleteDeploymentGroup` | Removes managed launch hooks and reports any `hooksNotCleanedUp`; succeeds when the group or its application does not exist |
| `ListDeploymentGroups` | Returns the group names of an application with `nextToken` continuation |
| `BatchGetDeploymentGroups` | Returns info for multiple groups |

`GetDeploymentGroup` and `BatchGetDeploymentGroups` include the application’s compute platform in each group’s `computePlatform` field.

CloudFormation provisions `AWS::CodeDeploy::DeploymentGroup` through
`CreateDeploymentGroup`. `Ref` returns the group name. A change to
`ApplicationName` or `DeploymentGroupName` replaces the group: an unnamed group
gets a new generated name, while a group with an explicit `DeploymentGroupName`
needs a new name for the update to succeed, as on AWS. Any other change
rewrites the group's configuration in place, and a property the template drops
is cleared. Tags added outside the stack are kept. A failed stack update
restores the previous configuration and tags. `Deployment` is refused: the stack does not run a first
deployment.

With IAM enforcement enabled, `CreateDeploymentGroup`, and `UpdateDeploymentGroup` when it names a
role, refuse a service role CodeDeploy cannot assume with `InvalidRoleException` (400) and the message
`AWS CodeDeploy does not have the permissions required to assume the role <arn>.` Nothing is created or
changed. The role has to exist in the group's account and trust `codedeploy.amazonaws.com`, or
[its Regional form](https://docs.aws.amazon.com/codedeploy/latest/userguide/getting-started-create-service-role.html),
and its trust policy sees the deployment group's ARN as
[`aws:SourceArn`](https://docs.aws.amazon.com/codedeploy/latest/userguide/security_confused_deputy.html). A stack that
creates or updates a group with such a role fails with the same message. A value that does not start with `arn:` is
refused with `ARNs must start with 'arn:': <value>` instead. A stack update that leaves the group's
properties as they are does not check the role, and a stack rollback puts the previous role back without checking it.

### Deployment Configs

| Operation | Notes |
|---|---|
| `CreateDeploymentConfig` | Creates a custom config; names starting with `CodeDeployDefault.` are rejected |
| `GetDeploymentConfig` | Returns config including built-ins |
| `DeleteDeploymentConfig` | Custom configs only; built-ins cannot be deleted; succeeds when the config does not exist |
| `ListDeploymentConfigs` | Returns configs including all 17 pre-seeded built-ins, with `nextToken` continuation |

CloudFormation provisions `AWS::CodeDeploy::DeploymentConfig` through these
APIs. `Ref` returns the configuration name. The resource supports
`ComputePlatform`, `MinimumHealthyHosts`, `TrafficRoutingConfig`, and
`ZonalConfig`, including per-zone host counts and monitoring durations.

CodeDeploy accepts canary and linear steps from 1 through 99 percent.
CloudFormation uses the same replacement decision in the change set and the
stack update. An unchanged resource keeps its name and identity. A change
to a create-only property replaces an unnamed configuration, while a configuration
with an explicit `DeploymentConfigName` requires a new name. Stack rollback
restores the previous configuration and removes the attempted replacement.
Stack deletion removes the owned configuration.

### Deployment Execution

| Operation | Notes |
|---|---|
| `CreateDeployment` | Starts Lambda/ECS traffic shifting or an S3 Server deployment through the AWS agent; Server file handling follows DISALLOW, OVERWRITE or RETAIN |
| `GetDeployment` | Returns current deployment state; poll `status` until `Succeeded`, `Failed`, or `Stopped` |
| `StopDeployment` | Stops an in-progress deployment; S3 Server deployments honor explicit `autoRollbackEnabled` |
| `ContinueDeployment` | Accepted (no-op for fully automated deployments) |
| `ListDeployments` | Returns deployment IDs filtered by application, group, status, or creation time range, with `nextToken` continuation |
| `BatchGetDeployments` | Returns info for multiple deployments; with IAM enforcement enabled it is checked on the deployment group of each |
| `ListDeploymentTargets` | Returns target IDs for a deployment, with `nextToken` continuation; `targetFilters` keep the targets with a given `TargetStatus` or `ServerInstanceLabel` |
| `GetDeploymentTarget` | Returns one target and its lifecycle event diagnostics |
| `BatchGetDeploymentTargets` | Returns target details including lifecycle event status |
| `PutLifecycleEventHookExecutionStatus` | Called by lifecycle hook Lambda to report `Succeeded` or `Failed`; a failed hook fails the deployment |

With IAM enforcement enabled, `CreateDeployment` also needs `codedeploy:GetDeploymentConfig` on the deployment
configuration it names, or on its deployment group's where it names none, and `codedeploy:GetApplicationRevision` or
`codedeploy:RegisterApplicationRevision` on the application, as the
[permissions reference](https://docs.aws.amazon.com/codedeploy/latest/userguide/auth-and-access-control-permissions-reference.html)
says.

Lambda deployment workers retain the requesting account and region while
resolving deployment configurations, invoking lifecycle hooks, and shifting
alias traffic. Identically named functions in another account remain separate.

With IAM enforcement enabled, Lambda deployments use the deployment group's
service role. It must trust CodeDeploy and permit `lambda:GetAlias` and
`lambda:UpdateAlias` on the qualified alias ARN, plus `lambda:InvokeFunction`
on configured lifecycle hooks. Permission checks run before each operation,
including later traffic shifts, and honor explicit denies and permissions
boundaries. The tags of the function are evaluated, and the role's trust policy sees the deployment
group's ARN as `aws:SourceArn` and its account as `aws:SourceAccount`, as it does for ECS deployments. A
denied operation fails the deployment with `IAM_ROLE_PERMISSIONS`, and a role that does not exist fails it
with `IAM_ROLE_MISSING`. A role of another account than the deployment group's is refused with
`IAM_ROLE_PERMISSIONS` without being looked up, so the error does not say whether that role exists. An
in-progress deployment keeps the role selected when it started.

ECS deployments of a service with the `CODE_DEPLOY` or `EXTERNAL` deployment controller use the same
role. With IAM enforcement enabled it must trust CodeDeploy and permit what the deployment does with it:

| Permission | Resource | Checked |
|---|---|---|
| `ecs:DescribeServices` | the service | before anything else |
| `ecs:CreateTaskSet` | the service's task sets | before the replacement tasks start |
| `iam:PassRole` with `iam:PassedToService` of `ecs-tasks.amazonaws.com` | the task definition's task role and execution role | before the replacement tasks start |
| `lambda:InvokeFunction` | each lifecycle hook function | before the hook is invoked |
| `elasticloadbalancing:ModifyListener` | each production and test listener | before it is shifted |
| `ecs:UpdateServicePrimaryTaskSet` | the service | before the replacement is promoted |
| `ecs:DeleteTaskSet` | the service's task sets | before the original or an undeployed task set is deleted |

The cluster and service a group names, each by name or ARN and the cluster possibly by nothing for the
`default` cluster, are settled once from the service ECS finds, and every check and call uses it. The
`ecs:cluster` and `ecs:service` keys hold the ARNs of that cluster and service, and the tags of the
resource a call acts on are evaluated (a task set that does not exist yet has none when
`ecs:CreateTaskSet` is checked). A task definition that cannot be found fails the deployment, and a
role the task definition leaves unset needs no `iam:PassRole`. The role's trust policy sees the deployment
group's ARN as `aws:SourceArn` and its account as `aws:SourceAccount`, so the trust policy AWS
recommends against the confused deputy applies.

A refused permission fails the deployment with `IAM_ROLE_PERMISSIONS`, and a role that does not exist
(or a group with no service role) fails it with `IAM_ROLE_MISSING`. Those checked before the
replacement tasks start leave no task started. Those after leave the replacement task set in place unless
the role also permits `ecs:DeleteTaskSet`, and a refused `ecs:DeleteTaskSet` of the original task set
fails a deployment whose new version already serves. Without IAM enforcement nothing is checked.

Lambda canary and linear deployments honor their configured intervals in minutes. The deployment
stays `InProgress` between traffic shifts. Stop requests are observed during the wait, leave
later shifts unexecuted, and mark the interrupted `AllowTraffic` event `Skipped`.
`LambdaAllAtOnce` moves traffic immediately.

`ListDeploymentTargets` takes the `targetFilters` AWS defines. `TargetStatus` keeps the targets in any of the
listed statuses, and an unknown status raises `InvalidInstanceStatusException`. `ServerInstanceLabel` requires
labeled blue/green instances. Floci runs Server deployments in place, so `Blue` and `Green` raise
`InvalidDeploymentInstanceTypeException` and any other label raises `InvalidInstanceTypeException`. Any other
filter name raises `InvalidTargetFilterNameException`.

### Tagging

| Operation | Notes |
|---|---|
| `TagResource` | Tags any resource by ARN |
| `UntagResource` | Removes specific tag keys |
| `ListTagsForResource` | Returns tags for a resource ARN |

### GitHub Connections and External IDs

| Operation | Notes |
|---|---|
| `ListGitHubAccountTokenNames` | Always empty: a connection is made only in the CodeDeploy console |
| `DeleteGitHubAccountToken` | Answers `GitHubAccountTokenDoesNotExistException` for any name |
| `DeleteResourcesByExternalId` | Succeeds and deletes nothing: Floci runs no CloudFormation blue/green deployment, the only source of an external ID |

### On-Premises Instances

| Operation | Notes |
|---|---|
| `RegisterOnPremisesInstance` | Registers an instance name with an IAM session or user ARN; a blank name raises `InstanceNameRequiredException`, a name with invalid characters or starting with `i-` raises `InvalidInstanceNameException`, and a name that is already registered raises `InstanceNameAlreadyRegisteredException` |
| `DeregisterOnPremisesInstance` | Purges the instance record: Get then raises `InstanceNotRegisteredException`, neither status filter lists it, and re-registering mints a new `instanceArn` with no tags; repeating the call on a gone instance succeeds |
| `GetOnPremisesInstance` | Returns registration information for one instance; names are validated as in `RegisterOnPremisesInstance` |
| `BatchGetOnPremisesInstances` | Returns registration information for named instances; unknown names are omitted, an empty name list raises `InstanceNameRequiredException`, more than 100 names raise `BatchLimitExceededException`, and names are validated as in `RegisterOnPremisesInstance` |
| `ListOnPremisesInstances` | Lists registered names, optionally filtered by status or tags, with `nextToken` continuation |
| `AddTagsToOnPremisesInstances` | Adds or replaces tags by key on named instances; an empty name list raises `InstanceNameRequiredException`, an invalid name raises `InvalidInstanceNameException`, and an unregistered name raises `InstanceNotRegisteredException` |
| `RemoveTagsFromOnPremisesInstances` | Removes matching tag keys from named instances; an empty name list raises `InstanceNameRequiredException`, an invalid name raises `InvalidInstanceNameException`, and an unregistered name raises `InstanceNotRegisteredException` |

### Missing Names and IDs

A request without the name it needs, or with an empty one, is refused with `ApplicationNameRequiredException`,
`DeploymentGroupNameRequiredException` or `DeploymentConfigNameRequiredException`; so is an update that gives an
application or a deployment group an empty new name. `GetDeployment`, `StopDeployment`, `ListDeploymentTargets`,
`BatchGetDeploymentTargets` and `PutLifecycleEventHookExecutionStatus` without a `deploymentId` are refused with
`DeploymentIdRequiredException`, and `PutLifecycleEventHookExecutionStatus` without a `lifecycleEventHookExecutionId`
with `InvalidLifecycleEventHookExecutionIdException`.

## EC2 S3 deployments

For `Server` applications, an S3 revision is downloaded and installed by the AWS
CodeDeploy agent running inside each selected EC2 instance. Floci selects
existing Auto Scaling members and EC2 tags, schedules the lifecycle commands,
and records the agent's results. `DownloadBundle` and `Install` require actual
agent completion. The existing inline-AppSpec path uses SSM for script hooks.

An in-place group can specify `WITH_TRAFFIC_CONTROL` and Classic load balancers.
Floci waits for connections to drain before installation and for healthy
registration before the agent's final traffic hook. These operations use the
deployment group's service-role permissions and owning account, with the
deployment group's ARN as the role's `aws:SourceArn` and the tags of the load
balancer evaluated. A refusal fails the deployment with `IAM_ROLE_PERMISSIONS`,
or `IAM_ROLE_MISSING` when the role does not exist. Target-group traffic control
remains unsupported.

S3 Server deployments support `DEPLOYMENT_FAILURE` rollback and explicit
stop-and-rollback. Stop cancels queued commands and waits for acknowledged
commands to finish within their existing deadlines before starting recovery.
Recovery is a new deployment of the group's last successful
revision and its file handling policy; the original result remains visible.
Per-deployment rollback settings override the group's settings. Successful
revision history persists across restarts and is scoped to the account, Region
and group ID. Automatic alarm and request-stop policy triggers remain unsupported.

With persistent storage, deployments and their targets are kept over a restart of Floci. A deployment that was still
running does not go on: it ends as `Failed` with the error code `INTERNAL_ERROR`. An ECS deployment's listeners go
back to the target group in production, and then its replacement task set is deleted. A replacement task set that was
primary already keeps the traffic and stays, and so does one whose listeners could not be moved back. Suspended Auto
Scaling processes are resumed, and a deployment with `DEPLOYMENT_FAILURE` rollback starts it. A Lambda alias keeps the
weights it had reached, as after any other failure.

`ec2DeploymentOptions.autoScalingGroupProcessesToSuspend` names the processes that a deployment suspends in the
group's Auto Scaling groups: `Terminate`, `AZRebalance`, `InstanceRefresh` and `ScheduledActions`. They are suspended
before an instance is updated, and resumed when the deployment ends. It fails when the service role may not do that, or
when a group is gone. The deployments that Floci starts for a new instance, below, suspend nothing. In
`CreateDeployment` the option is refused.

### Auto Scaling launch deployments

Creating or updating a Server deployment group with Auto Scaling groups installs
a managed launch hook in each group. These operations use the CodeDeploy service
role, with the deployment group's ARN as the role's `aws:SourceArn` and the tags of
the Auto Scaling group evaluated; a refusal is an `InvalidRoleException`. Groups stored by an older Floci version gain their hooks on the next
`UpdateDeploymentGroup`. A new instance waits while the agent installs the last
successful S3 revision, including its recorded object version, ETag and file handling policy. A group with
no successful revision releases its first instances for an initial deployment.

The managed hook has a ten-minute heartbeat timeout. The coordinator sends
five-minute heartbeats while a deployment is running. Success completes
the launch action with `CONTINUE`; failure or stop completes it with `ABANDON`, so
Auto Scaling replaces the failed instance. Normal agent deadlines still apply.
Launch deployments run the application and allow-traffic events, without block-traffic
events. They select only the new instance and can run alongside a normal deployment
to other members. Two deployments in the same group cannot occupy the same host.

If a normal deployment finishes while an older launch revision is being installed,
a follow-on deployment updates the new instance after admission. Setting the group's
`outdatedInstancesStrategy` to `IGNORE` retains the older revision. Finishing an
automatic deployment never replaces the group's successful-revision history.

Detach and delete remove the managed hooks. Both `UpdateDeploymentGroup` and
`DeleteDeploymentGroup` return actual `hooksNotCleanedUp` references when cleanup
is denied; custom hooks are preserved. Termination deployments and delivery of
lifecycle notifications through a customer-visible SNS or SQS resource remain
unsupported. The local coordinator observes stored launch actions directly.

With IAM enforcement enabled, the default host-agent API authenticates signed
instance-profile credentials and limits them to that instance's commands. As on
AWS, it is not IAM-authorized and needs no extra IAM policy. The optional
`enable_auth_policy: true` agent mode uses the `codedeploy-commands-secure`
endpoint, which is both: the instance profile's policies have to allow the
`codedeploy-commands-secure` action, and the signed instance-profile credential
reaches only its own instance's commands. See the
[agent runtime contract](../design/codedeploy-agent-runtime.md) for supported
deployment policies, endpoint configuration, deadlines and qualification limits.

## Pre-seeded Built-in Deployment Configs

The following 17 configurations are always available (matching real AWS):

**Server:**
- `CodeDeployDefault.OneAtATime`
- `CodeDeployDefault.HalfAtATime`
- `CodeDeployDefault.AllAtOnce`

**Lambda:**
- `CodeDeployDefault.LambdaAllAtOnce`
- `CodeDeployDefault.LambdaCanary10Percent5Minutes`
- `CodeDeployDefault.LambdaCanary10Percent10Minutes`
- `CodeDeployDefault.LambdaCanary10Percent15Minutes`
- `CodeDeployDefault.LambdaCanary10Percent30Minutes`
- `CodeDeployDefault.LambdaLinear10PercentEvery1Minute`
- `CodeDeployDefault.LambdaLinear10PercentEvery2Minutes`
- `CodeDeployDefault.LambdaLinear10PercentEvery3Minutes`
- `CodeDeployDefault.LambdaLinear10PercentEvery10Minutes`

**ECS:**
- `CodeDeployDefault.ECSAllAtOnce`
- `CodeDeployDefault.ECSCanary10Percent5Minutes`
- `CodeDeployDefault.ECSCanary10Percent15Minutes`
- `CodeDeployDefault.ECSLinear10PercentEvery1Minutes`
- `CodeDeployDefault.ECSLinear10PercentEvery3Minutes`

## ECS Deployment Model (Blue/Green)

For `computePlatform: ECS`, `CreateDeployment` performs a full blue/green traffic shift against a real ECS service and ELB v2 listener:

1. Parses the AppSpec (JSON, `revisionType: AppSpecContent`) to extract the target task definition, container name, and port
2. Creates a **green task set** on the ECS service (via `CreateTaskSet`) pointing to the new task definition, registered in the green target group. For a service that uses the `CODE_DEPLOY` deployment controller it also starts the task set's tasks, and the deployment fails if they do not all run. The service's own scheduler leaves them alone until the task set is primary
3. Runs lifecycle hook Lambdas in order: `BeforeInstall` → (install) → `AfterInstall` → (test traffic) → `AfterAllowTestTraffic` → `BeforeAllowTraffic` → (production traffic shift) → `AfterAllowTraffic`. When `testTrafficRoute` is configured, its listeners forward to the green target group before `AfterAllowTestTraffic`. A failed test route or hook prevents the production traffic shift.
4. **Traffic shift** — atomically updates the ELB v2 listener's default forward rule:
   - `ECSAllAtOnce`: immediately shifts 100% of traffic to the green target group
   - `ECSCanary*`: shifts the canary percentage first, waits a short interval (capped at 5 s in emulator), then shifts to 100%
   - `ECSLinear*`: shifts traffic in equal increments (capped at 2 s per step in emulator)
   - A stop request is observed during either wait and leaves the later shifts unexecuted
5. Promotes the green task set to **PRIMARY** on the ECS service, which then takes the green task set's task definition and target group, and deletes the original blue task set. The service's scheduler stops the blue tasks once the green ones run. A green task set that is not promoted is deleted, and its tasks stop, after any listener that already shifted is moved back. It stays when one of them cannot be moved back, since that listener still sends traffic to its tasks. The two target groups of the pair swap roles with every deployment: the replacement uses the one the service is not serving from
6. Marks the deployment `Succeeded`; if any lifecycle hook reports `Failed`, the deployment is marked `Failed`

**Compute platform resolution**: `computePlatform` is set on the Application at creation time. The deployment group inherits it — you do not pass `computePlatform` to `CreateDeploymentGroup`.

### ECS AppSpec Format

```json
{
  "version": 0.0,
  "Resources": [{
    "TargetService": {
      "Type": "AWS::ECS::Service",
      "Properties": {
        "TaskDefinition": "my-task:2",
        "LoadBalancerInfo": {
          "ContainerName": "app",
          "ContainerPort": 80
        }
      }
    }
  }],
  "Hooks": [
    { "BeforeInstall": "my-before-install-hook" },
    { "AfterInstall": "my-after-install-hook" },
    { "AfterAllowTestTraffic": "my-test-traffic-hook" },
    { "BeforeAllowTraffic": "my-before-traffic-hook" },
    { "AfterAllowTraffic": "my-after-traffic-hook" }
  ]
}
```

All hook fields are optional. A deployment without a test listener or test hook retains its existing production traffic flow.

When the deployment group supplies `testTrafficRoute.listenerArns`, Floci shifts those
listeners to the replacement target group before invoking `AfterAllowTestTraffic`. A failed
test-listener update or validation hook fails the deployment before production traffic
shifts. Stopping during the validation hook leaves production traffic unchanged. A
deployment that is not promoted moves its test listeners back, as it does its production
listeners.

### ECS Deployment Group Configuration

```json
{
  "applicationName": "my-ecs-app",
  "deploymentGroupName": "my-ecs-group",
  "deploymentConfigName": "CodeDeployDefault.ECSAllAtOnce",
  "serviceRoleArn": "arn:aws:iam::000000000000:role/codedeploy-role",
  "deploymentStyle": {
    "deploymentType": "BLUE_GREEN",
    "deploymentOption": "WITH_TRAFFIC_CONTROL"
  },
  "ecsServices": [{
    "clusterName": "my-cluster",
    "serviceName": "my-service"
  }],
  "loadBalancerInfo": {
    "targetGroupPairInfoList": [{
      "targetGroups": [
        { "name": "my-blue-tg" },
        { "name": "my-green-tg" }
      ],
      "prodTrafficRoute": {
        "listenerArns": ["arn:aws:elasticloadbalancing:..."]
      },
      "testTrafficRoute": {
        "listenerArns": ["arn:aws:elasticloadbalancing:...:listener/app/test"]
      }
    }]
  }
}
```

The ECS service must be created with `deploymentController.type: EXTERNAL`.

## Lambda Deployment Model

For `computePlatform: Lambda`, `CreateDeployment` performs real traffic shifting:

1. Reads the alias and selects the deployment configuration using the deployment group's service role.
2. Invokes `BeforeAllowTraffic` (if configured) and waits for its `PutLifecycleEventHookExecutionStatus` callback.
3. For **canary** and **linear** strategies, updates the alias `RoutingConfig`, waits the configured intervals, and shifts to 100%. For **all-at-once**, shifts directly to the new version.
4. Invokes `AfterAllowTraffic` (if configured) and waits for its callback.
5. Marks the deployment `Succeeded` only after those operations succeed. A failed hook or denied operation fails the deployment.

Lambda alarm monitoring and automatic rollback are not implemented. A failed
deployment can leave its last traffic shift in place; CloudFormation's alias
update policy performs its own rollback deployment.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_CODEDEPLOY_ENABLED` | `true` | Enable or disable the service |

## CLI Examples

### Lambda

```bash
# Create a Lambda application
aws --endpoint-url http://localhost:4566 deploy create-application \
  --application-name my-app \
  --compute-platform Lambda

# Create a deployment group for Lambda
aws --endpoint-url http://localhost:4566 deploy create-deployment-group \
  --application-name my-app \
  --deployment-group-name my-group \
  --deployment-config-name CodeDeployDefault.LambdaCanary10Percent5Minutes \
  --service-role-arn arn:aws:iam::000000000000:role/codedeploy-role \
  --deployment-style deploymentType=BLUE_GREEN,deploymentOption=WITH_TRAFFIC_CONTROL

# Start a Lambda deployment
aws --endpoint-url http://localhost:4566 deploy create-deployment \
  --application-name my-app \
  --deployment-group-name my-group \
  --revision 'revisionType=AppSpecContent,appSpecContent={content="{\"version\":0.0,\"Resources\":[{\"myFunction\":{\"Type\":\"AWS::Lambda::Function\",\"Properties\":{\"Name\":\"my-function\",\"Alias\":\"live\",\"CurrentVersion\":\"1\",\"TargetVersion\":\"2\"}}}]}"}'
```

### ECS Blue/Green

```bash
# Create an ECS application
aws --endpoint-url http://localhost:4566 deploy create-application \
  --application-name my-ecs-app \
  --compute-platform ECS

# Create a deployment group (listener ARN from ELB v2)
aws --endpoint-url http://localhost:4566 deploy create-deployment-group \
  --application-name my-ecs-app \
  --deployment-group-name my-ecs-group \
  --deployment-config-name CodeDeployDefault.ECSAllAtOnce \
  --service-role-arn arn:aws:iam::000000000000:role/codedeploy-role \
  --ecs-services clusterName=my-cluster,serviceName=my-service \
  --load-balancer-info 'targetGroupPairInfoList=[{targetGroups=[{name=blue-tg},{name=green-tg}],prodTrafficRoute={listenerArns=[<listener-arn>]}}]'

# Start an ECS blue/green deployment
aws --endpoint-url http://localhost:4566 deploy create-deployment \
  --application-name my-ecs-app \
  --deployment-group-name my-ecs-group \
  --revision 'revisionType=AppSpecContent,appSpecContent={content="{\"version\":0.0,\"Resources\":[{\"TargetService\":{\"Type\":\"AWS::ECS::Service\",\"Properties\":{\"TaskDefinition\":\"my-task:2\",\"LoadBalancerInfo\":{\"ContainerName\":\"app\",\"ContainerPort\":80}}}}]}"}'

# Poll deployment status
aws --endpoint-url http://localhost:4566 deploy get-deployment --deployment-id <id>

# List deployment targets
aws --endpoint-url http://localhost:4566 deploy list-deployment-targets --deployment-id <id>

# Get target details
aws --endpoint-url http://localhost:4566 deploy batch-get-deployment-targets \
  --deployment-id <id> \
  --target-ids <target-id>

# List built-in deployment configs
aws --endpoint-url http://localhost:4566 deploy list-deployment-configs
```


## Agent command protocol

The separate [agent command protocol](../design/codedeploy-agent-runtime.md)
documents its operations, authentication and current execution limits.
