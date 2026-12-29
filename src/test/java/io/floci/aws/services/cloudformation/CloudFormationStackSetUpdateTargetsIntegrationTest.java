package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnRequests;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.CloudFormationException;
import software.amazon.awssdk.services.cloudformation.model.Parameter;
import software.amazon.awssdk.services.cloudformation.model.StackInstanceStatus;
import software.amazon.awssdk.services.cloudformation.model.StackInstanceSummary;
import software.amazon.awssdk.services.cloudformation.model.StackSetOperationStatus;
import software.amazon.awssdk.services.cloudformation.model.UpdateStackSetRequest;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An update of a stack set updates the stack instances its Accounts and Regions name, or all where it names none. */
@QuarkusTest
class CloudFormationStackSetUpdateTargetsIntegrationTest {

    private static final String ACCOUNT_A = "222222222222";
    private static final String ACCOUNT_B = "333333333333";
    private static final String EAST = "us-east-1";
    private static final String WEST = "us-west-2";
    private static final String TEMPLATE = """
            {"Parameters":{"Timeout":{"Type":"Number"}},"Resources":{"Queue":{"Type":"AWS::SQS::Queue",
             "Properties":{"QueueName":"%s","VisibilityTimeout":{"Ref":"Timeout"}}}}}""";

    private final String name = "targets-" + UUID.randomUUID().toString().substring(0, 8);
    private CloudFormationClient cloudFormation;

    @BeforeEach
    void createStackSetWithInstances() {
        cloudFormation = AwsTestClients.create(CloudFormationClient.builder(), "111111111111", Region.of(EAST));
        cloudFormation.createStackSet(request -> request.stackSetName(name).templateBody(TEMPLATE.formatted(name))
                .parameters(timeout("11")));
        cloudFormation.createStackInstances(request -> request.stackSetName(name).accounts(ACCOUNT_A, ACCOUNT_B)
                .regions(EAST, WEST));
        assertTimeouts("11", "11", "11", "11");
    }

    @AfterEach
    void deleteStackSet() {
        cloudFormation.deleteStackInstances(request -> request.stackSetName(name).accounts(ACCOUNT_A, ACCOUNT_B)
                .regions(EAST, WEST).retainStacks(false));
        cloudFormation.deleteStackSet(request -> request.stackSetName(name));
        cloudFormation.close();
    }

    @Test
    void anUpdateLeavesTheInstancesItDoesNotNameOutdatedUntilTheyAreUpdatedToo() {
        update(request -> request.parameters(timeout("22")).accounts(ACCOUNT_A).regions(EAST));

        assertTimeouts("22", "11", "11", "11");
        assertEquals(Map.of(ACCOUNT_A + EAST, StackInstanceStatus.CURRENT, ACCOUNT_A + WEST,
                StackInstanceStatus.OUTDATED, ACCOUNT_B + EAST, StackInstanceStatus.OUTDATED, ACCOUNT_B + WEST,
                StackInstanceStatus.OUTDATED), statuses());

        cloudFormation.createStackInstances(request -> request.stackSetName(name).accounts(ACCOUNT_B).regions(EAST));

        assertTimeouts("22", "11", "22", "11");
        assertEquals(StackInstanceStatus.CURRENT, statuses().get(ACCOUNT_B + EAST));

        update(request -> request.parameters(timeout("33")));

        assertTimeouts("33", "33", "33", "33");
        assertTrue(statuses().values().stream().allMatch(StackInstanceStatus.CURRENT::equals), statuses().toString());
    }

    @Test
    void anUpdateWithoutATemplateOrParametersLeavesTheStatusOfTheInstancesItDoesNotName() {
        update(request -> request.parameters(timeout("22")).accounts(ACCOUNT_A, ACCOUNT_B).regions(WEST));
        assertTimeouts("11", "22", "11", "22");

        update(request -> request.templateBody(null).usePreviousTemplate(true).description("described")
                .accounts(ACCOUNT_B).regions(WEST));

        assertTimeouts("11", "22", "11", "22");
        assertEquals(StackInstanceStatus.CURRENT, statuses().get(ACCOUNT_A + WEST));
        assertEquals(StackInstanceStatus.OUTDATED, statuses().get(ACCOUNT_A + EAST));
    }

    /** A list is read past a gap, as IAM reads the values of a request's condition keys. */
    @Test
    void targetsNumberedFromTwoAreNotAnUpdateOfAllInstances() {
        CfnRequests.cfn("UpdateStackSet", null).header("Authorization", auth("111111111111", "cloudformation"))
                .formParam("StackSetName", name).formParam("TemplateBody", TEMPLATE.formatted(name))
                .formParam("Parameters.member.1.ParameterKey", "Timeout")
                .formParam("Parameters.member.1.ParameterValue", "22")
                .formParam("Accounts.member.2", ACCOUNT_B).formParam("Regions.member.2", WEST)
                .post("/").then().statusCode(200);

        assertTimeouts("11", "11", "11", "22");
    }

