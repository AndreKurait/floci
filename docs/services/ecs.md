# ECS (Elastic Container Service)

**Protocol:** JSON 1.1
**Endpoint:** `POST /` + `X-Amz-Target: AmazonEC2ContainerServiceV20141113.<Action>`

ECS emulates clusters, task definitions, tasks, and services. In the default configuration tasks run as real Docker containers. Set `mock: true` (enabled automatically in tests) to run tasks as in-process stubs without Docker.

A value an enum-typed member does not have is rejected with `InvalidParameterException` rather
than treated as absent. That matters more than it sounds: a `launchType` of `EC22` silently
ignored would fall through to Floci's default and place the task on Fargate, which is neither
what the caller asked for nor what AWS answers.

## Supported Operations

Every operation reads a member sent as `null` as one left out, in nested structures too: `UpdateService` with a null
`desiredCount` keeps the count, and `CreateCluster` with a null `clusterName` creates `default`. A null in a list stays.
A null value in a map, such as a Docker label, is left out as well, which is Floci's own choice.

### Clusters

| Operation | Description |
|---|---|
| `CreateCluster` | Create a cluster (idempotent) |
| `DescribeClusters` | Describe one or more clusters |
| `ListClusters` | List cluster ARNs |
| `UpdateCluster` | Update cluster settings |
| `UpdateClusterSettings` | Update `containerInsights` and other settings |
| `PutClusterCapacityProviders` | Associate capacity providers with a cluster |
| `DeleteCluster` | Delete an empty cluster |

A cluster round-trips what it was created with: `settings`, `tags`, `configuration`,
`serviceConnectDefaults`, `capacityProviders` and `defaultCapacityProviderStrategy` are all
accepted on `CreateCluster` and returned as sent. `UpdateCluster` replaces only the members the
request named, leaving the ones it omits alone; `UpdateClusterSettings` replaces `settings`
outright.

`DescribeClusters` returns `settings`, `tags`, `statistics`, `attachments` and `configuration`
only when `include` asks for them, one of `SETTINGS`, `TAGS`, `STATISTICS`, `ATTACHMENTS` and
`CONFIGURATIONS`; any other value is rejected. A member that was asked for is returned even when
it is empty, so a client can tell an empty answer from a withheld one. `STATISTICS` reports the
eight documented counts split by launch type (`runningEC2TasksCount`, `runningFargateTasksCount`,
`pendingEC2TasksCount`, `pendingFargateTasksCount`, `activeEC2ServiceCount`,
`activeFargateServiceCount`, `drainingEC2ServiceCount`, `drainingFargateServiceCount`) as
name/value strings. The API reference spells one of those names `RunningFargateTasksCount`; Floci
follows the wire, which is lower camel case like the other seven. The reference also describes
`pendingTasksCount` as tasks in the `PENDING` state, but ECS counts a task as pending from
`RunTask` until it runs, so Floci's count and the two pending statistics include a `PROVISIONING`
task too. `ATTACHMENTS` is always an empty list, because Floci creates no managed scaling policies
to attach.

`DescribeClusters` reports a cluster it cannot resolve as a `MISSING` entry in `failures` rather
than dropping it, as `DescribeServices` and `DescribeTasks` do. `ListClusters` pages with
`maxResults` (1 to 100) and `nextToken`, returning up to 100 ARNs when the request names neither.

`DeleteCluster` only deletes an empty cluster, and says which way it is not empty:
`ClusterContainsServicesException` while a service is still `ACTIVE`,
`ClusterContainsContainerInstancesException` while a container instance is still registered, and
`ClusterContainsTasksException` while a task is still running. Delete the services, deregister the
instances and stop the tasks first, as on AWS.

### Task Definitions

| Operation | Description |
|---|---|
| `RegisterTaskDefinition` | Register a new revision of a task definition |
| `DescribeTaskDefinition` | Describe a task definition by family:revision or ARN |
| `ListTaskDefinitions` | List task definition ARNs |
| `ListTaskDefinitionFamilies` | List task definition family names |
| `DeregisterTaskDefinition` | Mark a revision INACTIVE |
| `DeleteTaskDefinitions` | Delete one or more task definitions |

