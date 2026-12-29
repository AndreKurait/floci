# AWS Security Hub

**Protocol:** REST JSON

**Endpoint:** `http://localhost:4566`

Floci implements the AWS Security Hub CSPM organization and central-configuration surfaces used by local security-governance workflows.

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `ListOrganizationAdminAccounts` | - |
| `EnableOrganizationAdminAccount` | - |
| `DisableOrganizationAdminAccount` | Removes the delegated administrator; only the management account may call it. The former administrator keeps Security Hub, and its organization members become `Removed` |
| `GetMembers` | Returns the named members whatever their status; an account that is not a member is listed in `UnprocessedAccounts` |
| `DisassociateMembers` | Sets the named members to `Removed`; an account that is not a member is `ResourceNotFoundException`, and then none of the batch changes |
| `DeleteMembers` | Deletes invited members; an organization account or a non member is listed in `UnprocessedAccounts`, since AWS allows only disassociating organization accounts |
| `DescribeHub` | - |
| `EnableSecurityHub` | - |
| `UpdateSecurityHubConfiguration` | - |
| `DisableSecurityHub` | - |
| `DescribeStandards` | Lists the standards Security Hub offers: CIS 1.2.0, 1.4.0, 3.0.0 and 5.0.0, AFSBP, NIST 800-53 Rev5, PCI DSS 3.2.1 and 4.0.1, and the resource tagging standard |
| `BatchEnableStandards` | Subscribes standards (`READY` at once); an unknown standards ARN is `InvalidInputException`, a disabled hub `InvalidAccessException`. `EnableSecurityHub` subscribes AFSBP and CIS 1.2.0 unless `EnableDefaultStandards` is false |
| `BatchDisableStandards` | Removes subscriptions, answered as `DELETING`; an unknown one is `ResourceNotFoundException`, and then none of the batch is removed |
| `GetEnabledStandards` | Lists subscriptions, all or the named ones. Controls and findings are not evaluated |
| `BatchImportFindings` | Imports up to 100 ASFF findings for the caller's default product, with per-finding failures |
| `BatchUpdateFindings` | Sets what a customer says of up to 100 findings, with per-finding failures |
| `GetFindings` | Reads imported findings, filtered by any attribute AWS offers and sorted |
| `CreateInsight` | Saves filters and the attribute their findings are grouped by |
| `GetInsights` | Lists the custom insights, all or the named ones; an unknown one is `ResourceNotFoundException`. Managed insights are not implemented |
| `GetInsightResults` | Counts the findings the insight matches by the values of its attribute, up to 100, the most frequent first; an unknown insight is `InvalidInputException` |
| `UpdateInsight` | Changes what the request gives |
| `DeleteInsight` | - |
| `CreateActionTarget` | Makes a custom action under an ID of up to 20 alphanumeric characters |
| `DescribeActionTargets` | Lists the custom actions, all or the named ones; an unknown one is left out |
| `UpdateActionTarget` | - |
| `DeleteActionTarget` | - |
| `CreateAutomationRule` | Makes a rule that updates the findings it matches, up to 100 in a Region; only an administrator account or one without an administrator may |
| `ListAutomationRules` | Lists the rules without their criteria and actions |
| `BatchGetAutomationRules` | Returns the named rules; one that does not exist is listed in `UnprocessedAutomationRules` |
| `BatchUpdateAutomationRules` | Changes what each item gives, none of them if one is invalid |
| `BatchDeleteAutomationRules` | Deletes the named rules |
| `ListFindingAggregators` | - |
| `CreateFindingAggregator` | - |
| `GetFindingAggregator` | - |
| `UpdateFindingAggregator` | - |
| `DeleteFindingAggregator` | - |
| `DescribeOrganizationConfiguration` | - |
| `UpdateOrganizationConfiguration` | - |
| `ListConfigurationPolicies` | - |
| `CreateConfigurationPolicy` | - |
| `GetConfigurationPolicy` | - |
| `UpdateConfigurationPolicy` | - |
| `DeleteConfigurationPolicy` | - |
| `GetConfigurationPolicyAssociation` | - |
| `StartConfigurationPolicyAssociation` | - |
| `StartConfigurationPolicyDisassociation` | - |
| `ListConfigurationPolicyAssociations` | - |
| `CreateMembers` | Adds up to 50 accounts. The delegated administrator's organization accounts become `Enabled` at once, with Security Hub and its default standards enabled for them; other accounts are `Created` |
| `ListMembers` | Lists `Enabled` members, or every member with `OnlyAssociated=false`, in account order with up to 50 per page |
| `ListTagsForResource` | - |
| `TagResource` | - |
| `UntagResource` | - |
<!-- floci:actions:end -->

