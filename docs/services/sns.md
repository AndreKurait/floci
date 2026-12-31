# SNS

**Protocol:** Query (XML) and JSON 1.0 (both supported)
**Endpoint:** `POST http://localhost:4566/`

## Supported Actions

| Action | Description |
|---|---|
| `CreateTopic` | Create a topic |
| `DeleteTopic` | Delete a topic |
| `ListTopics` | List all topics |
| `GetTopicAttributes` | Get topic configuration |
| `SetTopicAttributes` | Update topic configuration |
| `AddPermission` | Add a labelled statement to a topic's access policy |
| `RemovePermission` | Remove a labelled statement from a topic's access policy |
| `GetSMSAttributes` | Read account SMS preferences in this region |
| `SetSMSAttributes` | Set account SMS preferences in this region |
| `GetSMSSandboxAccountStatus` | Report whether the account is in the SMS sandbox (always outside it) |
| `CreateSMSSandboxPhoneNumber` | Add a sandbox destination number and text it a verification code |
| `VerifySMSSandboxPhoneNumber` | Verify a sandbox number with the code it was sent |
| `DeleteSMSSandboxPhoneNumber` | Remove a sandbox number |
| `ListSMSSandboxPhoneNumbers` | List sandbox numbers and their verification status |
| `CheckIfPhoneNumberIsOptedOut` | Check whether a number has opted out of SMS (never, in Floci) |
| `ListOriginationNumbers` | List the account's dedicated origination numbers (always empty) |
| `ListPhoneNumbersOptedOut` | List numbers opted out of SMS (always empty) |
| `OptInPhoneNumber` | Opt a number back in to SMS |
| `Subscribe` | Subscribe an endpoint (SQS, HTTP, Lambda, email) |
| `Unsubscribe` | Remove a subscription |
| `ListSubscriptions` | List all subscriptions |
| `ListSubscriptionsByTopic` | List subscriptions for a specific topic |
| `GetSubscriptionAttributes` | Get subscription settings |
| `SetSubscriptionAttributes` | Update subscription settings |
| `ConfirmSubscription` | Confirm a pending subscription |
| `Publish` | Publish a message to a topic |
| `PublishBatch` | Publish up to 10 messages in one call |
| `TagResource` | Tag a topic |
| `UntagResource` | Remove tags from a topic |
| `ListTagsForResource` | List tags on a topic |
| `CreatePlatformApplication` | Create a mobile push platform app (iOS or Android) |
| `DeletePlatformApplication` | Delete a platform app and its endpoints |
| `GetPlatformApplicationAttributes` | Read platform app attributes |
| `SetPlatformApplicationAttributes` | Update platform app attributes (e.g. `Enabled`) |
| `ListPlatformApplications` | List platform applications in the region |
| `CreatePlatformEndpoint` | Register a device token under a platform app |
| `DeleteEndpoint` | Delete a platform endpoint |
| `GetEndpointAttributes` | Read endpoint attributes |
| `SetEndpointAttributes` | Update endpoint attributes (e.g. `Enabled=false` to simulate token expiry) |
| `ListEndpointsByPlatformApplication` | List endpoints under a platform app |

SMS preferences are stored per account and region. `GetSMSAttributes` can select individual
names; omitting the list returns all configured preferences. In Floci, setting an empty value
clears that preference. SMS delivery
remains mocked, so these settings do not generate delivery
reports or CloudWatch delivery logs.

