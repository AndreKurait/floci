# S3 Tables

**Protocol:** REST JSON
**Signing service:** `s3tables`
**Endpoint:** `http://localhost:4566`

Floci emulates the S3 Tables control plane for local development, Terraform
convergence, and SDK integration tests. It is a separate AWS service from S3:
S3 Tables requests are signed as `s3tables` and use REST JSON routes such as
`/buckets` and `/tables/{tableBucketARN}/{namespace}`.

## Scope

This service stores table-bucket, namespace, table, policy, maintenance
configuration, bucket metrics configuration, and metadata-location state, and gives every table a warehouse:
a bucket of its own, named like the ones AWS creates (`<id>--table-s3`), which
`GetTable` and `GetTableMetadataLocation` report as `warehouseLocation`. An
Iceberg client such as Spark's `S3TablesCatalog` writes the table's data and
metadata files there through Floci's S3 and commits each new metadata file
with `UpdateTableMetadataLocation`. A `CreateTable` that gives
`metadata.iceberg.schema` writes the table's first metadata file
(`metadata/00000-<uuid>.metadata.json`) in its warehouse, as AWS does: the format version the
`format-version` property names (2 when not given, or 3), the fields numbered from 1 in order
whatever ids they give, unpartitioned, unsorted, and the other `properties` kept, with
`write.parquet.compression-codec` set to `zstd` unless one is given. As on AWS, `BadRequestException`
(400) "The specified metadata is not valid" answers properties without a schema, a field without a
name or a type, a name given twice, ids given for only some fields or given twice, a type that is not
an Iceberg primitive of the table's format version (`timestamp_ns`, `timestamptz_ns`, `variant`,
`unknown`, `geometry` and `geography` need format version 3), a decimal precision above 38 or below
its scale, a `fixed` length of 0, and a required `unknown` field.
`format-version` 1 is checked the same way, but Floci writes no file for it, where AWS writes a
format version 1 table. The
`schemaV2`, `partitionSpec` and `writeOrder` members do not shape that file yet, and a table created
without a schema, with only a `schemaV2`, or in format version 1 has no metadata location until a
client commits one. Deleting the table deletes its warehouse
and everything in it, every object version included. A warehouse bucket is the
table's storage, not a general purpose bucket, so `ListBuckets` leaves it out. As on AWS, it refuses `ListObjectsV2`
with `MethodNotAllowed` (405) and `DeleteObject` with `AccessDenied` (403), whether or not IAM is enforced: a table's
files go with the table. Floci still answers `ListObjects`, the first version, there, and `DeleteObjects` while IAM is
not enforced. It does not run an Iceberg engine itself: compaction, snapshot expiry, replication, and publishing metrics
to CloudWatch are outside this implementation.

A table's ARN ends in an id Floci mints when it creates the table
(`arn:aws:s3tables:<region>:<account>:bucket/<bucket>/table/<id>`), as AWS's
do, so two tables of one name in different namespaces have their own ARNs, and
a rename keeps it. `GetTable` takes either `tableArn` or the table bucket's
ARN, namespace and name. A table created by an earlier Floci keeps the ARN it
was stored with, which ends in its name.

Table buckets and namespaces get an id too, which `GetTableBucket`,
`GetNamespace`, `GetTable` and the list operations return as `tableBucketId`
and `namespaceId`. A bucket or namespace created by an earlier Floci gets one
derived from its bucket's ARN and its name, so it reads the same id every time,
after a restart too.

## Supported operations

| Area | Operations |
|---|---|
| Table buckets | CreateTableBucket, GetTableBucket, ListTableBuckets, DeleteTableBucket |
| Storage classes | GetTableBucketStorageClass, PutTableBucketStorageClass, GetTableStorageClass |
| Bucket encryption | PutTableBucketEncryption, GetTableBucketEncryption, DeleteTableBucketEncryption |
| Bucket policy | PutTableBucketPolicy, GetTableBucketPolicy, DeleteTableBucketPolicy |
| Bucket storage class | GetTableBucketStorageClass |
| Bucket maintenance | PutTableBucketMaintenanceConfiguration, GetTableBucketMaintenanceConfiguration |
| Bucket metrics configuration | PutTableBucketMetricsConfiguration, GetTableBucketMetricsConfiguration, DeleteTableBucketMetricsConfiguration |
| Namespaces | CreateNamespace, GetNamespace, ListNamespaces, DeleteNamespace |
| Tables | CreateTable, GetTable, ListTables, DeleteTable, RenameTable |
| Metadata location | GetTableMetadataLocation, UpdateTableMetadataLocation |
| Table encryption | GetTableEncryption |
| Table policy | PutTablePolicy, GetTablePolicy, DeleteTablePolicy |
| Table maintenance | PutTableMaintenanceConfiguration, GetTableMaintenanceConfiguration |
| Tags | TagResource, UntagResource, ListTagsForResource |

