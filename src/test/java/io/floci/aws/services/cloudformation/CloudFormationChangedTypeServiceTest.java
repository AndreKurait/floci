package io.floci.aws.services.cloudformation;

import io.floci.aws.services.cloudformation.model.ChangeSet;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackInstance;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.model.StackSetOperation;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static io.floci.aws.testing.AwsRefusals.assertRefused;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CloudFormation refuses an update that gives a logical ID another type. The queue {@code orders} is not the stack's,
 * whose parameter has the same name.
 */
class CloudFormationChangedTypeServiceTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String STACK = "changed-type";
    private static final String PARAMETER = "AWS::SSM::Parameter";
    private static final String QUEUE = "AWS::SQS::Queue";
    private static final String ORDERS = parameter("Orders", "orders");
    private static final String CHANGED = queue("Orders", "invoices", "");
    private static final String NEVER = "\"Condition\": \"Never\", ";
    private static final String REFUSED = "Update of resource type is not permitted. The new template modifies "
            + "resource type of the following resources: [Orders]";

    /** Each entity there is, by its type and name. */
    private final Set<String> entities = new HashSet<>(Set.of(QUEUE + " orders"));
    private final CloudFormationService service = CloudFormationServiceFixture.create(new ByName());
    private boolean refusesDeletes;

    /** Makes each resource under the name its template gives it, and deletes by that name. */
    private final class ByName implements CfnResourceProvisioner {
        @Override
        public Set<String> resourceTypes() {
            return Set.of(PARAMETER, QUEUE);
        }

        @Override
        public void provision(StackResource resource, JsonNode properties, ProvisionContext ctx) {
            String name = ctx.resolveOptional(properties, PARAMETER.equals(resource.getResourceType())
                    ? "Name" : "QueueName");
            if ("refused".equals(name)) {
                throw new IllegalStateException("Not a name");
            }
            entities.add(resource.getResourceType() + " " + name);
            resource.setPhysicalId(name);
            resource.getAttributes().put("Arn", name + ctx.resolveOptional(properties, "DelaySeconds"));
        }

        @Override
        public void delete(String resourceType, String physicalId, String region) {
            if (refusesDeletes) {
                throw new IllegalStateException("In use");
            }
            entities.remove(resourceType + " " + physicalId);
        }

        @Override
        public boolean rollbackUpdate(StackResource resource) {
            return true;
        }
    }

    @AfterEach
    void stopService() {
        service.stop();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anUpdateThatChangesATypeIsRefused(boolean changeSet) throws Exception {
        deploy("CREATE", template(ORDERS));

        assertRefused("ValidationError", REFUSED, () -> request("refused", changeSet, template(CHANGED)));

        assertEquals("CREATE_COMPLETE", stack().getStatus());
        assertOnlyTheParameterIsTheStacks();
    }

    @Test
    void aTypeThatATransformedTemplateChangesFailsTheChangeSet() throws Exception {
        deploy("CREATE", template(ORDERS));
        String changed = template(CHANGED).replaceFirst("\\{", "{\"Transform\": \"AWS::Serverless-2016-10-31\", ");

        ChangeSet failed = request("transformed", true, changed);

        assertEquals("FAILED", failed.getStatus());
        assertEquals("UNAVAILABLE", failed.getExecutionStatus());
        assertEquals(REFUSED, failed.getStatusReason());
        assertRefused("ValidationError", REFUSED, () -> request("update", false, changed));
        assertOnlyTheParameterIsTheStacks();
    }

    @Test
    void aDefinitionWhoseConditionIsFalseOnlyRemovesTheFormerResource() throws Exception {
        deploy("CREATE", template(ORDERS));

        deploy("UPDATE", withNever(template(queue("Orders", "invoices", NEVER))));

        assertEquals("UPDATE_COMPLETE", stack().getStatus());
        assertEquals(Set.of(QUEUE + " orders"), entities);
    }

    /** The template of the stack names the new type, and the stack still has the former resource. */
    @Test
    void aFormerResourceWhoseRemovalFailedKeepsItsType() throws Exception {
        deploy("CREATE", template(ORDERS));
        refusesDeletes = true;
        deploy("UPDATE", withNever(template(queue("Orders", "invoices", NEVER))));
        refusesDeletes = false;
        assertEquals("UPDATE_COMPLETE", stack().getStatus());
        assertEquals("DELETE_FAILED", stack().getResources().get("Orders").getStatus());

        assertRefused("ValidationError", REFUSED, () -> request("refused", false, template(CHANGED)));
        deploy("UPDATE", template(ORDERS));

        assertEquals("UPDATE_COMPLETE", stack().getStatus());
        assertOnlyTheParameterIsTheStacks();
    }

    /** The call goes on after the first instance, so each tells why it was not updated. */
    @Test
    void everyInstanceOfAStackSetTellsTheReason() {
        List<String> regions = List.of(REGION, "eu-west-1");
        StackSetService stackSets = new StackSetService(service, new InMemoryStorageFactory(ACCOUNT));
        stackSets.createStackSet(STACK, template(ORDERS), Map.of(), List.of(), Map.of(), null);
        stackSets.createStackInstances(STACK, List.of(ACCOUNT), regions);

        StackSetOperation operation = stackSets.updateStackSet(STACK, template(CHANGED), null, null, null, null);

        assertEquals("FAILED", operation.getStatus());
        for (String region : regions) {
            StackInstance instance = stackSets.describeStackInstance(STACK, ACCOUNT, region);
            assertEquals("FAILED: " + REFUSED, instance.getDetailedStatus() + ": " + instance.getStatusReason());
        }
        assertEquals(Set.of(PARAMETER + " orders", QUEUE + " orders"), entities);
        stackSets.deleteStackInstances(STACK, List.of(ACCOUNT), regions, false);
        assertEquals(Set.of(QUEUE + " orders"), entities);
    }

    /** A change set can have been made before the stack had the resource. */
    @ParameterizedTest
    @CsvSource({"false, UPDATE_ROLLBACK_COMPLETE", "true, UPDATE_FAILED"})
    void aChangeSetThatWasMadeEarlierChangesNothing(boolean disablesRollback, String ended) throws Exception {
        deploy("CREATE", template(parameter("First", "first")));
        request("earlier", true, template(parameter("First", "first"), CHANGED));
        deploy("UPDATE", template(parameter("First", "first"), ORDERS));

        execute("earlier", disablesRollback);

        assertEquals(ended, stack().getStatus());
        assertTrue(service.describeStackEvents(STACK, REGION).stream()
                .anyMatch(event -> REFUSED.equals(event.getResourceStatusReason())));
        if (disablesRollback) {
            deployPaused(template(parameter("First", "first"), ORDERS));
            assertEquals("UPDATE_COMPLETE", stack().getStatus());
        }
        assertEquals(Set.of(PARAMETER + " first", PARAMETER + " orders", QUEUE + " orders"), entities);
    }

    @Test
    void aStackLeftFailedKeepsItsTypesButNotThoseOfAFailedCreate() throws Exception {
        deploy("CREATE", template(ORDERS));
        deployPaused(template(ORDERS, parameter("Later", "refused")));
        assertEquals("UPDATE_FAILED", stack().getStatus());

        assertRefused("ValidationError", REFUSED, () -> request("refused", false, template(CHANGED)));
        deployPaused(template(ORDERS, queue("Later", "later", "")));

        assertEquals("UPDATE_COMPLETE", stack().getStatus());
        assertEquals(Set.of(PARAMETER + " orders", QUEUE + " later", QUEUE + " orders"), entities);
    }

    @Test
    void aStackLeftFailedGoesOnWithTheTypeItsStableTemplateMadeNothingOf() throws Exception {
        String first = parameter("First", "first");
        deploy("CREATE", withNever(template(first, parameter("Orders", "orders", NEVER))));
        deployPaused(template(first, CHANGED, parameter("Later", "refused", "\"DependsOn\": \"Orders\", ")));
        assertEquals("UPDATE_FAILED", stack().getStatus());
        assertEquals("invoices", stack().getResources().get("Orders").getPhysicalId());

        assertRefused("ValidationError", REFUSED, () -> request("refused", false, template(first, ORDERS)));
        deployPaused(template(first, CHANGED));

        assertEquals("UPDATE_COMPLETE", stack().getStatus());
        assertEquals(Set.of(PARAMETER + " first", QUEUE + " invoices", QUEUE + " orders"), entities);
    }

    /** An earlier version let the update that is left failed change the type. */
    @ParameterizedTest
    @CsvSource({"false, UPDATE_COMPLETE", "true, UPDATE_ROLLBACK_COMPLETE"})
    void aStackLeftFailedWithAnotherTypeGoesBack(boolean rollsBack, String ended) throws Exception {
        deploy("CREATE", template(ORDERS));
        String later = parameter("Later", "refused", "\"DependsOn\": \"Orders\", ");
        deployPaused(template(ORDERS.replace("\"a\"", "\"b\""), later));
        stack().getResources().get("Orders").setResourceType(QUEUE);
        stack().setTemplateBody(template(CHANGED, later));

        if (rollsBack) {
            service.rollbackStack(STACK, false, REGION, null);
            await().atMost(Duration.ofSeconds(30)).until(() -> ended.equals(stack().getStatus()));
        } else {
            deployPaused(template(ORDERS));
        }

        assertEquals(ended, stack().getStatus());
        assertEquals(PARAMETER, stack().getResources().get("Orders").getResourceType());
        assertOnlyTheParameterIsTheStacks();
    }

    /** An earlier version let an update change the type, and its rollback put back everything else. */
    @ParameterizedTest
    @ValueSource(strings = {"delete", "remove", "update"})
    void aResourceThatWasLeftWithAnotherTypeIsDeletedAsWhatItIs(String how) throws Exception {
        String other = parameter("Other", "other");
        deploy("CREATE", template(ORDERS));
        stack().getResources().get("Orders").setResourceType(QUEUE);

        if ("remove".equals(how)) {
            deploy("UPDATE", template(other));
            assertEquals(Set.of(PARAMETER + " other", QUEUE + " orders"), entities);
        } else if ("update".equals(how)) {
            deploy("UPDATE", template(ORDERS, other));
            assertEquals(PARAMETER, stack().getResources().get("Orders").getResourceType());
        }
        service.deleteStack(STACK, REGION, ACCOUNT).get(30, TimeUnit.SECONDS);
        assertEquals(Set.of(QUEUE + " orders"), entities);
    }

    /** With an earlier version a skipped resource kept the type and the ID of the failed update, or its type alone. */
    @ParameterizedTest
    @CsvSource({"delete, orders", "delete, invoices", "remove, orders", "remove, invoices", "leave, orders",
            "leave, invoices", "change, orders", "change, invoices"})
    void aResourceThatAnEarlierRollbackSkippedIsNeverDeleted(String how, String physicalId) throws Exception {
        String other = parameter("Other", "other");
        deploy("CREATE", template(ORDERS));
        entities.addAll(Set.of(PARAMETER + " invoices", QUEUE + " invoices"));
        Stack stack = stack();
        skip(stack.getResources().get("Orders"), physicalId);

        switch (how) {
            case "remove" -> deploy("UPDATE", template(other));
            case "leave" -> {
                deploy("UPDATE", template(ORDERS, other));
                assertEquals(physicalId, stack.getResources().get("Orders").getPhysicalId());
            }
            case "change" -> {
                deploy("UPDATE", template(parameter("Orders", "renamed"), other));
                assertEquals("renamed", stack.getResources().get("Orders").getPhysicalId());
                assertEquals(PARAMETER, stack.getResources().get("Orders").getResourceType());
            }
            default -> assertEquals("delete", how);
        }
        assertEquals("delete".equals(how) ? "CREATE_COMPLETE" : "UPDATE_COMPLETE", stack.getStatus());
        service.deleteStack(STACK, REGION, ACCOUNT).get(30, TimeUnit.SECONDS);
        assertEquals(Set.of(PARAMETER + " orders", QUEUE + " orders", PARAMETER + " invoices", QUEUE + " invoices"),
                entities);
        assertTrue(hasEvent(stack, "Orders", "DELETE_SKIPPED"));
    }

    /** The preview of the update cannot tell that the ARN it reads moves. */
    @ParameterizedTest
    @CsvSource({"true, UPDATE_COMPLETE", "false, UPDATE_ROLLBACK_COMPLETE"})
    void aSkippedResourceThatReadsWhatTheUpdateMovesIsMadeAnew(boolean succeeds, String ended) throws Exception {
        String reads = ORDERS.replace("\"a\"", "{\"Fn::GetAtt\": [\"Clock\", \"Arn\"]}");
        String reader = parameter("Reader", "reader").replace("\"a\"", "{\"Ref\": \"Orders\"}");
        String later = parameter("Later", succeeds ? "later" : "refused", "\"DependsOn\": \"Reader\", ");
        deploy("CREATE", template(clock(1), reads, reader));
        entities.remove(PARAMETER + " orders");
        entities.addAll(Set.of(PARAMETER + " invoices", QUEUE + " invoices"));
        Stack stack = stack();
        skip(stack.getResources().get("Orders"), "invoices");

        deploy("UPDATE", template(clock(2), reads, reader, later));

        assertEquals(ended, stack.getStatus());
        assertTrue(hasEvent(stack, "Orders", "DELETE_SKIPPED"));
        assertTrue(hasEvent(stack, "Reader", "UPDATE_COMPLETE"));
        assertEquals(succeeds, entities.contains(PARAMETER + " orders"));
        service.deleteStack(STACK, REGION, ACCOUNT).get(30, TimeUnit.SECONDS);
        assertEquals(Set.of(QUEUE + " orders", PARAMETER + " invoices", QUEUE + " invoices"), entities);
    }

    /** The update that fails first did not touch it, so the stack still has it. */
    @Test
    void aSkippedResourceStaysWithTheStackWhereTheUpdateFailsBeforeIt() throws Exception {
        deploy("CREATE", template(ORDERS));
        skip(stack().getResources().get("Orders"), "invoices");

        deploy("UPDATE", template(parameter("First", "refused"),
                parameter("Orders", "renamed", "\"DependsOn\": \"First\", ")));

        assertEquals("UPDATE_ROLLBACK_COMPLETE", stack().getStatus());
        assertEquals("invoices", stack().getResources().get("Orders").getPhysicalId());
        assertEquals(Set.of(PARAMETER + " orders", QUEUE + " orders"), entities);
    }

    @ParameterizedTest
    @ValueSource(strings = {"delete", "update", "roll back"})
    void aSkippedResourceOfAStackThatIsLeftFailedIsNeverDeleted(String how) throws Exception {
        deploy("CREATE", template(ORDERS));
        entities.addAll(Set.of(PARAMETER + " invoices", QUEUE + " invoices"));
        Stack stack = stack();
        skip(stack.getResources().get("Orders"), "invoices");
        deployPaused(template(ORDERS, parameter("Later", "refused")));
        assertEquals("UPDATE_FAILED", stack.getStatus());

        String renamed = parameter("Orders", "renamed");
        if ("update".equals(how)) {
            deployPaused(template(renamed, parameter("Later", "later")));
            assertEquals("UPDATE_COMPLETE", stack.getStatus());
            assertEquals("renamed", stack.getResources().get("Orders").getPhysicalId());
        } else if ("roll back".equals(how)) {
            deployPaused(template(renamed, parameter("Later", "refused", "\"DependsOn\": \"Orders\", ")));
            assertEquals("UPDATE_FAILED", stack.getStatus());
            service.rollbackStack(STACK, false, REGION, null);
            await().atMost(Duration.ofSeconds(30)).until(() -> "UPDATE_ROLLBACK_COMPLETE".equals(stack.getStatus()));
        }
        service.deleteStack(STACK, REGION, ACCOUNT).get(30, TimeUnit.SECONDS);
        assertEquals(Set.of(PARAMETER + " orders", QUEUE + " orders", PARAMETER + " invoices", QUEUE + " invoices"),
                entities);
        assertTrue(hasEvent(stack, "Orders", "DELETE_SKIPPED"));
    }

    /** As an earlier version left a resource whose type the update had changed, when its rollback skipped it. */
    private static void skip(StackResource resource, String physicalId) {
        resource.setResourceType(QUEUE);
        resource.setPhysicalId(physicalId);
        resource.setStatus("UPDATE_COMPLETE");
        resource.setStatusReason("Resource skipped during UpdateRollback");
    }

    private static boolean hasEvent(Stack stack, String logicalId, String status) {
        return stack.eventsSnapshot().stream().anyMatch(event -> logicalId.equals(event.getLogicalResourceId())
                && status.equals(event.getResourceStatus()));
    }

    private void assertOnlyTheParameterIsTheStacks() throws Exception {
        assertEquals("orders", stack().getResources().get("Orders").getPhysicalId());
        assertEquals(Set.of(PARAMETER + " orders", QUEUE + " orders"), entities);
        service.deleteStack(STACK, REGION, ACCOUNT).get(30, TimeUnit.SECONDS);
        assertEquals(Set.of(QUEUE + " orders"), entities);
    }

    private void deploy(String kind, String template) throws Exception {
        CloudFormationServiceFixture.deploy(service, STACK, kind, template);
    }

    private void deployPaused(String template) throws Exception {
        String name = "paused-" + System.nanoTime();
        request(name, false, template);
        execute(name, true);
    }

    /** What CreateChangeSet does, or UpdateStack before it answers. */
    private ChangeSet request(String name, boolean changeSet, String template) {
        return changeSet
                ? service.createChangeSetForRequest(STACK, name, "UPDATE", template, null, Map.of(), List.of(),
                        List.of(), Map.of(), REGION)
                : service.createChangeSet(STACK, name, "UPDATE", template, null, Map.of(), List.of(), Map.of(), REGION);
    }

    private void execute(String name, boolean disablesRollback) throws Exception {
        service.executeChangeSetWithToken(STACK, name, REGION, null, null, disablesRollback)
                .get(30, TimeUnit.SECONDS);
    }

    private Stack stack() {
        return CloudFormationServiceFixture.stack(service, STACK);
    }

    private static String template(String... resources) {
        return "{\"Resources\": {" + String.join(", ", resources) + "}}";
    }

    private static String withNever(String template) {
        return template.replaceFirst("\\{", "{\"Conditions\": {\"Never\": {\"Fn::Equals\": [\"a\", \"b\"]}}, ");
    }

    private static String parameter(String logicalId, String name) {
        return parameter(logicalId, name, "");
    }

    private static String parameter(String logicalId, String name, String members) {
        return """
                "%s": {"Type": "%s", %s"Properties": {"Name": "%s", "Type": "String", "Value": "a"}}"""
                .formatted(logicalId, PARAMETER, members, name);
    }

    private static String clock(int delay) {
        return queue("Clock", "clock", "").replace("\"clock\"", "\"clock\", \"DelaySeconds\": " + delay);
    }

    private static String queue(String logicalId, String name, String members) {
        return """
                "%s": {"Type": "%s", %s"Properties": {"QueueName": "%s"}}"""
                .formatted(logicalId, QUEUE, members, name);
    }
}
