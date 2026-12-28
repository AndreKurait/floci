package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.ResourceStatus;
import software.amazon.awssdk.services.cloudformation.model.StackResourceDetail;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.MetricAlarm;
import software.amazon.awssdk.services.cloudwatch.model.Tag;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.CfnTemplates.tags;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end check that CloudFormation provisions an AWS::CloudWatch::Alarm for real (into
 * CloudWatchMetricsService) rather than stubbing it. Alarms are metadata (no container), so the
 * test is Docker-free. CloudWatch is the Query API (form-encoded request, XML response).
 */
@QuarkusTest
class CloudFormationCloudWatchAlarmIntegrationTest {

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/cloudformation/aws4_request";
    private static final String CW_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/monitoring/aws4_request";
    static final String ROLLBACK_TEMPLATE = """
            {"Resources": {
              "Queue": {"Type": "AWS::SQS::Queue"},
              "Alarm": {
                "Type": "AWS::CloudWatch::Alarm",
                "Properties": {
                  "AlarmName": "%s", "Namespace": "AWS/EC2", "MetricName": "CPUUtilization",
                  "Statistic": "Average", "Period": 300, "EvaluationPeriods": 2,
                  "ComparisonOperator": "GreaterThanThreshold", "Threshold": %d%s
                }
              }%s
            }}
            """;

    private final String stackName = "cfn-cw-alarm-stack-" + Long.toString(System.nanoTime(), 36);

    private final List<String> stacks = new ArrayList<>();

    @AfterEach
    void deleteStacks() {
        for (String stack : stacks) {
            CfnStackWaits.awaitTerminal(stack, CFN_AUTH);
            CfnStackWaits.deleteStack(stack, CFN_AUTH);
        }
    }

