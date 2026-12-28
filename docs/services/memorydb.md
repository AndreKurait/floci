# MemoryDB

**Protocol:** JSON 1.1 (`X-Amz-Target: AmazonMemoryDB.*`) for management API + Redis RESP protocol for data plane
**Smithy RPC v2 CBOR:** `POST /service/AmazonMemoryDB/operation/<Action>` with `smithy-protocol: rpc-v2-cbor`, which the service model lists first
**Management Endpoint:** `POST http://localhost:4566/`
**Data Endpoint:** `localhost:<proxy-port>` (TCP)

Floci manages real Valkey/Redis Docker containers and proxies TCP connections to them, so any Redis client works — including IAM-style authentication. MemoryDB is Redis wire-compatible, so it reuses Floci's ElastiCache RESP proxy and SigV4 validator.

## Mock Mode

Set `FLOCI_SERVICES_MEMORYDB_MOCK=true` to manage clusters as control-plane-only resources — no Redis container is started. The management API (`CreateCluster`, `DescribeClusters`, tagging, etc.) behaves normally and returns a `ClusterEndpoint` of `<hostname>:6379` (defaults to `localhost:6379`, controlled by `FLOCI_HOSTNAME`), but there is no live data plane to connect to. This is intended for Infrastructure-as-Code tools like Terraform and OpenTofu running in environments without a Docker socket, where you only need the AWS resources to exist and return consistent attributes.

## User access strings

A cluster bound to an ACL of its own runs each connection under the `AccessString` of the user it
signs in as. The proxy installs that access string on a private backend ACL user, and the backend
answers a command, key or channel outside it with `NOPERM`, as on AWS. Every connection has to sign in,
whichever users the ACL has, and signing in as `default` is refused: AWS lets the built-in `default`
user belong only to the `open-access` ACL. Once the first connection is set up, the backend's
own `default` account is disabled, so an `AUTH` sent after the proxy has bridged the connection
cannot reach unrestricted permissions.

