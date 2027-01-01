# SQS

**Protocol:** Query (XML) and JSON 1.0 (both supported)
**Endpoint:** `POST http://localhost:4566/`

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `CreateQueue` | Create a standard or FIFO queue |
| `DeleteQueue` | Delete a queue |
| `ListQueues` | List queues, with `QueueNamePrefix` filtering and `MaxResults`/`NextToken` paging |
| `GetQueueUrl` | Look up a queue URL by name |
| `GetQueueAttributes` | Get queue configuration attributes |
| `SendMessage` | Send a message to a queue |
| `ReceiveMessage` | Poll for messages |
| `DeleteMessage` | Acknowledge and delete a message |
| `DeleteMessageBatch` | Delete multiple messages at once |
| `SendMessageBatch` | Send up to 10 messages in one call |
| `ChangeMessageVisibility` | Extend or reset a message's visibility timeout |
| `ChangeMessageVisibilityBatch` | Change visibility for multiple messages |
| `SetQueueAttributes` | Update queue configuration |
| `TagQueue` | Add tags to a queue |
| `UntagQueue` | Remove tags from a queue |
| `ListQueueTags` | List tags on a queue |
| `PurgeQueue` | Delete all messages in a queue |
| `ListDeadLetterSourceQueues` | Find queues that use this queue as DLQ |
| `StartMessageMoveTask` | Start a DLQ redrive task |
| `ListMessageMoveTasks` | List DLQ redrive tasks |
| `CancelMessageMoveTask` | - |
| `AddPermission` | - |
| `RemovePermission` | - |
<!-- floci:actions:end -->

`CreateQueue` without a `QueueName`, or with an empty one, is refused with `InvalidParameterValue`.

## Local Inspection Endpoint

For test assertions and debugging, Floci exposes a LocalStack-compatible endpoint that lets you peek at queue contents without consuming messages:

| Method | Path | Description |
|---|---|---|
| `GET` | `/_aws/sqs/messages?QueueUrl=<url>` | List all messages in the queue (non-destructive) |
| `DELETE` | `/_aws/sqs/messages?QueueUrl=<url>` | Purge all messages from the queue |

`GET` returns every message currently in the queue — including in-flight messages — without changing visibility timeouts or advancing receive counts. It does not remove messages.

`DELETE` is equivalent to `PurgeQueue` and removes all messages.

### Response shape

```json
{
  "messages": [
    {
      "MessageId": "abc123",
      "MD5OfBody": "...",
      "Body": "{\"event\":\"order.placed\"}",
      "ReceiptHandle": null,
      "Attributes": {
        "SentTimestamp": "1714000000000",
        "ApproximateReceiveCount": "0"
      },
      "MessageAttributes": {}
    }
  ]
}
```

`ReceiptHandle` is `null` for messages that have not yet been received. FIFO messages include `MessageGroupId`, `MessageDeduplicationId`, and `SequenceNumber` in `Attributes` when set.

### Example

```bash
QUEUE_URL="http://localhost:4566/000000000000/orders"

# Peek at messages without consuming them
curl "http://localhost:4566/_aws/sqs/messages?QueueUrl=$QUEUE_URL"

# Purge the queue
curl -X DELETE "http://localhost:4566/_aws/sqs/messages?QueueUrl=$QUEUE_URL"
```

## Long Polling

`ReceiveMessage` waits up to `WaitTimeSeconds` (0 to 20) for a message to arrive and returns as soon as one is available. Values outside that range are rejected with `InvalidParameterValue`. When the request omits `WaitTimeSeconds`, the queue's `ReceiveMessageWaitTimeSeconds` attribute applies (default `0`, short polling), matching AWS.

Empty long polls wait on a versioned notification owned by that queue incarnation,
without repeating a storage scan every second. Successful message mutations wake
receivers, including internal redrive delivery and visibility changes. A notification
between an empty scan and parking is retained. Nonempty queues retain periodic
checks for visibility and retention expiry. Deletion, reset and shutdown wake old
receivers; they cannot claim messages from a replacement queue.
Reset also fences message-store writes across queue generations. An old write
that finishes after reset cannot overwrite a replacement queue's persisted messages.
Queue creation retains the message queue already opened by a concurrent receive or send
after metadata becomes visible, preserving waiting receivers and their messages.

`MaxNumberOfMessages` defaults to 1 and must be an integer from 1 to 10.
Out-of-range, malformed, and overflowing values return `InvalidParameterValue`
without receiving a message or changing its receive count or visibility. Both
the JSON and Query protocols enforce this limit.

```bash
# Enable long polling for every consumer of the queue
aws sqs set-queue-attributes \
  --queue-url $QUEUE_URL \
  --attributes ReceiveMessageWaitTimeSeconds=20 \
  --endpoint-url $AWS_ENDPOINT_URL
```

## Retrying a receive from a FIFO queue

A `ReceiveMessage` that names a `ReceiveRequestAttemptId` can be sent again within five minutes when its answer got lost: a FIFO queue answers the same messages with the same receipt handles, does not count the receive again, and starts their visibility timeout anew. Once one of these messages was deleted or its visibility was changed, the ID is refused with `InvalidParameterValue` until the first visibility timeout would have ended. A standard queue ignores the parameter. The IDs are kept in memory and don't survive a restart.

## Queue Attributes

