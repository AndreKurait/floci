package io.floci.aws.services.cloudformation;

import io.floci.aws.services.rds.RdsService;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.DBCluster;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.ParameterType;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.floci.aws.testing.CfnStackWaits.FAILING_RESOURCE_REASON;
import static io.floci.aws.testing.CfnStackWaits.failedResourceReason;
import static io.floci.aws.testing.CfnStackWaits.output;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The backup retention period, tag copying, CloudWatch Logs exports and Performance Insights members of
 * {@code AWS::RDS::DBCluster}, read back through {@code DescribeDBClusters}: a created cluster has them, an
 * update changes them in place, one that drops a setting sends what AWS's handler does, and a failed update
 * puts back the ones the previous template declared, and of the others what AWS's handler does.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class CloudFormationRdsClusterSettingsIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-rds-cluster-settings");

    @Inject
    RdsService rdsService;

    @Inject
    CloudFormationService cloudFormationService;

    @Test
    void aClusterTakesItsSettingsFromTheTemplateAndFollowsThemInPlace() {
        String clusterId = output(stack.create(template(settings(7, true, "[\"postgresql\"]", 31), false)),
                "ClusterId");
        DBCluster created = describe(clusterId);
        assertEquals(7, created.backupRetentionPeriod());
        assertTrue(created.copyTagsToSnapshot());
        assertEquals(List.of("postgresql"), created.enabledCloudwatchLogsExports());
        assertTrue(created.performanceInsightsEnabled());
        assertEquals(31, created.performanceInsightsRetentionPeriod());
        assertEquals("standard", created.databaseInsightsModeAsString());

        String changed = output(stack.update(
                template(settings(14, false, "[\"postgresql\", \"upgrade\"]", 62), false), "UPDATE_COMPLETE"),
                "ClusterId");
        assertEquals(clusterId, changed);
        DBCluster updated = describe(clusterId);
        assertEquals(14, updated.backupRetentionPeriod());
        assertFalse(updated.copyTagsToSnapshot());
        assertEquals(List.of("postgresql", "upgrade"), updated.enabledCloudwatchLogsExports());
        assertEquals(62, updated.performanceInsightsRetentionPeriod());
    }

    @Test
    void aTemplateThatDropsTheSettingsEndsTheRetentionPeriodAndItsLogTypesAndLeavesTheOthers() {
        String clusterId = output(stack.create(template(settings(7, true, "[\"postgresql\"]", 31), false)),
                "ClusterId");
        stack.client(RdsClient.builder()).modifyDBCluster(request -> request.dbClusterIdentifier(clusterId)
                .cloudwatchLogsExportConfiguration(logs -> logs.enableLogTypes("upgrade")));

        stack.update(template("", false), "UPDATE_COMPLETE");
        DBCluster left = describe(clusterId);
        assertEquals(1, left.backupRetentionPeriod());
        assertTrue(left.copyTagsToSnapshot());
        assertEquals(List.of("upgrade"), left.enabledCloudwatchLogsExports());
        assertEquals(31, left.performanceInsightsRetentionPeriod());

        stack.update(template(", \"EnableCloudwatchLogsExports\": []", false), "UPDATE_COMPLETE");
        assertTrue(describe(clusterId).enabledCloudwatchLogsExports().isEmpty());
    }

    @Test
    void aRetentionPeriodThatNoTemplateDeclaredGoesToTheDefaultInAnUpdate() {
        String clusterId = output(stack.create(template("", false)), "ClusterId");
        stack.client(RdsClient.builder()).modifyDBCluster(request -> request.dbClusterIdentifier(clusterId)
                .backupRetentionPeriod(5));

        stack.update(template(", \"CopyTagsToSnapshot\": true", false), "UPDATE_COMPLETE");

        assertTrue(describe(clusterId).copyTagsToSnapshot());
        assertEquals(1, describe(clusterId).backupRetentionPeriod());
    }

    @Test
    void anUpdateChangesIamSignInOnlyWhenItsTemplateDeclaresIt() {
        String iam = ", \"EnableIAMDatabaseAuthentication\": ";
        String clusterId = output(stack.create(template(iam + true, false)), "ClusterId");

        stack.update(template(", \"CopyTagsToSnapshot\": true", false), "UPDATE_COMPLETE");
        assertTrue(describe(clusterId).copyTagsToSnapshot());
        assertTrue(describe(clusterId).iamDatabaseAuthenticationEnabled());

        stack.update(template(iam + false, false), "UPDATE_COMPLETE");
        assertFalse(describe(clusterId).iamDatabaseAuthenticationEnabled());

        // Turned on outside the stack, it stays, too.
        stack.client(RdsClient.builder()).modifyDBCluster(request -> request.dbClusterIdentifier(clusterId)
                .enableIAMDatabaseAuthentication(true));
        stack.update(template(", \"CopyTagsToSnapshot\": false", false), "UPDATE_COMPLETE");
        assertFalse(describe(clusterId).copyTagsToSnapshot());
        assertTrue(describe(clusterId).iamDatabaseAuthenticationEnabled());
    }

    @Test
    void aSettingChangedOutsideTheStackStaysUntilTheTemplateChangesIt() {
        String declared = """
                , "EnableIAMDatabaseAuthentication": false, "PreferredBackupWindow": "03:00-04:00",
                  "PreferredMaintenanceWindow": "mon:05:00-mon:06:00", "CopyTagsToSnapshot": true,
                  "ServerlessV2ScalingConfiguration": {"MinCapacity": 1, "MaxCapacity": 2},
                  "EnableCloudwatchLogsExports": ["postgresql"], "BackupRetentionPeriod": """;
        String clusterId = output(stack.create(template(declared + 3, false)), "ClusterId");
        stack.client(RdsClient.builder()).modifyDBCluster(request -> request.dbClusterIdentifier(clusterId)
                .enableIAMDatabaseAuthentication(true).masterUserPassword("outside-Pw-1").copyTagsToSnapshot(false)
                .preferredBackupWindow("07:00-08:00").preferredMaintenanceWindow("tue:09:00-tue:10:00")
                .cloudwatchLogsExportConfiguration(logs -> logs.enableLogTypes("upgrade"))
                .serverlessV2ScalingConfiguration(scaling -> scaling.minCapacity(2.0).maxCapacity(4.0)));

        stack.update(template(declared + 5, true), "UPDATE_ROLLBACK_COMPLETE");
        assertChangedOutside(clusterId, 3);
        stack.update(template(declared + 5, false), "UPDATE_COMPLETE");
        assertChangedOutside(clusterId, 5);

        stack.update(template((declared + 5).replace("03:00-04:00", "01:00-02:00")
                .replace("\"MaxCapacity\": 2", "\"MaxCapacity\": 3"), false), "UPDATE_COMPLETE");
        DBCluster changed = describe(clusterId);
        assertEquals("01:00-02:00", changed.preferredBackupWindow());
        assertEquals("tue:09:00-tue:10:00", changed.preferredMaintenanceWindow());
        assertEquals(1.0, changed.serverlessV2ScalingConfiguration().minCapacity());
        assertEquals(3.0, changed.serverlessV2ScalingConfiguration().maxCapacity());
        assertTrue(changed.iamDatabaseAuthenticationEnabled());
    }

    /** What was changed outside the stack is there, but for the copying of tags, which every update sends. */
    private void assertChangedOutside(String clusterId, int retention) {
        DBCluster cluster = describe(clusterId);
        assertEquals(retention, cluster.backupRetentionPeriod());
        assertTrue(cluster.copyTagsToSnapshot());
        assertTrue(cluster.iamDatabaseAuthenticationEnabled());
        assertEquals("07:00-08:00", cluster.preferredBackupWindow());
        assertEquals("tue:09:00-tue:10:00", cluster.preferredMaintenanceWindow());
        assertEquals(2.0, cluster.serverlessV2ScalingConfiguration().minCapacity());
        assertEquals(4.0, cluster.serverlessV2ScalingConfiguration().maxCapacity());
        assertEquals(Set.of("postgresql", "upgrade"), Set.copyOf(cluster.enabledCloudwatchLogsExports()));
        assertEquals("outside-Pw-1", rdsService.getDbCluster(clusterId).getMasterPassword());
    }

    /** An update of the tags sends no setting, so its rollback has none to put back. */
    @Test
    void aRollbackOfAnUpdateOfTheTagsLeavesWhatWasSetOutsideTheStackSince() {
        String tagged = """
                , "DeletionProtection": false, "BackupRetentionPeriod": 3, "Tags": [{"Key": "team", "Value": "%s"}]""";
        String clusterId = output(stack.create(template(tagged.formatted("blue"), false)), "ClusterId");
        stack.updateWithoutRollback(template(tagged.formatted("green"), true), "UPDATE_FAILED");
        RdsClient rds = stack.client(RdsClient.builder());
        rds.modifyDBCluster(request -> request.dbClusterIdentifier(clusterId).deletionProtection(true)
                .backupRetentionPeriod(9));

        stack.rollBack();

        DBCluster cluster = describe(clusterId);
        rds.modifyDBCluster(request -> request.dbClusterIdentifier(clusterId).deletionProtection(false));
        assertEquals("blue", cluster.tagList().stream().filter(tag -> tag.key().equals("team")).findFirst()
                .orElseThrow().value());
        assertTrue(cluster.deletionProtection());
        assertEquals(9, cluster.backupRetentionPeriod());
    }

    @Test
    void aFailedUpdatePutsBackTheSettingsThePreviousTemplateDeclared() {
        String clusterId = output(stack.create(template(settings(7, true, "[\"postgresql\"]", 31), false)),
                "ClusterId");

        // The cluster takes the new settings, then a later resource fails, so the stack rolls back.
        stack.update(template(settings(14, false, "[\"upgrade\"]", 62), true), "UPDATE_ROLLBACK_COMPLETE");

        DBCluster restored = describe(clusterId);
        assertEquals(7, restored.backupRetentionPeriod());
        assertTrue(restored.copyTagsToSnapshot());
        assertEquals(List.of("postgresql"), restored.enabledCloudwatchLogsExports());
        assertEquals(31, restored.performanceInsightsRetentionPeriod());
    }

    @Test
    void aFailedUpdatePutsBackTheRetentionPeriodAndLogTypesAlsoWhenThePreviousTemplateLeftThemOut() {
        String clusterId = output(stack.create(template("", false)), "ClusterId");
        assertEquals(1, describe(clusterId).backupRetentionPeriod());

        String failing = template(settings(14, true, "[\"postgresql\"]", 62)
                + ", \"EnableIAMDatabaseAuthentication\": true, \"PreferredBackupWindow\": \"07:00-08:00\"", true);
        stack.update(failing, "UPDATE_ROLLBACK_COMPLETE");

        DBCluster restored = describe(clusterId);
        assertEquals(1, restored.backupRetentionPeriod());
        assertTrue(restored.enabledCloudwatchLogsExports().isEmpty());
        // CloudFormation sends nothing for these, so they stay as the failed update set them.
        assertTrue(restored.copyTagsToSnapshot());
        assertEquals(62, restored.performanceInsightsRetentionPeriod());
        assertTrue(restored.iamDatabaseAuthenticationEnabled());
        assertEquals("07:00-08:00", restored.preferredBackupWindow());

        // Every request for a template that leaves the period out has the default, whatever was set outside the stack.
        stack.client(RdsClient.builder()).modifyDBCluster(request -> request.dbClusterIdentifier(clusterId)
                .backupRetentionPeriod(5));
        stack.update(failing, "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(1, describe(clusterId).backupRetentionPeriod());
    }

    @Test
    void aFailedUpdatePutsBackWhatTheClusterHadWhenAValueOfThePreviousTemplateIsGone() {
        try (SsmClient ssm = stack.client(SsmClient.builder())) {
            String name = "/" + stack.name() + "/";
            Map.of("retention", "7", "window", "03:00-04:00", "signin", "true").forEach((key, value) ->
                    ssm.putParameter(request -> request.name(name + key).value(value).type(ParameterType.STRING)));
            String before = settings(7, true, "[\"postgresql\"]", 31).replace("\"BackupRetentionPeriod\": 7",
                    "\"BackupRetentionPeriod\": \"{{resolve:ssm:" + name + "retention}}\"")
                    + ", \"PreferredBackupWindow\": \"{{resolve:ssm:" + name + "window}}\""
                    + ", \"EnableIAMDatabaseAuthentication\": \"{{resolve:ssm:" + name + "signin}}\"";
            String clusterId = output(stack.create(template(before, false)), "ClusterId");
            ssm.deleteParameters(request -> request.names(name + "retention", name + "window", name + "signin"));
            forgetParameterValues();
            String after = settings(14, false, "[\"upgrade\"]", 62)
                    + ", \"PreferredBackupWindow\": \"07:00-08:00\", \"EnableIAMDatabaseAuthentication\": false";

            stack.update(template(after, true), "UPDATE_ROLLBACK_COMPLETE");

            // The later resource failed the update, not the cluster.
            assertThat(failedResourceReason(stack.name()), containsString(FAILING_RESOURCE_REASON));
            DBCluster restored = describe(clusterId);
            assertEquals(7, restored.backupRetentionPeriod());
            assertTrue(restored.copyTagsToSnapshot());
            assertEquals(List.of("postgresql"), restored.enabledCloudwatchLogsExports());
            assertEquals(31, restored.performanceInsightsRetentionPeriod());
            assertEquals("03:00-04:00", restored.preferredBackupWindow());
            assertTrue(restored.iamDatabaseAuthenticationEnabled());

            stack.update(template(after, false), "UPDATE_COMPLETE");
            assertEquals(14, describe(clusterId).backupRetentionPeriod());
        }
    }

    /** Turning Performance Insights off ends its retention period, which the advanced mode it goes back to needs. */
    @Test
    void aFailedUpdatePutsBackTheInsightsPeriodItEndedWhenAnotherValueOfThePreviousTemplateIsGone() {
        try (SsmClient ssm = stack.client(SsmClient.builder())) {
            String name = "/" + stack.name() + "/retention";
            ssm.putParameter(request -> request.name(name).value("7").type(ParameterType.STRING));
            String clusterId = output(stack.create(template("""
                    , "BackupRetentionPeriod": "{{resolve:ssm:%s}}", "PerformanceInsightsEnabled": true,
                      "PerformanceInsightsRetentionPeriod": 465, "DatabaseInsightsMode": "advanced"
                    """.formatted(name), false)), "ClusterId");
            ssm.deleteParameter(request -> request.name(name));
            forgetParameterValues();

            stack.update(template("""
                    , "BackupRetentionPeriod": 9, "PerformanceInsightsEnabled": false,
                      "DatabaseInsightsMode": "standard"
                    """, true), "UPDATE_ROLLBACK_COMPLETE");

            assertThat(failedResourceReason(stack.name()), containsString(FAILING_RESOURCE_REASON));
            DBCluster restored = describe(clusterId);
            assertEquals(7, restored.backupRetentionPeriod());
            assertTrue(restored.performanceInsightsEnabled());
            assertEquals(465, restored.performanceInsightsRetentionPeriod());
            assertEquals("advanced", restored.databaseInsightsModeAsString());
        }
    }

    @Test
    void anUpdateEndsTheManagedPasswordWhenWhatTurnedItOnIsGone() {
        try (SsmClient ssm = stack.client(SsmClient.builder())) {
            String name = "/" + stack.name() + "/managed";
            ssm.putParameter(request -> request.name(name).value("true").type(ParameterType.STRING));
            String managed = template("", false).replace("\"MasterUserPassword\": \"password123\"",
                    "\"ManageMasterUserPassword\": \"{{resolve:ssm:" + name + "}}\"");
            String clusterId = output(stack.create(managed), "ClusterId");
            assertNotNull(describe(clusterId).masterUserSecret());
            ssm.deleteParameter(request -> request.name(name));
            forgetParameterValues();

            stack.update(template("", true), "UPDATE_ROLLBACK_COMPLETE");
            assertThat(failedResourceReason(stack.name()), containsString(FAILING_RESOURCE_REASON));
            assertNotNull(describe(clusterId).masterUserSecret());

            stack.update(template("", false), "UPDATE_COMPLETE");
            assertNull(describe(clusterId).masterUserSecret());
            assertEquals("password123", rdsService.getDbCluster(clusterId).getMasterPassword());
        }
    }

    /** As on a stack stored before the values were kept, where what the cluster has stands in for one that is gone. */
    private void forgetParameterValues() {
        cloudFormationService.describeStacks(stack.name(), "us-east-1").getFirst().replaceSsmReferenceValues(Map.of());
    }

    @Test
    void anUpdateWithARetentionPeriodTheApiRefusesRollsBackAndChangesNothing() {
        String clusterId = output(stack.create(template(settings(7, true, "[\"postgresql\"]", 31), false)),
                "ClusterId");

        stack.update(template(settings(36, false, "[\"upgrade\"]", 62), false), "UPDATE_ROLLBACK_COMPLETE");

        DBCluster unchanged = describe(clusterId);
        assertEquals(7, unchanged.backupRetentionPeriod());
        assertTrue(unchanged.copyTagsToSnapshot());
        assertEquals(List.of("postgresql"), unchanged.enabledCloudwatchLogsExports());
        assertEquals(31, unchanged.performanceInsightsRetentionPeriod());
    }

    private static String settings(int retention, boolean copyTags, String exports, int insightsRetention) {
        return """
                , "BackupRetentionPeriod": %d, "CopyTagsToSnapshot": %b, "EnableCloudwatchLogsExports": %s,
                  "PerformanceInsightsEnabled": true, "PerformanceInsightsRetentionPeriod": %d,
                  "DatabaseInsightsMode": "standard"
                """.formatted(retention, copyTags, exports, insightsRetention);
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
