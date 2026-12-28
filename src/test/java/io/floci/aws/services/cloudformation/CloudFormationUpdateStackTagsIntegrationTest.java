package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.CfnRequests.cfn;
import static io.floci.aws.testing.CfnRequests.tags;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class CloudFormationUpdateStackTagsIntegrationTest {

    @Test
    void tagsOnlyUpdatesWorkForDirectRequestsAndChangeSets() {
        String stackName = "cfn-tags-only-" + UUID.randomUUID().toString().substring(0, 8);
        String template = """
                {"Resources":{"Queue":{"Type":"AWS::SQS::Queue","Properties":{"QueueName":"%s"}}}}
                """.formatted(stackName);
        try {
            withTags(cfn("CreateStack", stackName).formParam("TemplateBody", template),
                    "before", "original")
                    .when().post("/").then().statusCode(200);
            assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());

            withTags(cfn("UpdateStack", stackName).formParam("TemplateBody", template),
                    "after", "new")
                    .when().post("/").then().statusCode(200);
            assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());
            assertEquals(Map.of("Env", "after", "Team", "new"), tags(stackName));

            withTags(cfn("CreateChangeSet", stackName)
                    .formParam("TemplateBody", template)
                    .formParam("ChangeSetName", "tags-only")
                    .formParam("ChangeSetType", "UPDATE"), "final", "latest")
                    .when().post("/").then().statusCode(200);
            assertEquals(Map.of("Env", "after", "Team", "new"), tags(stackName));
            executeChangeSet(stackName, "tags-only");
            assertEquals(Map.of("Env", "final", "Team", "latest"), tags(stackName));

            String failingTemplate = """
                    {"Resources":{
                      "Queue":{"Type":"AWS::SQS::Queue","Properties":{"QueueName":"%s"}},
                      "ZFail":{"Type":"AWS::CloudFormation::Stack","Properties":{}}
                    }}
                    """.formatted(stackName);
            withTags(cfn("UpdateStack", stackName).formParam("TemplateBody", failingTemplate),
                    "failed", "attempt")
                    .when().post("/").then().statusCode(200);
            assertEquals("UPDATE_ROLLBACK_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());
            assertEquals(Map.of("Env", "final", "Team", "latest"), tags(stackName));
        } finally {
            cfn("DeleteStack", stackName).when().post("/").then().statusCode(200);
            CfnStackWaits.awaitStackDeleted(stackName);
        }
    }

    /** Its own tag hides the stack's, so there is nothing to write, and nothing for a rollback to put back. */
    @Test
    void aResourceWithATagOfItsOwnForTheChangedKeyIsNotUpdated() {
        String stackName = "cfn-hidden-tag-" + UUID.randomUUID().toString().substring(0, 8);
        String template = """
                {"Resources": {
                  "Task": {"Type": "AWS::ECS::TaskDefinition", "Properties": {"Family": "%s",
                    "ContainerDefinitions": [{"Name": "app", "Image": "app", "Memory": 128}],
                    "Tags": [{"Key": "Env", "Value": "own"}]}},
                  "Topic": {"Type": "AWS::SNS::Topic", "Properties": {"TopicName": "%s"}}%s}}
                """;
        String body = template.formatted(stackName, stackName, "");
        try {
            withEnv("CreateStack", stackName, body, "one").when().post("/").then().statusCode(200);
            assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());

            long ofTheTask = events(stackName, "Task");
            long ofTheTopic = events(stackName, "Topic");

            withEnv("CreateChangeSet", stackName, body, "two").formParam("ChangeSetName", "hidden")
                    .when().post("/").then().statusCode(200);
            cfn("DescribeChangeSet", stackName).formParam("ChangeSetName", "hidden").when().post("/").then()
                    .statusCode(200).body(containsString("<LogicalResourceId>Topic</LogicalResourceId>"),
                            not(containsString("<LogicalResourceId>Task</LogicalResourceId>")));
            executeChangeSet(stackName, "hidden");
            withEnv("UpdateStack", stackName, template.formatted(stackName, stackName,
                    CfnStackWaits.failingResourceAfter("Topic")), "three").when().post("/").then().statusCode(200);
            assertEquals("UPDATE_ROLLBACK_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());

            assertEquals(Map.of("Env", "two"), tags(stackName));
            assertEquals(ofTheTask, events(stackName, "Task"));
            assertTrue(events(stackName, "Topic") > ofTheTopic);
        } finally {
            CfnStackWaits.deleteStack(stackName);
        }
    }

    private static long events(String stackName, String logicalId) {
        return cfn("DescribeStackEvents", stackName).when().post("/").then().statusCode(200).extract().asString()
                .split("<LogicalResourceId>" + logicalId + "</LogicalResourceId>", -1).length - 1;
    }

    private static RequestSpecification withEnv(String action, String stackName, String template, String env) {
        return cfn(action, stackName).formParam("TemplateBody", template)
                .formParam("Tags.member.1.Key", "Env").formParam("Tags.member.1.Value", env);
    }

    /** AWS gave this reason for both a parameter and another service's resource. */
    @ParameterizedTest
    @ValueSource(strings = {
            "\"AWS::SSM::Parameter\", \"Properties\": {\"Type\": \"String\", \"Value\": \"v\", \"Tags\": {\"aws:hostile\": \"y\"}}",
            "\"AWS::SNS::Topic\", \"Properties\": {\"Tags\": [{\"Key\": \"aws:cloudformation:stack-name\", \"Value\": \"y\"}]}"})
    void aTemplateIsRefusedATagOnlyAwsMayGive(String resource) {
        String stackName = "cfn-refused-template-tags-" + UUID.randomUUID().toString().substring(0, 8);
        cfn("CreateStack", stackName).formParam("TemplateBody", "{\"Resources\":{\"Tagged\":{\"Type\":" + resource + "}}}")
                .when().post("/").then().statusCode(200);
        try {
            assertEquals("ROLLBACK_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());
            assertEquals("aws: prefixed tag key names are not allowed for external use.",
                    CfnStackWaits.failedResourceReason(stackName));
        } finally {
            cfn("DeleteStack", stackName).when().post("/").then().statusCode(200);
            CfnStackWaits.awaitStackDeleted(stackName);
        }
    }

    /** The answers are those AWS gave. */
    @Test
    void aKeyOnlyAwsMayGiveAndMoreThanFiftyTagsAreRefused() {
        String stackName = "cfn-refused-tags-" + UUID.randomUUID().toString().substring(0, 8);
        String template = "{\"Resources\":{\"Topic\":{\"Type\":\"AWS::SNS::Topic\"}}}";
        assertRefused("CreateStack", stackName, template);
        cfn("DescribeStacks", stackName).when().post("/").then().statusCode(400)
                .body(containsString("Stack with id " + stackName + " does not exist"));

        withTags(cfn("CreateStack", stackName).formParam("TemplateBody", template), 50)
                .when().post("/").then().statusCode(200);
        try {
            assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());
            assertEquals(50, tags(stackName).size());

            assertRefused("UpdateStack", stackName, template);
            assertRefused("CreateChangeSet", stackName, template);
            assertEquals(50, tags(stackName).size());
            assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());
        } finally {
            cfn("DeleteStack", stackName).when().post("/").then().statusCode(200);
            CfnStackWaits.awaitStackDeleted(stackName);
        }
    }

    private static void assertRefused(String action, String stackName, String template) {
        cfn(action, stackName).formParam("TemplateBody", template).formParam("ChangeSetName", "refused")
                .formParam("Tags.member.1.Key", "aws:cloudformation:stack-name")
                .formParam("Tags.member.1.Value", "other")
                .when().post("/").then().statusCode(400).body(containsString("<Code>ValidationError</Code>"),
                        containsString("aws: prefixed tag key names are not allowed for external use."));
        withTags(cfn(action, stackName).formParam("TemplateBody", template).formParam("ChangeSetName", "refused"), 51)
                .when().post("/").then().statusCode(400).body(containsString("<Code>ValidationError</Code>"),
                        containsString("Tags must have length less than or equal to 50"));
    }

    private static RequestSpecification withTags(RequestSpecification request, int count) {
        for (int i = 1; i <= count; i++) {
            request.formParam("Tags.member." + i + ".Key", "k" + i).formParam("Tags.member." + i + ".Value", "v");
        }
        return request;
    }

    @Test
    void suppliedTagsReplaceStackTagsOnlyWhenTheUpdateExecutes() {
        String stackName = "cfn-update-tags-" + UUID.randomUUID().toString().substring(0, 8);
        String template = """
                {"Parameters":{"Timeout":{"Type":"Number","Default":"30"}},
                 "Resources":{"Queue":{"Type":"AWS::SQS::Queue","Properties":{
                   "QueueName":"%s","VisibilityTimeout":{"Ref":"Timeout"}}}}}
                """.formatted(stackName);
        try {
            withTags(cfn("CreateStack", stackName).formParam("TemplateBody", template),
                    "before", "original")
                    .when().post("/").then().statusCode(200);
            assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());
            assertEquals(Map.of("Env", "before", "Owner", "original"), tags(stackName));

            withTags(updateRequest("UpdateStack", stackName, template, "60"), "after", "new")
                    .when().post("/").then().statusCode(200);
            assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());
            assertEquals(Map.of("Env", "after", "Team", "new"), tags(stackName));

            updateRequest("UpdateStack", stackName, template, "70")
                    .when().post("/").then().statusCode(200);
            assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());
            assertEquals(Map.of("Env", "after", "Team", "new"), tags(stackName));

            withTags(updateRequest("CreateChangeSet", stackName, template, "80")
                    .formParam("ChangeSetName", "tag-update")
                    .formParam("ChangeSetType", "UPDATE"), "final", "latest")
                    .when().post("/").then().statusCode(200);
            assertEquals(Map.of("Env", "after", "Team", "new"), tags(stackName));
            executeChangeSet(stackName, "tag-update");
            assertEquals(Map.of("Env", "final", "Team", "latest"), tags(stackName));

            updateRequest("CreateChangeSet", stackName, template, "90")
                    .formParam("ChangeSetName", "untagged-update")
                    .formParam("ChangeSetType", "UPDATE")
                    .when().post("/").then().statusCode(200);
            executeChangeSet(stackName, "untagged-update");
            assertEquals(Map.of("Env", "final", "Team", "latest"), tags(stackName));

            updateRequest("UpdateStack", stackName, template, "100")
                    .formParam("Tags", "")
                    .when().post("/").then().statusCode(200);
            assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());
            assertEquals(Map.of(), tags(stackName));

            withTags(updateRequest("UpdateStack", stackName, template, "110"), "reset", "again")
                    .when().post("/").then().statusCode(200);
            assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());
            assertEquals(Map.of("Env", "reset", "Team", "again"), tags(stackName));

            updateRequest("CreateChangeSet", stackName, template, "120")
                    .formParam("ChangeSetName", "clear-tags")
                    .formParam("ChangeSetType", "UPDATE")
                    .formParam("Tags.member", "")
                    .when().post("/").then().statusCode(200);
            assertEquals(Map.of("Env", "reset", "Team", "again"), tags(stackName));
            executeChangeSet(stackName, "clear-tags");
            assertEquals(Map.of(), tags(stackName));
        } finally {
            cfn("DeleteStack", stackName).when().post("/").then().statusCode(200);
            CfnStackWaits.awaitStackDeleted(stackName);
        }
    }

    private static RequestSpecification updateRequest(String action, String stackName,
                                                      String template, String timeout) {
        return cfn(action, stackName).formParam("TemplateBody", template)
                .formParam("Parameters.member.1.ParameterKey", "Timeout")
                .formParam("Parameters.member.1.ParameterValue", timeout);
    }

    private static RequestSpecification withTags(RequestSpecification request,
                                                 String env, String secondValue) {
        String secondKey = "before".equals(env) ? "Owner" : "Team";
        return request.formParam("Tags.member.1.Key", "Env")
                .formParam("Tags.member.1.Value", env)
                .formParam("Tags.member.2.Key", secondKey)
                .formParam("Tags.member.2.Value", secondValue);
    }



    private static void executeChangeSet(String stackName, String changeSetName) {
        cfn("ExecuteChangeSet", stackName).formParam("ChangeSetName", changeSetName)
                .when().post("/").then().statusCode(200);
        assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());
    }
}
