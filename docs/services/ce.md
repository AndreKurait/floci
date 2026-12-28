# Cost Explorer (`ce:*`)

**Protocol:** JSON 1.1
**Header:** `X-Amz-Target: AWSInsightsIndexService.<Action>`
**Endpoint prefix:** `ce`

Floci synthesizes Cost Explorer responses from its own resource state,
multiplied by the bundled AWS Pricing snapshot served by the
[Pricing service](pricing.md). Costs reflect what's running in Floci right now,
so any test that mutates resources (e.g. creates a bucket, runs an instance)
sees those changes in the next `GetCostAndUsage` call.

Floci answers the costs of the account as a whole, which AWS gives as the
caller's primary billing view. AWS does not document that view's ARN, so Floci
takes it as `arn:aws:billing::<account>:billingview/primary`. `GetCostAndUsage`, `GetCostAndUsageWithResources`, `GetDimensionValues`, `GetTags`
and `GetCostCategories` accept that view or none in `BillingViewArn`, and refuse
any other with `ResourceNotFoundException`, as AWS does for a view it does not
hold. With IAM enforcement on, they are checked on the view they name.

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `GetCostAndUsage` | Full `TimePeriod` / `Granularity` / `Filter` / `GroupBy` / `Metrics` support |
| `GetCostAndUsageWithResources` | Same shape as `GetCostAndUsage`; for resource-level breakdown, group by `Type=DIMENSION,Key=RESOURCE_ID` |
| `GetDimensionValues` | Returns dimension values present in the synthesized data set |
| `GetTags` | Returns tag keys / values across enumerated resources |
| `GetReservationCoverage` | Stub; returns zeroed totals; full RI math lands in a follow-up PR |
| `GetReservationUtilization` | Stub; returns zeroed totals |
| `GetSavingsPlansCoverage` | Stub; returns empty list |
| `GetSavingsPlansUtilization` | Stub; returns zeroed totals |
| `GetCostCategories` | Names of the cost categories that costs of the period have a value of, or the values of one |
| `CreateCostCategoryDefinition` | Store a cost category's rules, default value, split charge rules and tags |
| `DescribeCostCategoryDefinition` | The definition in effect now or on a date |
| `UpdateCostCategoryDefinition` | Replace a definition from the start of a month |
| `DeleteCostCategoryDefinition` | End a cost category with the last month |
| `ListCostCategoryDefinitions` | The cost categories in effect now or on a date, with pagination |
| `ListCostCategoryResourceAssociations` | Always empty; nothing in Floci is associated with a cost category |
| `ListCostAllocationTags` | List the tag keys of the account's resources with their status |
| `UpdateCostAllocationTagsStatus` | Activate or deactivate up to 20 tag keys |
| `CreateAnomalyMonitor` | Store a dimensional or custom monitor with optional resource tags |
| `GetAnomalyMonitors` | List account-scoped monitors with ARN filters and pagination |
| `UpdateAnomalyMonitor` | Update a monitor's name |
| `DeleteAnomalyMonitor` | Delete a monitor without deleting subscriptions |
| `CreateAnomalySubscription` | Store subscriber, frequency, monitor, and threshold configuration |
| `GetAnomalySubscriptions` | List subscriptions with ARN or monitor filters and pagination |
| `UpdateAnomalySubscription` | Update supplied settings while preserving omitted fields |
| `DeleteAnomalySubscription` | Delete a subscription |
| `ListTagsForResource` | Read monitor, subscription or cost category tags |
| `TagResource` | Add or replace monitor, subscription or cost category tags |
| `UntagResource` | Remove monitor, subscription or cost category tag keys |
<!-- floci:actions:end -->

## Cost anomaly configuration

Monitors and subscriptions support creation, listing, updates, deletion, and resource tags.
They are global within the calling account: requests signed for different regions see the same
resources, while another account cannot read or modify them. Definitions and tags use Floci's
configured storage and survive restarts in persistent storage modes.

`DIMENSIONAL` monitors support `SERVICE`, `LINKED_ACCOUNT`, `TAG`, and `COST_CATEGORY`.
Tag and cost-category monitors provide a key in `MonitorSpecification`; `CUSTOM` monitors
provide linked-account, tag, or cost-category values. `MonitorSpecification` is a JSON object,
including when the caller's configuration tool represents it internally as a JSON string.

Subscriptions support `DAILY` or `WEEKLY` email configuration and `IMMEDIATE` SNS configuration.
Updates preserve omitted fields and reject invalid changes before writing. The deprecated
`Threshold` input is accepted as an absolute-cost shorthand; reads return its normalized
`ThresholdExpression`. Monitor names are labels, not idempotency keys.

