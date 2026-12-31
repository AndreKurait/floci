# Auto Scaling

Floci implements the EC2 Auto Scaling API — stored-state management for launch configurations, auto scaling groups, lifecycle hooks, and scaling policies, plus a real capacity reconciler that launches and terminates EC2 instances to maintain desired capacity.

**Protocol:** Query — `POST /` with `Action=` form parameter, credential scope `autoscaling`

**XML namespace:** `http://autoscaling.amazonaws.com/doc/2011-01-01/`, as declared by the AWS service model.

A boolean parameter that Floci reads takes `true`, `false`, `1` or `0`. Any other value is refused with `MalformedInput`
before the request changes anything.

**ARN formats:**

- `arn:aws:autoscaling:<region>:<account>:autoScalingGroup:<uuid>:autoScalingGroupName/<name>`
- `arn:aws:autoscaling:<region>:<account>:launchConfiguration:<uuid>:launchConfigurationName/<name>`
- `arn:aws:autoscaling:<region>:<account>:scalingPolicy:<uuid>:autoScalingGroupName/<group>:policyName/<name>`
- `arn:aws:autoscaling:<region>:<account>:scheduledUpdateGroupAction:<uuid>:autoScalingGroupName/<group>:scheduledActionName/<name>`

A scaling policy's or scheduled action's id is minted when it is created and kept when it is
updated, so a CloudWatch alarm or a stack naming its ARN keeps naming it. One stored before this
format was used keeps its earlier ARN.

## Supported Operations (62 total)

### Launch Configurations

| Operation | Notes |
|---|---|
| `CreateLaunchConfiguration` | Stores template: `ImageId`, `InstanceType`, `KeyName`, `SecurityGroups`, `UserData`, `IamInstanceProfile`, `InstanceMonitoring`, `BlockDeviceMappings`, `MetadataOptions`, `EbsOptimized`, `KernelId`, `RamdiskId`, `PlacementTenancy`. The group's instances have detailed monitoring unless `InstanceMonitoring` is `false`. |
| `DescribeLaunchConfigurations` | Filtered by name list; returns all if no filter |
| `DeleteLaunchConfiguration` | Removes the named launch configuration |

### Auto Scaling Groups

