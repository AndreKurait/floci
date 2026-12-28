package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.ResourceNotFoundException;

import java.net.URI;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Of three types an update deletes the replaced resource at once, so its rollback makes that one again and deletes the
 * new one. It asks for both before it does either, and is done once its caller may do both.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationReplacedAtOnceAccessIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String FUNCTIONS = """
            "One": {"Type": "AWS::Lambda::Function", "Properties": {"FunctionName": "%1$s-one", "Role": "%2$s",
              "Runtime": "python3.13", "Handler": "index.handler",
              "Code": {"ZipFile": "def handler(event, context): pass"}}},
            "Two": {"Type": "AWS::Lambda::Function", "Properties": {"FunctionName": "%1$s-two", "Role": "%2$s",
              "Runtime": "python3.13", "Handler": "index.handler",
              "Code": {"ZipFile": "def handler(event, context): pass"}}},""";
    private static final String GROUPS = """
            "One": {"Type": "AWS::Logs::LogGroup", "Properties": {"LogGroupName": "%1$s-one"}},
            "Two": {"Type": "AWS::Logs::LogGroup", "Properties": {"LogGroupName": "%1$s-two"}},""";

    enum Moved {
        METRIC_FILTER("logs:PutMetricFilter", "logs:DeleteMetricFilter", GROUPS + """
                "Store": {"Type": "AWS::Logs::MetricFilter", "Properties": {"FilterName": "moved",
                  "FilterPattern": "ERROR", "LogGroupName": {"Ref": "%3$s"}, "MetricTransformations": [
                    {"MetricName": "errors", "MetricNamespace": "app", "MetricValue": "1"}]}}"""),
        SUBSCRIPTION_FILTER("logs:PutSubscriptionFilter", "logs:DeleteSubscriptionFilter", GROUPS + """
                "Reader": {"Type": "AWS::Lambda::Function", "Properties": {"Role": "%2$s",
                  "Runtime": "python3.13", "Handler": "index.handler",
                  "Code": {"ZipFile": "def handler(event, context): pass"}}},
                "Invoke": {"Type": "AWS::Lambda::Permission", "Properties": {"Action": "lambda:InvokeFunction",
                  "FunctionName": {"Ref": "Reader"}, "Principal": "logs.amazonaws.com"}},
                "Store": {"Type": "AWS::Logs::SubscriptionFilter", "DependsOn": "Invoke", "Properties": {
                  "FilterName": "moved", "FilterPattern": "", "LogGroupName": {"Ref": "%3$s"},
                  "DestinationArn": {"Fn::GetAtt": ["Reader", "Arn"]}}}"""),
        PERMISSION("lambda:AddPermission", "lambda:RemovePermission", FUNCTIONS + """
                "Store": {"Type": "AWS::Lambda::Permission", "Properties": {"Action": "lambda:InvokeFunction",
                  "FunctionName": {"Ref": "%3$s"}, "Principal": "sns.amazonaws.com"}}""");

        private final String put;
        private final String delete;
        private final String resources;

        Moved(String put, String delete, String resources) {
            this.put = put;
            this.delete = delete;
            this.resources = resources;
        }
    }

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource
    URI endpoint;

    private final String stack = uniqueName("cfn-moved-");
    private final String user = uniqueName("deployer-");
    private String role;
    private CloudFormationClient deployer;
    private CloudFormationClient root;

    @BeforeEach
    void clients() {
        role = EnforcementFixtures.createRole(cleanup, endpoint.getPort(), ACCOUNT, "/", stack,
                IamTestPolicies.LAMBDA_TRUST_POLICY, IamTestPolicies.EMPTY_POLICY_DOCUMENT);
        String key = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), auth(ACCOUNT, "iam"), user)
                .accessKeyId();
        deployer = AwsTestClients.create(CloudFormationClient.builder(), key, Region.US_EAST_1);
        root = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
    }

    @AfterEach
    void deleteTheStack() {
        if (root.describeStacks().stacks().stream().anyMatch(found -> stack.equals(found.stackName()))) {
            CfnStackWaits.deleteStack(root, stack);
        }
        deployer.close();
        root.close();
    }

    @ParameterizedTest
    @EnumSource(Moved.class)
    void theFormerOneIsNotMadeAgainWhereTheNewOneMayNotBeDeleted(Moved moved) {
        assertRolledBackOnlyWith(moved, moved.delete, "two", allow(moved.put, "one"), allow(moved.put, "two"),
                allow(moved.delete, "one"));
    }

    @ParameterizedTest
    @EnumSource(Moved.class)
    void theNewOneIsNotDeletedWhereTheFormerOneMayNotBeMadeAgain(Moved moved) {
        assertRolledBackOnlyWith(moved, moved.put, "one", allow(moved.put, "two"), allow(moved.delete, "one"),
                allow(moved.delete, "two"));
    }

    /** Nothing is asked for the delete of a new one that the update could not make. */
    @ParameterizedTest
    @EnumSource(Moved.class)
    void theFormerOneIsMadeAgainWhereTheNewOneWasNotMade(Moved moved) {
        CfnStackWaits.createStack(root, stack, template(moved, "One", ""), "CREATE_COMPLETE");
        List<String> former = in(moved, "one");

        grant(List.of(allow(moved.put, "one"), allow(moved.put, "none"), allow(moved.delete, "one")));
        String nowhere = template(moved, "Two", "").replace("Name\": {\"Ref\": \"Two\"}",
                "Name\": \"" + stack + "-none\"");
        CfnStackWaits.updateStack(deployer, stack, nowhere, "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(former, in(moved, "one"));
    }

    private void assertRolledBackOnlyWith(Moved moved, String missing, String on, String... allowed) {
        CfnStackWaits.createStack(root, stack, template(moved, "One", ""), "CREATE_COMPLETE");
        List<String> former = in(moved, "one");
        assertEquals(1, former.size());

        grant(List.of(allowed));
        CfnStackWaits.updateStack(deployer, stack, template(moved, "Two", CfnStackWaits.failingResourceAfter("Store")),
                "UPDATE_ROLLBACK_FAILED");
        assertRefused(missing);
        assertEquals(List.of(), in(moved, "one"));
        assertEquals(1, in(moved, "two").size());

        grant(Stream.concat(Stream.of(allowed), Stream.of(allow(missing, on))).toList());
        deployer.continueUpdateRollback(request -> request.stackName(stack));
        CfnStackWaits.awaitStatus(root, stack, "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(former, in(moved, "one"));
        assertEquals(List.of(), in(moved, "two"));
    }

    private String template(Moved moved, String target, String more) {
        return "{\"Resources\": {" + moved.resources.formatted(stack, role, target) + more + "}}";
    }

    /** What the group or the function {@code name} has of what the stack moves. */
    private List<String> in(Moved moved, String name) {
        String target = stack + "-" + name;
        if (moved == Moved.PERMISSION) {
            try (LambdaClient lambda = AwsTestClients.create(LambdaClient.builder(), "test", Region.US_EAST_1)) {
                return List.of(lambda.getPolicy(request -> request.functionName(target)).policy());
            } catch (ResourceNotFoundException none) {
                return List.of();
            }
        }
        try (CloudWatchLogsClient logs = AwsTestClients.create(CloudWatchLogsClient.builder(), "test",
                Region.US_EAST_1)) {
            return moved == Moved.METRIC_FILTER
                    ? logs.describeMetricFilters(request -> request.logGroupName(target)).metricFilters().stream()
                    .map(filter -> filter.filterName() + filter.filterPattern()).toList()
                    : logs.describeSubscriptionFilters(request -> request.logGroupName(target)).subscriptionFilters()
                    .stream().map(filter -> filter.filterName() + filter.destinationArn()).toList();
        }
    }

    private String allow(String action, String name) {
        String resource = action.startsWith("lambda:") ? "lambda:us-east-1:" + ACCOUNT + ":function:" + stack + "-"
                + name : "logs:us-east-1:" + ACCOUNT + ":log-group:" + stack + "-" + name + "*";
        return statement("Allow", action, "arn:aws:" + resource);
    }

    private void grant(List<String> statements) {
        Stream<String> stacks = Stream.of("cloudformation:*", "iam:PassRole", "ec2:RunInstances")
                .map(action -> statement("Allow", action, "*"));
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), auth(ACCOUNT, "iam"), user, "p", policyOf(
                Stream.concat(stacks, statements.stream()).collect(Collectors.joining(","))));
    }

    private void assertRefused(String action) {
        String reason = root.describeStackResource(request -> request.stackName(stack).logicalResourceId("Store"))
                .stackResourceDetail().resourceStatusReason();
        assertTrue(reason != null && reason.contains(action), reason);
    }
}
