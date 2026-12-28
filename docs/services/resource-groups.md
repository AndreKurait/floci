# AWS Resource Groups

**Protocol:** REST JSON, signed with `resource-groups`

**Endpoint:** `http://localhost:4566`

Floci supports groups defined by a query for tags or for a CloudFormation stack, and service-configured EC2 capacity reservation pools. This is a separate service from the Resource Groups Tagging API.

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `CreateGroup` | Create a group defined by a query or a capacity reservation pool, with stored tags |
| `ListGroups` | List the groups of the account and Region, with filters and pagination |
| `GetGroupQuery` | Read the resource query of a group |
| `GetGroup` | Read a group by name or ARN |
| `DeleteGroup` | Delete the group and membership, preserving its reservations |
| `GroupResources` | Add verified active reservations to a capacity pool |
| `SearchResources` | List the resources a tag query matches, with pagination |
| `ListGroupResources` | Read a pool's stored membership or the resources a query matches, with scoped pagination |
| `UpdateGroup` | Replace the group's description |
| `UpdateGroupQuery` | Replace the resource query of a tag-query group |
| `GetGroupConfiguration` | Read a capacity pool's service configuration |
| `PutGroupConfiguration` | Attach the capacity-pool configuration to a pool |
| `UngroupResources` | Remove members from a capacity pool |
| `GetTags` | Read the group's tags |
| `Tag` | Add tags to the group |
| `Untag` | Remove tags from the group by key |
| `GetAccountSettings` | Report group lifecycle events as off |
| `UpdateAccountSettings` | Keep group lifecycle events off; turning them on is refused |
<!-- floci:actions:end -->

The standard REST routes are `POST /groups`, `/groups-list`, `/get-group`, `/get-group-query`, `/delete-group`, `/group-resources`, `/list-group-resources`, `/update-group`, `/update-group-query`, `/get-group-configuration`, `/put-group-configuration`, `/ungroup-resources`, `/resources/search`, `/get-account-settings` and `/update-account-settings`. Group tags are read, added and removed with `GET`, `PUT` and `PATCH` on `/resources/{Arn}/tags`. Get, get-query, update, update-query, delete and list-resources also accept the deprecated `GroupName` selector. Supplying both `Group` and `GroupName` is rejected.

With IAM enforcement enabled, signed management operations are checked against their `resource-groups:` actions and the selected group ARN. `ListGroups` and `SearchResources` require an account-wide grant on `*`; group selectors in their bodies cannot change that scope. `ListGroupResources` and `SearchResources` answer a query with the caller's own permissions, so a tag query also needs `tag:GetResources` on `*`, and a stack query `cloudformation:DescribeStacks` and `cloudformation:ListStackResources` on the stack, which the AWS API reference lists among their minimum permissions; a capacity pool's stored members need the group's action alone. Signed S3 requests to buckets with the same names, and to objects named `tags` in a bucket named `resources`, retain S3 routing.

## Tag-query groups

Create a group with a `ResourceQuery` of type `TAG_FILTERS_1_0`:

```bash
aws resource-groups create-group --name dev --endpoint-url http://localhost:4566 \
  --resource-query '{"Type":"TAG_FILTERS_1_0","Query":"{\"ResourceTypeFilters\":[\"AWS::AllSupported\"],\"TagFilters\":[{\"Key\":\"env\",\"Values\":[\"dev\"]}]}"}'
```

The query is stored as sent and returned by `CreateGroup` and `GetGroupQuery`. A group has either a `ResourceQuery` or a `Configuration`; a request carrying both is rejected.

`ListGroupResources` answers the query when it is called: it returns the resources of the caller's account and Region that the Resource Groups Tagging API reports with matching tags. Every tag filter must match; a filter without `Values` matches any value of its key. Membership is never stored, so tagging or untagging a resource changes the next listing.

