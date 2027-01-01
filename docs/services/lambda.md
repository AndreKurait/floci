# Lambda

**Protocol:** REST JSON
**Endpoint:** `http://localhost:4566/2015-03-31/functions/...`

Floci Lambda runs your function code locally inside real Docker containers - close enough as AWS Lambda does (using Firecracker micro VM).

## Supported Operations

| Operation | Description |
|---|---|
| `CreateFunction` | Deploy a Lambda function |
| `GetFunction` | Get function details and download URL |
| `GetFunctionConfiguration` | Get runtime configuration |
| `ListFunctions` | List all functions. `FunctionVersion=ALL` also lists each published version, under its qualified ARN, with `$LATEST` as `<function ARN>:$LATEST`; any other value is a `ValidationException`. A marker from one listing is refused by the other |
| `UpdateFunctionCode` | Upload new code; with `DryRun`, answers with the function as it is, changing nothing and publishing no version, once the function, its `RevisionId`, the architectures and the code source pass the real call's checks: an inline ZIP's size, an S3 object that can be read, a hot-reload path that may be mounted. A ZIP's contents are read only by the real call |
| `UpdateFunctionConfiguration` | Update runtime, handler, memory, timeout, environment, architectures, tracing, layers, and more |
| `DeleteFunction` | Remove a function |
| `Invoke` | Invoke a function synchronously or asynchronously. A durable function starts a durable execution |
| `InvokeWithResponseStream` | Invoke a function and stream its response as event stream frames (see Response streaming below) |
| `CreateEventSourceMapping` | Connect SQS / Kinesis / DynamoDB Streams to a function |
| `GetEventSourceMapping` | Get event source mapping details |
| `ListEventSourceMappings` | List all event source mappings |
| `UpdateEventSourceMapping` | Update a mapping |
| `DeleteEventSourceMapping` | Remove a mapping |
| `PublishVersion` | Publish an immutable version |
| `ListVersionsByFunction` | List all published versions of a function, `$LATEST` first and then published versions in ascending numeric order |
| `CreateAlias` | Create a named alias pointing to a version |
| `GetAlias` | Get alias details |
| `ListAliases` | List all aliases for a function |
| `UpdateAlias` | Update an alias |
| `DeleteAlias` | Delete an alias |
| `AddPermission` | Add a resource-policy statement |
| `GetPolicy` | Get the function resource policy |
| `RemovePermission` | Remove a resource-policy statement |
| `GetFunctionCodeSigningConfig` | Return the code-signing config attached to `$LATEST` (or an empty ARN) |
| `PutFunctionCodeSigningConfig` | Attach or replace a code-signing config on `$LATEST` |
| `DeleteFunctionCodeSigningConfig` | Detach the code-signing config from `$LATEST` |
| `ListFunctionsByCodeSigningConfig` | List functions carrying a config, with marker pagination |
| `CreateCodeSigningConfig` | Create a code signing configuration |
| `GetCodeSigningConfig` | Read a code signing configuration |
| `UpdateCodeSigningConfig` | Update the members the request names |
| `DeleteCodeSigningConfig` | Delete a code signing configuration |
| `ListCodeSigningConfigs` | List the configurations in the region |
| `CreateFunctionUrlConfig` | Provision a function URL |
| `GetFunctionUrlConfig` | Read function URL config |
| `ListFunctionUrlConfigs` | List a function's URL configurations across its unpublished version and aliases, with marker pagination |
| `UpdateFunctionUrlConfig` | Update function URL config |
| `DeleteFunctionUrlConfig` | Delete function URL config |
| `PublishLayerVersion` | Publish a layer version from a zip or an S3 object (see Layers below) |
| `GetLayerVersion` | Get a layer version by name and version number |
| `GetLayerVersionByArn` | Get a layer version by its ARN |
| `ListLayerVersions` | List the versions of a layer, optionally by runtime and architecture |
| `ListLayers` | List layers with their newest version, optionally by runtime and architecture |
| `DeleteLayerVersion` | Delete a layer version |
| `AddLayerVersionPermission` | Grant an account, an organization or everyone `lambda:GetLayerVersion` on a layer version |
| `GetLayerVersionPolicy` | Get a layer version's resource-based policy and its revision |
| `RemoveLayerVersionPermission` | Remove a statement from a layer version's policy |
| `ListTags` | List tags on a function, event source mapping or code signing configuration |
| `TagResource` | Tag a function, event source mapping or code signing configuration |
| `UntagResource` | Untag a function, event source mapping or code signing configuration |
| `PutFunctionConcurrency` | Set reserved concurrent executions |
| `GetFunctionConcurrency` | Get reserved concurrent executions |
| `DeleteFunctionConcurrency` | Clear reserved concurrent executions |
| `PutFunctionRecursionConfig` | Set the function's `RecursiveLoop` setting (`Allow` lifts the destination chain bound) |
| `GetFunctionRecursionConfig` | Get the function's `RecursiveLoop` setting, `Terminate` by default |
| `PutRuntimeManagementConfig` | Set the runtime update mode of `$LATEST` or a published version |
| `GetRuntimeManagementConfig` | Get the runtime update mode, `Auto` by default |
| `PutProvisionedConcurrencyConfig` | Initialize Docker environments for a published version or simple alias |
| `GetProvisionedConcurrencyConfig` | Read the allocation's actual initialization status and capacity |
| `ListProvisionedConcurrencyConfigs` | List configured versions and aliases with their current capacity |
| `DeleteProvisionedConcurrencyConfig` | Remove an allocation and stop its environments |
| `GetAccountSettings` | Account limits plus usage derived from the caller's stored functions |
| `PutFunctionEventInvokeConfig` | Set the asynchronous invocation settings of a function, version or alias (retries, event age, destinations) |
| `UpdateFunctionEventInvokeConfig` | Change some of those settings, leaving the rest as they are |
| `GetFunctionEventInvokeConfig` | Read the asynchronous invocation settings |
| `DeleteFunctionEventInvokeConfig` | Remove the asynchronous invocation settings |
| `ListFunctionEventInvokeConfigs` | List the asynchronous invocation settings of every version and alias of a function |
| `CheckpointDurableExecution` | Record the operation updates of the Durable Execution SDK and return the new state |
| `GetDurableExecutionState` | Operations of a running durable execution, for replay |
| `GetDurableExecution` | Status, result or error and the DurableConfig of a durable execution |
| `GetDurableExecutionHistory` | Event log of a durable execution, oldest or newest first |
| `ListDurableExecutionsByFunction` | Durable executions of a function or version, filtered by status, name and start time |
| `StopDurableExecution` | Stop a running durable execution with an error |
| `SendDurableExecutionCallbackSuccess` | Complete a durable callback with a result, up to 1 MB |
| `SendDurableExecutionCallbackFailure` | Fail a durable callback with an error |
| `SendDurableExecutionCallbackHeartbeat` | Keep a durable callback with a heartbeat timeout alive |

`UpdateFunctionConfiguration` validates `MemorySize` and `Timeout` as whole numbers in their
supported ranges before changing any stored settings. A rejected value returns
`InvalidParameterValueException` and leaves the function configuration unchanged.

