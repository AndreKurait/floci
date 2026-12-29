package io.floci.aws.services.elasticbeanstalk;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;

import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.floci.aws.testing.RoleSecretFixture.ACCOUNT;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * With IAM enforcement on: the roles a stack gives Elastic Beanstalk, the source it creates a version from, and who may
 * change a resource's tags.
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class ElasticBeanstalkCloudFormationIamIntegrationTest {

    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/operations";
    private static final Pattern REFUSED_ACTION = Pattern.compile("not authorized to perform: (\\S+)");
    private static final String WITH_ROLE = ", \"OperationsRole\": \"" + ROLE + "\"";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void theRolesOfAStackNeedPassRole() {
        String iam = auth(ACCOUNT, "iam");
        String user = uniqueName("cfn-");
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, RestAssured.port, iam, user);
        try (CloudFormationClient caller = AwsTestClients.create(CloudFormationClient.builder(),
                credentials.accessKeyId(), credentials.secretAccessKey(), Region.US_EAST_1)) {
            String anything = statement("Allow", "*", "*");
            allow(iam, user, anything + "," + statement("Deny", "iam:PassRole", ROLE));
            assertRefused(caller, template("", WITH_ROLE));
            assertRefused(caller, template(", \"ResourceLifecycleConfig\": {\"ServiceRole\": \"" + ROLE + "\"}", ""));

            String stack = uniqueName("eb-");
            CfnStackWaits.createStack(caller, stack, template("", ""), "CREATE_COMPLETE");
            CfnStackWaits.updateStack(caller, stack, template("", WITH_ROLE), "UPDATE_ROLLBACK_COMPLETE");
            assertReason(stack);

            // The role may be passed, but to no other service.
            allow(iam, user, anything + """
                    , {"Effect": "Deny", "Action": "iam:PassRole", "Resource": "*", "Condition": {
                      "StringNotEquals": {"iam:PassedToService": "elasticbeanstalk.amazonaws.com"}}}""");
            CfnStackWaits.updateStack(caller, stack, template("", WITH_ROLE), "UPDATE_COMPLETE");
            CfnStackWaits.deleteStack(caller, stack);
        }
    }

    @Test
    void anUpdateThatLeavesTheVersionLifecycleNeedsNoPassRole() {
        String iam = auth(ACCOUNT, "iam");
        String user = uniqueName("lifecycle-");
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, RestAssured.port, iam, user);
        try (CloudFormationClient caller = AwsTestClients.create(CloudFormationClient.builder(),
                credentials.accessKeyId(), credentials.secretAccessKey(), Region.US_EAST_1)) {
            String anything = statement("Allow", "*", "*");
            allow(iam, user, anything);
            String stack = uniqueName("lifecycle-");
            CfnStackWaits.createStack(caller, stack, application("one", 5), "CREATE_COMPLETE");

            allow(iam, user, anything + "," + statement("Deny", "iam:PassRole", ROLE));
            CfnStackWaits.updateStack(caller, stack, application("two", 5), "UPDATE_COMPLETE");
            // Another rule sends the setting, and its role with it.
            CfnStackWaits.updateStack(caller, stack, application("two", 6), "UPDATE_ROLLBACK_COMPLETE");
            assertReason(stack);
            CfnStackWaits.deleteStack(caller, stack);
        }
    }

    @Test
    void theVersionOfAStackNeedsToReadItsSource() {
        String iam = auth(ACCOUNT, "iam");
        String user = uniqueName("source-");
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, RestAssured.port, iam, user);
        try (CloudFormationClient caller = AwsTestClients.create(CloudFormationClient.builder(),
                credentials.accessKeyId(), credentials.secretAccessKey(), Region.US_EAST_1)) {
            String anything = statement("Allow", "*", "*");
            allow(iam, user, anything + "," + statement("Deny", "s3:GetObject", "arn:aws:s3:::sources/v1.zip"));
            String refused = uniqueName("refused-");
            CfnStackWaits.createStack(caller, refused, version("v1.zip", "one"), "ROLLBACK_COMPLETE");
            assertSourceReason(refused);
            CfnStackWaits.deleteStack(caller, refused);

            String stack = uniqueName("source-");
            CfnStackWaits.createStack(caller, stack, version("v2.zip", "one"), "CREATE_COMPLETE");
            CfnStackWaits.updateStack(caller, stack, version("v1.zip", "one"), "UPDATE_ROLLBACK_COMPLETE");
            assertSourceReason(stack);

            // A description alone makes no version, so its source is not read.
            allow(iam, user, anything + "," + statement("Deny", "s3:GetObject", "*"));
            CfnStackWaits.updateStack(caller, stack, version("v2.zip", "two"), "UPDATE_COMPLETE");
            CfnStackWaits.deleteStack(caller, stack);
        }
    }

    private static String version(String key, String description) {
        return """
                {"Resources": {
                  "App": {"Type": "AWS::ElasticBeanstalk::Application"},
                  "Version": {"Type": "AWS::ElasticBeanstalk::ApplicationVersion", "Properties": {
                    "ApplicationName": {"Ref": "App"}, "Description": "%s",
                    "SourceBundle": {"S3Bucket": "sources", "S3Key": "%s"}}}}}""".formatted(description, key);
    }

    private static void assertSourceReason(String stack) {
        assertThat(CfnStackWaits.failedResourceReason(stack, auth(ACCOUNT, "cloudformation")), containsString(
                "Unable to download from S3 location (Bucket: sources  Key: v1.zip). Reason: Forbidden"));
    }

    @Test
    void theTagsOfAResourceNeedAddTagsAndRemoveTags() {
        String iam = auth(ACCOUNT, "iam");
        String user = uniqueName("tags-");
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, RestAssured.port, iam, user);
        String application = uniqueName("app-");
        given().header("Authorization", auth(ACCOUNT, "elasticbeanstalk"))
                .formParams("Action", "CreateApplication", "ApplicationName", application)
                .post("/").then().statusCode(200);
        String arn = "arn:aws:elasticbeanstalk:us-east-1:" + ACCOUNT + ":application/" + application;
        Map<String, String> adds = Map.of("TagsToAdd.member.1.Key", "team", "TagsToAdd.member.1.Value", "blue");
        Map<String, String> removes = Map.of("TagsToRemove.member.1", "team");

        // The action of the operation's own name grants nothing.
        allow(iam, user, statement("Allow", "elasticbeanstalk:UpdateTagsForResource", "*"));
        assertEquals("elasticbeanstalk:AddTags", refusedAction(credentials, arn, adds));
        assertEquals("elasticbeanstalk:RemoveTags", refusedAction(credentials, arn, removes));

        allow(iam, user, statement("Allow", "elasticbeanstalk:AddTags", arn));
        updateTags(credentials, arn, adds).then().statusCode(200);
        assertEquals("elasticbeanstalk:RemoveTags", refusedAction(credentials, arn, removes));

        allow(iam, user, statement("Allow", "elasticbeanstalk:*", "*") + ","
                + statement("Deny", "elasticbeanstalk:AddTags", "*"));
        assertEquals("elasticbeanstalk:AddTags", refusedAction(credentials, arn, adds));
        updateTags(credentials, arn, removes).then().statusCode(200);

        given().header("Authorization", auth(ACCOUNT, "elasticbeanstalk"))
                .formParams("Action", "DeleteApplication", "ApplicationName", application)
                .post("/").then().statusCode(200);
    }

    private static Response updateTags(UserCredentials caller, String arn, Map<String, String> tags) {
        return given().header("Authorization", auth(caller.accessKeyId(), "elasticbeanstalk"))
                .formParams("Action", "UpdateTagsForResource", "ResourceArn", arn).formParams(tags).post("/");
    }

    /** The action that the refusal says the caller lacks. */
    private static String refusedAction(UserCredentials caller, String arn, Map<String, String> tags) {
        String refusal = updateTags(caller, arn, tags).then().statusCode(403).extract().asString();
        Matcher action = REFUSED_ACTION.matcher(refusal);
        assertTrue(action.find(), refusal);
        return action.group(1);
    }

    private static String template(String application, String environment) {
        return """
                {"Resources": {
                  "App": {"Type": "AWS::ElasticBeanstalk::Application", "Properties": {"Description": "one"%s}},
                  "Env": {"Type": "AWS::ElasticBeanstalk::Environment", "Properties": {
                    "ApplicationName": {"Ref": "App"}%s}}}}""".formatted(application, environment);
    }

    private static String application(String description, int versions) {
        return """
                {"Resources": {"App": {"Type": "AWS::ElasticBeanstalk::Application", "Properties": {
                  "Description": "%s", "ResourceLifecycleConfig": {"ServiceRole": "%s", "VersionLifecycleConfig": {
                    "MaxCountRule": {"Enabled": true, "MaxCount": %d}}}}}}}""".formatted(description, ROLE, versions);
    }

    private static void allow(String iam, String user, String statements) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, iam, user, "stacks", policyOf(statements));
    }

    private static void assertRefused(CloudFormationClient caller, String template) {
        String stack = uniqueName("refused-");
        CfnStackWaits.createStack(caller, stack, template, "ROLLBACK_COMPLETE");
        assertReason(stack);
        CfnStackWaits.deleteStack(caller, stack);
    }

    private static void assertReason(String stack) {
        assertThat(CfnStackWaits.failedResourceReason(stack, auth(ACCOUNT, "cloudformation")),
                containsString("iam:PassRole"));
    }
}
