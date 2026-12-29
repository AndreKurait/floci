package io.floci.aws.services.rds;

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
import software.amazon.awssdk.services.rds.model.RdsException;

import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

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
        refused("The specified", key, () -> rds.createDBInstance(instance("made", key)));
        refused("The target", key, () -> rds.copyDBSnapshot(request -> request.sourceDBSnapshotIdentifier("source")
                .targetDBSnapshotIdentifier("made").kmsKeyId(key)));
        refused("Specified", key, () -> rds.copyDBClusterSnapshot(request -> request
                .sourceDBClusterSnapshotIdentifier("source").targetDBClusterSnapshotIdentifier("made").kmsKeyId(key)));

        assertEquals(1, rds.describeDBClusters().dbClusters().size());
        assertEquals(1, rds.describeDBInstances().dbInstances().size());
        assertEquals(1, rds.describeDBSnapshots(request -> request.snapshotType("manual")).dbSnapshots().size());
        assertEquals(1, rds.describeDBClusterSnapshots(request -> request.snapshotType("manual"))
                .dbClusterSnapshots().size());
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

    private static CreateDbClusterRequest cluster(String id, String key) {
        return CreateDbClusterRequest.builder().dbClusterIdentifier(id).engine("aurora-postgresql")
                .masterUsername("dbadmin").masterUserPassword("password123").storageEncrypted(key != null)
                .kmsKeyId(key).build();
    }

    private static CreateDbInstanceRequest instance(String id, String key) {
        return CreateDbInstanceRequest.builder().dbInstanceIdentifier(id).engine("postgres")
                .dbInstanceClass("db.t4g.small").allocatedStorage(20).masterUsername("dbadmin")
                .masterUserPassword("password123").storageEncrypted(true).kmsKeyId(key).build();
    }

    private String key() {
        return kms.createKey().keyMetadata().arn();
    }
}
