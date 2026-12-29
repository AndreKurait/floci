package io.floci.aws.services.stepfunctions;

import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.sfn.SfnClient;
import software.amazon.awssdk.services.sfn.model.DescribeExecutionResponse;
import software.amazon.awssdk.services.sfn.model.ExecutionListItem;
import software.amazon.awssdk.services.sfn.model.ExecutionStatus;
import software.amazon.awssdk.services.sfn.model.HistoryEvent;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A child execution of a Distributed Map run has an ARN of its own, {@code execution:<state machine>/<label>:<name>},
 * and DescribeExecution, GetExecutionHistory and StopExecution check that ARN against the caller's policy as it is
 * given. A grant on the parent's executions does not reach a child, a grant on the child does not reach the parent's
 * executions, a deny on the child holds under an allow on everything, and an {@code aws:ResourceTag} condition reads
 * the tags of the state machine whose Map ran the child.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class StepFunctionsMapRunChildIamIntegrationTest {

    private static final String LABEL = "Fan";
    private static final String DEFINITION = """
            {"QueryLanguage":"JSONata","StartAt":"Fan","States":{"Fan":{"Type":"Map","Label":"Fan","End":true,
              "Items":[1,2],
              "ItemProcessor":{"ProcessorConfig":{"Mode":"DISTRIBUTED","ExecutionType":"STANDARD"},
                "StartAt":"Keep","States":{"Keep":{"Type":"Pass","End":true}}}}}}""";

    @RegisterExtension
    final TestAccount account = new TestAccount();

    @Test
    void aGrantOnTheLabelledExecutionArnReachesTheChildrenAndNotTheParentExecution() {
        Fixture fixture = fixture("data");
        SfnClient actor = user(allow("states:DescribeExecution", fixture.childPattern()));
        assertDoesNotThrow(() -> actor.describeExecution(request -> request.executionArn(fixture.child())));
        assertDenied(actor, fixture.parent());
    }

    @Test
    void aGrantOnTheStateMachinesOwnExecutionsDoesNotReachItsChildren() {
        Fixture fixture = fixture("data");
        SfnClient actor = user(allow("states:DescribeExecution", fixture.parentPattern()));
        assertDoesNotThrow(() -> actor.describeExecution(request -> request.executionArn(fixture.parent())));
        assertDenied(actor, fixture.child());
    }

    @Test
    void aDenyOnAChildHoldsUnderAnAllowOnEverything() {
        Fixture fixture = fixture("data");
        SfnClient actor = user(allow("states:*", "*"),
                statement("Deny", "states:DescribeExecution", fixture.child()));
        assertDenied(actor, fixture.child());
        assertDoesNotThrow(() -> actor.describeExecution(request -> request.executionArn(fixture.parent())));
        assertDoesNotThrow(() -> actor.describeExecution(request -> request.executionArn(fixture.otherChild())));
    }

    @Test
    void theHistoryAndTheStopOfAChildAreCheckedOnItsOwnArn() {
        Fixture fixture = fixture("data");
        SfnClient actor = user(allow("states:GetExecutionHistory", fixture.childPattern()),
                allow("states:StopExecution", fixture.parentPattern()));
        assertDoesNotThrow(() -> actor.getExecutionHistory(request -> request.executionArn(fixture.child())));
        assertAwsError("AccessDeniedException", 400,
                () -> actor.stopExecution(request -> request.executionArn(fixture.child())));
    }

    @Test
    void aResourceTagConditionReadsTheTagsOfTheStateMachineWhoseMapRanTheChild() {
        Fixture fixture = fixture("data");
        SfnClient dataActor = user(tagged("Allow", "data"));
        SfnClient webActor = user(tagged("Allow", "web"));
        assertDoesNotThrow(() -> dataActor.describeExecution(request -> request.executionArn(fixture.child())));
        assertDenied(webActor, fixture.child());
    }

    @Test
    void aResourceTagDenyOfTheStateMachineTagsRefusesItsChildren() {
        Fixture fixture = fixture("data");
        SfnClient actor = user(allow("states:*", "*"), tagged("Deny", "data"));
        assertDenied(actor, fixture.child());
        assertDenied(actor, fixture.parent());
    }

    private static String allow(String action, String resource) {
        return statement("Allow", action, resource);
    }

    private static String tagged(String effect, String team) {
        return """
                {"Effect":"%s","Action":"states:DescribeExecution","Resource":"*",
                  "Condition":{"StringEquals":{"aws:ResourceTag/team":"%s"}}}""".formatted(effect, team);
    }

    private static void assertDenied(SfnClient actor, String executionArn) {
        assertAwsError("AccessDeniedException", 400,
                () -> actor.describeExecution(request -> request.executionArn(executionArn)));
    }

    /** A client of a user with the statements alone. */
    private SfnClient user(String... statements) {
        return account.userClient(SfnClient.builder(), policyOf(String.join(",", statements)));
    }

    private Fixture fixture(String team) {
        String role = account.role(IamTestPolicies.trustService("states.amazonaws.com"),
                IamTestPolicies.allow("[\"states:StartExecution\",\"states:DescribeExecution\"]", "*")).arn();
        SfnClient admin = account.client(SfnClient.builder());
        String machine = admin.createStateMachine(request -> request.name("map-child").roleArn(role)
                .definition(DEFINITION).tags(tag -> tag.key("team").value(team))).stateMachineArn();
        String parent = admin.startExecution(request -> request.stateMachineArn(machine)).executionArn();
        await("the parent execution to finish").atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(50))
                .until(() -> admin.describeExecution(request -> request.executionArn(parent)).status()
                        != ExecutionStatus.RUNNING);
        DescribeExecutionResponse finished = admin.describeExecution(request -> request.executionArn(parent));
        assertEquals(ExecutionStatus.SUCCEEDED, finished.status(), "cause: " + finished.cause());
        String run = admin.getExecutionHistory(request -> request.executionArn(parent)).events().stream()
                .map(HistoryEvent::mapRunStartedEventDetails)
                .filter(details -> details != null)
                .findFirst().orElseThrow().mapRunArn();
        List<ExecutionListItem> children = admin.listExecutions(request -> request.mapRunArn(run)).executions();
        assertEquals(2, children.size());
        String child = children.get(0).executionArn();
        String otherChild = children.get(1).executionArn();
        String executionPrefix = machine.replace(":stateMachine:", ":execution:");
        assertTrue(child.startsWith(executionPrefix + "/" + LABEL + ":"), "unexpected child ARN: " + child);
        assertFalse(parent.startsWith(executionPrefix + "/"), "unexpected parent ARN: " + parent);
        return new Fixture(parent, child, otherChild, executionPrefix + "/" + LABEL + ":*", executionPrefix + ":*");
    }

    private record Fixture(String parent, String child, String otherChild, String childPattern,
                           String parentPattern) {
    }
}
