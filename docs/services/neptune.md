# Neptune

**Protocol:** Query (XML) for management API + Gremlin / HTTP / Bolt for data plane
**Management Endpoint:** `POST http://localhost:4566/`
**Data Endpoint:** `localhost:<proxy-port>` (TCP / WebSocket / Bolt)

Floci manages real graph-database Docker containers and proxies connections to them, providing an API-compatible Neptune emulation for local development and testing.

As on AWS, the list form of `DescribeDBClusters` / `DescribeDBInstances` on the `rds`, `docdb` and `neptune` endpoints returns Neptune records together with RDS and DocumentDB ones; the `engine` filter (`neptune`) narrows it.

## Backend engine (`db-type`)

Neptune supports multiple query languages. Floci backs each one with a different container and proxies the matching wire protocol, selected globally via `FLOCI_SERVICES_NEPTUNE_DB_TYPE` (mirroring LocalStack's `NEPTUNE_DB_TYPE`):

| `db-type` | Backend image | Query language | Wire protocol |
|-----------|---------------|----------------|---------------|
| `gremlin` _(default)_ | [Apache TinkerPop Gremlin Server](https://tinkerpop.apache.org/) | Gremlin | WebSocket |
| `neo4j` | [Neo4j](https://neo4j.com/) | openCypher | Bolt |

The host-facing proxy port range is the same whatever the engine; only the protocol you connect with differs. For Neo4j the proxy relays Bolt as it comes; for Gremlin it reads each request first, as [Gremlin requests](#gremlin-requests) describes. Connect to a cluster's proxy port (from the `8182`–`8282` range, returned by `DescribeDBClusters`), not the backend's native port. The Neo4j backend runs with `NEO4J_AUTH=none`, matching Neptune's model of authenticating at the AWS edge (IAM) rather than at the graph protocol; connect your Bolt/openCypher driver with no auth. Cypher's `LOAD CSV` is refused, from any address and from file URLs, as Neptune's openCypher has no `LOAD CSV`: the backend fetches nothing on a client's behalf, and runs no plugin.

### Gremlin requests

A cluster's Gremlin Server authenticates no one, and would run a `gremlin-groovy` script, or a lambda in a traversal, as code in its container. So the proxy reads every Gremlin request before the server does, with TinkerPop's own serializers and grammar, and passes on only Gremlin: no client's code runs on a backend. Gremlin is served over WebSocket and over HTTP, as Neptune serves it:

- A script (an `eval` request, in a session or not) runs as `gremlin-lang`, Gremlin's own grammar, whatever language it names; Neptune runs no Groovy either. Groovy syntax, such as closures, variables assigned in the script, or Java and Groovy calls, is refused: pass values as bindings instead.
- A traversal (a `bytecode` request, as a driver's remote connection sends) goes on as it is.
- Over HTTP, a `GET` with the script in the `gremlin` query parameter, or a `POST` of a JSON body with `gremlin` and, optionally, `bindings` and `aliases`, on `/gremlin` or `/`, is checked as a script is. The server is sent a `POST` the proxy writes itself, naming `gremlin-lang`, with the client's script, bindings and aliases alone. A request whose framing could be read two ways (a body length given twice, a length and a transfer coding, a coding other than chunked, a folded header) is refused, and each connection serves one request.
- None may hold a lambda, `io()`, `call()`, `program()`, `withComputer()`, `withoutStrategies()`, or a `withStrategies()` other than the options `with()` sets; Neptune supports none of them.

Over WebSocket, a refused request gets an error reply (status 499) on its connection, saying why, and the connection stays open; a message the proxy cannot read closes the connection: one in a format other than GraphBinary 1 or GraphSON 3 (GraphSON 3 alone in a text frame), or a fragmented or compressed message, or one over 10 MiB. Over HTTP, a refused request gets a 4xx status and a JSON body whose `message` says why. Neither repeats the script.

Before the server starts, Floci adds the `gremlin-lang` script engine to the image's own `conf/gremlin-server.yaml`, and has its default WebSocket channelizer serve HTTP too (`WsAndHttpChannelizer`). A server whose image has no such file, or no `scriptEngines: {` map in it, runs no script the proxy passes on.

### IAM database authentication

A cluster created or modified with `EnableIAMDatabaseAuthentication` lets in only signed connections, as Neptune does. A change to the setting applies to the connections opened after it.

- Each Gremlin WebSocket upgrade, and each Gremlin request over HTTP (body included), must be signed with SigV4 for `neptune-db` in the cluster's Region, with a `Host` naming the cluster's endpoint and proxy port (for example `localhost:8182`), by a key of the cluster's account; the local `test` key, every account's to Floci, counts as the cluster's. Neptune data access has no resource policy, so another account reaches it only through a role of this one. The proxy never passes the credentials on to the backend.
- **Signed requests are required, by any key Floci knows.** With IAM enforcement off (`FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED=false`, the default), or with the local `test` key, which Floci lets act unchecked, that includes `test`/`test`. That is Floci's behaviour for IAM authentication everywhere, as for RDS. It does not mean "only authorized principals".
- With IAM enforcement on, the caller's policies are evaluated on `arn:aws:neptune-db:<region>:<account>:<DbClusterResourceId>/*`: the cluster resource ID (`cluster-…`), not its identifier.
  - Engine 1.2.0.0 and later authorize each query by what it might do. Every query needs `neptune-db:ReadDataViaQuery`. `addV` and `addE` add `neptune-db:WriteDataViaQuery`, and `drop` adds `neptune-db:DeleteDataViaQuery`. `property()`, `mergeV`, `mergeE`, `sideEffect`, and a step Floci does not recognise need all three. `neptune-db:QueryLanguage` is `Gremlin`.
  - Earlier engines authorize each connection by `neptune-db:connect`, which 1.2.0.0 deprecates: a `connect`-only policy admits no query on a later engine.
  - A refused query gets Gremlin status 403 (`AccessDeniedException`) on its connection, which stays open. A refused upgrade or HTTP request gets HTTP 403 with Neptune's JSON (`"code":"AccessDeniedException"`). Neither repeats the credentials.
- Over Bolt (a Neo4j cluster), the sign-in must be Neptune's signed basic token: scheme `basic`, principal `username`, realm `realm`, and as credentials the JSON of a signed `GET /opencypher` (`Authorization`, `HttpMethod`, `X-Amz-Date`, `Host`, and `X-Amz-Security-Token` for temporary credentials). `/openCypher` is taken too; an engine before 1.2.0.0 signs `/`. It is good for five minutes from its `X-Amz-Date`. `AuthTokens.none()` and any other token are refused with `Neo.ClientError.Security.Unauthorized`, and the connection closes. Nothing of the client's reaches Neo4j before the sign-in verifies, and Neo4j sees it without the token. Bolt queries are not checked one by one: a caller signs in only if it is allowed all three query actions (on an engine before 1.2.0.0, `neptune-db:connect`), so a read-only policy cannot use Bolt.
- Neptune serves only TLS; Floci's proxy listens in plain TCP. So a signed upgrade, HTTP request or Bolt sign-in can be replayed, within its signature's validity, by anyone positioned to observe the connection. `aws:SecureTransport` is `false` for such a connection, so with IAM enforcement on, a policy that requires TLS refuses here what it allows on Neptune.

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `CreateDBCluster` | Create a Neptune cluster (tags, placement, backup, protection and log-export settings included) and start a graph database container |
| `DescribeDBClusters` | List clusters and their connection details |
| `DeleteDBCluster` | Stop and remove a cluster, after a final snapshot named `FinalDBSnapshotIdentifier` unless `SkipFinalSnapshot` is `true`; one of the two is required, [as for RDS](rds.md#final-snapshots) |
| `ModifyDBCluster` | Update cluster settings, including deletion protection, backup retention, log exports and security groups, or rename the cluster |
| `CreateDBClusterSnapshot` | Capture a manual snapshot of a Gremlin cluster, including its graph data |
| `DescribeDBClusterSnapshots` | Read manual snapshot metadata by identifier, ARN or source cluster |
| `DeleteDBClusterSnapshot` | Delete a snapshot and its stored graph archive |
| `RestoreDBClusterFromSnapshot` | Restore an independent Gremlin cluster from a stored snapshot |
| `AddRoleToDBCluster` | Associate an IAM role with a cluster (listed under `AssociatedRoles`) |
| `RemoveRoleFromDBCluster` | Disassociate an IAM role from a cluster |
| `DescribeGlobalClusters` | Always an empty list; global clusters are not modelled |
| `CreateDBInstance` | Add an instance to a cluster |
| `DescribeDBInstances` | List instances |
| `DeleteDBInstance` | Remove an instance from a cluster |
| `ModifyDBInstance` | Update instance settings, or rename the instance |
| `ListTagsForResource` | List the tags on a cluster or instance by ARN |
| `AddTagsToResource` | Add or overwrite tags on a cluster or instance |
| `RemoveTagsFromResource` | Remove tags from a cluster or instance by key |
<!-- floci:actions:end -->

Clusters, instances and snapshots have ARNs in RDS's format, `arn:aws:rds:<region>:<account>:cluster:<identifier>`
for a cluster, [as on AWS](https://docs.aws.amazon.com/neptune/latest/userguide/tagging-arns.html); policies and
the calls that take an ARN name them so, letter by letter. A cluster or instance saved by a Floci that gave
`neptune` in place of `rds` has the RDS form from its next start.

Identifiers and names are stored in lower case, as Neptune stores them
["as a lowercase string"](https://docs.aws.amazon.com/neptune/latest/apiref/API_CreateDBCluster.html), and a call
finds the resource whatever letters it gives. One saved by an older build under an identifier with capitals keeps
it, in its ARN too, and is found, changed and deleted by exactly it; the identifier in lower case is another
resource. Policies are checked against the ARN of the resource found.

RDS, DocumentDB and Neptune share these identifiers, as they share the ARNs made of them: a cluster's "must be
unique for all clusters (across Amazon RDS, Amazon Neptune, and Amazon DocumentDB) per AWS account, per Region"
([Creating an Amazon DocumentDB cluster](https://docs.aws.amazon.com/documentdb/latest/developerguide/db-cluster-create.html)),
and an instance's for all instances. Creating or restoring a cluster or an instance, a read replica included, under
one that any of the three holds is refused with `DBClusterAlreadyExistsFault` or `DBInstanceAlreadyExists`, by the
API and in a stack.

`NewDBClusterIdentifier` and `NewDBInstanceIdentifier` rename a cluster and an instance as
[on RDS](rds.md#renaming). The graph database keeps running; the connections open to a renamed cluster are closed.

Three settings of a cluster are checked, kept and reported, and change nothing about the graph database:

- `NetworkType`, `IPV4` without one. `DUAL` needs an IPv6 CIDR block on every subnet of the subnet group, else the
  request fails with `NetworkTypeNotSupported`. A snapshot does not hold it: a restored cluster has the one its
  request names.
- `ServerlessV2ScalingConfiguration`: 0 to 128 NCUs in half steps, the minimum not above the maximum.
- `DBInstanceParameterGroupName` of `ModifyDBCluster` gives every instance of the cluster that parameter group. As
  AWS ["only"](https://docs.aws.amazon.com/neptune/latest/apiref/API_ModifyDBCluster.html) takes it with a major
  version upgrade, it counts when the new `EngineVersion` has another parameter group family than the old one, such as
  `neptune1.3` after `neptune1.2`, and is ignored otherwise. Floci does not ask for `AllowMajorVersionUpgrade`.

## CloudFormation

A stack makes `AWS::Neptune::DBCluster`, `DBInstance`, `DBSubnetGroup`, `DBParameterGroup` and
`DBClusterParameterGroup`; `Ref` is the identifier or name, in lower case. A cluster with `SnapshotIdentifier`
is restored from that snapshot; one with `SourceDBClusterIdentifier` is refused, as Floci does not restore
Neptune clusters to a point in time.

- An update leaves a setting that the template drops, but for `EnableCloudwatchLogsExports` and
  `AssociatedRoles`, which follow the template. A failed update puts the old settings and tags back.
- A role in `AssociatedRoles` must be one the caller may pass to `rds.amazonaws.com`. An update that changes the list
  gives and takes off roles until the cluster has those of the template, also where one was changed outside the stack,
  and checks each first: `rds:AddRoleToDBCluster` or `rds:RemoveRoleFromDBCluster`, with `iam:PassRole` on the role.

## Cluster snapshots

Manual snapshots of the default TinkerGraph backend preserve vertices, edges, identifiers, labels
and properties in a GraphSON archive. The archive and captured settings are stored together in one
atomic storage record. A restore loads that archive into a new backend before publishing the target
cluster as available. Deleting or changing the source does not change an existing snapshot.

Pause graph writes while creating a snapshot: this is a graph export, with no transaction spanning
concurrent native client writes. Snapshots are limited to 64 MiB of GraphSON. Neo4j snapshots,
automated backups, point-in-time recovery and snapshot sharing are not implemented. Listing returns
the stored manual snapshots; pagination and additional snapshot filters are not modeled.

A stack that asks for a snapshot of its cluster before deleting it (`DeletionPolicy: Snapshot` or
`UpdateReplacePolicy: Snapshot` of an `AWS::Neptune::DBCluster`) keeps a cluster on the Neo4j backend,
since none can be taken. Set the policy to `Delete` before deleting the stack, or delete the stack
again with `RetainResources` naming the cluster and then delete the cluster itself.

Snapshot identifiers and ARNs are scoped to the caller's account and region. RDS-family requests
select the store that owns the snapshot; ambiguous identifiers in legacy stores are refused.
The snapshot retains backup, placement, encryption and log settings. Restore request values can
override supported cluster settings; deletion protection defaults to false and restore tags come
from the request. A restored cluster is encrypted when its snapshot is, with the snapshot's key, or under the
[key](#kms-keys) the restore names, also from a snapshot that is not encrypted. Restoring creates no DB instances.

`FLOCI_SERVICES_NEPTUNE_MOCK=true` explicitly enables metadata-only snapshots without Docker.
Such snapshots can only be restored in mock mode. With mock mode disabled, capture requires a
working Gremlin backend, and a missing or failed restore backend produces an error and invokes
target cleanup instead of returning an empty available cluster.

With IAM enforcement enabled, Neptune snapshot calls use `rds` actions and resource ARNs, and a condition on
`aws:ResourceTag` reads the tags of the cluster, instance or snapshot.
Creation checks the named source cluster and new snapshot; read and delete check the snapshot
named by the request. Restore checks the named target cluster, source snapshot, and parameter
or subnet groups explicitly supplied by the request. An unfiltered family listing requires `*`.
This covers Neptune's snapshot requests; it does not change other RDS-family authorization paths
or model permissions on unspecified default groups.

## KMS keys {#kms-keys}

`CreateDBCluster` and `RestoreDBClusterFromSnapshot` take the key for a cluster's storage in `KmsKeyId`, as a key ID, a
key ARN, an alias or an alias ARN. The ARN of the key it names at the time is stored and returned, and stays when an
alias moves. The key has to be an enabled symmetric encryption key of the request's Region. Any other is refused with
`KMSKeyNotAccessibleFault` (400), and no cluster is made. The error's text is that of [RDS](rds.md#kms-keys), as the
Neptune API reference gives none.

With IAM enforcement on, the caller also needs what the user guide lists under
[Key permissions needed when enabling encryption](https://docs.aws.amazon.com/neptune/latest/userguide/encrypt.html#encrypt-key-permissions)
on a customer managed key, the one the request names or its snapshot's: `kms:Encrypt`, `kms:Decrypt`,
`kms:GenerateDataKey`, `kms:GenerateDataKeyWithoutPlaintext`, `kms:ReEncryptFrom`, `kms:ReEncryptTo`,
`kms:CreateGrant` and `kms:DescribeKey`. One who lacks any is answered with the same fault. A cluster of a stack needs
them of whoever the stack acts as. Each request carries `kms:ViaService` as `rds.<region>.amazonaws.com`, as the
guide's example of a key policy reads it, and the one for the grant carries `kms:GrantIsForAWSResource`. The guide
doesn't say what else they carry, so a policy that limits one of them by another key of AWS KMS, such as
`kms:EncryptionContext:<key>`, refuses the request, and Floci creates no grant on the key. The AWS managed key
`aws/rds`, Neptune's default, needs none of the permissions.

Floci does not encrypt the graph it stores, so a key disabled later does not stop a cluster. A cluster stored by an
earlier Floci version keeps its key as the request gave it.

## Terraform and the `aws_neptune_cluster` resource

`DescribeDBClusters` returns every field the Terraform AWS provider's `aws_neptune_cluster` resource reads back, with the values the request set and the AWS defaults otherwise, so a `terraform plan` straight after `terraform apply` reports no changes:

- `StorageEncrypted` defaults to `false`, as on AWS; pass `StorageEncrypted=true` (and optionally a [`KmsKeyId`](#kms-keys)) to encrypt.
- `AvailabilityZones` echoes the requested zones and otherwise contains the emulator's default zone.
- `BackupRetentionPeriod` (default 1), `PreferredBackupWindow`, `PreferredMaintenanceWindow`, `DBSubnetGroup` (default `default`), `DBClusterParameterGroup` (default `default.neptune<major>.<minor>` for the engine version), `DeletionProtection`, `CopyTagsToSnapshot`, `StorageType`, `EnabledCloudwatchLogsExports`, `VpcSecurityGroups`, `ServerlessV2ScalingConfiguration` and `AssociatedRoles` are all stored and read back.
- `DBSubnetGroupName` must name a DB subnet group that exists (`CreateDBSubnetGroup`) or `default`; otherwise the create, restore or `ModifyDBInstance` fails with `DBSubnetGroupNotFoundFault`, as on AWS.
- Deleting a cluster with `DeletionProtection` enabled fails with `InvalidParameterCombination`, as on AWS.
- Tags given on create are readable through `ListTagsForResource`, and the provider's tag updates go through `AddTagsToResource` and `RemoveTagsFromResource`.
- `DescribeGlobalClusters` answers with an empty list, which is what the provider's read needs when the cluster is not part of a global cluster.

### The `aws_neptune_cluster_instance` resource

`DescribeDBInstances` reads back the fields the provider's `aws_neptune_cluster_instance` resource manages, so an instance plan is clean after apply too:

- `AutoMinorVersionUpgrade` (default `true`), `PromotionTier` (default `1`), `PubliclyAccessible` (default `false`), `AvailabilityZone`, `DBParameterGroups` (default `default.neptune<major>.<minor>`), `DBSubnetGroup` (default `default`), `PreferredBackupWindow` and `PreferredMaintenanceWindow` are stored on create, updated by `ModifyDBInstance` and read back.
- `StorageEncrypted`, `KmsKeyId` and `StorageType` are the cluster's values.
- The first instance created in a cluster is the writer in `DBClusterMembers`; later instances are readers, and deleting the writer promotes the next member.
- Instance tags are readable through `ListTagsForResource` with the instance ARN.

An instance answers on its cluster's port. Terraform's instance `port` attribute defaults to `8182`, so set it to the cluster's port when the cluster does not use `8182`.

### Port

A requested `Port` is honoured when it is free and inside the proxy port range (`8182`-`8282` by default); otherwise the cluster gets the next free port in the range and `DescribeDBClusters` reports that port. Terraform's `port` attribute defaults to `8182`, so the first cluster is a clean match. For a second cluster set `port` explicitly (for example `port = 8183`) so the plan stays clean, because two clusters cannot share one host port.

## Configuration

| Variable | Default | Description |
|----------|---------|-------------|
| `FLOCI_SERVICES_NEPTUNE_ENABLED` | `true` | Enable or disable Neptune |
| `FLOCI_SERVICES_NEPTUNE_MOCK` | `false` | Explicit metadata-only clusters and snapshots without a graph backend |
| `FLOCI_SERVICES_NEPTUNE_PROXY_BASE_PORT` | `8182` | First host port in the Gremlin proxy range |
| `FLOCI_SERVICES_NEPTUNE_PROXY_MAX_PORT` | `8282` | Last host port in the proxy range |
| `FLOCI_SERVICES_NEPTUNE_DB_TYPE` | `gremlin` | Backend engine: `gremlin` (Gremlin/WebSocket) or `neo4j` (openCypher/Bolt) |
| `FLOCI_SERVICES_NEPTUNE_DEFAULT_IMAGE` | `tinkerpop/gremlin-server:3.7.3@sha256:675d648b4b272c32ce556da68be6d79cfa45c104dd24fd06e49a556cee44aa9c` | Image used when `db-type=gremlin` |
| `FLOCI_SERVICES_NEPTUNE_DEFAULT_NEO4J_IMAGE` | `neo4j:5-community@sha256:1d8d184679210c332c1ce719bc6b4d17dbed03ee80c419d0c10296fe6ecf3fd5` | Image used when `db-type=neo4j` |
| `FLOCI_SERVICES_NEPTUNE_DOCKER_NETWORK` | `floci-aws-backend-neptune`, made for them | Docker network for the Gremlin Server and Neo4j containers, which authenticate no one: only these and Floci are on it, never the network Lambda functions, ECS tasks or EC2 instances share; see [Backend networks](../configuration/docker.md#backend-networks). Every cluster's backend shares it, so it keeps workloads away from the backends but does not separate one cluster's backend from another's; the proxy runs no client's code on a backend, so no client can use one cluster's backend to reach another's |

### Graph data

When Neptune's records are kept, with `FLOCI_STORAGE_MODE` (or `FLOCI_STORAGE_SERVICES_NEPTUNE_MODE`)
set to `persistent`, `hybrid` or `wal`, each cluster keeps its graph in a Docker volume of its own,
`floci-aws-neptune-<volume-id>` (`floci-aws-<namespace>-neptune-<volume-id>` when
`FLOCI_DOCKER_RESOURCE_NAMESPACE` is set), so the graph outlives the cluster's container. When
`FLOCI_STORAGE_HOST_PERSISTENT_PATH` is an absolute path, the graph goes in
`<host-path>/[<namespace>/]neptune/<volume-id>` on the Docker host instead.

- **`neo4j`:** the volume is Neo4j's data directory, `/data`.
- **`gremlin`:** the volume is the image's `/opt/gremlin-server/data`, and the server's TinkerGraph
  saves the graph there, to `floci-graph.kryo`, when the server stops, and loads it from there when
  it starts. The graph is written only when the server stops, which Floci gives a container 30
  seconds to do before Docker kills it, so a container that is killed rather than stopped loses
  what changed since it started. Under the host path the server runs as
  root, since the directory there belongs to whoever created it rather than to the image's
  `gremlin` user. Floci writes the graph settings into the image's
  `/opt/gremlin-server/conf/tinkergraph-empty.properties`, so an image configured in place of the
  default needs the same layout; one laid out otherwise keeps its graph in memory, and Floci logs a
  warning.

Deleting the cluster keeps its volume, for you to remove with `docker volume rm`, unless
`FLOCI_STORAGE_PRUNE_VOLUMES_ON_DELETE=true`; a directory under the host path is always kept. A
create that fails leaves no volume behind. A cluster created again under a deleted one's identifier
starts on a new, empty volume. In `memory` mode a cluster's graph lasts only as long as its
container.

### Restarts

When Neptune's records are kept, Floci's shutdown stops each cluster's proxy and container and
keeps its volume, and the next start brings them back. Each cluster's port is held for it at once,
so a cluster created meanwhile is never handed it. While its container starts again in the
background, the cluster reports `maintenance` and its instances `starting`. The new container runs
in the engine the cluster's graph was kept in, on its volume, so the graph is there. Its proxy then
listens on the same port again, so clients reconnect to the endpoint they had, and the cluster and
its instances report `available`. With no Docker daemon reachable they come back `available` with
no container, as a cluster created then does. A cluster whose container or proxy does not start is
left with none and its instances `failed`, and is tried again at the next start. A
`DeleteDBCluster` during the restore leaves the cluster `deleting` until its container has started,
and removes it then. `CreateDBInstance` is refused with `InvalidDBClusterStateFault` for a cluster
that is not `available`.

A cluster whose stored port another cluster already holds moves to a free one. A cluster created by
a Floci that did not record its engine comes back in the configured `db-type`, and one whose graph
was not kept in a volume gets a new, empty one.

### State reset

`POST /_floci/state/reset` removes the proxies and containers of every account's clusters, and their
volumes as a delete does, before the clusters go, and frees their ports. While it runs, requests
that change a cluster, an instance, a snapshot or tags answer `ServiceUnavailable` (503). It waits
up to 15 seconds for those under way, and for clusters coming back after a restart, and answers 503
when they take longer. When a container or volume cannot be removed the reset fails, keeps that
cluster and the rest of the state, and can be sent again. The container and volume of an earlier run
of Floci are left behind, with a warning in the log, when no Docker daemon answers. Closing an
account with Organizations removes its clusters' proxies, containers and volumes the same way.

### Docker Compose

Neptune requires the Docker socket and the Gremlin proxy port range to be exposed. The first cluster claims `PROXY_BASE_PORT`; each additional cluster increments the port.

```yaml
services:
  floci:
    image: floci/floci:latest
    ports:
      - "4566:4566"
      - "8182-8282:8182-8282"   # Neptune Gremlin proxy ports
    volumes:
      - /var/run/docker.sock:/var/run/docker.sock
    environment:
      FLOCI_DOCKER_NETWORK: my-project_default
```

For private registry authentication and other Docker settings see [Docker Configuration](../configuration/docker.md).

## Examples

### Management API (AWS CLI)

```bash
export AWS_ENDPOINT_URL=http://localhost:4566
export AWS_DEFAULT_REGION=us-east-1
export AWS_ACCESS_KEY_ID=test
export AWS_SECRET_ACCESS_KEY=test

# Create a Neptune cluster
aws neptune create-db-cluster \
  --db-cluster-identifier my-neptune \
  --engine neptune

# Get cluster details and Gremlin endpoint port
aws neptune describe-db-clusters \
  --db-cluster-identifier my-neptune \
  --query 'DBClusters[0].{Endpoint:Endpoint,Port:Port}'

# Create an instance in the cluster
aws neptune create-db-instance \
  --db-instance-identifier my-neptune-instance \
  --db-cluster-identifier my-neptune \
  --db-instance-class db.r5.large \
  --engine neptune

# Delete instance and cluster
aws neptune delete-db-instance \
  --db-instance-identifier my-neptune-instance
aws neptune delete-db-cluster \
  --db-cluster-identifier my-neptune \
  --skip-final-snapshot
```

### Graph data plane (Python + gremlin-python)

```python
from gremlin_python.driver import client, serializer

# Use the port returned by DescribeDBClusters
gremlin = client.Client(
    "ws://localhost:8182/gremlin",
    "g",
    message_serializer=serializer.GraphBinarySerializersV1(),
)

# Add a vertex; scripts run as gremlin-lang, with values passed as bindings
gremlin.submit("g.addV('person').property('name', name)", {"name": "Alice"}).all().result()

# Query vertices
result = gremlin.submit("g.V().valueMap(true)").all().result()
print(result)

gremlin.close()
```

### Graph data plane — openCypher (Python + neo4j driver)

Start Floci with `FLOCI_SERVICES_NEPTUNE_DB_TYPE=neo4j`, then connect with any Bolt
driver and run openCypher:

```python
from neo4j import GraphDatabase

# Use the port returned by DescribeDBClusters; no auth (NEO4J_AUTH=none)
driver = GraphDatabase.driver("bolt://localhost:8182", auth=None)

with driver.session() as session:
    session.run("CREATE (:Person {name: 'Alice'})")
    count = session.run("MATCH (p:Person) RETURN count(p) AS c").single()["c"]
    print(count)

driver.close()
```

### Management API (Python / boto3)

```python
import boto3

neptune = boto3.client(
    "neptune",
    endpoint_url="http://localhost:4566",
    region_name="us-east-1",
)

cluster = neptune.create_db_cluster(
    DBClusterIdentifier="my-neptune",
    Engine="neptune",
)
print(cluster["DBCluster"]["Endpoint"])
```

## Out of Scope

- Neptune Analytics (vector search, graph analytics).
- Neptune Serverless auto-pause/resume.
- Snapshot and restore operations.
