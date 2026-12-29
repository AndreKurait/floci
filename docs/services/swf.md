# SWF

**Protocol:** JSON 1.0 (`X-Amz-Target: SimpleWorkflowService.*`)
**Endpoint:** `POST http://localhost:4566/`

The legacy SWF JSON format is also accepted: `Content-Type: application/json; charset=UTF-8`
with `X-Amz-Target: com.amazonaws.swf.service.model.SimpleWorkflowService.<Action>`.
It uses the same service state, validation and namespaced faults as JSON 1.0. This
plain-JSON compatibility path accepts both that prefix and `SimpleWorkflowService.`; it does
not enable plain-JSON target dispatch for other services. Request headers are preserved.
The contract is documented in
[AWS Making HTTP Requests](https://docs.aws.amazon.com/amazonswf/latest/developerguide/UsingJSON-swf.html)
and emitted by [Boto 2.49.0](https://github.com/boto/boto/blob/2.49.0/boto/swf/layer1.py).

Domains, workflow and activity type registration, and the workflow execution state
machine: decision tasks, activity tasks, timers, signals, child workflows, and timeouts.

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `RegisterDomain` | Create a domain with a workflow-execution retention period |
| `DescribeDomain` | Get a domain's status, description, ARN, and retention configuration |
| `ListDomains` | List domains by registration status |
| `DeprecateDomain` | Deprecate a domain, blocking new registrations and executions |
| `UndeprecateDomain` | Return a deprecated domain to REGISTERED |
| `RegisterWorkflowType` | Register a workflow type and its execution defaults |
| `DescribeWorkflowType` | Get a workflow type's status and registered defaults |
| `ListWorkflowTypes` | List workflow types by registration status, optionally by name |
| `DeprecateWorkflowType` | Deprecate a workflow type, blocking new executions |
| `UndeprecateWorkflowType` | Return a deprecated workflow type to REGISTERED |
| `DeleteWorkflowType` | Delete a deprecated workflow type |
| `RegisterActivityType` | Register an activity type and its task timeout defaults |
| `DescribeActivityType` | Get an activity type's status and registered defaults |
| `ListActivityTypes` | List activity types by registration status, optionally by name |
| `DeprecateActivityType` | Deprecate an activity type, blocking new task scheduling |
| `UndeprecateActivityType` | Return a deprecated activity type to REGISTERED |
| `DeleteActivityType` | Delete a deprecated activity type |
| `StartWorkflowExecution` | Start an execution, resolving unset fields from the type defaults |
| `DescribeWorkflowExecution` | Get an execution's status, configuration, and open task counts |
| `GetWorkflowExecutionHistory` | Read an execution's history, paginated and optionally reversed |
| `ListOpenWorkflowExecutions` | List open executions with execution, type, tag, and time filters |
| `ListClosedWorkflowExecutions` | List closed executions, additionally filtered by close status |
| `CountOpenWorkflowExecutions` | Count open executions matching the same filters |
| `CountClosedWorkflowExecutions` | Count closed executions matching the same filters |
| `CountPendingActivityTasks` | Count activity tasks awaiting a worker on a task list |
| `CountPendingDecisionTasks` | Count decision tasks awaiting a decider on a task list |
| `PollForDecisionTask` | Claim a decision task with the execution history the decider needs |
| `RespondDecisionTaskCompleted` | Apply a decider's decisions in order |
| `PollForActivityTask` | Claim an activity task with its input |
| `RecordActivityTaskHeartbeat` | Report progress and learn whether cancellation was requested |
| `RespondActivityTaskCompleted` | Complete an activity task with a result |
| `RespondActivityTaskFailed` | Fail an activity task with a reason and details |
| `RespondActivityTaskCanceled` | Confirm an activity task was canceled |
| `SignalWorkflowExecution` | Deliver a signal to an open execution |
| `RequestCancelWorkflowExecution` | Ask an execution's decider to cancel it |
| `TerminateWorkflowExecution` | Close an execution immediately, applying its child policy |
| `ListTagsForResource` | List a domain's tags |
| `TagResource` | Add tags to a domain |
| `UntagResource` | Remove tags from a domain |
<!-- floci:actions:end -->

All 39 modeled operations are implemented.

## IAM resources

With IAM enforcement enabled, requests naming a domain are checked against
`arn:${Partition}:swf:${Region}:${Account}:/domain/${DomainName}`. This includes
starting and signaling workflows, polling, and inspecting their history. Domain
tagging uses the request's `resourceArn`. Domain-scoped allows and explicit denies
apply; `ListDomains` and `RegisterDomain` require `Resource: "*"`.

The generated table restores the Region omitted by AWS's machine-readable Service
Reference, following the ARN format in the
[SWF policy guide](https://docs.aws.amazon.com/amazonswf/latest/developerguide/swf-dev-iam.policies.html).

A worker's or decider's answer carries only the `taskToken` of its task
(`RespondDecisionTaskCompleted`, `RespondActivityTaskCompleted`,
`RespondActivityTaskFailed`, `RespondActivityTaskCanceled` and
`RecordActivityTaskHeartbeat`), and is checked against the domain that task is in.
A token of no task is checked against `Resource: "*"` and then refused as unknown.

A condition can constrain the parameters that the
[API summary of the SWF developer guide](https://docs.aws.amazon.com/amazonswf/latest/developerguide/swf-dev-iam.api.html)
lists for an action. A key has no value where the request leaves its parameter out:

| Key | Requests |
|-----|----------|
| `swf:taskList.name` | `PollForDecisionTask`, `PollForActivityTask`, `CountPendingDecisionTasks`, `CountPendingActivityTasks`, `StartWorkflowExecution` |
| `swf:workflowType.name`, `swf:workflowType.version` | `StartWorkflowExecution`, and `DescribeWorkflowType`, `DeprecateWorkflowType`, `UndeprecateWorkflowType`, `DeleteWorkflowType` |
| `swf:activityType.name`, `swf:activityType.version` | `DescribeActivityType`, `DeprecateActivityType`, `UndeprecateActivityType`, `DeleteActivityType` |
| `swf:name`, `swf:version`, `swf:defaultTaskList.name` | `RegisterWorkflowType`, `RegisterActivityType` |
| `swf:typeFilter.name`, `swf:typeFilter.version`, `swf:tagFilter.tag` | `ListOpenWorkflowExecutions`, `ListClosedWorkflowExecutions`, `CountOpenWorkflowExecutions`, `CountClosedWorkflowExecutions` |
| `swf:tagList.member.0` to `swf:tagList.member.4` | `StartWorkflowExecution`: each key holds the tag at its place in `tagList` |

An execution takes at most five tags, each a string. A request has at most one of `executionFilter`, `typeFilter`,
`tagFilter` and `closeStatusFilter`, with the member that it filters by. The next page of a decision task's history is
returned only for the domain and the task list that the task was polled with.

Each decision of a `RespondDecisionTaskCompleted` is checked as an action of its own on the task's domain, such as
`swf:ScheduleActivityTask`, beside the request itself. A decision that the caller's policies do not allow does not fail
the request: its `*Failed` event has the cause `OPERATION_NOT_PERMITTED`, the other decisions are applied unless they
close the execution, and the decider is given a fresh decision task. A decision has these keys, and not `aws:SourceIp`,
`aws:UserAgent` or `aws:SecureTransport`:

| Decision | Keys |
|----------|------|
| `ScheduleActivityTask` | `swf:activityType.name`, `swf:activityType.version`, `swf:taskList.name` |
| `StartChildWorkflowExecution` | `swf:workflowType.name`, `swf:workflowType.version`, `swf:taskList.name`, `swf:tagList.member.0` to `swf:tagList.member.4` |
| `ContinueAsNewWorkflowExecution` | `swf:taskList.name`, `swf:tagList.member.0` to `swf:tagList.member.4`, and its `workflowTypeVersion` as `swf:workflowTypeVersion`, the developer guide's key, and as `swf:workflowType.version`, the API reference's |

AWS has no action for `ScheduleLambdaFunction`, so the check of the request alone decides it.

## Decisions

`RespondDecisionTaskCompleted` applies decisions in order:

| Decision | Behavior |
|----------|----------|
| `ScheduleActivityTask` | Schedules an activity task; timeouts fall back to the activity type's registration defaults |
| `RequestCancelActivityTask` | Requests cancellation; a task that has not started yet is canceled immediately |
| `CompleteWorkflowExecution` | Closes the execution as `COMPLETED` |
| `FailWorkflowExecution` | Closes the execution as `FAILED` |
| `CancelWorkflowExecution` | Closes the execution as `CANCELED` |
| `ContinueAsNewWorkflowExecution` | Closes the run as `CONTINUED_AS_NEW` and starts a successor run |
| `RecordMarker` | Appends `MarkerRecorded` |
| `StartTimer` / `CancelTimer` | Starts or cancels a timer; a due timer fires `TimerFired` |
| `SignalExternalWorkflowExecution` | Delivers a signal to another execution in the same domain |
| `RequestCancelExternalWorkflowExecution` | Requests cancellation of another execution |
| `StartChildWorkflowExecution` | Starts a child execution and reports its outcome back to the parent |
| `ScheduleLambdaFunction` | Invokes the function through Floci's Lambda service and records its result (see [Lambda functions](#lambda-functions)) |

A decision that cannot be applied appends its `*Failed` event with the AWS cause
(`ACTIVITY_TYPE_DOES_NOT_EXIST`, `ACTIVITY_ID_ALREADY_IN_USE`, `TIMER_ID_UNKNOWN`,
`UNHANDLED_DECISION`, `OPERATION_NOT_PERMITTED`, …) instead of failing the request, and the decider is given a
fresh decision task. A closing decision must be last in the batch: a batch with anything
after it is rejected with `ValidationException` ("Close must be last decision in list") and
no decision is applied.
A closing decision is deferred with `UNHANDLED_DECISION` when another decision is
needed, including a new signal, activity outcome, fired timer, or an earlier failed
decision in the same batch. Claiming an activity adds `ActivityTaskStarted` without
requesting another decision and does not prevent closure. Known pending activities,
timers and children do not prevent closure either; normal activity cleanup and the
configured child policy still apply. See the
[SWF decision failure contract](https://docs.aws.amazon.com/amazonswf/latest/apireference/API_Decision.html).

An empty decision response leaves the execution open and waits for a new event.
It does not schedule another task merely because no activity, timer, or child is
pending. A signal or outcome received during a started decision is retained and
schedules one successor after that decision completes.

## Timeouts

A background sweep expires timeouts and appends the matching event:

| Timeout | Event | `timeoutType` |
|---------|-------|---------------|
| Activity schedule-to-start | `ActivityTaskTimedOut` | `SCHEDULE_TO_START` |
| Activity start-to-close | `ActivityTaskTimedOut` | `START_TO_CLOSE` |
| Activity schedule-to-close | `ActivityTaskTimedOut` | `SCHEDULE_TO_CLOSE` |
| Activity heartbeat | `ActivityTaskTimedOut` | `HEARTBEAT` |
| Decision task start-to-close | `DecisionTaskTimedOut` | `START_TO_CLOSE` |
| Workflow execution start-to-close | `WorkflowExecutionTimedOut` | `START_TO_CLOSE` |

Any timeout other than the workflow's own schedules a new decision task. The literal
`NONE` disables a timeout, as in AWS.

## Child policy

When an execution closes, its `childPolicy` is applied to still-open children:
`TERMINATE` terminates them with cause `CHILD_POLICY_APPLIED`, `REQUEST_CANCEL` requests
cancellation, and `ABANDON` leaves them running.

## Lambda functions

`ScheduleLambdaFunction` runs a real function: Floci invokes it through its own Lambda
service, which executes it in a container exactly as an `Invoke` API call would, and records
the outcome in history. Deploy the function with the Lambda API first — SWF resolves it by
name in the region its domain was registered in.

The execution needs a `lambdaRole`, taken from `StartWorkflowExecution`'s `lambdaRole` or,
when absent, the workflow type's `defaultLambdaRole`. With [IAM enforcement](iam.md) on, the
function is invoked as that role, as
[AWS documents](https://docs.aws.amazon.com/amazonswf/latest/developerguide/lambda-task.html):
the role is one of the domain's account, its trust policy lets `swf.amazonaws.com` assume it,
where a condition may name the domain in `aws:SourceArn` and its account in
`aws:SourceAccount`, and its policies allow `lambda:InvokeFunction` on the function. With
enforcement off only the role's presence counts.

| Outcome | History |
|---|---|
| Success | `LambdaFunctionScheduled` → `LambdaFunctionStarted` → `LambdaFunctionCompleted` with the response as `result` |
| Handler raised | `…Scheduled` → `…Started` → `LambdaFunctionFailed` with `reason` `Handled`/`Unhandled` and the error payload as `details` |
| Function not found | `…Scheduled` → `…Started` → `LambdaFunctionFailed` with `reason` `ResourceNotFoundException` |
| No `lambdaRole`, or under enforcement one SWF may not assume | `…Scheduled` → `StartLambdaFunctionFailed` with cause `ASSUME_ROLE_FAILED`; the function is never started |
| Under enforcement, a role that may not invoke the function | `…Scheduled` → `…Started` → `LambdaFunctionFailed` with `reason` `AccessDeniedException`; the function is not run |

A decision with no `input` delivers `{}` to the handler, and reusing an `id` is accepted —
SWF does not report `ID_ALREADY_IN_USE` for Lambda invocations the way it does for activity
ids. Every outcome schedules a fresh decision task so the decider can react.

## Regions

SWF names are unique per region, so all state is region-scoped: registering `orders` in
`us-east-1` and again in `eu-west-1` creates two independent domains, each with its own
description, retention period, and ARN. Types, executions, and task tokens follow the same
rule — a `runId` from one region does not resolve in another, `ListDomains` and the type
listings only report the caller's region, and a decision or activity task is only handed to a
poller in the region that owns it.

## Configuration

```yaml
floci:
  services:
    swf:
      enabled: true
      timeout-sweep-enabled: true
      timeout-sweep-interval-seconds: 1
      timeout-sweep-interval-millis: 0
```

| Setting | Env var | Default | Description |
|---------|---------|---------|-------------|
| `enabled` | `FLOCI_SERVICES_SWF_ENABLED` | `true` | Enable the service |
| `timeout-sweep-enabled` | `FLOCI_SERVICES_SWF_TIMEOUT_SWEEP_ENABLED` | `true` | Run the background timeout sweep |
| `timeout-sweep-interval-seconds` | `FLOCI_SERVICES_SWF_TIMEOUT_SWEEP_INTERVAL_SECONDS` | `1` | Sweep interval |
| `timeout-sweep-interval-millis` | `FLOCI_SERVICES_SWF_TIMEOUT_SWEEP_INTERVAL_MILLIS` | `0` | A positive value overrides the seconds interval; non-positive values keep it |

For example, a `100` millisecond sweep observes expired timers and timeouts more
frequently. It does not shorten activity, decision, workflow or timer deadlines.
This setting does not change how workflow workers poll for tasks or how long a
request may wait.

## Example

Register a domain and the types an execution needs:

```bash
aws --endpoint-url http://localhost:4566 swf register-domain \
  --name orders --workflow-execution-retention-period-in-days 7

aws --endpoint-url http://localhost:4566 swf register-workflow-type \
  --domain orders --name OrderWorkflow --workflow-version 1.0 \
  --default-task-list name=orders-tl \
  --default-task-start-to-close-timeout 60 \
  --default-execution-start-to-close-timeout 3600 \
  --default-child-policy TERMINATE

aws --endpoint-url http://localhost:4566 swf register-activity-type \
  --domain orders --name ChargeCard --activity-version 1.0 \
  --default-task-list name=orders-tl \
  --default-task-schedule-to-start-timeout 60 \
  --default-task-start-to-close-timeout 300
```

Start an execution:

```bash
aws --endpoint-url http://localhost:4566 swf start-workflow-execution \
  --domain orders --workflow-id order-1234 \
  --workflow-type name=OrderWorkflow,version=1.0 \
  --input '{"orderId":"1234"}'
```

Poll as a decider and schedule the activity:

```bash
aws --endpoint-url http://localhost:4566 swf poll-for-decision-task \
  --domain orders --task-list name=orders-tl --identity decider-1 > task.json

TASK_TOKEN=$(jq -r .taskToken task.json)

cat > decisions.json <<'EOF'
[{"decisionType": "ScheduleActivityTask",
  "scheduleActivityTaskDecisionAttributes": {
    "activityId": "charge-1",
    "activityType": {"name": "ChargeCard", "version": "1.0"},
    "input": "{\"amount\":4200}"}}]
EOF

aws --endpoint-url http://localhost:4566 swf respond-decision-task-completed \
  --task-token "$TASK_TOKEN" --decisions file://decisions.json
```

Poll as a worker and complete the activity:

```bash
aws --endpoint-url http://localhost:4566 swf poll-for-activity-task \
  --domain orders --task-list name=orders-tl --identity worker-1 > activity.json

ACTIVITY_TOKEN=$(jq -r .taskToken activity.json)

aws --endpoint-url http://localhost:4566 swf respond-activity-task-completed \
  --task-token "$ACTIVITY_TOKEN" --result '{"charged":true}'
```

Read the history:

```bash
aws --endpoint-url http://localhost:4566 swf get-workflow-execution-history \
  --domain orders --execution workflowId=order-1234,runId=<runId>
```

## Errors

Faults use the AWS codes and messages, so SDK error handling works unchanged:

| Fault | Raised by |
|-------|-----------|
| `UnknownResourceFault` | Unknown domain, type, execution, or task token; also an activity task token whose task has already closed, reported as `Unknown activity, scheduledEventId = N` |
| `DomainAlreadyExistsFault` | `RegisterDomain` for an existing domain; `UndeprecateDomain` on a registered domain |
| `DomainDeprecatedFault` | Registering into, or starting an execution in, a deprecated domain |
| `TypeAlreadyExistsFault` | Registering an existing type; undeprecating a registered type |
| `TypeDeprecatedFault` | Starting an execution of a deprecated workflow type |
| `TypeNotDeprecatedFault` | `DeleteWorkflowType` / `DeleteActivityType` before deprecation |
| `WorkflowExecutionAlreadyStartedFault` | `StartWorkflowExecution` while an execution with that `workflowId` is open |
| `DefaultUndefinedFault` | A required field is absent from both the request and the type's defaults |
| `TooManyTagsFault` | More than 50 tags on a domain |
| `ValidationException` | Missing required member, a value outside an enum, or a closing decision that is not last |

## Limitations

- **Long polling.** `PollForDecisionTask` and `PollForActivityTask` hold an empty
  poll for up to 60 seconds and wake when a matching task becomes available. Decision
  history continuation requests return the next page without starting another poll.
  Notifications are scoped by account, region, domain, task list and task type.
  Activity heartbeats do not wake idle decision pollers, and idle notification
  registrations are removed when their last waiter leaves.
- **Task tokens are in-memory.** Tokens do not survive a restart even under persistent
  storage modes, matching the fact that SWF tokens are not durable handles.
- **Retention.** `workflowExecutionRetentionPeriodInDays` is stored and returned but
  closed executions are not pruned.
- **Pagination.** `maximumPageSize` and `nextPageToken` are honored on every paginated
  operation — the history, the execution listings, the registration listings (`ListDomains`,
  `ListWorkflowTypes`, `ListActivityTypes`) and `PollForDecisionTask`. All of them apply the
  service's 1000 cap, rejecting a larger value rather than clamping it. Tokens are opaque and
  are not interchangeable with real SWF tokens.
- **`PollForDecisionTask` continuation.** A request carrying `nextPageToken` continues the
  earlier poll instead of claiming a new task, so it returns the same `startedEventId`,
  `previousStartedEventId` and `workflowExecution` with the next page of that task's history.
  `startAtPreviousStartedEvent` trims the window to events from `previousStartedEventId`
  onward, which the service treats as inclusive.
- **Decision batches are all-or-nothing.** A batch containing an unknown `decisionType`, or a
  closing decision that is not last, is rejected with `ValidationException` before anything is
  applied: no `DecisionTaskCompleted`, no earlier decision, and the task token stays claimable
  for a corrected batch.
