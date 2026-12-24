package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.StackResourceDetail;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a failed update of an {@code AWS::Events::EventBusPolicy} leaves on the bus once the stack rolls back. */
@QuarkusTest
class CloudFormationEventBusPolicyRollbackIntegrationTest {

    private static final String STATEMENT_TEMPLATE = """
            {"Resources": {
              "Bus": {"Type": "AWS::Events::EventBus", "Properties": {"Name": "%1$s"}},
              "Policy": {"Type": "AWS::Events::EventBusPolicy", "Properties": {
                "EventBusName": {"Ref": "Bus"}, "StatementId": "Partner",
                "Statement": {"Effect": "%2$s", "Principal": {"AWS": "arn:aws:iam::%3$s:root"},
                  "Action": "events:PutEvents", "Resource": "arn:aws:events:us-east-1:000000000000:event-bus/%1$s"}
              }}%4$s
            }}""";

    private static final String ACTION_TEMPLATE = """
            {"Resources": {
              "Bus": {"Type": "AWS::Events::EventBus", "Properties": {"Name": "%1$s"}},
              "Policy": {"Type": "AWS::Events::EventBusPolicy", "Properties": {
                "EventBusName": {"Ref": "Bus"}, "StatementId": "Partner",
                "Action": "events:PutEvents", "Principal": "%2$s"
              }}%3$s
            }}""";

    private static final String NAMED_TEMPLATE = """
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
    void failedUpdateRestoresTheStatementTheStackHadBefore() {
        String bus = stack.name() + "-bus";
        stack.create(STATEMENT_TEMPLATE.formatted(bus, "Allow", "111122223333", ""));
        EventBridgeClient events = stack.client(EventBridgeClient.builder());
        assertTrue(events.describeEventBus(request -> request.name(bus)).policy().contains("111122223333"));

        stack.update(STATEMENT_TEMPLATE.formatted(bus, "Deny", "444455556666",
                CfnStackWaits.failingResourceAfter("Policy")), "UPDATE_ROLLBACK_COMPLETE");

        // Catches: a failed update of a bus policy statement rolled back to UPDATE_ROLLBACK_FAILED, or rolled
        // back while the bus kept the statement the update wrote, so the principal the update admitted stayed.
        assertPolicyResourceRestored();
        String policy = events.describeEventBus(request -> request.name(bus)).policy();
        assertTrue(policy.contains("111122223333") && policy.contains("Allow"), policy);
        assertFalse(policy.contains("444455556666") || policy.contains("Deny"), policy);
    }

    @Test
    void failedUpdateOfTheIndividualFormRestoresThePrincipalTheStackHadBefore() {
        String bus = stack.name() + "-bus";
        stack.create(ACTION_TEMPLATE.formatted(bus, "111122223333", ""));
        EventBridgeClient events = stack.client(EventBridgeClient.builder());

        stack.update(ACTION_TEMPLATE.formatted(bus, "444455556666", CfnStackWaits.failingResourceAfter("Policy")),
                "UPDATE_ROLLBACK_COMPLETE");

        // Catches: a rollback that left the principal the failed update set on the statement.
        assertPolicyResourceRestored();
        String policy = events.describeEventBus(request -> request.name(bus)).policy();
        assertTrue(policy.contains("111122223333"), policy);
        assertFalse(policy.contains("444455556666"), policy);
    }

    @Test
    void failedUpdateThatSwitchedFromTheStatementToTheIndividualFormRestoresTheStatement() {
        String bus = stack.name() + "-bus";
        stack.create(STATEMENT_TEMPLATE.formatted(bus, "Allow", "111122223333", ""));
        EventBridgeClient events = stack.client(EventBridgeClient.builder());

        stack.update(ACTION_TEMPLATE.formatted(bus, "444455556666", CfnStackWaits.failingResourceAfter("Policy")),
                "UPDATE_ROLLBACK_COMPLETE");

        // Catches: a rollback that left the principal the switched-to form admitted, or dropped the statement
        // the stack had before the switch.
        assertPolicyResourceRestored();
        String policy = events.describeEventBus(request -> request.name(bus)).policy();
        assertTrue(policy.contains("111122223333") && policy.contains("Allow"), policy);
        assertFalse(policy.contains("444455556666"), policy);
    }

    @Test
    void failedUpdateThatSwitchedFromTheIndividualFormToTheStatementRestoresThePrincipal() {
        String bus = stack.name() + "-bus";
        stack.create(ACTION_TEMPLATE.formatted(bus, "111122223333", ""));
        EventBridgeClient events = stack.client(EventBridgeClient.builder());

        stack.update(STATEMENT_TEMPLATE.formatted(bus, "Deny", "444455556666",
                CfnStackWaits.failingResourceAfter("Policy")), "UPDATE_ROLLBACK_COMPLETE");

        // Catches: a rollback that left the statement the switched-to form wrote on the bus.
        assertPolicyResourceRestored();
        String policy = events.describeEventBus(request -> request.name(bus)).policy();
        assertTrue(policy.contains("111122223333"), policy);
        assertFalse(policy.contains("444455556666") || policy.contains("Deny"), policy);
    }

    @Test
    void failedUpdateThatChangedTheStatementIdKeepsTheOldStatementAndDropsTheNewOne() {
        String bus = stack.name() + "-bus";
        stack.create(NAMED_TEMPLATE.formatted(bus, "Partner", ""));
        EventBridgeClient events = stack.client(EventBridgeClient.builder());

        stack.update(NAMED_TEMPLATE.formatted(bus, "Renamed", CfnStackWaits.failingResourceAfter("Policy")),
                "UPDATE_ROLLBACK_COMPLETE");

        // Catches: a rollback that left the statement the replacement put on the bus, or took the old one off.
        String policy = events.describeEventBus(request -> request.name(bus)).policy();
        assertTrue(policy.contains("Partner"), policy);
        assertFalse(policy.contains("Renamed"), policy);
    }

    @Test
    void committedUpdateThatChangedTheStatementIdTakesTheOldStatementOff() {
        String bus = stack.name() + "-bus";
        stack.create(NAMED_TEMPLATE.formatted(bus, "Partner", ""));
        EventBridgeClient events = stack.client(EventBridgeClient.builder());

        stack.update(NAMED_TEMPLATE.formatted(bus, "Renamed", ""), "UPDATE_COMPLETE");

        // Catches: the old statement staying on the bus after the update that renamed it committed.
        String policy = events.describeEventBus(request -> request.name(bus)).policy();
        assertTrue(policy.contains("Renamed"), policy);
        assertFalse(policy.contains("Partner"), policy);
    }

    private void assertPolicyResourceRestored() {
        CloudFormationClient cfn = stack.client(CloudFormationClient.builder());
        StackResourceDetail resource = cfn.describeStackResource(request -> request
                .stackName(stack.name()).logicalResourceId("Policy")).stackResourceDetail();
        assertEquals("UPDATE_COMPLETE", resource.resourceStatusAsString(), resource.resourceStatusReason());
    }
}
