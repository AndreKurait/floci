package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.DynamoDbRequests;
import io.floci.aws.testing.NestedTemplates;
import io.floci.aws.testing.QueryRequests;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Map;
import java.util.concurrent.Callable;

import static io.floci.aws.services.cloudformation.SsmParameterTestSupport.parameterValue;
import static io.floci.aws.testing.LogsRequests.logs;
import static io.floci.aws.testing.SqsQueueAssertions.assertQueueAbsent;
import static io.floci.aws.testing.SqsQueueAssertions.queueUrl;
import static io.floci.aws.testing.SqsQueueAssertions.visibilityTimeout;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What an update with {@code DisableRollback} leaves when it fails, and the ways on from there: the update that
 * retries it, and {@code RollbackStack}. Each stack has a queue updated before the resource that fails, a log group
 * whose name is taken, and a queue updated after it.
 */
@QuarkusTest
class CloudFormationUpdateDisableRollbackIntegrationTest {

    private String stackName;
    private String firstQueue;
    private String lastQueue;
    private String logGroup;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void nameResources() {
        String suffix = Long.toString(System.nanoTime(), 36);
        stackName = "update-paused-" + suffix;
        firstQueue = "update-paused-first-" + suffix;
        lastQueue = "update-paused-last-" + suffix;
        logGroup = "/update-paused/" + suffix;
    }

    @Test
    void aFailedUpdateKeepsWhatItUpdatedAndTheRetryFinishesIt() {
        try {
            pauseUpdate();

            assertEquals("true", CfnRequests.describe(stackName, null)
                    .getString("**.find { it.name() == 'DisableRollback' }"));
            CfnRequests.cfn("DescribeStackEvents", stackName).when().post("/").then().statusCode(200)
                    .body(not(containsString("ROLLBACK_IN_PROGRESS")));

            update(template(firstQueue, 60, true, 60), "false").statusCode(400)
                    .body(containsString("<Code>ValidationError</Code>"))
                    .body(containsString("disable-rollback"));

            deleteLogGroup();
            update(template(firstQueue, 60, true, 60), "true").statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");

            assertEquals("60", visibilityTimeout(lastQueue));
            assertEquals(logGroup, CfnRequests.physicalIdUnauthenticated(stackName, "Taken"));

            update(template(firstQueue, 90, true, 60), "false").statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");
        } finally {
            CfnStackWaits.deleteStack(stackName);
        }
    }

    @Test
    void rollbackStackReturnsToTheStateFromBeforeTheFailedUpdate() {
        try {
            pauseUpdate();

            rollbackStack().statusCode(200).body(containsString("<StackId>arn:"));
            CfnStackWaits.awaitStatus(stackName, "UPDATE_ROLLBACK_COMPLETE");

            assertEquals("30", visibilityTimeout(firstQueue));
            assertEquals("30", visibilityTimeout(lastQueue));
            CfnRequests.cfn("GetTemplate", stackName).when().post("/").then().statusCode(200)
                    .body(not(containsString("Taken")));

            rollbackStack().statusCode(400).body(containsString("UPDATE_ROLLBACK_COMPLETE"));
            update(template(firstQueue, 60, false, 60), "false").statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");
        } finally {
            CfnStackWaits.deleteStack(stackName);
            deleteLogGroup();
        }
    }

    /** The stable state is the one from before the first of both updates. */
    @Test
    void rollbackStackPutsBackAResourceTwoFailedUpdatesChanged() {
        try {
            pauseUpdate();
            update(template(firstQueue, 90, true, 60), "true").statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "UPDATE_FAILED");

            rollbackStack().statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "UPDATE_ROLLBACK_COMPLETE");

