package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.DBCluster;
import software.amazon.awssdk.services.rds.model.DBInstance;
import software.amazon.awssdk.services.rds.model.DbClusterNotFoundException;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The storage type, network type, engine lifecycle support, minor version upgrade, backtrack window,
 * allocated storage, IOPS and instance class members of {@code AWS::RDS::DBCluster}, read back through
 * {@code DescribeDBClusters}: a created cluster has them, an update changes them in place, a template
 * that leaves one out leaves it as it is, and a failed update puts back the ones the previous template
 * declared. The engine version and the parameter groups that come with it are changed in place as well.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class CloudFormationRdsClusterEngineSettingsIntegrationTest {

    private static final String DISABLED = "open-source-rds-extended-support-disabled";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-rds-cluster-engine-settings");

    @Test
    void aClusterTakesItsEngineSettingsFromTheTemplateAndFollowsThemInPlace() {
        String clusterId = output(stack.create(template(settings("aurora", "IPV4", 3000, true), false)),
                "ClusterId");
        DBCluster created = describe(clusterId);
        assertEquals("aurora", created.storageType());
        assertEquals("IPV4", created.networkType());
        assertEquals(DISABLED, created.engineLifecycleSupport());
        assertTrue(created.autoMinorVersionUpgrade());
        assertEquals(100, created.allocatedStorage());
        assertEquals(3000, created.iops());
        assertEquals("db.r6g.large", created.dbClusterInstanceClass());

        String changed = output(stack.update(
                template(settings("aurora-iopt1", "DUAL", 4000, false), false), "UPDATE_COMPLETE"),
                "ClusterId");
        assertEquals(clusterId, changed);
        DBCluster updated = describe(clusterId);
        assertEquals("aurora-iopt1", updated.storageType());
        assertEquals("DUAL", updated.networkType());
        assertFalse(updated.autoMinorVersionUpgrade());
        assertEquals(4000, updated.iops());
    }

    @Test
    void aTemplateThatLeavesTheEngineSettingsOutLeavesThemAsTheyAre() {
        String clusterId = output(stack.create(template(settings("aurora", "DUAL", 3000, true), false)),
                "ClusterId");

        stack.update(template("", false), "UPDATE_COMPLETE");

        DBCluster left = describe(clusterId);
        assertEquals("aurora", left.storageType());
        assertEquals("DUAL", left.networkType());
        assertEquals(3000, left.iops());
        assertTrue(left.autoMinorVersionUpgrade());
    }

    @Test
    void aClusterThatDeclaresNoEngineSettingReportsNone() {
        String clusterId = output(stack.create(template("", false)), "ClusterId");

        DBCluster created = describe(clusterId);
        assertNull(created.storageType());
        assertNull(created.networkType());
        assertNull(created.iops());
    }

    @Test
    void aFailedUpdatePutsBackTheEngineSettingsThePreviousTemplateDeclared() {
        String clusterId = output(stack.create(template(settings("aurora", "IPV4", 3000, true), false)),
                "ClusterId");

        // The cluster takes the new settings, then a later resource fails, so the stack rolls back.
        stack.update(template(settings("aurora-iopt1", "DUAL", 4000, false), true), "UPDATE_ROLLBACK_COMPLETE");

        DBCluster restored = describe(clusterId);
        assertEquals("aurora", restored.storageType());
        assertEquals("IPV4", restored.networkType());
        assertEquals(3000, restored.iops());
        assertTrue(restored.autoMinorVersionUpgrade());
    }

    @Test
    void anUpdateWithAStorageTypeTheEngineRefusesRollsBackAndChangesNothing() {
        String clusterId = output(stack.create(template(settings("aurora", "IPV4", 3000, true), false)),
                "ClusterId");

        stack.update(template(settings("gp3", "DUAL", 4000, false), false), "UPDATE_ROLLBACK_COMPLETE");

        DBCluster unchanged = describe(clusterId);
        assertEquals("aurora", unchanged.storageType());
        assertEquals("IPV4", unchanged.networkType());
        assertEquals(3000, unchanged.iops());
    }

    /**
     * The first is refused before the cluster is made. The second takes its engine from the cluster it is a copy of, so
     * that the feature of its role is refused by the cluster, which then goes again.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "\"Engine\": \"aurora-postgresql\", \"MasterUsername\": \"dbadmin\", "
                    + "\"MasterUserPassword\": \"password123\", \"EnableGlobalWriteForwarding\": true"
                    + "|EnableGlobalWriteForwarding is only supported",
            "\"SourceDBClusterIdentifier\": {\"Ref\": \"Source\"}, \"UseLatestRestorableTime\": true, "
                    + "\"AssociatedRoles\": [{\"FeatureName\": \"unknown\", "
                    + "\"RoleArn\": \"arn:aws:iam::000000000000:role/feature\"}]"
                    + "|The feature unknown is not supported"})
    void aRefusedCreateLeavesNoClusterBehind(String refused, String reason) {
        stack.create("""
                {"Resources": {
                  "Source": {"Type": "AWS::RDS::DBCluster", "Properties": {"Engine": "aurora-postgresql",
                    "MasterUsername": "dbadmin", "MasterUserPassword": "password123"}},
                  "Cluster": {"Type": "AWS::RDS::DBCluster", "DependsOn": "Source", "Properties": {
                    "DBClusterIdentifier": "%s", "DeletionProtection": true, %s}}}}
                """.formatted(stack.name(), refused), "ROLLBACK_COMPLETE");

        String failure = CfnStackWaits.failedResourceReason(stack.name());
        assertTrue(failure.contains(reason), failure);
        assertThrows(DbClusterNotFoundException.class, () -> describe(stack.name()));
    }

    @Test
    void anUpdateUpgradesTheClusterAndGivesItAndItsInstancesTheGroupsOfTheNewVersion() {
        String clusterId = output(stack.create(versioned("16.3", "Sixteen", "", false)), "ClusterId");
        assertGroup("Sixteen", describe(clusterId));

        stack.update(versioned("17.4", "Seventeen", ", \"DBInstanceParameterGroupName\": {\"Ref\": \"Instances\"}",
                false), "UPDATE_COMPLETE");

        DBCluster upgraded = describe(clusterId);
        assertEquals("17.4", upgraded.engineVersion());
        assertGroup("Seventeen", upgraded);
        DBInstance writer = stack.client(RdsClient.builder()).describeDBInstances(request -> request
                .dbInstanceIdentifier(physicalId("Writer"))).dbInstances().getFirst();
        assertEquals("17.4", writer.engineVersion());
        assertEquals(physicalId("Instances"),
                writer.dbParameterGroups().getFirst().dbParameterGroupName());

        stack.update(versioned("16.3", "Seventeen", "", false), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("17.4", describe(clusterId).engineVersion());
    }

    /** As AWS's handler, which sends the group of the previous template in a rollback and no engine version. */
    @Test
    void aFailedUpdatePutsTheParameterGroupBackAndLeavesTheNewVersion() {
        String clusterId = output(stack.create(versioned("16.3", "Sixteen", "", false)), "ClusterId");

        stack.update(versioned("16.14", "Other", "", true), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals("16.14", describe(clusterId).engineVersion());
        assertGroup("Sixteen", describe(clusterId));
        stack.update(versioned("16.14", "Other", "", false), "UPDATE_COMPLETE");
        assertGroup("Other", describe(clusterId));
    }

    /** The group of the version before is refused by the rollback, as the cluster has the new version. */
    @Test
    void anUpdateAfterASkippedRollbackLeavesTheVersionThatItsTemplateKeeps() {
        String clusterId = output(stack.create(versioned("16.3", "Sixteen", "", false)), "ClusterId");
        stack.update(versioned("17.4", "Seventeen", "", true), "UPDATE_ROLLBACK_FAILED");
        CfnStackWaits.continueUpdateRollback(stack.name(), null, "Cluster");
        CfnStackWaits.awaitStatus(stack.name(), "UPDATE_ROLLBACK_COMPLETE");

        stack.update(versioned("16.3", "Seventeen", "", false), "UPDATE_COMPLETE");

        assertEquals("17.4", describe(clusterId).engineVersion());
        assertGroup("Seventeen", describe(clusterId));
    }

    private String physicalId(String logicalId) {
        return stack.resources(stack.name()).get(logicalId);
    }

    private void assertGroup(String logicalId, DBCluster cluster) {
        assertEquals(physicalId(logicalId), cluster.dbClusterParameterGroup());
    }

    /** A cluster of {@code version} with the parameter group {@code group}, and an instance in it. */
    private static String versioned(String version, String group, String properties, boolean laterFails) {
        return """
                {"Resources": {
                  "Sixteen": {"Type": "AWS::RDS::DBClusterParameterGroup", "Properties": {
                    "Family": "aurora-postgresql16", "Description": "test", "Parameters": {}}},
                  "Other": {"Type": "AWS::RDS::DBClusterParameterGroup", "Properties": {
                    "Family": "aurora-postgresql16", "Description": "test", "Parameters": {}}},
                  "Seventeen": {"Type": "AWS::RDS::DBClusterParameterGroup", "Properties": {
                    "Family": "aurora-postgresql17", "Description": "test", "Parameters": {}}},
                  "Instances": {"Type": "AWS::RDS::DBParameterGroup", "Properties": {
                    "Family": "aurora-postgresql17", "Description": "test"}},
                  "Cluster": {"Type": "AWS::RDS::DBCluster", "Properties": {"Engine": "aurora-postgresql",
                    "MasterUsername": "dbadmin", "MasterUserPassword": "password123", "EngineVersion": "%s",
                    "DBClusterParameterGroupName": {"Ref": "%s"}%s}},
                  "Writer": {"Type": "AWS::RDS::DBInstance", "Properties": {"Engine": "aurora-postgresql",
                    "DBClusterIdentifier": {"Ref": "Cluster"}, "DBInstanceClass": "db.r6g.large"}}%s
                }, "Outputs": {"ClusterId": {"Value": {"Ref": "Cluster"}}}}
                """.formatted(version, group, properties,
                laterFails ? CfnStackWaits.failingResourceAfter("Cluster") : "");
    }

    private static String settings(String storageType, String networkType, int iops, boolean minorUpgrade) {
        return """
                , "StorageType": "%s", "NetworkType": "%s", "EngineLifecycleSupport": "%s",
                  "AutoMinorVersionUpgrade": %b, "AllocatedStorage": 100, "Iops": %d,
                  "DBClusterInstanceClass": "db.r6g.large"
                """.formatted(storageType, networkType, DISABLED, minorUpgrade, iops);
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
