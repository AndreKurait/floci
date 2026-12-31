# RDS

Set `floci.services.rds.proxy-bind-address` (`FLOCI_SERVICES_RDS_PROXY_BIND_ADDRESS`) to select a local address for database TCP listeners. Unset, the listeners are no wider than Floci's own API: every address when `QUARKUS_HTTP_HOST` is a wildcard, as in the Docker images, and otherwise `127.0.0.1`, the API's host and the `docker0` bridge address, where the containers Floci starts reach them. An address outside loopback needs `FLOCI_SECURITY_ALLOW_UNSAFE_NETWORK_EXPOSURE`. This is independent of the advertised `endpoint-host` and HTTP bind settings. An address that cannot be resolved or bound fails proxy startup.

**Protocol:** Query (XML) for management API + PostgreSQL / MySQL / SQL Server wire protocol for data plane
**Management Endpoint:** `POST http://localhost:4566/`
**Data Endpoint:** `localhost:<proxy-port>` (TCP)

`CreateDBInstance` returns `creating`. Use the SDK instance-available waiter before modifying the instance, taking a snapshot or connecting to the database. A standalone instance starts its database and proxy in the background. Its record is visible to `DescribeDBInstances` while startup runs. An instance of MySQL or MariaDB is `available` once its server accepts connections, or after 120 seconds if it is still starting then. It is `failed` if the server stops first. Modify and reboot requests during startup return `InvalidDBInstanceState`. If you delete the instance while its container or proxy is starting, it stays `deleting` until Floci can remove those resources.

A database that gets its data from another one is `creating` until it has all of it: a restored snapshot or point in
time, a read replica, a secondary cluster of a global database, the green side of a blue/green deployment. If Floci stops
before that, the database is `failed` from the next start on. It then has only a part of its data, so it can only be
deleted, with deletion protection too, and the log names what it was filled from.

An instance that a stack creates empty is `creating` until its database has started. If Floci stops before that, the
next start starts the instance again. The stack had no ID for it yet, so its rollback leaves the instance: delete it
before you create another one of that name.

If Floci stops while a new MySQL, MariaDB or PostgreSQL instance sets up its volume, the next start sets the instance up
on a new volume. The former volume may be unfinished. Floci does not remove it, also not with
`FLOCI_STORAGE_PRUNE_VOLUMES_ON_DELETE=true`: the log names it. Look into it before you remove it with
`docker volume rm`, because a client may have used it with an earlier version of Floci. An instance whose first start
fails is set up again in the same way when Floci starts next. If that fails too, the instance stays `failed` and can
only be deleted, with deletion protection too.

A state reset waits up to 15 seconds for instance startup. If startup is still running, reset returns
HTTP 503 before stopping any managed containers or clearing stored data. A create refused during
reset leaves its identifier free. Retry the create with the same name once the reset finishes or is refused.

If you keep a PostgreSQL automated backup, Floci saves it before removing the volume, even if the
delete arrives before the database starts. If Docker is unavailable after a restart, the instance
stays `deleting`. Retry the delete or restart Floci once Docker is available. An instance whose first start failed, or
was cut off by a stop of Floci, has no data yet and leaves no backup.

### Recoverable backend startup failures

If a persisted database's container or authentication relay cannot start when Floci restarts,
Floci retains the database record, data volume, and reserved endpoint port and retries when its
backend is next needed. A failed restore does not release or renumber a reserved endpoint; a retry
or the next boot uses the same port.
This recoverable emulator condition uses `available`, the same metadata-only status as a
restart without a reachable Docker daemon, not AWS's terminal `failed` state. It does not
guarantee that a database connection is ready while Docker is unavailable. Port allocation failures report `failed`. If an instance was still being created or was already failed, another startup failure leaves it `failed`.

A successful lazy retry updates legacy `failed` records to `available` only after the container
and relay are ready. Older records whose endpoint was cleared receive a new relay endpoint on
retry. A failed retry leaves their status unchanged and cleans up the attempted backend and
any newly allocated relay port.

Instance and cluster start operations, and cluster reboot, reconstruct a missing relay endpoint
through the same retry path.
Retrying a cluster directly, or resolving its ARN for a Data API request, also restores its missing
member relays without restarting a healthy cluster backend or rebinding members that already
recovered. Data API cluster-ARN resolution checks for missing members even when the cluster backend
is already running, so a member relay that fails once is retried on the next request. Stopped
members remain stopped until a control-plane start operation.
When the cluster and all active members have backends, Data API resolution skips the synchronized
recovery path, so healthy queries do not wait for unrelated container starts or image pulls.
Lazy cluster recovery tries every active member even if one relay fails; a failed member does
not prevent Data API access through a recovered cluster backend, and repeated member failures are
logged at debug level. Start and reboot report member relay errors after trying all members and
mark those members `failed` until a successful retry.

Floci manages real PostgreSQL, MySQL, MariaDB, and SQL Server Docker containers and proxies TCP connections to them, including IAM authentication support where the protocol supports it. SQL Server uses a transparent TCP relay for its native TDS protocol.

MySQL and MariaDB master-grant script uploads, and snapshot dump script and restore archive uploads,
retry transient Docker connection failures up to six attempts with exponential backoff starting
at 500 ms. Every attempt sends a fresh archive. Containers start, or snapshot restore commands
run, only after the upload succeeds. A permanent Docker error or exhausted retries follows the
existing failure path. The PostgreSQL restore SQL readiness retry policy is unchanged.

RDS Data API (`rds-data`) is documented separately because it uses REST JSON routes instead of the RDS Query protocol. See [RDS Data API](rds-data.md).