| Operation | Notes |
|---|---|
| `CreateAutoScalingGroup` | Creates a group with min/max/desired capacity, AZs, tags, launch configuration, `InstanceId`, launch template, or mixed instances policy; starts capacity reconciliation loop |
| `DescribeAutoScalingGroups` | Filtered by name list and by `Filters` (`tag:<key>`, `tag-key`, `tag-value`; values ORed, filters ANDed); `MaxRecords`/`NextToken` paging; includes current instance list with lifecycle state and mixed instances policy shape when configured |
| `UpdateAutoScalingGroup` | Updates capacity bounds, cooldown, launch source, AZs. A new minimum or maximum size without a `DesiredCapacity` becomes the desired capacity of a group that does not keep it. Sizes that exclude each other are refused here and on create |
| `DeleteAutoScalingGroup` | Answers once the group is `Delete in progress`. `ForceDelete=true` then terminates all instances, and the group is gone when they are `terminated`, except in an [EKS nodegroup's group](eks.md#auto-scaling-group) |
| `DescribeTags` | Group tags; filters `auto-scaling-group`, `key`, `value`, `propagate-at-launch` (values ORed, filters ANDed); `MaxRecords`/`NextToken` paging |
| `CreateOrUpdateTags` | Creates or updates group tags and their propagate-at-launch setting |
| `DeleteTags` | Removes named group tags |
| `EnableMetricsCollection` | Records the named group metrics, or all 20 when none are named, as `EnabledMetrics` on `DescribeAutoScalingGroups`. `Granularity` is required and must be `1Minute`; an unknown metric name raises `ValidationError`. No metrics are published to CloudWatch |
| `DisableMetricsCollection` | Removes the named metrics from `EnabledMetrics`, or all of them when none are named. A group with no metrics enabled describes an empty `EnabledMetrics`, as on AWS |

Force-deleting a group sets its minimum, maximum and desired capacity to zero. The members leave the load balancers
before their termination. The request does not wait for any of that, as on AWS: the group stays, as `Delete in
progress`, until all its instances are `terminated`, those in standby and those just launched included. Floci skips
instances that EC2 reports as already gone. If a termination fails, a `Failed` scaling activity and the log say why,
once for each reason, and Floci tries again within seconds, also after a restart. A group that an earlier version of
Floci left as `Delete in progress` after a failure stays as it is, and can be changed, until it is deleted again.

An instance belongs to the group that launched it, or whose member it is. The group's name in its
`aws:autoscaling:groupName` tag alone does not end it with the group: an instance that an earlier group of the name
left behind stays. So does one that an earlier version of Floci launched and that never became a member. Without
`ForceDelete`, no instance ends: while a member, or another instance the group launched, still runs, the answer is
`ResourceInUse`.

Until the group is gone, its name is taken: `CreateAutoScalingGroup` answers `AlreadyExists`. A repeated deletion with
`ForceDelete=true` succeeds and changes nothing. Tags, policies, lifecycle hooks, notifications and metrics can still be
changed. What would change the group's sizes, instances, load balancers, processes, warm pool, scheduled actions or
instance refreshes is refused with a `ValidationError`. A CloudFormation stack that deletes the group waits until it is
gone, for 30 minutes at most.

`CreateAutoScalingGroup` accepts both `subnet-a,subnet-b` and
`subnet-a, subnet-b` in `VPCZoneIdentifier`. `DescribeAutoScalingGroups` returns the
comma-only form. This matches a live AWS comparison in `us-east-1` on October 12,
2026 at 17:30 UTC: two subnets, matching Availability Zones, one launch template
and zero capacity. Both groups had identical configuration except for name, ARN
and creation time. The SDK regression is
`compatibility-tests/sdk-test-python/tests/test_autoscaling_subnet_whitespace.py`.

When `AvailabilityZones` is omitted, group creation and subnet updates derive the
distinct zones from `VPCZoneIdentifier`. Updates without placement fields retain
the group's current subnet and zone selection.

By default, capacity reservation targets are limited to one reservation ID or one resource
group ARN. Multiple entries, including duplicates, return `ValidationError`;
mixing IDs and group ARNs returns a distinct validation message. These messages
match live AWS comparisons on November 2, 2026 in `us-east-1` and `eu-west-1`
for create, and `eu-west-1` for update, using zero desired capacity.
Rejected updates preserve the group's existing configuration.

To model a workload with a different direct-reservation limit, explicitly set
`floci.services.autoscaling.max-capacity-reservation-ids` (environment variable
`FLOCI_SERVICES_AUTOSCALING_MAX_CAPACITY_RESERVATION_IDS`) to a positive integer.
Zero and negative values are rejected at startup. The default is `1`. This
emulator setting does not reproduce account or service allowlisting, and an
increased value is not a claim of general AWS availability.
Resource-group ARN targets remain limited to one, and mixing target types is
always rejected. For accepted direct ID lists, scale-out and instance refresh
try the supplied reservations using EC2's zone, type, platform, tenancy and
capacity checks. `capacity-reservations-first` falls back to on-demand only after
all supplied targets lack matching capacity; `capacity-reservations-only` remains
under desired capacity until a target can satisfy the launch. Other EC2 errors
remain failures.

To restrict the increased limit to selected accounts and regions, set
`FLOCI_SERVICES_AUTOSCALING_MULTIPLE_CAPACITY_RESERVATION_SCOPES` to a
comma-separated list of exact `account-id/region` pairs, such as
`123456789012/us-east-1,123456789012/us-west-2`, alongside the increased limit.
Whitespace around each pair is ignored. All other scopes retain the one-ID limit.
With no scope list, the configured limit continues to apply throughout this emulator
deployment. Scope selection
uses the resolved request account and operation region; it adds no request
headers, grants no IAM permissions, and does not deploy AWS service principals.

When `AvailabilityZones` is omitted, group creation and subnet updates derive the
distinct zones from `VPCZoneIdentifier`. Updates without placement fields retain
the group's current subnet and zone selection. Zone derivation rejects missing
subnet IDs with `ValidationError` before changing an existing group or storing a
new one.

Scale-out follows the [AWS placement rules](https://docs.aws.amazon.com/autoscaling/ec2/userguide/auto-scaling-benefits.html):
choose the zone with the fewest active instances, then its subnet with the most
free IPv4 addresses. Declared subnets and actual EC2 placement take precedence
over stale group zone metadata. Exhausted IPv4 subnets are skipped when another
subnet has capacity. If all are full, EC2 reports the selected subnet's allocation
error. IPv6-only subnets do not require free IPv4 addresses. Retrying another zone
after a launch error and rebalancing without a capacity increase are not implemented.

AWS launch errors appear as failed scaling activities after preserving partial
launches. Repeated identical failures reuse the recorded activity, following the
scale-in behavior, and do not complete an instance refresh. Unexpected runtime
failures in ordinary scale-out, and save and cleanup failures, still propagate.
Refresh launch failures retain the original replacement attempt and appear as
failed scaling activities while other replacements can continue. Refresh and
ordinary launches share the same launch settings, including the block device mappings
of the launch template or launch configuration; accepted refresh launches keep their
recorded source identity. A launch template or launch configuration a CloudFormation
stack creates carries no block device mappings yet, so its instances get the AMI's
devices alone. `CreateLaunchConfiguration` refuses a block device mapping without a
`DeviceName`, or with a Boolean or integer member it cannot parse, and stores the rest as
given; the mappings are otherwise checked only when a group launches from the
configuration, by the checks `RunInstances` applies. Neither step applies the ranges the
Auto Scaling model sets for `VolumeSize`, `Iops` and `Throughput`, and the volume types a
launch accepts are EC2's, `io2` included. A mapping EC2 refuses, such as an invalid device
name or a snapshot that does not exist, fails that launch and is recorded as a failed
scaling activity.

An EBS mapping supplied by a launch configuration defaults `DeleteOnTermination` to
`true`, even when the AMI's mapping sets it to `false`. An explicit `false` in the
launch configuration keeps the volume after termination.

For groups configured only with Availability Zones, Floci preserves its unpinned
EC2 launch behavior and counts each member under the requested zone. This permits
real zones outside the local subnet catalog, such as `us-east-1d`; the underlying
EC2 instance can use a default subnet in a different zone.

### Tags

| Operation | Notes |
|---|---|
| `DescribeTags` | Returns stored group tags in the caller's account and region. Filters support `auto-scaling-group`, `key`, `value`, and `propagate-at-launch`, with AND across filters and OR across values. Names are case-insensitive; string values are case-sensitive. Boolean values accept case and surrounding whitespace. Empty `Values` ignores a valid filter; missing `Name` or `Values` raises `ValidationError`. `MaxRecords` defaults to 50 and accepts 1 to 100; `NextToken` continues the result |
| `CreateOrUpdateTags` | Creates or updates tags and their `PropagateAtLaunch` values |
| `DeleteTags` | Removes tags from the named group |

For tags sent with `CreateAutoScalingGroup` or `CreateOrUpdateTags`, an omitted
`PropagateAtLaunch` defaults to `true`. Explicit `true` and `false` values are
preserved. The [AWS Tag API reference](https://docs.aws.amazon.com/autoscaling/ec2/APIReference/API_Tag.html)
marks this field optional without documenting a default. Floci's default for both
actions is an inferred compatibility choice, not an AWS-documented default.
Existing tags whose omitted flag was stored as `false` remain
`false`; stored flags are not automatically migrated. A later `CreateOrUpdateTags`
replaces the value and flag for that tag, so omitting the flag on an update sets
it to `true`. Group and tag writes do not automatically retag existing instances.
A later `AttachInstances` operation applies the propagated group tags as
described below.

### Instance Management

| Operation | Notes |
|---|---|
| `DescribeAutoScalingInstances` | Returns all ASG-tracked instances with their group name, lifecycle state and health status. Health is in capitals here: `HEALTHY`, as the AWS samples show, and `UNHEALTHY` by the same rule. `DescribeAutoScalingGroups` reports `Healthy` or `Unhealthy` |
| `SetInstanceHealth` | Marks an instance. An `Unhealthy` one in service is terminated and replaced at once, also when it is protected from scale-in or `HealthCheck` is suspended; suspending `ReplaceUnhealthy` or `Terminate` keeps it until the process is resumed. Unless `ShouldRespectGracePeriod` is `false`, the call has no effect within the group's `HealthCheckGracePeriod` after the instance came into service |
| `SetInstanceProtection` | Enables or disables scale-in protection for named instances in a group |
| `SetDesiredCapacity` | Queues capacity reconciliation; Classic draining can postpone termination. With `HonorCooldown`, a group within its default cooldown answers `ScalingActivityInProgress` and keeps its size |
| `LaunchInstances` | Launches `RequestedCapacity` instances at once in the zone or subnet the request names, returns their IDs and raises desired capacity by what was launched. A launch EC2 refuses is returned in `Errors` |
| `AttachInstances` | Attaches existing EC2 instances to a group; waits for configured load-balancer registration before `InService`. Refuses the whole batch with `ValidationError` when an instance already belongs to a group |
| `DetachInstances` | Detaches instances from a group; optionally decrements desired capacity |
| `EnterStandby` | Preserves membership while removing traffic and excluding the instances from active capacity; optionally decrements desired capacity within the group's minimum |
| `ExitStandby` | Restores traffic and `InService` state; increments desired capacity within the group's maximum |
| `TerminateInstanceInAutoScalingGroup` | Terminates a specific instance; optionally decrements desired capacity, refused with `ValidationError` for a group at its minimum size |
| `EnterStandby` | Moves `InService` instances to `EnteringStandby` and returns one `InProgress` activity (progress 50) per instance; the reconciler deregisters them from the group's target groups and Classic Load Balancers and sets `Standby` within 10 s. `ShouldDecrementDesiredCapacity=true` lowers desired capacity by the number of instances, refused with `ValidationError` below `MinSize`; `false` keeps it, so the group launches replacements |
| `ExitStandby` | Moves `Standby` instances to `Pending`, raises desired capacity by the number of instances (refused with `ValidationError` above `MaxSize`) and returns one `PreInService` activity (progress 30) per instance; the reconciler registers them with the group's load balancers and sets `InService` within 10 s |
| `SuspendProcesses` | Records suspended scaling processes (empty list suspends all); reported back by `DescribeAutoScalingGroups`. A name that is no process is refused with `ValidationError`, also by `ResumeProcesses`. `FLOCI_SERVICES_AUTOSCALING_ADDITIONAL_SCALING_PROCESSES` names more to take, which are recorded only |
| `ResumeProcesses` | Clears suspended processes (empty list resumes all) |

Standby transitions complete asynchronously through the reconciler. Entering standby
preserves the EC2 instance and its group tags. See the lifecycle and capacity rules below.

`TerminateInstanceInAutoScalingGroup` returns an `InProgress` activity. Poll its ID in
the `ActivityIds` filter of `DescribeScalingActivities` for the reconciliation outcome. The activity remains pending
while Classic connections drain and survives storage reloads. An EC2 termination failure
completes that request as `Failed`; deleting the group cancels a pending request.
An explicit request can take over a refresh selection, including a paused refresh.
Repeating an accepted scale-in request is rejected without decrementing capacity again.

`CreateAutoScalingGroup` defaults an omitted tag `PropagateAtLaunch` to `true`;
an explicit `false` keeps that tag on the group. `CreateOrUpdateTags` requires the
flag on every tag, including existing tags. If any flag is omitted, the request
returns `ValidationError` before changing any tags in that batch. `DeleteTags`
allows the flag to be omitted.

Member instances carry the tags the
[EC2 instance tagging lifecycle](https://docs.aws.amazon.com/autoscaling/ec2/userguide/ec2-auto-scaling-tagging.html#tag-lifecycle)
describes. An instance the group launches gets its launch template's instance tags, then the
group's `PropagateAtLaunch` tags, which win a key both set, then `aws:autoscaling:groupName` with
the group's name. Its volumes and network interfaces get the launch template's tags for their type; the
group's are not propagated to them. See [Tags](#tags) for Floci's omitted-flag default and stored-tag
behavior.
`AttachInstances` adds the same group tags and `aws:autoscaling:groupName`,
overwriting existing tags with the same keys. `DetachInstances` removes only
`aws:autoscaling:groupName`, and only while it names the group being detached from.

`LaunchInstances` follows the
[user guide](https://docs.aws.amazon.com/autoscaling/ec2/userguide/launching-instances-synchronous-provisioning.html).
The group needs a launch template and, with several zones, the request has to name one. A repeat of a
`ClientToken` within 8 hours gets the first answer and launches nothing, and the same token with other
parameters is refused with `IdempotentParameterMismatch`. A repeat of a request that was cut short takes over
the instances it had launched. A group whose `OnDemandPercentageAboveBaseCapacity` is 0 gets Spot Instances
from this call, while the instances Floci adds to reach desired capacity are always On-Demand. With `retry-with-group-configuration`, a launch
that fails for lack of capacity raises desired capacity by the whole request, so the reconciler goes on
trying. `RequestedCapacity` always counts instances, also in a group with a `WeightedCapacity`, because
Floci does not weigh a group's capacity.

Attachment checks EC2 existence, running state and the group's effective Availability
Zones before changing tags or membership. A different subnet or VPC in a matching
zone is accepted. Repeated IDs count once toward desired capacity. Suspended Launch
or capacity above the maximum rejects the attachment.
When the group names target groups or Classic load balancers, attached instances
remain `Pending` until registration succeeds. Failed registrations retry through
reconciliation, including after a storage reload. Groups without load balancers
complete attachment immediately.

Detach validates the whole batch before deleting membership tags or refresh ownership.
Missing members, Pending or Detaching members, and a decremented desired capacity below
the minimum are rejected. Retained lifecycle states require
`ShouldDecrementDesiredCapacity=false`, as the
[DetachInstances API](https://docs.aws.amazon.com/autoscaling/ec2/APIReference/API_DetachInstances.html)
specifies. Selected refresh originals remain detachable while their EC2
instances are still running, including refreshes stored before replacement ownership
was recorded. A missing EC2 original produces the same lifecycle `ValidationError`
as a terminated original. Detachment completes synchronously; Floci does not
reproduce AWS's asynchronous Detaching transition.

Group deletion retains a `Delete in progress` entry until child cleanup finishes.
If a storage operation fails, a deletion with `ForceDelete` is tried again, and one
without it can be retried; reconciliation does not launch replacement instances for
the retained deleting group.

### Standby

`DescribeAutoScalingInstances` includes the required `AutoScalingGroupName` and reports
`HEALTHY` or `UNHEALTHY`. Group instance descriptions and `SetInstanceHealth` keep
`Healthy` and `Unhealthy`, matching the operation-specific AWS examples.

`EnterStandby` accepts up to 20 instances belonging to the named group, all in
`InService`. It starts one `InProgress` activity per instance and moves each through
`EnteringStandby` to `Standby`. The reconciler deregisters each instance from the
group's target groups and Classic Load Balancers before completing its transition.
With `ShouldDecrementDesiredCapacity=true`, desired capacity decreases by the number
of selected instances. Otherwise, desired capacity stays unchanged and replacement
capacity is launched.

`ExitStandby` accepts only `Standby` members and rejects requests while `Launch`
is suspended. It increments desired capacity and starts a `PreInService` activity
for each returning instance. Instances wait in
`Pending` until EC2 is running and load-balancer registration succeeds, then return
to `InService`. Both operations validate the entire batch and the resulting minimum
and maximum capacity bounds before changing group state.

Standby members remain in the group without health checks or automatic replacement.
Their health status remains the same while on standby. An instance marked `Unhealthy`
there, whatever the grace period, is replaced after it returns to service. A stopped or terminated
instance is checked when it exits standby and replaced; a stopped instance is
terminated before its membership is removed. Transitions and their activities
survive storage reloads. Registration failures are retried, while references to
deleted load balancers or target groups are ignored. Superseding termination,
group deletion or instance refresh completes the pending activity as `Cancelled`.
As in AWS, suspending `Terminate` protects `InService` instances, not instances
that fail to resume from standby. See the AWS
[suspension considerations](https://docs.aws.amazon.com/autoscaling/ec2/userguide/suspend-resume-considerations.html).

Standby transitions remove target registrations immediately and do not wait for
connection draining before reporting `Standby`. See the AWS
[standby guide](https://docs.aws.amazon.com/autoscaling/ec2/userguide/as-enter-exit-standby.html)
for the lifecycle and capacity rules.

Standby follows the
[user guide](https://docs.aws.amazon.com/autoscaling/ec2/userguide/as-enter-exit-standby.html).
A member in `EnteringStandby` or `Standby` does not count toward desired capacity, including when
`AttachInstances` raises desired capacity to the group's size, and is never chosen for scale-in or
instance refresh. `StartInstanceRefresh` leaves such members alone whatever its `StandbyInstances`
preference says, as AWS does for `Ignore`; AWS's default, `Wait`, and `Terminate` are not
implemented. A member keeps its health status in standby and when it returns to service, and stays
in the group even when its EC2 instance stops or terminates. If it did, the member fails the health
check AWS runs when it exits standby: Floci terminates the instance if EC2 still has it, records
AWS's `Terminating EC2 instance` activity, and the group launches a replacement.

Each move's activity carries the description and cause AWS writes and completes as `Successful` in
`DescribeScalingActivities` when the instance reaches `Standby` or `InService`. It completes as
`Cancelled` when the instance is terminated first, fails that health check, is replaced by an
instance refresh on its way back to service, or when the group is deleted. `DetachInstances` refuses
an instance whose move is still in progress, such as one in `EnteringStandby` or `Pending` on its way
back, with `The instance <id> is not in InService or Standby.`, AWS's answer for a state it does not
detach; Floci does not refuse the other such states yet. Standby completion does not wait for connection
draining and does not write the activity's `Details` member.

### Automatic EventBridge success events

Auto Scaling sends `EC2 Instance Launch Successful` and
`EC2 Instance Terminate Successful` events with source `aws.autoscaling` to the
group's default EventBridge bus. Rules and SQS targets receive the documented
EventBridge envelope, including the owning account and Region, group and instance
ARNs, instance ID, group name, placement and scaling activity metadata.

Launch events follow a newly launched instance reaching `InService`. Desired
capacity changes, instance termination and replacement, instance refresh, failed
standby returns and group deletion use their native instance lifecycle paths.
Attaching an existing instance or returning it from standby does not publish a new
launch event. Each instance that EC2 ends for the group has one termination event,
also when the request then fails for another instance or because the network routes
did not follow. For container-backed instances it waits for verified native container
teardown. An instance that keeps running or whose teardown is incomplete has none.

Delivery is best effort through a bounded in-memory queue. Events pending when
Floci stops are discarded. This does not implement unsuccessful scaling events,
termination lifecycle events or warm-pool movement events; the launch lifecycle action event is described with
[lifecycle hooks](#notification-targets). Existing load-balancer registration behavior is unchanged; these events do
not establish application or load-balancer health.

The SDK coverage consumes actual SQS messages through default-bus rules and tests
account and Region isolation. A separate native EC2 test checks container absence
when the termination message is received. The event shapes follow the
[AWS Auto Scaling event reference](https://docs.aws.amazon.com/autoscaling/ec2/userguide/ec2-auto-scaling-event-reference.html)
and [EventBridge integration guide](https://docs.aws.amazon.com/autoscaling/ec2/userguide/automating-ec2-auto-scaling-with-eventbridge.html).

### Replacing Unhealthy Instances

Auto Scaling replaces an `InService` instance that is `Unhealthy`, because
[a custom health check](https://docs.aws.amazon.com/autoscaling/ec2/userguide/set-up-a-custom-health-check.html)
marked it or its [EC2 status checks](ec2.md#instance-status-checks) fail: it deregisters the instance from the group's load balancers, terminates it, records
a `Terminating EC2 instance` activity with AWS's cause, `At <time> an instance was taken out of service
in response to a user health-check.` or `... in response to an EC2 instance status check failure.`, and launches a replacement. Scale-in protection makes no
difference, as on AWS. The instance leaves the group the way a scaled-in one does, so it waits for Classic
connection draining and a termination EC2 refuses is retried.

- The grace period starts when the instance enters `InService`: after its launch, after `AttachInstances`
  and after a return from standby. An instance saved by an older Floci version has no recorded time and
  counts as past its grace period.
- With `ReplaceUnhealthy` or `Terminate` suspended, the group goes on listing the instance as `Unhealthy`
  and replaces it when neither is suspended any more. With `Launch` suspended, the instance is terminated
  and its replacement waits. Marks set with `SetInstanceHealth` count while `HealthCheck` is suspended.
- A mark on an instance the group is still launching is lost: it enters service as `Healthy`.

An instance whose [status checks fail](https://docs.aws.amazon.com/autoscaling/ec2/userguide/health-checks-overview.html)
becomes `Unhealthy` under these conditions:

- It fails three checks in a row, one a minute. AWS documents that it waits a few minutes and gives no number; three is
  Floci's choice.
- It still fails when the group is about to mark it. An instance that was repaired, rebooted or stopped since its last
  check stays, and so does one for which Docker gives no answer. Failed checks count for 90 seconds, so that none of
  before a pause of Floci or an outage of Docker does.
- It is in service, its grace period is over and `HealthCheck` is not suspended. An instance in standby stays.
- As on AWS, the group replaces up to 10 percent of its desired capacity at a time, and at least one instance. Instances
  that are missing, being replaced or within the group's `DefaultInstanceWarmup` count towards that. An
  `InstanceMaintenancePolicy`, which changes the 10 percent on AWS, does not on Floci.
- Other than on AWS, a minute in which all of several instances that Floci runs fail at once does not count. Where Floci
  runs a single instance, that one is replaced, also when it was paused by hand.

The mark stays when the instance recovers, as on AWS. While `ReplaceUnhealthy` or `Terminate` is suspended,
`SetInstanceHealth` with `Healthy` takes it away; otherwise the instance is replaced when the process is resumed.

The replacement ends the instance with its volumes that have `DeleteOnTermination`. To pause a member for longer, put it in
standby or suspend `HealthCheck` first.

Floci does not mark instances `Unhealthy` from load balancer health checks.

### Instance Refresh

| Operation | Notes |
|---|---|
| `StartInstanceRefresh` | Starts replacement of group instances and returns a refresh ID |
| `DescribeInstanceRefreshes` | Returns refresh status and progress, with `MaxRecords`/`NextToken` paging |
| `CancelInstanceRefresh` | Ends the active refresh or rollback. Instances not replaced yet stay `InService`, the new ones stay too, and the group goes back to the launch template it had before the refresh. The refresh is `Cancelling` while a replacement is in flight, unless `WaitForTransitioningInstances` is `false` |
| `RollbackInstanceRefresh` | Replaces the instances the active refresh launched with ones from the group's previous launch template, then reports `RollbackSuccessful`. As in AWS, the refresh needs a `DesiredConfiguration` and the group a fixed launch template version and an AMI ID |

### Launch Before Terminate

A group replaces an instance by launching first and terminating after when its `InstanceMaintenancePolicy` has a
`MinHealthyPercentage` of 100 and a `MaxHealthyPercentage` above it. A group with no policy does so when the
account setting `launchBeforeTerminate` is `enabled`, as if it had 100 and 110. The replaced instance stays until
its replacement is `InService`, and the group goes above its desired capacity by the maximum percentage, at least
one instance, even past `MaxSize`. This applies to a member marked with `SetInstanceHealth` and to a `Rolling`
instance refresh, whose own `Preferences` come first; there, a minimum and maximum both set to 100 launch first
too, and a minimum alone takes the policy's maximum. While `Launch` is suspended nothing is replaced this way.
A refresh leaves out an instance moved to standby before its replacement was launched. When it is cancelled, an
instance whose replacement is already launched is still replaced, in the background with
`WaitForTransitioningInstances` set to `false`; a rollback keeps the instance and terminates the replacement.

Any other group terminates first and all at once: the percentages of its policy are not followed. An instance that
no longer runs is always removed before its replacement is launched. Floci does not replace instances for
`MaxInstanceLifetime` or to rebalance zones, so the setting has no effect there.

### Instance Refresh Recovery

New instance refreshes retain the selected instances and their replacement progress
across persistent, hybrid, and WAL storage reloads. Suspending `InstanceRefresh`,
`Launch`, or `Terminate` pauses refresh replacements; resuming those processes lets
the refresh continue. A failed replacement launch remains part of the refresh, so
ordinary desired-capacity reconciliation does not bypass the pause. Explicit
`TerminateInstanceInAutoScalingGroup` requests still run, and independent capacity
increases can proceed while only `InstanceRefresh` is suspended. Paused original
instances keep their target-group registrations until replacement resumes.
Explicitly detached instances leave refresh ownership and are not adopted again
when the refresh resumes. Recovery of an accepted EC2 launch keeps the source
identity recorded for that attempt even if the group configuration has changed.
Older attempts without a recorded source use the available EC2 instance metadata
without assigning the current launch template to the recovered instance.

Beyond launching first, this does not implement rolling health-percentage limits, checkpoints, bake time or
`AutoRollback`: a refresh rolls back only through `RollbackInstanceRefresh`.
Refreshes saved by older versions without replacement ownership
retain the previous reconciliation behavior. Storage reload coverage does not
imply an atomic transaction spanning Auto Scaling and EC2 after a process crash.

`Preferences.StandbyInstances` is stored and reported but not applied: refresh
always excludes `Standby` members, including when `Wait` (the AWS default) or
`Terminate` is requested. See AWS's
[refresh preferences](https://docs.aws.amazon.com/autoscaling/ec2/APIReference/API_RefreshPreferences.html).

### Load Balancer Attachment

| Operation | Notes |
|---|---|
| `AttachLoadBalancerTargetGroups` | Attaches ELB v2 target group ARNs and registers the group's `InService` instances with the ones it adds, as AWS does; the reconciler registers each later instance as it comes into service |
| `DetachLoadBalancerTargetGroups` | Detaches target groups and deregisters the group's instances from them, as AWS does; a target group already deleted is detached all the same. An EKS nodegroup's node stays registered with a target group another nodegroup's group still has attached |
| `DescribeLoadBalancerTargetGroups` | Lists target groups attached to a group |
| `AttachLoadBalancers` | Attaches Classic Load Balancers by name and registers the group's `InService` instances with the ones it adds, as AWS does; the reconciler registers each later instance as it comes into service. Floci runs no Classic data plane ([Classic ELB](elb-classic.md)) |
| `DetachLoadBalancers` | Detaches Classic Load Balancers and deregisters the group's instances from them, as AWS does; a load balancer already deleted is detached all the same. An EKS nodegroup's node stays registered with a load balancer another nodegroup's group still has attached |
| `DescribeLoadBalancers` | Lists classic ELBs attached to a group |

### Traffic Sources

| Operation | Notes |
|---|---|
| `AttachTrafficSources` | Unified elb/elbv2/vpc-lattice attachment API; stored per identifier with its type. The group's `InService` instances are registered with an `elbv2` or `elb` source it adds, as with a target group or a Classic Load Balancer |
| `DetachTrafficSources` | Removes a traffic source by identifier, deregistering the group's instances from an `elbv2` or `elb` source |
| `DescribeTrafficSources` | Lists attached sources, optionally filtered by type; every source reports `InService` |

### Lifecycle Hooks

| Operation | Notes |
|---|---|
| `PutLifecycleHook` | Creates or updates a hook: `LifecycleTransition`, `DefaultResult`, `HeartbeatTimeout`, `NotificationTargetARN`, `RoleARN`, `NotificationMetadata`. An empty `NotificationTargetARN` removes the target. A hook with an SNS topic or SQS queue target sends it a test notification first; see below |
| `DescribeLifecycleHooks` | Lists hooks for a group |
| `DeleteLifecycleHook` | Removes a hook |
| `CompleteLifecycleAction` | Signals `CONTINUE` or `ABANDON` for a pending lifecycle action |
| `RecordLifecycleActionHeartbeat` | Extends the heartbeat timeout for an in-progress lifecycle action |

Launch hooks keep a newly running EC2 host in `Pending:Wait`. Waiting hosts count
toward desired capacity and are not registered with the group's load balancers.
Every launch hook must complete with `CONTINUE` before the host moves through
`Pending:Proceed` to `InService`. An `ABANDON` result terminates the host and lets
ordinary capacity reconciliation replace it.

Completion and heartbeat calls identify an active action by its hook and either
instance ID or action token. Heartbeats extend the captured timeout, bounded by
48 hours or 100 heartbeat periods, whichever is smaller. An expired action uses
its captured `DefaultResult`; later hook updates do not rewrite actions already
in progress. Deleting a launch hook abandons its outstanding actions. Action
tokens, deadlines and results are stored with the owning instance.

CodeDeploy installs and completes managed launch hooks for its attached deployment
groups; see [Auto Scaling launch deployments](codedeploy.md#auto-scaling-launch-deployments).
Termination lifecycle actions are not implemented yet.

#### Notification targets

A hook's `NotificationTargetARN` can name an SNS topic or an SQS queue in the group's
Region, and `RoleARN` the role Auto Scaling assumes to send to it. When
`PutLifecycleHook` names a target, Floci sends the test notification before it stores
the hook, as the role: `Service`, `Time`, `RequestId`, `Event`
(`autoscaling:TEST_NOTIFICATION`), `AccountId`, `AutoScalingGroupName` and
`AutoScalingGroupARN`, as the
[Auto Scaling user guide](https://docs.aws.amazon.com/autoscaling/ec2/userguide/prepare-for-lifecycle-notifications.html)
lists them. An SNS topic receives them as `Key: value` lines, and an SQS queue as a JSON
object with the same members. A request that updates only the role or only the target
tests the pair the hook will have. A target or role that fails the test leaves the hook
as it was and answers `ValidationError`, naming the reason.

The test fails when the target is not in the group's Region or does not exist, or
refuses the message. With [IAM enforcement](iam.md) on, it also fails when the role is
not in the group's account, does not trust `autoscaling.amazonaws.com`, or is not
allowed `sns:Publish` on the topic or `sqs:SendMessage` and `sqs:GetQueueUrl` on the
queue, and when the target's KMS key does not allow the role. A target that is neither a
topic nor a queue, such as a Lambda function, is stored without a test and is not sent to.

When an instance enters `Pending:Wait` for a launching hook, Floci sends the hook's target
the launching message, in the same two forms: `Service`, `Time`, `RequestId`, `Origin`
(`EC2`), `Destination` (`AutoScalingGroup`), `LifecycleActionToken`, `AccountId`,
`AutoScalingGroupName`, `LifecycleHookName`, `EC2InstanceId`, `LifecycleTransition`
(`autoscaling:EC2_INSTANCE_LAUNCHING`) and, when the hook has metadata,
`NotificationMetadata`. The token is the one `CompleteLifecycleAction` accepts for the
instance. The role and the key are checked again when the message goes out. Delivery is
best effort through a bounded in-memory queue: a refused or failed message is logged, the
instance stays in `Pending:Wait` until the hook completes or times out, and messages
pending when Floci stops are discarded.

Every launching hook also puts an `EC2 Instance-launch Lifecycle Action` event, with source
`aws.autoscaling`, on the group's default EventBridge bus, whether or not it has a target.
Its only resource is the group's ARN, and its detail holds `LifecycleActionToken`,
`AutoScalingGroupName`, `LifecycleHookName`, `EC2InstanceId`, `LifecycleTransition`,
`NotificationMetadata` when set, `Origin` and `Destination`, as the
[Auto Scaling event reference](https://docs.aws.amazon.com/autoscaling/ec2/userguide/ec2-auto-scaling-event-reference.html)
shows them. It is delivered best effort like the success events above. A termination hook
is stored but never acted on, so it sends no message and no event.

### Scaling Policies

| Operation | Notes |
|---|---|
| `PutScalingPolicy` | Creates or updates a policy: `SimpleScaling` fields, `StepScaling` with its step adjustments, `TargetTrackingScaling` with predefined metric, target value, and estimated warmup, or `PredictiveScaling` with its configuration; answers `PolicyARN` and an empty `Alarms` list, since Floci creates no CloudWatch alarm for a policy |
| `DescribePolicies` | Lists policies filtered by group or policy name, including stored target tracking and predictive scaling configuration |
| `GetPredictiveScalingForecast` | Returns the hourly load and capacity forecast of a predictive scaling policy, `NaN` for an hour with no forecast |
| `ExecutePolicy` | Applies a simple or step policy to the group's desired capacity, within `MinSize` and `MaxSize`. `HonorCooldown` refuses a simple policy with `ScalingActivityInProgress` during the cooldown of the policy that last changed the capacity, or the group's default when it has none or something else did. A disabled policy is refused |
| `DeletePolicy` | Removes the scaling policy named by ARN, or by name on the group `AutoScalingGroupName` names, in the request's region |

Predictive scaling policies forecast but don't scale: `ForecastAndScale` changes no capacity. The forecast is made
from the load metric's CloudWatch data at each request, as
[Application Auto Scaling](applicationautoscaling.md) makes it, and its values are Floci's own because AWS does not
publish how it forecasts. It needs 24 hours of data and reaches 48 hours ahead. Floci publishes no
`AWS/EC2` metric for a group, so that data has to be put, with the dimension `AutoScalingGroupName`. A
load metric given as a math expression has no values. `UpdateTime` is left out while every value is `NaN`. The rules the
API reference only describes (one metric specification, a metric pair or a load and a scaling metric,
`MaxCapacityBuffer` only with `IncreaseMaxCapacity`, the configuration only and always with the
`PredictiveScaling` type) are refused in Floci's own words.

### Scheduled Actions

| Operation | Notes |
|---|---|
| `PutScheduledUpdateGroupAction` | Creates or updates a schedule: recurrence, time zone, start/end time, capacity bounds |
| `DescribeScheduledActions` | Lists scheduled actions filtered by group or action name |
| `DeleteScheduledAction` | Removes a scheduled action; an unknown name raises `ValidationError` |
| `BatchPutScheduledUpdateGroupAction` | Writes up to 50 actions; those refused come back in `FailedScheduledUpdateGroupActions` and the others are stored |
| `BatchDeleteScheduledAction` | Removes up to 50 actions; unknown names come back in `FailedScheduledActions` |

An action's cron expression, IANA time zone and end time are checked when it is written, two actions of a
group cannot share a start time, and a group has at most 125 actions. Actions are stored and listed; Floci
does not run them.

### Notifications

| Operation | Notes |
|---|---|
| `PutNotificationConfiguration` | Sets the notification types an SNS topic is told of, replacing that topic's earlier ones, and sends the topic a test message. The topic must exist; a group has at most 10 |
| `DescribeNotificationConfigurations` | One entry per topic and type, filtered by group name; `MaxRecords`/`NextToken` paging |
| `DeleteNotificationConfiguration` | Removes a topic from the group |

A group publishes to its topics when the reconciler launches or terminates an instance and when a launch or
termination fails. Each instance gets a message of its own, with the fields of AWS's messages. A failure that
repeats with the same error is sent once, as it is recorded once. An instance that stops before it comes into
service counts as a failed launch. A termination is told once the instance is gone, also of a group deleted with
`ForceDelete`, to the topics the group had when it began. The subjects of the two error types
(`Auto Scaling: launch error for group "<name>"` and `termination error`) are Floci's wording.

A message that cannot be published is logged and never fails the scaling, and those that wait when Floci stops are
discarded. A topic of another Region gets them in the Region its ARN names.

Auto Scaling publishes as the group's service-linked role: the `ServiceLinkedRoleARN` it was made with, else the
account's `AWSServiceRoleForAutoScaling`, which Floci makes when it is first needed. With IAM enforcement on, a
topic of another account
needs a policy that allows that role `sns:Publish`; without it the topic is refused as an invalid ARN, and a
topic whose policy changes later gets no more messages. A topic encrypted with a customer managed KMS key gets them
only while the key policy allows the role `kms:GenerateDataKey*` and `kms:Decrypt`. `IncludeManagedResources` has no effect, since Floci has
no groups with an `Operator`.

`NotificationConfigurations` of an `AWS::AutoScaling::AutoScalingGroup` sets the same topics from a template.

Floci stores scheduled actions and does not run them: no group changes its size at their time.

### Warm Pools

| Operation | Notes |
|---|---|
| `PutWarmPool` | Full replace per the wire model: omitted fields reset to defaults; `MaxGroupPreparedCapacity=-1` clears the value |
| `DescribeWarmPool` | Returns the stored configuration; also embedded in `DescribeAutoScalingGroups` per the AutoScalingGroup shape |
| `DeleteWarmPool` | Removes the configuration; idempotent when none exists |

### Activities

| Operation | Notes |
|---|---|
| `DescribeScalingActivities` | Returns the activity log for a group; activities recorded on scale-out and scale-in events |

The optional `ActivityIds` filter selects matching activities within the requested group,
account and region. Matches retain newest-first order, repeated IDs do not duplicate results,
and unknown IDs are ignored. Omitting the filter returns the full matching activity history.

### Metadata

| Operation | Notes |
|---|---|
| `DescribeTerminationPolicyTypes` | Returns the standard termination policy names |
| `DescribeAccountLimits` | Returns max group / config / instance limits |
| `DescribeLifecycleHookTypes` | Returns `autoscaling:EC2_INSTANCE_LAUNCHING` and `autoscaling:EC2_INSTANCE_TERMINATING` |
| `DescribeAdjustmentTypes` | Returns the four standard adjustment types |
| `DescribeMetricCollectionTypes` | Returns standard metric and granularity names |
| `DescribeAutoScalingNotificationTypes` | Returns all notification type names |
| `DescribeScalingProcessTypes` | Returns the nine scaling process names |
| `DescribeAccountSettings` | Returns `launchBeforeTerminate`, the only setting AWS documents, `disabled` until it is set |
| `PutAccountSetting` | Sets `launchBeforeTerminate` to `enabled` or `disabled` for the account's groups in the Region. AWS does not document the refusal of another name or value, so those are in Floci's own words |

## Suspended Process Reasons

`SuspendProcesses` records when each newly suspended process entered that state.
`DescribeAutoScalingGroups` returns `SuspensionReason` in the form
`User suspended at 2026-10-18T16:00:00Z`. Repeating a suspension preserves its
original time. Resuming a process removes its recorded time; suspending it again
starts a new interval.

Saved groups without a recorded suspension time still report the process name
and omit the optional reason. Floci does not invent a date for those existing
suspensions. A repeated suspension leaves an unknown time unknown until the
process is resumed and suspended again.

## Capacity reconciliation

Group changes enqueue reconciliation; a 10-second repair sweep catches pending transitions.
The reconciler keeps active capacity aligned with `DesiredCapacity`:

- **Scale-out**: calls `RunInstances` with the group's launch configuration; new instances are tracked as `Pending` until the EC2 state transitions to `running`, at which point they move to `InService` and are registered with all attached ELB v2 target groups.
- **Scale-in**: selects unprotected `InService` instances, persists them as `Terminating`, and deregisters them from target groups and Classic load balancers before terminating EC2.
- Activity records are written on each scale-out and scale-in event.
- **EKS nodegroups**: the group EKS keeps for a managed nodegroup is left alone. Its instance is the cluster's node, which the reconciler never launches, terminates or replaces, so attaching a target group to such a group registers the node at once and detaching it deregisters the node, and operations that would terminate, replace or move the node are refused. See the [EKS nodegroup Auto Scaling group](eks.md#auto-scaling-group).

For protected Classic frontends, scale-in, instance refresh and explicit
`TerminateInstanceInAutoScalingGroup` requests wait for actual proxy sessions to
finish or reach the configured drain deadline. Draining-disabled frontends close
existing sessions immediately. An instance waits for every attached Classic
balancer; an already drained peer can terminate independently.

Deregistration, drain-observation and EC2 termination failures retain membership
for retry. An instance that EC2 ends although the request fails leaves the group with
a successful activity. Selected scale-in members no longer count as active capacity and
cannot return to service when desired capacity increases. Selection survives
group storage reloads. Successful termination activities are recorded after
EC2 accepts termination. Standby completion, forced group deletion, ELB v2
deregistration delays and proxy-session recovery across process restarts remain
separate limitations.

`SuspendProcesses` pauses desired-capacity scale-out for `Launch` and scale-in for
`Terminate`. The desired count remains stored, and `ResumeProcesses` allows the
next reconciliation pass to continue toward it. Omitting process names suspends
or resumes all processes. Suspending another process does not pause these capacity
adjustments. Suspension and resumption wait for any desired-capacity adjustment already
in progress for that group, so a completed suspension cannot be bypassed by an earlier
reconciliation check.

New owned refresh replacements also pause for `InstanceRefresh`, `Launch`, or
`Terminate`, as described above. Explicitly requested termination and stale-instance
cleanup continue independently.
Suspending `ReplaceUnhealthy` or `Terminate` pauses
[replacing unhealthy instances](#replacing-unhealthy-instances).
Other suspended process names are stored and returned but do not pause their
associated activities.

## Launch Source Compatibility

New launch configurations preserve their original base64 user data when launching instances, including
binary and gzip payloads. Configurations derived from an instance retain its original encoding when
available. Existing stored configurations retain their previous interpretation because older records
mixed encoded input and decoded text; recreate a configuration to use byte-preserving launches.
When deriving a configuration from an instance, omitted and blank user-data overrides continue to
inherit the source instance's data. Creation checks the final selected data before saving: it must
pass the shared EC2 decoder's base64 and 16 KiB raw-data checks. The decoder also rejects malformed
gzip and expansion beyond 10 MiB; this is Floci's execution safety limit, not an AWS API limit.
Invalid marked data in an older saved configuration is contained as a launch failure so reconciliation
can still save the group and check refresh progress.

Direct and mixed launch templates retain the selected version's original user-data
encoding for instance attributes and metadata, including compressed and binary
payloads. Execution still uses decoded text. Older templates that store only
execution text retain that text through a UTF-8 fallback.

For direct and mixed launch templates, omitting the version selects `$Default`.
Explicit `$Default`, `$Latest`, and numeric versions keep their requested selection.
Image validation and instance-profile authorization use that same version selection, as does the check
that the caller may launch from the template: with [IAM enforcement](iam.md) on, who creates, updates or
refreshes a group with a launch template needs `ec2:RunInstances` on what it launches with, and
`ec2:CreateTags` for the tags the template gives. An update of nothing but `MinSize`, `MaxSize` and
`DesiredCapacity` needs neither. A condition on `aws:RequestTag/<key>` of `ec2:RunInstances`
reads the tags the instances get: the template's, with the group's `PropagateAtLaunch` tags over them.

Auto Scaling groups preserve either a launch configuration, a top-level launch template, or a `MixedInstancesPolicy`. These launch sources are mutually exclusive in create/update requests. A create request may instead name an EC2 `InstanceId`: Floci makes a launch configuration from that instance, as `CreateLaunchConfiguration` does, and names it after the group. The launch configuration copies the instance's image, instance type, key pair, security groups, user data, instance profile, and public IP setting (`AssociatePublicIpAddress`, from whether the instance was launched with one). When the request names neither `VPCZoneIdentifier` nor `AvailabilityZones`, the group takes the subnet and Availability Zone of the instance; naming either one keeps the request's own placement. Floci refuses the instance with `ValidationError`, before storing the group or its launch configuration, when it is not in the `running` state, when it already belongs to another Auto Scaling group, or when the image it was launched from no longer exists. An unknown instance fails with `InvalidInstanceID.NotFound`, and no launch configuration is left behind. When a mixed instances policy is supplied, Floci stores and returns:

- `LaunchTemplate.LaunchTemplateSpecification.LaunchTemplateId`
- `LaunchTemplate.LaunchTemplateSpecification.LaunchTemplateName`
- `LaunchTemplate.LaunchTemplateSpecification.Version`
- `LaunchTemplate.Overrides.member.N.InstanceType`
- `LaunchTemplate.Overrides.member.N.WeightedCapacity`
- `LaunchTemplate.Overrides.member.N.InstanceRequirements`
- `InstancesDistribution.OnDemandBaseCapacity`
- `InstancesDistribution.OnDemandPercentageAboveBaseCapacity`
- `InstancesDistribution.SpotAllocationStrategy`

An override selects instance types either by name or by attribute. Setting both `InstanceType` and
`InstanceRequirements` on the same override raises `ValidationError`, matching AWS. An override that
specifies `InstanceRequirements` must specify both `VCpuCount` and `MemoryMiB`, the two members the
AWS model marks required on that shape, and raises `ValidationError` otherwise. Every member of the
`InstanceRequirements` shape round-trips except `BaselinePerformanceFactors`, which is accepted and
dropped.

`WeightedCapacity` must be an integer from 1 to 999 written in at most 32 characters, and once
one override sets it every override must, as the AWS model requires. Either rule raises
`ValidationError` otherwise.

A group uses attribute-based instance type selection when the mixed instances policy left in effect
by the request carries at least one launch template override with `InstanceRequirements`. On create
that is the policy the request supplies. On update it is the policy the request supplies, the stored
policy when the request names no launch source, or none when the request switches the group to a
launch configuration or a plain launch template.

## Optional Group Fields

`CreateAutoScalingGroup` and `UpdateAutoScalingGroup` both accept the fields below, and
`DescribeAutoScalingGroups` returns each one only when the group has a value for it. A group that
never set a field omits it from the response rather than reporting a default.

| Field | Notes |
|---|---|
| `DesiredCapacityType` | One of `units`, `vcpu`, `memory-mib`. Any other value raises `ValidationError`. AWS supports it for attribute-based instance type selection only, so `vcpu` and `memory-mib` raise `ValidationError` unless the effective mixed instances policy uses `InstanceRequirements`. `units` is the documented default and is always accepted |
| `CapacityRebalance` | Stored and echoed as a boolean |
| `MaxInstanceLifetime` | Seconds. Must be `0` or at least `86400`. `0` means no maximum and is echoed back as `0` |
| `DefaultInstanceWarmup` | Seconds. Pass `-1` to remove a value already set, after which the field is omitted again |
| `ServiceLinkedRoleARN` | Stored and echoed as given, 1 to 1600 characters. Floci does not check that the role exists, and a group that never set it omits it rather than reporting the default `AWSServiceRoleForAutoScaling` role |
| `InstanceMaintenancePolicy` | `MinHealthyPercentage` 0 to 100 and `MaxHealthyPercentage` 100 to 200, both required, at most 100 apart. `-1` on both clears a policy already set. Any other combination raises `ValidationError` |
| `AvailabilityZoneDistribution` | `CapacityDistributionStrategy` is one of `balanced-only`, `balanced-best-effort`, `reservations-then-balanced` |
| `CapacityReservationSpecification` | `CapacityReservationPreference` is one of `capacity-reservations-only`, `capacity-reservations-first`, `none`, `default`. `CapacityReservationTarget` (`CapacityReservationIds`, `CapacityReservationResourceGroupArns`) round-trips, accepts at most one ID or resource group ARN, and is rejected alongside `none`. Each ID is 1 to 255 characters of `[A-Za-z0-9-_/]` and each resource group ARN is 1 to 1600 characters |

Except for `CapacityReservationSpecification` and an `InstanceMaintenancePolicy` that
[launches before it terminates](#launch-before-terminate), these fields are stored and reported only.

The group capacity reservation preference applies to scale-out and replacement launches.
`default` or an omitted preference retains the launch template specification. `none` launches
without consuming reservations. `capacity-reservations-only` requires matching reserved capacity;
`capacity-reservations-first` falls back to unreserved On-Demand capacity on a capacity shortage.
An omitted group target inherits the template target; with neither target, matching open
reservations are eligible. Updating the group affects subsequent launches, not existing instances.
Missing or invalid targets do not trigger On-Demand fallback. Capacity reservation group targets
select matching available EC2 reservations from the group's members for each launch.

## Scaling Policy Compatibility

Target tracking policies preserve `TargetTrackingConfiguration` for predefined metrics. `DescribePolicies` returns `PredefinedMetricSpecification.PredefinedMetricType`, `TargetValue`, and `EstimatedInstanceWarmup` when present.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_AUTOSCALING_ENABLED` | `true` | Enable or disable the service |
| `FLOCI_SERVICES_AUTOSCALING_FORCE_DELETE_AWAITS_INSTANCES` | `false` | Let `DeleteAutoScalingGroup` with `ForceDelete` answer only once none of the group's instances uses a network interface any more. See [requests that wait for instances](#requests-that-wait-for-instances) |
| `FLOCI_SERVICES_AUTOSCALING_UPDATE_AWAITS_INSTANCES` | `false` | Let `UpdateAutoScalingGroup` answer only once the group has its desired number of instances in service. See [requests that wait for instances](#requests-that-wait-for-instances) |

## Usage Example

```bash
# Create a launch configuration
aws autoscaling create-launch-configuration \
  --launch-configuration-name my-lc \
  --image-id ami-12345678 \
  --instance-type t3.micro

# Create a group targeting desired=2
aws autoscaling create-auto-scaling-group \
  --auto-scaling-group-name my-asg \
  --launch-configuration-name my-lc \
  --min-size 1 \
  --max-size 5 \
  --desired-capacity 2 \
  --availability-zones us-east-1a

# Attach an ELB v2 target group
aws autoscaling attach-load-balancer-target-groups \
  --auto-scaling-group-name my-asg \
  --target-group-arns arn:aws:elasticloadbalancing:us-east-1:000000000000:targetgroup/my-tg/abc123

# Watch instances appear
aws autoscaling describe-auto-scaling-groups \
  --auto-scaling-group-names my-asg

# Scale out
aws autoscaling set-desired-capacity \
  --auto-scaling-group-name my-asg \
  --desired-capacity 3
```

Launch configurations accept an IAM instance profile name or ARN. Unknown and foreign profiles fail creation with `ValidationError`. At launch, the reconciler resolves a stored name to its ARN in the owning account. `CreateAutoScalingGroup` and `UpdateAutoScalingGroup` refuse, with `ValidationError`, a launch template that names both an instance profile name and an ARN, directly or through the mixed instances policy.

Launch-configuration metadata options (`HttpTokens`, `HttpEndpoint`, and `HttpPutResponseHopLimit`) round-trip through Query and CloudFormation and reach EC2 launches. CloudFormation resolves intrinsics inside the block, so `Fn::If` and `AWS::NoValue` can select or omit the block or any of its members. When the structure is omitted it stays absent from `DescribeLaunchConfigurations`; a supplied partial structure reports defaults for unspecified fields. Launch templates, mixed-instance templates and EC2 Fleet launches likewise forward their existing metadata options.

For scale-in and instance refresh, Classic load balancer deregistration starts before EC2 termination. Instances remain in the group while any Classic frontend reports active draining; a later reconciliation pass terminates them after draining completes. Failed drain lookups retain the instances for retry.

### Requests that wait for instances

`UpdateAutoScalingGroup` and `DeleteAutoScalingGroup` with `ForceDelete=true` answer as soon as instances begin to
launch or to end, as on AWS. A client that looks at the group or at the network interfaces right after the answer
therefore finds instances that are not in service yet, or interfaces that are still `in-use`. If it then waits a fixed
time before it looks again, it loses that time, although the instances are ready or gone much earlier here than on EC2.

Two settings spare such a client the wait. The request then answers later, after 25 seconds at the latest. **This is not
what AWS does**, so both are off by default:

- `FLOCI_SERVICES_AUTOSCALING_UPDATE_AWAITS_INSTANCES=true`: `UpdateAutoScalingGroup` answers once the group has its
  desired number of instances in service. A stack that updates a group doesn't wait for that. An update that makes the
  group smaller waits until the instances it removes are terminated, so a client that sets the capacity to 0 before it
  deletes the group can take longer with this setting than without.
- `FLOCI_SERVICES_AUTOSCALING_FORCE_DELETE_AWAITS_INSTANCES=true`: `DeleteAutoScalingGroup` with `ForceDelete=true`
  answers once the instances have stopped and none uses a network interface any more. An interface that goes with
  its instance is `available` then until it is deleted, and the instance is `terminated` some seconds later.

### Reconciliation scheduling

Successful group mutations and completed local EC2 launches request reconciliation
for the owning account, region and group. Notifications coalesce, each group remains
serialized, and up to four groups can progress concurrently. A ten-second repair
sweep covers changes without a local notification. Readiness still requires the
actual EC2 state; a successful mutation response does not imply capacity is ready.
An instance that ends before it runs, because its container could not start, is replaced by the
next sweep, so a launch that keeps failing is tried again every ten seconds rather than at once.

### Group metrics

`EnableMetricsCollection` publishes the eight basic group metrics to CloudWatch once per minute in
`AWS/AutoScaling`, with the `AutoScalingGroupName` dimension and unit `None`. Collection starts disabled.
An omitted metric list enables all collection settings; only the selected basic metrics produce samples:
`GroupMinSize`, `GroupMaxSize`, `GroupDesiredCapacity`, `GroupInServiceInstances`, `GroupPendingInstances`,
`GroupStandbyInstances`, `GroupTerminatingInstances`, and `GroupTotalInstances`. Pending and terminating
lifecycle-hook wait/proceed states are included in their respective counts. The total is in-service plus
pending plus terminating instances; standby instances have their own metric.

Disabling collection or deleting the group stops future samples and preserves existing CloudWatch history.
Samples remain isolated by account and Region, include zero values, and are available through the
CloudWatch metric APIs. Missed collection intervals are not backfilled. Capacity-unit and warm-pool
collection settings retain their metadata behavior without synthesized datapoints.

Set `floci.services.autoscaling.cloudwatch-metrics-enabled=false` to disable the background publisher.
The publisher also requires Auto Scaling and CloudWatch metrics to be enabled.
