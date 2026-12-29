package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Operation tokens belong to stored events, including resource progress and historical events. */
@QuarkusTest
@Timeout(90)
class CloudFormationEventRequestTokenSdkTest {
    private static final String STACK = "event-token";
    private static final String GROUP = "/event-token";

    @RegisterExtension
    final TestAccount account = new TestAccount();
    private final CloudFormationClient cfn = account.client(CloudFormationClient.builder());
    private final CloudWatchLogsClient logs = account.client(CloudWatchLogsClient.builder());
    private final Set<StackEvent> seen = new HashSet<>();
    private String stackId;

    @Test
    void createUpdateAndDeleteKeepEachOperationsTokenOnStackAndResourceEvents() {
        assertGroupAndToken(create("create-token", template(7), "CREATE_COMPLETE"), "create-token");

        cfn.updateStack(request -> request.stackName(stackId).templateBody(template(14))
                .clientRequestToken("update-token"));
        assertGroupAndToken(settled("UPDATE_COMPLETE"), "update-token");

        cfn.deleteStack(request -> request.stackName(stackId).clientRequestToken("delete-token"));
        // The name goes last, after the operation's last event.
        await().untilAsserted(() -> AwsSdkErrors.assertAwsError("ValidationError", 400,
                "Stack with id " + STACK + " does not exist",
                () -> cfn.describeStacks(request -> request.stackName(STACK))));
        assertGroupAndToken(settled("DELETE_COMPLETE"), "delete-token");
        assertTrue(logs.describeLogGroups().logGroups().isEmpty());
    }

    @Test
    void changeSetClientTokenIsSeparateFromTheExecutionRequestToken() {
        stackId = cfn.createChangeSet(request -> request.stackName(STACK).changeSetName("initial")
                .changeSetType("CREATE").clientToken("change-set-token").templateBody(template(7))).stackId();
        assertCreated("initial");
        assertToken(newEvents(), null);

        cfn.executeChangeSet(request -> request.stackName(stackId).changeSetName("initial")
                .clientRequestToken("execute-create-token"));
        assertToken(settled("CREATE_COMPLETE"), "execute-create-token");

        cfn.createChangeSet(request -> request.stackName(stackId).changeSetName("next").changeSetType("UPDATE")
                .clientToken("next-change-set-token").templateBody(template(14)));
        assertCreated("next");
        newEvents();
        cfn.executeChangeSet(request -> request.stackName(stackId).changeSetName("next")
                .clientRequestToken("execute-update-token"));
        assertToken(settled("UPDATE_COMPLETE"), "execute-update-token");
    }

    @Test
    void failedCreateAndRollbackEventsKeepTheCreateToken() {
        List<StackEvent> events = create("failed-create-token", """
                {"Resources":{"MissingGroupStream":{"Type":"AWS::Logs::LogStream",
                "Properties":{"LogGroupName":"/missing","LogStreamName":"stream"}}}}
                """, "ROLLBACK_COMPLETE");
        assertToken(events, "failed-create-token");
        assertTrue(events.stream().anyMatch(event -> "MissingGroupStream".equals(event.logicalResourceId())
                && "CREATE_FAILED".equals(event.resourceStatusAsString())));
        assertTrue(events.stream().anyMatch(event ->
                "ROLLBACK_IN_PROGRESS".equals(event.resourceStatusAsString())));
    }

    @Test
    void anUpdateWithoutATokenDoesNotReuseThePreviousOperationsToken() {
        assertToken(create("previous-token", template(7), "CREATE_COMPLETE"), "previous-token");
        // A form request proves the optional token was omitted, without SDK token generation.
        CfnRequests.cfn("UpdateStack", stackId)
                .header("Authorization", EnforcementFixtures.auth(account.id(), "cloudformation"))
                .formParam("TemplateBody", template(14)).when().post("/").then().statusCode(200);
        assertToken(settled("UPDATE_COMPLETE"), null);
    }

    private static String template(int retention) {
        return """
                {"Resources":{"Group":{"Type":"AWS::Logs::LogGroup",
                "Properties":{"LogGroupName":"%s","RetentionInDays":%d}}}}
                """.formatted(GROUP, retention);
    }

    private List<StackEvent> create(String token, String template, String expected) {
        stackId = cfn.createStack(request -> request.stackName(STACK).templateBody(template)
                .clientRequestToken(token)).stackId();
        // Floci's existing internal change-set placeholder precedes the create operation.
        return settled(expected).stream()
                .filter(event -> !"REVIEW_IN_PROGRESS".equals(event.resourceStatusAsString())).toList();
    }

    private void assertCreated(String changeSet) {
        assertEquals("CREATE_COMPLETE", cfn.describeChangeSet(request -> request.stackName(stackId)
                .changeSetName(changeSet)).statusAsString());
    }

    /** The events of the operation that ends in {@code status}. */
    private List<StackEvent> settled(String status) {
        CfnStackWaits.awaitStatus(cfn, stackId, status);
        List<StackEvent> events = newEvents();
        assertTrue(events.stream().anyMatch(event -> stackId.equals(event.physicalResourceId())
                && "AWS::CloudFormation::Stack".equals(event.resourceType())
                && status.equals(event.resourceStatusAsString())), events.toString());
        return events;
    }

    /** The events since the last call; those before it are still there as they were, each under an id of its own. */
    private List<StackEvent> newEvents() {
        List<StackEvent> events = cfn.describeStackEventsPaginator(request -> request.stackName(stackId))
                .stackEvents().stream().toList();
        assertEquals(events.size(), events.stream().map(StackEvent::eventId).collect(Collectors.toSet()).size(),
                "Duplicate event ids");
        assertTrue(events.containsAll(seen), "Historical event changed");
        List<StackEvent> added = events.stream().filter(event -> !seen.contains(event)).toList();
        seen.addAll(events);
        return added;
    }

    private static void assertGroupAndToken(List<StackEvent> events, String expected) {
        assertToken(events, expected);
        assertTrue(events.stream().anyMatch(event -> "Group".equals(event.logicalResourceId())));
    }

    private static void assertToken(List<StackEvent> events, String expected) {
        assertFalse(events.isEmpty());
        for (StackEvent event : events) {
            assertEquals(expected, event.clientRequestToken(), event.toString());
        }
    }
}