The tag operations take a table bucket's ARN or a table's ARN. They read and
change the same tags `CreateTableBucket` and `CreateTable` store, which IAM
also reads for `aws:ResourceTag/<key>` conditions. A table keeps its tags
through a rename, and tagging leaves its `versionToken` as it is. A resource
holds at most 50 tags, and keys beginning with `aws:` are refused, on create as
on `TagResource`.

Tables must use `ICEBERG` format. `UpdateTableMetadataLocation` implements
optimistic concurrency: supply the table's current `versionToken`; a stale
token returns `ConflictException`.

`ListTables` pages the way S3 Tables does: `maxTables` bounds how many tables the
response carries, and a list that did not fit answers with a `continuationToken` that
resumes after the last table of the page. A page carries no token once the list is
exhausted, and an absent `maxTables` bounds nothing either: the whole listing comes back
in one response. A `maxTables` outside 1 to 1000, a `maxTables` that is not a number, and a
token the operation did not issue all answer `BadRequestException` (400); a token is bound
to the region, bucket, namespace and prefix of the listing that produced it, so resuming
under another filter is refused rather than silently reinterpreted. Tables are
listed in name order, and a bucket-wide listing that holds one name in two namespaces keeps them
apart on the resume, so a page boundary costs neither table. `ListTableBuckets` and
`ListNamespaces` take the same two members on AWS and are not paged here yet; each
returns everything it holds.