`ResourceTypeFilters` narrows either kind of query to the types it names; `["AWS::AllSupported"]`, or no list, selects every type. Which types a group can have, and how their ARNs are written, comes from the AWS user guide's [Resource types you can use with AWS Resource Groups and Tag Editor](https://docs.aws.amazon.com/ARG/latest/userguide/supported-resources.html). A member carries its `ResourceType`; it is left out where AWS writes the ARNs of several types alike, or where the guide does not list the type. The `resource-type` filter of `ListGroupResources` narrows one listing further; a type the group's query does not select is refused.

`ListGroups` returns the groups of the caller's account and Region in name order, as both `GroupIdentifiers` and the deprecated `Groups`. `maxResults` (one to fifty) and `nextToken` travel in the query string, as in the AWS model. A token is bound to the account, the Region and the filters it was issued for; using it from another account or Region, or with other filters, returns `BadRequestException`. A `MaxResults` or `NextToken` in the body is not read. The `resource-type` filter matches tag-query groups whose `ResourceTypeFilters` include a value, and `configuration-type` matches groups carrying that configuration type. The `owner`, `display-name` and `criticality` filters are accepted and match nothing, because no stored group carries those properties.

`UpdateGroupQuery` replaces the query of a group, also with one of the other kind, so the next listing answers the new one, and ends the page tokens issued for the one before. `GroupResources`, `UngroupResources`, `GetGroupConfiguration` and `PutGroupConfiguration` on a group with a query, and `GetGroupQuery` and `UpdateGroupQuery` on a capacity pool, answer `BadRequestException`.

## Stack-query groups

A `ResourceQuery` of type `CLOUDFORMATION_STACK_1_0` names a stack by its ARN:

```bash
aws resource-groups create-group --name app --endpoint-url http://localhost:4566 \
  --resource-query '{"Type":"CLOUDFORMATION_STACK_1_0","Query":"{\"ResourceTypeFilters\":[\"AWS::AllSupported\"],\"StackIdentifier\":\"<stack ARN>\"}"}'
```

`ListGroupResources` returns the resources the stack has when it is called, of the types the user guide lists for groups based on a stack. A resource whose type Floci only records and does not make is left out, as is one whose ARN neither its ID nor its attributes tell. When the stack does not exist, or belongs to another account or Region, the answer is empty with `CLOUDFORMATION_STACK_NOT_EXISTING` in `QueryErrors`; for a deleted stack the error is `CLOUDFORMATION_STACK_INACTIVE`.

`SearchResources` answers either kind of query without a group, with the same rules and in pages of one to fifty entries. Its `QueryErrors` is an empty list when there is no error; for a tag query it always is, because AWS defines its codes for CloudFormation stack queries.

## Capacity pools

Create a group with this public AWS service configuration:

```json
[
  {"Type": "AWS::EC2::CapacityReservationPool"},
  {
    "Type": "AWS::ResourceGroups::Generic",
    "Parameters": [
      {"Name": "allowed-resource-types", "Values": ["AWS::EC2::CapacityReservation"]}
    ]
  }
]
```

Groups use the caller's account and region. Their ARNs use the region's AWS partition. Names, descriptions, configuration, creation tags and membership are stored through the normal Floci storage backend.

`GroupResources` accepts one to ten resource ARNs. Each successful member must be an actual active EC2 capacity reservation in the same account, region and partition. RAM-shared reservations are not accepted; reservations must be owned by the group account. Missing, foreign and inactive reservations appear in `Failed`; they are never inserted. Repeated adds preserve one membership. Unexpected EC2 lookup errors remain errors and do not partially change membership.

`ListGroupResources` returns both `Resources.Identifier` and the deprecated `ResourceIdentifiers` representation. It supports the capacity-reservation `resource-type` filter and pages of one to fifty entries. Tokens bind the group generation and filter to an ordered membership snapshot, so later additions do not change an existing traversal. Tokens expire after fifteen minutes without a successful scoped read; the instance retains at most 256 tokens and evicts the least recently used token at capacity. Tokens remain retryable until expiry, eviction, group deletion or emulator restart/reset. Invalid tokens return `BadRequestException`.

`UngroupResources` removes members at once. A resource that is not a member appears in `Failed`; AWS does not document what it returns for one.