`GetAnomalyMonitors` and `GetAnomalySubscriptions` accept their ARN-list filters, `MaxResults`,
and `NextPageToken`; subscriptions also support a `MonitorArn` filter. Tags are managed through
`ResourceArn`, `ResourceTags`, and `ResourceTagKeys`, and are not embedded in the resource
definitions returned by the list APIs.

Deleting a monitor leaves subscriptions intact and editable. In this emulator, their saved
monitor ARN lists remain unchanged until explicitly updated. Monitor evaluation, anomaly
generation, email confirmation, and email/SNS notification delivery are not emulated. Floci
does not synthesize subscriber confirmation status or a monitor's last evaluation date.
Organizations management-account eligibility is not enforced for the additional dimensional
monitor types.

For example, create a monitor and a daily subscription against the local endpoint:

```bash
MONITOR_ARN=$(aws ce create-anomaly-monitor --endpoint-url http://localhost:4566 \
  --anomaly-monitor '{"MonitorName":"services","MonitorType":"DIMENSIONAL","MonitorDimension":"SERVICE"}' \
  --resource-tags Key=Environment,Value=development --query MonitorArn --output text)

aws ce create-anomaly-subscription --endpoint-url http://localhost:4566 \
  --anomaly-subscription "{\"SubscriptionName\":\"daily-alerts\",\"Frequency\":\"DAILY\",\"MonitorArnList\":[\"$MONITOR_ARN\"],\"Subscribers\":[{\"Address\":\"alerts@example.com\",\"Type\":\"EMAIL\"}],\"ThresholdExpression\":{\"Dimensions\":{\"Key\":\"ANOMALY_TOTAL_IMPACT_ABSOLUTE\",\"Values\":[\"100\"],\"MatchOptions\":[\"GREATER_THAN_OR_EQUAL\"]}}}"
```

### CloudFormation

A stack makes [`AWS::CE::AnomalyMonitor`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-ce-anomalymonitor.html) and
[`AWS::CE::AnomalySubscription`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-ce-anomalysubscription.html). `MonitorSpecification` and
`ThresholdExpression` are JSON text, as AWS has them. A monitor's name and every setting of a subscription change in
place, and a failed update puts them back; anything else replaces the monitor. The API's limits count for a stack, too:
an account has one monitor for its services.

## Cost categories

