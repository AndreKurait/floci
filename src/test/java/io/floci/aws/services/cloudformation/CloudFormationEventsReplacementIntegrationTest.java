package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.eventbridge.model.ResourceNotFoundException;
import software.amazon.awssdk.services.eventbridge.model.Rule;
import software.amazon.awssdk.services.eventbridge.model.Target;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * An event bus, API destination or connection whose {@code Name} changes is replaced: the new one is made first, what
 * uses it follows, and the old one goes once the update is done.
 */
@QuarkusTest
class CloudFormationEventsReplacementIntegrationTest {

    private static final String QUEUE_ARN = "arn:aws:sqs:us-east-1:000000000000:orders";
    private static final String RETAIN = "\"UpdateReplacePolicy\": \"Retain\", ";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-events-replace");

    @Test
    void theRuleOfAReplacedBusMovesToTheNewOne() {
        String name = stack.name() + "-one";
        String other = stack.name() + "-two";
        stack.create(bus(name, "", ""));

        Stack updated = stack.update(bus(other, "", ""), "UPDATE_COMPLETE");

        EventBridgeClient events = stack.client(EventBridgeClient.builder());
        assertEquals(events.describeEventBus(r -> r.name(other)).arn(), CfnStackWaits.output(updated, "Arn"));
        assertEquals("{\"Version\":\"2012-10-17\",\"Statement\":[]}",
                events.describeEventBus(r -> r.name(other)).policy());
        List<Rule> rules = events.listRules(r -> r.eventBusName(other)).rules();
        assertEquals(1, rules.size());
        assertEquals(List.of(QUEUE_ARN), events.listTargetsByRule(r -> r.eventBusName(other)
                .rule(rules.getFirst().name())).targets().stream().map(Target::arn).toList());
        assertThrows(ResourceNotFoundException.class, () -> events.describeEventBus(r -> r.name(name)));
    }

    @Test
    void aFailedUpdateKeepsTheFormerBusAndItsRule() {
        String name = stack.name() + "-one";
        String other = stack.name() + "-two";
        stack.create(bus(name, "", ""));
        EventBridgeClient events = stack.client(EventBridgeClient.builder());
        String before = events.describeEventBus(r -> r.name(name)).toString();

        stack.update(bus(other, "", CfnStackWaits.failingResourceAfter("Rule")), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(before, events.describeEventBus(r -> r.name(name)).toString());
        assertEquals(1, events.listRules(r -> r.eventBusName(name)).rules().size());
        assertThrows(ResourceNotFoundException.class, () -> events.describeEventBus(r -> r.name(other)));
    }

    @Test
    void aRetainedBusStaysWhenAnotherTakesItsPlace() {
        String name = stack.name() + "-one";
        stack.create(bus(name, RETAIN, ""));

        stack.update(bus(stack.name() + "-two", RETAIN, ""), "UPDATE_COMPLETE");

        EventBridgeClient events = stack.client(EventBridgeClient.builder());
        assertEquals(name, events.describeEventBus(r -> r.name(name)).name());
        events.deleteEventBus(r -> r.name(name));
    }

    @Test
    void theDestinationOfAReplacedConnectionFollowsIt() {
        String name = stack.name() + "-one";
        String other = stack.name() + "-two";
        stack.create(destination(name, name, ""));
        EventBridgeClient events = stack.client(EventBridgeClient.builder());
        String connection = events.describeConnection(r -> r.name(name)).toString();
        String destination = events.describeApiDestination(r -> r.name(name)).apiDestinationArn();

        stack.update(destination(other, name, CfnStackWaits.failingResourceAfter("Destination")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(connection, events.describeConnection(r -> r.name(name)).toString());
        assertEquals(events.describeConnection(r -> r.name(name)).connectionArn(),
                events.describeApiDestination(r -> r.name(name)).connectionArn());
        assertThrows(ResourceNotFoundException.class, () -> events.describeConnection(r -> r.name(other)));

        stack.update(destination(other, name, ""), "UPDATE_COMPLETE");
        assertEquals(destination, events.describeApiDestination(r -> r.name(name)).apiDestinationArn());
        assertEquals(events.describeConnection(r -> r.name(other)).connectionArn(),
                events.describeApiDestination(r -> r.name(name)).connectionArn());
        assertThrows(ResourceNotFoundException.class, () -> events.describeConnection(r -> r.name(name)));
    }

    @Test
    void anotherNameReplacesTheDestination() {
        String name = stack.name() + "-one";
        String other = stack.name() + "-two";
        stack.create(destination(name, name, ""));
        EventBridgeClient events = stack.client(EventBridgeClient.builder());
        String before = events.describeApiDestination(r -> r.name(name)).toString();

        stack.update(destination(name, other, CfnStackWaits.failingResourceAfter("Destination")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(before, events.describeApiDestination(r -> r.name(name)).toString());
        assertThrows(ResourceNotFoundException.class, () -> events.describeApiDestination(r -> r.name(other)));

        Stack updated = stack.update(destination(name, other, ""), "UPDATE_COMPLETE");
        assertEquals(events.describeApiDestination(r -> r.name(other)).apiDestinationArn(),
                CfnStackWaits.output(updated, "Arn"));
        assertThrows(ResourceNotFoundException.class, () -> events.describeApiDestination(r -> r.name(name)));
    }

    private static String bus(String name, String attributes, String later) {
        return """
                {"Resources": {
                    "Bus": {"Type": "AWS::Events::EventBus", %s"Properties": {"Name": "%s",
                        "Description": "orders", "Policy": {"Version": "2012-10-17", "Statement": []}}},
                    "Rule": {"Type": "AWS::Events::Rule", "Properties": {"EventBusName": {"Ref": "Bus"},
                        "EventPattern": {"source": ["orders"]}, "Targets": [{"Id": "queue", "Arn": "%s"}]}}%s},
                 "Outputs": {"Arn": {"Value": {"Fn::GetAtt": ["Bus", "Arn"]}}}}
                """.formatted(attributes, name, QUEUE_ARN, later);
    }

    private static String destination(String connection, String destination, String later) {
        return """
                {"Resources": {
                    "Connection": {"Type": "AWS::Events::Connection", "Properties": {"Name": "%s",
                        "AuthorizationType": "API_KEY", "AuthParameters": {"ApiKeyAuthParameters": {
                            "ApiKeyName": "x-key", "ApiKeyValue": "value"}}}},
                    "Destination": {"Type": "AWS::Events::ApiDestination", "Properties": {"Name": "%s",
                        "ConnectionArn": {"Fn::GetAtt": ["Connection", "Arn"]}, "HttpMethod": "POST",
                        "InvocationEndpoint": "https://example.com/orders"}}%s},
                 "Outputs": {"Arn": {"Value": {"Fn::GetAtt": ["Destination", "Arn"]}}}}
                """.formatted(connection, destination, later);
    }
}
