package io.floci.aws.services.eventbridge;

import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.SqsTestQueue;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.eventbridge.model.PutEventsRequestEntry;
import software.amazon.awssdk.services.eventbridge.model.PutEventsResultEntry;
import software.amazon.awssdk.services.eventbridge.model.Target;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/** With IAM enforcement on, no caller sends an event in the name of an AWS service, whatever its policies allow. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class EventBridgeReservedSourceIamIntegrationTest {

    private static final String ACCOUNT = "454545454546";

    @Inject
    SqsService sqsService;

    @ParameterizedTest
    @ValueSource(strings = {"default", "orders"})
    void anEntryWithAnAwsSourceIsRefusedAloneAndReachesNoRule(String bus) throws Exception {
        String name = "reserved-" + UUID.randomUUID().toString().substring(0, 8);
        SqsTestQueue queue = SqsTestQueue.create(sqsService, ACCOUNT, "us-east-1", "reserved-");
        try (EventBridgeClient events = AwsTestClients.create(EventBridgeClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            if (!"default".equals(bus)) {
                events.createEventBus(request -> request.name(bus));
            }
            String rule = events.putRule(request -> request.name(name).eventBusName(bus)
                    .eventPattern("{\"detail-type\":[\"" + name + "\"]}")).ruleArn();
            queue.setPolicy(EnforcementFixtures.eventBridgeDeliveryPolicy(rule));
            events.putTargets(request -> request.rule(name).eventBusName(bus)
                    .targets(Target.builder().id("t").arn(queue.arn()).build()));

            List<PutEventsResultEntry> results = events.putEvents(request -> request.entries(
                    Stream.of("aws.health", "team.aws.health", "aws.", "awshealth").map(source ->
                            PutEventsRequestEntry.builder().source(source).detailType(name).detail("{}")
                                    .eventBusName(bus).build()).toList())).entries();

            for (int refused : new int[] {0, 2}) {
                assertEquals("NotAuthorizedForSourceException", results.get(refused).errorCode());
                assertEquals("Not authorized for the source.", results.get(refused).errorMessage());
                assertNull(results.get(refused).eventId());
            }
            assertNotNull(results.get(1).eventId());
            assertNotNull(results.get(3).eventId());
            Set<String> delivered = new TreeSet<>();
            delivered.add(queue.awaitJson(Duration.ofSeconds(10)).path("source").stringValue());
            delivered.add(queue.awaitJson(Duration.ofSeconds(10)).path("source").stringValue());
            assertEquals(Set.of("awshealth", "team.aws.health"), delivered);

            events.removeTargets(request -> request.rule(name).eventBusName(bus).ids("t"));
            events.deleteRule(request -> request.name(name).eventBusName(bus));
            if (!"default".equals(bus)) {
                events.deleteEventBus(request -> request.name(bus));
            }
        } finally {
            queue.delete();
        }
    }
}
