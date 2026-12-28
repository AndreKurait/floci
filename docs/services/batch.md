# AWS Batch

**Protocol:** REST JSON
**Endpoint:** `http://localhost:4566/v1/...`

Floci Batch implements the AWS Batch control plane for local integration tests. It supports queue and job-definition metadata, immediate job completion for fast contract tests, Docker-backed execution when enabled, CloudFormation resource provisioning, and EventBridge rule targets with `BatchParameters`.

## Supported Operations

| Operation | Endpoint | Description |
|---|---|---|
| `CreateComputeEnvironment` | `POST /v1/createcomputeenvironment` | Store a local compute environment and return its ARN |
| `DescribeComputeEnvironments` | `POST /v1/describecomputeenvironments` | Describe all or selected compute environments |
| `UpdateComputeEnvironment` | `POST /v1/updatecomputeenvironment` | Update a compute environment's state, service role, and compute resources |
| `DeleteComputeEnvironment` | `POST /v1/deletecomputeenvironment` | Delete a `DISABLED` compute environment not referenced by any job queue; deleting a missing one is a no-op |
| `CreateJobQueue` | `POST /v1/createjobqueue` | Store a local job queue attached to compute environments, with an optional scheduling policy |
| `UpdateJobQueue` | `POST /v1/updatejobqueue` | Update a job queue's state, priority, compute environment order, and fair-share scheduling policy. A queue created without one stays FIFO |
| `DeleteJobQueue` | `POST /v1/deletejobqueue` | Delete a `DISABLED` job queue; deleting a missing queue is a no-op |
| `DescribeJobQueues` | `POST /v1/describejobqueues` | Describe all or selected job queues |
| `CreateSchedulingPolicy` | `POST /v1/createschedulingpolicy` | Create a fair-share or quota-share scheduling policy |
| `DescribeSchedulingPolicies` | `POST /v1/describeschedulingpolicies` | Describe scheduling policies by ARN |
| `ListSchedulingPolicies` | `POST /v1/listschedulingpolicies` | List scheduling policy ARNs with pagination |
| `UpdateSchedulingPolicy` | `POST /v1/updateschedulingpolicy` | Replace the fair-share or quota-share settings of a policy; the policy type cannot change |
| `DeleteSchedulingPolicy` | `POST /v1/deleteschedulingpolicy` | Delete a policy that no job queue uses; deleting a missing one is a no-op |
| `CreateConsumableResource` | `POST /v1/createconsumableresource` | Create a resource that jobs wait for, with its total quantity |
| `DescribeConsumableResource` | `POST /v1/describeconsumableresource` | Return a consumable resource with its total, used and available quantity |
| `UpdateConsumableResource` | `POST /v1/updateconsumableresource` | Set, raise or lower the total quantity of a consumable resource |
| `DeleteConsumableResource` | `POST /v1/deleteconsumableresource` | Delete a consumable resource, also while jobs use it |
| `ListConsumableResources` | `POST /v1/listconsumableresources` | List consumable resources, filtered by `CONSUMABLE_RESOURCE_NAME`, with pagination |
| `ListJobsByConsumableResource` | `POST /v1/listjobsbyconsumableresource` | List the jobs that need a consumable resource, filtered by `JOB_STATUS` and `JOB_NAME`, with pagination |
| `RegisterJobDefinition` | `POST /v1/registerjobdefinition` | Register a revisioned `container` or `multinode` job definition |
| `DeregisterJobDefinition` | `POST /v1/deregisterjobdefinition` | Mark a job definition revision inactive |
| `DescribeJobDefinitions` | `POST /v1/describejobdefinitions` | List job definitions by name, ARN, revision, and status |
| `SubmitJob` | `POST /v1/submitjob` | Submit a local Batch job |
| `CancelJob` | `POST /v1/canceljob` | Cancel a job that has not started running |
| `TerminateJob` | `POST /v1/terminatejob` | Terminate a nonterminal job and stop its running container or nodes |
| `DescribeJobs` | `POST /v1/describejobs` | Describe jobs by job ID |
| `ListJobs` | `POST /v1/listjobs` | List jobs by queue, status, AWS `filters`, and pagination |
| `ListTagsForResource` | `GET /v1/tags/{resourceArn}` | List the tags of a compute environment, job queue, scheduling policy, consumable resource, job definition, or job |
| `TagResource` | `POST /v1/tags/{resourceArn}` | Add or overwrite tags on a resource; tags the request omits are kept |
| `UntagResource` | `DELETE /v1/tags/{resourceArn}?tagKeys=...` | Remove the named tag keys from a resource |

