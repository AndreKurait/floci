# ElastiCache

**Protocol:** Query (XML) for management API + Redis RESP protocol for data plane
**Management Endpoint:** `POST http://localhost:4566/`
**Data Endpoint:** `localhost:<proxy-port>` (TCP)

Floci manages real Valkey/Redis Docker containers and proxies TCP connections to them. This means any Redis client works — including IAM authentication.

## Encrypted cache connections

Redis/Valkey replication groups with transit encryption enabled take TLS at the advertised
proxy endpoint. This includes groups using an AUTH token or IAM authentication, and a group
remains encrypted when its last user group is removed. With `TransitEncryptionMode` set to
`preferred`, the endpoint takes both TLS and unencrypted connections so clients can move to
TLS; any other encrypted group takes TLS only. A modify that moves a `preferred` group to
`required` closes its open unencrypted connections, as AWS does, and its TLS connections carry
on. AWS adds new TLS endpoints while a group is `preferred`; Floci serves both kinds on the one
endpoint. Serverless Redis/Valkey endpoints take TLS only. Unencrypted caches and Memcached
retain their existing transport.

A `preferred` group takes no user group and no AUTH token, as in AWS, since its clients could send
their passwords unencrypted. `CreateReplicationGroup` answers `InvalidParameterCombination`.
`ModifyReplicationGroup` answers `InvalidParameterValue` for a user group, also when the same call
sets the mode to `required`: that takes a call of its own first. An update of a stack may do both
at once; what AWS's CloudFormation does there is not documented.

The cache listener uses a server certificate issued by Floci's shared local CA, including
the default Floci endpoint names, IPv4 and IPv6 loopback, `host.docker.internal`,
the `floci.base-url` host, and the configured Floci and cluster-announce hostnames.
The listener renews its leaf certificate a minute before it expires, never past the CA's own
expiry, while retaining the same trusted CA.
Trust `{persistent-path}/tls/floci-root-ca.crt` or the CA from `GET /_floci/ca.pem`.
The main HTTP listener's TLS setting does not disable cache transit encryption.

```bash
valkey-cli --tls --cacert ./floci-root-ca.crt -h localhost -p "$CACHE_PORT" \
  --user "$CACHE_USER" --askpass PING
```

TLS terminates in Floci's cache proxy; the Docker backend hop retains its existing
transport. This does not add Memcached transit encryption.

## User access strings

For Redis/Valkey replication groups, cluster-mode groups included, and serverless caches, the auth
proxy applies each associated user's `AccessString` to a private backend ACL identity.
Valkey enforces command, key and Pub/Sub channel permissions. Authenticating a
subscribe-only user does not grant `SET` or `FLUSHALL`. A cache with no users, open or
with an auth token, runs each session as a private backend identity too, with every permission but
the restricted commands below. The backend default account is disabled at the first session, so
another `AUTH` or `HELLO AUTH` cannot regain its unrestricted permissions, and no session can have its
backend replicate from, or migrate keys into, another cache's backend.

