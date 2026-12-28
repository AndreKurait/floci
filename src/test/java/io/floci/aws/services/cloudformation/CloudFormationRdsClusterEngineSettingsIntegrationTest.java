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
 * declared.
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