`PutGroupConfiguration` accepts the capacity-pool configuration above and keeps the group's members. `GetGroupConfiguration` reports it with the status `UPDATE_COMPLETE`, because the change is immediate.

Deleting a group removes its membership and tokens. It does not cancel or delete the EC2 reservations.

## Descriptions, tags and account settings

`UpdateGroup` replaces a group's description; a request without one changes nothing. `Tag` adds tags to a group, replacing the value of a key it already has, `Untag` removes them by key, and `GetTags` reads what is there. A group holds at most fifty tags.

Group lifecycle events are off. `GetAccountSettings` reports `INACTIVE`, and `UpdateAccountSettings` refuses `ACTIVE` with `BadRequestException`: AWS closed the feature to accounts that had not used it. AWS does not document the error it returns.

## CloudFormation

A stack makes, changes and deletes `AWS::ResourceGroups::Group`. `Ref` returns the name of the group and `Fn::GetAtt` its `Arn`. As the [page of the type](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-resourcegroups-group.html) says, a group without `ResourceQuery` and `Configuration` consists of the stack's own resources, a `ResourceQuery` without `Type` is a stack query, and one without `StackIdentifier` is of the stack that has the group.

A changed `Description`, `ResourceQuery`, `Configuration`, `Tags` or list of `Resources` updates the group where it is; another `Name` makes another group. `Resources` needs a capacity-pool `Configuration`; a reservation that cannot be a member fails the stack operation. An update takes out only the members the template named before. A property the template drops keeps its value, except for tags.

With IAM enforcement enabled, each change needs the right of the request that makes it: `UpdateGroup`, `UpdateGroupQuery`, `PutGroupConfiguration`, `GroupResources`, `UngroupResources`, `Tag` or `Untag`. The rollback of an update needs the right of the requests it makes: `UngroupResources` for members the update grouped, `GroupResources` for those it took out.

## Scope

Tag-sync tasks and `ListGroupingStatuses` are not implemented: they work on application groups, which Floci does not have. Service configurations other than the capacity pool's are not supported. Unsupported queries and configurations are rejected. Membership does not allocate physical capacity. EC2 launches that target the group consume matching available member reservations; the launch preference controls On-Demand fallback. No asynchronous membership transition is simulated: accepted additions complete synchronously and `Pending` is empty.

Group state follows the configured Floci storage mode. Pagination tokens are in memory and are intentionally invalidated by restart/reset.

## Configuration

| Variable | Default | Description |
| --- | --- | --- |
| `FLOCI_SERVICES_RESOURCE_GROUPS_ENABLED` | `true` | Enable the Resource Groups service |
| `FLOCI_STORAGE_SERVICES_RESOURCE_GROUPS_MODE` | global storage mode | Storage mode for groups and membership |
| `FLOCI_STORAGE_SERVICES_RESOURCE_GROUPS_FLUSH_INTERVAL_MS` | `5000` | Storage flush interval |

The public wire contracts and capacity-pool example are documented in the AWS references for
[CreateGroup](https://docs.aws.amazon.com/ARG/latest/APIReference/API_CreateGroup.html),
[ListGroups](https://docs.aws.amazon.com/ARG/latest/APIReference/API_ListGroups.html),
[ResourceQuery](https://docs.aws.amazon.com/ARG/latest/APIReference/API_ResourceQuery.html),
[QueryError](https://docs.aws.amazon.com/ARG/latest/APIReference/API_QueryError.html),
[SearchResources](https://docs.aws.amazon.com/ARG/latest/APIReference/API_SearchResources.html),
[GroupResources](https://docs.aws.amazon.com/ARG/latest/APIReference/API_GroupResources.html), and
[ListGroupResources](https://docs.aws.amazon.com/ARG/latest/APIReference/API_ListGroupResources.html).

Requests use botocore's modeled field, tag-pattern and size constraints; unknown fields are ignored. In the service-configured capacity-pool mode, valid `Criticality`, `Owner` and `DisplayName` values are rejected as unsupported parameters, matching live AWS. Floci also rejects them for groups with a query and in `UpdateGroup`, because it does not store these properties; whether live AWS accepts them there is not verified.