Backend passwords are generated in memory separately from frontend passwords and IAM
tokens. Even `+@all` users cannot manage ACLs or backend configuration, load modules,
reconfigure replication, shut down the engine, or observe administrative commands through
`MONITOR` or `SLOWLOG`. `SYNC` and `PSYNC` are also denied: replication streams can expose
keys outside a user's permitted key patterns. `SAVE`, `BGSAVE`, `BGREWRITEAOF`, and `MIGRATE`
are denied as well, preventing backend persistence operations and outbound key migrations.
These restrictions protect private backend credentials and key boundaries. AWS lists these among its
[restricted cache commands](https://docs.aws.amazon.com/AmazonElastiCache/latest/dg/SupportedCommands.html).
If the backend reports that the ACL command is unknown during user setup, the proxy closes the connection.
Its debug log identifies the missing command. Use an ACL-enabled Valkey or Redis 6+ image.

In a cluster-mode group, each node has a proxy of its own, which applies the access string on that
node when the user signs in there. A client that follows a `MOVED` redirect signs in to the other
node's proxy, as it does on AWS. Sessions on a cluster node also cannot run the `CLUSTER`
subcommands ElastiCache restricts, which change the cluster's topology, slots or failover state:
`ADDSLOTS`, `ADDSLOTSRANGE`, `BUMPEPOCH`, `DELSLOTS`, `DELSLOTSRANGE`, `FAILOVER`, `FLUSHSLOTS`,
`FORGET`, `LINKS`, `MEET`, `REPLICATE`, `RESET`, `SAVECONFIG`, `SET-CONFIG-EPOCH` and `SETSLOT`.
Before the first node disables its `default` account, which its first session does, Floci gives every
node a private replication user and sets `masteruser` and `masterauth` to it, so replication keeps
authenticating. No session can read that password back, since `CONFIG` is denied to every one.

`ModifyUser` with `AccessString` or `AppendAccessString` is installed on the backend at once
for every replication group, every node of a cluster-mode group and every serverless cache that
holds the user, so it applies to connections that are already open. A change that cannot be
installed, such as one with a selector, is logged and the open sessions keep their old permissions
until the user authenticates again. Other
changes, such as adding a user to a group or associating a user group with a cache, are
installed on the next successful authentication; reconnect to apply them promptly.
Revoked members' existing sessions are not proactively disconnected by this change.
ACL selectors are rejected before backend changes: a selector can grant permissions
independently of the root rules used to protect private backend credentials. Read-only
`ACL` commands are also unavailable through these sessions.

## Signing in again

A connection can send `AUTH`, or `HELLO` with `AUTH`, again after it has signed in, to refresh an
IAM token or to switch to another user. The proxy checks those credentials as it does at sign-in,
for caches with users and for caches with an AUTH token. Accepted credentials switch the
connection to that user and its access string. Refused credentials get `WRONGPASS` and leave the
connection signed in as before, as Valkey does. An `AUTH` or `HELLO` over 64 KiB, too large to
check, is refused the same way. The client's password or token never reaches the backend: the proxy
relays the command with the backend user's private credentials instead. A cache
without authentication relays these commands to the engine as sent.

## Changing the AUTH token

`ModifyReplicationGroup` with an `AuthToken` changes the token of a replication group, as `AuthTokenUpdateStrategy`
says:

- `ROTATE`, the default: the new token is taken beside the newest one before it, any older one no more. A group that
  asked for no token stays open to clients without one, whatever they give, until a `SET`.
- `SET`: only the token of the last `ROTATE` is taken, and every new connection needs it. The request gives that token;
  it is refused with another one (`InvalidParameterValue`) and without a `ROTATE` before.
- `DELETE`, without a token: both go, as the group moves to a user group in the same request.

The change takes effect at once, also without `ApplyImmediately`, and connections that are open stay open. From a
`ROTATE` to its `SET` the group and its member clusters answer with `PendingModifiedValues.AuthTokenStatus` as
`ROTATING`.

The group has to require encryption in transit and run Valkey 7.2, Redis 5.0.6 or newer, and a token has 16 to 128
printable characters without `/`, `"`, `@` and `%`. AWS documents these conditions but not the error codes of all of
them; Floci answers `InvalidParameterCombination` or `InvalidParameterValue`. A group uses a token or user groups, so
a request with a token for a group that has user groups has to remove them (`RemoveUserGroups`); Floci refuses it with
`InvalidParameterCombination` otherwise.

## Supported Management Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `ValidateIamAuthToken` | Validate an IAM auth token (data-plane auth) |
| `CreateReplicationGroup` | Start a new Redis/Valkey cluster; `AtRestEncryptionEnabled`, `KmsKeyId` (resolved to the key ARN, see [KMS keys](#kms-keys)), `SnapshotRetentionLimit`, `SnapshotWindow`, `Tags`, `UserGroupIds` and `LogDeliveryConfigurations` are kept and returned, with the group `ARN`. Each enabled log delivery configuration reads back as `active`, or as `error` with a `Message` when it names a CloudWatch Logs group that does not exist (the group is not created); Floci delivers no logs. `UserGroupIds` needs `TransitEncryptionEnabled` or an `AuthToken` |
| `DescribeReplicationGroups` | List clusters and their connection info |
| `ModifyReplicationGroup` | Modify `SnapshotRetentionLimit`, `SnapshotWindow` and `CacheParameterGroupName` (see [Cache Parameter Groups](#cache-parameter-groups)), and the associated user groups (`UserGroupIdsToAdd`, `UserGroupIdsToRemove`, `RemoveUserGroups`). A cache with user groups no longer takes its AUTH token, `AuthTokenUpdateStrategy=DELETE` removes the token when adding a user group, and removing the last user group leaves the cache without access control. `AuthToken` changes the AUTH token, see [Changing the AUTH token](#changing-the-auth-token) |
| `IncreaseReplicaCount` | Raise a cluster-mode-disabled group's replicas to `NewReplicaCount` (up to 5), with `ApplyImmediately=true`. See [Replicas and failover](#replicas-and-failover) |
| `DecreaseReplicaCount` | Lower a cluster-mode-disabled group's replicas to `NewReplicaCount`, with `ApplyImmediately=true`; `ReplicasToRemove` is not supported |
| `TestFailover` | Promote the next member of node group `0001` of a cluster-mode-disabled group with automatic failover enabled |
| `DeleteReplicationGroup` | Stop and remove a cluster, after a snapshot named `FinalSnapshotIdentifier` where the request gives one. `RetainPrimaryCluster=true` is refused |
| `CreateUser` | Create a user with password, no-password-required or IAM authentication, set through `AuthenticationMode` or the top-level `Passwords` and `NoPasswordRequired` |
| `DescribeUsers` | List ElastiCache users |
| `ModifyUser` | Change a user's passwords and authentication mode, replace its access string with `AccessString` or add to it with `AppendAccessString` |
| `DeleteUser` | Remove an ElastiCache user |
| `CreateUserGroup` | Create a user group; a `redis` group must contain a user named `default`, a `valkey` group need not |
| `DescribeUserGroups` | List user groups with their users and the replication groups and serverless caches using them |
| `ModifyUserGroup` | Add or remove users, or change the engine; membership changes apply to authentication at once |
| `DeleteUserGroup` | Remove a user group that no replication group or serverless cache uses |
| `CreateCacheCluster` | Start a Memcached cluster, or a single-node Redis/Valkey one (`NumCacheNodes` must be 1) |
| `CreateServerlessCache` | Create a local Valkey, Redis or Memcached runtime with serverless metadata |
| `DescribeServerlessCaches` | List serverless caches, settings and endpoints |
| `ModifyServerlessCache` | Update metadata and user-group association while retaining cache data |
| `DeleteServerlessCache` | Delete serverless metadata and its backing runtime; `FinalSnapshotName` takes a snapshot first, and one that cannot be taken keeps the cache. See [Serverless snapshots](#serverless-snapshots) |
| `CreateServerlessCacheSnapshot` | Take a manual snapshot of a Valkey or Redis serverless cache: its RDB data, `available` as soon as the call returns. `Tags` and `KmsKeyId` are kept; Floci does not encrypt it, see [KMS keys](#kms-keys) |
| `DescribeServerlessCacheSnapshots` | List snapshots by `ServerlessCacheName`, `ServerlessCacheSnapshotName` and `SnapshotType`, paged by `MaxResults` (1 to 50) and `NextToken` |
| `DeleteServerlessCacheSnapshot` | Delete a serverless cache snapshot and its data |
| `DescribeCacheClusters` | List cache clusters: Memcached, single-node Redis/Valkey, and replication group members |
| `DeleteCacheCluster` | Stop and remove a cache cluster, after a snapshot named `FinalSnapshotIdentifier` where the request gives one |
| `CreateCacheSubnetGroup` | Create a cache subnet group |
| `DescribeCacheSubnetGroups` | List cache subnet groups |
| `ModifyCacheSubnetGroup` | Replace a group's description or subnets |
| `DeleteCacheSubnetGroup` | Delete a cache subnet group |
| `CreateCacheParameterGroup` | Create a cache parameter group |
| `DescribeCacheParameterGroups` | List parameter groups, including the AWS defaults |
| `ModifyCacheParameterGroup` | Set parameters on a group |
| `DescribeCacheParameters` | List the parameters set on a group |
| `DeleteCacheParameterGroup` | Delete a cache parameter group |
| `AddTagsToResource` | - |
| `RemoveTagsFromResource` | - |
| `ListTagsForResource` | Read stored tags for supported ElastiCache resource ARNs |
| `DescribeCacheEngineVersions` | A static catalogue of redis, valkey and memcached versions with their parameter group families, filtered by `Engine`, `EngineVersion`, `CacheParameterGroupFamily` and `DefaultOnly` |
| `CreateSnapshot` | Take a manual snapshot of a cluster-mode-disabled replication group, named by `ReplicationGroupId` or by one of its `CacheClusterId`s, or of a standalone Redis or Valkey cache cluster, named by `CacheClusterId`: the RDB file of its backend, `available` as soon as the call returns. See [Snapshots](#snapshots) |
| `DescribeSnapshots` | List manual snapshots matching every one of `SnapshotName`, `ReplicationGroupId`, `CacheClusterId` and `SnapshotSource`, paged by `MaxRecords` and `Marker` |
| `DeleteSnapshot` | Delete a snapshot and its RDB archive |
<!-- floci:actions:end -->

`DeleteReplicationGroup` also deletes the group's CloudWatch
[resource metrics configuration](cloudwatch.md#resource-metrics-configuration), as AWS does.

Replication groups, cache clusters, snapshots, users, user groups, subnet groups and parameter groups belong to
the Region they were created in: a request signed for another Region neither finds nor changes them. The
built-in `default` user is in every Region. Apart from parameter groups and serverless caches, a name is taken
once per account in Floci, where AWS takes it once per Region.

### Serverless caches and user groups

`CreateServerlessCache`, `DescribeServerlessCaches`, `ModifyServerlessCache` and
`DeleteServerlessCache` use the native AWS Query protocol. Valkey and Redis caches reuse the
existing single-node Valkey container and shared proxy port range. Memcached caches reuse the
existing Memcached container runtime. Their internal backing clusters are hidden from ordinary
cluster management APIs. `Endpoint` and `ReaderEndpoint` identify the same local runtime.

Every account has a built-in user with id and name `default` (no password, `on ~* +@all`) that
cannot be modified or deleted; a custom user named `default` can take its place in a group.
User groups support create, describe, modify and delete. Redis groups require a `default` user;
Valkey groups can be empty and accept authenticated Redis or Valkey users. Caches read the current
group membership and user credentials on each authentication. An attached empty group still
requires authentication and grants no access. Removing `UserGroupId` through `RemoveUserGroup`
allows anonymous connections. Attached groups cannot be deleted until their cache association
is removed. IAM authentication validates tokens against the public serverless cache name.

Descriptions, security groups, usage limits, snapshot schedules and user-group associations can
be modified without recreating the runtime or dropping cached values. Supplied subnets, security
groups and [KMS keys](#kms-keys) must exist in the caller's account and region; network resources must belong
to one VPC. Names, settings, tags, owner account and runtime identity use the existing ElastiCache
storage mode. Restart recovery reserves proxy ports and restores authentication and endpoints;
the cache keyspace itself comes back empty, as for the other local cache runtimes.

Tags on a serverless cache are set at creation and changed with `AddTagsToResource` and
`RemoveTagsFromResource`.

Local serverless caches have fixed capacity and plaintext TCP endpoints. Usage limits, subnet and
security-group placement, KMS encryption and snapshot schedules are metadata; they do not enable
autoscaling, VPC networking, encryption or scheduled snapshots. Restoring a serverless cache from a snapshot
(`SnapshotArnsToRestore`) is rejected explicitly. Engine/version transitions are rejected; supported major versions are
Valkey 8, Redis 7 and Memcached 1.6. With Docker unavailable, metadata operations still work and
connections require a reachable Docker daemon and a runtime restart. Serverless cache pagination is not
implemented.

### Serverless snapshots

`CreateServerlessCacheSnapshot` saves the data of a Valkey or Redis serverless cache and keeps it in a store of
its own beside the snapshot record, named in lowercase (1 to 255 characters). The snapshot's ARN is
`arn:aws:elasticache:<region>:<account>:serverlesscachesnapshot:<name>`, and `AddTagsToResource`,
`RemoveTagsFromResource` and `ListTagsForResource` take it. A snapshot outlives its cache, and a name in use is
refused with `ServerlessCacheSnapshotAlreadyExistsFault`. A Memcached serverless cache holds no data Floci can
save, so it cannot be snapshotted and is refused with `InvalidServerlessCacheStateFault`. A snapshot cannot be
restored into a serverless cache.

With persistent storage the records are in `elasticache-serverless-snapshots.json` and the data in
`elasticache-serverless-snapshot-data.json`, so that a tag change, which saves the record, does not rewrite the
data. A snapshot writes its data before its record and a delete removes its record before its data, so a snapshot
that is listed always has its data. An earlier build kept the data inside the record: the first start of this build
moves it to the new file, once, and a record that is already moved is left as it is. A move that stops halfway
leaves the data in both files, and the next start finishes it. Nothing reads the data back yet, so a start of an
earlier build on the same files reads the records without their data and loses nothing it could use.

`DeleteServerlessCache` with `FinalSnapshotName` takes that snapshot before it deletes anything, and deletes the
cache only once the snapshot exists. A name in use, a Memcached cache or a cache whose data cannot be read
fails the delete, and the cache stays as it was. A delete that fails after its snapshot was taken keeps that
snapshot, because the delete may have destroyed the data before it failed, and the snapshot stays tied to that
cache. The retry of the same delete takes the name again, replacing the snapshot only while the cache still runs
in the container the snapshot was read from. When that container has changed (a restart of Floci gives the cache a
new, empty one), the snapshot stands if the new container holds no key. A customer may have written keys there
since, and no snapshot holds them, so the retry is then refused with `InvalidServerlessCacheStateFault`, as it is
when the keys cannot be read, and the cache stays as it is; deleting it with another `FinalSnapshotName` takes the
cache as it is. The same refusal applies to a container that still runs and cannot be read again, in the first
container or another: what was written since is unknown, and deleting the cache without a `FinalSnapshotName` keeps
the snapshot of the earlier attempt as it is. A cache whose container is gone keeps the snapshot of the earlier
attempt, because nothing can write to it. The name is never taken over for another cache, not even a new cache of
the same name: the delete is refused with `ServerlessCacheSnapshotAlreadyExistsFault`. Two requests that use one
snapshot name at the same time cannot both succeed: the second is refused. With IAM enforcement on, a
`FinalSnapshotName` also asks `elasticache:CreateServerlessCacheSnapshot`, as AWS does.

A CloudFormation stack applies the `FinalSnapshotName` of an
[`AWS::ElastiCache::ServerlessCache`](cloudformation.md) when it deletes the cache, and when an update replaces
the cache under a new `ServerlessCacheName` (not under `UpdateReplacePolicy: Retain`, which deletes nothing). The
snapshot's action is asked before the delete, and for a replacement before the new cache is made. A snapshot that
cannot be taken leaves the cache and the resource in `DELETE_FAILED`. The name in force is the one of the last
deployment that created or updated the cache: a stack made before this support has none recorded, and its
cache is deleted without a snapshot until the stack next updates the resource. The rollback of a create or of a
replacement deletes the cache it made without a snapshot.

### Single-node Redis/Valkey clusters

`CreateCacheCluster` serves three engines. `Engine=memcached` starts a Memcached container and
reports its node-discovery `ConfigurationEndpoint`. `Engine=redis` or `Engine=valkey` starts a
single-node cluster with no replication group: the same Valkey container and auth proxy a
cluster-mode-disabled replication group gets, on a port from the same proxy range, which defaults
to 6379. AWS allows only one node in that shape, so `NumCacheNodes` greater than 1 is refused with
`InvalidParameterValue`, as it is on a live account.

This is the call `aws_elasticache_cluster` with `engine = "redis"` emits, which is why it is not
interchangeable with `CreateReplicationGroup`: a single-node cluster created this way never appears
in `DescribeReplicationGroups`. Following AWS, it carries no `ConfigurationEndpoint` either, and
reports its node's address under `CacheNodes` when the request sets `ShowCacheNodeInfo`. These
clusters are re-provisioned after a Floci restart, the same as replication groups and Memcached
clusters.

An id is taken across all three at once: a standalone cache cluster, a Memcached cluster and a
replication group cannot share one. Two of them would have `DescribeCacheClusters` report the same
id twice, and for a cache cluster against a replication group it is worse, since Floci names both
their containers `valkey-<id>` and keys both their proxies by it. Whichever create arrives second
is refused, whether it is `CreateCacheCluster` or `CreateReplicationGroup`, rather than allowed to
remove the first's container. The nodes of a cluster-mode group (`<id>-0001-001` and so on) count too,
each by its own id: no other cache can take one, and a group whose node would get the id of a cache
that is there is refused with `ReplicationGroupAlreadyExists`.

Two accounts can each have a cache of the same id. The containers of every account but the default
one have the account's id before the cache's: `valkey-111111111111_<id>`.

`CacheSubnetGroupName` must name a subnet group that exists, as on AWS, in `CreateCacheCluster` for
every engine and in `CreateReplicationGroup`; otherwise the create is refused with
`CacheSubnetGroupNotFoundFault`. `default`, the group ElastiCache provides itself, is accepted
without creating it.

Each record re-reserves its proxy port as it is restored, before Floci serves anything, so a
create is never handed a port a surviving cluster or replication group still advertises.

#### Port, when two caches ask for the same one

On AWS, `Port` belongs to a cache's own endpoint. 6379 is the Redis default, so nearly every
ElastiCache cluster uses it and they coexist: each cache gets a DNS name of its own, and the
port never has to tell them apart. Floci puts every cache's proxy on one host, where a TCP port
is exclusive and the port is the only thing that does tell them apart.

This section is about `Engine=redis` and `Engine=valkey`, the engines Floci fronts with an auth
proxy. `Engine=memcached` never reaches any of it: `CreateCacheCluster` routes that engine to a
path the `Port` is not passed to, so a pinned port is silently ignored and the cluster reports
the Docker-published port it is actually on. The safety property below holds there for a
different reason, not because the rules do.

So a `Port` you pass is honored when it is free and inside
`FLOCI_SERVICES_ELASTICACHE_PROXY_BASE_PORT`/`_MAX_PORT`, and otherwise the cache is served on
another port from that range, which is the port its endpoint then reports. A create is never
refused for a port that is merely taken: refusing the second cache on 6379 breaks any module
standing up two Redis clusters, and any suite running one per test in parallel.

**The port a cache reports is always the port it is actually on.** If you pinned one Floci could
not give you, the endpoint reports the substitute rather than the port you asked for, and the
create logs a warning saying which and why. That is a visible difference: terraform treats the
port as replacement-forcing, so a pinned port that was unavailable shows up as a diff on the
next plan. It is deliberately preferred to the alternative, where a cache reports the port you
pinned while listening somewhere else, because that endpoint names a *different* cache's
listener and a client following it reads the wrong cache's data with no error.

The only port rejection left is a range check: `Port` must be between 1150 and 65535. That bound
is the one `RdsService.reserveProxyPort` applies to the same argument, not a measurement of
ElastiCache's own limit, which nothing here establishes. It is strictly more permissive than the
proxy-range check it replaced, so the direction it could be wrong in is accepting a port AWS
would refuse, never refusing one AWS accepts.

`SnapshotRetentionLimit`, `SnapshotWindow`, `PreferredMaintenanceWindow`,
`PreferredAvailabilityZone`, `SecurityGroupIds`, `NetworkType`, `IpDiscovery` and
`AtRestEncryptionEnabled` (output-only on real AWS's CreateCacheCluster; accepted here leniently and echoed) are kept and echoed by `DescribeCacheClusters`, with the same defaults
and the same validation the replication group applies, since every one is an optional
`aws_elasticache_cluster` argument that would otherwise read back unset and leave a permanent
plan diff. `NotificationConfiguration` and `LogDeliveryConfigurations` are **not** modelled: a
request may send them, and the describe will not report them back.

### Cluster Mode

`SecurityGroupIds` supplied to `CreateReplicationGroup` are stored with the group and returned
on every member by `DescribeCacheClusters` as `SecurityGroups` memberships with `Status=active`.
This includes shards and replicas in cluster mode. Groups without stored IDs return no memberships.
`ModifyReplicationGroup` accepts `SecurityGroupIds` and replaces the whole stored list, on the
group and every member; a modify that names none leaves the memberships untouched. The IDs are
control-plane metadata, not network rules applied to the backing cache containers.

`CreateReplicationGroup` provisions a real sharded Valkey cluster when the request asks for one:
`NumNodeGroups` greater than 1, a `default.*.cluster.on` parameter group, a custom parameter group
with `cluster-enabled` set to `yes`, or `ClusterMode=enabled`.

Floci starts one `--cluster-enabled` container per node — `NumNodeGroups × (1 + ReplicasPerNodeGroup)`
in total — forms the cluster (config epochs, MEET, slot assignment, replica attachment), and fronts
each node with its own auth-proxy port from the proxy port range. Nodes announce Floci's configured
hostname as their preferred endpoint (`cluster-announce-hostname` with
`cluster-preferred-endpoint-type hostname`, plus `cluster-announce-client-ipv4`/
`cluster-announce-port`), so `CLUSTER SLOTS`, `CLUSTER SHARDS` and `MOVED`/`ASK` redirects hand
clients the same name the `ConfigurationEndpoint` reports, while the cluster bus keeps using the
backend network. Any cluster-aware Redis/Valkey client works against the reported
`ConfigurationEndpoint`.

Because clients must resolve the announced name to follow redirects, a `FLOCI_HOSTNAME` that only
resolves inside Floci's Docker network (such as the Compose service name `floci`) breaks
cluster-aware clients connecting from outside it. Set
`FLOCI_SERVICES_ELASTICACHE_CLUSTER_ANNOUNCE_HOSTNAME` to a universally resolvable name in that
case — the shipped `docker-compose.yml` uses `localhost.floci.io`, which public DNS resolves to
`127.0.0.1` on the host (reaching the published proxy ports) while the Compose network alias and
Floci's embedded DNS resolve it to the Floci container from inside Docker. Cluster-mode groups
then announce that name and report it as their `ConfigurationEndpoint`.

With `persistent`, `hybrid` or `wal` storage, every replication group, standalone cache cluster
and Memcached cluster is re-provisioned from its persisted record on startup: containers are restarted, cluster-mode groups
are re-formed, and proxy ports are re-reserved. Caches restart empty, as on any Floci restart:
only the topology is persisted, never the keyspace.

Ports are re-reserved and records marked `creating` before Floci reports ready; the container
restarts and cluster formation run in the background so a slow Docker daemon cannot delay
readiness, and each record flips to `available` once its data plane is back. A replication group
whose data plane cannot be brought back is reported with status `create-failed` instead of
`available`, and its member clusters answer `DescribeCacheClusters` with `restore-failed`
(`CacheClusterStatus` has no `create-failed` value). A standalone cache cluster or Memcached
cluster that cannot be brought back reports `restore-failed` directly.

Reporting a failed record as failed matters more than it looks. A record that is left unreconciled
keeps its `available` status with nothing behind the endpoint, so the control plane answers healthy
while every connection fails, and the proxy port it still advertises is free for the next create to
take: the old endpoint then reaches an unrelated cache rather than failing cleanly.

A Memcached cluster's endpoint follows its new container. Outside Docker, Floci publishes the
backend on a host port Docker picks per run, so a restored cluster's `ConfigurationEndpoint` port
can differ from the one it had before the restart. Replication groups and standalone cache
clusters keep their port: it is a proxy port Floci owns and re-reserves.

A delete that arrives while a record is still `creating` wins. The restore takes the same
per-record monitor `DeleteReplicationGroup` and `DeleteCacheCluster` take, and skips its write-back
when the record is gone, so a group or cluster deleted in the first seconds after boot stays
deleted rather than coming back `available`. Any container the abandoned restore had already
started is stopped.

`DescribeReplicationGroups` reports the topology honestly: `ClusterEnabled`, one `NodeGroup` per
shard with its `Slots`, `NodeGroupMembers`, and `MemberClusters`. Each member also answers
`DescribeCacheClusters` (as on AWS), which is what terraform-provider-aws reads node type, engine
version and port from.

Cluster mode requires a Valkey 8.1+ image (the default `valkey/valkey:8` qualifies) for
`cluster-announce-client-ipv4` support. Each node consumes one port from the proxy range, so size
`FLOCI_SERVICES_ELASTICACHE_PROXY_BASE_PORT`/`_MAX_PORT` to the number of nodes you need.

```bash
aws elasticache create-replication-group \
  --replication-group-id my-sharded-cache \
  --replication-group-description "Sharded dev cache" \
  --engine valkey \
  --cache-parameter-group-name default.valkey8.cluster.on \
  --num-node-groups 2 \
  --replicas-per-node-group 1 \
  --endpoint-url $AWS_ENDPOINT_URL

aws elasticache describe-replication-groups \
  --replication-group-id my-sharded-cache \
  --query 'ReplicationGroups[0].ConfigurationEndpoint' \
  --endpoint-url $AWS_ENDPOINT_URL

redis-cli -c -h localhost -p <configuration-endpoint-port> set mykey "hello"
```

### Cache Subnet Groups

A subnet group's VPC and each subnet's availability zone are read from the subnets themselves, as
AWS reads them, so the subnets have to exist in the emulator's EC2 first. Subnets that are unknown,
or that span more than one VPC, are refused the way AWS refuses them.

### Cache Parameter Groups

The `default.*` groups AWS publishes are listed for every family it supports, and cannot be modified
or deleted — AWS refuses those by the identifier rule, since a name it accepts cannot contain a dot.

floci does not carry AWS's per-family catalogue of parameter names, which runs to dozens per family.
It therefore stores whatever parameters a caller sets and reports them with source `user`, rather
than rejecting names a partial catalogue happens to be missing, which would refuse configurations
AWS accepts. `DescribeCacheParameters` returns those parameters; a request for `system` or
`engine-default` parameters returns none, and listings are unpaged.

A replication group that names a parameter group is refused with `CacheParameterGroupNotFound` when
no such group exists, and a parameter group still referenced by a replication group cannot be
deleted: `DeleteCacheParameterGroup` answers `InvalidCacheParameterGroupState` until that
replication group is gone or uses another parameter group. The reference counts from the moment
`CreateReplicationGroup` accepts the name, not from when the group is stored, so a delete that lands
while that create is still provisioning its container is refused too.

`ModifyReplicationGroup` moves a replication group to the `CacheParameterGroupName` it names at once,
also without `ApplyImmediately`, and the group it had can then be deleted. One of another family than the
engine version's is refused with `InvalidParameterCombination`; an `EngineVersion` in the same request
decides the family, although Floci keeps the version the group has. Without one, the family of the
current parameter group is accepted too, so it stays valid after such an upgrade. A parameter group
that would turn cluster mode on or off is refused with `InvalidParameterValue`. Floci does not change
the cluster mode of an existing replication group, so it ignores `ClusterMode` in the request and
refuses such a parameter group with it too.

### IAM enforcement

With IAM enforcement on, each action is checked on the resources the AWS Service Authorization
Reference lists for it, read from the request: a cache cluster by its `CacheClusterId`, a
replication group by its `ReplicationGroupId`, a parameter group by its `CacheParameterGroupName`, a
subnet group by its `CacheSubnetGroupName`, a snapshot by its `SnapshotName`, a user by its `UserId`,
a user group by its `UserGroupId` (and, for `ModifyUserGroup`, each user its `UserIdsToAdd` and
`UserIdsToRemove` name) and a serverless cache by its `ServerlessCacheName`, each as
`arn:aws:elasticache:<region>:<account>:<type>:<name>`, the ARN ElastiCache mints. The tagging
calls are checked on the resource whose ARN their `ResourceName` gives, and find it by that whole ARN
alone. A Describe action naming no resource is checked on `*`.

A policy can limit what a caller creates and changes by ElastiCache's own condition keys, such as
`elasticache:CacheNodeType`, `elasticache:NumNodeGroups`, `elasticache:EngineVersion` or
`elasticache:TransitEncryptionEnabled`, as the
[guide's example policies](https://docs.aws.amazon.com/AmazonElastiCache/latest/dg/IAM.ConditionKeys.html) do. AWS
gives them on the cluster, the replication group, the serverless cache and the user, so a statement with such a
condition does not cover the parameter group and the subnet group of the request, which need a statement of their own.
The caches and users of a CloudFormation stack are checked the same way. [IAM](iam.md) lists what each key is read from.

Names are stored in lower case, as AWS stores them
["as a lowercase string"](https://docs.aws.amazon.com/AmazonElastiCache/latest/APIReference/API_CreateReplicationGroup.html),
and a request finds the resource whatever letters it gives. One saved by an older build under a name with
capitals keeps it, in its ARN, its container and a stack that made it, and is found, changed and deleted by
exactly it; the name in lower case is another resource. A request is checked on the ARN of the resource it finds.
`DescribeCacheClusters` and `DeleteCacheCluster` name a cluster that does not exist as the request does:
`CacheCluster not found: My-Cache`.

A user whose authentication mode is IAM signs in only when the credential that signed its token may
connect, as the ElastiCache guide says: "The IAM identity needs an associated policy to grant the
`elasticache:Connect` action to the ElastiCache cache and ElastiCache user". The proxy checks
`elasticache:Connect` on the replication group's or serverless cache's ARN and on the user's, with
each one's tags as `aws:ResourceTag/<key>`. A token naming no IAM user of the cache signs in nowhere
under enforcement, since the grant names the user. A connection to a replication group carries the
client's address as `aws:SourceIp`, as the guide lists it: "When using IAM authentication with
replication groups, aws:SourceIp and aws:ResourceTag/%s (from associated replication groups and
users) are supported". The guide gives a serverless cache reached through a VPC endpoint
`aws:VpcSourceIp`, `aws:SourceVpc` and `aws:SourceVpce` instead, which Floci does not set, as it
reaches a serverless cache through no VPC endpoint.

### KMS keys {#kms-keys}

`CreateReplicationGroup`, `CreateServerlessCache`, `CreateSnapshot` and `CreateServerlessCacheSnapshot` take the key
that encrypts what they make as `KmsKeyId`, by its ID, its ARN or an alias. Floci encrypts nothing with it.

- **The caller's permissions.** With IAM enforcement on, a caller who names a customer managed key also needs
  `kms:CreateGrant` and `kms:DescribeKey` on it, and one who lacks either is answered `AccessDenied` (403). The create
  handlers of AWS's CloudFormation types for these caches and snapshots all need both, and
  [At-Rest Encryption in ElastiCache](https://docs.aws.amazon.com/AmazonElastiCache/latest/dg/at-rest-encryption.html)
  says that a cache takes one grant on its key and a backup another. A cache or a snapshot of a stack needs them of
  whoever the stack acts as. A request that names no key asks for nothing.
- **The key itself.** With IAM enforcement on, a key that is disabled, pending deletion or asymmetric, or that does not
  exist in the Region, is refused with `InvalidParameterValue` (400), and so nothing is made. With enforcement off
  `CreateServerlessCache` refuses the same keys, `CreateReplicationGroup` takes an asymmetric one, and the two snapshot
  operations take any.
- **Conditions.** Each permission is asked for through both services the guide says a `kms:ViaService` condition has to
  name, `elasticache.<region>.amazonaws.com` and `dax.<region>.amazonaws.com`. The grant carries
  `kms:GrantIsForAWSResource` as `true`. AWS does not document what the grant holds, so a policy that limits it by
  anything else, such as `kms:GrantOperations`, refuses the request.

The handler of `AWS::ElastiCache::ReplicationGroup` lists `kms:Decrypt`, `kms:Encrypt` and `kms:GenerateDataKey` too.
Floci asks for none of them, as no other source names them for the request. Floci creates no grant.

## Replicas and failover

The members of a cluster-mode-disabled replication group share one backend, so a replica is a
member cache cluster the group reports (`MemberClusters`, `NodeGroupMembers`), not a second server.
`IncreaseReplicaCount` and `DecreaseReplicaCount` change the members at once, so `ApplyImmediately`
must be `true` (AWS does not support `false` either), between 0 and 5 replicas, and at least one
while Multi-AZ is enabled. New members take the next numbers, and a decrease removes the
highest-numbered replicas, never the primary. `TestFailover` with `NodeGroupId` `0001` makes the next
member the primary and the old primary a replica, as each `CurrentRole` then reports; the data and
the endpoints stay as they are. It needs automatic failover enabled and at least one replica.
Cluster-mode-enabled groups are refused with `InvalidParameterValue`.

## Updates by a CloudFormation stack

An update of an
[`AWS::ElastiCache::ReplicationGroup`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-elasticache-replicationgroup.html)
calls `ModifyReplicationGroup` for `UserGroupIds`, `SecurityGroupIds`, `SnapshotRetentionLimit`, `SnapshotWindow`,
`TransitEncryptionEnabled`, `TransitEncryptionMode`, `AutoMinorVersionUpgrade`, `PreferredMaintenanceWindow`,
`NotificationTopicArn`, `IpDiscovery` and `LogDeliveryConfigurations`, and `IncreaseReplicaCount` or
`DecreaseReplicaCount` for `NumCacheClusters` while cluster mode is disabled. One of the first that the template drops
goes back to what a created group has, so a group that drops its `UserGroupIds` has none; a dropped `NumCacheClusters`
stays. Encryption in transit cannot be turned off, so an update that asks for it fails. When a later step of the
update fails, the group gets back what it had, except that encryption in transit that was turned on stays on, in the
mode `preferred`.

Another `AuthToken` is a `ROTATE`, the default of `ModifyReplicationGroup`, as the resource type has no property for the
strategy: the group [takes the new token](#changing-the-auth-token) beside the one before it, until the next change or a
`SET`. AWS documents the default but not whether the stack takes the former token away afterwards. A group that cannot
take the token fails the update, and one whose update fails later takes the tokens it took before, not the new one. A
template that drops the token leaves it to the group, with a warning in the log.

An update of an
[`AWS::ElastiCache::CacheCluster`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-elasticache-cachecluster.html)
calls `ModifyCacheCluster` for `VpcSecurityGroupIds`. A cluster whose template drops them has no groups of its own
afterwards, and one gets its groups back when a later step of the update fails.

As on AWS, these replace the group: an `AuthToken` where the template before had none or a blank one, even if the group
kept a token that an earlier template dropped, other `NumNodeGroups` or `NodeGroupConfiguration` unless the
`UpdatePolicy` says `UseOnlineResharding`, and another `ReplicasPerNodeGroup` beside a `NodeGroupConfiguration`. Another
`NumCacheNodes` replaces an `AWS::ElastiCache::CacheCluster` that names no Availability Zone. A replaced cache starts
empty and needs another name, so the update of one with a name of its own fails.

Everything else that AWS changes in place is ignored with a warning in the log that names it: of a replication group
its description, node type, engine version, parameter group, failover and Multi-AZ, and of a cache cluster everything
but its security groups and tags. The cache keeps the parameter group it has, so one that the update replaces, as
another `CacheParameterGroupFamily` does, stays behind, even when the stack is deleted.

## OpenTelemetry metrics

With `floci.services.elasticache.otel-metrics-enabled` set to `true`
(`FLOCI_SERVICES_ELASTICACHE_OTEL_METRICS_ENABLED`), a node-based Valkey replication group emits the
OpenTelemetry metrics the ElastiCache user guide's
[metrics reference](https://docs.aws.amazon.com/AmazonElastiCache/latest/dg/otel-metrics-reference.html)
lists to CloudWatch, where PromQL reads them. It is off by default, where AWS needs no action for the
vended metrics: each node adds about 8 KB to CloudWatch's OTLP store every minute, and about 18 KB every
15 seconds when a configuration selects every metric, which the store keeps for 14 days, and the metrics
are read by polling each node's server with `INFO`.

- The vended metrics are emitted every 60 seconds, on the minute, while the group is available.
- The metrics a [resource metrics configuration](cloudwatch.md#resource-metrics-configuration) selects
  are emitted every 15 seconds, a selected vended metric included, and a configuration without
  `MetricSelections` selects every metric.
- Each metric comes under the instrumentation scope `cloudwatch.aws/elasticache` `1.0.0`, with
  `cloudwatch.solution` `vended` or `detailed` for the tier that emitted it.
- Each data point carries `valkey.role`, `primary` or `replica`, from the server's own role. The
  resource carries the account, Region, group ARN, group, shard and node ids, and the engine's name
  and version. Floci keeps no Availability Zone for a node, so `cloud.availability_zone_id` is left out.
- Counters and up-down counters are cumulative sums from the time the server started.
- Each command is its own `valkey.command` series, its type and category read from the server's
  `COMMAND INFO` and `COMMAND DOCS`.
- `valkey.throttling.active` is always 0, since Floci never manages a node's traffic, and the
  `valkey.durability.*` metrics are not emitted, since Floci keeps no durability configuration.

Only nodes with a running engine emit: every node of a cluster-mode group, and the primary of a group
without cluster mode, whose replicas share its engine. Redis OSS groups, serverless caches and
Memcached emit none, as on AWS. Once a session has turned the backend's default user off, the metrics
are read as the backend's administrator, as snapshots are taken.

The `system.*` and `process.*` host metrics are read from the kernel's own files in the node's
container whenever one is due:

- `process.paging.faults` is the server process's major page faults, from `/proc/<pid>/stat`, for the
  process id the server reports in `INFO`.
- `system.memory.usage` is the memory available without swapping, which counts the caches the kernel
  can free, and `system.paging.usage` is the swap in use, both from `/proc/meminfo`. That file gives the
  Docker host whole, which is the node's host in Floci.
- `system.network.io` and `system.network.packet.count` are the bytes and packets each way on every
  interface of the node but the loopback, from `/proc/net/dev`.
- `process.cpu.time` is the main thread's, as the page reports it, from the server's
  `used_cpu_user_main_thread` and `used_cpu_sys_main_thread`.
- `system.network.allowance_exceeded` is always 0 for each reason, since Floci sets no allowance on a
  node's network.

The files are read with `cat`, so a backend image with none, as a shell-less one can be, emits no
metric read from them.

`system.network.io.rate` and `system.network.packet.rate` are exponential histograms, as on AWS: "The
interface is sampled once a second, and each datapoint is the distribution of those per-second rates".
Each running node's container is sampled through its Docker stats stream, which sends a sample about
once a second, and each sample and the one before it give the bytes and packets per second each way,
summed over the interfaces Docker reports for the container. A data point has delta temporality and
covers the time since the metric's previous one, at most 120 rates each way; read it with
`histogram_quantile`, `histogram_count` or `histogram_sum`.

`system.network.bandwidth.limit` is "The baseline network bandwidth for the node's instance type", in
bytes a second: the baseline the "Supported node types" page gives the group's node type for Valkey,
in Gbps of 10^9 bits. A `cache.r7g.large` node reports 117125000. A node type that page does not list
for Valkey reports none.

## Snapshots

`CreateSnapshot` saves the backend's dataset (`SAVE`) and keeps the RDB file with the snapshot
record, so the snapshot is `available` when the call returns; a `SAVE` the server refuses, as
it does while another save runs, fails the call with `InvalidReplicationGroupState`. `CreateReplicationGroup` with
`SnapshotName` starts a new cluster-mode-disabled group and loads that file into its backend
before the group is listed or its endpoint accepts connections; a group the file could not be
loaded into is rolled back like any failed create. A snapshot whose file is missing is refused
with `InvalidSnapshotState` before any group is created. A group cannot be deleted or modified
while its snapshot is being taken, and a `CacheClusterId` given with a `ReplicationGroupId`
must be one of that group's members. `CreateSnapshot` keeps its `Tags`, which
`ListTagsForResource`, `AddTagsToResource` and `RemoveTagsFromResource` read and change through the
snapshot's ARN. `DescribeSnapshots` returns snapshots in name order, `MaxRecords` (20 to 50, default
50) at a time, with a `Marker` for the next page.

`SnapshotArns` seeds a cluster-mode-disabled group or a standalone cluster with one RDB file of S3. With IAM
enforcement on, the file is read as ElastiCache reads it, as `<region>.elasticache-snapshot.amazonaws.com` for the
cache's Region: the bucket's policy has to allow that principal `s3:GetObject`, `s3:ListBucket` and `s3:GetBucketAcl`,
and the policy of the KMS key of an SSE-KMS file `kms:Decrypt`, as
[Tutorial: Seeding a new node-based cluster with an externally created backup](https://docs.aws.amazon.com/AmazonElastiCache/latest/dg/backups-seeding-redis.html)
gives the grants. A file it may not read fails the create with `InvalidSnapshotState` before anything is created. With
enforcement off, which is the default, any file is read.

Snapshots outlive the cache they were taken from, as on AWS. They are taken of cluster-mode-disabled
replication groups and of standalone Redis and Valkey cache clusters. A cluster-mode-enabled group and
a cache without a running backend are refused, as is seeding a cluster-mode-enabled group. A Memcached
cluster is refused with `SnapshotFeatureNotSupportedFault`, as on AWS. Automatic snapshots and
`CopySnapshot` are not modeled.

`DeleteReplicationGroup` and `DeleteCacheCluster` with `FinalSnapshotIdentifier` take that snapshot before they delete
anything. One that cannot be taken fails the delete, and the cache stays as it was; a delete that fails later keeps the
snapshot, and sending it again finishes it. `RetainPrimaryCluster=true` is refused, since Floci cannot make a cache cluster
of the primary and would delete its data. A CloudFormation stack that deletes a
cache under [`DeletionPolicy: Snapshot`](cloudformation.md#deletion-policies), or replaces one under
`UpdateReplacePolicy: Snapshot`, takes a manual one first.

[`AWS::ElastiCache::Snapshot`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-elasticache-snapshot.html)
takes one in a CloudFormation stack, with the same limits. `Ref` returns its ARN, only `Tags` update in place, and it
is deleted with the stack. `KmsKeyId` is checked as [KMS keys](#kms-keys) says and otherwise ignored: Floci doesn't
encrypt snapshots.

A group created from a snapshot starts with the snapshot file already in its backend's data
directory (the image's working directory, where a server started without `--dir` keeps its data),
so the server loads it at startup. No backend runs with `--enable-debug-command`, which a Redis
before 7.0 refuses to start with, and `DEBUG` is never used. The file is placed under the name set
by `floci.services.elasticache.shell-less-backend-dbfilename`
(`FLOCI_SERVICES_ELASTICACHE_SHELL_LESS_BACKEND_DBFILENAME`, default `dump.rdb`, the name Redis and
Valkey load), and Floci checks the server's `dir`, and its `dbfilename` when it reports one, once
it is up. If the file cannot be placed, or the server cannot start with it, the new group's
container is removed and the create fails with `InvalidSnapshotState`; the group the snapshot came
from and the snapshot are not touched.

## Engine version and backend image

`EngineVersion` is control-plane metadata. For Redis/Valkey replication groups and
standalone cache clusters, Floci starts the image configured by
`floci.services.elasticache.default-image` (`FLOCI_SERVICES_ELASTICACHE_DEFAULT_IMAGE`),
whose default is `valkey/valkey:8`. The requested version does not select the image.
For example, a request with `Engine=valkey` and `EngineVersion=7.2` can describe itself
as 7.2 while `HELLO 2` or `INFO server` reports the Valkey 8 version in that image.
Redis compatibility version fields can differ from the native Valkey version.

To test with Valkey 7.2, configure the backend image before creating the cache:

```bash
FLOCI_SERVICES_ELASTICACHE_DEFAULT_IMAGE=valkey/valkey:7.2
```

This setting applies to every Redis/Valkey cache in that Floci process, including
cluster-mode nodes. Restoring persisted runtimes after a Floci restart uses the
current image setting too. Use separate Floci instances when tests require different
backend versions, and select a patch tag or digest when an exact build is required.
Changing `EngineVersion` alone does not upgrade or downgrade a running backend.
Check `INFO server` (including `valkey_version` for Valkey) to verify the running build;
describe responses report the stored request metadata.

Memcached uses the separate `floci.services.elasticache.default-memcached-image`
(`FLOCI_SERVICES_ELASTICACHE_DEFAULT_MEMCACHED_IMAGE`) setting, default `memcached:1.6`.

### Images with no shell or CLI

By default Floci starts the backend through the image's `VALKEY_EXTRA_FLAGS` hook and takes
snapshots with the `valkey-cli` or `redis-cli` inside the container, which only images built like
`valkey/valkey` provide. An image that has no shell and no CLI, such as a distroless
Redis-compatible image, needs the other path, which is selected by
`floci.services.elasticache.shell-less-backend` (`FLOCI_SERVICES_ELASTICACHE_SHELL_LESS_BACKEND`).
It is `false` by default and is never inferred from the image name, so which path runs is always the
one you configured. MemoryDB is not affected by it.

With `shell-less-backend` set to `true`:

- The server flags are passed as container arguments (`--port 6379 --protected-mode no
  --loglevel verbose`, plus the cluster-mode flags for a cluster-mode group) instead of the
  `VALKEY_EXTRA_FLAGS` environment variable. The image's own default arguments are replaced by
  these, and the image must accept them.
- `CreateSnapshot` runs `SAVE`, reads `CONFIG GET dir` and `CONFIG GET dbfilename` over the RESP
  connection to the backend, and copies the file out of the container through the Docker archive
  API. No command is executed inside the container.
- `CreateReplicationGroup` with `SnapshotName` places the snapshot file before the server starts,
  as on the default path.
- `floci.services.elasticache.shell-less-backend-dbfilename`
  (`FLOCI_SERVICES_ELASTICACHE_SHELL_LESS_BACKEND_DBFILENAME`, default `dump.rdb`) names the file
  the server loads from its data directory at startup. A restore places the snapshot under this
  name on either path, and a snapshot falls back to it when the server does not report
  `dbfilename`. Set it to the name your image's server uses.

An image used this way has to:

- accept the server flags above as arguments, including the cluster-mode flags
  (`--cluster-enabled`, `--cluster-announce-*`) for a cluster-mode group;
- answer `SAVE`, `CONFIG GET dir` and `CONFIG GET dbfilename`, write its snapshot to a file in its
  data directory and load a file of that name from there at startup (Floci checks `dir`, and
  `dbfilename` when the server reports one, after a restore);
- support ACL users with access strings (`ACL SETUSER`, `AUTH`), because the proxy enforces user
  groups through the backend's ACL and passes the backend's `-NOPERM` replies on to the client.
  An image without ACL support works only for groups with no user group.

The backend's port is published the way it is for the default image, so the container is reached
only through the proxy in the usual setup. A snapshot of a group that has user groups, taken once
a user has connected, is refused because Floci's own connection to the backend is not
authenticated; the default path has the same limit.

For example, with the KiviDB image, whose server keeps its snapshot as `dump.kdb`:

```bash
FLOCI_SERVICES_ELASTICACHE_DEFAULT_IMAGE=ghcr.io/kividbio/kividb:v1.2.2
FLOCI_SERVICES_ELASTICACHE_SHELL_LESS_BACKEND=true
FLOCI_SERVICES_ELASTICACHE_SHELL_LESS_BACKEND_DBFILENAME=dump.kdb
```

A snapshot is a file in the server's own format, so it restores into a backend of the same kind:
do not restore a snapshot taken from one engine into another.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_ELASTICACHE_ENABLED` | `true` | Enable or disable the service |
| `FLOCI_SERVICES_ELASTICACHE_PROXY_BASE_PORT` | `6379` | First host port in the ElastiCache proxy range |
| `FLOCI_SERVICES_ELASTICACHE_PROXY_MAX_PORT` | `6399` | Last host port in the ElastiCache proxy range |
| `FLOCI_SERVICES_ELASTICACHE_DEFAULT_IMAGE` | `valkey/valkey:8@sha256:77155c89fcd7fd7a2c129f308630ca0807dc152b913897c7b03e5cfc29197dc0` | Docker image for Redis/Valkey containers |
| `FLOCI_SERVICES_ELASTICACHE_SHELL_LESS_BACKEND` | `false` | Start and snapshot the backend for an image with no shell or CLI: [see above](#images-with-no-shell-or-cli) |
| `FLOCI_SERVICES_ELASTICACHE_SHELL_LESS_BACKEND_DBFILENAME` | `dump.rdb` | Snapshot file name the server loads at startup; a restore places the snapshot under it on either path |
| `FLOCI_SERVICES_ELASTICACHE_OTEL_METRICS_ENABLED` | `false` | Emit Valkey replication groups' OpenTelemetry metrics to CloudWatch: [see above](#opentelemetry-metrics) |

### Docker networks

A Valkey or Redis backend runs with protected mode off and answers every connection that reaches it, since
clients reach it only through Floci's auth proxy. It joins `floci-aws-backend-elasticache`, a network only these
backends and Floci are on, never the network Lambda functions, ECS tasks or EC2 instances share; see
[Backend networks](../configuration/docker.md#backend-networks). Clients connect to the proxy's endpoint, which
`DescribeReplicationGroups` reports. A Memcached cluster, which clients reach directly, stays on Floci's network.
`FLOCI_SERVICES_ELASTICACHE_DOCKER_NETWORK` places both on a network of your choice instead.

### Docker Compose

ElastiCache requires the Docker socket and port range exposure. For private registry authentication and other Docker settings see [Docker Configuration](../configuration/docker.md).

```yaml
services:
  floci:
    image: floci/floci:latest
    ports:
      - "4566:4566"
      - "6379-6399:6379-6399"   # ElastiCache proxy ports
    volumes:
      - /var/run/docker.sock:/var/run/docker.sock
    environment:
      FLOCI_DOCKER_NETWORK: my-project_default
```

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

# Create a replication group (starts a Valkey container)
aws elasticache create-replication-group \
  --replication-group-id my-cache \
  --replication-group-description "Dev cache" \
  --endpoint-url $AWS_ENDPOINT_URL

# Get the connection port
PORT=$(aws elasticache describe-replication-groups \
  --replication-group-id my-cache \
  --query 'ReplicationGroups[0].NodeGroups[0].PrimaryEndpoint.Port' \
  --output text \
  --endpoint-url $AWS_ENDPOINT_URL)

# Connect with redis-cli
redis-cli -h localhost -p $PORT ping

# Use from your application
redis-cli -h localhost -p $PORT set mykey "hello"
redis-cli -h localhost -p $PORT get mykey

# Delete the cluster
aws elasticache delete-replication-group \
  --replication-group-id my-cache \
  --endpoint-url $AWS_ENDPOINT_URL
```

## IAM Authentication

Floci supports ElastiCache IAM auth token validation. Create a user with access strings and validate tokens the same way real ElastiCache RBAC works.

A token signs in only when it is signed as the ElastiCache guide says: "The signature uses the service
name `elasticache`, the AWS Region of the cache, and an expiration of 900 seconds or less". The date in
its credential has to be that of its `X-Amz-Date`. `ValidateIamAuthToken` takes a token for the Region
the request is sent to.

```bash
# Create an ElastiCache user
aws elasticache create-user \
  --user-id alice \
  --user-name alice \
  --engine redis \
  --access-string "on ~* +@all" \
  --no-no-password-required \
  --endpoint-url $AWS_ENDPOINT_URL
```

### IAM connection lifetime and transactions

As on AWS, a connection signed in with an IAM token is closed 12 hours after it signed in. Sending
`AUTH` or `HELLO` with a new token gives it another 12 hours, and signing in again as a user
without IAM ends the limit.

IAM re-authentication is not supported inside `MULTI`/`EXEC`. An `AUTH` or `HELLO` for an IAM user
inside a transaction is refused with `ERR Command not allowed inside a transaction`, and `EXEC` then
aborts the transaction with `EXECABORT`. AWS does not document its reply, so this one is Floci's
reading. An image older than Valkey 8 refuses it with `ERR MULTI calls can not be nested` instead,
and runs the rest of the transaction. Another user's `AUTH` inside a transaction is queued and runs
with `EXEC`, as in Valkey. It leaves the 12 hours as they were, since Floci cannot see whether
`EXEC` runs it. Lua scripts cannot send `AUTH` or `HELLO` at all: the engine refuses both from a
script.

### Transit encryption mode metadata

An explicit `TransitEncryptionMode` (`preferred` or `required`) on a replication group is
persisted and returned by create, modify and describe responses, including the member entries
in `DescribeCacheClusters`. An unrelated modification preserves it. Legacy records and
requests that omit the mode do not acquire an invented value.
