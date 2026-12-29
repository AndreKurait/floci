package io.floci.aws.services.eventbridge;

import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.KmsKeyFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.eventbridge.model.DeadLetterConfig;
import software.amazon.awssdk.services.eventbridge.model.PutEventsRequestEntry;
import software.amazon.awssdk.services.eventbridge.model.PutEventsResponse;
import software.amazon.awssdk.services.eventbridge.model.Target;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * An event put on a bus encrypted with a customer managed key that is missing, disabled or pending deletion. The user
 * guide's "Dead-letter queue" page for such a bus says: "A non-retriable error is one where user action is required to
 * resolve the underlying issue, such as the specified customer managed key being disabled or missing." and "If a
 * non-retriable encryption or decryption error occurs while EventBridge is processing the event on the event bus, the
 * event is sent to the DLQ for the event bus, if one is specified." The bus's dead-letter queue takes it only as its
 * policy allows, as the guide's "Event bus dead-letter queue permissions example" has it: {@code events.amazonaws.com}
 * {@code sqs:SendMessage} with the bus's ARN as {@code aws:SourceArn}.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class EventBridgeBusKeyStateIntegrationTest {

    private static final String ACCOUNT = "383838383840";
    private static final String REGION = "us-east-1";

    enum Case {
        AN_ENABLED_KEY(KeyState.ENABLED, true, true, 1, 0),
        A_DISABLED_KEY(KeyState.DISABLED, true, true, 0, 1),
        A_KEY_PENDING_DELETION(KeyState.PENDING_DELETION, true, true, 0, 1),
        A_KEY_THAT_IS_GONE(KeyState.GONE, true, true, 0, 1),
        A_DISABLED_KEY_AND_A_DEAD_LETTER_QUEUE_THAT_REFUSES_THE_BUS(KeyState.DISABLED, true, false, 0, 0),
        A_DISABLED_KEY_AND_NO_DEAD_LETTER_QUEUE(KeyState.DISABLED, false, false, 0, 0),
        NO_KEY(KeyState.NONE, true, true, 1, 0);

        final KeyState keyState;
        final boolean deadLetterQueue;
        final boolean queueAllowsTheBus;
        final int delivered;
        final int deadLettered;

        Case(KeyState keyState, boolean deadLetterQueue, boolean queueAllowsTheBus, int delivered, int deadLettered) {
            this.keyState = keyState;
            this.deadLetterQueue = deadLetterQueue;
            this.queueAllowsTheBus = queueAllowsTheBus;
            this.delivered = delivered;
            this.deadLettered = deadLettered;
        }
    }

    enum KeyState { NONE, ENABLED, DISABLED, PENDING_DELETION, GONE }

    @InjectSpy
    SqsService sqs;

    @TestHTTPResource("/")
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @ParameterizedTest
    @EnumSource(Case.class)
    void anEventOfABusWhoseKeyCannotBeUsedGoesToTheBusDeadLetterQueueOnly(Case scenario) {
        String name = "eb-key-" + UUID.randomUUID().toString().substring(0, 8);
        String busArn = "arn:aws:events:" + REGION + ":" + ACCOUNT + ":event-bus/" + name;
        String ruleArn = "arn:aws:events:" + REGION + ":" + ACCOUNT + ":rule/" + name + "/" + name;
        String target = queue(name, ruleArn);
        String deadLetter = queue(name + "-dlq", scenario.queueAllowsTheBus ? busArn : null);
        KmsClient kms = KmsClient.builder().endpointOverride(baseUri).region(Region.of(REGION))
                .credentialsProvider(credentials()).build();
        cleanup.register(kms::close);
        EventBridgeClient events = EventBridgeClient.builder().endpointOverride(baseUri).region(Region.of(REGION))
                .credentialsProvider(credentials()).build();
        cleanup.register(events::close);

        String alias = "alias/" + name;
        String key = scenario.keyState == KeyState.NONE ? null : kms.createKey(request -> request.policy(
                KmsKeyFixtures.allowing(ACCOUNT, "events.amazonaws.com", List.of("kms:*")))).keyMetadata().arn();
        if (scenario.keyState == KeyState.GONE) {
            kms.createAlias(request -> request.aliasName(alias).targetKeyId(key));
        }
        String busKey = scenario.keyState == KeyState.GONE ? alias : key;
        events.createEventBus(request -> {
            request.name(name);
            if (busKey != null) {
                request.kmsKeyIdentifier(busKey);
            }
            if (scenario.deadLetterQueue) {
                request.deadLetterConfig(DeadLetterConfig.builder().arn(deadLetter).build());
            }
        });
        cleanup.register(() -> events.deleteEventBus(request -> request.name(name)));
        events.putRule(request -> request.name(name).eventBusName(name).eventPattern("{\"source\":[\"" + name + "\"]}"));
        cleanup.register(() -> events.deleteRule(request -> request.name(name).eventBusName(name)));
        events.putTargets(request -> request.rule(name).eventBusName(name)
                .targets(Target.builder().id("receiver").arn(target).build()));
        cleanup.register(() -> events.removeTargets(request -> request.rule(name).eventBusName(name).ids("receiver")));
        switch (scenario.keyState) {
            case DISABLED -> kms.disableKey(request -> request.keyId(key));
            case PENDING_DELETION -> kms.scheduleKeyDeletion(request -> request.keyId(key).pendingWindowInDays(7));
            case GONE -> kms.deleteAlias(request -> request.aliasName(alias));
            default -> { }
        }

        PutEventsResponse response = events.putEvents(request -> request.entries(PutEventsRequestEntry.builder()
                .eventBusName(name).source(name).detailType("key-check").detail("{\"marker\":\"" + name + "\"}")
                .build()));

        assertEquals(0, response.failedEntryCount());
        assertNotNull(response.entries().get(0).eventId());
        verify(sqs, times(scenario.delivered)).sendMessage(argThat(url -> url.endsWith("/" + name)), any(),
                isNull(), any(), isNull(), eq(REGION));
        verify(sqs, times(scenario.deadLettered)).sendMessage(argThat(url -> url.endsWith("/" + name + "-dlq")),
                argThat(body -> body.contains(name)), isNull(), isNull(), isNull(),
                argThat(attributes -> attributes.containsKey("ERROR_CODE") && attributes.containsKey("ERROR_MESSAGE")),
                eq(REGION));
    }

    /** Creates a queue, whose policy allows EventBridge for {@code sourceArn} unless that is null. */
    private String queue(String name, String sourceArn) {
        SqsClient client = SqsClient.builder().endpointOverride(baseUri).region(Region.of(REGION))
                .credentialsProvider(credentials()).build();
        cleanup.register(client::close);
        String url = client.createQueue(request -> request.queueName(name)).queueUrl();
        cleanup.register(() -> client.deleteQueue(request -> request.queueUrl(url)));
        if (sourceArn != null) {
            client.setQueueAttributes(request -> request.queueUrl(url).attributes(Map.of(QueueAttributeName.POLICY,
                    """
                    {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                      "Principal":{"Service":"events.amazonaws.com"},"Action":"sqs:SendMessage","Resource":"*",
                      "Condition":{"ArnEquals":{"aws:SourceArn":"%s"}}}]}""".formatted(sourceArn))));
        }
        return "arn:aws:sqs:" + REGION + ":" + ACCOUNT + ":" + name;
    }

    private static StaticCredentialsProvider credentials() {
        return StaticCredentialsProvider.create(AwsBasicCredentials.create(ACCOUNT, "test"));
    }
}