## Supported behavior

The supported surface includes Security Hub CSPM enablement and configuration, delegated administrator management, finding aggregators, organization configuration, configuration policies, policy associations, and resource tags.

`EnableOrganizationAdminAccount` supports the AWS `SecurityHub` and `SecurityHubV2` feature values. Legacy `SecurityHub` delegation enables Security Hub CSPM for the delegated administrator in the current Region, matching AWS organization behavior.

Member accounts follow the AWS organization model. `CreateMembers` from the delegated `SecurityHub` administrator adds an account of the same organization as an `Enabled` member, without an invitation, and enables Security Hub CSPM with its default standards in that account unless it is already enabled. The organization management account is the exception: it must enable Security Hub CSPM itself, and until it does it is reported in `UnprocessedAccounts`. Any other account is added as `Created`; `InviteMembers` and the member side of invitations are not implemented. `CreateMembers` on a `Removed` member adds it again.

`POST /members` and `GET /members` are shared with Macie, which serves `CreateMember` and `ListMembers` at the same paths. Floci routes each request by the service in its SigV4 credential scope; an unsigned request reaches Macie, as before.

Finding aggregators support `ALL_REGIONS`, `ALL_REGIONS_EXCEPT_SPECIFIED`, `SPECIFIED_REGIONS`, and `NO_REGIONS`. `GetFindingAggregator` accepts the complete finding-aggregator ARN carried in the greedy AWS REST path.

