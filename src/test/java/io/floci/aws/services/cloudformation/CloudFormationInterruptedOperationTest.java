package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.PersistentStorage;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.cloudformation.provisioners.PropertyChanges;
import io.floci.aws.services.cloudformation.provisioners.UpdateCleanupResult;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEFAULTS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What becomes of a stack whose operation was running when Floci was killed. Each start reads the stacks from the file
 * the one before it had written, and a kill is a copy of that file while the operation is held.
 */
class CloudFormationInterruptedOperationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String STACK = "interrupted";
    private static final String QUEUES = """
            Resources:
              First:
                Type: AWS::SQS::Queue
                Properties: {DelaySeconds: %d}
              Held:
                Type: AWS::SQS::Queue
                DependsOn: First
            """;

    @TempDir
    Path directory;

    private final S3Service s3 = mock(S3Service.class);
    private final List<String> provisioned = new CopyOnWriteArrayList<>();
    private final List<String> deleted = new CopyOnWriteArrayList<>();
    private final List<String> rolledBack = new CopyOnWriteArrayList<>();
    private final CountDownLatch held = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private final List<CloudFormationService> services = new ArrayList<>();
    private Future<?> killed;
    private volatile String heldResource = "Held";
    private volatile boolean holdDeletes;
    private volatile boolean refuseDeletes;
    private volatile boolean replays;
    private volatile int refusedReplays;
    private final List<JsonNode> attempted = new CopyOnWriteArrayList<>();
    private final List<PropertyChanges> changes = new CopyOnWriteArrayList<>();
    private final CfnResourceDispatcher dispatcher = mock(CfnResourceDispatcher.class, call -> {
        switch (call.getMethod().getName()) {
            case "provision" -> {
                String logicalId = call.getArgument(0);
                provisioned.add(logicalId);
                if (logicalId.equals(heldResource)) {
                    held.countDown();
                    release.await(20, TimeUnit.SECONDS);
                }
                return resource(logicalId, call.getArgument(1),
                        "Refused".equals(logicalId) ? "CREATE_FAILED" : "CREATE_COMPLETE");
            }
            case "delete" -> {
                if (holdDeletes) {
                    held.countDown();
                    release.await(20, TimeUnit.SECONDS);
                }
                if (refuseDeletes) {
                    throw new AwsException("ServiceUnavailable", "not now", 503);
                }
                deleted.add(call.<StackResource>getArgument(0).getPhysicalId());
                return null;
            }
            case "rollsBackByPreviousProperties" -> {
                return replays;
            }
            case "provisionPreviousProperties" -> {
                CloudFormationTemplateEngine engine = call.getArgument(10);
                attempted.add(engine == null ? null : engine.resolveNode(call.getArgument(7)));
                changes.add(call.getArgument(8));
                StackResource previous = call.getArgument(0);
                return resource(previous.getLogicalId(), previous.getResourceType(),
                        attempted.size() <= refusedReplays ? "CREATE_FAILED" : "CREATE_COMPLETE");
            }
            case "rollbackUpdate" -> {
                if (replays) {
                    return false;
                }
                rolledBack.add(call.<StackResource>getArgument(0).getLogicalId());
                return true;
            }
            case "completeDeleteCleanup", "completeUpdate" -> {
                return UpdateCleanupResult.notApplicable();
            }
            case "referenceValue" -> {
                return "ref-" + call.getArgument(1);
            }
            default -> {
                return RETURNS_DEFAULTS.answer(call);
            }
        }
    });

    @AfterEach
    void stop() throws Exception {
        release.countDown();
        if (killed != null) {
            killed.get(10, TimeUnit.SECONDS);
        }
        services.forEach(CloudFormationService::stop);
    }

    @ParameterizedTest
    @CsvSource({
            "CREATE_IN_PROGRESS, false, ROLLBACK_COMPLETE, create",
            "CREATE_IN_PROGRESS, true, CREATE_FAILED, create",
            "ROLLBACK_IN_PROGRESS, false, ROLLBACK_COMPLETE, create rollback",
            "UPDATE_IN_PROGRESS, false, UPDATE_ROLLBACK_FAILED, update",
            "UPDATE_COMPLETE_CLEANUP_IN_PROGRESS, false, UPDATE_COMPLETE, update cleanup",
            "UPDATE_ROLLBACK_IN_PROGRESS, false, UPDATE_ROLLBACK_FAILED, update rollback",
            "UPDATE_ROLLBACK_COMPLETE_CLEANUP_IN_PROGRESS, false, UPDATE_ROLLBACK_COMPLETE, update rollback cleanup",
            "IMPORT_IN_PROGRESS, false, IMPORT_ROLLBACK_COMPLETE, import",
            "IMPORT_ROLLBACK_IN_PROGRESS, false, IMPORT_ROLLBACK_COMPLETE, import"
    })
    void aStackStoredInTheMiddleOfAnOperationIsSettledAndCanBeDeleted(
            String stored, boolean disableRollback, String settled, String operation) throws Exception {
        Stack before = storedStack(stored);
        before.setDisableRollback(disableRollback);
        Path file = store(before);

        CloudFormationService service = start(file);

        Stack stack = stack(service, STACK);
        awaitStored(file, settled);
        assertEquals(settled, stack.getStatus());
        assertTrue(reasons(stack).contains("Floci stopped before the " + operation + " of the stack finished."),
                () -> reasons(stack).toString());

        service.deleteStackForRequest(STACK, List.of(), REGION, null).get(10, TimeUnit.SECONDS);

        assertEquals("DELETE_COMPLETE", stack.getStatus());
        assertEquals(List.of("First-id"), deleted);
        assertEquals(0, stacksIn(file));
    }

    @Test
    void aDeleteGoesOnWithWhatIsLeft() throws Exception {
        Stack before = storedStack("DELETE_IN_PROGRESS");
        before.getResources().put("Gone", resource("Gone", "AWS::SQS::Queue", "DELETE_COMPLETE"));
        Path file = store(before);
        holdDeletes = true;

        Stack stack = stack(start(file), STACK);
        release.countDown();

        await().atMost(10, TimeUnit.SECONDS).until(() -> stacksIn(file) == 0);
        assertEquals("DELETE_COMPLETE", stack.getStatus());
        assertEquals(List.of("First-id"), deleted);
        assertTrue(reasons(stack).contains("Floci stopped before the delete of the stack finished."),
                () -> reasons(stack).toString());
    }

    @Test
    void aDeleteThatFailsAgainCanBeRepeated() throws Exception {
        refuseDeletes = true;
        Path file = store(storedStack("DELETE_IN_PROGRESS"));
        CloudFormationService service = start(file);
        Stack stack = stack(service, STACK);
        awaitStored(file, "DELETE_FAILED");
        refuseDeletes = false;

        service.deleteStackForRequest(STACK, List.of(), REGION, null).get(10, TimeUnit.SECONDS);

        assertEquals("DELETE_COMPLETE", stack.getStatus());
        assertEquals(List.of("First-id"), deleted);
    }

    @Test
    void theStartDoesNotWaitForTheRollbackAndADeleteStackDoes() throws Exception {
        holdDeletes = true;
        CloudFormationService service = start(store(storedStack("CREATE_IN_PROGRESS")));
        assertTrue(held.await(10, TimeUnit.SECONDS), "the rollback did not start");
        Stack stack = stack(service, STACK);

        Future<?> deletion = service.deleteStackForRequest(STACK, List.of(), REGION, null);

        assertFalse(deletion.isDone());
        assertEquals("ROLLBACK_IN_PROGRESS", stack.getStatus());
        release.countDown();
        deletion.get(10, TimeUnit.SECONDS);
        assertEquals("DELETE_COMPLETE", stack.getStatus());
        assertEquals(List.of("First-id"), deleted);
    }

    @Test
    void theRollbackOfAKilledCreateDeletesWhatItHadCreated() throws Exception {
        CloudFormationService first = start(directory.resolve("stacks.json"));
        first.createChangeSet(STACK, "create", "CREATE", QUEUES.formatted(1), null, Map.of(), List.of(), Map.of(), REGION);
        killed = first.executeChangeSet(STACK, "create", REGION);

        Path file = kill();
        CloudFormationService service = start(file);

        Stack stack = stack(service, STACK);
        awaitStored(file, "ROLLBACK_COMPLETE");
        assertEquals(List.of("First-id"), deleted);
        assertEquals("CREATE_FAILED", stack.resourcesSnapshot().get("Held").getStatus());
        assertEquals("EXECUTE_FAILED", stack.changeSetsSnapshot().get("create").getExecutionStatus());
    }

    @Test
    void continueUpdateRollbackUndoesAKilledUpdate() throws Exception {
        CloudFormationService first = start(directory.resolve("stacks.json"));
        String previous = QUEUES.substring(0, QUEUES.indexOf("  Held")).formatted(1);
        first.createChangeSet(STACK, "create", "CREATE", previous, null, Map.of(), List.of(), Map.of(), REGION);
        first.executeChangeSet(STACK, "create", REGION).get(10, TimeUnit.SECONDS);
        first.createChangeSet(STACK, "update", "UPDATE", QUEUES.formatted(2), null, Map.of(), List.of(), Map.of(), REGION);
        killed = first.executeChangeSet(STACK, "update", REGION);

        CloudFormationService service = start(kill());

        Stack stack = stack(service, STACK);
        assertEquals("UPDATE_ROLLBACK_FAILED", stack.getStatus());
        assertEquals("UPDATE_FAILED", stack.resourcesSnapshot().get("First").getStatus());
        service.continueUpdateRollback(STACK, List.of(), false, REGION).get(10, TimeUnit.SECONDS);
        assertEquals("UPDATE_ROLLBACK_COMPLETE", stack.getStatus());
        assertEquals(List.of("First"), rolledBack);
        assertEquals(List.of("First"), List.copyOf(stack.resourcesSnapshot().keySet()));
        assertEquals(previous, stack.getTemplateBody());
    }

    /**
     * The rollback that ContinueUpdateRollback goes on with gets what the failed update declared, as the first one
     * does: by the values that its parameters, and the resources it made, had then.
     */
    @ParameterizedTest
    @CsvSource({"Held, 0", "Refused, 1", "Refused, 2"})
    void aContinuedRollbackKnowsWhatTheUpdateDeclared(String end, int refused) throws Exception {
        replays = true;
        refusedReplays = refused;
        String previous = """
                Parameters: {Delay: {Type: String}, Key: {Type: String, Default: ''}}
                Resources:
                  First:
                    Type: AWS::SQS::Queue
                    Properties: {QueueName: one, DelaySeconds: {Ref: Delay}}
                """;
        String update = """
                Parameters: {Delay: {Type: String}, Key: {Type: String, Default: ''}}
                Resources:
                  Added: {Type: AWS::SQS::Queue}
                  First:
                    Type: AWS::SQS::Queue
                    Properties:
                      QueueName: one
                      DelaySeconds: {Ref: Delay}
                      KmsMasterKeyId: {Ref: Key}
                      RedrivePolicy: {deadLetterTargetArn: {Ref: Added}}
                  %s: {Type: AWS::SQS::Queue, DependsOn: First}
                """.formatted(end);
        Path file = directory.resolve("stacks.json");
        CloudFormationService service = start(file);
        service.createChangeSet(STACK, "create", "CREATE", previous, null, Map.of("Delay", "1"), List.of(), Map.of(),
                REGION);
        service.executeChangeSet(STACK, "create", REGION).get(10, TimeUnit.SECONDS);
        service.createChangeSet(STACK, "update", "UPDATE", update, null, Map.of("Delay", "2", "Key", "alias/a"),
                List.of(), Map.of(), REGION);
        Future<?> failed = service.executeChangeSet(STACK, "update", REGION);
        if ("Held".equals(end)) {
            killed = failed;
            file = kill();
        } else {
            failed.get(10, TimeUnit.SECONDS);
        }

        for (int retry = Math.max(refused, 1); retry > 0; retry--) {
            service = start(file);
            assertEquals("UPDATE_ROLLBACK_FAILED", stack(service, STACK).getStatus());
            service.continueUpdateRollback(STACK, List.of(), false, REGION).get(10, TimeUnit.SECONDS);
        }

        assertEquals("UPDATE_ROLLBACK_COMPLETE", stack(service, STACK).getStatus());
        assertNull(stack(service, STACK).getUpdateRollbackSnapshot());
        assertEquals(refused + 1, attempted.size());
        for (JsonNode declared : attempted) {
            assertEquals(JacksonConfig.jsonMapper().readTree("""
                    {"QueueName": "one", "DelaySeconds": "2", "KmsMasterKeyId": "alias/a",
                     "RedrivePolicy": {"deadLetterTargetArn": "ref-Added-id"}}"""), declared);
        }
        PropertyChanges last = changes.getLast();
        assertEquals(Set.of("QueueName", "DelaySeconds"), last.changed());
        assertEquals(Set.of("KmsMasterKeyId", "RedrivePolicy"), last.dropped());
        assertFalse(last.requiresReplacement());
    }

    @Test
    void continueUpdateRollbackOfAKilledRetryLeavesTheUpdateBeforeItFailed() throws Exception {
        CloudFormationService first = start(directory.resolve("stacks.json"));
        String previous = QUEUES.substring(0, QUEUES.indexOf("  Held")).formatted(1);
        first.createChangeSet(STACK, "create", "CREATE", previous, null, Map.of(), List.of(), Map.of(), REGION);
        first.executeChangeSet(STACK, "create", REGION).get(10, TimeUnit.SECONDS);
        first.createChangeSet(STACK, "failing", "UPDATE", QUEUES.formatted(2).replace("Held", "Refused"), null,
                Map.of(), List.of(), Map.of(), REGION);
        first.executeChangeSetForRequest(STACK, "failing", REGION, true, null).get(10, TimeUnit.SECONDS);
        assertEquals("UPDATE_FAILED", stack(first, STACK).getStatus());
        first.createChangeSet(STACK, "retry", "UPDATE", QUEUES.formatted(3), null, Map.of(), List.of(), Map.of(),
                REGION);
        killed = first.executeChangeSetForRequest(STACK, "retry", REGION, true, null);

        CloudFormationService service = start(kill());
        assertEquals("UPDATE_ROLLBACK_FAILED", stack(service, STACK).getStatus());
        service.continueUpdateRollback(STACK, List.of(), false, REGION).get(10, TimeUnit.SECONDS);

        Stack stack = stack(service, STACK);
        assertEquals("UPDATE_FAILED", stack.getStatus());
        assertEquals(List.of("First"), rolledBack);
        assertTrue(stack.getDeployedTemplateBody().contains("\"DelaySeconds\":2"), stack.getDeployedTemplateBody());
    }

    @Test
    void continueUpdateRollbackGoesOnWithAKilledRollbackStack() throws Exception {
        CloudFormationService first = start(directory.resolve("stacks.json"));
        String previous = """
                Parameters: {Delay: {Type: String}}
                Resources:
                  First:
                    Type: AWS::SQS::Queue
                    Properties: {DelaySeconds: {Ref: Delay}}
                  Second:
                    Type: AWS::SQS::Queue
                    DependsOn: First
                    Properties: {DelaySeconds: {Ref: Delay}}
                """;
        first.createChangeSet(STACK, "create", "CREATE", previous, null, Map.of("Delay", "1"), List.of(), Map.of(),
                REGION);
        first.executeChangeSet(STACK, "create", REGION).get(10, TimeUnit.SECONDS);
        String refused = "  Refused: {Type: AWS::SQS::Queue, DependsOn: Second}\n";
        first.createChangeSet(STACK, "failing", "UPDATE", previous + refused, null, Map.of("Delay", "2"), List.of(),
                Map.of(), REGION);
        first.executeChangeSetForRequest(STACK, "failing", REGION, true, null).get(10, TimeUnit.SECONDS);
        heldResource = "First";
        first.rollbackStack(STACK, false, REGION, null, null, null);

        CloudFormationService service = start(kill());
        heldResource = null;
        provisioned.clear();
        assertEquals("UPDATE_ROLLBACK_FAILED", stack(service, STACK).getStatus());
        service.continueUpdateRollback(STACK, List.of(), false, REGION).get(10, TimeUnit.SECONDS);

        Stack stack = stack(service, STACK);
        assertEquals("UPDATE_ROLLBACK_COMPLETE", stack.getStatus());
        assertEquals(previous, stack.getTemplateBody());
        assertEquals(List.of("First", "Second"), provisioned);
        assertEquals(List.of("First", "Second"), List.copyOf(stack.resourcesSnapshot().keySet()));
        assertNull(stack.getLastStableState());
        // The killed one writes its last before the directory goes.
        release.countDown();
        awaitStored(directory.resolve("stacks.json"), "UPDATE_ROLLBACK_COMPLETE");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aNestedStackThatWasBeingCreatedGoesWithItsParent(boolean disableRollback) throws Exception {
        when(s3.getObject("templates", "child.yaml")).thenReturn(new S3Object("templates", "child.yaml",
                QUEUES.formatted(1).getBytes(StandardCharsets.UTF_8), "application/yaml"));
        CloudFormationService first = start(directory.resolve("stacks.json"));
        first.createChangeSet(STACK, "create", "CREATE", """
                Resources:
                  Child:
                    Type: AWS::CloudFormation::Stack
                    Properties: {TemplateURL: 'http://localhost/templates/child.yaml'}
                """, null, Map.of(), List.of(), Map.of(), REGION);
        killed = first.executeCreateChangeSet(STACK, "create", REGION, disableRollback);
        Path file = kill();
        assertEquals("CREATE_IN_PROGRESS", stored(file, STACK + "-Child").getStatus());

        CloudFormationService service = start(file);

        Stack stack = stack(service, STACK);
        if (disableRollback) {
            assertEquals("CREATE_FAILED", stack.getStatus());
            assertEquals("CREATE_FAILED", stack(service, STACK + "-Child").getStatus());
            assertEquals(List.of(), deleted);
            service.deleteStackForRequest(STACK, List.of(), REGION, null).get(10, TimeUnit.SECONDS);
            assertEquals(0, stacksIn(file));
        } else {
            awaitStored(file, "ROLLBACK_COMPLETE");
            assertEquals(1, stacksIn(file));
        }
        assertEquals(List.of("First-id"), deleted);
    }

    @Test
    void aNestedStackWhoseRootWasStillUpdatingGoesBackWithIt() throws Exception {
        CloudFormationService first = start(directory.resolve("stacks.json"));
        String previous = queuesWithNestedStack(first, 1, "");
        String nestedBefore = stack(first, STACK + "-Child").getTemplateBody();
        nestedQueues(2);
        first.createChangeSet(STACK, "update", "UPDATE", previous + """
                  Held:
                    Type: AWS::SQS::Queue
                    DependsOn: Child
                """, null, Map.of(), List.of(), Map.of(), REGION);
        killed = first.executeChangeSet(STACK, "update", REGION);
        Path file = kill();
        assertEquals("UPDATE_COMPLETE_CLEANUP_IN_PROGRESS", stored(file, STACK + "-Child").getStatus());

        CloudFormationService service = start(file);

        assertEquals("UPDATE_ROLLBACK_FAILED", stack(service, STACK).getStatus());
        Stack nested = stack(service, STACK + "-Child");
        assertEquals("UPDATE_ROLLBACK_FAILED", nested.getStatus());
        service.continueUpdateRollback(STACK, List.of(), false, REGION).get(10, TimeUnit.SECONDS);
        assertEquals("UPDATE_ROLLBACK_COMPLETE", stack(service, STACK).getStatus());
        assertEquals("UPDATE_ROLLBACK_COMPLETE", nested.getStatus());
        assertEquals(nestedBefore, nested.getTemplateBody());
        assertEquals(List.of("First"), rolledBack);
    }

    @Test
    void aNestedStackWhoseRootWasCleaningUpIsUpdated() throws Exception {
        CloudFormationService first = start(directory.resolve("stacks.json"));
        String kept = queuesWithNestedStack(first, 1, """
                  Dropped:
                    Type: AWS::SQS::Queue
                """);
        nestedQueues(2);
        holdDeletes = true;
        first.createChangeSet(STACK, "update", "UPDATE", kept, null, Map.of(), List.of(), Map.of(), REGION);
        killed = first.executeChangeSet(STACK, "update", REGION);
        Path file = kill();
        assertEquals("UPDATE_COMPLETE_CLEANUP_IN_PROGRESS", stored(file, STACK + "-Child").getStatus());

        CloudFormationService service = start(file);

        assertEquals("UPDATE_COMPLETE", stack(service, STACK).getStatus());
        Stack nested = stack(service, STACK + "-Child");
        assertEquals("UPDATE_COMPLETE", nested.getStatus());
        assertNull(nested.getUpdateRollbackSnapshot());
        assertTrue(nested.getTemplateBody().contains("DelaySeconds: 2"), nested.getTemplateBody());
    }

    /** Creates the stack with a nested one and {@code more}, and answers its template without that. */
    private String queuesWithNestedStack(CloudFormationService service, int delay, String more) throws Exception {
        String template = """
                Resources:
                  Child:
                    Type: AWS::CloudFormation::Stack
                    Properties: {TemplateURL: 'http://localhost/templates/child.yaml'}
                """;
        nestedQueues(delay);
        service.createChangeSet(STACK, "create", "CREATE", template + more, null, Map.of(), List.of(), Map.of(),
                REGION);
        service.executeChangeSet(STACK, "create", REGION).get(10, TimeUnit.SECONDS);
        return template;
    }

    private void nestedQueues(int delay) {
        when(s3.getObject("templates", "child.yaml")).thenReturn(new S3Object("templates", "child.yaml",
                QUEUES.substring(0, QUEUES.indexOf("  Held")).formatted(delay).getBytes(StandardCharsets.UTF_8),
                "application/yaml"));
    }

    @Test
    void anInterruptedCreateThatDeletesOnFailureIsDeleted() throws Exception {
        Stack before = storedStack("CREATE_IN_PROGRESS");
        before.setDeleteOnCreateFailure(true);
        Path file = store(before);
        holdDeletes = true;

        Stack stack = stack(start(file), STACK);
        release.countDown();

        await().atMost(10, TimeUnit.SECONDS).until(() -> stacksIn(file) == 0);
        assertEquals("DELETE_COMPLETE", stack.getStatus());
        assertEquals(List.of("First-id"), deleted);
        assertEquals(List.of("Floci stopped before the create of the stack finished."), reasons(stack));
    }

    /** The stacks' file as it is while the operation is held, in which the next start finds them. */
    private Path kill() throws Exception {
        assertTrue(held.await(10, TimeUnit.SECONDS), "the operation did not get to the held resource");
        return Files.copy(directory.resolve("stacks.json"), directory.resolve("killed.json"));
    }

    private CloudFormationService start(Path file) {
        InMemoryStorageFactory storage = new InMemoryStorageFactory(ACCOUNT)
                .withStore("cloudformation-stacks.json", open(file));
        CloudFormationService service = CloudFormationServiceFixture.create(dispatcher, s3, Clock.systemUTC(), storage);
        services.add(service);
        service.loadPersistedState();
        return service;
    }

    private static PersistentStorage<String, Stack> open(Path file) {
        PersistentStorage<String, Stack> storage = new PersistentStorage<>(file, new TypeReference<Map<String, Stack>>() {});
        storage.load();
        return storage;
    }

    private Path store(Stack stack) {
        Path file = directory.resolve("stacks.json");
        open(file).put(key(stack.getStackName()), stack);
        return file;
    }

    private static Stack stored(Path file, String name) {
        return open(file).get(key(name)).orElseThrow();
    }

    private static int stacksIn(Path file) {
        return open(file).keys().size();
    }

    private static String key(String stackName) {
        return ACCOUNT + "/" + REGION + ":" + stackName;
    }

    private static Stack stack(CloudFormationService service, String name) {
        return service.describeStacks(name, REGION).getFirst();
    }

    /** Waits for the last write of the work that goes on after the start, too. */
    private static void awaitStored(Path file, String status) {
        await().atMost(10, TimeUnit.SECONDS).until(() -> stored(file, STACK).getStatus(), status::equals);
    }

    /** The reasons of the stack's own events. */
    private static List<String> reasons(Stack stack) {
        return stack.eventsSnapshot().stream()
                .filter(event -> stack.getStackId().equals(event.getPhysicalResourceId())
                        && event.getResourceStatusReason() != null)
                .map(event -> event.getResourceStatusReason()).toList();
    }

    private static Stack storedStack(String status) {
        Stack stack = new Stack();
        stack.setStackName(STACK);
        stack.setStackId("arn:aws:cloudformation:us-east-1:000000000000:stack/interrupted/id");
        stack.setAccountId(ACCOUNT);
        stack.setRegion(REGION);
        stack.setStatus(status);
        stack.setTemplateBody("{\"Resources\":{}}");
        stack.getResources().put("First", resource("First", "AWS::SQS::Queue", "CREATE_COMPLETE"));
        return stack;
    }

    private static StackResource resource(String logicalId, String type, String status) {
        StackResource resource = new StackResource();
        resource.setLogicalId(logicalId);
        resource.setPhysicalId(logicalId + "-id");
        resource.setResourceType(type);
        resource.setStatus(status);
        return resource;
    }
}
