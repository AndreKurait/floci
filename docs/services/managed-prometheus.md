# Amazon Managed Service for Prometheus (AMP)

**Protocol:** REST JSON
**Endpoint:** `http://localhost:4566`

Floci implements the AMP **workspace**, **rule groups namespace**, **alert manager definition**,
**workspace configuration**, **logging configuration**, **query logging configuration**,
**resource policy**, **scraper** and **anomaly detector** operations, the surface Terraform's and Pulumi's
`aws_prometheus_workspace` (its `logging_configuration` block included),
`aws_prometheus_rule_group_namespace`, `aws_prometheus_alert_manager_definition`,
`aws_prometheus_workspace_configuration`, `aws_prometheus_query_logging_configuration`,
`aws_prometheus_resource_policy` and `aws_prometheus_scraper` resources and the
`aws_prometheus_default_scraper_configuration` data source use, plus tagging through the shared
`/tags/{resourceArn}` dispatcher.

A workspace's **Prometheus-compatible APIs** (remote write, queries, series, labels, metadata,
rules, alerts and the Alertmanager v2 API) are served by a real
[Cortex](https://cortexmetrics.io/) container, the open-source project AWS describes AMP as
powered by, and Cortex also runs what the workspace holds: its rules are evaluated, its alerts are
addressed to Floci's SNS (not delivered yet, see the emulation notes), and its configuration and
AMP's quotas are its limits. See
[Prometheus-compatible APIs](#prometheus-compatible-apis) and
[Workspace contents on Cortex](#workspace-contents-on-cortex).

A **scraper** runs a real collector: a Prometheus agent container inside its EKS cluster's VPC
that discovers and scrapes the cluster and writes what it collects to the workspace through the
same remote write endpoint a client uses, or an OpenTelemetry collector that writes it to a
CloudWatch dataset. See [Scrapers](#scrapers).

An **anomaly detector** scores a query with the Random Cut Forest algorithm, run by a sidecar
container on AWS's open-source library, and writes its scores and bands back to the workspace. See
[Anomaly detectors](#anomaly-detectors).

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
- `kmsKeyArn` names a customer managed key AWS KMS has to hold as an enabled symmetric encryption
  key, else `CreateWorkspace` answers `ValidationException` with AWS KMS's message. AMP's grant
  on the key is created, as the [IAM](#iam) section describes; the workspace's data is not
  encrypted with the key. While AWS KMS refuses a data key on the key, as for one disabled or
  scheduled for deletion, or the key's policy denies AMP the requests it makes as itself, as the
  [IAM](#iam) section describes, the guide says "the workspace data is no longer accessible. New data
  being sent to the workspace will not be accessible and may be permanently lost": a remote write
  is answered `200` and dropped, and a query, series, labels or metadata read, as an anomaly
  detector preview, finds no samples. Once the key is usable again the samples stored before are
  read again, as the guide says restoring AMP's access to the key does. A revoked grant "can't be
  recreated, and the data in the workspace is lost permanently": once a grant AMP made is no
  longer on the key, or the key is deleted, the workspace's samples are deleted in Cortex, and it
  stays as with a key AMP cannot use. A workspace stored before Floci kept its grants goes by the
  key alone.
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
- A retry of `CreateRuleGroupsNamespace`, `PutRuleGroupsNamespace`, `DeleteRuleGroupsNamespace`,
  the alert manager definition's create, put and delete, `UpdateWorkspaceAlias`,
  `UpdateWorkspaceConfiguration` or `DeleteWorkspace`, with its `clientToken`, answers what that
  request answered and changes nothing, however late it comes, so it never undoes a later request.
  A retry of `DeleteWorkspace` answers `202` though the workspace is gone. AMP documents the token
  as ensuring the request's idempotency, not what the same token with another request answers;
  Floci answers `ConflictException` (409), as for its other AMP tokens. The receipts are kept until
  their workspace is deleted, those of `DeleteWorkspace` until the state is cleared. A receipt is
  kept, pending, before its request runs. A namespace, a definition, the alias and the configuration
  keep the token of the create, put or update that last wrote them, and a write, or a namespace's
  tag change, first completes the pending receipt of the request whose change it replaces or
  removes. Under `persistent` or `wal` storage, which write each change in turn, a retry after a
  stop between a change and its receipt answers what its request did if the resource still keeps its
  token, and runs it again if not, as it never ran; a delete's retry answers once its resource is
  gone or made again. So a retry neither repeats a change nor undoes a later request.
- The shared tags dispatcher rejects an ARN whose service, region or account does not match the
  request with `ValidationException` (400), rather than resolving it against the request's own
  region.
- Every `ValidationException` carries the `reason` the model requires: `FIELD_VALIDATION_FAILED`
  for a member that fails a constraint, with that member in `fieldList`, named by its path from the
  request's root (`scrapeConfiguration.configurationBlob`, `limitsPerLabelSet.labelSet`); `OTHER`
  for a rule of the whole request, such as an `UpdateWorkspaceConfiguration` that sets nothing. The
  API reference lists the reasons and the field list, not which reason each refusal gets.

## Prometheus-compatible APIs

AWS documents these APIs in the AMP user guide rather than in the service's API model. Floci reads
the list from `src/main/resources/aws/aps-prometheus-apis.json`, which
`tools/aws/regen_aps_prometheus_apis.py` generates from the guide's table of contents: every page
that gives an API's HTTP verbs, the sixteen the
[Prometheus-compatible APIs](https://docs.aws.amazon.com/prometheus/latest/userguide/AMP-APIReference-Prometheus-Compatible-Apis.html)
page lists and PreviewAnomalyDetector, which the guide documents with anomaly detection
(`make aps-prometheus-apis-sync`).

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
| `PreviewAnomalyDetector` | `GET`, `POST /workspaces/{workspaceId}/anomalydetectors/preview` |

- A request reaches these APIs when it is **signed for `aps`** (the SigV4 credential scope's
  service). Prometheus's `remote_write` with `sigv4`, Grafana's SigV4 data source, `awscurl
  --service aps` and the AWS SDKs' signers all do. A request that is not signed for `aps` is
  routed as before, to S3 for example.
- The workspace must exist in the caller's account and region; otherwise the answer is
  `ResourceNotFoundException` (404), as for the control plane. A method the API does not list for
  the path is answered with `405 Method Not Allowed` and an `Allow` header. Only the paths above
  reach Cortex: the Cortex container Floci starts is on AMP's own
  [backend network](../configuration/docker.md#backend-networks), which only it and Floci are on, so
  no workload reaches it past them. Floci answers `PreviewAnomalyDetector` itself
  (see [Anomaly detectors](#anomaly-detectors)).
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
In the `persistent`, `hybrid` and `wal` storage modes, AMP's own (`FLOCI_STORAGE_SERVICES_APS_MODE`)
or the global one, Cortex keeps everything it holds, samples, rule groups and Alertmanager
configurations and state, on the `floci-aws-aps-cortex-data` volume, or under `aps/cortex` in the
host persistent path when that is an absolute path, so it survives a restart as the workspaces do.
The stored Alertmanager configurations keep each workspace's SNS publish key, the one Floci minted
when it last handed Cortex the definition, across a restart. Floci keeps its keys in memory only,
so after a restart that key verifies nowhere; it stays on disk until Cortex is handed the
definition again with a new one. A host directory gives whoever can read it every tenant's series,
rule groups and Alertmanager configurations, and with them those keys.
The container and the volume are labelled with the
[Floci that made them](../configuration/docker.md#changing-the-api-port), and another Floci's are never
mounted, stopped or removed. While another Floci's have the names, the requests that need Cortex answer
`InternalServerException`, so give each Floci that uses AMP on one Docker daemon a
`FLOCI_DOCKER_RESOURCE_NAMESPACE` of its own. A volume an earlier version made without that label is still used.
A reset removes the volume with every workspace; a host directory is left in place. What is
deleted while Cortex is not running, a workspace deleted after a restart above all, is deleted from
Cortex, samples included, the next time it is used, as AMP deletes a workspace's data in the
background. In `memory` mode the container keeps no volume, so samples, like a managed
Reposilite's packages for CodeArtifact, last until Floci stops or its state is reset.
With TLS on, creating a workspace adds its Region's endpoint host to Floci's certificate, so a
client that verifies TLS accepts the `https` endpoint it was given.

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_APS_CORTEX_IMAGE` | `quay.io/cortexproject/cortex:v1.22.0@sha256:29627bff114372a26b5c867887d4568a0d04adb976a9babe601e3d4c4b62c961` | Cortex image the managed container runs |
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
  server and, on Linux, the `host.docker.internal` mapping to the Docker host, and publishes to
  Floci as every container Floci launches reaches it, through `host.docker.internal` when Floci's
  DNS server has no listener for containers. With Floci in a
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
  Alertmanager's definition size, templates, aggregation groups, alerts and silences. The request
  size, 1 MB "for ingestion or query", holds a remote write, which Cortex refuses with `400` and
  `received message larger than max`, and the form body of a query API's request, which it
  refuses with `413` and `http: request body too large`; AWS documents no answer of its own for
  either. Samples older than an hour are refused, as the page says. Floci applies the quotas Cortex has no limit
  for as it takes the request, each a `ServiceQuotaExceededException` (402) naming its code: an
  account has at most 25 workspaces in a Region (`L-8873DB23`; the refusal names no resource, as
  nothing documents one for a count of workspaces), a workspace holds at most 2000 rules
  (`L-3D15CDB4`), a rule group is evaluated at most every 30 seconds (`L-8DEDEE8E`; an interval of
  0 is the default one), and a definition holds at most 100 inhibition rules (`L-46D5E194`) and
  100 routing tree nodes, the top route among them (`L-E3E60B3E`). A setting a YAML merge key
  (`<<`) gives a rule group is counted as Cortex reads it; a definition with one is refused. A
  definition or a rule group stored before these quotas is kept, is handed to Cortex as it is, and
  is put back as it was by a stack update that rolls back. A namespace's file is at most 1,000,000
  bytes. AMP counts its query limits per 24 hours of a range query, Cortex per query, so a range
  query is held to the limit of one instant query. The API rates and the out-of-order ingestion
  rate are not applied.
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
  its rule groups and alert manager definition are deleted the next time Cortex is used. A Cortex
  given by `FLOCI_SERVICES_APS_CORTEX_URL` outlives a Floci in `memory` mode: of a workspace that a
  seed file gave (`storage.memory.load-on-start`) only the rule groups are deleted from it. A Floci
  started on the state directory again has the workspace with its samples, and hands Cortex the rule
  groups again.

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

## CloudWatch metrics

Once a minute Floci sends to `AWS/Prometheus` the metrics of the AMP user guide's
[CloudWatch metrics page](https://docs.aws.amazon.com/prometheus/latest/userguide/AMP-CW-usage-metrics.html)
that Cortex counts, read from Cortex's own metrics, each in the unit the page gives and with the
dimensions CloudWatch's
[OTel enrichment page](https://docs.aws.amazon.com/AmazonCloudWatch/latest/monitoring/CloudWatch-OTelEnrichment-SupportedMetrics.html)
names. The anomaly detectors' are in [Anomaly detectors](#anomaly-detectors).

- **Rule groups.** `RuleEvaluations`, `RuleEvaluationFailures`, `RuleGroupIterationsMissed` and
  `RuleGroupLastEvaluationDuration` of each rule group Cortex runs, with `RuleGroup`, written
  `<namespace>;<group>` as the page's note gives it, and `Workspace`.
- **Alert manager.** `AlertManagerAlertsReceived`, the valid alerts the Alertmanager took,
  `AlertManagerNotificationsFailed`, and `AlertManagerNotificationsThrottled`, the notifications
  its rate limits held back, each summed over the receivers' integrations, with `Workspace`.
- **Discarded samples.** `DiscardedSamples`, with `Reason` and `Workspace`, and
  `DiscardedSamplesPerLabelSet`, with `LabelSet` too. Cortex names the reasons as the page lists
  them.
- **Label sets.** For each label set of the workspace configuration's `limitsPerLabelSet`,
  `ActiveSeriesPerLabelSet`, `ActiveSeriesLimitPerLabelSet` and `IngestionRatePerLabelSet`, the
  samples received per second over the minute, with `LabelSet` and `Workspace`.
- **Queries.** `QuerySamplesProcessed`, the `totalQueryableSamples` the guide bills queries by
  (see [Prometheus-compatible APIs](#prometheus-compatible-apis)), with `Workspace`.

A count is what Cortex counted in the minute, and a duration, a series count or a limit is its
value when Floci reads it. The page notes that a missing metric is the same as `0`, so `0` is not
sent. A workspace's metrics carry the workspace's tags and a rule group's carry its namespace's,
for OTel enrichment. Reading the metrics never starts Cortex. A Cortex given by
`FLOCI_SERVICES_APS_CORTEX_URL` has what it counted before Floci first read it left out.
`FLOCI_SERVICES_APS_CLOUDWATCH_METRICS_ENABLED` turns these metrics off with the detectors'.

- **Not yet.** AWS does not document how the `LabelSet` dimension writes a label set, so Floci
  gives it as Cortex does, `{name="value", ...}`. Cortex counts the series with a discarded sample
  in 30-second windows it then forgets, which a read once a minute cannot add up to a minute, so
  `DiscardedSeries` and `DiscardedSeriesPerLabelSet` are not sent. Neither page gives
  dimensions for `NativeHistogramIngestedBucketsRate`, `NativeHistogramReducedResolutionCount`,
  `OutOfOrderIngestionRate` and `OutOfOrderSampleAge`, and CloudWatch's
  [usage metrics page](https://docs.aws.amazon.com/AmazonCloudWatch/latest/monitoring/CloudWatch-Usage-Metrics.html)
  names the `AWS/Usage` metrics' dimensions without the values AMP gives them, so neither group
  is sent. The OTel enrichment page also lists `AlertManagerNotificationsFailedByIntegration`,
  `AlertManagerNotificationsThrottledByIntegration` and `SecretFetchFailure`, which the AMP page
  does not, with no unit: they are not sent either.

## Anomaly detectors

An anomaly detector runs the Random Cut Forest algorithm over a PromQL query on a schedule and
writes what it finds back to the workspace, where it is queried like any other series. Floci runs
the forest in a sidecar container, `floci/floci-sidecar-rcf`, published from
[floci-io/floci-sidecars](https://github.com/floci-io/floci-sidecars) and built on AWS's
[Random Cut Forest library](https://github.com/aws/random-cut-forest-by-aws). It starts on the
first evaluation or preview and is reused until Floci stops. The image is pinned to an exact
version, so a Floci upgrade brings the sidecar it was tested with; pull it ahead of time on an
air-gapped host with `docker pull floci/floci-sidecar-rcf:0.2.0`. Its endpoint is documented in
the sidecar's [API reference](https://github.com/floci-io/floci-sidecars/blob/main/rcf/API.md).
The sidecar is stateless: each evaluation sends the query's history and the forest is trained on
it then.

- **Statuses settle in the background.** `CreateAnomalyDetector` and `PutAnomalyDetector` answer
  `202` with `CREATING` or `UPDATING`, as AWS does. The first evaluation runs at once: a detector
  is `ACTIVE` once it has succeeded, and `CREATION_FAILED` or `UPDATE_FAILED` with a
  `statusReason` when it fails, a query Cortex refuses failing with Cortex's error. A detector that
  has not settled yet takes no `PutAnomalyDetector`: `ConflictException` (409). An `ACTIVE`
  detector whose later evaluation fails stays `ACTIVE` and evaluates again at the next interval.
- **Each evaluation** reads the query's history from Cortex, ten times the sample size in points at
  the evaluation interval, up to AMP's 95-day query range, and scores every series the query
  returns. At the evaluation time it writes `anomaly_detector:score`, `anomaly_detector:upper_band`,
  `anomaly_detector:lower_band` and `anomaly_detector:value`, the four outputs the user guide
  lists, each with the series' labels, the detector's `labels` and an `alias` label naming the
  detector. A series without a sample at the evaluation time gets a score of `1` when
  `missingDataAction` is `markAsAnomaly`, and nothing otherwise; so does a query with no series at
  all. A series whose forest has not seen enough points yet to score the evaluation time is
  written nothing. Detectors are evaluated again after a restart.
- **The query** must be wrapped by one of the aggregation operators the API model names (`avg`,
  `count`, `group`, `max`, `min`, `quantile`, `stddev`, `stdvar` or `sum`), checked when the
  detector is created or put: `ValidationException` (400) otherwise. A `#` comment counts as a
  space there, as PromQL reads it. The other members are checked
  against the API model, and `ignoreNearExpectedFromAbove` and `ignoreNearExpectedFromBelow` take
  an `amount` or a `ratio`.
- **`PutAnomalyDetector` replaces** the detector's configuration, interval, missing-data action
  and labels, a member left out taking its default, and the next evaluation retrains the forest,
  as its documentation describes. Given an ID no detector has, it creates one, as the
  documentation says.
- **Requests.** `DeleteAnomalyDetector` removes the detector immediately, so the next
  `DescribeAnomalyDetector` answers `ResourceNotFoundException` (404); a retry with the same
  `clientToken` answers `202` again. A retry of `CreateAnomalyDetector` or `PutAnomalyDetector`
  with its `clientToken` answers what that request did and changes nothing. `alias` on
  `ListAnomalyDetectors` matches the alias exactly, and the list pages up to 1,000 detectors.
  Detectors are tagged through the tags dispatcher, and `DeleteWorkspace` deletes them.
- **PreviewAnomalyDetector**, the user guide's `GET` or `POST`
  `/workspaces/{workspaceId}/anomalydetectors/preview`, is served on the workspace's endpoint with
  the Prometheus-compatible APIs. It takes `query` in the guide's
  `RCF(<query>[, shingleSize[, sampleSize[, ignoreNearExpectedFromAbove[, ignoreNearExpectedFromBelow[, ignoreNearExpectedFromAboveByRatio[, ignoreNearExpectedFromBelowByRatio]]]]]])`
  form, an empty position taking its default, with `start`, `end` and `step` as a range query
  takes them. It answers the range query's matrix with each series followed by its
  `anomaly_detector_preview` `upper_band`, `lower_band` and `score` series, from the first point
  the forest has a forecast for. A query outside that form is `bad_data` (400), and Cortex's own
  errors are answered as Cortex gives them. The parameters are read as the Prometheus-compatible
  APIs read them: from the URL and from a form body, which may be 10 MiB at most. What a preview
  scores is bounded by the workspace's query quotas, which Cortex applies to its range query
  (`Query samples`, `Query series fetched`, the query bytes and time range), and by Cortex's
  11,000 points per series; Floci adds no limit of its own, as AWS documents none.
- **CloudWatch metrics.** Once a minute Floci sends the detector metrics the AMP user guide's
  [CloudWatch metrics page](https://docs.aws.amazon.com/prometheus/latest/userguide/AMP-CW-usage-metrics.html)
  lists to `AWS/Prometheus`: `AnomalyDetectors` for each workspace that has detectors, and for each
  detector `AnomalyDetectorEvaluations`, `AnomalyDetectorEvaluationFailures`,
  `AnomalyDetectorMissedEvaluations` and `AnomalyDetectorLastEvaluationDuration` (seconds, one
  sample per evaluation) of the minute's evaluations, in the units the page gives. Its Resource
  name column gives them `WorkspaceId` and `AnomalyDetectorId`; their dimensions are `Workspace`
  and `AnomalyDetectorId`, the names CloudWatch's
  [OTel enrichment page](https://docs.aws.amazon.com/AmazonCloudWatch/latest/monitoring/CloudWatch-OTelEnrichment-SupportedMetrics.html)
  gives the three of these metrics it lists. An evaluation is missed when a whole interval passes
  without one starting, such as when an evaluation runs longer than the interval, counting from
  when a create or put schedules the evaluations. It is counted in the minute that interval ends,
  even while the long evaluation still runs. The page notes
  that a missing metric is the same as `0`, so a minute with nothing to count sends nothing.
- **Not yet.** AWS documents no alias for a detector `PutAnomalyDetector` creates, so Floci gives
  it the detector's ID. Neither does it say whether an alias must be unique in its workspace, or
  what a detector without `missingDataAction` does: Floci lets two detectors share an alias, and
  one without the action skips missing data.

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_APS_RCF_IMAGE` | `floci/floci-sidecar-rcf:0.2.0@sha256:7b99b155240096713f942e08d5a5cc49b795dec0625a7f863bbe16caf228e4d2` | Random Cut Forest sidecar image the managed container runs |
| `FLOCI_SERVICES_APS_RCF_URL` | _(none)_ | URL of a Random Cut Forest sidecar to use instead. Floci then manages no container |
| `FLOCI_SERVICES_APS_CLOUDWATCH_METRICS_ENABLED` | `true` | Publish AMP's `AWS/Prometheus` metrics once a minute: the anomaly detectors' and those of [CloudWatch metrics](#cloudwatch-metrics) |

## Scrapers

A scraper is AWS's managed collector: it scrapes an Amazon EKS cluster, or a VPC such as an Amazon
MSK cluster's, from inside the VPC and writes to a workspace or to a CloudWatch dataset. Floci runs
each scraper's collector as a Prometheus agent container (`FLOCI_SERVICES_APS_SCRAPER_IMAGE`,
`prom/prometheus:v3.17.0` by default), so what a scraper collects can be queried from the workspace
like any other samples. A scraper writing to CloudWatch runs an OpenTelemetry collector instead,
AWS's ADOT build (`FLOCI_SERVICES_APS_CLOUDWATCH_COLLECTOR_IMAGE`,
`amazon/aws-otel-collector:v0.51.0` by default); see
[CloudWatch destination](#cloudwatch-destination). A scraper with a managed OpenSearch exporter runs it
beside its collector; see [The managed OpenSearch exporter](#the-managed-opensearch-exporter). One with
a managed Kafka exporter is refused for now; see
[VPC source and the managed Kafka exporter](#vpc-source-and-the-managed-kafka-exporter).

- **Statuses settle in the background.** `CreateScraper`, `UpdateScraper` and `DeleteScraper`
  answer `202` with `CREATING`, `UPDATING` or `DELETING`, as AWS does. A scraper is `ACTIVE` once
  its collector has loaded its configuration, `CREATION_FAILED` or `UPDATE_FAILED` with a
  `statusReason` when it cannot run, and gone once its collector is, so the provider's
  `ScraperActive` and `ScraperDeleted` waiters behave as on AWS. The reasons follow the user
  guide's common errors: the cluster, a subnet, a security group, the workspace or the dataset
  does not exist, or no subnet has a free address. A configuration Prometheus refuses fails with
  Prometheus's own error. A workspace created with a customer managed key fails a scraper whose
  role configuration does not name a source and a target role of one account: the guide says such
  workspaces "cannot use AWS managed collectors for ingestion", and has their scrapers created
  "with both the source and target set to the same account". AWS does not say how it refuses
  another, so the scraper fails with the reason, as for a workspace that does not exist. A scraper
  that has not settled yet takes no update: `ConflictException` (409).
- **The collector runs inside the cluster's VPC.** It joins the VPC's Docker network at an address
  leased from the first of the scraper's subnets that has one, as AWS places the collector's
  network interfaces in them, and EC2 refuses to delete that subnet while it runs. It reaches the
  API server at the cluster's private endpoint, so a cluster without private endpoint access,
  which the user guide lists as a prerequisite, is scraped by nothing; the scraper is still
  `ACTIVE`. A cluster in EKS's metadata-only mode runs no API server: its scrapers are `ACTIVE`
  with no collector. A cluster whose node has no address in its VPC (Docker-backed VPC networks
  are off, or its subnets are not EC2's) fails the scraper with that reason. Either collector runs
  on the VPC's network alone, never on the network Floci shares with the containers it runs
  workloads in, and publishes no port; a Prometheus agent's own web API listens on its loopback. It
  writes, or a CloudWatch collector exports, to Floci's address on the VPC network, which Floci
  running in a container joins, or, with Floci running natively or on host networking, to the
  Docker host through that network's gateway. When Floci
  has no address on the VPC network, as with isolated VPC address spaces, the scraper fails with
  that reason rather than run anywhere else.
- **Discovery is in-cluster.** `kubernetes.default.svc` names the cluster's API server, and the
  service account folder holds the cluster's CA and an EKS token of the scraper's source role, so
  the default configuration's `kubernetes_sd_configs` and its Bearer `credentials_file`
  (`/var/run/secrets/kubernetes.io/serviceaccount/token`) work as written. The token is renewed
  every five minutes. Pods are scraped at their own addresses, which the collector reaches only on
  the [VPC pod network](eks.md#vpc-pod-network) (`FLOCI_SERVICES_EKS_VPC_POD_NETWORK=true`).
- **The configuration stays in the cluster.** A scraper "discovers and pulls metrics in your Amazon
  EKS cluster", and the user guide's limitations keep its configuration there, so a configuration
  that reaches past them fails the scraper with a reason naming the job: a service discovery other
  than `kubernetes_sd_configs` ("the only service discovery config supported"), a
  `kubernetes_sd_configs` entry with an `api_server` other than `kubernetes.default.svc` or a
  `kubeconfig_file`, a `static_configs` target that is not an IP address or
  `kubernetes.default.svc` ("Targets in the static_config must be specified as IP addresses"), a
  file other than the service account's `token` and `ca.crt` (a `*_file` setting, or a
  `http_headers` `files` list; the guide's authorization "must point to the file
  /var/run/secrets/kubernetes.io/serviceaccount/token"), or `scrape_config_files`. A static IP
  target must also be in the VPC's IPv4 range as EC2 holds it (the range its Docker network uses,
  which a substituted CIDR moves off the declared one), and be neither that network's gateway nor
  Floci's own address on it: both sit inside the range but lead to the host Floci runs on. The range
  is checked before any session is minted, and the network's own addresses once the collector has
  joined it, before any file is copied in or it starts, on every start (after `CreateScraper`,
  after `UpdateScraper`, and when a stopped collector is started again). An IPv6 target is refused,
  as Floci's VPC networks have no IPv6 range; on one that had, it would have to be in that range and
  be neither its gateway nor Floci's address. No job, its service discovery included, may set
  `proxy_url`, `proxy_from_environment`, `proxy_connect_header`, `no_proxy` or an `oauth2` block,
  at any depth: each would send the collector's requests somewhere other than their target. Nor may
  one set `follow_redirects` to anything but `false`, as a target could redirect a scrape to Floci's
  gateway; Floci writes `follow_redirects: false` into every job of the collector's configuration,
  whatever the scraper's has. An EKS
  source's relabeling may still set a target's address or scheme, as the sample configuration does
  for in-cluster discovery; the collector reaches only what its VPC network does, its gateway
  included, until a follow-up confines its egress. A VPC source's may not (see
  [VPC source](#vpc-source-and-the-managed-kafka-exporter)). The configuration is first read as an alert manager definition is, so
  that these checks see what Prometheus will: one YAML document Floci reads in full, with no tag
  (such as `!!binary`), no key that is not text, no merge key and no member given twice. One that
  is not fails the scraper with a reason saying which.
- **The cluster gets the scraper's access entry.** A scraper of a cluster whose authentication mode
  is one the user guide's access entries setup names, `API` or `API_AND_CONFIG_MAP`, gives its
  service-linked role a `STANDARD` access entry on the cluster once it is `ACTIVE`, as AMP does, so
  `ListAccessEntries` lists it. The entry has the username EKS gives a role, and no Kubernetes
  group or access policy: the access entry policy the guide prints is no EKS access policy. That
  policy's rules go with the entry instead, so where the cluster applies its access entries (see
  [Access entries in the cluster](eks.md#access-entries-in-the-cluster)) the collector reads what
  they allow, and nothing else. A collector that comes back (see below) gives the entry again
  first, rules included, and starts only once the entry is made; the next minute's pass tries again
  when it could not be. A caller cannot make such an entry, as EKS refuses a service-linked role. Deleting the scraper
  deletes the entry, as the role's managed policy lets AMP do. A `CONFIG_MAP` cluster gets none:
  the guide has the `aws-auth` ConfigMap edited by hand there.
  `tools/aws/regen_aps_eks_access_entry.py` fetches the modes and the access entry policy into
  `src/main/resources/aws/aps-eks-access-entry.json` (`make aps-eks-access-entry-sync`).
- **Writes go to the workspace as the scraper's role.** Floci puts its own `remote_write` in the
  configuration, in place of any the configuration has: the workspace's remote write endpoint on
  Floci, signed SigV4 for `aps` in the workspace's Region. The collector writes with a session of
  `roleConfiguration.targetRoleArn` and discovers with a session of
  `roleConfiguration.sourceRoleArn` when the scraper has them; otherwise both are its own
  service-linked role, `AWSServiceRoleForAmazonPrometheusScraper_<first 15 characters of its ID>`,
  which `CreateScraper` creates and the user guide's examples show, and which goes with the scraper:
  AMP "deletes the service-linked role for you" once every collector of the role is deleted, as the
  guide's service-linked role page says, and each scraper has its own. The sessions are renewed before
  they end and revoked when the collector stops. Each session is one of its role's own account, so a
  scraper writes to another account's workspace or dataset as the user guide's cross-account setups
  have it: as a `targetRoleArn` of that account, while its `sourceRoleArn` is its own account's, as
  IAM passes a role only "to a service in the same AWS account". A source role of another
  account, or a workspace or dataset of another account than the role the scraper writes as, fails
  the scraper with a reason saying so. Under IAM enforcement the roles are taken as
  AMP takes them, by their trust policies (see [IAM](#iam)). An update of the destination without a
  `roleConfiguration` removes the one the scraper has, returning it to its service-linked role, as
  the user guide describes.
- **Collectors come back.** Every minute, Floci starts the collector of each `ACTIVE` scraper that
  runs none, after a restart or when its container stopped, at the address it had when its subnet
  still holds it; a scraper whose collector cannot start any more is `UPDATE_FAILED` with the
  reason. A scraper still `CREATING`, `UPDATING` or `DELETING` when Floci stopped is settled or
  deleted then too. A scraper stays `DELETING` until Docker has removed its collector, and a
  collector Docker could not remove, even one whose scraper a reset wiped, is removed by a later
  pass. Collectors
  stop when Floci does, and the ones a Floci that crashed left running are removed when it starts
  again; until they are, a deleted scraper whose cluster runs an API server, or of a VPC source while Docker answers, waits for its own. An update Floci cannot run stops the collector the scraper had.
- **Logging.** `UpdateScraperLoggingConfiguration` works like the workspace's logging
  configuration: `ACTIVE` when the account has the log group, else `CREATION_FAILED` or
  `UPDATE_FAILED` with the same reason. Without `scraperComponents`, every component is logged.
  The collector's warnings and errors, and its failed scrapes, are sent in the structure the user
  guide's vended logs page gives (`component`, `timestamp`, `message` and `scrapeConfigId`), the
  message keeping the fields Prometheus logged, its `msg` as `message` and its `err` as `error`.
  Kubernetes discovery lines are `SERVICE_DISCOVERY`, remote write lines `EXPORTER` and scrape
  lines `COLLECTOR`; a CloudWatch collector's exporter lines are `EXPORTER`. AWS does not document
  the log stream, so it is Floci's own: the scraper ID.
- **Requests.** Every request is checked against the API model, as above. A union (`source`,
  `destination`, `scrapeConfiguration`, an exporter) must set exactly one member, and the
  configuration blob must be base64. `ListScrapers` takes its filters as query parameters, values
  of one key ORed and keys ANDed, as the model says. The model names the keys it supports,
  `status`, `sourceArn`, `destinationArn` and `alias`, but not what happens to another key, so
  Floci ignores one. A retry of `CreateScraper` with its `clientToken` answers the scraper it made;
  a retry of an update or a delete answers what that request did and changes nothing. The same
  token with another request is `ConflictException` (409). Scrapers are tagged through the tags
  dispatcher.
- **Default configuration.** AWS prints no default, only the user guide's sample configuration
  file, which `GetDefaultScraperConfiguration` answers as the page prints it, its test label
  included. `tools/aws/regen_aps_default_scraper_configuration.py` fetches it into
  `src/main/resources/aws/aps-default-scraper-configuration.json`
  (`make aps-default-scraper-configuration-sync`).
- **The user guide's scraper limitations apply.** `tools/aws/regen_aps_scraper_limitations.py`
  fetches the limitations the managed collector page lists, those of a scraper's configuration and
  those of the scrapers, into `src/main/resources/aws/aps-scraper-limitations.json`
  (`make aps-scraper-limitations-sync`). `CreateScraper` and `UpdateScraper` refuse, as a
  `ValidationException` (`FIELD_VALIDATION_FAILED`), a configuration whose scrape interval, global
  or a job's, is under 30 seconds; whose `static_configs` name a target by a host other than an IP
  address or `kubernetes.default.svc`; or whose job authorizes other than with Bearer and the
  service account token file: an `authorization` other than the one the guide prints (its `type`
  may be left out, as Bearer is the default), a `bearer_token_file` naming another file, or
  `bearer_token`, `basic_auth` or `oauth2`. A configuration that is no YAML mapping, or a value
  Prometheus cannot read, is left to the collector, which fails the scraper with Prometheus's
  reason. A create past an account's 10 scrapers in a Region is a `ServiceQuotaExceededException`
  (402) with the guide's sentence, as the guide says the limit can be raised; it names no quota
  code, as neither the guide nor the service quotas page gives one. A cluster or workspace in
  another Region than the scraper fails the scraper with the guide's Region limitation. Every
  collector holds a response to 50 MB: the configuration's global `body_size_limit` becomes 50MB
  unless it is smaller, and so does a job's that is larger, 0 or less, or null. Sizes are read as Prometheus
  reads them (`1.5GB` and `1GB512MB` included). `CreateScraper` and `UpdateScraper` check a setting
  a YAML merge key (`<<`) gives as Prometheus reads it; the merge key itself then fails the scraper,
  as above.
- **Not yet.** Security groups must exist but do not filter the collector's traffic, EC2 does not show the network interfaces AWS creates, the access entry
  policy applies in the cluster only under IAM enforcement (without it, a session of the cluster's
  account has `system:masters`, so the collector reads more than the policy gives; see
  [Access entries in the cluster](eks.md#access-entries-in-the-cluster)), and the 30,000 `/metrics`
  endpoints the user guide lets a scraper scrape are not counted, as Prometheus limits the targets
  of a job, not of a configuration.

### VPC source and the managed Kafka exporter

A `vpcConfiguration` source places the collector in the VPC of its subnets, as AWS does for "VPC-based
sources that support DNS-based service discovery", at an address leased from the first subnet that
has one. There is no in-cluster discovery: the collector scrapes the targets its configuration names.
It runs on the VPC's network alone, as every collector does. Its configuration is held to the same
limits as an EKS cluster scraper's (see [Scrapers](#scrapers)), and a refusal names the scraper's
VPC, the VPC of its subnets, with one difference: a VPC source also takes the service discovery the
Amazon MSK user guide describes, a `dns_sd_configs` job of `type: A` whose `names` are all the DNS
name of an Amazon MSK cluster or of one of its brokers (`<name>.<id>.c<n>.kafka.<region>.<dns
suffix>`). Any other `dns_sd_configs` job (another type, SRV by default, no names, any other name)
and every other `*_sd_configs` key fails the scraper with a reason naming the job, and an EKS source
takes no `dns_sd_configs` at all, as the user guide's EKS page documents `kubernetes_sd_config` as
its only service discovery. Its static targets are IP addresses in that VPC, not
`kubernetes.default.svc`, with the same exclusions. Its collector scrapes the targets its
configuration names: `CreateScraper` and `UpdateScraper` answer `ValidationException` (reason
`OTHER`), and the collector's start refuses it again, for a `relabel_configs` rule writing
`__address__` or `__scheme__` whatever its action (`replace`, the default, `hashmod`, `lowercase`,
`uppercase`, `keepequal`, `dropequal`), any `labelmap` rule, and a static target labelled
`__address__` or `__scheme__`. `metric_relabel_configs`, `__metrics_path__` and `__param_*` are
left as they are.

A collector whose configuration has a `dns_sd_configs` job resolves names through Floci's DNS
server. This needs Floci to run in a container that joins the VPC's network: the collector gets
Floci's resolver at Floci's address on that network, which Floci creates first, and it is not
started if Floci has no address there or the collector joins another network. A Floci that runs
natively or on host networking cannot give the collector a resolver of its own, which would answer
as any container's does, so such a scraper fails with a reason saying so. The resolver Floci gives
a collector on the VPC's network answers only from the Amazon MSK source: the addresses of a broker or cluster name that a cluster in the
scraper's own VPC (its account, Region and VPC) serves, checked on each query, so a cluster deleted
since the scraper started is answered NXDOMAIN. Every other name is answered NXDOMAIN too, whatever
a Route 53 zone, a forwarding rule or the upstream resolver would have said, so no name leads the
collector to the Docker host or to Floci itself. Floci answers the queries of the VPC's other
resources as before.

**A managed Kafka exporter is refused for now.** `CreateScraper` and `UpdateScraper` answer
`ValidationException` (reason `OTHER`) with "Floci does not run the managed Kafka exporter." The
checks below run first, so a request AWS refuses too is told AWS's reason. A scraper an earlier Floci
stored with an exporter fails its next start with the same reason, before anything is minted or
started, and an update with `exporters` `[]` removes the exporter. The rest of this section describes
the exporter as Floci is to run it.

The collector resolves names through Floci's DNS server, so the guide's Open Monitoring scrape works
for the node exporter: an MSK cluster whose open monitoring enables it serves each broker at an
address in its client subnet, under the broker names `ListNodes` reports, and a `dns_sd_configs`
job of type `A` on port 11002, naming either the brokers or the cluster's own name, scrapes them
(see the MSK page's [Open monitoring](msk.md#open-monitoring) and the VPC source section above for
what a `dns_sd_configs` job may name). JMX on port 11001 does not answer.

A `kafkaConfiguration` exporter is the user guide's managed Kafka exporter. Floci runs it as
kafka_exporter (`FLOCI_SERVICES_APS_KAFKA_EXPORTER_IMAGE`, `danielqsj/kafka-exporter:v1.12.0` by
default) in the collector's network namespace, reading the MSK cluster's Redpanda broker, so the
guide's consumer group metrics (`kafka_consumergroup_lag`, `kafka_consumergroup_current_offset`,
`kafka_consumergroup_members`) and the exporter's topic metrics (`kafka_topic_partitions` and the
rest) reach the destination under the same names and labels.

- **The `kafka-exporter` job.** The configuration must have a job named exactly `kafka-exporter`,
  and Floci points it at the exporter: its targets, discovery, scheme, path and `tls_config` are
  replaced, and rules that reset where it scrapes go after its own relabel rules, as "you cannot use
  relabel rules to change how the collector connects to the exporter". Its other relabel rules and
  its `metric_relabel_configs` apply as written. The exporter answers this job alone: it listens
  on the collector's loopback over TLS and asks for a client certificate that Floci mints each
  time the collector starts and writes into this job's `tls_config` only. Another job of the
  configuration that targets the exporter is refused (its `up` is 0), as kafka_exporter reads
  more of the broker than the cluster's policy allows and only this job keeps less (see
  **Cluster policy** below).
- **Filters.** `topicFilter` selects the topics the exporter reads topic metrics for, and
  `consumerGroupFilter` the groups; an omitted filter selects all of them. A selected group's
  metrics include the other topics its members consume, as the guide says they can.
- **Cluster policy.** With IAM enforcement on, the exporter reads only what the cluster's policy
  lets the scraper's service-linked role read. The guide has the policy allow that role
  `kafka-cluster:Connect` on the cluster, `kafka-cluster:DescribeTopic` on its topics and
  `kafka-cluster:DescribeGroup` on its consumer groups, "even if the scraper uses roleConfiguration
  to send metrics to a workspace in another account"; IAM's generated table holds those actions
  and their ARN formats, from the guide and the Service Authorization Reference. Each is decided
  as a request of the role is, by its own policies, any SCP and the cluster's policy (see the MSK
  page's [Cluster policy](msk.md#cluster-policy)). Without `Connect` the collector runs without
  the exporter: the scraper stays `ACTIVE`, `up{job="kafka-exporter"}` is 0 and no `kafka_*`
  metric arrives, as the guide describes. Otherwise each topic and group the broker lists is
  decided on its ARN. The exporter reads with the filters as written, and before the job's own
  `metric_relabel_configs` the collector keeps only the metrics whose `topic` and
  `consumergroup`, as the exporter wrote them, are empty or name a topic or group the policy
  allows, so "the scraper reports fewer topics and offsets" when it allows less, a selected
  group's offsets for a topic the filter does not select are decided too, and one created since
  the broker listed is not kept before it is decided. Where the job's relabel rules give its
  target a label of that name, Prometheus moves the exporter's to `exported_topic` or
  `exported_consumergroup`, and that one is decided; a target label the job's relabel rules name
  `exported_topic` or `exported_consumergroup`, prefixed any number of times, is dropped after
  them, as it would pass for the exporter's. A metric with no such label of its own is dropped
  too when the target's names a topic or group the policy does not allow, as nothing in its
  labels tells it apart. The broker lists with `rpk topic list`
  and `rpk group list` in its container, as JSON, which `rpk group list` prints from Redpanda
  v26.2.1 (Floci's default broker image is newer): while the broker cannot list, a scraper
  starting reads nothing of the cluster yet, one running keeps reading as it did, and Floci logs a
  warning once until it lists again. Without IAM enforcement the filters apply as written.
- **Checked on create and update.** As AWS validates the cluster when a scraper is created or
  updated, `CreateScraper` and `UpdateScraper` answer `ValidationException` when a filter does not
  start with `^` and end with `$`, has a control character or is no RE2 regular expression, and
  when the cluster misses a prerequisite in the guide: it does not exist in the scraper's account
  and Region, is MSK Serverless, is not `ACTIVE`, has IAM authentication off, has Express brokers or
  runs Kafka older than 3.6.0. A configuration without the `kafka-exporter` job "is rejected" the
  same way. Every update is checked against what the scraper has once it applies: one without
  `exporters` keeps the scraper's exporter, so its cluster must still meet them and its
  configuration keep the job, and `exporters` `[]` removes it.
- **Restarts.** A cluster created while no Docker daemon was reachable has no broker: its scraper
  runs the collector alone, and the next minute's pass restarts it with the exporter once the
  broker runs. A collector whose exporter stopped, or whose cluster's broker stopped or came back at
  another address, is restarted the same way, and so is one whose cluster's policy now allows other
  topics or groups than it read, as when the policy changes or a topic or group the filter selects
  is created. A topic or group the policy stops allowing is read until that pass, and so are the
  offsets a selected group has in a topic the policy refuses that was created since the broker
  listed.
- **Not yet.** The exporter reads the broker over its plaintext listener, not the IAM listener on
  9098, whatever the scraper's subnets and security groups, so the broker decides nothing: Floci
  decides the cluster's policy for it, as above. The guide says the collector sets the job's scrape
  interval but not to what, so the configured one applies. A group without members reports only
  `kafka_consumergroup_members`, not its committed offsets. The exporter's own log lines are not
  sent to the scraper's log group.

### The managed OpenSearch exporter

An `openSearchConfiguration` exporter is the user guide's managed collector for Amazon OpenSearch
Service. Floci runs it as elasticsearch_exporter (`FLOCI_SERVICES_APS_OPENSEARCH_EXPORTER_IMAGE`,
`prometheuscommunity/elasticsearch-exporter:v1.11.0` by default) in the collector's network
namespace, reading the domain with its cluster health, node, index, index settings, shard and cluster
settings collectors. The exporter names its metrics `elasticsearch_`, and Floci
renames them `opensearch_`, so the metrics in the guide's tables (`opensearch_cluster_health_status`,
`opensearch_indices_docs_primary`, `opensearch_index_stats_`, `opensearch_indices_shards_` and the
rest) reach the destination under the guide's names; the two device I/O ones,
`opensearch_filesystem_io_stats_device_read_operations_count` and `_read_size_kilobytes_sum`, stay
absent, as OpenSearch reports no device I/O in a container. The tables are "representative" of the
"several hundred" metrics the collector emits, so none of the exporter's others is dropped.

- **The `opensearch-exporter` job.** The configuration must have a job named exactly
  `opensearch-exporter`; `CreateScraper` and `UpdateScraper` answer `ValidationException` for one
  without it, which "is rejected". Floci points the job at the exporter as it does the
  `kafka-exporter` job, and renames the metrics before the job's own `metric_relabel_configs`, which
  see the `opensearch_` names.
- **Resolved on create and update.** "The scraper uses the domain's VPC endpoint as resolved when
  you create the scraper": the collector resolves the domain as it starts after `CreateScraper` or
  `UpdateScraper`, and collects from that domain until the next update. A domain deleted and created
  again under the same name keeps its ARN and `DomainId`, so the scraper keeps the domain's creation
  time, and collects from the new one once it is updated, as the guide says. The
  scraper fails with a reason when the domain does not exist or has public access ("Domains with
  public access are not supported").
- **Read at the domain's own host.** The exporter asks the domain at its AWS host,
  `vpc-<name>-<id>.<region>.es.amazonaws.com`, which the collector's hosts file names at Floci's
  address on the VPC's network, on Floci's own port and over http. So the domain has to be reachable
  from the scraper's VPC, and each request is decided there:
    - With `FLOCI_NETWORK_SECURITY_GROUP_ENFORCEMENT_ENABLED=true`, an inbound rule of the domain's
      security groups has to admit the collector, by its address or its group, on TCP 443, as the
      guide asks. A domain given no group has its VPC's default one.
    - With `FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED=true`, the domain's access policy has to allow
      everyone `es:ESHttpGet`, as the exporter signs nothing; see
      [Access policies under IAM enforcement](opensearch.md#access-policies-under-iam-enforcement).

  A policy taken away stops the next scrape's metrics, and a rule the exporter's next connection; see
  [Security groups of a domain in a VPC](opensearch.md#security-groups-of-a-domain-in-a-vpc).
  `CreateScraper` and `UpdateScraper` accept a domain that lets the exporter read nothing, whose
  scraper is `ACTIVE` without the domain's metrics; Floci logs the reason once.
- **Restarts.** A domain whose node does not run yet leaves the collector running alone, and the
  next minute's pass restarts it with the exporter once the node runs. A collector whose exporter
  stopped is restarted the same way.
- **Unsigned reads.** The exporter signs nothing and sends no credentials. The scraper's service-linked
  role needs no `es:` right: the
  [guide](https://docs.aws.amazon.com/prometheus/latest/userguide/prom-opensearch-integration.html)
  asks only for a domain with VPC access and a security group that lets the collector reach it on 443,
  and the role's managed policy,
  [AmazonPrometheusScraperServiceRolePolicy](https://docs.aws.amazon.com/aws-managed-policy/latest/reference/AmazonPrometheusScraperServiceRolePolicy.html),
  allows no `es:` action. The
  OpenSearch Service developer guide's "About access policies on VPC domains" has such a domain
  accept "unsigned HTTP requests from any traffic that the security group permits" under an open
  access policy, and with fine-grained access control a request "must be signed with valid
  credentials". So a domain whose node runs the Security plugin, or will once its image downloads
  (`FLOCI_SERVICES_OPENSEARCH_FINE_GRAINED_ACCESS_CONTROL_ENABLED`), answers the exporter `401`: the
  scraper stays `ACTIVE` and the exporter keeps running, but none of the domain's metrics reach the
  destination, and the exporter's `opensearch_clusterinfo_up` is `0`. The guides check the
  integration by querying the domain's metrics, and don't say what the scraper does when the domain
  refuses it.
- **Not yet.** A domain of another account than the scraper's fails the scraper: the guide's
  cross-account setup keeps the domain in the scraper's account, with only the workspace in another,
  which the scraper writes to as its target role (see Collectors). The domain is not placed in its
  VPC: Floci answers for it at Floci's own address there, and the scraper's own security groups do
  not filter what the collector sends. Without IAM enforcement no access policy is evaluated, so one
  naming IAM principals, under which AWS's domain wants every request signed, lets the exporter's
  unsigned requests through. A domain that turns
  fine-grained access control on with `UpdateDomainConfig` keeps running without the plugin, so the
  exporter keeps reading it. The exporter's own log lines are not sent to the scraper's log group.

### CloudWatch destination

A `cloudWatchConfiguration` destination names a CloudWatch dataset, and CloudWatch has one per
account and Region, `dataset/default` ("Only the default dataset is supported", CloudWatch's
`GetDataset`); another name fails the scraper with "does not exist". The collector scrapes as the
Prometheus agent does, with the same in-cluster discovery, and exports OTLP to Floci's CloudWatch
metrics endpoint (`/v1/metrics`), signed SigV4 for `monitoring` in the dataset's Region, so the
metrics are queried with CloudWatch's PromQL as the CloudWatch user guide's managed collector pages
show. Each request stays inside the endpoint's limits the guide's collector example names, "1 MB
uncompressed and 1,000 datapoints": batches of 200 data points, split further when they carry more
than 1 MB.

- **Names stay as scraped.** A counter keeps its `_total` (`node_cpu_seconds_total`), and a scraped
  label is a data point attribute. A job's `job` and `instance` become the `service.name` and
  `service.instance.id` resource attributes, queried as `@resource.service.name` and
  `@resource.service.instance.id`. Each metric carries `cloud.provider`, `cloud.account.id` and
  `cloud.region` resource attributes with the scraper's account and Region.
- **The configuration** is the scrape configuration as given, without the `remote_write` and
  `remote_read` that "do not apply" (CloudWatch user guide, Scraper configuration). It is read
  and kept in the cluster as an agent's is (see [Scrapers](#scrapers)), before any session is
  minted or container started, so one outside those limits fails the scraper with the same
  reason. A configuration Prometheus refuses fails the scraper with Prometheus's own error, and
  one the collector refuses otherwise (such as `rule_files` or `alerting`, which its Prometheus
  receiver does not support) with the collector's error, as does any other reason it cannot start.
- **Credentials.** The collector's image has no shell for a `credential_process`, so it is handed
  the writer's session as keys (`AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY` and
  `AWS_SESSION_TOKEN`), and restarts with the next session once the current one is rotated, in its
  last five minutes (a tenth of it for a session shorter than 50 minutes): with the default 6-hour
  session (`FLOCI_SERVICES_ECS_TASK_ROLE_CREDENTIALS_TTL_SECONDS`, 21600), about every 5 hours 55
  minutes. It does not read the container credentials endpoint a CodeBuild build reads
  (`AWS_CONTAINER_CREDENTIALS_RELATIVE_URI`): a container reaches that endpoint from a link-local
  address on the network it is created on, and the collector runs on its VPC's network alone. The
  session may only `cloudwatch:PutMetricData` on the scraper's dataset, and only in the dataset's
  Region (`aws:RequestedRegion`), whatever else the writer's role may do. With IAM enforcement on, a
  write is checked as `cloudwatch:PutMetricData` on the account's `dataset/default` in its Region,
  which the scraper's service-linked role allows through `AmazonPrometheusScraperServiceRolePolicy`.
- **Its own telemetry** is its log alone: the collector's internal metrics are off
  (`service.telemetry.metrics.level: none`), so it opens no metrics listener of its own.
- **Not yet.** AWS documents that the collector also adds the EKS cluster's name and ARN, its
  instrumentation scope and a unit it infers from each metric's name, but not under which keys or
  by which rules, so Floci adds none of them. CloudWatch's `GetDataset` is not implemented.

### IAM

With `FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED=true`, each Prometheus-compatible API is authorized
as its own action, the API's name in the `aps` namespace (`aps:RemoteWrite`, `aps:QueryMetrics`,
`aps:GetLabels` and the rest, seventeen in all), on the ARN of the workspace its path names,
`arn:aws:aps:<region>:<account>:workspace/<workspaceId>`, as the Service Authorization Reference
gives them. Floci authorizes each API on the routes of the same table it serves them from, so a
request is authorized as the API it reaches.

The Service Authorization Reference's
[actions table](https://docs.aws.amazon.com/service-authorization/latest/reference/list_amp.html)
links each action to the user guide page documenting its API.
`tools/aws/fetch_aps_prometheus_routes.py` vendors those links, with the endpoint the guide's
`awscurl` examples sign for `aps`, and `tools/aws/regen_rest_routes.py` reads them into
`src/main/resources/aws/rest-routes.json`. The reference links `aps:DeleteAlertManagerSilence` and
`aps:PreviewAnomalyDetector` to pages the guide does not have; those two APIs are checked as those
actions from what the guide documents of them.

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
- A scraper's collector writes as the scraper's service-linked role, whose AWS managed policy
  `AmazonPrometheusScraperServiceRolePolicy` allows `aps:RemoteWrite` on the workspaces of its own
  account. A scraper writing to another account's workspace writes as the target role its role
  configuration names, which needs `aps:RemoteWrite` on that workspace.
- A scraper's managed Kafka exporter, refused for now, is to read the cluster as the scraper's
  service-linked role, whichever roles its role configuration names, and only what the cluster's
  policy allows it, as
  [VPC source and the managed Kafka exporter](#vpc-source-and-the-managed-kafka-exporter) describes.
  The role's AWS managed policy allows no `kafka-cluster` action, so the cluster's policy is what
  grants them.
- A scraper's managed OpenSearch exporter reads the domain unsigned, as no role, as
  [The managed OpenSearch exporter](#the-managed-opensearch-exporter) describes: the service-linked
  role's AWS managed policy allows no `es:` action, and the guides ask the domain for no grant.
- A scraper takes its roles as AMP does. The role it discovers with, `sourceRoleArn`, has to trust
  AMP's scraper principal `scraper.aps.amazonaws.com` for the scraper, with `aws:SourceArn` the
  scraper's ARN and `aws:SourceAccount` its account, as the trust policies of the guide's
  [EKS](https://docs.aws.amazon.com/prometheus/latest/userguide/AMP-collector-how-to.html),
  [MSK](https://docs.aws.amazon.com/prometheus/latest/userguide/prom-msk-integration.html) and
  [OpenSearch](https://docs.aws.amazon.com/prometheus/latest/userguide/prom-opensearch-integration.html)
  scraper pages can condition it; the scraper's service-linked role trusts it. The role it writes
  as, `targetRoleArn`, is assumed by a session of the source role with `sts:ExternalId` the
  scraper's ARN, the request those pages' target role trust conditions, which
  `tools/aws/fetch_service_principal_grants.py` vendors from them; the target's trust, and the
  source role's own policies when that trust names only its account or the target role is another
  account's, decide it as for any `sts:AssumeRole`: the trust has to allow it whatever the source
  role's own policies allow, and it reads the target role's tags as `aws:ResourceTag`. The guide's
  cross-account setups give only the target role's trust; as for any role assumed across accounts,
  the source role's own policies have to allow `sts:AssumeRole` on the target role too. A scraper
  that either role refuses fails with the reason, `CREATION_FAILED` or `UPDATE_FAILED`.
- A running collector's next sessions are decided the same way, on the trusts as they are when each
  is due: a trust changed to refuse the scraper gets the collector no further session, and the ones
  it has keep working until they end, as the IAM user guide says "Temporary security credentials are
  valid until they expire". Its writes then fail, and its discovery once the last cluster token
  minted from its source role's session ends. Once the trust lets it again, its next session is
  issued. AWS does not document what becomes of the scraper's status meanwhile, so it does not
  change.
- `CreateScraper` and `UpdateScraper` need `iam:PassRole` on `roleConfiguration.sourceRoleArn`
  only: the reference's `targetRoleArn` is "the role used in the target account", which the
  scraper's source role assumes, as the guide's cross-account setups have it, and passes to no
  service.
- A workspace's resource policy
  ([PutResourcePolicy](https://docs.aws.amazon.com/prometheus/latest/APIReference/API_PutResourcePolicy.html))
  shares its Prometheus-compatible APIs and those alone, as AMP's does: "Only Prometheus-compatible
  APIs can be used for workspace sharing. You can add non-Prometheus-compatible APIs to the policy,
  but they will be ignored." Those are the sixteen the guide's Prometheus-compatible APIs page
  lists, so any other action in the policy, a control plane one or `aps:PreviewAnomalyDetector`, is
  ignored. As AMP's [launch of resource-based
  policies](https://aws.amazon.com/about-aws/whats-new/2025/08/amazon-managed-service-prometheus-resource-policies/)
  has them "allow-list non-workspace owner to perform any actions using Prometheus-compatible APIs", a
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
- A workspace in an opt-in Region publishing to a topic in another Region does so as the Regional
  service principal the same page's table lists for its Region, such as
  `af-south-1.aps.amazonaws.com` for a workspace in Africa (Cape Town) ("To use an SNS topic from a
  non-opt-in Region (such as us-east-1) with an opt-in Region (such as af-south-1), you need to use
  the Regional service principal format"), which the topic's policy then has to allow in place of
  `aps.amazonaws.com`. In its own Region, or from a Region the table does not list, it publishes as
  `aps.amazonaws.com`. `tools/aws/fetch_service_principal_grants.py` vendors the table from the page.
- The page's sentence before its table spells the Regional principal another way ("replace
  us-east-1 with the non-opt-in Region you want to use: aps.us-east-1.amazonaws.com"). Floci follows
  the table, and reads `aps.us-east-1.amazonaws.com` as `aps.amazonaws.com`, as it reads any
  principal with a Region before its suffix: a topic policy naming it lets in a workspace of the
  topic's Region or of a Region the table does not list, and not one of an opt-in Region.
- An `aws:ResourceTag` condition reads the tags AMP holds on the workspace, rule groups namespace,
  scraper or anomaly detector a request names, each a resource type the Service Authorization
  Reference gives the key. An action the reference puts on a detector and on its workspace, such as
  `aps:DescribeAnomalyDetector`, is decided on each of the two, so its condition is checked against
  the detector's own tags and, separately, the workspace's, and must hold for both.
- The tenant a request reaches is the workspace's its path names, the one it was authorized on.
- The data plane starts the Cortex container on the first request IAM allows.
- Enforcement covers requests made through Floci only. Cortex trusts the tenant header it is sent, so a process on
  the Docker host itself can still reach Cortex directly, at its loopback publish when Floci runs natively or at its
  address on AMP's backend network, and name any tenant. No workload container and no remote client reaches it.
  Such a process can also read a workspace's alert publishing key from Cortex's configuration store; with it, it can
  publish only to topics whose access policy allows `aps.amazonaws.com` for that workspace.
- A `CreateWorkspace` naming a customer managed key (`kmsKeyArn`) has AMP make the requests the
  guide's
  [encryption at rest page](https://docs.aws.amazon.com/prometheus/latest/userguide/encryption-at-rest-Amazon-Service-Prometheus.html)
  has it make to AWS KMS as the caller: `kms:DescribeKey`, then the `kms:CreateGrant` giving AMP's
  endpoint in the Region (`aps.<region>.amazonaws.com`) the key's `GenerateDataKey`, `Decrypt` and
  `DescribeKey`, retirable by AMP. Each is decided on the caller's policies and the key's, with
  `kms:ViaService` AMP's endpoint, the grant's members as `kms:GranteePrincipal`,
  `kms:RetiringPrincipal` and `kms:GrantOperations`, and `kms:GrantIsForAWSResource` true, which
  the AWS KMS developer guide says "only applies for Forward access sessions": a caller's own
  CreateGrant does not carry it. A caller refused either, or one IAM cannot tell, gets
  `AccessDeniedException` and no workspace, in AWS KMS's words where a policy refuses it, whether the request is signed in its `Authorization` header or its
  query string; once allowed, the grant is created on the key, where `ListGrants` lists it, and is
  retired if the workspace then cannot be stored. AMP sends both requests to AWS KMS in the
  workspace's Region, where the guide says its `DescribeKey` verifies the key "exists in the account
  and region", so a key of another Region is a `ValidationException` with AWS KMS's message and gets
  no grant. A `kmsKeyArn` the model's pattern refuses, such as an alias ARN, is a
  `ValidationException` before anything is asked of AWS KMS.
  `tools/aws/fetch_aps_kms_permissions.py` vendors the requests from the guide's page and
  `tools/aws/fetch_kms_conditions.py` the keys that only a service's call holds.
- AMP reads and writes a workspace's data with the `kms:GenerateDataKey` and `kms:Decrypt` the
  same page's CloudTrail events show it making on the key as itself, each with the workspace's ARN
  as its encryption context under `aws:aps:arn`, as those events and the page's key policy
  condition write it (the page's prose writes the key `aws:amp:arn`). With IAM enforcement on,
  each is decided on the workspace's key as AWS KMS decides it: on the key's policy and the grant
  AMP created, which the AWS KMS developer guide says can "allow access to a KMS key, but not deny
  access". An explicit `Deny` in the key's policy for either request, such as one naming
  `aps.amazonaws.com` with `kms:EncryptionContext:aws:aps:arn` the workspace's ARN, leaves the
  workspace as with a key AMP cannot use until the `Deny` goes. The guide names removing AMP's
  access in the key policy with disabling the key; removing the statement that allows AMP leaves it
  its grant, so the workspace stays usable. A workspace stored before Floci kept its grants goes by
  the key alone. `tools/aws/fetch_aps_kms_permissions.py` vendors these requests too.
- **Not yet.** Of the three grants the guide says AMP creates on the key, only the one its
  CloudTrail events show is created. The page does not say what becomes of the grants once the
  workspace is deleted, and Floci leaves the grant on the key.
- **Not yet.** A key AMP cannot use stops only the workspace's remote writes and its sample
  reads: its rules are still evaluated, and its alert manager and anomaly detectors still run, on
  the samples it holds. What its recording rules write once its data is lost is never read, and
  is deleted again under the next Cortex Floci starts.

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

## CloudFormation

Floci provisions these resource types. `Ref` of each returns the ARN, and `Ref` of a resource policy the ARN of its
workspace.

- `AWS::APS::Workspace`: `Alias`, `AlertManagerDefinition`, `LoggingConfiguration`, `QueryLoggingConfiguration`,
  `WorkspaceConfiguration` and `Tags` change in place; another `KmsKeyArn` replaces the workspace. An update removes
  the alias, the alert manager definition and the logging configurations that the template no longer has.
  `UpdateWorkspaceConfiguration` can set the workspace's configuration and not remove it, so a dropped
  `WorkspaceConfiguration` stays. A log group that does not exist fails the stack.
- `AWS::APS::RuleGroupsNamespace`: `Data` and `Tags` change in place.
- `AWS::APS::AnomalyDetector`: everything but `Alias` and `Workspace` changes in place, and a setting that the template
  no longer has gets its default. The stack waits for the detector's first evaluation and fails when that fails.
- `AWS::APS::ResourcePolicy`: a workspace has one policy, so the resource fails when the workspace has one already.
- `AWS::APS::Scraper`: everything but `Source` changes in place. The stack waits until the scraper's collector runs, or
  until it is gone when the stack deletes the scraper. A dropped `ScraperLoggingConfiguration` is removed, and a dropped
  `Alias` stays.

`Workspace` and `WorkspaceArn` take the ARN of a workspace in the stack's account and Region.

With IAM enforcement on, the stack's role, or who runs the stack operation without one, needs what the direct requests
need for a workspace's `KmsKeyArn`, for the `logs:` delivery action of each logging configuration, for a scraper's
`SourceRoleArn` (`iam:PassRole`), and `aps:PutResourcePolicy` and `aps:DeleteResourcePolicy` for a resource policy.
The rollback of an update needs the delivery action that undoes what the update did to a logging configuration.

## Supported Operations

| Operation | Method and path | Description |
|---|---|---|
| `CreateWorkspace` | `POST /workspaces` | Creates a workspace (`202`); returns `workspaceId`, `arn`, `status`, `tags` |
| `DescribeWorkspace` | `GET /workspaces/{workspaceId}` | Returns the workspace description including `prometheusEndpoint` |
| `ListWorkspaces` | `GET /workspaces` | Lists workspaces; `alias` prefix filter, `maxResults`/`nextToken` pagination |
| `UpdateWorkspaceAlias` | `POST /workspaces/{workspaceId}/alias` | Updates the alias (`204`) |
| `DeleteWorkspace` | `DELETE /workspaces/{workspaceId}` | Deletes the workspace with its namespaces, alert manager definition, configuration, logging configurations, resource policy and anomaly detectors, and its Cortex tenant (`202`) |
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
| `CreateScraper` | `POST /scrapers` | Creates a scraper and starts its collector (`202`); returns `scraperId`, `arn`, `status`, `tags` |
| `DescribeScraper` | `GET /scrapers/{scraperId}` | Returns the scraper description including its `scrapeConfiguration`, `status` and `statusReason` |
| `ListScrapers` | `GET /scrapers` | Lists scraper summaries; `status`, `sourceArn`, `destinationArn` and `alias` filters, `maxResults`/`nextToken` pagination |
| `UpdateScraper` | `PUT /scrapers/{scraperId}` | Changes the alias, configuration, destination or role configuration and restarts the collector (`202`) |
| `DeleteScraper` | `DELETE /scrapers/{scraperId}` | Stops the collector and deletes the scraper with its logging configuration (`202`) |
| `CreateAnomalyDetector` | `POST /workspaces/{workspaceId}/anomalydetectors` | Creates a detector and runs its first evaluation (`202`); returns `anomalyDetectorId`, `arn`, `status`, `tags` |
| `DescribeAnomalyDetector` | `GET /workspaces/{workspaceId}/anomalydetectors/{anomalyDetectorId}` | Returns the detector with its `configuration`, `missingDataAction`, `labels` and `status` |
| `ListAnomalyDetectors` | `GET /workspaces/{workspaceId}/anomalydetectors` | Lists detector summaries; `alias` filter, `maxResults`/`nextToken` pagination |
| `PutAnomalyDetector` | `PUT /workspaces/{workspaceId}/anomalydetectors/{anomalyDetectorId}` | Replaces the detector, or creates it, and retrains the forest (`202`) |
| `DeleteAnomalyDetector` | `DELETE /workspaces/{workspaceId}/anomalydetectors/{anomalyDetectorId}` | Deletes the detector (`202`) |
| `GetDefaultScraperConfiguration` | `GET /scraperconfiguration` | Returns the user guide's sample configuration, base64 |
| `DescribeScraperLoggingConfiguration` | `GET /scrapers/{scraperId}/logging-configuration` | Returns the `loggingDestination`, `scraperComponents`, `status` and `modifiedAt` |
| `UpdateScraperLoggingConfiguration` | `PUT /scrapers/{scraperId}/logging-configuration` | Sends the collector's events to a log group (`202`); returns `status` |
| `DeleteScraperLoggingConfiguration` | `DELETE /scrapers/{scraperId}/logging-configuration` | Deletes the configuration (`202`) |
| `ListTagsForResource` | `GET /tags/{resourceArn}` | Lists workspace, namespace, scraper or anomaly detector tags (shared tags dispatcher) |
| `TagResource` | `POST /tags/{resourceArn}` | Adds or overwrites workspace, namespace, scraper or anomaly detector tags (`200`) |
| `UntagResource` | `DELETE /tags/{resourceArn}?tagKeys=...` | Removes workspace, namespace, scraper or anomaly detector tags (`200`) |
