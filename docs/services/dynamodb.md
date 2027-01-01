# DynamoDB

**Protocol:** JSON 1.0 (`X-Amz-Target: DynamoDB_20120810.*`)
**Endpoint:** `POST http://localhost:4566/`

## Compressed requests

DynamoDB JSON 1.0 requests accept `Content-Encoding: gzip` for modern operations and the supported
legacy operations. Signature verification uses the compressed bytes. Floci then decompresses the
body before IAM evaluates table resources and item keys.

The decompressed body is limited to 16,000,000 bytes, matching the largest request accepted in a live
AWS probe. Floci returns HTTP 413 for larger bodies and HTTP 400 for invalid gzip; that probe received
HTTP 500 for these cases. DynamoDB Streams and other request formats retain their existing handling.

## ListTables authorization

With IAM enforcement enabled, `ListTables` evaluates the regional table collection
`arn:<partition>:dynamodb:<region>:<account>:table/*`. A matching allow permits listing;
a matching explicit deny overrides it. A grant for one table or a table-name prefix
does not permit listing, and a grant in another account or Region does not apply.
The listing is not filtered to the caller's individually authorized tables.

This resource matching was checked against live AWS with isolated role sessions.
Pagination and ignored table selectors do not change the collection being authorized.
Other DynamoDB operations retain their own authorization resources.
The Service Reference lists no resource type for the action, so the collection comes from that
measurement, the one thing the generated table of request resources states by hand.

## Listing tables

`ListTables` pages by 100 names, as AWS does: the output "is paginated, with each page returning a
maximum of 100 table names", and if `Limit` "is not specified, the limit is 100". A page with more
tables after it answers with `LastEvaluatedTableName`, the name to send as `ExclusiveStartTableName`
for the next page, and that member is missing only once the account holds no more tables. `Limit` asks
for a smaller page, between 1 and 100, and a larger one is refused before the list is read.

## IAM enforcement

With IAM enforcement enabled, every DynamoDB request is checked as AWS checks it, read from the generated
tables like other services' requests. A request is checked on the table, index, stream, backup, export,
import or global table it names, by name or ARN. A table ARN is checked as given and as the caller's own
table of that name, the one DynamoDB acts on.

