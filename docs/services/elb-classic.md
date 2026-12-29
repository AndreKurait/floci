# Elastic Load Balancing (Classic, v1)

**Protocol:** Query (XML), form `POST` or SigV4-signed `GET` at `http://localhost:4566/`
with `Action=` and `Version=2012-06-01`.

Classic Elastic Load Balancing is the 2012-06-01 API behind `aws elb` and Terraform's `aws_elb`
resource. It is a **different API** from [ELB v2](elb.md) (ALB/NLB, 2015-12-01), even though both
are served from the same endpoint host and signed with the same `elasticloadbalancing` credential
scope.

## How Floci tells the two apart

Every Query-protocol request carries the API version it is speaking as the `Version` request
parameter, and that is what Floci routes on:

| `Version` | Answered by |
|---|---|
| `2012-06-01` | Classic (this page) |
| `2015-12-01` | [ELB v2](elb.md) |

Responses are emitted in the matching namespace —
`http://elasticloadbalancing.amazonaws.com/doc/2012-06-01/` for Classic. A Classic
`CreateLoadBalancer` returns `DNSName` and nothing else; Classic load balancers have no ARN and
are addressed by `LoadBalancerName` for their whole life.

If a hand-rolled client omits `Version`, Floci falls back to the request shape: an action unique
to one API decides, and for the action names both APIs define (`CreateLoadBalancer`,
`DescribeLoadBalancers`, `AddTags`, …) the presence of `LoadBalancerName` or `LoadBalancerNames`
selects Classic. With neither present the request goes to ELB v2.

## Supported Actions

| Action | Description |
|--------|-------------|
| CreateLoadBalancer | Creates a Classic load balancer with listeners, subnets or AZs, security groups, scheme, and tags. Returns `DNSName`. |
| DescribeLoadBalancers | Returns `LoadBalancerDescription` records, optionally filtered by `LoadBalancerNames`. |
| DeleteLoadBalancer | Deletes a load balancer; deleting one that does not exist succeeds. |
| CreateLoadBalancerListeners | Adds listeners. The [condition key](iam.md) `elasticloadbalancing:ListenerProtocol` holds the protocol of each. A conflicting listener on a port already in use is rejected with `DuplicateListener`. |
| DeleteLoadBalancerListeners | Removes listeners by `LoadBalancerPorts`. |
| CreateLoadBalancerPolicy / DescribeLoadBalancerPolicies / DeleteLoadBalancerPolicy | Manages SSL negotiation policy definitions and predefined policies. |
| SetLoadBalancerPoliciesOfListener | Replaces a listener's policy assignments. Attached policies cannot be deleted. |
| ConfigureHealthCheck | Replaces the health check and re-arms Floci's checker. |
| RegisterInstancesWithLoadBalancer | Registers EC2 instances and returns the full registered set. |
| DeregisterInstancesFromLoadBalancer | Removes instances and returns the remaining set. |
| DescribeInstanceHealth | Returns health for named instances, including `OutOfService` for a deregistered EC2 instance. Omitting the IDs lists the registered instances and those whose connections still drain. Terminated instances are omitted. |
| ModifyLoadBalancerAttributes | Updates cross-zone, access log, connection draining, connection settings, and additional attributes. Unsent members keep their current value. |
| DescribeLoadBalancerAttributes | Returns the full attribute structure. |
| ApplySecurityGroupsToLoadBalancer | Replaces the security groups. |
| AttachLoadBalancerToSubnets / DetachLoadBalancerFromSubnets | Adds or removes subnets and recomputes the availability zones and VPC. |
| EnableAvailabilityZonesForLoadBalancer / DisableAvailabilityZonesForLoadBalancer | Adds or removes availability zones. |
| AddTags / RemoveTags / DescribeTags | Tagging, keyed by `LoadBalancerNames`. |
| DescribeAccountLimits | Returns standard default Classic limits. |

## Not implemented

These Classic operations return `UnsupportedOperation` in the 2012-06-01 namespace rather than a
fabricated result:

`CreateAppCookieStickinessPolicy`, `CreateLBCookieStickinessPolicy`, `DescribeLoadBalancerPolicyTypes`,
`SetLoadBalancerPoliciesForBackendServer`,
`SetLoadBalancerListenerSSLCertificate`.

## TLS negotiation policies