`AddPermission` and `RemovePermission` edit the topic's `Policy` attribute the way AWS does: the
label becomes the statement's `Sid` and each account becomes its `root` principal. A topic with no
policy set starts from the default one AWS gives a new topic, and `GetTopicAttributes` returns it.
A label the policy has is refused, unless the request asks for the statement it stands for: that one
is taken and changes nothing.
That policy is the one the
[SNS developer guide's `get-topic-attributes` example](https://docs.aws.amazon.com/sns/latest/dg/example_sns_GetTopicAttributes_section.html)
prints, its version, ids, principal and actions in its order, naming the topic as its `Resource` and
the account that owns it under `AWS:SourceOwner`. The example prints a 13-digit value there; the
[EventBridge](https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-troubleshooting.html) and
[Developer Tools console](https://docs.aws.amazon.com/dtconsole/latest/userguide/set-up-sns.html) guides
print the same statement with the topic owner's account under that key. `sns-default-topic-policy.json`
holds the policy, generated from those pages (`make sns-default-topic-policy-sync`).
A policy may only grant SNS's own actions: `AddPermission`, and a `Policy` set through
`SetTopicAttributes` or `CreateTopic`, answer `InvalidParameter` ("Policy statement action out of
service scope!") for an `sns:` action SNS does not have, such as `sns:PublishBatch`, which AWS
covers with `sns:Publish`. The actions are SNS's in the AWS Service Reference and `Receive`, which no
operation has and which AWS's emulator of SNS records a topic policy granting
(`sns-topic-policy-actions.json`, `tools/aws/fetch_sns_topic_policy_actions.py`). Action names in a
policy are matched ignoring case, and `AddPermission`'s as written. Wildcards, `NotAction` and other
services' actions are not checked.
A request naming another account's topic by its ARN acts on that topic, in the account that owns it:
`Publish`, `Subscribe`, `DeleteTopic`, `GetTopicAttributes`, `SetTopicAttributes`, `AddPermission`,
`RemovePermission`, `ListSubscriptionsByTopic` and `ListTagsForResource`, the actions the
[developer guide's table](https://docs.aws.amazon.com/sns/latest/dg/sns-access-policy-language-api-permissions-reference.html)
says a topic policy grants that Floci serves. `TagResource` and `UntagResource` change the topic their
ARN names too ("The ARN of the topic to which to add tags"); the table lists neither, so IAM still
checks them on the caller's topic of that name as well. Under IAM enforcement a request of one of the
table's actions is checked on that topic alone, never also on a topic of that name in the caller's
account, and a tag condition reads the owner's topic's tags: the generated request resources mark
each of those actions' topics as read in its own account (`inItsAccount`), from the same vendored
table.
Under IAM enforcement the topic policy decides what AWS services may publish to the topic, such as
[SES's event destinations and notifications](ses.md#iam-enforcement) and
[CloudWatch alarm actions](cloudwatch.md#sns-alarm-actions), and takes part in an IAM
caller's request the way any [resource-based policy](iam.md#resource-based-policies) does, over the
Query protocol and SNS's JSON protocol alike. A Query-protocol request that IAM enforcement refuses
answers `AuthorizationError` (HTTP 403), the error every SNS operation lists for a caller denied
access, which SDKs raise as `AuthorizationErrorException`.
A topic's policy keeps each role, user or role session its `Principal` element names by the
principal's unique ID, as [a queue's does](sqs.md#queue-policies-under-iam-enforcement):
`GetTopicAttributes` shows the ID once IAM holds the principal no more, a role or user made again
under the same name is neither granted nor denied by what the policy said of the one before, and a
policy set by an earlier Floci version names its principals by their ARNs until it is set again.

S3 object-event notifications require a topic policy allowing the S3 service principal
(`s3.amazonaws.com`) `sns:Publish` when IAM enforcement is enabled. The bucket ARN and the bucket owner supply
`aws:SourceArn` and `aws:SourceAccount`. A denied notification is logged without rejecting the object write.
PutBucketNotificationConfiguration refuses a topic whose policy does not grant this, with S3's `InvalidArgument`, unless the request sets `x-amz-skip-destination-validation`.

### The topic's KMS key

With IAM enforcement enabled, a publish to a topic encrypted with a customer managed KMS key also needs the
permissions the [developer guide](https://docs.aws.amazon.com/sns/latest/dg/sns-key-management.html) gives for it:
the publisher "must have the `kms:GenerateDataKey*` and `kms:Decrypt` permissions for the AWS KMS key". The topic's key
is its `KmsMasterKeyId` attribute: a key ID, an alias name or an ARN of a key or alias.

| Operation | KMS permissions | On the key |
|-----------|-----------------|------------|
| `Publish`, `PublishBatch` | `kms:GenerateDataKey`, `kms:Decrypt` | the topic's key |

- Each request is checked against the caller's policies and the key's, with `kms:ViaService` naming
  `sns.<Region>.amazonaws.com` and `aws:CalledVia` naming `sns.amazonaws.com`. A batch is checked once. The request
  carries the encryption context `aws:sns:topicArn`, the topic's ARN, so a `kms:EncryptionContext:aws:sns:topicArn`
  condition matches it. The AWS guides do not name the encryption context key SNS sends, so `aws:sns:topicArn` is
  Floci's choice and is not verified against AWS. The guide writes the action as `kms:GenerateDataKey*`; Floci checks
  `kms:GenerateDataKey`, the one request SNS makes.
- A refusal is answered as `KMSAccessDenied`, the code the Publish page gives, naming the action and the key. A key
  that KMS no longer uses, disabled or pending deletion, refuses a publish as `KMSDisabled` or `KMSInvalidState`, with
  IAM enforcement on or off. With IAM enforcement on, a key that KMS holds nothing under is refused as `KMSNotFound`;
  with it off, a topic named after a key that does not exist still works.
- Every publish is checked. The guide says SNS "reuses a data key for up to 5 minutes", but not that a request answered
  from a data key it holds skips the caller's permissions, so Floci does not keep one. A permission removed takes
  effect on the next publish.
- A request that names no caller is refused when the topic has a customer managed key and IAM enforcement is on.
- The AWS managed key `alias/aws/sns` needs no permission of a caller in the topic's account; an explicit Deny on the
  managed key still refuses the caller.
- A topic encrypted with a key of another account is checked on the key's policy as for any cross-account use of a
  key: the caller's policies and the key's policy both have to allow it.
- `Subscribe`, `Unsubscribe` and the other operations ask nothing of the key.

Services that publish to an encrypted topic for the account are checked on the key's policy naming the service, as the
guide's table of event sources asks (`kms:GenerateDataKey*`, `kms:Decrypt`); the service's request is decided by the
key policy alone, with the source ARN and account the service publishes for, except for EventBridge. A key that is
disabled or pending deletion refuses the service as it refuses any publish, with IAM enforcement on or off, so nothing
is published to the topic until the key is enabled again:

- S3 event notifications (`s3.amazonaws.com`): `PutBucketNotificationConfiguration` refuses a topic whose key policy
  does not allow S3, and an event is not delivered to one that stops allowing it.
- EventBridge rule targets: a target with no role is checked on the key policy naming `events.amazonaws.com`, and one
  with a role on the role's policies, as for the other permissions it needs. EventBridge's pages do not say which of
  the two AWS evaluates, so the role case is inferred. The key policy is decided with no `aws:SourceArn` or
  `aws:SourceAccount`, because the guide says those conditions are not supported on a key policy for EventBridge to an
  encrypted topic: a statement that allows EventBridge only under one of them does not match.
- CloudWatch alarm actions (`cloudwatch.amazonaws.com`), for the alarm's ARN and account. An alarm action the key
  policy does not allow is logged and not published.
- AWS Backup vault notifications (`backup.amazonaws.com`), for the vault's ARN and account. A notification the topic's
  policy or its key's does not allow is logged and not published (see [Backup](backup.md#not-yet-supported)).
- API Gateway integrations: checked as the role the integration's credentials name, or as the caller where they pass it
  through.
- Step Functions `Publish` tasks and EventBridge Scheduler's universal `sns:publish` target publish as the role the
  state machine or the schedule runs as, and are checked as that role. Their AWS pages say nothing about KMS, so this
  is inferred from the role making the publish.
- EventBridge Scheduler's SNS template target and EventBridge's newer bus subscribers (an SNS target with a delivery
  role) are checked as the schedule's or subscriber's role, with the same inference: a delivery the role may not make
  is refused with `AccessDeniedException` for Scheduler and recorded as `ACCESS_DENIED` for a bus subscriber.
- Amazon SES event destinations are checked by SES on the key's policy, as [SES](ses.md#iam-enforcement) describes.
- EventBridge Pipes: a pipe's topic target and its dead-letter topic are checked as the pipe's role. The Pipes pages
  give that role as the one the pipe makes its
  [enrichment and target calls](https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-pipes-event-target.html)
  as, and name no KMS action for a target or a dead-letter topic, so the check on the key is inferred from the role
  making the publish. A refused target delivery fails as any other failed delivery does, and a batch the dead-letter
  topic's key refuses is dropped.
- Lambda asynchronous invoke: a topic named as the on-success or on-failure destination, or as the function's
  dead-letter target, is checked as the function's execution role. The
  [Lambda guide](https://docs.aws.amazon.com/lambda/latest/dg/invocation-async-retain-records.html) gives
  `sns:Publish` on a destination as a permission of the execution role and says, of a dead-letter queue or topic
  encrypted with a customer managed key, that "both your function's execution role and the key's resource-based
  policy" need the relevant permissions. It names no KMS action for an on-success or on-failure destination, so the
  same check there is inferred. A record the role may not publish is logged and dropped.
- AWS IoT rule actions: an `sns` action, and an `sns` error action, is checked as the role its `roleArn` names. The
  IoT `sns` rule action page (`sns-rule-action.html`) says that for a topic encrypted with a customer managed key "the
  service must have permission to use the AWS KMS key on the caller's behalf" and points to this guide's key
  management section for the actions. It does not say whose permission that is, so taking it to be the action's role
  is inferred. An action the role may not make fails like any other failed action of the rule.
- CloudFormation [custom resources](cloudformation.md#permission-to-send-a-request) that name a topic as their service
  token: with IAM enforcement on, checked as the stack's service role or the caller of the stack operation, which the
  request is published as. That it needs the key is inferred from the principal making the publish.

Not checked, because the AWS pages do not say what the caller needs or Floci publishes without one: the on-failure
destination of a stream event source mapping (`StreamBatchFailures`),
Cognito's SMS and email delivery, CodePipeline and Amazon Redshift event notifications, account events, IAM delegation
notices, the other event sources of the guide's table (CodeCommit, DMS,
Directory Service, DynamoDB, Glacier, RDS, Snowball Edge, Systems Manager Incident Manager, AWS Config), and delivery
from a subscription to an encrypted queue, which is the queue's key (see [SQS](sqs.md)).

## Lambda delivery permissions

With IAM enforcement enabled, a Lambda subscription requires the target function's resource
policy to allow `sns.amazonaws.com` to perform `lambda:InvokeFunction`. The topic ARN and its
owning account supply `aws:SourceArn` and `aws:SourceAccount`. Permissions must cover the exact
subscription endpoint, including a version or alias qualifier. This applies to both same-account
and cross-account delivery, for Query and JSON publishes and batch publishes.

A refused delivery is logged and does not fail the publisher or stop other subscriptions.
With IAM enforcement disabled, delivery retains the default permissive behavior. This check
does not add Lambda delivery retries or dead-letter handling.

## SMS sandbox and opt-out

A new AWS account starts in the SMS sandbox, where it can only text verified numbers. Floci
delivers SMS to any number, so `GetSMSSandboxAccountStatus` reports `IsInSandbox: false`, which
is how it actually behaves. The sandbox number calls still work, per account and region, without
the limits AWS lifts once an account leaves the sandbox (ten verified numbers, and no deleting a
number until 24 hours after its last verification attempt). `CreateSMSSandboxPhoneNumber` texts a
six-digit code the way every SMS is sent here, so a test reads it back from the inspection
endpoint and passes it to `VerifySMSSandboxPhoneNumber`:

```bash
aws sns create-sms-sandbox-phone-number --phone-number +15555550100 --endpoint-url $AWS_ENDPOINT_URL
curl -s "$AWS_ENDPOINT_URL/_aws/sns?phone=%2B15555550100"   # {"messages":[{"Message":"Your verification code is 123456", ...}]}
aws sns verify-sms-sandbox-phone-number --phone-number +15555550100 --one-time-password 123456 \
  --endpoint-url $AWS_ENDPOINT_URL
```

The inspection endpoint lists messages oldest first, so the last one is the newest code.

A wrong code fails with `VerificationException` and the number stays `Pending`. AWS requires the
error's `Status` member but documents no values for it, so Floci picks one: the number's verification
status, `Pending`. `Pending` and `Verified` are the only statuses SNS publishes for a sandbox number,
and the developer guide reads a number left `Pending` as an unsuccessful verification.

AWS opts a number out when its owner replies STOP. Nothing reaches Floci that way, so no number is
ever opted out: `CheckIfPhoneNumberIsOptedOut` answers `false`, `ListPhoneNumbersOptedOut` is
empty, and `OptInPhoneNumber` only checks that the number is in E.164 format.

Origination numbers are bought or registered through services Floci does not have, so
`ListOriginationNumbers` checks its request and returns an empty list.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_SNS_ENABLED` | `true` | Enable or disable the service |
| `FLOCI_STORAGE_SERVICES_SNS_MODE` | *(global default)* | Storage mode override for SNS (`memory`, `persistent`, `hybrid`, `wal`) |
| `FLOCI_STORAGE_SERVICES_SNS_FLUSH_INTERVAL_MS` | `5000` | Flush interval for `hybrid`/`wal` storage modes (milliseconds) |

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

# Create a topic
TOPIC_ARN=$(aws sns create-topic --name notifications \
  --query TopicArn --output text \
  --endpoint-url $AWS_ENDPOINT_URL)

# Subscribe an SQS queue
QUEUE_ARN=$(aws sqs get-queue-attributes \
  --queue-url $AWS_ENDPOINT_URL/000000000000/orders \
  --attribute-names QueueArn \
  --query Attributes.QueueArn --output text \
  --endpoint-url $AWS_ENDPOINT_URL)

aws sns subscribe \
  --topic-arn $TOPIC_ARN \
  --protocol sqs \
  --notification-endpoint $QUEUE_ARN \
  --endpoint-url $AWS_ENDPOINT_URL

# Publish a message
aws sns publish \
  --topic-arn $TOPIC_ARN \
  --message '{"event":"user.registered"}' \
  --endpoint-url $AWS_ENDPOINT_URL

# Fan-out: publish and verify the SQS queue received the message
aws sqs receive-message \
  --queue-url $AWS_ENDPOINT_URL/000000000000/orders \
  --endpoint-url $AWS_ENDPOINT_URL
```

## SNS → SQS Fan-Out

Floci supports real SNS → SQS fan-out. When you publish to a topic, every SQS-subscribed queue receives the message.

Supported subscription protocols:
- `sqs`: delivers to a Floci SQS queue
- `lambda`: invokes a Floci Lambda function
- `firehose`: puts records to a Floci Firehose delivery stream; `Subscribe` requires a valid IAM
  `SubscriptionRoleArn` attribute, which is returned by `GetSubscriptionAttributes`
  With IAM enforcement on, SNS puts the records as that role, as the
  [developer guide](https://docs.aws.amazon.com/sns/latest/dg/prereqs-kinesis-data-firehose.html) says: a role of
  the subscriber's account that trusts `sns.amazonaws.com` and is allowed `firehose:PutRecord` on the stream.
  Where the stream is encrypted with a customer managed key, the role needs the permissions on
  [that key](firehose.md#kms-keys) too. A notification the role may not deliver goes to the subscription's
  dead-letter queue, or is dropped without one.
  The guide gives no source for the trust; Floci sends the topic's ARN as `aws:SourceArn` and its account as
  `aws:SourceAccount`, as it does for a queue's or function's policy
- `http` / `https`: posts to an HTTP endpoint
- `application`: fans out to a mobile push platform endpoint (see [Mobile push](#mobile-push-mock))

`Subscribe` and `SetSubscriptionAttributes` refuse a `FilterPolicy` that is not JSON or that names an
operator SNS does not have, with `InvalidParameter` and the reason and place AWS gives: an unknown match
type or numeric operator, a `numeric` comparison with something else than a number, `cidr` or an unknown name
inside `anything-but`, an `exists` that is not a boolean, a value that is neither an array nor an object, and
an `$or` with a single clause. SNS's limits on the size of a policy and its rules for the values of the other
operators are not checked. A policy that a subscription already has is not checked when it is sent again
unchanged or when the rollback of a stack gives it back.

For `FilterPolicyScope=MessageBody`, nested policy objects descend into JSON objects and arrays.
An object inside an array matches when one array element satisfies the complete nested policy.
As on AWS, a policy is matched on dot-joined paths, so a dot in a policy key names a nested path:
`{"store.city": ["seattle"]}` is the same rule as `{"store": {"city": ["seattle"]}}`. Keys under one
array still have to match within one element, however the policy spells them; a key inside an
`$or` clause can match a different element than the keys outside it. Floci also reads a dot in a
body key as a nested path, which follows the same dot-joined matching but was not measured against
SNS: `{"store.city": "seattle"}` matches the rule above, a `store` object's own `city` wins over it,
beside a `store` array it counts as one more element, and it never changes the value of `store`
itself.

An SQS subscription created by the queue owner is confirmed automatically, including when the
topic belongs to another account. A caller subscribing someone else's queue leaves the subscription
pending and sends a signed `SubscriptionConfirmation` message to that queue. The confirmation
bypasses notification filtering and raw delivery settings. Notifications wait until the recipient
calls `ConfirmSubscription` with the message's token. The token identifies the topic's account and
Region even when the call is unsigned; `AuthenticateOnUnsubscribe=true` requires credentials when
IAM enforcement is enabled. A subscription confirmed with it reports
`ConfirmationWasAuthenticated=true`, and an unsigned `Unsubscribe`, such as the `UnsubscribeURL` of a
delivered message, is refused with `AuthorizationError` for it, with IAM enforcement or without; a
signed one removes it. Other subscriptions are removed by either.

`Subscribe` returns `pending confirmation` for a pending subscription unless
`ReturnSubscriptionArn=true`, and `ListSubscriptions` and `ListSubscriptionsByTopic` show
`PendingConfirmation` in place of its ARN. HTTP, HTTPS and email endpoints have to confirm; a phone
number does not. A subscription that needed no confirmation reports
`ConfirmationWasAuthenticated=true`, since the request that made it was signed. `SubscriptionPrincipal` is the ARN
of the identity that sent the `Subscribe`, the one `GetCallerIdentity` answers; a subscription made by a stack, or
before Floci kept the identity, has none. Confirmation state, tokens and the principal cannot be changed through subscription
attributes, and `GetSubscriptionAttributes` never returns the token. A repeated `Subscribe` resends
the confirmation, allowing recovery after the recipient fixes its queue policy.

A confirmation token belongs to one subscription. As on AWS, `ConfirmSubscription` sent again with it returns the same
ARN, and the token confirms its own subscription when the request names another topic; in Floci that topic has to be of
the same account and Region. The first confirmation decides `AuthenticateOnUnsubscribe`, a later one changes nothing.
Once the subscription is removed the token is refused with `NotFound`, and a token SNS never sent with
`InvalidParameter`. AWS's tokens are valid for two days, Floci's do not expire.

As on AWS, `Subscribe` and `SetSubscriptionAttributes` refuse with `InvalidParameter` a protocol SNS does not
have, a queue subscription without an endpoint, a Lambda endpoint that is no ARN, a `RawMessageDelivery` other than
`true` or `false` or one that is `true` for a Lambda function, and a `FilterPolicy` that is not JSON or compares
with `numeric` something that is no number. A `Subscribe` without a protocol is a `ValidationError`. The protocol
may be written in any letter case and is kept, and compared with the condition key `sns:Protocol`, in lower case.
A subscription stored before with such a value keeps it, and a CloudFormation stack that goes back to its last
state puts it back.

`Unsubscribe` succeeds for a subscription that is gone and refuses one that waits for its confirmation. Deleting the topic removes it, and so does
the stack that made it.

A tag key has 1 to 128 characters and a value up to 256; `CreateTopic`, `TagResource` and `UntagResource` answer
`ValidationError` for another one.

With IAM enforcement enabled, both confirmation and notification delivery require the destination
queue's policy to allow `sqs:SendMessage` for the SNS service principal. The policy receives the
topic's ARN as `aws:SourceArn` and its owning account as `aws:SourceAccount`.

For SQS subscriptions, Floci retries a failed delivery up to three times total, with two immediate
retries. If all attempts fail and the subscription has a `RedrivePolicy` containing a valid
`deadLetterTargetArn` for an SQS queue, Floci sends the original notification to that queue. SNS
`Publish` still returns its message ID after downstream delivery fails. This is a bounded local
policy; it does not reproduce AWS delivery retry timing or scale.

Under [IAM enforcement](iam.md#iam-enforcement-mode) SNS delivers to a queue or a Lambda function only
when its resource policy lets SNS deliver the topic's notifications, as AWS requires of every subscribed
queue and function, one in the topic's own account included. The policy decides alone, as for any
[call a service makes on its own behalf](iam.md#resource-based-policies): a statement has to allow
`sqs:SendMessage` on the queue, or `lambda:InvokeFunction` on the function (the permission
`AddPermission --principal sns.amazonaws.com` adds), to `{"Service": "sns.amazonaws.com"}` or `"*"`, and its
conditions see the topic's ARN as `aws:SourceArn` and its account as `aws:SourceAccount`. A queue without a
policy, a function without a permission, one whose statements name another topic as `aws:SourceArn` or
grant only an account, and one a matching `Deny` covers, receive nothing (measured, us-east-1, 2026-12-20).
A refused notification is not retried, since nothing changes until the policy does. It goes to the
subscription's `RedrivePolicy` dead-letter queue when that queue's policy admits SNS the same way, as the
SNS envelope for a function's subscription, and is dropped otherwise; a dead-letter queue is checked so
whatever the subscription's protocol. With enforcement off every queue and function receives its
notifications.

## HTTP and HTTPS delivery retries

Floci retries an `http`/`https` notification the way AWS does: a `5xx` or `429` answer, or an
endpoint that cannot be reached (connection refused, timeout), is retried by the subscription's
effective delivery policy, and any other answer, such as `400` or `404`, is a permanent failure
that is not retried. Retries are scheduled, so a slow or failing endpoint never holds up `Publish`
or other subscribers.

The policy is the subscription's `DeliveryPolicy` `healthyRetryPolicy`, unless the topic's
`DeliveryPolicy` sets `http.disableSubscriptionOverrides`, then the topic's
`http.defaultHealthyRetryPolicy`, then the AWS default advertised in `EffectiveDeliveryPolicy`:
3 retries, 20 seconds apart. Floci honors `numRetries`, the no-delay (`numNoDelayRetries`),
pre-backoff (`numMinDelayRetries`), backoff and post-backoff (`numMaxDelayRetries`) phases,
`minDelayTarget`, `maxDelayTarget` and `backoffFunction`. AWS publishes the shape of each backoff
function but not its formula, so the backoff delays between the two targets are close to AWS's,
not identical, and Floci adds no jitter. Throttle and request policies are not applied.

When a notification fails permanently or runs out of retries and the subscription has a
`RedrivePolicy` naming an SQS queue, Floci sends the notification body to that queue, as AWS does.
Otherwise it is dropped with a warning in the log. The `SubscriptionConfirmation` is posted once.

Pending retries are held in memory and, as on AWS, bounded only per message by the delivery policy.
Deleting the subscription or its topic cancels its pending retries, and a state reset
(`POST /_floci/state/reset`) or shutdown cancels them all.

```bash
aws sns set-subscription-attributes --subscription-arn "$SUB_ARN" \
  --attribute-name DeliveryPolicy \
  --attribute-value '{"healthyRetryPolicy":{"numRetries":5,"numNoDelayRetries":1,"minDelayTarget":1,"maxDelayTarget":10,"backoffFunction":"exponential"}}' \
  --endpoint-url http://localhost:4566
```

## HTTP and HTTPS endpoint addresses

Floci posts the `SubscriptionConfirmation` and every notification to a subscribed `http`/`https`
endpoint itself, so it screens where that request may go.

`Subscribe` resolves the endpoint's host and refuses it with `InvalidParameter` when it resolves to
a link-local or cloud instance-metadata address (`169.254.0.0/16`, `fe80::/10`, `fd00:ec2::254`).
This is the check that judges a hostname. Loopback and private addresses stay allowed, since
delivering to a neighbouring container is the normal case here. An endpoint whose host does not
resolve yet is accepted, as it is on AWS.

Delivery screens only an endpoint that names an address outright, an IPv4 or bracketed IPv6
literal, which covers a subscription stored before `Subscribe` began refusing them. **It does not
resolve a hostname again**, so a hostname that passed `Subscribe` and later resolves to a metadata
address is not screened at delivery: Floci's HTTP client resolves the name itself when it connects
and cannot be given the result of an earlier check, so a lookup there could not decide where the
request goes. Treat the `Subscribe` check as the boundary, not the delivery one.

## Message signatures

Floci signs deliveries the way AWS does, so a consumer can keep its standard SNS signature check
switched on locally. Signed messages are HTTP/HTTPS notifications and `SubscriptionConfirmation`
messages, Lambda records, and the JSON envelope SQS subscriptions receive without
`RawMessageDelivery`.

- `Signature` is the base64 RSA signature of the canonical string AWS documents: `Name\nValue\n`
  for `Message`, `MessageId`, `Subject` (only when present), `Timestamp`, `TopicArn` and `Type` on a
  notification, and `Message`, `MessageId`, `SubscribeURL`, `Timestamp`, `Token`, `TopicArn` and
  `Type` on a confirmation.
- `SignatureVersion` follows the topic attribute of the same name, which `AWS::SNS::Topic` sets too:
  `1` (default) is SHA1withRSA, `2` is SHA256withRSA. Any other value is refused with
  `InvalidParameter`, and so is a `TracingConfig` other than `PassThrough` or `Active`.
- `SigningCertURL` (`SigningCertUrl` in Lambda records) points at a self-signed RSA 2048
  certificate Floci serves itself:
  `{base-url}/_aws/sns/SimpleNotificationService-<fingerprint>.pem`.

The key is kept in SNS storage, so persistent storage keeps the same certificate across restarts
and memory storage generates a new one per process. A state reset discards the key and the next
delivery generates a new one. The fingerprint in the file name changes with
the key, so a consumer that caches certificates by URL never verifies against a stale one. A
consumer that also requires the certificate host to be an AWS SNS domain must relax that check
locally.

## Message size

`MaximumMessageSize` is the per-topic limit, in bytes, on a published payload. It accepts `1024`
to `1048576` (1 MiB) and defaults to `262144` (256 KiB). AWS raised the maximum in September 2026
but left the default alone, so a topic that never sets the attribute behaves exactly as it did
before. `GetTopicAttributes` omits the attribute until it is set rather than reporting the
default.

```bash
aws sns set-topic-attributes --topic-arn $TOPIC_ARN \
  --attribute-name MaximumMessageSize --attribute-value 1048576 \
  --endpoint-url $AWS_ENDPOINT_URL
```

The limit counts the message body plus, per message attribute, its name, data type and value.
`Subject` is not counted. `PublishBatch` counts the sum of all its entries against the same
limit and fails the whole call rather than individual entries.

A topic above `262144` is restricted: at most 100 subscriptions, every one of them `sqs`,
`firehose` or `lambda`. Floci enforces the protocol rule on `Subscribe` and `SetTopicAttributes`
alike, and the subscription count on `SetTopicAttributes` only — matching AWS, which lets an
already-raised topic drift past 100 and catches it the next time the attribute is set. Pending
confirmations count towards both.

| Action | Condition | Error code | HTTP |
|---|---|---|---|
| `CreateTopic`, `SetTopicAttributes` | `MaximumMessageSize` not an integer between 1024 and 1048576 | `InvalidParameter` | 400 |
| `SetTopicAttributes` | Raised above 262144 with a subscription that is not `sqs`, `firehose` or `lambda` | `InvalidParameter` | 400 |
| `SetTopicAttributes` | Raised above 262144 with more than 100 subscriptions | `InvalidParameter` | 400 |
| `Subscribe` | Unsupported protocol on a topic above 262144 | `InvalidParameter` | 400 |
| `Publish` | Payload exceeds the topic's `MaximumMessageSize` | `InvalidParameter` | 400 |
| `PublishBatch` | Entries sum to more than the topic's `MaximumMessageSize` | `BatchRequestTooLong` | 400 |

CloudFormation carries the setting through: `AWS::SNS::Topic` forwards `MaximumMessageSize`, and
an update that drops the property returns the topic to the default.

A raised topic fanning out to SQS needs headroom. The notification envelope wraps the body in a
few hundred bytes of JSON, so a publish at 1 MiB no longer fits a queue at the SQS maximum and is
dropped on delivery — silently, as any delivery failure is. Keep the topic below the queue's own
`MaximumMessageSize`, or subscribe with `RawMessageDelivery=true` so the body is forwarded
unwrapped.

## FIFO topics

A topic whose name ends in `.fifo` is a FIFO topic. `Publish` and `PublishBatch` require a
`MessageGroupId`, and a message is deduplicated against its `MessageDeduplicationId` for five
minutes. Set `ContentBasedDeduplication` on the topic to derive that id from the message body.
`PublishBatch` refuses the whole request for a bad message attribute. For another error in an entry, such as a
bad `Subject`, it refuses the whole request on a FIFO topic and only that entry on a standard topic.

A FIFO topic can deliver to both FIFO and standard SQS queues. SNS passes the deduplication ID to a FIFO queue.
For a standard queue, SNS omits it from both raw and wrapped deliveries. A standard subscription dead-letter
queue also receives the message without a `MessageDeduplicationId`. Topic deduplication still applies.

`Publish` and `PublishBatch` answer a `SequenceNumber` for each message of a FIFO topic, 20 digits that rise with every
message, and its notification carries the number too. A raw delivery is the message alone, so it has none. The messages
of a standard topic have no number.

`CreateTopic` needs `FifoTopic=true` for a name ending in `.fifo`, and refuses it for any other name. A name and
`FifoTopic` that do not match fail with `InvalidParameter` (`Invalid parameter: Topic Name`), also when a topic of
that name exists. A `FifoTopic` other than `true` or `false` fails with `InvalidParameter` (`Invalid parameter:
Attributes Reason: FifoTopic: Invalid value [yes]. Must be true or false.`). An `AWS::SNS::Topic` whose `TopicName`
and `FifoTopic` do not match fails its stack the same way. Earlier Floci versions made a FIFO topic from the name
alone. Those topics keep working, and a stack that has one still updates in place, also when its template
gains `FifoTopic: true`. Any other change of `FifoTopic` replaces the topic, which needs another `TopicName`: under the
same one the update fails with `Topic creation failed because the topic already exists`.

`SetTopicAttributes` cannot change a topic's type. On a FIFO topic, any `FifoTopic` value other than
`true` fails with `InvalidParameter` (`Invalid parameter: FifoTopic: Modifying topic type is not
supported`), and `FifoTopic=true` is accepted. On a standard topic, `FifoTopic` fails with
`InvalidParameter` (`Invalid parameter: AttributeName`) whatever its value. Earlier Floci versions
stored the value: a `.fifo` topic saved with `FifoTopic=false` reports `false` and takes a publish
without a `MessageGroupId` until you set `FifoTopic=true` on it. A standard topic saved with
`FifoTopic=true` keeps demanding a `MessageGroupId`; delete it and create it again without `FifoTopic`.

The `FifoThroughputScope` attribute decides how wide that deduplication reaches:

| Value | Deduplication scope |
|---|---|
| `Topic` (default) | Across the whole topic: the same `MessageDeduplicationId` is a duplicate no matter which message group it arrives under |
| `MessageGroup` | Within a single message group: the same `MessageDeduplicationId` under two different `MessageGroupId`s is two distinct messages |

`MessageGroup` is what a fan-out that reuses one deduplication id per group needs, for example
publishing the same event to a topic once per tenant with the tenant as the message group.

```bash
aws sns create-topic --name events.fifo \
  --attributes FifoTopic=true,FifoThroughputScope=MessageGroup \
  --endpoint-url $AWS_ENDPOINT_URL
```

When the topic forwards to an SQS FIFO queue, set the matching queue attributes
(`DeduplicationScope=messageGroup` and `FifoThroughputLimit=perMessageGroupId`), otherwise the
queue deduplicates topic-wide on the way in.

CloudFormation carries both settings through: `AWS::SNS::Topic` forwards `FifoThroughputScope` and
`ContentBasedDeduplication`, and a FIFO topic left unnamed gets a generated name ending in `.fifo`.

### Message archive and replay

A FIFO topic with an `ArchivePolicy` keeps the messages published to it, and a subscription with a `ReplayPolicy`
gets them again, as the developer guide's
[message archiving and replay](https://docs.aws.amazon.com/sns/latest/dg/fifo-message-archiving-replay.html) describes.

```bash
aws sns create-topic --name events.fifo \
  --attributes '{"FifoTopic":"true","ArchivePolicy":"{\"MessageRetentionPeriod\":\"30\"}"}' \
  --endpoint-url $AWS_ENDPOINT_URL

aws sns subscribe --topic-arn $TOPIC_ARN --protocol sqs --notification-endpoint $NEW_QUEUE_ARN \
  --attributes '{"ReplayPolicy":"{\"PointType\":\"Timestamp\",\"StartingPoint\":\"2026-01-01T00:00:00.000Z\"}"}' \
  --endpoint-url $AWS_ENDPOINT_URL
```

- `MessageRetentionPeriod` is a number of days from 1 to 365. A message is dropped from the archive once it is older,
  and with a shorter period from the next publish on. `GetTopicAttributes` returns `BeginningArchiveTime`, the
  earliest time a replay can start at.
- An archive policy of `{}` ends the archive and deletes its messages. `DeleteTopic` refuses a topic whose archive
  policy is active with `InvalidState`, also when a stack deletes the topic.
- `Subscribe` and `SetSubscriptionAttributes` take a `ReplayPolicy` with the `PointType` `Timestamp`, a
  `StartingPoint` and an optional `EndingPoint`. The archived messages published from the start up to the end are
  delivered at once, in the order they were published and through the subscription's filter policy, before any message
  published later. A subscription waiting for confirmation gets them when it is confirmed.
- `Subscribe` refuses a `ReplayPolicy` on a topic without an active archive policy with `InvalidParameter`.
  `SetSubscriptionAttributes` stores it, and nothing is replayed.
- After a replay with an `EndingPoint` the subscription is paused: it gets no message published at that time or later
  until its replay policy is changed, or removed with `{}`.
- A replayed message keeps its `MessageId`, `SequenceNumber`, `Timestamp` and deduplication ID, and its notification has
  `"Replayed": true`. A raw delivery is not marked. An SQS FIFO queue drops one it got in the last five minutes.
- `GetSubscriptionAttributes` returns `ReplayStatus`: `Completed`, `Failed`, or `Pending` before the confirmation.
  Floci replays within the request, so it never returns `In progress`.
- A message is replayed under the KMS key its topic had when it was published. The key has to be enabled, and with IAM
  enforcement its policy has to allow `sns.amazonaws.com` `kms:GenerateDataKey` and `kms:Decrypt`; otherwise
  nothing is replayed and the status is `Failed`. The AWS managed key only has to be enabled.

## CloudFormation topic and subscription properties

`AWS::SNS::Topic` writes these properties onto the topic, on create and on update:

| Property | What Floci does |
|---|---|
| `Tags` | Tags the topic. An update untags a key the template dropped, and a template with no `Tags` leaves the topic untagged. A rolled-back update puts the earlier tags back |
| `TracingConfig`, `SignatureVersion` | Set as the topic attributes of the same name. Dropping one removes the attribute, which is the default (`PassThrough`, signature version `1`) |
| `ArchivePolicy` | Set as the topic attribute of the same name, serialized as JSON, when the template adds or changes it. Dropping it, or setting an empty one, removes the attribute and the archived messages. That and a shorter `MessageRetentionPeriod` come after the topic's other changes, so an update that a tag or an inline subscription fails keeps the messages. A rolled-back update puts the earlier policy back, but not messages that were removed. A topic with an active policy is not deleted (see Message archive and replay) |
| `DeliveryStatusLogging` | Each entry's `SuccessFeedbackRoleArn`, `SuccessFeedbackSampleRate` and `FailureFeedbackRoleArn` become the topic attributes named for its protocol (`SQSSuccessFeedbackRoleArn` for `sqs`, `HTTPSuccessFeedbackRoleArn` for `http/s`, and so on for `lambda`, `firehose` and `application`). A protocol the template stops listing has its attributes removed. A `Protocol` that is not one of those five is refused |

`AWS::SNS::Subscription` writes `DeliveryPolicy` as the subscription attribute of that name, serialized
as JSON, and an update that drops it clears it. It does the same with `ReplayPolicy`, which an update sets only when
the template changes it, as setting it starts a replay. `SignatureVersion` picks the signature version of the
notifications the topic delivers (see Message signatures). Floci stores `TracingConfig` and the feedback
attributes and returns them from `GetTopicAttributes`, but does not trace or write delivery status logs
because of them.

Two `AWS::SNS::Subscription` resources of a stack with the same topic, protocol and endpoint are one
subscription, and both return its ARN. It is removed with the last of them, so a resource that only gets
another logical ID keeps its subscription.

`DataProtectionPolicy` on the topic is accepted by CloudFormation and not applied: Floci has no message data
protection, which Amazon SNS
[no longer offers to new customers](https://docs.aws.amazon.com/sns/latest/dg/sns-message-data-protection-policies.html).

## Control Tower managed topic

AWS Control Tower creates the regional
`aws-controltower-AggregateSecurityNotifications` topic before Landing Zone
Accelerator deploys its audit notification forwarder. Floci lazily materializes that
exact same-account managed topic when `Subscribe` first references it, matching the
Control Tower prerequisite without weakening normal SNS validation. Subscribing to
any other missing topic still returns `NotFound`.

## Mobile push (mock)

Floci mocks SNS mobile push for iOS and Android. No real APNS or FCM connection is
made — every push is captured in memory so tests can assert what would have been sent.

**Supported platforms:** `APNS`, `APNS_SANDBOX`, `GCM`, `FCM`. Any other platform
value returns `InvalidParameter`.

### End-to-end flow

```bash
APP_ARN=$(aws sns create-platform-application \
  --name ios-app --platform APNS \
  --attributes PlatformCredential=fake-cert \
  --endpoint-url http://localhost:4566 --query PlatformApplicationArn --output text)

ENDPOINT_ARN=$(aws sns create-platform-endpoint \
  --platform-application-arn $APP_ARN \
  --token ios-device-token-abc \
  --endpoint-url http://localhost:4566 --query EndpointArn --output text)

# Plain string payload
aws sns publish --target-arn $ENDPOINT_ARN --message '{"aps":{"alert":"hi"}}' \
  --endpoint-url http://localhost:4566

# Platform-specific payloads with MessageStructure=json
aws sns publish --target-arn $ENDPOINT_ARN --message-structure json \
  --message '{"default":"fallback","APNS":"{\"aps\":{\"alert\":\"ios\"}}","GCM":"{\"notification\":{\"body\":\"android\"}}"}' \
  --endpoint-url http://localhost:4566
```

When `MessageStructure="json"`, Floci picks the key matching the endpoint's platform
(`APNS`, `APNS_SANDBOX`, `GCM`, or `FCM`), falling back to `default`. The envelope
must be a JSON object and must include `default` — otherwise `InvalidParameter`.

### Broadcast to devices via a topic

Subscribe platform endpoints to a topic with `Protocol="application"`, then publish to
the topic to fan out to every subscribed device — each endpoint is captured exactly as
if you had published to it directly (same platform-payload resolution, same `Enabled`
gating). A disabled endpoint in the fan-out is skipped; the rest still receive the push.

```bash
aws sns subscribe --topic-arn $TOPIC_ARN \
  --protocol application --notification-endpoint $ENDPOINT_ARN \
  --endpoint-url http://localhost:4566

aws sns publish --topic-arn $TOPIC_ARN --message-structure json \
  --message '{"default":"market open","GCM":"{\"notification\":{\"body\":\"market alert\"}}"}' \
  --endpoint-url http://localhost:4566
```

Broadcast pushes surface in the same retrospection API, keyed by `EndpointArn`.

### Per-protocol payloads on topic publish

`MessageStructure="json"` resolves per subscriber, not just for mobile endpoints. Each
subscription receives the value under its own protocol key — `sqs`, `lambda`, `http`,
`https`, `email`, `email-json`, `sms`, or the push platform (`APNS`, `GCM`, …) for
`application` — falling back to `default` when that key is absent.

```bash
aws sns publish --topic-arn $TOPIC_ARN --message-structure json \
  --message '{"default":"hello","sqs":"hi sqs","GCM":"{\"notification\":{\"body\":\"hi device\"}}"}' \
  --endpoint-url http://localhost:4566
```

The SQS subscriber receives `hi sqs`, the platform endpoint receives the `GCM` payload,
and every other subscriber receives `hello`. As with any topic publish, the envelope must
be a JSON object carrying `default`, validated before fan-out begins.

### Inspecting captured pushes

```bash
# All captured pushes (newest first), or filtered by endpoint
curl http://localhost:4566/_aws/sns/push-notifications
curl "http://localhost:4566/_aws/sns/push-notifications?EndpointArn=$ENDPOINT_ARN"

# Reset between tests
curl -X DELETE http://localhost:4566/_aws/sns/push-notifications
```

### Simulating expired tokens

Two ways to make `Publish` fail with `EndpointDisabledException`:

1. **Explicit** — call `SetEndpointAttributes` with `Enabled=false`. Matches the
   real AWS flow after an async APNS/FCM failure.
2. **Sentinel** — create an endpoint whose token contains `EXPIRED`
   (case-insensitive). Floci marks it `Enabled=false` on creation, so the first
   publish fails. Lets you exercise the unhappy path with a single API call.

### Error codes

| Action | Condition | Error code | HTTP |
|---|---|---|---|
| `CreatePlatformApplication` | Missing `Name` | `InvalidParameter` | 400 |
| `CreatePlatformApplication` | Unsupported `Platform` (e.g. `WNS`, `ADM`) | `InvalidParameter` | 400 |
| `CreatePlatformEndpoint` | Missing `Token` | `InvalidParameter` | 400 |
| `CreatePlatformEndpoint` | Unknown `PlatformApplicationArn` | `NotFound` | 404 |
| `CreatePlatformEndpoint` | Same `Token`, different `CustomUserData` or attrs | `InvalidParameter` | 400 |
| `CreatePlatformEndpoint` | Platform app disabled | `PlatformApplicationDisabledException` | 400 |
| `Publish` | Unknown endpoint ARN | `NotFound` | 404 |
| `Publish` | `TargetArn` is a platform application ARN | `InvalidParameter` | 400 |
| `Publish` | Endpoint `Enabled=false` | `EndpointDisabledException` | 400 |
| `Publish` | Platform application `Enabled=false` | `PlatformApplicationDisabledException` | 400 |
| `Publish` | `MessageStructure=json` missing `default` key | `InvalidParameter` | 400 |
| `Publish` | `MessageStructure=json` message is not valid JSON | `InvalidParameter` | 400 |
| `GetPlatformApplicationAttributes` | Unknown ARN | `NotFound` | 404 |
| `GetEndpointAttributes` | Unknown ARN | `NotFound` | 404 |
| `SetEndpointAttributes` | Unknown ARN | `NotFound` | 404 |

`DeletePlatformApplication` and `DeleteEndpoint` are idempotent — they succeed
silently if the resource does not exist, matching real SNS behavior.
