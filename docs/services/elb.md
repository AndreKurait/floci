# Elastic Load Balancing v2

**Protocol:** Query (XML) — `POST http://localhost:4566/` with `Action=` parameter

Floci supports Application Load Balancers (ALB) and Network Load Balancers (NLB) through the ELBv2 management API. The control plane is AWS SDK / CLI / Terraform compatible. HTTP, HTTPS, and TCP listeners can forward to registered instance and IP targets using the target's reachable local address.

Shutdown retires this emulator's ALB backend network helpers before shared VPC
routing stops. Stored load balancers and their network interfaces remain available
for runtime restoration on restart. Reset also retires those helpers; a failed
removal stays visible and does not prevent cleanup of the other owned helpers.
Startup restores the persisted VPC and subnet address plans before reconnecting
the load balancers and starting dependent ECS tasks.

### DNS names

By default a load balancer's `DNSName` is `<name>-<id>.elb.<FLOCI_HOSTNAME>`, which resolves to Floci
under the emulator's own DNS suffix. With `FLOCI_SERVICES_ELBV2_DNS_NAME_STRATEGY=aws` a new load
balancer gets the form AWS documents instead, for clients that check it:

| Type | `DNSName` |
|---|---|
| Application, internet-facing | `<name>-<digits>.<region>.elb.<dns-suffix>` |
| Application, internal | `internal-<name>-<digits>.<region>.elb.<dns-suffix>` |
| Network or Gateway | `<name>-<id>.elb.<region>.<dns-suffix>`, where `<id>` is the id in the ARN |

`<dns-suffix>` is the region's partition suffix, for example `amazonaws.com` or `amazonaws.com.cn`.
Floci's DNS answers such a name, and the same name with `dualstack.` in front, with the address the
default form resolves to. That answer comes ahead of `FLOCI_DNS_SPOOF_AWS_ENDPOINTS`, which would
otherwise give it the AWS API address. A name in those zones (`<region>.elb.<dns-suffix>` and
`elb.<region>.<dns-suffix>`) that no load balancer has gets NXDOMAIN, as on AWS, rather than being spoofed or
forwarded upstream; names outside them resolve as before. A client that uses another resolver needs those zones
forwarded to Floci's DNS. Listener selection by DNS
name and Route 53 aliases work the same with either form. A load balancer keeps the name it was
created with when the setting changes.

### Private names

The name of an internet-facing load balancer leads clients outside its VPC to other addresses than those of its
interfaces. A client that reaches the VPC another way, such as over a peering connection, can need the private ones. Set
`FLOCI_SERVICES_ELBV2_PRIVATE_NAME_LABELS` (`floci.services.elbv2.private-name-labels`) to one or more labels of your
choice, separated by commas, and with `private` the name `private.<DNSName>` of an Application or Network Load Balancer
answers every client with the private address of its interface in each of its subnets. It does so from the load
balancer's creation on, before its nodes serve. A `CNAME` record in a hosted zone can lead to such a name.

