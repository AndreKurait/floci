# Application Auto Scaling

**Protocol:** JSON 1.1 (`X-Amz-Target: AnyScaleFrontendService.*`)
**Endpoint:** `POST http://localhost:4566/`
**Signing name:** `application-autoscaling`

Application Auto Scaling is the API behind `aws_appautoscaling_target` and
`aws_appautoscaling_policy`, and is what scales ECS services, MSK broker storage,
DynamoDB capacity, Lambda provisioned concurrency, and similar resources.

It is **not** the same service as [Auto Scaling](autoscaling.md), which scales EC2
Auto Scaling groups over the Query protocol under the `autoscaling` signing name.

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `RegisterScalableTarget` | Registers or updates a scalable target and returns its ARN |
| `DescribeScalableTargets` | Lists scalable targets in a namespace, optionally filtered |
| `DeregisterScalableTarget` | Deregisters a target and deletes its policies and alarms |
| `PutScheduledAction` | Creates or updates a scheduled action; executes one-off `at()` actions for ECS, Lambda and native DynamoDB targets |
| `DescribeScheduledActions` | Lists scheduled actions with filters and pagination |
| `DeleteScheduledAction` | Deletes a scheduled action and cancels its pending occurrence |
| `PutScalingPolicy` | Creates or updates a scaling policy and its CloudWatch alarms |
| `DescribeScalingPolicies` | Lists scaling policies in a namespace, optionally filtered |
| `DeleteScalingPolicy` | Deletes a scaling policy and its CloudWatch alarms |
| `GetPredictiveScalingForecast` | Returns the load and capacity forecast of a predictive scaling policy |
| `DescribeScalingActivities` | Lists recorded capacity-change events for a scalable target |
| `ListTagsForResource` | Returns the tags on a scalable target |
| `TagResource` | Adds or overwrites tags on a scalable target |
| `UntagResource` | Removes tags from a scalable target |
<!-- floci:actions:end -->

## Pagination

`DescribeScalableTargets` accepts `MaxResults` from 1 to 50 and defaults to 50.
`DescribeScalingPolicies` accepts any positive `MaxResults` and defaults to 10; a page still holds at most 10 policies.
`DescribeScheduledActions` accepts `MaxResults` from 1 to 50 and defaults to 50.
It filters by resource, dimension, and up to 50 action names. A dimension requires a resource ID.
When more results remain, pass the returned `NextToken` with the same operation,
region, and filters to retrieve the next page. An invalid token returns
`InvalidNextTokenException`; an out-of-range page size returns `ValidationException`.
Tokens expire when the emulator restarts.

## Identity

A scalable target is keyed by the triple **(ServiceNamespace, ResourceId,
ScalableDimension)**. There is no separate identifier. `RegisterScalableTarget` is an
upsert on that triple: parameters you omit are left unchanged, matching AWS.

A scaling policy is keyed by that same triple plus `PolicyName`.

Both `ServiceNamespace` and `ScalableDimension` are validated against the AWS enums; an
unknown value returns `ValidationException`. A dimension of another namespace, such as
`dynamodb:table:ReadCapacityUnits` under `ecs`, returns `ValidationException` with AWS's
message, `Unsupported service namespace, resource type or scalable dimension`.

## ARN formats

The two ARN families deliberately use different service names, mirroring AWS:

```
ScalableTargetARN  arn:aws:application-autoscaling:<region>:<account>:scalable-target/<id>
PolicyARN          arn:aws:autoscaling:<region>:<account>:scalingPolicy:<uuid>:resource/<namespace>/<resourceId>:policyName/<name>
```

`ScalableTargetARN` is the tagging identifier. The Terraform AWS provider reads it from
`DescribeScalableTargets` into the resource's `arn` attribute and then passes it to
`ListTagsForResource` on every read, so it is always populated.

Under IAM enforcement, a request naming a target by its triple is checked on that ARN, and a
`RegisterScalableTarget` registering a new one on `scalable-target/*`, as its id is not assigned yet.
The service namespace and the scalable dimension it passes are its `application-autoscaling:service-namespace` and
`application-autoscaling:scalable-dimension` condition keys, so a policy like `AmazonDynamoDBFullAccess_v2`, which allows
the targets of one service, applies as it does in AWS.

