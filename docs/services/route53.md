# Route53

Route53 emulation supporting hosted zones, reusable delegation sets, resource record sets, health checks, change tracking, and tagging. Private hosted zones provide embedded DNS resolution for cluster containers such as EKS and workloads wired to Floci's embedded DNS server.

## Supported Operations

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `TestDNSAnswer` | `GET /2013-04-01/testdnsanswer`. Evaluates supported records in a selected public hosted zone; see limitations below. |
| `CreateReusableDelegationSet` | `POST /2013-04-01/delegationset`. Optionally promotes an existing public zone with `HostedZoneId`. |
| `GetReusableDelegationSet` | `GET /2013-04-01/delegationset/{Id}` |
| `DeleteReusableDelegationSet` | `DELETE /2013-04-01/delegationset/{Id}`. Refuses to delete a set in use by a zone. |
| `ListReusableDelegationSets` | `GET /2013-04-01/delegationset`. Paginates with `marker` / `maxitems`. |
| `CreateHostedZone` | `POST /2013-04-01/hostedzone`. A `<VPC>` element in the request creates a private zone and records the first VPC association. |
| `GetHostedZone` | `GET /2013-04-01/hostedzone/{Id}`. Private zones include their `<VPCs>` list. |
| `UpdateHostedZoneComment` | `POST /2013-04-01/hostedzone/{Id}` |
| `UpdateHostedZoneFeatures` | `POST /2013-04-01/hostedzone/{Id}/features`. Turns [features](#tiers-features-and-change-guardrails) on or off, all or none of a request. |
| `UpdateHostedZoneTier` | `POST /2013-04-01/hostedzone/{Id}/tier`. Moves the zone to another tier. |
| `DeleteHostedZone` | `DELETE /2013-04-01/hostedzone/{Id}` |
| `ListHostedZones` | `GET /2013-04-01/hostedzone` |
| `ListHostedZonesByName` | `GET /2013-04-01/hostedzonesbyname` |
| `AssociateVPCWithHostedZone` | `POST /2013-04-01/hostedzone/{Id}/associatevpc`. Private zones only; cross-account associations require prior authorization. |
| `DisassociateVPCFromHostedZone` | `POST /2013-04-01/hostedzone/{Id}/disassociatevpc`. Refuses to remove the last association (`LastVPCAssociation`). |
| `CreateVPCAssociationAuthorization` | `POST /2013-04-01/hostedzone/{Id}/authorizevpcassociation`. Must be called by the hosted-zone owner. |
| `DeleteVPCAssociationAuthorization` | `POST /2013-04-01/hostedzone/{Id}/deauthorizevpcassociation`. Must be called by the hosted-zone owner; success has an empty response body. |
| `ListVPCAssociationAuthorizations` | `GET /2013-04-01/hostedzone/{Id}/authorizevpcassociation`. Paginates with `maxresults` / `nexttoken`. |
| `ListHostedZonesByVPC` | `GET /2013-04-01/hostedzonesbyvpc?vpcid=…&vpcregion=…`. Paginates with `maxitems` / `nexttoken`. |
| `GetHostedZoneCount` | `GET /2013-04-01/hostedzonecount` |
| `ChangeResourceRecordSets` | `POST /2013-04-01/hostedzone/{Id}/rrset` |
| `ListResourceRecordSets` | `GET /2013-04-01/hostedzone/{Id}/rrset`. Paginates with `maxitems` and resumes with `name` / `type` / `identifier`; a page cut inside one name and type answers with `NextRecordIdentifier`. A `type` given without a `name`, or a `maxitems` below 1, is refused with `InvalidInput`. |
| `GetChange` | `GET /2013-04-01/change/{Id}` |
| `CreateHealthCheck` | `POST /2013-04-01/healthcheck` |
| `GetHealthCheck` | `GET /2013-04-01/healthcheck/{HealthCheckId}` |
| `DeleteHealthCheck` | `DELETE /2013-04-01/healthcheck/{HealthCheckId}` |
| `ListHealthChecks` | `GET /2013-04-01/healthcheck` |
| `UpdateHealthCheck` | `POST /2013-04-01/healthcheck/{HealthCheckId}` |
| `CreateQueryLoggingConfig` | `POST /2013-04-01/queryloggingconfig`. One configuration per hosted zone; the log group must exist in the caller's account and, with IAM enforcement on, a CloudWatch Logs resource policy must allow `route53.amazonaws.com` to write to it, and the caller is checked on the hosted zone's ARN. |
| `GetQueryLoggingConfig` | `GET /2013-04-01/queryloggingconfig/{Id}` |
| `DeleteQueryLoggingConfig` | `DELETE /2013-04-01/queryloggingconfig/{Id}` |
| `ListQueryLoggingConfigs` | `GET /2013-04-01/queryloggingconfig`. Filters by `hostedzoneid`; paginates with `maxresults` / `nexttoken`. |
| `GetHealthCheckCount` | `GET /2013-04-01/healthcheckcount` |
| `CreateCidrCollection` | `POST /2013-04-01/cidrcollection`. A repeated name and `CallerReference` answers with the existing collection. See [IP-based routing](#ip-based-routing). |
| `ChangeCidrCollection` | `POST /2013-04-01/cidrcollection/{CidrCollectionId}`. Makes up to 100 changes or none, against `CollectionVersion` when given. |
| `DeleteCidrCollection` | `DELETE /2013-04-01/cidrcollection/{CidrCollectionId}`. Refuses a collection that holds a location or that a record set names. |
| `ListCidrCollections` | `GET /2013-04-01/cidrcollection`. Paginates with `maxresults` / `nexttoken`. |
| `ListCidrLocations` | `GET /2013-04-01/cidrcollection/{CidrCollectionId}`. Paginates with `maxresults` / `nexttoken`. |
| `ListCidrBlocks` | `GET /2013-04-01/cidrcollection/{CidrCollectionId}/cidrblocks`. Filters by `location`; paginates with `maxresults` / `nexttoken`. |
| `ListTagsForResource` | `GET /2013-04-01/tags/{ResourceType}/{ResourceId}` |
| `ListTagsForResources` | `POST /2013-04-01/tags/{ResourceType}` |
| `ChangeTagsForResource` | `POST /2013-04-01/tags/{ResourceType}/{ResourceId}` |
| `GetAccountLimit` | `GET /2013-04-01/accountlimit/{Type}` |
| `GetHealthCheckStatus` | `GET /2013-04-01/healthcheck/{HealthCheckId}/status` |
| `GetDNSSEC` | `GET /2013-04-01/hostedzone/{Id}/dnssec`. See [DNSSEC signing](#dnssec-signing). |
| `EnableHostedZoneDNSSEC` | `POST /2013-04-01/hostedzone/{Id}/enable-dnssec` |
| `DisableHostedZoneDNSSEC` | `POST /2013-04-01/hostedzone/{Id}/disable-dnssec` |
| `CreateKeySigningKey` | `POST /2013-04-01/keysigningkey` |
| `ActivateKeySigningKey` | `POST /2013-04-01/keysigningkey/{HostedZoneId}/{Name}/activate` |
| `DeactivateKeySigningKey` | `POST /2013-04-01/keysigningkey/{HostedZoneId}/{Name}/deactivate` |
| `DeleteKeySigningKey` | `DELETE /2013-04-01/keysigningkey/{HostedZoneId}/{Name}` |
| `GetHostedZoneLimit` | `GET /2013-04-01/hostedzonelimit/{HostedZoneId}/{Type}` |
<!-- floci:actions:end -->

## Behavior

- All changes return status `INSYNC` immediately (no async propagation simulation).
- Every new hosted zone automatically gets SOA and NS records at the zone apex. These records cannot be deleted.
- `DeleteHostedZone` fails with `HostedZoneNotEmpty` if the zone contains records other than the apex SOA and NS, or has DNSSEC signing enabled, and with `InvalidInput` while accelerated recovery is enabled.
- `ChangeResourceRecordSets` validates all changes atomically before applying any.
- Supported change actions: `CREATE`, `UPSERT`, `DELETE`.
- Alias deletion treats target DNS names without regard to ASCII letter case and accepts an optional trailing dot. The target hosted-zone ID, health-evaluation setting, and other record values must still match; a rejected change batch does not apply its other changes.
- With public AWS API routing enabled, an exact peer in `FLOCI_NETWORK_VPC_ROUTING_PUBLIC_AWS_API_HOSTS` retains its configured public transport when its alias names a ready native ALB, including an internal ALB in another VPC. Floci validates the unique existing target, canonical hosted-zone ID, and native frontend readiness before selecting that transport. When the alias resolves to the native public ALB transport, VPC callers keep that destination and the ALB certificate instead of switching to the API bridge. Ordinary aliases retain caller-scoped DNS resolution. A record in a public hosted zone answers for a declared peer; a zone that covers the peer's name without a record for it does not, and the peer keeps its configured transport.
- Hosted zone IDs are returned with the `/hostedzone/` prefix in XML responses (e.g. `/hostedzone/Z1PA6795UKMFR9`). The AWS SDK strips this prefix client-side.
- Health check IDs are plain UUIDs without a prefix.
- `CreateHealthCheck` with a `CallerReference` already in use returns that health check when the settings match, so an SDK retry succeeds, and fails with `HealthCheckAlreadyExists` when they differ. A deleted health check's reference can be reused at once; AWS keeps refusing it for some days.
- A CIDR collection takes IPv4 blocks from /1 to /24 and IPv6 blocks from /1 to /48 without host bits. A block belongs to one location, and a location exists while it holds a block. An account has at most 5 collections, each with at most 1000 blocks.
- A record set with a `CidrRoutingConfig` must name a `SetIdentifier`, an existing collection and one of its locations, or `*` for the default location. Record sets of the same name and type are either all routed by CIDR, through the same collection, or none is, and a private hosted zone takes none. A change batch is checked against what it leaves, so one batch can take the records of a name to another collection. See [IP-based routing](#ip-based-routing) for the answers.
- Tags are supported for both `hostedzone` and `healthcheck` resource types.
- Query logging configurations are stored and returned, and are deleted with their hosted zone. Floci does not deliver query logs, and does not require the log group to be in `us-east-1`.
- A hosted zone is private when `CreateHostedZone` carries a `<VPC>` element; `HostedZoneConfig.PrivateZone` is response-only.
- `AssociateVPCWithHostedZone` rejects public zones with `PublicZoneVPCAssociation`, and `DisassociateVPCFromHostedZone` rejects removing the last VPC with `LastVPCAssociation`.
- Associating a VPC that is already attached to another zone with the same name fails with `ConflictingDomainExists`.
- Cross-account association follows the Route 53 authorization lifecycle: the hosted-zone owner authorizes the VPC, the VPC account associates it, and the hosted-zone owner can then delete the authorization without removing the association.
- A cross-account association without a matching authorization fails with `NotAuthorizedException`.
- Private hosted zones support up to 300 VPC associations and up to 1000 outstanding cross-account VPC association authorizations, matching the documented Route 53 default quotas.
- Set `FLOCI_SERVICES_ROUTE53_VPC_ASSOCIATION_CONTROL_PLANE_DELAY_MS` above `0` to emulate a short in-flight control-plane window for retry testing. During that window, a subsequent `AssociateVPCWithHostedZone` for the same hosted zone returns `PriorRequestNotComplete`; overlapping create/delete authorization requests return `ConcurrentModification`. These are the retryable overlap errors documented by Route 53 for those operations.

## Tiers, features and Change Guardrails

`CreateHostedZone`, `UpdateHostedZoneTier`, `UpdateHostedZoneFeatures` and an `AWS::Route53::HostedZone` set
the tier of a hosted zone and the features that are off by default. `GetHostedZone` and the lists show them.
Both updates take `DryRun`. They are complete at once: accelerated recovery goes from `DISABLED` to `ENABLED`
without the states between, and Floci runs in one place, so it changes nothing about an answer.

A private hosted zone with public DNS fallback answers the names it has records for. A query for any other name
in its domain, from a VPC it is associated with, goes to public DNS instead of getting `NXDOMAIN`. A name that
exists without a record of the requested type still gets no data, and a name the zone delegates is not looked
up elsewhere.

A Change Guardrail refuses the whole request of `ChangeResourceRecordSets`, also one of a stack, with
`InvalidChangeBatch` and the name of the guardrail. A stack's rollback, which writes back what was there, is held
against none; AWS doesn't say so. A guardrail judges the zone as it would be after the request:

| Guardrail | Refuses |
|---|---|
| `ALIAS_TARGET_CHECK` | The delete of a record that an alias in the zone points to. |
| `NS_FORMAT_CHECK` | An NS value that contains `awsdns` and doesn't have the form of a Route 53 name server. |
| `NS_DELEGATION_AUTHORITY_CHECK` | A delegation to Route 53 name servers that serve no public hosted zone of that name in Floci, in any account. |
| `NS_OCCLUSION_CHECK` | A record at or under a delegated name, and a delegation that would hide records. |
| `ACTIVE_RECORD_CHECK` | The delete of a record that answered a query, when no other record would answer its clients. |
| `ACTIVE_DELEGATION_CHECK` | The delete of a delegation that is in use. |

A record or delegation is in use for 15 minutes and its TTL after the last query, one hour at most. Floci counts
what its own DNS server answers, keeps that in memory alone, and forgets it when it restarts.

A stack asks for `route53:UpdateHostedZoneTier` and `route53:UpdateHostedZoneFeatures` when it changes them, and
puts a tier or a feature its template no longer names back to the default. It turns accelerated recovery off
before it deletes the zone, which needs `route53:UpdateHostedZoneFeatures` too.

## Testing public DNS answers

`TestDNSAnswer` evaluates records in the caller's selected public hosted zone.
It returns stored DNS presentation values (including quoted TXT chunks), the
submitted record name and type, a member of the zone's assigned delegation set,
and a DNS response code. Exact names, wildcards, empty nonterminals, `NXDOMAIN`
and `NOERROR` without answer data follow the existing record lookup rules.
Simple records, weighted and [IP-based](#ip-based-routing) selection, and
`A`/`AAAA` aliases to records in the same zone are supported. Subdomain NS
delegations are referrals and are not returned as answer data; DS records at a delegation owner remain parent-zone
answers.

The operation validates IPv4/IPv6 resolver and EDNS client subnet options.
Geolocation, latency, failover, [AZ-affinity](#az-affinity-routing), health-evaluated, and other
unsupported routing policies return `REFUSED`; resolver and subnet options do not alter simple or
weighted selection. For IP-based records the client is the EDNS client subnet,
24 bits of an IPv4 and 64 bits of an IPv6 address when no mask is given, or the
resolver without one. A request with neither gets the default record. External
aliases, CNAME chasing, alias cycles, alias chains
beyond eight visited names, and queries outside the selected zone also return
`REFUSED`. This is an in-process answer
simulation with `Protocol=UDP`; it does not contact external resolvers or
simulate packet-size limits, TCP fallback, DNSSEC, or recursive resolution.
Private zones return `InvalidInput`; missing or other-account zones return
`NoSuchHostedZone`. With IAM enforcement enabled, access requires
`route53:TestDNSAnswer` on `Resource: "*"`.

## Private Hosted Zone DNS Resolution

Floci resolves private hosted zone DNS records directly through its embedded DNS server on port 53. Cluster containers (such as EKS k3s containers) and workloads wired to embedded DNS automatically query Floci as their primary resolver.

When Floci runs as a host process, set `FLOCI_DNS_LISTEN_ADDRESS` to a local IPv4
address reachable from its workload containers. This starts the same UDP and
TCP resolver on port 53 and advertises that address to spawned containers.
Startup fails if the explicit address is invalid or either listener cannot
bind. The host process needs permission to bind port 53. Leave the setting
unset for automatic container DNS only.

- **Workload Origins**: EC2 uses its runtime metadata address registrations, including address reconciliation and removal. ECS `awsvpc` tasks register their actual container or shared-namespace addresses and revoke them on failed launch, stop, and cleanup. Bridge and host tasks use the VPC of their registered, running EC2 container instance when that instance resolves in the task account and region. DNS lookup does not inspect Docker. A workload without a known VPC does not borrow a default VPC. Conflicting runtime origins return DNS REFUSED before record lookup or forwarding.
- **Record Types**: Resolves IPv4 `A` records (including `CNAME` and `ALIAS` target chasing across private zones, EC2 internal names, and external hostnames). A target that is one of Floci's own names, under `localhost.floci.io`, `localhost.localstack.cloud`, `FLOCI_HOSTNAME` or a `FLOCI_DNS_EXTRA_SUFFIXES` suffix, resolves to Floci's container IP, the address the embedded DNS server answers that name with. When a private CNAME targets a public hostname, Floci resolves the target addresses off the event loop so container stub resolvers succeed. Multiple values are returned as separate answers. Simple private `SRV` record sets also resolve, preserving each value's priority, weight (including zero), port, target, and the record set TTL. The target `.` encodes an unavailable service. Malformed SRV values and SRV sets requiring routing policies or health evaluation return REFUSED; SRV CNAME chasing is not implemented. Simple private `PTR` record sets resolve the same way, so a private zone for a range, such as `0.10.in-addr.arpa`, names its addresses in place of [their private DNS names](route53resolver.md#resolver-rules-and-dns-resolution).
- **TTL and Negative Answers**: Answers carry the record set's `TTL`. A chased `CNAME` chain is flattened to `A` records, so it answers with the shortest TTL in the chain; an alias answers with its target's TTL, and an alias or `CNAME` to a name outside the private zones answers with at most 60 seconds, since Floci cannot see that target's TTL. A name absent from the zone receives NXDOMAIN; a name that exists without the requested record type (only `TXT`, for example, or only records beneath it) receives NOERROR with no answers. A private `CNAME` chain preserves that distinction from its target, including after the target is created or deleted. A wildcard record such as `*.example.internal` answers only when neither the name nor an ancestor closer than the wildcard exists, so a record at `api.team.example.internal` keeps the wildcard from answering for `team.example.internal` or anything beneath it.
- **Zone Visibility and Fallthrough**: The querying managed workload identifies the caller account, region and VPC. Private answers, including aliases and CNAMEs, use only zones associated with that VPC. Association filtering happens before choosing the most specific zone. An unknown or unassociated caller uses public DNS; an associated private zone with no matching record answers negatively without falling back to public records, unless [public DNS fallback](#tiers-features-and-change-guardrails) is enabled for it. Association and disassociation changes apply to subsequent queries. Cloud Map uses the same backing-zone visibility rules.
- **Resolver Rule Precedence**: A Route 53 Resolver rule associated with the querying container's VPC takes precedence over a private hosted zone that matches the same name, as it does in AWS: the query is forwarded to the rule's targets instead of answered from the zone. See [Route 53 Resolver](route53resolver.md#resolver-rules-and-dns-resolution).
- **Zero-Restart Propagation**: Record changes via `ChangeResourceRecordSets` take effect immediately without restarts. A deleted name can still answer for its TTL, see [A deleted name in the resolver's cache](#a-deleted-name-in-the-resolvers-cache).
- **Kubernetes and external-dns Compatibility**: In-cluster controllers like `external-dns` provisioning Route 53 private records for Services or Ingresses are immediately resolvable.

### A deleted name in the resolver's cache

On AWS the resolver of a VPC "caches queries that originate in your VPCs, and responds from the cache whenever possible"
([Resolver query logging](https://docs.aws.amazon.com/Route53/latest/DeveloperGuide/resolver-query-logs.html)), so a name
that has been deleted still answers for up to its TTL. With `FLOCI_DNS_RESOLVER_CACHE=true`, which the
[`aws` profile](../configuration/fidelity.md) sets, Floci answers so, too:

- A name that was asked for goes on getting its last answer once it is gone, until the TTL of that answer has passed. The
  TTL in it is what is left of that time. An alias has the TTL of its target, 60 seconds for a load balancer.
- The clients of a VPC share what its resolver was asked, and so do all clients in no VPC. On AWS not every instance of a VPC
  gets a cached answer that another one asked for, so do not rely on it there.
- A name that nobody asked for within its TTL is gone at once. A new or changed record answers at once, and that a name does
  not exist is never kept.
- It holds for every name that Floci answers from a resource: records of hosted zones, load balancers, databases, Cloud Map
  services. What a Resolver rule forwards or DNS Firewall blocks is not answered from there.
- Only the name goes on answering. What it led to may be gone, and a connection to a deleted load balancer fails.
- A [state reset](../configuration/endpoints.md) forgets every name that was asked for.

Whether that is on or not, an answer to a client in a VPC has the flags of its resolver: recursion is available (`ra`), and
it is not authoritative (no `aa`).

## Public Authoritative DNS

The same embedded UDP and TCP server serves stored public `A`, `AAAA`, `TXT`, `NS`, and `SOA` records with authoritative answers and their configured TTLs. Explicit public address records take precedence over broad AWS endpoint suffix spoofing, so a local fixture can route one hostname to its own listener. With spoofing on, a Route 53 private hosted zone associated with the querying VPC also takes precedence over the spoofed answer for an AWS endpoint name, for that VPC alone: this is the pattern that points a VPC at a centralized endpoint. The zone answers as it holds the name: its `A` records, NODATA for other types, or NXDOMAIN for a name it does not hold. In any private zone, a `CNAME` or alias whose target is a name Floci spoofs (not one of its private zones) now receives Floci's spoofed address for that client instead of an upstream lookup. Every other client keeps the spoofed answer. Floci's own names and EC2 internal names are not affected, and, as for every name Floci answers itself, a Resolver forwarding rule does not steer these names (on AWS a rule takes precedence over a private zone). DNS clients must be able to reach Floci on UDP and TCP port 53. The HTTP endpoint published by Testcontainers wrappers does not publish these DNS listeners. Host clients need explicit port mappings; containers on the same network can query Floci's container address directly.

For a Floci container attached to multiple Docker networks, `FLOCI_DOCKER_NETWORK` selects the network name or ID shared with its service containers. Embedded DNS advertises Floci's address on that network, including the default Route53 nameserver names. Private CNAMEs targeting emulator names use the same address. An explicitly configured network that cannot be inspected or is not attached prevents DNS initialization instead of advertising an unrelated interface. Without an explicit network, Floci prefers its container's creation network, then another usable attachment. Later VPC attachments therefore do not change the advertised address on restart. The system-hostname fallback applies when Docker inspection is unavailable.

For a Docker host client, publish DNS separately from HTTP, for example `-p 127.0.0.1:5353:53/udp -p 127.0.0.1:5353:53/tcp`, then query `dig @127.0.0.1 -p 5353 example.com TXT`. Add `+tcp` to select TCP explicitly. Configure both bindings when using a Testcontainers wrapper; its standard HTTP port mapping is insufficient.

The longest matching public zone answers. Missing names return NXDOMAIN; existing names without the requested supported type return NOERROR with no answers. Both include the zone SOA with the smaller of its TTL and minimum field for negative caching. Address queries under an emulator suffix are an exception, described below. Changes and deletes affect DNS through the same stored record sets as the Route 53 API.

Public `A` aliases can target an existing API Gateway custom domain's reported regional
or edge endpoint. Resolution verifies its reported hosted-zone ID and refuses unknown,
deleted or ambiguous targets. The source does not infer ownership from a hostname suffix.
Deleting the alias while keeping its hosted zone returns NXDOMAIN; an external transport
fallback does not conceal that missing native record.

The answer uses Floci's API listener. With native public routing enabled, a known VPC
caller receives the public API bridge address and remains subject to its NAT, route and
security-group rules. Unknown callers retain the ordinary listener address. This uses
the existing custom-domain API routing; it does not add CloudFront distribution behavior
or private API Gateway custom-domain support.

Public `A` aliases can target an existing Classic load balancer when VPC frontends are enabled. The target DNS name, including the optional `dualstack.` prefix, and canonical hosted-zone ID must identify that load balancer. Answers use its current frontend addresses and 60-second TTL, including when the public zone and load balancer belong to different accounts. Alias resolution reads owned resources without following DNS or replacing targets with the emulator API address. Removing the target makes its aliases return REFUSED.

Public `A` aliases can target an existing Application Load Balancer using its exact
DNS name and canonical hosted-zone ID. The answer is Floci's listener IPv4 address
with a 60-second TTL. The target is located across accounts without changing
management API authorization. Unknown, deleted, ambiguous, or mismatched targets
are refused; the resolver never infers ownership from an emulator suffix.
A valid ALB `AAAA` alias returns NOERROR without addresses because the listener has no IPv6 address. A single simple ALB alias accepts either `EvaluateTargetHealth` setting.
See [ELB v2](elb.md#route-53-aliases).

Public `A` and `AAAA` aliases can also lead to another record of the same hosted zone, simple or weighted, and that record can be an alias itself. `HostedZoneId` is then the zone's own ID. The answer has the values and the TTL of the record at the end. It is NOERROR without data when no record of the alias's type is there, and REFUSED when the aliases lead back or over more than eight names. An alias to a record of another hosted zone is REFUSED: AWS does not allow one. With `FLOCI_SERVICES_ROUTE53_ALIASES_ACROSS_ZONES=true` it is followed if `HostedZoneId` is the ID of the one public zone that answers for the target's name, whichever account has it. The setting is about DNS answers: a [shared listener port](elb.md) looks for the load balancer of a host name over the same aliases, also over at most eight names, and follows one into another hosted zone with or without it.

Weighted public records select one record set per DNS response, in proportion to its `Weight`. A zero-weight record is excluded when another record in the group has positive weight; if every weight is zero, each record set has an equal chance. Selection preserves all values and the TTL of the chosen record set, including the target TTL and validated transport of supported aliases. Each weighted record requires a distinct `SetIdentifier` and a weight from 0 through 255. Simple and weighted records cannot be mixed in the same name/type group.

A public `CNAME` is chased as a private one is: an `A` query answers with its target's `A` records and the shortest TTL in the chain, under the public zone's authority, and other query types receive NOERROR with no answers. In either kind of zone, a `CNAME` target outside the querying VPC's private zones that Floci answers itself (a public hosted zone, a load balancer name, or a name under an authoritative suffix) resolves as a direct query for it would, ahead of AWS endpoint spoofing; other targets keep the spoofed or upstream address. A chain followed this way stops after eight hops.

Simple public `A` aliases to a regional API Gateway custom domain resolve the same way: the target DNS name must be one stored domain's `regionalDomainName` (`<domain>.regional.local`) and the hosted-zone ID its `regionalHostedZoneId`. API Gateway then routes a request by its `Host` header, the custom domain name.

A single simple ALB alias resolves with either `EvaluateTargetHealth` setting. Route 53 still answers when all records are unhealthy, so the setting does not change the answer when there is only one record.

This provides DNS answers; routing an alias hostname through an ALB's HTTP or TLS listener is a separate data-plane capability. Other public alias target types, health-based record selection, and delegation referrals are not implemented. Queries for supported types that require these features, ambiguous duplicate public zones or alias targets, or malformed stored records return REFUSED without claiming authority. UDP responses honor legacy/EDNS size limits and set truncation when necessary. Clients can retry over TCP, which supports messages up to 65,535 bytes, fragmented input, pipelining and connection reuse. TCP admission is bounded to 128 connections and 16 pending queries per connection; idle connections expire after 30 seconds.

An `A` or `AAAA` query for a name under an emulator suffix (`localhost.floci.io`, `localhost.localstack.cloud`, `FLOCI_HOSTNAME`, a `FLOCI_DNS_EXTRA_SUFFIXES` suffix, or, with `FLOCI_DNS_SPOOF_AWS_ENDPOINTS`, every AWS partition's suffix such as `amazonaws.com`) gets the emulator-name answer whatever a public zone answers there: Floci's address for `A`, and NOERROR without addresses for `AAAA`. This holds for a zone named like the suffix, below it or above it, and for every answer the zone has for the name: its address records and aliases, NOERROR without data at its apex, at an empty non-terminal or at a name holding only other types, NXDOMAIN, and REFUSED. AWS does the same: a public zone named like an endpoint domain, such as `s3.eu-west-1.amazonaws.com`, changes no address answer under it. The one exception is a name under an AWS suffix that no AWS endpoint has, such as `app.us-east-1.example.amazonaws.com`: there a public zone answers as it does under any other suffix, with its address records, with the target of its alias or `CNAME`, and with NXDOMAIN or NOERROR without data for what it does not hold. Only what the zone refuses, such as an alias to a target that Floci does not serve, gets Floci's address. A name there that one of Floci's own services answers, such as an RDS endpoint served in its VPC, keeps that service's answer. Any other alias there gets Floci's answer too, whatever its target, a load balancer with [addresses in a VPC](elb.md#addresses-in-a-vpc) included: that load balancer's nodes are reached through its own DNS name, which Elastic Load Balancing answers before any public zone. A zone named `localhost.floci.io` therefore leaves Floci's own names resolvable, its own hostname included, and a Cognito custom domain aliased to its CloudFront distribution in such a zone resolves to Floci. On AWS, a client asking the zone's own name servers still gets the zone's records; Floci is both the resolver and those name servers, so a client asking Floci directly, such as `dig @127.0.0.1 -p 5353`, gets Floci's answer too. `TXT`, `NS`, and `SOA` queries keep the zone's answers, and a query with more than one question, a class other than IN, or a non-standard opcode or flag stays REFUSED. Other query types retain the existing emulator-name and upstream resolution paths. Private-zone and VPC forwarding-rule precedence remains unchanged.

## IP-based routing

A CIDR collection holds named locations of CIDR blocks, and the records with a `CidrRoutingConfig` answer each for one
of its locations
([IP-based routing](https://docs.aws.amazon.com/Route53/latest/DeveloperGuide/routing-policy-ipbased.html)). A query to
the embedded DNS server, and `TestDNSAnswer`, get the record of the location with the longest CIDR block around the
client, or else the record of the default location `*`. Without a default record the answer is NOERROR without data.

- `ChangeCidrCollection` makes all of its changes or none, what it takes away first, and counts the version up by one.
  With another `CollectionVersion` than the collection has it answers `CidrCollectionVersionMismatchException`.
- `DeleteCidrCollection` refuses a collection that has blocks or that a record names, with
  `CidrCollectionInUseException`.
- A group with a health check, with an alias that evaluates its target's health, or with records of another routing
  policy is REFUSED.

`AWS::Route53::CidrCollection` makes a collection with the `Locations` of the template and no others; `Ref` and
`Fn::GetAtt` `Id` give its ID. An update of `Locations` changes the collection, a new `Name` makes another one. With IAM
enforcement on, `Locations` need `route53:ChangeCidrCollection` beside `route53:CreateCidrCollection`, and the deletion
of a collection that has blocks needs it beside `route53:DeleteCidrCollection`.

## AZ-affinity routing

Records with an `AZAffinity` answer each for one location: an Availability Zone by its ID (`use1-az1`), a Zone Group
(`us-east-1-zg-1`), a Region, a partition or `global`
([AZ-affinity routing](https://docs.aws.amazon.com/Route53/latest/DeveloperGuide/routing-policy-azaffinity.html)). A
query to the embedded DNS server gets the record of the nearest location that has one, in public and in private hosted
zones. When none has, the answer is NOERROR without data.

- A client in a VPC is in the zone of its instance, network interface or ECS task. Where Floci does not know the zone,
  as for the node of an EKS cluster, it is somewhere in its Region: the search starts there. A client in no VPC gets the
  `Global` record.
- Every record counts as healthy, with a health check or `EvaluateTargetHealth` too, so a query does not fall back to a
  larger location because of a target's health.
- `ChangeResourceRecordSets` refuses with `InvalidInput` a location that is none, one without a `SetIdentifier`, and one
  beside another routing policy in the same record. AZ-affinity records and others of the same name and type are refused
  with `InvalidChangeBatch`.
- `TestDNSAnswer` does not support these records, as on AWS, and answers `REFUSED`.

`AWS::Route53::RecordSet` and the records of an `AWS::Route53::RecordSetGroup` take `AZAffinity` too.

## Default Nameservers

For a public hosted zone, CloudFormation's `Fn::GetAtt` returns `NameServers` as a list of DNS names. A custom resource can use that list directly as a property. [CloudFormation hosted zone attributes](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-route53-hostedzone.html#aws-resource-route53-hostedzone-return-values)

By default, new public zones without a reusable delegation set and new standalone reusable sets receive four nameservers shaped like `ns-2048.awsdns-64.com`. Floci derives their numbers from each resource ID and uses the `org`, `net`, `com`, and `co.uk` TLDs. An occasional server name can overlap between resources, as with Route 53. With no explicit nameserver overrides, private zones keep these names:

```
ns-1.awsdns-01.org
ns-2.awsdns-02.net
ns-3.awsdns-03.com
ns-4.awsdns-04.co.uk
```

Set any `floci.services.route53.default-nameserver*` value to use that exact name for its slot in new zones without a reusable set and in new standalone sets, including when the configured value equals the former default shown above. Zones using a reusable set keep that set's names. A configured name can have or omit its final dot. The delegation set lists names without the final dot, as Route 53 does. A new zone's apex NS records, and the primary server named in its SOA record (the first nameserver), use the fully qualified form with the dot.

For zones without a reusable delegation set, both the assigned servers returned by `CreateHostedZone` and `GetHostedZone` and the apex NS and SOA records remain stable after the configuration changes. Update the records with an `UPSERT` change if needed.

## Reusable Delegation Sets

`CreateReusableDelegationSet`, `GetReusableDelegationSet`, `ListReusableDelegationSets`, and `DeleteReusableDelegationSet` implement the APIs used by the `aws_route53_delegation_set` Terraform resource. Sets are owned by the calling account and shared across regions. A duplicate live `CallerReference` returns `DelegationSetAlreadyCreated`. Listing uses `marker` / `maxitems`, returns at most 100 sets, and identifies the first set of the next page with `NextMarker`.

The four delegation-set operations honor IAM policies when enforcement is enabled. Get and delete authorize the selected set's global ARN; create and list require wildcard resources.

Pass `delegationsetid` to `ListHostedZones` to filter by a reusable set before pagination. An unknown set, including one owned by another account, returns `NoSuchDelegationSet`.

Pass `DelegationSetId` to `CreateHostedZone` to reuse a set. The create/get responses include its ID, caller reference, and name servers; the new zone's apex NS records and SOA primary server use those same servers. Passing `HostedZoneId` to `CreateReusableDelegationSet` marks an existing public zone's delegation set as reusable. Private zones cannot use reusable sets. Deleting a set associated with any hosted zone returns `DelegationSetInUse`; delete its zones first. The default quotas are 100 sets per account and 100 hosted zones per set.

A new standalone set keeps its assigned four nameservers. Promotion reuses the zone's original assignment, even after configuration or apex NS changes. Older stored zones without a separate assignment recover it from their four apex NS entries, falling back to current settings when those entries are unavailable. Its servers and zone associations persist through the configured Route53 storage backend and remain stable after configuration changes. Requests selecting a reusable set reject equal, parent, or child public-zone names only when they share a nameserver with an existing public zone (`ConflictingDomainExists`). Sibling domains can share a set. This feature manages delegation metadata and apex records; public DNS delegation referrals remain unsupported.

```bash
set_id=$(aws route53 create-reusable-delegation-set \
  --caller-reference local-delegation --query DelegationSet.Id --output text)
aws route53 create-hosted-zone \
  --name first.example.com --caller-reference first-zone \
  --delegation-set-id "$set_id"
aws route53 create-hosted-zone \
  --name second.example.com --caller-reference second-zone \
  --delegation-set-id "$set_id"
```

A stack makes one with `AWS::Route53::DelegationSet`, which has no properties; `Ref` is its ARN, and the attribute `Id`
what a request takes. Deleting one that a hosted zone uses fails.

## Query logging of a stack

A stack makes `AWS::Route53::QueryLoggingConfig`, whose `Ref` is its ARN. A hosted zone has one configuration, so a
changed one is made after the earlier one is deleted, and a rollback puts the earlier one back.

## DNSSEC signing

A public hosted zone has up to two key-signing keys, each made from a customer managed KMS key, and can be enabled for
signing once one of them is `ACTIVE`. `GetDNSSEC` returns the DNSKEY and DS records of each key, computed from the
public key AWS KMS gives, so the DS record can be put into the parent zone. **Floci's DNS server doesn't sign its
answers**, whatever the state is.

The KMS key must be an enabled `ECC_NIST_P256` key for `SIGN_VERIFY` in the Region that
[Route 53 signs from](https://docs.aws.amazon.com/Route53/latest/DeveloperGuide/dns-configuring-dnssec-cmk-requirements.html),
`us-east-1` for the commercial Regions. Anything else is refused with `InvalidKMSArn`. When IAM enforcement is on:

- The key's policy must let `dnssec-route53.amazonaws.com` make the requests `kms:DescribeKey`, `kms:GetPublicKey` and
  `kms:Sign`, as [AWS says](https://docs.aws.amazon.com/Route53/latest/DeveloperGuide/access-control-managing-permissions-dnssec.html).
  `aws:SourceArn` is the hosted zone's ARN and `aws:SourceAccount` its account. A key whose policy doesn't is refused
  with `InvalidKMSArn`.
- Whoever creates or activates a key-signing key, or enables signing, needs `kms:DescribeKey` and `kms:Sign` on the KMS
  key too, those that the handlers of the two CloudFormation types list. AWS's pages name no error for a caller without
  them: Floci answers `AccessDenied`. Deactivating, deleting and disabling ask nothing of AWS KMS.

| State | Answer |
| --- | --- |
| An active key-signing key whose KMS key is disabled, deleted or no longer lets Route 53 use it | `ACTION_NEEDED` for the key, and for the zone when it is signing |
| Enabling signing with no active key-signing key | `KeySigningKeyWithActiveStatusNotFound`, or `DNSSECNotFound` when the zone has no key at all |
| Deactivating the only active key-signing key of a zone that is signing | `KeySigningKeyInUse` |
| Deactivating a key-signing key, or disabling signing, while a DS record in the parent zone names the key | `KeySigningKeyInParentDSRecord`. Floci looks only at parent zones it holds itself |
| Deleting an active key-signing key | `InvalidKeySigningKeyStatus` |
| A second key-signing key with the same name or KMS key | `KeySigningKeyAlreadyExists`, also for a repeated `CallerReference` |

A stack makes a key-signing key with `AWS::Route53::KeySigningKey`, whose `Ref` is the hosted zone's ID and the key's
name joined by `|`, and enables signing with `AWS::Route53::DNSSEC`, whose `Ref` is the hosted zone's ID. Only the
key's `Status` can change in place. With IAM enforcement on, the rollback of such a change needs the right to the
opposite one, `route53:DeactivateKeySigningKey` or `route53:ActivateKeySigningKey`. Activating a key needs its KMS key
in a rollback too. Deleting an active key deactivates it first. `AWS::Route53::DNSSEC` fails for a zone
that is signing already. Nothing in it refers to the key, so give it a `DependsOn`.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_ROUTE53_ENABLED` | `true` | Enable or disable the service |
| `FLOCI_SERVICES_ROUTE53_DEFAULT_NAMESERVER1` | unset | Exact override for the first assigned nameserver |
| `FLOCI_SERVICES_ROUTE53_DEFAULT_NAMESERVER2` | unset | Exact override for the second assigned nameserver |
| `FLOCI_SERVICES_ROUTE53_DEFAULT_NAMESERVER3` | unset | Exact override for the third assigned nameserver |
| `FLOCI_SERVICES_ROUTE53_DEFAULT_NAMESERVER4` | unset | Exact override for the fourth assigned nameserver |
| `FLOCI_SERVICES_ROUTE53_VPC_ASSOCIATION_CONTROL_PLANE_DELAY_MS` | `0` | Optional VPC association/auth processing window used to reproduce documented retryable overlap errors |
| `FLOCI_SERVICES_ROUTE53_ALIASES_ACROSS_ZONES` | `false` | Let an alias of a public zone lead to a record of another public hosted zone, also of another account. It has to give the ID of the one public zone that answers for the target's name. [AWS allows](https://docs.aws.amazon.com/Route53/latest/APIReference/API_AliasTarget.html) only the alias's own zone |

## CLI Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566
export AWS_DEFAULT_REGION=us-east-1
export AWS_ACCESS_KEY_ID=test
export AWS_SECRET_ACCESS_KEY=test

# Create a hosted zone
aws route53 create-hosted-zone \
  --name example.com \
  --caller-reference "$(date +%s)"

# List hosted zones
aws route53 list-hosted-zones

# Add an A record
aws route53 change-resource-record-sets \
  --hosted-zone-id Z1PA6795UKMFR9 \
  --change-batch '{
    "Changes": [{
      "Action": "CREATE",
      "ResourceRecordSet": {
        "Name": "www.example.com.",
        "Type": "A",
        "TTL": 300,
        "ResourceRecords": [{"Value": "1.2.3.4"}]
      }
    }]
  }'

# List records
aws route53 list-resource-record-sets --hosted-zone-id Z1PA6795UKMFR9

# Create a health check
aws route53 create-health-check \
  --caller-reference "hc-$(date +%s)" \
  --health-check-config '{
    "Type": "HTTPS",
    "FullyQualifiedDomainName": "example.com",
    "Port": 443,
    "ResourcePath": "/health"
  }'

# Create a private hosted zone attached to a VPC
aws route53 create-hosted-zone \
  --name internal.example.com \
  --caller-reference "$(date +%s)" \
  --vpc VPCRegion=us-east-1,VPCId=vpc-0123456789abcdef0

# Attach a second VPC to the private zone
aws route53 associate-vpc-with-hosted-zone \
  --hosted-zone-id Z1PA6795UKMFR9 \
  --vpc VPCRegion=us-east-1,VPCId=vpc-0fedcba9876543210

# List the private zones attached to a VPC
aws route53 list-hosted-zones-by-vpc \
  --vpc-id vpc-0fedcba9876543210 --vpc-region us-east-1

# Detach a VPC (the last association cannot be removed)
aws route53 disassociate-vpc-from-hosted-zone \
  --hosted-zone-id Z1PA6795UKMFR9 \
  --vpc VPCRegion=us-east-1,VPCId=vpc-0fedcba9876543210

# Delete a hosted zone
aws route53 delete-hosted-zone --id Z1PA6795UKMFR9
```

Record names in change batches are stored with lowercase ASCII letters and a trailing dot.
As the [DNS domain name format](https://docs.aws.amazon.com/Route53/latest/DeveloperGuide/DomainNameFormat.html)
describes, a letter given as an octal escape code (`\101`) is stored as that lowercase letter, and every
character other than a to z, 0 to 9, hyphen, underscore, `*` and the dots between labels as its escape code, so
`\101.example.com` and `a.example.com` name one record. Only the `Name`, `Type` and `Action` a record set or
change holds directly are read, and a second copy of any element a change or record set holds once is refused
with `InvalidInput`.
CREATE, UPSERT, and DELETE use that name identity while keeping the record type and
routing set identifier distinct. A case-only CloudFormation record-name update retains
the record. DELETE still requires matching record values and routing properties.

## Not Supported (Phase 2)

- Traffic policies and traffic policy instances
- Delivery of DNS query logs
- Signed DNS answers: DNSSEC signing has its state and its records, but no `RRSIG` or `DNSKEY` is served
- Public authoritative record types other than A, AAAA, TXT, NS, and SOA; routing policies other than the weighted, IP-based and AZ-affinity selection above; delegation referrals

