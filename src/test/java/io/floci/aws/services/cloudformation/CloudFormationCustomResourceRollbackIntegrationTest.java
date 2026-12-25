package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.XmlParser;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.CfnRequests.physicalIdUnauthenticated;
import static io.floci.aws.testing.CfnStackWaits.awaitStatus;
import static io.floci.aws.testing.QueryRequests.postUnsignedQuery;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;

/**
 * A stack update that changes a custom resource and then fails on a later resource rolls the custom
 * resource back the way CloudFormation does: the handler is sent a second {@code Update} carrying
 * the old properties, so it can undo what the first one applied. A committed update whose handler
 * answered a new PhysicalResourceId replaced the resource, and its cleanup phase sends the old id a
 * {@code Delete}.
 *
 * <p>The ServiceToken Lambda is mocked, as in {@code CloudFormationCustomResourceStackIdIntegrationTest},
 * so no Docker is needed. The mock answers like a real handler, by a PUT of its result to the
 * event's {@code ResponseURL}.
 */
@QuarkusTest
class CloudFormationCustomResourceRollbackIntegrationTest {

    private static final String SERVICE_TOKEN =
            "arn:aws:lambda:us-east-1:000000000000:function:rollback-probe";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private CustomResourceProbe probe;

    @InjectMock
    LambdaService lambdaService;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void stubHandler() {
        probe = CustomResourceProbe.stub(lambdaService, SERVICE_TOKEN, "rollback-probe");
    }