`BatchImportFindings` stores findings in the requested Region and reports invalid items individually. `GetFindings` reads findings from that Region, with up to ten [filters](https://docs.aws.amazon.com/securityhub/1.0/APIReference/API_AwsSecurityFindingFilters.html) and in the order of `SortCriteria`. Several filters of one attribute go together as [`StringFilter`](https://docs.aws.amazon.com/securityhub/1.0/APIReference/API_StringFilter.html) and [`MapFilter`](https://docs.aws.amazon.com/securityhub/1.0/APIReference/API_MapFilter.html) say. Where AWS's pages say nothing, a finding without the attribute matches no filter except one of a map that excludes a value and comes last in the order, `SeverityLabel` is ordered by severity, and `Keyword` finds a word anywhere in the finding, whatever its letter case. Cross-Region aggregation of findings is not implemented.

[`BatchUpdateFindings`](https://docs.aws.amazon.com/securityhub/latest/userguide/finding-update-batchupdatefindings.html) sets a finding's confidence, criticality, note, related findings, severity, types, user-defined fields, verification state and workflow status, each replacing what the finding had, and leaves its `UpdatedAt`. A severity given by its label alone gets that label's number, and the other way round. The provider's next import no longer changes a confidence, criticality, severity, list of related findings or list of types set this way, only its own values in [`FindingProviderFields`](https://docs.aws.amazon.com/securityhub/latest/userguide/finding-update-batchimportfindings.html). An import that makes an archived finding active, or a passed one fail, turns a [workflow status](https://docs.aws.amazon.com/securityhub/1.0/APIReference/API_Workflow.html) of `NOTIFIED` or `RESOLVED` into `NEW`. Of a finding named twice in one request, the first is updated and the second reported. With IAM enforcement on, `securityhub:ASFFSyntaxPath/<field>` limits the fields and values a caller may set.

The delegated `SecurityHub` administrator [views and updates](https://docs.aws.amazon.com/securityhub/latest/userguide/securityhub-accounts-allowed-actions.html) the findings of its `Enabled` members in the same Region along with its own, as long as they belong to its organization and have Security Hub on. A member sees its own.

A [custom insight](https://docs.aws.amazon.com/securityhub/latest/userguide/securityhub-insights-view-take-action.html) counts the findings its account sees, a member's among those of its administrator. A finding with several resources counts for each of them, whichever its filters name, and one without the insight's attribute for none. An account has up to 100 insights and 50 [custom actions](https://docs.aws.amazon.com/securityhub/latest/userguide/securityhub-cwe-custom-actions.html) in a Region. No API call sends findings to a custom action, only AWS's console does, so none gets an event.

[Automation rules](https://docs.aws.amazon.com/securityhub/latest/userguide/automation-rules.html) update the findings `BatchImportFindings` adds or changes, those of the administrator's members included. They look at a finding as its provider gives it, with the company, product and workflow status Security Hub fills in, not at what `BatchUpdateFindings` or another rule set. The lowest `RuleOrder` applies first, then the rule updated first, up to a terminal one that matches. Not filled in are the account's name and the tags of the finding's resources, so a rule matches these only if the provider gives them. A rule's action counts as an update by the customer, which a later import without a matching rule leaves in place, as AWS's pages don't say what becomes of it.

Each finding an import or an update adds or changes goes to the default EventBridge bus of its account, and of its administrator, in its Region as a [`Security Hub Findings - Imported`](https://docs.aws.amazon.com/securityhub/latest/userguide/securityhub-cwe-event-formats.html) event.

Central organization configuration models asynchronous convergence. Changing to `CENTRAL` first reports organization status `PENDING`; a subsequent poll converges to `ENABLED`. Central configuration forces `AutoEnable` to `false` and `AutoEnableStandards` to `NONE`, as AWS does in the home and linked Regions. Configuration-policy association behaves similarly with `PENDING` followed by `SUCCESS`. Disassociation is represented as a pending transition before the association disappears.

Automation-rule, configuration-policy, and hub tags are persisted and returned through the shared Security Hub tagging routes. Tag keys and values use the AWS Security Hub constraints, including the reserved `aws:` prefix restriction.

`DisableSecurityHub` turns the hub off, and its settings, tags and enabled standards end with it; imported findings stay. `DeleteConfigurationPolicy` refuses a policy that a target still has.

## CloudFormation

A stack makes [`AWS::SecurityHub::Hub`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-securityhub-hub.html), [`Standard`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-securityhub-standard.html), [`FindingAggregator`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-securityhub-findingaggregator.html), [`DelegatedAdmin`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-securityhub-delegatedadmin.html), [`OrganizationConfiguration`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-securityhub-organizationconfiguration.html), [`ConfigurationPolicy`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-securityhub-configurationpolicy.html), [`PolicyAssociation`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-securityhub-policyassociation.html), [`Insight`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-securityhub-insight.html), [`ActionTarget`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-securityhub-actiontarget.html) and [`AutomationRule`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-securityhub-automationrule.html).

- What the account has already fails the stack, so a `Standard` of the defaults needs a hub with `EnableDefaultStandards: false`. The organization's configuration is always there: a stack takes it over, a rollback puts back what it was, and a delete leaves local configuration that enables Security Hub in no new account.
- `EnableDefaultStandards` counts only when the hub is made. `DisabledStandardsControls` is ignored, as controls are not evaluated.
- With IAM enforcement on, `DelegatedAdmin`, `OrganizationConfiguration` and `PolicyAssociation`, which act on other accounts, need the permission of the direct calls for the stack's role, or for who runs the stack operation.
- The other `AWS::SecurityHub` types do nothing yet.

## AWS-compatible failures

Floci validates administrator account IDs and features, finding-aggregator modes and Region lists, central-configuration input, policy names and documents, target identifiers, tags, and association state. Deterministic failures use AWS-modeled errors, including `InvalidInputException`, `InvalidAccessException`, `ResourceNotFoundException`, `ResourceConflictException`, and `LimitExceededException`.

AWS also defines provider-side `InternalException` and rate-limit failures. Floci does not inject those failures without a request or local state condition that causes them.

See the [AWS Security Hub API Reference](https://docs.aws.amazon.com/securityhub/1.0/APIReference/Welcome.html).

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_SECURITYHUB_ENABLED` | `true` | Enable or disable AWS Security Hub CSPM |
