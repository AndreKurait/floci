package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.DBCluster;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * The Enhanced Monitoring interval and role members of {@code AWS::RDS::DBCluster}, read back through
 * {@code DescribeDBClusters}: a created cluster has them, an update changes them in place, a template
 * that leaves them out leaves them as they are, and a failed update puts back the ones the previous
 * template declared.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class CloudFormationRdsClusterMonitoringIntegrationTest {

    private static final String ROLE = "arn:aws:iam::000000000000:role/rds-monitoring";

    private static final String OTHER_ROLE = "arn:aws:iam::000000000000:role/rds-monitoring-two";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-rds-cluster-monitoring");

    @Test
    void aClusterTakesItsMonitoringIntervalAndRoleFromTheTemplateAndFollowsThemInPlace() {
        String clusterId = output(stack.create(template(monitoring(60, ROLE), false)), "ClusterId");
        DBCluster created = describe(clusterId);
        assertEquals(60, created.monitoringInterval());
        assertEquals(ROLE, created.monitoringRoleArn());

        String changed = output(stack.update(template(monitoring(30, OTHER_ROLE), false), "UPDATE_COMPLETE"),
                "ClusterId");
        assertEquals(clusterId, changed);
        DBCluster updated = describe(clusterId);
        assertEquals(30, updated.monitoringInterval());
        assertEquals(OTHER_ROLE, updated.monitoringRoleArn());
    }

    @Test
    void aTemplateThatLeavesTheMonitoringSettingsOutLeavesThemAsTheyAre() {
        String clusterId = output(stack.create(template(monitoring(60, ROLE), false)), "ClusterId");

        stack.update(template("", false), "UPDATE_COMPLETE");

        DBCluster left = describe(clusterId);
        assertEquals(60, left.monitoringInterval());
        assertEquals(ROLE, left.monitoringRoleArn());
    }

    @Test
    void aClusterThatDeclaresNoMonitoringSettingHasMonitoringOff() {
        String clusterId = output(stack.create(template("", false)), "ClusterId");

        DBCluster created = describe(clusterId);
        assertEquals(0, created.monitoringInterval());
        assertNull(created.monitoringRoleArn());
    }

    @Test
    void aFailedUpdatePutsBackTheMonitoringSettingsThePreviousTemplateDeclared() {
        String clusterId = output(stack.create(template(monitoring(60, ROLE), false)), "ClusterId");

        // The cluster takes the new settings, then a later resource fails, so the stack rolls back.
        stack.update(template(monitoring(30, OTHER_ROLE), true), "UPDATE_ROLLBACK_COMPLETE");

        DBCluster restored = describe(clusterId);
        assertEquals(60, restored.monitoringInterval());
        assertEquals(ROLE, restored.monitoringRoleArn());
    }

    @Test
    void anUpdateWithAnIntervalAndNoRoleRollsBackAndChangesNothing() {
        String clusterId = output(stack.create(template("", false)), "ClusterId");

        stack.update(template(", \"MonitoringInterval\": 60", false), "UPDATE_ROLLBACK_COMPLETE");

        DBCluster unchanged = describe(clusterId);
        assertEquals(0, unchanged.monitoringInterval());
        assertNull(unchanged.monitoringRoleArn());
    }

    private static String monitoring(int interval, String role) {
        return ", \"MonitoringInterval\": %d, \"MonitoringRoleArn\": \"%s\"".formatted(interval, role);
    }

    /** The cluster with the {@code properties} given, and a resource that fails after it when {@code laterFails}. */
    private static String template(String properties, boolean laterFails) {
        return """
                {"Resources": {
                  "Cluster": {"Type": "AWS::RDS::DBCluster", "Properties": {"Engine": "aurora-postgresql",
                    "MasterUsername": "dbadmin", "MasterUserPassword": "password123"%s}}%s
                }, "Outputs": {"ClusterId": {"Value": {"Ref": "Cluster"}}}}
                """.formatted(properties, laterFails ? CfnStackWaits.failingResourceAfter("Cluster") : "");
    }

    private DBCluster describe(String clusterId) {
        RdsClient rds = stack.client(RdsClient.builder());
        return rds.describeDBClusters(request -> request.dbClusterIdentifier(clusterId)).dbClusters().getFirst();
    }
}
