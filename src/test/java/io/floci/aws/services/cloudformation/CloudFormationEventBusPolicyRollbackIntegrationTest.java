package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What an update that names the statement of an {@code AWS::Events::EventBusPolicy} anew leaves on the bus. */
@QuarkusTest
class CloudFormationEventBusPolicyRollbackIntegrationTest {

    private static final String TEMPLATE = """
            {"Resources": {
              "Bus": {"Type": "AWS::Events::EventBus", "Properties": {"Name": "%1$s"}},
              "Policy": {"Type": "AWS::Events::EventBusPolicy", "Properties": {
                "EventBusName": {"Ref": "Bus"}, "StatementId": "%2$s",
                "Action": "events:PutEvents", "Principal": "111122223333"
              }}%3$s
            }}""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-bus-policy-rollback");

    @Test
    void failedUpdateThatChangedTheStatementIdKeepsTheOldStatementAndDropsTheNewOne() {
        String bus = stack.name() + "-bus";
        stack.create(TEMPLATE.formatted(bus, "Partner", ""));
        EventBridgeClient events = stack.client(EventBridgeClient.builder());

        stack.update(TEMPLATE.formatted(bus, "Renamed", CfnStackWaits.failingResourceAfter("Policy")),
                "UPDATE_ROLLBACK_COMPLETE");

        // Catches: a rollback that left the statement the replacement put on the bus, or took the old one off.
        String policy = events.describeEventBus(request -> request.name(bus)).policy();
        assertTrue(policy.contains("Partner"), policy);
        assertFalse(policy.contains("Renamed"), policy);
    }

    @Test
    void committedUpdateThatChangedTheStatementIdTakesTheOldStatementOff() {
        String bus = stack.name() + "-bus";
        stack.create(TEMPLATE.formatted(bus, "Partner", ""));
        EventBridgeClient events = stack.client(EventBridgeClient.builder());

        stack.update(TEMPLATE.formatted(bus, "Renamed", ""), "UPDATE_COMPLETE");

        // Catches: the old statement staying on the bus after the update that renamed it committed.
        String policy = events.describeEventBus(request -> request.name(bus)).policy();
        assertTrue(policy.contains("Renamed"), policy);
        assertFalse(policy.contains("Partner"), policy);
    }
}
