# Data Firehose

**Protocol:** JSON 1.1
**Endpoint:** `http://localhost:4566/`

Floci emulates Amazon Data Firehose for streaming data ingestion and delivery to S3, Redshift and HTTP endpoints.

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `CreateDeliveryStream` | Creates a new delivery stream |
| `UpdateDestination` | - |
| `StartDeliveryStreamEncryption` | - |
| `StopDeliveryStreamEncryption` | - |
| `DescribeDeliveryStream` | Returns metadata about a stream |
| `ListDeliveryStreams` | Lists all delivery streams |
| `DeleteDeliveryStream` | Deletes a delivery stream |
| `PutRecord` | Writes a single data record to the stream |
| `PutRecordBatch` | Writes multiple data records to the stream |
| `TagDeliveryStream` | - |
| `UntagDeliveryStream` | - |
| `ListTagsForDeliveryStream` | - |
<!-- floci:actions:end -->

## How it works

1. **Buffering**: Incoming records are buffered in memory.
2. **Automatic Flush**: Floci sends a buffer to its destination when either trigger of the stream's `BufferingHints` fires first, mirroring AWS's buffered delivery:
    - the buffered records reach `SizeInMBs` (default 5 MiB), or
    - `IntervalInSeconds` (default 300 s) has elapsed since the first buffered record. A background flusher checks this every `floci.services.firehose.tick-interval-seconds` (default 1 s).

    An emulator-only record-count trigger is also available for local dev: set `floci.services.firehose.flush-record-count` (env: `FLOCI_SERVICES_FIREHOSE_FLUSH_RECORD_COUNT`) to flush after that many buffered records — `1` gives LocalStack-style record-at-a-time delivery. Disabled by default (`0`) so delivery timing matches real AWS.

    Floci also attempts a final flush on shutdown. Deleting a delivery stream discards its pending records without flushing, matching real AWS.
3. **S3 format**: Buffered records are concatenated as bytes and delivered to the bucket configured in the S3 destination (`floci-firehose-results` if the stream has no destination configuration). The object is then compressed according to the destination's `CompressionFormat` and always stored with `Content-Type: application/octet-stream`, as AWS does.

    Known deviations from AWS in the delivery path:

    - **Record separator.** Floci appends a newline after any record that does not already end with one, so the delivered object is newline-delimited. Real AWS concatenates the record bytes verbatim and inserts no separator. Three records of `abc` are delivered as the 9 bytes `abcabcabc`, not as 12 bytes with separators. Producers that rely on the delimiter therefore work against Floci and not against AWS, which is why AWS's own guidance is to put the delimiter inside the record. The newline also breaks binary records, such as a processor that gzips each record into one member of a multi-member gzip object. Set `floci.services.firehose.append-record-newline` (env: `FLOCI_SERVICES_FIREHOSE_APPEND_RECORD_NEWLINE`) to `false` to concatenate records verbatim, as AWS does.
    - **Optional destination.** Floci accepts a delivery stream with no destination configuration at all, and one whose destination omits `BucketARN` or `RoleARN`; with no destination it delivers to `floci-firehose-results`. AWS requires exactly one complete destination: it answers `InvalidArgumentException` ("Exactly one destination configuration is supported for a Firehose") when none is given, and `ValidationException` ("Member must not be null") for a destination missing `bucketARN` or `roleARN`. The default bucket is a local-development convenience with no AWS equivalent.

### Changing the destination type

