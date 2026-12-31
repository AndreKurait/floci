package io.floci.aws.services.rds;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.docdb.DocDbService;
import io.floci.aws.services.docdb.model.DocDbCluster;
import io.floci.aws.services.docdb.model.DocDbClusterSnapshot;
import io.floci.aws.services.docdb.model.DocDbInstance;
import io.floci.aws.services.neptune.NeptuneService;
import io.floci.aws.services.neptune.model.NeptuneCluster;
import io.floci.aws.services.neptune.model.NeptuneClusterSettings;
import io.floci.aws.services.neptune.model.NeptuneClusterSnapshot;
import io.floci.aws.services.neptune.model.NeptuneInstance;
import io.floci.aws.services.rds.export.RdsExportTaskService;
import io.floci.aws.services.rds.model.BlueGreenDeployment;
import io.floci.aws.services.rds.model.DatabaseEngine;
import io.floci.aws.services.rds.model.DbCluster;
import io.floci.aws.services.rds.model.DbClusterSnapshot;
import io.floci.aws.services.rds.model.DbInstance;
import io.floci.aws.services.rds.model.DbSnapshot;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RdsStoredResourceArnsTest {
    @Test
    void anUntaggedOwnerDoesNotBorrowTagsFromALegacyArnCollision() {
        String arn = "arn:aws:rds:us-east-1:000000000000:cluster:shared";
        RdsService rds = mock(RdsService.class);
        DocDbService docdb = mock(DocDbService.class);
        NeptuneService neptune = mock(NeptuneService.class);
        RdsStoredResourceArns lookup = new RdsStoredResourceArns(rds, docdb, neptune,
                mock(RdsExportTaskService.class), mock(RegionResolver.class));
        when(rds.storedTags(arn)).thenReturn(Map.of("Owner", "rds"));
        when(docdb.storedResourceTags(arn)).thenReturn(Optional.of(Map.of()));
        assertEquals(Map.of(), lookup.storedTags(arn));
        when(docdb.storedResourceTags(arn)).thenReturn(Optional.empty());
        assertEquals(Map.of("Owner", "rds"), lookup.storedTags(arn));
        when(neptune.storedTags(arn)).thenReturn(Optional.of(Map.of("Owner", "neptune")));
        assertEquals(Map.of("Owner", "neptune"), lookup.storedTags(arn));
    }

    @Test
    void aDocumentDbOrNeptuneInstanceIsRecordedAsTheServiceThatOwnsItDescribesIt() {
        String arn = "arn:aws:rds:us-east-1:000000000000:db:shared";
        RdsService rds = mock(RdsService.class);
        DocDbService docdb = mock(DocDbService.class);
        NeptuneService neptune = mock(NeptuneService.class);
        RdsStoredResourceArns lookup = new RdsStoredResourceArns(rds, docdb, neptune,
                mock(RdsExportTaskService.class), mock(RegionResolver.class));
        DocDbInstance instance = new DocDbInstance();
        instance.setDbInstanceClass("db.r5.large");
        when(docdb.storedInstance(arn)).thenReturn(Optional.of(instance));
        when(docdb.storageEncrypted(instance)).thenReturn(true);
        List<String> members = List.of("DBInstanceClass", "Engine", "MultiAZ", "StorageEncrypted", "Iops");
        assertEquals(Map.of("DBInstanceClass", List.of("db.r5.large"), "Engine", List.of("docdb"),
                "MultiAZ", List.of("false"), "StorageEncrypted", List.of("true")), lookup.recordedValues(arn, members));
        NeptuneInstance graph = new NeptuneInstance();
        graph.setDbInstanceClass("db.r6g.large");
        when(neptune.storedInstance(arn)).thenReturn(Optional.of(graph));
        assertEquals(Map.of("DBInstanceClass", List.of("db.r6g.large"), "Engine", List.of("neptune"),
                "MultiAZ", List.of("false"), "StorageEncrypted", List.of("false")), lookup.recordedValues(arn, members));
        when(neptune.storedInstance(arn)).thenReturn(Optional.empty());
        when(docdb.storedInstance(arn)).thenReturn(Optional.empty());
        when(rds.storedInstance(arn)).thenReturn(Optional.empty());
        assertEquals(Map.of(), lookup.recordedValues(arn, members));
        assertFalse(lookup.held(arn));
    }

    /**
     * A DocumentDB or Neptune cluster or cluster snapshot, of the same ARN namespace, is held as its service describes
     * it: its engine and its encryption, and no storage size, Provisioned IOPS or class, so a restore of it takes a
     * key's unset value.
     */
    @Test
    void aDocumentDbOrNeptuneClusterOrClusterSnapshotIsHeldWithNoStorageOfItsOwn() {
        String cluster = "arn:aws:rds:us-east-1:000000000000:cluster:documents";
        String snapshot = "arn:aws:rds:us-east-1:000000000000:cluster-snapshot:documents-nightly";
        RdsService rds = mock(RdsService.class);
        DocDbService docdb = mock(DocDbService.class);
        NeptuneService neptune = mock(NeptuneService.class);
        RdsStoredResourceArns lookup = new RdsStoredResourceArns(rds, docdb, neptune,
                mock(RdsExportTaskService.class), mock(RegionResolver.class));
        DocDbCluster held = new DocDbCluster();
        held.setStorageEncrypted(true);
        when(docdb.storedCluster(cluster)).thenReturn(Optional.of(held));
        when(docdb.storedClusterSnapshot(snapshot)).thenReturn(Optional.of(new DocDbClusterSnapshot()));
        List<String> members = List.of("DBClusterInstanceClass", "AllocatedStorage", "Iops", "Engine",
                "StorageEncrypted");
        assertEquals(Map.of("Engine", List.of("docdb"), "StorageEncrypted", List.of("true")),
                lookup.recordedValues(cluster, members));
        assertEquals(Map.of("Engine", List.of("docdb"), "StorageEncrypted", List.of("false")),
                lookup.recordedValues(snapshot, members));
        List<String> storage = List.of("DBClusterInstanceClass", "AllocatedStorage", "Iops");
        assertEquals(Map.of(), lookup.recordedValues(cluster, storage));
        assertTrue(lookup.held(cluster));
        assertTrue(lookup.held(snapshot));
        NeptuneCluster graph = new NeptuneCluster();
        graph.setStorageEncrypted(true);
        when(neptune.storedCluster(cluster)).thenReturn(Optional.of(graph));
        when(neptune.storedClusterSnapshot(snapshot)).thenReturn(Optional.of(graphSnapshot(snapshot)));
        for (String arn : List.of(cluster, snapshot)) {
            assertEquals(Map.of("Engine", List.of("neptune"), "StorageEncrypted", List.of("true")),
                    lookup.recordedValues(arn, members), arn);
            assertTrue(lookup.held(arn), arn);
        }
        when(neptune.storedCluster(cluster)).thenReturn(Optional.empty());
        when(docdb.storedCluster(cluster)).thenReturn(Optional.empty());
        assertFalse(lookup.held(cluster));
    }

    private static NeptuneClusterSnapshot graphSnapshot(String arn) {
        NeptuneClusterSettings settings = new NeptuneClusterSettings(null, null, null, null, null, null, null, null,
                true, null, null, null, null, null, null, null, null, null);
        return new NeptuneClusterSnapshot("nightly", arn, "graph", "arn:aws:rds:us-east-1:000000000000:cluster:graph",
                "1.3.2.1", false, Instant.EPOCH, Instant.EPOCH, settings, Map.of(), true, null);
    }

    /** A cluster found by its resource ID records what it holds, not what a live one that has its ARN now does. */
    @Test
    void aClusterFoundByItsResourceIdRecordsWhatTheOneOfThatIdHolds() {
        String arn = "arn:aws:rds:us-east-1:000000000000:cluster:pool";
        RdsService rds = mock(RdsService.class);
        RdsStoredResourceArns lookup = new RdsStoredResourceArns(rds, mock(DocDbService.class),
                mock(NeptuneService.class), mock(RdsExportTaskService.class), mock(RegionResolver.class));
        DbCluster deleted = new DbCluster();
        deleted.setDbClusterArn(arn);
        deleted.setDbClusterInstanceClass("db.m5d.large");
        deleted.setAllocatedStorage(100);
        when(rds.storedClusterByResourceId("cluster-GONE", "us-east-1")).thenReturn(Optional.of(deleted));
        when(rds.storedClusterByResourceId("cluster-NONE", "us-east-1")).thenReturn(Optional.empty());
        List<String> member = List.of("SourceDbClusterResourceId");
        List<String> storage = List.of("DBClusterInstanceClass", "AllocatedStorage");
        assertEquals(Optional.of(arn), lookup.findByMembers("cluster", member, List.of("cluster-GONE"), "us-east-1"));
        assertEquals(Map.of("DBClusterInstanceClass", List.of("db.m5d.large"), "AllocatedStorage", List.of("100")),
                lookup.foundRecordedValues(arn, "cluster", member, List.of("cluster-GONE"), "us-east-1", storage));
        assertEquals(Optional.empty(), lookup.findByMembers("cluster", member, List.of("cluster-NONE"), "us-east-1"));
        assertEquals(Map.of(),
                lookup.foundRecordedValues(arn, "cluster", member, List.of("cluster-NONE"), "us-east-1", storage));
    }

    /** What a cluster is restored from is asked of the service the request goes to, which is the one that has it. */
    @Test
    void theSourceOfARestoredClusterIsTheOneOfTheServiceThatHasIt() {
        String named = "arn:aws:rds:us-east-1:000000000000:cluster-snapshot:Nightly";
        String stored = "arn:aws:rds:us-east-1:000000000000:cluster-snapshot:nightly";
        RdsService rds = mock(RdsService.class);
        DocDbService docdb = mock(DocDbService.class);
        NeptuneService neptune = mock(NeptuneService.class);
        RdsStoredResourceArns lookup = new RdsStoredResourceArns(rds, docdb, neptune,
                mock(RdsExportTaskService.class), new RegionResolver("us-east-1", "000000000000"));
        String restore = "rds:RestoreDBClusterFromSnapshot";
        when(rds.sourceArns(any(), any(), any(), any(), any())).thenReturn(List.of("of RDS"));
        assertEquals(List.of("of RDS"),
                lookup.sourceArns(restore, "SnapshotIdentifier", "Nightly", "us-east-1", List.of(named)));
        DocDbClusterSnapshot document = new DocDbClusterSnapshot();
        document.setDbClusterSnapshotArn(stored + "-documents");
        when(docdb.hasClusterSnapshot("Nightly", "us-east-1")).thenReturn(true);
        when(docdb.getDbClusterSnapshot("Nightly")).thenReturn(document);
        assertEquals(List.of(stored + "-documents"),
                lookup.sourceArns(restore, "SnapshotIdentifier", "Nightly", "us-east-1", List.of(named)));
        when(neptune.hasClusterSnapshot("Nightly")).thenReturn(true);
        when(neptune.getDbClusterSnapshot("Nightly")).thenReturn(graphSnapshot(stored));
        assertEquals(List.of(stored),
                lookup.sourceArns(restore, "SnapshotIdentifier", "Nightly", "us-east-1", List.of(named)));

        String cluster = "arn:aws:rds:us-east-1:000000000000:cluster:documents";
        when(docdb.hasCluster("documents", "us-east-1")).thenReturn(true);
        assertEquals(List.of(cluster), lookup.sourceArns("rds:RestoreDBClusterToPointInTime",
                "SourceDBClusterIdentifier", "documents", "us-east-1", List.of(cluster.toUpperCase(Locale.ROOT))));
        // A read replica is RDS's alone.
        assertEquals(List.of("of RDS"), lookup.sourceArns("rds:CreateDBInstanceReadReplica",
                "SourceDBClusterIdentifier", "documents", "us-east-1", List.of(cluster)));
    }

    /**
     * A DB instance the table finds is the one RDS holds of the resource ID the request names, the one member the
     * table finds a DB instance by; another type is found by its names as before.
     */
    @Test
    void aDbInstanceTheTableFindsIsTheOneOfTheResourceIdTheRequestNames() {
        String arn = "arn:aws:rds:us-east-1:000000000000:db:source";
        RdsService rds = mock(RdsService.class);
        RdsStoredResourceArns lookup = new RdsStoredResourceArns(rds, mock(DocDbService.class),
                mock(NeptuneService.class), mock(RdsExportTaskService.class), mock(RegionResolver.class));
        when(rds.storedInstanceArnByResourceId("db-SOURCE", "us-east-1")).thenReturn(Optional.of(arn));
        List<String> member = List.of("SourceDbiResourceId");
        assertEquals(Optional.of(arn), lookup.findByMembers("db", member, List.of("db-SOURCE"), "us-east-1"));
        assertEquals(Optional.empty(), lookup.findByMembers("db", member, List.of("db-GONE"), "us-east-1"));
        assertEquals(Optional.empty(), lookup.findByMembers("db", member, List.of(), "us-east-1"));
        String proxy = "arn:aws:rds:us-east-1:000000000000:db-proxy:prx-1";
        when(rds.findStoredArn("proxy", List.of("shop"), "us-east-1")).thenReturn(Optional.of(proxy));
        assertEquals(Optional.of(proxy), lookup.findByMembers("proxy", List.of("DBProxyName"), List.of("shop"),
                "us-east-1"));
    }

    /**
     * A DB snapshot is recorded as what it holds of the instance it was taken from, under the instance's members: its
     * class, engine, Provisioned IOPS and database name, what a restore leaving them out takes ("Default: The same
     * DBInstanceClass as the original DB instance.", "Default: The same as source"). One kept before Floci kept a
     * snapshot's IOPS, on a storage type carrying them, records Iops with no value, what it held not being known.
     */
    @Test
    void aSnapshotIsRecordedAsWhatItHoldsOfTheInstanceItWasTakenFrom() {
        String arn = "arn:aws:rds:us-east-1:000000000000:snapshot:nightly";
        RdsService rds = mock(RdsService.class);
        RdsStoredResourceArns lookup = new RdsStoredResourceArns(rds, mock(DocDbService.class),
                mock(NeptuneService.class), mock(RdsExportTaskService.class), mock(RegionResolver.class));
        DbSnapshot snapshot = new DbSnapshot();
        snapshot.setDbInstanceClass("db.t3.micro");
        snapshot.setEngine(DatabaseEngine.POSTGRES);
        snapshot.setDbName("orders");
        when(rds.storedSnapshot(arn)).thenReturn(Optional.of(snapshot));
        List<String> members = List.of("DBInstanceClass", "Engine", "Iops", "DBName");
        assertEquals(Map.of("DBInstanceClass", List.of("db.t3.micro"), "Engine", List.of("postgres"),
                "DBName", List.of("orders")), lookup.recordedValues(arn, members));
        snapshot.setStorageType("io1");
        snapshot.setIops(2000);
        assertEquals(List.of("2000"), lookup.recordedValues(arn, members).get("Iops"));
        snapshot.setIops(null);
        assertEquals(List.of(), lookup.recordedValues(arn, members).get("Iops"));
        when(rds.storedSnapshot(arn)).thenReturn(Optional.empty());
        assertEquals(Map.of(), lookup.recordedValues(arn, members));
    }

    /**
     * A Multi-AZ DB cluster snapshot records what an instance or a cluster restored from it takes: the class of the
     * cluster's instances, as the instance's and the cluster's member, its engine and storage. It keeps no Provisioned
     * IOPS, so on a storage type carrying them Iops is recorded with no value, and on another it is not recorded.
     */
    @Test
    void aMultiAzClusterSnapshotIsRecordedAsWhatARestoredInstanceTakesOfIt() {
        String arn = "arn:aws:rds:us-east-1:000000000000:cluster-snapshot:multi-snap";
        RdsService rds = mock(RdsService.class);
        RdsStoredResourceArns lookup = new RdsStoredResourceArns(rds, mock(DocDbService.class),
                mock(NeptuneService.class), mock(RdsExportTaskService.class), mock(RegionResolver.class));
        DbClusterSnapshot snapshot = new DbClusterSnapshot();
        snapshot.setDbClusterInstanceClass("db.m6gd.large");
        snapshot.setEngineIdentifier("postgres");
        snapshot.setAllocatedStorage(100);
        snapshot.setStorageType("gp2");
        snapshot.setDatabaseName("orders");
        when(rds.storedClusterSnapshot(arn)).thenReturn(Optional.of(snapshot));
        List<String> members = List.of("DBInstanceClass", "DBClusterInstanceClass", "Engine", "Iops",
                "AllocatedStorage", "DBName");
        assertEquals(Map.of("DBInstanceClass", List.of("db.m6gd.large"), "DBClusterInstanceClass",
                List.of("db.m6gd.large"), "Engine", List.of("postgres"), "AllocatedStorage", List.of("100"),
                "DBName", List.of("orders")), lookup.recordedValues(arn, members));
        snapshot.setStorageType("io1");
        assertEquals(List.of(), lookup.recordedValues(arn, members).get("Iops"));
        when(rds.storedClusterSnapshot(arn)).thenReturn(Optional.empty());
        assertEquals(Map.of(), lookup.recordedValues(arn, members));
    }

    /**
     * A DB instance found by its resource ID records what RDS holds of that ID: what the automated backup retained
     * after its deletion holds of it, though a live instance of its name holds the ARN the find answered with, and the
     * live instance's description where it is live. Another type records what its ARN does.
     */
    @Test
    void aDbInstanceFoundByItsResourceIdRecordsWhatTheOneHoldingThatIdHolds() {
        String arn = "arn:aws:rds:us-east-1:000000000000:db:source";
        RdsService rds = mock(RdsService.class);
        RdsStoredResourceArns lookup = new RdsStoredResourceArns(rds, mock(DocDbService.class),
                mock(NeptuneService.class), mock(RdsExportTaskService.class), mock(RegionResolver.class));
        DbInstance retained = new DbInstance();
        retained.setDbInstanceClass("db.t3.large");
        retained.setEngine(DatabaseEngine.POSTGRES);
        DbInstance live = new DbInstance();
        live.setDbInstanceClass("db.t3.micro");
        live.setEngine(DatabaseEngine.MYSQL);
        when(rds.storedInstanceByResourceId("db-RETAINED", "us-east-1")).thenReturn(Optional.of(retained));
        when(rds.storedInstanceByResourceId("db-LIVE", "us-east-1")).thenReturn(Optional.of(live));
        when(rds.storedInstance(arn)).thenReturn(Optional.of(live));
        List<String> member = List.of("SourceDbiResourceId");
        List<String> recorded = List.of("DBInstanceClass", "Engine");
        assertEquals(Map.of("DBInstanceClass", List.of("db.t3.large"), "Engine", List.of("postgres")),
                lookup.foundRecordedValues(arn, "db", member, List.of("db-RETAINED"), "us-east-1", recorded));
        assertEquals(Map.of("DBInstanceClass", List.of("db.t3.micro"), "Engine", List.of("mysql")),
                lookup.foundRecordedValues(arn, "db", member, List.of("db-LIVE"), "us-east-1", recorded));
        assertEquals(Map.of(), lookup.foundRecordedValues(arn, "db", member, List.of("db-GONE"), "us-east-1",
                recorded));
        assertEquals(Map.of(), lookup.foundRecordedValues(arn, "db", member, List.of(), "us-east-1", recorded));
        String snapshot = "arn:aws:rds:us-east-1:000000000000:snapshot:nightly";
        DbSnapshot nightly = new DbSnapshot();
        nightly.setDbInstanceClass("db.t3.small");
        nightly.setEngine(DatabaseEngine.MYSQL);
        when(rds.storedSnapshot(snapshot)).thenReturn(Optional.of(nightly));
        assertEquals(Map.of("DBInstanceClass", List.of("db.t3.small"), "Engine", List.of("mysql")),
                lookup.foundRecordedValues(snapshot, "snapshot", List.of("DBSnapshotIdentifier"),
                        List.of("nightly"), "us-east-1", recorded));
    }

    /**
     * A DB cluster is recorded as DescribeDBClusters reports what a point-in-time restore or a read replica of it
     * takes: the class of its instances, as the cluster's and the instance's member, its storage and its Provisioned
     * IOPS, none of them for an Aurora cluster holding none; and what a blue/green deployment's copy of it keeps, its
     * engine and its encryption, and no database name or Multi-AZ setting. One on a storage type carrying IOPS that has
     * none recorded records Iops with no value.
     */
    @Test
    void aClusterIsRecordedAsWhatARestoreOrAReplicaOfItTakes() {
        String arn = "arn:aws:rds:us-east-1:000000000000:cluster:multi";
        RdsService rds = mock(RdsService.class);
        RdsStoredResourceArns lookup = new RdsStoredResourceArns(rds, mock(DocDbService.class),
                mock(NeptuneService.class), mock(RdsExportTaskService.class), mock(RegionResolver.class));
        DbCluster cluster = new DbCluster();
        cluster.setDbClusterInstanceClass("db.m6gd.large");
        cluster.setAllocatedStorage(200);
        cluster.setIops(3000);
        when(rds.storedCluster(arn)).thenReturn(Optional.of(cluster));
        List<String> members = List.of("DBClusterInstanceClass", "DBInstanceClass", "AllocatedStorage", "Iops");
        assertEquals(Map.of("DBClusterInstanceClass", List.of("db.m6gd.large"), "DBInstanceClass",
                List.of("db.m6gd.large"), "AllocatedStorage", List.of("200"), "Iops", List.of("3000")),
                lookup.recordedValues(arn, members));
        cluster.setEngineIdentifier("aurora-postgresql");
        cluster.setStorageEncrypted(true);
        cluster.setDatabaseName("orders");
        cluster.setMultiAz(true);
        List<String> copied = List.of("Engine", "DBName", "MultiAZ", "StorageEncrypted");
        assertEquals(Map.of("Engine", List.of("aurora-postgresql"), "StorageEncrypted", List.of("true")),
                lookup.recordedValues(arn, copied));
        cluster.setStorageType("io1");
        cluster.setIops(null);
        assertEquals(List.of(), lookup.recordedValues(arn, members).get("Iops"));
        when(rds.storedCluster(arn)).thenReturn(Optional.of(new DbCluster()));
        assertEquals(Map.of(), lookup.recordedValues(arn, members));
        when(rds.storedCluster(arn)).thenReturn(Optional.empty());
        assertEquals(Map.of(), lookup.recordedValues(arn, members));
    }

    /**
     * A blue/green deployment is recorded as the Source DescribeBlueGreenDeployments reports, the database a switchover
     * or a deletion of it acts on beside the deployment.
     */
    @Test
    void aBlueGreenDeploymentIsRecordedAsTheDatabaseItWasMadeFrom() {
        String arn = "arn:aws:rds:us-east-1:000000000000:deployment:bgd-1";
        RdsService rds = mock(RdsService.class);
        RdsStoredResourceArns lookup = new RdsStoredResourceArns(rds, mock(DocDbService.class),
                mock(NeptuneService.class), mock(RdsExportTaskService.class), mock(RegionResolver.class));
        BlueGreenDeployment deployment = new BlueGreenDeployment();
        deployment.setSource("arn:aws:rds:us-east-1:000000000000:db:blue");
        when(rds.storedBlueGreenDeployment(arn)).thenReturn(Optional.of(deployment));
        assertEquals(Map.of("Source", List.of("arn:aws:rds:us-east-1:000000000000:db:blue")),
                lookup.recordedValues(arn, List.of("Source")));
        when(rds.storedBlueGreenDeployment(arn)).thenReturn(Optional.empty());
        assertEquals(Map.of(), lookup.recordedValues(arn, List.of("Source")));
    }

    /**
     * An automated backup is recorded as what it holds of the instance it was kept of: its class, which a retained
     * one includes "like allocated storage and DB instance class", its engine, its Provisioned IOPS and the name of
     * the database its data holds.
     */
    @Test
    void anAutomatedBackupIsRecordedAsWhatItHoldsOfTheInstanceItWasKeptOf() {
        String arn = "arn:aws:rds:us-east-1:000000000000:auto-backup:ab-source";
        RdsService rds = mock(RdsService.class);
        RdsStoredResourceArns lookup = new RdsStoredResourceArns(rds, mock(DocDbService.class),
                mock(NeptuneService.class), mock(RdsExportTaskService.class), mock(RegionResolver.class));
        DbInstance instance = new DbInstance();
        instance.setDbInstanceClass("db.r5.large");
        instance.setEngine(DatabaseEngine.MYSQL);
        instance.setStorageType("io1");
        instance.setIops(4000);
        instance.setDbName("ledger");
        when(rds.storedBackupInstance(arn)).thenReturn(Optional.of(instance));
        List<String> members = List.of("DBInstanceClass", "Engine", "Iops", "DBName");
        assertEquals(Map.of("DBInstanceClass", List.of("db.r5.large"), "Engine", List.of("mysql"),
                "Iops", List.of("4000"), "DBName", List.of("ledger")), lookup.recordedValues(arn, members));
        when(rds.storedBackupInstance(arn)).thenReturn(Optional.empty());
        assertEquals(Map.of(), lookup.recordedValues(arn, members));
    }
}