`CreateFunction` and `UpdateFunctionConfiguration` enforce the 4 KB environment-variable
limit. The compact JSON `Variables` object must fit within 4,096 UTF-8 bytes, including
keys, values, punctuation, and JSON escaping, as described in the
[AWS deployment guidance](https://docs.aws.amazon.com/lambda/latest/dg/troubleshooting-deployment.html).
An oversized environment returns HTTP 400 with `InvalidParameterValueException` before
creating a function or changing any stored configuration. Omitting `Environment` on an
update preserves the existing variables; an empty `Variables` object clears them.
Validation stops serializing oversized input without allocating full JSON and UTF-8 copies.
Quota errors include AWS's `String measured:` detail. The diagnostic retains up to 5,120
UTF-8 bytes of compact variables JSON; larger inputs end with `...`, dropping any incomplete
trailing UTF-8 character. This keeps diagnostic allocation and serialization bounded.
CloudFormation omits unchanged environment variables during in-place configuration updates,
so a function persisted before quota enforcement can retain an oversized environment when
another property changes. Changing or removing its variables still updates the environment
and enforces the quota.

The event invoke configuration is stored and returned as AWS does, and `AWS::Lambda::EventInvokeConfig`
provisions it from a stack. A SAM function's `EventInvokeConfig` expands into that resource as
`sam deploy` does: on `$LATEST`, or on the `AutoPublishAlias` alias, with the inline role policy for
each destination and the SQS queue or SNS topic SAM creates when a destination gives only its `Type`.
Asynchronous invocations apply its retry, event age, destination settings, and dead-letter queue
configurations (`DeadLetterConfig`). Deleting the whole function removes its asynchronous invocation
settings for every qualifier, so recreating the same name starts without the deleted function's settings.

### Deployment package storage

New Lambda deployment buckets are service-owned and do not appear in S3 `ListBuckets`,
including paginated results. Deleting a function removes its package objects while
retaining the shared regional bucket for other functions. Customer buckets with similar
names remain visible. Existing persisted buckets without service-ownership metadata are
not migrated or reclassified by name.

Creating a customer bucket with the exact name of an existing service-owned deployment
bucket returns `BucketAlreadyExists` (HTTP 409), including in `us-east-1`. Ordinary
customer buckets keep S3's default-region creation behavior, and Lambda can reuse its
shared deployment bucket for subsequent functions.

### Recursion settings

`GetFunctionRecursionConfig` and `PutFunctionRecursionConfig` use the AWS SDK routes
under `/2024-08-31/functions/{FunctionName}/recursion-config`. The stored value is
`Allow` or `Terminate`; new functions and older stored functions without the setting
default to `Terminate`. Both operations accept an unqualified name, partial ARN, or
full ARN and reject version and alias suffixes. A supplied ARN must match the caller's
account, region, and partition. Settings persist with the function, remain independent
of published versions, and disappear when the function is deleted.

`AWS::Lambda::Function.RecursiveLoop` sets the same value during stack creation and
updates without replacing the function. Floci validates its value before changing
code, configuration, or tags. Floci's property-removal policy resets a previously
template-owned setting to `Terminate`, including when `Fn::If` selects `AWS::NoValue`.
If the prior template never declared the setting, an unrelated update preserves a
value written through the Lambda API. This removal policy is Floci reconciliation
behavior; the AWS property reference does not specify removal semantics.

When a later stack resource fails the update, the rollback gives the function its earlier
code, configuration, tags and recursion setting back. Invalid `RecursiveLoop` values are
rejected before code, configuration, tags, or the setting are changed.

These APIs configure and report settings. Floci does not detect or terminate recursive
invocations, emit recursion notifications or metrics, or propagate X-Ray lineage.
SAM forwarding of `RecursiveLoop` is not implemented.

### X-Ray tracing

A function whose `TracingConfig.Mode` is `Active` writes two segments to Floci's
[X-Ray](xray.md#segments-floci-records) for each synchronous invocation: `AWS::Lambda`, the service
segment, and `AWS::Lambda::Function`, the function's own, a child of the first. Both are stored in the
function's account and Region and are marked `fault` when the function returns a function error. They
join the trace the `X-Amzn-Trace-Id` header of `Invoke` names, or the trace of the API Gateway stage that
is invoking the function on the same call, and a request that says `Sampled=0` is not recorded. The
runtime receives that trace in `_X_AMZN_TRACE_ID`, with the function segment as `Parent`. A `PassThrough`
function records nothing and receives the caller's header unchanged. Subsegments (`Initialization`,
`Invocation`, `Overhead`) and asynchronous `Event` invocations are not recorded.

### CloudWatch function metrics

Floci publishes the `AWS/Lambda` metrics of the functions that ran to its CloudWatch once a minute, on the
same schedule as the other generated metrics: each publication runs just after a minute boundary and is
stamped with the minute that ended. Alarms, `GetMetricData`, `GetMetricStatistics` and `ListMetrics` see
them with no `PutMetricData`.

| Metric | Unit | Counts |
|--------|------|--------|
| `Invocations` | `Count` | Invocations that ran, whether the function returned an error or not; a throttled request is not one |
| `Errors` | `Count` | Invocations that ended in a function error, including an init failure and a timeout |
| `Throttles` | `Count` | Requests turned away by the function's concurrency or by Floci's Docker budget for Lambda; each throttled attempt of an asynchronous event counts |
| `Duration` | `Milliseconds` | How long the runtime had the invocation, from its dispatch to its answer; a timed out run reports its `Timeout` |
| `ConcurrentExecutions` | `Count` | The most invocations that ran at once in the minute, read with the `Maximum` statistic |
| `ProvisionedConcurrencyInvocations` | `Count` | Invocations of a version or alias with provisioned concurrency that ran on it |
| `ProvisionedConcurrencySpilloverInvocations` | `Count` | Those that ran on demand because all of it was in use |
| `ProvisionedConcurrentExecutions` | `Count` | How many invocations were using it, at each invocation |
| `ProvisionedConcurrencyUtilization` | `Count` | That number divided by the configured one, from 0 to 1 |

Each is published on `FunctionName`; on `FunctionName` and `Resource`, which is the function's name for an
unqualified call and `name:qualifier` for a version or alias; on `FunctionName`, `Resource` and
`ExecutedVersion` for a call by alias, with the version the alias ran; and with no dimension, across all the
functions of the account's Region. The four of provisioned concurrency are published on `FunctionName` and
`Resource` alone. Synchronous and asynchronous invocations, and the attempts that retry one, all count.

[Target tracking](applicationautoscaling.md) of Application Auto Scaling reads `ProvisionedConcurrencyUtilization`, so
such a policy changes the provisioned concurrency of a version or alias by itself when it is invoked, as on AWS.

A function nothing happened to in the minute
publishes nothing, so an alarm sees missing data for it. An invocation counts once it has ended: while it runs, it
publishes `ConcurrentExecutions` alone. A minute with nothing but throttled requests has `Throttles`, but no
`Invocations` and no `Errors`. `FLOCI_SERVICES_LAMBDA_CLOUDWATCH_METRICS_ENABLED=false`
switches the publisher off, and the published function also appears under `AWS::Lambda::Function` for
CloudWatch OTel enrichment.

!!! note "Limits"
    `UnreservedConcurrentExecutions`, `ClaimedAccountConcurrency`, `DeadLetterErrors`,
    `DestinationDeliveryFailures`, `AsyncEventsReceived`, `AsyncEventAge`, `AsyncEventsDropped` and
    `RecursiveInvocationsDropped` are not published.

### VPC condition keys under IAM enforcement

With [IAM enforcement](iam.md#resource-based-policies) on, `CreateFunction` and `UpdateFunctionConfiguration` take
`lambda:VpcIds`, `lambda:SubnetIds` and `lambda:SecurityGroupIds` from the request's `VpcConfig`:

- `lambda:SubnetIds` and `lambda:SecurityGroupIds` are the subnets and security groups the request names. A request
  naming no VPC configuration, or one naming none of either, has no such key.
- `lambda:VpcIds` holds the VPC of each subnet the request names, as the caller sees them: a subnet another account
  shares with the caller counts, and subnets in two VPCs hold both. The Lambda guide's
  [VPC condition keys](https://docs.aws.amazon.com/lambda/latest/dg/configuration-vpc.html#vpc-conditions) says the
  VPC ID is retrieved from those subnets and security groups.
- A subnet that does not exist counts as one in no VPC; the call is refused for it in any case. Its ID is the value
  beside the known VPCs: a deny on a known subnet's VPC refuses the create, and an allow that names VPCs with
  `ForAllValues` refuses it. A deny on another VPC, an allow with `StringNotEquals` and a deny with `Null` `"true"`
  still pass IAM, and the handler then answers with a 400, so nothing is made. The guide does not describe this; it is
  Floci's choice.
- The guide does not describe two cases, and Floci's reading of them is this. An `UpdateFunctionConfiguration` that
  names no VPC configuration carries the VPC the function is stored in, for a function already in a VPC; the guide's
  tip allows such an update. A VPC configuration that names no subnet (a detach) carries no `lambda:VpcIds`, so a
  deny that requires one refuses it.
- A stack reads these keys from its function's `VpcConfig` as a direct request does.

### Function policies under IAM enforcement

With [IAM enforcement](iam.md#resource-based-policies) on, the statements `AddPermission` adds take
part in authorizing calls to the function:

- A statement's condition is written as Lambda writes it: `SourceArn` under `ArnLike` as
  `AWS:SourceArn`, and `SourceAccount` under `StringEquals` as `AWS:SourceAccount`, as the developer
  guide's `add-permission` examples print the statement Lambda added (the
  [AWS IoT page](https://docs.aws.amazon.com/lambda/latest/dg/services-iot.html) gives both).
  `lambda-permission-conditions.json` gives each member's operator and key, generated from those
  examples.

- A statement keeps each role, user or role session its `Principal` names by the unique ID the
  principal has when the statement is added, as
  [a queue's policy does](sqs.md#queue-policies-under-iam-enforcement): `GetPolicy` shows the ID once
  IAM holds the principal no more, and a role or user made again under the same name is not granted
  what the statement granted the one before. A statement added by an earlier Floci version names its
  principal by the ARN until it is added again.
- An invoke of a function named by a full or partial ARN runs the function in the account in the
  ARN. An invoke of another account's function needs its function policy to allow the caller as
  well as the caller's own identity policy.
- A Step Functions Lambda task is authorized the same way, as the state machine's execution role or
  the role the task's `Credentials` name; see
  [Step Functions](step-functions.md#lambda-tasks-under-iam-enforcement).
- An SNS topic invokes a subscribed function only when the function policy allows
  `sns.amazonaws.com` for the topic, as `AddPermission --principal sns.amazonaws.com --source-arn
  <topic-arn>` grants; see [SNS to SQS fan-out](sns.md#sns-sqs-fan-out).
- Each operation the guide lists under
  ["Supported API actions"](https://docs.aws.amazon.com/lambda/latest/dg/access-control-resource-based.html)
  of a resource-based policy, given a full or partial ARN of another account's function, acts on
  that function and is checked on it alone: its function policy has to allow the caller beside the
  caller's own policy, and the caller's function of that name counts for nothing. A function missing
  in the ARN's account is not found. A statement on a version or alias gives none of the operations
  acting on the function itself, whichever version the ARN ends in: `DeleteFunction` of a version's
  ARN deletes that version. They are `Invoke` (and `InvokeWithResponseStream`, authorized as the
  same `lambda:InvokeFunction`), `GetFunction`, `GetFunctionConfiguration`, `UpdateFunctionCode`,
  `DeleteFunction`, `GetPolicy`, `PublishVersion`, `ListVersionsByFunction`, the alias operations,
  and those on reserved concurrency, provisioned concurrency and event-invoke configurations.
  `UpdateFunctionCode` reads the `S3Bucket` it names in the caller's account, with `DryRun` too, so a
  caller deploys from its own bucket, never from one of that name in the function's account.
  `ListTags`, `TagResource` and `UntagResource`, which name their resource by a full ARN alone, do
  the same for a function; the Resource Groups Tagging API acts in the caller's account only.
  `lambda-cross-account-actions.json` holds the guide's list, which the generated table reads.
- Recursion-setting operations reject ARNs naming another account, region, or partition.
- `ListDurableExecutionsByFunction` and `GetFunctionUrlConfig`, given a full or partial ARN, read the
  function in the account in the ARN too, and need its function policy to allow the caller. The guide
  does not list them, so they are also authorized against the caller's own function of that name.
- Other operations act on the caller's own function of the name the ARN gives, whatever account
  the ARN names, and are authorized against both the function the ARN names and the caller's own
  function of that name.
- A function ARN whose partition is not its Region's names no function (`ResourceNotFoundException`). A name with a
  Region or an account in front but no `function:`, as the recursion, runtime management and code
  signing settings take it (`<region>:<account>:<name>`), is authorized as the function it names.
- Within one account, a statement naming the caller grants on its own. One naming only the
  account, as `AddPermission --principal <account-id>` writes it, delegates to the account, so the
  caller's identity policy has to allow the call too.
- A version or alias written into the function name is part of the function an operation is
  authorized against, so a grant added with `Qualifier` covers a call naming that version or alias,
  and a grant on the function does not. `Qualifier` names a version or alias the same way, `$LATEST`
  included, for the operations the Lambda Developer Guide restricts to one (`Invoke`,
  `InvokeWithResponseStream`, `AddPermission`, `RemovePermission`, the function URL configuration
  operations, `ListDurableExecutionsByFunction` and `StopDurableExecutionsByFunction`), and for the
  provisioned-concurrency configuration operations, which act on it. A name that already names a
  version or alias is authorized against it, whatever `Qualifier` gives. Where the two disagree,
  Floci authorizes the call against the name's before it refuses it with 400
  `InvalidParameterValueException`, while AWS refuses it before authorizing, so a caller denied the
  name's alias gets 403 here and 400 on AWS. A malformed `Qualifier` (`a b`, or longer than 128
  characters) is authorized against the version or alias it would name too, so a caller granted
  only the function gets 403 here, where AWS answers 400 `ValidationException` before authorizing.
  Both are deviations: the generated table reads which version or alias the two members name, not
  whether they agree or are well formed. Every other operation is authorized against the function
  as its name gives it, as the Service Reference lists the function alone for those actions.
- A statement conditioned on `InvokedViaFunctionUrl` does not admit a direct `Invoke`.
- A function URL checks its caller before it invokes the function, as Lambda's guide to function URL
  access control says. Under `AWS_IAM` the request has to be signed for `lambda` in the function's
  Region, and the caller,
  the one `Credential` the signature names, needs `lambda:InvokeFunctionUrl` and
  `lambda:InvokeFunction` on the function the URL invokes (the alias, for an alias's URL), from its
  identity policy or the function policy within one account, and from both across accounts. An
  account's root key is that account's root here too: another account's root needs the function
  policy to allow it. Under `NONE` no credential counts, so an `Authorization` header reaches the
  function as it came, and the function policy has to grant both actions to `*`, as `AddPermission`
  with `FunctionUrlAuthType` `NONE` and with `InvokedViaFunctionUrl` writes them. The invocation
  carries `lambda:FunctionUrlAuthType`, the URL's auth type, and `lambda:FunctionArn` for
  `lambda:InvokeFunctionUrl`, and `lambda:InvokedViaFunctionUrl`, `true`, for
  `lambda:InvokeFunction`. A refused invocation is answered with `403`, `x-amzn-ErrorType:
  AccessDeniedException` and `{"Message": "Forbidden. For troubleshooting Function URL authorization
  issues, see: https://docs.aws.amazon.com/lambda/latest/dg/urls-auth.html"}`. A CORS preflight the
  URL answers itself invokes nothing and is not checked; this was not measured on AWS.
  A request to an `AWS_IAM` URL that is signed for another service gets a 403 with `x-amzn-ErrorType:
  InvalidSignatureException` and `{"message": "Credential should be scoped to correct service:
  'lambda'. "}`, with IAM enforcement or with `floci.auth.validate-signatures` on. One signed for
  another Region gets the same with `Credential should be scoped to a valid region. `, the message a
  REST API's endpoint sends on AWS; that of a function URL was not measured.
  `CreateFunctionUrlConfig` and `UpdateFunctionUrlConfig` carry the `AuthType` they set as
  `lambda:FunctionUrlAuthType`, so a policy can allow or deny configuring URLs of one auth type, as
  the guide's examples do. `CreateFunctionUrlConfig` requires `AuthType`, as the Lambda API models
  it, and a null `AuthType` on `UpdateFunctionUrlConfig` keeps the URL's. `GetFunctionUrlConfig` and
  `DeleteFunctionUrlConfig` set none and carry the one the URL has, or no value where there is no
  URL (see [IAM](iam.md)). The four
  `...FunctionUrlConfig` actions and those on an event source mapping carry the function as
  `lambda:FunctionArn` (see [IAM](iam.md)).
- An API Gateway REST API whose `AWS_PROXY` or `AWS` integration names the function invokes it on
  its own behalf. The function policy has to allow `lambda:InvokeFunction` to
  `apigateway.amazonaws.com`, as `AddPermission --principal apigateway.amazonaws.com` writes it,
  and a function with no policy refuses the call. `aws:SourceArn` is the request's execute-api ARN,
  `arn:aws:execute-api:<region>:<account>:<api-id>/<stage>/<METHOD>/<path>`, where `<path>` is the
  concrete request path such as `items/42` rather than the resource path template `items/{id}`, so
  a grant for `.../GET/items/*` covers it. `<region>` is the function's Region, not the API's, when
  the two differ, as Lambda's guide for API Gateway specifies; a function named without a Region is
  taken to be in the API's. `aws:SourceAccount` is the API's account.
  For an `ANY` method, `<METHOD>` is the request's verb, as in a Lambda authorizer's `methodArn`;
  this was not measured on AWS. A refused call is answered with `500` and
  `{"message": "Internal server error"}`; see [API Gateway](api-gateway.md#integration-settings).
  A call to a function that does not exist is refused the same way, since Lambda authorizes a call
  before it looks the function up (not measured through API Gateway); with enforcement off it is
  still answered with `404` and `Function not found`. An integration that names `credentials`
  invokes the function as that role, which must exist in the API's account, trust
  `apigateway.amazonaws.com` and be allowed to invoke the function by its own policies together with
  the function policy; this was not measured on AWS.
  A pipe invokes a function as its own role, which is decided by its policies together with the
  function policy; see [Pipes](pipes.md#execution-role). Other services that invoke a function, such
  as EventBridge rules and Scheduler and event source mappings, are not checked against the function
  policy.
- `aws:PrincipalOrgID` is in the request context for a caller whose account is in an organization,
  so a grant added with `PrincipalOrgID` admits the callers of that organization and no others. A
  caller in no organization carries no value for the key, and such a grant then admits none.

### Environment variables under a customer managed key

A function with a `KMSKeyArn` keeps its environment variables under that key. AWS says users without
`kms:Decrypt` "can still manage functions, but they can't view environment variables", and that Lambda
"uses your permissions to create a grant on the key". With IAM enforcement on, Floci checks the KMS
requests Lambda makes for the variables as the signer of the request, against the caller's policies
and the key's policy (a key of another account needs both), with `kms:ViaService` set to
`lambda.<region>.<dns suffix>`, `aws:CalledVia` set to `lambda.amazonaws.com` and the encryption context
`aws:lambda:FunctionArn` set to the ARN of the function without a qualifier. Which requests an operation makes comes from the generated table in
`iam-authorized-actions.json` (`forwarded.lambda`), which `make iam-authorized-actions-check` rebuilds from
the vendored AWS pages and `make iam-data-verify` compares with the live ones.

- A response that carries the configuration of the function (`GetFunction`, `GetFunctionConfiguration`,
  `ListFunctions`, `ListVersionsByFunction`, `PublishVersion`, `UpdateFunctionCode`,
  `UpdateFunctionConfiguration` and `CreateFunction`, for a version, an alias or `$LATEST`) is a
  success for a caller the key does not allow `kms:Decrypt`, and carries `Environment.Error` where
  `Environment.Variables` would be. `EnvironmentResponse` describes it: "If it fails, the response
  contains details about the error". The shape, and that the caller cannot view the variables, are AWS's.
  AWS's pages do not show the `ErrorCode` and `Message` for this case: Floci uses `AccessDeniedException`
  and a message that names the missing permission and the key, which are its own and are kept in one place
  (`LambdaEnvironmentKeyAuthorizer.Wording`) so a measured value can replace them.
- A key that is disabled or pending deletion withholds the variables from every caller, with
  `KMSDisabledException` or `KMSInvalidStateException` and the wording AWS gives those errors for
  `Invoke`. A key KMS holds nothing under does the same with `KMSNotFoundException`, only while IAM
  enforcement is on, so a function that names a placeholder key keeps working without it.
- `Invoke` and `InvokeWithResponseStream` of a function whose key KMS holds disabled, pending deletion or
  nothing under (the last only while IAM enforcement is on) answer 502 with `KMSDisabledException`,
  `KMSInvalidStateException` or `KMSNotFoundException` and the message AWS's `Invoke` page gives each,
  and run nothing. Neither the invoker nor the execution role is asked about the key, as AWS says Lambda
  reads the variables through the grant it created. A `DryRun` answers as before, as it runs nothing.
  The same check stands before every run Floci starts, so an `Event` invocation (answered 202, as
  always), an event source mapping's batch, a state machine's task and a durable execution never hand
  the variables to a container either: an `Event` attempt that is refused is a system error (500-series)
  of the queue, which AWS says goes back to the queue and is tried again until the event's maximum age,
  as a throttled one does, so Floci waits for the key the same way and spends no attempt. If the key is
  still unusable when the event expires, the failure destination gets the error `Invoke` lists for the
  key's state (`KMSDisabledException`, `KMSInvalidStateException` or `KMSNotFoundException`, status 502,
  with the same message). AWS's pages do not say whether this holds for a refused key, or what such an
  event sends to its destination, so that is not a measured value. A refused run takes nothing from a
  function's provisioned concurrency: the key is asked before an environment is taken, so once the key is
  usable again the same environment serves the next call.
- No environment of such a function starts while its key is refused, whoever asks for it: a call's cold
  start, an environment started ahead of calls, a provisioned concurrency environment (the allocation
  fails with the refusal as its reason) and the first environment of a SnapStart version (the version is
  still published, with no environment kept, and its calls are refused as above). The check stands in
  front of the launcher, so no way to start an environment skips it.
- `CreateFunction` and `UpdateFunctionConfiguration` that set a key need `kms:CreateGrant` and
  `kms:Encrypt` on it, and one that sets variables under the function's key needs `kms:Encrypt`. One that
  takes the function off its key, or onto another, without new variables needs `kms:Decrypt` on the
  old key, as the variables it leaves would be read out of it. A refusal is an `AccessDeniedException`
  with status 403 in KMS's wording, and a key KMS holds nothing under, while IAM enforcement is on, is
  an `InvalidParameterValueException` with status 400. A key KMS holds disabled or pending deletion is
  refused whatever the policies allow and whether or not IAM enforcement is on, as Lambda cannot create
  its grant on it, with the error KMS itself gives for that state: its code (`DisabledException` or
  `KMSInvalidStateException`), its status and its text. AWS's pages do not name an error for any of
  these, so none is a measured value; whether AWS passes KMS's error through for a disabled or
  pending-deletion key is not known.
- A key given by an alias ARN is recorded as the key the alias names at that moment.
- A function with no `KMSKeyArn` is on the AWS managed key and asks nothing of the caller.

Not emulated: the grant Lambda creates, so revoking it does not stop an invocation and
`KMSAccessDeniedException` is never returned. A CloudFormation stack writes the function as the role it
runs as, the stack's `RoleARN` or the caller's own role, and as the caller itself when it signed as an IAM
user or a federated user; the session policies of a role or federated user count as they do for a direct
call. A stack run with IAM enforcement on by a caller that names no identity is refused where the function
has a key to set or remove, as a direct call that names no caller is.

### Qualified reads

`Invoke` and `GetFunction` accept `function:NAME` in the caller's account.
Use `function:NAME:live` or pass `live` as the `Qualifier` to select the alias.

`GetFunction` and `GetFunctionConfiguration` preserve an alias in the returned
`FunctionArn`, while `Version` identifies that alias's primary published version.
This applies to a `Qualifier` parameter and aliases embedded in a name, full ARN
or partial ARN. Reading an alias does not change the stored version or the
identities returned by subsequent unqualified and numeric-version reads.

A CloudFormation `AWS::Lambda::Version` passes its `CodeSha256` to `PublishVersion` as the
precondition: a hash the function's `$LATEST` code does not match fails the resource, as it fails
the API call.

The same resource applies `ProvisionedConcurrencyConfig` and `RuntimePolicy` to the version it
publishes: the first allocates provisioned concurrency on that version and waits for it to be ready,
the second sets the version's runtime management configuration (`UpdateRuntimeOn`, and the
`RuntimeVersionArn` that `Manual` requires). Both are checked before the version is published, and a
version this run published is deleted again if either setting cannot be applied, unless the stack
keeps its failed resources. Both properties are create-only on the resource, as `Description` and
`CodeSha256` are, so a change to one of them replaces the version when the function has changed since
it was published, and fails the update when it has not.

### Invocation and log type

`Invoke` and `InvokeWithResponseStream` refuse an `X-Amz-Invocation-Type` other than `Event`, `RequestResponse`
or `DryRun`, and an `X-Amz-Log-Type` other than `None` or `Tail`, with `ValidationException`. The values are
case-sensitive. `Invoke` checks them before the size of the payload, together with the `Qualifier`, and lists
every one that breaks its rule in one answer.

### Invoke payload

`Invoke` and `InvokeWithResponseStream` refuse a payload that is not JSON with
`InvalidRequestContentException`, after the `Qualifier` and size checks and before the function is
looked up. The message is the one AWS returns from its Jackson 2 parser, location included. An
empty payload is accepted, a payload of only white space is not, and text after the first JSON
value is ignored. A field name may be up to 131072 bytes long.

### Reserved Concurrency

Unqualified `GetFunction` reads include `Concurrency.ReservedConcurrentExecutions` when a reservation
is set, including an explicit zero. Qualified reads omit `Concurrency`, whether `$LATEST`, a published
version, or an alias is supplied through `Qualifier` or embedded in the function name or ARN.
Use `GetFunctionConcurrency` to read the function-wide reservation separately.
Deleting the reservation with `DeleteFunctionConcurrency` removes the `Concurrency` member from
subsequent unqualified `GetFunction` responses.

### Recursion Config

`PutFunctionRecursionConfig` stores `RecursiveLoop` (`Allow` or `Terminate`) on the function and
`GetFunctionRecursionConfig` reads it back, `Terminate` until one is put. The setting is
function-wide: it is read from `$LATEST` whichever version or alias is invoked.

CloudFormation applies `AWS::Lambda::Function.RecursiveLoop` on creation and updates the same
function when the value changes. In Floci, removing the property restores `Terminate`. If neither
template declares it, a stack update preserves the setting from `PutFunctionRecursionConfig`.

Under `Terminate`, a chain of Lambda destinations stops at 16 hops (see Asynchronous Invocation
Destinations below). Under `Allow`, the function is not stopped at that bound, as on AWS, so a
function that continues itself through a destination runs on until it stops invoking itself.

### Runtime Management Config

`PutRuntimeManagementConfig` stores `UpdateRuntimeOn` (`Auto`, `FunctionUpdate` or `Manual`) on
`$LATEST`, or on the published version its `Qualifier` names, and `GetRuntimeManagementConfig`
reads it back, `Auto` until one is put. `Manual` requires a `RuntimeVersionArn`, which Get returns;
the other modes return none. `PublishVersion` copies the setting of `$LATEST` into the new version,
which then keeps its own. Floci stores the setting only: every function runs on the image its
`Runtime` names, whatever the mode.

A CloudFormation `AWS::Lambda::Function` applies its `RuntimeManagementConfig` through
`PutRuntimeManagementConfig`, on create and on an in-place update, after checking the same rules
(an invalid `UpdateRuntimeOn` or a `Manual` setting without a `RuntimeVersionArn` fails the
resource before anything changes). A template that drops a `RuntimeManagementConfig` it declared
before puts the function back to `Auto`; a setting made through the API on a function whose
template never declared one is left alone.

A `Qualifier` that names an alias stands for the version the alias points to. IAM policies are matched against the
function ARN with the version or alias the request names, or without one when it names none.

### Asynchronous Invocation Retries and Dead-Letter Queues

An asynchronous invocation (`InvocationType: Event`) answers `202` immediately and runs on the background
pool. If the invocation fails, it is retried up to `MaximumRetryAttempts` (default: 2, total 3 attempts)
unless the event age exceeds `MaximumEventAgeInSeconds` (default: 21600 seconds, 6 hours). As in AWS, the
first retry waits one minute and the second two. `FLOCI_SERVICES_LAMBDA_ASYNC_RETRY_DELAY_SECONDS` sets the
first wait (the second is twice it), and `0` retries back to back for fast local test runs. A wait never runs
past `MaximumEventAgeInSeconds`, so an event that expires while waiting is reported then. Deleting the function
drops its pending retries without delivering a record, as AWS does.

An event invoked while the function's concurrency is in use is still accepted with `202` and queued, as AWS
does. An attempt that finds the concurrency in use waits for a permit without spending an attempt: it asks again
after 1 second, and each further wait doubles, up to 30 seconds, until the event expires. The waits start over at
1 second once an attempt runs. AWS backs off the same way up to 5 minutes; the lower cap notices a freed permit
sooner locally. An attempt whose container the host could not start waits the same way (see [When the host cannot
start a container](#when-the-host-cannot-start-a-container)). Under a reserved concurrency of `0`, an event is sent to
the `OnFailure` destination or the dead-letter queue at once, without an attempt, as AWS does. Its failure record
carries status `429` and a `TooManyRequestsException` response payload, which is Floci's own: AWS documents no content
for it.

When retries are exhausted, event age is exceeded, or the reserved concurrency is `0`:

- If an `OnFailure` destination is configured, the failure record is delivered to the destination.
- Otherwise, if a `DeadLetterConfig` (`TargetArn`) is configured on the function, the original request payload
  is delivered to the specified SQS queue or SNS topic with `RequestID`, `ErrorCode` (Number), and `ErrorMessage`
  (String, truncated to the first 1 KB) message attributes.
- If both are configured, Floci routes to the `OnFailure` destination rather than the dead-letter queue
  by design choice (AWS describes dead-letter queues as an alternative to an on-failure destination without
  specifying precedence).

### When the host cannot start a container

A container can fail to start for a reason that has nothing to do with the function. `Invoke` then answers
`ServiceException` (HTTP 500), as AWS does for a fault of its own, and not a function error, so that a caller which
retries Lambda's service errors does so. A state machine's task fails with `Lambda.ServiceException`. An `Event`
invocation goes back to the queue without spending an attempt, until the event's maximum age; that of a stack's custom
resource spends its attempts, so that the stack ends with the reason and not at its `ServiceTimeout`. The messages and
records of an event source mapping are delivered again, those of a stream until they are older than
`MaximumRecordAgeInSeconds`. The client of a function URL, or of a REST API's proxy integration, gets 502 as for a
function error, that of a REST API with the gateway response the API has for it, and is not told the reason. Each case is
logged as a warning, with its reason.

This holds only for the causes Floci knows to be the host's: Docker is not reachable, also while Floci no longer asks it
after several such failures, or the container runtime lost its
connection to systemd, or waited for it in vain, while it made the container's cgroup. Any other failed start is still
a function error of type `Lambda.InitError`, or of the type the runtime reported.

### Function logs under IAM enforcement

With IAM enforcement on, a function's output, its extensions' included, is written to CloudWatch Logs as its execution
role, whichever executor runs it: [AWS's page](https://docs.aws.amazon.com/lambda/latest/dg/monitoring-cloudwatchlogs.html)
says the role needs `logs:CreateLogGroup`, `logs:CreateLogStream` and `logs:PutLogEvents`, which the managed policy
`AWSLambdaBasicExecutionRole` gives it. `logs:CreateLogGroup` is asked only where the log group does not exist. What the
role may not create or write is left out of CloudWatch Logs; the function runs all the same, and its output is still in
Floci's own log. A role is asked for each line, so a change of its policies applies to an environment that is already
running, and an environment that started before its log group existed gets its log stream with the first line after it.

### Asynchronous Invocation Destinations

An asynchronous invocation delivers its result to the `OnSuccess` or `OnFailure` destination the configuration
names. Four of AWS's five destination kinds are supported, routed by the service in the destination ARN: an EventBridge
event bus, an SQS queue, an SNS topic, and another Lambda function. A function with no destination configured
is unaffected, and delivery never changes what the caller sees: the invoke still answers `202` immediately, and
a destination that rejects the record is logged rather than reported back.

With IAM enforcement on, the record, like the event of a dead-letter queue, is sent as the function's execution
role, which AWS's destinations page says has to hold the permissions of the destination: `sqs:SendMessage`,
`sns:Publish`, `events:PutEvents` or `lambda:InvokeFunction` on the target. The target's own policy also has to
allow the role when the target is in another account, as IAM asks of any request across accounts; AWS's page does
not say this of destinations, so it is not a measured behavior. A role that may not send drops the record with a
warning, which AWS counts as a `DestinationDeliveryFailures` or `DeadLetterErrors` datapoint, and the function's
own answer does not change. With IAM enforcement off nothing is asked of the role.

A target is also refused when it is set, with an `InvalidParameterValueException` and nothing stored, where AWS's
[evaluation suite](https://github.com/aws/aws-emulator-evaluation-suite/tree/f50b34c641b6bf6672ece25e44e6ac269475d276/behavioral) records that refusal
for a role that may not send to it:

| Request | Target | Message |
|---|---|---|
| `CreateFunction`, `UpdateFunctionConfiguration` with a `DeadLetterConfig` | queue, topic | `The provided execution role does not have permissions to call SendMessage on SQS`, or `Publish on SNS` |
| `PutFunctionEventInvokeConfig` | queue, event bus, function | `The function execution role does not have permissions to call SendMessage on <ARN>`, `PutEvents on <ARN>` or `InvokeFunction on <ARN>` |
| `PutFunctionEventInvokeConfig` | S3 bucket | `The function execution role does not have permissions to call ListBucket on S3` |
| `CreateEventSourceMapping` with an `OnFailure` destination | queue, topic | `The function execution role does not have permissions to call SendMessage on SQS`, or `Publish on SNS` |

The settings of a version or an alias are decided by the role of that version. Every other target is stored, and the
role is asked when a record is sent: what AWS answers for a topic in `PutFunctionEventInvokeConfig`, for a bucket in
`CreateEventSourceMapping`, and in `UpdateFunctionEventInvokeConfig` and `UpdateEventSourceMapping` has
not been measured. A stack whose update failed puts the former target back without asking the role.

Every destination receives the same invocation record AWS sends:

```json
{
  "version": "1.0",
  "timestamp": "2026-09-22T10:15:31.123Z",
  "requestContext": {
    "requestId": "8ea123e4-1db7-4aba-9559-05a9a25c8b78",
    "functionArn": "arn:aws:lambda:us-east-1:000000000000:function:bank-pawnshop:$LATEST",
    "condition": "Success",
    "approximateInvokeCount": 1
  },
  "requestPayload": { "bankId": "BANK-PawnShop" },
  "responseContext": { "statusCode": 200, "executedVersion": "$LATEST" },
  "responsePayload": { "bankId": "PawnShop", "rate": 3.5 }
}
```

On an EventBridge destination the record is the event `detail`, under the source `lambda` and the
detail type `Lambda Function Invocation Result - Success`, so a rule can match a field of the
function's own response at `detail.responsePayload.<field>`. A failed invocation carries the detail
type `Lambda Function Invocation Result - Failure`, a `condition` of `RetriesExhausted`, a
`responseContext.functionError` of `Unhandled`, and the error as its `responsePayload`. That
`functionError` member is present only on a failure record. The `approximateInvokeCount` field reflects
the actual number of attempts executed before completion or exhaustion.

An alias-specific destination configuration is used when the alias is invoked, whether the alias is named
in `Qualifier` or on the function name. If the alias has none, Floci checks the configuration on the
version that the alias resolves to.

Two limits are worth knowing:

- **An S3 `OnFailure` destination is not delivered.** AWS added an S3 bucket as a fifth
  destination kind, on failure only. Floci routes on the service in the destination ARN and has
  no `s3` arm, so such a record is dropped with a warning rather than written to the bucket. The
  configuration is still stored and read back, so Terraform and CloudFormation converge; only the
  delivery is missing.
- **A chain of Lambda destinations stops at 16 hops, but only a chain of Lambda destinations.** A
  function whose `OnSuccess` names another function would otherwise invoke forever; AWS halts such
  a chain at about the same depth through recursive loop detection, and here the record at the
  sixteenth hop is dropped with a warning. A function whose `RecursiveLoop` is `Allow` (see
  Recursion Config above) is not stopped there. The bound is keyed on the destination being a Lambda
  ARN, so a cycle that leaves and re-enters Lambda by another route is **not** bounded: a topic
  that fans back to the function, or a bus rule targeting it, each start a fresh chain at zero.
  Avoid configuring one until this is closed.

### Durable Functions

A function created with `DurableConfig` is a durable function. Invoking it through a version or
alias (`name:1`, `name:live`, `?Qualifier=1`) starts a durable execution. An unqualified name is
rejected, as on AWS. `X-Amz-Durable-Execution-Name` names the execution, and Floci generates a
UUID when it is absent. `X-Amz-Durable-Execution-Arn` returns the execution ARN. A
`RequestResponse` invoke blocks until the execution ends, waits included, and needs an
`ExecutionTimeout` of 15 minutes or less. `Event` answers 202 and the execution continues in the
background. Invocations through an ARN (EventBridge, Scheduler, function URLs, destinations) start
durable executions the same way.

The checkpoint protocol under `/2025-12-01` is the real one, so the Durable Execution SDK works
unchanged for steps, waits, step retries, callbacks, chained invokes and replay. Timers are persisted and fired by a
background sweep, so an execution survives a restart of Floci. A function that returns something
other than the `{Status, Result, Error}` envelope fails its execution with
`Invalid Status in invocation output.` A function that throws is re-invoked four more times, after
1, 2, 4 and 8 seconds, and then fails the execution with its error. AWS does the same over a few
minutes.

The operations under a child context closed without `ReplayChildren=true` are left out of the
invocation event and `GetDurableExecutionState`, as the API reference describes.

`DeleteFunction` of a durable function or one of its versions answers 202.

A callback (`createCallback`, `waitForCallback`) gets a callback id that the
`SendDurableExecutionCallback*` APIs complete. Its `TimeoutSeconds` and `HeartbeatTimeoutSeconds`
fail it with `Callback.Timeout` or `Callback.Heartbeat`, and each heartbeat restarts the heartbeat
timeout. A failure sent with an empty request body fails the callback but does not invoke the
function again, as on AWS, so the execution keeps waiting. The SDKs send `{}` when `Error` is
omitted, which does invoke it.

A chained invoke (`context.invoke`) runs another function with an input of up to 1 MB. A durable
target needs a version or alias and runs as its own durable execution, and its close completes the
operation as `SUCCEEDED`, `FAILED`, `TIMED_OUT` or `STOPPED`. Any other function is invoked once,
and an output over 1 MB fails the operation. A missing function or an unqualified durable one
fails the operation at once, and a target in another account or Region is rejected at checkpoint.
Stopping the parent leaves the child running, as on AWS.

Each durable execution gets an X-Ray trace header. It is built from the `X-Amzn-Trace-Id` header of
Invoke when the request carries one. `GetDurableExecution` returns it as `TraceHeader`. Every
invocation of the execution gets the same `Root` in `_X_AMZN_TRACE_ID`. A `PassThrough` function
gets the `Parent` of the execution. When the header has none, the function gets only the `Root` if
`Sampled=1`, and a new `Parent` on each invocation if `Sampled=0`. An `Active` function gets a new
`Parent` on each invocation.
A durable execution started by a chained invoke takes its header from
`ChainedInvokeOptions.XAmznTraceId`, or from the calling execution when that is absent. A plain
function invoked this way gets the same header.

`GetDurableExecutionHistory` leaves payloads out unless `IncludeExecutionData=true` is sent. The
API reference names `true` as the default, but AWS answers this way.

`SendDurableExecutionCallbackSuccess` takes a result of up to 1 MB. The API reference names 256 KB,
but AWS accepts 1 MB and rejects one byte more.

The public `public.ecr.aws/lambda` images do not bundle the SDK that the managed runtimes carry.
Add `aws-durable-execution-sdk-python` or `@aws/durable-execution-sdk-js` to your deployment
package.

Not emulated yet:

- The execution role's `lambda:InvokeFunction` permission before a chained invoke. `TenantId` is
  recorded in the history only.
- Durable executions started by Step Functions or by an event source mapping. These invoke the
  function as a plain one.
- Payload encryption. `KMSKeyArn` is stored and returned only.
- EventBridge status-change events and a dead-letter queue or destinations for durable
  executions.
- The `Lineage` field AWS adds to the trace header.
- The per-execution limits of 3,000 operations and 100 MB of persisted payload.
- The `Deleting` state AWS shows for about a minute after `DeleteFunction` of a durable function.
  Floci removes it at once.

### Tenant isolation

`TenancyConfig={TenantIsolationMode=PER_TENANT}` of `CreateFunction` (and of `AWS::Lambda::Function`
and `AWS::Serverless::Function`) makes a function
[isolate its tenants](https://docs.aws.amazon.com/lambda/latest/dg/tenant-isolation.html). It is set
when the function is created and stays; a stack replaces the function when the property is added or
dropped.

- Every invocation names its tenant: `TenantId` (header `X-Amz-Tenant-Id`) of `Invoke` and
  `InvokeWithResponseStream`, with 1 to 256 letters, digits, spaces and `._:/=+-@`. An invocation
  without one is refused with `InvalidParameterValueException`, and so is one with a tenant for any
  other function.
- An environment serves the tenant it was started for and no other. The runtime reads the tenant from
  the header `Lambda-Runtime-Aws-Tenant-Id`, which the AWS runtimes report as `tenantId` of the
  function's context.
- A REST API names the tenant with the integration's request parameter
  `integration.request.header.X-Amz-Tenant-Id`. A client's own `X-Amz-Tenant-Id` header names none
  unless the integration maps it. Step Functions names it with `TenantId` of `lambda:invoke`, and a
  chained invoke of a durable function with its `TenantId`.
- HTTP APIs, event source mappings and the other services that call functions name no tenant, so they
  cannot invoke such a function.
- Function URLs, provisioned concurrency and SnapStart are refused for it, as on AWS.

AWS's limit of 2,500 tenant environments for every 1,000 concurrent executions is not applied.

## Extensions and the Telemetry API {#extensions}

Floci starts every executable a layer or an image puts directly under `/opt/extensions` and serves
the [Extensions API](https://docs.aws.amazon.com/lambda/latest/dg/runtimes-extensions-api.html) and
the [Telemetry API](https://docs.aws.amazon.com/lambda/latest/dg/telemetry-api.html) at
`AWS_LAMBDA_RUNTIME_API`. External extensions need the Docker executor.

**When an invocation ends.** As on AWS, the caller gets the response as soon as the runtime sends
it, and the execution environment stays busy until every extension registered for `INVOKE` asks for
its next event. Until then the environment takes no other invocation and counts against the
function's concurrency, so an invocation sent right after the response can start a second container.
The function's `Timeout` covers the extensions' work too: an environment whose extensions are still
busy when it passes is stopped, and the next invocation starts cold. An extension that never asked
for a first event, or whose process ended, is not waited for. A function without extensions is not
affected.

**Subscribing.** An extension subscribes with `PUT /2022-07-01/telemetry` before it asks for its
first event. The types are `platform`, `function` and `extension`, and the buffering limits are
those of AWS:

| Setting | Minimum | Maximum | Default |
|---|---|---|---|
| `maxItems` | 1,000 | 10,000 | 10,000 |
| `maxBytes` | 262,144 | 1,048,576 | 262,144 |
| `timeoutMs` | 25 | 30,000 | 1,000 |

Floci posts the batches to the listener named in `destination.URI`, whose host must be
`sandbox.localdomain` or `sandbox`. Bind the listener to one of those names or to `0.0.0.0`, not to
`localhost`. A batch the listener does not answer with a `2xx` status is sent again with a growing
delay. Events that no longer fit in the buffer meanwhile, and log lines larger than `maxBytes`, are
dropped and counted in a `platform.logsDropped` event, and the invocation never waits for the
listener. Before Floci stops an environment it sends what is still
buffered, for up to half a second, and then the `SHUTDOWN` event.

The platform events are `initStart`, `initRuntimeDone`, `initReport`, `extension`,
`telemetrySubscription`, `start`, `runtimeDone`, `report` and `logsDropped`.
`platform.runtimeDone` is sent when the runtime asks for its next invocation, without waiting for
extensions, and `platform.report` once they are done too.

Differences from AWS:

- Only HTTP destinations get telemetry. A `TCP` destination is answered with `202` and
  `Telemetry.NotSupported`, which AWS documents for local testing environments.
- The same `202` answers a subscription when Floci does not see the container's own address, so it
  cannot reach the listener: with Docker Desktop and Floci running natively, with
  `--network host`, and with the Kubernetes and process executors. With security group enforcement on,
  a function in a VPC gets it too, because its network interface takes no connection from outside.
- An environment takes 10 subscriptions, a limit AWS does not document. One more is answered with
  `403` and `Telemetry.TooManySubscriptions`. Subscribing to the same destination again replaces the
  earlier subscription.
- A subscriber gets up to 1,000 events and 256 KiB from before it subscribed. Older log lines are
  counted in `platform.logsDropped`.
- `maxMemoryUsedMB` is the function's memory size, because Floci does not measure the memory used.
- Log lines come from Docker, so a line can arrive after the `platform.runtimeDone` of its
  invocation.
- An extension that exits does not fail the environment, where AWS reports `Extension.Crash`.
- A handler error is a `platform.runtimeDone` with status `success`, because the runtime reported it
  and carried on. A runtime that exits is an `error` with `Runtime.ExitError`,
  even after its response.
- The older Logs API (`PUT /2020-08-15/logs`) is not served.

## Response streaming

`InvokeWithResponseStream` answers with an `application/vnd.amazon.eventstream` body. It has one
`PayloadChunk` event for each chunk the function streams and one `InvokeComplete` event at the end.
A function that does not stream sends its whole response as one `PayloadChunk`. Every invocation
type runs the function, so `DryRun` and `Event` stream like `RequestResponse`.

`X-Amz-Executed-Version`, `x-amzn-Remapped-Content-Type`, `Qualifier`, `X-Amz-Client-Context` and
`X-Amz-Log-Type: Tail` are supported. With a log tail, `InvokeComplete` carries `LogResult`.
`InvokeComplete` carries `ErrorCode` for a failed invocation. An error a streaming handler throws
also sets `ErrorDetails`, a timeout is `Sandbox.Timeout`, and a runtime that exits in the middle of
a stream is `Runtime.TruncatedResponse`.

## Code signing configuration pagination

`ListCodeSigningConfigs` accepts `MaxItems` from 1 to 10,000 and returns `NextMarker`
when more configurations remain. Pass that value as `Marker` to continue listing.
Omitting `MaxItems` returns up to 10,000 configurations. Markers are signed and scoped
to the account and region; the final page omits `NextMarker`.

## Hot-Reloading via Reactive S3 Sync

Floci supports automatic hot reload for S3 deployments as a local development convenience.
AWS normally copies the deployment package: overwriting its S3 object alone does not redeploy the function.

When a Lambda function is created using an S3 bucket and key, Floci maintains a link between the function and its source object. Any subsequent update to that S3 object (e.g., via `s3:PutObject`) automatically triggers a reactive synchronization:

1.  **Detection**: Floci detects the S3 update via an internal event system.
2.  **Synchronization**: The new code is automatically re-extracted to the local code storage.
3.  **Invalidation**: Any active "warm" containers for that function are proactively drained.
4.  **Reload**: The very next invocation starts a fresh container with the updated code.

This allows you to update your Lambda code by simply re-uploading your ZIP to S3, without having to manually call `UpdateFunctionCode` or restart any containers.
An upload of the package the function already has changes nothing, neither the function nor its warm containers.

The sync reads the object as it is after the upload, also for a function that was given an `S3ObjectVersion`, and
asks no caller for permission: who linked the function to the object was checked then.

A function deployed with an `S3ObjectVersion` keeps that version: it is not linked to its object, and later uploads leave it alone.

Published versions retain their own code snapshots. Reactive sync updates only `$LATEST`;
publication and extraction share the per-function lock so a version cannot capture a partial update.

A function another account's `UpdateFunctionCode` deployed from its own bucket follows that bucket: an
upload to a bucket of the same name in the function's own account does not redeploy it.

### Example

```bash
# 1. Create a function linked to S3
aws lambda create-function \
  --function-name my-function \
  --code S3Bucket=my-bucket,S3Key=function.zip \
  ...

# 2. Invoke (starts a warm container)
aws lambda invoke --function-name my-function out.json

# 3. Update the code in S3 (Triggers Reactive Sync)
aws s3 cp updated-function.zip s3://my-bucket/function.zip

# 4. Invoke again (automatically picks up the new code)
aws lambda invoke --function-name my-function out.json
```

!!! note "Local development behavior"
    This mechanism requires no custom configuration or special strings. It uses standard AWS SDK and CLI calls; automatic redeployment after an S3 upload is a Floci convenience.

### Configuration {#reactive-s3-sync-configuration}

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_LAMBDA_REACTIVE_S3_SYNC_ENABLED` | `true` | Re-deploy a function when the S3 object it was deployed from is overwritten. `false` only stores the object, as AWS does |
| `FLOCI_SERVICES_LAMBDA_REACTIVE_S3_SYNC_ASYNC` | `false` | Re-deploy in the background, so the upload returns without waiting for it |

By default the re-deploy runs inside the upload: `PutObject`, `CopyObject` or
`CompleteMultipartUpload` returns only once the function has its new code. With
`FLOCI_SERVICES_LAMBDA_REACTIVE_S3_SYNC_ASYNC=true` the upload returns at once, and the
function reports `LastUpdateStatus` `InProgress` until the re-deploy finishes. Wait for it
before invoking, or the invocation may still run the previous code:

```bash
aws s3 cp updated-function.zip s3://my-bucket/function.zip
aws lambda wait function-updated --function-name my-function
aws lambda invoke --function-name my-function out.json
```

Uploads that arrive while a re-deploy is running are coalesced: the next re-deploy reads the
object as it is when it starts, so a burst of uploads costs at most one more. A re-deploy that
fails, for example because the object is not a valid ZIP, leaves the previous code in place and
reports `LastUpdateStatus` `Failed` with a `LastUpdateStatusReason` until the function's next
successful update: a re-deploy, `UpdateFunctionCode` or `UpdateFunctionConfiguration`, since the
status describes the last update of either kind. The status is kept in memory and is not persisted.

## Hot-Reload via Bind Mount

For the tightest inner-loop development cycle, Floci supports a **bind-mount hot-reload** mode. Instead of packaging code into a ZIP and uploading it to S3, you point Floci directly at a directory on your host machine. The directory is bind-mounted read-only into `/var/task` inside the container, as `/var/task` is read-only in AWS Lambda, so every invocation runs the files as they currently exist on disk, with no upload or redeploy.

This is enabled by using the magic bucket name `hot-reload` when creating a function:

```bash
aws lambda create-function \
  --function-name my-function \
  --runtime nodejs22.x \
  --role arn:aws:iam::000000000000:role/lambda-role \
  --handler index.handler \
  --code S3Bucket=hot-reload,S3Key=/absolute/path/to/your/code \
  --endpoint-url http://localhost:4566
```

The `S3Key` must be an **absolute path** reachable by the Docker daemon. When Floci runs in Docker Compose, this is the path on the Docker host (the machine running Docker), not the path inside the Floci container.

### How it works

1. `CreateFunction` with `S3Bucket=hot-reload` marks the function as a hot-reload function; `S3Key` is stored as the host-side path.
2. On each invocation, Floci checks the stored path against the current allow-list and starts a **fresh ephemeral container** with the host path bind-mounted at `/var/task`.
3. The container executes the files as they exist at invocation time. Editing a file and immediately invoking picks up the change without any API call.
4. After the invocation completes the container is stopped and removed, ensuring the next invocation always sees the current state of the directory.

### Configuration

Hot-reload must be enabled explicitly, together with an allow-list of the directories functions may mount. By default it is disabled so that `S3Bucket=hot-reload` is treated as a regular S3 bucket name.

```bash
FLOCI_SERVICES_LAMBDA_HOT_RELOAD_ENABLED=true

# Required: the host directories functions may mount (comma-separated)
FLOCI_SERVICES_LAMBDA_HOT_RELOAD_ALLOWED_PATHS=/home/user/projects
```

An `S3Key` is accepted when it is one of the listed directories or inside one. `.` and `..` segments are resolved first, so `/home/user/projects/../secrets` and a sibling such as `/home/user/projects-old` are rejected. Symbolic links on the Docker host are not resolved by Floci, so list only directories that hold your code, never one Floci or anything else writes untrusted content into. A path containing `:` is rejected. Without an allow-list every hot-reload path is refused with `InvalidParameterValueException`, and Floci logs a warning at startup. Whatever the allow-list says, a path that names the host root, `/var`, `/proc`, or anything under `/run` or `/var/run`, where the Docker socket lives or can be reached, is refused too. That check reads the path as written, after `.` and `..` are resolved; Docker follows a symbolic link when it mounts, so a link inside an allowed directory can still reach those directories, and the allow-list itself is what keeps a function to your code.

The check runs again each time a hot-reload function starts, against the settings Floci runs with then. A function stored before the allow-list changed, or before an upgrade to a Floci that requires one, fails to start until its directory is allowed: `Invoke` answers with a `Lambda.InitError` that names the function and why its directory was refused.

**Docker Compose setup**: enable the feature, list your code directory, and share the Docker socket:

```yaml
services:
  floci:
    volumes:
      - /var/run/docker.sock:/var/run/docker.sock
    environment:
      FLOCI_SERVICES_LAMBDA_HOT_RELOAD_ENABLED: "true"
      FLOCI_SERVICES_LAMBDA_HOT_RELOAD_ALLOWED_PATHS: /home/user/projects
```

### CloudFormation and SAM

`AWS::Lambda::Function` accepts the same pair. A template whose `Code` is
`{"S3Bucket": "hot-reload", "S3Key": "/absolute/path"}` is handed to Lambda unchanged instead of
being resolved against S3, so the stack creates a hot-reload function and reaches
`CREATE_COMPLETE`. A SAM `CodeUri` of `s3://hot-reload//absolute/path` expands to the same `Code`:
the double slash keeps the key absolute, because SAM takes everything after the first slash as the key.
Redeploying the stack with an unchanged path is a no-op for the code; a changed path updates the
function's bind mount through `UpdateFunctionCode`. Lambda's own hot-reload checks still apply, so
a stack whose hot-reload path is relative, outside the allow-list, used without an allow-list, or
used while hot-reload is disabled fails with Lambda's error as the resource status reason.

### Limitations

- The `S3Key` path is interpreted by the **Docker daemon**, not by Floci. When Floci itself runs inside Docker, the path must exist on the Docker host machine, not inside the Floci container.
- Hot-reload containers are always ephemeral, so there is no warm-container reuse. Each invocation pays a cold-start penalty.
- `UpdateFunctionCode` on a hot-reload function converts it back to a standard Zip function (the hot-reload bind-mount is removed).
- S3 reactive sync is skipped for hot-reload functions because edits are picked up directly from disk.

### Difference from Reactive S3 Sync

| | Reactive S3 Sync | Bind-Mount Hot-Reload |
|---|---|---|
| Trigger | Upload a new ZIP to S3 | Edit files on disk |
| Cold start | Only after upload | Every invocation |
| Requires upload step | Yes | No |
| Works without `hot-reload` enabled | Yes | No |
| Path on host required | No | Yes |

!!! note "Concurrency enforcement"
    Reserved concurrency is enforced function-wide: invocations of every
    version and alias count against the function's reservation, and
    synchronous invocations beyond the reserved value return
    `TooManyRequestsException` (HTTP 429). Asynchronous invocations beyond it
    are accepted and queued until a permit frees; under a reservation of zero
    they go to the failure destination without an attempt (see above).
    Functions without a reserved value share a **per-account-per-region**
    pool. AWS Lambda's "account-level" limit is in fact a
    per-account-per-region quota, and Floci mirrors that by partitioning
    counters on the ARN's account and region segments. The pool size (default 1000) is
    configurable via `floci.services.lambda.region-concurrency-limit` and
    applies independently to each account and region. `PutFunctionConcurrency` validates
    that the requested value leaves at least
    `floci.services.lambda.unreserved-concurrency-min` (default 100) available
    for unreserved functions in that account and region.

    Deleting a function drains only its account and region across all published versions.
    Same-named functions in another account or region retain their warm environments.

    Reducing or clearing a function's reserved value does not kill
    invocations that are already in flight. This matches AWS, which
    applies changes only to new invocations. As a consequence, during the
    drain window `Σreserved-inflight + unreserved-inflight` can briefly
    exceed `region-concurrency-limit`.

The local `/_api/{functionName}/{path}` proxy invokes a function with an API Gateway v1 proxy event.
With IAM enforcement on, the request has to be signed by a caller allowed `lambda:InvokeFunction` on the function.
It reads the response `Content-Type` header without regard to casing, including `content-type`;
a response body without that header defaults to `application/json`.

Function URLs are also reachable directly on `/{proxy:.*}` under the Lambda URL controller, which routes the request into the normal `Invoke` path.

Function and alias URL lookups drop the previous URL ID when an existing URL configuration is deleted or replaced, including when an in-memory stored instance is changed before it is saved. Saving another function keeps its URL lookup intact.

The event's `requestContext.http.sourceIp` is the address of the connection the request arrived on, as Lambda's
[request payload](https://docs.aws.amazon.com/lambda/latest/dg/urls-invocation.html) defines it ("the source IP
address of the immediate TCP connection making the request"). With [TLS](../configuration/tls.md) on, it is the client Floci's
TLS proxy accepted, not the proxy's own loopback connection. The controller reads no forwarding header itself, so a
client's `X-Forwarded-For` doesn't change it (the header still reaches the event's `headers`); only behind a proxy
that Quarkus's own proxy settings trust (Floci configures none) does Quarkus give the request the address that proxy
forwards, and the client Floci's TLS proxy accepted still comes first.

`ListFunctionUrlConfigs` lists the unpublished function's URL and its alias URLs.
It accepts `MaxItems` from 1 through 50, defaulting to 50, and resumes with `Marker`.
Pagination uses Lambda's shared validation: out-of-range integers return
`ValidationException`, non-integers return `SerializationException`, and an invalid
marker returns `InvalidParameterValueException` with `Invalid pagination key.`.
Missing or inaccessible function references return `ResourceNotFoundException`.

A function URL with `InvokeMode: RESPONSE_STREAM` streams the response: each chunk the handler writes reaches the caller as it is written. When the handler uses `awslambda.HttpResponseStream.from`, the status code, headers and cookies come from its prelude. Otherwise the response is a `200` with the content type the handler set, `application/octet-stream` by default. A function that fails before its stream starts, in its init or by timing out, answers `502`. An error the handler throws ends the body where it stopped, an empty `200` if it wrote nothing: the runtime reports it in HTTP trailers, which Floci does not read for a function URL. A handler that does not stream is answered as with `BUFFERED`.

Function URLs are not available in AWS GovCloud (US) or in the China Regions
([GovCloud guide](https://docs.aws.amazon.com/govcloud-us/latest/UserGuide/govcloud-lambda.html),
[China guide](https://docs.amazonaws.cn/en_us/aws/latest/userguide/lambda.html)), so
`CreateFunctionUrlConfig` and `ListFunctionUrlConfigs` return `InvalidParameterValueException`
in those regions, and an `AWS::Lambda::Url` in a CloudFormation stack there fails with it. See
[AWS Partitions](../configuration/partitions.md).

**Versions:** `CreateFunction` and `UpdateFunctionCode` honour `Publish`, publishing a version
and reporting it in the response's `Version`. The two differ in the ARN they return, matching the
live service: `CreateFunction` keeps the unqualified `FunctionArn` while `UpdateFunctionCode`
returns the qualified one (`...:function:name:2`), as `PublishVersion` does. Without `Publish`
both answer for `$LATEST` and create nothing. `PublishVersion` publishes nothing for a function that has
not changed since its last version and returns that version, with the description it has; one with
another `Description` is published in floci all the same. `UpdateFunctionConfiguration` has no `Publish`
parameter in the AWS API and none here.

On a cold launch, `AWS_LAMBDA_FUNCTION_VERSION` contains the executing version:
`$LATEST` for an unqualified invocation and the published version number for a
version or alias invocation. This follows the
[Lambda environment variable contract](https://docs.aws.amazon.com/lambda/latest/dg/configuration-envvars.html#configuration-envvars-runtime)
and was checked against live AWS in `us-east-1` on October 12, 2026 at 19:49 UTC.
`AWS_LAMBDA_INITIALIZATION_TYPE` is `on-demand`, or `provisioned-concurrency` in an environment of a
provisioned concurrency configuration. A SnapStart version has `on-demand`, too, because Floci
starts it without a snapshot.

`DeleteFunction` honours `Qualifier` — it removes that published version only, leaving `$LATEST`,
the other versions and the function's aliases in place; without a qualifier the whole function
goes. Version numbers are never reused: a function that is deleted and created again goes on with
the next one. Matching the live service, deleting `$LATEST` by qualifier and naming an alias are both
rejected with `InvalidParameterValueException`. A version referenced by an alias, either as its primary
version or in `AdditionalVersionWeights`, returns `ResourceConflictException`. Deleting a version that
does not exist succeeds silently.

A version referenced as either an alias's primary target or an `AdditionalVersionWeights`
entry cannot be deleted. Removing that reference allows the same qualified delete request
without changing the other versions. `UpdateAlias` preserves weights when `RoutingConfig`
is omitted; an explicitly empty weights map or routing object clears them. Scalar or list values for
the `AdditionalVersionWeights` field are rejected before alias changes. These are alias configuration and deletion rules;
weighted invocation and provisioned allocation support are unchanged.

`AddPermission`, `RemovePermission`, `UpdateAlias` and `PublishVersion` with a `RevisionId` other than the latest answer
`412` `PreconditionFailedException` and change nothing, as `UpdateFunctionCode` and `UpdateFunctionConfiguration` do. A
policy's revision is the one `GetPolicy` answers; it moves with the policy's statements, not with the function. A
published version gives the function a new revision too; with nothing changed since, publishing again answers that
version and keeps the revision, which AWS's pages leave open.

`UpdateFunctionCode` and `UpdateFunctionConfiguration` change `$LATEST` alone. A name with a version or an alias answers
`InvalidParameterValueException`, "This API only supports unqualified ARN or $LATEST.", and changes nothing.
`CreateAlias` and `UpdateAlias` answer `404` `ResourceNotFoundException` for a `FunctionVersion` the function doesn't
have; an alias stored with one stays, and its other members can be changed.

**AWS-managed layers:** a layer AWS publishes for every account attaches to a function by its ARN with no
configuration (`lambda/aws-managed-layers.tsv` lists each region's owner account, from the AppConfig and
CloudWatch Lambda Insights documentation). Lambda Insights attaches and mounts nothing. The AWS AppConfig agent
(`AWS-AppConfig-Extension`, also `-Arm64`) is served on the function's `localhost:2772`, or the port its
`AWS_APPCONFIG_EXTENSION_HTTP_PORT` names, by a small relay container in the function's network namespace. The relay
leads to the function's Runtime API connection, which only that function can use, so the agent answers in every VPC,
whatever its routes and endpoints allow. As the Runtime API's, its requests are not encrypted on the Docker network.
Floci answers `GET /applications/{application}/environments/{environment}/configurations/{profile}` for the function's
own account and region, with `flag=` selection on a feature flag profile. A layer of one of
these names in any other account or region is refused as every other account's layer is. With
`AWS_APPCONFIG_EXTENSION_ROLE_ARN` the agent reads in that role's account, and with a manifest given as JSON in
`AWS_APPCONFIG_EXTENSION_MANIFEST` it reads a configuration in the account of the role its `credentials` name. A
manifest kept in a file or in AppConfig, the prefetch list and the poll interval are not modelled: each request reads
the deployed configuration. Under IAM enforcement the agent reads as the function's execution role session, as the
agent does with the function's credentials:
- the session must be allowed `appconfig:StartConfigurationSession` and then `appconfig:GetLatestConfiguration` on
  `application/<id>/environment/<id>/configuration/<profile id>`;
- the decision reads the session's identity, boundary and session policies and the account's SCPs, with
  `lambda:SourceFunctionArn` naming the function;
- a role the variables name has to be one that session may assume, with the external ID and session name they give,
  and has to be allowed both actions itself. A manifest's role is assumed as the role for every read when there is one;
- a function with no session, or a session or role refused, is answered 403 with nothing read;
- the configuration is then read by the IDs that check was made on.

Under enforcement, attaching an AWS-managed layer is decided as `lambda:GetLayerVersion` on its layer version, which
the layer grants to any principal, as a public layer's policy does.

`CreateAlias` and `UpdateAlias` join two versions with `AdditionalVersionWeights` only where
[AWS does](https://docs.aws.amazon.com/lambda/latest/dg/configuring-alias-routing.html): the weights name one version
beside the alias's own, and both are published and have the same execution role and the same dead-letter queue, or
none. Anything else is refused with `InvalidParameterValueException`, and a version that does not exist with
`ResourceNotFoundException`. An alias stored with other versions or weights keeps them until one of them changes.

Lambda [never reuses a version number](https://docs.aws.amazon.com/lambda/latest/dg/configuration-versions.html),
and neither does Floci. A function deleted and created again under the same name goes on with the
number after the last one published, also after a restart with persistent storage. A stack that is
deleted and deployed again therefore publishes the next version, not version 1. For this Floci keeps
one counter per account, Region and function name that has published a version.

**Layers:** `PublishLayerVersion`, `GetLayerVersion`, `GetLayerVersionByArn`, `ListLayerVersions`,
`ListLayers`, and `DeleteLayerVersion` are implemented, with real local storage under
`{lambda.codePath}/layers/{account}/{region}/{name}/{version}`, in `memory` mode in a
[directory of the run](../configuration/storage.md#files-of-a-run-in-memory-mode) there. `ListLayers` and `ListLayerVersions` honour
`CompatibleRuntime`, `CompatibleArchitecture`, `MaxItems` (1-50, defaulting to 50) and `Marker`,
and always emit `NextMarker`, null on the last page. Under a filter, `LatestMatchingVersion` is
the newest version that matches rather than the newest overall, and a layer with no matching
version is omitted; a version published without `CompatibleArchitectures` matches neither
architecture. `Marker` is opaque and signed with a key generated at startup, so a fabricated,
edited or previous-run token is rejected with `InvalidParameterValueException` rather than
applied as a cursor. One divergence: a parameter sent with an empty value
(`?CompatibleRuntime=`) is treated as absent rather than rejected, because RESTEasy binds an
empty query value as null. Resolution honours the ARN's
account and partition: an ARN naming another account resolves to nothing rather than to a
same-named layer of the caller's own, matching the live service, which answers that case with
`AccessDeniedException` and never substitutes. `CreateFunction`/`UpdateFunctionConfiguration`
validate each `Layers` ARN in the caller's own account eagerly against that storage, matching
real AWS - an unresolvable one is rejected with `InvalidParameterValueException: Layer version
... does not exist.`, not silently accepted.

`DeleteLayerVersion` accepts either a layer name or an unversioned layer ARN, with
`VersionNumber` supplied separately. ARN deletion resolves the stored version in the ARN's
region. IAM checks use that same layer-version ARN; another
account's ARN cannot select a same-named layer in the caller's account.

A deleted layer version can no longer be read, listed or attached, by its owner or by an account it was shared with.
As on AWS, the functions and published versions that have it, in any account, keep its content, until the last of
them is deleted or gets other layers. A layer's version number is never used again, also when all of its versions are
deleted. When Organizations permanently closes the owner's account, its layers' content and records and the numbers of
its deleted versions go; when it closes an account whose functions have another account's layer, they let go of it, so
a deleted version that only they had goes with them.

An ARN naming another account or another partition is answered on the live service by the layer's
resource policy: an AWS-managed public layer resolves, and everything else is
`AccessDeniedException`. Measured on `CreateFunction` in ap-southeast-1, a foreign-account ARN and
a cross-partition ARN return the same `AccessDeniedException`, so Floci returns that for both.
Floci cannot fetch real AWS content, so it cannot tell a public layer from a private one. It does resolve
a layer another account of this Floci published and granted to the caller (see Layer permissions below);
refusing is the faithful default for every other foreign ARN, being the answer AWS gives to every
foreign ARN except a public or granted one.

Set `floci.services.lambda.accept-external-layer-arns: true`
(`FLOCI_SERVICES_LAMBDA_ACCEPT_EXTERNAL_LAYER_ARNS`) to record a same-partition foreign ARN on the
function instead of refusing it, which is what a stack attaching Powertools, the AppConfig
extension or a vendor-published layer needs. The trade is explicit: with it on, Floci also accepts
an ARN AWS would refuse with `AccessDeniedException`, so a typo or a private third-party layer
passes here and fails on deploy. The content is never mounted at `/opt` either way, and a warning
is logged at attach time and again at invoke; publish your own copy of the content locally under a
name you control if the handler needs it at runtime.

A layer ARN outside the caller's partition is refused whatever that setting says. Partitions are
isolated, so no resource policy can ever make such a layer readable, and `GetLayerVersionByArn`
rejects one outright with `InvalidParameterValueException: Invalid layer version ...`.

**Layer permissions:** `AddLayerVersionPermission`, `GetLayerVersionPolicy` and
`RemoveLayerVersionPermission` keep a layer version's resource-based policy, the statements granting
`lambda:GetLayerVersion` to an account (written as its root ARN), to everyone (`*`), or to an
organization (`*` with `OrganizationId`, as `aws:PrincipalOrgID`), each with a revision that a
`RevisionId` must match. The answers are AWS's own: a statement id already in the policy is a
`ResourceConflictException` that leaves the revision as it was, a stale `RevisionId` a
`PreconditionFailedException`, an organization with an account principal an
`InvalidParameterValueException`, a policy past 20480 characters a `PolicyLengthExceededException`,
and a version that never had a policy and one whose every statement was removed answer
`GetLayerVersionPolicy` differently ("No policy is associated with the given resource." and "Layer
version ... does not have any resource policy."). The policy goes with the version when it is deleted.
Under IAM enforcement it is the version's resource policy, owned by the account in its ARN, so a caller
in another account is refused `lambda:GetLayerVersion` on it until the owner grants that account, as
AWS's "the owner of that account must grant your account permission in a resource-based policy" says.
A layer version of another account of this Floci whose policy allows the caller `lambda:GetLayerVersion`
(its account root or `*`, or `*` with an `aws:PrincipalOrgID` condition the caller's organization meets)
is read as the owner's layer: `GetLayerVersion` with the ARN as `LayerName`, `GetLayerVersionByArn`,
`CreateFunction` and `UpdateFunctionConfiguration` resolve it, and a function in the granted account
mounts it at `/opt` when the policy allows that account's root. A policy naming only a user or a role of
the account shares the layer with that caller's requests but does not mount it when the function starts,
which has no caller to ask. A layer with no policy, one naming other accounts, one whose condition the
caller does not meet, and one that does not exist stay refused or missing exactly as before, and a
layer shared with a caller is only read: `DeleteLayerVersion`, `AddLayerVersionPermission`,
`GetLayerVersionPolicy` and `RemoveLayerVersionPermission` act on the caller's own layer versions alone.
With IAM enforcement on, the caller's own policies are asked for `lambda:GetLayerVersion` as well, so a
grant in the layer's policy alone does not let a caller whose own policies do not allow it use the layer.

A function of another account that has a layer version keeps running with it when the owner deletes the version or
removes the permission, as the developer guide says: "any Event Function that already references the deleted layer
version continues to run with that layer content" ([Deleting a layer
version](https://docs.aws.amazon.com/lambda/latest/dg/creating-deleting-layers.html)), and "Event Functions that
already use the layer version can continue to use it" ([Controlling access to Lambda
layers](https://docs.aws.amazon.com/lambda/latest/dg/layers-permissions.html)). Floci records, with the layer version,
the accounts that had a function with it and that its policy shared it with at that moment, and mounts the version for
those accounts only. A function that merely holds the ARN, as one made with `accept-external-layer-arns` does, is not
given a layer that was never shared with its account. An account is dropped from the record with its last function
that has the version, and a deleted version goes with the last function of any account that has it. When
Organizations permanently closes an account, the account is dropped from every version kept for it and a deleted
version that only its functions had goes with them. This is looked up from the layer versions, so it also holds when
the purge runs again after a restart, once the account's functions are gone, and a start lets go the same way of
every version that no function has. Nothing new can
attach the version: the deletion hides it from every request, and a removed permission refuses new attachments, also
from an account whose function has the version while `accept-external-layer-arns` is on.

**Layers under IAM enforcement:** `CreateFunction` and `UpdateFunctionConfiguration` are also
checked as `lambda:GetLayerVersion` on each layer version their `Layers` give, as the developer
guide's "Make sure that you have permission to call the GetLayerVersion API on the layer version"
says, so a caller allowed to create or update functions but not to read a layer version is refused
that layer. A request giving no `Layers` is not checked as it. Another account's layer version is
checked on its own ARN alone, against its owner's policy, never as a same-named layer of the
caller's, as Lambda never substitutes one.
The layers of an `AWS::Lambda::Function` in a CloudFormation stack are checked in the same way, against
the stack's service role, or the caller of the stack operation without one. An update that leaves the
function's layers as they are needs no permission for them.

**Layer archives in S3 under IAM enforcement:** `PublishLayerVersion` with `S3Bucket` and `S3Key` reads
the object as the caller, who needs `s3:GetObject` on it, and `s3:GetObjectVersion` too when the request
gives an `S3ObjectVersion`, as the developer guide says ("Lambda reads the object with the principal's
credentials", [Controlling access to Lambda layers](https://docs.aws.amazon.com/lambda/latest/dg/layers-permissions.html)).
The caller's own policies, its session's and the bucket's decide as they do for the caller's own
`GetObject`, so an object of another account needs both sides to allow it, and an object encrypted with
a KMS key needs `kms:Decrypt` on the key. A CloudFormation stack reads the object as its role or, without
one, as whoever runs the stack operation. A caller refused the read gets an `AccessDeniedException` and
no layer version; its message is the refusal of S3 or KMS, as AWS documents none.

**Function code in S3 under IAM enforcement:** `CreateFunction` and `UpdateFunctionCode` with `S3Bucket`
and `S3Key` read the object as their caller too, with the same permissions and the same refusal, and so
does an `UpdateFunctionCode` with `DryRun`, which changes nothing. The developer guide names no principal
for this copy of a function's code, so Floci holds it to the rule for layers. (For the `REFERENCE` storage
mode, which Floci does not implement, it asks for a bucket policy that grants the
[Lambda service principal](https://docs.aws.amazon.com/lambda/latest/dg/configuration-self-managed-storage.html).)
`S3ObjectVersion` is the version that is read.
A caller that updates another account's function needs the permissions of its own account on the object,
whatever the function's owner may read.

**GetFunction's tags under IAM enforcement:** `GetFunction` returns `Tags` only to a caller allowed
`lambda:ListTags` on the function, as the API reference says ("Lambda returns tag data only if you
have explicit allow permissions for lambda:ListTags"); a caller allowed `GetFunction` alone, or
denied `lambda:ListTags`, reads the function without them. For another account's function,
`lambda:ListTags` is checked on that function, which its policy decides as it does the read, not on
the caller's function of that name. `TagsError` is not set, as no recording of AWS's error for that
case gives its code and message.

## Provisioned concurrency

`AWS::Lambda::Alias` provisions the declared `ProvisionedConcurrencyConfig` through the same
worker pool as the Lambda API. CloudFormation waits for the requested capacity to initialize;
initialization failure fails the resource. An update that removes a previously declared
configuration deletes that allocation. SAM preserves the setting on the generated alias and
requires `AutoPublishAlias`. Function initialization dependencies must be ready before the alias
is provisioned.

Failed initial creation keeps the new alias's identity and ownership until stack rollback removes
it. If an update creates an alias and initialization fails, it removes that new alias before
returning the failure. Cleanup failures propagate and retain the created alias for later cleanup;
each cleanup operation makes at most three attempts. An alias the resource already has keeps its
configuration snapshots and CodeDeploy rollback behavior. A name that another alias of the function
has fails the resource with Lambda's `ResourceConflictException`, and that alias stays as it is.
Alias deletion tolerates only a typed `ResourceNotFoundException` with HTTP 404.

Published versions with `SnapStart.ApplyOn=PublishedVersions` reject provisioned concurrency
with `ResourceConflictException`, including through an alias. A configured alias cannot
retarget to such a version. Eligibility uses the published snapshot, so changing `$LATEST`
does not change older versions. Get and Delete retain their normal configuration lookup
behavior, and unconfigured aliases can still point to SnapStart versions.

Put, Get and Delete use `/2019-09-30/functions/{FunctionName}/provisioned-concurrency`
with a required `Qualifier` query parameter. Put accepts a positive integer
`ProvisionedConcurrentExecutions` and returns HTTP 202 with `IN_PROGRESS`. An existing
function without a configuration returns `ProvisionedConcurrencyConfigNotFoundException`
from Get.

List uses the same route with `List=ALL` and no qualifier. It returns the function's
configured versions and aliases, their qualified `FunctionArn` and current allocation status.
An existing function without configurations returns an empty list. `MaxItems` accepts 1
through 50; `NextMarker` resumes with `Marker`. Markers are scoped to the function, account
and region. Name, full ARN and partial ARN references use the same configuration inventory.

An alias and its resolved published version cannot both have configurations. Different
aliases of the same provisioned version also conflict; other versions remain independent.
`LastModified` uses Lambda's UTC `+0000` form.

An `AWS::Lambda::Alias` in a CloudFormation or SAM template that declares
`ProvisionedConcurrencyConfig` puts that allocation on the alias when the stack creates or
updates it, and an update that removes the property deletes the allocation. As in
CloudFormation, the resource completes once the allocation is `READY`. It fails with the
initialization error when the allocation turns `FAILED`, when it is not `READY` within ten
minutes, and when Put would, for example on the ephemeral executor or beyond the local
warm-pool capacity.
`ProvisionedConcurrencyConfig` on `AWS::Lambda::Version` is still ignored.

Each environment runs the real function initialization. `READY` requires the runtime and
every discovered extension to send their first Runtime API `Next` request. Provisioning
does not enqueue a handler event. Initialization failures become `FAILED`; the initialization
deadline is the greater of 130 seconds and the configured function timeout. A later ordinary
Invoke for that exact alias or version uses an available initialized environment, with
on-demand spillover when all its environments are busy. A call that spills over takes the
provisioned environment after all if one becomes free before its own is ready. Other aliases,
versions, accounts and regions do not borrow that allocation.

`floci.services.lambda.max-provisioned-environments` (`FLOCI_SERVICES_LAMBDA_MAX_PROVISIONED_ENVIRONMENTS`)
starts fewer environments than the configurations ask for, where a machine has no room for all of
them: at most that many per function, its versions and aliases together. A configuration keeps its
number for everything else. It becomes `READY` once the environments within the limit are
initialized, reports the number it asked for as allocated and available, and takes that number from
the account's concurrency. Only the environments that start have to fit the local warm-pool
capacity. Calls that find none of them free start an environment, as calls beyond the provisioned
number do. With `0` none starts: stacks don't wait for initialization, and an initialization error
shows with the function's first call.

`floci.services.lambda.provisioned-concurrency-in-background`
(`FLOCI_SERVICES_LAMBDA_PROVISIONED_CONCURRENCY_IN_BACKGROUND`) lets no stack wait for the
environments that do start. A configuration is `READY` as soon as it is put, and reports its number
as with the limit. The environments start behind every other container launch, whichever service it
is for: each begins at a moment without another launch, after two minutes at the latest, and lets
other launches go first with everything it asks Docker for. A few start at a time, in the order in
which the configurations were put. As many start as the local warm-pool capacity has room for. A call that comes before
one has started, starts an environment as any other call does. An environment that cannot start or
initialize is logged and not started again, and the configuration stays `READY`. A restart of
Floci starts the environments in the same way. Together with the limit, a function gets a warm
environment or two, and no stack waits for it. The environment that
[publishing a version of a SnapStart function](#vpcconfig-snapstart-loggingconfig-and-durableconfig)
starts goes the same way.

Layer initialization uses the stored function's account and partition, including background
workers without a request context. An unresolved configured layer or missing layer directory
fails provisioned initialization; it is never silently omitted from a `READY` environment.
A layer of another account resolves there only when its policy allows the root of the function's account.

With IAM enforcement enabled, these operations authorize the function owner and qualifier
against the caller's identity policy and the owner's function policy. A cross-account grant
for Get does not authorize Put, Delete, or another qualifier.

Provisioned environments are separate from ordinary idle eviction. Desired configurations
are persisted; restarting Floci initializes new processes before reporting `READY`.
Deleting the configuration, alias or function removes the owned environments. Changing an
alias's version reinitializes its existing allocation for the new published version and
releases the old version's configuration conflict. The alias retains its requested quota;
retired environments retain their local container capacity until cleanup succeeds. An identical
Put preserves the existing healthy allocation. So does one with another number, which is also how
Application Auto Scaling changes it: further environments start beside those that are there, and of
those that are too many the idle ones stop at once and the others after their calls.
Failed background alias refreshes retain their
previous allocation and retry on later reconciliation without blocking other configurations.
An alias with a configuration cannot move to
`$LATEST`; remove the configuration first. Get and Delete remain available if the alias gains
unsupported weighted routing.

This implementation supports the non-ephemeral Docker executor with immutable published
versions and simple aliases. It refuses `$LATEST`, weighted aliases, hot reload, durable
functions and other executors. Allocations share the configured `warm-pool-max-per-function`
ceiling across a function's qualifiers; `warm-pool-max-total` bounds idle warm containers and does not cap provisioned allocations. A function's reserved concurrency is also a ceiling. Without a
reservation, provisioned allocations consume the account and region's unreserved capacity;
Put leaves at least `unreserved-concurrency-min` available. `GetAccountSettings` reflects
these allocations without counting provisioned capacity twice when a function has a
reservation. Cold spillover still consumes ordinary unreserved permits. Application Auto Scaling supports Lambda provisioned concurrency; weighted-alias allocation remains unsupported. Provisioned runtimes receive
their numeric `AWS_LAMBDA_FUNCTION_VERSION` and
`AWS_LAMBDA_INITIALIZATION_TYPE=provisioned-concurrency`. For both provisioned and ordinary
invocations, `context.invoked_function_arn` retains the requested qualifier, including an
alias name, without changing the executed function version.

Configuration replacement and deletion remain committed if environment removal fails.
Failed removals retain ownership and are retried while Floci is running; they continue
to count against local container limits until cleanup succeeds.

When Docker is already removing a container, Floci waits up to five seconds for that
removal and confirms the container is absent before releasing its runtime resources.
A timeout, interruption or unconfirmed removal keeps ownership for a later cleanup
attempt.

Shutdown drains provisioned and on-demand containers concurrently within one
`floci.services.lambda.container-drain-timeout-seconds` budget. The default is 15 seconds;
set `FLOCI_SERVICES_LAMBDA_CONTAINER_DRAIN_TIMEOUT_SECONDS` when a larger fleet needs more
time for Docker to finish removing stopped containers. Supported values are 1 through 300;
invalid values fail initialization. The parent process's stop grace must exceed this
budget. The destruction hook does not start another drain budget. Failed removals remain
owned for a later retirement or reset retry; a completed removal is not repeated.
A launch that outlasts the deadline is reported as incomplete cleanup. Its invocation is
refused, and any returned container remains owned for a later cleanup retry; the deadline
does not guarantee cancellation of an unresponsive container launcher.

If an invocation finishes after the shutdown deadline, releasing its still-owned
container starts a separate bounded cleanup attempt. This does not extend the
initial shutdown wait.

Lambda containers use the engine's init process to forward signals and reap children.
A runtime without a SIGTERM handler therefore exits normally instead of inheriting
PID 1's special signal behavior and waiting for the forced-kill timeout. The one-second
runtime stop timeout remains a fallback ceiling, not a minimum delay.

External extensions subscribed to SHUTDOWN receive the event while the Runtime API
remains available. Floci waits up to two seconds for their exec output streams to
finish, preserving prompt cleanup and final logs. An INVOKE-only extension does not
add an extension wait, and a disconnected log stream cannot masquerade as a finished
extension: when a stream is lost, Floci asks the container engine whether the process
is still running, and stops waiting as soon as it is not. What a telemetry subscriber has not
received yet is sent before the event, within the same two seconds. What the function prints
after them goes to CloudWatch Logs alone.

The runtime then gets its one-second signal grace even if an extension used its full
budget. These sequential Docker shutdown phases can take up to three seconds, plus
daemon and cleanup overhead. This deliberately differs from AWS's overlapping
shutdown phases: terminating the container's init sooner would kill its sibling
extension processes before they finished. Both waits end as soon as their processes
finish; functions without SHUTDOWN-subscribed external extensions skip the first wait.
The extension deadline is retained if daemon cleanup needs a retry. A runtime SIGTERM
handler cannot flush through an extension that already exited in the earlier phase.

When using `floci-cli`, set `floci stop --timeout <seconds>` above the configured
drain budget. The CLI currently defaults to 10 seconds, including for `floci restart`.
For a longer drain, explicitly stop with the larger timeout and then start Floci.

## Not Implemented

Code signing enforcement is not emulated: an attached configuration never gates a deployment.
The attachment lifecycle is supported for `$LATEST`: `PutFunctionCodeSigningConfig` attaches or
replaces a configuration, `GetFunctionCodeSigningConfig` reads it,
`DeleteFunctionCodeSigningConfig` detaches it, and `ListFunctionsByCodeSigningConfig` returns
attached functions with marker pagination. `PutFunctionCodeSigningConfig` and the
`CodeSigningConfigArn` supplied to `CreateFunction` return
`CodeSigningConfigNotFoundException` when the named configuration does not exist.
Configuration resource reads and `ListFunctionsByCodeSigningConfig` return
`ResourceNotFoundException` for an unknown configuration. A malformed ARN or out-of-range
`MaxItems` is rejected with `InvalidParameterValueException` first.
An `AWS::Lambda::CodeSigningConfig` in a CloudFormation stack applies its `Tags` on create and
reconciles them on update: a key the template dropped is removed, and a rollback puts back the
tags the update started from.

`PutResourcePolicy`, `GetResourcePolicy` and `DeleteResourcePolicy` serve Lambda web functions only. A function's whole resource policy can be written through CloudFormation (`AWS::Lambda::ResourcePolicy`) and read with `GetPolicy`, but not through these three operations. For a policy written through CloudFormation, `GetPolicy` also reports `"Version": "2012-10-17"` and `"Id": "default"` whatever the document says, where AWS returns the document's own `Version` and `Id`, and no `Id` when it has none. What `AWS::Lambda::ResourcePolicy` checks, and where it differs from AWS: [Lambda resource policies](cloudformation.md#lambda-resource-policies).

## Configuration

!!! warning "Lambda container architecture"
    Floci uses the Docker host architecture by default. Set
    `FLOCI_SERVICES_LAMBDA_HONOUR_ARCHITECTURES=true` to run each function with
    its declared `arm64` or `x86_64` architecture. The Docker host must support
    the selected architecture. Foreign architectures require Docker Desktop or
    host emulation such as `binfmt_misc` with QEMU. Floci does not fall back to
    the host architecture when this setting is enabled. Runtimes named in
    `FLOCI_SERVICES_LAMBDA_HOST_ARCHITECTURE_RUNTIMES` run on it all the same:
    Java, Node.js or Python code needs no particular processor unless it brings
    native libraries, and starts many times faster without the emulator.
    `GetFunction` still reports the declared architecture.

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_LAMBDA_ENABLED` | `true` | Enable or disable the service |
| `FLOCI_SERVICES_LAMBDA_EPHEMERAL` | `false` | Remove containers after each invocation |
| `FLOCI_SERVICES_LAMBDA_RECONCILE_CONTAINERS_ON_STARTUP` | `true` | Reclaim owned Docker containers from previous runs at startup and retry incomplete cleanup on cold starts; disable when deployments share the same owner identity |
| `FLOCI_SERVICES_LAMBDA_HONOUR_ARCHITECTURES` | `false` | Select each function's declared architecture for Docker image pulls and containers |
| `FLOCI_SERVICES_LAMBDA_HOST_ARCHITECTURE_RUNTIMES` | *(unset)* | Comma-separated runtimes, such as `java17,java21`, that run on the Docker host's architecture although the setting above is on |
| `FLOCI_SERVICES_LAMBDA_DEFAULT_MEMORY_MB` | `128` | Default function memory (MB) |
| `FLOCI_SERVICES_LAMBDA_DEFAULT_TIMEOUT_SECONDS` | `3` | Default function timeout (seconds) |
| `FLOCI_SERVICES_LAMBDA_DURABLE_SWEEP_ENABLED` | `true` | Fire durable execution timers (waits, step retries, execution timeouts, retention expiry) |
| `FLOCI_SERVICES_LAMBDA_DURABLE_SWEEP_INTERVAL_SECONDS` | `1` | How often the durable sweep runs |
| `FLOCI_SERVICES_LAMBDA_RUNTIME_API_BASE_PORT` | `12000` | First port in the Lambda Runtime API range |
| `FLOCI_SERVICES_LAMBDA_RUNTIME_API_BIND_HOST` | (unset) | The one local listener address for runtime connections; unset follows `QUARKUS_HTTP_HOST` (see below) |
| `FLOCI_SERVICES_LAMBDA_RUNTIME_API_MAX_PORT` | `12499` | Last port in the Lambda Runtime API range. One port is held per running container, so the range width caps concurrent executions. When none is free, a call that needs another container ends the least recently used idle one, but none that provisioned concurrency keeps ready. Each running container also holds two streaming Docker connections plus one per extension, so a wider range needs a matching `FLOCI_DOCKER_STREAMING_MAX_CONNECTIONS` |
| `FLOCI_SERVICES_LAMBDA_CODE_PATH` | `./data/lambda-code` | Directory where the code of functions is unpacked. All functions and versions with the same package lead to one copy of its files there, so don't edit them; use [hot reload](#hot-reload-via-bind-mount) for that |
| `FLOCI_SERVICES_LAMBDA_PACKAGES_PATH` | *(unset)* | Directory in which unpacked packages stay by their digest, and from which functions mount them; see [Packages that outlive Floci](#packages-that-outlive-floci) |
| `FLOCI_SERVICES_LAMBDA_POLL_INTERVAL_MS` | `1000` | Event-source mapping poll interval (milliseconds) |
| `FLOCI_SERVICES_LAMBDA_CLOUDWATCH_METRICS_ENABLED` | `true` | Publish the `AWS/Lambda` function metrics of the functions that ran, and the event source mapping metrics of a mapping with `MetricsConfig` `EventCount`, to CloudWatch once a minute |
| `FLOCI_SERVICES_LAMBDA_ASYNC_RETRY_DELAY_SECONDS` | `60` | Wait before the first retry of a failed asynchronous invocation (seconds); the second waits twice this, `0` retries back to back |
| `FLOCI_SERVICES_LAMBDA_CONTAINER_IDLE_TIMEOUT_SECONDS` | `300` | Idle container shutdown timeout (seconds) |
| `FLOCI_SERVICES_LAMBDA_INIT_TIMEOUT_SECONDS` | `10` | Time a newly started runtime has to finish its init and request its first invocation (seconds). A function whose `Timeout` plus 2 seconds is longer waits that long instead. See [Slow cold starts](#slow-cold-starts) |
| `FLOCI_SERVICES_LAMBDA_WARM_POOL_MAX_PER_FUNCTION` | `max(4, cpus)` | Maximum idle (warm) containers kept per function |
| `FLOCI_SERVICES_LAMBDA_WARM_POOL_MAX_TOTAL` | `128` | Maximum idle (warm) containers kept across all functions, LRU-evicted beyond it once no container starts. `0` = unbounded. See the note below |
| `FLOCI_SERVICES_LAMBDA_MAX_PROVISIONED_ENVIRONMENTS` | *(unset)* | Most environments started per function for provisioned concurrency, whatever number is configured. `0` starts none. Unset starts all |
| `FLOCI_SERVICES_LAMBDA_PROVISIONED_CONCURRENCY_IN_BACKGROUND` | `false` | Start the environments of provisioned concurrency behind all other container launches; the configurations are `READY` at once |
| `FLOCI_SERVICES_LAMBDA_PRE_INITIALIZED_FUNCTIONS` | *(unset)* | Comma-separated functions whose environments start when they are deployed. See [Environments ahead of calls](#environments-ahead-of-calls) |
| `FLOCI_SERVICES_LAMBDA_REGION_CONCURRENCY_LIMIT` | `1000` | Maximum concurrent executions per region |
| `FLOCI_SERVICES_LAMBDA_UNRESERVED_CONCURRENCY_MIN` | `100` | Minimum unreserved capacity `PutFunctionConcurrency` must leave |
| `FLOCI_SERVICES_LAMBDA_HOT_RELOAD_ENABLED` | `false` | Enable bind-mount hot-reload via `S3Bucket=hot-reload` |
| `FLOCI_SERVICES_LAMBDA_HOT_RELOAD_ALLOWED_PATHS` | *(unset)* | Comma-separated allowlist of host paths that may be bind-mounted; required with hot-reload on, unset refuses every path |
| `FLOCI_SERVICES_LAMBDA_REACTIVE_S3_SYNC_ENABLED` | `true` | Re-deploy a function when its S3 deployment object is overwritten. See [Reactive S3 Sync](#reactive-s3-sync-configuration) |
| `FLOCI_SERVICES_LAMBDA_REACTIVE_S3_SYNC_ASYNC` | `false` | Run that re-deploy in the background so the upload does not wait for it |
| `FLOCI_SERVICES_LAMBDA_DOCKER_NETWORK` | *(unset)* | Docker network to attach Lambda containers to (overrides `FLOCI_DOCKER_NETWORK`) |
| `FLOCI_SERVICES_LAMBDA_ADDITIONAL_DOCKER_NETWORKS` | *(unset)* | Comma-separated existing Docker network names or IDs joined before a function starts. Name/ID aliases attach once. Additional endpoints use a lower gateway priority where Docker supports it, preserving the primary route. A failed attachment aborts and cleans up the launch; duplicate or invalid names are rejected |
| `FLOCI_SERVICES_LAMBDA_DOCKER_FLAGS` | *(unset)* | Additional Docker flags applied to Lambda containers, including `--env`, `--volume`, `--tmpfs`, `--storage-opt`, `--publish`, `--add-host`, `--dns`, `--label`, `--network`, `--user`, `--privileged`, and `--platform`. See [Ephemeral storage](#ephemeral-storage-tmp) for size limits. Explicit `--dns` entries replace automatic embedded DNS and public fallback resolvers. Published ports support `host:container` and `127.0.0.1:host:container` forms. A `host:container` port binds where Floci publishes its other container ports (see [Published Port Address](../configuration/docker.md#published-port-address)) |
| `FLOCI_SERVICES_LAMBDA_CONTAINER_READINESS_COMMAND` | *(unset)* | Optional Docker exec command that must succeed before a new container enters either invocation pool; quoted arguments are supported, with no implicit shell |
| `FLOCI_SERVICES_LAMBDA_CONTAINER_READINESS_TIMEOUT_SECONDS` | `60` | One readiness budget, from 1 to 900 seconds, including the final fractional second; nonzero results retry, while timeout, interruption or an unavailable executable fails launch and cleans up the container |
| `FLOCI_SERVICES_LAMBDA_SCALE_CPU_WITH_MEMORY` | `false` | Set the Lambda Docker CPU quota at one vCPU per 1,769 MB of function memory, capped by the Docker host's CPU count. Floci skips the quota if the daemon info request fails or reports quotas are unsupported. Rootless Linux needs a delegated CPU controller |
| `FLOCI_SERVICES_LAMBDA_EXTRA_HOSTS` | *(unset)* | Comma-separated `hostname:ip` entries added to each Lambda container's `/etc/hosts`; `ip` may be `host-gateway`, mirroring `docker run --add-host` |
| `FLOCI_SERVICES_LAMBDA_DOCKER_HOST_OVERRIDE` | *(unset)* | Deprecated: use `FLOCI_DOCKER_HOST_OVERRIDE` (see [Runtime API host override](#runtime-api-host-override)), which wins when both are set |
| `FLOCI_SERVICES_LAMBDA_CONTAINER_NAME_PREFIX` | `floci` | Base name prefix for spawned Lambda containers and code volumes (e.g. `acme` → `acme-<function>-<id>` containers, `acme-code-<hash>` volumes; with `FLOCI_DOCKER_RESOURCE_NAMESPACE` set, the namespace follows the prefix and a short hash of it ends the volume name, e.g. `acme-<namespace>-code-<hash>-<namespace hash>`). Must be a valid Docker name segment (`[A-Za-z0-9][A-Za-z0-9_.-]*`); invalid values are ignored with a warning |
| `FLOCI_SERVICES_LAMBDA_CODE_VOLUME_POPULATE_CONCURRENCY` | `max(2, cpus/2)` | Maximum number of different large packages copied into their volumes at once. See [Large packages](#large-packages) |
| `FLOCI_SERVICES_LAMBDA_EXECUTOR` | `docker` | Execution backend: `docker` (containers), `kubernetes` (pods) or `process` (local processes, see [Process executor](#process-executor)) |
| `FLOCI_SERVICES_LAMBDA_KUBERNETES_NAMESPACE` | `default` | Namespace Lambda pods are created in |
| `FLOCI_SERVICES_LAMBDA_KUBERNETES_LABELS` | *(unset)* | Extra pod labels as comma-separated `key=value` entries |
| `FLOCI_SERVICES_LAMBDA_KUBERNETES_NODE_SELECTOR` | *(unset)* | Pod node selector as comma-separated `key=value` entries; an invalid entry fails the cold start to avoid scheduling the pod on unsupported nodes |
| `FLOCI_SERVICES_LAMBDA_KUBERNETES_TOLERATIONS` | *(unset)* | Pod tolerations as comma-separated taints in `kubectl taint` syntax: `key=value:Effect` (operator `Equal`) or `key:Effect` (operator `Exists`); leave out `:Effect` to tolerate every effect |
| `FLOCI_SERVICES_LAMBDA_KUBERNETES_FLOCI_ADDRESS` | *(unset)* | Host/IP pods use to reach Floci; auto-detected when Floci runs in-cluster |
| `FLOCI_SERVICES_LAMBDA_KUBERNETES_INIT_IMAGE` | `busybox:1.36@sha256:73aaf090f3d85aa34ee199857f03fa3a95c8ede2ffd4cc2cdb5b94e566b11662` | Init-container image that downloads function code (needs `sh`, `wget`, `unzip`) |
| `FLOCI_SERVICES_LAMBDA_KUBERNETES_UNSCHEDULABLE_GRACE_SECONDS` | `0` | Seconds a pod the scheduler reports Unschedulable may wait while a cluster autoscaler adds a node, measured from when Floci first observes the reason (the PodScheduled condition's lastTransitionTime records status transitions only, so it is not used); `0` fails the cold start immediately |

!!! note "Changing the container name prefix"
    Code volumes are resolved by name, and a Floci process only manages resources under its
    own prefix — deliberately, so multiple Floci processes with different prefixes can share
    one Docker daemon without touching each other's containers and volumes. Restarting with a
    different `container-name-prefix` therefore strands the code volumes (and the records
    of them) created under the previous prefix: they are no longer reused and no longer part of
    automatic cleanup. They keep the prefix-independent `floci=true` label,
    so reclaim them at any time with:

    ```bash
    docker volume prune --filter label=floci=true
    ```

!!! note "Cleanup after an unclean Docker shutdown"
    At startup, Floci removes running and exited Lambda containers left by a previous run,
    including temporary code-copy helpers. Cleanup is scoped to the Docker resource namespace
    and Floci API port, and preserves containers from the current run and named code volumes.
    If Docker is unavailable or removal fails, the next cold start retries cleanup.

    This applies to containers created with ownership and run labels. Containers from older
    versions without those labels are left alone because their deployment cannot be identified
    safely. Use distinct `FLOCI_DOCKER_RESOURCE_NAMESPACE` values for deployments sharing a daemon.

    If two deployments must share the same namespace and API port, set
    `FLOCI_SERVICES_LAMBDA_RECONCILE_CONTAINERS_ON_STARTUP=false` to disable both startup cleanup
    and cold-start retries. Cleanup is enabled by default. Each distinct Docker listing or removal
    failure warns once; repeated failures log at DEBUG until cleanup recovers.

### Large packages

With the `docker` executor, a package that is at least 32 MB when unpacked is copied once into a Docker
volume. Every container that runs that code mounts the volume read-only at `/var/task`. Smaller packages are
copied into each container, and layers are copied into `/opt` of each container.

- **Sharing.** Functions, versions and regions of one account whose code has the same SHA-256, runtime image
  and architecture share one volume. Accounts do not share, because a function can read when a file was
  copied and could tell that another account runs the same code.
- **First start.** One start copies the code. Other starts of the same code wait for it. If the copy fails,
  each waiting start fails with the reason, and the next start copies again.
- **Copy container.** Docker takes files for a volume only through a container, so each copy creates one, named
  `<prefix>-codevol-<function>-<id>`. It never runs, and is removed in the background. The first copy after Floci
  starts also creates a second container, to check that the files are in the volume. If they are not, or if
  Docker refuses the upload, Floci logs a warning once and runs the copy container from then on.
- **Restarts.** Floci records each finished copy in `lambda-codevol-markers` under its persistent path and uses
  the volume again after a restart. A volume without such a record, or one that was removed and created again
  outside Floci, is replaced before use.
- **Removal.** When the last function or version with the code is deleted, Floci removes the volume. After a
  code update, it removes the old volume within a few minutes. A volume that a container still has stays until
  that container is gone. Floci removes only volumes that carry its own labels.
- **Fallback.** If the volume's name is taken by a volume that Floci did not create, or by an unfinished copy
  that cannot be removed, Floci logs a warning once and copies the code into each container.

Floci logs the size of each large package and, for each copy, how long it waited for a free copy slot, how long
Docker took to create the copy container, and how long the files took.

Copies of *different* packages are capped, because many at once overload the Docker daemon. The default cap is
`max(2, cpus/2)`, from the CPU count the JVM sees. With a small CPU allocation the cap is 2, so six different
large packages started at once are copied two at a time. Raise the cap to decouple it from the CPU allocation:

```bash
FLOCI_SERVICES_LAMBDA_CODE_VOLUME_POPULATE_CONCURRENCY=8
```

Hot reload mounts your own directory and uses no volume. The `process` and `kubernetes` executors use none
either.

### Packages that outlive Floci

A Floci that starts with nothing each time, as in a CI job, unpacks every package again, and copies it for the
functions. With `FLOCI_SERVICES_LAMBDA_PACKAGES_PATH` it unpacks each package once, into a directory of that path that has
the package's SHA-256 as its name. Put a Docker volume there that stays:

```bash
docker run -d -p 4566:4566 -v /var/run/docker.sock:/var/run/docker.sock \
  -v shared-packages:/app/packages -e FLOCI_SERVICES_LAMBDA_PACKAGES_PATH=/app/packages floci/floci
```

- The next Floci with the volume unpacks only packages that are new. A package has its name only once it is whole, so
  one that a crash interrupted is unpacked again.
- A function mounts its package read-only at `/var/task`, however small it is. Nothing is copied, not even at the first
  start, and no volume or container is made for it. Floci asks Docker where its own container has the path mounted, so
  that a named volume and a directory of the host both work. If the path is in Floci's container alone, functions get
  their code as without the setting.
- Accounts do not share, as above. Purging an account removes its packages.
- Several Flocis can have the volume at once. They take each other's packages as they are, without another look at the
  digest, and purging an account in one of them removes its packages for all: a function of another one whose container
  is made in that moment has no code. So share it only between Flocis that trust each other. What a crash left of a
  package goes when a Floci starts an hour later or more.
- Floci removes no other package from the path. Remove the volume yourself when no Floci uses it:
  `docker volume rm shared-packages`.

### Environments ahead of calls

The first call of a function waits until its environment has started. AWS sometimes starts one earlier: "For
functions using on-demand concurrency, Lambda might occasionally initialize execution environments ahead of
invocation requests" ([Lambda execution environment lifecycle](https://docs.aws.amazon.com/lambda/latest/dg/lambda-runtime-environment.html)).
Floci does so for the functions you name:

```bash
FLOCI_SERVICES_LAMBDA_PRE_INITIALIZED_FUNCTIONS=create-order,resize-*=3,checkout:live
```

Each entry is `NAME[:QUALIFIER][=COUNT]`:

- `NAME` is the function's name. `*` stands for any part of it.
- `QUALIFIER` is the version or alias your calls name. Without it, the environment runs the unpublished version,
  which is what a call without a qualifier reaches.
- `COUNT` is how many environments wait for calls, 1 by default. A function that is called several times at once
  needs one for each call.

The first entry that matches counts. The environments start in the background when the function is created or
updated, the version published or the alias pointed at it, and calls that are starting an environment go first.
Few start at once, one for every eight processors. When more wait, those of an earlier entry go first, so begin the
list with the functions that are called first.
As many stay warm, also when no call comes for longer than `container-idle-timeout-seconds`. One that fails to
initialize is started once more. If that fails too, the first call starts its own as usual.

An environment that starts this early runs its initialization code before resources that are created later exist.
If that code reads one of them, leave the function out. With `ephemeral: true` the setting has no effect.

### Calls while every environment is busy

A call that finds no idle environment starts one. When others of the function are at work, it gives them 50 ms to
become free first, because many calls come while the one before is just ending. If another environment becomes free
before the new one is ready, the call runs there, and the new one waits for later calls. Several short calls at once
are then not held up by a runtime that starts slowly. While the new one is still starting, the next call that finds
none idle takes it instead of starting another. Hot-reloaded functions and `ephemeral: true` are the exception: there
every call runs in the environment it started.

The answers are the same either way, but which environment gives them is Floci's own choice. AWS says only what
happens when none is available: "Lambda creates a new execution environment instance to process the request"
([Lambda function scaling](https://docs.aws.amazon.com/lambda/latest/dg/lambda-concurrency.html)).

### Bounding warm containers

!!! note
    After an invocation the container stays warm so the next call skips the cold start, and is
    reaped only after `container-idle-timeout-seconds` of inactivity, a few at a time so that calls
    which start an environment go first. Each function keeps up to
    `warm-pool-max-per-function` idle containers across its versions within its account and region,
    independently of same-named functions owned elsewhere. Without a global cap, nothing limits the sum: a stack of many
    functions that fan out through streams and triggers can accumulate one warm container per
    function touched, and each runtime container holds its own memory. On a Docker Desktop with
    a modest memory allocation that is enough to have Floci OOM-killed. `ephemeral: true` avoids
    it by cold-starting every invocation, at a large latency cost.

    `warm-pool-max-total` bounds the idle containers across all functions, 128 by default. Beyond
    it, the least-recently-used idle containers of any function are stopped, so the function that
    just ran (the most likely to run again) keeps its container. Docker takes containers into and
    out of a network one after the other, so these stops let every container that is starting go
    first, whichever service it belongs to, for up to 30 seconds, and then go on four at a time.
    Until then a call can still take the container. Meanwhile the pool can hold a quarter more than
    the cap, 64 at most; one more than that is stopped at once. Lower the cap on a small Docker host:

    ```bash
    FLOCI_SERVICES_LAMBDA_WARM_POOL_MAX_TOTAL=24
    ```

    With 24, up to 30 idle containers can be there while others start. A cap below 4 is never
    exceeded.

    This bounds idle containers only, emulator-wide. Busy containers do not count toward it;
    their ceiling is `region-concurrency-limit`, which applies independently in each account and region, so
    peak container count is `warm-pool-max-total` and a quarter of it, 64 at most, plus the in-flight invocations
    across every active account and region. When no Runtime API port is free or Lambda's Docker
    budget is full, a launch for provisioned concurrency or of an [environment ahead of
    calls](#environments-ahead-of-calls) ends an idle container that is over the cap, but none within
    it. A cap that is smaller than the number of functions invoked in a tight loop trades some warm
    hits for the memory bound. A negative value is ignored with a warning and
    leaves the total unbounded, like `0`, which turns the bound off.

### Ephemeral storage (`/tmp`)

Floci stores and returns each function's `EphemeralStorage.Size`, but the Docker executor
doesn't enforce it automatically. By default, `/tmp` shares the container's writable layer.
The flags below apply to every Lambda execution container on the Floci instance. Run
separate instances if functions need different limits.

To test how a handler responds to a full `/tmp` (`ENOSPC`), mount a size-limited tmpfs.
This works across Linux Docker storage drivers.

```bash
export FLOCI_SERVICES_LAMBDA_DOCKER_FLAGS="--tmpfs /tmp:rw,exec,size=512m"
```

Files in tmpfs count against the function's `MemorySize`. Leave enough memory for the
runtime and handler as well as the files, or the container may run out of memory before
`/tmp` fills up.

If the Docker storage driver supports per-container quotas, you can instead limit the
entire writable layer without charging the storage to `MemorySize`.

```bash
export FLOCI_SERVICES_LAMBDA_DOCKER_FLAGS="--storage-opt size=1g"
```

This quota covers `/tmp`, any function code Floci copies into the writable layer, and
other writes to that layer. You can repeat `--tmpfs target[:options]` for additional
mounts and `--storage-opt KEY=VALUE` for additional driver options.

### Slow cold starts

A cold start has two budgets. The Init phase runs from the moment the container has started
until its runtime requests the first invocation, which covers runtime startup and the
function's static initialization. The function's `Timeout` starts only when the invocation is
handed to the runtime, so in Floci a slow init never shortens the handler's time and
`getRemainingTimeInMillis()` reports the full `Timeout`. AWS differs here: an init that runs
past its 10-second limit is retried with the first invocation, inside the function's
`Timeout`, so there a slow init does eat into the handler's time.

The Init phase may last `init-timeout-seconds` (default 10, the limit AWS applies), counted
from the container's start, so launching extensions and attaching logs use part of it. A
function whose `Timeout` plus 2 seconds is longer than what is left of the budget waits that
long instead. A runtime that has not asked for its invocation by then is stopped, the
invocation fails with `Function.TimedOut`, and Floci logs a warning naming the setting. Java
and other JVM runtimes on a busy CI host can need more than 10 seconds; raise the budget there:

```bash
FLOCI_SERVICES_LAMBDA_INIT_TIMEOUT_SECONDS=120
```

When a function fails before it takes an invocation, Floci starts it once more within the same
invocation, as Lambda repeats a failed Init phase at the first invocation. That is so whether its
runtime process exits, or the runtime or an extension reports the error. A second failure is the
invocation's error, so a function whose module cannot be loaded starts twice before the caller gets
`Runtime.ImportModuleError`. The runtimes' own client fails when connecting to the Runtime API takes
more than one second. Docker before version 28 starts a container before its bridge port forwards, so
on a busy host the container's first ARP request can get lost, and Linux repeats it only after that
second. With such a Docker, Floci has a function's container repeat it every 50 ms.

Image pulls and container creation happen before the Init phase and are not counted
against it. The budget applies only until the runtime first requests an invocation: a warm
or provisioned container whose runtime stops asking is given its `Timeout` plus 2 seconds.
SQS event source mappings add the budget to the visibility timeout they receive messages
with, so a message is not delivered to another consumer while its cold start is still within
the budget.

### Runtime API listener address

`floci.services.lambda.runtime-api-bind-host`
(`FLOCI_SERVICES_LAMBDA_RUNTIME_API_BIND_HOST`) selects the local address on which
Runtime API servers listen. Unset, they listen no wider than Floci's own API:
on every address when `QUARKUS_HTTP_HOST` is a wildcard, as in the Docker images,
and otherwise on `127.0.0.1`, the API's host and the `docker0` bridge
address, where Lambda containers reach `host.docker.internal`. Set it to name
one address instead; Lambda containers must be able to reach it, and one outside
loopback needs `FLOCI_SECURITY_ALLOW_UNSAFE_NETWORK_EXPOSURE`. A bridge address
alone does not provide source network access control.

This setting controls the listener only. The callback address advertised to
containers still follows Docker host detection and the host override below.
Configure both consistently when using a specific interface.

### Which callers a Runtime API answers

Each execution environment's Runtime API server answers only that environment's
runtime: connections from the addresses its container has on its Docker networks
(a VPC function's helper namespace's, for a function in a VPC), from its pod's
address on Kubernetes, or from loopback for the process launcher. It closes any
other connection, so one container can neither take another function's
invocations, payloads included, nor answer them. A runtime that connects before
Floci has read its container's addresses waits for them. When they cannot be
read, the server answers loopback alone, and the environment fails to
initialize rather than serving another container.

A function's container and pod get no raw sockets (`CAP_NET_RAW` is dropped),
as AWS Lambda gives a function none, so a function cannot forge another
container's address. Setting `--privileged` in
`FLOCI_SERVICES_LAMBDA_DOCKER_FLAGS` gives every capability back, raw sockets
included.

!!! warning "Docker Desktop and rootless engines"
    Docker Desktop, and rootless Docker or Podman, deliver a container's
    connection to a natively running Floci through the host's loopback, not from
    the container's own address. There the server also answers loopback, so
    containers cannot be told apart by address, and another container could reach
    a function's Runtime API. On those daemons, run Floci in a container on the
    same network as its Lambda containers to keep each Runtime API to its own
    runtime. Floci tells a rootless daemon by the `rootless` security option it
    reports; one that does not report it, as some rootless Podman setups may not,
    gets no loopback exception, and its functions' Runtime API connections are
    refused until Floci runs in a container there.

On Kubernetes, a CNI that masquerades pod traffic to Floci hides the pod's
address, so Floci refuses the pod's Runtime API connections and its invocations
fail rather than being served to another pod.

### Runtime API host override

When a Lambda container starts, it calls back into Floci's Runtime API to fetch
events and post results. Floci auto-detects the address containers should use
for that callback (its own container IP on the shared network, or
`host.docker.internal` when running on the host). In most setups this is
correct and needs no configuration.

On unusual network topologies, for example rootless Podman, auto-detection
can pick an address the Lambda container cannot reach, and invocations fail with
`connect ECONNREFUSED <ip>:12000`. Set `FLOCI_DOCKER_HOST_OVERRIDE`
(`floci.docker.host-override`) to the host or IP that containers can actually
reach Floci on, and Floci uses it verbatim instead of auto-detecting:

```bash
FLOCI_DOCKER_HOST_OVERRIDE=floci
```

The override applies to every container Floci starts, not only Lambda's. The
former key `floci.services.lambda.docker-host-override`
(`FLOCI_SERVICES_LAMBDA_DOCKER_HOST_OVERRIDE`) still works when the new one is
unset, and Floci logs a deprecation warning the first time it uses it. When both
are set, `FLOCI_DOCKER_HOST_OVERRIDE` wins.

See [Docker Configuration → Running on Podman (rootless)](../configuration/docker.md#running-on-podman-rootless)
for a full rootless Podman walkthrough.

### Docker socket requirement

With the default `docker` executor, Lambda requires the Docker socket. Mount it
in your compose file:

```yaml
services:
  floci:
    volumes:
      - /var/run/docker.sock:/var/run/docker.sock
```

If mounting the Docker socket is not acceptable (for example on a hardened
Kubernetes cluster), use the [Kubernetes executor](#kubernetes-executor)
instead. It needs no privileged access and no socket. On a development
machine without Docker, the [process executor](#process-executor) runs
`provided.*` functions as local processes.

### Kubernetes executor

Set `FLOCI_SERVICES_LAMBDA_EXECUTOR=kubernetes` to run each Lambda execution
environment as a Kubernetes pod instead of a Docker container. This is designed
for CI/CD clusters where privileged containers and `docker.sock` access are not
allowed. Floci talks to the cluster through the standard Kubernetes API: when
running inside the cluster it uses its ServiceAccount, and when running outside
it uses your local kubeconfig. An inline static bearer `token`, a
client-certificate/client-key credential with a PKCS#8 private key, or the
`aws eks get-token --cluster-name <name> [--region <region>]` exec plugin
(what `aws eks update-kubeconfig` generates) is supported. `--role-arn`,
`tokenFile`, any other exec command, and auth-provider credential plugins
(gcloud, etc.) are not, and fail with a named error.

Pods do not get the execution role's credentials: with IAM enforcement on, a function on the Kubernetes executor gets no
AWS credentials from Floci (see [Workloads Floci launches, under IAM enforcement](../configuration/multi-account.md#workloads-floci-launches-under-iam-enforcement)).

How an invocation works:

1. On a cold start Floci creates a pod from the function's runtime image
   (`public.ecr.aws/lambda/*`, same mapping as the Docker executor).
2. An init container (`busybox` by default) downloads the function's deployment
   package — and any layers — from Floci's S3 over HTTP and unpacks them into
   shared `emptyDir` volumes at `/var/task` and `/opt`.
3. The runtime container polls Floci's Lambda Runtime API
   (`AWS_LAMBDA_RUNTIME_API`) exactly like a Docker container would.
4. Warm pods are reused across invocations and reaped after
   `FLOCI_SERVICES_LAMBDA_CONTAINER_IDLE_TIMEOUT_SECONDS` of inactivity.
   Pods left behind by a crashed Floci are swept on startup via the
   `app.kubernetes.io/managed-by=floci` label.

Lambda pods connect **back** to Floci on the main port (4566) and the Runtime
API port range (9200–9299), so those ports must be reachable from pods in the
namespace. When Floci runs in-cluster this works out of the box (pod-to-pod
traffic); when Floci runs outside the cluster, set
`FLOCI_SERVICES_LAMBDA_KUBERNETES_FLOCI_ADDRESS` to an address the cluster's
pods can reach (for example your machine's LAN IP for a `kind` cluster).

#### Required RBAC

The ServiceAccount Floci runs under needs these permissions in the Lambda
namespace. The manifest below is complete, so applying it as-is (together
with the Deployment in the next section) yields a working setup:

```yaml
apiVersion: v1
kind: ServiceAccount
metadata:
  name: floci
  namespace: floci
---
apiVersion: rbac.authorization.k8s.io/v1
kind: Role
metadata:
  name: floci-lambda
  namespace: floci
rules:
  - apiGroups: [""]
    resources: ["pods"]
    verbs: ["create", "get", "list", "watch", "delete", "deletecollection"]
  - apiGroups: [""]
    resources: ["pods/log"]
    verbs: ["get", "watch"]
  # Only needed when FLOCI_TLS_ENABLED=true (the CA bundle is shared via a ConfigMap)
  - apiGroups: [""]
    resources: ["configmaps"]
    verbs: ["create", "get", "update", "patch"]
---
apiVersion: rbac.authorization.k8s.io/v1
kind: RoleBinding
metadata:
  name: floci-lambda
  namespace: floci
roleRef:
  apiGroup: rbac.authorization.k8s.io
  kind: Role
  name: floci-lambda
subjects:
  - kind: ServiceAccount
    name: floci
    namespace: floci
```

#### Running Floci in-cluster

The Helm chart in `charts/floci` sets all of this up, with the RBAC above, a Lambda
namespace of your choice and `helm test` checks: see
[Kubernetes (Helm)](../getting-started/kubernetes.md). Without Helm, a minimal Deployment (namespace `floci` assumed, RBAC from above bound to the
`floci` ServiceAccount):

```yaml
apiVersion: apps/v1
kind: Deployment
metadata:
  name: floci
spec:
  replicas: 1
  selector:
    matchLabels: { app: floci }
  template:
    metadata:
      labels: { app: floci }
    spec:
      serviceAccountName: floci
      # Required when a Service named `floci` exists in the namespace: service
      # links inject FLOCI_PORT=tcp://<ip>:4566, which collides with Floci's
      # FLOCI_* configuration convention and fails startup.
      enableServiceLinks: false
      containers:
        - name: floci
          image: floci/floci:latest
          env:
            - name: FLOCI_SERVICES_LAMBDA_EXECUTOR
              value: kubernetes
            - name: FLOCI_SERVICES_LAMBDA_KUBERNETES_NAMESPACE
              value: floci
          ports:
            - containerPort: 4566
---
apiVersion: v1
kind: Service
metadata:
  name: floci
spec:
  selector: { app: floci }
  ports:
    - port: 4566
      targetPort: 4566
```

Lambda pods reach Floci by pod IP, so the Runtime API ports need no Service
entries; only clients of the emulator itself use port 4566.

#### Limitations

- Hot reload (both bind-mount and Reactive S3 Sync bind variants) and
  `FLOCI_SERVICES_LAMBDA_AWS_CONFIG_PATH` rely on bind mounts and are not
  supported; hot-reload functions fail to launch with a clear error.
- `Image` package type URIs are passed to the kubelet unchanged. Images in
  Floci's emulated ECR registry are not pullable by cluster nodes — pre-load
  them onto the nodes (e.g. `kind load docker-image`) or use a real registry.
- Lambda pods carry no `imagePullSecrets`. If your runtime or init images come
  from an authenticated registry, attach the pull secret to the namespace's
  `default` ServiceAccount
  (`kubectl patch serviceaccount default -p '{"imagePullSecrets":[{"name":"<secret>"}]}'`)
  so the kubelet uses it for every pod in the namespace.
- A cold start waits up to 300 seconds for the pod to reach `Running` (broken
  images and failing init containers are detected and reported much earlier).
- The init container downloads code and layers over plain HTTP on the
  emulator port even when `FLOCI_TLS_ENABLED=true`. busybox `wget` cannot
  complete a TLS handshake with Floci, and the Runtime API traffic on the
  same pod network is plain HTTP anyway. Use a NetworkPolicy if the pod
  network is part of your threat model.
- With `FLOCI_TLS_ENABLED=true`, AWS SDK calls made from inside the function
  fail TLS verification when pods reach Floci by pod IP, because the
  self-signed certificate carries no SAN for dynamic pod IPs. Set
  `FLOCI_SERVICES_LAMBDA_KUBERNETES_FLOCI_ADDRESS` to a hostname covered by
  the certificate, or provide your own certificate via `floci.tls.cert-path`.
- Prefer an IP for `FLOCI_SERVICES_LAMBDA_KUBERNETES_FLOCI_ADDRESS`. With a
  bare hostname, S3 SDKs inside functions may use virtual-hosted-style
  addressing (`bucket.<hostname>`), and nothing in the cluster resolves those
  subdomains.
- IPv6-only clusters are not supported. Floci advertises an IPv4 address to
  pods and fails fast when none is available.
- Each Floci instance sweeps all `managed-by=floci` Lambda pods in its
  namespace at startup; run multiple Floci instances in separate namespaces.
- Layers published by Floci versions before this feature have no stored
  archive; re-publish them once to make them downloadable by pods.

### Process executor

Set `FLOCI_SERVICES_LAMBDA_EXECUTOR=process` to run each Lambda execution
environment as a process on the machine Floci runs on, without Docker. It
follows the [custom runtime](https://docs.aws.amazon.com/lambda/latest/dg/runtimes-custom.html)
contract: Floci starts the package's `bootstrap` in the package directory, and
the bootstrap polls the Lambda Runtime API at `AWS_LAMBDA_RUNTIME_API`. Each
execution environment runs from its own copy of a .zip package, in the system
temporary directory, so a code update does not change an environment that is
already running. The copy is deleted when the environment stops.

Linux does not run a file that is still open for writing. Floci tries to start
such a bootstrap again for up to two seconds before the launch fails.

The process gets:

- `AWS_LAMBDA_RUNTIME_API` on `127.0.0.1`, `_HANDLER`, `LAMBDA_TASK_ROOT` and
  the other `AWS_LAMBDA_*` variables, as with the other executors.
- `TZ=:UTC` and `LANG=en_US.UTF-8`, as Lambda sets them. The function's own
  `Environment` can override both.
- The function's `Environment` variables, and an AWS SDK endpoint and region
  pointing at Floci. A function whose execution role Floci knows gets that
  role's credentials, as with the docker executor.
- `PATH` from Floci's own environment. No other variable is passed, so Floci's
  own environment variables, credentials included, do not reach the function.
  The process can still read anything your user can, such as `~/.aws`.

Its output goes to Floci's log and the function's CloudWatch Logs stream, one
event per line, with lines longer than 256 KB split into several events.
Hot-reload functions run from their host directory directly, once it passes the same allow-list check.

The process runs with the permissions of the user Floci runs as, with no
isolation and no memory limit, so this executor is meant for local
development only.

Limitations:

- Only `provided.*` runtimes from a .zip package or a hot-reload directory are
  supported. Other runtimes, container images, functions with layers and
  functions that mount a file system fail to launch with a clear error.
- The bootstrap in a .zip package's copy is made executable when it starts,
  since Floci does not keep file modes when it extracts a package. Other files
  in the package keep the modes extraction gave them. A hot-reload bootstrap must
  already be executable.
- Floci refuses to start with this executor when it runs inside a container,
  where the processes would run in that container instead of on your machine.
- Invocations with `LogType=Tail` return no log tail.
- The bootstrap runs on Linux and macOS only, and must be built for the
  machine Floci runs on: a binary built for Lambda's Linux runs only on a
  Linux host of the same architecture. The function's `Architectures` is
  ignored.
- Stopping an environment stops its bootstrap and the processes it started.
  Processes a bootstrap left behind after it exited on its own are not
  tracked and keep running until you stop them, and so are bootstraps still
  running when Floci itself is killed, along with their code copies. Nothing
  removes them when Floci starts again, as the Docker and Kubernetes executors
  do for their leftovers.

### S3 virtual-hosted-style addressing inside Lambda containers

AWS SDKs use **virtual-hosted-style** S3 addressing by default, forming URLs like
`https://my-bucket.s3.amazonaws.com/key`. Against Floci the same pattern becomes
`http://my-bucket.localhost.floci.io:4566/key`.

When Floci runs **inside Docker**, Lambda containers are on the same Docker
network. Docker's embedded DNS resolves the exact alias `localhost.floci.io`
correctly, but has no wildcard support. `my-bucket.localhost.floci.io`
falls through to public DNS and resolves to the wrong IP, causing the Lambda
invocation to time out.

**Floci solves this automatically** by running an embedded DNS server (UDP/53)
on its container IP. All Lambda containers launched by Floci are configured to
use it as their DNS resolver. It binds that advertised IP so replies retain the
queried source address even when the container has multiple network interfaces.
The embedded DNS server:

- Resolves `*.localhost.floci.io` → Floci's Docker network IP
- Forwards all other queries to the upstream resolver(s) from `/etc/resolv.conf`,
  falling back to public resolvers so **public hostnames** (e.g.
  `business-api.tiktok.com`) resolve from inside Lambda containers

No extra configuration or `cap_add` is needed because Docker containers have
`CAP_NET_BIND_SERVICE` in their default capability set, so Floci (running as a
non-root user) can bind UDP/53 without any changes to your Compose file.

### VpcConfig, SnapStart, LoggingConfig and DurableConfig

All four round-trip through `CreateFunction`, `UpdateFunctionConfiguration`,
`GetFunctionConfiguration`, `GetFunction`, `ListFunctions` and `PublishVersion`.

The response shapes are **not** the request shapes, and Floci follows the AWS model
rather than echoing the request back:

| Field | Request shape | Response shape | Extra members Floci fills in |
|---|---|---|---|
| `VpcConfig` | `VpcConfig` | `VpcConfigResponse` | `VpcId`, shared by all declared subnets and security groups |
| `SnapStart` | `SnapStart` | `SnapStartResponse` | `OptimizationStatus` — `On` only for a published version with `ApplyOn=PublishedVersions`, `Off` for `$LATEST` |
| `LoggingConfig` | `LoggingConfig` | `LoggingConfig` | — |
| `DurableConfig` | `DurableConfig` | `DurableConfig` | `RetentionPeriodInDays` defaults to 14; omitted for a function created without it |

`SnapStart` and `LoggingConfig` are always present in a response, as on AWS: an
unset function reads back `SnapStart={ApplyOn: None, OptimizationStatus: Off}` and
`LoggingConfig={LogFormat: Text, LogGroup: /aws/lambda/<name>}`. With
`LogFormat=JSON`, `ApplicationLogLevel` and `SystemLogLevel` are also returned,
defaulting to `INFO`. Terraform treats these as `Computed` blocks, so a missing one
is a permanent diff rather than a cosmetic omission.

`LoggingConfig` is replaced wholesale on update, not merged — an update naming only
`LogFormat` resets `LogGroup` to the default.

`SnapStart` with `ApplyOn=PublishedVersions` is refused with `InvalidParameterValueException`
(400) on `CreateFunction` and `UpdateFunctionConfiguration` when the function, as the request
leaves it, uses a runtime the
[SnapStart guide](https://docs.aws.amazon.com/lambda/latest/dg/snapstart.html) does not list
(Java 11 and later, Python 3.12 and later, .NET 8 and later), mounts a file system, or has
ephemeral storage above 512 MB. A container image function has no runtime to check. Provisioned
concurrency on a SnapStart version is refused where it is configured, as described above. An
`AWS::Lambda::Function` passes its `SnapStart` on in the same way, and its `Fn::GetAtt` returns
`SnapStartResponse.ApplyOn` and `SnapStartResponse.OptimizationStatus` (`Off`, as the resource
is the unpublished function).

Publishing a version of a SnapStart function starts its first execution environment at once and
runs the function's init, as Lambda does when it takes the snapshot. The version reads
`State=Pending` (`StateReasonCode=Creating`) until the init has finished, then `Active`, and the
environment stays idle in the warm pool for the version's first invocation. A version whose init
fails reads `State=Failed` with `StateReasonCode=FunctionError`, or `FunctionError.InitTimeout`
when the init does not finish within 130 seconds or the function's timeout, whichever is longer.
The environment is started through the warm pool, so it counts against the same limits as an
invocation's cold start: the Docker budget for Lambda, `warm-pool-max-per-function` and
`warm-pool-max-total`. When the budget is full, or Docker cannot start the container, the
version turns `Active` without an environment and its first invocation starts one. Nothing is
started for a function without SnapStart, for `$LATEST`, for a hot-reload function, or when
`floci.services.lambda.ephemeral` is on. The kept environment is evicted when it is idle for
`container-idle-timeout-seconds`, like any other, and a version still `Pending` when Floci
restarts reads `Active`. Lambda answers an `Invoke` of a `Pending` version with
`ResourceConflictException`; Floci makes the call wait for the environment being initialized and
runs on it. [Environments ahead of calls](#environments-ahead-of-calls) shows how to start those of
other functions.

With `floci.services.lambda.provisioned-concurrency-in-background`, that environment starts behind
every other container launch. The version is then `Active` at once, an init that fails is only
logged, and a call that comes before starts an environment of its own.

A function's execution environments write their logs, `START`, `END` and `REPORT`
included, to the `LogGroup` its `LoggingConfig` names, creating the group when it does not
exist, and `AWS_LAMBDA_LOG_GROUP_NAME` names that group. Once a group is named, which several
functions can share, each stream's name carries the function's name, as on AWS:
`2026/10/16/my-fn[$LATEST]<id>` rather than the default group's `2026/10/16/[$LATEST]<id>`.

For a synchronous `Invoke`, `LogType=Tail` returns the last 4,096 bytes of that invocation's
standard output and standard error, base64-encoded in `X-Amz-Log-Result` (`LogResult` in
the SDK and CLI). The first invocation also includes initialization output. A warm
invocation's tail excludes earlier invocations in the same environment. `LogType=None`,
an omitted log type, `Event` and `DryRun` omit the header. CloudWatch log forwarding
continues independently.

Warm invocation boundaries come from the Docker daemon's or kubelet's log timestamps,
so differences between Floci's clock and the log source's clock do not affect filtering.
Kubernetes snapshots also filter timestamps locally at nanosecond precision. Synchronous
durable invocations return a bounded tail across their handler invocations, including
logs produced after a checkpoint completes the execution and before the handler returns.

The execution environment gets `AWS_LAMBDA_LOG_FORMAT` from `LogFormat` and, under `LogFormat=JSON`,
`AWS_LAMBDA_LOG_LEVEL` from `ApplicationLogLevel` (`INFO` when unset, the level the API reports).
The runtime interface clients read both: a Python function writes each record as a JSON object,
`extra` keys included, and drops records under the level.

`DurableConfig` requires `ExecutionTimeout` on create. A durable function created without
a `Timeout` gets `min(ExecutionTimeout, 900)`. It always logs in JSON format, and
`LogFormat: Text` is rejected. On update the members are merged, and a function created
without `DurableConfig` cannot gain one. CloudFormation and Terraform (`durable_config`) replace
the function to add or remove it. See Durable Functions for the execution itself.

`LogGroup` is validated against AWS's documented constraint: 1-512 characters matching
`[.\-_/#A-Za-z0-9]+`. `ApplicationLogLevel` and `SystemLogLevel` belong to `LogFormat=JSON`:
a log level under Text, whether `LogFormat` names Text or is left to that default, is refused
on create and on update with `InvalidParameterValueException` ("LogLevel is not supported when
LogFormat is set to "Text". Remove LogLevel from your request or change the LogFormat to
"JSON" and try again."), as Lambda refuses it (measured in eu-west-1, 2026-10-18).

`VpcConfig` requires existing subnets and security groups in the request's account and
region, all belonging to one VPC. Missing resources, mixed VPCs, or specifying only
subnets or only security groups fail with `InvalidParameterValueException`. A rejected
update preserves the function's configuration and revision. Empty subnet and security
group lists detach the function, and the response then omits `VpcConfig`. Published
versions retain their network configuration when `$LATEST` changes.

With [IAM enforcement](iam.md) on, the function's execution role must be allowed
`ec2:CreateNetworkInterface` for an interface in each of the subnets with the security groups, since
Lambda [connects a function with the role's permissions](https://docs.aws.amazon.com/lambda/latest/dg/configuration-vpc.html);
the managed policy `AWSLambdaVPCAccessExecutionRole` allows it. The role is asked by `CreateFunction` with a
`VpcConfig`, and by `UpdateFunctionConfiguration` when the subnets, the security groups or the role of a
function in a VPC change. Without the permission the request fails with `InvalidParameterValueException`,
"The provided execution role does not have permissions to call CreateNetworkInterface on EC2", as AWS's
[evaluation suite](https://github.com/aws/aws-emulator-evaluation-suite/tree/f50b34c641b6bf6672ece25e44e6ac269475d276/behavioral)
records, and changes nothing. A connected function keeps running and can be updated otherwise whatever its
role may do later, and a stack whose update failed puts the former VPC back without asking. Floci does not
ask the role for the other permissions that page lists.

As on AWS, where a function's network interfaces sit in the subnets its `VpcConfig` names,
EC2's `DeleteSubnet` and `DeleteVpc` fail with `DependencyViolation` while a function, or a
published version of one, names the subnet or is configured in the VPC.

For Docker execution with `FLOCI_NETWORK_SECURITY_GROUP_ENFORCEMENT_ENABLED=true`,
each VPC-connected execution environment gets an ENI in a declared subnet and a
protected network namespace. Subnet selection rotates across the declared subnets
when new environments start. Security-group rules are installed before function
code starts, and SDK rule changes update warm environments. A missing ingress or
egress rule drops real packets, leaving the function's own client to time out.
With `FLOCI_SERVICES_EC2_VPC_NETWORKS_ENABLED=true`, the namespace also holds
the ENI's private IP on its VPC network. Same-VPC connections use that address
at both ends. Policy and DNS ownership track both actual interfaces, and an
attachment failure prevents the environment from starting.

The namespace permits the exact IP and TCP port of that environment's Runtime API,
so blocked application traffic does not prevent invocation delivery or results.
This does not open the emulator's other API ports. EC2 instance metadata is blocked.
A function in a VPC is refused while `FLOCI_SERVICES_LAMBDA_DOCKER_FLAGS` carries
`--privileged`: Docker drops no capability from a privileged container, so security
groups cannot bind one. Docker network, port, DNS or host overrides cannot be
combined with protected VPC execution either. Ordinary environment retirement removes the
container before releasing its helper and ENI. The firewall retires the namespace
while its helper is still present, and the ENI remains reserved until helper removal
is confirmed. Concurrent retirements share the peer-policy refresh and wait for its
result. Startup retires surviving owned helpers and their workloads.

`DeleteFunction` answers at once, and an environment that serves a call keeps its ENI until
the call has ended. A CloudFormation stack waits for that, up to 20 minutes, before it deletes
the function's security groups, subnets and VPC.

This currently allocates an ENI per execution environment. Hyperplane ENI sharing,
attachment-time IAM permission checks and NACLs are not emulated by this path.
The security-group flag is opt-in and applies to Docker execution.

The optional [public VPC routing mode](ec2.md#nat-gateways) adds managed NAT
destinations. With `FLOCI_NETWORK_VPC_ROUTING_ENABLED=true`,
`FLOCI_NETWORK_VPC_ROUTING_PUBLIC_AWS_API=true` and `FLOCI_DNS_SPOOF_AWS_ENDPOINTS=true`,
protected Docker functions receive no automatic `AWS_ENDPOINT_URL`. Their SDKs use
normal AWS endpoints through the configured DNS, TLS and NAT path. Explicit function and
Docker environment settings retain their precedence. The Runtime API remains reachable when an
application's API route or security-group egress is blocked.

`RuntimeVersionConfig.RuntimeVersionArn` is returned for managed (non-image)
runtimes. Its value is derived from the runtime name, so it is stable across
restarts.

### File system configs

`FileSystemConfigs` mounts one EFS access point under the requested `/mnt/...`
path when using the Docker executor. The function must include VPC subnet and
security group configuration. The Kubernetes and process executors omit these
mounts.

Floci initializes a new access-point volume from `RootDirectory.CreationInfo`.
A separate Docker metadata volume records completion, so the Lambda mount
starts empty and root permission changes survive emulator restarts. Floci
omits its cleanup labels from the metadata volume so Floci-scoped Docker
pruning preserves it. Keep it while its access-point volumes exist. With EFS in
`memory` storage, no file system outlives the emulator, so a stopping Floci
removes the metadata volume it created. Volumes created by older Floci versions
keep their existing root permissions and can be initialized explicitly. A failed
initialization stops the launch and retries on the next cold start.

The access point's primary and secondary GIDs become supplementary groups.
Docker group IDs must be in the range 0 to 2147483647. The process keeps its
container user by default. For an owner-only root such as `0700`, set
`FLOCI_STORAGE_EFS_MOUNT_USER` to the owner's `uid:gid` when the image uses a
different UID. When access-point metadata is absent, `floci.storage.efs`
provides the same [fallback settings](ecs.md#efs-volume-ownership) as ECS mounts.

With IAM enforcement on, the function's execution role needs
`elasticfilesystem:ClientMount`, from its own policies or from the file system
policy, and `elasticfilesystem:ClientWrite` to write: without it the file system
is mounted read-only. A file system without a policy lets every client mount and
write. The [rules](ecs.md#efs-mounts-under-iam-enforcement) are those of ECS
tasks with IAM authorization and encryption in transit. A refused mount fails
`Invoke` with `EFSMountFailureException` (403) and starts no container.

This configuration is supported through the Lambda API, `AWS::Lambda::Function`
resources, and `AWS::Serverless::Function` resources.

S3 Files access points are not currently emulated and are rejected instead of
being mounted as an empty local volume.

!!! note "Resolving public hostnames from Lambda"
    A Lambda whose handler reaches a public host (`fetch()`/HTTPS to e.g.
    `business-api.tiktok.com`) resolves it through Floci's embedded DNS. As a
    safety net, Floci also appends configurable public resolvers (default
    `8.8.8.8`, `8.8.4.4`) after its own IP on each spawned container's DNS list,
    so name resolution still works if the embedded forwarder cannot answer.

    Explicit `--dns` flags replace those automatic resolvers. In that case,
    the injected `AWS_ENDPOINT_URL` uses the reachable Docker host address
    instead of a hostname that requires Floci's resolver.

    Tune or disable this for offline / locked-down networks where those resolvers
    are blocked:

    ```bash
    FLOCI_DNS_CONTAINER_FALLBACK_SERVERS=1.1.1.1,1.0.0.1   # use different resolvers
    FLOCI_DNS_CONTAINER_FALLBACK_ENABLED=false             # inject only Floci's DNS
    ```

!!! tip "Docker Compose service names"
    If Floci runs as a Docker Compose service, set `FLOCI_HOSTNAME` to the
    service name, for example `FLOCI_HOSTNAME=floci`. When no explicit Lambda
    Docker network is configured, Floci automatically attaches Lambda
    containers to the current Compose network. Floci then injects
    `AWS_ENDPOINT_URL=http://floci:4566` into Lambda containers and returns
    SQS `QueueUrl` values with the same reachable host. With TLS on, a function
    on a managed runtime gets `https://floci:4566` instead, as
    [Containers Floci Launches](../configuration/tls.md#containers-floci-launches)
    describes.

    This avoids function-side rewrites from `localhost` or `localhost.floci.io`
    to `floci`, and keeps normal AWS SDK clients pointed at the Docker DNS name
    that the Lambda container can resolve.

!!! note "Path-style as a workaround"
    If you cannot use virtual-hosted-style (e.g. Floci is running natively on
    the host, not in Docker), configure the SDK client with
    `forcePathStyle: true` / `s3ForcePathStyle: true`. Requests will go to
    `http://localhost:4566/my-bucket/key` instead and work without DNS.

#### Migrating from LocalStack

If your Lambda functions have `AWS_ENDPOINT_URL=http://localhost.localstack.cloud:4566`
hardcoded, add the LocalStack suffix to Floci's DNS resolver so it resolves to
Floci's IP without any function-side changes:

Via environment variable, use a comma-separated list for multiple suffixes:

```bash
# Single suffix
FLOCI_DNS_EXTRA_SUFFIXES=localhost.localstack.cloud

# Multiple suffixes
FLOCI_DNS_EXTRA_SUFFIXES=localhost.localstack.cloud,localhost.example.internal
```

On an internal Docker bridge, Docker's embedded resolver does not forward external
queries. When a Lambda has configured DNS servers, Floci supplies a read-only
resolver file before the runtime starts. Docker's resolver remains first for
container aliases; configured servers handle queries Docker cannot forward.
The runtime retains its image
user, entrypoint, and filesystem permissions. A small, labelled Docker volume
holds the file and is removed when the Lambda execution environment is removed.
Preparation uses Docker APIs, including with a remote daemon; no helper process
runs and no additional image is needed. Explicit resolver mounts and containers
sharing another container's network namespace keep their existing DNS setup.
Failed helper or resolver-volume removal remains queued for the existing cleanup
sweep. Retrying cleanup does not release the Runtime API port a second time.

### Real AWS Credentials

By default, a Lambda function whose execution role exists in Floci's IAM store receives temporary credentials for that role. SDK calls made by the function identify as `assumed-role/<role>/<function-name>`, and IAM enforcement evaluates the role's policies. With IAM enforcement off, a function whose role is unknown to Floci keeps the compatibility fallback described below.

With IAM enforcement enabled, a function's execution role must be one Lambda can assume: a role Floci's IAM store holds in the function's own account, under the ARN the function names, whose trust policy lets `lambda.amazonaws.com` assume it. A role can be passed only to a service of its own account, so another account's role is refused too. `CreateFunction` and `UpdateFunctionConfiguration` refuse any other role, one Floci does not hold included, with `400 InvalidParameterValueException` "The role defined for the function cannot be assumed by Lambda.", as AWS does. The role is read again whenever an execution environment starts, so a function whose role was deleted or no longer trusts Lambda gets the same error and no environment starts. Floci reads the trust policy with the function's unqualified ARN as `aws:SourceArn` and its account as `aws:SourceAccount`; which keys AWS sets when Lambda assumes a function's role has not been measured.

For hybrid local/cloud testing, where some services are emulated and others hit real AWS, you can mount your host `~/.aws` directory into Lambda containers:

```yaml
services:
  floci:
    image: floci/floci:latest
    environment:
      FLOCI_SERVICES_LAMBDA_AWS_CONFIG_PATH: /Users/me/.aws
    volumes:
      - /var/run/docker.sock:/var/run/docker.sock
```

When `aws-config-path` is set:

- The host path is bind-mounted **read-only** into each Lambda container at `/opt/aws-config`
- `AWS_SHARED_CREDENTIALS_FILE` and `AWS_CONFIG_FILE` env vars are set so the SDK discovers credentials regardless of the container's HOME directory
- No `AWS_ACCESS_KEY_ID` / `AWS_SECRET_ACCESS_KEY` / `AWS_SESSION_TOKEN` env vars are injected

When unset (default), Floci injects execution-role credentials for a known role. For an unknown role, Floci reads credentials from its own environment and falls back to `test`/`test`/`test`.

!!! tip "Routing specific services to real AWS"
    To keep some services on Floci while others hit real AWS, clear the global endpoint and set service-specific overrides in your function's `--environment`:

    ```
    AWS_ENDPOINT_URL=                                          # clear Floci's global endpoint
    AWS_ENDPOINT_URL_SES=http://localhost.floci.io:4566       # SES stays on Floci
    AWS_ENDPOINT_URL_CLOUDWATCHLOGS=http://localhost.floci.io:4566  # CloudWatch stays on Floci
    ```

    The AWS SDK supports `AWS_ENDPOINT_URL_<SERVICE>` natively. Services without an override will use real AWS endpoints.

!!! note "Credential passthrough without mounting"
    For functions whose execution role is unknown to Floci, you can pass static credentials to Floci's environment directly. When `aws-config-path` is unset, Floci forwards its own `AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY`, and `AWS_SESSION_TOKEN` env vars into those Lambda containers:

    ```yaml
    environment:
      AWS_ACCESS_KEY_ID: ${AWS_ACCESS_KEY_ID}
      AWS_SECRET_ACCESS_KEY: ${AWS_SECRET_ACCESS_KEY}
      AWS_SESSION_TOKEN: ${AWS_SESSION_TOKEN}
    ```

    A known execution role takes precedence over `AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY`, and `AWS_SESSION_TOKEN` values in the function environment. Use `aws-config-path` when the function must use mounted credentials instead of its emulated execution role.

    Passthrough is on whenever those three variables are set in Floci's own environment, so a
    Floci started from a shell that exports real AWS credentials (`aws-vault exec`, a sourced
    credentials file, a CI runner) hands them to any function whose role it does not know. An
    `AWS_PROFILE` or an `aws sso login` alone does not do this: those populate config and cache
    files, not the environment. Floci logs a `WARN` carrying the forwarded access-key prefix the
    first time it happens. Give the function a role Floci knows, or set `aws-config-path`, to keep
    host credentials out of the container. With IAM enforcement on, Floci forwards none of them.

### Locally built images

A container image function whose `ImageUri` names an image already present on the Docker daemon runs that image directly. This includes AWS-shaped `<account>.dkr.ecr.<region>.amazonaws.com/<repo>:<tag>` URIs, which are otherwise rewritten to [Floci's emulated ECR registry](ecr.md) at pull time: build the image under the exact URI the function declares (`docker build -t <ImageUri> .`) and no push is needed. With `FLOCI_DOCKER_IMAGE_REGISTRY_BASE` set, tag it as `<base>/<ImageUri>` instead, since that is the reference Floci launches. Set `FLOCI_SERVICES_ECR_PREFER_LOCAL_IMAGES=false` to always resolve AWS-shaped URIs through the emulated registry.

### Private registry authentication

Container image functions (`"PackageType": "Image"`) that pull from private registries need Docker credentials. See [Docker Configuration → Private Registry Authentication](../configuration/docker.md#private-registry-authentication) for the full guide.

### Image source validation

`CreateFunction` and `UpdateFunctionCode` check an ECR `ImageUri` against [Floci's emulated ECR](ecr.md) and refuse it with `InvalidParameterValueException` (HTTP 400), as AWS does:

- a repository that does not exist, or a tag or digest that was never pushed to it: `Source image <ImageUri> does not exist. Provide a valid source image.`
- a registry of another Region than the function's: `Source image <ImageUri> is not valid. Provide a valid source image.`

A refused create leaves no function behind, and a refused update leaves the deployed image in place. Push the image to the emulated registry first (see [ECR](ecr.md)), or, with IAM enforcement off, build it on the Docker daemon under its ECR URI (above), which needs no push. An `ImageUri` outside ECR, in another account's registry, or checked while Floci's ECR is disabled, has no Docker daemon to query, or its registry answers with an error, is not refused (a registry of another Region is refused regardless).

A function that has an image of another Region's registry, stored by an earlier version of Floci, keeps it and can be deployed from it again. A stack whose update fails, or that `RollbackStack` takes back, gets such an image back too, as long as the registry still holds it.

### Image digest

Where `ImageUri` names an image in Floci's ECR, `CreateFunction` and `UpdateFunctionCode` read the digest of its tag once. The
function reports that digest as `CodeSha256`, 64 hexadecimal digits. With the `docker` executor every new container starts from it,
so pushing another image under the same tag changes nothing until the next `UpdateFunctionCode`. Without a known digest, as for an
image in another registry, `CodeSha256` stays empty and the function runs what its URI names. So does a function whose image is
taken from the Docker daemon.

With the `kubernetes` executor a pod runs what `ImageUri` names, because the cluster pulls the image itself and not from Floci's
registry. A tag that has moved there changes what the next pod runs.

A function keeps its image when the registry loses it: Floci starts the container from the image with that digest on the Docker
host, for an `ImageUri` with a tag also where that tag names another image by now. With IAM enforcement on, the repository must
still exist and allow the pull. If neither the registry nor the Docker host has the image, an invocation fails with an error that
names the digest. Call `UpdateFunctionCode` with the `ImageUri` to deploy the image that the tag names now. A published version
keeps its digest: publish another one after that.

A tag can name an image index with an image for each architecture. The digest is that of the index then, and each function starts
the image of the platform it runs on. Where the Docker host can hold only one of them under the digest of the index, as Docker's
classic image store does, a function of the other architecture starts by the digest that the index names for its platform. The
[verification of a function's session](iam.md#local-lambda-execution-identity) does not take such a container for the
function's.

With IAM enforcement off, an image that the Docker daemon holds under the function's own `ImageUri` is preferred (see
[Locally built images](#locally-built-images)). If the tag is in Floci's ECR too, `CodeSha256` is the digest there, while the
container runs the daemon's image. Set `FLOCI_SERVICES_ECR_PREFER_LOCAL_IMAGES=false` to start from the digest. While Floci's ECR
is disabled, a function with a digest runs what its `ImageUri` names.

A function that an earlier version of Floci stored with its digest (`Code.ResolvedImageUri` of `GetFunction` ends in
`@sha256:...`) reports it as `CodeSha256` too, and its next container starts from it and no longer from the tag. A function stored
without a digest still starts from its tag, and `CodeSha256` stays empty until the next `UpdateFunctionCode`.

### Image user and working directory

AWS runs a container image function as its own least-privileged user, not the image's `USER`. Floci keeps running the container as the image's user, but before it starts the container it checks that Lambda's user could enter the working directory (`ImageConfig.WorkingDirectory`, or the image's `WORKDIR`). Lambda's user owns nothing in the image, so a directory on that path must be executable by other users. Symlinks on the path are followed, and the check stops at a file system the function mounts from EFS, which Lambda enters as the access point's user. When a directory is not executable by other users, such as a `0700` home directory owned by the image's user, the invocation fails with `Runtime.InvalidEntrypoint`, as on AWS. Set `WORKDIR` to a directory everyone can enter, such as `/`.

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

# Package a simple Node.js function
cat > index.mjs << 'EOF'
export const handler = async (event) => {
  console.log("Event:", JSON.stringify(event));
  return { statusCode: 200, body: JSON.stringify({ hello: "world" }) };
};
EOF
zip function.zip index.mjs

# Deploy the function
aws lambda create-function \
  --function-name my-function \
  --runtime nodejs22.x \
  --role arn:aws:iam::000000000000:role/lambda-role \
  --handler index.handler \
  --zip-file fileb://function.zip \
  --endpoint-url $AWS_ENDPOINT_URL

# Invoke synchronously
aws lambda invoke \
  --function-name my-function \
  --payload '{"key":"value"}' \
  --cli-binary-format raw-in-base64-out \
  response.json \
  --endpoint-url $AWS_ENDPOINT_URL

cat response.json

# Invoke asynchronously
aws lambda invoke \
  --function-name my-function \
  --invocation-type Event \
  --payload '{"key":"value"}' \
  --cli-binary-format raw-in-base64-out \
  /dev/null \
  --endpoint-url $AWS_ENDPOINT_URL

# Update code
zip function.zip index.mjs
aws lambda update-function-code \
  --function-name my-function \
  --zip-file fileb://function.zip \
  --endpoint-url $AWS_ENDPOINT_URL
```

## Event Source Mappings

Connect Lambda to SQS, Kinesis, or DynamoDB Streams. Mappings to an Amazon MSK cluster, a self-managed Apache Kafka cluster, an Amazon MQ broker or an Amazon DocumentDB cluster are accepted, validated, kept and returned, but Floci does not poll these sources, so such a mapping never invokes the function.

A `UUID` in the path that is not 36 characters long is refused with a `ValidationException` before the mapping is looked up, as AWS answers a [get](https://github.com/aws/aws-emulator-evaluation-suite/blob/main/wire/lambda/onyx-traj-stream-mapping-discovery-by-function-and-by-stream.json), an [update](https://github.com/aws/aws-emulator-evaluation-suite/blob/main/wire/lambda/rmq-traj-mapping-request-shape-mistakes.json) and a [delete](https://github.com/aws/aws-emulator-evaluation-suite/blob/main/wire/lambda/esm-delete-uuid-length-bounds.json). One of 36 characters that names no mapping gets a `ResourceNotFoundException`.

`BatchSize` is 1 to 10,000 for every source. A create or update with another number is refused with the `ValidationException` AWS answers, a [create](https://github.com/aws/aws-emulator-evaluation-suite/blob/main/wire/lambda/rmq-traj-mapping-request-shape-mistakes.json) before its function is looked up, and an [update](https://github.com/aws/aws-emulator-evaluation-suite/blob/main/wire/lambda/update-esm-batch-size-range-on-standard-queue.json) leaves the mapping as it was.

A create without a source is refused with an `InvalidParameterValueException`, [`Unrecognized event source.`](https://github.com/aws/aws-emulator-evaluation-suite/blob/main/wire/lambda/esm-unrecognized-source-and-missing-start-timestamp-refused.json), and one with the ARN of something Lambda does not read, such as a bucket, with [`Unrecognized event source. Unsupported source arn : <ARN>`](https://github.com/aws/aws-emulator-evaluation-suite/blob/main/wire/lambda/esm-error-paths.json). The ARN of a DynamoDB table instead of its stream's is refused with [`Unrecognized event source. Expected arn of format arn:aws:dynamodb:<region>:123456789012:table/TableName/stream/StreamId`](https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/dynamodb__lambda/check_stream_mapping_rejects_a_table_arn_in_place_of_its_stream_arn.py); the recording is of us-west-2, and that the text names the Region of the ARN it was given is Floci's reading. A `StartingPosition` of `AT_TIMESTAMP` without a `StartingPositionTimestamp` is refused with [`Need to specify a timestamp`](https://github.com/aws/aws-emulator-evaluation-suite/blob/main/wire/lambda/esm-unrecognized-source-and-missing-start-timestamp-refused.json).

For DynamoDB Streams mappings, Floci retries failed batches with exponential backoff, honors `MaximumRetryAttempts` and `MaximumRecordAgeInSeconds`, and sends discarded batches to configured SQS, SNS, or S3 `DestinationConfig.OnFailure` destinations. With `BisectBatchOnFunctionError`, a batch that fails with a function error is split in half and retried, narrowing it down to the failing record, which then follows the normal retry and record age rules. Splits do not count as retry attempts, and only function errors split: throttles do not, and a partial batch response retries from the reported record. If the OnFailure destination refuses a discarded batch, Floci logs the failure, drops the batch and advances past it. Whatever `FLOCI_SERVICES_DYNAMODB_STREAM_RETENTION_ENABLED` says, a mapping never delivers a stream record more than 24 hours old, as on AWS, where the stream has dropped it by then. Such records at the head of a batch are skipped without an OnFailure record, when a batch is first read and when its retry is due, and the records after them follow as a new batch with fresh retries. A throttled batch, or one whose container the host cannot start, uses no attempt and is discarded once it is older than `MaximumRecordAgeInSeconds`. With the defaults (`-1` or unset), a record that keeps failing holds its shard back until it is 24 hours old, plus at most one retry backoff.

For Kinesis mappings, a function error leaves the shard checkpoint in place and the same batch is retried with exponential backoff. With `FunctionResponseTypes: ["ReportBatchItemFailures"]`, a partial batch response moves the checkpoint up to the lowest reported record and retries from there, and a malformed response retries the whole batch. Each of these retries counts toward `MaximumRetryAttempts`; when a partial batch response moves the checkpoint forward, the attempts count again from the new checkpoint, as they do for DynamoDB Streams. When the attempts run out, or a failed batch is older than `MaximumRecordAgeInSeconds`, Floci discards the batch: it sends one invocation record with a `KinesisBatchInfo` block to the SQS, SNS, or S3 `DestinationConfig.OnFailure` destination, if one is set, moves the checkpoint past the batch and goes on with the next records of the shard. If the destination refuses the record, Floci logs the failure and discards the batch all the same. With the defaults (`-1` or unset) a failing batch is retried until it succeeds. A throttle, or a container the host cannot start, leaves the checkpoint in place, without a backoff and without using an attempt, until the batch is older than `MaximumRecordAgeInSeconds`: then it is discarded the same way, with an `approximateInvokeCount` of the invocations that ran. The record age is checked only when an invoke fails, is throttled or cannot start, so records are not dropped before their first invoke. With `BisectBatchOnFunctionError`, a batch that fails with a function error is split in half and retried, as for DynamoDB Streams, narrowing it down to the failing record, which then follows the normal retry and record age rules. Splits do not count as retry attempts, and a batch already older than `MaximumRecordAgeInSeconds` is discarded rather than split. `FunctionResponseTypes` can be set or cleared on an existing mapping with `UpdateEventSourceMapping`.

With IAM enforcement on, Floci writes the record for an S3 `OnFailure` destination of either kind of mapping with the execution role of the function that failed the batch, as Lambda does. The role must be one Lambda can assume, and needs `s3:PutObject` on the object, `s3:ListBucket` on the bucket and, when the bucket encrypts with a customer managed KMS key, `kms:GenerateDataKey` on the key. Without them the record is not written: Floci logs the refusal and discards the batch all the same. The S3 actions are those the Lambda developer guide lists for an S3 destination, generated into `iam-authorized-actions.json` (`onFailureDestinationRoleActions`).

An SQS or SNS `OnFailure` destination is written as the execution role too: with IAM enforcement on, the role needs `sqs:SendMessage` or `sns:Publish` on the queue or topic, and the target's own policy has to allow the role when it is in another account. When the queue or topic encrypts with a customer managed KMS key, the role also needs the KMS actions a send or publish to it asks of the key. A key that is disabled or pending deletion refuses the record whether or not IAM enforcement is on, and the batch is discarded all the same.

For both stream sources, the first retry waits twice `FLOCI_SERVICES_LAMBDA_POLL_INTERVAL_MS` (2 seconds by default), and each later retry waits twice as long as the one before, up to 60 seconds.

For SQS mappings, a function error returns every delivered message to the queue with the queue's `VisibilityTimeout`, so it is received again after that timeout and the queue's `RedrivePolicy` applies as usual. With `FunctionResponseTypes: ["ReportBatchItemFailures"]`, only the messages the function reports are returned and the rest are deleted; a malformed response returns the whole batch.

With [IAM enforcement](iam.md) on, Floci reads a queue or stream as the function's execution role, which must be one Lambda can assume and must be allowed each of these actions on the source:

| Source | Actions | Managed policy |
|--------|---------|----------------|
| SQS queue | `sqs:ReceiveMessage`, `sqs:DeleteMessage`, `sqs:GetQueueAttributes` | [`AWSLambdaSQSQueueExecutionRole`](https://docs.aws.amazon.com/lambda/latest/dg/services-sqs-configure.html) |
| Kinesis stream | `kinesis:DescribeStream`, `kinesis:GetRecords`, `kinesis:GetShardIterator`, `kinesis:ListShards` | [`AWSLambdaKinesisExecutionRole`](https://docs.aws.amazon.com/lambda/latest/dg/services-kinesis-create.html) |
| Kinesis stream consumer | `kinesis:SubscribeToShard` on the consumer, and the actions above on its stream | the same |
| DynamoDB stream | `dynamodb:DescribeStream`, `dynamodb:GetRecords`, `dynamodb:GetShardIterator` | [`AWSLambdaDynamoDBExecutionRole`](https://docs.aws.amazon.com/lambda/latest/dg/services-dynamodb-eventsourcemapping.html) |

The actions are those the managed policy allows on the source, and the policy is the one the Lambda developer guide names for it. They are generated into `iam-authorized-actions.json` (`eventSourceMappingRoleActions`). The two `List` actions of these policies that name no stream, `kinesis:ListStreams` and `dynamodb:ListStreams`, are not asked for. Neither is `kinesis:DescribeStreamSummary`, which the policy and the guide list: AWS [maps and reads a stream without it](https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/dynamodb__kinesis__lambda/check_check_kinesis_stream_triggers_lambda.py).

- Before the role's permissions, with enforcement on or off, `CreateEventSourceMapping` refuses a queue that does not exist in the function's account with an `InvalidParameterValueException`, as [AWS answers](https://github.com/aws/aws-emulator-evaluation-suite/blob/main/wire/lambda/esm-error-paths.json) for a role without any permission: `Error occurred while ReceiveMessage. SQS Error Code: AWS.SimpleQueueService.NonExistentQueue. SQS Error Message: The specified queue does not exist.` Floci does not look for a queue of another account: with enforcement on the permissions decide, and with it off the mapping is created.
- `CreateEventSourceMapping` refuses a role that lacks one of them with an `InvalidParameterValueException`, whether the mapping is enabled or not. For a queue it names the first action the role lacks, in the order above: `The function execution role does not have permissions to call ReceiveMessage on SQS`. For a stream the text starts `Cannot access stream <ARN>` and names the same actions whichever is missing, as AWS answers for a [DynamoDB](https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/dynamodb__lambda/check_stream_mapping_is_rejected_for_a_role_without_stream_read.py) and a [Kinesis](https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/cloudwatch__kinesis__lambda/check_obs_lambda_2_kinesis_esm_role_without_stream_read_rejected.py) stream; for a stream consumer the text has not been measured. A role Lambda cannot assume is refused first, with the text `CreateFunction` answers for it; that order has not been measured.
- A mapping is made in the request's Region, of a function of the request's account and an event source, both in that Region. `CreateEventSourceMapping` and `UpdateEventSourceMapping` answer `ResourceNotFoundException` for a function name or ARN that gives another account, as neither is among the operations a function's policy [can grant another account](https://docs.aws.amazon.com/lambda/latest/dg/access-control-resource-based.html). A function ARN of another Region is refused with an `InvalidParameterValueException`, and so is an event source of another Region. None of these answers has been measured.
- A function has one mapping of a queue. `CreateEventSourceMapping` refuses a second one, after the checks above, with a `ResourceConflictException` (409) that names the first, as [AWS answers](https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/lambda/check_create_event_source_mapping_duplicate_conflict.py): `An event source mapping with SQS arn (" <ARN> ") and function (" <name> ") already exists. Please update or delete the existing mapping with UUID <UUID>`. A mapping [outlives its function](https://docs.aws.amazon.com/lambda/latest/api/API_DeleteFunction.html), so it also stands in the way after the function was deleted and created again. The function and each of its versions and aliases count apart, which is Floci's reading of the recorded answer. A stack update that gives the mapping another logical ID fails for the same reason, because the new resource is created before the old one is deleted. Two mappings stored by an earlier version of Floci keep working, and each can be updated and deleted.
- A stack update that gives an `AWS::Lambda::EventSourceMapping` another `EventSourceArn`, `SelfManagedEventSource`, `StartingPosition` or `StartingPositionTimestamp` replaces the mapping, as on AWS. Both exist until the update is done, so another starting position alone is refused for a self-managed Kafka topic that the new mapping reads in no consumer group of its own, as the function has a mapping of it already.
- `UpdateEventSourceMapping` does not check the role. Whether AWS does is not known: AWS's evaluation suite records no update made while the role lacks an action.
- `UpdateEventSourceMapping` does not look for another mapping of the same source either: an update that gives a mapping the function of another one, or its self-managed Kafka topic, is not refused. What AWS answers is not recorded.
- Each poll checks the role again. While it may not read the source, Floci reads nothing, invokes nothing and tries again at the next poll. It logs the reason once, and again only when the reason changes, or when the source has been read or the mapping disabled in between. The mapping stays enabled, and so it does when the check itself fails.
- A Deny in a queue's own policy stops the polls when it is for everyone or for the role's account, but not when it only names the role. AWS's evaluation suite [records](https://github.com/aws/aws-emulator-evaluation-suite/blob/f50b34c641b6bf6672ece25e44e6ac269475d276/behavioral/dynamodb__lambda__sqs/check_queue_policy_deny_suppresses_esm_delivery.py) the first and the last. A Deny for the account has not been measured.
- A mapping to a published version or an alias is checked against the role that version was published with, not the role `$LATEST` has now.
- A source in another account is read in that account, with enforcement on or off. With it on, the policy of the queue, stream or consumer has to allow the role too.

Floci reads nothing from the sources it does not poll, nor the secrets their `SourceAccessConfigurations` name. With enforcement on, `CreateEventSourceMapping` still refuses such a mapping to a role that may not make the request Lambda makes first for the source, as AWS's evaluation suite records it, with the recorded text of an `InvalidParameterValueException`:

| Source | What the role needs | Recorded text |
|--------|---------------------|---------------|
| Amazon MQ broker | `mq:DescribeBroker` on the broker | [`Cannot access broker eventSourceArn. Please ensure the role can perform the DescribeBroker action on your broker in IAM.`](https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/lambda/check_mq_esm_role_without_describe_broker_rejected_before_the_broker_is_looked_up.py) |
| Amazon MSK cluster | `kafka:DescribeClusterV2` on the cluster, or both `kafka:DescribeCluster` on the cluster and `kafka:GetBootstrapBrokers` on `*` | [`Cannot access cluster <ARN>. Please ensure the role can perform the DescribeClusterV2 (recommended) or DescribeCluster and GetBootstrapBrokers actions on your cluster in IAM.`](https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/lambda/check_msk_esm_role_without_describe_cluster_rejected_before_the_cluster_is_looked_up.py) |
| Amazon DocumentDB cluster | `secretsmanager:GetSecretValue` on each secret `SourceAccessConfigurations` names | [`Cannot access secret manager, please ensure the role can perform the 'secretsmanager:GetSecretValue' action on your cluster in IAM.`](https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/lambda/check_docdb_esm_without_database_name_rejected_before_any_access_check.py) |

The actions and texts are vendored from the suite in `src/main/resources/lambda/event-source-refusals.json` by `tools/aws/fetch_lambda_source_refusals.py`. That `DescribeClusterV2` alone is enough is recorded; that the other two are is what the text says. The role also has to be one Lambda can assume, and the policy of a secret in another account has to allow it. The suite records no such refusal for a self-managed Apache Kafka cluster or for the VPC connection of an MSK cluster in another account, so the role of a mapping to one is not checked. No role is checked again after such a mapping is created.

With enforcement on or off, `CreateEventSourceMapping` then refuses a source that does not exist, as the suite records for each of these:

| Absent | Answer |
|--------|--------|
| Amazon MQ broker | `ResourceNotFoundException`, [`The broker resource: eventSourceArn you requested does not exist.`](https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/lambda__mq/check_refarch_mq_esm_rejected_when_rabbitmq_broker_does_not_exist.py) |
| Amazon MSK cluster | `ResourceNotFoundException`, [`The cluster resource: <ARN> you requested does not exist.`](https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/lambda/check_msk_esm_role_without_describe_cluster_rejected_before_the_cluster_is_looked_up.py) |
| Secret a DocumentDB mapping names in `SourceAccessConfigurations` | `InvalidParameterValueException`, [`Lambda received ResourceNotFoundException from Secrets Manager.`](https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/lambda/check_docdb_esm_without_database_name_rejected_before_any_access_check.py) |

What AWS answers for a DocumentDB cluster, the VPC connection of an MSK cluster or a secret of another source that does not exist is not recorded, so Floci does not look these up.

A DynamoDB Streams mapping created with `StartingPosition: LATEST` delivers only records written after it is created, so a stream that is empty at creation delivers everything written later. After a restart it still resumes from the trim horizon, because native stream records are volatile. Deleting or disabling a mapping stops any poll that has not yet invoked the function. An invocation already running completes, but its checkpoint is not saved: a deleted mapping is never recreated and its result is dropped, and a disabled mapping re-reads that batch when it is enabled again.

```bash
# SQS trigger
QUEUE_ARN=$(aws sqs get-queue-attributes \
  --queue-url $AWS_ENDPOINT_URL/000000000000/orders \
  --attribute-names QueueArn \
  --query Attributes.QueueArn --output text \
  --endpoint-url $AWS_ENDPOINT_URL)

aws lambda create-event-source-mapping \
  --function-name my-function \
  --event-source-arn $QUEUE_ARN \
  --batch-size 10 \
  --endpoint-url $AWS_ENDPOINT_URL
```

`ListEventSourceMappings` refuses an `EventSourceArn` that is not one of a source with the `InvalidParameterValueException`
of a create, as AWS answers for a
[topic](https://github.com/aws/aws-emulator-evaluation-suite/blob/main/wire/lambda/snx-traj-sns-trigger-is-not-an-event-source-mapping.json), a
[function](https://github.com/aws/aws-emulator-evaluation-suite/blob/main/wire/lambda/list-event-source-mappings-qualified-filter-and-unsupported-source.json), a
[DynamoDB table](https://github.com/aws/aws-emulator-evaluation-suite/blob/main/wire/lambda/onyx-traj-stream-mapping-discovery-by-function-and-by-stream.json) and a
[broker without its ID](https://github.com/aws/aws-emulator-evaluation-suite/blob/main/wire/lambda/rmq-traj-find-the-mapping-from-the-broker-side.json):
`Unrecognized event source. Expected arn of format arn:aws:mq:<region>:123456789012:broker:brokerName:brokerId`. That a create
answers the last one too is Floci's reading. The ARN of a source that no mapping has lists nothing.

`ListEventSourceMappings` accepts `MaxItems` from 1 to 10,000 and returns at most 100
mappings in each response, as AWS does, with `NextMarker` when more remain. Pass that
value as `Marker` to continue listing. Markers are signed and scoped to the account,
region, `FunctionName` and `EventSourceArn` of the listing that issued them; the final
page omits `NextMarker`.

### MaximumBatchingWindowInSeconds (SQS)

`CreateEventSourceMapping` and `UpdateEventSourceMapping` accept a
`MaximumBatchingWindowInSeconds` integer between 0 and 300. `GetEventSourceMapping`
and `ListEventSourceMappings` echo it back when set; responses omit the field when
it was never configured. Values outside 0 to 300 are rejected with
`InvalidParameterValueException`.

When the window is greater than 0, the SQS poller holds an underfilled batch open,
accumulating messages across polls, and invokes the function once the batch reaches
`BatchSize` or the window elapses since the first buffered message, whichever comes
first. A window of 0 (or an unset window) invokes as soon as any message is
available, which is the previous behaviour.

```bash
aws lambda create-event-source-mapping \
  --function-name my-function \
  --event-source-arn $QUEUE_ARN \
  --batch-size 10 \
  --maximum-batching-window-in-seconds 5 \
  --endpoint-url $AWS_ENDPOINT_URL
```

### ScalingConfig (SQS only)

`CreateEventSourceMapping` and `UpdateEventSourceMapping` accept a
`ScalingConfig.MaximumConcurrency` integer between 2 and 1000 on SQS
event sources, matching the AWS wire format. `GetEventSourceMapping` and
`ListEventSourceMappings` echo the value back when set; responses omit
the `ScalingConfig` field entirely when no cap is configured.

```bash
aws lambda create-event-source-mapping \
  --function-name my-function \
  --event-source-arn $QUEUE_ARN \
  --scaling-config MaximumConcurrency=5 \
  --endpoint-url $AWS_ENDPOINT_URL
```

Validation mirrors AWS: values outside 2–1000 are rejected with
`InvalidParameterValueException`, and `ScalingConfig` on a non-SQS event
source (Kinesis / DynamoDB Streams) is also rejected. Those services
use `ParallelizationFactor` instead, which is a separate field.

An SQS mapping runs up to `MaximumConcurrency` invocations at once. On a FIFO queue a message group
is still delivered one batch at a time, so the number of groups can keep it lower, as on AWS.

!!! note "Differences from AWS"
    A mapping with no `MaximumConcurrency` invokes one batch at a time, where AWS starts at five
    concurrent batches and scales up. Each poll interval (`poll-interval-ms`, one second by default)
    starts at most `MaximumConcurrency` batches.

### ProvisionedPollerConfig (SQS and Kafka only)

`CreateEventSourceMapping` and `UpdateEventSourceMapping` accept a
`ProvisionedPollerConfig` with the limits of
[provisioned mode](https://docs.aws.amazon.com/lambda/latest/dg/invocation-eventsourcemapping.html#invocation-eventsourcemapping-provisioned-mode),
and the responses return it with the default of a number that was left out:

| Source | `MinimumPollers` | `MaximumPollers` | `PollerGroupName` |
|--------|------------------|------------------|-------------------|
| SQS | 2 to 200, default 2 | 2 to 10,000, default 200 | not supported |
| Kafka | 1 to 200, default 1 | 1 to 2,000, default 200 | up to 128 letters, digits, `-` and `_` |

`MaximumPollers` may not be less than `MinimumPollers`. An update with an empty
`ProvisionedPollerConfig` ends provisioned mode. As on AWS, an SQS mapping cannot
have `ScalingConfig.MaximumConcurrency` at the same time, so an update that sets
one has to empty the other. Any other value or source is rejected with
`InvalidParameterValueException`.

!!! note "Enforcement status"
    Floci stores and returns the setting. Its SQS poller works the same with it,
    and the limits of a poller group (100 mappings, 2,000 pollers) are not checked.

### SourceAccessConfigurations

`CreateEventSourceMapping` and `UpdateEventSourceMapping` take up to 23 entries. An entry whose `Type` is not one
of the API's is rejected with a `ValidationException` that lists them all, on create
[before the function is looked up](https://github.com/aws/aws-emulator-evaluation-suite/blob/main/wire/lambda/rmq-traj-mapping-request-shape-mistakes.json).
Floci does not check that a type fits the kind of source.

### LoggingConfig (Kafka only)

A Kafka mapping's `LoggingConfig.SystemLogLevel` may be `DEBUG`, `INFO` or `WARN`. It is
stored and returned, and an update with an empty `LoggingConfig` removes it. Another level,
or another kind of source, is rejected with `InvalidParameterValueException`.
[On AWS](https://docs.aws.amazon.com/lambda/latest/dg/esm-logging.html) event source mapping
logs also need provisioned mode; Floci takes the setting without it. Floci does not poll
Kafka, so it writes no such logs.

### AmazonManagedKafkaEventSourceConfig (Amazon MSK only)

An [Amazon MSK](https://docs.aws.amazon.com/lambda/latest/dg/msk-esm-parameters.html) mapping has the ARN
of a cluster, or of a VPC connection, as `EventSourceArn`, one topic in `Topics`, and may have
`SourceAccessConfigurations`. A cluster that does not exist is refused; a VPC connection is not looked up.

- `ConsumerGroupId` is set only on create. A mapping created without one returns its own UUID (AWS's
  parameter table says only "a unique value"), and an update that names another group is rejected.
  AWS says the ID "must be unique among all your Kafka event sources"; Floci does not check that.
- `SchemaRegistryConfig` needs [provisioned mode](#provisionedpollerconfig-sqs-and-kafka-only), so an
  update cannot end that mode and leave a registry. An update replaces the registry as a whole,
  and an empty `SchemaRegistryConfig` removes it. The rules and messages are those of the
  [Lambda guide](https://docs.aws.amazon.com/lambda/latest/dg/services-consume-kafka-events.html):
  a `SchemaRegistryURI` that is an `https` URL or the ARN of an AWS Glue registry, an
  `EventRecordFormat` of `JSON` or `SOURCE`, at least one of `KEY` and `VALUE` in
  `SchemaValidationConfigs`, and no `AccessConfigs` for AWS Glue. Floci never reads from the
  registry, and does not check that the execution role may.

### SelfManagedKafkaEventSourceConfig (self-managed Apache Kafka only)

A mapping with a `SelfManagedEventSource` has the settings above under this name, and a
`ConsumptionMode` that cannot change after the mapping is created. In
[`Queue` mode](https://docs.aws.amazon.com/lambda/latest/dg/polling-kafka-queue.html)
`StartingPosition`, `StartingPositionTimestamp`, `MaximumBatchingWindowInSeconds` and a
`MaximumRetryAttempts` of `-1` are rejected, and `MaximumRetryAttempts` is `0` when none is given.
The responses hold a `ConsumptionMode` only when one was given; it is `Stream` otherwise.

A second mapping of the same function to the same bootstrap servers and topic is refused with a
`ResourceConflictException` (409) that names the first, as
[AWS answers](https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/lambda__secretsmanager/check_self_managed_kafka_esm_duplicate_for_the_same_topic_rejected.py):
`An event source mapping with event source ("<server>"), function ("<function ARN>"), topics ("<topic>") already exists.
Please update or delete the existing mapping with UUID <UUID>`. Floci takes the servers in any order for the same
cluster, counts versions and aliases of the function apart, and does not refuse a mapping when it or the first
one names a `ConsumerGroupId`: the recording has neither case. Two mappings stored by an earlier version stay.

### Queues (Amazon MQ only)

An [Amazon MQ](https://docs.aws.amazon.com/lambda/latest/dg/services-mq-params.html) mapping has the ARN of a
broker that exists as `EventSourceArn`, and may have `SourceAccessConfigurations`.
`Queues` holds the name of exactly one queue, of up to 1,000 characters. It is not required, as AWS's
parameter table says. Two are refused before the function is looked up, with the `ValidationException` that
[AWS answers](https://github.com/aws/aws-emulator-evaluation-suite/blob/main/wire/lambda/rmq-traj-mapping-request-shape-mistakes.json).

### DocumentDBEventSourceConfig (Amazon DocumentDB only)

An [Amazon DocumentDB](https://docs.aws.amazon.com/lambda/latest/dg/with-documentdb.html) mapping has the
ARN of a cluster (`arn:aws:rds:<region>:<account>:cluster:<name>`) as `EventSourceArn`, which Floci
does not look up, and may have `SourceAccessConfigurations`. `DocumentDBEventSourceConfig` holds the
`DatabaseName`, the `CollectionName` and `FullDocument`, `UpdateLookup` or `Default`, the value a
response gives when it was left out. A mapping without a `DatabaseName` is not created: it is rejected with
`Invalid parameters: documentDBEventSourceConfig, databaseName`,
[before the role is checked](https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/lambda/check_docdb_esm_without_database_name_rejected_before_any_access_check.py).
An update replaces the three as a whole, so one without a
`CollectionName` goes back to all collections. AWS's pages do not say how an update treats a
member it leaves out.

### MetricsConfig

`CreateEventSourceMapping` and `UpdateEventSourceMapping` accept a
`MetricsConfig.Metrics` list that may name `EventCount`; any other value is
rejected with `InvalidParameterValueException`. `GetEventSourceMapping` and
`ListEventSourceMappings` return the list when it is set, and an update that
passes an empty list clears it. A CloudFormation `AWS::Lambda::EventSourceMapping`
passes `MetricsConfig` on the same way, and a stack update that drops it clears it.

A mapping that is enabled and names `EventCount` publishes the event count metrics to Floci's
CloudWatch, namespace `AWS/Lambda`, dimension `EventSourceMappingUUID`, unit `Count`. Each minute carries
one sample of each metric, zero when nothing happened, as AWS emits them:

| Metric | Source |
|--------|--------|
| `PolledEventCount`, `FilteredOutEventCount`, `InvokedEventCount`, `FailedInvokeEventCount` | SQS, Kinesis, DynamoDB Streams |
| `DeletedEventCount` | SQS |
| `DroppedEventCount`, `OnFailureDestinationDeliveredEventCount` | Kinesis, DynamoDB Streams |

`FailedInvokeEventCount` counts the events of an invocation that failed, throttled calls excepted, and the
events a `ReportBatchItemFailures` response names. A retried batch counts again, as in AWS. A disabled mapping
publishes nothing, and so does one that has not named `EventCount`.
`FLOCI_SERVICES_LAMBDA_CLOUDWATCH_METRICS_ENABLED=false` switches the publisher off. The published
resource also appears under `AWS::Lambda::EventSourceMapping` for CloudWatch OTel enrichment.

!!! note "Limits"
    Only the SQS, Kinesis and DynamoDB Streams pollers are counted: a mapping on another source publishes
    nothing. `CommittedEventCount`, the `ErrorCount` and `KafkaMetrics` groups and provisioned pollers are not
    published. On a stream mapping with `ParallelizationFactor` above 1, polled, filtered, dropped and
    delivered events are counted once per round, not once per shard poll.

### ParallelizationFactor (Kinesis and DynamoDB Streams only)

`CreateEventSourceMapping` and `UpdateEventSourceMapping` accept a
`ParallelizationFactor` integer between 1 and 10 on Kinesis and DynamoDB
Streams event sources. `GetEventSourceMapping`, `ListEventSourceMappings`
and the create, update and delete responses return it on every stream
mapping, `1` when none was set, as AWS does. SQS mappings omit it.

```bash
aws lambda create-event-source-mapping \
  --function-name my-function \
  --event-source-arn $STREAM_ARN \
  --starting-position LATEST \
  --parallelization-factor 4 \
  --endpoint-url $AWS_ENDPOINT_URL
```

Values outside 1 to 10 are rejected with `InvalidParameterValueException`,
and so is `ParallelizationFactor` on any other event source.

With a factor above 1, Floci delivers up to that many batches of a shard at
once, as AWS does for
[Kinesis](https://docs.aws.amazon.com/lambda/latest/dg/with-kinesis.html) and
[DynamoDB Streams](https://docs.aws.amazon.com/lambda/latest/dg/with-ddb.html).
Records that share a partition key go to the same batch, and a later one waits
until the earlier ones are done, so each key stays in order. For DynamoDB
Streams that is the partition key of the table, without the sort key.

- Every poll starts the batches of a shard together, and the shard is polled
  again when all of them have ended.
- A failed batch is retried, split or discarded by itself, under the rules
  above. It keeps its place among the parallel batches while it waits, and the
  records of its partition keys wait with it. The other batches go on, up to
  10,000 records past the checkpoint.
- The checkpoint moves past a batch only when every record before it is done.
  What is done beyond the checkpoint is kept in memory, so those records can be
  delivered a second time after a restart of Floci or after the mapping was
  disabled.
- With `1`, the default, a shard has one batch at a time.
- A mapping with a tumbling window delivers one batch of a shard at a time,
  whatever its factor.

### TumblingWindowInSeconds (Kinesis and DynamoDB Streams only)

`CreateEventSourceMapping` and `UpdateEventSourceMapping` accept a
`TumblingWindowInSeconds` integer between 0 and 900 on Kinesis and DynamoDB
Streams event sources, and `0` switches the windows off. The responses return it
once it was set. Other values, and the setting on any other event source, are
rejected with `InvalidParameterValueException`.

```bash
aws lambda create-event-source-mapping \
  --function-name my-function \
  --event-source-arn $STREAM_ARN \
  --starting-position TRIM_HORIZON \
  --tumbling-window-in-seconds 120 \
  --endpoint-url $AWS_ENDPOINT_URL
```

The function then keeps a state for each shard and window, as the developer
guide describes for
[Kinesis](https://docs.aws.amazon.com/lambda/latest/dg/services-kinesis-windows.html)
and [DynamoDB Streams](https://docs.aws.amazon.com/lambda/latest/dg/services-ddb-windows.html):

- A record belongs to the window its arrival time (Kinesis) or creation time
  (DynamoDB Streams) is in. Windows start at multiples of their length since the
  Unix epoch, and a batch never has records of two windows.
- The event has `window` (`start` and `end`), `state`, `shardId`,
  `eventSourceARN`, `isFinalInvokeForWindow` and `isWindowTerminatedEarly`
  beside its `Records`. `state` is `{}` in the first invocation of a window and
  what the previous invocation returned after that.
- The response needs a `state` object. Without one the invocation has failed, and
  the batch is retried under the rules above with the state it had before. With
  `ReportBatchItemFailures`, a partial batch response keeps the state it returns.
  A discarded batch leaves the state as it was.
- When the window is over, the function gets its state in a final invocation with
  `isFinalInvokeForWindow` true and no records, and the state is dropped. Nothing
  has to be returned from it. If it fails, the shard waits and the invocation is
  retried with the usual backoff until it succeeds.
- A state of more than 1 MB ends the window at once, with
  `isWindowTerminatedEarly` true in the final invocation. Later records of the
  same period start again with an empty state.

A window is over when the next record of the shard belongs to a later one, when
the shard has ended, or when its time has passed and the shard has no more
records. For the last case AWS waits up to 2 minutes. Floci waits for one
`FLOCI_SERVICES_LAMBDA_POLL_INTERVAL_MS`, since a record can be read as soon as it
is written.

The state is stored with the shard's checkpoint, so a Kinesis window goes on after
a restart of Floci with persistent storage. A DynamoDB Streams window starts over
when its stream does.

!!! note "Not described by AWS"
    AWS does not say what happens in the following cases, so this is Floci's
    choice. A final invocation that fails uses up `MaximumRetryAttempts` when that
    is set: the state is then dropped without an `OnFailure` record, and the shard
    goes on. A window of which no batch succeeded has no final invocation.
    Changing the length of the windows drops the state of the current one.

### FilterCriteria

`CreateEventSourceMapping` and `UpdateEventSourceMapping` accept a
`FilterCriteria` with up to 5 `Filters`, each carrying an event-pattern
`Pattern`, using the same EventBridge pattern syntax as EventBridge Pipes.
`GetEventSourceMapping` and `ListEventSourceMappings` echo it back when set and
omit the field entirely when unset, except for a mapping
[with a key](#kmskeyarn-encrypted-filter-criteria). Filters are **enforced** in the Kinesis,
DynamoDB Streams, and SQS pollers: only matching records are delivered to the
function.

```bash
aws lambda create-event-source-mapping \
  --function-name my-function \
  --event-source-arn $QUEUE_ARN \
  --filter-criteria '{"Filters":[{"Pattern":"{\"body\":{\"type\":[\"order\"]}}"}]}' \
  --endpoint-url $AWS_ENDPOINT_URL
```

A pattern addresses each record the way its source presents it, matching AWS:

| Source | Filter key | Notes |
|--------|-----------|-------|
| SQS | `body` (+ `messageAttributes`, etc.) | A JSON body is matched structurally; a non-JSON body cannot satisfy an object pattern and is dropped. Other top-level record fields (e.g. `messageId`, `messageAttributes`) are also addressable. |
| DynamoDB Streams | `dynamodb` (+ `eventName`, etc.) | Matches the AttributeValue-wrapped image directly. Numeric operators do not apply (AttributeValue numbers are JSON strings), matching AWS. |
| Kinesis | `data` (+ `partitionKey`) | `data` is matched against the **base64-decoded** payload (the delivered event still carries `data` base64-encoded); `partitionKey` is the supported metadata key. |

Non-matching records are consumed, not retried: Kinesis and DynamoDB Streams
advance the shard iterator past them (a fully filtered batch still advances the
checkpoint, so a shard never stalls), and SQS deletes filtered-out messages from
the queue.

Validation mirrors AWS and runs before the mapping is stored: each `Pattern`
must be a JSON object whose field values are non-empty match arrays or nested
objects, at most 5 `Filters`, and each `Pattern` at most 4096 characters:
violations are rejected with `InvalidParameterValueException`. A `FilterCriteria`
of `{}` or with an empty `Filters` array clears any existing filters.

!!! note "Supported operators"
    Filtering reuses Floci's shared EventBridge matcher (the same one EventBridge
    Pipes and EventBridge V2 use). It supports exact match on a string, number,
    boolean or `null`, plus `prefix`, `suffix`, `equals-ignore-case`, `exists`,
    `anything-but` (a string, a non-empty array of strings and numbers, or a nested
    `prefix`), `numeric` comparison/value pairs using `=`, `>`, `>=`, `<`, `<=`,
    and `$or`. Patterns using only these behave as on AWS. As on AWS, `[null]`
    matches a field whose value is `null`, not a missing one (use
    `[{"exists": false}]` for that), `anything-but` does not match a missing
    field, and a record field that is an array matches when any element does.

    A pattern is validated at `CreateEventSourceMapping` and
    `UpdateEventSourceMapping` and rejected with `InvalidParameterValueException`
    when the matcher could not satisfy it: an unknown operator, an operator AWS
    documents that Floci does not implement (`cidr`, `wildcard`), more than one
    operator in a single match element, a wrong operand type,
    or a malformed `numeric` sequence such as an odd-length array or a
    non-numeric value. This is stricter than AWS, which accepts several of these.
    The trade is deliberate: the pollers checkpoint past (Kinesis, DynamoDB) or
    delete (SQS) any record a pattern fails to match, so a pattern that cannot
    match destroys records rather than being inert, and create time is the last
    point at which the caller can still act on it.

!!! warning "SAM event sources"
    CloudFormation `AWS::Lambda::EventSourceMapping` resources forward
    `FilterCriteria`, `MaximumBatchingWindowInSeconds`, `TumblingWindowInSeconds`,
    `ScalingConfig`, `ProvisionedPollerConfig`, `LoggingConfig`, `MetricsConfig`, `KmsKeyArn`,
    `AmazonManagedKafkaEventSourceConfig`, `SelfManagedKafkaEventSourceConfig`,
    `DocumentDBEventSourceConfig`, `Queues` and `DestinationConfig`, so a stack-created mapping behaves as one created through the Lambda API. SAM `SQS`, `Kinesis` and `DynamoDB` function events
    forward only the queue or stream, `BatchSize` and `Enabled`, so any other
    event property, `FilterCriteria` included, is dropped.

A CloudFormation `AWS::Lambda::EventSourceMapping` also applies its `Tags` on create and
reconciles them on update, removing a key the template dropped.

### KMSKeyArn (encrypted filter criteria)

A mapping may name a customer managed key for its `FilterCriteria` with `KMSKeyArn`, and an
update with an empty `KMSKeyArn` goes back to none. With [IAM enforcement](iam.md) on, Floci
checks the KMS requests Lambda makes for the criteria as the signer of the request, against the
caller's policies and the key's policy, with `kms:ViaService` set to
`lambda.<region>.<dns suffix>`, `aws:CalledVia` set to `lambda.amazonaws.com` and the encryption
context `aws:lambda:FunctionArn` and `aws:lambda:EventSourceArn`, the second left out for a
self-managed Kafka cluster. They are those of the Lambda guide's
[encryption of filter criteria](https://docs.aws.amazon.com/lambda/latest/dg/invocation-eventfiltering.html#filter-criteria-encryption)
and [monitoring your encryption keys](https://docs.aws.amazon.com/lambda/latest/dg/security-encryption-at-rest.html),
and are generated into `iam-authorized-actions.json` (`forwarded.lambda`).

| Operation | Permissions on the key |
|-----------|------------------------|
| `CreateEventSourceMapping` with a key | `kms:DescribeKey` and `kms:GenerateDataKey` |
| `UpdateEventSourceMapping` that names a key, or gives criteria to a mapping with one | `kms:DescribeKey` and `kms:GenerateDataKey` |
| `UpdateEventSourceMapping` that keeps the criteria but takes the key away, changes it or changes the function | `kms:Decrypt` on the old key as well |
| Any of them but `ListEventSourceMappings`, to see the criteria in the response | `kms:Decrypt` |

- A caller without `kms:Decrypt` gets the mapping without `FilterCriteria` and with a
  `FilterCriteriaError` holding an `ErrorCode` and a `Message`.
- `ListEventSourceMappings` gives `FilterCriteria` as `null` for a mapping with a key, whoever asks.
- A refused create or update is an `AccessDeniedException` with status 403 in KMS's wording and
  changes nothing. A key that is disabled, pending deletion or not a symmetric encryption key,
  and with IAM enforcement on one KMS does not hold, is an `InvalidParameterValueException`.
  AWS's pages do not give these errors, nor the one for a change that takes the criteria out of
  a key, so the codes and wording are Floci's own.
- A key given by an alias ARN is recorded as the key the alias names at that moment.
- A CloudFormation stack asks as the role it runs as, and a Step Functions
  `updateEventSourceMapping` task as the state machine's role.

!!! note "Not emulated"
    AWS also needs `kms:Decrypt` for Lambda's service principal in the key policy to filter
    records. Floci's pollers do not ask the key, so a mapping goes on filtering without that
    statement or with a key that is disabled later. The encryption context of a real request also
    carries an `aws-crypto-public-key` pair, which Floci leaves out.

## Supported Runtimes

Floci runs every runtime in Lambda's [supported runtimes](https://docs.aws.amazon.com/lambda/latest/dg/lambda-runtimes.html) table, each in its AWS Lambda base image from `public.ecr.aws/lambda`. Of the deprecated runtimes, it runs `nodejs20.x`, `nodejs18.x`, `nodejs16.x`, `python3.10`, `python3.9`, `java8`, `ruby3.2`, `dotnet9`, `dotnet8`, `dotnet6`, `go1.x`, `provided.al2` and `provided`. A function with any other runtime fails to start on invoke.

With the Docker and Kubernetes executors, ZIP-based `provided.*` runtimes execute the package's
`/var/task/bootstrap`, falling back to `/opt/bootstrap` only when the package has
no bootstrap. The supplied executable stays in place, so scripts that locate
companion files relative to their own path continue to work. The Kubernetes init
container restores executable permission on package and layer bootstrap files
after extraction and installs the shared delegate in `/var/runtime`. Managed
runtimes keep their image-provided `/var/runtime` unchanged.

By default, Floci builds each runtime image reference from `floci.services.lambda.ecr-base-uri`
and the runtime tag. With the default `public.ecr.aws` registry the reference also carries the
multi-arch digest of that tag (`public.ecr.aws/lambda/python:3.12@sha256:...`), so a moved tag
cannot change the image a function runs in. `java8` and `go1.x` are published for amd64 only.
A different `ecr-base-uri` (a mirror) gets the tag alone, because a mirror may hold a re-pushed copy with another digest.
To pin one runtime to a full image reference, set
`floci.services.lambda.runtime-images` in the Floci configuration:

```yaml
floci:
  services:
    lambda:
      runtime-images:
        "python3.12": "public.ecr.aws/lambda/python:3.12@sha256:<digest>"
```

Replace `<digest>` with the image's full SHA-256 digest. The override applies to
zip-based functions using that runtime; other runtimes retain their default images.
Custom image URI passthrough and image-package functions are unaffected.

For Docker functions that share a runtime but use different CPU architectures,
add platform-specific keys such as `"java17.linux.amd64"` and
`"java17.linux.arm64"`, each pointing to its platform manifest digest.
The Docker launcher's effective platform selects that entry before the
runtime-wide fallback. Enable `floci.services.lambda.honour-architectures` to
use the function's architecture; an explicit Docker `--platform` takes precedence.
The code-copy helper uses the same platform. With no selected Docker platform,
or for the Kubernetes launcher, the runtime-wide entry and default resolution
remain in effect.

Environment variables use the quoted map-key form, for example
`FLOCI_SERVICES_LAMBDA_RUNTIME_IMAGES__JAVA17_LINUX_ARM64__`.

### Provisioned concurrency recovery

Terminal runtime failures, failed leases, alias updates and completed teardown wake
the serial capacity reconciler. A ten-second repair sweep covers unobserved changes.
Replacement environments still finish actual initialization and obey account and
function capacity limits before becoming available.

### Container readiness

The readiness command runs inside each new Lambda container, including provisioned concurrency.
Use it when a local network controller must finish configuring that namespace before invocation.
The executable must exist in the runtime image. It is disabled by default and does not modify
function code or AWS API responses. `/_floci/health` advertises
`features.lambda_container_readiness: 1` so controllers can reject images without this support.
When Lambda identity verification is enabled, Floci binds the running identity before
the probe so initialization retains authenticated access while invocation waits.