RDS endpoints return the us-east-1 hosted zone ID `Z2R2ITUGPM61AM` in all regions until regional values are captured. Floci Route 53 resolves aliases by DNS name and does not check this ID. The us-east-1 value is shown in the [AWS CLI RDS example](https://docs.aws.amazon.com/cli/v1/reference/rds/describe-db-instances.html).

## PostgreSQL load sampling

Use `--enable-performance-insights` or `--no-enable-performance-insights` with the AWS CLI's
`create-db-instance` and `modify-db-instance` for RDS PostgreSQL, or with `create-db-cluster`
and `modify-db-cluster` for Aurora PostgreSQL. Floci reads the effective enablement, retention
period and Database Insights mode from the RDS configuration on each sampling interval, including
after a restart. An Aurora cluster that explicitly controls Performance Insights applies its
settings to existing and new members. Members inherit the Database Insights mode from the
cluster. Disablement stops new samples, and stored samples expire on their existing schedule.

Enable Performance Insights on an RDS PostgreSQL instance or Aurora PostgreSQL cluster to collect
local database activity. Floci samples active client sessions from
[`pg_stat_activity`](https://www.postgresql.org/docs/16/monitoring-stats.html#MONITORING-PG-STAT-ACTIVITY)
every second by default, opening a short-lived connection per backend for each poll. Set
`FLOCI_SERVICES_RDS_POSTGRES_TELEMETRY_INTERVAL_SECONDS` to change the interval. Idle snapshots
contain zero active sessions. Very short queries may finish between samples. A session with no
reported wait may be running or runnable on the CPU. Each snapshot counts all active client
sessions and keeps details for up to 32, ordered by query start. SQL text is capped at 1,024 characters.

| Dimension | PostgreSQL source |
| --- | --- |
| SQL | Query ID when available, and normalized SQL or the current query text |
| Wait | Wait event type and name, including PostgreSQL lock waits |
| Database | Database name |
| User | Session user |
| Host | Client IP as the engine sees it, which can be the proxy address. Unix socket sessions have no client IP. |

Keep `track_activities` enabled. To get normalized SQL on PostgreSQL 14 or later, preload
[`pg_stat_statements`](https://www.postgresql.org/docs/16/pgstatstatements.html) through the backend
startup configuration, enable query ID calculation (`compute_query_id = auto` or `on`), and run `CREATE EXTENSION pg_stat_statements` in the
configured initial database, or in `postgres` when no initial database was configured. PostgreSQL
must report the active query ID and have previously recorded a matching statement to supply normalized
text. PostgreSQL can omit the ID for queries sent over the extended protocol. The fallback uses current
query text, which can contain literals and is subject to `track_activity_query_size`. Use synthetic
workloads and treat the local history as sensitive. The collector uses the master login and its `pg_monitor`
privileges to see activity across users and databases. A shared extension needs schema `USAGE` and
view `SELECT` grants for the collector. The view must be owned by the master login or a PostgreSQL
superuser because querying a view can run SQL functions with the caller's privileges.

Floci keys history by AWS account, Region, and `DbiResourceId`. Aurora members share a PostgreSQL
backend, so its load is attributed to the current writer's resource ID. Collection leaves paused
backends asleep. Each sample expires according to the retention setting in effect when it was
recorded. History also has estimated storage budgets of 64 MiB per resource, 256 MiB per account,
and 512 MiB across the emulator. The oldest samples in a scope are evicted when its budget is reached.
Use the `persistent`, `hybrid`, or `wal` RDS storage mode to retain history across a normal
emulator restart. Query retained samples through the [Performance Insights API](pi.md).

## Supported Management Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `CreateDBInstance` | Start a new database instance |
| `DescribeDBInstances` | List instances and their connection info — the list form includes DocumentDB and Neptune instances and takes an `engine` filter |
| `DeleteDBInstance` | Stop and remove an instance, after its [final snapshot](#final-snapshots) unless `SkipFinalSnapshot` is `true` |
| `ModifyDBInstance` | Update instance settings, or [rename](#renaming) the instance |
| `RebootDBInstance` | Restart a database instance |
| `StopDBInstance` | Stop a standalone instance temporarily: an optional `DBSnapshotIdentifier` first, then its container goes away while the record, endpoint and volume stay |
| `StartDBInstance` | Start a stopped instance on the volume it kept, same endpoint |
| `StopDBCluster` | Stop a cluster and its member instances |
| `StartDBCluster` | Start a stopped cluster and its members |
| `RebootDBCluster` | Restart a cluster's database and its members' proxies |
| `CreateDBInstanceReadReplica` | Create a read replica of a PostgreSQL, MySQL or MariaDB instance or Multi-AZ DB cluster, initialised from a copy of the source; see [Read replicas](#read-replicas) |
| `PromoteReadReplica` | Detach a read replica into a standalone instance and turn automated backups on |
| `SwitchoverReadReplica` | Refused with `InvalidDBInstanceState`: AWS supports switchover only for Oracle and SQL Server replicas, neither of which is emulated |
| `PromoteReadReplicaDBCluster` | Detach a read replica cluster into a standalone cluster; see [Read replica clusters](#read-replica-clusters) |
| `DescribeDBEngineVersions` | List the engine catalogue's versions with their parameter group family, default flag and upgrade targets |
| `DescribeEngineDefaultParameters` | Return a known family's default parameters (an empty list, as Floci's default groups hold none) |
| `DescribeEngineDefaultClusterParameters` | Return a known family's default cluster parameters (an empty list, as for instances) |
| `DescribeValidDBInstanceModifications` | Return the storage an instance can move to: its type and the sizes a modify stores as asked |
| `DescribeOrderableDBInstanceOptions` | List the orderable engine, version and instance class combinations from the engine catalogue; see [Engine catalogue](#engine-catalogue) |
| `DescribeEvents` | - |
| `DescribeCertificates` | List the Region's RDS certificate authorities and the one new instances get; see [Certificate authorities](#certificate-authorities) |
| `ModifyCertificates` | Set or remove the account's default certificate authority for new instances |
| `CreateEventSubscription` | Create an event notification subscription (stored, nothing is published) |
| `DescribeEventSubscriptions` | List subscriptions, or the one the request names |
| `DescribeEventCategories` | List the event categories of every source type, or of the one the request names; see [Event notification subscriptions](#event-notification-subscriptions) |
| `ModifyEventSubscription` | Update the members the request names |
| `DeleteEventSubscription` | Delete a subscription |
| `CreateDBClusterEndpoint` | Create an Aurora custom endpoint (`READER` or `ANY`) with a static or exclusion member list; see [Cluster endpoints](#cluster-endpoints) |
| `DescribeDBClusterEndpoints` | List a cluster's built-in writer and reader endpoints and its custom endpoints, with the four documented filters |
| `ModifyDBClusterEndpoint` | Change a custom endpoint's type or member list |
| `DeleteDBClusterEndpoint` | Delete a custom endpoint |
| `EnableHttpEndpoint` | Turn on an Aurora cluster's Data API endpoint by ARN; see [Data API endpoint](#data-api-endpoint) |
| `DisableHttpEndpoint` | Turn off a cluster's Data API endpoint by ARN |
| `DescribeDBLogFiles` | List an instance's log files, read from its database container; see [Log files](#log-files) |
| `DownloadDBLogFilePortion` | Read a block of a log file, from the start or the most recent lines |
| `AddRoleToDBCluster` | Associate an IAM role with a cluster, optionally for a feature; see [IAM role associations](#iam-role-associations) |
| `RemoveRoleFromDBCluster` | Remove a role from a cluster |
| `AddRoleToDBInstance` | Associate an IAM role with an instance for a feature |
| `RemoveRoleFromDBInstance` | Remove a role from an instance |
| `AddSourceIdentifierToSubscription` | Add a source id to a subscription |
| `RemoveSourceIdentifierFromSubscription` | Remove a source id from a subscription |
| `CreateDBSubnetGroup` | Create a DB subnet group; tags given here are readable through `ListTagsForResource` |
| `DescribeDBSubnetGroups` | List DB subnet groups |
| `ModifyDBSubnetGroup` | Update DB subnet group description and subnet list |
| `DeleteDBSubnetGroup` | Delete a DB subnet group |
| `CreateDBCluster` | Create an Aurora-compatible cluster, with a `ReplicationSourceIdentifier` as a [read replica](#read-replica-clusters) |
| `DescribeDBClusters` | List clusters — the list form covers the RDS family, DocumentDB and Neptune clusters included, and takes an `engine` filter |
| `DeleteDBCluster` | Delete a cluster, after its [final snapshot](#final-snapshots) unless `SkipFinalSnapshot` is `true`; refused with `InvalidParameterCombination` while deletion protection is on. `DeleteDBInstances` deletes [its instances too](#deleting-a-cluster-with-its-instances) |
| `ModifyDBCluster` | Update cluster settings, including deletion protection, [upgrade its engine](#engine-version-of-a-db-cluster) or [rename](#renaming) the cluster |
| `CreateDBParameterGroup` | Create a parameter group |
| `DescribeDBParameterGroups` | List parameter groups |
| `DeleteDBParameterGroup` | Delete a parameter group |
| `ModifyDBParameterGroup` | Update parameter group settings |
| `CopyDBParameterGroup` | Copy a parameter group (by name or its own ARN) with its family and parameter overrides into a new group |
| `ResetDBParameterGroup` | Reset named parameters, or all of them, to engine defaults |
| `DescribeDBParameters` | List parameters in a group |
| `CreateDBClusterParameterGroup` | Create an Aurora-compatible cluster parameter group |
| `DescribeDBClusterParameterGroups` | List cluster parameter groups |
| `DeleteDBClusterParameterGroup` | Delete a cluster parameter group |
| `ModifyDBClusterParameterGroup` | Update cluster parameter group settings |
| `CopyDBClusterParameterGroup` | Copy a cluster parameter group into a new group; a managed `default.*` group cannot be copied, as on AWS |
| `ResetDBClusterParameterGroup` | Reset named cluster parameters, or all of them, to engine defaults |
| `DescribeDBClusterParameters` | List parameters in a cluster group |
| `CreateOptionGroup` | Create an option group |
| `CopyOptionGroup` | Copy an option group (by name or its own ARN) with its engine, major version and options into a new group |
| `DescribeOptionGroups` | List option groups, including the implicit `default:` groups |
| `ModifyOptionGroup` | Add, update, or remove options in an option group |
| `DeleteOptionGroup` | Delete an option group |
| `CreateDBSnapshot` | Create a snapshot of a DB instance |
| `DeleteDBSnapshot` | Delete an available manual DB snapshot and its saved data |
| `CopyDBSnapshot` | Copy an available DB snapshot, optionally copying tags or overriding the option group and [KMS key](#kms-keys) |
| `ModifyDBSnapshot` | Change the engine version or option group of an available manual DB snapshot |
| `RestoreDBInstanceFromDBSnapshot` | Create a new DB instance from the snapshot of an instance, or of a Multi-AZ DB cluster (`DBClusterSnapshotIdentifier`), under the snapshot's [KMS key](#kms-keys) or one of its own; an Aurora cluster's snapshot is refused. `Engine` must be the snapshot's, or MariaDB for a MySQL 5.6 or 5.7 snapshot |
| `RestoreDBInstanceToPointInTime` | Create a new DB instance from a source instance at a time in its restorable window; see [Point in time restore](#point-in-time-restore) |
| `DescribeDBInstanceAutomatedBackups` | List the Region's instance automated backups: `active` for live instances, `retained` and `replicating` ones; see [Automated backups](#automated-backups) |
| `DeleteDBInstanceAutomatedBackup` | Delete a retained instance automated backup by `DbiResourceId` or `DBInstanceAutomatedBackupsArn` |
| `StartDBInstanceAutomatedBackupsReplication` | Replicate a source instance's automated backups from its Region to this one (metadata only) |
| `StopDBInstanceAutomatedBackupsReplication` | Stop replicating to this Region; the replica is kept as `retained` |
| `DescribeDBSnapshots` | List DB instance snapshots |
| `DescribeDBSnapshotAttributes` | Return a snapshot's `restore` attribute (accounts authorized to copy/restore it) |
| `ModifyDBSnapshotAttribute` | Add or remove accounts authorized to copy/restore a snapshot |
| `DescribeDBProxies` | List DB proxies |
| `CreateDBProxy` | Create a DB proxy |
| `ModifyDBProxy` | Update mutable DB proxy authentication, logging, timeout, TLS, role, and security-group settings |
| `DeleteDBProxy` | Delete a DB proxy and its endpoints |
| `CreateDBProxyEndpoint` | Add a read/write or read-only endpoint to a DB proxy; see the proxy note below |
| `DescribeDBProxyEndpoints` | List proxy endpoints, each proxy's default endpoint first, filtered by `DBProxyName` and `DBProxyEndpointName` |
| `ModifyDBProxyEndpoint` | Rename a proxy endpoint or replace its security groups |
| `DeleteDBProxyEndpoint` | Delete a proxy endpoint |
| `RegisterDBProxyTargets` | Register a cluster or instance as a proxy target |
| `DeregisterDBProxyTargets` | Remove a cluster or instance from a proxy target group |
| `DescribeDBProxyTargetGroups` | List a proxy's target groups |
| `ModifyDBProxyTargetGroup` | Update target-group connection-pool configuration |
| `DescribeDBProxyTargets` | List a proxy target group's registered targets |
| `DescribeDBClusterSnapshots` | List cluster snapshots, filtered by `DBClusterSnapshotIdentifier`, `DBClusterIdentifier` and `SnapshotType` |
| `CreateDBClusterSnapshot` | Take a manual snapshot of an available cluster, with its data and `Tags` |
| `DeleteDBClusterSnapshot` | Delete an available cluster snapshot and its data; the response carries `Status` `deleted` |
| `CopyDBClusterSnapshot` | Copy an available cluster snapshot (by identifier or same-region ARN) to a new manual one with its data; `CopyTags` and `Tags`, and a [KMS key](#kms-keys) of its own for an encrypted one; the copy reports `SourceDBClusterSnapshotArn` |
| `RestoreDBClusterFromSnapshot` | Create a cluster from a cluster snapshot's settings and data, or from a DB snapshot named by its ARN; `Engine` must be of the snapshot's database product |
| `RestoreDBClusterToPointInTime` | Create a cluster from a source cluster at a time in its restorable window; see [Point in time restore](#point-in-time-restore) |
| `DescribeDBClusterAutomatedBackups` | List the Region's retained cluster automated backups; see [Automated backups](#automated-backups) |
| `DeleteDBClusterAutomatedBackup` | Delete a retained cluster automated backup by `DbClusterResourceId` |
| `DescribeDBClusterSnapshotAttributes` | Return the `restore` attribute of a cluster snapshot |
| `ModifyDBClusterSnapshotAttribute` | Add or remove `restore` values (account ids or `all`) on a cluster snapshot |
| `StartExportTask` | Export a DB snapshot or DB cluster snapshot to S3 as Parquet; see [Exporting snapshots to Amazon S3](#exporting-snapshots-to-amazon-s3) |
| `DescribeExportTasks` | List export tasks, by `ExportTaskIdentifier`, `SourceArn`, `SourceType` and the `export-task-identifier`, `s3-bucket`, `source-arn` and `status` filters |
| `CancelExportTask` | Cancel a running export task; what it already wrote stays in the bucket |
| `CreateIntegration` | Create a zero-ETL integration from an Aurora PostgreSQL cluster or a PostgreSQL instance into a Redshift Serverless namespace or a provisioned cluster; see [Zero-ETL integrations with Amazon Redshift](#zero-etl-integrations-with-amazon-redshift) |
| `DescribeIntegrations` | List integrations, by `IntegrationIdentifier` (ARN, id or name) and the `integration-identifier`, `integration-name`, `source-arn`, `target-arn` and `status` filters |
| `ModifyIntegration` | Change an active integration's name, `DataFilter` or description |
| `DeleteIntegration` | Delete an integration |
| `DescribeGlobalClusters` | List the account's global clusters with their primary and secondary members; see [Global clusters](#global-clusters) |
| `CreateGlobalCluster` | Create an Aurora global database, empty or with an existing Aurora cluster as its primary |
| `ModifyGlobalCluster` | Rename a global cluster, set deletion protection, or upgrade its engine version (members follow) |
| `DeleteGlobalCluster` | Delete a global cluster once every member has been removed and deletion protection is off |
| `RemoveFromGlobalCluster` | Detach a member into a standalone cluster; the primary goes last |
| `FailoverGlobalCluster` | Promote a secondary to primary (failover with `AllowDataLoss`, or switchover) |
| `SwitchoverGlobalCluster` | Promote a secondary to primary and demote the current primary to a secondary |
| `FailoverDBCluster` | Move a DB cluster's writer role to a reader instance, the named one or the first |
| `CreateBlueGreenDeployment` | Stage a green copy of a DB instance with a new engine version, parameter group, class or storage; see [Blue/Green deployments](#bluegreen-deployments) |
| `DescribeBlueGreenDeployments` | List blue/green deployments, by identifier and the `blue-green-deployment-identifier`, `blue-green-deployment-name`, `source` and `target` filters |
| `SwitchoverBlueGreenDeployment` | Make the green instance production: it takes the blue name, ARN, endpoint and tags, and blue becomes `<name>-old1` |
| `DeleteBlueGreenDeployment` | Delete a deployment, with `DeleteTarget` also deleting the green instance before switchover |
| `AddTagsToResource` | Add tags to a DB resource, named by its ARN as RDS gives it; a bare identifier is an `InvalidParameterValue` |
| `ListTagsForResource` | List tags for a DB resource, named by its ARN |
| `RemoveTagsFromResource` | Remove tags from a DB resource |
<!-- floci:actions:end -->

DB subnet group names are stored in lower case, as on AWS: Create and Describe report the lower-case name and any case finds the group. A group persisted before this by an older build under a mixed-case name keeps working and is renamed to lower case, with its tags, the first time it is looked up, listed or tagged.

The name of a DB instance, cluster, snapshot, parameter group, cluster endpoint or global cluster is stored in lower case too, as AWS stores it ["as a lowercase string"](https://docs.aws.amazon.com/AmazonRDS/latest/APIReference/API_CreateDBInstance.html), and an action finds it whatever letters the request gives. One saved by an older build under a name with capitals keeps that name, in its ARN, its container and a stack that made it, and is found, changed and deleted by exactly it; the name in lower case is another resource. `DescribeDBInstances` and `DescribeDBClusters` find such a one in any letter case, since the parameter ["isn't case-sensitive"](https://docs.aws.amazon.com/AmazonRDS/latest/APIReference/API_DescribeDBInstances.html). IAM policies are checked against the ARN of the resource found.

`CreateDBInstance` stores `StorageEncrypted`, `KmsKeyId`, `BackupRetentionPeriod`,
`PreferredBackupWindow`, `PreferredMaintenanceWindow` and `CopyTagsToSnapshot`, and
`DescribeDBInstances` returns them; `ModifyDBInstance` changes the backup settings and
the windows. The same checks as on AWS apply (`KmsKeyId` needs `StorageEncrypted`,
windows are at least 30 minutes and may not overlap). `KmsKeyId` is accepted as a key ARN,
key id, alias ARN or alias name, resolved against the KMS store in the request's region and
returned as the key ARN; a key that does not exist or is not enabled is
`KMSKeyNotAccessibleFault`. A `CreateDBInstance` request with `StorageEncrypted` and no
`KmsKeyId` encrypts the instance with the account's AWS managed `aws/rds` key, which
`DescribeDBInstances` returns as its `KmsKeyId`, as AWS does. Only a standalone instance created through
this request gets the default: an instance in a DB cluster does not, a read replica follows its source or its own
`KmsKeyId`,
and `AWS::RDS::DBInstance` sends the `KmsKeyId` its template declares. The key is stored with the instance as its ARN, so
when RDS state is persisted but KMS state is not, a restore or copy that reuses the ARN fails with
`KMSKeyNotAccessibleFault` after a restart, as it does for a key you created. Where AWS picks a random window,
Floci uses `04:00-06:00` and `mon:00:00-mon:03:00` (or, when the window given on create overlaps the
usual default, a 30-minute window starting where the given one ends); a window given on modify is
checked against the instance's other window. Modifications apply immediately —
`PendingModifiedValues` is not modeled.

The `KmsKeyId` of a DB cluster is [looked up](#kms-keys) and returned as the key's ARN too. A snapshot has the key
of its cluster, and `RestoreDBClusterFromSnapshot` and `RestoreDBClusterToPointInTime` give the new cluster the key of
its source or that of their own `KmsKeyId`. With one, a cluster from an unencrypted snapshot is encrypted, and the point
in time of an unencrypted cluster is refused with `InvalidParameterCombination`.

`CreateDBCluster` and `ModifyDBCluster` store `VpcSecurityGroupIds` (a cluster given none gets its
VPC's default security group), `PreferredBackupWindow` and `PreferredMaintenanceWindow`. Windows are
checked like an instance's and the maintenance window is returned with lowercase day names.
`RestoreDBClusterFromSnapshot` and `RestoreDBClusterToPointInTime` take `VpcSecurityGroupIds` and
`PreferredBackupWindow` the same way, and a restored cluster given no group is put in its VPC's
default security group.
`AWS::RDS::DBCluster` applies `VpcSecurityGroupIds`, `PreferredBackupWindow` and
`PreferredMaintenanceWindow` the same way, and a cluster whose template names no groups gets its VPC's
default security group. `ModifyDBCluster` leaves the groups alone unless it names them.
A CloudFormation update that drops `VpcSecurityGroupIds` the previous template declared puts the
cluster back on its VPC's default security group, as AWS does; groups the stack never declared are left
alone. Of the other cluster settings, `BackupRetentionPeriod` goes to `1` with every change of a setting while the
template leaves it out, one set outside the stack included. An update that drops `EnableCloudwatchLogsExports` turns
off the log types the previous template named, one that drops an `EnableLocalWriteForwarding` of `true` turns that off,
and one that drops `ManageMasterUserPassword` ends the management of the password. A setting that the template leaves out otherwise keeps its stored value,
`EnableIAMDatabaseAuthentication`, `DeletionProtection` and the two windows among them. An update sends
`EnableIAMDatabaseAuthentication`, `EnableLocalWriteForwarding`, `MasterUserAuthenticationType`,
`MasterUserPassword`, the two windows, `ServerlessV2ScalingConfiguration` and `VpcSecurityGroupIds` only when the template changes them, so one changed outside the stack stays until then, also when
the update fails and rolls back. The other settings that Floci changes in an update are sent every time when the
template declares them, and go back to its value. `Port` counts for a create alone, and a changed `EngineVersion`
[upgrades the cluster](#engine-version-of-a-db-cluster).
When an update fails, the rollback puts back the cluster settings the previous template declared. Of the ones it
left out, `BackupRetentionPeriod` goes to `1`, `EnableCloudwatchLogsExports` to what the cluster had,
`EnableLocalWriteForwarding` goes off again, and `ManageMasterUserPassword` is turned off again when the previous template declares a `MasterUserPassword`.
Every other keeps the failed update's value, IAM database authentication and a master password among them.
When a value in the previous template can't be read any more, such as a deleted Systems Manager parameter's, and the
stack [has not kept it](cloudformation.md#kept-parameter-values), a setting it stands for goes back to what the cluster
had before the update.
The source for updates and rollbacks is the public handler of AWS, archived since October 2025, which
[sends nothing](https://github.com/aws-cloudformation/aws-cloudformation-resource-providers-rds/blob/5a410e843efb90076c1c4d322707bc989e5a058b/aws-rds-dbcluster/src/main/java/software/amazon/rds/dbcluster/Translator.java#L306-L420)
for most properties that a template leaves out.

`CreateDBCluster` and `ModifyDBCluster` check each id in `VpcSecurityGroupIds` against EC2 the way
they are checked for a DB instance (see [VPC security groups](#vpc-security-groups)): a group that does
not exist is `InvalidParameterValue`, one outside the cluster's VPC is `InvalidParameterCombination`.
They also store `MonitoringInterval`, `MonitoringRoleArn`, `EnablePerformanceInsights`,
`PerformanceInsightsRetentionPeriod` and `DatabaseInsightsMode`, and `DescribeDBClusters` returns
them. A cluster that names none of them has no monitoring and Database Insights `standard`. The
interval is one of 0, 1, 5, 10, 15, 30 or 60 and needs a `MonitoringRoleArn` when it is not 0, the
retention period is 7, 731 or a multiple of 31 up to 713 (7 when Performance Insights is turned on
without one), and `advanced` Database Insights needs Performance Insights with a retention period of
at least 465 days. A refused create leaves no cluster behind, and a refused modify stores none of its
changes. See [PostgreSQL load sampling](#postgresql-load-sampling) for the data collected when
Performance Insights is enabled.
`DescribeDBClusterAutomatedBackups` reports the backup window of the cluster a backup was taken from.

!!! note "Stopping and starting"

    `StopDBInstance` and `StopDBCluster` follow the user guide: the response reports `stopping`
    (`StopDBCluster` for the cluster and its members), the stored status settles to `stopped`,
    and `StartDBInstance` / `StartDBCluster` report `starting` and settle to `available`. While
    stopped, the identifier, endpoint (same port), parameter and option groups and the Docker
    volume all stay, so the data comes back on start; the container itself is removed and the
    endpoint refuses connections. `StopDBInstance` refuses a cluster member (use `StopDBCluster`),
    a read replica or an instance that has one, and anything not `available`, with
    `InvalidDBInstanceState`; `ModifyDBInstance` on a stopped instance is refused the same way.
    `DeleteDBInstance` works on a stopped instance. A stopped instance or cluster stays stopped
    across an emulator restart. Not modeled: the automatic restart after seven days, and the
    Multi-AZ SQL Server restriction.

!!! note "DB snapshot tagging and lifecycle"

    `CreateDBSnapshot` accepts `Tags`, and `TagResource`/`UntagResource`/`ListTagsForResource`
    work against a snapshot's ARN like they do for other tagged resource types.
    `DescribeDBSnapshotAttributes`/`ModifyDBSnapshotAttribute` are modeled as plain in-memory
    state (no real cross-account sharing). Available manual snapshots can be deleted, copied by
    identifier or ARN, and modified. Copies retain the source data and can copy source tags or add
    request tags. AWS doesn't document a `ModifyDBSnapshot` that names neither `EngineVersion` nor
    `OptionGroupName`; Floci returns the snapshot unchanged, since the model requires only the
    identifier and declares no fault for a request with nothing to change. Snapshots are
    region-scoped like DB instances and clusters: `DBSnapshotArn` reflects the request's signed region, and a snapshot is only visible to `Describe`/`Tag` calls signed
    for that same region. Cluster snapshots follow the same lifecycle: `CreateDBClusterSnapshot`
    dumps a PostgreSQL or MySQL cluster's database as `CreateDBSnapshot` dumps an instance's,
    `RestoreDBClusterFromSnapshot` loads it into a new cluster
    (and `RestoreDBInstanceFromDBSnapshot`, named by `DBClusterSnapshotIdentifier`, into a new DB
    instance where the snapshot is of a Multi-AZ DB cluster; the instance takes the class of the
    cluster's instances where the request names none, the cluster's storage and storage type, and
    no Provisioned IOPS but the request's), and
    `Copy`, `Delete` and the `restore` attribute behave as they do for instance snapshots, under
    `arn:aws:rds:<region>:<account>:cluster-snapshot:<name>`. A request may name a snapshot by that
    ARN; one with another account or partition is not found. RDS reserved instances aren't
    modeled (there's no reserved-instance API), so tagging doesn't apply to them.

!!! note "DB snapshot engines"

    `CreateDBSnapshot` takes a logical copy of a PostgreSQL, MySQL or MariaDB instance, and
    `RestoreDBInstanceFromDBSnapshot` loads it into the new instance. PostgreSQL uses `pg_dumpall`.
    MySQL and MariaDB use `mysqldump` (`mariadb-dump`) of every user schema, with routines,
    triggers and events, run as the master user, followed by every account other than `root` and
    the image's system accounts, recreated from `SHOW CREATE USER` (MySQL 5.7 and later) and `SHOW GRANTS` so they keep
    their passwords. Roles are copied too, and created before any grant names them. The `mysql`
    system schema itself is not copied. The servers print some texts of an account without escaping them, and
    an instance with an account where one has a quote or a backslash is refused with `InvalidDBInstanceState`
    and the account's name: the `SUBJECT`, `ISSUER` and `CIPHER` it requires; on MySQL 8 its `COMMENT` or
    `ATTRIBUTE`, for a quote alone; on MySQL 5.6 its user and host name; on MariaDB an authentication string; and on
    both of these the names in a grant of `PROXY`. So is, on MySQL 5.6 and 5.7, one with a grant on a column
    named with other characters than letters, digits, `_` and `$`, and on MySQL 5.6 one with an account of
    another plugin than `mysql_native_password` and `mysql_old_password`: that version's `SHOW GRANTS`
    leaves the plugin out, and prints a `sha256_password` hash no server reads back. The restore waits until the new server accepts the
    master user over TCP before loading the copy. SQL Server instances are refused with
    `InvalidDBInstanceState`. The dump runs in one transaction, so InnoDB tables are copied as of
    one moment; as with `mysqldump --single-transaction` elsewhere, a MyISAM or other
    non-transactional table written to during the snapshot may not be.

    A restore makes an instance of its source's engine and version, or MariaDB, at the version Floci defaults to, where
    the request asks for it from MySQL 5.6 or 5.7, as the
    [RDS user guide](https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/USER_Migrate_MariaDB.html) documents. Any
    other `Engine` is refused with `InvalidParameterCombination`, "Requested DBSnapshot and Engine are incompatible.",
    as AWS refuses a MySQL snapshot restored as PostgreSQL.

## Renaming

`ModifyDBInstance` with `NewDBInstanceIdentifier` and `ModifyDBCluster` with `NewDBClusterIdentifier` rename a DB
instance or cluster, on RDS, [DocumentDB](docdb.md) and [Neptune](neptune.md):

- The new identifier is kept in lower case. A malformed one is refused with `InvalidParameterValue`, and one that
  an instance or a cluster of any of the three services holds with `DBInstanceAlreadyExists` or
  `DBClusterAlreadyExistsFault`, before anything else in the request is done. The old one is free afterwards.
- The ARN changes, and so does an endpoint [in a VPC](#endpoints-in-a-vpc). The resource ID, the data, the tags and
  the snapshots stay ([Renaming a DB instance](https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/USER_RenameInstance.html)).
- Read replicas, cluster members, custom endpoints, the global cluster, DB proxy targets and
  [blue/green deployments](#bluegreen-deployments) follow the new name.
- A renamed DB instance is rebooted. A renamed cluster keeps running, and its instances keep their endpoints, as an
  outage ["doesn't occur during this change"](https://docs.aws.amazon.com/AmazonRDS/latest/AuroraUserGuide/Aurora.Modifying.html);
  connections open at that moment are closed.
- One that is not `available` is refused with `InvalidDBInstanceState` or `InvalidDBClusterStateFault`, and so is one
  with a [zero-ETL integration](https://docs.aws.amazon.com/AmazonRDS/latest/AuroraUserGuide/zero-etl.reqs-lims.html).
- A rename that fails leaves everything under the old name, and one that a stop of Floci cuts short is finished at the
  next start. A DB instance that does not come back from its reboot is `failed` under the new name.

The rename is made at once, whether the request sets `ApplyImmediately` or not. These keep the old name: the source
that a snapshot taken before reports, the tags of the secret that holds a managed master password, event subscriptions,
Application Auto Scaling targets, IAM policies and the CloudFormation stack that made the resource. In a template both
identifiers can only be set at create, so changing one there replaces the resource. The container of a renamed cluster
writes its log to the log group of the old name until it next starts.

## Cluster settings read-back

`CreateDBCluster` and `ModifyDBCluster` retain `CopyTagsToSnapshot`, `DeletionProtection`
and the enabled CloudWatch log export types. Modify uses `CloudwatchLogsExportConfiguration`
enable and disable deltas; omitted fields preserve their values, including an explicit
false snapshot-copy flag. Create, modify and describe return the stored settings.
`RestoreDBClusterFromSnapshot` and `RestoreDBClusterToPointInTime` also set `DeletionProtection`
on the new cluster, defaulting to false.

`EnableLocalWriteForwarding` is for Aurora clusters, which report `LocalWriteForwardingStatus` as `enabled` or
`disabled`, and as `requested` while they are a secondary cluster of a global cluster. The readers of a Floci cluster
take writes either way, since they share the writer's database.

Aurora member instances retain `PromotionTier` from create and modify, defaulting
to 1 and accepting 0 through 15. Both the instance response and the cluster member
list report that value. Invalid tiers are rejected before other requested changes
are applied. These additions cover configuration read-back; log shipping, snapshot
tag-copy execution, restore settings and failover target selection are unchanged.

### Cluster Availability Zones

A cluster takes the `AvailabilityZones` its `CreateDBCluster` names, each of which must be a zone
of its DB subnet group (`InvalidVPCNetworkStateFault` otherwise), and places its writer in the
first it names. Without them it reports the distinct zones of its subnet group's subnets, sorted by
name, and places its writer in the zone of the group's first subnet, which need not be the first
zone of that sorted list. As Aurora does, the cluster reports a list of fewer than three topped up
to three from the region's zones, even ones outside its subnet group, so a Terraform `aws_rds_cluster` that
names fewer than three zones plans a replacement after every apply, as it does against AWS.
`ModifyDBCluster` leaves the list as it is. A cluster snapshot keeps the reported list. As on
Aurora, a restore does not inherit the zones of its snapshot or source cluster:
`RestoreDBClusterFromSnapshot` takes the zones it names, which may be outside its subnet group but
must be zones of the region (`InsufficientStorageClusterCapacity` otherwise, as on Aurora), or else
its subnet group's, and `RestoreDBClusterToPointInTime` takes its subnet group's.
`AWS::RDS::DBCluster` passes its `AvailabilityZones` to the create, and replaces the cluster when
the template's list changes, a reordered or removed list included, as its resource schema makes the
property create-only under conditions and keeps its order; a change set previews that replacement.

Two differences from AWS remain. Floci models three zones per region, so the zones it adds when
topping a list up are not the ones AWS would pick. AWS lists the zones in no stable order, while
Floci lists the named zones first and then the added ones; Terraform compares them as a set, so
this does not change a plan.

`RestoreDBClusterFromSnapshot` also takes a DB snapshot, named by its ARN alone (the API reference: "you can
use only the ARN to specify a DB snapshot"); a DB snapshot's name is read as a cluster snapshot's. The cluster runs
an engine of the snapshot's database product, `postgres` or `aurora-postgresql` for a PostgreSQL snapshot and
`mysql` or `aurora-mysql` for a MySQL one, and another engine is refused with `InvalidParameterCombination`. A
cluster of the snapshot's own engine keeps its version. One of the other engine runs the version the request
names. For a PostgreSQL snapshot it has to be of the snapshot's major version ("the RDS for PostgreSQL snapshot must use
the same or a lower minor version as the Aurora PostgreSQL"), for a MySQL one of that major version or a later one ("a
version that's compatible with the same or a later MySQL version than the source DB instance"), and another version is
refused with `InvalidParameterCombination`. Where the request names none, the cluster runs the engine's default if that
is of the snapshot's major version, else the version of that major in Floci's catalogue. If the catalogue has none,
a PostgreSQL snapshot keeps its own version. A MySQL one is refused with `InvalidParameterCombination` if the catalogue
has its major version for `mysql` alone: to restore a MySQL 8.4 snapshot as `aurora-mysql`, name an 8.4 version such as
`8.4.mysql_aurora.8.4.7`. A MySQL snapshot of a major version the catalogue does not have at all, such as 5.7, runs the
version the request names, which Floci does not compare with the snapshot's, or the engine's default. The cluster takes
the snapshot's credentials, database, port, encryption and KMS key, storage and Provisioned IOPS, not the class or
storage type of the one instance it was taken of, and Floci loads the snapshot's data into it. A cluster restored from a
cluster snapshot takes that snapshot's KMS key too.

### Engine version of a DB cluster

`ModifyDBCluster` with another `EngineVersion` upgrades the cluster and all its instances at once, without waiting for
the maintenance window. A new major version needs `AllowMajorVersionUpgrade`, else the request fails with
`InvalidParameterCombination`, and so does an earlier version than the cluster has. A prefix of the current version,
such as `16` for `16.3`, is no change.

- The database is stopped and started again with the image of the new version, on the same storage and behind the same
  endpoint. When that fails the cluster reports `failed`, and keeps the former version unless the new one had started.
- A cluster with a database in a container gets minor versions only. Floci converts no data, so a new major version is
  refused with `InvalidParameterCombination`, and so is a version that your own `FLOCI_SERVICES_RDS_DEFAULT_*_IMAGE`
  can't follow. Aurora MySQL versions on the same MySQL version need no restart. In
  [mock mode](#mock-mode-ci-tests), and before the database has started for the first time, any later version is taken.
- A new major version puts the cluster and its instances on that version's default parameter groups, unless the request
  names one with `DBClusterParameterGroupName` or, for Aurora, `DBInstanceParameterGroupName`. AWS
  [asks to name one](https://docs.aws.amazon.com/AmazonRDS/latest/AuroraUserGuide/AuroraMySQL.Upgrading.Procedure.html)
  for a cluster with custom groups. A group of another family is refused. `DBInstanceParameterGroupName` counts
  [for a major version upgrade only](https://docs.aws.amazon.com/AmazonRDS/latest/APIReference/API_ModifyDBCluster.html).
- A read replica of a Multi-AZ DB cluster gets a minor version
  [before the cluster](https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/multi-az-db-clusters-upgrading.html).
- A member of a global cluster can get a minor version on its own, and the global cluster has the version of its
  primary. A new major version comes
  [with the global cluster](https://docs.aws.amazon.com/AmazonRDS/latest/AuroraUserGuide/aurora-global-database-upgrade.html):
  `ModifyGlobalCluster` upgrades every member by the rules above, the primary last, with the default parameter groups.

A CloudFormation update sends `EngineVersion` when the template changes it, allows a new major version, and sends a
changed `DBInstanceParameterGroupName` with it. `DBClusterParameterGroupName` is sent with every change of a setting. A
rollback leaves the new version, as AWS's handler sends none then, and puts the parameter group of the previous template
back. The stack ends in `UPDATE_ROLLBACK_FAILED` when that is one of the former major version, which RDS refuses.

## Instance parameter groups

Instance DB parameter groups also include the read-only `default.<family>` groups AWS provides in
every account. `DescribeDBParameterGroups` lists them, and an instance can name one. Modifying or
resetting any `default.*` group is refused with `InvalidParameterValue`, deleting one with
`InvalidDBParameterGroupState`. A default group is not stored, so it cannot be tagged.
A group with such a name that an earlier version of Floci let you create stays yours: it keeps its
parameters and can be modified, tagged and deleted.
An instance created without a parameter group reports the AWS family name, for example `default.mysql8.0`,
`default.postgres16`, `default.oracle-ee-19`, `default.sqlserver-se-15.0` and `default.db2-ae-11.5`.
A default group of another version family is refused on create and modify with `InvalidParameterCombination`,
except for SQL Server, where the family is not checked.

## Cluster parameter groups

`DescribeDBClusterParameterGroups` includes `DBClusterParameterGroupArn` for managed `default.*`
groups as well as customer-created groups, in both named and list responses. Managed default ARNs
use the request's account, region, and partition with the `cluster-pg:<group-name>` resource form.

## IAM condition keys

With IAM enforcement on, a policy can condition on the DB instance a request asks for or names: `rds:DatabaseClass`,
`rds:DatabaseEngine`, `rds:DatabaseName`, `rds:MultiAz`, `rds:Piops`, `rds:StorageEncrypted`, `rds:StorageSize` and
`rds:Vpc`, and on a resource's tags by its own key (`rds:db-tag/<key>`, `rds:pg-tag/<key>`). The tags a
request gives are read as `rds:req-tag/<key>` beside `aws:RequestTag/<key>`, on the actions AWS lists the key for. See
[IAM](iam.md) for where each value comes from.

## Customer managed keys {#kms-keys}

`CreateDBInstance`, `CreateDBInstanceReadReplica`, `RestoreDBInstanceFromDBSnapshot`, `RestoreDBInstanceToPointInTime`,
`CreateDBCluster`, `RestoreDBClusterFromSnapshot`, `RestoreDBClusterToPointInTime`, `CopyDBSnapshot`,
`CopyDBClusterSnapshot` and `StartDBInstanceAutomatedBackupsReplication` take the key for the storage of what they make
in `KmsKeyId`, as a key ID, a key ARN, an alias or an alias ARN. An alias stands for the key it names at the time: the
ARN of that key is stored and returned, and stays when the alias moves. A copy, a restore or a read replica that names
no key has the one of its source, and a restore from an automated backup replicated from another Region has that of the
backup, or the AWS managed key `aws/rds` where the replication named none. Either way it has to be an enabled symmetric
encryption key of the request's Region.
For any other the request is refused with `KMSKeyNotAccessibleFault`
(400), "The specified KMS key [...] does not exist, is not enabled or you do not have permissions to access it.", and
makes nothing. `CopyDBSnapshot` calls it "The target KMS key" and `CopyDBClusterSnapshot` "Specified KMS key", as AWS
does. `CopyDBClusterSnapshot` takes no key for a snapshot that is not encrypted and refuses one with
`InvalidParameterCombination`.

With IAM enforcement on, the caller also needs `kms:DescribeKey` and `kms:CreateGrant` on a customer managed key, the
one the request names or that of the source, as the user guides of [Amazon RDS](https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/Overview.Encryption.Keys.html)
and [Amazon Aurora](https://docs.aws.amazon.com/AmazonRDS/latest/AuroraUserGuide/Overview.Encryption.Keys.html) say, and
one who lacks either is answered with the same fault. A database of a stack needs them of whoever the stack acts as.
Both requests carry `kms:ViaService` as `rds.<region>.amazonaws.com`, and the one for the grant carries
`kms:GrantIsForAWSResource`. The guides don't say what the grant holds, so Floci creates none on the key, and a policy
that limits `kms:CreateGrant` by its principals, operations or encryption context refuses the request. The AWS managed
key `aws/rds` needs neither permission.

Floci does not encrypt the data it stores, so a key disabled later does not stop a database. A cluster stored by an
earlier Floci version keeps its key as the request gave it, and is copied, restored or replicated under it when it
names a key that is there. The key of a managed master password has
[permissions of its own](#managed-passwords-under-iam-enforcement).

## Boolean parameters

The following parameters accept `true` or `false` (case-insensitive). Other values,
including empty strings, return `InvalidParameterValue` before changing resources.

| Actions | Parameters | When omitted |
|---|---|---|
| `CreateDBProxy` | `RequireTLS`, `DebugLogging` | Defaults to `false` |
| `ModifyDBProxy` | `RequireTLS`, `DebugLogging` | Preserves the current value |
| `ResetDBParameterGroup`, `ResetDBClusterParameterGroup` | `ResetAllParameters` | Defaults to `false`; named parameter resets keep their existing behavior |
| `CopyDBClusterSnapshot` | `CopyTags` | Defaults to `false`; explicit request tags still apply |
| `CreateEventSubscription` | `Enabled` | Defaults to `true` |
| `ModifyEventSubscription` | `Enabled` | Preserves the current value |
| `RestoreDBInstanceFromDBSnapshot` | `MultiAZ`, `EnableIAMDatabaseAuthentication` | Defaults to `false`, regardless of the snapshot setting |
| `RestoreDBClusterFromSnapshot`, `RestoreDBClusterToPointInTime` | `EnableIAMDatabaseAuthentication` | Defaults to `false`, regardless of the source setting |

Malformed reset flags leave saved parameter overrides unchanged. Malformed event-subscription
flags leave the subscription and its topic, source type and event categories unchanged.
Malformed restore flags are rejected before starting an instance or cluster restore.


## Native EventBridge lifecycle notifications

Completed `StopDBInstance`, `StartDBInstance`, `StopDBCluster` and `StartDBCluster`
operations publish `aws.rds` notifications on the resource account and Region's default
EventBridge bus. Cluster operations also notify their member instances. Instance events
use `RDS DB Instance Event` and IDs `RDS-EVENT-0087` (stopped) and `RDS-EVENT-0088`
(started); cluster events use `RDS DB Cluster Event` and `RDS-EVENT-0150` / `0151`.
The resource ARN appears in both `resources` and `detail.SourceArn`, alongside
`SourceType` (`DB_INSTANCE` for instances, `CLUSTER` for clusters),
`SourceIdentifier`, `Date`, `Message`, `EventID` and
`EventCategories: ["notification"]`, following the
[AWS event examples](https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/USER_Events.overview.html).
The [Aurora cluster example](https://docs.aws.amazon.com/AmazonRDS/latest/AuroraUserGuide/USER_Events.overview.html)
documents the cluster-specific source type.

Events are emitted after the backend and proxies finish the operation. Rejected or failed
operations do not emit success notifications. Delivery is best effort, with no replay after
a restart; other RDS lifecycle events are not yet emitted. Metadata-only mock mode emits
the same notifications. EventBridge rules can route these events independently of the
SNS subscription actions below.

## Event notification subscriptions

The four subscription actions manage the resource itself. **Nothing is published to the topic.**
A subscription is stored and reported back so a client can manage it. No RDS event reaches SNS
through it, so an SNS subscriber sees nothing.

`SourceIds` is set at create and changed only through `AddSourceIdentifierToSubscription` and
`RemoveSourceIdentifierFromSubscription`, since `ModifyEventSubscription` carries no `SourceIds`
member. Adding an id twice is a no-op, because the model declares no fault that fits a duplicate.

`SnsTopicArn` is required and is not resolved against the SNS service. `SourceType` is checked
against the model's valid values, and a request naming `SourceIds` must also name the `SourceType`
they belong to, as the model requires. An omitted `Enabled` activates the subscription.

A CloudFormation stack makes the subscription with `AWS::RDS::EventSubscription`; `Ref` is its name.
An update adds the `SourceIds` the template gained and removes the ones it dropped, and leaves source
ids and tags added outside the stack alone. A dropped `SourceType` or `EventCategories` keeps its
value, as `ModifyEventSubscription` has no way to unset one, and a dropped `Enabled` turns the
subscription on again. Another `SubscriptionName` or `SnsTopicArn` replaces the subscription.

`DescribeEventCategories` answers with the categories the RDS and the Aurora user guides publish,
taken together, for every source type except `zero-etl`, which has none published.
The Aurora guide's DB shard group categories are left out too, because the subscription operations do
not take `db-shard-group` as a source type. Create and modify
refuse a category the subscription's `SourceType` does not have with `SubscriptionCategoryNotFound`,
or one no source type has when the subscription names none. The case of a category is ignored, and it
is reported as sent. Categories of a `zero-etl` subscription are not checked. AWS may list fewer
categories in a Region than its guides do, and the wording of the refusal was not compared with AWS.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_RDS_ENABLED` | `true` | Enable or disable the service |
| `FLOCI_SERVICES_RDS_MOCK` | `false` | `true` = metadata only (no Docker container or auth proxy) |
| `FLOCI_SERVICES_RDS_PROXY_BASE_PORT` | `7001` | First host port in the RDS proxy range |
| `FLOCI_SERVICES_RDS_PROXY_MAX_PORT` | `7099` | Last host port in the RDS proxy range |
| `FLOCI_SERVICES_RDS_ADVERTISE_REQUESTED_PORT` | `false` | `true` = `Describe*` reports the requested `Port` instead of the proxy port; connect via the proxy port |
| `FLOCI_SERVICES_RDS_ENDPOINTS_IN_VPC` | `false` | `true` = a DB instance serves its `Port` at its own address in its VPC, under its RDS endpoint name, a DB cluster's endpoint names resolve to its instances, and a DB proxy's endpoints are served at their own addresses; see [Endpoints in a VPC](#endpoints-in-a-vpc) |
| `FLOCI_SERVICES_RDS_ENDPOINT_HOST` | _(auto-detected)_ | Hostname advertised in RDS endpoints; when set in Docker, Floci advertises each proxy's published host port |
| `FLOCI_SERVICES_RDS_IAM_TOKEN_ENDPOINT_BINDING` | `true` | Refuse a PostgreSQL IAM auth token generated for another hostname, port or region than the endpoint publishes, as RDS does; set `false` to accept such tokens. MySQL and MariaDB always refuse them |
| `FLOCI_SERVICES_RDS_DEFAULT_POSTGRES_IMAGE` | `postgres:16-alpine@sha256:e7642ac3e515e24afb33f63eb6a21f3326e4c0ae6110129f5ef206ee48502c93` | Docker image for PostgreSQL instances |
| `FLOCI_SERVICES_RDS_EXPORT_STAGING_BUCKET` | `floci-rds-export-staging` | S3 bucket where snapshot exports stage rows and Parquet; see [Exporting snapshots to Amazon S3](#exporting-snapshots-to-amazon-s3) |
| `FLOCI_SERVICES_RDS_DEFAULT_MYSQL_IMAGE` | `mysql:8.0@sha256:7dcddc01f13bab2f15cde676d44d01f61fc9f99fe7785e86196dfc07d358ae2b` | Docker image for MySQL instances |
| `FLOCI_SERVICES_RDS_DEFAULT_MARIADB_IMAGE` | `mariadb:11@sha256:2b25eed044d8a905fc485627cd479a424b44561ae5f5a39b63cc3e89edbb20d8` | Docker image for MariaDB instances |
| `FLOCI_SERVICES_RDS_DEFAULT_SQL_SERVER_IMAGE` | `mcr.microsoft.com/mssql/server:2022-CU27-GDR2-ubuntu-22.04@sha256:11927f5edc5122658e90b3a80ee36e8aef779310bf771415c1d89271859c73fd` | Docker image for SQL Server instances |
| `FLOCI_SERVICES_RDS_PROXY_HANDSHAKE_TIMEOUT_MILLIS` | `10000` | Max time a client has to complete the startup/auth handshake before the proxy drops it |
| `FLOCI_SERVICES_RDS_PROXY_BACKEND_CONNECT_TIMEOUT_MILLIS` | `5000` | Max time the proxy waits for the backend TCP connect |
| `FLOCI_SERVICES_RDS_PROXY_MAX_CONNECTIONS` | `100` | Max concurrent connections per proxy before new ones are refused |
| `FLOCI_SERVICES_RDS_AURORA_AUTO_PAUSE_ENABLED` | `true` | Pause an Aurora Serverless v2 cluster whose `MinCapacity` is 0 after `SecondsUntilAutoPause` without connections; see [Automatic pause and resume](#automatic-pause-and-resume) |
| `FLOCI_SERVICES_RDS_AURORA_RESUME_DELAY_MILLIS` | `0` | How long the first connection to a paused cluster is held while it resumes; Aurora takes about `15000` |

### Docker Compose

RDS requires the Docker socket and port range exposure. For private registry authentication and other Docker settings see [Docker Configuration](../configuration/docker.md).

`CreateDBInstance`, `CreateDBCluster`, `RestoreDBInstanceFromDBSnapshot`,
`RestoreDBClusterFromSnapshot` and the two point in time restores honor a requested `Port` only within the configured
RDS proxy range. A port outside that range causes Floci to assign the next free port
and return it in the endpoint. A port inside the range that is already in use is
rejected. This differs from AWS because Floci's local proxy must use a published
host port; for example, requesting `5432` with the default
`7001`-`7099` range returns a port in that range. Ports outside AWS's valid
`1150`-`65535` interval are rejected.

Set `FLOCI_SERVICES_RDS_ENDPOINTS_IN_VPC=true` for an instance, or a cluster's instances, to serve the requested
`Port` for real, at their own addresses in their VPC; see [Endpoints in a VPC](#endpoints-in-a-vpc).

Set `FLOCI_SERVICES_RDS_ADVERTISE_REQUESTED_PORT=true` to make `Describe*` report the requested `Port`
instead (for example so Terraform's `port` does not show a diff). The proxy still listens in the proxy
range, so connect to that port; a restore without `Port` reports the proxy port. With the flag on, IAM
authentication tokens bind to the advertised port, while the managed master-user secret carries the
connectable (proxy) port. A cluster member created without its own `Port` reports its cluster's
requested port, as AWS does.

When Docker publishes RDS proxy ports dynamically, set `FLOCI_SERVICES_RDS_ENDPOINT_HOST` to the
hostname used by clients. Floci inspects its own container through the Docker socket and returns the
corresponding published port from `DescribeDBInstances` and `DescribeDBClusters`. Leave the setting
unset to retain the auto-detected endpoint host and configured proxy port.

```yaml
services:
  floci:
    image: floci/floci:latest
    ports:
      - "4566:4566"
      - "7001-7099:7001-7099"   # RDS proxy ports
    volumes:
      - /var/run/docker.sock:/var/run/docker.sock
    environment:
      FLOCI_DOCKER_NETWORK: my-project_default
      FLOCI_SERVICES_RDS_PROXY_BASE_PORT: "7001"
```

### Without a reachable Docker daemon

A DB instance or cluster record is metadata. Its identifier, ARN, endpoint address and tags come
from Floci's configuration, not from Docker. When no daemon is reachable, because Floci runs inside
Docker with no socket mounted or the daemon on the host is stopped, `CreateDBInstance` and
`CreateDBCluster` still succeed and the resource reaches `available`. `DescribeDBInstances`,
`ModifyDBInstance`, the tagging APIs and `DeleteDBInstance` all work on that record, and Floci logs
a warning naming the missing daemon.

Nothing listens behind the endpoint in that state. The backing container is retried by every
operation that needs the live database, so it starts as soon as a daemon becomes reachable. Until
then, RDS Data API calls fail with a modelled `InternalServerErrorException` that names the missing
daemon. When a reachable daemon fails to start a new standalone database, `DescribeDBInstances` reports `failed` and the instance can be deleted.

### Mock mode (CI / tests)

Set `FLOCI_SERVICES_RDS_MOCK=true` when you only need the management API shape: clusters and
instances are registered as `available` immediately, with no Docker container or auth proxy behind
them. Each resource still gets a unique endpoint port, but nothing listens on it.

```yaml
# docker-compose.yml — CI / test environment
services:
  floci:
    image: floci/floci:latest
    environment:
      FLOCI_SERVICES_RDS_MOCK: "true"
```

!!! note "Switching modes over persisted state"
    With a persistent storage mode, changing `FLOCI_SERVICES_RDS_MOCK` between restarts is
    best-effort, as with the other mock-capable services: resources created in real mode and
    deleted under mock leave their containers and volumes behind, and resources created in mock
    mode are restored with fresh, empty containers when loaded in real mode.

!!! warning "DB proxy endpoint routing"

    DB proxy control-plane resources and target registration are modeled. Without
    [Endpoints in a VPC](#endpoints-in-a-vpc), Floci's single-host TCP relay cannot expose multiple
    same-engine DB proxies as distinct AWS-style bare hostnames on the same engine-default port, and
    the standard Docker Compose mapping exposes only the `7001-7099` instance/cluster proxy range,
    not `1433`, `3306`, or `5432`; use mock mode for DB proxy provisioning workflows there, or turn
    endpoints in their VPC on, which serves each proxy endpoint at its own address on its engine
    family's port.
    RDS reserves the configured listener port of enabled, non-mock DSQL before allocating or
    restoring a relay. A DB proxy whose preferred or persisted port belongs to DSQL uses the
    RDS proxy range instead. This avoids startup-order collisions; it does not provide
    engine-default-port routing for that fallback relay.
    A stopped database that cannot reserve a replacement port remains stopped without blocking
    other resources from restoring. Managed secrets follow the restored connection address and
    port while retaining their password and other fields; a failed secret update is retried on
    the next restore.

!!! note "DB proxy control-plane settings"

    Proxy and target-group settings are persisted and round-trip through the RDS Query API and
    CloudFormation. Pool sizing, borrow timeout, idle timeout, TLS, init-query, and session-pinning
    settings are currently control-plane metadata; the TCP relay does not yet implement those
    data-plane behaviors. `SessionPinningFilters` is accepted and stored on every engine family; AWS
    documents it as effective only for the MySQL engine family. `DefaultAuthScheme=IAM_AUTH` is
    supported for control-plane workflows, but a real-mode proxy using that scheme cannot register a
    target until backend IAM authentication is implemented. `SQLSERVER` proxies register RDS for
    SQL Server instance targets, but a real-mode `SQLSERVER` proxy with `IAMAuth` `REQUIRED` or
    `ENABLED` cannot register a target because the relay does not implement IAM authentication for
    SQL Server.
    Requests to `RegisterDBProxyTargets`, `DeregisterDBProxyTargets`, and
    `DescribeDBProxyTargets` use the `default` target group when `TargetGroupName` is omitted,
    matching the RDS API contract.
    `CreateDBProxy`/`AWS::RDS::DBProxy` accept `EndpointNetworkType` (`IPV4`, `IPV6`, or `DUAL`) and
    `TargetConnectionNetworkType` (`IPV4` or `IPV6`) and round-trip them like the other proxy
    settings above; the TCP relay itself still only listens on IPv4, so a non-`IPV4` value is
    accepted as control-plane metadata rather than making the relay dual-stack. A non-`IPV4` value
    is rejected with `InvalidParameterValue` unless the proxy's VPC and every subnet in
    `VpcSubnetIds` already carry an associated IPv6 CIDR block, matching AWS's own network
    prerequisites for RDS Proxy.
    Without endpoints in their VPC, proxy endpoints report the proxy's own host, so a client
    connects through one as through the proxy, and an IAM token signed for that host verifies there. The host is read from the proxy
    for each response, so when a restore gives the proxy a new host every endpoint reports it. `TargetRole` is recorded: Floci
    proxies have one target, so a `READ_ONLY` endpoint reaches the same target as the proxy rather
    than an Aurora reader. Each proxy's default endpoint (`default`, `IsDefault` true, `READ_WRITE`)
    is built from the proxy, has no ARN, and cannot be modified or deleted
    (`InvalidDBProxyEndpointStateFault`). Proxy and endpoint names are unique regardless of case, as
    each names a hostname and DNS names ignore case. Endpoint names are unique per account and Region, a proxy
    holds at most 20 endpoints (`DBProxyEndpointQuotaExceededFault`), and an endpoint with no
    `VpcSecurityGroupIds` gets its VPC's default security group.
    A CloudFormation update of an `AWS::RDS::DBProxy` changes its other settings in place and leaves tags
    added outside the stack alone. `DBProxyName`, `EngineFamily`, `VpcSubnetIds`,
    `EndpointNetworkType` and `TargetConnectionNetworkType` need a new proxy: a changed name makes one and
    removes the old one, and a change to one of the others under the same name is refused, as
    CloudFormation refuses it for any custom-named resource. A failed update puts the proxy back.
    An `AWS::RDS::DBProxyTargetGroup` follows its proxy: when `DBProxyName` names another one, the
    targets, pool settings and tags go on that proxy's `default` group and the old group is emptied. A failed
    update puts the old group back as it was.
    An `AWS::RDS::DBProxyEndpoint` changes its security groups and tags in place and keeps its groups
    when the template names none. Another `DBProxyName`, `VpcSubnetIds` or `EndpointNetworkType` needs
    another `DBProxyEndpointName` too, which makes a new endpoint. `ModifyDBProxyEndpoint` takes no
    `TargetRole`, so an update that changes it is refused, as AWS refuses it.

## Aurora Serverless v2 scaling

`CreateDBCluster`, `ModifyDBCluster`, and `DescribeDBClusters` support the AWS
`ServerlessV2ScalingConfiguration` Query shape for `aurora-mysql` and `aurora-postgresql`
clusters. Requests that apply this configuration to another engine fail with
`InvalidParameterCombination`.

The minimum and maximum capacities use half-ACU increments; the maximum must be at least 1 ACU and
no greater than 256 ACUs. AWS's actual maximum depends on the Aurora engine and platform version,
while Floci currently applies the 256-ACU ceiling uniformly.

When `MinCapacity` is zero, `SecondsUntilAutoPause` accepts 300–86,400 seconds and defaults to 300.
Changing the minimum to a nonzero value removes the auto-pause interval, matching the AWS response
shape. AWS limits zero-capacity auto-pause to compatible Aurora versions; Floci does not currently
enforce that version matrix. `ModifyDBCluster` accepts partial scaling updates and preserves omitted
values. `AWS::RDS::DBCluster` creation also maps the equivalent CloudFormation property.

If a persisted cluster record does not contain its original AWS engine identifier, Floci rejects a
new scaling configuration instead of assuming that the cluster is Aurora.

Floci persists and returns the scaling configuration but does not resize the backing Docker
container: capacity between `MinCapacity` and `MaxCapacity` is not modeled. A `MinCapacity` of 0
does take effect, as described next.

### Automatic pause and resume

A cluster whose `MinCapacity` is 0 pauses the way Aurora Serverless v2 does. Once nothing has used
it for `SecondsUntilAutoPause`, Floci freezes its database container with `docker pause`, which
keeps its data and its endpoint. The next connection resumes it: the client is held, not refused,
until the database runs again, and is then served as usual. As on AWS, a connection attempt with
wrong credentials also resumes the cluster.

- **What keeps a cluster awake.** Every open connection through the cluster endpoint, the reader
  endpoint, an instance endpoint or an RDS Proxy, every RDS Data API call and every open Data API
  transaction. The idle clock starts when the last of them ends.
- **Which clusters pause.** Aurora PostgreSQL and Aurora MySQL clusters with at least one instance,
  all of them `db.serverless` and available. As on AWS, a cluster with a provisioned instance, a
  cluster in a global database and a cluster registered with an RDS Proxy stay running. Floci runs
  a cluster's instances in one container, so they pause and resume together, like Aurora's writer
  and its tier 0 and 1 readers; a reader in tiers 2 to 15 does not pause on its own.
- **What you can observe.** The cluster `Status` and each `DBInstanceStatus` stay `available`.
  `DescribeEvents` reports RDS-EVENT-0370 to 0374 for each instance, for example "Successfully
  paused the DB instance.". While the cluster is paused, `ServerlessDatabaseCapacity` reports 0
  and `ACUUtilization` and `CPUUtilization` report 0 percent in the `AWS/RDS` namespace once a
  minute, by `DBClusterIdentifier` and by `DBInstanceIdentifier`. Floci publishes none of them
  while the cluster runs.
- **Resume delay.** Aurora takes about 15 seconds to resume. Floci resumes at once unless
  `FLOCI_SERVICES_RDS_AURORA_RESUME_DELAY_MILLIS` is set; `15000` exercises client connect timeouts,
  retries and connection-pool validation against a realistic cold start.
- **Configuration changes.** A `ModifyDBCluster` that raises `MinCapacity` above 0 or changes
  `SecondsUntilAutoPause` resumes a paused cluster and restarts its idle clock.
- **Commands Floci runs in the container.** `CreateDBClusterSnapshot` and a master password change
  run inside the database container, so they resume a paused cluster first. Aurora takes snapshots
  from storage without resuming it.
- Stopping, rebooting or deleting a cluster, restarting Floci and resetting its state never leave a
  container frozen. A cluster that was paused when Floci stopped comes back running.
- `FLOCI_SERVICES_RDS_AURORA_AUTO_PAUSE_ENABLED=false` keeps every cluster running.

Not emulated: Data API requests to a paused cluster wait for the resume, as the Aurora user guide
describes, and never fail with `DatabaseResumingException`; logical or binlog replication does not
keep a cluster awake; and parameter group changes do not resume one.

## VPC security groups

`CreateDBInstance` and `ModifyDBInstance` check each id in `VpcSecurityGroupIds` against EC2 before
anything is stored or a container starts, and refuse the request the way RDS does:

- An id that names no security group of the account and Region fails with `InvalidParameterValue`
  (`Invalid security group , groupId= sg-..., groupName=.`).
- A group outside the VPC of the instance's DB subnet group fails with `InvalidParameterCombination`
  (`The DB instance and EC2 security group are in different VPCs. ...`).

A modify that also names a new `DBSubnetGroupName` checks the groups against that subnet group's VPC.
Snapshot and point-in-time restores, read replicas, the green instance of a Blue/Green deployment and
a CloudFormation update of `VPCSecurityGroups` are checked the same way. A request that names no groups
is not checked.

A standalone instance whose request names no groups gets the default security group of its VPC, as
RDS documents for `CreateDBInstance` and `CreateDBInstanceReadReplica`. A same-Region read replica
otherwise takes its source's groups, but only in the source's VPC: in another VPC it gets that VPC's
default group. A modify that moves an instance to another VPC without naming groups puts it on the
new VPC's default group, since the old VPC's groups cannot go with it. A cluster member's groups are
its cluster's, so `DescribeDBInstances` reports those, whatever the member's own request named. It
reports the VPC's default group for an instance that has none otherwise, such as a member of a cluster
without groups or an instance stored before these defaults, and `sg-00000000` only when its VPC is unknown. A CloudFormation update checks its groups against the VPC it leaves the instance in
before it changes anything, and a rollback leaves the groups of an instance the update moved to
another VPC, which it does not move back.
When a value in an instance's previous template can't be read any more, such as a deleted Systems Manager
parameter's, and the stack [has not kept it](cloudformation.md#kept-parameter-values), an update compares with what the
instance has, and its rollback goes back to that. An update that
compares such a value of `AvailabilityZone` or of the source the instance was copied from fails before it changes
anything, since Floci can't tell whether it replaces the instance.

## Express configuration and the internet access gateway

An Aurora PostgreSQL cluster is either in a VPC or uses an
[internet access gateway](https://docs.aws.amazon.com/AmazonRDS/latest/AuroraUserGuide/CHAP_GettingStartedAurora.AuroraPostgreSQL.ExpressConfig.html):
exactly one of `EnableVPCNetworking` and `EnableInternetAccessGateway` is on. `DescribeDBClusters` reports them as
`VPCNetworkingEnabled` and `InternetAccessGatewayEnabled`. `CreateDBCluster`, `RestoreDBClusterFromSnapshot`,
`RestoreDBClusterToPointInTime` and `ModifyDBCluster` take both, and leave a cluster in a VPC unless told otherwise.

`CreateDBCluster` with `WithExpressConfiguration` creates a cluster with a `db.serverless` writer named
`<cluster>-instance-1`, a name Floci chose, as AWS documents none. The cluster uses the gateway unless
`EnableVPCNetworking` is `true`. Its master user and database are `postgres` unless given, it is encrypted, and its
master user signs in with IAM. A setting the user guide doesn't let one choose, such as `EngineVersion` or
`MasterUserPassword`, is refused.

A cluster that uses the gateway:

- is in no subnet group and has no security groups, and network rules of a VPC don't apply to it
- lets users in by [IAM database authentication](#authentication) only. A password is refused, whoever the user is, and
  so is a request that turns IAM authentication off or gives the master user a password
- can't be in a global cluster, be or have a read replica, be a target of a DB proxy or have a zero-ETL integration

`ModifyDBCluster` moves a cluster: `EnableVPCNetworking=true` with `EnableInternetAccessGateway=false` into the VPC of
its `DBSubnetGroupName` (the default group unless given) and `VpcSecurityGroupIds`, the opposite values out of its VPC,
and another `DBSubnetGroupName` alone from one VPC to another. The instances move with it, at once also without
`ApplyImmediately`. New connections wait for the move, and a move that fails leaves the cluster where it was. A cluster
isn't moved while it or an instance isn't available, or with a global cluster, a read replica, a DB proxy target, a
zero-ETL integration, enhanced logical replication, enhanced binlog or Babelfish.

With [IAM enforcement](iam.md) on, a request that sets the flags needs `rds:EnableVpcNetworking`,
`rds:DisableVpcNetworking` or `rds:EnableInternetAccessGateway` on the cluster, and `ModifyDBCluster`
`rds:DisableInternetAccessGateway` to turn the gateway off. An express configuration needs `rds:EnableInternetAccessGateway` and,
for its writer, `rds:CreateDBInstance` in any case.

## Endpoints in a VPC

With `FLOCI_SERVICES_RDS_ENDPOINTS_IN_VPC=true`, a DB instance gets its own address in its VPC, as on RDS, instead of
sharing Floci's address on a proxy port:

- The instance is served in the subnet of its DB subnet group in its Availability Zone, or the group's first subnet
  when none is in it, at an address EC2 leases from that subnet. An instance created without a DB subnet group is in
  the default VPC.
- It serves the `Port` it was created with, or its engine's default (5432 for PostgreSQL, 3306 for MySQL and
  MariaDB, 1433 for SQL Server), so two instances can both serve 5432, or any other port, the proxy range's
  included. Without a `Port` of its own, a snapshot or point in time restore serves its original instance's port, a
  read replica its source's, and the green instance of a blue/green deployment its blue instance's, as the API
  reference gives those defaults.
- `DescribeDBInstances` reports that port and the name RDS gives the instance,
  `<instance>.<identifier>.<region>.rds.amazonaws.com`. The identifier is twelve letters and digits, the same for
  every instance of an account in a Region, as the RDS user guide describes it. Floci's DNS server answers the name
  with the instance's address while it runs, and with no address while it is stopped. The answer lives five seconds,
  as "Aurora DNS zones use a short TTL of five seconds" (AWS Knowledge Center), the zone an account's instance and
  cluster names in a Region share. In the China Regions the name ends in `amazonaws.com.cn`: AWS publishes no China
  example, so that shape is Floci's reading.
- A relay container at the address forwards each connection to the instance's auth proxy, so IAM authentication,
  TLS and the master login work as they do on the proxy port. The relay is on the VPC's network and on RDS's Docker
  network (`FLOCI_SERVICES_RDS_DOCKER_NETWORK`, else `FLOCI_DOCKER_NETWORK`, else Floci's own), and reaches
  Floci there: with Floci in a container, at its address on that network, which Floci is on as RDS's database
  containers need it to be. IAM authentication tokens bind to the name and port,
  and the managed master-user secret carries them.
- The relay tells the proxy which client a connection comes from, so a client of the endpoint is let in or refused by
  its own VPC, as one that dials the proxy port is; see
  [Who reaches a resource in a VPC](ec2.md#who-reaches-a-resource-in-a-vpc). Where the proxy can't tell the relay from
  other clients, the endpoint lets in whoever reaches the relay: with Floci running natively on Docker Desktop, or
  natively on Linux with a `FLOCI_DOCKER_HOST_OVERRIDE`.
- The relay gets the routes of its subnet's route table, as an EC2 instance does
  (`FLOCI_SERVICES_EC2_VPC_ROUTE_PROGRAMMING`, on by default), and again whenever a route or an association of its
  VPC changes, or a router its routes go through does, so a client in a peered VPC, or one behind a transit gateway,
  reaches the endpoint.
- A stop removes the relay and a start serves the instance again at the address it had; a restart of Floci does the
  same. A `ModifyDBInstance` that names another `DBSubnetGroupName` serves the instance in a subnet of that group;
  a running instance keeps its old address until the new subnet serves it, and keeps it when that subnet has no
  address to give, until the next start, restart of Floci or backend retry makes the move.
  After a blue/green switchover the new production instance answers on the blue name and address.
- While a relay holds an address, `DeleteSubnet` and `DeleteVpc` refuse to remove its subnet and VPC, as they do for
  a subnet a network interface is in.
- Each instance of an Aurora DB cluster is served the same way, at its own address, on the cluster's `Port` or its
  engine's default: the API reference says an Aurora instance's port "is managed by the cluster", so a `Port` given
  to `CreateDBInstance` for a cluster's instance is not used. Two clusters can both serve 5432. A cluster restored
  from a snapshot without a `Port` of its own serves the port the snapshot reports, as the API reference gives that
  default. `StopDBCluster` removes the instances' relays and `StartDBCluster` serves them again. A Multi-AZ DB
  cluster, whose instances Floci does not create, and an Aurora Serverless v1 cluster (`EngineMode` `serverless`),
  which has none, keep the proxy endpoint, where their database is reached.
- `DescribeDBClusters` and `DescribeDBClusterEndpoints` report the names the Aurora user guide gives a cluster's
  endpoints, `<cluster>.cluster-<identifier>.<region>.rds.amazonaws.com` for the cluster endpoint,
  `<cluster>.cluster-ro-<identifier>...` for the reader endpoint and `<endpoint>.cluster-custom-<identifier>...` for
  a custom endpoint. They resolve to the cluster's instances as Aurora points them: the cluster endpoint to the
  writer, so a `FailoverDBCluster` moves it to the new writer; the reader endpoint to one of the other instances, or
  to the writer when none of them is served; and a custom endpoint to one of the instances it holds (its static
  members, or every instance it does not exclude, without the writer for a `READER` endpoint), picked at random, as
  Aurora's DNS does. A name with no instance served behind it resolves to no address, as does a custom endpoint whose
  static members have all been deleted. So does a cluster with no instance yet, as on AWS: "Until you create the
  primary DB instance, the DB cluster endpoints remain in the Creating status" (Aurora user guide). An IAM authentication token
  generated for any of a cluster's names is good at each of its instances, as is one for the instance's own name.
- A DB proxy's default endpoint is served at its own address in the first of the proxy's `VpcSubnetIds`, under the
  name RDS gives it, `<proxy>.proxy-<identifier>.<region>.rds.amazonaws.com`, and each endpoint added to it at its
  own address in the first of its own `VpcSubnetIds`, which may be in another VPC, under
  `<endpoint>.endpoint.proxy-<identifier>...` (the CLI reference's examples). Each serves the proxy's engine family's
  port, as "all proxies listen on port 5432 for PostgreSQL" and "on port 3306 for MySQL" (RDS user guide), and
  1433 for SQL Server, which the guide does not name, so two proxies can both serve 5432; the proxy's own listener
  takes a free port in the proxy range. `DescribeDBProxies` and `DescribeDBProxyEndpoints` report the names, which
  resolve as soon as the proxy or endpoint exists; connections reach the target once one is registered. An IAM
  authentication token generated for any of the proxy's endpoints is good at the proxy, a renamed endpoint answers
  by its new name, and deleting an endpoint or the proxy removes its names and relays. A relay Docker does not
  confirm removed stays, holding its address and keeping the port it forwards to from other databases, until Floci
  stops or restarts; so does one a restart with the setting off cannot remove, though the proxy leaves its VPC. A
  `READ_ONLY` endpoint reaches the proxy's one target, as the default endpoint does.
- A `DeleteDBInstance` whose relays Docker does not confirm removed, its current one or one a subnet move left,
  fails, and the instance keeps its proxy port, so a relay never forwards to another database; a retry removes them.
  A `StopDBInstance` stops all the same, and the next start, a delete or a restart removes the relay. Until a relay
  is confirmed removed, no other database is given the proxy port it forwards to, and one a restart cannot remove
  keeps its address and its subnet in use.

The address is on the VPC's Docker network, so the containers Floci runs in that VPC (EC2 instances, ECS tasks,
Lambda functions, EKS pods) reach it, and so does a host whose container addresses are routable, such as Linux. They
resolve the name through Floci's DNS server. A client that cannot reach the address, such as one on a Docker Desktop
host, still connects through the proxy port, which keeps listening in the proxy range; its IAM token is generated for
the name and port `DescribeDBInstances` reports.

The name resolves to the private address alone: `PubliclyAccessible` changes nothing, and the address is IPv4 only.
A state reset removes the relays with the instances and proxies, and the cluster names with the clusters.

The setting needs Docker-backed VPC networks (`FLOCI_SERVICES_EC2_VPC_NETWORKS_ENABLED`, on by default) and does
nothing in mock mode. The relay runs EC2's socat image (`FLOCI_SERVICES_EC2_SOCAT_IMAGE`). An instance's VPC security
groups do not filter traffic to its address, even with security-group enforcement on, nor do a DB proxy's or its
endpoints'. A proxy endpoint is served over IPv4 whatever its `EndpointNetworkType`.

## Modifying a DB instance

`ModifyDBInstance` applies `DBInstanceClass` and `AllocatedStorage`, and
`DescribeDBInstances` reports the new values. Members the request leaves out keep their current
value, so a partial modify does not reset anything.

`AllocatedStorage` follows the AWS rules for the member:

- A size smaller than the current one fails with `InvalidParameterCombination`. RDS storage never
  shrinks.
- On PostgreSQL, MySQL and MariaDB, an increase of less than 10% is rounded up to 10% greater
  rather than refused, which is what AWS does. SQL Server takes the size it is given.
- The same size is not a change and is left alone.

Standalone container-backed instances support minor `EngineVersion` upgrades when the default
image follows the requested version. Floci stops the proxy and database container, starts the new
engine image on the same storage volume, and rebinds the existing endpoint. It reports `available`
only after both the new backend and proxy have started. A failed restart reports `failed` and
retains the storage volume.

Major upgrades and downgrades fail with `InvalidParameterCombination` before any settings change.
PostgreSQL 10 and later use the leading component as the major version; older PostgreSQL releases,
MySQL, and MariaDB use the first two components. Existing databases need a migration for a major
upgrade, which Floci does not perform. `AllowMajorVersionUpgrade` does not bypass this limitation.
Custom image overrides and SQL Server do not map `EngineVersion` to a new image, so their version
changes are also refused. The members of a cluster are [upgraded with it](#engine-version-of-a-db-cluster). Repeating the
current version is allowed alongside other changes without restarting the database.

A standalone instance created while Docker is unavailable may change its version before its first
backend startup when its image follows the requested version. Its eventual container uses the
updated version. Floci persists this never-started
state, and protects the version before attempting to initialize the database, including when a later
proxy startup fails. Existing databases remain protected against major changes after a reboot,
storage reload, or lost container. Older records without this state are treated as existing databases.

In mock mode (`FLOCI_SERVICES_RDS_MOCK=true`), `EngineVersion` updates the instance metadata.
A minor upgrade is accepted on its own. A different major version needs
`AllowMajorVersionUpgrade`, without which the request fails with `InvalidParameterCombination`.
Major versions are compared on the leading version component, so a MySQL 8.0 to 8.4 upgrade reads
as a minor one here while AWS treats it as major.

A refused member fails the whole request: a modify that carries a new `DBInstanceClass` alongside a
shrinking `AllocatedStorage` returns `InvalidParameterCombination` and leaves the class as it was,
so a read-back never reports a value the request did not get.

Accepted changes apply immediately. AWS defers a class, storage or engine-version change to the
preferred maintenance window unless `ApplyImmediately` is set, and reports it under
`PendingModifiedValues` until then. Floci runs no maintenance window and does not model
`PendingModifiedValues`, so it applies accepted changes as soon as the request lands whatever
`ApplyImmediately` says.

For standalone, non-Aurora instances with instance-owned storage, `CreateDBInstance` and
`ModifyDBInstance` retain the `StorageType` values `gp2`, `gp3`, `io1` and `io2`. A modify
that omits the member leaves it unchanged; a request naming another type is
refused with `StorageTypeNotSupported` before the instance is created or changed. Describe and
modification responses report the stored value, and valid-modification discovery lists these four
supported types. Aurora and cluster-member instance overrides remain ignored because their
storage belongs to the cluster. Snapshots and their copies retain the type, with the `Iops` and the
`StorageThroughput` of their instance. It also survives persistent, hybrid and WAL storage
reloads. Legacy records without the member retain the existing `gp2` fallback.

`RestoreDBInstanceFromDBSnapshot`, `RestoreDBInstanceToPointInTime` and `CreateDBInstanceReadReplica` make an
instance with the `AllocatedStorage`, `StorageType`, `Iops` and `StorageThroughput` they are given, and so does a stack's
DB instance that names such a source. A member left out is the source's, its `Iops` and throughput where the resulting
type carries them as the source's does. As the
[API reference](https://docs.aws.amazon.com/AmazonRDS/latest/APIReference/API_RestoreDBInstanceFromDBSnapshot.html)
has it, `Iops` without a type makes io1, and an `Iops` of 0 storage without provisioned IOPS. AWS says to allocate enough
storage for the restore to succeed and not how it answers a request that does not; Floci makes the instance with
the size asked for, a smaller one than the source's included. The snapshot of a cluster has no storage type or IOPS to
give. The `DBName` of a `RestoreDBInstanceFromDBSnapshot` is not used: AWS takes it for Oracle and SQL Server only.

Storage type changes apply immediately to control-plane metadata; the backing container volume's
performance is unchanged. `Iops` and `StorageThroughput` are stored from Create and
Modify and described for the storage types that carry them (`Iops` on io1, io2 and gp3, throughput on gp3);
every other type reports `StorageThroughput` as `0`; a gp3 instance that named neither reports the
[gp3 baseline](https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/CHAP_Storage.html#gp3-storage).
`Iops` on a type without provisioned IOPS (`Iops=0` is allowed) and `StorageThroughput` on any type but gp3 are
refused with `InvalidParameterCombination`; a create that names `Iops` and no type defaults to io1.
Omitted create requests retain Floci's existing `gp2` default, which differs from the current
[AWS create default](https://docs.aws.amazon.com/AmazonRDS/latest/APIReference/API_CreateDBInstance.html).
Floci's snapshot and point-in-time copies inherit the source type when the request omits it and `Iops`, rather
than applying the [AWS restore default](https://docs.aws.amazon.com/AmazonRDS/latest/APIReference/API_RestoreDBInstanceFromDBSnapshot.html).
Floci does not enforce every engine-specific storage allocation, IOPS range or ratio, or regional
storage-type availability. Magnetic `standard` storage is refused.

### Settings of some engines

| Setting | What Floci does with it |
|---|---|
| `DedicatedLogVolume` | Stored and described. It needs `io1` or `io2` storage and a [version that has it](https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/USER_PIOPS.dlv.html) of MariaDB, MySQL or PostgreSQL. Snapshots, read replicas and restores have the value of their source unless the request gives one, and a copy with other storage has none. The transaction log stays on the container's one volume |
| `CharacterSetName` | The server collation of a SQL Server instance, applied when its container is first started. Without one it is `SQL_Latin1_General_CP1_CI_AS`. Other engines ignore it |
| `Timezone` | The time zone of a SQL Server instance by its Windows name, applied to its container. Other engines refuse it |
| `ProcessorFeatures`, `UseDefaultProcessorFeatures` | Checked for the class, stored and described for SQL Server Standard, Enterprise and Web. The container's processors stay as they are. An instance with features of its own changes its class only with one of the two |
| `AdditionalStorageVolumes` | Up to three volumes of SQL Server Standard or Enterprise, `rdsdbdata2` to `rdsdbdata4`, of 20 to 65536 GiB of gp3 or io2. A modify adds, changes or (`SetForDelete`) deletes one. They are described and not mounted in the container |

The collations, time zones and processor features are those of the
[RDS user guide](https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/CHAP_SQLServer.html), and
`DescribeDBEngineVersions` lists the first two with `ListSupportedCharacterSets` and `ListSupportedTimezones`. What an
engine, version or class does not take is refused with `InvalidParameterCombination`, a value nobody has with
`InvalidParameterValue`, before the instance is created or changed. A volume given no size gets 20 GiB, and one given no
type gp3. AWS documents neither of the two, nor the wording of these refusals.

### Storage autoscaling threshold changes

For standalone instances with instance-owned storage, `ModifyDBInstance` checks an explicit
`MaxAllocatedStorage` against the current allocation. The threshold must be at least 10% higher,
except that a value equal to the current allocation retains the existing disable handling.
For example, with 20 GiB allocated, maxima of 19 or 21 GiB are refused and 22 GiB meets this
minimum. Explicit zero and negative maxima are also refused. Rejection occurs before any settings
in the request change, including backup retention and allocation. An omitted maximum retains its
stored value without rechecking historical state.

The check uses the current allocation even when the request also changes storage. AWS applies
threshold changes immediately while storage changes can wait for maintenance. Floci's existing
immediate storage-change behavior remains; this is not a live AWS combined-growth capture or a
complete check of all combined-update constraints.

Aurora/cluster members and RDS Custom remain outside this check. Engine/class upper limits,
IOPS ratios and create/restore/replica constraints remain separate. The chosen HTTP 400
`InvalidParameterCombination` follows the adjacent allocated-storage refusal precedent. The
message follows the guide's example, `Invalid max storage size for {engine_name}`; neither is
claimed as an independently captured, universal live AWS maximum-error response.


## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

# Create a PostgreSQL instance
aws rds create-db-instance \
  --db-instance-identifier mypostgres \
  --db-instance-class db.t3.micro \
  --engine postgres \
  --master-username admin \
  --master-user-password secret123 \
  --allocated-storage 20 \
  --endpoint-url $AWS_ENDPOINT_URL

# Get connection details
aws rds describe-db-instances \
  --db-instance-identifier mypostgres \
  --query 'DBInstances[0].Endpoint' \
  --endpoint-url $AWS_ENDPOINT_URL

# Connect with psql (use the port returned above)
psql -h localhost -p 7001 -U admin

# Create a MySQL instance
aws rds create-db-instance \
  --db-instance-identifier mymysql \
  --db-instance-class db.t3.micro \
  --engine mysql \
  --master-username root \
  --master-user-password secret123 \
  --allocated-storage 20 \
  --endpoint-url $AWS_ENDPOINT_URL

# Connect with mysql client
mysql -h 127.0.0.1 -P 7002 -u root -psecret123
```

## Supported Engines

| Engine | Default image |
|---|---|
| `postgres` | `postgres:16-alpine` |
| `mysql` | `mysql:8.0` |
| `mariadb` | `mariadb:11` |

`CreateDBInstance` and `CreateDBCluster` need an `Engine`, as on AWS, and return `MissingParameter` without one. So does
a stack's `AWS::RDS::DBInstance` or `AWS::RDS::DBCluster` that makes a new database rather than a copy.

Override the image per-instance with the `--engine-version` flag or globally via environment variables.
Aurora MySQL versions such as `8.0.mysql_aurora.3.08.0` use the MySQL version in front, so that example runs `mysql:8.0`.

## Parameter groups

A MySQL or MariaDB database runs with its parameter group: an Aurora MySQL cluster with its DB
cluster parameter group, with the writer instance's DB parameter group on top (so an
instance-level value such as `max_connections` wins, as on AWS), and a standalone instance with
its DB parameter group. Floci passes each override to the server when it starts the database
container, so a value set in the group is the engine's value; creating a cluster's writer restarts
the cluster's container when the writer's group changes anything. A later change to a group, or a
new `DBClusterParameterGroupName` on `ModifyDBCluster` or `DBParameterGroupName` on
`ModifyDBInstance`, takes effect the next time the container starts: `RebootDBInstance` on the
writer or on a standalone instance, a stop and start, or a Floci restart. A cluster's members share
one database, so rebooting the writer restarts it for every member, and a reader's own DB
parameter group is not applied. `time_zone` is passed as `--default-time-zone`, and Aurora's
`binlog_format` of `OFF` turns binary logging off. A parameter the server does not know, such as
one only Aurora has, is skipped with a warning in the database log. A formula value such as
`{DBInstanceClassMemory*3/4}` keeps the server's default, and so do `port`, `bind_address`,
`socket`, `datadir` and `skip_networking`, which Floci needs to reach the database, and
`require_secure_transport` and `skip_grant_tables`, which would lock out Floci's proxy (it talks
to the server without TLS). When the server refuses a value and stops, the instance, or every
member of the cluster, reports `incompatible-parameters` and Floci logs the server's error; correct
the group and reboot to start it again. A PostgreSQL or Aurora PostgreSQL database takes two values
from its groups. `rds.logical_replication` of `1`, layered and applied the same way, starts the
server with `wal_level=logical`, as on RDS. `rds.force_ssl` is described below. Its other parameter
group values, and those of SQL Server, are not applied yet.

With `rds.force_ssl` set to `1` in a PostgreSQL instance's DB parameter group, or in an Aurora
PostgreSQL cluster's DB cluster parameter group, the auth proxy refuses a connection that does not
negotiate TLS, as AWS does, with `FATAL: no pg_hba.conf entry for host "...", user "...",
database "...", no encryption` (SQLSTATE `28000`). The value is read for each new connection, so
a change to the group applies without a reboot, as the parameter is dynamic on AWS. Floci keeps no
pending-reboot state, so a change made with `ApplyMethod=pending-reboot`, or a newly associated
group, also applies from the next connection, where AWS waits for a reboot. An Aurora cluster and
its members read the value from the DB cluster parameter group only. Floci's
default parameter groups hold no values, so a database without the override accepts plaintext
connections even where AWS's default groups set `rds.force_ssl` to `1`: RDS for PostgreSQL 15 and
later, and Aurora PostgreSQL 17 and later (Aurora PostgreSQL 16 and earlier default to `0`).

## Option Groups

Option groups are metadata: Floci stores the options you add, returns them on the wire, and
attaches a group to a DB instance, but it does not install the underlying engine feature in the
container.

As on AWS, every engine has an implicit `default:<engine>-<major version>` group that
`DescribeOptionGroups` returns even when you have created none. Floci ships the defaults for the
engines it can run (`postgres 13`–`18`, `mysql 8.0`/`8.4`, `mariadb 10.11`/`11.2`/`11.4`), so an
instance created without `--option-group-name` reports the matching default. Default groups can't
be modified, deleted, or tagged.

`CreateOptionGroup` accepts any `EngineName` AWS accepts — including `oracle-*`, `sqlserver-*`,
and `db2-*` — so a Terraform `aws_db_option_group` for an engine Floci cannot start still applies.
Attaching one to a DB instance requires the group's engine and major engine version to match the
instance, as on AWS: a `mysql 8.0` group can't be attached to a `mysql 8.4` instance. A mismatch
fails with `InvalidParameterCombination`.

```bash
aws rds create-option-group \
  --option-group-name my-og \
  --engine-name mysql \
  --major-engine-version 8.0 \
  --option-group-description "MySQL options" \
  --endpoint-url $AWS_ENDPOINT_URL

aws rds modify-option-group \
  --option-group-name my-og \
  --options OptionName=MEMCACHED,Port=11211 \
  --apply-immediately \
  --endpoint-url $AWS_ENDPOINT_URL

aws rds describe-option-groups \
  --engine-name mysql \
  --endpoint-url $AWS_ENDPOINT_URL
```

Deleting a group that is still attached to a DB instance fails with
`InvalidOptionGroupStateFault`, matching AWS.

A CloudFormation stack makes the group with `AWS::RDS::OptionGroup`; `Ref` is its name, in lower
case. An update sends the options the template gained or changed and removes the ones it dropped,
and leaves options and tags added outside the stack alone. A setting dropped from an option that
stays keeps its value, as `ModifyOptionGroup` has no way to unset one. A change to the engine, its
major version, the description or the name replaces the group. With
[IAM enforcement](iam.md) on, an option added or changed with an `IAM_ROLE_ARN` setting needs
`iam:PassRole` on that role, as `ModifyOptionGroup` does: of the stack's execution role, or of whoever
runs the operation when it has none. It is checked before the group is created or changed.

Known gaps, all deliberate:

| Behavior | Status |
|---|---|
| `DescribeOptionGroupOptions` | Not implemented: the per-engine option catalog is not modeled |
| `OptionGroupQuotaExceededFault` (AWS caps an account at 20 groups) | Not enforced — capping a local emulator would only get in a test's way |
| `OptionSetting` metadata (`DataType`, `ApplyType`, `AllowedValues`, `DefaultValue`, `Description`) | Omitted — it would require the per-engine option catalog `DescribeOptionGroupOptions` serves |
| `MaxRecords` / `Marker` pagination | Every matching option group is returned in one page, with no `Marker` |

## Pagination

`DescribeDBInstances`, `DescribeDBClusters`, `DescribeDBSubnetGroups`,
`DescribeDBParameterGroups`, `DescribeDBClusterParameterGroups`, `DescribeDBParameters`,
`DescribeDBClusterParameters`, `DescribeOrderableDBInstanceOptions` and `DescribeOptionGroups`
return all matching results without a `Marker`. These handlers do not yet split results by
`MaxRecords` or resume from `Marker`. An absent marker ends pagination, including for an empty
result; an empty marker string must not be used as a continuation token.

`DescribeDBClusterParameterGroups` supports `MaxRecords` pagination and returns a
non-empty `Marker` only when another page is available.

## Read replicas

`CreateDBInstanceReadReplica` creates a standalone instance with its own container and endpoint.
As on AWS it inherits the source's engine, version, credentials and database name and, unless the
request overrides them, the instance class, storage and minor version upgrade setting. `Port` is taken
as `CreateDBInstance` takes it. A replica
in the source's region also inherits the source's parameter group, option group, subnet group and
security groups; a replica in another region (source given by ARN, `--region` set to the
destination) gets that region's defaults. It has the source's encryption and [KMS key](#kms-keys) unless `KmsKeyId`
names a key, under which the replica of an unencrypted DB instance is encrypted too. An unencrypted Multi-AZ DB cluster,
or a DB instance in another region that is not encrypted, takes no `KmsKeyId`, and an encrypted source in another region
needs one: a request that does otherwise is refused with `InvalidParameterCombination`. IAM authentication and `CopyTagsToSnapshot` are off unless requested. The replica starts with `BackupRetentionPeriod` 0. Both ends report the link
the way `DescribeDBInstances` does: the replica carries `ReadReplicaSourceDBInstanceIdentifier`
and a `StatusInfos` entry of type `read replication`, the source lists it under
`ReadReplicaDBInstanceIdentifiers`; within a region the link is the identifier, across regions
it is the ARN. A `DBSubnetGroupName` with a source given by plain identifier is refused with
`DBSubnetGroupNotAllowedFault`, as on AWS.

`SourceDBClusterIdentifier` makes the replica from a Multi-AZ DB cluster of the same region, one of engine
`postgres`, `mysql` or `mariadb`, by identifier or ARN. It takes `DBClusterInstanceClass`, storage and the rest from
the cluster, but the default parameter group, and a `DBSubnetGroupName` may be given. The replica carries
`ReadReplicaSourceDBClusterIdentifier` and the cluster lists it under `ReadReplicaIdentifiers`. An Aurora cluster is
refused with `InvalidParameterValue`, and one that isn't available or has no automated backups with
`InvalidDBClusterStateFault`.

The replica's database is initialised from a dump of the source taken when the replica is
created, the same mechanism `CreateDBSnapshot` and `RestoreDBInstanceFromDBSnapshot` use, so it
holds the source's data as of that moment. Writes made to the source afterwards are not streamed to
the replica. PostgreSQL, MySQL and MariaDB sources are accepted; other engines are refused with
`InvalidDBInstanceState`. A source with automated backups
off (`BackupRetentionPeriod` 0) is refused with the same error AWS uses.

`PromoteReadReplica` clears the link on both ends, sets the requested `BackupRetentionPeriod`
(one day when omitted) and `PreferredBackupWindow`, and reboots the instance as AWS does, so open
connections drop while the container, endpoint and data stay. Deleting a source promotes its
same-region replicas, a cluster's too; a cross-region replica keeps its link with the replication status
`terminated` until it is promoted or deleted, which is what AWS does for PostgreSQL. Deleting a
replica drops it from its source's list.

### Read replica clusters

`CreateDBCluster` with a `ReplicationSourceIdentifier` makes the cluster a read replica of the DB instance or DB cluster
of that ARN. It takes the credentials and the database of its source and starts with a dump of the source's data, taken
when it is created. Writes made to the source afterwards are not streamed to it, and it accepts writes itself. The
replica reports `ReplicationSourceIdentifier`. The source lists it, an instance under `ReadReplicaDBClusterIdentifiers`
and a cluster under `ReadReplicaIdentifiers`.

| Source | What it needs |
|---|---|
| RDS for MySQL instance | automated backups, a master password that Secrets Manager doesn't manage, and no Aurora replica or cross-Region replica yet |
| RDS for PostgreSQL instance | the same but for the password, and the Region of the replica |
| Aurora MySQL cluster | a writer instance, and `binlog_format` set in its DB cluster parameter group |
| Aurora PostgreSQL cluster | to be available |

- The engine of the replica is the Aurora edition of the source's. An Aurora MySQL replica has the MySQL version of
  its source or a later one, an Aurora PostgreSQL replica one of the same major version.
- `MasterUsername`, `MasterUserPassword`, `DatabaseName` and `GlobalClusterIdentifier` beside the source are refused
  with `InvalidParameterCombination`. An encrypted source needs `StorageEncrypted`, and in another Region a `KmsKeyId`.
- `PromoteReadReplicaDBCluster` clears the link on both ends. The data, the endpoints and the instances stay. A cluster
  that is no read replica is refused with `InvalidDBClusterStateFault`.
- The last instance of an Aurora cluster that is a read replica of another cluster is not deleted before the promotion.
  Deleting the source leaves its replica clusters standalone.
- An instance with a replica cluster is not stopped and keeps its automated backups. A cluster with a replica in another
  Region is not stopped.

## Blue/Green deployments

`CreateBlueGreenDeployment` takes a PostgreSQL, MySQL or MariaDB DB instance by ARN as `Source`
and creates its green copy, named `<source>-green-<suffix>`. The green instance inherits the
blue one's settings and tags, with `TargetEngineVersion`, `TargetDBParameterGroupName`,
`TargetDBInstanceClass`, `TargetAllocatedStorage` and `TargetStorageType` applied. Without
`TargetDBParameterGroupName` it keeps the blue parameter group when the engine version stays in the
same family, and gets the default group of the new family on a major upgrade. Both instances report
the link in `DescribeDBInstances` as a read replica pair. The green database is initialised from a
dump of the blue one taken at creation, the mechanism snapshots use, so it holds the blue data as
of that moment; writes made to blue afterwards are not streamed to it.

Creation finishes before the response, so the deployment is reported `AVAILABLE` straight away
with its `SwitchoverDetails` and `Tasks`. As on AWS, a source needs automated backups on
(`InvalidDBInstanceState` otherwise), a lower `TargetEngineVersion` is refused, and an instance can
be in one deployment at a time. Floci refuses with `SourceDatabaseNotSupportedFault` an instance
that belongs to a cluster, is a read replica or has read replicas, keeps its master password in
Secrets Manager, or is a DB proxy target, and refuses a DB cluster source with
`SourceClusterNotSupportedFault`. `TargetIops`, `TargetStorageThroughput` and
`UpgradeTargetStorageConfig` are accepted and not applied, as `CreateDBInstance` treats IOPS.

`SwitchoverBlueGreenDeployment` requires the deployment to be `AVAILABLE` and both instances
available. Green takes the blue identifier, ARN, endpoint and tags, so clients that connect to the
blue endpoint reach the new database without a change. Blue is renamed `<name>-old<n>`, moves to
the endpoint green had, and keeps running. The deployment ends `SWITCHOVER_COMPLETED`, with
`Source` naming the old instance and `Target` the new production one. The switchover completes
before the response; `SwitchoverTimeout` is checked against the 30 to 3600 second range and has
nothing else to bound. The old instance is not made read only.

Before switchover, a deployment whose blue or green instance has been deleted, or whose green
instance was promoted, reports `INVALID_CONFIGURATION` and can no longer be switched over. An instance created later
under the name of a deleted one
[isn't part of the deployment](https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/blue-green-deployments-considerations.html),
so `DeleteTarget` leaves it alone; one that is [renamed](#renaming) stays part of it.
`DeleteBlueGreenDeployment` deletes the green instance too with `DeleteTarget`, which is refused
after switchover; without it the green instance is kept as a standalone instance. The blue
instance is never touched. A deployment is tagged through its
`arn:aws:rds:<region>:<account>:deployment:<identifier>` ARN.

### Permissions for a Blue/Green deployment

With [IAM enforcement](iam.md#iam-enforcement-mode) on, each operation needs what the user guide
[lists for it](https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/blue-green-deployments-authorizing-access.html)
beside its own action:

| Operation | Needs | On |
|---|---|---|
| `CreateBlueGreenDeployment` | `rds:CreateDBInstanceReadReplica` | The instance `Source` names, and `db:*` |
| `CreateBlueGreenDeployment` | `rds:AddTagsToResource` | `db:*` |
| `SwitchoverBlueGreenDeployment` | `rds:ModifyDBInstance` | The green and the blue instance, as both are renamed |
| `SwitchoverBlueGreenDeployment` | `rds:PromoteReadReplica` | The green instance |
| `DeleteBlueGreenDeployment` | `rds:DeleteDBInstance` | The instance the deployment has as its `Target` |

`db:*` stands for the green instance before it has its name. As the guide says, "policies can't contain partial resource
name patterns such as my-db-prefix-*. Only wildcards (*) are supported", so a policy that names `db:orders-*` allows no
create, and neither does one that asks for a tag of the resource (`aws:ResourceTag`), as there is no instance yet that
has one. The instances of a deployment that exists are checked by their ARNs and with their tags. A delete needs its
action with and without `DeleteTarget`, and after a switchover too, when `Target` is the production instance: the guide
makes no exception. The guide names the actions; on which of the instances each is checked is Floci's reading of what
the operation does to them.

Floci refuses a DB cluster or a global cluster as `Source`. Such a create is still checked first, on `*`, for the
actions the Aurora user guide
[lists for it](https://docs.aws.amazon.com/AmazonRDS/latest/AuroraUserGuide/blue-green-deployments-authorizing-access.html):
`rds:CreateDBCluster`, `rds:CreateDBClusterEndpoint` and `rds:CreateDBInstance`.

## Engine catalogue

`DescribeDBEngineVersions` and `DescribeOrderableDBInstanceOptions` read one curated catalogue: a
representative version for each major version Floci knows through its managed parameter and option
groups (PostgreSQL 13 to 18, MySQL 8.0 and 8.4, MariaDB 10.11, 11.2 and 11.4, SQL Server Standard 15,
Aurora PostgreSQL 15 to 17 and Aurora MySQL 8.0). It is not AWS's full version list. Each version
reports the parameter group family the create path computes for it, its major version and its upgrade
targets (the engine's later versions, with `IsMajorVersionUpgrade` set across a major version). Each
engine's default is the version a create request that names none gets (instances, clusters and global
clusters alike), so `DefaultOnly` agrees with what Floci builds; for Aurora MySQL that is
`8.0.mysql_aurora.3.05.2`. Each version also reports what Floci supports for it: `SupportsReadReplica`
for PostgreSQL only, `SupportsGlobalDatabases` for the two Aurora engines, and `SupportsParallelQuery`
and `SupportsBabelfish` as false. `ExportableLogTypes` and `SupportedFeatureNames` list the engine's
documented log types and IAM role feature names. `EngineVersion` takes an exact version or a major version such as `16`, and the
documented filters (`db-parameter-group-family`, `engine`, `engine-mode`, `engine-version`, `status`)
apply. Every version is `available`, so `IncludeAll` changes nothing.

`DescribeEngineDefaultParameters` and `DescribeEngineDefaultClusterParameters` accept a family from the
catalogue (`InvalidParameterValue` otherwise) and return an empty parameter list, consistent with
`DescribeDBParameters` on a default group, which lists only values set on the group.
`DescribeValidDBInstanceModifications` reports the instance's storage type and the sizes `ModifyDBInstance`
stores as asked: the current size, and from the smallest real increase up to the engine's maximum (16384
GiB for SQL Server, 65536 GiB otherwise). Storage only grows, and for PostgreSQL, MySQL and MariaDB an
increase under 10% is rounded up to 10%, so at 40 GiB the second range starts at 44. An Aurora instance
has no storage of its own to modify, so its list is empty. `DescribeOrderableDBInstanceOptions` matches
`EngineVersion` exactly or as a major version prefix, so `8.0` finds the MySQL `8.0.36` rows.

## Cluster endpoints

`CreateDBClusterEndpoint` adds an Aurora custom endpoint to an available cluster. As the Aurora user
guide describes, its type is `READER` or `ANY` (case-insensitive, as the CLI sends it), it holds either
a static list or an exclusion list of the cluster's instances but not both
(`InvalidParameterCombination`), and a `READER` endpoint cannot list the writer. A member that is not
an instance of the cluster is `DBInstanceNotFound`. The identifier follows the RDS identifier rules
(at most 63 characters), is stored lower case and is unique in the Region
(`DBClusterEndpointAlreadyExistsFault`); a cluster holds at most five custom endpoints
(`DBClusterEndpointQuotaExceededFault`). The endpoint's ARN,
`arn:aws:rds:<region>:<account>:cluster-endpoint:<id>`, works with the tagging actions.

`DescribeDBClusterEndpoints` lists each cluster's built-in `WRITER` and `READER` endpoints followed by
its custom endpoints, narrowed by `DBClusterIdentifier`, `DBClusterEndpointIdentifier` and the filters
`db-cluster-endpoint-type`, `db-cluster-endpoint-custom-type`, `db-cluster-endpoint-id` and
`db-cluster-endpoint-status`. `ModifyDBClusterEndpoint` changes the type or replaces the member list
(giving static members clears the exclusion list, and the other way round). Deleting a cluster deletes
its custom endpoints, and a deleted instance drops out of the lists that name it.

A `READER` endpoint leaves out the cluster's current writer, so after a failover the promoted
instance no longer shows among its members, as Aurora adjusts `READER` membership. Member names match
the cluster's instances regardless of case and are stored as the cluster spells them.

Outside [Endpoints in a VPC](#endpoints-in-a-vpc), custom endpoints are modelled, not routed: a custom
endpoint reports the cluster's own endpoint host (read from the cluster each time, so it follows a
restart onto another proxy port), so it is reachable, but connections through it go where the
cluster endpoint sends them rather than being spread across the chosen members. With endpoints in
their VPC, a custom endpoint has its own name, which resolves to the instances it holds.

## Data API endpoint

`EnableHttpEndpoint` and `DisableHttpEndpoint` turn a cluster's Data API endpoint on and off by the
cluster's ARN, and `DescribeDBClusters` reports it as `HttpEndpointEnabled`. `CreateDBCluster` and
`ModifyDBCluster` take `EnableHttpEndpoint` too, as does the `AWS::RDS::DBCluster` CloudFormation
property, so Terraform's `enable_http_endpoint` and CDK's `enableDataApi` read back what they set.

The Data API is offered for Aurora PostgreSQL and Aurora MySQL clusters, so turning it on for any
other engine is `InvalidParameterCombination` (a create checks before the cluster exists); turning
it off is always accepted. An ARN that names no cluster in the caller's account and Region is
`ResourceNotFoundFault`, and a cluster that is not available is `InvalidResourceStateFault`. The flag
is recorded and reported only: the Data API (`rds-data`) does not refuse a cluster with it off.

## Log files

`DescribeDBLogFiles` and `DownloadDBLogFilePortion` read an instance's log from its database
container (`docker logs`, the most recent 100,000 lines), cut into files the way RDS names them: PostgreSQL rotates hourly into
`error/postgresql.log.YYYY-MM-DD-HH` (UTC), MySQL and MariaDB keep `error/mysql-error.log`, and SQL
Server keeps `log/ERROR`. An Aurora member reads its cluster's container. `LastWritten` is the time
Docker recorded for the file's last line, and `Size` the bytes of its lines.

`DescribeDBLogFiles` takes `FilenameContains`, `FileLastWritten` (files written at or after it) and
`FileSize` (files larger than it), and pages by `MaxRecords` / `Marker`. `DownloadDBLogFilePortion`
follows the API reference: without a `Marker` it returns the most recent `NumberOfLines` lines (the
whole file, up to 10000 lines, without either), `Marker` `0` starts at the first line, and the
returned `Marker` continues until `AdditionalDataPending` is false. A block stops at 1 MB, and a
single line longer than that is cut at 1 MB, as the API reference says the block is truncated.
Control characters XML cannot carry (a terminal colour code) come back as U+FFFD.

An instance that is not available, or whose database container cannot be found or started, is
`DBInstanceNotReady`, and an unknown file name `DBLogFileNotFoundFault`. Negative `FileSize`,
`FileLastWritten` or `Marker` values are `InvalidParameterValue`. In mock RDS mode there is no container, so an instance has no log files.

## IAM role associations

`AddRoleToDBCluster` and `AddRoleToDBInstance` associate an IAM role with an available cluster or
instance, and `DescribeDBClusters` / `DescribeDBInstances` report it in `AssociatedRoles` with status
`ACTIVE` straight away. `CreateDBCluster` accepts `AssociatedRoles` too: a list that names a role twice,
or has an entry without a `RoleArn`, refuses the create before any cluster exists, and the roles are
associated in one step, so a create that fails leaves no cluster behind.

`FeatureName` (such as `s3Import`, `s3Export` or `Lambda`) is optional for a cluster and required for an
instance. A role is associated at most once per cluster (`DBClusterRoleAlreadyExists`, which covers
the role ARN only, so two roles may share a feature), and a role or a feature at most once per instance
(`DBInstanceRoleAlreadyExists`, documented as "The specified RoleArn or FeatureName value is already
associated"). `RemoveRoleFromDBCluster` removes the
role, matching the feature name when one is given, and `RemoveRoleFromDBInstance` removes the role for
the feature named; an association that does not exist is `DBClusterRoleNotFound` /
`DBInstanceRoleNotFound`. A stopped cluster or instance refuses both (`InvalidDBClusterStateFault` /
`InvalidDBInstanceState`).

A `FeatureName` must be one the engine lists in `SupportedFeatureNames` (`DescribeDBEngineVersions`),
matched without regard to case; any other is `InvalidParameterValue`, and a `CreateDBCluster` naming
one creates nothing. MySQL, MariaDB and Aurora MySQL list none, so their roles take no feature name.

Associations are recorded, not exercised: Floci does not check the role in IAM and does not hand the
role's credentials to the database, so an `aws_s3` import still needs credentials of its own. Deleting a cluster or instance drops its
associations, and snapshots, restores and read replicas start without any.

## Managed master user password validation

`CreateDBCluster`, `CreateDBInstance`, `ModifyDBCluster` and `ModifyDBInstance` reject a request that
sets `ManageMasterUserPassword=true` together with `MasterUserPassword`
(`InvalidParameterValue`, "mutually exclusive"), and a request that names
`MasterUserSecretKmsKeyId` without `ManageMasterUserPassword=true`
(`InvalidParameterCombination`). A modify of a cluster or instance that already manages its
password may carry the key without `ManageMasterUserPassword`. `ModifyDBCluster` and `ModifyDBInstance` also
refuse `ManageMasterUserPassword=false` without `MasterUserPassword` on a resource that currently
manages its password (`InvalidParameterCombination`, "You must specify MasterUserPassword when you
stop managing the master user password..."), and a supplied `MasterUserPassword` shorter than 8 characters
(`InvalidParameterValue`, "not a valid password because it is shorter than 8 characters") before the managed secret is released; on an unmanaged resource `false` is accepted. Refusals happen before anything is created or changed.

`ManageMasterUserPassword=true` in a `ModifyDBCluster` or `ModifyDBInstance` of one that doesn't manage its password yet
makes a new password, as on AWS: the one it had stops working, and the new one is in the secret `MasterUserSecret`
names. The secret is made with the password the database has, which is its `AWSPREVIOUS` version afterwards. `false`
with a `MasterUserPassword` gives the database that password and deletes the secret. A cluster that isn't running keeps
its password, which the secret then holds, and so does a database with a read replica or a cluster that shares its
global cluster, whose copies have the same password. An instance has to be available. `ModifyDBInstance` leaves the key
of a secret it has already as it is, and does nothing of this for a member of a cluster.

### Managed passwords under IAM enforcement

With [IAM enforcement](iam.md) on, the caller of `CreateDBCluster`, `CreateDBInstance`, `ModifyDBCluster` or
`ModifyDBInstance` needs
[the permissions AWS documents](https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/rds-secrets-manager.html#rds-secrets-manager-permissions)
for the secret RDS manages, next to those for RDS itself:

- To have RDS manage the password: `secretsmanager:CreateSecret` and `secretsmanager:TagResource` on the secret, and
  `kms:DescribeKey` on its key, `aws/secretsmanager` when the request names none. The tags RDS makes the secret with
  count there both as `aws:RequestTag/<key>` and as the secret's own `aws:ResourceTag/<key>`.
- To name a customer managed key, on creation or for a password RDS already manages: also `kms:Decrypt`,
  `kms:GenerateDataKey` and `kms:CreateGrant` on that key.
- To rotate the password with `RotateMasterUserPassword`: `secretsmanager:RotateSecret` on the secret.

A missing Secrets Manager permission is refused with `AccessDenied` (403), and a key the caller may not use with
`KMSKeyNotAccessibleFault` (400). A refused request creates and changes nothing. A database of a stack is checked the
same way, for [the stack's execution role or whoever runs the operation](cloudformation.md#managed-passwords-under-iam-enforcement).

The secret is named `rds!` and the resource ID of the instance (`db-...`) or cluster (`cluster-...`), so a policy for
`rds!*`, `rds!db-*` or `rds!cluster-*` matches it. AWS's examples have those prefixes; what follows them isn't
documented.

## Rotation of managed passwords

A secret RDS manages for a DB instance or cluster is made with rotation on, every seven days, as on AWS:
`DescribeSecret` answers `RotationEnabled`, `RotationRules`, `LastRotatedDate` and `NextRotationDate`, and no rotation
function. A rotation changes the password of the running database, then the one the endpoints of the database and of
the cluster's members take, and stores the new value as the `AWSCURRENT` version; the preceding one becomes
`AWSPREVIOUS`. Open sessions stay.

- It starts when the schedule comes due, at `RotateSecret`, which answers the `VersionId` it makes, and with
  `RotateMasterUserPassword`, below.
- Give `RotateSecret` other `RotationRules` for another schedule, with `RotateImmediately` false to leave the password
  as it is. `CancelRotateSecret` is refused, as for every secret another service owns.
- The database has to be available. `RotateSecret` answers `InvalidRequestException` for one that is stopped or whose
  container isn't running, and a rotation that comes due meanwhile runs once the database is available again.
- A database with a read replica, instance or cluster, and a cluster that shares its global cluster with others keep
  their password, and `RotateSecret` answers `InvalidRequestException`. These copies start with the password of their
  source and Floci replicates no later one to them. AWS lists them as unsupported for a managed password. A replica
  that was promoted keeps the password it has while its former source is rotated again, so give it one of its own.
- The new value is stored as `AWSPENDING` before the database takes it. Where the change is cut off and Floci can't
  tell which password the database has, it stays there, and the next scheduled rotation goes on with it. `RotateSecret`
  with that version's ID as `ClientRequestToken` does so at once, and so does a `ModifyDBCluster` or `ModifyDBInstance`
  with `RotateMasterUserPassword` or with `ManageMasterUserPassword`, whether that is `true` or `false`. A modification
  that was cut off itself fails and leaves the password managed: send it again.
- Read the password from the secret for each new connection: one that was copied stops working with the next rotation.
- A secret made by an earlier version of Floci has rotation off until `RotateSecret` turns it on.
- `MasterUserSecret` keeps the status `active`: `rotating` and `impaired` aren't reported.

## Managed password rotation with a modification

`ModifyDBCluster` and `ModifyDBInstance` support `RotateMasterUserPassword=true` for an existing
RDS-managed master-user secret. Set `ApplyImmediately=true`; requests without it,
without an existing managed secret, with `MasterUserPassword`, or disabling
`ManageMasterUserPassword` in the same call are rejected before credentials change.
`ModifyDBInstance` also refuses it with `InvalidDBInstanceState` for an instance with a read
replica; `ModifyDBCluster` changes the cluster alone, and its copies keep their password.

The local operation completes synchronously: it changes the running database's
password, publishes a new `AWSCURRENT` secret version, and updates the cluster and
member proxy credentials. The preceding version becomes `AWSPREVIOUS`. If secret
publication fails, Floci attempts to restore the previous database credential and
secret version labels. A backend failure leaves the previous secret current.
Metadata-only RDS mock mode updates the secret and stored credentials without
starting a database.

```bash
aws --endpoint-url http://localhost:4566 rds modify-db-cluster \
  --db-cluster-identifier example --rotate-master-user-password --apply-immediately
```

Use the managed secret's new current value for subsequent SQL connections. Existing
database sessions may remain connected after rotation, as with a normal password
change; verify with fresh connections.

## Aurora managed password opt-out

When `ModifyDBCluster` disables `ManageMasterUserPassword` while the managed secret has
cross-Region replicas, the request succeeds but retains the cluster password and its
`MasterUserSecret` metadata, as Aurora does. Remove the secret's replicas and retry to
release password management. Other requested cluster settings still apply.

Floci reserves the secret while changing backend credentials, without holding a shared
Secrets Manager lock during backend I/O. Replication and deletion requests for that secret
fail while release is in progress; unrelated secrets remain available.
A failed backend password rotation retains the managed secret and stored credentials.
If Secrets Manager support is unavailable, opt-out fails before changing cluster state.
This does not provide a transaction across database backends and persistent storage.

## PostgreSQL restore connections

Snapshot and point in time restores drop the target's non-template databases with
`DROP DATABASE ... WITH (FORCE)` before replaying the dump. This terminates connections
on the restore target, including preloaded workers such as pg_cron; the source is unchanged.
Custom PostgreSQL images must support this syntax (PostgreSQL 13 or later). Prepared
transactions and active logical replication slots or subscriptions can still prevent a drop.

## Point in time restore

`RestoreDBInstanceToPointInTime` and `RestoreDBClusterToPointInTime` check the request as AWS does:
exactly one of `RestoreTime` (`RestoreToTime` for a cluster) and `UseLatestRestorableTime`, and a
time inside the source's restorable window, or `InvalidRestoreFault`. The window is what the describe
calls report. An instance's runs from the later of its creation and the start of its backup
retention period up to `LatestRestorableTime` on `DescribeDBInstances`; an instance with
`BackupRetentionPeriod` 0 reports no `LatestRestorableTime` and is refused with
`PointInTimeRestoreNotEnabled`. Floci does not model a cluster's backup retention, so a cluster's
window runs from its creation (`EarliestRestorableTime`) to `LatestRestorableTime` on
`DescribeDBClusters`.

An instance source is named by `SourceDBInstanceIdentifier`, `SourceDbiResourceId` or
`SourceDBInstanceAutomatedBackupsArn`, a cluster source by `SourceDBClusterIdentifier` (identifier
or ARN) or `SourceDbClusterResourceId`. A resource ID or backups ARN can also name a deleted source
through the automated backup it kept; see [Automated backups](#automated-backups). A restored instance takes the source's engine, version,
and credentials, and its encryption with the [KMS key](#kms-keys), database name,
[storage](#modifying-a-db-instance) and instance class unless the request names them; everything else is the request's or
the default a new instance gets. An `Engine` the request
names must be compatible with the source's ("Must be compatible with the engine of the source"):
the source's own, or MariaDB from a MySQL 5.6 or 5.7 source, the one such restore the RDS user guide
documents, at the MariaDB version Floci defaults to. Any other engine is refused with
`InvalidParameterCombination`, an Aurora engine among them, as on a snapshot restore. A restored cluster takes
the source's engine, version, credentials, database name and encryption, and has no instances until
they are added with `CreateDBInstance`, as on AWS.

Floci keeps no transaction log, so it cannot rebuild a database as it was at an earlier time. The
target is seeded from a `pg_dumpall` of the source taken when the request arrives, the mechanism read
replicas use, so the restored data is the source's latest state whatever time in the window is
asked for; this is also why `LatestRestorableTime` is always the current time. Only PostgreSQL
sources are accepted.

## Final snapshots

`DeleteDBInstance` and `DeleteDBCluster` take a manual snapshot named `FinalDBSnapshotIdentifier` before they delete
anything. As on AWS, a request that names none has to set `SkipFinalSnapshot` to `true`, and one that does both is
refused; either is an `InvalidParameterCombination`. The snapshot holds the data and restores as one of `CreateDBSnapshot`
or `CreateDBClusterSnapshot` does. If it cannot be taken, the delete fails with the reason and nothing is deleted: when its
name is taken, while the database is starting or has failed, and where Floci has nothing to copy, as for SQL Server, for a
stopped database or for one that never started because no Docker daemon was reachable. `SkipFinalSnapshot` deletes such a
database.

A read replica can only be deleted with `SkipFinalSnapshot`. An instance of a cluster needs neither parameter, as the
cluster keeps the data; Floci ignores a `FinalDBSnapshotIdentifier` given for one. DocumentDB and Neptune clusters are
deleted by the same rules.

A snapshot has the tags its request gives. Without any, it has those of its database if that has `CopyTagsToSnapshot`
([AWS's guide](https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/USER_Tagging.html)), a final snapshot included.

## Deleting a cluster with its instances

`DeleteDBCluster` is refused while the cluster has DB instances, unless `DeleteDBInstances` is `true`. Then Floci takes
the final snapshot, deletes the instances, the writer last, and then the cluster. The caller needs
`rds:DeleteDBInstance` on each instance. As on AWS, either everything is deleted or nothing: the request is refused for

- a cluster of another engine than Aurora MySQL and Aurora PostgreSQL, one in a global cluster, one with a zero-ETL
  integration, and one that is a read replica cluster of another cluster or the source of a replica cluster
- an instance with deletion protection, one registered with a DB proxy, and one that is already being deleted

If deleting fails halfway, the cluster stays `deleting`, and the same request goes on with what is left. For a cluster
without instances `DeleteDBInstances` changes nothing.

## Automated backups

A standalone instance with `BackupRetentionPeriod` above 0 has an `active` automated backup, which
`DescribeDBInstanceAutomatedBackups` builds from the instance: its `RestoreWindow` is the instance's
restorable window, and its ARN is `auto-backup:ab-` followed by the `DbiResourceId` after `db-`.
Aurora instances are not listed, since their backups belong to the cluster.

`DeleteDBInstance` and `DeleteDBCluster` take `DeleteAutomatedBackups`. It defaults to `true`, which
removes the backups with the resource, as on AWS. With `false`, a standalone instance with backups on
leaves a `retained` backup, and a cluster leaves one that `DescribeDBClusterAutomatedBackups` lists.
Its restore window ends at the deletion. Outside mock mode a PostgreSQL source's data is saved with
the backup (a `pg_dumpall`, as for snapshots), so a point in time restore from it brings the data
back. A stopped one is started for the copy alone. If the copy fails, as without Docker, the delete is
refused with `InvalidDBInstanceState` or `InvalidDBClusterStateFault` and nothing is deleted;
`DeleteAutomatedBackups` set to `true` deletes the database without a backup. A database that never
started holds no data, and neither does its backup. One whose first start failed counts as never started
until a later start fails for another reason than its parameter group: from then on its volume may hold
data, so the copy is tried. A restore from a backup that holds no data, such
as one kept in mock mode, fails outside mock mode. Floci does not expire retained backups: they stay until
`DeleteDBInstanceAutomatedBackup` or `DeleteDBClusterAutomatedBackup` removes them, and a backup of a live
resource cannot be deleted
(`InvalidDBInstanceAutomatedBackupState`, `InvalidDBClusterAutomatedBackupStateFault`).

`StartDBInstanceAutomatedBackupsReplication` is called in the destination Region with the source's
ARN. The source must be a live standalone instance with backups on, in another Region. The replica
is listed in the destination Region as `replicating`, with the `BackupRetentionPeriod` asked for (7
days by default), and the source lists it under `DBInstanceAutomatedBackupsReplications` in
`DescribeDBInstances`. Replication is metadata only: no data is copied between Regions, so a restore
from a replica copies the live source. `StopDBInstanceAutomatedBackupsReplication`, or deleting the
source, keeps the replica as `retained`; a stop with nothing replicating to the Region answers
`InvalidDBInstanceState`.

Automated backups have tags of their own, which conditions on `aws:ResourceTag/<key>` read, and get none of their
database's ([AWS's guide](https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/USER_Tagging.html#USER_Tagging.AutomatedBackups)).
`ListTagsForResource`, `AddTagsToResource` and `RemoveTagsFromResource` take the backup's ARN, that of a live cluster's
backups being `cluster-auto-backup:<DbClusterResourceId>`, and the answers about automated backups list them as
`TagList`. A backup gets them when it starts:

- from `TagSpecifications` with the `ResourceType` `auto-backup` in `CreateDBInstance`, `ModifyDBInstance`,
  `PromoteReadReplica`, `RestoreDBInstanceFromDBSnapshot` and `RestoreDBInstanceToPointInTime`
- from `TagSpecifications` with the `ResourceType` `cluster-auto-backup` in `CreateDBCluster`,
  `RestoreDBClusterFromSnapshot` and `RestoreDBClusterToPointInTime`
- from the `Tags` of `StartDBInstanceAutomatedBackupsReplication`, for the replica

A request that starts no backups, such as a `ModifyDBInstance` of an instance that has some or one that leaves the
retention at 0, does not store the tags it gives them. A retained backup keeps its tags; a retention of 0 ends the
backups and their tags. A read replica starts without backups.

## Snapshots in a CloudFormation stack

`AWS::RDS::DBSnapshot` and `AWS::RDS::ClusterSnapshot` take a manual snapshot of a DB instance and of a DB cluster, as
`CreateDBSnapshot` and `CreateDBClusterSnapshot` do. `Ref` returns the ARN, the primary identifier of
[the](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-rds-dbsnapshot.html)
[schemas](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-rds-clustersnapshot.html).
Only `Tags` update in place; another name or source makes a new snapshot. A snapshot is deleted with the stack.

## Exporting snapshots to Amazon S3

`StartExportTask` exports a DB snapshot or a DB cluster snapshot to an S3 bucket in Floci as Apache
Parquet, laid out as RDS lays it out, so a reader written against RDS exports (OpenSearch Data
Prepper's `rds` source, Athena, Glue) reads Floci's. `ExportTaskIdentifier`, `SourceArn`,
`S3BucketName`, `IamRoleArn` and `KmsKeyId` are required, `S3Prefix` and `ExportOnly` are optional.

With [IAM enforcement](iam.md) on, the export is written as the task's `IamRoleArn`, as on RDS: the role must trust
`export.rds.amazonaws.com`, with a trust policy condition on `aws:SourceArn` matched against the snapshot exported and
`aws:SourceAccount` against its account, and its policies, the account's SCPs and the bucket's policy must allow
`s3:PutObject` on each object of the export, and `kms:GenerateDataKey` and `kms:Decrypt` on the export's key, as the
role "must have
[encryption and decryption permissions](https://docs.aws.amazon.com/AmazonRDS/latest/APIReference/API_ExportTask.html)"
on it. A refused write fails the task with a `FailureCause` naming the role, the action and the object or key.
`floci-duck` converts each table with a short-lived session that reaches only that table's objects in the staging
bucket. With enforcement off, no role is checked.

The export is encrypted with its `KmsKeyId`, so a reader needs `kms:Decrypt` on that key. The key may be named by its
ARN, ID, alias ARN or alias name and is reported back as given; an ARN may name
[another account's key](https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/USER_ExportSnapshot.html#USER_ExportSnapshot.CMK).
One that doesn't exist or isn't enabled is refused with `KMSKeyNotAccessibleFault`. Under IAM enforcement so is one the
caller may not use for `kms:DescribeKey` and `kms:CreateGrant`, the permissions the
[API reference](https://docs.aws.amazon.com/AmazonRDS/latest/APIReference/API_StartExportTask.html) names.

A task reports `STARTING` while the snapshot is restored, `IN_PROGRESS` with a `PercentProgress`
while its tables are written, then `COMPLETE` or `FAILED` with a `FailureCause`. `CancelExportTask`
moves a running task to `CANCELING`; it stops before its next table and becomes `CANCELED`, and the
data it already wrote stays in the bucket, as on RDS. A table the export skips is named in
`WarningMessage`. A task still running when Floci stops is `FAILED` as soon as Floci starts again,
or `CANCELED` if it was being canceled, and the container and volume it was using are removed then. A `StartExportTask` that arrives while
Floci is resetting waits for the reset to finish, and is refused with `Throttling` if it lasts more
than 30 seconds.

The snapshot is restored into a PostgreSQL container started from the snapshot's image, with a
Docker volume of its own in every storage mode, and both are removed once the export ends, whether it
completed, failed or was canceled. Each table's rows are streamed out of the restored database
(for up to an hour per table) and staged, with the Parquet written from them, in the bucket named by
`FLOCI_SERVICES_RDS_EXPORT_STAGING_BUCKET` (`floci-rds-export-staging`, created on first use); only
the finished Parquet object is written to the export's bucket, so a failed table leaves nothing
there. The Parquet is written by the floci-duck sidecar, the one Athena uses, so an export needs
Docker for both. In [mock mode](#mock-mode-ci-tests) a task completes without writing anything,
unless its bucket is in another region (see below).

Each table goes under `<S3Prefix>/<ExportTaskIdentifier>/<database>/<schema>.<table>/1/` as
`part-00000-<uuid>.gz.parquet`, compressed with GZIP. Floci reads a table in one batch and one
partition, so each table has one file; an empty table has none. The task's own description is
written next to the databases as `export_info_<ExportTaskIdentifier>.json`, with a
`export_tables_info_<ExportTaskIdentifier>_from_1_to_<N>.json` that lists each table it wrote with the
type every column was exported as. A backslash, backquote, double quote or space in an object path
becomes an underscore.

Column types follow the
[RDS PostgreSQL mapping](https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/USER_ExportSnapshot.data-types.html#USER_ExportSnapshot.data-types.PostgreSQL):
`smallint` is `INT32` annotated `INT(16)`, `integer` `INT32`, `bigint` `INT64`, `real` `FLOAT`,
`double precision` `DOUBLE`, `boolean` `BOOLEAN` and `bytea` binary. Every other type is a UTF-8
string holding PostgreSQL's text output for the value: `numeric`, `money`, dates, times and
intervals, `json` and `jsonb`, `uuid`, arrays, ranges, enums, domains and extension types such as
pgvector's `vector`. Dates and times are written in ISO format, a `timestamptz` in UTC.

`ExportOnly` takes `database`, `database.schema` or `database.schema.table` entries made of
letters, digits, `$` and `_`, and refuses anything else with `InvalidExportOnly`, since RDS supports
a partial export only for such names. Every database that accepts connections is exported when it
is absent. As on RDS, temporary and unlogged tables, views and materialized views are not exported,
a partitioned table is exported once through its parent, and a table with a `/` in its name, or a
column name holding a space or one of `, ; { } ( ) = \n \t`, is skipped. Floci also skips a table
whose database or schema name has a `/`, which would split its path in the bucket, and a table
with two column names that differ only in case, such as `"Foo"` and `"foo"`, which its Parquet
writer, DuckDB, cannot keep apart; both are named in `WarningMessage`. A column of a type or domain
of the user's own is exported as a string, whatever its name. A table that
others inherit from (`INHERITS`) is exported with its own rows only, since each child is exported as
a table of its own.

What differs from RDS:

- The bucket must exist, or the request fails with `InvalidS3BucketFault`. A bucket in another region than
  the snapshot's is accepted and the task then ends `FAILED`, as on RDS.
- Only PostgreSQL snapshots can be exported: the export reads a `pg_dumpall`, and a MySQL or
  MariaDB snapshot holds a `mysqldump` instead.
  Any other source is refused with `InvalidExportSourceState`, and so is a snapshot that is not
  `available`.
- `SourceArn` must name a snapshot: exporting a live DB cluster (`SourceType` `CLUSTER`) is not
  supported.
- `TotalExtractedDataInGB` is the size of the rows Floci read, in whole gigabytes, and is 0 for
  most local data sets.

## Zero-ETL integrations with Amazon Redshift

`CreateIntegration` records a zero-ETL integration from an RDS PostgreSQL source into Redshift.
`IntegrationName`, `SourceArn` and `TargetArn` are required, and `DataFilter`, `Description`,
`KMSKeyId`, `AdditionalEncryptionContext` and `Tags` are optional. The integration ARN is
`arn:aws:rds:<region>:<account>:integration:<uuid>`, and `DescribeIntegrations`,
`ModifyIntegration` and `DeleteIntegration` find an integration by that ARN, by the id at its end
or by its name.

- `SourceArn` names an `aurora-postgresql` DB cluster or a standalone `postgres` DB instance in the
  request's account and Region. A cluster or instance that does not exist is refused with
  `DBClusterNotFoundFault` or `DBInstanceNotFound`. An Aurora member instance is refused: use its
  cluster's ARN.
- `TargetArn` names a Redshift Serverless namespace (`arn:aws:redshift-serverless:...:namespace/<id>`)
  or a provisioned cluster (`arn:aws:redshift:...:cluster:<name>`) in the same account and Region.
- `DataFilter` is required and must include at least one database, as RDS requires of a PostgreSQL
  source: `include: <database>.*.*`. Each entry is `include:` or `exclude:` followed by
  `database.schema.table`, where the schema and table may be `*` or a `/regex/`, with at most 99
  patterns of at most 256 characters each.
- `AdditionalEncryptionContext` is only accepted with `KMSKeyId`. An `IntegrationName` already used
  in the Region is refused with `IntegrationAlreadyExistsFault`.

`CreateIntegration` reports `creating`, `ModifyIntegration` reports `modifying` and
`DeleteIntegration` reports `deleting`, as on AWS. `ModifyIntegration` only accepts an `active`
integration, otherwise it fails with `InvalidIntegrationStateFault`.

A CloudFormation stack makes the integration with `AWS::RDS::Integration`; `Ref` is its ARN, and one
without an `IntegrationName` gets a name from the stack. The name, `DataFilter`, `Description` and tags
update in place, and each of the first three keeps its value when the template drops it, as
`ModifyIntegration` cannot unset one. Another `SourceArn`, `TargetArn`, `KMSKeyId` or
`AdditionalEncryptionContext` makes a new integration before the old one is deleted, so it needs another
name, and another source or target as well: Floci refuses a second integration between the same two. A
failed update puts the integration back.

### Initial load into a destination database

An integration reads back as `active` once created. Its data lands in Redshift once a database is
created from it on the target, as on AWS. Connect to the cluster or workgroup and run:

```sql
CREATE DATABASE orders_dw FROM INTEGRATION '<integration-id>' DATABASE 'orders';
```

`<integration-id>` is the last part of the integration ARN. `DATABASE` names the source database,
which a PostgreSQL source requires and its `DataFilter` must include. The integration then reports
`syncing` while Floci copies the source database in, and `active` again once the copy is done.
Floci copies each table that the filter includes and that has a primary key into a table of the same
schema and name. As on RDS, the filter's entries apply in order, the last matching entry decides, and
a table that no entry matches is not copied. Column types follow the
[Aurora PostgreSQL to Redshift mapping](https://docs.aws.amazon.com/AmazonRDS/latest/AuroraUserGuide/zero-etl.querying.html):
`text` becomes `VARCHAR(65535)`, `numeric(p,s)` becomes `DECIMAL(p,s)`, `json`, `jsonb` and arrays
become `SUPER`, `bytea` becomes `VARBYTE`, and so on.

The statement fails with:

- SQLSTATE `42704` when the integration does not exist or replicates into another cluster or
  workgroup, and `0A000` for a DynamoDB integration's id.
- `42601` without `DATABASE`, and `22023` for a source database the filter does not include.
- `42P04` when a database created from that source database still exists on the target. Once that
  database is dropped, or after its load failed, the statement loads it again (reusing the existing
  database when retrying a failed load with the same name).
- `25001` inside a transaction block.

Databases from several source databases of one integration can be created one after the other,
also while an earlier one is still loading. The `SET` and `WITH` options are accepted and ignored.
A load that a restart interrupts starts again from the beginning. A table that cannot be loaded, for
example because a value is longer than its Redshift column, is logged as a warning while the other
tables still load, and the integration finishes `failed` with `InitialLoadFailed`. When the source
or the target cannot be reached, Floci tries the load again a few times, then leaves the integration
`failed`, with the cause under `Errors` (`InitialLoadFailed`).

### Replicating ongoing changes

As on RDS, the source needs logical replication: set `rds.logical_replication` to `1` in its DB
parameter group (its DB cluster parameter group for Aurora) before the instance or writer starts, or
reboot it after the change. Floci then replicates each loaded database: rows inserted, updated or
deleted on the source, and tables truncated, reach the destination database about a second later.
An update that changes a row's primary key moves the row.

Floci replicates through PostgreSQL logical replication, as RDS does. Before copying a source
database it creates, in that database, a publication of the tables it copies and a `pgoutput`
replication slot, both named `zetl_<integration-id>_<digest>`. Changes are applied to the target in
whole transactions before the slot moves past them, so after a Floci restart replication carries on
from the first change not yet applied, without copying the tables again. `DeleteIntegration` stops
replication and drops the slot and the publication from the source.

When the target refuses a change, for example because the destination table was dropped, or a value
is longer than its column, the integration goes to `failed` with `ReplicationFailed` under `Errors`
and its slot is dropped. So does an update whose unchanged large (TOASTed) values Floci reads from
the source row, when that row's table or one of its columns has since been dropped or renamed on the
source. Creating the database again loads it afresh. While the source or the
target cannot be reached, Floci keeps trying.

What differs from RDS:

- A source without logical replication is copied once, and Floci logs a warning instead of
  replicating its changes. RDS requires logical replication on every zero-ETL source.
- Only the tables copied by the initial load are replicated. A table created on the source later,
  a change to the integration's `DataFilter`, and schema changes (`ALTER TABLE`, `DROP TABLE`) are
  not replicated; create the database again to pick them up. A generated column keeps the value the
  initial load copied.
- Floci does not check `rds.replica_identity_full`, `max_replication_slots` or the other parameters
  RDS asks a zero-ETL source to set.
- An integration deleted while Floci is stopped leaves its slot on the source; drop it with
  `pg_drop_replication_slot`.
- A table without a primary key, or with a column type AWS does not replicate (an enum, a domain, a
  range, a type from an extension, `numeric` without a precision), is skipped and logged as a
  warning. Floci also skips `bit` and `bit varying` columns. The table states of
  `SVV_INTEGRATION_TABLE_STATE` are not reported.
- With `FLOCI_SERVICES_RDS_MOCK=true` there is no source database, so the destination database is
  created empty and the integration goes back to `active`.
- On Redshift Serverless the Data API only reaches the namespace's own database, so query the
  destination database over the workgroup's PostgreSQL endpoint. A provisioned cluster serves it
  through both.
- Changing `DataFilter` with `ModifyIntegration` does not load or drop tables.
- Only PostgreSQL sources are accepted. An `aurora-mysql`, `mysql` or `mariadb` source, and a
  Multi-AZ `postgres` DB cluster, are refused with `InvalidParameterValue`.
- A target that does not exist is refused with `InvalidParameterValue`. The target's resource
  policy, the source's parameter group settings and the KMS key are not checked, and cross-account
  sources or targets are not supported.
- The tagging actions do not take an integration ARN yet; `Tags` given on create are kept and
  reported back.

## Global clusters

`CreateGlobalCluster` creates an Aurora global database (`aurora-mysql` or `aurora-postgresql`),
either empty or with an existing Aurora cluster as its primary through `SourceDBClusterIdentifier`
(an ARN, or an identifier in the request's region), in which case engine, version, database name
and encryption come from that cluster and may not be given, as on AWS. The record is account wide:
its ARN has no region and `DescribeGlobalClusters` lists it from any region.

`CreateDBCluster` with `GlobalClusterIdentifier` joins a cluster: the first one becomes the
primary, every later one a secondary. A secondary must be in a region that holds neither the
primary nor another secondary, may not carry its own master credentials or database name (it takes
the primary's), and its database is initialised from a `pg_dumpall` of the primary the way a read
replica is, so only `aurora-postgresql` primaries accept secondaries; writes after that are not
streamed. `DescribeGlobalClusters` reports every member with `IsWriter` and, on the primary, the
secondaries under `Readers`; `DescribeDBClusters` reports `GlobalClusterIdentifier` on members.

`EnableGlobalWriteForwarding` is for members of a global cluster and refused for any other with
`InvalidParameterCombination`. A secondary reports `GlobalWriteForwardingStatus`, here and among the global cluster's
members, as `enabled` or `disabled`, and a primary keeps the setting until it is a secondary. A write to a secondary
stays in that secondary's database, since the members don't replicate.

`SwitchoverGlobalCluster`, and `FailoverGlobalCluster` with or without `AllowDataLoss`, promote
the named secondary and demote the current primary to a secondary, the topology AWS keeps for a
switchover and restores after a managed failover once the old primary region is healthy again.
The response is the completed state; AWS answers with a pending `FailoverState` because the
operation runs asynchronously there. `RemoveFromGlobalCluster` detaches a member into a standalone
cluster; the primary can only be removed once every secondary is gone, and deleting the primary
cluster while secondaries remain is refused the same way. `DeleteGlobalCluster` needs an empty
global cluster with deletion protection off. `EngineLifecycleSupport` is stored and reported,
`open-source-rds-extended-support` when a create names none.

A CloudFormation stack makes one with `AWS::RDS::GlobalCluster`; `Ref` is its identifier, in lower
case. `DeletionProtection`, `EngineVersion` and `Tags` update in place: a version is sent only when the
template changes it, its members follow and a major upgrade is allowed, a dropped `DeletionProtection`
keeps its value, and tags added outside the stack stay. A changed `EngineLifecycleSupport` fails the
update and any other change replaces the global cluster, both as on AWS. A rollback puts deletion
protection and tags back and leaves an engine upgrade in place, as CloudFormation does. Deleting it
detaches the last cluster it holds, which stays as a cluster of its own; a global cluster with more
members or with deletion protection makes the delete fail. `GlobalEndpoint.Address` has no value,
since the global writer endpoint is not emulated.

`FailoverDBCluster` moves the writer role inside a DB cluster to the named reader instance, or to
the first reader when none is named; a cluster with no reader has nothing to fail over to and is
refused. `DescribeDBClusters` reports the role as `IsClusterWriter`, and deleting the writer
promotes a remaining member, as Aurora does on its own.

## Persistence

Each DB instance and cluster gets its own named Docker volume (`floci-aws-rds-{resourceId}-{volumeId}`, with the instance's or cluster's resource id) created
automatically. No configuration is required.

| Scenario | Volume behavior |
|---|---|
| `memory` mode (default) | Volume is removed automatically when the instance is deleted |
| `persistent` / `hybrid` / `wal` | Volume is retained after delete — data survives for manual recovery |

```bash
# CI — ephemeral, volumes cleaned up on each delete
FLOCI_STORAGE_MODE=memory

# Local dev — retain DB data across Floci restarts
FLOCI_STORAGE_MODE=hybrid

# Local dev — also remove volumes immediately on delete
FLOCI_STORAGE_MODE=hybrid
FLOCI_STORAGE_PRUNE_VOLUMES_ON_DELETE=true
```

To use a host bind mount instead of a named volume (advanced), set an absolute path:

```bash
FLOCI_STORAGE_HOST_PERSISTENT_PATH=/absolute/host/path/data
```

!!! note "Docker Desktop on macOS"
    Named volumes work correctly on Docker Desktop for macOS. Bind mounts to paths inside the Floci container are not supported — use named volumes (the default).

## PostgreSQL master user

A PostgreSQL instance or cluster is initialized as RDS initializes one. The bootstrap superuser is `rdsadmin`, the
role RDS keeps for its own management tasks, and the master user is an ordinary role created as RDS creates it:
`LOGIN NOSUPERUSER INHERIT CREATEDB CREATEROLE NOREPLICATION VALID UNTIL 'infinity'`, a member of `rds_superuser`
with ADMIN OPTION, so it can grant `rds_superuser` to other roles
(RDS User Guide, [Understanding the rds_superuser role](https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/Appendix.PostgreSQL.CommonDBATasks.Roles.rds_superuser.html)).
The master owns the `postgres` and `template1` databases and the instance's own database, so the objects it
owns can be handed to another role with `REASSIGN OWNED BY <master> TO <role>` once the master is a member of
that role, as on RDS. `rds_superuser` holds, with ADMIN OPTION, `rds_password`, `rds_replication` and the
predefined roles `pg_checkpoint`, `pg_create_subscription`, `pg_maintain`, `pg_monitor`, `pg_read_all_data`,
`pg_signal_backend`, `pg_use_reserved_connections` and `pg_write_all_data` where the server has them, so the
master can grant `rds_replication` and `rds_password` to other roles. It can grant `rds_iam` too. No client logs
in as `rdsadmin`, and the `rdsadmin` database refuses everyone else, as on RDS. Floci gives the role a new random
password at every start, of which PostgreSQL 10 and later get the SCRAM-SHA-256 verifier alone.

On RDS, `rds_superuser` can do some things that stock PostgreSQL leaves to a superuser alone. In Floci the master
cannot:

- create an extension PostgreSQL does not mark trusted other than `dblink`, `pg_cron`, `pg_stat_statements` and `vector`
  (below), such as `postgres_fdw`, `postgis` or `file_fdw`. An image's init scripts still install theirs in the
  instance's database, as PostGIS's do;
- run `CREATE PUBLICATION ... FOR ALL TABLES` or `ALTER SYSTEM`. Turn logical replication on with
  `rds.logical_replication` in the DB parameter group, as on RDS;
- open a replication connection with its password, or use a physical replication slot. As a member of
  `rds_replication` through `rds_superuser`, it can use the SQL functions for logical slots, and a role in
  `rds_replication` can open a logical replication connection with an IAM token (see
  [Authentication](#authentication)).

The master, and any other member of `rds_superuser` that inherits its privileges, can create or update an extension
PostgreSQL marks trusted, such as `pg_trgm`, `fuzzystrmatch` or `hstore`, in any database on PostgreSQL 13 and
later, including one another role owns. On RDS, `rds_superuser` installs the extensions an instance supports, and
only other users need `CREATE` on the current database for a trusted one (RDS User Guide,
[Supported PostgreSQL extension versions](https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/PostgreSQL.Concepts.General.FeatureSupport.Extensions.html),
"PostgreSQL trusted extensions"). Floci grants the role running the command, the one `SET ROLE` names or else the
login, `CREATE` on the database for that one `CREATE EXTENSION` or `ALTER EXTENSION` command and revokes it when
the command ends, through the event triggers
`floci_extension_privilege_grant` and `floci_extension_privilege_revoke`. Floci installs them in every database,
in one created from `template0` the first time a client connects to it, and makes them members of `plpgsql`, so
`pg_dump` leaves them out.

The master and the other members of `rds_superuser` can also create `dblink`, `pg_cron`, `pg_stat_statements` and `vector`,
which PostgreSQL does not mark trusted, on PostgreSQL 13 and later, as on RDS. The master stays a role without
`SUPERUSER` (`is_superuser` is `off`) and still cannot run `CREATE ROLE ... SUPERUSER`, `ALTER SYSTEM` or
`COPY ... PROGRAM`. Nor can it grant `pg_execute_server_program`, `pg_read_server_files` or
`pg_write_server_files`, since nobody reaches the host on RDS. PostgreSQL 15 and earlier would let it, so there Floci
marks these three roles, which cannot sign in, as superusers, which only a superuser may grant. A membership in them
from an earlier version or a snapshot is revoked, and a function, a view or a table that belongs to one of them goes to
`rds_superuser`, each with a warning in the instance's log. Floci marks the control files
of those extensions trusted when the container starts, so PostgreSQL runs their script as the bootstrap superuser,
which differs from AWS, where the catalog does not report them trusted. The event trigger `floci_extension_guard`,
installed in every database beside the two above, refuses `CREATE EXTENSION` and `ALTER EXTENSION` of them with
`42501` and rolls the command back for a role that is neither a superuser nor a member of `rds_superuser`, so such a
role gets no more than the trusted-extension rules give it. A session that cannot be given the guard is refused at
login. The guard checks the current role, as PostgreSQL has restored it when the command ends, so a role set with `SET
ROLE` or the owner of a `SECURITY DEFINER` function that runs the command is the one judged. The backend image must
ship the extension. To use `pg_cron`, configure PostgreSQL at startup to include `pg_cron` in
`shared_preload_libraries`. Install it in the database named by `cron.database_name` (set this in the same startup
configuration to select a different database). The master can then grant other users `USAGE` on the `cron` schema. To
collect statistics with `pg_stat_statements`, preload it through the backend startup configuration as well. Floci does
not apply either of these settings from DB or DB cluster parameter groups to PostgreSQL. An image without `pg_config`,
or with read-only control files, still starts: the control files stay untrusted, Floci logs a warning with the
script's output, and the master gets PostgreSQL's own `must be superuser` refusal for these extensions.

Like any role that is not a superuser, it also cannot set a parameter PostgreSQL leaves to superusers, such as
`log_min_duration_statement`, nor store a custom placeholder parameter as a role default.

A data volume first initialized by an earlier Floci keeps the master user it was initialized with, as its
bootstrap superuser. A snapshot of such an instance restores with the master user as described above.

A request for a new instance or cluster of any engine that names its master user `rdsadmin` returns
`InvalidParameterValue`, as on RDS. A PostgreSQL database that has such a master user already keeps it as its bootstrap
superuser, and a copy of it, such as a restored snapshot, has it too.

On RDS the master creates and alters event triggers (RDS User Guide,
[Event triggers for RDS for PostgreSQL](https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/PostgreSQL.Concepts.General.FeatureSupport.EventTriggers.html)).
In Floci PostgreSQL's own rule applies, that only a superuser creates one, so an instance has them only from such a
snapshot. After the restore, and when the container starts, Floci gives them to `rdsadmin` with a warning in the
instance's log for each. They go on firing in the sessions of users and not in Floci's own. One that was enabled
`ALWAYS` is a plain `ENABLE` then, and one enabled for `REPLICA` alone is disabled. The master can no longer alter them,
but the function stays its own: `CREATE OR REPLACE FUNCTION` changes what they do, and `DROP FUNCTION ... CASCADE`
removes them.

PostgreSQL runs the script of a trusted extension as its superuser. These event triggers therefore fire at the start of
a user's `CREATE EXTENSION` or `ALTER EXTENSION`, but neither for the commands in the script nor at the end of that
command. In a database that has such triggers, a second session that creates or alters an extension waits until the
first one's transaction ends, at most 30 seconds.

A restore of a PostgreSQL snapshot runs no function of a user as `rdsadmin`: a table gets its rows, indexes and foreign
keys, and a materialized view its rows, with the rights of its owner. No role can sign in until the restore has ended. A
role that was a superuser in the snapshot is a member of `rds_superuser` afterwards, like the master, and one with
`REPLICATION` a member of `rds_replication`, each with a warning in the instance's log. A materialized view whose owner
can no longer read what it selects stays empty, with a warning too, until `REFRESH MATERIALIZED VIEW` fills it, and an
index over a function that its owner can no longer run is left out, with a warning.

## Authentication

The RDS auth proxy checks the master username and password at the proxy layer. Other database users authenticate against the backend engine. For PostgreSQL instances with IAM database authentication enabled, the database role's `rds_iam` membership also determines which authentication method it can use.

PostgreSQL authentication responses are buffered before they are flushed to the client,
so the password challenge is not emitted as separate header and payload writes.
This supports PgBouncer logins over plaintext and TLS while keeping the same
password, IAM and database-role checks.

For PostgreSQL, the proxy logs in to the backend with whatever the backend asks for:
trust, a cleartext or MD5 password, or SCRAM-SHA-256. With SCRAM, it checks the
backend's server signature before it accepts the login, prepares the password
with SASLprep as PostgreSQL does, and refuses a backend that switches to a
cleartext or MD5 request, or starts a second exchange, once the first has begun.
A backend login the proxy refuses reaches the client as
`FATAL 08006 Backend database authentication failed`.

IAM database authentication is also supported. Set `--enable-iam-database-authentication` at instance creation time and use `aws rds generate-db-auth-token` to obtain a token.

Aurora members use their cluster's IAM database authentication setting and master
username and password for backend connections. `EnableIAMDatabaseAuthentication`
on `CreateDBInstance` does not override the cluster setting. A member request with
`MasterUsername` or `MasterUserPassword` returns `InvalidParameterCombination`;
configure those credentials on the cluster and omit them from the member request.
Managed master secrets belong to the cluster; `ManageMasterUserPassword` on a member
does not create a separate member secret. When a cluster record lacks a credential,
the member retains its normalized default for that field.

`ModifyDBInstance` preserves the cluster-owned master password when
`MasterUserPassword` is supplied for a member; other supported instance settings
still apply. Change the cluster password with `ModifyDBCluster`.

Accepted cluster password changes update stored member credentials even when the
cluster has no backend or runs in mock mode. An unchanged password does not update
relays. Rotating an initialized data volume requires a running backend; changing
stored metadata alone does not rotate that volume.

Changing `EnableIAMDatabaseAuthentication` with `ModifyDBCluster` updates existing
Aurora members and applies to new connections through the cluster and member
endpoints. Omitting the flag preserves the current setting. Existing connections
are not disconnected.


A token can be signed with an access key of the database's account or with temporary credentials: an assumed role's, or the execution role credentials Floci hands a Lambda function. A token signed with temporary credentials carries their session token in `X-Amz-Security-Token`, and it is accepted while that session is valid and only with the session token issued alongside the access key.

On RDS, a token is only good for the endpoint it was generated for: the hostname, port and region passed to `generate-db-auth-token` are the ones the instance (or cluster, or RDS Proxy) publishes. MySQL and MariaDB endpoints in Floci always refuse a token generated for another endpoint. PostgreSQL endpoints do the same by default; set `FLOCI_SERVICES_RDS_IAM_TOKEN_ENDPOINT_BINDING=false` to accept a token generated for another name, for clients that generate tokens for a container name or DNS alias the endpoint does not publish. Either way, the username must match the `DBUser` in the token exactly, and the token has to be signed for the service `rds-db`, on the date its credential names, and for no longer than 15 minutes ("Each token has a lifetime of 15 minutes"). Because clients on the host reach the same proxy over the loopback interface, a token generated for `localhost` or `127.0.0.1` on the published port is accepted as well. Clients on a Docker network connect by Floci's container name, so set `FLOCI_SERVICES_RDS_ENDPOINT_HOST` to that name (see [Docker Compose](#docker-compose)) so it is what the endpoint publishes and tokens are generated for. With [IAM enforcement](iam.md#iam-enforcement-mode) turned on, the token's principal must also be allowed `rds-db:connect` on the database user, scoped the way AWS scopes it:

```
arn:aws:rds-db:<region>:<account-id>:dbuser:<DbiResourceId>/<db-user-name>
```

Aurora cluster endpoints and their member instance endpoints use the cluster's `DbClusterResourceId`, including after member reboot or runtime recovery, and connections through an RDS Proxy use the proxy's `prx-…` resource id. The check is the one IAM enforcement runs on a signed request, so service control policies, permissions boundaries and session policies apply to it too. The RDS guide lists no condition keys for the connection, so an RDS connection carries no `aws:SourceIp`, and a condition on it is evaluated as a condition on any key a request does not carry. A token that fails any of these checks is refused with the engine's ordinary authentication failure; the reason is written to Floci's log.

On native PostgreSQL instance and cluster endpoints, the token names a database
role (`DBUser`). The role must have its own `LOGIN` attribute and a direct or indirect grant of `rds_iam`, including when
logging in as the master user. Standard RDS Proxy client IAM connections do not
require that database IAM grant: the backend role still needs `LOGIN`, and the
session remains bound to that role's identity. End-to-end DB Proxy IAM is not
supported by the real database mode. Create an application role for a native
database endpoint as the master user:

```sql
CREATE ROLE app_user LOGIN;
GRANT rds_iam TO app_user;
```

On native database endpoints with IAM authentication enabled, membership in
`rds_iam` makes IAM take
precedence over the role's password. Roles without that membership continue to use
passwords. These database-role checks apply independently of Floci's IAM policy
enforcement setting. Disabling IAM database authentication restores ordinary
password authentication for new connections. Password attempts refused because of that membership report
`PAM authentication failed` with SQLSTATE `28000`.

`MasterUserAuthenticationType` of `CreateDBInstance`, `CreateDBCluster`, `ModifyDBInstance` and `ModifyDBCluster` says
how the master user signs in. `iam-db-auth` makes the master user a member of `rds_iam`, in a new database before the
first client can connect, and `password` takes that membership away.

- A new master user with `iam-db-auth` needs no `MasterUserPassword`. As for every other member of `rds_iam`, its token
  is accepted while IAM database authentication is enabled.
- It is for PostgreSQL engines. Any other is refused `iam-db-auth` with `InvalidParameterCombination`, as the
  [API reference](https://docs.aws.amazon.com/AmazonRDS/latest/APIReference/API_ModifyDBInstance.html) has it: "This
  option is only valid for RDS for PostgreSQL and Aurora PostgreSQL engines."
- The master user of an Aurora member is its cluster's, so a request for the member changes nothing here.
- The membership is a grant in the database, so a stopped one can't be changed. It fails with `InvalidDBInstanceState`
  or `InvalidDBClusterStateFault`.
- A restore, a read replica, a green instance and a secondary cluster start with the setting of their source.
- No response reports the setting, as on RDS. `rds_iam` in `pg_auth_members` does.

The IAM session runs as the token's role: `current_user` and `session_user` both
report it, and objects it creates belong to it. A missing role or a role without
`LOGIN` is refused with an authentication failure. Native database endpoints also
require `rds_iam` membership. Grant the application any additional database
privileges it needs.

Underneath, the backend logs in as the token's role itself, as on RDS, so PostgreSQL treats the session as any login of that role: `SET SESSION AUTHORIZATION` and `RESET SESSION AUTHORIZATION` reach no role but the token's, and `SET ROLE` is checked against its memberships. To let it, the proxy checks the role on a session of `rdsadmin` (or of the master user, on a data volume whose master user is the bootstrap superuser, see [PostgreSQL master user](#postgresql-master-user)) and gives the role a random password, stored as a SCRAM verifier, for the moment the backend starts; a `VALID UNTIL` the role's password has is lifted for that moment too, since a token login does not depend on it. As soon as the backend has started, or refused the login, the role's own password (or none) and `VALID UNTIL` are back. Logins of one role at the same time share what is lent. Each change holds `pg_authid` against other role changes and finds the role by its OID, so a password or `VALID UNTIL` another session sets in the meantime is kept, a role renamed in the meantime gets its own back under its new name, and a role dropped and created again under the name is not touched. If lending or putting back fails, even with an unknown outcome, the role's next IAM login settles it, and none of these statements, which carry the role's password verifier, is written to the server log, `pg_stat_activity` or `pg_stat_statements`. Differences from RDS: a password login of the same role that starts during that moment can fail; if Floci stops during it, the role is left with the random password, which no one knows, until its password is set again; and on an RDS Proxy endpoint, where the role usually has a password, the proxy logs in this way too, rather than with the password in the proxy's Secrets Manager secret.

The parameters a PostgreSQL client sends when it connects (`options` such as `-c search_path=app`, `application_name`, and any other run-time parameter) apply to the session as they do on RDS, an IAM session included, since its backend login carries them: PostgreSQL checks each one against the role's privileges, and the role's own `ALTER ROLE ... SET` defaults load beneath them, as at any login.

A logical replication connection (`replication=database`) can log in with an IAM token when the token's role may replicate: it is a member of `rds_replication`, directly or through another role, or has the `REPLICATION` attribute. Any other role is refused with `FATAL: permission denied to start WAL sender`. A physical replication connection (`replication=true`) is refused by the instance, as it is for a password login. On a logical replication connection, physical replication commands are refused, as on RDS, where `rds_replication` covers logical replication only: `BASE_BACKUP`, `START_REPLICATION` other than `START_REPLICATION SLOT ... LOGICAL`, `CREATE_REPLICATION_SLOT` other than a `LOGICAL` slot, `READ_REPLICATION_SLOT`, `TIMELINE_HISTORY` and `UPLOAD_MANIFEST` fail with `ERROR: permission denied to use physical replication` (SQLSTATE `42501`) and the session stays open. PostgreSQL raises that error from PL/pgSQL, so it carries a `CONTEXT` line. Two things differ from RDS. RDS accepts these logins only once `rds.iam_auth_for_replication` and `rds.logical_replication` are both set to 1 in the parameter group; Floci accepts them whenever IAM database authentication is enabled. And PostgreSQL lets a login open a replication connection only for a role with the `REPLICATION` attribute, so a member of `rds_replication` that logs in with its password cannot open one, and needs an IAM token for one: for an IAM login the proxy gives such a role `REPLICATION` for the moment the backend starts, as it does the password above, and takes it back after the last such login. For that moment the role's other sessions have it too, so they may, for instance, create a physical replication slot with the SQL functions below, which stays until it is dropped; and if Floci stops during it, the role keeps `REPLICATION`. The master cannot give a role `REPLICATION`, as it does not have the attribute itself, except where the master is the bootstrap superuser (see [PostgreSQL master user](#postgresql-master-user)).

Over an ordinary connection, a member of `rds_replication`, directly or through another role, can call the SQL functions that manage and read logical replication slots, as on RDS, whether it logs in with its password or an IAM token: `pg_create_logical_replication_slot()`, `pg_drop_replication_slot()`, `pg_replication_slot_advance()`, `pg_copy_logical_replication_slot()`, `pg_logical_slot_get_changes()`, `pg_logical_slot_peek_changes()`, their `_binary_` forms, and `pg_sync_replication_slots()` on PostgreSQL 17 and later. The membership is read on every call, so after `REVOKE rds_replication` the next call is refused with PostgreSQL's own error (SQLSTATE `42501`), and the role's `REPLICATION` attribute is never changed. A member is refused a physical slot with the same error: `pg_create_physical_replication_slot()`, `pg_copy_physical_replication_slot()`, and dropping or advancing a physical slot. Where the current role is a superuser or has `REPLICATION`, including one switched to with `SET ROLE`, PostgreSQL decides as it does without Floci, physical slots included; any other role that is not a member is refused. To do this Floci renames each of those built-ins in `pg_catalog` with a `floci_` prefix, where a direct call still runs PostgreSQL's own check, and puts a function with the same signature, argument names and defaults under the original name. It calls the built-in with the caller's own privileges for such a role, and otherwise a `SECURITY DEFINER` function that checks the membership and that the role may still execute the function under its original name, so `REVOKE EXECUTE` on it refuses a member too. Both reach the built-in through one more function, with a `floci_call_` prefix, so that a call of `pg_create_logical_replication_slot()` succeeds while other sessions create or drop objects. The function under the original name and the `floci_call_` one get the `EXECUTE` grants the built-in had when Floci installed them. A member needs `EXECUTE` on it for both the role it logged in as and its current role, and on the `floci_call_` function for its current role, since PostgreSQL checks the current role on both and Floci checks the login role. Floci installs them in every database that accepts connections when the instance starts, in each database a snapshot restore recreates before its schema is replayed, and in a database that lacks them, such as one created from `template0`, when a session other than a replication connection opens it. They are not part of a `pg_dump`, but a view created before they were installed that calls one of the built-ins is dumped with its `floci_` name, which a server without them cannot restore. Two things differ from RDS: a refusal is raised from PL/pgSQL, so it carries a `CONTEXT` line, and the membership checked is that of the role the session logged in as (`session_user`), when it is not a superuser, not of a role it switched to with `SET ROLE` or of the owner of a `SECURITY DEFINER` function that calls a slot function.

On MySQL, `AWSAuthenticationPlugin` is proprietary to RDS and ships in no public MySQL build, so
`CREATE USER ... IDENTIFIED WITH AWSAuthenticationPlugin AS 'RDS'` would fail against the container
because the plugin is unavailable. The proxy rewrites that
clause to `IDENTIFIED WITH mysql_native_password AS '*000...0'`, an authentication string no
password hashes to (on MySQL 5.6 to `IDENTIFIED BY PASSWORD '*000...0'`, as that version reads the
hash there). The account is therefore created, can be granted to and can be dropped, but
no password a client knows logs it in, which is what an IAM DB user is: an account whose credentials
come from IAM rather than from MySQL. This is the MySQL counterpart of the empty `rds_iam` role Floci
pre-creates for PostgreSQL.

On a connection that negotiates zstd compression, the proxy forwards command frames unchanged,
including frames with an uncompressed payload. It does not rewrite this IAM user DDL, so the
backend rejects the unsupported `AWSAuthenticationPlugin` on that connection.

For users created through the rewrite, `SHOW CREATE USER` reports the substituted plugin rather
than `AWSAuthenticationPlugin`, so a Terraform or Pulumi refresh sees drift on `auth_plugin`.

MySQL and MariaDB IAM token login is supported over TLS, with the token sent as a
`mysql_clear_password` response, either from the start or after the proxy asks the client to switch
to that plugin. As on RDS, the session is a login of the token's user: `CURRENT_USER()` reports that
user, and its own grants apply. A token for a user that is not an IAM user, the master user
included, or for a user that does not exist, is refused with `Access denied` (error 1045).

Underneath, the proxy logs the backend in as that user with a password only Floci knows, the same
for every IAM user. It is kept with the RDS state, so a snapshot, a restore or a read replica of the
instance logs its IAM users in the same way, and an IAM user renamed with `RENAME USER` stays one, as
on RDS. The first time an IAM user logs in while it still has the `*000...0` hash it was created
with, the proxy, as the master user, gives each of the user's accounts that still has that hash the
password's hash, in one `UPDATE` of the grant table that changes a row only while it still holds
`*000...0`, runs `FLUSH PRIVILEGES` and logs the user in. On MariaDB only the
`mysql_native_password` method of the account changes, so its other authentication methods stay.
After that `SHOW CREATE USER` reports that hash instead of `*000...0`. On MySQL 5.6 the proxy checks
before each login but the master's that every IAM user has its hash as its password, and refuses the
login when it cannot. If the RDS state is lost while
a database keeps its IAM users, their IAM logins are refused until
`ALTER USER ... IDENTIFIED WITH AWSAuthenticationPlugin AS 'RDS'` is run for each of them again.

## Certificate authorities

`DescribeCertificates` lists the Region's RDS certificate authorities, `rds-ca-rsa2048-g1`,
`rds-ca-rsa4096-g1` and `rds-ca-ecc384-g1`, with the thumbprint and validity AWS reports. They are
vendored from the certificate bundles AWS publishes for each Region of the `aws` partition by
`tools/aws/regen_rds_ca_certificates.py`. As the user guide says, ap-south-1, ap-southeast-4,
ca-west-1, eu-central-2, eu-south-2 and il-central-1 offer only `rds-ca-rsa2048-g1`, though their
bundles carry all three. A Region with no vendored entry, such as a GovCloud, China or custom one,
reports us-east-1's certificates under its own ARN.

- `CertificateIdentifier` filters, without regard to case, and an unknown one is
  `CertificateNotFound`. `MaxRecords` (20 to 100) and `Marker` page the list. `Filters` is not taken,
  since the API reference says it isn't supported.
- `DefaultCertificateForNewLaunches` is `rds-ca-rsa2048-g1` until `ModifyCertificates` sets an
  override for the account and Region. The overriding certificate then reports `CustomerOverride`
  true and its `CustomerOverrideValidTill`. `RemoveCustomerOverride` puts RDS's default back.
  Sending both members, or neither, is `InvalidParameterCombination`. AWS doesn't document what it does here, so
  this behavior is a guess.
- `CreateDBInstance`, `RestoreDBInstanceFromDBSnapshot`, `RestoreDBInstanceToPointInTime`,
  `CreateDBInstanceReadReplica` and `ModifyDBInstance` take `CACertificateIdentifier`. An instance
  given none gets the account's default when it is created. An unknown identifier is
  `CertificateNotFound`. A modify changes it at once, as Floci applies every modification
  immediately, and a blank value leaves it as it was. `CertificateRotationRestart` is accepted and
  has no effect.
- Instances report `CACertificateIdentifier` and `CertificateDetails` (`CAIdentifier`, with the
  CA's `ValidTill`, as Floci keeps no per-instance server certificate). An instance stored before
  this was recorded reports `rds-ca-rsa2048-g1`, since an override applies only to instances
  created after it. `AWS::RDS::DBInstance` takes
  `CACertificateIdentifier` and resolves `CertificateDetails.CAIdentifier` and
  `CertificateDetails.ValidTill` in `Fn::GetAtt`.

The identifier is metadata: the auth proxy presents a certificate from Floci's own CA whatever
the instance names, so clients trust Floci's CA (see [TLS / SSL](#tls-ssl)), not AWS's bundle.
Multi-AZ DB clusters do not take `CACertificateIdentifier` yet. A Multi-AZ DB cluster keeps the
`DBClusterInstanceClass`, `AllocatedStorage`, `StorageType` and `Iops` that `CreateDBCluster` gives
its instances, with `io1` where no type is given (the API reference's default), and
`DescribeDBClusters` reports them. `ModifyDBCluster` sets the ones it names; a cluster restored from
a snapshot takes the snapshot's class, storage and type, and one restored to a point in time its
source's four, under what the restore request names. A restore checks its `StorageType` for the
cluster's engine, and that its `Iops` is above 0, as `CreateDBCluster` does, before the cluster exists.

## TLS / SSL

The RDS auth proxy terminates TLS itself (the backend container stays plaintext). It presents
a non-CA server certificate followed by Floci's shared root CA, so strict TLS
clients can validate an end-entity certificate rather than being asked to accept a CA as a server.
The server certificate's Subject Alternative Names cover every advertised DB instance, cluster,
or RDS Proxy host: the Docker bridge IP, `host.docker.internal`, `localhost`, or whatever
`rds.endpointHost` resolves to. A PostgreSQL database whose parameter group sets `rds.force_ssl`
to `1` refuses connections that do not negotiate TLS; see [Parameter groups](#parameter-groups).

The shared CA is the same one used by ACM, IoT, and EKS. It is persisted at
`{storage.persistent-path}/tls/floci-root-ca.crt`, with its owner-only private key in
`floci-root-ca.key`. The server certificate is issued in memory on startup and when a new host
appears, and renewed before expiry during TLS use; its SAN list is recorded in `rds-ca.metadata.json`.
Renewal preserves the CA and SANs. If the CA itself expires, the proxy refuses new TLS use
rather than silently changing client trust; restart to regenerate the unusable CA and trust its replacement.
The shared CA certificate and key do not change during SAN growth or restarts. Missing or
corrupt SAN metadata is rebuilt without replacing a valid
CA. An invalid or unusable CA/key pair is replaced with a warning; only then must clients trust
the replacement CA again.

The proxy also writes the shared root certificate to `tls/rds-ca.crt`, preserving existing
`PGSSLROOTCERT` and MySQL `--ssl-ca` paths. This compatibility copy is refreshed when the proxy
initializes, even if the old RDS certificate is expired or corrupt. The unused `rds-ca.key`
is removed; the shared CA key and existing `rds-ca.metadata.json` SAN list are retained.
The shared certificate is also available from `GET /_floci/ca.pem`.

The proxy logs the shared certificate path when it first issues a server certificate:

```
RDS proxy TLS: for sslmode=verify-full set PGSSLROOTCERT=./data/tls/floci-root-ca.crt
```

Because the SAN matches the address you actually connect to, `verify-full` (the same level
Aurora enforces in AWS) works locally too, without falling back to `sslmode=disable` just to
exercise the same connection-string settings you use in production:

```bash
# PostgreSQL
PGSSLROOTCERT=./data/tls/floci-root-ca.crt psql "host=localhost port=7001 user=admin sslmode=verify-full"

# MySQL / MariaDB
mysql -h 127.0.0.1 -P 7002 -u root -psecret123 \
  --ssl-mode=VERIFY_IDENTITY --ssl-ca=./data/tls/floci-root-ca.crt
```

### IAM lifecycle resources and tags

With IAM enforcement enabled, RDS request-resource mappings cover the complete
namespace generated from AWS's Service Authorization Reference and pinned
botocore models. Parameter groups, subnet groups, DB instances and DB clusters
use their named ARNs. Stored proxy and endpoint identities are resolved from
request names, and target group lookups include the owning proxy. ARN-valued
members, including `RemoveFromGlobalCluster`'s `DbClusterIdentifier`, are checked
as ARNs, and a cluster that member gives by its name on that cluster's. Unfiltered
describe requests continue to require a wildcard grant.

For modeled taggable RDS resources (including endpoints and proxies) and
DocumentDB clusters, instances and snapshots sharing the RDS ARN namespace,
supported `aws:ResourceTag` and RDS resource-specific tag conditions read stored
tags from the exact target ARN's account, Region and partition. IAM and tagging
share resource lookup dispatch. IAM reads neither create defaults nor migrate
legacy records; named lookups use direct account-scoped keys, and generated
proxy identities only search their owning account. Create-time request tags
remain separate from existing-resource tags. Resource types without modeled
storage retain the generated wildcard fallback when no stored identity exists.

## Multi-AZ and port changes

`ModifyDBInstance` turns `MultiAZ` on and off at once. Turning it on needs a DB subnet group that contains
the primary zone and at least one other. On a cluster member the parameter is ignored, as the cluster places it.
`DBPortNumber` changes the port the endpoint reports when `FLOCI_SERVICES_RDS_ADVERTISE_REQUESTED_PORT` is on. It is
refused with `InvalidParameterCombination` for a cluster member, for an instance served in its VPC and for a port of
the auth proxy range, as Floci cannot move those endpoints.

## Network type

`CreateDBInstance` and `ModifyDBInstance` store `NetworkType`, and the instance reports it, `IPV4` when none was given.
Another value than `IPV4` or `DUAL`, and `DUAL` in a DB subnet group with a subnet that has no IPv6 CIDR block, are
refused with `NetworkTypeNotSupported` before anything changes. The endpoint is served over IPv4 whatever the type.

## Multi-AZ subnet changes

Moving a standalone Multi-AZ instance to another DB subnet group requires the group to contain
the primary zone and at least one other zone. Editing an in-use subnet group keeps every primary
zone and updates standby placement within the remaining zones. A rejected placement change leaves
the subnet group and instance settings unchanged. Single-AZ instances can still use one-zone groups.