An `open-access` cluster's connections run as a private backend user too, with every permission but
the restricted commands, so its backend's own `default` account is disabled at the first connection as
well. The backend user is the same kind ElastiCache uses, so the same commands are denied to every
session, and an access string with an ACL selector is refused. See
[User access strings](elasticache.md#user-access-strings) on the ElastiCache page.
Clusters on the `open-access` ACL are relayed without a backend ACL user, as before.

A connection that sends `AUTH` or `HELLO` with `AUTH` again after it has signed in is checked by the
proxy as at sign-in, and switches to the new user's access string, as described in
[Signing in again](elasticache.md#signing-in-again). As on AWS, a connection signed in with an IAM
token is closed 12 hours after it signed in unless it sends a new token, and IAM authentication is
refused inside `MULTI`/`EXEC`, with the same reply as ElastiCache (see
[IAM connection lifetime and transactions](elasticache.md#iam-connection-lifetime-and-transactions)).

### Changes to users and ACLs

`UpdateUser`, `DeleteUser`, `UpdateACL` and an `UpdateCluster` that names another ACL apply to a running cluster, as the
[MemoryDB guide](https://docs.aws.amazon.com/memorydb/latest/devguide/clusters.acls.html) describes:

- "Any open connections belonging to a user removed from an ACL are ended by this command." The same holds for the users
  who are not in a cluster's new ACL, and for connections that never signed in when an `open-access` cluster gets an
  ACL of its own.
- A changed user keeps its open connections. They run with the new access string at once, or are closed when the backend
  does not take it. A changed password counts from the next sign-in on.
- A deleted user is taken off every ACL that names it, so its open connections end too. A new user of the same name is in
  no ACL.
- An ACL may have no users. A cluster with such an ACL lets nobody in.
- The `default` user and the `open-access` ACL cannot be changed.
- `CreateACL`, or `UpdateACL` with `UserNamesToAdd`, refuses the `default` user in any ACL but `open-access`, with `InvalidParameterValueException` and AWS's message `default user can't be added to another ACL.`. An ACL stored with `default` before this keeps it and its other members, and a stack's rollback restores it; the user signs in nowhere but `open-access`, so nothing is granted or lost.
- `UpdateACL` refuses a member already in the ACL, a user that is not in it, and a request that names no user, with AWS's codes and messages; `CreateACL` refuses duplicate users with `Duplicate user name specified.`.

## Supported Management Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `CreateCluster` | Start a new MemoryDB (Redis/Valkey) cluster |
| `DescribeClusters` | List clusters and their connection info |
| `UpdateCluster` | Change a cluster's settings; another ACL applies at once |
| `DeleteCluster` | Stop and remove a cluster |
| `CreateUser` | Create a user with passwords or IAM authentication |
| `DescribeUsers` | List users, the `default` one included |
| `UpdateUser` | Change a user's access string or how it signs in |
| `DeleteUser` | Delete a user |
| `CreateACL` | Create an ACL, with or without users |
| `DescribeACLs` | List ACLs, `open-access` included |
| `UpdateACL` | Add users to an ACL and take others off it |
| `DeleteACL` | Delete an ACL no cluster has |
| `CreateSubnetGroup` | Create a subnet group from subnets of one VPC |
| `DescribeSubnetGroups` | List subnet groups, the `default` one included |
| `UpdateSubnetGroup` | Change a subnet group's description or subnets |
| `DeleteSubnetGroup` | Delete a subnet group no cluster is in |
| `ListTags` | List tags for a cluster, user, ACL, subnet group or parameter group |
| `TagResource` | Add tags to a cluster, user, ACL, subnet group or parameter group |
| `UntagResource` | Remove tags from a cluster, user, ACL, subnet group or parameter group |
| `CreateParameterGroup` | Create a standalone parameter group for a supported family |
| `DeleteParameterGroup` | Delete a custom parameter group, its overrides and tags |
| `DescribeParameterGroups` | Page through scoped default and custom parameter groups |
| `DescribeParameters` | Page through effective parameters for one group |
| `UpdateParameterGroup` | Validate and apply up to twenty parameter overrides atomically |
| `ResetParameterGroup` | Reset selected overrides or all overrides to family defaults |
<!-- floci:actions:end -->



With IAM enforcement on, each action is checked on the resources the AWS Service Authorization
Reference lists for it, read from the request: a cluster by its `ClusterName`, an ACL by its
`ACLName` and a user by its `UserName`, as `arn:aws:memorydb:<region>:<account>:<type>/<name>`, the
ARN MemoryDB mints, and a tag call on its `ResourceArn`. The reference lists no `cluster` for
`CreateCluster`, but the multi-Region cluster it may join, which its `MultiRegionClusterName` names,
`arn:aws:memorydb::<account>:multiregioncluster/<name>`, beside its ACL, parameter group, subnet group
and snapshot. `DeleteCluster` is checked on the cluster its `ClusterName` names, and on its final
snapshot and multi-Region cluster when it names them. The reference lists no ACL or user type for `CreateACL` and
`CreateUser`, so a new ACL is checked on the users its `UserNames` lists, and a new user, or an ACL
listing none, on `*`.

`memorydb:TLSEnabled` holds a create's `TLSEnabled`, or `true` where it gives none, as the reference's
row says it "defaults to true value if parameter is not present", and is `true` on an action on a
multi-Region cluster, whose request has no such parameter. A cluster created giving no `TLSEnabled` has
in-transit encryption, which the developer guide says "is enabled by default", so a policy allowing only
TLS clusters allows no other. `memorydb:UserAuthenticationMode` holds the
`Type` of the `AuthenticationMode` a `CreateUser` or `UpdateUser` gives, "the
UserAuthenticationMode.Type parameter in the request", so the developer guide's policy allowing
`CreateUser` where the key is `iam` refuses a password user (see
[IAM](iam.md#condition-keys-floci-populates)).

A user whose authentication mode is IAM signs in only when the credential that signed its token may
connect, as the MemoryDB guide says: "The IAM identity needs an associated policy to grant the
`memorydb:Connect` action to the MemoryDB cluster and MemoryDB user". The proxy checks
`memorydb:Connect` on the cluster's ARN and on the user's, with each one's tags as
`aws:ResourceTag/<key>`, and the token's long-term key has to belong to the cluster's account. The
guide says only that "IAM authentication doesn't support all global condition context keys", naming
none, so Floci gives the check no `aws:SourceIp`. The token has to be signed for the `memorydb` service
in the Region of the cluster, on the date its credential names, and for no longer than 15 minutes.

## Subnet groups

A cluster is in the VPC of its subnet group. `CreateCluster` names one with `SubnetGroupName`, or, as the MemoryDB guide
says, you "can specify a subnet group or use the default one provided": without a name the cluster is in `default`, the
default VPC with its default subnets. With VPC networks on, only workloads in that VPC, or in one that routes to it, reach
the cluster; see [Who reaches a resource in a VPC](ec2.md#who-reaches-a-resource-in-a-vpc). A cluster an older Floci stored
without its subnet group stays reachable from every VPC of its account and Region until you create it again.

Names are stored in lower case. A group's subnets must exist in the caller's account, else the request fails with
`InvalidParameterValueException`, and be in one VPC, else it fails with `InvalidSubnet`. An update keeps the group in its
VPC. The `default` group cannot be deleted, nor one that a cluster is in (`SubnetGroupInUseFault`). Floci does not place a
cluster's nodes in particular subnets, so `UpdateSubnetGroup` never answers `SubnetInUse`, and `SupportedNetworkTypes` is
not returned.

## Standalone parameter groups

`CreateParameterGroup`, `DeleteParameterGroup`, `DescribeParameterGroups`,
`DescribeParameters`, `UpdateParameterGroup` and `ResetParameterGroup` manage
standalone metadata for `memorydb_redis6`, `memorydb_redis7` and `memorydb_valkey7`.
The five default groups include the Redis 7 and Valkey 7 search variants.
`ListTags`, `TagResource` and `UntagResource` also accept parameter group ARNs.

For every kind of resource, `UntagResource` answers with the tags that are left. A request that names a key the
resource does not have is refused with `TagNotFoundFault` and removes nothing. Both are as
[AWS's evaluation suite](https://github.com/aws/aws-emulator-evaluation-suite/blob/f50b34c641b6bf6672ece25e44e6ac269475d276/behavioral/memorydb/check_tag_mutations_merge_and_are_atomic.py)
records them for users, ACLs and parameter groups.

Names are stored lowercase, with the documented 1-255 ASCII character syntax.
Custom groups retain descriptions, tags and parameter overrides in the configured
storage mode, scoped to the caller's account, Region and partition. New
storage keys include the partition. Existing same-scope records remain readable
and mutable at their legacy keys without migration during authorization lookups.
Default group parameters cannot be changed or deleted; their tags use a separate stored overlay.
Updates and resets validate the complete batch before publishing an immutable
replacement. Reset drains current group operations and refuses new operations
until storage reset finishes, including when another reset hook fails.

The versioned catalog contains 56 parameter definitions with family-specific
availability. Its provenance and corrections are recorded in
`docs/memorydb-parameter-catalog-provenance.json` and each catalog entry.
Documented and recorded values override conflicting compatibility-source values.
This is a bounded metadata catalog, with some source-derived descriptions and
minimum engine versions; it is not a complete, independently verified AWS catalog.
An unavailable stored catalog version fails explicitly instead of changing defaults.
A cluster keeps and returns the name of its parameter group, which must exist, but the group does not
configure the running engine and can be deleted while a cluster names it.
`maxmemory-clients` is a source-derived local extension. In a November 2026
`us-east-1` probe, MemoryDB's Redis 7 and Valkey 7 parameter groups rejected that
parameter as unknown. Its local text domain is not an AWS value-validation claim.

Both describe operations return sorted pages. The local `MaxResults` range is
20-100, with a default of 100. Authenticated continuation tokens bind the operation,
caller scope, selector, page size and current snapshot. Changes to that snapshot,
restart or reset invalidate its tokens. The optional description has a local
255-character ceiling. Hybrid storage keeps its normal asynchronous durability.

IAM checks named operations on the canonical parameter group ARN and unfiltered
collection requests on `*`. Create itself uses `*`; a tagged create additionally
requires `memorydb:TagResource` on the lowercase ARN that will be stored.
Resource-tag conditions read current scoped tags without creating or migrating
records. Authorization and the subsequent mutation are separate operations.

## CloudFormation

A stack makes `AWS::MemoryDB::Cluster`, `User`, `ACL`, `SubnetGroup` and `ParameterGroup`. `Ref` is the name of each.

- A setting, user list, password or parameter that a template drops keeps its value.
- A user's passwords stay in memory while its stack updates it. The stored stack holds only their digests.
- A cluster's `Port`, `KmsKeyId`, `DataTiering`, `NetworkType`, `IpDiscovery`, `SnapshotArns`, `SnapshotName`,
  `FinalSnapshotName` and `MultiRegionClusterName` are ignored. Floci takes no MemoryDB snapshots, so a direct
  `DeleteCluster` with `FinalSnapshotName` is refused with `InvalidParameterValueException` and keeps the cluster.
- `AWS::MemoryDB::MultiRegionCluster` makes nothing.

## Request bodies

Every management request body of an operation Floci serves is checked against botocore's MemoryDB
request shapes, vendored by `tools/aws/regen_memorydb_shapes.py`, before it is read; an operation
Floci does not serve is answered with `UnknownOperationException` whatever its body holds. A boolean
member given anything but a JSON boolean or the text `true` or `false` in any case, such as
`"TLSEnabled": 1`, is refused with `SerializationException`, so it cannot create a cluster as `true`
while its condition key, `memorydb:TLSEnabled`, carries no value. A structure, list or map of the
wrong kind is refused the same way. MemoryDB's own wording for this error has not been measured;
Floci answers as KMS's JSON deserializer was measured to, `NUMBER_VALUE can not be converted to a
Boolean` for a number. The parameter group operations then refuse any member the check passes that
is not of its modeled JSON type, a boolean given as text included, with
`InvalidParameterValueException`.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_MEMORYDB_ENABLED` | `true` | Enable or disable the service |
| `FLOCI_SERVICES_MEMORYDB_MOCK` | `false` | Track clusters without starting a real Redis container. Useful for IaC tools (Terraform/OpenTofu) when no Docker socket is available |
| `FLOCI_SERVICES_MEMORYDB_PROXY_BASE_PORT` | `6400` | First host port in the MemoryDB proxy range |
| `FLOCI_SERVICES_MEMORYDB_PROXY_MAX_PORT` | `6419` | Last host port in the MemoryDB proxy range |
| `FLOCI_SERVICES_MEMORYDB_DEFAULT_IMAGE` | `valkey/valkey:8@sha256:77155c89fcd7fd7a2c129f308630ca0807dc152b913897c7b03e5cfc29197dc0` | Docker image for Redis/Valkey containers |
| `FLOCI_SERVICES_MEMORYDB_DOCKER_NETWORK` | `floci-aws-backend-memorydb`, made for them | Docker network for the Redis/Valkey containers; see [Docker networks](#docker-networks) |

### Persistence and restart

With `FLOCI_STORAGE_MODE=persistent`, `hybrid`, or `wal`, MemoryDB stores backend data
in a per-cluster volume or the configured host persistent path. Redis/Valkey uses
an append-only file with synchronous writes. Persist Floci's metadata directory
as well as backend storage to restore the cluster after restarting Floci.

Startup reserves each cluster's proxy port and restores its backend and authentication
under the stored account and region. A cluster is `creating` while its backend starts.
Restoration failures are logged and do not leave a reachable-Docker failure advertised
as `available`. As on creation, an unreachable Docker daemon permits metadata-only
operation; mock mode starts no backend.

Clusters in the configured default account and region keep the short Docker name
`floci-aws-memorydb-<name>` and engine log group
`/aws/memorydb/cluster/<name>/engine-log`. Internal runtime and proxy keys remain
account- and region-scoped. Other scopes use `<account>_<region>_<name>` in Docker
names to distinguish them from default-scope cluster names containing the old
hyphenated owner prefix. Docker resource namespaces still apply.

Named volumes follow `FLOCI_STORAGE_PRUNE_VOLUMES_ON_DELETE`. Recreating a deleted
cluster uses fresh storage even when its previous volume was retained. Memory storage
mode remains ephemeral. Previously unpersisted data cannot be recovered from metadata.

Legacy metadata migrates using its stored account and ARN region. Existing scoped
records take precedence. Conflicting legacy records remain in the metadata snapshot
under the owning account's `legacy-clusters/` keys for manual recovery and are not
started. Contradictory ownership is reported without allocating a backend.

`POST /_floci/state/reset` removes the proxies and containers of every account's
clusters, and their volumes as a delete does, before the clusters go, and frees their
ports. While it runs, `CreateCluster`, `UpdateCluster`, `DeleteCluster`, `TagResource`
and `UntagResource` answer `ServiceUnavailable` (503). It waits up to 15 seconds for
those under way, and for clusters coming back after a restart, and answers 503 when they
take longer. When a container or volume cannot be removed the reset fails, keeps that
cluster and the rest of the state, and can be sent again. The container and volume of an
earlier run of Floci are left behind, with a warning in the log, when no Docker daemon
answers. Closing an account with Organizations removes its clusters' proxies, containers
and volumes the same way.

### Docker networks

A cluster's Redis/Valkey backend runs with protected mode off and answers every connection that reaches it until
Floci's proxy turns its default user off at the first session. Clients reach it only through that proxy, whose
endpoint `DescribeClusters` reports. It joins `floci-aws-backend-memorydb`, a
network only these backends and Floci are on, never the network Lambda functions, ECS tasks or EC2 instances share;
see [Backend networks](../configuration/docker.md#backend-networks). `FLOCI_SERVICES_MEMORYDB_DOCKER_NETWORK` places
them on a network of your choice instead.

### Docker Compose

MemoryDB requires the Docker socket and port range exposure. For private registry authentication and other Docker settings see [Docker Configuration](../configuration/docker.md).

```yaml
services:
  floci:
    image: floci/floci:latest
    ports:
      - "4566:4566"
      - "6400-6419:6400-6419"   # MemoryDB proxy ports
    volumes:
      - /var/run/docker.sock:/var/run/docker.sock
    environment:
      FLOCI_DOCKER_NETWORK: my-project_default
```

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

# Create a cluster (starts a Valkey container)
aws memorydb create-cluster \
  --cluster-name my-memdb \
  --node-type db.t4g.small \
  --acl-name open-access \
  --endpoint-url $AWS_ENDPOINT_URL

# Get the connection address and port
aws memorydb describe-clusters \
  --cluster-name my-memdb \
  --query 'Clusters[0].ClusterEndpoint' \
  --endpoint-url $AWS_ENDPOINT_URL

# Connect with redis-cli (use the Port from ClusterEndpoint)
redis-cli -h localhost -p 6400 ping

# Delete the cluster
aws memorydb delete-cluster \
  --cluster-name my-memdb \
  --endpoint-url $AWS_ENDPOINT_URL
```