            assertEquals("30", visibilityTimeout(firstQueue));
            update(template(firstQueue, 45, false, 30), "false").statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");
            assertEquals("45", visibilityTimeout(firstQueue));
        } finally {
            CfnStackWaits.deleteStack(stackName);
            deleteLogGroup();
        }
    }

    /** The second update cannot change the queue, which stays at what the first gave it until the rollback. */
    @Test
    void rollbackStackPutsBackAResourceTheSecondFailedUpdateFailedOn() {
        try {
            pauseUpdate();
            update(template(firstQueue, 43201, true, 60), "true").statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "UPDATE_FAILED");
            assertEquals("60", visibilityTimeout(firstQueue));

            rollbackStack().statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "UPDATE_ROLLBACK_COMPLETE");

            assertEquals("30", visibilityTimeout(firstQueue));
        } finally {
            CfnStackWaits.deleteStack(stackName);
            deleteLogGroup();
        }
    }

    /** The second update is refused before it gets to the rule's targets, or as it puts them. */
    @ParameterizedTest
    @CsvSource({"rate(1 day), hourly", "185, 186"})
    void rollbackStackRestoresTheTargetsOfARuleTheSecondFailedUpdateFailedOn(String accepted, String refused)
            throws Exception {
        failTwice("""
                "Rule":{"Type":"AWS::Events::Rule","Properties":{"Name":"%1$s","ScheduleExpression":"rate(1 day)",
                  "Targets":[{"Id":"queue","Arn":"arn:aws:sqs:us-east-1:000000000000:%1$s","InputPath":"$.HELD",
                    "RetryPolicy":{"MaximumRetryAttempts":185}}]}}
                """.formatted(stackName), accepted, refused,
                () -> RestAssuredJsonUtils.awsActionJson("AWSEvents", "ListTargetsByRule",
                        "{\"Rule\":\"%s\"}".formatted(stackName)).path("Targets").path(0).path("InputPath")
                        .asString("").substring(2));
    }

    @Test
    void rollbackStackRestoresAParameterTheSecondFailedUpdateFailedOn() throws Exception {
        failTwice("""
                "Parameter":{"Type":"AWS::SSM::Parameter","Properties":{"Name":"%s","Type":"String","Value":"HELD",
                  "AllowedPattern":"[a-z]+"}}
                """.formatted(stackName), "[a-z]+", "[0-9]+", () -> parameterValue(stackName));
    }

    /** The second update tags the table before it is refused the stream. */
    @Test
    void rollbackStackRestoresATableTheSecondFailedUpdateFailedOn() throws Exception {
        failTwice("""
                "Table":{"Type":"AWS::DynamoDB::Table","Properties":{"TableName":"%s","BillingMode":"PAY_PER_REQUEST",
                  "AttributeDefinitions":[{"AttributeName":"id","AttributeType":"S"}],
                  "KeySchema":[{"AttributeName":"id","KeyType":"HASH"}],"Tags":[{"Key":"held","Value":"HELD"}]}}
                """.formatted(stackName), "\"Tags\":", """
                "KinesisStreamSpecification":{"StreamArn":"arn:aws:kinesis:us-east-1:000000000000:stream/%s"},"Tags":
                """.formatted(stackName),
                () -> DynamoDbRequests.ddb("ListTagsOfResource",
                        "{\"ResourceArn\":\"arn:aws:dynamodb:us-east-1:000000000000:table/%s\"}".formatted(stackName))
                        .statusCode(200).extract().path("Tags[0].Value"));
    }

    /**
     * Fails an update after {@code resource} and then one on it, where {@code refused} stands for {@code accepted},
     * and rolls both back. {@code held} reads the value the resource has for {@code HELD}.
     */
    private void failTwice(String resource, String accepted, String refused, Callable<String> held) throws Exception {
        String stable = template(firstQueue, 30, false, 30);
        String failing = template(firstQueue, 60, true, 60);
        try {
            createStack(withResource(stable, resource.replace("HELD", "stable")));
            update(withResource(failing, resource.replace("HELD", "first")), "true").statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "UPDATE_FAILED");
            assertEquals("first", held.call());

            update(withResource(failing, resource.replace("HELD", "second").replace(accepted, refused)), "true")
                    .statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "UPDATE_FAILED");
            assertEquals("first", held.call());

            rollbackStack().statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "UPDATE_ROLLBACK_COMPLETE");
            assertEquals("stable", held.call());
        } finally {
            CfnStackWaits.deleteStack(stackName);
            deleteLogGroup();
        }
    }

    @Test
    void rollbackStackKeepsAResourceTheSecondFailedUpdateReturnedToItsStableState() {
        try {
            pauseUpdate();
            update(template(firstQueue, 30, true, 60), "true").statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "UPDATE_FAILED");

            rollbackStack().statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "UPDATE_ROLLBACK_COMPLETE");

            assertEquals("30", visibilityTimeout(firstQueue));
        } finally {
            CfnStackWaits.deleteStack(stackName);
            deleteLogGroup();
        }
    }

    /** The key's stable definition is not in the failed template, so the retry has to read it from the stable one. */
    @Test
    void aRetryClearsWhatItDropsFromAResourceTheFailedUpdateLeftOut() throws Exception {
        try {
            createStack(withKey(template(firstQueue, 30, false, 30), "\"Description\":\"stable\""));
            String keyId = CfnRequests.physicalIdUnauthenticated(stackName, "Key");
            update(template(firstQueue, 60, true, 60), "true").statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "UPDATE_FAILED");
            assertEquals("60", visibilityTimeout(firstQueue));
            assertEquals("stable", keyDescription(keyId));

            deleteLogGroup();
            update(withKey(template(firstQueue, 60, true, 60), "\"Enabled\":true"), "true").statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");

            assertEquals(keyId, CfnRequests.physicalIdUnauthenticated(stackName, "Key"));
            assertEquals("", keyDescription(keyId));
        } finally {
            CfnStackWaits.deleteStack(stackName);
        }
    }

    @Test
    void aMalformedDisableRollbackIsRefusedBeforeTheUpdateStarts() {
        try {
            createStack();

            update(template(firstQueue, 60, false, 60), "yes").statusCode(400)
                    .body(containsString("<Code>MalformedInput</Code>"));

            assertEquals("30", visibilityTimeout(firstQueue));
        } finally {
            CfnStackWaits.deleteStack(stackName);
            deleteLogGroup();
        }
    }

    /** Only the child's own update disabled rollback; the parent's later one did not. */
    @Test
    void aNestedStackRollsBackWithItsParentAfterItsOwnUpdateDisabledRollback() {
        String stableBucket = stackName + "-stable";
        String failingBucket = stackName + "-failing";
        String stableUrl = NestedTemplates.host(stableBucket, template(firstQueue, 30, false, 30));
        String failingUrl = NestedTemplates.host(failingBucket, template(firstQueue, 60, true, 60));
        try {
            createStack(parentTemplate(stableUrl));
            String childName = CfnRequests.physicalIdUnauthenticated(stackName, "Child").split("/")[1];
            CfnRequests.cfn("UpdateStack", childName)
                    .formParam("TemplateBody", template(firstQueue, 45, false, 30))
                    .formParam("DisableRollback", "true")
                    .when().post("/").then().statusCode(200);
            CfnStackWaits.awaitStatus(childName, "UPDATE_COMPLETE");

            update(parentTemplate(failingUrl), "false").statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "UPDATE_ROLLBACK_COMPLETE");
            CfnStackWaits.awaitStatus(childName, "UPDATE_ROLLBACK_COMPLETE");

            assertEquals("45", visibilityTimeout(firstQueue));
        } finally {
            CfnStackWaits.deleteStack(stackName);
            deleteLogGroup();
            NestedTemplates.delete(stableBucket);
            NestedTemplates.delete(failingBucket);
        }
    }

    @Test
    void anUpdateThatReplacesAResourceFailsBeforeItReplaces() {
        String replacement = firstQueue + "-new";
        try {
            createStack();
            update(template(replacement, 30, true, 30), "true").statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "UPDATE_FAILED");

            assertEquals("Replacement type updates not supported on stack with disable-rollback.",
                    CfnStackWaits.failedResourceReason(stackName));
            queueUrl(firstQueue);
            assertQueueAbsent(replacement);
        } finally {
            CfnStackWaits.deleteStack(stackName);
            deleteLogGroup();
        }
    }

    /**
     * The failed update moved what the file system's Availability Zone is read from, and did not reach the file
     * system. Both ways back give the zone the value the file system still has.
     */
    @ParameterizedTest
    @CsvSource({"parameter, false", "parameter, true", "nested stack, false", "nested stack, true",
            "parameter of a nested stack, false", "parameter of a nested stack, true"})
    void aResourceTheFailedUpdateDidNotReachIsKeptWhenWhatItReadsReturns(String source, boolean rollbackStack) {
        String stableBucket = stackName + "-stable";
        String movedBucket = stackName + "-moved";
        String stableUrl = NestedTemplates.host(stableBucket, zoneTemplate("us-east-1a"));
        String movedUrl = NestedTemplates.host(movedBucket, zoneTemplate("us-east-1b"));
        String stable = fileSystemTemplate(source, "us-east-1a", stableUrl, false);
        try {
            createStack(stable);
            String fileSystem = CfnRequests.physicalIdUnauthenticated(stackName, "Last");
            update(fileSystemTemplate(source, "us-east-1b", movedUrl, true), "true").statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "UPDATE_FAILED");
            assertEquals(fileSystem, CfnRequests.physicalIdUnauthenticated(stackName, "Last"));

            if (rollbackStack) {
                rollbackStack().statusCode(200);
            } else {
                update(stable, "true").statusCode(200);
            }
            CfnStackWaits.awaitStatus(stackName, rollbackStack ? "UPDATE_ROLLBACK_COMPLETE" : "UPDATE_COMPLETE");

            assertEquals(fileSystem, CfnRequests.physicalIdUnauthenticated(stackName, "Last"));
        } finally {
            CfnStackWaits.deleteStack(stackName);
            deleteLogGroup();
            NestedTemplates.delete(stableBucket);
            NestedTemplates.delete(movedBucket);
        }
    }

    @Test
    void executeChangeSetTakesDisableRollback() {
        try {
            createStack();
            CfnRequests.cfn("CreateChangeSet", stackName)
                    .formParam("ChangeSetName", "paused")
                    .formParam("TemplateBody", template(firstQueue, 60, true, 60))
                    .when().post("/").then().statusCode(200);
            CfnRequests.cfn("ExecuteChangeSet", stackName)
                    .formParam("ChangeSetName", "paused")
                    .formParam("DisableRollback", "true")
                    .when().post("/").then().statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "UPDATE_FAILED");

            assertEquals("60", visibilityTimeout(firstQueue));
        } finally {
            CfnStackWaits.deleteStack(stackName);
            deleteLogGroup();
        }
    }

    @Test
    void rollbackStackDeletesAStackThatNeverCompleted() {
        takeLogGroup();
        try {
            CfnRequests.cfn("CreateStack", stackName)
                    .formParam("TemplateBody", template(firstQueue, 30, true, 30))
                    .formParam("DisableRollback", "true")
                    .when().post("/").then().statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "CREATE_FAILED");
            queueUrl(firstQueue);

            rollbackStack().statusCode(200);
            CfnStackWaits.awaitStackDeleted(stackName);

            assertQueueAbsent(firstQueue);
        } finally {
            CfnStackWaits.deleteStack(stackName);
            deleteLogGroup();
        }
    }

    @ParameterizedTest
    @CsvSource({"Retain, true", "RetainExceptOnCreate, false"})
    void rollbackStackOfAFailedCreateDeletesWhatThePolicyDoesNotKeep(String policy, String retainExceptOnCreate) {
        try {
            keepFailedCreate(policy);

            CfnRequests.cfn("RollbackStack", stackName)
                    .formParam("RetainExceptOnCreate", retainExceptOnCreate)
                    .when().post("/").then().statusCode(200);
            CfnStackWaits.awaitStackDeleted(stackName);

            assertQueueAbsent(firstQueue);
        } finally {
            CfnStackWaits.deleteStack(stackName);
            deleteLogGroup();
        }
    }

    @Test
    void rollbackStackOfAFailedCreateKeepsWhatRetainMarks() {
        try {
            keepFailedCreate("Retain");

            rollbackStack().statusCode(200);
            CfnStackWaits.awaitStackDeleted(stackName);

            QueryRequests.postUnsignedQuery(Map.of("Action", "DeleteQueue", "QueueUrl", queueUrl(firstQueue)));
        } finally {
            CfnStackWaits.deleteStack(stackName);
            deleteLogGroup();
        }
    }

    /** Leaves a stack in CREATE_FAILED that made the first queue, whose DeletionPolicy is {@code policy}. */
    private void keepFailedCreate(String policy) {
        takeLogGroup();
        CfnRequests.cfn("CreateStack", stackName)
                .formParam("TemplateBody", template(firstQueue, 30, true, 30)
                        .replace("\"First\":{", "\"First\":{\"DeletionPolicy\":\"" + policy + "\","))
                .formParam("DisableRollback", "true")
                .when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stackName, "CREATE_FAILED");
        queueUrl(firstQueue);
    }

    /** Creates the stack, then fails an update of it: the first queue is updated, the last one is not reached. */
    private void pauseUpdate() {
        createStack();
        update(template(firstQueue, 60, true, 60), "true").statusCode(200);
        CfnStackWaits.awaitStatus(stackName, "UPDATE_FAILED");
        assertEquals("60", visibilityTimeout(firstQueue));
        assertEquals("30", visibilityTimeout(lastQueue));
    }

    private void createStack() {
        createStack(template(firstQueue, 30, false, 30));
    }

    private void createStack(String template) {
        takeLogGroup();
        CfnRequests.cfn("CreateStack", stackName)
                .formParam("TemplateBody", template)
                .when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");
    }

    private void takeLogGroup() {
        logs("CreateLogGroup", Map.of("logGroupName", logGroup)).then().statusCode(200);
    }

    private void deleteLogGroup() {
        logs("DeleteLogGroup", Map.of("logGroupName", logGroup)).then().statusCode(200);
    }

    private ValidatableResponse update(String template, String disableRollback) {
        return CfnRequests.cfn("UpdateStack", stackName)
                .formParam("TemplateBody", template)
                .formParam("DisableRollback", disableRollback)
                .when().post("/").then();
    }

    private ValidatableResponse rollbackStack() {
        return CfnRequests.cfn("RollbackStack", stackName).when().post("/").then();
    }

    /**
     * A name the template gives itself is checked before anything is updated, and one that is taken fails the whole
     * operation there. So the log group gets its name from another resource, and fails on it by itself.
     */
    private String template(String firstQueueName, int firstTimeout, boolean withTaken, int lastTimeout) {
        String taken = withTaken ? """
                "Name":{"Type":"AWS::SSM::Parameter","Properties":{"Type":"String","Value":"%s"}},
                "Taken":{"Type":"AWS::Logs::LogGroup","DependsOn":"First",
                  "Properties":{"LogGroupName":{"Fn::GetAtt":["Name","Value"]}}},
                """.formatted(logGroup) : "";
        return """
                {"Resources":{
                  "First":{"Type":"AWS::SQS::Queue","Properties":{"QueueName":"%s","VisibilityTimeout":%d}},
                  %s
                  "Last":{"Type":"AWS::SQS::Queue","DependsOn":"%s",
                    "Properties":{"QueueName":"%s","VisibilityTimeout":%d}}
                }}
                """.formatted(firstQueueName, firstTimeout, taken, withTaken ? "Taken" : "First", lastQueue,
                lastTimeout);
    }

    /** @param source what the zone of the file system is read from; its value is {@code zone} in each */
    private String fileSystemTemplate(String source, String zone, String childUrl, boolean withTaken) {
        boolean nested = source.endsWith("nested stack");
        boolean read = source.startsWith("parameter");
        String taken = withTaken ? """
                "Name":{"Type":"AWS::SSM::Parameter","Properties":{"Type":"String","Value":"%s"}},
                "Taken":{"Type":"AWS::Logs::LogGroup","DependsOn":"Zone",
                  "Properties":{"LogGroupName":{"Fn::GetAtt":["Name","Value"]}}},
                """.formatted(logGroup) : "";
        String value = nested ? "{\"Fn::GetAtt\":[\"Child\",\"Outputs.Zone\"]}" : "\"" + zone + "\"";
        String child = """
                "%s":{"Type":"AWS::CloudFormation::Stack","Properties":{"TemplateURL":"%s"}},
                """.formatted(read ? "Child" : "Zone", childUrl);
        return """
                {"Resources":{
                  %s %s %s
                  "Last":{"Type":"AWS::EFS::FileSystem","DependsOn":"%s",
                    "Properties":{"AvailabilityZoneName":{"Fn::GetAtt":["Zone","%s"]}}}
                }}
                """.formatted(nested ? child : "",
                read ? parameter(value) + "," : "", taken, withTaken ? "Taken" : "Zone", read ? "Value" : "Outputs.Zone");
    }

    private static String parameter(String value) {
        return """
                "Zone":{"Type":"AWS::SSM::Parameter","Properties":{"Type":"String","Value":%s}}""".formatted(value);
    }

    private static String zoneTemplate(String zone) {
        return """
                {"Resources":{%s},"Outputs":{"Zone":{"Value":{"Fn::GetAtt":["Zone","Value"]}}}}
                """.formatted(parameter("\"" + zone + "\""));
    }

    private static String withKey(String template, String keyProperties) {
        return withResource(template, "\"Key\":{\"Type\":\"AWS::KMS::Key\",\"Properties\":{%s}}"
                .formatted(keyProperties));
    }

    private static String withResource(String template, String resource) {
        return template.replace("{\"Resources\":{", "{\"Resources\":{" + resource + ",");
    }

    private static String parentTemplate(String childUrl) {
        return """
                {"Resources":{"Child":{"Type":"AWS::CloudFormation::Stack","Properties":{"TemplateURL":"%s"}}}}
                """.formatted(childUrl);
    }

    private static String keyDescription(String keyId) throws Exception {
        return RestAssuredJsonUtils.awsActionJson("TrentService", "DescribeKey", "{\"KeyId\":\"%s\"}".formatted(keyId))
                .path("KeyMetadata").path("Description").asString("");
    }
}
