# CloudTrail

**Protocol:** JSON 1.1 (`X-Amz-Target: com.amazonaws.cloudtrail.v20131101.CloudTrail_20131101.*`)
**Endpoint:** `POST http://localhost:4566/`

Floci emulates a CloudTrail trail's full life cycle and emits S3 data and management events, IAM and STS API calls
and selected Secrets Manager management writes to the trail's CloudWatch Logs log group, if it has one, and to its
destination bucket as gzipped JSON log files at the AWS-shaped key path:

```
${prefix}AWSLogs/${accountId}/CloudTrail/${region}/yyyy/MM/dd/${accountId}_CloudTrail_${region}_${YYYYMMDDTHHMMZ}_${rand12}.json.gz
```

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `CreateTrail` | Creates a trail, optionally tagged via `TagsList`, and returns its ARN |
| `DescribeTrails` | Returns the settings for one or more trails |
| `GetTrail` | Returns the settings of one trail, named by name or by ARN |
| `DeleteTrail` | Deletes a trail |
| `UpdateTrail` | Updates the settings of an existing trail |
| `PutEventSelectors` | Configures the event selectors for a trail |
| `GetEventSelectors` | - |
| `PutInsightSelectors` | Enables or turns off Insights on a trail; the selectors are only kept |
| `GetInsightSelectors` | Returns the Insights selectors of a trail that has any |
| `PutEventConfiguration` | Sets how the data events of a trail are aggregated, which is only kept |
| `GetEventConfiguration` | Returns the aggregation set for a trail |
| `StartLogging` | Starts logging for a trail |
| `StopLogging` | Stops logging for a trail |
| `GetTrailStatus` | Returns the logging status of a trail, and how its deliveries went |
| `LookupEvents` | Returns the management events in the account's event history, newest first |
| `ListTrails` | - |
| `AddTags` | Adds or overwrites tags on a trail, identified by ARN |
| `RemoveTags` | Removes the given tag keys from a trail, identified by ARN |
| `ListTags` | Returns the tags for one or more trails, identified by ARN |
<!-- floci:actions:end -->

`GetTrail` returns the configuration inside `Trail`, including the home Region,
destination bucket and logging flags. Names resolve in the caller's Region;
an ARN can identify another Region's trail within the caller's account.
Missing and deleted trails return `TrailNotFoundException`. This read does not
establish that log delivery or digest validation has completed.

Selector matching honors `ReadWriteType` (`All`, `ReadOnly`, `WriteOnly`)
and `AWS::S3::Object` data resource ARNs in any of these forms:

- `arn:aws:s3:::` — every bucket
- `arn:aws:s3:::bucket/` — every key in the bucket
- `arn:aws:s3:::bucket/prefix` — keys with the given prefix
- `arn:aws:s3:::bucket/prefix/key` — exact key match

## Insights and event aggregation

