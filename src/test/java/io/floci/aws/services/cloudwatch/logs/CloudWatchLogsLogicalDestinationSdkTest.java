package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.LambdaFunctionFixtures;
import io.floci.aws.testing.LogsDestinationFixture;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.cloudwatchlogs.model.DescribeDestinationsResponse;
import software.amazon.awssdk.services.cloudwatchlogs.model.Destination;
import software.amazon.awssdk.services.cloudwatchlogs.model.SubscriptionFilter;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.kinesis.KinesisClient;
import software.amazon.awssdk.services.lambda.LambdaClient;
import tools.jackson.databind.JsonNode;

import java.util.List;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.LogsDestinationFixture.GROUP;
import static io.floci.aws.testing.LogsDestinationFixture.STREAM;
import static io.floci.aws.testing.LogsDestinationFixture.TARGET_REGION;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Who may subscribe to another account's logical destination, what reaches its stream, and what stops it. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
@Timeout(120)
class CloudWatchLogsLogicalDestinationSdkTest {
    @RegisterExtension
    final TestAccount source = new TestAccount();
    @RegisterExtension
    final TestAccount recipient = new TestAccount();

    private LogsDestinationFixture logs;

    @BeforeEach
    void makeLogGroupAndStream() {
        logs = new LogsDestinationFixture(source, recipient);
    }

    @Test
    void recipientControlAndCrossAccountDataReachTheExactNativeStream() {
        String arn = logs.putDestination("first");
        logs.assertOnlyTheControlMessage();
        logs.grant(arn, source.id());
        subscribe(arn, "ERROR");
        logs.emit("INFO ignored", "ERROR delivered");
        List<JsonNode> records = logs.records();
        assertEquals(2, records.size());
        logs.assertDelivered("ERROR delivered", records.get(1));
        KinesisClient sourceKinesis = source.client(KinesisClient.builder(), TARGET_REGION);
        assertAwsError("ResourceNotFoundException", 400, () -> sourceKinesis.describeStream(
                request -> request.streamName(STREAM)));
    }

    @Test
    void policyRevocationUnsupportedDenyAndDestinationDeletionStopLaterData() {
        String arn = logs.putDestination("first");
        assertSubscriptionDenied(arn, "");
        assertEquals(List.of(), logs.filters());
        logs.grant(arn, source.id());
        subscribe(arn, "");
        List<SubscriptionFilter> filters = logs.filters();
        logs.emit("first");
        List<JsonNode> delivered = logs.records();
        assertEquals(2, delivered.size());
        logs.grant(arn, "815670000099");
        logs.emit("revoked");
        assertEquals(delivered, logs.records());
        assertEquals(filters, logs.filters());
        logs.receiver.putDestinationPolicy(request -> request.destinationName("first").accessPolicy("""
                {"Statement":[{"Effect":"Allow","Principal":{"AWS":"%1$s"},"Action":"logs:*","Resource":"*"},
                {"Effect":"Deny","Principal":"*","Action":"logs:*","Resource":"*",
                "Condition":{"UnknownOperator":{"aws:PrincipalAccount":"%1$s"}}}]}
                """.formatted(source.id())));
        List<Destination> unchanged = destinations();
        assertSubscriptionDenied(arn, "changed");
        logs.emit("unsupported-deny");
        assertEquals(delivered, logs.records());
        assertEquals(unchanged, destinations());
        assertEquals(filters, logs.filters());
        logs.grant(arn, source.id());
        logs.emit("restored");
        assertEquals(3, logs.records().size());
        logs.receiver.deleteDestination(request -> request.destinationName("first"));
        logs.emit("destination-deleted");
        assertEquals(3, logs.records().size());
        assertEquals(List.of(), destinations());
        assertEquals("ACTIVE", logs.kinesis.describeStream(request -> request.streamName(STREAM))
                .streamDescription().streamStatusAsString());
    }

    @Test
    void invalidTargetsAndFailedControlDeliveryPreserveTheFullPriorDestination() {
        logs.grant(logs.putDestination("first"), source.id());
        List<Destination> before = destinations();
        List<JsonNode> records = logs.records();
        for (String target : List.of(logs.targetArn + "-missing", logs.targetArn.replace(recipient.id(), source.id()),
                "arn:aws:firehose:us-west-2:" + recipient.id() + ":deliverystream/unsupported")) {
            assertInvalid(() -> putDestination("first", target, logs.roleArn));
            assertEquals(before, destinations());
            assertEquals(records, logs.records());
        }
        assertInvalid(() -> putDestination("first", logs.targetArn, logs.roleArn + "-missing"));
        assertEquals(before, destinations());
        logs.roleMayWriteTo(logs.targetArn + "-other");
        assertInvalid(() -> logs.putDestination("first"));
        assertEquals(before, destinations());
        assertEquals(records, logs.records());
        assertInvalid(() -> logs.putDestination("new"));
        assertEquals(before, destinations());
        assertEquals(records, logs.records());
    }