## DynamoDB capacity at registration

With Floci's built-in DynamoDB backend, `RegisterScalableTarget` reconciles the
selected provisioned capacity for all four DynamoDB dimensions:

- `dynamodb:table:ReadCapacityUnits`
- `dynamodb:table:WriteCapacityUnits`
- `dynamodb:index:ReadCapacityUnits`
- `dynamodb:index:WriteCapacityUnits`

Use `table/<name>` for a table and `table/<name>/index/<index>` for a global secondary
index. Both bounds are required for a new target. Updating a target preserves each
omitted bound. Bounds must be positive and the minimum cannot exceed the maximum.
The table must exist and use `PROVISIONED` billing; an index target must also name an
existing index. Missing resources and on-demand tables return `ValidationException`.

For an active table, capacity below the minimum rises to that minimum and capacity
above the maximum falls to that maximum. Capacity already in range stays unchanged.
The opposite read/write capacity and sibling indexes stay unchanged. An inactive
table accepts the target metadata without changing capacity; registration does not
schedule a later retry. Index activity follows the built-in backend's table status,
since it does not model a separate asynchronous index lifecycle.

The target and capacity belong to the request's account and Region. IAM checks the
new-target wildcard or the stored target ARN, plus the existing explicit `RoleARN`
and tagging permissions. Registration does not require the caller to receive a
separate `dynamodb:UpdateTable` grant.

