package io.floci.aws.services.cloudformation;

import io.floci.aws.services.cloudtrail.CloudTrailEntry;
import io.floci.aws.services.cloudtrail.CloudTrailService;
import io.floci.aws.services.cloudtrail.model.AggregationConfiguration;
import io.floci.aws.services.cloudtrail.model.InsightSelector;
import io.floci.aws.services.cloudtrail.model.Trail;
import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.StackTags;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a stack does with the {@code S3KeyPrefix}, the tags, the key and the log delivery of an
 * {@code AWS::CloudTrail::Trail}, and what it leaves of a trail when its update fails.
 */
@QuarkusTest
class CloudFormationCloudTrailTrailIntegrationTest {

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/cloudformation/aws4_request";
    private static final String REGION = "us-east-1";

    @Inject
    CloudTrailService trails;

    @Test
    void updateStackThatDropsTheS3KeyPrefixClearsItAndAReAddSetsItAgain() {
        String name = "cfn-trail-prefix-drop-" + Long.toString(System.nanoTime(), 36);
        deploy("CreateStack", name, trailTemplate(name, "bucket-a", ", \"S3KeyPrefix\": \"orig/\""),
                "CREATE_COMPLETE");
        assertEquals("orig/", trails.getTrail(REGION, name).s3KeyPrefix());

        deploy("UpdateStack", name, trailTemplate(name, "bucket-a", ""), "UPDATE_COMPLETE");
        assertNull(trails.getTrail(REGION, name).s3KeyPrefix());

        deploy("UpdateStack", name, trailTemplate(name, "bucket-a", ", \"S3KeyPrefix\": \"back/\""),
                "UPDATE_COMPLETE");
        assertEquals("back/", trails.getTrail(REGION, name).s3KeyPrefix());
        CfnStackWaits.deleteStack(name, CFN_AUTH);
    }

    @Test
    void updateStackWhoseS3KeyPrefixBecomesNoValueClearsIt() {
        String name = "cfn-trail-prefix-novalue-" + Long.toString(System.nanoTime(), 36);
        deploy("CreateStack", name, trailTemplate(name, "bucket-a", ", \"S3KeyPrefix\": \"orig/\""),
                "CREATE_COMPLETE");

        deploy("UpdateStack", name, trailTemplate(name, "bucket-a",
                ", \"S3KeyPrefix\": {\"Fn::If\": [\"Off\", {\"Ref\": \"AWS::NoValue\"}, \"orig/\"]}"),
                "UPDATE_COMPLETE");

        assertNull(trails.getTrail(REGION, name).s3KeyPrefix());
        CfnStackWaits.deleteStack(name, CFN_AUTH);
    }

    @Test
    void changedS3KeyPrefixAppliesAndAnEmptyOneIsStoredAsGivenUntilALaterDropClearsIt() {
        String name = "cfn-trail-prefix-empty-" + Long.toString(System.nanoTime(), 36);
        deploy("CreateStack", name, trailTemplate(name, "bucket-a", ", \"S3KeyPrefix\": \"orig/\""),
                "CREATE_COMPLETE");

        deploy("UpdateStack", name, trailTemplate(name, "bucket-a", ", \"S3KeyPrefix\": \"changed/\""),
                "UPDATE_COMPLETE");
        assertEquals("changed/", trails.getTrail(REGION, name).s3KeyPrefix());

        deploy("UpdateStack", name, trailTemplate(name, "bucket-a", ", \"S3KeyPrefix\": \"\""), "UPDATE_COMPLETE");
        assertEquals("", trails.getTrail(REGION, name).s3KeyPrefix());

        deploy("UpdateStack", name, trailTemplate(name, "bucket-a", ""), "UPDATE_COMPLETE");
        assertNull(trails.getTrail(REGION, name).s3KeyPrefix());
        CfnStackWaits.deleteStack(name, CFN_AUTH);
    }

    @Test
    void s3KeyPrefixSetOutsideTheStackSurvivesAnUpdateThatNeverDeclaredIt() {
        String name = "cfn-trail-prefix-outside-" + Long.toString(System.nanoTime(), 36);
        deploy("CreateStack", name, trailTemplate(name, "bucket-a", ""), "CREATE_COMPLETE");
        trails.updateTrail(REGION, name, null, "outside/", null, null, null, null, null);

        deploy("UpdateStack", name, trailTemplate(name, "bucket-b", ""), "UPDATE_COMPLETE");

        Trail stored = trails.getTrail(REGION, name);
        assertEquals("outside/", stored.s3KeyPrefix());
        assertEquals("bucket-b", stored.s3BucketName());
        CfnStackWaits.deleteStack(name, CFN_AUTH);
    }

