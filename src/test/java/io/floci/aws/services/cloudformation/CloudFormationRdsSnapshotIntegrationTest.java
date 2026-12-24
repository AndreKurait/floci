package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.CfnStackWaits.failingResourceAfter;
import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A stack takes a snapshot of a DB instance and of a DB cluster, tags them and deletes them with itself. */
@QuarkusTest
@TestProfile(CloudFormationRdsSnapshotIntegrationTest.WithoutContainers.class)
class CloudFormationRdsSnapshotIntegrationTest {

    private static final String ACCOUNT = "417263958033";
    private static final String ARN = "arn:aws:rds:us-east-1:" + ACCOUNT + ":";

    @Inject
    RdsService rds;

    @Test
    void theSnapshotsFollowTheTemplateAndAFailedUpdateIsUndone() {
        String name = "rds-snap-" + UUID.randomUUID().toString().substring(0, 8);
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT,
                Region.US_EAST_1)) {
            try {
                Stack created = CfnStackWaits.createStack(cfn, name, template(name, "", "one", ""),
                        "CREATE_COMPLETE");
                assertEquals(ARN + "snapshot:" + name, output(created, "Snapshot"));
                assertEquals(ARN + "cluster-snapshot:" + name, output(created, "ClusterSnapshot"));
                assertEquals("postgres,available,manual,audit", output(created, "Taken"));
                assertEquals("aurora-postgresql,available,manual,audit", output(created, "ClusterTaken"));
                assertTags(name, "one");

                CfnStackWaits.updateStack(cfn, name, template(name, "", "two", failingResourceAfter("Settled")),
                        "UPDATE_ROLLBACK_COMPLETE");
                assertTags(name, "one");

                CfnStackWaits.updateStack(cfn, name, template(name, "", "two", ""), "UPDATE_COMPLETE");
                assertTags(name, "two");

                Stack replaced = CfnStackWaits.updateStack(cfn, name, template(name, "-b", "two", ""),
                        "UPDATE_COMPLETE");
                assertEquals(ARN + "snapshot:" + name + "-b", output(replaced, "Snapshot"));
                assertTags(name + "-b", "two");
                assertGone(name);
            } finally {
                CfnStackWaits.deleteStack(cfn, name);
            }
        }
        assertGone(name + "-b");
    }

    private void assertTags(String snapshot, String step) {
        RequestScopes.runAs(ACCOUNT, Region.US_EAST_1.id(), () -> {
            assertEquals(Map.of("step", step), rds.storedTags(ARN + "snapshot:" + snapshot));
            assertEquals(Map.of("step", step), rds.storedTags(ARN + "cluster-snapshot:" + snapshot));
        });
    }

    private void assertGone(String snapshot) {
        String region = Region.US_EAST_1.id();
        RequestScopes.runAs(ACCOUNT, region, () -> {
            assertTrue(rds.describeDbSnapshots(null, null, region).stream()
                    .noneMatch(each -> each.getDbSnapshotArn().endsWith(":" + snapshot)));
            assertTrue(rds.describeDbClusterSnapshots(null, null, null, region).stream()
                    .noneMatch(each -> each.getDbClusterSnapshotArn().endsWith(":" + snapshot)));
        });
    }

    private static String template(String name, String more, String step, String extra) {
        return """
                {"Resources": {
                  "Instance": {"Type": "AWS::RDS::DBInstance", "DeletionPolicy": "Delete", "Properties": {
                    "DBInstanceIdentifier": "%1$s", "Engine": "postgres", "DBInstanceClass": "db.t3.micro",
                    "MasterUsername": "audit", "MasterUserPassword": "password1", "AllocatedStorage": "20"}},
                  "Cluster": {"Type": "AWS::RDS::DBCluster", "DeletionPolicy": "Delete", "Properties": {
                    "DBClusterIdentifier": "%1$s-c", "Engine": "aurora-postgresql", "MasterUsername": "audit",
                    "MasterUserPassword": "password1"}},
                  "Snapshot": {"Type": "AWS::RDS::DBSnapshot", "Properties": {
                    "DBSnapshotIdentifier": "%1$s%2$s", "DBInstanceIdentifier": {"Ref": "Instance"},
                    "Tags": [{"Key": "step", "Value": "%3$s"}]}},
                  "ClusterSnapshot": {"Type": "AWS::RDS::ClusterSnapshot", "Properties": {
                    "DBClusterSnapshotIdentifier": "%1$s%2$s", "DBClusterIdentifier": {"Ref": "Cluster"},
                    "Tags": [{"Key": "step", "Value": "%3$s"}]}},
                  "Settled": {"Type": "AWS::CloudFormation::WaitConditionHandle",
                    "DependsOn": ["Snapshot", "ClusterSnapshot"]}%4$s},
                 "Outputs": {
                  "Snapshot": {"Value": {"Ref": "Snapshot"}}, "ClusterSnapshot": {"Value": {"Ref": "ClusterSnapshot"}},
                  "Taken": {"Value": {"Fn::Sub": "${Snapshot.Engine},${Snapshot.Status},${Snapshot.SnapshotType},\
                ${Snapshot.MasterUsername}"}},
                  "ClusterTaken": {"Value": {"Fn::Sub": "${ClusterSnapshot.Engine},${ClusterSnapshot.Status},\
                ${ClusterSnapshot.SnapshotType},${ClusterSnapshot.MasterUsername}"}}}}"""
                .formatted(name, more, step, extra);
    }

    public static class WithoutContainers implements QuarkusTestProfile {

        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci.services.rds.mock", "true");
        }
    }
}