AWS has no such name. The setting is Floci's own and unset by default; then the name does not exist. A label leads only
to addresses the load balancer has: it has private ones with [addresses in a VPC](#addresses-in-a-vpc), or with VPC
networks and [security groups](#security-groups-and-privatelink) enforced. Without either, the name answers no address.

### Route 53 aliases

A public Route 53 `A` alias to an existing Application Load Balancer resolves to
Floci's listener address. The target DNS name and canonical hosted-zone ID must
both match the stored load balancer. DNS lookup finds the owner across accounts
without changing account-scoped management reads. Target names accept DNS casing,
a trailing dot, and the `dualstack.` prefix.

The IPv4 listener currently supplies no IPv6 address. Network and Gateway Load
Balancer aliases, health-evaluated aliases, and advanced routing policies remain
unsupported. Unknown, deleted, ambiguous, or mismatched targets cannot resolve
through a suffix match or upstream DNS fallback.

> Classic (v1) Elastic Load Balancing is a **different API** served from the same endpoint host —
> see [ELB Classic (v1)](elb-classic.md). Requests are routed by their `Version` parameter:
> `2015-12-01` here, `2012-06-01` there.

## DNS alias targets

The embedded DNS alias resolver identifies ALBs by their stored DNS name across
accounts and requires the target's canonical hosted-zone ID. Names are case
insensitive and may include a trailing dot or the `dualstack.` prefix. Ambiguous
owners, mismatched hosted zones and unsupported target types are refused.

A valid A target uses the bound emulator address with a 60-second TTL. An
internet-facing ALB uses the caller VPC's public API transport when native public
HTTPS routing is enabled on port 443. An unavailable address produces no data;
the resolver does not synthesize an IPv6 address.

With VPC networks, an internet-facing `dualstack` load balancer whose node has an
IPv6 address on Floci's Docker network answers AAAA with it, to a client in a VPC
as to one outside. [As on AWS](https://docs.aws.amazon.com/elasticloadbalancing/latest/application/application-load-balancers.html#ip-address-type),
the client's own routes decide whether it can use that address. An EC2 instance
with [guest IPv6](ec2.md#guest-ipv6) can, with security groups and VPC routes enforced:

- In the load balancer's own VPC it needs no gateway, as the VPC's local route covers IPv6.
- From another VPC its subnet must route the address to an internet gateway or an
  egress-only one, and the load balancer's subnet must route the instance's IPv6
  address to an internet gateway. Without these routes the connection gets no answer.

As on AWS, the node's network interface has an IPv6 address of its subnet while the type
is `dualstack`; in a subnet without an IPv6 block the instance is treated like the clients
below. The security groups on both sides decide as usual, and the load balancer's see the
instance's own IPv6 address. Network ACLs are not enforced. When Floci cannot set up
the path, it logs a warning and the instance is treated like the clients below.

The node of an `ipv4` load balancer starts without IPv6, also when Docker's network has it.
When a running one becomes `dualstack` and is internet-facing, Floci replaces its nodes'
network processes, which ends their open connections; the private addresses stay. After a
change back to `ipv4` the nodes run on, and the name no longer has the IPv6 address. Such a
node keeps its address on Docker's network, which security groups go on to refuse.

A process with raw network rights on an instance in the load balancer's own VPC can
send single packets with a false IPv6 sender to the node. The answer goes to the real
owner of that address, so it gets no connection. The source/destination check of AWS
would drop such packets.

Every other client in a VPC, such as a task or a function, has no IPv6 there and can
reach the load balancer over IPv4 only. With security groups enforced, its TCP
connection to the IPv6 address is refused at once, also where its groups allow it,
so a client that tries IPv6 first falls back without a delay.

## Supported Actions

### Load Balancers

| Action | Description |
|--------|-------------|
| CreateLoadBalancer | Creates an ALB or NLB with persisted attributes and tags. It answers `provisioning`, as AWS does. The load balancer is `active` right after, or once its nodes run in its VPC. |
| DescribeLoadBalancers | Lists stored load balancers, or returns up to 20 of them, named by their ARNs or by their names and not in pages. |
| DeleteLoadBalancer | Deletes a load balancer and stops its listener sockets. It does not wait until the load balancer's network interfaces are gone. Refused while [deletion protection](#deletion-protection) is on. |
| ModifyLoadBalancerAttributes | Updates persisted load balancer attributes, those [its type can have](#attributes-by-type). |
| DescribeLoadBalancerAttributes | Returns attributes stored for a load balancer. |
| ModifyCapacityReservation | Reserves a [minimum capacity](#capacity-reservations) for a load balancer, or gives it up. |
| DescribeCapacityReservation | Returns the [capacity reservation](#capacity-reservations) of a load balancer. |
| DescribeProvisionedCapacity | Legacy capacity view for an application load balancer. |
| ModifyProvisionedCapacity | Legacy way to set the minimum capacity an application load balancer reserves. |
| ModifyIpPools | Gives an internet-facing Application Load Balancer another [IPAM pool](#ipam-pools), or takes away the one it has. |
| SetSecurityGroups | Replaces the security groups associated with a load balancer. Refused without a security group, and for a Network Load Balancer that was [created without one](https://docs.aws.amazon.com/elasticloadbalancing/latest/APIReference/API_SetSecurityGroups.html). Keeps the [PrivateLink setting](#security-groups-and-privatelink) of a Network Load Balancer. |
| SetSubnets | Replaces the subnets associated with a load balancer, with the `IpAddressType` and `EnablePrefixForIpv6SourceNat` it names, and returns its Availability Zones. |
| SetIpAddressType | Updates the IP address type stored for a load balancer. `dualstack-without-public-ipv4` is refused for a Network or Gateway Load Balancer, and a type with IPv6 for subnets [without an IPv6 CIDR block](#dualstack-load-balancers). |

### Target Groups

| Action | Description |
|--------|-------------|
| CreateTargetGroup | Creates a target group with protocol, port, health check, and target-type settings. |
| DescribeTargetGroups | Lists stored target groups, those of one load balancer, or up to 20 named by their ARNs or by their names. |
| ModifyTargetGroup | Updates mutable target group settings. |
| DeleteTargetGroup | Deletes an unused target group. |
| ModifyTargetGroupAttributes | Updates persisted target group attributes, those [its protocol can have](#attributes-by-type). |
| DescribeTargetGroupAttributes | Returns attributes stored for a target group. |

### Targets

| Action | Description |
|--------|-------------|
| RegisterTargets | Registers targets with a target group. |
| DeregisterTargets | Deregisters targets from a target group; each drains for the group's deregistration delay first. |
| DescribeTargetHealth | Returns target health records maintained by Floci. |

### Listeners

Standalone ALB HTTP and HTTPS listeners use the API listener's configured
`quarkus.http.proxy` forwarding policy. With proxy address forwarding enabled,
the same Quarkus parser and trusted-proxy checks determine the client address
appended to `X-Forwarded-For`. Configure `trusted-proxies` explicitly and have the
upstream proxy replace caller-supplied forwarding headers with its actual peer.
The original Host, request target and listener scheme still determine routing
and backend requests; forwarded authority and prefix values do not replace them.
A client certificate that a listener takes ([mutual TLS](#mutual-tls)) makes nobody a
trusted proxy. When the API proxy
policy requires a trusted client certificate, these listeners retain the socket
peer identity and ignore forwarding claims. This does not change TLS certificates
or the ALB's append/preserve/remove attribute. Shared-port TLS routing retains its existing listener selection rules.

A Network Load Balancer's TLS listener is served on the load balancer's own frontends, as an interface endpoint of a
PrivateLink endpoint service backed by the load balancer reaches it: TLS ends at the listener with its default
certificate and the decrypted stream is forwarded to a target. It takes no port of Floci's own address. While the load
balancer has frontends, an internet-facing one's TLS listener on `FLOCI_TLS_HTTPS_PORT` (`443` by default) is also reached
there by server name, as any client reaches it on AWS: the load balancer's DNS name, a Route 53 alias of it, or a name its
certificate covers. An internal load balancer's names stay inside its VPC.
The load balancer's security groups are not evaluated on that port, as they are not for an HTTPS listener there: a client
that can reach Floci's HTTPS port reaches the listener. Its frontends enforce them.

A target of a Network Load Balancer sees the client's address and port as the peer of its connections where its target
group has `preserve_client_ip.enabled`: by default for targets registered by instance ID, and not for those registered by
IP address. The target's security groups then decide on the client, not on the load balancer; a rule that names a security
group of the load balancer admits every client. This holds for IPv4 connections that reach a node of the load balancer
in a VPC, with security group enforcement, VPC routing and TLS on, as [below](#security-groups-and-privatelink). A client
in another VPC that comes to a node of an internet-facing load balancer from its public address appears with that one. For
connections through PrivateLink, on Floci's own address and over IPv6, and wherever one of these settings is off, the
target sees the load balancer's address, as it does for health checks. The port is another one where the target has the
client's port in use itself. So a target that reaches itself through the load balancer is served; on AWS that connection
times out. Where Floci cannot open a connection with the client's address in the target's network, it opens one with the
load balancer's address, for clients that the target's security groups admit.

With the attribute `proxy_protocol_v2.enabled` on its target group each connection begins with a
proxy protocol header, version 2, that has the client's address and port and those of the listener, as on AWS. On a health
check it has none. The header does not name a VPC endpoint that the client came through.

HTTPS listeners require a default certificate. Supply one when creating a listener or changing an HTTP listener to HTTPS; an omitted certificate list on an existing HTTPS listener keeps its default.

Listener responses carry the listener's default certificate in `Certificates`, and omit the
member when the listener has none. The certificate list `AddListenerCertificates` builds is
read through `DescribeListenerCertificates` rather than through a listener response, as the
reference describes.

With Floci TLS enabled, an ALB HTTPS listener on the AWS HTTPS proxy port
(normally `443`) shares that socket with AWS API callbacks. TLS SNI must uniquely
identify a listener by its load-balancer DNS name, host rules or certificate
hostnames. The selected ALB serves its own certificate and configured actions;
unmatched names and clients without SNI continue to the API backend. The public
Floci API port and non-HTTPS proxy-port collisions remain reserved. See
[TLS shared-port routing](../configuration/tls.md) for limits.


Creating an HTTPS or TLS listener without `SslPolicy` selects `ELBSecurityPolicy-2016-08`,
matching AWS's default for API, CLI and CloudFormation creation. An explicit policy
is preserved, and omitting the policy on subsequent modifications retains its current
value. These policies remain present in create, describe and modify responses;
listeners with no policy, such as HTTP listeners, omit `SslPolicy`.
With [IAM enforcement](iam.md) the condition keys `elasticloadbalancing:ListenerProtocol` and
`elasticloadbalancing:SecurityPolicy` hold the protocol and the policy the listener is made with, also where the
request names none.

Changing HTTPS to HTTP or TLS to TCP removes the SSL policy and certificate configuration.
Changing HTTP to HTTPS or TCP to TLS requires an explicit SSL policy and default certificate;
missing either rejects the modification without changing the listener. Changing other
properties without changing protocol retains the existing security settings.

Gateway Load Balancer listeners require omitted `Port` and `Protocol` fields on both create and modify requests. Their portless control-plane configuration does not provide GENEVE packet forwarding.

| Action | Description |
|--------|-------------|
| CreateListener | Creates a listener and its non-deletable default rule. A repeated request gives the listener that is there. A load balancer has at most 50. |
| DescribeListeners | Returns the listeners of a load balancer, or the ones the request names. One of the two is required. |
| ModifyListener | Updates a listener's configuration and default actions. |
| ModifyListenerAttributes | Updates persisted listener attributes, those [its load balancer's type can have](#attributes-by-type). |
| DescribeListenerAttributes | Returns attributes stored for a listener. |
| DeleteListener | Deletes a listener and stops its socket. A repeated deletion succeeds until Floci restarts. A listener that never was, or that was deleted with its load balancer, is refused with `ListenerNotFound`. |
| AddListenerCertificates | Adds certificates to a listener. |
| RemoveListenerCertificates | Removes certificates from a listener. |
| DescribeListenerCertificates | Lists certificates associated with a listener. |

### Mutual TLS

A listener's `MutualAuthentication` decides what happens to the certificates of its clients. A listener with a
certificate that was given none has the mode `off`, and `ModifyListener` replaces all of the settings at once.

- `verify` admits a client whose certificate leads to an authority in the listener's trust store and is not in one of
  its revocation lists. The certificate must be one for clients: a key usage must include `digitalSignature` or
  `keyAgreement` and an extended key usage `clientAuth`, where the certificate has them. An expired one is refused
  unless `IgnoreClientCertificateExpiry` is set. A certificate of the bundle counts only while it is valid and if its
  basic constraints and key usage let it issue others, for as long a chain as its path length and for the names its
  name constraints allow; an intermediate authority counts without its root.
- `passthrough` (HTTPS only) admits every client and hands the certificates it presents to the target, unchecked.
- `off` asks for no certificate.

A client that is not admitted completes the TLS handshake, and then the listener closes the connection before any rule,
sign-in or target sees a byte of it. AWS's guides do not say at which point it ends the connection. Everything that
cannot be decided is refused: a client without a certificate, a trust store that cannot be read, or a revocation list
in the name of the client's issuer that the issuer did not sign. An expired revocation list stays in force. A change of
the listener, the bundle or the lists counts from the next request on, on open HTTP connections as well; a WebSocket and
a connection that a TLS listener already relays go on.

An Application Load Balancer tells the target about an admitted client in the `X-Amzn-Mtls-Clientcert-Serial-Number`,
`-Issuer`, `-Subject`, `-Validity` and `-Leaf` headers, and with `passthrough` in `X-Amzn-Mtls-Clientcert`. It removes
any of these that the client sent, in both modes. A Network Load Balancer's TLS listener takes `verify` and `off`, and
`ClientCertificateIdentityFilters`: a client must match one of them. `AdvertiseTrustStoreCaNames` has the listener name
its authorities in the handshake. Where several listeners share one port of Floci's address, the names are sent only
if every one that asks for certificates advertises them.

`verify` needs a trust store of the same account and Region; Floci shares none between accounts. For `off` and
`passthrough` Floci keeps nothing but the mode. Connection logs, the `TrustStoreAssociationStatus` of shared trust
stores and the quotas for trust stores are not supported.

| Action | Description |
|--------|-------------|
| CreateTrustStore | Creates a trust store of the certificates in a PEM bundle in S3. It is `ACTIVE` at once. |
| ModifyTrustStore | Replaces the bundle. |
| DescribeTrustStores | Lists or returns trust stores. |
| DeleteTrustStore | Deletes a trust store no listener uses. |
| AddTrustStoreRevocations | Adds certificate revocation lists in PEM from S3. |
| RemoveTrustStoreRevocations | Removes revocation lists by their IDs. |
| DescribeTrustStoreRevocations | Lists or returns the revocation lists of a trust store. |
| DescribeTrustStoreAssociations | Lists the ARNs of the listeners that use a trust store. |
| DeleteSharedTrustStoreAssociation | Refused, as no trust store is shared with another account. |
| GetTrustStoreCaCertificatesBundle | Returns a link to the bundle that works for ten minutes. |
| GetTrustStoreRevocationContent | Returns a link to a revocation list that works for ten minutes. |

Elastic Load Balancing reads the files with the caller's permissions, so with IAM enforcement on the caller needs
`s3:GetObject` on the object, or `s3:GetObjectVersion` for a version of it. It takes certificates of version 3 with RSA
keys of 2048 to 8192 bits or P-256, P-384 and P-521 keys and SHA-2 signatures, and files of at most 50 MB. A bundle has
no blank lines, and its comments start with `#` and hold no `-`.

### Rules

| Action | Description |
|--------|-------------|
| CreateRule | Creates a non-default listener rule with conditions, actions, transforms, and priority. |
| DescribeRules | Returns the rules of a listener, or the ones the request names. One of the two is required. |
| ModifyRule | Updates a listener rule's conditions, actions, and transforms. |
| DeleteRule | Deletes a non-default listener rule. |
| SetRulePriorities | Atomically updates rule priorities after validating uniqueness. |

### Tags

| Action | Description |
|--------|-------------|
| AddTags | Adds tags to supported ELBv2 resources. Refused, like the other two, when one of the resources is not there. |
| RemoveTags | Removes tags from supported ELBv2 resources. |
| DescribeTags | Returns tags for up to 20 supported ELBv2 resources. |

### Metadata

| Action | Description |
|--------|-------------|
| DescribeSSLPolicies | Returns AWS's predefined security policies with their protocols and ciphers. |
| DescribeAccountLimits | Returns standard default ELBv2 account limits. |

## Behavior Notes

- `CreateLoadBalancer` retries with the same name, type, scheme, IP address type, subnets,
  static addresses, security groups and tags return the existing load balancer without resetting its listeners
  or attributes. Omitted defaults and reordered subnet, security-group and tag collections
  describe the same configuration. A name used with different settings returns
  `DuplicateLoadBalancerName`. A load balancer of another type is separate: an Application and a
  Network Load Balancer can have the same name.
- `CreateTargetGroup` with the name and settings of a target group returns that one, with or
  without its tags. Other settings return `DuplicateTargetGroupName`.
- `CreateTargetGroup` needs a `Port` and a `VpcId`, as on
  [AWS](https://docs.aws.amazon.com/elasticloadbalancing/latest/APIReference/API_CreateTargetGroup.html), and
  for the target type `lambda` it takes none of `Port`, `Protocol` and `VpcId`. A group of the target type
  `alb` has the protocol TCP, and only HTTP and HTTPS groups have a `ProtocolVersion`. A health check path
  begins with `/` and has no spaces, and `ModifyTargetGroup` refuses a health check timeout that is longer
  than the interval. A target group that has such settings from an earlier version keeps them, also when a
  request or a stack's update repeats them with another change.
- A stack resource whose `Name` a load balancer or target group outside of it has fails with
  `DuplicateLoadBalancerName` or `DuplicateTargetGroupName`, whatever the settings, and leaves that one as it is.
- A stack update that changes the `Scheme`, `Type` or `Name` of a load balancer, or the `Port`,
  `Protocol`, `ProtocolVersion`, `VpcId`, `TargetType`, `IpAddressType` or `Name` of a target group,
  makes another one, moves the stack's listeners to it and then deletes the old one. When the
  template keeps the `Name`, the update fails with the "same name" message instead, except for
  another `Type`.
- `DescribeLoadBalancers`, `DescribeTargetGroups`, `DescribeListeners` and `DescribeRules` split
  results by `PageSize` (1 to 400) and resume from `Marker`, answering a `NextMarker` while more
  remain. Without `PageSize` they return every match. `DescribeAccountLimits` and
  `DescribeListenerCertificates` return their complete results without a `NextMarker`.
- HTTP and HTTPS target groups use their configured protocol for both application requests
  and WebSocket upgrades. An HTTPS target requires a TLS handshake; a failed handshake
  never falls back to plaintext. Backend certificates may be self-signed or expired, as on
  AWS ALB. This trust setting applies only to the target clients and health checks.
- Backend connection and TLS handshake errors return 502 for HTTP requests and WebSocket
  upgrades. Connection and handshake timeouts use ten-second deadlines and return 504.
- HTTP and HTTPS health checks use their own configured protocol and port, independently
  of the target's application protocol. HTTPS health checks require a TLS handshake,
  preserve the configured success-code matcher, and do not follow redirects.
- One health-check deadline covers connection, TLS handshake and response headers.
  Partial bytes do not renew it. Expiry closes the probe and counts toward `Target.Timeout`.
- Health probes ignore JVM proxy settings and use the ALB's managed backend transport
  when native VPC networking is enabled. A timed-out lookup keeps
  its target and shared worker slot until the underlying work actually exits. This bounds
  background work even when name resolution ignores interruption.
- Backend TLS uses the runtime's supported protocols and ciphers. Floci does not reproduce
  AWS ALB's backend security-policy selection from the frontend listener policy.
- With native VPC networking and security-group enforcement enabled, each ALB subnet has a
  service-held ENI and protected namespace. HTTP/HTTPS requests, WebSocket handshakes, and
  health checks originate from those private addresses using the ALB's security groups.
  Target ingress can reference the ALB security group; ALB egress and VPC routes still apply.
  A missing backend namespace fails the connection instead of using the emulator's network.
  `SetSecurityGroups` updates these ENIs, `SetSubnets` reconciles them, and deletion removes
  their helpers before releasing their addresses. `CreateLoadBalancer` answers once the ENIs are
  there. The load balancer is `provisioning` until their namespaces run, and takes listeners
  meanwhile; if they cannot run it is `failed` and can be deleted, or the same request tries again.
  CloudFormation waits until it is `active`. `DeleteLoadBalancer` answers first, too: the load
  balancer and its listeners are gone then, and its ENIs some seconds later. Until they are, they
  keep their subnets and security groups in use, as on AWS. A release that fails is tried again,
  also after a restart. Saved ENI identities support restoration.
  The ENIs of all subnets connect at once, up to eight at a time, and leave at once, as those of an
  interface endpoint do. None accepts a connection before the security-group rules and routes of
  all of them are in place, and when one fails to connect, none of the new ones stays. Floci logs
  `Started 3 network interfaces of ...` with the seconds spent on Docker, on waiting for other
  resources, on security-group policies and on routes.
- The managed backend transport uses the stock Dante SOCKS5 server in the network helper.
  Only the emulator's control address may connect to that listener. Its return-route exception
  matches replies to that connection; target traffic follows the normal VPC rules.
  Custom network-helper images must include `sockd`, supplied by Alpine's `dante-server` package.
- Unless native frontends or [addresses in a VPC](#addresses-in-a-vpc) are enabled, ALB frontend listeners
  share the emulator's network address. This backend transport
  does not enforce frontend security-group ingress or provide a native public ALB address.
  NLB TCP listeners retain their existing transport. Native ALB backend networking currently
  follows the native VPC implementation's IPv4 boundary.
- TCP listeners relay bytes bidirectionally without parsing HTTP or terminating TLS. When one side closes its connection, the other gets all it sent before that, and is closed then. A client that ends only its sending side still gets its target's answer, except from a listener that terminates TLS. TLS passthrough requires a TCP listener, with certificates configured at the target, not at the listener. Targets are selected per connection using round-robin among healthy targets, falling back to registered targets when none are healthy. The default TCP idle timeout is 350 seconds, configurable via the `tcp.idle_timeout.seconds` listener attribute (60 to 6000 seconds).
- TCP listeners require a dedicated local port on Floci's address. Floci shares its address across load balancers, so a second listener on an in-use TCP port registers successfully and logs a warning, but serves no traffic there until the listener holding the port is deleted or moved, and ports reserved by Floci remain unavailable. With [addresses in a VPC](#addresses-in-a-vpc), every TCP listener is also served at its load balancer's own addresses, where neither limit applies. For TLS termination, use an NLB TLS listener at its load balancer's [addresses in a VPC](#addresses-in-a-vpc) or its frontends.
- A TCP listener never takes a port away from another load balancer's HTTP or HTTPS listener. Those are selected by their load balancer's name and the port, as on AWS, where each load balancer has its own addresses: an HTTP listener by `Host` through the emulator's endpoint (a request to Floci's port whose `Host` names the load balancer and the listener port), and an HTTPS listener on the TLS proxy's port (`floci.tls.https-port`) by SNI. On any other port the TCP listener keeps the local socket, so a client that connects to that port directly reaches the TCP listener.
- Floci's address serves HTTP, HTTPS and TCP listeners only. An NLB `TLS` listener takes no port there: its load balancer's own addresses and frontends serve it. A `UDP`, `TCP_UDP`, `QUIC`, `TCP_QUIC` or `GENEVE` listener is registered and described as usual but serves no traffic, on Floci's address or at its load balancer's own addresses, and takes no port. For example, an NLB `TLS:443` listener and an ALB `HTTPS:443` listener can coexist, and the ALB serves the port. Changing a TCP listener to TLS releases its port.
- An asynchronous socket-bind failure retains the admitted listeners and retries while they
  remain configured. Retry delays grow from 100 milliseconds to five seconds; a successful
  bind resets the delay. Deleting the last listener or stopping Floci cancels its retry.
  An external process holding the port must still release it before Floci can serve traffic.
- HTTPS listeners terminate TLS using the configured ACM or IAM server certificates, with SNI certificate selection. When several load balancers share one local HTTPS port, clients must send SNI to identify the certificate they need; a connection without SNI cannot identify a particular load balancer before the TLS handshake.
- With TLS enabled, Floci's TLS proxy holds `floci.tls.https-port` (443 by default) for AWS API calls and CloudFormation `cfn-response` callbacks. While an HTTPS listener is on that port, the proxy reads the ClientHello's SNI without terminating TLS; otherwise it hands each connection to Floci on its first bytes. Floci's own endpoint names, including `localhost.floci.io` and configured API and callback hosts, take precedence over ALB claims. This includes the exact hostname in `floci.services.iot.endpoint-address` regardless of its configured port or DNS suffix. Under Floci's endpoint DNS suffixes, the proxy routes to an ALB only for its generated DNS name, or, with `FLOCI_DNS_SPOOF_AWS_ENDPOINTS=true`, for a public Route 53 alias or CNAME of it under an AWS suffix that is not itself an AWS endpoint's name, such as `app.us-east-1.example.amazonaws.com`. For other names it also accepts an ALB certificate hostname or a hostname declared by a `host-header` rule. Connections without SNI and unclaimed names go to Floci.
- The proxy can assemble the first TLS record across TCP segments. A ClientHello split across multiple TLS records goes to Floci. A proxied connection stays with the listener selected from its ClientHello, even if that listener loses the SNI claim or the TLS session exposes no requested SNI after resumption. Requests on the connection return `502` if the selected listener is removed and the connection remains open. A resumed handshake whose ClientHello omits SNI goes to Floci at the proxy.
- Targets behind an ALB on the AWS-HTTPS port see the client's address in `X-Forwarded-For`, not the proxy's. HTTP and TCP listeners on that port serve no traffic. Set `floci.tls.https-port=0` to give them the port.
- ACM certificates must be issued before attaching them. Reimporting an attached ACM certificate refreshes subsequent full TLS handshakes; existing connections keep their negotiated certificate. Reload does not invalidate TLS session caches: a resumed session can retain its previously authenticated certificate after replacement or removal until the session expires or is invalidated. ACM deletion and revocation are refused while a listener still references the certificate.
- Certificate replacement keeps the previous key material available to new handshakes while the replacement loads. A failed reload leaves the previous certificate active.
- Unusable saved listeners are retained for correction and logged individually so other saved listeners can start.
- HTTP or HTTPS listeners sharing a local port must use the same protocol. Requests select a load balancer by its DNS name, a public Route 53 alias, a hostname declared by its rules, or a certificate hostname; ambiguous hostnames return 502. TCP never serves a port alongside either protocol; see the TCP note above.
- Load balancer, target group, listener, rule, and tag state is persisted through Floci storage and rebuilt on service startup.
- Load balancers return `active` after their required backend namespaces are ready.
  Native ALBs remain `provisioning` during preparation. Failed preparation attempts clean up
  their owned resources; a cleanup failure retains the failed balancer and ENI identities for deletion.
- `CreateLoadBalancer` is idempotent, as AWS documents it: repeating the call with the same name, type, scheme, IP address type, subnets, [static addresses](#static-addresses), security groups and tags returns the existing load balancer, and changing any of them but the type returns `DuplicateLoadBalancerName` with the message `A load balancer with the same name '<name>' exists, but with different settings`.
- `CreateLoadBalancer` takes `Subnets` or `SubnetMappings`; specifying both is rejected with `ValidationError`. Application Load Balancers use the regional zone policy described below: by default, two distinct ordinary AZs are required in every region. Empty subnet requests remain invalid. Requests below the minimum return `ValidationError`: `At least two subnets in two different Availability Zones must be specified` (or `At least one subnet must be specified` when single-zone operation is enabled). Subnet-count checks precede lookup, and rejected requests create no load balancer. CloudFormation uses the same service validation; an update that keeps the balancer and omits subnets preserves its current subnets.
- `SetSubnets` uses the same regional policy for `Subnets` and `SubnetMappings`. Specifying both, an empty request, or a request below the effective AZ minimum is rejected before mutation. Repeated zones return `InvalidConfigurationRequest`: `A load balancer cannot be attached to multiple subnets in the same Availability Zone`. With no subnets, NLB and GWLB return `ValidationError`: `At least one subnet must be specified`. AWS does not document the one-subnet ALB update error; Floci uses the create error and order. Each selected subnet must belong to the load balancer's VPC. Network Load Balancers may use one subnet. The AWS requirement that a Gateway Load Balancer retain every existing subnet is not currently enforced.
- `DescribeProvisionedCapacity` is a Floci Query extension, using version `2015-12-01`
  and one `LoadBalancerArn`. Without a [capacity reservation](#capacity-reservations) its
  `ProvisionedCapacity` has `MinimumLBCapacityUnits=0`, `Status=disabled` and
  `DecreasesRemaining=4`. With one it has the reserved units, `Status=provisioned` and
  what is left of the four decreases a day. `LastModifiedTime` is absent. Load balancer
  startup or health does not imply a pending capacity reservation.
  The action rejects invalid scope and other types, and hides deleted or inaccessible
  load balancers. With IAM enforcement enabled, its policy action is
  `elasticloadbalancing:DescribeProvisionedCapacity`, scoped to the named load balancer.
  The public AWS ELBv2 endpoint rejected this action with `InvalidAction` in a live
  comparison using an ordinary account; it is not in the public SDK model. The public
  `DescribeCapacityReservation` action remains separate.
- `ModifyProvisionedCapacity` is its Floci Query extension counterpart, with the same version,
  `LoadBalancerArn`, scope and IAM checks (policy action
  `elasticloadbalancing:ModifyProvisionedCapacity`). It takes one non-negative integer
  `MinimumLBCapacityUnits`, sets the load balancer's [capacity reservation](#capacity-reservations)
  to it (`0` gives it up), and answers with the same `ProvisionedCapacity` as
  `DescribeProvisionedCapacity`. Unlike `ModifyCapacityReservation` it has no 100 LCU minimum or
  15,000 LCU maximum, and it allows four decreases a day (then
  `MinimumLBCapacityUnitsDecreaseThrottling`), because callers that size a replacement load
  balancer from its predecessor's traffic ask for as little as 1. The NLB members
  (`MinimumNLBCapacity` and the others) are not implemented.
- A Query list is read at every number the request gives, past a gap and in the bare `Subnets.N` spelling too, so IAM checks each subnet, security group, resource and tag a request acts on. A member numbered 0 is refused with `MalformedInput`, and a tag without a `Key`, a target without an `Id` or an action without a `Type` with `ValidationError`. With IAM enforcement on, `elasticloadbalancing:Subnet` holds each of `Subnets` or the `SubnetId` of each of `SubnetMappings` (see [IAM](iam.md)).
- EC2 refuses deletion of subnets and VPCs still referenced by load balancers with `DependencyViolation`. These account- and region-scoped dependencies follow persisted load balancer state; changing subnets or deleting the load balancer releases its old references. A CloudFormation update that names other subnets in `Subnets` or `SubnetMappings` moves the load balancer the way `SetSubnets` does, and a rolled-back update moves it back. An independent target group does not prevent subnet or VPC deletion.
- HTTP listener sockets are preserved when listener actions change and are restarted only when socket-level settings such as port change.
- In CloudFormation, `Fn::GetAtt` returns a target group's `LoadBalancerArns` as a list. The list is read when the stack creates or updates the target group, so a stack that creates the group and its listener together gets an empty list, and a listener added or removed later shows only after the next update of the group itself.
- Gateway listeners require `Protocol` and `Port` to be omitted on create and modify. Their control-plane response reports `GENEVE` without a port. CloudFormation preserves omitted gateway listener settings on create and update; other load balancer types retain their existing `HTTP` and port 80 defaults.
- Instance targets are resolved through EC2 instance private addresses so local load balancer traffic can reach containers. An instance port that an ECS task on that container instance publishes resolves to the task's container instead, which is how an ECS service in `bridge` or `host` network mode serves an `instance` target group (see [ECS](ecs.md)).
- Target health starts in `initial` state with reason `Elb.RegistrationInProgress` and is updated by Floci's health checker when monitoring is active.
- A newly registered non-Lambda Application Load Balancer target (HTTP/HTTPS target group) becomes healthy after its first successful check. Network and Gateway target groups retain `HealthyThresholdCount` for initial admission. The threshold applies to every group when recovering from `unhealthy`.
- Lambda target groups default to disabled health checks. A registered Lambda target with checks disabled reports `unavailable` and `Target.HealthCheckDisabled`. Checks may be enabled or disabled for Lambda groups; enabled checks currently report `healthy` without invoking the function. Disabling checks for any non-Lambda target group fails with `InvalidConfigurationRequest` before changing its settings. The message names the target type, for example `Health check enabled must be true for target groups with target type 'ip'`.
- Health checks probe the target group's `HealthCheckPort` when it is a port number, and each target's own port when it is `traffic-port` (the default).
- `CreateTargetGroup` and `ModifyTargetGroup` accept `HealthCheckIntervalSeconds` from 5 to 300 seconds.
  If you omit it from `ModifyTargetGroup`, the target group keeps its current interval.
- For faster local readiness tests, set
  `floci.services.elbv2.max-health-check-interval-millis`, for example `100`.
  Zero, the default, preserves each target group's requested interval. A positive
  value caps the scheduled probe interval without changing settings returned by
  the API, probe timeouts, or healthy and unhealthy thresholds. This local
  extension deliberately accelerates health transitions and does not reproduce
  AWS wall-clock timing. A target that is still `initial` becomes `unhealthy` only
  after the time the target group's own interval and unhealthy threshold ask for, so
  the first check that passes still admits an Application Load Balancer's target that
  is slow to start. An ECS service likewise replaces a task for its failing target
  only after the time the target group's own interval and unhealthy threshold ask for
  (see [ECS](ecs.md)). The setting also holds for [Classic load balancers](elb-classic.md),
  for each instance until that is in service. When ELBv2 is enabled, negative values are rejected during startup,
  before persisted listeners or health checks are restored, including on an empty store.
- Health probes are real HTTP requests that go through a bounded probe queue, and one target never has overlapping
  probes. Registering a target starts its cadence; an earlier group timer tick does not advance its health
  threshold. Probe ownership survives deregistration until the worker exits. `CreateTargetGroup` and
  `ModifyTargetGroup` check `HealthCheckIntervalSeconds` against the AWS range of 5 to 300 before they change
  stored settings or active timers.
- `HealthCheckProtocol` defaults to the target group's own protocol for `HTTP` and `HTTPS`, to `HTTP` for target type `alb`, and to `TCP` for every other protocol, as for Network and Gateway Load Balancers. A target group of an earlier version keeps the check it has: change an `HTTPS` group's `HTTP` check with `ModifyTargetGroup` if its targets speak TLS alone. A health check uses `HTTP`, `HTTPS` or `TCP`. `TCP` is refused for `HTTP` and `HTTPS` target groups and for target type `alb`. `GENEVE`, `TLS`, `UDP`, `TCP_UDP`, `QUIC` and `TCP_QUIC` are refused for every target group. Each refusal is a `ValidationError` naming the protocols the target group takes, such as `Health check protocol 'TCP' must be one of 'HTTP, HTTPS'`, from `CreateTargetGroup` and `ModifyTargetGroup` alike, and changes nothing.
- A `TCP` check has no `HealthCheckPath` or `Matcher`. Naming either for one, the default `TCP` check included, is refused with `InvalidConfigurationRequest` (`Health check paths are not supported for TCP health checks`, and the same for matchers). Moving a `TCP` check to `HTTP` or `HTTPS` takes both, or `ModifyTargetGroup` answers `ValidationError` `Path and return code are required for layer 7 health checks.`. Moving a check to `TCP` drops its path and matcher.
- For a target group with `ProtocolVersion: GRPC`, ELBv2 stores and returns `Matcher.GrpcCode`, which defaults to `12`, and `HealthCheckPath` defaults to `/AWS.ALB/healthcheck`. A target group of an earlier version keeps the path it has. See [HTTP/2 and gRPC](#http2-and-grpc) for the traffic.
- A target group with `ProtocolVersion` `HTTP2` or `GRPC` works with HTTPS listeners only. `CreateListener`, `ModifyListener`, `CreateRule` and `ModifyRule` refuse to forward to one from an HTTP listener with `InvalidLoadBalancerAction`: `Listener protocol 'HTTP' is not supported with a target group with the protocol-version 'GRPC'`. Changing an HTTPS listener to HTTP is refused the same way while its default actions or one of its rules forward to such a target group. An HTTP listener or rule that forwards to one from an earlier version keeps doing so, also when a request or a stack's update repeats that action with another change, and answers `464`.
- Each `CreateListener` automatically creates an immutable default rule (`priority=default`, `isDefault=true`). This rule cannot be deleted; use `ModifyListener` to change its action.
- `RegexValues` of `PathPatternConfig`, `HostHeaderConfig` and `HttpHeaderConfig` support regex conditions in `CreateRule`, `ModifyRule`, `DescribeRules`, and CloudFormation `ListenerRule`. `RegexValues` directly in the condition does the same and is described in the configuration of its field. Each expression is 1 to 128 characters; a condition accepts either glob `Values` or `RegexValues`. Rules containing regexes allow at most three match evaluations per condition and five across the rule. Expressions match the whole request path without its query string, host name without its port, or header value, and multiple expressions are ORed. Host names and header values are matched without regard to case, paths with it. Matching uses RE2/J with bounded, linear-time execution. Lookarounds, backreferences, atomic groups, possessive quantifiers, recursion, subroutines, and Unicode character classes are rejected. Escaped or quoted literal text remains valid.
- A rule can have one `host-header-rewrite` and one `url-rewrite` transform (`Transforms` of `CreateRule`, `ModifyRule`
  and CloudFormation's `ListenerRule`), which
  [rewrite a request](https://docs.aws.amazon.com/elasticloadbalancing/latest/application/rule-transforms.html) before a
  `forward` action sends it to an instance, IP or Lambda target. They don't change which rule a request takes. The
  first match of `Regex` is replaced with `Replace`, in which `$1` is the first capture group. A request the expression
  doesn't match goes to the target as it is, and one whose result isn't a valid host or path is answered `500`. A URL
  rewrite sees the path with the query string. A host rewrite sees the host name without its port, which stays unless
  `Replace` names another, and it applies with `routing.http.preserve_host_header.enabled` too. AWS's pages don't say
  either, nor what several `Rewrites` in one transform do: in Floci the first that matches is used. `ModifyRule` keeps
  the transforms it doesn't name, and `ResetTransforms` removes them. So does an empty `Transforms` list in a stack; a
  stack update that drops the property leaves them. `Regex` and `Replace` are at most 1,024 characters, with the
  regular expression features listed above.
- Path patterns and HTTP methods are compared with case, host names, header values and query strings without, as
  [AWS does](https://docs.aws.amazon.com/elasticloadbalancing/latest/application/rule-condition-types.html). Of a header a
  request sends more than once,
  [every value is compared](https://docs.aws.amazon.com/elasticloadbalancing/latest/APIReference/API_HttpHeaderConditionConfig.html)
  until one matches.
- A `source-ip` condition matches when one of its blocks holds the client's address, the one Floci adds to `X-Forwarded-For`.
  A client on the Docker host that connects to a published port has the Docker network's gateway as its address, and so has
  every client on Docker Desktop. With [addresses in a VPC](#addresses-in-a-vpc), it is the client that connects to the load
  balancer's node. Only when Floci runs natively on a Docker Desktop host does the node's relay hide that client. There the
  condition matches every request with `0.0.0.0/0`, as the relay's clients are on IPv4, and none with any other block: a rule
  that allows a range doesn't apply, and one that blocks a range doesn't either.
- A `path-pattern` condition is compared with the normalized path, as AWS evaluates rules
  "[only after URI normalization occurs](https://docs.aws.amazon.com/elasticloadbalancing/latest/application/rule-condition-types.html#path-conditions)".
  AWS doesn't say which normalization. Floci's is that of RFC 3986: encoded letters, digits and `-._~` are decoded and dot
  segments removed, while repeated slashes and `%2F` stay. The target gets the path as it was sent.
- `CreateRule` and `ModifyRule` refuse a condition whose `Field` is missing or isn't one of Elastic Load Balancing's with
  `ValidationError`. A rule stored with one by an earlier version matches no request.
- They also refuse a value that AWS doesn't take: a `source-ip` block without a prefix length, a host name without a dot, a
  method that isn't in capitals, the header name `Host`, a value that is too long, and `Values` for a field other than
  `host-header` and `path-pattern`. Floci doesn't check the characters of a path pattern.
- A rule needs a condition, and as on AWS it has at most five of them, one each on `host-header`, `http-request-method`,
  `path-pattern` and `source-ip`, with
  [five values and six wildcards](https://docs.aws.amazon.com/elasticloadbalancing/latest/application/load-balancer-limits.html)
  together. A listener's default rule can't be modified, moved or deleted: `ModifyListener` changes its actions.
- Mixed glob and regex values, invalid regex syntax, and excess per-rule match values return AWS's `ValidationError` messages. The syntax error does not echo the submitted pattern.
- Every request is held to the lengths, patterns, ranges, enum values and required members of the Elastic Load Balancing
  API before the operation looks for what it names. One that breaks a constraint is a `ValidationError` with AWS's text
  and every broken one in it: `1 validation error detected: Value '401' at 'pageSize' failed to satisfy constraint:
  Member must have value less than or equal to 400`. `tools/aws/regen_elbv2_shapes.py` generates the constraints from
  botocore's service model.
- `CreateListener`, `ModifyListener`, `CreateRule` and `ModifyRule` refuse
  [actions that AWS doesn't take](https://docs.aws.amazon.com/elasticloadbalancing/latest/application/rule-action-types.html)
  with its codes and messages: two of `forward`, `redirect` and `fixed-response`, one of these that isn't the last by
  `Order`, `authenticate-oidc`, `authenticate-cognito` or `jwt-validation` on a listener that isn't HTTPS, a redirect
  from HTTPS to HTTP or one that keeps protocol, host, port and path, a redirect or fixed response with an invalid
  port, path, status code or content type, more than five target groups, a weight outside 0 to 999, and target group
  stickiness without a duration. A listener or rule that has such actions from an earlier version keeps them,
  also when a request or a stack's update repeats them with another change.
- A listener forwards to target groups of the protocols that go with its own: HTTP and HTTPS to either, and the others as
  the [Network Load Balancers guide](https://docs.aws.amazon.com/elasticloadbalancing/latest/network/load-balancer-target-groups.html)
  lists them. Another target group is refused with `IncompatibleProtocols`.
- An action answers with [AWS's default](https://docs.aws.amazon.com/elasticloadbalancing/latest/APIReference/API_RedirectActionConfig.html)
  for what the request left out: `#{protocol}`, `#{host}`, `#{port}`, `/#{path}` and `#{query}` of a redirect,
  `text/plain` of a fixed response, and weight `1` and stickiness off of a forward. `#{protocol}` is the listener's
  protocol. `#{port}` is the port of the request's `Host` header, or the listener's when it names none.
- A rule with an action Floci doesn't carry out, such as `jwt-validation`, or with two sign-in actions answers `401`, and its other actions don't run. A TCP or TLS listener closes the connection.
- A rule with an `authenticate-oidc` or `authenticate-cognito` action signs the caller in before its other actions run. It needs an HTTPS listener: a request that gives one to another listener is refused, and an HTTP listener that has one from an earlier version answers `401`. A rule whose settings can't be used for a sign-in, such as a user pool of an account other than the load balancer's or an ARN that isn't the pool's own, answers `500`. `OnUnauthenticatedRequest` `deny` answers `401`, or redirects like `authenticate` when the request's cookie shows a session of this rule that has ended, `allow` forwards the request with no identity, and `authenticate` (the default) answers `302` to the authorization endpoint, which for `authenticate-cognito` is the pool's own, served by Floci's Cognito. The redirect carries `response_type=code`, the client id, `redirect_uri` `https://<Host>/oauth2/idpresponse`, the action's `Scope` (default `openid`), a one-use `state`, and a nonce in the `AWSALBAuthNonce` cookie. The `state` carries the open sign-in, sealed with a key Floci makes at startup, for 15 minutes, so any number of sign-ins can be open at once. A request whose address is too long for it is answered `507`. A listener with an authenticating rule answers `GET /oauth2/idpresponse` itself: it takes the `state` once, requires the nonce cookie and the same `Host`, redeems the code at the provider's token endpoint (Floci's own Cognito token code for `authenticate-cognito`), reads the user's claims and starts a session, then redirects to the original path and query with an `AWSELBAuthSessionCookie-0` cookie (`Secure`, `HttpOnly`). The cookie lasts 7 days, the session `SessionTimeout` (default 7 days). A cookie is honored only by the rule that made it, and only while that action's settings are unchanged. A rule with `allow` starts no sign-in, and one with `deny` only for a user whose session of that rule has ended, so any other request to them counts as unauthenticated, also after a sign-in at another rule. An authenticating rule drops the `x-amzn-oidc-*` headers a client sends, and forwards `x-amzn-oidc-identity`, `x-amzn-oidc-accesstoken` and `x-amzn-oidc-data` (an ES256 token signed with a key Floci makes at startup, with the load balancer's ARN as `signer`) for a signed-in caller. A code the provider rejects or a provider Floci can't reach gives no session: the callback answers `401` or `500`, and nothing is forwarded. Once the user's access token has ended, the next request renews it and the claims with the refresh token, within `SessionTimeout`. When the provider refuses, can't be reached or gave no refresh token, the session ends and `OnUnauthenticatedRequest` decides the request. AWS keeps a session without a refresh token until `SessionTimeout`. A provider whose token answer has no `expires_in` gives no session. For `authenticate-cognito`, a disabled user isn't renewed. Sessions are held in memory and end when Floci restarts. Floci doesn't serve a public key for `x-amzn-oidc-data`, or split a cookie over `-1`, `-2` shards.
- With IAM enforcement on, `CreateListener`, `ModifyListener`, `CreateRule` and `ModifyRule` also need `cognito-idp:DescribeUserPoolClient` on each user pool their `authenticate-cognito` actions name. The Application Load Balancers guide says: "To enable a user to configure a load balancer to use Amazon Cognito to authenticate users, you must grant the user permission to call the `cognito-idp:DescribeUserPoolClient` action."
- Rule priorities are unique per listener: `CreateRule` and `SetRulePriorities` only reject a priority held by another rule on the same listener. `SetRulePriorities` is atomic: all priority assignments are validated before any change is committed.
- `DeleteTargetGroup` is rejected with `ResourceInUse` while the target group is referenced by any listener or rule.
- HTTPS and TLS certificate ARNs must refer to existing IAM server certificates or ACM certificates. `CreateListener`, `ModifyListener` and `AddListenerCertificates` reject a blank or unknown ARN with `CertificateNotFound`. When `ModifyListener` changes the protocol to HTTPS or TLS, it checks any inherited certificate ARNs too. HTTPS and TLS listeners also need a default certificate: `CreateListener` and `ModifyListener` reject an absent or empty effective certificate list with `InvalidConfigurationRequest`. A referenced IAM server certificate cannot be deleted: `DeleteServerCertificate` returns `DeleteConflict` until the certificate is removed from the listener. Writes recording a new IAM certificate reference hold IAM's certificate lock, so the certificate cannot be deleted between the check and the write. A refused change preserves the listener's previous port, protocol, policy and certificates.
- `RemoveListenerCertificates` refuses removal of an HTTPS or TLS listener's default certificate with `OperationNotPermitted` (400) and preserves the certificate list. Use `ModifyListener` to replace the default certificate. Additional certificates can still be removed. A default certificate the certificate list holds as well is refused too: the published sentence, that you cannot remove the default certificate for a listener, names no exception for that case, so the refusal is Floci's reading.
- A listener's default certificate is one certificate. `CreateListener` and `ModifyListener` refuse a `Certificates` list naming more than one with `TooManyCertificates` (400), as AWS does.
- The certificate list is kept apart from the default certificate. A listener created through the API starts with an empty certificate list, and `AddListenerCertificates` adds one certificate to it in each call, as `RemoveListenerCertificates` removes one. A call that names more is refused with `ValidationError` (400). `ModifyListener` replaces the default certificate and leaves the certificate list standing, so a default that was added to the list keeps serving SNI after it is replaced. `AddListenerCertificates` answers with the certificate list the add leaves behind rather than with the certificates the call named.
- `DescribeListenerCertificates` names the default certificate with `IsDefault` true and each certificate in the certificate list with `IsDefault` false, so a certificate that is both appears twice. A listener's own `Certificates` member is its default certificate alone and carries no `IsDefault`, which is where the reference puts that member.
- A load balancer's listeners share a certificate quota of 25, counting the certificates in their certificate lists and not their default certificates, which is the published Application Load Balancer quota and the number `DescribeAccountLimits` reports. `AddListenerCertificates` refuses the certificate that would pass it with `TooManyCertificates` (400). A TLS listener on a Network Load Balancer is held to the same ceiling, which is Floci's reading rather than a published number of its own.
- `DeleteRule` is rejected with `OperationNotPermitted` for the default rule.
- An HTTPS or TLS listener needs a policy that `DescribeSSLPolicies` lists: `CreateListener` and `ModifyListener`
  refuse another with `SSLPolicyNotFound`. Floci reports a listener's policy but doesn't hold its TLS connections to
  the policy's protocols and ciphers.
- `DescribeAccountLimits` returns standard default limits (e.g., 50 load balancers per region, 100 target groups, etc.).
- Responses from HTTP targets preserve repeated header values, including multiple `Set-Cookie` headers. This also applies when a target rejects a WebSocket upgrade. A Lambda target does the same for each name in `multiValueHeaders` when its target group has `lambda.multi_value_headers.enabled` set to `true`.
- A Lambda target group's `lambda.multi_value_headers.enabled` attribute (default `false`) picks one format for the event and the response. Disabled, the event carries `headers` and `queryStringParameters` with the last value the client sent for a repeated name, and the response headers are read from `headers`. Enabled, the event carries `multiValueHeaders` and `multiValueQueryStringParameters` with every value, and the response headers are read from `multiValueHeaders`. The response field of the other format is ignored: the guide says which field a function must use and not what happens to the other, so dropping it is Floci's reading. `ModifyTargetGroupAttributes` refuses any value of the attribute other than `true` or `false` with `ValidationError` (400), as `ModifyLoadBalancerAttributes` does for its boolean attributes.
- Duration-based ALB target stickiness is applied for instance and IP targets when
  `stickiness.enabled=true` and `stickiness.type=lb_cookie` (the default type). Requests
  without a usable cookie select a target normally; subsequent requests carrying the
  cookie return to that target while it remains eligible. Deregistered or unhealthy
  targets are replaced using the existing health-aware selection, including fail-open
  behavior when every target is unhealthy.
- Sticky responses include opaque, authenticated `AWSALB` and `AWSALBCORS` cookies, without
  replacing application cookies. `AWSALBCORS` takes precedence and has
  `SameSite=None; Secure`. Both cookies use `Expires` seven days in the future; the
  configured `stickiness.lb_cookie.duration_seconds` (default 86400, range 1 to 604800)
  separately limits the age of a target binding. Each response renews the binding.
  Restarting Floci invalidates existing bindings. Application-cookie stickiness,
  weighted target-group affinity, and NLB stickiness are not implemented. Cookie
  stickiness is not applied with target-group cross-zone balancing disabled or `weighted_random` routing.
- `routing.http.preserve_host_header.enabled` (default `false`) controls Host normalization for HTTP,
  WebSocket and Lambda targets. By default the client host is retained: listener ports 80 and 443
  remove an incoming port; other listener ports are appended only when the client supplied none.
  An absolute HTTP(S) request target supplies the authority instead of the Host header. When enabled,
  the original Host headers are preserved, including repeated values. These are the
  [ALB Host header rules](https://docs.aws.amazon.com/elasticloadbalancing/latest/application/edit-load-balancer-attributes.html#host-header-preservation);
  the backend address is never substituted for the client authority.
- `routing.http.drop_invalid_header_fields.enabled` (default `false`) controls request headers whose names do not match `[-A-Za-z0-9]+`. When `true`, such a header is removed before the listener's rules see the request; when `false`, it is routed to the target as before.
- `routing.http.xff_header_processing.mode` (default `append`) controls `X-Forwarded-For` for HTTP, WebSocket and Lambda targets. `append` adds the client address to any value the client sent, `preserve` forwards the client's header unchanged, and `remove` drops it. `routing.http.xff_client_port.enabled` (default `false`) adds the client port as `ip:port` or `[ipv6]:port`, in `append` mode only. `ModifyLoadBalancerAttributes` answers `InvalidConfigurationRequest` for any other value of either attribute.
- ALB HTTP and HTTPS listeners use the same `quarkus.http.proxy.*` forwarding policy as
  the shared API endpoint, including HTTPS listeners sharing the TLS proxy. With forwarding
  enabled and `trusted-proxies` configured, an admitted proxy's accepted `Forwarded` client
  address is the address appended to `X-Forwarded-For`; untrusted headers cannot replace
  the connection's client address.
- With Floci running natively on Linux and bound to loopback, the client address of a container that connects
  through Floci's bridge gateway relay is the container's, in `X-Forwarded-For` and in the access logs.
- `X-Forwarded-Proto` uses the effective client connection after configured proxy handling.
  `X-Forwarded-Port` uses the original listener port. Both replace any value the client sent.
- A target whose address and port are Floci's own gets a request from Floci to itself. What answers it there gets these
  headers, but takes the source address and the scheme from the load balancer's connection, also where Floci trusts a
  reverse proxy. Behind a target group of protocol version `HTTP2` it gets no `Forwarded` or `X-Forwarded-*` header
  while `quarkus.http.proxy.proxy-address-forwarding` is on. A `;` in the request's path goes to it as `%3B`, so that
  Floci answers the whole path, as a rule's conditions read it. A request is answered `400` when the page Floci would
  serve has another rule than the one it met, and when the dot segments of its path, or of what a URL rewrite makes of
  it, can be read in more than one way. Another target gets the path as sent, and no such answer.
- A request whose target is not a path, `*` or a whole URI of its own scheme, or has a fragment, is answered `400`
  before a rule is read, whatever the target group holds. AWS answers `400` when ["the client sent a malformed request
  that does not meet the HTTP specification"](https://docs.aws.amazon.com/elasticloadbalancing/latest/application/load-balancer-troubleshooting.html).
- `RegisterTargets` and `DeregisterTargets` run one at a time per target group and give it a new list of registrations, so overlapping calls keep every target each of them accepted, and a forwarded request or `DescribeTargetHealth` beside them reads one whole list. A list an earlier version persisted with a missing entry in it is read back without that entry, instead of failing every call that reads the group.
- `RegisterTargets` rejects link-local and cloud instance-metadata addresses (`169.254.0.0/16`, `fe80::/10`, `fd00:ec2::254`) with `InvalidTarget`, and the load balancer and its health checks refuse to connect to them. Loopback and private addresses stay reachable so a load balancer can front a neighbouring container.
- `RegisterTargets` and a stack's `Targets` take what the target group's type allows, as on AWS, and refuse the rest with `ValidationError`: for `ip`, an address of the VPC's own subnets, RFC 1918 or RFC 6598, or with IPv6 one of the VPC's or a peered VPC's block, for `instance`, an instance that is there, and for `alb`, the ARN of an application load balancer that is there, which Floci keeps and does not forward to. A `TargetType` other than these and `lambda` is refused. Loopback and `fc00::/7` addresses are taken too, which AWS does not do. Targets registered earlier stay, and Floci's own services register the addresses their containers have.
- `DeregisterTargets` drains each registered target for its group's `deregistration_delay.timeout_seconds` (default 300, 0 to 3600). While it drains, `DescribeTargetHealth` reports it as `draining` with reason `Target.DeregistrationInProgress` and the description `Target deregistration is in progress`, and the load balancer sends it no new requests or connections, while the ones already open to it run on. When the delay runs out the target leaves the group: an unfiltered `DescribeTargetHealth` no longer lists it, one that names it answers `unused` with `Target.NotRegistered`, and the load balancer closes what is still open to it. An HTTP request with no response yet answers `502`, and a response, WebSocket or TCP connection still open is cut. AWS finishes a deregistration early when nothing is open to the target but keeps reporting `draining` until the delay ends, so Floci reports `draining` for the whole delay. `ModifyTargetGroupAttributes` refuses a `deregistration_delay.timeout_seconds` that is not a whole number from 0 to 3600 with `ValidationError` (400).
- A Network Load Balancer cuts its open TCP and TLS connections at the end of the delay only with `deregistration_delay.connection_termination.enabled`, which `DescribeTargetGroupAttributes` reports as `false` for TCP and TLS target groups and `true` for UDP and TCP_UDP ones, as AWS does. NLB TLS listeners at VPC addresses relay traffic, so their tunnels are cut too; Floci has no UDP data plane, so UDP connections are not cut. `ModifyTargetGroupAttributes` refuses a value of that attribute other than `true` or `false` with `ValidationError` (400).
- A delay of `0`, and every Lambda target, leaves the group at once. `RegisterTargets` on a draining target registers it again and leaves what is open to it running; on AWS an IP target must wait out its delay before it can be registered again. Idle pooled connections to a drained target carry no request and are not closed. Deleting a target group ends the drains of its targets at once and refuses new requests. It closes what is open to them only when the group would close connections at termination: an Application Load Balancer always, and a Network Load Balancer with `deregistration_delay.connection_termination.enabled`. Deleting a TCP or TLS group without that attribute leaves its open connections running. With persistent storage a draining target stays draining across a restart, and a delay that ran out while Floci was stopped ends as it starts.
- Requests forwarded to a target carry `X-Amzn-Trace-Id`. A request without the header gets a new `Root` field, a request with a `Root` field gets a new `Self` field, and an existing `Self` field is updated. Other fields are kept. Above 7 KB of request headers the header is rewritten to a new `Root` field. Floci does not send these traces to X-Ray.

## Forwarding and network-security boundaries

An accepted NLB, listener, or target-group declaration confirms control-plane storage.
It does not establish that the declared transport is implemented. ELBv2 supports local
HTTP, HTTPS, and TCP listener sockets. NLB TLS listeners require addresses in a VPC or the
load balancer's frontends.

| Declared listener protocol | Local forwarding behavior | Target types and transport |
|---|---|---|
| `HTTP` | Parses and forwards HTTP requests; supports WebSocket upgrades. | `instance` resolves an EC2 private address; `ip` uses the registered address. The target-group protocol selects HTTP or HTTPS to the backend. `lambda` invokes the registered function with an ALB event. |
| `HTTPS` | Terminates TLS with an ACM or IAM certificate, then handles HTTP as above. Clients can also use [HTTP/2 and gRPC](#http2-and-grpc). | Same targets and backend protocol selection as HTTP. |
| `TCP` | Relays bytes bidirectionally without HTTP parsing or TLS termination (enabling TLS pass-through to the target). Requires a dedicated local port on Floci's address. | `instance` resolves an EC2 private address; `ip` uses the registered address. Selected round-robin per connection. |
| `TLS` | An NLB terminates TLS with its listener's ACM or IAM certificate at its [addresses in a VPC](#addresses-in-a-vpc) or, with security groups enforced, on its protected frontends. | Decrypted bytes go to `instance` or `ip` targets in a TCP target group. To a TLS target group the load balancer opens a TLS connection of its own and does not check the target's certificate. A Route 53 alias for the protected frontend returns its own address only after the listener is ready. |
| `UDP`, `TCP_UDP` | Stored declarations do not create UDP sockets or UDP forwarding. | Datagram targets are unsupported. |
| Gateway `GENEVE` | Portless control-plane metadata only. | No GENEVE packet forwarding. |

`alb` target-type declarations do not implement NLB-to-ALB chaining. Use the HTTP, HTTPS,
TCP or TLS rows for local routing. Do not use a successful registration alone as evidence of
UDP or NLB target-type compatibility. Unsupported transports are not consistently rejected by
the management API: clients can instead see failed TLS handshakes or timeouts on the listener
socket.

### HTTP/2 and gRPC

An HTTPS listener offers HTTP/2 and HTTP/1.1 with ALPN. The `routing.http2.enabled` load balancer attribute (default
`true`) turns HTTP/2 off when it is `false`. An HTTP listener speaks HTTP/1.x only, as on AWS: it answers a cleartext
HTTP/2 connection with 505 and does not upgrade to `h2c`.

Load balancers that share a port in Floci can also share an HTTP/2 connection. A request on one for a load balancer with
`routing.http2.enabled` set to `false` gets a 421, so that the client sends it over another connection. This includes
connections opened before the attribute changed.

An HTTP/2 request may carry `Host` beside `:authority`. The two may differ in the scheme's default port, such as
`example.com` and `example.com:443`, and the target then gets the `Host` header's spelling under the Host rules above.
A request whose two values name different hosts or ports is reset with `PROTOCOL_ERROR`.

The target group's `ProtocolVersion` picks the protocol its targets get. Each combination follows
[the AWS table](https://docs.aws.amazon.com/elasticloadbalancing/latest/application/load-balancer-target-groups.html#target-group-protocol-version),
and one it lists as an error gets a 464 response:

| Client request | `HTTP1` targets | `HTTP2` targets | `GRPC` targets |
|---|---|---|---|
| HTTP/1.1 | Forwarded | 464 | 464 |
| HTTP/2 | Forwarded as HTTP/1.1 | Forwarded | Forwarded when it is a `POST`, else 464 |
| gRPC | 464 | Forwarded | Forwarded |

- Targets of an `HTTP` target group get HTTP/2 without TLS, from the first byte (prior knowledge). Targets of an `HTTPS`
  target group must negotiate `h2` with ALPN.
- Unary, client streaming, server streaming and bidirectional streaming calls work. Response trailers, such as
  `grpc-status`, reach the client, and a call the client cancels is cancelled at the target.
- Rules, fixed responses and redirects work as for HTTP/1.1.
- An HTTP/2 client also gets the trailers of an HTTP/1.1 target's response. An HTTP/1.1 client gets none.
- When a target resets a stream before its response starts, the client gets a 502. After that, only the client's stream
  is reset. With the target group's `routing.http2.rst_stream_error_forwarding.enabled` attribute set to `true`, the
  client's stream is reset with the target's own code in both cases.
- An error the load balancer answers itself keeps its plain HTTP status and has no `grpc-status`. The AWS pages don't
  say what it is there.
- Not implemented: request trailers, and the end of a connection after 10,000 requests.
  `FLOCI_SERVICES_ELBV2_BACKEND_KEEP_ALIVE=false` applies to HTTP/1.1 targets only.

### Health checks

For non-Lambda targets, the checker probes `HealthCheckPort`, or the target's traffic
port when configured as `traffic-port`. With `HealthCheckProtocol=TCP` it opens a
connection and passes once the target accepts it; `HealthCheckPath` and the matcher are
not used. Otherwise it sends an HTTP or HTTPS GET to `HealthCheckPath`, and
`HealthCheckProtocol` selects TLS independently of the target's application protocol.
A target group with `ProtocolVersion` `HTTP2` gets that GET over HTTP/2. One with `GRPC` gets a
gRPC call with an empty message, and `Matcher.GrpcCode` is compared with the `grpc-status` it returns.
The response-code matcher (HTTP and HTTPS checks) and healthy/unhealthy thresholds
affect target health.
Lambda targets are not actively probed. In ELBv2 mock mode, sockets
and active monitoring are disabled. While a target group has a `healthy` target, the
proxy routes only to its `healthy` targets, so a newly registered target in `initial`
state gets no requests until its first health check passes. When no target is
`healthy`, the proxy fails open to every registered target, including `initial` ones
and those in a group with health checks disabled, so a successful request alone does
not prove that a health check passed.

### Lambda targets

A load balancer invokes the function a `lambda` target group holds synchronously, with an ALB event. With
[IAM enforcement](iam.md) on, the function's policy has to let `elasticloadbalancing.amazonaws.com` invoke it,
where a condition may name the target group in `aws:SourceArn` and its account in `aws:SourceAccount`, as
[AWS documents](https://docs.aws.amazon.com/elasticloadbalancing/latest/application/lambda-functions.html#prepare-lambda-function).
Without that `RegisterTargets` answers `AccessDenied` and registers nothing. It is asked again for every request, so
once the permission is taken away the function is no longer invoked: the client gets a 502, and the access log entry has
the [reason](https://docs.aws.amazon.com/elasticloadbalancing/latest/application/load-balancer-access-logs.html#error-reason-codes)
`LambdaAccessDenied`. In a stack, give the target group a `DependsOn` on the function's `AWS::Lambda::Permission`.

### Security groups and PrivateLink

Load-balancer security-group IDs are stored and returned by `CreateLoadBalancer`,
`DescribeLoadBalancers`, and `SetSecurityGroups`. A group that does not exist, or that is neither
of the load balancer's VPC nor
[associated with it](https://docs.aws.amazon.com/vpc/latest/userguide/security-group-assoc.html),
is refused with `InvalidConfigurationRequest`: `One or more security groups are invalid`. An ID
that no group can have is refused with `InvalidSecurityGroup`. Both fail a CloudFormation stack
too. The ELBv2 proxy and health checker do
not evaluate security-group ingress or egress rules, target security-group references,
network ACLs, or VPC/subnet routing to targets. An `internal` load balancer refuses
workloads in VPCs that don't reach its own ([who reaches a resource in a
VPC](ec2.md#who-reaches-a-resource-in-a-vpc)), but not this host or workloads in no VPC.
These declarations do not isolate reachable targets.
The ALB backend path above is the exception for application load balancers.

With `FLOCI_NETWORK_SECURITY_GROUP_ENFORCEMENT_ENABLED=true` and Docker-backed VPC networks, a
Network Load Balancer has a node in each of its subnets, with or without security groups. The health
checks of its `ip` and `instance` targets come from the nodes' private addresses. With VPC routing and
TLS on, the clients' connections come from there too, or from the clients' own addresses where the target group preserves
them. So a target's rule that admits the load balancer's subnets or one of its security groups admits them, as on AWS, and
with preserved addresses the first of the two is not enough. A load balancer without security groups has nodes without
any and filters nothing.

Without VPC routing or TLS, and for a target of another type, Floci dials the target from its own container
address. A target ingress rule that
references a security group of a network load balancer in the target's VPC then also accepts
Floci's address on the Docker network it shares with the target (the target's VPC network
where Floci joined it, otherwise Floci's main network), on that rule's protocol and ports.
On AWS the NLB's nodes are in that group. A target that admits neither the group nor a CIDR
containing that address still refuses the traffic, and its health check reports
`Target.Timeout`. With isolated VPC address spaces, Floci dials a protected NLB target of the
target group's VPC at its address on Floci's main network, because its private address lives
only inside its namespace. NLB traffic never reaches a protected endpoint of another VPC or
account, any protected endpoint from a target group without a VPC, or a host name registered
as an ip target, and never a protected target whose ingress does not admit the traffic's port
from that load balancer's own groups (or from Floci's address by CIDR), so a second NLB in the
VPC does not reach a target that admits only the first: the health check fails and the
connection is closed. This is decided by the
listener or load balancer the traffic is for, so a target group shared with an ALB keeps
these checks for the NLB's traffic. Application load balancer traffic gets none of this. Creating or deleting a network load balancer,
`SetSecurityGroups` and `SetSubnets` update the targets' rules.

Limits of the NLB rule:

- Every network load balancer shares Floci's address on a network. Such a rule therefore
  also admits other traffic Floci sends to that port from that address, from any account,
  including Floci's own HTTP integrations (SNS, EventBridge API destinations, API Gateway)
  and an ALB that has no managed VPC interfaces (native VPC networking off).
- With isolated address spaces, a rule that admits only the VPC CIDR still refuses the
  traffic.
- The NLB's own ingress and egress rules are not applied.
- Floci running outside a container admits nothing this way: it reaches containers from a
  Docker gateway that every host process shares.

`EnforceSecurityGroupInboundRulesOnPrivateLinkTraffic` is kept by `SetSecurityGroups` and
returned for a Network Load Balancer with security groups, `on` unless a request turned it
`off`. It does not filter traffic. PrivateLink endpoint declarations do not add a separate ELBv2 ingress path
or apply the AWS client-IP-based filtering contract. On AWS, security groups filter
both client and target traffic, and the PrivateLink setting controls inbound-rule
application; see [NLB security groups](https://docs.aws.amazon.com/elasticloadbalancing/latest/network/load-balancer-security-groups.html).

No allowed/denied traffic checks are claimed for these unimplemented controls.
Use host firewalls, Docker network isolation, and published-port restrictions to
control access to the emulator. Test AWS security-group and PrivateLink enforcement
against AWS when that behavior is part of the application contract.

### Capacity reservations

`ModifyCapacityReservation` sets the minimum capacity of a load balancer in Load Balancer Capacity Units (LCUs), and
with `ResetCapacityReservation` gives it up. Floci keeps the reservation and reports it as provisioned at once, spread
evenly over the load balancer's zones; it changes nothing about the traffic the load balancer can serve. The limits
are those of the user guides:

- An [Application Load Balancer](https://docs.aws.amazon.com/elasticloadbalancing/latest/application/capacity-unit-reservation.html)
  takes 100 to 15,000 LCUs.
- A [Network Load Balancer](https://docs.aws.amazon.com/elasticloadbalancing/latest/network/capacity-unit-reservation.html)
  takes 2,750 to 45,000 LCUs for each of its zones, and none while it has a `TLS` listener.
- A [Gateway Load Balancer](https://docs.aws.amazon.com/elasticloadbalancing/latest/gateway/capacity-unit-reservation.html)
  takes at least 2,750 LCUs for each of its zones.
- A reservation is lowered at most twice a day, in UTC. Giving it up does not count.

The quota of reserved LCUs per Region, which is 0 in a new AWS account, is not applied.

### IPAM pools

An internet-facing Application Load Balancer can name an EC2 [IPAM](ec2.md) pool of public IPv4 addresses, with
`IpamPools` in `CreateLoadBalancer` or later with `ModifyIpPools`. The pool has to be one the account can take public
IPv4 addresses of in that Region. A pool is refused for an internal load balancer, for another type and with
`dualstack-without-public-ipv4`. Floci keeps and returns the pool, but gives the load balancer no addresses of it.

### Deletion protection

While the attribute `deletion_protection.enabled` of a load balancer is `true`,
[it can't be deleted](https://docs.aws.amazon.com/elasticloadbalancing/latest/application/edit-load-balancer-attributes.html#deletion-protection).
`DeleteLoadBalancer` answers `OperationNotPermitted` and the load balancer keeps its listeners. The delete
of a stack that has it ends in `DELETE_FAILED`, as on AWS. Turn the attribute off with
`ModifyLoadBalancerAttributes` first; `false` is its default. EKS Auto Mode deletes a load balancer it
made for a Service or an Ingress all the same.

### Attributes by type

The API reference lists which attributes a
[load balancer](https://docs.aws.amazon.com/elasticloadbalancing/latest/APIReference/API_LoadBalancerAttribute.html),
a [target group](https://docs.aws.amazon.com/elasticloadbalancing/latest/APIReference/API_TargetGroupAttribute.html) and a
[listener](https://docs.aws.amazon.com/elasticloadbalancing/latest/APIReference/API_ListenerAttribute.html)
can have. Floci refuses these, with AWS's codes and messages, and a refused request changes nothing:

- an attribute of a Network Load Balancer on an Application Load Balancer and the other way round, also on
  their target groups, and a TCP attribute on an Application Load Balancer's listener;
- a value other than `true` or `false` for an attribute of a load balancer that is a switch, an
  `idle_timeout.timeout_seconds` of `0`, and `load_balancing.cross_zone.enabled` = `false` on an Application
  Load Balancer;
- on a target group, an unknown attribute, an unknown `stickiness.type` or
  `load_balancing.algorithm.type`, a `stickiness.type` of another protocol, a
  `deregistration_delay.timeout_seconds` that is not a whole number from 0 to 3600, and a
  `deregistration_delay.connection_termination.enabled` other than `true` or `false`;
- slow start together with `least_outstanding_requests`, and stickiness together with `weighted_random`.

Other values are stored as they are, and so is an attribute of another kind on a Gateway Load Balancer, its
target groups and the target group of a Lambda function.

### Dualstack load balancers

The subnets of a load balancer with the IP address type `dualstack` or `dualstack-without-public-ipv4`
[must have an associated IPv6 CIDR block](https://docs.aws.amazon.com/elasticloadbalancing/latest/application/load-balancer-ip-address-type.html).
`CreateLoadBalancer`, `SetIpAddressType` and `SetSubnets` refuse others with `ValidationError` and
change nothing: `You must specify subnets with an associated IPv6 CIDR block.` This is AWS's answer to
`SetIpAddressType`; Floci gives it for the other two as well. The subnets of the default VPC have no
IPv6 block. A load balancer that an earlier Floci version made `dualstack` on such subnets stays as it
is, and `SetSubnets` can keep those subnets, but adds none without a block.

A stack update that changes both `IpAddressType` and the subnets changes them together.

### Static addresses

The `SubnetMappings` of `CreateLoadBalancer` and `SetSubnets` can
[give a Network Load Balancer an address](https://docs.aws.amazon.com/elasticloadbalancing/latest/APIReference/API_SubnetMapping.html)
in each subnet: an Elastic IP (`AllocationId`) for an internet-facing one, a `PrivateIPv4Address` for
an internal one and an `IPv6Address` for a `dualstack` one. `DescribeLoadBalancers` and `SetSubnets`
return them in the `LoadBalancerAddresses` of the Availability Zone.

- An Elastic IP that does not exist is refused with `AllocationIdNotFound`, and one that something
  else has with `ResourceInUse`. An Application or an internal load balancer takes none
  (`InvalidConfigurationRequest`), and only an internal Network Load Balancer takes a private address.
  A private or IPv6 address that the subnet cannot give is refused with `InvalidConfigurationRequest`,
  and one in use with `ResourceInUse`; AWS does not document these two.
- While the load balancer has an Elastic IP, `DescribeAddresses` shows its `AssociationId`,
  `ReleaseAddress` fails with `InvalidIPAddress.InUse`, and no other resource can have it. It is free
  again once `SetSubnets` gives the subnet another address or leaves the subnet, or the load balancer
  is deleted.
- EC2 gives its private and IPv6 addresses to no network interface or other resource in the meantime
  either, and `DescribeSubnets` does not count them as available.
- A `SetSubnets` that names a subnet of the load balancer without an address leaves the one it has.
- The IPv6 address of a load balancer that is set to `ipv4` is not returned until it is `dualstack`
  again.
- With VPC networks and [security groups](#security-groups-and-privatelink) enforced, the node's network
  interface has the private and the IPv6 address. With [addresses in a VPC](#addresses-in-a-vpc) alone,
  the node serves at the private one. The Elastic IP is only recorded: the load balancer's name does not
  resolve to it, as [no host answers on one](ec2.md#elastic-ips).

`SourceNatIpv6Prefix` is not applied.

## CloudWatch metrics

Once a minute Floci publishes how many targets of each target group are healthy and unhealthy, for every load balancer
that uses the group:

| Namespace | Metrics | Dimensions | Unit |
|---|---|---|---|
| `AWS/ApplicationELB`, `AWS/NetworkELB`, `AWS/GatewayELB` | `HealthyHostCount`, `UnHealthyHostCount` | `LoadBalancer`, `TargetGroup` | `Count` |
| `AWS/ApplicationELB` | `ConsumedLCUs`, `ConsumedLBCapacityUnits` | `LoadBalancer` | `Count` |

- The dimensions are the final portions of the ARNs, such as `net/my-load-balancer/50dc6c495c0c9188` and
  `targetgroup/my-targets/73e2d6bc24d8a067`.
- As on AWS, a group without registered targets publishes nothing. Neither does one of Lambda functions or of load
  balancers. A target in the state `initial` counts for neither metric.
- In mock mode no target is checked, so nothing is published. `FLOCI_SERVICES_ELBV2_CLOUDWATCH_METRICS_ENABLED=false`
  switches the metrics off.
- The metrics by Availability Zone and those that count requests, connections and bytes (`RequestCount`,
  `ActiveConnectionCount`, `ProcessedBytes` and the like) are not published.

### Capacity units

Each Application Load Balancer publishes `ConsumedLCUs` and `ConsumedLBCapacityUnits` to the `AWS/ApplicationELB`
namespace once a minute, in its own account and Region, with the dimension `LoadBalancer` set to
`app/<name>/<id>`. The unit is `Count`, and a sample is the capacity units that minute consumed, so a `Sum` over a
60-second period is that value. A load balancer that served nothing reports `0` for the minute; a deleted load
balancer and a Network Load Balancer report nothing. Both metrics carry the same value.

The value is the largest of four measures, each divided by what one load balancer capacity unit covers on AWS: new
connections per second (25), active connections per minute (3,000), processed bytes as GB per hour (1) and rule
evaluations per second beyond the 10 free per request (1,000). Traffic is counted where a listener hands a request to
its rules, and its bytes once the response body has ended.

- AWS documents `ConsumedLCUs` but not `ConsumedLBCapacityUnits`; Floci reports the second with the first's value.
- Every processed byte is priced as an EC2 target's. AWS prices a Lambda target's at 0.4 of that.
- A WebSocket's bytes are not counted, because its response body does not end while it is open. Bytes are request and
  response body bytes, not headers, and a response that aborts before its body ends adds none.
- The load balancer's tags are not copied onto its metrics, and only `ConsumedLCUs` is republished by CloudWatch
  OTel enrichment.
- A connection is new the first time Floci sees it, and active in each minute it carries a request.

## Access Logs

An Application Load Balancer whose `access_logs.s3.enabled` attribute is `true`, with a bucket in
`access_logs.s3.bucket`, delivers its [access logs](https://docs.aws.amazon.com/elasticloadbalancing/latest/application/enable-access-logging.html)
to that bucket. The attributes can be set with `ModifyLoadBalancerAttributes` or a CloudFormation
template's `LoadBalancerAttributes`.

Turning them on without a bucket fails with `ValidationError` (`The key 'access_logs.s3.bucket' must
set in order to enable access logs`), and so does a prefix that starts with `AWSLogs` (`The value of
'access_logs.s3.prefix' cannot start with 'AWSLogs'`). A value other than `true` or `false` for
`access_logs.s3.enabled` fails with `ValidationError` as well.

When the attributes change, the load balancer writes `ELBAccessLogTestFile` to
`[prefix/]AWSLogs/[account-id]/` in the bucket, as AWS does. When that fails, the call fails with
`InvalidConfigurationRequest` (`Access Denied for bucket: [bucket]. Please check S3bucket permission`)
and the attributes stay as they were; a stack rolls back. The bucket must exist and must not use
SSE-KMS as its default encryption. With IAM enforcement on, its bucket policy must also let
`logdelivery.elasticloadbalancing.amazonaws.com`, or in a Region available before August 2022 that
Region's Elastic Load Balancing account, call `s3:PutObject` on the log keys. The policy may ask for the
canned ACL `bucket-owner-full-control` in `s3:x-amz-acl`. For a Network Load Balancer it may let
`delivery.logs.amazonaws.com` in, with the account in `aws:SourceAccount` and
`arn:aws:logs:[region]:[account-id]:*` in `aws:SourceArn`, as in
[its guide](https://docs.aws.amazon.com/elasticloadbalancing/latest/network/enable-access-logs.html). With
`FLOCI_SERVICES_ELBV2_ACCESS_LOGS_ENABLED=false` the attributes are stored without the test file
and nothing is delivered.

Entries are delivered every `FLOCI_SERVICES_ELBV2_ACCESS_LOGS_FLUSH_INTERVAL_SECONDS` (60 by default)
and when Floci shuts down. AWS publishes a file every 5 minutes. Each file is gzip-compressed and
holds the entries of one load balancer node for one 5-minute interval, under AWS's key layout:

```
[prefix/]AWSLogs/[account-id]/elasticloadbalancing/[region]/yyyy/mm/dd/
[account-id]_elasticloadbalancing_[region]_app.[name].[id]_[end-time]_[ip-address]_[random-string].log.gz
```

Each line follows the [access log entry format](https://docs.aws.amazon.com/elasticloadbalancing/latest/application/load-balancer-access-logs.html#access-log-entry-format),
so Athena tables and log parsers written for ALB access logs read it as they would AWS's. HTTPS
listeners record the TLS protocol, the cipher by its OpenSSL name, the SNI name and the certificate
presented. Lambda targets record the guide's `Lambda*` error reasons. A reset of the emulator drops the
entries still waiting for delivery.

Differences from AWS:

- The processing times measure Floci's own proxy, and the node address is the load balancer's
  [address in a VPC](#addresses-in-a-vpc) when it has one, else the address the request reached. A
  load balancer with addresses in several subnets logs every request under its first node's
  address, in that node's file. Its client field holds the same address as `X-Forwarded-For`, which
  is the relay's when Floci runs natively on a Docker Desktop host.
- A request Floci cannot parse as HTTP, or an HTTP/1.1 request whose client disconnects before the
  response, leaves no entry. AWS logs both, the second with status 460. An HTTP/2 request the client
  cancels before the response is logged with status 460.
- The `classification` and `classification_reason` fields and the HTTP/2 `RST_STREAM` error codes are
  always `-`.
- The bucket's Region is not checked.
- At most 100,000 entries of one load balancer wait for the next delivery: later ones are dropped,
  with a warning in Floci's log, until it runs.
- Floci does not deliver Network Load Balancer access logs, including for TLS listeners. Their attributes are checked and get the test file as an Application Load
  Balancer's do. Connection logs (`connection_logs.s3.*`) are stored but not delivered.

## ARN Format

```
arn:aws:elasticloadbalancing:{region}:{account-id}:loadbalancer/app/{name}/{hex16}
arn:aws:elasticloadbalancing:{region}:{account-id}:targetgroup/{name}/{hex16}
arn:aws:elasticloadbalancing:{region}:{account-id}:listener/app/{lb-name}/{lb-id}/{hex16}
arn:aws:elasticloadbalancing:{region}:{account-id}:listener-rule/app/{lb-name}/{lb-id}/{listener-id}/{hex16}
```

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

# Create a load balancer on two of the default VPC's subnets
aws elbv2 create-load-balancer \
  --name my-alb \
  --type application \
  --scheme internet-facing \
  --subnets subnet-8068005281bb3dc6a subnet-c8ba5d8ce63635cea

# Create a target group
aws elbv2 create-target-group \
  --name my-targets \
  --protocol HTTP \
  --port 80 \
  --vpc-id "$(aws ec2 describe-vpcs --filters Name=is-default,Values=true --query 'Vpcs[0].VpcId' --output text)" \
  --target-type instance

# Register targets
aws elbv2 register-targets \
  --target-group-arn arn:aws:elasticloadbalancing:us-east-1:000000000000:targetgroup/my-targets/abc123 \
  --targets Id=i-00000000001,Port=8080

# Create a listener with a default forward action
aws elbv2 create-listener \
  --load-balancer-arn arn:aws:elasticloadbalancing:us-east-1:000000000000:loadbalancer/app/my-alb/abc123 \
  --protocol HTTP \
  --port 80 \
  --default-actions Type=forward,TargetGroupArn=arn:aws:elasticloadbalancing:us-east-1:000000000000:targetgroup/my-targets/abc123

# Add a path-based routing rule
aws elbv2 create-rule \
  --listener-arn arn:aws:elasticloadbalancing:us-east-1:000000000000:listener/app/my-alb/abc123/def456 \
  --priority 10 \
  --conditions Field=path-pattern,Values='/api/*' \
  --actions Type=forward,TargetGroupArn=arn:aws:elasticloadbalancing:us-east-1:000000000000:targetgroup/my-targets/abc123

# Describe load balancers
aws elbv2 describe-load-balancers

# Describe target health
aws elbv2 describe-target-health \
  --target-group-arn arn:aws:elasticloadbalancing:us-east-1:000000000000:targetgroup/my-targets/abc123

# Tag a resource
aws elbv2 add-tags \
  --resource-arns arn:aws:elasticloadbalancing:us-east-1:000000000000:loadbalancer/app/my-alb/abc123 \
  --tags Key=env,Value=dev

# Clean up
aws elbv2 delete-listener \
  --listener-arn arn:aws:elasticloadbalancing:us-east-1:000000000000:listener/app/my-alb/abc123/def456
aws elbv2 delete-load-balancer \
  --load-balancer-arn arn:aws:elasticloadbalancing:us-east-1:000000000000:loadbalancer/app/my-alb/abc123
aws elbv2 delete-target-group \
  --target-group-arn arn:aws:elasticloadbalancing:us-east-1:000000000000:targetgroup/my-targets/abc123
```

## Configuration

| Environment variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_ELBV2_ENABLED` | `true` | Enable or disable the ELBv2 service |
| `FLOCI_SERVICES_ELBV2_CLOUDWATCH_METRICS_ENABLED` | `true` | Publish `HealthyHostCount` and `UnHealthyHostCount` of the target groups that a load balancer uses, and `ConsumedLCUs` and `ConsumedLBCapacityUnits` of Application Load Balancers, to CloudWatch once a minute. See [CloudWatch metrics](#cloudwatch-metrics). |
| `FLOCI_SERVICES_ELBV2_BACKEND_KEEP_ALIVE` | `true` | Reuse backend HTTP/1.x connections for ordinary HTTP forwarding. Set to `false` to open a fresh connection per request. |
| `FLOCI_SERVICES_ELBV2_BACKEND_KEEP_ALIVE_TIMEOUT_SECONDS` | `60` | Default timeout for unused backend HTTP connections in the pool, in seconds. Non-negative; `0` disables expiry. An HTTP/1.x target's `Keep-Alive: timeout=...` overrides this value. |
| `FLOCI_SERVICES_ELBV2_ADDRESSES_IN_VPC` | `false` | Give each Application and Network Load Balancer an address in each of its subnets, serving every listener, and resolve its DNS name to them. See [Addresses in a VPC](#addresses-in-a-vpc). |
| `FLOCI_SERVICES_ELBV2_PRIVATE_NAME_LABELS` | (unset) | Comma-separated labels that, in front of the DNS name of an Application or Network Load Balancer, name its private addresses, for example `private`. AWS has no such names. See [Private names](#private-names). |
| `FLOCI_SERVICES_ELBV2_ACCESS_LOGS_ENABLED` | `true` | Deliver the access logs of Application Load Balancers whose `access_logs.s3.*` attributes enable them. See [Access Logs](#access-logs). |
| `FLOCI_SERVICES_ELBV2_ACCESS_LOGS_FLUSH_INTERVAL_SECONDS` | `60` | How often waiting access log entries are delivered to their buckets |

### Backend connection reuse

Ordinary HTTP forwarding reuses backend HTTP/1.x connections by default. For local
targets that cannot reliably serve multiple requests on one connection, set
`FLOCI_SERVICES_ELBV2_BACKEND_KEEP_ALIVE=false` before starting Floci. This applies
to ordinary requests to HTTP and HTTPS targets of `HTTP1` target groups, independently
of client-to-listener keep-alive. Targets of `HTTP2` and `GRPC` groups always share
HTTP/2 connections, WebSocket upgrades keep their dedicated connection, and TCP
forwarding is unaffected.

To expire unused pooled connections sooner, set
`FLOCI_SERVICES_ELBV2_BACKEND_KEEP_ALIVE_TIMEOUT_SECONDS` below the target's idle
deadline. The default remains 60 seconds, matching the existing Vert.x client
default. This is the Vert.x keep-alive timeout, for
[HTTP/1.x](https://vertx.io/docs/4.5.35/apidocs/io/vertx/core/http/HttpClientOptions.html#setKeepAliveTimeout-int-) and
[HTTP/2](https://vertx.io/docs/4.5.35/apidocs/io/vertx/core/http/HttpClientOptions.html#setHttp2KeepAliveTimeout-int-) connections,
not a request timeout or a maximum connection age: it does not interrupt an active
response. Vert.x honors an HTTP/1.x target's advertised `Keep-Alive` timeout in preference to
this default. Choose consistent target settings, or disable reuse if a fresh
connection is required for every request. The pool's periodic cleanup can delay
physical closure of an unused connection. When reuse is off, this setting still expires
HTTP/2 connections. It is separate from the ALB `idle_timeout.timeout_seconds` attribute.

These are local transport controls, not AWS load-balancer attributes. Disabling
reuse is a mitigation, not evidence of an AWS compatibility defect. A target that
closes its connection while a request is outstanding can still produce a 502,
as described in [AWS's ALB troubleshooting guide](https://docs.aws.amazon.com/elasticloadbalancing/latest/application/load-balancer-troubleshooting.html#http-502-issues).
Floci does not retry forwarded requests when the target's outcome is uncertain,
including a POST whose body the target consumed before closing.

## Listener Ports

Listener sockets bind on the Floci host. Expose any listener ports you need in Docker Compose when Floci itself runs in a container, similar to RDS and ElastiCache proxy ports.

They listen no wider than Floci's own API. With `QUARKUS_HTTP_HOST` on a wildcard, as in the Docker images,
they listen on every address. Otherwise they listen on `127.0.0.1`, the API's host and the
`docker0` bridge address, where the containers Floci starts reach them, so another machine does not
reach a load balancer Floci runs on loopback. `FLOCI_SERVICES_ELBV2_LISTENER_BIND_ADDRESS` names one
address instead; outside loopback it needs `FLOCI_SECURITY_ALLOW_UNSAFE_NETWORK_EXPOSURE`.

The shared HTTP API endpoint also forwards requests whose Host names an existing load balancer
or a public Route 53 alias/CNAME chain to one. An explicit Host port selects that listener;
otherwise HTTP selects port 80 and HTTPS selects port 443. This supports an external TLS
front door forwarding to the HTTP listener. Only HTTP listeners participate in shared-endpoint
dispatch; HTTPS and TCP listeners retain their dedicated transports. An explicit port zero does
not select the default listener. The shared endpoint does not use the single-listener
fallback for unrelated hosts, so ordinary AWS API requests retain their existing handlers.
Configured API hostnames and emulator DNS suffixes also retain ordinary API handling when
a public alias uses the same name. Dedicated listener ports continue to resolve those aliases.
Of weighted aliases or CNAMEs that lead to different load balancers, the shared endpoint draws one for
each request in proportion to the weights, as a DNS lookup does. Dedicated listener ports refuse such a
name as a conflicting answer, because there one connection is looked up more than once.
After selecting a listener, target groups and load-balancer attributes are read in that
listener's owning account. Unsigned data requests therefore work for load balancers created
outside the emulator's default account.

### Two load balancers on the same port

In AWS each load balancer has its own DNS name and addresses, so two of them can both listen on
port 80 and never interact: the network picks the load balancer, and a `host-header` rule only picks
a rule inside one listener. Floci serves every load balancer from a single socket per port, so the
Host header has to carry both decisions. A template that puts a public and an internal load balancer
on port 80 is correct for AWS and stays accepted here, but the request has to name the one it wants.

A listener is chosen in this order:

1. The Host header equals a load balancer's own DNS name (`{name}-{id}.elb.localhost.floci.io`, or the
   AWS form; see [DNS names](#dns-names)).
2. A public Route 53 A/AAAA alias or CNAME chain resolves the Host to a load balancer on the port.
   A and AAAA aliases can coexist when they identify the same target. Alias target hosted-zone
   IDs, with or without `/hostedzone/`, must match that load balancer's canonical zone.
   Fully qualified targets and the `dualstack.` DNS prefix are supported.
   Broken chains, conflicting answers, delegated names, and aliases to a removed or different
   load balancer cannot fall back to another listener.
3. Exactly one listener on the port has a rule whose `host-header` condition matches the Host
   header. This uses the same matching as the rule evaluation that follows, so it is
   case-insensitive, ignores the port and final dot, and applies AWS's wildcards: `*` matches 0 or more
   characters and `?` matches exactly 1, which means `*.example.com` claims `test.example.com`
   but not `example.com`. A regular expression in `RegexValues` has to match the whole host name.
4. Exactly one listener has a certificate hostname matching the Host header.
5. Only one listener is on the port, in which case it answers any Host header.

If none of those resolve, and in particular when two load balancers declare the same hostname or
neither declares any, the request answers `502 No listener for host`. Floci logs a warning naming
both load balancers the first time a second one takes a port, because the targets behind them stay
healthy and nothing else reports the collision.

Public Route 53 records select their actual load balancer before its rules run. Rule evaluation
still sees the original Host and request path. For names without such records, distinct
`host-header` rules or distinct listener ports can disambiguate the shared local socket.

### Target health scheduling

ELBv2 probes independent targets concurrently, with up to 32 probes running and one
outstanding probe per target. Repeated target registration preserves probe cadence.
Changing the health interval reschedules monitoring, and late results from old
registrations or settings cannot change current health. Configured healthy and
unhealthy thresholds still apply to real HTTP results.

## Addresses in a VPC

With `FLOCI_SERVICES_ELBV2_ADDRESSES_IN_VPC=true`, each Application and Network Load Balancer gets
addresses of its own in its VPC, as on AWS, instead of sharing Floci's address:

- Elastic Load Balancing "creates a load balancer node in each zone that you specify", and a load
  balancer "has one IP address per enabled Availability Zone" (Elastic Load Balancing user guides).
  Floci serves a node in each of the load balancer's subnets, at an address EC2 leases from that
  subnet, or at the `PrivateIPv4Address` that a [subnet mapping](#static-addresses) gives it. The node
  stays at a leased address where the VPC's Docker network cannot give that one, as when it has
  another range than the VPC. A `SetSubnets` that leaves a subnet removes its node, and a node in a
  subnet the load balancer keeps stays at its address unless the request gives it another.
- A relay container at each address listens on every listener port of the load balancer and
  forwards each connection to a socket of that listener's own on Floci, at Floci's address on the
  Docker network the relay shares with it. The socket listens on a port Docker doesn't publish, so
  a `FLOCI_DOCKER_HOST_OVERRIDE` host doesn't lead to it; the override, or the host alias, is used
  only when Floci isn't on that network. The socket serves the
  listener alone, so two load balancers can both listen on 443, or any other port, a TCP listener
  needs no port of its own, and a listener on a port Floci holds itself (its own port, or 443 with
  TLS on) is served too. An HTTPS listener terminates TLS there with its own certificates, and a
  request needs no SNI server name or Host header to reach its load balancer.
- An NLB TLS listener with a default certificate terminates TLS at these addresses. Each listener
  selects a certificate from its own list using SNI and forwards the decrypted stream without
  parsing HTTP. A target in a TCP target group receives plain bytes. For a TLS target group, Floci
  opens a TLS connection to the target and, as "The load balancer does not validate these
  certificates" (Network Load Balancer user guide), accepts a self-signed or expired certificate.
  When that handshake fails, the client's connection closes and nothing is sent in plain text.
  A TCP listener still passes encrypted traffic through unchanged. HTTPS listeners offer HTTP/2 through ALPN
  unless the load balancer's `routing.http2.enabled` is `false`; Floci stores `AlpnPolicy` and does not use it
  to choose the protocol. On a shared TLS port, an HTTP/2 request gets `421 Misdirected Request` when its
  `:authority` resolves to another load balancer's listener than the connection's (aliases and certificate
  names included) and either the `:authority` is that load balancer's own DNS name, or the connection's server
  name is not a load balancer's own DNS name. A connection opened for one load balancer's own name keeps that
  listener for an alias of another load balancer, as on AWS, where the client addressed the balancer itself.
  An unknown name is served by the connection's listener. This is Floci's own rule: no AWS page describes it,
  and on AWS two load balancers never share an address.
- With `routing.http.x_amzn_tls_version_and_cipher_suite.enabled` set to `true`, an HTTPS listener sets
  `x-amzn-tls-version` (the negotiated protocol) and `x-amzn-tls-cipher-suite` (the OpenSSL name of the negotiated
  suite) on the request to the target. A client's own copies of these two headers are replaced, which is Floci's
  reading: the AWS page says only that the headers are added. A suite with no OpenSSL name in Floci's table sends no
  cipher header. Plain HTTP listeners set neither, and remove a client's own copies of both. `routing.http.x_amzn_tls_kx.enabled` is not supported: no
  `x-amzn-tls-kx` header is added.
- Floci's DNS server answers the load balancer's DNS name with the addresses of its nodes, and a
  node's own name, `<zone>.<name>` (the user guides' `az.name-id.elb.region.amazonaws.com`), with
  that node's address. A public hosted zone's Route 53 alias record that points at the load
  balancer resolves to them too, a Network Load Balancer's included, when the alias's name is
  outside Floci's own suffixes, or under an AWS suffix at a name no AWS endpoint has; any other
  alias under them gets Floci's answer, as [Route 53](route53.md#public-authoritative-dns)
  describes, and the nodes are reached through the load balancer's own DNS name. The answers live
  60 seconds, as "The DNS entry also specifies the time-to-live (TTL) of 60 seconds" (Elastic Load
  Balancing User Guide). The addresses are private IPv4 addresses whatever the `Scheme` and
  `IpAddressType`. A load balancer without listeners has
  its addresses all the same, and refuses connections at them.
- A restart of Floci serves each node again at the address it had. While a relay holds an address,
  `DeleteSubnet` and `DeleteVpc` refuse to remove its subnet and VPC. Deleting the load balancer
  removes its relays; one Docker does not confirm removed stays, holding its address, until Floci
  stops or restarts. A state reset removes the relays and closes the listeners' own sockets. A node whose subnet has no address to give is logged and left unserved until
  the next change to the load balancer, or a restart, serves it.
- Adding, deleting or moving a listener, or changing it between TCP, TLS, HTTP and HTTPS, replaces the
  load balancer's relays at the same addresses, which ends the connections open through them on its
  other listeners.
- A relay is on the VPC's network and on Floci's Docker network (`FLOCI_DOCKER_NETWORK`,
  else Floci's own), and reaches Floci there. It begins each connection with a PROXY protocol
  preface that names the client, so an Application Load Balancer's `X-Forwarded-For`, access logs and
  `source-ip` conditions see the address the client has in the VPC. A listener's own socket takes a
  connection only from the relays that forward to it: for each one Floci asks Docker which running
  container holds the peer's address, and closes it when that is any other container, so nothing
  else can name a client. Containers of other VPCs may be on Floci's Docker network too, so the socket
  also closes the connection of a client whose address is on that network, or that dialled the relay
  at another address than the node's in the VPC. It closes every connection while Docker tells no
  subnet for that network. Relays that an earlier version left are replaced when Floci starts.
- When Floci runs natively on a Docker Desktop host, every container and every process of the host
  reaches the socket from the same loopback address, so a relay can't be told from the others. There
  the relay sends no preface, and Floci sees the relay as the client. A container of another VPC that
  is on Floci's Docker network then still reaches the load balancer, at the relay's address there.
- A relay gets the routes of its subnet's route table, as an EC2 instance does (with
  `FLOCI_SERVICES_EC2_VPC_ROUTE_PROGRAMMING`, on by default), and again whenever a route or an
  association of its VPC changes, or a peering connection's or a transit gateway's router does. A
  client in a peered VPC, or in one behind a transit gateway, reaches the nodes: their replies go
  back through that router.

The addresses are on the VPC's Docker network, so the containers Floci runs in that VPC (EC2
instances, ECS tasks, Lambda functions, EKS pods) reach them, and so does a host whose container
addresses are routable, such as Linux. They resolve the name through Floci's DNS server. A client
that cannot reach the addresses, such as one on a Docker Desktop host, still uses the listener ports
on Floci's address, as described above.

The setting needs Docker-backed VPC networks (`FLOCI_SERVICES_EC2_VPC_NETWORKS_ENABLED`, on by
default) and does nothing in mock mode. The relays run EC2's socat image
(`FLOCI_SERVICES_EC2_SOCAT_IMAGE`). A Gateway Load Balancer gets no addresses, as its GENEVE
listeners carry no traffic. Outside the protected native ALB frontend mode, a load balancer's
security groups do not filter traffic to these relay addresses.

When protected native ALB frontends are enabled, Application Load Balancers use those existing
frontends instead of creating a second, unfiltered relay path. Base names, zone-specific names and
Route 53 aliases keep the original caller VPC when selecting their answers. Network Load Balancers
continue to use their node relays. Switching an ALB to the protected path revokes its dedicated relay
sockets and retires its previous node relays without deleting the configured listeners.

An internal Network Load Balancer has protected frontends too. For a client in the load balancer's own VPC, its name
and a Route 53 alias of it answer the private addresses of those frontends once every listener is ready there, and its
security groups, if it has any, decide who connects. Until then both answer no address there: while the load balancer is
`provisioning` or `failed`, while it has no TCP or TLS listener, and as long as it has a listener on port 1080, which
the frontends use themselves. For any other client its name still answers Floci's address, and an alias of it is
refused.

The name of one node of a load balancer with protected frontends, `<zone>.<name>`, answers the clients that get the nodes'
addresses from the load balancer's name with that node's address alone, or with none while it does not serve.

A client in a VPC whose network namespace has none of the VPC's routes, such as a `bridge` mode ECS task, cannot reach
those private addresses. A load balancer's own name answers it as it answers a client outside any VPC.

The sockets that receive node-relay connections bind Floci's address on the relay's control network,
or the inspected Docker bridge gateway when Floci runs natively on Linux. They do not bind every
host interface. A Desktop host uses loopback for its host-gateway proxy.

## Application Load Balancer zone policy

One Floci instance serves multiple regions. The ALB policy uses each request's
region, including CloudFormation provisioning, rather than the server's default region.
By default, ordinary ALB subnets require two distinct Availability Zones in every
region, including Osaka (`ap-northeast-3`). Empty subnet lists remain invalid.
Each selected subnet must belong to a different AZ, even when a single AZ is allowed.
This applies to CreateLoadBalancer and SetSubnets; NLB and GWLB rules are unchanged.
Local Zone and Outpost-specific placement is not implemented by this setting.

To override this rule globally, set
`FLOCI_SERVICES_ELBV2_ALB_ZONE_RULE=allow-single-zone`.
The default is `aws`. Individual regions can override the global setting in YAML:

```yaml
floci:
  services:
    elbv2:
      alb-zone-rule: allow-single-zone
      alb-zone-rule-by-region:
        us-east-1: aws
        ap-northeast-3: aws
```

Precedence is per-region setting, global setting, then AWS behavior.
A per-region `aws` entry restores AWS behavior even when the global rule is overridden.
These explicit overrides intentionally change local compatibility; they do not
change the AWS API shape or require a separate Floci process for each region.

CloudFormation rollback can restore a saved legacy ALB subnet list with repeated Availability Zones. This internal snapshot path still checks subnet existence, the zone minimum, and VPC membership; new API and stack-update requests continue to reject repeated zones.

### Account-specific single-zone ALBs

`floci.services.elbv2.single-zone-alb-accounts`
(`FLOCI_SERVICES_ELBV2_SINGLE_ZONE_ALB_ACCOUNTS`) retains the account allowlist for
local single-zone deployments. It accepts comma-separated 12-digit account IDs;
spaces and empty entries are ignored, and malformed IDs fail startup.

An explicit regional rule takes precedence, including `aws` to restore that
region's AWS default. Otherwise a listed account permits one zone, followed by
the global rule and AWS defaults. Unlisted accounts keep the global or regional
behavior. Both `CreateLoadBalancer` and `SetSubnets`, including CloudFormation,
apply the rule. An account grant permits one subnet but keeps the original
Application Load Balancer error when no subnet is named. Explicit global and
regional single-zone rules retain their one-subnet error. Network and Gateway
Load Balancers are unchanged.

Classic VPC frontend ownership is stored in `elb-classic-frontends.json` through the
ELB storage backend. An allocation intent precedes interface creation; internal
interface metadata allows recovery if the interface identity was not yet recorded.
Cleanup retains ownership until dependent resources and the interface are removed.
Memory mode does not retain this journal across process exit, and hybrid mode keeps
its configured asynchronous flush semantics. Keep the ELB and EC2 persistent data
together when restoring a deployment. Process-crash and packet recovery require
separate runtime qualification.

`RegexValues` of a rule's conditions use a linear-time regex engine for admission and matching.
Lookarounds, backreferences, atomic groups, possessive quantifiers, recursion, subroutines,
and Unicode character classes are rejected. Escaped or quoted literal text remains valid.