`GetQueueAttributes` returns the attributes the request names, and none if it names none. With `--attribute-names All` it returns the set AWS returns for a standard queue: `QueueArn`, `CreatedTimestamp`, `LastModifiedTimestamp`, `ApproximateNumberOfMessages`, `ApproximateNumberOfMessagesNotVisible`, `ApproximateNumberOfMessagesDelayed`, `VisibilityTimeout`, `MaximumMessageSize`, `MessageRetentionPeriod`, `DelaySeconds`, `ReceiveMessageWaitTimeSeconds` and `SqsManagedSseEnabled`. `Policy`, `RedrivePolicy` and `KmsMasterKeyId` appear only once set, and FIFO queues also report `FifoQueue`, `ContentBasedDeduplication`, `DeduplicationScope` (`queue` until you set it) and `FifoThroughputLimit` (`perQueue` until you set it).

A standard queue has no `FifoQueue` attribute: `CreateQueue` refuses one, even `FifoQueue=false`, with `InvalidAttributeName` (`Unknown Attribute FifoQueue.`), as AWS does. An `AWS::SQS::Queue` declaring `FifoQueue: false` fails its stack the same way; leave the property out for a standard queue. The same goes for `ContentBasedDeduplication`, also in `SetQueueAttributes`.

`SetQueueAttributes` cannot change a queue's type. On a FIFO queue, any `FifoQueue` value other than `true` fails with `InvalidAttributeValue` (`Invalid value for the parameter FifoQueue. Reason: Modifying queue type is not supported.`), and `FifoQueue=true` is accepted. On a standard queue, `FifoQueue` fails with `InvalidAttributeName` (`Unknown Attribute FifoQueue.`) whatever its value. The other attributes in a refused call are not stored either. Earlier Floci versions stored the value: a FIFO queue saved with `FifoQueue=false` still works as a FIFO queue and keeps reporting `false` until you set `FifoQueue=true` on it.

`CreateQueue` and `SetQueueAttributes` check both throughput settings on a FIFO queue. `DeduplicationScope` accepts `queue` or `messageGroup`. `FifoThroughputLimit` accepts `perQueue` or `perMessageGroupId`. Only `messageGroup` permits `perMessageGroupId`. If you omit the scope on a new queue, it defaults to `queue`. An invalid pair returns `InvalidAttributeValue` and no queue is created.

For an existing FIFO queue, `CreateQueue` compares only the throughput settings you supply. Floci uses `DeduplicationScope=queue` and `FifoThroughputLimit=perQueue` for missing or empty stored values. An empty value in a retry also selects the default. A different value returns `QueueAlreadyExists` (`QueueNameExists` over JSON) and leaves the queue unchanged.

You can change both settings together. If you change only one, SQS checks it against the current value of the other. An invalid update returns `InvalidAttributeValue` and leaves all attributes unchanged.

`CreateQueue` refuses a queue name AWS does not allow with `InvalidParameterValue`, before it checks the attribute values: a name holds 1 to 80 letters, digits, hyphens and underscores, and a FIFO queue's name also ends in `.fifo`, which counts toward the 80.

A name ending in `.fifo` needs `FifoQueue=true`. Without it, or with `FifoQueue=false`, `CreateQueue` answers `InvalidParameterValue` (`Can only include alphanumeric characters, hyphens, or underscores. 1 to 80 in length`), as AWS does, also when a FIFO queue of that name exists. An `AWS::SQS::Queue` with such a `QueueName` and no `FifoQueue: true` fails its stack the same way. Earlier Floci versions created a FIFO queue from the name alone; those queues keep working.

`CreateQueue`, `SetQueueAttributes` and `GetQueueAttributes` refuse an attribute SQS does not have with
`InvalidAttributeName` (`Unknown Attribute Colour.`), as AWS does. Names are case-sensitive. A standard queue also has no
`ContentBasedDeduplication`, `DeduplicationScope` or `FifoThroughputLimit` to set, so an `AWS::SQS::Queue` that sets one
of them without `FifoQueue: true` fails its stack; leave it out. AWS was not recorded for a write of an attribute that is
only read, such as `QueueArn`; Floci takes it. A `SetQueueAttributes` without attributes fails with `MissingParameter`.

These values fail with `InvalidAttributeValue`:

- the throughput settings refused above
- a `SqsManagedSseEnabled` other than `true` and `false`, and a `KmsDataKeyReusePeriodSeconds` outside 60 to 86400
- a `Policy` of `{}`

A `Policy` with more than 20 statements, or a statement with more than 10 conditions, fails with `OverLimit` and status
403 on `SetQueueAttributes`, and with `InvalidParameterValue` on `CreateQueue`. A value an earlier Floci version stored
stays in effect, and a stack that rolls an update back puts it back.

`CreateQueue` for a queue that exists returns it when the attributes and tags it names are those of the queue, and fails
with `QueueAlreadyExists` naming the first that differs. A request without tags is taken whatever tags the queue has.
Two policies are the same when they differ only in a `Sid` or `Id`, in the order of a list, in a list of one against its
member, or in an account number against that account's root ARN.

A queue has 50 tags at most, those AWS services add not counted. A key has 1 to 128 characters and a value 256 at
most.

`MaximumMessageSize` defaults to `1048576` bytes, the AWS default and maximum since August 2025, when AWS raised both from `262144`. `CreateQueue` and `SetQueueAttributes` reject values outside 1024 to 1048576 with `InvalidAttributeValue`; raising `FLOCI_SERVICES_SQS_MAX_MESSAGE_SIZE` above the AWS maximum raises that accepted ceiling with it. Lowering the variable below 1048576 only changes the default a new queue receives: the accepted ceiling stays at the AWS maximum, so a queue can still be set to `1048576` explicitly.

