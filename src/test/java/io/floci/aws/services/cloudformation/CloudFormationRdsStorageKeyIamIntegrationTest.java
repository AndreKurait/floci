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
 * The key of a stack's DB cluster, new or restored, or of its DB instance is used as who the stack acts as: its
 * service role, or the caller of the operation without one.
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

    private void assertNeedsTheKey(String key, String template) {
        List<String> before = keys();
        String describes = statement("Allow", "kms:DescribeKey", key);
        String grants = statement("Allow", "kms:CreateGrant", key);
        for (String half : List.of(describes, grants)) {
            createAs(caller(STACKS_ONLY, RDS, half), template, null);
            assertEquals("ROLLBACK_COMPLETE", terminal());
            assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                    containsString("The specified KMS key [" + key + "] does not exist, is not enabled or you do not "
                            + "have permissions to access it."));
            deleteStack(root);
            assertEquals(before, keys());
        }
        createAs(root, template, serviceRole(EnforcementFixtures.uniqueName("database"),
                String.join(",", RDS, describes, grants)));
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
