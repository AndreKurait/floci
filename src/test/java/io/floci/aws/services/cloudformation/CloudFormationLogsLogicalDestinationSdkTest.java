package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.LogsDestinationFixture;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.cloudwatchlogs.model.Destination;
import software.amazon.awssdk.services.cloudwatchlogs.model.SubscriptionFilter;
import software.amazon.awssdk.services.kinesis.KinesisClient;
import tools.jackson.databind.JsonNode;

import java.util.List;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A stack's subscription filter delivers to the stream behind another account's logical destination. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
@Timeout(120)
class CloudFormationLogsLogicalDestinationSdkTest {
    private static final String STACK = "logical-destination";

    @RegisterExtension
    final TestAccount source = new TestAccount();
    @RegisterExtension
    final TestAccount recipient = new TestAccount();

    private final CloudFormationClient cfn = source.client(CloudFormationClient.builder());

    @Test
    void cloudFormationFilterDeliversAcrossAccountsAndStopsAfterDeletion() {
        LogsDestinationFixture logs = new LogsDestinationFixture(source, recipient);
        String destinationArn = logs.putDestination("first");
        logs.grant(destinationArn, source.id());
        logs.assertOnlyTheControlMessage();

        assertFilterIsTheStacksResource(CfnStackWaits.createStack(cfn, STACK, template(destinationArn, ""),
                "CREATE_COMPLETE"));
        SubscriptionFilter original = onlyFilter(logs);
        assertEquals("filter", original.filterName());
        assertEquals("", original.filterPattern());
        assertEquals(destinationArn, original.destinationArn());
        assertNotNull(original.creationTime());
        assertTrue(original.roleArn() == null || original.roleArn().isEmpty());
        logs.emit("first");
        List<JsonNode> first = logs.records();
        assertEquals(2, first.size());
        logs.assertDelivered("first", first.get(1));

        assertFilterIsTheStacksResource(CfnStackWaits.updateStack(cfn, STACK, template(destinationArn, "ERROR"),
                "UPDATE_COMPLETE"));
        assertEquals("ERROR", onlyFilter(logs).filterPattern());
        assertEquals(original.creationTime(), onlyFilter(logs).creationTime());
        logs.emit("INFO ignored", "ERROR delivered");
        List<JsonNode> afterUpdate = logs.records();
        assertEquals(3, afterUpdate.size());
        logs.assertDelivered("ERROR delivered", afterUpdate.get(2));

        List<Destination> destinations = logs.receiver.describeDestinations().destinations();
        CfnStackWaits.deleteStack(cfn, STACK);
        assertEquals(List.of(), logs.filters());
        logs.emit("ERROR after deletion");
        assertEquals(afterUpdate, logs.records());
        assertEquals(destinations, logs.receiver.describeDestinations().destinations());
        assertEquals("ACTIVE", logs.kinesis.describeStream(request -> request.streamName(LogsDestinationFixture.STREAM))
                .streamDescription().streamStatusAsString());
        KinesisClient sourceKinesis = source.client(KinesisClient.builder(), LogsDestinationFixture.TARGET_REGION);
        assertAwsError("ResourceNotFoundException", 400, () -> sourceKinesis.describeStream(
                request -> request.streamName(LogsDestinationFixture.STREAM)));
    }

    private static SubscriptionFilter onlyFilter(LogsDestinationFixture logs) {
        assertEquals(1, logs.filters().size());
        return logs.filters().getFirst();
    }

    private void assertFilterIsTheStacksResource(Stack stack) {
        assertEquals("filter", CfnStackWaits.output(stack, "FilterName"));
        assertEquals("filter", CfnStackTestSupport.physicalId(cfn, STACK, "Filter"));
    }

    private static String template(String destinationArn, String pattern) {
        return """
                {"Parameters": {"GroupName": {"Type": "String", "Default": "%s"}},
                 "Resources": {"Filter": {"Type": "AWS::Logs::SubscriptionFilter", "Properties": {
                   "FilterName": "filter", "FilterPattern": "%s", "DestinationArn": "%s",
                   "LogGroupName": {"Ref": "GroupName"}}}},
                 "Outputs": {"FilterName": {"Value": {"Ref": "Filter"}}}}
                """.formatted(LogsDestinationFixture.GROUP, pattern, destinationArn);
    }
}