    @Test
    void droppingTheS3KeyPrefixLeavesTheBucketAndTheTopicAlone() {
        String name = "cfn-trail-prefix-others-" + Long.toString(System.nanoTime(), 36);
        deploy("CreateStack", name, trailTemplate(name, "bucket-a", ", \"S3KeyPrefix\": \"orig/\""),
                "CREATE_COMPLETE");
        String topicBefore = trails.getTrail(REGION, name).snsTopicArn();
        assertNotNull(topicBefore);

        deploy("UpdateStack", name, trailTemplate(name, "bucket-a", ""), "UPDATE_COMPLETE");

        Trail stored = trails.getTrail(REGION, name);
        assertEquals("bucket-a", stored.s3BucketName());
        assertEquals(topicBefore, stored.snsTopicArn());
        CfnStackWaits.deleteStack(name, CFN_AUTH);
    }

    @Test
    void tagsKeyAndLogDeliveryAreStoredChangedAndClearedByTheStack() {
        String name = "cfn-trail-settings-" + Long.toString(System.nanoTime(), 36);
        String logGroup = "arn:aws:logs:us-east-1:000000000000:log-group:trail-logs:*";
        String role = "arn:aws:iam::000000000000:role/trail-to-logs";
        String settings = ", \"KMSKeyId\": \"alias/trail-key\", \"CloudWatchLogsLogGroupArn\": \"" + logGroup
                + "\", \"CloudWatchLogsRoleArn\": \"" + role
                + "\", \"Tags\": [{\"Key\": \"team\", \"Value\": \"a\"}, {\"Key\": \"env\", \"Value\": \"dev\"}]";
        deploy("CreateStack", name, trailTemplate(name, "bucket-a", settings), "CREATE_COMPLETE");
        Trail created = trails.getTrail(REGION, name);
        assertEquals("alias/trail-key", created.kmsKeyId());
        assertEquals(logGroup, created.cloudWatchLogsLogGroupArn());
        assertEquals(role, created.cloudWatchLogsRoleArn());
        assertEquals(Map.of("team", "a", "env", "dev"), StackTags.others(trails.listTags(created.trailArn())));

        deploy("UpdateStack", name, trailTemplate(name, "bucket-a", settings.replace("alias/trail-key", "alias/other-key")
                .replace("\"dev\"", "\"prod\"")), "UPDATE_COMPLETE");
        Trail changed = trails.getTrail(REGION, name);
        assertEquals("alias/other-key", changed.kmsKeyId());
        assertEquals(Map.of("team", "a", "env", "prod"), StackTags.others(trails.listTags(changed.trailArn())));

        deploy("UpdateStack", name, trailTemplate(name, "bucket-a", ""), "UPDATE_COMPLETE");
        Trail cleared = trails.getTrail(REGION, name);
        assertNull(cleared.kmsKeyId());
        assertNull(cleared.cloudWatchLogsLogGroupArn());
        assertNull(cleared.cloudWatchLogsRoleArn());
        assertEquals(Map.of(), StackTags.besideOwn(name, "Trail", trails.listTags(cleared.trailArn())));
        CfnStackWaits.deleteStack(name, CFN_AUTH);
    }