A cost category gives each cost the value of the first of its rules that matches, or its default value.
`GetCostAndUsage` and `GetCostAndUsageWithResources` filter costs by it (`CostCategories`) and group them by it (type
`COST_CATEGORY`), `GetCostCategories` lists the values that costs have, and rules may name other categories. A group of a
tag or a category is named after both, `Environment$Prod`, and that of the costs without a value `Environment$`,
[as on AWS](https://docs.aws.amazon.com/aws-cost-management/latest/APIReference/API_GetCostAndUsage.html).

- An account has [50 categories](https://docs.aws.amazon.com/awsaccountbilling/latest/aboutv2/billing-limits.html) at most, each with a name of its own.
- A rule's expression takes `And`, `Or`, `Not`, `Tags`, `CostCategories`, `ProductAttributes` and the
  [dimensions](https://docs.aws.amazon.com/aws-cost-management/latest/APIReference/API_CostCategoryRule.html) `LINKED_ACCOUNT`,
  `LINKED_ACCOUNT_NAME`, `SERVICE`, `SERVICE_CODE`, `RECORD_TYPE`, `REGION`, `USAGE_TYPE` and `BILLING_ENTITY`. Another
  dimension, or a match option AWS doesn't have for the condition, is refused. `INHERITED_VALUE` rules take the value from a
  tag or the account's name.
- `EffectiveStart` is the first day of a month, from twelve months ago to this month, which is the default. The months
  before keep the definition they had, and `EffectiveOn` reads it. Deleting a category ends it
  [with the current billing month](https://docs.aws.amazon.com/awsaccountbilling/latest/aboutv2/delete-cost-categories.html), and it keeps the months before.
- Rules apply at once, so the status is always `APPLIED`; AWS takes up to 24 hours.
- Split charge rules are checked and stored. They change no result, since
  [Cost Explorer doesn't show them](https://docs.aws.amazon.com/awsaccountbilling/latest/aboutv2/splitcharge-cost-categories.html) on AWS either.

AWS doesn't document these points; Floci's reading is:

- An update sets `DefaultValue` and `SplitChargeRules` too, so one without them takes them away.
- A new category with the name of a deleted one takes over that name from its own start.
- Categories whose rules name each other in a circle give each other no value.
- An empty text among the `Values` of a `CostCategories` filter stands for costs without a value.
- `SERVICE` and `SERVICE_CODE` are the same in Floci. The account's name is the one set with the Account service, or else
  its ID.

`ListCostCategoryDefinitions` finds nothing when `SupportedResourceTypes` is given, as Floci has no billing resource that uses
a category, and cost and usage reports have no columns for categories.

A stack makes [`AWS::CE::CostCategory`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-ce-costcategory.html), whose `Rules` and `SplitChargeRules` are JSON text. Another `Name` replaces the
category. Everything else changes in place from the start of the month, and a failed update puts it back.

## Cost allocation tags

`ListCostAllocationTags` lists the tag keys the account's resources carry in every Region, and those whose status was
changed before. A key is `Inactive` until `UpdateCostAllocationTagsStatus` activates it. The status is recorded only:
`GetTags`, `Tags` filters and `TAG` groups see every tag, activated or not.

## Cost synthesis model

Each Floci service that wants to participate in cost reporting ships a
{@code @ApplicationScoped} bean implementing `ResourceUsageEnumerator`
(in `core/common/`). Cost Explorer auto-discovers these via CDI — adding a new
service with cost data needs zero changes to `CostExplorerService`.

The bundled enumerators cover:

| Service | Priced unit | Source |
|---------|-------------|--------|
| `AmazonEC2` | `BoxUsage:<instanceType>` × hours | `Ec2Service.describeInstances` |
| `AmazonS3` | `TimedStorage-Standard` × GB-month | `S3Service.listBuckets` + `listObjects` |
| `AWSLambda` | `AWS-Lambda-Requests` (zero quantity, catalog only) | `LambdaService.listFunctions` |
| Other Floci services (DDB, SQS, SNS, …) | catalog only, zero quantity | `UnpricedServicesEnumerator` |

Unpriced services emit zero-quantity catalog rows so they remain visible in
`GetDimensionValues SERVICE` responses without contributing billed cost.

## `RECORD_TYPE` semantics

`GROUP_BY=RECORD_TYPE` distinguishes:

| Record type | When emitted |
|-------------|--------------|
| `Usage` | All synthesized usage rows (always present) |
| `Credit` | When `FLOCI_SERVICES_CE_CREDIT_USD_MONTHLY > 0` (see below) |
| `Tax` / `Refund` / `DiscountedUsage` / `SavingsPlan*` | Reserved for future PRs; not currently emitted |

### Synthetic credit injection

Set `FLOCI_SERVICES_CE_CREDIT_USD_MONTHLY` (default `0.0`) to emit a monthly
`Credit` row that offsets `min(creditUsd, monthly Usage cost)`. Useful for
exercising any code path that computes net cost (gross usage − credits) without
having to build credit fixtures by hand.

```yaml
floci:
  services:
    ce:
      credit-usd-monthly: 100.0
```

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_CE_ENABLED` | `true` | Enable or disable the service |
| `FLOCI_SERVICES_CE_CREDIT_USD_MONTHLY` | `0.0` | Synthetic monthly credit, applied as a `Credit` `RECORD_TYPE` row |

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566
export AWS_DEFAULT_REGION=us-east-1
export AWS_ACCESS_KEY_ID=test
export AWS_SECRET_ACCESS_KEY=test

aws ce get-cost-and-usage \
  --time-period Start=2026-01-01,End=2026-02-01 \
  --granularity MONTHLY \
  --metrics UnblendedCost \
  --group-by Type=DIMENSION,Key=SERVICE

aws ce get-dimension-values \
  --time-period Start=2026-01-01,End=2026-02-01 \
  --dimension SERVICE
```

```python
import boto3

ce = boto3.client(
    "ce",
    endpoint_url="http://localhost:4566",
    region_name="us-east-1",
)

resp = ce.get_cost_and_usage(
    TimePeriod={"Start": "2026-01-01", "End": "2026-02-01"},
    Granularity="MONTHLY",
    Metrics=["UnblendedCost"],
    GroupBy=[{"Type": "DIMENSION", "Key": "SERVICE"}],
    Filter={
        "Not": {"Dimensions": {"Key": "SERVICE", "Values": ["AmazonRDS"]}}
    },
)
for result in resp["ResultsByTime"]:
    for group in result["Groups"]:
        print(group["Keys"], group["Metrics"]["UnblendedCost"]["Amount"])
```

## Out of Scope

- Forecasting (`GetCostForecast`, `GetUsageForecast`).
- Right-sizing recommendations (`GetRightsizingRecommendation`).
- Anomaly evaluation and results (`GetAnomalies`), email confirmation, and email/SNS delivery.
- Real Reservation / Savings Plan utilization math — currently zeroed stubs.
- Resource-level granularity beyond what `GetCostAndUsageWithResources` exposes today.
