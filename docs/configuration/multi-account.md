# Multi-Account Isolation

Floci supports full per-account resource isolation out of the box. Resources created by one account are invisible to all others — no configuration flag required.

## How It Works

Floci reads the **Access Key ID** (AKID) from a signed request's `Authorization` header, a presigned URL's `X-Amz-Credential` or the `x-amz-credential` field of an S3 browser POST form, and resolves the account in this order:

1. An exactly 12-digit AKID is used directly as the account ID.
2. An active long-term IAM access key resolves to the account that owns it.
3. A live STS temporary credential resolves to its recorded account.
4. Any other key falls back to `FLOCI_DEFAULT_ACCOUNT_ID`.

Legacy S3 headers (`Authorization: AWS <access-key>:<signature>`) use the same account-routing rules when IAM enforcement is disabled. This supplies request metadata, not SigV2 authentication. S3 still rejects these headers when `FLOCI_AUTH_VALIDATE_SIGNATURES` or `FLOCI_SERVICES_S3_ENFORCE_AUTH` is enabled.

```
Authorization: AWS4-HMAC-SHA256 Credential=111111111111/20260510/us-east-1/sqs/aws4_request, ...
                                            ^^^^^^^^^^^^
                                            12-digit AKID → account ID 111111111111
```

Once the account ID is determined, every storage read and write is transparently namespaced under it. An SQS queue named `orders` created by account `111111111111` is stored and retrieved as `111111111111/orders` — completely separate from the same queue name under account `222222222222`.

!!! note "Same convention as LocalStack"
    This 12-digit AKID → account ID rule matches LocalStack's multi-account behavior, so existing multi-account test setups work without changes.

## Long-Term IAM Credentials

Active access keys created through IAM route requests back to the account that owns the key. This lets a client keep using its generated `AKIA…` credentials instead of replacing the access key ID with a synthetic 12-digit account ID.

Account selection is AKID-based and is not proof that the caller possesses the corresponding secret. This extends Floci's existing local-emulator trust model for 12-digit AKIDs; do not treat account namespaces as a security boundary between mutually untrusted clients.

## Temporary Credentials (AssumeRole)

STS temporary credentials are also routed to the correct account. When you call `AssumeRole` (or `AssumeRoleWithWebIdentity`, `AssumeRoleWithSAML`, `GetFederationToken`), Floci issues a temporary `ASIA…` access key and remembers which account it belongs to:

- **`AssumeRole` / web-identity / SAML / federation** → the account in the role (or federated-user) ARN. Assuming `arn:aws:iam::222222222222:role/Deployer` from account `111111111111` yields credentials that resolve to **`222222222222`**, so resources created with them land in account B's namespace.
- **`GetSessionToken`** → the caller's account (these credentials carry no role), so they stay in the same account.

```
Account 111111111111 ──AssumeRole arn:aws:iam::222222222222:role/Deployer──▶ ASIA… temp key
                                                                              │
ASIA… temp key ──CreateTable orders──▶ stored as 222222222222/...::orders  ◀──┘
```

This makes the cross-account `AssumeRole`-then-provision pattern (e.g. CloudFormation deploying into a target account) work locally exactly as it does in AWS.

## Default Behavior (Single Account)

If a credential is not a 12-digit account ID, an active IAM access key, or a live STS session (for example, `test`), requests resolve to the default account ID:

```bash
FLOCI_DEFAULT_ACCOUNT_ID=000000000000   # default
```

All ARNs and URLs use this value:

```
arn:aws:sqs:us-east-1:000000000000:my-queue
http://localhost:4566/000000000000/my-queue
```

You can change the default account ID without enabling per-request isolation:

```bash
FLOCI_DEFAULT_ACCOUNT_ID=123456789012
```

## Enabling Multi-Account Isolation

Use 12-digit numeric access key IDs. The secret access key can be any non-empty string — Floci does not validate signatures by default.

### AWS CLI

```bash
# Configure two named profiles
aws configure --profile account-a
# AWS Access Key ID: 111111111111
# AWS Secret Access Key: test

aws configure --profile account-b
# AWS Access Key ID: 222222222222
# AWS Secret Access Key: test

export AWS_ENDPOINT_URL=http://localhost:4566

# Create the same queue name under both accounts
aws sqs create-queue --queue-name orders --profile account-a
aws sqs create-queue --queue-name orders --profile account-b

# Each account sees only its own queue
aws sqs list-queues --profile account-a   # → .../111111111111/orders
aws sqs list-queues --profile account-b   # → .../222222222222/orders
```

