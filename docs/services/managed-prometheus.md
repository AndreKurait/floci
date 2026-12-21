# Amazon Managed Service for Prometheus (AMP)

**Protocol:** REST JSON
**Endpoint:** `http://localhost:4566`

Floci implements the AMP **workspace**, **rule groups namespace**, **alert manager definition**,
**workspace configuration**, **logging configuration**, **query logging configuration** and
**resource policy** operations, the surface Terraform's and Pulumi's `aws_prometheus_workspace`
(its `logging_configuration` block included), `aws_prometheus_rule_group_namespace`,
`aws_prometheus_alert_manager_definition`, `aws_prometheus_workspace_configuration`,
`aws_prometheus_query_logging_configuration` and `aws_prometheus_resource_policy` resources use,
plus tagging through the shared `/tags/{resourceArn}` dispatcher. Scrapers and anomaly detectors
are not implemented.

A workspace's **Prometheus-compatible APIs** (remote write, queries, series, labels, metadata,
rules, alerts and the Alertmanager v2 API) are served by a real
[Cortex](https://cortexmetrics.io/) container, the open-source project AWS describes AMP as
powered by, and Cortex also runs what the workspace holds: its rules are evaluated, its alerts are
addressed to Floci's SNS (not delivered yet, see the emulation notes), and its configuration and
AMP's quotas are its limits. See
[Prometheus-compatible APIs](#prometheus-compatible-apis) and
[Workspace contents on Cortex](#workspace-contents-on-cortex).

## Emulation notes

- A workspace is **ACTIVE from birth**. Real AMP answers the create `202` with status
  `CREATING`; Floci provisions nothing, so `DescribeWorkspace` reports `ACTIVE` immediately and
  the Terraform provider's create waiter (`CREATING` → `ACTIVE`) completes on its first poll.
- `DeleteWorkspace` removes the workspace immediately; a subsequent `DescribeWorkspace` returns
  `ResourceNotFoundException` (404), which the provider's delete waiter treats as gone.
- `prometheusEndpoint` names a host Floci serves, `http://aps-workspaces.<region>.localhost.floci.io:4566/workspaces/<id>/`
  by default, so a client that sends a SigV4 request signed for `aps` to it reaches the
  workspace's Prometheus-compatible APIs. `FLOCI_HOSTNAME` replaces `localhost.floci.io`, and the
  scheme and port follow `FLOCI_BASE_URL`. `FLOCI_SERVICES_APS_ENDPOINT_STRATEGY=aws` reports
  AWS's form (`https://aps-workspaces.<region>.<dns-suffix>/workspaces/<id>/`) instead. The value
  is fixed when the workspace is created.
- The `alias` parameter of `ListWorkspaces` is a **prefix** filter, matching the provider's
  `alias_prefix` data-source argument.
- `CreateWorkspace` deduplicates requests with the same case-sensitive `clientToken` in
  the calling account and region. Tokens accept 1–64 printable ASCII characters excluding
  spaces. A retry returns the original response; changing the alias, tags or KMS key with
  the same token returns `ConflictException` (409). Receipts use the configured storage
  mode and are committed atomically with the workspace in the same store. They remain
  until that state is cleared, including after workspace deletion; token
  expiry is not emulated. Requests without a token create independently.
- `kmsKeyArn` is stored and echoed back but no encryption is performed.
- A rule groups namespace is **ACTIVE from birth** for the same reason, so the provider's
  create (`CREATING` → `ACTIVE`) and update (`UPDATING` → `ACTIVE`) waiters complete on their
  first poll.
- The `data` blob is returned byte for byte as it was sent. Cortex checks the rules it contains
  before Floci stores it; see [Workspace contents on Cortex](#workspace-contents-on-cortex).
- Rule groups namespaces, the alert manager definition and the workspace configuration live
  inside their workspace: `DeleteWorkspace` deletes them, and every operation on them in an
  unknown workspace returns `ResourceNotFoundException` (404).
- Creating a namespace whose name already exists in the workspace returns `ConflictException`
  (409). `PutRuleGroupsNamespace` requires an existing namespace and returns
  `ResourceNotFoundException` (404) otherwise.
- The `name` parameter of `ListRuleGroupsNamespaces` is a **prefix** filter, like `alias` on
  `ListWorkspaces`.
- Namespace names are validated against AMP's documented constraints (1 to 128 characters
  matching `.*[0-9A-Za-z][-.0-9A-Z_a-z]*.*`). Floci additionally rejects `/`, because the
  namespace is addressed as a single path segment.
- `clientToken` on `CreateRuleGroupsNamespace` is accepted and ignored: namespace creates
  are not deduplicated.
- The shared tags dispatcher rejects an ARN whose service, region or account does not match the
  request with `ValidationException` (400), rather than resolving it against the request's own
  region.

## Prometheus-compatible APIs

AWS documents these APIs in the AMP user guide rather than in the service's API model. Floci reads
the list from `src/main/resources/aws/aps-prometheus-apis.json`, which
`tools/aws/regen_aps_prometheus_apis.py` generates from the guide's
[Prometheus-compatible APIs](https://docs.aws.amazon.com/prometheus/latest/userguide/AMP-APIReference-Prometheus-Compatible-Apis.html)
page and the page of each API it lists (`make aps-prometheus-apis-sync`).

| API | Method and path |
|---|---|
| `RemoteWrite` | `POST /workspaces/{workspaceId}/api/v1/remote_write` |
| `QueryMetrics` | `GET`, `POST /workspaces/{workspaceId}/api/v1/query` and `/api/v1/query_range` |
| `GetSeries` | `GET`, `POST /workspaces/{workspaceId}/api/v1/series` |
| `GetLabels` | `GET`, `POST /workspaces/{workspaceId}/api/v1/labels`; `GET /workspaces/{workspaceId}/api/v1/label/{label-name}/values` |
| `GetMetricMetadata` | `GET /workspaces/{workspaceId}/api/v1/metadata` |
| `ListRules` | `GET /workspaces/{workspaceId}/api/v1/rules` |
| `ListAlerts` | `GET /workspaces/{workspaceId}/api/v1/alerts` |
| `CreateAlertManagerAlerts` | `POST /workspaces/{workspaceId}/alertmanager/api/v2/alerts` |
| `ListAlertManagerAlerts` | `GET /workspaces/{workspaceId}/alertmanager/api/v2/alerts` |
| `ListAlertManagerAlertGroups` | `GET /workspaces/{workspaceId}/alertmanager/api/v2/alerts/groups` |
| `ListAlertManagerReceivers` | `GET /workspaces/{workspaceId}/alertmanager/api/v2/receivers` |
| `GetAlertManagerStatus` | `GET /workspaces/{workspaceId}/alertmanager/api/v2/status` |
| `ListAlertManagerSilences` | `GET /workspaces/{workspaceId}/alertmanager/api/v2/silences` |
| `PutAlertManagerSilences` | `POST /workspaces/{workspaceId}/alertmanager/api/v2/silences` |
| `GetAlertManagerSilence` | `GET /workspaces/{workspaceId}/alertmanager/api/v2/silence/{silenceID}` |
| `DeleteAlertManagerSilence` | `DELETE /workspaces/{workspaceId}/alertmanager/api/v2/silence/{silenceID}` |

- A request reaches these APIs when it is **signed for `aps`** (the SigV4 credential scope's
  service). Prometheus's `remote_write` with `sigv4`, Grafana's SigV4 data source, `awscurl
  --service aps` and the AWS SDKs' signers all do. A request that is not signed for `aps` is
  routed as before, to S3 for example.
- The workspace must exist in the caller's account and region; otherwise the answer is
  `ResourceNotFoundException` (404), as for the control plane. A method the API does not list for
  the path is answered with `405 Method Not Allowed` and an `Allow` header. Only the paths above
  reach Cortex: the Cortex container Floci starts is on AMP's own
  [backend network](../configuration/docker.md#backend-networks), which only it and Floci are on, so
  no workload reaches it past them.
- Each workspace is its own Cortex tenant, `<accountId>_<workspaceId>`, so workspaces never see
  each other's series. Floci sets the tenant on every request and drops any `X-Scope-OrgID` the
  client sent, along with its credentials.
- Cortex's answers, their status codes and bodies included, are passed through unchanged. If
  Cortex cannot be started or reached, the answer is `InternalServerException` (500).
- `ListRules` and `ListAlerts` answer from the workspace's rule groups namespaces as Cortex
  evaluates them. The Alertmanager APIs answer as Cortex does for a tenant without an alert
  manager definition, `404` with `the Alertmanager is not configured`, until the workspace has
  one.

### The Cortex container

The first request to a workspace's Prometheus-compatible APIs, or the first rule groups namespace
or alert manager definition written, starts one shared
`quay.io/cortexproject/cortex` container in single-process mode, which every workspace uses.
Cortex trusts the tenant header it is sent, so it joins AMP's own
[backend network](../configuration/docker.md#backend-networks), which only it and Floci are on, and
publishes its port on the host's loopback interface only when Floci runs natively; clients reach it
through Floci. Floci running natively with its Docker
daemon reached over SSH cannot reach that remote loopback, so it starts no container there and
answers `InternalServerException`: set `FLOCI_SERVICES_APS_CORTEX_URL` to a Cortex it can reach.
The container keeps no volume, so
samples, like a managed Reposilite's packages for CodeArtifact, last until Floci stops or its
state is reset, whatever the storage mode. Workspaces themselves still follow the storage mode.
With TLS on, creating a workspace adds its Region's endpoint host to Floci's certificate, so a
client that verifies TLS accepts the `https` endpoint it was given.

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_APS_CORTEX_IMAGE` | `quay.io/cortexproject/cortex:v1.22.0` | Cortex image the managed container runs |
| `FLOCI_SERVICES_APS_CORTEX_URL` | _(none)_ | URL of a Cortex to use instead, run with `-auth.enabled=true`. Floci then manages no container |
| `FLOCI_SERVICES_APS_ENDPOINT_STRATEGY` | `floci` | Shape of `prometheusEndpoint`: `floci` or `aws` (see above) |

## Workspace contents on Cortex

Each workspace's rule groups namespaces, alert manager definition and configuration are handed to
Cortex for the workspace's tenant, so they run as they do on AMP.

- **Rules are checked when they are written.** A namespace's rules file is handed to Cortex's
  ruler one rule group at a time, before Floci stores it. A file that is not a mapping of `groups`
  to a list is refused with `ValidationException` (400) `Malformed rule group namespace.`, the
  message AMP gives it, and a group name given twice with Prometheus's own message. A group Cortex
  refuses (an invalid rule name, an expression it cannot parse, a group without rules) is refused
  with `ValidationException` carrying Cortex's reason, or `Malformed rule group namespace.` when
  Cortex gives none, and nothing is stored: the groups Cortex took before the refusal are put back
  as they were. `PutRuleGroupsNamespace` also removes from Cortex the groups the new file no
  longer has. The rules are evaluated on Cortex's own schedule: a group's `interval`, or a minute
  by default, looking `ruleQueryOffsetInSeconds` into the past.
- **Alerts are published to Floci's SNS.** AMP's rules for an alert manager definition are
  checked first: SNS (`sns_configs`) is the only receiver, a receiver may not set `api_url` or
  `http_config`, and `sigv4` must give a `region`; anything else is `ValidationException`. As AMP
  sets `api_url` itself, Floci sets it to Floci's own endpoint, and signs the publish with a key
  of the workspace's own. With IAM enforcement on, that key publishes as AMP does, as its service
  principal (see [IAM](#iam)). With enforcement off, it is the workspace's account, whatever topic a
  receiver names: a topic in another account is published to as that account's SNS lets the
  workspace's account, and with `FLOCI_AUTH_VALIDATE_SIGNATURES=true` the publish is refused as
  signed by an unknown key. Cortex then checks the definition as Alertmanager does and refuses it
  with its reason as `ValidationException`. `DescribeAlertManagerDefinition` returns the
  definition as it was sent, never the key.
  **A definition is refused unless Cortex reads it exactly as Floci does and its receivers can only
  publish to Amazon SNS**, with enforcement on or off (`ValidationException`):
  the file and its `alertmanager_config` must each be one YAML mapping Floci can read, and a file it
  cannot read is refused, not passed to Cortex; no tags (such as `!!binary`), merge keys (`<<`),
  keys that are not text, or a member given twice; the definition has `alertmanager_config` and
  `template_files` only, the templates named as files are, without a path; `alertmanager_config`
  has `global`, `route`, `receivers`, `inhibit_rules`, `mute_time_intervals`, `time_intervals` and
  `templates` only; `templates` names members of `template_files` only; `global` sets only
  `resolve_timeout`; a receiver has its `name` and `sns_configs` only, and no member anywhere
  names another integration's configurations (a member ending in `_configs`); an SNS
  configuration sets only `topic_arn`, `target_arn` or `phone_number`, `sigv4` with its `region`,
  `subject`, `message`, `attributes` and `send_resolved`; and no transport setting stands at any
  depth: `http_config`, `proxy_url`, `proxy_from_environment`, `proxy_connect_header`, `no_proxy`,
  `tls_config`, `oauth2`.
  The managed Cortex container is on AMP's own
  [backend network](../configuration/docker.md#backend-networks). Natively, it gets Floci's DNS
  server and publishes to Floci as every container Floci launches reaches it. With Floci in a
  container, it gets no resolver of Floci's and publishes to Floci at Floci's own address on that
  network, which Floci's API answers on only when it listens on every address, as Floci's images
  do; on host networking, where Floci does not join the network, it publishes as natively. When
  Floci joins the network but listens on one address only, Cortex's start fails with an error
  naming `FLOCI_SERVICES_APS_CORTEX_URL`. The definition is written for Cortex once Cortex is
  ready, so it names the address of the Cortex it is handed to.
  Cortex's ruler sends a firing alert to its Alertmanager when it starts firing and again at most
  once a minute, its default, so an alert that fired before Cortex loaded the definition arrives
  up to a minute later.
- **The workspace configuration is the tenant's limits.** `DescribeWorkspaceConfiguration`
  reports AMP's defaults until they are set: a retention period of 150 days, an out-of-order time
  window of 60 seconds, a rule query offset of 60 seconds and no label set limits.
  `UpdateWorkspaceConfiguration` sets the members it is given and keeps the others; it needs at
  least one. A retention period outside 1 to 1095 days, a rule query offset above 86400 seconds or
  an invalid label set (a label name not matching `[a-zA-Z_][a-zA-Z0-9_]*`, a value that is not
  ASCII or is only whitespace, a `__name__` that is not a metric name, a label set given twice) is
  `ValidationException`; an out-of-order window above 600 seconds or more than 100 label sets is
  `ServiceQuotaExceededException` (402) naming the quota's code. Cortex applies the configuration
  through its runtime configuration file, which Floci rewrites in the managed container as it
  changes; a Cortex given by `FLOCI_SERVICES_APS_CORTEX_URL` keeps its own.
- **AMP's quotas are every tenant's limits.** Floci reads AMP's quotas from
  `src/main/resources/aws/aps-quotas.json`, which `tools/aws/regen_aps_quotas.py` generates from
  the user guide's [service quotas](https://docs.aws.amazon.com/prometheus/latest/userguide/AMP_quotas.html)
  page (`make aps-quotas-sync`), and starts Cortex with them at their defaults: active series,
  ingestion rate and burst, labels per series and label size, metadata, native histograms, HA
  tracker clusters, request size, query samples, series, bytes and time range, and the
  Alertmanager's definition size, templates, aggregation groups, alerts and silences. Samples
  older than an hour are refused, as the page says. A workspace may hold at most 2000 rules
  (`ServiceQuotaExceededException`, `L-3D15CDB4`), and a namespace's file at most 1,000,000 bytes.
  AMP counts its query limits per 24 hours of a range query, Cortex per query, so a range query
  is held to the limit of one instant query. The API rates, the out-of-order ingestion rate, the
  minimum rule evaluation interval, the inhibition rules and routing tree nodes of a definition,
  and the workspaces per Region are not applied.
- **Without Docker, contents are kept.** If no Cortex can be started, a namespace or definition
  is stored without being checked, as Floci did before Cortex ran them, and reported `ACTIVE`.
  Whenever a Cortex starts, its first use hands it every account's namespaces, definitions and
  configurations; one Cortex refuses is then reported `CREATION_FAILED`, or `UPDATE_FAILED` once
  it has been replaced, with Cortex's reason as its `statusReason`, and Cortex runs none of it, not
  even the version it held before.
- **A Cortex failure leaves nothing half done.** When Cortex fails a write part way (an error
  other than its refusal, or no answer), the answer is `InternalServerException` and nothing is
  stored: the rule groups Cortex took of the new file are given back as they were, and a
  workspace configuration Cortex could not be given is not kept. What Cortex could not be given
  back is settled the next time Cortex is used, before it serves a request: it is handed what is
  stored, and what is stored nowhere is deleted from it. A Cortex that replaces one that stopped is
  handed everything before it serves a request too. A namespace or alert manager definition
  deleted while the Cortex running it cannot be reached is deleted from it then as well. Until
  Cortex has settled it all, a request to a workspace's Prometheus-compatible APIs is answered
  `InternalServerException`.
- **Deleting a workspace deletes its tenant.** `DeleteWorkspace` has a running Cortex delete the
  tenant's rule groups, Alertmanager configuration and state, and its samples. AMP deletes a
  workspace's data in the background, so what Cortex fails to delete is logged, not answered, and
  its rule groups and alert manager definition are deleted the next time Cortex is used.
- `clientToken` on the alert manager definition and workspace configuration operations is
  accepted and ignored, as on `CreateRuleGroupsNamespace`.

## Logging and resource policy

A workspace's logging configuration sends its rules' and alerts' warnings and errors to a
CloudWatch Logs log group, its query logging configuration the queries that process more samples
than a threshold, and its resource policy is kept for the accounts and services it names.

- **Requests are checked against the API model.** Floci reads every AMP operation's constraints
  from `src/main/resources/aws/amp-request-shapes.json`, which `tools/aws/regen_amp_shapes.py`
  generates from botocore's model (`make aws-data-sync`), and checks these operations' requests
  against it: a `logGroupArn` must name the group's streams (`arn:aws:logs:<region>:<account>:log-group:<name>:*`),
  a query logging configuration has exactly one destination, and its `qspThreshold` is at least 0.
  A request that breaks one is `ValidationException` (400) with the `reason`
  `FIELD_VALIDATION_FAILED`.
- **The log group must exist first**, as AWS requires. A configuration naming a log group the
  calling account has, in the ARN's Region, is `ACTIVE`. Otherwise it is stored
  `CREATION_FAILED`, or `UPDATE_FAILED` after an update, with the `statusReason`
  `Destination log group <name> does not exist.`, which the provider's waiters report; a log group
  of another account counts as missing. A configuration sends events only while it is `ACTIVE`.
- A workspace has at most one configuration of each kind. AWS documents no answer to a second
  create, and the model gives `CreateLoggingConfiguration` no `ConflictException`, so Floci answers
  `ValidationException`; a retry with the `clientToken` of the request that created the
  configuration answers its status instead. Describing, updating or deleting a configuration the
  workspace does not have is `ResourceNotFoundException` (404). A retry of an update or a delete,
  with its `clientToken`, answers what that request did and changes nothing, however late it
  comes, so it never undoes a later update or deletes a configuration made since; the same token
  with another request is `ConflictException` (409). The tokens are kept until the workspace is
  deleted. `DeleteWorkspace` deletes both configurations, and the resource policy.
- **Events come from Cortex's own log.** Floci runs the managed Cortex with JSON logs and its
  query statistics on, reads the container's log, and sends each workspace's lines in the shapes
  the user guide shows:
    - a rule that fails to evaluate is a `ruler` event, `Evaluating rule failed, name=<rule>,
      group=<group>, namespace=<namespace>, err=<error>` at level `ERROR`, with the rule, group and
      namespace;
    - the warnings and errors of the Alertmanager's dispatcher, such as a failed or retried
      notification, are `alertmanager` events, the message followed by Cortex's error, at level
      `WARN` or `ERROR`;
    - a query through `QueryMetrics` that processed more samples than `qspThreshold` is a
      `query-frontend` event with `query`, `queryType` (`range` or `instant`), a range query's
      `start`, `end` and `step` in milliseconds, `samples`, `userAgent`, and the `dashboardUid` and
      `panelId` Grafana sends in its `X-Dashboard-Uid` and `X-Panel-Id` headers. `samples` is the
      count Cortex's query frontend scanned, Prometheus's `totalQueryableSamples`;
    - a rule's query over the threshold is a `ruler` event with `query`, `name`, `kind`, `group`,
      `namespace` and `samples`, the samples Cortex's ruler fetched, the only count it logs.

  AWS does not document the log streams AMP writes to, so the streams are Floci's own: the
  workspace ID for logging events, and `<workspaceId>/queries` for queries. A Cortex given by
  `FLOCI_SERVICES_APS_CORTEX_URL` is not Floci's to read, so it sends no events.
- **With IAM enforcement on, changing a configuration needs the CloudWatch Logs delivery action too.** AWS
  sends a workspace's logs as a CloudWatch Logs delivery, and its guide lists the delivery permissions to hold
  "before calling `create-logging-configuration`". So `CreateLoggingConfiguration` and
  `CreateQueryLoggingConfiguration` also need `logs:CreateLogDelivery`, the two updates
  `logs:UpdateLogDelivery` and the two deletes `logs:DeleteLogDelivery`, each on `*`, the resource the Service
  Authorization Reference gives them. A caller without it is refused with `AccessDeniedException` (403) before
  anything is stored. Not checked: `logs:PutResourcePolicy`, `logs:DescribeResourcePolicies` and
  `logs:DescribeLogGroups`, which AWS needs to write the log group's delivery policy, a policy Floci does not
  model, so a log group takes a workspace's events whatever its resource policy says; and `logs:GetLogDelivery`
  and `logs:ListLogDeliveries`. A describe needs no delivery action.
- **A line of Cortex's log is sent only as the one workspace it names.** A line that names no tenant, names two,
  repeats a key or is longer than 64 KiB is dropped unread, and an event carries the fields above and no other
  field of the line.
- **The resource policy is stored as given.** `PutResourcePolicy` stores the document as
  given under a new `revisionId` and reports it `ACTIVE`. A document that is not a JSON object is
  `ValidationException`: the model has no failed policy status to settle it to. A `revisionId`
  other than the current one, or `NO_POLICY` when the workspace already has a policy, is
  `ConflictException` (409), as is `DeleteResourcePolicy` with a stale one; without a `revisionId`
  the policy is replaced whatever its revision. A retry of a put, with its `clientToken`, answers
  the revision that put made, even after a later put, and the token reused with another document
  is `ConflictException`; a retried delete answers `202` again and deletes nothing put since. With
  IAM enforcement on, it shares the workspace's Prometheus-compatible APIs (see [IAM](#iam)).

### IAM

With `FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED=true`, each Prometheus-compatible API is authorized
as its own action, the API's name in the `aps` namespace (`aps:RemoteWrite`, `aps:QueryMetrics`,
`aps:GetLabels` and the rest), on the ARN of the workspace its path names,
`arn:aws:aps:<region>:<account>:workspace/<workspaceId>`, as the Service Authorization Reference
gives them. Floci authorizes each API on the routes of the same table it serves them from, so a
request is authorized as the API it reaches.

- A permission on the workspace's control plane, `aps:DescribeWorkspace` for example, grants none
  of the APIs, and an explicit `Deny` of one refuses it whatever else allows it. An
  `aws:ResourceTag/<key>` condition reads the workspace's tags.
- A path beneath a workspace that no API is served on is not routed to the APIs, with enforcement
  on or off: it reaches whatever else takes the path, S3 for example. One sent to the APIs with a
  method its API does not take, or straight to their internal prefix, is refused, never authorized
  as `DescribeWorkspace` or `DeleteWorkspace`: with `AccessDeniedException` (403), or with
  `MethodNotAllowedException` (405) for a method the control plane gives no operation beneath a
  workspace's path, `POST` among them.
- The account-root credentials are authorized as for any other action: no identity policy limits
  them, and the service control policies of their account's organization do.
- A workspace's resource policy (`PutResourcePolicy`) shares its Prometheus-compatible APIs, those
  above, and those alone, as AMP's does: "Only Prometheus-compatible APIs can be used for workspace
  sharing. You can add non-Prometheus-compatible APIs to the policy, but they will be ignored." A
  caller of another account reaches one of the APIs of a workspace when its own policies allow the
  API and the workspace's policy grants it to the caller, and then reaches that workspace's tenant
  alone; an explicit `Deny` in either refuses it, one conditioned on `aws:ResourceTag/<key>`
  reading the workspace's own tags. The workspace is named by its id alone, as on
  AMP: a request for one of the APIs naming a workspace its own account does not hold is decided
  on the ARN of the one account of the request's Region that does, in which the policy is read.
  The control plane is never shared: `DescribeWorkspace` and every other control-plane call naming
  another account's workspace is decided and answered in the caller's own account, which holds
  no such workspace (`ResourceNotFoundException`, 404). Within the workspace's own account the
  policy is read as any resource policy is: its `Deny` refuses a caller its identity policies
  allow, and its `Allow` of a principal of that account lets that principal in.
- A request for another account's workspace that the policies do not allow is refused with
  `AccessDeniedException` (403) naming the workspace's ARN, as AMP refuses it, while an id no
  account holds is `ResourceNotFoundException` (404), so the answer tells a caller that a workspace
  of that id exists elsewhere. Workspace ids are random, so they are not guessed. With IAM
  enforcement off nothing is shared: a request naming another account's workspace is answered
  `ResourceNotFoundException` (404).
- The tenant a request reaches is the workspace's its path names, the one it was authorized on.
- The data plane starts the Cortex container on the first request IAM allows.
- Enforcement covers requests made through Floci only. Cortex trusts the tenant header it is sent, so a process on
  the Docker host itself can still reach Cortex directly, at its loopback publish when Floci runs natively or at its
  address on AMP's backend network, and name any tenant. No workload container and no remote client reaches it.
  Such a process can also read a workspace's alert publishing key from Cortex's configuration store; with it, it can
  publish only to topics whose access policy allows `aps.amazonaws.com` for that workspace.

A request reaches the APIs only when it is signed for `aps`, with enforcement on or off; one naming
no credential is not routed to the data plane.

The control plane's operations are checked as any other service's. `CreateRuleGroupsNamespace`,
`PutRuleGroupsNamespace`, `CreateAlertManagerDefinition` and `PutAlertManagerDefinition` start the
Cortex container when none is running, with enforcement on or off. It is on AMP's backend network,
which only it and Floci are on, so the data plane's checks are not reached around it.

With enforcement on, a workspace's **alerts are published as AMP's service principal**,
`aps.amazonaws.com`, as AMP publishes them. The topic's access policy has to allow it `sns:Publish`
for the workspace, as the policy in the AMP user guide's "Give Amazon Managed Service for
Prometheus permission to send alert messages to your Amazon SNS topic" does, with `aws:SourceArn`
the workspace's ARN and `aws:SourceAccount` its account:

```json
{
  "Effect": "Allow",
  "Principal": {"Service": "aps.amazonaws.com"},
  "Action": ["sns:Publish", "sns:GetTopicAttributes"],
  "Resource": "arn:aws:sns:<region>:<account>:<topic>",
  "Condition": {
    "ArnEquals": {"aws:SourceArn": "arn:aws:aps:<region>:<account>:workspace/<workspaceId>"},
    "StringEquals": {"AWS:SourceAccount": "<account>"}
  }
}
```

- That policy alone decides each publish, a topic in another account by its own. No identity
  policy or service control policy applies, as none does to a service principal. A publish the
  policy does not allow is refused, and Alertmanager reports the notification failed.
- Cortex's Alertmanager signs the publishes with a key Floci mints for the workspace alone. The key
  can publish to a topic and do nothing else: a publish to a phone number or a platform endpoint,
  which no access policy decides, is refused. It is no IAM identity: no other API takes it, and IAM
  lists it nowhere.
- A new key is minted each time the definition is handed to Cortex, and the one it replaces is
  retired once Cortex holds the new one. A definition's key is retired when the definition or its
  workspace is deleted, and every key when the Cortex container that held them is gone or replaced.
  Keys are kept in memory only, and Cortex is handed every definition again, with new keys, the next
  time it is used after a restart.
- Neither `DescribeAlertManagerDefinition` nor the data plane's `GetAlertManagerStatus` returns the
  key's secret, and Cortex's reason for refusing a definition is answered with it masked, as is any
  event Floci ships from Cortex's log to the workspace's log group.
- Not changed yet: an SSE-KMS topic's key policy is not checked for `aps.amazonaws.com`, as Floci's
  SNS does not encrypt messages.

## Supported Operations

| Operation | Method and path | Description |
|---|---|---|
| `CreateWorkspace` | `POST /workspaces` | Creates a workspace (`202`); returns `workspaceId`, `arn`, `status`, `tags` |
| `DescribeWorkspace` | `GET /workspaces/{workspaceId}` | Returns the workspace description including `prometheusEndpoint` |
| `ListWorkspaces` | `GET /workspaces` | Lists workspaces; `alias` prefix filter, `maxResults`/`nextToken` pagination |
| `UpdateWorkspaceAlias` | `POST /workspaces/{workspaceId}/alias` | Updates the alias (`204`) |
| `DeleteWorkspace` | `DELETE /workspaces/{workspaceId}` | Deletes the workspace with its namespaces, alert manager definition, configuration, logging configurations and resource policy, and its Cortex tenant (`202`) |
| `CreateRuleGroupsNamespace` | `POST /workspaces/{workspaceId}/rulegroupsnamespaces` | Creates a namespace (`202`); returns `name`, `arn`, `status`, `tags` |
| `DescribeRuleGroupsNamespace` | `GET /workspaces/{workspaceId}/rulegroupsnamespaces/{name}` | Returns the namespace description including `data` |
| `ListRuleGroupsNamespaces` | `GET /workspaces/{workspaceId}/rulegroupsnamespaces` | Lists namespaces; `name` prefix filter, `maxResults`/`nextToken` pagination |
| `PutRuleGroupsNamespace` | `PUT /workspaces/{workspaceId}/rulegroupsnamespaces/{name}` | Replaces the namespace `data` (`202`) |
| `DeleteRuleGroupsNamespace` | `DELETE /workspaces/{workspaceId}/rulegroupsnamespaces/{name}` | Deletes the namespace (`202`) |
| `CreateAlertManagerDefinition` | `POST /workspaces/{workspaceId}/alertmanager/definition` | Creates the alert manager definition (`202`); returns `status` |
| `DescribeAlertManagerDefinition` | `GET /workspaces/{workspaceId}/alertmanager/definition` | Returns the definition with its `data`, `status`, `createdAt` and `modifiedAt` |
| `PutAlertManagerDefinition` | `PUT /workspaces/{workspaceId}/alertmanager/definition` | Replaces the definition (`202`) |
| `DeleteAlertManagerDefinition` | `DELETE /workspaces/{workspaceId}/alertmanager/definition` | Deletes the definition (`202`) |
| `DescribeWorkspaceConfiguration` | `GET /workspaces/{workspaceId}/configuration` | Returns the retention period, out-of-order window, rule query offset and label set limits |
| `UpdateWorkspaceConfiguration` | `PATCH /workspaces/{workspaceId}/configuration` | Sets the members given (`202`) |
| `CreateLoggingConfiguration` | `POST /workspaces/{workspaceId}/logging` | Sends the workspace's rule and alert warnings and errors to a log group (`202`); returns `status` |
| `DescribeLoggingConfiguration` | `GET /workspaces/{workspaceId}/logging` | Returns the configuration's `logGroupArn`, `status`, `workspace`, `createdAt` and `modifiedAt` |
| `UpdateLoggingConfiguration` | `PUT /workspaces/{workspaceId}/logging` | Sends them to another log group (`202`); returns `status` |
| `DeleteLoggingConfiguration` | `DELETE /workspaces/{workspaceId}/logging` | Deletes the configuration (`202`) |
| `CreateQueryLoggingConfiguration` | `POST /workspaces/{workspaceId}/logging/query` | Sends the workspace's queries over a samples threshold to a log group (`202`); returns `status` |
| `DescribeQueryLoggingConfiguration` | `GET /workspaces/{workspaceId}/logging/query` | Returns the configuration's `destinations`, `status`, `workspace`, `createdAt` and `modifiedAt` |
| `UpdateQueryLoggingConfiguration` | `PUT /workspaces/{workspaceId}/logging/query` | Replaces the destination (`202`); returns `status` |
| `DeleteQueryLoggingConfiguration` | `DELETE /workspaces/{workspaceId}/logging/query` | Deletes the configuration (`202`) |
| `PutResourcePolicy` | `PUT /workspaces/{workspaceId}/policy` | Stores the workspace's resource policy under a new revision (`202`); returns `policyStatus` and `revisionId` |
| `DescribeResourcePolicy` | `GET /workspaces/{workspaceId}/policy` | Returns the `policyDocument`, `policyStatus` and `revisionId` |
| `DeleteResourcePolicy` | `DELETE /workspaces/{workspaceId}/policy` | Deletes the resource policy (`202`) |
| `ListTagsForResource` | `GET /tags/{resourceArn}` | Lists workspace or namespace tags (shared tags dispatcher) |
| `TagResource` | `POST /tags/{resourceArn}` | Adds or overwrites workspace or namespace tags (`200`) |
| `UntagResource` | `DELETE /tags/{resourceArn}?tagKeys=...` | Removes workspace or namespace tags (`200`) |
