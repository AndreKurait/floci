# CloudFront

CloudFront management-plane and local content-delivery emulation. Supports distribution lifecycle,
cache policies, origin request policies, response headers policies, origin access controls, origin
access identities, VPC origins, public keys, trusted key groups, CloudFront Functions, key value stores, invalidations,
tagging, and viewer delivery from S3 or custom origins for every CloudFront viewer method (GET, HEAD,
OPTIONS, POST, PUT, PATCH and DELETE).

**Protocol:** REST XML
**API version:** `2020-05-31`
**Endpoint prefix:** `cloudfront`
**Namespace:** `http://cloudfront.amazonaws.com/doc/2020-05-31/`
**Global service** — ARNs contain no region segment.

## Supported Operations

### Distributions

| Operation | Method | Path |
|---|---|---|
| `CreateDistribution` | POST | `/2020-05-31/distribution` |
| `CreateDistributionWithTags` | POST | `/2020-05-31/distribution?WithTags` |
| `GetDistribution` | GET | `/2020-05-31/distribution/{Id}` |
| `GetDistributionConfig` | GET | `/2020-05-31/distribution/{Id}/config` |
| `UpdateDistribution` | PUT | `/2020-05-31/distribution/{Id}/config` |
| `DeleteDistribution` | DELETE | `/2020-05-31/distribution/{Id}` |
| `ListDistributions` | GET | `/2020-05-31/distribution` |
| `ListDistributionsByConnectionMode` | GET | `/2020-05-31/distributionsByConnectionMode/{ConnectionMode}` |
| `AssociateAlias` | PUT | `/2020-05-31/distribution/{TargetDistributionId}/associate-alias` |

### Connection Groups