    @Test
    void recipientRoleTrustAndTargetPermissionAreRecheckedForSenderData() {
        String arn = logs.putDestination("first");
        logs.grant(arn, source.id());
        subscribe(arn, "");
        logs.emit("allowed");
        List<JsonNode> delivered = logs.records();
        logs.roleTrusts(recipient.id());
        assertInvalid(() -> subscribe(arn, "updated"));
        logs.emit("sender-no-longer-trusted");
        assertEquals(delivered, logs.records());
        logs.roleTrusts(source.id(), recipient.id());
        logs.roleMayWriteTo(logs.targetArn + "-other");
        logs.emit("target-permission-removed");
        assertEquals(delivered, logs.records());
        logs.roleMayWriteTo(logs.targetArn);
        logs.emit("allowed-again");
        assertEquals(delivered.size() + 1, logs.records().size());
        assertEquals("", logs.filters().getFirst().filterPattern());
    }

    @Test
    void destinationPagesAndDeletionRemainBoundToAccountRegionAndPrefix() {
        logs.putDestination("page-z");
        logs.putDestination("page-a");
        DescribeDestinationsResponse page = firstPage(logs.receiver, "page", null);
        assertEquals(List.of("page-a"), page.destinations().stream().map(Destination::destinationName).toList());
        assertNotNull(page.nextToken());
        DescribeDestinationsResponse terminal = firstPage(logs.receiver, "page", page.nextToken());
        assertEquals(List.of("page-z"), terminal.destinations().stream().map(Destination::destinationName).toList());
        assertNull(terminal.nextToken());
        CloudWatchLogsClient otherRegion = recipient.client(CloudWatchLogsClient.builder(), TARGET_REGION);
        assertInvalid(() -> firstPage(logs.sender, "page", page.nextToken()));
        assertInvalid(() -> firstPage(otherRegion, "page", page.nextToken()));
        assertInvalid(() -> firstPage(logs.receiver, "page-a", page.nextToken()));
        assertEquals(List.of(), logs.sender.describeDestinations().destinations());
        assertAwsError("ResourceNotFoundException", 400, () -> logs.sender.deleteDestination(
                request -> request.destinationName("page-a")));
        assertEquals(2, destinations().size());
        assertEquals(2, logs.records().size());
    }

    private static DescribeDestinationsResponse firstPage(CloudWatchLogsClient client, String prefix, String token) {
        return client.describeDestinations(request -> request.destinationNamePrefix(prefix).limit(1).nextToken(token));
    }

    @Test
    void lambdaAdmissionRequiresAnExistingPermittedFunctionAndKeepsMutableCreationTime() {
        LambdaClient lambda = source.client(LambdaClient.builder());
        String functionArn = "arn:aws:lambda:us-east-1:" + source.id() + ":function:receiver";
        assertInvalid(() -> subscribe(functionArn, ""));
        assertEquals(List.of(), logs.filters());
        assertEquals(functionArn, LambdaFunctionFixtures.createNodeJsFunction(lambda, "receiver",
                source.client(IamClient.builder()).createRole(request -> request.roleName("receiver")
                        .assumeRolePolicyDocument(IamTestPolicies.LAMBDA_TRUST_POLICY)).role().arn()));
        assertInvalid(() -> subscribe(functionArn, ""));
        assertEquals(List.of(), logs.filters());
        lambda.addPermission(request -> request.functionName("receiver").statementId("logs")
                .principal("logs.amazonaws.com").action("lambda:InvokeFunction").sourceAccount(source.id())
                .sourceArn("arn:aws:logs:us-east-1:" + source.id() + ":log-group:" + GROUP + ":*"));
        subscribe(functionArn, "");
        SubscriptionFilter before = logs.filters().getFirst();
        assertNotNull(before.creationTime());
        subscribe(functionArn, "ERROR");
        SubscriptionFilter updated = logs.filters().getFirst();
        assertEquals(before.creationTime(), updated.creationTime());
        assertEquals("ERROR", updated.filterPattern());
        lambda.removePermission(request -> request.functionName("receiver").statementId("logs"));
        assertInvalid(() -> subscribe(functionArn, "WARN"));
        assertEquals(List.of(updated), logs.filters());
    }

    private void putDestination(String name, String targetArn, String roleArn) {
        logs.receiver.putDestination(request -> request.destinationName(name).targetArn(targetArn).roleArn(roleArn));
    }

    private List<Destination> destinations() {
        return logs.receiver.describeDestinations().destinations();
    }

    private void subscribe(String arn, String pattern) {
        logs.sender.putSubscriptionFilter(request -> request.logGroupName(GROUP).filterName("filter")
                .filterPattern(pattern).destinationArn(arn).distribution("ByLogStream"));
    }

    private void assertSubscriptionDenied(String arn, String pattern) {
        assertAwsError("AccessDeniedException", 400, () -> subscribe(arn, pattern));
    }

    private static void assertInvalid(Executable call) {
        assertAwsError("InvalidParameterException", 400, call);
    }
}
