package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.ChangeSet;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackEvent;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.cloudformation.provisioners.UpdateCleanupResult;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.InMemoryStorageFactory;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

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
    private final CfnResourceDispatcher dispatcher = mock(CfnResourceDispatcher.class, call ->
            switch (call.getMethod().getName()) {
                case "provision" -> resource(call.getArgument(0), call.getArgument(1));
                case "delete" -> {
                    if (refuseDeletes) {
                        throw new AwsException("ServiceUnavailable", "not now", 503);
                    }
                    deleted.add(call.<StackResource>getArgument(0).getLogicalId());
                    yield null;
                }
                case "completeDeleteCleanup" -> UpdateCleanupResult.notApplicable();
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

    @Test
    void deleteLeavesAStackThatIsCreated() throws Exception {
        Stack stack = create("Resources: {Queue: {Type: AWS::SQS::Queue}}", OnFailure.DELETE);

        assertEquals("CREATE_COMPLETE", stack.getStatus());
        assertEquals(List.of(), deleted);
    }

    @ParameterizedTest
    @ValueSource(strings = {"true", "false"})
    void onFailureAndDisableRollbackAreRefusedTogether(String disableRollback) {
        AwsException refused = refusal("DELETE", disableRollback);

        assertEquals("ValidationError", refused.getErrorCode());
        assertGone();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "delete", "RETAIN"})
    void anActionThatIsNotOneOfTheThreeIsRefused(String onFailure) {
        AwsException refused = refusal(onFailure, null);

        assertEquals("ValidationError", refused.getErrorCode());
        assertEquals("1 validation error detected: Value '" + onFailure + "' at 'onFailure' failed to satisfy constraint: "
                + "Member must satisfy enum value set: [DO_NOTHING, ROLLBACK, DELETE]", refused.getMessage());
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

    private AwsException refusal(String onFailure, String disableRollback) {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("StackName", STACK);
        params.putSingle("TemplateBody", FAILING);
        params.putSingle("OnFailure", onFailure);
        if (disableRollback != null) {
            params.putSingle("DisableRollback", disableRollback);
        }
        CloudFormationQueryHandler handler = new CloudFormationQueryHandler(service, mock(StackSetService.class));
        return assertThrows(AwsException.class, () -> handler.handle("CreateStack", params, REGION));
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
        } else {
            resource.setPhysicalId(logicalId + "-id");
            resource.setStatus("CREATE_COMPLETE");
        }
        return resource;
    }
}
