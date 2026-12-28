package io.floci.aws.services.rds;

import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.AdditionalStorageVolumeOutput;
import software.amazon.awssdk.services.rds.model.AvailableProcessorFeature;
import software.amazon.awssdk.services.rds.model.CharacterSet;
import software.amazon.awssdk.services.rds.model.CreateDbInstanceRequest;
import software.amazon.awssdk.services.rds.model.DBEngineVersion;
import software.amazon.awssdk.services.rds.model.DBInstance;
import software.amazon.awssdk.services.rds.model.OrderableDBInstanceOption;
import software.amazon.awssdk.services.rds.model.ProcessorFeature;
import software.amazon.awssdk.services.rds.model.RdsException;
import software.amazon.awssdk.services.rds.model.Timezone;
import software.amazon.awssdk.services.rds.model.ValidDBInstanceModificationsMessage;

import java.util.List;
import java.util.function.Consumer;

import static io.floci.aws.testing.RdsRequests.rdsClient;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The settings of a DB instance that only some engines take, through the AWS SDK. */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class RdsEngineOptionsIntegrationTest {

    private static final String ACCOUNT = "310000000231";
    private RdsClient rds;

    @BeforeEach
    void connect() {
        rds = rdsClient("us-east-1", ACCOUNT);
    }

    @AfterEach
    void deleteInstances() {
        rds.describeDBInstances().dbInstances().forEach(instance -> rds.deleteDBInstance(request ->
                request.dbInstanceIdentifier(instance.dbInstanceIdentifier()).skipFinalSnapshot(true)));
        rds.close();
    }

    @Test
    void aSqlServerInstanceHasTheCollationZoneProcessorAndVolumesItIsGiven() {
        create("sql", "sqlserver-se", request -> request.dbInstanceClass("db.m7i.4xlarge")
                .characterSetName("Finnish_Swedish_CI_AS").timezone("W. Europe Standard Time")
                .processorFeatures(feature("coreCount", "6"), feature("threadsPerCore", "1"))
                .additionalStorageVolumes(volume -> volume.volumeName("RDSDBDATA2").storageType("gp3")
                        .allocatedStorage(50).maxAllocatedStorage(100)));

        DBInstance created = instance("sql");
        assertEquals("Finnish_Swedish_CI_AS", created.characterSetName());
        assertEquals("W. Europe Standard Time", created.timezone());
        assertEquals(List.of(feature("coreCount", "6"), feature("threadsPerCore", "1")), created.processorFeatures());
        assertEquals(List.of(AdditionalStorageVolumeOutput.builder().volumeName("rdsdbdata2")
                .storageVolumeStatus("ACTIVE").allocatedStorage(50).iops(3000).storageThroughput(125)
                .storageType("gp3").maxAllocatedStorage(100).build()), created.additionalStorageVolumes());
        assertFalse(created.dedicatedLogVolume());

        assertRefused("InvalidParameterCombination", () -> rds.modifyDBInstance(request ->
                request.dbInstanceIdentifier("sql").dbInstanceClass("db.m7i.2xlarge")));
        assertEquals("db.m7i.4xlarge", instance("sql").dbInstanceClass());
        rds.modifyDBInstance(request -> request.dbInstanceIdentifier("sql").dbInstanceClass("db.m7i.2xlarge")
                .useDefaultProcessorFeatures(true)
                .additionalStorageVolumes(volume -> volume.volumeName("rdsdbdata2").setForDelete(true),
                        volume -> volume.volumeName("rdsdbdata3").storageType("io2").iops(2000)
                                .allocatedStorage(200)));

        DBInstance changed = instance("sql");
        assertEquals("db.m7i.2xlarge", changed.dbInstanceClass());
        assertFalse(changed.hasProcessorFeatures());
        assertEquals(List.of("rdsdbdata3 io2 200 2000 0"), changed.additionalStorageVolumes().stream()
                .map(volume -> String.join(" ", volume.volumeName(), volume.storageType(),
                        volume.allocatedStorage().toString(), volume.iops().toString(),
                        volume.storageThroughput().toString())).toList());
        assertEquals("Finnish_Swedish_CI_AS", changed.characterSetName());
    }

    @Test
    void anInstanceReportsTheDefaultCollationAndNoZoneUnlessItWasGivenThem() {
        create("plain", "sqlserver-ex", request -> { });
        create("pg", "postgres", request -> request.characterSetName("AL32UTF8"));

        assertEquals("SQL_Latin1_General_CP1_CI_AS", instance("plain").characterSetName());
        assertNull(instance("plain").timezone());
        assertFalse(instance("plain").hasAdditionalStorageVolumes());
        assertNull(instance("pg").characterSetName());
    }

    @Test
    void whatTheEngineDoesNotTakeCreatesNothing() {
        assertRefused("InvalidParameterCombination", () -> create("no", "postgres", request ->
                request.timezone("UTC")));
        assertRefused("InvalidParameterValue", () -> create("no", "sqlserver-se", request ->
                request.timezone("Europe/Berlin")));
        assertRefused("InvalidParameterValue", () -> create("no", "sqlserver-se", request ->
                request.characterSetName("latin1")));
        assertRefused("InvalidParameterCombination", () -> create("no", "postgres", request ->
                request.dedicatedLogVolume(true)));
        assertRefused("InvalidParameterCombination", () -> create("no", "postgres", request ->
                request.additionalStorageVolumes(volume -> volume.volumeName("rdsdbdata2"))));
        assertEquals(List.of(), rds.describeDBInstances().dbInstances());
    }

    @Test
    void aPostgresqlMasterUserMaySignInWithIam() {
        rds.createDBInstance(request -> request.dbInstanceIdentifier("iam").engine("postgres")
                .dbInstanceClass("db.m7i.large").allocatedStorage(20).masterUsername("dbadmin")
                .masterUserAuthenticationType("iam-db-auth"));
        rds.modifyDBInstance(request -> request.dbInstanceIdentifier("iam").masterUserAuthenticationType("password")
                .masterUserPassword("password123"));
        rds.createDBCluster(request -> request.dbClusterIdentifier("iam-cluster").engine("aurora-postgresql")
                .masterUsername("dbadmin").masterUserAuthenticationType("iam-db-auth"));
        try {
            rds.modifyDBCluster(request -> request.dbClusterIdentifier("iam-cluster")
                    .masterUserAuthenticationType("password"));
            assertRefused("InvalidParameterValue", () -> rds.modifyDBCluster(request ->
                    request.dbClusterIdentifier("iam-cluster").masterUserAuthenticationType("kerberos")
                            .backupRetentionPeriod(9)));
            assertEquals(1, rds.describeDBClusters(request -> request.dbClusterIdentifier("iam-cluster")).dbClusters()
                    .getFirst().backupRetentionPeriod());
        } finally {
            rds.deleteDBCluster(request -> request.dbClusterIdentifier("iam-cluster").skipFinalSnapshot(true));
        }

        assertRefused("InvalidParameterValue", () -> rds.modifyDBInstance(request ->
                request.dbInstanceIdentifier("iam").masterUserAuthenticationType("iam")));
        assertRefused("InvalidParameterCombination", () -> create("no", "mysql", request ->
                request.masterUserAuthenticationType("iam-db-auth")));
        assertRefused("InvalidParameterCombination", () -> rds.createDBCluster(request ->
                request.dbClusterIdentifier("no").engine("aurora-mysql").masterUsername("dbadmin")
                        .masterUserPassword("password123").masterUserAuthenticationType("iam-db-auth")));
    }

    /** Replicas, snapshots and restores have the log volume of their source, unless the request says otherwise. */
    @Test
    void theDedicatedLogVolumeFollowsTheInstanceIntoItsCopies() {
        create("source", "postgres", request -> request.storageType("io2").iops(3000).allocatedStorage(100)
                .dedicatedLogVolume(true).backupRetentionPeriod(1));
        assertTrue(instance("source").dedicatedLogVolume());

        rds.createDBInstanceReadReplica(request -> request.dbInstanceIdentifier("replica")
                .sourceDBInstanceIdentifier("source"));
        rds.createDBInstanceReadReplica(request -> request.dbInstanceIdentifier("replica-without")
                .sourceDBInstanceIdentifier("source").dedicatedLogVolume(false));
        rds.createDBSnapshot(request -> request.dbInstanceIdentifier("source").dbSnapshotIdentifier("snap"));
        rds.restoreDBInstanceFromDBSnapshot(request -> request.dbInstanceIdentifier("restored")
                .dbSnapshotIdentifier("snap"));
        rds.restoreDBInstanceFromDBSnapshot(request -> request.dbInstanceIdentifier("restored-gp3")
                .dbSnapshotIdentifier("snap").storageType("gp3"));
        rds.restoreDBInstanceToPointInTime(request -> request.targetDBInstanceIdentifier("pitr")
                .sourceDBInstanceIdentifier("source").useLatestRestorableTime(true));

        assertEquals(List.of(true, false, true, false, true), List.of("replica", "replica-without", "restored",
                "restored-gp3", "pitr").stream().map(id -> instance(id).dedicatedLogVolume()).toList());
        assertTrue(rds.describeDBSnapshots(request -> request.dbSnapshotIdentifier("snap")).dbSnapshots().getFirst()
                .dedicatedLogVolume());
        assertTrue(rds.describeDBInstanceAutomatedBackups(request -> request.dbInstanceIdentifier("source"))
                .dbInstanceAutomatedBackups().getFirst().dedicatedLogVolume());
        assertRefused("InvalidParameterCombination", () -> rds.restoreDBInstanceFromDBSnapshot(request -> request
                .dbInstanceIdentifier("no").dbSnapshotIdentifier("snap")
                .processorFeatures(feature("coreCount", "4"))));

        // Storage without provisioned IOPS can't keep it.
        assertRefused("InvalidParameterCombination", () -> rds.modifyDBInstance(request ->
                request.dbInstanceIdentifier("restored").storageType("gp3")));
        rds.modifyDBInstance(request -> request.dbInstanceIdentifier("restored").storageType("gp3")
                .dedicatedLogVolume(false));
        assertFalse(instance("restored").dedicatedLogVolume());
        rds.deleteDBSnapshot(request -> request.dbSnapshotIdentifier("snap"));
    }

    @Test
    void theCatalogueSaysWhatAnEngineTakes() {
        DBEngineVersion sqlServer = rds.describeDBEngineVersions(request -> request.engine("sqlserver-se")
                .listSupportedCharacterSets(true).listSupportedTimezones(true)).dbEngineVersions().getFirst();
        assertEquals("SQL_Latin1_General_CP1_CI_AS", sqlServer.defaultCharacterSet().characterSetName());
        assertTrue(sqlServer.supportedCharacterSets().stream().map(CharacterSet::characterSetName).toList()
                .contains("Finnish_Swedish_CI_AS"));
        assertTrue(sqlServer.supportedTimezones().stream().map(Timezone::timezoneName).toList()
                .contains("W. Europe Standard Time"));
        assertFalse(rds.describeDBEngineVersions(request -> request.engine("sqlserver-se")).dbEngineVersions()
                .getFirst().hasSupportedCharacterSets());
        assertNull(rds.describeDBEngineVersions(request -> request.engine("mysql").listSupportedCharacterSets(true))
                .dbEngineVersions().getFirst().defaultCharacterSet());

        OrderableDBInstanceOption postgres = rds.describeOrderableDBInstanceOptions(request ->
                request.engine("postgres")).orderableDBInstanceOptions().getFirst();
        assertEquals(List.of(true, false), List.of(postgres.supportsDedicatedLogVolume(),
                postgres.supportsAdditionalStorageVolumes()));

        create("modify", "sqlserver-ee", request -> request.dbInstanceClass("db.m7i.2xlarge"));
        ValidDBInstanceModificationsMessage valid = rds.describeValidDBInstanceModifications(request ->
                request.dbInstanceIdentifier("modify")).validDBInstanceModificationsMessage();
        assertEquals(List.of("coreCount 4 1,2,3,4", "threadsPerCore 1 1"), valid.validProcessorFeatures().stream()
                .map(RdsEngineOptionsIntegrationTest::text).toList());
        assertFalse(valid.supportsDedicatedLogVolume());
        assertTrue(valid.additionalStorage().supportsAdditionalStorageVolumes());
    }

    private static String text(AvailableProcessorFeature feature) {
        return feature.name() + " " + feature.defaultValue() + " " + feature.allowedValues();
    }

    private static ProcessorFeature feature(String name, String value) {
        return ProcessorFeature.builder().name(name).value(value).build();
    }

    private void create(String id, String engine, Consumer<CreateDbInstanceRequest.Builder> settings) {
        rds.createDBInstance(request -> settings.accept(request.dbInstanceIdentifier(id).engine(engine)
                .dbInstanceClass("db.t3.micro").masterUsername("admin").masterUserPassword("Password123!")
                .allocatedStorage(20)));
    }

    private DBInstance instance(String id) {
        return rds.describeDBInstances(request -> request.dbInstanceIdentifier(id)).dbInstances().getFirst();
    }

    private static void assertRefused(String code, Runnable request) {
        RdsException refusal = assertThrows(RdsException.class, request::run);
        assertEquals(code, refusal.awsErrorDetails().errorCode(), refusal.getMessage());
    }
}