A task definition round-trips whole. Members Floci acts on are modelled
(`ephemeralStorage`, `pidMode`, `ipcMode`, `runtimePlatform`, and at container level `dependsOn`,
`startTimeout`, `stopTimeout`, `restartPolicy`, `user`, `workingDirectory`, `readonlyRootFilesystem`,
`environmentFiles`, `dockerLabels`, `repositoryCredentials` and the rest); a container's
`ulimits` are applied as Docker ulimits (`-1` is unlimited, and limits it does not name keep the
daemon's defaults) and also returned as registered; everything else,
such as `proxyConfiguration`, `resourceRequirements`,
`systemControls` and placement constraints, is kept verbatim and returned as registered. A client
that reads back what it wrote (Terraform, or a deploy tool verifying its own
`RegisterTaskDefinition`) sees no drift. A task runs its images for the architecture its
`runtimePlatform.cpuArchitecture` names (`X86_64` as `linux/amd64`, `ARM64` as `linux/arm64`):
a local image built for that platform is used as is, a pull asks the registry for that platform,
and the container is created for it, so an `X86_64` task runs under emulation on an arm64 Docker
host. Without a `cpuArchitecture` a task runs on the Docker host's own architecture. An `AWS::ECS::TaskDefinition` in a
CloudFormation template is read as the ECS handler reads it (see
[CloudFormation](cloudformation.md#ecs-task-definitions)) and then registered the same way, so it
is returned in the API's shape and checked against the Fargate rules below exactly as if the task
definition had been registered through the API. As CloudFormation's handler does, it sends the
`devices` and `tmpfs` lists of a container's `LinuxParameters` empty when the template has none.

The round trip reaches inside the members Floci does parse. A port mapping keeps its `name`,
`appProtocol` and `containerPortRange`, which is what a service's `serviceConnectConfiguration`
and `vpcLatticeConfigurations` reference by name, and a volume keeps the configurations Floci
backs with nothing: `dockerVolumeConfiguration`, `fsxWindowsFileServerVolumeConfiguration`,
`s3filesVolumeConfiguration` and `configuredAtLaunch`.

`compatibilities` is derived from the definition rather than echoed from
`requiresCompatibilities`: ECS reports the launch types a definition actually works on, so an
`awsvpc` definition with a valid Fargate size pair and no Fargate-unsupported parameters comes
back as `["EC2", "FARGATE"]` even when it never asked for FARGATE. `EXTERNAL` is added for any
network mode other than `awsvpc`, which ECS Anywhere instances do not support. The derivation runs
Fargate's own registration rules, so it can never disagree with what `requiresCompatibilities:
["FARGATE"]` would have accepted.

`requiresAttributes` names the container instance capabilities the definition needs for EC2
placement. ECS derives these from the container agent's capability model, which AWS does not
publish in full, so Floci derives the subset whose names appear verbatim in the AWS documentation:
the base `com.amazonaws.ecs.capability.docker-remote-api.1.18`, `ecs.capability.task-eni` for
`awsvpc`, `com.amazonaws.ecs.capability.task-iam-role` (or
`...task-iam-role-network-host` under `host` networking) for a `taskRoleArn`,
`com.amazonaws.ecs.capability.logging-driver.<driver>` per container log driver,
`com.amazonaws.ecs.capability.ecr-auth` for an ECR image, and
`com.amazonaws.ecs.capability.privileged-container`. Capabilities outside that set are not
reported.

A revision goes ACTIVE, then INACTIVE on `DeregisterTaskDefinition` (which stamps
`deregisteredAt`), then `DELETE_IN_PROGRESS` on `DeleteTaskDefinitions` (which stamps
`deleteRequestedAt`). Both refuse a reference that names only the family. `DeleteTaskDefinitions`,
which takes at most 10 per call, deletes the revisions it can and answers one that is still `ACTIVE`
or does not exist under `failures`, in AWS's words. A deleted revision is not dropped, because
AWS keeps describing it and the tasks already on it keep running; it just cannot start anything new,
so `RunTask`, `CreateService` and `UpdateService` refuse it.

`ListTaskDefinitions` lists only `ACTIVE` revisions unless another `status` is asked for, orders
them lexicographically by family and then numerically by revision (`sort: DESC` reverses it, so
revision 11 sorts after revision 2 rather than before it), and pages with `maxResults` and
`nextToken`.

`ListTaskDefinitionFamilies` filters on `familyPrefix` and on `status`, where `ACTIVE` keeps the
families with at least one ACTIVE revision, `INACTIVE` the families with none, and `ALL` (the
default) keeps both. It pages with `maxResults` and `nextToken` the same way.

At launch, a container's `dependsOn` decides the start order, and a `COMPLETE`, `SUCCESS` or
`HEALTHY` condition holds the dependent container until the dependency gets there. As on AWS, the
`startTimeout` of the container waited for bounds the wait, counted from that container's start, and
without one the wait lasts as long as that container runs, also while its health check fails. The task
stops with `TaskFailedToStart` as soon as the condition cannot be met any more: the container waited
for exited before it was healthy or with another code than `SUCCESS` needs, or has no health check. On
AWS a task outside a service can wait on in those cases.

A container with an enabled `restartPolicy` is started again when it exits, while its task keeps
running: when its exit code is not among the `ignoredExitCodes` and it ran for
`restartAttemptPeriod` seconds (60 to 1800, 300 by default) since it last started. It is the same
Docker container, so it keeps its files, and Floci registers the address and host ports it has then
with its load balancers and in Cloud Map again. Floci notices the exit on the next scheduler tick, up
to 5 seconds later. The version 4 task metadata reports the container's `RestartCount`.

A container's `cpu` becomes its CPU shares, its `memory` its hard limit, and a container without a
`memory` of its own is capped at the task's; the task's `cpu` becomes a CPU quota. `stopTimeout` is
the grace period the container gets on teardown, 30 seconds by default as on AWS. A container still
running when its grace period is up is killed, so its exit code is always reported. The containers of
a task stop side by side, but, as on ECS, one that others depend on stops only after they have ended:
those that name it in `dependsOn` or `volumesFrom` and, for a FireLens log router, those that log through
it, so the router still gets their last lines.

Floci waits for these grace periods too when it ends itself or its state is reset, up to 120 seconds for
a container that ignores SIGTERM. `FLOCI_SERVICES_ECS_MAX_SHUTDOWN_STOP_TIMEOUT_SECONDS`
(`floci.services.ecs.max-shutdown-stop-timeout-seconds`), for example `5`, limits each of them then.
`StopTask`, deployments and scaling in keep the container's own.

A container's `healthCheck` is its Docker health check, with ECS's defaults for the members it leaves
out (`interval` 30, `timeout` 5, `retries` 3), and it is what `healthStatus` and a `HEALTHY`
dependency go by. As on ECS, a `HEALTHCHECK` in the image is not used: a container with no
`healthCheck` in its definition runs none and reports `UNKNOWN`, so a `HEALTHY` dependency on it is
never met. A definition without a `startPeriod`, or with `0`, keeps the one an image's `HEALTHCHECK`
declares, because Docker reads zero as unset.

As on ECS, the first check runs after one `interval`, so a container that waits for a `HEALTHY` one with
the default interval starts 30 seconds behind it, however fast that one is ready. For a faster local start,
set `FLOCI_SERVICES_ECS_MAX_HEALTH_CHECK_START_INTERVAL_MILLIS`
(`floci.services.ecs.max-health-check-start-interval-millis`), for example `5000`. A container is then
checked at least that often until it is healthy for the first time, but no longer than its `startPeriod`
or one `interval`, whichever is longer. After that its own `interval` holds, and failures count towards its
`retries` as they do without the setting. The API reports the definition's values unchanged. Docker supports
this since version 25 (API 1.44); an older engine checks as without the setting.

A container's `linuxParameters` reach Docker as ECS documents them. `initProcessEnabled` runs an
init process as PID 1 (`docker run --init`) that forwards signals and reaps orphaned processes;
`capabilities` are added and dropped (`--cap-add`, `--cap-drop`); each of `devices` is exposed
(`--device`), with read, write and mknod when it names no `permissions` and at its `hostPath` when
it names no `containerPath`; `sharedMemorySize` sizes `/dev/shm` in MiB (`--shm-size`); each of
`tmpfs` is mounted at its `containerPath` with its `mountOptions` and `size` in MiB (`--tmpfs`);
`maxSwap` caps memory plus swap at the container's hard limit plus that many MiB (`--memory-swap`,
so `0` means no swap), and `swappiness` (`--memory-swappiness`) goes with it: as on ECS,
`RegisterTaskDefinition` refuses a `maxSwap` without a `swappiness`, and drops a `swappiness`
without `maxSwap` from the definition it stores. A container with no hard limit, neither its own
`memory` nor the task's, gets no swap limit, because Docker cannot limit swap without one, but
still its `swappiness`. A daemon on cgroup v2 discards
`swappiness`, as Amazon Linux 2023 does. Inside a task behind a security group, `NET_ADMIN` and
`NET_RAW` stay dropped whatever `capabilities` adds, because the group is enforced in the network
namespace the task's containers share.

A container's `ulimits` reach Docker as `--ulimit name=soft:hard`, each replacing the daemon's
default for the resource it names, with `-1` as unlimited. On Fargate, the soft and hard `nofile`
limits both default to `65535` unless the container sets its own valid `nofile` entry. All other
omitted limits keep the daemon's defaults. An entry Docker would refuse, with a name the `Ulimit` reference does
not list, without both limits as whole numbers of `-1` or more, or with a soft limit above its hard
limit, is skipped with a warning in the log, so the task still starts.

Adding a capability outside Docker's default set (`AUDIT_WRITE`, `CHOWN`, `DAC_OVERRIDE`, `FOWNER`,
`FSETID`, `KILL`, `MKNOD`, `NET_BIND_SERVICE`, `NET_RAW`, `SETFCAP`, `SETGID`, `SETPCAP`, `SETUID`,
`SYS_CHROOT`) and `SYS_PTRACE`, which Fargate allows, widens what the container can do on the host,
so in Docker mode `RunTask` and `StartTask` refuse a task that adds one, or `ALL`, with a
`ClientException` unless the operator sets `FLOCI_SERVICES_ECS_ALLOW_PRIVILEGED_CONTAINERS=true`, as for
`privileged: true`.

A device hands the container the host's hardware, so Floci refuses one as it refuses a host volume:
by default, unless its `hostPath` is under `floci.services.ecs.host-volume-roots`
(`FLOCI_SERVICES_ECS_HOST_VOLUME_ROOTS`) or `floci.services.ecs.allow-unsafe-host-volumes` is set,
at `RegisterTaskDefinition` after AWS's own checks and again at launch. `RegisterTaskDefinition`
reads the members as AWS does: a member of the wrong JSON type is refused with the deserializer's
message (`STRING_VALUE cannot be converted to Integer`, `Unexpected value type in payload`, ...) before
any other check, walking the shapes vendored in `src/main/resources/aws/ecs-request-shapes.json`
(generated by `tools/aws/regen_ecs_shapes.py` from the botocore release pinned in
`tools/aws/requirements.txt`), a number is stored as an integer with its fraction dropped and its range capped to
32 bits, a boolean may come as text in any case, and a null member is left out. Every member of every container
definition is walked this way before it is read, so a `privileged` of `1` is refused with
`NUMBER_VALUE cannot be converted to Boolean` rather than read as true; IAM gives such a value no `ecs:privileged`,
so a deny on privileged containers never meets a request that goes on. `ecs:privileged` is a key AWS types as one
value, so each container definition is checked on its own with its own `privileged`, and a deny on privileged
containers refuses a task definition with any privileged container, wherever it is listed. The container's booleans, a mount point's and
a `volumesFrom` entry's `readOnly` included, are then read as the deserializer reads them, so `"TRUE"` is true.

`firelensConfiguration` is stored and returned the same way. `RegisterTaskDefinition` rejects a
missing or unsupported `type` (`fluentd` and `fluentbit` only), and a task using `awsfirelens`
must name exactly one router: a task definition with two FireLens routers, or a router publishing
port `24224`, is rejected at launch. A `fluentbit` or `fluentd` FireLens
container is acted on at launch: Floci generates the router config (unix socket input, TCP forward
on bridge/awsvpc, ECS metadata, optional include of a `config-file-type=file` or `s3` extra
config, and one output per `awsfirelens` container), starts that router first, and points application
containers with `logDriver: awsfirelens` at the generated unix socket. As the ECS agent does, the router
starts first only while it declares no `dependsOn` of its own: a router that waits on another container
starts in `dependsOn` order, and the containers that log to it connect once it is up. What a container
logs before it exits is lost when it exits before the router starts. In `awsvpc` mode with a shared task
namespace, a container started ahead of the router still gets `FLUENT_HOST=127.0.0.1` and `FLUENT_PORT`;
without one, Floci learns the router's address only once it runs, so such a container gets neither. In
`bridge` mode an `awsfirelens` container ordered ahead of the router fails the task, as the ECS agent
cannot give it the router's bridge address. A container with
`logDriver: awslogs` streams to CloudWatch Logs through Floci, in the `awslogs-group` log group
and the `awslogs-region` region (the task's region when it is not set). The log stream is
`<awslogs-stream-prefix>/<container-name>/<task-id>`, or the Docker container ID when no prefix is
set, as on AWS. Floci creates the log group when it does not exist, even without
`awslogs-create-group`. With IAM enforcement on, the stream is created and the lines are written as the
task execution role, or, for a task without one on a container instance, as the instance's role, which need
`logs:CreateLogStream` and `logs:PutLogEvents`, and `logs:CreateLogGroup` where the group does not exist
([AWS](https://docs.aws.amazon.com/AmazonECS/latest/developerguide/using_awslogs.html)). A task whose role may not
create the group or the stream stops before that container starts, with `ResourceInitializationError: failed to
initialize logging driver` and the refusal as its `stoppedReason`; a line the role may not write is left out of
CloudWatch Logs. A task without an execution role that Floci runs on no EC2 instance it has, where AWS would leave the
task unplaced, has no role to ask: it starts, and its output is in Floci's own log alone. A container with no
`logConfiguration`, or with another log driver, sends
nothing to CloudWatch Logs; its output still appears in Floci's own log.
An `[OUTPUT]` for an AWS destination whose plugin reads a URL from `endpoint` (`s3`,
`cloudwatch`, `firehose`) also gets `Endpoint` set to Floci's container-reachable base URL. The
Fluent Bit AWS plugins take a custom endpoint only from their own configuration and ignore the
`AWS_ENDPOINT_URL` injected into the container, so without it the router would ship logs to the
real service. An `endpoint` set in the task definition's log options is never overwritten, so
aiming one output at real AWS still works, and outputs declared in an `@INCLUDE`d or
`config-file-type=s3` config are not visible to Floci and keep whatever endpoint they were
written with.
The upstream C plugins (`cloudwatch_logs`, `kinesis_firehose`, `kinesis_streams`) are left
alone instead. They hand `endpoint` to `getaddrinfo` as a bare host name rather than parsing it as
a URL, and they always dial TLS, so Floci's `http://host:port` base URL fails there as
`Misformatted domain name` and a bare host fails certificate verification; no output-level switch
disables either. On the `aws-for-fluent-bit` 3.x line these plugins also honour a separate `port`
(undocumented for `kinesis_firehose` and `cloudwatch_logs`, but it works), so an output can be
aimed at Floci's port, but it still cannot complete the TLS handshake. Those outputs go wherever
the task definition points them.
An injected `http://` endpoint also gets `tls Off`. Fluent Bit 1.9 (the `aws-for-fluent-bit` 2.x
and `:latest` line) still calls `flb_tls_session_create` on HTTP S3 and SIGSEGVs on a NULL
TLS context; the scheme alone is not enough. A `tls` the task definition already set is left
alone.
The TCP forward listens on `0.0.0.0` rather than AWS's awsvpc `127.0.0.1` because Floci shares a
network namespace only when security-group enforcement or
[a shared task network](#same-task-localhost-for-awsvpc-tasks) gives an awsvpc task one. Such a task
gets `FLUENT_HOST=127.0.0.1`, the value the ECS agent sets for awsvpc. In every other case, the
injected `FLUENT_HOST` (the router's container IP) must be reachable. Fluent Bit
config is written to `/fluent-bit/etc/fluent-bit.conf`. Fluentd config is
written to `/fluentd/etc/fluent.conf` and uses `@type` (not `Name`) for output plugins; Floci
does not inject an `endpoint` into Fluentd outputs.
FireLens uses a bounded socket-volume name derived from the complete deployment and task identity,
while its Docker labels retain the full configured resource namespace. The inspected host socket
path must fit Linux's 107-byte Unix socket pathname limit. An unusually long Docker data root can
still exceed that limit; launch then fails before creating containers and retains any failed volume
cleanup for retry. Operator-named volumes are unaffected.

FireLens configuration archive uploads retry transient Docker connection failures up to six
attempts, with exponential backoff starting at 500 ms. Each attempt sends the complete prebuilt
archive through a fresh byte-backed stream, without a streaming pipe or writer thread.
The router and application containers start only after the upload succeeds;
permanent errors or exhausted retries follow the existing task-launch cleanup path.
`config-file-type=s3` follows where ECS itself draws the line. `RegisterTaskDefinition` rejects
it for a Fargate-compatible task definition, with `Fargate launch type does not support
FirelensConfiguration config file from 's3'`, and rejects a `config-file-value` that is not an S3
object ARN with `Invalid arn syntax`. A Fargate task can still take its config from S3 the way AWS
documents, by giving the aws-for-fluent-bit init process its `aws_fluent_bit_init_s3_*`
environment variables. ECS never inspects those and Floci passes them through, so that
registration is accepted here too; the init process reads the task metadata endpoint before
downloading, and Floci serves one (see [Task metadata endpoint](#task-metadata-endpoint)).
Floci does not validate a task definition's `compatibilities` /
`requiresCompatibilities` against `RunTask` `launchType`; a Fargate-compatible
definition can still be run with `launchType=EC2` (and the reverse).
On an EC2-compatible task definition Floci reads the object from its own S3, writes it to the
fixed `external.conf` path next to the generated config (`/fluent-bit/etc/external.conf` or
`/fluentd/etc/external.conf`), and includes it from there, matching the paths the ECS agent uses.
The object is read before any container is created, so a missing bucket or key stops the task with
the agent's reason, `Unable to download firelens s3 config file: unable to download s3 config
<key> from bucket <bucket>: <detail>`, instead of leaking a started router. With IAM enforcement on
the object is read as the [task execution role](#container-secrets), which needs `s3:GetObject` on it; one that
may not read it stops the task with the same reason. The `s3:GetBucketLocation` on the bucket that the role
[also needs on AWS](https://docs.aws.amazon.com/AmazonECS/latest/developerguide/task_execution_IAM_role.html) is not
asked for. Shared network
namespaces (AppConfig agent on `127.0.0.1:2772`) are not implemented.

Container `volumesFrom` entries are also stored and returned. In Docker mode, source containers
are launched before their consumers and their declared volumes are inherited with the requested
read-only or read-write access mode. Startup ordering also respects FireLens router dependencies;
cycles involving both volume inheritance and log routing are rejected before containers start.

`RegisterTaskDefinition` without a `family` is refused with `ClientException`, `Family should not be null or empty.`

A definition Amazon ECS does not take is refused with `ClientException` and AWS's message, and adds no revision to its
family. Stored definitions are not checked again. Whatever the launch type:

- One to ten containers, at least one of them essential, each with a unique `name` and an `image`. A family, a
  container and a volume have a name of up to 255 letters, digits, underscores and hyphens.
- A task-level `cpu` of at least 128, no less than what the containers reserve together, a container's `memory` no
  larger than the task's and no smaller than its own `memoryReservation`.
- A `healthCheck` within AWS's bounds: `interval` 5 to 300, `timeout` 2 to 60, `retries` 1 to 10, `startPeriod` 0 to
  300.
- `mountPoints` name volumes of the definition, `volumesFrom` its containers. A `dependsOn` with `HEALTHY` waits for a
  container with a `healthCheck`, one with `SUCCESS` or `COMPLETE` for a container that is not essential.
- With `awsvpc` or `host`, a `hostPort` is left out or the `containerPort`. With `awsvpc`, no `links`, `hostname`,
  `dnsServers` or `extraHosts`
  ([AWS](https://docs.aws.amazon.com/AmazonECS/latest/APIReference/API_ContainerDefinition.html)).
- An execution role with `secrets` or `repositoryCredentials`, and a role of the caller's own account (`Role is
  not valid`).
- No `dockerLabels` under `com.amazonaws.ecs`, no soft `ulimits` limit above the hard one, `systemControls` of the
  container's own namespaces, a FireLens router with the `awsfirelens` log driver.

### Tasks

| Operation | Description |
|---|---|
| `RunTask` | Launch one or more task instances |
| `StartTask` | Start a task on specific container instances |
| `StopTask` | Stop a running task |
| `DescribeTasks` | Describe one or more tasks |
| `ListTasks` | List task ARNs (filterable by cluster, family, service, status) |
| `UpdateTaskProtection` | Set scale-in protection for tasks |
| `GetTaskProtection` | Get current task protection state |
| `ExecuteCommand` | Open an ECS Exec session into a container (see [ECS Exec](#ecs-exec)) |

### Fargate

A task definition that declares `FARGATE` in `requiresCompatibilities` is held to Fargate's rules
at registration:

- `awsvpc` network mode.
- A task-level `cpu` and `memory` forming one of the documented pairs, from 256 CPU units through
  32768 (the 32 vCPU tier offers only 60 GB, 120 GB and 244 GB), in CPU units or the `1 vCPU` and
  `1 GB` string forms. Windows rules out the sub-vCPU sizes.
- An `ephemeralStorage.sizeInGiB` between 21 and 200.
- An execution role for an image of an ECR repository and for the `awslogs` log driver
  ([AWS](https://docs.aws.amazon.com/AmazonECS/latest/developerguide/task_execution_IAM_role.html)), which also needs
  an `awslogs-stream-prefix`.
- A `stopTimeout` between 2 and 120.
- None of the parameters that are not valid in a Fargate task: `disableNetworking`,
  `dnsSearchDomains`, `dockerSecurityOptions`, a `GPU`
  `resourceRequirements` entry, `ipcMode`, `placementConstraints`, `privileged`,
  `linuxParameters.devices` (an empty list passes), `linuxParameters.sharedMemorySize`,
  `linuxParameters.maxSwap`, `linuxParameters.swappiness`, a `linuxParameters.capabilities.add`
  entry other than `SYS_PTRACE` as written (`sys_ptrace` is refused by name), a `pidMode` other
  than `task`, or a host volume with a `sourcePath`. All of them are accepted on an EC2-compatible
  definition. The `linuxParameters` among them are checked in that order, with AWS's messages.
- Whatever the launch type, in this order and with AWS's messages: every `capabilities` entry one
  of the names the KernelCapabilities reference lists, in any case and without a `CAP_` prefix
  (`Unrecognized Linux capabilities in add: [CAP_NET_ADMIN]`); every device with a `hostPath`, and
  only `read`, `write` and `mknod` as `permissions`, as written; every `tmpfs` mount with a
  `containerPath`, a `size` above zero and `mountOptions` the Tmpfs reference lists, as written and
  with any `=value`; a `sharedMemorySize` above zero; and a `maxSwap` only with a `swappiness`, of
  zero or more, with a `swappiness` from 0 to 100. These come before the Fargate rules. The stored
  `capabilities` always carry both an `add` and a `drop` list, as on AWS.
- A `dependsOn` graph that names only containers of the same task definition and has no cycle.

A launched Fargate task reports what AWS reports: `platformVersion` (with `LATEST` resolved to a
concrete version, as AWS resolves it) and `platformFamily` (`Linux`, or the Windows Server family
from the task definition's `runtimePlatform.operatingSystemFamily`), `connectivity` and
`connectivityAt`, `healthStatus`, `stopCode`, `version`, `availabilityZone`, `attributes` with
`ecs.cpu-architecture`, `pullStartedAt` / `pullStoppedAt` / `stoppingAt` / `executionStoppedAt`,
`ephemeralStorage` and `fargateEphemeralStorage`, and `enableExecuteCommand`. `overrides` is
always present with one `containerOverrides` entry per container, carrying whatever the request
overrode, which is how AWS answers a task nobody overrode. `group` defaults to `family:<family>`
for a `RunTask` and is `service:<name>` for a service's tasks. A container that asked for no CPU
units reports `"cpu": "0"`, as on AWS.

A task's `attachments` entry is an `ElasticNetworkInterface` carrying `subnetId`,
`networkInterfaceId`, `macAddress`, `privateDnsName` and `privateIPv4Address`. `DescribeTasks` and
`DescribeServices` report tags only when the request asks for them with `include: ["TAGS"]`, as
`DescribeTaskDefinition` already did.

A request names a task by its ID or its full ARN, and finds it only in the `cluster` it gives, or in
the `default` cluster when it gives none, of its own account and Region. `DescribeTasks`,
`GetTaskProtection` and `UpdateTaskProtection` report a task they do not find as a
[`MISSING` entry in `failures`](https://docs.aws.amazon.com/AmazonECS/latest/developerguide/api_failures_messages.html),
which is what the `TasksRunning` and `TasksStopped` waiters treat as terminal. `StopTask` and
`ExecuteCommand` answer `InvalidParameterException`. `StopTask`, `ExecuteCommand` and
`UpdateTaskProtection` also refuse an ARN of another cluster, account or Region or of no task, and
every operation refuses a cluster ARN of another account or Region.

The task protection and task set operations require a `cluster`, as on AWS, and answer
`InvalidParameterException` without one. The tag operations find a task, like every other resource, by
its full ARN in the request's account and Region.

`CreateService` refuses a `serviceName` that is missing or empty, has other characters than letters, digits,
hyphens and underscores, or is longer than 255 characters, with AWS's `InvalidParameterException`. An
`AWS::ECS::Service` without a `ServiceName` gets a generated one. A service that an earlier version of Floci
stored under such a name can still be read, updated and deleted.

`CreateService` and `UpdateService` refuse what Amazon ECS refuses, with its message and nothing of the request stored.
What a service has stored already is not checked again, and an update may name it once more, as a stack's update does
with every property. `CreateService` needs a `desiredCount` for a `REPLICA` service
([AWS](https://docs.aws.amazon.com/AmazonECS/latest/APIReference/API_CreateService.html)) and an active task
definition, and both hold a request to these:

- One of `launchType` and `capacityProviderStrategy`. A definition whose `requiresCompatibilities` names other launch
  types alone does not run on `FARGATE`. One that names none does, where AWS asks whether it could have named it.
- On `FARGATE`, no `DAEMON` service, `placementStrategy`, `placementConstraints` or Classic Load Balancer. On `EC2`, no
  `platformVersion` and no `assignPublicIp` of `ENABLED`. At most 5 strategies and 10 constraints.
- An `awsvpcConfiguration` with 1 to 16 `subnets` for an `awsvpc` definition, and none for another.
- A `maximumPercent` of at least 100 and a `minimumHealthyPercent` from 0 to 100, not both 100. A
  `deploymentCircuitBreaker` and `alarms` are turned on with the `ECS` deployment controller alone.
- A load balancer's `containerName` and `containerPort` are the definition's, and so are those of a `serviceRegistries`
  entry, which `bridge` and `host` tasks need.
- The task definition and the network configuration of a service with the `CODE_DEPLOY` controller change through
  CodeDeploy.

A created service reports the documented defaults: `propagateTags` is `NONE` and
`healthCheckGracePeriodSeconds` is `0` when the request sets neither. A `role` is accepted only on
a load-balanced service whose task definition does not use `awsvpc`, which is the only case AWS
permits it in.

A Fargate service retains its requested `platformVersion`, defaulting to `LATEST` when omitted.
`CreateService`, `UpdateService` and `DescribeServices` return that setting, while its tasks,
deployments and service revisions report the resolved version (`1.4.0` for `LATEST`). Updating
between `LATEST` and that concrete version changes the service setting without rolling the
deployment. Rollback restores the requested version from the successful revision. Older persisted
revisions without that setting restore their stored platform version. EC2 services omit the platform members.

A described service always carries `events` and `taskSets`, empty list and all, so a client can
tell an empty answer from a member Floci never wrote. `taskSets` holds the service's task sets, the
same ones `DescribeTaskSets` returns, which is where a blue/green deploy tool reads them from.
`events` is derived from the service's current state rather than replayed from a rollout, the same
way `deployments` is: a service that has converged reports the one event tools poll for,
`(service <name>) has reached a steady state.`, with an id stable across calls; one that finds no
container instance in its cluster reports that it `was unable to place a task` and why, and goes on
trying, at once when an instance registers; any other one still converging reports none. Each `deployments` entry carries the placement it runs under, its
`launchType` or `capacityProviderStrategy`, `platformVersion`, `platformFamily` and
`networkConfiguration`, not only its id and counts.

`RunTask` and `StartTask` refuse what Amazon ECS refuses, with its `InvalidParameterException`, before a task starts:
an inactive task definition, `overrides` whose containers no longer fit in the task or whose `memory` is under the
`memoryReservation`, more than 8,192 characters of them, a `clientToken` of more than 64, and a `volumeConfigurations`
entry for a volume the definition does not have as `configuredAtLaunch`. `RunTask` also refuses what `CreateService`
does of a launch type, placement, network configuration and platform version.

A `RunTask` repeated with its `clientToken` answers the tasks of the first request instead of starting others, and
another request with that token gets a `ConflictException` whose `resourceIds` name those tasks. A token counts in its
cluster, [for 24 hours](https://docs.aws.amazon.com/AmazonECS/latest/APIReference/ECS_Idempotency.html) or until an hour
after the last of its tasks stopped. A repeated `CreateService` or `CreateTaskSet` answers what the first one created,
until that is deleted. Floci forgets the tokens when it restarts.

`RunTask` places at most 10 tasks per call and rejects `propagateTags: SERVICE`, which is a
service-only option; `TASK_DEFINITION` copies the task definition's tags onto each task beside the
request's own `tags`, the request's value winning on a key in both; a request whose tasks would carry more than
50 tags that way is refused with `InvalidParameterException` before any task is launched. Under IAM enforcement only the request's
`tags` are checked (`aws:RequestTag`, `aws:TagKeys` and `ecs:TagResource`), not the propagated ones.
With `enableECSManagedTags` on, `RunTask`, `StartTask` and a service tag each task they start with
`aws:ecs:clusterName`, and a service with `aws:ecs:serviceName` too. These do not count toward the 50 tags, and
changing the setting of a service leaves its running tasks as they are. A request that sets a tag whose key
or value starts with `aws:`, or removes one with such a key, is refused with `InvalidParameterException`, as is an
`AWS::ECS::Service` or `AWS::ECS::CapacityProvider` that declares one.
`StartTask` requires the `containerInstances` it places onto, at most 10 of them. It starts a task on each
one that can take it and reports every other in `failures`, by its ARN without the cluster's name:
`MISSING` for one the cluster does not have, `INACTIVE` for a deregistered one, `DRAINING` for a draining one
and `AGENT` for one whose agent is disconnected. An ARN that names another cluster, and an ID that is not
32 or 36 characters long, refuse the whole request before any task starts.

`RunTask` and `StartTask` answer before the task's images are pulled, as AWS does. An `awsvpc` task
comes back `PROVISIONING` with its ENI attachment `PRECREATED`, and any other task `PENDING`, each
with its containers `PENDING`. The task then moves to `RUNNING` in the background. A launch that
fails, on an image that cannot be pulled for example, shows in `DescribeTasks` as `STOPPED` with
`stopCode` `TaskFailedToStart`. A `StopTask` on a task still launching answers with the task's status
unchanged and `desiredStatus` `STOPPED`; the task then stops without its containers ever starting,
or as soon as they have.

The service scheduler starts the tasks of all services at the same time. A task whose image is still
being pulled, or whose containers wait for each other, holds up no other one, and counts in its
service's `pendingCount` until it runs.

`ListTasks` filters by `cluster`, `family`, `desiredStatus`, `launchType`, `containerInstance`,
`serviceName` and `startedBy`, and pages with `maxResults` and `nextToken` (100 per page by
default). A request that names no `cluster` lists the `default` cluster's tasks. The default filter is a desired status of `RUNNING`, so a listing that has not asked for
stopped tasks does not get them, `PENDING` matches nothing (ECS never sets that desired status),
and `startedBy` has to be the only filter in the request.

On `UpdateService`, the changes that start new tasks roll the deployment: the task definition, the
network configuration, the load balancers, the service registries, the Service Connect
configuration, `platformVersion` and `forceNewDeployment`. The ones AWS documents as not
triggering a deployment (`desiredCount`, `deploymentConfiguration`, `enableExecuteCommand`,
`enableECSManagedTags`, `propagateTags`, `healthCheckGracePeriodSeconds`,
`availabilityZoneRebalancing`, the capacity provider strategy and the placement members) are
applied without rolling anything. An update replaces only the members it names: one that sends
`placementStrategy` alone leaves a `placementConstraints` stored earlier in place, and an empty
array clears a member the way AWS clears it.

A service stores and returns `volumeConfigurations`, `vpcLatticeConfigurations`,
`gatewayConnectors` and `monitoring`, whether they come from the API or from a stack, and acts on
none of them: no EBS volume is attached, no target group is registered with VPC Lattice, no gateway
is started and no metric is sampled at the requested resolution.

When a service replaces or stops a task in Docker mode, the task remains `STOPPING` until its
containers are removed. The service scheduler runs these Docker stops in the background, up to
eight at a time, so a container waiting out its `stopTimeout` does not hold up the reconciliation
of other tasks and services; a `DAEMON` replacement still starts only once the task it replaces
is `STOPPED`. A failed Docker removal is retried on later reconciliation ticks, so the task is not
reported as `STOPPED` while its container may still be serving. `StopTask` answers once its stop
has landed, and on a task the scheduler is already stopping it waits for that stop rather than
starting a second one. `DeleteService` answers once the service's tasks have stopped, those that were
still starting included, so the cluster can be deleted next.

In Docker mode, an essential container exiting stops the other containers in its task,
including when it exits successfully. An omitted `essential` flag defaults to true. Floci reports
`EssentialContainerExited` and `Essential container in task exited`, retaining each container's
exit code. A nonessential container's exit updates that container to `STOPPED` without stopping
its still-running siblings. Remaining containers are stopped through the same background stop
and retry path described above. When an essential exit initiates the stop, Floci deregisters its
load-balancer targets but stops the siblings without waiting for the service-replacement drain
period. Graceful service replacements retain their configured drain delay.

Every `awsvpc` task gets a real ENI in the subnet it asked for, in Docker and in mock mode alike,
and reports it as an `attachments` entry with its `networkInterfaceId`, `privateIPv4Address` and
`subnetId`; the task's containers report the same interface in `networkInterfaces`. A subnet that
does not exist fails the request rather than being ignored. While the task runs, `ec2
DescribeNetworkInterfaces` reports that ENI as `in-use` and refuses to delete it, so it never
answers a search for a free interface; it carries no EC2 attachment, every member of one naming an
instance that a task does not have. Once the task stops, the ENI is released and the ECS
attachment is reported as `DELETED`. Security-group enforcement
(`FLOCI_NETWORK_SECURITY_GROUP_ENFORCEMENT_ENABLED`) adds packet filtering on top of the ENI; it is
not needed for the ENI itself.

With Docker-backed VPC networks (`FLOCI_SERVICES_EC2_VPC_NETWORKS_ENABLED=true` and
`FLOCI_SERVICES_EC2_MOCK=false`), a Docker-mode task also joins its VPC's Docker network at the ENI
address, so an EC2 instance, a `VpcConfig` Lambda function or any other container on that network
reaches the task at the `privateIPv4Address` that `DescribeTasks` reports. AWS gives the whole task
that one address; Floci gives it to one container, the first in the task definition that maps a
port, else the first, and the task's other containers do not answer at it. A task with
[a shared task network](#same-task-localhost-for-awsvpc-tasks) gives it to the helper holding its
namespace instead, so every container answers at it. A task in a security-group protected namespace
keeps that namespace and does not join the VPC network.

#### Capacity providers

`capacityProviderStrategy` is honoured on `RunTask` and `CreateService`, including the built-in
`FARGATE` and `FARGATE_SPOT` providers. Tasks are spread the way ECS spreads them: the single entry
that declares a `base` is filled first, then the rest are split by weight, with the remainder of
the integer split going to the heaviest entries. A strategy and a `launchType` in the same request
are rejected, as is an unknown provider or a second `base`, and a cluster's
`defaultCapacityProviderStrategy` applies when a request carries neither. The documented bounds
are enforced: at most 20 providers in a strategy, a `weight` of 0 to 1,000 and a `base` of 0 to
100,000. A provider of `weight` 0 places nothing beyond its base, so a strategy naming several
providers that all weigh 0 is rejected; a lone provider of `weight` 0 still places the tasks,
since the request named no alternative.

A task placed through a provider reports `capacityProviderName` **and** the `launchType` that
provider resolves to. A service reports one or the other: `DescribeServices` omits `launchType`
for a service created with a strategy, and omits `capacityProviderStrategy` for one created with a
launch type, which is what AWS documents for the `Service` shape.

Service reconciliation calculates the provider split for the desired task count and fills deficits
using the current deployment's running tasks. Scale-out and stopped-task replacement account for
existing provider counts; tasks from a previous deployment do not cover the new deployment's targets.

With no launch type, no strategy and no cluster default, a task and a service are `EC2`.

A task placed on the `EC2` launch type, or on a capacity provider other than `FARGATE` and
`FARGATE_SPOT`, runs on an `ACTIVE` container instance of the cluster, and `DescribeTasks` reports
its `containerInstanceArn`. `RunTask` with the launch type takes the instances in turn. A service,
and any task of a capacity provider, takes the one running the fewest tasks: for a capacity
provider, among the instances registered for it when there are any, otherwise among those
registered for none. Placement constraints and strategies are not evaluated.

In a cluster without a container instance, `RunTask` with the `EC2` launch type fails with
`No Container Instances were found in your cluster.`, and an `EC2` service waits until one
registers. A task of a capacity provider still runs, without an instance, where AWS would leave it
unplaced.

#### Task metadata endpoint

Floci serves the task metadata endpoint, [version
4](https://docs.aws.amazon.com/AmazonECS/latest/developerguide/task-metadata-endpoint-v4-fargate.html)
and [version 3](https://docs.aws.amazon.com/AmazonECS/latest/developerguide/task-metadata-endpoint-v3-fargate.html),
and injects `ECS_CONTAINER_METADATA_URI_V4` and `ECS_CONTAINER_METADATA_URI` into every container it
launches. AWS serves both on the link-local address `169.254.170.2`. A task that gets [role
credentials](#task-iam-role-credentials) reaches that address through Floci's credentials proxy, so
its two variables point there, as on AWS. That keeps the endpoint reachable from a task whose route
table has no path to Floci's own port, such as an `awsvpc` task in an isolated subnet with VPC
routing on. Any other task is pointed at the same paths on Floci's own port. Applications and the
AWS SDKs read the environment variables rather than the address, so they work unchanged either way.

To read metadata for the whole task, append `/task` to the version 4 URI, as on
[AWS Fargate](https://docs.aws.amazon.com/AmazonECS/latest/developerguide/task-metadata-endpoint-v4-fargate.html).

```sh
curl -fsS "${ECS_CONTAINER_METADATA_URI_V4}/task"
```

The response includes `TaskARN` and the task's `Containers`. For the endpoint the AWS SDK
obtains credentials from, see [Task IAM role credentials](#task-iam-role-credentials).

| Path | Returns |
|---|---|
| `/v4/{id}` | The container's metadata |
| `/v4/{id}/task` | The task's metadata, including every container |
| `/v4/{id}/taskWithTags` | The task's metadata with its tags and its container instance's (EC2 only) |
| `/v4/{id}/stats` | The container's Docker stats |
| `/v4/{id}/task/stats` | The Docker stats of every container in the task, keyed by Docker id |
| `/v3/{id}`, `/v3/{id}/task`, `/v3/{id}/taskWithTags`, `/v3/{id}/stats`, `/v3/{id}/task/stats` | The same documents in version 3's shape |

A version 3 document is the version 4 one without the members version 4 added: `LaunchType`,
`ServiceName`, `VPCID` and `EphemeralStorageMetrics` on the task; `ContainerARN`, `LogDriver`,
`LogOptions` and `Snapshotter` on a container; everything in a network but `NetworkMode` and its
addresses; and the stats' `network_rate_stats`. Clients that still read version 3, such as the
aws-for-fluent-bit `cloudwatch` output, take `Cluster` and `TaskARN` from `/task`.

The `{id}` is minted per container at launch, as the ECS agent mints it. The task document carries
`Cluster`, `TaskARN`, `Family`, `Revision`, the statuses, `Limits` (CPU in vCPUs), the pull
timestamps, `AvailabilityZone`, `LaunchType`, `ServiceName` for a service's task, `VPCID` for an
EC2 task, and, for Fargate, `ClockDrift` and `EphemeralStorageMetrics`. Floci has no clock drift to
report and does not meter the disk, so those two report a synchronized clock and zero usage.

Every task container carries the Docker labels the ECS agent sets: `com.amazonaws.ecs.task-arn`,
`com.amazonaws.ecs.container-name`, `com.amazonaws.ecs.task-definition-family`,
`com.amazonaws.ecs.task-definition-version` (the revision) and `com.amazonaws.ecs.cluster`, so
`docker ps --filter label=com.amazonaws.ecs.task-arn=<task ARN>` finds a task's containers as on an
ECS host. As on ECS they override the same keys in the definition's `dockerLabels`. Labels that begin
with `io.floci.` are Floci's own: those in `dockerLabels` are stored and returned, but not put on the
container. The cluster label is the cluster ARN (the agent writes its configured
`ECS_CLUSTER`, a name or an ARN). A container's metadata reports the same labels under `Labels`.

An `awsvpc` container's `Networks` object describes the task ENI and the subnet it sits in:
`NetworkMode`, `IPv4Addresses`, `AttachmentIndex`, `MACAddress`, `PrivateDNSName`,
`IPv4SubnetCIDRBlock`, `SubnetGatewayIpv4Address`, `DomainNameServers` and `DomainNameSearchList`.
A local ENI has no DHCP option set behind it, so the gateway is derived as the first address of the
subnet's CIDR, the resolver as the third address of the VPC's, and the search domain from the
region, the way a real VPC assigns them.

The stats paths read the Docker daemon when the request arrives, so they return the same
[ContainerStats](https://docs.docker.com/engine/api/v1.30/#operation/ContainerStats) document AWS
returns, plus the `network_rate_stats` the ECS agent adds. Docker reports cumulative counters only,
so the rates are taken across two consecutive samples: as on Fargate, that means a container has to
have run for about a second before its stats are there. A container Floci has no running Docker
container for reports an empty document instead, and one sampled only once reports its stats
without `network_rate_stats`: the path exists for every container in the task, whether or not the
daemon can measure it.

`/v4/{id}/task/stats` samples the task's containers in one pass, with every stream open at once,
rather than one after another. A sidecar polls that path for network metrics, so the response costs
about the single collection tick one container costs however many containers the task has.

`taskWithTags` is the container agent's path, so it answers for an EC2 task and 404s for a Fargate
one, as on AWS. A container's `CreatedAt`, `StartedAt` and `FinishedAt` are Docker's own for that
container, read when it starts and again when it stops; a task that never reached a daemon, which
means `mock: true` or one restored from storage, reports the task's timestamps instead.

[Version 2](https://docs.aws.amazon.com/AmazonECS/latest/developerguide/task-metadata-endpoint-v2.html), which AWS no
longer maintains, is served at `169.254.170.2` alone, to an `awsvpc` task that gets role credentials. Its paths name no
container: the address the request comes from tells the task, so `curl http://169.254.170.2/v2/metadata` works in every
container of the task.

| Path | Returns |
|---|---|
| `/v2/metadata` | The task's metadata, including every container |
| `/v2/metadata/{docker id}` | A container's metadata |
| `/v2/metadata/taskWithTags`, `/v2/metadataWithTags` | The task's metadata with its tags and its container instance's (EC2 only) |
| `/v2/stats` | The Docker stats of every container in the task, keyed by Docker id |
| `/v2/stats/{docker id}` | A container's Docker stats |

The documents are version 3's. A request from an address of no such task, or for a container of another task, gets the
ECS agent's 400. Version 2 needs a Docker that shows Floci the proxy's own address: Docker Desktop does for a Floci that
runs in a container on the tasks' network, but not for one that runs on the host. There a request for version 2 gets no
answer.

#### ECS Exec

`ExecuteCommand` opens a real shell in a task's container. The session must be `interactive`, which
is the only mode ECS supports. The task must belong to the cluster the request names, must be
`RUNNING`, must have been run with
`enableExecuteCommand`, and must have a container behind it, which means Docker mode:
a mock-mode task reports the `ExecuteCommandAgent` as running but has no runtime to exec into, and
`ExecuteCommand` answers `TargetNotConnectedException`.

The response carries a `session` with a `streamUrl` pointing at Floci's own data channel and a
single-use `tokenValue`, so the AWS CLI works as documented. The channel URL uses the incoming
HTTP request's hostname, port and application base path instead of Floci's configured internal
hostname. HTTP endpoints produce `ws://` URLs and HTTPS endpoints produce `wss://` URLs. Calls
made inside Floci without an HTTP request retain the configured base URL. Reverse proxies must
expose the data channel under the same endpoint and configure trusted forwarding on the server
if they terminate TLS or rewrite the application base path:

```bash
aws ecs execute-command --cluster my-cluster --task <task-arn> \
  --container app --interactive --command "/bin/sh" \
  --endpoint-url $AWS_ENDPOINT_URL
```

Floci plays the SSM agent's half of the Session Manager protocol on that channel (the binary
`AgentMessage` framing, the handshake, sequenced acknowledgements and terminal resizes) and bridges
it to a `docker exec` in the container. Output is forwarded as bytes, including leading control
bytes and invalid UTF-8, without interpreting the process's PTY output as Docker multiplexed headers.
Deliberate limits:

- The session runs as root (uid 0) whatever the container definition's `user`, as the real ECS Exec
  agent does.
- The command runs through `/bin/sh -c`, so an image without a shell cannot be exec'd into.
- Sessions are in memory, single use, and expire after five minutes if nobody connects.
- `ExecuteCommand` logging (the `executeCommandConfiguration` on a cluster, which sends session
  transcripts to S3 or CloudWatch) is not implemented.

### Services

| Operation | Description |
|---|---|
| `CreateService` | Create a long-running service |
| `UpdateService` | Update desired count, task definition, or deployment config |
| `DeleteService` | Delete a service (supports `force`) |
| `DescribeServices` | Describe one or more services (includes `deployments`, see below) |
| `ListServices` | List service ARNs in a cluster |
| `ListServicesByNamespace` | List the Region's services whose Service Connect configuration joined a Cloud Map namespace, given by name or ARN (a service with no namespace of its own joins its cluster's default); pages with `maxResults` and `nextToken` |

`ListServices` filters on `launchType` and `schedulingStrategy` as well as `cluster`, and pages
with `maxResults` and `nextToken`. Like `ListServicesByNamespace`, and unlike every other ECS
listing, which pages a hundred at a time, a request that names no `maxResults` gets ten ARNs and
a `nextToken`. A service joins the namespace its Service Connect configuration names, or its
cluster's default when it names none, at the time the configuration is set: a later change to the
cluster default does not move it.

Each `services[]` entry of a Service Connect configuration is an endpoint, and Floci creates a
Cloud Map service for it in the namespace the service joined, named its `discoveryName` or,
without one, its `portName`, as AWS does. A client configuration, with no entries, gets one Cloud
Map service for the client, `aws-ecs-sc.client.<UUID>.<service name>`, as on AWS; Floci derives the
UUID from the service's ARN, since how AWS derives its own isn't documented. Each Cloud Map service
is of type `HTTP`, with no DNS records, since Service Connect does not use Route 53, is described as
`Managed by <ECS service ARN>` and is tagged `AmazonECSManaged=true`, as ECS creates them. The
deployments of `DescribeServices` report them as `serviceConnectResources` (`discoveryName`, and the
Cloud Map service's ARN as `discoveryArn`). An `UpdateService` keeps the Cloud Map service of an
endpoint it keeps, creates the new ones and deletes the ones it drops, and `DeleteService` deletes
them all, so the namespace can be deleted afterwards; AWS deletes them within a minute or so, Floci
in the call. A deployment rollback brings them in line with the configuration it restores, or, when
another service took one of its discovery names meanwhile, leaves the service without endpoints.

A discovery name is up to 64 lowercase letters, numbers, underscores and hyphens, not beginning with
a hyphen, and unique in its namespace, compared as Cloud Map compares names (without case in a DNS
namespace). `CreateService` refuses a configuration that breaks this with `ClientException`, and
`UpdateService` with `InvalidParameterException`, each with ECS's message, and the request then
changes nothing: a name outside the rule; a name the configuration gives twice ("The following
discoveryNames are defined more than once: [...]"); a name another ECS service's endpoint holds ("SC
service is already used by" the namespace's ARN); or one a Cloud Map service created outside ECS
holds, refused with Cloud Map's "Service already exists.", which ECS passes on. The Cloud Map
services are created when `CreateService` or `UpdateService` sets the configuration, in the
namespace it joins then, so a configuration whose namespace Cloud Map does not hold at that point
gets none.

An endpoint's `clientAliases` are refused the same way, with ECS's messages and in its order (as
measured on AWS): an alias on port 0 ("Port 0 is an invalid value for
ServiceConnectClientAlias#port"); then a list of other than one alias ("clientAliases must have 1
element.", "2 clientAliases exceeds the max limit of 1"); then a `dnsName` that is not up to 127
lowercase letters, numbers, underscores, hyphens and periods in labels, beginning with no hyphen and
ending with no period ("The DNS name that you provided is invalid. [...]"). An empty `dnsName` is
ECS's default name. A port above 65535 is not refused, as ECS answers it with a `ServerException`
rather than a validation error. A configuration with `enabled` false is not checked, as on AWS.

A client alias's name and port pair is one service's in its namespace, the name compared as it
resolves (without case, and `<discoveryName>.<namespace name>` for an alias naming no `dnsName`), as
measured on AWS. A configuration giving a pair twice is refused ("The following dnsNames:
[<name>:<port>] have been declared more than once."), and so is a pair another service of the
namespace resolves ("ClientAlias <name>:<port> is already used by service with discovery name <its
discoveryName> in namespace <namespace ARN>"), after the discovery name checks, with the same error
codes. The same name on another port, or another name on the same port, is taken. A service whose
status is `INACTIVE`, or an endpoint without its Cloud Map service (as a rollback that could not take
its names leaves it), holds no pair. A pair that configurations stored before this check share
resolves to the service whose ARN sorts first, which may keep it.

A service whose configuration has `enabled` false holds no pair here. AWS still refused a pair right
after its holder set `enabled` to false, and how long it keeps refusing it then has not been
measured, so a pair given up this way can be free here while AWS still refuses it.

In Docker mode each running task of the service is an instance of the Cloud Map service of each of
its endpoints, registered when the task starts and deregistered when it stops, as ECS registers its
tasks. The instance has the task's id and ECS's attributes (as measured on AWS):
`AWS_INSTANCE_IPV4`, `AWS_INSTANCE_PORT`, `AvailabilityZone`, `AvailabilityZoneId`, and
`DeploymentId`, the ARN of the task set of the deployment that started the task
(`task-set/<cluster>/<service>/<deployment id>`). The port is the `containerPort` of the port mapping
the endpoint's `portName` names, where on AWS the task's Service Connect proxy listens; Floci runs
no proxy on the serving side, so the application answers there itself. The address is chosen as for
`serviceRegistries`: an awsvpc task's container address, and for a bridge-mode task its host and the
host port the `containerPort` is published on, or, when Floci itself runs in Docker and reaches the
task on its network, the container's address and the `containerPort` (for `serviceRegistries` too). `DiscoverInstances` finds them. A client
configuration's Cloud Map service gets no instances, as on AWS. An `UpdateService` or a rollback
that changes the endpoints or the service registries registers the running tasks again, in the
ones then in place: each instance is registered anew before the task leaves a Cloud Map service it
no longer belongs in, so an unchanged one keeps it throughout. A rollback registers only the restored
deployment's tasks again, not those of the failed deployment still draining. Deleting an endpoint's Cloud Map service, by `UpdateService`, a rollback or
`DeleteService`, first deregisters the instances ECS registered for its tasks, since AWS deletes it
while the tasks still run.

In Docker mode a task of a service with Service Connect also resolves the `clientAliases` of its
namespace, as ECS's Service Connect proxy makes it. Every `clientAliases` entry of every endpoint in
the namespace, the task's own service's included, is a name in the task's hosts file: its `dnsName`,
or `<discoveryName>.<namespace name>` when it gives none, as ECS defaults it. Each name is at a
loopback address of its own in 127.255.0.0/16, so two aliases on the same port stay apart; names are
compared case-insensitively, as DNS compares them. A proxy in the task answers each address and the
alias's `port`, and hands each connection to one of the endpoint's instances, picked at random, at
its `AWS_INSTANCE_IPV4` and `AWS_INSTANCE_PORT`. The proxy listens on ports of its own on those
addresses, from 61000 up (above Linux's ephemeral port range; from 15000 up once a task maps
those) and neither a port the task's port mappings use (`containerPortRange` included) nor an alias
port, and a `nat` rule in the task's namespace sends the alias ports there, so an application of the
task still listens on its alias's port on every address. A task starts its containers once every
listener answers, and fails to start when one doesn't. Floci
points the proxies of the running tasks at an endpoint's instances again whenever ECS registers or
deregisters one, so a connection goes to a task running at that moment. An endpoint with no
instance, or whose Cloud Map service is gone, closes the connection.

For this an `awsvpc` task of a service with Service Connect always shares one network namespace,
as on Fargate, whatever [`shared-task-network`](#same-task-localhost-for-awsvpc-tasks) says. Its
helper runs the proxy with `socat`, so no Envoy image is pulled.

A `bridge` task of a service with Service Connect gets the aliases too, as ECS runs Service Connect
in bridge tasks on EC2, where it gives the Service Connect container a namespace of its own and each
container another. Floci starts the task's proxy in a helper of its own on the task's Docker network
before any container starts, listening on the helper's address there. Each container keeps its own
namespace, with the aliases in its hosts file at addresses in 240.255.0.0/16 (a container's own
namespace can't send loopback traffic to another, so the reserved 240.0.0.0/4 takes the place of
127.255.0.0/16), and once it starts a `nat` rule in its namespace sends each alias address and port
to the proxy's listener. The proxy serves only the task's own containers: each container's address
on the task's network is added to the proxy's list before its rule, and a connection from any other
address is closed. A container's address stays listed until its task stops, even if that container
exits first. A `host` mode task gets no proxy and resolves no alias. Limits:

- Endpoints of `bridge` or `host` mode services are not routed when Floci registered their tasks on
  the Docker host's loopback (`127.0.0.1`, when Floci runs natively): those instances are left out
  of the proxies' targets.
- Where the `nat` rule can't be added, as on a rootless engine or a kernel without
  `nft_chain_nat`, Floci logs a warning, deletes any rule whose outcome it doesn't know, and the
  proxy listens on the alias ports themselves. An
  application of the task listening on every address on its own alias's port then fails to bind
  it; listening on the task's address works.
- A task resolves the aliases of the endpoints its namespace has when it starts. A task started
  before another service's endpoint existed doesn't resolve that endpoint's alias until it is
  replaced.
- A `host` mode task gets no proxy and resolves no alias, and neither does a `RunTask` task.
- A `bridge` task's container gets its `nat` rule just after it starts, as its namespace exists only
  then: a connection it makes to an alias before that goes nowhere. Where the rule can't be added,
  as on a rootless engine or a kernel without `nft_chain_nat`, Floci logs a warning and that
  container's aliases go nowhere; the task runs on.
- Floci follows only the instances ECS registers. An instance registered by `RegisterInstance` in an
  endpoint's Cloud Map service reaches the proxies at the next registration ECS makes there.
- The proxy only forwards TCP: no health-based balancing, outlier detection, retries, timeouts,
  TLS (`tls`), `ingressPortOverride` or Service Connect metrics and logs.

With persistent storage, services and their task sets survive a restart but their tasks do not: task
state is held in memory. The service scheduler starts at boot, so within a few seconds of startup every
persisted service is brought back to its `desiredCount`, re-registering load balancer targets
and Cloud Map instances as its tasks start, without waiting for an ECS request.

Before shared container teardown, Floci pauses ECS reconciliation and waits for its current
pass to finish. It also interrupts and waits for background task launches before other services
retire their credentials or networking. A state reset starts fresh executors after the old tasks
have been drained.

#### Service deployments

An `ACTIVE` service reports one `PRIMARY` entry in `services[].deployments`, the most
recent deployment, synthesized from the service's current state. While tasks of an earlier
deployment have not all stopped, that one follows as `ACTIVE`, with its own task definition
and counts. AWS's `ServicesStable` waiter wants a single deployment, so
`aws ecs wait services-stable`, the SDK waiters, and Terraform's `aws_ecs_service` go on
until the new tasks have taken over. A deleted (`INACTIVE`) service reports an empty list.

`rolloutState` of the `PRIMARY` one is `COMPLETED` once the service has reached a steady
state, and `IN_PROGRESS` before that: `desiredCount` of its tasks run, no task of an earlier
deployment is left, and behind a load balancer their targets are `healthy`. The steady-state
event, `SUCCESSFUL` in `DescribeServiceDeployments` and `SERVICE_DEPLOYMENT_COMPLETED` follow
the same rule. Floci looks at each new task of a service again after 100 ms, so one whose
process ends at once completes no deployment. The deployment `id` is derived from the service ARN and its
task definition, so it is stable across calls and across restarts, and rolls over when
the task definition changes. `createdAt` tracks the deployment rather than the service:
it is the service's creation time until a task-definition change starts a new
deployment, and moves with it thereafter.

Known differences from AWS:

- A CloudFormation stack goes on once a service's tasks run. AWS also waits until their load
  balancer targets are `healthy`.
- The running tasks are rolled onto a changed task definition all at once: replacements on the
  new revision normally start first, then the stale tasks are drained, one reconciler tick apart.
  A Docker-backed `REPLICA` service with an explicit `minimumHealthyPercent: 0` stops
  stale tasks first when their fixed published ports conflict with the replacement's ports.
  See [stable-port replacement](#stable-port-replacement) below.
- `deployments` is reported for every service. AWS omits it for services that use the
  `CODE_DEPLOY` or `EXTERNAL` deployment controller; Floci answers an empty list for a `CODE_DEPLOY`
  service and for an `EXTERNAL` one without a task definition, and one deployment for an `EXTERNAL`
  service with one.
  `deploymentController`, `schedulingStrategy` and `availabilityZoneRebalancing` are kept and
  reported; `CreateService` without them stores `ECS`, `REPLICA` and `ENABLED`, as AWS does.
- `DAEMON` scheduling runs exactly one task per `ACTIVE` container instance and derives
  `desiredCount` from that count, so a `desiredCount` in the request has no effect; it is rejected
  for the Fargate launch type and for the `CODE_DEPLOY` / `EXTERNAL` controllers, as on AWS.
  Placement constraints are not evaluated. In a stack, `SchedulingStrategy` of
  `AWS::ECS::Service` selects it, and changing it replaces the service: one with a `ServiceName`
  needs a new name in the same update.
- `forceNewDeployment` (with an unchanged task definition) mints a new deployment `id`
  and rolls the running tasks: a replacement on the new deployment normally starts first, then
  the task from the previous deployment is drained one reconciler tick later.
- A task of a service with `loadBalancers` that runs on a container instance is registered in a
  target group of target type `instance` as ECS registers it on AWS: the container instance's
  `ec2InstanceId` on the container's host port. The load balancer and its health checks reach
  that instance port at the task's container. When another task on the same instance already holds
  the host port, as when Floci runs in Docker and publishes no host ports so the tasks share a
  container port, the target gets a port from the ECS agent's dynamic range (32768 to 60999)
  instead, and `networkBindings` keeps reporting the published port. The container's other
  published host ports are taken on the instance too where free, so a target group health check on
  one of them reaches the container. The task holds these ports until it is `STOPPED`, through its
  deregistration delay, so a replacement on the same instance gets other ones. An `ip` target
  group, or a task with no container instance, gets the container's own address.
- A rolling deployment of a service with `loadBalancers` stops a stale task only once every
  replacement's targets report `healthy`. A replacement that never turns healthy holds the
  deployment.
- A stale or scaled-in task of a service with `loadBalancers` stays `DEACTIVATING`, its
  containers still running, for the longest `deregistration_delay.timeout_seconds` of its target
  groups (300 seconds by default), then turns `STOPPING` on the next reconciler tick. A `StopTask`
  call does not wait. Meanwhile its targets report `draining`, and each leaves its target group when
  that group's delay runs out; [Elastic Load Balancing](elb.md#behavior-notes) says what the load
  balancer closes then.
- `updatedAt` starts at `createdAt` and advances when the deployment status changes.
- `deploymentConfiguration` is stored and reported as given. The deployment circuit breaker
  counts tasks that fail to start and moves a deployment through `STOP_REQUESTED` to `STOPPED`,
  or, with rollback enabled, through `ROLLBACK_IN_PROGRESS` to `ROLLBACK_SUCCESSFUL` or
  `ROLLBACK_FAILED`. A rollback restores the most recent successful service revision while
  retaining the service's current `desiredCount`. `DescribeServiceDeployments` reports the
  rollback target and reason under `rollback`, and configured and triggered alarm names under
  `alarms`. Enabled
  CloudWatch deployment alarms are also checked during reconciliation and fail the deployment
  when any configured alarm is in `ALARM`. Floci stops monitoring alarms when tasks converge;
  AWS continues monitoring through the deployment bake time. A task of a service with `loadBalancers` is
  stopped when one of its load balancer targets has failed its health checks for as long as the target group
  asks, `UnhealthyThresholdCount` times `HealthCheckIntervalSeconds`, and `healthCheckGracePeriodSeconds` has
  passed since the task started. The reconciler then starts its replacement, as AWS's scheduler does. During
  the grace period, and while a target is `initial`, `draining` or `unused`, the task is left alone. Faster
  local probes ([`FLOCI_SERVICES_ELBV2_MAX_HEALTH_CHECK_INTERVAL_MILLIS`](elb.md)) do not shorten that time, so
  they never replace a task that is only slow to start. On a host where containers start much more slowly than
  on AWS, `FLOCI_SERVICES_ECS_MIN_HEALTH_CHECK_GRACE_PERIOD_SECONDS` gives every service at least that grace
  period. This runs in Docker mode only,
  where the target groups run their health checks. `serviceRegistries` and placement constraints and
  strategies are stored and reported but are not enforced; task placement does not evaluate constraints.
- `StopServiceDeployment` is not implemented.

#### ECS EventBridge events

Floci publishes AWS-shaped lifecycle events to the **default** EventBridge bus
(`source: aws.ecs`). Rules matching `aws.ecs` fire from ECS activity, in both docker
and mock mode.

| `detail-type` | When | Key `detail` fields |
|---|---|---|
| `ECS Task State Change` | a task starts or stops | `lastStatus`, `desiredStatus`, `taskDefinitionArn`, `group`, `startedBy`, `stoppedReason`, `containers[].exitCode` |
| `ECS Deployment State Change` | a service deployment starts, fails, rolls back, or reaches steady state | `eventType` (`ERROR` on failure, otherwise `INFO`), `eventName`, `deploymentId` |

`eventName` is one of `SERVICE_DEPLOYMENT_STARTED`, `SERVICE_DEPLOYMENT_IN_PROGRESS`,
`SERVICE_DEPLOYMENT_COMPLETED`, `SERVICE_DEPLOYMENT_FAILED`.

Known differences from AWS:

- The task phase ladder is **synthesized**. Floci's task model only occupies
  `PENDING`, `RUNNING` and `STOPPED`, but a start emits
  `PROVISIONING -> PENDING -> ACTIVATING -> RUNNING` and a stop emits
  `DEACTIVATING -> STOPPING -> DEPROVISIONING -> STOPPED`, one `ECS Task State Change`
  per phase, so rules that filter on `detail.lastStatus` behave as on AWS.
- `SERVICE_DEPLOYMENT_FAILED` is not emitted.
- `SubmitTaskStateChange` / `SubmitContainerStateChange` remain ACK-only; Floci drives
  the task lifecycle itself rather than via agent submissions.

#### Service utilization metrics

Each service with a running task publishes `CPUUtilization` and `MemoryUtilization` to `AWS/ECS` once a minute, in
percent, with the dimensions `ClusterName` and `ServiceName`. A sample is one task: how much of what its task definition
reserves its containers use. So `Average` is the use of the service, and `Minimum` and `Maximum` are those of its least and
its most busy task.

- The reservation is the task's `cpu` and `memory`, and without those the sum of its containers'. A container's
  `memoryReservation` counts before its `memory`.
- The CPU is what the containers used since the minute before, so a new task has a sample from its second minute on. With a
  `cpu` for the whole task it ends at 100. A task that reserves no CPU has none.
- A target tracking or step scaling policy on these metrics changes the service's number of tasks, as on AWS. See
  [Application Auto Scaling](applicationautoscaling.md).
- `FLOCI_SERVICES_ECS_CLOUDWATCH_METRICS_ENABLED=false` switches them off. In mock mode there is nothing to measure. The
  metrics of whole clusters (`ClusterName` alone) are not published.

#### Container Insights metrics

A service on a cluster whose own `containerInsights` setting is `enabled` or `enhanced`, set
through `CreateCluster`, `UpdateCluster`, `UpdateClusterSettings` or CloudFormation
`ClusterSettings`, publishes its task counts to CloudWatch, one sample a minute, in both docker
and mock mode.

| Namespace | Metrics | Dimensions | Unit |
|---|---|---|---|
| `ECS/ContainerInsights` | `RunningTaskCount`, `PendingTaskCount`, `DesiredTaskCount` | `ClusterName`, `ServiceName` | `Count` |

As on AWS, nothing is published while the service has no `RUNNING` task, so an alarm on
`RunningTaskCount` sees missing data rather than a zero: set `TreatMissingData` to `breaching`
to alarm on a stopped service.

A cluster that `CreateCluster` or CloudFormation creates without the setting takes the account's
default, which `PutAccountSettingDefault` sets.

The cluster's log group `/aws/ecs/containerinsights/<cluster>/performance` exists as soon as the
setting is on, with a retention of one day, so a stack can make metric filters and subscriptions
for it. It stays empty, and it stays when the setting is turned off or the cluster is deleted.

Known differences from AWS:

- Only these three service task counts are published. CPU, memory, network and storage metrics,
  the cluster and task dimension sets, and the performance log events are not.
- A new cluster takes the account's default, but not a value that `PutAccountSetting` set for one
  user or role. The `default` cluster takes it only when `CreateCluster` creates it.
- A stack update that removes `ClusterSettings` leaves the cluster's settings in place: declare
  `containerInsights` as `disabled` to stop the metrics.

#### Service discovery

A service that declares `serviceRegistries` has each of its running tasks registered as a
Cloud Map instance of the named service, and deregistered when the task stops. The instance
carries `AWS_INSTANCE_IPV4` and `AWS_INSTANCE_PORT`, chosen by network mode:

| Network mode | `AWS_INSTANCE_IPV4` | `AWS_INSTANCE_PORT` |
|---|---|---|
| `awsvpc` | the address the task's container holds on the Docker network it was created on, or the namespace helper's for a task whose containers share one | the entry's `containerPort` |
| `bridge` or `host` | the address Floci reaches the container at: `127.0.0.1` when Floci runs natively, the container's Docker network address when Floci runs in Docker | the host port the entry's `containerPort` was published on, or the `containerPort` when it has no binding |

An explicit `port` on the registry entry is registered as-is in every mode, as on AWS. The
instance also carries the metadata attributes AWS records: `AVAILABILITY_ZONE`, `REGION`, `ECS_SERVICE_NAME`, `ECS_CLUSTER_NAME` and
`ECS_TASK_DEFINITION_FAMILY`. The task id is the instance id, as on AWS, so a replacement
task supersedes its predecessor.

Combined with [Cloud Map answering DNS](cloudmap.md#dns-resolution) for its namespaces, that
is what makes `<cloud-map-service>.<namespace>` resolve to a running task from another
container. Registration is best effort: a registry entry Floci cannot place is logged and
skipped rather than failing the task. `UpdateService` moves running task registrations to
replacement registries; stopping a task removes the registrations it actually created.

Known differences from AWS:

- AWS supports only `SRV` records for a `bridge` or `host` network mode task, since the
  reachable port is the published host port rather than the container port. Floci serves
  only A records, so such a task registers its address and its published host port and
  resolves by address; the port is readable through `DiscoverInstances` rather than DNS.
- An awsvpc task registers its container's Docker network address, not its ENI address. On
  AWS the two are the same interface. In Floci the ENI address is held only on the VPC's
  Docker network, when VPC networks are enabled, so it is not one a peer outside that network
  can connect to. The
  registrar falls back to the ENI address only when it cannot read an address from a running
  container. Because the address is the container's own, the port is its `containerPort`, not
  any host port Floci also published it on.
- `EC2_INSTANCE_ID` is not recorded. Every Floci task runs as a container rather than on a
  registered EC2 host, which is the Fargate case on AWS, where the attribute is also absent.
- An instance's health status never moves. AWS registers a task `UNHEALTHY` and promotes it to
  `HEALTHY` once the container health check passes, for a service discovery service that
  declares `HealthCheckCustomConfig`. Floci feeds no container health into Cloud Map, so a task
  registers `HEALTHY`, which is Cloud Map's own default for a `RegisterInstance` that names no
  `AWS_INIT_HEALTH_STATUS`, and stays there until it is deregistered.

#### Restarts

Before shared container teardown, Floci pauses ECS reconciliation and waits for its current
pass to finish. Replacement tasks cannot start while another service retires their credentials
or networking. A state reset starts a fresh reconciler after the old tasks have been drained.

Task state is memory-only, so a restarted Floci knows no task and the service scheduler starts
new ones to reach each service's desired count. Floci therefore clears what the previous run's
tasks left behind before it starts their replacements, so a service is never served by a task
nothing manages:

- In Docker mode, every ECS container a previous run of this Floci left on the daemon is
  removed. A graceful shutdown already stops them; this covers a run that ended without one
  (SIGKILL, OOM, a stop timeout that expired mid-drain). Containers are recognised by the
  `io.floci.owner` label (the resource namespace and API port) or, after a
  [change of the API port](../configuration/docker.md#changing-the-api-port), by `io.floci.state`, so the containers of another
  Floci sharing the daemon stay, and are told apart from the current run's by a per-process
  `io.floci.ecs.run` label rather than by creation time. Both are also written under their legacy
  names, `floci_owner_port` and `floci.ecs-run`, which are still read for containers an earlier
  version created (see [Internal Labels](../configuration/docker.md#internal-labels)). Containers created by a Floci version without that label are
  not recognised and must be removed by hand once. If Docker cannot list or remove one, the
  ECS starts no task until it is gone, retrying the removal before each launch: a service's
  replacement on a reconciliation tick, or a `RunTask` or `StartTask` call, whose task then stops
  with a `TaskFailedToStart` reason naming the leftovers. Each distinct failure is logged as a
  warning once. Two Floci instances that share a daemon with the same API port and no
  `FLOCI_DOCKER_RESOURCE_NAMESPACE` carry the same owner label and would remove each other's task
  containers: give each its own namespace, or set
  `FLOCI_SERVICES_ECS_RECONCILE_CONTAINERS_ON_STARTUP=false` to skip this sweep, as EC2's
  `FLOCI_SERVICES_EC2_RECONCILE_CONTAINERS_ON_STARTUP` does for instance containers. It also
  skips the startup removal of task-role credentials proxies, which carry the same label.
  Registrations are still released either way, since each Floci releases only what its own
  persisted state recorded.
- Every load balancer target and Cloud Map instance a previous run's tasks registered is
  deregistered. Floci registers task containers by address, and Docker hands a dead container's
  address to the next container it starts, so a stale target would route to an unrelated
  container. ECS records each registration it makes in its persisted state and releases exactly
  those, so a target or instance registered through the ELBv2 or Cloud Map API, even into the
  same target group or Cloud Map service, stays. A registration is recorded before it is made,
  so one cut short by the process dying is still released. A target already in its group when a
  task starts is recorded as the task's own, since its address and port reach only that task, so
  it is deregistered when the task stops, as ECS does on AWS.
- Registrations no ECS task recorded, as those a Floci version without the record made, are
  removed once they would misroute: when a task starts, each registration that points at it and
  that no running task recorded is deregistered from the target groups and Cloud Map services an
  ECS service names, and a warning names it. Such an entry was left by a task that is gone, and
  would otherwise send another service's traffic to the new task. A target points at the task
  when it is at its container's address on the Docker network and on a port the container
  publishes. A Cloud Map instance points at it when it is at that container address, on any port
  since a DNS answer carries none, or at the task's ENI address in a namespace of the task's own
  VPC, as ENI addresses are unique only within a VPC. A loopback address, which every task
  published on the host shares, matches only on the task's host ports. Target groups and Cloud
  Map services no ECS service names are never touched.

#### Unknown services

A request names a service by its name or its full ARN, in the `cluster` it gives or in the `default` cluster when it
gives none, except for the task set operations, which require one. `UpdateService`, `DeleteService` and the task set
operations answer `ServiceNotFoundException` when no service of that cluster has exactly that name or ARN.

A service reference `DescribeServices` does not resolve is returned in `failures` with
`reason: MISSING` and the ARN the service would have had, rather than being dropped from
the response. `DescribeServices` therefore returns partial results instead of erroring, as
AWS does, and `aws ecs wait services-stable` on a nonexistent service fails immediately
instead of polling for its full timeout. A reference supplied as an ARN is echoed back
unchanged.

### Task Sets

| Operation | Description |
|---|---|
| `CreateTaskSet` | Create a task set inside a service |
| `UpdateTaskSet` | Update a task set's scale |
| `DeleteTaskSet` | Delete a task set |
| `DescribeTaskSets` | Describe task sets for a service |
| `UpdateServicePrimaryTaskSet` | Promote a task set to primary |

A task set can only be created in a service whose deployment controller is `EXTERNAL` or
`CODE_DEPLOY`; a rolling service runs its own deployments, and AWS refuses the call rather than
creating a task set nothing will place. A deleted service refuses one with
`ServiceNotActiveException`. `launchType` and `capacityProviderStrategy` are mutually
exclusive, and a request naming neither takes the cluster's `defaultCapacityProviderStrategy`,
falling back to `EC2`. `scale` accepts only the `PERCENT` unit.

A service with the `EXTERNAL` controller needs no `taskDefinition`, as each of its task sets names one. Such a service
reports none, has no deployments and no service revisions, starts no tasks of its own, and a stack doesn't wait for its
`DesiredCount`. `UpdateService` with a `taskDefinition` answers `InvalidParameterException` for it: a changed definition
[takes a new task set](https://docs.aws.amazon.com/AmazonECS/latest/APIReference/API_UpdateService.html). Floci still
takes an `EXTERNAL` service with a `taskDefinition`, which Amazon ECS refuses, and runs its tasks like those of a
rolling service.

The task set round-trips `networkConfiguration` (defaulting to the service's), `loadBalancers`,
`serviceRegistries`, `platformVersion` and `tags`, and reports `platformFamily`, `startedBy`
(`CODE_DEPLOY` for a task set Floci's CodeDeploy created, unset for an external one) and
`stabilityStatusAt`. `computedDesiredCount` is the service's `desiredCount` times the task set's
scale percentage, always rounded up: 3 desired at 50 percent is 2 tasks, not 1. `UpdateTaskSet`
recomputes it.

Creating a service with the `CODE_DEPLOY` controller creates an initial `PRIMARY` task set
at 100 percent scale. Its running and pending counts track the tasks launched by the service
scheduler. The set reaches `STEADY_STATE` when the running count matches its computed desired
count and no tasks are pending. `CreateService` and `DescribeServices` return the task set and an
empty `deployments` list for this controller.

Sets added through `CreateTaskSet` have simulated scheduling. Their running and pending counts
stay at zero, and they report `STEADY_STATE` so deployment tools can continue.

With persistent storage, task sets are kept over a restart of Floci. The primary one of a `CODE_DEPLOY` service runs
its tasks again once the service scheduler has started them. One that CodeDeploy had made for a deployment the
restart interrupted is deleted when that deployment [ends as failed](codedeploy.md), unless it was primary already.
A `CODE_DEPLOY` service stored by a version that did not keep task sets gets its primary one back.

`DeleteTaskSet` refuses a task set that has not been scaled down to zero unless `force` is set.
`DescribeTaskSets` returns tags only for `include: ["TAGS"]` and reports a reference naming no
task set of that service as a `MISSING` failure. A task set reference that resolves to nothing is
a `TaskSetNotFoundException`, and task sets are scoped to one cluster and service: another
service's task set is not visible through this one.

A stack makes one with [`AWS::ECS::TaskSet`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-ecs-taskset.html)
and names the primary one with [`AWS::ECS::PrimaryTaskSet`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-ecs-primarytaskset.html).
`Ref` returns `<cluster name>|<service name>|<Id>` and `<cluster name>|<service name>`. `Scale` and `Tags` update in
place, and a `Scale` the template drops stays. Deleting a task set doesn't wait for a scale of zero; deleting an
`AWS::ECS::PrimaryTaskSet` changes nothing, as its handler has no permission to. With
[IAM enforcement](cloudformation.md#permissions-for-a-stacks-resources) on, tagging one needs `ecs:TagResource` on the
task set.

### Container Instances

| Operation | Description |
|---|---|
| `RegisterContainerInstance` | Register a container instance with a cluster |
| `DeregisterContainerInstance` | Deregister a container instance |
| `DescribeContainerInstances` | Describe container instances |
| `ListContainerInstances` | List container instance ARNs |
| `UpdateContainerAgent` | Trigger agent update (stub) |
| `UpdateContainerInstancesState` | Drain or activate container instances |

`RegisterContainerInstance` keeps what the agent sent: `totalResources` comes back as both
`registeredResources` and `remainingResources`, and `versionInfo`, `attributes`, `tags` and a
re-registered `containerInstanceArn` all round-trip. The agent version is reported inside
`versionInfo`, which is where the `ContainerInstance` shape puts it, not as a top-level
`agentVersion`. An instance also reports `registeredAt` and a `version` counter that each state
change increments.

An [EC2 instance](#ec2-instances-as-container-instances) can register by itself. For one registered by hand,
the container instance's `ec2InstanceId` is the `instanceId` of the `instanceIdentityDocument` the
agent registers with, so it names the EC2 instance the agent runs on, as on AWS. A registration
without a document gets a generated `i-floci-...` id, which is no EC2 instance.

A document needs its `instanceIdentityDocumentSignature`, because the tasks on the container instance get the metadata
of that EC2 instance, with the credentials of its instance identity role, and its instance profile pulls their images.
The instance reads both from its [metadata service](ec2.md#instance-metadata-service-imds):

```bash
IMDS=http://169.254.169.254/latest
TOKEN=$(curl -s -X PUT "$IMDS/api/token" -H 'X-aws-ec2-metadata-token-ttl-seconds: 60')
DOCUMENT=$(curl -s -H "X-aws-ec2-metadata-token: $TOKEN" "$IMDS/dynamic/instance-identity/document")
SIGNATURE=$(curl -s -H "X-aws-ec2-metadata-token: $TOKEN" "$IMDS/dynamic/instance-identity/signature")
aws ecs register-container-instance --cluster my-cluster --instance-identity-document "$DOCUMENT" \
  --instance-identity-document-signature "$SIGNATURE"
```

A signature that is missing or not that of the document fails with `InvalidParameterException`. A signed document of
another account or Region, or of an instance that is terminated, fails with `ClientException`. Both hold with IAM
enforcement off, too. The key that signs is new after a restart of Floci, so read both again then. With
`floci.services.ec2.mock` no instance has a metadata service, so only a registration without a document works.

The emulator-specific `floci.iam-instance-profile` registration attribute names the
EC2 instance profile used by the container instance's IMDS. It must be an IAM
instance-profile ARN in the registering account and the request region's partition,
with an empty ARN region, and the profile must exist in IAM when the instance registers;
IMDS checks that again when serving credentials. With IAM enforcement on, the caller
needs `iam:PassRole` for `ec2.amazonaws.com` on the profile's role, as for an EC2
launch with the profile.

`DeregisterContainerInstance` leaves the instance in the cluster as `INACTIVE` rather than
dropping it, so a later `DescribeContainerInstances` still answers for it, as on AWS. A cluster's
`registeredContainerInstancesCount` counts only the `ACTIVE` and `DRAINING` instances.

`ListContainerInstances` defaults to every instance other than the `INACTIVE` ones, validates
`status` against the five documented values, and pages with `maxResults` (1 to 100) and
`nextToken`. Its `filter` supports a single `runningTasksCount` numeric comparison with
`==`, `!=`, `>`, `>=`, `<`, `<=` or their named equivalents. Other cluster query subjects
and compound expressions are not implemented and return `InvalidParameterException`. The
running count in list filtering and `DescribeContainerInstances` includes tasks whose desired
status is `RUNNING`, even while their last status is `PENDING`.

`UpdateContainerInstancesState` sets only `ACTIVE` or `DRAINING`, takes at most 10 instances per
call, and refuses to drain an instance that is not `ACTIVE` first. It and
`DescribeContainerInstances` report an instance the cluster does not have as a `MISSING` failure
rather than dropping it.

`DescribeContainerInstances` withholds two members until the request asks for them, and rejects an
`include` value that is neither: `TAGS` for the instance's tags, and `CONTAINER_INSTANCE_HEALTH`
for its `healthStatus`. Floci runs no agent health checks of its own, so the one check it reports
is `AGENT_CONNECTIVITY`, taken from the registration state the instance already tracks, and
`overallStatus` follows it.

### EC2 instances as container instances

An EC2 instance joins a cluster by itself when its user data gives the ECS agent a cluster, as on AWS:

```bash
#!/bin/bash
echo ECS_CLUSTER=my-cluster >> /etc/ecs/ecs.config
```

No agent runs in the instance. Floci reads the `ECS_` variables from the text of the user data, in a shell script or a
cloud config, from `echo`, a here-document or `write_files`. It registers the instance once its user data has run, as the
agent does, so tasks find what the scripts set up:

- `ECS_CLUSTER` is a cluster of the instance's own account and Region, by name or ARN. An instance whose cluster does
  not exist yet joins it when it does. An instance without the variable stays out of ECS, also where AWS would put it
  into the cluster `default`. A name that only a shell variable gives is not known.
- The agent acts with the role of the instance profile. With IAM enforcement on, that role needs
  `ecs:RegisterContainerInstance` on the cluster. Until it has it, the instance does not join and the log says why.
- `ECS_INSTANCE_ATTRIBUTES` adds attributes to `ecs.ami-id`, `ecs.availability-zone`, `ecs.cpu-architecture`,
  `ecs.instance-type`, `ecs.os-type`, `ecs.subnet-id` and `ecs.vpc-id`. It cannot set `floci.iam-instance-profile`,
  as the instance has a profile of its own. The other variables have no effect.
- The registered CPU and memory are those of the instance type.
- `/etc/ecs/ecs.config` exists in the instance before its scripts run. Floci does not run a cloud config, so it writes
  the variables into the file itself.

Tasks get the instance profile of the instance they are placed on. While the instance is stopped, `agentConnected` is
false and no task is placed on it. Its tasks stop with it, also for a reboot: `Host EC2 (instance i-...) stopped.`, or
`terminated.`, which also makes the container instance `INACTIVE`.

On an instance that joined by itself and runs in a container (`floci.services.ec2.mock` is false) a task uses the
instance. An instance registered by hand does not lend its tasks its network or its directories: they get a network of
their own, and their host volumes are directories of the Docker host, see [Host volume safety](#host-volume-safety).

- **Network mode `host`:** the containers run in the network namespace of the instance. They listen on its addresses,
  its security groups apply, and a target group of type `instance` reaches them like any process of the instance. The
  instance's metadata answers at `169.254.169.254`, and the credentials of the task role at `169.254.170.2`, which leads
  to where the instance reaches Floci (a name is looked up by Floci, not with the instance's hosts file). Two tasks
  cannot listen on one port, so a task is placed on an instance where its ports are free. If there is none, it starts all
  the same and cannot listen, where AWS would not place it. The containers use the resolver and hosts file of the
  instance, so `extraHosts` has no effect. While security groups are enforced, a privileged container is refused, see
  [Host volume safety](#host-volume-safety).
- **Host volumes:** `volumes[].host.sourcePath` names a directory of the instance. Floci copies it into a Docker volume
  when the first task mounts it, and all tasks of the instance share that volume until the instance is terminated or
  Floci stops. The instance does not see what the tasks write there, and they do not see what the instance changes after
  the copy. A directory that the instance does not have is empty. A task that mounts a file, `/proc`, `/sys` or `/dev`
  does not start. Nothing of the Docker host is mounted in their place, with one exception: a path in a directory that
  `FLOCI_SERVICES_ECS_HOST_VOLUME_ROOTS` approves is the Docker host's, a single file too.
  `FLOCI_SERVICES_ECS_ALLOW_UNSAFE_HOST_VOLUMES` opens nothing here, see [Host volume safety](#host-volume-safety). For
  `/var/run/docker.sock` see the next point.
- **Docker socket:** a host volume with the `sourcePath` `/var/run/docker.sock` gives the task a socket on which Floci
  itself answers, that lists only the containers of tasks on the same instance, without their environment, and refuses
  everything else. It is never the socket of the Docker host, which gives root on that host, and no setting changes this.
  `GET /containers/json`, `GET /containers/{id}/json` and `GET /events` show the containers with the labels the ECS agent
  sets. Their environment is left out because it holds credentials. `/_ping` and `/version` answer too. Every other call
  gets status 403, where the socket of a real instance gives control over that instance.

Tasks in `bridge` mode keep a network of their own. In a guest VM a task cannot use the network of the instance.

### Capacity Providers

| Operation | Description |
|---|---|
| `CreateCapacityProvider` | Create a custom capacity provider |
| `UpdateCapacityProvider` | Update a capacity provider |
| `DeleteCapacityProvider` | Delete a capacity provider |
| `DescribeCapacityProviders` | Describe capacity providers (includes FARGATE built-ins) |

A capacity provider name is validated the way AWS documents it: up to 255 letters, numbers,
underscores and hyphens, and never prefixed with `aws`, `ecs` or `fargate`. A created provider
reports its `capacityProviderArn`, a `type` of `EC2_AUTOSCALING`, and the
`autoScalingGroupProvider` it was created with, so a client that wrote one reads back what it
registered instead of seeing drift.

A provider created with a `managedInstancesProvider` has the `type` `MANAGED_INSTANCES`, and
reports that setting and the `cluster` it was created for. A `cluster` that does not exist is
refused with `ClusterNotFoundException`. `UpdateCapacityProvider` lays the members of a
`managedInstancesProvider` over the stored ones, and the members of its `instanceLaunchTemplate`
the same way, so what the update shape leaves out (`capacityOptionType`, `fipsEnabled`) stays as
created. Floci stores the setting and does not launch instances for it. The `cluster` of an
update is not read.

`AWS::ECS::CapacityProvider` carries `ClusterName` and `ManagedInstancesProvider` the same way.
`Name`, `ClusterName` and `AutoScalingGroupArn` can only be set when a provider is created, so a stack
update that changes one replaces the provider. Without a `Name` of its own, the update creates a new
provider under a new generated name and deletes the old one when the update completes, or the new one
when the update rolls back. With a `Name` that the update keeps, it fails as CloudFormation does for any
custom-named resource that needs replacing, and the stack rolls back.

`DescribeCapacityProviders` returns tags only for `include: ["TAGS"]`, and reports a name that
resolves to nothing as a `MISSING` entry in `failures` rather than dropping it. The built-in
`FARGATE` and `FARGATE_SPOT` providers are described with their own ARNs and a `type` matching
their name.

`DeleteCapacityProvider` refuses the reserved `FARGATE` and `FARGATE_SPOT` providers, one that is
still attached to a cluster (detach it with `PutClusterCapacityProviders`, or delete the cluster,
first), and one still named in an active service's capacity provider strategy, which AWS requires
to be removed with `UpdateService` before the provider goes. The delete response reports
`DEPROVISIONING` in `status` and `DELETE_IN_PROGRESS` in `updateStatus`. After deletion, describing the provider
by name or ARN returns its original ARN with `status` set to `INACTIVE` and `updateStatus` set to
`DELETE_COMPLETE`.
Floci retains that record and its tags until the name is reused or state is reset. Resource-tag
conditions still apply to the explicit describe. An unfiltered describe lists live providers.
Updating or deleting a missing or previously deleted provider returns HTTP 400 with `ClientException`.
Updating a name that never existed and repeating a delete both report that the provider does not exist.
Updating a deleted provider reports that it has been deleted and preserves its scaling settings.
Deleting a name that never existed reports `Failed to get info for provided CapacityProvider`.

### Service Deployments & Revisions

| Operation | Description |
|---|---|
| `DescribeServiceDeployments` | Describe service deployments |
| `ListServiceDeployments` | List service deployment ARNs |
| `DescribeServiceRevisions` | Describe service revisions |

A deployment is recorded on `CreateService` and on every `UpdateService` that rolls one, together
with the service revision it targets. The two are linked the way AWS links them: a deployment
reports `targetServiceRevision` (its ARN and the task counts) and `sourceServiceRevisions`, and
the service itself reports `currentServiceDeployment` and `currentServiceRevisions`, so a caller
gets from `DescribeServices` to the deployment without listing first. A service deployment carries
no `taskDefinition` member, because AWS's `ServiceDeployment` shape has none: the revision names
it.

A service revision is the snapshot of the service's configuration at that moment, copied rather
than referenced, so it keeps reporting what the service looked like then: `taskDefinition`, the
`launchType` or `capacityProviderStrategy`, `platformVersion`, `platformFamily`,
`networkConfiguration`, `loadBalancers`, `serviceRegistries`, `serviceConnectConfiguration` and
one `containerImages` entry per container definition. `guardDutyEnabled` is always `false`: Floci
runs no runtime monitoring. Floci applies a change in place rather than rolling it, so a
deployment is `SUCCESSFUL` with the same `startedAt` and `finishedAt` from the moment it is
recorded. Both describes report an ARN that resolves to nothing as a `MISSING` failure.

### Tags

| Operation | Description |
|---|---|
| `TagResource` | Add tags to a cluster, service, task, task set, or task definition |
| `UntagResource` | Remove tags from a resource |
| `ListTagsForResource` | List tags on a resource |

Every operation that takes `tags` holds it to the limits ECS documents: at most 50 tags, a key of
1 to 128 characters and a value of up to 256. The count is taken from the request rather than the
parsed map, so 51 entries that collapse to fewer distinct keys are still rejected. Keys and values take letters,
numbers, spaces and `_ . / = + - : @`. A tag stored with other characters stays, also through the updates of a
stack that declares it unchanged.

### Account Settings & Attributes

| Operation | Description |
|---|---|
| `PutAccountSetting` | Set an account-level setting for the calling user |
| `PutAccountSettingDefault` | Set the default account-level setting |
| `DeleteAccountSetting` | Delete an account setting |
| `ListAccountSettings` | List account settings |
| `PutAttributes` | Set custom key-value attributes on resources |
| `DeleteAttributes` | Remove attributes from resources |
| `ListAttributes` | List resources with a given attribute |

An account setting name must be one of the eleven ECS accepts, and its value is checked against
what that name allows: `0`, `7` or `14` for `fargateTaskRetirementWaitPeriod`, `blocking` or
`non-blocking` for `defaultLogDriverMode`, `enhanced` on top of the usual flags for
`containerInsights`, and `enabled`/`disabled`/`on`/`off` for the rest. A `Setting` reports its
`principalArn` and its `type`, which is `user` except for `guardDutyActivate`, the setting
GuardDuty owns on the account's behalf.

A request that names no `principalArn` acts for the account root, since Floci does not
authenticate a separate user, and `PutAccountSettingDefault` writes that same root row: AWS
describes the effective value as "the account settings for the root user or the default setting".
`ListAccountSettings` returns only the settings the principal explicitly set, which is why an
untouched account lists nothing; with `effectiveSettings: true` it returns all eleven at the value
that principal actually reads, falling back from its own setting to the root default to the
setting's built-in default. It pages with `maxResults` (1 to 10) and `nextToken`, ten at a time.

A setting is persisted under `<principalArn>::<name>` rather than the name alone, so settings
written by an earlier Floci version are ignored after upgrading: delete
`ecs-account-settings.json` from the persistence directory, or write the settings again.

Attributes belong to a cluster, not to a target id alone, so the same container instance id in two
clusters is two targets. An attribute must name a container instance the cluster has, or the call
is a `TargetNotFoundException`, and a target holds at most 10 custom attributes
(`AttributeLimitExceededException` past that, and for a single call carrying more than 10).
`ListAttributes` requires `targetType`, whose only valid value is `container-instance`, and pages
with `maxResults` (1 to 100) and `nextToken`.

### Agent / State Change Stubs

| Operation | Description |
|---|---|
| `SubmitTaskStateChange` | Agent callback stub |
| `SubmitContainerStateChange` | Agent callback stub |
| `SubmitAttachmentStateChanges` | Agent callback stub |
| `DiscoverPollEndpoint` | Returns the agent polling endpoint |

## IAM Enforcement

With IAM enforcement on, each ECS request is checked on the resources it names, from the generated request
resources: a cluster, service, task, container instance, task set or capacity provider by its name or its ARN; a
service, task or container instance in the request's `cluster`, given by name or ARN, or in the `default` cluster
when the request names none, as ECS does; an attribute on the container instance its `targetId` names, one naming
none on any container instance of the cluster; a service deployment or revision by its ARN, which Floci mints under
its service as AWS does
(`service-deployment/<cluster>/<service>/<id>`); and a task definition as the revision ECS resolves its reference to, a
family alone or an ARN without a revision naming its latest ACTIVE revision. For `RunTask` and `StartTask`,
IAM checks, including `iam:PassRole`, and the launch use the same revision. Registering a newer revision during the
request does not change which one runs. Deregistering the selected revision cannot redirect the launch to an older one.
A service or task given by its ARN is checked on that ARN and, when the request's cluster is another, on the one of its
name in that cluster too, which `UpdateService` acts on. A task definition ECS does not have is checked on any revision,
`task-definition/*:*`. An operation whose action has no
resource type in the Service Authorization Reference (`ListClusters`, `ListServices`, `DescribeTaskDefinition`,
`DeregisterTaskDefinition`, the account settings) is checked on `*`. The roles a request passes are checked as
`iam:PassRole` and the tags it sets as `ecs:TagResource` on what it makes: a new task's on `task/<cluster>/*`, a new
service's on `service/<cluster>/<service>`, in the default cluster for a request naming none. Those of a container
instance are checked on the cluster it registers in.

A service deployment or revision carries `ecs:cluster` and
`ecs:service`, the ARNs of the cluster and the service it belongs to, as its record holds them in `clusterArn` and
`serviceArn`, so a grant conditioned on another cluster or service reaches none of its deployments or revisions. A
daemon deployment's `ecs:cluster` and a daemon revision's `ecs:cluster` and `ecs:daemon` are in the generated table,
but Floci serves no daemons. A daemon deployment's `ecs:daemon` is not, as ECS's `DaemonDeployment` holds the ARNs of
its daemon revisions and not the daemon's, and neither is a gateway route's `ecs:gateway`, as ECS's `GatewayRoute`
holds no gateway's ARN and no source says the key is the gateway holding the route; Floci serves neither.

A request is also checked with the keys whose members AWS's documentation names:
`ecs:enable-execute-command`, the `enableExecuteCommand` of a `RunTask`, `StartTask`, `CreateService` or
`UpdateService` (`true` or `false`, the ECS Exec page's `--enable-execute-command` flag, and `false` on a launch or
a `CreateService` leaving it out, so the page's policy allowing launches "when ECS Exec is turned off" allows them);
`ecs:enable-ecs-managed-tags`, the `enableECSManagedTags` of a service or daemon request; and
`ecs:fargate-ephemeral-storage-kms-key`, the `configuration.managedStorageConfiguration.fargateEphemeralStorageKmsKeyId`
of a `CreateCluster` or `UpdateCluster`. `ecs:task-definition`, `ecs:capacity-provider`, `ecs:container-instances` and,
but for a service, `ecs:propagate-tags` are read from the member spelled as the key is. The other keys ECS lists on its
requests, such as `ecs:task-cpu`, are not read, as no source names their members; see the [IAM page](iam.md).

### Task roles

With IAM enforcement on, `RunTask` and `StartTask` refuse, with `ClientException`, a task whose execution role or task
role `ecs-tasks.amazonaws.com` may not assume: one that does not exist in the task's account, or whose trust policy does
not allow it. Its conditions read the task's ARN as `aws:SourceArn` and its account as `aws:SourceAccount`. A role in the
request's `overrides` is asked in place of the definition's. A service starts no task with such a role, and a stack's
`AWS::ECS::Service` fails with that reason.

### Container secrets

With IAM enforcement on, the `secrets` of a container and the `secretOptions` of its `awsfirelens` log configuration
are read as the [task execution role](https://docs.aws.amazon.com/AmazonECS/latest/developerguide/task_execution_IAM_role.html):
the `executionRoleArn` a `RunTask` override gives, else the task definition's. The role must trust
`ecs-tasks.amazonaws.com` and be allowed `secretsmanager:GetSecretValue` on the secret, or `ssm:GetParameters` on the
parameter, by its own policies and by the resource policy of the secret or parameter. A parameter that references a
Secrets Manager secret needs both. A secret or `SecureString` parameter under a customer managed key also needs
`kms:Decrypt` on the key. One under the AWS managed key of the role's own account needs no permission on it. A secret of
another account is named by its ARN and needs a policy there that allows the role, as its key does. A task whose role is
missing, or may not read one of its secrets, stops before its containers start, with a `ResourceInitializationError` in
`stoppedReason`. With enforcement off, no role is checked.

## Configuration

Every `awsvpc` task receives an ENI in its subnet. With `FLOCI_NETWORK_SECURITY_GROUP_ENFORCEMENT_ENABLED=true`, a Docker-backed task's containers additionally share one protected network namespace built around that ENI, and packets are filtered against its security groups. Without enforcement, `FLOCI_SERVICES_ECS_SHARED_TASK_NETWORK=true` gives them one namespace with no filtering; see [Same-task localhost for awsvpc tasks](#same-task-localhost-for-awsvpc-tasks). A task without explicit security groups uses its subnet VPC's default group. Containers in the same task can communicate over localhost. Bridge and host task networking do not attach task-level `awsvpc` security groups. Mock mode reports control-plane state, including the ENI, and does not enforce packet filtering.

With native VPC networking enabled, Floci attaches that protected namespace to the
task ENI's subnet and private address before registering its security-group policy.
A failed attachment stops the task before any workload container starts. This lets
VPC peers reach the task at the private address reported by `DescribeTasks`.

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_ECS_ENABLED` | `true` | Enable or disable the ECS service |
| `FLOCI_SERVICES_ECS_MOCK` | `false` | Skip Docker; tasks reach `RUNNING` with nothing running behind them (useful for CI) |
| `FLOCI_SERVICES_ECS_DOCKER_NETWORK` | *(unset)* | Docker network for task containers |
| `FLOCI_SERVICES_ECS_SHARED_TASK_NETWORK` | `false` | Put an `awsvpc` task's containers in one network namespace, so they reach each other on `localhost`, without security-group enforcement (see [Same-task localhost for awsvpc tasks](#same-task-localhost-for-awsvpc-tasks)) |
| `FLOCI_SERVICES_ECS_DEFAULT_MEMORY_MB` | `512` | Default memory (MB) when the task definition omits it |
| `FLOCI_SERVICES_ECS_DEFAULT_CPU_UNITS` | `256` | Default CPU units when the task definition omits it |
| `FLOCI_SERVICES_ECS_HOST_VOLUME_ROOTS` | *(unset)* | Approved parent directories for host volume bind mounts (`volumes[].host.sourcePath`) and container devices (`linuxParameters.devices[].hostPath`) |
| `FLOCI_SERVICES_ECS_ALLOW_UNSAFE_HOST_VOLUMES` | `false` | Allow any host path, bypassing the `HOST_VOLUME_ROOTS` allowlist; traversal, the bare root, and the Docker socket are still always rejected |
| `FLOCI_SERVICES_ECS_ALLOW_PRIVILEGED_CONTAINERS` | `false` | Allow EC2 task containers requesting `privileged: true`, or adding a capability outside Docker's default set and `SYS_PTRACE`, to run on the host |
| `FLOCI_SERVICES_ECS_RECONCILE_CONTAINERS_ON_STARTUP` | `true` | On startup, in Docker mode, remove the ECS containers a previous run of this Floci left on the daemon before the scheduler starts replacement tasks (see [Restarts](#restarts)) |
| `FLOCI_SERVICES_ECS_MIN_HEALTH_CHECK_GRACE_PERIOD_SECONDS` | `0` | Shortest health check grace period: a service whose `healthCheckGracePeriodSeconds` is shorter or unset waits this long after a task started before it replaces the task for failing load balancer health checks. The API still reports the service's own value |
| `FLOCI_SERVICES_ECS_MAX_HEALTH_CHECK_START_INTERVAL_MILLIS` | `0` | Longest time between two health checks of a task container until it is healthy for the first time, so a container that depends on it starts sooner. `0` keeps the definition's `interval` from the start. Needs Docker 25 |
| `FLOCI_SERVICES_ECS_MAX_SHUTDOWN_STOP_TIMEOUT_SECONDS` | `0` | Longest grace period between SIGTERM and SIGKILL for a task container when Floci itself ends or its state is reset. `0` keeps each container's `stopTimeout` |
| `FLOCI_SERVICES_ECS_IMAGE_PULL_BEHAVIOR` | `default` | How task images are pulled at launch, as the ECS agent's `ECS_IMAGE_PULL_BEHAVIOR`: `default`, `always`, `once` or `prefer-cached` (see [Image pulls](#image-pulls)) |
| `FLOCI_SERVICES_ECS_TASK_ROLE_CREDENTIALS_ENABLED` | `false` | Vend real task IAM role credentials to task containers |
| `FLOCI_SERVICES_ECS_TASK_ROLE_CREDENTIALS_TTL_SECONDS` | `21600` | Lifetime of the vended credentials |
| `FLOCI_SERVICES_ECS_TASK_ROLE_CREDENTIALS_PORT` | `51679` | Floci-side port serving the credentials endpoint |
| `FLOCI_SERVICES_ECS_TASK_ROLE_CREDENTIALS_PROXIED_PORT` | `51680` | Floci-side port the proxies connect to, which also serves version 2 of the [task metadata endpoint](#task-metadata-endpoint) |
| `FLOCI_SERVICES_ECS_TASK_ROLE_CREDENTIALS_HOST` | (unset) | The one address both ports listen on; unset, only where the proxies forward (see [Task IAM role credentials](#task-iam-role-credentials)) |
| `FLOCI_SERVICES_ECS_TASK_ROLE_CREDENTIALS_PROXY_IMAGE` | `floci/network-helper:local` | Image for the per-network credentials proxy |
| `FLOCI_SERVICES_ECS_EXTRA_HOSTS` | *(unset)* | Comma-separated `hostname:ip` entries added to every task container's `/etc/hosts` (the ip may be `host-gateway`); see [Hosts entries](#hosts-entries) |

### Hosts entries

As the ECS agent does, Floci adds `/etc/hosts` entries to a task container only from the
`extraHosts` its container definition declares, in declared order. Each `HostEntry` needs a
`hostname` and an `ipAddress`; the `ipAddress` may be Docker's `host-gateway`. As on ECS, an
`awsvpc` task does not take `extraHosts`. `FLOCI_SERVICES_ECS_EXTRA_HOSTS` adds operator entries to
every task container after the declared ones; with security-group enforcement an `awsvpc` task's
containers share one network namespace, and these entries (and `--add-host` entries in
`FLOCI_SERVICES_ECS_DOCKER_FLAGS`) go on that namespace. A definition that maps
`host.docker.internal` itself keeps its own mapping.

Floci does not add `host.docker.internal` to task containers. When Floci runs directly on a Linux
host with Docker Engine, tasks are handed the default bridge network's gateway address in
`AWS_ENDPOINT_URL`, `FLOCI_ENDPOINT`, `FLOCI_HOSTNAME`, the task metadata URI and the Firelens
endpoint instead of the `host.docker.internal` name. Docker Desktop and Podman resolve that name
themselves, so it is kept there. If Docker does not say what the gateway is, Floci keeps the
`host.docker.internal:host-gateway` entry rather than guess. Task code that used
`host.docker.internal` to reach other services on the host can restore the entry with
`FLOCI_SERVICES_ECS_EXTRA_HOSTS=host.docker.internal:host-gateway`.

### Image pulls

Floci pulls a task's container images when the task starts, before it creates any of its
containers, the way the ECS agent does. `FLOCI_SERVICES_ECS_IMAGE_PULL_BEHAVIOR` takes the values
of the agent's `ECS_IMAGE_PULL_BEHAVIOR`:

| Value | Behavior |
|---|---|
| `default` | Pull on every launch. When the pull fails, run the cached image if there is one, otherwise the task fails. |
| `always` | Pull on every launch. When the pull fails, the task fails. |
| `once` | Pull when Floci has not pulled the image since it started, or the cached image is gone. Otherwise run the cached image. |
| `prefer-cached` | Pull only when there is no cached image. |

Under `default` and `always`, a tag moved in its registry (a rebuilt `:latest`) is what the next
task runs, so `UpdateService --force-new-deployment` picks it up. `default` also keeps a locally
built image that was never pushed anywhere working: its pull fails and the cached image runs,
with a warning in the log. Whichever behavior applies, the cached image is the one the local tag
names at launch, so a `docker pull` or `docker build` on the Docker host is also picked up.

Each container reports the digest of the manifest it runs as `imageDigest` in `DescribeTasks`
(and `ImageID` in the task metadata endpoint): the digest the registry reported when the task's
launch pulled the tag, or, for a launch that runs the cached image, the image's digest for that
repository. An image that has never been pulled from or pushed to the repository its reference
names, such as one built locally, has no manifest digest and reports none, as does a cached image
holding several digests for the repository when nothing local says which one the tag names. A task definition
image given as a bare image id (`sha256:...`) runs that local image without a pull. Floci does not pin a service's digests across the tasks of one deployment, so a tag
moved while a service is scaling can put tasks of the same deployment on different images.

### Task IAM role credentials

Off by default. With `FLOCI_SERVICES_ECS_TASK_ROLE_CREDENTIALS_ENABLED=true`, a task whose
definition sets a resolvable `taskRoleArn` gets credentials for that role the way real ECS vends
them: Floci
writes `AWS_CONTAINER_CREDENTIALS_RELATIVE_URI` into every container in the task, pointing at one
`/v2/credentials/{id}` path per task, and the AWS SDKs pick it up with no code change. A
`taskRoleArn` in RunTask's `overrides` takes the place of the definition's. The definition can give
a role by its name, as a template does with `Ref`; it is then kept as the ARN IAM holds that role
under in the account, its path included, or as the ARN the name gives when IAM holds no such role.

With IAM enforcement on, a task gets AWS credentials from Floci only this way, or from the instance
profile of the EC2 container instance it runs on: a task without a task role and without such a
profile, or with a task role while these credentials are off, gets none (see
[Workloads Floci launches, under IAM enforcement](../configuration/multi-account.md#workloads-floci-launches-under-iam-enforcement)).

The published path stays the same when credentials renew, including when a task first reads it
after the previous credentials expire. Reads near expiry return a fresh session. Credentials
already cached by another client remain valid until their original expiry; stopping the task
revokes every generation. A deleted or recreated task role invalidates the endpoint.

**A user-defined Docker network is required.** Set `FLOCI_SERVICES_ECS_DOCKER_NETWORK` to a network
you created; the default bridge will not work. The SDKs hardcode `169.254.170.2` for this endpoint,
so Floci runs a small proxy container that holds that address on the task's network and forwards to
`FLOCI_SERVICES_ECS_TASK_ROLE_CREDENTIALS_PROXIED_PORT`, naming the task's address in a PROXY protocol header. Where
that port cannot be reached, it forwards to `FLOCI_SERVICES_ECS_TASK_ROLE_CREDENTIALS_PORT` without one, which serves
everything but version 2 of the [task metadata endpoint](#task-metadata-endpoint). Each task container is also given its own address
in `169.254.0.0/16`, without which it would have no route to the endpoint at all. Docker only
allows both of those on a user-defined network.

Both ports serve credentials and task metadata to anyone who has a task's path, with no other
authentication, and version 2 of the metadata to the proxies alone. So they listen only where the proxies connect. In a
container whose `QUARKUS_HTTP_HOST` is a wildcard, as the Docker image's is, they listen on every address of the container, whose ports Floci publishes
nowhere: the proxies reach Floci at its address on their network. Otherwise they never listen on
every address, only on `127.0.0.1`, where Docker Desktop delivers `host.docker.internal`, on the
`docker0` bridge address, where `host.docker.internal` points on Linux, on Floci's own Docker network
addresses in a container, opened as it joins those networks, and on `FLOCI_DOCKER_HOST_OVERRIDE` when that is an address of this host
(outside loopback, with `FLOCI_SECURITY_ALLOW_UNSAFE_NETWORK_EXPOSURE`).
`FLOCI_SERVICES_ECS_TASK_ROLE_CREDENTIALS_HOST` names the one address instead, for a Docker daemon
whose `host-gateway-ip` is not the `docker0` address; outside loopback it needs the same consent.

A task under security-group enforcement gets its credentials the same way. Its containers share the
helper's protected namespace, so the helper takes the one link-local address for the whole task, and
the helper's ruleset always lets TCP to `169.254.170.2:80` through. AWS security groups do not
filter traffic to the ECS task metadata endpoints either. The exception covers that one listener
and nothing else on the network. With VPC routing on, the helper's route rules let the same
listener through, since AWS route tables never carry it either.

The helper's interface on that network is the one the task's containers see as `eth0`, and it keeps
IPv6 on with its `fe80::` link-local address, as a Fargate task's `eth0` does even in an IPv4-only
VPC. Software that binds `_eth0:ipv6_`, such as an OpenSearch node with a dual-stack
`transport.bind_host`, needs it to start. Docker turns IPv6 off on an IPv4-only network's
interface, so Floci asks for it on the interface's endpoint as well as for the namespace. The task
gets no routable IPv6 address or route from this.

```bash
docker network create floci-net

docker run -d --name floci \
  -p 4566:4566 \
  -v /var/run/docker.sock:/var/run/docker.sock \
  --network floci-net \
  -e FLOCI_SERVICES_ECS_DOCKER_NETWORK=floci-net \
  -e FLOCI_SERVICES_ECS_TASK_ROLE_CREDENTIALS_ENABLED=true \
  floci/floci:latest
```

Credentials a task sets for itself always win. Floci drops only the baseline `AWS_ACCESS_KEY_ID`,
`AWS_SECRET_ACCESS_KEY` and `AWS_SESSION_TOKEN` it would otherwise inject, because the SDKs read
environment credentials before the container endpoint and leaving them in place would silently
shadow the role. Anything the task definition sets explicitly is left alone.

In two cases a task that asks for a role gets none. It starts without the relative URI and keeps
whatever baseline credentials Floci would have injected anyway. Usually that is the emulator's
default account, but if Floci itself was started with AWS credentials in its environment those are
forwarded into the task instead, and Floci logs a warning once per process when it does that.
With IAM enforcement on there are no baseline credentials, so such a task gets none; while task-role
credentials are off, Floci logs a warning about it once per account and Region.

Either way the task is not running as the role it asked for, so a policy test against it says
nothing about that role: the call is evaluated against a different identity and may succeed or fail
for reasons that have nothing to do with the role's policy.

- **The role does not resolve.** It does not exist in the account, the ARN is malformed, or it
  names a different account: Floci looks the role up in the account the request authenticated as
  and requires an exact ARN match, so a cross-account `taskRoleArn` never resolves. With IAM enforcement on,
  such a task does not start at all (see [Task roles](#task-roles)).
- **No user-defined Docker network is configured.** The endpoint has nowhere to listen.

Each of these logs a warning naming the task and the role it asked for.

The same credentials server and per-network proxy also serve a CodeBuild build its project's
service role, whether or not this setting is on (see [CodeBuild](codebuild.md#the-builds-credentials)).

### Ephemeral task volumes

A volume declared with only a `name`, or with an empty `host` and no `sourcePath`, supplies
ephemeral storage shared by the containers in that task. Each container's `mountPoints` selects
the volume, mount path and read-only mode. Floci creates a Docker volume for each mounted task
volume; different tasks get separate storage even when they use the same task definition.

Both `RegisterTaskDefinition` and CloudFormation task definitions reject a mount source that
does not name a declared volume, a volume with multiple configuration kinds, and an EFS access
point or IAM authorization without transit encryption enabled. EFS, S3 Files and
configured-at-launch volumes require a name; generic volumes and mount members remain optional.

Task teardown removes this storage after the containers have been removed. Cleanup also runs
when a task exits naturally or fails to launch. The task reconciler retries failed removals,
including cleanup left pending by a failed launch or a state reset.
With `reconcile-containers-on-startup` enabled, Floci also removes task volumes left by a previous
run after their containers are gone. Failed volume cleanup retries on reconciler ticks without
blocking new task launches. The sweep matches the emulator owner and run labels; it
leaves current-run volumes and other emulator instances alone. Unlike AWS's configurable delayed
EC2 agent cleanup, Floci attempts removal during teardown. EFS-backed volumes remain shared and persistent, and the
unsupported external volume configurations listed above remain unimplemented.

### Host volume safety

A task definition's `volumes[].host.sourcePath` is a caller-controlled filesystem path that Floci bind-mounts straight into the launched container, so both `RegisterTaskDefinition` and the actual bind mount at `RunTask` time validate it (the second check narrows the window between validation and mount, and also covers task definitions registered before this policy existed).

Always rejected, regardless of configuration:

- Relative paths, and any path containing a `..` segment.
- The bare filesystem root (`/`).
- The Docker daemon socket and any directory that contains it (e.g. `/var/run`, `/run`, `/var`), including via a symlink that resolves onto one of these paths. The protected socket is the one Floci's own Docker client connects to, resolved the same way the client resolves it: `floci.docker.docker-host`, then `DOCKER_HOST`, then the active Docker context (Colima, OrbStack, Rancher Desktop, Podman), then `/var/run/docker.sock`. The conventional locations `/var/run/docker.sock` and `/run/docker.sock` are always protected as well. A task on an [EC2 instance](#ec2-instances-as-container-instances) that runs in a container gets a socket on which Floci itself answers, never this one.

**By default, with no configuration, every host `sourcePath` is rejected.** You must explicitly opt in with one of:

- `FLOCI_SERVICES_ECS_HOST_VOLUME_ROOTS`: a comma-separated allowlist of approved parent directories. A `sourcePath` must resolve (symlinks included) under one of them:

  ```yaml
  services:
    floci:
      image: floci/floci:latest
      environment:
        FLOCI_SERVICES_ECS_HOST_VOLUME_ROOTS: /srv/floci/volumes,/data
  ```

- `FLOCI_SERVICES_ECS_ALLOW_UNSAFE_HOST_VOLUMES=true`: allow any host path (for local development where any host path should be mountable). The traversal, bare-root, and Docker socket blocks above are never bypassed by this flag.

A container device's `hostPath` (`linuxParameters.devices`) goes through the same checks and the same allowlist, since a device hands the container the host's hardware.

A task placed on an [EC2 instance](#ec2-instances-as-container-instances) that runs in a container mounts directories of that instance, not of the Docker host, so it needs no opt-in. Only its launch shows where a task runs. So while Floci runs EC2 instances in containers (`floci.services.ec2.mock` is false), `RegisterTaskDefinition` accepts every directory that is not always rejected, unless the definition is for Fargate, and the launch anywhere else checks it. Of the settings above only the approved directories count for a task on such an instance: a path in one of them is a bind mount of the Docker host there, too, and every other path is the instance's own. `FLOCI_SERVICES_ECS_ALLOW_UNSAFE_HOST_VOLUMES` names no directory, so it opens nothing to it.

An EC2 task definition may contain `privileged: true`, but in Docker mode `RunTask` and `StartTask` refuse a task using it with a `ClientException` unless the Floci operator sets `FLOCI_SERVICES_ECS_ALLOW_PRIVILEGED_CONTAINERS=true`. A privileged container has access to all host devices and can bypass the host path restrictions above, so enable this only when task definition callers are trusted.

Under security-group enforcement (`FLOCI_NETWORK_SECURITY_GROUP_ENFORCEMENT_ENABLED=true`), an `awsvpc` task's containers share a namespace whose firewall applies the task's security groups, and they run without `CAP_NET_ADMIN` and `CAP_NET_RAW`, so they cannot change it. Docker drops no capability from a privileged container, so security groups cannot bind one: an `awsvpc` task with a privileged container is refused with a `ClientException`, even with `FLOCI_SERVICES_ECS_ALLOW_PRIVILEGED_CONTAINERS=true`, and every `awsvpc` task is refused while `FLOCI_SERVICES_ECS_DOCKER_FLAGS` carries `--privileged`. The same goes for a `host` task on an [EC2 instance](#ec2-instances-as-container-instances) that runs in a container, which shares the instance's firewall. Security groups filter no other tasks, so those, and any task with enforcement off, run a privileged container as before.

A rejected `sourcePath` or device `hostPath` fails `RegisterTaskDefinition` with `InvalidParameterException`; a rejection caught again at `RunTask` time (e.g. a task definition registered before this policy existed) stops the task with that message as its `stoppedReason`. Named Docker volumes, EFS volumes, and host volumes with no `sourcePath` (ephemeral storage shared within a task) are unaffected by these checks.

### EFS volume ownership

A task's `efsVolumeConfiguration` volumes are backed by shared local Docker volumes (Floci cannot mount a real EFS file system). When `authorizationConfig.accessPointId` identifies an access point stored by the EFS service in the task's region, Floci initialises the volume root using that access point's `RootDirectory.CreationInfo` (`OwnerUid`, `OwnerGid`, and `Permissions`). Its `PosixUser` adds the access point's GID and secondary GIDs to the mounting container as supplementary groups, preserving the container's own user. Access points with different settings initialise their own isolated volumes without requiring environment variables.

The `floci.storage.efs.*` settings below provide the fallback: ownership and permissions when the access point has no `CreationInfo`, and user and supplementary group when it has no `PosixUser`. They also apply when no access point is specified or its metadata is unavailable; unavailable metadata produces a warning. Without access point settings or fallback configuration, a plain named volume retains Docker's `root:root 0755` defaults.

Unlike [real EFS user enforcement](https://docs.aws.amazon.com/efs/latest/ug/enforce-identity-access-points.html), which applies identity per file system request, this local emulation preserves the container process identity and grants volume access by attaching the POSIX user's group and secondary groups as container supplementary groups. Explicit user overrides remain available via `floci.storage.efs.mount-user`. Root ownership retains unsigned 32-bit IDs, but the Docker runtime can reject supplementary group IDs above `2147483647`.

| Key (`floci.storage.efs.`) | Env | AWS equivalent | Description |
|---|---|---|---|
| `owner-uid` | `FLOCI_STORAGE_EFS_OWNER_UID` | `CreationInfo.OwnerUid` | Owner uid of the volume root (set together with `owner-gid`) |
| `owner-gid` | `FLOCI_STORAGE_EFS_OWNER_GID` | `CreationInfo.OwnerGid` | Owner gid of the volume root (set together with `owner-uid`) |
| `root-permissions` | `FLOCI_STORAGE_EFS_ROOT_PERMISSIONS` | `CreationInfo.Permissions` | 3-4 octal digits, e.g. `0777`, or `2775` for the setgid bit |
| `mount-user` | `FLOCI_STORAGE_EFS_MOUNT_USER` | `PosixUser {Uid,Gid}` | Run mounting containers as `uid[:gid]` |
| `mount-group-add` | `FLOCI_STORAGE_EFS_MOUNT_GROUP_ADD` | `PosixUser` supplementary | Supplementary gid added to mounting containers |
| `init-image` | `FLOCI_STORAGE_EFS_INIT_IMAGE` | N/A | Image for the one-off `chown`/`chmod` of the volume root (default `busybox:stable@sha256:73aaf090f3d85aa34ee199857f03fa3a95c8ede2ffd4cc2cdb5b94e566b11662`) |

`owner-uid` and `owner-gid` must be set together (a partial `CreationInfo` is not valid on AWS). The volume root is initialised once per volume per Floci process; express the setgid bit through a 4-digit `root-permissions` (e.g. `2775`) so subdirectories inherit the owner gid. Initialisation changes only the root's ownership and permissions and preserves existing files. A Floci restart reapplies these settings on the next mount, unlike real EFS, which preserves permissions on an existing root directory.

### EFS mounts under IAM enforcement

With IAM enforcement on, a file system is mounted only for a task that may mount it, as [Using IAM to control access to file systems](https://docs.aws.amazon.com/efs/latest/ug/iam-access-control-nfs-efs.html) describes:

- `elasticfilesystem:ClientMount` decides the mount and `elasticfilesystem:ClientWrite` whether it is writable. Without `ClientWrite` the volume is mounted read-only, whatever the mount point says.
- With `authorizationConfig.iam` `ENABLED`, the client is the task role: the file system policy and the role's own policies decide together. The role has to be in the task's account and Amazon ECS has to be allowed to assume it. A task without a task role is refused.
- Without it the client is anonymous, and the file system policy alone decides.
- A file system without a policy has [the default one](https://docs.aws.amazon.com/efs/latest/ug/iam-access-control-nfs-efs.html#default-filesystempolicy), which grants full access to every client. A role needs no permission there, not even one of another account; only what explicitly denies it the mount refuses it.
- The policy's conditions can read `aws:SecureTransport` (whether `transitEncryption` is `ENABLED`), `elasticfilesystem:AccessPointArn`, `elasticfilesystem:AccessedViaMountTarget`, which is always `true`, and `elasticfilesystem:AccessedViaRegionalEndpoint`, which is always `false`.
- The file system and the access point have to exist. The file system of another account, in a VPC that account shares, needs a mount target in the task's VPC. For one of the task's own account Floci doesn't ask for a mount target.

A refused mount stops the task before its container exists, with a `stoppedReason` that starts with `ResourceInitializationError: failed to invoke EFS utils commands to set up EFS volumes`. `elasticfilesystem:ClientRootAccess` is not applied: a container's root user keeps its rights on the local volume. The decision is made when the task starts, so a later change of the policy reaches the next task. The [same rules](batch.md#container-properties) hold for AWS Batch jobs, and for Lambda functions with their [execution role](lambda.md#file-system-configs).

### Mock mode

Set `FLOCI_SERVICES_ECS_MOCK=true` to run without Docker. In this mode tasks skip container launch and reach `RUNNING` right after `RunTask` answers, then `STOPPED` when stopped. The task still reports a container per container definition and, for `awsvpc`, a real ENI, so a client reading `containers[]` or waiting on the task's address behaves as it does against AWS; nothing is running behind those containers, so ECS Exec answers `TargetNotConnectedException` and no logs are streamed. This is the recommended mode for unit/integration tests and CI pipelines where Docker-in-Docker is unavailable.

```yaml
# docker-compose.yml — CI / test environment
services:
  floci:
    image: floci/floci:latest
    environment:
      FLOCI_SERVICES_ECS_MOCK: "true"
```

```yaml
# docker-compose.yml — local development (real containers)
services:
  floci:
    image: floci/floci:latest
    volumes:
      - /var/run/docker.sock:/var/run/docker.sock
    environment:
      FLOCI_SERVICES_ECS_MOCK: "false"
      FLOCI_SERVICES_ECS_DOCKER_NETWORK: my_network
```

### Docker socket requirement

When `mock: false` (the default), ECS launches real Docker containers and requires the Docker socket. Mount it and set the network so containers can reach each other. For private registry authentication and other Docker settings see [Docker Configuration](../configuration/docker.md).

```yaml
services:
  floci:
    image: floci/floci:latest
    volumes:
      - /var/run/docker.sock:/var/run/docker.sock
    environment:
      FLOCI_SERVICES_ECS_DOCKER_NETWORK: aws-local_default
```

### Same-task localhost for awsvpc tasks

On Fargate, the containers of an `awsvpc` task share one network namespace and reach each other on
`localhost`: an nginx in front of php-fpm on `127.0.0.1:9000`, or an Envoy or log-router sidecar.
Floci gives each task container a namespace of its own by default, so `127.0.0.1:<port of a sibling>`
is refused. Security-group enforcement shares one, but it needs rootful Docker on Linux.

Set `FLOCI_SERVICES_ECS_SHARED_TASK_NETWORK=true` (`floci.services.ecs.shared-task-network`,
default `false`) to share one namespace without enforcement. Each Docker-backed `awsvpc` task then
gets a helper container that holds its namespace, as the ECS agent's pause container does, and every
container in the task joins it. Nothing is filtered, and the helper needs no privileges, so this works
on rootless Docker and Podman. With enforcement on, the setting changes nothing: the task gets its
protected namespace.

The helper holds what the task has once rather than per container: its published ports (with the
host-port settings below), the link-local address its containers reach the
[task-role credential endpoint](#task-iam-role-credentials) from, and its ENI address on the VPC's
Docker network. It is removed when the task stops, and a helper a previous run left behind is
removed at startup with the task's other containers. It uses the security-group helper image,
`FLOCI_NETWORK_SECURITY_GROUP_ENFORCEMENT_HELPER_IMAGE`, which Floci builds locally by default.
On a Docker network created `--internal`, Docker drops what goes to a link-local address, so a task there
gets role credentials only with enforcement, whose helper may route them.

As on AWS, two containers in one task can no longer listen on the same port, and a container
reaches its siblings only on `localhost`, not at an address of its own. In both kinds of shared
namespace `localhost` is 127.0.0.1 alone, as in the hosts file of a Fargate task, although `::1` works too.

A Fargate task has no EC2 instance metadata. With enforcement on, a connection to `169.254.169.254` fails at
once, as on AWS. The helper without enforcement has no privileges to set the route for that. With IAM
enforcement on, the task's containers also get `AWS_EC2_METADATA_DISABLED=true`, except one whose task definition or
override names another metadata service in `AWS_EC2_METADATA_SERVICE_ENDPOINT`, such as a stand-in in the same task.

### Host access to awsvpc task ports

Native runs publish `awsvpc` task ports on dynamically allocated Docker host ports.
When Floci runs in Docker, task ports remain private to the configured Docker network
unless `FLOCI_SERVICES_ECS_PUBLISH_AWSVPC_PORTS_TO_HOST=true` is set.

Enabling host publishing preserves stable ports by default: an explicit non-zero
`hostPort` is used, otherwise the host port equals `containerPort`. Existing host-side
clients can keep using `localhost:<hostPort>`. Only one task at a time can reserve each
stable port on the shared Docker host.

To run tasks with matching container ports concurrently, including rolling-deployment
revisions, also set `FLOCI_SERVICES_ECS_DYNAMIC_AWSVPC_HOST_PORTS=true`
(`floci.services.ecs.dynamic-awsvpc-host-ports`, default `false`). Docker then allocates
an available host port per task, including tasks declaring an explicit `hostPort`.
Discover the actual published address and port in `DescribeTasks`:

```bash
aws ecs describe-tasks --cluster my-cluster --tasks "$TASK_ARN" \
  --query 'tasks[].containers[].networkBindings[]'
```

Published `awsvpc` ports bind to `127.0.0.1` by default. Set
`floci.services.ecs.host-port-bind-address` (`FLOCI_SERVICES_ECS_HOST_PORT_BIND_ADDRESS`)
to another Docker-host interface if clients need one. The same stable or dynamic
allocation and interface settings apply to security-group network-namespace helpers.
These are interfaces on the Docker daemon's host, which may differ from Floci's host.

```yaml
services:
  floci:
    image: floci/floci:latest
    volumes:
      - /var/run/docker.sock:/var/run/docker.sock
    environment:
      FLOCI_SERVICES_ECS_PUBLISH_AWSVPC_PORTS_TO_HOST: "true"
      FLOCI_SERVICES_ECS_DYNAMIC_AWSVPC_HOST_PORTS: "true"
      FLOCI_SERVICES_ECS_HOST_PORT_BIND_ADDRESS: "127.0.0.1"
```

Host publishing is an emulator convenience and defaults to `false` in Docker mode.
With dynamic allocation enabled, host-side clients must use each task's reported host
port. Load balancers inside Docker use the container's Docker-network address and
container port; native load balancers use the published host port. Bridge/host-mode
explicit bindings retain their existing fixed-port behavior.

### Stable-port replacement

A Docker-backed `REPLICA` service can reuse a stable published host port across
deployments by explicitly setting `deploymentConfiguration.minimumHealthyPercent`
to `0`. When a stale task holds a fixed port needed by the replacement, the scheduler
stops that task before placing the replacement. This applies both to forced deployments
of the same task definition and to task-definition changes that reuse the port.

The task stays `STOPPING` until Docker confirms removal of every container and any
security-group namespace helper that owns its published ports. Incomplete removal is
retried on later ticks. Stops run in the background so a slow graceful stop
does not hold up unrelated services. Task protection still applies: a protected stale
task keeps its port and delays replacement until its protection expires or is disabled.

For `awsvpc`, stable ports require `FLOCI_SERVICES_ECS_PUBLISH_AWSVPC_PORTS_TO_HOST=true`
and `FLOCI_SERVICES_ECS_DYNAMIC_AWSVPC_HOST_PORTS=false`. An explicit non-zero
`hostPort` is stable, and an omitted or zero `hostPort` uses `containerPort`. Explicit
fixed bindings in bridge/host modes can also be reused this way. Dynamic ports and
nonconflicting port changes keep the replacement-first behavior, as do services with
positive or omitted minima. `DAEMON` scheduling is unchanged.
Collision detection follows the actual Docker publisher, which currently publishes
every mapping as TCP: changing a declared protocol alone does not free the host port.

This permits an outage at the stable endpoint. Zero is a minimum healthy percentage,
not a general requirement for AWS to stop tasks first. Floci does not implement the
full percentage-based deployment scheduler.

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566
export AWS_DEFAULT_REGION=us-east-1
export AWS_ACCESS_KEY_ID=test
export AWS_SECRET_ACCESS_KEY=test

# Create a cluster
aws ecs create-cluster --cluster-name my-cluster \
  --endpoint-url $AWS_ENDPOINT_URL

# Register a task definition
aws ecs register-task-definition \
  --family my-task \
  --container-definitions '[
    {
      "name": "app",
      "image": "nginx:latest",
      "cpu": 256,
      "memory": 512,
      "essential": true,
      "portMappings": [{"containerPort": 80, "protocol": "tcp"}]
    }
  ]' \
  --requires-compatibilities FARGATE \
  --cpu 256 --memory 512 \
  --network-mode awsvpc \
  --endpoint-url $AWS_ENDPOINT_URL

# Run a task
aws ecs run-task \
  --cluster my-cluster \
  --task-definition my-task \
  --launch-type FARGATE \
  --endpoint-url $AWS_ENDPOINT_URL

# Create a service
aws ecs create-service \
  --cluster my-cluster \
  --service-name my-service \
  --task-definition my-task \
  --desired-count 1 \
  --launch-type FARGATE \
  --endpoint-url $AWS_ENDPOINT_URL

# List running tasks
aws ecs list-tasks --cluster my-cluster \
  --endpoint-url $AWS_ENDPOINT_URL

# Stop a task
aws ecs stop-task \
  --cluster my-cluster \
  --task <task-arn> \
  --endpoint-url $AWS_ENDPOINT_URL

# Delete a service
aws ecs delete-service \
  --cluster my-cluster \
  --service my-service \
  --force \
  --endpoint-url $AWS_ENDPOINT_URL
```

## Java SDK Example

```java
EcsClient ecs = EcsClient.builder()
    .endpointOverride(URI.create("http://localhost:4566"))
    .region(Region.US_EAST_1)
    .credentialsProvider(StaticCredentialsProvider.create(
        AwsBasicCredentials.create("test", "test")))
    .build();

// Create cluster
ecs.createCluster(r -> r.clusterName("my-cluster"));

// Register task definition
ecs.registerTaskDefinition(r -> r
    .family("my-task")
    .containerDefinitions(c -> c
        .name("app")
        .image("nginx:latest")
        .cpu(256)
        .memory(512)
        .essential(true))
    .requiresCompatibilities(Compatibility.FARGATE)
    .cpu("256")
    .memory("512")
    .networkMode(NetworkMode.AWSVPC));

// Run a task
RunTaskResponse response = ecs.runTask(r -> r
    .cluster("my-cluster")
    .taskDefinition("my-task")
    .launchType(LaunchType.FARGATE)
    .count(1));

String taskArn = response.tasks().get(0).taskArn();
```

## Cleanup after partial teardown

With security-group enforcement, a stopped task's attachment becomes `DELETED` only after its captured ENI cleanup completes. A failed protected-helper removal retains the task's original cleanup, so a later release of the task, or the background retry of the helper removal, finishes the ENI release in the task's own account and region. Until then the ENI stays reserved for that task, and a state reset is refused. This progress is local to the running process.
