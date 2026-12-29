package io.floci.aws.services.rds;

import io.floci.aws.services.rds.RdsStorageKeyIamIntegrationTest.Request;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.KeySpec;
import software.amazon.awssdk.services.kms.model.KeyUsageType;
import software.amazon.awssdk.services.kms.model.OriginType;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.CreateDbClusterRequest;
import software.amazon.awssdk.services.rds.model.CreateDbInstanceRequest;
import software.amazon.awssdk.services.rds.model.DBInstance;
import software.amazon.awssdk.services.rds.model.RdsException;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The key a request names for the storage of what it makes has to be there and enabled, whoever makes the request. */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class RdsStorageKeyIntegrationTest {

    private static final Region REGION = Region.US_EAST_1;
    private static final String FAULT = " KMS key [%s] does not exist, is not enabled or you do not have permissions "
            + "to access it.";

    private final String account = Long.toString(ThreadLocalRandom.current().nextLong(780000000000L, 789999999999L));
    private RdsClient rds;
    private KmsClient kms;

    @BeforeEach
    void open() {
        rds = AwsTestClients.create(RdsClient.builder(), account, REGION);
        kms = AwsTestClients.create(KmsClient.builder(), account, REGION);
    }

    @AfterEach
    void close() {
        rds.describeDBInstances().dbInstances().forEach(instance -> rds.deleteDBInstance(request -> request
                .dbInstanceIdentifier(instance.dbInstanceIdentifier()).skipFinalSnapshot(true)));
        rds.describeDBClusters().dbClusters().forEach(cluster -> rds.deleteDBCluster(request -> request
                .dbClusterIdentifier(cluster.dbClusterIdentifier()).skipFinalSnapshot(true)));
        rds.close();
        kms.close();
    }

    // Catches: a cluster, or the copy of a snapshot, that keeps the key's name as the request gives it and so follows
    // an alias to another key.
    @Test
    void whatIsMadeKeepsTheKeyItsAliasNamed() {
        String first = key();
        String second = key();
        String alias = "alias/" + EnforcementFixtures.uniqueName("storage");
        kms.createAlias(request -> request.aliasName(alias).targetKeyId(first));

        assertEquals(first, rds.createDBCluster(cluster("source", alias)).dbCluster().kmsKeyId());
        kms.updateAlias(request -> request.aliasName(alias).targetKeyId(second));
        assertEquals(first, rds.describeDBClusters().dbClusters().getFirst().kmsKeyId());

        rds.createDBClusterSnapshot(request -> request.dbClusterIdentifier("source")
                .dbClusterSnapshotIdentifier("source"));
        assertEquals(second, rds.copyDBClusterSnapshot(request -> request.sourceDBClusterSnapshotIdentifier("source")
                .targetDBClusterSnapshotIdentifier("moved").kmsKeyId(alias)).dbClusterSnapshot().kmsKeyId());
        assertEquals(first, rds.copyDBClusterSnapshot(request -> request.sourceDBClusterSnapshotIdentifier("source")
                .targetDBClusterSnapshotIdentifier("kept")).dbClusterSnapshot().kmsKeyId());
    }

    // Catches: a database, or the copy of a snapshot, made under a key it could not be encrypted with.
    @ParameterizedTest
    @ValueSource(strings = {"missing", "missing alias", "another Region", "disabled", "deleted", "without material",
            "RSA", "HMAC"})
    void aKeyThatCannotEncryptTheStorageIsRefused(String kind) {
        String usable = key();
        String key = switch (kind) {
            case "missing" -> "11111111-2222-3333-4444-555555555555";
            case "missing alias" -> "alias/" + EnforcementFixtures.uniqueName("later");
            case "another Region" -> usable.replace(":us-east-1:", ":eu-west-1:");
            case "without material" -> kms.createKey(request -> request.origin(OriginType.EXTERNAL)).keyMetadata()
                    .arn();
            case "RSA" -> kms.createKey(request -> request.keySpec(KeySpec.RSA_2048)
                    .keyUsage(KeyUsageType.ENCRYPT_DECRYPT)).keyMetadata().arn();
            case "HMAC" -> kms.createKey(request -> request.keySpec(KeySpec.HMAC_256)
                    .keyUsage(KeyUsageType.GENERATE_VERIFY_MAC)).keyMetadata().arn();
            default -> key();
        };
        if ("disabled".equals(kind)) {
            kms.disableKey(request -> request.keyId(key));
        } else if ("deleted".equals(kind)) {
            kms.scheduleKeyDeletion(request -> request.keyId(key).pendingWindowInDays(7));
        }
        rds.createDBCluster(cluster("source", usable));
        rds.createDBClusterSnapshot(request -> request.dbClusterIdentifier("source")
                .dbClusterSnapshotIdentifier("source"));
        rds.createDBInstance(instance("source", usable));
        rds.createDBSnapshot(request -> request.dbInstanceIdentifier("source").dbSnapshotIdentifier("source"));

        refused("The specified", key, () -> rds.createDBCluster(cluster("made", key)));
        refused("The specified", key, () -> rds.createDBCluster(cluster("made", key).toBuilder().engine("docdb")
                .build()));
        refused("The specified", key, () -> rds.createDBCluster(cluster("made", key).toBuilder().engine("neptune")
                .masterUsername(null).masterUserPassword(null).build()));
        refused("The specified", key, () -> rds.createDBInstance(instance("made", key)));
        refused("The target", key, () -> rds.copyDBSnapshot(request -> request.sourceDBSnapshotIdentifier("source")
                .targetDBSnapshotIdentifier("made").kmsKeyId(key)));
        refused("Specified", key, () -> rds.copyDBClusterSnapshot(request -> request
                .sourceDBClusterSnapshotIdentifier("source").targetDBClusterSnapshotIdentifier("made").kmsKeyId(key)));
        refused("The specified", key, () -> replica(rds, "source", key));
        refused("The specified", key, () -> restored(key));
        refused("The specified", key, () -> restoredToNow(key));

        assertEquals(1, rds.describeDBClusters().dbClusters().size());
        assertEquals(1, rds.describeDBInstances().dbInstances().size());
        assertEquals(1, rds.describeDBSnapshots(request -> request.snapshotType("manual")).dbSnapshots().size());
        assertEquals(1, rds.describeDBClusterSnapshots(request -> request.snapshotType("manual"))
                .dbClusterSnapshots().size());
    }

    // Catches: a copy, a restore or a replica made under the key of its source where that key is not enabled.
    @Test
    void aSourcesKeyThatIsDisabledIsRefusedUntilItIsEnabled() {
        String key = key();
        rds.createDBCluster(cluster("source", key));
        rds.createDBClusterSnapshot(request -> request.dbClusterIdentifier("source")
                .dbClusterSnapshotIdentifier("source"));
        rds.createDBInstance(instance("source", key));
        rds.createDBSnapshot(request -> request.dbInstanceIdentifier("source").dbSnapshotIdentifier("source"));
        kms.disableKey(request -> request.keyId(key));

        refused("The target", key, () -> rds.copyDBSnapshot(request -> request.sourceDBSnapshotIdentifier("source")
                .targetDBSnapshotIdentifier("made")));
        refused("Specified", key, () -> rds.copyDBClusterSnapshot(request -> request
                .sourceDBClusterSnapshotIdentifier("source").targetDBClusterSnapshotIdentifier("made")));
        refused("The specified", key, () -> rds.restoreDBClusterFromSnapshot(request -> request
                .dbClusterIdentifier("made").snapshotIdentifier("source").engine("aurora-postgresql")));
        refused("The specified", key, () -> rds.restoreDBClusterToPointInTime(request -> request
                .dbClusterIdentifier("made").sourceDBClusterIdentifier("source").useLatestRestorableTime(true)));
        refused("The specified", key, () -> replica(rds, "source", null));
        refused("The specified", key, () -> restored(null));
        refused("The specified", key, () -> restoredToNow(null));

        String other = key();
        assertEquals(other, restored(other).kmsKeyId());
        kms.enableKey(request -> request.keyId(key));
        assertEquals(key, replica(rds, "source", null).kmsKeyId());
    }

    // Catches: a KmsKeyId that a restore or a read replica of a DB instance ignores, of an unencrypted source too.
    @Test
    void anInstanceMadeOfAnotherIsEncryptedUnderTheKeyItNames() {
        rds.createDBInstance(instance("source", null));
        rds.createDBSnapshot(request -> request.dbInstanceIdentifier("source").dbSnapshotIdentifier("source"));
        for (Supplier<DBInstance> plain : List.<Supplier<DBInstance>>of(() -> replica(rds, "source", null),
                () -> restored(null), () -> restoredToNow(null))) {
            assertEquals(Arrays.asList(false, null), encryption(plain.get()));
        }
        String key = key();
        String alias = "alias/" + EnforcementFixtures.uniqueName("storage");
        kms.createAlias(request -> request.aliasName(alias).targetKeyId(key));
        for (Supplier<DBInstance> encrypted : List.<Supplier<DBInstance>>of(() -> replica(rds, "source", alias),
                () -> restored(alias), () -> restoredToNow(alias))) {
            assertEquals(List.of(true, key), encryption(encrypted.get()));
        }
    }

    // Catches: a read replica in another Region that is encrypted where its source is not, or that keeps no key of its
    // Region.
    @Test
    void aReplicaInAnotherRegionNeedsAKeyOfItsRegionWhereItsSourceIsEncrypted() {
        String encrypted = rds.createDBInstance(instance("encrypted", key())).dbInstance().dbInstanceArn();
        String plain = rds.createDBInstance(instance("plain", null)).dbInstance().dbInstanceArn();
        try (RdsClient west = AwsTestClients.create(RdsClient.builder(), account, Region.US_WEST_2);
             KmsClient keys = AwsTestClients.create(KmsClient.builder(), account, Region.US_WEST_2)) {
            String key = keys.createKey().keyMetadata().arn();
            invalid("KmsKeyId must be specified for a read replica of an encrypted source in another Region.",
                    () -> replica(west, encrypted, null));
            invalid("KmsKeyId can't be specified for a read replica of an unencrypted source in another Region.",
                    () -> replica(west, plain, key));
            assertEquals(List.of(), west.describeDBInstances().dbInstances());

            for (DBInstance made : List.of(replica(west, encrypted, key), replica(west, plain, null))) {
                assertEquals(made.readReplicaSourceDBInstanceIdentifier().equals(encrypted)
                        ? List.of(true, key) : Arrays.asList(false, null), encryption(made));
                west.deleteDBInstance(request -> request.dbInstanceIdentifier(made.dbInstanceIdentifier())
                        .skipFinalSnapshot(true));
            }
        }
    }

    // Catches: a replica encrypted under the key it names though its Multi-AZ DB cluster is not encrypted.
    @Test
    void theReplicaOfAnUnencryptedMultiAzClusterTakesNoKey() {
        rds.createDBCluster(multiAz("plain", null));
        String key = key();
        rds.createDBCluster(multiAz("encrypted", key));
        int before = rds.describeDBInstances().dbInstances().size();

        invalid("KmsKeyId can't be specified for a read replica of an unencrypted Multi-AZ DB cluster.",
                () -> replicaOfCluster("plain", key));
        assertEquals(before, rds.describeDBInstances().dbInstances().size());

        assertEquals(Arrays.asList(false, null), encryption(replicaOfCluster("plain", null)));
        String other = key();
        assertEquals(List.of(true, other), encryption(replicaOfCluster("encrypted", other)));
        assertEquals(List.of(true, key), encryption(replicaOfCluster("encrypted", null)));
    }

    // Catches: what is restored from a backup replicated to another Region given the key of the backup's source, which
    // is none of the Region it is restored in.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aRestoreFromAReplicatedBackupKeepsTheKeyOfTheBackup(boolean keyed) {
        String source = rds.createDBInstance(instance("source", key())).dbInstance().dbInstanceArn();
        try (RdsClient west = AwsTestClients.create(RdsClient.builder(), account, Region.US_WEST_2);
             KmsClient keys = AwsTestClients.create(KmsClient.builder(), account, Region.US_WEST_2)) {
            String named = keyed ? keys.createKey().keyMetadata().arn() : null;
            String backup = west.startDBInstanceAutomatedBackupsReplication(request -> request
                    .sourceDBInstanceArn(source).kmsKeyId(named)).dbInstanceAutomatedBackup()
                    .dbInstanceAutomatedBackupsArn();
            String expected = keyed ? named
                    : keys.describeKey(request -> request.keyId("alias/aws/rds")).keyMetadata().arn();
            assertEquals(List.of(true, expected), encryption(restoredFrom(west, backup)));

            west.stopDBInstanceAutomatedBackupsReplication(request -> request.sourceDBInstanceArn(source));
            assertEquals(List.of(true, expected), encryption(restoredFrom(west, backup)));
            west.describeDBInstances().dbInstances().forEach(made -> west.deleteDBInstance(request -> request
                    .dbInstanceIdentifier(made.dbInstanceIdentifier()).skipFinalSnapshot(true)));
        }
    }

    // Catches: a key taken for a copy that AWS cannot encrypt, as its source is not.
    @Test
    void theCopyOfAnUnencryptedClusterSnapshotTakesNoKey() {
        rds.createDBCluster(cluster("source", null));
        rds.createDBClusterSnapshot(request -> request.dbClusterIdentifier("source")
                .dbClusterSnapshotIdentifier("source"));
        RdsException refused = assertThrows(RdsException.class, () -> rds.copyDBClusterSnapshot(request -> request
                .sourceDBClusterSnapshotIdentifier("source").targetDBClusterSnapshotIdentifier("made")
                .kmsKeyId(key())));
        assertEquals("InvalidParameterCombination", refused.awsErrorDetails().errorCode());
        assertEquals(1, rds.describeDBClusterSnapshots(request -> request.snapshotType("manual"))
                .dbClusterSnapshots().size());
    }

    private static void refused(String words, String key, Runnable request) {
        RdsException refused = assertThrows(RdsException.class, request::run);
        assertEquals(List.of("KMSKeyNotAccessibleFault", 400, words + FAULT.formatted(key)),
                List.of(refused.awsErrorDetails().errorCode(), refused.statusCode(),
                        refused.awsErrorDetails().errorMessage()));
    }

    private static void invalid(String message, Runnable request) {
        RdsException refused = assertThrows(RdsException.class, request::run);
        assertEquals(List.of("InvalidParameterCombination", 400, message),
                List.of(refused.awsErrorDetails().errorCode(), refused.statusCode(),
                        refused.awsErrorDetails().errorMessage()));
    }

    private static List<Object> encryption(DBInstance instance) {
        return Arrays.asList(instance.storageEncrypted(), instance.kmsKeyId());
    }

    private static DBInstance replica(RdsClient region, String source, String key) {
        return region.createDBInstanceReadReplica(request -> request
                .dbInstanceIdentifier(EnforcementFixtures.uniqueName("replica-")).sourceDBInstanceIdentifier(source)
                .kmsKeyId(key)).dbInstance();
    }

    private DBInstance replicaOfCluster(String cluster, String key) {
        return rds.createDBInstanceReadReplica(request -> request
                .dbInstanceIdentifier(EnforcementFixtures.uniqueName("replica-")).sourceDBClusterIdentifier(cluster)
                .kmsKeyId(key)).dbInstance();
    }

    private static DBInstance restoredFrom(RdsClient region, String backup) {
        return region.restoreDBInstanceToPointInTime(request -> request
                .targetDBInstanceIdentifier(EnforcementFixtures.uniqueName("replicated-"))
                .sourceDBInstanceAutomatedBackupsArn(backup).useLatestRestorableTime(true)).dbInstance();
    }

    private DBInstance restored(String key) {
        return rds.restoreDBInstanceFromDBSnapshot(request -> request
                .dbInstanceIdentifier(EnforcementFixtures.uniqueName("restored-")).dbSnapshotIdentifier("source")
                .overrideConfiguration(Request.kmsKeyId(key))).dbInstance();
    }

    private DBInstance restoredToNow(String key) {
        return rds.restoreDBInstanceToPointInTime(request -> request
                .targetDBInstanceIdentifier(EnforcementFixtures.uniqueName("now-")).sourceDBInstanceIdentifier("source")
                .useLatestRestorableTime(true).overrideConfiguration(Request.kmsKeyId(key))).dbInstance();
    }

    private static CreateDbClusterRequest cluster(String id, String key) {
        return CreateDbClusterRequest.builder().dbClusterIdentifier(id).engine("aurora-postgresql")
                .masterUsername("dbadmin").masterUserPassword("password123").storageEncrypted(key != null)
                .kmsKeyId(key).build();
    }

    private static CreateDbClusterRequest multiAz(String id, String key) {
        return CreateDbClusterRequest.builder().dbClusterIdentifier(id).engine("postgres")
                .dbClusterInstanceClass("db.m5d.large").allocatedStorage(100).masterUsername("dbadmin")
                .masterUserPassword("password123").storageEncrypted(key != null).kmsKeyId(key).build();
    }

    private static CreateDbInstanceRequest instance(String id, String key) {
        return CreateDbInstanceRequest.builder().dbInstanceIdentifier(id).engine("postgres")
                .dbInstanceClass("db.t4g.small").allocatedStorage(20).masterUsername("dbadmin")
                .masterUserPassword("password123").storageEncrypted(key != null).kmsKeyId(key).build();
    }

    private String key() {
        return kms.createKey().keyMetadata().arn();
    }
}
