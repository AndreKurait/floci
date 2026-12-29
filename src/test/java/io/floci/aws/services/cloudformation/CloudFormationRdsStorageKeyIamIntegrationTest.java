package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.DBCluster;
import software.amazon.awssdk.services.rds.model.DBInstance;

import java.util.List;
import java.util.stream.Stream;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The key of a stack's DB cluster of RDS, DocumentDB or Neptune, new or restored, or of its DB instance is used as who
 * the stack acts as: its service role, or the caller of the operation without one.
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class CloudFormationRdsStorageKeyIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String RDS = allow("rds:*");
    private static final String OWNER = "\"MasterUsername\": \"dbadmin\", \"MasterUserPassword\": \"password123\"";

    // Catches: a stack that makes a cluster under a key neither its role nor its caller may use.
    @Test
    void aStacksClusterUnderAKeyNeedsTheRightToUseTheKey() {
        String key = key();
        assertNeedsTheKey(key, cluster(key, OWNER));
    }

    // Catches: a stack that makes a DB instance, or restores a cluster, under a key its caller may not use.
    @Test
    void aStacksInstanceAndRestoredClusterNeedItToo() {
        String key = key();
        assertNeedsTheKey(key, """
                {"Resources": {"Database": {"Type": "AWS::RDS::DBInstance", "DeletionPolicy": "Delete", "Properties": {
                  "Engine": "postgres", "DBInstanceClass": "db.t4g.small", "AllocatedStorage": "20", %s,
                  "StorageEncrypted": true, "KmsKeyId": "%s"}}}}""".formatted(OWNER, key));
        try (RdsClient rds = rds()) {
            rds.createDBCluster(request -> request.dbClusterIdentifier("source").engine("aurora-postgresql")
                    .masterUsername("dbadmin").masterUserPassword("password123").storageEncrypted(true));
            assertNeedsTheKey(key, cluster(key,
                    "\"SourceDBClusterIdentifier\": \"source\", \"UseLatestRestorableTime\": true"));
            rds.deleteDBCluster(request -> request.dbClusterIdentifier("source").skipFinalSnapshot(true));
        }
    }

    // Catches: a stack that makes a DocumentDB cluster, or restores one, under a key its caller may not use.
    @Test
    void aStacksDocumentDbClusterNeedsItToo() {
        String key = key();
        assertNeedsTheKey(key, documents(OWNER + ", \"StorageEncrypted\": true, \"KmsKeyId\": \"" + key + "\""));
        try (RdsClient rds = rds()) {
            rds.createDBCluster(request -> request.dbClusterIdentifier("source").engine("docdb")
                    .masterUsername("dbadmin").masterUserPassword("password123").storageEncrypted(true).kmsKeyId(key));
            rds.createDBClusterSnapshot(request -> request.dbClusterIdentifier("source")
                    .dbClusterSnapshotIdentifier("source"));
            assertNeedsTheKey(key, documents("\"SnapshotIdentifier\": \"source\""));
            assertNeedsTheKey(key, documents("\"SourceDBClusterIdentifier\": \"source\", "
                    + "\"UseLatestRestorableTime\": true"));
            rds.deleteDBCluster(request -> request.dbClusterIdentifier("source").skipFinalSnapshot(true));
        }
    }

    // Catches: a stack that makes a Neptune cluster, or restores one, under a key its caller may not use as Neptune's
    // guide asks, with the rights RDS's guide asks for alone.
    @Test
    void aStacksNeptuneClusterNeedsWhatNeptuneAsksFor() {
        String key = key();
        String[] others = {"kms:Encrypt", "kms:Decrypt", "kms:GenerateDataKey", "kms:GenerateDataKeyWithoutPlaintext",
                "kms:ReEncryptFrom", "kms:ReEncryptTo"};
        assertNeedsTheKey(key, graph("\"StorageEncrypted\": true, \"KmsKeyId\": \"" + key + "\""), others);
        try (RdsClient rds = rds()) {
            rds.createDBCluster(request -> request.dbClusterIdentifier("source").engine("neptune")
                    .storageEncrypted(true).kmsKeyId(key));
            rds.createDBClusterSnapshot(request -> request.dbClusterIdentifier("source")
                    .dbClusterSnapshotIdentifier("source"));
            assertNeedsTheKey(key, graph("\"SnapshotIdentifier\": \"source\""), others);
            rds.deleteDBCluster(request -> request.dbClusterIdentifier("source").skipFinalSnapshot(true));
        }
    }

    private static String graph(String properties) {
        return """
                {"Resources": {"Database": {"Type": "AWS::Neptune::DBCluster", "DeletionPolicy": "Delete",
                  "Properties": {%s}}}}""".formatted(properties);
    }

    private static String documents(String properties) {
        return """
                {"Resources": {"Database": {"Type": "AWS::DocDB::DBCluster", "DeletionPolicy": "Delete", "Properties": {
                  %s}}}}""".formatted(properties);
    }

    // Catches: a stack that makes a DB instance of another one, under the key of that one or, for a read replica, under
    // the key it names, without the right to use the key.
    @Test
    void aStacksInstanceMadeOfAnotherNeedsItForTheKeyItGets() {
        String key = key();
        try (RdsClient rds = rds()) {
            rds.createDBInstance(request -> request.dbInstanceIdentifier("source").engine("postgres")
                    .dbInstanceClass("db.t4g.small").allocatedStorage(20).masterUsername("dbadmin")
                    .masterUserPassword("password123").storageEncrypted(true).kmsKeyId(key));
            rds.createDBSnapshot(request -> request.dbInstanceIdentifier("source").dbSnapshotIdentifier("source"));
            assertNeedsTheKey(key, copy("\"SourceDBInstanceIdentifier\": \"source\""));
            assertNeedsTheKey(key, copy("\"DBSnapshotIdentifier\": \"source\""));
            assertNeedsTheKey(key, copy("\"SourceDBInstanceIdentifier\": \"source\", "
                    + "\"UseLatestRestorableTime\": true"));

            rds.createDBInstance(request -> request.dbInstanceIdentifier("plain").engine("postgres")
                    .dbInstanceClass("db.t4g.small").allocatedStorage(20).masterUsername("dbadmin")
                    .masterUserPassword("password123"));
            assertNeedsTheKey(key, copy("\"SourceDBInstanceIdentifier\": \"plain\", \"StorageEncrypted\": true, "
                    + "\"KmsKeyId\": \"" + key + "\""));
            for (String source : List.of("source", "plain")) {
                rds.deleteDBInstance(request -> request.dbInstanceIdentifier(source).skipFinalSnapshot(true));
            }
        }
    }

    private static String copy(String source) {
        return """
                {"Resources": {"Database": {"Type": "AWS::RDS::DBInstance", "DeletionPolicy": "Delete", "Properties": {
                  "DBInstanceClass": "db.t4g.small", %s}}}}""".formatted(source);
    }

    private void assertNeedsTheKey(String key, String template, String... others) {
        List<String> before = keys();
        List<String> needed = Stream.concat(Stream.of("kms:DescribeKey", "kms:CreateGrant"), Stream.of(others))
                .toList();
        for (String missing : needed) {
            createAs(caller(STACKS_ONLY, RDS, statement("Allow",
                    needed.stream().filter(action -> !action.equals(missing)).toList(), key)), template, null);
            assertEquals("ROLLBACK_COMPLETE", terminal());
            assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                    containsString("The specified KMS key [" + key + "] does not exist, is not enabled or you do not "
                            + "have permissions to access it."));
            deleteStack(root);
            assertEquals(before, keys());
        }
        createAs(root, template, serviceRole(EnforcementFixtures.uniqueName("database"),
                String.join(",", RDS, statement("Allow", needed, key))));
        assertEquals("CREATE_COMPLETE", terminal());
        assertEquals(Stream.concat(before.stream(), Stream.of(key)).sorted().toList(), keys());
        deleteStack(root);
        assertEquals(before, keys());
    }

    private static String cluster(String key, String properties) {
        return """
                {"Resources": {"Database": {"Type": "AWS::RDS::DBCluster", "DeletionPolicy": "Delete", "Properties": {
                  "Engine": "aurora-postgresql", %s, "StorageEncrypted": true, "KmsKeyId": "%s"}}}}"""
                .formatted(properties, key);
    }

    private String key() {
        return EnforcementFixtures.createKmsKeyNamed(port(), auth(account, "kms"), "alias/storage-" + suffix);
    }

    /** The keys of the account's databases, "none" for one without. */
    private List<String> keys() {
        try (RdsClient rds = rds()) {
            return Stream.concat(rds.describeDBClusters().dbClusters().stream().map(DBCluster::kmsKeyId),
                    rds.describeDBInstances().dbInstances().stream().map(DBInstance::kmsKeyId))
                    .map(named -> named == null ? "none" : named).sorted().toList();
        }
    }

    private RdsClient rds() {
        return AwsTestClients.create(RdsClient.builder(), account, Region.US_EAST_1);
    }
}
