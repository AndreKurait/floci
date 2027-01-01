# EC2

**Protocol:** EC2 Query (XML) — `POST http://localhost:4566/` with `Action=` parameter

A request acting on a network interface carries its `ec2:Vpc` and `ec2:Subnet` (as ARNs),
`ec2:AvailabilityZone` and `ec2:NetworkInterfaceID`, read from the interface Floci holds:
stored, held by an instance as its primary interface, or owned by a VPC endpoint, NAT
gateway or Instance Connect endpoint. Which keys a resource type takes, and the member of
its botocore shape each comes from, are generated from the Service Reference and botocore
(`resourceKeys` in `iam-request-resources.json`). In a `CreateTags` or `DeleteTags` batch
every interface is checked against its own keys and tags before any tag changes; another
interface's VPC or tags cannot authorize it. Authorization reads do not create default resources.

A request acting on an instance, volume, snapshot, VPC, subnet, security group, route table,
network ACL, internet gateway, DHCP options set, launch template, Capacity Reservation,
transit gateway or transit gateway route table carries the same generated keys, read from the
record Floci holds for it: `StopInstances` on an instance carries its `ec2:InstanceType`,
`ec2:InstanceMarketType`, `ec2:InstanceProfile` and `ec2:MetadataHttpTokens`,
`CreateSnapshot` on a volume its `ec2:VolumeSize` and `ec2:Encrypted`, and
`AuthorizeSecurityGroupIngress` on a group its `ec2:Vpc`. A key whose member Floci's record
does not hold (a volume's `ec2:AvailabilityZoneId`) stays absent. The read changes nothing
Floci holds. A transit gateway attachment is read from either side of it, a peering's from
either gateway's account and a VPC attachment from the shared gateway's owner too, and carries its
`ec2:transitGatewayAttachmentId`.

A request acting on a VPC peering connection carries its `ec2:AccepterVpc` and
`ec2:RequesterVpc` as the ARNs of the two VPCs it joins, each in its own Region and account,
so a cross-account or cross-Region peering can be scoped by either side.
`CreateVpcPeeringConnection` takes them for the connection from its request: `PeerVpcId`,
`PeerOwnerId` and `PeerRegion` for the accepter, `VpcId` for the requester, the caller's
account and the request's Region where the request leaves the peer's out. An accepter VPC
Floci holds is in the account holding it, as the connection records it, whatever
`PeerOwnerId` claims.

With IAM enforcement enabled, `CreateTags` and `DeleteTags` check every resource they name on
its own ARN, with its own tags and keys, before changing any batch member: a VPC on `vpc/<id>`,
a subnet on `subnet/<id>`, a key pair on `key-pair/<name>`. `CreateFlowLogs` checks each VPC,
subnet, network interface, transit gateway and attachment it names the same way. Only an ID of a
type Floci does not know is checked on `*`. `CreateFlowLogs` and `DeleteFlowLogs` read their IDs
from `ResourceId.N` and `FlowLogId.N` alone, as the EC2 API spells them. The generated request resource
table learns the `vpce-` prefix from the EC2 `CreateVpcEndpoint` API reference's response
examples, copied by `tools/aws/fetch_ec2_id_examples.py` and matched to botocore's output
shapes. This also covers endpoints retained under legacy unprefixed storage keys.

## Instance IAM authorization

With IAM enforcement enabled, modeled instance-list operations, including `StartInstances`, `StopInstances`, `TerminateInstances`, and `RebootInstances`, authorize each requested instance ARN before changing any instance state. `StartInstances` is also authorized on the license configurations each instance was launched under.
Policies can scope access to an exact instance ARN or use stored tags through `ec2:ResourceTag/<key>` and `aws:ResourceTag/<key>`.
Creation-time `CreateNetworkInterface` tags also populate the regional IAM tag index.
Later `CreateTags` and `DeleteTags` keep the ENI response and authorization tags in sync,
and deleting the interface removes its indexed tags.
A batch containing an unauthorized instance is denied in full, including when another instance in that batch is allowed.
These checks also apply in EC2 mock mode.
Target members and resource-tag condition keys come from generated AWS model and Service Reference data.
Every EC2 action carries `ec2:Region`, the Region the request is made in, as `aws:RequestedRegion` does, so a policy can restrict EC2 to a Region with either key, as the [EC2 User Guide's example](https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/ExamplePolicies_EC2.html#iam-example-region) does.
Malformed percent escapes in a form body are rejected with a client error before authorization uses any partially decoded parameters.
See the [AWS EC2 authorization reference](https://docs.aws.amazon.com/service-authorization/latest/reference/list_ec2.html) for supported resource types and condition keys.

## Elastic IP IAM authorization

With IAM enforcement enabled, `AssociateAddress` authorizes the requested allocation and
instance or network interface against their individual ARNs and stored ownership tags.
Every supplied target needs a grant, and an explicit deny on any target rejects the request
before association. `ReleaseAddress` also resolves the allocation named by `AllocationId`,
so policies can scope release to that allocation or its stored tags. `AllocateAddress` with an
`IpamPoolId` is checked on the pool too, by the ARN of the account that owns it.
`EnableAddressTransfer` and `DisableAddressTransfer` are checked on the allocation they name.
`AcceptAddressTransfer` is checked on the allocation that `Address` is offered with, in the ARN of
the account that accepts it, whose the address becomes.

## Launch and cleanup IAM

With IAM enforcement enabled, `RunInstances` checks the selected image, subnet,
security groups and key pair, plus the instance, volume and network-interface
resources it creates or uses. Request overrides replace inherited launch-template
values. `ec2:LaunchTemplate` contains the selected template ARN, including when
the request names the template instead of its ID.

The caller needs `iam:PassRole` for the instance profile actually used, including
a profile inherited from a numeric, default or latest template version.
The launch uses the same template snapshot that passed authorization, so a
concurrent change to the default or latest version cannot substitute another
profile after the permission check. Repeating an authorized numeric-template
request with the same client token returns the original instance.
Requested launch tags also require `ec2:CreateTags`; `ec2:CreateAction=RunInstances`
limits that permission to creation. So do the tags a launch template gives the
instance, its volumes or the network interface the launch makes, for `RunInstances`
and for each launch of a `CreateFleet`. A condition on `aws:RequestTag/<key>` of
`ec2:RunInstances` reads them too. `TerminateInstances` checks every instance
ARN with its own resource tags before changing any instance in the batch.
These checks support the [EC2 launch and lifecycle policy examples](https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/ExamplePolicies_EC2.html).
They do not add the other EC2 launch condition keys, such as volume encryption
or instance-type restrictions.

Network interface and VPC endpoint actions are checked on the resources the Service Authorization
Reference gives them, as named by the request: `CreateNetworkInterface` on
`network-interface/*`, the `SubnetId` and each `SecurityGroupId.N`; `DeleteNetworkInterface`,
`CreateNetworkInterfacePermission`, `AssignPrivateIpAddresses`, `UnassignPrivateIpAddresses`,
`AssignIpv6Addresses` and `UnassignIpv6Addresses` on the interface; `AttachNetworkInterface` on the instance and
the interface; `DetachNetworkInterface` on the instance and the interface its `AttachmentId` joins
(any instance and interface of the account when the attachment is unknown); `CreateVpcEndpoint` on
`vpc-endpoint/*`, the VPC, and each subnet, group and route table; `ModifyVpcEndpoint` on the
endpoint and each subnet, group and route table it adds or removes; `DeleteVpcEndpoints` on each
endpoint; and `CreateTags`/`DeleteTags` on a named interface or endpoint. A policy scoped to these
ARNs, such as an AWS managed service-linked role policy, then authorizes them as on AWS.
`DescribeNetworkInterfaces` and `DescribeNetworkInterfacePermissions` act on no resource type and
stay on `*`. Each resource checked by its own ARN carries that resource's stored tags as
`aws:ResourceTag/<key>`, so `AmazonOpenSearchServiceRolePolicy`'s `ModifyVpcEndpoint` and
`DeleteVpcEndpoints` statements reach the endpoints tagged `OpenSearchManaged=true` and no other; an
untagged resource carries no key.

## Placement groups

`CreatePlacementGroup`, `DescribePlacementGroups`, and `DeletePlacementGroup` support native EC2 Query clients.
Create accepts `cluster`, `spread` across racks (`SpreadLevel` is `rack` or left out), and `partition` with an
explicit `PartitionCount` from 1 to 7. `precision-time` and a spread across hosts are refused with
`UnsupportedOperation`, any other strategy or spread level with `InvalidParameterValue`. Each group has a stable name, generated ID, `available` state, and a
name-based ARN (`placement-group/<GroupName>`). Create-time placement-group tags preserve empty values.
`CreateTags`, `DeleteTags` and `DescribeTags` take the group's ID, and `DescribePlacementGroups` shows the tags
they leave. Deleting and recreating a name creates a new ID and discards the old tags.

Describe supports names or IDs separately, and the filters `group-name`, `group-id`, `group-arn`,
`strategy`, `state`, `spread-level`, `tag-key`, and `tag:<key>`. Filters combine with AND, values within
each filter with OR, and matching is case-sensitive. The shared EC2 matcher supports `*` wildcards.
Groups are scoped by account and signed Region, with partition-correct ARNs. Missing named or ID
selectors return `InvalidPlacementGroup.Unknown`; filters with no matches return an empty list.

With IAM enforcement enabled, Create and Delete authorize the exact name-based ARN; Describe requires
`Resource: "*"`. Create supports placement-group name, strategy, Region, request-tag and tag-key conditions.
Tagged creation also requires `ec2:CreateTags` on that same ARN with the `ec2:CreateAction` context.
`CreateTags` and `DeleteTags` are checked on the ARN of the group whose ID they name.
Delete resolves both resource-tag condition aliases from the stored group without writing storage.
It captures the group's generation, or its absence, for the request and checks it again under the
registry lock before deletion. A concurrent delete/recreate or creation after an absent authorization
lookup cannot delete the replacement, and a group whose tags changed since then stays, with
`ConcurrentTagAccess`. `DryRun` performs authorization and validation without changing groups.

The registry stores immutable records through the configured EC2 storage backend. Persistent and WAL
modes commit create/delete before publishing the new state; a failed commit keeps the previous state.
Hybrid mode retains its existing deferred-flush durability behavior.

`RunInstances` puts its instances into the group that `Placement.GroupName` or `Placement.GroupId` names, or else
into the group of its launch template:

- `DescribeInstances` gives the group's name and ID, and for a `partition` group the number of the partition: the one
  that `Placement.PartitionNumber` names, or else the partition with the fewest instances. The filters
  `placement-group-name` and `placement-partition-number` read them, and an instance reads its own under
  `placement/` in its metadata.
- The instances share the Docker host whatever the group's strategy is. The limit of seven running instances for each
  Availability Zone of a `spread` group is not checked.
- A `cluster` group takes no burstable (T), `mac1` or `m7i-flex` instance, as
  [AWS's rules](https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/placement-strategies.html) say. Instance types of
  previous generations are not refused. No group takes an instance on a Dedicated Host. A `spread` group and a
  `partition` group of more than two partitions take no Dedicated Instance.
- `ModifyInstancePlacement` moves a stopped instance into a group, to another partition or, with an empty
  `GroupName`, out of its group. A `cluster` group refuses the instance types it takes no launch of with
  `UnsupportedPlacementGroupStrategy`.
- `DeletePlacementGroup` answers `InvalidPlacementGroup.InUse` until every instance of the group is terminated.
- The launches of Auto Scaling groups and fleets do not put their instances into a group.

Groups are not shared between accounts, and there are no parent groups and no client-token idempotency. A request
that names a group by its name and its ID is refused. Unknown or empty filters are rejected. These local limits and the
refusal after a concurrent replacement do not establish AWS's error precedence, defaults, or concurrency behavior.

## Instance Execution Model

`RunInstances` launches a **real Docker container** for each instance. By default, the `minimal` guest runtime overrides the image's CMD with `tail -f /dev/null`. Catalog entries can instead select `systemd`, which starts `/sbin/init` with the mounts needed for a systemd-based cloud-image guest, or `image`, which preserves the image's own ENTRYPOINT and CMD.

Legacy privileged instances additionally require `FLOCI_SERVICES_EC2_ALLOW_PRIVILEGED_INSTANCES=true`. Security-group-enforced guests remain in their protected network namespace. The `systemd-v1` runtime retains its separate private-cgroup startup and declared capabilities. A legacy `systemd` image, or a catalog image that registers a kubelet directly, requires the explicit privileged-instance opt-in; otherwise launch is refused. A container's privilege is fixed when Docker creates it, including one retained from an older process.

Cloud images whose native systemd requires the named cgroup v1 hierarchy can
select `systemd-v1`. It starts the image's native init in a delegated service
hierarchy and supports native guest reboots. See the
[runtime requirements and qualification limits](../design/ec2-systemd-v1.md).

Systemd guests retain Floci's console/getty masks and runtime-specific cgroup setup.
Privileged guests share the Docker host kernel and can load its modules; use images and
user data trusted for that host. Security-group enforcement disables privileged mode.

| EC2 state | Docker operation |
|---|---|
| `pending → running` | Container created and started |
| `running → stopping → stopped` | `docker stop` (30 s timeout, then SIGKILL) |
| `stopped → pending → running` | `docker start` |
| `running → shutting-down → terminated` | `docker rm -f` |
| Reboot | `docker restart` |

A guest that shuts itself down (`shutdown -h now` or `poweroff` under the `systemd` guest runtime) exits its container. Floci then applies the instance's `InstanceInitiatedShutdownBehavior`, from `RunInstances`, its launch template or `ModifyInstanceAttribute`: `stop` (the default) moves it to `stopped`, and `terminate` to `terminated`, deleting its `DeleteOnTermination` volumes as `TerminateInstances` does. Either way `DescribeInstances` reports the state reason `Client.InstanceInitiatedShutdown`, until the instance is started again. An instance launched through CloudFormation, Auto Scaling or `CreateFleet` always stops, whatever shutdown behavior it was given. A reboot, or Floci stopping its containers when it shuts down, is not a guest shutdown. An instance whose container kept running across a Floci restart is watched again once it is next started.

A guest that reboots itself exits its container, too, with code 129: Linux ends the first process of a PID namespace as `SIGHUP` would when the guest calls `reboot`. Floci then starts the same container again, and the instance stays `running` with its addresses and volumes. A guest whose first process is no init can ask for the same by exiting with 129. As on AWS, the guest's role needs no permission for it.

Linux lets only a process with the capability `CAP_SYS_BOOT` call `reboot`. A guest of the `systemd-v1` runtime and a privileged one have it, any other gets it with `floci.services.ec2.cap-add: [SYS_BOOT]`; without it the call fails, and only the exit with 129 is left.

A guest that reboots again before it has run for 10 seconds, or that Docker can't start again, is started again after a pause of 1 second, which doubles each time. After five starts in a row Floci gives up and the instance stops, with the state reason of a guest shutdown. It never terminates for this, whatever its `InstanceInitiatedShutdownBehavior`, so its volumes stay. Until then the instance is `running`, and an Auto Scaling group keeps it.

Terminated instances normally remain queryable for 1 hour before being pruned.
Instances retained by a successful `RunInstances` client token remain available for replay until storage is reset.

Container-backed termination retains failed teardown work and retries with backoff,
capped at 30 seconds between attempts. A transient Docker removal error does not require
another `TerminateInstances` call. The instance remains `shutting-down` and retains its
ports, private-address reservation and cleanup identity until teardown completes.
Repeated termination requests share the pending operation.
Retries and synchronous shutdown resume the unfinished phases of that captured operation.
Successful lease releases and metadata cleanup are retained in process after a later phase fails.
Attached network interfaces stay `in-use` until the guest has stopped. As on AWS, an
interface with `DeleteOnTermination=true` is then `available`, without an attachment and
no longer listed with the instance, until completion deletes it. It protects its security
groups until then. A retained interface stays `in-use` until completion detaches it in its
owner's account, because another instance can take it as soon as it is free. It continues
to protect its security groups until it is deleted.
An ownership mismatch keeps teardown pending and leaves the unverified container
untouched. Recovery declines that instance without aborting other instances'
recovery or registering its cached metadata addresses.

On emulator shutdown, EC2's effective storage mode controls container retention.
Memory-only instances are stopped and removed synchronously, including containers
already stopped, because their tracking records disappear with the process.
Persistent, hybrid and WAL modes retain stopped containers for restart recovery.
The EC2-specific storage override takes precedence over the global mode.
Auto Scaling stops scheduling replacements before EC2 interrupts and drains its
launch workers. Container teardown then also reclaims pending memory-only
instances' metadata helpers, even if no workload container was recorded yet.

### Records from seed files

A run that keeps EC2's records in memory can read them from [seed files](../configuration/shared-core.md#memory-seed-files)
at its start (`FLOCI_STORAGE_MEMORY_LOAD_ON_START`). It doesn't write the files, so the next run that reads them finds
the same records. So this run deletes nothing that they name, whether it shuts down or is reset, the account is closed,
or a caller deletes the resource:

- An instance ends by stopping. Its container stays with the root disk, its network helper and its VPC network.
- The backing files of volumes and local disks, the data of snapshots and the images of captured AMIs stay.

What the run writes to such a disk or volume meanwhile is there for the next one too. To remove what the files name,
delete it in a run with persistent records.

## RunInstances request replay

`ClientToken` identifies a launch request within its account and region. Repeating a successful
request returns its original reservation and instance IDs with the instances' current state.
The replay does not launch containers again, consume another Capacity Reservation slot, reapply
interface tags, or resolve the launch template again. Requests without a token launch independently.
An explicitly supplied network interface must still exist: a deleted interface returns
`InvalidNetworkInterfaceID.NotFound` before exact replay or parameter mismatch.
`DryRun` retains its validation behavior and does not consume a token.

A subnet or explicit availability zone, supplied by name or ID, scopes the token to that zone.
Request placement overrides launch-template placement for both launch and replay.
A request without either
binds to its selected zone; an explicit request for that zone uses the same outcome and must
match the original parameters. Other zones are independent. Request matching retains original
parameter presence, including omitted versus explicit `Monitoring.Enabled=false` and
`DisableApiTermination=false`. Metadata options without a launch template use their effective
launch defaults. Transport signatures and timestamps do not form part of request identity.
Changed parameters return `IdempotentParameterMismatch`.

The journal and generated resource ownership use the EC2 storage backend. Persistent, hybrid,
and WAL modes persist allocation intent before resource publication and flush launch resources
before acknowledging a completed outcome. Interrupted attempts reclaim their owned resources
before retry; cleanup failures retain that ownership for retry or service startup recovery.
This includes a generated primary interface requested to survive normal instance termination.
Compensation preserves supplied interfaces and generated interfaces subsequently attached to another instance.
Startup logs failed recovery attempts and continues recovering other pending requests and zones.
Memory mode remains volatile. This is request replay, separate from Capacity Reservation
membership recovery. Tokens and protected instance tombstones currently have no automatic
expiry. CreateFleet does not pass its token to independent member launches; its own replay is described under
[EC2 Fleet](#ec2-fleet).

## Native peer dependencies

`FLOCI_EC2_NATIVE_PEER_DEPENDENCIES` declares deployment-owned TCP dependencies for
protected EC2 guests. It defaults to an empty JSON array. The deployment must
verify ownership of each destination and provision its TLS trust separately:

```json
[{"hostname":"api.peer.example","address":"172.18.0.2","port":443}]
```

Each entry requires an exact lowercase DNS hostname with at least two labels,
a canonical RFC1918 IPv4 address, and an integer TCP port from 1 through 65535.
Wildcards, duplicate hostnames, unknown fields, ambiguous addresses, and invalid
JSON fail startup. Different names may share the same destination and port.
This is immutable parent configuration, not an EC2 request or guest override.

The EC2 launch and retained-instance restore paths install the exact destination
and port through the existing security-group and VPC control-connection rules.
Other destinations and ports keep their ordinary policies. The route retains
the guest's existing public source identity; it does not add HTTP forwarding
headers or alter service authentication.

Only the current registered EC2 namespace carrying that dependency receives its
DNS answer, with a five-second TTL. The explicit deployment pin takes precedence
over stored public and private records, Resolver forwarding rules, and synthetic
public API routing for that exact hostname. Other callers, including Lambda
namespaces and unregistered guests, retain normal DNS resolution. Non-A queries
for an admitted peer return NODATA. Namespace retirement removes the DNS
authority; security-group reconciliation retains the declared dependency.

The existing `/_floci/info` response reports
`ec2_native_peer_dependencies` with `contract: 1`, the hostname `count`, and
`sha256`. The digest covers the parsed array sorted by hostname, with each
object's keys sorted and JSON encoded without whitespace. Admission tooling
must verify this response against its declaration; checking an environment
variable alone cannot establish that an older image supports the contract.

Changing or removing the declaration requires normal parent recreation and
guest admission. Persistent-state restoration applies the new declaration,
including withdrawing removed permissions. Memory storage remains volatile;
restarting a memory-mode parent does not preserve its control-plane state.

## Instance Resource Limits

By default, Docker containers launched for EC2 instances are bounded to the CPU and memory limits defined in the instance type catalog (`src/main/resources/ec2/instance-type-catalog.yaml`).

- **CPU limit**: Each vCPU corresponds to 1024 CPU units (Docker nanoCPUs = `vcpu * 1_000_000_000`). If the host machine has fewer physical cores than requested, Floci clamps execution to available host CPUs and warns (since Docker refuses a nanoCPUs value exceeding the host CPU count).
- **Memory limit**: Container memory is bounded to the exact MiB value specified for the instance type in the catalog. As on AWS, an instance cannot swap beyond it: a process that needs more is killed. Only an image with a [swap volume](#swap-volume) has swap space.
- **Types outside the full catalog**: Docker CPU and memory limits are not applied when the full catalog lacks a type. When opted in, Standard On-Demand admission requires a known default vCPU count, as described below.
- **Configuration knob**: To disable container resource limits (for example, running a large instance type on a developer machine with limited resources), set `floci.services.ec2.instance-resource-limits: false` (or environment variable `FLOCI_SERVICES_EC2_INSTANCE_RESOURCE_LIMITS=false`).

### What an instance sees of its own usage

In a container, the kernel's `/proc/stat`, `/proc/loadavg`, `/proc/meminfo`, `/proc/swaps` and `/proc/diskstats` are
those of the whole Docker host, so `top`, `free` or a monitoring agent on an instance would take what all containers use
for the instance's own. Docker therefore mounts files of the instance's own over these five, and a directory of its own
over `/sys/block`. One helper container for all instances, from the network helper image and without a network or any
capability, keeps them current from the cgroups of the instances' containers and from the devices of their volumes:

- `/proc/stat` has as many CPUs as the instance, with its user, system and idle time. Interrupts and context switches
  are 0. It is written ten times a second, as `/proc/diskstats` is, the others once.
- `/proc/loadavg` averages how many CPUs are in use. The kernel averages how many tasks run or wait, which no cgroup
  counts, so an instance's load does not exceed its number of CPUs.
- `/proc/meminfo` has the instance's memory limit and what it uses of it.
- `/proc/swaps` has no swap space, but that of an image with a [swap volume](#swap-volume).
- `/proc/diskstats` has the volumes that the instance has as block devices, with what the kernel counts on them. A
  volume has the name of its loop device there, as in the instance's `df`. The root volume's line counts nothing and has
  the name of the disk on which Docker keeps the containers: its files are the container's, and all containers share
  that disk.
- `/sys/block` has the same disks, for programs that look there, such as `lsblk` or Amazon Linux 2023's `iostat`. A
  volume's entry is the kernel's, the root volume's has only its counters. It is brought up to date once a second.

An instance without resource limits sees its own use of the Docker host's CPUs and memory. `nproc`, `/proc/cpuinfo`,
`/proc/uptime`, `/sys/class/block` and `sysinfo(2)` still show the Docker host. So do all files where the Docker host
does not run cgroup v2 alone, which Floci logs once. A file that `floci.services.ec2.read-only-binds` mounts over one of
these is kept. A guest VM has a kernel of its own and is left as it is.

The full catalog includes `r5.large` with 2 vCPUs, 16 GiB of memory, x86_64 processors,
EBS-only storage, and one network card supporting 3 interfaces and 10 IPv4 addresses per
interface, following the [AWS R5 specifications](https://docs.aws.amazon.com/ec2/latest/instancetypes/mo.html).
`DescribeInstanceTypes` and `DescribeInstanceTypeOfferings` use this same entry.

The catalog includes the memory-optimized Graviton2 families R6g and R6gd. The `large` sizes
have 2 vCPUs and 16 GiB of memory, the `xlarge` sizes 4 vCPUs and 32 GiB. R6g sizes use EBS
only. R6gd sizes have local NVMe SSDs: one of 118 GB for `r6gd.large`, one of 237 GB for
`r6gd.xlarge` and two of 1,900 GB for `r6gd.16xlarge`. Spot price history excludes
both Windows product descriptions for Graviton types. See the [AWS memory optimized specifications](https://docs.aws.amazon.com/ec2/latest/instancetypes/mo.html).

`DescribeInstanceTypes` accepts the `instance-type` filter with exact names
such as `r6gd.large` or wildcard patterns such as `r6gd.*`. If you also supply
explicit instance types, only those matching the filter are returned.

`current-generation` and `burstable-performance-supported` each accept
`true` or `false`. Use both to select, for example, current-generation types
that support burstable performance.

Use `network-info.ipv4-addresses-per-interface` to match the maximum number of
private IPv4 addresses per network interface. Use `network-info.encryption-in-transit-supported`
to match whether a type automatically encrypts traffic between instances. For example,
`i4i.large` matches a capacity of `10` and encryption support of `true`.

Use `network-info.maximum-network-cards` to select types by the number of physical
network cards. For example, `c8gn.48xlarge` reports two cards and `p4d.24xlarge`
reports four in `NetworkInfo.MaximumNetworkCards`.

Use `network-info.maximum-network-interfaces` to filter on the instance-wide
limit returned in `NetworkInfo.MaximumNetworkInterfaces`. For example,
`c8gn.48xlarge` supports 24 network interfaces across its two cards, 12 per card.

`DescribeInstanceTypes` accepts `vcpu-info.default-vcpus` and `memory-info.size-in-mib`
to select instance types by their default vCPU count and memory size in MiB.
For example, `r6gd.xlarge` matches a request for 4 vCPUs and 32768 MiB.

`processor-info.supported-architecture` matches any architecture an instance
type supports. For example, `t2.small` matches both `i386` and `x86_64`.

Use `supported-usage-class` to select types by the purchase options listed in
`SupportedUsageClasses`. For example, `t3.small` matches `spot` and `on-demand`.

`DescribeInstanceTypes` accepts `instance-storage-supported` to select types with
or without local disks and `instance-storage-info.total-size-in-gb` to select
types by total local disk capacity. EBS-only types omit `InstanceStorageInfo`.

Use `instance-storage-info.disk.count`, `instance-storage-info.disk.size-in-gb`,
and `instance-storage-info.disk.type` to filter by the count, individual size in
GB, and medium of the reported disks. For example, `m5d.4xlarge` has two
300 GB SSDs and matches a disk size of `300` and a total size of `600`.

The `instance-storage-info.nvme-support` filter matches the NVMe support
reported in `InstanceStorageInfo`. For example, `m5d.large` matches `required`.
EBS-only types have no instance store and do not match this filter.

The catalog also includes `i4i.large`: 2 vCPUs, 16 GiB of memory, Intel x86_64
processors, 468 GB of local NVMe SSD storage, and one network card supporting
3 interfaces and 10 IPv4 addresses per interface, following the
[AWS storage optimized specifications](https://docs.aws.amazon.com/ec2/latest/instancetypes/so.html).
Both describe APIs and the existing container resource limits use this entry.

The catalog also includes the M5 general purpose types `m5.xlarge`, `m5.2xlarge`, `m5.4xlarge`, `m5.8xlarge`, `m5.12xlarge`, `m5.16xlarge`, `m5.24xlarge`.
`DescribeInstanceTypes`, `DescribeInstanceTypeOfferings` and the container resource
limits use these entries. Their vCPU, memory, local storage, network-card and IPv4
values come from the
[AWS gp instance type specifications](https://docs.aws.amazon.com/ec2/latest/instancetypes/gp.html),
as checked on 2026-11-14. They were not captured from the API.

The catalog also includes the T3 and T3a burstable general purpose types `t3.large`, `t3.xlarge`, `t3.2xlarge`, `t3a.micro`, `t3a.small`, `t3a.medium`, `t3a.large`, `t3a.xlarge`, `t3a.2xlarge`.
`DescribeInstanceTypes`, `DescribeInstanceTypeOfferings` and the container resource
limits use these entries. Their vCPU, memory, local storage, network-card and IPv4
values come from the
[AWS gp instance type specifications](https://docs.aws.amazon.com/ec2/latest/instancetypes/gp.html),
as checked on 2026-11-14. They were not captured from the API.

The catalog also includes the C4, C5 and C6i compute optimized types `c5.large`, `c5.xlarge`, `c5.2xlarge`, `c5.4xlarge`, `c5.9xlarge`, `c5.12xlarge`, `c5.18xlarge`, `c5.24xlarge`, `c4.large`, `c6i.large`, `c6i.xlarge`, `c6i.2xlarge`, `c6i.4xlarge`.
`DescribeInstanceTypes`, `DescribeInstanceTypeOfferings` and the container resource
limits use these entries. Their vCPU, memory, local storage, network-card and IPv4
values come from the
[AWS co instance type specifications](https://docs.aws.amazon.com/ec2/latest/instancetypes/co.html),
as checked on 2026-11-14. They were not captured from the API.

The catalog also includes the M5d and M6i general purpose types `m5d.large`, `m5d.xlarge`, `m5d.2xlarge`, `m5d.4xlarge`, `m6i.large`, `m6i.xlarge`, `m6i.2xlarge`, `m6i.4xlarge`.
`DescribeInstanceTypes`, `DescribeInstanceTypeOfferings` and the container resource
limits use these entries. Their vCPU, memory, local storage, network-card and IPv4
values come from the
[AWS gp instance type specifications](https://docs.aws.amazon.com/ec2/latest/instancetypes/gp.html),
as checked on 2026-11-14. They were not captured from the API.

The catalog also includes the storage optimized, GPU and accelerated computing types `i3.large`, `i4i.metal`, `g4dn.2xlarge`, `p4d.24xlarge`.
`DescribeInstanceTypes`, `DescribeInstanceTypeOfferings` and the container resource
limits use these entries. Their vCPU, memory, local storage, network-card and IPv4
values come from the
[AWS so instance type specifications](https://docs.aws.amazon.com/ec2/latest/instancetypes/so.html),
as checked on 2026-11-14. The accelerated computing types follow the [AWS accelerated computing specifications](https://docs.aws.amazon.com/ec2/latest/instancetypes/ac.html). They were not captured from the API.

### Families with all their virtual sizes

These families have all their virtual sizes in the catalog, captured from AWS `DescribeInstanceTypes`
in `us-east-1` on 2026-12-24:

- memory optimized: `r3`, `r4`, `r5`, `r6g`, `r6gd`, `r6i`, `r7g`, `r7gd`, `r7i`, `r8g` and `r8gd`
- storage optimized: `i2`, `i3`, `i4g`, `i4i`, `i7i`, `i8g`, `i8ge` and `im4gn`
- general purpose: `m3`, `m4` and `m6i`
- compute optimized: `c4` and `c6i`

Of their bare metal sizes the catalog has `i4i.metal` alone. A type with local disks reports how many
it has, the size of each and whether they are NVMe disks. The AWS SDK regression fixture is
`src/test/resources/ec2/described-instance-types.csv`.

### Previous generation types

`CurrentGeneration`, which the `current-generation` filter reads, is what `DescribeInstanceTypes`
answered on 2026-12-24 for every type of the catalog. AWS called these of its families previous
generation: `c4`, `c5`, `c6g`, `c6gn`, `c6i`, `c7g`, `i2`, `i4g`, `m3`, `m4`, `m5`, `m6g`, `m6gd`, `m6i`, `m7g`, `m7gd`, `r3`, `r4`, `r5`, `r6g`, `r6gd`, `r6i`, `r7g` and `r7gd`.

AWS's [page of instance types](https://docs.aws.amazon.com/ec2/latest/instancetypes/instance-types.html)
says otherwise for some of them and lists M5, C5 and M7g, for example, as current generation. Floci
follows the API. The answer is in `tools/aws/sources/ec2-instance-types.json`, and
`tools/aws/regen_ec2_instance_types.py` brings the catalog to a newer one.

### Processor manufacturer metadata

`DescribeInstanceTypes` includes `ProcessorInfo.Manufacturer` for the bundled
instance types. For Graviton, T2, T3, M5, R5 and `t3a.nano`, the values were
captured from AWS in `us-east-1` on 2026-11-04: `AWS` for Graviton, `Intel` for
T2, T3, M5 and R5, and `AMD` for `t3a.nano`.

For these R6g and R6gd sizes, the catalog reports `AWS`. For `i4i.large`,
it reports `Intel`. Both values come from the instance specifications linked above.

The catalog stores these values explicitly; architecture alone
cannot distinguish Intel from AMD. See the AWS
[ProcessorInfo API](https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_ProcessorInfo.html).

### AMD and Intel instance-type metadata

The catalog includes virtual sizes of M7a, M8a, M7i, M8i, C7a and C7i,
including 24xlarge and 48xlarge. CPU, memory, x86_64 architecture, AMD/Intel
manufacturer and network metadata were captured from AWS `DescribeInstanceTypes`
in us-east-1 on 2026-11-17. The AWS SDK regression fixture is
`src/test/resources/ec2/x86-instance-types.csv`. Only sizes present in that
capture are included; for example, there is no `m7i.medium`.

These entries support architecture-compatible AMI selection and the existing
synthetic offerings. They do not establish vendor-specific hardware performance,
real AWS capacity or regional availability. The Docker host supplies actual CPU
execution; a catalog entry does not turn an ARM guest into an x86 guest.

### Graviton instance-type metadata

The full catalog includes the virtual sizes of `c6g`, `c6gn`, `c7g`, `c8g`,
`m6g`, `m7g` and `m8g`: medium, large, xlarge, 2xlarge, 4xlarge, 8xlarge,
12xlarge and 16xlarge, plus 24xlarge and 48xlarge for C8g/M8g.
`DescribeInstanceTypes` and the emulator's `DescribeInstanceTypeOfferings` use
these same entries. Catalog consumers also use their ARM64 architecture and
CPU/memory capacity for launch validation and container resource limits.

The virtual sizes of `c8gn`, medium through 48xlarge, come from AWS's
[compute optimized specifications](https://docs.aws.amazon.com/ec2/latest/instancetypes/co.html)
rather than that capture, with the interfaces of each network card from the
[ENA queues table](https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/ena-queues.html):
`c8gn.48xlarge` has two network cards of 12 network interfaces each. Their fixture is
`src/test/resources/ec2/c8gn-instance-types.csv`.

`RunInstances` refuses an AMI whose architecture the instance type cannot run, as
AWS does. An `x86_64` AMI on `m6g.large` answers `InvalidParameterValue` with
`The architecture 'arm64' of the specified instance type does not match the
architecture 'x86_64' of the specified AMI.`, so a Graviton type needs an `arm64` AMI.

The values were captured from AWS `DescribeInstanceTypes` in `us-east-1` on
2026-11-04, including each size's network-card/interface limits and each family's
encryption-in-transit flag. All these sizes are EBS-only. See the AWS
[compute-optimized specifications](https://docs.aws.amazon.com/ec2/latest/instancetypes/co.html)
and [general-purpose specifications](https://docs.aws.amazon.com/ec2/latest/instancetypes/gp.html).

This is a bounded metadata catalog, not a live regional-availability feed.
Offerings retain Floci's synthetic region/availability-zone behavior; a catalog
entry does not establish that AWS offers the type in every region or zone.

## GPU instance types

On AWS, `InstanceType` *is* the hardware: `g5.xlarge` provisions a machine that physically has one A10G. Floci has one host with whatever cards it has, so a GPU instance type is served by attaching a local device to the instance's container. That substitution is off by default, and the `RunInstances` request is unchanged either way.

How many GPUs each type carries is a property of AWS, so it ships with Floci in `src/main/resources/ec2/instance-type-gpus.yaml`: the NVIDIA GPU sizes of the `g2`, `g3`, `g3s`, `g4dn`, `g5`, `g6`, `g6e`, `gr6`, `p2`, `p3`, `p3dn`, `p4d`, `p4de`, `p5`, `p5e`, `p5en` and `p6-b200` families. This table changes no API response; `DescribeInstanceTypes` is unaffected. Configuration covers only the local decision of which of this machine's devices may be handed out, with the same settings as [SageMaker training](sagemaker.md#gpu-backed-training):

```yaml
floci:
  services:
    ec2:
      gpu:
        enabled: true
        mode: cdi            # cdi | device-ids | count
        devices:
          - nvidia.com/gpu=GPU-0e1f2a3b
```

| Setting | Meaning |
| --- | --- |
| `enabled` | Off by default. While off, every instance container is CPU-only, exactly as before, whatever its type. |
| `mode` | How the request reaches the daemon. `cdi` names [Container Device Interface](https://github.com/cncf-tags/container-device-interface) devices, `device-ids` uses daemon device ids, and `count` asks for a number and lets the daemon choose. |
| `devices` | The devices Floci may use, for `cdi` and `device-ids`, each one device, given to one instance at a time: a device listed twice counts once, and `all` or a CDI name ending `=all` is refused. Name every device the same way, all by index or all by GPU UUID: Floci cannot ask the host which index goes with which UUID, so a list that mixes them could name one card twice and is refused. For the same reason a list does not mix whole cards with slices of cards (`MIG-` UUIDs), and an index written two ways (`0` and `00`) is refused as one device listed twice. Unset allows none, so a shared machine does not hand over every GPU by default. Ignored by `count`. |

`mode` defaults to `cdi` because daemons differ: Podman resolves only CDI and will accept a count request while attaching no device ([containers/podman#22645](https://github.com/containers/podman/issues/22645)). Floci does not detect this: against Podman, `count` or `device-ids` can start an instance with no GPU. Choosing CDI means a misconfiguration fails the launch rather than quietly running on CPU. Use `count` or `device-ids` against Docker only.

With the feature on, `RunInstances` refuses the request before any instance exists, rather than launching an instance without the GPU it asked for, when:

- the instance type belongs to an accelerated family (`g*`, `gr*`, `p*`, `inf*`, `trn*`) but the table does not list it: `Unsupported`. AMD (`g4ad`), fractional GPU (`g6f`, `gr6f`) and Arm (`g5g`) types are among these, as are all Inferentia and Trainium types, which Floci has no device for; this matches SageMaker's `ml.inf*` and `ml.trn*`. The Arm types are left out because RunInstances can check an AMI's architecture only against the full instance type catalog, which does not list them.
- fewer devices are allowed than the instance type needs, `cdi` or `device-ids` is selected with no `devices` configured, or `devices` lists an all-devices selector or names its devices in more than one way: `InsufficientInstanceCapacity`
- in `cdi` or `device-ids` mode, too few of the allowed devices are free because other instances hold them (see below): `InsufficientInstanceCapacity`
- no Docker daemon is reachable: `InsufficientInstanceCapacity`. An ordinary instance still runs as metadata only in that case, but a GPU instance would run without its GPU. A daemon lost during the launch fails the GPU instance (it ends `terminated`) for the same reason.

In mock mode (`floci.services.ec2.mock`) no instance has a container, so the GPU settings are not consulted at all.

The device is part of the instance's container, so it stays with the instance through `StopInstances`, `StartInstances` and `RebootInstances`. Docker cannot change it afterwards, so with the feature on, `ModifyInstanceAttribute` refuses an `InstanceType` change that would change the instance's GPU count (a CPU type to a GPU type, a GPU type to a CPU type, or one GPU count to another) with `UnsupportedOperation`; launch a new instance of the type instead. A change between sizes with the same count, such as `g5.xlarge` to `g5.2xlarge`, is allowed, and keeps the container's CPU and memory limits as they were, as for any type change. Each instance of a launch with `MaxCount` above one is its own container with its own device request.

In `cdi` and `device-ids` modes each device goes to one instance at a time. A launch takes the first devices in `devices` that no other instance holds, in the order they are listed, so two one-GPU instances get different cards. The devices are the host's, so instances of every account and region draw on the same list, and the devices each instance holds are stored with it, so they stay held across a Floci restart.

When too few are free, `RunInstances` refuses the launch with `InsufficientInstanceCapacity` before any instance exists, saying how many the type needs, how many are free, and that other instances hold the rest; terminate one of them or add devices. A launch of several instances gives each its own devices. Free devices do not change how many instances a launch starts, which is the number a launch of any other type would start; when they run short of that number it launches fewer, never fewer than `MinCount`, as AWS does when capacity runs short.

An instance holds its devices from `RunInstances` until its container is gone, not just until it is `terminated`:

- A stopped instance keeps them, since its container keeps the request.
- They are still held while the instance is `shutting-down`, so a launch made straight after `TerminateInstances` can be refused until the instance reaches `terminated`.
- If Docker refuses to remove the container, or cannot be asked, the terminated instance keeps its devices. Each later GPU launch tries the removal again, and its record is kept past the hour after which terminated instances are removed, until the container is gone. A launch that fails frees its devices the same way.

A GPU instance stored with no devices recorded, because it was launched before Floci recorded them or in `count` mode, is asked of its container the first time a launch needs to know. The devices the container was created with are recorded on the instance, whether it is running or stopped. When the container cannot say, because it was given its GPUs by count or the daemon cannot be reached, Floci does not guess: any free device may be that instance's, so no device is given out while its container exists, and every launch that needs one is refused with `InsufficientInstanceCapacity`, naming the instance to terminate. The same goes for an instance recorded with a device `devices` no longer names, and for a `count` mode instance whose container could not be removed when it was terminated.

In `count` mode the daemon picks the devices, so Floci cannot know which an instance holds and reserves nothing: two instances can be given the same card there and contend for its memory.

The allowlist chooses what is requested, not what a guest can reach: with `FLOCI_SERVICES_EC2_ALLOW_PRIVILEGED_INSTANCES` on and security-group enforcement off, an instance container runs privileged, and a privileged container can open every device node on the host.

Any glibc-based AMI works, which is every catalog image but `ami-alpine`, because the NVIDIA container runtime injects the driver: `nvidia-smi` and the driver libraries appear in the guest alongside the device, whichever `mode` requested it. A workload that needs the CUDA toolkit itself can run on a CUDA image, mapped to an AMI id with an [image catalog overlay](#external-image-catalog):

```yaml
images:
  - imageId: ami-cuda
    dockerImage: docker.io/nvidia/cuda:12.8.1-base-ubuntu24.04
    name: cuda-12.8-ubuntu24.04
    description: CUDA base image for GPU instances
    architecture: x86_64
    creationDate: '2026-01-01T00:00:00.000Z'
```

Only the GPU is added. CPU and memory limits follow [Instance Resource Limits](#instance-resource-limits) as before, and apply only to types the full instance type catalog lists.

## Standard On-Demand admission

Quota admission is opt-in. Set `FLOCI_SERVICES_EC2_ENFORCE_VCPU_QUOTAS=true` to
check `RunInstances` and `StartInstances` against the applied Standard On-Demand
quota (`L-1216C47A`) for the caller's account and region. The flag defaults to
`false`, including mock mode. Disabled admission does not refuse a type merely
because its default vCPU count is absent from the snapshot.

`FLOCI_SERVICES_SERVICEQUOTAS_STANDARD_ON_DEMAND_VCPUS` supplies the applied value
(default `5`). Service Quotas reports this value independently of admission.
With admission enabled, a launch batch can return fewer than `MaxCount` when at
least `MinCount` fits, otherwise it returns `VcpuLimitExceeded`. A refused start
leaves stopped instances unchanged. Types in the Standard bucket require a
known default vCPU count; the separate CPU-only snapshot supplements the full
instance metadata catalog without inventing memory sizes or regional availability.

Only current `running` Standard On-Demand instances count. Pending, stopping,
stopped, shutting-down and terminated instances do not reserve capacity. Spot
and dedicated-host instances do not consume this bucket. RunInstances retains
direct or inherited launch-template Spot selection; explicit request market
options override the template. Requests for Spot through the other supported
launch APIs retain that provenance too.

These are checks of running usage at request admission, not a reservation ledger
or an eventual running ceiling. Accepted pending operations can complete after
other work consumes capacity, and changing a running instance's type is not
covered by the Run/Start checks. Admission does not change guest cleanup,
restart, user-data, public-address or CloudFormation lifecycle behavior.

## Memory of the machine

Every instance is a container on one machine. With more of them than it has memory for, the machine swaps, or the kernel
ends a process of its choice. `FLOCI_SERVICES_EC2_HOST_MEMORY_RESERVE_MB` is what the instances leave free, in MiB. A
request that would leave less is refused with `InsufficientInstanceCapacity`, which is what EC2 answers when it has no
host: "if you launch a new instance, restart a stopped instance, create a new Capacity Reservation, or modify an existing
Capacity Reservation" ([error codes](https://docs.aws.amazon.com/AWSEC2/latest/APIReference/errors-overview.html)). An
Auto Scaling group records it as a failed activity and tries again. The default, `0`, refuses none.

- The free memory is `MemAvailable` in `/proc/meminfo`, that of the machine Floci runs on. With a Docker daemon on another
  machine, leave the setting off.
- An instance counts with the memory of its type, or with `FLOCI_SERVICES_EC2_INSTANCE_MEMORY_MB` if that is set, for
  example to what your workload really takes.
- What was granted a moment ago still has to be taken. So a place in a Capacity Reservation counts in full until a launch
  has used it, for two minutes at most, and an instance with a share that falls to nothing within 45 seconds of its launch.
  A launch that fits a reservation of its account uses one of its places, also when it does not name it.
- A batch gets as many instances as fit, if they are at least `MinCount`. An instance that a reservation has a place for
  is not refused.

Should the memory run out all the same, the kernel ends the process that it finds largest, which can be Floci or your own
session. With `FLOCI_SERVICES_EC2_INSTANCE_OOM_SCORE_ADJ`, for example `500`, it takes a process of an instance first, and
the instance's own health checks or its Auto Scaling group see to the rest.

## AMI to Docker Image Mapping

Floci resolves AMI IDs to Docker images from the EC2 image catalog at
`src/main/resources/ec2/image-catalog.yaml`. The same catalog stores the
fallback Docker image, per-AMI Docker image mappings, and `DescribeImages`
metadata.

| AMI ID | Aliases | Docker image |
|---|---|---|
| `ami-0abcdef1234567890` | `ami-amazonlinux2` | `public.ecr.aws/amazonlinux/amazonlinux:2` |
| `ami-0abcdef1234567891` | `ami-amazonlinux2023` | `public.ecr.aws/amazonlinux/amazonlinux:2023` |
| `ami-0abcdef1234567894` | `ami-amazonlinux2023-arm64` | `public.ecr.aws/amazonlinux/amazonlinux:2023` |
| `ami-0abcdef1234567892` | `ami-ubuntu2004` | `public.ecr.aws/docker/library/ubuntu:20.04` |
| `ami-ubuntu2204` | | `public.ecr.aws/docker/library/ubuntu:22.04` |
| `ami-ubuntu2404-arm64` | `ami-ubuntu2404` | `public.ecr.aws/docker/library/ubuntu:24.04` |
| `ami-ubuntu2404-amd64` | | `public.ecr.aws/docker/library/ubuntu:24.04` |
| `ami-ubuntu2604-arm64` | | `public.ecr.aws/docker/library/ubuntu:26.04` |
| `ami-ubuntu2604-amd64` | | `public.ecr.aws/docker/library/ubuntu:26.04` |
| `ami-ubuntu2404-cloud-arm64` | `ami-ubuntu2404-cloud` | `floci/ami-ubuntu:24.04-arm64` |
| `ami-debian12` | | `public.ecr.aws/docker/library/debian:12` |
| `ami-alpine` | | `public.ecr.aws/docker/library/alpine:latest` |
| `ami-0abcdef1234567893` | | `public.ecr.aws/amazonlinux/amazonlinux:2023` |
| `ami-opensuse-leap160` | | `registry.opensuse.org/opensuse/leap:16.0` |
| `ami-sles15sp4-byos` | | `registry.suse.com/bci/bci-base:15.4` |
| `ami-sles15sp5-byos` | | `registry.suse.com/bci/bci-base:15.5` |
| `ami-sles15sp6-byos` | | `registry.suse.com/bci/bci-base:15.6` |
| `ami-sles15sp7-byos` | | `registry.suse.com/bci/bci-base:15.7` |
| `ami-sles12sp5-byos` | | `registry.suse.com/bci/bci-base:15.7` |
| `ami-sles-sap15sp5` | | `registry.suse.com/bci/bci-base:15.5` |
| `ami-smlm-server51-x86-64` | | `registry.suse.com/bci/bci-base:15.7` |
| `ami-smlm-server51-arm64` | | `registry.suse.com/bci/bci-base:15.7` |
| `ami-smlm-proxy51-x86-64` | | `registry.suse.com/bci/bci-base:15.7` |
| `ami-smlm-proxy51-arm64` | | `registry.suse.com/bci/bci-base:15.7` |
| `ami-sles12sp5` | | `registry.suse.com/bci/bci-base:15.7` |
| `ami-sles15sp5` | | `registry.suse.com/bci/bci-base:15.5` |
| `ami-sles15sp6` | | `registry.suse.com/bci/bci-base:15.6` |
| `ami-sles15sp7` | | `registry.suse.com/bci/bci-base:15.7` |
| `ami-sles160` | | `registry.suse.com/bci/bci-base:16.0` |
| `ami-rocky9` | | `quay.io/rockylinux/rockylinux:9.6` |
| `ami-rocky10` | | `quay.io/rockylinux/rockylinux:10.0` |
| `ami-rhel8` | | `registry.access.redhat.com/ubi8/ubi:8.10` |
| `ami-rhel9` | | `registry.access.redhat.com/ubi9/ubi:9.5` |

Any unrecognized AMI ID (including real AWS AMI IDs like `ami-0abc12345678`) falls back to the catalog `defaultDockerImage` (`public.ecr.aws/amazonlinux/amazonlinux:2023` by default).

The table shows each image by tag. In the bundled catalog every entry also carries the digest of that tag's
multi-arch index (`<image>:<tag>@sha256:...`), so a tag a publisher moves later does not change what an instance starts
from. Floci reuses a local image only when its digest matches, whichever repository name the image was pulled under, and
on a host that cannot reach a registry it uses the local image of the tag, with a warning. The exception is
`floci/ami-ubuntu:24.04-arm64`, the image the AMI tool produces, which has no published digest. An image an external or
overlay catalog names is used as written.

The Ubuntu entries belong to Canonical's account, `099720109477`, with the `amazon` image owner alias AWS gives
verified publishers, so `DescribeImages` finds them with `Owners=099720109477` or `Owners=amazon`, as the Amazon Linux
entries are found with `Owners=amazon`. The SUSE and Red Hat entries carry the `amazon` alias too, and the SUSE
Marketplace listings `aws-marketplace`. An entry that names its owner account but no alias, as the Rocky Linux
entries do, has none, so `Owners=amazon` leaves it out.

### Images with their own startup command

Set `guestRuntime: image` on an AMI entry in an external catalog selected with
`FLOCI_SERVICES_EC2_IMAGE_CATALOG_PATH` to run the Docker image's declared
ENTRYPOINT and CMD without either override:

```yaml
defaultDockerImage: example/base:1
images:
  - imageId: ami-local-worker
    dockerImage: example/worker:1
    name: local-worker
    description: Worker with its own startup command
    architecture: arm64
    creationDate: '2026-10-08T00:00:00.000Z'
    guestRuntime: image
```

The image must provide a working startup command. This mode does not add the
systemd mounts, install an init system, or establish application readiness.
The normal EC2 networking, resource limits, metadata, SSH and UserData behavior
still applies. Omitted `guestRuntime` and unknown AMI IDs retain the `minimal`
runtime; selecting `image` on one entry does not change other entries.

Such an instance is `running`, and `InService` in its Auto Scaling group, before its
startup command runs. If Docker cannot start it, the instance ends `terminated` with
the reason `Server.InternalError`, and a CloudFormation stack that creates it fails.
A legacy privileged instance runs its command first.

### Guest startup files

Deployment configuration can supply read-only files or directories before the
guest's first process starts:

```yaml
floci:
  services:
    ec2:
      read-only-binds:
        - source: /srv/guest-inputs/ca.pem
          target: /etc/guest-ca.pem
```

The equivalent environment variables are
`FLOCI_SERVICES_EC2_READ_ONLY_BINDS_0__SOURCE` and
`FLOCI_SERVICES_EC2_READ_ONLY_BINDS_0__TARGET`; increment the index for more mounts.
Both paths must be normalized absolute Linux paths, including when the Floci
process runs on Windows. Sources must already exist on the Docker daemon host.
Docker refuses a missing source without creating it.
Duplicate targets and replacing the guest root are rejected before guest
resources are allocated. For systemd images, `/run`, `/run/lock`, and
`/sys/fs/cgroup` are reserved for the runtime and cannot be bind targets.
The `systemd-v1` runtime also reserves `/sys/hypervisor`, `/run/floci-init-ready`,
`/run/floci-init-binary-ready`, and `/run/floci-time-ready`. These readiness files belong to native guest startup.

These mounts apply to EC2 guest containers in every runtime mode. Helpers retain
their own configuration. Image ENTRYPOINT/CMD, process limits, metadata and
credential selection keep their existing behavior. A stop/start retains the
container's mounts. Mount configuration is a deployment input, not an EC2 API
extension.

When a mount replaces `/etc/resolv.conf` or `/etc`, the default injected
`AWS_ENDPOINT_URL` uses the Docker-reachable host address. It does not depend on
Floci's embedded DNS names being available through the guest's custom resolver.
Floci uses its selected workload-network address when available, avoiding an
egress address returned by a multi-homed Docker hostname. Otherwise it resolves
the configured Docker host before passing that address to the guest; an
unresolvable override fails the launch. Docker's
`host.docker.internal` hosts-file alias remains usable without DNS.
Other mounts retain the usual endpoint selection.

### Guest privileges

EC2 guest containers use Docker privileged mode by default. Deployments whose
images do not require it can disable that mode and drop additional Linux
capabilities:

```yaml
floci:
  services:
    ec2:
      privileged: false
      cap-drop: [NET_ADMIN, NET_RAW]
```

The equivalent environment variables are `FLOCI_SERVICES_EC2_PRIVILEGED=false`
and `FLOCI_SERVICES_EC2_CAP_DROP=NET_ADMIN,NET_RAW`. Capability names are
case-insensitive, accept an optional `CAP_` prefix, and support `ALL`.
Use `privileged: false` for capability restrictions to take effect.

These settings apply to guest containers in every runtime mode. The network
and volume helpers retain their own privileges. Security-group enforcement
always disables guest privileged mode and drops `NET_ADMIN` and `NET_RAW`;
configuration can add restrictions but cannot remove those mandatory ones.

An unprivileged guest gets Docker's default capability set. An image whose own
startup grants a file capability outside that set (for example
`setcap cap_syslog+ep` on an agent binary, which a root user on an EC2 instance
can do) cannot exec that file as another user. Add the capabilities such an
image needs:

```yaml
floci:
  services:
    ec2:
      privileged: false
      cap-add: [SYSLOG]
```

The equivalent environment variable is `FLOCI_SERVICES_EC2_CAP_ADD=SYSLOG`, with
the same name rules. A capability listed in both `cap-add` and `cap-drop`
refuses launch. Security-group enforcement still removes `NET_ADMIN` and
`NET_RAW` from the added set.

Choose settings the guest image can run with. Disabling privileged mode does
not grant the permissions needed by systemd or physical block-device mounts.
Floci does not escalate privileges to make those operations succeed.
Stop/start retains the existing container's settings; changed settings apply
to newly launched instances.

### Binding registered AMIs to local images

An external catalog entry can declare `registrationNames`, an optional list of
exact `RegisterImage` names:

```yaml
    guestRuntime: image
    registrationNames:
      - local-worker-release
```

Registering `Name=local-worker-release` then binds the generated AMI ID to that
catalog entry. RunInstances uses its Docker image, guest runtime and Docker
platform. An omitted architecture inherits the catalog architecture; an
explicit mismatch returns `InvalidParameterValue` before registration.
Duplicate or blank registration names make the catalog invalid. Names are
case-sensitive, with no wildcard or prefix matching.

CopyImage retains this binding across regions through its source ancestry.
CreateImage and CopyImage use their explicit source, even when the output name
matches another registration binding. Names without a declared binding retain
the existing metadata registration and default-image fallback behavior.
The mapping does not import snapshot bytes or prove that a guest boots.
New container-backed instances retain the runtime ancestor admitted at launch.
Creating an image from a guest launched from a shared catalog-bound AMI keeps
the instance's architecture, root device and runtime even after sharing is
revoked or Floci restarts. Instances saved without this binding retain the legacy
source-image lookup. This does not enable sharing captured Docker layers.

`CopyImage` accepts a name already used by another AMI, including another copy
of the same source or a different architecture. Each copy receives its own AMI
and snapshot IDs. `RegisterImage` and `CreateImage` still reject a name already
held by an available AMI.

### Image creation provenance

`DescribeImages` reports `SourceImageId` and `SourceImageRegion` for images
created with `CreateImage` or `CopyImage`. These identify the immediate source:
copying a copy reports that copy's ID and region, not its original ancestor.
`CreateImage` also reports `SourceInstanceId`; `CopyImage` does not inherit it.

Catalog and `RegisterImage` results omit these fields, including registrations
bound to a local catalog entry. Older persisted images without recorded creation
provenance also omit them. Runtime ancestry and captured Docker images are stored
separately and retain their existing launch behavior. This does not add
`CreateRestoreImageTask` support.

### Volume snapshot metadata

`CreateSnapshot` records a snapshot of an existing volume's metadata in the
caller's account and region. The volume must be `available`, `in-use` or still
`creating` from a snapshot.
The response includes its volume ID, size, encryption flag, owner, creation
time, description and requested snapshot tags. Source volume tags are not
inherited. In metadata mode the snapshot is completed at once and holds no data;
with volume block devices it holds the volume's ([Snapshot data](#snapshot-data)).

`DescribeSnapshots` returns the stored metadata and supports `tag:<key>` and
`tag-key` filters alongside its existing ID, owner and metadata filters.
Deleting the source volume leaves its snapshots intact. Registering an AMI
with an existing snapshot retains that snapshot's original metadata.
Configured persistent storage retains snapshots across restarts.

`DryRun=true` validates the source without storing a snapshot. Only regional
placement is supported; Local Zone and Outpost placement are refused.
`DeleteSnapshot` removes caller-owned regional metadata while preserving its
source volume. A registered AMI's root snapshot cannot be deleted until every
referencing AMI is deregistered. Dry-run and invalid requests preserve the
snapshot.

### Public addresses in metadata mode

With `FLOCI_SERVICES_EC2_MOCK=true`, a running instance receives a synthetic public
IPv4 address when its launch settings request one. Explicit true or false takes
precedence over the subnet default. Direct launches and Auto Scaling use the
selected launch-template version's primary-interface setting.

Repeated reads retain the address; stopping releases an automatic address and
starting assigns a new one without changing the private address. These are API
identities, not host routes or published ports. An external executor must supply
networking. The public DNS name has AWS's form (see [Public IPv4 addresses](#public-ipv4-addresses));
Elastic IP lifecycle parity is not qualified by these checks.

### EBS launch mappings

`RunInstances` inherits the AMI's EBS mappings. Launch-template settings override
those mappings by device name, and explicit request fields override the template.
Auto Scaling launch templates and launch configurations use the same EC2 volume
allocation path. Volume size, type, snapshot, IOPS, gp3 throughput and
`DeleteOnTermination` are retained; `DescribeInstances` reports every attached
launch volume. Termination deletes volumes whose attachment requests deletion
and detaches retained volumes.

The complete mapping is validated before allocating launch resources. Duplicate
devices, conflicting `NoDevice`/EBS settings, missing root devices, unavailable
snapshots, and volumes smaller than their snapshots are refused. `NoDevice`
suppresses an inherited non-root device. Instance-store mappings are unsupported
and fail explicitly. A launch checks the KMS keys of its encrypted volumes, as
[EBS volumes encrypted with a KMS key](#kms-keys) describes; Floci does not
encrypt the stored bytes.

A shared AMI's launch permission permits snapshot IDs already present in that
AMI's unencrypted backing mappings in this launch path only, including when an
override places the same backing snapshot on another device. It does not grant direct `CreateVolume` or `CopyImage`
access to those snapshots. A data volume made from one that holds data gets it
([Snapshot data](#snapshot-data)). Container-backed launches can use a shared catalog-bound
AMI directly. Runtime ancestry is resolved in the source owner's account, while
instances and launch volumes belong to the caller. Launching does not create an
AMI alias or grant direct access to the source snapshots.
Asynchronous container launch retains the instance owner's account and launch
region for metadata helpers, Docker ownership labels, and launch callbacks.
The executor thread's prior request scope is restored after each launch.

### Account permissions and shared AMI copies

An owner can read and modify an AMI's `launchPermission` and a snapshot's
`createVolumePermission`. Mutations support nested `Add.N.UserId` or
`Remove.N.UserId` entries containing 12-digit account IDs. `Attribute` may
be omitted on mutations, or must match the nested permission field.
Attribute reads require the exact attribute name. Permission sets persist
with their resources, and dry runs validate without changing permissions.
Snapshot requests cannot combine additions and removals and are limited to
500 entries per call. Invalid later entries refuse the whole request.

Cross-account `CopyImage` resolves an exact stored source ID, region and
owner. It requires the recipient's AMI launch permission and read permission
for every backing snapshot before creating any destination records.
The source must have completed, unencrypted EBS snapshot metadata.
Container mode additionally requires explicit runtime ancestry ending at an existing local catalog entry;
metadata mode (`mock=true`) does not invent a runtime ancestor for an unbound image.
The copy has a distinct AMI ID and distinct destination-owned snapshots,
retains the source size and catalog runtime ancestry, and does not inherit
permission sets or ordinary owner tags. The source remains independent.
This is metadata and local catalog behavior, not EBS block-data copying.

`DescribeImages` includes explicitly shared images in the selected region, preserving the source owner.
Registered AMIs remain scoped to their region. A known AMI that is unavailable to the
caller in the requested region cannot use the default image fallback for describe or launch.
Owner and tag filters apply to that view; recipients see their own private tags and the owner's
`ec2:SharedTag/` tags. Recipients can change their private tags but cannot change the owner's shared tags.
Reads neither create recipient-owned aliases nor change source tags or mappings. Revocation removes visibility.
Direct `CreateVolume` from a shared snapshot requires its create-volume grant and uses the snapshot size
when size is omitted. Smaller sizes, missing grants, wrong regions and encrypted shared snapshots are refused.
No snapshot bytes are copied by metadata mode.
`CreateVolume` validates volume size and provisioned performance before allocating a resource.
It reports the gp2 baseline IOPS and the gp3 defaults of 3,000 IOPS and 125 MiB/s;
gp3 provisioning supports the current size, IOPS, throughput and performance ratios.
`DescribeVolumes` applies account, region and filters before `MaxResults`/`NextToken` pagination.
Explicit page sizes below five are rejected. gp3 accepts below-baseline performance values
within the size ratio and reports at least 3,000 IOPS and 125 MiB/s.
IOPS and throughput describe validated API metadata; local backing storage does not enforce
the provisioned physical performance.
Permission reads and mutations remain owner-scoped. With IAM enforcement enabled,
EBS-backed `CopyImage` checks the source AMI in `SourceRegion` and the new image and
snapshots in the destination region. Image/snapshot attribute operations and
`CreateTags`/`DeleteTags` check their named image and snapshot ARNs. This permits
image/snapshot-scoped roles while retaining explicit denies. `DescribeImages`
and `DescribeTags` require an unscoped grant. Security-group rule and tag
authorization is described below; other EC2 resource targets retain their
existing unscoped evaluation.
Public/group/organization grants, legacy `OperationType`/`UserId.N` mutation
forms, encrypted shared copies and KMS remain unsupported.

Container mode refuses foreign sources with unbound runtime ancestry. Captured Docker layers are
refused in both modes, including captures in source ancestry. Direct shared-image container launches
use the same catalog ancestry validation and cannot fall back from an unbound source. Same-account captured
copies retain their existing behavior. Tag specifications, encryption and placement options are refused.
Image tags are not copied by default. `CopyImageTags=true` copies the caller's private tags and visible
`ec2:SharedTag/` tags into the destination account's tag store. Other owners' private tags and system
tags are excluded, and source tags and permission sets remain unchanged.

### Cloud-image-derived AMI guests

The `ami-ubuntu2404-cloud` entry is an experimental Ubuntu 24.04 guest image built from Canonical cloud-image artifacts, not from the Docker-library `ubuntu:24.04` image. It is intended for EC2 workflows that need packages such as `systemd` and `cloud-init` to match a real Ubuntu cloud image more closely.

This mode is opt-in by AMI selection. The image boots systemd, so it also needs
`FLOCI_SERVICES_EC2_ALLOW_PRIVILEGED_INSTANCES=true` (see
[Instance Execution Model](#instance-execution-model)); without it, `RunInstances`
refuses it with `UnsupportedOperation`. Existing catalog entries, including `ami-ubuntu2404`, keep their current
Docker-library image mapping and default `tail -f /dev/null` container
lifecycle. The cloud-image-derived entry is a separate AMI ID and alias, so
`DescribeImages` can advertise it while existing callers continue to get the
old behavior unless they choose `ami-ubuntu2404-cloud-arm64` or the
`ami-ubuntu2404-cloud` alias.

The Java metadata-driven builder lives at `io.floci.aws.tools.ami.AmiImageTool`. Its recipe is checked in at `docker/ec2/ami-images/image-build-metadata.yaml`, and generated context/provenance defaults to `target/ami-images/<image-id>/`.

```bash
./mvnw -q -DskipTests compile exec:java \
  -Dexec.mainClass=io.floci.aws.tools.ami.AmiImageTool \
  -Dexec.args="plan --image-id ubuntu-24.04-arm64"

./mvnw -q -DskipTests compile exec:java \
  -Dexec.mainClass=io.floci.aws.tools.ami.AmiImageTool \
  -Dexec.args="generate --image-id ubuntu-24.04-arm64"

./mvnw -q -DskipTests compile exec:java \
  -Dexec.mainClass=io.floci.aws.tools.ami.AmiImageTool \
  -Dexec.args="build --image-id ubuntu-24.04-arm64"

./mvnw -q -DskipTests compile exec:java \
  -Dexec.mainClass=io.floci.aws.tools.ami.AmiImageTool \
  -Dexec.args="smoke --image-id ubuntu-24.04-arm64"
```

## SSH Key Injection

If `KeyName` is specified at launch, Floci looks up the stored key pair's public key (generated by `CreateKeyPair` or supplied to `ImportKeyPair`) and copies it into `/root/.ssh/authorized_keys` inside the container at boot. It then attempts to start `sshd` if present, except in a `systemd` guest, whose init starts `sshd` from the image's own unit as on EC2. As an AMI's init does on every boot, Floci starts `sshd` again each time the container comes back up: after `StartInstances`, `RebootInstances`, and the restart Floci gives a running instance whose container stopped while Floci was down. The SSH port (container port 22) is mapped to a host port from the configured range (default 2200–2299), only as widely as Floci's own API is reachable (see [Published Port Address](../configuration/docker.md#published-port-address)).

SSH host ports bind to `127.0.0.1` by default, including when security-group
enforcement is enabled. `FLOCI_SERVICES_EC2_SSH_HOST_BIND_ADDRESS` selects another
host interface when explicitly required. Access from another machine can use an
SSH local port forward while retaining the loopback binding. Guest key injection
and security-group enforcement still apply.

Key pairs created with `CreateKeyPair` return real RSA or ED25519 private key material (see [Key Pairs](#key-pairs)), and the matching public key is injected at launch, so either a created or an imported key pair works for SSH.

When the image lacks `sshd` or `scp`, Floci first installs OpenSSH with the image's package manager, from a shell that clears `LD_LIBRARY_PATH`, `PYTHONPATH` and `PYTHONHOME` as the IMDS proxy's helper shells do.

## Security Group Port Publishing

With `FLOCI_NETWORK_SECURITY_GROUP_ENFORCEMENT_ENABLED=true`, Floci prepares a separate Linux network namespace and an nftables default-deny policy before starting each Docker-backed instance. It checks new managed connections against both the sender's egress rules and the receiver's ingress rules, using emulated ENI addresses and security-group membership before translating to Docker addresses. Established replies use connection tracking. A rule that references a security group of a network load balancer, or of a Classic load balancer at the shared edge, in the instance's VPC also admits traffic from Floci's own container address, which sends that load balancer's health checks and connections; see [ELB security groups](elb.md#security-groups-and-privatelink) for what else shares that address. Security-group enforcement alone does not implement VPC routes or NAT; see [NAT Gateways](#nat-gateways) for the optional public routing path. NACLs, peering, rootless Docker and Windows containers are unsupported.

The policy holds only while the workloads in the namespace cannot change it, so none of them runs privileged: Docker drops no capability from a privileged container. Instances under enforcement run unprivileged, and ECS and Lambda refuse a privileged container in a namespace whose security groups are enforced ([ECS](ecs.md), [Lambda](lambda.md)). Every other workload there runs without `CAP_NET_ADMIN` and `CAP_NET_RAW`.

With VPC Docker networks enabled, the protected EC2 namespace also joins its VPC
at the instance's allocated private IP. Guests can bind and reach that address;
the private and primary Docker addresses share the same ENI permissions.
A failed VPC attachment stops the launch. Stop/start retains the private interface.

When embedded DNS is available, the protected namespace supplies its address as
the sole nameserver before starting workloads. Workloads inherit that resolver
file, so ordinary DNS works on an internal Docker network without an external
gateway. Floci handles recursive lookups and the workload VPC's Resolver rules.
The existing DNS packet exception still permits only port 53 at that resolver.

Protected namespaces also route IPv4 DNS requests to `169.254.169.253` through
that same configured resolver. UDP and TCP port 53 retain the namespace's
registered VPC identity, including on internal Docker networks without a default
route. This DNS route is installed before workload startup and removed with the
owned namespace. It does not attach workloads to the host metadata network or
grant access to other ports, EC2 instance metadata, or arbitrary upstream DNS.

Rule and prefix-list updates refresh protected workloads in the caller's account and region.
Workloads in other accounts keep their own groups and prefix-list entries.

An observer detects externally stopped, removed, or disconnected namespace helpers.
It retires their DNS identity and removes their addresses from peer security-group rules,
so an unrelated container reusing an address does not inherit the former ENI's membership.
Losing either registered interface withdraws both addresses, including a surviving primary interface.
Detection is asynchronous; failed policy updates quarantine peers and are retried.
The owning workload retains responsibility for removing its retired helper; failed
Docker removal is reported and remains retryable.

Policy writes keep a durable record under
`{floci.storage.persistent-path}/security-group-writers`, scoped to the Floci
owner and exact helper container ID. Before starting nft, Floci atomically
persists and flushes its exec ID. A stream timeout alone does not prove success
or termination: the daemon must report that exact exec and helper, a stopped
exec, and a non-null exit code. Independent stable helpers use at most four
parallel writers; each helper permits only one writer.

On parent restart, completed records preserve the existing helpers and guests.
A pending record is resolved through the daemon before another policy is
copied or started, including when the helper is already stopped. Missing,
corrupt, mismatched, or still-running state fences new writes and retires the
owned namespace; failed retirement prevents startup from reporting success.
Helpers created by versions without this journal cannot be assumed clean and
must be recreated through their owning resource lifecycle. Keep the existing
persistent data volume across parent restarts, even when other service state
uses memory mode. Confirmed helper removal also removes its journal files.

A namespace that refuses its routes, or does not take them within 40 seconds, is closed
alone: the others get theirs, and Floci offers the closed one its routes again until it
takes them. The same holds for the namespace of a NAT gateway. Docker does not end a
command whose time is up, so the next write in the same helper ends it first. A helper
in which it may still run is stopped.

In place of a helper that it has stopped, Floci makes another one for a NAT gateway, for a
node of an Application or Network Load Balancer, and for an interface endpoint to an
endpoint service. It has the same private address, and its rules before anything runs in
it. Until then a load balancer serves from its other zones, and can be changed and deleted.
Floci tries up to five times, after pauses from five seconds to ten minutes, and logs an
error when it gives up. An instance, a task, a Lambda function or a node of a Classic Load
Balancer stays in the network of the stopped helper. It has no network until it is stopped
and started again or another one takes its place, and a warning in the log names its
network interface.

VPC-connected Docker Lambda environments use the same policy engine. Their Runtime API
has an exact IP and TCP-port exception, while their application traffic remains filtered.
See [Lambda VPC configuration](lambda.md#vpcconfig-snapstart-loggingconfig-and-durableconfig)
for execution and lifecycle limits.

Rule and prefix-list updates refresh protected workloads in the caller's account and region.
Workloads in other accounts keep their own groups and prefix-list entries.
If a security group is deleted while a namespace that holds it is left over, for example from a failed launch,
the next such update closes that namespace and no other.

Retired or replaced helpers retain their cleanup identity. If Docker removal fails,
the namespace observer retries requested cleanup without discarding the replacement's
DNS identity or admitting a helper while its removal is in progress.

The namespace belongs to a helper container per instance, which a Docker daemon or host restart stops along with the instance. Floci starts a stopped helper again with its default-deny policy, then installs the instance's policy, and only then starts the instance. It does this for every instance on startup, before the emulator reports ready, and on `StartInstances`. An instance whose helper or policy cannot be restored never runs without it: on startup it ends `stopped`, and `StartInstances` fails and leaves it `stopped`, so it can be started again.

An ENI's IPv6 addresses are part of its identity too. A rule naming an IPv6 range matches a managed peer on any IPv6 address its ENI holds, and admits that peer's traffic only on its helper's Docker IPv6 address, never on its IPv4 one. On a Docker network without IPv6 the helper has no IPv6 address, so such a rule has nothing to match. `AssignIpv6Addresses` and `UnassignIpv6Addresses` update the ENI's firewall identity at once.

Security-group permissions on a host-published port use the source visible inside Docker, and Docker can replace the original client address (Docker Desktop shows every host client as its gateway). So while enforcement is enabled, host-published access counts as traffic from outside the VPC: Floci publishes an application port only when an ingress rule opens it to every address, `0.0.0.0/0` or `::/0`, since such a rule admits a client whatever address it arrives with. A client's family is still seen on the host, so a port only `0.0.0.0/0` opens is published on the host's IPv4 addresses, one only `::/0` opens on its IPv6 addresses, and one both open on every address. While Floci publishes its container ports on loopback (see [Published Port Address](../configuration/docker.md#published-port-address)), a port is published on `127.0.0.1` instead, or on `::1` when only `::/0` opens it. The socat sidecar described below dials the instance through its protected namespace, on the instance's IPv4 address, or on its Docker IPv6 address when only `::/0` opens the port; on a Docker network without IPv6 such a port is not published. A port that only a narrower CIDR, a prefix list or a referenced group opens stays reachable on the direct container path, where the firewall sees the peer's own ENI identity. Authorizing a world-open rule after launch publishes the port. Revoking the last world-open rule closes the host listener. If egress permits TCP to every address and port in the address family the relay uses to reach the guest, revocation also closes existing connections immediately. With narrower egress, established connections can finish until the instance stops or terminates. SSH is published directly by the protected namespace.

When enforcement is disabled, an instance's security groups can open a TCP port to any CIDR source and Floci publishes that port on the host so you can reach the app from `localhost`. For each opened port Floci starts a small `alpine/socat` sidecar container that binds an allocated host port (default range 30000–30999, on the address described in [Published Port Address](../configuration/docker.md#published-port-address)) and forwards it to the instance container's IP, with `TCP_NODELAY` on both sockets so a request the client sends as two small writes is not held for the first write's delayed ACK (about 40 ms per round trip otherwise). The listen socket also takes a `backlog` of 4096 (socat's default is 5), so a burst of connections is queued rather than silently dropped from a full accept queue; the kernel caps the backlog at `net.core.somaxconn`. This works both for rules present at launch and for rules added later with `authorize-security-group-ingress`; revoking the rule removes the forward. The mapping (`app port -> host port`) is written to the logs:

```
Published EC2 instance i-0abc... app port 80 on host port 30000 (socat -> 172.17.0.3:80)
```

Notes and limitations:

- The app inside the instance must listen on `0.0.0.0` (not `127.0.0.1`) for the forward to reach it.
- Only CIDR-sourced TCP rules are published. A port opened only to a referenced security group (or via a prefix list) is not published, matching AWS: those grant reachability from the referenced group's private IPs, not from the host. With enforcement disabled the source CIDR value itself is not enforced, so a CIDR-sourced port is reachable whether the rule is `0.0.0.0/0` or narrower; with it enabled only a rule open to every address publishes the port, as described above.
- Ports are aggregated across all of the instance's security groups, SSH (22) is never re-forwarded, and any single rule whose port span exceeds `max-published-ports-per-instance` (default 20) is skipped so an allow-all range cannot spawn thousands of sidecars. The total published per instance is capped at the same limit.
- Stopping an instance tears down its forwards; starting it again does not automatically restore them (re-run `authorize-security-group-ingress`, or recreate the instance).
- When Floci restarts, each running instance's forwards are brought in line with its current rules: a forward a rule no longer opens, or that enforcement no longer allows, is removed, and one the rules now open is published.
- Set `publish-security-group-ports: false` (`FLOCI_SERVICES_EC2_PUBLISH_SECURITY_GROUP_PORTS=false`) to publish no application port; with enforcement disabled, that keeps security groups as metadata only.

## UserData

`UserData` must be base64-encoded in the request (matching the AWS wire format). Floci decodes it, copies the script into `/var/lib/user-data.sh` inside the container, and executes the script directly after SSH key injection so the script shebang selects the interpreter. Its stdout and stderr are appended to `/var/log/cloud-init-output.log` in the guest, as cloud-init does, while Floci keeps the last 2048 bytes for its own log line. If the guest cannot create that file (no `tee`, or `/var/log` is not writable), the script still runs and its output stays in Floci's log.

The `UserData` of a stack's `AWS::EC2::Instance` is [base64-encoded text](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-ec2-instance.html) too, which a template makes with `Fn::Base64`. Plain text fails the instance with `InvalidParameterValue`, as it does a launch.

User data that gives the ECS agent a cluster (`ECS_CLUSTER`) makes the instance a container instance of that cluster,
see [EC2 instances as container instances](./ecs.md#ec2-instances-as-container-instances).

EC2 containers receive `AWS_EC2_METADATA_SERVICE_ENDPOINT=http://169.254.169.254`
for IMDS and, by default, `AWS_ENDPOINT_URL` for AWS service API calls back to Floci. The
metadata endpoint uses the instance's prepared link-local route, including when
security groups deny ordinary egress.

CloudFormation `AWS::EC2::VPCEndpoint` resolves `IpAddressType` on create and update, including parameter references. Omission, a selected `AWS::NoValue` branch, or `not-specified` uses the default `ipv4`; an explicitly empty value is rejected. An update changes the endpoint in place, as `ModifyVpcEndpoint` does, and keeps its ID; only another `VpcId`, `ServiceName`, `ServiceRegion`, `VpcEndpointType`, `ResourceConfigurationArn` or `ServiceNetworkArn` [replaces it](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-ec2-vpcendpoint.html). A dropped `PolicyDocument` gives the endpoint the default policy, which allows full access; a dropped `PrivateDnsEnabled` gives it what a new endpoint has, and a dropped `DnsOptions` leaves what the endpoint has. The stack's `Tags` follow the template, and tags added outside the stack stay. A rollback puts all of it back, or deletes the replacement and keeps the previous endpoint. Synthetic interfaces remain IPv4-only.

CloudFormation `AWS::EC2::LaunchTemplate` stores `LaunchTemplateData.MetadataOptions`, and `AWS::EC2::Instance` launches with its own `MetadataOptions` over those of the launch template it names, as `RunInstances` merges them, so CDK's `requireImdsv2` sets `HttpTokens=required`. A block or member of the wrong type, such as `HttpTokens: [required]`, fails the resource with CloudFormation's type error, a member given as an empty or padded string fails an instance with `InvalidParameterValue` (a launch template stores it unchecked, as `CreateLaunchTemplate` does, and the instances launched from it fail), and `AWS::NoValue` leaves a member or the whole block out. A stack update checks the options before it changes anything, applies changed ones in place, returns options it no longer declares to their defaults, and puts them back if the stack update rolls back. An update that kept the instance and changed no EC2 setting, such as one that only declares the options the instance already has, rolls back in full. When the same update also changed the instance's type, security groups, user data or tags, which have no in-place rollback, the options still go back but the stack ends `UPDATE_ROLLBACK_FAILED` for the instance ("Rollback is not implemented"). An update that changes or drops the instance's `LaunchTemplate` (another template or version, as `Fn::GetAtt LatestVersionNumber` gives after the template changes) [replaces the instance](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-ec2-instance.html), as does one that drops its `ImageId`, `KeyName` or `SubnetId`.

An `AWS::EC2::Instance` that declares no `IamInstanceProfile` launches with the profile of the launch template it names, as `RunInstances` does, and its own `IamInstanceProfile` wins when it declares one. A template profile that IAM does not know fails the instance with `InvalidParameterValue`. A stack update changes, adds or removes the instance's own profile in place, one that is dropped giving way to that of the launch template, and a stack rollback puts the previous profile back.

The template's `UserData`, `CreditSpecification`, `InstanceInitiatedShutdownBehavior`, `InstanceMarketOptions.MarketType`, `CapacityReservationSpecification` and Availability Zone apply to an `AWS::EC2::Instance` as they do to `RunInstances`, where the instance declares none of its own. They are applied at launch only, and an update to another template version launches another instance. The update compares the version the two stack templates name, so a `$Latest` or `$Default` that moved on in the meantime keeps the instance. `Fn::GetAtt` with `LatestVersionNumber` or `DefaultVersionNumber` follows a launch template of the same stack.

An `AWS::EC2::Instance` attaches its `Volumes` and associates the documents of its `SsmAssociations` once it runs, and an update detaches, attaches and associates what changed without restarting it. A changed device or a changed parameter takes the volume or association away first. A rollback undoes that. A volume that was attached, or an association that was made, outside the stack stays. Deleting the instance detaches its volumes and leaves its associations. [AWS's page](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-ec2-instance.html) allows one document for an instance and asks for an instance profile; Floci checks neither.

An `AWS::EC2::Instance` launched from a template gets the template's tags for the instance under its own `Tags`, and its volumes and network interface get those the template has for them, as with `RunInstances`. With `PropagateTagsToVolumeOnCreation` the instance's own `Tags` go over the volume tags. The template's tags are applied at launch only: an update to another template version leaves them as they are.

A stack update changes the secondary private IPv4 addresses, the IPv6 addresses and the [prefixes](#prefixes-of-network-interfaces) of an [`AWS::EC2::NetworkInterface`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-ec2-networkinterface.html) in place: what the template no longer names, or what is above its count, leaves before the new addresses come, and a failed update gives the former ones back. A property the template drops or doesn't change leaves the addresses or prefixes as they are, those assigned outside the stack too. `EnablePrimaryIpv6` gives it a [primary IPv6 address](#primary-ipv6-address), which `Fn::GetAtt` returns as `PrimaryIpv6Address`; dropping it leaves the address primary. EC2 neither changes the primary private address of an interface nor takes its primary IPv6 address away, so an update to another primary address or to `EnablePrimaryIpv6: false` replaces the interface.

## Instance Metadata Service (IMDS)

Floci runs an IMDS-compatible HTTP server on port `9169` of the host. The
instance's link-local route forwards metadata requests to this server.

The server is never reachable from anywhere Floci's API is not. With `floci.services.ec2.imds-host`
(`FLOCI_SERVICES_EC2_IMDS_HOST`) unset it follows `quarkus.http.host`: when the API listens on a wildcard
address (`0.0.0.0`, as the Floci image sets), so does IMDS; otherwise IMDS listens on the API's host plus only
the addresses Floci's metadata relays forward to. Natively that is the `docker0` bridge address, the same
listener switch as the embedded DNS server's (`floci.dns.bridge-listener-enabled`), the gateway of the EC2 control
network once Floci makes it (see [VPC Docker networks](#vpc-docker-networks)), and
`floci.docker.host-override` (`FLOCI_DOCKER_HOST_OVERRIDE`) when it is an IP address of this host (one outside
loopback, unless it is the API's host or the bridge address, needs
`floci.security.allow-unsafe-network-exposure`); in a container it is
Floci's address on each Docker network it is on, opened when Floci joins a network (an EC2 VPC's among them)
and closed when it leaves. When Docker cannot tell which networks Floci is on, IMDS keeps the listeners it has,
opens the API's host, and reads the networks again after 1 s, doubling up to 30 s, until a read succeeds.
Set `imds-host` to listen on one address instead; one outside loopback needs
`floci.security.allow-unsafe-network-exposure`, as the API's does, and on one that is not a wildcard, instances that
need the EC2 control network are refused. With `floci.dns.bridge-listener-enabled=false`
and the API on loopback, IMDS natively listens on loopback only, so the containers Floci launches cannot reach it.
An API on `::` listens on every IPv6 address as well as every IPv4 one, and so does IMDS.

IMDS answers a request only for the instance its source address is registered to: the address Floci gave the
instance's container, helper namespace or relay. A source registered to no instance gets no token from
`PUT /latest/api/token` and no metadata, even with a token another source obtained, so a token is honoured only from
the source registered to the instance it was issued for. Such a source gets 404; the text explaining why goes only to
a source on loopback or on a Docker `bridge` network, and any other source gets an empty 404.

Before starting a guest image, Floci prepares its network in a trusted helper container.
The guest joins that network namespace with its normal ENTRYPOINT and CMD. This prevents
an early metadata request from reaching the Docker host's metadata service while Floci
is still setting up the guest. The helper also owns the published SSH port and VPC network
attachment. Stop/start keeps the namespace; termination removes both containers.

The helper image is configured by `floci.services.ec2.metadata-helper-image`
(`FLOCI_SERVICES_EC2_METADATA_HELPER_IMAGE`). The default `floci/network-helper:local` is
built from Floci's bundled Dockerfile when absent. A custom value must identify an
available image with a shell, `ip`, `iptables`, `getent ahostsv4`, and `curl`. With security-group enforcement
enabled, Floci prepares metadata in the existing firewall helper instead.
Images from the [reusable publishing workflow](../configuration/docker-images.md)
configure a published helper digest for both paths, so their first EC2 launch
pulls a matching helper without running a Docker build.

Inside this namespace, the link-local address `169.254.169.254` routes to Floci's metadata
server. Routing is ready once an IMDSv2 token request with a 60-second TTL succeeds and that token reads the
instance ID. The check bypasses any HTTP proxy the image configures, a failed or empty token
response does not fall back to a tokenless request, and the check passes on an instance that
requires tokens. Failed setup prevents the guest image from starting. With `HttpEndpoint`
disabled, the route is still installed, but the token readiness check is omitted so the
instance can boot with metadata disabled.

`HttpEndpoint=disabled` makes the local metadata server return HTTP 404 with no
body for metadata and token requests, including requests using a previously
issued token. Changes through `ModifyInstanceMetadataOptions` take effect
without restarting the guest. The HTTP 404 is a local-emulator response; Floci
keeps the route in place so disabled metadata cannot fall through to the host.
Default helper images are rebuilt when their bundled Dockerfile changes, so
an older Docker cache receives the current routing tools.

Recreate containers launched by older Floci versions to receive the helper namespace.

EC2 link-local routing uses a host route and an OUTPUT DNAT rule inside the
guest network namespace. The host route selects the same existing interface
and source address as a direct request to the metadata server. This preserves
instance identity when the guest's default route uses a different Docker
bridge. Conflicting metadata host routes and Floci-owned DNAT rules are refused.
No listener or local address is installed on port 80, so applications may
continue to use that port.
On Linux, metadata and EC2 interface routing accept Docker transport addresses
in `240.0.0.0/4`. Metadata still requires a remote unicast route and rejects
guest-local destinations. Both paths reject loopback, link-local, multicast
and limited-broadcast addresses.

For EC2 guests, a NAT rule routes link-local port `80` to the IMDS relay on port `42169`, leaving
the guest's wildcard port `80` available. An unprivileged instance container has no capability to
add the link-local address or that rule, so a short-lived container of the network helper image
(`FLOCI_NETWORK_SECURITY_GROUP_ENFORCEMENT_HELPER_IMAGE`) joins the instance's network namespace
with `CAP_NET_ADMIN`, adds both when they are missing (with `nft`, or `iptables` where `nft`
cannot), and exits. The instance itself runs only the `socat` relay, installing `socat` and `curl`
when its image lacks them. If the helper adds the address but neither tool can add the rule, the
relay listens on link-local port `80` itself, as Floci's older relay did, which can conflict with a
guest server binding `0.0.0.0:80`. If the helper cannot add the address, for example because its
image cannot be built or pulled, the instance runs without IMDS and Floci logs a warning. A
privileged instance container sets all of this up itself, as before. Under security-group
enforcement, the instance's own helper container sets up the address, the rule and the relay, with
the same port `80` fallback.

`iam/info` returns the ARN and ID that IAM holds for the attached profile, and 404 when that
profile is missing, has no role or does not match the attached ARN. An EKS cluster node, whose
profile Floci synthesizes, reports the synthesized ARN and a stable ID instead while IAM holds no
such profile.

Both IMDSv1 (no token) and IMDSv2 (token-based) flows are supported:

```bash
# IMDSv2 — get a token first
TOKEN=$(curl -s -X PUT "http://169.254.169.254/latest/api/token" \
  -H "x-aws-ec2-metadata-token-ttl-seconds: 21600")

# Then use the token for metadata requests
curl -s -H "x-aws-ec2-metadata-token: $TOKEN" \
  http://169.254.169.254/latest/meta-data/instance-id
```

As on AWS, the token TTL must be an integer from 1 to 21600 seconds, or the `PUT` returns `400`. A metadata request that presents an unknown or expired token returns `401`, which tells the SDK to fetch a new token. A token is valid only on the instance that requested it: presenting it from another instance returns `401`. A request without a token header uses IMDSv1 unless the instance's `HttpTokens` is `required`; then, as on AWS, a `GET` or `HEAD` returns `401` and no metadata, for every path. `HttpTokens` comes from `RunInstances` (directly or through its launch template), from an EC2 Fleet's launch template, from Auto Scaling (a launch configuration's `MetadataOptions`, or a launch template given directly or through a mixed instances policy), or later from `ModifyInstanceMetadataOptions`. EKS cluster nodes always accept IMDSv1: `ModifyInstanceMetadataOptions` refuses them with `OperationNotPermitted`, as their stop, start, reboot and terminate actions are refused.

User data is returned as the original base64-decoded bytes, without decompressing gzip content or converting binary data to text. Older records without the original encoding, or records with malformed saved encoding, use their saved UTF-8 text. The response uses `application/octet-stream`, matching the [AWS user-data retrieval contract](https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/instancedata-data-retrieval.html). Missing or empty data returns `404`; whitespace is preserved. Script execution retains its separate bounded gzip decoding.

### Supported IMDS endpoints

The metadata and user-data `GET` paths below also accept `1.0` and EC2's dated
metadata versions through `2026-04-15`. A category is available only in versions
that include it; unknown versions return `404`. For example, `2014-02-25` exposes
the service domain, while `2015-10-20` also exposes the partition. Metadata schema
versions are independent of IMDSv1/v2 token authentication. Token creation uses
`/latest/api/token`; dated token paths return `403`.

The instance identity document uses JSON serialization with separate field lines,
so stock bootstrap scripts can extract fields such as the region without changing
their metadata version or parsers.

| Endpoint | Returns |
|---|---|
| `GET /latest/meta-data/instance-id` | Instance ID |
| `GET /latest/meta-data/ami-id` | Image ID |
| `GET /latest/meta-data/instance-type` | Instance type |
| `GET /latest/meta-data/local-ipv4` | Private IP |
| `GET /latest/meta-data/public-ipv4` | Public IP — the container IP where that is routable from the host, `127.0.0.1` otherwise |
| `GET /latest/meta-data/public-hostname` | Public hostname |
| `GET /latest/meta-data/local-hostname` | [Private DNS name](#instance-host-names) |
| `GET /latest/meta-data/hostname` | [Private DNS name](#instance-host-names) |
| `GET /latest/meta-data/mac` | MAC address of first ENI |
| `GET /latest/meta-data/block-device-mapping[/]` | `ami`, `ebs1` and on, `root`: one `ebsN` for each EBS volume other than the root attached when the instance launched or last started; a volume attached or detached since changes the list at the next start. An instance Floci doesn't launch or start through EC2 (an EKS cluster node or an EMR node), and one stored before Floci recorded the list until its next start, lists `ami` and `root` only |
| `GET /latest/meta-data/block-device-mapping/{entry}` | The entry's device: `ami` and `ebsN` without `/dev/` (`xvda`, `sdf`), `root` with it (`/dev/xvda`) |
| `GET /latest/meta-data/network/interfaces/macs[/]` | MAC addresses of the instance's current attached interfaces |
| `GET /latest/meta-data/network/interfaces/macs/{mac}[/]` | Available fields for that attached interface |
| `GET /latest/meta-data/network/interfaces/macs/{mac}/{field}` | IPv4 interface identity, addresses, security groups, subnet and VPC CIDRs |
| `GET /latest/meta-data/security-groups` | Security group names |
| `GET /latest/meta-data/ipv6` | The primary interface's IPv6 address; 404 without one |
| `GET /latest/meta-data/network/interfaces/macs/` | One `<mac>/` line per interface, including one `AttachNetworkInterface` added to the running instance and without one `DetachNetworkInterface` removed |
| `GET /latest/meta-data/network/interfaces/macs/{mac}/ipv6s` | That interface's IPv6 addresses; 404 without one |
| `GET /latest/meta-data/network/interfaces/macs/{mac}/subnet-ipv6-cidr-blocks` | Its subnet's associated IPv6 blocks |
| `GET /latest/meta-data/network/interfaces/macs/{mac}/vpc-ipv6-cidr-blocks` | Its VPC's associated IPv6 blocks |
| `GET /latest/meta-data/network/interfaces/macs/{mac}/` | The categories that interface answers, one per line; 404 for an unknown MAC |
| `GET /latest/meta-data/network/interfaces/macs/{mac}/device-number` | The interface's device index on the instance (`0` for the primary interface) |
| `GET /latest/meta-data/network/interfaces/macs/{mac}/interface-id` | The interface's ID |
| `GET /latest/meta-data/network/interfaces/macs/{mac}/local-hostname` | The interface's private DNS name |
| `GET /latest/meta-data/network/interfaces/macs/{mac}/local-ipv4s` | The interface's primary private IPv4 address |
| `GET /latest/meta-data/network/interfaces/macs/{mac}/mac` | The interface's MAC address |
| `GET /latest/meta-data/network/interfaces/macs/{mac}/owner-id` | The account that owns the interface; 404 when Floci did not record one |
| `GET /latest/meta-data/network/interfaces/macs/{mac}/security-group-ids` | The IDs of the interface's security groups, one per line |
| `GET /latest/meta-data/network/interfaces/macs/{mac}/security-groups` | The names of the interface's security groups, one per line |
| `GET /latest/meta-data/network/interfaces/macs/{mac}/subnet-id` | The interface's subnet |
| `GET /latest/meta-data/network/interfaces/macs/{mac}/vpc-id` | The interface's VPC |
| `GET /latest/meta-data/placement/availability-zone` | AZ |
| `GET /latest/meta-data/placement/availability-zone-id` | AZ ID (for example `use1-az1`), the same ID `DescribeSubnets` reports for the zone |
| `GET /latest/meta-data/placement/region` | Region |
| `GET /latest/meta-data/placement/group-name` | Name of the instance's [placement group](#placement-groups), if it is in one |
| `GET /latest/meta-data/placement/partition-number` | Number of its partition, in a `partition` group |
| `GET /latest/meta-data/placement/host-id` | ID of its Dedicated Host, if it is on one |
| `GET /latest/meta-data/services/` | Service metadata keys (`domain` and `partition`); also accepts the path without a trailing slash |
| `GET /latest/meta-data/services/partition` | AWS partition for the instance's region |
| `GET /latest/meta-data/services/domain` | AWS DNS suffix for the instance's region |
| `GET /latest/meta-data/iam/info` | IAM instance profile info |
| `GET /latest/meta-data/iam/security-credentials/` | Role name list |
| `GET /latest/meta-data/iam/security-credentials/{role}` | Temporary credentials |
| `GET /latest/meta-data/identity-credentials/ec2/info` | Instance identity role info (`Code`, `LastUpdated`, `AccountId`) |
| `GET /latest/meta-data/identity-credentials/ec2/security-credentials/ec2-instance` | Instance identity role credentials |
| `GET /latest/user-data` | Original user-data bytes, including compressed content |
| `GET /latest/dynamic/instance-identity/document` | [EC2 instance identity document](https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/instance-identity-documents.html) with the instance launch time in `pendingTime`. Floci uses the cluster creation time for synthetic EMR nodes, including nodes added later. Fields Floci has no value for, such as the billing and product codes, are `null` |
| `GET /latest/dynamic/instance-identity/signature` | RSA signature of the document (SHA-256, base64). Floci signs with a key of its own that is new after a restart, not with the key of the certificates AWS publishes. CloudFormation takes both from [an instance without credentials](cloudformation.md#instances-without-credentials) |

Service metadata uses the instance's region, so stock agents can construct their partition-specific ARNs and AWS endpoints.

Network-interface metadata follows the registered instance's account and region,
including primary and secondary addresses already represented in EC2 state.
Detaching an interface removes it from this view. Unknown or unattached MACs and
unavailable fields return `404`; IMDSv2 token requirements and instance isolation
apply to every path. The modeled interfaces use network card zero. The existing
IPv6 fields remain available for interfaces with IPv6 state. The prefixes assigned
to an interface are listed under `ipv4-prefix` and `ipv6-prefix`. Public-address
association metadata is not supplied by this view. These
endpoints read existing state; they do not create guest interfaces or allocate
addresses, and do not imply full VPC CNI compatibility.

IAM credentials are served when the instance has an `IamInstanceProfile.Arn` that resolves to an existing instance profile with one role in the profile's account. The role list uses the role name, which can differ from the profile name. Missing profiles, missing roles, and requests for another role return `404`.

With IAM enforcement on, the role's trust policy has to let `ec2.amazonaws.com` assume it whenever a new session is due,
the first one and each renewal. When it does not, the role's document has `"Code": "AssumeRoleUnauthorizedAccess"` and no
credentials, [as on AWS](https://docs.aws.amazon.com/IAM/latest/UserGuide/troubleshoot_iam-ec2.html#troubleshoot_iam-ec2_errors-info-doc-unauthorized-access).
A session the instance already has stays good until it expires. A corrected trust policy counts at the next request, where
AWS waits for its next scheduled refresh. With enforcement off, trust is not asked.

The `/latest/meta-data/iam/info` response uses that same validated attachment.
Its `InstanceProfileArn` and `InstanceProfileId` are the actual IAM profile
values; an EC2 instance ID is not a profile ID. Missing, deleted or mismatched
attachments return `404`.

Instance identity credentials are served for every instance, with or without an instance profile, under `identity-credentials/ec2/`, with directory listings at each level. They are a session of the instance identity role, `arn:<partition>:sts::<account>:assumed-role/aws:ec2-instance/<instance-id>` to `GetCallerIdentity`, where `<account>` is the account that launched the instance. As on AWS, no identity policy applies to that role, so with IAM enforcement on they are granted nothing beyond what needs no permission, such as `sts:GetCallerIdentity`. They follow the same lifetime, refresh and revocation rules as role credentials. The SSM Agent requests them first when it registers.

Each registered instance receives its own temporary IAM session. Credentials last six hours, [as an instance role's typically do](https://docs.aws.amazon.com/AmazonS3/latest/userguide/using-presigned-url.html#who-presigned-url), and a request that finds them an hour old gets new ones, as an EC2 instance is seen to have new ones about once an hour. `LastUpdated` says when they were made. The previous generations remain valid until they expire. Role credentials fetched with an IMDSv2 token and without one are different sessions, and CloudTrail records each with the version that delivered it (`ec2RoleDelivery`). Floci revokes tracked sessions when the instance is unregistered or IMDS shuts down, and discards persisted EC2 sessions when Floci restarts. Restored guests obtain fresh credentials after metadata registration is rebuilt.

New instance-profile and instance-identity access-key IDs use the modern `ASIA`
base32 format described in [public format research](https://awsteele.com/blog/2020/09/26/aws-access-key-format.html).
They encode the issuing account so clients that decode IDs locally agree with IAM.
Authentication still requires the registered credential's secret and session token;
an account encoded in an unknown key grants no access. This changes EC2 issuance only.

Guests with an instance profile receive endpoint and region settings without Floci's static `test` credentials, allowing the standard SDK credential chain to reach IMDS. Guests without an instance profile retain the existing local `test` credential environment, and with IAM enforcement on they get no credential environment from Floci, as on AWS, where such an instance's metadata has no role credentials (see [Workloads Floci launches, under IAM enforcement](../configuration/multi-account.md#workloads-floci-launches-under-iam-enforcement)). Custom images can still override the SDK chain with their own credentials. This does not add EKS access-entry authorization or change Floci's global IAM enforcement configuration.

### IMDS and SSM managed instances

IMDS only knows about containers that Floci itself launched through `RunInstances`, and about those that [stand for a host](#containers-floci-did-not-start). That launch is what installs the link-local `169.254.169.254` proxy inside the container and maps the container's IP to its instance record. A restarted container (`StopInstances` then `StartInstances`) has a new network namespace, so once the instance is `running` `StartInstances` sets the proxy up again. An instance under security-group enforcement keeps its helper container's namespace; `StartInstances` attempts to migrate an older TCP/80 listener before starting the workload.

The EC2 IMDS helper routes guest-originated TCP requests for `169.254.169.254:80` with one
comment-owned `nat OUTPUT` DNAT rule in the guest's network namespace. It does not
bind port 80 or add a loopback address, so an application can keep its wildcard
port 80 listener. The helper requires `NET_ADMIN` as before and installs the
distribution's iptables package with its other tools. The parent target must
resolve to a remote unicast IPv4 address inside the guest. Repeated setup reuses
the exact rule and repeats bounded IMDSv2 token readiness; a different or duplicate
owned rule is refused. A legacy local `169.254.169.254` address is also refused,
requiring a fresh guest rather than changing its source routing silently. Other
network rules and the separate pod-identity relay are unchanged. EKS keeps its
existing node-local IMDS listener, which its forwarded pod-network routing needs.
The EKS and pod-identity installer requirements and package lists are also unchanged.

Registering a container with SSM is independent of this: an SSM agent that calls `UpdateInstanceInformation` becomes a managed instance, but that does not create an EC2 instance record, does not install the IMDS proxy, and does not register the container with IMDS. From such a container, `curl http://169.254.169.254/...` fails outright (no proxy), and a request sent straight to the host IMDS port returns `404` with a message explaining that no EC2 instance is registered for the source IP. Floci also logs a warning when an SSM agent registers from a container that is not backed by a Floci EC2 instance.

To get a container that both answers IMDS (including instance profile credentials) and executes `SendCommand` directly, launch it with `RunInstances` first, then register that same container's SSM agent as a managed instance. Do not register an arbitrary or pre-existing container directly with SSM and expect IMDS to work. See [SSM](ssm.md#run-command-execution) for the SendCommand side of this.

### Containers Floci did not start

A container you run yourself, for example with Docker Compose, can stand for a host that has a role on AWS: an EC2
instance with an instance profile, a container task with a task role, or a host outside EC2 to which another service hands
a role's credentials. Name the role in the label `io.floci.host`, and IMDS gives the container sessions of it, so the
container holds no access key:

```yaml
services:
  web:
    image: example/web
    environment:
      AWS_EC2_METADATA_SERVICE_ENDPOINT: http://floci:9169
      AWS_REGION: eu-west-1
    labels:
      io.floci.host: >-
        {"accountId": "111122223333", "region": "eu-west-1", "instanceId": "i-0123456789abcdef0", "roles": [
          {"arn": "arn:aws:iam::111122223333:role/web-InstanceRole-*", "servicePrincipal": "ec2.amazonaws.com"}]}
```

| Field | Meaning |
|---|---|
| `accountId`, `region` | The account and Region the host is in |
| `instanceId` | The instance ID IMDS answers with, and the name of its sessions of EC2's roles |
| `roles` | The roles the container gets sessions of. Leave it out for a host that has none: IMDS then answers as for an instance without a profile |
| `roles[].arn` | A role of that account. The last character may be `*`, for the end a CloudFormation stack gives a role's name; it stands for no `/` and has to leave one role |
| `roles[].servicePrincipal` | The service that hands out the role's credentials: `ec2.amazonaws.com` for an instance profile, `ecs-tasks.amazonaws.com` for a task role, or another service's principal |
| `roles[].sessionName` | The name of the role's sessions, `instanceId` when it is missing. Not for `ec2.amazonaws.com`, which names them after the instance |
| `roles[].context` | Condition keys that service would send, such as `{"hosts.example.internal:fleet": ["blue"]}`. Each has to begin with the service principal's name and a colon |

`/latest/meta-data/iam/security-credentials/` lists the role names, one per line, and the credentials last and
renew as an instance's do. The role's trust policy decides: when it does not let the service principal assume the role, IMDS answers
with `"Code": "AssumeRoleUnauthorizedAccess"` and no credentials. The container has no link-local route to IMDS, so point
its SDK at Floci with `AWS_EC2_METADATA_SERVICE_ENDPOINT`. Its other metadata is what the label says: instance ID, account,
Region, Availability Zone and private address.

IMDS tells these containers apart by the address their connection comes from, which it looks up in Docker for every
request. A header such as `X-Forwarded-For` never counts, a container that got another one's address gets its own role,
and an address that no labelled container has gets nothing. The container has to reach Floci on a Docker network they
share: through a published port it comes from the network's gateway and is refused. The label counts only where you set
it on the container. On a container Floci started, such as an ECS task whose definition or image carries it, and on one
whose image carries it, it is ignored with a warning.

### Cluster Node Instances

When an EKS cluster is running, its synthesized node instance is registered and visible through the EC2 service:

- **Visibility**: Exposed via `DescribeInstances` and `DescribeInstanceStatus` with its synthesized instance ID (`i-...`), type (`m5.large`), running state, VPC, subnet, launch time, and cluster tags (`Name`, `kubernetes.io/cluster/<cluster-name>=owned`, `eks:cluster-name=<cluster-name>`). It can be queried by ID, filtered, or listed with other instances.
- **Network interface**: A node holding an address in its subnet has a primary network interface there, at that address, holding the cluster security group, as an EKS node's interface does. With the [EKS VPC pod network](eks.md#vpc-pod-network) on, the interface also lists the node's IPv4 `/28` prefixes in `ipv4PrefixSet`, whose addresses its pods hold. A node whose subnet is not Docker-backed, or that got no address in it, has none. `DescribeInstances` reports the interface and the group with the instance, and `DescribeNetworkInterfaces` lists the interface as it lists an instance's launch-created one, with the same filters. Its ids derive from the cluster, so they survive a restart. The cluster security group cannot be deleted while the node holds it.
- **Changes stored through EC2**: An action such as `ModifyInstanceAttribute` stores EC2's copy of the node. The copy keeps what the action changed, while the node's address, subnet and interfaces follow its cluster, which may replace the node. Deleting the cluster ends the node as terminating it would: the copy is dropped, and volumes attached to the node are detached, or deleted when their `DeleteOnTermination` is set.
- **Operations**: Supports volume attachments (`AttachVolume`, `DetachVolume`), instance attribute inspection and modification, and resource tagging (`CreateTags`, `DeleteTags`, `DescribeTags`), its network interface's tags included.
- **Lifecycle protection**: Lifecycle actions that would mutate or delete the node through EC2 (`TerminateInstances`, `StopInstances`, `StartInstances`, `RebootInstances`), `ModifyInstanceMetadataOptions`, which the node's IMDS would not see, and `ModifyNetworkInterfaceAttribute`, `AssignPrivateIpAddresses`, `UnassignPrivateIpAddresses`, `AssignIpv6Addresses` and `UnassignIpv6Addresses` on its network interface are rejected with `OperationNotPermitted` (HTTP 400) as a Floci emulation limitation because the instance directly represents the underlying k3s cluster container. In real AWS, cluster node instances in an Auto Scaling group can be terminated or stopped and are subsequently replaced by the ASG. In Floci, the node instance lifecycle is managed solely through the EKS cluster lifecycle.

### Managed instances

An instance a service provider runs for the account, such as an [EKS Auto Mode node](eks.md#auto-mode-nodes), is a
managed instance, as on AWS. Its `operator` says so: `managed` is `true`, `principal` names the service
(`eks.amazonaws.com`), and `hiddenByDefault` is `true`. Every other instance has an `operator` too, with `managed` and
`hiddenByDefault` `false` and no principal, as AWS writes it. `RunInstances`, `DescribeInstances` and each `DescribeInstanceStatus` item carry it.

- **Hidden from lists and filters.** A `DescribeInstances` or `DescribeInstanceStatus` call that lists or filters
  instances leaves it out, unless it sets `IncludeManagedResources` to `true`. A value that isn't a boolean is refused
  with `InvalidParameterValue`.
- **Named by ID, it is returned.** A call naming it in `InstanceId` returns it whatever `IncludeManagedResources` says.
- **Filters.** `operator.managed` (`true` or `false`) and `operator.principal` select by its operator.

Floci doesn't have the account's managed resource visibility setting (`ModifyManagedResourceVisibility`): managed
instances are always hidden by default. It doesn't refuse `TerminateInstances` on a managed instance either. AWS
doesn't let the account terminate one, but documents no error code for it.

## Default Resources

Floci seeds the following resources on first use in each region so Terraform, the AWS CLI, and SDK clients work out of the box without any setup:

| Resource | ID | Details |
|---|---|---|
| Default VPC | `vpc-<17 hex>` | CIDR `172.31.0.0/16`; derived from the region, stable across restarts |
| Default Subnet (AZ a) | `subnet-<17 hex>` | CIDR `172.31.0.0/20`; derived from the region and zone |
| Default Subnet (AZ b) | `subnet-<17 hex>` | CIDR `172.31.16.0/20`; derived from the region and zone |
| Default Subnet (AZ c) | `subnet-<17 hex>` | CIDR `172.31.32.0/20`; derived from the region and zone |
| Default Security Group | `sg-<17 hex>` | `groupName=default`, all-traffic egress; derived from the region |
| Default Internet Gateway | `igw-<17 hex>` | Attached to default VPC; derived from the region |
| Main Route Table | `rtb-<17 hex>` | Associated with default VPC; derived from the region |
| Default Network ACL | `acl-<17 hex>` | Allow-all, associated with the default subnets; derived from the region |

The exact ids are region-derived (a hash of the region, plus the zone or subnet where there is more than one) and differ between regions; discover the real ids through the Describe APIs rather than hard-coding them.

## Supported Actions

Where an action reads `Filter.N`, every filter is joined with an AND and the values of one filter
with an OR, as the [Filter](https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_Filter.html)
reference describes. A name given twice counts as two filters, so `tag-key` with `Env` and
`tag-key` with `Team` find only the resources that carry both tag keys, and two `vpc-id` filters
naming different VPCs find nothing.

### Paging

These actions answer in pages of `MaxResults`, in the order of the IDs, and go on with `NextToken`, which the last page
doesn't have. Without either, or with `NextToken` alone, everything that is left comes in one answer;
DescribeInstanceTypes goes on in pages of 100, as AWS does. The versions of a launch template come newest first in
pages.

| Action | `MaxResults` | A list of IDs with `MaxResults` |
|---|---|---|
| DescribeVpcs, DescribeSubnets | 5 to 1000 | `InvalidParameterCombination` |
| DescribeRouteTables | 5 to 100 | `InvalidParameterCombination` |
| DescribeSecurityGroups | 5 to 1000 | `InvalidParameterCombination`; group names are answered |
| DescribeInstanceStatus | 5 or more, a page has at most 1000 | `InvalidParameterCombination` |
| DescribeSnapshots | 5 or more, a page has at most 1000 | answered |
| DescribeSecurityGroupRules, DescribeInternetGateways, DescribeNetworkAcls, DescribeVpcPeeringConnections, DescribeClientVpnEndpoints, DescribeClientVpnTargetNetworks, DescribeSpotInstanceRequests | 5 to 1000 | answered |
| DescribeHosts | 5 to 500 | answered |
| DescribeCapacityReservations | 1 to 1000 | answered |
| DescribeNatGateways | 5 to 1000, otherwise `InvalidParameter` | answered |
| DescribeVpcEndpoints, DescribeImages, DescribeFlowLogs, DescribePrefixLists, DescribeIamInstanceProfileAssociations | a page has at most 1000 | answered |
| DescribeVolumesModifications | 5 or more, a page has at most 500 | answered |
| DescribeTransitGateways, DescribeTransitGatewayAttachments, DescribeTransitGatewayVpcAttachments, DescribeTransitGatewayPeeringAttachments, DescribeTransitGatewayConnects, DescribeTransitGatewayRouteTables | up to 1000 | answered |
| DescribeIpams, DescribeIpamScopes, DescribeIpamPools | 1 to 1000, otherwise `InvalidMaxResults` | answered |
| DescribeManagedPrefixLists, DescribeAddressesAttribute | 1 to 100, otherwise `InvalidMaxResults` | answered |
| DescribeLaunchTemplates | 1 to 200 | answered |
| DescribeLaunchTemplateVersions | 1 to 200 | |
| DescribeInstanceTypes | 5 to 100, otherwise `InvalidMaxResults` | |
| GetManagedPrefixListEntries | 1 to 1000, otherwise `InvalidMaxResults` | |
| GetSecurityGroupsForVpc, DescribeClientVpnAuthorizationRules, DescribeClientVpnRoutes | 5 to 1000 | |
| GetIpamPoolAllocations | 1000 to 100000, otherwise `InvalidMaxResults` | |
| GetIpamPoolCidrs | 1 to 1000, otherwise `InvalidMaxResults` | |
| DescribeIpamByoasn | 1 to 100, otherwise `InvalidMaxResults` | |
| DescribeVpcEndpointServices | a page has at most 1000 | |
| DescribeVpcEndpointConnections | 5 or more, a page has at most 1000 | |
| GetTransitGatewayRouteTableAssociations, GetTransitGatewayRouteTablePropagations, SearchTransitGatewayRoutes | up to 1000 | |

The actions with an empty last column have no list of IDs, or answer names and version numbers with `MaxResults`.
A page size outside the range is `InvalidParameterValue` where the table names no other code. So is a token the action
didn't issue, which DescribeLaunchTemplates and DescribeLaunchTemplateVersions refuse with `InvalidPaginationToken` and
DescribeFlowLogs with `InvalidParameter`. A `MaxResults` that isn't an integer is refused before `DryRun` is answered,
one outside the range after it. `SearchTransitGatewayRoutes` reports `additionalRoutesAvailable` while there is a next
page.

Where the limits of the actions with an empty last column come from:

- AWS's own answers, recorded in its [evaluation suite](https://github.com/aws/aws-emulator-evaluation-suite/tree/f50b34c641b6bf6672ece25e44e6ac269475d276):
  DescribeInstanceTypes, DescribeLaunchTemplateVersions, GetSecurityGroupsForVpc, GetIpamPoolAllocations and
  GetManagedPrefixListEntries, which takes up to 1000 although its reference page says 100.
- The EC2 API Reference alone: DescribeClientVpnAuthorizationRules, DescribeClientVpnRoutes, DescribeIpamByoasn,
  GetIpamPoolCidrs, DescribeVpcEndpointConnections and DescribeVpcEndpointServices. The message of a refusal is worded
  as that of a related action.
- GetTransitGatewayRouteTableAssociations, GetTransitGatewayRouteTablePropagations and SearchTransitGatewayRoutes are
  documented as 5 to 1000. A size below 5 is answered here, as AWS answers it for DescribeTransitGatewayAttachments,
  which is documented the same way.

The [EC2 API Reference](https://docs.aws.amazon.com/AWSEC2/latest/APIReference/Query-Requests.html) says that a list of
IDs with `MaxResults` fails for every describe action. AWS answers some of them all the same, DescribeLaunchTemplates,
DescribeFlowLogs, DescribeHosts and DescribeAddressesAttribute among them, so the actions listed as answered are those
not known to refuse it. Of the other actions that answer in pages, DescribeInstances, DescribeNetworkInterfaces and
DescribeFleets refuse it too, and DescribeVolumes answers it.

### Filters

A describe action refuses a filter without a name (`InvalidParameterValue`, "The filter 'null' is invalid") and more
than 200 filter values in one call (`FilterLimitExceeded`), as AWS does.

### IDs that are not there

A describe action that names an ID which is not there is refused, with the code and text AWS uses for that action, and
names the first such ID of the request; `DescribeInstances` and `DescribeInstanceStatus` name them all. The codes are
those AWS's [evaluation suite](https://github.com/aws/aws-emulator-evaluation-suite/tree/main/wire/ec2) records, such as
`InvalidGroup.NotFound` for `DescribeSecurityGroups` and `InvalidParameterValue` for a Region name that
`DescribeRegions` does not know. An instance, network interface or VPC endpoint ID, a key pair ID and a launch template
name of a form that cannot exist are refused as malformed before that. A filter only narrows what is named: an ID that
is there and that a filter leaves out is no error. `DescribeSecurityGroups` looks a `GroupName` up in the default VPC
alone, as AWS does; the `group-name` filter finds groups in every VPC.

DescribeImages, DescribeInstanceTypes, DescribeAddressesAttribute, DescribeEgressOnlyInternetGateways, DescribeFlowLogs
and DescribeVpcEndpointServices leave out what is not there instead.

### Client tokens

A request sent again with its `ClientToken` is answered with what the first one made, as it is now, and makes nothing.
Other parameters or creation tags under the same token are refused with `IdempotentParameterMismatch`. That holds for
AllocateHosts, AuthorizeClientVpnIngress, CopyImage, CreateClientVpnRoute, CreateLaunchTemplate,
CreateLaunchTemplateVersion, CreateManagedPrefixList, CreateNetworkAcl, CreateNetworkInterface, CreateRouteTable,
ModifyLaunchTemplate and RequestSpotInstances, and for the actions whose own entry says so. ModifyLaunchTemplate sent
again names the default version the first request set and leaves a later one in place.

CreateFlowLogs answers a token it has seen with the first request's flow logs whatever else the request says, as AWS
does, and refuses a token of more than 64 characters. When a request makes only some of its flow logs, its token is not
kept.

A token counts for one action of an account in one Region, for as long as something its request made is there. After
that it may be used again.

### Instances

| Action | Description |
|--------|-------------|
| RunInstances | Creates one or more local EC2 instances, starting Docker-backed runtime when not in mock mode. Security groups come from `SecurityGroupId.N` or, as Terraform sends them with an interface spec, from the primary interface's `NetworkInterface.1.SecurityGroupId.N`. `SecurityGroupId.N` beside any `NetworkInterface.N` is `InvalidParameterCombination`, whether or not the interface names groups. `SecurityGroup.N` gives groups by name, which are looked up in the default VPC: a name it holds no group of is `InvalidGroup.NotFound`, and a `SubnetId` or a network interface beside a name is `InvalidParameterCombination`. A launch without groups uses the default security group of its subnet's VPC. Each `TagSpecification` tags the resource type it names: `instance` the instances, `volume` the EBS volumes the launch creates and `network-interface` the interfaces it creates. A launch template's tags for each of those types apply too, a request tag replacing the template's tag of the same key. A rejected tag fails the launch before anything is created. A retry with the same `ClientToken` and the same request returns the first call's reservation, its instances as they are now, and launches nothing; the same token with any other parameter, compared as sent (a launch template by name and version, not its contents), fails with `IdempotentParameterMismatch`. `Placement.AvailabilityZone` without a subnet launches in that zone's default subnet. With a `SubnetId` or `Placement.AvailabilityZone` the token is zonal, so another Availability Zone launches there. `DryRun` does not use a token up, and a call that fails does not record it. An implicit primary interface in an IPv6-enabled subnet receives an allocated IPv6 address, as described below. The interface the launch creates also gets the secondary private addresses, IPv6 addresses and [prefixes](#prefixes-of-network-interfaces) of `NetworkInterface.1` (`PrivateIpAddresses.N`, `SecondaryPrivateIpAddressCount`, `Ipv6Addresses.N`, `Ipv6AddressCount`, `Ipv4Prefix.N`, `Ipv4PrefixCount`, `Ipv6Prefix.N`, `Ipv6PrefixCount`), or the request's own `Ipv6Address.N` or `Ipv6AddressCount`; without an interface in the request, those of its launch template's primary interface. Named ones need a launch of one instance, and a launch whose instances cannot all have theirs makes none. The interfaces of other device indexes are attached [beside the primary one](#launches-with-several-network-interfaces). |
| DescribeInstances | Lists or returns stored EC2 instances. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. A filter name the API reference does not list for DescribeInstances (`tag:<key>` is listed, and `tag-value` is taken too, as AWS takes it) is `InvalidParameterValue` ("The filter '<name>' is invalid"), and that is reported after the `InstanceId` and `MaxResults` combination but before a `MaxResults` below 5. |
| TerminateInstances | Terminates instances and updates their stored lifecycle state. An instance whose `DisableApiTermination` or `DisableApiStop` attribute is set answers `OperationNotPermitted` and none of the request's instances is terminated; an instance-initiated shutdown set to terminate and the Auto Scaling teardown still end it, as on AWS. |
| StartInstances | Starts stopped instances and their local runtime when applicable. `LaunchTime`, and `pendingTime` in the instance identity document, then name this start. |
| StopInstances | Stops running instances and updates their stored lifecycle state. An instance that is still `pending` after `RunInstances` is `stopping` at once, stops as soon as its guest has booted, and runs its UserData at its next start. A terminated instance answers `IncorrectInstanceState`, and an unknown one `InvalidInstanceID.NotFound`; none of the request's instances is stopped then. An instance whose `DisableApiStop` attribute is set answers `OperationNotPermitted` and none of the request's instances is stopped; a shutdown from within the instance still stops it, as on AWS. An instance id AWS wouldn't form is refused with `InvalidInstanceID.Malformed`, a dry run included, as AWS refuses it (measured). |
| RebootInstances | Reboots instances through the local EC2 service model. |
| CreateReplaceRootVolumeTask | Replaces a running instance's root file system: the guest container is recreated from the image `ImageId` maps to, or from the instance's current image when only `SnapshotId` or the launch state is restored, inside the same network helper. The instance id, interfaces, private and public addresses, SSH port, tags and attached data volumes stay as they are, and the instance reports `running` throughout. A data-volume mount the old guest holds moves to the new guest on the same Docker volume and loop device; a data-volume mount the new image declares is prepared as `RunInstances` prepares it, on the volume attached at that device, and skipped when none is. The task moves `pending`, `in-progress`, then `succeeded`, after which `DescribeInstances` reports the new `ImageId`; a failure is `failed` and leaves the old guest running, or the instance `stopped` when Docker can't start that guest again. `ClientToken` makes the call idempotent and `TagSpecification.N` accepts `replace-root-volume-task`. Not modelled: `VolumeId` (`UnsupportedOperation`), a new root volume id, a snapshot's own file system, a declared data-volume mount at the root device, on a snapshot-backed volume or overlapping another kept mount (the task fails), and a change between the `systemd-v1` runtime and another. |
| DescribeReplaceRootVolumeTasks | Returns root volume replacement tasks by `ReplaceRootVolumeTaskId.N` and the `instance-id` filter, in task id order, with `MaxResults` 1 through 50 and `NextToken`. An unknown id is `InvalidReplaceRootVolumeTaskId.NotFound`. |
| DescribeInstanceStatus | Returns status records for running instances. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. A filter name the API reference does not list, a tag filter included, is refused with `InvalidParameterValue`. `availability-zone`, `availability-zone-id`, `instance-state-code`, `instance-state-name`, `operator.managed` and `operator.principal` are read from the instance, `instance-status.status` and `instance-status.reachability` from its [status check](#instance-status-checks), and `system-status.status` and `system-status.reachability` are always `ok` and `passed`. `application-status.status`, `attached-ebs-status.status` and the `event.*` names are documented but Floci reports no value for them, so they match nothing, and so does a filter without values. |
| GetConsoleOutput | Returns the last 64 KiB of what the instance's container has written to its standard output and error. While the instance runs, the guest's SSH host keys come first, between the `-----BEGIN SSH HOST KEY KEYS-----` and `-----END SSH HOST KEY KEYS-----` markers cloud-init prints. A [guest VM](#guest-vm-images) returns its real serial console instead. A stopped instance has its console, too, and a terminated one keeps it for as long as `DescribeInstances` lists the instance, until Floci restarts. An instance without a container, or whose container cannot be read, returns an empty log, as a just-launched one does on AWS. An instance in another region is `InvalidInstanceID.NotFound`. `DryRun=true` returns `DryRunOperation` before the instance is looked up, as on AWS. |
| DescribeInstanceCreditSpecifications | Returns the CPU credit option of burstable performance instances. A named instance id reports the option the instance acquired at launch, either the explicit `CreditSpecification.CpuCredits` or the family default, `standard` for t2 and `unlimited` for t3, t3a and t4g. An id that is not a burstable performance instance reports `standard`, and only an unknown id is an error. Naming no id returns the instances on the unlimited option, including one that kept `unlimited` after a resize onto a non-burstable type. `Filter.N` takes the modeled `instance-id`, with `*` and `?` as wildcards, and narrows whichever set the request selected; any other name is `InvalidParameterValue` ("The filter '<name>' is invalid"), as for `DescribeInstances`. `MaxResults` accepts 5 through 1000 and cannot be combined with instance ids. `DryRun=true` returns `DryRunOperation`. |
| DescribeInstanceAttribute | Returns a supported attribute for an instance. `ebsOptimized` reports what the launch, or its launch template or launch configuration, set. `DryRun=true` is answered with `DryRunOperation` once `InstanceId` and `Attribute` are given, before anything is looked up, as AWS answers it. |
| ModifyInstanceAttribute | Updates supported mutable attributes for an instance. `UserData.Value` (base64) needs the instance stopped, as on AWS, and answers `IncorrectInstanceState` otherwise. A group or `SourceDestCheck` change on an instance with more than one network interface answers `InvalidInstanceID` ("There are multiple interfaces attached to instance..."), as on AWS; change each interface with `ModifyNetworkInterfaceAttribute` instead. `Kernel`, `Ramdisk` and `EnclaveOptions` need the instance stopped as well. A request changes one attribute, named by its own parameter such as `DisableApiStop.Value`: two at once, or `Attribute` beside another attribute's member, answer `InvalidParameterCombination` ("You can specify only one attribute at a time.") and change none, and the `Attribute` and `Value` form alone `UnsupportedOperation`. `DryRun=true` naming an instance is answered with `DryRunOperation` once the request is well formed, before the instance is looked up, as AWS answers it (measured), so an instance that doesn't exist, or a type change for a running one, which AWS's real call refuses, gets it too (Floci's real call still changes a running instance's type); one naming no instance, or changing block device mappings, still runs the real call's checks first (not measured). |
| ModifyInstanceMetadataOptions | Updates an instance's IMDS options, changing only the fields the request names. An EKS cluster node is refused with `OperationNotPermitted`. |
| ModifyInstancePlacement | Changes the [placement group](#placement-groups), tenancy, [Dedicated Host](#dedicated-hosts) or affinity of an instance. All but the affinity need the instance stopped, as on AWS, and answer `InvalidInstanceState` otherwise. An EKS cluster node is refused with `OperationNotPermitted`, `HostResourceGroupArn` with `UnsupportedOperation`. |
| ModifyPrivateDnsNameOptions | Changes the [options for an instance's host names](#instance-host-names) the request names. Another `PrivateDnsHostnameType` needs the instance stopped, as on AWS, and answers `IncorrectInstanceState` otherwise. An EKS cluster node is refused with `OperationNotPermitted`. |

`DescribeInstances` evaluates every filter name the API reference lists, `tag-value` and `group-id`. A value is compared
with what the response reports for the instance, case-sensitively, and `*` and `?` are wildcards (`?` stands for exactly
one character). A name for something Floci always reports the same way, such as
`network-interface.deny-all-igw-traffic`, `network-interface.ipv6-native` and
`network-interface.operator.managed` (all `false`), matches that value only, on an instance that has an interface for
the `network-interface.*` ones. The response reports no value for the names
below, so a filter on one of them matches no instance, whatever its values and a wildcard included, and never
widens the result. Floci logs each such filter at debug level (logger `io.floci.aws.services.ec2.Ec2Service`), so an
empty answer can be traced to it:

`boot-mode`, `current-instance-boot-mode`, `group-id` (AWS takes it for the groups of EC2-Classic; for a VPC's it is
`instance.group-id`), `metadata-options.http-protocol-ipv4`,
`network-interface.addresses.association.carrier-ip`, `network-interface.addresses.association.customer-owned-ip`,
`network-interface.association.carrier-ip`, `network-interface.association.customer-owned-ip`,
`network-interface.attachment.network-card-index`,
`network-interface.operator.principal`, `network-interface.outpost-arn`,
`network-performance-options.bandwidth-weighting`, `outpost-arn`, `product-code`,
`product-code.type`, `requester-id`, `tpm-support`, `usage-operation` and
`usage-operation-update-time`.

#### Instance host names

An instance has two private host names, as AWS's
[Hostname types](https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/hostname-types.html) describes them: its IP name
(`ip-10-24-34-0.ec2.internal`, `ip-10-24-34-0.us-west-2.compute.internal` outside `us-east-1`) and its resource name
after its ID (`i-0123456789abcdef0.ec2.internal`). `PrivateDnsNameOptions.HostnameType` (`ip-name` or `resource-name`)
picks the one that is its `privateDnsName` and the `hostname` and `local-hostname` of its metadata. An option that
`RunInstances` doesn't give comes from the launch template, else from the subnet's settings at the launch, else it is
`ip-name` and `false`; fleets, Auto Scaling groups and stacks launch the same way. A network interface stays named after
its address.

A stack changes the `PrivateDnsNameOptions` of an `AWS::EC2::Instance` in place. For another `HostnameType` it stops a
running instance and starts it again, as only a stopped one takes it. An option that a template no longer gives stays as
it is.

The IP name always resolves to its address. The resource name resolves only for clients in the instance's VPC, to its
private IPv4 address with `EnableResourceNameDnsARecord` and to the first IPv6 address of its primary interface with
`EnableResourceNameDnsAAAARecord`; without them it has no address. A Route 53 Resolver rule for a broader domain doesn't
take the name from its VPC.

The guest's own `hostname` is its `privateDnsName` at the launch when it starts on its VPC's Docker network alone.
Elsewhere, as under native public routing or on the EC2 control network, it is its container's: Docker answers a host
name on every network of the container, and instances of several VPCs can have the same one. Another `HostnameType`
does not change it later.

On a VPC network, the guest completes a short name (`ip-10-24-34-0`) with the `domain-name` of its VPC's DHCP options at
the launch: `/etc/resolv.conf` gets a `search` line with it, and loses Docker's `ndots:0`. The default options have
`ec2.internal`, or `REGION.compute.internal` outside `us-east-1`. Options without a `domain-name`, or a VPC without
options, give it none. On an internal VPC network (`FLOCI_SERVICES_EC2_VPC_NETWORKS_INTERNAL=true`) without
security-group enforcement, the containers share one read-only resolver file, and an instance completes no short name.

An instance that a spot request launched reports `instanceLifecycle` `spot` and the id of that request as
`spotInstanceRequestId`, and the `instance-lifecycle` and `spot-instance-request-id` filters answer from them.

### VPCs

Docker-backed EC2 guests retain their actual VPC private address. When a guest
also has a primary Docker transport network, Floci prepares address translation
inside its existing network helper before starting the guest. The public
address is that primary interface's address; connections to it reach services
bound to the private address. Traffic within the VPC keeps its private source.
Translation uses the instance's recorded transport address, so Docker network
names and inspection order do not change the selected private address.
That address must still exist on the helper. A retained helper without a recorded
address is accepted only when it has one unambiguous network address.
This avoids requiring other containers on the primary network to join each VPC
or install per-instance routes.

The same routing is checked on guest start and emulator recovery. A conflicting
owned rule or missing interface prevents successful preparation. The existing
public-address eligibility and host-loopback fallback still apply. This does
not implement Internet routing or expand security-group enforcement fidelity.
Legacy containers without a Floci-owned network helper retain their previous
address behavior.

| Action | Description |
|--------|-------------|
| CreateVpc | Creates a VPC with the requested CIDR block, or with [blocks out of IPAM pools](#ipam) (`Ipv4IpamPoolId`, `Ipv4NetmaskLength`, `Ipv6IpamPoolId`, `Ipv6NetmaskLength`). `InstanceTenancy` accepts `default` or `dedicated`; `host` is rejected with `InvalidParameterValue`, as on AWS. `DryRun=true` is answered with `DryRunOperation` and creates nothing. A tag specification error keeps its own error; the CIDR block, the tenancy and the [encryption control](#vpc-encryption-controls) are checked only without `DryRun`. |
| DescribeVpcs | Lists or returns stored VPCs. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. |
| DeleteVpc | Deletes a VPC from the local EC2 store, together with its default security group and rules, main route table and default network ACL. Docker network cleanup waits for an in-flight creation and prevents queued attaches from recreating the deleted network. Fails with `DependencyViolation` while the VPC still has a subnet, an associated security group, a security group, route table or network ACL other than those defaults, a VPC endpoint, an attached internet gateway or egress-only internet gateway, a transit gateway attachment, an Elastic Load Balancing v2 load balancer, or anything still holding a network interface in one of its subnets: an instance that is not terminated, a NAT gateway that is not deleted or failed, a standalone network interface, an interface endpoint, or a Lambda function or published version configured in the VPC. `DryRun=true` naming a well-formed id is answered with `DryRunOperation` before the VPC is looked up, as AWS answers it (measured), so one that doesn't exist or still has dependencies gets it too, and nothing is deleted. |
| ModifyVpcAttribute | Sets `EnableDnsSupport`, `EnableDnsHostnames` or `EnableNetworkAddressUsageMetrics`. As on AWS a request sets one of them: several, or none, are refused with `InvalidParameterCombination`. A value that is not a boolean is refused with `InvalidParameterValue`. |
| DescribeVpcAttribute | Returns a supported VPC attribute. `DryRun=true` is answered with `DryRunOperation` once `VpcId` and `Attribute` are given, before anything is looked up, as AWS answers it. |
| CreateDhcpOptions | Creates a DHCP options set with the supplied configurations and optional tags. |
| DescribeDhcpOptions | Lists DHCP options sets by ID or filters, with paginated results. A filter with no values matches nothing. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. |
| AssociateDhcpOptions | Associates an options set with a VPC; `default` leaves the VPC with no DHCP options. |
| DeleteDhcpOptions | Deletes an unassociated DHCP options set. |
| DescribeVpcEndpointServices | Lists common AWS interface endpoint services and S3 and DynamoDB (gateway and interface) in every availability zone, named per partition (see [Partitions](../configuration/partitions.md)), followed by the [VPC endpoint services](#vpc-endpoint-services) the caller owns or is allowed to connect to. A `ServiceName` filter is echoed back as asked, except that the name of an endpoint service the caller may not see is refused with `InvalidServiceName`. A filter with no values matches no service. `DryRun=true` is answered with `DryRunOperation` before any ID is looked up, so a well-formed ID that names nothing still gets it. |
| CreateVpcEndpoint | Creates a VPC endpoint record, including its `PolicyDocument` and the per-subnet IPv4 and IPv6 addresses named by `SubnetConfiguration.N`. Route tables and subnets of another VPC, and security groups neither made in the endpoint's VPC nor associated with it, are refused with `InvalidParameter`, by `ModifyVpcEndpoint` too. An endpoint to a [VPC endpoint service](#vpc-endpoint-services) must be of the service's type, and starts `pendingAcceptance` or `available` as the service decides. `IpAddressType` defaults to `ipv4`. Interface and gateway address types are stored as metadata. `ServiceRegion`, `ResourceConfigurationArn`, `ServiceNetworkArn` and `DnsOptions` (`DnsRecordIpType`, `PrivateDnsOnlyForInboundResolverEndpoint`, `PrivateDnsPreference`, `PrivateDnsSpecifiedDomain.N`) are stored and returned by DescribeVpcEndpoints; an unknown `DnsRecordIpType` or `PrivateDnsPreference` is rejected with `InvalidParameterValue`, and the two ARNs name VPC Lattice resources Floci does not model, so they are not looked up. Synthesized endpoint interfaces still carry IPv4 only; IPv6 networking is not emulated. An `Ipv4` value outside the named subnet's CIDR, or among the first four or the last address AWS reserves in it, is rejected with `InvalidParameterValue`. `PrivateDnsEnabled` defaults to true for an interface endpoint to an AWS service with a private DNS name, and to false for any other; asking for it at a service without one is `InvalidParameter`. For a `vpce-svc-*` that is one of Floci's own whose owner gave it no `PrivateDnsName`. One that no account in Floci has belongs to an owner outside, who may have named it, so the endpoint keeps what the request says. That AWS also refuses it while the VPC's `enableDnsSupport` or `enableDnsHostnames` is off is not emulated. `DryRun=true` returns `DryRunOperation` after the VPC, route-table, subnet and security-group checks, and creates nothing. With VPC packet routing (`FLOCI_NETWORK_VPC_ROUTING_ENABLED`), an interface endpoint with a private DNS name starts `pending`, and so does one with PrivateLink frontends: the call answers before the network has changed, and the endpoint is `available` once it has. If the change fails, the endpoint is `failed` and can be deleted. CloudFormation waits for the network. A retry with the same `ClientToken` returns the endpoint the first call created, while that endpoint exists, and the response echoes the token; the same token with another VPC, service, endpoint type, address type, private DNS setting, policy, route table, subnet, security group, subnet configuration, `ServiceRegion`, `ResourceConfigurationArn`, `ServiceNetworkArn`, `DnsOptions` or `TagSpecification` tag set fails with `IdempotentParameterMismatch` (changes made later with `ModifyVpcEndpoint` or `CreateTags` do not count). Once the endpoint is deleted its token can create a new one. |
| DescribeVpcEndpoints | Lists or returns stored VPC endpoints, including their IP address type. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. Every documented filter name is answered from what the endpoint stores (`ip-address-type`, `service-name`, `vpc-endpoint-id`, `vpc-endpoint-state`, `vpc-endpoint-type`, `vpc-id` and the tag names); `service-region` matches the endpoints that record a `ServiceRegion`, and no other. A name AWS does not document is refused with `InvalidParameterValue` instead of matching every endpoint. |
| ModifyVpcEndpoint | Associates or disassociates route tables, subnets and security groups, sets or resets the endpoint policy, and updates stored `IpAddressType` metadata. Omitting the type preserves its current value; malformed types are rejected before changes are applied. `SubnetConfiguration.N` replaces the addresses pinned for a subnet, under the same address validation as CreateVpcEndpoint. `DnsOptions` members that the request names are stored under the same validation as CreateVpcEndpoint, the others keep their value, and a named `PrivateDnsSpecifiedDomain.N` list replaces the stored one. `PrivateDnsEnabled=true` is refused as by CreateVpcEndpoint. `DryRun=true` returns `DryRunOperation` after validating the endpoint and added IDs, and changes nothing. |
| DeleteVpcEndpoints | Deletes VPC endpoint records. An endpoint that does not exist is listed under `unsuccessful` with `InvalidVpcEndpoint.NotFound` and the message `user <account> does not own a resource <id>`, naming the caller's account, while the others named are deleted, as AWS answers it. A request without an endpoint ID fails with `InvalidParameter` (`vpc_endpoint_id is a required member`), dry run or not, as AWS answers it. `DryRun=true` is answered with `DryRunOperation` before any endpoint is looked up, as AWS answers it: an unknown or malformed one still gets it, and the endpoints stay. With VPC packet routing (`FLOCI_NETWORK_VPC_ROUTING_ENABLED`), and for an endpoint with PrivateLink frontends, the call answers before the network has changed. `DescribeVpcEndpoints` reports the endpoint as `deleting` until then, and deleting it again succeeds. If the change fails, the endpoint comes back as `failed` and can be deleted again. |
| CreateVpcEndpointServiceConfiguration | Creates a PrivateLink endpoint service backed by existing network or gateway load balancers, `Available` at once, with `ClientToken` replay and `vpc-endpoint-service` tags. `AcceptanceRequired` defaults to `true`. A `PrivateDnsName` is reported `pendingVerification`; no verification runs. |
| DescribeVpcEndpointServiceConfigurations | Lists the account's endpoint services in the region, filtered by `service-id`, `service-name`, `service-state`, `supported-ip-address-types` or tags, with pagination. |
| ModifyVpcEndpointServiceConfiguration | Changes acceptance, private DNS name, load balancers, IP address types and supported regions. |
| ModifyVpcEndpointServicePayerResponsibility | Records that the service owner pays for the endpoints (`ServiceOwner`). |
| DeleteVpcEndpointServiceConfigurations | Deletes endpoint services and their tags, listing unknown IDs under `unsuccessful`. |
| DescribeVpcEndpointServicePermissions | Lists the principals recorded as allowed on an endpoint service. |
| ModifyVpcEndpointServicePermissions | Records or removes allowed principals (`*`, or an account root, user, role or organizational unit ARN). |
| CreateDefaultVpc | Makes the default VPC of the region again after it was deleted, with new IDs and the resources listed under [Default Resources](#default-resources): a default subnet in each zone, the default security group and network ACL, and an attached internet gateway with a route to it in the main route table. While there is a default VPC it is refused with `DefaultVpcAlreadyExists`. |
| AssociateVpcCidrBlock | Adds a secondary CIDR block association to a VPC, of the requested block or of [one out of an IPAM pool](#ipam), and a route with the new block as destination and the local target to every route table of the VPC (an IPv6 block, Amazon-provided or out of an IPAM pool, gets one for its IPv6 destination). An IPv4 block the same as or larger than the destination CIDR range of a route in any of the VPC's route tables is refused with `InvalidVpc.Range`, as the VPC user guide requires (the error code and text are not checked against AWS); a smaller block is accepted unless it lies inside a block the VPC holds, which the guide forbids too ("must not overlap with any existing CIDR block that's associated with the VPC") and which is refused with `InvalidVpc.Range` as well, its code likewise unchecked. Routes of other VPCs are not looked at, and neither are routes to a prefix list, for which the guide names no rule. |
| DisassociateVpcCidrBlock | Removes a secondary CIDR block association from a VPC, and the local route of that block from every route table of the VPC; a route the user created stays. A block, IPv4 or IPv6, that still has a subnet in it is refused with `DependencyViolation`, as the EC2 reference requires ("You must detach or delete all gateways and resources that are associated with the CIDR block before you can disassociate it"; the error text is not checked against AWS). Other resources that use the block are not looked at. |

Endpoint services are configuration only: no traffic is forwarded, other accounts cannot discover
them, endpoint connections (`DescribeVpcEndpointConnections`, `AcceptVpcEndpointConnections`,
`RejectVpcEndpointConnections`) are not served, and deleting a load balancer an endpoint service uses is
not refused.

With IAM enforcement on, an `available` gateway endpoint for S3 or DynamoDB routes the requests of the instances in
the subnets of its route tables: such a request carries the endpoint's condition keys (`aws:SourceVpce`,
`aws:SourceVpc` and the rest) instead of `aws:SourceIp`, and the endpoint's `PolicyDocument` decides beside the
caller's policies. See [VPC gateway endpoints](iam.md#vpc-gateway-endpoints).

### Subnets

| Action | Description |
|--------|-------------|
| CreateSubnet | Creates a subnet in a VPC, with the requested blocks or with [blocks out of IPAM pools](#ipam) (`Ipv4IpamPoolId`, `Ipv4NetmaskLength`, `Ipv6IpamPoolId`, `Ipv6NetmaskLength`). `DryRun=true` is answered with `DryRunOperation` and creates nothing. A tag specification error or a missing `VpcId` or VPC keeps its own error; the CIDR block, zone, IPv6 block and overlap with other subnets are checked only without `DryRun`. |
| DescribeSubnets | Lists or returns stored subnets. The `default-for-az` filter and its `defaultForAz` alias select default or non-default subnets, and `vpcId` and `mapPublicIpOnLaunch` stand for `vpc-id` and `map-public-ip-on-launch` as on AWS; values are ORed and separate filters are ANDed. Every other documented filter name is answered from the subnet's own response, and a name DescribeSubnets does not document is refused with `InvalidParameterValue`; `customer-owned-ipv4-pool`, `enable-lni-at-device-index` and `outpost-arn` match no subnet, and `ipv6-native` matches `false` only, because no subnet carries them. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. |
| DeleteSubnet | Deletes a subnet from the local EC2 store. Fails with `DependencyViolation` while the subnet still has a transit gateway attachment, an Elastic Load Balancing v2 load balancer, or anything holding a network interface in it: an instance that is not terminated, a NAT gateway that is not deleted or failed, a standalone network interface, an interface endpoint, or a Lambda function or published version whose `VpcConfig` names the subnet. `DryRun=true` naming a well-formed id is answered with `DryRunOperation` before the subnet is looked up, as AWS answers it (measured), so one that doesn't exist or is in use gets it too. |
| ModifySubnetAttribute | Updates supported subnet attributes. |
| AssociateSubnetCidrBlock | Associates an IPv6 block with a subnet that has none; it is `associated` at once. The block must lie in one of the VPC's IPv6 blocks and have a [prefix length](https://docs.aws.amazon.com/vpc/latest/userguide/subnet-associate-ipv6-cidr.html) from /44 to /64 in steps of 4 (`InvalidSubnet.Range`), and overlap no other subnet's (`InvalidSubnet.Conflict`). A second block is refused with `InvalidParameterValue`. `Ipv6IpamPoolId` takes the block [out of an IPAM pool](#ipam). |
| DisassociateSubnetCidrBlock | Takes the IPv6 block from its subnet. Fails with `DependencyViolation` while a network interface in the subnet, or an interface endpoint's configuration, has an address in it, or a CIDR reservation of the subnet is in it. |
| CreateSubnetCidrReservation | Reserves an IPv4 or IPv6 range of a subnet (see [Subnet CIDR reservations](#subnet-cidr-reservations)), kept in canonical form. `ReservationType` is `prefix` or `explicit`. A range outside the subnet's blocks, or overlapping another reservation of the subnet, is refused with `InvalidParameterValue`. |
| GetSubnetCidrReservations | Lists a subnet's reservations, IPv4 and IPv6 apart, in pages of `MaxResults` (5 to 1000), with the documented filters `reservationType`, `subnet-id`, `tag:<key>` and `tag-key`. |
| DeleteSubnetCidrReservation | Deletes a reservation and returns it. An unknown one fails with `InvalidSubnetCidrReservationID.NotFound`. |

#### Subnet CIDR reservations

[AWS assigns no address of a reserved range](https://docs.aws.amazon.com/vpc/latest/userguide/subnet-cidr-reservation.html)
by itself, and neither does Floci: a network interface, an instance, a NAT gateway or an interface endpoint gets one
only when the request names it. The prefixes that a network interface gets by number, and the /28 ones that EKS nodes take for their pods, come from a `prefix` reservation or from outside of any,
not from an `explicit` one. A `prefix` reservation lowers the subnet's `AvailableIpAddressCount` at once, an `explicit`
one as its addresses are assigned. Addresses in use stay when their range is reserved, and a reservation goes with its
subnet.

#### Prefixes of network interfaces

A network interface can hold [prefixes](https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/ec2-prefix-eni.html), whole
blocks of its subnet's addresses: IPv4 ones of `/28` and IPv6 ones of `/80`. `CreateNetworkInterface`,
`RunInstances`, `AssignPrivateIpAddresses` and `AssignIpv6Addresses` give it named ones or a number of free ones. A prefix counts as one
address of the interface, whose limit goes by its instance's type, and all its addresses count as used in the subnet.

- A prefix of another size or outside the subnet answers `InvalidParameterValue`, one that overlaps another prefix, an
  address in use or an address AWS reserves `InvalidIPAddress.InUse`. When the subnet has too few free blocks, a number
  of prefixes answers `InsufficientCidrBlocks` and none is given.
- `CreateNetworkInterface` and `RunInstances` refuse prefixes together with addresses of their family (`InvalidParameterCombination`);
  `PrivateIpAddress` may name the primary address.
- `DescribeNetworkInterfaces`, `DescribeInstances` and the instance metadata list them. They are only recorded: the
  instance's container answers on none of their addresses, and an Elastic IP cannot be associated with one. AWS supports
  prefixes on Nitro-based instances only, which Floci does not check.

#### Subnets shared through RAM

A subnet that its owner shares through [RAM](ram.md) with an account in the same AWS Organization (an organization
share, with sharing enabled) is [usable by that account](https://docs.aws.amazon.com/vpc/latest/userguide/vpc-sharing.html).
A subnet of a default VPC is never shared.

- **Describe:** `DescribeSubnets` and `DescribeVpcs` list the shared subnet and its VPC next to the account's own, with
  the owner's account as `OwnerId` and the owner's ARN. Tags are not shared and read empty. `DescribeRouteTables`,
  `DescribeNetworkAcls`, `DescribeInternetGateways` and `DescribeDhcpOptions` list, next to the account's own, the
  owner's route tables and network ACLs of the shared VPC, the internet gateway attached to it and the DHCP option set
  it uses (also by ID), each with the owner's account as `OwnerId` and no tags; the routes of a table read as the owner
  sees them. These are reads: a change to one, such as `CreateRoute` or `DeleteNetworkAcl`, is answered as for an ID
  the account has none of. They stop being listed once the share has ended. Egress-only and NAT gateways, endpoints
  and the rest of the VPC are described in the owner's account only.
- **Launch:** `RunInstances` takes the shared subnet, with the participant's own security groups in that VPC (a
  participant makes them with `CreateSecurityGroup` and the shared VPC's ID). The instance, its network interface and
  its groups belong to the participant; the subnet's addresses are shared, so an address another account holds is not
  given out again. The VPC's default group and the owner's other groups are not usable, so a launch with no group
  fails with `InvalidGroup.NotFound`; this error code is not confirmed against AWS. A launch gives an instance its
  primary interface alone there: a second interface, or secondary addresses, IPv6 addresses or prefixes on the primary
  one, fail with `InvalidSubnetID.NotFound` and leave nothing behind: only the account's own subnets take them.
- **Network interfaces:** `CreateNetworkInterface` makes one in the shared subnet, with the participant's own security
  groups in that VPC and an address of the subnet no other account's interface holds; a call with no group fails
  with `InvalidGroup.NotFound` (the code is not confirmed against AWS), and one naming a group of the owner's with
  `InvalidSecurityGroupID.NotFound`, as for any group the account does not have. The interface is the
  participant's: it takes `AssignPrivateIpAddresses`, modification, attachment and deletion as one in its own subnets
  does, and an instance of the participant launches on it. It gets no IPv6 address or prefix, and asking for one is
  `InvalidParameterValue`, as Floci does not track which IPv6 addresses accounts hold in a shared subnet. Once the
  share has ended the interface keeps working: `AssignPrivateIpAddresses`, `UnassignPrivateIpAddresses` and the
  deletion still answer, with addresses of the subnet; only a new interface or instance needs the share.
- **Tasks and endpoints:** what makes an interface for the participant through the same call takes a shared subnet the
  same way, with the groups the request names. An ECS task on the `awsvpc` network mode does (a `RunTask` naming
  no group fails with `InvalidParameterException`, as the group lookup fails), and so does a Route 53 Resolver
  endpoint. Floci's tests cover the task only. An interface a service makes for itself under its own allocation
  token, for a Classic Load Balancer or a SageMaker notebook, takes the account's own subnets only.
- **Lambda functions and load balancers:** a function with a `VpcConfig` (`CreateFunction`,
  `UpdateFunctionConfiguration`) and an ELBv2 load balancer (`CreateLoadBalancer`, `SetSubnets`) take a shared subnet.
  The function or load balancer belongs to the participant, and so do the interfaces Floci makes for it, through the
  call above and with the same address rules. The security groups are the participant's own in that VPC, as for an
  instance: the owner's groups and the VPC's default group are refused, as a group that does not exist for a function
  (`InvalidParameterValueException`) and as invalid for a load balancer (`InvalidConfigurationRequest`). A load
  balancer in a shared subnet takes no IPv6 address and no private address a request names for it
  (`InvalidConfigurationRequest`), because the subnet's addresses belong to its owner. A subnet that is not shared with
  the account is `SubnetNotFound` for a load balancer and "One or more subnet IDs in VpcConfig do not exist" for a
  function. The owner's `DeleteSubnet` fails with `DependencyViolation` while a function or load balancer of a
  participant names the subnet, also once the share has ended; this answer is inferred from the AWS documentation and
  not confirmed against AWS. When the share ends the function and the load balancer keep working and can be changed in
  other ways, and a new one, or a call that names the subnet again, is refused as for a subnet that does not exist.
  With VPC networks enabled a load balancer with no security group cannot make its interface in a shared subnet and
  ends in the state `failed`; this follows the interface call and is not run in Floci's tests, which have no Docker.
- **Owner:** the owner cannot delete the subnet or the VPC while a participant holds a network interface or a group in
  them, with `DependencyViolation`, and this also holds once the share has ended: what a participant launched keeps
  running. The owner [can describe](https://docs.aws.amazon.com/vpc/latest/userguide/vpc-share-limitations.html) the
  network interfaces participants hold in its shared subnets (`DescribeNetworkInterfaces`, by ID or filter) and the
  security groups they made in its VPC (`DescribeSecurityGroups`), each with the participant as `OwnerId` and no tags,
  which a participant does not share; they stay listed once the share has ended, as they stay in the subnet. An
  interface a participant holds in its own VPC, or in a VPC of its owner that is not shared with it, stays out. Nothing
  else is the owner's to work with: a write on one of them, such as `DeleteNetworkInterface`, `CreateTags` or
  `AuthorizeSecurityGroupIngress`, is answered as for an ID the owner has none of, and `DescribeInstances` and
  `DescribeSecurityGroupRules` do not list what the participant has in the shared subnet. Whatever IAM enforcement
  reads of an interface or group is unchanged.
- **IAM:** with enforcement on, the shared subnet and its VPC are named by the owner's ARN in `Resource`, and the
  `ec2:Subnet` and `ec2:Vpc` keys of what a launch uses or makes (the interface, and the group in the shared VPC) hold
  the owner's ARNs. The keys of the shared VPC itself, such as `ec2:ResourceTag/<key>` and `ec2:Vpc`, are read in the
  owner's account. A Deny written with the owner's ARN is met, and an Allow needs it.
- **Not done yet:** a container started for an instance is not attached to the owner's Docker
  network, and with security groups enforced it does not start, and the same holds, by reading the code and not by a
  run, for a participant's Lambda function and load balancer when VPC networks are enabled (an invoke of the function
  fails, the load balancer ends `failed`); automatic IPv6 addresses in a shared subnet; fleets, EFS, EKS, Client VPN
  and the other services that take subnets by id take the account's own subnets only.

### Security Groups

Each VPC's default security group starts with inbound access from members of
that same group on all protocols and ports, plus outbound IPv4 access.
`DescribeSecurityGroupRules` exposes both rules. Revoking the inbound rule
keeps it removed; ordinary named security groups start with no inbound rules.

With IAM enforcement enabled, ingress and egress authorization and revocation
requests carrying `GroupId` check that group's ARN, including its account,
region and partition. Referenced peer groups and prefix lists do not replace
the target group. `CreateTags` and `DeleteTags` also check each named group's
ARN; a mixed request requires permission for every resource before changing
any tags. Scoped grants and explicit denies both apply. Group-name-only
requests, describe calls and other group operations retain their existing
unscoped evaluation.

New security groups in a VPC with an IPv6 CIDR block include the default `::/0`
outbound rule alongside `0.0.0.0/0`. Associating the first IPv6 CIDR block also
adds IPv6 outbound access to existing groups whose outbound permissions still
consist only of the original IPv4 rule; groups with customized outbound
permissions retain them. Both `DescribeSecurityGroups` and
`DescribeSecurityGroupRules` expose the added rules.

`AssociateSecurityGroupVpc` lets network interfaces, instances and endpoints of
[another VPC of the account in the same Region](https://docs.aws.amazon.com/vpc/latest/userguide/security-group-assoc.html)
have a group. Its rules apply there as in its own VPC: one that references a
group admits members in the VPC of the interface it protects, not those in the
group's other VPCs. Lambda, ElastiCache, EMR Studio, Transfer Family and Client
VPN take only groups made in their VPC; AWS's list of services that support
associations names none of them. A VPC shared by another account can't be
associated; it is not found by this call (see
[Subnets shared through RAM](#subnets-shared-through-ram)).

| Action | Description |
|--------|-------------|
| CreateSecurityGroup | Creates a security group in a VPC, the default VPC when `VpcId` is absent or empty. `DryRun=true` is answered with `DryRunOperation` and creates nothing. A tag specification error or a missing `GroupName`, `GroupDescription` or VPC keeps its own error; a taken group name is checked only without `DryRun`, and in any case of its letters. `default`, a name that starts with `sg-` (but not one a stack made up), one of more than 255 characters and characters that AWS doesn't take in a name or description are `InvalidParameterValue`. `MaxRules` sets the group's own rule limit, which the quota checks use in place of the configured rules-per-group quota; it must be an integer from 1 to 1000, the maximum the CloudFormation schema gives it, and anything else is refused before the group is created. The asynchronous `MaxRulesUpdate` status that AWS reports while a limit changes is not emulated. |
| DescribeSecurityGroups | Lists or returns stored security groups, each with its `securityGroupArn` and, where the group has one, its `maxRules`. Every documented filter name is answered from the group: `owner-id`, and the nine `ip-permission.*` and nine `egress.ip-permission.*` names, which match a group when any one of its inbound or outbound rules matches. A name DescribeSecurityGroups does not document is refused with `InvalidParameterValue`. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. |
| DeleteSecurityGroup | Deletes a group and its rules by ID, or by name within the account and region's default VPC. Name lookup reports `VPCIdNotSpecified` when no default VPC exists. Default groups cannot be deleted. Existing network-interface, active-instance and other same-VPC group references report `DependencyViolation`, and so do an association with another VPC, the groups of a Client VPN endpoint with an associated subnet and those of a DocumentDB cluster; self-references do not prevent deletion. `DryRun` reports `DryRunOperation` without deleting the group or rules. Blank or malformed boolean values are rejected before deletion. |
| AuthorizeSecurityGroupIngress | Adds inbound permissions for IPv4/IPv6 ranges, referenced groups or prefix lists. Stores one rule per source and canonicalizes CIDRs. An equivalent existing rule returns `InvalidPermission.Duplicate`, and a rule named twice within the request `InvalidParameterValue`, before any rule is written. The same code refuses a TCP or UDP port that is missing or not from 0 to 65535, a range in reverse, and an ICMP or ICMPv6 type or code that is missing or not from 0 to 255 (`-1` is every one; ICMPv6 with neither is every type and code). The legacy top-level form reads as AWS does: `IpProtocol`, `FromPort`, `ToPort` and `CidrIp` name one permission; a protocol without a block changes nothing and succeeds; a block without a protocol is `InvalidParameterValue`; `SourceSecurityGroupName` alone, with or without `SourceSecurityGroupOwnerId`, is TCP and UDP 1-65535 and all ICMP from that group; and `IpProtocol` together with `IpPermissions` is `InvalidParameterCombination`. The target is `GroupId`, or `GroupName` for a group in the default VPC (a `GroupId` wins); an unknown name is `InvalidGroup.NotFound`, and a DryRun naming a group only is answered with `DryRunOperation` before the name is looked up. Descriptions do not distinguish permissions. |
| AuthorizeSecurityGroupEgress | Adds outbound permissions, with the same source types as the inbound call. The legacy top-level `CidrIp` is refused with `UnknownParameter`, as AWS refuses it, and so is `GroupName`: only `GroupId` names the target of an egress rule. |
| RevokeSecurityGroupIngress | Removes only the named sources at the selected protocol and ports. Equivalent CIDRs and protocol numbers/names match (`6` is `tcp`); all-traffic (`-1`) ignores ports. For a group in the default VPC, a permission that names a held source and an unknown one revokes the held source and lists only the unknown one in `UnknownIpPermissions`. For a group in another VPC, a request naming a source the group lacks is refused with `InvalidPermission.NotFound` and revokes nothing, the rules it names by ID included. A permission without a source removes nothing and answers 200 with no `UnknownIpPermissions`; a request with neither `IpPermissions` nor `SecurityGroupRuleId` is `MissingParameter`. The legacy top-level form reads as AWS does: `IpProtocol`, `FromPort`, `ToPort` and `CidrIp` name one permission; a protocol without a block changes nothing and succeeds; a block without a protocol is `InvalidParameterValue`; `SourceSecurityGroupName` alone, with or without `SourceSecurityGroupOwnerId`, is TCP and UDP 1-65535 and all ICMP from that group; and `IpProtocol` together with `IpPermissions` is `InvalidParameterCombination`. `DryRun=true` is answered with `DryRunOperation` once the group exists, before its rules are matched, as AWS answers it (measured). |
| RevokeSecurityGroupEgress | Removes outbound permissions, matched and refused the same way as in the inbound call. The legacy top-level `CidrIp` is refused with `UnknownParameter`. `DryRun=true` naming a well-formed id is answered with `DryRunOperation` before the group is looked up, as AWS answers it (measured). |
| AssociateSecurityGroupVpc | Lets a security group be used in another VPC. The call answers `associating`, and the association is in effect at once. Refused for a `default` group and for the default VPC (`InvalidParameterValue`), and for a VPC the group is in or associated with already (`Resource.AlreadyAssociated`). |
| DisassociateSecurityGroupVpc | Ends an association; the call answers `disassociating`, and the association is gone at once. Refused with `DependencyViolation` while a network interface, an active instance or an endpoint in that VPC has the group, and with `InvalidAssociationID.NotFound` when there is no such association. |
| DescribeSecurityGroupVpcAssociations | Lists the associations, each `associated`, by the `group-id`, `group-owner-id`, `state`, `vpc-id` and `vpc-owner-id` filters and in pages of 5 to 1000. |
| GetSecurityGroupsForVpc | Lists the security groups made in one VPC or associated with it. The documented filters are `description`, `group-id`, `group-name`, `owner-id` and `primary-vpc-id`; the tag filters are answered too, and a name outside them is refused with `InvalidParameterValue`. `DryRun=true` is answered with `DryRunOperation` once the VPC is found, as AWS looks it up first. |
| DescribeSecurityGroupRules | Lists stored security group rules, by `SecurityGroupRuleId.N` and by the `group-id`, `security-group-rule-id`, `tag-key` and `tag:<key>` filters, which narrow the rules together. A name AWS does not document is refused with `InvalidParameterValue` instead of listing every rule, and a filter with no values matches nothing. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. |
| ModifySecurityGroupRules | Changes rules in place, each under its ID and with its tags, and applies the change to running resources like an authorized or revoked rule. An update that names a protocol, a port or a source describes the whole rule: it needs [exactly one source, of the type the rule has](https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_SecurityGroupRuleRequest.html), and a description that it leaves out is removed. It is checked like an authorized rule, so an unknown protocol, a missing port range, a port that can't exist, an unknown group or prefix list and a rule the group already has are refused. An update with a description alone changes only that. Either all updates of a request are applied or none, and every rule must belong to the requested group. |
| ModifySecurityGroupAttribute | Sets `MaxRules`, the group's own limit on its inbound or outbound rules, which the rule quota checks use in place of the account quota. It must be an integer from 1 to 1000, the maximum the CloudFormation schema gives it, and must differ from the group's current value; the group may not hold more rules on one side than the new value. AWS's update is asynchronous and returns `modify-in-progress`; Floci applies it at once. AWS's `IncorrectState` and network-interface quota refusals are not emulated. `DryRun` is answered with `DryRunOperation` after these checks, and changes nothing. |
| ResetSecurityGroupAttribute | Clears the group's `MaxRules` so the account quota applies again. `Attribute` must be `maxRules`. The group may not hold more rules on one side than the account quota. AWS's reset is asynchronous; Floci applies it at once. `DryRun` is answered with `DryRunOperation` after these checks, and changes nothing. |
| UpdateSecurityGroupRuleDescriptionsIngress | Updates or clears descriptions by rule ID or permission source, keeping rule IDs and tags. Updates both describe views. The selected group, direction, account and region must match. Supports default-VPC group names and `DryRun`. |
| UpdateSecurityGroupRuleDescriptionsEgress | Updates outbound rule descriptions with the same selectors and validation as the inbound call. |

### Key Pairs

`ImportKeyPair` takes the key types and formats AWS documents: an RSA or ED25519 key as an OpenSSH
public key line, and an RSA key also as an RFC 4716 file or as base64 DER, bare or in PEM armour.
AWS lists 1024, 2048 and 4096 bits as the supported RSA lengths but imports others too, such as
8192 bits; Floci takes any length from 1024 to 16384 bits, the range OpenSSH reads, which also
covers ssh-keygen's default of 3072. A DSA, ECDSA, security-key or certificate key, a key line
whose blob is incomplete, has bytes after its key or declares another type, and material holding
more than one key line are refused with `InvalidKey.Format`. The key is stored as one OpenSSH line,
which is what `RunInstances` copies into `authorized_keys`. `CreateKeyPair` and `ImportKeyPair`
take a `KeyName` of up to 255 ASCII characters with no leading or trailing space; a missing or
blank one is `MissingParameter`, and they answer any other with `InvalidParameterValue`. Either
action refuses a name that a key pair in the account and region already has with
`InvalidKeyPair.Duplicate`, and of two that ask for a free name at the same moment, one stores its
key pair and the other gets that error.

`DescribeKeyPairs` returns each key pair's `keyType` and `createTime`. It filters by `key-pair-id`,
`key-name`, `fingerprint`, `tag-key` and `tag:<key>`, as AWS documents, and also by `key-type`,
which AWS does not document; `*` and `?` are wildcards. Filters are ANDed, a repeated name
included, and the values of one filter are ORed. Any other filter name is `InvalidParameterValue`.
It omits the public key unless `IncludePublicKey=true`, read as `true` or `false` in any case and
as `false` when empty or blank; any other value is `InvalidParameterValue`. When requested, it
returns the OpenSSH public key with the key-pair name as its comment, whatever comment the key was
imported with; a name holding a control character, such as a line break, is left off. It never
returns private key material.

A key pair saved by an earlier version of Floci is described from what it stored. It has no
`createTime`, and its `keyType` is read from the stored public key, created or imported, and is
`rsa` for a created key pair saved before Floci kept its public key; it is left out when imported
material would not import now or cannot be read. Its imported material is kept as it was given,
and is what `RunInstances` copies into `authorized_keys`. Material that is not exactly one whole OpenSSH public key is described without
one: PEM, DER or RFC 4716 text, material of more than one line, a line whose blob lacks a field its
type requires (such as an `ssh-rsa` blob with no modulus), has bytes after its key or declares a
different type than the line names, and a key of any type but `ssh-rsa`, `ssh-ed25519`,
`ecdsa-sha2-nistp256`, `ecdsa-sha2-nistp384`, `ecdsa-sha2-nistp521`, `sk-ssh-ed25519@openssh.com`
and `sk-ecdsa-sha2-nistp256@openssh.com`.

| Action | Description |
|--------|-------------|
| CreateKeyPair | Creates an RSA or ED25519 key pair and returns its private key as PEM or as a PuTTY `.ppk` file, with `key-pair` tags from `TagSpecification` returned in `tagSet`. |
| DescribeKeyPairs | Lists or returns stored key pairs. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. |
| DeleteKeyPair | Deletes a key pair from the local EC2 store. `DryRun=true` is answered with `DryRunOperation` and deletes nothing. |
| ImportKeyPair | Imports a public key as a local key pair, with `key-pair` tags from `TagSpecification` returned in `tagSet`. `DryRun=true` is answered with `DryRunOperation` and changes nothing once the tags are valid; as on AWS, base64 material that isn't a key is answered `DryRunOperation`. A request without `PublicKeyMaterial`, or with material that isn't base64, is still refused. |

`CreateKeyPair` creates a 2048-bit RSA key unless `KeyType=ed25519` asks for an ED25519 key, and
returns its private key as PEM unless `KeyFormat=ppk` asks for a PuTTY key file, in the forms AWS
returns: the PKCS#1 `BEGIN RSA PRIVATE KEY` block for an RSA key, OpenSSH's own
`BEGIN OPENSSH PRIVATE KEY` format for an ED25519 key, and for `ppk` PuTTY's version 2 format,
unencrypted, with the key pair's name as its comment. The fingerprint follows the key's type rather
than its format: the SHA-1 of the DER private key for RSA, as colon-separated hex, and the base64
SHA-256 of the public key for ED25519, with the `=` padding that `ssh-keygen -l` leaves off. Any other
`KeyType` or `KeyFormat` is `InvalidParameterValue`, and nothing is created. `DryRun=true` is answered
with `DryRunOperation` before any of these checks, and creates nothing either.

### AMIs

| Action | Description |
|--------|-------------|
| DescribeImages | Returns AMI metadata known to the local EC2 service. Every documented filter name is answered from the image, except `boot-mode`, `ena-support`, `free-tier-eligible`, `image-allowed`, `image-watermark.*`, `instance-type-specification.*`, `kernel-id`, `owner-organization-path`, `product-code`, `product-code.type`, `public-ssm-parameter-name`, `ramdisk-id`, `scan-result.*`, `sriov-net-support`, `state-reason-code` and `state-reason-message`, which match nothing because no image here records them; a filter with no values matches nothing, and a name the call does not document is refused with `InvalidParameterValue`. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. |
| CreateImage | Captures an instance as a new AMI. Reboots the source unless `NoReboot=true`; a request without a `Name`, or with one another image holds, is refused before the reboot, so the instance keeps running. If another `CreateImage`, `RegisterImage` or `CopyImage` takes the name after that check, `CreateImage` itself still fails with `InvalidAMIName.Duplicate`, after the reboot. Applies `image` and `snapshot` tags from `TagSpecification` to the AMI and its new snapshots. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `InstanceId` and `Name` are given and the tags are valid; as on AWS, the instance isn't looked up first. |
| RegisterImage | Registers an AMI from supplied metadata and block device mappings, with `image` tags from `TagSpecification`. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `Name` is given; as on AWS, nothing else is checked first. A mapping's snapshot that does not exist is created with the AMI. AWS [documents](https://docs.aws.amazon.com/ec2/latest/devguide/errors-overview.html) `InvalidSnapshot.NotFound` for a snapshot that does not exist, without saying whether `RegisterImage` returns it. |
| CopyImage | Copies an AMI from `SourceRegion` into the request's region as a new AMI the caller owns, applying `image` and `snapshot` tags from `TagSpecification` to the copy and its new snapshots. By default the source's tags are not copied. With `CopyImageTags=true` the copy also gets the caller's tags on the source AMI's own id, without its `aws:` system tags; tags put on a catalog alias such as `ami-amazonlinux2` stay behind. When a `TagSpecification` tag has the same key as a copied one, Floci keeps the `TagSpecification` value, and the copied and specified tags together may not exceed 50 (`TagLimitExceeded`, and nothing is created). `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `Name`, `SourceImageId` and `SourceRegion` are given; as on AWS, the source image isn't looked up first. |
| DeregisterImage | Deregisters an AMI. Its snapshots are kept unless `DeleteAssociatedSnapshots=true`, and a snapshot another AMI still uses is kept either way. |

`RegisterImage` accepts optional `image` tag specifications. Those tags appear in
`DescribeImages` and its tag filters; unsupported tag resource types are rejected
before the AMI is registered.

Every resource EC2 creates is owned by the account the request resolves to, the same account
[STS](sts.md) reports for those credentials, and that account is what `ownerId` and the resource ARN
carry. So `DescribeImages` with `--owners <your account id>` matches the AMIs that account
registered, and `--owners self` resolves to the same account. This is what lets a Terraform
`aws_ami` data source pin `owners` to the account under test instead of the emulator's default
`000000000000`. The `amazon` and `aws-marketplace` aliases still resolve to the AWS-owned accounts
that publish those images.

`DescribeImages` reports where an AMI came from. An AMI made by `CreateImage` reports the instance
it captured as `SourceInstanceId`, and the AMI that instance was launched from, with its region, as
`SourceImageId` and `SourceImageRegion`. An AMI made by `CopyImage` reports the AMI it copied and
that AMI's region, and no instance. Each names its immediate source by AMI ID, even when the
instance was launched, or the copy requested, with a catalog alias such as `ami-amazonlinux2`, and
keeps naming it after the source is deregistered. AMIs made by `RegisterImage`, catalog AMIs and
AMIs saved by an earlier Floci version report none. The `source-image-id`, `source-image-region` and
`source-instance-id` filters match these fields, and `source-image-id` also takes a catalog alias,
as `image-id` does.

### Tags

| Action | Description |
|--------|-------------|
| CreateTags | Adds tags to supported EC2 resources. |
| DeleteTags | Removes tags from supported EC2 resources. |
| DescribeTags | Lists tags stored for EC2 resources. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. |

Tags are regional, like the resources they label: `DescribeTags` lists only the tags of resources
in the request's region, and a tag set in one region is not visible from another. Each result
carries the resource's `resourceType` (`image`, `volume`, `snapshot`, `network-acl`,
`vpc-peering-connection` and `spot-instances-request` included). Tags given when a volume or a
VPC peering connection is created are listed like any other tag, and `DescribeVolumes`,
`DescribeSnapshots` and `DescribeSpotInstanceRequests` show later `CreateTags` and `DeleteTags`
changes. Each side of a VPC peering connection sees the tags set in its own account and region.
A resource's tags go with it: deleting a volume, a snapshot or a peering connection, or the
removal of a terminated instance, removes its tags. On upgrade, tags stored by an older Floci
version are moved under their resource's region at startup. Tags on a catalog AMI move to the
default region, and tags on an EKS node instance move to the node's region once the node is
restored; any other tag whose resource no longer exists is dropped.

`CreateTags` and `DeleteTags` require at least one resource id (`MissingParameter`) and reject an
id that is not a known EC2 resource prefix followed by 8 or more hex digits or, for fleets, a UUID
(`InvalidID`). `CreateTags` also
checks each resource exists in the request's region and answers with that type's own error
(`InvalidVpcID.NotFound`, `InvalidInstanceID.NotFound`, ...); a well-formed id of a type Floci does
not model is tagged as given. A resource takes at most 50 user tags (`TagLimitExceeded`; tags with
the `aws:` prefix do not count), keys up to 128 and values up to 256 Unicode characters
(`InvalidParameterValue`). A request that fails changes no resource's tags.

`DescribeTags` takes the `key`, `value`, `resource-id`, `resource-type` and `tag:<key>` filters.
`tag:Owner` with the value `TeamA` is the same as a `key` filter of `Owner` and a `value` filter
of `TeamA`, so it lists that one tag. Filter values take the `*` and `?` wildcards, the values of
one filter are ORed, and separate filters, including two with the same name, are ANDed. A filter
with no values matches no tag, and a filter name AWS does not document is refused with
`InvalidParameterValue` instead of matching every tag. `MaxResults` (5 to 1000, `InvalidMaxResults` otherwise) pages the
result with `NextToken`, which is absent on the last page; the AWS SDK paginators work as is.
Results are ordered by resource id, so pages stay stable while no tags change.

Public tag mutations reject keys beginning with `aws:` regardless of ASCII case.
An empty `DeleteTags` tag list removes user tags and preserves AWS-managed tags.
CloudFormation tag updates and rollbacks likewise leave AWS-managed tags intact.
Instance and security-group templates validate desired tags before changing resource properties
or deleting old tags. Volume and Spot request creation also reject reserved keys before allocation.
Nested launch-template tags follow AWS's case-sensitive check: `aws:` is rejected with
`InvalidTagKey.Malformed`, while `AWS:` and mixed-case prefixes can be stored in template versions.

### Internet Gateways

| Action | Description |
|--------|-------------|
| CreateInternetGateway | Creates an internet gateway. |
| DescribeInternetGateways | Lists or returns stored internet gateways. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. Every documented filter name is answered from what the gateway stores (`attachment.state`, `attachment.vpc-id`, `internet-gateway-id`, `owner-id`, `tag:<key>`, `tag-key`); a name AWS does not document is refused with `InvalidParameterValue` instead of matching every gateway. |
| DeleteInternetGateway | Deletes an internet gateway. Fails with `DependencyViolation` while the gateway is still attached to a VPC; detach it first. `DryRun=true` is answered with `DryRunOperation` once the id is well formed, before the gateway is looked up, as AWS answers it (measured), so one that doesn't exist or is attached gets it too. |
| AttachInternetGateway | Attaches an internet gateway to a VPC. `DryRun=true` naming well-formed ids is answered with `DryRunOperation` before the gateway and the VPC are looked up, as AWS answers it (measured), so a gateway attached already or a VPC that doesn't exist gets it too. |
| DetachInternetGateway | Detaches an internet gateway from a VPC. |
| CreateEgressOnlyInternetGateway | Creates an egress-only internet gateway attached to an existing VPC (`InvalidVpcID.NotFound` otherwise). Tags are validated before the gateway is created, so a rejected tag leaves nothing behind. A retry with the same `ClientToken` returns the gateway the first call created, unchanged; the same token with a different `VpcId` or different `TagSpecification` tags fails with `IdempotentParameterMismatch`. `DryRun=true` is answered with `DryRunOperation` once the tags are valid, before the VPC is looked up, as AWS answers it: an unknown or empty `VpcId` still gets it, and nothing is created. |
| DescribeEgressOnlyInternetGateways | Lists stored egress-only internet gateways, filtered by ID and by the `egress-only-internet-gateway-id`, `attachment.vpc-id`, `attachment.state` and tag filters. An unknown ID returns an empty set, as AWS does. `MaxResults` (5 to 255) pages the results, ordered by ID, with `NextToken`. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. |
| DeleteEgressOnlyInternetGateway | Deletes an egress-only internet gateway; an unknown ID fails with `InvalidGatewayID.NotFound`. Routes that targeted it stay in their route tables with state `blackhole`. `DryRun=true` is answered with `DryRunOperation` before the gateway is looked up, as AWS answers it: an unknown one still gets it, and the gateway stays. |

### Route Tables

| Action | Description |
|--------|-------------|
| CreateRouteTable | Creates a route table in a VPC, with a local route for each IPv4 block of the VPC and one for its IPv6 block, if it has one. |
| DescribeRouteTables | Lists or returns stored route tables. `DryRun=true` is answered with `DryRunOperation` before any id is looked up, so a well-formed id that names nothing still gets it. Every documented filter name is answered from what the table stores: the `association.*` names from its associations, the `route.*` names from its routes (`route.origin` from how the route was added, `route.state` as `DescribeRouteTables` reports it), `owner-id`, `route-table-id`, `vpc-id` and the tag names. A name AWS does not document is refused with `InvalidParameterValue` instead of matching every route table. |
| DeleteRouteTable | Deletes a route table from the local EC2 store. |
| AssociateRouteTable | Associates a route table with a subnet, or with an internet or virtual private gateway attached to its VPC (see [Gateway route tables](#gateway-route-tables)). Exactly one of `SubnetId` and `GatewayId` is needed; `PublicIpv4Pool` is not supported. A subnet has [one route table at a time](https://docs.aws.amazon.com/vpc/latest/userguide/subnet-route-tables.html): for the one it is associated with already the answer is that association, and another one is refused with `Resource.AlreadyAssociated`, as only `ReplaceRouteTableAssociation` moves the subnet. |
| ReplaceRouteTableAssociation | Gives the subnet or gateway of an association another route table of its VPC, and the association another ID; an unknown one fails with `InvalidAssociationID.NotFound`. The main association makes the other table the VPC's main one. `DryRun=true` is answered with `DryRunOperation` once both exist and are of one VPC. |
| DisassociateRouteTable | Removes a route table association. |
| CreateRoute | Adds a route to a route table. Accepts `InstanceId`, `NetworkInterfaceId`, `VpcPeeringConnectionId` and `TransitGatewayId` as targets (alongside `GatewayId`/`NatGatewayId`/`EgressOnlyInternetGatewayId`) and reports them back on `DescribeRouteTables`, which filters on `route.transit-gateway-id`. `VpcEndpointId` must name an endpoint that exists (`InvalidVpcEndpointId.NotFound` otherwise) and is reported as the route's `GatewayId`, as AWS reports a Gateway Load Balancer endpoint route; the route turns `blackhole` when the endpoint is deleted. `CarrierGatewayId`, `LocalGatewayId`, `CoreNetworkArn` and `OdbNetworkArn` are stored and reported as given, not looked up, and no traffic is routed through any of the five. NAT targets must exist in the caller's account and region. A route takes one target: an instance, a network interface, a peering connection, an egress-only internet gateway, a transit gateway, a VPC endpoint, a carrier gateway, a local gateway, a core network or an Oracle Database network (`VpcEndpointId`, `CarrierGatewayId`, `LocalGatewayId`, `CoreNetworkArn`, `OdbNetworkArn`) with another target is refused with `InvalidParameterCombination`, in AWS's wording; `GatewayId` with `NatGatewayId` alone is still accepted, as it was before (AWS refuses it). A transit gateway is accepted only while it has an `available` attachment in the route table's VPC; any other id, unknown, not attached to the VPC or with its attachment deleted, gets `InvalidTransitGatewayID.NotFound`, and a blank one `InvalidTransitGatewayID.Malformed`, as on AWS. A route to a transit gateway is `active` while that attachment is available and a `blackhole` once it is deleted, the route kept.A route the table holds already, with the same target, is answered as created and nothing changes; the same destination with another target is `RouteAlreadyExists`. A route to a block inside one of the VPC's own CIDR blocks, more specific than the local route, takes only a NAT gateway, an instance, a network interface or a Gateway Load Balancer endpoint (and a local gateway in a VPC with an Outposts subnet), as the VPC user guide lists; a transit gateway, an internet or egress-only internet gateway, a peering connection or any other target gets `InvalidParameterValue`. A destination equal to one of the VPC's blocks, a secondary IPv4 block or the IPv6 block included, is the local route's own: `CreateRoute` answers `RouteAlreadyExists` while the table holds that route, and `ReplaceRoute` takes only the targets above for it, with the local target to put it back. A route already stored is not looked at again, and a destination that is a prefix list is not checked against the VPC's blocks, the guide naming no rule for it. |
| ReplaceRoute | Replaces the target of an existing route, accepting `InstanceId`, `NetworkInterfaceId`, `VpcPeeringConnectionId`, `TransitGatewayId`, `VpcEndpointId`, `CarrierGatewayId`, `LocalGatewayId`, `CoreNetworkArn` and `OdbNetworkArn`, the transit gateway and the endpoint checked as `CreateRoute` checks them, after a dry run's `DryRunOperation`; a target the request doesn't name is cleared, and a route inside or equal to one of the VPC's own CIDR blocks is held to the targets `CreateRoute` allows it. Outside a dry run, a request naming no target, or several (`LocalTarget` counted), gets `MissingParameter` or `InvalidParameterCombination` in AWS's wording; `EgressOnlyInternetGatewayId`, which a route can't be repointed to here, named alone, gets `UnsupportedOperation`, a dry run included. |
| DeleteRoute | Removes a route from a route table. Refuses a local route, the route to each CIDR block of the VPC that `CreateRouteTable` seeds, with `InvalidParameterValue`, and reports a destination with no route as `InvalidRoute.NotFound`. `DryRun=true` is answered with `DryRunOperation` once the request names a well-formed table id and one destination, before the table is looked up, as AWS answers it (measured): a route the table doesn't hold, or the local one, gets it too. |

#### Gateway route tables

An internet or virtual private gateway takes one route table (`Resource.AlreadyAssociated` for another), which holds
what [AWS allows there](https://docs.aws.amazon.com/vpc/latest/userguide/gateway-route-tables.html): routes to
destinations inside the VPC, with the local target, a network interface (`InstanceId` stands for the instance's) or a
Gateway Load Balancer endpoint. A table with any other route, or with route propagation on, can't be associated with a
gateway, and `CreateRoute`, `ReplaceRoute` and `EnableVgwRoutePropagation` refuse to add one to a table that is, with
`InvalidParameterValue`. Detaching the gateway from the VPC ends the association.

Floci keeps the association but routes nothing by it: traffic that enters the VPC goes straight to its destination and
not through an appliance.

#### Routes inside instances

With `floci.services.ec2.vpc-route-programming` on (`FLOCI_SERVICES_EC2_VPC_ROUTE_PROGRAMMING`, `true` by default), a running instance gets the routes of its subnet's route table (the table associated with the subnet, or the VPC's main table) whose target is an instance (`InstanceId`), a network interface (`NetworkInterfaceId`) or a VPC peering connection (`VpcPeeringConnectionId`, see [Traffic between peered VPCs](#traffic-between-peered-vpcs)), in its network namespace, as an EKS cluster's server container does ([EKS: VPC route table programming](eks.md#vpc-route-table-programming)):

- **When**: at launch, before user data runs; when the instance starts again or reboots; when Floci restarts; when an instance of the VPC, which a route may go through, starts, stops or terminates, or a network interface is attached or detached; when a peering connection a route goes to is accepted or deleted; and whenever `CreateRoute`, `ReplaceRoute`, `DeleteRoute`, `AssociateRouteTable` or `DisassociateRouteTable` changes a table of its VPC. A route the table no longer has is removed.
- **How**: a short-lived container of the network helper image (`floci.network.security-group-enforcement.helper-image`) joins the instance's namespace, or its firewall helper's when security groups are enforced, with `CAP_NET_ADMIN`, and runs `ip route replace <destination> via <target address> proto 252`. Nothing is needed from the instance's image. Floci's routes carry protocol 252, so routes the guest sets itself are left alone.
- **Through a target that can't take the traffic**: a route whose target instance is pending, stopping, stopped or terminated, or whose network interface is detached or gone, is programmed as a blackhole (`ip route replace <destination> blackhole proto 252`), as AWS keeps it: the traffic is dropped, not sent around a stopped firewall or NAT instance by another route. It goes through the instance's address again once it runs.
- **Inside the VPC's own CIDR blocks, to a target Floci carries no traffic to**: a route to a NAT gateway, a Gateway Load Balancer endpoint or any other target but the ones above and the local route is programmed as a blackhole too, whether or not security groups are enforced. Instances of a VPC share its Docker network, so without the route the traffic would go straight to its destination, past the firewall the route names. Floci logs one warning for each such route, naming its table, destination and target. Associating a CIDR block with the VPC, or disassociating one, programs the routes inside it again.
- **Floci's own addresses**: a route whose destination covers an address the instance reaches Floci at (its metadata endpoint, its AWS endpoint) or its default gateway, or that is link-local, is never programmed: it would send the instance's metadata and AWS requests, role credentials among them, elsewhere. A blackhole inside the instance's own Docker network is programmed around those addresses instead, around Docker's gateway on that network and around the routers of peering connections and transit gateways, as several smaller blackholes: Docker's gateway is the first address of the VPC's block, so its first subnet holds it. A more specific route of the same table that is set keeps its range. Floci looks the names of those endpoints up outside the instance, with the host entries Docker gave its container: what is written to the instance's `/etc/hosts` or `/etc/resolv.conf` changes none of its routes. If one of those names has no address, Floci's routes through a gateway are removed and no route is set; its blackholes, which only drop traffic, are kept. If the lookup itself fails, Floci logs it and leaves the routes as they are.
- **Each program reconciles**: it reads the instance's routes as they are then and brings its namespace to them. Instances of a VPC that has had no route to an instance, a network interface or a peering connection since Floci started are left alone.
- **Not programmed**: the default route (`0.0.0.0/0`), which stays the instance's way out through Docker; routes to internet, NAT and egress-only gateways to a destination outside the VPC's own CIDR blocks, which Docker's networking already covers; routes to a Gateway Load Balancer endpoint to such a destination, whose traffic isn't inspected; a route whose target is the instance itself; and transit gateways (no transit gateway forwards packets yet) and prefix lists, which are kept as route table data only.

Transit gateway targets are also excluded from native VPC longest-prefix selection, before the routes to one block are put in order. They remain visible as route-table data without suppressing existing native internet or NAT gateway paths. Native transit-gateway packet forwarding is not implemented.

### VPC Peering Connections

| Action | Description |
|--------|-------------|
| CreateVpcPeeringConnection | Creates a peering connection between the local VPC and a peer VPC, in status `pending-acceptance`. `DryRun=true` is answered with `DryRunOperation` before either VPC is looked up, as AWS answers it: an unknown or malformed VPC, the same VPC twice, or an unknown Region still gets it, and nothing is created. |
| AcceptVpcPeeringConnection | Transitions a `pending-acceptance` connection to `active`, and gives it a router ([Traffic between peered VPCs](#traffic-between-peered-vpcs)). `DryRun=true` is answered with `DryRunOperation` once the connection is one the caller could accept, as AWS answers it after refusing an unknown connection, and it stays `pending-acceptance`. |
| DescribeVpcPeeringConnections | Lists or returns stored peering connections. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. Every documented filter name is answered from what the connection stores (the `accepter-vpc-info.*` and `requester-vpc-info.*` names, `status-code`, `status-message`, `vpc-peering-connection-id` and the tag names); `expiration-time` matches no connection, as none records one. A name AWS does not document is refused with `InvalidParameterValue` instead of matching every connection. |
| ModifyVpcPeeringConnectionOptions | Sets `allow_remote_vpc_dns_resolution` independently per side. `DryRun=true` is answered with `DryRunOperation` before the connection is looked up, as AWS answers it: an unknown or malformed connection still gets it, and nothing changes. |
| DeleteVpcPeeringConnection | Deletes a peering connection from the local EC2 store, and removes its router. `DryRun=true` is answered with `DryRunOperation` once the connection is one the caller sees, as AWS answers it after refusing an unknown connection, and it stays. |

Real AWS never auto-accepts a connection, same-account or not: every `CreateVpcPeeringConnection`
starts `pending-acceptance` and stays there until an explicit `AcceptVpcPeeringConnection`. The
`auto_accept` convenience on Terraform's `aws_vpc_peering_connection` and
`aws_vpc_peering_connection_accepter` resources is implemented by the *provider*, which simply
issues that second call itself — so this emulator does not special-case same-account peers.

A connection is stored keyed by its id alone, not `region::id` like every other EC2 resource here.
It is meaningfully addressable from both the requester's and the accepter's side, which can be a
different region (`peer_region`/`accepter_region`); region-scoped storage would leave the accepter's
`AcceptVpcPeeringConnection`/`DescribeVpcPeeringConnections` calls unable to find a connection
created under the requester's region key. `RejectVpcPeeringConnection` is not implemented — no
Gruntwork VPC-peering example exercises it (they use `auto_accept`, not manual rejection).

The accepter VPC named by `PeerVpcId` may belong to another account or region and not be modelled
in this store at all (a cross-account or "external" peer). Its `cidrBlock` is reported only when
that VPC happens to exist locally; the request still succeeds either way, and no CIDR is fabricated.

A connection's storage entry lives under whichever account's request created it, but lookups
(`AcceptVpcPeeringConnection`, `DescribeVpcPeeringConnections`, `ModifyVpcPeeringConnectionOptions`,
`DeleteVpcPeeringConnection`) resolve it across every account's partition, the same pattern used for
RAM-shared IPAM resources. `AcceptVpcPeeringConnection` additionally enforces that the caller is the
connection's accepter — reporting a connection it cannot see as absent, not as a permission error,
matching how AWS itself responds.

### VPC Endpoint Services

| Action | Description |
|--------|-------------|
| CreateVpcEndpointServiceConfiguration | Creates an endpoint service, `Available` at once, for one or more Network Load Balancers (an `Interface` service) or Gateway Load Balancers (a `GatewayLoadBalancer` service), never both. Its name is `com.amazonaws.vpce.<region>.vpce-svc-<id>` (the partition's own prefix outside `aws`), its zones are those of its load balancers, and `SupportedIpAddressType` defaults to `ipv4`. A malformed or unknown Network Load Balancer is `InvalidNetworkLoadBalancerArn.Malformed` or `.NotFound`; neither or both load balancer kinds is `InvalidParameterCombination`. `ClientToken` returns the service an earlier request with the same token created. |
| DescribeVpcEndpointServiceConfigurations | Lists the caller's services in the Region, by `ServiceId.N` or the filters `service-name`, `service-id`, `service-state`, `supported-ip-address-types`, `tag:<key>` and `tag-key`. Results support pagination, with pages of at most 1000 entries. |
| ModifyVpcEndpointServiceConfiguration | Changes `AcceptanceRequired`, the private DNS name, the supported IP address types and Regions, and the load balancers. The load balancers cannot change while an endpoint is `available` or `pendingAcceptance` (`ExistingVpcEndpointConnections`), and the hosting Region cannot be removed. |
| ModifyVpcEndpointServicePayerResponsibility | Makes the service owner the payer: `PayerResponsibility` is `ServiceOwner`, the only value, and the service then reports `PayerResponsibility` in its description. Nothing is charged. Any other value is `InvalidParameterValue`, and a service of another account is `InvalidVpcEndpointServiceId.NotFound`. |
| DeleteVpcEndpointServiceConfigurations | Deletes services. A service with an `available` or `pendingAcceptance` endpoint is reported in `unsuccessful` with `ExistingVpcEndpointConnections`, an unknown one with `InvalidVpcEndpointServiceId.NotFound`. |
| DescribeVpcEndpointServicePermissions | Lists a service's allowed principals, each with its `permissionType` (`vpc-endpoint`, or `transit-gateway-attachment` for the principals allowed to create transit gateway attachments to the service), filtered by `principal` or `principal-type`. |
| ModifyVpcEndpointServicePermissions | Adds and removes allowed principals: `*` (`All`), an account's `root` ARN (`Account`), and IAM role (`Role`) and user (`User`) ARNs without a path. A path is `InvalidParameterValue`; any other principal is `UnknownPrincipalType.Unsupported`. `PermissionType` is `vpc-endpoint` (the default) or `transit-gateway-attachment`; a principal of the second kind is stored and returned, and nothing that decides who may connect to the service reads it. Any other `PermissionType` is `InvalidParameterValue`. |
| DescribeVpcEndpointConnections | Lists the endpoints, in any account, connected to the caller's services, filtered by `service-id`, `vpc-endpoint-id`, `vpc-endpoint-owner`, `vpc-endpoint-state`, `vpc-endpoint-region` and `ip-address-type`. |
| AcceptVpcEndpointConnections | Makes `pendingAcceptance` endpoints `available`. An endpoint not connected to the service is reported in `unsuccessful` with `InvalidVpcEndpoint.NotFound`, a `rejected` one with `InvalidState`. |
| RejectVpcEndpointConnections | Makes `pendingAcceptance` and `available` endpoints `rejected`. |

A connection is the consumer's own endpoint: its state, as the consumer's `DescribeVpcEndpoints`
reports it, is what the provider sees, accepts and rejects. A consumer can discover and connect to a
service when it is in the service's account, or when an allowed principal names its account, its IAM
user or role, or `*`; otherwise the service's name is refused with `InvalidServiceName`. Endpoints
from the service's own account are `available` at once; others start `pendingAcceptance` while
`AcceptanceRequired` is set. Removing a permission leaves existing connections as they are.

A `CreateVpcEndpoint` to a service name Floci holds no endpoint service for is accepted as before,
so endpoints to AWS services and to services outside the emulator keep working.

Not emulated:

- Traffic. An endpoint's interfaces are synthesized, so nothing sent to them reaches the service's
  load balancer; this is the control plane only.
- Private DNS verification. A private DNS name stays `pendingVerification`, with a generated TXT
  record name and value, and consumers' endpoints get no private DNS name for it.
  `StartVpcEndpointServicePrivateDnsVerification` is not implemented.
- Organization and service principals, cross-Region access (`SupportedRegions` is stored only),
  billing (`PayerResponsibility` is stored and returned, nothing is charged), connection
  notifications and consumers' zone checks.

CloudFormation provisions `AWS::EC2::VPCEndpointService` (`Ref` and `ServiceId` are the service id;
`PrivateDnsNameConfiguration.*` is set when `PrivateDnsName` is; `PayerResponsibility` is applied
with `ModifyVpcEndpointServicePayerResponsibility`) and
`AWS::EC2::VPCEndpointServicePermissions`, whose `AllowedPrincipals` becomes the whole set, as does
`TransitGatewayAttachmentAllowedPrincipals` for the principals allowed to create transit gateway
attachments to the service. Both update in place.

#### Traffic between peered VPCs

With VPC networks (`floci.services.ec2.vpc-networks.enabled`) and `floci.services.ec2.vpc-route-programming` on, an `active` peering connection carries traffic between its two VPCs, across accounts and Regions alike, as every VPC is a network of one Docker daemon:

- **The router**: accepting a connection starts a router for it, a container of the network helper image (`floci.network.security-group-enforcement.helper-image`) with `CAP_NET_ADMIN`, named after the connection and joined to both VPCs' Docker networks, at an address no instance of either VPC is given. Deleting the connection removes it. A restarted Floci adopts the routers of the connections still active, at the same addresses, and removes the others.
- **Routes**: a route to the connection goes, in each instance and EKS cluster container of a subnet whose table has it ([Routes inside instances](#routes-inside-instances)), to the router's address on its VPC's network, through an IP-in-IP device (`flp` and the router's address in hex) that carries the container's own address. The router forwards only from one VPC's tunnel to the other's, and only between the two VPCs' CIDR blocks: no transitive peering, no edge-to-edge routing, and a VPC whose table has no route back gets no reply, as on AWS. Nothing is translated, so each side sees the other's own addresses.
- **Without a router**: while a connection is pending, or once it is deleted, a route to it is a blackhole in an instance, and left out in an EKS cluster container.
- **Why IP-in-IP**: Docker drops a frame bound for a container of another network, even one addressed to the router, and masquerades a VPC's traffic leaving its network, so a plain routed hop would neither arrive nor keep its source. Through the tunnels every packet on a VPC's network is between two addresses of that network, which Docker leaves alone. The Docker host needs the `ipip` kernel module, which Linux loads when the first tunnel is made.
- **Not routed**: a connection whose VPCs' CIDR blocks overlap, or one of whose VPCs has a Docker network with another CIDR block than it declares (another network had it; Floci logs the substitution); a VPC's secondary CIDR blocks; IPv6. Instances under security group enforcement aren't supported yet: their firewall would check the tunnel's packets, which come from the router's address, against their security groups, so their routes to a connection are blackholes, and logged; traffic from the peer VPC toward them is dropped too.
- **Not checked**: the router forwards a packet from the VPC's block whichever subnet sent it, so a guest that sets up its own tunnel to the router reaches the peer without its table's route, as a guest that sets a source address of another instance is not stopped either.

### Network ACLs

| Action | Description |
|--------|-------------|
| CreateNetworkAcl | Creates a network ACL in a VPC, with `network-acl` tags from `TagSpecification`. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `VpcId` is given; as on AWS, the VPC isn't looked up first. |
| DescribeNetworkAcls | Lists or returns stored network ACLs. `DryRun=true` is answered with `DryRunOperation` before any id is looked up, so a well-formed id that names nothing still gets it. Every documented filter name is answered from what the ACL stores: the `association.*` names from its subnet associations, the `entry.*` names from its entries (`entry.protocol` takes the name or the number of the protocol), `default`, `network-acl-id`, `owner-id`, `vpc-id` and the tag names. A name AWS does not document is refused with `InvalidParameterValue` instead of matching every network ACL. |
| DeleteNetworkAcl | Deletes a network ACL from the local EC2 store. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once the network ACL is found, as AWS looks it up first (the default ACL included); AWS refuses an unknown or malformed one as `InvalidNetworkAclId.Malformed`, where Floci keeps `InvalidNetworkAclID.NotFound`. |
| CreateNetworkAclEntry | Adds an entry to a network ACL. The entry keeps whichever of `CidrBlock` or `Ipv6CidrBlock` was supplied, and `DescribeNetworkAcls` returns it under the same name. `IcmpTypeCode` is kept for ICMP (`1`) and ICMPv6 (`58`) entries only. The rule number is from 1 to 32766, `Protocol` a number or `-1` (a name is refused, as on AWS), `RuleAction` `allow` or `deny` in any case, and TCP (`6`) and UDP (`17`) need both ports; both blocks together, or a malformed one, are refused. Floci doesn't check that a block or an ICMP type is given, nor the range of the ports. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once the members its model requires are given and its numbers parse; as on AWS, the network ACL isn't looked up and the rule number's range and the CIDR block aren't checked first. |
| ReplaceNetworkAclEntry | Replaces an entry in a network ACL, including its `CidrBlock` or `Ipv6CidrBlock` and, for ICMP and ICMPv6 entries, its `IcmpTypeCode`. It is checked like a new one, and an entry that isn't there is `InvalidNetworkAclEntry.NotFound`. `DryRun=true` is answered with `DryRunOperation` and changes nothing, as `CreateNetworkAclEntry`'s. |
| DeleteNetworkAclEntry | Removes an entry from a network ACL. An entry that isn't there is `InvalidNetworkAclEntry.NotFound`, and the rule that ends the ACL (`32767`) can't be removed. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once the network ACL is found, as AWS looks it up first; AWS refuses an unknown or malformed one as `InvalidNetworkAclId.Malformed`, where Floci keeps `InvalidNetworkAclID.NotFound`. |
| ReplaceNetworkAclAssociation | Replaces the network ACL associated with a subnet. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once both IDs are given; as on AWS, neither is looked up first. |

### Prefix Lists

| Action | Description |
|--------|-------------|
| DescribePrefixLists | Returns prefix lists known to the local EC2 service. The `prefix-list-id` and `prefix-list-name` filters take the `*` and `?` wildcards, a filter with no values matches no list, and a name AWS does not document is refused with `InvalidParameterValue` instead of matching every list. `DryRun=true` is answered with `DryRunOperation` before any id is looked up, so a well-formed id that names nothing still gets it. |
| CreateManagedPrefixList | Creates a customer-managed prefix list with its initial entries. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once its required members are given and its numbers parse; as on AWS, the address family and entries aren't checked first. |
| DescribeManagedPrefixLists | Lists customer-managed and AWS-managed prefix lists. Every documented filter name (`owner-id`, `prefix-list-id`, `prefix-list-name`, `tag-key` and `tag:<key>`) is answered from what the list stores, and so is `tag-value`, which AWS does not list; a filter with no values matches no list, and any other name is refused with `InvalidParameterValue` instead of matching every list. `DryRun=true` is answered with `DryRunOperation` before any id is looked up, so a well-formed id that names nothing still gets it. |
| GetManagedPrefixListEntries | Returns the entries of a prefix list, optionally at an earlier version. `DryRun=true` is answered with `DryRunOperation` once `PrefixListId` is given, before anything is looked up, as AWS answers it. |
| ModifyManagedPrefixList | Adds or removes entries, renames the list, or raises its entry limit. Changed entries apply at once to the security group rules and routes that name the list. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `PrefixListId` is given and its numbers parse; as on AWS, the prefix list isn't looked up first. |
| DeleteManagedPrefixList | Deletes a customer-managed prefix list. While a security group rule or a route names it, it is refused with `DependencyViolation`: [references are removed first](https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_DeleteManagedPrefixList.html). `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `PrefixListId` is given; as on AWS, the prefix list isn't looked up first. |

Two AWS-managed prefix lists exist in every region without being created —
`com.amazonaws.<region>.s3` (`pl-63a5400a`) and `com.amazonaws.<region>.dynamodb`
(`pl-02cd2c6b`) — matching the gateway endpoint services on AWS. Every region of the
commercial `aws` partition also has `com.amazonaws.global.cloudfront.origin-facing`
(`pl-3b927c52`), holding the CloudFront origin-facing ranges published in
`ip-ranges.json`; like on AWS, it is absent from the China and GovCloud partitions. These
lists are owned by `AWS`, read-only, and served by both `DescribePrefixLists` and
`DescribeManagedPrefixLists`; modifying or deleting one returns `UnsupportedOperation`.

Additional regional AWS-managed lists can be supplied through
`FLOCI_SERVICES_EC2_MANAGED_PREFIX_LIST_CATALOG_PATH`. Set it to a readable JSON
file inside the Floci container, for example:

```json
{
  "eu-west-1": [{
    "prefixListId": "pl-0123456789abcdef0",
    "prefixListName": "example-managed-service",
    "weight": 6,
    "cidrs": ["192.0.2.0/24"]
  }]
}
```

The file is read once when EC2 starts. Each entry needs a unique ID and name
within its region and at least one IPv4 CIDR. An optional positive `weight` sets
its published rule quota weight; catalogs without it use 1 for compatibility.
The weight is not the CIDR count and is not returned by `DescribeManagedPrefixLists`.
CIDRs are normalized to network
blocks; repeated or equivalent blocks within one list are rejected. Entries
cannot replace the built-in lists. Invalid or unreadable files prevent startup
when EC2 is enabled; disabled EC2 does not read the catalog. Configured lists
have the same AWS ownership, read-only behavior, security-group reference
validation and describe/entry responses as the built-in lists. Both configured
and built-in CIDRs participate in security-group policy evaluation and firewall
rules when enforcement is enabled. They are available across accounts in their
configured region. Leaving the setting unset keeps the built-in catalog.

A customer-managed list may not take a name AWS reserves for its own: `com.amazonaws.`,
`com.amazon.` or `com.aws.`, each including the trailing dot. `CreateManagedPrefixList`
rejects those with `InvalidParameterValue`; a name that merely resembles one, such as
`com.amazonaws-internal`, is allowed.

Entries are versioned. A prefix list starts at version 1, and each `ModifyManagedPrefixList`
that adds or removes entries stores a new version and bumps the counter, so
`GetManagedPrefixListEntries` can serve an earlier `TargetVersion`. Renaming the list or
changing `MaxEntries` does not create a version. Passing `CurrentVersion` makes the
modification conditional: a stale value returns `PrefixListVersionMismatch`. Removals are applied before
additions, so one call can replace an entry's description by removing and re-adding the CIDR.

Creation is synchronous: a new list is returned as `create-complete` rather than passing
through `create-in-progress`, since nothing about it is slow locally.

#### Prefix lists shared through RAM

A customer-managed prefix list that its owner shares through [RAM](ram.md) with an account, inside its organization or
outside it, [can be viewed by that account](https://docs.aws.amazon.com/vpc/latest/userguide/sharing-managed-prefix-lists.html)
once the share is active (accepted, or made with sharing within the organization enabled). Unlike a subnet, a list
is not limited to the accounts of the owner's organization.

- **Describe:** `DescribeManagedPrefixLists` lists the shared list next to the account's own, with the owner's account
  as `OwnerId` and the owner's ARN; `GetManagedPrefixListEntries` returns its entries, at any of its versions. A change
  of the owner shows at once. Tags are not shown (the share documentation does not say the owner's tags are shared)
  and read empty, so a `tag:<key>` filter does not match the list for the account it is shared with. A list
  that is shared with no one, whose share is not accepted yet or whose share has ended is not found for the other
  account, with `InvalidPrefixListID.NotFound`.
- **Owner only:** `ModifyManagedPrefixList`, `DeleteManagedPrefixList` and tagging name the owner's list only. The
  account a list is shared with is [refused](https://docs.aws.amazon.com/vpc/latest/userguide/work-with-shared-prefixes.html)
  and gets `InvalidPrefixListID.NotFound`, an error code not checked against AWS, and nothing is changed or copied into
  that account.
- **Security group rules:** while the share is active, a rule of the account's security groups can name the list as
  its source or destination, as it names a list of its own. As on [AWS](https://docs.aws.amazon.com/vpc/latest/userguide/work-with-shared-prefixes.html),
  a rule that names the list keeps naming it, and applies the list's latest ranges, after the share has ended: the
  account can still read the rule and revoke it, but a new rule or a rule updated to name the list gets
  `InvalidPrefixListID.NotFound`. The firewall policies of the account's guests follow a change of the owner's list.
- **Routes:** a route of the account that names the list follows a change of its ranges at once, also after the share
  has ended.
- **Owner:** `DeleteManagedPrefixList` answers `DependencyViolation` while a security group or a route table of any
  account names the list, also after the share ended, and `ModifyManagedPrefixList` that raises `MaxEntries` is held to
  the rule quota of the groups of every account that name the list. The `DependencyViolation` for another account's rule
  or route is inferred from the AWS documentation and not checked against AWS.
- **IAM:** with enforcement on, the shared list is named by the owner's ARN in `Resource`, and the tags that
  `ec2:ResourceTag/<key>` and `aws:ResourceTag/<key>` read are the owner's: a Deny written with the owner's ARN is
  met, and an Allow needs it.
- **Not done yet:** a network ACL or a transit gateway route of the account that names a shared list, and
  `GetManagedPrefixListAssociations`, which would tell the owner who names the list.

A security group rule can take a prefix list as its source instead of a CIDR. Pass it as
`IpPermissions.N.PrefixListIds.M.PrefixListId`, optionally with a `Description`; AWS emits one rule
per source, so a permission naming both CIDRs and prefix lists expands to a rule for each. The
resulting rule carries `prefixListId` in place of `cidrIpv4`, and `DescribeSecurityGroups` nests
the reference under the permission as `prefixListIds`. Authorizing against a list that does not
exist returns `InvalidPrefixListID.NotFound`, so a typo cannot leave a rule pointing at nothing.

### Protocols and ports of security group rules

A rule names its protocol by name or number, in any case, and Floci keeps it as AWS does: `6`, `17`,
`1` and `58` become `tcp`, `udp`, `icmp` and `icmpv6`, and `all` becomes `-1`. All traffic and any
other number have no ports, so a rule of such a protocol that names other ports is the same rule.
A name or number that is no protocol is refused with `InvalidParameterValue`, and so is a permission
without a protocol, with every other permission of the request.

A `tcp`, `udp` or `icmp` rule [names both](https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_IpPermission.html)
`FromPort` and `ToPort`, for `tcp` and `udp` in ascending order. For `icmp` and `icmpv6`, `FromPort` is
the type and `ToPort` the code, and `-1` means every type or every code. For `icmpv6` a value that is
not named is kept as `-1`. A code needs its type, and an `icmpv6` permission with an IPv4 range has
neither. Other combinations are refused with `InvalidParameterValue`.

All of this also holds for the rules of a stack. There, a `FromPort` or `ToPort` whose value is an
empty parameter fails the rule, because without it an `icmpv6` rule is for every type or code.

### Security group rule quota

`AuthorizeSecurityGroupIngress`, `AuthorizeSecurityGroupEgress` and `ModifySecurityGroupRules` enforce the VPC
`L-0EA8095F` quota, default 60. Inbound and outbound rules, and IPv4 and IPv6
sources, have separate counts. A CIDR uses one slot; a security group reference
uses one slot in each address family. A customer-managed prefix list uses its
`MaxEntries`, and an AWS-managed list uses its published weight: S3 and DynamoDB
use 1, and CloudFront origin-facing uses 55. A prefix list reference consumes its
weight in both address family pools. Floci checks the entire request
before storing any of its rules and returns `RulesPerSecurityGroupLimitExceeded`
if either address family would exceed its limit. The default outbound allow-all
rule uses one IPv4 slot.

Increasing a customer-managed list's `MaxEntries` also checks every security group
that references it. The resize leaves the list unchanged if a group would exceed
its rule quota. Remove security group references before deleting a customer-managed
list; otherwise deletion fails with `DependencyViolation`.

Set `FLOCI_SERVICES_SERVICEQUOTAS_RULES_PER_SECURITY_GROUP` to a positive integer
to change the applied limit for both directions. Set
`FLOCI_SERVICES_EC2_ENFORCE_SECURITY_GROUP_RULE_QUOTA=false` to disable admission
checks for local setups that intentionally exceed that limit.

### Transit Gateways

| Action | Description |
|--------|-------------|
| CreateTransitGateway | Creates a transit gateway, applying AWS's option defaults and minting its default route table. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once its options parse; as on AWS, their values (an Amazon side ASN out of range) aren't checked first. |
| DescribeTransitGateways | Lists or returns stored transit gateways. `DryRun=true` is answered with `DryRunOperation` before any id is looked up, so a well-formed id that names nothing still gets it. Every documented filter name is answered from the gateway and its options; a name AWS does not document is refused with `InvalidParameterValue` instead of matching every gateway. |
| ModifyTransitGateway | Updates a transit gateway's description, options and CIDR blocks. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `TransitGatewayId` is given and its options parse; as on AWS, the gateway isn't looked up first. |
| DeleteTransitGateway | Deletes a transit gateway and the default route table created with it. `DryRun=true` is answered with `DryRunOperation` and deletes nothing. |

With VPC route programming on, a transit gateway routes packets between its attached VPCs
([Traffic through a transit gateway](#traffic-through-a-transit-gateway)); otherwise it is metadata
only, and the value is in ids that later resources can reference and describes that round-trip so
plans converge.

DescribeTransitGateways also returns a gateway owned by another account once that account has shared
the gateway ARN through AWS RAM and the caller has accepted the invitation. A pending invitation does
not grant access, and a gateway belonging to an unrelated account stays invisible, with an explicit
id reported as `InvalidTransitGatewayID.NotFound`. Mutations of the gateway itself remain owner-only:
`ModifyTransitGateway`, `DeleteTransitGateway`, gateway route table operations and tagging still
report a shared gateway as not found when the caller does not own it.

Options left out of `CreateTransitGateway` take the same defaults AWS applies — `amazonSideAsn`
64512, `dnsSupport`, `vpnEcmpSupport`, `defaultRouteTableAssociation` and
`defaultRouteTablePropagation` enabled, and `autoAcceptSharedAttachments`,
`securityGroupReferencingSupport` and `multicastSupport` disabled. `transitGatewayCidrBlocks` is
omitted from the response entirely when no blocks are set, rather than sent empty.

Creating a gateway with either default-route-table option enabled also creates the route table
AWS creates, and reports its id as `associationDefaultRouteTableId` and
`propagationDefaultRouteTableId`. Both name the same table. Disabling both leaves the ids absent.
Attachments and further route tables have their own actions, described below.

State is reported settled rather than transitional: AWS returns a new gateway as `pending` and
reaches `available` roughly a minute later, and reports `deleting` before `deleted`. Nothing here
is slow, so callers see `available` and `deleted` immediately. `ModifyTransitGateway` and
`DeleteTransitGateway` echo the gateway without its `tagSet`, matching AWS; `CreateTransitGateway`
and `DescribeTransitGateways` include it.

Deleting a gateway again answers it in state `deleted`, and `DescribeTransitGateways` by id still
returns a deleted gateway with that state, while a list without ids leaves it out. A peering
attachment whose peer gateway should be in the caller's own account and is not there is refused
with `InvalidTransitGatewayID.NotFound`, and the account that requested a peering cannot accept it
in the Region it requested it from.

### Transit Gateway VPC Attachments

| Action | Description |
|--------|-------------|
| CreateTransitGatewayVpcAttachment | Attaches a VPC to a transit gateway through one subnet per availability zone. As on AWS, a missing `SubnetIds`, `TransitGatewayId` or `VpcId` is refused first (`MissingParameter`, naming each, in AWS's words: "The request must include the SubnetIds parameter. ..." for one, "The request must include the following parameters: ..." for several), then a subnet that doesn't exist, a malformed id among them (`InvalidSubnetID.NotFound`), before the gateway and the VPC are looked up. `DryRun=true` is answered with `DryRunOperation` and changes nothing after every check the real call makes, as AWS looks the subnets up before it answers. |
| DescribeTransitGatewayVpcAttachments | Lists or returns VPC attachments with their subnets and options. `DryRun=true` is answered with `DryRunOperation` before any id is looked up, so a well-formed id that names nothing still gets it. Every documented filter name is answered from the attachment; a name AWS does not document for this call is refused with `InvalidParameterValue` instead of matching every attachment. |
| DescribeTransitGatewayAttachments | Returns the same attachments in the resource-agnostic shape, including the route table association. `DryRun=true` is answered with `DryRunOperation` before any id is looked up, so a well-formed id that names nothing still gets it. Every documented filter name is answered from the attachment, including its association (an attachment with no association matches none of the `association.*` names, and none matches `association.transit-gateway-policy-table-id`, since Floci has no policy tables) and its owners; a name AWS does not document for this call is refused with `InvalidParameterValue` instead of matching every attachment. |
| DescribeTransitGatewayConnects | Always returns an empty list, since Connect attachments cannot be created yet; requested ids are still validated. `DryRun=true` is answered with `DryRunOperation` before that validation. |
| ModifyTransitGatewayVpcAttachment | Adds or removes attachment subnets and updates its options. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `TransitGatewayAttachmentId` is given; as on AWS, the attachment isn't looked up first. |
| DeleteTransitGatewayVpcAttachment | Deletes a VPC attachment. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `TransitGatewayAttachmentId` is given; as on AWS, the attachment isn't looked up first. |
| AcceptTransitGatewayVpcAttachment | The gateway's owner accepts another account's VPC attachment waiting in `pendingAcceptance`; it becomes `available`, takes up the gateway's default association and propagation, and carries traffic. `DryRun=true` is answered with `DryRunOperation` once the id is well formed, before the attachment is looked up, and accepts nothing. |
| RejectTransitGatewayVpcAttachment | The gateway's owner rejects another account's VPC attachment waiting in `pendingAcceptance`; it becomes `rejected` and never carries traffic. `DryRun=true` is answered as for accept. |

An attachment's option defaults are its own rather than the gateway's: `dnsSupport` and
`securityGroupReferencingSupport` enabled, `ipv6Support` and `applianceModeSupport` disabled. Note
that `securityGroupReferencingSupport` is enabled here while a transit gateway defaults it to
disabled.

The attachment is associated with the gateway's default route table only when the gateway carries
`defaultRouteTableAssociation` enabled; a gateway created without it produces an attachment with no
association. That association is reported by `DescribeTransitGatewayAttachments` alone — the
VPC-specific describe does not carry it, and the resource-agnostic one carries neither the subnets
nor the options in exchange.

`CreateTransitGatewayVpcAttachment` also accepts a gateway shared through an accepted AWS RAM
share: the consumer supplies its own VPC and subnets, and the attachment is stored in the consumer's
account. A pending share still reports `InvalidTransitGatewayID.NotFound`. As on AWS, such an
attachment waits in `pendingAcceptance` for the gateway's owner unless the gateway has
`AutoAcceptSharedAttachments` enabled (it defaults to `disable`); an attachment of the owner's own
VPC is `available` at once. A pending attachment has no association or propagation and carries no
traffic: until it is `available` it can't be modified, and the owner can't associate it, propagate it
or route to it (`IncorrectState`). Only the gateway's owner accepts or rejects it, and only while it is pending: anyone else,
the VPC's owner included, gets `InvalidTransitGatewayAttachmentID.NotFound`, and an attachment in any
other state `IncorrectState`. The VPC's owner can delete a pending attachment. A rejected one stays
describable, cannot be modified or deleted, and holds nothing: the VPC can be attached again and the
gateway deleted. AWS stops showing a rejected attachment after 2 hours; Floci keeps it, as it keeps
deleted attachments. The owner sees the attachments other accounts made to its gateways in both
describes, with its own tags rather than theirs, tags them in its own account, and `DeleteTransitGateway` counts attachments
from every account so it cannot delete a gateway that still has a consumer's attachment.

Subnets must belong to the VPC being attached and no two may share an availability zone; one from
another VPC is reported as `InvalidSubnetID.NotFound` rather than as a mismatch. A VPC can be
attached to a given gateway once, so a second attempt returns `DuplicateTransitGatewayAttachment`.
Removing every subnet returns `InsufficientSubnetsException`, and a gateway with a live attachment
cannot be deleted — `IncorrectState`, naming the attachments.

As with the gateway itself, state is reported settled rather than transitional, and the echoes are
trimmed the way AWS trims them: modify omits the `tagSet`, and delete omits both the `tagSet` and
the subnets. `Ipv6Support` is accepted without checking that the subnets carry IPv6 CIDRs, which
real AWS rejects; Floci does not model subnet IPv6 allocation.

### Transit Gateway Peering Attachments

| Action | Description |
|--------|-------------|
| CreateTransitGatewayPeeringAttachment | Requests a peering between a local transit gateway and a peer one, pending acceptance. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once its four required members are given and `TransitGatewayId` is well formed; as on AWS, the gateways aren't looked up first. |
| DescribeTransitGatewayPeeringAttachments | Lists or returns peering attachments, from either side's region. `DryRun=true` is answered with `DryRunOperation` before any id is looked up, so a well-formed id that names nothing still gets it. Every documented filter name is answered from the attachment; a name AWS does not document is refused with `InvalidParameterValue` instead of matching every attachment. |
| AcceptTransitGatewayPeeringAttachment | Accepts a pending peering attachment from the accepter's region. `DryRun=true` is answered with `DryRunOperation` before the attachment is looked up, and accepts nothing. |
| DeleteTransitGatewayPeeringAttachment | Deletes a peering attachment from either side. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `TransitGatewayAttachmentId` is given; as on AWS, the attachment isn't looked up first. |

The requester's gateway must exist; the peer gateway is recorded as given and not resolved, since
it may belong to an account this emulator cannot see. One attachment id serves both sides, so a
cross-region peering is visible from both regions, and the `transit-gateway-id` filter matches
either side's gateway. Creation reports `pendingAcceptance` (AWS passes through
`initiatingRequest` first), accepting moves it to `available`, and accepting anything but a pending
attachment returns `IncorrectState`. Across accounts, only the peer account can see the attachment
from its side and accept it, and accepting checks that the peer gateway exists in the accepter's
account and region, returning `InvalidTransitGatewayID.NotFound` otherwise. Each account keeps its
own tags on the attachment. A pending peering does not stop the peer gateway's owner deleting it;
that rejects the peering instead. Peering attachments do not yet appear in
`DescribeTransitGatewayAttachments`.

An `available` peering attachment is associated on each side with a route table of that side's
gateway (`AssociateTransitGatewayRouteTable`, from that side's account and region; one table per
side, refused with `Resource.AlreadyAssociated` for a second, and with `IncorrectState` while the
attachment isn't available), and is the target of static routes there (`CreateTransitGatewayRoute`,
`ReplaceTransitGatewayRoute`). Both report resource type `peering` and, as the resource, the other
side's gateway. A request naming a gateway under another account than the gateway's owner isn't
found from that gateway's tables (`InvalidTransitGatewayAttachmentID.NotFound`). Accepting
associates a peering attachment with no table: each side associates it itself (whether AWS
associates it with a default table is unmeasured). Nothing propagates over a peering, so
`EnableTransitGatewayRouteTablePropagation` doesn't find a peering attachment. Deleting it takes
away both sides' associations and turns both sides' routes to it into blackholes, as for a deleted
VPC attachment. How it carries traffic: see [Traffic through a transit
gateway](#traffic-through-a-transit-gateway).

### Transit Gateway Route Tables

| Action | Description |
|--------|-------------|
| CreateTransitGatewayRouteTable | Creates a route table on a transit gateway. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `TransitGatewayId` is given and well formed; as on AWS, the gateway isn't looked up first. |
| DescribeTransitGatewayRouteTables | Lists or returns stored transit gateway route tables. `DryRun=true` is answered with `DryRunOperation` before any id is looked up, so a well-formed id that names nothing still gets it. Every documented filter name is answered from the route table; a name AWS does not document is refused with `InvalidParameterValue` instead of matching every route table. |
| DeleteTransitGatewayRouteTable | Deletes a route table, along with its propagations and static routes. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `TransitGatewayRouteTableId` is given; as on AWS, the route table isn't looked up first. |
| AssociateTransitGatewayRouteTable | Associates an attachment with a route table: a VPC attachment, or a peering attachment on the table's gateway's side. `DryRun=true` is answered with `DryRunOperation` and associates nothing. |
| DisassociateTransitGatewayRouteTable | Removes an attachment's association. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once both IDs are given; as on AWS, neither is looked up first. |
| GetTransitGatewayRouteTableAssociations | Lists the attachments associated with a route table. `DryRun=true` is answered with `DryRunOperation` once `TransitGatewayRouteTableId` is given, before anything is looked up, as AWS answers it. |
| EnableTransitGatewayRouteTablePropagation | Propagates an attachment's routes into a route table. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `TransitGatewayRouteTableId` is given; as on AWS, the route table and attachment aren't looked up first. |
| DisableTransitGatewayRouteTablePropagation | Stops an attachment propagating into a route table. `DryRun=true` is answered with `DryRunOperation` and leaves the propagation enabled. |
| GetTransitGatewayRouteTablePropagations | Lists the propagations into a route table. `DryRun=true` is answered with `DryRunOperation` once `TransitGatewayRouteTableId` is given, before anything is looked up, as AWS answers it. |
| CreateTransitGatewayRoute | Adds a static or blackhole route to a route table, to a VPC attachment or a peering attachment of the table's gateway. `DryRun=true` is answered with `DryRunOperation` and writes no route. |
| DeleteTransitGatewayRoute | Removes a static route. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `TransitGatewayRouteTableId` and `DestinationCidrBlock` are given; as on AWS, neither is checked first. |
| ReplaceTransitGatewayRoute | Points an existing route at a different target, or writes it if absent. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `TransitGatewayRouteTableId` and `DestinationCidrBlock` are given; as on AWS, neither is checked first. |
| SearchTransitGatewayRoutes | Returns a route table's routes, static and propagated, filtered. `DryRun=true` is answered with `DryRunOperation` once `TransitGatewayRouteTableId` and a filter are given, before anything is looked up, as AWS answers it. |
| ExportTransitGatewayRoutes | Reports the S3 object a route-table export would be written to. `DryRun=true` is answered with `DryRunOperation`. |

A route table starts as a default one only when a gateway mints it for itself; `ModifyTransitGateway`
can name another, which then carries `defaultAssociationRouteTable` or `defaultPropagationRouteTable`
instead of the earlier one. Deleting a route table is
refused with `IncorrectState` while it is a gateway's default association table, and again while
attachments are still associated with it; the two cases carry different messages. Once it does go,
its propagations and static routes go with it.

An attachment is associated with exactly one route table at a time, so associating a second time
returns `Resource.AlreadyAssociated` rather than moving it — disassociate first. Association is
recorded on the attachment itself, which is why `GetTransitGatewayRouteTableAssociations` reports
the attachment's VPC as the associated resource.

A VPC attachment is propagated into the gateway's default propagation route table on creation when the gateway has `DefaultRouteTablePropagation` enabled, and leaves it when the attachment is deleted.

Propagation is separate: one attachment may propagate into several route tables. Enabling twice
returns `TransitGatewayRouteTablePropagation.Duplicate`. Unlike association, which reports
`associating` and `disassociating`, propagation reports the settled `enabled` or `disabled` at
once — that is what the live API does rather than a shortcut taken here.

`ReplaceTransitGatewayRoute` is an upsert rather than an update: replacing a destination the table
has never held writes it instead of reporting it missing, which is what the live API does. The
target moves as a unit, so a route turned into a blackhole keeps no attachment and one pointed back
at an attachment regains all of its fields.

`SearchTransitGatewayRoutes` serves both kinds of route. Static routes are stored as written; a
blackhole is a static route in the `blackhole` state rather than a type of its own, and carries no
attachment. Propagated routes are derived when searched, from each enabled propagation joined to
the attached VPC's CIDR blocks, so a VPC's CIDRs changing cannot leave a stale route behind. A
route table's own listings drop the route table id that the mutating calls include, matching AWS.

The owner of a gateway shared through AWS RAM sees a consumer's attachment in its own route tables:
the association and propagation its creation made (`GetTransitGatewayRouteTableAssociations`,
`GetTransitGatewayRouteTablePropagations`, and the propagated route in `SearchTransitGatewayRoutes`).
The owner can disassociate, associate, disable or enable them and route to the attachment; the
consumer's account keeps storing the attachment and its propagations. A consumer deleting its
attachment ends its propagations and static routes in the owner's tables too.

Route table ids follow the live API's own inconsistency: an id that does not exist is
`InvalidRouteTableID.NotFound`, while one of the wrong shape is `InvalidRouteTableId.Malformed`.

`ExportTransitGatewayRoutes` validates the route table and requires `S3Bucket`, then returns the `s3://` object key the export would occupy. No object is written and nothing is uploaded — the value is a caller that needs the call to succeed and the key to look right, not a readable export.

#### Traffic through a transit gateway

With `floci.services.ec2.vpc-route-programming` on and VPC networks enabled, a transit gateway with two or more VPC attachments carries traffic between them, the same way a [peering connection](#traffic-between-peered-vpcs) does, and to the VPCs of a gateway it is peered with.

- **The router**: a gateway gets one router, a container of the network helper image named after the gateway and joined to the Docker network of every VPC with an `available` attachment, at an address no instance of that VPC is given. Attaching, detaching, associating, propagating and changing a static route bring it up to date; a gateway left with neither two attachments to route between nor one and a peering has none. A restarted Floci adopts the routers of the gateways still attached, and removes the others.
- **Routes in the VPCs**: a VPC route to the gateway goes, in each instance and EKS cluster container of a subnet whose table has it, to the router's address on that VPC's network, through the same IP-in-IP device a route to a peering connection takes. While the gateway has no available attachment in the VPC the route is a `blackhole`, as `DescribeRouteTables` shows it.
- **Route tables**: what comes out of an attachment's tunnel is routed by the route table it is associated with, and only that one: its static routes, into the named attachment's tunnel or dropped for a blackhole, and the CIDR block of each attachment propagating into it. The longest prefix wins, and a static route beats a propagated one to the same destination. A tunnel reaches its own VPC's CIDR block only, so a static route to an attachment goes into its tunnel for the part of its destination that block covers (unless a more specific route of the table covering the block takes it, as on AWS), and drops the rest (a `0.0.0.0/0` route to an attachment reaches that VPC's block alone; an appliance VPC forwarding on to the internet isn't modelled). An attachment with no association routes nothing. The router forwards from one tunnel to another only, from the sending attachment's block, and translates nothing, so security groups see the sender's own address. A tunnel takes in only the packets that reach the router's address on its own VPC's network (for a peering, on the link), so a workload can't pass its traffic off as another attachment's by addressing it to the router on another network or nesting it in its own tunnel.
- **Across accounts**: a consumer's attachment to a gateway shared through AWS RAM is routed like the owner's own, by the owner's route table it is associated with.
- **Peered gateways**: an `available` [peering attachment](#transit-gateway-peering-attachments) links the two gateways' routers, in any accounts and Regions, through a Docker network of its own (internal to the daemon, on a free `/29` of `169.254.0.0/17`, link-local addresses no VPC can have), which both routers join, the requester's at the block's second address and the accepter's at its third, with an IP-in-IP tunnel between them. A static route to the peering attachment sends into that tunnel, whatever its destination, and what comes out of it on the other side is routed by the route table that side associated the attachment with, into that gateway's VPC attachments only: not on over another peering, nor back (the same on AWS is unmeasured). With no association on a side, nothing arriving there is routed. Nothing propagates over a peering. A gateway with one VPC attachment and a peering gets a router too. Accepting and deleting the attachment, and associating it or routing to it on either side, bring the routers up to date; once it is deleted, its network is removed, and a restarted Floci removes the networks of peering attachments deleted meanwhile.
- **Not modelled**: the Availability Zones of an attachment's subnets (an attachment reaches its whole VPC, whichever subnets it names), appliance mode, Connect, VPN and Direct Connect attachments, and multicast. A VPC route `0.0.0.0/0` to the gateway isn't programmed, as no default route of a VPC is: the default route is a container's way to Floci and the internet, so a VPC that reaches the gateway only through its default route reaches nothing through it; give it a route to each block it reaches. As for peering: an attachment whose VPC's CIDR block overlaps one routed already, or whose VPC has a Docker network with another block than it declares, is left out and logged (the attachments the router routes already keep their place, so a new overlapping one waits; after a restart, those are the ones whose networks the router is on); a VPC's secondary CIDR blocks, IPv6, and instances under security group enforcement aren't routed.

### Who reaches a resource in a VPC

An internal load balancer, a database, a cache, a search domain or an MWAA environment is in a VPC, but Floci serves it on Floci's own address, which every container can dial. With VPC networks (`floci.services.ec2.vpc-networks.enabled`) on, its listener decides for each connection by the VPC of the container that makes it:

- **Admitted**: a workload in the resource's VPC, and one in a VPC that routes to it, over an `active` peering connection or a transit gateway, when the route table of the workload's subnet leads to the resource's subnet and that subnet's leads back. One of the resource's subnets is enough.
- **Refused**: a workload in any other VPC, whichever of its networks it dials from, and one that is only peered with a peer. A container of Floci's whose VPC can't be told is refused too, for example one whose request names a subnet that is gone or that only another account holds (also when AWS RAM shares it), an ECS task whose EC2 instance is not running, an AWS Batch job whose queue was deleted, or a container left of an EC2 instance, EKS cluster, EMR cluster, or EMR job run or session that Floci has no record of any more. So are the containers an older Floci made until they are made again, and every container while Docker can't be read. The connection is closed without an answer.
- **Open to every VPC**: internet-facing load balancers, publicly accessible RDS, Neptune and Redshift resources, MWAA environments with a public web server, and OpenSearch domains with a public endpoint.
- **In no VPC**: this host, containers Floci did not make, and Floci's workloads without a VPC configuration (a Lambda function, for example) reach every resource, which AWS would not allow. So do ECS tasks in `bridge` or `host` network mode without a container instance, or on one registered without an instance identity document.
- **Nowhere**: a resource whose subnet group, subnets or record are gone is in no VPC that can be told, so it refuses every workload in one.

What remains open: a client of a port the Docker host publishes arrives from the gateway of Floci's Docker network, whoever it is. A container that dials the host's address and a published port of Floci's can't be told from a developer on `localhost`, so it is admitted. Publish only the ports you use from the host, and give containers Floci's address on the Docker network instead.

Security groups are checked for OpenSearch domains, [while they are enforced](opensearch.md#security-groups-of-a-domain-in-a-vpc), and for no other of these resources; network ACLs for none. MemoryDB clusters stored before Floci recorded their subnet group admit any VPC of their own account and Region. The Memcached and DocumentDB ports are not covered, nor is Floci running natively on Docker Desktop, where containers arrive from the host's own address.

### NAT Gateways

| Action | Description |
|--------|-------------|
| CreateNatGateway | Creates a NAT gateway record. A retry with the same `ClientToken` returns the gateway the first call created, while that gateway exists, and the response echoes the token; the same token with another subnet of the same Availability Zone, Elastic IP, connectivity type, private address, secondary address or `TagSpecification` tag set fails with `IdempotentParameterMismatch` (tags added later with `CreateTags` do not count). Once the gateway is deleted its token can create a new one. `DryRun=true` creates nothing. For a zonal gateway it is answered with `DryRunOperation` once the subnet and every Elastic IP the request names exist, as AWS answers it: an unknown subnet or Elastic IP keeps its error, but the rest of the request is not checked (an Elastic IP on a private gateway, a secondary address count, a private address outside the subnet). For a regional gateway the whole request is checked first, so a parameter it cannot take, such as `SubnetId`, `ConnectivityType=private` or a secondary address count, a zone without an `AllocationId`, and an unknown VPC or Elastic IP keep their error (not measured on AWS); a VPC with no internet gateway or an Elastic IP in use, which make the real call's gateway `failed`, get `DryRunOperation`. |
| DescribeNatGateways | Lists or returns stored NAT gateways. `DryRun=true` is answered with `DryRunOperation` before any id is looked up, so a well-formed id that names nothing still gets it. Every documented filter name is answered from what the gateway stores (`nat-gateway-id`, `state`, `subnet-id`, `vpc-id`, `tag:<key>`, `tag-key`), and so is `connectivity-type`, which AWS does not list; any other name is refused with `InvalidParameterValue` instead of matching every gateway. |
| DeleteNatGateway | Deletes the gateway. `DescribeRouteTables` shows routes to it as `blackhole` until you replace or delete them. Each route keeps its destination and gateway ID; listener notifications derive blackhole state from committed gateway state. Other routes stay unchanged. `DryRun=true` is answered with `DryRunOperation` before the gateway is looked up, as AWS answers it: an unknown one still gets it, and the gateway stays. |

`CreateRoute` and `ReplaceRoute` reject missing, deleted, other-account or other-region NAT gateway
targets before changing the route table. Gateway deletion also blackholes a route whose concurrent
creation or replacement validated the target immediately before deletion.

`CreateNatGateway` accepts an optional, case-sensitive ASCII `ClientToken` of at most 64
characters and echoes it in the response. An identical creation request with that token in the
same account, Region and Availability Zone returns the existing gateway, including its current
state and tags. Changing creation parameters in that scope fails with
`IdempotentParameterMismatch`; using a subnet in another Availability Zone has an independent
token scope, as the [EC2 idempotency guide](https://docs.aws.amazon.com/ec2/latest/devguide/ec2-api-idempotency.html#client-tokens)
leaves the Region and the Availability Zone out of the parameters a retry must repeat. Updating the
gateway's tags does not change its original creation request.
After gateway deletion completes, the token can create a new gateway. Active token identity
is stored with the gateway and follows the configured storage backend's persistence behavior.

A NAT gateway is `zonal`, in the subnet it was created in, unless `AvailabilityMode` is `regional`: then it
is one of the VPC that `VpcId` names, in no subnet, with addresses in one or more Availability Zones, each
reported with its zone. Without `AvailabilityZoneAddresses` it has one Elastic IP of its own in each zone where
the VPC has a network interface; `DescribeAddresses` lists it with `serviceManaged` `rnat`. It follows the
interfaces whenever it is described, while AWS takes up to an hour, and it has no address while the VPC has no
interface. When no public address is free for one of the zones, `CreateNatGateway` fails with `AddressLimitExceeded`; a
zone that comes later stays without one until an address is free. With `AvailabilityZoneAddresses` it has the Elastic
IPs given for each zone, up to 32, and `autoProvisionZones` and `autoScalingIps` are `disabled`. An
`AWS::EC2::NatGateway` whose `AvailabilityZoneAddresses` change keeps its ID, and one that drops them follows its VPC.

A regional gateway has a route table of its own, `routeTableId`, with a route to the VPC's internet gateway. Routes
can be added to the table, but it cannot be associated with a subnet or deleted, and goes with the gateway. In a VPC
with no internet gateway attached the gateway is created in state `failed` with `Gateway.NotAttached`. The members of
a zonal gateway (`SubnetId`, `AllocationId`, `PrivateIpAddress` and the `Secondary*` ones) and
`ConnectivityType=private` fail with `InvalidParameterCombination`, as does `AvailabilityZoneAddresses` for a zonal
one; a zone or an Elastic IP that `AvailabilityZoneAddresses` lists twice fails with `InvalidParameterValue`. The
[opt-in packet runtime](#opt-in-nat-packet-runtime-limits) has zonal gateways only and answers
`AvailabilityMode=regional` with `UnsupportedOperation`.

`PrivateIpAddress` gives the gateway's interface that address instead of the next free one, on
`CreateNatGateway` and on `AWS::EC2::NatGateway`, and `DescribeNetworkInterfaces` and
`DescribeAddresses` report the same address. It follows the `RunInstances` rules: an address outside
the subnet's CIDR, or one of the five AWS reserves, fails with `InvalidParameterValue`, and one that
an instance, network interface, NAT gateway or interface endpoint already holds fails with
`InvalidIPAddress.InUse`.

Secondary addresses sit on the gateway's one interface and are listed after the primary address in
`natGatewayAddressSet`, with `isPrimary` `false`. On a public gateway each `SecondaryAllocationIds`
Elastic IP is paired with the `SecondaryPrivateIpAddresses` entry at the same position, or with the
next free address, and is held like the primary one: `DescribeAddresses` shows it associated, another
gateway given it is created `failed`, `ReleaseAddress` refuses it, and `DeleteNatGateway` hands it
back. A private gateway takes the listed `SecondaryPrivateIpAddresses` plus
`SecondaryPrivateIpAddressCount` more free addresses. Listed addresses follow the `PrivateIpAddress`
rules. `SecondaryPrivateIpAddressCount` on a public gateway, or a secondary Elastic IP on a private
one, fails with `InvalidParameterCombination`, and a count outside 1 to 31 with
`InvalidParameterValue`. `AssociateNatGatewayAddress`, `DisassociateNatGatewayAddress`,
`AssignPrivateNatGatewayAddress` and `UnassignPrivateNatGatewayAddress` are not implemented. An
`AWS::EC2::NatGateway` whose secondary addresses change is still updated in place, as on AWS: it
keeps its id, a secondary the template still names keeps its address, a dropped Elastic IP is handed
back, and a new address that is already held fails the update and leaves the gateway as it was.
`MaxDrainDurationSeconds` is accepted and ignored: Floci's gateway carries no connections to wait for,
so an address the template drops is released at once, not after the drain time AWS allows (350 seconds
by default).

### EC2 Instance Connect Endpoints

| Action | Description |
|--------|-------------|
| CreateInstanceConnectEndpoint | Creates an endpoint in a subnet, `create-complete` at once, with a private address from the subnet. An unspecified `IpAddressType` follows the subnet's address families (both IPv4 and IPv6 is `dualstack`, IPv6 only is `ipv6`, otherwise `ipv4`), as on AWS. |
| DescribeInstanceConnectEndpoints | Lists endpoints; filters `instance-connect-endpoint-id`, `state`, `vpc-id`, `subnet-id`, `tag:<key>`, `tag-key`, `tag-value`. |
| DeleteInstanceConnectEndpoint | Deletes an endpoint and answers with it in `delete-in-progress`. |

A repeated `ClientToken` returns the endpoint the first call created (`IdempotentParameterMismatch` when reused with another subnet, security group set, `IpAddressType`, `PreserveClientIp` or tag set; tags added later with `CreateTags` do not count). While an endpoint exists, `DeleteSubnet` on its subnet and `DeleteVpc` on its VPC fail with `DependencyViolation`, as on AWS. The interface ID in an endpoint's `networkInterfaceIdSet` resolves in `DescribeNetworkInterfaces` while the endpoint exists: a requester-managed `ec2_instance_connect_endpoint` interface carrying the endpoint's private address, subnet, VPC and security groups. An unknown filter name is `InvalidParameterValue` even when no endpoint exists. `DescribeInstanceConnectEndpoints` pages by `MaxResults`/`NextToken` in endpoint ID order (`MaxResults` outside 1-50 is `InvalidMaxResults`), and `publicDnsNames` carries the `ipv4` names, plus `dualstack` names (`<id>-dualstack` and `<id>-fips-dualstack`), as AWS gives the `dualstack` member to `ipv4` endpoints too. AWS publishes no pattern for the dualstack hostname, so that pattern is Floci's own; it stays under `*.localhost.floci.io` so TLS and DNS keep working. The endpoint's tunnel is real: see [EC2 Instance Connect](ec2-instance-connect.md#instance-connect-endpoint-tunnels).

`FLOCI_NETWORK_VPC_ROUTING_ENABLED=true` additionally enables an experimental IPv4
packet path from protected workloads through public NAT gateways to managed
internet-facing [Classic frontends](elb-classic.md#protected-frontends).
It requires EC2 VPC networks, native private addresses and security-group enforcement.
The frontend observes the allocated NAT Elastic IP. The workload's NAT route and
both the NAT and frontend subnets' internet-gateway routes must exist; missing or
unsupported routes drop traffic. Frontend security-group ingress remains a
separate requirement.

`FLOCI_NETWORK_VPC_ROUTING_PUBLIC_AWS_API=true` also routes workloads to
Floci's public AWS APIs. Private workloads use their NAT; EC2 instances with a
native public IPv4 address use their subnet's attached internet-gateway route.
Enable DNS spoofing
(`FLOCI_DNS_SPOOF_AWS_ENDPOINTS=true`) and TLS (`FLOCI_TLS_ENABLED=true`) for clients
using normal AWS HTTPS endpoints, and install Floci's CA in the client's trust store.
Known VPC clients resolve spoofed AWS API names to `192.0.2.1`; stored resource
DNS answers still take precedence. A client in a VPC whose namespace gets no VPC
routes, such as a `bridge` or `host` mode ECS task on a container instance, resolves
them to Floci's own address, as a client outside any VPC does. Security-group egress, a private-subnet NAT
route and the NAT subnet's attached internet-gateway route remain required for
private callers. Public EC2 callers require security-group egress and their
own internet-gateway route, without a NAT gateway. Elastic IP association and
removal, stop and start update this admission.
An internal Docker control network stays isolated. Floci attaches these public
instances to its managed public transport for AWS API traffic and preserves the
instance's advertised public source address there. It removes that attachment
when the public address or instance retires. Routing and NAT are programmed inside
owned namespaces. Managed public destinations without an admitted path still
reach the namespace's drop policy, including when Docker supplies no default route.
HTTP and HTTPS use their standard ports. This does not enable arbitrary internet
access, other public-instance destinations or VPC endpoints. The host-port
loopback fallback is not a native public IPv4 address. The shared TLS proxy does
not preserve the original source for IAM `aws:SourceIp` evaluation.

With both routing flags and DNS spoofing enabled, Floci omits its automatic `AWS_ENDPOINT_URL`
from protected EC2 and Docker Lambda workloads. SDKs select their normal AWS
endpoints, so API calls exercise their declared routes and security groups. Region,
credentials, IMDS and the Lambda Runtime API keep their existing configuration.
Explicit function or image endpoint settings remain application inputs.
With `FLOCI_NETWORK_VPC_ROUTING_ENABLED=true` but not both of
`FLOCI_NETWORK_VPC_ROUTING_PUBLIC_AWS_API=true` and `FLOCI_DNS_SPOOF_AWS_ENDPOINTS=true`,
a protected EC2 instance, ECS task or Lambda function that keeps `AWS_ENDPOINT_URL` cannot
reach it, as its namespace drops traffic to Floci's own address: AWS calls time out, and
Floci logs a warning at the first such launch of each of the three services.

In this mode, public NAT creation without an attached internet gateway returns a
failed gateway with failure code `Gateway.NotAttached`. Runtime programming errors fail route API calls.
NAT gateways start side by side, up to eight at once, and other VPC routing
changes do not wait for them. While no protected workload is in the VPC, `CreateNatGateway`
answers at once and starts no container. Floci starts a gateway's container when a network interface is
created in a subnet whose routes lead to the gateway, so the gateways of zones without a
workload have none. The workload waits for its gateway and reports an error in starting it.
A route that is changed later has its gateway started before the call returns. Changes to the
routes of a VPC without a workload are programmed for its first workload, not before.
Deleting a NAT removes forwarding before releasing its addresses; a remaining
namespace consumer prevents retirement and keeps the reservation for a retry.
If route reconciliation encounters a namespace Docker confirms is gone, Floci
withdraws that namespace's routes and converges surviving peers. Its service still
owns cleanup and any public address reservation; a remaining namespace consumer
continues to block address release. An unrelated Docker error still fails the
operation and quarantines the surviving routes.
This is limited to managed public destinations, with no general internet,
private NAT, multi-address NAT, IPv6/NAT64, peering or NACL forwarding.
See the [routing design and qualification limits](../design/vpc-public-routing.md).

### Capacity Reservations

| Action | Description |
|--------|-------------|
| CreateCapacityReservation | Reserves EC2 instance capacity in a specific Availability Zone. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once its required members are given and its numbers and dates parse; as on AWS, the instance type, count and Availability Zone aren't checked first. |
| DescribeCapacityReservations | Lists or returns stored Capacity Reservations. `DryRun=true` is answered with `DryRunOperation` before any id is looked up, so a well-formed id that names nothing still gets it. Every documented filter name is answered from the reservation's own fields; a name AWS does not document is refused with `InvalidParameterValue` instead of matching every reservation. |
| GetCapacityReservationUsage | Returns a reservation's type, state and counts, and how many of its instances each account runs: always the owner, and with a shared reservation each account that runs one there. An account that it is shared with sees the counts and only its own instances. `DryRun=true` is answered with `DryRunOperation` before the id is looked up. Interruptible reservations are not modeled. |
| ModifyCapacityReservation | Updates `InstanceCount`, `EndDate`, `EndDateType` or `InstanceMatchCriteria` in place. `DryRun=true` is answered with `DryRunOperation` and changes nothing. |
| CancelCapacityReservation | Marks a Capacity Reservation `cancelled` and its available count `0`, matching real AWS's retain-but-cancel behaviour rather than deleting the record. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `CapacityReservationId` is given; as on AWS, the reservation isn't looked up first. |
| MoveCapacityReservationInstances | Transfers capacity between compatible reservations and returns both updated reservations. |

`InstanceType`, `InstancePlatform` and `InstanceCount` are required, matching the AWS API, and
one of `AvailabilityZone` or `AvailabilityZoneId` must be given; a request missing any of
these is rejected with `MissingParameter`. `InstanceCount` must be greater than `0` on create
and on modify, otherwise `InvalidParameterValue`. A dry run of `CreateCapacityReservation`
checks only that the three are given and that its numbers and dates parse: as on AWS, a missing
Availability Zone or a count of `0` is answered with `DryRunOperation`. `InstanceMatchCriteria` defaults to `open`,
`Tenancy` defaults to `default` and `EndDateType` defaults to `unlimited`. Creation is
synchronous: the reservation comes back `active` on the create response rather than passing
through `payment-pending`/`assessing`. `DescribeCapacityReservations` supports the
`availability-zone`, `end-date-type`, `instance-match-criteria`, `instance-platform`,
`instance-type`, `state` and `tenancy` filters alongside the shared `tag:`, `tag-key` and
`tag-value` filters.
Future-dated requests store a `scheduled` reservation with `StartDate`,
`DeliveryPreference: incremental` and `CommitmentInfo`. `StartDate` must be 5 to 120
days ahead and requires `CommitmentDuration`: at least 14 days, or 12 weeks for the U and X
families, and at most 200000000 seconds. Scheduled
capacity cannot satisfy instance launches. The existing capacity reconciliation
activates it when its start time is reached. Repeating a `ClientToken` returns the
same reservation; changed reservation parameters, including creation tags, are rejected.
Creation tags are persisted with the reservation and are not reapplied on replay, so
later `CreateTags` edits survive a retry. Tag order does not change request identity.
Future-dated requests require explicit `InstanceMatchCriteria: targeted`, at least
32 vCPUs in total using the instance-type catalog, and an instance type in the C, G,
I, M, R, T, U or X families. Omitted or `open` matching is rejected before publication.
Activation does not adopt existing running instances; launches must explicitly target
the reservation. Immediate reservations retain their existing open-matching behavior.

Assessment and incremental delivery are modeled synchronously, without AWS capacity
assessment or billing. Cancellation retains Floci's immediate cancellation behavior;
cancellation quotes and charges are not modeled.

Capacity moves require different, active reservations in the caller's account and region
with matching instance type, platform, Availability Zone, tenancy, placement group and
end time. Eligibility (`open` or `targeted`) and tags can differ. Both total and available
counts are updated, and moving all capacity cancels the empty source reservation.
Moving capacity is rejected while either reservation has an active commitment period.
After the period ends, the usual move eligibility checks apply; rejected requests do not
consume a move token or change either reservation's capacity.
`DryRun` checks permissions without moving capacity. Case-sensitive `ClientToken` retries
do not move capacity twice, including after a storage restart. A matching retry requires
both reservations to remain active; a cancelled reservation returns `Unsupported`.
Changed parameters return `IdempotentParameterMismatch`, including after cancellation.
Malformed move IDs return `InvalidCapacityReservationId.Malformed`; source existence precedes
count bounds, identical-ID checks and destination validation. An existing foreign source
still permits those input checks before returning `InvalidCapacityReservationId.NotFound`;
it never permits a transfer. Invalid IDs and counts are
rejected before checking a completed client token. ID validation checks the prefix, hex
length and all-zero ID; AWS's additional validation of synthetic IDs is not reproduced.
Whitespace-only ID error precedence is not qualified.
Moves accept 1 to 1,000 instances. Identical source and destination IDs return
`InvalidParameterCombination`; differing instance types, platforms, Availability Zones, tenancy,
placement groups or end dates return `Unsupported`. Completed tokens apply across source
reservations in the same account and region; the same token can be used independently in
another account or region. With a completed token, an inaccessible source returns
`InvalidCapacityReservationId.NotFound`, while a changed destination returns
`IdempotentParameterMismatch` before destination lookup.
Rejected attribute checks do not consume the token.
Available capacity is checked before matching reservation attributes. Move responses omit the
ARN, Availability Zone ID and tags that remain available through DescribeCapacityReservations.
Successful retries return the reservations' current capacity state. Moves, modifications, cancellations
and describes share a lock.

`CreateCapacityReservation` retries with the same nonempty `ClientToken` and
creation parameters return the existing reservation. Reusing the token with
different parameters returns `IdempotentParameterMismatch`. Tokens are scoped to
the caller's account and region and survive storage recovery. A replay preserves
later changes to the reservation's count, expiry, and tags.

On-demand launches consume matching open reservation capacity unless their preference is
`none`. RunInstances also honors an explicit reservation target, including one supplied by
its launch template. `capacity-reservations-only` requires matching reservation capacity and
never falls back to On-Demand capacity when launching or restarting. It can accompany an
explicit reservation target; without one, only matching open reservations are eligible.
A matching targeted reservation with too few available slots returns
`ReservationCapacityExceeded` on launch or restart.
CreateFleet and AutoScaling retain the template's preference and target;
CloudFormation launch templates preserve the same declaration. Creating an open reservation
adopts matching, unassociated running instances with an `open` preference. DescribeInstances
reports the acquired reservation. Stop, termination,
cancellation and expiration release membership; a restart acquires capacity using the
instance's retained launch preference and target. A failed membership write reports an error;
subsequent access reconciles released membership from persisted instance state.

Membership and available counts publish in one atomic storage batch. Older snapshots without
membership remain readable.

`CapacityReservationResourceGroupArn` targets the members of an existing capacity pool
in the caller's account and region. Only members with matching instance type, platform,
Availability Zone and tenancy are eligible. Both open and targeted member reservations
can supply capacity. The default permits On-Demand fallback when the group has no
matching available capacity; `capacity-reservations-only` forbids that fallback at launch
and restart. A group target cannot accompany a reservation ID, `none`, or a Spot request.
DescribeInstances retains the group target separately from the acquired reservation ID.
Running group-targeted instances can acquire newly added matching members or move to
another matching member after cancellation or expiration. Existing membership survives
group deletion until the instance releases its reservation.

Moves between open reservations can transfer consumed capacity and reassign the associated
running instances with an `open` preference. An explicitly targeted instance remains in its
reservation; moving capacity that requires it returns `Unsupported`. Unused capacity moves first. Reservation membership, counts and the move
retry token share one atomic storage batch, including WAL replay. Targeted reservations
continue to transfer only unused capacity. Older snapshots without membership remain readable.
Live AWS checks confirm that an owner can move unused capacity between two RAM-shared
reservations, while a recipient cannot move it even when Describe exposes the reservations.
A move to a foreign-owned destination returns `InvalidCapacityReservationId.NotFound`
when it only needs unused capacity, but `InvalidParameterValue` when it needs consumed
capacity. Rejected moves preserve membership, counts and retry tokens.
Shared reservations admit recipients only through an active RAM share with an accepted
account invitation or an authorized organization principal. Pending invitations provide
RAM discovery metadata, not EC2 admission. Reservation mutation remains owner-only.
Accepted open shares also adopt matching, unassociated running recipient instances with
an `open` preference when capacity membership is reconciled.
Membership records retain the instance account across storage recovery. Removing a share
prevents new admissions; existing membership remains until the instance stops or terminates,
or the reservation is cancelled or expires. Restart checks current sharing authorization.
Consumed capacity moves retain member ownership and require the recipient to be authorized
to use the destination. Capacity updates across owners publish in one atomic storage batch.
Capacity Blocks are not modeled by the move operation. The consumed-sharing and inflight
compatibility matrix remains incomplete.

Capacity reservation zone IDs must be among those returned by `DescribeAvailabilityZones`.

CloudFormation creates [`AWS::EC2::CapacityReservation`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-ec2-capacityreservation.html); `Ref` returns the reservation's ID. `InstanceCount`, `EndDate`, `EndDateType`, `InstanceMatchCriteria` and the `capacity-reservation` tags of `TagSpecifications` change in place, and any other change replaces the reservation. A template that drops `InstanceMatchCriteria` gets `open` again; a dropped `EndDate` or `EndDateType` stays as it is. Deleting the resource cancels the reservation. `UnusedReservationBillingOwnerId` is ignored.

### Dedicated Hosts

| Action | Description |
|--------|-------------|
| AllocateHosts | Allocates `Quantity` (default `1`) Dedicated Hosts, `available` immediately, with `dedicated-host` tags from `TagSpecification`. |
| DescribeHosts | Lists or returns stored hosts, including the instances placed on each. `auto-placement`, `availability-zone`, `instance-type`, `state` and the tag filters are answered from the host; `client-token` and `host-reservation-id` match no host, because Floci keeps neither. A name AWS does not document is refused with `InvalidParameterValue` instead of matching every host. |
| ModifyHosts | Updates `AutoPlacement`, `HostRecovery`, `HostMaintenance`, `InstanceType` or `InstanceFamily`. |
| ReleaseHosts | Marks hosts `released`; they stay visible in `DescribeHosts`, as on AWS. |

A stack makes one with `AWS::EC2::Host`, whose `Ref` is its ID. A setting that the template no longer has stays, and
deleting a host that carries instances fails.

`AvailabilityZone` and exactly one of `InstanceType` or `InstanceFamily` are required.
`AutoPlacement` and `HostRecovery` default to `off` and `HostMaintenance` to `on`.
`DescribeHosts` with an unknown id fails with `InvalidHostID.NotFound`. `ModifyHosts` and
`ReleaseHosts` report each host separately: an unknown or already released host, or a host
still carrying instances on release, goes to `unsuccessful` instead of failing the call.
`RunInstances` accepts `Placement.HostId`, `Placement.Tenancy` (`default`, `dedicated` or `host`) and
`Placement.Affinity`, whose value `host` needs host tenancy; naming a host defaults the
tenancy to `host` and, without a subnet, the zone to the host's. The tenancy, host and affinity of a launch template
are stored and not applied. An instance with a tenancy of `host` that names no host is on none: Floci does not apply
auto-placement, and an affinity of `host` binds it to no host when it starts. `ModifyInstancePlacement` puts a stopped
instance onto a host of its zone that takes its type. Another tenancy takes it off its host. As on AWS, a T3 instance
cannot change to or from a tenancy of `host` (`InvalidRequest`). `hostProperties` reports a fixed socket/core/vCPU
shape rather than one derived from the instance family.

### Elastic IPs

| Action | Description |
|--------|-------------|
| AllocateAddress | Allocates an Elastic IP address record: any free one, the one `Address` names, or [one of an IPAM pool](#ipam) (`IpamPoolId`). `DryRun=true` is answered with `DryRunOperation` before any resource is looked up, as AWS answers it: it allocates and tags nothing; only a tag specification Floci refuses is refused first. |
| DescribeAddresses | Lists or returns stored Elastic IP address records. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. Every documented filter name is answered from what the address stores (`allocation-id`, `association-id`, `instance-id`, `network-border-group`, `network-interface-id`, `network-interface-owner-id`, `private-ip-address`, `public-ip`, `tag:<key>`, `tag-key`), and so are `domain` and `tag-value`, which AWS does not list; `network-interface-owner-id` is read from the interface the address is associated with. Any other name is refused with `InvalidParameterValue` instead of matching every address. |
| DescribeAddressesAttribute | Returns allocation ID and public IP attributes for Elastic IP addresses. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. |
| AssociateAddress | Associates an Elastic IP address with a resource. `DryRun=true` is answered with `DryRunOperation` before any resource is looked up, as AWS answers it: an unknown address or target still gets it, and nothing moves. |
| DisassociateAddress | Removes an Elastic IP address association, named by `AssociationId`, which is required (`PublicIp` is not read). One that is not there is refused with `InvalidAssociationID.NotFound`. `DryRun=true` is answered with `DryRunOperation` and leaves the address associated. |
| ReleaseAddress | Releases an Elastic IP address record. `DryRun=true` is answered with `DryRunOperation` before any resource is looked up, as AWS answers it: an unknown address or one in use still gets it, and the address stays. |
| EnableAddressTransfer | [Offers an Elastic IP address](#elastic-ip-transfers) to the account `TransferAccountId` for seven days. |
| DisableAddressTransfer | Takes the offer back. |
| DescribeAddressTransfers | Lists the offers of the caller's account that still stand and the transfers accepted in the last 14 days, all or those of `AllocationIds`, in pages of `MaxResults` (5 to 1000). |
| AcceptAddressTransfer | Takes over the address another account offers the caller's, with the tags the request gives. |

`AllocateAddress` and `DescribeAddresses` return `PublicIpv4Pool` and `NetworkBorderGroup`.
Omitted values default to `amazon` and the request Region, including for older persisted
allocations without these fields. Explicit values survive association, disassociation and
restart. `DescribeAddresses` also supports the `network-border-group` filter. These values
are stored as metadata; Floci has no `ipv4pool-ec2-…` pools and does not route by border group.
See [AllocateAddress](https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_AllocateAddress.html)
and [Elastic IP allocation](https://docs.aws.amazon.com/vpc/latest/userguide/WorkWithEIPs.html).

`Address` [recovers a released address](https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/using-instance-addressing-eips-releasing.html).
Floci cannot know which addresses an account had on AWS, so it gives any public one that no
Elastic IP or instance here has. Another one is refused with `InvalidAddress.NotFound`, and so is one of
an [IPAM pool](#ipam) of any account without its `IpamPoolId`. What is no IPv4 address is refused with
`InvalidAddress.Malformed`. For which requests AWS uses these codes is not documented.

`ReleaseAddress` automatically disassociates an instance's Elastic IP only in the default VPC.
In a nondefault VPC it returns `InvalidIPAddress.InUse` without changing the association;
call `DisassociateAddress` first, as specified by the
[EC2 API reference](https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_ReleaseAddress.html).
Associating an Elastic IP with an instance that already has one on the same private address
disassociates the earlier address, which stays allocated, as the
[AssociateAddress reference](https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_AssociateAddress.html)
describes. That is the primary private address unless `PrivateIpAddress` names a secondary
address of the instance's primary interface, so an address on a secondary private address
leaves the primary one, and the instance's public address, in place. For an existing instance,
any other `PrivateIpAddress` fails with `InvalidParameterValue` and changes no association. The
exception is container mode without AWS-faithful private addresses: the instance reports its Docker
bridge address there, so any value means its primary address.

`AssociateAddress` accepts `NetworkInterfaceId` for a detached interface and any interface of an
instance. A detached interface, and one an instance has beside its primary one, records the
association on its selected private address; omitting `PrivateIpAddress` selects the primary
address. Such an interface of an instance shows the address in `DescribeInstances` and
`DescribeNetworkInterfaces`, but the instance's container answers on none of it: only the
Elastic IP of the primary private address reaches one. `InstanceId` names an instance with one
network interface: AWS says that ["if the instance has more than one network interface, you must
specify a network interface ID"](https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_AssociateAddress.html),
and such an instance is refused with `InvalidInstanceID`, an unknown one with
`InvalidInstanceID.NotFound`. Supplying both `InstanceId` and `NetworkInterfaceId`, a missing
interface, or a private address the interface does not own fails before changing an existing
association. Association to a service-managed interface, including NAT gateway and VPC endpoint
interfaces, is not implemented and returns `Unsupported`.

An address that is associated with another resource is taken from it, unless `AllowReassociation`
is `false`, which answers `Resource.AlreadyAssociated`. `ReleaseAddress` with a
`NetworkBorderGroup` that is not the address's answers `InvalidAddress.NotFound`.

Deleting an interface, including deletion on instance termination, disassociates its
Elastic IP without releasing the allocation. Concurrent `AssociateAddress` and
`DeleteNetworkInterface` requests cannot leave an association pointing to a deleted
interface. A retained interface keeps its association after termination; release still
follows that interface's VPC rules. An Elastic IP that a Network Load Balancer has
([static addresses](elb.md#static-addresses)) can be neither released, disassociated nor
associated with another resource.

AllocateAddress draws Elastic IPs from `203.0.113.0/24`, a range reserved for documentation that
no host answers on, in every mode, so a client never reaches someone else's host through one. An
allocation never takes an address another Elastic IP or instance holds in any account or region.
All accounts and regions share the 254-address pool, including records restored after a service
restart; resource visibility remains scoped to the caller. The [blocks of Amazon's addresses that
IPAM pools have](#ipam) are of the same range. Only the pool gives out the addresses of its blocks. Once all are
taken, AllocateAddress fails with `AddressLimitExceeded`. An Elastic IP of a stack can have an
[address that you choose](cloudformation.md#physical-ids-for-literal-references), which nobody else is given.
A stack update that changes its `Address`, `IpamPoolId` or `NetworkBorderGroup` allocates another address, which
takes the place of the old one on the instance `InstanceId` names, and releases the old one at its end.
Elastic IPs allocated by an earlier Floci version keep their `54.x.x.x` address until released. Associating an Elastic
IP with an instance that has a container re-points it at the address the instance is actually reachable on
(the same value DescribeInstances reports), and so does associating one with a mock instance's
primary private address under `FLOCI_SERVICES_EC2_MOCK_PUBLIC_ADDRESSES=fixed`, where it becomes
the configured address. This is a deliberate deviation from AWS, where an EIP's public IP is fixed
from allocation: without it, `aws_eip.x.public_ip` hands every caller a dead address. The
allocation ID, association ID and domain are unaffected, and disassociating restores the
allocated address. So does the end of the instance where the address stays on a retained interface.

#### Elastic IP transfers

An account hands an Elastic IP to another account of the same Region
[in two steps](https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/transfer-EIPs-intro-ec2.html):
its owner offers it with `EnableAddressTransfer`, and the other account takes it over with
`AcceptAddressTransfer`, or with the `TransferAddress` of an `AWS::EC2::EIP`. An address that is
associated can be offered, but not taken over (`InvalidTransfer.AddressAssociated`). The address
keeps its allocation ID and loses its tags. An offer made again replaces the earlier one. An
address of an [IPAM pool](#ipam) and one that a service manages are refused with
`OperationNotPermitted`; AWS documents no code for them. The number of offers that may stand at
once is not limited.

### Availability Zones & Regions

| Action | Description |
|--------|-------------|
| DescribeAvailabilityZones | Returns the configured local availability zones. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. |
| DescribeRegions | Returns the regions known to the local EC2 service, narrowed by `RegionName` and the `endpoint`, `opt-in-status` and `region-name` filters. `DryRun=true` is answered with `DryRunOperation`. |
| DescribeAccountAttributes | Returns local account-level EC2 attributes. `DryRun=true` is answered with `DryRunOperation`. |

The modeled zones are standard Availability Zones. Each reports `NetworkBorderGroup` as its
Region, such as `eu-west-1`. Local Zones and Wavelength Zones are not modeled.

A zone id has AWS's shape, a short region prefix and `-az<n>`: `use1-az1` in `us-east-1`, `apne1-az1`
in `ap-northeast-1`, `usgw1-az1` in `us-gov-west-1`. On AWS the pairing of a zone name with a zone id
differs per account; Floci always pairs zone `a` with `az1`, `b` with `az2`, and so on. Subnets, VPC
flow-log records and EFS mount targets report the same id for the same zone. The ISO and EUSC
regions, for which AWS publishes no zone id, keep the whole region as the prefix
(`us-iso-east-1-az1`).

### Instance Types

| Action | Description |
|--------|-------------|
| DescribeInstanceTypes | Returns instance type metadata known to the local EC2 service, including `burstablePerformanceSupported` for the T families. `DryRun=true` is answered with `DryRunOperation` before any id is looked up, so a well-formed id that names nothing still gets it. A filter name the API reference does not list is refused with `InvalidParameterValue`. A listed name the catalog holds no value for (for example `hypervisor`, `bare-metal` or `ebs-info.encryption-support`) answers no instance type when the filter has a value. |
| DescribeInstanceTypeOfferings | Returns instance type offerings for the requested location filters. An `instance-type` filter value may hold `*` and `?` wildcards, such as `t3.*`. A filter name other than `instance-type` and `location` is refused with `InvalidParameterValue`. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. |

### Launch Templates

| Action | Description |
|--------|-------------|
| CreateLaunchTemplate | Creates a launch template with an initial version. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `LaunchTemplateName` is given, the tags and numbers are valid and every member of the template data is one AWS has; as on AWS, the template data and the name aren't checked further first. |
| CreateLaunchTemplateVersion | Creates a new launch template version, optionally from a source version. `DryRun=true` is answered with `DryRunOperation` and changes nothing after every check the real call makes: an unknown template keeps the real call's error, as AWS refuses it on a dry run. |
| DescribeLaunchTemplates | Lists or returns stored launch templates. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. Every documented filter name is answered from what the template stores (`create-time`, `launch-template-name`, `tag:<key>`, `tag-key`), and so are `launch-template-id` and `tag-value`, which AWS does not list; any other name is refused with `InvalidParameterValue` instead of matching every template. |
| DescribeLaunchTemplateVersions | Lists versions stored for a launch template. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. Filters are answered from what each version stores (`create-time`, `ebs-optimized`, `http-endpoint`, `http-tokens`, `host-resource-group-arn`, `iam-instance-profile` as the stored ARN, `image-id`, `instance-type`, `is-default-version`, `kernel-id`, `network-card-index`, `ram-disk-id`), with `*` wildcards. `http-protocol-ipv4` and `license-configuration-arn`, which Floci does not store, and a filter without values match no version. Any other name is refused with `InvalidParameterValue` instead of matching every version. |
| ModifyLaunchTemplate | Updates launch template metadata such as the default version. |
| DeleteLaunchTemplate | Deletes a launch template and its versions. `DryRun=true` is answered with `DryRunOperation` and deletes nothing. |
| DeleteLaunchTemplateVersions | Deletes up to 200 numbered versions by template ID or name, with separate success and error items. A request that names the default version is refused with `InvalidParameterValue` and deletes nothing, and `DryRun` leaves all versions unchanged. |

Launch templates store versioned launch data. New template versions can be created from an existing source version, and `ModifyLaunchTemplate` updates the default version used by later launches.
Deleting versions updates `$Latest` to the highest surviving version. New versions receive numbers
above every previously issued version, including deleted versions, and the counter survives restart.

Every call that names a template or a version which isn't there is refused with AWS's code and names it:
`InvalidLaunchTemplateId.NotFound`, `InvalidLaunchTemplateName.NotFoundException` and, for a version of a template that
is there, `InvalidLaunchTemplateId.VersionNotFound`. A template name that cannot exist is
`InvalidLaunchTemplateName.MalformedException`, and a version that is neither a number nor `$Default` or `$Latest`
is `InvalidParameterValue`. `DeleteLaunchTemplateVersions` answers what isn't there for each version instead, and
refuses a version that is no number, like `MinVersion` and `MaxVersion` of `DescribeLaunchTemplateVersions`, with
`InvalidLaunchTemplateVersion.Malformed`.
`DescribeLaunchTemplateVersions` takes version numbers only with a template, without one `$Default` and `$Latest`
alone. `RunInstances` uses the default version where none is given; `CreateFleet` refuses that
with `MissingParameter`, though not on a dry run.

`ModifyLaunchTemplate` honors `DryRun` for requests by template ID or name. A valid
dry run returns `DryRunOperation` with HTTP 412 and leaves the default version,
latest version, and stored launch data unchanged.
Exactly one of `LaunchTemplateId` and `LaunchTemplateName` is required, including
on a dry run; missing or conflicting selectors fail before any state changes.

With IAM enforcement enabled, `DeleteLaunchTemplate`, `CreateLaunchTemplateVersion`,
`DeleteLaunchTemplateVersions`, and `ModifyLaunchTemplate` resolve a `LaunchTemplateName`
selector in the caller's account and request region before evaluating the template's
ID-based ARN. Exact-resource grants and explicit denies apply to both name and ID selectors.
The request retains that resolved ID, so deleting and recreating a template under the same
name cannot redirect an authorized mutation to the replacement. `CreateLaunchTemplate`
authorizes a new template's ARN and preserves the duplicate-name error for an existing name.

#### Launch template data members

These members of `RequestLaunchTemplateData` are stored and read back unchanged by
`DescribeLaunchTemplateVersions`:

`ImageId`, `InstanceType`, `KeyName`, `UserData`, `KernelId`, `RamDiskId`, `SecurityGroupIds`,
`SecurityGroups`, `IamInstanceProfile`, `BlockDeviceMappings`, `NetworkInterfaces`, `TagSpecifications`,
`MetadataOptions`, `Monitoring`, `Placement`, `CpuOptions`, `CreditSpecification`,
`EnclaveOptions`, `HibernationOptions`, `MaintenanceOptions`, `PrivateDnsNameOptions`,
`CapacityReservationSpecification`, `InstanceMarketOptions`, `InstanceRequirements`,
`EbsOptimized`, `DisableApiTermination`, `DisableApiStop`, `LicenseSpecifications`,
`InstanceInitiatedShutdownBehavior`.

`InstanceRequirements` carries every member of the service model's
`InstanceRequirementsRequest`, including the nested `BaselinePerformanceFactors.Cpu.References`.
Within `NetworkInterfaces`, `ConnectionTrackingSpecification` is stored and read back with all
three of its timeout members.

The names in `SecurityGroups` are looked up in the default VPC when an instance is launched, as those of a
`RunInstances` request are: the launch is refused where that holds no such group, and where it is given a subnet or
the template has network interfaces. An Auto Scaling group is refused such a template with `ValidationError` when it is
created with it or with a `VPCZoneIdentifier`, or changed to them.

`RunInstances` accepts either `Placement.AvailabilityZone` or `Placement.AvailabilityZoneId`.
The request's selector takes precedence over either selector in the selected launch template;
when neither is requested, the template supplies the zone. Zone IDs must be published by
`DescribeAvailabilityZones`, and specifying both selectors is rejected. An explicit subnet or
existing primary network interface must belong to the selected zone; invalid or contradictory
placement is rejected before launch, including dry runs.

`RunInstances` and a stack's instance take `KernelId`, `RamdiskId`, `EbsOptimized`, `Monitoring`,
`CpuOptions`, `HibernationOptions`, `EnclaveOptions`, `MaintenanceOptions`, `LicenseSpecifications`,
`DisableApiTermination` and `DisableApiStop` from the request, else from the template, each as a whole. `CreateFleet` and Auto Scaling
take them from the template. The two protections hold from the launch on; the others are kept and
reported, and change nothing about the container. A fleet leaves an instance with either protection running until
the protection is taken off, and an Auto Scaling group ends it all the same, as on AWS.
Floci has no License Manager, so it does not check that a license configuration exists or count its licenses. A
launch whose request or template gives a `HostResourceGroupArn` fails with `UnsupportedOperation`.

At launch, `RunInstances` and `CreateFleet` apply the template's `BlockDeviceMappings` under the request's, a
`CreateFleet` override's own, field by field: a request entry for a `DeviceName` the template maps, spelled
`xvdf` or `/dev/xvdf`, changes only the members it sets, and the rest keep the template's values; devices only
one side maps apply as given. A request entry that makes the device something else, an EBS volume (`Ebs`), an
instance store volume (`VirtualName`) or nothing (`NoDevice`), replaces the template's choice for it, an `Ebs`
block still merging member by member into the template's. An Auto Scaling group launching from a template or a
launch configuration gets its mappings the same way, and so does an instance of a stack. A mapping naming a
`VolumeType` AWS doesn't know, or one not in lower case (`GP3A`), fails with `UnknownVolumeType`, though
`CreateVolume` takes a type in any case. `RunInstances` also refuses, with `InvalidParameterCombination`, an
io1, io2 or io2a mapping without `Iops`, and a gp2, st1, sc1, standard or untyped mapping with it, as on AWS
(measured with dry-run launches); gp3 and gp3a take `Iops` or not. After that, a mapping with `Throughput`
whose type isn't gp3 or gp3a, or that names none, fails with `InvalidBlockDeviceMapping` ("throughput cannot
be specified with the volumeType of device '/dev/sdf'", naming the device as the mapping writes it), as on AWS
(measured). IOPS outside a type's range are refused as `CreateVolume` refuses them, by a dry run too, though a
dry run on AWS doesn't check the range (measured). Both checks apply to each device as the launch makes it, a
request entry merged member by member into the template's entry for the same device, as AWS checks it
(measured): an entry changing a template's gp3 device with `Iops` to gp2 is refused, one changing it to io1
launches with the template's `Iops`, and an entry adding `Throughput` to a template's gp2 device is refused.
The launches of `CreateFleet`, Auto Scaling and stacks don't get these two checks yet. A mapping with
`NoDevice` set creates no device, so it is not checked. Template versions are not checked when they are
stored, so a template with such a mapping is accepted by `CreateLaunchTemplate` and fails at launch, as on
AWS.

The launch's mappings then apply over the AMI's own block device mapping the same way, and the
launch creates one EBS volume for each device left, attached at that device:

- The instance's root device is the AMI's `RootDeviceName`, which the AMI's entry for it may spell
  `xvda` or `/dev/xvda`. An AMI that maps no root device gets an 8 GiB root volume. A launch entry
  for a device the AMI maps applies to it whether it is spelled `xvdf` or `/dev/xvdf`. `NoDevice`
  keeps any other device the AMI maps from being created, and an entry naming a `VirtualName`, an
  instance store volume, takes the device over, so neither leaves an EBS volume there. The root
  is always created: an entry setting either on it leaves the AMI's root as the AMI maps it. An
  AMI entry with no `Ebs` member, such as an instance store volume, creates nothing.
- The catalog's images are rooted at `/dev/xvda`, including some AWS publishes with a
  `/dev/sda1` root, such as Ubuntu and Windows, so on them an entry for `/dev/sda1` adds a data
  volume rather than resizing the root.
- A volume from a snapshot takes the snapshot's size unless its entry names a larger one. A smaller
  size fails with `InvalidBlockDeviceMapping` ("Volume of size 8GB is smaller than snapshot
  'snap-...', expect size>= 16GB"), and a snapshot that does not exist fails with
  `InvalidSnapshot.NotFound`. An entry naming neither a size nor a snapshot gets 8 GiB. A data
  volume made from a snapshot that holds data ([Snapshot data](#snapshot-data)) gets that data before
  its first attach, while the instance starts; one made from a snapshot that holds none, and the
  root, start empty.
- The root takes the AMI root's `VolumeType`, else `gp3`; other devices default to `gp2`, as `CreateVolume`
  does. `Iops` applies only to `gp3`, `gp3a`, `io1`, `io2` and `io2a` volumes and `Throughput` only to `gp3` and
  `gp3a`, the types `CreateVolume` takes them for. A request entry that changes a template device's type keeps the
  template's `Iops` and `Throughput`: a type that takes them gets them (a gp3 device's `Iops` stay on it as io1),
  one that doesn't is refused by `RunInstances` (above), and a launch that doesn't check them drops them. One that
  changes an AMI device's type leaves the AMI's. A `gp3` or `gp3a` volume gets AWS's baseline for whichever of the
  two it leaves out, 3000 IOPS and 125 MiB/s, and a `gp2` volume its baseline IOPS for its size, as `CreateVolume`
  and `ModifyVolume` give them; an `st1`, `sc1` or `standard` volume reports neither, as on AWS (measured). A volume
  is encrypted when its entry or its snapshot says so, or when encryption by default is on.
- `DeleteOnTermination` defaults to `true` for every device a launch creates. When the instance
  terminates, the volumes whose
  attachment says `true` are deleted, the root included, unless another instance still has them
  attached; the rest are detached. That holds as well for an instance that ends `terminated`
  because its container never started: its volumes and network interfaces go as soon as the failed
  launch is cleaned up. A root kept this way holds no data when the instance had a container,
  whose own file system was the root.
- An entry without a `DeviceName` fails with `InvalidBlockDeviceMapping` ("Missing device name"),
  as do a device name `AttachVolume` would refuse ("Invalid device name ...") and a device the
  request or the template names twice ("/dev/sdh is being assigned to multiple times."), whether or
  not a launch template is used. `CreateFleet` checks the device names before answering `DryRun`.
- Nothing of a refused launch is kept: no instance, volume or network interface. A launch undone
  after its instances exist, an instant `CreateFleet` whose later launch fails or a `RunInstances`
  whose capacity reservation another launch took in the meantime, deletes every volume it created,
  those with `DeleteOnTermination` false included. Auto Scaling and CloudFormation undo instances
  they launched by terminating them, so there the volumes termination keeps stay.

`DescribeInstances` lists every EBS volume attached to the instance in `BlockDeviceMappings`, root
device first: those its launch created and any attached since, each with its own
`DeleteOnTermination`; a terminated instance lists none.

Both blocks are validated by `CreateLaunchTemplate` and `CreateLaunchTemplateVersion` before
anything is stored. An `InstanceRequirements` block must carry `VCpuCount` and `MemoryMiB`, each
with its `Min`, which the service model declares required; a request missing either fails with
`MissingParameter`. A connection tracking timeout outside the range its member documents fails
with `InvalidParameterValue`: `TcpEstablishedTimeout` runs from 60 to 432000 seconds,
`UdpTimeout` from 30 to 60, and `UdpStreamTimeout` from 60 to 180.

Both actions also refuse these with AWS's code and text, and a stack's `AWS::EC2::LaunchTemplate` fails with them:

| Refused | Code |
|---|---|
| A name that isn't 3 to 128 letters, digits and `-` `(` `)` `.` `/` `_` (`CreateLaunchTemplate`) | `InvalidLaunchTemplateName.MalformedException` |
| A `VersionDescription` over 255 characters | `InvalidParameterValue` |
| A member `RequestLaunchTemplateData` [does not have](https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_RequestLaunchTemplateData.html), as `AssociatePublicIpAddress` outside a network interface | `UnknownParameter` |
| An `ImageId` that begins with neither `ami-` nor `resolve:ssm:` | `InvalidAMIID.Malformed` |
| `UserData` that is not base64 text | `InvalidUserData.Malformed` |
| Another value than those AWS lists, in the case AWS writes them: `HttpTokens`, `HttpEndpoint` and `HttpProtocolIpv6` of `MetadataOptions`, `PrivateDnsNameOptions.HostnameType`, `MaintenanceOptions.AutoRecovery`, `AmdSevSnp` and `NestedVirtualization` of `CpuOptions`, `InstanceGenerations`, `BareMetal`, `BurstablePerformance`, `AcceleratorManufacturers` and `AcceleratorNames` of `InstanceRequirements` | `InvalidParameterValue` |
| Over 400 `AllowedInstanceTypes` or `ExcludedInstanceTypes`, or one that isn't 1 to 30 letters, digits, `.`, `*` and `-` | `InvalidParameterValue` |
| `Placement` with both `AvailabilityZone` and `AvailabilityZoneId` | `InvalidParameterCombination` |

As on AWS, an instance type, a tenancy or a market type that does not exist is stored as it is given. A new
version is checked for what its request gives, not for what it takes from its source version, so a template stored
earlier with such a value can still get versions. A `resolve:ssm:` parameter is not looked up.

Three combinations the service model documents in prose rather than in its constraints are
rejected with `InvalidParameterCombination`:

- `InstanceRequirements` and `InstanceType` together. A launch template selects instance types by
  attribute or by name, not by both.
- `AllowedInstanceTypes` and `ExcludedInstanceTypes` together inside `InstanceRequirements`.
- `SpotMaxPricePercentageOverLowestPrice` and `MaxSpotPriceAsPercentageOfOptimalOnDemandPrice`
  together inside `InstanceRequirements`.

`CreateLaunchTemplateVersion` applies these three to the merged version as well as to the request
it received, because the merged data is what the version stores. A version that names only
`InstanceType` against a source version carrying `InstanceRequirements` is therefore rejected: the
merge inherits the requirements block and cannot express its removal. Omitting `SourceVersion`
starts from empty data and is how a template moves between the two selection modes.

Two behaviours worth calling out, because they are what Terraform reads back:

- **`IamInstanceProfile` keeps the form it was given.** A profile submitted as `Name` reads back as
  `Name`, not rewritten to `Arn`. At launch time, Floci resolves that name against IAM in the
  caller's account and preserves the profile's full path in its ARN. A name missing from that
  account is rejected with `InvalidParameterValue`. This also applies to direct `RunInstances`
  requests and `CreateFleet` launches, so `aws_launch_template.iam_instance_profile.name` converges.
- **`NetworkInterfaces` stays a `NetworkInterfaces` block.** Its `Groups` are not hoisted into
  top-level `SecurityGroupIds`; on AWS the two are mutually exclusive. A launch from the template
  resolves its security groups from whichever of the two is populated, the `Groups` of its other
  interfaces staying with those. `RunInstances` and
  `CreateFleet` launches take their subnet and `AssociatePublicIpAddress` from the interface at
  device index 0; when that interface names no subnet, `CreateFleet` still uses the first
  interface that does. A `RunInstances` launch whose template interface at device index 0 names
  an existing `NetworkInterfaceId` launches on that interface, in its subnet, as a request
  naming it would. A launch also gives the interface it creates the addresses and prefixes the
  template's interface names or numbers, and its `DeleteOnTermination`; Fleet and Auto Scaling
  launches leave out its primary private address. The template's other interfaces are attached
  [beside it](#launches-with-several-network-interfaces). A group's `VPCZoneIdentifier`, not the
  template, places its instances. Network interfaces, on the `RunInstances` request or
  in its launch template, cannot be combined with an instance-level `SubnetId`
  (`InvalidParameterCombination`); place the subnet on the primary network interface instead.

#### Launch template versions

For a specified template, `DescribeLaunchTemplateVersions` returns all stored versions in
ascending numeric order by default. `LaunchTemplateVersion.N` selects explicit version numbers,
`$Latest`, or `$Default`; the legacy `Versions.N` spelling is also accepted. Without an explicit
version list, `MinVersion` is exclusive and `MaxVersion` inclusive. Explicit versions take
precedence over the range. In [pages](#paging) the newest version comes first.

`CreateLaunchTemplateVersion` accepts two members outside `LaunchTemplateData` itself:

- **`SourceVersion` controls inheritance, and omitting it means no inheritance.** A request that
  names a source version — including `$Latest` or `$Default` — layers its own fields onto that
  version's data, so only the fields it restates change. A request that omits `SourceVersion`
  entirely does **not** fall back to the latest version: the new version starts from an empty
  `LaunchTemplateData`, populated only by whatever fields the request itself supplies. This matches
  the AWS-documented behavior; it does not merge onto any prior version.
- **`VersionDescription` is stored and read back by `DescribeLaunchTemplateVersions`.** It is a
  version-level field on `LaunchTemplateVersion`, not a member of `RequestLaunchTemplateData` /
  `ResponseLaunchTemplateData`, so it is tracked per version alongside `VersionNumber` and
  `CreateTime` rather than inside the launch template data payload. `CreateLaunchTemplate` accepts
  the same field for the initial version it creates.

Members the service model declares that are accepted and ignored rather than stored:
`ElasticGpuSpecifications`, `ElasticInferenceAccelerators`,
`NetworkPerformanceOptions`, `Operator` and `SecondaryInterfaces`. Within `NetworkInterfaces`, `EnaSrdSpecification` and
`EnaQueueCount` are likewise ignored.

### IAM Instance Profiles

| Action | Description |
|--------|-------------|
| DescribeIamInstanceProfileAssociations | Lists IAM instance profile associations known to the local EC2 service, by `AssociationId.N` and the `instance-id` and `state` filters (wildcards allowed; a listed association is `associated`). Any other filter name is refused with `InvalidParameterValue`, and a filter without values matches nothing. |
| AssociateIamInstanceProfile | Attaches a profile, named by `IamInstanceProfile.Arn` or `IamInstanceProfile.Name`, to an instance that has none; a second association answers `IncorrectState`. |
| ReplaceIamInstanceProfileAssociation | Gives the instance of an association another profile. As on AWS the answer names a new association, and the id of the one before is gone; an id that is not there answers `InvalidAssociationID.NotFound`. |
| DisassociateIamInstanceProfile | Detaches the profile behind an association id. |

Launches and association changes resolve both names and ARNs against IAM in the
caller's account. Unknown profiles and foreign-account ARNs fail with
`InvalidParameterValue` before allocation or association changes. A RunInstances launch
that names both a profile name and an ARN, directly or through its launch template, and a
CreateFleet launch through such a template, fail with `InvalidParameterCombination`;
association replacement uses the ARN when both are provided. Launch templates reject
malformed profile ARNs at creation with `InvalidIamInstanceProfileArn.Malformed` but, as
on AWS, store a name and ARN pair as given; the pair fails when something uses the
template, and Auto Scaling refuses a group over it.
EC2 stores and returns IAM's profile ID, including for launch-template, EC2 Fleet and
Auto Scaling instances. Persisted instances from older versions omit the unknown ID until the
profile is reassociated; looking up the ARN could misidentify a deleted and recreated
profile.
The `client-token` instance filter selects only matching launches.

### Network Interfaces

| Action | Description |
|--------|-------------|
| CreateNetworkInterface | An interface a session of a service-linked role creates is requester-managed (`requesterManaged` true, and found by the `requester-managed` filter). Its service-owned `requesterId` is not reported. Creates a standalone elastic network interface (ENI) in a subnet, unattached. `Ipv6Addresses` names IPv6 addresses inside one of the subnet's IPv6 blocks; `Ipv6AddressCount` draws that many from the subnet. Left out, the subnet's `AssignIpv6AddressOnCreation` gives the interface one address; an explicit `0` overrides it. `Ipv4Prefix.N.Ipv4Prefix` or `Ipv4PrefixCount`, and `Ipv6Prefix.N.Ipv6Prefix` or `Ipv6PrefixCount`, give the interface [prefixes](#prefixes-of-network-interfaces). Create and describe responses also expose the first assigned IPv6 address as `ipv6Address`, omitting it when the interface has none. `DryRun=true` is answered with `DryRunOperation` before any resource is looked up, as AWS answers it: an unknown subnet or security group still gets it, and nothing is created or leased; a missing `SubnetId` is refused first. |
| DescribeNetworkInterfaces | Lists network interfaces known to the local EC2 service: an instance's implicit primary interface, an EKS cluster node's primary interface, standalone ENIs created via `CreateNetworkInterface`, and ENIs for interface VPC endpoints. Every documented filter name is answered from the interface, except `operator.managed` and `operator.principal`, which match nothing because no interface here has an operator; a name the call does not document is refused with `InvalidParameterValue`. `DryRun=true` is answered with `DryRunOperation` before any id is looked up, so a well-formed id that names nothing still gets it. |
| AttachNetworkInterface | Attaches an available standalone ENI to a running or stopped instance at a device index of a network card (`NetworkCardIndex`, 0 by default). As on EC2 it has to be in the [instance's Availability Zone](https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/network-interface-attachments.html) (`InvalidParameterCombination`), and the instance type limits the cards and the number of interfaces (`AttachmentLimitExceeded`). An interface a service holds, such as an ECS `awsvpc` task's, is refused; Floci answers with `InvalidNetworkInterface.InUse`, the code it uses for any interface in use (AWS documents the refusal but no error code). The ENI can be another account's that granted the caller `INSTANCE-ATTACH`. With VPC networks on and `FLOCI_SERVICES_EC2_VPC_NETWORKS_HOT_ATTACH_ENABLED=true`, an ENI in a VPC the instance holds no other interface in also becomes a device of the instance's container (hot attach): an endpoint on that VPC's network at the ENI's primary private IPv4, whose device the namespace owner gives the ENI's MAC address (Docker sets an endpoint MAC only when it creates a container, so this needs NET_ADMIN and `ip` in the namespace owner, as Floci's network helper has). With isolated VPC address spaces and `FLOCI_SERVICES_EC2_VPC_NETWORKS_HOT_ATTACH_ACROSS_ADDRESS_SPACES`, the device joins the instance's protected namespace instead (see below). The ENI stays record-only, and Floci logs why, when security-group enforcement is on without isolated address spaces, when isolated address spaces are on without that setting, when the instance already holds an interface in that VPC (Docker gives a container one endpoint per network), or in mock mode. The call answers once the attachment is recorded and doesn't wait for the device: until the device is there with its rules, the [attachment's `status`](https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_NetworkInterfaceAttachment.html) is `attaching`, then `attached`. The device waits for the end of a stop or a start of the instance. If Docker or the firewall can't give the instance the device, the attachment ends and the ENI is `available` again; Floci logs why. A record-only ENI is `attached`, too. A repeated call for the same interface, instance and device index is refused with `InvalidParameterValue` (`Instance '...' already has an interface attached at device index '1'.`), and an interface attached elsewhere with `InvalidNetworkInterface.InUse`. `DryRun=true` is answered with `DryRunOperation` before any resource is looked up, as AWS answers it: an unknown instance, an interface in use or a taken index still gets it, and nothing is attached; a missing `NetworkInterfaceId`, `InstanceId` or `DeviceIndex` is refused first. |
| DetachNetworkInterface | Detaches a standalone ENI by attachment ID, returning it to `available`, and removes the device a hot attach added. An attachment that still waits for its device is `detaching` until the interface is `available` again, and the call is answered at once; the same call meanwhile succeeds too. `DryRun=true` is answered with `DryRunOperation` before any resource is looked up, as AWS answers it: an unknown attachment still gets it; a missing `AttachmentId` is refused first. |
| AssignPrivateIpAddresses | Gives a standalone ENI or an instance's launch-created interface secondary private IPv4 addresses, all or none: the named ones (`PrivateIpAddress.N`) or a number of free ones of its subnet (`SecondaryPrivateIpAddressCount`), and [prefixes](#prefixes-of-network-interfaces) (`Ipv4Prefix.N` or `Ipv4PrefixCount`); one of the four is required. `assignedPrivateIpAddressesSet` and `assignedIpv4PrefixSet` list only what the call added. An interface holds as many private addresses as its instance's type allows per interface, or while no instance holds it, as many as any type allows; more answer `PrivateIpAddressLimitExceeded`. An address something else in the subnet has answers `InvalidParameterValue`; with `AllowReassignment` a secondary address of another interface moves to this one, and its Elastic IP with it. The addresses are recorded, listed by `DescribeNetworkInterfaces`, `DescribeInstances` and the instance metadata, and count as used in the subnet; the instance's container answers only on its primary address. |
| UnassignPrivateIpAddresses | Takes the named secondary private IPv4 addresses (`PrivateIpAddress.N`) and prefixes (`Ipv4Prefix.N`) from an interface, all or none, and disassociates the addresses' Elastic IPs. The primary address, or an address or prefix the interface does not have, answers `InvalidParameterValue`. |
| AssignIpv6Addresses | Gives a standalone ENI or an instance's launch-created interface the named IPv6 addresses (`Ipv6Addresses.N`) or a count drawn from its subnet (`Ipv6AddressCount`), and [prefixes](#prefixes-of-network-interfaces) (`Ipv6Prefix.N` or `Ipv6PrefixCount`); one of the four is required. `assignedIpv6Addresses` and `assignedIpv6PrefixSet` list only what the call added. An address outside the subnet's IPv6 blocks answers `InvalidParameterValue`, one another interface holds `InvalidIPAddress.InUse`. |
| UnassignIpv6Addresses | Removes the named IPv6 addresses (`Ipv6Addresses.N`) and prefixes (`Ipv6Prefix.N`) from an interface; `unassignedIpv6Addresses` and `unassignedIpv6PrefixSet` list only the ones it held. |
| DescribeNetworkInterfaceAttribute | Describes one attribute of a network interface: `attachment`, `description`, `groupSet`, `sourceDestCheck` or `associatePublicIpAddress`. An interface a launch creates has the description its request or launch template gives. `associatePublicIpAddress` is `true` only for a primary interface whose launch asked for a public address, itself or through its subnet, because `ModifyNetworkInterfaceAttribute` does not apply it. |
| ModifyNetworkInterfaceAttribute | Changes a standalone ENI or an instance's launch-created interface: its security groups (`SecurityGroupId.N`), `Description`, `SourceDestCheck`, its attachment's `DeleteOnTermination`, or whether it has a [primary IPv6 address](#primary-ipv6-address) (`EnablePrimaryIpv6`). On an instance's primary interface the groups and the check are the instance's too. With security-group enforcement on, a group change reaches the interface's firewall before it is stored. The members Floci does not apply (`EnaSrdSpecification`, `ConnectionTrackingSpecification`, `AssociatePublicIpAddress`, `AssociatedSubnetIds`, and the attachment's `DefaultEnaQueueCount` and `EnaQueueCount`) answer `UnsupportedOperation` rather than `true` with nothing changed. |
| DeleteNetworkInterface | Deletes a standalone ENI. Fails while the ENI is still attached, matching AWS. `DryRun=true` is answered with `DryRunOperation` before any resource is looked up, as AWS answers it: an unknown or attached interface still gets it, and the interface stays; a missing `NetworkInterfaceId` is refused first. |
| CreateNetworkInterfacePermission | The interface's owner grants another account `INSTANCE-ATTACH` over it. `EIP-ASSOCIATE` and `AwsService` are `UnsupportedOperation`. |
| DescribeNetworkInterfacePermissions | The permissions granted over the caller's interfaces, by `NetworkInterfacePermissionId.N` and the five `network-interface-permission.*` filters; `MaxResults` 5-255, default 50. A name AWS does not document is refused with `InvalidParameterValue`, and a filter with no values matches nothing. |
| DeleteNetworkInterfacePermission | The interface's owner deletes a permission. Refused while the account it names has the interface attached to an instance, unless `Force` is `true`. |

An interface VPC endpoint has one ENI per selected subnet. `DescribeVpcEndpoints` returns those ENI IDs, and `DescribeNetworkInterfaces` reports `requesterManaged=true` for each one. This command lists interface VPC endpoint ENIs in the current region.

```bash
aws --endpoint-url http://localhost:4566 ec2 describe-network-interfaces \
  --filters Name=requester-managed,Values=true Name=interface-type,Values=vpc_endpoint \
  --query 'NetworkInterfaces[].NetworkInterfaceId'
```

A standalone ENI created via `CreateNetworkInterface` can also be handed to `RunInstances` as an instance's primary interface (`NetworkInterface.1.NetworkInterfaceId` / `NetworkInterface.1.DeviceIndex`) instead of letting the instance create its own implicit one, the pattern Terraform's `aws_instance` resource uses for `network_interface { network_interface_id = ... }`. AWS only allows this for a single instance per launch call; `RunInstances` rejects it otherwise with `InvalidParameterCombination`. An interface a service holds, such as an ECS `awsvpc` task's, is refused too, since AWS does not allow launching with a requester-managed interface; Floci answers with `InvalidNetworkInterface.InUse`, the code it uses for any interface in use (AWS documents no error code for this).

AWS takes one attribute per `ModifyNetworkInterfaceAttribute` call; Floci applies every attribute a call names. A route table's `CreateRoute` with a `NetworkInterfaceId` target is accepted but not recorded, since `Route` does not yet model an ENI target; a subsequent `plan` against such a route may show drift.

A standalone ENI created via `CreateNetworkInterface` can also be handed to `RunInstances` as an instance's primary interface (`NetworkInterface.1.NetworkInterfaceId` / `NetworkInterface.1.DeviceIndex`) instead of letting the instance create its own implicit one, the pattern Terraform's `aws_instance` resource uses for `network_interface { network_interface_id = ... }`. AWS only allows this for a single instance per launch call; `RunInstances` rejects it otherwise with `InvalidParameterCombination`.

The primary interface's `DeleteOnTermination` comes from the request's network-interface
specification or, when that specification is absent, the launch template. The default is
`true` for an interface created by the launch and `false` for an existing interface.
Setting it to `true` for an existing interface is rejected before launch.
Both instance and interface descriptions report the selected value. Stopping an instance
keeps the attachment; termination deletes an interface marked for deletion and returns
a retained interface to `available`, preserving its private address, groups, tags, and
Elastic IP association. A retained interface can be reused by a later launch. In container mode,
launch, start, and metadata restoration also synchronize its primary private address and
DNS name with the attached instance interface. AWS-faithful private-address mode keeps the
allocated address. Secondary private-address entries, tags, groups, and attachment identity
are preserved.

Launch-template `network-interface` tags apply to the interfaces created by
the launch. Request tags override matching template keys. Template interface tags
do not retag a supplied interface. Tags stay
visible through `DescribeTags` and `DescribeNetworkInterfaces` after retention.

#### Launches with several network interfaces

`RunInstances` gives each instance every interface it lists (`NetworkInterface.N`), or, where it lists
none, those of its launch template; Fleet and Auto Scaling launches give theirs the template's. The one of
`DeviceIndex` 0 is the primary interface, wherever the list has it. Each other one is created in its own
`SubnetId`, else in the primary's, with its own security groups, else the default group of that subnet's
VPC, and with its own description, addresses, prefixes and `DeleteOnTermination`; or, with a
`NetworkInterfaceId`, it is an existing interface of the caller, as the primary one may be. Fleet and Auto
Scaling launches leave out interfaces that exist already. IAM checks the subnet, the groups and the
interface of each. As the EC2 pages on
[attaching network interfaces](https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/network-interface-attachments.html)
and [IP addresses](https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/working-with-ip-addresses.html) say:

- each needs a device index of its own (`MissingParameter`, `InvalidParameterValue`), and all have to be in
  the instance's Availability Zone (`InvalidParameterCombination`);
- the instance type limits how many there are (`AttachmentLimitExceeded`), their network cards and the
  addresses of each; a type that Floci's catalog doesn't have is not limited;
- no instance gets an automatic public address, and `AssociatePublicIpAddress` `true` is refused
  (`InvalidParameterCombination`).

All of that is checked before the launch makes anything, and a launch that can't have an interface
nonetheless leaves none. AWS documents no error code for some of these; Floci's are its own reading. In
container mode an interface gets its device once the instance runs, as one that `AttachNetworkInterface`
attaches. An `efa-only` interface, which has no IP address, is left out, and an `efa` one is a plain interface.

#### Primary IPv6 address

`EnablePrimaryIpv6` of `CreateNetworkInterface`, `ModifyNetworkInterfaceAttribute` and `RunInstances`, or
`PrimaryIpv6` of an interface in `RunInstances` or a launch template, makes the interface's first IPv6
address its primary one: `isPrimaryIpv6` is `true` for it, and the
`network-interface.ipv6-addresses.is-primary-ipv6` filter finds its instance. An interface without an IPv6
address gets its primary one with the first address. As the EC2 pages on
[ModifyNetworkInterfaceAttribute](https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_ModifyNetworkInterfaceAttribute.html)
and [managing IP addresses](https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/managing-network-interface-ip-addresses.html)
say, it cannot be disabled or changed, and it is the primary one until the instance is terminated or the
interface is detached. Floci refuses to disable it and to unassign that address with `InvalidParameterValue`;
AWS documents no error code for either.

#### Network interface permissions

`CreateNetworkInterfacePermission` lets the account that owns an interface grant another account
`INSTANCE-ATTACH` over it, which `DescribeNetworkInterfacePermissions` lists to the owner. Only the
owner can grant: another account's interface is `InvalidNetworkInterfaceID.NotFound`, as it is to
every other action of an account without a permission.

Floci accepts any ordinary 12-digit AWS account ID as an `INSTANCE-ATTACH` grantee.
This is a Floci compatibility choice: AWS requires an AWS-authorized grantee account,
so an ordinary account accepted here can be rejected by AWS with `OperationNotPermitted`.

A repeated grant of the same permission to the same account answers the grant already in place.
AWS documents no duplicate error for it; this is Floci's choice. Grants are kept on the interface,
so they go when it is deleted.

#### Interface and VPC endpoint IAM resources

Resource-tag conditions use every concrete EC2 resource ARN's stored tags, including when a request
from another service names an EC2 ARN. The lookup follows the ARN's account and Region; an omitted
account, as on an image ARN, uses the caller's account.
An untagged resource does not inherit another resource's tags. Wildcard resources retain their
existing request context. Generated tag prefixes and per-target checks remain in effect.


With IAM enforcement enabled, the generated request-resource catalog checks interface and VPC
endpoint operations on their resource ARNs. Creating an interface also names its subnet and security
groups; creating an endpoint also names its VPC, subnets, security groups and route tables.
`ModifyVpcEndpoint` includes both added and removed resources. Tag requests recognize the interface
ID prefix supplied by the pinned botocore model. Endpoint, attachment and endpoint-service IDs
without a model-backed prefix remain checked on `*`.

`DetachNetworkInterface` resolves the attachment the caller may detach in its Region (one of its
interfaces, or another account's interface attached to one of its instances), then checks the
instance in the instance's account and the interface in the caller's account. An attachment that cannot be resolved uses the caller's
`instance/*` and `network-interface/*` resources for authorization before the service reports it
missing. `DescribeNetworkInterfaces` and `DescribeNetworkInterfacePermissions` remain checked on
`*`. Cross-account attachment follows the explicit interface permission described below.

The account granted `INSTANCE-ATTACH` can then `AttachNetworkInterface` the interface to one of
its own instances, as the [CreateNetworkInterfacePermission](https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_CreateNetworkInterfacePermission.html)
reference documents. The interface stays the owner's: the owner's `DescribeNetworkInterfaces`
shows it `in-use`, with the attachment's `instanceOwnerId` naming the instance's account, and the
`attachment.instance-owner-id` filter selects on it. The instance's `networkInterfaceSet` lists it
with the owner's `ownerId`. An account without the grant is answered
`InvalidNetworkInterfaceID.NotFound`, as before.

`DeleteNetworkInterfacePermission` follows the
[API reference](https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_DeleteNetworkInterfacePermission.html):
while the account a permission names has the interface attached to an instance, the permission is
deleted only with `Force`, and the attachment stays. AWS documents no error code for the refusal;
Floci answers `OperationNotPermitted`.

The account granted `INSTANCE-ATTACH` can also tag the interface with `CreateTags`. As
[Tag your Amazon EC2 resources](https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/Using_Tags.html)
says of public and shared resources, those tags are available only to the account that assigned them:
its `DescribeTags` lists them, and the owner's `DescribeTags` and `DescribeNetworkInterfaces` do not,
nor does it see the owner's. That a permission makes an interface such a shared resource is Floci's
reading; AWS does not name interfaces there. Under IAM enforcement the request is checked on the
interface's ARN in the caller's account, as `AttachNetworkInterface` is, and a condition on
`aws:ResourceTag` reads the caller's own tags, as the page says: "each AWS account must assign its
own set of tags to control access to the resource". Once the permission is
deleted `CreateTags` is `InvalidNetworkInterfaceID.NotFound` again, while tags already set stay,
and `DeleteTags` removes them, until the interface is deleted.

AWS documents nothing else about an interface attached across accounts (how the instance's account
describes, detaches or deletes it), so Floci keeps its account isolation there: to the
instance's account it is still another account's interface: `DescribeNetworkInterfaces` does not list
it, and a request to change, lend or delete it, or to give it an address, is
`InvalidNetworkInterfaceID.NotFound`. What the owner changes on it (its groups, description,
source/destination check and `DeleteOnTermination`, or its assigned IPv6 addresses and prefixes) is
on the instance as well, and the instance's type limits how many addresses the owner can assign. The
owner detaches it as any attachment of its interface, and terminating the instance returns it to
`available`, or deletes it once the owner set `DeleteOnTermination`. Under IAM enforcement, until
`INSTANCE-ATTACH` is modelled as the resource-side grant, an interface owner cannot detach its
interface from another account's instance: the request is checked on that instance in the instance's
account, which grants the owner nothing.

An earlier Floci could store such an interface in both accounts. Where the start can't tell whose it is, it keeps both
entries and logs a warning ("Kept the records that accounts ..."). It is one interface all the same: whichever account
attaches or detaches it, both show it `in-use` or `available`, and while an instance of either has it, attaching it or
launching with it is `InvalidNetworkInterface.InUse`.

While an instance has such an interface, only the account from whose entry it was attached can change its security
groups and its addresses, its Elastic IP address too. The other account gets `AuthFailure`: let the attaching account
make the change, or detach the interface first.


### Volumes

| Action | Description |
|--------|-------------|
| CreateVolume | Creates an EBS volume record. A request with neither `Size` nor `SnapshotId` fails with `MissingParameter` ("The request must contain the parameter size/snapshot"), a dry run included, and a zone name the Region can't have with `InvalidZone.NotFound` ("The zone 'us-east-1zz' does not exist."), a dry run included (measured); a negative `Size` fails with `InvalidParameterValue`, then a volume type CreateVolume does not know with `UnknownVolumeType` ("Unsupported volume type 'gp9' for volume creation."; type names match ignoring case, as on AWS), and a size outside the volume type's range with `InvalidParameterValue`: at least 1 GiB for `gp2`, `gp3`, `gp3a` and `standard`, 4 GiB for `io1`, `io2` and `io2a` and 125 GiB for `st1` and `sc1`, and at most 16384 GiB for `gp2`, `io1`, `st1` and `sc1`, 65536 GiB for `gp3`, `gp3a`, `io2` and `io2a` and 1024 GiB for `standard` (`Size=0` without a snapshot included; with one, `0` counts as unset). `Iops` for a type that takes none fails with `InvalidParameterCombination` ("The parameter iops is not supported for gp2 volumes."), as does an `io1`, `io2` or `io2a` volume without it ("The parameter iops must be specified for io1 volumes."), both before the size range; after it, IOPS outside the type's range (100 up to 64000 for `io1`, 256000 for `io2` and `io2a`, 80000 for `gp3` and `gp3a`) or over its IOPS per GiB of the volume's size (50 for `io1`, 1000 for `io2` and `io2a`, 500 for `gp3` and `gp3a`, waived for `gp3` at exactly its 3000 baseline and for `gp3a` from 1000 to 3000) fail with `InvalidParameterValue`, then `Throughput` for a type other than `gp3` and `gp3a` with `InvalidParameterCombination`, and `Throughput` over 2000 MiB/s, or over 0.25 MiB/s per IOPS counting at least 3000 IOPS, with `InvalidParameterValue`. A negative `Iops` or `Throughput` fails as a negative `Size` does, before an unknown type. Each of these was measured by dry run. A `gp3` or `gp3a` volume asking less than 3000 IOPS or 125 MiB/s, or naming neither, is made with 3000 IOPS and 125 MiB/s, as AWS raises rather than refuses them (measured with real calls). A `gp2` volume is made with its baseline as its IOPS, 3 per GiB of its size, at least 100 and at most 16000, as `DescribeVolumes` reports a gp2 volume's baseline. A volume stored before Floci gave its type this baseline gets it when Floci starts. With `SnapshotId`, the volume takes the snapshot's size unless `Size` names a larger one (a smaller `Size` is raised to the snapshot's, as AWS does, rather than refused), the range, and the IOPS and throughput checks, applying to the size the volume gets once the snapshot is found (8 GiB from a snapshot `RegisterImage` recorded without a size), and is encrypted when the snapshot is; `Encrypted=false` for an encrypted snapshot fails with `InvalidParameterCombination` and makes no volume; a dry run of it is answered with `DryRunOperation`, as AWS answers it (measured). A snapshot the Region does not hold fails with `InvalidSnapshot.NotFound` ("Snapshot does not exist"), a dry run included. A volume from a snapshot that holds data is `creating` until the data is copied into it, then `available` ([Snapshot data](#snapshot-data)); a snapshot still `pending`, or in `error`, fails with `IncorrectState`. |
| DescribeVolumes | Lists or returns stored EBS volume records. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. Filters narrow by `volume-id`, `status`, `volume-type`, `availability-zone`, `encrypted`, `snapshot-id`, `size`, `multi-attach-enabled`, the `attachment.*` fields and tags; so do `create-time` and `availability-zone-id`. No volume is fast-restored or managed by an AWS service, so `fast-restored` and `operator.managed` match `false` and `operator.principal` matches none; an undocumented name fails with `InvalidParameterValue`. |
| DescribeVolumeStatus | Reports the status checks of EBS volumes. Every volume is `ok`: `io-enabled` is `passed`, and `io-performance` is `normal` for a `gp3`, `io1` or `io2` volume attached to an instance and `not-applicable` for any other. Events, actions, the performance of an attachment and the initialization state of a volume made from a snapshot are not reported, so a filter on one of them matches no volume. A filter name AWS does not document is refused with `InvalidParameterValue`. `MaxResults` and `NextToken` page as in `DescribeVolumes`, but a page holds at most 1,000 volumes, and `MaxResults` together with volume IDs is refused with `InvalidParameterCombination`. |
| DeleteVolume | Deletes an EBS volume and its data. One whose data could not be removed stays, in state `deleting`: it can be neither attached nor snapshotted, and deleting it again finishes the job. A volume id AWS wouldn't form is refused as malformed (`InvalidParameterValue`), a dry run included. `DryRun=true` is answered with `DryRunOperation` once the volume exists, attached or not, as AWS answers it (measured). |
| ModifyVolume | Modifies size, type, IOPS, throughput, or multi-attach settings of an EBS volume record. The volume it would make is checked as CreateVolume checks a new one, at the target size and type, with CreateVolume's errors: a negative `Iops` or `Throughput`, an unknown type (`UnknownVolumeType`), a smaller size ("New size cannot be smaller than existing size", `Size` 0 included), `Iops` for a type that takes none or none for io1, io2 and io2a, the IOPS range and IOPS per GiB, the size range, and the `Throughput` checks, in that order (IOPS before size, unlike CreateVolume). A volume keeping its type keeps its IOPS and throughput, which are checked at the new size; a volume changing type gets only what the request names (a gp3 or gp3a target gets at least 3000 IOPS and 125 MiB/s, as CreateVolume gives them, and one made from gp2 keeps gp2's performance where that is higher), and a gp2 volume holds its baseline IOPS at its new size. Each refusal was measured with real calls; a dry run answers `DryRunOperation` before any of them, as AWS's dry run checks none of them. |
| DescribeVolumesModifications | Reports the current modification state for EBS volumes. Every documented filter name (`modification-state`, `original-*`, `target-*`, `originalMultiAttachEnabled`, `targetMultiAttachEnabled`, `start-time`, `volume-id`) is answered from the stored modification, and a value the modification does not carry matches nothing. A name AWS does not document, including a tag filter, is refused with `InvalidParameterValue` instead of matching every modification. A filter with no values matches nothing. |
| AttachVolume | Attaches a volume to an instance at the requested device; returns the attachment in `attaching` state. A volume still `creating` from a snapshot is accepted, a dry run included, as AWS accepts it; Floci answers once the snapshot's data is in the volume, so the instance never sees the device without it. A volume in `error` fails with `IncorrectState`. `DryRun=true` is answered with `DryRunOperation` once the volume and the instance exist, before the volume's and the device's use are checked, as AWS answers it (measured). |
| DetachVolume | Detaches a volume from an instance, optionally forced; returns the attachment in `detaching` state. |

An encrypted volume reports the KMS key it was created with as `kmsKeyId` in `CreateVolume` and `DescribeVolumes`: the `KmsKeyId` of the `CreateVolume` request or of the launch's block device mapping (a launch template's included), or else its encrypted snapshot's while encryption by default is off, or else the region's default EBS key as `GetEbsDefaultKmsKeyId` reported it then (`alias/aws/ebs` until `ModifyEbsDefaultKmsKeyId` sets another). As on AWS, the volume reports the key's ARN however it was named (a key id, key ARN, alias name or alias ARN, the AWS-managed `alias/aws/ebs` included), resolved through Floci's KMS in the volume's account and Region. A key KMS doesn't know is answered as given, for a volume that is then withdrawn: see [EBS volumes encrypted with a KMS key](#kms-keys). A volume that is not encrypted has no key. AWS refuses a `KmsKeyId` without `Encrypted=true`, even with encryption by default on; Floci accepts it, and the volume keeps the key only when encryption by default, or for a launch volume an encrypted snapshot, makes it encrypted. Volumes stored before Floci kept keys report none.

When `floci.services.ec2.volume-block-devices` is enabled (the default), attached EBS volumes are backed by real Linux loop devices inside running instance containers and synthesized EKS cluster node containers:
- **Storage mechanism**: Backing sparse raw image files are allocated in Floci storage under `floci-aws-ec2-volumes` (named volume or host path). A privileged helper container (`floci-aws-ec2-volume-helper`, running `floci.services.ec2.volume-helper-image`, in the published images the network helper of the same release, by digest, else `floci/ec2-volume-helper:local`, which Floci builds itself from `alpine:3.21` with `zstd`, `blkid`, `e2fsprogs` and `losetup` added, as it builds its network helper; if that build fails, offline for example, the helper runs `alpine:3.21` alone, with a warning, so volumes work, snapshots hold no data and an instance of an image with data mounts of its own fails to launch; any other image is used as it is) manages Linux loop devices via `losetup`. Floci creates this helper with Docker's `none` network mode. When Floci finds a helper left by an earlier run on another network mode, it replaces the helper before using it. It starts on the first volume operation and is removed when Floci shuts down; the backing files stay in storage. When EC2 keeps its records in memory (`FLOCI_STORAGE_MODE=memory`, or EC2's own mode), no later start can find the volumes and snapshots again, so the shutdown also deletes the backing files, the snapshots' data and the Docker volumes of image-owned mounts of those in its records, but for volumes an instance still running holds. It deletes nothing that it neither has a record of nor wrote itself, such as what an earlier run with persistent records left, and nothing that [seed files](#records-from-seed-files) name. A reset (`POST /_floci/state/reset`) deletes the backing files and the snapshots' data of the volumes and snapshots in its records the same way, whatever the storage mode, so several Flocis on one Docker host can keep theirs in the same volume. No Floci deletes what a run with records in memory left when it was killed; once no Floci, a stopped one included, keeps volumes or snapshots in the Docker volume `floci-aws-ec2-volumes`, `docker volume rm` does. Shutting down releases the loop devices of the volumes in its records, except those of volumes attached to an instance whose container is still running, such as an EKS node or cluster container left running with `FLOCI_SERVICES_EKS_KEEP_RUNNING_ON_SHUTDOWN` ([EKS: Clusters survive a restart](eks.md#clusters-survive-a-restart)): a loop device released while the instance has it mounted would go on its next unmount, leaving its device node with nothing behind it, so it stays bound and the restarted Floci reuses it. A container whose state Docker cannot tell counts as running, and a shutdown that could not list the attachments keeps every loop device. A reset releases them too, except those of image-owned mounts: a Docker volume's backing file keeps its binding until the volume that owns it is deleted. A loop device detached while it was in use, as an earlier release's shutdown did, is not protected: it is still released on its instance's next unmount, and Floci logs a warning naming the loop device, the volume and the instance when it restores such a device. When upgrading from such a release with instances or EKS clusters kept running, stop them before the upgrade, so their loop devices are released and the new release binds new ones. A volume that loses its device after such an upgrade gets a new loop device when Floci restarts once more.
- **Target device nodes**: Inside target instance containers, the corresponding device node is created at the requested path (for example `/dev/xvdf` or `/dev/sdf`) using `mknod` or a symlink to the loop device, matching the exact size specified during volume creation. Target containers can format filesystems (such as ext4 or xfs), mount them, and persist data across detach and reattach. The data volumes a launch creates from its block device mappings have their device nodes by the time the instance is running, before its UserData runs, in an instance container that runs privileged (see the next item for an unprivileged one).
- **Restart reconciliation**: When an instance container stops and starts, or when Floci restarts, attached volume device nodes are automatically restored inside the target container. Backing raw files remain preserved across reboots in persistent storage.
- **After a killed Floci**: A Floci that is killed releases no loop device. If its storage is then removed, for example with `docker compose kill` and `docker compose down --volumes`, the devices stay bound to deleted files and keep their space until the host restarts. The next Floci on the daemon releases them when it starts its volume helper, one that is still open when it is last closed. `losetup --list | grep 'vol-.*(deleted)'` shows them, and `sudo losetup --detach /dev/loopN` releases one by hand.
- **Metadata-only tracking**: Disabling `floci.services.ec2.volume-block-devices`, EC2 mock mode, unavailable Docker, or a missing or stopped target container retains metadata-only attachment without failing the API call. So does an unprivileged instance container, the default: a volume attached to it, at launch or later, gets no device node, because Floci does not replace the device nodes Docker gives such a guest for its image-owned data mounts (see [Image-owned data-volume mounts](#image-owned-data-volume-mounts)). A guest that needs EBS volumes as raw block devices needs `FLOCI_SERVICES_EC2_ALLOW_PRIVILEGED_INSTANCES=true` with security-group enforcement off, which runs its container privileged; privileged guest code controls the Docker host (see [Configuration](#configuration)). Stopped instances have their device nodes restored when started. Once physical attachment is attempted, helper, loop-device, or guest device-creation failures return `InternalError` without recording a successful attachment; partial guest devices and loop devices allocated by the failed attempt are cleaned up on a best-effort basis so attachment can be retried. Reused loop devices are retained on failure. Insufficient privileges can cause these failures. Restart reconciliation logs device-restoration failures and keeps the existing attachment records for a later retry.
- **Platform requirements**: Requires a Linux Docker environment (native Linux Docker daemon, or Colima / Docker Desktop with a Linux virtual machine). Legacy arbitrary loop-device access requires the explicit privileged-instance opt-in. The managed image-volume contract below maps its declared devices and named volumes explicitly instead of granting blanket device access.
- **Unmodeled aspects**: Multi-attach is tracked at metadata level only. Ordinary volumes start unformatted; the opt-in image mount contract below can prepare ext4. Volume encryption at the block layer is not modeled. Root volume backing is logical (container rootfs); when `DeleteOnTermination` is enabled, termination removes its metadata and tags without invoking a raw block-device helper. Failed-launch rollback also skips that helper when deleting a logical root that termination preserved. Data volumes still use their backing-storage cleanup; `ModifyVolume` updates recorded root volume metadata without modifying container storage, while EBS data volume size increases expand the underlying raw backing file and refresh any attached loop device. Volume type, IOPS, and throughput changes remain recorded metadata without altering device characteristics.

- **Deletion failures**: When the block-device manager is available but cannot delete a volume's backing storage, deletion returns `InternalError` and retains the volume record and tags for retry; after `DeleteVolume` the volume is then `deleting`. A failed detach or a loop still held open preserves the backing file. Deletion attempts each detach once and returns while the file is still in use, so closing that handle cannot make a timed-out cleanup process erase data after the API returns. Retry deletion after releasing the handle. Container-backed termination ends volume attachments only after guest teardown, using the original caller's account. If that asynchronous cleanup fails, it logs the failure and preserves the volume for reconciliation or retry. A refused launch also removes its newly created volumes after successful teardown, including volumes whose original deletion policy would retain them. Rollback preserves that policy when termination fails and never deletes a volume still attached elsewhere. Cleanup after a failed launch and launch rollback also preserve storage on deletion failure.

Validation matches AWS behavior:
- Unknown volumes are rejected with `InvalidVolume.NotFound`.
- Decreasing volume size is rejected with `InvalidParameterValue`.
- Modification validates the target type's size, IOPS, throughput, and performance ratios before resizing backing storage or updating volume metadata. It uses the same limits as `CreateVolume`.
- Omitted or zero performance values retain their existing provisioning when the volume type stays the same. A type change to io1, io2 or io2a has to name `Iops`, and one to gp3 or gp3a gets the baseline; a gp2-to-gp3 change with both performance fields omitted preserves source performance when it exceeds gp3's baseline.
- Increasing gp2 size recomputes its size-based IOPS metadata. Provisioned gp3, io1, and io2 IOPS remain unchanged during a size increase unless explicitly updated.
- Unsupported parameters (such as `Throughput` on volumes other than gp3 and gp3a or `Iops` on non-provisioned IOPS volume types) are rejected with `InvalidParameterCombination`.
- When querying `DescribeVolumesModifications` with an explicit volume ID for an unmodified volume, the request fails with `InvalidVolumeModification.NotFound`. Listing or filtering without explicit IDs returns only modified volumes.

### Snapshots

| Action | Description |
|--------|-------------|
| DescribeSnapshots | Lists or returns stored snapshots, filterable by id, owner, tag key and tag value. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. A filter name that is not one of AWS's snapshot filters (`tag:<key>`, `tag-key` and `tag-value` included) is `InvalidParameterValue`. |
| CreateSnapshot | Snapshots a volume. The snapshot takes the volume's size and encryption, is owned by the caller and accepts `snapshot` tags from `TagSpecification`. |
| DeleteSnapshot | Deletes a snapshot, its tags and its data. A snapshot a registered AMI still uses fails with `InvalidSnapshot.InUse`. A `pending` snapshot can be deleted. |
| CopySnapshot | Copies a snapshot, with its data, from `SourceRegion` into the request's region as a new snapshot the caller owns. A source still `pending` is accepted, a dry run included, as AWS accepts it: the copy is `pending` until the source's data is in, then gets it, or ends in `error` with the source if the source's copy fails. A source in `error` fails with `IncorrectState`. |
| DescribeImageAttribute | Returns an owned image's launch permission account IDs. |
| ModifyImageAttribute | Adds or removes nested launch permission account IDs on an owned image. |
| DescribeSnapshotAttribute | Returns an owned snapshot's create-volume permission account IDs. |
| ModifySnapshotAttribute | Adds or removes nested create-volume permission account IDs on an owned snapshot. |

Snapshot creation requires a volume that is available, in-use or still creating from a snapshot, and stores independent snapshot tags without inheriting volume tags. Regional placement is supported; Outposts and local placement are rejected. Deleting the source volume leaves its snapshots intact, and deleting a snapshot leaves the source volume intact.

`CreateSnapshot` answers `pending`, as AWS does. A snapshot that holds data stays `pending`, at `0%` progress, until the volume's data is copied, and is then `completed` at `100%` ([Snapshot data](#snapshot-data)); one that holds none is `completed` on the first poll. A copy reports `vol-ffffffff` as its volume, stays encrypted when its source is, and is encrypted when `Encrypted=true` or the destination region's encryption by default says so. The source's tags are not copied. An encrypted snapshot reports its key as `kmsKeyId`: its volume's, or for a copy the one `KmsKeyId` names, else the AWS-managed key when the source is encrypted and encryption by default is off in the destination region, else that region's default key. A snapshot stored before Floci kept snapshots' keys reports none and counts as encrypted with the AWS-managed key. All three actions honor `DryRun`: a request the real call would refuse keeps that error, and one that would succeed returns `DryRunOperation` and changes nothing.

CloudFormation creates [`AWS::EC2::Snapshot`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-ec2-snapshot.html); `Ref` returns the snapshot's ARN. The stack waits until the snapshot is `completed`, and one that ends in `error` fails it. `Tags` change in place, and another `VolumeId` or `Description` replaces the snapshot. A stack doesn't delete a snapshot that a registered AMI uses.

[`AWS::EC2::SnapshotBlockPublicAccess`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-ec2-snapshotblockpublicaccess.html) is the setting of `EnableSnapshotBlockPublicAccess` for the stack's Region; `Ref` returns the account ID. A create writes over the state that is there, a rollback puts that state back, and a delete unblocks public access.

#### Snapshot data

With volume block devices on (see [Volumes](#volumes)), a snapshot keeps a copy of its volume's data, and a volume made from it, by `CreateVolume` or by a launch's block device mapping, starts with that data:

- **Taking a snapshot**: `CreateSnapshot` answers at once and copies the volume's backing file into `snapshots/<snapshot id>.raw.zst` in the same storage in the background, compressed with zstd (level 3, every core), so unused space, all zeros, costs next to nothing. The copy reads the whole volume and is not frozen in time: what an instance writes to the volume while it runs may or may not be in the snapshot, so stop writing, or unmount, first for a consistent one. `CreateSnapshot` pins the volume's file with a hard link before it answers, so deleting the volume afterwards does not take the data away; where the storage allows no hard link, the snapshot is in `error` at once, rather than read later from a file a delete may have taken. A volume in `error` fails with `IncorrectState`; one still `creating` from a snapshot is accepted (a dry run measured on AWS), and its snapshot takes the data of the snapshot it is being made from. A copy that fails leaves the snapshot in `error`, with the reason as its `StateMessage`. A volume never attached since it was created has only zeros, and so has its snapshot.
- **Making a volume from one**: `CreateVolume` answers `creating` and writes the snapshot's data back into the volume's backing file in the background, as a sparse file grown to the volume's size, then reports it `available`; a copy that fails leaves it in `error`, and so does a `ModifyVolume` that grew it while it was `creating` if its file cannot then be grown. The snapshot's file is pinned the same way, so deleting the snapshot afterwards does not affect the volume; where the storage allows no hard link, the file is kept until the copy has read it. A volume a launch makes from a snapshot has the snapshot's file pinned by the launch and gets its data while the instance starts, before its block device is created, or at an `AttachVolume` to another instance if it was detached before then; a `ModifyVolume` that grows it before then grows its file once the data is in. A `CreateVolume` (a dry run included, as measured on AWS) or a launch naming a snapshot still `pending`, or in `error`, fails with `IncorrectState`.
- **Copying and deleting**: `CopySnapshot` gives the copy the same data, as a hard link where the storage allows one, since a snapshot's data never changes; where it allows none it copies the file, and a `DeleteSnapshot` of the source meanwhile does not wait for the copy. `DeleteSnapshot`, and `DeregisterImage` with `DeleteAssociatedSnapshots=true`, delete it. A reset deletes the data of this Floci's own snapshots, as it does its volumes' ([Volumes](#volumes) says what stays), and cuts short the copies started before it: one still queued does not run, and one running records nothing once it ends.
- **Restarts**: a snapshot still `pending` when Floci stops is in `error` after the restart, as the volume may have changed since it was taken. A volume still `creating` starts its copy again, as the snapshot does not change; if Docker does not answer at the restart, the copy fails and the volume is in `error`, while its snapshot keeps the data.
- **Snapshots without data**: a snapshot taken without volume block devices (mock mode, `floci.services.ec2.volume-block-devices` off, Docker unavailable), with a helper image that has no `zstd` (Floci logs a warning once), of an instance's root volume, whose data is the container's own file system, of a volume an image mounts ([Image-owned data-volume mounts](#image-owned-data-volume-mounts)) or one attached to a guest VM, whose emulator keeps the disk elsewhere, or by `CreateImage`, and every snapshot stored before snapshots held data, holds none: it is `completed` at once, and a volume made from it gets its size and encryption but starts empty. A snapshot that holds data needs `zstd` in the helper to be restored: a volume made from it with a helper image without it ends in `error`.
- **Volumes that start empty all the same**: a launch volume its image mounts is formatted, and one attached to a guest VM gets an empty disk, whatever the snapshot it is made from holds.
- **Shared and encrypted snapshots**: a volume made from an unencrypted snapshot another account shares gets its data too, as does one from a shared AMI's snapshot. A volume whose KMS key the caller may not use is withdrawn, and a snapshot copy ends in `error`; neither gets any of it.
- **Not modeled**: snapshots are full copies, not incremental ones sharing blocks with the volume's earlier snapshots, and not point-in-time (see above); `CreateImage` takes metadata-only snapshots.

### Flow Logs

| Action | Description |
|--------|-------------|
| CreateFlowLogs | Creates flow logs for the given resources; returns one flow log id per resource. A `vpc-flow-log` `TagSpecification` tags each one, and `DescribeFlowLogs` returns the tags. `DestinationOptions` (`FileFormat`, `HiveCompatiblePartitions`, `PerHourPartition`) are stored and returned by `DescribeFlowLogs`; an `s3` flow log created without them reports `plain-text`, `false`, `false`, and a `cloud-watch-logs` flow log omits the element. A partition flag that is not a boolean is refused. The partition flags give the files' prefix, as AWS's [Flow log files](https://docs.aws.amazon.com/vpc/latest/userguide/flow-logs-s3-path.html) page lists it: `AWSLogs/<account>/vpcflowlogs/<region>/<year>/<month>/<day>/`, a folder for the hour below it with `PerHourPartition`, and `<name>=<value>` folders with `HiveCompatiblePartitions`; the files are plain text whatever `FileFormat` says. `DeliverCrossAccountRole` and `TagFieldSpecification` (one to three entries, each a resource type of `network-interface`, `instance` or `auto-scaling-group` with one or two tag keys of 1 to 128 characters) are stored and returned by `DescribeFlowLogs`; no role is looked up and records do not carry the tag values. A request naming a VPC, subnet, network interface, transit gateway or transit gateway attachment that does not exist is refused whole (`InvalidVpcId.NotFound`, `InvalidSubnetId.NotFound`, `InvalidNetworkInterfaceId.NotFound`, `InvalidTransitGatewayID.NotFound`, `InvalidTransitGatewayAttachmentID.NotFound`), dry run or not, and nothing is created, as AWS answers it. So is one for a flow log that is there already, on the same resource with the same settings and destination (`FlowLogAlreadyExists`). Settings AWS refuses are refused, [see below](#settings-of-a-flow-log). `DryRun=true` is answered with `DryRunOperation` once the request is one Floci would carry out, and nothing is created. |
| DescribeFlowLogs | Lists stored flow logs, optionally filtered by id. `deliver-log-status`, `flow-log-id`, `log-destination-type`, `log-group-name`, `resource-id`, `traffic-type`, `tag-key` and `tag:<key>` filters are answered from the flow log, and a filter with no values matches nothing. A name AWS does not document is refused with `InvalidParameterValue` instead of listing every flow log. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. |
| DeleteFlowLogs | Deletes the named flow logs. One ID that names no flow log of the account and region refuses the request with `InvalidFlowLogId.NotFound`, a malformed one with `InvalidParameterValue`, and none is deleted. `DryRun=true` is answered with `DryRunOperation` and deletes nothing. |

#### Settings of a flow log

`CreateFlowLogs` refuses these with AWS's code and text, and a stack's `AWS::EC2::FlowLog` fails with them:

| Refused | Code |
|---|---|
| A `ResourceType`, `TrafficType`, `LogDestinationType` or `FileFormat` that is none of [those AWS lists](https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_CreateFlowLogs.html), in the case AWS writes them; a malformed `ResourceId`; a `LogDestination` that is no ARN; a `LogFormat` that is not `${field}`s separated by spaces | `InvalidParameterValue` |
| A `MaxAggregationInterval` other than 60 or 600 | `InvalidParameter` |
| A `LogFormat` with a field neither the [records of a VPC](https://docs.aws.amazon.com/vpc/latest/userguide/flow-log-records.html) nor [those of a transit gateway](https://docs.aws.amazon.com/vpc/latest/tgw/tgw-flow-logs.html) have | `InvalidParameter` |
| Both `LogGroupName` and `LogDestination`, or neither; a `LogGroupName` for another destination type than `cloud-watch-logs` | `InvalidParameter` |
| `cloud-watch-logs` without `DeliverLogsPermissionArn`, or with the ARN of something else than a log group | `InvalidParameter` |
| `s3` with `DeliverLogsPermissionArn`, and `DestinationOptions` for another type than `s3` | `InvalidParameter` |
| `kinesis-data-firehose` with the ARN of something else, or of a stream in another Region, or with only one of `DeliverLogsPermissionArn` and `DeliverCrossAccountRole` | `InvalidParameter` |

The form of the members is checked first, then whether the resources are there, then the rest. A field Floci has no
value for is `-` in every record, and the version of a record is the highest of its fields' versions. Flow logs stored
earlier with such settings stay and are delivered as before; only a field AWS does not have no longer raises the version
of the record. Two things differ from AWS: without `LogDestinationType`, the type is `s3` when `LogDestination` is not
the ARN of a log group, where AWS's default is `cloud-watch-logs`; and with IAM enforcement off, or for a delivery
stream, nobody checks that the destination is there.

With IAM enforcement on, a flow log's files go to its S3 bucket only where the bucket's
policy lets `delivery.logs.amazonaws.com` read the bucket's ACL (`s3:GetBucketAcl`) and
write them (`s3:PutObject` with the `bucket-owner-full-control` ACL), for
`aws:SourceAccount` the flow log's account and `aws:SourceArn`
`arn:aws:logs:<region>:<account>:*`. `CreateFlowLogs` adds what the policy lacks when the
caller's account owns the bucket and the caller may `s3:GetBucketPolicy` and
`s3:PutBucketPolicy` on it, unless a statement has `NotAction` or `NotPrincipal`.
Otherwise the resource is listed under `unsuccessful` with code `400` and `Access Denied for
LogDestination`, or `LogDestination: <bucket> does not exist` where there is no such bucket, and
no flow log is created for it; a stack's `AWS::EC2::FlowLog` fails. Each delivery is
checked again. A bucket that encrypts by default with SSE-KMS takes the files only where the
policy of its key lets `delivery.logs.amazonaws.com` `kms:GenerateDataKey` for the same source
account and ARN, which AWS leaves to the key's owner to add; an AWS managed key's policy lets in
no service, and AWS says to use a customer managed key. The flow log is created all the same, and
delivers once the key's policy allows it. See [Amazon S3 bucket permissions for flow
logs](https://docs.aws.amazon.com/vpc/latest/userguide/flow-logs-s3-permissions.html) and
[Logs sent to Amazon
S3](https://docs.aws.amazon.com/AmazonCloudWatch/latest/logs/AWS-logs-infrastructure-S3.html).
With enforcement off nothing is checked and no policy is changed.

With IAM enforcement on, a flow log that goes to Amazon S3 or Amazon Data Firehose also needs
`logs:CreateLogDelivery` of who creates it, and `logs:DeleteLogDelivery` of who deletes it, each on
`*`, as [Create a flow log that publishes to Amazon
S3](https://docs.aws.amazon.com/vpc/latest/userguide/flow-logs-s3-create-flow-log.html) lists them.
Without one the request is refused whole with `UnauthorizedOperation`, dry run or not; no AWS page
says how AWS answers it. An `AWS::EC2::FlowLog` asks who runs the stack operation for the first when
it is created and for the second when it is deleted, as CloudFormation's own handlers list them.

CloudFormation `AWS::EC2::FlowLog` accepts `LogGroupName`, including a `Ref`
to an `AWS::Logs::LogGroup`, and infers `cloud-watch-logs` when the destination
type is omitted. A CloudWatch Logs ARN in `LogDestination` also supplies the
group name. Tag updates preserve the flow log ID when its destination is
unchanged. Changing or removing the group, `DeliverCrossAccountRole` or
`TagFieldSpecifications` requires replacement, which Floci currently rejects with
`ValidationError`. With IAM enforcement on, creating the flow log from a template
needs `iam:PassRole` on `DeliverLogsPermissionArn`, as `CreateFlowLogs` does.

### Spot Instances

| Action | Description |
|--------|-------------|
| RequestSpotInstances | Requests spot instances from a launch specification; returns the created spot instance requests. |
| DescribeSpotInstanceRequests | Lists spot instance requests, optionally filtered by id. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. The filters answered are `spot-instance-request-id`, `state`, `instance-id`, `type`, `spot-price`, `status-code`, `status-message`, `product-description`, `create-time`, `launch.image-id`, `launch.instance-type`, `launch.key-name`, `launch.group-id`, `launch.group-name`, `network-interface.subnet-id` and the tag filters; the other documented names (a fault, an Availability Zone or launch group, the launch block devices, kernel, RAM disk and monitoring, the launched zone, the validity window and the remaining network interface settings) match no request, because Floci does not keep them. A name AWS does not document is refused with `InvalidParameterValue` instead of matching every request. |
| CancelSpotInstanceRequests | Cancels the named spot instance requests, returning each id with its new state. |
| DescribeSpotPriceHistory | Returns synthetic spot price history for known instance types across modeled availability zones. |

`RequestSpotInstances` preserves the original base64 user data in the Spot request
and launched instance. Binary and gzip payloads remain intact when described or
retrieved through IMDS; script execution uses the same bounded decoder as
`RunInstances`. Invalid base64, oversized payloads and malformed gzip return
`InvalidParameterValue` before launch. Older stored Spot requests without the
original encoding return base64 derived from their saved UTF-8 text.

Spot prices returned by `DescribeSpotPriceHistory` are synthetic and derived deterministically from instance type specifications: `((vcpu * 0.0016) + (memoryGiB * 0.0012)) * (1.0 + (azOffset * 0.03))`, formatted to six decimal places. They bear no relation to real AWS spot prices and are intended for testing cost-aware schedulers rather than spend estimation. Supported filters are `availability-zone`, `availability-zone-id`, `instance-type`, `product-description`, `spot-price`, and `timestamp`. Pagination is supported via `MaxResults` and `NextToken`.

### EC2 Fleet

| Action | Description |
|--------|-------------|
| CreateFleet | Creates a fleet of type `instant`, `request` or `maintain` (the default) from up to 50 launch template configurations and their overrides. An `instant` fleet launches its whole target capacity while the request waits and answers its instances; if one launch fails, the others are taken back and the request fails. The other types answer only `fleetId` and launch in the background. `DryRun` is answered once every launch has been resolved. |
| DescribeFleets | Lists fleets, by `FleetId` or filtered by `activity-status`, `excess-capacity-termination-policy`, `fleet-state`, `replace-unhealthy-instances`, `type` and `tag:<key>`. As on AWS, an `instant` fleet is returned only when its ID is given. |
| DescribeFleetInstances | Lists the running instances of a `request` or `maintain` fleet, optionally filtered by `instance-type`. An `instant` fleet is refused; its instances are in `DescribeFleets`. |
| DescribeFleetHistory | Lists what happened to a fleet since `StartTime`, optionally by `EventType`: at most its last 1000 events of the last 48 hours. |
| ModifyFleet | Changes the target capacity and the excess capacity termination policy of a `maintain` fleet that is `submitted` or `active`. `LaunchTemplateConfig` is refused with `UnsupportedOperation`. |
| DeleteFleets | Deletes fleets, each answered by itself, at most 25 `instant` and 100 other fleets in a request; of more than that none is deleted. `TerminateInstances` says whether their instances end; for an `instant` fleet it must be `true`. |

A `maintain` fleet replaces Spot Instances that end, not On-Demand Instances, and a `request` fleet replaces nothing
([types of EC2 Fleet](https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/create-ec2-fleet.html)). Floci looks at each
fleet every ten seconds and after each request that changes it. A launch that fails goes to the next override, and one
no override can serve is tried again later: the fleet's activity status is `error` meanwhile, and its history says why.

- **Order of launches.** The launches of all overrides take turns. With the allocation strategy `prioritized`
  (On-Demand) or `capacity-optimized-prioritized` (Spot), the overrides with the lowest `Priority` number come first.
  The strategies on price and capacity take turns as well, as Floci has no market. `WeightedCapacity` counts towards the
  target capacity.
- **Capacity.** What `OnDemandTargetCapacity` and `SpotTargetCapacity` leave of the total is of
  `DefaultTargetCapacityType`, or On-Demand when that is not given. A smaller capacity ends the newest Spot Instances
  that are too many, unless `ExcessCapacityTerminationPolicy` is `no-termination`; On-Demand Instances stay.
- **Validity.** `ValidFrom` delays the first launch. After `ValidUntil` nothing is launched, and the fleet is deleted,
  with its instances if `TerminateInstancesWithExpiration` is `true`.
- **Client token.** A request repeated with its `ClientToken` answers the fleet it made. Other parameters under the same
  token are refused with `IdempotentParameterMismatch`.
- **After the end.** A deleted fleet can be described for two days. An `instant` fleet is gone once none of its
  instances runs.
- **Overrides.** A `request` or `maintain` fleet takes `InstanceType`, `SubnetId` (one subnet), `AvailabilityZone`,
  `WeightedCapacity`, `Priority` and `MaxPrice`. An `instant` fleet also takes `ImageId` and `BlockDeviceMappings`, and
  `Placement`, which has no effect. Other override parameters, such as `InstanceRequirements`, are refused with
  `UnsupportedOperation`.
- **Tags.** `TagSpecification` may tag the `fleet`, and with type `instant` also each `instance`, `volume` and
  `network-interface` it launches, over the tags the launch template gives them. A fleet of another type tags what it
  launches by its launch template alone: the instances, and
  [the volumes of its On-Demand Instances](https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/tag-ec2-fleet.html), not
  those of its Spot Instances and no network interface. Another resource type is refused with `InvalidParameterValue`.

Who may launch is checked when the fleet is created. For a `request` or `maintain` fleet that is every launch it can
make, as nobody is asked later, with `iam:PassRole` on the role its launch template gives the instances. Its On-Demand
Instances use a KMS key as the service-linked role `AWSServiceRoleForEC2Fleet` of `ec2fleet.amazonaws.com`, which also
ends its instances. Deleting an `instant` fleet needs `ec2:TerminateInstances` on each of its instances.

These are accepted and shown, but have no effect: `MaxPrice`, `MaxTotalPrice`, `MinTargetCapacity`,
`InstancePoolsToUseCount`, `SingleInstanceType`, `SingleAvailabilityZone`, `MaintenanceStrategies`,
`CapacityReservationOptions` and `ReplaceUnhealthyInstances` (every instance is reported as `healthy`). No events are
sent to EventBridge.

CloudFormation creates [`AWS::EC2::EC2Fleet`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-ec2-ec2fleet.html);
`Ref` and `FleetId` are the fleet's ID. The properties are read as a `CreateFleet` request with them is, so the stack's
caller needs what that request needs, and an override that request may not have fails the resource. On a `maintain`
fleet the target capacity, `ExcessCapacityTerminationPolicy` and `Context` change in place, through `ModifyFleet`, and
one the template drops stays; every other change, `DefaultTargetCapacityType` included, makes a new fleet. A delete
ends the fleet's instances, which for an `instant` fleet needs `ec2:TerminateInstances` on them, and waits for them.
`ReservedCapacityOptions`
is ignored.

### Site-to-Site VPN

| Action | Description |
|--------|-------------|
| CreateVpnGateway | Creates an `ipsec.1` virtual private gateway, `available` at once, with the `AmazonSideAsn` given or 64512; a `vpn-gateway` `TagSpecification` tags it. `AvailabilityZone` is stored. |
| DescribeVpnGateways | Lists the region's virtual private gateways, deleted ones included, or the named ones, filtered by `amazon-side-asn`, `attachment.state`, `attachment.vpc-id`, `availability-zone`, `state`, `type`, `vpn-gateway-id` and tags. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. |
| AttachVpnGateway | Attaches a gateway to a VPC, `attached` at once. A gateway has one VPC (`VpnGatewayAttachmentLimitExceeded`), and a VPC one gateway (`InvalidParameterValue`). |
| DetachVpnGateway | Detaches a gateway. DeleteVpc fails with `DependencyViolation` while one is attached. |
| DeleteVpnGateway | Moves a gateway to the `deleted` state and removes its tags and propagation; routes to it become a `blackhole`. Fails with `IncorrectState` while the gateway is attached or a VPN connection uses it. |
| EnableVgwRoutePropagation | Turns propagation from a gateway on for a route table of the VPC it is attached to, else `Gateway.NotAttached`; `DescribeRouteTables` lists it in `propagatingVgwSet`. |
| DisableVgwRoutePropagation | Turns it off. |
| CreateVpnConnection | Creates a connection between a customer gateway and, if given, a virtual private gateway, with two tunnels, `available` at once. A tunnel without a `PreSharedKey` or `TunnelInsideCidr` gets a random one. An identical request returns the existing connection, [as on AWS](https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_CreateVpnConnection.html). |
| DescribeVpnConnections | Lists the region's connections, deleted ones included, or the named ones, with their options, static routes, tunnel telemetry and `CustomerGatewayConfiguration`, filtered by every filter name AWS documents. |
| ModifyVpnConnection | Moves a connection to another customer gateway or virtual private gateway. |
| ModifyVpnConnectionOptions | Changes `LocalIpv4NetworkCidr` and `RemoteIpv4NetworkCidr`. |
| ModifyVpnTunnelOptions | Changes the options given of the tunnel with `VpnTunnelOutsideIpAddress`; the others stay. |
| DeleteVpnConnection | Moves a connection to the `deleted` state and removes its tunnels, keys, routes and tags. |
| CreateVpnConnectionRoute | Adds a static route to a connection created with `StaticRoutesOnly`, else `InvalidVpnConnection.InvalidType`. |
| DeleteVpnConnectionRoute | Removes a static route; one that isn't there is no error. |

Site-to-Site VPN is configuration only. No tunnel is built, so both tunnels of a connection report `DOWN`, their
outside addresses are from the documentation block 192.0.2.0/24, and a route to a virtual private gateway carries no
traffic. No route is propagated either: AWS propagates a connection's routes to the route table
["when the status of the VPN connection is UP"](https://docs.aws.amazon.com/vpn/latest/s2svpn/SetUpVPNConnections.html).

- The ranges and values of the [tunnel options](https://docs.aws.amazon.com/vpn/latest/s2svpn/VPNTunnels.html) are
  checked, and the inside CIDRs of the connections of one virtual private gateway must not overlap. `LogOptions` are
  stored; nothing is logged.
- Refused with `UnsupportedOperation`: a transit gateway or VPN concentrator as the end of a connection,
  `EnableAcceleration`, IPv6 inside the tunnels, private outside addresses, `TunnelBandwidth` `large`, additional key
  exchanges, and `PreSharedKeyStorage` other than `Standard`.
- Attaching a gateway again to the VPC it is attached to succeeds. A detached gateway propagates to no table, and to
  the same ones as before once it is attached to that VPC again. Neither is described by AWS.
- A deleted gateway or connection stays in Describe until the emulator is reset, and deleting it again succeeds.

CloudFormation creates [`AWS::EC2::VPNGateway`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-ec2-vpngateway.html), [`AWS::EC2::VPNConnection`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-ec2-vpnconnection.html), [`AWS::EC2::VPNConnectionRoute`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-ec2-vpnconnectionroute.html) and [`AWS::EC2::VPNGatewayRoutePropagation`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-ec2-vpngatewayroutepropagation.html), and attaches a virtual private gateway with the `VpnGatewayId` of [`AWS::EC2::VPCGatewayAttachment`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-ec2-vpcgatewayattachment.html).

- A connection's gateways, tunnel options and tags change in place; every other change replaces it. A gateway or tunnel option the template drops stays as it is. A failed update puts all of them back; the pre-shared keys for that are held in memory, not in the stack, so a rollback after a restart fails for a key that changed.
- A connection like one that exists already, and an attachment that exists already, fail the create instead of being taken over.
- Turning propagation on or off is checked as `ec2:EnableVgwRoutePropagation` or `ec2:DisableVgwRoutePropagation` on the gateway and each route table, and a change of a connection as `ec2:ModifyVpnConnection` or `ec2:ModifyVpnTunnelOptions`, whichever it is. A rollback is checked the same.

### VPC encryption controls

An encryption control makes a VPC [monitor or enforce encryption in
transit](https://docs.aws.amazon.com/vpc/latest/userguide/vpc-encryption-controls.html). Floci keeps the control,
its exclusions and its tags, and answers which resources are in the way; it encrypts no traffic and drops none.

| Action | Description |
|--------|-------------|
| CreateVpcEncryptionControl | Gives a VPC a control in `monitor` mode, with tags. The answer says `creating`, the next read `available`. A VPC has one at most. |
| DescribeVpcEncryptionControls | Lists the controls, those named, or those of the VPCs named, with `MaxResults` and `NextToken`, filtered by `mode`, `state`, `vpc-encryption-control-id`, `vpc-id`, `tag:<key>` and `tag-key`. AWS documents no filter names. |
| ModifyVpcEncryptionControl | Changes the mode, any of the ten exclusions, or both. Exclusions exist in `enforce` mode only. |
| DeleteVpcEncryptionControl | Deletes the control. Deleting the VPC deletes it too. |
| GetVpcResourcesBlockingEncryptionEnforcement | Lists what keeps the VPC from enforcing encryption and is not excluded. Every answer has a `nextToken`, an empty list's too, as on AWS. |
| DescribeAccountVpcEncryptionControl | Returns what the account asks for in all its VPCs of the Region, `unmanaged` at first. |
| ModifyAccountVpcEncryptionControl | Sets that, and changes each VPC of the account in the Region to it. `State` says whether all, some or none of them could be. `unmanaged` leaves them as they are. |

`CreateVpc` takes a `VpcEncryptionControl` with a mode and exclusions; the control gets the VPC's tags. The VPC shows
it as `encryptionControl`. Without one, a new VPC gets the account's mode unless that is `unmanaged`.

- These are in the way of `enforce` mode: internet gateways, egress-only internet gateways, NAT gateways, virtual
  private gateways and Lambda functions of the VPC, and peerings with a VPC that does not itself enforce encryption
  without exclusions. Each can be excluded. Instances of a type without `EncryptionInTransitSupported` and Gateway Load
  Balancer endpoints cannot.
- A change to `enforce` with something in the way leaves the control as it was, in the state `enforce-failed`, with the
  IDs in `StateMessage`. The change back to `monitor` ends as `monitor-failed` while a peered VPC enforces encryption
  and neither of the two excludes peering.
- Elastic File System mount targets, VPC Lattice, Global Accelerator, API Gateway and the instances of other services,
  such as RDS and ElastiCache, are not looked at.
- AWS refuses to create or attach a resource that an enforcing VPC does not allow. Floci creates it, and
  `GetVpcResourcesBlockingEncryptionEnforcement` lists it from then on.

A stack makes a control with `AWS::EC2::VPCEncryptionControl`, whose `Ref` is its ID. A change that ends in a failed
state fails the resource, and the control goes back to what it was. A mode or an exclusion that the template no longer
has stays. `ResourceExclusions.<Resource>.State` is `disabled` in `monitor` mode, for which EC2 answers no exclusions.
The property `VpcEncryptionControl` of `AWS::EC2::VPC` goes with the creation of the VPC, and another one replaces it.
[With enforcement on](iam.md), a stack that makes a control with `Mode: enforce` needs `ec2:ModifyVpcEncryptionControl`
besides `ec2:CreateVpcEncryptionControl`, and one that makes a VPC with the property needs the latter besides
`ec2:CreateVpc`.

### Customer Gateways

| Action | Description |
|--------|-------------|
| CreateCustomerGateway | Creates an `ipsec.1` customer gateway, `available` at once, from `IpAddress` (or the deprecated `PublicIp`), `BgpAsn` or `BgpAsnExtended`, `CertificateArn` and `DeviceName`; a `customer-gateway` `TagSpecification` tags it, and one for another resource type is refused with `InvalidParameterValue`. A blank `CertificateArn` is treated as absent. With neither ASN given, `BgpAsn` is 65000. An identical request returns the existing gateway, unless that gateway is deleted. A `BgpAsn` below 1 is refused with `InvalidParameterValue`. |
| DescribeCustomerGateways | Lists the region's customer gateways, deleted ones included, or the named ones, with `certificatePinning` `false`, filtered by `bgp-asn`, `customer-gateway-id`, `ip-address`, `state`, `type`, `tag:<key>` and `tag-key`. |
| DeleteCustomerGateway | Moves a customer gateway to the `deleted` state and removes its tags. Describe still answers it, without tags, and deleting it again succeeds. `CreateTags` on its id answers `InvalidCustomerGatewayID.NotFound`. |

A gateway returns `bgpAsn` or `bgpAsnExtended`, whichever it was created with, never both. Deleting
one that a [VPN connection](#site-to-site-vpn) uses fails with `IncorrectState`. AWS drops a deleted
gateway from Describe after a while; Floci keeps it until the emulator is reset.

### Client VPN

| Action | Description |
|--------|-------------|
| CreateClientVpnEndpoint | Creates an endpoint; a `client-vpn-endpoint` `TagSpecification` tags it. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `ServerCertificateArn`, `Authentication` and `ConnectionLogOptions.Enabled` are given; as on AWS, the certificate, VPC and client CIDR block aren't checked first. |
| DescribeClientVpnEndpoints | Lists endpoints, or the ones `ClientVpnEndpointId.N` names. `DryRun=true` is answered with `DryRunOperation`. |
| ModifyClientVpnEndpoint | Changes the members the request gives. `DryRun=true` is answered with `DryRunOperation` and changes nothing. |
| DeleteClientVpnEndpoint | Deletes an endpoint with no associated target networks. `DryRun=true` is answered with `DryRunOperation` and deletes nothing. |
| AssociateClientVpnTargetNetwork | Associates a subnet and adds the route to its VPC through it. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `ClientVpnEndpointId` is given; as on AWS, the endpoint and subnet aren't looked up first. |
| DescribeClientVpnTargetNetworks | Lists an endpoint's associations. `DryRun=true` is answered with `DryRunOperation`. |
| DisassociateClientVpnTargetNetwork | Removes an association and the routes through its subnet. `DryRun=true` checks the endpoint and the association first, so an unknown one is refused as for the real call, and is otherwise answered with `DryRunOperation` and disassociates nothing. |
| ApplySecurityGroupsToClientVpnTargetNetwork | Sets the security groups the endpoint applies in its VPC. `DryRun=true` is answered with `DryRunOperation` before the endpoint is looked up, and applies nothing. |
| AuthorizeClientVpnIngress | Adds an authorization rule for a network, for one group or all. `DryRun=true` is answered with `DryRunOperation` and adds no rule. |
| DescribeClientVpnAuthorizationRules | Lists an endpoint's authorization rules. `DryRun=true` is answered with `DryRunOperation`. |
| RevokeClientVpnIngress | Removes an authorization rule. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `ClientVpnEndpointId` and `TargetNetworkCidr` are given; as on AWS, the rule isn't looked up first. |
| CreateClientVpnRoute | Adds a route through an associated subnet. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `ClientVpnEndpointId` and `DestinationCidrBlock` are given; as on AWS, the endpoint and subnet aren't looked up first. |
| DescribeClientVpnRoutes | Lists an endpoint's routes, the ones associations added included. `DryRun=true` is answered with `DryRunOperation`. |
| DeleteClientVpnRoute | Removes a route the endpoint was given. `DryRun=true` is answered with `DryRunOperation` and deletes nothing. |
| ExportClientVpnClientConfiguration | Returns the OpenVPN client configuration for the endpoint. `DryRun=true` looks the endpoint up first, so an unknown one is refused as for the real call, and is otherwise answered with `DryRunOperation`. |

Client VPN is a configuration registry: no VPN server runs, so clients cannot connect. An endpoint
is `pending-associate` until a subnet is associated, then `available`, and its DNS name is
`*.cvpn-endpoint-<id>.prod.clientvpn.<region>.<dns suffix>`. Defaults are AWS's: `udp` on port 443,
a 24-hour session timeout, the self-service portal disabled, and, for a VPC given without security
groups, the VPC's default security group.

- Associations settle as `associated`, authorization rules and routes as `active`, at once; the
  operation's response carries the transitional status AWS answers with (`associating`,
  `authorizing`, `creating`).
- An association needs a subnet of the endpoint's VPC, one per Availability Zone. It adds a
  `Default Route` to the VPC's CIDR through the subnet (`origin` `associate`, `type` `Nat`), which
  goes with the association. An endpoint created without a VPC takes the first subnet's VPC and its
  default security group.
- An association pins its subnet and VPC and the endpoint's security groups, as the network interface
  AWS places in the subnet does: `DeleteSubnet`, `DeleteVpc` and `DeleteSecurityGroup` answer
  `DependencyViolation` until it is disassociated.
- An endpoint with associated target networks cannot be deleted (`IncorrectState`).
- Security groups named on create, modify or `ApplySecurityGroupsToClientVpnTargetNetwork` must
  exist (`InvalidGroup.NotFound`) and be in the endpoint's VPC.
- Authorization rules and routes compare networks, not spellings: `10.0.0.9/16` is the same network
  as `10.0.0.0/16`, so it is a duplicate on create and matches on revoke or delete.
- The describe operations take AWS's filters, with `*` and `?` wildcards: `endpoint-id`,
  `transport-protocol`, `tag-key` and `tag:<key>` for endpoints; `association-id`,
  `target-network-id` and `vpc-id` for target networks; `description`, `destination-cidr` and
  `group-id` for authorization rules; `destination-cidr`, `origin` and `target-subnet` for routes.
  Any other filter is `InvalidParameterValue` ("The filter '<name>' is invalid").
- An endpoint with the self-service portal enabled reports `selfServicePortalUrl`,
  `https://self-service.clientvpn.<dns suffix>/endpoints/<id>`.
- The exported configuration names the endpoint's address, port and transport, carries the server
  certificate's chain from ACM as its `<ca>`, and verifies the certificate's domain name, as AWS's
  does. A server certificate ACM does not hold leaves those two parts out.
- An unknown endpoint id is `InvalidClientVpnEndpointId.NotFound` ("Endpoint `<id>` does not
  exist"), and a malformed one `InvalidParameterValue` ("ClientVpnEndpointId you provided is not
  valid").

CloudFormation creates [`AWS::EC2::ClientVpnEndpoint`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-ec2-clientvpnendpoint.html), [`AWS::EC2::ClientVpnTargetNetworkAssociation`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-ec2-clientvpntargetnetworkassociation.html), [`AWS::EC2::ClientVpnRoute`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-ec2-clientvpnroute.html) and [`AWS::EC2::ClientVpnAuthorizationRule`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-ec2-clientvpnauthorizationrule.html). `Ref` returns the ID of an endpoint or an association, `<endpoint ID>|<subnet ID>|<CIDR>` for a route, and `<endpoint ID>|<CIDR>` for a rule, with `|<group ID>` for a rule of one group.

- An endpoint changes in place, except for `AuthenticationOptions`, `ClientCidrBlock`, `TransportProtocol` and `TagSpecifications`, which replace it. A dropped `VpnPort`, `SessionTimeoutHours` or `SplitTunnel` goes back to its default, dropped `DnsServers` are removed, and a `VpcId` without `SecurityGroupIds` gets the VPC's default security group. Other dropped settings stay as they are.
- Every change replaces an association, a route or a rule. As the new one is made first, an association can't move to another subnet of the same Availability Zone, and a route or rule can't change its `Description` alone.
- `AuthorizationPolicy`, `DevicePostureOptions`, `TransitGatewayConfiguration`, `EndpointIpAddressType`, `TrafficIpAddressType` and an association's `AvailabilityZone` and `AvailabilityZoneId` are ignored.

### Instance status checks

Floci checks every running instance once a minute,
[as AWS does](https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/monitoring-system-instance-status-check.html). An
instance fails while its container is paused, for example with `docker pause`, which stops every process in it.

- `DescribeInstanceStatus` then answers `impaired` and `failed` for the instance status, with `impairedSince`. An
  instance passes until its first check; Floci never answers `initializing` or `insufficient-data`.
- `StatusCheckFailed`, `StatusCheckFailed_Instance` and `StatusCheckFailed_System` are published to `AWS/EC2` once a
  minute with the dimension `InstanceId`. The system status never fails. `StatusCheckFailed_AttachedEBS` is not published.
  `FLOCI_SERVICES_EC2_CLOUDWATCH_METRICS_ENABLED=false` switches the metrics off, not the checks.
- A busy instance passes, however slow it answers. So does one with a broken network, a full memory or a stopped
  service, some of which fail the check on AWS.
- An instance passes while `CreateImage` captures it, although Docker pauses its container for that. So does one
  that no check has seen running since Floci started, whether it was paused before the start or in its first minute, as
  Docker may still capture it for the Floci before.
- An instance without a container of its own passes, as every instance of the mock mode does.
- Where Docker does not answer, every instance keeps its last result, and no sample is published for that minute.
- An Auto Scaling group [replaces](autoscaling.md#replacing-unhealthy-instances) an instance that goes on failing. A
  minute in which all of several instances fail does not count for that, so all may be paused together, for a snapshot of
  the machine for example.

### Volume metrics

Each volume that is attached to a running instance publishes these metrics to `AWS/EBS` once a minute, one sample each, with
the units and dimensions of volumes on Nitro-based instances:

| Metric | Dimensions |
|---|---|
| `VolumeReadOps`, `VolumeWriteOps`, `VolumeReadBytes`, `VolumeWriteBytes`, `VolumeIdleTime`, `VolumeQueueLength` | `VolumeId` |
| `BurstBalance`, for gp2, st1 and sc1 | `VolumeId` |
| `VolumeAvgReadLatency`, `VolumeAvgWriteLatency`, `VolumeIOPSExceededCheck`, `VolumeThroughputExceededCheck` | `InstanceId` and `VolumeId` |

- The numbers are the kernel's, of the loop device behind the volume. A new device has its first sample from its second
  minute on.
- A volume without a loop device counts as idle: it has `VolumeIdleTime` 60 and else zeros. That is every volume of an
  instance that gets no device nodes (see [Volumes](#volumes)), and a root volume, whose files are in the container.
- Floci limits no volume to its IOPS and throughput. So the two checks are 0, and `BurstBalance` is 100.
- `VolumeTotalReadTime`, `VolumeTotalWriteTime`, `VolumeAvgIOPS`, `VolumeAvgThroughput`, `VolumeStalledIOCheck`,
  `VolumeConsumedBytes`, and the metrics of io1 and io2 are not published.
- `FLOCI_SERVICES_EC2_CLOUDWATCH_METRICS_ENABLED=false` switches them off.

### EBS Encryption Defaults

| Action | Description |
|--------|-------------|
| EnableEbsEncryptionByDefault | Turns on default encryption for new volumes in the region. |
| DisableEbsEncryptionByDefault | Turns default encryption back off. |
| GetEbsEncryptionByDefault | Reports whether default encryption is on. `DryRun=true` is answered with `DryRunOperation`. |
| ModifyEbsDefaultKmsKeyId | Sets the KMS key an encrypted volume gets when it names none. |
| GetEbsDefaultKmsKeyId | Reports the current default KMS key. `DryRun=true` is answered with `DryRunOperation`. |
| ResetEbsDefaultKmsKeyId | Restores the AWS-managed default key. |

These are account-level settings scoped per region, not per volume, and nothing here encrypts anything — no volume's stored bytes change. LZA's SecurityStack drives them through its `Custom::EnableEbsEncryptionByDefault` Lambda, which calls enable plus `ModifyEbsDefaultKmsKeyId` on create and disable on delete, then reads the state back with the two `Get` calls.

An account that has never set a key reports `alias/aws/ebs`, the AWS-managed EBS key every account starts with, rather than an empty value — the module runner fails hard on a missing `KmsKeyId`, so the fallback is what keeps it running. `ResetEbsDefaultKmsKeyId` returns to that same alias. `ModifyEbsDefaultKmsKeyId` requires `KmsKeyId` and rejects a blank one with `MissingParameter`; the key is stored as given and is checked against KMS only for a volume that takes it.

### EBS volumes encrypted with a KMS key {#kms-keys}

An encrypted volume or snapshot needs a key it can use: one of its Region that exists, is enabled and is a symmetric
encryption key. With IAM enforcement enabled, whoever makes, attaches or copies it also needs permissions on the key, as
the [EBS](https://docs.aws.amazon.com/ebs/latest/userguide/how-ebs-encryption-works.html) and
[KMS](https://docs.aws.amazon.com/kms/latest/developerguide/services-ebs.html) guides say:

| Request | Needed on the key |
|---|---|
| `CreateVolume`, or a launch, of an empty encrypted volume | `kms:GenerateDataKeyWithoutPlaintext` |
| The same from an unencrypted snapshot | `kms:CreateGrant`, `kms:GenerateDataKeyWithoutPlaintext` and `kms:Decrypt` |
| The same from an encrypted snapshot | `kms:Decrypt` on the snapshot's key and `kms:GenerateDataKeyWithoutPlaintext` on the volume's |
| `AttachVolume`, or a launch, of an encrypted volume | `kms:CreateGrant` |
| `CopySnapshot`, and `CopyImage` to another Region, with an encrypted source or copy | `kms:Decrypt` on the source's key and `kms:GenerateDataKeyWithoutPlaintext` on the copy's |

- Each request has `kms:ViaService` `ec2.<Region>.amazonaws.com` and `aws:CalledVia` `ec2.amazonaws.com`. All but the
  grant a volume from an unencrypted snapshot needs have the encryption context key
  `kms:EncryptionContext:aws:ebs:id`: the volume's ID, or for a snapshot `CopySnapshot` made, the snapshot's.
- Both grants have `kms:GrantIsForAWSResource` `true`. An attachment's has `kms:GranteePrincipal`
  `arn:aws:sts::<account>:assumed-role/aws:ec2-infrastructure/<instance ID>` and `kms:GrantOperations` `Decrypt`, and
  that of a volume from an unencrypted snapshot `GenerateDataKeyWithoutPlaintext` and `Decrypt`. AWS lists neither
  grant's operations, so these are what the guides say each grant is for. Nor does it say who the latter is for, who may
  retire it or what it is constrained to. A condition on one of those can't be decided, so a `Deny` conditioned on it
  applies and an `Allow` conditioned on it does not: a `Deny` on `kms:CreateGrant` for one `kms:GranteePrincipal` also
  refuses every encrypted volume made from an unencrypted snapshot.
- The permissions are the caller's, for an instant fleet too. A Spot Instance needs them as the
  `AWSServiceRoleForEC2Spot` role, an On-Demand Instance of a `request` or `maintain` fleet as the
  [fleet's service-linked role](#ec2-fleet), an Auto Scaling group's instance as the group's, and an EKS Auto
  Mode node as the cluster's role, by the key's policy or a grant. An `AWS::EC2::Volume`,
  `AWS::EC2::VolumeAttachment` or `AWS::EC2::Instance` of a CloudFormation stack needs them as the stack's service role,
  else as the caller of the stack operation.
- The AWS managed key's policy lets every principal of the account use it through EBS, so nobody needs a policy of their
  own for it, but one that denies the action still refuses it.

AWS checks a key after answering, and so does Floci, whose log says why it refused one:

| Refused | Result |
|---|---|
| `CreateVolume` | Answers `creating`; the volume then does not exist (`InvalidVolume.NotFound`), and a retry with its `ClientToken` makes a new one |
| `RunInstances`, `RequestSpotInstances`, `CreateFleet` | Answers `pending`; the instance is then `terminated` with the state reason `Client.InternalError: Client error on launch`, and no volume is made |
| An Auto Scaling group's launch | A failed activity with the message `Client.InternalError: Client error on launch.` |
| `CopySnapshot` | The copy is in state `error` with the status message `Given key ID is not accessible` |
| `CopyImage` | The snapshots as above, and an image in state `failed` |
| `AttachVolume` | `CustomerKeyHasBeenRevoked` |

AWS documents the results of a launch, an Auto Scaling group's launch and a snapshot copy. For the others it says only
that they fail. [AWS's evaluation suite](https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/ec2__kms/check_sep_kms_key_scope_ebs_volume_under_a_disabled_key_never_becomes_available_rejected.py)
records what becomes of the volume, for a disabled key.

Not checked: starting a stopped instance, `CreateReplaceRootVolumeTask`, and `CreateSnapshot` and `CreateImage`, for which
AWS documents no permission.

### AMI Block Public Access

| Action | Description |
|--------|-------------|
| EnableImageBlockPublicAccess | Sets the region's AMI sharing block to `block-new-sharing`. |
| DisableImageBlockPublicAccess | Returns the region to `unblocked`. |
| GetImageBlockPublicAccessState | Reads the region's current state and manager. |

This is an account-level setting scoped per region. A region that was never configured reports `unblocked`. Enable accepts only `block-new-sharing`; callers use Disable to return to `unblocked`. Get reports `managedBy` as `account` because Floci has no declarative-policy layer.

All three actions support `DryRun`. A successful dry run returns `DryRunOperation` and does not change the stored state. Enable validates `ImageBlockPublicAccessState` before checking `DryRun`, so missing and invalid values keep their normal errors. The state applies immediately, and existing public AMIs remain public.

### Snapshot Block Public Access

| Action | Description |
|--------|-------------|
| EnableSnapshotBlockPublicAccess | Sets the region's snapshot sharing block to `block-all-sharing` or `block-new-sharing`. |
| DisableSnapshotBlockPublicAccess | Returns the region to `unblocked`. |
| GetSnapshotBlockPublicAccessState | Reads the region's current state. |

This is an account-level setting scoped per region, not a resource, so there is no id and nothing to tag. A region that was never configured reads back `unblocked`. `EnableSnapshotBlockPublicAccess` accepts only `block-all-sharing` and `block-new-sharing`, and rejects `unblocked` with `InvalidParameterValue` the way AWS does: disabling goes through `DisableSnapshotBlockPublicAccess`, which returns the resulting `unblocked` rather than the prior state. A missing `State` is rejected with `MissingParameter`.

Only `GetSnapshotBlockPublicAccessState` returns `managedBy`, and it always reports `account` because Floci has no declarative-policy layer that could take the setting over. Nothing here changes snapshot permissions: no snapshot's `createVolumePermission` is rewritten when the block goes on or off.

All three actions honor `DryRun`. A request that would otherwise succeed returns `DryRunOperation` with HTTP 412 and leaves the stored state untouched. `EnableSnapshotBlockPublicAccess` validates `State` first, so an invalid or missing `State` is still rejected on its own error even when `DryRun=true` is set.

### IPAM

| Action | Description |
|--------|-------------|
| EnableIpamOrganizationAdminAccount | Delegates IPAM administration to a member account. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `DelegatedAdminAccountId` is given, as AWS answers it. |
| DisableIpamOrganizationAdminAccount | Removes the IPAM delegated administrator. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `DelegatedAdminAccountId` is given, as AWS answers it. |
| CreateIpam | Creates an IPAM with its default private and public scopes. |
| DescribeIpams | Lists or returns stored IPAMs. |
| ModifyIpam | Updates an IPAM's description, tier, metered account and operating regions. |
| DeleteIpam | Deletes an IPAM. One that still has pools is refused with `DependencyViolation`; `Cascade=true` deletes its pools with it, but not while there is one in the public scope. |
| CreateIpamPool | Creates a pool under a scope, optionally sourced from a parent pool. An `ipam-pool` `TagSpecification` tags it. `AutoImport`, the netmask-length bounds, `AllocationResourceTags`, `PubliclyAdvertisable`, `PublicIpSource` and `AwsService` are kept and returned; no resource is imported. `SourceResource` makes it a [resource planning pool](#ipam). |
| DescribeIpamPools | Lists or returns stored pools. |
| ModifyIpamPool | Updates a pool's description, auto-import flag, netmask-length bounds and allocation resource tags. |
| DeleteIpamPool | Deletes a pool. One that still has CIDRs, allocations or pools it is the source of is refused with `DependencyViolation`; `Cascade=true` deletes them with it, for a pool in the private scope or one with a `SourceResource`. |
| ProvisionIpamPoolCidr | Provisions a CIDR onto a pool, validated against its source pool and the CIDRs it already has. A pool with a source pool can name a `NetmaskLength` instead and gets the first free block of it, and so can a pool of Amazon's addresses. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `IpamPoolId` is given; as on AWS, the pool isn't looked up first. |
| DeprovisionIpamPoolCidr | Takes a CIDR out of a pool, giving the space back to its source pool. As on AWS, a pool with allocations keeps its CIDRs (`DependencyViolation`). `DryRun=true` is answered as for `ProvisionIpamPoolCidr`. |
| GetIpamPoolCidrs | Returns a pool's provisioned CIDRs. `DryRun=true` is answered with `DryRunOperation` once `IpamPoolId` is given, before anything is looked up, as AWS answers it. |
| AllocateIpamPoolCidr | Allocates a CIDR from a pool, by explicit CIDR, by netmask length, or by the pool's default netmask length. An `ipam-pool-allocation` `TagSpecification` tags the allocation. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `IpamPoolId` is given and `NetmaskLength` parses; as on AWS, the pool isn't looked up first. |
| ReleaseIpamPoolAllocation | Releases an allocation made with `AllocateIpamPoolCidr`, returning its space to the pool. As on AWS, that of a VPC can be released too: the VPC keeps its CIDR block, which the pool can give out again. That of a subnet or Elastic IP address is refused with `InvalidParameterValue`, as AWS says the action is for manual allocations only. `IpamPoolId`, `Cidr` and `IpamPoolAllocationId` are required; an ID the pool has no allocation of, or one with another CIDR, is refused with `InvalidParameterCombination`. `DryRun=true` is answered with `DryRunOperation` and changes nothing; as on AWS, the allocation isn't looked up first. |
| GetIpamPoolAllocations | Returns a pool's live allocations. `DryRun=true` is answered with `DryRunOperation` once `IpamPoolId` is given, before anything is looked up, as AWS answers it. |
| AssociateIpamByoasn | Associates a BYOASN with a CIDR. |
| DisassociateIpamByoasn | Removes a BYOASN association. |
| DescribeIpamByoasn | Lists BYOASN associations in the region. |

This is what LZA needs end to end: the Organization stage delegates the IPAM admin through `Custom::EnableIpamOrganizationAdminAccount`, the Network stages build the IPAM and pool hierarchy through CloudFormation, and the `get-ipam-subnet-cidr` custom-resource Lambda allocates subnet CIDRs from pools at Deploy time.

Allocation is real rather than recorded. `AllocateIpamPoolCidr` by netmask length hands out the first free block that fits, skipping both live allocations and any space already provisioned onward to child pools, and reports `InsufficientCidrBlocks` when nothing fits. An explicit `Cidr` must fall inside a provisioned CIDR and must not overlap an existing allocation. `ProvisionIpamPoolCidr` on a pool with a source pool requires the CIDR to sit inside one of the parent's provisioned CIDRs. Releasing an allocation returns its space, so the next allocation of the same size reuses it. A block larger than the pool's `AllocationMinNetmaskLength` or smaller than its `AllocationMaxNetmaskLength` is refused with `InvalidParameterValue`, as these are [the largest and the smallest block that can be allocated from the pool](https://docs.aws.amazon.com/vpc/latest/ipam/create-top-ipam.html); the error code is not checked against AWS.

`CreateVpc` and `AssociateVpcCidrBlock` take a VPC's blocks from a pool: `Ipv4IpamPoolId` or `Ipv6IpamPoolId` with a netmask length, with a block of the pool's (`CidrBlock`, `Ipv6CidrBlock`), or with neither for the pool's default length. `GetIpamPoolAllocations` returns the block with the VPC as its resource, and the block is free again once the VPC is deleted or the block disassociated, at once and not [after some time](https://docs.aws.amazon.com/vpc/latest/ipam/release-alloc-ipam.html). Following the [allocation rules](https://docs.aws.amazon.com/vpc/latest/ipam/create-top-ipam.html), a VPC gets no block from a pool of the other address family, of another `Locale` than its Region or of none, or when it lacks one of the pool's `AllocationResourceTags`; each is refused with `InvalidParameterValue`, a code not checked against AWS. The pool of another account must be shared with the caller through AWS RAM, or it is not found. An IPv6 block is [from /44 to /60 in steps of 4](https://docs.aws.amazon.com/vpc/latest/userguide/vpc-cidr-blocks.html) (`InvalidVpc.Range`). A pool that is deleted leaves its VPCs their blocks.

`CreateSubnet` and `AssociateSubnetCidrBlock` take a subnet's blocks from a pool in the same way. The pool has to [plan the space of the subnet's VPC](https://docs.aws.amazon.com/vpc/latest/ipam/tutorials-subnet-planning.html): a resource planning pool, created with the VPC as `SourceResource`, or a pool within one, which has the `SourceResource`, `Locale` and address family of its source pool. A CIDR provisioned to a resource planning pool must be one of the VPC's blocks, and is in one such pool at a time. Without a `Locale` the pool gets the VPC's Region. By netmask length a planning pool gives out no block in which a subnet of the VPC lies, wherever that subnet's block is from. The VPC has to be of the pool's own account: IPAM on AWS also plans the VPCs of other accounts of an organization. What AWS answers for a pool that doesn't plan the subnet's VPC, a CIDR that is not the VPC's or a `SourceResource` other than that of the source pool is not documented; Floci refuses the first two with `InvalidParameterValue` and the last with `InvalidParameterCombination`.

IPv6 pools work as IPv4 pools do. A top-level IPv6 pool with `PublicIpSource` `amazon` and a `Locale` gets [a contiguous block of Amazon's addresses](https://docs.aws.amazon.com/vpc/latest/ipam/create-ipv6-reg-pool.html) from `ProvisionIpamPoolCidr` with a `NetmaskLength` from 40 to 52. Any other IPv6 CIDR is provisioned as it is given: Floci looks neither for the ownership of a public range nor at `EnablePrivateGua`.

`AllocateAddress` takes an Elastic IP address [from an IPv4 pool in a public scope](https://docs.aws.amazon.com/vpc/latest/ipam/tutorials-eip-pool.html): the first free one, or with `Address` that one. The pool is returned as the address's `PublicIpv4Pool`, and `GetIpamPoolAllocations` returns the address as a `/32` block with the resource type `eip` until it is released. The `Locale` and `AllocationResourceTags` count as for a VPC. A top-level IPv4 pool with `PublicIpSource` `amazon` and a `Locale` gets a block from `ProvisionIpamPoolCidr` with a `NetmaskLength` from 28 to 30; as Floci's other Elastic IPs, it is of `203.0.113.0/24`. A CIDR of your own is provisioned as it is given. `IpamPoolId` together with `PublicIpv4Pool` is refused with `InvalidParameterCombination`, a pool without a free address with `InsufficientCidrBlocks`, and what the pool does not give with `InvalidParameterValue`; these codes are not checked against AWS.

The tags of IPAMs, pools and allocations are kept with the other EC2 tags, those of pools and allocations in the pool's own region even when an IPAM action is called from another region, so `CreateTags`, `DeleteTags` and `DescribeTags` in the pool's region work on them. `DescribeIpamPools` returns a pool's tags and its `tag:<key>` and `tag-key` filters match them; `AllocateIpamPoolCidr` and `GetIpamPoolAllocations` return an allocation's. Releasing an allocation removes its tags, and deleting a pool, directly or through `DeleteIpam`, removes the pool's tags and those of the allocations it still held. Tags are per account, as for every EC2 resource: the tags another account gives an allocation it makes from a shared pool stay in that account, so the owner's `GetIpamPoolAllocations` does not show them. The allocation records that account as its `resourceOwner`, and releasing the allocation or deleting its pool removes its tags both there and in the pool owner's account.

`CreateIpam`, `CreateIpamPool`, `ProvisionIpamPoolCidr` and `AllocateIpamPoolCidr` honour `ClientToken` — the four IPAM operations that model it. A replay returns what the first call produced rather than creating a second resource: the same pool, the same provisioned CIDR, the same allocation id and CIDR, with pool consumption unchanged. This matters most on `AllocateIpamPoolCidr`, which LZA's `get-ipam-subnet-cidr` Lambda retries; without it each retry would burn another distinct CIDR out of the pool. Parameter differences on a replay are ignored rather than rejected as `IdempotentParameterMismatch`, and the token is not echoed in the response, matching the AWS output shapes. A token is scoped to the account that used it.

A pool that its owner [shares through AWS RAM](https://docs.aws.amazon.com/vpc/latest/ipam/share-pool-ipam.html) is found by its ID from the account and the Region of whoever it is shared with, who can view its CIDRs and allocations, allocate from it and release allocations; an allocation is kept with the owner's pool. The share has to be in the pool's Region and accepted, unless sharing with the organization is enabled. Without a share another account's pool is not found. Mutations of the pool itself — `ModifyIpamPool`, `DeleteIpamPool`, `ProvisionIpamPoolCidr`, `DeprovisionIpamPoolCidr` — are owner-only, as are `ModifyIpam` and `DeleteIpam`, and so is making a pool within it; a non-owner gets `InvalidIpamPoolId.NotFound` or `InvalidIpamId.NotFound`, which is what AWS returns for a resource you cannot act on. `ReleaseIpamPoolAllocation` does not check which of the accounts that share a pool made the allocation.

The delegated administrator is stored organization-wide rather than per account, so every member account reads the same value and delegating a second, different account conflicts with `InvalidParameterValue` no matter which account asks.

Omitting a required identifier is a modeled `MissingParameter` rather than a not-found: this covers `IpamPoolId` on every pool operation, and `IpamScopeId` on `CreateIpamPool`. A `CreateIpamPool` naming a scope no IPAM owns is rejected with `InvalidIpamScopeId.NotFound` instead of storing a pool with a null `ipamId`.

State is reported settled rather than transitional, as elsewhere in this service: IPAMs and pools come back `create-complete` immediately and `delete-complete` on deletion, with no intermediate states. `DeleteIpam` cascades to the IPAM's pools, which real AWS requires `--cascade` to do. BYOASN associations are stored and echoed but nothing validates the ASN or advertises it.

CloudFormation creates [`AWS::EC2::IPAM`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-ec2-ipam.html), [`AWS::EC2::IPAMPool`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-ec2-ipampool.html), [`AWS::EC2::IPAMPoolCidr`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-ec2-ipampoolcidr.html) and [`AWS::EC2::IPAMAllocation`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-ec2-ipamallocation.html). An IPAM and a pool change in place; a template that drops `EnablePrivateGua` or `MeteredAccount` goes back to `false` and `ipam-owner`, any other dropped setting stays. A changed `ProvisionedCidrs` deprovisions and provisions only the CIDRs it named, not those of `AWS::EC2::IPAMPoolCidr` resources of the same pool, and fails while the pool has allocations. A stack delete does not cascade: a pool with allocations or pools of its own, and an IPAM with pools, fail to delete. Besides the right to create or change the pool, `ProvisionedCidrs` needs `ec2:ProvisionIpamPoolCidr` for what it adds and `ec2:DeprovisionIpamPoolCidr` for what it removes, as does the pool's delete. The rollback of an update needs the other of the two for what it undoes. [`AWS::EC2::VPC`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-ec2-vpc.html) and [`AWS::EC2::VPCCidrBlock`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-ec2-vpccidrblock.html) take their blocks from a pool as `CreateVpc` and `AssociateVpcCidrBlock` do; a VPC that an update replaces has another block, as the old one is only free when the old VPC is deleted. [`AWS::EC2::Subnet`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-ec2-subnet.html) and [`AWS::EC2::SubnetCidrBlock`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-ec2-subnetcidrblock.html) do so too, from a pool with a `SourceResource`. An [`AWS::EC2::EIP`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-ec2-eip.html) takes `IpamPoolId` and `Address` as `AllocateAddress` does; another value of either replaces the address.

## An older instance for a test

A program can refuse to touch an instance until minutes after its launch, and its test then waits for a clock. With
`FLOCI_SERVICES_EC2_INSTANCE_AGE_FOR_TESTS=true` a call of Floci's own, which AWS does not have, makes an instance older:

```bash
curl -s --aws-sigv4 aws:amz:us-east-1:ec2 --user "$AWS_ACCESS_KEY_ID:$AWS_SECRET_ACCESS_KEY" \
  -H 'Content-Type: application/json' -d '{"seconds": 900}' \
  http://localhost:4566/_floci/ec2/instances/i-0123456789abcdef0/age
# {"instanceId": "i-0123456789abcdef0", "launchTime": "2026-01-01T09:45:00Z"}
```

`DescribeInstances` and its filter `launch-time` have the earlier time from then on, and nothing else of the instance
changes. The call is signed as a request to EC2 is, and finds the instances of the account and Region it is signed for.
An unknown or terminated instance is answered with 404, `seconds` that are no whole number above 0 with 400, a call
without a signature with 403, and each call with 404 while the setting is off.

No IAM policy decides on this call, with IAM enforcement on either, as AWS has no action for it. Its signature is
verified only with [`FLOCI_AUTH_VALIDATE_SIGNATURES=true`](../configuration/multi-account.md#signature-validation);
otherwise the access key alone names the account. Leave the setting off where the launch times of an account's
instances have to be right.

## Configuration

| Environment variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_EC2_NATIVE_INIT_APPARMOR_PROFILE` | unset (`unconfined`) | AppArmor profile selected by the native init helper. A custom profile must already be loaded on the workload Docker host and permit its mount and namespace operations. Floci does not install host profiles. |
| `FLOCI_SERVICES_EC2_PRIVILEGED` | `true` | Docker privileged mode for guest containers; security-group enforcement always disables it |
| `FLOCI_SERVICES_EC2_CAP_DROP` | unset | Comma-separated Linux capabilities to drop from unprivileged guest containers, in addition to mandatory security-group restrictions |
| `FLOCI_SERVICES_EC2_CAP_ADD` | unset | Comma-separated Linux capabilities to add to unprivileged guest containers; security-group enforcement still removes `NET_ADMIN` and `NET_RAW`; overlap with `CAP_DROP` refuses launch |
| `FLOCI_SERVICES_EC2_IMDS_PORT` | `9169` | Host port for the IMDS server |
| `FLOCI_SERVICES_EC2_IMDS_HOST` | unset (follows the API) | The one address the IMDS server listens on; unset, the API's host, or every address when that is a wildcard, plus the relay targets (see [IMDS](#instance-metadata-service-imds)). Outside loopback it needs `FLOCI_SECURITY_ALLOW_UNSAFE_NETWORK_EXPOSURE` |
| `FLOCI_SERVICES_EC2_SSH_PORT_RANGE_START` | `2200` | Start of SSH host port range |
| `FLOCI_SERVICES_EC2_SSH_PORT_RANGE_END` | `2299` | End of SSH host port range |
| `FLOCI_SERVICES_EC2_SSH_HOST_BIND_ADDRESS` | `127.0.0.1` | Host interface for published SSH ports |
| `FLOCI_SERVICES_EC2_INSTANCE_AGE_FOR_TESTS` | `false` | Take calls that [make an instance older](#an-older-instance-for-a-test) |
| `FLOCI_SERVICES_EC2_PUBLISH_SECURITY_GROUP_PORTS` | `true` | Publish security-group TCP ingress ports on the host via socat sidecars |
| `FLOCI_SERVICES_EC2_APP_PORT_RANGE_START` | `30000` | Start of the host-port range for published app ports |
| `FLOCI_SERVICES_EC2_APP_PORT_RANGE_END` | `30999` | End of the host-port range for published app ports |
| `FLOCI_SERVICES_EC2_MAX_PUBLISHED_PORTS_PER_INSTANCE` | `20` | Max published ports per instance; also the widest single-rule span published |
| `FLOCI_SERVICES_EC2_VOLUME_HELPER_IMAGE` | `floci/ec2-volume-helper:local` | Image of the helper container that manages volume devices. Floci builds the default itself, and the published images name their network helper here; an image without zstd keeps EBS snapshots without data |
| `FLOCI_SERVICES_EC2_SOCAT_IMAGE` | `alpine/socat:1.8.1.3@sha256:9377a8c05fe81402d2f68885eb417d485c02c1456b9ca6b8b60ce09064252908` | Image used for the port-forwarding sidecar |
| `FLOCI_SERVICES_EC2_MOCK` | `false` | Skip Docker; instances jump directly to final state (useful for tests) |
| `FLOCI_SERVICES_EC2_MOCK_PUBLIC_ADDRESSES` | `none` | Automatic public IPv4 address of a mock instance: `none`, `documentation` (from `203.0.113.0/24`, which routes nowhere) or `fixed` (see below). Instances with containers always report their reachable address (see [Public IPv4 addresses](#public-ipv4-addresses)) |
| `FLOCI_SERVICES_EC2_MOCK_PUBLIC_ADDRESS` | `127.0.0.1` | The address every mock instance due one gets when `FLOCI_SERVICES_EC2_MOCK_PUBLIC_ADDRESSES` is `fixed`, for example this host's own address; an Elastic IP associated with its primary private address shows it too |
| `FLOCI_SERVICES_EC2_ALLOW_PRIVILEGED_INSTANCES` | `false` | Run instance containers privileged when security groups are not enforced, and launch images that boot systemd or register a kubelet (see [Instance Execution Model](#instance-execution-model)). Privileged guest code controls the Docker host |
| `FLOCI_SERVICES_EC2_GPU_ENABLED` | `false` | Attach local GPUs to the containers of GPU instance types (see [GPU instance types](#gpu-instance-types)) |
| `FLOCI_SERVICES_EC2_GPU_MODE` | `cdi` | How the GPU request reaches the daemon: `cdi`, `device-ids` or `count` |
| `FLOCI_SERVICES_EC2_GPU_DEVICES` | unset | Comma-separated devices Floci may hand out in `cdi` and `device-ids` modes; unset allows none |
| `FLOCI_SERVICES_EC2_AWS_FAITHFUL_PRIVATE_IP` | `false` | Report the CFN/subnet-allocated private IP instead of the container bridge IP; routing and IMDS are unaffected |
| `FLOCI_SERVICES_EC2_GUEST_TLS_ENDPOINT` | `false` | With TLS enabled, give an instance's container Floci's HTTPS endpoint as `AWS_ENDPOINT_URL` (as a Lambda gets), and add this host's interface addresses to the self-signed server certificate. The instance's requests then carry `aws:SecureTransport` true, as on AWS. The guest must trust Floci's CA, which the bundle at `/etc/floci-ca-bundle.pem` does |
| `FLOCI_SERVICES_EC2_CONTAINER_IPS_ROUTABLE` | auto-detect | Whether an instance's container IP is reachable from the machines consuming Floci's API (Terraform, Terratest, your shell). When it is, DescribeInstances and DescribeAddresses report the container IP, so port 22 really is port 22; when it is not, they report `127.0.0.1` and reachability goes through the published high host ports. Detected by a throwaway TCP connect; set explicitly when Floci itself runs as a container |
| `FLOCI_SERVICES_EC2_PUBLIC_IP_FROM_SERVICE_NETWORK` | `false` | When Floci itself runs as a container, report an instance's address on Floci's own Docker network as its public IP, so clients on that network (an orchestrator, a worker running Ansible) reach the guest's real ports, port 22 included |
| `FLOCI_SERVICES_EC2_RECONCILE_CONTAINERS_ON_STARTUP` | `true` | On startup, remove instance containers this Floci left on the daemon whose record did not survive the restart or came back terminated; stopped instances are never swept |
| `FLOCI_SERVICES_EC2_VPC_NETWORKS_ENABLED` | `true` | Back each VPC with a real Docker network (see [VPC Docker networks](#vpc-docker-networks)) |
| `FLOCI_SERVICES_EC2_VPC_NETWORKS_ISOLATE_ADDRESS_SPACES` | `false` | Preserve overlapping native IPv4 ranges on separate, account-scoped bridges; requires protected namespaces, faithful private addresses and Docker Engine 28 or newer |
| `FLOCI_SERVICES_EC2_VPC_NETWORKS_HOT_ATTACH_ENABLED` | `false` | With shared VPC address spaces, let `AttachNetworkInterface` add a device to a running guest; otherwise attachments stay record-only |
| `FLOCI_SERVICES_EC2_VPC_NETWORKS_HOT_ATTACH_ACROSS_ADDRESS_SPACES` | `false` | With isolated address spaces, plug an interface of another VPC that `AttachNetworkInterface` attaches to a running instance into its protected namespace as its own device, with its own security groups and return route |
| `FLOCI_SERVICES_EC2_VPC_NETWORKS_GUEST_IPTABLES_FOR_ATTACHED` | `false` | Load the rules that the guest's own `/etc/sysconfig/iptables` has for such an interface, before anything passes by its device |
| `FLOCI_SERVICES_EC2_VPC_NETWORKS_FALLBACK_POOL` | `10.240.0.0/12` | RFC 1918 pool that substituted CIDRs are drawn from. With isolated address spaces, the bridge of a VPC takes a `/20` of it when Docker's own choice cannot serve |
| `FLOCI_SERVICES_EC2_VPC_NETWORKS_FALLBACK_PREFIX_LENGTH` | `16` | Prefix length of each block handed out of that pool |
| `FLOCI_SERVICES_EC2_VPC_NETWORKS_RECONCILE_ON_STARTUP` | `true` | Remove VPC networks left behind by a previous run of this same emulator. Whatever its value, the network a previous run created for a VPC that still exists is kept, and goes when that VPC is deleted. One with an instance of [another state directory](../configuration/docker.md#several-state-directories-on-one-port) is kept too |
| `FLOCI_SERVICES_EC2_VPC_NETWORKS_DRIVER` | `bridge` | Docker network driver used for VPC networks |
| `FLOCI_SERVICES_EC2_VPC_NETWORKS_INTERNAL` | `false` | Create internal Docker VPC networks without external connectivity through that network |
| `FLOCI_SERVICES_EC2_VPC_NETWORKS_DOCKER_DESKTOP_SSH_HOST_PUBLISHING` | `false` | On Docker Desktop, publish the SSH host port of an instance on its own VPC network, which puts it on Docker's default bridge as well, where every container on that bridge, instances of other VPCs included, can reach it |
| `FLOCI_NETWORK_VPC_ROUTING_ENABLED` | `false` | Enforce native IPv4 routes and public NAT for protected workloads reaching managed Classic frontends |
| `FLOCI_NETWORK_VPC_ROUTING_PUBLIC_AWS_API` | `false` | Route spoofed AWS API destinations from private workloads through their native public NAT and internet gateway |
| `FLOCI_NETWORK_VPC_ROUTING_PUBLIC_AWS_API_UPSTREAM_HOST` | unset | Optional exact IPv4 front door for the public TCP bridge, and the address of the declared peer names outside a VPC; unset retains Floci's API listener |
| `FLOCI_NETWORK_VPC_ROUTING_PUBLIC_AWS_API_UPSTREAM_HTTP_PORT` | `80` | HTTP port at the explicitly selected front door |
| `FLOCI_NETWORK_VPC_ROUTING_PUBLIC_AWS_API_UPSTREAM_HTTPS_PORT` | `443` | TLS port at that front door; clients retain certificate verification |
| `FLOCI_NETWORK_VPC_ROUTING_PUBLIC_AWS_API_NATIVE_HTTPS` | `false` | Send public HTTPS through Floci's owned SNI listener while retaining the configured HTTP upstream; see [public routing](../design/vpc-public-routing.md) |
| `FLOCI_NETWORK_VPC_ROUTING_PUBLIC_AWS_API_HOSTS` | unset | Comma-separated exact peer DNS names that use the public destination for known VPC clients and the front door's own address for others, after native DNS records and forwarding rules. A record of another type, such as `AAAA` or `TXT`, counts: the name then has no IPv4 address |

## VPC Docker networks

Each VPC is backed by a real Docker network, created lazily when the first instance in that VPC
launches. An instance's reported private IP is then an address its container actually holds, drawn
from the subnet CIDR the caller declared, not a plausible-looking number. Instances in the same
VPC reach each other at those addresses; instances in different VPCs sit on different bridges.

An instance's container starts on its VPC's network alone, at its private address, with the default shared
address spaces: it is never on the network Floci's other containers share (`floci.docker.network`, or Floci's own),
whose other containers are outside the instance's VPC. It reaches Floci on its VPC network, at Floci's own address
there, for instance metadata, the AWS endpoint and DNS; natively, at the host's Docker bridge address, as before.
Instances launched before this keep the attachment they have until they are replaced. With VPC routing
(`FLOCI_NETWORK_VPC_ROUTING_ENABLED=true`, which needs security-group enforcement), an instance keeps its attachment
to that shared network, since its public address is its address there, where its security groups filter it. With
`FLOCI_SERVICES_EC2_VPC_NETWORKS_INTERNAL=true`, Docker publishes no port from the network, so the instance gets no SSH
host port, which Floci logs once per instance, rather than joining a shared network to get one; leave the setting
`false` for VPC networks that publish it. An internal network has no route off it either, so only Floci running in a
container, which joins it, is on the instance's way out. With Floci running natively on Linux and security-group
enforcement off, the instance reaches Floci on the EC2 control network instead: one internal Docker network
(`floci-aws-ec2-control`, under `floci.docker.resource-namespace` when set) with traffic between its containers off,
so its instances reach neither one another nor any address but its gateway, where Floci listens for instance
metadata, the AWS endpoint and DNS, on that address alone; a host service that listens on every address answers
there too, as it does on every Docker bridge's gateway. The instance is on its VPC network and the control network
only, never on Docker's default bridge, has no route beyond those two networks, and gets no SSH host port. Floci makes
the network as it starts, or at the next such launch when it could not then or the network is gone, as after
`docker network prune`, refuses one of that name it did not make, and removes it at shutdown once nothing is on it.
Launching or starting such an instance is refused while any of the three is not listening there, as when another process
holds the port, and the next try looks again. None can succeed while `FLOCI_SERVICES_EC2_IMDS_HOST` keeps instance
metadata on one other address, or `QUARKUS_HTTP_HOST` the API on one address outside loopback. Floci warns at startup
when the network or a listener there is not ready, giving the reason for each, and those that are ready serve the
instances still running there. While an instance is, it tries the rest again, after a second at first and at most every
30 seconds, except DNS when Floci's own DNS server is not listening, which needs a restart of Floci. The network's DNS
needs the listener Floci opens for the containers it launches, so leave `FLOCI_DNS_BRIDGE_LISTENER_ENABLED` at `true`
and let Floci bind port 53 (root, `CAP_NET_BIND_SERVICE` or `net.ipv4.ip_unprivileged_port_start=53`; see
[Floci running natively](../configuration/environment-variables.md#floci-running-natively)). Without that listener Floci
warns once at startup and refuses to start an instance on an internal VPC network, saying what to change, rather than
start one with no way to Floci; Floci running in a container needs neither. With security-group enforcement on, or on
Docker Desktop, which holds a network's gateway in its VM, the instance keeps its attachment to the shared network, its
way to Floci, which Floci logs once per instance; under enforcement its security groups filter that network. The SSH
host port binds the address it always does (`127.0.0.1` unless `FLOCI_SERVICES_EC2_SSH_HOST_BIND_ADDRESS` sets
another). Floci's DNS listens on its own address on each VPC network it joins, never on every address. Docker Desktop
drops a port published on another network at creation, so there the instance gets no SSH host port either, which Floci
logs once per instance, unless `FLOCI_SERVICES_EC2_VPC_NETWORKS_DOCKER_DESKTOP_SSH_HOST_PUBLISHING=true`. Docker
Desktop users who SSH to an instance through its host port now need that setting. On Docker Desktop, host SSH
publishing puts the instance on Docker's default bridge as well, where every container on that bridge, instances of
other VPCs included, can reach it. An EC2 Instance Connect Endpoint reaches the instance at its private address on its
VPC network, without the host port, when Floci runs in a container, which joins that network, or natively on Linux.
Floci running natively on Docker Desktop, where container addresses do not answer from the host, needs the host port
for it. With isolated address spaces, the instance's namespace keeps its control attachment, described below. The
instance's own interface is `eth0` there, as the primary interface is on EC2, and the control attachment is `eth1`.

If a Docker network-attach request fails, Floci checks the guest's actual endpoint on the
requested VPC network. A confirmed match at the requested private address recovers a lost
response. An absent or different endpoint, or an unsuccessful inspection, fails the launch
through normal instance cleanup. It does not silently start the guest on its bridge alone.

Inside such an instance its own host name leads to that private address alone, so a program that
tells its peers the address of its own name (`hostname -i`, Java's `InetAddress.getLocalHost()`) gives them one they
can reach. Docker's hosts file also gives that name the container's address on the default bridge. Once the network
helper is on all its networks at launch, Floci replaces the lines that give the name another address in the helper's
hosts file, which the guest shares, with the private address. A start or a reboot restarts the guest alone and does
not do it again. If that fails, the instance runs anyway and Floci logs a warning. An instance that is not on its VPC
network is not named.

`CreateVpc` and `CreateSubnet` record declarations without contacting Docker. CIDR collision
checks and fallback address planning run when a consumer first needs an effective address or
network attachment. This keeps management calls responsive even when the Docker daemon is slow.
By default, for overlapping VPC CIDRs, the first VPC whose addresses are needed keeps the declared range;
later VPCs use the fallback pool. Within one emulator run, allocated addresses remain on the
same effective range.

Set `FLOCI_SERVICES_EC2_VPC_NETWORKS_ISOLATE_ADDRESS_SPACES=true` to preserve each
VPC's declared IPv4 range, including identical addresses in different accounts.
This mode requires Linux Docker Engine 28 or newer, the `bridge` driver,
`FLOCI_SERVICES_EC2_AWS_FAITHFUL_PRIVATE_IP=true`, and security-group enforcement.
Each account and VPC gets its own bridge, including the seeded default VPCs.
Docker reserves no IPv4 pool for these bridges. Floci configures the declared
address and subnet mask inside an owned, protected network namespace and verifies
them before admitting a workload. Floci's API container stays on its control network.
Malformed declarations and collisions with that control network fail attachment;
this mode never substitutes a fallback CIDR.

The native interface carries IPv4 only. Its IPv6 addresses and routes are removed
before workload admission, and its IPv6 traffic is blocked, except for an instance
that carries its own IPv6 address (see Guest IPv6). Existing control
connections keep their own addresses and default gateway. Private DNS requests,
including requests explicitly bound to the native private address, retain their
account and VPC identity through the namespace's unique control address.
Public NAT routing can connect overlapping VPCs through managed public frontends;
this mode does not add peering or arbitrary internet access.

An instance's automatic public address is the address of its container on Floci's own Docker
network. Since version 28 Docker drops what reaches such an address over another bridge, as
packets from another VPC do. So the instance gets no answer from an internet-facing load
balancer of another VPC. Where you need that, create Floci's network with the option
`com.docker.network.bridge.gateway_mode_ipv4=nat-unprotected`. Other hosts that have a route
to the network then reach its containers' unpublished ports, too, as before version 28.

Hot attachment stays record-only by default. With shared VPC address spaces, set
`FLOCI_SERVICES_EC2_VPC_NETWORKS_HOT_ATTACH_ENABLED=true` to add a real device to the guest.
This setting does not enable hot attachment with isolated address spaces, which has its own opt-in.

Successful shared-network attachments retain their container ownership in the instance record.
Floci restores their MAC after stop/start, reboot, or recovery, using the existing endpoint on a
matching deployment-owned VPC network. Recovery never reconnects a missing endpoint or changes
a record-only attachment. Older records without physical ownership are not inferred from an IP
address match: detach and reattach with hot attachment enabled to establish that ownership.

After changing a device's MAC, Floci attempts a one-second `arping` announcement
from the namespace owner so peers replace the temporary Docker MAC in their
neighbor caches. Existing guests without `arping` or permission to send ARP remain
supported: Floci logs the announcement failure and leaves the repaired device
attached, but peers may need to expire their old neighbor entries.

With isolated address spaces, an interface `AttachNetworkInterface` attaches to a running instance stays
record-only unless `FLOCI_SERVICES_EC2_VPC_NETWORKS_HOT_ATTACH_ACROSS_ADDRESS_SPACES=true`. Then an
interface of another VPC (its ranges may overlap the instance's) becomes one more native device of the
instance's protected namespace, carrying the interface's MAC address and primary private IPv4 with its
subnet prefix. The device gets its own route table, selected by its address
(`ip rule from <address> lookup <table>`), so a reply to a connection that arrived on it leaves through
it. The table and the rule's priority are the lowest number from 10001 to 32765 that no rule of the
namespace holds, so the rule comes before the kernel's main rule (32766), whatever the device's interface
index. An address keeps its table when the device is restored after an emulator restart. The main
table gains that VPC's range only when no route the namespace holds overlaps it. With VPC packet
routing, the route table of the interface's own subnet decides what leaves by the device, the most
specific route first: the ranges it keeps in that VPC pass, and every other destination is dropped, also
where the instance's own VPC has the same range, since no gateway or appliance of the interface's VPC is
reachable from the device. The
interface's own security groups are enforced on the device alone: the namespace's base chains send its
traffic into a chain pair of its own and drop it if that pair returns, while the primary interface's
rules are unchanged. Peers in the interface's VPC see it as one more interface of that VPC, by its
address. The device carries IPv4 only and forwards nothing. Until its own policy is installed nothing
passes by the device: neither while the interface is attached or detached, nor after an emulator restart
before it is restored. The primary interface's security groups and routes never apply to it. The
kernel tracks the device's connections in a conntrack zone of its own, so none that was open before the
attachment is taken for an accepted one; a restored device keeps its own. On a kernel without
`CONFIG_NF_CONNTRACK_ZONES` the interface stays record-only. Instance metadata, the VPC resolver and
Floci's control connections stay on the primary interface. `DetachNetworkInterface` removes the device,
its route table and its rules. When an attachment fails and Docker doesn't confirm that the namespace is off
the interface's network, for example because a request timed out, the namespace lets nothing pass by any
device it gains until the interface is detached and Docker has answered that request; Floci logs why the
interface is record-only.

A guest under security-group enforcement has no `CAP_NET_ADMIN`, so its own `iptables` service cannot load the
rules an image brings in `/etc/sysconfig/iptables`. With
`FLOCI_SERVICES_EC2_VPC_NETWORKS_GUEST_IPTABLES_FOR_ATTACHED=true` Floci loads them for each attached interface, from
outside the guest, if the guest enables that service. `ethN` in the file means the interface with device index N,
whatever name its device has. A rule for all interfaces and the policies of `INPUT` and `OUTPUT` count for the attached
interfaces only; the primary interface gets no rule. They are loaded while the device is still closed, each time an
interface is attached or restored after a start of the instance or a restart of the emulator, and they apply in addition
to the security groups. A reboot keeps the rules that are loaded, where on EC2 it reads the file again. A guest that does
not enable the service gets none, which the log says.

A rule can match on protocol, numeric address, port, ICMP type, connection state and TCP flags, and can `ACCEPT`, `DROP`
or `REJECT`. The rules cannot be loaded if the service is enabled without such a file, if the file is a link or not one
whole `filter` table, or if a rule that could concern the interface has anything else, such as a jump to a chain of its
own, an interface that is negated or not called `ethN`, or a quoted text before the interface. The interface then gets
no device, and the log says why: an attachment that `AttachNetworkInterface` made ends and the interface is
`available` again, and an interface that the instance got at its launch, or had before a start or an emulator restart,
is record-only. IPv6 rules are not loaded, and rules and the policy of `FORWARD` have no effect. Rules that are loaded
stay until the interface is detached, also when the setting is turned off.

Set `FLOCI_SERVICES_EC2_VPC_NETWORKS_INTERNAL=true` to create internal Docker VPC
bridges. This deployment setting does not change EC2 request or response fields.
A retained VPC network with a different internal setting refuses attachment and
is preserved; use a fresh deployment when changing this option.
Other guest network attachments retain their own connectivity, so this option
alone does not isolate a guest attached to an external bridge. Configure the
guest's primary network accordingly. Docker host access and explicit forwarding
also remain separate from this network setting.
Publishing the guest's SSH port does not add Docker's default bridge.

When Floci runs in Docker, use Docker Engine 28 or newer for VPC networking.
With the default shared address-space mode,
Floci joins each VPC with gateway priority `-1`, keeping its default gateway and
published API ports on the original network (whose Docker default priority is `0`).
The EC2 guests retain their normal gateway priority. Older engines ignore this
endpoint setting and can interrupt API connections when a VPC is attached or deleted.
If you explicitly configure gateway priorities, keep Floci's original network above `-1`.

In the default mode, deleting a VPC disconnects Floci's own container before removing
the VPC network. Other endpoints are not forcibly disconnected: removal retries while they
drain, up to five attempts two seconds apart. After successful removal, a new VPC can reuse
the CIDR without colliding with a network left behind by that deletion.

When EC2 is enabled, Floci initializes its service, restores persisted state, and seeds the
configured region's default resources during startup. Other account and region scopes seed on
first access. Docker reconciliation can lengthen startup, and Docker-backed instance launches
still depend on daemon responsiveness.

One network per **VPC**, not per subnet: subnets inside a VPC route to each other in AWS, so a
network per subnet would manufacture a partition AWS does not have. Per-subnet addressing is kept
anyway: each subnet allocates static addresses from its own CIDR. The default mode gives
Docker IPAM the whole VPC range; isolated address spaces configure the native interface directly.

An address a subnet picks on its own is never one that an instance, network interface or NAT
gateway of the account in the subnet already holds. Each account's VPC has a network of its own,
the default VPC included, whose id every account shares: a network for any account but the
default one carries the account in its name. As two accounts' default VPCs declare the same
`172.31.0.0/16`, the second one's network takes a range from `fallback-pool`, as overlapping
CIDRs do.
With isolated address spaces, only the owning account's resources reserve an address, and every VPC
keeps its declared range. Docker chooses the range of the VPC's bridge, which no workload sees, from its
default address pools. Docker's own pools hold `172.31.0.0/16`, the range of the default VPCs, and end after
thirty networks. A bridge that would get its VPC's own range, or none, takes a `/20` of `fallback-pool`.

In the default mode the declared CIDR is used verbatim whenever it can be. It cannot be when it is absent, malformed,
outside RFC 1918, or already claimed on the Docker daemon, including by another Floci VPC, since
two VPCs may legally declare the same CIDR in AWS but one daemon cannot route two identical
ranges. Only then is an equivalent block taken from `fallback-pool`, and the substitution is
**logged at WARN**: a reported private IP that does not mean what the caller declared is either
true or it is in the log.

Limits worth knowing before reading a passing test as evidence:

- **VPC networks alone do not enforce security groups or NACLs.** Enable security-group
  enforcement to protect EC2 namespaces on these networks. NACLs remain unemulated.
- **Without packet enforcement, between-VPC isolation depends on the daemon.** It comes from Docker's own
  `DOCKER-ISOLATION-STAGE` rules. OrbStack does not apply them: measured on OrbStack 29.4.0,
  two containers on separate networks reach each other in both directions, `--internal` included.
  On such a host the VPC boundary is an addressing boundary only.
- **On Docker Desktop for macOS and Windows container addresses do not answer from the host.**
  The address is real and reachable container-to-container, but a host-side client cannot dial
  it. This is why SSH keeps its published host port.

Set `FLOCI_SERVICES_EC2_VPC_NETWORKS_ENABLED=false` to go back to synthesised private addresses
and the shared default bridge. It is also off whenever `mock` is on. Instances are then on the network
Floci's containers share, beside every other container there, as there is no VPC network to put them on.

Synthesised addresses come from the subnet's own CIDR block, skipping the first four addresses
and the last one as AWS reserves them, and skipping every address a persisted instance, network
interface or NAT gateway in the subnet still holds, so a restart does not hand one out twice. A
subnet with no free address left fails the request with `InsufficientFreeAddressesInSubnet`.

`RunInstances` with `PrivateIpAddress`, or `NetworkInterface.1.PrivateIpAddress` (the shape
Terraform's `aws_instance` sends for `private_ip` with a `subnet_id`), gives the instance and its
primary network interface that address instead of the next free one. So does the
`NetworkInterface.1.PrivateIpAddresses` entry marked `Primary`, the shape the AWS CLI sends for
`--private-ip-address` together with `--associate-public-ip-address` or the secondary-address
options, and the primary address of a launch template's primary interface. The other `PrivateIpAddresses`
entries, or `SecondaryPrivateIpAddressCount` free addresses, become the interface's secondary
addresses. An address outside the subnet's CIDR, or one of the five AWS reserves, fails with
`InvalidParameterValue`, and one that an instance, network interface, NAT gateway or interface
endpoint already holds fails with `InvalidIPAddress.InUse`. In a shared Docker-backed default subnet, whose
network every account shares, that includes an address another account's instance, network interface
or NAT gateway holds. As on AWS it applies only to a single instance that creates its own primary
interface: with more than one instance, or with `NetworkInterface.1.NetworkInterfaceId`, the call
fails with `InvalidParameterCombination`, and so does a top-level `PrivateIpAddress` sent with
network interfaces, from the request or the launch template. In a Docker-backed subnet the container
joins the VPC network at that address. In a subnet whose CIDR was substituted the address lies
outside the network's range, so the container cannot hold it, and the instance reports its bridge
address unless `FLOCI_SERVICES_EC2_AWS_FAITHFUL_PRIVATE_IP` is true, as for a synthesised address.

`CreateSubnet` derives `AvailableIpAddressCount` from the IPv4 CIDR, excluding the
five AWS-reserved addresses. `DescribeSubnets` subtracts addresses currently held
by instances, network interfaces, NAT gateways and interface endpoints. ASG
scale-out uses this count when selecting among subnets in the same zone.

### Guest IPv6

Set `FLOCI_SERVICES_EC2_GUEST_IPV6=true` to carry IPv6 between instances whose primary interface holds an
IPv6 address (see RunInstances). It applies with or without security-group enforcement, in shared and isolated
address spaces. With it, Floci:

- creates the instance's network namespace with IPv6 enabled, including the protected namespace of
  security-group enforcement;
- in an isolated address space, leaves IPv6 unblocked on the instance's native interface and accepts exactly
  that address on it when it verifies the interface;
- puts the interface's address on its VPC interface (the one holding its private IPv4), routes the VPC's IPv6
  block on that interface and sets the default IPv6 route to `fe80:ec2::1`;
- removes IPv6 from the namespace's other interfaces;
- runs one IPv6 VPC router per deployment. It joins each VPC network a dual-stack instance attaches to at the
  subnet's reserved base + 3 address (in an isolated address space, at a Docker transport address), drops its IPv4 there, holds `fe80:ec2::1`, the link-local address the VPC User Guide lists as reserved for the VPC router ("The link-local IPv6 address FE80:ec2::1", "Subnet CIDR blocks"), and routes that VPC's IPv6 block.
  With VPC networks it also joins the VPC of each internet-facing `dualstack` load balancer and routes the one address of each
  node there, see [Elastic Load Balancing](elb.md).
  IPv6 therefore reaches instances in other dual-stack VPCs, these nodes and nothing else: the router drops all but what
  goes between public blocks that one VPC alone has, between such a block and one of these nodes, and within one VPC.
  The host gets no IPv6 address or route.
  It drops a packet whose sender is not where the route back leads. That needs nftables' `fib` expression in the
  kernel and in the helper image. Without it the router does not start, and neither do instances with guest IPv6.
  An instance whose IPv6 cannot be set up again after a restart of Floci goes on without it, and takes in IPv6 from its
  own VPC only.

An instance can get no answer over IPv6 on a host that filters IPv6 on its bridges. A host does so while the kernel
module `br_netfilter` is loaded and
[`net.bridge.bridge-nf-call-ip6tables`](https://docs.kernel.org/networking/ip-sysctl.html) is 1, its default. Docker
loads the module for a network with `com.docker.network.bridge.enable_icc=false`, such as Floci's own for MSK and for
internal VPC networks, and for a daemon without the userland proxy. Kubernetes nodes have it too. On such a host:

- Instances get no answer from each other or from a dual-stack load balancer where the policy of the `FORWARD` chain of
  `ip6tables` is `DROP`. Docker 27 sets it at each start of the daemon, as it
  [manages `ip6tables` by default](https://docs.docker.com/engine/release-notes/27/). Docker 28 and later set it
  [when they turn IPv6 forwarding on](https://docs.docker.com/engine/release-notes/28/), for the first network with
  IPv6. Earlier versions leave it alone by default. Docker accepts IPv6 there only on networks that it gave IPv6 itself,
  and a VPC's is not one.
- Instances get no answer from a dual-stack load balancer with Docker 28.2 or later, whatever that policy is. The load
  balancer's IPv6 address is one of Floci's own Docker network, and Docker
  [drops what reaches such an address over another bridge](https://github.com/moby/moby/blob/v28.2.0/libnetwork/drivers/bridge/internal/iptabler/endpoint.go)
  before the `FORWARD` chain.

The owner of the host can:

- end the filtering on all bridges with `sysctl net.bridge.bridge-nf-call-ip6tables=0`, which helps in both cases. No
  `ip6tables` rule of the host then applies inside a bridge, so containers on a network with IPv6 and
  `enable_icc=false` reach each other over IPv6. Not on a Kubernetes node, as
  [its Services can need this setting at 1](https://github.com/flannel-io/flannel/blob/92b985e7f928c306039a300a743dfd07d73ddee3/Documentation/troubleshooting.md#br_netfilter); or
- accept IPv6 on the bridges of all VPC networks, in
  [Docker's chain for such rules](https://docs.docker.com/engine/network/firewall-iptables/):
  `ip6tables -I DOCKER-USER -i br-floci+ -o br-floci+ -j ACCEPT`. With guest IPv6, Floci gives the bridge of each VPC
  network it creates a name that begins with `br-floci`. A network from before has the name Docker gave it, `br-` and
  the first 12 characters of its ID, and needs a rule of its own. The host has no IPv6 route to a VPC's block, so the
  rule opens no way from one VPC to another. A Kubernetes node takes this way.

The rule helps in the first case only: with Docker 28.2 or later instances then reach each other over IPv6, and a load
balancer over IPv4 as before. For IPv6 to a load balancer, too, create Floci's own network with the option
`com.docker.network.bridge.trusted_host_interfaces=br-floci+`. An existing network has to be created anew for it. What
comes from the bridges of these VPC networks can then reach
[published ports at the containers' own addresses](https://docs.docker.com/engine/network/port-publishing/#direct-routing-to-containers-in-bridge-networks)
on Floci's network, over IPv4 too, also those published on `127.0.0.1` alone. Unpublished ports stay closed to it, and
nothing changes for other Docker networks and other hosts. The rule and the option are for Docker's default `iptables`
backend.

Floci changes nothing on the host. It warns once in its log when the host filters IPv6 on its bridges, where it can
read that: on the Docker host itself, or in a container with the host's network. The policy it cannot read.

Docker networks stay IPv4-only, and the Docker daemon needs no IPv6 setting. With security-group enforcement, the
instance's groups filter its IPv6 traffic by their IPv6 ranges, and IPv6 neighbor discovery is exempt, as DHCP is.
With `floci.network.vpc-routing.enabled`, instances in two VPCs reach each other as on AWS: by the routes of
their own subnets, of which the most specific decides, also when it is a blackhole. A route to an attached
internet gateway lets either end open the connection, one to an egress-only internet gateway only the instance
itself, and any other target neither. Both ends need such a route, what an instance sends stops with it, also
on a connection that stands, and a private IPv6 block has no way out of its VPC ("Private IPv6 addresses are
automatically dropped at the internet gateway edge", VPC User Guide).
Not modelled: without VPC routing, instances in two VPCs reach each other without an internet gateway or a
`::/0` route, though not from or to a private block. Only a VPC's first IPv6 block is routed to other VPCs, and none
that overlaps another VPC's.
IPv6 over a VPC peering connection or a transit gateway is not routed. A rule that references a security group
admits only its members' IPv4 addresses.
With the setting off (the default), addresses are assigned and reported, and no namespace changes.

## Requirements

EC2 requires the Docker socket to be accessible (same as Lambda, ECS, and other container services):

```yaml
services:
  floci:
    image: floci/floci:latest
    ports:
      - "4566:4566"
      - "9169:9169"   # IMDS — expose if containers need to reach it externally
    volumes:
      - /var/run/docker.sock:/var/run/docker.sock
```

The IMDS port (`9169`) only needs to be published if you are running EC2 containers outside the default Docker bridge network.

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

# Import an SSH key pair for injection at launch
aws ec2 import-key-pair \
  --key-name my-key \
  --public-key-material fileb://~/.ssh/id_rsa.pub \
  --endpoint-url $AWS_ENDPOINT_URL

# Launch a real Docker container instance with UserData
aws ec2 run-instances \
  --image-id ami-amazonlinux2023 \
  --instance-type t2.micro \
  --min-count 1 \
  --max-count 1 \
  --key-name my-key \
  --user-data '#!/bin/bash
yum install -y nginx
systemctl start nginx' \
  --endpoint-url $AWS_ENDPOINT_URL

# Launch with an IAM instance profile (credentials served via IMDS)
aws ec2 run-instances \
  --image-id ami-amazonlinux2023 \
  --instance-type t2.micro \
  --min-count 1 \
  --max-count 1 \
  --iam-instance-profile Arn=arn:aws:iam::000000000000:instance-profile/my-app-role \
  --endpoint-url $AWS_ENDPOINT_URL

# Describe running instances
aws ec2 describe-instances \
  --filters "Name=instance-state-name,Values=running" \
  --endpoint-url $AWS_ENDPOINT_URL

# Stop and start an instance
aws ec2 stop-instances --instance-ids i-XXXXX --endpoint-url $AWS_ENDPOINT_URL
aws ec2 start-instances --instance-ids i-XXXXX --endpoint-url $AWS_ENDPOINT_URL

# Terminate an instance
aws ec2 terminate-instances --instance-ids i-XXXXX --endpoint-url $AWS_ENDPOINT_URL

# Create a VPC and subnet
aws ec2 create-vpc --cidr-block 10.0.0.0/16 --endpoint-url $AWS_ENDPOINT_URL
aws ec2 create-subnet --vpc-id vpc-XXXXX --cidr-block 10.0.1.0/24 --endpoint-url $AWS_ENDPOINT_URL

# Create and configure a security group
aws ec2 create-security-group \
  --group-name my-sg \
  --description "My security group" \
  --vpc-id vpc-XXXXX \
  --endpoint-url $AWS_ENDPOINT_URL

aws ec2 authorize-security-group-ingress \
  --group-id sg-XXXXX \
  --protocol tcp \
  --port 22 \
  --cidr 0.0.0.0/0 \
  --endpoint-url $AWS_ENDPOINT_URL

# Allocate and associate an Elastic IP
aws ec2 allocate-address --domain vpc --endpoint-url $AWS_ENDPOINT_URL
aws ec2 associate-address \
  --allocation-id eipalloc-XXXXX \
  --instance-id i-XXXXX \
  --endpoint-url $AWS_ENDPOINT_URL
```

## Notes

- `DescribeImages` returns AMIs from the EC2 image catalog, including common AMIs and Floci-native AMI IDs.
- Security-group firewall enforcement is opt-in. With enforcement disabled, CIDR-sourced TCP ingress rules publish host ports through socat; see [Security Group Port Publishing](#security-group-port-publishing) for both modes.
- The IMDS server identifies which instance is calling via IMDSv2 tokens (mapped at token issuance time) or by the container's bridge IP for IMDSv1.

### External image catalog

Set `FLOCI_SERVICES_EC2_IMAGE_CATALOG_PATH` (`floci.services.ec2.image-catalog-path`)
to a readable YAML file to replace the bundled image catalog for a Floci process.
The file uses the same schema as `src/main/resources/ec2/image-catalog.yaml`. By
default, it must include every image that process should expose and its
`defaultDockerImage`. Missing or invalid files fail on first catalog use;
leaving the setting unset preserves the bundled catalog. Containerized Floci
needs the file mounted at the configured container path.

To add local images while keeping the bundled AMIs and their public SSM
parameters, set `includeDefaultImages: true` in the file:

```yaml
includeDefaultImages: true
images:
  - imageId: ami-local-worker
    dockerImage: example/worker:1
    name: local-worker
    description: Worker with its own startup command
    architecture: arm64
    creationDate: '2026-10-08T00:00:00.000Z'
    guestRuntime: image
    registrationNames: [worker-release]
```

This mode inherits the bundled `defaultDockerImage` when the file omits it.
An explicit value changes only the fallback for unmatched AMIs. The additional
images keep their declared runtime, architecture, aliases and registration
names. IDs, aliases, public parameter names and registration names must remain
unambiguous across the combined catalog; conflicting entries fail instead of
overriding bundled images. The flag defaults to false, preserving full
replacement for existing files.

### Swap volume

On AWS an image's boot can make an EBS volume its swap space, with `mkswap` and `swapon`. A container cannot, because
`swapon` acts on the kernel that it shares with the whole Docker host. An image in the catalog can say where it looks for
that volume instead:

```yaml
swapDevice: /dev/sdc
```

An instance that is launched with a volume there may swap as much as the volume holds, to whatever swap space the Docker
host has: its container gets the volume's size in `memory-swap` beyond its memory. The instance finds the device with its
size and its use in `/proc/swaps`, and both in `/proc/meminfo`. The image's boot has nothing to do for it. Without a
volume there, the instance has no swap space. Nothing is written to the volume. What is attached or detached there later
counts from the next replacement of the root volume on. A reboot, or a stop and a start, keep what the launch gave,
where on AWS the image's boot looks again.

### File systems in memory

On AWS an image's boot can mount a `tmpfs`, from `/etc/fstab` or a systemd unit. A container without privileges cannot.
An image in the catalog can name those mounts and their sizes instead:

```yaml
tmpfsMounts:
  - target: /var/cache/metrics
    sizeMib: 64
```

Docker mounts them before the image starts, and makes the directory if the image has none. Everybody can write to them
and run programs from them, as with a `tmpfs` that is mounted with no other options. What they hold counts as memory of
the instance and is gone after a stop or a reboot, as on AWS. An image that boots a guest virtual machine mounts its own
and can't name any.

### Runtime of the container

An image can name the OCI runtime that starts its instances' containers, by the name that the Docker daemon has it under:

```yaml
dockerRuntime: own-clock
```

Register the runtime first, under `runtimes` in the daemon's `daemon.json`. An instance whose image names a runtime that
the daemon does not have fails to launch. Without the word, the daemon's default runtime starts it. One use is a runtime
that gives the container a time namespace of its own, so that the instance's time since boot starts at zero with every
launch and reboot, as on AWS. A container otherwise reads the Docker host's.

### Image-owned data-volume mounts

An image with `guestRuntime: image` can declare its data mount:

```yaml
volumeMounts:
  - device: /dev/sdf
    target: /data
    filesystem: ext4
```

This is a local image boot contract. AWS EBS APIs do not format or mount guest
filesystems. The image owns its data path, permissions, aliases and startup;
Floci prepares the declared data volume before Docker starts that image. The
launch must supply exactly one snapshot-free, non-root EBS mapping for each
device. Duplicate devices, overlapping targets, unsupported filesystems,
multi-attach and conflicting configured mounts refuse preparation.

The storage helper formats only a new sparse backing file with no existing
allocated data. Existing ext4 is reused. A labelled Docker local volume mounts
that filesystem, and the guest receives both its declared device and the backing
loop device with read/write access. The guest stays unprivileged and adds only
`SYS_RESOURCE` for online ext4 resizing; explicit drops of that capability refuse
launch. Original ENTRYPOINT/CMD, network controls and metadata remain intact.

`ModifyVolume` grows the block device. The guest must run its own `resize2fs`;
Floci never substitutes that command. Stop/start verifies the retained Docker
mount and backing inode before starting the same container. A helper restart in
the same kernel preserves those bindings. Host reboot recovery and foreign-CPU
filesystem ioctl translation require separate platform qualification.

Managed volumes cannot degrade to metadata-only execution. Failed preparation,
changed bindings or unavailable storage fail visibly. Docker refuses removal
while a guest still references the volume; termination releases it after guest
teardown. `DeleteOnTermination=false` retains the filesystem. Deletion removes
the Docker volume, releases the verified loop and then removes the raw file;
failure retains the EC2 record and tags for retry. Live remounting into an existing
container and snapshot block-data copying are outside this contract.

After termination releases its Docker mount, a retained ext4 volume can be
attached through the ordinary `AttachVolume` API to a running instance using
Floci's existing privileged raw-device mode. This exposes the block device;
the caller mounts its filesystem. Reattachment verifies the existing file,
filesystem and loop identity and never formats missing or unrecognized data.
Occupied device paths refuse attachment. Unmount before detaching; a failed
physical detach preserves the attachment and tags for retry. Stop/start
revalidates the raw backing storage, and the caller remounts the filesystem.
This recovery path does not add or replace Docker mounts in an existing native
unprivileged guest. Initial raw-device reattachment to a stopped guest is not
supported.

To change or add a few entries without re-copying the whole catalog, set
`FLOCI_SERVICES_EC2_IMAGE_CATALOG_OVERLAY_PATH`
(`floci.services.ec2.image-catalog-overlay-path`) to a YAML file in the same schema.
Each of its entries replaces the entry of the catalog beneath it that has the same
`imageId`, whole, aliases included; an entry whose `imageId` that catalog does not have
is added, and its `defaultDockerImage` becomes the default only when the overlay states
one. The merged catalog is then validated as one, so an overlay entry whose id or alias
another entry already carries fails on first catalog use instead of shadowing it, and an id
repeated within a single file fails the same way rather than letting the merge choose an
entry. The overlay applies whether the catalog beneath it is the bundled one or a file named
by `image-catalog-path`.

For an image whose guest kubelet registers its own EKS Node, set
`kubeletRegistersNode: true` on that image entry. This is explicit image capability
metadata, independent of `guestRuntime`: systemd guests do not necessarily run
kubelet. For example, a locally built worker can use:

```yaml
defaultDockerImage: example/base:1
images:
  - imageId: ami-kubelet-worker
    aliases: [ami-kubelet-alias]
    dockerImage: example/kubelet-worker:1
    name: kubelet-worker
    description: Linux guest with kubelet and cluster bootstrap support
    architecture: arm64
    creationDate: '2026-01-01T00:00:00.000Z'
    guestRuntime: systemd
    kubeletRegistersNode: true
```

With this capability, Floci tracks the instance's cluster join and notifies join
listeners, but does not create a synthetic Kubernetes Node or patch its capacity,
allocatable resources or Ready condition. The same rule applies when joined nodes
are replayed after cluster recreation or process restart. Both the image ID and its
aliases use the capability. Keep the configured catalog available across restarts.
Omitting the field, setting it to `false`, or using an unknown image ID preserves
simulated Node registration. No bundled image opts in automatically.

Each launch reads an image entry's `dockerImage` tag again and starts the instance
from the image it names locally then, pulling it only when it is missing. A worker
image rebuilt and tagged under the same name is what the next instance runs; one
already running keeps the image it started from.

A kubelet needs a privileged instance container, so an image with this capability
launches only with `FLOCI_SERVICES_EC2_ALLOW_PRIVILEGED_INSTANCES=true` (see
[Instance Execution Model](#instance-execution-model)); without it, `RunInstances`
refuses it with `UnsupportedOperation`.

This setting does not install, start or authenticate kubelet, or set up worker
networking. The image and its bootstrap configuration must do that. If kubelet
fails to join, Floci will not synthesize a Ready Node to hide the failure.

#### Local disks

A mount with `instanceStore: true` is on the instance's local disk when the launch maps no volume to its device and the
type has [NVMe instance store volumes](https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/add-instance-store-volumes.html),
which EC2 attaches by itself. On AWS the image's boot formats and mounts them:

```yaml
volumeMounts:
  - device: /dev/sdf
    target: /data
    filesystem: ext4
    instanceStore: true
```

Floci makes one ext4 file system as large as all local disks of the type together, as a boot that stripes them has it:
an `i3.large` gets 475 GB. The size is rounded down to whole GiB. Several such mounts of an
image show the same file system. The guest has its device at `/dev/nvme1n1`. The disk takes only the space that is
written, and that of an empty file system, 36 MiB for an `i3.large`. Its speed is the Docker host's.

As the [EC2 User Guide](https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/instance-store-lifetime.html) has it, the
data outlives a reboot, but not a stop or a termination: the next start finds an empty file system. That includes an
instance that is `stopped` because Floci shut down with persistent storage, or because its container ended by itself.
An instance whose type is changed while it is stopped keeps a disk of the old type's size. A replacement of the
root volume keeps the data. The disk is no EBS volume, so `DescribeVolumes` does not show it.

Without that word in the image, or for a type whose instance store volumes are not NVMe (they need a mapping with a
`VirtualName`), an instance gets no local disk, and what it writes goes to its root file system.

### Public IPv4 addresses

Whether an instance has an automatic public IPv4 address is decided by the same rule with and
without containers. Only the address itself depends on the mode. With a container, it is the
container's reachable address: its own IP when Floci's clients can route to it, otherwise
`127.0.0.1` with the DNS name `localhost`. In mock mode there is no container to reach, so
`FLOCI_SERVICES_EC2_MOCK_PUBLIC_ADDRESSES` chooses the address (see below).

An address other than `127.0.0.1` gets the DNS name AWS gives it, in `PublicDnsName`, the
interface association and the instance metadata's `public-hostname`:
`ec2-a-b-c-d.compute-1.amazonaws.com` in `us-east-1` and `ec2-a-b-c-d.<region>.compute.<DNS suffix>`
elsewhere, with the DNS suffix of the region's partition. Floci's embedded DNS answers such a name
with the address it carries, ahead of `FLOCI_DNS_SPOOF_AWS_ENDPOINTS`, also as a Route 53 CNAME
target. Unlike AWS, a query from inside the instance's VPC gets the public address too, not the
private one. Clients that resolve names elsewhere must forward `compute-1.amazonaws.com` and
`compute.<DNS suffix>` to Floci's DNS.

The mock addresses:

- `none` (the default): no automatic address. DescribeInstances shows no `ipAddress` or `dnsName`
  unless an Elastic IP is associated. The launch still records whether it asked for one, so
  switching the setting takes effect at the instance's next start.
- `documentation`: an address from `203.0.113.0/24`, a range reserved for documentation that no
  host answers on, as Lightsail and EMR use. Instances get addresses distinct from other instances
  and Elastic IPs across all accounts and regions while any of the shared 254 are free (none once
  all are taken), and an instance restart gets a different one.
- `fixed`: `FLOCI_SERVICES_EC2_MOCK_PUBLIC_ADDRESS` (default `127.0.0.1`, DNS name `localhost`)
  for every instance, so a tool that connects to the public address reaches a host you choose. An
  Elastic IP associated with the primary private address shows that address too.
- `pool`: distinct model identities from the required
  `FLOCI_SERVICES_EC2_MOCK_PUBLIC_ADDRESS_POOL` IPv4 CIDR. The CIDR must be network-aligned and
  between `/24` and `/32`, containing at most 256 addresses. All addresses are available as
  individual `/32` identities; these are not VPC subnet allocations. Missing or invalid pool
  configuration fails service initialization before EC2 model writes.

Pool mode is opt-in and has no default CIDR. It requires caller-owned local delivery, such as
scoped one-to-one NAT between each identity and its emulated instance. Floci does not install
those routes, allocate Internet addresses, establish ownership of the configured range, or
make it publicly reachable. Do not enable it for clients that would send the identities to
the Internet instead of the intended local network.

The pool skips instance and Elastic IP identities held in any account or region, including
persisted records after a restart. It reserves the whole launch's identities before private
addresses, tags or volumes are written, then records them on the accepted pending instances.
A launch that cannot fit the requested instances fails with `AddressLimitExceeded`; an
exhausted pool never moves a newly public instance to `running` without its required identity.
A running identity stays stable. Stop and
termination release automatic identities, and start allocates an available replacement under
the existing launch/primary-interface rules below. Elastic IP allocation remains unchanged.

For an address that reaches the instance itself, run it with a container (`FLOCI_SERVICES_EC2_MOCK`
`false`). Elastic IPs come from `203.0.113.0/24` in both modes (see [Elastic IPs](#elastic-ips)).

- An instance applies `MapPublicIpOnLaunch` unless the primary launch interface explicitly sets
  `AssociatePublicIpAddress`. Direct launches, EC2 Fleet launches and Auto Scaling launch
  templates preserve both `true` and `false` overrides.
- As the
  [InstanceNetworkInterfaceSpecification reference](https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_InstanceNetworkInterfaceSpecification.html)
  specifies, only an interface the launch creates gets an automatic address. An instance launched
  on an existing network interface, or with several, has none.
- Outside pool mode, the address appears when the instance reaches `running`; pool mode reserves
  it on the accepted pending launch. It remains stable while the instance runs. A
  stop or termination releases it, and a restart assigns a new one (the same one again under
  `fixed`); the private address does not change. As the
  [EC2 User Guide](https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/using-instance-addressing.html#concepts-public-addresses)
  describes, a released address is not replaced while a second network interface is attached.
- An Elastic IP associated with the instance's primary private address takes the place of the
  automatic address and is kept across a stop. Disassociating it from a running instance assigns
  a new automatic address when the rule above allows one.
- An Elastic IP that a retained interface carries becomes the public address of the next instance
  launched on that interface. DescribeAddresses reports that instance as its `InstanceId`, and so it does
  an instance the interface is attached to beside its primary one, whose own public address stays as it is.

Under `none` the rule still runs, but a mock instance has only the Elastic IP, if any, to show.
Otherwise a mock instance's address appears whether DescribeInstances or DescribeInstanceStatus
observes the launch first. A terminated mock instance has no public address, and stopping it does not bring it
back.

### IPv6 launch metadata and interface creation

IMDS lists attached interfaces under `meta-data/network/interfaces/macs/`. Each MAC answers
its device number, interface ID, local hostname and primary IPv4 address, MAC, owner,
security group IDs and names, subnet ID and VPC ID. Attaching or detaching an interface
refreshes these answers for existing metadata sessions without extending their expiry.
An unknown MAC or missing value returns 404. `local-ipv4s` lists the primary private address
first and then the secondary ones.

An implicit primary interface launched into a subnet with `AssignIpv6AddressOnCreation` and an associated IPv6 block receives one address through the shared collision-aware allocator. `DescribeInstances` and IMDS report the primary address and per-interface IPv6 addresses, subnet blocks and VPC blocks. These metadata changes do not enable guest IPv6 routing.

`CreateNetworkInterface` rejects `Ipv6AddressCount` combined with explicit IPv6 addresses, and either with IPv6 prefixes. `DescribeNetworkInterfaces` supports the `ipv6-addresses.ipv6-address` filter. Attached and supplied primary interfaces retain their subnet and VPC IPv6 metadata.

### Metadata namespace helper configuration

The metadata namespace factory uses `floci.services.ec2.metadata-helper-image`
(`FLOCI_SERVICES_EC2_METADATA_HELPER_IMAGE`), defaulting to the locally built
`floci/network-helper:local` recipe. Its SSH binding uses
`floci.services.ec2.ssh-host-bind-address`
(`FLOCI_SERVICES_EC2_SSH_HOST_BIND_ADDRESS`), defaulting to `127.0.0.1`.
With `floci.services.ec2.disable-ssh-host-publishing`
(`FLOCI_SERVICES_EC2_DISABLE_SSH_HOST_PUBLISHING`) set to `true`, no SSH host port is
allocated or published by either network helper, and the instance reports none. SSH and
EC2 Instance Connect tunnels then reach the guest at its private address. Security-group
ports keep their own setting, `floci.services.ec2.publish-security-group-ports`.
Docker launches create the metadata helper and prepare its link-local route before
starting the guest. A failed routing command prevents guest startup. Termination
retains a helper that could not be removed so a later termination call can retry
its cleanup. Existing standalone containers retain their legacy restart path.

### Guest VM images

A catalog image with `guestRuntime: image` and `guestVmMemoryOverheadMib` is a guest VM image: its container
boots a full virtual machine under the image's own entrypoint, with the guest's own kernel, init and cloud-init.
Floci starts that container unprivileged and as user `65534:65534`, whatever the image's own `USER`, with no new
privileges, no mount, and every capability dropped except `SYS_ADMIN` and `SYS_CHROOT` in its bounding set. Its
processes start as that non-root user with no effective or permitted capability and cannot gain one; its user-mode
network sandbox uses those two only inside its own user namespace. It tells the
image the instance type's vCPUs and memory (`FLOCI_EC2_GUEST_VCPUS`, `FLOCI_EC2_GUEST_MEMORY_MIB`), the instance's
address and interface MAC (`FLOCI_EC2_GUEST_IPV4`, `FLOCI_EC2_GUEST_MAC`), its EC2-shaped system UUID
(`FLOCI_EC2_GUEST_SYSTEM_UUID`) and its accelerator (`FLOCI_EC2_GUEST_ACCELERATOR`). With instance resource limits
on, the container gets the type's memory plus the image's overhead, and one CPU beyond the type's vCPUs for the
emulator. Such an image needs no `allow-privileged-instances`, even when its kubelet registers its node, and is
refused for an instance type the catalog does not know, a GPU type, or any container mount.

A guest VM image may also set `nodeLocalClusterDns: true`: its guest serves cluster DNS itself, as an EKS Auto Mode
node does, with CoreDNS as a system service on the cluster DNS address, configured from files Floci copies into its
container before it boots (see [EKS Auto Mode](eks.md)). Only a guest VM image may set it; the catalog is refused
otherwise.

Nothing meant for a guest VM's operating system runs in its container, which is the guest's emulator, not the
guest. Floci gives such an instance none of its container bootstrap (key pair copy, sshd start, user data): its own
cloud-init does that from IMDS. SSM `AWS-RunShellScript` commands are left to an SSM agent in the guest rather than
run directly.

`AttachVolume`, `DetachVolume` and a launch's EBS volumes beyond the root work on a guest VM whose image labels
`io.floci.ec2.guest-volumes=nbd`, while Floci
keeps its storage in named volumes (no `FLOCI_STORAGE_HOST_PERSISTENT_PATH`); any other guest VM, and a catalog image's
managed data volume, is refused with `UnsupportedOperation`. A launch's volumes are checked against the image Docker
holds at launch: an image it does not hold yet is refused, and one whose tag moved to an image without the label
before the guest's container is made leaves those volumes attached but unplugged, with an error logged. Nothing is made in the emulator's container: the volume's backing file is kept in a Docker volume of its own
(`…-ec2-ebs-<volume-id>`, labelled as this Floci's), served by `qemu-nbd` in a helper container on `127.0.0.1` of the
instance's own network namespace (no capability, no new privileges, a read-only root, no port), which mounts that
volume's Docker volume and nothing else, so it can reach no other volume. The file is created, grown and made writable
for that helper by a one-shot container that runs only a fixed program on a regular file directly under that Docker
volume's root, never through a link, and does nothing when the root is writable by anyone but root (root without any
capability, no network, a read-only root). DeleteVolume removes the Docker volume, with its data; one a container still holds is refused with `VolumeInUse`, and nothing is deleted. When the volume also has a file of its own from a container instance, that one goes first, and a failure to delete it leaves the guest's data for a retry. A guest VM's volume
data is its own: the loop device of a container instance uses the shared `ec2-volumes` store, so a volume's contents
do not move between the two runtimes. An attach whose plug fails is undone, helper included; one whose disk the guest
already holds stays attached and fails with `IncorrectState`. A guest VM that keeps running through a Floci restart
keeps its helpers, and its volumes are plugged again. The emulator hot-plugs the export (`/usr/local/bin/floci-vm-control`) as a virtio disk into one of eight PCIe
root ports. The guest sees `/dev/vdX` with the volume ID without its dash as serial, so
`/dev/disk/by-id/virtio-vol0123456789abcdef0`, where Nitro shows an NVMe device whose model is
`Amazon Elastic Block Store` (`/dev/disk/by-id/nvme-Amazon_Elastic_Block_Store_vol0123456789abcdef0`) and that
amazon-ec2-utils names after the requested device (`/dev/sdf`): QEMU's NVMe controller has no settable model, and the
requested name is recorded, not reproduced. A guest VM takes eight data volumes at most
(`AttachmentLimitExceeded`). A volume attached while the instance is stopped is plugged when it starts, and every
volume again after a reboot. A detach waits for the guest to release the disk; one it does not release within
30 seconds stays attached and the call fails with `IncorrectState`. A volume grown with `ModifyVolume` shows its new
size once it is plugged again.
`GetConsoleOutput` returns the guest's serial console, its last 64 KiB as on EC2: what its kernel, init and
cloud-init printed, the host keys between cloud-init's markers included, and nothing from the container.

SSH reaches the guest's own sshd on its private address, through its security groups. For EC2 Instance Connect,
Floci copies its local CA (see [EC2 Instance Connect](ec2-instance-connect.md)) into the guest VM's created
container before it starts, as `/var/lib/floci-vm/eic-trust-anchor.pem` with its file name in
`eic-trust-anchor.name`; the image hands both to the guest on a small read-only virtio disk (serial `floci-config`,
a raw tar the guest reads without mounting it), and the guest installs the CA in its own trust store before sshd
starts. Nothing runs in the container. The image also gives the guest's board the instance ID as its asset tag, as
Nitro does, which the agent checks. A guest without the CA refuses Floci's pushed keys, as an untrusted chain is on
AWS.

A guest VM reaches IMDS through user-mode networking, which sets its own IP TTL, so `HttpPutResponseHopLimit`
cannot take effect outside the guest. A guest's own metadata transport can apply it on the guest's real packets: for a
guest VM instance, a token `PUT` that carries `x-floci-put-response-hop-limit-request` is answered with
`x-floci-put-response-hop-limit`, the instance's current limit, read at that request, so a
`ModifyInstanceMetadataOptions` applies to the next token. The transport asks this on every `PUT`, whatever path or
form it names, and writes every `PUT` response, and any response carrying a token TTL, with that IP TTL (TTL 1 when the
limit is not named) one hop outside the guest's root network namespace, stripping the header, so the guest kernel
forwards it to a container or drops it as EC2's network does. A request without the header, as every AWS client sends,
and any instance other than a guest VM, get AWS's response.

`CreateImage` captures a guest VM's disk, which its emulator keeps in its container, with the rest of the container.
When the image labels `io.floci.ec2.guest-agent=qemu-ga`, Floci first freezes the guest's file systems through that
agent (`/usr/local/bin/floci-guest-exec --fsfreeze freeze`, run in the container): the guest flushes and suspends its
writes, so the capture is consistent without the reboot AWS does without `NoReboot`. They are thawed after the capture
whatever its outcome, and a guest the agent cannot freeze is captured crash-consistent, as with `NoReboot`. An instance
launched from the AMI boots that disk; cloud-init sees a new instance ID and reruns its per-instance modules, new SSH
host keys included, as on EC2. `CreateReplaceRootVolumeTask` boots a fresh disk from the instance's (or the given)
AMI, with the same instance ID, interfaces and addresses.

StopInstances, RebootInstances and root volume replacement give a guest VM container
`floci.services.ec2.guest-vm-stop-seconds` (`FLOCI_SERVICES_EC2_GUEST_VM_STOP_SECONDS`, default `120`) to power its
guest down before Docker kills it, instead of 30 seconds (10 for a reboot): its emulator asks the guest to power down
and waits up to 90 seconds. Floci's own shutdown keeps its 5-second stop, so a guest VM is then cut off as a power
loss is.

`floci.services.ec2.guest-vm-kvm` (`FLOCI_SERVICES_EC2_GUEST_VM_KVM`, default `false`) gives these containers
the Docker host's `/dev/kvm` and asks them to boot with KVM; otherwise they emulate the guest with no device. No
other guest is given the device. The container also gets the device's group as a supplementary group:
`floci.services.ec2.guest-vm-kvm-group` (`FLOCI_SERVICES_EC2_GUEST_VM_KVM_GROUP`), a numeric id, or else the group of
`/dev/kvm` as Floci sees it, so its non-root user opens the device whatever the device's mode.

### Opt-in NAT packet runtime limits

The opt-in VPC packet runtime supports single-address public zonal NAT gateways.
Creation and secondary-address updates reject additional addresses before allocating
or releasing them. Empty secondary-address updates preserve the primary address.
With packet routing disabled, management operations retain their secondary-address
support. This runtime restriction is a local implementation limit.

### Native peer declarations

`FLOCI_EC2_NATIVE_PEER_DEPENDENCIES` declares deployment-owned control dependencies as a JSON array of
`hostname`, private IPv4 `address`, and TCP `port` objects. The default is `[]`.
Declarations use exact canonical DNS names and require matching control-connection admission on the
protected EC2 endpoint. DNS admission belongs to the currently registered namespace and is withdrawn
when that namespace is retired or replaced. Unrelated names retain normal DNS resolution.

### Native peer policy attestation

The existing `/_floci/info` endpoint reports `ec2_native_peer_dependencies` with the
parsed deployment policy's `contract`, `count`, and canonical `sha256`. It does not
expose peer addresses. The shared health endpoints advertise
`features.ec2_native_peer_dependencies: 1`. These fields identify the configured
policy; they do not establish that a guest is running or that a network path is reachable.

### Guest environment and process limits

`FLOCI_SERVICES_EC2_EXTRA_ENV` accepts comma-separated `KEY=VALUE` entries.
Escape a literal comma with a backslash. Empty values are supported; duplicate
keys and Floci-owned identity, credential, endpoint, region and metadata settings
are rejected. These variables apply only to guest containers.

`FLOCI_SERVICES_EC2_ULIMITS` accepts comma-separated `name=soft[:hard]` entries,
for example `memlock=-1,nofile=1024000,nproc=1024:2048`. An omitted hard limit
equals the soft limit; `-1` means unlimited. Invalid ranges and duplicate names
are rejected before mount preparation or guest allocation. Unset limits retain
Docker defaults.

Capacity reservation moves publish the source, destination and retry token as one storage
batch. Persistent and WAL write failures return `InternalError` without publishing the
candidate values in memory. Hybrid mode retains asynchronous persistence, but a flush
cannot split a move between its source and destination.

A launch template with network interfaces cannot be combined with an instance-level
`SubnetId`; place the subnet on the primary network interface instead.

## Native cloud-init ownership

When a catalog image declares `cloudInit: true` and uses `systemd`, `systemd-v1`,
or `image`, its native startup process owns cloud-init, SSH configuration, and
user-data execution. Floci exposes the original user data through metadata and
does not also extract and execute shell scripts or inject an SSH key. The image
must install and start cloud-init itself. Images without cloud-init and the
`minimal` runtime retain the compatibility bootstrap.

## Instance metadata discovery

Metadata directory reads list implemented categories available for the requested
metadata build and instance. Native cloud-init can traverse `meta-data/`,
`placement/`, `public-keys/`, and `dynamic/instance-identity/` using the same
IMDSv2 token as individual metadata values. Unavailable optional categories are
omitted. Directory requests retain metadata disablement, token validation, and
token expiry; they do not redirect to another metadata build.

The SSH public key is captured when the instance launches and retained in its
metadata after the EC2 key-pair record is deleted. The private key is never part
of instance metadata.

### PrivateLink service-principal memberships

PrivateLink service-principal grants use the local account-root memberships configured by
`floci.services.iam.service-principal-memberships-path`. An explicit
`floci.services.ec2.service-principals-file` selects a separate membership file for PrivateLink.
The EC2 override is unset by default. Memberships are read at startup and map account-root ARNs
to arrays of exact service-principal names, such as `example.aws.internal`; condition keys that a
membership brings do not matter here. Memberships select which
accounts match a service-principal grant; they do not authenticate requests or grant IAM actions.
Partition and caller-account matching still apply. A membership narrowed to `callers` is asked with the
caller's own ARN as `GetCallerIdentity` returns it, and with the account's root ARN only for the account's
own credentials, so a user of the account is not admitted by a membership that names only the root. Invalid
membership files fail startup.

## Cleanup after partial teardown

With protected network helpers enabled, the release of an interface a service holds, such as an ECS task's ENI, is reserved for the exact task that held it. Until the release completes, `DeleteNetworkInterface`, `AttachNetworkInterface`, `DetachNetworkInterface` and a `RunInstances` launch with that interface fail with `InvalidNetworkInterface.InUse`, and no other protected namespace can take the interface or its helper. A retry resumes after the last completed phase and does not repeat it. An address or lease release with an unknown outcome is not retried automatically: it stays pending, and pending caller cleanup prevents a state reset. This progress is local to the running process. Instance termination keeps its own retained teardown, described under the instance lifecycle above.
