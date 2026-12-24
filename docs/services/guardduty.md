# GuardDuty

**Protocol:** REST JSON

**Endpoint:** `http://localhost:4566`

Floci implements the GuardDuty detector management lifecycle, organization-configuration
readback, and Malware Protection plans for local SDK, CLI, Terraform and CloudFormation
workflows. Detectors and plans are isolated by account and region and use the configured Floci
storage mode.

## Supported Operations

| Operation | Method and path | Description |
|---|---|---|
| `CreateDetector` | `POST /detector` | Create the account's detector (one per account and region). An enabled detector, here or on `UpdateDetector`, also creates the `AWSServiceRoleForAmazonGuardDuty` service-linked role in IAM when the account has none |
| `GetDetector` | `GET /detector/{detectorId}` | Return detector status, frequency, features, and tags |
| `UpdateDetector` | `POST /detector/{detectorId}` | Update status, frequency, and features |
| `DeleteDetector` | `DELETE /detector/{detectorId}` | Delete the detector |
| `ListDetectors` | `GET /detector` | List detector IDs with pagination |
| `DescribeOrganizationConfiguration` | `GET /detector/{detectorId}/admin` | Return organization auto-enablement configuration |
| `UpdateOrganizationConfiguration` | `POST /detector/{detectorId}/admin` | Update organization auto-enablement configuration |
| `EnableOrganizationAdminAccount` | `POST /admin/enable` | Designate the delegated administrator account |
| `DisableOrganizationAdminAccount` | `POST /admin/disable` | Remove the delegated administrator account |
| `ListOrganizationAdminAccounts` | `GET /admin` | List the delegated administrator account |
| `CreateMembers` | `POST /detector/{detectorId}/member` | Create GuardDuty member accounts for a detector |
| `ListMembers` | `GET /detector/{detectorId}/member` | List detector members with pagination and association filtering |
| `CreateMalwareProtectionPlan` | `POST /malware-protection-plan` | Create a Malware Protection plan for an S3 bucket |
| `GetMalwareProtectionPlan` | `GET /malware-protection-plan/{malwareProtectionPlanId}` | Return a plan's role, protected bucket, actions, status, and tags |
| `UpdateMalwareProtectionPlan` | `PATCH /malware-protection-plan/{malwareProtectionPlanId}` | Update a plan's role, object prefixes, and tagging action |
| `DeleteMalwareProtectionPlan` | `DELETE /malware-protection-plan/{malwareProtectionPlanId}` | Delete a plan |
| `ListMalwareProtectionPlans` | `GET /malware-protection-plan` | List plan ids with pagination |
| `CreatePublishingDestination` | `POST /detector/{detectorId}/publishingDestination` | Create an S3 findings export destination, with tags |
| `DescribePublishingDestination` | `GET /detector/{detectorId}/publishingDestination/{destinationId}` | Return the destination's properties, status and tags |
| `UpdatePublishingDestination` | `POST /detector/{detectorId}/publishingDestination/{destinationId}` | Update the destination ARN or KMS key ARN |
| `DeletePublishingDestination` | `DELETE /detector/{detectorId}/publishingDestination/{destinationId}` | Delete the destination |
| `ListPublishingDestinations` | `GET /detector/{detectorId}/publishingDestination` | List destinations with pagination |
| `CreateFilter` | `POST /detector/{detectorId}/filter` | Create a findings filter; its name is unique in the detector |
| `GetFilter` | `GET /detector/{detectorId}/filter/{filterName}` | Return a filter's criteria, action, rank and tags |
| `UpdateFilter` | `POST /detector/{detectorId}/filter/{filterName}` | Change the settings the request names |
| `DeleteFilter` | `DELETE /detector/{detectorId}/filter/{filterName}` | Delete a filter |
| `ListFilters` | `GET /detector/{detectorId}/filter` | List filter names by rank with pagination |
| `CreateIPSet` | `POST /detector/{detectorId}/ipset` | Create a list of trusted IP addresses, `ACTIVE` or `INACTIVE` at once |
| `GetIPSet` | `GET /detector/{detectorId}/ipset/{ipSetId}` | Return a list's file location, format, status and tags |
| `UpdateIPSet` | `POST /detector/{detectorId}/ipset/{ipSetId}` | Change the name, location or activation |
| `DeleteIPSet` | `DELETE /detector/{detectorId}/ipset/{ipSetId}` | Delete a list |
| `ListIPSets` | `GET /detector/{detectorId}/ipset` | List list IDs with pagination |
| `CreateThreatIntelSet` | `POST /detector/{detectorId}/threatintelset` | Create a list of malicious IP addresses, `ACTIVE` or `INACTIVE` at once |
| `GetThreatIntelSet` | `GET /detector/{detectorId}/threatintelset/{threatIntelSetId}` | Return a list's file location, format, status and tags |
| `UpdateThreatIntelSet` | `POST /detector/{detectorId}/threatintelset/{threatIntelSetId}` | Change the name, location or activation |
| `DeleteThreatIntelSet` | `DELETE /detector/{detectorId}/threatintelset/{threatIntelSetId}` | Delete a list |
| `ListThreatIntelSets` | `GET /detector/{detectorId}/threatintelset` | List list IDs with pagination |
| `CreateTrustedEntitySet` | `POST /detector/{detectorId}/trustedentityset` | Create a list of trusted IP addresses and domains, `ACTIVE` or `INACTIVE` at once |
| `GetTrustedEntitySet` | `GET /detector/{detectorId}/trustedentityset/{trustedEntitySetId}` | Return a list's file location, format, status and tags |
| `UpdateTrustedEntitySet` | `POST /detector/{detectorId}/trustedentityset/{trustedEntitySetId}` | Change the name, location or activation |
| `DeleteTrustedEntitySet` | `DELETE /detector/{detectorId}/trustedentityset/{trustedEntitySetId}` | Delete a list |
| `ListTrustedEntitySets` | `GET /detector/{detectorId}/trustedentityset` | List list IDs with pagination |
| `CreateThreatEntitySet` | `POST /detector/{detectorId}/threatentityset` | Create a list of malicious IP addresses and domains, `ACTIVE` or `INACTIVE` at once |
| `GetThreatEntitySet` | `GET /detector/{detectorId}/threatentityset/{threatEntitySetId}` | Return a list's file location, format, status and tags |
| `UpdateThreatEntitySet` | `POST /detector/{detectorId}/threatentityset/{threatEntitySetId}` | Change the name, location or activation |
| `DeleteThreatEntitySet` | `DELETE /detector/{detectorId}/threatentityset/{threatEntitySetId}` | Delete a list |
| `ListThreatEntitySets` | `GET /detector/{detectorId}/threatentityset` | List list IDs with pagination |
| `TagResource` | `POST /tags/{resourceArn}` | Add tags to a detector, its filter, list or publishing destination, or a Malware Protection plan |
| `UntagResource` | `DELETE /tags/{resourceArn}` | Remove tags from a detector, its filter, list or publishing destination, or a Malware Protection plan |
| `ListTagsForResource` | `GET /tags/{resourceArn}` | List the tags of a detector, its filter, list or publishing destination, or a Malware Protection plan |

