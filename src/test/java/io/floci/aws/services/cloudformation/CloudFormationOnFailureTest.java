package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.ChangeSet;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackEvent;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.cloudformation.provisioners.CfnRollback;
import io.floci.aws.services.cloudformation.provisioners.PropertyChanges;
import io.floci.aws.services.cloudformation.provisioners.UpdateCleanupResult;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.restassured.path.xml.XmlPath;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEFAULTS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** What CreateStack's {@code OnFailure} makes of a stack whose creation fails. */
class CloudFormationOnFailureTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String STACK = "on-failure";
    private static final String OWED = "owed";
    private static final String FAILING = """
            Resources:
              Queue:
                Type: AWS::SQS::Queue
              Kept:
                Type: AWS::SQS::Queue
                DeletionPolicy: Retain
                DependsOn: Queue
              KeptOnceCreated:
                Type: AWS::SQS::Queue
                DeletionPolicy: RetainExceptOnCreate
                DependsOn: Kept
              Bad:
                Type: AWS::SQS::Queue
                DependsOn: KeptOnceCreated
            """;

    private final S3Service s3 = mock(S3Service.class);
    private final InMemoryStorageFactory storage = new InMemoryStorageFactory(ACCOUNT);
    private final List<String> deleted = new CopyOnWriteArrayList<>();
    private volatile boolean refuseDeletes;
    private volatile String deleteRefusal;
    private volatile boolean breaksOff;
    private volatile boolean undoes;
    private volatile boolean fails;
    private volatile boolean writesAll;
    private volatile PropertyChanges changes;
    private final Map<String, Optional<String>> priorIds = new ConcurrentHashMap<>();
    private final CfnResourceDispatcher dispatcher = mock(CfnResourceDispatcher.class, call ->
            switch (call.getMethod().getName()) {
                case "provision" -> {
                    if (breaksOff) {
                        throw new IllegalStateException("broken off");
                    }
                    changes = Stream.of(call.getArguments()).filter(PropertyChanges.class::isInstance)
                            .map(PropertyChanges.class::cast).findFirst().orElse(null);
                    priorIds.put(call.getArgument(0), Optional.ofNullable(call.getArgument(7)));
                    writesAll = Stream.of(call.getArguments()).anyMatch(argument ->
                            argument instanceof Map<?, ?> attributes && attributes.containsKey(OWED));
                    StackResource resource = resource(call.getArgument(0), call.getArgument(1));
                    if (fails) {
                        resource.setStatus("CREATE_FAILED");
                    }
                    yield resource;
                }
                case "oweUndo" -> {
                    call.<StackResource>getArgument(0).getAttributes().put(OWED, "true");
                    yield null;
                }
                case "rollbackUpdate" -> {
                    if (breaksOff) {
                        throw new IllegalStateException("not undone");
                    }
                    if (undoes) {
                        call.<StackResource>getArgument(0).getAttributes().remove(OWED);
                    }
                    yield undoes;
                }
                case "delete" -> {
                    if (refuseDeletes) {
                        throw new AwsException("ServiceUnavailable", "not now", 503);
                    }
                    deleted.add(call.<StackResource>getArgument(0).getLogicalId());
                    yield null;
                }
                case "deleteRefusal" -> Optional.ofNullable(deleteRefusal);
                case "completeDeleteCleanup", "completeUpdate" -> UpdateCleanupResult.notApplicable();
                default -> RETURNS_DEFAULTS.answer(call);
            });
    private final CloudFormationService service =
            CloudFormationServiceFixture.create(dispatcher, s3, Clock.systemUTC(), storage);

    @AfterEach
    void stop() {
        service.stop();
    }

    @ParameterizedTest
    @CsvSource({
            "ROLLBACK, ROLLBACK_COMPLETE, false, ' Rollback requested by user.'",
            "DO_NOTHING, CREATE_FAILED, true, ''"
    })
    void aStackThatIsNotDeletedStaysWithItsReason(OnFailure onFailure, String status, boolean rollbackDisabled,
                                                  String request) throws Exception {
        Stack stack = create(FAILING, onFailure);

        assertEquals(status, stack.getStatus());
        assertEquals(rollbackDisabled, stack.isDisableRollback());
        assertEquals("The following resource(s) failed to create: [Bad]." + request, stack.getStatusReason());
        assertEquals(rollbackDisabled ? List.of() : List.of("KeptOnceCreated", "Queue"), deleted);
        assertEquals(stack.getStackId(), service.describeStacks(STACK, REGION).getFirst().getStackId());
    }

    @Test
    void deleteTakesTheStackAwayWithWhatItsCreateMade() throws Exception {
        Stack stack = create(FAILING, OnFailure.DELETE);

        assertEquals("DELETE_COMPLETE", stack.getStatus());
        assertFalse(stack.isDisableRollback());
        assertEquals(List.of("KeptOnceCreated", "Queue"), deleted);
        assertEquals("DELETE_SKIPPED", stack.getResources().get("Kept").getStatus());
        assertEquals(List.of("CREATE_IN_PROGRESS", "DELETE_IN_PROGRESS", "DELETE_COMPLETE"), statuses(stack));
        assertTrue(stack.eventsSnapshot().stream().anyMatch(event -> "DELETE_IN_PROGRESS".equals(event.getResourceStatus())
                && ("The following resource(s) failed to create: [Bad]. Delete requested by user.")
                        .equals(event.getResourceStatusReason())));
        assertGone();
    }

    @Test
    void aFailureOfNoOneResourceDeletesTheStackToo() throws Exception {
        when(s3.getObject(anyString(), anyString())).thenThrow(new AwsException("NoSuchKey", "no snippet", 404));

        Stack stack = create("""
                Resources:
                  Fn::Transform: {Name: AWS::Include, Parameters: {Location: s3://snippets/resources.yaml}}
                """, OnFailure.DELETE);

        assertEquals("DELETE_COMPLETE", stack.getStatus());
        assertEquals(List.of("CREATE_IN_PROGRESS", "DELETE_IN_PROGRESS", "DELETE_COMPLETE"), statuses(stack));
        assertGone();
    }

    @Test
    void aStackThatCannotBeDeletedIsLeftForDeleteStack() throws Exception {
        refuseDeletes = true;

        Stack stack = create(FAILING, OnFailure.DELETE);

        assertEquals("DELETE_FAILED", stack.getStatus());
        assertEquals("The following resource(s) failed to delete: [KeptOnceCreated, Queue].", stack.getStatusReason());
        refuseDeletes = false;
        service.deleteStackForRequest(STACK, List.of(), REGION, null).get(10, TimeUnit.SECONDS);
        assertEquals("DELETE_COMPLETE", stack.getStatus());
        assertGone();
    }

    /** What no delete takes away, as a custom resource whose handler is gone, does not hold the stack for good. */
    @Test
    void whatCannotBeDeletedIsLeftOutAfterARestartToo() throws Exception {
        refuseDeletes = true;
        create(FAILING, OnFailure.DELETE);
        CloudFormationService restarted =
                CloudFormationServiceFixture.create(dispatcher, s3, Clock.systemUTC(), storage);
        restarted.loadPersistedState();
        assertEquals("DELETE_FAILED", restarted.stackStatus(STACK, REGION, ACCOUNT));

        restarted.deleteStackForRequest(STACK, List.of("KeptOnceCreated", "Queue"), REGION, null)
                .get(10, TimeUnit.SECONDS);

        assertNull(restarted.stackStatus(STACK, REGION, ACCOUNT));
        assertEquals(List.of(), deleted);
        restarted.stop();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theNextUpdateDeletesWhatTheFailedCreateLeftWhereItMay(boolean allowed) throws Exception {
        String template = "Resources: {Queue: {Type: AWS::SQS::Queue}, HalfMade: {Type: AWS::SQS::Queue}}";
        Stack stack = create(template, OnFailure.DO_NOTHING);
        deleteRefusal = allowed ? null : "sqs:DeleteQueue is not allowed";

        update(template);

        assertEquals("UPDATE_FAILED", stack.getStatus());
        assertEquals(allowed ? "The following resource(s) failed to create: [HalfMade]." : deleteRefusal,
                stack.getStatusReason());
        assertEquals(allowed ? List.of("HalfMade") : List.of(), deleted);
        assertEquals("CREATE_FAILED", stack.getResources().get("HalfMade").getStatus());
    }

    /** A create that failed and took away again what it had made has an ID that may be somebody else's by now. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theNextUpdateLeavesWhatTheFailedCreateTookAwayItself(boolean dropped) throws Exception {
        String template = "Resources: {Queue: {Type: AWS::SQS::Queue}, Undone: {Type: AWS::SQS::Queue}}";
        Stack stack = create(template, OnFailure.DO_NOTHING);
        assertEquals("Undone-id", stack.getResources().get("Undone").getPhysicalId());

        update(dropped ? "Resources: {Queue: {Type: AWS::SQS::Queue}}" : template);

        assertEquals(dropped ? "UPDATE_COMPLETE" : "UPDATE_FAILED", stack.getStatus());
        assertEquals(List.of(), deleted);
        assertEquals(!dropped, stack.getResources().containsKey("Undone"));
        if (!dropped) {
            assertEquals(Optional.empty(), priorIds.get("Undone"));
        }
    }

    /** A resource whose work ended in an exception has failed, or the next update would take it as done. */
    @Test
    void whatBrokeOffIsDoneAgainByTheNextUpdate() throws Exception {
        String template = "Resources: {Queue: {Type: AWS::SQS::Queue, Properties: {DelaySeconds: 1}}}";
        for (String attempt : List.of(template, template.replace('1', '2'))) {
            breaksOff = true;
            if (attempt.equals(template)) {
                create(attempt, OnFailure.DO_NOTHING);
            } else {
                update(attempt);
            }
            Stack stack = service.describeStacks(STACK, REGION).getFirst();
            String operation = attempt.equals(template) ? "CREATE" : "UPDATE";
            assertEquals(operation + "_FAILED", stack.getStatus());
            assertEquals("broken off", stack.getStatusReason());
            assertEquals(operation + "_FAILED", stack.getResources().get("Queue").getStatus());

            breaksOff = false;
            update(attempt);

            assertEquals("UPDATE_COMPLETE", stack.getStatus());
            assertEquals(operation + "_COMPLETE", stack.getResources().get("Queue").getStatus());
        }
    }

    /**
     * The next update first undoes the failed one. Where there is no record of what the resource had, it changes back
     * what the failed one may have given it, and does so too where nothing tells that the resource was put back.
     */
    @ParameterizedTest
    @CsvSource({"BREAKS_OFF, true", "BREAKS_OFF, false", "FAILS, false"})
    void aResourceThatWasNotPutBackIsSoByTheNextUpdate(String end, boolean recorded) throws Exception {
        String template = "Resources: {Queue: {Type: AWS::SQS::Queue, Properties: {DelaySeconds: 1}}}";
        Stack stack = create(template, OnFailure.DO_NOTHING);
        breaksOff = "BREAKS_OFF".equals(end);
        fails = !breaksOff;
        update(template.replace("1", "2, VisibilityTimeout: 3"));
        assertEquals("UPDATE_FAILED", stack.getStatus());
        assertEquals(breaksOff, stack.getResources().get("Queue").getAttributes().containsKey(OWED));
        breaksOff = false;
        fails = false;
        undoes = recorded;

        update(template);

        assertEquals("UPDATE_COMPLETE", stack.getStatus());
        assertEquals(recorded ? Set.of("DelaySeconds") : Set.of(), changes.unchanged());
        assertEquals(recorded ? Set.of() : Set.of("DelaySeconds"), changes.changed());
        assertEquals(recorded ? Set.of() : Set.of("VisibilityTimeout"), changes.dropped());
        assertEquals(!recorded, writesAll);
    }

    @Test
    void deleteLeavesAStackThatIsCreated() throws Exception {
        Stack stack = create("Resources: {Queue: {Type: AWS::SQS::Queue}}", OnFailure.DELETE);

        assertEquals("CREATE_COMPLETE", stack.getStatus());
        assertEquals(List.of(), deleted);
    }

    @ParameterizedTest
    @ValueSource(strings = {"true", "false"})
    void onFailureAndDisableRollbackAreRefusedTogether(String disableRollback) {
        MultivaluedMap<String, String> params = creation("DELETE");
        params.putSingle("DisableRollback", disableRollback);
        CloudFormationQueryHandler handler = handler();

        AwsException refused = assertThrows(AwsException.class,
                () -> handler.handle("CreateStack", params, REGION));

        assertEquals("ValidationError", refused.getErrorCode());
        assertGone();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "delete", "RETAIN"})
    void anActionThatIsNotOneOfTheThreeIsRefused(String onFailure) {
        try (Response refused = handler().handle("CreateStack", creation(onFailure), REGION)) {
            XmlPath answer = XmlPath.from((String) refused.getEntity());
            assertEquals(400, refused.getStatus());
            assertEquals("ValidationError", StackSetRequests.value(answer, "Code"));
            assertEquals("1 validation error detected: Value '" + onFailure
                    + "' at 'onFailure' failed to satisfy constraint: Member must satisfy enum value set: "
                    + "[ROLLBACK, DELETE, DO_NOTHING]", StackSetRequests.value(answer, "Message"));
        }
        assertGone();
    }

    /** Creates the stack and waits for all its creation, and what follows a failed one, does. */
    private Stack create(String template, OnFailure onFailure) throws Exception {
        ChangeSet initial = service.createChangeSetForCreateStack(STACK, "initial-create", template, null, Map.of(),
                List.of(), Map.of(), REGION, false);
        Stack stack = service.describeStacks(STACK, REGION).getFirst();
        service.executeCreateChangeSet(STACK, initial.getChangeSetName(), REGION, onFailure, null)
                .get(10, TimeUnit.SECONDS);
        return stack;
    }

    /** Updates the stack with rollback disabled. */
    private void update(String template) throws Exception {
        service.createChangeSet(STACK, "retry", "UPDATE", template, null, Map.of(), List.of(), Map.of(), REGION);
        service.executeChangeSetForRequest(STACK, "retry", REGION, true, null).get(10, TimeUnit.SECONDS);
    }

    private CloudFormationQueryHandler handler() {
        return new CloudFormationQueryHandler(service, mock(StackSetService.class));
    }

    private static MultivaluedMap<String, String> creation(String onFailure) {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("StackName", STACK);
        params.putSingle("TemplateBody", FAILING);
        params.putSingle("OnFailure", onFailure);
        return params;
    }

    /** The name is free, now and for a restart, which reads what was stored. */
    private void assertGone() {
        assertNull(service.stackStatus(STACK, REGION, ACCOUNT));
        CloudFormationService restarted = CloudFormationServiceFixture.create(dispatcher, s3, Clock.systemUTC(), storage);
        restarted.loadPersistedState();
        assertNull(restarted.stackStatus(STACK, REGION, ACCOUNT));
        restarted.stop();
    }

    private static List<String> statuses(Stack stack) {
        return stack.eventsSnapshot().stream()
                .filter(event -> stack.getStackId().equals(event.getPhysicalResourceId()))
                .map(StackEvent::getResourceStatus).toList();
    }

    private static StackResource resource(String logicalId, String type) {
        StackResource resource = new StackResource();
        resource.setLogicalId(logicalId);
        resource.setResourceType(type);
        if ("Bad".equals(logicalId)) {
            resource.setStatus("CREATE_FAILED");
            resource.setStatusReason("refused");
        } else if (Set.of("HalfMade", "Undone").contains(logicalId)) {
            resource.setPhysicalId(logicalId + "-id");
            resource.setStatus("CREATE_FAILED");
            if ("HalfMade".equals(logicalId)) {
                resource.getAttributes().put(CfnRollback.ROLLBACK_OWNED_ATTR, "true");
            }
        } else {
            resource.setPhysicalId(logicalId + "-id");
            resource.setStatus("CREATE_COMPLETE");
        }
        return resource;
    }
}
