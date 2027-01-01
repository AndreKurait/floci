# EventBridge

**Protocol:** JSON 1.1 (`X-Amz-Target: AmazonEventBridge.*`)
**Endpoint:** `POST http://localhost:4566/`

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `CreateEventBus` | Create a custom event bus, with its description, KMS key, dead-letter config and log config |
| `DeleteEventBus` | Delete an event bus |
| `DescribeEventBus` | Get event bus details |
| `UpdateEventBus` | Update event bus description, KMS key, dead-letter config, or log config |
| `ListEventBuses` | List event buses in name order, paged by `Limit` (1 to 100, default 100) and `NextToken` |
| `PutRule` | Create or update a rule with a schedule or event pattern |
| `DeleteRule` | Delete a rule |
| `DescribeRule` | Get rule details |
| `ListRules` | List rules, paged by `Limit` (1 to 100, default 100) and `NextToken` |
| `EnableRule` | Enable a disabled rule |
| `DisableRule` | Disable a rule |
| `PutTargets` | Add targets to a rule |
| `RemoveTargets` | Remove targets from a rule |
| `ListTargetsByRule` | List a rule's targets in `Id` order, paged by `Limit` (1 to 100, default 100) and `NextToken` |
| `ListRuleNamesByTarget` | Find rule names whose targets contain an exact ARN, with bus selection and pagination |
| `PutEvents` | Publish custom events to an event bus |
| `TestEventPattern` | Test whether a sample event matches a given pattern (no targets fired) |
| `ListTagsForResource` | On an archive ARN, existing or not, answers 400 `UnknownOperationException` "Operation is disabled in this region.", as AWS does |
| `TagResource` | On an archive ARN, existing or not, answers 400 `UnknownOperationException` "Operation is disabled in this region.", as AWS does |
| `UntagResource` | On an archive ARN, existing or not, answers 400 `UnknownOperationException` "Operation is disabled in this region.", as AWS does |
| `PutPermission` | - |
| `RemovePermission` | - |
| `CreateArchive` | A non-empty `Tags` list answers 400 `UnknownOperationException` "Operation is disabled in this region." and creates nothing; an empty list is accepted; `KmsKeyIdentifier` (up to 2048 characters of `a-zA-Z0-9_-/:`) is [checked](#kms-keys), stored and returned by `DescribeArchive`, and the archived events are not encrypted with it |
| `DescribeArchive` | Returns the `KmsKeyIdentifier` the archive was given, when it has one |
| `UpdateArchive` | A `KmsKeyIdentifier` replaces the stored one and an empty one removes it; an omitted one is left as it is |
| `DeleteArchive` | - |
| `ListArchives` | List archives in name order, paged by `Limit` (1 to 100, default 100) and `NextToken` |
| `CreateConnection` | Create a connection for API destinations (credential values are stored but never returned) |
| `DescribeConnection` | Get connection details with credential values stripped |
| `UpdateConnection` | Update connection description, auth type, or auth parameters |
| `DeleteConnection` | Delete a connection |
| `ListConnections` | List connections, optionally filtered by name prefix or state |
| `CreateApiDestination` | Create an HTTP or HTTPS API destination for EventBridge targets |
| `DescribeApiDestination` | Get API destination details including endpoint, HTTP method, and rate limit |
| `UpdateApiDestination` | Update API destination endpoint, HTTP method, connection, or rate limit |
| `DeleteApiDestination` | Delete an API destination |
| `ListApiDestinations` | List API destinations, optionally filtered by name prefix or connection ARN |
| `StartReplay` | - |
| `DescribeReplay` | - |
| `CancelReplay` | - |
| `ListReplays` | List replays in name order, paged by `Limit` (1 to 100, default 100) and `NextToken` |
<!-- floci:actions:end -->

Every request is held to the constraints of EventBridge's API model: required members, lengths, ranges, patterns and
enums. A request that breaks them changes nothing and is answered with a `ValidationException` that names each of them,
such as "1 validation error detected: Value 'WARN' at 'logConfig.level' failed to satisfy constraint: Member must
satisfy enum value set: [TRACE, ERROR, INFO, OFF]". A value of another JSON type than its member has is a
`SerializationException` in the words other services answer with, as EventBridge's own were not measured. A rule, a
target, an archive or a replay that an earlier version of Floci stored under a name outside the model is still
described, changed and deleted by that name. Only a target stored under such an `Id` cannot be put again: remove it
and put it under a new one.

With IAM enforcement on, `PutEvents` answers an entry whose `Source` starts with `aws.` with
`NotAuthorizedForSourceException` and publishes the others, as AWS always does. With it off, such an entry is published,
so a test can send a service's event itself.

`UpdateEventBus` with an empty `DeadLetterConfig.Arn` takes the event bus's dead-letter queue away.

`ListRules`, `ListConnections`, `ListArchives` and `ListReplays` return `InvalidToken` for a `NextToken` they did not
give out.

`ListRules` for an `EventBusName`, given by name or ARN, that names no event bus answers
`ResourceNotFoundException` (`Event bus <name> does not exist.`), as `ListRuleNamesByTarget` does.
Omitting `EventBusName` lists the default bus.

## Event Buses by ARN, in Another Account or Region

A name is an event bus of the caller's account and Region. An ARN is the bus it names: the request acts in the ARN's
account and Region, and the caller's own bus of the same name is not touched. The
[EventBridge User Guide](https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-event-bus-perms.html) says the
operations that take a bus's name "also accept the event bus ARN. Use these parameters to reference cross-account or
cross-Region event buses through the APIs."

| Operation | Another account's bus |
|-----------|-----------------------|
| `PutEvents`, `PutRule`, `PutTargets`, `DeleteRule`, `RemoveTargets`, `DisableRule`, `EnableRule`, `DescribeRule`, `ListTargetsByRule`, `DescribeEventBus` | Acts on that bus when its resource policy and the caller's identity policies both allow it |
| `ListRules`, `ListRuleNamesByTarget` | `AccessDeniedException` |
| `CreateEventBus`, `UpdateEventBus`, `DeleteEventBus`, `PutPermission`, `RemovePermission` | The API takes a name alone, so the ARN is a `ValidationException` |

- The guide's page on
  [managing event bus permissions](https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-event-bus-permissions-manage.html)
  has a policy that lets another account manage the rules it created, with these rule operations and the condition key
  `events:creatorAccount`. A rule operation is checked on the rule's ARN, `rule/<bus>/<rule>` in the bus's account, and
  the bus's policy decides it.
- The [Service Authorization Reference](https://docs.aws.amazon.com/service-authorization/latest/reference/list_amazoneventbridge.html)
  gives `ListRules` and `ListRuleNamesByTarget` no resource type, so no bus policy can allow them. Floci refuses them
  for another account's bus, with IAM enforcement off too.
- A rule another account puts belongs to the bus's account. `DescribeRule` answers the account that created it as
  `CreatedBy`, and the event another account puts carries that account as `account`.
- With IAM enforcement off, no policy is asked and the request acts on the bus its ARN names.
- An ARN of another partition is a bus that does not exist.
- `TagResource`, `UntagResource` and `ListTagsForResource` take a resource's ARN and not a bus: a rule or a bus of
  another account or Region answers `ResourceNotFoundException`, where the guide's policy names them too.
- An `AWS::Events::Rule` in a CloudFormation template whose `EventBusName` is the ARN of a bus of another account or
  Region fails.

`StartReplay` takes the caller's own archive and, as `Destination.Arn`, the event bus the archive was made on: "You can
replay events only to the event bus specified to create the archive"
([API reference](https://docs.aws.amazon.com/eventbridge/latest/APIReference/API_ReplayDestination.html)). Any other is
a `ValidationException`. `Destination.FilterArns` names the rules of that bus the events go to; a rule elsewhere, or one
a service manages, is refused, and without `FilterArns` the events go to every rule. A replayed event has the
`resources` of the event it comes from and the name of its replay as `replay-name`, and [no archive takes it up
again](https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-archive.html#eb-archive-managed-rule).

## Find rules by target

`ListRuleNamesByTarget` returns each matching rule name once when a target has the
exact supplied `TargetArn`. Select an event bus by name or ARN; omitting
`EventBusName` selects the default bus. The bus belongs to the caller's account and
partition. A target ARN is a filter and can name a resource in another account or Region.

`Limit` accepts 1 to 100 names and defaults to 100. Keep every other request
argument unchanged when sending a returned `NextToken`. Floci sorts matching
names lexically before pagination and binds its cursor to the caller scope and
request arguments; AWS does not specify that ordering. Tokens have no timed
expiry in Floci. Empty or overlong tokens fail validation, and invalid cursors
return `InvalidToken`. An empty or final page has no `NextToken`.

With IAM enforcement enabled, grant `events:ListRuleNamesByTarget` on `*`.
This action has no resource type or resource-tag condition entitlement; a grant
on an event bus ARN alone does not allow it. Existing global IAM conditions,
permission boundaries and explicit denies still apply.

The lookup reads existing bus, rule and target stores without writing rows or
creating the logical default bus. Unprefixed legacy records are read in place
only for the configured default account. Rules are checked against their stored
key, bus, account and ARN. Explicit account records take precedence. Persisted legacy rule names
remain discoverable even if they no longer pass creation-time validation. The lookup does not provide
an atomic snapshot across concurrent rule and target updates.

## Managed rules

A rule that another service manages, such as the rule of an EventBridge V2 AWS service event source, answers
`ManagedBy` in `DescribeRule` and `ListRules`.
`PutRule`, `PutTargets`, `EnableRule` and `DisableRule` on it fail with `ManagedRuleException`.
So do `TagResource` and `UntagResource`. `DeleteRule` and `RemoveTargets` fail with it unless the request sets
`Force` to `true`. A rule with targets still cannot be deleted. `ListTagsForResource` answers no tags.

## Event patterns

`PutRule`, `CreateArchive`, `UpdateArchive` and `TestEventPattern` refuse a pattern EventBridge refuses with
`InvalidEventPatternException`, and name the reason and its place in the pattern as EventBridge does. The grammar is
that of AWS's open source [event-ruler](https://github.com/aws/event-ruler). Among what is refused: a value outside a
list, an empty list or object, an unknown comparison, one with an operand of the wrong type, two comparisons in one
object, consecutive `*` in a `wildcard`, a number a double does not hold exactly, an `$or` with fewer than two branches or with
[more than 1,000 rule combinations](https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-create-pattern-operators.html#eb-filtering-complex-example-or),
and a rule's pattern of more than 2,048 characters. `PutRule` alone takes an `$or` that joins no branches, such as
`{"$or":["a"]}`, as a field of that name. A rule or an archive stored by an earlier version keeps its pattern.

`TestEventPattern` answers `ValidationException` for an event without `id`, `detail-type`, `source`, `account`, `time`
or `region`, or with a `time` that is not a timestamp.

### Numeric comparisons

`TestEventPattern` and `PutEvents` rule routing support `numeric` comparisons on
JSON number fields using `=`, `>`, `>=`, `<`, and `<=`. Both bounds of a range
must match. For example,
`{"detail":{"severity":[{"numeric":[">=",7,"<",9]}]}}` matches severity `7` or `8`,
but excludes `6`, `9`, the string `"7"`, and missing or null values.

For array-valued fields, a numeric filter matches when at least one number in the
array satisfies all comparisons. The range above matches `[3,8]` but excludes
`[3,9]`; separate elements cannot satisfy separate bounds of the same range.

`PutRule` and `TestEventPattern` reject malformed numeric filters with
`InvalidEventPatternException` (HTTP 400), independently of the supplied event.
The comparison array must contain either one operator/number pair or a lower bound
(`>` or `>=`) followed by an upper bound (`<` or `<=`). Equality (`=`) must stand
alone. Range endpoints must be strictly increasing, even when both bounds are
inclusive. Repeated bounds, reversed bounds, and extra comparisons are rejected.
Nested patterns and every `$or` branch are validated before a rule is saved;
rejected updates preserve the existing rule.

See [AWS numeric matching](https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-create-pattern-operators.html#filtering-numeric-matching).

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_EVENTBRIDGE_ENABLED` | `true` | Enable or disable the service |
| `FLOCI_SERVICES_EVENTBRIDGE_CLOUDWATCH_METRICS_ENABLED` | `true` | Publish the `AWS/Events` metrics of rules to CloudWatch once a minute, see [CloudWatch metrics](#cloudwatch-metrics) |

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

# Create a custom event bus
aws events create-event-bus \
  --name my-bus \
  --endpoint-url $AWS_ENDPOINT_URL

# Create a rule matching a pattern
aws events put-rule \
  --name order-placed-rule \
  --event-bus-name my-bus \
  --event-pattern '{"source":["com.myapp"],"detail-type":["OrderPlaced"]}' \
  --state ENABLED \
  --endpoint-url $AWS_ENDPOINT_URL

# Add a Lambda target
aws events put-targets \
  --rule order-placed-rule \
  --event-bus-name my-bus \
  --targets '[{
    "Id": "process-order",
    "Arn": "arn:aws:lambda:us-east-1:000000000000:function:process-order"
  }]' \
  --endpoint-url $AWS_ENDPOINT_URL

# Publish an event
aws events put-events \
  --entries '[{
    "Source": "com.myapp",
    "DetailType": "OrderPlaced",
    "Detail": "{\"orderId\":\"123\",\"amount\":99.99}",
    "EventBusName": "my-bus"
  }]' \
  --endpoint-url $AWS_ENDPOINT_URL
```

## Target Settings

`PutTargets` defaults omitted ECS `TaskCount` to `1`, and `EnableECSManagedTags` and
`EnableExecuteCommand` to `false`. Explicit values are preserved. When the rule fires, the
target's `Group`, `Tags`, `PropagateTags`, `EnableECSManagedTags`, `EnableExecuteCommand`,
`PlatformVersion`, `ReferenceId` and `CapacityProviderStrategy` go to `RunTask` with the task
definition, the count, the launch type and the network configuration; `PlacementConstraints` and
`PlacementStrategy` are stored only. A target with both `LaunchType` and `CapacityProviderStrategy` is
stored, but `RunTask` refuses the pair, so the rule launches no task: leave the launch type out. A task count below
one, an ECS tag key over 128 or value over 256 characters, or a malformed target `RoleArn` or `DeadLetterConfig.Arn` returns a
`ValidationException` before any targets in the request are stored. An ECS `CapacityProviderStrategy`
or `Tags` that is not a list is refused with a `SerializationException`, whose wording was not measured on AWS.
Role ARNs must identify an IAM role with a non-empty name; dead-letter ARNs must
identify an SQS queue with a region. Both require a published AWS partition and a
12-digit account ID. Queue names are limited to 80 characters. These checks do not
verify resource existence or permissions.

A target takes one of `Input`, `InputPath` and `InputTransformer`; `PutTargets` refuses a target with more, and an
`Input` that is not JSON: text needs its quotes, `"order placed"`.
`InputPath` gives the JSON at its path, so a string keeps its quotes: `"alice"`.
`PutTargets` also refuses an `Arn` of more than 1,600 characters, an `Input` of more than 8,192, an `InputPath` of more
than 256 and a `MessageGroupId` of more than 100.
It refuses, with nothing of the request stored:

- two targets under one `Id`, and an `Arn` that is no ARN
- an ECS target that is not a cluster, and one of another account (`AccessDeniedException`)
- `EcsParameters`, `HttpParameters` and `KinesisParameters` on a target other than an ECS cluster, an API Gateway API or
  API destination, and a Kinesis stream
- an ECS cluster without `EcsParameters`, with a `TaskCount` over 10, or with a `TaskDefinitionArn` that is not the ARN
  of a task definition in the cluster's Region
- the launch type `FARGATE` without a `NetworkConfiguration`, `EC2` with a `PlatformVersion` or a public IP address, and
  fewer than 1 or more than 16 subnets
- an Amazon SNS FIFO topic as the target, and an Amazon SQS FIFO queue as its dead-letter queue
- a Batch `ArrayProperties.Size` outside 2 to 10,000 or `RetryStrategy.Attempts` outside 1 to 10
- a Redshift target with both `Sql` and `Sqls`, or both `DbUser` and `SecretManagerArn`

A target of another kind than these that EventBridge would refuse is stored and fails when the rule fires.

## Input Transformers

Floci fills the variables of an `InputTemplate` as EventBridge does. A variable used as a JSON value is written as JSON,
a string with its quotes. Inside a quoted string it is written as text:

- In a JSON template a string is escaped, and an object or array is put in as it is, quotes included.
- In a text template, one quoted string or several on lines of their own, a string is not escaped, and an object or
  array loses its quotes: `[{id:o1,v:1}]`. The two variables that hold the event keep theirs.
- When the result is not JSON, as with an object inside a string of a JSON template, no target gets it. It is not
  retried, and the dead letter holds it with the `ERROR_CODE` `INVALID_JSON`.

`PutTargets` refuses a transformer with a `ValidationException` and the message EventBridge gives:

- when the template is not JSON with each variable read as `null`, so text needs its quotes: `"order <id>"`;
- when the template has a variable that is not in `InputPathsMap` and is not one of the variables below;
- when it has more than 100 paths, a name other than 1 to 256 letters, digits, `_` and `-`, a path of more than 256
  characters, or a template that is missing, empty or longer than 8,192 characters;
- when a path does not start with `$`, or has something else in brackets than an index or `*`.

Of the variables:

- A path the event does not have gives an empty string: `""` as a value, nothing inside a string.
- `[*]` in a path gives the array of what each element has at the rest of the path: `$.detail.items[*].id` is the list of
  ids. An element without that member is left out, and a second `[*]` gives one flat list; both are Floci's choice.
- `<aws.events.rule-arn>`, `<aws.events.rule-name>`, `<aws.events.event.ingestion-time>`, `<aws.events.event>` (the event
  without `detail`) and `<aws.events.event.json>` (the whole event) need no path. The ingestion time is when the rule's
  bus received the event, also in a retry; Floci gives it in seconds.
- A JSON `null` stays `null` as a value, and is the text `null` inside a string.

## Default Event Bus

EventBridge includes a default event bus (`default`) that accepts events from AWS services. Custom buses are for your own application events.

Secrets Manager `PutSecretValue` and `UpdateSecret` calls publish `AWS API Call via CloudTrail`
events here when a logging CloudTrail trail selects management writes. See
[secret write events](secrets-manager.md#secret-write-events) for the required trail configuration
and a pattern matching `detail.responseElements.arn`.

```bash
# List rules on the default bus
aws events list-rules --endpoint-url $AWS_ENDPOINT_URL

# Send to default bus
aws events put-events \
  --entries '[{"Source":"myapp","DetailType":"test","Detail":"{}"}]' \
  --endpoint-url $AWS_ENDPOINT_URL
```

## Partner Event Buses

`CreateEventBus` with `EventSourceName` creates a partner event bus. As in AWS, the bus takes the
source's name, so `Name` must equal `EventSourceName`, and the name must match
`aws.partner/<partner>/<source>`. Floci does not model partner event sources, so any well-formed
source name is accepted without one being created or activated first. Once created, the bus works
like a custom bus: rules, targets, tags and `PutEvents` address it by name or ARN. A rule name
can't contain a slash on any bus: `PutRule` rejects a name outside `[\.\-_A-Za-z0-9]+` or longer
than 64 characters with `ValidationException`, as AWS does. It rejects a `ScheduleExpression` longer than
256 characters, a `Description` longer than 512 and a `RoleArn` that is
empty or longer than 1,600 in the same way, and an existing rule stays as it was.

Two calls differ from a custom bus. `PutPermission` and `RemovePermission` reject a partner bus
with `ValidationException`, since the API types their `EventBusName` as a non-partner bus name.
`PutEvents` to a partner bus is accepted and fans out to its rules, where AWS reserves that bus for
the partner's own events; this lets a test publish an event a partner would send.

When upgrading, a rule persisted by an earlier Floci version under a name `PutRule` now rejects,
such as one with a slash or a space or longer than 64 characters, is still reachable by its exact
name on its own bus, and it keeps `DeleteEventBus` from deleting that bus. One with a slash in its
name is also no longer listed by `ListRules` or matched by `PutEvents`. On a custom bus it can still
be tagged by its ARN, but on the default bus it cannot: an ARN such as `rule/team/rule-1` reads as
rule `rule-1` on bus `team`, so that rule is reachable by its exact name for the rule and target
operations only. On a custom bus named `aws.partner`, a rule such as `example.com/orders/r1` shares
its storage key and ARN with rule `r1` on partner bus `aws.partner/example.com/orders`. That partner
bus does not list, match or manage the legacy rule, and `PutRule` of `r1` on it fails with
`ValidationException` until the legacy rule is deleted. A CloudFormation stack holding any of these legacy rules can still be deleted, but
an `UpdateStack` that touches the rule fails, since `PutRule` rejects its name. Remove its targets,
delete it and recreate it under a valid name. `DescribeRule`, `DeleteRule`, `EnableRule`,
`DisableRule`, `PutTargets`, `RemoveTargets` and `ListTargetsByRule` otherwise reject an invalid
rule name as `PutRule` does.

```bash
aws events create-event-bus \
  --name aws.partner/example.com/123/orders \
  --event-source-name aws.partner/example.com/123/orders \
  --endpoint-url $AWS_ENDPOINT_URL
```

## Event Bus Targets

A rule can target another event bus by ARN: the event is republished there, and that bus's own rules evaluate it and fan out normally. `Source`, `DetailType`, `Resources` and the originating `account`/`region` carry over, and each hop gets a new event id. With IAM enforcement on, the target needs a role
whose policies allow `events:PutEvents` on the bus, and another account's bus has to allow it in its policy too (see
[Target Roles](#target-roles)).

An event that came from another account is not sent on to a third one: "If a receiver account sets up a rule that sends
events received from a sender account on to a third account, these events are not sent to the third account"
([EventBridge User Guide](https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-cross-account.html)). Floci logs
the drop as a `WARN`. A `PutTargets` request of another account than the bus's may name an event bus or a resource of
the bus's account. Another target in a different account is a `ValidationException`, since
[the guide](https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-service-cross-account.html) says that "calling
PutTarget from a different account than the event bus, even if supplying an execution role from the calling account, is
not supported" for it. The guide gives no error for this, so its code and message are Floci's.

```bash
aws events put-targets \
  --rule order-placed-rule \
  --event-bus-name my-bus \
  --targets '[{
    "Id": "forward-to-domain-bus",
    "Arn": "arn:aws:events:us-east-1:000000000000:event-bus/domain-bus"
  }]' \
  --endpoint-url $AWS_ENDPOINT_URL
```

## Step Functions Targets

A matching rule can start a Step Functions state machine, by its ARN or by the ARN of one of its versions or
aliases. The target supports the full event as the default input, plus `Input`, `InputPath`, and
`InputTransformer`. Floci resolves the state machine from the account and region in its ARN.

With IAM enforcement on, the target needs a role allowed `states:StartExecution` on the state machine's own ARN
(see [Target Roles](#target-roles)). A version number or alias name is the condition key
`states:StateMachineQualifier`, as in a
[direct call](https://docs.aws.amazon.com/step-functions/latest/dg/auth-version-alias.html).

## AppSync Targets

A rule can invoke a mutation on a public AppSync GraphQL API configured for `AWS_IAM`,
either as its default or an additional authorization mode. Schema authorization directives
still apply. Set the target `Arn` to the GraphQL **endpoint ARN**,
`arn:aws:appsync:us-east-1:000000000000:endpoints/graphql-api/<api-id>`.
CloudFormation exposes this through `Fn::GetAtt: [Api, GraphQLEndpointArn]`.

```bash
aws events put-targets \
  --rule order-placed-rule \
  --targets '[{
    "Id": "publish-order",
    "Arn": "arn:aws:appsync:us-east-1:000000000000:endpoints/graphql-api/example",
    "RoleArn": "arn:aws:iam::000000000000:role/EventBridgeAppSyncRole",
    "AppSyncParameters": {
      "GraphQLOperation": "mutation Publish($id: ID!) { publish(id: $id) { id } }"
    },
    "InputTransformer": {
      "InputPathsMap": {"id": "$.detail.orderId"},
      "InputTemplate": "{\"id\": <id>}"
    }
  }]' \
  --endpoint-url $AWS_ENDPOINT_URL
```

The delivered input must be a JSON object containing the mutation's variables. `Input`,
`InputPath`, and `InputTransformer` work as for other targets; with none, the full event is
the variables object. `PutTargets`, `ListTargetsByRule`, persisted target settings, and
`AWS::Events::Rule` preserve `AppSyncParameters.GraphQLOperation`. Endpoint targets require
these settings and a parsed document containing exactly one mutation operation, with 1 to
1,048,576 characters. `PutTargets` validates the whole batch before storage, so a rejected
replacement preserves the previous targets. Validation errors omit the operation's sensitive
contents. Parsing uses the GraphQL sidecar and requires Docker; it does not require the target
API to exist or validate its schema fields during `PutTargets`.
CloudFormation rollback restores previously accepted targets without requiring the GraphQL
sidecar to be available.

With IAM enforcement enabled, the target role must exist and trust `events.amazonaws.com`,
including any trust conditions on the rule's `aws:SourceArn` and `aws:SourceAccount`. Its
policies, permissions boundary, and SCPs must allow `appsync:GraphQL` on the selected API
fields. The permission resources use `apis/<api-id>/...`, rather than the endpoint ARN;
`arn:aws:appsync:us-east-1:000000000000:apis/<api-id>/*` covers all fields of one API.
Resolvers receive the target role's identity, and their data sources retain their own
service-role authorization.
With IAM enforcement off, target role existence, trust and permission checks are skipped,
matching the other service-role integrations.

Only mutations are delivered. Private APIs and cross-account or cross-partition targets
are refused. The target ARN selects the API's region; an API with the same ID in another
region is not used. AppSync must be enabled. This target does not add realtime subscription
support to Floci's AppSync endpoint.

Pre-execution validation and authorization failures use the target's dead-letter handling;
retryable transport failures use its retry policy. Floci treats a returned GraphQL execution
result, including field errors and partial data, as delivered so it does not retry a mutation
that may have already written data. A GraphQL request error with no `data` member is a failed
delivery. This error mapping has integration coverage but has not been compared with live AWS.

## Redshift Data API Targets

A matching rule can submit one SQL statement to the Redshift Data API for a provisioned cluster, or
multiple statements as one batch. A Redshift Serverless workgroup ARN is also supported. Configure
the database and SQL in `RedshiftDataParameters`; `WithEvent` publishes the statement's terminal
status event through Redshift Data API's existing EventBridge integration.

```bash
aws events put-targets \
  --rule refresh-warehouse \
  --targets '[{
    "Id": "refresh-redshift",
    "Arn": "arn:aws:redshift:us-east-1:000000000000:cluster:warehouse",
    "RoleArn": "arn:aws:iam::000000000000:role/EventBridgeRedshiftRole",
    "RedshiftDataParameters": {
      "Database": "dev",
      "DbUser": "admin",
      "Sql": "refresh materialized view daily_totals",
      "StatementName": "refresh-warehouse"
    }
  }]' \
  --endpoint-url $AWS_ENDPOINT_URL
```

`Sqls` selects `BatchExecuteStatement`; otherwise the target submits `Sql` with
`ExecuteStatement`. `SecretManagerArn` maps to the Data API's `SecretArn`. The target's ARN provides
the region used for execution; statements run in the rule's account. The stored `RoleArn` is passed
as the Data API principal, and the statement runs as that role: on a Serverless workgroup without
`SecretManagerArn`, or a cluster with neither `DbUser` nor `SecretManagerArn`, the database user is
`IAMR:<role name>`, whoever put the event. With `DbUser` or `SecretManagerArn` it is that user. A
target with no role, which runs only with IAM enforcement off, gets `IAMR:floci` there instead.

Delivery succeeds once the Data API accepts the statement. A request it refuses fails the delivery,
which the dispatcher retries or dead-letters by its error (`ActiveStatementsExceededException` is
retried as throttling), while a SQL error afterwards is recorded on the statement and is neither
retried nor dead-lettered.

With IAM enforcement on (`FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED`), a delivery runs only when the role
of the target can do what EventBridge does with it:

- the role belongs to the rule's account and trusts `events.amazonaws.com`. A trust condition on
  `aws:SourceArn` is matched against the rule's ARN, and `aws:SourceAccount` against the rule's account;
- it is allowed `redshift-data:ExecuteStatement`, or `redshift-data:BatchExecuteStatement` with `Sqls`,
  on the cluster or workgroup ARN of the target;
- it is allowed the action that authenticates the statement: `secretsmanager:GetSecretValue` on the
  secret for `SecretManagerArn`, `redshift-serverless:GetCredentials` on the workgroup for a Serverless
  target, `redshift:GetClusterCredentials` on the database user and the database for `DbUser`, or
  `redshift:GetClusterCredentialsWithIAM` on the database for a cluster target with neither, or the one that issues
  the [temporary credentials](redshift-data.md#authentication-modes) the statement connects with otherwise.

The role's identity policies, permissions boundary and the account's service control policies all apply. A
secret is checked when the Data API reads it as the role, so its tags, its own resource policy and the policy of its
KMS key apply too, and temporary credentials when it gets them as the role, so a workgroup's tags apply.
A delivery the role does not allow fails with `AccessDeniedException`, which the dispatcher records as
`NO_PERMISSIONS`; one whose role is missing or cannot be assumed is recorded as `FAILED_TO_ASSUME_ROLE`.
Both go to the dead-letter queue without retrying. The role is
checked for the Data API action before a bad JSONPath in `Sql`, `Sqls` or `StatementName` is reported, but
after the paths in `Database`, `DbUser` and `SecretManagerArn` are resolved. A
`SecretManagerArn` that is not an ARN adds no permission to check: the Data API rejects it as an invalid
`SecretArn`. With enforcement off the role is not checked.

String parameters, including entries in `Sqls`, can be complete JSONPath references such as
`$.detail.database`, `$.detail.query` or `$.detail.queries[0]`. Paths resolve against the original event, before
`Input`, `InputPath` or `InputTransformer`; embedded paths inside SQL text are left unchanged.
Dispatch is rejected when the `redshift-data` service is disabled.

## Target Roles

`PutTargets` stores each target's optional `RoleArn`, and `ListTargetsByRule`
returns it when set. It is independent of the rule's `RoleArn`. An explicit
role update replaces the stored value. Omitting the role on an existing
cross-account event-bus target with the same ID and ARN retains its previous
role, as documented by AWS.

The value must be between 1 and 1600 characters when supplied.
With IAM enforcement on, a rule reaches a target through the target's resource-based policy only where the
EventBridge user guide gives one for that kind of target: Lambda functions, SNS topics, SQS queues, CloudWatch
Logs and API Gateway. Every other target (an event bus in the same or another account, a Kinesis stream, a Step
Functions state machine, an ECS cluster, a Batch job queue, a Firehose stream, an API destination, and so on) is
delivered to only when its `RoleArn` names a role of the rule's account that trusts `events.amazonaws.com`, with a
trust condition on `aws:SourceArn` or `aws:SourceAccount` matched against the rule. A delivery without such a role
goes to the dead-letter queue without retrying, with the `ERROR_CODE` AWS gives a role it cannot assume,
`FAILED_TO_ASSUME_ROLE`. The role's permissions are
checked too, except for an EventBridge V2 bus, where only its existence and trust are. `PutTargets` refuses such a
target without a `RoleArn`, and so a Lambda function of another account, with a `ValidationException`, "RoleArn is
required for target", and stores none of the request's targets. A rule
an AWS service manages (its `ManagedBy`, such as the one an EventBridge V2 event source puts on the default bus)
needs no role for a bus of its own account, since the service, not the account, sets its targets. With enforcement
off, none of this is checked. [AppSync targets](#appsync-targets) and
[Redshift Data API targets](#redshift-data-api-targets) say what their roles need.

For a Kinesis stream, a state machine and an event bus, the request EventBridge sends has to be one
the role may make directly: `kinesis:PutRecord` on the stream, `states:StartExecution` on the state machine, or
`events:PutEvents` on the bus, which the policy of another account's bus has to allow too, as the user guide says
("EventBridge now requires all new cross account event bus targets to add IAM roles"). An API destination is
called only when the role allows `events:InvokeApiDestination` on it, as the user guide's
[permissions for targets](https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-events-iam-roles.html#eb-target-permissions-apid)
ask of "the role you specify". A delivery that is not
allowed delivers nothing and fails with `AccessDeniedException`, which is not retried and goes to the target's
dead-letter queue as `NO_PERMISSIONS`.
The user guide's targets in other accounts are API Gateway APIs, Kinesis streams, Lambda functions, SNS topics
and SQS queues, so a state machine of another account is refused. Floci does not read Kinesis stream policies
yet, so a stream of another account is refused too. A role or a target of another partition than the rule's is
refused.

The request is decided for a session IAM issues for the role, as that session's own request would be: a key only a
session carries, such as `aws:TokenIssueTime`, is in its context, so the Deny IAM adds when the role's sessions are
revoked applies, and a resource policy sees the session's ARN, so a `NotPrincipal` Deny refuses a role with a
permissions boundary. The session is retired when the decision is made.

A Lambda function, SQS queue or SNS topic target may name no role: the user guide says "If no execution role is
configured, EventBridge uses resource-based policies on the target resource". Without a role, the function's,
queue's or topic's policy has to allow `events.amazonaws.com` to perform `lambda:InvokeFunction`,
`sqs:SendMessage` or `sns:Publish`, with the rule as `aws:SourceArn` and its account as `aws:SourceAccount`. With
a role, the role is checked as above for `lambda:InvokeFunction`, `sqs:SendMessage` or `sns:Publish`, and when the
target is another account's, its policy has to allow the role too. A delivery that neither allows fails with
`AccessDeniedException` in the same way, except that a queue whose policy does not allow a rule without a role is
dead-lettered as `NO_RESOURCE`, as a missing queue is.

A Batch job queue, an ECS cluster and a Firehose stream are delivered to as a Kinesis stream is, through the
target's `RoleArn`, and only in the rule's account, since none of them is among the user guide's targets in other
accounts:

- a Batch target's request is `SubmitJob`, which needs `batch:SubmitJob` on the job queue and the job
  definition;
- an ECS target's request is `RunTask`, which needs `ecs:RunTask` on the task definition in the target's
  cluster, and `iam:PassRole` for the task role and the task execution role of the task definition;
- a Firehose target's request is `PutRecord`, which needs `firehose:PutRecord` on the stream. The role AWS
  suggests for a Firehose target also grants `firehose:PutRecordBatch`, but Floci delivers each event with
  `PutRecord`, so a role allowed only that is enough. A stream encrypted with a customer managed key needs the
  permissions on [that key](firehose.md#kms-keys) of the role too.

A job definition or task definition named by its family alone is resolved to its latest active revision once: that
revision is the one checked, and the one submitted or run, even when another is registered in between.

The rule's own `RoleArn` is checked when it is set: with IAM enforcement on, `PutRule`, and a stack that
creates or updates the rule, refuse a role EventBridge cannot assume with `ValidationException` and the message
`Provided role '<arn>' cannot be assumed by principal 'events.amazonaws.com'.`, and a stored rule stays as it
was. The role has to exist in the rule's account and trust `events.amazonaws.com`, and its trust policy sees
[the rule's ARN as `aws:SourceArn`](https://docs.aws.amazon.com/eventbridge/latest/userguide/cross-service-confused-deputy-prevention.html).
A stack update that leaves the rule's properties as they are does not check the role.

## API Destination Targets

A matching rule can send events directly to HTTP or HTTPS endpoints via API destinations. An API destination pairs an HTTP endpoint URL and HTTP method with an EventBridge Connection for authentication (API key, basic auth, or OAuth client credentials).

`ListConnections` applies its name-prefix and state filters before returning
name-ordered pages. `Limit` accepts 1 to 100; Floci uses 100 when it is omitted.
Pass the returned `NextToken` with the same filters to continue. Tokens are scoped
to the action, account, region, prefix and state; final pages omit the token.
A cursor remains resumable after its connection is deleted. Token lengths must
be 1 to 2048 characters, and unrecognized cursors return `InvalidToken`.

```bash
# 1. Create a connection with API key auth
aws events create-connection \
  --name webhook-auth \
  --authorization-type API_KEY \
  --auth-parameters '{"ApiKeyAuthParameters":{"ApiKeyName":"x-api-key","ApiKeyValue":"secret123"}}' \
  --endpoint-url $AWS_ENDPOINT_URL

# 2. Create an API destination
aws events create-api-destination \
  --name webhook-dest \
  --connection-arn "arn:aws:events:us-east-1:000000000000:connection/webhook-auth" \
  --invocation-endpoint "https://api.example.com/events/*" \
  --http-method POST \
  --invocation-rate-limit-per-second 10 \
  --endpoint-url $AWS_ENDPOINT_URL

# 3. Add the API destination as a target with path and query parameters
aws events put-targets \
  --rule order-placed-rule \
  --event-bus-name my-bus \
  --targets '[{
    "Id": "post-to-webhook",
    "Arn": "arn:aws:events:us-east-1:000000000000:api-destination/webhook-dest",
    "HttpParameters": {
      "PathParameterValues": ["orders"],
      "QueryStringParameters": {"version": "v1"},
      "HeaderParameters": {"X-Custom-Header": "eventbridge"}
    }
  }]' \
  --endpoint-url $AWS_ENDPOINT_URL
```

- `InvocationEndpoint` must be an `http` or `https` URL.
- Path parameter wildcards (`*`) in the path of `InvocationEndpoint` are substituted in order by `PathParameterValues`. Each value is percent-encoded as a single path segment, and a `*` in the host or query is never substituted.
- A value in `HttpParameters` that is a JSON path such as `$.detail.orderId` is read from each event, as an SQS target's `MessageGroupId` is. An event without that member isn't delivered: it goes to the dead-letter queue.
- Query string and header parameters from both the Connection and the Target are merged and forwarded on the outgoing HTTP request. Connection `BodyParameters` are merged into the event body when it is a JSON object.
- `OAUTH_CLIENT_CREDENTIALS` connections run the RFC 6749 client-credentials exchange against `AuthorizationEndpoint` for each delivery: the client ID and secret go in a `Basic` `Authorization` header, the body is form-encoded `grant_type=client_credentials` plus any `BodyParameters`, and the returned `access_token` is sent as `Authorization: <token_type> <access_token>`. Tokens are not cached.
- If the connection is missing, or its authorization cannot be obtained, the delivery is dropped instead of being sent unauthenticated.
- `CreateConnection` puts what the connection signs in with into a Secrets Manager secret, `events!connection/<name>/<id>`, whose ARN `DescribeConnection` returns as `SecretArn`. An API key is stored as `{"api_key_name": "...", "api_key_value": "..."}`, as on AWS; the members of the other kinds of authorization, and `invocation_http_parameters`, are in snake case too, which has not been compared with AWS. `UpdateConnection` writes another version of the same secret where the value changes, and `DeleteConnection` deletes it. Secrets Manager refuses `PutSecretValue` and a delete without recovery to anyone else, as EventBridge owns it. A delivery uses the connection's own parameters, not the secret. With IAM enforcement off, a connection may name a KMS key that isn't there or is disabled; its secret goes without it. A connection made by an earlier version of Floci gets its secret with its next `UpdateConnection`.
- Requests to link-local and AWS metadata endpoints (such as `169.254.0.0/16`) are blocked for SSRF protection, including for the OAuth endpoint. The host is resolved once for the check and again when the request is sent, so DNS rebinding is not fully prevented. A request with a forwarding header (`Forwarded`, `X-Forwarded-*`) goes to the address that was checked.
- A destination, or an OAuth endpoint, whose URL leads to Floci's own port, or with [TLS](../configuration/tls.md) on to Floci under another port of its TLS proxy, gets a request from Floci to itself. What answers it there gets the headers of the connection and the target, but takes the source address and the scheme from that connection, also where Floci trusts a reverse proxy.
- A delivery that fails with a connection error or HTTP 401, 407, 409, 429 or 5xx is retried and dead-lettered like any other target (see Target Retry and Dead-Letter Queues). Any other failure is permanent and goes straight to the dead-letter queue: another non-2xx response, an invalid or blocked URL, a missing connection, or an OAuth token request that fails.
- A `Retry-After` header in such an answer, seconds or a date, puts the retry off when it asks for a longer wait than the backoff, up to the event's maximum age. A negative number ends the retries.
- The dead letter of an endpoint that answers with an error quotes the answer, as on AWS: its `ERROR_MESSAGE` is `ApiDestination returned HTTP status 500 with payload: ` followed by the response body, and its `ERROR_CODE` is `UNKNOWN` for a 5xx, 401, 407 or 409 and `INVALID_PARAMETER` for an answer that is not retried. Floci quotes the first 1,024 characters.
- `InvocationRateLimitPerSecond` is enforced per destination with a one-second window. An event over the limit is treated as throttled and retried with backoff.
- A destination or connection ARN taken before the resource was deleted and recreated under the same name no longer resolves.
- `ListApiDestinations` supports `Limit` (1 to 100) and `NextToken`.

## Target Retry and Dead-Letter Queues

A target's `RetryPolicy` and `DeadLetterConfig` are validated by `PutTargets`, stored with the target, returned by `ListTargetsByRule`, and applied to delivery from `PutEvents` and scheduled rules.

```bash
aws events put-targets \
  --rule order-placed-rule \
  --event-bus-name my-bus \
  --targets '[{
    "Id": "orders-queue",
    "Arn": "arn:aws:sqs:us-east-1:000000000000:orders",
    "RetryPolicy": {"MaximumRetryAttempts": 4, "MaximumEventAgeInSeconds": 3600},
    "DeadLetterConfig": {"Arn": "arn:aws:sqs:us-east-1:000000000000:orders-dlq"}
  }]' \
  --endpoint-url $AWS_ENDPOINT_URL
```

- The first attempt is immediate. Throttling, server-side errors from the target, and internal errors are retried with exponential backoff (1 second doubling, capped at 5 minutes) until `MaximumRetryAttempts` or `MaximumEventAgeInSeconds` runs out. The AWS defaults, 185 attempts and 86400 seconds, apply when a field is omitted.
- A missing target resource, a permission error, or any other client error is not retried.
- An exhausted or non-retryable event is sent to the `DeadLetterConfig` queue with the original event as the body (transformed input that is not JSON as it is) and the `RULE_ARN`, `TARGET_ARN`, `ERROR_CODE`, `ERROR_MESSAGE`, `EXHAUSTED_RETRY_CONDITION` and `RETRY_ATTEMPTS` message attributes. The last two are left out for a non-retryable error, since no retry limit was reached. The `ERROR_CODE` value is Floci's best mapping of the underlying failure. A Lambda target without a `RoleArn` whose function was deleted is reported as `NO_PERMISSIONS`, since no function policy is left to allow the rule.
- The dead-letter queue must be a standard SQS queue in the rule's region, as in AWS. It may be in another account. Any other queue, and any failure to send to it, is logged as a `WARN`.
- With IAM enforcement on, the dead-letter queue's policy has to allow `events.amazonaws.com` to perform `sqs:SendMessage`, with the rule as `aws:SourceArn` and its account as `aws:SourceAccount`, in the rule's account too: the user guide says "If you specify a DLQ using the API, or use a queue that is in a different AWS account, you must manually create a resource-based policy that grants the required permissions". A queue of another partition than the rule's is refused. An event the queue's policy does not allow is not sent and is logged as a `WARN`. With enforcement off, the queue takes every event, as before.
- A retry uses the target's current definition, so `PutTargets` changes apply to pending retries, and a target removed with `RemoveTargets` stops being retried.
- An accepted asynchronous Lambda invocation counts as delivered. A later function error is handled by Lambda's own retry and destination settings, not by the rule.
- Pending retries are kept in memory and are dropped by an emulator reset or restart.
- An `AWS::Events::Rule` target in a CloudFormation template keeps its `RetryPolicy`, `DeadLetterConfig`, `RoleArn`, `EcsParameters` and `AppSyncParameters`, which reach the rule as `PutTargets` would set them. A value of another type than the resource schema declares for them fails the rule before it is created, with the message CloudFormation gives.

## CloudWatch metrics

Floci publishes the `AWS/Events` metrics of the rules that ran to CloudWatch once a minute, as EventBridge does, so an
alarm or `GetMetricData` on them needs no `PutMetricData`. A publication runs just after a minute boundary and is
stamped with the minute that ended.

| Metric | Unit | Meaning |
|---|---|---|
| `TriggeredRules` | `Count` | Rules triggered by a matching event or by their schedule |
| `MatchedEvents` | `Count` | Events that matched a rule |
| `Invocations` | `Count` | Target invocations a rule started |
| `FailedInvocations` | `Count` | Invocations that failed for good, once the retries were used up or the error could not be retried |
| `InvocationAttempts` | `Count` | Attempts to invoke a target, the first one for an event and each retry of it |
| `DeadLetterInvocations` | `Count` | Events a target did not take that went to the target's dead-letter queue |
| `RetryInvocationAttempts` | `Count` | Attempts that retried an earlier one that failed; published only when not 0 |
| `ThrottledRules` | `Count` | Attempts that failed with a throttling error and wait for a retry; published only when not 0 |
| `InvocationsSentToDlq` | `Count` | Events moved to a target's dead-letter queue; published only when not 0 |
| `InvocationsFailedToBeSentToDlq` | `Count` | Events that could not be moved to a target's dead-letter queue; published only when not 0 |

A rule on the default event bus is published on `RuleName` alone, and a rule on a custom or partner event bus on
`EventBusName` and `RuleName`, all ten metrics. Each event bus, the default one included, also publishes
`TriggeredRules` and `MatchedEvents` on `EventBusName`, where `MatchedEvents` counts each event once however many of
the bus's rules it matched. For all the rules of the account's Region, `TriggeredRules`, `Invocations`,
`FailedInvocations`, `InvocationAttempts`, `DeadLetterInvocations`, `RetryInvocationAttempts` and `ThrottledRules` are
published on no dimension. A rule counts as
triggered for each event that matches it and each time its schedule fires, but a schedule firing is not a matched
event. An invocation is counted once, when it starts: a retry is not another invocation but is another invocation
attempt, so an event delivered at the third try is one `Invocations` and three `InvocationAttempts`. A delivery that
fails for good counts once in `FailedInvocations` whether or not it has a dead-letter queue, and once in
`DeadLetterInvocations` only when the event reached the target's dead-letter queue: a target without one, a queue that
is not a standard SQS queue in the rule's Region and a queue that refuses the event count nothing there. A queue that
refuses the event, because it is gone or not open to the rule, counts once in `InvocationsFailedToBeSentToDlq`
instead of `InvocationsSentToDlq`. A rule that
nothing triggered or invoked in the minute publishes nothing, so an alarm sees missing data for it, and a rule's
metrics carry its tags as its CloudWatch resource tags.
`FLOCI_SERVICES_EVENTBRIDGE_CLOUDWATCH_METRICS_ENABLED=false` switches the publisher off. Publication also requires the
CloudWatch Metrics service to be enabled.

Known differences from AWS:

- A series that published in a minute publishes the first six metrics that apply to it, with 0 for the ones nothing
  happened to, where AWS publishes nothing for a metric whose count is 0.
- `ThrottledRules` has no EventBridge throttle behind it: Floci has no limit on the rules a Region triggers per
  second. It counts the delivery attempts that failed with a throttling error, which are the ones Floci retries later,
  whether the target answered it or an API destination's `InvocationRateLimitPerSecond` raised it. AWS counts the times
  EventBridge itself throttled a rule's execution for the account's invocation rate.
- `RetryInvocationAttempts` and `ThrottledRules` are published for the rule and the Region, and not for the event bus
  that AWS lists as a dimension of both. `InvocationsSentToDlq` and `InvocationsFailedToBeSentToDlq` are published
  for the rule alone, as AWS lists them. `IngestionToInvocationStartLatency` and the `EventSourceName` dimension of
  partner events are not published.
- `DeadLetterInvocations` counts an event once when it reaches the target's dead-letter queue. AWS's wording for it is
  that a rule's target was not invoked for an event, and what else raises it has not been checked against AWS.
- The metrics of EventBridge Pipes and EventBridge Scheduler, and of the separate EventBridge v2 service, are not
  published.

## Event Bus Policies under IAM Enforcement

With `floci.services.iam.enforcement-enabled` on, a bus's policy takes part in the decision as IAM's
policy evaluation logic describes. `PutPermission` with a `Principal` account id adds a statement
naming that account's root, `{"AWS": "arn:aws:iam::<account>:root"}`, and `*` stays `*`. Within one
account a statement naming the caller's role or user, or `*`, can allow a call on its own, a statement
naming only the account leaves it to the caller's identity policies, and an explicit `Deny` in either
refuses it. Across accounts the bus policy and the caller's identity policies both have to allow it.

`PutPermission` takes either a whole `Policy` or one statement: the `Action` `events:PutEvents`, a `Principal` and a
`StatementId`, with a `Condition` if the grant has one. A policy may allow other actions. A stack's
`AWS::Events::EventBusPolicy` with `Action` and `Principal` is held to the same.

`PutPermission` writes over a statement with the same `StatementId`. A stack does not: an
`AWS::Events::EventBusPolicy` whose `StatementId` the bus's policy has already, set outside the stack or by
another resource, fails with `AlreadyExists` and the statement stays as it is, since
"[each `StatementId` must be unique](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-events-eventbuspolicy.html)".

## KMS Keys {#kms-keys}

An event bus, an archive and a connection take a customer managed key as `KmsKeyIdentifier`: the ID, an alias or an ARN
of the key. Floci encrypts nothing with it. An archive and a connection return it as given. An event bus returns [the
key's ARN for an
ID](https://github.com/aws/aws-emulator-evaluation-suite/blob/f50b34c641b6bf6672ece25e44e6ac269475d276/wire/events/update-event-bus-kms-and-log-config.json)
and [the alias's ARN for an
alias](https://github.com/aws/aws-emulator-evaluation-suite/blob/f50b34c641b6bf6672ece25e44e6ac269475d276/behavioral/events__kms__sqs/check_create_event_bus_by_key_alias_rejects_unknown_alias_and_delivers_with_known_one.py),
and an `UpdateEventBus` with an empty `KmsKeyIdentifier` [takes its key
off](https://github.com/aws/aws-emulator-evaluation-suite/blob/f50b34c641b6bf6672ece25e44e6ac269475d276/behavioral/events__kms__sqs/check_bus_moved_from_customer_key_to_aws_owned_key_keeps_routing_by_rule_pattern.py).

### Giving a Key

With [IAM enforcement](iam.md) on, a request that names a key needs these permissions on it, of its caller and, by the
key's policy alone, of `events.amazonaws.com`:

| Request | The caller | EventBridge |
|---------|------------|-------------|
| `CreateEventBus`, `UpdateEventBus` | `kms:GenerateDataKeyWithoutPlaintext`, `kms:Decrypt`, `kms:Encrypt`, `kms:ReEncryptFrom`, `kms:ReEncryptTo`, `kms:DescribeKey` | `kms:GenerateDataKey`, `kms:Decrypt`, `kms:DescribeKey` |
| `CreateArchive` | `kms:DescribeKey`, `kms:GenerateDataKey`, `kms:Decrypt` | `kms:GenerateDataKey`, `kms:Decrypt`, `kms:ReEncryptFrom`, `kms:ReEncryptTo`, `kms:DescribeKey` |
| `UpdateArchive` | as `CreateArchive`, `kms:ReEncryptTo`, `kms:ReEncryptFrom` | as `CreateArchive` |
| `CreateConnection` | `kms:DescribeKey`, `kms:GenerateDataKey`, `kms:Decrypt` | |
| `UpdateConnection` | as `CreateConnection`, `kms:Encrypt` | |

A connection needs permissions on its secret as well, with or without a key: `secretsmanager:CreateSecret`,
`secretsmanager:GetSecretValue` and `secretsmanager:PutSecretValue` for `CreateConnection`, and
`secretsmanager:UpdateSecret` in place of the first for `UpdateConnection`. The user guide says "To successfully create
or update a connection, you must use an account that has permission to use Secrets
Manager" ([connections](https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-target-connection-auth.html)), the
actions are those AWS's handlers of the CloudFormation type need, and `AmazonEventBridgeFullAccess` has all of them for
these secrets. A caller without one gets `AccessDeniedException`. An `UpdateConnection` that names no key and changes
what the connection signs in with needs the permissions of `CreateConnection` on the key the connection has: the new
value is encrypted with it.

- The caller's permissions for an event bus are in the user guide's [page on event
  buses](https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-encryption-event-bus-cmkey.html), and those for an
  [archive](https://docs.aws.amazon.com/eventbridge/latest/userguide/encryption-archives.html) and a
  [connection](https://docs.aws.amazon.com/eventbridge/latest/userguide/encryption-connections.html) are what AWS's
  create and update handlers of the CloudFormation type need. EventBridge's are those of the guide's example key
  policies. AWS Secrets Manager uses a connection's key for the caller, so the key's policy need not name a service.
- The requests carry `kms:ViaService` as `events.<region>.amazonaws.com`, or `secretsmanager.<region>.amazonaws.com` for
  a connection. Their encryption context is `aws:events:event-bus:arn`, the ARN of the event bus or of an archive's, or
  `SecretARN`, the ARN of the connection's secret.
- EventBridge's own requests have the ARN of the event bus as `aws:SourceArn` and its account as `aws:SourceAccount`, for
  an archive too: a condition on them holds the key ["only for the specified bus or
  account"](https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-encryption-key-policy.html).
- The tag `EventBridgeApiDestinations` with the value `true`, which the guide says a connection's key must have, is not
  asked for.
- Taking the key off an event bus needs the caller's permissions of `UpdateEventBus` on the key it has: the guide lists
  them for the update of "an event bus encrypted using a customer managed key". What AWS asks then is not recorded.
- An event bus, an archive or a connection of a stack needs the same of whoever the stack acts as, for a key the update
  changes. A rollback that puts the former key back asks for nothing.
- A caller without a permission gets `AccessDeniedException` with the message of AWS KMS. When EventBridge itself may not
  use the key, the answer is the one AWS's evaluation suite records: [`AccessDeniedException` for an event
  bus](https://github.com/aws/aws-emulator-evaluation-suite/blob/f50b34c641b6bf6672ece25e44e6ac269475d276/behavioral/events/check_cmk_without_events_grant_rejected_on_create_and_update.py)
  and [`ValidationException` for an
  archive](https://github.com/aws/aws-emulator-evaluation-suite/blob/f50b34c641b6bf6672ece25e44e6ac269475d276/behavioral/events__kms/check_archive_kms_key_identifier_absent_then_granted_on_update.py).

With enforcement on or off, a key that is not symmetric is refused with `ValidationException` (`Specified KMS Key is not
symmetric.`), and so is an alias an event bus is given that names no key. A key that is disabled, pending deletion or not
there is refused with enforcement on, and taken with it off. AWS documents no answer for these.

### Rule Operations on an Encrypted Event Bus

With `floci.services.iam.enforcement-enabled` on, a rule operation on an event bus encrypted with a customer managed KMS
key also needs the permission the
[EventBridge User Guide](https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-encryption-event-bus-cmkey.html)
gives for it: "to perform certain event bus actions on an event bus encrypted using a customer managed key, you must have
`kms:Decrypt` permission for the specified customer managed key". The bus's key is the one `CreateEventBus` or
`UpdateEventBus` named: a key ID, an alias name or an ARN of a key or alias. The operations the guide lists are checked,
for the bus the request's `EventBusName` names (a name or an ARN, the default bus when it is left out):

| Operation | KMS permission | On the key |
|-----------|----------------|------------|
| `DescribeRule`, `DisableRule`, `EnableRule`, `ListRules`, `ListTargetsByRule`, `PutRule`, `ListRuleNamesByTarget`, `PutTargets` | `kms:Decrypt` | the bus's key |

- Each request is checked against the caller's policies and the key's, with `kms:ViaService` naming
  `events.<Region>.amazonaws.com`. The request carries the encryption context `aws:events:event-bus:arn`, the bus's ARN,
  which the guide gives as the key policy condition `kms:EncryptionContext:aws:events:event-bus:arn`. The check comes
  before the request is validated, so a caller who lacks the permission is refused whatever else is wrong with the
  request.
- A refusal is answered as `AccessDeniedException` with HTTP status 400, naming the action and the key; with IAM
  enforcement on, a key KMS holds nothing under is refused the same way. A bus without a customer managed key, and a
  bus that does not exist, are not checked.
- An `AWS::Events::Rule` of a CloudFormation stack is checked in the same way, as `PutRule` and, with targets,
  `PutTargets`: against the stack's service role, or the caller of the stack operation without one. An update that
  leaves the rule as it was needs no permission for it.
- The list comes from the guide's page through `tools/aws/fetch_eventbridge_kms_permissions.py`, which writes
  `tools/aws/sources/eventbridge-kms-permissions.json`; `tools/aws/regen_iam_authorized_actions.py` turns it into the
  `events` entries of `iam-authorized-actions.json`.

What the guide leaves open is not checked, and Floci leaves it as it was:

- `PutEvents`: the guide names no KMS permission for its caller, and no refusal. An event on a bus whose key is not
  there, disabled or pending deletion goes to the bus's dead-letter queue, if it has one. What the key's policy gives
  EventBridge is read when the bus is given the key and not again for an event.
- Operations the list does not name. The guide introduces it with "These actions include", so it is not stated to be
  complete: `DeleteRule`, `RemoveTargets`, `DescribeEventBus`, `PutPermission` and the like are not checked.
- The `aws:CalledVia` principal of the requests: the guide gives none, so the table entries leave it out.
- The state of the key: a disabled key or one pending deletion does not refuse a rule operation.
- The error a refusal is answered with: the EventBridge API model lists no KMS error, so `AccessDeniedException` is the
  one an IAM refusal of EventBridge already uses.

## Current Behavior

- `PutRule` validates schedule expressions before creating or updating a rule, including disabled rules and rules with an event pattern. Rate values must be positive integers, with singular `minute`, `hour` or `day` for 1 and plural units for larger values. Invalid expressions return `ValidationException` without changing an existing rule or its timer.
- `PutRule` assigns its `Tags` only when it creates the rule. For a rule that exists it ignores them, as [AWS does](https://docs.aws.amazon.com/eventbridge/latest/APIReference/API_PutRule.html); change those with `TagResource` and `UntagResource`.
- An event pattern's `wildcard` filter matches a string value, each `*` covering any run of characters, an empty one included, with `\*` and `\\` standing for a literal `*` and `\`, as EventBridge's comparison operators page describes it. Inside `anything-but`, `prefix`, `suffix`, `equals-ignore-case` and `wildcard` each take one string or a list of strings, and exclude a value that any of them matches. `anything-but` matches every value it does not name, so a `null`, a boolean or a number matches where it names strings; an absent field, an empty array or an object never matches. A `prefix` or `suffix` given as `{"equals-ignore-case": "..."}` matches its string in any case; any other object there matches nothing.
- An event pattern's `cidr` filter matches a string value that is a full IPv4 or IPv6 address inside the block, and a `/0` block matches every address of both families. As on AWS, `PutRule` and `TestEventPattern` refuse a malformed block, an IPv4 block of `/32` and an IPv6 block of `/128` with `InvalidEventPatternException`.
- `PutEvents` reports success once the source bus accepts an event. Target delivery failures are retried and dead-lettered as described above, and otherwise surface only as a `WARN` in the Floci logs.
- A `PutEvents` entry for an event bus that does not exist is answered as AWS answers it: with an event id, not counted in `FailedEntryCount`, and dropped, as no rule matches it. Floci logs the drop at `INFO`. Floci's own deliveries to a bus are different: an entry for a bus that does not exist fails for a rule or a pipe, and is logged as a `WARN` for a schedule.
- A `Detail` forwarded to an event bus must be a JSON object, as in AWS; anything else is dropped, including an `InputPath` selecting a scalar such as `$.detail.orderId` or an envelope carrying `"detail": null`.
- A bus ARN naming another account is forwarded under that account, so the target bus and its rules resolve there.
- Onward delivery from that bus follows each target type: SQS, Lambda and Step Functions resolve cross-account, while SNS, Batch and Firehose resolve in the caller's account.
- An event is forwarded between buses only once, matching AWS: a bus that received an event from another bus does not forward it on to a third. The second hop is dropped with only a `WARN` rather than reported to the caller.

### IAM resource tags

With IAM enforcement enabled, event bus and rule operations that support
`aws:ResourceTag` conditions read the exact target's stored tags. Tag changes take
immediate effect. Request tags and another bus or rule's tags do not satisfy an
existing-resource tag condition. The lookup validates the ARN's account, Region
and partition before reading tags.

### Lambda target permissions

With IAM enforcement enabled, Lambda targets without `RoleArn` are checked against
the function resource policy before each delivery attempt. The policy must allow
`events.amazonaws.com` to invoke the exact function, version or alias named by the
target. Source conditions use the rule ARN and its owning account, including rules
on custom event buses. Permission refusal uses the existing `NO_PERMISSIONS`
dead-letter path without scheduling a retry.

Targets with an execution `RoleArn` use the execution-role checks below.
The no-role resource-policy check alone does not implement AWS cross-account
targets, which require an execution role and a target resource policy.
API Gateway Lambda integration authorization remains separate.

### Lambda target execution roles

With IAM enforcement enabled, a Lambda target's configured `RoleArn` must name an existing role in the event-bus account that trusts EventBridge. Role trust conditions receive the rule ARN and its owning account. Lambda delivery then evaluates the role's identity policies, permissions boundary, applicable SCP levels and the exact qualified function's resource policy. Cross-account calls require both sides to grant access. Permission denial follows the existing `NO_PERMISSIONS` dead-letter path, a role that cannot be assumed goes there as `FAILED_TO_ASSUME_ROLE`, and each retry checks current permissions again.

Targets without `RoleArn` retain their service-principal resource-policy path. IAM enforcement off remains permissive. This support covers Lambda targets; configured-role authorization for other target types remains separate. Local tests exercise policy evaluation and SDK management with Lambda execution stubbed, not live AWS or Lambda runtime execution.

Resource-policy `Deny` with `NotPrincipal` also applies to a role with an attached permissions boundary, even when that role and its account are excluded by `NotPrincipal`. Boundary attachment metadata is separate from the resolved boundary policy document. The shared authorizer resolves a temporary local role credential through IAM and revokes it after each evaluation. Its session identity and recorded issuance time are available to policy conditions.