    /** A stack that adds an instance to its stack set leaves those the stack set already has. */
    @Test
    void aStackThatAddsAnInstanceLeavesAnOutdatedOne() {
        String stack = name + "-stack";
        String set = name + "-set";
        cloudFormation.createStack(request -> request.stackName(stack).templateBody(stackSet(set, EAST)));
        cloudFormation.waiter().waitUntilStackCreateComplete(request -> request.stackName(stack));
        cloudFormation.updateStackSet(request -> request.stackSetName(set)
                .templateBody("{\"Resources\":{\"Other\":{\"Type\":\"AWS::SQS::Queue\"}}}")
                .accounts("555555555555").regions(EAST));
        assertEquals(StackInstanceStatus.OUTDATED, statuses(set).get(ACCOUNT_A + EAST));

        cloudFormation.updateStack(request -> request.stackName(stack).templateBody(stackSet(set, EAST, WEST)));
        cloudFormation.waiter().waitUntilStackUpdateComplete(request -> request.stackName(stack));

        assertEquals(Map.of(ACCOUNT_A + EAST, StackInstanceStatus.OUTDATED, ACCOUNT_A + WEST,
                StackInstanceStatus.CURRENT), statuses(set));
        cloudFormation.deleteStack(request -> request.stackName(stack));
        cloudFormation.waiter().waitUntilStackDeleteComplete(request -> request.stackName(stack));
    }

    @Test
    void targetsThatDoNotBelongTogetherAreRefusedAndNothingChanges() {
        assertUpdateRefused("ValidationError", request -> request.accounts(ACCOUNT_A));
        assertUpdateRefused("ValidationError", request -> request.regions(EAST));
        assertUpdateRefused("InvalidOperationException", request -> request.regions(EAST)
                .deploymentTargets(targets -> targets.organizationalUnitIds("ou-abcd-12345678")));
        assertUpdateRefused("InvalidOperationException", request -> request.regions(EAST).accounts(ACCOUNT_A)
                .deploymentTargets(targets -> targets.organizationalUnitIds("ou-abcd-12345678")));

        assertTimeouts("11", "11", "11", "11");
        assertTrue(statuses().values().stream().allMatch(StackInstanceStatus.CURRENT::equals), statuses().toString());
    }

    @Test
    void instancesAreCreatedOnlyInRegionsTheRequestNames() {
        assertEquals("ValidationError", assertThrows(CloudFormationException.class,
                () -> cloudFormation.createStackInstances(request -> request.stackSetName(name)
                        .accounts("444444444444"))).awsErrorDetails().errorCode());

        assertEquals(4, statuses().size());
    }

    private static Parameter timeout(String seconds) {
        return Parameter.builder().parameterKey("Timeout").parameterValue(seconds).build();
    }

    private void update(Consumer<UpdateStackSetRequest.Builder> request) {
        String operation = cloudFormation.updateStackSet(sent -> request.accept(sent.stackSetName(name)
                .templateBody(TEMPLATE.formatted(name)))).operationId();
        assertEquals(StackSetOperationStatus.SUCCEEDED, cloudFormation.describeStackSetOperation(described ->
                described.stackSetName(name).operationId(operation)).stackSetOperation().status());
    }

    private void assertUpdateRefused(String code, Consumer<UpdateStackSetRequest.Builder> targets) {
        assertEquals(code, assertThrows(CloudFormationException.class, () -> update(request ->
                targets.accept(request.parameters(timeout("22"))))).awsErrorDetails().errorCode());
    }

    private static String stackSet(String set, String... regions) {
        return """
                {"Resources":{"Set":{"Type":"AWS::CloudFormation::StackSet","Properties":{"StackSetName":"%s",
                 "PermissionModel":"SELF_MANAGED",
                 "TemplateBody":"{\\"Resources\\":{\\"Queue\\":{\\"Type\\":\\"AWS::SQS::Queue\\"}}}",
                 "StackInstancesGroup":[{"DeploymentTargets":{"Accounts":["%s"]},"Regions":["%s"]}]}}}}"""
                .formatted(set, ACCOUNT_A, String.join("\",\"", regions));
    }

    private Map<String, StackInstanceStatus> statuses() {
        return statuses(name);
    }

    private Map<String, StackInstanceStatus> statuses(String set) {
        return cloudFormation.listStackInstances(request -> request.stackSetName(set)).summaries().stream()
                .collect(Collectors.toMap(instance -> instance.account() + instance.region(),
                        StackInstanceSummary::status));
    }

    /** The visibility timeouts of the queues in the two accounts, for each in its two Regions. */
    private void assertTimeouts(String... expected) {
        assertEquals(List.of(expected), List.of(timeoutOf(ACCOUNT_A, EAST), timeoutOf(ACCOUNT_A, WEST),
                timeoutOf(ACCOUNT_B, EAST), timeoutOf(ACCOUNT_B, WEST)));
    }

    private String timeoutOf(String account, String region) {
        try (SqsClient sqs = AwsTestClients.create(SqsClient.builder(), account, Region.of(region))) {
            String url = sqs.getQueueUrl(request -> request.queueName(name)).queueUrl();
            return sqs.getQueueAttributes(request -> request.queueUrl(url)
                    .attributeNames(QueueAttributeName.VISIBILITY_TIMEOUT)).attributes()
                    .get(QueueAttributeName.VISIBILITY_TIMEOUT);
        }
    }
}