The three tag operations answer an ARN that names no resource with 404 `NotFoundException`.

## Scheduling policies

A scheduling policy holds a `fairsharePolicy` or a `quotaSharePolicy`, and its type cannot change. A policy created
with neither is a fair-share policy with zero decay, zero reservation and no shares. An update with neither is a
no-op; a supplied `fairsharePolicy` replaces the whole fair-share configuration, so the members it omits return to
their defaults. A quota-share policy takes the `FIFO` idle-resource assignment strategy. A job queue created with a
`schedulingPolicyArn` keeps it and `DescribeJobQueues` returns it. A queue created without one stays FIFO and cannot
be given one later, a quota-share policy is refused for a job queue, as AWS keeps those to SageMaker Training job
queues, and a policy a job queue uses cannot be deleted. Floci does not schedule jobs by fair share or quota share,
account for usage or allocate capacity.

Names are case-sensitive ASCII letters, digits, hyphens, and underscores, from 1 to 128 characters. Update, Delete,
Describe, and the tag operations take scheduling-policy ARNs; an ARN of another account or Region names no policy.
Fair-share validation covers decay (0–604800), reservation (0–99), weights (0.0001–999.9999), at most 500
shares, and unique, nonoverlapping share identifiers. Describe returns a share's `weightFactor` only when the request
gave one. Policies support up to 50 string tags; empty tag values are accepted. Tag mutations and Describe use the
same stored tags. List returns policy ARNs in ARN order, 1–100 per page (default 100).

When IAM enforcement is enabled, the five policy operations and their scheduling-policy tag routes
use the actual dispatched action. Create, Update, Delete, and tags use the exact policy ARN;
Describe and List require wildcard resource permission. Tagged creation additionally requires
`batch:TagResource` on the exact new ARN. Request tags, tag keys, current resource tags, session
policies, and permissions boundaries use the same resolved caller. Only `CreateSchedulingPolicy`
is included in Batch's partial tag-on-create metadata; other Batch create operations remain outside
that metadata coverage. Strict raw tag parsing is limited to scheduling-policy ARNs.

## Consumable resources

