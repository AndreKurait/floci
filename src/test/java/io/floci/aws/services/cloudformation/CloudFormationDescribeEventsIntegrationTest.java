package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.ChangeSetType;
import software.amazon.awssdk.services.cloudformation.model.CloudFormationException;
import software.amazon.awssdk.services.cloudformation.model.CreateStackResponse;
import software.amazon.awssdk.services.cloudformation.model.DescribeEventsRequest;
import software.amazon.awssdk.services.cloudformation.model.DescribeEventsResponse;
import software.amazon.awssdk.services.cloudformation.model.OperationEntry;
import software.amazon.awssdk.services.cloudformation.model.OperationEvent;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DescribeEvents reports a stack's operations with their events, one operation, or the creation of one change set, and
 * CreateStack, UpdateStack and DescribeStacks name the operations, as recorded on AWS.
 */
@QuarkusTest
class CloudFormationDescribeEventsIntegrationTest {

    private static final String PARAMETER = """
            {"Resources": {"P": {"Type": "AWS::SSM::Parameter", "Properties": {"Type": "String", "Value": "%s"}}}}""";

    @RegisterExtension
    final CfnTestStack fixture = new CfnTestStack("cfn-events");

    private CloudFormationClient cfn;
    private String name;
    private String stackId;

    @BeforeEach
    void setUp() {
        cfn = fixture.client(CloudFormationClient.builder());
        name = fixture.name();
    }

    @AfterEach
    void tearDown() {
        if (stackId != null) {
            CfnStackWaits.deleteStack(cfn, stackId);
        }
    }

    @Test
    void aCreateAndAnUpdateAreOperationsTheirAnswersName() {
        String created = create(PARAMETER.formatted("one"));
        Stack stack = CfnStackWaits.awaitStatus(cfn, name, "CREATE_COMPLETE");
        assertEquals(List.of("CREATE_STACK " + created), lastOperations(stack));

        List<OperationEvent> create = events(request -> request.operationId(created));
        assertEquals(List.of("STACK_EVENT SUCCEEDED", "PROGRESS CREATE_COMPLETE", "PROGRESS CREATE_COMPLETE",
                        "PROGRESS CREATE_IN_PROGRESS", "PROGRESS CREATE_IN_PROGRESS", "STACK_EVENT IN_PROGRESS"),
                create.stream().map(CloudFormationDescribeEventsIntegrationTest::kind).toList());
        OperationEvent end = create.getFirst();
        assertEquals("CREATE_STACK", end.operationTypeAsString());
        assertEquals(end.endTime(), end.timestamp());
        assertNull(create.getLast().endTime());
        assertEquals(create.getLast().startTime(), end.startTime());
        OperationEvent parameter = create.get(2);
        assertEquals("P", parameter.logicalResourceId());
        assertNull(parameter.operationTypeAsString());
        assertNotEquals("", parameter.physicalResourceId());
        assertEquals("", create.get(3).physicalResourceId(), "AWS answers an empty id before the resource has one");
        assertEquals(create, events(request -> request.stackName(stackId).operationId(created)));

        String updated = cfn.updateStack(request -> request.stackName(name).templateBody(PARAMETER.formatted("two")))
                .operationId();
        Stack after = CfnStackWaits.awaitStatus(cfn, name, "UPDATE_COMPLETE");
        assertNotEquals(created, updated);
        assertEquals(List.of("UPDATE_STACK " + updated), lastOperations(after));
        assertEquals(List.of("UPDATE_STACK " + updated), cfn.listStacks().stackSummaries().stream()
                .filter(summary -> summary.stackId().equals(stackId))
                .flatMap(summary -> summary.lastOperations().stream())
                .map(CloudFormationDescribeEventsIntegrationTest::entry).toList());

        List<OperationEvent> all = events(request -> request.stackName(name));
        assertEquals(create, all.subList(all.size() - create.size(), all.size()));
        assertTrue(all.subList(0, all.size() - create.size()).stream()
                .allMatch(event -> updated.equals(event.operationId())));
        List<Instant> times = all.stream().map(OperationEvent::timestamp).toList();
        assertEquals(times.stream().sorted(Comparator.reverseOrder()).toList(), times);
        assertEquals(List.of(), events(request -> request.stackName(name).filters(f -> f.failedEvents(true))));
        assertEquals(all, events(request -> request.stackName(name).filters(f -> f.failedEvents(false))));
        assertEquals(all.stream().map(OperationEvent::operationId).filter(updated::equals).count() - 2,
                cfn.describeStackEvents(request -> request.stackName(name)).stackEvents().stream()
                        .filter(event -> updated.equals(event.operationId())).count(),
                "DescribeStackEvents has the operation's events without its start and end");
    }