### AWS SDK (Java)

```java
StaticCredentialsProvider accountA = StaticCredentialsProvider.create(
    AwsBasicCredentials.create("111111111111", "test"));

StaticCredentialsProvider accountB = StaticCredentialsProvider.create(
    AwsBasicCredentials.create("222222222222", "test"));

SqsClient clientA = SqsClient.builder()
    .endpointOverride(URI.create("http://localhost:4566"))
    .region(Region.US_EAST_1)
    .credentialsProvider(accountA)
    .build();

SqsClient clientB = SqsClient.builder()
    .endpointOverride(URI.create("http://localhost:4566"))
    .region(Region.US_EAST_1)
    .credentialsProvider(accountB)
    .build();

// Both calls succeed, resources are fully isolated
clientA.createQueue(r -> r.queueName("orders"));
clientB.createQueue(r -> r.queueName("orders"));
```

### AWS SDK (Python)

```python
import boto3

def client(service, account_id):
    return boto3.client(
        service,
        endpoint_url="http://localhost:4566",
        region_name="us-east-1",
        aws_access_key_id=account_id,      # 12-digit → account ID
        aws_secret_access_key="test",
    )

sqs_a = client("sqs", "111111111111")
sqs_b = client("sqs", "222222222222")

sqs_a.create_queue(QueueName="orders")
sqs_b.create_queue(QueueName="orders")

print(sqs_a.list_queues()["QueueUrls"])  # [".../111111111111/orders"]
print(sqs_b.list_queues()["QueueUrls"])  # [".../222222222222/orders"]
```

## ARNs Include the Correct Account ID

Floci embeds the resolved account ID in every ARN it generates:

```
arn:aws:sqs:us-east-1:111111111111:orders
arn:aws:lambda:us-east-1:222222222222:function:my-fn
arn:aws:s3:::my-bucket                         # S3 ARNs are account-agnostic
```

## Isolation Scope

All services that use `StorageFactory` participate in account isolation automatically. This covers every service in Floci — SQS, SNS, S3, DynamoDB, Lambda, SSM, Secrets Manager, KMS, Kinesis, EventBridge, Cognito, RDS, ElastiCache, OpenSearch, MSK, and more.

[AWS Organizations](../services/organizations.md) sits on top of this model: the organization's state lives in the management account's namespace, member accounts created with `CreateAccount` are immediately usable as 12-digit access key IDs, and — with IAM enforcement plus `FLOCI_SERVICES_ORGANIZATIONS_SCP_ENFORCEMENT_ENABLED` — service control policies attached in the organization constrain what member-account identities may do.

Background workers (Lambda event-source pollers, DynamoDB TTL sweeper, MSK readiness poller, OpenSearch readiness poller) iterate across all accounts internally and route writes back to the originating account. No cross-account data leaks through these async paths.