`DelaySeconds` must be 0 to 900, both on a message and as a queue attribute: `SendMessage` rejects other values with `InvalidParameterValue` (in `SendMessageBatch` only that entry fails), and `CreateQueue` and `SetQueueAttributes` reject them with `InvalidAttributeValue`. As queue attributes, `VisibilityTimeout` must be 0 to 43200 and `ReceiveMessageWaitTimeSeconds` 0 to 20, and both calls reject a value outside that range, or one that is not an integer, with `InvalidAttributeValue`. `ReceiveMessage` and `ChangeMessageVisibility` reject a `VisibilityTimeout` outside 0 to 43200 with `InvalidParameterValue`.

A message body may hold only the [characters SQS allows](https://docs.aws.amazon.com/AWSSimpleQueueService/latest/APIReference/API_SendMessage.html#SQS-SendMessage-request-MessageBody). `SendMessage` refuses any other with `InvalidMessageContents`, naming the first one, after the size checks and before `DelaySeconds`. In `SendMessageBatch` only that entry fails. Messages that other services send to a queue go through the same check.

A message attribute with no `DataType`, with a `DataType` whose base type (the part before the first `.`) is not `String`, `Number` or `Binary`, with no value, with an empty `StringValue` or `BinaryValue`, or with a `BinaryValue` that is not base64 is rejected by `SendMessage` with `InvalidParameterValue` on both the JSON and query protocols. So is one whose name begins with `AWS.` or `Amazon.` in any case, one of type `Number` whose value is no number, and one of type `String` with a character XML 1.0 does not allow. The base type match is case-sensitive, so `Number.int` is accepted while `number` is not, and a `DataType` such as `.` that starts with a period is rejected because its base type is empty. In `SendMessageBatch` only the entry carrying that attribute fails; the other entries are sent. The entry still counts toward the batch payload total, so a batch over the batch payload limit fails whole with `BatchRequestTooLong` even when the excess comes from that entry.

A send to a FIFO queue needs a `MessageGroupId`, and a `MessageDeduplicationId` unless the queue has `ContentBasedDeduplication`. Each holds 1 to 128 letters, digits and punctuation characters. An empty `MessageDeduplicationId` is refused too, also with `ContentBasedDeduplication`. `SendMessage` refuses a missing or empty `MessageGroupId` with `MissingParameter` and the rest with `InvalidParameterValue`. In `SendMessageBatch` one such entry fails the whole request with `InvalidParameterValue`: no entry is sent, and none of its deduplication IDs counts as used. AWS was recorded doing so for a missing ID and an empty `MessageDeduplicationId`; that it also does for an ID that is too long or has other characters is inferred. Messages that other services send to a FIFO queue go through the `SendMessage` checks.

For FIFO queues, the JSON error body uses these `__type` values.

- When `SendMessage` omits `MessageGroupId`, the type is `com.amazon.coral.service#MissingRequiredParameterException`. The Query error code stays `MissingParameter`.
- When `SendMessage` or a `SendMessageBatch` entry omits a required `MessageDeduplicationId`, the type is `com.amazon.coral.service#InvalidParameterValueException`. The same type applies when `SendMessage` sets `DelaySeconds` from 1 to 900 or supplies a `MessageDeduplicationId` longer than 128 characters. The Query error code stays `InvalidParameterValue`.

On a standard queue, omit `MessageDeduplicationId`. Earlier Floci versions ignored it. `SendMessage` now returns
`InvalidParameterValue`. `SendMessageBatch` puts only the entry with that ID in `Failed` and sends the valid entries.
An empty ID counts as none there, since what AWS answers to it is not recorded. Messages already stored keep their IDs.
You can still use `MessageGroupId` for fair queues. Floci does not yet refuse an empty or malformed group ID on a
standard queue as AWS does.

`CreateQueue` and `SetQueueAttributes` refuse a `RedrivePolicy` AWS refuses. One that is not a JSON object fails with `InvalidAttributeValue`. One that lacks `maxReceiveCount` or `deadLetterTargetArn`, whose `maxReceiveCount` is an integer outside 1 to 1000, whose `deadLetterTargetArn` is not an ARN or names something other than an SQS queue, or whose dead-letter queue does not exist, is in another Region, or is not of the same type (standard or FIFO) as the source queue, fails with `InvalidParameterValue`. `maxReceiveCount` may be a number or a string, and an empty `RedrivePolicy` removes the stored one. Floci still accepts a policy with a `maxReceiveCount` that is not an integer, or a `deadLetterTargetArn` that is `null`.

A dead-letter queue's `RedriveAllowPolicy` decides which queues may name it. `denyAll` lets none, `byQueue` only the ones in `sourceQueueArns`, and `allowAll`, like no policy, every queue of the same account and Region, the only ones that can use it at all. A queue it does not allow gets `InvalidParameterValue` from `CreateQueue` and `SetQueueAttributes`, also when it names itself; it is then held to the policy the same request gives it, if any. A source that already named the queue keeps its `RedrivePolicy` when the queue stops allowing it, also when a stack update that took it off is rolled back, but its messages stay in the source and are delivered past `maxReceiveCount` until it is allowed again. `StartMessageMoveTask` does not look at the policy.

A `RedriveAllowPolicy` that is not a JSON object, has another `redrivePermission`, or gives `sourceQueueArns` as something other than a list of strings fails with `InvalidAttributeValue`. `byQueue` without an ARN or with more than 10, and an ARN with another permission, fail with `InvalidParameterValue`. An empty value removes the policy. A queue saved by an earlier Floci version with a policy that has none of the three permissions lets no further queue in until its policy is set again, and still takes the messages of the queues that name it already.

A `maxReceiveCount` sent as a string, such as `"3"`, reads back from `GetQueueAttributes` as the number `3`, as on AWS. Terraform compares the two and times out on a string, so give it a number. A queue saved with a string by an earlier Floci version keeps returning the string until its `RedrivePolicy` is set again.

A receive that finds a message already received `maxReceiveCount` times from that queue moves it to the dead-letter queue instead of returning it. The move is not counted, so `ApproximateReceiveCount` is one more than `maxReceiveCount` on the first read from the dead-letter queue. The count goes on across queues, while each queue compares its own `maxReceiveCount` with its own receives, so a dead-letter queue with a `RedrivePolicy` delivers a message as often as its policy allows. `StartMessageMoveTask` starts the count over.

A message a redrive policy moved carries `DeadLetterQueueSourceArn`, the ARN of the queue it was moved from, which `ReceiveMessage` returns when asked for it or for `All`. Lambda event source mappings and Pipes pass it on in the record's `attributes`. A message sent straight to the dead-letter queue has none, which includes the failures SNS and Lambda send there, and neither has one that an earlier Floci version moved. `StartMessageMoveTask` removes it.

`ListMessageMoveTasks` returns only the most recent task unless `MaxResults` asks for up to 10, and refuses a `MaxResults` outside 1 to 10 with `InvalidParameterValue`. A `SourceArn` that names a queue that does not exist gets `ResourceNotFoundException`, as it does from `StartMessageMoveTask`. A task has a `TaskHandle` only while it is `RUNNING`, and a `MaxNumberOfMessagesPerSecond` only if `StartMessageMoveTask` was given one.

A message moved from a FIFO queue to its dead-letter queue gets its `MessageId` as its `MessageDeduplicationId`, in place of the ID it was sent with, and keeps its `MessageId` and `MessageGroupId`. The move is not checked against the dead-letter queue's deduplication interval, so messages sent under one deduplication ID more than five minutes apart all arrive. `StartMessageMoveTask` gives the message a new `MessageId` and leaves its `MessageDeduplicationId` as it is. A message an earlier Floci version moved keeps the ID it was sent with.

`SqsManagedSseEnabled` is `true` for a queue with no `KmsMasterKeyId`, matching AWS, and `false` once a KMS key is set. It is derived on read rather than stored, so clearing `KmsMasterKeyId` returns the queue to `true`, unless you set `SqsManagedSseEnabled` yourself, in which case your value stands. AWS does not document the cleared-key case crisply, so that behaviour is Floci's choice rather than a copied one. `CreateQueue` on an existing name compares requested attributes against these reported values, so asking for `SqsManagedSseEnabled=false` on a queue that reports `true` fails with `QueueAlreadyExists` (`QueueNameExists` over JSON), naming the attribute. Tags that differ from the queue's fail the same way, while a request without tags returns the queue.

`AWS::SQS::QueuePolicy` installs its resolved `PolicyDocument` on every URL in `Queues`.
Updates keep the resource's `Ref` and `Fn::GetAtt Id`, apply the new document, and remove the policy
from targets dropped from the list, unless [another resource of the stack has one for
them](cloudformation.md#several-policies-for-one-queue-topic-or-principal). A failed write or later
stack-update failure restores the previous policies and target list. Deleting the policy resource
detaches its policies, with the same exception, without deleting the queues; an already-deleted queue
is tolerated, while other cleanup errors fail deletion.

## Queue tags

A queue has up to 50 tags. A key holds 1 to 128 characters and does not start with `aws:` in any letter case, and a value holds up to 256. `CreateQueue` and `TagQueue` refuse other tags with `InvalidParameterValue` and store none of the request's, and `TagQueue` without tags fails with `MissingParameter`. `UntagQueue` refuses an empty key and one over 128 characters with `InvalidParameterValue`, and removes nothing then. A stack whose `Tags` the queue refuses fails.

A queue saved with other tags by an earlier Floci version keeps them, and you can still remove them. A standard queue saved with `ContentBasedDeduplication` keeps it too, and a stack that declares it unchanged can still be updated.

## Message Retention

A message older than the queue's `MessageRetentionPeriod` is no longer returned or counted, including a message in flight. A shorter period applies to messages already in the queue. A message moved to a FIFO dead-letter queue, or moved by `StartMessageMoveTask`, starts its retention period over. A message moved to a standard dead-letter queue keeps its original enqueue time. Expired messages are freed from memory and storage every 60 seconds.

`CreateQueue` and `SetQueueAttributes` reject a `MessageRetentionPeriod` outside 60 to 1209600 seconds with `InvalidAttributeValue`.

## CloudWatch Metrics

Floci publishes the `AWS/SQS` metrics of every active queue to CloudWatch once a minute, on the single `QueueName` dimension, as SQS does. Each publication runs just after a minute boundary and is stamped with the minute that ended, so a call counts in the minute it was made. Alarms, `GetMetricData`, `GetMetricStatistics` and `ListMetrics` see them with no `PutMetricData`. A queue is active while it holds a message, and for six hours after `CreateQueue`, `SendMessage`, `ReceiveMessage`, `DeleteMessage`, `ChangeMessageVisibility`, `PurgeQueue`, `GetQueueAttributes` or `SetQueueAttributes` on it, batch forms included. Publication stops when `FLOCI_SERVICES_SQS_CLOUDWATCH_METRICS_ENABLED` is `false` or the CloudWatch Metrics service is disabled.

| Metric | Unit | Samples each minute |
|---|---|---|
| `ApproximateNumberOfMessagesVisible` | `Count` | One |
| `ApproximateNumberOfMessagesNotVisible` | `Count` | One |
| `ApproximateNumberOfMessagesDelayed` | `Count` | One |
| `ApproximateAgeOfOldestMessage` | `Seconds` | One, `0` for an empty queue |
| `NumberOfMessagesSent` | `Count` | One per sent message, plus a zero |
| `NumberOfMessagesReceived` | `Count` | One per `ReceiveMessage` call that returned messages, valued at their number, plus a zero |
| `NumberOfEmptyReceives` | `Count` | One per `ReceiveMessage` call that returned none, plus a zero |
| `NumberOfMessagesDeleted` | `Count` | One per delete with a valid receipt handle, repeats included, plus a zero |
| `SentMessageSize` | `Bytes` | One per sent message, none in a minute without sends |
| `ApproximateNumberOfGroupsWithInflightMessages` | `Count` | FIFO only: one |
| `NumberOfDeduplicatedSentMessages` | `Count` | FIFO only: one per send, `1` when it was deduplicated, plus a zero |

These match what AWS publishes. A deduplicated FIFO send still counts in `NumberOfMessagesSent`, and a message a redrive policy moves to a dead-letter queue does not. `ApproximateAgeOfOldestMessage` counts a message moved to a FIFO dead-letter queue or by `StartMessageMoveTask` from the move.

Known differences: a `SendMessageBatch` or `DeleteMessageBatch` call adds one sample per entry where AWS adds one per call, so `Sum` matches while `SampleCount`, `Average`, `Minimum` and `Maximum` can differ. A message in a standard dead-letter queue keeps its original send time for its age, where AWS counts from the move, and a standard-queue message received three times or more still counts toward the age, where AWS leaves it out until it is deleted. Floci keeps these datapoints for the 15 days AWS keeps one-minute data and then drops them, where AWS goes on serving them at 5 minute and 1 hour resolution, and drops the oldest sooner once an account holds more `AWS/SQS` datapoints than the [metric store ceiling](cloudwatch.md#metric-storage). The fair-queue metrics (`ApproximateNumberOfNoisyGroups` and the `InQuietGroups` variants) are not published, and the delay of up to 15 minutes AWS has before a newly active queue reports is not reproduced.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_SQS_ENABLED` | `true` | Enable or disable the service |
| `FLOCI_SERVICES_SQS_DEFAULT_VISIBILITY_TIMEOUT` | `30` | Default message visibility timeout (seconds) |
| `FLOCI_SERVICES_SQS_MAX_MESSAGE_SIZE` | `1048576` | Maximum message size in bytes (1 MiB) |
| `FLOCI_SERVICES_SQS_CLEAR_FIFO_DEDUPLICATION_CACHE_ON_PURGE` | `false` | When `true`, `PurgeQueue` also clears the FIFO deduplication cache for the queue and any SNS FIFO topics subscribed to it |
| `FLOCI_SERVICES_SQS_RECEIPT_HANDLE_SECRET` | `local-emulator-secret` | HMAC secret that signs receipt handles, so a handle that was edited or built by hand is rejected |
| `FLOCI_SERVICES_SQS_ENDPOINT_STRATEGY` | `floci` | Shape of the returned `QueueUrl`, see [Queue URL Format](#queue-url-format) |
| `FLOCI_SERVICES_SQS_CLOUDWATCH_METRICS_ENABLED` | `true` | Publish the `AWS/SQS` metrics of active queues to CloudWatch once a minute, see [CloudWatch Metrics](#cloudwatch-metrics) |

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

# Create a standard queue
aws sqs create-queue --queue-name orders --endpoint-url $AWS_ENDPOINT_URL

# Create a FIFO queue
aws sqs create-queue \
  --queue-name orders.fifo \
  --attributes FifoQueue=true \
  --endpoint-url $AWS_ENDPOINT_URL

# Send a message
QUEUE_URL="$AWS_ENDPOINT_URL/000000000000/orders"
aws sqs send-message \
  --queue-url $QUEUE_URL \
  --message-body '{"event":"order.placed","id":"abc123"}' \
  --endpoint-url $AWS_ENDPOINT_URL

# Receive messages
aws sqs receive-message \
  --queue-url $QUEUE_URL \
  --max-number-of-messages 10 \
  --endpoint-url $AWS_ENDPOINT_URL

# Delete a message (replace RECEIPT_HANDLE with the value from ReceiveMessage)
aws sqs delete-message \
  --queue-url $QUEUE_URL \
  --receipt-handle "RECEIPT_HANDLE" \
  --endpoint-url $AWS_ENDPOINT_URL

# Set up a dead-letter queue
DLQ_ARN=$(aws sqs get-queue-attributes \
  --queue-url $AWS_ENDPOINT_URL/000000000000/orders-dlq \
  --attribute-names QueueArn \
  --query Attributes.QueueArn \
  --output text \
  --endpoint-url $AWS_ENDPOINT_URL)

aws sqs set-queue-attributes \
  --queue-url $QUEUE_URL \
  --attributes "{\"RedrivePolicy\":\"{\\\"deadLetterTargetArn\\\":\\\"$DLQ_ARN\\\",\\\"maxReceiveCount\\\":3}\"}" \
  --endpoint-url $AWS_ENDPOINT_URL
```

## Queue URL Format

```
http://localhost:4566/000000000000/<queue-name>
```

`CreateQueue`, `GetQueueUrl`, `ListQueues` and `ListDeadLetterSourceQueues` return the queue URL under Floci's own endpoint by default, `<FLOCI_BASE_URL>/<account>/<queue-name>`.

Set `FLOCI_SERVICES_SQS_ENDPOINT_STRATEGY=aws` to get the form AWS returns instead.

```
https://sqs.<region>.amazonaws.com/000000000000/<queue-name>
```

The region is the one the request was signed for, and the host carries that region's partition DNS suffix, so a queue in `cn-north-1` is reported as `https://sqs.cn-north-1.amazonaws.com.cn/...`. Use it for tooling that parses or compares queue URLs against the AWS form. Most SDKs send requests to the endpoint you configured and take only the path from the URL. Clients that send requests to the host in the returned URL, such as the AWS SDK for Java 1.x, need the default `floci` setting or DNS that points the `sqs.<region>` host at Floci.

Under either setting every form is accepted as input. That covers the AWS URL, the Floci URL, any other host whose path ends in `/<account>/<queue-name>`, and the bare queue name. A queue is stored by account and name, so a base URL with a path of its own, such as `http://localhost:4566/sqs`, keeps the same queues under either setting. Existing queues, persisted ones included, are reported in the form the current setting and base URL give.

Query clients such as Boto 2 can send signed `GET` requests to `/<account>/<queue-name>` (with an optional trailing slash), with `Action` and its parameters in the query string. The path supplies the queue URL for both authorization and dispatch. Header signatures and presigned requests are verified against the original URI. A Query request on `/queue/<region>/<account>/<queue-name>` returns `InvalidAddress` after signature verification. S3-signed object requests keep their S3 routing.

## Queue policies under IAM enforcement

`GetQueueUrl` accepts `QueueOwnerAWSAccountId` to look up a named queue in another account, in both Query and JSON requests. Without an owner it looks in the caller's account. With IAM enforcement enabled, a cross-account lookup requires both the caller's identity policy and the owner's queue policy to allow `sqs:GetQueueUrl` on the owner's queue ARN; an explicit deny still refuses the request. `CreateQueue` always creates in the caller's account.

With `floci.services.iam.enforcement-enabled` on, a queue's `Policy` attribute, written by
`SetQueueAttributes` or `AddPermission`, takes part in the decision as IAM's policy evaluation logic
describes. Within one account either the policy or the caller's identity policies can allow a call,
and an explicit `Deny` in either refuses it. The account's root can still replace a policy that
denies everyone: it calls `GetQueueUrl`, `GetQueueAttributes` and `SetQueueAttributes` past the
policy. A `QueueUrl` whose path names another account is a
cross-account call: the queue's policy and the caller's identity policies both have to allow it.

A queue's policy keeps each role or user its `Principal` element names by the principal's unique ID, and a role session
by its role's, as the IAM User Guide says of a role's ARN ("transforms to the role's unique principal ID when you save
the policy") and AWS's evaluation suite records for a queue whose policy names a
[deleted role](https://github.com/aws/aws-emulator-evaluation-suite/blob/f50b34c641b6bf6672ece25e44e6ac269475d276/behavioral/iam/check_session_of_a_deleted_role_against_resource_policies.py).
`GetQueueAttributes` shows the ARN IAM holds the principal under, and the ID (`AROA...`, `AIDA...`, or
`AROA...:<session name>`) once IAM holds it no more. A role or user made again under the same name is neither granted
nor denied by what the policy said of the one before: set the policy again to name the new one. A user renamed or moved
to another path goes on being named, under its new ARN. A policy set by an earlier Floci version names its principals
by their ARNs until it is set again.

`GetQueueUrl` and `CreateQueue` authorize the queue named by `QueueName`, including
legacy Query GET and POST requests and SDK JSON requests. An unrelated `QueueUrl`
does not select their authorization resource. Other queue operations continue to
authorize their `QueueUrl`.

A dead-letter queue redrive is checked as each action the Service Reference lists it as authorized by, on the queue
the [developer guide's](https://docs.aws.amazon.com/AWSSimpleQueueService/latest/SQSDeveloperGuide/sqs-configure-dead-letter-queue-redrive.html)
redrive permission steps group that action under ("Permissions for the DLQ (source queue)", "Permissions for
destination queue"):

- `StartMessageMoveTask` as `sqs:StartMessageMoveTask`, `sqs:ReceiveMessage`, `sqs:DeleteMessage` and
  `sqs:GetQueueAttributes` on the dead-letter queue its `SourceArn` names, and as `sqs:SendMessage` alone on the
  destination queue its `DestinationArn` names. AWS refuses a caller granted only `sqs:StartMessageMoveTask` on the
  dead-letter queue, naming `sqs:ReceiveMessage`, and so does Floci.
- `ListMessageMoveTasks` as `sqs:ListMessageMoveTasks` and `sqs:GetQueueAttributes` on the queue its `SourceArn`
  names.

A `SourceArn` or `DestinationArn` that names another Region or partition than the request's finds no queue, not the
queue of that name in the request's Region. A redrive policy whose `deadLetterTargetArn` names a queue of another
account or Region moves nothing: "The dead-letter queue must be in the same AWS account and Region as the source queue"
([Amazon SQS dead-letter
queues](https://docs.aws.amazon.com/AWSSimpleQueueService/latest/SQSDeveloperGuide/sqs-dead-letter-queues.html)).

`CancelMessageMoveTask` names its task by `TaskHandle` alone, so the dead-letter queue its actions are checked on is
not read yet, and it stays checked as `sqs:CancelMessageMoveTask` as before. A `StartMessageMoveTask` with no
`DestinationArn`, which moves the messages back to their original source queues, is not checked for
`sqs:SendMessage` on them. The KMS permissions the guide gives for an encrypted queue are checked, as the next
section says.

### The queue's KMS key

With IAM enforcement enabled, a call to a queue encrypted with a customer managed KMS key also needs the permissions
the [developer guide](https://docs.aws.amazon.com/AWSSimpleQueueService/latest/SQSDeveloperGuide/sqs-key-management.html)
gives for it: "the producer must have the kms:Decrypt and kms:GenerateDataKey permissions for the KMS key", and "the
consumer must have the kms:Decrypt permission for any KMS key that is used to encrypt the messages in the specified
queue".

| Operation | KMS permissions | On the key |
|-----------|-----------------|------------|
| `SendMessage`, `SendMessageBatch` | `kms:GenerateDataKey`, `kms:Decrypt` | the queue is encrypted with now |
| `ReceiveMessage` | `kms:Decrypt` | each key of the messages the receive returns |
| `StartMessageMoveTask`, the source queue | `kms:Decrypt` | each key of the messages the source holds |
| `StartMessageMoveTask`, the destination queue | `kms:GenerateDataKey`, `kms:Decrypt` | the destination is encrypted with now; with no `DestinationArn`, each queue the messages came from |

- Each request is checked against the caller's policies and the key's, with `kms:ViaService` naming
  `sqs.<Region>.amazonaws.com` and `aws:CalledVia` naming `sqs.amazonaws.com`. A batch is checked once. The request
  carries the encryption context `aws:sqs:arn`, the queue's ARN, so a `kms:EncryptionContext:aws:sqs:arn` condition
  matches it. The AWS guides do not name the encryption context key SQS sends, so `aws:sqs:arn` is Floci's choice and
  is not verified against AWS.
- A refusal is answered as `KMS.AccessDeniedException` (`KmsAccessDenied` over JSON), the code the
  [troubleshooting page](https://docs.aws.amazon.com/AWSSimpleQueueService/latest/SQSDeveloperGuide/troubleshooting-access-denied.html)
  gives, naming the action and the key. A key that KMS no longer uses, disabled or pending deletion, refuses a send,
  the receive of a message under it and a message move task touching it as `KMS.DisabledException` or
  `KMS.KMSInvalidStateException`, with IAM enforcement on or off; a message refused on receive stays in the queue,
  visible. With IAM enforcement on, a
  key that KMS holds nothing under is refused as `KMS.NotFoundException`; with it off, a queue named after a key that
  does not exist still works.
- A receive is checked only when it returns a message, as SQS decrypts only what it returns. The keys of the messages
  waiting are checked before the receive takes any of them, so a refused caller takes nothing; a poll that waits and
  then returns a message sent meanwhile is checked on the message it returns, which is put back, visible, when the
  caller is refused. A queue with no message to return asks KMS for nothing.
- A message move task is checked before it starts and moves nothing when a check fails. The source's check names every
  key of the messages it holds, in flight or delayed too, since the task reads them all; the destination is checked as
  a send. The permissions are the guide's redrive steps: the source needs `kms:Decrypt` on "any KMS key that is used to
  encrypt the messages", the destination `kms:GenerateDataKey` and `kms:Decrypt` on its key. A queue that is not
  encrypted with a customer managed key, or has no message under one, asks for nothing.
- A message keeps the key it was sent under when the queue's key changes: "existing messages encrypted with the old KMS
  key will remain encrypted with that key". A consumer is checked on the key of each message it receives, so a caller
  allowed on the new key only is refused while old messages wait. A message in flight or delayed is not counted, since
  receiving does not decrypt it. A queue named by an alias is checked on the key the alias names at the time of the
  call.
- A data key is reused: "The data key reuse period defines the maximum duration for Amazon SQS to reuse the same data
  key" (`KmsDataKeyReusePeriodSeconds`, 60 to 86,400 seconds, 300 by default). SQS calls KMS again only when the period
  ends, so Floci checks a caller on the key when it sends or receives for the first time, and again once the queue's
  reuse period has passed. A permission removed meanwhile takes effect then. The guide says that principals "don't share
  data keys" and that the data key "is cached separately for encryption and for decryption": the period is kept for each
  caller, queue, key and direction. Only a granted call starts a period. The caller is the access key of the request, so
  two access keys of one user do not share a period, which is stricter than AWS.
- The AWS managed key `alias/aws/sqs` and SQS-owned encryption (`SqsManagedSseEnabled`) need no permission of a caller
  in the queue's account; an explicit Deny on the managed key still refuses the caller.
- A queue in another account is checked on the key's policy as for any cross-account use of a key: the caller's policies
  and the key's policy both have to allow it.
- `DeleteMessage`, `ChangeMessageVisibility` and `PurgeQueue` ask nothing of the key, because SQS does not decrypt for
  them.

Services that send to an encrypted queue for the account are checked on the key's policy naming the service, as the
guide's ["Configuring AWS KMS permissions"](https://docs.aws.amazon.com/AWSSimpleQueueService/latest/SQSDeveloperGuide/sqs-key-management.html)
sections ask of EventBridge, S3 and SNS (`kms:GenerateDataKey`, `kms:Decrypt`); the service's request is decided by the
key policy alone, with the source ARN and account the service sends for, and a data key SQS holds for a service is not
reused. A key that is disabled or pending deletion refuses the service as it refuses any send, with IAM enforcement on
or off, so nothing is delivered to the queue until the key is enabled again:

- S3 event notifications: `PutBucketNotificationConfiguration` refuses a queue whose key policy does not allow
  `s3.amazonaws.com`, and an event is not delivered to one that stops allowing it.
- EventBridge rule targets: a target with no role is checked on the key policy naming `events.amazonaws.com`, and one
  with a role on the role's policies, as for the other permissions it needs. The same holds for a dead-letter queue of
  the target. EventBridge's pages do not say which of the two AWS evaluates, so the role case is inferred. A queue that
  a subscriber of an EventBridge V2 bus targets, and its dead-letter queue, is checked as the role the subscriber
  delivers with.
- SNS subscriptions: delivery, the dead-letter queue and the confirmation message need the key policy to allow
  `sns.amazonaws.com`.
- API Gateway integrations: checked as the role the integration's credentials name, or as the caller where they pass it
  through.
- Lambda event source mappings: the function's execution role needs `kms:Decrypt`, as the
  [Lambda guide](https://docs.aws.amazon.com/lambda/latest/dg/services-sqs-configure.html) says. A mapping whose role
  is refused reads nothing and logs why. A message that arrives between that check and the receive is checked again
  as it is returned, and a refused one is put back with its receive not counted.
- Step Functions `SendMessage` tasks and EventBridge Scheduler targets send as the role the state machine or the
  schedule runs as, and are checked as that role, for a queue target and for the schedule's dead-letter queue as well
  as for the universal `sqs:sendMessage` target. Their AWS pages say nothing about KMS, so this is inferred from the
  role making the send.
- EventBridge Pipes: a pipe's queue target and its dead-letter queue are checked as the pipe's role. The Pipes pages
  give that role as the one the pipe makes its
  [enrichment and target calls](https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-pipes-event-target.html)
  as, and its [permissions page](https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-pipes-permissions.html)
  gives `sqs:SendMessage` on the dead-letter queue as a permission of the pipe's execution role. Neither page names a
  KMS action for a target or a dead-letter queue, so the check on the key is inferred from the role making the send. A
  refused target delivery fails as any other failed delivery does, and a batch the dead-letter queue's key refuses is
  dropped, as one the queue itself refuses is.
- EventBridge Pipes, the queue a pipe reads from: the pipe's role is checked for `kms:Decrypt` before it takes a
  message from a queue with a customer managed key, and again for a message that arrives meanwhile, which is put back.
  The Pipes [permissions page](https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-pipes-permissions.html) lists
  `sqs:ReceiveMessage`, `sqs:DeleteMessage` and `sqs:GetQueueAttributes` for an SQS source and no KMS action (it names
  `kms:Decrypt` only for a self managed Apache Kafka source), so this applies the guide's rule that a consumer needs
  `kms:Decrypt` to the pipe's role, which is inferred. A pipe whose role is refused reads nothing and logs why.
- Lambda asynchronous invoke: a queue named as the on-success or on-failure destination, or as the function's
  dead-letter queue, is checked as the function's execution role. The
  [Lambda guide](https://docs.aws.amazon.com/lambda/latest/dg/invocation-async-retain-records.html) gives
  `sqs:SendMessage` on a destination as a permission of the execution role and says, of a dead-letter queue or topic
  encrypted with a customer managed key, that "both your function's execution role and the key's resource-based
  policy" need the relevant permissions. It names no KMS action for an on-success or on-failure destination, so the
  same check there is inferred. A record the role may not send is logged and dropped.
- AWS IoT rule actions: an `sqs` action, and an `sqs` error action, is checked as the role its `roleArn` names. The
  IoT `sqs` rule action page (`sqs-rule-action.html`) says that for a queue encrypted with a customer managed key "the
  service must have permission to use the AWS KMS key on the caller's behalf" and points to this guide's key
  management section for the actions. It does not say whose permission that is, so taking it to be the action's role
  is inferred. An action the role may not make fails like any other failed action of the rule.

Not checked, because the AWS pages do not say what the caller needs: `StartMessageMoveTask`.

Not checked, because the sender passes no caller to the queue: the `OnFailure` destination of a Lambda event source
mapping on a stream or a table, which delivers a record's failure details to a queue. It sends with no role to check,
so a Deny on the queue's key does not stop it.

## Storage write failures

When the message backend reports a failed write, the queue retains its previously acknowledged
live contents and delivery state. Backends that serialize retained values receive detached message
snapshots, so compaction or an asynchronous flush cannot capture delivery changes that have not
been saved. Memory-only backends retain a separate list of the live message references without
deep-copying messages or attributes. The queue preserves the
backend's acknowledgement and flush policy. Moves between queues are not atomic.

## Persisted delivery state

With file-backed storage, delayed messages keep their absolute delivery deadline across
reloads. An in-flight message keeps its visibility deadline and receipt handle, so a FIFO
group remains blocked until that delivery is deleted or becomes visible again. A restart
does not begin a new delay or visibility period.

Older stored messages without these fields still load as visible messages. Delivery state
that an older version did not save cannot be reconstructed. Hybrid mode retains its
configured flush window; this does not add synchronous durability to hybrid storage.

### IAM resource tags

With IAM enforcement enabled, queue operations use the exact queue's stored tags
for `aws:ResourceTag` conditions. The lookup reads the ARN's account, Region and
partition and observes tag changes immediately, including for cross-account
requests. A matching tag does not replace the queue policy grant required for
cross-account access; another queue's tags cannot satisfy the target queue's
condition.