A successful capacity change retains the table or index's prior warm throughput
peak. See [DynamoDB warm throughput](dynamodb.md#warm-throughput).
Registration itself does not run policies or scheduled actions. Their native
execution paths are described below.

## CloudWatch alarms

Other target-tracking configurations create two CloudWatch alarms.
DynamoDB uses the four alarms described below:

```
TargetTracking-<resourceId>-AlarmHigh-<uuid>
TargetTracking-<resourceId>-AlarmLow-<uuid>
```

They are visible through `DescribeAlarms` and are deleted when the policy is deleted or
its scalable target is deregistered, exactly as on AWS.

Each alarm watches the CloudWatch metric it scales on, as real AWS's alarms do:

- A `CustomizedMetricSpecification` passes the caller's `Namespace`, `MetricName`,
  `Dimensions`, `Statistic` (defaulting to `Average`) and `Unit` straight onto the
  alarms, so data published under the identity the policy named is what the alarms
  read.
- `ECSServiceAverageCPUUtilization` maps onto the documented AWS/ECS service-level
  metric: `CPUUtilization` with the `ClusterName`/`ServiceName` dimensions taken from
  the resource ID, and `ECSServiceAverageMemoryUtilization` maps to `MemoryUtilization`
  the same way.
- `ALBRequestCountPerTarget` maps onto AWS/ApplicationELB `RequestCountPerTarget` with
  the `LoadBalancer`/`TargetGroup` dimensions encoded in the policy's `ResourceLabel`.
  The alarm reads the `Sum` statistic, the only valid one for that metric on CloudWatch
  (its data points are already the per-minute average across the group's targets).
- Except for the DynamoDB types below, other predefined types keep the service namespace's CloudWatch namespace under the
  type's own name, since that type's metric identity is not one Floci derives; push the
  metric under that name to exercise such a policy.

For `ecs` targets, the alarm is created with the same `ClusterName`/`ServiceName`
dimensions real AWS attaches to the metric, so a metric you push with
`cloudwatch:PutMetricData` using those dimensions is what the control loop below
evaluates against.

## Lambda provisioned capacity

Registering `lambda:function:ProvisionedConcurrency` reconciles the alias or published
version's requested capacity into `MinCapacity` and `MaxCapacity`. Updating the target
does the same even when the request omits the bounds. This also applies to
`AWS::ApplicationAutoScaling::ScalableTarget` resources in CloudFormation.

The existing Lambda provisioned-concurrency pool owns initialization and reports
`IN_PROGRESS`, `READY`, or `FAILED` through the Lambda API. Registration does not imply
that initialization has finished. Inactive resources can be registered without changing
capacity. Deregistering the scalable target removes its policies and alarms but preserves
the Lambda allocation; delete that allocation or function separately when it is no longer
needed.

Lambda target tracking uses `LambdaProvisionedConcurrencyUtilization`, mapped to
`AWS/Lambda`'s `ProvisionedConcurrencyUtilization` metric with the `FunctionName` and
qualified `Resource` dimensions. Policies use the existing pool to change real
provisioned environments. A zero capacity removes the allocation. Lambda supports
target tracking, and rejects step-scaling policies. The lower alarm uses 90 percent
of the target utilization, matching Lambda's scale-in threshold.

## Control loop (ECS, Lambda and EMR)

A background evaluator (ticking every ~10s) evaluates every CloudWatch alarm with
metric-math configuration, the two alarms above, and any hand-created alarm behind a
`StepScaling` policy, since AWS does not auto-create alarms for those, against the
metric data pushed via `PutMetricData`, transitioning `StateValue` the same way real
CloudWatch does, over the last `EvaluationPeriods` **complete** periods (the still-forming
current period is never counted, matching real CloudWatch). While an alarm is in `ALARM`,
its policy fires on every tick, not only the first transition. A scale-out blocked by
cooldown on one tick is retried on a later one instead of being dropped. For
`ScalableDimension=ecs:service:DesiredCount`, Floci calls the ECS `UpdateService` action
to change `desiredCount`. For `lambda:function:ProvisionedConcurrency`, it changes the
Lambda provisioned-capacity request. For `elasticmapreduce:instancegroup:InstanceCount`,
it calls EMR `ModifyInstanceGroups`; see [EMR](emr.md). These paths respect `MinCapacity`/`MaxCapacity` and
`SuspendedState`. Background evaluation reads metrics and dispatches actions in each
alarm's stored account and region.

- `TargetTrackingScaling` computes the new capacity as
  `ceil(current * metricValue / TargetValue)`. `DisableScaleIn` suppresses the scale-in
  direction only; the alarm still transitions.
- `StepScaling` resolves the matching `StepAdjustment` by comparing
  `metricValue - Threshold` against each step's interval bounds, then applies
  `AdjustmentType` (`ChangeInCapacity`, `PercentChangeInCapacity` with
  `MinAdjustmentMagnitude`, or `ExactCapacity`). As the user guide has it, "If the
  metric value is above the breach threshold, the lower bound is inclusive and the upper
  bound is exclusive. If the metric value is below the breach threshold, the lower bound
  is exclusive and the upper bound is inclusive"; a value right at the threshold is on the
  side the alarm's comparison breaches. A `PercentChangeInCapacity` that is not a whole
  number is rounded as the guide lists: toward zero, except that a change between 0 and 1
  is 1 and one between 0 and -1 is -1.
- **Cooldown** (`ScaleInCooldown`/`ScaleOutCooldown` for target tracking, `Cooldown` for
  step scaling) defaults to 300 seconds for ECS and zero for Lambda. Per
  AWS's own cooldown semantics, a scale-out blocked by cooldown still proceeds immediately
  if the newly computed capacity is *larger* than what the last scale-out already applied.
  During step-scaling cooldown, a subsequent step uses the initiating activity
  as its capacity baseline: a repeated step adds nothing and a larger step adds only the difference.
  Cooldown exists to stop flapping on small repeated moves, not to cap a sustained
  breach's climb toward `MaxCapacity`. Scale-in has no such carve-out and is simply
  blocked for the full cooldown window, same as AWS. An EMR instance group's policies,
  one per automatic scaling rule, also wait for the cooldown of whichever rule last
  resized the group, as [EMR](emr.md) describes; one held back changes nothing.
- When `TreatMissingData=breaching` reaches `ALARM` with no populated datapoint actually
  breaching (only missing periods pushed it there), the policy still fires: target
  tracking nudges capacity by one unit in the alarm's own direction (the only substitute
  that's guaranteed not to reverse direction), and step scaling resolves the step at
  `delta=0` (right at the alarm's own threshold).
- `TreatMissingData=ignore` keeps the alarm's current state rather than transitioning it,
  but if that current state is already `ALARM`, a deferred action still retries. "ignore"
  only means "don't let this gap change my state," not "stop trying to act."
- Every capacity change is recorded and visible through `DescribeScalingActivities`.
- No metric data pushed for the alarm's window means `INSUFFICIENT_DATA` and no action.
  Floci publishes the CPU and memory utilization of ECS services itself, from what their
  containers use ([Service utilization metrics](ecs.md#service-utilization-metrics)), so a
  busy service scales. In mock mode, or with
  `FLOCI_SERVICES_ECS_CLOUDWATCH_METRICS_ENABLED=false`, an operator (or a compat test)
  has to push them to exercise the loop.
- Other scalable dimensions such as MSK broker storage are not driven by this
  generic policy path. DynamoDB uses the separate native target-tracking path below.

## Native DynamoDB target tracking

With the native DynamoDB backend, a matching `DynamoDBReadCapacityUtilization` or
`DynamoDBWriteCapacityUtilization` predefined target-tracking policy adjusts the
registered table or GSI read/write capacity. Ordinary native item requests produce
its consumed-capacity metrics; see [the covered request paths](dynamodb.md#cloudwatch-capacity-metrics).
Transactions, PartiQL and external DynamoDB Local workloads do not supply this producer.

Each policy owns four CloudWatch alarms, or three when scale-in is disabled.
An unchanged complete target-tracking configuration retains its alarm identities.
A changed configuration creates new alarms and removes the old managed alarms
once the policy is stored. Policy identity and creation time remain unchanged.
Its consumed-capacity
alarms use `Sum`, 60-second periods, two high periods and fifteen low periods.
The high threshold is provisioned capacity times 60 times target percent / 100;
the low threshold uses a 20 percentage-point buffer with a 5 percent floor. The other two alarms use
provisioned capacity, `Average`, 300-second periods and three periods to detect
capacity changes and refresh thresholds. They do not apply the consumed-capacity formula.

A consumed `Sum` is divided by 60 before the utilization calculation. For example,
9,000 units in one minute is 150 units per second; target 70 requires
`ceil(150 * 100 / 70) = 215` provisioned units. The result is clamped to the current
registered bounds. A finite zero sample can scale in to the minimum. Missing,
negative and non-finite values do not substitute an invented capacity adjustment.
The selected capacity is re-read while its table is locked, and stale thresholds
are checked against that current capacity before mutation. The opposite capacity
and sibling indexes remain unchanged. Existing warm-throughput peaks are retained.

The actual clamped direction controls `DisableScaleIn`, dynamic suspension and
cooldown. Omitted DynamoDB cooldowns execute with a zero-second default and remain
omitted in policy responses. Successful changes record scaling activities. The
capacity write and later policy/activity records are separate operations; a later
metadata failure does not roll back an already applied capacity change.

Owned thresholds refresh after a successful policy action or policy update, and a
worker checks them every ten seconds after external capacity changes. It re-reads
the current target and policy under their owner and target lock before publication,
so a deleted policy is not restored by a stale sweep. The worker drains for reset
and shutdown. Table status, billing mode and separate index lifecycle limitations
follow the native backend. Inactive or on-demand resources do not receive adjustments.

This internal adjustment path does not assume the stored service-linked role or
enforce a background `dynamodb:UpdateTable` resource policy. Request authorization
for registration and policy management remains separate. Registration and capacity
decisions reject a configured external backend before native metadata is accessed.

DynamoDB policy creation requires `PolicyType` and a target-tracking configuration.
An update may omit the policy type or whole configuration to retain that value.
Within a supplied configuration, an omitted predefined metric retains the previous
metric; omitted cooldowns and `DisableScaleIn` reset to absent. Explicit zero
cooldowns and `false` remain present. Read and write utilization targets must be
between 10 and 90 inclusive. Unsupported policy types, customized metrics, missing
required inputs and mismatched predefined metrics are refused before mutation.
Scheduled DynamoDB bounds use the native resource validation and atomic throughput
and target publication used by registration, as described below.

Native managed alarms use the policy ARN directly in their action and description.
AWS appends a stable `:createdBy/` identifier to those references; that opaque
identifier is not reproduced here. Alarm definitions are not an exact AWS wire copy.

## Scheduled scaling (ECS, Lambda and DynamoDB)

`PutScheduledAction` stores `at()`, `rate()` and `cron()` schedules, IANA timezones,
and `StartTime`/`EndTime` for any registered target.
Only one-off `at(yyyy-MM-ddTHH:mm:ss)` actions execute, for
`ecs:service:DesiredCount`, `lambda:function:ProvisionedConcurrency`, and the four
[native DynamoDB capacity dimensions](#dynamodb-capacity-at-registration). Other stored
schedules and dimensions do not execute. Lambda resource IDs
use `function:<name>:<alias-or-version>`; `$LATEST` is not supported. A new action requires a schedule and a nonempty
`ScalableTargetAction` with `MinCapacity`, `MaxCapacity`, or both. Updating an action
preserves omitted whole fields except `StartTime` and `EndTime`: omitting either clears it.
A supplied end time must not precede the supplied start time. Supplying `ScalableTargetAction` replaces its configured
bounds, so a minimum-only update removes any previously configured maximum.

When due, an action changes its configured bounds and preserves the target's other bound.
Requested capacity is clamped into the resulting range. An in-range count stays unchanged.
For Lambda, positive capacity initializes real provisioned environments through the existing
pool; zero removes the allocation. The Lambda API reports initialization readiness separately
from the scheduled activity. Alias and version identities are preserved.
Every successful occurrence records a `Successful` scaling activity, including unchanged
bounds. Failed attempts record a `Failed` activity with the error message.
A conflicting effective range fails without changing the target.

For DynamoDB, the native registration critical section validates and publishes the
target bounds and selected capacity together. Rejected resources, billing modes,
bounds or target publication leave the prior target bounds and capacity unchanged.
Account, Region, table/index activity, unchanged dimensions, and warm-throughput
behavior follow the registration rules above. Inactive tables do not gain a later
capacity retry.

Completed actions remain visible. An explicit future schedule rearms an action while
preserving its ARN and creation time. A capacity-only update does not rearm it.
Deleting an action cancels it. Deregistering a target removes its actions.
`ScheduledScalingSuspended` skips due occurrences independently of dynamic suspension
and cooldowns. Resuming does not replay missed actions.

The worker runs every `floci.services.applicationautoscaling.scheduled-action-interval-seconds`
seconds, default `1`. The environment variable is
`FLOCI_SERVICES_APPLICATIONAUTOSCALING_SCHEDULED_ACTION_INTERVAL_SECONDS`.
Past schedules are accepted and retained inactive. Floci compares the deadline with the
current whole second: the current second is eligible, earlier seconds are inactive.
This cutoff approximates AWS timing. It does not model an AWS scheduling grace period.

Pending future actions survive restart in persistent, hybrid, and WAL modes. On startup,
overdue pending actions are skipped. Claimed and terminal occurrences are never replayed.
Execution claims are stored before effects. If an ECS or Lambda capacity adapter fails after bounds are stored, the new
bounds remain and that occurrence fails without retry. Stores do not share a transaction,
so execution has no exactly-once guarantee across crashes. Hybrid durability depends on
flush. The scheduler drains before lifecycle storage flush and reset.

Scheduled action ARNs use the `autoscaling` service and this resource path:
`scheduledAction:<uuid>:resource/<namespace>/<resource-id>:scheduledActionName/<name>`.

See the public [Lambda integration contract](https://docs.aws.amazon.com/autoscaling/application/userguide/services-that-can-integrate-lambda.html)
and [PutScheduledAction API](https://docs.aws.amazon.com/autoscaling/application/APIReference/API_PutScheduledAction.html).

## Service-linked roles

Every namespace but `elasticmapreduce` is scaled through a service-linked role of its own, and a
scalable target reports that role's ARN as its `RoleARN`:

```
arn:aws:iam::<account>:role/aws-service-role/<namespace>.application-autoscaling.amazonaws.com/AWSServiceRoleForApplicationAutoScaling_<Suffix>
```

The role's name comes from IAM's service-linked role table, which reads every one of them off the
"Service-linked role ARN reference" of the Application Auto Scaling User Guide, and its principal
is the namespace in front of Application Auto Scaling's own, as "the service name and the service
principal share the same prefix". As on AWS, a `RoleARN` the request names is ignored for these
namespaces: a target registered or updated with a customer role, or with a role that does not
exist, still reports the service-linked role. Every register of such a target, an update included,
also creates that role in IAM when the account has none, as AWS does "if the role does not exist
already", so `GetRole` answers for the ARN the target reports.

Amazon EMR has no service-linked role, so an `elasticmapreduce` target takes the `RoleARN` the
request names, which the API Reference says "is required for services that do not support
service-linked roles (such as Amazon EMR)". Registering a new EMR target without one is a
`ValidationException`, "Role ARN must be specified". AWS documents no wording for that refusal,
so the message is Floci's own reading.

## Limitations

- **The control loop drives ECS desired count, Lambda provisioned concurrency and EMR instance counts.**
  Native DynamoDB also supports the four predefined target-tracking dimensions below.
  Other scalable dimensions have no policy-driven capacity executor here.
  ECS registration retains its existing control-plane behavior; registration
  reconciliation is implemented for Lambda and DynamoDB.
- The loop consumes CloudWatch metric data; it does not synthesize Lambda utilization
  from invocations. Tests or applications must publish the metric to exercise target
  tracking.
- Scheduled execution supports one-off `at()` actions for ECS desired count, Lambda
  provisioned concurrency and the four native DynamoDB capacity dimensions. Recurring
  schedules, IANA timezones and time windows are validated and stored; recurring
  schedules and other dimensions have no scheduled capacity executor.
- **`PredictiveScaling` policies forecast but don't scale.** `ForecastAndScale` changes no
  capacity. AWS doesn't publish how it forecasts, so the values of
  `GetPredictiveScalingForecast` are Floci's own, made from the load metric's CloudWatch data at
  each request rather than every 6 hours. An hour's load is the mean of the same hour one and
  two weeks before, or of the same hour of the earlier days until there are two weeks of data.
  As on AWS, a forecast reaches 48 hours ahead and needs 24 hours of data; with less, it has no
  values. Its capacity is the load divided by 60 times the target, which keeps each task near
  the target every minute; AWS's own capacity values can differ. A load metric given as a math
  expression has no values, and Floci publishes no `AWS/ECS` utilization itself, so that data
  has to be put. The load is the metric's hourly `Sum`, so it counts every task only when each
  task puts its own value.
- `PutScalingPolicy` and CloudFormation check `PredictiveScalingPolicyConfiguration`. The
  model's constraints answer AWS's validation message; the rules the API reference only
  describes (one metric specification, a metric pair or a load and a scaling metric,
  `MaxCapacityBuffer` only with `IncreaseMaxCapacity`, one query of each metric that returns
  data, the configuration only and always with the `PredictiveScaling` type) answer a
  `ValidationException` in Floci's own words. A member left out is not returned with its
  default, as AWS does not say whether it returns one.
- **The evaluation range's exact width is an approximation.** Alarm evaluation follows
  CloudWatch's documented precedence: a wider "evaluation range" than
  `Period × EvaluationPeriods` is queried, and whenever enough *real* datapoints exist within
  it the alarm is evaluated on those and `TreatMissingData` is ignored entirely; the setting
  fills in only what real data cannot cover. The premature-transition rule is implemented too,
  so a breach that has aged past `DatapointsToAlarm` with only missing periods after it reaches
  `ALARM`, while a breach at the very end of the window does not. AWS does not publish how wide
  the range is (only that it varies with period length and metric resolution), so Floci uses
  `EvaluationPeriods + 2`, which reproduces the single worked example in AWS's documentation.
  Both published example tables are transcribed as tests in
  `AlarmEvaluatorMissingDataTablesTest`.
- **Scale-out cooldown rarely blocks a repeated scale-out in practice.** Its "proceed if
  larger than the last applied capacity" carve-out (see above) is almost always satisfied
  when nothing external has changed capacity, because both capacity formulas grow
  monotonically with `current`. This matches AWS's documented intent for scale-out to add
  capacity "as fast as it can," so cooldown's practical effect for this control loop is
  mostly to gate scale-*in*, and to eventually halt scale-out once `MaxCapacity` is
  reached (via the ordinary no-op-when-unchanged check, not the cooldown check itself).

## Terraform

Point the `appautoscaling` endpoint at Floci:

```hcl
provider "aws" {
  endpoints {
    appautoscaling = "http://localhost:4566"
  }
}
```

`aws_appautoscaling_target` and `aws_appautoscaling_policy` support create, read, update,
and delete, and converge to a clean plan.