Feature lists and each feature's `additionalConfiguration` list are returned in the order
they were submitted, so Terraform's ordered list blocks re-plan cleanly. A missing detector
is reported as `BadRequestException` with the exact message the Terraform AWS provider
matches for not-found detection, mirroring AWS.

## Malware Protection plans

Plans are management plane only. Floci stores the plan and answers the five operations above, and
`AWS::GuardDuty::MalwareProtectionPlan` is provisioned from CloudFormation (`Ref` and
`Fn::GetAtt MalwareProtectionPlanId` are the plan id; `Arn`, `CreatedAt`, `Status` and
`StatusReasons` are also set). No object is scanned, no `GuardDutyMalwareScanStatus` tag is written,
and no scan-result event is published, so a plan stays `ACTIVE` with no status reasons.

A bucket has at most one plan per account and region: a second `CreateMalwareProtectionPlan` for
the same bucket fails with `ConflictException`, unless it repeats the earlier request's
`clientToken`, which returns the existing plan. The bucket cannot be changed on an existing plan;
`UpdateMalwareProtectionPlan` changes the role, object prefixes (at most 5), and the tagging action.

The role must be an IAM role ARN. An update is applied all-or-nothing: if any supplied field is invalid, none of them are stored.
`ListMalwareProtectionPlans` returns up to 100 ids per page, and its `nextToken` survives plans being created or deleted between pages. In a CloudFormation stack, dropping `ObjectPrefixes` or `Actions` from the template clears them on the plan, and a failed stack update restores the plan's previous role, prefixes, tagging action and tags.