    @Test
    void anUpdateThatFailsPutsTheTrailBackAsItWas() {
        String name = "cfn-trail-undo-" + Long.toString(System.nanoTime(), 36);
        String settings = """
                , "S3KeyPrefix": "first/", "IncludeGlobalServiceEvents": true, "IsMultiRegionTrail": true,
                "EnableLogFileValidation": true, "IsLogging": true, "KMSKeyId": "alias/trail-key",
                "EventSelectors": [{"ReadWriteType": "WriteOnly"}], "Tags": [{"Key": "team", "Value": "a"}]""";
        String others = """
                , "S3KeyPrefix": "second/", "IncludeGlobalServiceEvents": false, "IsMultiRegionTrail": false,
                "EnableLogFileValidation": false, "IsLogging": false, "KMSKeyId": "alias/other-key",
                "AdvancedEventSelectors": [{"FieldSelectors": [{"Field": "eventCategory", "Equals": ["Management"]}]}],
                "Tags": [{"Key": "team", "Value": "b"}, {"Key": "env", "Value": "dev"}]""";
        deploy("CreateStack", name, trailTemplate(name, "bucket-a", settings), "CREATE_COMPLETE");
        CloudTrailEntry before = trails.storedTrail(REGION, name);
        assertTrue(before.logging());
        for (String update : List.of(others, "")) {
            deploy("UpdateStack", name, failing(trailTemplate(name, "bucket-b", update)), "UPDATE_ROLLBACK_COMPLETE");
            CloudTrailEntry after = trails.storedTrail(REGION, name);
            assertEquals(before.trail(), after.trail());
            assertEquals(before.selectors(), after.selectors());
            assertEquals(before.advancedSelectors(), after.advancedSelectors());
            assertEquals(before.tags(), after.tags());
            assertTrue(after.logging());
        }

        // A stopped trail is put back stopped, and one whose own update fails is put back too.
        deploy("UpdateStack", name, trailTemplate(name, "bucket-b", others), "UPDATE_COMPLETE");
        Trail changed = trails.getTrail(REGION, name);
        deploy("UpdateStack", name, failing(trailTemplate(name, "bucket-a", settings)), "UPDATE_ROLLBACK_COMPLETE");
        assertFalse(trails.storedTrail(REGION, name).logging());
        deploy("UpdateStack", name, trailTemplate(name, "bucket-a", settings
                + ", \"AdvancedEventSelectors\": [{\"FieldSelectors\": []}]"), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(changed, trails.getTrail(REGION, name));
        CfnStackWaits.deleteStack(name, CFN_AUTH);
    }

    @Test
    void anUpdateThatFailsLeavesTheInsightsAndTheAggregationAsTheyWere() {
        String name = "cfn-trail-insights-" + Long.toString(System.nanoTime(), 36);
        String declared = ", \"InsightSelectors\": [{\"InsightType\": \"ApiCallRateInsight\"}], "
                + "\"AggregationConfigurations\": [{\"EventCategory\": \"Data\", \"Templates\": [\"API_ACTIVITY\"]}]";
        deploy("CreateStack", name, trailTemplate(name, "bucket-a", declared), "CREATE_COMPLETE");
        List<InsightSelector> insights = trails.getInsightSelectors(REGION, name);
        List<AggregationConfiguration> aggregation = trails.getAggregationConfigurations(REGION, name);
        assertEquals(1, insights.size());
        assertEquals(1, aggregation.size());

        String changed = declared.replace("ApiCallRateInsight", "ApiErrorRateInsight")
                .replace("API_ACTIVITY", "USER_ACTIONS");
        for (String properties : List.of(changed, "")) {
            deploy("UpdateStack", name, failing(trailTemplate(name, "bucket-a", properties)),
                    "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(insights, trails.getInsightSelectors(REGION, name));
            assertEquals(aggregation, trails.getAggregationConfigurations(REGION, name));
        }

        deploy("UpdateStack", name, trailTemplate(name, "bucket-a", ""), "UPDATE_COMPLETE");
        deploy("UpdateStack", name, failing(trailTemplate(name, "bucket-a", declared)), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of(), trails.getInsightSelectors(REGION, name));
        assertEquals(List.of(), trails.getAggregationConfigurations(REGION, name));
        CfnStackWaits.deleteStack(name, CFN_AUTH);
    }

    @Test
    void anotherTrailNameReplacesTheTrailAndAFailedUpdateKeepsTheFirst() {
        String name = "cfn-trail-rename-" + Long.toString(System.nanoTime(), 36);
        String other = name + "-b";
        String first = named(trailTemplate(name, "bucket-a", ", \"IsLogging\": true"));
        String renamed = first.replace(name, other);
        deploy("CreateStack", name, first, "CREATE_COMPLETE");
        assertNames(name, name);

        deploy("UpdateStack", name, failing(renamed), "UPDATE_ROLLBACK_COMPLETE");
        assertNames(name, name);
        assertTrue(trails.getTrailStatus(REGION, name).logging());
        assertEquals(List.of(), trails.describeTrails(REGION, List.of(other)));

        deploy("UpdateStack", name, renamed, "UPDATE_COMPLETE");
        assertNames(name, other);
        assertTrue(trails.getTrailStatus(REGION, other).logging());
        assertEquals(List.of(), trails.describeTrails(REGION, List.of(name)));

        CfnStackWaits.deleteStack(name, CFN_AUTH);
        assertEquals(List.of(), trails.describeTrails(REGION, List.of(other)));
    }

    /** The stack shows its trail by the name, and by the ARN only as an attribute. */
    private static void assertNames(String stack, String trail) {
        XmlPath described = CfnRequests.describe(stack, CFN_AUTH);
        assertEquals(trail, CfnRequests.output(described, "Name"));
        assertEquals("arn:aws:cloudtrail:us-east-1:000000000000:trail/" + trail,
                CfnRequests.output(described, "Arn"));
        assertEquals(trail, CfnRequests.physicalId(stack, "Trail", CFN_AUTH));
    }

    private static String named(String template) {
        return template.replaceFirst("[{]", """
                {"Outputs": {"Name": {"Value": {"Ref": "Trail"}},
                  "Arn": {"Value": {"Fn::GetAtt": ["Trail", "Arn"]}}},""");
    }

    /** {@code template} with an instance made after its trail, which fails the stack. */
    private static String failing(String template) {
        return template.replace("\"Resources\": {", "\"Resources\": {"
                + CfnStackWaits.failingResourceAfter("Trail").stripLeading().substring(1) + ",");
    }

    private static void deploy(String action, String stackName, String template, String expectedStatus) {
        CfnRequests.deploy(action, stackName, template, CFN_AUTH, expectedStatus);
    }

    /** A trail named like its stack; {@code extraProperties} is appended to its properties. */
    private static String trailTemplate(String name, String bucket, String extraProperties) {
        return """
                {
                  "Conditions": {"Off": {"Fn::Equals": ["a", "a"]}},
                  "Resources": {
                    "Trail": {
                      "Type": "AWS::CloudTrail::Trail",
                      "Properties": {"TrailName": "%s", "S3BucketName": "%s", "SnsTopicName": "trail-topic"%s}
                    }
                  }
                }
                """.formatted(name, bucket, extraProperties);
    }
}
