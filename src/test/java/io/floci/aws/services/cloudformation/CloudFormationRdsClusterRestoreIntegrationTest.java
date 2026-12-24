package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.DBCluster;

import java.util.List;
import java.util.Objects;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An {@code AWS::RDS::DBCluster} made from a snapshot or from another cluster: it has the source's database, user and
 * encryption, which no later update takes for a change of the template.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class CloudFormationRdsClusterRestoreIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-rds-cluster-restore");

    private String source;
    private String snapshot;

    @BeforeEach
    void makeASource() {
        source = stack.name() + "-source";
        snapshot = stack.name() + "-snapshot";
        rds().createDBCluster(request -> request.dbClusterIdentifier(source).engine("aurora-postgresql")
                .masterUsername("owner").masterUserPassword("password123").databaseName("orders")
                .storageEncrypted(true));
        rds().createDBClusterSnapshot(request -> request.dbClusterSnapshotIdentifier(snapshot)
                .dbClusterIdentifier(source));
    }

    @AfterEach
    void deleteTheSource() {
        rds().deleteDBClusterSnapshot(request -> request.dbClusterSnapshotIdentifier(snapshot));
        rds().deleteDBCluster(request -> request.dbClusterIdentifier(source).skipFinalSnapshot(true));
    }

    @Test
    void aRestoredClusterStaysThroughUpdatesUntilTheTemplateNamesOtherData() {
        String fromSnapshot = "\"SnapshotIdentifier\": \"" + snapshot + "\"";
        String restored = output(stack.create(template("aurora-postgresql", fromSnapshot
                + ", \"BackupRetentionPeriod\": 3", "")), "ClusterId");
        assertCopied(restored);
        assertEquals(3, cluster(restored).backupRetentionPeriod());

        assertEquals(restored, output(stack.update(template("aurora-postgresql", fromSnapshot
                + ", \"BackupRetentionPeriod\": 5, \"DeletionProtection\": false", ""), "UPDATE_COMPLETE"),
                "ClusterId"));
        assertEquals(restored, output(stack.update(template("aurora-postgresql", fromSnapshot
                + ", \"BackupRetentionPeriod\": 6", ""), "UPDATE_COMPLETE"), "ClusterId"));
        assertEquals(6, cluster(restored).backupRetentionPeriod());
        assertCopied(restored);

        String fromCluster = "\"SourceDBClusterIdentifier\": \"" + source + "\", \"UseLatestRestorableTime\": true";
        stack.update(template("aurora-postgresql", fromCluster, CfnStackWaits.failingResourceAfter("Cluster")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of(restored), stackClusters());

        String copied = output(stack.update(template("aurora-postgresql", fromCluster, ""), "UPDATE_COMPLETE"),
                "ClusterId");
        assertNotEquals(restored, copied);
        assertEquals(List.of(copied), stackClusters());
        assertCopied(copied);
        assertEquals(copied, output(stack.update(template("aurora-postgresql", fromCluster
                + ", \"BackupRetentionPeriod\": 2", ""), "UPDATE_COMPLETE"), "ClusterId"));
    }

    /** "If you don't specify the SnapshotIdentifier property, an empty DB cluster is created", AWS's reference says. */
    @Test
    void aTemplateThatDropsTheSnapshotGetsAnEmptyCluster() {
        String restored = output(stack.create(template("aurora-postgresql", "\"SnapshotIdentifier\": \"" + snapshot
                + "\"", "")), "ClusterId");

        String empty = output(stack.update(template("aurora-postgresql", """
                "MasterUsername": "dbadmin", "MasterUserPassword": "password123\"""", ""), "UPDATE_COMPLETE"),
                "ClusterId");

        assertNotEquals(restored, empty);
        assertEquals("dbadmin", cluster(empty).masterUsername());
        assertEquals(List.of(empty), stackClusters());
    }

    @Test
    void whatCannotBeRestoredOrChangedLeavesNoCluster() {
        for (String properties : List.of("\"SnapshotIdentifier\": \"none\"",
                "\"SourceDBClusterIdentifier\": \"none\", \"UseLatestRestorableTime\": true",
                "\"SourceDBClusterIdentifier\": \"" + source + "\"",
                "\"SnapshotIdentifier\": \"" + snapshot + "\", \"MasterUserPassword\": \"password456\","
                        + " \"ManageMasterUserPassword\": true")) {
            CfnStackWaits.createStack(cfn(), stack.name(), template("aurora-postgresql", properties, ""),
                    "ROLLBACK_COMPLETE");
            assertEquals(List.of(), stackClusters(), properties);
            CfnStackWaits.deleteStack(cfn(), stack.name());
        }
    }

    /** RestoreDBClusterToPointInTime does not copy MySQL here, so the cluster is empty and says so. */
    @Test
    void aSourceThatIsNotCopiedIsNamedInTheStatusReason() {
        String made = output(stack.create(template("aurora-mysql", "\"SourceDBClusterIdentifier\": \"" + source
                + "\", \"UseLatestRestorableTime\": true, \"MasterUsername\": \"dbadmin\","
                + " \"MasterUserPassword\": \"password123\"", "")), "ClusterId");

        assertEquals("dbadmin", cluster(made).masterUsername());
        assertTrue(cfn().describeStackEvents(request -> request.stackName(stack.name())).stackEvents().stream()
                .map(StackEvent::resourceStatusReason).filter(Objects::nonNull).anyMatch(reason -> reason.contains(
                        "of AWS::RDS::DBCluster: SourceDBClusterIdentifier, UseLatestRestorableTime.")));
    }

    private void assertCopied(String clusterId) {
        DBCluster cluster = cluster(clusterId);
        assertEquals("owner", cluster.masterUsername());
        assertEquals("orders", cluster.databaseName());
        assertTrue(cluster.storageEncrypted());
    }

    private static String template(String engine, String properties, String more) {
        return """
                {"Resources": {"Cluster": {"Type": "AWS::RDS::DBCluster", "DeletionPolicy": "Delete",
                  "UpdateReplacePolicy": "Delete", "Properties": {"Engine": "%s", %s}}%s},
                 "Outputs": {"ClusterId": {"Value": {"Ref": "Cluster"}}}}""".formatted(engine, properties, more);
    }

    private List<String> stackClusters() {
        return rds().describeDBClusters().dbClusters().stream().map(DBCluster::dbClusterIdentifier)
                .filter(id -> id.startsWith(stack.name()) && !id.equals(source)).toList();
    }

    private DBCluster cluster(String id) {
        return rds().describeDBClusters(request -> request.dbClusterIdentifier(id)).dbClusters().getFirst();
    }

    private RdsClient rds() {
        return stack.client(RdsClient.builder());
    }

    private CloudFormationClient cfn() {
        return stack.client(CloudFormationClient.builder());
    }
}
