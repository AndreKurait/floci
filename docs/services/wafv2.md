# WAF v2

**Protocol:** JSON 1.1
**Endpoint:** `http://localhost:4566/`
**Target prefix:** `X-Amz-Target: AWSWAF_20190729.*`

Floci emulates the AWS WAF v2 management API. Web ACLs, IP sets, regex pattern sets, rule groups, logging configurations, permission policies, tags, and resource associations are persisted in Floci's storage backend. Floci does not inspect or filter live traffic — this surface lets you create, read, update, and delete WAF resources and validate IaC (CloudFormation/CDK/Terraform) locally.

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `CreateWebACL` | Creates a web ACL |
| `GetWebACL` | Returns a web ACL by ARN or by name, scope and ID. ARN takes precedence. |
| `UpdateWebACL` | Updates a web ACL (requires the current `LockToken`) |
| `DeleteWebACL` | Deletes a web ACL |
| `ListWebACLs` | Lists web ACLs for a scope |
| `CreateIPSet` | Creates an IP set |
| `GetIPSet` | Returns an IP set |
| `UpdateIPSet` | Updates an IP set |
| `DeleteIPSet` | Deletes an IP set |
| `ListIPSets` | Lists IP sets for a scope |
| `CreateRegexPatternSet` | Creates a regex pattern set |
| `GetRegexPatternSet` | Returns a regex pattern set |
| `UpdateRegexPatternSet` | Updates a regex pattern set |
| `DeleteRegexPatternSet` | Deletes a regex pattern set |
| `ListRegexPatternSets` | Lists regex pattern sets for a scope |
| `CreateRuleGroup` | Creates a rule group |
| `GetRuleGroup` | Returns a rule group by ARN or by name, scope and ID |
| `UpdateRuleGroup` | Updates a rule group |
| `DeleteRuleGroup` | Deletes a rule group |
| `ListRuleGroups` | Lists rule groups for a scope |
| `CheckCapacity` | Returns the WCU capacity required for a set of rules |
| `AssociateWebACL` | Associates a web ACL with a resource |
| `DisassociateWebACL` | Removes a web ACL association from a resource |
| `GetWebACLForResource` | Returns the web ACL associated with a resource |
| `ListResourcesForWebACL` | Lists resources associated with a web ACL |
| `PutLoggingConfiguration` | Sets the logging configuration for a web ACL |
| `GetLoggingConfiguration` | Returns the logging configuration for a web ACL |
| `DeleteLoggingConfiguration` | Removes a logging configuration |
| `ListLoggingConfigurations` | Lists logging configurations for a scope |
| `PutPermissionPolicy` | Attaches an IAM-style policy to a rule group |
| `GetPermissionPolicy` | Returns the policy attached to a rule group |
| `DeletePermissionPolicy` | Removes the policy from a rule group |
| `CreateAPIKey` | Creates an API key for the CAPTCHA JavaScript API, or returns the one its token domains already have |
| `GetDecryptedAPIKey` | Returns the token domains of an API key |
| `DeleteAPIKey` | Deletes an API key |
| `ListAPIKeys` | Lists the API keys for a scope |
| `TagResource` | Adds tags to a WAF resource |
| `UntagResource` | Removes tags from a WAF resource |
| `ListTagsForResource` | Lists tags for a WAF resource |
<!-- floci:actions:end -->