`GetTableBucketEncryption` returns the encryption configuration stored by
`CreateTableBucket`, including a configured KMS key ARN. Buckets created
without an explicit configuration, including those loaded from older
snapshots, report `AES256`. The KMS key a configuration names is checked, and
encrypts the files of the tables that take it ([KMS keys](#kms-keys)).
`PutTableBucketEncryption` replaces the bucket's configuration, and
`DeleteTableBucketEncryption` removes it so the bucket reports `AES256` again.
`CreateTableBucket`, `PutTableBucketEncryption` and `CreateTable` accept
`AES256` or `aws:kms`, and `aws:kms` needs a `kmsKeyArn` that is the ARN of a
key, not of an alias; anything else returns `BadRequestException`.
Either change applies to tables created afterwards: a table that already exists
keeps the encryption it was created with.

`GetTableEncryption` returns the encryption configuration supplied to
`CreateTable`. A table created without one reports its table bucket's
configuration, as AWS applies the bucket's default encryption to new tables.
A missing table or namespace returns `NotFoundException`.

### Permissions on table data {#table-data-permissions}

With IAM enforcement on, S3's operations on the objects of a warehouse are checked as actions of S3 Tables on the
table, the ones the S3 user guide lists under
[Access management for S3 Tables](https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-tables-setting-up.html):

| Action on the table | S3 operations |
|---|---|
| `s3tables:GetTableData` | `GetObject`, `HeadObject`, `ListParts` |
| `s3tables:PutTableData` | `PutObject`, `CreateMultipartUpload`, `UploadPart`, `CompleteMultipartUpload`, `AbortMultipartUpload` |

An action of S3, `s3:*` included, permits nothing there, and neither does the policy or a tag of the warehouse bucket:
the policies of the table and of its table bucket decide, `s3tables:namespace`, `s3tables:tableName` and
`aws:ResourceTag` hold the table's own values, and a refusal names the action of S3 Tables and the table. The same goes
for a copy's source and destination, for a request through an access point, and for a role or a caller a service reads or
writes the objects as, Redshift's `COPY` and `UNLOAD` among them. A request made through a gateway endpoint of S3 needs
that endpoint's policy to allow the action of S3 Tables too, as in the guide's
[example](https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-tables-VPC.html).

An operation on an object that the guide lists for neither action, such as `DeleteObject`, `PutObjectTagging` or
`PutObjectAcl`, is refused for every caller with `Access Denied` alone; the S3 API reference does not list them either
among the [operations S3 Tables supports](https://docs.aws.amazon.com/AmazonS3/latest/developerguide/developing-s3-tables-APIs.html).
That page gives every file of a table the ACL `bucket-owner-full-control`, which can't be changed: a write that
names it needs no other permission, and one that names another ACL or a grant is refused as `PutObjectAcl` is. Floci lets
a write name `private` too, as for any object.

An unsigned request on a warehouse is refused, whatever a policy or an ACL says: the S3 user guide says that
[public access policies are not supported](https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-tables-restrictions.html)
for S3 Tables. Floci still takes such a policy for a table or a table bucket.

Requests on the warehouse bucket itself, `HeadBucket` among them, are still checked as S3's own actions on the bucket.
So a read of an object that does not exist answers 404 to a caller with `s3:ListBucket` on the warehouse, and 403 to any
other. With only S3's own access checks on (`FLOCI_SERVICES_S3_ENFORCE_AUTH`), the warehouse
bucket's policy decides, as for any bucket, and the role of a Redshift `COPY` or `UNLOAD` needs the actions above.

### KMS keys {#kms-keys}

The key of a table bucket has to be there, in the table bucket's Region, whether or not IAM is enforced:
`CreateTableBucket` and `PutTableBucketEncryption` answer one that is not with `ForbiddenException` (403), "User: ... is
not authorized to perform: kms:DescribeKey on this resource because the resource does not exist in this Region, no
resource-based policies allow access, or a resource-based policy explicitly denies access". With IAM enforcement on, a
caller who may not make that request gets the same answer. AWS's create and update handlers of
`AWS::S3Tables::TableBucket` need the permission too, and a stack asks for it as the identity it acts as. The request
carries `kms:ViaService` `s3tables.<region>.amazonaws.com`. A key in any state answers it, so a table bucket takes a
disabled one.

`CreateTable` checks the key of the new table, its own or its table bucket's. The S3 user guide says under
[Permission requirements for S3 Tables SSE-KMS encryption](https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-tables-kms-permissions.html)
that S3 Tables checks whether its maintenance service principal, `maintenance.s3tables.amazonaws.com`, has access to
the key, and that `CreateTable` fails otherwise. So the key has to be an enabled symmetric encryption key of the Region,
whether or not IAM is enforced, and with IAM enforcement on its policy has to allow the principal `kms:GenerateDataKey`
and `kms:Decrypt`. The refusal is a `ForbiddenException` in Floci's words, the guide giving none. The principal's
requests carry the encryption context `aws:s3:arn`, whose value is below the ARN of the table, as in the guide's example
key policy: `<table-or-table-bucket-arn>/*` allows them. The guide gives neither `aws:SourceArn` nor `aws:SourceAccount`
for them, so a statement that needs one allows nothing here. The default policy of a new key does not name the
principal, so it needs the guide's statement first.

The files in the warehouse of a table with a key are encrypted with it, and those of any other table with `AES256`. The
S3 API reference says that a file's encryption
[can't be changed](https://docs.aws.amazon.com/AmazonS3/latest/developerguide/developing-s3-tables-APIs.html), so
`x-amz-server-side-encryption`, `aws:kms:dsse` too, and the key ID, the encryption context and the S3 Bucket Key choice
beside it change nothing on a write there; the answer names what the file is encrypted with. Nor does the warehouse
bucket's own encryption: `PutBucketEncryption` and `DeleteBucketEncryption` are answered on it, and `GetBucketEncryption`
reads back what was set, but the table's files keep the table's encryption. The API reference does not list a
customer-provided key (SSE-C) for a table's files. S3 refuses one in every Region but `me-south-1` and `me-central-1`,
as it does for a new bucket, whatever the warehouse bucket's own encryption blocks; in those two the file is encrypted
with it, and writing or reading the file needs the permission on the table's key all the same.

As for any bucket, S3 asks AWS KMS for the caller: a write to a table with a key needs
`kms:GenerateDataKey` on the key and a read `kms:Decrypt`, the two permissions the guide asks for to access such a table.
The Iceberg REST endpoint reads and writes the metadata file as its caller too. The requests carry the encryption context
`aws:s3:arn` `<table-arn>/<object key>`, so a policy can name the table or its table bucket. Whether or not IAM is
enforced, a file can't be read or written while its key is disabled or pending deletion.

`CreateTable` does not ask for the caller's own permissions on the key: the first metadata file is written as the
maintenance principal. That the key is a customer managed one is not checked. A table with a key that was created by a
version of Floci that did not encrypt its files has new files encrypted with the key; the files it has stay as they are.

Storage classes support `STANDARD` (the default) and `INTELLIGENT_TIERING`.
`PutTableBucketStorageClass` changes the default for new tables. Each table
retains the class selected at creation, either its explicit configuration or
the bucket's default at that time. Bucket settings and table classes survive
restarts in persistent storage modes. These settings are metadata; Floci does
not move table data between storage tiers.

Bucket metrics configuration is disabled by default. `PutTableBucketMetricsConfiguration`
enables it, and `GetTableBucketMetricsConfiguration` returns the bucket ARN and the
fixed configuration ID `EntireBucket`. Repeated puts preserve that configuration.
Deleting a configuration is idempotent; subsequent reads return `NotFoundException`
until it is enabled again. This state uses the bucket's configured storage mode
and is removed with the bucket. The three metrics APIs authorize their individual
IAM actions against the exact table-bucket ARN.

Snapshots store the metrics setting only for enabled buckets. Before downgrading Floci,
delete active metrics configurations and stop Floci cleanly so file-backed stores flush the updated records.

## Iceberg REST endpoint

Floci serves Amazon S3 Tables' [Iceberg REST endpoint](https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-tables-integrating-open-source.html) at `/iceberg` on the Floci endpoint (`https://s3tables.<region>.amazonaws.com/iceberg` on AWS), signed for the `s3tables` service. A request to `/iceberg` signed for `glue` reaches [AWS Glue's endpoint](glue.md#iceberg-rest-endpoint) instead. The warehouse is a table bucket's ARN, and `GetConfig` answers the path prefix `{prefix}` as that ARN URL-encoded.

```python
spark = (SparkSession.builder
    .config("spark.sql.catalog.s3tables", "org.apache.iceberg.spark.SparkCatalog")
    .config("spark.sql.catalog.s3tables.type", "rest")
    .config("spark.sql.catalog.s3tables.uri", "http://localhost:4566/iceberg")
    .config("spark.sql.catalog.s3tables.warehouse", "arn:aws:s3tables:us-east-1:000000000000:bucket/local-warehouse")
    .config("spark.sql.catalog.s3tables.rest.sigv4-enabled", "true")
    .config("spark.sql.catalog.s3tables.rest.signing-name", "s3tables")
    .config("spark.sql.catalog.s3tables.rest.signing-region", "us-east-1")
    .getOrCreate())
```

The operations served are `GetConfig`, `ListNamespaces`, `CreateNamespace`, `LoadNamespaceMetadata`, `NamespaceExists`, `DeleteNamespace`, `ListTables`, `CreateTable`, `LoadTable`, `TableExists`, `UpdateTable`, `DeleteTable` and `RenameTable`, and `GetConfig` lists their routes in `endpoints`. They act on the bucket's own namespaces and tables, in the caller's account and the Region the request is signed for, as S3 Tables' API reads a table bucket ARN: a table created here is an S3 Tables table at its warehouse location, and each commit writes the next metadata file there and moves the table's metadata location with its version token, a stale token answering `CommitFailedException` (409). The commit path is the one AWS Glue's endpoint uses for a federated table bucket. A bucket the caller does not hold there, one whose ARN names another Region or account included, answers `NoSuchWarehouseException` (404), and a table that does not exist answers `no_such_table` (404), the error type S3 Tables uses where AWS Glue's endpoint answers `NoSuchTableException`. A table with no metadata location yet, as a `CreateTable` without a schema leaves it, is listed, and loading it answers `invalid_metadata_location` (400), as on AWS. `RenameTable` moves the table its `source` names to its `destination`, in the same namespace or another of the bucket's, as S3 Tables' `RenameTable` does, keeping its warehouse and metadata location. A `source` that does not exist answers `no_such_table` (404), a `destination` namespace that does not exist `NoSuchNamespaceException` (404), and a `destination` table that exists `AlreadyExistsException` (409).

`CreateTable` requires `stage-create`, as S3 Tables does: a request without it answers `required_field_is_null` (400). Floci refuses with `BadRequestException` (400) what an S3 Tables table cannot be: a namespace of more than one level, a namespace property other than the `owner` Spark adds to every `CREATE NAMESPACE` (which is let go), a create that names a location, a staged create (`stage-create`), a commit that would create a table S3 Tables does not hold (`assert-create`, the second half of a staged create), a commit that moves a table out of its warehouse, and a `DeleteTable` without `purgeRequested=true`, since dropping a table deletes its warehouse, data and all, as S3 Tables' `DeleteTable` does.

Under IAM enforcement, each route is checked as the first S3 Tables action the S3 User Guide lists for its operation, on the table bucket its `{prefix}` (or `GetConfig`'s `warehouse`) names, or on the table its path names (for `RenameTable`, its body's `source`), and each of its requests needs the actions the guide lists after it too: `LoadTable` also needs `s3tables:GetTableData`, and `CreateTable` and `UpdateTable` `s3tables:PutTableData`, `CreateTable`'s on the table it creates. The `s3tables:namespace` and `s3tables:tableName` condition keys take the namespace and the table from the path (for `RenameTable`, from its body's `source`), never from a query parameter the caller adds. A request IAM refuses returns HTTP 403 in the Iceberg REST error model. Floci uses the type `AccessDeniedException` and omits the AWS-specific error header. AWS uses the type `forbidden` and sends an `x-amzn-ErrorType` header with an `IrcForbiddenResponse` value.

Not yet: other accounts' table buckets are not served.

## CloudFormation

A stack makes `AWS::S3Tables::TableBucket`, `Namespace`, `Table`, `TablePolicy` and `TableBucketPolicy`. `Ref` is the
name of a table and, for a policy, the ARN of the table or table bucket it belongs to.

- [A changed `TableName` or `Namespace`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-s3tables-table.html)
  renames the table, which keeps its ARN and its data.
- [A changed `TableBucketName`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-s3tables-tablebucket.html)
  or a namespace with [another `Namespace` or `TableBucketARN`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-s3tables-namespace.html)
  is another table bucket or namespace. The old one is deleted once the update is done. One that still holds a namespace
  or table made outside the stack refuses that and stays.
- A table that drops `Compaction` or `SnapshotManagement` keeps the settings it has.
- A table bucket's `UnreferencedFileRemoval` is put as its `icebergUnreferencedFileRemoval` maintenance configuration,
  once, when the bucket is made or when the template changes it. A bucket that drops it keeps the configuration it has.
- A policy fails when its table or table bucket already has one, so a stack does not overwrite a policy made outside it.
- With IAM enforcement on, the stack's caller needs the `s3tables` permissions of the calls that the stack makes for
  these three types, such as `s3tables:PutTablePolicy`. The rollback of an update needs those of the calls that undo
  it, such as `s3tables:UntagResource` for a tag that the update added.

## Example

```bash
export AWS_ENDPOINT_URL=http://localhost:4566
export AWS_DEFAULT_REGION=us-east-1
export AWS_ACCESS_KEY_ID=test
export AWS_SECRET_ACCESS_KEY=test

bucket_arn=$(aws s3tables create-table-bucket --name local-warehouse --query arn --output text)
aws s3tables create-namespace --table-bucket-arn "$bucket_arn" --namespace analytics
aws s3tables create-table \
  --table-bucket-arn "$bucket_arn" \
  --namespace analytics \
  --name events \
  --format ICEBERG
```

`GetTableBucketStorageClass` returns the storage-class configuration supplied to
`CreateTableBucket`. An omitted configuration, including in older snapshots,
reports `STANDARD`; an explicit `INTELLIGENT_TIERING` setting is preserved.
This is bucket configuration readback only. Storage-class updates, per-table
storage-class reads and inheritance, and physical tier transitions are not
implemented.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_S3TABLES_ENABLED` | `true` | Enables the S3 Tables REST JSON service. |
| `FLOCI_STORAGE_SERVICES_S3TABLES_MODE` | Global storage mode | Optional per-service storage-mode override. |
| `FLOCI_STORAGE_SERVICES_S3TABLES_FLUSH_INTERVAL_MS` | `5000` | Persistence flush interval for hybrid storage. |