Multi-tenant distributions (`ConnectionMode: tenant-only`) are served through a connection group.
The account's default group is created automatically with the first `tenant-only` distribution, as
the [Developer Guide](https://docs.aws.amazon.com/AmazonCloudFront/latest/DeveloperGuide/custom-connection-group.html)
documents, and it can never be deleted. A group is addressable by its id, name or ARN wherever the
API takes an `Identifier`.

| Operation | Method | Path |
|---|---|---|
| `CreateConnectionGroup` | POST | `/2020-05-31/connection-group` |
| `GetConnectionGroup` | GET | `/2020-05-31/connection-group/{Identifier}` |
| `GetConnectionGroupByRoutingEndpoint` | GET | `/2020-05-31/connection-group?RoutingEndpoint` |
| `UpdateConnectionGroup` | PUT | `/2020-05-31/connection-group/{Id}` |
| `DeleteConnectionGroup` | DELETE | `/2020-05-31/connection-group/{Id}` |
| `ListConnectionGroups` | POST | `/2020-05-31/connection-groups` |

`CreateConnectionGroup` requires a unique `Name` and answers `EntityAlreadyExists` otherwise. A
connection group's `RoutingEndpoint` reads like a distribution's domain name and is derived from
the partition's DNS suffix. `UpdateConnectionGroup` and `DeleteConnectionGroup` require `If-Match`
and answer `InvalidIfMatchVersion` without it, `PreconditionFailed` on a stale value, and
`ResourceNotDisabled` on a delete of a group that is still enabled. `ListConnectionGroups` takes
`Marker`, `MaxItems` and an optional `AssociationFilter.AnycastIpListId`, and returns
`ConnectionGroupSummary` items carrying the group's `ETag`.

### Distribution Tenants

A distribution tenant is a customer of a multi-tenant distribution: it carries its own domains, a
connection group, and optional parameters and customizations, and may ask CloudFront for a managed
certificate. Viewer requests for a tenant's domains are served by its distribution, as set out below.

| Operation | Method | Path |
|---|---|---|
| `CreateDistributionTenant` | POST | `/2020-05-31/distribution-tenant` |
| `GetDistributionTenant` | GET | `/2020-05-31/distribution-tenant/{Identifier}` |
| `GetDistributionTenantByDomain` | GET | `/2020-05-31/distribution-tenant?domain` |
| `UpdateDistributionTenant` | PUT | `/2020-05-31/distribution-tenant/{Id}` |
| `DeleteDistributionTenant` | DELETE | `/2020-05-31/distribution-tenant/{Id}` |
| `ListDistributionTenants` | POST | `/2020-05-31/distribution-tenants` |
| `ListDistributionTenantsByCustomization` | POST | `/2020-05-31/distribution-tenants-by-customization` |
| `AssociateDistributionTenantWebACL` | PUT | `/2020-05-31/distribution-tenant/{Id}/associate-web-acl` |
| `DisassociateDistributionTenantWebACL` | PUT | `/2020-05-31/distribution-tenant/{Id}/disassociate-web-acl` |
| `CreateInvalidationForDistributionTenant` | POST | `/2020-05-31/distribution-tenant/{Id}/invalidation` |
| `GetInvalidationForDistributionTenant` | GET | `/2020-05-31/distribution-tenant/{DistributionTenantId}/invalidation/{Id}` |
| `ListInvalidationsForDistributionTenant` | GET | `/2020-05-31/distribution-tenant/{Id}/invalidation` |
| `GetManagedCertificateDetails` | GET | `/2020-05-31/managed-certificate/{Identifier}` |
| `VerifyDnsConfiguration` | POST | `/2020-05-31/verify-dns-configuration` |
| `ListDomainConflicts` | POST | `/2020-05-31/domain-conflicts` |

The service model does not spell every outcome out, so these are Floci's readings of it:

- `DistributionId` must name an existing distribution (`EntityNotFound` otherwise) whose
  configuration has `ConnectionMode: tenant-only`. The model declares no code for a standard
  distribution, so it is answered with `InvalidArgument`. A disabled distribution takes no new
  tenant until it is enabled: AWS answers `InvalidAssociation` 409 ("The specified multi-tenant
  distribution is disabled."), before it looks at the tenant's parameters. The same holds for an
  update that moves a tenant to another distribution. A tenant the distribution already has keeps it
  and can still be updated, also by an update that names its own distribution, as a stack's update
  does. A `ConnectionGroupId` that names no group
  is `EntityNotFound`; an omitted one is the account's default connection group, and the id comes
  back on the tenant.
- `Name` is unique per account (`EntityAlreadyExists`), fixed after creation, and held to the
  pattern the request shape declares. A tenant is addressable by its id, name or ARN in
  `GetDistributionTenant`; `UpdateDistributionTenant` and `DeleteDistributionTenant` take the id.
  Ids are `dt_` followed by 27 letters and digits, the shape CloudFront issues. `DeleteDistributionTenant`,
  the web ACL operations and `CreateInvalidationForDistributionTenant` refuse an id of another shape with
  `InvalidArgument` ("Id format is invalid") before they check `If-Match` or look the tenant up, and
  `GetInvalidationForDistributionTenant` answers it with `EntityNotFound` ("DistributionTenantId format is
  invalid"), as recorded AWS answers show. A tenant an earlier Floci stored under a 24-character id stays
  reachable. The ARN names the account of the request, as a connection group's does.
- At least one domain is required, and a tenant has up to 5 (the limit `UpdateDistributionTenant`
  documents), answered with `EntityLimitExceeded` beyond that. A domain is unique, ignoring case,
  across all tenants and all distribution `Aliases` (`CNAMEAlreadyExists`), in both directions: a
  distribution cannot claim an alias a tenant holds, whether in its configuration or through
  `AssociateAlias`, which also answers `CNAMEAlreadyExists` for a tenant's domain. A tenant whose managed
  certificate is not issued yet holds an unvalidated claim, so another tenant may claim its domains too;
  `GetDistributionTenantByDomain` then answers with a tenant whose certificate is not pending, and with the
  earliest claimant among equals.
  Every domain reads back with `Status: active`, or `inactive` while the tenant's managed certificate is
  not issued, and the tenant itself reads `Status: Deployed`.
- With IAM enforcement on, a tenant is checked on its ARN, which ends in its id, whether the request gives its id, its
  name, its ARN or one of its domains, and a connection group whether it gives the group's id, name, ARN or routing
  endpoint. A domain two tenants claim while a certificate is pending is checked on both.
- `Enabled` defaults to true. `DeleteDistributionTenant` requires the tenant to be disabled
  (`ResourceNotDisabled`) and, like `UpdateDistributionTenant`, requires `If-Match`: it answers
  `InvalidIfMatchVersion` without it and `PreconditionFailed` on a stale value. Every write rotates
  the `ETag`. An update leaves alone what it omits and replaces `Domains`, `Parameters` and
  `Customizations` wholesale when it carries them; it may also move the tenant to another
  `tenant-only` distribution or connection group.
- `Parameters` and `Customizations` are validated for shape only (`Name` and `Value` are required,
  parameter name pattern and value length, `WebAcl.Action` is required with a `WebAcl` and
  `GeoRestrictions.RestrictionType` is held to its enumeration); each failure is `InvalidArgument`. A
  `WebAcl.Arn` must name a `CLOUDFRONT`-scope web ACL of the account that exists in WAFv2; any other ARN, a
  `REGIONAL` web ACL's included, is `InvalidArgument` ("The specified web ACL isn't valid. Specify a web ACL
  that was previously validated and try again."), on create, update and association alike. An update that
  keeps the web ACL the tenant already has is not checked again, so it still goes through when that web ACL
  has since been deleted in WAFv2. A distribution's
  `TenantConfig.ParameterDefinitions` is limited to five entries, matching CloudFront's quota for
  parameters per multi-tenant distribution. A tenant gives a value for each parameter its distribution
  marks `Required`, or the create is `InvalidArgument` ("A parameter referenced in the multi-tenant
  distribution configuration is missing. Specify the parameter and try again."). An update is checked
  against the tenant as the update leaves it, including one that moves the tenant to another distribution.
- A `ManagedCertificateRequest` on `CreateDistributionTenant` or `UpdateDistributionTenant` requests an
  ACM certificate in the partition's global region (`us-east-1` in `aws`), with `ManagedBy: CLOUDFRONT`
  and `HTTP` validation, for the tenant's domains as the request leaves them, `PrimaryDomainName`
  first. HTTP validation covers no wildcard, so wildcard domains are left out, and a tenant with only
  wildcard domains is refused. `ValidationTokenHost` is required and is `cloudfront` or `self-hosted`,
  `CertificateTransparencyLoggingPreference` is `enabled` or `disabled`, and `PrimaryDomainName` must be
  one of the tenant's domains; each failure is `InvalidArgument`. With `cloudfront`, CloudFront serves
  the validation token itself, so every covered domain must already point at the tenant's connection
  group in a public Route 53 hosted zone of Floci, by one of the records the CloudFront Developer Guide
  lists: a CNAME of the domain naming the group's routing endpoint, or a TXT record naming it at
  `_cf-challenge.<domain>` or at `_<domain>` (`_.<domain>` for a zone apex). Records count only from the
  zone Floci's DNS server answers the name from, so not when two equally specific public zones hold it or the
  name lies below a delegation. A domain that does not is
  refused with `InvalidArgument` ("The provided Domain Name is not valid. Could not verify Domain Name
  ownership. It may not be pointing to a valid CloudFront resource.") and nothing is created. The
  certificate issues after ACM's validation wait (`FLOCI_SERVICES_ACM_VALIDATION_WAIT_SECONDS`), and the
  tenant moves its `ETag` when it records the new status. ACM lists the tenant under the certificate's
  `InUseBy` and refuses to delete it while the tenant exists; deleting the tenant leaves the certificate in
  ACM. A request ACM refuses leaves the tenant unchanged.
- `GetManagedCertificateDetails` takes the tenant's id, name or ARN and answers its certificate's ARN,
  status (`pending-validation`, `issued` and so on), `ValidationTokenHost` and one
  `ValidationTokenDetail` per covered domain with the HTTP redirect ACM expects. A tenant that never
  requested a certificate answers with none of these members, and an unknown one is `EntityNotFound`
  ("The specified distribution tenant doesn't exist.").
- A viewer request whose `Host` is one of a tenant's domains is served by the tenant's distribution, its cache
  behaviors and its origins, with each `{{name}}` in an origin's domain name and origin path replaced by the
  tenant's parameter of that name, or by the default the distribution's `TenantConfig` defines when the tenant
  leaves it out (an optional parameter with neither stays as written). The stored distribution keeps its placeholders.
  A wildcard domain covers one label, and an exact domain wins over any wildcard, a distribution alias's as a
  tenant's. A disabled tenant, distribution or connection group answers 404. The API Reference has a disabled
  tenant "won't serve traffic"; it doesn't say what disabling a connection group does, and Floci treats it the
  same way. A domain stays inactive while the
  tenant's managed certificate is pending, and Floci, like CloudFront, doesn't respond to it: the request is not
  routed to the distribution. ACM issues the certificate after its validation wait without fetching the
  well-known validation path, so Floci doesn't answer that path either.
- A `tenant-only` distribution reports `-` as its `DomainName`, as AWS does, and is not served by its own
  `{id}.cloudfront.net` or local delivery host names: it is reached only through its tenants' domains. Nor is a
  request for a connection group's
  `RoutingEndpoint` itself served; a tenant's domain points at it.
- `VerifyDnsConfiguration` takes the tenant's id, name or ARN and reports each of its domains, or only
  the `Domain` named, by what Floci's public Route 53 hosted zones hold for it, read from the zone Floci's
  DNS server answers the name from. A CNAME naming the routing endpoint of the tenant's connection group, or
  an A or AAAA alias record targeting it, is `valid-configuration`. A record pointing elsewhere, or no record
  in that zone, is `invalid-configuration`. A name no such zone answers for is `unknown-configuration`,
  which is what AWS reports for a domain no DNS knows. A status other than valid carries a `Reason`, the
  model's own description of that status. A `Domain` the tenant doesn't hold, malformed or not, is
  `InvalidArgument` ("The specified domain name isn't associated with the distribution tenant. Specify
  another domain name and try again.").
- `ListDomainConflicts` lists the distribution aliases and tenant domains, in every account of the
  partition the named resource was created in, that overlap `Domain`: the same name, a wildcard that
  covers it, or a name its wildcard covers, the wildcard standing for one label.
  `DomainControlValidationResource` names exactly one distribution or tenant (`InvalidArgument`
  otherwise), and it has to carry a certificate first: a distribution's own `ViewerCertificate` (an ACM or
  IAM certificate, not the default CloudFront one), a tenant's `Customizations.Certificate` or its
  distribution's, or an issued managed certificate. Without one the call is `InvalidArgument` ("There must
  be at least one certificate in the distribution tenant or distribution, or there must be a managed
  certificate request"), checked before the domain, and a managed certificate still pending doesn't count.
  Floci doesn't check that the certificate covers `Domain`. Each conflict's `ResourceId` and `AccountId`
  have their first half hidden (`***************ohWzv1b9It8JABC`, `******112233`), as AWS shows them. An
  unknown tenant is `EntityNotFound` ("The specified distribution tenant doesn't exist."), and an unknown
  distribution `EntityNotFound` ("The specified distribution does not exist."). `Marker` and `MaxItems`
  page the list. The call is authorized on the distribution or tenant it names.
- `AWS::CloudFront::DistributionTenant` updates are declarative: a template that drops
  `ConnectionGroupId` moves the tenant back to the account's default connection group, which is what
  a create without it picks. `ManagedCertificateRequest` requests the managed certificate on create, and on
  an update only when it differs from the request behind the tenant's current certificate.
- `ListDistributionTenants` takes `Marker`, `MaxItems` and an optional `AssociationFilter` by
  `DistributionId` or `ConnectionGroupId`. `ListDistributionTenantsByCustomization` takes exactly one
  of `WebACLArn` and `CertificateArn` and answers `InvalidArgument` for none or both. Both list
  tenants by name and return `DistributionTenantSummary` items carrying the tenant's `ETag`.
- Tags use the CloudFront tag operations on the tenant's ARN, and are removed with the tenant. The
  `Domains` and `Parameters` lists declare no member name, so the SDKs read their items as `member`
  elements, which is how Floci writes them; a request is read by position.
- `AssociateDistributionTenantWebACL` makes the web ACL the tenant's `Customizations.WebAcl` override
  (`Action: override`), which `GetDistributionTenant` and `ListDistributionTenantsByCustomization` then
  read. `DisassociateDistributionTenantWebACL` removes an override; a tenant without one is left as it is
  and keeps its `ETag`, and a `disable` customization, which names no web ACL, stays. Both require
  `If-Match`, checked as `DeleteDistributionTenant` checks it, and answer with the tenant's new `ETag`.
- A tenant's invalidations are kept apart from its distribution's, and complete at once
  (`Status: Completed`), as a distribution's do. `ListInvalidationsForDistributionTenant` lists them most
  recent first, as AWS does, and takes `Marker` and `MaxItems`. An invalidation the tenant does not have is
  `EntityNotFound` ("The specified invalidation does not exist."). Deleting the tenant removes its
  invalidations.
- `DeleteConnectionGroup` answers `CannotDeleteEntityWhileInUse` for a group that a tenant still
  references, after the `If-Match` checks and the default-group refusal and before the
  `ResourceNotDisabled` check.
- Deleting a distribution that still has tenants is not refused: AWS documents no such error, so
  the tenants keep their stored `DistributionId`.

### Invalidations

| Operation | Method | Path |
|---|---|---|
| `CreateInvalidation` | POST | `/2020-05-31/distribution/{Id}/invalidation` |
| `GetInvalidation` | GET | `/2020-05-31/distribution/{Id}/invalidation/{InvId}` |
| `ListInvalidations` | GET | `/2020-05-31/distribution/{Id}/invalidation` |

### Cache Policies

| Operation | Method | Path |
|---|---|---|
| `CreateCachePolicy` | POST | `/2020-05-31/cache-policy` |
| `GetCachePolicy` | GET | `/2020-05-31/cache-policy/{Id}` |
| `GetCachePolicyConfig` | GET | `/2020-05-31/cache-policy/{Id}/config` |
| `UpdateCachePolicy` | PUT | `/2020-05-31/cache-policy/{Id}` |
| `DeleteCachePolicy` | DELETE | `/2020-05-31/cache-policy/{Id}` |
| `ListCachePolicies` | GET | `/2020-05-31/cache-policy` |

### Origin Request Policies

| Operation | Method | Path |
|---|---|---|
| `CreateOriginRequestPolicy` | POST | `/2020-05-31/origin-request-policy` |
| `GetOriginRequestPolicy` | GET | `/2020-05-31/origin-request-policy/{Id}` |
| `GetOriginRequestPolicyConfig` | GET | `/2020-05-31/origin-request-policy/{Id}/config` |
| `UpdateOriginRequestPolicy` | PUT | `/2020-05-31/origin-request-policy/{Id}` |
| `DeleteOriginRequestPolicy` | DELETE | `/2020-05-31/origin-request-policy/{Id}` |
| `ListOriginRequestPolicies` | GET | `/2020-05-31/origin-request-policy` |

### Response Headers Policies

| Operation | Method | Path |
|---|---|---|
| `CreateResponseHeadersPolicy` | POST | `/2020-05-31/response-headers-policy` |
| `GetResponseHeadersPolicy` | GET | `/2020-05-31/response-headers-policy/{Id}` |
| `GetResponseHeadersPolicyConfig` | GET | `/2020-05-31/response-headers-policy/{Id}/config` |
| `UpdateResponseHeadersPolicy` | PUT | `/2020-05-31/response-headers-policy/{Id}` |
| `DeleteResponseHeadersPolicy` | DELETE | `/2020-05-31/response-headers-policy/{Id}` |
| `ListResponseHeadersPolicies` | GET | `/2020-05-31/response-headers-policy` |

### Origin Access Control (OAC)

| Operation | Method | Path |
|---|---|---|
| `CreateOriginAccessControl` | POST | `/2020-05-31/origin-access-control` |
| `GetOriginAccessControl` | GET | `/2020-05-31/origin-access-control/{Id}` |
| `GetOriginAccessControlConfig` | GET | `/2020-05-31/origin-access-control/{Id}/config` |
| `UpdateOriginAccessControl` | PUT | `/2020-05-31/origin-access-control/{Id}/config` |
| `DeleteOriginAccessControl` | DELETE | `/2020-05-31/origin-access-control/{Id}` |
| `ListOriginAccessControls` | GET | `/2020-05-31/origin-access-control` |

`UpdateOriginAccessControl` accepts the current `If-Match` ETag and a complete configuration.
With IAM enforcement enabled, its permission can be scoped to the selected origin access control ARN.

### Origin Access Identity (OAI — legacy)

| Operation | Method | Path |
|---|---|---|
| `CreateCloudFrontOriginAccessIdentity` | POST | `/2020-05-31/origin-access-identity/cloudfront` |
| `GetCloudFrontOriginAccessIdentity` | GET | `/2020-05-31/origin-access-identity/cloudfront/{Id}` |
| `GetCloudFrontOriginAccessIdentityConfig` | GET | `/2020-05-31/origin-access-identity/cloudfront/{Id}/config` |
| `UpdateCloudFrontOriginAccessIdentity` | PUT | `/2020-05-31/origin-access-identity/cloudfront/{Id}/config` |
| `DeleteCloudFrontOriginAccessIdentity` | DELETE | `/2020-05-31/origin-access-identity/cloudfront/{Id}` |
| `ListCloudFrontOriginAccessIdentities` | GET | `/2020-05-31/origin-access-identity/cloudfront` |

### VPC Origins

| Operation | Method | Path |
|---|---|---|
| `CreateVpcOrigin` | POST | `/2020-05-31/vpc-origin` |
| `GetVpcOrigin` | GET | `/2020-05-31/vpc-origin/{Id}` |
| `UpdateVpcOrigin` | PUT | `/2020-05-31/vpc-origin/{Id}` |
| `DeleteVpcOrigin` | DELETE | `/2020-05-31/vpc-origin/{Id}` |
| `ListVpcOrigins` | GET | `/2020-05-31/vpc-origin` |
| `ListDistributionsByVpcOriginId` | GET | `/2020-05-31/distributionsByVpcOriginId/{VpcOriginId}` |

A VPC origin is an active Application or Network Load Balancer, or an EC2 instance, of the caller's account. As the
[Developer Guide](https://docs.aws.amazon.com/AmazonCloudFront/latest/DeveloperGuide/private-content-vpc-origins.html)
asks, it needs a security group, and its VPC an internet gateway; anything else is an `InvalidArgument`. The VPC gets
a security group named `CloudFront-VPCOrigins-Service-SG` with its first VPC origin, for the rules of the load
balancer or instance to name, and loses it with the last one unless a rule still names it. The first VPC origin also
makes the service-linked role `AWSServiceRoleForCloudFrontVPCOrigin`. A VPC origin is `Deployed` at once.
`UpdateVpcOrigin` and `DeleteVpcOrigin` require `If-Match`, and are refused with `CannotUpdateEntityWhileInUse` and
`CannotDeleteEntityWhileInUse` while a distribution has the VPC origin.

An origin of a distribution names one in its `VpcOriginConfig`, which replaces `S3OriginConfig` and
`CustomOriginConfig`. Floci shares no VPC origins between accounts, so it has to be one of the distribution's own.

### CloudFront Functions

| Operation | Method | Path |
|---|---|---|
| `CreateFunction` | POST | `/2020-05-31/function` |
| `GetFunction` | GET | `/2020-05-31/function/{Name}` |
| `DescribeFunction` | GET | `/2020-05-31/function/{Name}/describe` |
| `UpdateFunction` | PUT | `/2020-05-31/function/{Name}` |
| `PublishFunction` | POST | `/2020-05-31/function/{Name}/publish` |
| `DeleteFunction` | DELETE | `/2020-05-31/function/{Name}` |
| `ListFunctions` | GET | `/2020-05-31/function` |
| `TestFunction` | POST | `/2020-05-31/function/{Name}/test` |

### Key Value Stores

Control plane, served with the rest of CloudFront:

| Operation | Method | Path |
|---|---|---|
| `CreateKeyValueStore` | POST | `/2020-05-31/key-value-store` |
| `DescribeKeyValueStore` | GET | `/2020-05-31/key-value-store/{Name}` |
| `ListKeyValueStores` | GET | `/2020-05-31/key-value-store` |
| `UpdateKeyValueStore` | PUT | `/2020-05-31/key-value-store/{Name}` |
| `DeleteKeyValueStore` | DELETE | `/2020-05-31/key-value-store/{Name}` |

The keys of a store are read and written through the separate `cloudfront-keyvaluestore` data plane
(REST JSON, signing name `cloudfront-keyvaluestore`). It names the store by its ARN, percent-encoded in
the path:

| Operation | Method | Path |
|---|---|---|
| `DescribeKeyValueStore` | GET | `/key-value-stores/{KvsARN}` |
| `ListKeys` | GET | `/key-value-stores/{KvsARN}/keys` |
| `UpdateKeys` | POST | `/key-value-stores/{KvsARN}/keys` |
| `GetKey` | GET | `/key-value-stores/{KvsARN}/keys/{Key}` |
| `PutKey` | PUT | `/key-value-stores/{KvsARN}/keys/{Key}` |
| `DeleteKey` | DELETE | `/key-value-stores/{KvsARN}/keys/{Key}` |

### Public Keys and Key Groups

| Operation | Method | Path |
|---|---|---|
| `CreatePublicKey` | POST | `/2020-05-31/public-key` |
| `GetPublicKey` | GET | `/2020-05-31/public-key/{Id}` |
| `GetPublicKeyConfig` | GET | `/2020-05-31/public-key/{Id}/config` |
| `UpdatePublicKey` | PUT | `/2020-05-31/public-key/{Id}/config` |
| `DeletePublicKey` | DELETE | `/2020-05-31/public-key/{Id}` |
| `ListPublicKeys` | GET | `/2020-05-31/public-key` |
| `CreateKeyGroup` | POST | `/2020-05-31/key-group` |
| `GetKeyGroup` | GET | `/2020-05-31/key-group/{Id}` |
| `GetKeyGroupConfig` | GET | `/2020-05-31/key-group/{Id}/config` |
| `UpdateKeyGroup` | PUT | `/2020-05-31/key-group/{Id}` |
| `DeleteKeyGroup` | DELETE | `/2020-05-31/key-group/{Id}` |
| `ListKeyGroups` | GET | `/2020-05-31/key-group` |

### Stored configurations

These operations store what they are given and return it, so code that manages these resources works, but Floci does not act on them: a continuous deployment policy never diverts a primary distribution's requests to its staging distribution, no real-time log or monitoring-subscription metric is delivered, no field is encrypted, and a streaming distribution serves no RTMP. A staging distribution made by `CopyDistribution` still answers on its own domain name, as any enabled distribution does.

`CopyDistribution` gives the copy a configuration of its own: the primary's, with the request's `CallerReference` and `Enabled` (`true` when left out) and `Staging` set. The primary stays as it is, and a later change of the copy stays with the copy. An `If-Match` that is not the primary's current `ETag` is refused with `InvalidIfMatchVersion` 400, and nothing is copied; without one the primary is copied as it is now. `Staging` and `ContinuousDeploymentPolicyId` are returned with a distribution's configuration.

#### Staging distributions and continuous deployment

| Operation | Method | Path |
|---|---|---|
| `CopyDistribution` | POST | `/2020-05-31/distribution/{PrimaryDistributionId}/copy` |
| `CreateContinuousDeploymentPolicy` | POST | `/2020-05-31/continuous-deployment-policy` |
| `GetContinuousDeploymentPolicy` | GET | `/2020-05-31/continuous-deployment-policy/{Id}` |
| `UpdateContinuousDeploymentPolicy` | PUT | `/2020-05-31/continuous-deployment-policy/{Id}` |
| `DeleteContinuousDeploymentPolicy` | DELETE | `/2020-05-31/continuous-deployment-policy/{Id}` |
| `ListContinuousDeploymentPolicies` | GET | `/2020-05-31/continuous-deployment-policy` |

#### Real-time log configs

| Operation | Method | Path |
|---|---|---|
| `CreateRealtimeLogConfig` | POST | `/2020-05-31/realtime-log-config` |
| `GetRealtimeLogConfig` | POST | `/2020-05-31/get-realtime-log-config` |
| `UpdateRealtimeLogConfig` | PUT | `/2020-05-31/realtime-log-config` |
| `DeleteRealtimeLogConfig` | POST | `/2020-05-31/delete-realtime-log-config` |
| `ListRealtimeLogConfigs` | GET | `/2020-05-31/realtime-log-config` |

With IAM enforcement enabled, a get, an update and a delete are checked on the ARN of the configuration their
`Name` or `ARN` names.

#### Field-level encryption

| Operation | Method | Path |
|---|---|---|
| `CreateFieldLevelEncryptionConfig` | POST | `/2020-05-31/field-level-encryption` |
| `GetFieldLevelEncryption` | GET | `/2020-05-31/field-level-encryption/{Id}` |
| `GetFieldLevelEncryptionConfig` | GET | `/2020-05-31/field-level-encryption/{Id}/config` |
| `UpdateFieldLevelEncryptionConfig` | PUT | `/2020-05-31/field-level-encryption/{Id}/config` |
| `DeleteFieldLevelEncryptionConfig` | DELETE | `/2020-05-31/field-level-encryption/{Id}` |
| `ListFieldLevelEncryptionConfigs` | GET | `/2020-05-31/field-level-encryption` |
| `CreateFieldLevelEncryptionProfile` | POST | `/2020-05-31/field-level-encryption-profile` |
| `GetFieldLevelEncryptionProfile` | GET | `/2020-05-31/field-level-encryption-profile/{Id}` |
| `GetFieldLevelEncryptionProfileConfig` | GET | `/2020-05-31/field-level-encryption-profile/{Id}/config` |
| `UpdateFieldLevelEncryptionProfile` | PUT | `/2020-05-31/field-level-encryption-profile/{Id}/config` |
| `DeleteFieldLevelEncryptionProfile` | DELETE | `/2020-05-31/field-level-encryption-profile/{Id}` |
| `ListFieldLevelEncryptionProfiles` | GET | `/2020-05-31/field-level-encryption-profile` |

Creation and replacement updates persist the query-argument and content-type profile mappings,
including their forwarding flags, and profile encryption entities with public-key IDs, provider
IDs and field patterns. Omitted optional blocks remain absent, and zero-count collections remain
empty. Declared quantities must match the submitted items. Profile IDs and public-key IDs must
resolve in the caller's account. Field patterns are case-sensitive and cannot overlap. Rejected
requests preserve the prior configuration and ETag. Nested configuration and profile metadata
survive persistent, hybrid, and WAL reloads. Older persisted profiles whose encryption entities
were discarded remain readable, but their lost entities cannot be reconstructed.

`GetFieldLevelEncryption` and `GetFieldLevelEncryptionProfile` return the stored ID,
last-modified time and nested configuration; their `Config` getters return the configuration
directly. All four return the current ETag and authorize their own IAM action against the global
`arn:${Partition}:cloudfront::${Account}:field-level-encryption-config/${Id}` or
`arn:${Partition}:cloudfront::${Account}:field-level-encryption-profile/${Id}` resource.
Ownership follows the signing credential's account. These operations manage metadata;
viewer field encryption and profile-reference deletion constraints are outside this implementation.
#### Monitoring subscriptions

| Operation | Method | Path |
|---|---|---|
| `CreateMonitoringSubscription` | POST | `/2020-05-31/distributions/{DistributionId}/monitoring-subscription` |
| `GetMonitoringSubscription` | GET | `/2020-05-31/distributions/{DistributionId}/monitoring-subscription` |
| `DeleteMonitoringSubscription` | DELETE | `/2020-05-31/distributions/{DistributionId}/monitoring-subscription` |

#### Streaming distributions

| Operation | Method | Path |
|---|---|---|
| `CreateStreamingDistribution` | POST | `/2020-05-31/streaming-distribution` |
| `GetStreamingDistribution` | GET | `/2020-05-31/streaming-distribution/{Id}` |
| `GetStreamingDistributionConfig` | GET | `/2020-05-31/streaming-distribution/{Id}/config` |
| `UpdateStreamingDistribution` | PUT | `/2020-05-31/streaming-distribution/{Id}/config` |
| `DeleteStreamingDistribution` | DELETE | `/2020-05-31/streaming-distribution/{Id}` |

### Tagging

| Operation | Method | Path |
|---|---|---|
| `ListTagsForResource` | GET | `/2020-05-31/tagging?Resource={arn}` |
| `TagResource` | POST | `/2020-05-31/tagging?Operation=Tag&Resource={arn}` |
| `UntagResource` | POST | `/2020-05-31/tagging?Operation=Untag&Resource={arn}` |

## Behavior

- The matching cache behavior's `ViewerProtocolPolicy` applies to HTTP and WebSocket viewers.
  `https-only` rejects HTTP with 403. `redirect-to-https` returns 301 for GET/HEAD and 307 for
  other allowed HTTP/1.1-or-later methods; those other methods receive 403 over HTTP/1.0.
  Redirects preserve the raw path and query. All three policies accept HTTPS, and denied or
  redirected requests do not reach the origin. Local delivery URLs retain explicit ports other
  than the default HTTP port 80.
- All distributions are immediately set to `Deployed` state (no async `InProgress` delay).
- `UntagResource` removes the keys at `TagKeys/Items/Key`, as the API reference models them.
- Distribution IDs are 14 uppercase alphanumeric characters starting with `E` (e.g. `E1Z2X3C4V5B6N7`).
- Distribution domain names follow the pattern `{id}.cloudfront.net`, with the id lower-cased as AWS
  writes it in a host name. A `tenant-only` distribution's is `-` (see [Distribution Tenants](#distribution-tenants)).
- Public key IDs are `K` followed by 13 uppercase alphanumeric characters (e.g. `K2JCJMDEHXQW5F`),
  the value a signed URL carries as `Key-Pair-Id`. Key group, cache policy, origin request policy and
  response headers policy IDs are UUIDs, as they are on AWS.
- ARNs are global — no region segment: `arn:aws:cloudfront::{accountId}:distribution/{id}`.
- Invalidations are immediately marked `Completed`.
- `CreateInvalidation` and `CreateInvalidationForDistributionTenant` check the batch as AWS does: a missing
  `InvalidationBatch`, `CallerReference`, `Paths` or `Paths.Quantity` is `MalformedXML` ("1 validation error
  detected: Value null at 'invalidationBatch.callerReference' failed to satisfy constraint: Member must not be
  null", naming the missing member), and a `Quantity` that is not the number of paths given is
  `InconsistentQuantities` ("The specified quantity of Paths (2) does not match the actual quantity supplied
  (1)."). A batch that repeats a `CallerReference` with the same paths answers with the original invalidation;
  the same `CallerReference` with other paths is `InvalidArgument` ("Your request contains a caller reference
  that was used for a previous invalidation batch for the same distribution."). A reference is only compared
  with the batches of the same distribution or tenant. A tenant's Id format is checked before its batch.
- `DeleteDistribution` returns `DistributionNotDisabled` (409) if `Enabled` is `true` in the config.
- All mutating operations (`PUT`, `DELETE`) require an `If-Match` header containing the current
  `ETag`. Response headers policies, public keys, and key groups distinguish a missing header
  (`InvalidIfMatchVersion`, 400) from a stale `ETag` (`PreconditionFailed`, 412). Key-value-store
  control-plane updates and deletes also return `PreconditionFailed` (412) for stale UUID versions
  issued by Floci; missing or malformed versions return `InvalidIfMatchVersion` (400). Other
  CloudFront resources currently return `InvalidIfMatchVersion` (400) for either case.
- All `GET` and `POST` (create) responses include an `ETag` response header.
- List operations emit the payload root declared by the CloudFront REST XML model (for example,
  `ListDistributions` returns `<DistributionList>`), with list contents represented by
  `<Quantity>N</Quantity><Items>...</Items>`.
- OAI `CallerReference` uniqueness is enforced — duplicate `CallerReference` values return `CloudFrontOriginAccessIdentityAlreadyExists` (409).
- CNAME aliases are globally unique. `AssociateAlias` atomically transfers an alias from its current
  owner to the target distribution, except a domain a distribution tenant holds, which is refused
  with `CNAMEAlreadyExists`. Exact aliases take precedence over the most-specific matching
  wildcard alias.
- Viewer requests addressed to an enabled distribution's generated domain or alias are routed to the
  matching S3 or custom origin when the matched cache behavior's `AllowedMethods` includes the
  method; any other method returns 403 `Invalid method.`. A behavior without `AllowedMethods` allows
  GET and HEAD. Origin forwarding preserves the raw path, including `%25` for a literal percent
  sign, on generated domains and aliases. Custom-origin redirects are not followed.
- Viewer host lookup spans accounts, while management APIs remain account-scoped. Policy and key
  references resolve in the distribution's owning account without replacing the viewer identity
  used for origin authorization. Equally specific conflicting stored host claims are not routed.
  Cross-account S3 origins use the existing `FLOCI_SERVICES_S3_GLOBAL_BUCKET_NAMESPACE=true` setting.
- POST, PUT, PATCH and DELETE are forwarded to custom origins with the viewer request body and its
  `Content-Type`. The body is streamed to the origin with the viewer's `Content-Length`, or chunked
  when the viewer sent it chunked or, as HTTP/2 allows, with no length, so it is never held in
  memory. Their responses are never cached, as on AWS. Signed URL and signed cookie enforcement
  applies to them like any other method. Request bodies are bounded by the emulator-wide
  `floci.protocols.max-request-size` limit (`FLOCI_PROTOCOLS_MAX_REQUEST_SIZE`, 2048 MB by default);
  CloudFront accepts up to 64 GB, so raise it for larger uploads.
- Every distribution but a `tenant-only` one is also served as `{id}.cloudfront.{host}` for each endpoint host Floci
  resolves: `localhost`, `localhost.floci.io`, `localhost.localstack.cloud`, `FLOCI_HOSTNAME` and
  every `FLOCI_DNS_EXTRA_SUFFIXES` entry. `{id}.cloudfront.localhost.floci.io` and
  `{id}.cloudfront.localhost` reach loopback with no host-file edit and are covered by the generated
  HTTPS certificate, so a signed URL for either can be downloaded over `https://`. See
  [Downloading over HTTPS](#downloading-over-https).
- Origin custom headers are persisted through the CloudFront API and CloudFormation. They replace
  every same-named forwarded viewer header on custom-origin requests. For in-process S3 origins, a
  configured `Origin` header is used for S3 CORS evaluation. AWS-prohibited names, malformed
  values, inconsistent quantities, duplicates, and quota violations are rejected with modeled
  CloudFront errors when the distribution is created or updated.
- Cache behaviors with enabled `TrustedKeyGroups` or `TrustedSigners` require a valid CloudFront signed
  URL or signed cookie before the origin is contacted. Only the keys of a key group can sign: the AWS
  accounts of `TrustedSigners` have no CloudFront key pairs in Floci, so `ActiveTrustedSigners` lists
  each with none. Signed URL parameters take precedence over signed cookies.
  Canned and custom policies support SHA-1 or SHA-256 signatures with RSA-2048 or ECDSA P-256 public
  keys. Custom policies enforce resource wildcards, expiration, optional activation time, and
  IPv4 CIDR restrictions on the viewer address described below. Canned resources compare literally, including query strings. Exact custom
  resources can include one raw query delimiter. As a conservative limitation, other custom
  resources containing a raw `?` fail closed because the character is ambiguous with CloudFront's
  one-character wildcard; custom query-string wildcards are therefore not supported. Invalid or
  expired signatures return 403.
- A key group must contain one to five existing public keys. Public keys that belong to a key group
  and key groups referenced by a cache behavior cannot be deleted until those references are removed.
- Application query parameters are retained when constructing the resource covered by a signature.
  CloudFront signing parameters are excluded from that resource and are never sent to the origin.
- S3-origin reads honor anonymous access, OAI bucket-policy or object-ACL grants, and OAC
  service-principal bucket-policy grants (including the distribution `AWS:SourceArn`) when strict S3
  authentication (`floci.services.s3.enforce-auth`) or IAM enforcement is enabled. The bucket policy is evaluated
  as IAM evaluates any resource policy: the OAC reads as the call a service makes on its own behalf, with
  `aws:PrincipalIsAWSService` true, and the OAI as its user, by its ARN. Either read carries the
  `s3:ExistingObjectTag/<key>` tags of the object it reads, as any read of the object does. OAC `always`, `never`,
  and unsigned `no-override` requests follow their documented signing behavior; signed `no-override`
  viewer requests retain their authorization, and a forwarded key IAM does not hold is refused. S3 receives a
  viewer's `Authorization` header only when the matched cache behavior forwards it, through its cache policy, its
  origin request policy or its legacy `ForwardedValues`; otherwise CloudFront removes it from a GET or HEAD
  ([Authorization header](https://docs.aws.amazon.com/AmazonCloudFront/latest/DeveloperGuide/add-origin-custom-headers.html#add-origin-custom-headers-forward-authorization)),
  and since CloudFront does not sign for a viewer that sent one, the read is anonymous. Strict S3
  authentication verifies such a viewer's signature as S3's own endpoint does. S3 receives the request under the
  origin's domain name, so the signature has to name that host (`<bucket>.s3.<region>.amazonaws.com`), not the
  distribution's, and cover the path, query string and headers the behavior forwards; one that does not verify is
  answered with S3's own refusal. A custom error page is not read with it.
  Under IAM enforcement an object encrypted with SSE-KMS is served to an OAC only where the key's policy lets `cloudfront.amazonaws.com`
  `kms:Decrypt` with it, for the distribution as `AWS:SourceArn` where it says so
  ([SSE-KMS](https://docs.aws.amazon.com/AmazonCloudFront/latest/DeveloperGuide/private-content-restricting-access-to-s3.html)),
  to a signed `no-override` viewer whose principal may, and never to an OAI, which does not support it, or an anonymous
  viewer. Where the bucket's
  Block Public Access ignores public ACLs, an OAI's grant in a public ACL is ignored with the rest of that ACL.
- CloudFront evaluates no viewer signature itself, so IAM enforcement maps no action to a viewer request.
  A signed `no-override` viewer's signature is evaluated at the S3 origin instead, as S3 evaluates it on
  AWS: under IAM enforcement its principal's identity policies must allow `s3:GetObject` on the object. The read
  reaches S3 from CloudFront, not over the viewer's connection, so it carries none of the viewer's `aws:SourceIp`,
  `aws:SecureTransport` or `aws:referer`. A viewer
  signing with temporary credentials sends their session token in `X-Amz-Security-Token`, which S3 reads with it.
- With strict S3 authentication or IAM enforcement enabled, a missing key, or one whose current version is a delete
  marker, answers 404 only when the requester may also `s3:ListBucket` the bucket, and 403 otherwise,
  as S3 does. The requester is the OAC (`always`, or `no-override` without a viewer signature), the
  OAI, the signed viewer of a `no-override` OAC, or an anonymous viewer, and the listing grant can come
  from the bucket policy, a bucket ACL `READ` grant to an OAI, or a public bucket ACL. A signed viewer's
  identity policies are evaluated for the listing under IAM enforcement, and under strict S3
  authentication alone its listing is refused only by the bucket policy.
- Requests to custom origins carry what the matched cache behavior forwards. With a cache policy,
  the viewer headers, cookies and query strings selected by the cache policy's
  `ParametersInCacheKeyAndForwardedToOrigin` and by the origin request policy are forwarded (the
  union of both). `HeaderBehavior` `none`, `whitelist`, `allViewer`,
  `allViewerAndWhitelistCloudFront` and `allExcept`, `CookieBehavior` and `QueryStringBehavior`
  `none`, `whitelist`, `allExcept` and `all` are evaluated. A cache policy that selects nothing and no
  origin request policy forwards no viewer headers, cookies or query strings, as on AWS, apart from
  the headers below that CloudFront forwards whatever the policies.
- A cache behavior without a cache policy uses its legacy `ForwardedValues`: `QueryString=true`
  forwards every query string (`QueryStringCacheKeys` only narrows the cache key), cookies follow
  `Forward` `none`, `whitelist` (with `*` and `?` wildcards) or `all`, and viewer headers are
  forwarded by default except `Accept`, `Accept-Charset`, `Accept-Language`, `Authorization`,
  `Host`, `Referer`, `User-Agent` and `X-HTTP-Method-Override`, which `Headers` can add back (`*`
  forwards all of them). An origin request policy needs a cache policy on AWS, so a behavior without
  one ignores it.
- Whatever the policies, CloudFront sets `Host` to the origin's domain name unless the viewer's
  `Host` is forwarded, sends `User-Agent: Amazon CloudFront` unless the viewer's `User-Agent` is
  forwarded, appends the viewer address to `X-Forwarded-For`, adds a
  `Via: <viewer HTTP version> <distribution domain> (CloudFront)` hop and an `X-Amz-Cf-Id`.
  `Authorization` is always forwarded on POST, PUT, PATCH and DELETE, and on OPTIONS unless OPTIONS
  is a cached method; `Content-Type` travels with a request body; a GET or HEAD with a `Range`
  carries the viewer's `Range` and `If-Range`, since CloudFront forwards a range GET to the origin,
  and a HEAD can then report the range's length. Cache policy compression settings normalize
  `Accept-Encoding` to `br,gzip`, `gzip`, `br` or `identity`.
  Forwarded cookies are sorted by name, and cookies that are not `name=value` or whose name starts
  with `$` are dropped. Hop-by-hop headers, `Expect`, `X-Edge-*`, `X-Real-IP`, `X-Forwarded-Proto`
  and viewer-supplied `CloudFront-*` headers are never forwarded.
- Of the CloudFront request headers, `CloudFront-Forwarded-Proto`, `CloudFront-Viewer-Address` and
  `CloudFront-Viewer-Http-Version` are generated when a policy names them, or when an `allExcept`
  header behavior does not exclude them (AWS documents Managed-AllViewerExceptHostHeader as adding
  them). Device-type, geolocation, TLS, JA3/JA4 and header-order headers are not generated.
- The viewer address that `X-Forwarded-For` ends in, that `CloudFront-Viewer-Address` carries with its
  port, and that a signed URL's or cookie's `AWS:SourceIp` condition matches is that of the connection the viewer
  request arrived on. With [TLS](../configuration/tls.md) on, it is the client Floci's TLS proxy
  accepted, not the proxy's own loopback connection. Otherwise it is the request's remote address as Quarkus gives
  it: behind a trusted reverse proxy set up as in [Behind a reverse proxy](#behind-a-reverse-proxy), the client
  address that proxy forwards. A forwarding header from anyone else, such as a viewer's own `X-Forwarded-For`,
  doesn't change it.
- An `execute-api` or Lambda Web Function endpoint and Floci's own address as an origin see the request come from
  Floci over plain HTTP, also behind a trusted reverse proxy: in a resource policy `aws:SourceIp` is the address the
  viewer's request reached Floci at, such as `127.0.0.1`, or the address of Floci's TLS proxy with
  [TLS](../configuration/tls.md) on, and `aws:SecureTransport` is `false`. The viewer's address
  is in `X-Forwarded-For`, which reaches an API's backend and a function as from any other caller. A presigned request
  to an S3 origin is sent no forwarding header. Any other custom origin whose connection leads to Floci's own port,
  such as one named by another host name of Floci, sees the address Floci connects from, and `aws:SecureTransport` as
  `true` over HTTPS.
- The eight AWS managed origin request policies are available by their AWS IDs through
  `GetOriginRequestPolicy` and `ListOriginRequestPolicies` (`Type` is `managed` or `custom`), and
  cannot be updated or deleted. The seven AWS managed cache policies with published settings
  (`Managed-Amplify`, `Managed-CachingDisabled`, `Managed-CachingOptimized`,
  `Managed-CachingOptimizedForUncompressedObjects`, `Managed-Elemental-MediaPackage`,
  `Managed-UseOriginCacheControlHeaders` and `Managed-UseOriginCacheControlHeaders-QueryStrings`)
  are available by their AWS IDs through `GetCachePolicy`, `GetCachePolicyConfig` and
  `ListCachePolicies` (`Type` is `managed` or `custom`), and cannot be updated or deleted. A
  behavior that references one forwards what its settings select. The four Amplify-only managed
  cache policies (`Amplify-Default`, `Amplify-DefaultNoCookies`, `Amplify-ImageOptimization` and
  `Amplify-StaticContent`) are not modeled: a behavior that references one forwards nothing.
- Except for the presigned requests below and the `Authorization` header a `no-override` origin access control
  passes on, in-process S3 origins do not apply forwarding settings: viewer query strings, cookies and headers do not
  change the S3 read, apart from the viewer's `Range` and `If-Range` on a GET or HEAD.
- A request to an S3 origin, of any method but `OPTIONS`, whose forwarded query string carries a
  SigV4 presigned-URL parameter that S3 reads as a presign (`X-Amz-Algorithm`, `X-Amz-Credential` or
  `X-Amz-Signature`) is sent to Floci's S3 with the origin's domain name as `Host`, carrying the
  headers the behavior forwards. A write is sent on only when the query carries every parameter a
  presigned URL needs (`X-Amz-Algorithm`, `X-Amz-Credential`, `X-Amz-Date`, `X-Amz-Expires`,
  `X-Amz-SignedHeaders` and a nonblank `X-Amz-Signature`); otherwise it is an unsigned write, refused
  with 403. S3 then answers the request as it answers the same request sent to the bucket: it refuses
  an expired URL, verifies the signature against that host when `floci.auth.validate-signatures` or
  `floci.services.s3.enforce-auth` is on (so a tampered URL is refused), and applies conditional
  headers such as `If-None-Match` and a read's `Range`. So a URL presigned for
  `<bucket>.s3.<region>.amazonaws.com` can be sent to the distribution, as on AWS. A virtual-hosted URL
  presigned with Floci's endpoint, for the origin's bucket under one of Floci's own hosts (such as
  `<bucket>.localhost.floci.io:4566`), is also accepted on this path, so a client of Floci, a Lambda
  included, does not have to sign for the AWS host; on AWS such a URL could not exist. The host is
  tried bare, with the listener's port and with the port the viewer sent the request to, so a URL
  signed for a port mapped to Floci's (as Testcontainers maps it) is accepted when the viewer reaches
  the distribution on that same port. A SigV4A URL signed for a regional host (`<bucket>.s3.<region>.`)
  is accepted when its region set names that one region. A path-style URL, with the bucket in the
  path as a client set to `forcePathStyle` signs it, is still refused: presign with virtual-hosted
  addressing, set up as the S3 guide's "Virtual-Hosted Style" section describes. This applies only to
  requests the distribution sends on; the same URL sent straight to the AWS host is refused. With neither
  setting on, Floci's S3 verifies no signature, so a presigned write through a distribution is no
  more checked than one sent to the bucket. The behavior has to forward the query string and the
  signed headers, for example with the managed `AllViewerExceptHostHeader` origin request policy.
  `Forwarded` and the `X-Forwarded-*` headers are dropped, since S3 routes on `Host` alone. Under a
  behavior that forwards no query string, S3 sees no
  presigned URL, as on AWS: a write is refused with 403 and a read is served as an anonymous one.
  Floci answers 502 without sending the request on when the behavior forwards the viewer's `Host`,
  which names the distribution rather than the bucket, or when the origin's domain name is not a
  virtual-hosted S3 REST endpoint (a bare bucket name or a website endpoint), which names no host S3
  could verify the signature against. CloudFront verifies no SigV4 signature itself, so
  `floci.auth.validate-signatures` does not check a viewer request's presigned query, and a browser
  preflight to a presigned URL is answered from the bucket's CORS rules. A viewer `Authorization` header is
  verified by S3 alone when `floci.services.s3.enforce-auth` is on, as described above. Without that setting
  `floci.auth.validate-signatures` still verifies it for the distribution's host, whatever service it is signed for,
  since OAC `no-override` reads take their principal from it. Either way a header signed for another service than `s3`
  is refused at such a read with 400, as S3 refuses it on its own endpoint.
- Origin responses are streamed to the viewer, from in-process S3 origins and custom origins alike,
  so a large object is never held in memory. A custom origin's `Content-Length` is passed on, and a
  response it sends chunked stays chunked. Floci does not cache, so it serves objects larger than
  50 GB the way CloudFront does with caching disabled; with caching enabled, CloudFront refuses them.
- WebSocket connections to custom origins are tunneled on every distribution, with no setting, as on
  AWS. An HTTP/1.1 GET with `Upgrade: websocket` and `Connection: Upgrade` goes to the origin the
  matched behavior selects with its `Upgrade` and `Connection` fields, and once the origin answers
  `101 Switching Protocols` the viewer and origin connections are joined. Any other origin answer is
  relayed as an ordinary response, without custom error responses or a response headers policy,
  within the origin's response and response completion timeouts. The
  `Sec-WebSocket-*` fields follow the behavior's forwarding settings as any other header does, so the
  behavior must forward all viewer headers (the `AllViewer` origin request policy, or legacy cache
  settings) or at least `Sec-WebSocket-Key` and `Sec-WebSocket-Version`. A WebSocket handshake to an
  S3 origin is served as an ordinary GET.
- Range GETs: an S3 origin serves the one byte range a viewer's `Range` asks for as 206 with its
  `Content-Range`, and answers 416 when the range starts past the end of the object. Any other
  `Range` gets the whole object: one CloudFront does not accept (ranges out of order or overlapping,
  or a negative value), several ranges, which S3 does not serve in one request, or a last byte
  before the first, as does a `Range` whose `If-Range` no longer describes the object, which S3
  answers with the whole object. A HEAD is answered as S3's HeadObject answers a `Range`: a
  satisfiable range changes only its `Content-Length`, and one past the end gets 416. A custom
  origin gets the viewer's `Range` and `If-Range` on every GET or HEAD with a `Range`, whatever the
  forwarding settings, and its answer (206, the whole object, or 416) is passed on. Floci does not
  cache, so unlike CloudFront it cannot serve a later range request from an object the origin sent
  whole. A custom error page is served whole, whatever the `Range` of the request it replaces.
- Origin `Set-Cookie` headers always reach the viewer. With legacy `Forward=none`, AWS strips them
  from the response; Floci does not.
- Custom-origin requests honor the origin's connection settings. `Origin.ConnectionAttempts` (1 to 3,
  default 3) is how many times CloudFront tries to reach the origin, and `Origin.ConnectionTimeout`
  (1 to 10 seconds, default 10) how long it waits for the connection. `CustomOriginConfig.OriginReadTimeout`
  (1 to 120 seconds, default 30) bounds the wait for the origin's response, and a read timeout on a
  GET or HEAD is retried up to the connection attempts, as CloudFront does, while a POST, PUT, PATCH
  or DELETE is not retried. `Origin.ResponseCompletionTimeout` bounds the time the origin takes,
  connecting, answering and streaming the body included, over every attempt, and ends the connection
  when it expires; unset, or 0, leaves the origin as long as it wants to take, and a set value must
  be at least the read timeout. The time a slow viewer takes to read what the origin already sent is
  not part of it: the origin answered in time, so the response is not expired.
  `CustomOriginConfig.OriginKeepaliveTimeout` (1 to 300 seconds, default 5) is how long CloudFront
  keeps a connection to the origin after the last packet of a response. An origin that does not
  answer in time is answered 504, "The origin didn't respond before the request expired", as on AWS.
- Custom origins that resolve to loopback, private, link-local, carrier-grade NAT, or other non-routable addresses are rejected by default. Development-only private origins must be explicitly allowlisted by exact hostname.
  A refused origin is logged with the host and the setting that allows it.
- A custom origin that names this Floci itself, as `localhost`, `127.0.0.1`, `::1` or the configured
  `floci.hostname`, on a port Floci listens on (its own port, or `floci.tls.https-port` with TLS on)
  for the protocol the request uses, is served by Floci itself, so neither DNS nor the private address check applies. This is the usual local setup for a
  single-page app: a path-style S3 bucket as the origin path, fronted by the distribution's custom error
  responses. The request reaches Floci with the origin's domain as its `Host`, and dot segments cannot
  leave the origin path. A forwarded viewer `Host` is a 502, since it would route the request back to the
  distribution. The same hosts on any other port are still refused unless allowlisted.
- An origin that Floci serves itself (this Floci by its own address, an execute-api, website or Web Function endpoint,
  the load balancer of a VPC origin, or S3 for a presigned request) is asked only for the page whose path chose the
  cache behavior, which is the viewer's path decoded and normalized. A path whose dot segments can be read in more than
  one way is a 400, and a viewer with a custom policy gets a 403 unless the policy names the URL as sent or also covers
  the path without its dot segments. An origin outside Floci is sent the path as the viewer sent it, as on AWS.
- A [VPC origin](#vpc-origins) is asked on its `HTTPPort` or `HTTPSPort`, as its `OriginProtocolPolicy` and the viewer's
  protocol tell. The origin's domain name is only the `Host` and the name its certificate needs: it is not resolved,
  so the private address check does not apply.
    - An Application Load Balancer is asked at the listener it has on that port, whatever the `Host`, so the viewer's
      may be forwarded. It sees the request come from a CloudFront address. A listener of the other protocol, one
      without a certificate for the origin's domain name (or the forwarded `Host`), one that verifies client
      certificates, and no listener are a 502. That a trusted authority signed the certificate is not checked.
    - A Network Load Balancer is asked at its TCP listener. Its TLS listeners have no port on Floci's address, so one is
      a 502.
    - An EC2 instance is asked where a load balancer reaches its instance targets, while it is running.
    - With `floci.network.security-group-enforcement.enabled`, the load balancer's security groups have to admit
      CloudFront on the port: by the prefix list `com.amazonaws.global.cloudfront.origin-facing`, by the VPC's
      `CloudFront-VPCOrigins-Service-SG`, or by a range that covers CloudFront's addresses, which the VPC's own does
      not. An instance's have to name the `CloudFront-VPCOrigins-Service-SG`; a rule with the prefix list does not admit
      Floci yet. A refused request is answered 504, as on AWS, where the connection is never answered.
- A custom origin whose domain is an execute-api endpoint (`{apiId}.execute-api.{region}.amazonaws.com`) of an
  HTTP or REST API that exists in this Floci is served by Floci itself, at the address the viewer reached,
  through the same host routing as a direct call. The origin path names the stage, as on AWS. Neither DNS nor
  the private address check applies. A forwarded viewer `Host` is a 502, so use an origin request policy
  such as `Managed-AllViewerExceptHostHeader`. An execute-api domain of an API that does not exist in this
  Floci is fetched like any other custom origin. A request that the host routing would not send to the API
  (a WebSocket API, a disabled endpoint, a missing stage, or a region other than the API's) is answered 404
  `{"message":"Not Found"}` and never reaches Floci's other endpoints.
- A custom origin whose domain is the website endpoint of a bucket in Floci's default account, where a request
  without credentials looks for it (`{bucket}.s3-website-{region}.amazonaws.com`, or with a dot before the Region),
  is served by Floci itself, with the index and error documents, redirects and access checks of such a request. The
  endpoint is sent no credentials, no forwarding headers and no query string, and a bucket policy sees the request
  come from Floci, not from the viewer, so `aws:SourceIp` is not the viewer's address. Neither DNS nor the private
  address check applies, and dot segments cannot leave the origin path. An origin request over HTTPS, which the
  endpoint does not have, is a 504. As on AWS, a write is a 405, a bucket without a website configuration a 404, and
  the endpoint of another Region than the bucket's a 400. A forwarded viewer `Host` names the bucket: it serves the
  bucket named like the distribution's alias, and is a 404 when there is none. Any other website endpoint, one of
  another account's bucket too, is fetched like any other custom origin.
- A custom origin whose domain is a [Lambda Web Function](lambda-web-functions.md) endpoint of this Floci is
  served by Floci itself, at the address the viewer reached. The origin names the endpoint's
  `domainName` with or without its port, and its protocol and ports do not matter, so neither DNS nor
  the private address check applies. A forwarded viewer `Host` is a 502, as on AWS, where the endpoint's
  certificate does not name it. Under an `always-amz-auth` origin access control, Floci signs these
  requests for the distribution. An `IamAuth` endpoint then lets them through, or with IAM enforcement on
  evaluates the function's resource policy for `cloudfront.amazonaws.com`, with the distribution as
  `aws:SourceArn` and its account as `aws:SourceAccount`. Without one, an `IamAuth` endpoint answers
  with its 403 page. CloudFront forwards the viewer's `Authorization` on GET and HEAD only when the
  cache policy includes it. A forwarded `Authorization` reaches the function unless it is an AWS
  signature.
- Origin access controls and distributions follow the AWS checks for Lambda origins. CloudFront tells
  them apart by a hostname under `on.aws` with its fixed labels in lowercase, and Floci also by one
  under its own host. A Web Function endpoint needs a `lambda` origin access control with
  `always-amz-auth`, signed with `sigv4a` for a `global` endpoint and `sigv4` otherwise, and
  `always-amz-auth` is for Web Function origins only. A Lambda@Edge origin trigger is refused in
  front of an origin signed with `always-amz-auth` or `sigv4a`. The `execute-api` origin type is
  refused with `AccessDenied`, as AWS refuses it. A distribution has to name an origin access control
  that exists, and a control in use keeps its origin type, its signing protocol and whether it is
  `always-amz-auth`.
- Response headers policies validate the AWS configuration shape and are applied after the origin
  response, including CORS preflight fields, origin override behavior, custom headers, security
  headers, allowed header removals, and sampled `Server-Timing` metrics. `Pragma: server-timing`
  forces those metrics for enabled policies. Distribution writes reject unknown policy IDs, and
  policies attached to a cache behavior cannot be deleted.
- `ViewerCertificate.IAMCertificateId` must be the `ServerCertificateId` of an uploaded IAM server
  certificate: distribution create and update reject an unknown one with `InvalidViewerCertificate`,
  and `DeleteServerCertificate` returns `DeleteConflict` while a distribution references it. A blank
  value names no certificate, which is what a distribution on the CloudFront domain name sends. The
  `/cloudfront` upload path AWS documents for a certificate meant for CloudFront is not enforced, so
  a certificate uploaded anywhere serves a distribution: a deliberate divergence, with both sources
  and what would move it under Server Certificates in [IAM](iam.md).
- `ViewerCertificate.ACMCertificateArn` must name an existing ACM certificate: distribution create and
  update reject an unknown one with `InvalidViewerCertificate`. ACM lists the distribution's ARN under
  `InUseBy`, and `DeleteCertificate` returns `ResourceInUseException` while a distribution references it.
- A `ViewerCertificate` that names a certificate is held to the two rules its own entry states.
  The location is `ACMCertificateArn` or `IAMCertificateId` and "not both", and a certificate named
  in either one "must also specify values for MinimumProtocolVersion and SSLSupportMethod". Both
  refusals are `InvalidViewerCertificate` 400, which is Floci's reading rather than a published
  answer: `InvalidArgument` and `InvalidMinimumProtocolVersion` are modelled on the distribution
  writes as well, and no sentence says which one a caller gets, so both cases read as the
  certificate the request carries not being valid. The Developer Guide page that enumerates what
  `InvalidViewerCertificate` answers reaches neither case either: it names the certificate's own
  trust, its chain, its format and the names it covers. A member carried blank counts as no value, the
  way a blank location member names no certificate, and a distribution on the CloudFront domain
  name needs neither member. The rules are read before the certificate is looked up, so a request
  that breaks one is refused for the rule and not for a certificate nothing matches.
- The viewer certificate's two protocol members are held to the values they admit and to the one
  pair they cannot carry together. A `MinimumProtocolVersion` outside `SSLv3`, `TLSv1`,
  `TLSv1_2016`, `TLSv1.1_2016`, `TLSv1.2_2018`, `TLSv1.2_2019`, `TLSv1.2_2021`, `TLSv1.2_2025` and
  `TLSv1.3_2025` is `InvalidMinimumProtocolVersion` 400, which is published rather than read: that
  code's own sentence names this case. An `SSLSupportMethod` outside `sni-only`, `vip` and
  `static-ip` has no code of its own and is `InvalidArgument` 400, what this service already
  answers a member outside its shape with. `SSLv3` alongside `sni-only` is
  `InvalidProtocolSettings` 400 on `CreateDistribution`, `CreateDistributionWithTags` and
  `CopyDistribution`, whose sentence names that pair and nothing else and which is the same rule as
  the floor the member states for SNI, "you must specify TLSv1 or higher". `UpdateDistribution` has
  never declared that code and has declared `InvalidMinimumProtocolVersion` since 2015, so the
  update answers the pair with the code it declares, which is the one a caller's SDK can map, and
  keeps the pair's published sentence, so the two causes the update answers under one code stay
  apart. The pair is
  read for a distribution on a certificate of its own alone, since on the CloudFront certificate
  the policy is replaced and the value that would make the pair is discarded. Both enumerations are
  read either way.
- A distribution on the CloudFront domain name sets `CloudFrontDefaultCertificate` and is told to
  "leave all other fields empty". The member is declared `boolean`, so it is held to the four forms
  XML gives a boolean, `true`, `false`, `1` and `0`, and anything else is `InvalidArgument` 400.
  That refusal is Floci's reading: CloudFront models no error for a malformed document, and reading
  the member for the word `true` alone would let a request saying `yes` dodge every rule below. A
  certificate named beside it, in `ACMCertificateArn` or `IAMCertificateId`, contradicts the
  request's own claim and is `InvalidViewerCertificate` 400, Floci's reading again. A
  `MinimumProtocolVersion` beside it is not refused: the member's entry says CloudFront
  "automatically sets the security policy to TLSv1 regardless of the value that you set here", so
  the policy a request asks for there is replaced and the config reads back `TLSv1`. A distribution
  created with no `ViewerCertificate` at all reads the same way, the default certificate on `TLSv1`.
  The `us-east-1` restriction AWS states for ACM certificates is not enforced: a certificate is
  resolved from whatever region its ARN names, as long as it exists.
- `AWS::CloudFront::Distribution` passes `ViewerCertificate` through, on create and on update, so the
  certificate and protocol rules above apply to a stack the same way they do to the API.
- `ConnectionMode` is stored and returned by `GetDistribution`, `GetDistributionConfig`,
  `ListDistributions` and the create and update responses, and `AWS::CloudFront::Distribution`
  passes it through. It is held to `direct` and `tenant-only`; anything else is `InvalidArgument`
  400, the code this service answers a member outside its shape with. An omitted mode is reported
  as omitted, since no published sentence says which mode such a distribution reads back as, and
  is otherwise treated as `direct`: AWS refuses a `TenantConfig` on a distribution with no mode
  the same way as on a `direct` one. A distribution keeps the mode it was created in. An update
  that changes it is `IllegalUpdate` 400 ("You can't update the ConnectionMode field for this
  distribution."), and leaves the distribution and its ETag as they were.
- A `tenant-only` distribution leaves `PriceClass`, `IsIPV6Enabled` and `Aliases` out of
  `GetDistribution`, `GetDistributionConfig` and the create and update responses, as AWS does. A
  cache behavior without a cache policy gets no `ForwardedValues` echoed there either, so the config
  it reads back is one its update accepts.
- A distribution's tenant settings are held to these rules, each `InvalidArgument` 400 with the
  message AWS answers:
    - On a `tenant-only` distribution, `ForwardedValues` on any cache behavior and
      `IsIPV6Enabled: true` are refused, the message naming the field ("You can't specify the
      ForwardedValues field for a multi-tenant distribution."). An explicit
      `IsIPV6Enabled: false` is accepted, as no AWS answer records what it gets.
    - An origin's domain name or origin path holds at most two `{{name}}` parameters ("Your
      request exceeds the maximum number of parameters per field. Specify fewer parameters and try
      again."), on create and on update.
    - Each parameter is one the distribution's `TenantConfig` defines ("A parameter in the
      DistributionConfig doesn't exist in the ParameterDefinitions list. Remove the parameter and
      try again.").
    - A parameter definition is not both `Required` and given a `DefaultValue` ("One or more
      parameter definition schemas aren't valid. Review the parameters for the multi-tenant
      distribution and try again.").
    - A `direct` distribution, or one with no mode, refuses a `{{name}}` parameter in an origin
      path first ("The parameter originPath contains one or more parameters that are not valid.").
      It then refuses a `TenantConfig` ("The parameter TenantConfig cannot be set for a direct
      distribution.").
- `AWS::CloudFront::Distribution` passes `TenantConfig`, `IPV6Enabled` and each cache behavior's
  `ForwardedValues` through, so a stack is held to the same rules. A conditional `TenantConfig`
  is chosen before it is read, and one its condition leaves out is no `TenantConfig`. The other
  restrictions the Developer Guide lists for multi-tenant distributions (only `sni-only`, no
  `SSLv3`, no IAM certificate, no `Aliases` or `PriceClass` in the request) are not enforced,
  because no AWS answer records their error. An omitted `ViewerCertificate` on a `tenant-only`
  distribution reads as the default certificate, the same as on a standard one. AWS documents no
  default for that case.

- CloudFormation distribution create and update preserve `ViewerCertificate`, including resolved
  references and conditions. The CloudFormation names `AcmCertificateArn`, `IamCertificateId` and
  `SslSupportMethod` map to the corresponding CloudFront API fields.

- `AWS::CloudFront::Distribution` carries the cache behavior members Floci's `CreateDistribution`
  models: `CachePolicyId`, `OriginRequestPolicyId`, `AllowedMethods` and `CachedMethods`,
  `Compress`, `SmoothStreaming`, the TTLs, `FieldLevelEncryptionId`, `RealtimeLogConfigArn`,
  `TrustedKeyGroups`, legacy `TrustedSigners` and `ForwardedValues`, `FunctionAssociations` and
  `LambdaFunctionAssociations`. Neither path models `GrpcConfig`.
  Function and Lambda@Edge associations get the same checks as in a `CreateDistribution` request:
  each needs an ARN and an event type its kind allows. They are stored and returned, but neither
  kind runs when a viewer request is served. List properties such as `Aliases` can be written as an
  intrinsic that returns a list (`Fn::If` choosing a list, `Fn::Split`), and an `AWS::NoValue` item
  or branch is left out.
- A stack also creates the types a distribution or a function names:
  [`CloudFrontOriginAccessIdentity`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-cloudfront-cloudfrontoriginaccessidentity.html),
  [`ContinuousDeploymentPolicy`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-cloudfront-continuousdeploymentpolicy.html),
  [`FieldLevelEncryptionConfig`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-cloudfront-fieldlevelencryptionconfig.html),
  [`FieldLevelEncryptionProfile`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-cloudfront-fieldlevelencryptionprofile.html),
  [`KeyValueStore`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-cloudfront-keyvaluestore.html),
  [`MonitoringSubscription`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-cloudfront-monitoringsubscription.html) and
  [`RealtimeLogConfig`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-cloudfront-realtimelogconfig.html).
  They are stored as the API stores them (see [Stored configurations](#stored-configurations)). Whoever runs the
  stack operation needs `iam:PassRole` on the role of a real-time log configuration. A store, a log configuration
  or a distribution's subscription that is already there is not taken over: the create fails.
- A stack creates [VPC origins](#vpc-origins) with
  [`AWS::CloudFront::VpcOrigin`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-cloudfront-vpcorigin.html),
  and an origin of its distribution names one in `VpcOriginConfig`. While a distribution has the VPC origin, an update
  changes its tags, and fails when it changes anything else.
- Up to 20 custom response headers policies can be created, and one policy can be associated with
  up to 100 distributions.
- The five AWS managed response headers policy IDs are available and can be selected with
  `ListResponseHeadersPolicies?Type=managed`; `Type` uses the AWS lowercase `managed` or `custom`
  values.

## Key Value Stores

A key value store holds the key value pairs a CloudFront Function reads at the edge. The store is created
and described through the CloudFront control plane, and its keys are managed through the
`cloudfront-keyvaluestore` data plane, which Floci serves on the same port.

- A store has a name (1 to 64 letters, digits, hyphens and underscores) and an ARN,
  `arn:aws:cloudfront::<account>:key-value-store/<uuid>`. Stores are `READY` as soon as they are created.
- The data plane takes the store's ARN in the request path, percent-encoded. The AWS SDKs prepend the
  account id of that ARN to the endpoint host (`000000000000.localhost.floci.io`), which the embedded DNS
  and the generated TLS certificate already cover. The requests are signed with SigV4A; Floci reads the
  `cloudfront-keyvaluestore` signing name from its credential scope and does not verify the signature.
  With `floci.auth.validate-signatures` on, these requests are refused: signature validation does not accept
  SigV4A outside S3 yet, so leave it off when using the data plane.
- With IAM enforcement on, a tagged `CreateKeyValueStore` also requires `cloudfront:TagResource`.
  The shared generated tag-on-create check evaluates `aws:RequestTag` and `aws:TagKeys` before creating
  the store. An untagged create does not require the tagging action.
- With IAM enforcement on, the data plane is authorized as `cloudfront-keyvaluestore:<Operation>` on the store's ARN,
  and the control plane as `cloudfront:<Operation>`.
- Keys are listed in key order, 10 per page by default and up to 50 (`MaxResults`).
- Quotas: a key is at most 512 bytes, a value at most 1,024 bytes and a store at most 5 MiB, counting the
  UTF-8 bytes of every key and value. Exceeding the first two is a `ValidationException`, and exceeding the
  store size is a `ServiceQuotaExceededException`. `ItemCount` and `TotalSizeInBytes` follow the same count.
- Every key write needs the store's current data plane ETag in `If-Match`, and rotates it. `UpdateKeys`
  applies its puts and deletes together (at most 50 entries and 3 MB per request), and changes nothing when any
  entry is invalid, including a put without a `Value`. A stale or missing ETag on the
  data plane is a `ValidationException` ("Pre-Condition failed during update of Key-Value-Store"). Control-plane
  update and delete return `PreconditionFailed` (412) for stale UUID versions issued by Floci, and
  `InvalidIfMatchVersion` (400) for missing or malformed versions. Rejected requests preserve the store.
  ETags retain Floci's existing UUID representation; this does not define an AWS version format.
- The control plane and the data plane keep independent ETags: a comment update rotates only the control plane
  ETag, and a key write only the data plane ETag.
- An account can hold at most 200 stores (`EntityLimitExceeded`), and a store can be associated with at most 100
  functions (`TooManyFunctionsAssociatedToKeyValueStore`). Deleting a store also drops its tags.
- Deleting a key that is not in the store is a `ResourceNotFoundException`. In `UpdateKeys` the delete of an
  absent key is skipped.
- A function can name at most one store in `FunctionConfig.KeyValueStoreAssociations`, and only with the
  `cloudfront-js-2.0` runtime. The store has to exist (`EntityNotFound`), and a store that a function
  uses cannot be deleted (`CannotDeleteEntityWhileInUse`).
- An `AWS::CloudFront::KeyValueStore` with an `ImportSource` starts with the pairs of that file in S3,
  `{"data": [{"key": "...", "value": "..."}]}`. Whoever runs the stack operation needs `s3:GetObject` on the file and
  `s3:GetBucketLocation` on its bucket, [as on AWS](https://docs.aws.amazon.com/AmazonCloudFront/latest/DeveloperGuide/kvs-with-functions-create.html).
  The file is read once: a later change of `ImportSource` is refused, as AWS doesn't support that update.
- KVS APIs are not available to `TestFunction`, and Floci does not execute functions on edge delivery.
  A function that reads the store with `cf.kvs()` can be stored and associated; the data plane supports
  testing the code that writes those keys.

## Testing function code

`TestFunction` executes a captured DEVELOPMENT or LIVE source version in a fresh disposable
Node container. Supply its current `If-Match` version and a base64-encoded JSON event through
the normal SDK request. The response contains the captured function summary, bounded console
logs and request/response output, or a function execution error. Testing does not publish code
or change its configuration. ComputeUtilization is omitted; no AWS utilization percentage is
estimated. Viewer delivery constraints, including required headers, are not validated here.

This local runtime supports synchronous JavaScript handlers. Modules, async handlers, KVS APIs,
edge delivery, and complete CloudFront JavaScript runtime compatibility are not implemented.
Each call uses a stock Node 22 image and Docker as its isolation boundary; Node VM contexts alone
are not a security boundary. The container has no network, host mounts, Docker socket or caller
credential environment. It runs as uid/gid 1000 with a read-only filesystem, all capabilities
dropped, no new privileges, 128 MiB memory including swap, one CPU and a 64-task PID limit.
The common manager may copy Floci's public CA certificate and public trust settings into it;
no private CA key or credential is intentionally provided.

Four calls may be admitted at once, with no waiting queue. Event input is limited to 40,960 UTF-8
bytes, local source to 10 KiB, output to 40,960 bytes and logs to 100 lines / 8 KiB. Evaluation
inside the VM has a two-second timeout. An independent five-second watchdog is armed before
container start and requests strict removal even if the start response or output attachment is
blocked. Docker image preparation and transport calls use the common manager's deadlines;
Docker unavailability can delay HTTP completion and confirmed removal. Failed or uncertain
cleanup retains the invocation and its capacity until a later strict cleanup confirms absence.
A failed create with no returned container ID remains uncertain even if its unique name is initially
absent; it is reconciled only after an owned container is observed and removed. This uncertainty
can prevent reset from clearing storage.
Reset closes admission and must drain these receipts before storage is cleared.

The execution deadline stops once a complete, bounded result has been collected. Strict container
cleanup then keeps its separate 30-second confirmation budget and retains the invocation's capacity
until removal is confirmed. A genuine emulator reset still cancels the response during cleanup.

IAM checks `cloudfront:TestFunction` on the function ARN and its current resource tags. Its new
snapshot/tag reads do not migrate legacy rows. Source capture is synchronized with the existing
function writers; a later update or publication cannot replace the captured result's version.
IAM evaluation and later snapshot capture are separate operations. Function records retain the
existing account/global storage semantics and do not persist independent partition provenance;
the response ARN captures the request's partition. Existing tag rows remain ARN-scoped.

## Configuration

| Property | Env var | Default | Description |
|---|---|---|---|
| `floci.services.cloudfront.enabled` | `FLOCI_SERVICES_CLOUDFRONT_ENABLED` | `true` | Enable or disable the service |
| `floci.services.cloudfront.function-runtime-image` | `FLOCI_SERVICES_CLOUDFRONT_FUNCTION_RUNTIME_IMAGE` | `node:22-alpine@sha256:83d923b3c7447fd998cbada9d918d67f64efc7375a104f4ce681f0e8cd496400` | Image for each disposable TestFunction process |
| `floci.services.cloudfront.domain-suffix` | `FLOCI_SERVICES_CLOUDFRONT_DOMAIN_SUFFIX` | unset | Domain suffix for generated distribution domain names. Unset, it follows the request's partition: `cloudfront.net`, or `cloudfront.cn` in China. A configured suffix applies in every partition |
| `floci.services.cloudfront.allowed-private-origin-hosts` | `FLOCI_SERVICES_CLOUDFRONT_ALLOWED_PRIVATE_ORIGIN_HOSTS` | `[]` | Exact custom-origin hosts permitted to resolve to private/non-routable addresses (comma-separated in the environment variable) |

## CLI Examples

For an executable OAC example with direct-S3 and unrelated-distribution negative
checks, see [Private S3 origin example](cloudfront-private-origin.md).

```bash
export AWS_ENDPOINT_URL=http://localhost:4566
export AWS_DEFAULT_REGION=us-east-1
export AWS_ACCESS_KEY_ID=test
export AWS_SECRET_ACCESS_KEY=test

# Create a distribution with an S3 origin
aws cloudfront create-distribution --distribution-config '{
  "CallerReference": "ref-1",
  "Enabled": true,
  "Comment": "my distribution",
  "Origins": {
    "Quantity": 1,
    "Items": [{
      "Id": "my-origin",
      "DomainName": "mybucket.s3.amazonaws.com",
      "S3OriginConfig": {"OriginAccessIdentity": ""}
    }]
  },
  "DefaultCacheBehavior": {
    "TargetOriginId": "my-origin",
    "ViewerProtocolPolicy": "redirect-to-https",
    "CachePolicyId": "658327ea-f89d-4fab-a63d-7e88639e58f6",
    "AllowedMethods": {"Quantity": 2, "Items": ["GET","HEAD"]},
    "Compress": true
  }
}'

# Get a distribution
aws cloudfront get-distribution --id E1Z2X3C4V5B6N7

# List distributions
aws cloudfront list-distributions

# Create a cache invalidation
aws cloudfront create-invalidation \
  --distribution-id E1Z2X3C4V5B6N7 \
  --invalidation-batch '{
    "CallerReference": "inv-1",
    "Paths": {"Quantity": 1, "Items": ["/*"]}
  }'

# Create an OAI (Origin Access Identity)
aws cloudfront create-cloud-front-origin-access-identity \
  --cloud-front-origin-access-identity-config \
  "CallerReference=oai-1,Comment=my-oai"

# Create an OAC (Origin Access Control)
aws cloudfront create-origin-access-control \
  --origin-access-control-config '{
    "Name": "my-oac",
    "Description": "",
    "OriginAccessControlOriginType": "s3",
    "SigningBehavior": "always",
    "SigningProtocol": "sigv4"
  }'

# Create a cache policy
aws cloudfront create-cache-policy --cache-policy-config '{
  "Name": "my-cache-policy",
  "DefaultTTL": 86400,
  "MinTTL": 0,
  "MaxTTL": 31536000,
  "ParametersInCacheKeyAndForwardedToOrigin": {
    "EnableAcceptEncodingGzip": true,
    "EnableAcceptEncodingBrotli": true,
    "HeadersConfig": {"HeaderBehavior": "none"},
    "CookiesConfig": {"CookieBehavior": "none"},
    "QueryStringsConfig": {"QueryStringBehavior": "none"}
  }
}'

# Disable and delete a distribution
ETAG=$(aws cloudfront get-distribution --id E1Z2X3C4V5B6N7 \
  --query 'ETag' --output text)
aws cloudfront update-distribution --id E1Z2X3C4V5B6N7 \
  --if-match "$ETAG" \
  --distribution-config '...(config with Enabled: false)...'
ETAG=$(aws cloudfront get-distribution --id E1Z2X3C4V5B6N7 \
  --query 'ETag' --output text)
aws cloudfront delete-distribution --id E1Z2X3C4V5B6N7 --if-match "$ETAG"
```

## Downloading over HTTPS

A distribution's own domain name (`{id}.cloudfront.net` by default) resolves to nothing local, so
address the distribution by one of its local delivery hostnames instead. `*.cloudfront.localhost.floci.io`
resolves to `127.0.0.1` through public DNS and works on Linux, macOS and in containers.
`*.cloudfront.localhost` needs no DNS at all but only resolves where the runtime handles `.localhost`
itself, which macOS and browsers do and Debian-based images do not.

Start Floci with [TLS](../configuration/tls.md) enabled and trust its CA once:

```bash
docker run -e FLOCI_TLS_ENABLED=true -p 4566:4566 floci/floci:latest
curl -s http://localhost:4566/_floci/ca.pem -o floci-root-ca.pem
```

Sign the URL of the hostname you download from — the port is part of what a canned policy signs —
and fetch it:

```bash
HOST=e1z2x3c4v5b6n7.cloudfront.localhost.floci.io:4566

SIGNED=$(aws cloudfront sign \
  --url "https://$HOST/hello.txt" \
  --key-pair-id K2JCJMDEHXQW5F \
  --private-key file://private_key.pem \
  --date-less-than 2026-12-31T00:00:00Z)

curl --cacert floci-root-ca.pem "$SIGNED"
```

To drop the `:4566`, publish the HTTPS port Floci also binds when TLS is on (`-p 443:443`, see
`FLOCI_TLS_HTTPS_PORT`) and sign `https://e1z2x3c4v5b6n7.cloudfront.localhost.floci.io/hello.txt`.

Set `FLOCI_SERVICES_CLOUDFRONT_DOMAIN_SUFFIX=cloudfront.localhost.floci.io` to have
`CreateDistribution` return that hostname as the `DomainName`, so test code can sign the API response
as it is.

### Behind a reverse proxy

When a proxy terminates HTTPS and forwards HTTP to Floci, sign the browser-visible HTTPS URL,
including its external hostname, port and path. Floci rebuilds the signed resource from the
request scheme and host, so it must receive the external scheme through trusted proxy headers.
A signature made for `https://` does not match a resource rebuilt as `http://`.

For a proxy that preserves `Host` and sets `X-Forwarded-Proto` and `X-Forwarded-Port`,
configure the Floci container with:

```yaml
environment:
  QUARKUS_HTTP_PROXY_PROXY_ADDRESS_FORWARDING: "true"
  QUARKUS_HTTP_PROXY_ALLOW_X_FORWARDED: "true"
  QUARKUS_HTTP_PROXY_ALLOW_FORWARDED: "false"
  QUARKUS_HTTP_PROXY_ENABLE_FORWARDED_HOST: "true"
  QUARKUS_HTTP_PROXY_TRUSTED_PROXIES: "<proxy source IP or CIDR>"
```

Replace the placeholder with the proxy's source address **as seen by Floci**. In Docker this may
be a bridge or gateway address rather than the host's loopback address. Quarkus ignores forwarded
headers from peers outside `QUARKUS_HTTP_PROXY_TRUSTED_PROXIES`; a missing proxy address leaves
Floci seeing HTTP and a valid HTTPS URL fails with `Signature does not match the policy`.

For example, when signing `https://e1z2x3c4v5b6n7.cloudfront.localhost.floci.io:19443/hello.txt`,
the proxy should forward these headers to Floci:

```http
Host: e1z2x3c4v5b6n7.cloudfront.localhost.floci.io:19443
X-Forwarded-Proto: https
X-Forwarded-Port: 19443
```

A non-default external port needs `X-Forwarded-Port`, even when the proxy preserves `Host`.
Applying `X-Forwarded-Proto` resets Quarkus' port, so preserving `Host` alone rebuilds the URL
without `:19443` and fails the signature check. Alternatively, send `X-Forwarded-Host` with
the external hostname **and port**; the forwarded-host setting above enables its use. A
request whose forwarded host is more than a host and a port is answered `400`.

The proxy must replace client-supplied forwarded headers, and the trusted-proxy list should cover
only its actual peers. See [Quarkus reverse-proxy configuration](https://quarkus.io/version/3.40/guides/http-reference/#running-behind-a-reverse-proxy)
for other header layouts.

With these settings a valid proxy HTTPS signed URL succeeds; missing, expired or invalid
signatures must still return 403. Verify those cases through the proxy after configuring it.

## Not Supported (Phase 2)

- Continuous deployment: a policy never diverts a primary distribution's requests to its staging
  distribution (see [Stored configurations](#stored-configurations))
- Delivering real-time logs, and encrypting fields with field-level encryption
- Checking viewer requests against a distribution's `WebACLId` or `Restrictions`, and writing its access logs
  (`Logging`): these settings are stored and returned, from a request as from a stack
- `TestFunction` execution (function is stored, not executed)
- Serving RTMP for a streaming distribution (deprecated by AWS)
- Anycast IP lists
- Importing keys into a key value store from S3 through the API: `CreateKeyValueStore` with an `ImportSource` is
  rejected with `InvalidArgument`; a stack can do it
- Running CloudFront Functions, so the key value store can only be read and written through its API, not
  from a function with `cf.kvs()`
- Running Lambda@Edge functions: a `LambdaFunctionAssociations` entry is validated and stored, and a
  request is served without invoking it
- Viewer mutual TLS: a viewer is not asked for a certificate, and there are no trust stores and no connection
  functions. A distribution whose `ViewerMtlsConfig` names a trust store, or whose
  `ConnectionFunctionAssociation` names a function, is `EntityNotFound` 404 on create and on update, and fails
  in a stack. A stored distribution goes on as it was made, and a stack update that leaves the two as they were
  is not refused for them. A `ViewerMtlsConfig` that names no trust store is accepted and not applied, whatever
  its `Mode`
- Publishing the additional metrics a monitoring subscription turns on
- Persistent edge caching and global CDN propagation
- Forwarding POST, PUT, PATCH and DELETE without a presigned query to S3 origins. AWS passes them to
  S3, which evaluates them against the bucket policy (OAC supports `PUT` and `DELETE`); Floci's
  in-process S3 origin answers them with 403 `Access Denied`, as S3 does for a request that holds no
  write grant. A presigned request is forwarded: see the S3 origin notes above.

### Key value store version checks

The control plane keeps an ETag separate from the data plane's ETag. Updating a comment changes only the
control ETag; writing keys changes only the data ETag. `UpdateKeyValueStore` and `DeleteKeyValueStore`
return `412 PreconditionFailed` for a valid but stale control ETag, and `400 InvalidIfMatchVersion` for a
missing or malformed version. Rejected requests preserve the store and its current versions. Floci keeps
accepting the UUID versions it issues and persists; it also recognizes the observed CloudFront `E` plus
13 uppercase alphanumeric form. This is a bounded compatibility rule, not a published AWS format guarantee.

The dev backport adds IAM route and resource coverage for these five KVS control operations and the six
`cloudfront-keyvaluestore` data operations. Other CloudFront control operations keep their previous IAM
coverage. Native SDK tests use canonical SigV4A credentials with IAM enforcement; enabling the optional
`validate-signatures` setting still rejects SigV4A in the existing global signature filter. This feature
adds no SigV4A cryptographic verification or CloudFront Function execution engine.
