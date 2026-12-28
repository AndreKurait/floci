# Cost and Usage Reports (`cur:*`)

**Protocol:** JSON 1.1
**Header:** `X-Amz-Target: AWSOrigamiServiceGatewayService.<Action>`
**Endpoint prefix:** `cur`

Floci emulates the legacy AWS Cost and Usage Report (CUR) API. Report
definitions are persisted in Floci's storage backend; emission produces
real Parquet artifacts in Floci's S3 service via the `floci-duck` sidecar.

## Supported Operations

| Operation | Notes |
|-----------|-------|
| `PutReportDefinition` | Creates a new report with its `Tags`; rejects duplicates with `DuplicateReportNameException`; enforces a 5-report-per-account limit |
| `ModifyReportDefinition` | Replaces an existing report's mutable fields; its tags are kept |
| `DescribeReportDefinitions` | Returns every report owned by the calling account |
| `DeleteReportDefinition` | Idempotent; removing a missing report returns 200 |
| `TagResource` / `UntagResource` / `ListTagsForResource` | Tag a report definition by `ReportName`. `TagResource` replaces the value of a key the report already has, and `UntagResource` ignores a key it does not have. A missing report answers `ResourceNotFoundException` |

## Validation rules

Every request is checked by `RequestConstraintCheck` against the types, required members, bounds,
patterns and enums generated from botocore's CUR service model, so an invalid request fails with
`ValidationException` before it reaches the report store. `tools/aws/regen_cur_shapes.py` vendors
them; `make aws-data-sync` regenerates them and `make aws-data-check` checks for drift. Among them:

- `ReportName`: letters, digits and `!-_.*'()`, max 256 chars
- `Tags`: up to 200 in one request, each a `Key` of 1 to 128 characters and a `Value` of up to 256
- `TimeUnit`, `ReportVersioning`, `AdditionalArtifacts`, `AdditionalSchemaElements` and `S3Region`: the model's enums
- Required: `ReportName`, `TimeUnit`, `Format`, `Compression`, `AdditionalSchemaElements`, `S3Bucket`, `S3Prefix`, `S3Region`

Floci also enforces:

- A report holds at most 50 tags, so a `PutReportDefinition` or `TagResource` that would leave it with
  more fails with `ValidationException`. The limit is documented in the model's prose only.
- `Format`: `Parquet` (CSV emission not yet implemented; `textORcsv` returns `ValidationException`)
- `Compression`: `Parquet` (`ZIP` / `GZIP` not yet implemented)
- `ReportName` and `S3Prefix`: letters, digits, `-`, `_` and `.` (and `/` in a prefix), the characters of the
  S3 key the report is written to. A name or prefix with `!`, `*`, `'`, `(` or `)`, which the model allows,
  returns `ValidationException`

## Storage keys

Report definitions are persisted as
`<accountId>::<region>::<reportName>` so the same name is allowed in
different regions or different accounts.

## Emission

Emission produces a Parquet artifact at
`s3://<S3Bucket>/<S3Prefix>/<reportName>/<runId>.parquet`. Each run gets a
fresh UUID, so concurrent emissions never clobber each other.

The pipeline:

1. The shared `EmissionEngine` collects `UsageLine` rows from every
   service that implements the `ResourceUsageEnumerator` SPI introduced
   in [Cost Explorer](ce.md).
2. `FocusRowProjector` converts those rows to FOCUS 1.2 / CUR 2.0 column
   shape using the bundled [Pricing snapshot](pricing.md).
3. The rows are staged as newline-delimited JSON in
   `s3://floci-cur-staging/cur-staging/<reportName>/<runId>.ndjson`.
4. The `floci-duck` sidecar runs
   `COPY (SELECT * FROM read_json_auto(...)) TO 's3://...' (FORMAT PARQUET)`
   to produce the final Parquet object back in Floci S3.
5. The staging object is deleted in a best-effort `finally` block.

