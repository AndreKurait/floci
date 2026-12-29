# Resource Groups Tagging API

**Protocol:** JSON 1.1, and Smithy RPC v2 CBOR, the first protocol the service model lists
**Header:** `X-Amz-Target: ResourceGroupsTaggingAPI_20170126.<Action>` (JSON 1.1), or
`POST /service/ResourceGroupsTaggingAPI_20170126/operation/<Action>` with `smithy-protocol: rpc-v2-cbor` (CBOR)
**Endpoint prefix:** `tagging`

Floci emulates the AWS Resource Groups Tagging API for local tests that need
centralized tag discovery across AWS-shaped ARNs. `GetResources`, `GetTagKeys`
and `GetTagValues` list both the tags written through this API and the tags
each resource's own service holds, so a queue created with `CreateQueue` tags
is found without a separate `TagResources` call. Any other ARN is accepted as
well, and its tags are kept in the tagging store. A value that is no ARN is
refused with `InvalidParameterException`,
`<value> is not a valid AmazonResourceName (ARN)`.

## Supported Operations

| Operation | Notes |
|-----------|-------|
| `TagResources` | Adds or updates tags for one or more resource ARNs |
| `UntagResources` | Removes tag keys from one or more resource ARNs |
| `GetResources` | Lists tagged resources, with ARN, tag, resource type, and pagination filters |
| `GetTagKeys` | Lists distinct tag keys for the current region |
| `GetTagValues` | Lists distinct values for a requested tag key in the current region |
| `ListRequiredTags` | Lists the tag keys the account's effective tag policy requires, by resource type |
| `GetComplianceSummary` | Counts the resources of the organization's accounts that do not comply with their tag policy |
| `StartReportCreation` | Writes the tag compliance of the organization's resources to an S3 bucket |
| `DescribeReportCreation` | Returns the status and the S3 location of the last report |

`TagResources` and `UntagResources` return an empty `FailedResourcesMap` on
success. An ARN the owning service rejected is listed there with that
service's own `StatusCode`, `ErrorCode` and `ErrorMessage`, such as
`400 BadRequestException` for a reserved `floci:` key on an API key, and the
call still returns HTTP 200. An ARN that names a region other than the
request's fails the whole call with HTTP 400 `InvalidParameterException`,
`Region in the ARN <arn> does not match with the region in which TagResources
API is invoked` (or `UntagResources`), and nothing is tagged or untagged.
`GetResources`, `GetTagKeys`, and `GetTagValues` support pagination tokens for
multi-page responses; a token past the last result returns an empty page.

`TagResources` and `UntagResources` also enforce the member sizes the AWS model
declares: `ResourceARNList` carries 1 to 20 ARNs, and `Tags` and `TagKeys` 1 to
50 entries. A body outside those bounds is refused the way AWS refuses it, by
Smithy's validation layer rather than by the `InvalidParameterException` the two
operations declare: HTTP 400 `ValidationException` reading
`1 validation error detected: Value at 'resourceARNList' failed to satisfy
constraint: Member must have length less than or equal to 20`. A member the body
leaves out takes the not-null violation, and a body that breaks both members
lists both violations in one message. The `Tags` violation quotes the map, the
form a recorded 51-tag refusal carries, while the two list members are named
without echoing their values. Nothing is tagged or untagged.

`GetTagValues` holds its required `Key` to the model's `TagKey` the same way,
1 to 128 characters. A key left out, or sent as JSON null, takes the not-null
violation on `key`, and an empty or longer one the length violation. A tag
really named `null` stays reachable through the string `"null"`.

## IAM enforcement

