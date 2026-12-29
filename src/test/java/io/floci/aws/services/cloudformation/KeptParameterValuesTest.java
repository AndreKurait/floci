package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackInstance;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.testing.AllowingAuthorizers;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.restassured.path.xml.XmlPath;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What an update makes of the values a stack has from before they were checked: its deployed template refuses them, and
 * they don't stop it.
 */
class KeptParameterValuesTest {

    private static final String REGION = "us-east-1";
    private static final String OTHER = "us-west-2";
    private static final String ACCOUNT = "000000000000";
    private static final String STACK = "older";
    private static final String CHILD = STACK + "-Child";
    private static final String SET = "older-set";
    private static final String BETA = "Type: String, AllowedValues: [beta]";
    private static final String NOT_ALLOWED = "Parameter 'P' must be one of AllowedValues";
    private static final String PARENT = """
            Resources:
              Child:
                Type: AWS::CloudFormation::Stack
                Properties: {TemplateURL: 'http://localhost/templates/child.yaml', Parameters: {P: %s}}
            """;

    private final S3Service templates = mock(S3Service.class);
    private final CloudFormationService service = CloudFormationServiceFixture.create(templates,
            mock(StackNotifications.class), new TestResources());
    private StackSetService stackSets;

    @BeforeEach
    void createStackSets() {
        stackSets = new StackSetService(service, new InMemoryStorageFactory(ACCOUNT), null,
                new RegionResolver(REGION, ACCOUNT), AllowingAuthorizers.allowStackRoles(), Clock.systemUTC());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        BETA + " | test",
        "Type: String, AllowedPattern: '[0-9]{12}' | 0",
        "Type: String, MinLength: 3 | ab",
        "Type: Number, MaxValue: 5 | 6",
        "Type: String, AllowedValues: [beta], ConstraintDescription: beta alone. | test",
    })
    void aTagAloneIsPutOnAStackWithAValueItsTemplateRefuses(String declaration, String value) throws Exception {
        String template = template(declaration);
        leave(template, value);

        update(Map.of("UsePreviousTemplate", "true", "Parameters.member.1.ParameterKey", "P",
                "Parameters.member.1.UsePreviousValue", "true", "Tags.member.1.Key", "team",
                "Tags.member.1.Value", "a"));
        update(given(template + "  Second: {Type: AWS::Test::Resource}\n", "P", value));

        assertEquals(value, stack(STACK).parametersSnapshot().get("P"));
        assertEquals("a", stack(STACK).tagsSnapshot().get("team"));
    }

    @Test
    void anotherWrongValueIsRefused() throws Exception {
        leave(template(BETA), "test");

        assertEquals(NOT_ALLOWED, refusal(given(template(BETA), "P", "prod")));
        assertEquals("Parameters: [Q] do not exist in the template",
                refusal(given(template(BETA), "P", "test", "Q", "x")));
    }

    @Test
    void aConstraintThatIsNewInTheTemplateRefusesTheKeptValue() throws Exception {
        leave(template("Type: String"), "test");

        assertEquals(NOT_ALLOWED, refusal(Map.of("TemplateBody", template(BETA), "Parameters.member.1.ParameterKey",
                "P", "Parameters.member.1.UsePreviousValue", "true")));
    }

    @Test
    void aValueTheDeployedTemplateDoesNotDeclareEitherIsTaken() throws Exception {
        String undeclared = "Parameters: [P] do not exist in the template";
        String template = "Resources:\n  First: {Type: AWS::Test::Resource}\n";
        String changed = template + "  Second: {Type: AWS::Test::Resource}\n";
        leave(template("Type: String"), "test");
        assertEquals(undeclared, refusal(given(changed, "P", "test")));
        leaveWith(stack(STACK), template);
        assertEquals(undeclared, refusal(given(changed, "P", "prod")));

        update(given(changed, "P", "test"));
    }

    /** The Default 000000000000 is 0 once YAML has read it. */
    @Test
    void theValueOfADefaultWithoutQuotesIsKeptWhenTheDefaultChanges() throws Exception {
        String account = "Type: String, AllowedPattern: '[0-9]{12}', Default: ";
        create(Map.of("TemplateBody", template(account + "000000000000")));
        Map<String, String> kept = Map.of("Parameters.member.1.ParameterKey", "P",
                "Parameters.member.1.UsePreviousValue", "true");

        for (String next : List.of("'111111111111'", "'222222222222'")) {
            Map<String, String> request = new HashMap<>(kept);
            request.put("TemplateBody", template(account + next) + "  T" + next.charAt(1)
                    + ": {Type: AWS::Test::Resource}\n");
            update(request);
            assertEquals("0", stack(STACK).parametersSnapshot().get("P"));
        }
    }

    @Test
    void aTagOfTheParentReachesANestedStackWithAValueItsTemplateRefuses() throws Exception {
        childTemplate(template("Type: String"));
        create(Map.of("TemplateBody", PARENT.formatted("test")));
        childTemplate(template(BETA));
        leaveWith(stack(CHILD), template(BETA));

        update(Map.of("TemplateBody", PARENT.formatted("test"), "Tags.member.1.Key", "team",
                "Tags.member.1.Value", "a"));

        assertEquals("a", stack(CHILD).tagsSnapshot().get("team"));
        run("UpdateStack", Map.of("TemplateBody", PARENT.formatted("prod")), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("test", stack(CHILD).parametersSnapshot().get("P"));
    }

    @Test
    void anInstanceKeepsAValueItsTemplateRefusesAndARefusedOneFailsAlone() {
        when(templates.getObject(anyString(), any())).thenThrow(new AssertionError("no template is read"));
        stackSet("CreateStackSet", template("Type: String"), "test", Map.of());
        assertEquals("SUCCEEDED", stackSet("CreateStackInstances", null, null, Map.of("Regions.member.1", REGION)));
        leaveWith(instanceStack(REGION), template(BETA));

        String tolerated = stackSet("UpdateStackSet", template(BETA), "test", Map.of("Tags.member.1.Key", "team",
                "Tags.member.1.Value", "a"));
        assertEquals("SUCCEEDED", tolerated);
        assertEquals("us-east-1 CURRENT SUCCEEDED null", instances());
        assertEquals("a", instanceStack(REGION).tagsSnapshot().get("team"));

        assertEquals("SUCCEEDED", stackSet("CreateStackInstances", null, null, Map.of("Regions.member.1", OTHER,
                "ParameterOverrides.member.1.ParameterKey", "P", "ParameterOverrides.member.1.ParameterValue",
                "beta")));
        assertEquals("SUCCEEDED", stackSet("UpdateStackSet", template(BETA), "prod", Map.of("Tags.member.1.Key",
                "team", "Tags.member.1.Value", "b", "OperationPreferences.FailureToleranceCount", "1",
                "OperationPreferences.RegionOrder.member.1", REGION,
                "OperationPreferences.RegionOrder.member.2", OTHER)));
        assertEquals("us-east-1 OUTDATED FAILED " + NOT_ALLOWED + ", us-west-2 CURRENT SUCCEEDED null", instances());
        assertEquals("a", instanceStack(REGION).tagsSnapshot().get("team"));
        assertEquals("b", instanceStack(OTHER).tagsSnapshot().get("team"));
    }

    @Test
    void anInstanceThatIsRefusedAtItsCreationHasNoStackAndIsDeleted() {
        stackSet("CreateStackSet", template(BETA), "test", Map.of());

        assertEquals("FAILED", stackSet("CreateStackInstances", null, null, Map.of("Regions.member.1", REGION)));

        assertEquals("us-east-1 OUTDATED FAILED " + NOT_ALLOWED, instances());
        assertTrue(stackSets.listStackInstances(SET, null, null).stream().allMatch(i -> i.getStackId() == null));
        assertEquals("SUCCEEDED", stackSet("DeleteStackInstances", null, null, Map.of("Regions.member.1", REGION,
                "RetainStacks", "false")));
        assertEquals("", instances());
    }

    /** The stack as an older version left it: made with {@code value}, which its template refuses. */
    private void leave(String template, String value) throws Exception {
        create(given(template("Type: String"), "P", value));
        leaveWith(stack(STACK), template);
    }

    private static void leaveWith(Stack stack, String template) {
        stack.setTemplateBody(template);
        stack.setOriginalTemplateBody(template);
    }

    private void childTemplate(String template) {
        when(templates.getObject("templates", "child.yaml")).thenAnswer(call -> new S3Object("templates",
                "child.yaml", template.getBytes(StandardCharsets.UTF_8), "application/yaml"));
    }

    private static String template(String declaration) {
        return "Parameters: {P: {" + declaration + "}}\nResources:\n  First: {Type: AWS::Test::Resource}\n";
    }

    private static Map<String, String> given(String template, String... values) {
        Map<String, String> request = new HashMap<>(Map.of("TemplateBody", template));
        for (int i = 0; i < values.length; i += 2) {
            String member = "Parameters.member." + (i / 2 + 1);
            request.put(member + ".ParameterKey", values[i]);
            request.put(member + ".ParameterValue", values[i + 1]);
        }
        return request;
    }

    private void create(Map<String, String> members) throws Exception {
        run("CreateStack", members, "CREATE_COMPLETE");
    }

    private void update(Map<String, String> members) throws Exception {
        run("UpdateStack", members, "UPDATE_COMPLETE");
    }

    private void run(String action, Map<String, String> members, String status) throws Exception {
        Response answer = CloudFormationServiceFixture.query(service, action, named(members), REGION);
        assertEquals(200, answer.getStatus(), () -> String.valueOf(answer.getEntity()));
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (stack(STACK).getStatus().endsWith("_IN_PROGRESS") && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertEquals(status, stack(STACK).getStatus());
    }

    private String refusal(Map<String, String> members) {
        try (Response answer = CloudFormationServiceFixture.query(service, "UpdateStack", named(members), REGION)) {
            assertEquals(400, answer.getStatus());
            return StackSetRequests.value(XmlPath.from((String) answer.getEntity()), "Message");
        } catch (AwsException e) {
            return e.getMessage();
        }
    }

    private static Map<String, String> named(Map<String, String> members) {
        Map<String, String> request = new HashMap<>(members);
        request.put("StackName", STACK);
        return request;
    }

    private Stack stack(String name) {
        return CloudFormationServiceFixture.stack(service, name);
    }

    /** Does {@code action} on {@link #SET} and returns how its operation ended, if it is one. */
    private String stackSet(String action, String template, String value, Map<String, String> members) {
        Map<String, String> request = new HashMap<>(members);
        request.put("StackSetName", SET);
        if (template != null) {
            request.putAll(given(template, "P", value));
        } else {
            request.put("Accounts.member.1", ACCOUNT);
        }
        CloudFormationQueryHandler handler = new CloudFormationQueryHandler(service, stackSets);
        try (Response answer = handler.handle(action, new MultivaluedHashMap<>(request), REGION)) {
            assertEquals(200, answer.getStatus(), () -> String.valueOf(answer.getEntity()));
        }
        return "CreateStackSet".equals(action) ? null
                : stackSets.listStackSetOperations(SET).getFirst().getStatus();
    }

    private String instances() {
        return stackSets.listStackInstances(SET, null, null).stream()
                .sorted(Comparator.comparing(StackInstance::getRegion))
                .map(instance -> instance.getRegion() + " " + instance.getStatus() + " " + instance.getDetailedStatus()
                        + " " + instance.getStatusReason())
                .collect(Collectors.joining(", "));
    }

    private Stack instanceStack(String region) {
        String name = stackSets.listStackInstances(SET, null, null).stream()
                .filter(instance -> region.equals(instance.getRegion())).findFirst().orElseThrow().getStackName();
        return service.describeStacks(name, region, ACCOUNT).getFirst();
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
