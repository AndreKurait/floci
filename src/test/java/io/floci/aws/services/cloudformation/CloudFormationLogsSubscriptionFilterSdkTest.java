package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.LambdaFunctionFixtures;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.cloudwatchlogs.model.SubscriptionFilter;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.lambda.LambdaClient;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A stack's subscription filter through its life; its Lambda destination is created but never invoked. */
@QuarkusTest
@Timeout(120)
class CloudFormationLogsSubscriptionFilterSdkTest {
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String STACK = "subscription-filter";
    private static final String GROUP_ONE = "/example/one";
    private static final String GROUP_TWO = "/example/two";

    @RegisterExtension
    final TestAccount account = new TestAccount();

    private final CloudFormationClient cfn = account.client(CloudFormationClient.builder());
    private final CloudWatchLogsClient logs = account.client(CloudWatchLogsClient.builder());
    private String roleArn;
    private String functionArn;

    @BeforeEach
    void makeDestinationAndLogGroups() {
        LambdaClient lambda = account.client(LambdaClient.builder());
        roleArn = account.client(IamClient.builder()).createRole(request -> request.roleName("receiver")
                .assumeRolePolicyDocument(IamTestPolicies.LAMBDA_TRUST_POLICY)).role().arn();
        functionArn = LambdaFunctionFixtures.createNodeJsFunction(lambda, "receiver", roleArn);
        for (String group : List.of(GROUP_ONE, GROUP_TWO)) {
            logs.createLogGroup(request -> request.logGroupName(group));
            lambda.addPermission(request -> request.functionName("receiver")
                    .statementId(group.substring(group.lastIndexOf('/') + 1)).principal("logs.amazonaws.com")
                    .action("lambda:InvokeFunction").sourceAccount(account.id())
                    .sourceArn("arn:aws:logs:us-east-1:" + account.id() + ":log-group:" + group + ":*"));
        }
    }

    @Test
    void createMutableUpdateDefaultDistributionAndDeleteHaveNativeBackingState() {
        create(template("first", GROUP_ONE, "", "Random"), "CREATE_COMPLETE");
        assertFilter(GROUP_ONE, "first", "", "Random");
        Long created = onlyFilter(GROUP_ONE).creationTime();
        update(template("first", GROUP_ONE, "ERROR", "ByLogStream"), "UPDATE_COMPLETE");
        assertFilter(GROUP_ONE, "first", "ERROR", "ByLogStream");
        assertEquals(created, onlyFilter(GROUP_ONE).creationTime());
        update(template("first", GROUP_ONE, "WARN", null), "UPDATE_COMPLETE");
        assertFilter(GROUP_ONE, "first", "WARN", "ByLogStream");
        assertEquals(created, onlyFilter(GROUP_ONE).creationTime());
        CfnStackWaits.deleteStack(cfn, STACK);
        assertEquals(List.of(), filters(GROUP_ONE));
    }

    @Test
    void nameAndGroupReplacementDeleteTheOldFilterFirstEvenWithRetain() {
        create(retained(template("first", GROUP_ONE, "", "Random")), "CREATE_COMPLETE");
        assertFilter(GROUP_ONE, "first", "", "Random");
        int beforeName = filterEvents().size();
        update(retained(template("second", GROUP_ONE, "", "Random")), "UPDATE_COMPLETE");
        assertFilter(GROUP_ONE, "second", "", "Random");
        assertDeletedBeforeTheNextStarts(beforeName, "first", "second");
        int beforeGroup = filterEvents().size();
        update(retained(template("second", GROUP_TWO, "", "Random")), "UPDATE_COMPLETE");
        assertEquals(List.of(), filters(GROUP_ONE));
        assertFilter(GROUP_TWO, "second", "", "Random");
        assertDeletedBeforeTheNextStarts(beforeGroup, "second", "second");
        CfnStackWaits.deleteStack(cfn, STACK);
        assertEquals(List.of(), filters(GROUP_ONE));
        assertEquals(List.of(), filters(GROUP_TWO));
    }

    @Test
    void generatedNameRemainsStableAcrossMutableUpdates() {
        create(template(null, GROUP_ONE, "", null), "CREATE_COMPLETE");
        SubscriptionFilter first = onlyFilter(GROUP_ONE);
        assertFalse(first.filterName().isBlank());
        assertFilter(GROUP_ONE, first.filterName(), "", "ByLogStream");
        update(template(null, GROUP_ONE, "ERROR", "ByLogStream"), "UPDATE_COMPLETE");
        assertFilter(GROUP_ONE, first.filterName(), "ERROR", "ByLogStream");
        assertEquals(first.creationTime(), onlyFilter(GROUP_ONE).creationTime());
    }

    @Test
    void aCreateCollisionPreservesTheCompleteExistingNativeFilterThroughStackDeletion() {
        logs.putSubscriptionFilter(request -> request.logGroupName(GROUP_ONE).filterName("occupied")
                .filterPattern("WARN").destinationArn(functionArn).distribution("ByLogStream"));
        List<SubscriptionFilter> original = filters(GROUP_ONE);
        create(template("occupied", GROUP_ONE, "ERROR", "Random"), "ROLLBACK_COMPLETE");
        assertEquals(original, filters(GROUP_ONE));
        CfnStackWaits.deleteStack(cfn, STACK);
        assertEquals(original, filters(GROUP_ONE));
    }

