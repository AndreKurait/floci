package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.model.StackSet;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext;
import io.floci.aws.testing.AllowingAuthorizers;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.restassured.path.xml.XmlPath;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What becomes of the stacks and stack sets whose template is from before its shape was checked: it stays theirs, and
 * only another one is refused.
 */
class KeptTemplateShapeTest {

    private static final String REGION = "us-east-1";
    private static final String OTHER = "us-west-2";
    private static final String ACCOUNT = "000000000000";
    private static final String NAME = "older";
    private static final String TEMPLATE = "Resources: {First: {Type: AWS::Test::Resource}}\n";
    private static final String OLDER = TEMPLATE + "Outputs: {the-name: {Value: x}}\n";
    private static final String REFUSAL = "Template format error: Outputs name '%s' is non alphanumeric.";

    private final CloudFormationService service = CloudFormationServiceFixture.create(new TestResources());
    private final StackSetService stackSets = new StackSetService(service, new InMemoryStorageFactory(ACCOUNT), null,
            new RegionResolver(REGION, ACCOUNT), AllowingAuthorizers.allowStackRoles(), Clock.systemUTC());

    @ParameterizedTest
    @ValueSource(strings = {OLDER, TEMPLATE + "Conditions: {A: {Condition: B}, B: {'Fn::Equals': [a, a]}}\n"
            + "Outputs: {Out: {Value: {'Fn::If': [C, a, b]}}}\n"})
    void anUpdateWithTheTemplateTheStackHasIsNotRefused(String template) throws Exception {
        assertEquals(200, answer("CreateStack", Map.of("TemplateBody", TEMPLATE)).getStatus());
        await("CREATE_COMPLETE");
        Stack stack = CloudFormationServiceFixture.stack(service, NAME);
        stack.setTemplateBody(template);
        stack.setOriginalTemplateBody(template);

        for (Map<String, String> kept : List.of(Map.of("TemplateBody", template),
                Map.of("UsePreviousTemplate", "true"))) {
            Map<String, String> tagged = new HashMap<>(kept);
            tagged.put("Tags.member.1.Key", "given");
            tagged.put("Tags.member.1.Value", kept.keySet().iterator().next());
            assertEquals(200, answer("UpdateStack", tagged).getStatus());
            await("UPDATE_COMPLETE");
            tagged.put("Tags.member.1.Value", "by a change set");
            tagged.put("ChangeSetName", "tagged-" + kept.keySet().iterator().next());
            assertEquals(200, answer("CreateChangeSet", tagged).getStatus());
        }
    }

    @Test
    void anotherTemplateOfTheWrongShapeIsRefused() throws Exception {
        assertEquals(200, answer("CreateStack", Map.of("TemplateBody", TEMPLATE)).getStatus());
        await("CREATE_COMPLETE");
        CloudFormationServiceFixture.stack(service, NAME).setOriginalTemplateBody(OLDER);

        assertEquals(REFUSAL.formatted("a-name"),
                refusal("UpdateStack", Map.of("TemplateBody", OLDER.replace("the-name", "a-name"))));
        assertEquals("CREATE_COMPLETE", CloudFormationServiceFixture.stack(service, NAME).getStatus());
    }

    @Test
    void theTemplateOfAStackSetIsKeptByItsUpdatesItsInstancesAndItsSummary() {
        String given = refusal("CreateStackSet", Map.of("TemplateBody", OLDER));
        assertTrue(given.startsWith(REFUSAL.formatted("the-name")), given);
        answer("CreateStackSet", Map.of("TemplateBody", TEMPLATE));
        StackSet stackSet = stackSets.describeStackSet(NAME);
        stackSet.setTemplateBody(OLDER);
        assertEquals(OLDER, stackSets.describeStackSet(NAME).getTemplateBody());

        assertEquals("SUCCEEDED", operation("CreateStackInstances", Map.of("Accounts.member.1", ACCOUNT,
                "Regions.member.1", REGION, "Regions.member.2", OTHER)));
        assertEquals("SUCCEEDED", operation("UpdateStackSet", Map.of("UsePreviousTemplate", "true",
                "Tags.member.1.Key", "team", "Tags.member.1.Value", "a")));
        assertEquals("SUCCEEDED", operation("UpdateStackSet", Map.of("TemplateBody", OLDER, "Tags.member.1.Key",
                "team", "Tags.member.1.Value", "b")));

        assertTrue(stackSets.listStackInstances(NAME, null, null).stream().map(instance -> service.describeStacks(
                        instance.getStackName(), instance.getRegion(), ACCOUNT).getFirst())
                .allMatch(stack -> "b".equals(stack.tagsSnapshot().get("team"))));
        String another = refusal("UpdateStackSet", Map.of("TemplateBody", OLDER.replace("the-name", "a-name")));
        assertTrue(another.startsWith(REFUSAL.formatted("a-name")), another);
        assertEquals(200, answer("GetTemplateSummary", Map.of()).getStatus());
    }

    private String operation(String action, Map<String, String> members) {
        Response answer = answer(action, members);
        assertEquals(200, answer.getStatus(), () -> String.valueOf(answer.getEntity()));
        return stackSets.listStackSetOperations(NAME).getFirst().getStatus();
    }

    private String refusal(String action, Map<String, String> members) {
        try (Response answer = answer(action, members)) {
            assertEquals(400, answer.getStatus());
            return StackSetRequests.value(XmlPath.from((String) answer.getEntity()), "Message");
        } catch (AwsException e) {
            return e.getMessage();
        }
    }

    /** Asks for the stack {@link #NAME}, or for the stack set of that name. */
    private Response answer(String action, Map<String, String> members) {
        MultivaluedHashMap<String, String> request = new MultivaluedHashMap<>(members);
        boolean isOfStack = "CreateStack".equals(action) || "UpdateStack".equals(action)
                || "CreateChangeSet".equals(action);
        request.putSingle(isOfStack ? "StackName" : "StackSetName", NAME);
        return new CloudFormationQueryHandler(service, stackSets).handle(action, request, REGION);
    }

    private void await(String status) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (CloudFormationServiceFixture.stack(service, NAME).getStatus().endsWith("_IN_PROGRESS")
                && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertEquals(status, CloudFormationServiceFixture.stack(service, NAME).getStatus());
    }

    private static final class TestResources implements CfnResourceProvisioner {

        @Override
        public Set<String> resourceTypes() {
            return Set.of("AWS::Test::Resource");
        }

        @Override
        public void provision(StackResource resource, JsonNode properties, ProvisionContext ctx) {
            resource.setPhysicalId("made-" + resource.getLogicalId());
        }

        @Override
        public void delete(String resourceType, String physicalId, String region) {
        }
    }
}
