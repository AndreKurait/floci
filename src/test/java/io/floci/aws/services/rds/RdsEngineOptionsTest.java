package io.floci.aws.services.rds;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.rds.container.RdsServerOptions;
import io.floci.aws.services.rds.model.AdditionalStorageVolume;
import io.floci.aws.services.rds.model.DbInstance;
import io.floci.aws.services.rds.model.DbInstanceEngineOptions;
import io.floci.aws.services.rds.model.DbInstanceEngineState;
import io.floci.aws.services.rds.model.ProcessorFeatures;
import io.floci.aws.services.rds.model.StorageVolumeChange;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.ZoneId;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RdsEngineOptionsTest {

    private static final RdsEngineOptions.Host SQL_SERVER =
            new RdsEngineOptions.Host("sqlserver-se", "15.00", "db.m7i.4xlarge", "io2", false);
    private static final RdsEngineOptions.Host SMALLER =
            new RdsEngineOptions.Host("sqlserver-se", "15.00", "db.m7i.2xlarge", "io2", false);

    @ParameterizedTest
    @CsvSource({
            "postgres, 12.22, false", "postgres, 13.9, false", "postgres, 13.10, true", "postgres, 14.6, false",
            "postgres, 15.2, true", "postgres, 15.1, false", "postgres, 17.4, true", "postgres, 15, true",
            "postgres, 12, false", "mysql, 8.0.27, false", "mysql, 8.0.28, true", "mysql, 8.4.2, false",
            "mysql, 8.4.3, true", "mysql, 5.7.44, false", "mariadb, 10.6.7, true", "mariadb, 10.5.29, false",
            "mariadb, 11.4.5, true", "sqlserver-se, 15.00, false", "aurora-postgresql, 15.12, false"})
    void aDedicatedLogVolumeNeedsAVersionThatHasIt(String engine, String version, boolean supported) {
        assertEquals(supported, RdsEngineOptions.supportsLogVolume(engine, version));
        DbInstanceEngineOptions asked = DbInstanceEngineOptions.ofLogVolume(true);
        RdsEngineOptions.Host host = new RdsEngineOptions.Host(engine, version, "db.m5.large", "io1", false);
        if (supported) {
            assertTrue(RdsEngineOptions.ofNew(asked, host).dedicatedLogVolume());
        } else {
            assertRefused("A dedicated log volume isn't supported", () -> RdsEngineOptions.ofNew(asked, host));
        }
    }

    @Test
    void aDedicatedLogVolumeNeedsProvisionedIopsStorageOfItsOwn() {
        DbInstanceEngineOptions asked = DbInstanceEngineOptions.ofLogVolume(true);
        assertRefused("io1 or io2", () -> RdsEngineOptions.ofNew(asked,
                new RdsEngineOptions.Host("postgres", "16.3", "db.m5.large", "gp3", false)));
        assertRefused("isn't supported", () -> RdsEngineOptions.ofNew(asked,
                new RdsEngineOptions.Host("postgres", "16.3", "db.m5.large", "io1", true)));

        DbInstance instance = instance(new DbInstanceEngineState(null, null, true, null, List.of(), null),
                "db.m5.large");
        instance.setStorageType("io1");
        assertRefused("io1 or io2", () -> RdsEngineOptions.ofModified(DbInstanceEngineOptions.NONE, instance,
                new RdsEngineOptions.Host("postgres", "16.3", "db.m5.large", "gp3", false)));
        assertEquals(DbInstanceEngineState.NONE, RdsEngineOptions.ofModified(DbInstanceEngineOptions.ofLogVolume(false),
                instance, new RdsEngineOptions.Host("postgres", "16.3", "db.m5.large", "gp3", false)));
    }

    @Test
    void theCollationAndTheTimeZoneAreThoseSqlServerKnows() {
        DbInstanceEngineState state = RdsEngineOptions.ofNew(locale("Finnish_Swedish_CI_AS", "W. Europe Standard Time"),
                SQL_SERVER);
        assertEquals("Finnish_Swedish_CI_AS", state.characterSetName());
        assertEquals("W. Europe Standard Time", state.timezone());
        assertEquals(List.of("MSSQL_COLLATION=Finnish_Swedish_CI_AS", "TZ=Europe/Berlin"),
                RdsEngineOptions.serverOptions(instance(state, "db.m7i.4xlarge")).environment());
        assertEquals(RdsServerOptions.NONE, RdsEngineOptions.serverOptions(new DbInstance()));

        assertRefused("Invalid character set name", () -> RdsEngineOptions.ofNew(locale("utf8", null), SQL_SERVER));
        assertRefused("Invalid time zone", () -> RdsEngineOptions.ofNew(locale(null, "Europe/Berlin"), SQL_SERVER));
        assertRefused("Timezone parameter isn't supported", () -> RdsEngineOptions.ofNew(locale(null, "UTC"),
                new RdsEngineOptions.Host("mysql", "8.4.3", "db.m5.large", "gp3", false)));
    }

    /** The server would start in UTC without a word where the name is none it finds. */
    @Test
    void everyTimeZoneNamesOneThatIsThere() {
        RdsSqlServerOptions.timeZones().values().forEach(ZoneId::of);
        assertTrue(RdsSqlServerOptions.collations().containsKey(RdsSqlServerOptions.defaultCollation()));
    }

    @Test
    void theProcessorFeaturesFollowTheRequestsAndTheClass() {
        DbInstanceEngineState created = RdsEngineOptions.ofNew(features("6", "1"), SQL_SERVER);
        assertEquals(new ProcessorFeatures(6, 1), created.processorFeatures());
        DbInstance instance = instance(created, "db.m7i.4xlarge");

        assertEquals(new ProcessorFeatures(5, 1), RdsEngineOptions.ofModified(
                new DbInstanceEngineOptions(null, null, null, Map.of("coreCount", "5"), null, null, null), instance,
                SQL_SERVER).processorFeatures());
        assertEquals(new ProcessorFeatures(6, 1),
                RdsEngineOptions.ofModified(DbInstanceEngineOptions.NONE, instance, SQL_SERVER).processorFeatures());
        assertRefused("Specify ProcessorFeatures or UseDefaultProcessorFeatures",
                () -> RdsEngineOptions.ofModified(DbInstanceEngineOptions.NONE, instance, SMALLER));
        assertRefused("can't have 6 CPU cores",
                () -> RdsEngineOptions.ofModified(features("6", "1"), instance, SMALLER));
        assertEquals(DbInstanceEngineState.NONE, RdsEngineOptions.ofModified(
                new DbInstanceEngineOptions(null, null, null, null, true, null, null), instance, SMALLER));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "3  | 1 | db.m7i.4xlarge | sqlserver-se | must give the DB instance 4 vCPUs at least",
            "6  | 2 | db.m7i.4xlarge | sqlserver-se | can't have 6 CPU cores with 2 threads",
            "64 | 1 | db.m7i.4xlarge | sqlserver-se | can't have 64 CPU cores",
            "x  | 1 | db.m7i.4xlarge | sqlserver-se | Invalid value for the processor feature coreCount",
            "4  | 1 | db.t3.micro    | sqlserver-se | doesn't support ProcessorFeatures",
            "4  | 1 | db.m7i.4xlarge | sqlserver-ex | isn't supported for engine sqlserver-ex",
            "4  | 1 | db.m7i.4xlarge | postgres     | isn't supported for engine postgres"})
    void processorFeaturesTheClassOrTheEngineDoesNotHaveAreRefused(String cores, String threads, String instanceClass,
                                                                    String engine, String reason) {
        assertRefused(reason, () -> RdsEngineOptions.ofNew(features(cores, threads),
                new RdsEngineOptions.Host(engine, null, instanceClass, "gp3", false)));
    }

    @Test
    void aNewInstanceNeedsBothProcessorFeaturesAndNoneBesideTheDefaultOnes() {
        assertRefused("needs both", () -> RdsEngineOptions.ofNew(
                new DbInstanceEngineOptions(null, null, null, Map.of("coreCount", "4"), null, null, null), SQL_SERVER));
        assertRefused("can't be specified together", () -> RdsEngineOptions.ofNew(new DbInstanceEngineOptions(null,
                null, null, Map.of("coreCount", "4", "threadsPerCore", "1"), true, null, null), SQL_SERVER));
    }

    @Test
    void anInstanceGainsChangesAndLosesAdditionalVolumes() {
        DbInstanceEngineState created = RdsEngineOptions.ofNew(volumes(
                volume("RDSDBDATA3", "IO2", 100, 3000, null, 200), volume("rdsdbdata2", null, null, null, null, null)),
                SQL_SERVER);
        assertEquals(List.of(new AdditionalStorageVolume("rdsdbdata2", "gp3", 20, null, null, null),
                new AdditionalStorageVolume("rdsdbdata3", "io2", 100, 3000, null, 200)),
                created.additionalStorageVolumes());
        DbInstance instance = instance(created, "db.m7i.4xlarge");

        assertEquals(List.of(new AdditionalStorageVolume("rdsdbdata3", "io2", 150, 3000, null, 200)),
                RdsEngineOptions.ofModified(new DbInstanceEngineOptions(null, null, null, null, null, List.of(
                        volume("rdsdbdata3", null, 150, null, null, null),
                        StorageVolumeChange.deletionOf("rdsdbdata2")), null), instance, SQL_SERVER)
                        .additionalStorageVolumes());
        // Another type starts from its own IOPS.
        assertEquals(new AdditionalStorageVolume("rdsdbdata3", "gp3", 100, null, 250, 200),
                RdsEngineOptions.ofModified(volumes(volume("rdsdbdata3", "gp3", null, null, 250, null)), instance,
                        SQL_SERVER).additionalStorageVolumes().getLast());

        assertRefused("can't be made smaller", () -> RdsEngineOptions.ofModified(
                volumes(volume("rdsdbdata3", null, 50, null, null, null)), instance, SQL_SERVER));
        assertRefused("no additional storage volume rdsdbdata4", () -> RdsEngineOptions.ofModified(
                new DbInstanceEngineOptions(null, null, null, null, null,
                        List.of(StorageVolumeChange.deletionOf("rdsdbdata4")), null), instance, SQL_SERVER));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "rdsdbdata1 | gp3 | 20    |     |     | Invalid name of an additional storage volume",
            "rdsdbdata2 | gp2 | 20    |     |     | can't have the storage type gp2",
            "rdsdbdata2 | gp3 | 19    |     |     | must be from 20 to 65536 GiB",
            "rdsdbdata2 | gp3 | 65537 |     |     | must be from 20 to 65536 GiB",
            "rdsdbdata2 | io2 | 20    | 125 |     | StorageThroughput can't be specified for storage type io2",
            "rdsdbdata2 | gp3 | 50    |     | 40  | must not be less than its AllocatedStorage"})
    void aVolumeRdsDoesNotHaveIsRefused(String name, String type, Integer size, Integer throughput, Integer limit,
                                        String reason) {
        assertRefused(reason, () -> RdsEngineOptions.ofNew(
                volumes(volume(name, type, size, null, throughput, limit)), SQL_SERVER));
    }

    @Test
    void onlyTheTwoLargerEditionsHaveAdditionalVolumes() {
        assertRefused("isn't supported for engine sqlserver-web", () -> RdsEngineOptions.ofNew(
                volumes(volume("rdsdbdata2", null, null, null, null, null)),
                new RdsEngineOptions.Host("sqlserver-web", null, "db.m7i.4xlarge", "gp3", false)));
        assertRefused("more than once", () -> RdsEngineOptions.ofNew(volumes(
                volume("rdsdbdata2", null, null, null, null, null), volume("RDSDBDATA2", null, null, null, null, null)),
                SQL_SERVER));
    }

    private static DbInstance instance(DbInstanceEngineState state, String instanceClass) {
        DbInstance instance = new DbInstance();
        instance.setDbInstanceIdentifier("db");
        instance.setDbInstanceClass(instanceClass);
        instance.setStorageType("io2");
        instance.setEngineState(state);
        return instance;
    }

    private static DbInstanceEngineOptions locale(String collation, String timezone) {
        return new DbInstanceEngineOptions(collation, timezone, null, null, null, null, null);
    }

    private static DbInstanceEngineOptions features(String cores, String threads) {
        return new DbInstanceEngineOptions(null, null, null,
                Map.of("coreCount", cores, "threadsPerCore", threads), null, null, null);
    }

    private static DbInstanceEngineOptions volumes(StorageVolumeChange... changes) {
        return new DbInstanceEngineOptions(null, null, null, null, null, List.of(changes), null);
    }

    private static StorageVolumeChange volume(String name, String type, Integer size, Integer iops, Integer throughput,
                                              Integer limit) {
        return new StorageVolumeChange(new AdditionalStorageVolume(name, type, size, iops, throughput, limit), false);
    }

    private static void assertRefused(String reason, Runnable request) {
        AwsException refusal = assertThrows(AwsException.class, request::run);
        assertEquals(400, refusal.getHttpStatus());
        assertTrue(refusal.getMessage().contains(reason), refusal.getMessage());
    }

    @ParameterizedTest
    @CsvSource({"postgres, true", "aurora-postgresql, true", "mysql, false", "mariadb, false", "aurora-mysql, false",
            "sqlserver-se, false"})
    void onlyAPostgresqlMasterUserSignsInWithIam(String engine, boolean supported) {
        RdsEngineOptions.Host host = new RdsEngineOptions.Host(engine, "16.3", "db.m5.large", "gp3", false);
        DbInstance held = new DbInstance();
        if (supported) {
            DbInstanceEngineState state = RdsEngineOptions.ofNew(masterLogin("iam-db-auth"), host);
            assertEquals("iam-db-auth", state.masterUserAuthenticationType());
            assertEquals(state, RdsEngineOptions.ofModified(masterLogin("iam-db-auth"), held, host));
        } else {
            assertRefused("isn't supported for engine " + engine,
                    () -> RdsEngineOptions.ofNew(masterLogin("iam-db-auth"), host));
            assertRefused("isn't supported for engine " + engine,
                    () -> RdsEngineOptions.ofModified(masterLogin("iam-db-auth"), held, host));
        }
        assertEquals("password", RdsEngineOptions.ofNew(masterLogin("password"), host).masterUserAuthenticationType());
        assertRefused("Invalid master user authentication type: IAM",
                () -> RdsEngineOptions.ofNew(masterLogin("IAM"), host));
    }

    @Test
    void aServerIsStartedWithTheMasterLoginOfItsInstanceWhichARequestWithoutOneKeeps() {
        RdsEngineOptions.Host host = new RdsEngineOptions.Host("postgres", "16.3", "db.m5.large", "gp3", false);
        DbInstance instance = instance(RdsEngineOptions.ofNew(masterLogin("iam-db-auth"), host), "db.m5.large");

        assertEquals(new RdsServerOptions(List.of(), true), RdsEngineOptions.serverOptions(instance));
        assertEquals("iam-db-auth", RdsEngineOptions.ofModified(DbInstanceEngineOptions.NONE, instance, host)
                .masterUserAuthenticationType());
        instance.setEngineState(RdsEngineOptions.ofModified(masterLogin("password"), instance, host));
        assertEquals(RdsServerOptions.NONE, RdsEngineOptions.serverOptions(instance));
    }

    private static DbInstanceEngineOptions masterLogin(String type) {
        return DbInstanceEngineOptions.NONE.withMasterUserAuthenticationType(type);
    }
}