A job that needs a consumable resource stays `RUNNABLE` until as much of it as the job needs is available, of every
resource it needs, as in AWS's
[resource-aware scheduling](https://docs.aws.amazon.com/batch/latest/userguide/resource-aware-scheduling.html). Jobs
name what they need in the job definition's `consumableResourceProperties` or in SubmitJob's
`consumableResourcePropertiesOverride`, and a node range of a multi-node job in its own. AWS says that resources "are
locked once the job moves to `STARTING` and are then unlocked when the job moves to `SUCCEEDED` or `FAILED`". A
`REPLENISHABLE` resource, the default, is available again then; a job uses up a `NON_REPLENISHABLE` one, whose total
falls by that much. An update takes `SET`, `ADD` or `REMOVE`; one that repeats another's `clientToken` within eight
hours changes nothing. A total set below what jobs use is reached as they end, a resource that is deleted and made
again counts what jobs still use of it, and a job whose resource does not exist waits for it.

AWS's pages leave these open, and Floci does this:

- The request's list replaces the whole list of the job definition.
- A job gets nothing of a resource that an earlier job of its queue still waits for. Jobs of different queues compete
  in the order in which they were submitted.
- Each child of an array job needs the quantity for itself, and so does each node of a node range. What the job
  definition of a multi-node job names outside its node ranges is needed once.
- An attempt that is retried keeps what it holds.
- `REMOVE` stops at a total of 0.
- A job that was running when Floci stopped keeps what it holds until `TerminateJob` ends it.

A job queue's `jobStateTimeLimitActions` do not end a job that waits.

## Image pulls under IAM enforcement

With IAM enforcement on, a job whose image is in a private ECR repository pulls it with the role AWS Batch pulls with,
fixed when the job is submitted: the container's `executionRoleArn` for a Fargate job (each node range's own for a
multi-node job) and the single role of the instance profile named by the `instanceRole` of the job queue's first compute
environment that names one for an EC2 job. The role must trust the service (`ecs-tasks.amazonaws.com` or
`ec2.amazonaws.com`), and the role's ECR permissions and the repository policy are evaluated for the pull. For
`ecs-tasks.amazonaws.com`, the `aws:SourceArn` of the trust policy is `arn:aws:ecs:<region>:<account-id>:*`, as for the
[job role](#job-role); so it is where the execution role writes the job's log or reads its secrets. A job whose role is
missing or cannot be resolved fails with `AccessDeniedException` naming what is missing, and its image is not taken from
the local image cache. Images outside ECR are unaffected.

## Job logs under IAM enforcement

With IAM enforcement on, a job's [log stream](#job-logs) is created and written with the role that does it on AWS,
where ECS runs the job: its `executionRoleArn` when it has one (each node range's own for a multi-node job), and
otherwise, for an EC2 job, the `instanceRole` of its compute environment. The role needs `logs:CreateLogStream` and
`logs:PutLogEvents`, as
[the execution role's policy](https://docs.aws.amazon.com/batch/latest/userguide/execution-IAM-role.html) has them.
The log group `/aws/batch/job` is AWS Batch's own and needs no permission of the role. Another `awslogs-group` that
does not exist needs `logs:CreateLogGroup`. A job whose role may not create the group or the stream fails before its
container starts, with the refusal as its `statusReason`, and a line the role may not write is left out of
CloudWatch Logs. An `UNMANAGED` compute environment names no `instanceRole`, so an EC2 job there needs an
`executionRoleArn`: without one it fails, as Floci knows no role that could write its logs.

## Runner Modes

Batch uses `floci.services.batch.runner-mode`.

| Value | Behavior |
|---|---|
| `immediate` | Default. `SubmitJob` persists the job, records lifecycle timestamps, creates one successful attempt, and returns after the job is `SUCCEEDED`. |
| `docker` | Starts one Docker container per attempt from the job-definition image, passes resolved command and environment values, applies the [container properties](#container-properties), captures a CloudWatch Logs stream name, and sets `SUCCEEDED` or `FAILED` from the container exit code. Timed-out jobs fail without retry, matching AWS Batch timeout behavior. |

`process` mode is not implemented.

### Container properties

`DescribeJobDefinitions` returns the `containerProperties` that `RegisterJobDefinition` was given, also of a node range,
and `DescribeJobs` those of the job. In `docker` mode the job's container (each node's, for a multi-node job) gets them
as ECS gives them to a task's container:

- `MEMORY` as the memory limit, and `VCPU` as 1,024 CPU shares each, or the deprecated `memory` and `vcpus` where no
  resource requirement names them. `GPU` is not applied.
- `user`, `readonlyRootFilesystem` and `ulimits`.
- `linuxParameters`: `initProcessEnabled`, `sharedMemorySize`, `tmpfs`, `maxSwap`, `swappiness` and `devices`.
- `volumes` at the `mountPoints`. A volume without a `host.sourcePath` is a Docker volume that is removed with the
  attempt's container; it can be mounted at one path. A volume with an `efsVolumeConfiguration` keeps its files: it is
  the [local volume](ecs.md#efs-volume-ownership) that an ECS task gets for the same file system, access point and root
  directory. S3 Files volumes are not mounted.
- `privileged`.
- [`secrets`](#job-secrets), as environment variables.
- [`jobRoleArn`](#job-role), whose credentials the container gets.
- [`logConfiguration`](#job-logs) of the `awslogs` driver.

As [AWS's page](https://docs.aws.amazon.com/batch/latest/APIReference/API_EFSVolumeConfiguration.html) says, an EFS access
point or IAM authorization needs `transitEncryption` `ENABLED`, IAM authorization needs a `jobRoleArn`, and a volume with
an access point has no `rootDirectory` other than `/`. With IAM enforcement on, the file system policy and, with IAM
authorization, the job role's own policies decide whether the job may mount the file system and write to it, by the
[rules for ECS tasks](ecs.md#efs-mounts-under-iam-enforcement). A refused mount fails the attempt with its reason.

`repositoryCredentials`, the options of other log drivers and `secretOptions` are returned but not applied.

What reaches the Docker host fails the job, with the reason in its container's `reason`, unless you allow it:

- A `host.sourcePath` or the `hostPath` of a device has to be under a directory of
  `FLOCI_SERVICES_BATCH_HOST_VOLUME_ROOTS`, or `FLOCI_SERVICES_BATCH_ALLOW_UNSAFE_HOST_VOLUMES` has to be `true`. The
  paths that [ECS always rejects](ecs.md#host-volume-safety), such as the Docker socket, are rejected here too.
- `privileged` needs `FLOCI_SERVICES_BATCH_ALLOW_PRIVILEGED_CONTAINERS=true`. A privileged container has access to all
  devices of the host and can get around the restrictions above, so allow it only when those who register job
  definitions are trusted.

The settings of ECS with the same names do not apply to jobs. In `immediate` mode no container runs, and nothing is
refused.

### Job role

In `docker` mode, the container of a job with a `jobRoleArn` (each node's, for a multi-node job) calls AWS as that role,
in the job's account, [as a task of Amazon ECS does](https://docs.aws.amazon.com/AmazonECS/latest/developerguide/task-iam-roles.html):
`GetCallerIdentity` answers `assumed-role/<role-name>/<job-id>`. The AWS SDKs and the AWS CLI read the credentials from
the endpoint that `AWS_CONTAINER_CREDENTIALS_RELATIVE_URI` names, and renew them there. Where the container's Docker
network cannot serve the endpoint, as on the default bridge, the container gets them as `AWS_ACCESS_KEY_ID`,
`AWS_SECRET_ACCESS_KEY` and `AWS_SESSION_TOKEN`, which are not renewed. They end with the attempt. Keys that the job sets
in its own environment are used instead.

With IAM enforcement on, the role must exist in the job's account and let `ecs-tasks.amazonaws.com` assume it. The
`aws:SourceArn` of its trust policy is `arn:aws:ecs:<region>:<account-id>:*`, as the ECS guide has it. Otherwise the job
fails before its container starts, with "ECS was unable to assume the role ..." as its `statusReason`. With enforcement
off the trust policy is not evaluated, and a job whose role does not exist runs as before, with the placeholder keys
that a job without a role gets.

### Job secrets

In `docker` mode, each entry of a container's `secrets` becomes an environment variable, read when the attempt's
container starts. `valueFrom` is one of:

- The full ARN of a Secrets Manager secret, optionally followed by `:json-key:version-stage:version-id` as
  [on AWS](https://docs.aws.amazon.com/batch/latest/userguide/specifying-sensitive-data-secrets.html).
- The ARN of a Parameter Store parameter, or its name for one in the job's account and Region.

A secret replaces a variable of the same name that Floci or the job definition sets, and an `environment` override of
`SubmitJob` replaces a secret, as in an ECS task. `DescribeJobs` returns the references, never the values.

With IAM enforcement on, the values are read as the `executionRoleArn` of the job (each node range's own for a
multi-node job), on EC2 too. The role needs the permissions that [ECS container secrets](ecs.md#container-secrets) need.
A job without an execution role, whose role may not read a value, or whose secret or parameter does not exist fails
before its container is created, with a `ResourceInitializationError` in its `statusReason`.

### Job logs

In `docker` mode a job's output goes to the CloudWatch Logs group `/aws/batch/job`. The options of a container's
`awslogs` driver change that,
[as on AWS](https://docs.aws.amazon.com/batch/latest/userguide/using_awslogs.html):

- `awslogs-group` names another log group. Floci creates it when it does not exist, even without
  `awslogs-create-group`.
- `awslogs-region` names another Region than the job's.
- `awslogs-stream-prefix` makes the log stream `<prefix>/default/<job-id>`, with `/<node-index>` for a node of a
  multi-node job.

`awslogs-datetime-format` and `awslogs-multiline-pattern` are not applied: each line is an event of its own. A job with
another log driver has no log stream; its output is in Floci's own log.

### VPC (`computeResources.subnets`)

AWS Batch runs a job on an instance or Fargate task in the subnets of its queue's compute environment. In `docker` mode, Floci puts the job's container (each node's, for a multi-node job) on that VPC's Docker network, at an address leased from the first subnet of the first compute environment, in the queue's order, that names any, the way it places EC2 instances and VPC-configured Lambda functions, so a job reaches a database or anything else in the VPC by its private IP. A queue of unmanaged compute environments, a subnet EC2 does not know, or `FLOCI_SERVICES_EC2_VPC_NETWORKS_ENABLED=false` leaves the container on its own network. Security groups are not enforced, as for EC2. While a job's container runs, `DeleteSubnet` refuses its subnet and `DeleteVpc` its VPC (`DependencyViolation`); Floci runs no idle instances, so a compute environment's subnets alone hold nothing.

## Submit Behavior

Supported `SubmitJob` fields:

- `jobName`
- `jobDefinition`
- `jobQueue`
- `parameters`
- `containerOverrides.command`
- `containerOverrides.environment`
- `containerOverrides.resourceRequirements`, `containerOverrides.vcpus`, `containerOverrides.memory`,
  `containerOverrides.instanceType`
- `arrayProperties.size` (array jobs)
- `nodeOverrides.numNodes`, `nodeOverrides.nodePropertyOverrides` (multi-node parallel jobs)
- `timeout.attemptDurationSeconds`
- `retryStrategy.attempts`, [`retryStrategy.evaluateOnExit`](#retries)
- `consumableResourcePropertiesOverride`
- [`dependsOn`](#job-dependencies)
- `shareIdentifier`, `schedulingPriorityOverride`, `propagateTags`
- `tags`

`containerOverrides.command` replaces the job-definition command. Command entries like `Ref::inputKey` are resolved from the merged parameter map before execution. Submit-time environment overrides merge over job-definition environment variables, and a resource requirement replaces the job definition's of the same type.

As [AWS's page](https://docs.aws.amazon.com/batch/latest/APIReference/API_SubmitJob.html) says, a job for a queue with a
scheduling policy must have a `shareIdentifier`, and one for another queue can't. `ListJobs` finds jobs by it with the
`SHARE_IDENTIFIER` filter. Shares, priorities and `propagateTags` are returned and have no effect in Floci.

Jobs move through these local statuses:

```text
SUBMITTED -> PENDING -> RUNNABLE -> STARTING -> RUNNING -> SUCCEEDED|FAILED
```

Driving every immediate-mode job through `PENDING` is a local simplification for tests. AWS may skip that state when there are no dependency or capacity waits.

### Retries

A failed attempt is followed by another until `retryStrategy.attempts` is reached, except after a timeout or
`TerminateJob`. With `evaluateOnExit`, the first condition that matches the attempt decides: `RETRY` or `EXIT`. When
none matches, the job is retried,
[as on AWS](https://docs.aws.amazon.com/batch/latest/userguide/job_retries.html). A pattern matches the whole value, or
its start when it ends with `*`. In `docker` mode the conditions see:

| The attempt | `onStatusReason` | `onReason` | `onExitCode` |
|---|---|---|---|
| Its container exited | `Essential container in task exited` | none, or `OutOfMemoryError: Container killed due to memory usage` | the exit code |
| Its image could not be pulled | `Task failed to start` | `CannotPullContainerError: ...` | `1` |
| Its container could not start for another reason | `Task failed to start` | the reason | `1` |
| A secret could not be read, or its log stream could not be opened | `ResourceInitializationError: ...` | the same | `1` |

`onReason` `*` also matches an attempt without a reason. `DescribeJobs` returns the same values for each attempt.

### Job dependencies

A job with `dependsOn` stays `PENDING` until the jobs it names have succeeded, and fails as soon as one of them has
failed, [as on AWS](https://docs.aws.amazon.com/batch/latest/userguide/job_dependencies.html). A dependency that is
retried has failed only after its last attempt, and one on an array job ends with the last of its children.

[For array jobs](https://docs.aws.amazon.com/batch/latest/userguide/array_jobs.html), `"type": "SEQUENTIAL"` without a
`jobId` runs the children one after the other, and `"type": "N_TO_N"` with one has each child wait for the child with
its index. Where one child fails, those that wait for it fail too.

AWS's pages leave these open, and Floci does this:

- A `jobId` that names no job of the account and Region is refused with `ClientException`, and so is an `N_TO_N`
  dependency on a job that is no array or has fewer children.
- `SEQUENTIAL` with a `jobId` is a dependency on that job, as without a type.
- The `statusReason` of a job that fails with a dependency is "Dependent Job failed".
- `DescribeJobs` returns the `dependsOn` of the request for the children of an array too.

## Job Control

`CancelJob` accepts jobs in `SUBMITTED`, `PENDING`, or `RUNNABLE` and moves them to `FAILED` with
the requested reason. A job that is `PENDING` for its [dependencies](#job-dependencies) moves there once all of them
have ended, as [on AWS](https://docs.aws.amazon.com/batch/latest/APIReference/API_CancelJob.html), and does not run;
until then `isCancelled` or `isTerminated` shows that the request was accepted. Jobs that already reached `STARTING` or `RUNNING` are left unchanged, matching
AWS behavior. `TerminateJob` moves any nonterminal job to `FAILED`; in Docker mode it also stops and
removes the running container. Both operations are idempotent for terminal jobs and require `jobId`
and `reason`.

For an array parent, job control cascades to its children. Cancellation affects only children that
have not started, while termination also stops running children. Terminating an MNP job stops every
running node container. The stored terminal reason wins over a concurrent container exit, so the
background runner cannot overwrite a canceled or terminated job with a later result.

### Array jobs

Submitting with `arrayProperties.size` (2-10,000) fans out one child job per index, sharing the
parent's job name and running through the same execution pipeline as a normal job (each child gets
its own Docker container in `docker` mode). The parent's `status` and `arrayProperties.statusSummary`
are computed live from its children on every `DescribeJobs`/`ListJobs` call rather than stored and
updated incrementally, so there is nothing to race when many children finish concurrently. A
queue-level `ListJobs` shows one entry per array job (the parent); pass `arrayJobId` to list its
children. `CancelJob` and `TerminateJob` on the parent cascade to the children using the job-control
rules above.

### Multi-node parallel (MNP) jobs

A job definition registered with `"type": "multinode"` and `nodeProperties` (`numNodes`, `mainNode`,
`nodeRangeProperties`) becomes an MNP job definition; `SubmitJob` against it (with optional
`nodeOverrides`) runs one container per node concurrently in `docker` mode, each with
`AWS_BATCH_JOB_NODE_INDEX`, `AWS_BATCH_JOB_MAIN_NODE_INDEX`, and `AWS_BATCH_JOB_NUM_NODES` set. The
job's status, retry decision, and `startedAt`/`stoppedAt`/`statusReason` are all determined solely by
the **main node** (matching AWS: a child node failing does not fail or retry the job). Every node
normally runs to completion, while `TerminateJob` stops all running nodes. A natural main-node exit
does not yet preempt the remaining nodes (see Limitations). `DescribeJobs`/queue-level `ListJobs`
return one entry for the whole
job (with `nodeProperties`, no per-node `container`); pass `multiNodeJobId` to `ListJobs` for a
one-entry-per-node breakdown with each node's own `container` and `nodeProperties.nodeIndex`. A node's `jobId` is
`<job-id>#<index>`, [which `DescribeJobs` takes](https://docs.aws.amazon.com/batch/latest/userguide/multi-node-parallel-jobs.html)
to return that node's `container` and `nodeDetails`.
Use `maxResults` and `nextToken` to page this breakdown, with up to 1,000 nodes per page.
The final page omits `nextToken`.
`containerOverrides` and array jobs are not supported on MNP job definitions; use `nodeOverrides`
instead.

## EventBridge

EventBridge targets whose ARN points at a Batch job queue can include:

```json
{
  "BatchParameters": {
    "JobDefinition": "my-job:1",
    "JobName": "nightly-job",
    "ArrayProperties": {"Size": 2},
    "RetryStrategy": {"Attempts": 2}
  }
}
```

When the rule fires, Floci submits an equivalent Batch job to the target queue. If the target payload contains a root `Parameters` object, those key/value pairs are stringified and passed as Batch submit parameters. Flat payload fields are not converted into Batch parameters.

`ArrayProperties` is accepted and returned as target metadata for local deployment compatibility, but Batch still submits one local job and does not fan out array children.

## CloudFormation

Floci provisions these resource types:

- `AWS::Batch::ComputeEnvironment`. A change that has Batch replace the instances of an EC2 or Spot environment, as other
  `Subnets` or another `ImageId` does, makes another environment and deletes the old one once the update is done, unless
  [`ReplaceComputeEnvironment`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-batch-computeenvironment.html#cfn-batch-computeenvironment-replacecomputeenvironment)
  is `false`. Such an update fails where the template keeps the `ComputeEnvironmentName`, as the new environment needs
  another one. `MaxvCpus` and `MinvCpus`, every change of a Fargate environment and all that is changed with
  `ReplaceComputeEnvironment: false` are updated in place.
  A switch between Fargate and instances always makes another environment. With IAM enforcement on, giving the instances
  other `CapacityTags` needs `batch:SetCapacityTags`, as a direct request does.
- `AWS::Batch::JobQueue`. Another `JobQueueType` or name makes another queue, and the old one is deleted once the
  update is done.
- `AWS::Batch::JobDefinition`. An update registers a new revision and deregisters the one before, unless
  [`SkipDeregisterOnUpdate`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-properties-batch-jobdefinition-resourceretentionpolicy.html)
  of its `ResourceRetentionPolicy` is `true`.
- `AWS::Batch::SchedulingPolicy`, whose `Ref` is its ARN. A policy that the template no longer has stays, as its type
  "cannot be removed or changed"; deleting one that a job queue uses fails.
- `AWS::Batch::ConsumableResource`, whose `Ref` is its ARN. An update sets the quantity only when the template changes
  it, so one that changes the tags alone does not bring back what jobs have used up.

Fargate declarations, log configuration and ephemeral storage are accepted as metadata. Local scheduling does not simulate AWS capacity.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_BATCH_ENABLED` | `true` | Enable or disable Batch |
| `FLOCI_SERVICES_BATCH_RUNNER_MODE` | `immediate` | `immediate` or `docker` |
| `FLOCI_SERVICES_BATCH_DOCKER_NETWORK` | *(unset)* | Docker network for Batch containers |
| `FLOCI_SERVICES_BATCH_HOST_VOLUME_ROOTS` | *(unset)* | Comma-separated parent directories for the host volumes and devices of jobs in `docker` mode. By default every host path is rejected |
| `FLOCI_SERVICES_BATCH_ALLOW_UNSAFE_HOST_VOLUMES` | `false` | Allow jobs any host path but those that are always rejected, such as the bare root and the Docker socket |
| `FLOCI_SERVICES_BATCH_ALLOW_PRIVILEGED_CONTAINERS` | `false` | Allow jobs with `privileged: true` to run their container with Docker privilege on the host |
| `FLOCI_STORAGE_SERVICES_BATCH_MODE` | *(inherits global)* | Optional storage mode override |
| `FLOCI_STORAGE_SERVICES_BATCH_FLUSH_INTERVAL_MS` | `5000` | Persistent storage flush interval |

## Limitations

- IAM coverage added here is limited to the five scheduling-policy operations and their tag routes; other Batch operations retain their existing coverage.
- With IAM enforcement on, `RegisterJobDefinition` is checked with the condition keys of each of its containers
  (`batch:Image`, `batch:Privileged`, `batch:User`, `batch:LogDriver`, the `batch:AWSLogs*` and the `batch:EKS*` keys)
  and `SubmitJob` with `batch:ShareIdentifier` (see [IAM](iam.md)). A `privileged` that is no boolean is refused with
  `SerializationException`.
- A `SubmitJob` request is checked on the consumable resources it names itself, not on those of its job definition,
  which `RegisterJobDefinition` was checked on.
- With IAM enforcement on, the container of a job without a `jobRoleArn` gets no AWS credentials from Floci
  (see [Workloads Floci launches, under IAM enforcement](../configuration/multi-account.md#workloads-floci-launches-under-iam-enforcement)).
- Security groups are not enforced, and only `docker` mode places jobs on their VPC's network.
- No AWS-faithful capacity scheduling.
- EventBridge input transformers work through the existing EventBridge target input path; full Batch-specific input-transformer parity is not implemented.
- An MNP job does not finish the instant its main node exits. AWS stops the job (and its remaining
  child nodes) as soon as the main node exits; Floci instead waits for every node's container to
  exit before scoring the attempt, so a child that outlives the main node keeps the job `RUNNING`
  longer than AWS would. `TerminateJob` can stop the whole job, but main-node completion does not
  yet trigger that same preemption path automatically.

**Known follow-ups on the array/MNP surface** (not required for `SubmitJob`/`DescribeJobs`/`ListJobs`
correctness, deliberately deferred):

- `submitFromEventBridge` does not forward `arrayProperties`/`nodeOverrides` from a rule target's
  `BatchParameters`, even though `ArrayProperties` is accepted and echoed back as target metadata
  (see EventBridge section above). An EventBridge-triggered Batch job cannot fan out as an array or
  run as MNP today; only a direct `SubmitJob` call can.
- `ListJobs` with `arrayJobId` ignores the `filters` parameter (only `jobStatus` is honored for
  children). This matches AWS's own note that filters don't apply to child jobs, but it means array
  children can't be filtered by `JOB_NAME`/`JOB_DEFINITION`/etc.
