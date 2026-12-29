# Kinesis

**Protocol:** JSON 1.1 (`X-Amz-Target: Kinesis_20131202.*`)
**Endpoint:** `POST http://localhost:4566/`

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `CreateStream` | Create a stream |
| `DeleteStream` | Delete a stream |
| `ListStreams` | List all streams |
| `DescribeStream` | Get stream details and shard info |
| `DescribeStreamSummary` | Lightweight stream description |
| `GetResourcePolicy` | Read the resource policy of a stream or consumer |
| `PutResourcePolicy` | Attach or replace the resource policy of a stream or consumer |
| `DeleteResourcePolicy` | Remove the resource policy of a stream or consumer |
| `RegisterStreamConsumer` | Register an enhanced fan-out consumer |
| `DeregisterStreamConsumer` | Remove a consumer |
| `DescribeStreamConsumer` | Get consumer details |
| `ListStreamConsumers` | List consumers for a stream |
| `SubscribeToShard` | Subscribe to a shard for enhanced fan-out |
| `AddTagsToStream` | Tag a stream |
| `RemoveTagsFromStream` | Remove tags |
| `ListTagsForStream` | List tags |
| `TagResource` | Add or update tags on a stream or consumer |
| `UntagResource` | Remove tags from a stream or consumer |
| `ListTagsForResource` | List tags on a stream or consumer |
| `StartStreamEncryption` | Enable KMS encryption |
| `StopStreamEncryption` | Disable encryption |
| `SplitShard` | Split a shard into two |
| `MergeShards` | Merge two adjacent shards |
| `PutRecord` | Write a single record |
| `PutRecords` | Write up to 500 records |
| `GetShardIterator` | Get an iterator for reading |
| `GetRecords` | Read records from a shard |
| `ListShards` | - |
| `IncreaseStreamRetentionPeriod` | Increase retention up to 8760 hours (365 days) |
| `DecreaseStreamRetentionPeriod` | Decrease retention down to 24 hours |
| `EnableEnhancedMonitoring` | - |
| `DisableEnhancedMonitoring` | - |
| `UpdateStreamMode` | - |
| `UpdateMaxRecordSize` | - |
| `UpdateShardCount` | - |
| `UpdateStreamRecordDistributionStrategy` | Choose whether an on-demand stream places records by partition key |
| `UpdateStreamWarmThroughput` | Set the warm throughput of an on-demand stream |
<!-- floci:actions:end -->

## Encrypted Streams under IAM Enforcement