- A `Query`, `Scan`, `SearchVectors`, `DescribeContributorInsights` or `UpdateContributorInsights` naming an `IndexName`
  is checked on that index, `table/<name>/index/<index>`, and not on its table, as the developer guide's
  [policy for queries on a secondary index](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/specifying-conditions.html#FGAC_DDB.Examples.QueryProjectedAttributes)
  grants it. A grant on the table alone does not allow it, and one on the index alone does not allow reading the table.
- The resource-based policy of a table or a stream keeps each role, user or role session its `Principal` elements name
  by the principal's unique ID, as [a queue's policy does](sqs.md#queue-policies-under-iam-enforcement).
  `GetResourcePolicy` shows the ID once IAM holds the principal no more, under the same `RevisionId`, as AWS's
  [evaluation suite](https://github.com/aws/aws-emulator-evaluation-suite/blob/f50b34c641b6bf6672ece25e44e6ac269475d276/behavioral/dynamodb/check_ddb_rbp_deleted_principal_is_lazily_rewritten_to_its_unique_id_without_revoking_the_grant.py)
  records it, and a role or user made again under the same name is neither granted nor denied by what the policy said of
  the one before. A policy set by an earlier Floci version names its principals by their ARNs until it is set again.
- `BatchGetItem` and `BatchWriteItem` are checked on every table their `RequestItems` keys.
- Each item of a `TransactWriteItems` or `TransactGetItems` is checked on its own table as the action the
  developer guide's [transactions page](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/transaction-apis-iam.html)
  gives its kind: `Put` as `dynamodb:PutItem`, `Update` as `dynamodb:UpdateItem`, `Delete` as
  `dynamodb:DeleteItem`, `Get` as `dynamodb:GetItem` and `ConditionCheck` as `dynamodb:ConditionCheckItem`, with
  the keys described under [IAM transaction and statement keys](#iam-transaction-and-statement-keys).
- Each PartiQL statement of an `ExecuteStatement`, `BatchExecuteStatement` or `ExecuteTransaction` is checked as
  the action the [PartiQL IAM page](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/ql-iam.html)
  gives its verb (`dynamodb:PartiQLSelect`, `PartiQLInsert`, `PartiQLUpdate`, `PartiQLDelete`) on the table or
  index it names, as DynamoDB parses it; a batch's or a transaction's with the keys described under
  [IAM transaction and statement keys](#iam-transaction-and-statement-keys).
  An `EXISTS` statement is checked as the
  [SELECT statement it evaluates](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/ql-functions.exists.html),
  and the index of a statement with `?` placeholders is read before they are bound. A request naming nothing is
  checked as its own operation on `*`; a state machine's task naming nothing is left to DynamoDB to answer.
- An `UpdateTable` adding a replica is also checked on the table in the replica's Region, as each action the
  [global tables security page](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/globaltables-security.html)
  says a replica to be added needs there: `dynamodb:CreateTableReplica`, which botocore says the request invokes in
  that Region, `CreateTable`, `Query`, `Scan`, `UpdateItem`, `PutItem`, `GetItem`, `DeleteItem` and
  `BatchWriteItem`. One updating a replica is checked as `dynamodb:UpdateTable` on the table in the replica's Region, and
  one removing a replica as `dynamodb:DeleteTableReplica`, which its request invokes there, and `dynamodb:DeleteTable`.
  One disassociating a replica also needs `dynamodb:DisassociateTableReplica` on the replica's table; changing
  `DisassociationProtectionEnabled` needs `dynamodb:UpdateTable` alone.
  One that adds or removes a witness is also checked as `dynamodb:CreateGlobalTableWitness` or
  `dynamodb:DeleteGlobalTableWitness`, on the table where it is sent and in the Region of each replica it adds or removes
  with the witness. The page's text names the witness's Region too, but its policies do not, so it is not checked there.
  `aws:RequestedRegion` is the replica's Region in these checks, as in the policies that page gives, and the Region the
  request is sent to in the one of `UpdateTable` on the table there.
- An `UpdateTimeToLive` of a global table is also checked on the table in the Region of each of its replicas, as that page
  says it needs its action "in all Regions containing replicas". The request does not name them, so they are read from
  the table.
- An `UpdateTableReplicaAutoScaling` also needs what DynamoDB asks of
  [Application Auto Scaling](applicationautoscaling.md) for it, checked before anything is written and as the caller's
  own request there would be: `application-autoscaling:DescribeScalableTargets` and `DescribeScalingPolicies` in the
  Region of each replica, `RegisterScalableTarget` and `PutScalingPolicy` for each target it sets, and
  `DeleteScalingPolicy` and `DeregisterScalableTarget` for the policies and targets it removes. `aws:RequestedRegion` is
  the replica's Region and `aws:CalledVia` names DynamoDB. That page has the caller hold these "on the table resource",
  but none of the actions is on a table: they are on a `scalable-target`, or on `*` for the reads, so a policy naming
  only the table's ARN does not allow them. The page's actions on scheduled actions and scaling activities are not
  checked, as the request makes no such call.
- An `UpdateGlobalTableSettings` that changes or turns off auto scaling where there is a scaling policy needs
  `application-autoscaling:DeleteScalingPolicy` and `DeregisterScalableTarget` on the target, in the Region of each
  replica it changes: the
  [page for these global tables](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/gt_IAM.html) says
  they are required "when updating an existing scaling policy". It names no other of Application Auto Scaling's
  actions, so setting auto scaling where there is none needs none.
- A `StartBulkPutItems` is checked as each action the
  [bulk put items page](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/BulkPutItems.Considerations.html)
  lists for it, on its scope: `dynamodb:StartBulkOperation` on `bulk-operation/*` and `dynamodb:BulkPutItems` on
  the table its `TableName` names. No action named `StartBulkPutItems` is checked, as none exists. The page also
  says the start call evaluates the target table's tags and resource-based policy: the check of
  `dynamodb:BulkPutItems` on the table is evaluated with them, while `dynamodb:StartBulkOperation` is checked on its
  own scope, which the Service Authorization Reference gives no condition key.
- A bulk put items operation then reads its input and writes its output in Amazon S3 as its caller, as the bulk put
  items page says ("DynamoDB uses the caller's credentials to access Amazon S3, so the caller's principal, not a
  DynamoDB service principal, needs bucket access"). Each request needs what the page lists for it: `s3:ListBucket`
  on the input bucket and `s3:GetObject` on each input object, for `InputS3Configuration`, and `s3:PutObject` and
  `s3:AbortMultipartUpload` on each output object, for `OutputS3Configuration`. Each is decided when the request is
  made, against the caller's policies and the bucket's own policy, with `aws:ViaAWSService` true,
  `aws:CalledVia` `dynamodb.amazonaws.com` and the `aws:SourceIp` the operation's own request carried, through none of
  the caller's VPC endpoints. One the caller may not make ends the operation `FAILED` with
  `S3AccessDenied`, as the page says, keeping the items already written.
  Each of those requests is S3's own, so the requests S3 makes to AWS KMS as its caller for it are checked too, as the
  page's `AllowKMSAccess` statement grants them "If you use AWS KMS encryption on the Amazon S3 objects": reading an
  input object under a KMS key needs `kms:Decrypt` on the key, and writing a report under one (the output's
  `S3SseKmsKeyId`, or the bucket's default) `kms:GenerateDataKey`, each through S3 (`kms:ViaService`), called via
  DynamoDB and then S3 (`aws:CalledVia`), with the encryption context S3 sends: the object's ARN, or the bucket's
  under an S3 Bucket Key. A refusal fails the operation
  with `KmsAccessDeniedException`, the code the
  [table of failure codes](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/BulkPutItems.Requesting.html)
  gives "an AWS KMS key for the table or the Amazon S3 objects", a report's with a message starting "Manifest is not
  available."
- An `ImportTable` then reads its bucket, and an `ExportTableToPointInTime` writes its files, in Amazon S3 as its
  caller, needing what the
  [import](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/S3DataImport.Requesting.html) and
  [export](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/S3DataExport_Requesting.html) pages'
  policies of a caller give beside the operation: `s3:ListBucket` on the bucket and `s3:GetObject` on each object for
  an import, and `s3:AbortMultipartUpload`, `s3:PutObject` and `s3:PutObjectAcl` on each file for an export. Each is
  decided when the request is made, against the caller's policies and the bucket's own policy, with
  `aws:ViaAWSService` true, `aws:CalledVia` `dynamodb.amazonaws.com` and the `aws:SourceIp` the operation's own
  request carried, through none of the caller's VPC endpoints, and so are the requests S3 makes to AWS KMS
  as its caller for them, called via DynamoDB and then S3: `kms:Decrypt` on the
  key an object read is under, which the import page asks of "the role or user initiating the import", and
  `kms:GenerateDataKey` on the key a file is written under, each through S3 (`kms:ViaService`). A refusal ends
  an import `FAILED` with `S3AccessDenied`, as the guide's troubleshooting says ("If there are issues calling any of
  the required dependencies like Amazon S3 or CloudWatch the process marks the import status as FAILED"), and an
  export `FAILED` with `S3AccessDenied`, the code AWS's emulator of DynamoDB records for it, and the files written
  before it ("Revoking these permissions while an export is in progress will result in partial files"). The import
  page also gives the CloudWatch Logs actions on the `/aws-dynamodb/*` log groups: Floci writes no import log, so
  none is checked. An export's files are encrypted as its `S3SseAlgorithm` and `S3SseKmsKeyId` say, and under the
  bucket's default encryption without them.
- A bucket another account owns is read and written as the guide's cross-account steps set it up: the request names
  the bucket's owner in `S3BucketOwner` ("For an Amazon S3 bucket in another account, set S3BucketOwner"), which
  otherwise is the caller's account ("DynamoDB sends x-amz-expected-bucket-owner, which defaults to the caller's
  account"), and each request on the bucket is decided across accounts: "If another account owns a bucket, the
  caller's identity policy and the bucket policy must both allow the access". A bucket without a policy grants the
  caller nothing. A bulk put items operation, an import or an export on a bucket whose owner is not the one expected,
  or whose policy does not grant the caller, ends `FAILED` with `S3AccessDenied`. A bucket name reaches another
  account's bucket only with `floci.services.s3.global-bucket-namespace` on.
- "DynamoDB checks the caller's permissions again while the operation runs": before reading each input object, the
  operation asks again what its start decided, against the caller's policies as they are then: `dynamodb:BulkPutItems`
  on the table, then, for a table under a customer managed key, `kms:Decrypt` on the key through DynamoDB. A caller
  that has lost one has the operation end `FAILED` with the code the
  [table of failure codes](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/BulkPutItems.Requesting.html)
  gives it, `DynamoDBAccessDeniedException` or `KmsAccessDeniedException`, the items already written staying in the
  table.
- An import, an export or a bulk put items operation that an API Gateway integration or a Step Functions task starts
  as its role has that role as its caller. Each of the Amazon S3 requests above, each request S3 makes to AWS KMS for
  one, and what the operation asks again while it runs, are decided against the role's policies, called via the same
  services, as the import page asks of "the role or user initiating the import".
- A call on the items of a table encrypted with a KMS key, or of its index, and one that chooses a table's key also need
  permissions on that key, which [Tables encrypted with a KMS key](#kms-keys) lists.
- A `RestoreTableFromBackup` or `RestoreTableToPointInTime` is also checked on the table its `TargetTableName` names
  as each read and write action the
  [backup and restore IAM examples](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/backuprestore_IAM.html)
  allow beside it: `dynamodb:PutItem`, `UpdateItem`, `DeleteItem`, `GetItem`, `Query`, `Scan` and `BatchWriteItem`.
- The first `UpdateContributorInsights` that enables Contributor Insights in an account has DynamoDB create its
  service-linked role, `AWSServiceRoleForDynamoDBCloudWatchContributorInsights`, and the first
  `EnableKinesisStreamingDestination` has Kinesis Data Streams for DynamoDB create
  `AWSServiceRoleForDynamoDBKinesisDataStreamsReplication`, each as the caller ("When you enable Contributor Insights
  ..., CloudWatch Contributor Insights for DynamoDB creates the service-linked role for you"). The first
  `UpdateTable` adding a replica (a `ReplicaUpdates` entry with a `Create`) has DynamoDB create
  `AWSServiceRoleForDynamoDBReplication` the same way ("The following permission allows DynamoDB to create this role
  automatically when you create a global table for the first time"). So the caller also needs
  `iam:CreateServiceLinkedRole` on that role, as the example policies of the
  [Contributor Insights IAM page](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/Contributor_Insights_IAM.html)
  and the [Kinesis Data Streams IAM page](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/kds_iam.html)
  allow it beside the operation, and the
  [global tables security page](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/globaltables-security.html)
  lists it among the permissions for creating a global table, with the role's service as `iam:AWSServiceName` and `aws:CalledVia`
  `dynamodb.amazonaws.com`, the service creating it. It is decided before the operation runs: a caller IAM refuses
  it gets an `AccessDeniedException`, and neither the role nor the feature is made. The role
  is made once the operation succeeds, so an operation DynamoDB refuses makes none. A disable, and any call once the
  account has the role, needs nothing of IAM. A request an API Gateway integration or a Step Functions task makes as
  its role needs the same of that role, and one an integration makes for the caller it passes through the same of
  that caller, decided before the request is made, and has the service-linked role made once it succeeds. An
  integration with neither is decided by resource policies alone, and no resource policy lets it create the role.
  The multi-account global tables page also says DynamoDB creates
  `AWSServiceRoleForDynamoDBGlobalTableSettingsManagement` for the first multi-account replica, but no AWS source
  gives that role's service principal, so nothing asks for it.
  `AWSServiceRoleForDynamoDBReplication` starts with no attached policy: the global tables page calls its policy
  `AWSServiceRoleForDynamoDBReplicationPolicy`, which no AWS managed policy is named, and the managed policy
  reference's `DynamoDBReplicationServiceRolePolicy` names no role. The legacy (2017.11.29) `CreateGlobalTable` and
  `UpdateGlobalTable` ask for nothing more and make no role: the Service Reference authorizes each by its own action
  alone, the legacy [IAM page](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/gt_IAM.html)'s
  example policies grant `dynamodb:CreateGlobalTable` alone, and its sentence saying DynamoDB creates a
  service-linked role "When you create a global table for the first time" leaves the role's name empty.
- `dynamodb:ReturnValues` and `dynamodb:ReturnConsumedCapacity` are read from the request member
  [AWS's emulator of DynamoDB](https://github.com/aws/aws-emulator/tree/main/services/service-com-amazonaws-dynamodb-dynamodb-20120810)
  gives each from, for the actions the Service Authorization Reference gives them, as the generated DynamoDB
  condition key table records it: `ReturnValues` on a `PutItem`, `UpdateItem` or `DeleteItem`, and on a PartiQL
  `UPDATE` or `DELETE` its `ReturnValuesOnConditionCheckFailure`, `NONE` when the request leaves it out, and
  `ReturnConsumedCapacity` on a `GetItem`, `BatchGetItem`, `BatchWriteItem`, `PutItem`, `UpdateItem`, `DeleteItem`,
  `Query` or `Scan`, absent when the request leaves it out. A single-item write's
  `ReturnValuesOnConditionCheckFailure` gives neither, and neither does a 2011-12-05 request.

## IAM transaction and statement keys

With IAM enforcement enabled, an item of a transaction and a statement of a batch or a transaction are checked with
the keys
[AWS's emulator of DynamoDB](https://github.com/aws/aws-emulator/tree/main/services/service-com-amazonaws-dynamodb-dynamodb-20120810)
gives them, for the actions the Service Authorization Reference gives each key, as the generated DynamoDB condition
key table records it:

- `dynamodb:EnclosingOperation` names the operation it is performed inside: `TransactWriteItems`,
  `TransactGetItems`, `ExecuteTransaction` or `BatchExecuteStatement`. A request of its own action gives none. The
  Service Authorization Reference does not give the key to `dynamodb:ConditionCheckItem`; the
  [transactions page](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/transaction-apis-iam.html)'s
  example allowing only transactional operations conditions it on the key, so a check carries it too.
- An item of a `TransactWriteItems` gives its `ReturnValuesOnConditionCheckFailure` as `dynamodb:ReturnValues`,
  `NONE` when it leaves it out, as does a PartiQL `UPDATE` or `DELETE` of a batch or a transaction. A
  `StringEquals` condition on `NONE` therefore admits an item asking for nothing, and a `Null` condition finds the
  key on every item.
- An item of a `TransactWriteItems` or `TransactGetItems` gives the transaction's `ReturnConsumedCapacity` as
  `dynamodb:ReturnConsumedCapacity`, absent when the transaction leaves it out.
- A `Get` of a `TransactGetItems` gives its `dynamodb:Select` as [IAM selection](#iam-selection) describes.

An item or a statement is read by the members botocore models it with alone; another member it carries is not read.

`dynamodb:FullTableScan` tells whether a PartiQL `SELECT`, or a transaction's `EXISTS`, reads its whole table or
index, as the emulator decides it: `false` when the top-level `AND` of its `WHERE` clause compares the partition key
of the table, or of the index it reads, equal to a value, and `true` otherwise. The
[PartiQL IAM page](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/ql-iam.html)'s example denying
full table scans conditions a Deny on `"Bool": {"dynamodb:FullTableScan": "true"}`. A statement on a table Floci does
not find gives none.

### Tables encrypted with a KMS key {#kms-keys}

`CreateTable`, `UpdateTable`, `ImportTable` and the restores store the ARN of the key their `KMSMasterKeyId` names, which
`DescribeTable` returns; a key ID or an alias is read in the table's account and Region. A key that does not exist there,
is disabled or pending deletion, or is not a symmetric encryption key is a `ValidationException`. While a table's key is
disabled or pending deletion, no item of the table can be read or written and its key cannot be changed: each is an
`AccessDeniedException` with KMS's message. Both hold with IAM enforcement on or off.

With IAM enforcement enabled, the caller needs permissions on the key as the
[developer guide](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/encryption.usagenotes.html) says:

| Operation | The caller needs on the key |
|---|---|
| `CreateTable`, `UpdateTable`, `ImportTable`, `RestoreTableFromBackup`, `RestoreTableToPointInTime` choosing a customer managed key | `kms:Encrypt`, `kms:Decrypt`, `kms:ReEncryptFrom`, `kms:ReEncryptTo`, `kms:GenerateDataKey`, `kms:GenerateDataKeyWithoutPlaintext`, `kms:DescribeKey` and `kms:CreateGrant` |
| The same choosing the AWS managed key | `kms:CreateGrant` |
| Every read or write of items, by the item operations, batches, transactions or PartiQL, and `SearchVectors`, `StartBulkPutItems` and `ExportTableToPointInTime` | `kms:Decrypt` |
| `UpdateContributorInsights` on the table or its index | `kms:Decrypt` |

- Each request has `kms:ViaService` `dynamodb.<Region>.amazonaws.com`, `aws:CalledVia` `dynamodb.amazonaws.com` and, but
  for `kms:DescribeKey`, the encryption context keys `kms:EncryptionContext:aws:dynamodb:tableName` and
  `kms:EncryptionContext:aws:dynamodb:subscriberId`, the table's name and its account. The `kms:CreateGrant` one has
  `kms:GrantIsForAWSResource` `true` and the grant the page's example event gives: for DynamoDB's principal in the
  Region, which also retires it (`kms:GranteePrincipal`, `kms:RetiringPrincipal`), constrained to that encryption context
  (`kms:GrantConstraintType` `EncryptionContextSubset`), with `kms:GrantOperations` `DescribeKey`, `GenerateDataKey`,
  `Decrypt`, `Encrypt`, `ReEncryptFrom`, `ReEncryptTo` and `RetireGrant`.
- [AWS's emulator of DynamoDB](https://github.com/aws/aws-emulator/tree/main/services/service-com-amazonaws-dynamodb-dynamodb-20120810)
  decides `kms:Decrypt` for the calls on items too. The bulk put items page says of it "If the caller does not have it,
  StartBulkPutItems returns an AccessDeniedException and no operation starts", and the
  [Contributor Insights IAM page](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/Contributor_Insights_IAM.html)
  "For tables encryped by KMS key, the user needs to have kms:Decrypt permissions in order to update Contributor
  Insights".
- The AWS managed key's policy lets every principal of the account use it through DynamoDB, so a caller needs no policy
  of its own for it, but a policy that denies the action still refuses it.
- An `UpdateTable` whose `ReplicaUpdates` give the table's home Region a `KMSMasterKeyId` chooses the table's key, as an
  `SSESpecification` does. The key of another replica is kept and shown by `DescribeTable`, and is not checked: Floci
  serves every replica from the one table.
- A restore without `SSESpecificationOverride` chooses its source's key for the new table. The source's key must be usable
  with one too.
- A Step Functions task, an API Gateway integration and an AppSync data source are checked as their role.
- A table encrypted with a key DynamoDB owns, the default, needs no KMS permission.

AWS asks KMS for a table's key "once every 5 minutes per caller with active traffic"
([how it works](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/encryption.howitworks.html)). With the
[`aws` profile](../configuration/fidelity.md) Floci does the same: a caller who was allowed is checked again after
`FLOCI_SERVICES_DYNAMODB_TABLE_KEY_REFRESH_SECONDS`, 300 there, so a permission that is taken away stops the caller only
then. By default it is 0, which checks every request. A refusal is never kept, each access key has an answer of its own,
a role that a service calls as is checked each time, and a key that is disabled or pending deletion stops every request
at once.

AWS documents no error for a refused or unusable key except `StartBulkPutItems`' `AccessDeniedException`, which Floci
answers for the others too.

Not checked: `GetRecords` on a table's stream, and the writes of an IoT rule, whose role is not checked for the table
either; CloudFormation stacks, which are not checked for the tables they create; and whether the caller may use the key
a table is moved off, or a backup's when the restore gives another. With the [DynamoDB Local
backend](#dynamodb-local-backend) only choosing a key is checked, as DynamoDB Local does not keep a table's encryption.

## Supported Actions

| Action | Description |
|---|---|
| `CreateTable` | Create a table with indexes |
| `DeleteTable` | Delete a table |
| `DescribeTable` | Get table metadata |
| `ListTables` | List all tables |
| `DescribeLimits` | Get the default account and table capacity quotas, which `CreateTable` and `UpdateTable` enforce |
| `DescribeEndpoints` | Get Floci's own host and port as the endpoint |
| `UpdateTable` | Update throughput, indexes, streams |
| `PutItem` | Write an item |
| `GetItem` | Read an item by primary key |
| `DeleteItem` | Delete an item |
| `UpdateItem` | Partially update an item |
| `Query` | Query by partition key with optional filter |
| `Scan` | Full table scan with optional filter |
| `SearchVectors` | Rank a vector index by distance from a query vector |
| `BatchWriteItem` | Write/delete up to 25 items across tables |
| `BatchGetItem` | Read up to 100 items across tables |
| `TransactWriteItems` | ACID write transaction |
| `TransactGetItems` | ACID read transaction |
| `ExecuteStatement` | Run one PartiQL `SELECT`, `INSERT`, `UPDATE` or `DELETE` statement |
| `BatchExecuteStatement` | Run several PartiQL statements, all reads or all writes, each of another item and answered or failed on its own |
| `ExecuteTransaction` | Run PartiQL statements as one transaction, all reads or all writes |
| `DescribeTimeToLive` | Get TTL configuration |
| `UpdateTimeToLive` | Enable/disable TTL on a table |
| `TagResource` | Tag a table |
| `UntagResource` | Remove tags |
| `ListTagsOfResource` | List tags |
| `PutResourcePolicy` | Attach or replace a table's or a stream's resource-based policy, optionally only at an `ExpectedRevisionId` |
| `GetResourcePolicy` | Get a table's or a stream's resource-based policy and its revision ID |
| `DeleteResourcePolicy` | Delete a table's or a stream's resource-based policy, optionally only at an `ExpectedRevisionId` |
| `DescribeContinuousBackups` | Get the point-in-time recovery status and restore window |
| `UpdateContinuousBackups` | Enable or disable point-in-time recovery |
| `UpdateContributorInsights` | Enable or disable CloudWatch Contributor Insights on a table or global secondary index |
| `DescribeContributorInsights` | Get the Contributor Insights status, mode and rule names of a table or global secondary index |
| `ListContributorInsights` | List the tables and global secondary indexes with Contributor Insights enabled |
| `RestoreTableToPointInTime` | Create a new table from a table as it was at a point in time |
| `CreateBackup` | Take an on-demand backup of a table |
| `DescribeBackup` | Get a backup and the table it was taken from |
| `ListBackups` | List backups by table, type and creation time |
| `DeleteBackup` | Delete a backup |
| `RestoreTableFromBackup` | Create a new table from a backup |
| `DescribeKinesisStreamingDestination` | List Kinesis streaming destinations |
| `EnableKinesisStreamingDestination` | Enable Kinesis streaming for a table |
| `UpdateKinesisStreamingDestination` | Update timestamp precision on an active Kinesis destination |
| `DisableKinesisStreamingDestination` | Disable Kinesis streaming for a table |
| `ExportTableToPointInTime` | Export table data, or the changes of a period, to S3 |
| `CreateGlobalTable` | Make an existing table a global table (2017.11.29) |
| `DescribeGlobalTable` | Read a global table's replication group |
| `UpdateGlobalTable` | Add or remove replica regions |
| `ListGlobalTables` | List global tables in pages, optionally filtered by region |
| `DescribeGlobalTableSettings` | Read each replica's capacity, billing mode, table class and auto scaling |
| `UpdateGlobalTableSettings` | Change them: write capacity and billing mode for every replica, read capacity and table class per replica |
| `DescribeTableReplicaAutoScaling` | Read the auto scaling settings of every replica and its global secondary indexes |
| `UpdateTableReplicaAutoScaling` | Set write auto scaling for every replica and read auto scaling for one replica |
| `DescribeExport` | Get export status and metadata |
| `ListExports` | List exports, optionally filtered by table ARN |
| `ImportTable` | Create a table and load DynamoDB JSON from S3 into it |
| `DescribeImport` | Get import status and metadata |
| `ListImports` | List imports, optionally filtered by table ARN |
| `StartBulkPutItems` | Write DynamoDB JSON records from S3 into an existing table, each with an optional condition |
| `DescribeBulkOperation` | Get bulk operation status, progress counters and failure details |
| `ListBulkOperations` | List the bulk operations of the last 90 days, most recent first |
| `CancelBulkOperation` | Stop a running bulk operation; items already written stay |

`CreateTable` and `UpdateTable` store the `WarmThroughput` of a table and of its global secondary indexes, and DescribeTable reports it. Pre-warming finishes at once, so DescribeTable always shows `ACTIVE`.

## Legacy 2011-12-05 clients

The JSON 1.0 target `DynamoDB_20111205` supports `DescribeTable`, `Query` and
`BatchWriteItem`. These operations use the selected DynamoDB backend and the
caller's account and region. Table schemas, query conditions and continuation
keys, batch delete keys, unprocessed writes and consumed capacity are translated
between the two API versions. Missing tables return `ResourceNotFoundException`.
Other operations under this legacy target return `UnknownOperationException`;
the modern target remains the full API.

With IAM enforcement enabled, a `Query` or `BatchWriteItem` under this target gives `dynamodb:LeadingKeys` and
`dynamodb:Attributes` from the older API's own members (`HashKeyValue`, `RangeKeyCondition`, `AttributesToGet`, a
put's `Item`, a delete's `HashKeyElement` and `RangeKeyElement`), and a `Query` gives `dynamodb:Select`, so a policy
scoping access by these keys holds for both API versions. It gives none of the request values, which are read from
generated data about the 2012-08-10 API. AWS's documentation of the older API says nothing about condition keys.

The explicit Boto 2 suite in `compatibility-tests/sdk-test-python/legacy/`
exercises table discovery, paginated key queries and
batch deletion against the same tables used by Boto 3. The wire contracts follow
the AWS [2011-12-05 DescribeTable](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/API_DescribeTables_v20111205.html),
[Query](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/API_Query_v20111205.html)
and [BatchWriteItem](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/API_BatchWriteItem_v20111205.html)
documentation.

## IAM selection

With IAM enforcement enabled, `dynamodb:Select` is the selection
[AWS's emulator of DynamoDB](https://github.com/aws/aws-emulator/tree/main/services/service-com-amazonaws-dynamodb-dynamodb-20120810)
authorizes a read with, as the generated DynamoDB condition key table records it. A `GetItem`, each table of a
`BatchGetItem` and each `Get` of a `TransactGetItems` give `SPECIFIC_ATTRIBUTES` when they name a projection and
`ALL_ATTRIBUTES` when they do not. A `Query` or `Scan` gives the `Select` it states, else `SPECIFIC_ATTRIBUTES` when
it names a projection, `ALL_PROJECTED_ATTRIBUTES` when it reads an index, and `ALL_ATTRIBUTES` otherwise. Blank
expressions and empty lists name no projection. A PartiQL statement gives no `dynamodb:Select`, as the emulator
authorizes one with none. Legacy Query uses `Count` and `AttributesToGet` for the same purpose.

## IAM attributes

With IAM enforcement enabled, `dynamodb:Attributes` is the top-level attributes a request names, as the developer
guide defines the key ("specified in the request parameters"), for the actions the Service Authorization Reference
gives it, as the generated DynamoDB condition key table records it:

- Each member botocore types as attribute names: the keys of a `Key`, `Item`, `ExclusiveStartKey`, `Expected`,
  `AttributeUpdates`, `KeyConditions`, `QueryFilter` or `ScanFilter`, the names in `AttributesToGet`, and the values
  of `ExpressionAttributeNames`. A name inside an attribute value's map is nested, not top-level, and is not given.
- Each expression
  [AWS's emulator of DynamoDB](https://github.com/aws/aws-emulator/tree/main/services/service-com-amazonaws-dynamodb-dynamodb-20120810)
  checks the request's names against, parsed in its own grammar: the top-level attribute of each path a
  `ProjectionExpression`, `KeyConditionExpression`, `FilterExpression`, `ConditionExpression` or `UpdateExpression`
  reads or writes, its `#name` tokens resolved by the `ExpressionAttributeNames` beside it.
- A PartiQL statement gives the attributes it names: a `SELECT`'s columns, `WHERE` and `ORDER BY`, an `INSERT`'s
  item, an `UPDATE`'s targets, the attributes its values read and its `WHERE`, and a `DELETE`'s `WHERE`.
- Each table of a batch, and each item or statement of a transaction, gives those of its own entry.

`dynamodb:Attributes` describes the attributes named in the request, not all attributes returned. An attributes-only
condition does not require a projection; use a `dynamodb:Select` condition when the policy must require specific
attributes. As the developer guide notes, a policy on the key lists the table's key attributes too, which a request
naming its key names.

## IAM leading keys

With IAM enforcement enabled, `dynamodb:LeadingKeys` is the partition key values a request addresses, as
[AWS's emulator of DynamoDB](https://github.com/aws/aws-emulator/tree/main/services/service-com-amazonaws-dynamodb-dynamodb-20120810)
reads them for the actions the Service Authorization Reference gives the key, as the generated DynamoDB condition
key table records it:

- A `GetItem`, `PutItem`, `UpdateItem` or `DeleteItem` gives the partition attribute of its `Key` or `Item`, each
  table of a `BatchGetItem` or `BatchWriteItem` that of each key and item it names, and each item of a transaction
  that of its own key or item, as the request of its own action does.
- A `Query` gives the value its key condition compares the partition key equal to, or the first value of the
  legacy `KeyConditions` entry comparing it `EQ`: the table's partition key, or that of the index it names.
- A PartiQL `INSERT` gives the partition attribute of the item it stores. A `SELECT`, `UPDATE`, `DELETE` or `EXISTS`
  gives the value the top-level `AND` of its `WHERE` clause compares the partition key of its table or index equal
  to, the first where it compares it twice. A clause pinning it by `OR`, `IN` or a range pins none. A statement
  request is read on the table its statement names, whatever `TableName` it carries.
- A `Scan`, and a statement pinning no partition, give none. A `ForAllValues` condition holds for a request giving
  none, so add `"Null": {"dynamodb:LeadingKeys": "false"}` to require one.

A number is given in the canonical form DynamoDB stores it in, so `12345.0` and `12345` address one partition. A binary
is given as the standard base64 of its bytes. The developer guide supports only `BinaryEquals` on a binary partition
key, which compares the bytes each side encodes; Floci gives the string operators that text too. A request one of whose
partition values has no such text, as a `BOOL`, a missing partition attribute or a number outside the range DynamoDB
stores, gives none at all.

## Legacy conditional requests

Legacy `QueryFilter` and `ScanFilter` honor `ConditionalOperator`: `OR` retains an
item when any condition matches; `AND`, including the omitted default, requires
every condition. Read limits and scanned counts apply before filtering.

The native backend accepts `KeyConditions` together with `FilterExpression`.
For legacy `Expected` conditions it also accepts `ComparisonOperator` with a single
`Value`, including EQ and NE, just as the live AWS service does. Supplying both
`Value` and `AttributeValueList`, omitting a required operand, or supplying the wrong
number of operands returns `ValidationException` without changing the item.
`NULL` and `NOT_NULL` take no operands.

A member of a request that is null, at any depth, is read as one the request does not have, so a null `TableName`
names no table, not one called `null`. A null entry of a list or of a map is still refused, as are a null attribute
value and a null member `SearchVectors` requires.

These behaviors were verified against AWS in `us-east-1` on October 12, 2026:
40 pairs of equivalent conditional writes, matching and nonmatching queries,
and 30 operand cases for each of `PutItem`, `UpdateItem` and `DeleteItem`.
The SDK regression cases and recorded error messages are in
`compatibility-tests/sdk-test-python/tests/test_dynamodb_legacy_expected.py` and
`tests/fixtures/dynamodb-legacy-expected-aws.json` within that suite.

AWS's [ExpectedAttributeValue documentation](https://docs.aws.amazon.com/sdk-for-python/v4/reference/clients/dynamodb/structures/ExpectedAttributeValue/)
describes the parameter families as incompatible more broadly. Floci preserves
the combinations accepted by the live service; this does not make every mixture
of legacy and expression parameters valid.

## Streams {#streams}

DynamoDB Streams are supported via a separate target (`DynamoDBStreams_20120810`):

| Action | Description |
|---|---|
| `ListStreams` | List all streams |
| `DescribeStream` | Get stream and shard info |
| `GetShardIterator` | Get a shard iterator by position, sequence number or timestamp |
| `GetRecords` | Read stream records from a shard |

Redshift zero-ETL integrations can consume these stream records directly. See the
[Redshift DynamoDB zero-ETL](redshift.md#dynamodb-zero-etl) section for the supported sources and targets,
landing table, current-state table, checkpoint, and retry behavior.

Stream records are held in memory. `POST /_floci/state/reset` removes every stream along with the
tables, so `ListStreams` and `DescribeStream` no longer return the streams of tables created before
the reset.

### Shards, iterators and retention

By default a stream has one shard, which stays open until the stream is disabled, and keeps its
latest 1,000 records. A table's first stream names it `shardId-0000000001-00000000001`, and each
later stream of the table numbers its shards after the last one's. Shard iterators do not expire and
records do not age out. Four settings bring a stream closer to AWS. Each is off unless you set it:

- `FLOCI_SERVICES_DYNAMODB_STREAM_SHARD_COUNT` gives each stream that many open shards. An item's
  changes go to the shard its partition key picks, so they stay in order, as on AWS, where each table
  partition writes to a shard of its own. Changes to different items can land on different shards.
- `FLOCI_SERVICES_DYNAMODB_STREAM_SHARD_ROLLOVER_SECONDS` closes each open shard once it has been
  open that long, and a child shard, whose `ParentShardId` names it, takes its keys. A consumer reads
  a parent to its end before its children, as Floci's Lambda event source mappings, EventBridge Pipes
  and Redshift zero-ETL integrations do. On AWS, shards close and split on their own.
- `FLOCI_SERVICES_DYNAMODB_STREAM_ITERATOR_EXPIRY_ENABLED` expires a shard iterator 15 minutes after
  it is returned, as AWS does, and `GetRecords` then answers `ExpiredIteratorException`. The
  `NextShardIterator` of each `GetRecords` call has 15 minutes of its own.
- `FLOCI_SERVICES_DYNAMODB_STREAM_RETENTION_ENABLED` trims records 24 hours after they are written and
  drops a closed shard 24 hours after it closes, as AWS does. A disabled stream goes 24 hours after it
  is disabled, when AWS has deleted its records. `GetShardIterator` then refuses a
  sequence number the shard has trimmed with `TrimmedDataAccessException`, and one it never held with
  `ValidationException`, as AWS does.

Disabling a stream closes its open shards, each with an `EndingSequenceNumber`, and what they hold
stays readable. A `GetRecords` call that reaches the end of a closed shard returns no
`NextShardIterator`. `GetShardIterator` for a shard the stream does not have answers
`ResourceNotFoundException`. A table keeps its earlier streams, as on AWS. Enabling its stream
again, or deleting the table, leaves the stream it had `DISABLED` and readable, and `ListStreams`
lists the streams of a table newest first. Each stream keeps its own resource-based policy. After
the table is deleted, that policy can still be read and deleted, but not replaced. While its stream
is disabled, a table's description leaves out `StreamSpecification` and keeps `LatestStreamArn`.

The records of a disabled stream are kept compressed, and unpacked when they are read.

A stream keeps its `StreamViewType` for good, as on AWS. `UpdateTable` refuses to enable a stream on a
table that has one, so disable it first. A CloudFormation update with another `StreamViewType` does both, for
`AWS::DynamoDB::Table` and `AWS::DynamoDB::GlobalTable` (CDK's `TableV2`): the old stream ends `DISABLED` with
its records, and `Fn::GetAtt` `StreamArn` answers the new stream's ARN. For a global table with
multi-Region eventual consistency, the default, AWS allows it only while the table has one replica. Floci does not
check that.
A function that reads `NewImage` or `OldImage` must be changed together with the view type.

If that update fails, the rollback turns the original stream back on, so its triggers keep receiving records.
CloudFormation describes a rollback as the return to the previous working state, but AWS does not say what happens
to the stream. Two Floci limits remain. A record written between the update and its rollback
is only in the stream of the failed update. The table gets another stream when the rollback cannot turn the original
one back on: with DynamoDB Local as the engine, or when a restart or retention has removed the original. Floci
then logs a warning that triggers on the original stream receive nothing. A replica that comes back with a rollback
has none of the settings `UpdateGlobalTableSettings` gave it.

The 1,000-record limit is for the whole stream: the oldest record goes
first, whichever shard holds it. AWS has no such limit, so if a consumer can fall more than 1,000
records behind, for example one that starts at `LATEST` before a large seed, raise it with
`FLOCI_SERVICES_DYNAMODB_STREAM_MAX_RECORDS`. A closed shard that holds no records is dropped once
the shard that replaced it has closed too, so a stream that rolls over lists at most two generations
of shards while idle, and otherwise only the shards that still hold records.

### Stream labels

A stream's ARN ends with its label, the time it was enabled, so it differs from the one in production. For a template
that names a stream by its literal ARN, such as a Lambda event source mapping, give the table's stream this label:

```bash
FLOCI_SERVICES_DYNAMODB_STREAM_LABELS=111111111111/eu-west-1/orders=2024-01-04T12:39:11.252
```

The first stream of the table gets it each time the table is created. A stream that is enabled again gets a new label,
as on AWS. The setting applies to the native backend.

## Transaction conflicts

By default, transactions that touch the same items wait for each other and then all go through,
one at a time. On AWS, a `TransactWriteItems` keeps its items busy until it commits, and requests
that reach a busy item are rejected instead:

- a `PutItem`, `UpdateItem` or `DeleteItem`, or a PartiQL `ExecuteStatement` that writes one item,
  fails with `TransactionConflictException`;
- another `TransactWriteItems`, or a `TransactGetItems`, is cancelled with
  `TransactionCanceledException`, and the item gets the reason `TransactionConflict`
  ("Transaction is ongoing for the item"). Its other items get `None`;
- a `GetItem`, `Query` or `Scan` is not affected.

To exercise code that handles those failures, such as a retry loop, set
`FLOCI_SERVICES_DYNAMODB_TRANSACTION_CONFLICTS_ENABLED=true`. A `TransactWriteItems` then keeps its
items busy from the moment its conditions hold until 10 milliseconds after it commits, about as long
as a write transaction takes on AWS, and answers when that time is up. A client that waits for one transaction before it sends
the next never sees a conflict; requests that overlap a transaction on its items do. A cancelled or
rejected request changes nothing, so it can be retried as it was sent.

The busy time is fixed, so the share of transactions that conflict under a given load is not AWS's.
A `BatchWriteItem`, or a write that is not part of a transaction, does not make other requests
conflict. The setting works with the native backend only; with the `local` backend Floci does not
start.

## Throttling of hot partition keys

By default, Floci never throttles a request. On AWS, a partition takes at most 1,000 write units and 3,000 read units
per second, and a key that needs more is refused. To see whether a design has hot keys, and to exercise the code that
handles the refusal, give each partition key a limit:

- `FLOCI_SERVICES_DYNAMODB_PARTITION_WRITE_UNITS_PER_SECOND=1000`
- `FLOCI_SERVICES_DYNAMODB_PARTITION_READ_UNITS_PER_SECOND=3000`

A lower number makes a key hot with less load. Each limit works without the other, and reads and writes do not take
units from each other. A limit counts for each partition key of a table and of a global secondary index on its own:

- a request passes while its key has units left, and then takes its whole cost, also when that is more than what is
  left. The following seconds pay the rest: 400 units at a limit of 100 block the key for four seconds;
- unused units are not saved up;
- a failed condition takes units too. On a hot key, the throttling error comes instead of
  `ConditionalCheckFailedException`;
- a global secondary index with a key that is hot for writes refuses every write to the table until the key has units
  again, also a write of an item that is not in the index. AWS refused nearly all of them. A key that is hot for reads
  refuses only its own reads.

A refused request changes nothing. It fails with `ThrottlingException` on an on-demand table and with
`ProvisionedThroughputExceededException` on a provisioned one. The throttling reasons name the table or the index, for
example `TableWriteKeyRangeThroughputExceeded` or `IndexReadKeyRangeThroughputExceeded`.

| Request | On a hot key |
|---|---|
| `PutItem`, `UpdateItem`, `DeleteItem`, `GetItem`, `Query`, `ExecuteStatement` with a key | Fails |
| `BatchWriteItem`, `BatchGetItem` | Returns the refused items in `UnprocessedItems` or `UnprocessedKeys`. Fails when all items are refused |
| `BatchExecuteStatement` | The refused statement has an `Error`, the others run |
| `TransactWriteItems`, `TransactGetItems`, `ExecuteTransaction` | Fails as a whole when one key is hot, also the key of a `ConditionCheck`. A transaction takes twice the units from the keys of a table, and the usual units from those of an index |

A throttled `TransactWriteItems` has two answers, as measured on AWS on 2026-12-30. The guide names only the second one:

- when throttling is the only reason, it fails with one of the two exceptions above;
- when another item of the transaction has a reason of its own, for example a false condition, it fails with
  `TransactionCanceledException`. The reason of the item on the hot key is `ThrottlingError` on an on-demand table and
  `ProvisionedThroughputExceeded` on a provisioned one.

`Scan`, a PartiQL `SELECT` without a partition key and `SearchVectors` are not limited. Neither are TTL deletes, imports
and bulk puts, which take no write capacity on AWS either. AWS can keep several keys in one partition, split a busy one,
and lets a key burst for a short time. Floci does none of this, so only the units per second decide. The settings work
with the native backend only; with the `local` backend Floci does not start.

## Attribute order

AWS returns the top-level attributes and every map key in a new random order on some operations.
Floci does the same on the `ReturnValues` of `PutItem`, `UpdateItem` and `DeleteItem`, on the
`Item` of a failed condition check, on `TransactGetItems`, and on the `Item` of a
`TransactWriteItems` cancellation reason. Each map is shuffled on its own. Lists and sets keep their order.

`GetItem`, `Query`, `Scan`, `BatchGetItem`, PartiQL and Streams return the same order on every call, as on AWS.
As on AWS, a map written through `PutItem`, `BatchWriteItem`, `TransactWriteItems` or the values of `UpdateItem`
is stored with its keys sorted by code point. A PartiQL literal keeps the order it is written in. An update sorts
each map on its document path again and leaves the other maps as they are. A value copied from another attribute
keeps the order of that attribute.
Set `FLOCI_SERVICES_DYNAMODB_RANDOMIZE_ATTRIBUTE_ORDER=false` to turn the shuffle off. The setting works with the native backend only. With the `local` backend, responses keep the order DynamoDB Local returns.

## Lone surrogates

As on DynamoDB, a lone UTF-16 surrogate in a request, such as `"\ud800"`, is read as `?` in key and attribute
values. In an attribute name it is refused. The same applies to the records `ImportTable` and `StartBulkPutItems` read from S3, and to
the keys IAM conditions such as `dynamodb:LeadingKeys` are checked against.

## Time to Live

With TTL enabled, a sweep runs every 60 seconds and deletes the items whose TTL attribute holds an
epoch time in the past, no more than five UTC calendar years old. Older timestamps, including zero,
are ignored by the sweeper. Each deletion writes a `REMOVE` record to the table's stream and is
forwarded to an active Kinesis streaming destination. Between sweeps, expired items remain visible
to reads until they are physically deleted, as on AWS. Use a filter expression on the TTL attribute
to exclude expired items from a Query or Scan result.

As in AWS, the records of a TTL deletion carry the DynamoDB service identity, which a `DeleteItem`
removal does not. The member names depend on where the record is read. The DynamoDB Streams API
(`GetRecords`) capitalises them, as the SDK's `Identity` shape expects:

```json
"userIdentity": {"PrincipalId": "dynamodb.amazonaws.com", "Type": "Service"}
```

The records that Lambda event source mappings and EventBridge Pipes deliver and filter use the
lowercase names the DynamoDB developer guide shows, and so does the Kinesis streaming destination
record:

```json
"userIdentity": {"type": "Service", "principalId": "dynamodb.amazonaws.com"}
```

A Lambda event source mapping or an EventBridge pipe that should see only TTL deletions filters on
it with the pattern
`{"userIdentity": {"type": ["Service"], "principalId": ["dynamodb.amazonaws.com"]}}`.

## Warm throughput

The built-in backend reports warm throughput for tables and global secondary indexes
with at least their current provisioned read/write capacity. A capacity increase
raises that resource's persisted warm peak; a later decrease retains the peak.
New on-demand resources start with 12,000 read units and 4,000 write units. Billing
mode changes retain a higher recorded peak.

`CreateTable`, `UpdateTable`, index creation and updates, and
[Application Auto Scaling registration](applicationautoscaling.md#dynamodb-capacity-at-registration)
share this behavior. Explicit prewarming requests are not implemented. A legacy
stored table or index without peak fields uses its current capacity as a floor;
peak history that was never stored cannot be recovered.

Registration serializes capacity changes with table create, update and delete.
If a storage operation reports failure before target replacement, it restores the
selected capacity and decoded stored warm value and attempts to persist that
restoration. The table and target stores do not share a transaction. Persistence
errors hidden by a backend, compensation failures, intermediate reads and process
loss retain their backend-specific limits.

## Local secondary index reads

A Query filter can use only attributes projected into the local secondary index,
even with `ALL_ATTRIBUTES`. A Scan that selects `ALL_ATTRIBUTES` or requests an
unprojected attribute evaluates its filter against the fetched full items.
A projected-only Scan or `COUNT` evaluates its filter against the index projection.

When a read fetches base items through a local secondary index, consumed capacity
includes every evaluated base item before filtering. Filtering out one or all
returned items does not remove that fetch cost. The original `INDEXES` response
and the table's consumed-capacity metric use the same captured charge.

## CloudWatch capacity metrics

With the native backend and CloudWatch Metrics enabled, `PutItem`, `GetItem`,
`DeleteItem`, `UpdateItem`, `Query`, `Scan`, `BatchWriteItem` and `BatchGetItem`
publish their actual consumed capacity in `AWS/DynamoDB`, even when
`ReturnConsumedCapacity` is omitted or `NONE`. Table and local secondary index
usage share `TableName`; global secondary index usage has both `TableName` and
`GlobalSecondaryIndexName`. Conditional write refusals publish their consumed
write cost while preserving the ordinary error response.

Read `ConsumedReadCapacityUnits` and `ConsumedWriteCapacityUnits` with `Sum` and
a 60-second period. A fully observed idle minute has an actual zero sample.
Provisioned tables and global secondary indexes publish
`ProvisionedReadCapacityUnits` and `ProvisionedWriteCapacityUnits` at five-minute
boundaries and when a changed capacity is observed. Fresh on-demand resources
have no provisioned samples; switching to on-demand retains historical samples.

Publication follows completed item operations and retains their captured account,
Region, table identity and numeric cost. A later `BatchWriteItem` failure publishes
only operations that returned before the failure. A failed `BatchGetItem` does
not retain read usage accumulated before its failure. Metric-storage exceptions
do not change an accepted item operation. Synchronous storage latency can still delay its
response. The item and metric stores share no transaction.

Retries are held in memory for up to one hour, with a maximum of 4,096 pending
samples. Idle discovery tracks up to 10,000 resources and 100,000 resource/metric
minutes; overload suppresses uncertain idle claims. Reset and shutdown discard
publisher state, and process loss can lose pending metrics. Publication checks
the current table identity and GSI membership, but does not serialize CloudWatch
storage with a concurrent table or index deletion. Metric history older than
15 days is removed, and an account keeps at most
`FLOCI_SERVICES_CLOUDWATCHMETRICS_MAX_STORED_DATAPOINTS` [entries](cloudwatch.md#metric-storage) in the namespace.
Five-minute gauges sample observed changes rather than reconstructing an exact time-weighted history.

This covers the eight native item APIs. Transactions, PartiQL, TTL, imports,
DynamoDB Local and vector-specific metrics are separate paths. It supplies metrics
for local workloads. Matching predefined policies use those real metrics through
[Application Auto Scaling target tracking](applicationautoscaling.md#native-dynamodb-target-tracking).

## CloudWatch request metrics

Once a minute Floci publishes what the requests of the ended minute did, in `AWS/DynamoDB`, with the names and
dimensions of the
[DynamoDB developer guide](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/metrics-dimensions.html):

| Metric | Dimensions | Counts |
|---|---|---|
| `SuccessfulRequestLatency` | `TableName`, `Operation` | How long each successful request took inside Floci, in milliseconds |
| `ReturnedItemCount` | `TableName`, `Operation` | The items that each `Query`, `Scan` and reading `ExecuteStatement` returned |
| `SystemErrors` | `TableName`, `Operation` | Requests that ended with an HTTP 500 |
| `ConditionalCheckFailedRequests` | `TableName` | Writes whose condition was false |
| `ThrottledRequests` | `TableName`, `Operation` | Requests that a [limit of the partition keys](#throttling-of-hot-partition-keys) refused. A batch counts only when all of its items are refused |
| `UserErrors` | none | All other requests that DynamoDB refused with an HTTP 400 |
| `AccountMaxReads`, `AccountMaxWrites`, `AccountMaxTableLevelReads`, `AccountMaxTableLevelWrites` | none | The quotas of `DescribeLimits`, every five minutes in each account and Region with a table (native backend) |

- The operations are the item operations, the batches, the transactions and those of PartiQL, whether the request comes
  from a client, from API Gateway, AppSync or Step Functions, and with either backend.
- A batch that names several tables has no `TableName`, as on AWS. AWS does not say what a transaction on several tables
  has; Floci counts it for each of them. `BatchExecuteStatement` and `ExecuteTransaction` have `OperationType` (`Read` or
  `Write`), too.
- Nothing is published for what did not happen, so an alarm on `SystemErrors` has missing data until there is one. The
  throttle events, such as `WriteThrottleEvents`, never have data.
- `UserErrors` leaves out what Floci refuses before DynamoDB sees it: requests that IAM denies and bodies with a value of
  the wrong type.
- Not published are the metrics of `GetRecords`, `TransactionConflict`, `TimeToLiveDeletedItemCount`, the utilization
  metrics and the dimension `Verb`.

## DynamoDB Local backend

By default Floci stores tables in its own engine, the `native` backend. With
`FLOCI_SERVICES_DYNAMODB_BACKEND=local`, Floci forwards DynamoDB calls to an
[Amazon DynamoDB Local](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/DynamoDBLocal.html)
instance that you run.

Floci keeps serving the DynamoDB and DynamoDB Streams APIs on port 4566, in JSON and CBOR, with
the same authentication, IAM enforcement and CRC32 checksums as the native backend. Each call is
forwarded to DynamoDB Local over SigV4-signed HTTP/1.1. Floci never retries a forwarded request.
Floci does not start DynamoDB Local. Run it yourself, for example as a container:

```yaml
services:
  dynamodb-local:
    image: amazon/dynamodb-local:3.3.1
    command: ["-jar", "DynamoDBLocal.jar", "-inMemory"]
  floci:
    image: floci/floci:latest
    ports:
      - "4566:4566"
    environment:
      FLOCI_SERVICES_DYNAMODB_BACKEND: local
      FLOCI_SERVICES_DYNAMODB_LOCAL_ENDPOINT: http://dynamodb-local:8000
    depends_on:
      - dynamodb-local
```

Do not start DynamoDB Local with `-sharedDb`. It merges every account and region into one database.

Floci is tested with DynamoDB Local 3.3.1 and does not check the version it connects to. It relies
on DynamoDB Local's fixed `ddblocal` ARNs and on its separate database per access key and region.
A version that changes either one breaks ARN translation or account and region isolation.

At startup Floci waits up to 30 seconds for DynamoDB Local to answer, then fails. Any
non-success answer to that probe fails startup at once. `GET /_floci/info` reports the active
backend in `dynamodb_backend` (`native` or `local`).

### Accounts, regions and ARNs

Each account and region is a separate DynamoDB Local namespace. Floci signs forwarded calls with
the access key `floci<account-id>` and the caller's region, and DynamoDB Local keeps one database
per access key and region. A call from account `000000000000` in `eu-west-1` is signed with access
key `floci000000000000` and region `eu-west-1`.

Table, index and stream ARNs in replies are public ARNs for the caller's account and region, such
as `arn:aws:dynamodb:eu-west-1:000000000000:table/Users`. Floci rewrites the `ddblocal` ARNs that
DynamoDB Local returns. Stream records carry the caller's region. An ARN for another account or
region is rejected.

### What Floci adds

- **Tags.** DynamoDB Local has no tagging, so Floci handles `TagResource`, `UntagResource`,
  `ListTagsOfResource` and `Tags` on `CreateTable` itself. It keeps the tags in its DynamoDB
  storage, in the file `dynamodb-local-tags.json`. The tags follow Floci's storage mode, so with
  `memory` storage they are lost when Floci restarts while the tables stay in DynamoDB Local.
- **Stream consumers.** Lambda event source mappings, EventBridge Pipes and other Floci stream
  consumers read the DynamoDB Local streams through the Streams API.
- **Time to live deletions.** DynamoDB Local deletes expired items itself and writes each deletion
  to the stream with the event name `UNKNOWN_TO_SDK_VERSION` and no `userIdentity`. Floci's
  `GetRecords` returns it as AWS writes it, a `REMOVE` record with the DynamoDB service
  `userIdentity` (see [Time to Live](#time-to-live)), so every stream consumer and event filter
  sees the AWS shape.

### Limits

- **No emulator reset.** `POST /_floci/state/reset` is refused with HTTP 409. Reset the DynamoDB
  Local instance instead.
- **No replicas.** Replicas and global table replica updates (`UpdateTable` with `ReplicaUpdates` or
  `GlobalTableWitnessUpdates`) are refused with a `ValidationException`. A CloudFormation global table with no extra replica
  regions deploys as a single table.
- **No `TableId`.** DynamoDB Local returns none, so `DescribeTable` has no `TableId` and
  CloudFormation `Fn::GetAtt` on `TableId` is empty.
- **Short names in batch replies.** Batch replies keyed by table always use the short table name,
  including when the request named the table by ARN.
- **No tag validation.** Floci does not check tag counts or tag keys.
- **Resource Explorer searches regions Floci knows.** DynamoDB Local cannot list its namespaces,
  so Resource Explorer lists every table in each region where Floci's storage holds at least one
  table record, including tables created there directly on DynamoDB Local. A region with no such
  record is not searched: one whose tables were all created directly on DynamoDB Local, or whose
  records were lost with `memory` storage.
- **No data migration.** Data does not move between `native` and `local`. After a switch, you see
  what that engine holds.
- **DynamoDB Local sets the feature set.** Operations and features follow DynamoDB Local; see the
  [DynamoDB Local documentation](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/DynamoDBLocal.html)
  for what it supports. The other sections of this page describe the native backend.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_DYNAMODB_ENABLED` | `true` | Enable or disable the service |
| `FLOCI_STORAGE_SERVICES_DYNAMODB_MODE` | *(global default)* | Storage mode override for DynamoDB (`memory`, `persistent`, `hybrid`, `wal`) |
| `FLOCI_STORAGE_SERVICES_DYNAMODB_FLUSH_INTERVAL_MS` | `5000` | Flush interval for `hybrid`/`wal` storage modes (milliseconds) |
| `FLOCI_STORAGE_SERVICES_DYNAMODB_ITEM_LAYOUT` | `single-file` | How items are laid out on disk: `single-file` or `per-table`. See [Item layout on disk](#item-layout-on-disk) |
| `FLOCI_STORAGE_SERVICES_DYNAMODB_ITEM_SHARDS` | `1` | With the `per-table` layout, how many files each table is split into |
| `FLOCI_SERVICES_DYNAMODB_VECTOR_INDEX_ALLOCATION_SECONDS` | `4` | Seconds a vector index added by `UpdateTable` spends in resource allocation |
| `FLOCI_SERVICES_DYNAMODB_VECTOR_INDEX_BACKFILL_SECONDS` | `10` | Seconds that index then spends backfilling before it goes `ACTIVE` |
| `FLOCI_SERVICES_DYNAMODB_TABLE_CREATING_MS` | `0` | Milliseconds `CreateTable` or a restore keeps a table `CREATING` |
| `FLOCI_SERVICES_DYNAMODB_TABLE_DELETING_MS` | `0` | Milliseconds `DeleteTable` keeps a table `DELETING` |
| `FLOCI_SERVICES_DYNAMODB_TABLE_UPDATING_MS` | `0` | Milliseconds an `UpdateTable` that changes throughput, billing mode, stream or table class keeps the table `UPDATING` |
| `FLOCI_SERVICES_DYNAMODB_GSI_ALLOCATION_MS` | `0` | Milliseconds a global secondary index added by `UpdateTable` stays in resource allocation, with the table `UPDATING` |
| `FLOCI_SERVICES_DYNAMODB_GSI_BACKFILL_MS` | `0` | Milliseconds a global secondary index added by `UpdateTable` stays backfilling, after allocation |
| `FLOCI_SERVICES_DYNAMODB_TTL_CHANGE_INTERVAL_MS` | `0` | Milliseconds after an `UpdateTimeToLive` change before the table takes another. AWS waits one hour. Native backend only |
| `FLOCI_SERVICES_DYNAMODB_LATEST_RESTORABLE_LAG_SECONDS` | `300` | Seconds `LatestRestorableDateTime` of point-in-time recovery trails the current time. Set `0` to restore the latest writes with `UseLatestRestorableTime` |
| `FLOCI_SERVICES_DYNAMODB_POINT_IN_TIME_HISTORY_MB` | `64` | MiB of point-in-time recovery history each table keeps. Past that, the oldest changes are dropped, and `EarliestRestorableDateTime` moves along. `0` keeps all of the recovery period. See [Point-in-time recovery](#point-in-time-recovery) |
| `FLOCI_SERVICES_DYNAMODB_MAX_POINT_IN_TIME_CHANGES` | *(unset)* | The number of changes that limited the history in earlier versions. `0` still keeps all of the recovery period. Any other value only logs a warning at the start: set `FLOCI_SERVICES_DYNAMODB_POINT_IN_TIME_HISTORY_MB` instead |
| `FLOCI_SERVICES_DYNAMODB_TABLE_KEY_REFRESH_SECONDS` | `0`, `300` with [`FLOCI_FIDELITY=aws`](../configuration/fidelity.md) | Seconds until a caller who was allowed to use a table's KMS key is checked for it again. `0` checks every request. See [Tables encrypted with a KMS key](#kms-keys) |
| `FLOCI_SERVICES_DYNAMODB_STREAM_SHARD_COUNT` | `1` | Open shards in each stream. See [Shards, iterators and retention](#shards-iterators-and-retention) |
| `FLOCI_SERVICES_DYNAMODB_STREAM_SHARD_ROLLOVER_SECONDS` | `0` | Seconds a stream shard stays open before a child shard takes its keys. `0` keeps shards open |
| `FLOCI_SERVICES_DYNAMODB_STREAM_ITERATOR_EXPIRY_ENABLED` | `false` | Expire stream shard iterators 15 minutes after they are returned, as AWS does |
| `FLOCI_SERVICES_DYNAMODB_STREAM_RETENTION_ENABLED` | `false` | Keep stream records, and shards once closed, for 24 hours, as AWS does |
| `FLOCI_SERVICES_DYNAMODB_STREAM_MAX_RECORDS` | `1000` | Most records each stream keeps across its shards; the oldest goes first. Must be at least `1` |
| `FLOCI_SERVICES_DYNAMODB_STREAM_LABELS` | *(none)* | Labels for the first stream of single tables, as comma-separated `ACCOUNT/REGION/TABLE=LABEL` entries. Native backend only. See [Stream labels](#stream-labels) |
| `FLOCI_SERVICES_DYNAMODB_TRANSACTION_CONFLICTS_ENABLED` | `false` | Reject requests that reach the items of a `TransactWriteItems` in flight, as AWS does, instead of making them wait. Native backend only. See [Transaction conflicts](#transaction-conflicts) |
| `FLOCI_SERVICES_DYNAMODB_PARTITION_WRITE_UNITS_PER_SECOND` | `0` | Write units each partition key of a table or a global secondary index can use per second before its writes are throttled. `0` turns the limit off. Native backend only. See [Throttling of hot partition keys](#throttling-of-hot-partition-keys) |
| `FLOCI_SERVICES_DYNAMODB_PARTITION_READ_UNITS_PER_SECOND` | `0` | Read units each partition key of a table or a global secondary index can use per second before its reads are throttled. `0` turns the limit off. Native backend only. See [Throttling of hot partition keys](#throttling-of-hot-partition-keys) |
| `FLOCI_SERVICES_DYNAMODB_RANDOMIZE_ATTRIBUTE_ORDER` | `true` | Return attributes and map keys in a random order where AWS does. Native backend only. See [Attribute order](#attribute-order) |
| `FLOCI_SERVICES_DYNAMODB_BACKEND` | `native` | Engine behind the DynamoDB API: `native` or `local`, case-insensitive. Any other value fails startup. See [DynamoDB Local backend](#dynamodb-local-backend) |
| `FLOCI_SERVICES_DYNAMODB_NATIVE_ENGINE` | `v1` | How the native backend keeps items in memory: `v1` or `v2` (experimental), case-insensitive. Any other value fails startup. See [Engines of the native backend](#engines-of-the-native-backend) |
| `FLOCI_SERVICES_DYNAMODB_LOCAL_ENDPOINT` | *(none)* | Base URL of DynamoDB Local, for example `http://dynamodb-local:8000`. Required when the backend is `local`. Must be `http` or `https` with a host. AWS endpoints (hosts under `amazonaws.com`, `amazonaws.com.cn` or `api.aws`) are rejected |
| `FLOCI_SERVICES_DYNAMODB_LOCAL_CONNECT_TIMEOUT_SECONDS` | `2` | Seconds to wait for a connection to DynamoDB Local |
| `FLOCI_SERVICES_DYNAMODB_LOCAL_REQUEST_TIMEOUT_SECONDS` | `10` | Seconds to wait for DynamoDB Local to answer a forwarded request |

### Storage and Performance

Under `persistent` storage mode, single-item writes (`PutItem`, `UpdateItem`, `DeleteItem`) flush the affected table to disk synchronously. Batch operations (`BatchWriteItem` and `TransactWriteItems`) batch disk flushes per affected table across the entire operation, rather than flushing on every individual item mutation.

For write-heavy workloads under persistent setups, configuring `FLOCI_STORAGE_SERVICES_DYNAMODB_MODE=wal` or `hybrid` is recommended to avoid full-file rewrites on each write operation:
- `wal`: Uses an append-only write-ahead log with background compaction.
- `hybrid`: Keeps data in memory with periodic asynchronous disk flushes controlled by `FLOCI_STORAGE_SERVICES_DYNAMODB_FLUSH_INTERVAL_MS`.

### Engines of the native backend

The native backend can keep its items in memory in two ways. `FLOCI_SERVICES_DYNAMODB_NATIVE_ENGINE` selects one at startup:

- `v1`, the default, keeps every item as a tree of objects in a sorted map, and every index in a map of its own.
- `v2` is experimental. It keeps the bytes of the items in large blocks, and sorts the table and its indexes by their places in them, to save memory and time with large tables.

Both answer the same, and each opens what the other saved, so the setting can be changed at any restart, in both directions.

### Item layout on disk

In `memory` mode, an item write changes only the table in memory, with either layout.

With the default `single-file` layout and a durable storage mode, every table's items live in one `dynamodb-items.json`, and any item write saves all of them: `persistent` rewrites the file on the write, `hybrid` on the next flush, and `wal` appends the whole table to its log and rewrites the whole snapshot on compaction. A small table that changes often, such as a heartbeat table, then keeps rewriting every large table beside it.

`FLOCI_STORAGE_SERVICES_DYNAMODB_ITEM_LAYOUT=per-table` stores items under `dynamodb-items/` instead, as `FLOCI_STORAGE_SERVICES_DYNAMODB_ITEM_SHARDS` files per table (one by default). An item belongs to the file chosen by a hash of its key, and a write saves only the items it touched:

| Mode | What an item write costs on disk |
|---|---|
| `persistent` | Rewrites the one file that holds the item |
| `hybrid` | Marks that file dirty; dirty files are rewritten on the flush interval |
| `wal` | Appends one record for the item to `dynamodb-items/journal.wal`; dirty files are rewritten and the journal emptied on `FLOCI_STORAGE_WAL_COMPACTION_INTERVAL_MS` |

On first start with `per-table`, in any storage mode, an existing `dynamodb-items.json` or a `wal`-mode `dynamodb-items-snapshot.json` and `dynamodb-items.wal` is migrated into the directory, and those files are renamed with a `.migrated` suffix. When both kinds exist, the one written last is migrated. The migration is written to a staging directory and moved in place in one step, so a crash leaves either no directory or a complete one. If it cannot be written, Floci fails to start and the old files stay untouched. Once the directory holds data, old files are ignored. Switching back to `single-file` does not read the directory. A write that cannot be saved where its mode promises fails with an error, instead of only being logged: in `persistent` mode the shard file must be written, and in `wal` mode a change the journal cannot take is written to its shard file at once. The change stays in memory and is written by the next flush. Changing the shard count rewrites the files on the next start. Starting `per-table` in `persistent` or `hybrid` mode after a `wal` run that ended without compacting writes the changes left in `journal.wal` into the shard files and removes it. If `journal.wal` cannot be read, the items are not loaded and it stays untouched, see [the storage page](../configuration/storage.md#a-store-file-or-journal-that-cannot-be-read). The other DynamoDB stores (tables, backups, point-in-time recovery history, exports, imports) keep their single files. Under `persistent` mode the recovery history is [journaled](../configuration/storage.md#journaled-stores-under-persistent-mode), so a write to a table that has it enabled adds a record and does not rewrite the history.

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

# Create a table
aws dynamodb create-table \
  --table-name Users \
  --attribute-definitions \
    AttributeName=userId,AttributeType=S \
  --key-schema \
    AttributeName=userId,KeyType=HASH \
  --billing-mode PAY_PER_REQUEST \
  --endpoint-url $AWS_ENDPOINT_URL

# Put an item
aws dynamodb put-item \
  --table-name Users \
  --item '{"userId":{"S":"u1"},"name":{"S":"Alice"},"age":{"N":"30"}}' \
  --endpoint-url $AWS_ENDPOINT_URL

# Get an item
aws dynamodb get-item \
  --table-name Users \
  --key '{"userId":{"S":"u1"}}' \
  --endpoint-url $AWS_ENDPOINT_URL

# Query (partition key)
aws dynamodb query \
  --table-name Users \
  --key-condition-expression "userId = :id" \
  --expression-attribute-values '{":id":{"S":"u1"}}' \
  --endpoint-url $AWS_ENDPOINT_URL

# Scan with filter
aws dynamodb scan \
  --table-name Users \
  --filter-expression "age > :min" \
  --expression-attribute-values '{":min":{"N":"25"}}' \
  --endpoint-url $AWS_ENDPOINT_URL

# Enable TTL
aws dynamodb update-time-to-live \
  --table-name Users \
  --time-to-live-specification Enabled=true,AttributeName=expiresAt \
  --endpoint-url $AWS_ENDPOINT_URL

# Enable Streams
aws dynamodb update-table \
  --table-name Users \
  --stream-specification StreamEnabled=true,StreamViewType=NEW_AND_OLD_IMAGES \
  --endpoint-url $AWS_ENDPOINT_URL
```

## Global Secondary Indexes

```bash
aws dynamodb create-table \
  --table-name Orders \
  --attribute-definitions \
    AttributeName=orderId,AttributeType=S \
    AttributeName=customerId,AttributeType=S \
  --key-schema AttributeName=orderId,KeyType=HASH \
  --global-secondary-indexes '[{
    "IndexName": "CustomerIndex",
    "KeySchema": [{"AttributeName":"customerId","KeyType":"HASH"}],
    "Projection": {"ProjectionType":"ALL"}
  }]' \
  --billing-mode PAY_PER_REQUEST \
  --endpoint-url $AWS_ENDPOINT_URL
```

Deviations from AWS:

- **An index holds no copy of the items.** A GSI or LSI keeps its keys in memory in read order, updated
  with every write. After a restart the `v1` engine builds it by the first read that needs it, or by the
  next change of the indexes, and `v2` builds it while it loads the table. The projection is applied on
  the way out.
- **Index reads are immediately consistent.** A GSI on AWS is eventually consistent, so code that
  tolerates replication lag never exercises that wait here.
- **A new index is `ACTIVE` at once.** AWS copies the table's items into a new index first, which
  takes minutes on a large table. Nothing is copied here, so a waiter returns straight away.

## Vector indexes

A vector index serves `SearchVectors`, which ranks a table's items by the distance between a query
vector and the vector attribute each item carries. Indexes are declared on `CreateTable` or added
later with `UpdateTable`, on `PAY_PER_REQUEST` tables only. An item that does not carry the vector
attribute, or that lacks the index's `HASH` search schema attribute, is still written but stays out
of that index. `Query`, `Scan` and PartiQL cannot read a vector index.

```bash
# A table with a vector index
aws dynamodb create-table \
  --table-name Docs \
  --attribute-definitions AttributeName=docId,AttributeType=S \
  --key-schema AttributeName=docId,KeyType=HASH \
  --billing-mode PAY_PER_REQUEST \
  --vector-indexes '[{
    "IndexName": "embedding-index",
    "VectorAttribute": {"AttributeName": "embedding"},
    "Projection": {"ProjectionType": "ALL"},
    "Dimensions": 3,
    "DistanceFunction": "COSINE"
  }]' \
  --endpoint-url $AWS_ENDPOINT_URL

# Write an item carrying a vector
aws dynamodb put-item \
  --table-name Docs \
  --item '{"docId":{"S":"d1"},"title":{"S":"first"},"embedding":{"L":[{"N":"1"},{"N":"0"},{"N":"0"}]}}' \
  --endpoint-url $AWS_ENDPOINT_URL

# Search it
aws dynamodb search-vectors \
  --table-name Docs \
  --index-name embedding-index \
  --search-vector '[{"N":"1"},{"N":"0"},{"N":"0"}]' \
  --top-k 5 \
  --endpoint-url $AWS_ENDPOINT_URL
```

`DistanceFunction` is `COSINE`, `EUCLIDEAN` or `DOT_PRODUCT`. The first two rank the lowest score
first, `DOT_PRODUCT` the highest. The vector attribute is left out of a result unless
`--projection-expression` names it, and when it is named the values returned are the index's own
32 bit copies, so a `1` written to the table comes back as `1.0`.

`--search-condition-expression` takes one `=` condition on the `HASH` attribute, joined to the rest
with `AND`. An `INLINE_FILTER` attribute takes `=`, `<>`, `IN`, `attribute_exists`,
`attribute_not_exists`, `AND`, `OR` and `NOT`. A Number one also takes `<`, `<=`, `>`, `>=` and
`BETWEEN`.

Deviations from AWS:

- **The search is exact, not approximate.** AWS may return a slightly different set or order on a
  large index. Scoring every item makes a result here repeatable.
- **No index is stored.** Every search reads the vectors from the base table and converts
  them, so the work grows with items times dimensions. A large index is slower than AWS.
- **A written vector is searchable at once.** AWS copies it into the index in the background, so
  code that polls for a new vector never waits here.
- **`ItemCount` and `IndexSizeBytes` always report 0.** That is what AWS reports for a fresh index,
  because it refreshes both roughly every six hours.
- **An index created with its table is `ACTIVE` at once.** One added by `UpdateTable` walks a
  resource allocation phase and then a backfill phase. Their lengths are
  `FLOCI_SERVICES_DYNAMODB_VECTOR_INDEX_ALLOCATION_SECONDS` and
  `FLOCI_SERVICES_DYNAMODB_VECTOR_INDEX_BACKFILL_SECONDS`, 4 and 10 seconds by default, against
  minutes on AWS.
- **`SearchVectors` is served on Floci's ordinary endpoint.** AWS gives the operation a dedicated
  search endpoint. The SDKs honor an endpoint override, so this is invisible to callers.
- **`VectorSearchRequestBytes` can differ a little from AWS.** The 1024 byte floor is the same, and so is
  the cost of a result with only strings, numbers, booleans and nulls. A result with a list, a map or a
  set came out 2 bytes higher than on AWS. AWS also adds a part that varies between searches, and Floci
  adds 4 bytes for each dimension instead, which is lower.

## Export to S3

Export table data to an S3 bucket as gzip-compressed lines of DynamoDB JSON (`DYNAMODB_JSON`, the default) or Amazon Ion text (`ION`). As on AWS, the table needs point-in-time recovery:

```bash
# Create a bucket to receive the export
aws s3 mb s3://my-exports --endpoint-url $AWS_ENDPOINT_URL

# Turn on point-in-time recovery
aws dynamodb update-continuous-backups --table-name Users \
  --point-in-time-recovery-specification PointInTimeRecoveryEnabled=true --endpoint-url $AWS_ENDPOINT_URL

# Start an export
EXPORT_ARN=$(aws dynamodb export-table-to-point-in-time \
  --table-arn arn:aws:dynamodb:us-east-1:000000000000:table/Users \
  --s3-bucket my-exports \
  --s3-prefix exports \
  --export-format DYNAMODB_JSON \
  --query ExportDescription.ExportArn --output text \
  --endpoint-url $AWS_ENDPOINT_URL)

# Poll until COMPLETED
aws dynamodb describe-export \
  --export-arn $EXPORT_ARN \
  --query ExportDescription.ExportStatus \
  --endpoint-url $AWS_ENDPOINT_URL

# List exports for a table
aws dynamodb list-exports \
  --table-arn arn:aws:dynamodb:us-east-1:000000000000:table/Users \
  --endpoint-url $AWS_ENDPOINT_URL
```

The export writes `_started`, `manifest-summary.json`, `manifest-files.json` and an `.md5` file for each manifest to `s3://<bucket>/<prefix>/AWSDynamoDB/<exportId>/`, and the items to a `.json.gz` or `.ion.gz` file in its `data/` folder, the layout AWS uses. AWS writes one data file per partition. Floci writes one. An Ion line is `$ion_1_0 {Item:{...}}`, with sets annotated as `$dynamodb_SS`, `$dynamodb_NS` and `$dynamodb_BS`, and numbers as Ion decimals. As on AWS, every file is a multipart upload of one part, so its ETag ends in `-1`. As on AWS, an `S3Prefix` shorter than 3 characters or longer than 948 UTF-8 bytes is refused, and no slash is added after a prefix that ends with one. `S3SseAlgorithm` and `S3SseKmsKeyId` encrypt every file as they say, and without them the bucket's default encryption does. A bucket whose owner is not the request's `S3BucketOwner`, or the caller's account where it names none, fails the export with `S3AccessDenied` before anything is written, with IAM enforcement on or off.

With IAM enforcement on, the caller needs `dynamodb:ExportTableToPointInTime` and the actions
[the developer guide](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/S3DataExport_Requesting.html) names
on each object the export writes: `s3:PutObject`, `s3:AbortMultipartUpload` and `s3:PutObjectAcl`. A customer managed KMS
key, the export's or the bucket's, also takes `kms:GenerateDataKey` and `kms:Decrypt` on it. The caller's policies and the
bucket's decide together, and another account's bucket needs a grant in both and `S3BucketOwner` naming that account. A
refusal ends the export as `FAILED` with the code `S3AccessDenied`. A Step Functions task or an API Gateway integration
exports with its role's permissions, though not with a customer managed key. A policy can ask for the export's encryption
with `s3:x-amz-server-side-encryption` and `s3:x-amz-server-side-encryption-aws-kms-key-id`; as in a request to S3,
neither is there when the export names no encryption, even if the bucket has a default.

The export holds the items as they were at `ExportTime`, or at the request time when `ExportTime` is not set. As on AWS, `ExportTime` must not be before `EarliestRestorableDateTime` or the table creation, and must not be in the future. A time after `LatestRestorableDateTime` is accepted. As on AWS, a repeated request with the same `ClientToken` returns the export it started instead of starting another, and a reused `ClientToken` with different parameters returns `ExportConflictException`. Unlike AWS, a token does not expire after 8 hours.

An incremental export writes the items that changed in a period:

```bash
aws dynamodb export-table-to-point-in-time \
  --table-arn arn:aws:dynamodb:us-east-1:000000000000:table/Users \
  --s3-bucket my-exports \
  --export-type INCREMENTAL_EXPORT \
  --incremental-export-specification ExportFromTime=2026-01-01T00:00:00Z,ExportToTime=2026-01-01T01:00:00Z,ExportViewType=NEW_AND_OLD_IMAGES \
  --endpoint-url $AWS_ENDPOINT_URL
```

The period starts at `ExportFromTime` and ends just before `ExportToTime`, or at the request time when `ExportToTime` is not set. Each line is a record with `Metadata.WriteTimestampMicros`, `Keys`, and the `OldImage` and `NewImage` of the item. `ExportViewType` `NEW_IMAGE` leaves out `OldImage`. An item that ends the period as it started it, such as one inserted and then deleted, gets no record. As on AWS, the images list attribute names and set members in sorted order, and the data files go to the shared `<prefix>/AWSDynamoDB/data/` folder. As on AWS, the period must be at least 15 minutes and at most 24 hours, must not start before the table creation or `EarliestRestorableDateTime`, and must not end in the future. Floci keeps the time of a write in milliseconds, so `WriteTimestampMicros` always ends in `000`.

## Import from S3

Create a new table and load it from newline-delimited DynamoDB JSON objects in S3. Each line is `{"Item": {...}}`, the format an export writes:

```bash
# Upload the data
printf '{"Item":{"userId":{"S":"u1"}}}\n{"Item":{"userId":{"S":"u2"}}}\n' > data.json
aws s3 cp data.json s3://my-exports/imports/data.json --endpoint-url $AWS_ENDPOINT_URL

# Start an import
IMPORT_ARN=$(aws dynamodb import-table \
  --s3-bucket-source S3Bucket=my-exports,S3KeyPrefix=imports/ \
  --input-format DYNAMODB_JSON \
  --input-compression-type NONE \
  --table-creation-parameters '{"TableName":"UsersCopy","AttributeDefinitions":[{"AttributeName":"userId","AttributeType":"S"}],"KeySchema":[{"AttributeName":"userId","KeyType":"HASH"}],"BillingMode":"PAY_PER_REQUEST"}' \
  --query ImportTableDescription.ImportArn --output text \
  --endpoint-url $AWS_ENDPOINT_URL)

# Poll until COMPLETED
aws dynamodb describe-import \
  --import-arn $IMPORT_ARN \
  --query ImportTableDescription.ImportStatus \
  --endpoint-url $AWS_ENDPOINT_URL

# List imports
aws dynamodb list-imports --endpoint-url $AWS_ENDPOINT_URL
```

The import reads every object under the key prefix. Point it at the `data/` prefix of an export with `--input-compression-type GZIP` to load an export back. An `S3BucketOwner` that is not the bucket's owner fails the import with `S3AccessDenied`; it [defaults to the caller's account](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/S3DataImport.Requesting.html), so an import from another account's bucket names that account. The table stays in `CREATING` until the import finishes, then becomes `ACTIVE`. `DeleteTable` and `UpdateTable` return `ResourceInUseException` while the table is `CREATING`. Item calls such as `GetItem`, `PutItem`, `Query` and `Scan` return `ResourceNotFoundException` until the table is `ACTIVE`, as on AWS. A line that is not valid DynamoDB JSON, is not valid UTF-8, or does not match the key schema is skipped and counted in `ErrorCount`. An object that cannot be read, for example a plain file under a `GZIP` import, an archived or SSE-C object, or one with a line longer than 2,097,152 bytes, is skipped and counted as one error. Keys ending in `/` are skipped. A missing bucket or an empty prefix ends the import as `FAILED` with a `FailureCode`. A reused `ClientToken` with different parameters returns `ImportConflictException`.

With IAM enforcement on, the caller needs `dynamodb:ImportTable` and, as AWS lets you import
["from any Amazon S3 bucket you have permission to read from"](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/S3DataImport.Requesting.html),
`s3:ListBucket` on the bucket, `s3:GetObject` on each object under the prefix, and `kms:Decrypt` on the KMS key an object
is encrypted with. The caller's policies and the bucket's decide together, so another account's bucket needs a grant in
both. AWS checks these
["after accepting the request"](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/S3DataImport.Validation.html),
so a refusal ends the import as `FAILED` with the code `S3AccessDenied`. A Step Functions task or an API Gateway
integration imports with its role's permissions. With IAM enforcement off no policy is evaluated, and another account's
bucket fails the import.

Deviations from AWS: only `InputFormat` `DYNAMODB_JSON` with `InputCompressionType` `NONE` or `GZIP` is accepted. `CSV`, `ION` and `ZSTD` are rejected with a `ValidationException`.

## Bulk put items from S3

Load newline-delimited DynamoDB JSON from S3 into an existing table. Each line is `{"Item": {...}}`, optionally with
`ConditionExpression`, `ExpressionAttributeNames` and `ExpressionAttributeValues`, and is written as `PutItem` would
write it:

```bash
printf '%s\n' \
  '{"Item":{"userId":{"S":"u1"}},"ConditionExpression":"attribute_not_exists(userId)"}' \
  '{"Item":{"userId":{"S":"u2"}}}' > data.json
aws s3 cp data.json s3://my-input/daily/data.json --endpoint-url $AWS_ENDPOINT_URL

BULK_ARN=$(aws dynamodb start-bulk-put-items \
  --table-name Users \
  --input-s3-configuration '{"S3Bucket":"my-input","S3KeyPrefix":"daily/","InputFormat":"DYNAMODB_JSON"}' \
  --output-s3-configuration '{"S3Bucket":"my-output","S3KeyPrefix":"bulk/","OutputType":["ERROR","CONDITION_CHECK_FAILURE"]}' \
  --query BulkOperationDescription.BulkOperationArn --output text \
  --endpoint-url $AWS_ENDPOINT_URL)

aws dynamodb describe-bulk-operation --bulk-operation-arn $BULK_ARN --endpoint-url $AWS_ENDPOINT_URL
```

The operation reads every object under the input prefix (keys ending in `/` are skipped) and ends `COMPLETED`, or
`COMPLETED_WITH_ERRORS` when `FailedItemCount` is above 0. A record that fails validation, such as a missing key
attribute or an item or condition `PutItem` would refuse, is counted in `FailedItemCount` and reported as `ERROR`; the
object's other records are still written. A line that is not a record (invalid JSON, content after the record, an
unknown top-level field, no `Item`, a value of the wrong JSON type, invalid Base64, malformed UTF-8, or a line longer
than Floci's bound of 2,097,152 bytes) stops its object, which the manifest marks `PARTIALLY_PROCESSED` with the records before that line as its processed range, and the next object is
read. An object S3 would not serve without extra headers (an archived object not yet restored, or one encrypted with a
customer-provided key, which this API has no member for), or one deleted after it was listed, is reported as `ERROR`
and marked `NOT_PROCESSED`. When an object that stopped or was marked `NOT_PROCESSED` has unread bytes, the operation
ends `FAILED` with `ValidationException` after the other objects are read. Each object is read from one snapshot, so
the manifest's `etag` is the generation whose records were written, and `ProcessedInputBytes` counts what was read of an object that stopped early.

A record whose condition is false is skipped without counting as a failure and is reported as `CONDITION_CHECK_FAILURE` with its `newImage` and the stored `oldImage`. Writes produce
stream records and reach Kinesis destinations; a skipped record produces none.

Output goes to `<prefix>/AWSDynamoDB/BulkOperation/<account>:<operation id>/manifest-files.json`, with one JSON line per
input object (`inputSourceArn`, `fileProcessingStatus`, `processedRanges` of record indexes, `etag`). Requested reports are
gzipped JSON Lines under `<account>:<operation id>-0/output/errors/` and `.../condition-check-failures/`, written only
when they hold a record.

With IAM enforcement on, the caller needs `dynamodb:StartBulkOperation` and `dynamodb:BulkPutItems`
([IAM enforcement](#iam-enforcement)). The table's resource-based policy can grant the second. The caller is checked at
the start, and for `dynamodb:BulkPutItems` and the table's KMS key again while the operation runs.

The operation uses S3
["with the credentials of the IAM principal"](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/BulkPutItems.Output.html)
that started it, which needs [`s3:ListBucket` and `s3:GetObject`](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/BulkPutItems.Considerations.html)
on the input, `s3:PutObject` and `s3:AbortMultipartUpload` on the output, and the use of the KMS keys the objects are
encrypted with. Its policies and the buckets' decide together, and another account's bucket needs a grant in both and
`S3BucketOwner` naming that account. A policy can ask for the output's encryption, `S3SseAlgorithm` and `S3SseKmsKeyId`, as
it can for an export's. A refusal ends the operation as `FAILED` with the code `S3AccessDenied`, or
`KmsAccessDeniedException` for a KMS key, and what was written to the table before it stays.

A table takes one operation at a time (`ResourceInUseException`), and an account runs at most five per performance
tier in a Region (`LimitExceededException`). A `ClientToken` reused within 8 hours returns the same operation, or
`IdempotentParameterMismatchException` with other parameters. `CancelBulkOperation` answers `CANCELLING`; the
operation stops before its next record and ends `CANCELLED` with `FailureCode` `RequestCancelled`. Cancelling an
operation that already ended returns the status it ended in. A missing input bucket fails the operation with
`S3NoSuchBucket`, an empty prefix with `ValidationException`, and a table deleted (or deleted and created again under
the same name) with `DynamoDBResourceNotFoundException`. An input or output bucket whose owner is not its
`S3BucketOwner`, or the caller's account where it names none, fails it with `S3AccessDenied`, and so does every bucket of
another account while IAM enforcement is off, since AWS uses one only when its bucket policy grants it. An emulator reset
stops running operations before it clears them.

Deviations from AWS: only `InputFormat` `DYNAMODB_JSON` with `InputCompressionType` `NONE` or `GZIP` is accepted;
`ION` and `ZSTD` are rejected with a `ValidationException`. `MaxWriteRequestUnits` and `PerformanceTier` are stored
and reported but do not change how fast Floci writes. `BulkOperationUsage` is not reported. The object count, object
size and total size quotas are not enforced, and global tables are not refused. A table's customer managed key that
KMS no longer uses ends the operation with `KmsAccessDeniedException` when it is checked again, as the start refuses it
with `AccessDeniedException`, and so does an input or output object's, where the guide's failure codes also list
`KmsDisabledException`, `KmsNotFoundException`, `KmsInvalidKeyUsageException` and `KmsInvalidStateException` for a key
DynamoDB cannot use. Reports are written once, when the operation ends, instead of while it runs.

## Multi-Region strong consistency

`UpdateTable` with `MultiRegionConsistency: STRONG` makes a table a global table with
[multi-Region strong consistency](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/global-tables-mrsc.html),
and `GlobalTableWitnessUpdates` gives it a witness. `DescribeTable` returns both. Floci serves every
replica from one table, so what the mode changes here is which requests are refused, each with a
`ValidationException`, in Floci's own words where AWS's are not known:

- **Three Regions.** The request adds two replicas, or one replica and a witness, all in the Regions
  AWS supports for this mode, the Region of the request among them.
- **Fixed once made.** A replica or witness cannot be added later, and the others are removed
  together in one request, which makes the table a single-Region table again. A global table with
  eventual consistency cannot be changed to strong consistency.
- **Not supported with it.** A table with Time to Live or a local secondary index is refused, and
  so are `UpdateTimeToLive`, `TransactWriteItems`, `TransactGetItems` and `ExecuteTransaction` on a
  table that has it.

`ReplicatedWriteConflictException` is never returned.

With eventual consistency, the default, one `UpdateTable` adds one replica.

## Replica auto scaling

`DescribeTableReplicaAutoScaling` and `UpdateTableReplicaAutoScaling` read and write
[Application Auto Scaling](applicationautoscaling.md), as AWS does: DynamoDB keeps no auto scaling
settings of its own. Each replica's settings are the scalable targets and target tracking policies on
`table/<name>` and `table/<name>/index/<index>` in that replica's region, so the
Application Auto Scaling APIs show what these operations set, and the reverse.

- **Replicas.** A global table lists its home region and every replica, in region name order. Both
  operations answer a table with no replicas with `ResourceNotFoundException`, as they do a missing one.
- **Write capacity** is kept the same on every replica, so `ProvisionedWriteCapacityAutoScalingUpdate`
  and `GlobalSecondaryIndexUpdates` apply in every replica's region. **Read capacity** is set per
  replica, so `ReplicaUpdates` apply to the region they name, which must be a replica of the table.
- **Scalable targets.** An update registers the target and needs `MinimumUnits`, `MaximumUnits` and
  `ScalingPolicyUpdate`, unless `AutoScalingDisabled` is `true`, beside which none of them may be given. That
  removes the target with its scaling policies, and `DescribeTableReplicaAutoScaling` gives a dimension without
  a target as disabled. Application Auto Scaling uses the DynamoDB service linked role for every target. A
  request with an `AutoScalingRoleArn` is refused.
- **Policies.** `ScalingPolicyUpdate` puts a target tracking policy on the predefined metric
  `DynamoDBReadCapacityUtilization` or `DynamoDBWriteCapacityUtilization`, named
  tracking policies. The description lists the target tracking policies of each target.
  `TargetValue` must be between 10 and 90, which is what DynamoDB itself answered in us-east-1. The
  [developer guide](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/AutoScaling.html)
  gives 20 to 90 percent.
- **All or nothing.** Every change is checked before any is applied, so a refused request leaves
  every replica's settings as they were.

## On-demand backups

`CreateBackup` copies the items and settings of a table at the time of the call. The answer says `CREATING`, and the backup is `AVAILABLE` at once. A backup outlives its table. `ListBackups` returns backups in creation order and sets `LastEvaluatedBackupArn` only when more backups remain.

```bash
BACKUP_ARN=$(aws dynamodb create-backup --table-name Users --backup-name nightly \
  --query BackupDetails.BackupArn --output text --endpoint-url $AWS_ENDPOINT_URL)

aws dynamodb restore-table-from-backup --backup-arn $BACKUP_ARN \
  --target-table-name UsersRestored --endpoint-url $AWS_ENDPOINT_URL
```

`RestoreTableFromBackup` creates a new table with the keys, indexes, billing mode, throughput and encryption of the backup. As on AWS, the new table has no stream, TTL, point-in-time recovery, tags or deletion protection, and its table class is `STANDARD`. The overrides follow AWS. A GSI or LSI override must match a source index by key schema and projection, and a vector index override must match one by name. `BillingModeOverride` `PROVISIONED` needs throughput for the table and for every GSI that is kept. To restore a backup into another region, call `RestoreTableFromBackup` in that region with `SSESpecificationOverride`.

Deviations from AWS: a restore is done before the response is sent. The response still says `CREATING` with `RestoreInProgress: true`, as on AWS, but the table is `ACTIVE` right away. Set `FLOCI_SERVICES_DYNAMODB_TABLE_CREATING_MS` to keep it `CREATING` for a while. Until then, deleting the backup, restoring from it again or restoring to the same table is refused, as on AWS. `BackupSizeBytes` is always 0. Backups made by AWS Backup (`BackupType` `AWS_BACKUP`) are not emulated.

## Point-in-time recovery

While point-in-time recovery is enabled, Floci keeps the item changes of the table. `RestoreTableToPointInTime` creates a new table with the items as they were at `RestoreDateTime`, or at `LatestRestorableDateTime` with `UseLatestRestorableTime`. As on AWS, the new table takes the current settings of the source table, not the settings at that time. The overrides are the same as for `RestoreTableFromBackup`, and a source in another region needs `SSESpecificationOverride`.

```bash
aws dynamodb update-continuous-backups --table-name Users \
  --point-in-time-recovery-specification PointInTimeRecoveryEnabled=true --endpoint-url $AWS_ENDPOINT_URL

aws dynamodb restore-table-to-point-in-time --source-table-name Users \
  --target-table-name UsersAnHourAgo --restore-date-time $(($(date +%s) - 3600)) --endpoint-url $AWS_ENDPOINT_URL
```

`EarliestRestorableDateTime` is the time point-in-time recovery was enabled, or the start of the recovery period once that has passed. `LatestRestorableDateTime` trails the current time by `FLOCI_SERVICES_DYNAMODB_LATEST_RESTORABLE_LAG_SECONDS`, 5 minutes by default like AWS. As on AWS, a `RestoreDateTime` after it is still accepted up to the current time. Disabling point-in-time recovery drops the change history. The history survives a restart in the persistent storage modes.

The history is held in memory. Floci packs it with gzip, in blocks of about 64 KB of item data, and keeps up to `FLOCI_SERVICES_DYNAMODB_POINT_IN_TIME_HISTORY_MB` of it for each table, 64 MiB by default. That is more than 100,000 changes of items of about 800 bytes. When a table has more, its oldest changes go, a block as a whole, and `EarliestRestorableDateTime` moves to the first full second that can still be restored, or to the oldest change kept while that second is ahead of the current time. If that is less than the 5 minutes back, `LatestRestorableDateTime` is the current time. A restore or an export to an earlier time is refused, as on AWS for a time outside the window. Set it to `0` to keep every change of the recovery period, or higher for busy tables with large items.

An earlier version kept the last 100,000 changes of each table instead. The first start packs what it has stored. If the history is over the limit even then, a warning names the table, and nothing is dropped before the next change, restore or export of that table: restart with a higher limit before that to keep all of it.

Before you go back to an earlier version, disable point-in-time recovery on each table that has it enabled, which deletes the history, and stop Floci cleanly, or go back with a copy of the data directory from before the upgrade. A version that knows no packed changes does not start with them, see [Going back to an earlier version](../configuration/storage.md#going-back-to-an-earlier-version). A version from before `must-` members passes over them without an error, and its restores and exports are then wrong.

Deleting a table with point-in-time recovery enabled leaves a `SYSTEM` backup named `<table>$DeletedTableBackup`. It holds the table as it was at deletion, cannot be deleted, and expires after 35 days. `ListBackups` shows it with `BackupType` `SYSTEM` or `ALL`, and `RestoreTableFromBackup` restores it.

Deviations from AWS: enabling point-in-time recovery right after `CreateTable` is accepted at once. AWS sometimes refuses it for a few seconds with `ContinuousBackupsUnavailableException`. The time point-in-time recovery was enabled is rounded down to the second for `EarliestRestorableDateTime`, as on AWS. A restore or an export at that time on AWS leaves out the writes made earlier in that second, before point-in-time recovery was enabled. Floci keeps changes only from the moment it is enabled, so it includes those writes.

AWS keeps every change for the whole recovery period. A block counts for the limit with its packed size, or a tenth of its item data when that is more, and 1 KiB. A change that is not packed yet counts with the size of the replaced item and 1 KiB. Where the limit has dropped changes, the time from which the history is complete is rounded up to the next whole second, not down, so that a restore or an export from `EarliestRestorableDateTime` misses no change. While that second is still ahead of the current time, as when all changes kept are of the last second, `EarliestRestorableDateTime` is the time of the oldest change kept, to the millisecond. Neither time is ever after the current time. With a very low limit, a restore to the latest time or an export without `ExportTime` can be refused while the changes written within a millisecond pass the limit on their own. If writes drop the history past the request time of an export without `ExportTime` before the export reads the table, the export holds the items as they are when it reads them, and reports that time as `ExportTime`. An incremental export needs a period of at least 15 minutes, so a table whose history the limit keeps shorter than 15 minutes cannot be exported incrementally. On AWS that is the case only in the first 15 minutes after point-in-time recovery is enabled. A restore or an export in progress keeps the changes written meanwhile, so the history can pass the limit until it ends.


## Contributor Insights

`UpdateContributorInsights` turns CloudWatch Contributor Insights on or off for a table or one of its global secondary indexes. `ContributorInsightsMode` is `ACCESSED_AND_THROTTLED_KEYS` (the default) or `THROTTLED_KEYS`. The setting is kept with the table, so it is gone when the table or the index is deleted, and a restored table starts without it.

```bash
aws dynamodb update-contributor-insights --table-name Users \
  --contributor-insights-action ENABLE --endpoint-url $AWS_ENDPOINT_URL

aws dynamodb describe-contributor-insights --table-name Users --endpoint-url $AWS_ENDPOINT_URL
```

`DescribeContributorInsights` lists the rule names AWS would create, in the form `DynamoDBContributorInsights-<kind>-<resource>-<creation time in ms>`, where the resource is the table name, or `<table>-<index>` for an index. The kinds are `PKC` and `PKT`, plus `SKC` and `SKT` when the table or index has a sort key. `THROTTLED_KEYS` mode has only the throttled-key rules (`PKT`, `SKT`). A table or index that never had Contributor Insights enabled reads `DISABLED`. `ListContributorInsights` returns the enabled tables and indexes, at most 100 per page.

Deviations from AWS: `UpdateContributorInsights` answers `ENABLING` or `DISABLING` as on AWS, but the change applies at once, so the next `DescribeContributorInsights` reads `ENABLED` or `DISABLED`. The status is never `FAILED`.

CloudWatch's [`GetInsightRuleReport`](cloudwatch.md#contributor-insights) shows the most accessed partition keys under the name of the `PKC` rule, in ConsumedThroughputUnits: 3 for a write unit, 1 for a read unit. The other rules have no data. Not counted are `Scan`, PartiQL, items that TTL deletes, records of `ImportTable` and `StartBulkPutItems`, and writes that do not arrive as a DynamoDB request: the `dynamoDBv2` action of an IoT rule and the Step Functions tasks `dynamodb:putItem`, `dynamodb:updateItem` and `dynamodb:deleteItem`. A failed condition of `PutItem`, `UpdateItem` or `DeleteItem` counts the size of the existing item, as on AWS. `TransactWriteItems` splits the write units of each table evenly over its members there, rounded down to whole units, as AWS does, and global secondary index entries count for their own keys. A transaction that a failed condition cancels counts only for the keys of the table, split the same way: a `Put` with the larger of the existing and the new item, the other members with the existing item. A transaction cancelled for another reason does not count, although the DynamoDB guide names the failed condition only as an example. Another failed request does not count either, where AWS counted an invalid `UpdateItem`.

## Kinesis change data capture (CDC)

When a table has an **ACTIVE** Kinesis streaming destination (see
`EnableKinesisStreamingDestination`), every item change, `INSERT`, `MODIFY`, and `REMOVE`,
including TTL expirations, is forwarded to the destination stream as a Kinesis record in the
AWS CDC envelope (`eventName`, `dynamodb.Keys`, `NewImage`/`OldImage`, `ApproximateCreationDateTime`).

`ApproximateCreationDateTime` follows the destination's
`EnableKinesisStreamingConfiguration.ApproximateCreationDateTimePrecision`: epoch milliseconds for
`MILLISECOND` (the default) and epoch microseconds for `MICROSECOND`. The precision is stamped on each
record as `dynamodb.ApproximateCreationDateTimePrecision`, and reported by
`DescribeKinesisStreamingDestination` as well as in the `EnableKinesisStreamingConfiguration` member of
the `EnableKinesisStreamingDestination` and `DisableKinesisStreamingDestination` responses.

On the native backend, `UpdateKinesisStreamingDestination` changes an active destination's precision without stopping
forwarding. Its response carries `UpdateKinesisStreamingConfiguration`, and subsequent item changes
use the updated precision. A request without a precision is refused.
The update accepts a table name or table ARN, persists across restarts, and rejects missing tables,
missing destinations, inactive destinations, precision values other than `MILLISECOND` or
`MICROSECOND`, and the precision the destination already has.

A table streams to one Kinesis stream at a time. `EnableKinesisStreamingDestination` is refused while
any destination of the table is active. Disable that destination first.

Enabling a Kinesis streaming destination does not change the table's DynamoDB Streams setting.
Kinesis forwarding works whether or not `StreamSpecification.StreamEnabled` is set.

Both calls take effect at once, so `EnableKinesisStreamingDestination` answers `ACTIVE` and
`DisableKinesisStreamingDestination` answers `DISABLED`. AWS reports the transitional `ENABLING` and
`DISABLING` first, because it enables and disables the destination in the background.
Updates also apply at once and answer `ACTIVE`; AWS can report `UPDATING` while applying a change.

### Delivery contract

Forwarding is **bounded best-effort with in-process retry**. A write is never blocked or failed by
the destination stream: the change event is enqueued and delivered on a background drain, so a slow or
unavailable Kinesis stream cannot stall a `PutItem`/`UpdateItem`/`DeleteItem` or the TTL sweep.

The drain gives these guarantees per destination:

- **Retries** transient/unknown send failures with capped exponential backoff (250 ms doubling to an
  8 s cap, up to 10 attempts) rather than dropping the record on the first exception.
- **Preserves FIFO** across retries: the head record is not skipped past (stronger than AWS, which may
  reorder or duplicate).
- **Drops a poison record** immediately on a deterministic terminal failure
  (`ValidationException`/`InvalidArgumentException`) so it cannot wedge the queue behind it.
- **Gives up an episode** after the retry budget is exhausted, dropping the buffered records and marking
  the destination `GAVE_UP`; a later change event starts a fresh episode and self-heals once the stream
  recovers.
- **Bounds memory** at 1000 buffered records per destination, evicting the oldest on overflow.

Disabling a destination or deleting the table discards that destination's buffered records and stops all
future sends for it; a send already in flight at that instant may still complete (teardown cannot recall
an in-flight request, an inherent and harmless race). Buffered records are held **in memory only**: they
are not durable and are lost on restart (this is an emulator, not an at-least-once pipeline). Records that are permanently dropped (terminal, give-up,
or overflow) are counted and logged, and per-destination delivery health (forwarded/retried/dropped
counts, queue depth, last error, and current health) is tracked for inspection.
```

### Single-statement PartiQL IAM actions

With IAM enforcement enabled, `ExecuteStatement` checks `dynamodb:PartiQLSelect`,
`dynamodb:PartiQLInsert`, `dynamodb:PartiQLUpdate` or `dynamodb:PartiQLDelete` according to the
statement's operation. A policy can grant that action on the specific table ARN; a wildcard
resource or a `dynamodb:ExecuteStatement` permission is not required. This mapping covers the
single-statement API; batch and transaction authorization are separate paths.
