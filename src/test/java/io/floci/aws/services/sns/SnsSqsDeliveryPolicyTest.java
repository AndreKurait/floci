package io.floci.aws.services.sns;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.testing.AllowingAuthorizers;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * SNS delivers to a subscribed queue only when the queue's policy admits {@code sns.amazonaws.com} for the topic, and
 * decides it once: a refused notification is not retried, and goes to the subscription's dead-letter queue when that
 * queue admits SNS the same way. As AWS delivers nothing to a queue whose policy does not admit the topic.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class SnsSqsDeliveryPolicyTest {

    private static final String OWNER = "111122223333";
    private static final String REGION = "us-east-1";
    private static final String QUEUE = "arn:aws:sqs:" + REGION + ":" + OWNER + ":orders";
    private static final String QUEUE_URL = "http://localhost:4566/" + OWNER + "/orders";
    private static final String DEAD_LETTERS = "arn:aws:sqs:" + REGION + ":" + OWNER + ":orders-dlq";
    private static final String DEAD_LETTERS_URL = "http://localhost:4566/" + OWNER + "/orders-dlq";

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aQueueReceivesOnlyWhatItsPolicyAdmitsAndARefusalGoesToTheDeadLetterQueue(boolean admitted) {
        SqsService queues = mock(SqsService.class);
        ServiceCallAuthorizer authorizer = mock(ServiceCallAuthorizer.class);
        when(authorizer.authorize(eq("sns"), eq("sqs:SendMessage"), eq(QUEUE), anyString(), eq(OWNER)))
                .thenReturn(admitted ? Decision.ALLOW : Decision.DENY);
        when(authorizer.authorize(eq("sns"), eq("sqs:SendMessage"), eq(DEAD_LETTERS), anyString(), eq(OWNER)))
                .thenReturn(Decision.ALLOW);
        SnsService service = new SnsService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new RegionResolver(REGION, OWNER),
                queues, null, null, authorizer, AllowingAuthorizers::allowQueueKeys,
                Clock.fixed(Instant.parse("2026-12-21T00:00:00Z"), ZoneOffset.UTC));
        try {
            String topic = service.createTopic("orders", Map.of(), Map.of(), REGION).getTopicArn();
            service.subscribe(topic, "sqs", QUEUE, REGION,
                    Map.of("RedrivePolicy", "{\"deadLetterTargetArn\":\"" + DEAD_LETTERS + "\"}"));

            service.publish(topic, null, "payload", null, REGION);

            verify(authorizer, times(1)).authorize("sns", "sqs:SendMessage", QUEUE, topic, OWNER);
            verify(queues, times(admitted ? 1 : 0)).sendMessage(eq(QUEUE_URL), anyString(), any(), any(), any(),
                    anyMap(), any(), eq(ServicePrincipals.of("sns")), eq(REGION));
            verify(authorizer, times(admitted ? 0 : 1)).authorize("sns", "sqs:SendMessage", DEAD_LETTERS, topic,
                    OWNER);
            verify(queues, times(admitted ? 0 : 1)).sendMessage(eq(DEAD_LETTERS_URL), anyString(), any(), any(),
                    any(), anyMap(), any(), eq(ServicePrincipals.of("sns")), eq(REGION));
            if (admitted) {
                verify(queues, never()).sendMessage(eq(DEAD_LETTERS_URL), anyString(), any(), any(), any(),
                        anyMap(), any(), any(), anyString());
            }
        } finally {
            service.shutdown();
        }
    }
}
