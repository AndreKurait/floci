# DocumentDB

**Protocol:** Query (XML) for the management API
**Management Endpoint:** `POST http://localhost:4566/` with `Action=` param
**Data Endpoint:** the `Endpoint` and `Port` returned by `DescribeDBClusters` (MongoDB wire protocol)

Floci emulates Amazon DocumentDB by managing real [MongoDB](https://www.mongodb.com/) Docker containers behind an RDS-shaped control plane. As on AWS, the list form of `DescribeDBClusters` / `DescribeDBInstances` — on the `docdb` endpoint and the `rds` endpoint alike — returns DocumentDB, Neptune and RDS records together; the `engine` filter (`docdb`, `neptune`, `aurora-postgresql`, ...) narrows it. DocumentDB is MongoDB-compatible, so the cluster endpoint returned by `DescribeDBClusters` speaks the MongoDB wire protocol and works with any standard MongoDB driver.

> **Always read the host and port from `DescribeDBClusters`** rather than assuming a fixed port. MongoDB listens on `27017` *inside* the container, but the port you connect to depends on how Floci runs:
>
> - **Real mode, Floci on the host** (default): the container's `27017` is published on a **dynamically assigned host port**. `DescribeDBClusters.Port` returns that mapped port.
> - **Real mode, Floci itself in a container** (shared Docker network): the endpoint is the container host on `27017`.
> - **Mock mode** (`FLOCI_SERVICES_DOCDB_MOCK=true`): no container is started; the cluster reports `localhost:27017`.

The management API shares the RDS Query endpoint (`POST /` with an `Action=` parameter). Requests are routed to DocumentDB when `Engine=docdb` is supplied, or when the referenced cluster/instance is a known DocumentDB resource. `CreateDBCluster` and `CreateDBInstance` need an `Engine`, which has to be `docdb`.

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `CreateDBCluster` | Create a DocumentDB cluster and start a MongoDB container |
| `DescribeDBClusters` | List clusters and their connection details |
| `DescribeDBClusterSnapshots` | List manual cluster snapshots matching every one of `DBClusterSnapshotIdentifier` (an identifier or an ARN), `DBClusterIdentifier` (or the `db-cluster-id` filter) and `SnapshotType`. The list form, without an identifier, answers for the whole RDS family on the RDS and DocumentDB endpoints alike |
| `CreateDBClusterSnapshot` | Take a manual snapshot: a `mongodump` archive of the cluster's MongoDB container, `available` as soon as the call returns. The identifier is refused when an RDS or DocumentDB cluster snapshot already holds it |
| `DeleteDBClusterSnapshot` | Delete a manual snapshot, named by identifier or ARN, and its archive |
| `RestoreDBClusterFromSnapshot` | Create a new cluster holding the snapshot's data and master user, from a snapshot named by identifier or ARN. As on AWS it has no instances; add them with `CreateDBInstance`. It is encrypted when the snapshot is, with the snapshot's key, or under `KmsKeyId` when the request names one, which encrypts an unencrypted snapshot's restore as the restore guide allows. A snapshot whose archive is missing is refused with `InvalidDBClusterSnapshotStateFault` |
| `RestoreDBClusterToPointInTime` | Create a new cluster holding the source cluster's data as it is now, its latest restorable time, read as `CreateDBClusterSnapshot` reads it. Needs `UseLatestRestorableTime=true`; a `RestoreToTime` is refused. Encryption follows the source; a `KmsKeyId` for an unencrypted source is refused |
| `DescribeGlobalClusters` | List global clusters — always empty, as none are modeled |
| `DeleteDBCluster` | Stop and remove a cluster (must have no instances), after a final snapshot named `FinalDBSnapshotIdentifier` unless `SkipFinalSnapshot` is `true`; one of the two is required, [as for RDS](rds.md#final-snapshots) |
| `ModifyDBCluster` | Update engine version or IAM auth setting, or rename the cluster |
| `CreateDBInstance` | Add an instance to a cluster |
| `DescribeDBInstances` | List instances |
| `DeleteDBInstance` | Remove an instance from a cluster |
| `ModifyDBInstance` | Update instance class or IAM auth setting, or rename the instance |
| `ListTagsForResource` | List a cluster's or instance's tags |
| `AddTagsToResource` | Add or overwrite tags on a cluster or instance |
| `RemoveTagsFromResource` | Remove tags by key from a cluster or instance |
<!-- floci:actions:end -->

Identifiers are stored in lower case, as DocumentDB stores them
["as a lowercase string"](https://docs.aws.amazon.com/documentdb/latest/APIReference/API_CreateDBCluster.html), and
a call finds the resource whatever letters it gives. One saved by an older build under an identifier with
capitals keeps it, in its ARN too, and is found, changed and deleted by exactly it; the identifier in lower case
is another resource.

`CreateDBCluster` stores `DBSubnetGroupName`, `DBClusterParameterGroupName`, `VpcSecurityGroupIds`,
`StorageEncrypted`, `KmsKeyId` (resolved to the key ARN), `BackupRetentionPeriod`, both windows,
`Port`, `DeletionProtection`, `CopyTagsToSnapshot` and `Tags`, and `DescribeDBClusters` returns them;
`ModifyDBCluster` changes the ones AWS lets change. A snapshot of a cluster with `CopyTagsToSnapshot` takes
the cluster's tags, the tags the snapshot request names added to them. References are checked as on AWS (the subnet group and cluster
parameter group are the RDS records, security groups are EC2's, the key must exist, be enabled and be a
[symmetric encryption key](https://docs.aws.amazon.com/documentdb/latest/developerguide/encryption-at-rest.html)),
and so are the windows (30-minute minimum, no overlap). Omitted values take the AWS defaults —
`default`, `default.docdb<family>`, the VPC's default security group, one day of backups — with
deterministic windows `04:00-06:00` / `mon:00:00-mon:03:00` where AWS picks random ones.
While a cluster has a security group, EC2's `DeleteSecurityGroup` answers `DependencyViolation` for it.
`AvailabilityZones` is reported as a live account reports it: the region's three zones (`<region>a`,
`b`, `c`, as EC2 `DescribeAvailabilityZones` lists them) for every cluster, snapshot and restore,
whichever zones the request names and whatever its subnet group holds. The zones a create or restore
names are only checked: one outside the region or the subnet group is refused with
`InvalidVPCNetworkStateFault`, naming the zones that are not available.
`CreateDBInstance` keeps the `AvailabilityZone` it names, which has to be one of the cluster's zones
(else `InvalidParameterCombination`) and have a subnet in the cluster's subnet group (else
`InvalidVPCNetworkStateFault`); an instance that names none is placed in the subnet group's first zone.
`CreateDBInstance` keeps `AutoMinorVersionUpgrade`, `PreferredMaintenanceWindow`,
`CopyTagsToSnapshot`, `PromotionTier` and `Tags`. `EngineVersion` must be one a live account lists
(`3.6.0`, `4.0.0`, `5.0.0`, `5.0.1`, `8.0.0`, `8.0.1`, or the `major.minor` form of one); any other
is refused with `Cannot find version X for docdb`, on create and on modify.

With IAM enforcement on, a create or a restore under a customer managed key, the one it names or its source's, needs
`kms:DescribeKey` and `kms:CreateGrant` on that key, as a DB cluster of RDS does: see
[Customer managed keys](rds.md#kms-keys). DocumentDB's guide doesn't name the permissions. Its requests are operations
of `rds`, as it [shares the technology of RDS](https://docs.aws.amazon.com/documentdb/latest/developerguide/UsingWithRDS.IAM.AccessControl.IdentityBased.html)
for them.

These settings are kept and reported, and change nothing about the MongoDB container:

- `NetworkType` of a cluster, `IPV4` without one. `DUAL` needs an IPv6 CIDR block on every subnet of the subnet
  group, as the group ["can support only the IPv4 protocol or the IPv4 and the IPv6
  protocols"](https://docs.aws.amazon.com/documentdb/latest/developerguide/API_CreateDBCluster.html); else the
  request fails with `NetworkTypeNotSupported`.
- `StorageType` of a cluster, `standard` or `iopt1`. As on AWS a cluster reports it only when it is `iopt1`. A change
  back to `iopt1` need not wait the 30 days it does on AWS.
- `ServerlessV2ScalingConfiguration` of a cluster: from [0.5 to 256
  DCUs](https://docs.aws.amazon.com/documentdb/latest/developerguide/docdb-serverless-managing.html) in half steps, the
  minimum not above the maximum. A cluster with one reports `ServerlessV2PlatformVersion` `4`. Floci does not ask for
  one before it makes a `db.serverless` instance.
- `CACertificateIdentifier` of an instance, one of those `DescribeCertificates` lists, else `CertificateNotFound`. A
  new instance without one takes the account's default. A change counts at once and restarts nothing, whatever
  `CertificateRotationRestart` says.
- `EnablePerformanceInsights` of an instance, with `PerformanceInsightsKMSKeyId` or, without one, the account's
  `aws/rds` key. Floci collects no counters.

MongoDB archives restore collection data and indexes before users and roles, preserving both
custom indexes and the snapshot's authentication data.

If Docker is unreachable and target provisioning produces no MongoDB backend, restoring a data
archive returns `InvalidRestoreFault` and attempts to remove the newly created target, even when
deletion protection was requested. The source cluster and stored snapshot remain unchanged.
Mock mode snapshots and restores contain metadata only.

RDS, DocumentDB and Neptune share these identifiers, as they share the ARNs made of them: a cluster's "must be
unique for all clusters (across Amazon RDS, Amazon Neptune, and Amazon DocumentDB) per AWS account, per Region"
([Creating an Amazon DocumentDB cluster](https://docs.aws.amazon.com/documentdb/latest/developerguide/db-cluster-create.html)),
and an instance's for all instances. Creating or restoring a cluster or an instance, a read replica included, under
one that any of the three holds is refused with `DBClusterAlreadyExistsFault` or `DBInstanceAlreadyExists`, by the
API and in a stack.

`NewDBClusterIdentifier` ([Modifying an Amazon DocumentDB cluster](https://docs.aws.amazon.com/documentdb/latest/developerguide/db-cluster-modify.html))
and `NewDBInstanceIdentifier` rename a cluster and an instance as [on RDS](rds.md#renaming). The MongoDB container
keeps running, also when an instance is renamed.

## CloudFormation

A stack makes `AWS::DocDB::DBCluster`, `DBInstance`, `DBSubnetGroup` and `DBClusterParameterGroup`; `Ref` is
the identifier or name, in lower case. A cluster with `SnapshotIdentifier` is restored from that snapshot, and
one with `SourceDBClusterIdentifier` needs `UseLatestRestorableTime`.

- An update leaves a setting that the template drops, and a failed update puts the old settings and tags back.
- `ServerlessV2PlatformVersion` is an attribute of a cluster with a `ServerlessV2ScalingConfiguration` alone.
- A changed `MasterUserPassword` is not applied to the cluster; Floci logs a warning.
- `ManageMasterUserPassword` gives the cluster a random password, which is kept nowhere: Floci makes no
  Secrets Manager secret for it.

## Configuration

| Variable | Default | Description |
|----------|---------|-------------|
| `FLOCI_SERVICES_DOCDB_ENABLED` | `true` | Enable or disable DocumentDB |
| `FLOCI_SERVICES_DOCDB_MOCK` | `false` | Mock mode: skip the container and return a placeholder endpoint |
| `FLOCI_SERVICES_DOCDB_DEFAULT_IMAGE` | `mongo:7.0@sha256:2e7d41a1f44c2298ee549ab9be485f1e09fc80864b39d55b2a738d7bd8651208` | MongoDB Docker image |
| `FLOCI_SERVICES_DOCDB_DOCKER_NETWORK` | _(host default)_ | Docker network for container connectivity |

Mock mode is useful for control-plane tests that do not need a live database; the cluster reports `localhost:27017` and no container is started.

### Cluster data

With `FLOCI_STORAGE_MODE` set to `persistent`, `hybrid` or `wal`, each cluster keeps its MongoDB
data in a Docker volume of its own, `floci-aws-docdb-<volume-id>` (`floci-aws-<namespace>-docdb-<volume-id>`
when `FLOCI_DOCKER_RESOURCE_NAMESPACE` is set), so the data outlives the cluster's container. When
`FLOCI_STORAGE_HOST_PERSISTENT_PATH` is an absolute path, the data goes in
`<host-path>/[<namespace>/]docdb/<volume-id>` on the Docker host instead. Deleting the cluster keeps
its volume, for you to remove with `docker volume rm`, unless
`FLOCI_STORAGE_PRUNE_VOLUMES_ON_DELETE=true`; a directory under the host path is always kept. A
create or restore that fails leaves no volume behind. A cluster created again under a deleted one's
identifier starts on a new, empty volume. In `memory`
mode a cluster's data lasts only as long as its container.

Snapshots taken with a MongoDB backend preserve documents, collection indexes, users and roles.
Floci restores collection data and indexes before replacing the target's users and roles. If the
new cluster has no backend to receive the archive, the restore returns `InvalidRestoreFault`.
Floci discards the failed target even if the request enabled deletion protection. You can retry
from the same snapshot. Snapshots taken in mock mode contain only metadata.

### Restarts

With a persistent storage mode, Floci's shutdown removes each cluster's MongoDB container and keeps
its volume, and the next start brings the container back. While it starts again in the background,
the cluster reports `maintenance` and its instances `starting`. The new container runs on the
cluster's volume with the cluster's master password, so the data is there and snapshots keep
working. The cluster and its instances then report the new container's port and `available`. With
no Docker daemon reachable they come back `available` with no container, as a cluster created then
does. A cluster whose container does not start is left with none and its instances `failed`, and is
tried again at the next start. A `DeleteDBCluster` during the restore leaves the cluster `deleting`
until its container has started, and removes it then. `CreateDBInstance` is refused with
`InvalidDBClusterStateFault` for a cluster that is not `available`, as for RDS.

A cluster created by a Floci that did not keep its master password reads it from the container it
left, if one is still there. With none left there is no password to start a container with, so the
cluster comes back without one, its instances `failed`: delete it and create it again. A cluster
whose data was not kept in a volume gets a new, empty one.

### State reset

`POST /_floci/state/reset` removes the containers of every account's clusters, and their volumes as
a delete does, before the clusters go. While it runs, requests that change a cluster, an instance, a
snapshot or tags answer `ServiceUnavailable` (503). It waits up to 15 seconds for those under way,
and for clusters coming back after a restart, and answers 503 when they take longer. When a
container or volume cannot be removed the reset fails, keeps that cluster and the rest of the state,
and can be sent again. The container and volume of an earlier run of Floci are left behind, with a
warning in the log, when no Docker daemon answers. Closing an account with Organizations removes its
clusters' containers and volumes the same way.

### Docker Compose

DocumentDB needs the Docker socket so it can launch MongoDB containers. Each cluster's container is published on a dynamically assigned host port, returned by `DescribeDBClusters`.

Container names include the account ID, region, and cluster identifier, so identically named
clusters in different accounts or regions use independent MongoDB containers. With no Docker
resource namespace configured, the name is `floci-aws-docdb-<account>-<region>-<cluster>`.

```yaml
services:
  floci:
    image: floci/floci:latest
    ports:
      - "4566:4566"
    volumes:
      - /var/run/docker.sock:/var/run/docker.sock
    environment:
      FLOCI_SERVICES_DOCDB_DOCKER_NETWORK: my-project_default
```

For private registry authentication and other Docker settings see [Docker Configuration](../configuration/docker.md).

## Examples

### Management API (AWS CLI)

```bash
export AWS_ENDPOINT_URL=http://localhost:4566
export AWS_DEFAULT_REGION=us-east-1
export AWS_ACCESS_KEY_ID=test
export AWS_SECRET_ACCESS_KEY=test

# Create a DocumentDB cluster (starts a MongoDB container)
aws docdb create-db-cluster \
  --db-cluster-identifier my-docdb \
  --engine docdb \
  --master-username admin \
  --master-user-password secret99

# Get the cluster endpoint and port
aws docdb describe-db-clusters \
  --db-cluster-identifier my-docdb \
  --query 'DBClusters[0].{Endpoint:Endpoint,Port:Port}'

# Add an instance to the cluster
aws docdb create-db-instance \
  --db-instance-identifier my-docdb-instance \
  --db-cluster-identifier my-docdb \
  --db-instance-class db.r5.large \
  --engine docdb

# Delete instance and cluster
aws docdb delete-db-instance \
  --db-instance-identifier my-docdb-instance
aws docdb delete-db-cluster \
  --db-cluster-identifier my-docdb \
  --skip-final-snapshot
```

### Data plane (Python + pymongo)

```python
from pymongo import MongoClient

# Read the host and port from DescribeDBClusters — the port is dynamic
# in real mode and is NOT guaranteed to be 27017.
host, port = "localhost", 32768  # e.g. DBClusters[0].Endpoint / .Port
client = MongoClient(f"mongodb://admin:secret99@{host}:{port}/")

db = client["app"]
db["people"].insert_one({"name": "Alice"})

for doc in db["people"].find():
    print(doc)

client.close()
```

### Management API (Python / boto3)

```python
import boto3

docdb = boto3.client(
    "docdb",
    endpoint_url="http://localhost:4566",
    region_name="us-east-1",
)

cluster = docdb.create_db_cluster(
    DBClusterIdentifier="my-docdb",
    Engine="docdb",
    MasterUsername="admin",
    MasterUserPassword="secret99",
)
print(cluster["DBCluster"]["Endpoint"])
```

## Out of Scope

- IAM database authentication for MongoDB connections (the flag is stored and echoed back, but connections are not SigV4-proxied).
- TLS / `--tls` enforced connections.
- Automated snapshots, `CopyDBClusterSnapshot`, and restoring to a time other than the latest restorable time.
- Global clusters, replicas, and read-scaling beyond a single MongoDB container per cluster.
- Effects of parameter groups, subnet groups and maintenance windows: a cluster's references are checked, stored and
  returned, but change nothing in the MongoDB container. The groups themselves are created through [RDS](rds.md).
