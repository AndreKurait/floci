package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.DBCluster;
import software.amazon.awssdk.services.rds.model.Tag;

import java.util.Set;
import java.util.stream.Collectors;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * What a failed update of an {@code AWS::RDS::DBCluster} leaves behind, read back through the AWS SDK:
 * a later resource fails the update after the cluster took a new tag, deletion protection and backup
 * window, and the rollback gives back what the previous template declared.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class RdsClusterRollbackCfnIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-cluster-rollback");

    // Catches: a cluster whose update changed a tag kept the new tag after the rollback.
    @Test
    void aLaterFailureGivesTheClusterItsPreviousTags() {
        Stack created = stack.create(template("blue", false, "03:00-04:00", ""));
        String arn = cluster(output(created, "ClusterId")).dbClusterArn();

        stack.update(template("green", false, "03:00-04:00", CfnStackWaits.failingResourceAfter("Cluster")),
                "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(Set.of("env=blue"), rds().listTagsForResource(request -> request.resourceName(arn))
                .tagList().stream().filter(tag -> !tag.key().startsWith("aws:"))
                .map(RdsClusterRollbackCfnIntegrationTest::pair).collect(Collectors.toSet()));
    }

    // Catches: a cluster whose update switched deletion protection on, or moved the backup window, kept
    // the new values after the rollback, so the stack could no longer delete or schedule it as declared.
    @Test
    void aLaterFailureGivesTheClusterItsPreviousProtectionAndBackupWindow() {
        Stack created = stack.create(template("blue", false, "03:00-04:00", ""));
        String id = output(created, "ClusterId");

        stack.update(template("blue", true, "05:00-06:00", CfnStackWaits.failingResourceAfter("Cluster")),
                "UPDATE_ROLLBACK_COMPLETE");

        DBCluster restored = cluster(id);
        assertFalse(restored.deletionProtection());
        assertEquals("03:00-04:00", restored.preferredBackupWindow());
    }

    private DBCluster cluster(String id) {
        return rds().describeDBClusters(request -> request.dbClusterIdentifier(id)).dbClusters().getFirst();
    }

    private static String pair(Tag tag) {
        return tag.key() + "=" + tag.value();
    }

    private RdsClient rds() {
        return stack.client(RdsClient.builder());
    }

    private static String template(String tag, boolean protection, String backupWindow, String failing) {
        return """
                {"Resources": {
                  "Cluster": {"Type": "AWS::RDS::DBCluster", "Properties": {"Engine": "aurora-postgresql",
                    "MasterUsername": "dbadmin", "MasterUserPassword": "password123",
                    "DeletionProtection": %b, "PreferredBackupWindow": "%s",
                    "PreferredMaintenanceWindow": "sun:07:00-sun:08:00",
                    "Tags": [{"Key": "env", "Value": "%s"}]}}%s
                }, "Outputs": {
                  "ClusterId": {"Value": {"Ref": "Cluster"}}
                }}
                """.formatted(protection, backupWindow, tag, failing);
    }
}