`PutInsightSelectors` keeps the Insights types to log on a trail, with the event categories they are for, and an empty
list turns Insights off ([PutInsightSelectors](https://docs.aws.amazon.com/awscloudtrail/latest/APIReference/API_PutInsightSelectors.html)).
`GetInsightSelectors` answers `InsightNotEnabledException` for a trail that has none, and `HasInsightSelectors` of a
trail says whether it has. `PutEventConfiguration` keeps the `AggregationConfigurations` of a trail's data events; one
without them changes nothing, and an empty list takes them away.

Floci finds no unusual activity and aggregates no events, so neither puts a log file into the bucket. It doesn't check
that the trail logs the events an Insights type needs. There are no event data stores: a request that names one is
refused with `UnsupportedOperationException`, and with `InvalidParameterCombinationException` where it names a trail too.

An `AWS::CloudTrail::Trail` of a stack gives both as `InsightSelectors` and `AggregationConfigurations`. An update that
drops one of them takes it off the trail; what was put there outside the stack stays while the template doesn't change
the property.

## Stacks

`Ref` of an `AWS::CloudTrail::Trail` returns the trail's name, and `Fn::GetAtt` with `Arn` its ARN. Another `TrailName`
[replaces the trail](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-cloudtrail-trail.html):
the new one is made with all the settings of the template, and the old one is deleted once the stack update is done.

A stack update that fails puts its `AWS::CloudTrail::Trail` back as it was: the settings, the event and Insights
selectors, the event aggregation, the tags and, where the update started or stopped the trail, whether it logs.

## Caller identity

A request signed with an STS role session is recorded with `userIdentity.type: "AssumedRole"`, the session ARN,
its `RoleId:SessionName` principal ID and access key ID. `sessionContext` names the issuing role and includes the
session's creation time and MFA state, as described in the
[CloudTrail identity reference](https://docs.aws.amazon.com/awscloudtrail/latest/userguide/cloudtrail-event-reference-user-identity.html).
Management and S3 data events use the same identity resolution. IAM users, the local root stand-in and unknown
keys keep their existing identity records.

## Source address

`sourceIPAddress` is "the IP address that the request was made from"
([CloudTrail record contents](https://docs.aws.amazon.com/awscloudtrail/latest/userguide/cloudtrail-event-reference-record-contents.html)):
the address of the connection Floci received the request on. An `X-Forwarded-For` header is not read on its own,
since any client can send one. Behind a reverse proxy, Quarkus's own proxy settings make the address it forwards
the source address, from the proxies they name only:

```bash
QUARKUS_HTTP_PROXY_PROXY_ADDRESS_FORWARDING=true
QUARKUS_HTTP_PROXY_ALLOW_X_FORWARDED=true
QUARKUS_HTTP_PROXY_TRUSTED_PROXIES=10.0.0.5   # the proxy's address or range
```

Quarkus takes the first address in `X-Forwarded-For`, so the proxy must set the header to the address its own
connection came from, replacing any the client sent (nginx's `proxy_set_header X-Forwarded-For $remote_addr`). A
proxy that appends to the client's header (nginx's `$proxy_add_x_forwarded_for`) leaves the client's choice first,
and that is what gets recorded.

With `floci.tls.enabled`, Floci's own TCP proxy relays every connection to Quarkus; the source address is that of
the client the proxy accepted the connection from, not the proxy's loopback address. That client comes before an
address Quarkus's own proxy settings take from forwarding headers.

## Request ID

`requestID` is "the value that identifies the request. The service being called generates this value"
([CloudTrail record contents](https://docs.aws.amazon.com/awscloudtrail/latest/userguide/cloudtrail-event-reference-record-contents.html)):
the request ID the call was answered with, so that a caller can find the record of a call it made, a failed one
included. The response carries it in `x-amz-request-id` and `x-amzn-RequestId`, and in its body where the protocol
has one: a Query response's `RequestId`, an S3 error's `RequestId`. S3's is 16 uppercase letters and digits, as in
the S3 records of the [S3 User Guide](https://docs.aws.amazon.com/AmazonS3/latest/userguide/cloudtrail-logging-understanding-s3-entries.html)
(`"requestID": "47B8E8D397DCE7A6"`) and those S3 writes since 2024 (`"requestID": "4XRNRGRFH6RES629"`); the other
services' a UUID. No AWS page names S3's alphabet: Floci draws from the characters its IDs show, digits and the
letters but `I`, `L`, `O` and `U`.

## Caller identity

Each record's `userIdentity` describes the caller as CloudTrail's
[userIdentity element](https://docs.aws.amazon.com/awscloudtrail/latest/userguide/cloudtrail-event-reference-user-identity.html)
types it:

- `Root` for the account's own credentials (the `test` credential, or an access key ID that is the account ID), and
  for the credentials the root's `GetSessionToken` issued: `principalId` is the account ID, `arn` the account's
  `root` ARN, and `userName` the account's alias, absent when it has none, since "the userName field can't contain
  Root".
- `IAMUser` for a user's access key, and for the credentials a user's `GetSessionToken` issued, with `userName`.
- `AssumedRole` for a role session: `principalId` is the role ID and the session name, `arn` the session's
  `assumed-role` ARN, and `sessionContext.sessionIssuer` the role (`type: Role`). A session opened with
  `AssumeRoleWithWebIdentity` names its identity provider in `sessionContext.webIdFederationData.federatedProvider`:
  the IAM OIDC identity provider's ARN when the role's account has one for the token's issuer, the issuer's name
  otherwise.
- `FederatedUser` for a federation token, with the root or the IAM user that called `GetFederationToken` as its
  `sessionContext.sessionIssuer`.

Temporary credentials carry a `sessionContext` with the session's `attributes`: `creationDate`, when they were
issued, and `mfaAuthenticated`, `true` for a `GetSessionToken` session opened with an MFA code and for a role session
assumed by a caller who authenticated with an MFA device (an `AssumeRole` with `SerialNumber` and `TokenCode`, or signed
with such a `GetSessionToken` session). The role session's own requests still publish `aws:MultiFactorAuthPresent` as
`false`: "CloudTrail logging is separate from what IAM requires when API calls are made with the assumed role's
credentials". A session opened with a source identity names it in `sessionContext.sourceIdentity`. An EC2 instance's role
credentials name the IMDS version that delivered them in `sessionContext.ec2RoleDelivery`, `1.0` for IMDSv1 and `2.0` for
IMDSv2. A long-term key carries no `sessionContext`.

A request IAM enforcement refuses names the same caller in its `errorMessage`.

## Multi-Region trails

`DescribeTrails` with no `trailNameList` returns the trails of the caller's Region and, as shadow trails, the multi-Region trails created in another Region. With `includeShadowTrails` set to false it returns only the trails whose home Region is the caller's, as on AWS, so a walk over every Region sees each trail once. A trail named by ARN is returned whatever the flag. Floci does not replicate organization trails into member accounts, so there are no organization shadow trails.

## Log file bucket

With IAM enforcement on, a trail's log files are written to its bucket as `cloudtrail.amazonaws.com`, for the trail (`aws:SourceArn`) and with the `bucket-owner-full-control` ACL, and only where the bucket's policy allows it, as on AWS ([Amazon S3 bucket policy for CloudTrail](https://docs.aws.amazon.com/awscloudtrail/latest/userguide/create-s3-bucket-policy-for-cloudtrail.html): "To deliver log files to an S3 bucket, CloudTrail must have the required permissions"). `CreateTrail`, and an `UpdateTrail` naming a bucket or a prefix, need the policy that page gives, `s3:GetBucketAcl` on the bucket and `s3:PutObject` under `<prefix>/AWSLogs/<account>/`; without it they fail with `InsufficientS3BucketPolicyException`, and with `S3BucketDoesNotExistException` where there is no such bucket. A policy taken away later stops the delivery: the records are kept for the next attempt, up to 1,024 records or 4 MiB for a trail, and `GetTrailStatus` answers the refusal in `LatestDeliveryError`. With enforcement off, which is the default, nothing is asked of the bucket.

The log files of a trail without a key of its own are stored with SSE-S3 whatever the bucket's default encryption is ([Encrypting CloudTrail log files](https://docs.aws.amazon.com/awscloudtrail/latest/userguide/encrypting-cloudtrail-log-files-with-aws-kms.html): "If you don't enable SSE-KMS encryption, your log files and digest files are encrypted using SSE-S3 encryption"), so the policy of the bucket's KMS key does not decide a delivery.

## Encryption settings and CloudWatch Logs

`CreateTrail` and `UpdateTrail` record `KmsKeyId`, `CloudWatchLogsLogGroupArn` and `CloudWatchLogsRoleArn`, and `DescribeTrails` returns them, so a Terraform `aws_cloudtrail` with encryption or log delivery reads back what it declared. `UpdateTrail` with an empty value clears one, as on AWS.

The log files of a trail with a `KmsKeyId` are stored with SSE-KMS under that key, with the trail's ARN as `aws:cloudtrail:arn` in the encryption context, so whoever reads one needs `kms:Decrypt` too ([How AWS CloudTrail uses AWS KMS](https://docs.aws.amazon.com/awscloudtrail/latest/userguide/how-kms-works-with-cloudtrail.html)). The key is given by its ID, its ARN or an alias, is one of the bucket's Region, and is stored and answered as its ARN. With IAM enforcement on, the key's policy has to let `cloudtrail.amazonaws.com` use it for the trail (`aws:SourceArn`), as [Configure AWS KMS key policies for CloudTrail](https://docs.aws.amazon.com/awscloudtrail/latest/userguide/create-kms-key-policy-for-cloudtrail.html) gives it: `kms:GenerateDataKey*`, and `kms:Decrypt` for a bucket with an S3 Bucket Key. The page's statement for `kms:DescribeKey` is not asked for, as a trail is created without it on AWS too. Without the others `CreateTrail` and `UpdateTrail` fail with `InsufficientEncryptionPolicyException`, for a key that is not in the bucket's Region with `KmsKeyNotFoundException`, and for one that cannot encrypt, such as a disabled one, with `KmsException`. A policy taken away or a key disabled later stops the delivery, as a bucket policy does. With enforcement off no trail is refused for its key, and one AWS KMS does not hold is stored as sent; its log files are then not delivered, which `GetTrailStatus` answers in `LatestDeliveryError`.

## Sending events to CloudWatch Logs

The events of a trail with a `CloudWatchLogsLogGroupArn` and a `CloudWatchLogsRoleArn` go to that log group as well as to the bucket ([Sending events to CloudWatch Logs](https://docs.aws.amazon.com/awscloudtrail/latest/userguide/send-cloudtrail-events-to-cloudwatch-logs.html)), where metric filters and subscription filters read them. Each is one log event: the event as JSON, with the time it happened as its timestamp. They are in the log stream `<account>_CloudTrail_<region>` ([log stream naming](https://docs.aws.amazon.com/awscloudtrail/latest/userguide/cloudwatch-log-group-log-stream-naming-for-cloudtrail.html)), which is created with the first of them. The Region is the trail's own, also for the events a multi-Region trail has from other Regions. An event over 256 KB is left out, as on AWS ([quotas](https://docs.aws.amazon.com/awscloudtrail/latest/userguide/WhatIsCloudTrail-Limits.html)).

A log group without a role is refused with `InvalidCloudWatchLogsRoleArnException`, and a role without a log group, or an ARN that is not a log group's, with `InvalidCloudWatchLogsLogGroupArnException`. With IAM enforcement on, `CreateTrail`, and an `UpdateTrail` naming either, also need a role of the account that trusts `cloudtrail.amazonaws.com` and a log group that exists in the account. The trust policy AWS shows for that role has no condition. CloudTrail's page on the [confused deputy problem](https://docs.aws.amazon.com/awscloudtrail/latest/userguide/cross-service-confused-deputy-prevention.html) recommends `aws:SourceArn` and `aws:SourceAccount` in resource policies and does not say that it sends them when it assumes this role, so in Floci a statement that asks for one of them does not let CloudTrail in.

Each delivery is then made as the role, which needs `logs:CreateLogStream` while the stream does not exist and `logs:PutLogEvents` on it ([role policy](https://docs.aws.amazon.com/awscloudtrail/latest/userguide/cloudtrail-required-policy-for-cloudwatch-logs.html)). `GetTrailStatus` answers when events were last sent in `LatestCloudWatchLogsDeliveryTime`, and why they were not in `LatestCloudWatchLogsDeliveryError`. That does not hold up the bucket's log files: events the log group did not take are kept apart, up to the same 1,024 records or 4 MiB, and sent with the next attempt, which is Floci's choice, as AWS does not say what becomes of them. With enforcement off the role is not checked, and a log group that is not there is only told by the status.

## S3 Coverage

S3 requests are recorded under the event names and categories the S3 User Guide gives them
([Amazon S3 CloudTrail events](https://docs.aws.amazon.com/AmazonS3/latest/userguide/cloudtrail-logging-s3-info.html)),
which are not always the API's: `PutBucketLifecycleConfiguration` is `PutBucketLifecycle`,
`PutObjectLockConfiguration` is `PutBucketObjectLockConfiguration`, `PutPublicAccessBlock` is
`PutBucketPublicAccessBlock`, and `PutObjectRetention` is `PutObjectLockRetention`. The other Object Lock calls are
named the same way, as AWS's sample events and EventBridge schema for S3's CloudTrail events name them:
`GetObjectLockRetention`, `PutObjectLockLegalHold`, `GetObjectLockLegalHold`.

- **Data events**, matched by data event selectors: the object-level operations (`PutObject`, `GetObject`,
  `HeadObject`, `DeleteObject`, `CopyObject`, the object ACL, tagging, Object Lock, attributes and annotation
  operations, `CreateMultipartUpload`, `UploadPart`, `UploadPartCopy`, `CompleteMultipartUpload`,
  `AbortMultipartUpload`, `ListParts`, `RestoreObject`, `SelectObjectContent`), `ListObjects`, `ListObjectVersions`,
  `HeadBucket`, and `DeleteObjects`, followed by a `DeleteObject` for each object it deleted, as the guide says
  "the event record for an Amazon S3 DeleteObjects data event includes both the DeleteObjects event and a
  DeleteObject event for each object deleted". An Object Lock call carries the retention and legal hold it read or
  left in `additionalEventData.objectRetentionInfo`: `retentionInfo` (`retainUntilMode`, `retainUntilTime`,
  `lastModifiedTime`, in epoch milliseconds) for a retention call, `legalHoldInfo` (`isUnderLegalHold`,
  `lastModifiedTime`) for a legal hold call and for a retention a call sets on an object under one.
  `requestParameters` carries `bucketName`, `Host`, `key` and the request's query parameters (`"versionId": "..."`,
  `"list-type": "2"`, a sub-resource with an empty value, `"tagging": ""`), without a presigned URL's `X-Amz-*`
  signature, and the request headers S3 records, as sent, on success and failure alike: `x-amz-copy-source` for
  `CopyObject` and `UploadPartCopy`, `x-amz-copy-source-if-match` and `If-None-Match` for `CopyObject`; for `PutObject`
  `x-amz-server-side-encryption`, `x-amz-server-side-encryption-aws-kms-key-id`, `x-amz-server-side-encryption-context`,
  `x-amz-server-side-encryption-customer-algorithm`, `x-amz-acl`, `If-Match`, `x-amz-storage-class` and its
  `x-amz-grant-full-control` under `accessControlList`; `x-amz-server-side-encryption-customer-algorithm` for
  `GetObject` and `x-amz-acl` for `PutObjectAcl`. Other headers, such as `x-amz-expected-bucket-owner`, checksums and
  `x-amz-sdk-checksum-algorithm`, `x-amz-tagging`, `x-amz-meta-*`, the metadata and tagging directives, `Range` and an
  SSE-C key, are not recorded, as records captured from S3 in 2026 leave them out. A write that succeeded carries in
  `responseElements` the response headers that name the version it left, removed or copied and the encryption it applied
  (`x-amz-version-id`, `x-amz-delete-marker`, `x-amz-copy-source-version-id`, `x-amz-server-side-encryption`,
  `x-amz-server-side-encryption-aws-kms-key-id`, `x-amz-server-side-encryption-customer-algorithm`), for `PutObject`,
  `CopyObject`, `DeleteObject`, the object tagging writes and the multipart upload calls: a delete that left a delete
  marker is `{"x-amz-delete-marker": "true", "x-amz-version-id": "<the marker's>"}`, the removal of a version
  `{"x-amz-version-id": "<that version's>"}`. A retention or legal hold set on a version the request names carries that
  version as `x-amz-version-id`. `responseElements` is `null` for a read, a failed call, and a write that answered none
  of those headers, such as a delete in an unversioned bucket.
- **Management events**, matched by management event selectors: `ListBuckets`, `CreateBucket`, `DeleteBucket`,
  `ListMultipartUploads` (which the guide does not list, but S3 "logs all control plane operations as management
  events" and records it so) and the bucket configuration operations the guide lists (versioning, lifecycle, Object
  Lock, policy, tagging, ACL, CORS, encryption, public access block, ownership controls, logging, notification,
  replication, website, request payment, accelerate, and the analytics, inventory, metrics and Intelligent-Tiering
  configurations).
  `requestParameters` carries `bucketName`, `Host`, the request's query parameters (a sub-resource with an empty
  value, `"versioning": ""`), an XML configuration body as the guide's `PutBucketAcl` record writes one
  (`"VersioningConfiguration": {"Status": "Suspended", "xmlns": "..."}`, booleans and numbers such as `Days` typed;
  for `CreateBucket`, the `CreateBucketConfiguration` that names the bucket's Region),
  a bucket policy as its document under `bucketPolicy`, and the request headers S3 records: for `CreateBucket`
  `x-amz-acl`, `x-amz-object-ownership` and the `x-amz-grant-full-control`, `x-amz-grant-read` and `x-amz-grant-write`
  grants under `accessControlList`, `x-amz-acl` for `PutBucketAcl`, and `x-amz-request-payer` for `GetBucketAcl`,
  `GetBucketCors`, `GetBucketLocation`, `GetBucketLogging`, `GetBucketRequestPayment`, `GetBucketVersioning`,
  `GetBucketWebsite`, `ListMultipartUploads`, `PutBucketRequestPayment` and `PutBucketTagging`. The record carries the
  bucket in `resources` (except for `CreateBucket`) and `additionalEventData`, and `responseElements` is `null`.

Another request the guide lists no event for, such as a listing of analytics configurations, is not recorded. Both
success and error paths emit; an error populates `errorCode` and `errorMessage` (`NoSuchKey`, `NoSuchBucketPolicy`,
etc.), and a failure whose response carries no error code, such as a failed `HEAD`, is not recorded.

If `floci.services.iam.enforcement-enabled` is set, IAM-deny responses also
emit records with `errorCode: "AccessDenied"` and an `errorMessage` in the format S3's
[access denied messages](https://docs.aws.amazon.com/AmazonS3/latest/userguide/troubleshoot-403-errors.html)
take, which "is also available in AWS CloudTrail logs": the message S3 answers with (`User: <caller> is not
authorized to perform: <action> on resource: "<resource>" because <the policy that refused it>`, or `Access Denied`
for a caller outside the bucket owner's organization). A refused data event is named as CloudTrail names the
operation the request matched and marked `readOnly` as it does, from
`src/main/resources/aws/cloudtrail-s3-data-events.json`, which `make cloudtrail-s3-data-events-sync` generates from
botocore's S3 model, the S3 user guide's [data events table](https://docs.aws.amazon.com/AmazonS3/latest/userguide/cloudtrail-logging-s3-info.html)
(vendored by `tools/aws/fetch_cloudtrail_s3_data_events.py`) and AWS's S3 service reference: `HeadBucket`,
`CopyObject`, `UploadPart` and `CreateMultipartUpload` are recorded as themselves although they are checked as
`s3:ListBucket` or `s3:PutObject`, `ListObjectsV2` as `ListObjects`, and `PutObjectRetention` as
`PutObjectLockRetention`. A refused management event, such as `ListBuckets` or `PutBucketVersioning`, is recorded
as a management event, under the name above. A request refused for a permission it needs besides its own, such as
`s3:PutObjectTagging` for an upload that sets tags, is recorded as the operation. A browser `POST` upload, whose
credential is in its form fields, is recorded as `PostObject` when IAM refuses it.

## IAM Coverage

Every IAM API call is recorded as a management event, as CloudTrail
["logs all authenticated API requests to IAM"](https://docs.aws.amazon.com/IAM/latest/UserGuide/cloudtrail-integration.html):
one IAM ran, one IAM answered with an error, and, with `floci.services.iam.enforcement-enabled`, one IAM enforcement
refused.

- `eventSource` is `iam.amazonaws.com` and `awsRegion` the Region IAM signs for in the request's partition
  (`us-east-1` in `aws`). IAM is a global service, so only a trail with `IncludeGlobalServiceEvents` (the default)
  records its calls, and only a multi-Region trail or one whose home Region is that Region.
- `readOnly` is `true` for the actions AWS's service reference
  ([`iam.json`](https://servicereference.us-east-1.amazonaws.com/v1/iam/iam.json)) gives the Read or List access
  level, vendored as `readOnlyActions` in `iam-action-resources.json` by `make iam-action-resources-sync`.
- `requestParameters` holds the request's members, named with a lower first letter (`userName`, `policyArn`,
  `tags: [{"key": ..., "value": ...}]`), numbers and booleans typed as botocore's IAM model types them. A member the
  model marks sensitive (a password, a private key) is left out, and a request whose only members are sensitive
  (`ChangePassword`) has `"requestParameters": null`.
- `responseElements` is `null` for a failed call and for a read-only one, as CloudTrail
  "redacts the responseElements information" of a read-only event. Otherwise it holds the call's result
  (`{"accessKey": {...}}` for `CreateAccessKey`), numbers, booleans and timestamps typed as the model types them,
  timestamps written as CloudTrail writes them (`Oct 29, 2024 2:43:20 PM`), and without the members the model marks
  sensitive (`secretAccessKey`, a service-specific credential's password or secret, a virtual MFA device's seed).
- An error IAM models is recorded under its error shape's name: `NoSuchEntity` as `NoSuchEntityException`,
  `DeleteConflict` as `DeleteConflictException`, with IAM's message. A call IAM enforcement refuses, on its
  policies or because a `GetSessionToken` session without MFA cannot make it, is recorded as
  `errorCode: "AccessDenied"` and `"requestParameters": null`, with the message and the request ID the refusal
  answered with, under the call the request names in `Action`, else in `Operation`.
- `sourceIPAddress` is the address the request came from and `userAgent` its `User-Agent`; `requestID` is the one
  IAM answered with. `userIdentity` is the caller as it was before the call ran, so a key that deletes itself is
  still recorded as its user's.
- Like every management event, an IAM call also reaches the account's event history, which `LookupEvents` reads,
  whether or not a trail records it.

How each member is typed, which members are sensitive and each error's shape name are read from
`iam-cloudtrail-shapes.json`, which `make aws-data-sync` generates from the pinned botocore.

## STS Coverage

Every STS API call is recorded as a management event, as CloudTrail
["logs all authenticated API requests to IAM and AWS STS API operations"](https://docs.aws.amazon.com/IAM/latest/UserGuide/cloudtrail-integration.html):
one STS ran, one STS refused, and, with `floci.services.iam.enforcement-enabled`, one IAM enforcement refused.

- `eventSource` is `sts.amazonaws.com`. A request to a Regional endpoint is recorded in the Region it was signed for,
  and reaches the trails of that Region whatever their `IncludeGlobalServiceEvents`. A request whose `Host` is the
  partition's global endpoint (`sts.amazonaws.com`) is recorded in that endpoint's signing Region (`us-east-1` in
  `aws`) as a global service event, which only a trail with `IncludeGlobalServiceEvents` records: "AWS CloudTrail
  logs for requests made to the AWS STS global endpoint will be sent to the US East (N. Virginia) Region".
- `readOnly` and `responseElements` follow the
  [IAM User Guide's table](https://docs.aws.amazon.com/IAM/latest/UserGuide/cloudtrail-integration.html#cloudtrail-integration_signin-tempcreds):
  `AssumeRole`, `AssumeRoleWithSAML` and `AssumeRoleWithWebIdentity` are read-only and carry the call's result;
  `AssumeRoot`, `GetFederationToken` and `GetSessionToken` are not read-only and carry it too. `GetWebIdentityToken`
  is not read-only. Any other call (`GetCallerIdentity`, `GetAccessKeyInfo`, `DecodeAuthorizationMessage`) is
  read-only with `"responseElements": null`.
- `requestParameters` and `responseElements` hold the request's members and the call's result, named with a lower
  first letter and typed as botocore's STS model types them (`"durationSeconds": 900`,
  `tags: [{"key": ..., "value": ...}]`, `"sessionTokenSize": 1428`). A member the model marks sensitive (the SAML
  assertion, the web identity token, a trade-in token, `secretAccessKey`) is left out, and so is the MFA code
  (`tokenCode`), which the guide's records leave out beside the `serialNumber` they keep. A credential's `expiration`
  is written as the guide's records write it (`Feb 12, 2025, 11:16:48 PM`).
- A successful call records `additionalEventData.RequestDetails`: `endpointType` (`global` for a request to the
  global endpoint, `regional` otherwise) and `awsServingRegion`. It also records `ExtendedRequestId` as current
  CloudTrail records carry it, which AWS does not document: the base64 of
  `1:<region>:S:<epoch milliseconds>:<R or G>:<8 letters or digits>`, `G` for the global endpoint.
  `AssumeRoleWithWebIdentity` adds `identityProviderConnectionVerificationMethod`, and `AssumeRoleWithSAML` records
  the assertion's `sAMLAssertionID` and the session's `roleSessionName` rather than the assertion.
- `AssumeRole`, `AssumeRoleWithSAML` and `AssumeRoleWithWebIdentity` carry the role in `resources`
  (`AWS::IAM::Role`), and `AssumeRoleWithSAML` the SAML provider too.
- `AssumeRoleWithSAML` and `AssumeRoleWithWebIdentity` name their caller as a `SAMLUser` or a `WebIdentityUser`, the
  latter under the ARN of the IAM OIDC identity provider of the role's account that vouched for the token, else under
  the issuer's name (`accounts.google.com`), as the
  [userIdentity reference](https://docs.aws.amazon.com/awscloudtrail/latest/userguide/cloudtrail-event-reference-user-identity.html#STS-API-SAML-WIF)
  gives its `identityProvider` and `principalId`. They are recorded once STS accepted the assertion or the token; the guide says some non-authenticated STS requests "might
  not be logged". They are recorded in the account of the role, in its event history and its trails, as the guide's
  table gives the caller's account as "n/a" and its examples' `recipientAccountId` is the role's account.
- An `AssumeRole` of a role of another account is recorded in both accounts, as the guide says the call "is logged in
  the calling account and the account where the AWS STS operation is performed". The role's account records the
  caller as an `AWSAccount`, by its `accountId` and `principalId` ("Account number and principal ID (if a user)", the
  guide's table). The two records carry the same time, `requestID` and `sharedEventID`, each its own `eventID` and
  `recipientAccountId`; a call in one account carries no `sharedEventID`. A refused one is recorded in the caller's
  account alone: "CloudTrail does not log denied AWS STS requests in the target account for cross-account role
  assumptions". `AssumeRoot` is recorded in the caller's account alone.
- An error is recorded under the code STS answered with. A refused call (`AccessDenied`) is recorded with its message
  and request ID, `"requestParameters": null` and no `resources`; any other error keeps the request's members.
- `sourceIPAddress` is the address the request came from and `userAgent` its `User-Agent`. Like every management
  event, an STS call also reaches the account's event history, whether or not a trail records it.
- Not recorded yet: a refused or invalid `AssumeRoleWithSAML` or `AssumeRoleWithWebIdentity`, a successful
  `GetWebIdentityToken` (its refusals are recorded), and `GetDelegatedAccessToken`.

## Management Write Coverage

Successful Secrets Manager `PutSecretValue` and `UpdateSecret` API calls produce management
records when a logging trail selects them. New trails include management events by default.
Basic selectors honor `IncludeManagementEvents`, `ReadWriteType` (against each event's `readOnly`), and source exclusions.
Advanced selectors evaluate `eventCategory`, `eventSource`, `eventName`, `readOnly`, `eventType`,
and `userIdentity.arn`; unsupported fields do not match these records.

Records have `eventCategory: Management` and `managementEvent: true`; the Secrets Manager writes have `readOnly: false`.
Sensitive secret values are omitted. Buffers and background S3 delivery retain the originating
account, including when different accounts use the same trail name. Multi-region trails cover
regions within their own partition.

These writes also reach EventBridge's default bus in the request's account and region. See
[Secrets Manager event delivery](secrets-manager.md#secret-write-events) for prerequisites,
the secret-specific event pattern, and the limits of this coverage.

## Event History

`LookupEvents` reads the event history: every management event Floci records, in the caller's
account and region, whether or not a trail is logging, as on AWS. Events come back newest first, at most 50 a page
with a `NextToken` for the rest (as on AWS, the token is accepted only with the same parameters), and can be narrowed by `StartTime`, `EndTime` and one
`LookupAttributes` entry (`EventId`, `EventName`, `EventSource`, `ReadOnly`, `Username` or
`AccessKeyId`). Each event carries `CloudTrailEvent`, the full record as a trail delivers it.

The history keeps 90 days and at most 10,000 events per account and region, in memory: it does not
survive a restart, and an emulator reset empties it. Records name no resources, so `Resources` is empty and a `ResourceType` or
`ResourceName` attribute matches nothing. Floci records no Insights events, so `EventCategory: insight`
returns an empty page; any other category is refused with `InvalidEventCategoryException`.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_CLOUDTRAIL_ENABLED` | `true` | Enable or disable the service |
| `FLOCI_SERVICES_CLOUDTRAIL_FLUSH_INTERVAL_SECONDS` | `60` | How often the writer flushes buffered records into the destination bucket. Real CloudTrail delivers with ~5 minute latency; the local default is shorter for fast feedback loops. |

## Example

```bash
export AWS_ENDPOINT_URL=http://localhost:4566
export AWS_DEFAULT_REGION=us-east-1
export AWS_ACCESS_KEY_ID=test AWS_SECRET_ACCESS_KEY=test

aws s3 mb s3://my-source
aws s3 mb s3://my-trail-logs

aws cloudtrail create-trail \
    --name my-trail \
    --s3-bucket-name my-trail-logs

aws cloudtrail put-event-selectors \
    --trail-name my-trail \
    --event-selectors '[{
        "ReadWriteType": "All",
        "IncludeManagementEvents": false,
        "DataResources": [{
            "Type": "AWS::S3::Object",
            "Values": ["arn:aws:s3:::my-source/"]
        }]
    }]'

aws cloudtrail start-logging --name my-trail

# Drive some traffic
echo hello | aws s3 cp - s3://my-source/greeting.txt
aws s3 cp s3://my-source/greeting.txt -

# After ~60s, log files appear
aws s3 ls s3://my-trail-logs/AWSLogs/ --recursive
```
