package io.floci.aws.services.eventbridge;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.eventbridge.model.EventBridgeException;
import software.amazon.awssdk.services.eventbridge.model.ResourceNotFoundException;
import software.amazon.awssdk.services.eventbridge.model.Rule;

import java.util.List;

import static io.floci.aws.testing.UniqueNames.Hex8.suffix;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * With IAM enforcement off no policy decides, and a request naming an event bus by its ARN still acts on that bus and
 * not on the caller's own of the same name. Two accounts each have the bus here.
 */
@QuarkusTest
class EventBridgeBusByArnIntegrationTest {

    private static final String OWNER = "575757575758";
    private static final String CALLER = "686868686869";
    private static final String PATTERN = "{\"source\":[\"by.arn\"]}";

    private final String bus = "by-arn-" + suffix();
    private final String busArn = "arn:aws:events:us-east-1:" + OWNER + ":event-bus/" + bus;

    private EventBridgeClient owner;
    private EventBridgeClient caller;

    @BeforeEach
    void createBuses() {
        owner = AwsTestClients.create(EventBridgeClient.builder(), OWNER, Region.US_EAST_1);
        caller = AwsTestClients.create(EventBridgeClient.builder(), CALLER, Region.US_EAST_1);
        owner.createEventBus(r -> r.name(bus));
        caller.createEventBus(r -> r.name(bus));
    }

    @AfterEach
    void deleteBuses() {
        for (EventBridgeClient client : List.of(owner, caller)) {
            for (String rule : rules(client)) {
                client.deleteRule(r -> r.name(rule).eventBusName(bus));
            }
            client.deleteEventBus(r -> r.name(bus));
            client.close();
        }
    }

    @Test
    void aRulePutOnAnotherAccountsBusIsThatAccounts() {
        String created = caller.putRule(r -> r.name("r").eventBusName(busArn).eventPattern(PATTERN)).ruleArn();

        assertEquals("arn:aws:events:us-east-1:" + OWNER + ":rule/" + bus + "/r", created);
        assertEquals(List.of("r"), rules(owner));
        assertEquals(List.of(), rules(caller));
        assertEquals(CALLER, owner.describeRule(r -> r.name("r").eventBusName(bus)).createdBy());
        assertEquals(created, caller.describeRule(r -> r.name("r").eventBusName(busArn)).arn());

        caller.deleteRule(r -> r.name("r").eventBusName(busArn));

        assertEquals(List.of(), rules(owner));
    }

    @Test
    void aBusTheOtherAccountDoesNotHaveIsNotFound() {
        String missing = "arn:aws:events:us-east-1:" + OWNER + ":event-bus/" + bus + "-missing";

        assertThrows(ResourceNotFoundException.class,
                () -> caller.putRule(r -> r.name("r").eventBusName(missing).eventPattern(PATTERN)));
    }

    @Test
    void rulesAreListedInTheCallersAccountAlone() {
        EventBridgeException refusal = assertThrows(EventBridgeException.class,
                () -> caller.listRules(r -> r.eventBusName(busArn)));

        assertEquals("AccessDeniedException", refusal.awsErrorDetails().errorCode());
    }

    private List<String> rules(EventBridgeClient client) {
        return client.listRules(r -> r.eventBusName(bus)).rules().stream().map(Rule::name).toList();
    }
}
