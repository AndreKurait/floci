package io.floci.aws.services.sns;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.sns.model.Subscription;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.testing.AllowingAuthorizers;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class SnsQueueConfirmationTest {
    private static final String OWNER = "111122223333";
    private static final String TOPIC_REGION = "us-east-1";
    private static final String QUEUE_REGION = "us-west-2";
    private static final String QUEUE = "arn:aws:sqs:" + QUEUE_REGION + ":444455556666:inventory";
    private static final Instant NOW = Instant.parse("2026-12-07T00:00:00Z");

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void foreignQueueReceivesExactlyOneAuthorizedSignedConfirmation(boolean allowed) throws Exception {
        SqsService queues = mock(SqsService.class);
        ServiceCallAuthorizer authorizer = mock(ServiceCallAuthorizer.class);
        when(authorizer.authorize(eq("sns"), eq("sqs:SendMessage"), eq(QUEUE), anyString(), eq(OWNER)))
                .thenReturn(allowed ? Decision.ALLOW : Decision.DENY);
        SnsService service = new SnsService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new RegionResolver(TOPIC_REGION, OWNER),
                queues, null, null, authorizer, AllowingAuthorizers::allowQueueKeys, Clock.fixed(NOW, ZoneOffset.UTC));
        try {
            String topic = service.createTopic("inventory", Map.of(), Map.of(), TOPIC_REGION).getTopicArn();
            Subscription subscription = service.subscribe(topic, "sqs", QUEUE, TOPIC_REGION, Map.of());
            assertEquals("true", subscription.getAttributes().get("PendingConfirmation"));
            verify(authorizer).authorize("sns", "sqs:SendMessage", QUEUE, topic, OWNER);
            if (!allowed) {
                verify(queues, never()).sendMessage(anyString(), anyString(), any(), any(), any(),
                        anyMap(), any(), any(), anyString());
                return;
            }
            ArgumentCaptor<String> payload = ArgumentCaptor.forClass(String.class);
            verify(queues).sendMessage(eq("http://localhost:4566/444455556666/inventory"), payload.capture(),
                    isNull(), isNull(), isNull(), eq(Map.of()), isNull(), eq(ServicePrincipals.of("sns")),
                    eq(QUEUE_REGION));
            JsonNode message = JacksonConfig.jsonMapper().readTree(payload.getValue());
            assertEquals("SubscriptionConfirmation", message.path("Type").asString());
            assertEquals(topic, message.path("TopicArn").asString());
            assertEquals("2026-12-07T00:00:00.000Z", message.path("Timestamp").asString());
            assertEquals(subscription.getAttributes().get("ConfirmationToken"), message.path("Token").asString());
            assertFalse(message.path("Signature").asString().isBlank());
            assertFalse(message.path("SigningCertURL").asString().isBlank());
            assertEquals(subscription.getSubscriptionArn(),
                    service.confirmSubscription(topic, message.path("Token").asString(), QUEUE_REGION));
            assertEquals(subscription.getSubscriptionArn(),
                    service.subscribe(topic, "sqs", QUEUE, TOPIC_REGION, Map.of()).getSubscriptionArn());
            verifyNoMoreInteractions(queues);
        } finally {
            service.shutdown();
        }
    }
}