With [IAM enforcement](iam.md) on, a caller of a stream encrypted under a customer managed key also needs that key, as
the [developer guide](https://docs.aws.amazon.com/streams/latest/dev/permissions-user-key-KMS.html) says:

| Operation | Needed on the stream's key |
|---|---|
| `PutRecord`, `PutRecords` | `kms:GenerateDataKey` |
| `GetRecords`, `SubscribeToShard` | `kms:Decrypt` |

The request is decided against the caller's policies and the key's, with `kms:ViaService` naming Kinesis's endpoint and
the stream's ARN as `kms:EncryptionContext:aws:kinesis:arn`. A refused caller gets `KMSAccessDeniedException`, a call on
a stream whose key is disabled `KMSDisabledException`, one whose key is pending deletion `KMSInvalidStateException`,
and one whose key no longer exists `KMSNotFoundException`. The default key, `alias/aws/kinesis`, needs no permission. With enforcement off nothing is checked, a disabled key
included.

A `GetRecords` is checked on the stream its `ShardIterator` reads, and on the one its `StreamARN` names if it gives
one.

Not checked: the key of a stream another service reads or writes with a role, such as a Lambda event source mapping or a
pipe.

## Stream Listing

`ListStreams` returns sorted `StreamNames`, with at most 100 names per page by default.
`Limit` accepts integers from 1 to 10000, but values above 100 still return at most 100 names.
When `HasMoreStreams` is true, pass the last returned name as `ExclusiveStartStreamName`
to continue. Truncated pages also return `NextToken`, which CLI and SDK paginators can send
back without an `ExclusiveStartStreamName`. Tokens are scoped to this operation and region,
use the same configurable lifetime as `ListShards` tokens (see the TTL setting below),
and remain usable if the cursor stream is deleted.
Each page also returns `StreamSummaries`, one entry per name in `StreamNames` and in the same
order, with `StreamName`, `StreamARN`, `StreamStatus`, `StreamModeDetails` and
`StreamCreationTimestamp`.

## DescribeStream Shard Paging

`DescribeStream` describes at most 100 shards per call. `Limit` caps the page, and values above 100
still return at most 100 shards. When `HasMoreShards` is true, pass the last returned `ShardId` as
`ExclusiveStartShardId` to continue: the next page starts with the shard whose ID immediately
follows it. Shard IDs are ordered, so the resume point is a shard ID comparison and `DescribeStream`
itself returns no token. Use `ListShards` when a token based walk of the shard list is needed.

## ListShards Start and Filters

`ListShards` starts with the shard whose ID immediately follows `ExclusiveStartShardId`, or the
`ShardId` of a `ShardFilter` of type `AFTER_SHARD_ID`, and with the first shard of the stream when
neither is given. A `ShardFilter` of type `AT_LATEST` lists only the open shards. The trim horizon and
timestamp filter types (`AT_TRIM_HORIZON`, `FROM_TRIM_HORIZON`, `AT_TIMESTAMP`, `FROM_TIMESTAMP`) are
not applied yet and list every shard.

## Local Inspection Endpoints

These endpoints are Floci-local read-only helpers for the UI and tests. AWS SDK
traffic should continue to use the JSON 1.1 Kinesis API on `/`.

| Endpoint | Description |
|---|---|
| `GET /_aws/kinesis/streams` | List streams in the resolved region with shard, mode, tag, and record counts |
| `GET /_aws/kinesis/records?StreamName=<name>` | Peek up to 100 stream records with shard attribution without consuming them |
| `GET /_aws/kinesis/records?StreamName=<name>&Limit=<n>` | Peek up to `n` records, capped at 1000 |
| `GET /_aws/kinesis/records?StreamName=<name>&ShardId=<id>` | Peek records for one shard |

## Stream Addressing

Most actions accept either `StreamName` or `StreamARN` to identify a stream. When both are provided, `StreamName` takes precedence. `CreateStream` only accepts `StreamName`.

A stream that does not exist answers `ResourceNotFoundException` with the message
`Stream <name> under account <account> not found.` on every action but `GetShardIterator`, which names the shard. A
missing shard or consumer is worded per action, as on AWS.

```bash
# By name
aws kinesis describe-stream --stream-name events --endpoint-url $AWS_ENDPOINT_URL

# By ARN
aws kinesis describe-stream --stream-arn arn:aws:kinesis:us-east-1:000000000000:stream/events --endpoint-url $AWS_ENDPOINT_URL
```

## Record Distribution and Warm Throughput

An on-demand stream has two settings of its own, given to `CreateStream`, changed with their own
`Update` call and returned by `DescribeStreamSummary`. A provisioned stream refuses both, and a stream
that is switched to provisioned loses them.

- `RecordDistributionStrategy`: with `USER_PARTITION_KEY`, the default, a record needs a partition key,
  which chooses its shard. With `AUTO` the records go to the open shards in turn: the partition key is
  optional, and it and `ExplicitHashKey` are ignored. `GetRecords` returns the partition key a record was
  written with, and none for a record written without one.
- `WarmThroughputMiBps`: 0 to 10240. It is kept and reported as both the target and the current warm
  throughput, and changes neither the shards nor any limit. AWS takes it only in accounts that have
  `MinimumThroughputBillingCommitment` enabled. Floci does not have that account setting and takes it in
  every account.

## Shard Iterators

`GetShardIterator` supports all five iterator types: `TRIM_HORIZON`, `LATEST`, `AT_SEQUENCE_NUMBER`, `AFTER_SEQUENCE_NUMBER`, `AT_TIMESTAMP`.

A `LATEST` iterator is positioned at the shard tip at the moment the iterator is created, matching AWS: records written after the iterator was obtained are returned, records written before are not. This supports the standard tailing pattern: obtain a `LATEST` iterator, trigger the action that produces the record, then poll `GetRecords` following `NextShardIterator`.

A closed shard returns a JSON null `NextShardIterator` on its final page, including
when that page contains records. Earlier pages keep their continuation iterator.
Only the terminal page includes `ChildShards`: each direct child's ID, all of its
parent IDs and its hash-key range. A caught-up open shard keeps a non-null iterator.
Consumers should process the final records before stopping at the null iterator.

The internal Pipes and Firehose readers retain a sequence cursor after the final
record to avoid replaying a terminal batch. Firehose commits that cursor only after
delivery succeeds; its unflushed buffer remains in memory. Pipes keeps its existing
advance-before-delivery policy and first-shard polling limitation; child scheduling
and full lineage orchestration are not implemented.

## Record Retention

A stream's retention period (default 24 hours, `IncreaseStreamRetentionPeriod`/`DecreaseStreamRetentionPeriod` up to 8760 hours) is enforced: a record older than the current retention period is not returned by `GetRecords` or the `GET /_aws/kinesis/records` inspection endpoint, and is actually removed from memory rather than merely hidden. Expiry is checked lazily on each stream's next `PutRecord`/`PutRecords` or read after a record ages out; there is no scheduled sweep. After `DecreaseStreamRetentionPeriod`, records outside the new window are inaccessible from the next put or read, in line with AWS making them inaccessible almost immediately. Shard iterators (including `NextShardIterator` continuation tokens and `LATEST`) resolve by sequence number, so they keep working correctly across pruning even if the exact record they were positioned at has since expired.

## Record Routing

`PutRecord` and `PutRecords` honor `ExplicitHashKey` when it is provided. The
value must be a decimal integer in the Kinesis hash-key space, and records are
written to the open shard whose `HashKeyRange` contains that value.

Without `ExplicitHashKey`, Kinesis takes the MD5 digest of the partition key's
UTF-8 bytes as an unsigned 128-bit integer. Floci writes to the open shard whose
`HashKeyRange` contains that value, including after a split or merge. Closed
historical shards are never selected. Untouched legacy streams whose open root
shards all persisted the full hash span are repartitioned before selection.
Other overlapping stored ranges are rejected rather than rewriting existing
child ranges or records.

## Shard Scaling (UpdateShardCount)

Stream creation and control-plane updates normally report `ACTIVE` immediately. Set
`FLOCI_SERVICES_KINESIS_CREATING_DELAY_MILLIS` or
`FLOCI_SERVICES_KINESIS_UPDATING_DELAY_MILLIS` to test clients that wait for a stream
to become active or retry a conflicting update. During a `CREATING` window,
`PutRecord` and `PutRecords` reject writes until the stream becomes active. During an
`UPDATING` window, reads and record writes remain available, but another split,
merge, scaling, mode, size, encryption, retention, or stream-tag change returns
`ResourceInUseException`. Tag and retention changes also reject a `CREATING` stream.
The window is evaluated on
read from a stored deadline set when the change begins, so a slow synchronous write
can consume some or all of a very small window before the call returns. Resharding
does not defer the shard change.

`UpdateShardCount` enforces the documented default limits: at most double the current
open shard count per call, at most ten calls per rolling 24-hour period per stream, a
10000-shard ceiling, and the asymmetric rule that a stream already above 10000 shards can
only move to a target strictly below it.

The minimum bound (`TargetShardCount` cannot go below half the current open shard count)
rounds up for an odd current count, so `current=5` accepts `target=3` but rejects
`target=2`. AWS's documentation says only "below half" with no stated rounding, so which
direction an odd count rounds is Floci's own call rather than observed AWS behavior; this
is the more conservative reading (fewer shards allowed, not more).

AWS also documents a separate 10 TPS call-rate limit on this action ("Make over 10 TPS.
TPS over 10 will trigger the LimitExceededException"), independent of the ten-calls-per-24h
limit above. Floci does not simulate real-time request throttling for this or any other
action, so that limit is intentionally unenforced here.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_KINESIS_ENABLED` | `true` | Enable or disable the service |
| `FLOCI_SERVICES_KINESIS_CREATING_DELAY_MILLIS` | `0` | Optional `CREATING` status window after `CreateStream` |
| `FLOCI_SERVICES_KINESIS_UPDATING_DELAY_MILLIS` | `0` | Optional `UPDATING` status window after a stream change |
| `FLOCI_SERVICES_KINESIS_LIST_SHARDS_NEXT_TOKEN_TTL_MILLIS` | `300000` | Lifetime of `ListShards` and `ListStreams` `NextToken` values in milliseconds. Lower it to exercise `ExpiredNextTokenException` without waiting |

## Enhanced Fan-Out (EFO)

`SubscribeToShard` uses a snapshot-and-close model: the server returns one batch
of records as a binary EventStream response and closes the connection. For a
nonterminal batch, use `ContinuationSequenceNumber` from the last delivered record
when resubscribing. At a closed shard's end, the event includes the same direct
`ChildShards` metadata and omits `ContinuationSequenceNumber`, even when it includes
final records. This remains a snapshot response rather than a long-lived
subscription. All five `StartingPosition` types are supported: `TRIM_HORIZON`,
`LATEST`, `AT_SEQUENCE_NUMBER`, `AFTER_SEQUENCE_NUMBER`, `AT_TIMESTAMP`.

```bash
export AWS_ENDPOINT_URL=http://localhost:4566
STREAM=my-stream

# Register a consumer
aws kinesis register-stream-consumer \
  --stream-arn $(aws kinesis describe-stream --stream-name $STREAM \
      --query StreamDescription.StreamARN --output text) \
  --consumer-name my-consumer

# Subscribe (AWS CLI streams events to stdout)
aws kinesis subscribe-to-shard \
  --consumer-arn <consumer-arn> \
  --shard-id shardId-000000000000 \
  --starting-position Type=TRIM_HORIZON
```

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

# Create a stream
aws kinesis create-stream \
  --stream-name events \
  --shard-count 2 \
  --endpoint-url $AWS_ENDPOINT_URL

# Put a record
aws kinesis put-record \
  --stream-name events \
  --partition-key "user-123" \
  --data '{"event":"page_view","page":"/home"}' \
  --endpoint-url $AWS_ENDPOINT_URL

# Get a shard iterator
SHARD_ID=$(aws kinesis describe-stream \
  --stream-name events \
  --query 'StreamDescription.Shards[0].ShardId' --output text \
  --endpoint-url $AWS_ENDPOINT_URL)

ITERATOR=$(aws kinesis get-shard-iterator \
  --stream-name events \
  --shard-id $SHARD_ID \
  --shard-iterator-type TRIM_HORIZON \
  --query ShardIterator --output text \
  --endpoint-url $AWS_ENDPOINT_URL)

# Read records
aws kinesis get-records \
  --shard-iterator $ITERATOR \
  --endpoint-url $AWS_ENDPOINT_URL
```

## The stream's KMS key

With `floci.services.iam.enforcement-enabled` on, a put to or a read of a stream encrypted with a customer managed KMS
key also needs the permissions the
[developer guide](https://docs.aws.amazon.com/streams/latest/dev/permissions-user-key-KMS.html) gives for it: producers
"must have the `kms:GenerateDataKey` permission" and consumers "must have the `kms:Decrypt` permission". The stream's
key is the one `StartStreamEncryption` (or `CreateStream`) named: a key ID, an alias name or an ARN of a key or alias.

| Operation | KMS permission | On the key |
|-----------|----------------|------------|
| `PutRecord`, `PutRecords` | `kms:GenerateDataKey` | the stream's key |
| `GetRecords`, `SubscribeToShard` | `kms:Decrypt` | the stream's key |

- Each request is checked against the caller's policies and the key's, with `kms:ViaService` naming
  `kinesis.<Region>.amazonaws.com` and `aws:CalledVia` naming `kinesis.amazonaws.com`. A `PutRecords` batch is checked
  once. The request carries the encryption context `aws:kinesis:arn`, the stream's ARN, which the guide gives as the key
  policy condition `kms:EncryptionContext:aws:kinesis:arn`.
- A refusal is answered as `KMSAccessDeniedException`, the code the `PutRecord`, `PutRecords` and `GetRecords` pages
  give, with HTTP status 400, naming the action and the key. A key that KMS no longer uses, disabled or pending
  deletion, refuses a request as `KMSDisabledException` or `KMSInvalidStateException`, with IAM enforcement on or off,
  except for an EventBridge rule target, which is checked only with IAM enforcement on. With IAM enforcement on, a key
  that KMS holds nothing under is refused as `KMSNotFoundException`; with it off, a stream named after a key that does
  not exist still works.
- The AWS managed key `alias/aws/kinesis` needs no permission of a caller in the stream's account, as the guide says of
  the default service key; an explicit Deny on the managed key still refuses the caller.
- A stream encrypted with a key of another account is checked on the key's policy as for any cross-account use of a key:
  the caller's policies and the key's policy both have to allow it.
- Only the stream's current key is asked. Records put before a stream was encrypted, or under a key it has been moved
  off, are read under the current key's permissions, and with no check at all once encryption has been stopped.
  Every operation other than the four above asks nothing of the key.
  The AWS pages say that `StartStreamEncryption`, `StopStreamEncryption` and the key administration need KMS
  permissions of their own; Floci does not check those.
- The guide does not say whether a request answered from a data key Kinesis holds skips the caller's permissions, so
  every request is checked and a permission removed takes effect on the next one.

Callers that put records to, or read records from, an encrypted stream as a role are checked as that role, on the key's
policy and the role's own, as the guide's consumers (Amazon Managed Service for Apache Flink, AWS Lambda) are given
`kms:Decrypt` through their role. Each is listed with the AWS page that covers it:

| Caller | Checked as | AWS page |
|--------|------------|----------|
| API clients over JSON and CBOR | the signer | the guide's [user-generated KMS keys](https://docs.aws.amazon.com/streams/latest/dev/permissions-user-key-KMS.html) |
| API Gateway AWS integration | the integration's caller | the API Gateway AWS service integration page, which says nothing about KMS, so the caller is checked as it is on a direct call |
| Lambda event source mappings | the function's execution role (`kms:Decrypt`, once per poll) | the same guide page: "add the `kms:Decrypt` permission to the roles that these consumers use" |
| EventBridge Pipes, as source and as target | the pipe's role | the [Pipes permissions page](https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-pipes-permissions.html) says nothing about KMS for Kinesis, so this is inferred from the guide above |
| Redshift streaming ingestion | the external schema's `IamRole` (`kms:Decrypt`, once per refresh, after the role's Kinesis actions) | [Getting started with streaming ingestion](https://docs.aws.amazon.com/redshift/latest/dg/materialized-view-streaming-ingestion-getting-started.html): the policy it gives for an encrypted stream allows `kms:Decrypt` on the key |
| EventBridge rule targets | the target's `RoleArn` | the [EventBridge identity-based policies page](https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-use-identity-based.html) says nothing about KMS for Kinesis, so this is inferred from the guide above |
| IoT rule `kinesis` action | the action's `roleArn` (`kms:GenerateDataKey`) | the [Kinesis rule action](https://docs.aws.amazon.com/iot/latest/developerguide/kinesis-rule-action.html) page: "the service must have permission to use the AWS KMS key on the caller's behalf", with no KMS action named and no word on whose permission it is, so the role the action names is inferred, as for the SQS and SNS actions, and the action is the one a producer needs |
| Firehose delivery stream with a Kinesis source | the source's `RoleARN` (`kms:Decrypt`, once per poll) | the [Firehose encryption page](https://docs.aws.amazon.com/firehose/latest/dev/encryption.html) says only that "Kinesis Data Streams first decrypts the data and then sends it to Amazon Data Firehose", and the role policy in [Controlling access](https://docs.aws.amazon.com/firehose/latest/dev/controlling-access.html) has no KMS statement, so this is inferred from the guide above |
| CloudWatch Logs logical destinations and subscription filters to a stream | the `roleArn` of the destination or of the filter (`kms:GenerateDataKey`, at `PutDestination` or `PutSubscriptionFilter` and on each delivery) | the [Subscription filters](https://docs.aws.amazon.com/AmazonCloudWatch/latest/logs/SubscriptionFilters.html) role policy has no KMS statement, so this is inferred from the guide above |

Not checked, because the AWS page for the caller does not say what it needs of the key, or the caller writes as the
service:

| Caller | Page |
|--------|------|
| DynamoDB Kinesis streaming destinations | [Streaming to Kinesis](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/kds.html): writes as the service, and the page says only that the stream data is encrypted at rest |
| `ReceiveQueueRecords`, `ReceiveDeadLetterQueueRecords` | the guide lists them for Kinesis queues, which Floci does not implement |

## Resource policy configuration

`PutResourcePolicy`, `GetResourcePolicy`, and `DeleteResourcePolicy` store resource policy
documents on streams and registered consumers. Put replaces the document and Get preserves
its original string, including whitespace, while IAM holds every principal it names. Get on an
existing resource without a policy
returns `Policy: "{}"`; Delete without a policy returns `ResourceNotFoundException`.
The document must contain statements with valid Allow/Deny effects, principals, and actions.
The local size ceiling is 20,480 UTF-8 bytes, including submitted whitespace, as an
implementation interpretation of AWS's documented 20 KB limit. Action and principal
values cannot contain `*` wildcards, including `NotAction` and `NotPrincipal`.
Principal objects support only `AWS` account, user or role values; service,
federated, canonical-user and unknown principal types are rejected.
Rejected replacements preserve the previous document and do not migrate legacy rows.
This validates the supported policy structure, not the full IAM policy language or service
action catalog.

A policy keeps each role, user or role session its `Principal` elements name by the principal's
unique ID, as [a queue's policy does](sqs.md#queue-policies-under-iam-enforcement):
`GetResourcePolicy` shows the ID once IAM holds the principal no more, and a role or user made
again under the same name is neither granted nor denied by what the policy said of the one before.
A policy put by an earlier Floci version names its principals by their ARNs until it is put again.

The three policy APIs require the exact stream or consumer ARN in the caller's account,
Region, and partition. With IAM enforcement enabled, each API checks its own action on that ARN and
supports `aws:ResourceTag/<key>` conditions. Stream tags come from the stream; consumer tags
are retained from `RegisterStreamConsumer.Tags` and are not inherited from the parent.
Policies use the existing Kinesis storage mode. Memory, persistent, and WAL backends publish
a detached policy replacement atomically; hybrid retains its asynchronous disk durability.

Consumer registration validates the exact parent ARN, account and generation under the
stream lifecycle lock before publishing the consumer. Refusal does not adopt a foreign
legacy parent. Legacy tag lookups use stored ownership without migrating data, including
entries owned by nondefault accounts. A present scoped row takes precedence over a legacy
row even when ownership validation refuses it. This read boundary is not a transaction
covering both IAM evaluation and the subsequent service operation.

Deleting a stream removes its policies. Retained consumer records from an earlier stream
generation cannot receive policies or tags after recreating the same stream name:
`TagResource`, `UntagResource` and `ListTagsForResource` answer `ResourceNotFoundException`
for them, and IAM reads no `aws:ResourceTag` values from them. Consumer
registration and deregistration clear that consumer's prior policy before updating the
separate consumer store. These two stores do not share a transaction: if the consumer write
fails after policy removal, the previous consumer may remain without its policy. Legacy
account-key migration retains the existing storage migration semantics.

With IAM enforcement enabled, the policy of a stream or registered consumer is evaluated for
every signed request on it, as the Amazon Kinesis Data Streams Developer Guide describes
[resource-based policies](https://docs.aws.amazon.com/streams/latest/dev/controlling-access.html).
For a caller of the same account, a Deny in the policy refuses the request and an Allow that
names the caller is enough. For a caller of another account, both sides must allow: the
policy on the stream (or consumer) and the caller's own identity-based policies, and a Deny
on either side refuses the request. A stream or consumer that does not exist has no policy,
so a request of another account on it is refused. Floci's API serves the streams of the caller's
own account in the request's Region only: a `StreamARN` naming a stream of another account,
which its policy may have let past IAM, answers `ResourceNotFoundException`, and one of another
Region `InvalidArgumentException`, as on AWS. Neither ever acts on the stream of the same name in
the caller's account. A `GetRecords` is checked on the stream its `ShardIterator`
reads, and a `ListShards` that continues with a `NextToken` on the stream the token belongs to,
besides any stream the request names, so the policy of that stream counts for a request that
sends only the cursor. A `GetRecords` whose `StreamARN` names another stream than its
iterator reads is answered `InvalidArgumentException`. Channel resources are not included.
A stack sets the policy with [`AWS::Kinesis::ResourcePolicy`](cloudformation.md#resource-policy-types).

The reserved `StreamId` field is not used as a selector. IAM refusals retain the existing
protocol behavior: Java SDK CBOR requests receive HTTP 403, and JSON 1.1 requests receive
HTTP 400, both with `AccessDeniedException`.
