package io.floci.aws.services.rds;

import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.DBCluster;
import software.amazon.awssdk.services.rds.model.DbClusterNotFoundException;
import software.amazon.awssdk.services.rds.model.GlobalClusterMember;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.stream.Collectors;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.RdsRequests.rdsClient;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The storage type, network type, engine lifecycle support, minor version upgrade, backtrack window,
 * allocated storage, IOPS and instance class of a DB cluster round-trip from CreateDBCluster and
 * ModifyDBCluster to DescribeDBClusters, and a value the engine does not take is refused with nothing
 * stored. Before, a cluster dropped these members, so a client that set one read back nothing.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class RdsClusterEngineSettingsIntegrationTest {

    private static final String ACCOUNT = "246801357911";
    private static final String CLUSTER = "engine-settings-cluster";
    private static final String BARE = "engine-settings-bare";
    private static final String BACKTRACK = "engine-settings-backtrack";
    private static final String REFUSED = "engine-settings-refused";
    private static final String GLOBAL = "engine-settings-global";
    private static final String SNAPSHOT = "engine-settings-snapshot";
    private static final String DISABLED = "open-source-rds-extended-support-disabled";

    /** Frees the proxy ports the clusters hold, which later tests in the same run count on. */
    @AfterEach
    void cleanUp() {
        try (RdsClient rds = rdsClient("us-east-1", ACCOUNT)) {
            for (String id : List.of(CLUSTER, BARE, BACKTRACK, REFUSED)) {
                try {
                    rds.deleteDBCluster(request -> request.dbClusterIdentifier(id).skipFinalSnapshot(true));
                } catch (DbClusterNotFoundException ignored) {
                    // never created, refused, or already deleted by the test
                }
            }
        }
    }

    @Test
    void engineSettingsRoundTripThroughCreateAndModify() {
        try (RdsClient rds = rdsClient("us-east-1", ACCOUNT)) {
            rds.createDBCluster(request -> request.dbClusterIdentifier(CLUSTER).engine("aurora-postgresql")
                    .masterUsername("dbadmin").masterUserPassword("password123")
                    .storageType("aurora-iopt1").networkType("DUAL").engineLifecycleSupport(DISABLED)
                    .autoMinorVersionUpgrade(true).allocatedStorage(100).iops(3000)
                    .dbClusterInstanceClass("db.r6g.large"));
            DBCluster created = describe(rds, CLUSTER);
            assertEquals("aurora-iopt1", created.storageType());
            assertEquals("DUAL", created.networkType());
            assertEquals(DISABLED, created.engineLifecycleSupport());
            assertTrue(created.autoMinorVersionUpgrade());
            assertEquals(100, created.allocatedStorage());
            assertEquals(3000, created.iops());
            assertEquals("db.r6g.large", created.dbClusterInstanceClass());

            // A modify changes what it names and keeps the rest.
            rds.modifyDBCluster(request -> request.dbClusterIdentifier(CLUSTER).applyImmediately(true)
                    .storageType("aurora").networkType("IPV4").autoMinorVersionUpgrade(false));
            DBCluster modified = describe(rds, CLUSTER);
            assertEquals("aurora", modified.storageType());
            assertEquals("IPV4", modified.networkType());
            assertFalse(modified.autoMinorVersionUpgrade());
            assertEquals(DISABLED, modified.engineLifecycleSupport());
            assertEquals(100, modified.allocatedStorage());
            assertEquals(3000, modified.iops());
        }
    }

    @Test
    void aClusterThatNamesNoneOfThemReportsNone() {
        try (RdsClient rds = rdsClient("us-east-1", ACCOUNT)) {
            rds.createDBCluster(request -> request.dbClusterIdentifier(BARE).engine("aurora-postgresql")
                    .masterUsername("dbadmin").masterUserPassword("password123"));
            DBCluster bare = describe(rds, BARE);
            assertNull(bare.storageType());
            assertNull(bare.networkType());
            assertNull(bare.iops());
            assertNull(bare.allocatedStorage());
            assertNull(bare.backtrackWindow());
        }
    }

    @Test
    void aBacktrackWindowIsKeptForAuroraMysqlAndCleared() {
        try (RdsClient rds = rdsClient("us-east-1", ACCOUNT)) {
            rds.createDBCluster(request -> request.dbClusterIdentifier(BACKTRACK).engine("aurora-mysql")
                    .masterUsername("dbadmin").masterUserPassword("password123").backtrackWindow(86400L));
            assertEquals(86400L, describe(rds, BACKTRACK).backtrackWindow());

            rds.modifyDBCluster(request -> request.dbClusterIdentifier(BACKTRACK).applyImmediately(true)
                    .backtrackWindow(0L));
            assertEquals(0L, describe(rds, BACKTRACK).backtrackWindow());
        }
    }

    /** The new version and its parameter group come in one request, and a refused one changes nothing. */
    @Test
    void anUpgradeComesWithTheParameterGroupOfItsVersion() {
        String group = "engine-settings-seventeen";
        try (RdsClient rds = rdsClient("us-east-1", ACCOUNT)) {
            rds.createDBCluster(request -> request.dbClusterIdentifier(CLUSTER).engine("aurora-postgresql")
                    .engineVersion("16.3").masterUsername("dbadmin").masterUserPassword("password123"));
            rds.createDBClusterParameterGroup(request -> request.dbClusterParameterGroupName(group)
                    .dbParameterGroupFamily("aurora-postgresql17").description("test"));
            try {
                assertAwsError("InvalidParameterCombination", 400, () -> rds.modifyDBCluster(request -> request
                        .dbClusterIdentifier(CLUSTER).engineVersion("17.4").storageType("aurora-iopt1")));
                assertAwsError("InvalidParameterCombination", 400, () -> rds.modifyDBCluster(request -> request
                        .dbClusterIdentifier(CLUSTER).engineVersion("16.14").dbClusterParameterGroupName(group)
                        .storageType("aurora-iopt1")));
                DBCluster unchanged = describe(rds, CLUSTER);
                assertEquals("16.3", unchanged.engineVersion());
                assertNull(unchanged.storageType());

                DBCluster upgraded = rds.modifyDBCluster(request -> request.dbClusterIdentifier(CLUSTER)
                        .engineVersion("17.4").allowMajorVersionUpgrade(true).dbClusterParameterGroupName(group)
                        .storageType("aurora-iopt1")).dbCluster();
                assertEquals("17.4", upgraded.engineVersion());
                assertEquals(group, upgraded.dbClusterParameterGroup());
                assertEquals("aurora-iopt1", upgraded.storageType());

                rds.modifyDBCluster(request -> request.dbClusterIdentifier(CLUSTER).engineVersion("18.6")
                        .allowMajorVersionUpgrade(true));
                assertEquals("default.aurora-postgresql18", describe(rds, CLUSTER).dbClusterParameterGroup());
            } finally {
                rds.deleteDBClusterParameterGroup(request -> request.dbClusterParameterGroupName(group));
            }
        }
    }

    @Test
    void theReadersOfAnAuroraClusterForwardWritesWhileThatIsOn() {
        try (RdsClient rds = rdsClient("us-east-1", ACCOUNT)) {
            rds.createDBCluster(request -> request.dbClusterIdentifier(CLUSTER).engine("aurora-mysql")
                    .masterUsername("dbadmin").masterUserPassword("password123").enableLocalWriteForwarding(true));
            DBCluster created = describe(rds, CLUSTER);
            assertEquals("enabled", created.localWriteForwardingStatusAsString());
            assertNull(created.globalWriteForwardingStatus());
            assertNull(created.globalWriteForwardingRequested());
            rds.modifyDBCluster(request -> request.dbClusterIdentifier(CLUSTER).enableLocalWriteForwarding(false));
            assertEquals("disabled", describe(rds, CLUSTER).localWriteForwardingStatusAsString());

            assertAwsError("InvalidParameterCombination", 400, () -> rds.modifyDBCluster(request -> request
                    .dbClusterIdentifier(CLUSTER).enableGlobalWriteForwarding(true).storageType("aurora-iopt1")));
            assertNull(describe(rds, CLUSTER).storageType());
            assertAwsError("InvalidParameterCombination", 400, () -> rds.createDBCluster(request -> request
                    .dbClusterIdentifier(REFUSED).engine("aurora-mysql").masterUsername("dbadmin")
                    .masterUserPassword("password123").enableGlobalWriteForwarding(true)));
            assertThrows(DbClusterNotFoundException.class, () -> describe(rds, REFUSED));
        }
    }

    /** A secondary cluster forwards to the primary, and the setting of the primary waits until it is a secondary. */
    @Test
    void aSecondaryClusterForwardsWritesToThePrimaryOne() {
        try (RdsClient rds = rdsClient("us-east-1", ACCOUNT); RdsClient far = rdsClient("eu-west-1", ACCOUNT)) {
            rds.createGlobalCluster(request -> request.globalClusterIdentifier(GLOBAL).engine("aurora-postgresql"));
            String primary = rds.createDBCluster(request -> request.dbClusterIdentifier(CLUSTER)
                    .globalClusterIdentifier(GLOBAL).engine("aurora-postgresql").masterUsername("dbadmin")
                    .masterUserPassword("password123").enableGlobalWriteForwarding(true)).dbCluster().dbClusterArn();
            String secondary = far.createDBCluster(request -> request.dbClusterIdentifier(CLUSTER)
                    .globalClusterIdentifier(GLOBAL).engine("aurora-postgresql").enableLocalWriteForwarding(true))
                    .dbCluster().dbClusterArn();
            try {
                assertNull(describe(rds, CLUSTER).globalWriteForwardingStatus());
                assertEquals("disabled", describe(far, CLUSTER).globalWriteForwardingStatusAsString());
                assertFalse(describe(far, CLUSTER).globalWriteForwardingRequested());
                assertEquals("requested", describe(far, CLUSTER).localWriteForwardingStatusAsString());
                far.modifyDBCluster(request -> request.dbClusterIdentifier(CLUSTER)
                        .enableGlobalWriteForwarding(true));
                assertEquals("enabled", describe(far, CLUSTER).globalWriteForwardingStatusAsString());
                assertTrue(describe(far, CLUSTER).globalWriteForwardingRequested());
                assertEquals(Map.of(secondary, "enabled"), forwarding(rds));

                rds.switchoverGlobalCluster(request -> request.globalClusterIdentifier(GLOBAL)
                        .targetDbClusterIdentifier(secondary));
                assertEquals(Map.of(primary, "enabled"), forwarding(rds));
                assertEquals("enabled", describe(far, CLUSTER).localWriteForwardingStatusAsString());

                rds.removeFromGlobalCluster(request -> request.globalClusterIdentifier(GLOBAL)
                        .dbClusterIdentifier(primary));
                assertNull(describe(rds, CLUSTER).globalWriteForwardingStatus());
            } finally {
                rds.describeGlobalClusters(request -> request.globalClusterIdentifier(GLOBAL)).globalClusters()
                        .getFirst().globalClusterMembers().stream()
                        .sorted(Comparator.comparing(GlobalClusterMember::isWriter))
                        .forEach(member -> rds.removeFromGlobalCluster(request -> request
                                .globalClusterIdentifier(GLOBAL).dbClusterIdentifier(member.dbClusterArn())));
                rds.deleteGlobalCluster(request -> request.globalClusterIdentifier(GLOBAL));
                far.deleteDBCluster(request -> request.dbClusterIdentifier(CLUSTER).skipFinalSnapshot(true));
            }
        }
    }

    /** What the members of the global cluster that report it say on the forwarding of writes. */
    private static Map<String, String> forwarding(RdsClient rds) {
        return rds.describeGlobalClusters(request -> request.globalClusterIdentifier(GLOBAL)).globalClusters()
                .getFirst().globalClusterMembers().stream()
                .filter(member -> member.globalWriteForwardingStatus() != null)
                .collect(Collectors.toMap(GlobalClusterMember::dbClusterArn,
                        GlobalClusterMember::globalWriteForwardingStatusAsString));
    }

    @Test
    void settingsTheEngineDoesNotTakeAreRefusedAndChangeNothing() {
        try (RdsClient rds = rdsClient("us-east-1", ACCOUNT)) {
            // A create is refused before the cluster exists.
            assertAwsError("StorageTypeNotSupported", 400, () -> rds.createDBCluster(request -> request
                    .dbClusterIdentifier(REFUSED).engine("aurora-postgresql").masterUsername("dbadmin")
                    .masterUserPassword("password123").storageType("gp3")));
            assertThrows(DbClusterNotFoundException.class, () -> describe(rds, REFUSED));
            assertAwsError("InvalidParameterCombination", 400, () -> rds.createDBCluster(request -> request
                    .dbClusterIdentifier(REFUSED).engine("aurora-postgresql").masterUsername("dbadmin")
                    .masterUserPassword("password123").backtrackWindow(3600L)));
            assertThrows(DbClusterNotFoundException.class, () -> describe(rds, REFUSED));

            // A modify is refused before it changes anything.
            rds.createDBCluster(request -> request.dbClusterIdentifier(REFUSED).engine("aurora-postgresql")
                    .masterUsername("dbadmin").masterUserPassword("password123").storageType("aurora")
                    .networkType("IPV4"));
            assertAwsError("InvalidParameterValue", 400, () -> rds.modifyDBCluster(request -> request
                    .dbClusterIdentifier(REFUSED).applyImmediately(true).networkType("IPV6")
                    .storageType("aurora-iopt1")));
            assertAwsError("InvalidParameterValue", 400, () -> rds.modifyDBCluster(request -> request
                    .dbClusterIdentifier(REFUSED).applyImmediately(true).iops(0)));
            DBCluster unchanged = describe(rds, REFUSED);
            assertEquals("aurora", unchanged.storageType());
            assertEquals("IPV4", unchanged.networkType());
            assertNull(unchanged.iops());
        }
    }

    /**
     * A restore takes the storage types of its cluster's engine: "Valid Values: aurora, aurora-iopt1 (Aurora DB
     * clusters); io1 (Multi-AZ DB clusters)"
     * (https://docs.aws.amazon.com/AmazonRDS/latest/APIReference/API_RestoreDBClusterFromSnapshot.html), io2 and gp3 as
     * a create does, and a number of IOPS above 0. Anything else is refused before the cluster exists.
     */
    @Test
    void aRestoreRefusesTheSameAsACreateBeforeTheClusterExists() {
        try (RdsClient rds = rdsClient("us-east-1", ACCOUNT)) {
            rds.createDBCluster(request -> request.dbClusterIdentifier(CLUSTER).engine("postgres")
                    .masterUsername("dbadmin").masterUserPassword("password123").allocatedStorage(100).iops(1000)
                    .dbClusterInstanceClass("db.m6gd.large"));
            rds.createDBClusterSnapshot(request -> request.dbClusterIdentifier(CLUSTER)
                    .dbClusterSnapshotIdentifier(SNAPSHOT));
            assertRestoreChecks(rds, (type, iops) -> rds.restoreDBClusterFromSnapshot(request -> request
                    .dbClusterIdentifier(REFUSED).snapshotIdentifier(SNAPSHOT).engine("postgres")
                    .storageType(type).iops(iops)).dbCluster());
            assertRestoreChecks(rds, (type, iops) -> rds.restoreDBClusterToPointInTime(request -> request
                    .dbClusterIdentifier(REFUSED).sourceDBClusterIdentifier(CLUSTER).useLatestRestorableTime(true)
                    .storageType(type).iops(iops)).dbCluster());

            // A deleted cluster is restored from the backup it kept, which only its resource ID names.
            String resourceId = describe(rds, CLUSTER).dbClusterResourceId();
            BiFunction<String, Integer, DBCluster> byResourceId = (type, iops) -> rds.restoreDBClusterToPointInTime(
                    request -> request.dbClusterIdentifier(REFUSED).sourceDbClusterResourceId(resourceId)
                            .useLatestRestorableTime(true).storageType(type).iops(iops)).dbCluster();
            assertRestoreChecks(rds, byResourceId);
            rds.deleteDBCluster(request -> request.dbClusterIdentifier(CLUSTER).skipFinalSnapshot(true)
                    .deleteAutomatedBackups(false));
            assertRestoreChecks(rds, byResourceId);
            rds.deleteDBClusterAutomatedBackup(request -> request.dbClusterResourceId(resourceId));

            rds.deleteDBClusterSnapshot(request -> request.dbClusterSnapshotIdentifier(SNAPSHOT));

            rds.createDBCluster(request -> request.dbClusterIdentifier(BARE).engine("aurora-postgresql")
                    .masterUsername("dbadmin").masterUserPassword("password123"));
            assertAwsError("StorageTypeNotSupported", 400, () -> rds.restoreDBClusterToPointInTime(request -> request
                    .dbClusterIdentifier(REFUSED).sourceDBClusterIdentifier(BARE).useLatestRestorableTime(true)
                    .storageType("io1")));
            assertThrows(DbClusterNotFoundException.class, () -> describe(rds, REFUSED));
            rds.restoreDBClusterToPointInTime(request -> request.dbClusterIdentifier(REFUSED)
                    .sourceDBClusterIdentifier(BARE).useLatestRestorableTime(true).storageType("aurora-iopt1"));
            assertEquals("aurora-postgresql", describe(rds, REFUSED).engine());
        }
    }

    private static void assertRestoreChecks(RdsClient rds, BiFunction<String, Integer, DBCluster> restore) {
        for (String type : List.of("no-such-type", "aurora")) {
            assertAwsError("StorageTypeNotSupported", 400, () -> restore.apply(type, 1000));
        }
        for (int iops : new int[]{0, -1}) {
            assertAwsError("InvalidParameterValue", 400, () -> restore.apply("io1", iops));
        }
        assertThrows(DbClusterNotFoundException.class, () -> describe(rds, REFUSED));

        DBCluster restored = restore.apply("io2", 3000);
        assertEquals("io2", restored.storageType());
        assertEquals(3000, restored.iops());
        rds.deleteDBCluster(request -> request.dbClusterIdentifier(REFUSED).skipFinalSnapshot(true));
    }

    private static DBCluster describe(RdsClient rds, String id) {
        return rds.describeDBClusters(request -> request.dbClusterIdentifier(id)).dbClusters().getFirst();
    }
}