With IAM enforcement on, a report is delivered as AWS delivers one, by the billing service, and only where the
destination bucket's policy lets it, as the policy does that the CUR user guide gives under
[Setting up an Amazon S3 bucket for Cost and Usage Reports](https://docs.aws.amazon.com/cur/latest/userguide/cur-s3.html):

- `PutReportDefinition` and `ModifyReportDefinition` need the policy to allow `billingreports.amazonaws.com`
  `s3:GetBucketAcl` and `s3:GetBucketPolicy` on the bucket and `s3:PutObject` on the report's objects. Without them, or
  without the bucket, they fail with `ValidationException`, "Failed to verify customer bucket permission."
- Every emission asks for `s3:PutObject` on the key it is about to write. When the policy was taken away since, it
  fails with `AccessDenied` and the report status is `ERROR`.

The policy is checked with `aws:SourceAccount` the report's account and `aws:SourceArn`
`arn:aws:cur:us-east-1:<account>:definition/*`, whatever the bucket's Region: the guide's policy compares it with
`StringEquals`, so it stands for all the account's reports. The `floci-duck` sidecar then writes the report with a
short-lived session that reaches only that run's staging object and the report's own key.

Two limits remain, as follow-ups. An SSE-KMS destination's key is used as the account's root rather than checked
against the key policy for the billing service. And because that session is the account root's, a service control
policy denying the root `s3:PutObject`, or a bucket policy denying principals that are not AWS services (an
`aws:PrincipalIsAWSService` perimeter), refuses the write although the bucket policy grants the billing service.

### `FLOCI_SERVICES_CUR_EMIT_MODE`

| Value | Behavior |
|-------|----------|
| `synchronous` (default) | Emit on every `PutReportDefinition` / `ModifyReportDefinition` |
| `daily` | Emit every 24h via a CUR-owned scheduled executor (separate from EventBridge Scheduler) |
| `off` | Management plane only — no emission |

`synchronous` mode swallows emission errors so the management mutation
always succeeds; the failure is reflected in
`ReportStatus.LastStatus = ERROR` on the persisted definition.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_CUR_ENABLED` | `true` | Enable or disable the service |
| `FLOCI_SERVICES_CUR_EMIT_MODE` | `synchronous` | Run mode (see above) |
| `FLOCI_SERVICES_CUR_STAGING_BUCKET` | `floci-cur-staging` | S3 bucket used to stage NDJSON before DuckDB writes Parquet |

The `floci-duck` sidecar is started lazily on the first emission, the
same way Athena starts it.

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566
export AWS_DEFAULT_REGION=us-east-1
export AWS_ACCESS_KEY_ID=test
export AWS_SECRET_ACCESS_KEY=test

aws cur put-report-definition --report-definition '{
  "ReportName": "monthly-report",
  "TimeUnit": "MONTHLY",
  "Format": "Parquet",
  "Compression": "Parquet",
  "AdditionalSchemaElements": ["RESOURCES"],
  "S3Bucket": "my-billing",
  "S3Prefix": "reports",
  "S3Region": "us-east-1",
  "AdditionalArtifacts": ["ATHENA"],
  "ReportVersioning": "OVERWRITE_REPORT"
}'

aws cur describe-report-definitions

aws s3 ls s3://my-billing/reports/monthly-report/
```

```python
import boto3, json

cur = boto3.client(
    "cur",
    endpoint_url="http://localhost:4566",
    region_name="us-east-1",
)
cur.put_report_definition(ReportDefinition={
    "ReportName": "monthly-report",
    "TimeUnit": "MONTHLY",
    "Format": "Parquet",
    "Compression": "Parquet",
    "AdditionalSchemaElements": ["RESOURCES"],
    "S3Bucket": "my-billing",
    "S3Prefix": "reports",
    "S3Region": "us-east-1",
})

# Read the resulting Parquet via DuckDB or pyarrow.
import pyarrow.dataset as ds
table = ds.dataset("s3://my-billing/reports/monthly-report/", format="parquet").to_table()
print(table.column_names)
```

## CloudFormation

A stack makes `AWS::CUR::ReportDefinition`, whose `Ref` is the report's name. An update sends the whole definition with
`ModifyReportDefinition`, so an optional setting that the template no longer has is gone; the tags become those of the
template. A create or an update writes the report as the API's calls do. A report in another format than Parquet fails
the stack, as `PutReportDefinition` refuses it.

## Out of Scope

- Resource-tag-keyed report selection beyond what the bundled
  enumerators emit
- `RefreshClosedReports` semantics (accepted but not retroactively
  re-emitted)
- Server-side validation of S3 bucket policies on the destination
  bucket (Floci's S3 service still applies its own bucket-policy
  checks during the write)