Plan tag keys follow GuardDuty's `TagKey` pattern (no `aws:` prefix, no spaces), and the tag
routes accept a plan's ARN only when it matches the stored plan's exactly, account and partition
included. The plan routes are served only to requests signed for `guardduty`, by the `Authorization`
header or the `X-Amz-Credential` query parameter, so a path-style S3 request for a bucket named
`malware-protection-plan` still reaches S3.

## Publishing destinations

Publishing destinations report `PUBLISHING` as soon as they are created: Floci does not
verify the bucket or key, and no findings are exported to it.

## Filters and lists

A detector's filters, trusted IP lists, threat lists and entity lists are management plane only. Floci makes no
findings, so a filter archives nothing, and the file of a list is not read or checked. Filters and lists are deleted
with their detector.

- A filter without a `rank` comes after the ones the detector has. Other filters keep their rank when one is made or
  changed.
- A repeated `clientToken` returns the filter or list the first request made.
- The number of filters and lists is not limited.

A stack makes `AWS::GuardDuty::Filter`, `IPSet`, `ThreatIntelSet`, `TrustedEntitySet` and `ThreatEntitySet`. `Ref`
returns a filter's name or a list's ID. Settings and tags change in place, and a setting that the template drops stays.
With IAM enforcement on, each request is checked on the filter or list it is about. `s3:GetObject` on a list's file and
`iam:PutRolePolicy` on GuardDuty's service-linked role are not asked for.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_GUARDDUTY_ENABLED` | `true` | Enable or disable GuardDuty |
| `FLOCI_STORAGE_SERVICES_GUARDDUTY_MODE` | *(inherits global)* | Optional GuardDuty storage-mode override |
| `FLOCI_STORAGE_SERVICES_GUARDDUTY_FLUSH_INTERVAL_MS` | `5000` | Hybrid storage flush interval in milliseconds |

Unless a GuardDuty-specific override is set, detector state follows the global
`FLOCI_STORAGE_MODE` setting. Persistent, hybrid, and write-ahead-log modes restore
detectors across restarts.

## Example

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

DETECTOR_ID=$(aws guardduty create-detector \
  --enable \
  --finding-publishing-frequency SIX_HOURS \
  --tags env=local \
  --query DetectorId --output text)

aws guardduty get-detector --detector-id "$DETECTOR_ID"
aws guardduty list-detectors

aws guardduty update-organization-configuration \
  --detector-id "$DETECTOR_ID" \
  --auto-enable-organization-members ALL
aws guardduty describe-organization-configuration --detector-id "$DETECTOR_ID"

aws guardduty delete-detector --detector-id "$DETECTOR_ID"
```

## Current Scope

- Detector status, finding-publishing frequency, features (including
  `additionalConfiguration` sub-features), tags, and timestamps are modeled.
- Organization semantics are readback-only. Floci has no Organizations service, so
  `adminAccountId` membership is not validated, delegated-administrator permissions are not
  enforced on the organization endpoints, and auto-enablement is never fanned out to member
  accounts. Organization configuration is stored per calling account and echoed back as
  submitted — sufficient for Terraform's `aws_guardduty_organization_configuration`,
  `aws_guardduty_organization_configuration_feature`, and
  `aws_guardduty_organization_admin_account` resources in a single-account workflow.
- No findings are generated: detection, malware scans, and the findings APIs
  (`ListFindings`, `GetFindings`) are not implemented.
- Member creation and listing are implemented. Invitation and coverage APIs are not implemented.
- A stack makes `AWS::GuardDuty::Detector`, `Member` and `PublishingDestination` besides `MalwareProtectionPlan`. An
  account has one detector in a Region, so a second one fails the stack. A detector's `DataSources` turn on the
  features that [replaced them](https://docs.aws.amazon.com/guardduty/latest/ug/guardduty-feature-object-api-changes-march2023.html).
  A member with the `Status` `Invited` stays invited: no invitation is sent, and nothing can accept it.
- The deprecated `dataSources` request/response structures are not modeled; the Terraform
  provider treats their absence as "not configured".