`CreateLoadBalancerPolicy`, `DescribeLoadBalancerPolicies`, `DeleteLoadBalancerPolicy`
and `SetLoadBalancerPoliciesOfListener` manage named `SSLNegotiationPolicyType` policies.
Listener descriptions return their actual policy bindings. Creating a policy does
not enable it; setting a listener's policy list replaces its previous list. An
attached policy cannot be deleted.

The bundled catalog contains `ELBSecurityPolicy-2016-08` and
`ELBSecurityPolicy-TLS-1-2-2017-01`, captured with the public AWS
`describe-load-balancer-policies` operation on 2026-11-04. It includes enabled and
disabled attributes. A `Reference-Security-Policy` creates a named copy. Custom
policies can select supported protocols and ciphers and set
`Server-Defined-Cipher-Order`. Unsupported policy types, references and enabled
legacy ciphers fail explicitly.

Protected VPC listeners enforce the selected TLS versions, cipher allowlist and
cipher preference. New HTTPS/SSL listeners use the AWS default
`ELBSecurityPolicy-2016-08`; TLS 1.3 is not enabled by either bundled policy.
The shared HTTP edge rejects explicit per-listener policy attachment because its
common TLS endpoint cannot enforce those settings.

Policy updates currently use the existing protected-node replacement mechanism
and can interrupt established connections. Graceful live policy updates remain
unimplemented. Clearing every policy is supported by the API record model, but
fails explicitly on a protected TLS listener until its resulting packet behavior
is implemented. These limits do not require removing policy properties from a
new deployment.

## CloudFormation

`AWS::ElasticLoadBalancing::LoadBalancer` provisions an actual Classic load
balancer. `Ref` returns its name; the DNS, canonical hosted-zone and source
security-group GetAtt values come from the Classic API resource.

The provisioner applies listeners, health checks, subnets or availability zones,
security groups, instances, attributes and tags. Updates preserve an unnamed
resource's identity unless replacement is required. Replacement cleanup and
failed-update restoration preserve the previous resource; an existing
same-name load balancer is never adopted by an ordinary stack create.

CloudFormation applies supported `Policies`, their `LoadBalancerPorts`, and
listener `PolicyNames` through the same Classic APIs. It validates definitions
before allocation and preserves unchanged policies during unrelated updates.
Named policy replacement uses a temporary copy while moving listener bindings;
failed-update snapshots restore policy definitions, bindings and ownership.
Only policies formerly managed by the template are removed.

Backend authentication and stickiness remain unsupported. Removing
`SecurityGroups` from an existing template also fails explicitly; specifying
the desired groups remains supported. Access-log attributes are retained as
configuration and do not imply that log delivery is implemented.

## HTTP data plane

With `FLOCI_SERVICES_ELB_MOCK=false`, Floci's shared HTTP edge forwards requests addressed to an
existing Classic load balancer's DNS name or an unambiguous public Route53 alias/CNAME chain.
The alias target DNS name and hosted-zone ID must match the load balancer. Public endpoints
select the resource's account, independently of the client's API credentials.

Requests stream to healthy registered EC2 instances using the same address as their health
checks: the modeled container address, or the registered instance's DNS name for external compute.
DNS resolution happens outside the HTTP event loop and each connection uses the validated IP.
Requests use the listener's `InstancePort`. Host, method, raw path/query, authorization headers, request body
and response status/body are preserved. No external DNS target is contacted. Deregistration,
failed health checks, record changes and load-balancer deletion take effect without restarting.

This serves HTTP and HTTPS backends for HTTP listeners and HTTPS listeners behind Floci's existing
TLS edge. `InstanceProtocol=HTTPS` opens a TLS connection to `InstancePort`; it never falls back to
plaintext. Backend certificates are not authenticated, matching Classic ELB without its optional
backend authentication policy. Backend policy APIs remain unsupported. Backend TLS uses the runtime's
enabled protocols and ciphers rather than reproducing Classic ELB's legacy cipher list.

It does not install the listener's ACM certificate on that edge. TCP/SSL forwarding,
cookie stickiness and connection draining remain unsupported. An owned endpoint
with no healthy registered instance returns 503. Classic never forwards unresolved, deleted or
ambiguous endpoints. Hosts without a current Classic resource binding continue through the shared
edge's existing routing, including API Gateway and S3 custom domains. Multiple competing weighted
records, latency/failover records and independent Route53 health checks are not selected.

## Protected frontends

