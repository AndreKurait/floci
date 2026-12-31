package io.floci.aws.services.rds.model;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DbClusterEngineSettingsTest {

    private static DbClusterEngineSettings storageType(String value) {
        return new DbClusterEngineSettings(value, null, null, null, null, null, null, null);
    }

    private static DbClusterEngineSettings backtrackWindow(long value) {
        return new DbClusterEngineSettings(null, null, null, null, value, null, null, null);
    }

    @Test
    void noneIsEmptyAndAnyMemberMakesItNonEmpty() {
        assertTrue(DbClusterEngineSettings.NONE.isEmpty());
        assertFalse(storageType("aurora").isEmpty());
        assertFalse(new DbClusterEngineSettings(null, null, null, false, null, null, null, null).isEmpty());
    }

    @ParameterizedTest
    @CsvSource({
            "aurora, aurora-postgresql",
            "aurora-iopt1, aurora-mysql",
            "io1, postgres",
            "io2, mysql",
            "gp3, postgres",
            "aurora, ",
            "gp3, ",
    })
    void aStorageTypeOfTheEnginesFamilyIsAccepted(String type, String engine) {
        assertDoesNotThrow(() -> storageType(type).validate(engine));
    }

    @ParameterizedTest
    @CsvSource({
            "gp2, aurora-postgresql",
            "gp3, aurora-postgresql",
            "io1, aurora-mysql",
            "aurora, postgres",
            "aurora-iopt1, mysql",
            "standard, ",
    })
    void aStorageTypeOfAnotherFamilyIsRefused(String type, String engine) {
        AwsException e = assertThrows(AwsException.class, () -> storageType(type).validate(engine));
        assertEquals("StorageTypeNotSupported", e.getErrorCode());
        assertEquals("Invalid storage type: " + type, e.getMessage());
        assertEquals(400, e.getHttpStatus());
    }

    @Test
    void aNetworkTypeOtherThanIpv4OrDualIsRefused() {
        assertDoesNotThrow(() -> new DbClusterEngineSettings(null, "IPV4", null, null, null, null, null, null)
                .validate("aurora-postgresql"));
        assertDoesNotThrow(() -> new DbClusterEngineSettings(null, "DUAL", null, null, null, null, null, null)
                .validate("aurora-postgresql"));
        AwsException e = assertThrows(AwsException.class,
                () -> new DbClusterEngineSettings(null, "IPV6", null, null, null, null, null, null)
                        .validate("aurora-postgresql"));
        assertEquals("InvalidParameterValue", e.getErrorCode());
    }

    @Test
    void anEngineLifecycleSupportOtherThanTheTwoValuesIsRefused() {
        assertDoesNotThrow(() -> new DbClusterEngineSettings(null, null,
                DbInstanceSettings.ENGINE_LIFECYCLE_SUPPORT_ENABLED, null, null, null, null, null)
                .validate("aurora-postgresql"));
        AwsException e = assertThrows(AwsException.class,
                () -> new DbClusterEngineSettings(null, null, "forever", null, null, null, null, null)
                        .validate("aurora-postgresql"));
        assertEquals("InvalidParameterValue", e.getErrorCode());
    }

    @Test
    void aBacktrackWindowIsWithinZeroToSeventyTwoHoursAndOnlyAuroraMysqlTakesOne() {
        assertDoesNotThrow(() -> backtrackWindow(259200).validate("aurora-mysql"));
        assertDoesNotThrow(() -> backtrackWindow(0).validate("aurora-postgresql"));
        assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                () -> backtrackWindow(259201).validate("aurora-mysql")).getErrorCode());
        assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                () -> backtrackWindow(-1).validate("aurora-mysql")).getErrorCode());
        assertEquals("InvalidParameterCombination", assertThrows(AwsException.class,
                () -> backtrackWindow(3600).validate("aurora-postgresql")).getErrorCode());
        assertEquals("InvalidParameterCombination", assertThrows(AwsException.class,
                () -> backtrackWindow(3600).validate("postgres")).getErrorCode());
    }

    @Test
    void onlyAnAuroraClusterForwardsWrites() {
        DbClusterEngineSettings local = DbClusterEngineSettings.NONE.withLocalWriteForwarding(true);
        DbClusterEngineSettings global = new DbClusterEngineSettings(null, null, null, null, null, null, null, null,
                null, true);
        for (DbClusterEngineSettings forwarding : List.of(local, global)) {
            assertDoesNotThrow(() -> forwarding.validate("aurora-postgresql"));
            assertEquals("InvalidParameterCombination", assertThrows(AwsException.class,
                    () -> forwarding.validate("postgres")).getErrorCode());
        }
        assertDoesNotThrow(() -> local.withLocalWriteForwarding(false).validate("postgres"));
    }

    @Test
    void aSizeBelowOneIsRefused() {
        assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                () -> new DbClusterEngineSettings(null, null, null, null, null, 0, null, null)
                        .validate("postgres")).getErrorCode());
        assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                () -> new DbClusterEngineSettings(null, null, null, null, null, null, 0, null)
                        .validate("postgres")).getErrorCode());
    }

    @Test
    void applyingStoresOnlyTheMembersGivenAndKeepsTheOthers() {
        DbCluster cluster = new DbCluster();
        new DbClusterEngineSettings("aurora", "IPV4", null, true, null, 100, 3000, "db.r6g.large")
                .applyTo(cluster);

        new DbClusterEngineSettings(null, "DUAL", null, false, null, null, null, null).applyTo(cluster);

        assertEquals("aurora", cluster.getStorageType());
        assertEquals("DUAL", cluster.getNetworkType());
        assertEquals(Boolean.FALSE, cluster.getAutoMinorVersionUpgrade());
        assertEquals(100, cluster.getAllocatedStorage());
        assertEquals(3000, cluster.getIops());
        assertEquals("db.r6g.large", cluster.getDbClusterInstanceClass());
        assertNull(cluster.getEngineLifecycleSupport());
        assertNull(cluster.getBacktrackWindow());
    }
}
