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

    private static String queue(String logicalId, String name, String members) {
        return """
                "%s": {"Type": "%s", %s"Properties": {"QueueName": "%s"}}"""
                .formatted(logicalId, QUEUE, members, name);
    }
}