    @Test
    void createStackProvisionsAlarmVisibleToCloudWatch() {
        String alarmName = stackName + "-alarm";

        String template = """
                {
                  "Resources": {
                    "Alarm": {
                      "Type": "AWS::CloudWatch::Alarm",
                      "Properties": {
                        "AlarmName": "%s",
                        "Namespace": "AWS/EC2",
                        "MetricName": "CPUUtilization",
                        "Statistic": "Average",
                        "Period": 300,
                        "EvaluationPeriods": 2,
                        "Threshold": 80,
                        "ComparisonOperator": "GreaterThanThreshold"
                      }
                    }
                  },
                  "Outputs": {
                    "AlarmArn": {"Value": {"Fn::GetAtt": ["Alarm", "Arn"]}}
                  }
                }
                """.formatted(alarmName);

        createStack(stackName, template);

        // Stack completes and Fn::GetAtt(Alarm, Arn) resolves to the real alarm ARN.
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE", CFN_AUTH);
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackStatus>CREATE_COMPLETE</StackStatus>"))
            .body(containsString(":alarm:" + alarmName));

        // The alarm really exists in CloudWatch.
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CW_AUTH)
            .formParam("Action", "DescribeAlarms")
            .formParam("AlarmNames.member.1", alarmName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString(alarmName))
            .body(containsString("CPUUtilization"));
    }

    /**
     * AWS accepts both documented values of {@code EvaluateLowSampleCountPercentile} on a percentile
     * alarm, so a template carrying either must reach CREATE_COMPLETE with the value kept.
     */
    @ParameterizedTest
    @ValueSource(strings = {"evaluate", "ignore"})
    void percentileAlarmAcceptsEitherLowSampleCountPolicy(String policy) {
        String suffix = Long.toString(System.nanoTime(), 36);
        String alarmName = "cfn-p90-" + policy + "-" + suffix;
        String stackName = "cfn-cw-p90-" + policy + "-" + suffix;

        createStack(stackName, percentileAlarmTemplate(alarmName, policy));

        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE", CFN_AUTH);
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CW_AUTH)
            .formParam("Action", "DescribeAlarms")
            .formParam("AlarmNames.member.1", alarmName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<ExtendedStatistic>p90</ExtendedStatistic>"))
            .body(containsString("<EvaluateLowSampleCountPercentile>" + policy
                    + "</EvaluateLowSampleCountPercentile>"));
    }

    /** A value outside AWS's two is still refused, so the stack rolls back on the alarm. */
    @Test
    void percentileAlarmWithAnUnknownLowSampleCountPolicyRollsBack() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-cw-p90-bogus-" + suffix;

        createStack(stackName, percentileAlarmTemplate("cfn-p90-bogus-" + suffix, "sometimes"));

        CfnStackWaits.awaitStatus(stackName, "ROLLBACK_COMPLETE", CFN_AUTH);
        String reason = CfnStackWaits.failedResourceReason(stackName, CFN_AUTH);
        assertTrue(reason != null && reason.contains("EvaluateLowSampleCountPercentile"), reason);
    }

    /**
     * The SQS dead-letter backlog alarm shape CDK emits: a FILL expression over two hidden queue
     * metrics. AWS accepts FILL, so the stack must complete with the expression stored.
     */
    @Test
    void metricMathAlarmWithFillReachesCreateComplete() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String alarmName = "cfn-fill-" + suffix;
        String stackName = "cfn-cw-fill-" + suffix;

        createStack(stackName, """
                {
                  "Resources": {
                    "Alarm": {
                      "Type": "AWS::CloudWatch::Alarm",
                      "Properties": {
                        "AlarmName": "%s",
                        "ComparisonOperator": "GreaterThanThreshold",
                        "EvaluationPeriods": 1,
                        "Threshold": 0,
                        "TreatMissingData": "notBreaching",
                        "Metrics": [
                          {"Id": "expr_1", "Expression": "FILL(visible, 0) + FILL(notVisible, 0)",
                           "Label": "Dead letters"},
                          {"Id": "visible", "ReturnData": false, "MetricStat": {
                            "Metric": {"Namespace": "AWS/SQS", "MetricName": "ApproximateNumberOfMessagesVisible",
                              "Dimensions": [{"Name": "QueueName", "Value": "dead-letters"}]},
                            "Period": 300, "Stat": "Maximum"}},
                          {"Id": "notVisible", "ReturnData": false, "MetricStat": {
                            "Metric": {"Namespace": "AWS/SQS",
                              "MetricName": "ApproximateNumberOfMessagesNotVisible",
                              "Dimensions": [{"Name": "QueueName", "Value": "dead-letters"}]},
                            "Period": 300, "Stat": "Maximum"}}
                        ]
                      }
                    }
                  }
                }
                """.formatted(alarmName));

        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE", CFN_AUTH);
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CW_AUTH)
            .formParam("Action", "DescribeAlarms")
            .formParam("AlarmNames.member.1", alarmName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<Expression>FILL(visible, 0) + FILL(notVisible, 0)</Expression>"));
    }

    private static String percentileAlarmTemplate(String alarmName, String policy) {
        return """
                {
                  "Resources": {
                    "Alarm": {
                      "Type": "AWS::CloudWatch::Alarm",
                      "Properties": {
                        "AlarmName": "%s",
                        "Namespace": "Example/Latency",
                        "MetricName": "Time",
                        "ExtendedStatistic": "p90",
                        "EvaluateLowSampleCountPercentile": "%s",
                        "Period": 300,
                        "EvaluationPeriods": 3,
                        "Threshold": 500000,
                        "ComparisonOperator": "GreaterThanThreshold",
                        "TreatMissingData": "notBreaching",
                        "Unit": "Microseconds"
                      }
                    }
                  }
                }
                """.formatted(alarmName, policy);
    }

    private void createStack(String stackName, String template) {
        stacks.add(stackName);
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    void failedUpdateRestoresAlarmThresholdAndClearsAddedDescription() {
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             CloudWatchClient cloudWatch = AwsTestClients.create(CloudWatchClient.builder(), "test", Region.US_EAST_1)) {
            String original = ROLLBACK_TEMPLATE.formatted(stackName, 10, "", "");
            stacks.add(stackName);
            CfnStackWaits.createStack(cfn, stackName, original, "CREATE_COMPLETE");
            String update = ROLLBACK_TEMPLATE.formatted(stackName, 20, ", \"AlarmDescription\": \"changed\"",
                    CfnStackWaits.failingResourceAfter("Alarm"));
            CfnStackWaits.updateStack(cfn, stackName, update, "UPDATE_ROLLBACK_COMPLETE");

            StackResourceDetail alarmResource = cfn.describeStackResource(request -> request
                    .stackName(stackName).logicalResourceId("Alarm")).stackResourceDetail();
            assertEquals(ResourceStatus.UPDATE_COMPLETE, alarmResource.resourceStatus(), alarmResource.resourceStatusReason());
            MetricAlarm alarm = cloudWatch.describeAlarms(request -> request.alarmNames(stackName)).metricAlarms().getFirst();
            assertEquals(10.0, alarm.threshold());
            assertNull(alarm.alarmDescription());
        }
    }

    @Test
    void rejectedAlarmUpdateDoesNotRewriteAlarmDuringRollback() {
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             CloudWatchClient cloudWatch = AwsTestClients.create(CloudWatchClient.builder(), "test", Region.US_EAST_1)) {
            String original = ROLLBACK_TEMPLATE.formatted(stackName, 10, "", "");
            stacks.add(stackName);
            CfnStackWaits.createStack(cfn, stackName, original, "CREATE_COMPLETE");
            String update = ROLLBACK_TEMPLATE.formatted(stackName, 20, ", \"EvaluationInterval\": 10", "");
            CfnStackWaits.updateStack(cfn, stackName, update, "UPDATE_ROLLBACK_COMPLETE");

            MetricAlarm alarm = cloudWatch.describeAlarms(request -> request.alarmNames(stackName)).metricAlarms().getFirst();
            assertEquals(10.0, alarm.threshold());
            assertEquals(1, cloudWatch.describeAlarmHistory(request -> request.alarmName(stackName)
                    .historyItemType("ConfigurationUpdate")).alarmHistoryItems().size(),
                    "Only the alarm creation should appear in configuration history");
        }
    }

    @Test
    void aRenamedAlarmLeavesOnlyItsNewNameOnceTheUpdateCommits() {
        String first = stackName + "-first";
        String renamed = stackName + "-renamed";
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             CloudWatchClient cloudWatch = AwsTestClients.create(CloudWatchClient.builder(), "test", Region.US_EAST_1)) {
            stacks.add(stackName);
            CfnStackWaits.createStack(cfn, stackName, ROLLBACK_TEMPLATE.formatted(first, 10, "", ""),
                    "CREATE_COMPLETE");

            CfnStackWaits.updateStack(cfn, stackName, ROLLBACK_TEMPLATE.formatted(renamed, 10, "", ""),
                    "UPDATE_COMPLETE");

            // Catches: the old alarm staying behind after the rename, still evaluating its metric and still
            // running its actions although the stack no longer holds it.
            assertEquals(List.of(), alarmNames(cloudWatch, first));
            assertEquals(List.of(renamed), alarmNames(cloudWatch, renamed));
        }
    }

    @Test
    void aRolledBackRenameDeletesTheNewAlarmAndKeepsTheOldOneAsItWas() {
        String first = stackName + "-first";
        String renamed = stackName + "-renamed";
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             CloudWatchClient cloudWatch = AwsTestClients.create(CloudWatchClient.builder(), "test", Region.US_EAST_1)) {
            stacks.add(stackName);
            CfnStackWaits.createStack(cfn, stackName, ROLLBACK_TEMPLATE.formatted(first, 10, "", ""),
                    "CREATE_COMPLETE");

            CfnStackWaits.updateStack(cfn, stackName, ROLLBACK_TEMPLATE.formatted(renamed, 20, "",
                    CfnStackWaits.failingResourceAfter("Alarm")), "UPDATE_ROLLBACK_COMPLETE");

            // Catches: the alarm the failed update made staying behind, or the old alarm being rewritten with
            // the failed update's threshold.
            assertEquals(List.of(), alarmNames(cloudWatch, renamed));
            assertEquals(10.0, cloudWatch.describeAlarms(request -> request.alarmNames(first))
                    .metricAlarms().getFirst().threshold());
            assertEquals(first, cfn.describeStackResource(request -> request
                    .stackName(stackName).logicalResourceId("Alarm")).stackResourceDetail().physicalResourceId());
        }
    }

    @Test
    void aRenamedAlarmUnderRetainKeepsItsOldName() {
        String first = stackName + "-first";
        String renamed = stackName + "-renamed";
        String retaining = ROLLBACK_TEMPLATE.replace("\"Type\": \"AWS::CloudWatch::Alarm\",",
                "\"Type\": \"AWS::CloudWatch::Alarm\", \"UpdateReplacePolicy\": \"Retain\",");
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             CloudWatchClient cloudWatch = AwsTestClients.create(CloudWatchClient.builder(), "test", Region.US_EAST_1)) {
            stacks.add(stackName);
            CfnStackWaits.createStack(cfn, stackName, retaining.formatted(first, 10, "", ""), "CREATE_COMPLETE");

            CfnStackWaits.updateStack(cfn, stackName, retaining.formatted(renamed, 10, "", ""), "UPDATE_COMPLETE");

            // Catches: a cleanup that deletes the old alarm although UpdateReplacePolicy asks to retain what a
            // replacement displaces.
            assertEquals(List.of(first), alarmNames(cloudWatch, first));
            cloudWatch.deleteAlarms(request -> request.alarmNames(first));
        }
    }

    @Test
    void aRenameOntoAnAlarmThatExistsIsRefusedAndTheRollbackLeavesBothAlarms() {
        String first = stackName + "-first";
        String taken = stackName + "-taken";
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             CloudWatchClient cloudWatch = AwsTestClients.create(CloudWatchClient.builder(), "test", Region.US_EAST_1)) {
            putAlarm(cloudWatch, taken, 50.0);
            try {
                stacks.add(stackName);
                CfnStackWaits.createStack(cfn, stackName, ROLLBACK_TEMPLATE.formatted(first, 10, "", ""),
                        "CREATE_COMPLETE");

                CfnStackWaits.updateStack(cfn, stackName, ROLLBACK_TEMPLATE.formatted(taken, 20, "", ""),
                        "UPDATE_ROLLBACK_COMPLETE");

                // Catches: a rename that overwrites an alarm somebody else made and a rollback that then deletes
                // it as the stack's own.
                String reason = CfnStackWaits.failedResourceReason(stackName, CFN_AUTH);
                assertTrue(reason != null && reason.contains("already exists"), reason);
                assertEquals(50.0, cloudWatch.describeAlarms(request -> request.alarmNames(taken))
                        .metricAlarms().getFirst().threshold());
                assertEquals(10.0, cloudWatch.describeAlarms(request -> request.alarmNames(first))
                        .metricAlarms().getFirst().threshold());
                assertEquals(first, cfn.describeStackResource(request -> request
                        .stackName(stackName).logicalResourceId("Alarm")).stackResourceDetail().physicalResourceId());
            } finally {
                cloudWatch.deleteAlarms(request -> request.alarmNames(taken));
            }
        }
    }

    @Test
    void aCreateNamingAnAlarmThatExistsIsRefusedAndTheAlarmSurvivesTheRollback() {
        String taken = stackName + "-taken";
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             CloudWatchClient cloudWatch = AwsTestClients.create(CloudWatchClient.builder(), "test", Region.US_EAST_1)) {
            putAlarm(cloudWatch, taken, 50.0);
            try {
                stacks.add(stackName);
                CfnStackWaits.createStackUnvalidated(cfn, stackName, ROLLBACK_TEMPLATE.formatted(taken, 20, "", ""),
                        "ROLLBACK_COMPLETE");

                // Catches: a stack create that takes over an alarm that existed before it and removes it when the
                // stack rolls back or is deleted.
                String reason = CfnStackWaits.failedResourceReason(stackName, CFN_AUTH);
                assertTrue(reason != null && reason.contains("already exists"), reason);
                assertEquals(50.0, cloudWatch.describeAlarms(request -> request.alarmNames(taken))
                        .metricAlarms().getFirst().threshold());
            } finally {
                cloudWatch.deleteAlarms(request -> request.alarmNames(taken));
            }
        }
    }

    private static void putAlarm(CloudWatchClient cloudWatch, String name, double threshold) {
        cloudWatch.putMetricAlarm(request -> request.alarmName(name).namespace("AWS/EC2")
                .metricName("CPUUtilization").statistic("Average").period(300).evaluationPeriods(2)
                .comparisonOperator("GreaterThanThreshold").threshold(threshold));
    }

    private static List<String> alarmNames(CloudWatchClient cloudWatch, String name) {
        return cloudWatch.describeAlarms(request -> request.alarmNames(name)).metricAlarms().stream()
                .map(MetricAlarm::alarmName).toList();
    }

    private static final String SETTINGS_TEMPLATE = """
            {"Resources": {
              "Alarm": {
                "Type": "AWS::CloudWatch::Alarm",
                "Properties": {
                  "AlarmName": "%s", "Namespace": "AWS/EC2", "MetricName": "CPUUtilization",
                  "Statistic": "Average", "Period": 300, "EvaluationPeriods": 2,
                  "ComparisonOperator": "GreaterThanThreshold", "Threshold": 80%s
                }
              }
            }}
            """;

    @Test
    void tagsAndEvaluationSettingsFollowTheTemplateThroughUpdates() {
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             CloudWatchClient cloudWatch = AwsTestClients.create(CloudWatchClient.builder(), "test", Region.US_EAST_1)) {
            stacks.add(stackName);
            String settings = """
                    , "WarmUpConfiguration": {"WarmUpPeriodDurationInMinutes": 30,
                        "OnlyStartEvaluatingAfterWarmUpPeriodEnds": true},
                      "ActionConfiguration": {"AlarmTagsPropagation": {"Enabled": true, "IncludedTagKeys": ["team"]}},
                      "EvaluationWindow": {"WallClockWindow": {"Timezone": "UTC"}},
                      "Tags": [{"Key": "team", "Value": "a"}, {"Key": "env", "Value": "dev"}]""";
            CfnStackWaits.createStack(cfn, stackName, SETTINGS_TEMPLATE.formatted(stackName, settings),
                    "CREATE_COMPLETE");

            MetricAlarm created = cloudWatch.describeAlarms(request -> request.alarmNames(stackName))
                    .metricAlarms().getFirst();
            assertEquals(30, created.warmUpConfiguration().warmUpPeriodDurationInMinutes());
            assertTrue(created.warmUpConfiguration().onlyStartEvaluatingAfterWarmUpPeriodEnds());
            assertEquals(List.of("team"), created.actionConfiguration().alarmTagsPropagation().includedTagKeys());
            assertEquals("UTC", created.evaluationWindow().wallClockWindow().timezone());
            assertEquals(Map.of("team", "a", "env", "dev"), tagsOf(cloudWatch, created.alarmArn()));

            String changed = settings.replace("\"env\", \"Value\": \"dev\"", "\"env\", \"Value\": \"prod\"")
                    .replace("\"WarmUpPeriodDurationInMinutes\": 30", "\"WarmUpPeriodDurationInMinutes\": 45");
            CfnStackWaits.updateStack(cfn, stackName, SETTINGS_TEMPLATE.formatted(stackName, changed),
                    "UPDATE_COMPLETE");
            MetricAlarm updated = cloudWatch.describeAlarms(request -> request.alarmNames(stackName))
                    .metricAlarms().getFirst();
            assertEquals(45, updated.warmUpConfiguration().warmUpPeriodDurationInMinutes());
            assertEquals(Map.of("team", "a", "env", "prod"), tagsOf(cloudWatch, updated.alarmArn()));

            CfnStackWaits.updateStack(cfn, stackName, SETTINGS_TEMPLATE.formatted(stackName, ""),
                    "UPDATE_COMPLETE");
            MetricAlarm cleared = cloudWatch.describeAlarms(request -> request.alarmNames(stackName))
                    .metricAlarms().getFirst();
            assertNull(cleared.warmUpConfiguration());
            assertNull(cleared.actionConfiguration());
            assertNull(cleared.evaluationWindow());
            assertTrue(tagsOf(cloudWatch, cleared.alarmArn()).isEmpty());
        }
    }

    private static Map<String, String> tagsOf(CloudWatchClient cloudWatch, String alarmArn) {
        Map<String, String> tags = new HashMap<>();
        for (Tag tag : cloudWatch.listTagsForResource(request -> request.resourceARN(alarmArn)).tags()) {
            tags.put(tag.key(), tag.value());
        }
        tags.keySet().removeIf(key -> key.startsWith("aws:"));
        return tags;
    }

    @Test
    void tagsFollowTheTemplateAndKeepTheOnesAddedOutsideTheStack() {
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             CloudWatchClient cloudWatch = AwsTestClients.create(CloudWatchClient.builder(), "test", Region.US_EAST_1)) {
            stacks.add(stackName);
            CfnStackWaits.createStack(cfn, stackName, tagged("team", "core", "stage", "dev"), "CREATE_COMPLETE");
            assertEquals(Map.of("team", "core", "stage", "dev"), alarmTags(cloudWatch));
            cloudWatch.tagResource(request -> request.resourceARN(alarmArn(cloudWatch))
                    .tags(tag -> tag.key("owner").value("ops")));

            CfnStackWaits.updateStack(cfn, stackName, tagged("team", "data", "tier", "1"), "UPDATE_COMPLETE");
            assertEquals(Map.of("team", "data", "tier", "1", "owner", "ops"), alarmTags(cloudWatch));

            CfnStackWaits.updateStack(cfn, stackName, ROLLBACK_TEMPLATE.formatted(stackName, 10, "", ""),
                    "UPDATE_COMPLETE");
            assertEquals(Map.of("owner", "ops"), alarmTags(cloudWatch));
        }
    }

    @Test
    void failedUpdateRestoresTheTags() {
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             CloudWatchClient cloudWatch = AwsTestClients.create(CloudWatchClient.builder(), "test", Region.US_EAST_1)) {
            stacks.add(stackName);
            CfnStackWaits.createStack(cfn, stackName, tagged("team", "core", "stage", "dev"), "CREATE_COMPLETE");
            String update = ROLLBACK_TEMPLATE.formatted(stackName, 10, ", " + tags("team", "data", "added", "yes"),
                    CfnStackWaits.failingResourceAfter("Alarm"));

            CfnStackWaits.updateStack(cfn, stackName, update, "UPDATE_ROLLBACK_COMPLETE");

            assertEquals(Map.of("team", "core", "stage", "dev"), alarmTags(cloudWatch));
        }
    }

    private String tagged(String key, String value, String otherKey, String otherValue) {
        return ROLLBACK_TEMPLATE.formatted(stackName, 10, ", " + tags(key, value, otherKey, otherValue), "");
    }

    private String alarmArn(CloudWatchClient cloudWatch) {
        return cloudWatch.describeAlarms(request -> request.alarmNames(stackName)).metricAlarms().getFirst().alarmArn();
    }

    private Map<String, String> alarmTags(CloudWatchClient cloudWatch) {
        return tagsOf(cloudWatch, alarmArn(cloudWatch));
    }
}