With [IAM enforcement](iam.md#iam-enforcement-mode) on, `TagResources` and
`UntagResources` need two things, as the AWS API reference says ("In addition
to the `tag:TagResources` permission required by this operation, you must also
have the tagging permission defined by the service that created the
resource"):

- `tag:TagResources` (or `tag:UntagResources`) on `*`, checked for the whole
  call. A caller without it is refused with `AccessDeniedException` and nothing
  is written.
- For each ARN, the tagging permission of the service that owns it, such as
  `sqs:TagQueue` for a queue or `ec2:CreateTags` for an instance, checked on
  that ARN. An ARN the caller may not tag is reported in `FailedResourcesMap`
  with `AccessDeniedException`, status 403 and IAM's own message, and nothing
  is written for it, while the other ARNs of the call are written and the call
  returns HTTP 200. A refused `UntagResources` leaves the tagging store's copy
  of the tags as well, which is where Glue reads its resources' tags from.

The permission each resource type needs comes from
`src/main/resources/aws/iam-tagging-api-actions.json`, generated from AWS's
Service Authorization Reference by `make iam-tagging-api-actions-sync`. A type
whose service lists several tagging actions, such as a CloudWatch Logs log
group (`logs:TagLogGroup`, `logs:TagResource`), takes any one of them, and a
few types need an action on top: an S3 bucket takes `s3:PutBucketTagging` or
`s3:TagResource` and also needs `s3:GetBucketTagging`, and untagging a Glue
connection also needs `glue:GetConnection`. Untagging an S3 bucket also needs
`s3:GetBucketTagging` here: AWS documents it for tagging a bucket, not for
untagging one, so Floci keeps the stricter reading until it is measured. The
generator also holds the table against the examples on the tagging API's own
pages: an EC2 instance's actions on the `TagResources` and `UntagResources`
pages, and a CloudWatch alarm's `cloudwatch:TagResource` on the `FailureInfo`
page ("you need permission to call both TagResources and TagResource in the
CloudWatch API"). API Gateway is checked as its own
`TagResource` is, by method on `arn:aws:apigateway:<region>::/tags/<URL-encoded
ARN>`: `apigateway:PUT` for a REST API resource, `apigateway:POST` for an HTTP
or WebSocket API (`/apis/<id>`), and `apigateway:DELETE` to untag. Both also
need `apigateway:PATCH` on the resource itself, with that resource's own tags as
`aws:ResourceTag/<key>`, as the API Gateway guide says: "To update the tags for
a resource, the user must have PATCH permissions for that resource."

Each check carries the condition keys a direct request to the owning service
would: the resource's own tags as `aws:ResourceTag/<key>`, and, where the
Service Authorization Reference lists them for the action, for the resource
type or, as for Kinesis, for the action on that type, the tags being written as
`aws:RequestTag/<key>` and their keys, or the keys being removed, as
`aws:TagKeys`. Tagging through this API creates
nothing, so `ec2:CreateAction` is not set, and a grant of `ec2:CreateTags`
conditioned on it does not apply. Identity policies, resource policies,
permissions boundaries, session policies and service control policies all
apply to each check, as they do to the owning service's own request.

A tag this API wrote may be in the tagging store rather than in the owning
service, so `aws:ResourceTag/<key>` is read from both:

- Where the owning service says it does not hold the resource, the tagging
  store's tags are the resource's. ECS and Transfer Family can say so, for their
  resources in the caller's account and Region.
- For every other ARN, including one of another account or Region and one of a
  service that cannot tell, the policies must allow the action twice: with the
  service's own tags alone, and with the tagging store's added to them. A
  `Deny` on a tag therefore refuses the call wherever the tag is kept, while a
  tag its own service does not have never grants it, because the tagging store's
  copy may be older than the resource. Glue keeps the tags of its resources in
  the tagging store, so there they are Glue's own and can grant it. When the
  service holds the resource and a tag of the same key, its value counts, as in
  `GetResources`. An allowed `UntagResources` call clears the copy.

Glue keeps the tags of its resources in the tagging store, so a connection's
tags there are Glue's own, and a grant of `glue:GetConnection` on
`aws:ResourceTag/<key>` applies to them.

An ARN is checked whether or not an emulated service holds it, and before the
owning service sees it, so an unauthorized caller gets `AccessDeniedException`
rather than that service's validation error. An ARN whose resource type has no
known tagging permission is refused with `AccessDeniedException`, "Floci
cannot determine the permission the owning service requires to tag this
resource, so it was not tagged.", rather than allowed on `tag:TagResources`
alone; that includes every ARN of a service the generated IAM tables give no
ARN formats, such as Auto Scaling. An S3 object or an EventBridge Scheduler
schedule, which the tagging API does not tag, is reported with
`InternalServiceException`, status 500. With IAM enforcement off, or for a
caller IAM does not evaluate (the default `test` credentials, or an account's
root without service control policies), none of this is checked.

A service that calls the tagging API as a role is checked the same way, but a
refused ARN refuses the whole call rather than being reported on its own.

## Resource discovery

Reads merge two sources for the request's region and account:

- The owning service's tags, for every service that
  [Resource Explorer 2 indexes](resource-explorer.md#discoverable-services),
  including SQS, Lambda, CloudWatch Logs, S3 and API Gateway (REST APIs,
  stages, API keys, usage plans and custom domain names). Only resources that
  carry at least one tag are listed.
- The tagging store, which holds tags written through `TagResources` that were
  not forwarded to an owning service, and the copies EventBridge and Glue keep
  there.

When both hold the same ARN, the result is one mapping, and for the same key
the owning service's value wins. CloudWatch Logs log group ARNs are returned
without the trailing `:*`.

`TagResources` forwards the tags to the owning service only when that service
registers a tag handler, such as API Gateway, MSK, SQS, Lambda or CloudWatch
Logs, and currently lists the exact ARN as one of its resources visible to the
request's region and account, by the same rule reads use. The tags then live
only in the owning service, so `GetApiKey`, `ListQueueTags`, Lambda `ListTags`
and CloudWatch Logs `ListTagsForResource` show a tag set through
`TagResources`, and nothing is written to the tagging store. When the owning
service rejects the tags, for example a reserved `floci:` key on an API key or
a log group ARN with the trailing `:*`, the ARN appears in `FailedResourcesMap`
with that service's error and no tags are stored for it. A log group ARN with
the trailing `:*` is rejected this way whether or not the group exists, as in
AWS, and so is any other ARN ending in `:*` whose service registers a tag
handler, such as an SQS queue ARN. A secret's tags always go to Secrets Manager: an ARN
that is not the whole ARN of a secret of the account, a deleted secret's
included, appears in `FailedResourcesMap` with `ResourceNotFoundException`, and
one scheduled for deletion with `InvalidRequestException`. Every other ARN,
including one the owning service does not list such as an API Gateway deployment
ARN, goes to the tagging store and the owning service is not called.
`UntagResources` routes the same way, and also removes the keys from the
tagging store for every ARN, including one the owning service rejects but not
one reported as unresolved, from another account or refused by IAM, so a copy
stored earlier can always be cleared by a caller allowed to. When the service owning an ARN cannot be read while
routing and no service lists the ARN, it is reported in `FailedResourcesMap`
with `InternalServiceException` (status 500) and left unchanged, while ARNs a
service lists, and ARNs of services that were read, still go through. An ARN
from another account is reported in `FailedResourcesMap` with
`AccessDeniedException` (status 403) and nothing is tagged; AWS also reports
it per ARN, but with the owning service's own error, such as `InvalidAddress`
for SQS or `ValidationException` for CloudWatch Logs.

## Filtering

`GetResources` supports the common Resource Groups Tagging filters:

| Filter | Behavior |
|--------|----------|
| `ResourceARNList` | Restricts results to the requested ARNs |
| `TagFilters` | Matches resources that have each requested key; values are optional |
| `ResourceTypeFilters` | Matches `service` or `service:resourceType`, such as `lambda`, `lambda:function` or `ec2:instance` |
| `ResourcesPerPage` + `PaginationToken` | Pages through matching resource mappings |

The resource type in `service:resourceType` matches the ARN's type, which is
the ARN resource part with one leading `/` dropped, cut at the first `/` or
`:`, or the type the owning service declares for the resource. So
`lambda:function`, `lambda:microvm-image`, `lambda:network-connector`, `logs:log-group`, `ec2:instance`, `apigateway:apikeys` and
`apigateway:restapis/stages` all match. SQS queue ARNs have no type segment, so
`sqs:queue` matches through the type SQS declares for its queues. As in AWS,
`apigateway:restapis` lists REST APIs together with their stages, and a filter
type with a leading `/`, such as `apigateway:/apikeys`, matches nothing.

A resource is visible in the region its ARN names. When the ARN has no region,
such as an S3 bucket ARN, the owning service's region for the resource
decides, also for tags the tagging store holds for that ARN, so an
`eu-west-1` bucket tagged through `TagResources` is not listed from
`us-east-1`. A region-less ARN known only to the tagging store is visible in
every region. As in AWS, a resource the owning service reports without a
region, or in the region `global` as IAM does for users and roles, is never
listed, and `TagResources` does not forward to its owning service; an IAM ARN
is never listed at all, even one only the tagging store holds, for example
after the role is deleted. Every store is per account, so results are scoped
to the calling account. An ARN with an empty account segment, such as an API
Gateway ARN, only leaves the account out of the ARN; the resource is still
listed for the account that owns it.

## Required tags

`ListRequiredTags` reads the caller's effective tag policy in
[Organizations](organizations.md): each resource type in a tag's
`report_required_tag_for` is returned with its CloudFormation types and the
keys required on it, in resource type order. A tag without a `tag_key` is
listed in lowercase, the default capitalization of a tag policy. `<service>:ALL_SUPPORTED` stands
for every type of the service that AWS's Organizations user guide lists with
reporting of required tags, and a type it does not list that way is left out.
An account outside an organization, or without a tag policy, has none. AWS
does not document what it returns in those cases, nor the default page size,
which is 200 in Floci. A `NextToken` is valid for 15 minutes, as in AWS.

## Tag policy compliance

`GetResources` with `IncludeComplianceDetails` compares each resource with the
account's effective tag policy, and `ExcludeCompliantResources` keeps the
noncompliant ones. For each tag of the policy:

| Member | Holds |
|---|---|
| `NoncompliantKeys` | The resource's key, when its capitalization is not the policy's |
| `KeysWithNoncompliantValues` | The policy's key, when the resource has it with another capitalization or value |
| `MissingTagKeys` | The policy's key, when it is required on the resource's type and the resource lacks it |

A value of the policy can have a `*` wildcard. Any capitalization will do for a
required key the policy gives none. A resource without tags complies, as AWS
leaves untagged resources out, and so does any resource of an account without a
tag policy.

`GetComplianceSummary` counts the noncompliant resources of every account of
the organization, or of the accounts, OUs or root in `TargetIdFilters`, by the
attributes in `GroupBy`. It has to be called from the management account in
`us-east-1`, with trusted access for `tagpolicies.tag.amazonaws.com` and a tag
policy attached. A group whose resources all comply has a count of 0. AWS
evaluates an organization every 48 hours; Floci counts the resources as they
are when it is called. Without `GroupBy`, all are in one count. IAM resources
are not counted, as `GetResources` does not list them.

`StartReportCreation` writes a CSV file with every tagged resource of the
organization to
`s3://<bucket>/AwsTagPolicies/<organization id>/<YYYY-MM-ddTHH:mm:ssZ>/report.csv`.
It has the same conditions as `GetComplianceSummary`, and the bucket has to be
in `us-east-1`. The file is written before the call returns, so
`DescribeReportCreation` answers `SUCCEEDED`, or `FAILED` when S3 refused the
file, and never `RUNNING`. Without a report of the last 90 days it answers
`NO REPORT`.

AWS does not document the file. Its columns are those of the
[report on the AWS News Blog](https://aws.amazon.com/blogs/aws/new-use-tag-policies-to-manage-tags-across-multiple-aws-accounts/),
from 2019: `AccountId`, `Region`, `ResourceType`, `ComplianceStatus` (`TRUE` or
`FALSE`), `NoncompliantKeys`, `KeysWithNoncompliantValues` and `ResourceARN`.
The picture is cut off there, so AWS may have more. Several keys in one column
are separated by commas, which is Floci's choice. A resource that only lacks a
required tag is `FALSE` with both key columns empty.

The bucket has to belong to the management account. AWS also delivers to
another account's bucket when its policy allows it.

AWS delivers the report with the caller's credentials. With IAM enforcement,
the caller needs `s3:GetBucketAcl` on the bucket and `s3:PutObject` on the file,
or the call is refused with `InvalidParameterException`. Both are called via
`tagpolicies.tag.amazonaws.com`, and the write has `s3:x-amz-copy-source`, as in
the policy of the
[user guide](https://docs.aws.amazon.com/tag-editor/latest/userguide/tag-policies-orgs.html).
The guide's `s3:GetObject` is not asked for: it is for the copy that AWS keeps in
a bucket of its own. For a bucket encrypted with a KMS key, the caller also needs
`kms:GenerateDataKey`; without it the report is `FAILED`.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_TAGGING_ENABLED` | `true` | Enable or disable the Resource Groups Tagging API service |
| `FLOCI_STORAGE_SERVICES_TAGGING_MODE` | _(global storage mode)_ | Override the storage mode for the tagging store |
| `FLOCI_STORAGE_SERVICES_TAGGING_FLUSH_INTERVAL_MS` | `5000` | Flush interval for the tagging store in `hybrid` mode |

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566
export AWS_DEFAULT_REGION=us-east-1
export AWS_ACCESS_KEY_ID=test
export AWS_SECRET_ACCESS_KEY=test

aws resourcegroupstaggingapi tag-resources \
  --resource-arn-list arn:aws:ec2:us-east-1:000000000000:instance/i-abc123 \
  --tags Environment=dev Team=platform

aws resourcegroupstaggingapi get-resources \
  --tag-filters Key=Environment,Values=dev

aws resourcegroupstaggingapi get-tag-keys

aws resourcegroupstaggingapi get-tag-values --key Environment

aws resourcegroupstaggingapi untag-resources \
  --resource-arn-list arn:aws:ec2:us-east-1:000000000000:instance/i-abc123 \
  --tag-keys Team
```

```python
import boto3

tagging = boto3.client(
    "resourcegroupstaggingapi",
    endpoint_url="http://localhost:4566",
    region_name="us-east-1",
)

arn = "arn:aws:lambda:us-east-1:000000000000:function:my-func"

tagging.tag_resources(
    ResourceARNList=[arn],
    Tags={"Environment": "dev", "Team": "platform"},
)

resources = tagging.get_resources(
    TagFilters=[{"Key": "Environment", "Values": ["dev"]}],
)
print(resources["ResourceTagMappingList"])
```

## IAM authorization

Resource Groups Tagging SDK requests sign with `tagging`, while their IAM
permissions use `tag`, such as `tag:GetResources`. Floci resolves permissions
from the serving service without changing the SDK's signature or routing.
An explicit `tag:GetResources` deny overrides a wildcard allow; a policy
naming `tagging:GetResources` does not grant the operation.

## Out of Scope

- Validation that a `TagResources` ARN names an existing resource: an ARN that
  no emulated service lists is accepted and kept in the tagging store.
- Restricting `TagResources` and `UntagResources` to the resource types AWS
  lists as supported by the tagging API, beyond refusing, under IAM
  enforcement, the types whose tagging permission is not known.
- AWS Organizations tag policy enforcement.