`FLOCI_SERVICES_ELB_VPC_FRONTENDS=true` enables an experimental packet path for an
internal IPv4 Classic load balancer across its selected subnets. It requires real ELB operation,
EC2 VPC networks, native private addresses and security-group enforcement. A
digest-pinned stock HAProxy process runs inside each node's firewall namespace
and binds its EC2 network interface's private address. Select at most one subnet
per Availability Zone, all in the same VPC. The embedded DNS source returns all
node addresses for the load balancer's native DNS name.

Frontend ingress is checked before TCP or TLS reaches a listener. HTTPS and SSL
listeners use their declared IAM or ACM certificate. Backend connections and the
configured health probes originate from the load balancer's private address, so
an instance's rule referencing the frontend security group is exercised too.
The shared HTTP edge refuses protected load balancers; it cannot bypass their
firewall.

Each node has independent health thresholds and admits only instances its own
namespace can reach. Cross-zone routing selects registered instances in all
enabled zones; with cross-zone routing disabled, each node selects only its own
zone. An instance is reported healthy after an eligible node applies its
healthy state to the listener. Retired nodes cannot update their replacements.

Adding or removing backend instances preserves the frontend processes and addresses.
Connection draining stops new work for a deregistered instance while existing
requests finish, up to the configured 1–3600 second timeout. With draining disabled,
deregistration closes those connections immediately. An unhealthy instance stops
receiving new work but keeps existing connections without the deregistration
deadline when draining is enabled. Re-registration cancels a pending retirement
and requires fresh health admission; other healthy instances retain their state.
See [connection draining](../design/classic-connection-draining.md) for the API
states, tests and Auto Scaling integration.

The nodes of all selected subnets start at once, up to eight at a time, and leave at once. This mode
reconstructs the runtime on listener, health-check, subnet,
group-attachment, cross-zone or idle-timeout changes; the private address can change, and clients
must resolve it again after those updates. A CloudFormation stack makes all settings of its template
first and starts the nodes once, with all of them. Security-group rule edits reconcile
the existing firewall directly. IPv6, access logging and
automatic DNS withdrawal of zones without healthy targets are not supported in
this mode. Route53 aliases need separate
qualification. Deletion retains the
interface reservation if retiring its namespace fails, allowing cleanup to be
retried without reallocating a live address.

With `FLOCI_NETWORK_VPC_ROUTING_ENABLED=true`, this mode also accepts
internet-facing Classic frontends in their selected IPv4 subnets. Protected callers use
native VPC routes and a public NAT gateway; the frontend sees that gateway's
allocated Elastic IP, and its ingress rules must permit that source.
Both VPCs need their required internet-gateway routes, including each public
frontend subnet. A client outside every VPC, such as a container on the Docker network that Floci uses, gets the
address that each node has on that network from Floci's DNS server, for the load balancer's name and for a Route 53
alias of it. It connects there to any listener, also to one on a port that Floci holds itself, and the frontend's
ingress rules must permit the client's own address. See [public routing and its limits](../design/vpc-public-routing.md)
and [node ownership across zones](../design/classic-multiaz.md).

## Behavior Notes

- HTTPS and SSL listeners receive the default SSL negotiation policy. Policy creation supports
  predefined references and explicit boolean protocol/cipher attributes. Listener descriptions
  include policy assignments, and load balancer descriptions include stored policy names.
- Record mode permits clearing a listener's policies. Protected Classic TLS frontends reject
  clearing every policy; explicit policy enforcement outside record mode requires those frontends.
  Successful live TLS reload remains a separate runtime qualification requirement.

- An omitted `InstanceProtocol` defaults to `HTTP` for HTTP/HTTPS listeners and
  `TCP` for TCP/SSL listeners. Explicit backend protocols remain unchanged.
  Creation, listener additions, persisted readback and identical listener retries
  use the same effective value.
- A load balancer created in subnets without `SecurityGroups` gets the VPC's `default` security
  group, reported in `SecurityGroups` and `SourceSecurityGroup`. Floci uses the VPC's `default`
  group in the default VPC too, rather than a dedicated `default_elb_<id>` group. A load balancer
  created with only `AvailabilityZones` gets no security group.
- These security-group associations are metadata at the shared Classic edge. It does not enforce
  frontend security-group rules or route clients through modeled NAT gateways. A successful request
  through this edge does not validate those network prerequisites.