With IAM enforcement on, each action is checked on the resources the AWS [Service Authorization
Reference](https://docs.aws.amazon.com/service-authorization/latest/reference/list_awswafv2.html)
lists for it, read from the request: a web ACL, IP set, regex pattern set or rule group by
the ARN member a request gives (`ARN`, `ResourceARN`, `ResourceArn`, `WebACLArn`), or by its `Scope`,
`Name` and `Id`, as `arn:aws:wafv2:<region>:<account>:regional/webacl/<name>/<id>`, the scope as
[the ARNs spell it](https://docs.aws.amazon.com/waf/latest/developerguide/security_iam_service-with-iam.html)
(`regional`, or `global` for `CLOUDFRONT`). What a create makes has no ID yet: it is checked on
`<scope>/<type>/<name>/*`.

`CreateWebACL`, `UpdateWebACL`, `CreateRuleGroup` and `UpdateRuleGroup` are also checked on each IP set,
regex pattern set and rule group whose ARN the rules give, in nested statements too, so a caller needs
the action on these as well as on the web ACL or rule group. A web ACL with a
`ManagedRuleGroupStatement` needs it on `<scope>/managedruleset/*/*`: the customers of a vendor see
[its managed rule sets as managed rule groups](https://docs.aws.amazon.com/waf/latest/APIReference/API_PutManagedRuleSetVersions.html),
and the request gives no ID of one. A stack's `AWS::WAFv2::WebACL` and `AWS::WAFv2::RuleGroup` need
the same. The rollback of a stack's update needs `wafv2:UntagResource` for a tag the update added
and `wafv2:TagResource` for one it changed or removed. An `aws:ResourceTag` condition reads the tags
Floci keeps on the web ACL, IP set, regex pattern set or rule group.

`AssociateWebACL`, `DisassociateWebACL`, `GetWebACLForResource` and `ListResourcesForWebACL` also need the
action of the resource's own service that the AWS WAF Developer Guide lists for them, such as
`cognito-idp:AssociateWebACL` on the user pool. Where the guide has an old and a new permission setting,
either will do: `elasticloadbalancing:SetWebACL` or `elasticloadbalancing:CreateWebACLAssociation`. A web
ACL for an [Amplify app](amplify.md) needs `wafv2:PutPermissionPolicy` and `wafv2:GetPermissionPolicy` on
the web ACL too. Not checked, as the request does not name the resource: `wafv2:GetWebACL` for
`GetWebACLForResource`, and what `ListResourcesForWebACL` needs on user pools, App Runner services and
Verified Access instances.

## Scope

WAF v2 resources are partitioned by `Scope`: `REGIONAL` (ALB, API Gateway, AppSync) or `CLOUDFRONT`. For `aws wafv2 get-web-acl` and `aws wafv2 get-rule-group`, use either `--arn` alone or `--name`, `--scope` and `--id` together. Commands such as `aws wafv2 get-permission-policy` take `--resource-arn` and do not accept `--scope`.

`CLOUDFRONT`-scoped requests, and stacks with `CLOUDFRONT`-scoped resources, [have to be sent to](https://docs.aws.amazon.com/waf/latest/APIReference/API_CreateWebACL.html) `us-east-1`; any other Region answers `WAFInvalidParameterException`, as on AWS. The `CLOUDFRONT` scope exists only where CloudFront does, the commercial and China partitions; elsewhere it is a `WAFInvalidParameterException`. In China, where AWS WAF is [not available for CloudFront](https://docs.amazonaws.cn/en_us/aws/latest/userguide/cloudfront.html), Floci still serves the scope, in `cn-northwest-1`. See [AWS Partitions](../configuration/partitions.md).

An [Amplify app](amplify.md) takes only a `CLOUDFRONT` web ACL, whichever Region the app is in: `AssociateWebACL` refuses a `REGIONAL` one with `WAFInvalidParameterException`.

## IP set addresses

`CreateIPSet` and `UpdateIPSet` require every entry in `Addresses` to be in CIDR notation matching the set's `IPAddressVersion`: an IPv4 address with a `/1`-`/32` prefix, or an IPv6 address with a `/1`-`/128` prefix (a `/0` prefix is rejected, matching AWS). A bare address with no prefix, a prefix outside that range, or an address that does not match the declared `IPAddressVersion` is rejected with `WAFInvalidParameterException`.

## Deleting a referenced resource

`DeleteIPSet`, `DeleteRegexPatternSet` and `DeleteRuleGroup` answer `WAFAssociatedItemException` while a rule of a web ACL or rule group in the account references the resource. Remove the rule, or delete the web ACL or rule group that holds it, and delete again.

## Resource names

When you specify a `Name` for a web ACL, IP set, regex pattern set or rule group, use 1-128 letters, digits, underscores or hyphens. Any other name is rejected with `WAFInvalidParameterException`, its `Field` naming the resource type (`WEB_ACL`, `IP_SET`, `REGEX_PATTERN_SET` or `RULE_GROUP`). The constraint is read from the AWS model, vendored by `tools/aws/regen_wafv2_shapes.py`. A resource that an earlier version of Floci stored under another name can still be read, updated and deleted.

## Tags

Every WAF v2 resource accepts at most 50 tags. `TagResource`, `CreateWebACL`, `CreateIPSet`, `CreateRegexPatternSet` and `CreateRuleGroup` reject a request that would leave the resource with more than 50 tags with `WAFLimitsExceededException`; overwriting an existing key does not count toward the limit. Tag keys must be 1-128 characters and values 0-256 characters, both limited to letters, numbers, spaces and `_ . : / = + - @`. An invalid key or value is rejected with `WAFInvalidParameterException` (`Field: TAGS`, or `TAG_KEYS` for `UntagResource`).

## CAPTCHA API keys

[CAPTCHA API keys](https://docs.aws.amazon.com/waf/latest/developerguide/waf-js-captcha-api-key.html) are kept per Region and scope. As on AWS, a set of token domains has one key, so `CreateAPIKey` with the same domains in any order returns it again, a key holds up to 5 domains and returns them sorted, and a string that was never a key is `WAFInvalidParameterException` while a deleted key is `WAFNonexistentItemException`. AWS also limits the size of the encrypted key and refuses a single domain of 253 characters; Floci refuses domains that add up to 253 characters or more, since AWS does not document the exact size. A public suffix such as `co.uk`, which AWS refuses, is accepted. `ListAPIKeys` lists the oldest key first. Its `ApplicationIntegrationURL` has the form AWS gives it, but Floci serves no CAPTCHA script, so nothing checks a key against a page's domain.

## CloudFormation

[`AWS::WAFv2::RuleGroup`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-wafv2-rulegroup.html)
and [`AWS::WAFv2::RegexPatternSet`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-wafv2-regexpatternset.html)
update in place, except that a new `Name` or `Scope` replaces the resource. An update writes the template's whole rule
group or set, so a property the template no longer has is gone. A rule group keeps the `Capacity` it was created with,
which AWS's page says can't be changed. `AvailableLabels` and `ConsumedLabels` are ignored.

The rules of a web ACL or rule group in a template differ from those of the WAF API in the name `Arn` for the resource a
statement refers to, and in [`SearchString`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-properties-wafv2-webacl-bytematchstatement.html),
which a template gives as plain text, or encoded as `SearchStringBase64`. `GetWebACL` and `GetRuleGroup` return them as
`ARN` and as a base64-encoded `SearchString`.

## Example

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

# Create an IP set
aws wafv2 create-ip-set \
  --name blocklist --scope REGIONAL \
  --ip-address-version IPV4 \
  --addresses 192.0.2.0/24

# Create a web ACL that allows by default
aws wafv2 create-web-acl \
  --name demo-acl --scope REGIONAL \
  --default-action Allow={} \
  --visibility-config SampledRequestsEnabled=true,CloudWatchMetricsEnabled=true,MetricName=demo

aws wafv2 list-web-acls --scope REGIONAL
```