    @Test
    void aFailedCreateIsRolledBackInAnOperationOfItsOwn() {
        String created = create(PARAMETER.formatted("one")
                .replace("\"one\"}}", "\"one\"}}" + CfnStackWaits.failingResourceAfter("P")));
        Stack stack = CfnStackWaits.awaitStatus(cfn, name, "ROLLBACK_COMPLETE");

        List<String> last = lastOperations(stack);
        assertEquals("CREATE_STACK " + created, last.getLast());
        assertEquals(2, last.size());
        assertTrue(last.getFirst().startsWith("ROLLBACK "), last.toString());
        List<OperationEvent> failed = events(request -> request.stackName(name).filters(f -> f.failedEvents(true)));
        assertEquals(List.of("PROVISIONING_ERROR CREATE_FAILED Later"),
                failed.stream().map(event -> kind(event) + " " + event.logicalResourceId()).toList());
        assertEquals(created, failed.getFirst().operationId());
        assertNotNull(failed.getFirst().resourceStatusReason());
        assertEquals("STACK_EVENT FAILED", kind(events(request -> request.operationId(created)).getFirst()));
    }

    @Test
    void aRollbackThatIsAskedForIsAnOperationItsAnswerNames() {
        create(PARAMETER.formatted("one"));
        CfnStackWaits.awaitStatus(cfn, name, "CREATE_COMPLETE");
        String updated = cfn.updateStack(request -> request.stackName(name).disableRollback(true)
                .templateBody(PARAMETER.formatted("two").replace("\"two\"}}", "\"two\"}}"
                        + CfnStackWaits.failingResourceAfter("P")))).operationId();
        Stack failed = CfnStackWaits.awaitStatus(cfn, name, "UPDATE_FAILED");
        assertEquals(List.of("UPDATE_STACK " + updated), lastOperations(failed));

        String rollback = cfn.rollbackStack(request -> request.stackName(name)).operationId();
        Stack back = CfnStackWaits.awaitStatus(cfn, name, "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(List.of("ROLLBACK " + rollback, "UPDATE_STACK " + updated), lastOperations(back));
        assertEquals("STACK_EVENT FAILED", kind(events(request -> request.operationId(updated)).getFirst()));
        assertEquals("STACK_EVENT SUCCEEDED", kind(events(request -> request.operationId(rollback)).getFirst()));
    }

    @Test
    void aChangeSetsCreationIsReadWithTheChangeSetAlone() {
        String arn = cfn.createChangeSet(request -> request.stackName(name).changeSetName("first")
                .changeSetType(ChangeSetType.CREATE).templateBody(PARAMETER.formatted("one"))).id();

        List<OperationEvent> creation = events(request -> request.changeSetName(arn));
        assertEquals(List.of("STACK_EVENT SUCCEEDED CREATE_CHANGESET", "STACK_EVENT IN_PROGRESS CREATE_CHANGESET"),
                creation.stream().map(event -> kind(event) + " " + event.operationTypeAsString()).toList());
        assertEquals(creation, events(request -> request.changeSetName("first").stackName(name)));
        assertEquals(creation, events(request -> request.operationId(creation.getFirst().operationId())));
        assertEquals(List.of(), events(request -> request.stackName(name)));
        assertTrue(cfn.describeStacks(request -> request.stackName(name)).stacks().getFirst().lastOperations().isEmpty());
        assertEquals("StackName must be specified if ChangeSetName is not specified as an ARN.",
                refusal(() -> cfn.describeEvents(request -> request.changeSetName("first"))));
        cfn.deleteStack(request -> request.stackName(name));
    }

    @Test
    void whatNamesNoOperationOfTheStackIsRefused() {
        assertEquals("One of ChangeSetName, OperationId or StackName must be specified.",
                refusal(() -> cfn.describeEvents(request -> { })));
        assertEquals("Stack: " + name + " does not exist",
                refusal(() -> cfn.describeEvents(request -> request.stackName(name))));
        String created = create(PARAMETER.formatted("one"));
        CfnStackWaits.awaitStatus(cfn, name, "CREATE_COMPLETE");
        String other = name + "-other";
        String foreign = cfn.createStack(request -> request.stackName(other).templateBody(PARAMETER.formatted("two")))
                .operationId();
        try {
            assertEquals("Operation ID does not exist for Stack.",
                    refusal(() -> cfn.describeEvents(request -> request.stackName(name).operationId(foreign))));
        } finally {
            CfnStackWaits.deleteStack(cfn, other);
        }

        CfnStackWaits.deleteStack(cfn, stackId);
        assertEquals("Stack: " + name + " does not exist",
                refusal(() -> cfn.describeEvents(request -> request.stackName(name))));
        List<OperationEvent> deleted = events(request -> request.stackName(stackId));
        assertEquals(List.of("DELETE_STACK", "CREATE_STACK"), deleted.stream()
                .filter(event -> "SUCCEEDED".equals(event.operationStatusAsString()))
                .map(OperationEvent::operationTypeAsString).toList());
        assertEquals(created, deleted.getLast().operationId());
    }

    @Test
    void aLongOperationIsReadPageByPage() {
        String resources = IntStream.range(0, 60).mapToObj(i -> "\"P" + i
                + "\": {\"Type\": \"AWS::SSM::Parameter\", \"Properties\": {\"Type\": \"String\", \"Value\": \"x\"}}")
                .collect(Collectors.joining(","));
        String created = create("{\"Resources\": {" + resources + "}}");
        CfnStackWaits.awaitStatus(cfn, name, "CREATE_COMPLETE");

        DescribeEventsResponse first = cfn.describeEvents(request -> request.operationId(created));
        assertEquals(100, first.operationEvents().size());
        assertNotNull(first.nextToken());
        List<OperationEvent> all = events(request -> request.operationId(created));
        assertEquals(all.size(), all.stream().map(OperationEvent::eventId).distinct().count());
        assertEquals("STACK_EVENT IN_PROGRESS", kind(all.getLast()));
        assertTrue(all.size() > 120, "60 resources begin and complete: " + all.size());
    }

    private String create(String template) {
        CreateStackResponse created = cfn.createStack(request -> request.stackName(name).templateBody(template));
        stackId = created.stackId();
        return created.operationId();
    }

    private List<OperationEvent> events(Consumer<DescribeEventsRequest.Builder> selector) {
        List<OperationEvent> events = new ArrayList<>();
        String token = null;
        do {
            String next = token;
            DescribeEventsResponse page = cfn.describeEvents(request -> {
                selector.accept(request);
                request.nextToken(next);
            });
            events.addAll(page.operationEvents());
            token = page.nextToken();
        } while (token != null);
        return events;
    }

    private static String kind(OperationEvent event) {
        return event.eventTypeAsString() + " " + (event.operationStatusAsString() != null
                ? event.operationStatusAsString() : event.resourceStatusAsString());
    }

    private static List<String> lastOperations(Stack stack) {
        return stack.lastOperations().stream().map(CloudFormationDescribeEventsIntegrationTest::entry).toList();
    }

    private static String entry(OperationEntry operation) {
        return operation.operationTypeAsString() + " " + operation.operationId();
    }

    private static String refusal(Executable call) {
        CloudFormationException refused = assertThrows(CloudFormationException.class, call);
        assertEquals("ValidationError", refused.awsErrorDetails().errorCode());
        return refused.awsErrorDetails().errorMessage();
    }
}
