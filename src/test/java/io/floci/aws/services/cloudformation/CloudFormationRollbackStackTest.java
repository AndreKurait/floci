package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.GetStackOutputRoleAuthorizer.ExecutionIdentity;
import io.floci.aws.services.cloudformation.model.ChangeSet;
import io.floci.aws.services.cloudformation.model.ResourceToImport;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackEvent;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.cloudformation.provisioners.CfnRollback;
import io.floci.aws.services.cloudformation.provisioners.UpdateCleanupResult;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEFAULTS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** What an update that is not undone leaves, and where a RollbackStack ends that fails or has nothing to go back to. */
class CloudFormationRollbackStackTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String STACK = "rolled-back";

    private final Set<String> failing = ConcurrentHashMap.newKeySet();
    /** What fails from when the resource it is kept by was provisioned. */
    private final Map<String, String> failingAfter = new ConcurrentHashMap<>();
    /** The boundary each resource was put back under. */
    private final Map<String, Optional<String>> putBack = new ConcurrentHashMap<>();
    private final Set<String> notDeletable = ConcurrentHashMap.newKeySet();
    private volatile boolean importable = true;
    private final List<String> provisioned = new CopyOnWriteArrayList<>();
    private final List<String> deleted = new CopyOnWriteArrayList<>();
    private final CfnResourceDispatcher dispatcher = mock(CfnResourceDispatcher.class, call ->
            switch (call.getMethod().getName()) {
                case "provision" -> {
                    provisioned.add(call.getArgument(0));
                    Optional.ofNullable(failingAfter.get(call.<String>getArgument(0))).ifPresent(failing::add);
                    yield resource(call.getArgument(0), call.getArgument(1));
                }
                case "rollsBackByPreviousProperties" ->
                        "Inner".equals(call.<StackResource>getArgument(0).getLogicalId());
                case "provisionPreviousProperties" -> {
                    StackResource previous = call.getArgument(0);
                    putBack.put(previous.getLogicalId(), Optional.ofNullable(call.getArgument(9)));
                    yield resource(previous.getLogicalId(), previous.getResourceType());
                }
                case "requireDelete" -> {
                    String id = call.<StackResource>getArgument(0).getLogicalId();
                    if (notDeletable.contains(id)) {
                        throw new AwsException("AccessDenied", id + " may not be deleted", 403);
                    }
                    yield null;
                }
                case "delete" -> {
                    deleted.add(call.<StackResource>getArgument(0).getLogicalId());
                    yield null;
                }
                case "deleteRefusal" -> Optional.empty();
                case "importIdentifiers" -> Set.of("QueueUrl");
                case "importResource" -> {
                    if (!importable) {
                        throw new AwsException("ValidationError", "The queue does not exist", 400);
                    }
                    call.<StackResource>getArgument(0).setPhysicalId("Adopted-id");
                    yield null;
                }
                case "completeDeleteCleanup", "completeUpdate" -> UpdateCleanupResult.notApplicable();
                default -> RETURNS_DEFAULTS.answer(call);
            });
    private final S3Service templates = mock(S3Service.class);
    private final CloudFormationService service = CloudFormationServiceFixture.create(dispatcher, templates,
            Clock.systemUTC(), new InMemoryStorageFactory(ACCOUNT));

    @AfterEach
    void stop() {
        service.stop();
    }

    @Test
    void aRollbackThatFailsIsContinuedForWhatIsLeft() throws Exception {
        Stack stack = leftFailedAfterAnUpdate();
        failing.add("Second");

        assertEquals("UPDATE_ROLLBACK_FAILED", rollBack(stack));

        assertEquals("The following resource(s) failed to roll back: [Second].", stack.getStatusReason());
        assertEquals("UPDATE_COMPLETE", stack.getResources().get("First").getStatus());
        assertEquals("UPDATE_FAILED", stack.getResources().get("Second").getStatus());
        assertRefused("UPDATE_ROLLBACK_FAILED");
        failing.clear();
        provisioned.clear();
        service.continueUpdateRollback(STACK, List.of(), false, REGION).get(10, TimeUnit.SECONDS);

        assertRolledBack(stack, null);
        assertEquals(List.of("Second"), provisioned);
        assertEquals(List.of("New"), deleted);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aResourceThatDoesNotGoBackCanBeSkipped(boolean force) throws Exception {
        Stack stack = leftFailedAfterAnUpdate();
        failing.add("Second");
        rollBack(stack);
        provisioned.clear();

        service.continueUpdateRollback(STACK, force ? List.of() : List.of("Second"), force, REGION)
                .get(10, TimeUnit.SECONDS);

        assertRolledBack(stack, force ? "One or more resources were skipped during UpdateRollback." : null);
        assertEquals(List.of(), provisioned);
        assertEquals("Resource skipped during UpdateRollback", stack.getResources().get("Second").getStatusReason());
    }

    @Test
    void aFailureStopsOnlyWhatDependsOnIt() throws Exception {
        String template = template("First", "Second") + template("Other", "Last").replace("Resources:\n", "");
        create(template);
        Stack stack = service.describeStacks(STACK, REGION).getFirst();
        provisioned.clear();
        failing.add("First");

        update(template.replace("DelaySeconds: 1", "DelaySeconds: 2"));

        assertEquals("UPDATE_FAILED", stack.getStatus());
        assertEquals("The following resource(s) failed to update: [First].", stack.getStatusReason());
        assertEquals(List.of("First", "Last", "Other"), provisioned.stream().sorted().toList());
        provisioned.clear();
        failing.clear();
        update(template.replace("DelaySeconds: 1", "DelaySeconds: 2"));
        assertEquals("UPDATE_COMPLETE", stack.getStatus());
        assertEquals(List.of("First", "Second"), provisioned);
    }

    @Test
    void whatTheUpdateCreatedAndTheCallerMayNotDeleteStaysWithTheStack() throws Exception {
        Stack stack = leftFailedAfterAnUpdate();
        notDeletable.add("New");

        assertEquals("UPDATE_ROLLBACK_COMPLETE", rollBack(stack));

        assertEquals(List.of(), deleted);
        assertEquals("DELETE_FAILED", stack.getResources().get("New").getStatus());
        assertTrue(stack.getStatusReason().contains("[New (New-id)]"), stack.getStatusReason());
    }

    /**
     * "A last known stable state includes any status in a *_COMPLETE", IMPORT_COMPLETE and IMPORT_ROLLBACK_COMPLETE
     * among them (https://docs.aws.amazon.com/AWSCloudFormation/latest/APIReference/API_RollbackStack.html).
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anImportEndsInAStateTheStackGoesBackTo(boolean imported) throws Exception {
        Stack stack = leftFailedAfterAnUpdate();
        importable = imported;
        String deployed = template("First", "New").replace("DelaySeconds: 1", "DelaySeconds: 2")
                + template("Second", "Adopted").replace("Resources:\n", "")
                        .replace("Adopted:", "Adopted:\n    DeletionPolicy: Delete");
        ChangeSet adopting = new ChangeSet();
        adopting.setChangeSetId("arn:aws:cloudformation:us-east-1:000000000000:changeSet/import/id");
        adopting.setChangeSetName("import");
        adopting.setStackName(STACK);
        adopting.setStackId(stack.getStackId());
        adopting.setChangeSetType("IMPORT");
        adopting.setTemplateBody(deployed);
        adopting.setResourcesToImport(List.of(
                new ResourceToImport("AWS::SQS::Queue", "Adopted", Map.of("QueueUrl", "url"))));
        stack.getChangeSets().put("import", adopting);
        service.executeChangeSet(STACK, "import", REGION).get(10, TimeUnit.SECONDS);
        assertEquals(imported ? "IMPORT_COMPLETE" : "IMPORT_ROLLBACK_COMPLETE", stack.getStatus());
        Set<String> resources = Set.copyOf(stack.getResources().keySet());
        failing.add("Second");
        update((imported ? deployed : template("First", "New", "Second"))
                .replaceAll("DelaySeconds: .", "DelaySeconds: 3"));
        assertEquals("UPDATE_FAILED", stack.getStatus());
        failing.clear();
        provisioned.clear();

        assertEquals("UPDATE_ROLLBACK_COMPLETE", rollBack(stack));

        assertEquals(List.of(), deleted);
        assertEquals(resources, stack.getResources().keySet());
        assertEquals(List.of("First", "New", "Second"), provisioned.stream().sorted().toList());
        assertTrue(imported || stack.getTemplateBody().contains("\"DependsOn\":[\"First\"]"), stack.getTemplateBody());
        assertNull(stack.getLastStableState());
    }

    /** "This operation will delete a stack if it doesn't contain a last known stable state." */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aStackThatWasNeverStableIsDeleted(boolean afterARetry) throws Exception {
        Stack stack = leftFailedAfterItsCreate();
        if (afterARetry) {
            update(template("First", "Second", "Kept"));
            assertEquals("UPDATE_FAILED", stack.getStatus());
            assertNull(stack.getLastStableState());
            deleted.clear();
        }

        assertEquals("DELETE_COMPLETE", rollBack(stack));

        assertEquals(List.of("Second", "First"), deleted);
        assertEquals("DELETE_SKIPPED", stack.getResources().get("Kept").getStatus());
        assertNull(service.stackStatus(STACK, REGION, ACCOUNT));
    }

    @Test
    void aDeleteThatIsNotAllowedLeavesTheStackForDeleteStack() throws Exception {
        Stack stack = leftFailedAfterItsCreate();
        notDeletable.add("First");

        assertEquals("DELETE_FAILED", rollBack(stack));

        assertEquals(List.of("Second"), deleted);
        assertRefused("DELETE_FAILED");
        service.deleteStackForRequest(STACK, List.of(), REGION, null).get(10, TimeUnit.SECONDS);
        assertEquals("DELETE_COMPLETE", stack.getStatus());
    }

    @Test
    void aProtectedStackIsNotDeleted() throws Exception {
        Stack stack = leftFailedAfterItsCreate();
        service.updateTerminationProtection(STACK, true, REGION);

        AwsException refused = assertThrows(AwsException.class, () -> rollBack(stack));

        assertEquals("Stack [" + stack.getStackId() + "] cannot be deleted while TerminationProtection is enabled",
                refused.getMessage());
        assertEquals("CREATE_FAILED", stack.getStatus());
        assertEquals(List.of(), deleted);
    }

    /** The rollback of a nested stack makes a role again under the cap of the delegation that continues it. */
    @Test
    void aNestedRollbackContinuedForADelegationCarriesItsBoundary() throws Exception {
        create(nested("before", 1));
        failing.add("Last");
        failingAfter.put("Last", "Inner");
        service.createChangeSet(STACK, "update", "UPDATE", nested("after", 2) + template("Last")
                .replace("Resources:\n", "").replace("Type:", "DependsOn: Child\n    Type:"), null, Map.of(), List.of(),
                Map.of(), REGION);
        service.executeChangeSet(STACK, "update", REGION).get(10, TimeUnit.SECONDS);
        Stack stack = service.describeStacks(STACK, REGION).getFirst();
        assertEquals("UPDATE_ROLLBACK_FAILED", stack.getStatus());
        Stack child = service.describeStacks(stack.getResources().get("Child").getPhysicalId(), REGION).getFirst();
        assertEquals("UPDATE_ROLLBACK_FAILED", child.getStatus());
        failing.clear();

        forDelegation("continuing", () -> service.continueUpdateRollback(STACK, List.of(), false, REGION))
                .get(10, TimeUnit.SECONDS);

        assertEquals("UPDATE_ROLLBACK_COMPLETE", stack.getStatus(), stack::getStatusReason);
        assertEquals(Map.of("Inner", Optional.of("continuing")), putBack);
        assertEquals("continuing", child.getDelegatedRoleBoundaryArn());
    }

    /** A root whose nested stack is a queue with {@code delay}, its template the object {@code key}. */
    private String nested(String key, int delay) {
        String body = template("Inner").replace("DelaySeconds: 1", "DelaySeconds: " + delay);
        when(templates.getObject("templates", key)).thenReturn(new S3Object("templates", key,
                body.getBytes(StandardCharsets.UTF_8), "application/yaml"));
        return """
                Resources:
                  Child:
                    Type: AWS::CloudFormation::Stack
                    Properties: {TemplateURL: 'http://localhost/templates/%s'}
                """.formatted(key);
    }

    /** {@code First} and {@code New} went through, {@code Second} did not. */
    private Stack leftFailedAfterAnUpdate() throws Exception {
        create(template("First", "Second"));
        failing.add("Second");
        update(template("First", "New", "Second").replace("DelaySeconds: 1", "DelaySeconds: 2"));
        failing.clear();
        Stack stack = service.describeStacks(STACK, REGION).getFirst();
        assertEquals("UPDATE_FAILED", stack.getStatus());
        return stack;
    }

    private Stack leftFailedAfterItsCreate() throws Exception {
        failing.add("Second");
        create(template("First", "Kept", "Second").replace("Kept:", "Kept:\n    DeletionPolicy: Retain"));
        Stack stack = service.describeStacks(STACK, REGION).getFirst();
        assertEquals("CREATE_FAILED", stack.getStatus());
        return stack;
    }

    private void assertRolledBack(Stack stack, String reason) {
        assertEquals("UPDATE_ROLLBACK_COMPLETE", stack.getStatus());
        assertTrue(reason == null ? stack.getStatusReason() == null : stack.getStatusReason().startsWith(reason),
                () -> stack.getStatusReason());
        assertEquals(template("First", "Second"), stack.getTemplateBody());
        assertEquals(Set.of("First", "Second"), stack.getResources().keySet());
        assertNull(stack.getLastStableState());
        assertNull(stack.getDeployedTemplateBody());
    }

    private void assertRefused(String status) {
        AwsException refused = assertThrows(AwsException.class,
                () -> rollbackForDelegation("refused-boundary"));
        assertEquals("boundary", service.describeStacks(STACK, REGION).getFirst().getDelegatedRoleBoundaryArn());
        assertEquals("ValidationError", refused.getErrorCode());
        assertEquals("Stack:" + service.describeStacks(STACK, REGION).getFirst().getStackId() + " is in " + status
                + " state and can not be rolled back.", refused.getMessage());
    }

    private String rollBack(Stack stack) {
        CloudFormationService.ClaimedRollback rollback = rollbackForDelegation("boundary");
        assertEquals(stack.getStackId(), rollback.stackId());
        // Not for the status: a deleted stack is DELETE_COMPLETE a moment before its name is free.
        await().atMost(Duration.ofSeconds(10)).until(() -> rollback.done().isDone());
        assertEquals("User Initiated", stack.eventsSnapshot().stream()
                .filter(event -> stack.getStackId().equals(event.getPhysicalResourceId()) && Set.of(
                        "UPDATE_ROLLBACK_IN_PROGRESS", "DELETE_IN_PROGRESS").contains(event.getResourceStatus()))
                .map(StackEvent::getResourceStatusReason).findFirst().orElseThrow());
        return stack.getStatus();
    }

    /** RollbackStack, asked for by a caller whose delegation puts {@code boundary} on roles. */
    private CloudFormationService.ClaimedRollback rollbackForDelegation(String boundary) {
        return forDelegation(boundary, () -> service.rollbackStack(STACK, false, REGION, null, null));
    }

    private static <T> T forDelegation(String boundary, Supplier<T> request) {
        ExecutionIdentity caller = new ExecutionIdentity(
                CallerArns.accountRoot("arn:aws:iam::" + ACCOUNT + ":root", ACCOUNT), CallerContext.accountRoot());
        return CloudFormationExecutionScope.call(caller.withRoleBoundary(boundary), request);
    }

    private void create(String template) throws Exception {
        service.createChangeSet(STACK, "create", "CREATE", template, null, Map.of(), List.of(), Map.of(), REGION);
        service.executeCreateChangeSet(STACK, "create", REGION, true).get(10, TimeUnit.SECONDS);
    }

    private void update(String template) throws Exception {
        service.createChangeSet(STACK, "update", "UPDATE", template, null, Map.of(), List.of(), Map.of(), REGION);
        service.executeChangeSetForRequest(STACK, "update", REGION, true, null).get(10, TimeUnit.SECONDS);
    }

    /** A queue per name, each made after the one before it. */
    private static String template(String... names) {
        StringBuilder template = new StringBuilder("Resources:\n");
        for (int i = 0; i < names.length; i++) {
            template.append("  ").append(names[i]).append(":\n    Type: AWS::SQS::Queue\n");
            if (i > 0) {
                template.append("    DependsOn: ").append(names[i - 1]).append('\n');
            }
            template.append("    Properties: {DelaySeconds: 1}\n");
        }
        return template.toString();
    }

    private StackResource resource(String logicalId, String type) {
        StackResource resource = new StackResource();
        resource.setLogicalId(logicalId);
        resource.setResourceType(type);
        resource.setPhysicalId(logicalId + "-id");
        resource.setStatus(failing.contains(logicalId) ? "CREATE_FAILED" : "CREATE_COMPLETE");
        if (failing.contains(logicalId)) {
            resource.setStatusReason("refused");
            resource.getAttributes().put(CfnRollback.ROLLBACK_OWNED_ATTR, "true");
        }
        return resource;
    }
}