**S3 exception — global bucket namespace.** S3 buckets are isolated per account by default like every
other service, but real S3 bucket names are globally unique. Set
`FLOCI_SERVICES_S3_GLOBAL_BUCKET_NAMESPACE=true` to make bucket/object resolution span every account's
partition, so a bucket created in one account is visible cross-account — needed when a workload writes a
bucket in one account and reads it from another (see [S3](../services/s3.md#global-bucket-namespace)).

## Signature Validation

By default Floci does not verify SigV4 signatures. Only the access key ID matters for account resolution, so the secret access key can be any non-empty string.

`FLOCI_AUTH_VALIDATE_SIGNATURES` verifies the SigV4 signature of every signed request, for every service, without evaluating any policy, and leaves unsigned requests alone:

- **S3** verifies every placement (`Authorization` header, presigned URL and presigned POST); see [S3 Signature Verification](../services/s3.md#signature-verification).
- **Every other service** verifies the `Authorization` header or a SigV4 presigned query string. A nonblank Authorization header takes precedence. The canonical request is rebuilt from the request as it arrived, with the path encoded the way AWS signers encode it outside S3 and the body's own SHA-256 as the payload hash. A default port (`:443`, `:80`) in the `Host` header makes no difference, whether it was signed, sent, both or neither. A refusal comes back in the protocol the request used, with the Query and REST-XML name first (Route 53, CloudFront and S3 Control answer in XML) and the JSON, CBOR and REST-JSON name second: `SignatureDoesNotMatch` or `InvalidSignatureException` for a signature that does not verify or is more than 15 minutes from server time, `InvalidClientTokenId` or `UnrecognizedClientException` for an access key Floci does not know, and `IncompleteSignature` or `IncompleteSignatureException` for an `Authorization` header that misses a part or is not well formed otherwise. Presigned requests use their `X-Amz-Expires` lifetime (1–604800 seconds) and may be at most 15 minutes in the future. A credential scope whose date is not that of the request is refused in both placements. A signed `x-amz-content-sha256` payload marker is honored; otherwise the actual body is hashed. SigV4a is not verified here. API Gateway `execute-api` requests and AppSync GraphQL keep their own verifiers; API Gateway documents its [IAM authorization](../services/api-gateway.md#iam-authorization). The presigned query of a viewer request a CloudFront distribution serves is not checked: CloudFront verifies no signature, and passes on what its cache behavior forwards to the origin, which verifies it (see [CloudFront](../services/cloudfront.md)). A viewer `Authorization` header to a distribution is still verified, whatever service it names, because the viewer signs it for the origin; with `FLOCI_SERVICES_S3_ENFORCE_AUTH` on it is left to S3, which verifies the one a distribution passes on to an S3 origin.

A session's signature verifies only with the session token STS issued with it, compared as a whole. For a program that writes
data of its own behind the token, `FLOCI_AUTH_SESSION_TOKEN_DELIMITERS` names the characters that end a token, for example
`:,`: Floci compares the token up to the first of them and ignores the rest. A character that the issued tokens contain
themselves would refuse every session.

An expired presigned query reports `Signature expired: <signed-date> is now earlier than <cutoff>`.
The cutoff is the server time minus `X-Amz-Expires`, so the message describes the URL's lifetime.
An expired header signature uses the same wording with a cutoff 15 minutes before server time.
Query and header signatures more than 15 minutes ahead report
`Signature not yet current: <signed-date> is still later than <cutoff>`, with a cutoff 15 minutes
after server time.

A header-signed or presigned request whose credential scope names another service than the one it goes
to is refused, even when its secret is right. When the receiving service has one signing name, the
message is `Credential should be scoped to correct service: '<service>'`. Where Floci accepts several
names, it is `Credential should be scoped to the service receiving the request.`, because some of them
are aliases. Floci has one endpoint for every service, so a header-signed Query request goes to the
Query service it is signed for, which answers an action it does not have with its own error. Services
that share a signing name are each accepted under it: `apigateway` for API Gateway V2, `bedrock` for
Bedrock and Bedrock Runtime, `events` for both EventBridge APIs. On the shared `/tags` routes the ARN
names the service that receives the request. On the other routes that several services share, the request
belongs to the service it is signed for. A Lambda function URL takes a signature made for `lambda` when its
auth type is `AWS_IAM`; under `NONE` the name is not compared, because the header is the function's to read.
Neither is that of a CloudFront viewer's `Authorization` header, which is signed for the origin. A
header-signed request for an operation Floci does not serve can match the path of another service.
It is refused the same way, except on the paths Floci already answers with 404
`UnknownOperationException`, such as AppSync's `GET /v2/apis`.

To verify signatures:

```bash
FLOCI_AUTH_VALIDATE_SIGNATURES=true
FLOCI_AUTH_PRESIGN_SECRET=your-secret   # for pre-signed URL verification
```

Once it is on, every signed request must use credentials Floci can verify: `test`/`test` (unless [bootstrap administrators](../services/iam.md#explicit-local-account-bootstrap) are declared), or credentials created through Floci IAM or STS (including the session token for STS credentials). A synthetic 12-digit account key fails on every service, with `403 InvalidAccessKeyId` from S3 header-signed requests, `403 SignatureDoesNotMatch` from S3 presigned POSTs, and `403 InvalidClientTokenId` or `403 UnrecognizedClientException` elsewhere. For multi-account access, use IAM or STS credentials for the target account; `test`/`test` routes to `FLOCI_DEFAULT_ACCOUNT_ID`. The same applies to workloads Floci launches: a container started without a role, such as a Lambda function with no execution role, is given placeholder credentials that do not verify, so give it a role.

When `validate-signatures` is `false` (the default), S3 signatures are verified only under `FLOCI_SERVICES_S3_ENFORCE_AUTH`, and no other service verifies them. Account routing remains AKID-based regardless of this setting.

### Workloads Floci launches, under IAM enforcement

With `FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED=true`, a container Floci launches gets AWS credentials only from a role session Floci vends for it, or from an AWS configuration directory mounted into it. A mounted AWS configuration is the operator's choice and is used as it is: its credentials act as the identity they name, outside the per-workload role model. Without either, Floci writes none into the container, and keeps it from asking for instance metadata Floci doesn't serve. The exceptions are EC2 instances, tasks on an EC2 container instance and EMR nodes with a metadata relay, whose instance metadata Floci serves. Writing none for a workload that names no role follows AWS:

- an EC2 instance without an instance profile has no role credentials in its instance metadata: the `iam/security-credentials/role-name` category in the [EC2 User Guide](https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/ec2-instance-metadata.html) says "If there is an IAM role associated with the instance ... Otherwise, not present.";
- an ECS task on Fargate without a task role has none: "On ECS Fargate, EC2 instance profiles are not available for containers in your tasks." ([IAM roles for Amazon ECS tasks](https://docs.aws.amazon.com/AmazonECS/latest/developerguide/task-iam-roles.html)). Floci treats every task so, whatever its launch type, except a task on an EC2 container instance, which reads the role of the container instance's profile from the instance metadata Floci serves;
- a Batch job without a job role and an EMR workload with neither a runtime role nor an instance profile have none either.

A workload whose named role Floci does not vend a session for runs without credentials too under enforcement: an ECS task or an MWAA environment whose role is not in Floci's IAM, Lambda functions on the Kubernetes executor, SageMaker training jobs and endpoints, Managed Service for Apache Flink applications, and ECS tasks while `floci.services.ecs.task-role-credentials.enabled` is off. Credentials set in a workload's own environment are its owner's and are kept, and the Floci UI keeps acting as the operator. With enforcement off, nothing changes.

## Persistence and Account Isolation

Storage keys are namespaced per account at the persistence layer. When using `persistent`, `hybrid`, or `wal` storage modes, each account's data is stored under its own key prefix. Restarting Floci restores each account's resources independently.

When a normal scoped read misses, the storage wrapper can migrate an older unprefixed
record. A supplied key such as `222222222222/resource` already contains an account
prefix, so it is only looked up inside the caller's namespace. It cannot be used as
an alias that reads or moves the raw record belonging to account `222222222222`.
The same prefix-shaped logical key still works when it was explicitly stored in
the caller's namespace.

This rule also applies to the single-key migration helper that checks a legacy
value's owner. Genuine unprefixed legacy records remain eligible for migration,
including to a nondefault account when its owner is established by the caller's
predicate. The separate migration helper for known older key formats continues
to handle intentional account-prefixed legacy keys.

For many services Floci can tell the owner of such an older record, from the ARN or
the account ID it holds or from its key. They are CloudWatch and CloudWatch Logs,
DynamoDB, EKS, ElastiCache, EventBridge, the Glue Schema Registry, Kinesis, KMS,
Managed Service for Apache Flink, Amazon MQ, OpenSearch, Organizations, Redshift,
SageMaker AI, Secrets Manager, SNS, SQS, Systems Manager and WAF. The record moves to
its owner's account when the service starts, and no other account finds it. When the
owner already has a record under that key, its own stays, and the older one is dropped
with a warning in the log.

A record that names no account goes with the record it is part of, as the history of a
Systems Manager parameter goes with the parameter and the targets of an EventBridge rule
with the rule. An ElastiCache parameter group or subnet group goes to the one account
whose caches name it and that has none of that name itself. Every other record that names
no account belongs to the default account (`FLOCI_DEFAULT_ACCOUNT_ID`): a Redshift
cluster, for example, with its automated snapshots. A record that an earlier version of
Floci already moved to the default account stays there.

S3 handles older objects in twelve-digit bucket names explicitly. On a scoped
miss, it verifies the stored bucket and object key before migrating metadata to
the bucket owner's namespace. Unscoped data belongs to the configured default
account, so another account's same-named bucket cannot claim it. This applies
with either setting of the global bucket namespace; existing scoped data wins.

## Configuration Reference

| Variable | Default | Description |
|---|---|---|
| `FLOCI_DEFAULT_ACCOUNT_ID` | `000000000000` | Account ID used when the AKID does not resolve directly or through a stored credential |
| `FLOCI_DEFAULT_REGION` | `us-east-1` | Region used when not derivable from the `Authorization` header |
| `FLOCI_AUTH_VALIDATE_SIGNATURES` | `false` | Verify the SigV4 signature of every signed request, for every service, without evaluating policies |