    @Test
    void aLaterResourceFailureRestoresTheFullPriorDefinitionAndAllowsAnExactRetry() {
        create(template("first", GROUP_ONE, "WARN", "ByLogStream"), "CREATE_COMPLETE");
        List<SubscriptionFilter> original = filters(GROUP_ONE);
        ObjectNode changed = template("first", GROUP_ONE, "ERROR", "Random");
        ObjectNode second = ((ObjectNode) changed.path("Resources")).putObject("Second");
        second.put("Type", "AWS::Logs::SubscriptionFilter").put("DependsOn", "Filter").putObject("Properties")
                .put("FilterName", "second").put("LogGroupName", GROUP_ONE + "-missing").put("FilterPattern", "")
                .put("DestinationArn", functionArn).put("Distribution", "Random");
        update(changed, "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(original, filters(GROUP_ONE), "rollback includes the original creation time");
        assertEquals(List.of(), filters(GROUP_TWO));
        assertFilter(GROUP_ONE, "first", "WARN", "ByLogStream");
        ((ObjectNode) second.path("Properties")).put("LogGroupName", GROUP_TWO);
        update(changed, "UPDATE_COMPLETE");
        assertFilter(GROUP_ONE, "first", "ERROR", "Random");
        assertNative(onlyFilter(GROUP_TWO), "second", "", "Random");
    }

    @Test
    void unsupportedRoleUpdatePreservesTheOwnedFilterAndAValidRetrySucceeds() {
        create(template("first", GROUP_ONE, "", "Random"), "CREATE_COMPLETE");
        List<SubscriptionFilter> original = filters(GROUP_ONE);
        ObjectNode changed = template("first", GROUP_ONE, "ERROR", "Random");
        ObjectNode properties = (ObjectNode) changed.path("Resources").path("Filter").path("Properties");
        properties.put("RoleArn", roleArn);
        update(changed, "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(original, filters(GROUP_ONE));
        assertFilter(GROUP_ONE, "first", "", "Random");
        properties.remove("RoleArn");
        update(changed, "UPDATE_COMPLETE");
        assertFilter(GROUP_ONE, "first", "ERROR", "Random");
    }

    private ObjectNode template(String name, String group, String pattern, String distribution) {
        ObjectNode root = MAPPER.createObjectNode();
        ObjectNode properties = root.putObject("Resources").putObject("Filter")
                .put("Type", "AWS::Logs::SubscriptionFilter").putObject("Properties")
                .put("LogGroupName", group).put("FilterPattern", pattern).put("DestinationArn", functionArn);
        if (name != null) {
            properties.put("FilterName", name);
        }
        if (distribution != null) {
            properties.put("Distribution", distribution);
        }
        root.putObject("Outputs").putObject("FilterName").putObject("Value").put("Ref", "Filter");
        return root;
    }

    private static ObjectNode retained(ObjectNode template) {
        ((ObjectNode) template.path("Resources").path("Filter")).put("UpdateReplacePolicy", "Retain");
        return template;
    }

    private void create(ObjectNode template, String expected) {
        CfnStackWaits.createStack(cfn, STACK, template.toString(), expected);
    }

    private void update(ObjectNode template, String expected) {
        CfnStackWaits.updateStack(cfn, STACK, template.toString(), expected);
    }

    /** The events of the stack's filter as "status name", oldest first. */
    private List<String> filterEvents() {
        return cfn.describeStackEventsPaginator(request -> request.stackName(STACK)).stackEvents().stream()
                .filter(event -> "Filter".equals(event.logicalResourceId()))
                .map(event -> event.resourceStatusAsString() + " " + event.physicalResourceId()).toList().reversed();
    }

    private void assertDeletedBeforeTheNextStarts(int before, String oldName, String newName) {
        List<String> events = filterEvents();
        List<String> added = events.subList(before, events.size());
        int deleted = added.indexOf("DELETE_COMPLETE " + oldName);
        int started = added.indexOf("CREATE_IN_PROGRESS " + newName);
        assertTrue(deleted >= 0 && started > deleted, added::toString);
        assertEquals(deleted, added.lastIndexOf("DELETE_COMPLETE " + oldName));
        assertEquals(started, added.lastIndexOf("CREATE_IN_PROGRESS " + newName));
    }

    private List<SubscriptionFilter> filters(String group) {
        return logs.describeSubscriptionFilters(request -> request.logGroupName(group)).subscriptionFilters();
    }

    private SubscriptionFilter onlyFilter(String group) {
        List<SubscriptionFilter> filters = filters(group);
        assertEquals(1, filters.size());
        return filters.getFirst();
    }

    /** The group's only filter is so, and it is the one the stack names. */
    private void assertFilter(String group, String name, String pattern, String distribution) {
        SubscriptionFilter filter = onlyFilter(group);
        assertEquals(group, filter.logGroupName());
        assertNative(filter, name, pattern, distribution);
        Stack stack = cfn.describeStacks(request -> request.stackName(STACK)).stacks().getFirst();
        assertEquals(name, CfnStackWaits.output(stack, "FilterName"));
        assertEquals(name, CfnStackTestSupport.physicalId(cfn, STACK, "Filter"));
    }

    private void assertNative(SubscriptionFilter filter, String name, String pattern, String distribution) {
        assertEquals(List.of(name, pattern, functionArn, distribution), List.of(filter.filterName(),
                filter.filterPattern(), filter.destinationArn(), filter.distributionAsString()));
        assertTrue(filter.creationTime() > 0);
        assertTrue(filter.roleArn() == null || filter.roleArn().isEmpty());
    }
}