- With security-group enforcement and the shared edge, health checks and backend requests leave
  from Floci's container address on the network it shares with the instance (with isolated VPC
  address spaces, they go to the instance's address on Floci's main network). An instance rule
  that references a security group of a Classic load balancer in its VPC also accepts that
  address, as it accepts the load balancer on AWS; the limits are those of the
  [NLB rule](elb.md#security-groups-and-privatelink). Protected
  frontends need no such rule: their traffic leaves the load balancer's own namespace.
- Load balancer state is persisted through Floci storage, and on startup health checking is
  restarted for the load balancers of every account.
- An explicitly requested, existing EC2 instance that is not registered returns `OutOfService`
  with reason `Instance`. Missing instances return `InvalidInstance`; omitted instance IDs
  enumerate registered instances and instances still draining.
- A new load balancer gets AWS's default health check (`TCP:80`, interval 30, timeout 5,
  unhealthy 2, healthy 10) and AWS's default attributes (cross-zone off, access log off,
  connection draining off with a 300 second timeout, 60 second idle timeout).
- Health checks probe the instance's reachable local address. `HTTP:` and `HTTPS:` send a request
  to the target's path and require status 200; redirects and other success codes are unhealthy.
  `HTTPS:` uses TLS. `TCP:` requires a connection, while `SSL:` also requires a TLS handshake.
  The configured health timeout bounds the whole connection, handshake and response probe.
  Continuous response progress does not extend that deadline; expiry closes the probe socket.
  Health probes do not authenticate backend certificates.
- For faster local tests, [`floci.services.elbv2.max-health-check-interval-millis`](elb.md) caps the
  interval of these checks, too, for each instance until that is in service. After that the instance
  is checked at the load balancer's own interval, which `DescribeLoadBalancers` answers in any case.
- Between registration and the first successful check an instance reports `OutOfService` with
  reason code `ELB`, as it does on AWS.
- Health is tracked per account, so two accounts can each have a load balancer with the same name
  without either one changing the instance health the other reports.
- An Auto Scaling group that names Classic load balancers in `LoadBalancerNames` has its instances
  registered and deregistered automatically, so a Terraform `min_elb_capacity` wait can be
  satisfied.
- A Query list is read at every number the request gives, past a gap and in the bare `Subnets.N`
  spelling too, so IAM checks each subnet, security group, load balancer and tag a request acts on.
  A member numbered 0 is refused with `MalformedInput`, and a tag without a `Key` with
  `ValidationError`.
- A listener's `SSLCertificateId` must name an existing certificate: an IAM server certificate ARN
  or an ACM certificate ARN. `CreateLoadBalancer` and `CreateLoadBalancerListeners` reject a
  missing one with `CertificateNotFound`, and a blank one on an HTTPS or SSL listener; an HTTP or
  TCP listener may carry a blank one, as Terraform sends. A certificate a listener references cannot be
  deleted until the listener is removed: `DeleteServerCertificate` returns `DeleteConflict`, and
  ACM's `DeleteCertificate` returns `ResourceInUseException` and lists the load balancer under
  `InUseBy`.

## Configuration

| Environment variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_ELB_ENABLED` | `true` | Enable or disable the Classic ELB service |
| `FLOCI_SERVICES_ELB_MOCK` | `false` | When `true`, never probe: a registered instance is `InService` immediately |
| `FLOCI_SERVICES_ELB_VPC_FRONTENDS` | `false` | Enable protected frontends; internet-facing frontends additionally require VPC routing |
| `FLOCI_SERVICES_ELB_PROXY_IMAGE` | Digest-pinned `haproxy:3.2-alpine` | Listener process used by protected frontends |

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

aws elb create-load-balancer \
  --load-balancer-name my-classic-elb \
  --listeners "Protocol=HTTP,LoadBalancerPort=80,InstanceProtocol=HTTP,InstancePort=8080" \
  --subnets subnet-12345678

aws elb configure-health-check \
  --load-balancer-name my-classic-elb \
  --health-check Target=HTTP:8080/,Interval=10,Timeout=3,UnhealthyThreshold=2,HealthyThreshold=2

aws elb register-instances-with-load-balancer \
  --load-balancer-name my-classic-elb \
  --instances i-1234567890abcdef0

aws elb describe-instance-health --load-balancer-name my-classic-elb

aws elb delete-load-balancer --load-balancer-name my-classic-elb
```