`UpdateDestination` can replace a stream's S3, HTTP endpoint or Redshift destination with one of another type, and so can
an update of a stack's delivery stream. As [on
AWS](https://docs.aws.amazon.com/firehose/latest/APIReference/API_UpdateDestination.html), nothing of the old destination is
merged into the new one, so an update that lacks a parameter the new type requires is refused with
`InvalidArgumentException`; the wording is Floci's. The destination ID stays, and buffered records go to the new
destination. A batch staged for a Redshift `COPY` that has not succeeded by then stays in the intermediate bucket and is
not loaded.

### Source record backup

With `S3BackupMode` set to `Enabled`, an extended S3 destination also writes the records as the producers sent them,
before any transformation or format conversion, to its `S3BackupConfiguration`, under that location's own bucket, prefix
and compression, as AWS [backs up all untransformed
records](https://docs.aws.amazon.com/firehose/latest/dev/data-transformation-source-record-backup.html). Records a
Lambda processor drops are in the backup too. `UpdateDestination` takes the location as `S3BackupUpdate` and can switch the backup on, but [not off
again](https://docs.aws.amazon.com/firehose/latest/APIReference/API_ExtendedS3DestinationUpdate.html).

Deviations from AWS: the backup has no buffer of its own, so it is written with each delivered batch and its
`BufferingHints` are only stored; and a backup write that fails is logged, without delivering the batch again, so that
batch has no backup copy. A mode of `Enabled` with no location is accepted and backs up nothing: the AWS pages do not say
how AWS answers it.

### Writing as the destination's role

With [IAM enforcement](iam.md) on, Firehose writes to a stream's own S3 destination as that destination's `RoleARN`, as
on AWS: the role must trust `firehose.amazonaws.com`, with a trust policy condition on `aws:SourceArn` matched against
the delivery stream ARN, `aws:SourceAccount` and `sts:ExternalId` against the stream's account, as a [role in AWS's
evaluation suite](https://github.com/aws/aws-emulator-evaluation-suite/blob/f50b34c641b6bf6672ece25e44e6ac269475d276/behavioral/firehose/check_update_destination_gzip_applies_to_records_delivered_after_it.py)
that Firehose delivers with asks for it; and its identity policies, permissions boundary, the account's SCPs and the
bucket's policy must allow `s3:PutObject` on each object written: the delivered data, a dynamic partition's object, a converted Parquet object and the error output
of a conversion or a transformation. A refused write delivers nothing, keeps the records buffered and tries again at
the next flush, as AWS retries a delivery S3 refuses. The [source record backup](#source-record-backup) is written as the
`RoleARN` of its own location in the same way, but a refused backup write only leaves that batch without a backup copy.
The destination bucket has to exist: Floci creates none for the
role. `floci-duck` converts a Parquet batch with a short-lived session that reaches only that batch's objects in the
staging bucket. A stream with no S3 destination of its own delivers nothing under enforcement: its records stay
buffered, since Floci's default `floci-firehose-results` is an ordinary bucket of the account that no role governs,
and AWS requires a destination. With enforcement off, no role is checked and such a stream writes to
`floci-firehose-results`.

What is delivered to a location, the destination's or the backup's, with a
[`KMSEncryptionConfig`](https://docs.aws.amazon.com/firehose/latest/APIReference/API_KMSEncryptionConfig.html) in its
`EncryptionConfiguration` is stored with SSE-KMS under that key, and otherwise as the bucket encrypts by default. A key
AWS KMS does not hold in the bucket's Region, or that is disabled, fails the delivery, with enforcement off too.

A location with a key, or a bucket whose default encryption is SSE-KMS, needs `kms:GenerateDataKey` on that key for the
role too, by the role's policies and the key's policy, as [the same
section](https://docs.aws.amazon.com/firehose/latest/dev/controlling-access.html#using-iam-s3) of the guide has it for
the role: a delivery whose role may not use the key is refused as one that may not write the object is.

Not changed yet under enforcement, as a follow-up: the writes to non-S3 destinations (OpenSearch, an HTTP endpoint,
Redshift's `COPY` itself) are not checked as a role.

### Running the transform and reading the schema as their roles

With [IAM enforcement](iam.md) on, a stream's [Lambda transform](#record-transformation) is invoked as the `RoleArn` of
its processor, which is the destination's `RoleARN` when the processor names none, and the Glue table of a [format
conversion](#data-format-conversion) is read as the `RoleARN` of its `SchemaConfiguration`. Each role must trust
`firehose.amazonaws.com` with the same trust policy conditions as an S3 destination's role, and be a role of the
stream's account. What it must be allowed is what [Controlling access with Amazon Data
Firehose](https://docs.aws.amazon.com/firehose/latest/dev/controlling-access.html) lists for it, as far as Floci makes
the call:

| Role | Must be allowed |
|---|---|
| The processor's | `lambda:InvokeFunction` on the function, version or alias `LambdaArn` names. A function of another account also has to allow the role in its own policy. |
| The schema's | `glue:GetTable` on the catalog, the database and the table. For a table whose columns come from the Schema Registry, `glue:GetSchemaVersion` on the registry and the schema. |

A batch whose role is refused is not retried and its records are not lost. The function does not run, or the table is
not read, and every record goes to the error output, as one that AWS could not transform or convert does, with the
error code and message of
[Monitor Amazon Data Firehose using CloudWatch
Logs](https://docs.aws.amazon.com/firehose/latest/dev/monitoring-with-cloudwatch-logs.html):

| Error output | Code | When |
|---|---|---|
| `processing-failed` | `Lambda.InvokeAccessDenied` | the role may not invoke the function |
| `processing-failed` | `Lambda.AssumeRoleAccessDenied` | Firehose cannot assume the role, or it does not exist |
| `format-conversion-failed` | `DataFormatConversion.AccessDenied` | Firehose cannot assume the role, or it may not read the table |
| `format-conversion-failed` | `DataFormatConversion.InvalidGlueRole` | the role does not exist |

The caller of `CreateDeliveryStream` and `UpdateDestination`, a stack's role included, needs `iam:PassRole` for both
roles, as for the destination's. Not asked, because Floci does not make the calls: the guide's
`lambda:GetFunctionConfiguration`, `glue:GetTableVersion` and `glue:GetTableVersions`. With enforcement off neither role
is checked.

### Reading a Kinesis stream source

With [IAM enforcement](iam.md) on, a delivery stream whose source is a Kinesis data stream reads it as the source's
`RoleARN`, as on AWS. The role must trust `firehose.amazonaws.com` with the same trust policy conditions as an S3
destination's role, and its identity policies, permissions boundary and the account's SCPs must allow
`kinesis:DescribeStream`, `kinesis:GetShardIterator` and `kinesis:GetRecords` on the stream, the actions of the
Kinesis-source role policy in [Controlling access with Amazon Data
Firehose](https://docs.aws.amazon.com/firehose/latest/dev/controlling-access.html) that a poll performs. That policy
also lists `kinesis:ListShards`, which Floci does not ask for because a poll never lists the stream's shards. A source
with no role is refused. A stream of another account is refused too, whatever the role allows, unless the stream's
resource policy allows the role as well (see [Kinesis](kinesis.md)); a Deny in that policy refuses a role of any
account. A refused
poll reads nothing and does not move the stream position, so the records wait in the stream and the next poll tries
again. With enforcement off the role is not checked.

CreateDeliveryStream checks a Kinesis source only for what the API model states: `KinesisStreamARN` and `RoleARN` are
both required, with the model's length and ARN pattern. It does not check at create that the stream exists or that the
role may read it, so a delivery stream can be created before the role's policies are; the role is checked when the
stream is read.

A source stream with a customer managed KMS key is also read as that role on the key: each poll asks whether the role
may use the stream's key for `kms:Decrypt`, on the role's own policies and the key's policy, as it does for any other
consumer of an [encrypted stream](kinesis.md#the-streams-kms-key). A refused poll reads nothing and does not move the
stream position, so the records wait in the stream and the next poll tries again. A key KMS cannot use (disabled, or
pending deletion) refuses the poll with IAM enforcement off as well. A source whose stream has no customer managed key
asks nothing of KMS.

The Firehose pages name no KMS permission for the source role: the Kinesis-source role policy in [Controlling access
with Amazon Data Firehose](https://docs.aws.amazon.com/firehose/latest/dev/controlling-access.html) lists only
`kinesis:DescribeStream`, `kinesis:GetShardIterator`, `kinesis:GetRecords` and `kinesis:ListShards`, and the
[encryption](https://docs.aws.amazon.com/firehose/latest/dev/encryption.html) page says only that Kinesis Data Streams
first decrypts the data and then sends it to Firehose. `kms:Decrypt` as the source role is inferred from the Kinesis
developer guide, which says to add the `kms:Decrypt` permission to the roles that a stream's consumers use.

## Server-side encryption

`CreateDeliveryStream` takes a `DeliveryStreamEncryptionConfigurationInput` as `StartDeliveryStreamEncryption` does, and
so does a stack's delivery stream. `DescribeDeliveryStream` shows it as `DeliveryStreamEncryptionConfiguration`, and
`Encrypted` in the answer of `PutRecord` and `PutRecordBatch` says whether encryption was on. A `KeyType` of
`CUSTOMER_MANAGED_CMK` needs the `KeyARN` of a KMS key.

Deviations from AWS: the buffered records are not encrypted; the status is `ENABLED` or `DISABLED` at once, without
`ENABLING` and `DISABLING`; and Floci takes an encryption for a stream with a Kinesis source too, where [on
AWS](https://docs.aws.amazon.com/firehose/latest/APIReference/API_StartDeliveryStreamEncryption.html) only a stream that
uses `DirectPut` can have one.

### KMS keys {#kms-keys}

A stream encrypted with a customer managed key needs an enabled symmetric encryption key, whether or not IAM is
enforced. `CreateDeliveryStream`, `StartDeliveryStreamEncryption`, `PutRecord` and `PutRecordBatch` answer
`InvalidKMSResourceException`, with AWS KMS's reason, for a key that is disabled, pending deletion or of another kind.
Without enforcement a key AWS KMS holds nothing under is taken as it is.

With [IAM enforcement](iam.md) on, the permissions the developer guide gives under [Server-side encryption with Direct
PUT](https://docs.aws.amazon.com/firehose/latest/dev/encryption.html#sse-with-direct-put) are checked, in the caller's
policies and the key's:

| Request | Permissions on the key |
|---|---|
| `CreateDeliveryStream` and `StartDeliveryStreamEncryption` with `CUSTOMER_MANAGED_CMK` | `kms:CreateGrant` |
| `PutRecord`, `PutRecordBatch` | `kms:GenerateDataKey` and `kms:Decrypt` |

Each carries `kms:ViaService` `firehose.<region>.amazonaws.com`. The guide says not to assume anything of the encryption
context Firehose sets, and nothing of what the grant holds, so a policy that limits either allows nothing here. A
refusal is an `InvalidKMSResourceException` too. A refused `kms:CreateGrant` has the message AWS's emulator evaluation
suite recorded: "AccessDenied by KMS while using the CMK. ...".

A stack's delivery stream is checked as its service role, or as the caller of the operation without one. A service that
puts records as a role is checked as that role: [EventBridge](eventbridge.md) rules and
[Scheduler](scheduler.md), subscription filters of [CloudWatch Logs](cloudwatch.md), [SNS](sns.md) subscriptions,
[SES](ses.md) event destinations and the `firehose` action of [AWS IoT](iot.md) rules. That the role needs the
permissions is inferred from what the guide requires of who calls `PutRecord`. With enforcement off the first three ask
nothing of the key.

Deviations from AWS: Floci creates no grant on the key, so `kms:ListGrants` shows none, and buffered records are still
delivered while the key cannot be used.

## Compression

`CompressionFormat` is applied to the delivered object, adding the key extension and `Content-Encoding` AWS pairs with each format:

| `CompressionFormat` | Key extension | `Content-Encoding` | Container format |
|---|---|---|---|
| `UNCOMPRESSED` | *(none)* | *(none)* | the records as they were put |
| `GZIP` | `.gz` | `gzip` | gzip stream |
| `ZIP` | `.zip` | `zip` | zip archive holding a single deflated entry named with a UUID |
| `Snappy` | `.snappy` | `snappy-java` | the [xerial snappy-java stream format](https://github.com/xerial/snappy-java#compatibility-notes) (magic `0x82 "SNAPPY" 0x00`), **not** the [official Snappy framing format](https://github.com/google/snappy/blob/main/framing_format.txt) |
| `HADOOP_SNAPPY` | `.snappy` | `hadoop-snappy` | Hadoop's block framing, what Hadoop and Spark `SnappyCodec` consumers read |

The two Snappy variants share an extension and are told apart only by `Content-Encoding`; they are mutually unreadable, so a consumer must pick the matching decoder. Note that AWS's [object name documentation](https://docs.aws.amazon.com/firehose/latest/dev/s3-object-name.html) tables `.hsnappy` for Hadoop-Snappy, but the service delivers `.snappy`; Floci follows the service.

Any other value, including differently-cased ones such as `SNAPPY` instead of `Snappy`, is rejected with `ValidationException`.

## Data format conversion

`DataFormatConversionConfiguration` on the extended S3 destination converts buffered JSON records to Parquet at delivery time, typed by the stream's Glue table schema. Parquet is the only format Floci writes: the configuration is validated as AWS models it, but an enabled `OrcSerDe` is rejected at create and update time, so the rest of this section describes the Parquet path only. The Parquet file itself is written by the `floci-duck` sidecar (the same engine behind Athena, S3 Select, and CUR), so conversion needs Docker available, or a pre-started sidecar via `floci.services.duck.url`.

Each buffered record is parsed and type-checked against the Glue table's columns. The valid rows are staged as NDJSON in `floci.services.firehose.staging-bucket`, then written to the destination as one Parquet object keyed like any other delivery but ending in `.parquet`, unless `FileExtension` replaces it. `ParquetSerDe.Compression` picks the codec, SNAPPY by default.

`array`, `struct` and `map` columns convert too, nested up to 32 levels deep. The coercion is as forgiving as AWS's, all of it probed:

- Under `OpenXJsonSerDe`, a value that is not an array becomes a **one-element array**, an object bound for `array<struct<..>>` included.
- A `struct` matches members by name, dropping undeclared ones and leaving missing ones null, so `{}` is a struct of nulls rather than a null struct. Under `OpenXJsonSerDe` **an array fills the members by position**, extras ignored, and only a scalar fails the record.
- **`HiveJsonSerDe` refuses what AWS documents it refusing, and fails the record** (all probed): a non-array in an `array<T>` column ("Start of Array expected"), a non-object in a `struct` column ("Start of Object expected"), a JSON string in a numeric column ("Current token (VALUE_STRING) not numeric"), and a non-scalar in a text column ("One or more fields have incorrect format. Exception when validating field (root)"). It still coerces a number into a text column, keeps nulls inside containers, and treats missing and undeclared members as OpenX does. The same numeric rule applies to top-level columns.
- A `map` takes only an object. Its **keys are lowercased under `OpenXJsonSerDe`**, which lowercases every JSON key at any depth before the value is read, and kept as written under `HiveJsonSerDe` or `CaseInsensitive: false`. The same lowercasing shows in the JSON text a non-scalar leaves in a text column.
- Names match case-insensitively at every depth under both deserializers, unless `CaseInsensitive` is `false`, which makes columns and members alike match exactly. The primitive coercions apply inside containers as at the top level, so `[1, 2, 3]` fills an `array<string>` and `"7"` an `int` member.
- A value that cannot be coerced at any depth fails **its whole record**.

Records that cannot be converted fail **individually**, as on AWS: the rest of the batch still converts. They are delivered instead to the evaluated `ErrorOutputPrefix`, where `!{firehose:error-output-type}` resolves to `format-conversion-failed`, as one extensionless object holding an NDJSON line per record: `attemptsMade`, `arrivalTimestamp`, `lastErrorCode`, `lastErrorMessage`, `attemptEndingTimestamp`, base64 `rawData`, and a `dataCatalogTable` block. The code is `DataFormatConversion.ParseError` for a record that is not valid JSON, `DataFormatConversion.MalformedData` for one whose values do not fit the column types.

A failure of the batch as a whole is routed rather than discarded: a missing Glue table, a schema Floci cannot convert, or a sidecar failure sends every buffered record to the error output, under `DataFormatConversion.EntityNotFoundException`, `.UnsupportedSchema` and `.InternalError` respectively; those three codes are Floci's own. That routing is only as good as the write it depends on. A flush whose S3 write fails keeps its batch buffered, with or without conversion, and retries it on the next flush ahead of anything buffered since. The two destination writes of a mixed batch are not atomic either: the error output is written first, so its failure delivers nothing at all, but the reverse remains possible, where the error object lands and the Parquet write then fails; the retry then delivers the converted records and reports the failed ones a second time.

Validation matches AWS on both `CreateDeliveryStream` and `UpdateDestination`, down to the [modeled](https://docs.aws.amazon.com/firehose/latest/APIReference/API_DataFormatConversionConfiguration.html) bounds, enums and patterns, so a raw JSON client cannot store a configuration AWS would reject. Two rules are worth knowing because they constrain the destination rather than the conversion block: `CompressionFormat` must be `UNCOMPRESSED`, compression being chosen by the output serializer instead, and an explicitly specified `BufferingHints.SizeInMBs` must be at least 64. Omitting `BufferingHints` stores 128 MiB, AWS's larger default for converting streams, rather than the ordinary 5 MiB.

An omitted `Enabled` counts as enabled; `Enabled: false` stores and merges the configuration without applying those two rules. `UpdateDestination` merges member-wise, nested `SchemaConfiguration` members included, then validates the merged result, so an update carrying only `{"Enabled": false}` keeps the stored schema and formats, and one naming only a new `TableName` keeps the stored role, database and region.

### Known deviations from AWS

- **An enabled `OrcSerDe` is rejected** with `InvalidArgumentException` at create/update time. Real AWS accepts it; DuckDB cannot write ORC, and refusing early beats storing a configuration that could never deliver. A disabled one is stored and echoed with its ORC members intact.
- **The Glue table is not resolved at create or update time.** Real AWS rejects a `SchemaConfiguration` naming a database or table that does not exist, with `InvalidArgumentException` wrapping a Glue `EntityNotFoundException`. Floci accepts it and only discovers the missing table at delivery, routing that batch to the error output as `DataFormatConversion.EntityNotFoundException`. Floci performs no role-assumption check either, where AWS validates the role last.
- **Two kinds of validation are skipped**: the element constraints AWS puts on `OrcSerDe.BloomFilterColumns` and `HiveJsonSerDe.TimestampFormats` entries (the equivalent ones on `ColumnToJsonKeyMappings` are enforced), and AWS's semantic check of SerDe option values, which answers `InvalidArgumentException` ("Invalid deserializer option(s): ...") for a well-formed but unusable value.
- A malformed but non-empty `SchemaConfiguration.RoleARN` is accepted. AWS answers `InvalidParameterValueException` ("Invalid role ARN.") before its modeled rules run; Floci validates no ARNs, so it applies only the length and pattern rules, which an empty value trips exactly as on AWS.
- **Several stored members do not reach the conversion**: `HiveJsonSerDe.TimestampFormats`, `OpenXJsonSerDe.ConvertDotsInJsonKeysToUnderscores`, every `ParquetSerDe` member except `Compression`, and `SchemaConfiguration.CatalogId` and `VersionId`: the live table of the stream account's own catalog is always the one read, and the two only flow into the error-output metadata.
- An epoch timestamp outside the range AWS's Parquet writer can hold wraps there into an unrelated instant (probed: `999999999999` seconds arrives as the year 2092, not 33658). Floci keeps such a value as long as it is representable as a `TIMESTAMP`, and fails only a value beyond that, as its own record's `DataFormatConversion.MalformedData` rather than as a silently corrupted row.
- `binary` and `uniontype` columns are not convertible, nor is a type string Floci cannot parse or one nested past 32 levels; each routes the batch as `DataFormatConversion.UnsupportedSchema`.
- A map column given an array or a scalar fails its record with Floci's own wording; real AWS fails it with a cast error naming OpenX classes Floci does not use.
- The `HiveJsonSerDe` refusals reproduce AWS's messages up to the Jackson source location AWS appends to the numeric one (`at [Source: java.io.ByteArrayInputStream@...; line: 1, column: N]`), whose object hash changes per run. Two cells were not probed and follow the nearest measured one: a map column itself given a non-object fails like a struct ("Start of Object expected"), and a `boolean` column given a string is still coerced.
- The Parquet list element is named `element`, where AWS's writer names it `array_element`; both are shapes the LIST annotation allows.
- Error-output records report the delivery time as both `arrivalTimestamp` and `attemptEndingTimestamp` (Floci does not track per-record arrival), and omit AWS's `sequenceNumber`/`subSequenceNumber` members. An absent `ErrorOutputPrefix` writes them at the bucket root with no default time prefix, which matches AWS's object-name documentation but was not probed.
- The Parquet object carries no `Content-Encoding`, where AWS labels it `hadoop-snappy` even though the body is a plain Parquet file (probed), and its row order may differ from put order, as it does on AWS (probed).

## Record transformation

`ProcessingConfiguration` on the extended S3 destination is applied at delivery: a flushed buffer goes to the Lambda processor's function as one invocation, `Ok` records deliver the returned data, and `Dropped` records leave no trace. Any other per-record outcome goes to the error output while the rest of the batch still delivers, one NDJSON line each under the `ErrorOutputPrefix` with `!{firehose:error-output-type}` resolving to `processing-failed`.

A function that errors is retried `NumberOfRetries` more times and then fails the whole batch as `Lambda.FunctionError`; a response the function returned successfully is final however malformed it is. The transformation runs before data format conversion, so a stream configured for both converts what the function returned.

Two behaviors invert what the conversion block above does, both probed rather than assumed: `UpdateDestination` replaces this block whole instead of merging it member-wise, so an update carrying only `{"Enabled": false}` leaves no processors behind and is validated against its own content; and an omitted `Enabled` leaves the transformation **disabled**, where on the conversion block it means enabled. A stored Lambda processor is echoed with `NumberOfRetries`, `RoleArn`, `BufferSizeInMBs` and `BufferIntervalInSeconds` filled in and reordered, as AWS returns them; the two buffer values default to 1 and 60, the processor's own defaults rather than anything `BufferingHints` says.

### Known deviations from AWS

- Only the `Lambda` processor type is applied; the others are stored and echoed.
- The whole buffer is one invocation, so the processor's buffering parameters do not re-buffer and no payload size limit is enforced.
- `recordId` is a UUID rather than AWS's longer sequence token, and every timestamp is the delivery time: Floci tracks no per-record arrival.
- Neither `NumberOfRetries` nor the existence of the function a `LambdaArn` names is checked at configuration time, as on AWS. At delivery an ARN naming nothing fails as `Lambda.FunctionError`, and a `NumberOfRetries` above 100 is capped, a bound AWS does not impose so that one flush cannot occupy the flusher indefinitely.
- A null entry in `Processors` or `Parameters`, which a raw JSON client can send, is ignored rather than reported; real AWS answers `InternalFailure` there, a fault of its own not worth reproducing.

## Dynamic partitioning

`DynamicPartitioningConfiguration` on the extended S3 destination is stored, returned and replaced whole by `UpdateDestination`, from the API and from CloudFormation. With `Enabled: true` and a Lambda processor, each `Ok` record's `metadata.partitionKeys` resolve the `Prefix`'s `!{partitionKeyFromLambda:<key>}` expressions, and a flushed buffer is written as one object per resolved partition prefix. Records whose keys differ only in members the prefix doesn't use share an object.

### Known deviations from AWS

- **Buffering is per stream, not per partition.** AWS buffers each partition separately, so `BufferingHints` apply to every partition on its own, and a quiet partition is delivered on its own interval. Floci buffers the stream as a whole and splits the buffer into partitions when it flushes, so every partition in a buffer is delivered at once, and an object can hold fewer records than the size hint would give on AWS. The 500 active partitions limit is not enforced.
- `!{partitionKeyFromQuery:...}` is not evaluated (it needs a jq engine), and a `!{partitionKeyFromLambda:...}` key the function did not return as a string is kept literally in the key rather than sending the record to the error output.
- The create-time rules AWS applies to a partitioned stream are not enforced: a `Prefix` using partition keys, an `ErrorOutputPrefix`, a `BufferingHints.SizeInMBs` of at least 64, and no change of `Enabled` after creation.
- `RetryOptions` is stored and echoed only. If writing one partition fails, the whole buffer is retried, so partitions already written are delivered again.
- Partitioning applies to plain S3 delivery only, not to format-converting streams.

## Logging options

`CloudWatchLoggingOptions` on the S3 and extended S3 destinations is stored and returned on both `S3DestinationDescription` and `ExtendedS3DestinationDescription`. A destination that never set it reads `{"Enabled": false}`, and an omitted `Enabled` reads `false`, as on AWS. `UpdateDestination` merges it a member at a time, so an update carrying only `{"Enabled": false}` keeps the stored log group and stream. `LogGroupName` and `LogStreamName` are validated against AWS's length and pattern constraints. With `Enabled` true both names are required, on the merged result for `UpdateDestination`, and a missing or empty one is refused with AWS's `InvalidArgumentException`, the group before the stream. Neither Floci nor AWS checks that the log group exists. Floci writes no delivery error logs to it.

## S3 object keys

Delivered objects are named `<evaluated prefix><streamName>-<versionId>-<yyyy-MM-dd-HH-mm-ss>-<uuid><file extension>`, matching [AWS's object name format](https://docs.aws.amazon.com/firehose/latest/dev/s3-object-name.html):

- Without a `Prefix`, the default prefix `yyyy/MM/dd/HH/` is used.
- A `Prefix` without expressions gets `yyyy/MM/dd/HH/` appended by literal concatenation — no `/` is inserted, exactly like AWS (`legacy` → `legacy2026/07/13/14/...`).
- [Custom prefix expressions](https://docs.aws.amazon.com/firehose/latest/dev/s3-prefixes.html) are evaluated: `!{timestamp:<pattern>}` (Java `DateTimeFormatter` pattern; all instances share the same instant) and `!{firehose:random-string}` (a fresh 11-character alphanumeric string per instance). When the prefix contains any expression, nothing is appended to it.
- `CustomTimeZone` is honored for all timestamps; absent or invalid time zones fall back to UTC.
- `<file extension>` comes from the `CompressionFormat` table above, unless the destination sets `FileExtension`, which **replaces** it rather than being appended to it (`GZIP` plus `FileExtension: .custom.log` yields a key ending in `.custom.log`, with a gzip body and `Content-Encoding: gzip` regardless). The empty string means "not specified" and brings the compression extension back. `FileExtension` must match `^(|\.[0-9a-z!\-_.*'()]+)$` and be at most 128 characters, or the request is rejected with `ValidationException`.

Known deviations from AWS: timestamps are evaluated at flush time instead of the oldest buffered record's arrival time; expressions AWS would reject at create time (unknown namespaces, `!{partitionKeyFromQuery:...}` and unresolved `!{partitionKeyFromLambda:...}` dynamic partitioning keys, invalid patterns) are kept literally in the key; `FileExtension` is accepted on the legacy `S3DestinationConfiguration` shape too, where AWS only defines it on the extended one.

## HTTP endpoint destination

`CreateDeliveryStream` accepts `HttpEndpointDestinationConfiguration` and `UpdateDestination` accepts
`HttpEndpointDestinationUpdate`. `DescribeDeliveryStream` returns `HttpEndpointDestinationDescription`, which
never includes `AccessKey`. An update replaces the members it names and keeps the rest.

Each flush sends one HTTPS POST to the configured path and query. Automatic delivery runs
separately for each HTTP stream so a slow receiver does not delay other streams. The
[AWS request format](https://docs.aws.amazon.com/firehose/latest/dev/httpdeliveryrequestresponse.html)
keeps each record separate and encodes its bytes in Base64. Floci sends the stream ARN, request ID,
protocol version, and any configured access key and common attributes in headers. Set
`RequestConfiguration.ContentEncoding` to `GZIP` to compress the JSON body.

The receiver must return HTTP 200 with an uncompressed `application/json` body, a content length
of at most 1 MiB, the same `requestId` and an integer `timestamp` in milliseconds. Floci does not
follow redirects. HTTP 413 permanently rejects the batch. Other failures leave the records in memory
for the next flush. The request ID stays the same until new records join the batch.

For a local receiver, use a certificate for its host and set `FLOCI_TLS_EXTRA_CA_PATH` to the PEM file
of its issuing CA if needed. Floci accepts custom HTTPS ports. AWS requires port 443.

Floci does not implement the AWS retry schedule or S3 backup for HTTP destinations. It keeps records
buffered if Lambda processing or Secrets Manager credentials are enabled.

## Redshift destination

`CreateDeliveryStream` accepts `RedshiftDestinationConfiguration` and `UpdateDestination` accepts
`RedshiftDestinationUpdate`. A stream has either an S3 destination or a Redshift destination, never both.
`DescribeDeliveryStream` returns `RedshiftDestinationDescription`, which never includes `Password`.

Supported members: `RoleARN`, `ClusterJDBCURL`, `Username`, `Password`, `CopyCommand`
(`DataTableName`, `CopyOptions`, `DataTableColumns`), `S3Configuration` (the intermediate S3 location),
`RetryOptions`, `S3BackupMode` with `S3BackupConfiguration`, `SecretsManagerConfiguration`,
`ProcessingConfiguration` and `CloudWatchLoggingOptions`. Members are validated against the Firehose API
model: required members, length and pattern limits, and the rule that `SNAPPY` and `ZIP` are refused on the
intermediate S3 location. `S3BackupMode` can be switched on after creation but not off again.

`DataTableName` and `DataTableColumns` must be identifiers Redshift would read as such: a table name with an optional
schema, and a comma-separated list of column names. `CopyOptions` must not carry a second statement, so outside a
quoted value a `;`, a `$` (dollar quoting is never needed) and the comment markers `--` and `/*` are refused, as is an
unterminated quote. One closing `;` at the very end is the exception (the API reference's own example,
`delimiter '\t' lzop;`, is accepted). Create and update reject anything else.

### Delivery

A flush writes the batch to the intermediate S3 location, then runs
`COPY <DataTableName> [(<DataTableColumns>)] FROM 's3://<bucket>/<key>' <CopyOptions>` against the cluster. A single
closing `;` in `CopyOptions` is dropped from the statement. The `COPY` names no `IAM_ROLE`: as on AWS, the cluster is
given temporary credentials of the stream's `RoleARN`, which need not be associated with it. When IAM knows the role,
Floci mints a fresh short-lived session for every attempt, passes it as `CREDENTIALS 'aws_access_key_id=...;aws_secret_access_key=...;token=...'`
and releases it afterwards, so the proxy reads the staged object as that role (see
[Redshift COPY from S3](redshift.md#copy-from-s3)). The secret and token are masked in any error the delivery
reports. When IAM does not know the role, which only passes with enforcement off, the `COPY` carries no credentials.
The `COPY` goes through the cluster's wire proxy, so it behaves like a `COPY` sent by any
other client (see [Redshift COPY from S3](redshift.md#copy-from-s3)). Credentials come from `Username` and `Password`,
or from the secret in `SecretsManagerConfiguration` when `Enabled` is true (the secret JSON needs `username` and
`password`). With [IAM enforcement](iam.md) on, the role that loads and the role that reads the secret are assumed with
the same trust policy conditions as an S3 destination's role. An empty `DataTableColumns` omits the column list, so the
proxy discovers the table columns.

`DataTableName` and `DataTableColumns` are passed to the `COPY` as written, so Redshift's identifier rules apply
(an unquoted name is lowercased, a quoted one is kept).

A batch is staged in S3 once, and the `COPY` runs on its own thread so that a slow or hanging query does not hold the
buffer flusher thread or `PutRecord`. If its `COPY` fails (missing table or cluster, bad data), the staged object stays in S3
and the `COPY` is retried against that same object every 5 minutes until `RetryOptions.DurationInSeconds` has elapsed (the
window starts with the first attempt, default 3600, `0` means a single attempt). Only the first failure of a batch is logged
as a warning. Batches are loaded in order, so a newer batch waits behind an older failing one. After the window the batch is
given up with an error log and the staged object is kept. Pending copies are held in memory and are lost on restart. With `S3BackupMode`
set to `Enabled`, which needs an `S3BackupConfiguration`, each batch is also written once to that bucket under its own prefix
and compression. The backup is written after the batch is staged and queued, and a failed backup write is logged without
holding the load back or re-staging the batch, so that batch then has no backup copy.

With [IAM enforcement](iam.md) on, a batch is staged and loaded only if the roles involved are allowed to. The role of the
intermediate `S3Configuration` must trust `firehose.amazonaws.com` (a trust policy condition on `aws:SourceArn` is matched
against the delivery stream ARN) and allow `s3:PutObject` on the staged object, and the destination `RoleARN` must trust
the same principal and allow `s3:GetObject` on it and `s3:ListBucket` on the intermediate bucket. With a `KMSEncryptionConfig` in the `S3Configuration`, or a
bucket with a KMS key, the first needs `kms:GenerateDataKey` on the key and the second `kms:Decrypt`. Identity policies, permissions boundaries and SCPs all count, and a
role of another account is refused. A refused staging write keeps the records buffered and tries again at the next
flush, exactly like a failed S3 write. A refused load follows the usual retry path against the object already staged,
so the batch is not staged twice, and once the `RetryOptions` window is over the batch is given up and its staged object
is kept, as for any failed load. The secret of a `SecretsManagerConfiguration` is read as that configuration's `RoleARN`,
which [overrides](https://docs.aws.amazon.com/firehose/latest/APIReference/API_SecretsManagerConfiguration.html) the
destination's, else as the destination's; the role must trust `firehose.amazonaws.com` and be allowed
`secretsmanager:GetSecretValue`, by its own policies and by the secret's resource policy, which alone can give it a secret
of another account, and `kms:Decrypt` on the secret's key when it is a customer managed one. A delivery whose secret the role may not read is retried and given up as a failed load is. With
enforcement off, no role is checked. The S3 backup write is checked as the
backup's own `RoleARN`, as a write to an S3 destination is (see [Writing as the destination's
role](#writing-as-the-destinations-role)).

A JDBC connection that stops answering is dropped after 150 seconds.

Compression of the intermediate objects is not added to the `COPY` for you: as on AWS, put `GZIP` in `CopyOptions`
when the intermediate `CompressionFormat` is `GZIP`.

Floci does not write the `redshift_failed` manifest objects that AWS creates after a failed `COPY`.

### Known deviations from AWS

- `ClusterJDBCURL` must match the AWS pattern, so it needs a host such as
  `mycluster.abc123.us-east-1.redshift.amazonaws.com`. Floci treats the URL as a logical address: the first
  host label is the cluster identifier or workgroup name, and the host suffix and port are ignored. For a
  provisioned cluster the database name is ignored too, because the emulated database is always `dev`. The cluster
  or workgroup is looked up at delivery time, so a stream can be created before it exists.
- A `ClusterJDBCURL` with a `redshift-serverless` host delivers to the Serverless workgroup of that name in the
  stream's account and region, through the workgroup proxy. A workgroup has one database, so a URL that names
  another database fails the delivery, which then follows the usual retry path. Without a `Username` the workgroup's
  admin user signs in.
- A Lambda processor in the `ProcessingConfiguration` of a Redshift destination runs before the batch is staged,
  as it does for an S3 destination: records the function drops are not loaded, and records it fails are written to
  the error output of the intermediate S3 configuration. The configuration is validated on create and update
  like an S3 destination's, and a Lambda processor is described with the same default parameters (`NumberOfRetries`,
  `RoleArn`, buffer hints). Those defaults are carried over from the probed S3 behavior and not probed for Redshift
  specifically. With `S3BackupMode` enabled, the backup object holds the untransformed source records, even when the
  Lambda processor drops every record.
- `CopyOptions` are validated for shape only. The `COPY` emulation does not implement every Redshift option
  (`LZOP`, `BZIP2`, `ZSTD`, `PARQUET` and others): such a statement is forwarded to PostgreSQL and fails, and the staged
  object stays in S3; retrying failed loads will follow in a separate change. Firehose never writes an `LZOP` object,
  so the API reference's `lzop` example would fail on AWS too.
- The intermediate `Prefix` must not contain whitespace or quotes, because the `COPY` emulation cannot read such
  object keys. `DataFormatConversionConfiguration` is ignored on the Redshift `S3Configuration`, which AWS does not
  define.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_FIREHOSE_ENABLED` | `true` | Enable or disable the service |
| `FLOCI_SERVICES_FIREHOSE_STAGING_BUCKET` | `floci-firehose-staging` | S3 bucket used to stage NDJSON batches before DuckDB writes the Parquet object |

## Example

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

# Create a stream
aws firehose create-delivery-stream --delivery-stream-name my-stream --endpoint-url $AWS_ENDPOINT_URL

# Put a record
aws firehose put-record \
  --delivery-stream-name my-stream \
  --record '{"Data": "{\"id\": 1, \"amount\": 10.5}"}' \
  --endpoint-url $AWS_ENDPOINT_URL
```