    @Test
    void laterFailureSendsTheCustomResourceItsOldPropertiesBack() {
        String stackName = "cr-rollback-" + Long.toString(System.nanoTime(), 36);
        String stackId = createStack(stackName, template("1", false));
        awaitStatus(stackId, "CREATE_COMPLETE");
        String physicalId = physicalIdUnauthenticated(stackName, "Probe");

        updateStack(stackName, template("2", true));
        awaitStatus(stackId, "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(List.of("Create:1", "Update:2", "Update:1"), requests());
        assertProperties(probe.events().get(0), "1", null);
        assertProperties(probe.events().get(1), "2", "1");
        assertProperties(probe.events().get(2), "1", "2");
        assertEquals(physicalId, probe.events().get(2).get("PhysicalResourceId").asString());
        assertEquals(physicalId, physicalIdUnauthenticated(stackName, "Probe"));
        assertFalse(describeStackEvents(stackId).contains("Rollback is not implemented"));
    }

    @Test
    void handlerThatFailsTheRollbackLeavesTheStackUpdateRollbackFailed() {
        failOn("Update:1", "cannot restore revision 1");
        String stackName = "cr-rollback-failed-" + Long.toString(System.nanoTime(), 36);
        String stackId = createStack(stackName, template("1", false));
        awaitStatus(stackId, "CREATE_COMPLETE");

        updateStack(stackName, template("2", true));
        awaitStatus(stackId, "UPDATE_ROLLBACK_FAILED");

        assertEquals(List.of("Create:1", "Update:2", "Update:1"), requests());
        List<Map<String, String>> probeFailures = XmlParser.extractGroups(describeStackEvents(stackId), "member")
                .stream()
                .filter(e -> "Probe".equals(e.get("LogicalResourceId")))
                .filter(e -> "UPDATE_FAILED".equals(e.get("ResourceStatus")))
                .toList();
        assertEquals(1, probeFailures.size(), probeFailures.toString());
        String reason = probeFailures.get(0).get("ResourceStatusReason");
        assertTrue(reason.contains("cannot restore revision 1"), reason);
    }

    @Test
    void customResourceWhoseOwnUpdateFailsIsSentItsOldPropertiesBack() {
        failOn("Update:3", "forced failure for Update v3");
        String stackName = "cr-own-update-failed-" + Long.toString(System.nanoTime(), 36);
        String stackId = createStack(stackName, template("1", false));
        awaitStatus(stackId, "CREATE_COMPLETE");
        String physicalId = physicalIdUnauthenticated(stackName, "Probe");

        updateStack(stackName, template("3", false));
        awaitStatus(stackId, "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(List.of("Create:1", "Update:3", "Update:1"), requests());
        assertProperties(probe.events().get(0), "1", null);
        assertProperties(probe.events().get(1), "3", "1");
        assertProperties(probe.events().get(2), "1", "3");
        assertEquals(physicalId, probe.events().get(2).get("PhysicalResourceId").asString());
        assertEquals(physicalId, physicalIdUnauthenticated(stackName, "Probe"));
        List<String> probeStatuses = XmlParser.extractGroups(describeStackEvents(stackId), "member")
                .reversed()
                .stream()
                .filter(e -> "Probe".equals(e.get("LogicalResourceId")))
                .map(e -> e.get("ResourceStatus"))
                .toList();
        assertEquals(List.of("UPDATE_FAILED", "UPDATE_IN_PROGRESS", "UPDATE_COMPLETE"),
                probeStatuses.subList(probeStatuses.size() - 3, probeStatuses.size()));
    }

    @Test
    void deleteAfterAFailedRollbackSendsTheOldProperties() {
        failOn("Update:1", "cannot restore revision 1");
        String stackName = "cr-delete-after-failed-" + Long.toString(System.nanoTime(), 36);
        String stackId = createStack(stackName, template("1", false));
        awaitStatus(stackId, "CREATE_COMPLETE");
        String physicalId = physicalIdUnauthenticated(stackName, "Probe");
        updateStack(stackName, template("2", true));
        awaitStatus(stackId, "UPDATE_ROLLBACK_FAILED");

        deleteStack(stackName);
        awaitStatus(stackId, "DELETE_COMPLETE");

        assertEquals(List.of("Create:1", "Update:2", "Update:1", "Delete:1"), requests());
        assertProperties(probe.events().get(3), "1", null);
        assertEquals(physicalId, probe.events().get(3).get("PhysicalResourceId").asString());
    }

    @Test
    void committedReplacementSendsTheReplacedIdADeleteInTheCleanupPhase() {
        probe.physicalId(event -> "probe-" + event.get("ResourceProperties").get("Revision").asString());
        String stackName = "cr-replaced-" + Long.toString(System.nanoTime(), 36);
        String stackId = createStack(stackName, template("1", false));
        awaitStatus(stackId, "CREATE_COMPLETE");

        updateStack(stackName, template("2", false));
        awaitStatus(stackId, "UPDATE_COMPLETE");

        assertEquals(List.of("Create:1", "Update:2", "Delete:1"), requests());
        JsonNode delete = probe.events().get(2);
        assertProperties(delete, "1", null);
        assertEquals("probe-1", delete.get("PhysicalResourceId").asString());
        assertEquals(stackId, delete.get("StackId").asString());
        assertEquals("probe-2", physicalIdUnauthenticated(stackName, "Probe"));
        String events = describeStackEvents(stackId);
        assertTrue(events.contains("UPDATE_COMPLETE_CLEANUP_IN_PROGRESS"), events);
        List<String> probeEvents = probeEvents(stackId);
        assertEquals(List.of("UPDATE_IN_PROGRESS:probe-1", "UPDATE_COMPLETE:probe-2",
                "DELETE_IN_PROGRESS:probe-1", "DELETE_COMPLETE:probe-1"),
                probeEvents.subList(probeEvents.size() - 4, probeEvents.size()));
    }

    @Test
    void replacedIdWhoseDeleteFailsDoesNotFailTheUpdate() {
        probe.physicalId(event -> "probe-" + event.get("ResourceProperties").get("Revision").asString());
        failOn("Delete:1", "still in use");
        String stackName = "cr-replaced-failed-" + Long.toString(System.nanoTime(), 36);
        String stackId = createStack(stackName, template("1", false));
        awaitStatus(stackId, "CREATE_COMPLETE");

        updateStack(stackName, template("2", false));
        awaitStatus(stackId, "UPDATE_COMPLETE");

        assertEquals(List.of("Create:1", "Update:2", "Delete:1", "Delete:1", "Delete:1"), requests());
        List<Map<String, String>> failures = XmlParser.extractGroups(describeStackEvents(stackId), "member")
                .stream()
                .filter(e -> "Probe".equals(e.get("LogicalResourceId")))
                .filter(e -> "DELETE_FAILED".equals(e.get("ResourceStatus")))
                .toList();
        assertEquals(1, failures.size(), failures.toString());
        assertEquals("probe-1", failures.get(0).get("PhysicalResourceId"));
        assertTrue(failures.get(0).get("ResourceStatusReason").contains("still in use"), failures.toString());
        assertEquals("probe-2", physicalIdUnauthenticated(stackName, "Probe"));
    }

    @Test
    void aDeleteTheHandlerFailsLeavesTheResourceForAnotherDelete() {
        failOn("Delete:1", "still in use");
        String stackName = "cr-delete-failed-" + Long.toString(System.nanoTime(), 36);
        String stackId = createStack(stackName, template("1", false));
        awaitStatus(stackId, "CREATE_COMPLETE");

        deleteStack(stackName);
        awaitStatus(stackId, "DELETE_FAILED");
        assertDeleteFailed(stackId, "still in use");

        failOn("none", null);
        deleteStack(stackName);
        awaitStatus(stackId, "DELETE_COMPLETE");
        assertEquals(List.of("Create:1", "Delete:1", "Delete:1"), requests());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aDeleteWhoseFunctionIsGoneLeavesTheResource(boolean comesBack) {
        String stackName = "cr-function-gone-" + Long.toString(System.nanoTime(), 36);
        String stackId = createStack(stackName, template("1", false));
        awaitStatus(stackId, "CREATE_COMPLETE");
        doThrow(new AwsException("ResourceNotFoundException", "Function not found: " + SERVICE_TOKEN, 404))
                .when(lambdaService).invokeEvent(any(), eq(SERVICE_TOKEN), any());

        deleteStack(stackName);
        awaitStatus(stackId, "DELETE_FAILED");
        assertDeleteFailed(stackId, "Function not found");

        if (comesBack) {
            stubHandler();
            deleteStack(stackName);
        } else {
            postUnsignedQuery(Map.of("Action", "DeleteStack", "StackName", stackName,
                    "RetainResources.member.1", "Probe"));
        }
        awaitStatus(stackId, "DELETE_COMPLETE");
        assertEquals(comesBack ? List.of("Delete:1") : List.of("Create:1"), requests());
    }

    @Test
    void anUpdateThatTakesAResourceOutCompletesAndKeepsWhatItsHandlerDoesNotDelete() {
        failOn("Delete:1", "still in use");
        String stackName = "cr-taken-out-" + Long.toString(System.nanoTime(), 36);
        String stackId = createStack(stackName, template("1", false));
        awaitStatus(stackId, "CREATE_COMPLETE");

        updateStack(stackName, "{\"Resources\": {\"Kept\": {\"Type\": \"AWS::SQS::Queue\"}}}");
        awaitStatus(stackId, "UPDATE_COMPLETE");

        assertDeleteFailed(stackId, "still in use");
        assertEquals("rollback-probe", physicalIdUnauthenticated(stackName, "Probe"));
        assertEquals(List.of("Create:1", "Delete:1", "Delete:1"), requests());
    }

    @Test
    void aNewNestedStackWhoseCustomResourceStaysDoesNotFailTheRollback() {
        failOn("Delete:1", "still in use");
        String suffix = Long.toString(System.nanoTime(), 36);
        String url = "/cr-nested-stays-" + suffix + "/child.json";
        given().when().put("/cr-nested-stays-" + suffix).then().statusCode(200);
        given().contentType("application/json").body(template("1", false)).when().put(url).then().statusCode(200);
        String kept = "\"Kept\": {\"Type\": \"AWS::SQS::Queue\"}";
        String stackName = "cr-nested-stays-" + suffix;
        String stackId = createStack(stackName, "{\"Resources\": {" + kept + "}}");
        awaitStatus(stackId, "CREATE_COMPLETE");

        updateStack(stackName, "{\"Resources\": {" + kept + ", \"Child\": {\"Type\": \"AWS::CloudFormation::Stack\", "
                + "\"Properties\": {\"TemplateURL\": \"http://localhost" + url + "\"}}, "
                + "\"Bad\": {\"Type\": \"AWS::S3::Bucket\", \"DependsOn\": \"Child\", "
                + "\"Properties\": {\"BucketName\": \"bad/name\"}}}}");
        awaitStatus(stackId, "UPDATE_ROLLBACK_COMPLETE");

        Map<String, String> stays = deleteFailed(stackId, "Child");
        assertTrue(stays.get("ResourceStatusReason").contains("[Probe]"), stays.toString());
        String childId = stays.get("PhysicalResourceId");
        assertDeleteFailed(childId, "still in use");
        assertEquals(List.of("Create:1", "Delete:1"), requests());

        failOn("none", null);
        deleteStack(childId);
        awaitStatus(childId, "DELETE_COMPLETE");
    }

    /** CloudFormation deletes what a failed update added or replaced once the stack is rolled back. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aNewResourceWhoseDeleteFailsDoesNotFailTheRollback(boolean added) {
        probe.physicalId(event -> "probe-" + event.get("ResourceProperties").get("Revision").asString());
        failOn("Delete:2", "still in use");
        String stackName = "cr-new-stays-" + Long.toString(System.nanoTime(), 36);
        String stackId = createStack(stackName, added
                ? "{\"Resources\": {\"Kept\": {\"Type\": \"AWS::SQS::Queue\"}}}" : template("1", false));
        awaitStatus(stackId, "CREATE_COMPLETE");

        updateStack(stackName, template("2", true));
        awaitStatus(stackId, "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(added ? List.of("Create:2", "Delete:2") : List.of("Create:1", "Update:2", "Delete:2"), requests());
        assertDeleteFailed(stackId, "still in use");
        if (!added) {
            assertEquals("probe-1", physicalIdUnauthenticated(stackName, "Probe"));
        }
    }

    private static void assertDeleteFailed(String stackId, String reason) {
        Map<String, String> event = deleteFailed(stackId, "Probe");
        assertTrue(event.get("ResourceStatusReason").contains(reason), event.toString());
    }

    private static Map<String, String> deleteFailed(String stackId, String logicalId) {
        List<Map<String, String>> events = XmlParser.extractGroups(describeStackEvents(stackId), "member").stream()
                .filter(e -> logicalId.equals(e.get("LogicalResourceId")))
                .filter(e -> "DELETE_FAILED".equals(e.get("ResourceStatus"))).toList();
        assertEquals(1, events.size(), events.toString());
        return events.getFirst();
    }

    /** The Probe's stack events, oldest first, as their ResourceStatus and PhysicalResourceId. */
    private static List<String> probeEvents(String stackId) {
        return XmlParser.extractGroups(describeStackEvents(stackId), "member")
                .reversed()
                .stream()
                .filter(e -> "Probe".equals(e.get("LogicalResourceId")))
                .map(e -> e.get("ResourceStatus") + ":" + e.get("PhysicalResourceId"))
                .toList();
    }

    /**
     * Asserts the request's complete ResourceProperties, and its OldResourceProperties or, when
     * {@code oldRevision} is null, that it carries none.
     */
    private void assertProperties(JsonNode event, String revision, String oldRevision) {
        assertEquals(properties(revision), event.get("ResourceProperties"), event.toString());
        if (oldRevision == null) {
            assertFalse(event.has("OldResourceProperties"), event.toString());
        } else {
            assertEquals(properties(oldRevision), event.get("OldResourceProperties"), event.toString());
        }
    }

    private ObjectNode properties(String revision) {
        ObjectNode properties = mapper.createObjectNode();
        properties.put("ServiceToken", SERVICE_TOKEN);
        properties.put("Revision", revision);
        return properties;
    }

    private void failOn(String request, String reason) {
        probe.failOn(event -> request(event).equals(request), reason);
    }

    private static String template(String revision, boolean withFailingBucket) {
        String failingBucket = withFailingBucket
                ? """
                  ,
                  "Bad": {
                    "Type": "AWS::S3::Bucket",
                    "DependsOn": "Probe",
                    "Properties": {"BucketName": "bad/name"}
                  }
                  """
                : "";
        return """
                {
                  "Resources": {
                    "Probe": {
                      "Type": "Custom::RollbackProbe",
                      "Properties": {
                        "ServiceToken": "%s",
                        "Revision": "%s"
                      }
                    }%s
                  }
                }
                """.formatted(SERVICE_TOKEN, revision, failingBucket);
    }

    /** Each request the handler saw, as its RequestType and the Revision it was asked to apply. */
    private List<String> requests() {
        return probe.events().stream().map(CloudFormationCustomResourceRollbackIntegrationTest::request).toList();
    }

    private static String request(JsonNode event) {
        return event.get("RequestType").asString() + ":" + event.get("ResourceProperties").get("Revision").asString();
    }

    private static String createStack(String stackName, String template) {
        String xml = postUnsignedQuery(Map.of(
                "Action", "CreateStack", "StackName", stackName, "TemplateBody", template));
        return XmlParser.extractFirst(xml, "StackId", null);
    }

    private static void updateStack(String stackName, String template) {
        postUnsignedQuery(Map.of("Action", "UpdateStack", "StackName", stackName, "TemplateBody", template));
    }

    private static void deleteStack(String stackName) {
        postUnsignedQuery(Map.of("Action", "DeleteStack", "StackName", stackName));
    }

    private static String describeStackEvents(String stackId) {
        return postUnsignedQuery(Map.of("Action", "DescribeStackEvents", "StackName", stackId));
    }
}
