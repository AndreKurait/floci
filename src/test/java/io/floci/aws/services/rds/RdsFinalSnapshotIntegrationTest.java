package io.floci.aws.services.rds;

import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.DBClusterSnapshot;
import software.amazon.awssdk.services.rds.model.DBSnapshot;
import software.amazon.awssdk.services.rds.model.DeleteDbInstanceRequest;
import software.amazon.awssdk.services.rds.model.RdsException;
import software.amazon.awssdk.services.rds.model.Tag;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import static io.floci.aws.testing.RdsRequests.rdsClient;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * DeleteDBInstance and DeleteDBCluster take the final snapshot {@code FinalDBSnapshotIdentifier} names before they
 * delete anything, and a request has to name one or skip it, for RDS, DocumentDB and Neptune alike.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class RdsFinalSnapshotIntegrationTest {

    private static final AtomicLong ACCOUNTS = new AtomicLong(742300000000L);
    private static final Tag TEAM = Tag.builder().key("team").value("shop").build();

    private final String account = Long.toString(ACCOUNTS.incrementAndGet());
    private RdsClient rds;

    @BeforeEach
    void openClient() {
        rds = rdsClient("us-east-1", account);
    }

    /** What a test leaves keeps its proxy port, which the next class may expect to be free. */
    @AfterEach
    void deleteDatabases() {
        rds.describeDBInstances().dbInstances().forEach(instance -> rds.deleteDBInstance(request ->
                request.dbInstanceIdentifier(instance.dbInstanceIdentifier()).skipFinalSnapshot(true)));
        rds.describeDBClusters().dbClusters().forEach(cluster -> rds.deleteDBCluster(request ->
                request.dbClusterIdentifier(cluster.dbClusterIdentifier()).skipFinalSnapshot(true)));
        rds.close();
    }

    @Test
    void anInstanceLeavesItsFinalSnapshot() {
        createInstance("shop", true);

        rds.deleteDBInstance(request -> request.dbInstanceIdentifier("shop").finalDBSnapshotIdentifier("Shop-Last"));

        assertEquals(List.of(), rds.describeDBInstances().dbInstances());
        DBSnapshot last = rds.describeDBSnapshots(request -> request.dbSnapshotIdentifier("shop-last")).dbSnapshots()
                .getFirst();
        assertEquals("shop", last.dbInstanceIdentifier());
        assertEquals("manual", last.snapshotType());
        assertEquals("available", last.status());
        assertEquals(List.of(TEAM), last.tagList());
        rds.restoreDBInstanceFromDBSnapshot(request -> request.dbInstanceIdentifier("shop")
                .dbSnapshotIdentifier("shop-last"));
        assertEquals("shopadmin", rds.describeDBInstances(request -> request.dbInstanceIdentifier("shop"))
                .dbInstances().getFirst().masterUsername());
    }

    @ParameterizedTest
    @CsvSource({"aurora-postgresql", "docdb", "neptune"})
    void aClusterLeavesItsFinalSnapshot(String engine) {
        createCluster(engine);

        rds.deleteDBCluster(request -> request.dbClusterIdentifier("shop").finalDBSnapshotIdentifier("Shop-Last"));

        assertEquals(List.of(), rds.describeDBClusters().dbClusters());
        DBClusterSnapshot last = rds.describeDBClusterSnapshots(request ->
                request.dbClusterSnapshotIdentifier("shop-last")).dbClusterSnapshots().getFirst();
        assertEquals("shop", last.dbClusterIdentifier());
        assertEquals("manual", last.snapshotType());
        assertEquals("available", last.status());
        assertEquals(List.of(TEAM), rds.listTagsForResource(request -> request.resourceName(
                last.dbClusterSnapshotArn())).tagList());
        rds.restoreDBClusterFromSnapshot(request -> request.dbClusterIdentifier("shop").engine(engine)
                .snapshotIdentifier("shop-last"));
        assertEquals(1, rds.describeDBClusters(request -> request.dbClusterIdentifier("shop")).dbClusters().size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"postgres", "aurora-postgresql", "docdb", "neptune"})
    void aDeleteNamesASnapshotOrSkipsIt(String engine) {
        boolean instance = "postgres".equals(engine);
        if (instance) {
            createInstance("shop", false);
            rds.createDBSnapshot(request -> request.dbInstanceIdentifier("shop").dbSnapshotIdentifier("taken"));
        } else {
            createCluster(engine);
            rds.createDBClusterSnapshot(request -> request.dbClusterIdentifier("shop")
                    .dbClusterSnapshotIdentifier("taken"));
        }

        refused("InvalidParameterCombination", () -> delete(instance, null, null));
        refused("InvalidParameterCombination", () -> delete(instance, false, null));
        refused("InvalidParameterCombination", () -> delete(instance, true, "last"));
        for (String malformed : List.of("1st", "last-", "the--last", "last_one", "a".repeat(256))) {
            refused("InvalidParameterValue", () -> delete(instance, null, malformed));
        }
        refused(instance ? "DBSnapshotAlreadyExists" : "DBClusterSnapshotAlreadyExistsFault",
                () -> delete(instance, null, "taken"));

        assertEquals("available", instance
                ? rds.describeDBInstances().dbInstances().getFirst().dbInstanceStatus()
                : rds.describeDBClusters().dbClusters().getFirst().status());
        delete(instance, true, null);
        assertEquals(1, instance ? rds.describeDBSnapshots().dbSnapshots().size()
                : rds.describeDBClusterSnapshots().dbClusterSnapshots().size());
    }

    /** The snapshots of the three services share their ARNs, so none is made under the name of another service's. */
    @ParameterizedTest
    @CsvSource({"docdb,aurora-postgresql", "neptune,aurora-postgresql", "aurora-postgresql,docdb",
            "aurora-postgresql,neptune", "docdb,neptune"})
    void aFinalSnapshotLeavesTheSnapshotsOfAnotherServiceAlone(String other, String engine) {
        createCluster("other", other);
        rds.createDBClusterSnapshot(request -> request.dbClusterIdentifier("other")
                .dbClusterSnapshotIdentifier("taken"));
        createCluster(engine);

        refused("DBClusterSnapshotAlreadyExistsFault", () -> delete(false, null, "Taken"));

        assertEquals("available", rds.describeDBClusters(request -> request.dbClusterIdentifier("shop")).dbClusters()
                .getFirst().status());
        delete(false, null, "last");
        rds.restoreDBClusterFromSnapshot(request -> request.dbClusterIdentifier("restored").engine(other)
                .snapshotIdentifier("taken"));
        rds.restoreDBClusterFromSnapshot(request -> request.dbClusterIdentifier("shop").engine(engine)
                .snapshotIdentifier("last"));
        refused("DBClusterNotFoundFault", () -> rds.deleteDBCluster(request -> request.dbClusterIdentifier("gone")
                .finalDBSnapshotIdentifier("taken")));
    }

    @Test
    void aCopyLeavesTheSnapshotsOfAnotherServiceAlone() {
        createCluster("other", "docdb");
        createCluster("aurora-postgresql");
        for (String cluster : List.of("other", "shop")) {
            rds.createDBClusterSnapshot(request -> request.dbClusterIdentifier(cluster)
                    .dbClusterSnapshotIdentifier("of-" + cluster));
        }

        refused("DBClusterSnapshotAlreadyExistsFault", () -> rds.copyDBClusterSnapshot(request ->
                request.sourceDBClusterSnapshotIdentifier("of-shop").targetDBClusterSnapshotIdentifier("of-other")));

        assertEquals("docdb", rds.describeDBClusterSnapshots(request ->
                request.dbClusterSnapshotIdentifier("of-other")).dbClusterSnapshots().getFirst().engine());
    }

    /** "If you delete a read replica or an RDS Custom instance, you must enable this setting." */
    @Test
    void aReadReplicaHasNoFinalSnapshot() {
        createInstance("shop", false);
        rds.createDBInstanceReadReplica(request -> request.dbInstanceIdentifier("reader")
                .sourceDBInstanceIdentifier("shop"));

        for (Consumer<DeleteDbInstanceRequest.Builder> delete : List.<Consumer<DeleteDbInstanceRequest.Builder>>of(
                request -> { }, request -> request.finalDBSnapshotIdentifier("last"))) {
            refused("InvalidParameterCombination", () -> rds.deleteDBInstance(request ->
                    request.dbInstanceIdentifier("reader").applyMutation(delete)));
        }
        rds.deleteDBInstance(request -> request.dbInstanceIdentifier("reader").skipFinalSnapshot(true));

        assertEquals(List.of(), rds.describeDBSnapshots().dbSnapshots());
    }

    /** The cluster keeps the data of its instances, so none of them has a snapshot to take. */
    @Test
    void aMemberOfAClusterIsDeletedWithoutADecision() {
        createCluster("aurora-postgresql");
        rds.createDBInstance(request -> request.dbInstanceIdentifier("shop-1").dbClusterIdentifier("shop")
                .engine("aurora-postgresql").dbInstanceClass("db.r6g.large"));

        rds.deleteDBInstance(request -> request.dbInstanceIdentifier("shop-1"));

        assertEquals(List.of(), rds.describeDBInstances().dbInstances());
    }

    /** A delete that is refused leaves no snapshot either. */
    @Test
    void aRefusedDeleteTakesNoSnapshot() {
        createCluster("aurora-postgresql");
        rds.modifyDBCluster(request -> request.dbClusterIdentifier("shop").deletionProtection(true));

        refused("InvalidParameterCombination", () -> delete(false, null, "last"));

        assertEquals(List.of(), rds.describeDBClusterSnapshots().dbClusterSnapshots());
        rds.modifyDBCluster(request -> request.dbClusterIdentifier("shop").deletionProtection(false));
        rds.createGlobalCluster(request -> request.globalClusterIdentifier("world-" + account)
                .sourceDBClusterIdentifier(rds.describeDBClusters().dbClusters().getFirst().dbClusterArn()));
        try (RdsClient west = rdsClient("us-west-2", account)) {
            west.createDBCluster(request -> request.dbClusterIdentifier("shop-west").engine("aurora-postgresql")
                    .globalClusterIdentifier("world-" + account));

            refused("InvalidDBClusterStateFault", () -> delete(false, null, "last"));

            assertEquals(List.of(), rds.describeDBClusterSnapshots().dbClusterSnapshots());
            west.deleteDBCluster(request -> request.dbClusterIdentifier("shop-west").skipFinalSnapshot(true));
        }
        delete(false, null, "last");
        assertEquals(1, rds.describeDBClusterSnapshots().dbClusterSnapshots().size());
        rds.deleteGlobalCluster(request -> request.globalClusterIdentifier("world-" + account));
    }

    /** "... supply at least one tag to the CreateDBSnapshot API operation. In these cases, RDS doesn't copy tags". */
    @Test
    void aSnapshotHasTheTagsOfItsDatabaseUnlessItIsGivenOwn() {
        createInstance("shop", true);
        createInstance("plain", false);

        assertEquals(List.of(TEAM), rds.createDBSnapshot(request -> request.dbInstanceIdentifier("shop")
                .dbSnapshotIdentifier("copied")).dbSnapshot().tagList());
        Tag own = Tag.builder().key("kept").value("yes").build();
        assertEquals(List.of(own), rds.createDBSnapshot(request -> request.dbInstanceIdentifier("shop")
                .dbSnapshotIdentifier("own").tags(own)).dbSnapshot().tagList());
        assertEquals(List.of(), rds.createDBSnapshot(request -> request.dbInstanceIdentifier("plain")
                .dbSnapshotIdentifier("untagged")).dbSnapshot().tagList());
    }

    private void createInstance(String id, boolean copiesTags) {
        rds.createDBInstance(request -> request.dbInstanceIdentifier(id).engine("postgres").engineVersion("16.3")
                .dbInstanceClass("db.m6g.large").allocatedStorage(20).masterUsername("shopadmin")
                .masterUserPassword("password123").backupRetentionPeriod(1).copyTagsToSnapshot(copiesTags).tags(TEAM));
    }

    private void createCluster(String engine) {
        createCluster("shop", engine);
    }

    private void createCluster(String id, String engine) {
        rds.createDBCluster(request -> {
            request.dbClusterIdentifier(id).engine(engine).copyTagsToSnapshot(true).tags(TEAM);
            if (!"neptune".equals(engine)) {
                request.masterUsername("shopadmin").masterUserPassword("password123");
            }
        });
    }

    private void delete(boolean instance, Boolean skip, String snapshot) {
        if (instance) {
            rds.deleteDBInstance(request -> request.dbInstanceIdentifier("shop").skipFinalSnapshot(skip)
                    .finalDBSnapshotIdentifier(snapshot));
        } else {
            rds.deleteDBCluster(request -> request.dbClusterIdentifier("shop").skipFinalSnapshot(skip)
                    .finalDBSnapshotIdentifier(snapshot));
        }
    }

    private static void refused(String code, Executable delete) {
        assertEquals(code, assertThrows(RdsException.class, delete).awsErrorDetails().errorCode());
    }
}
